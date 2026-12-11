package app.conduit.android.ui

import app.conduit.android.voice.VoiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidOrbTest {
    @Test fun voiceStateMapsToExpectedOrbPreset() {
        assertEquals(LiquidOrbState.IDLE, VoiceState.Idle.toLiquidOrbState())
        assertEquals(LiquidOrbState.LISTENING, VoiceState.Listening.toLiquidOrbState())
        assertEquals(LiquidOrbState.LISTENING, VoiceState.Thinking.toLiquidOrbState())
        assertEquals(LiquidOrbState.LISTENING, VoiceState.Transcribing.toLiquidOrbState())
        assertEquals(LiquidOrbState.LISTENING, VoiceState.Idle.toLiquidOrbState(connecting = true))
        assertEquals(LiquidOrbState.SPEAKING, VoiceState.Speaking.toLiquidOrbState())
        // Paused settles back to calm idle unless Hermes is actively speaking.
        assertEquals(LiquidOrbState.IDLE, VoiceState.Listening.toLiquidOrbState(paused = true))
        assertEquals(LiquidOrbState.SPEAKING, VoiceState.Speaking.toLiquidOrbState(paused = true))
        // Failed stays idle (VoiceConversationSheet renders the red gradient orb).
        assertEquals(LiquidOrbState.IDLE, VoiceState.Failed("boom").toLiquidOrbState())
        assertEquals(LiquidOrbState.IDLE, VoiceState.Failed("boom").toLiquidOrbState(connecting = true))
    }

    @Test fun framePolicyHonorsAnimateCallOrbSettingReduceMotionAndThermals() {
        assertEquals(
            60,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE,
                animateCallOrb = true,
            ),
        )
        assertEquals(
            30,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.LISTENING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE,
                animateCallOrb = true,
            ),
        )
        // Power save or moderate thermal caps speaking to 30 fps.
        assertEquals(
            30,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = true,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE,
                animateCallOrb = true,
            ),
        )
        assertEquals(
            30,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_MODERATE,
                animateCallOrb = true,
            ),
        )
        // Turning off Settings > Voice > "Animate the call orb" holds the orb still (0 fps).
        assertEquals(
            0,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE,
                animateCallOrb = false,
            ),
        )
        // Reduce motion, background, invisible, or severe thermal all hold still (0 fps).
        assertEquals(
            0,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = true,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE,
            ),
        )
        assertEquals(
            0,
            LiquidOrbFramePolicy.targetFps(
                state = LiquidOrbState.SPEAKING,
                isVisible = true,
                lifecycleResumed = true,
                reduceMotion = false,
                isPowerSaveMode = false,
                thermalStatus = LiquidOrbFramePolicy.THERMAL_SEVERE,
            ),
        )
    }

    @Test fun audioModulationRespectsPulseAndCeilings() {
        val base = LiquidOrbPresets.SPEAKING
        val maxBands = LiquidOrbAudio.Bands(low = 1f, mid = 1f, high = 1f, all = 1f)
        val modulated = LiquidOrbAudio.modulate(base, maxBands)

        // Radius breathes +8% without the 0.8 strength multiplier (matching iOS).
        assertEquals(base.radius * 1.08f, modulated.radius, 0.0001f)
        assertTrue(modulated.speed > base.speed && modulated.speed <= 5f)
        assertTrue(modulated.warp > base.warp && modulated.warp <= 7f)
        assertTrue(modulated.contourDeform > 0f && modulated.contourDeform <= 1f)
        assertTrue(modulated.sheen > base.sheen && modulated.sheen <= 2f)
        assertTrue(modulated.exposure > base.exposure && modulated.exposure <= 4f)
    }

    @Test fun colorMathRoundTripsLinearSrgbAndBlendsEndpoints() {
        for (sample in listOf(0f, 0.02f, 0.25f, 0.5f, 0.85f, 1f)) {
            val roundTrip = LiquidOrbColorMath.linearToSrgb(LiquidOrbColorMath.srgbToLinear(sample))
            assertEquals(sample, roundTrip, 0.0005f)
        }
        assertEquals(LiquidOrbPresets.IDLE, LiquidOrbColorMath.blend(LiquidOrbPresets.IDLE, LiquidOrbPresets.SPEAKING, 0f))
        assertEquals(LiquidOrbPresets.SPEAKING, LiquidOrbColorMath.blend(LiquidOrbPresets.IDLE, LiquidOrbPresets.SPEAKING, 1f))
    }

    @Test fun callClockFormatsLikeIosHeader() {
        assertEquals("0:00", formatCallClock(-5))
        assertEquals("0:00", formatCallClock(0))
        assertEquals("0:12", formatCallClock(12))
        assertEquals("4:05", formatCallClock(245))
        assertEquals("1:02:09", formatCallClock(3_729))
    }
}
