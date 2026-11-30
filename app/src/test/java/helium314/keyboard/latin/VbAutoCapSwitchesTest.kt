// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SpacingAndPunctuations
import helium314.keyboard.latin.utils.CapsModeUtils
import helium314.keyboard.latin.utils.OldCapsModeUtils
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Capitalize the first word of a message" and "Capitalize after a line break" (two switches under auto-capitalization, both on by default = what the keyboard did before).
 * (1) At their defaults the capital state of every case equals the old function's (a verbatim copy of CapsModeUtils from before the switches), auto-capitalization on and off.
 * (2) Off, the very start of an empty field / a new line asks for no sentence capital, a sentence end followed by a space still does, and what the app asked for
 * besides sentences (word capitals) stays. All text is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowLocaleManagerCompat::class,
    ShadowInputMethodManager2::class,
    ShadowInputMethodService::class,
    VbShadowKeyboardSwitcher::class,
    VbShadowHandler::class,
    VbShadowFacilitator::class,
    ShadowBinaryDictionaryUtils::class,
])
class VbAutoCapSwitchesTest : VbInputHarness() {
    private val S = android.text.TextUtils.CAP_MODE_SENTENCES
    private val W = android.text.TextUtils.CAP_MODE_WORDS
    private val C = android.text.TextUtils.CAP_MODE_CHARACTERS

    @BeforeTest fun on() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CAP, true); putBoolean(Settings.PREF_AUTO_CORRECTION, false) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
    }

    private fun switches(messageStart: Boolean, lineBreak: Boolean, autoCap: Boolean = true) = latinIME.prefs().edit {
        putBoolean(VbTypingSettings.PREF_AUTOCAP_MESSAGE_START, messageStart); putBoolean(VbTypingSettings.PREF_AUTOCAP_LINE_BREAK, lineBreak); putBoolean(Settings.PREF_AUTO_CAP, autoCap)
    }

    /** the keyboard's auto-capitalization state with [text] in the field and the cursor at [cursor] (default: the end) */
    private fun state(text: String, cursor: Int = text.length): Int {
        setText(text); setCursorPosition(cursor)
        return latinIME.currentAutoCapsState
    }

    // ---- (1) the defaults change nothing

    private val texts = listOf("", " ", "   ", "\n", "\n\n", " \n ", "hello", "hello ", "hello  ", "Hello. ", "Hello.", "Hello? ", "Hello! ", "Hello… ", "a\nb", "hello\n", "hello\n  ", "hello.\n", "hello,\n",
        "Hallo,\n", "\"Hi.\" ", "(", "(Hello. ", "e.g. ", "x. y", "J. ", "3. ", "see www.site.com", "tab\t", "end.\t", "one\r\ntwo", "one\r\n", "a. b. c. ")

    @Test fun atTheDefaultsEveryCaseEqualsTheOldFunction() {
        val res = ApplicationProvider.getApplicationContext<android.app.Application>().resources
        var n = 0
        for (locale in listOf(Locale.US, Locale.GERMANY, Locale.FRANCE, Locale("tr", "TR"))) {
            val sp = SpacingAndPunctuations(res, false, locale)
            for (text in texts) for (space in listOf(false, true)) for (req in listOf(S, W, C, S or W, S or C, W or C, S or W or C, 0)) {
                val old = OldCapsModeUtils.getCapsMode(text, req, sp, space)
                assertEquals(old, CapsModeUtils.getCapsMode(text, req, sp, space), "4 arguments: '$text' space $space req $req $locale")
                assertEquals(old, CapsModeUtils.getCapsMode(text, req, sp, space, true, true), "defaults: '$text' space $space req $req $locale")
                n++
            }
        }
        assertTrue(n > 2000, "cases: $n")
    }

    @Test fun throughTheKeyboardAtTheDefaultsAutoCapitalizationOnAndOff() {
        val res = ApplicationProvider.getApplicationContext<android.app.Application>().resources
        val sp = SpacingAndPunctuations(res, false, Locale.US)
        val inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        for (autoCap in listOf(true, false)) {
            switches(true, true, autoCap)
            for (text in texts.filter { it.isNotEmpty() && !it.contains("\r") } + "") for (cursor in setOf(0, text.length / 2, text.length)) {
                val want = if (!autoCap) 0 else OldCapsModeUtils.getCapsMode(text.substring(0, cursor), inputType, sp, false)
                assertEquals(want, state(text, cursor), "autoCap $autoCap '$text' cursor $cursor")
            }
        }
    }

    // ---- (2) the switches

    @Test fun anEmptyFieldAsksForNoCapitalWithTheFirstSwitchOff() {
        switches(true, true); assertEquals(S, state("") and S)
        switches(false, true); assertEquals(0, state("") and S, "empty field, first switch off")
        switches(true, false); assertEquals(S, state("") and S, "the line-break switch does not touch the start of a message")
    }

    @Test fun aSentenceEndFollowedByASpaceStillCapitalizesWithBothOff() {
        switches(false, false)
        for (text in listOf("Hello. ", "Is it? ", "Wow! ", "One. Two? ")) assertEquals(S, state(text) and S, "after '$text'")
        assertEquals(0, state("Hello") and S)
        assertEquals(0, state("Hello, ") and S)
    }

    @Test fun aLineBreakFollowsItsOwnSwitch() {
        switches(true, true); assertEquals(S, state("hello\n") and S)
        switches(true, false); assertEquals(0, state("hello\n") and S, "after a line break, second switch off"); assertEquals(0, state("hello\n  ") and S)
        assertEquals(S, state("hello. ") and S, "a sentence end is not a line break")
        assertEquals(0, state("hello.\n") and S, "a period before the break: still a new line, the second switch decides")
        switches(false, true); assertEquals(S, state("hello\n") and S, "the first switch does not touch a new line")
        assertEquals(S, state("\n") and S, "a text of nothing but a line break counts as a new line: the second switch (on) decides")
        switches(true, false); assertEquals(0, state("\n") and S)
    }

    @Test fun aFieldThatAlreadyHasTextWhenFocused() {
        val text = "hello. world again"
        switches(false, false)
        assertEquals(0, state(text, 0) and S, "cursor at the start: the start of the text")
        assertEquals(S, state(text, 7) and S, "cursor after the sentence end and its space")
        assertEquals(0, state(text, 3) and S, "cursor inside a word")
        assertEquals(0, state(text, text.length) and S, "cursor at the end")
        switches(true, true)
        assertEquals(S, state(text, 0) and S, "defaults: as before")
    }

    @Test fun aFieldThatAsksForWordCapitalsKeepsThem() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        for ((ms, lb) in listOf(true to true, false to false)) {
            switches(ms, lb)
            assertTrue(state("") and W != 0, "empty field, words: $ms $lb")
            assertTrue(state("hello ") and W != 0, "after a space: $ms $lb")
            assertEquals(0, state("hello") and W)
        }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        switches(false, false)
        assertTrue(state("") and C != 0, "all-capitals field stays")
        assertTrue(state("hello") and C != 0)
    }

    @Test fun autoCapitalizationOffAlwaysWins() {
        for ((ms, lb) in listOf(true to true, false to false, true to false)) {
            switches(ms, lb, autoCap = false)
            for (text in listOf("", "hello\n", "Hello. ")) assertEquals(0, state(text) and S, "off: '$text'")
        }
    }
}
