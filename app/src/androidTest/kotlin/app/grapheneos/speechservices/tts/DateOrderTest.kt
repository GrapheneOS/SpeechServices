package app.grapheneos.speechservices.tts

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DateOrderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun followsDeviceLocale() {
        val expected = mapOf(
            "en-US" to false,
            "en-GB" to true,
            "en-AU" to true,
            "en-IN" to true,
            "en-DE" to true,
            "fr-FR" to true,
            "en-CA" to false, // Year, month, day.
            "sv-SE" to false,
            "ja-JP" to false,
        )
        for ((tag, dayFirst) in expected) {
            val configuration = Configuration(context.resources.configuration)
            configuration.setLocale(Locale.forLanguageTag(tag))
            val localeContext = context.createConfigurationContext(configuration)
            for (date in listOf("03/04/2026", "03\uFF0F04\uFF0F2026")) {
                assertEquals("$tag $date", dayFirst, usesDayFirstDates(localeContext, date))
            }
        }
    }

    @Test
    fun changesOnlyAmbiguousDates() {
        val engine = NativeVoice(context.assets)
        try {
            val monthFirst = engine.speak("03/04/2026", dayFirst = false)
            val dayFirst = engine.speak("03/04/2026", dayFirst = true)
            assertFalse("An ambiguous date must differ", monthFirst.contentEquals(dayFirst))
            assertArrayEquals(monthFirst, engine.speak("03/04/2026", dayFirst = false))
            assertArrayEquals(
                engine.speak("24/11/2026", dayFirst = false),
                engine.speak("24/11/2026", dayFirst = true),
            )
        } finally {
            engine.close()
        }
    }

    private fun NativeVoice.speak(text: String, dayFirst: Boolean): ByteArray {
        val audio = ByteArrayOutputStream()
        val pcmBuffer = ByteArray(8192)
        synthesize(
            voice = defaultRuneVoxVoice,
            text = text,
            speed = 1f,
            pitch = 1f,
            dayFirst = dayFirst,
            pcmBuffer = pcmBuffer,
            markerBuffer = IntArray(192),
            sink = object : NativeVoice.SynthesisSink {
                override fun onChunk(pcmBytes: Int, markerCount: Int): Boolean {
                    audio.write(pcmBuffer, 0, pcmBytes)
                    return true
                }
            },
        )
        return audio.toByteArray()
    }
}
