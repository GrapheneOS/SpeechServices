package app.grapheneos.speechservices.tts

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import java.io.IOException
import java.util.EnumMap

/** Owns a native RuneVox engine. Voice packs other than the default load when first used. */
internal class NativeVoice(private val assets: AssetManager) : AutoCloseable {
    private val lifecycleLock = Any()
    private val voiceLock = Any()
    private val voiceTokens = EnumMap<RuneVoxVoice, Long>(RuneVoxVoice::class.java)
    private var handle: Long = 0L

    /** Sample rate of the mono PCM audio from this engine. */
    val sampleRateHz: Int

    init {
        val names = arrayOf(
            "lexicon.bin",
            "g2p.tensors",
            "base-en-44k.runevox",
            defaultRuneVoxVoice.assetPath,
        )
        val files = arrayOfNulls<AssetFileDescriptor>(names.size)
        var created = 0L
        var initSucceeded = false
        var closeFailure: IOException? = null
        try {
            val fds = IntArray(names.size)
            val offsets = LongArray(names.size)
            val lengths = LongArray(names.size)
            for (i in names.indices) {
                val fd = assets.openFd(names[i])
                files[i] = fd
                fds[i] = fd.parcelFileDescriptor.fd
                offsets[i] = fd.startOffset
                lengths[i] = fd.length
            }
            created = nativeCreate(fds, offsets, lengths)
            if (created == 0L) {
                throw IOException("Voice initialization returned no handle")
            }
            val reportedRate = nativeGetSampleRate(created)
            if (reportedRate <= 0) {
                throw IOException("Invalid RuneVox sample rate: $reportedRate")
            }
            sampleRateHz = reportedRate
            handle = created
            initSucceeded = true
        } finally {
            for (file in files) {
                if (file == null) {
                    continue
                }
                try {
                    file.close()
                } catch (error: IOException) {
                    if (closeFailure == null) {
                        closeFailure = error
                    } else {
                        closeFailure.addSuppressed(error)
                    }
                }
            }
            if (!initSucceeded || closeFailure != null) {
                handle = 0L
                if (created != 0L) {
                    nativeDestroy(created)
                }
            }
        }
        closeFailure?.let { throw it }
    }

    fun setCancelled(cancelled: Boolean) {
        synchronized(lifecycleLock) {
            if (handle != 0L) {
                nativeSetCancelled(handle, cancelled)
            }
        }
    }

    fun ensureVoiceLoaded(voice: RuneVoxVoice) {
        val currentHandle = synchronized(lifecycleLock) { handle }
        check(currentHandle != 0L) { "Voice handle is closed" }
        resolveVoiceToken(currentHandle, voice)
    }

    /** [dayFirst] reads an ambiguous slash date such as 03/04/2026 as 3 April, not March 4. */
    @Suppress("LongParameterList")
    fun synthesize(
        voice: RuneVoxVoice,
        text: String,
        speed: Float,
        pitch: Float,
        dayFirst: Boolean,
        pcmBuffer: ByteArray,
        markerBuffer: IntArray,
        sink: SynthesisSink,
    ): Long {
        val currentHandle = synchronized(lifecycleLock) { handle }
        check(currentHandle != 0L) { "Voice handle is closed" }
        val voiceToken = resolveVoiceToken(currentHandle, voice)
        return nativeSynthesize(
            currentHandle,
            voiceToken,
            text.toCharArray(),
            speed,
            pitch,
            dayFirst,
            pcmBuffer,
            markerBuffer,
            sink,
        )
    }

    private fun resolveVoiceToken(currentHandle: Long, voice: RuneVoxVoice): Long {
        if (voice == defaultRuneVoxVoice) {
            return DEFAULT_VOICE_TOKEN
        }
        synchronized(voiceLock) {
            voiceTokens[voice]?.let { return it }
            val loadedToken = assets.openFd(voice.assetPath).use { fd ->
                nativeLoadVoice(
                    currentHandle,
                    fd.parcelFileDescriptor.fd,
                    fd.startOffset,
                    fd.length,
                )
            }
            if (loadedToken == 0L) {
                throw IOException("Voice pack load returned no token for ${voice.voiceName}")
            }
            voiceTokens[voice] = loadedToken
            return loadedToken
        }
    }

    override fun close() {
        val toDestroy = synchronized(lifecycleLock) {
            val current = handle
            handle = 0L
            current
        }
        if (toDestroy != 0L) {
            nativeDestroy(toDestroy)
        }
    }

    interface SynthesisSink {
        /**
         * Receives batched word-range markers (`markerCount` triples in `markerBuffer`) followed by
         * `pcmBytes` of PCM16 LE mono audio in `pcmBuffer`. Returning `false` stops synthesis.
         */
        fun onChunk(pcmBytes: Int, markerCount: Int): Boolean
    }

    private external fun nativeCreate(fds: IntArray, offsets: LongArray, lengths: LongArray): Long
    private external fun nativeGetSampleRate(handle: Long): Int
    private external fun nativeLoadVoice(handle: Long, fd: Int, offset: Long, length: Long): Long
    private external fun nativeSetCancelled(handle: Long, cancelled: Boolean)

    @Suppress("LongParameterList")
    private external fun nativeSynthesize(
        handle: Long,
        voice: Long,
        textUtf16: CharArray,
        speed: Float,
        pitch: Float,
        dayFirst: Boolean,
        pcmBuffer: ByteArray,
        markerBuffer: IntArray,
        sink: SynthesisSink,
    ): Long

    private external fun nativeDestroy(handle: Long)

    companion object {
        private const val DEFAULT_VOICE_TOKEN = 0L

        init {
            System.loadLibrary("runevox_android")
        }
    }
}
