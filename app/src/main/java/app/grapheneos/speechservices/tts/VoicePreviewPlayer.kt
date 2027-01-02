package app.grapheneos.speechservices.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Rate and pitch multipliers used for an in-process RuneVox voice preview. */
internal data class PreviewControls(val speed: Float, val pitch: Float)

/**
 * Direct in-process preview player backed by [NativeVoice] and [AudioTrack].
 *
 * Bypasses Android's public [android.speech.tts.TextToSpeech] client so previews always synthesize
 * with RuneVox itself, never fall back to another installed engine, and never block the UI thread.
 */
internal class VoicePreviewPlayer(context: Context) : AutoCloseable {
    /** How a preview ended. [COMPLETED] means that all of its audio was played. */
    enum class Outcome { COMPLETED, CANCELLED, FAILED }

    private val appContext = context.applicationContext
    private val assets = appContext.assets
    private val audioManager: AudioManager? =
        appContext.getSystemService(AudioManager::class.java)
    private val previewAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val stateLock = Any()
    private val trackLock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RuneVoxPreview").apply { isDaemon = true }
    }
    private val cancelExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RuneVoxPreviewCancel").apply { isDaemon = true }
    }

    private var nativeVoice: NativeVoice? = null
    private var activeVoice: NativeVoice? = null
    private var activeTrack: AudioTrack? = null
    private var generation: Long = 0L
    private var closed: Boolean = false

    /**
     * Cancels any in-progress preview and queues a fresh preview of [voice].
     *
     * Returns a positive playback token, or [INVALID_TOKEN] if this player is already closed.
     */
    @Suppress("TooGenericExceptionCaught") // Rust JNI maps native errors to RuntimeException.
    fun play(
        voice: RuneVoxVoice,
        text: String,
        readControls: () -> PreviewControls,
        onFinished: (token: Long, outcome: Outcome) -> Unit,
    ): Long {
        val trackToInterrupt: AudioTrack?
        val token = synchronized(stateLock) {
            if (closed) {
                return INVALID_TOKEN
            }
            val next = ++generation
            activeVoice?.setCancelled(true)
            trackToInterrupt = activeTrack
            next
        }
        interruptTrackAsync(trackToInterrupt)
        try {
            executor.execute {
                val outcome = try {
                    runPreview(token, voice, text, readControls)
                    if (isTokenActive(token)) Outcome.COMPLETED else Outcome.CANCELLED
                } catch (error: Exception) {
                    if (isTokenActive(token)) {
                        Log.e(TAG, "Voice preview failed for ${voice.voiceName}", error)
                        Outcome.FAILED
                    } else {
                        Outcome.CANCELLED
                    }
                }
                onFinished(token, outcome)
            }
        } catch (_: RejectedExecutionException) {
            return INVALID_TOKEN
        }
        return token
    }

    /** Immediately cancels any queued or playing preview while keeping the native handle warm. */
    fun stop() {
        val trackToInterrupt = synchronized(stateLock) {
            if (closed) {
                return
            }
            generation++
            activeVoice?.setCancelled(true)
            activeTrack
        }
        interruptTrackAsync(trackToInterrupt)
    }

    /**
     * Cancels any active preview and releases the native engine once idle so backgrounding the
     * settings screen does not keep a second native model resident in memory.
     */
    fun releaseEngine() {
        val releaseGen: Long
        val trackToInterrupt: AudioTrack?
        synchronized(stateLock) {
            if (closed) {
                return
            }
            releaseGen = ++generation
            activeVoice?.setCancelled(true)
            trackToInterrupt = activeTrack
        }
        interruptTrackAsync(trackToInterrupt)
        try {
            executor.execute {
                val shouldClose = synchronized(stateLock) {
                    closed || generation == releaseGen
                }
                if (!shouldClose) {
                    return@execute
                }
                val toClose = nativeVoice
                nativeVoice = null
                synchronized(stateLock) {
                    if (activeVoice === toClose) {
                        activeVoice = null
                    }
                }
                closeQuietly(toClose)
            }
        } catch (_: RejectedExecutionException) {
            // Executor already shut down.
        }
    }

    override fun close() {
        val trackToInterrupt = synchronized(stateLock) {
            if (closed) {
                return
            }
            closed = true
            generation++
            activeVoice?.setCancelled(true)
            activeTrack
        }
        interruptTrackAsync(trackToInterrupt)
        try {
            executor.execute {
                val toClose = nativeVoice
                nativeVoice = null
                synchronized(stateLock) {
                    activeVoice = null
                }
                closeQuietly(toClose)
            }
        } catch (_: RejectedExecutionException) {
            // Executor already shut down.
        }
        executor.shutdown()
        cancelExecutor.shutdown()
    }

    internal fun hasLoadedEngine(): Boolean = synchronized(stateLock) {
        activeVoice != null
    }

    private fun runPreview(
        token: Long,
        voice: RuneVoxVoice,
        text: String,
        readControls: () -> PreviewControls,
    ) {
        if (!isTokenActive(token)) {
            return
        }
        val engine = getOrCreateEngine()
        val controls = readControls()
        engine.ensureVoiceLoaded(voice)
        synchronized(stateLock) {
            if (closed || generation != token) {
                return
            }
            engine.setCancelled(false)
        }
        val track = createAudioTrack(engine.sampleRateHz)
        val installed = synchronized(stateLock) {
            if (closed || generation != token) {
                false
            } else {
                activeTrack = track
                true
            }
        }
        if (!installed) {
            track.release()
            return
        }
        streamToTrack(engine, track, voice, text, controls, token)
    }

    private fun getOrCreateEngine(): NativeVoice {
        nativeVoice?.let { return it }
        val created = NativeVoice(assets)
        nativeVoice = created
        synchronized(stateLock) {
            activeVoice = created
        }
        return created
    }

    private fun createAudioTrack(sampleRateHz: Int): AudioTrack {
        val minBufferBytes = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            throw IOException("AudioTrack.getMinBufferSize failed: $minBufferBytes")
        }
        val bufferBytes = maxOf(minBufferBytes, PCM_CHUNK_BYTES * AUDIO_BUFFER_CHUNKS)
        val track = AudioTrack.Builder()
            .setAudioAttributes(previewAudioAttributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IOException("AudioTrack failed to initialize (state=${track.state})")
        }
        return track
    }

    @Suppress("LongParameterList")
    private fun streamToTrack(
        engine: NativeVoice,
        track: AudioTrack,
        voice: RuneVoxVoice,
        text: String,
        controls: PreviewControls,
        token: Long,
    ) {
        var totalBytesWritten = 0L
        var writeFailed = false
        var audioFocusRequest: AudioFocusRequest? = null
        try {
            if (!isTokenActive(token)) {
                return
            }
            audioFocusRequest = requestPreviewAudioFocus(token)
            if (!isTokenActive(token)) {
                return
            }
            track.play()
            if (!isTokenActive(token)) {
                return
            }
            val pcmBuffer = ByteArray(PCM_CHUNK_BYTES)
            val markerBuffer = IntArray(MARKER_BUFFER_INTS)
            engine.synthesize(
                voice = voice,
                text = text,
                speed = controls.speed,
                pitch = controls.pitch,
                dayFirst = usesDayFirstDates(appContext, text),
                pcmBuffer = pcmBuffer,
                markerBuffer = markerBuffer,
                sink = object : NativeVoice.SynthesisSink {
                    override fun onChunk(pcmBytes: Int, markerCount: Int): Boolean {
                        val written = writeChunkToTrack(track, pcmBuffer, pcmBytes, token)
                        if (written < 0L) {
                            writeFailed = true
                            return false
                        }
                        totalBytesWritten += written
                        return isTokenActive(token)
                    }
                },
            )
            if (writeFailed) {
                throw IOException("AudioTrack write failed during preview")
            }
            val speechFrames = totalBytesWritten / BYTES_PER_PCM16_FRAME
            if (isTokenActive(token)) {
                if (speechFrames == 0L) {
                    throw IOException("Preview produced no audio")
                }
                drainTrack(track, speechFrames, engine.sampleRateHz, token)
            }
        } finally {
            synchronized(trackLock) {
                synchronized(stateLock) {
                    if (activeTrack === track) {
                        activeTrack = null
                    }
                }
                releaseTrack(track)
            }
            if (audioFocusRequest != null) {
                audioManager?.abandonAudioFocusRequest(audioFocusRequest)
            }
        }
    }

    private fun requestPreviewAudioFocus(token: Long): AudioFocusRequest? {
        val manager = audioManager ?: return null
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(previewAudioAttributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                ) {
                    cancelToken(token)
                }
            }
            .build()
        val result = manager.requestAudioFocus(request)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            manager.abandonAudioFocusRequest(request)
            throw IOException("Audio focus request denied (result=$result)")
        }
        return request
    }

    private fun cancelToken(token: Long) {
        val trackToInterrupt = synchronized(stateLock) {
            if (closed || generation != token) {
                return
            }
            generation++
            activeVoice?.setCancelled(true)
            activeTrack
        }
        interruptTrackAsync(trackToInterrupt)
    }

    private fun writeChunkToTrack(
        track: AudioTrack,
        pcmBuffer: ByteArray,
        pcmBytes: Int,
        token: Long,
    ): Long {
        var offset = 0
        while (offset < pcmBytes) {
            if (!isTokenActive(token)) {
                return offset.toLong()
            }
            val written = track.write(
                pcmBuffer,
                offset,
                pcmBytes - offset,
                AudioTrack.WRITE_BLOCKING,
            )
            if (written <= 0) {
                return if (isTokenActive(token)) -1L else offset.toLong()
            }
            offset += written
        }
        return offset.toLong()
    }

    private fun drainTrack(track: AudioTrack, speechFrames: Long, sampleRateHz: Int, token: Long) {
        // Pad with enough trailing silence to satisfy AudioTrack's start threshold even after a
        // late underrun or a clip shorter than the buffer, keeping the track in PLAYSTATE_PLAYING
        // so AudioFlinger plays every final speech frame while remaining immediately cancellable.
        val restartThresholdFrames = maxOf(
            track.startThresholdInFrames.toLong(),
            track.bufferSizeInFrames.toLong(),
        )
        val paddingFrames = restartThresholdFrames + DRAIN_PADDING_FRAMES
        writeSilenceFrames(track, paddingFrames, token)

        var playedFrames = track.playbackHeadPosition.toLong() and UNSIGNED_INT_MASK
        val remainingFrames = maxOf(0L, speechFrames - playedFrames)
        val expectedRemainingMs = (remainingFrames * MILLIS_PER_SECOND) / sampleRateHz
        val deadlineMs =
            SystemClock.elapsedRealtime() + expectedRemainingMs + DRAIN_TIMEOUT_MARGIN_MS
        while (isTokenActive(token) && SystemClock.elapsedRealtime() < deadlineMs) {
            playedFrames = track.playbackHeadPosition.toLong() and UNSIGNED_INT_MASK
            if (playedFrames >= speechFrames || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                break
            }
            try {
                Thread.sleep(DRAIN_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        playedFrames = track.playbackHeadPosition.toLong() and UNSIGNED_INT_MASK
        if (playedFrames < speechFrames && isTokenActive(token)) {
            throw IOException(
                "AudioTrack drain incomplete (played=$playedFrames, speech=$speechFrames)",
            )
        }
    }

    private fun writeSilenceFrames(track: AudioTrack, frameCount: Long, token: Long) {
        val silenceBuffer = ByteArray(PCM_CHUNK_BYTES)
        var remainingBytes = frameCount * BYTES_PER_PCM16_FRAME
        while (remainingBytes > 0L && isTokenActive(token)) {
            val chunkBytes = minOf(remainingBytes, silenceBuffer.size.toLong()).toInt()
            if (writeChunkToTrack(track, silenceBuffer, chunkBytes, token) < 0L) {
                if (isTokenActive(token)) {
                    throw IOException("AudioTrack silence padding write failed during drain")
                }
                return
            }
            remainingBytes -= chunkBytes
        }
    }

    private fun releaseTrack(track: AudioTrack) {
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (_: IllegalStateException) {
            // Track was not started or already stopped.
        }
        track.release()
    }

    private fun interruptTrackAsync(track: AudioTrack?) {
        if (track == null) {
            return
        }
        try {
            cancelExecutor.execute {
                synchronized(trackLock) {
                    val stillActive = synchronized(stateLock) { activeTrack === track }
                    if (stillActive) {
                        try {
                            track.pause()
                            track.flush()
                        } catch (_: IllegalStateException) {
                            // Track has not started or is already stopped.
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Cancel executor already shut down.
        }
    }

    private fun isTokenActive(token: Long): Boolean = synchronized(stateLock) {
        !closed && generation == token
    }

    @Suppress("TooGenericExceptionCaught")
    private fun closeQuietly(voice: NativeVoice?) {
        if (voice == null) {
            return
        }
        try {
            voice.close()
        } catch (error: Exception) {
            Log.e(TAG, "Failed to close preview NativeVoice", error)
        }
    }

    companion object {
        private const val TAG = "RuneVoxPreview"
        const val INVALID_TOKEN = 0L
        private const val PCM_CHUNK_BYTES = 1_764
        private const val AUDIO_BUFFER_CHUNKS = 4
        private const val MARKER_BUFFER_INTS = 192
        private const val BYTES_PER_PCM16_FRAME = 2L
        private const val DRAIN_PADDING_FRAMES = 2_205L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val DRAIN_POLL_MS = 15L
        private const val DRAIN_TIMEOUT_MARGIN_MS = 2_000L
        private const val UNSIGNED_INT_MASK = 0xffffffffL
    }
}
