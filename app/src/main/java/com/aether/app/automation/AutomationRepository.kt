package com.aether.app.automation

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

@Serializable
enum class AutomationSchedule { MANUAL, ONCE, HOURLY, DAILY }

@Serializable
enum class AutomationStatus { IDLE, QUEUED, RUNNING, COMPLETED, PASSED, FAILED, BLOCKED, CANCELLED, PAUSED }

@Serializable
data class AutomationTask(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val prompt: String,
    val projectId: String,
    val projectName: String,
    val providerId: String? = null,
    val model: String? = null,
    val checkCommand: String = "",
    val maxAttempts: Int = 5,
    val schedule: AutomationSchedule = AutomationSchedule.MANUAL,
    val scheduledAt: Long? = null,
    val hour: Int = 8,
    val minute: Int = 0,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val lastRunAt: Long? = null,
    val nextRunAt: Long? = null,
    val lastStatus: AutomationStatus = AutomationStatus.IDLE,
    val lastSessionId: String? = null,
    val lastMessage: String? = null,
    val githubPush: com.aether.app.github.GitHubPushPreset? = null,
    val targetSessionId: String? = null,
    val unmeteredOnly: Boolean = false,
    val activeRun: AutomationRun? = null,
    val lastFinishedOccurrence: String? = null,
    val trigger: AutomationTrigger? = null,
    val action: AutomationAction? = null,
    val lifecycle: AutomationLifecycle? = null,
    val source: AutomationSource? = null,
    val approval: AutomationApproval? = null,
    val state: JsonElement? = null,
    val runCount: Int = 0,
    val failures: Int = 0,
    val expiresAt: Long? = null,
    val lastOutcome: FireOutcome? = null,
    val lastOutput: String? = null,
    val timeoutMs: Long? = null,
    val permissionMode: String? = null, // a PermissionMode name
    val pendingWake: PendingWake? = null,
    val finishedOccurrences: List<String> = emptyList(), // the last few finished occurrences, newest last
    val syncPausedReason: String? = null,               // set only by the plugin sync when it pauses the task; cleared by decline and approve
    val startedOccurrence: String? = null,              // a PROMPT occurrence whose wake was already handed to the agent
)

/** Pure JSON encoding of the stored automation data, kept free of Android types for unit tests. */
internal object AutomationCodec {
    const val SCHEMA = 2

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

    class Decoded(val tasks: List<AutomationTask>, val corrupt: List<JsonElement>)

    private val taskSerializer = ListSerializer(AutomationTask.serializer())

    fun encodeTasks(tasks: List<AutomationTask>): String = json.encodeToString(taskSerializer, tasks)

    /** Decodes element by element; what cannot be decoded is returned in [Decoded.corrupt], never dropped. */
    fun decodeTasks(raw: String): Decoded {
        val array = try {
            json.parseToJsonElement(raw) as? JsonArray
        } catch (_: Exception) {
            null
        } ?: return Decoded(emptyList(), listOf(JsonPrimitive(raw)))
        val tasks = mutableListOf<AutomationTask>()
        val corrupt = mutableListOf<JsonElement>()
        for (element in array) {
            try {
                tasks += json.decodeFromJsonElement(AutomationTask.serializer(), element)
            } catch (_: Exception) {
                corrupt += element
            }
        }
        return Decoded(tasks, corrupt)
    }

    fun encodeCorrupt(corrupt: List<JsonElement>): String = json.encodeToString(JsonArray.serializer(), JsonArray(corrupt))

    fun decodeCorrupt(raw: String?): List<JsonElement> =
        raw?.let { runCatching { json.parseToJsonElement(it) as? JsonArray }.getOrNull() }?.toList().orEmpty()
}

/** One occurrence survives worker retries without sending its prompt twice. */
@Serializable
data class AutomationRun(
    val id: String = UUID.randomUUID().toString(),
    val historyId: String = id,
    val occurrence: String,
    val sessionId: String,
    val startedAt: Long = System.currentTimeMillis(),
    val attempt: Int = 1,
    val agentStarted: Boolean = false,
    val checking: Boolean = false,
    val feedback: String = "",
)

