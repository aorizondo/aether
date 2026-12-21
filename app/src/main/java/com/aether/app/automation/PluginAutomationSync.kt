package com.aether.app.automation

import com.aether.app.AppContainer
import com.aether.app.codemode.CodeScan
import com.aether.app.config.ConfigDocument
import com.aether.app.plugins.PluginManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Keeps the automations that installed plugins declare in step with the automation list. A new or changed
 * definition waits for the user's approval; an unchanged one is left exactly as the user last set it.
 */
class PluginAutomationSync(private val manager: AutomationManager) : PluginAutomationTarget {
    private val lock = Mutex()
    private val _problems = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Why a declared automation could not be built, by automation key. */
    val problems: StateFlow<Map<String, String>> = _problems

    override suspend fun sync(scope: String?, plugin: String, pluginRoot: File, defs: List<PluginAutomationDef>) = lock.withLock {
        syncLocked(scope, plugin, pluginRoot, defs, scope?.let { manager.repository.tasks.value.projectName(it) }.orEmpty(), scope.orEmpty())
    }

    private fun syncLocked(scope: String?, plugin: String, pluginRoot: File, defs: List<PluginAutomationDef>, projectName: String, projectId: String) {
        val built = mutableListOf<AutomationTask>()
        val problems = _problems.value.filterKeys { !it.startsWith("plugin:${scope ?: GLOBAL}:$plugin:") }.toMutableMap()
        val now = System.currentTimeMillis()
        for (def in defs) {
            val key = keyOf(scope, plugin, def.id)
            try {
                built += buildTask(scope, plugin, pluginRoot, def, projectId, projectName, now)
            } catch (e: Exception) {
                problems[key] = e.message ?: e.javaClass.simpleName
            }
        }
        _problems.value = problems
        planSync(manager.repository.tasks.value, built).forEach { manager.save(it) }
    }

    override suspend fun prune(activeKeys: Set<String>) = lock.withLock {
        planPrune(manager.repository.tasks.value, activeKeys).forEach { manager.delete(it) }
    }

    /**
     * Syncs every enabled managed plugin, global and project scope, then removes the automations of plugins that are
     * gone or switched off. Call on every configuration revision.
     */
    suspend fun syncAll(c: AppContainer) = lock.withLock {
        val records = withContext(Dispatchers.IO) { runCatching { c.pluginManager.store.list() }.getOrDefault(emptyList()) }
        val projects = c.workspace.projects.first()
        val projectByScope = projects.associateBy { c.pluginManager.workspaceScope(c.workspace.fsFor(it)) }
        val defaultProject = c.workspace.currentProject.first()
        val active = mutableSetOf<String>()
        for (record in records) {
            if (!record.enabled) continue
            val project = if (record.scope == "global") null else projectByScope[record.scope] ?: continue
            val scope = project?.id
            val root = withContext(Dispatchers.IO) {
                runCatching {
                    val folder = c.pluginManager.store.directory(record)
                    require(PluginManifest.digest(folder) == record.digest) { "Plugin '${record.name}' changed outside the manager." }
                    folder
                }.getOrNull()
            } ?: continue
            val defs = withContext(Dispatchers.IO) {
                runCatching {
                    val manifest = ConfigDocument.parse(PluginManifest.text(root.resolve("plugin.json"), 64 * 1024 * 1024), "plugin.json",
                        maxBytes = ConfigDocument.MAX_PLUGIN_BYTES)
                    PluginManifest.automations(root, manifest["automations"]?.json)
                }.getOrDefault(emptyList())
            }
            defs.forEach { active += keyOf(scope, record.name, it.id) }
            val target = project ?: defaultProject
            withContext(Dispatchers.IO) { syncLocked(scope, record.name, root, defs, target.name, target.id) }
        }
        planPrune(manager.repository.tasks.value, active).forEach { manager.delete(it) }
    }

    private fun List<AutomationTask>.projectName(projectId: String) = firstOrNull { it.projectId == projectId }?.projectName

    companion object {
        const val GLOBAL = "global"

        fun keyOf(scope: String?, plugin: String, id: String) = "plugin:${scope ?: GLOBAL}:$plugin:$id"

        /** The would-be task for one declared automation. Throws with a readable reason when the definition is invalid. */
        internal fun buildTask(
            scope: String?, plugin: String, pluginRoot: File, def: PluginAutomationDef,
            projectId: String, projectName: String, now: Long,
        ): AutomationTask {
            val trigger = AutomationSpec.parseTrigger(def.trigger, now, ZoneId.systemDefault())
            require(trigger.type != TriggerType.AT) { "Plugin automations cannot use an at trigger." }
            val action = when (def.action.type) {
                ActionType.PROMPT -> AutomationAction(ActionType.PROMPT, prompt = def.action.prompt)
                ActionType.SHELL -> AutomationAction(ActionType.SHELL, command = def.action.command, prompt = def.action.prompt)
                ActionType.CODE -> {
                    val file = requireNotNull(def.action.codeFile) { "A code action needs a codeFile." }
                    val code = PluginManifest.text(PluginManifest.path(pluginRoot, file), 64 * 1024)
                    val scan = CodeScan.scan(code)
                    require(scan.errors.isEmpty()) { "$file is not allowed: ${scan.errors.joinToString("; ")}" }
                    AutomationAction(ActionType.CODE, code = code, args = def.action.args, tools = scan.paths)
                }
            }
            val expiresAt = def.expires?.let { Instant.parse(it).toEpochMilli() }
            return AutomationTask(
                title = def.name,
                prompt = action.prompt ?: def.name,
                projectId = projectId,
                projectName = projectName,
                enabled = false,
                trigger = trigger,
                action = action,
                lifecycle = AutomationLifecycle.PENDING_APPROVAL,
                source = AutomationSource(SourceKind.PLUGIN, plugin, scope, keyOf(scope, plugin, def.id)),
                approval = null,
                expiresAt = expiresAt,
            )
        }

        /** What the plugin controls: trigger, action and expiry. The user's project, model and mode choices are left out. */
        internal fun definitionFingerprint(task: AutomationTask): String =
            AutomationFingerprint.of(task.copy(projectId = "", targetSessionId = null, permissionMode = null, providerId = null, model = null)) +
                ":" + (task.expiresAt ?: 0L)

        /**
         * The tasks to save. New definitions and changed ones become PENDING_APPROVAL with no approval; an unchanged
         * stored task, including one the user declined or paused, is kept as it is.
         */
        internal fun planSync(existing: List<AutomationTask>, desired: List<AutomationTask>): List<AutomationTask> {
            val byKey = existing.filter { it.source?.kind == SourceKind.PLUGIN }.associateBy { it.source?.key }
            return desired.mapNotNull { wanted ->
                val stored = byKey[wanted.source?.key] ?: return@mapNotNull wanted
                if (definitionFingerprint(stored) == definitionFingerprint(wanted)) {
                    if (stored.title == wanted.title) null else stored.copy(title = wanted.title)
                } else {
                    wanted.copy(
                        id = stored.id, createdAt = stored.createdAt, projectId = stored.projectId.ifBlank { wanted.projectId },
                        projectName = stored.projectName.ifBlank { wanted.projectName }, providerId = stored.providerId,
                        model = stored.model, permissionMode = stored.permissionMode, state = null, runCount = 0, failures = 0,
                    )
                }
            }
        }

        /** Ids of plugin automations whose key is no longer declared. */
        internal fun planPrune(existing: List<AutomationTask>, activeKeys: Set<String>): List<String> =
            existing.filter { it.source?.kind == SourceKind.PLUGIN && it.source?.key !in activeKeys }.map { it.id }
    }
}
