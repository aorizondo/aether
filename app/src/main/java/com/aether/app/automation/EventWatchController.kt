package com.aether.app.automation

import com.aether.app.tools.mcp.EventPosition
import com.aether.app.tools.mcp.EventUpdate
import com.aether.app.tools.mcp.EventWatchSpec
import com.aether.app.tools.mcp.EventWatchStore
import com.aether.app.tools.mcp.McpEventSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** Starts and stops the foreground service that keeps watches alive in the background. */
interface EventServiceControl {
    fun start()
    fun stop()
}

/** Automations that share one watch. */
data class WatchGroup(val key: String, val spec: EventWatchSpec, val automationIds: List<String>)

/** [groups] get a watch; [overflow] exceeded the limit and gets none. */
data class WatchPlan(val groups: List<WatchGroup>, val overflow: List<WatchGroup>)

/**
 * Keeps one MCP event watch per distinct (server, event, arguments) while at
 * least one ACTIVE, approved EVENT automation uses it, and fans every event
 * out to those automations in order. The position is saved after the sink
 * returned for all of them, so delivery is at least once. Works in-process;
 * the foreground service only keeps the process alive when enabled.
 */
class EventWatchController(
    private val tasks: Flow<List<AutomationTask>>,
    private val source: McpEventSource,
    private val sink: AutomationEventSink,
    private val store: EventWatchStore,
    private val listenerServiceEnabled: Flow<Boolean>,
    private val service: EventServiceControl,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    private class Running(val spec: EventWatchSpec, val automations: AtomicReference<List<String>>, val job: Job)

    private val lock = Any()
    private val watches = HashMap<String, Running>()
    private val _watchCount = MutableStateFlow(0)
    private val _ended = MutableStateFlow<Map<String, String>>(emptyMap())
    private val _overflow = MutableStateFlow<List<EventWatchSpec>>(emptyList())
    private var supervisor: Job? = null

    /** Number of watches that are running (ended ones do not count). */
    val watchCount: StateFlow<Int> = _watchCount

    /** Watch key to the reason it ended; such a watch restarts only once no automation uses it and one does again. */
    val endedWatches: StateFlow<Map<String, String>> = _ended

    /** Specs that exceeded [MAX_WATCHES] and are not watched. */
    val overflowSpecs: StateFlow<List<EventWatchSpec>> = _overflow

    fun start() {
        synchronized(lock) {
            if (supervisor != null) return
            supervisor = scope.launch {
                launch { tasks.collect { reconcile(plan(it)) } }
                launch {
                    combine(listenerServiceEnabled, watchCount) { enabled, count -> enabled && count > 0 }
                        .distinctUntilChanged()
                        .collect { if (it) service.start() else service.stop() }
                }
            }
        }
    }

    fun stop() {
        val running = synchronized(lock) {
            supervisor?.cancel()
            supervisor = null
            watches.values.toList().also { watches.clear() }
        }
        running.forEach { it.job.cancel() }
        store.flushAll()
        _watchCount.value = 0
        service.stop()
    }

    private fun reconcile(plan: WatchPlan) {
        val dropped = mutableListOf<Pair<String, Job>>()
        synchronized(lock) {
            if (supervisor == null) return
            val wanted = plan.groups.associateBy { it.key }
            watches.keys.filter { it !in wanted }.forEach { key ->
                watches.remove(key)?.let { dropped += key to it.job }
            }
            _ended.update { ended -> ended.filterKeys { it in wanted } }
            for (group in plan.groups) {
                val existing = watches[group.key]
                if (existing != null) {
                    existing.automations.set(group.automationIds)
                } else {
                    val ids = AtomicReference(group.automationIds)
                    watches[group.key] = Running(group.spec, ids, scope.launch { runWatch(group.key, group.spec, ids) })
                }
            }
            _overflow.value = plan.overflow.map { it.spec }
            refreshCount()
        }
        // A watch nobody needs forgets its position; wait for its last write first.
        dropped.forEach { (key, job) ->
            scope.launch {
                job.cancelAndJoin()
                store.remove(key)
            }
        }
    }

    private fun refreshCount() {
        _watchCount.value = synchronized(lock) { watches.keys.count { it !in _ended.value } }
    }

    private fun markEnded(key: String, reason: String) {
        _ended.update { it + (key to reason) }
        refreshCount()
    }

    private suspend fun runWatch(key: String, spec: EventWatchSpec, automations: AtomicReference<List<String>>) {
        try {
            val from: EventPosition = store.load(key)
            source.follow(spec, from).collect { update ->
                when (update) {
                    is EventUpdate.Event -> {
                        val e = update.event
                        val input = AutomationEventInput(spec.server, spec.event, e.eventId, e.timestamp, e.data, e.truncated)
                        for (id in automations.get()) {
                            try {
                                sink.onEvent(id, input)
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Exception) {
                                warn("automation $id failed for event ${e.eventId}", t)
                            }
                        }
                        store.saveAfterDelivery(key, update.position)
                    }
                    is EventUpdate.Position -> store.saveHeartbeat(key, update.position)
                    is EventUpdate.Ended -> markEnded(key, update.reason)
                }
            }
            if (key !in _ended.value) markEnded(key, "The event stream stopped.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("watch ${spec.server}/${spec.event} failed", e)
            markEnded(key, e.message ?: e.javaClass.simpleName)
        } finally {
            store.flush(key)
        }
    }

    private fun warn(message: String, t: Throwable) {
        runCatching { android.util.Log.w("EventWatch", message, t) }
    }

    companion object {
        const val MAX_WATCHES = 8

        /** One watch per server, event and canonical arguments, shared by every automation using it. */
        fun specKey(spec: EventWatchSpec): String {
            val text = spec.server + "\n" + spec.event + "\n" + canonical(spec.args)
            return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(32)
        }

        /** The watch an automation needs, or null when it is not an ACTIVE, approved EVENT automation. */
        fun specOf(task: AutomationTask): EventWatchSpec? {
            if (task.effectiveLifecycle != AutomationLifecycle.ACTIVE) return null
            val trigger = task.effectiveTrigger
            if (trigger.type != TriggerType.EVENT) return null
            val server = trigger.server?.takeIf { it.isNotBlank() } ?: return null
            val event = trigger.event?.takeIf { it.isNotBlank() } ?: return null
            if (task.approval?.fingerprint != AutomationFingerprint.of(task)) return null
            return EventWatchSpec(server, event, trigger.args ?: JsonObject(emptyMap()))
        }

        /** Groups eligible automations by spec key; the first [max] groups (oldest automations first) get a watch. */
        fun plan(tasks: List<AutomationTask>, max: Int = MAX_WATCHES): WatchPlan {
            val groups = LinkedHashMap<String, Pair<EventWatchSpec, MutableList<String>>>()
            tasks.sortedWith(compareBy<AutomationTask>({ it.createdAt }, { it.id })).forEach { task ->
                val spec = specOf(task) ?: return@forEach
                groups.getOrPut(specKey(spec)) { spec to mutableListOf() }.second += task.id
            }
            val all = groups.map { (key, value) -> WatchGroup(key, value.first, value.second.toList()) }
            return WatchPlan(all.take(max), all.drop(max))
        }

        /** JSON with object keys sorted recursively, so equal arguments always give equal text. */
        fun canonical(element: JsonElement): String = when (element) {
            is JsonObject -> element.entries.sortedBy { it.key }
                .joinToString(",", "{", "}") { "\"" + it.key + "\":" + canonical(it.value) }
            is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
            is JsonPrimitive -> element.toString()
        }
    }
}
