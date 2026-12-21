package com.aether.app.agent

import android.app.NotificationManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aether.app.AgentService
import com.aether.app.AetherApp

/**
 * Resolves agent prompts straight from notification action buttons by calling
 * the exact [RunManager] completors the in-app cards use, so resolution
 * semantics (stale-tap no-ops, remember-for-session allowlist, environment
 * install flow) stay identical wherever the answer comes from.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getStringExtra(AgentService.EXTRA_SESSION_ID) ?: return
        // Drop the alert up front so a resolved prompt can't linger; if this
        // broadcast lost a race with an in-app answer, cancelling is still right.
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(sessionId, AgentService.ALERT_NOTIFICATION_ID)

        val runManager = (context.applicationContext as? AetherApp)?.container?.runManager ?: return

        when (intent.action) {
            ACTION_APPROVE, ACTION_APPROVE_ALWAYS -> {
                // Resolve exactly the request that was checked: a newer request with another call id is not touched.
                val state = runManager.live(sessionId).value
                val pending = state.pendingApproval
                val turnId = state.turnId
                if (pending != null && turnId != null && !needsAppReview(pending)) {
                    runManager.respondToRemoteApproval(sessionId, turnId, pending.call.id, true,
                        remember = intent.action == ACTION_APPROVE_ALWAYS)
                }
            }
            ACTION_DENY -> runManager.deny(sessionId)
            ACTION_ENV_INSTALL -> runManager.approveEnvironmentInstall(sessionId)
            ACTION_ENV_SKIP -> runManager.denyEnvironmentInstall(sessionId)
            ACTION_ANSWER -> {
                val fromQuickReply = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_REPLY_TEXT)?.toString()?.trim().orEmpty()
                val fromButton = intent.getStringExtra(EXTRA_ANSWER_TEXT)?.trim().orEmpty()
                val answer = fromQuickReply.ifEmpty { fromButton }
                if (answer.isNotEmpty()) runManager.answerQuestion(sessionId, answer)
            }
        }
    }

    companion object {
        /** Longest preview a notification or message can be trusted to show in full. */
        const val MAX_REMOTE_PREVIEW = 2_000

        /** Approvals that must be reviewed in the app: automations, and anything too long to show in full remotely. */
        fun needsAppReview(request: com.aether.app.agent.ApprovalRequest): Boolean =
            request.grantKey.startsWith("automation:") || (request.diffPreview?.length ?: 0) > MAX_REMOTE_PREVIEW ||
                request.call.argumentsJson.length > MAX_REMOTE_PREVIEW

        const val ACTION_APPROVE = "com.aether.app.action.APPROVE"
        const val ACTION_APPROVE_ALWAYS = "com.aether.app.action.APPROVE_ALWAYS"
        const val ACTION_DENY = "com.aether.app.action.DENY"
        const val ACTION_ENV_INSTALL = "com.aether.app.action.ENV_INSTALL"
        const val ACTION_ENV_SKIP = "com.aether.app.action.ENV_SKIP"
        const val ACTION_ANSWER = "com.aether.app.action.ANSWER"

        /** Predefined ask_user option carried verbatim on the button's intent. */
        const val EXTRA_ANSWER_TEXT = "answer_text"

        /** RemoteInput key for free-text answers typed into the notification. */
        const val KEY_REPLY_TEXT = "reply_text"
    }
}
