package app.grapheneos.speechservices.tts

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Speaks with the bundled RuneVox voices. */
class TextToSpeechServiceImpl : TextToSpeechService() {
    private val stateLock = Any()
    private val lifecycleExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "RuneVoxLifecycle").apply { isDaemon = true }
        }

    private var loading: Future<NativeVoice?>? = null
    private var loaded: NativeVoice? = null
    private var idleUnloadTask: ScheduledFuture<*>? = null
    private var idleGeneration: Long = 0L
    private var activeUsers: Int = 0
    private var trimPending: Boolean = false

    @Volatile
    private var closing: Boolean = false

    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            // Android 14+ (and minSdk 36) delivers UI_HIDDEN and BACKGROUND; ignore UI_HIDDEN so
            // active TalkBack sessions do not thrash reloads, and unload asynchronously on BACKGROUND.
            if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                requestTrimUnload()
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {
            requestTrimUnload()
        }
    }

    override fun onCreate() {
        super.onCreate()
        applicationContext.registerComponentCallbacks(memoryCallbacks)
    }

    @Suppress("TooGenericExceptionCaught") // Rust JNI maps native errors to RuntimeException.
    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (closing) {
            failPreStart(callback, TextToSpeech.ERROR)
            return
        }
        val targetVoice = resolveSynthesisVoice(
            request.voiceName,
            request.language,
            request.country,
            request.variant,
        ) { localeKey -> VoicePreferences.getPreferredVoice(applicationContext, localeKey) }
        if (targetVoice == null) {
            failPreStart(callback, TextToSpeech.ERROR_INVALID_REQUEST)
            return
        }
        var started = false
        var callbackRefused = false
        var leasedVoice: NativeVoice? = null
        try {
            leasedVoice = acquireVoice()
            if (leasedVoice == null || closing) {
                failPreStart(callback, TextToSpeech.ERROR)
                return
            }
            leasedVoice.ensureVoiceLoaded(targetVoice)
            // If Android's callback refuses start() (stopped in V1/V2 mode or failed), it has
            // already recorded its terminal state; preserve it without calling error()/done().
            if (callback.start(leasedVoice.sampleRateHz, AudioFormat.ENCODING_PCM_16BIT, 1) !=
                TextToSpeech.SUCCESS
            ) {
                return
            }
            started = true
            val pcmBuffer = ByteArray(maxOf(2, callback.maxBufferSize and 1.inv()))
            val markerBuffer = IntArray(MARKER_BATCH_CAPACITY * 3)
            val speed = maxOf(MIN_SPEECH_RATE, request.speechRate / 100f)
            val pitch = maxOf(MIN_PITCH, request.pitch / 100f)
            val spoken = SpokenText.from(request.charSequenceText)
            var lastMarkerFrame = 0
            var lastSourceRange: Pair<Int, Int>? = null

            leasedVoice.synthesize(
                targetVoice,
                spoken.text,
                speed,
                pitch,
                usesDayFirstDates(applicationContext, spoken.text),
                pcmBuffer,
                markerBuffer,
                object : NativeVoice.SynthesisSink {
                    override fun onChunk(pcmBytes: Int, markerCount: Int): Boolean {
                        if (closing) {
                            callbackRefused = true
                            return false
                        }
                        for (i in 0 until markerCount) {
                            val base = i * 3
                            val frame = markerBuffer[base]
                            val start = markerBuffer[base + 1]
                            val end = markerBuffer[base + 2]
                            if (frame < lastMarkerFrame ||
                                start !in 0 until end ||
                                end > spoken.text.length
                            ) {
                                continue
                            }
                            val sourceRange = spoken.sourceRange(start, end)
                            // A TtsSpan can replace one word with several.
                            if (sourceRange != lastSourceRange) {
                                lastMarkerFrame = frame
                                lastSourceRange = sourceRange
                                callback.rangeStart(frame, sourceRange.first, sourceRange.second)
                            }
                        }
                        if (pcmBytes > 0 &&
                            callback.audioAvailable(pcmBuffer, 0, pcmBytes) !=
                            TextToSpeech.SUCCESS
                        ) {
                            // Android stops the target callback before invoking onStop().
                            // Returning false stops native synthesis immediately while
                            // preserving the callback's own terminal state.
                            callbackRefused = true
                            return false
                        }
                        return true
                    }
                },
            )
            if (!callbackRefused && !closing) {
                callback.done()
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            reportFailure(callback, started, callbackRefused, error)
        } catch (error: ExecutionException) {
            reportFailure(callback, started, callbackRefused, error.cause ?: error)
        } catch (error: IOException) {
            reportFailure(callback, started, callbackRefused, error)
        } catch (error: RuntimeException) {
            reportFailure(callback, started, callbackRefused, error)
        } finally {
            if (leasedVoice != null) {
                releaseVoice()
            }
        }
    }

    override fun onStop() {
        // Under AOSP TextToSpeechService, stopForApp() releases the SynthHandler item lock before
        // invoking parameterless onStop(), so SynthThread can finish utterance A and start B before
        // A's onStop() runs. Per-request cancellation therefore stays strictly scoped to each
        // request's SynthesisCallback refusal (start()/audioAvailable()), while AudioTrack playback
        // is already halted synchronously by the framework inside callback.stop().
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            closing = true
            idleGeneration++
            idleUnloadTask?.cancel(false)
            idleUnloadTask = null
            trimPending = false
            loaded?.setCancelled(true)
            val toClose = detachOnClosingIfIdleLocked()
            if (toClose != null) {
                lifecycleExecutor.execute { closeQuietly(toClose) }
            }
            lifecycleExecutor.shutdown()
        }
        applicationContext.unregisterComponentCallbacks(memoryCallbacks)
        // Tear down framework synth/playback handlers first to release any blocked playback queue.
        super.onDestroy()
    }

    override fun onGetLanguage(): Array<String> = arrayOf("eng", "USA", "")

    override fun onIsLanguageAvailable(lang: String, country: String?, variant: String?): Int =
        checkLanguageAvailability(lang, country, variant).status

    override fun onLoadLanguage(lang: String, country: String?, variant: String?): Int {
        val status = onIsLanguageAvailable(lang, country, variant)
        if (status >= 0) {
            prefetchAsync()
        }
        return status
    }

    override fun onGetVoices(): List<Voice> = supportedVoices

    override fun onGetDefaultVoiceNameFor(
        lang: String,
        country: String?,
        variant: String?,
    ): String? = checkLanguageAvailability(lang, country, variant) { localeKey ->
        VoicePreferences.getPreferredVoice(applicationContext, localeKey)
    }.voice?.voiceName

    override fun onIsValidVoiceName(voiceName: String): Int =
        if (getRuneVoxVoiceByName(voiceName) != null) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onLoadVoice(voiceName: String): Int {
        val status = onIsValidVoiceName(voiceName)
        if (status == TextToSpeech.SUCCESS) {
            prefetchAsync()
        }
        return status
    }

    private fun prefetchAsync() {
        synchronized(stateLock) {
            if (closing || loaded != null || loading != null) {
                return
            }
            trimPending = false
            loading = submitLoadLocked()
        }
    }

    private fun submitLoadLocked(): Future<NativeVoice?> {
        val appAssets = applicationContext.assets
        return lifecycleExecutor.submit<NativeVoice?> {
            if (closing) {
                return@submit null
            }
            var initialized = false
            val created = try {
                NativeVoice(appAssets).also { initialized = true }
            } finally {
                if (!initialized) {
                    synchronized(stateLock) { loading = null }
                }
            }
            val trimmed: Boolean
            val keep: Boolean
            synchronized(stateLock) {
                loading = null
                trimmed = !closing && activeUsers == 0 && trimPending
                keep = !closing && !trimmed
                if (keep) {
                    loaded = created
                    loadCount.incrementAndGet()
                    if (activeUsers == 0) {
                        scheduleIdleUnloadLocked()
                    }
                } else {
                    trimPending = false
                }
            }
            if (keep) {
                return@submit created
            }
            closeQuietly(created)
            if (trimmed) {
                unloadCount.incrementAndGet()
            }
            null
        }
    }

    private fun scheduleIdleUnloadLocked() {
        if (closing || activeUsers > 0 || loaded == null) {
            return
        }
        val gen = ++idleGeneration
        idleUnloadTask?.cancel(false)
        idleUnloadTask = lifecycleExecutor.schedule(
            { unloadIfIdle(gen) },
            IDLE_UNLOAD_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun detachOnClosingIfIdleLocked(): NativeVoice? {
        if (!closing || activeUsers > 0) {
            return null
        }
        val toClose = loaded
        loaded = null
        loading = null
        return toClose
    }

    private fun acquireVoice(): NativeVoice? {
        val future: Future<NativeVoice?>
        synchronized(stateLock) {
            if (closing) {
                return null
            }
            idleGeneration++
            idleUnloadTask?.cancel(false)
            idleUnloadTask = null
            trimPending = false
            loaded?.let { existing ->
                activeUsers++
                return existing
            }
            future = loading ?: submitLoadLocked().also { loading = it }
            activeUsers++
        }
        var voice: NativeVoice? = null
        try {
            voice = future.get()?.takeUnless { closing }
        } finally {
            // An interrupted load stays registered in `loading`, so a retry reuses it.
            if (voice == null) {
                releaseVoice()
            }
        }
        return voice
    }

    private fun releaseVoice() {
        val toClose = synchronized(stateLock) {
            check(activeUsers > 0) { "Voice released more often than acquired" }
            activeUsers--
            if (activeUsers == 0 && !closing) {
                if (trimPending && loaded != null) {
                    unloadNowLocked()
                } else {
                    scheduleIdleUnloadLocked()
                }
            }
            detachOnClosingIfIdleLocked()
        }
        if (toClose != null) {
            closeQuietly(toClose)
        }
    }

    private fun requestTrimUnload() {
        synchronized(stateLock) {
            if (closing || (loaded == null && loading == null)) {
                return
            }
            if (activeUsers > 0 || loaded == null) {
                trimPending = true
                return
            }
            unloadNowLocked()
        }
    }

    private fun unloadNowLocked() {
        trimPending = false
        idleUnloadTask?.cancel(false)
        idleUnloadTask = null
        val gen = ++idleGeneration
        lifecycleExecutor.execute { unloadIfIdle(gen) }
    }

    private fun unloadIfIdle(expectedGen: Long) {
        val toClose = synchronized(stateLock) {
            if (closing || activeUsers > 0 || idleGeneration != expectedGen) {
                return
            }
            val voice = loaded
            loaded = null
            idleUnloadTask = null
            voice
        }
        if (toClose != null) {
            closeQuietly(toClose)
            unloadCount.incrementAndGet()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun closeQuietly(voice: NativeVoice) {
        try {
            voice.close()
        } catch (error: Exception) {
            Log.e(TAG, "Close failed", error)
        }
    }

    private fun reportFailure(
        callback: SynthesisCallback,
        started: Boolean,
        callbackRefused: Boolean,
        error: Throwable,
    ) {
        if (!callbackRefused && !closing && !callback.hasFinished()) {
            Log.e(TAG, "Synthesis failed", error)
            if (started) {
                // Framework playImpl() calls done() once for started callbacks; calling done()
                // here too would dispatch duplicate onError() on FileSynthesisCallback.
                callback.error()
            } else {
                failPreStart(callback, TextToSpeech.ERROR)
            }
        }
    }

    companion object {
        private const val TAG = "RuneVoxVoice"
        private const val MIN_SPEECH_RATE = 0.1f
        private const val MIN_PITCH = 0.25f
        private const val MARKER_BATCH_CAPACITY = 64
        private const val IDLE_UNLOAD_DELAY_MS = 60_000L

        internal val loadCount = AtomicInteger(0)
        internal val unloadCount = AtomicInteger(0)

        private fun failPreStart(callback: SynthesisCallback, errorCode: Int) {
            if (errorCode == TextToSpeech.ERROR) {
                callback.error()
            } else {
                callback.error(errorCode)
            }
            callback.done()
        }
    }
}
