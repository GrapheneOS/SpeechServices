package app.grapheneos.speechservices.tts

import android.os.PersistableBundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.TtsSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpokenTextTest {
    @Test
    fun plainTextIsUnchanged() {
        for (source in listOf("", "Turn left.", SpannableString("Turn left."))) {
            val spoken = SpokenText.from(source)
            assertEquals(source.toString(), spoken.text)
            assertRange(0 to source.length, spoken, 0 to source.length)
        }
        assertEquals("", SpokenText.from(null).text)
        assertEquals(" We are now here.", SpokenText.from("\u200BWe are now\u200Bhere.").text)
    }

    @Test
    fun textSpansReplaceTheTextTheyCover() {
        val factorial = spanned("5!", text("factorial") to (1 to 2))
        assertEquals("5 factorial", factorial.text)
        assertRange(0 to 1, factorial, rangeOf(factorial, "5"))
        assertRange(1 to 2, factorial, rangeOf(factorial, "factorial"))

        val formula = spanned(
            "√9−π",
            text("square root") to (0 to 1),
            text("minus") to (2 to 3),
            text("pi") to (3 to 4),
        )
        assertEquals("square root 9 minus pi", formula.text)
        assertRange(0 to 1, formula, rangeOf(formula, "square"))
        assertRange(0 to 1, formula, rangeOf(formula, "root"))
        assertRange(1 to 2, formula, rangeOf(formula, "9"))
        assertRange(2 to 3, formula, rangeOf(formula, "minus"))
        assertRange(3 to 4, formula, rangeOf(formula, "pi"))
    }

    @Test
    fun inlineIconsUseTheirLabel() {
        assertEquals("Settings", spanned("\uFFFC", text("Settings") to (0 to 1)).text)

        val source = "Tap \uFFFC, then 🔔 Alerts."
        val spoken = spanned(source, text("the gear icon") to (4 to 5))
        assertEquals("Tap the gear icon, then 🔔 Alerts.", spoken.text)
        assertRange(4 to 5, spoken, rangeOf(spoken, "gear"))
        for (word in listOf("Tap", "then", "🔔", "Alerts.")) {
            val start = source.indexOf(word)
            assertRange(start to start + word.length, spoken, rangeOf(spoken, word))
        }
        // A range that crosses the edge of a span covers both sides.
        assertRange(0 to 5, spoken, 0 to rangeOf(spoken, "icon").second)
    }

    @Test
    fun labelsStaySeparateFromTheWordsBesideThem() {
        val label = text("open menu") to (5 to 6)
        // Accents and invisible direction marks belong to the word before the label.
        for (word in listOf("Cafes", "Cafe\u0301", "Cafe\u200E")) {
            assertEquals("$word open menu", spanned("$word\uFFFC", label).text)
        }
        val bracketed = spanned("(\u200E\uFFFC", text("open menu") to (2 to 3))
        assertEquals("(\u200Eopen menu", bracketed.text)

        // A zero-width space already separates them.
        assertEquals("Cafe open menu", spanned("Cafe\u200B\uFFFC", label).text)

        val accented = spanned("\uFFFCnow", text("cafe\u0301") to (0 to 1))
        assertEquals("cafe\u0301 now", accented.text)
        assertRange(0 to 1, accented, rangeOf(accented, "cafe\u0301"))
        assertRange(1 to 4, accented, rangeOf(accented, "now"))
    }

    @Test
    fun punctuationBesideASpanKeepsOneRange() {
        // The engine reports words together with the punctuation beside them.
        val icon = spanned("(\uFFFC), ok", text("the gear icon") to (1 to 2))
        for (word in listOf("(the", "gear", "icon),")) {
            assertRange(1 to 2, icon, rangeOf(icon, word))
        }
        assertRange(5 to 7, icon, rangeOf(icon, "ok"))

        val code = spanned("Code 2026.", digits("2026") to (5 to 9))
        assertRange(5 to 9, code, rangeOf(code, "6."))

        val price = spanned("$50!", digits("50") to (1 to 3))
        assertRange(1 to 3, price, rangeOf(price, "$5"))
        assertRange(1 to 3, price, rangeOf(price, "0!"))

        // A word that continues past the span still covers both parts.
        val owner = spanned("\uFFFC's menu", text("the gear icon") to (0 to 1))
        assertRange(0 to 1, owner, rangeOf(owner, "gear"))
        assertRange(0 to 3, owner, rangeOf(owner, "icon's"))
    }

    @Test
    fun digitsAreReadOneByOne() {
        val year = spanned("Code 2026 expires", digits("2026") to (5 to 9))
        assertEquals("Code 2 0 2 6 expires", year.text)
        assertRange(5 to 9, year, rangeOf(year, "6"))
        assertRange(10 to 17, year, rangeOf(year, "expires"))

        // Separators become pauses, as in a phone number.
        val phone = digits("\u202A(650) 555\u202C")
        assertEquals("6 5 0, 5 5 5", spanned("x", phone to (0 to 1)).text)
    }

    @Test
    fun verbatimTextIsSpelled() {
        assertEquals("ay m", spanned("am", verbatim("am") to (0 to 2)).text)
        assertEquals("5 m", spanned("5m", verbatim("5m") to (0 to 2)).text)
        assertEquals(
            "x dash 1 dot ay left parenthesis _",
            spanned("x", verbatim("x-1 .a(_") to (0 to 1)).text,
        )
        assertEquals("e\u0301 👍🏽", spanned("x", verbatim("e\u0301👍🏽") to (0 to 1)).text)
    }

    @Test
    fun mixedSpansKeepEveryPosition() {
        val source = "PIN\u200B2026 or AB! now"
        val spoken = spanned(
            source,
            digits("2026") to (4 to 8),
            verbatim("AB") to (12 to 14),
            text("exactly") to (14 to 15),
        )
        assertEquals("PIN 2 0 2 6 or ay B exactly now", spoken.text)
        val expected = mapOf(
            "PIN" to (0 to 3),
            "2 0" to (4 to 8),
            "or" to (9 to 11),
            "ay" to (12 to 14),
            "B" to (12 to 14),
            "exactly" to (14 to 15),
            "now" to (16 to 19),
        )
        for ((word, range) in expected) {
            assertRange(range, spoken, rangeOf(spoken, word))
        }
    }

    @Test
    fun unusableSpansAreIgnored() {
        val spans = listOf(
            TtsSpan(TtsSpan.TYPE_TEXT, PersistableBundle()),
            TtsSpan(TtsSpan.TYPE_DIGITS, PersistableBundle()),
            TtsSpan(TtsSpan.TYPE_VERBATIM, PersistableBundle()),
            TtsSpan(TtsSpan.TYPE_TEXT, null),
            TtsSpan.ElectronicBuilder().setDomain("example.org").build(),
            text(""),
            text("\u200B"),
            text("\u200E"),
            digits(" - "),
            digits("\u200B \u200B"),
            verbatim("  "),
            verbatim("\u200B"),
        )
        for (span in spans) {
            assertEquals("Hello!", spanned("Hello!", span to (0 to 6)).text)
        }
        assertEquals("Hello!", spanned("Hello!", text("hidden") to (3 to 3)).text)
    }

    @Test
    fun outermostSpanWins() {
        val nested = spanned("1/2 cup", text("2") to (2 to 3), text("one half") to (0 to 3))
        assertEquals("one half cup", nested.text)
        assertRange(0 to 3, nested, rangeOf(nested, "half"))
        assertRange(4 to 7, nested, rangeOf(nested, "cup"))

        val overlapping = spanned("abcdef", text("first") to (0 to 4), text("second") to (2 to 6))
        assertEquals("first ef", overlapping.text)
        assertRange(4 to 6, overlapping, rangeOf(overlapping, "ef"))

        // A span without anything to say doesn't hide a usable one inside it.
        val inner = spanned("5!", text("") to (0 to 2), text("factorial") to (1 to 2))
        assertEquals("5 factorial", inner.text)
    }

    private fun text(value: String): TtsSpan = TtsSpan.TextBuilder(value).build()

    private fun digits(value: String): TtsSpan = TtsSpan.DigitsBuilder(value).build()

    private fun verbatim(value: String): TtsSpan = TtsSpan.VerbatimBuilder(value).build()

    private fun spanned(source: String, vararg spans: Pair<TtsSpan, Pair<Int, Int>>): SpokenText {
        val text = SpannableString(source)
        for ((span, range) in spans) {
            text.setSpan(span, range.first, range.second, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
        }
        return SpokenText.from(text)
    }

    private fun rangeOf(spoken: SpokenText, word: String): Pair<Int, Int> {
        val start = spoken.text.indexOf(word)
        return start to start + word.length
    }

    private fun assertRange(expected: Pair<Int, Int>, spoken: SpokenText, range: Pair<Int, Int>) {
        assertEquals(
            "${spoken.text} $range",
            expected,
            spoken.sourceRange(range.first, range.second),
        )
    }
}
