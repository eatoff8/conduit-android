package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.conduit.android.ConduitApp

/**
 * Restores Direct Connection notifications after device reboot or app update.
 *
 * Re-schedules [DirectPushJobService] and starts [DirectNotificationService]
 * when live background delivery is enabled and a dashboard sign-in is saved.
 */
class DirectBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ALLOWED_ACTIONS) return
        val app = context.applicationContext as? ConduitApp ?: return
        if (!app.pushService.shouldRunDirectWatcher()) return
        DirectPushJobService.schedule(context)
        DirectNotificationService.startIfEligible(app)
    }

    private companion object {
        val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
