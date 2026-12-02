package app.grapheneos.speechservices.tts

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.text.SpannableString
import android.text.style.TtsSpan
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.speechservices.TtsSettingsActivity
import app.grapheneos.speechservices.tts.VoicePreviewPlayer.Outcome
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Tests the service, voice previews and settings screen the way Android and apps use them. */
@RunWith(AndroidJUnit4::class)
class RuneVoxTtsServiceTest {
    private data class RangeEvent(val start: Int, val end: Int, val frame: Int)

    private class UtteranceRecord {
        val latch = CountDownLatch(1)
        val sampleRateHz = AtomicInteger(-1)
        val audioFormat = AtomicInteger(-1)
        val channelCount = AtomicInteger(-1)
        val audioBytes = AtomicInteger(0)
        val doneCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val errorCount = AtomicInteger(0)
        val lastErrorCode = AtomicInteger(Int.MIN_VALUE)
        val stopTriggered = AtomicBoolean(false)
        val ranges = CopyOnWriteArrayList<RangeEvent>()

        @Volatile var stopAfterFirstAudio: Boolean = false
    }

    private class FallbackCase(
        val requestedName: String,
        val country: String,
        val expectedName: String,
    )

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val rawPreferences = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("runevox_voice_preferences", Context.MODE_PRIVATE)
    private val savedPreferences = rawPreferences.all.toMap()

    @Before
    fun clearVoicePreferences() {
        VoicePreferences.clearAll(context)
    }

    @After
    fun restoreVoicePreferences() {
        rawPreferences.edit(commit = true) {
            clear()
            for ((key, value) in savedPreferences) {
                putString(key, value as? String)
            }
        }
    }

    @Test
    fun synthesizesEveryVoiceWithSpeedPitchMarkersAndCancellation() {
        val enginePackage = context.packageName
        val createdFiles = mutableListOf<File>()
        var activeTts: TextToSpeech? = null
        try {
            val initLatch = CountDownLatch(1)
            val initStatus = AtomicInteger(-1)
            val records = ConcurrentHashMap<String, UtteranceRecord>()
            val tts = TextToSpeech(
                context,
                { status ->
                    initStatus.set(status)
                    initLatch.countDown()
                },
                enginePackage,
            ).also { activeTts = it }
            assertTrue("TTS init timed out", initLatch.await(15, TimeUnit.SECONDS))
            assertEquals("TTS init failed", TextToSpeech.SUCCESS, initStatus.get())

            // Catalog and regional locale availability checks (independent of production enum values).
            val advertisedVoices = tts.voices.orEmpty()
            val localeAu = Locale.Builder().setLanguage("en").setRegion("AU").build()
            val localeIn = Locale.Builder().setLanguage("en").setRegion("IN").build()
            val localeIe = Locale.Builder().setLanguage("en").setRegion("IE").build()
            val localeZa = Locale.Builder().setLanguage("en").setRegion("ZA").build()
            val localeNz = Locale.Builder().setLanguage("en").setRegion("NZ").build()
            val expectedLocalesByName = LinkedHashMap<String, Locale>().apply {
                put("en_US", Locale.US)
                put("en_US-2", Locale.US)
                put("en_US-3", Locale.US)
                put("en_US-4", Locale.US)
                put("en_US-5", Locale.US)
                put("en_US-6", Locale.US)
                put("en_GB", Locale.UK)
                put("en_GB-2", Locale.UK)
                put("en_GB-3", Locale.UK)
                put("en_GB-4", Locale.UK)
                put("en_GB-5", Locale.UK)
                put("en_GB-6", Locale.UK)
                put("en_CA", Locale.CANADA)
                put("en_AU", localeAu)
                put("en_IN", localeIn)
                put("en_IN-2", localeIn)
                put("en_IE", localeIe)
                put("en_ZA", localeZa)
                put("en_ZA-2", localeZa)
            }
            assertEquals("Expected all 19 bundled voices", 19, advertisedVoices.size)
            assertEquals(expectedLocalesByName.keys, advertisedVoices.map { it.name }.toSet())
            for (voice in advertisedVoices) {
                assertEquals(
                    "Unexpected locale for ${voice.name}",
                    expectedLocalesByName[voice.name],
                    voice.locale,
                )
                assertEquals("Expected QUALITY_VERY_HIGH", Voice.QUALITY_VERY_HIGH, voice.quality)
                assertEquals("Expected LATENCY_VERY_LOW", Voice.LATENCY_VERY_LOW, voice.latency)
                assertFalse("Bundled voice must be offline", voice.isNetworkConnectionRequired)
                assertTrue("Bundled voice features must be empty", voice.features.isEmpty())
            }
            val defaultVoiceName = tts.defaultVoice?.name
            if (defaultVoiceName != null) {
                assertTrue(
                    "Default voice ($defaultVoiceName) must be one of the 19 bundled voices",
                    defaultVoiceName in expectedLocalesByName.keys,
                )
            }

            val variantStatus = tts.isLanguageAvailable(
                Locale.Builder().setLanguage("en").setRegion("US").setVariant("POSIX").build(),
            )
            assertEquals(
                "Unsupported BCP-47 variant on en_US should report LANG_COUNTRY_AVAILABLE",
                TextToSpeech.LANG_COUNTRY_AVAILABLE,
                variantStatus,
            )
            val gbVariantStatus = tts.isLanguageAvailable(
                Locale.Builder().setLanguage("en").setRegion("GB").setVariant("POSIX").build(),
            )
            assertEquals(
                "Unsupported BCP-47 variant on en_GB should report LANG_COUNTRY_AVAILABLE",
                TextToSpeech.LANG_COUNTRY_AVAILABLE,
                gbVariantStatus,
            )
            @Suppress("DEPRECATION")
            val malformedVariantStatus = tts.isLanguageAvailable(Locale("en", "US", "us"))
            assertEquals(
                "Malformed 2-char variant on en_US is ignored and reports LANG_COUNTRY_VAR_AVAILABLE",
                TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE,
                malformedVariantStatus,
            )
            for (regionalLocale in listOf(
                Locale.US,
                Locale.UK,
                Locale.CANADA,
                localeAu,
                localeIn,
                localeIe,
                localeZa,
            )) {
                assertEquals(
                    "Regional locale $regionalLocale should report LANG_COUNTRY_VAR_AVAILABLE",
                    TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE,
                    tts.isLanguageAvailable(regionalLocale),
                )
            }
            assertEquals(
                "en_NZ should report LANG_AVAILABLE (fallback to en_US)",
                TextToSpeech.LANG_AVAILABLE,
                tts.isLanguageAvailable(localeNz),
            )
            assertEquals(
                "de_DE should report LANG_NOT_SUPPORTED",
                TextToSpeech.LANG_NOT_SUPPORTED,
                tts.isLanguageAvailable(Locale.GERMANY),
            )
            @Suppress("DEPRECATION")
            val invalidLocaleStatus = tts.isLanguageAvailable(Locale("e!g", "U!A", "bad!"))
            assertEquals(
                "Malformed 3-char locale reaching the service should report LANG_NOT_SUPPORTED",
                TextToSpeech.LANG_NOT_SUPPORTED,
                invalidLocaleStatus,
            )
            assertTrue(
                "en_US should be available",
                tts.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE,
            )
            assertEquals("setLanguage(Locale.US) must select en_US", "en_US", tts.voice?.name)

            // Unknown voice selection must fail cleanly without disturbing the active voice.
            val bogusVoice = Voice(
                "en_US-nonexistent",
                Locale.US,
                Voice.QUALITY_VERY_HIGH,
                Voice.LATENCY_VERY_LOW,
                false,
                emptySet(),
            )
            assertEquals(TextToSpeech.ERROR, tts.setVoice(bogusVoice))
            assertEquals("en_US", tts.voice?.name)

            // Install ONE listener for the entire test so late events from any earlier utterance
            // are always captured and asserted against their own utterance ID.
            tts.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) = Unit

                    override fun onBeginSynthesis(
                        utteranceId: String,
                        sampleRateInHz: Int,
                        audioFormat: Int,
                        channelCount: Int,
                    ) {
                        records[utteranceId]?.let { rec ->
                            rec.sampleRateHz.set(sampleRateInHz)
                            rec.audioFormat.set(audioFormat)
                            rec.channelCount.set(channelCount)
                        }
                    }

                    override fun onRangeStart(
                        utteranceId: String,
                        start: Int,
                        end: Int,
                        frame: Int,
                    ) {
                        records[utteranceId]?.ranges?.add(RangeEvent(start, end, frame))
                    }

                    override fun onAudioAvailable(utteranceId: String, audio: ByteArray) {
                        val rec = records[utteranceId] ?: return
                        if (audio.isNotEmpty()) {
                            assertEquals(
                                "PCM16 callback chunk must have even byte count",
                                0,
                                audio.size % 2,
                            )
                            rec.audioBytes.addAndGet(audio.size)
                            if (rec.stopAfterFirstAudio &&
                                rec.stopTriggered.compareAndSet(false, true)
                            ) {
                                tts.stop()
                            }
                        }
                    }

                    override fun onDone(utteranceId: String) {
                        records[utteranceId]?.let {
                            it.doneCount.incrementAndGet()
                            it.latch.countDown()
                        }
                    }

                    override fun onStop(utteranceId: String, interrupted: Boolean) {
                        records[utteranceId]?.let {
                            it.stopCount.incrementAndGet()
                            it.latch.countDown()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String) {
                        records[utteranceId]?.let {
                            it.errorCount.incrementAndGet()
                            it.latch.countDown()
                        }
                    }

                    override fun onError(utteranceId: String, errorCode: Int) {
                        records[utteranceId]?.let {
                            it.lastErrorCode.set(errorCode)
                            it.errorCount.incrementAndGet()
                            it.latch.countDown()
                        }
                    }
                },
            )

