package com.aether.app.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.work.*
import com.aether.app.AetherApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

class AutomationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val app = applicationContext as? AetherApp ?: return Result.failure()
        if (!app.container.runtimePolicy.canRun()) return Result.retry()
        val manager = app.container.automation
        val task = manager.repository.task(taskId) ?: return Result.success()
        // Work enqueued by older builds has no kind: scheduled ones are timer fires, the rest manual runs.
        val kind = inputData.getString(KEY_KIND) ?: if (inputData.getBoolean("scheduled", false)) KIND_DUE else KIND_RUN
        if (kind == KIND_DUE && task.effectiveLifecycle != AutomationLifecycle.ACTIVE) return Result.success()
        if (!manager.connection.value.allows(task)) return Result.retry()
        try {
            setForeground(getForegroundInfo())
            val outcome = app.container.runtimePolicy.whileAllowed { coroutineScope {
                val connectionGuard = launch {
                    manager.connection.first { !it.allows(task) }
                    throw AutomationConnectionLost()
                }
                try {
                    if (kind == KIND_WAKE) manager.agentWake.retryPending(taskId)
                    else manager.runner.fire(taskId, if (kind == KIND_DUE) FireSource.DUE else FireSource.MANUAL,
                        due = inputData.getLong(KEY_DUE, -1L).takeIf { it >= 0 },
                        occurrence = inputData.getString(KEY_OCCURRENCE)
                            ?: task.activeRun?.occurrence ?: task.nextRunAt?.toString() ?: id.toString())
                } finally { connectionGuard.cancel() }
            } }
            return if (outcome == AutomationOutcome.RETRY) Result.retry() else Result.success()
        } catch (_: com.aether.app.BackgroundExecutionDisabled) {
            return Result.retry()
        } catch (e: AutomationConnectionLost) {
            return Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            manager.repository.updateTask(taskId) { it.copy(lastStatus = AutomationStatus.BLOCKED,
                lastMessage = "Could not start in the background. Open the app and retry.") }
            // A timer fire or queued wake must stay armed: failing here would end the chain until the next app start.
            return if (kind == KIND_DUE || kind == KIND_WAKE) Result.retry()
            else Result.failure(workDataOf("error" to (e.message ?: "Automation could not start")))
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("automations", "Automations", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(applicationContext, "automations")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("Aether automation")
            .setContentText("Working on your saved task")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Pause", PendingIntent.getBroadcast(applicationContext,
                id.hashCode(), Intent(applicationContext, AutomationActionReceiver::class.java)
                    .setAction("pause-$id").putExtra(KEY_TASK_ID, inputData.getString(KEY_TASK_ID)),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
        return ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_OCCURRENCE = "occurrence"
        const val KEY_KIND = "kind"
        const val KEY_DUE = "due"
        const val KIND_DUE = "due"
        const val KIND_RUN = "run"
        const val KIND_WAKE = "wake"
    }
}
