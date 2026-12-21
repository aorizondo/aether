package com.aether.app.automation

import com.aether.app.AppContainer
import com.aether.app.agent.PermissionMode
import com.aether.app.codemode.CodeCallResult
import com.aether.app.codemode.CodeModeSearch
import com.aether.app.codemode.CodeSearchResult
import com.aether.app.codemode.CodeToolEntry
import com.aether.app.codemode.CodeToolHost
import com.aether.app.codemode.CodeToolPath
import com.aether.app.codemode.ToolSignature
import com.aether.app.config.AetherConfig
import com.aether.app.config.ConfigRunContext
import com.aether.app.config.ConfigToolPolicy
import com.aether.app.config.HookEvents
import com.aether.app.tools.SecretRedactor
import com.aether.app.tools.ShellPolicy
import com.aether.app.tools.Tool
import com.aether.app.tools.ToolContext
import com.aether.app.tools.ToolRegistry
import com.aether.app.tools.WorkspaceToolRouting
import com.aether.app.workspace.WorkspaceFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * Tool host for unattended Code Mode runs (no model, no UI). It exposes exactly the tool paths approved with the
 * automation ([AutomationAction.tools]) through the app's real tool implementations.
 *
 * The host may hold MCP workspace leases: the caller MUST call [HeadlessToolHost.close] when the run ends.
 */
object HeadlessTools {
    suspend fun hostFor(c: AppContainer, task: AutomationTask): HeadlessToolHost {
        val project = c.workspace.projects.first().firstOrNull { it.id == task.projectId }
            ?: throw IllegalStateException("Workspace was removed. Edit this automation.")
        val fs = c.workspace.fsFor(project)
        c.mcp.pendingTrustItems(fs).takeIf { it.isNotEmpty() }?.let { pending ->
            throw IllegalStateException("This workspace needs approval for: " + pending.joinToString(", ") { it.name } +
                ". Approve it in the app before this automation can run.")
        }
        val snapshot = c.mcp.configuration(fs)
        val config = c.mcp.approvedConfiguration(fs, snapshot)
        val settings = c.settings.settings.first()
        val mode = unattendedPermissionMode(settings.permissionMode.name, task)
        val leaseId = "automation-" + task.id + "-" + UUID.randomUUID()
        // From here on the lease is ours until the host owns it: every failure path releases it.
        try {
            // c.registry is ToolRegistry.default(...) built once for the app; MCP tools are merged per workspace.
            val registry = c.registry.withExtra(c.mcp.activeTools(fs, config, mode, leaseId))
            val skills = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                c.skills.forWorkspace(fs).configured(config).freeze()
            }
            val runContext = ConfigRunContext(config, skills)
            val context = ToolContext(
                workspace = fs,
                sandboxOff = mode == PermissionMode.FULL_ACCESS,
                sessionId = task.targetSessionId,
                configuration = config,
                skills = skills,
            )
            return HeadlessToolHost(
                registry = registry,
                context = context,
                runContext = runContext,
                mode = mode,
                authorized = authorizedPaths(task.effectiveAction.tools),
                release = { c.mcp.releaseWorkspaceTools(leaseId) },
            )
        } catch (e: Throwable) {
            runCatching { c.mcp.releaseWorkspaceTools(leaseId) }
            throw e
        }
    }

    /** The stricter of the app setting and the automation's mode; unparsable names count as the strictest. */
    internal fun effectiveMode(appMode: String?, automationMode: String?): PermissionMode {
        val name = stricterPermissionMode(appMode, automationMode) ?: return PermissionMode.CONFIRM_ALL
        return runCatching { PermissionMode.valueOf(name) }.getOrDefault(PermissionMode.CONFIRM_ALL)
    }

    /** Canonical `tools.ns.name` form of each approved path; entries that do not parse are dropped. */
    internal fun authorizedPaths(paths: List<String>): Set<String> =
        paths.mapNotNull { canonical(it) }.toSet()

    internal fun canonical(path: String): String? =
        CodeToolPath.parse(path)?.takeIf { it.isNotEmpty() }?.let { CodeToolPath.render(it) }

    /** Tools that need the user or the model, and tools whose approval is always interactive. */
    internal fun alwaysBlocked(name: String): Boolean =
        name in BLOCKED || name in com.aether.app.tools.ReminderTools.confirmed || name.startsWith("subagent_")

    /** Catalog entries for authorized paths that resolve to a tool accepted by [available]. */
    internal fun buildCatalog(authorized: Set<String>, tools: Collection<Tool>, available: (Tool) -> Boolean): List<CodeToolEntry> =
        tools.mapNotNull { tool ->
            if (alwaysBlocked(tool.name)) return@mapNotNull null
            val segments = CodeToolPath.forRegistryName(tool.name)
            val path = CodeToolPath.render(segments)
            if (path !in authorized || !available(tool)) return@mapNotNull null
            CodeToolEntry(
                path = path,
                name = tool.name,
                namespace = if (segments.size > 1) segments.first() else "",
                description = tool.description,
                signature = ToolSignature.render(path, tool.parametersSchema, tool.description),
                readOnly = tool.isReadOnly,
            )
        }.distinctBy { it.path }.sortedBy { it.path }

    /** Why [path] may not be called, or null. [entry] is the catalog entry for the path, if any. */
    internal fun rejection(path: String, authorized: Set<String>, entry: CodeToolEntry?): String? {
        val canonical = canonical(path) ?: return "Invalid tool path: $path"
        if (canonical !in authorized) return "Tool $canonical was not approved for this automation"
        if (entry == null) return "Tool $canonical is not available for this automation"
        if (alwaysBlocked(entry.name)) return "Tool $canonical needs interactive approval and cannot run unattended"
        return null
    }

    /** Fails closed: a plugin `tool.before` hook cannot run without a model session, so a call cannot be vetted. */
    internal fun hookBlock(config: AetherConfig): String? {
        val plugin = config.plugins.firstOrNull { plugin ->
            HookEvents.TOOL_BEFORE in plugin.hooks ||
                plugin.commands.any { HookEvents.of(it.event, it.source) == HookEvents.TOOL_BEFORE }
        } ?: return null
        return "Plugin ${plugin.name} declares a tool.before hook, which cannot run in an unattended automation; the call was not made."
    }

    /** "deny" and "ask" both block: nobody can answer an approval prompt headless. */
    internal fun policyDenial(toolName: String, permission: String): String? = when (permission) {
        "deny" -> "$toolName is denied by project configuration."
        "ask" -> "$toolName needs approval under project configuration, which cannot be asked in an unattended automation."
        else -> null
    }

    internal fun capOutput(text: String, limit: Int = MAX_OUTPUT_CHARS): String =
        if (text.length <= limit) text else text.take(limit) + "\n[output truncated at $limit characters]"

    internal const val MAX_OUTPUT_CHARS = 64 * 1024
    private val BLOCKED = setOf(
        "execute", "task", "ask_user", "request_storage_access", "offer_code_handoff", "visual_guide",
        com.aether.app.tools.AppPluginsTool.NAME, com.aether.app.tools.AutomationCreateTool.NAME,
        com.aether.app.tools.AppSettingsChangeTool.NAME,
        com.aether.app.tools.AndroidSdkInstallTool.NAME, "pkg_install",
    )
}

