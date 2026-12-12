package app.conduit.android.push

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Reply on a finished reply's push (iOS issue 3607): takes the words typed in
 * the notification (or dictated to it), opens the push's chat, and hands them
 * to it through [PushTapBus] once it is on screen.
 *
 * Enforces dashboard binding on both Relay and Direct replies so a stale
 * notification from Dashboard A can never send into Dashboard B.
 */
class ReplyActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            handOff()
        } finally {
            finish()
        }
    }

    private fun handOff() {
        val app = application as? ConduitApp
        if (intent.hasExtra(PushNotifier.EXTRA_NOTIFICATION_ID)) {
            val id = intent.getIntExtra(PushNotifier.EXTRA_NOTIFICATION_ID, 0)
            NotificationManagerCompat.from(this).cancel(id)
            app?.pushNotifier?.tracker?.remove(id)
        }
        val typedWords = NotificationActions.replyText(
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(RESULT_KEY)?.toString(),
        )
        val isDirectReply = intent.getBooleanExtra(EXTRA_DIRECT_REPLY, false)
        if (isDirectReply) {
            val directSession = intent.getStringExtra(EXTRA_DIRECT_SESSION_ID)?.trim()?.takeIf { it.isNotEmpty() }
            val directProfile = intent.getStringExtra(EXTRA_DIRECT_PROFILE)?.trim()?.takeIf { it.isNotEmpty() }
            val dashboardId = intent.getStringExtra(ApprovalActionReceiver.EXTRA_DASHBOARD_ID)?.trim()?.takeIf { it.isNotEmpty() }
            val activeDashboardId = app?.pushService?.signedInDashboardId()
            // Fail closed on dashboard mismatch or sign-out: never inject Dashboard A's reply into Dashboard B.
            if (directSession != null && ApprovalActionReceiver.matchesDashboard(dashboardId, activeDashboardId)) {
                PushTapBus.set(PushTap(sessionId = directSession, profile = directProfile, reply = typedWords))
            }
        } else {
            val payload = intent.getStringExtra(PushNotifier.EXTRA_PAYLOAD)?.let(::parsePayload)
            val verified = if (payload != null && app != null) verifiedReply(app, payload) else null
            val routing = verified?.routingPayload()
            val words = if (typedWords != null && verified != null && routing != null && app != null) {
                authorizedRelayReply(app, verified.type, routing, typedWords)
            } else {
                null
            }
            val chat = routing?.let { it.text("stored_session_id") ?: it.text("session_id") }
            if (chat != null) {
                PushTapBus.set(PushTap(sessionId = chat, profile = routing.text("profile"), reply = words))
            }
        }
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
        )
    }

    private fun authorizedRelayReply(
        app: ConduitApp,
        type: String,
        routing: JsonObject,
        words: String,
    ): String? {
        if (!NotificationActions.offersReply(
                type = type,
                sessionId = routing.text("session_id"),
                roomId = NotificationActions.roomId(routing),
            )
        ) {
            return null
        }
        val dashboard = routing.text("dashboard_id")
        if (dashboard != null && dashboard != app.pushService.signedInDashboardId()) return null
        return words
    }

    private fun verifiedReply(app: ConduitApp, payload: JsonObject): NotificationE2E.Evaluation.Verified? = try {
        val evaluation = NotificationE2E.evaluate(
            userInfo = payload,
            records = app.pushStore.keyRecords(),
            knownGatewayIds = app.pushStore.knownGatewayIds,
            keysProvisioned = app.pushStore.keysProvisioned,
        )
        (evaluation as? NotificationE2E.Evaluation.Verified)
            ?.takeIf { it.type == "response.ready" }
    } catch (_: Throwable) {
        null
    }

    private fun parsePayload(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        /** The RemoteInput's key: the action's text is read back under it. */
        const val RESULT_KEY = "app.conduit.android.push.reply_text"
        const val EXTRA_DIRECT_REPLY = "app.conduit.android.push.direct_reply"
        const val EXTRA_DIRECT_SESSION_ID = "app.conduit.android.push.direct_reply_session_id"
        const val EXTRA_DIRECT_PROFILE = "app.conduit.android.push.direct_reply_profile"
    }
}
