package app.conduit.android.ui.theme

import android.app.Application
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Issue #150: the "Show chat preview in session list" pick persists in
 * the appearance preferences and loads back, defaulting on when nothing
 * was stored. Robolectric (sdk 35, a plain [Application]) like the other
 * channel tests: the pick is a SharedPreferences round-trip, which the
 * plain JVM tests of [AppearanceSettings] cannot reach.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppearanceChatPreviewPersistenceTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val prefs
        get() = context.getSharedPreferences("conduit.appearance", Context.MODE_PRIVATE)

    @After
    fun reset() {
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER)
    }

    @Test
    fun `nothing stored reads as on, as today's rows do`() {
        prefs.edit().clear().commit()

        AppearanceSettings.load(context)

        assertTrue(AppearanceSettings.showChatPreview)
    }

    @Test
    fun `turning it off persists across a reload`() {
        prefs.edit().clear().commit()

        AppearanceSettings.setShowChatPreview(context, false)
        assertFalse(AppearanceSettings.showChatPreview)
        assertEquals(false, prefs.getBoolean("showChatPreview", true))

        // A fresh load (a relaunch) reads the stored pick back, not the default.
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER)
        assertTrue(AppearanceSettings.showChatPreview)
        AppearanceSettings.load(context)
        assertFalse(AppearanceSettings.showChatPreview)

        AppearanceSettings.setShowChatPreview(context, true)
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER)
        AppearanceSettings.load(context)
        assertTrue(AppearanceSettings.showChatPreview)
    }
}