            val prompt = "The yellow mug is beside the sink."
            fun cacheWav(name: String): File = File(context.cacheDir, name).also(createdFiles::add)

            // 0. An unsupported language with no installed voice name must fail pre-start with
            //    ERROR_INVALID_REQUEST without invoking onBeginSynthesis.
            val unsupportedWav = cacheWav("unsupported_language.wav")
            val recUnsupported = UtteranceRecord()
            records["u_unsupported_language"] = recUnsupported
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.synthesizeToFile(
                    prompt,
                    voiceParams("fr_FR-unknown", "fra", "FRA"),
                    unsupportedWav,
                    "u_unsupported_language",
                ),
            )
            assertTrue(
                "Unsupported language request timed out",
                recUnsupported.latch.await(15, TimeUnit.SECONDS),
            )
            assertEquals(
                "Unsupported language must error once",
                1,
                recUnsupported.errorCount.get(),
            )
            assertEquals(
                "Unsupported language must fail with ERROR_INVALID_REQUEST",
                TextToSpeech.ERROR_INVALID_REQUEST,
                recUnsupported.lastErrorCode.get(),
            )
            assertEquals(
                "Unsupported language must not invoke onBeginSynthesis",
                -1,
                recUnsupported.sampleRateHz.get(),
            )
            assertEquals(
                "Unsupported language must never deliver onDone",
                0,
                recUnsupported.doneCount.get(),
            )

            val wav1 = cacheWav("test_1.wav")
            val wav2 = cacheWav("test_2.wav")

            // The phone's own speech rate and pitch must not affect the checks below.
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))

            // 1. Repeated synthesis must be deterministic.
            val rec1 = runToFile(tts, records, prompt, wav1, "u1")
            val rec2 = runToFile(tts, records, prompt, wav2, "u2")
            val bytes1 = wav1.readBytes()
            val bytes2 = wav2.readBytes()
            verifyWav44100MonoPcm16(bytes1, minPcmBytes = 40_000)
            assertEquals(
                "Repeated synthesis must be deterministic in length",
                bytes1.size,
                bytes2.size,
            )
            assertTrue("Repeated synthesis bytes must match", bytes1.contentEquals(bytes2))

            // 2. All 19 voices must sound different and share one loaded engine.
            val baseLoadsBeforeSweep = TextToSpeechServiceImpl.loadCount.get()
            val shortPrompt = "Hello from RuneVox."
            val pcmHashes = LinkedHashSet<String>()
            val voiceOutputs = LinkedHashMap<String, ByteArray>()
            val voicesByName = advertisedVoices.associateBy { it.name }

            for (entry in RuneVoxVoice.entries) {
                val androidVoice = checkNotNull(voicesByName[entry.voiceName])
                assertEquals(TextToSpeech.SUCCESS, tts.setVoice(androidVoice))
                val voiceWav = cacheWav("voice_${entry.voiceName}.wav")
                runToFile(tts, records, shortPrompt, voiceWav, "u_voice_${entry.voiceName}")
                val wavBytes = voiceWav.readBytes()
                verifyWav44100MonoPcm16(wavBytes, minPcmBytes = 20_000)
                voiceOutputs[entry.voiceName] = wavBytes
                pcmHashes.add(sha256Hex(wavBytes.copyOfRange(44, wavBytes.size)))
            }
            assertEquals(
                "All 19 voices must produce distinct audio waveforms",
                RuneVoxVoice.entries.size,
                pcmHashes.size,
            )
            assertEquals(
                "Switching across all 19 voices must not reload the shared base model",
                baseLoadsBeforeSweep,
                TextToSpeechServiceImpl.loadCount.get(),
            )

            // Regional setLanguage() selects the corresponding regional default voice (and falls
            // back to en_US for unmapped English regions like en_NZ).
            val regionalExpectations = LinkedHashMap<Locale, String>().apply {
                put(Locale.UK, "en_GB")
                put(Locale.CANADA, "en_CA")
                put(localeAu, "en_AU")
                put(localeIn, "en_IN")
                put(localeIe, "en_IE")
                put(localeZa, "en_ZA")
                put(localeNz, "en_US")
            }
            for ((locale, expectedVoiceName) in regionalExpectations) {
                assertTrue(
                    "setLanguage($locale) should succeed",
                    tts.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE,
                )
                assertEquals(
                    "setLanguage($locale) should select $expectedVoiceName",
                    expectedVoiceName,
                    tts.voice?.name,
                )
                val langWav = cacheWav("lang_${locale.country}.wav")
                runToFile(tts, records, shortPrompt, langWav, "u_lang_${locale.country}")
                assertTrue(
                    "setLanguage($locale) output must match $expectedVoiceName byte for byte",
                    langWav.readBytes().contentEquals(
                        checkNotNull(voiceOutputs[expectedVoiceName]),
                    ),
                )
            }

            // Per-locale user voice preferences (stored in device-protected storage) override
            // setLanguage() defaults without overriding explicit setVoice() requests.
            VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnUs3)
            VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnGb3)
            VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnIn2)
            VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnZa2)
            assertEquals(
                "Expected custom voice selections",
                setOf("en_US", "en_GB", "en_IN", "en_ZA"),
                VoicePreferences.getCustomVoices(context).keys,
            )
            assertTrue(tts.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Preferred en_US voice must be selected", "en_US-3", tts.voice?.name)
            val prefUsWav = cacheWav("pref_us.wav")
            runToFile(tts, records, shortPrompt, prefUsWav, "u_pref_us")
            assertTrue(
                "Preferred en_US-3 synthesis must match en_US-3 byte for byte",
                prefUsWav.readBytes().contentEquals(checkNotNull(voiceOutputs["en_US-3"])),
            )
            assertTrue(tts.setLanguage(Locale.UK) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Preferred en_GB voice must be selected", "en_GB-3", tts.voice?.name)
            val prefGbWav = cacheWav("pref_gb.wav")
            runToFile(tts, records, shortPrompt, prefGbWav, "u_pref_gb")
            assertTrue(
                "Preferred en_GB-3 synthesis must match en_GB-3 byte for byte",
                prefGbWav.readBytes().contentEquals(checkNotNull(voiceOutputs["en_GB-3"])),
            )
            assertTrue(tts.setLanguage(localeIn) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Preferred en_IN voice must be selected", "en_IN-2", tts.voice?.name)
            val prefInWav = cacheWav("pref_in.wav")
            runToFile(tts, records, shortPrompt, prefInWav, "u_pref_in")
            assertTrue(
                "Preferred en_IN-2 synthesis must match en_IN-2 byte for byte",
                prefInWav.readBytes().contentEquals(checkNotNull(voiceOutputs["en_IN-2"])),
            )
            assertTrue(tts.setLanguage(localeZa) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Preferred en_ZA voice must be selected", "en_ZA-2", tts.voice?.name)
            val prefZaWav = cacheWav("pref_za.wav")
            runToFile(tts, records, shortPrompt, prefZaWav, "u_pref_za")
            assertTrue(
                "Preferred en_ZA-2 synthesis must match en_ZA-2 byte for byte",
                prefZaWav.readBytes().contentEquals(checkNotNull(voiceOutputs["en_ZA-2"])),
            )
            assertTrue(tts.setLanguage(localeNz) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals(
                "Unmapped English region en_NZ should fall back to preferred US voice",
                "en_US-3",
                tts.voice?.name,
            )
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.setVoice(checkNotNull(voicesByName["en_US"])),
            )
            val explicitUsWav = cacheWav("explicit_us.wav")
            runToFile(tts, records, shortPrompt, explicitUsWav, "u_explicit_us")
            assertTrue(
                "Explicit setVoice(en_US) must not be overridden by US preference",
                explicitUsWav.readBytes().contentEquals(checkNotNull(voiceOutputs["en_US"])),
            )
            // An empty or no longer installed voiceName must still speak, using the preferred voice
            // for the requested region.
            val fallbackCases = listOf(
                FallbackCase(requestedName = "", country = "USA", expectedName = "en_US-3"),
                FallbackCase("en_US-unknown", "USA", "en_US-3"),
                FallbackCase("en_GB-unknown", "GBR", "en_GB-3"),
                FallbackCase("en_CA-unknown", "CAN", "en_CA"),
            )
            for (case in fallbackCases) {
                val fallbackWav = cacheWav("fallback_${case.country}_${case.requestedName}.wav")
                runToFile(
                    tts,
                    records,
                    shortPrompt,
                    fallbackWav,
                    "u_fallback_${case.country}_${case.requestedName}",
                    voiceParams(case.requestedName, "eng", case.country),
                )
                assertTrue(
                    "voiceName '${case.requestedName}' (${case.country}) must match " +
                        "${case.expectedName} byte for byte",
                    fallbackWav.readBytes()
                        .contentEquals(checkNotNull(voiceOutputs[case.expectedName])),
                )
            }
            VoicePreferences.clearAll(context)
            assertTrue(
                "Reset must clear custom selections",
                VoicePreferences.getCustomVoices(context).isEmpty(),
            )
            assertTrue(tts.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Reset must restore default en_US", "en_US", tts.voice?.name)
            assertTrue(tts.setLanguage(Locale.UK) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Reset must restore default en_GB", "en_GB", tts.voice?.name)
            assertTrue(tts.setLanguage(localeIn) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Reset must restore default en_IN", "en_IN", tts.voice?.name)
            assertTrue(tts.setLanguage(localeZa) >= TextToSpeech.LANG_AVAILABLE)
            assertEquals("Reset must restore default en_ZA", "en_ZA", tts.voice?.name)

            // Switching back to an earlier voice must give the same audio.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))
            val wavReturnDefault = cacheWav("return_default.wav")
            runToFile(tts, records, shortPrompt, wavReturnDefault, "u_return_default")
            assertTrue(
                "A -> B -> A return to default voice must be byte-identical",
                wavReturnDefault.readBytes().contentEquals(checkNotNull(voiceOutputs["en_US"])),
            )
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US-2"])))
            val wavReturnVoice2 = cacheWav("return_v2.wav")
            runToFile(tts, records, shortPrompt, wavReturnVoice2, "u_return_v2")
            assertTrue(
                "Cached non-default voice reuse must be byte-identical",
                wavReturnVoice2.readBytes().contentEquals(checkNotNull(voiceOutputs["en_US-2"])),
            )

            // Restore default voice for speed/pitch checks.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))

            // 3a. Native duration-scaled speed (1.37x bypasses Sonic -> exact 512-sample frame alignment)
            //     and residual Sonic (2.5x).
            val wavFast = cacheWav("test_fast.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.37f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, prompt, wavFast, "u_fast")
            val fastBytes = wavFast.readBytes()
            verifyWav44100MonoPcm16(fastBytes, minPcmBytes = 20_000)
            assertEquals(
                "1.37x native speed must bypass Sonic and emit exact 512-sample frames",
                0,
                (fastBytes.size - 44) % 1024,
            )
            assertTrue(
                "1.37x native speed WAV should be shorter than 1.0x (${fastBytes.size} vs ${bytes1.size})",
                fastBytes.size < (bytes1.size * 0.80).toInt() &&
                    fastBytes.size > (bytes1.size * 0.62).toInt(),
            )

            val wavVeryFast = cacheWav("test_very_fast.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(2.5f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, prompt, wavVeryFast, "u_very_fast")
            val veryFastBytes = wavVeryFast.readBytes()
            verifyWav44100MonoPcm16(veryFastBytes, minPcmBytes = 16_000)
            assertTrue(
                "2.5x speed WAV should be shorter than 1.37x (${veryFastBytes.size} vs ${fastBytes.size})",
                veryFastBytes.size < (fastBytes.size * 0.68).toInt(),
            )

            // 3b. Full AOSP speech-rate bounds (6.0x max and 0.1x min) work end-to-end cleanly.
            val wavMaxSpeed = cacheWav("test_max_speed.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(6.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, prompt, wavMaxSpeed, "u_max_speed")
            val maxSpeedBytes = wavMaxSpeed.readBytes()
            verifyWav44100MonoPcm16(maxSpeedBytes, minPcmBytes = 8_000)
            assertTrue(
                "6.0x speed WAV should be much shorter than 2.5x (${maxSpeedBytes.size} vs ${veryFastBytes.size})",
                maxSpeedBytes.size < (veryFastBytes.size * 0.55).toInt(),
            )

            val wavQuarterSpeed = cacheWav("test_quarter_speed.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(0.25f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, "Hi.", wavQuarterSpeed, "u_quarter_speed")
            val quarterSpeedBytes = wavQuarterSpeed.readBytes()
            verifyWav44100MonoPcm16(quarterSpeedBytes, minPcmBytes = 80_000)

            val wavMinSpeed = cacheWav("test_min_speed.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(0.1f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, "Hi.", wavMinSpeed, "u_min_speed")
            val minSpeedBytes = wavMinSpeed.readBytes()
            verifyWav44100MonoPcm16(minSpeedBytes, minPcmBytes = 200_000)
            assertTrue(
                "0.1x speed WAV should be substantially longer than 0.25x (${minSpeedBytes.size} vs ${quarterSpeedBytes.size})",
                minSpeedBytes.size > (quarterSpeedBytes.size * 2.0).toInt(),
            )

            // 3c. Native formant-preserving pitch control (1.0x speed, 1.25x pitch bypasses Sonic).
            val wavHighPitch = cacheWav("test_pitch.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.25f))
            runToFile(tts, records, prompt, wavHighPitch, "u_pitch")
            val pitchBytes = wavHighPitch.readBytes()
            verifyWav44100MonoPcm16(pitchBytes, minPcmBytes = 40_000)
            assertEquals(
                "1.25x native pitch must bypass Sonic and emit exact 512-sample frames",
                0,
                (pitchBytes.size - 44) % 1024,
            )
            val durationDeltaRatio =
                abs(pitchBytes.size - bytes1.size).toDouble() / bytes1.size.toDouble()
            assertTrue(
                "Native pitch-only shift should preserve duration within 2% (delta=$durationDeltaRatio)",
                durationDeltaRatio <= 0.02,
            )
            assertFalse(
                "Pitch-shifted waveform must differ from unity-pitch output",
                pitchBytes.contentEquals(bytes1),
            )

            // 3d. A long word that isn't in the lexicon must be pronounced, not spelled out.
            val wavLongWord = cacheWav("test_long_word.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            runToFile(tts, records, "Hexakosioihexekontahexaphobia.", wavLongWord, "u_long_word")
            val longWordBytes = wavLongWord.readBytes()
            verifyWav44100MonoPcm16(longWordBytes, minPcmBytes = 70_000)
            assertTrue(
                "A long unknown word must not be spelled out (${longWordBytes.size} B)",
                longWordBytes.size < 500_000,
            )

            // 4. Mid-stream FileSynthesisCallback cancellation with Sonic active (3.0x speed).
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(3.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            val wavSonicRef = cacheWav("test_sonic_ref.wav")
            runToFile(tts, records, prompt, wavSonicRef, "u_sonic_ref")
            val sonicRefBytes = wavSonicRef.readBytes()
            verifyWav44100MonoPcm16(sonicRefBytes, minPcmBytes = 12_000)

            val longText = "After the rain stopped, we carried the chairs outside. " +
                "She checked the time and caught the last train. " +
                "Please put the striped scarf in the blue box. " +
                "I thought you meant Tuesday, but the meeting is on Thursday. " +
                "A copper kettle hissed while the baker sliced a crusty loaf."
            val cancelFile = cacheWav("cancel.wav")
            val recFileCancel = UtteranceRecord().apply {
                stopAfterFirstAudio = true
            }
            records["u_file_cancel"] = recFileCancel
            if (cancelFile.exists()) {
                cancelFile.delete()
            }
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.synthesizeToFile(longText, Bundle(), cancelFile, "u_file_cancel"),
            )
            assertTrue(
                "File cancellation timed out",
                recFileCancel.latch.await(15, TimeUnit.SECONDS),
            )

            val wavAfterFileCancel = cacheWav("after_file_cancel.wav")
            runToFile(tts, records, prompt, wavAfterFileCancel, "u_after_file_cancel")
            val afterFileCancelBytes = wavAfterFileCancel.readBytes()
            verifyWav44100MonoPcm16(afterFileCancelBytes, minPcmBytes = 12_000)
            assertTrue(
                "Post-Sonic-cancel 3.0x synthesis must match earlier 3.0x reference",
                afterFileCancelBytes.contentEquals(sonicRefBytes),
            )
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))

            // 5. PlaybackSynthesisCallback (speak()) mid-stream cancellation on a non-default voice
            //    followed by deterministic recovery on default voice.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US-2"])))
            val recSpeakCancel = UtteranceRecord().apply {
                stopAfterFirstAudio = true
            }
            records["u_speak_cancel"] = recSpeakCancel
            val silentParams = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.0f)
            }
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.speak(longText, TextToSpeech.QUEUE_FLUSH, silentParams, "u_speak_cancel"),
            )
            assertTrue(
                "Playback cancellation timed out",
                recSpeakCancel.latch.await(15, TimeUnit.SECONDS),
            )
            assertEquals(44_100, recSpeakCancel.sampleRateHz.get())
            assertEquals(AudioFormat.ENCODING_PCM_16BIT, recSpeakCancel.audioFormat.get())
            assertEquals(1, recSpeakCancel.channelCount.get())

            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))
            val wavAfterSpeakCancel = cacheWav("after_speak_cancel.wav")
            runToFile(tts, records, prompt, wavAfterSpeakCancel, "u_after_speak_cancel")
            val afterSpeakBytes = wavAfterSpeakCancel.readBytes()
            verifyWav44100MonoPcm16(afterSpeakBytes, minPcmBytes = 40_000)
            assertTrue(
                "Post-speak-cancel synthesis must match reference without truncation",
                afterSpeakBytes.contentEquals(bytes1),
            )

            assertTrue(
                "File cancel must receive PCM before stop",
                recFileCancel.audioBytes.get() > 0,
            )
            assertEquals("File cancel must deliver onStop once", 1, recFileCancel.stopCount.get())
            assertEquals("File cancel must never deliver onDone", 0, recFileCancel.doneCount.get())
            assertEquals(
                "File cancel must never deliver onError",
                0,
                recFileCancel.errorCount.get(),
            )

            assertTrue(
                "Speak cancel must receive PCM before stop",
                recSpeakCancel.audioBytes.get() > 0,
            )
            assertEquals("Speak cancel must deliver onStop once", 1, recSpeakCancel.stopCount.get())
            assertEquals(
                "Speak cancel must never deliver onDone",
                0,
                recSpeakCancel.doneCount.get(),
            )
            assertEquals(
                "Speak cancel must never deliver onError",
                0,
                recSpeakCancel.errorCount.get(),
            )

            // 6. Word-level onRangeStart verification at 44.1 kHz on default and non-default voices.
            val rangePrompt = "Press [OK](https://example.org)\u200B!!! " +
                "[help](https://a.example)[center](https://b.example) " +
                "[25](https://a.example)[GB](https://b.example) " +
                "Hello,world! 🔔cafe\u0301 on Nov. 24, 2026 at 9:42 " +
                "[AM](https://a.example)!!! Ready?"
            for (voiceName in listOf("en_US", "en_US-4")) {
                assertEquals(
                    TextToSpeech.SUCCESS,
                    tts.setVoice(checkNotNull(voicesByName[voiceName])),
                )
                val recRange = UtteranceRecord()
                val uttId = "u_range_$voiceName"
                records[uttId] = recRange
                assertEquals(
                    TextToSpeech.SUCCESS,
                    tts.speak(rangePrompt, TextToSpeech.QUEUE_FLUSH, silentParams, uttId),
                )
                assertTrue(
                    "Range speak ($voiceName) timed out",
                    recRange.latch.await(20, TimeUnit.SECONDS),
                )
                Thread.sleep(300L)
                assertEquals(44_100, recRange.sampleRateHz.get())
                assertEquals(1, recRange.doneCount.get())
                assertEquals(0, recRange.errorCount.get())
                assertTrue(
                    "Range speak must emit multiple word markers",
                    recRange.ranges.size >= 16,
                )
                val totalFrames = recRange.audioBytes.get() / 2
                var prevFrame = -1
                var prevStart = -1
                for (ev in recRange.ranges) {
                    assertTrue(
                        "Invalid UTF-16 range $ev",
                        ev.start in 0 until ev.end && ev.end <= rangePrompt.length,
                    )
                    assertTrue("Non-monotonic frame $ev after $prevFrame", ev.frame >= prevFrame)
                    assertTrue("Non-monotonic start $ev after $prevStart", ev.start >= prevStart)
                    assertTrue(
                        "Marker frame $ev must be < totalFrames ($totalFrames)",
                        ev.frame < totalFrames,
                    )
                    prevFrame = ev.frame
                    prevStart = ev.start
                }
                assertTrue(
                    "Last marker frame ($prevFrame) must be past half of 44.1 kHz audio ($totalFrames)",
                    prevFrame > totalFrames / 2,
                )
                val highlighted = recRange.ranges.map { rangePrompt.substring(it.start, it.end) }
                assertTrue("Expected Press in $highlighted", "Press" in highlighted)
                assertTrue("Expected OK in $highlighted", "OK" in highlighted)
                assertTrue(
                    "Punctuation must not steal link spans: $highlighted",
                    "!!!" !in highlighted,
                )
                assertTrue("Expected help in $highlighted", "help" in highlighted)
                assertTrue("Expected center in $highlighted", "center" in highlighted)
                assertTrue("Expected 25 in $highlighted", "25" in highlighted)
                assertTrue("Expected GB in $highlighted", "GB" in highlighted)
                assertTrue(
                    "Markdown URL must never appear in highlighted spans: $highlighted",
                    highlighted.none { it.contains("example") || it.contains("](") },
                )
                assertTrue("Expected Hello in $highlighted", "Hello" in highlighted)
                assertTrue("Expected world in $highlighted", "world" in highlighted)
                assertTrue("Expected bell emoji in $highlighted", "🔔" in highlighted)
                assertTrue("Expected cafe+acute in $highlighted", "cafe\u0301" in highlighted)
                assertTrue("Expected Nov. in $highlighted", "Nov." in highlighted)
                assertTrue("Expected 9:42 in $highlighted", "9:42" in highlighted)
                assertTrue("Expected AM in $highlighted", "AM" in highlighted)
                assertTrue("Expected Ready? in $highlighted", "Ready?" in highlighted)
            }

            // 6b. TtsSpan text is spoken, while word ranges still refer to the app's own text.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))
            val spanCases = listOf(
                TtsSpan.TextBuilder("Settings").build() to "Settings",
                TtsSpan.DigitsBuilder("2026").build() to "2 0 2 6",
                TtsSpan.VerbatimBuilder("AM").build() to "ay M",
            )
            for ((index, case) in spanCases.withIndex()) {
                val (span, spokenText) = case
                val icon = SpannableString("\uFFFC").apply { setSpan(span, 0, 1, 0) }
                val spanWav = cacheWav("span_$index.wav")
                val plainWav = cacheWav("span_plain_$index.wav")
                runToFile(tts, records, icon, spanWav, "u_span_$index")
                runToFile(tts, records, spokenText, plainWav, "u_span_plain_$index")
                assertTrue(
                    "${span.type} must sound like '$spokenText'",
                    spanWav.readBytes().contentEquals(plainWav.readBytes()),
                )
            }
            // Punctuation beside a span must not split its range.
            val spanPrompt = SpannableString(
                "Code 2026. Tap \uFFFC, then say AM! (\uFFFC) opens at 9 AM today.",
            ).apply {
                setSpan(TtsSpan.DigitsBuilder("2026").build(), 5, 9, 0)
                setSpan(TtsSpan.TextBuilder("the gear icon").build(), 15, 16, 0)
                setSpan(TtsSpan.VerbatimBuilder("AM").build(), 27, 29, 0)
                setSpan(TtsSpan.TextBuilder("the front door").build(), 32, 33, 0)
                setSpan(TtsSpan.VerbatimBuilder("AM").build(), 46, 48, 0)
            }
            val recSpan = UtteranceRecord()
            records["u_span_range"] = recSpan
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.speak(spanPrompt, TextToSpeech.QUEUE_FLUSH, silentParams, "u_span_range"),
            )
            assertTrue("Span speak timed out", recSpan.latch.await(20, TimeUnit.SECONDS))
            Thread.sleep(300L)
            assertEquals(
                listOf(
                    "Code", "2026", "Tap", "\uFFFC", "then", "say", "AM",
                    "\uFFFC", "opens", "at", "9", "AM", "today.",
                ),
                recSpan.ranges.map { spanPrompt.substring(it.start, it.end) },
            )

            // 7. Sonic-active onRangeStart verification (3.0x speed at 44.1 kHz).
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))
            val sonicRangePrompt = "Fast playback highlights every word."
            val recSonicRange = UtteranceRecord()
            records["u_sonic_range"] = recSonicRange
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(3.0f))
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.speak(
                    sonicRangePrompt,
                    TextToSpeech.QUEUE_FLUSH,
                    silentParams,
                    "u_sonic_range",
                ),
            )
            assertTrue(
                "Sonic range speak timed out",
                recSonicRange.latch.await(15, TimeUnit.SECONDS),
            )
            Thread.sleep(250L)
            assertEquals(1, recSonicRange.doneCount.get())
            assertTrue("Sonic range speak must emit word markers", recSonicRange.ranges.size >= 4)
            var prevSonicFrame = -1
            for (ev in recSonicRange.ranges) {
                assertTrue(
                    "Invalid Sonic range $ev",
                    ev.start in 0 until ev.end && ev.end <= sonicRangePrompt.length,
                )
                assertTrue("Non-monotonic Sonic frame $ev", ev.frame >= prevSonicFrame)
                prevSonicFrame = ev.frame
            }
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))

            // 8. Multi-sentence + paragraph synthesis produces valid deterministic 44.1 kHz WAV.
            val wavMulti = cacheWav("test_multi.wav")
            runToFile(
                tts,
                records,
                "First sentence ends here. Second sentence follows!\n\nThird paragraph?",
                wavMulti,
                "u_multi",
            )
            verifyWav44100MonoPcm16(wavMulti.readBytes(), minPcmBytes = 80_000)

            // 9. UI_HIDDEN does not thrash-unload; TRIM_MEMORY_BACKGROUND unloads native weights
            //    while a non-default voice (en_US-2) is selected, and subsequent synthesis WITHOUT
            //    calling setVoice() again reloads base + voice pack with byte-exact WAV parity.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US-2"])))
            val unloadsBefore = TextToSpeechServiceImpl.unloadCount.get()
            val loadsBefore = TextToSpeechServiceImpl.loadCount.get()
            assertTrue("Expected at least one native load before trim", loadsBefore >= 1)

            val app = context.applicationContext as Application
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            }
            Thread.sleep(150L)
            assertEquals(
                "TRIM_MEMORY_UI_HIDDEN must not unload active engine",
                unloadsBefore,
                TextToSpeechServiceImpl.unloadCount.get(),
            )
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            }
            waitUntil("TRIM_MEMORY_BACKGROUND unloads the engine") {
                TextToSpeechServiceImpl.unloadCount.get() > unloadsBefore
            }

            val wavAfterTrim = cacheWav("test_after_trim.wav")
            runToFile(tts, records, shortPrompt, wavAfterTrim, "u_after_trim")
            assertTrue(
                "Post-trim synthesis must trigger fresh native engine reload",
                TextToSpeechServiceImpl.loadCount.get() > loadsBefore,
            )
            val afterTrimBytes = wavAfterTrim.readBytes()
            verifyWav44100MonoPcm16(afterTrimBytes, minPcmBytes = 20_000)
            assertTrue(
                "Post-trim reload synthesis for en_US-2 must match pre-trim reference byte for byte",
                afterTrimBytes.contentEquals(checkNotNull(voiceOutputs["en_US-2"])),
            )

            // 10. Greek text in a mixed alert is skipped, and only the English words are reported.
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(checkNotNull(voicesByName["en_US"])))
            assertEquals(TextToSpeech.SUCCESS, tts.setSpeechRate(1.0f))
            assertEquals(TextToSpeech.SUCCESS, tts.setPitch(1.0f))
            val bilingualAlert = "Πολιτική Προστασία. Civil Protection. Stay inside."
            val englishStart = bilingualAlert.indexOf("Civil")
            val wavBilingual = cacheWav("test_bilingual_alert.wav")
            runToFile(tts, records, bilingualAlert, wavBilingual, "u_bilingual_wav")
            verifyWav44100MonoPcm16(wavBilingual.readBytes(), minPcmBytes = 30_000)

            val bilingualSpeakRec = UtteranceRecord()
            records["u_bilingual_speak"] = bilingualSpeakRec
            assertEquals(
                TextToSpeech.SUCCESS,
                tts.speak(
                    bilingualAlert,
                    TextToSpeech.QUEUE_FLUSH,
                    silentParams,
                    "u_bilingual_speak",
                ),
            )
            assertTrue(
                "Bilingual speak timed out",
                bilingualSpeakRec.latch.await(30, TimeUnit.SECONDS),
            )
            assertEquals("Bilingual speak errored", 0, bilingualSpeakRec.errorCount.get())
            assertEquals(
                "Bilingual speak did not complete once",
                1,
                bilingualSpeakRec.doneCount.get(),
            )
            assertTrue(
                "Expected spoken English range anchors on bilingual alert",
                bilingualSpeakRec.ranges.isNotEmpty(),
            )
            val bilingualHighlighted = bilingualSpeakRec.ranges.map {
                bilingualAlert.substring(it.start, it.end)
            }
            for (range in bilingualSpeakRec.ranges) {
                assertTrue(
                    "Greek prose must not emit range anchors (got ${range.start}..${range.end})",
                    range.start >= englishStart && range.end <= bilingualAlert.length,
                )
            }
            assertTrue("Expected Civil in $bilingualHighlighted", "Civil" in bilingualHighlighted)
            assertTrue("Expected Stay in $bilingualHighlighted", "Stay" in bilingualHighlighted)
        } finally {
            activeTts?.shutdown()
            createdFiles.forEach { it.delete() }
        }
    }

    /** Uses the screen through its accessibility tree, the way TalkBack does. */
    @Test
    fun settingsScreenSelectsResetsAndPreviewsVoices() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnIn2)
        VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnZa2)
        val intent = Intent(context, TtsSettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // The screen must already be on: an activity that stopped while it was off can't turn it on.
        val wakeOutput =
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP")
        AutoCloseInputStream(wakeOutput).use { assertEquals("Waking the screen", -1, it.read()) }
        val activity = instrumentation.startActivitySync(intent)
        try {
            instrumentation.runOnMainSync { activity.setShowWhenLocked(true) }
            waitForNode("Voices heading") { it.text?.toString() == "Voices" && it.isHeading }

            // Selecting a voice saves it and moves the selection.
            assertTrue("en_US must start selected", voiceRow("en_US").isSelectedVoice())
            assertTrue(voiceRow("en_US-2").performAction(ACTION_CLICK.id))
            waitUntil("en_US-2 selected") {
                voiceRow("en_US-2").isSelectedVoice() && !voiceRow("en_US").isSelectedVoice()
            }
            assertEquals(
                RuneVoxVoice.EnUs2,
                VoicePreferences.getPreferredVoice(context, "en_US"),
            )

            // Reset restores every region, then hides itself.
            assertTrue(
                waitForNode("Reset button") { it.text?.toString() == "Reset" }
                    .firstSelfOrParent { it.isClickable }
                    .performAction(ACTION_CLICK.id),
            )
            waitUntil("en_US selected after Reset") { voiceRow("en_US").isSelectedVoice() }
            waitUntil("Reset hidden") { findNode { it.text?.toString() == "Reset" } == null }
            assertTrue(VoicePreferences.getCustomVoices(context).isEmpty())

            // The preview button must keep its description. TalkBack would speak a changed one, and
            // that stops the preview.
            assertTrue(previewButton("play preview").performAction(ACTION_CLICK.id))
            assertTrue(previewButton("stop preview").performAction(ACTION_CLICK.id))
            previewButton("play preview")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            waitUntil("settings screen closed") { activity.isDestroyed }
        }
    }

    private fun voiceRow(voiceName: String): AccessibilityNodeInfo = waitForNode(voiceName) {
        it.text?.split(" · ")?.last() == voiceName
    }.firstSelfOrParent { it.isCheckable }

    private fun previewButton(actionLabel: String): AccessibilityNodeInfo =
        waitForNode("$actionLabel button") { node ->
            node.contentDescription?.toString() == "Preview English (United States), Voice 1" &&
                node.firstSelfOrParent { it.isClickable }.actionList.any {
                    it.id == ACTION_CLICK.id && it.label?.toString() == actionLabel
                }
        }.firstSelfOrParent { it.isClickable }

    private fun AccessibilityNodeInfo.isSelectedVoice(): Boolean =
        checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE

    private fun AccessibilityNodeInfo.firstSelfOrParent(
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var node = this
        while (!matches(node)) {
            node = checkNotNull(node.parent)
        }
        return node
    }

    private fun findNode(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = if (matches(node)) {
            node
        } else {
            (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::search) }
        }
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Compose reports changes only to real accessibility services, so cached nodes go stale.
        uiAutomation.clearCache()
        return uiAutomation.rootInActiveWindow?.let(::search)
    }

    private fun waitForNode(
        description: String,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        waitUntil(description) {
            node = findNode(matches)
            node != null
        }
        return checkNotNull(node)
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (!condition()) {
            assertTrue("Timed out: $description", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(25L)
        }
    }

    @Test
    fun previewsPlayToTheEndAndCanBeStopped() {
        val player = VoicePreviewPlayer(context)
        try {
            assertEquals(
                Outcome.COMPLETED,
                player.preview(RuneVoxVoice.EnGb3, "Preview check.", speed = 1.5f),
            )
            assertTrue("The engine must stay loaded between previews", player.hasLoadedEngine())
            // This can be shorter than AudioTrack's start threshold.
            assertEquals(
                Outcome.COMPLETED,
                player.preview(RuneVoxVoice.EnUs, "Hi.", speed = 2.0f),
            )

            player.releaseEngine()
            waitUntil("preview engine released") { !player.hasLoadedEngine() }
            assertEquals(
                Outcome.COMPLETED,
                player.preview(RuneVoxVoice.EnGb, "Reloaded.", speed = 2.0f),
            )
            assertTrue("A preview must load the engine again", player.hasLoadedEngine())

            val longText = "This preview should be interrupted immediately when stop is called."
            assertEquals(
                Outcome.CANCELLED,
                player.preview(RuneVoxVoice.EnUs, longText, speed = 1.0f) { player.stop() },
            )
        } finally {
            player.close()
        }
        assertEquals(
            "A closed player must reject previews",
            VoicePreviewPlayer.INVALID_TOKEN,
            player.play(
                voice = RuneVoxVoice.EnUs,
                text = "Closed.",
                readControls = { PreviewControls(speed = 1.0f, pitch = 1.0f) },
                onFinished = { _, _ -> },
            ),
        )
    }

    /** Plays a preview and returns how it ended. */
    private fun VoicePreviewPlayer.preview(
        voice: RuneVoxVoice,
        text: String,
        speed: Float,
        afterStart: () -> Unit = {},
    ): Outcome {
        val result = CompletableFuture<Pair<Long, Outcome>>()
        val token = play(
            voice = voice,
            text = text,
            readControls = { PreviewControls(speed, pitch = 1.0f) },
            onFinished = { finishedToken, outcome -> result.complete(finishedToken to outcome) },
        )
        assertTrue("Preview token must be positive", token > 0L)
        afterStart()
        val (finishedToken, outcome) = result.get(15, TimeUnit.SECONDS)
        assertEquals("Finished token must match play token", token, finishedToken)
        return outcome
    }

    @Test
    fun packagesEveryVoiceAndLicense() {
        assertEquals(
            RuneVoxVoice.entries.map { it.assetPath }.toSet(),
            context.assets.list("voices").orEmpty().map { "voices/$it" }.toSet(),
        )
        for (project in listOf("runevox", "speechservices")) {
            assertEquals(
                setOf("CREDITS", "LICENSE"),
                context.assets.list("licenses/$project").orEmpty().toSet(),
            )
        }
    }

    @Test
    fun requestsResolveToTheRightVoice() {
        assertEquals(listOf("en_US", "en_GB", "en_IN", "en_ZA"), multiVoiceLocaleKeys)
        assertEquals(
            RuneVoxVoice.EnUs3,
            resolveSynthesisVoice("en_US-3", "fra", "FRA", ""),
        )
        assertEquals(
            RuneVoxVoice.EnGb2,
            resolveSynthesisVoice("en_GB-2", "eng", "USA", ""),
        )
        assertEquals(
            defaultRuneVoxVoice,
            resolveSynthesisVoice("en_US-unknown", "eng", "USA", ""),
        )
        assertEquals(
            RuneVoxVoice.EnGb3,
            resolveSynthesisVoice("en_GB-unknown", "eng", "GBR", "") { RuneVoxVoice.EnGb3 },
        )
        assertNull(resolveSynthesisVoice("fr_FR-unknown", "fra", "FRA", ""))
        assertEquals(
            defaultRuneVoxVoice,
            resolveSynthesisVoice(null, "eng", "USA", ""),
        )
        assertEquals(
            RuneVoxVoice.EnGb,
            resolveSynthesisVoice("", "eng", "GBR", ""),
        )
        assertEquals(
            RuneVoxVoice.EnCa,
            resolveSynthesisVoice(null, "eng", "CAN", ""),
        )
        assertEquals(
            RuneVoxVoice.EnAu,
            resolveSynthesisVoice(null, "eng", "AUS", ""),
        )
        assertEquals(
            RuneVoxVoice.EnIn,
            resolveSynthesisVoice(null, "eng", "IND", ""),
        )
        assertEquals(
            RuneVoxVoice.EnIe,
            resolveSynthesisVoice(null, "eng", "IRL", ""),
        )
        assertEquals(
            RuneVoxVoice.EnZa,
            resolveSynthesisVoice(null, "eng", "ZAF", ""),
        )
        assertEquals(
            defaultRuneVoxVoice,
            resolveSynthesisVoice("", "eng", "NZL", ""),
        )
        assertNull(resolveSynthesisVoice("", "fra", "FRA", ""))
    }

    @Test
    fun onlyValidSavedVoicesAreUsed() {
        // The public voice name is saved, not the internal pack ID.
        VoicePreferences.setPreferredVoice(context, RuneVoxVoice.EnGb3)
        assertEquals(
            mapOf("preferred_voice_en_GB" to "en_GB-3"),
            rawPreferences.all,
        )

        // Cross-locale, unknown, pack ID, or non-string stored preferences must safely fall back to
        // built-in defaults.
        rawPreferences.edit(commit = true) {
            putString("preferred_voice_en_US", "en_GB-2")
            putString("preferred_voice_en_GB", "vctk_p229")
            putString("preferred_voice_en_ZA", "en_ZA-unknown")
            putInt("preferred_voice_en_CA", 42)
        }
        assertNull(VoicePreferences.getPreferredVoice(context, "en_US"))
        assertNull(VoicePreferences.getPreferredVoice(context, "en_GB"))
        assertNull(VoicePreferences.getPreferredVoice(context, "en_ZA"))
        assertNull(VoicePreferences.getPreferredVoice(context, "en_CA"))
        assertTrue(VoicePreferences.getCustomVoices(context).isEmpty())
    }

    private fun voiceParams(voiceName: String, language: String, country: String): Bundle =
        Bundle().apply {
            putString("voiceName", voiceName)
            putString("language", language)
            putString("country", country)
        }

    private fun runToFile(
        tts: TextToSpeech,
        records: ConcurrentHashMap<String, UtteranceRecord>,
        text: CharSequence,
        outFile: File,
        utteranceId: String,
        params: Bundle = Bundle(),
    ): UtteranceRecord {
        if (outFile.exists()) {
            outFile.delete()
        }
        val rec = UtteranceRecord()
        records[utteranceId] = rec
        assertEquals(
            TextToSpeech.SUCCESS,
            tts.synthesizeToFile(text, params, outFile, utteranceId),
        )
        assertTrue("Synthesis $utteranceId timed out", rec.latch.await(30, TimeUnit.SECONDS))
        assertEquals("Synthesis $utteranceId errored", 0, rec.errorCount.get())
        assertEquals("Synthesis $utteranceId stopped unexpectedly", 0, rec.stopCount.get())
        assertEquals("Synthesis $utteranceId did not complete once", 1, rec.doneCount.get())
        assertEquals("Expected 44.1 kHz onBeginSynthesis", 44_100, rec.sampleRateHz.get())
        assertEquals(
            "Expected PCM16 onBeginSynthesis",
            AudioFormat.ENCODING_PCM_16BIT,
            rec.audioFormat.get(),
        )
        assertEquals("Expected mono onBeginSynthesis", 1, rec.channelCount.get())
        return rec
    }

    private fun verifyWav44100MonoPcm16(wav: ByteArray, minPcmBytes: Int) {
        assertTrue("WAV missing 44-byte header (${wav.size})", wav.size >= 44 + minPcmBytes)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        val hdr = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF chunk size mismatch", wav.size - 8, hdr.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("PCM fmt chunk size expected", 16, hdr.getInt(16))
        assertEquals("PCM format expected", 1, hdr.getShort(20).toInt())
        assertEquals("Mono expected", 1, hdr.getShort(22).toInt())
        assertEquals("44100 Hz expected", 44_100, hdr.getInt(24))
        assertEquals("Byte rate 88200 expected", 88_200, hdr.getInt(28))
        assertEquals("Block align 2 expected", 2, hdr.getShort(32).toInt())
        assertEquals("16-bit PCM expected", 16, hdr.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val dataBytes = hdr.getInt(40)
        assertEquals("WAV data chunk size mismatch", wav.size - 44, dataBytes)
        assertEquals("PCM16 byte length must be even", 0, dataBytes % 2)

        val pcm = ByteBuffer.wrap(wav, 44, dataBytes).slice().order(ByteOrder.LITTLE_ENDIAN)
        val numSamples = dataBytes / 2
        var sumSq = 0.0
        for (i in 0 until numSamples) {
            val s = pcm.getShort(i * 2).toDouble() / 32_768.0
            sumSq += s * s
        }
        val rms = sqrt(sumSq / numSamples)
        assertTrue("Synthesized WAV PCM appears silent (rms=$rms)", rms > 1e-2)
    }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString(separator = "") { "%02x".format(it) }
}
