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
        val failedKeys = mutableSetOf<String>()
        val problems = _problems.value.filterKeys { !it.startsWith(keyPrefix(scope, plugin)) }.toMutableMap()
        val now = System.currentTimeMillis()
        for (def in defs) {
            val key = keyOf(scope, plugin, def.id)
            try {
                built += buildTask(scope, plugin, pluginRoot, def, projectId, projectName, now)
            } catch (e: Exception) {
                problems[key] = e.message ?: e.javaClass.simpleName
                failedKeys += key
            }
        }
        val existing = manager.repository.tasks.value
        // A definition that no longer builds must not keep running with its old approval.
        for (stored in planBroken(existing, failedKeys)) {
            try {
                manager.repository.updateTask(stored.id) {
                    it.copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null)
                }
            } catch (e: Exception) {
                problems[stored.source?.key ?: stored.id] = "Could not pause: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        for (task in planSync(existing, built)) {
            try {
                val stored = manager.repository.task(task.id)
                if (stored != null && stored.source?.kind == SourceKind.PLUGIN && definitionFingerprint(stored) == definitionFingerprint(task)) {
                    // Only the title changed: update it in place so a concurrent approval is not overwritten.
                    manager.repository.updateTask(task.id) { it.copy(title = task.title) }
                } else manager.save(task)
            } catch (e: Exception) {
                problems[task.source?.key ?: task.id] = "Could not save: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        _problems.value = problems
    }

    override suspend fun prune(activeKeys: Set<String>) = lock.withLock {
        pruneSafely(activeKeys)
    }

    private fun pruneSafely(activeKeys: Set<String>) {
        for (id in planPrune(manager.repository.tasks.value, activeKeys)) {
            try { manager.delete(id) } catch (_: Exception) { /* retried on the next sync */ }
        }
    }

    private fun setProblem(key: String, reason: String) { _problems.value = _problems.value + (key to reason) }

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
        val seenPrefixes = mutableSetOf<String>()
        // A project install wins over a global one of the same name, like PluginStore.managed.
        val projectNames = records.filter { it.enabled && it.scope != "global" && it.scope in projectByScope }.map { it.name }.toSet()
        for (record in records) {
            try {
                if (!record.enabled) continue
                val global = record.scope == "global"
                if (global && record.name in projectNames) continue
                val project = if (global) null else projectByScope[record.scope]
                val scope = project?.id
                seenPrefixes += keyPrefix(scope, record.name)
                if (!global && project == null) {
                    // The project is not known right now: keep what the user approved for this plugin.
                    active += keysKept(manager.repository.tasks.value, record.name, null, anyProjectScope = true)
                    continue
                }
                // The store's own check is cached by file signature, so a settled plugin is not hashed again.
                val rootResult = withContext(Dispatchers.IO) {
                    runCatching {
                        c.pluginManager.store.managed(record.scope).problems[record.name]?.let { error(it) }
                        c.pluginManager.store.directory(record)
                    }
                }
                val root = rootResult.getOrNull()
                if (root == null) {
                    active += keysKept(manager.repository.tasks.value, record.name, scope)
                    setProblem(keyOf(scope, record.name, "*"), rootResult.exceptionOrNull()?.message ?: "The plugin could not be read.")
                    continue
                }
                val defsResult = withContext(Dispatchers.IO) {
                    runCatching {
                        val manifest = ConfigDocument.parse(PluginManifest.text(root.resolve("plugin.json"), 64 * 1024 * 1024), "plugin.json",
                            maxBytes = ConfigDocument.MAX_PLUGIN_BYTES)
                        PluginManifest.automations(root, manifest["automations"]?.json)
                    }
                }
                val defs = defsResult.getOrNull()
                if (defs == null) {
                    active += keysKept(manager.repository.tasks.value, record.name, scope)
                    setProblem(keyOf(scope, record.name, "*"), defsResult.exceptionOrNull()?.message ?: "plugin.json could not be read.")
                    continue
                }
                // Every declared key stays active even when it fails to build; that case is paused, not deleted.
                defs.forEach { active += keyOf(scope, record.name, it.id) }
                val target = project ?: defaultProject
                withContext(Dispatchers.IO) { syncLocked(scope, record.name, root, defs, target.name, target.id) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                active += keysKept(manager.repository.tasks.value, record.name, if (record.scope == "global") null else projectByScope[record.scope]?.id)
            }
        }
        _problems.value = _problems.value.filterKeys { key -> seenPrefixes.any { key.startsWith(it) } }
        pruneSafely(active)
    }

    private fun List<AutomationTask>.projectName(projectId: String) = firstOrNull { it.projectId == projectId }?.projectName

    companion object {
        const val GLOBAL = "global"

        fun keyOf(scope: String?, plugin: String, id: String) = "plugin:${scope ?: GLOBAL}:$plugin:$id"

        internal fun keyPrefix(scope: String?, plugin: String) = "plugin:${scope ?: GLOBAL}:$plugin:"

        /** The plugin, then the automation id, of a key from [keyOf]; the id is "*" for a failure of the whole plugin. */
        fun describeKey(key: String): Pair<String, String> {
            val parts = key.split(':', limit = 4)
            return if (parts.size == 4) parts[2] to parts[3] else key to ""
        }

        /** Keys of the stored automations of one plugin, kept as they are when its files cannot be read this time. */
        internal fun keysKept(existing: List<AutomationTask>, plugin: String, scope: String?, anyProjectScope: Boolean = false): Set<String> =
            existing.mapNotNull { it.source }
                .filter { it.kind == SourceKind.PLUGIN && it.plugin == plugin && (if (anyProjectScope) it.scope != null else it.scope == scope) }
                .mapNotNull { it.key }.toSet()

        /** Stored approved or pending automations whose updated definition no longer builds; they must stop running. */
        internal fun planBroken(existing: List<AutomationTask>, failedKeys: Set<String>): List<AutomationTask> =
            existing.filter {
                it.source?.kind == SourceKind.PLUGIN && it.source?.key in failedKeys &&
                    (it.effectiveLifecycle != AutomationLifecycle.PAUSED || it.approval != null || it.enabled)
            }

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
