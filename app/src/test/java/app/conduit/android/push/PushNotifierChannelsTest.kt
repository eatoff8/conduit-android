package app.conduit.android.push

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
 * follow-up): [PushNotifier.ensureChannels] is what `ConduitApp.onCreate`
 * calls at startup so the approvals and replies channels exist in Android
 * Settings before the first push posts.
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
class PushNotifierChannelsTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    private fun notifier() = PushNotifier(context, InMemoryPushStore(), MemorySeenStore())

    @Test
    fun ensureChannelsCreatesApprovalsRepliesPassiveAndLiveConnectionChannels() {
        assertNull(manager.getNotificationChannel("approvals"))
        assertNull(manager.getNotificationChannel("replies"))
        assertNull(manager.getNotificationChannel("passive"))
        assertNull(manager.getNotificationChannel(DirectNotificationService.CHANNEL_LIVE_CONNECTION))

        notifier().ensureChannels()
        DirectNotificationService.ensureChannel(context)

        val approvals = manager.getNotificationChannel("approvals")
        assertNotNull("approvals channel", approvals)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, approvals!!.importance)

        val replies = manager.getNotificationChannel("replies")
        assertNotNull("replies channel", replies)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, replies!!.importance)

        val passive = manager.getNotificationChannel("passive")
        assertNotNull("passive channel", passive)
        assertEquals(NotificationManager.IMPORTANCE_LOW, passive!!.importance)

        val live = manager.getNotificationChannel(DirectNotificationService.CHANNEL_LIVE_CONNECTION)
        assertNotNull("live_connection channel", live)
        assertEquals(NotificationManager.IMPORTANCE_MIN, live!!.importance)
    }

    @Test
    fun ensureChannelsIsIdempotent() {
        val notifier = notifier()
        notifier.ensureChannels()
        val approvalsImportance = manager.getNotificationChannel("approvals")!!.importance
        val repliesImportance = manager.getNotificationChannel("replies")!!.importance
        val channelCount = shadowOf(manager).notificationChannels.size

        // A second call creates nothing new and changes no importance.
        notifier.ensureChannels()

        assertEquals(approvalsImportance, manager.getNotificationChannel("approvals")!!.importance)
        assertEquals(repliesImportance, manager.getNotificationChannel("replies")!!.importance)
        assertEquals(channelCount, shadowOf(manager).notificationChannels.size)
    }

    @Test
    fun ensureChannelsPreservesPreExistingChannelSettings() {
        // Channels the person already has (possibly retuned in Settings) are
        // left untouched: Android locks a channel's importance at creation.
        manager.createNotificationChannel(
            NotificationChannel("approvals", "Approvals and questions", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel("replies", "Replies", NotificationManager.IMPORTANCE_HIGH),
        )

        notifier().ensureChannels()

        assertEquals(
            NotificationManager.IMPORTANCE_LOW,
            manager.getNotificationChannel("approvals")!!.importance,
        )
        assertEquals(
            NotificationManager.IMPORTANCE_HIGH,
            manager.getNotificationChannel("replies")!!.importance,
        )
    }
}
