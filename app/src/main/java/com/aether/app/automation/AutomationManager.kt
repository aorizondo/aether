package com.aether.app.automation

import androidx.work.*
import com.aether.app.AppContainer
import com.aether.app.RunResultNotification
import com.aether.app.RunResultNotifications
import com.aether.app.agent.AgentMode
import com.aether.app.agent.PermissionMode
import com.aether.app.codemode.CodeRunner
import com.aether.app.core.Role
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import java.time.ZonedDateTime

/** Scheduled automations are best effort: Android may defer work while idle. */
class AutomationManager(private val c: AppContainer) {
    val repository = AutomationRepository(c.appContext)
    private val work get() = WorkManager.getInstance(c.appContext)
    /** Held while a project is being removed; a fire that finds it locked retries later. */
    internal val gate = Mutex()
    internal val network = AutomationNetwork(c.appContext)
    internal val connection get() = network.state
    /** Publishes automation.finished (repowiki/81-app-events.md); set by AppContainer. */
    var appEvents: com.aether.app.events.AppEventEmitter = com.aether.app.events.AppEventEmitter.None
    internal val scheduler = AutomationScheduler(c, repository)
    private val setup = AutomationRunSetup(c)
    internal val agentWake = AgentWake(c, repository, scheduler, setup)
    internal val runner = AutomationRunner(c, this)
    private val dispatcher = AutomationEventDispatcher(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Late-bound by the app wiring; null means Code Mode is unavailable and code automations fail with a message. */
    @Volatile var codeRunner: CodeRunner? = null
    val eventSink: AutomationEventSink get() = dispatcher
    val waker: AgentWaker get() = agentWake

    /** Stamps legacy automations once (they were approved when created) and re-arms the unified scheduler. */
    internal val migration: Job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            val stamped = repository.legacyStamped()
            for (task in repository.tasks.value) {
                if (needsLegacyApprovalStamp(task, stamped)) {
                    repository.updateTask(task.id) { if (it.approval == null) it.copy(approval = approvalFor(it, System.currentTimeMillis())) else it }
                }
            }
            // Only once: a later decline() clears the approval on purpose and must not be undone at the next start.
            if (!stamped) repository.markLegacyStamped()
            scheduler.rescheduleAll()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed migration must not stop runs; the next app start tries again.
        }
    }

    init { migration.start() }

    private fun summaryOf(task: AutomationTask): String {
        val action = task.effectiveAction
        val what = when (action.type) {
            ActionType.PROMPT -> "sends a prompt"
            ActionType.CODE -> "runs code" + if (action.tools.isEmpty()) "" else " (tools: ${action.tools.joinToString()})"
            ActionType.SHELL -> "runs: " + (action.command ?: "").take(120)
        }
        return AutomationSpec.describe(task.effectiveTrigger, ZoneId.systemDefault()) + " · " + what
    }

    private fun approvalFor(task: AutomationTask, now: Long) =
        AutomationApproval(AutomationFingerprint.of(task), now, summaryOf(task))

    private fun validate(task: AutomationTask, now: Long) {
        val action = task.effectiveAction
        require(task.title.isNotBlank() && (task.prompt.isNotBlank() || task.action != null)) { "Give this automation a title and instructions." }
        require(task.hour in 0..23 && task.minute in 0..59)
        // A pending plugin automation has no model yet; approve() fills or requires one before it can become active.
        val pending = task.effectiveLifecycle == AutomationLifecycle.PENDING_APPROVAL
        require(pending || !task.needsModel() || (!task.providerId.isNullOrBlank() && !task.model.isNullOrBlank())) { "Choose a model for this automation." }
        task.githubPush?.let {
            require(it.remoteUrl == com.aether.app.github.gitHubRepositoryUrl(it.remoteUrl) && it.branch.isNotBlank() && it.commitMessage.isNotBlank()) {
                "Choose a GitHub repository, branch and commit message."
            }
        }
        when (action.type) {
            ActionType.PROMPT -> require(!action.prompt.isNullOrBlank() || task.prompt.isNotBlank()) { "The prompt is empty." }
            ActionType.CODE -> require(!action.code.isNullOrBlank()) { "The code is empty." }
            ActionType.SHELL -> require(!action.command.isNullOrBlank()) { "The command is empty." }
        }
        task.permissionMode?.let { mode ->
            require(PermissionMode.values().any { it.name == mode }) { "Unknown permission mode \"$mode\"." }
        }
        val trigger = task.effectiveTrigger
        val active = task.effectiveLifecycle == AutomationLifecycle.ACTIVE
        when (trigger.type) {
            TriggerType.MANUAL -> Unit
            TriggerType.AT -> if (active) {
                val at = requireNotNull(trigger.at) { "Choose a date and time." }
                require(at > now) { "Scheduled time must be in the future." }
            }
            TriggerType.EVERY -> require((trigger.everyMinutes ?: 0) >= AutomationSpec.MIN_EVERY_MINUTES) {
                "Repeat at least every ${AutomationSpec.MIN_EVERY_MINUTES} minutes."
            }
            TriggerType.CRON -> {
                val cron = CronExpression.parse(requireNotNull(trigger.cron) { "Choose a cron schedule." })
                val zone = trigger.tz?.let { ZoneId.of(it) } ?: ZoneId.systemDefault()
                AutomationSpec.cronTooFrequent(cron, zone)?.let { throw IllegalArgumentException(it) }
            }
            TriggerType.EVENT -> {
                require(!trigger.server.isNullOrBlank() && !trigger.event.isNullOrBlank()) {
                    "Choose the MCP server and event to listen to."
                }
                // Covers user, agent and plugin saves of the built-in app events.
                if (trigger.server == com.aether.app.events.AppEvents.SERVER) {
                    com.aether.app.events.AppEventCatalog.validate(trigger.event.orEmpty(), trigger.args)
                }
            }
        }
    }

    fun save(task: AutomationTask) {
        val now = System.currentTimeMillis()
        validate(task, now)
        var prepared = task
        // User and agent creation paths already went through the user; plugin automations wait for approve().
        if (task.source?.kind != SourceKind.PLUGIN) {
            if (task.approval?.fingerprint != AutomationFingerprint.of(task)) prepared = prepared.copy(approval = approvalFor(task, now))
        } else if (task.effectiveLifecycle == AutomationLifecycle.ACTIVE && task.approval?.fingerprint != AutomationFingerprint.of(task)) {
            prepared = prepared.copy(lifecycle = AutomationLifecycle.PENDING_APPROVAL)
        }
        prepared = prepared.copy(enabled = prepared.effectiveLifecycle == AutomationLifecycle.ACTIVE)
        var previous: AutomationTask? = null
        fun merge(old: AutomationTask): AutomationTask {
            previous = old
            require(old.activeRun == null || run {
                old.prompt == prepared.prompt && old.projectId == prepared.projectId && old.targetSessionId == prepared.targetSessionId &&
                    old.providerId == prepared.providerId && old.model == prepared.model
            }) { "Cancel the unfinished run before changing its instructions or destination." }
            // Changed trigger or action is new content: its state, counters and failures start over.
            val sameContent = old.effectiveTrigger == prepared.effectiveTrigger && old.effectiveAction == prepared.effectiveAction
            return prepared.copy(activeRun = old.activeRun, lastStatus = old.lastStatus, lastMessage = old.lastMessage,
                lastRunAt = old.lastRunAt, lastSessionId = old.lastSessionId, lastFinishedOccurrence = old.lastFinishedOccurrence,
                state = if (sameContent) old.state else null, runCount = if (sameContent) old.runCount else 0,
                failures = if (sameContent) old.failures else 0, lastOutcome = old.lastOutcome,
                lastOutput = old.lastOutput, pendingWake = old.pendingWake,
                finishedOccurrences = old.finishedOccurrences, startedOccurrence = old.startedOccurrence,
                // A changed trigger starts a new schedule; an unchanged one keeps its phase.
                nextRunAt = if (old.effectiveTrigger == prepared.effectiveTrigger) old.nextRunAt else null)
        }
        val saved = repository.updateTask(task.id, ::merge) ?: prepared.also { repository.save(it) }
        if (saved.effectiveLifecycle == AutomationLifecycle.ACTIVE && AutomationTiming.isExpired(saved.expiresAt, now)) {
            repository.updateTask(saved.id) { it.copy(lifecycle = AutomationLifecycle.DONE, enabled = false, nextRunAt = null,
                lastOutcome = FireOutcome.EXPIRED, lastMessage = "Expired.") }
            scheduler.cancelDue(saved.id)
            return
        }
        // An unchanged schedule keeps its pending (possibly overdue, waiting for network) work instead of replacing it.
        val unchanged = previous?.let { it.nextRunAt != null && it.effectiveTrigger == saved.effectiveTrigger && it.unmeteredOnly == saved.unmeteredOnly } == true
        if (saved.effectiveLifecycle == AutomationLifecycle.ACTIVE) scheduler.schedule(saved,
            policy = if (unchanged) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
        else { scheduler.cancelDue(saved.id); if (saved.nextRunAt != null) repository.updateTask(saved.id) { it.copy(nextRunAt = null) } }
    }

    /** Applies [edit], activates the automation and records an approval for exactly what will run. Null when [id] is unknown. */
    fun approve(id: String, expectedFingerprint: String? = null, edit: (AutomationTask) -> AutomationTask = { it }): AutomationTask? {
        val current = repository.task(id) ?: return null
        // Refuse content that changed (for example a plugin sync) after the user looked at it.
        if (expectedFingerprint != null && AutomationFingerprint.of(current) != expectedFingerprint) {
            throw AutomationChangedException("This automation changed after you reviewed it. Review it again before approving.")
        }
        var edited = edit(current).copy(id = id)
        if (edited.needsModel() && (edited.providerId.isNullOrBlank() || edited.model.isNullOrBlank())) {
            val choice = defaultModelChoice() ?: throw IllegalArgumentException("Choose a model for this automation.")
            edited = edited.copy(providerId = choice.providerId, model = choice.model)
        }
        save(edited.copy(syncPausedReason = null, lifecycle = AutomationLifecycle.ACTIVE, enabled = true, approval = approvalFor(edited, System.currentTimeMillis())))
        return repository.task(id)
    }

    /** The model the chat composer would use now, or null when no provider is configured. */
    private fun defaultModelChoice(): com.aether.app.data.ChatModelChoice? = runBlocking(Dispatchers.IO) {
        com.aether.app.data.ChatModelSelection.from(c.settings.settings.first(), c.providers.providers.first()).active
    }

    fun decline(id: String) {
        scheduler.cancel(id)
        repository.updateTask(id) { it.copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null,
            nextRunAt = null, pendingWake = null, syncPausedReason = null) }
    }

    fun runNow(id: String) {
        val task = repository.task(id) ?: return
        repository.updateTask(id) { it.copy(lastStatus = AutomationStatus.QUEUED, lastFinishedOccurrence = null,
            lastMessage = if (connection.value.allows(task)) "Waiting to start" else connection.value.waitingMessage(task))
        }
        work.enqueueUniqueWork(AutomationScheduler.runName(id), ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AutomationWorker>()
                .setInputData(workDataOf(AutomationWorker.KEY_TASK_ID to id, AutomationWorker.KEY_KIND to AutomationWorker.KIND_RUN,
                    AutomationWorker.KEY_OCCURRENCE to (task.activeRun?.occurrence ?: java.util.UUID.randomUUID().toString())))
                .setConstraints(scheduler.constraints(task))
                .build())
    }

    fun cancel(id: String) {
        scheduler.cancel(id)
        repository.task(id)?.let { task ->
            task.activeRun?.let { active ->
                if (c.runManager.controls.flow(active.sessionId).value.automationRunId == active.id) c.runManager.stop(active.sessionId)
                repository.updateHistory(active.historyId) { it.copy(status = AutomationStatus.CANCELLED,
                    message = "Cancelled", finishedAt = System.currentTimeMillis()) }
            }
            repository.updateTask(id) { it.copy(enabled = false, lifecycle = deactivated(it), nextRunAt = null, activeRun = null,
                pendingWake = null, lastStatus = AutomationStatus.CANCELLED, lastMessage = "Cancelled") }
        }
    }

    fun delete(id: String) { cancel(id); repository.delete(id) }

    /** Active becomes paused; done and pending approval stay what they are. */
    private fun deactivated(task: AutomationTask): AutomationLifecycle? =
        task.lifecycle?.let { if (it == AutomationLifecycle.ACTIVE) AutomationLifecycle.PAUSED else it }

    /** Do not race a worker creating chats or publishing a result during project removal. */
    internal suspend fun <T> withIdleAutomations(action: suspend () -> T): T {
        val message = "Wait for the running automation to finish before deleting a project."
        check(gate.tryLock()) { message }
        val held = mutableListOf<Mutex>()
        try {
            for (lock in runner.mutexes()) {
                check(lock.tryLock()) { message }
                held += lock
            }
            return action()
        } finally {
            held.forEach { it.unlock() }
            gate.unlock()
        }
    }

    fun pause(id: String) {
        work.cancelUniqueWork(AutomationScheduler.runName(id))
        scheduler.cancelDue(id)
        repository.task(id)?.let { task ->
            repository.updateTask(id) { it.copy(enabled = false, lifecycle = deactivated(it), nextRunAt = null, pendingWake = null,
                lastStatus = AutomationStatus.PAUSED, lastMessage = "Paused") }
        }
    }

    fun resumeSchedule(id: String) {
        val task = repository.task(id) ?: return
        if (task.effectiveLifecycle == AutomationLifecycle.PENDING_APPROVAL) return
        val trigger = task.effectiveTrigger
        if (task.activeRun != null || trigger.type == TriggerType.AT && (trigger.at ?: 0) <= System.currentTimeMillis()) {
            repository.updateTask(id) { it.copy(enabled = true, lifecycle = it.lifecycle?.let { AutomationLifecycle.ACTIVE }) }
            runNow(id)
        } else {
            repository.updateTask(id) { it.copy(lastStatus = AutomationStatus.IDLE, lastMessage = null) }
            save(requireNotNull(repository.task(id)).copy(enabled = true, lifecycle = task.lifecycle?.let { AutomationLifecycle.ACTIVE }))
        }
    }

    internal suspend fun execute(id: String, scheduled: Boolean = false, occurrence: String = java.util.UUID.randomUUID().toString()): AutomationOutcome = runner.mutex(id).withLock {
        val task = repository.task(id) ?: return@withLock AutomationOutcome.DONE
        if (scheduled && !task.enabled || task.lastFinishedOccurrence == occurrence) return@withLock AutomationOutcome.DONE
        if (scheduled && task.activeRun == null && task.nextRunAt?.let { it > System.currentTimeMillis() } == true) {
            return@withLock AutomationOutcome.RETRY
        }
        if (task.activeRun != null && task.activeRun.occurrence != occurrence) return@withLock AutomationOutcome.DONE
        fun waiting(message: String): AutomationOutcome {
            repository.updateTask(id) { if (it.lastStatus == AutomationStatus.CANCELLED) it else
                it.copy(lastStatus = AutomationStatus.QUEUED, lastMessage = message) }
            return AutomationOutcome.RETRY
        }
        if (!connection.value.allows(task)) return@withLock waiting(connection.value.waitingMessage(task))
        val destination = task.activeRun?.sessionId ?: task.targetSessionId
        if (destination != null && c.runManager.isRunning(destination)) return@withLock waiting("Waiting for this chat to finish")
        if (destination != null && task.activeRun == null && c.runManager.controls.flow(destination).value.resumable) {
            return@withLock waiting("Waiting for this chat to finish")
        }
        var run = task.activeRun
        var resultPreview: String? = null
        var runKey: String? = null
        fun status(value: AutomationStatus, message: String?, finished: Boolean = false) {
            val active = run
            val updated = repository.updateTask(id) { current ->
                if (current.lastStatus == AutomationStatus.CANCELLED && !current.enabled) return@updateTask current
                val terminal = finished && value != AutomationStatus.BLOCKED && value != AutomationStatus.FAILED
                current.copy(lastStatus = value, lastMessage = message,
                    lastRunAt = active?.startedAt ?: current.lastRunAt, lastSessionId = active?.sessionId ?: current.lastSessionId,
                    activeRun = if (terminal) null else current.activeRun,
                    lastFinishedOccurrence = if (finished) occurrence else current.lastFinishedOccurrence,
                    enabled = if (finished && current.schedule == AutomationSchedule.ONCE) false else current.enabled,
                    nextRunAt = if (finished && current.schedule == AutomationSchedule.ONCE) null else current.nextRunAt)
            } ?: return
            if (updated.lastStatus == AutomationStatus.CANCELLED && value != AutomationStatus.CANCELLED) return
            active?.let { state ->
                repository.updateHistory(state.historyId) { it.copy(status = value, message = message,
                    finishedAt = if (finished) System.currentTimeMillis() else null) }
                if (finished) runCatching {
                    RunResultNotifications.post(c.appContext, RunResultNotification(state.sessionId, task.title,
                        value == AutomationStatus.COMPLETED || value == AutomationStatus.PASSED,
                        (resultPreview ?: message ?: "Run finished").take(4000),
                        notificationTitle = if (value == AutomationStatus.COMPLETED || value == AutomationStatus.PASSED)
                            "Scheduled task done" else "Scheduled task needs attention"))
                }
            }
        }
        fun saveRun(next: AutomationRun) {
            run = next
            repository.updateTask(id) {
                check(it.lastStatus != AutomationStatus.CANCELLED) { "Schedule was cancelled" }
                it.copy(activeRun = next, lastSessionId = next.sessionId)
            }
        }
        var finished = false
        try {
            val fs = setup.workspaceFor(task)
            setup.validateTarget(task, destination)
            if (run == null) {
                val sid = destination ?: setup.createChat(task)
                val state = AutomationRun(occurrence = occurrence, sessionId = sid)
                saveRun(state)
            }
            val state = requireNotNull(run)
            if (repository.history.value.none { it.id == state.historyId }) {
                repository.addHistory(AutomationHistoryEntry(id = state.historyId, taskId = id, title = task.title,
                    providerId = task.providerId, model = task.model, sessionId = state.sessionId,
                    startedAt = state.startedAt, status = AutomationStatus.RUNNING))
            }
            val session = requireNotNull(run).sessionId
            status(AutomationStatus.RUNNING, "Preparing workspace")
            if (task.githubPush != null) {
                // A push interrupted after contacting GitHub has an unknown outcome: require review.
                check(!requireNotNull(run).agentStarted) { "The previous push was interrupted. Check GitHub before running it again." }
                saveRun(requireNotNull(run).copy(agentStarted = true))
                val result = c.githubRepositories.pushPreset(fs, task.githubPush)
                c.sessions.addMessage(session, com.aether.app.core.ChatMessage(role = Role.ASSISTANT, text = result))
                resultPreview = result
                status(AutomationStatus.PASSED, result, true)
                finished = true
                return@withLock AutomationOutcome.DONE
            }
            setup.checkTrust(fs)
            val settings = c.settings.settings.first()
            val resolved = setup.resolveModel(task)
            val provider = resolved.provider
            val model = resolved.model
            val key = resolved.key
            runKey = key
            val attempts = if (task.checkCommand.isBlank()) 1 else task.maxAttempts.coerceIn(1, 20)
            while (requireNotNull(run).attempt <= attempts) {
                currentCoroutineContext().ensureActive()
                val active = requireNotNull(run)
                val saved = c.runManager.controls.flow(session).value
                check(!active.checking || saved.automationRunId == active.id) { "This chat has moved on. Open it to review the schedule." }
                if (!active.checking) {
                    when (automationRecovery(active, saved)) {
                        AutomationRecovery.START -> {
                            c.runManager.startRun(session, task.prompt + active.feedback +
                                "\n\nWork autonomously toward this task. Run the actual checks and fix failures. " +
                                "Do not weaken tests to make them pass. Report evidence and any unresolved blockers.",
                                emptyList(), provider.copy(model = model), key, unattendedPermissionMode(settings.permissionMode.name, task), AgentMode.ACT,
                                settings.maxOutputTokens, settings.maxContextTokens, settings.thinkingLevel, settings.maxIterations,
                                workspaceOverride = fs, notifyOnFinish = false, onlyIfIdle = true, automationRunId = active.id)
                            saveRun(active.copy(agentStarted = true))
                        }
                        AutomationRecovery.RESUME -> c.runManager.resumeTask(session, key, active.id, notifyOnFinish = false,
                            permissionMode = unattendedPermissionMode(settings.permissionMode.name, task))
                        AutomationRecovery.FINISHED -> Unit
                        AutomationRecovery.CANCELLED -> {
                            status(AutomationStatus.CANCELLED, "Stopped in chat", true); finished = true
                            return@withLock AutomationOutcome.DONE
                        }
                        AutomationRecovery.REVIEW -> error("This chat has moved on. Open it to review the interrupted schedule.")
                    }
                    var previous: String? = null
                    while (c.runManager.isRunning(session)) {
                        val live = c.runManager.live(session).value
                        val message = c.runManager.actionText(live)
                        if (message != previous) {
                            status(if (live.pendingApproval != null || live.pendingQuestion != null || live.pendingEnvironment != null)
                                AutomationStatus.BLOCKED else AutomationStatus.RUNNING, message)
                            previous = message
                        }
                        delay(250)
                    }
                    val record = c.runManager.controls.flow(session).value
                    check(record.automationRunId == active.id) { "This chat has moved on. Open it to review the schedule." }
                    val live = c.runManager.live(session).value
                    if (live.cancelled) {
                        status(AutomationStatus.CANCELLED, "Stopped in chat", true); finished = true
                        return@withLock AutomationOutcome.DONE
                    }
                    check(record.status == "idle" && live.error == null) { record.reason ?: live.error ?: "Open this chat to continue the task." }
                    resultPreview = c.sessions.messages(session).lastOrNull { it.role == Role.ASSISTANT }?.text?.trim()?.take(4000)
                    if (task.checkCommand.isBlank()) {
                        status(AutomationStatus.COMPLETED, resultPreview ?: "Run finished", true); finished = true
                        return@withLock AutomationOutcome.DONE
                    }
                    saveRun(requireNotNull(run).copy(checking = true))
                }
                status(AutomationStatus.RUNNING, "Verifying result · attempt ${active.attempt} of $attempts")
                val check = c.deviceAccess.traceTool(task.projectId, session) { com.aether.app.tools.ShellTool(c.linuxEnv, c.shellRouter).execute(
                    kotlinx.serialization.json.buildJsonObject {
                        put("command", kotlinx.serialization.json.JsonPrimitive(task.checkCommand))
                        put("timeout_seconds", kotlinx.serialization.json.JsonPrimitive(600))
                    }, com.aether.app.tools.ToolContext(fs, sessionId = session)) }
                c.sessions.addMessage(session, com.aether.app.core.ChatMessage(role = Role.USER,
                    text = "Automation success check: ${task.checkCommand}\n${check.output}"))
                if (check.ok) {
                    status(AutomationStatus.PASSED, "Success check passed.\n" + check.output.takeLast(3500), true); finished = true
                    return@withLock AutomationOutcome.DONE
                }
                if (active.attempt == attempts) error("Success check still fails after $attempts attempts.\n" + check.output.takeLast(3500))
                saveRun(active.copy(id = java.util.UUID.randomUUID().toString(), attempt = active.attempt + 1,
                    agentStarted = false, checking = false,
                    feedback = "\nThe success check still fails. Fix it and verify again:\n" + check.output.takeLast(12000)))
            }
            AutomationOutcome.DONE
        } catch (e: com.aether.app.agent.RunBusyException) {
            waiting("Waiting for this chat to finish")
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                run?.let { active ->
                    val record = c.runManager.controls.flow(active.sessionId).value
                    if (record.automationRunId == active.id && record.resumable) {
                        c.runManager.stopAndJoin(active.sessionId)
                        c.runManager.controls.update(active.sessionId) {
                            if (it.completed) it else it.copy(status = "interrupted", reason = "Scheduled task interrupted")
                        }
                    }
                }
                repository.task(id)?.takeIf { it.activeRun != null }?.let { current ->
                    status(if (current.enabled) AutomationStatus.QUEUED else AutomationStatus.PAUSED,
                        if (!current.enabled) "Paused" else if (!connection.value.allows(current)) connection.value.waitingMessage(current)
                        else "Interrupted · waiting to continue")
                }
            }
            throw e
        } catch (e: Exception) {
            run?.let { active ->
                if (c.runManager.controls.flow(active.sessionId).value.automationRunId == active.id) c.runManager.stopAndJoin(active.sessionId)
            }
            val message = if (task.githubPush != null) c.github.safeMessage(e) else e.message ?: "Could not start task"
            status(AutomationStatus.BLOCKED, message, true); finished = true
            AutomationOutcome.DONE
        } finally {
            if (finished && repository.task(id)?.lastStatus in listOf(AutomationStatus.COMPLETED, AutomationStatus.PASSED)) {
                val active = run
                val key = runKey
                if (active != null && key != null) c.runManager.finishScheduledRun(active.sessionId, active.id, key)
            }
            // Re-arming the next timer is the runner's job once a timer fire finishes.
        }
    }

    companion object {
        fun nextHourly(now: ZonedDateTime = ZonedDateTime.now()): Long =
            now.plusHours(1).toInstant().toEpochMilli()

        fun nextDaily(hour: Int, minute: Int, now: ZonedDateTime = ZonedDateTime.now()): Long {
            require(hour in 0..23 && minute in 0..59)
            var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
            if (!next.isAfter(now)) next = next.plusDays(1)
            return next.toInstant().toEpochMilli()
        }
    }
}

/** The stored automation no longer matches what the user reviewed. */
class AutomationChangedException(message: String) : IllegalStateException(message)