@Serializable
data class AutomationHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String,
    val title: String,
    val providerId: String? = null,
    val model: String? = null,
    val sessionId: String? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val status: AutomationStatus,
    val message: String? = null,
)

class AutomationRepository(context: Context) {
    private val prefs = context.getSharedPreferences("automation", Context.MODE_PRIVATE)
    private val json = AutomationCodec.json
    private val historySerializer = ListSerializer(AutomationHistoryEntry.serializer())
    private val lock = Any()

    private val _tasks = MutableStateFlow(loadTasks())
    val tasks: StateFlow<List<AutomationTask>> = _tasks
    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<AutomationHistoryEntry>> = _history

    init {
        if (prefs.getInt("schema", 0) != AutomationCodec.SCHEMA) prefs.edit().putInt("schema", AutomationCodec.SCHEMA).apply()
    }

    /** Whether the one-time approval stamp of legacy automations already ran. */
    internal fun legacyStamped(): Boolean = prefs.getBoolean("legacy_approval_stamped", false)

    internal fun markLegacyStamped() { prefs.edit().putBoolean("legacy_approval_stamped", true).apply() }

    fun task(id: String): AutomationTask? = _tasks.value.firstOrNull { it.id == id }

    fun save(task: AutomationTask) = synchronized(lock) {
        val next = _tasks.value.toMutableList()
        val index = next.indexOfFirst { it.id == task.id }
        if (index >= 0) next[index] = task else next.add(0, task)
        check(prefs.edit().putString("tasks", AutomationCodec.encodeTasks(next)).putInt("schema", AutomationCodec.SCHEMA).commit()) { "Could not save schedule" }
        _tasks.value = next
    }

    internal fun updateTask(id: String, transform: (AutomationTask) -> AutomationTask): AutomationTask? = synchronized(lock) {
        val current = task(id) ?: return@synchronized null
        val next = transform(current)
        save(next)
        next
    }

    fun delete(id: String) = synchronized(lock) {
        val next = _tasks.value.filterNot { it.id == id }
        _tasks.value = next
        prefs.edit().putString("tasks", AutomationCodec.encodeTasks(next)).apply()
    }

    fun addHistory(entry: AutomationHistoryEntry) = synchronized(lock) {
        val next = (listOf(entry) + _history.value).take(200)
        _history.value = next
        prefs.edit().putString("history", json.encodeToString(historySerializer, next)).apply()
    }

    internal fun detachDeletedChats(chatIds: Set<String>) = synchronized(lock) {
        val next = _history.value.map { if (it.sessionId in chatIds) it.copy(sessionId = null) else it }
        prefs.edit().putString("history", json.encodeToString(historySerializer, next)).apply()
        _history.value = next
    }

    fun updateHistory(id: String, transform: (AutomationHistoryEntry) -> AutomationHistoryEntry) = synchronized(lock) {
        val next = _history.value.map { if (it.id == id) transform(it) else it }
        _history.value = next
        prefs.edit().putString("history", json.encodeToString(historySerializer, next)).apply()
    }

    /** Undecodable elements are kept under `tasks.corrupt`; `tasks` itself is only rewritten by an explicit save. */
    private fun loadTasks(): List<AutomationTask> {
        val raw = prefs.getString("tasks", null) ?: return emptyList()
        val decoded = AutomationCodec.decodeTasks(raw)
        if (decoded.corrupt.isNotEmpty()) {
            val kept = AutomationCodec.decodeCorrupt(prefs.getString("tasks.corrupt", null))
            val merged = kept + decoded.corrupt.filterNot { it in kept }
            prefs.edit().putString("tasks.corrupt", AutomationCodec.encodeCorrupt(merged)).apply()
        }
        return decoded.tasks
    }

    private fun loadHistory(): List<AutomationHistoryEntry> = prefs.getString("history", null)?.let { raw ->
        runCatching { json.decodeFromString(historySerializer, raw) }.getOrNull()
    }.orEmpty()
}
