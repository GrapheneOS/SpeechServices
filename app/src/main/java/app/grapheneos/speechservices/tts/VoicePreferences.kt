package app.grapheneos.speechservices.tts

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Stores per-locale preferred RuneVox voices in device-protected storage so [TextToSpeechServiceImpl]
 * can safely read user selections during Direct Boot before the user unlocks the device.
 *
 * Saves the public Android voice name, which stays stable when a voice pack is retrained or renamed.
 */
internal object VoicePreferences {
    private const val PREFS_NAME = "runevox_voice_preferences"
    private const val KEY_PREFIX = "preferred_voice_"

    private fun prefs(context: Context): SharedPreferences = context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keyForLocale(localeKey: String): String = "$KEY_PREFIX$localeKey"

    /** Returns the user's validated preferred voice for [localeKey], or `null` for built-in default. */
    fun getPreferredVoice(context: Context, localeKey: String): RuneVoxVoice? =
        readVoice(prefs(context), localeKey)

    /** Returns every locale whose voice the user changed from the built-in default. */
    fun getCustomVoices(context: Context): Map<String, RuneVoxVoice> {
        val prefs = prefs(context)
        return buildMap {
            for (localeKey in multiVoiceLocaleKeys) {
                readVoice(prefs, localeKey)
                    ?.takeIf { it != defaultVoiceForLocaleKey(localeKey) }
                    ?.let { put(localeKey, it) }
            }
        }
    }

    /** Persists [voice] as the preferred default for its locale, removing the override if default. */
    fun setPreferredVoice(context: Context, voice: RuneVoxVoice) {
        val key = keyForLocale(voice.localeKey)
        prefs(context).edit {
            if (voice == defaultVoiceForLocaleKey(voice.localeKey)) {
                remove(key)
            } else {
                putString(key, voice.voiceName)
            }
        }
    }

    /** Clears all stored voice preferences, restoring built-in defaults. */
    fun clearAll(context: Context) {
        prefs(context).edit { clear() }
    }

    private fun readVoice(prefs: SharedPreferences, localeKey: String): RuneVoxVoice? {
        val savedName = try {
            prefs.getString(keyForLocale(localeKey), null)
        } catch (_: ClassCastException) {
            null
        }
        return getRuneVoxVoiceByName(savedName)?.takeIf { it.localeKey == localeKey }
    }
}
