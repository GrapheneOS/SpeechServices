package app.grapheneos.speechservices.tts

import android.content.Context
import android.text.format.DateFormat

/**
 * Returns whether to read an ambiguous slash date in [text] with the day before the month.
 *
 * Apps format dates for the device locale, so this follows it too rather than the voice's region:
 * a US voice must still read a British phone's 03/04/2026 as 3 April. The first lookup loads locale
 * data, which takes tens of milliseconds, so text without a slash skips it. The engine also accepts
 * the fullwidth slash.
 */
internal fun usesDayFirstDates(context: Context, text: String): Boolean {
    if ('/' !in text && '\uFF0F' !in text) {
        return false
    }
    val order = DateFormat.getDateFormatOrder(context)
    val day = order.indexOf('d')
    return day >= 0 && day < order.indexOf('M')
}
