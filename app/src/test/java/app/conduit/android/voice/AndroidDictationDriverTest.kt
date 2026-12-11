package app.conduit.android.voice

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDictationDriverTest {
    private class FakeAudioController(
        private val volumes: MutableMap<Int, Int> = mutableMapOf(
            AudioManager.STREAM_MUSIC to 8,
            AudioManager.STREAM_NOTIFICATION to 5,
            AudioManager.STREAM_SYSTEM to 4,
            AudioManager.STREAM_DTMF to 3,
        ),
    ) : AudioStreamController {
        val muted = mutableSetOf<Int>()
        val muteCalls = mutableListOf<Int>()
        val unmuteCalls = mutableListOf<Int>()

        override fun isStreamMuted(stream: Int): Boolean = stream in muted
        override fun streamVolume(stream: Int): Int = volumes[stream] ?: 0
        override fun muteStream(stream: Int) {
            muteCalls += stream
            muted += stream
        }
        override fun unmuteStream(stream: Int) {
            unmuteCalls += stream
            muted -= stream
        }
    }

    private class FakeScheduler {
        var nowMillis: Long = 1_000L
        private data class Entry(val runAt: Long, val action: () -> Unit, var cancelled: Boolean = false)
        private val entries = mutableListOf<Entry>()

        val scheduler = object : DictationScheduler {
            override fun postDelayed(delayMillis: Long, action: () -> Unit): () -> Unit {
                val entry = Entry(nowMillis + delayMillis.coerceAtLeast(0L), action)
                entries += entry
                return { entry.cancelled = true }
            }
        }

        fun advanceBy(millis: Long) {
            val target = nowMillis + millis
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.runAt <= target }
                    .minByOrNull { it.runAt }
                    ?: break
                entries.remove(next)
                nowMillis = next.runAt
                next.action()
            }
            nowMillis = target
        }
    }

    private class FakeRecognizer(
        val callbacks: DictationRecognizerCallbacks,
        private val onStartHook: () -> Unit = {},
    ) : DictationRecognizer {
        var startCount = 0
        var stopCount = 0
        var destroyCount = 0

        override fun startListening() {
            startCount++
            onStartHook()
        }
        override fun stopListening() { stopCount++ }
        override fun destroy() { destroyCount++ }
    }

    private class Harness {
        val audio = FakeAudioController()
        val suppressor = SpeechCueSuppressor(audio)
        val clock = FakeScheduler()
        val transcripts = mutableListOf<String>()
        val finished = mutableListOf<Boolean>()
        val failures = mutableListOf<String>()
        var hermesFallbackCount = 0
        var hermesFallbackSucceeds = false
        var activeRecognizer: FakeRecognizer? = null
        var suppressedAtCreate = false
        var suppressedAtStart = false

        val driver = AndroidDictationDriver(
            cueSuppressor = suppressor,
            scheduler = clock.scheduler,
            clockMillis = { clock.nowMillis },
            onTranscriptChanged = { transcripts += it },
            onStateChanged = { _, _, _ -> },
            onFinished = { finished += it },
            onFailure = { failures += it },
            onFallbackToHermes = {
                hermesFallbackCount++
                hermesFallbackSucceeds
            },
            micUnavailableMessage = { "mic-unavailable" },
            unavailableMessage = { "dictation-unavailable" },
            permissionRequiredMessage = { "permission-required" },
        )

        fun maker(
            name: String = "fake",
            throwOnStart: Boolean = false,
        ): DictationRecognizerMaker = DictationRecognizerMaker(name) { cb ->
            suppressedAtCreate = suppressor.isSuppressed
            val rec = FakeRecognizer(cb) {
                suppressedAtStart = suppressor.isSuppressed
                if (throwOnStart) throw IllegalStateException("start failed")
            }
            activeRecognizer = rec
            rec
        }
    }

    @Test fun autoStopsCleanlyOnFinalResultsAndRestoresCuesAfterStopEarconTail() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))

        // Cue suppression must be engaged BEFORE creating and starting the recognizer.
        assertTrue(h.suppressedAtCreate)
        assertTrue(h.suppressedAtStart)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(h.driver.isDictating)
        assertTrue(h.driver.isCapturing)

        val rec = h.activeRecognizer!!
        assertEquals(1, rec.startCount)

        // Start/speech callbacks must not unmute early.
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onBeginningOfSpeech()
        rec.callbacks.onPartialResult("What")
        rec.callbacks.onPartialResult("What time")
        rec.callbacks.onPartialResult("What time is")
        rec.callbacks.onPartialResult("What time is it")
        assertTrue(h.suppressor.isSuppressed)

        // End of speech starts the stop-earcon tail; final result arriving 50ms later auto-stops cleanly.
        h.clock.advanceBy(1_800L)
        rec.callbacks.onEndOfSpeech()
        assertTrue(h.suppressor.isSuppressed)

        h.clock.advanceBy(50L)
        rec.callbacks.onFinalResult("What time is it?")

        // Dictation auto-stopped cleanly without restarting.
        assertFalse(h.driver.isDictating)
        assertFalse(h.driver.isCapturing)
        assertEquals(1, rec.startCount)
        assertEquals(1, rec.destroyCount)
        assertEquals("What time is it?", h.transcripts.last())
        assertEquals(listOf(true), h.finished)
        assertTrue(h.failures.isEmpty())

        // Still suppressed for the remaining 300ms stop-earcon tail, then guaranteed restored.
        assertTrue(h.suppressor.isSuppressed)
        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun staysSuppressedThroughSlowFinalResultAndTeardownTail() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        rec.callbacks.onBeginningOfSpeech()
        rec.callbacks.onPartialResult("Hello world")
        rec.callbacks.onEndOfSpeech()

        // Even if cloud STT takes 800ms after onEndOfSpeech, suppression stays engaged
        // until the recognizer is actually torn down so cancel()/destroy() can't leak a stop chime.
        h.clock.advanceBy(800L)
        assertTrue(h.suppressor.isSuppressed)

        rec.callbacks.onFinalResult("Hello world")
        assertFalse(h.driver.isDictating)
        assertEquals(1, rec.destroyCount)
        assertTrue(h.suppressor.isSuppressed)

        // Restores cleanly once the post-teardown chime tail elapses.
        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
        assertEquals(1, rec.startCount)
    }

    @Test fun autoStopsCleanlyOnNoMatchAndSpeechTimeoutPreservingPartials() {
        for (errorCode in listOf(6 /* ERROR_SPEECH_TIMEOUT */, 7 /* ERROR_NO_MATCH */)) {
            val h = Harness()
            assertTrue(h.driver.start(listOf(h.maker())))
            val rec = h.activeRecognizer!!

            rec.callbacks.onBeginningOfSpeech()
            rec.callbacks.onPartialResult("What time is it")
            h.clock.advanceBy(2_000L)
            rec.callbacks.onError(errorCode)

            assertFalse("error $errorCode should auto-stop cleanly", h.driver.isDictating)
            assertEquals("must not restart loop on error $errorCode", 1, rec.startCount)
            assertEquals(1, rec.destroyCount)
            assertEquals(listOf("What time is it"), h.transcripts)
            assertEquals(listOf(true), h.finished)
            assertTrue(h.failures.isEmpty())

            h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
            assertFalse(h.suppressor.isSuppressed)
            assertTrue(h.audio.muted.isEmpty())
        }
    }

    @Test fun normalSilenceWithNoSpeechAutoStopsCleanlyWithoutRestartLoop() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        // User tapped mic and didn't say anything for 5s (past opening grace window).
        h.clock.advanceBy(5_000L)
        rec.callbacks.onError(6 /* ERROR_SPEECH_TIMEOUT */)

        assertFalse(h.driver.isDictating)
        assertEquals(1, rec.startCount)
        assertEquals(listOf(false), h.finished)
        assertTrue(h.failures.isEmpty())

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun immediateZeroSpeechNoMatchRetriesAtMostOnceWithContinuousSuppressionThenAutoStops() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        // Spurious instantaneous NO_MATCH 200ms after start (zero speech).
        h.clock.advanceBy(200L)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertTrue(h.driver.isDictating)
        assertTrue(h.suppressor.isSuppressed)

        // Single grace retry runs after RESTART_DELAY_MILLIS without unmuting in between.
        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, rec.startCount)
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS.size, h.audio.muteCalls.size)
        assertTrue(h.audio.unmuteCalls.isEmpty())

        // Second NO_MATCH auto-stops cleanly — never loops.
        h.clock.advanceBy(200L)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h.driver.isDictating)
        assertEquals(2, rec.startCount)
        assertEquals(listOf(false), h.finished)

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun manualStopRestoresAudioOnFinalResultOrSettleExpiry() {
        // Case 1: stop() followed by final result restores after remaining chime tail.
        val h1 = Harness()
        assertTrue(h1.driver.start(listOf(h1.maker())))
        val rec1 = h1.activeRecognizer!!
        rec1.callbacks.onPartialResult("Ship it")
        h1.driver.stop()
        assertEquals(1, rec1.stopCount)
        assertFalse(h1.driver.isCapturing)
        assertTrue(h1.driver.isDictating)
        assertTrue(h1.suppressor.isSuppressed)

        h1.clock.advanceBy(100L)
        rec1.callbacks.onFinalResult("Ship it")
        assertFalse(h1.driver.isDictating)
        h1.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // Case 2: stop() with no final callback keeps suppression through the post-teardown
        // chime tail after settle expires, then restores cleanly.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        h2.driver.stop()
        assertTrue(h2.suppressor.isSuppressed)
        h2.clock.advanceBy(AndroidDictationDriver.SETTLE_MILLIS)
        assertFalse(h2.driver.isDictating)
        assertTrue(h2.suppressor.isSuppressed)
        h2.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h2.suppressor.isSuppressed)
        assertTrue(h2.audio.muted.isEmpty())
    }

    @Test fun cancelHoldsStopChimeTailWhileDestroyRestoresSynchronously() {
        // cancel() mid-dictation tears down the recognizer and keeps suppression through the
        // remote cancel/stop chime tail before restoring.
        val h1 = Harness()
        assertTrue(h1.driver.start(listOf(h1.maker())))
        assertTrue(h1.suppressor.isSuppressed)
        h1.driver.cancel()
        assertFalse(h1.driver.isDictating)
        assertTrue(h1.suppressor.isSuppressed)
        h1.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // destroy() after onFinalResult (while stop-earcon tail is still pending) restores synchronously.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        val rec2 = h2.activeRecognizer!!
        rec2.callbacks.onEndOfSpeech()
        rec2.callbacks.onFinalResult("Done")
        assertFalse(h2.driver.isDictating)
        assertTrue(h2.suppressor.isSuppressed) // tail pending
        h2.driver.destroy()
        assertFalse(h2.suppressor.isSuppressed) // synchronously restored
        assertTrue(h2.audio.muted.isEmpty())
    }

    @Test fun startupExceptionAndErrorAudioAlwaysRestoreAudio() {
        // Exception during startListening restores synchronously.
        val h1 = Harness()
        var threw = false
        try {
            h1.driver.start(listOf(h1.maker(throwOnStart = true)))
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(h1.driver.isDictating)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // ERROR_AUDIO fails cleanly and restores audio after chime tail.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        h2.activeRecognizer!!.callbacks.onError(3 /* ERROR_AUDIO */)
        assertFalse(h2.driver.isDictating)
        assertEquals(listOf("mic-unavailable"), h2.failures)
        h2.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h2.suppressor.isSuppressed)
        assertTrue(h2.audio.muted.isEmpty())
    }
}
