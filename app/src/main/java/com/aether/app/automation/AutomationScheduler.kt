package com.aether.app.automation

import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.aether.app.AppContainer
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** Pure time arithmetic for automation triggers. No Android types, so it runs in JVM tests. */
internal object AutomationTiming {
    const val LATE_FLOOR_MS = 5 * 60_000L
    private const val MAX_CATCH_UP_SLOTS = 10_000

    class CatchUp(val nextDue: Long?, val skipped: Int)

    fun zoneOf(tz: String?, device: ZoneId): ZoneId =
        tz?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: device

    /** Next due strictly after [after] for [task]; EVERY keeps its phase from the last due or the creation time. */
    fun nextDue(task: AutomationTask, after: Long, device: ZoneId = ZoneId.systemDefault()): Long? =
        nextDue(task.effectiveTrigger, task.nextRunAt ?: task.createdAt, task.lastRunAt, after, device)

    /**
     * [origin] is the phase anchor of EVERY (a previous due or the creation time); [firedAt] is when the automation
     * last ran. An AT trigger that is overdue and has not fired is still returned so it runs once (as LATE).
     */
    fun nextDue(trigger: AutomationTrigger, origin: Long, firedAt: Long?, after: Long, device: ZoneId): Long? {
        return when (trigger.type) {
            TriggerType.MANUAL, TriggerType.EVENT -> null
            TriggerType.AT -> trigger.at?.takeIf { firedAt == null || firedAt < it }
            TriggerType.EVERY -> {
                val step = stepMs(trigger) ?: return null
                everyAfter(origin, step, after)
            }
            TriggerType.CRON -> cronAfter(trigger, after, device)
        }
    }

    private fun stepMs(trigger: AutomationTrigger): Long? =
        trigger.everyMinutes?.takeIf { it > 0 }?.let { it * 60_000L }

    private fun everyAfter(origin: Long, step: Long, after: Long): Long =
        if (after < origin) origin else origin + ((after - origin) / step + 1) * step

