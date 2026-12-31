package com.unera.social.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.unera.social.data.MessagesApiService
import com.unera.social.data.UserSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles background notification actions (e.g., Decline) on incoming calls
 * without forcing the user out of whatever other app they are using.
 */
class IncomingCallActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != IncomingCallCoordinator.ACTION_DECLINE_CALL &&
            action != IncomingCallCoordinator.ACTION_HANGUP_CALL
        ) return

        val callId = intent.getStringExtra(IncomingCallCoordinator.EXTRA_CALL_ID)?.trim().orEmpty()
        val callerId = intent.getLongExtra(IncomingCallCoordinator.EXTRA_CALLER_ID, 0L)
        val signalType = if (action == IncomingCallCoordinator.ACTION_HANGUP_CALL) "hangup" else "decline"

        IncomingRingtonePlayer.stop()
        IncomingCallNotificationManager.dismiss(context)
        if (action == IncomingCallCoordinator.ACTION_HANGUP_CALL) {
            ActiveCallForegroundService.stop(context)
        }
        if (callId.isNotBlank()) {
            IncomingCallCoordinator.emitCallCancelled(callId)
        }

        if (callId.isBlank()) return

        val appContext = context.applicationContext
        val uid = UserSessionManager.getUserId(appContext)
            .takeIf { it > 0L }
            ?: UserSessionManager.getSavedUser(appContext)?.id
            ?: 0L
        val token = UserSessionManager.getAuthToken(appContext)
        if (uid <= 0L) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                com.unera.social.data.calls.CallsApiService.sendSignal(
                    callId = callId,
                    toUserId = callerId,
                    type = signalType,
                    payload = null,
                    userId = uid,
                    token = token,
                    maxRetries = 2
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
