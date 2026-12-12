package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.conduit.android.ConduitApp
import kotlinx.coroutines.launch

/**
 * Receives UnifiedPush distributor broadcasts (`NEW_ENDPOINT`, `UNREGISTERED`,
 * `REGISTRATION_FAILED`, and `MESSAGE`) without any third-party SDK.
 *
 * Incoming push messages pass straight through [PushNotifier.handle], which
 * opens `conduit_e2e` envelopes via [NotificationE2E] (with replay and
 * downgrade protection) or renders legacy JSON payloads when keyless.
 */
class UnifiedPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = UnifiedPushProtocol.parseEvent(
            action = intent.action,
            token = intent.getStringExtra(UnifiedPushProtocol.EXTRA_TOKEN),
            endpoint = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ENDPOINT),
            messageBytes = intent.getByteArrayExtra(UnifiedPushProtocol.EXTRA_BYTES_MESSAGE),
            messageText = intent.getStringExtra(UnifiedPushProtocol.EXTRA_MESSAGE),
            id = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ID),
        ) ?: return

        val app = context.applicationContext as? ConduitApp ?: return
        if (app.pushStore.unifiedPushDistributor.isNullOrBlank()) {
            Log.w(TAG, "Ignored UnifiedPush broadcast while no distributor is configured")
            return
        }
        if (!UnifiedPushProtocol.tokenMatches(app.pushStore.unifiedPushToken, event.token)) {
            Log.w(TAG, "Ignored UnifiedPush broadcast with unexpected token")
            return
        }

        when (event) {
            is UnifiedPushProtocol.Event.NewEndpoint -> {
                val pending = goAsync()
                app.appScope.launch {
                    try {
                        app.pushService.onUnifiedPushEndpoint(event.endpoint)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed handling UnifiedPush endpoint update: ${t.javaClass.simpleName}")
                    } finally {
                        pending.finish()
                    }
                }
            }
            is UnifiedPushProtocol.Event.Unregistered -> {
                app.pushService.onUnifiedPushUnregistered()
            }
            is UnifiedPushProtocol.Event.RegistrationFailed -> {
                Log.w(TAG, "UnifiedPush registration failed")
            }
            is UnifiedPushProtocol.Event.Message -> {
                if (TokenProofChallenges.isChallengePayload(event.payload)) {
                    TokenProofChallenges.nonceFromPayload(event.payload)?.let { app.pushService.onTokenChallenge(it) }
                    return
                }
                app.pushNotifier.handle(event.payload, collapseId = event.collapseId)
            }
        }
    }

    private companion object {
        const val TAG = "ConduitUnifiedPush"
    }
}
