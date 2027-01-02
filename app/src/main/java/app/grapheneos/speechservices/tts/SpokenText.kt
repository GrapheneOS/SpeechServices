package app.grapheneos.speechservices.tts

import android.text.Spanned
import android.text.style.TtsSpan
import java.text.BreakIterator
import java.util.Locale

/**
 * The text to speak for a request, and where each part of it came from in the caller's text.
 *
 * Apps attach a [TtsSpan] to say how part of their text should sound, such as "factorial" for "!"
 * or a label for an inline icon. Word positions still have to refer to the text the app sent.
 */
internal class SpokenText private constructor(
    val text: String,
    private val replacements: List<Replacement>,
) {
    /** Maps a word in [text] to its start and exclusive end in the caller's text. */
    fun sourceRange(start: Int, end: Int): Pair<Int, Int> {
        // The engine counts punctuation as part of the word beside it. Leaving it out here gives
        // every word of a replacement the same range.
        val replacement = replacements.firstOrNull { replacement ->
            start < replacement.spokenEnd &&
                end > replacement.spokenStart &&
                (start until end).all {
                    it in replacement.spokenStart until replacement.spokenEnd ||
                        !text[it].isLetterOrDigit()
                }
        }
        return if (replacement != null) {
            replacement.start to replacement.end
        } else {
            sourceStart(start) to sourceEnd(end)
        }
    }

    private fun sourceStart(start: Int): Int {
        val replacement = replacements.lastOrNull { it.spokenStart <= start } ?: return start
        return if (start < replacement.spokenEnd) {
            replacement.start
        } else {
            start - replacement.spokenEnd + replacement.end
        }
    }

    private fun sourceEnd(end: Int): Int {
        val replacement = replacements.lastOrNull { it.spokenStart < end } ?: return end
        return if (end <= replacement.spokenEnd) {
            replacement.end
        } else {
            end - replacement.spokenEnd + replacement.end
        }
    }

    private class Replacement(val start: Int, val end: Int, val text: String) {
        var spokenStart = 0
        var spokenEnd = 0
    }

    companion object {
        private val digitSeparators = Regex("[\\s.,()-]+")

        /** Characters that only affect the ones around them, such as accents and direction marks. */
        private val modifierCategories = setOf(
            CharCategory.NON_SPACING_MARK,
            CharCategory.COMBINING_SPACING_MARK,
            CharCategory.ENCLOSING_MARK,
            CharCategory.FORMAT,
        )

        /** Symbols that the engine treats as punctuation, so it would skip them when spelling. */
        private val silentSymbolNames = mapOf(
            "." to "dot",
            "," to "comma",
            ":" to "colon",
            ";" to "semicolon",
            "!" to "exclamation point",
            "?" to "question mark",
            "-" to "dash",
            "'" to "apostrophe",
            "\"" to "quotation mark",
            "`" to "backquote",
            "(" to "left parenthesis",
            ")" to "right parenthesis",
            "[" to "left bracket",
            "]" to "right bracket",
            "{" to "left brace",
            "}" to "right brace",
        )

        fun from(source: CharSequence?): SpokenText {
            val text = withPlainSpaces(source?.toString().orEmpty())
            val replacements = if (source is Spanned) findReplacements(source) else emptyList()
            return SpokenText(applyReplacements(text, replacements), replacements)
        }

        /**
         * Turns zero-width spaces into normal ones, so a leading one stays silent, an embedded one
         * still separates words, and every position stays the same.
         */
        private fun withPlainSpaces(text: String): String = text.replace('\u200B', ' ')

        /** Returns what to say instead of each spanned part, in order. The outermost span wins. */
        private fun findReplacements(source: Spanned): List<Replacement> {
            val candidates = source.getSpans(0, source.length, TtsSpan::class.java)
                .mapNotNull { span ->
                    describe(span)?.let { text ->
                        Replacement(source.getSpanStart(span), source.getSpanEnd(span), text)
                    }
                }
                .filter { it.start < it.end }
                .sortedWith(compareBy({ it.start }, { -it.end }))
            val replacements = mutableListOf<Replacement>()
            for (candidate in candidates) {
                if (candidate.start >= (replacements.lastOrNull()?.end ?: 0)) {
                    replacements += candidate
                }
            }
            return replacements
        }

        private fun applyReplacements(source: String, replacements: List<Replacement>): String =
            buildString {
                var copied = 0
                for (replacement in replacements) {
                    append(source, copied, replacement.start)
                    replacement.spokenStart = length
                    if (isWordJoined(this, replacement.text)) {
                        append(' ')
                    }
                    append(replacement.text)
                    if (isWordJoined(this, source.substring(replacement.end))) {
                        append(' ')
                    }
                    replacement.spokenEnd = length
                    copied = replacement.end
                }
                append(source, copied, source.length)
            }

        /** Whether the last word of [before] would run into the first word of [after]. */
        private fun isWordJoined(before: CharSequence, after: CharSequence): Boolean =
            before.lastOrNull { !it.isModifier() }?.isLetterOrDigit() == true &&
                after.firstOrNull { !it.isModifier() }?.isLetterOrDigit() == true

        private fun Char.isModifier(): Boolean = category in modifierCategories

        private fun isSilent(text: String): Boolean =
            text.all { it.isWhitespace() || it.isModifier() }

        /** Returns what [span] asks to hear, or `null` to read the text it covers as usual. */
        private fun describe(span: TtsSpan): String? = when (span.type) {
            TtsSpan.TYPE_TEXT ->
                span.args?.getString(TtsSpan.ARG_TEXT)?.let { withPlainSpaces(it) }

            TtsSpan.TYPE_DIGITS ->
                span.args?.getString(TtsSpan.ARG_DIGITS)
                    ?.split(digitSeparators)
                    ?.map { spellOut(it) }
                    ?.filter { it.isNotEmpty() }
                    ?.joinToString(", ")

            TtsSpan.TYPE_VERBATIM ->
                span.args?.getString(TtsSpan.ARG_VERBATIM)?.let { spellOut(it) }

            else -> null
        }?.takeIf { !isSilent(it) }

        /** Names each character of [text] that isn't silent. */
        private fun spellOut(text: String): String {
            val characters = BreakIterator.getCharacterInstance(Locale.ROOT)
            characters.setText(text)
            return generateSequence(characters.first() to characters.next()) { (_, end) ->
                end to characters.next()
            }
                .takeWhile { (_, end) -> end != BreakIterator.DONE }
                .map { (start, end) -> text.substring(start, end) }
                .filter { !isSilent(it) }
                .joinToString(" ") { character ->
                    // On its own, "A" would be read as the article.
                    if (character == "a" || character == "A") {
                        "ay"
                    } else {
                        silentSymbolNames[character] ?: character
                    }
                }
        }
    }
}