    private fun cronAfter(trigger: AutomationTrigger, after: Long, device: ZoneId): Long? {
        val cron = trigger.cron ?: return null
        return try {
            CronExpression.parse(cron)
                .next(ZonedDateTime.ofInstant(Instant.ofEpochMilli(after), zoneOf(trigger.tz, device)))
                ?.toInstant()?.toEpochMilli()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The gap between [due] and the following slot; null for triggers without a period. */
    fun intervalMs(trigger: AutomationTrigger, due: Long, device: ZoneId): Long? = when (trigger.type) {
        TriggerType.EVERY -> stepMs(trigger)
        TriggerType.CRON -> cronAfter(trigger, due, device)?.let { it - due }
        TriggerType.MANUAL, TriggerType.AT, TriggerType.EVENT -> null
    }

    fun lateThresholdMs(intervalMs: Long?): Long = maxOf(LATE_FLOOR_MS, (intervalMs ?: 0L) / 10)

    /** LATE when the run starts more than max(5 min, 10% of the interval) after its due time. */
    fun classify(due: Long?, now: Long, intervalMs: Long?): FireOutcome =
        if (due != null && now - due > lateThresholdMs(intervalMs)) FireOutcome.LATE else FireOutcome.FIRED

    /** The first slot after [now] and how many slots in (due, now] were missed. */
    fun catchUp(trigger: AutomationTrigger, due: Long, now: Long, device: ZoneId): CatchUp = when (trigger.type) {
        TriggerType.EVERY -> {
            val step = stepMs(trigger)
            if (step == null) CatchUp(null, 0) else {
                val missed = if (now > due) (now - due) / step else 0L
                CatchUp(everyAfter(due, step, now), missed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
        }
        TriggerType.CRON -> {
            var slot = due
            var skipped = 0
            var result: CatchUp? = null
            while (result == null) {
                val next = cronAfter(trigger, slot, device)
                result = when {
                    next == null -> CatchUp(null, skipped)
                    next > now -> CatchUp(next, skipped)
                    skipped >= MAX_CATCH_UP_SLOTS -> CatchUp(cronAfter(trigger, now, device), skipped)
                    else -> { skipped++; slot = next; null }
                }
            }
            result
        }
        TriggerType.MANUAL, TriggerType.AT, TriggerType.EVENT -> CatchUp(null, 0)
    }

    /**
     * Cold start: whether the work already queued for [pending] stays. It does when nothing is recorded, when the due
     * already passed (it still runs once), or when the recomputed due is the same; a changed zone or clock replaces it.
     */
    fun keepPendingWork(pending: Long?, computed: Long?, now: Long): Boolean =
        pending == null || computed == null || pending <= now || pending == computed

    fun isExpired(expiresAt: Long?, now: Long): Boolean = expiresAt != null && now >= expiresAt
}

/** WorkManager side of the unified scheduler: one chained one-time request per automation. */
internal class AutomationScheduler(private val c: AppContainer, private val repository: AutomationRepository) {
    private val work get() = WorkManager.getInstance(c.appContext)

    fun constraints(task: AutomationTask): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (task.unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build()

    /** Arms the next due of an ACTIVE, unexpired, time-triggered automation and stores it in nextRunAt. */
    fun schedule(task: AutomationTask, now: Long = System.currentTimeMillis(), policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE): Long? {
        val id = task.id
        work.cancelUniqueWork(legacyName(id))
        val live = task.effectiveLifecycle == AutomationLifecycle.ACTIVE && !AutomationTiming.isExpired(task.expiresAt, now)
        val computed = if (live) AutomationTiming.nextDue(task, now) else null
        // With KEEP, a pending due that already passed (waiting for the network, say) still runs once instead of being skipped.
        val pending = task.nextRunAt
        val due = if (policy == ExistingWorkPolicy.KEEP && computed != null && pending != null && pending <= now) pending else computed
        if (due == null) {
            work.cancelUniqueWork(dueName(id))
            if (task.nextRunAt != null) repository.updateTask(id) { it.copy(nextRunAt = null) }
            return null
        }
        if (task.nextRunAt != due) repository.updateTask(id) { it.copy(nextRunAt = due) }
        arm(task, due, now, policy)
        return due
    }

    private fun arm(task: AutomationTask, due: Long, now: Long, policy: ExistingWorkPolicy) {
        val id = task.id
        work.enqueueUniqueWork(dueName(id), policy,
            OneTimeWorkRequestBuilder<AutomationWorker>()
                .setInitialDelay((due - now).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(constraints(task))
                .setInputData(workDataOf(AutomationWorker.KEY_TASK_ID to id, AutomationWorker.KEY_KIND to AutomationWorker.KIND_DUE,
                    AutomationWorker.KEY_DUE to due, AutomationWorker.KEY_OCCURRENCE to due.toString()))
                .build())
    }

    /** Stops only the timer chain; a queued wake keeps retrying. */
    fun cancelDue(id: String) {
        work.cancelUniqueWork(dueName(id))
        work.cancelUniqueWork(legacyName(id))
    }

    fun cancel(id: String) {
        work.cancelUniqueWork(dueName(id))
        work.cancelUniqueWork(wakeName(id))
        work.cancelUniqueWork(runName(id))
        work.cancelUniqueWork(legacyName(id))
    }

    /** App start and migration: drops the legacy periodic work and arms every ACTIVE time-triggered automation. */
    fun rescheduleAll(now: Long = System.currentTimeMillis()) {
        for (task in repository.tasks.value) {
            work.cancelUniqueWork(legacyName(task.id))
            if (task.effectiveLifecycle != AutomationLifecycle.ACTIVE) continue
            // KEEP: work that already exists (maybe running right now) stays; a due that passed while the app was away
            // still runs once (as LATE) instead of being skipped. Finished or failed work is enqueued again. A due that
            // no longer matches the recomputed one (time zone or clock change) is replaced.
            val computed = if (AutomationTiming.isExpired(task.expiresAt, now)) null else AutomationTiming.nextDue(task, now)
            val keep = AutomationTiming.keepPendingWork(task.nextRunAt, computed, now)
            schedule(task, now, if (keep) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
        }
    }

    companion object {
        fun dueName(id: String) = "automation-due-$id"
        fun wakeName(id: String) = "automation-wake-$id"
        fun runName(id: String) = "automation-run-$id"
        fun legacyName(id: String) = "automation-schedule-$id"
    }
}
