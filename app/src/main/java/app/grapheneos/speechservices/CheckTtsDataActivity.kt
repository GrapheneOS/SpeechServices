package app.grapheneos.speechservices

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import app.grapheneos.speechservices.tts.supportedVoices
import java.util.MissingResourceException

/** Reports the installed RuneVox voices to Android. */
class CheckTtsDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val result = Intent()
        val availableVoices = supportedVoices.map { voice ->
            val locale = voice.locale
            try {
                val code = StringBuilder()
                code.append(locale.isO3Language)
                val country = locale.isO3Country
                val variant = locale.variant
                if (country.isNotEmpty()) {
                    code.append("-$country")
                }
                if (variant.isNotEmpty()) {
                    code.append("-$variant")
                }
                code.toString()
            } catch (_: MissingResourceException) {
                locale.toLanguageTag()
            }
        }.toSet()
        result.putStringArrayListExtra(
            TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES,
            ArrayList(availableVoices),
        )
        result.putStringArrayListExtra(
            TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES,
            ArrayList(),
        )
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, result)
        finish()
    }
}
