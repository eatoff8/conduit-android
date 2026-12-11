package app.conduit.android.update

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Robolectric coverage for eager notification-channel creation (the #141
 * follow-up): [UpdateNotifier.ensureChannel] is what `ConduitApp.onCreate`
 * calls at startup so the app-updates channel exists in Android Settings
 * before an update download ever posts.
 *
 * `@Config(sdk = [35])` because the SDK 36 android-all needs JDK 21 and CI
 * runs JDK 17 (channel creation/importance are identical at both levels),
 * and a plain `Application` rather than ConduitApp: `ConduitApp.onCreate`
 * itself is intentionally not exercised here (it wires encrypted stores,
 * Firebase tokens, connectivity and the connection) — see
 * IncomingCallsChannelsTest for the full rationale. The ensure functions
 * ConduitApp.onCreate calls are covered directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateNotifierChannelsTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun ensureChannelCreatesUpdatesChannel() {
        assertNull(manager.getNotificationChannel("app_updates"))

        UpdateNotifier(context).ensureChannel()

        assertEquals("app_updates", UpdateNotifier.CHANNEL_UPDATES)
        val updates = manager.getNotificationChannel(UpdateNotifier.CHANNEL_UPDATES)
        assertNotNull("app updates channel", updates)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, updates!!.importance)
    }

    @Test
    fun ensureChannelIsIdempotent() {
        val notifier = UpdateNotifier(context)
        notifier.ensureChannel()
        val importance = manager.getNotificationChannel("app_updates")!!.importance
        val channelCount = shadowOf(manager).notificationChannels.size

        // A second call creates nothing new and changes no importance.
        notifier.ensureChannel()

        assertEquals(importance, manager.getNotificationChannel("app_updates")!!.importance)
        assertEquals(channelCount, shadowOf(manager).notificationChannels.size)
    }

    @Test
    fun ensureChannelPreservesPreExistingChannelSettings() {
        // A channel the person already has (possibly retuned in Settings) is
        // left untouched: Android locks a channel's importance at creation.
        manager.createNotificationChannel(
            NotificationChannel("app_updates", "App updates", NotificationManager.IMPORTANCE_LOW),
        )

        UpdateNotifier(context).ensureChannel()

        assertEquals(
            NotificationManager.IMPORTANCE_LOW,
            manager.getNotificationChannel("app_updates")!!.importance,
        )
    }
}
