package com.aether.app.automation

import com.aether.app.events.AppEvents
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Starts the foreground service that keeps watches alive in the background. It is never
 * stopped from here: the service watches [EventWatchController.serviceWanted] and ends
 * itself once it has called startForeground, so a quick 1 to 0 cannot crash it.
 */
interface EventServiceControl {
    fun start()
}

/** An event whose sinks all returned, reported by [EventWatchController.delivered]. */
data class DeliveredEvent(val server: String, val event: String, val eventId: String)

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
    /** Per MCP server name, a value that changes when its config or auth state changes; ended watches of it restart. */
    private val serverStates: Flow<Map<String, String>> = emptyFlow(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    private class Running(val spec: EventWatchSpec, val automations: AtomicReference<List<String>>, val job: Job)

    private val lock = Any()
    private val watches = HashMap<String, Running>()
    private val _watchCount = MutableStateFlow(0)
    private val _ended = MutableStateFlow<Map<String, String>>(emptyMap())
    private val _overflow = MutableStateFlow<List<EventWatchSpec>>(emptyList())
    private val _ready = MutableStateFlow(false)
    private val _appWatchCount = MutableStateFlow(0)
    private val _delivered = MutableSharedFlow<DeliveredEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _serviceWanted = MutableStateFlow<Boolean?>(null)
    private var supervisor: Job? = null
    private var lastPlan: WatchPlan? = null
    private var lastServerStates: Map<String, String>? = null

    /** Number of watches that are running (ended ones do not count). */
    val watchCount: StateFlow<Int> = _watchCount

    /** Running watches of the built-in server `aether`; a worker waits for that many bus subscribers before it publishes. */
    val appWatchCount: StateFlow<Int> = _appWatchCount

    /** True once the first reconcile after [start] is done. Never goes back to false. */
    val watchesReady: StateFlow<Boolean> = _ready

    /** Reports every event after the sinks of all its automations returned (the hand-off point; no replay). */
    val delivered: SharedFlow<DeliveredEvent> = _delivered

    /**
     * What the foreground service should do: null until the first reconcile is done (counts before
     * that say nothing), then whether the setting is on and at least one watch runs.
     */
    val serviceWanted: StateFlow<Boolean?> = _serviceWanted

    /**
     * Watch key to the reason it ended; such a watch restarts when no automation uses it and one does again,
     * or when its server's config or auth state changes.
     */
    val endedWatches: StateFlow<Map<String, String>> = _ended

    /** Specs that exceeded [MAX_WATCHES] (MCP) or [MAX_APP_WATCHES] (app events) and are not watched. */
    val overflowSpecs: StateFlow<List<EventWatchSpec>> = _overflow

    fun start() {
        synchronized(lock) {
            if (supervisor != null) return
            supervisor = scope.launch {
                launch {
                    tasks.collect {
                        reconcile(plan(it))
                        _ready.value = true
                    }
                }
                launch { serverStates.collect { onServerStates(it) } }
                launch {
                    combine(listenerServiceEnabled, watchCount, _ready) { enabled, count, ready ->
                        if (!ready) null else enabled && count > 0
                    }.collect {
                        _serviceWanted.value = it
                        // Not de-duplicated: every change is another try if an earlier start was refused.
                        if (it == true) service.start()
                    }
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
        // The service sees this and stops itself; cancelling the jobs released the MCP listeners.
        _serviceWanted.value = false
    }

    /** Server config or auth state changed: watches that ended for that server get another chance. */
    private fun onServerStates(states: Map<String, String>) {
        synchronized(lock) {
            if (supervisor == null) return
            val previous = lastServerStates
            lastServerStates = states
            if (previous == null) return
            val ended = _ended.value
            val retry = watches.filter { (key, running) ->
                key in ended && previous[running.spec.server] != states[running.spec.server]
            }.keys
            if (retry.isEmpty()) return
            // The position stays in the store: the restarted watch continues from it.
            retry.forEach { watches.remove(it)?.job?.cancel() }
            _ended.update { it - retry }
            lastPlan?.let { reconcileLocked(it, mutableListOf()) }
        }
    }

    private fun reconcile(plan: WatchPlan) {
        val dropped = mutableListOf<Pair<String, Job>>()
        synchronized(lock) {
            if (supervisor == null) return
            lastPlan = plan
            reconcileLocked(plan, dropped)
        }
        // A watch nobody needs forgets its position; wait for its last write first.
        dropped.forEach { (key, job) ->
            scope.launch {
                job.cancelAndJoin()
                // A watch added again meanwhile keeps its position.
                synchronized(lock) { if (key !in watches) store.remove(key) }
            }
        }
    }

    /** Caller holds [lock]. Watches nobody needs any more are removed and added to [dropped]. */
    private fun reconcileLocked(plan: WatchPlan, dropped: MutableList<Pair<String, Job>>) {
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

    private fun refreshCount() {
        synchronized(lock) {
            val live = watches.filter { (key, _) -> key !in _ended.value }.values
            _watchCount.value = live.size
            _appWatchCount.value = live.count { it.spec.server == AppEvents.SERVER }
        }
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
                        _delivered.tryEmit(DeliveredEvent(spec.server, spec.event, e.eventId))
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

        /** Cap for the built-in `aether` app events, separate from [MAX_WATCHES]. */
        const val MAX_APP_WATCHES = 8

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

        /**
         * Groups eligible automations by spec key (oldest automations first). MCP watches and built-in app
         * watches have separate caps: the first [max] MCP groups and the first [maxApp] app groups get a watch.
         */
        fun plan(tasks: List<AutomationTask>, max: Int = MAX_WATCHES, maxApp: Int = MAX_APP_WATCHES): WatchPlan {
            val groups = LinkedHashMap<String, Pair<EventWatchSpec, MutableList<String>>>()
            tasks.sortedWith(compareBy<AutomationTask>({ it.createdAt }, { it.id })).forEach { task ->
                val spec = specOf(task) ?: return@forEach
                groups.getOrPut(specKey(spec)) { spec to mutableListOf() }.second += task.id
            }
            val all = groups.map { (key, value) -> WatchGroup(key, value.first, value.second.toList()) }
            var mcpCount = 0
            var appCount = 0
            val (kept, over) = all.partition { group ->
                if (group.spec.server == AppEvents.SERVER) appCount++ < maxApp else mcpCount++ < max
            }
            return WatchPlan(kept, over)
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