/** Host returned by [HeadlessTools.hostFor]. Call [close] when the run ends; it releases MCP workspace connections. */
class HeadlessToolHost internal constructor(
    private val registry: ToolRegistry,
    private val context: ToolContext,
    private val runContext: ConfigRunContext,
    private val mode: PermissionMode,
    authorized: Set<String>,
    private val release: () -> Unit,
) : CodeToolHost, AutoCloseable {
    private val authorizedSet = authorized
    private val tools: Map<String, Tool>
    override val catalog: List<CodeToolEntry>

    init {
        val all = registry.schemas(context = context).mapNotNull { registry.get(it.name) }
        catalog = HeadlessTools.buildCatalog(authorizedSet, all) { WorkspaceToolRouting.available(it, context) }
        tools = catalog.associate { it.path to checkNotNull(registry.get(it.name)) }
    }

    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        release()
    }

    override suspend fun call(path: String, args: JsonObject): CodeCallResult {
        if (closed) return CodeCallResult(false, "The tool host is closed.")
        val canonical = HeadlessTools.canonical(path)
        val entry = catalog.firstOrNull { it.path == canonical }
        HeadlessTools.rejection(path, authorizedSet, entry)?.let { return CodeCallResult(false, it) }
        val tool = tools.getValue(canonical!!)
        HeadlessTools.hookBlock(runContext.config)?.let { return CodeCallResult(false, it) }
        if (runContext.denies(tool)) return CodeCallResult(false, "${tool.name} is disabled by this Code agent's tool rules.")
        HeadlessTools.policyDenial(tool.name, ConfigToolPolicy.permission(runContext.config, tool, mode))
            ?.let { return CodeCallResult(false, it) }
        try {
            WorkspaceToolRouting.route(tool, args, context.workspace, context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return CodeCallResult(false, redact(e.message ?: "Workspace access was denied."))
        }
        // The agent loop would open the storage dialog and wait; nobody is there to answer it.
        context.workspace.shellRoot?.let {
            if (com.aether.app.data.env.StorageGate.needsGrant(it.path)) {
                return CodeCallResult(false, "${tool.name} needs storage access, which cannot be requested in an unattended automation.")
            }
        }
        if (mode != PermissionMode.FULL_ACCESS && ShellPolicy.isShellTool(tool.name)) {
            val command = ShellPolicy.commandOf(args.toString())
            ShellPolicy.denyReason(command.orEmpty(), context.workspace.shellRoot, context.workspace.shellRoot,
                context.skills?.folders().orEmpty())?.let { return CodeCallResult(false, redact(it)) }
        }
        return try {
            val result = tool.execute(args, context)
            CodeCallResult(result.ok, HeadlessTools.capOutput(redact(result.output)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CodeCallResult(false, HeadlessTools.capOutput(redact(e.message ?: "${tool.name} failed")))
        }
    }

    override suspend fun search(query: String, namespace: String?, limit: Int, offset: Int): CodeSearchResult =
        CodeModeSearch.search(catalog, query, namespace, limit, offset)

    private fun redact(text: String): String = runContext.redact(SecretRedactor.redact(text))
}
