package app.grapheneos.speechservices.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * The bundled voices in display order. The first voice of each region is its built-in default.
 *
 * In a region with several voices, every voice name ends with a number. The region's own name, such
 * as `en_US`, stands for the voice the user chose for it. See [supportedVoices].
 *
 * Regions reflect the speaker's accent. All voices share the same General American pronunciations.
 * Voice names and pack IDs are spelled out because R8 renames enum constants.
 */
internal enum class RuneVoxVoice(
    val voiceName: String,
    val languageCode: String,
    val countryCode: String,
    val displayLabel: String,
    val packId: String,
) {
    EnUs("en_US-1", "en", "US", "Voice 1", "hifi_9017"),
    EnUs2("en_US-2", "en", "US", "Voice 2", "hifi_8051"),
    EnUs3("en_US-3", "en", "US", "Voice 3", "hifi_6670"),
    EnUs4("en_US-4", "en", "US", "Voice 4 (Pennsylvania)", "vctk_p339"),
    EnUs5("en_US-5", "en", "US", "Voice 5 (Florida)", "vctk_p345"),
    EnUs6("en_US-6", "en", "US", "Voice 6 (New Jersey)", "vctk_p360"),
    EnGb("en_GB-1", "en", "GB", "Voice 1 (Southern England)", "hifi_92"),
    EnGb2("en_GB-2", "en", "GB", "Voice 2 (Northern England)", "hifi_6097"),
    EnGb3("en_GB-3", "en", "GB", "Voice 3 (Southern England)", "vctk_p229"),
    EnGb4("en_GB-4", "en", "GB", "Voice 4 (London)", "vctk_p243"),
    EnGb5("en_GB-5", "en", "GB", "Voice 5 (Scottish)", "vctk_p247"),
    EnGb6("en_GB-6", "en", "GB", "Voice 6 (Northern Irish)", "vctk_p292"),
    EnCa("en_CA", "en", "CA", "Canadian", "vctk_p363"),
    EnAu("en_AU", "en", "AU", "Australian", "vctk_p374"),
    EnIn("en_IN-1", "en", "IN", "Voice 1", "vctk_p376"),
    EnIn2("en_IN-2", "en", "IN", "Voice 2", "vctk_p248"),
    EnIe("en_IE", "en", "IE", "Irish", "vctk_p245"),
    EnZa("en_ZA-1", "en", "ZA", "Voice 1 (Cape Town)", "vctk_p314"),
    EnZa2("en_ZA-2", "en", "ZA", "Voice 2 (Johannesburg)", "vctk_p347"),
    ;

    val localeKey: String = "${languageCode}_$countryCode"

    val assetPath: String = "voices/$packId.rvvoice"

    val locale: Locale = Locale.Builder().setLanguage(languageCode).setRegion(countryCode).build()

    val voice: Voice = androidVoice(voiceName)

    /** Describes this voice to Android under [name]. */
    fun androidVoice(name: String): Voice = Voice(
        name,
        locale,
        Voice.QUALITY_VERY_HIGH,
        Voice.LATENCY_VERY_LOW,
        false,
        emptySet(),
    )
}

/** The voice that the engine loads together with the base model. */
internal val defaultRuneVoxVoice: RuneVoxVoice = RuneVoxVoice.EnUs

private val voicesByName: Map<String, RuneVoxVoice> =
    RuneVoxVoice.entries.associateBy { it.voiceName }

private val voicesByLocaleKey: Map<String, List<RuneVoxVoice>> =
    RuneVoxVoice.entries.groupBy { it.localeKey }

/**
 * Lists the voices that apps can use, with the default voice first.
 *
 * Besides the bundled voices, each region with several voices has one named after the region, which
 * speaks with the user's choice for it. Android gives `setLanguage()` clients a default voice name
 * once, and they keep sending it. The region's name lets them follow a later change of voice.
 */
val supportedVoices: List<Voice> = voicesByLocaleKey.flatMap { (localeKey, voices) ->
    val bundled = voices.map { it.voice }
    if (voices.size > 1) {
        listOf(voices.first().androidVoice(localeKey)) + bundled
    } else {
        bundled
    }
}

/** Lists locale keys (`lang_COUNTRY`) with several voices to choose from, in display order. */
internal val multiVoiceLocaleKeys: List<String> =
    voicesByLocaleKey.filterValues { it.size > 1 }.keys.toList()

/** Lists the voices that are the only one for their region, in display order. */
internal val singleVoices: List<RuneVoxVoice> =
    voicesByLocaleKey.values.filter { it.size == 1 }.flatten()

/** Lists the voices for [localeKey] in display order. */
internal fun voicesForLocaleKey(localeKey: String): List<RuneVoxVoice> =
    voicesByLocaleKey[localeKey].orEmpty()

/** Returns the built-in default voice for [localeKey], or `null` if it has no voices. */
internal fun defaultVoiceForLocaleKey(localeKey: String): RuneVoxVoice? =
    voicesForLocaleKey(localeKey).firstOrNull()

/** Returns the voice with the Android name [voiceName], or `null` if it isn't bundled. */
internal fun getRuneVoxVoiceByName(voiceName: String?): RuneVoxVoice? =
    voiceName?.let(voicesByName::get)

/** Describes Android language availability and the built-in default voice for it. */
internal data class LanguageAvailability(val status: Int, val voice: RuneVoxVoice?)

/** Returns how well a locale is supported and the built-in default voice for it. */
internal fun checkLanguageAvailability(
    lang: String,
    country: String?,
    variant: String?,
): LanguageAvailability {
    val locale = deprecatedLocaleToModern(lang, country, variant)
    val languageDefault = RuneVoxVoice.entries.firstOrNull { it.languageCode == locale.language }
        ?: return LanguageAvailability(TextToSpeech.LANG_NOT_SUPPORTED, null)
    val regionalDefault = defaultVoiceForLocaleKey("${locale.language}_${locale.country}")
    val status = when {
        regionalDefault == null -> TextToSpeech.LANG_AVAILABLE
        locale.variant.isEmpty() -> TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        else -> TextToSpeech.LANG_COUNTRY_AVAILABLE
    }
    return LanguageAvailability(status, regionalDefault ?: languageDefault)
}

/**
 * Resolves the voice for one synthesis request.
 *
 * A bundled [voiceName] or a region's name always wins, even if Android's accompanying locale fields
 * differ. Otherwise (null, empty, or a saved name this version no longer ships) the request's locale
 * decides the region. Clients such as screen readers keep sending a saved voice name, so rejecting an
 * unknown one would leave them silent. `setVoice()` still reports an unknown name as an error.
 *
 * [preferredVoice] returns the user's choice for a region, or `null` for its built-in default.
 * Returns `null` only when the requested language is unsupported.
 */
internal fun resolveSynthesisVoice(
    voiceName: String?,
    lang: String,
    country: String?,
    variant: String?,
    preferredVoice: (localeKey: String) -> RuneVoxVoice? = { null },
): RuneVoxVoice? {
    getRuneVoxVoiceByName(voiceName)?.let { return it }
    val localeKey = voiceName?.takeIf { it in voicesByLocaleKey }
        ?: checkLanguageAvailability(lang, country, variant).voice?.localeKey
        ?: return null
    return preferredVoice(localeKey) ?: defaultVoiceForLocaleKey(localeKey)
}
