package app.conduit.android.calls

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
 * follow-up): [IncomingCalls.ensureStartupChannels] is what
 * `ConduitApp.onCreate` calls at startup so the default-tone ring and
 * missed-call channels exist in Android Settings before the first call rings.
 *
 * `@Config(sdk = [35])`: the app targets SDK 36, but the SDK 36 android-all
 * Robolectric downloads at test time runs on JDK 21 while CI runs JDK 17;
 * SDK 35 runs on JDK 17. NotificationChannel creation and importance (the
 * API these ensures use, present since API 26) are identical at both levels.
 *
 * `application = Application::class`: a plain Application, NOT ConduitApp.
 * `ConduitApp.onCreate` is intentionally not exercised here: it also wires
 * the Keystore-backed encrypted stores, Firebase messaging tokens,
 * connectivity callbacks and the signed-in connection, so instantiating the
 * real Application would test that harness (and need Keystore/Firebase
 * shadows this project does not have), not channel creation. The three
 * idempotent ensure functions it calls are covered directly instead (this
 * file, PushNotifierChannelsTest and UpdateNotifierChannelsTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class IncomingCallsChannelsTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun ensureStartupChannelsCreatesDefaultRingAndMissedChannels() {
        assertNull(manager.getNotificationChannel("calls-default"))
        assertNull(manager.getNotificationChannel("calls-missed"))

        IncomingCalls(context).ensureStartupChannels()

        val ring = manager.getNotificationChannel("calls-default")
        assertNotNull("default-tone ring channel", ring)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ring!!.importance)

        val missed = manager.getNotificationChannel(IncomingCalls.MISSED_CHANNEL)
        assertNotNull("missed-call channel", missed)
        assertEquals("calls-missed", IncomingCalls.MISSED_CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, missed!!.importance)
    }

    @Test
    fun ensureStartupChannelsIsIdempotent() {
        val calls = IncomingCalls(context)
        calls.ensureStartupChannels()
        val ringImportance = manager.getNotificationChannel("calls-default")!!.importance
        val missedImportance = manager.getNotificationChannel("calls-missed")!!.importance
        val channelCount = shadowOf(manager).notificationChannels.size

        // A second call creates nothing new and changes no importance.
        calls.ensureStartupChannels()

        assertEquals(ringImportance, manager.getNotificationChannel("calls-default")!!.importance)
        assertEquals(missedImportance, manager.getNotificationChannel("calls-missed")!!.importance)
        assertEquals(channelCount, shadowOf(manager).notificationChannels.size)
    }

    @Test
    fun ensureStartupChannelsPreservesPreExistingChannelSettings() {
        // Channels the person already has (possibly retuned in Settings) are
        // left untouched: Android locks a channel's importance at creation.
        manager.createNotificationChannel(
            NotificationChannel(
                "calls-default",
                "Calls from Hermes",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                "calls-missed",
                "Missed calls from Hermes",
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )

        IncomingCalls(context).ensureStartupChannels()

        assertEquals(
            NotificationManager.IMPORTANCE_LOW,
            manager.getNotificationChannel("calls-default")!!.importance,
        )
        assertEquals(
            NotificationManager.IMPORTANCE_HIGH,
            manager.getNotificationChannel("calls-missed")!!.importance,
        )
    }
}
