package app.conduit.android.voice

/** Minimal seam over a running Android SpeechRecognizer instance for pure-JVM testing. */
interface DictationRecognizer {
    fun startListening()
    fun stopListening()
    fun destroy()
}

/** Callbacks delivered by a [DictationRecognizer] to [AndroidDictationDriver]. */
interface DictationRecognizerCallbacks {
    fun onReadyForSpeech()
    fun onBeginningOfSpeech()
    fun onEndOfSpeech()
    fun onPartialResult(text: String)
    fun onFinalResult(text: String)
    fun onError(error: Int)
}

/** Factory for one candidate speech recognizer (e.g. on-device, system default, installed service). */
class DictationRecognizerMaker(
    val name: String,
    val create: (DictationRecognizerCallbacks) -> DictationRecognizer,
)

/** Minimal main-thread scheduler seam so stop-earcon tails and retries test deterministically on the JVM. */
interface DictationScheduler {
    /** Schedules [action] after [delayMillis] and returns a handle that cancels it. */
    fun postDelayed(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Pure-Kotlin driver for Android [android.speech.SpeechRecognizer] composer dictation.
 *
 * Lifecycle guarantees:
 * - Single-utterance auto-stop (modeled on Kyllene's `AndroidDeviceDictation`): commits
 *   partial and final transcripts and automatically returns to idle on `onResults` or
 *   silence (`ERROR_NO_MATCH` / `ERROR_SPEECH_TIMEOUT`), preserving any captured partial
 *   words instead of restarting in an infinite chime loop.
 * - Engages [SpeechCueSuppressor] before creating/starting the recognizer and keeps it
 *   active through `onEndOfSpeech()` + [CHIME_TAIL_MILLIS] stop-earcon tail.
 * - Guarantees synchronous [SpeechCueSuppressor.restore] on `cancel()`, `destroy()`,
 *   startup failure, settle expiry, and whenever the stop-earcon tail has elapsed.
 */
internal class AndroidDictationDriver(
    private val cueSuppressor: SpeechCueSuppressor,
    private val scheduler: DictationScheduler,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val onLogWarning: (String) -> Unit = {},
    private val onTranscriptChanged: (String) -> Unit,
    private val onStateChanged: (isDictating: Boolean, isCapturing: Boolean, settleCanEnd: Boolean) -> Unit,
    private val onFinished: (producedText: Boolean) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onFallbackToHermes: (permissionFailed: Boolean) -> Boolean,
    private val micUnavailableMessage: () -> String,
    private val unavailableMessage: () -> String,
    private val permissionRequiredMessage: () -> String,
) {
    var isDictating: Boolean = false
        private set

    var isCapturing: Boolean = false
        private set

    var settleCanEnd: Boolean = false
        private set

    private var makers: List<DictationRecognizerMaker> = emptyList()
    private var makerIndex = 0
    private var recognizer: DictationRecognizer? = null
    private var transcript = DictationTranscript()
    private var generation = 0L
    private var producedText = false
    private var beganSpeech = false
    private var permissionFailed = false
    private var stopped = false
    private var graceRetries = 0
    private var transientRetries = 0
    private var startedAtMillis = 0L
    private var endOfSpeechAtMillis = 0L
    private var stopCalledAtMillis = 0L

    private val sessionTimers = mutableListOf<() -> Unit>()
    private var restoreAudioCancel: (() -> Unit)? = null

    /**
     * Starts listening with the first available recognizer in [candidateMakers].
     * Returns `false` if [candidateMakers] is empty so the caller can try Hermes fallback.
     * Rethrows any exception thrown while creating or starting the recognizer after
     * restoring audio synchronously.
     */
    fun start(candidateMakers: List<DictationRecognizerMaker>): Boolean {
        if (candidateMakers.isEmpty()) {
            restoreAudioNow()
            return false
        }
        cancelSessionTimers()
        cancelPendingAudioRestore()
        makers = candidateMakers
        makerIndex = 0
        val gen = ++generation
        transcript = DictationTranscript()
        producedText = false
        beganSpeech = false
        permissionFailed = false
        stopped = false
        graceRetries = 0
        transientRetries = 0
        startedAtMillis = clockMillis()
        endOfSpeechAtMillis = 0L
        stopCalledAtMillis = 0L

        // Suppress start/stop earcons BEFORE creating and binding the SpeechRecognizer.
        cueSuppressor.suppress()
        try {
            val made = makers[0].create(Listener(gen))
            recognizer = made
            isCapturing = true
            isDictating = true
            settleCanEnd = false
            onStateChanged(true, true, false)
            made.startListening()
            scheduleSessionTimer(MAXIMUM_MILLIS) {
                if (generation == gen && isDictating && !stopped) stop()
            }
            return true
        } catch (e: Exception) {
            generation++
            cancelSessionTimers()
            teardownRecognizer()
            isCapturing = false
            isDictating = false
            settleCanEnd = false
            onStateChanged(false, false, false)
            restoreAudioNow()
            throw e
        }
    }

    /** User tapped Stop: stop capturing, wait briefly for final words to settle, then finish. */
    fun stop() {
        if (!isDictating || stopped) return
        stopped = true
        isCapturing = false
        settleCanEnd = false
        stopCalledAtMillis = clockMillis()
        onStateChanged(true, false, false)
        val gen = generation
        runCatching { recognizer?.stopListening() }
        scheduleSessionTimer(SETTLE_MILLIS) {
            if (generation == gen && isDictating) finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
        }
    }

    /** Ends immediately while keeping cue suppression through the remote cancel/stop chime tail. */
    fun cancel() {
        if (isDictating) {
            finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
        } else {
            cancelSessionTimers()
            teardownRecognizer()
            if (restoreAudioCancel == null && cueSuppressor.isSuppressed) {
                scheduleAudioRestore(CHIME_TAIL_MILLIS)
            }
        }
    }

    /** Tears down all resources and synchronously restores any suppressed audio streams. */
    fun destroy() {
        if (isDictating) {
            finish(restoreDelayMillis = 0L)
        } else {
            cancelSessionTimers()
            teardownRecognizer()
            restoreAudioNow()
        }
    }

    /** Immediately restores any suppressed audio streams, cancelling any pending tail timer. */
    fun restoreAudioNow() {
        cancelPendingAudioRestore()
        cueSuppressor.restore()
    }

    private fun finish(restoreDelayMillis: Long) {
        generation++
        cancelSessionTimers()
        teardownRecognizer()
        isCapturing = false
        settleCanEnd = false
        isDictating = false
        val produced = producedText
        onStateChanged(false, false, false)
        scheduleAudioRestore(restoreDelayMillis)
        onFinished(produced)
    }

    private fun fail(gen: Long, message: String) {
        if (gen != generation || !isDictating) return
        onFailure(message)
        finish(restoreDelayMillis = remainingChimeTailMillis())
    }

    private fun teardownRecognizer() {
        recognizer?.let { runCatching { it.destroy() } }
        recognizer = null
    }

    private fun scheduleSessionTimer(delayMillis: Long, action: () -> Unit) {
        var cancel: (() -> Unit)? = null
        cancel = scheduler.postDelayed(delayMillis) {
            cancel?.let(sessionTimers::remove)
            action()
        }
        sessionTimers.add(cancel)
    }

    private fun cancelSessionTimers() {
        val pending = sessionTimers.toList()
        sessionTimers.clear()
        pending.forEach { it() }
    }

    private fun cancelPendingAudioRestore() {
        restoreAudioCancel?.invoke()
        restoreAudioCancel = null
    }

    private fun scheduleAudioRestore(delayMillis: Long) {
        cancelPendingAudioRestore()
        if (!cueSuppressor.isSuppressed) return
        if (delayMillis <= 0L) {
            cueSuppressor.restore()
            return
        }
        restoreAudioCancel = scheduler.postDelayed(delayMillis) {
            restoreAudioCancel = null
            cueSuppressor.restore()
        }
    }

    /**
     * Always hold cue suppression for a full [CHIME_TAIL_MILLIS] AFTER [teardownRecognizer]
     * so neither the end-of-speech earcon nor the remote `cancel()`/`destroy()` chime can leak.
     */
    private fun remainingChimeTailMillis(): Long = CHIME_TAIL_MILLIS

    private fun withinInitialGraceWindow(): Boolean =
        (clockMillis() - startedAtMillis).coerceAtLeast(0L) < DictationErrorPolicy.INITIAL_GRACE_WINDOW_MILLIS

    private fun retrySameRecognizer(gen: Long, delayMillis: Long) {
        val active = recognizer ?: run {
            finish(restoreDelayMillis = remainingChimeTailMillis())
            return
        }
        // Keep cue suppression continuously engaged across the single retry.
        cancelPendingAudioRestore()
        cueSuppressor.suppress()
        endOfSpeechAtMillis = 0L
        transcript.markUtteranceBoundary()
        scheduleSessionTimer(delayMillis) {
            if (generation == gen && isDictating && !stopped) {
                runCatching { active.startListening() }
                    .onFailure { if (!tryNextRecognizer(gen, -1)) noRecognizerLeft(gen) }
            }
        }
    }

    private fun tryNextRecognizer(gen: Long, error: Int): Boolean {
        onLogWarning("${makers.getOrNull(makerIndex)?.name} failed with error $error")
        if (!SpeechRecognizers.canTryNext(makerIndex, makers.size, producedText)) return false
        makerIndex++
        teardownRecognizer()
        cancelPendingAudioRestore()
        cueSuppressor.suppress()
        return try {
            val next = makers[makerIndex].create(Listener(gen))
            recognizer = next
            endOfSpeechAtMillis = 0L
            scheduleSessionTimer(0L) {
                if (generation == gen && isDictating && !stopped) {
                    runCatching { next.startListening() }
                        .onFailure { if (!tryNextRecognizer(gen, -1)) noRecognizerLeft(gen) }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun noRecognizerLeft(gen: Long) {
        if (gen != generation || !isDictating) return
        if (producedText) {
            finish(restoreDelayMillis = remainingChimeTailMillis())
            return
        }
        onLogWarning("no recognizer worked: Hermes takes the dictation")
        generation++
        cancelSessionTimers()
        teardownRecognizer()
        isCapturing = false
        settleCanEnd = false
        isDictating = false
        scheduleAudioRestore(remainingChimeTailMillis())
        if (onFallbackToHermes(permissionFailed)) return
        onStateChanged(false, false, false)
        onFailure(if (permissionFailed) permissionRequiredMessage() else unavailableMessage())
        onFinished(false)
    }

    private inner class Listener(private val gen: Long) : DictationRecognizerCallbacks {
        override fun onReadyForSpeech() {
            if (gen == generation) transientRetries = 0
        }

        override fun onBeginningOfSpeech() {
            if (gen == generation) beganSpeech = true
        }

        override fun onEndOfSpeech() {
            if (gen != generation || !isDictating) return
            if (endOfSpeechAtMillis == 0L) {
                endOfSpeechAtMillis = clockMillis()
            }
            // Keep cue suppression continuously engaged until the recognizer is torn down
            // in finish() — unmuting on onEndOfSpeech would leak the stop/cancel chime if
            // finalization takes longer than the tail window.
        }

        override fun onPartialResult(text: String) {
            if (gen != generation || !isDictating) return
            if (text.isNotEmpty()) {
                beganSpeech = true
                transientRetries = 0
                transcript.receive(text, endsUtterance = false)
                producedText = true
                onTranscriptChanged(transcript.text)
            }
        }

        override fun onFinalResult(text: String) {
            if (gen != generation || !isDictating) return
            if (text.isNotEmpty()) {
                beganSpeech = true
                transientRetries = 0
                transcript.receive(text, endsUtterance = true)
                producedText = true
                onTranscriptChanged(transcript.text)
            }
            when (
                DictationErrorPolicy.decideOnFinalResult(
                    stopped = stopped,
                    hasResultText = text.isNotEmpty(),
                    producedText = producedText,
                    beganSpeech = beganSpeech,
                    withinInitialGraceWindow = withinInitialGraceWindow(),
                    graceRetries = graceRetries,
                )
            ) {
                DictationErrorPolicy.Action.FinishCleanly ->
                    finish(restoreDelayMillis = remainingChimeTailMillis())
                DictationErrorPolicy.Action.GraceRetry -> {
                    graceRetries++
                    retrySameRecognizer(gen, RESTART_DELAY_MILLIS)
                }
                else -> finish(restoreDelayMillis = remainingChimeTailMillis())
            }
        }

        override fun onError(error: Int) {
            if (gen != generation || !isDictating) return
            onLogWarning("recognizer error $error")
            when (
                DictationErrorPolicy.decide(
                    error = error,
                    stopped = stopped,
                    producedText = producedText,
                    transientRetries = transientRetries,
                    beganSpeech = beganSpeech,
                    withinInitialGraceWindow = withinInitialGraceWindow(),
                    graceRetries = graceRetries,
                )
            ) {
                DictationErrorPolicy.Action.FinishCleanly ->
                    finish(restoreDelayMillis = remainingChimeTailMillis())
                DictationErrorPolicy.Action.GraceRetry -> {
                    graceRetries++
                    retrySameRecognizer(gen, RESTART_DELAY_MILLIS)
                }
                DictationErrorPolicy.Action.RetryAfterBackoff -> {
                    transientRetries++
                    retrySameRecognizer(gen, BUSY_RETRY_DELAY_MILLIS)
                }
                DictationErrorPolicy.Action.FailMicrophone ->
                    fail(gen, micUnavailableMessage())
                DictationErrorPolicy.Action.FallbackOrFail -> {
                    if (error == ERROR_INSUFFICIENT_PERMISSIONS) permissionFailed = true
                    if (!tryNextRecognizer(gen, error)) noRecognizerLeft(gen)
                }
            }
        }
    }

    companion object {
        /** As iOS' `VoiceMessageRecorder.maximumDuration`: 15 minutes. */
        const val MAXIMUM_MILLIS = 15 * 60 * 1000L
        /** Apple's settle after a manual stop (`settleTimeout`). */
        const val SETTLE_MILLIS = 1_500L
        /** Keeps suppression through Android's remote recognition service stop/cancel earcon tail. */
        const val CHIME_TAIL_MILLIS = 600L
        /** Brief pause before the single opening grace retry. */
        const val RESTART_DELAY_MILLIS = 120L
        /** Backoff after transient ERROR_RECOGNIZER_BUSY before any words arrive. */
        const val BUSY_RETRY_DELAY_MILLIS = 250L
        private const val ERROR_INSUFFICIENT_PERMISSIONS = 9
    }
}
