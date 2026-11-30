// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.core.content.edit
import dev.vibeboard.collect.TestKb
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.shadow.LiveDecoder
import dev.vibeboard.typing.AcroWord
import dev.vibeboard.typing.LearnedCapitals
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.latin.FakeDictionary.word
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * "Trust taps more in acronyms" (vb_acronym_trust): the word decoder and the keyboard's own autocorrection leave a word typed as an acronym (two capitals typed
 * with Shift, or Caps Lock) alone, unless the word it would become is a learned all-capitals word; with the setting off both act as before. Synthetic words.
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
class AcronymDecoderTest : VbInputHarness() {
    private var t = 100_000L
    private val lexicon = Lexicon.of("the" to 100000L, "and" to 90000L, "cat" to 8000L, "hat" to 5000L, "world" to 20000L, "hello" to 20000L, "to" to 90000L, "is" to 60000L)

    @BeforeTest fun decoderOn() {
        FakeDictionary.valid["the"] = 5000
        latinIME.prefs().edit {
            putBoolean(Settings.PREF_SHOW_NUMBER_ROW, true)
            putBoolean(Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, false)
            putBoolean(VbTypingSettings.PREF_DECODER_CORRECTS, true)
            putBoolean(AcroWord.PREF, true)
        }
        AcroWord.trust = true
        LearnedCapitals.model.clear()
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; LiveDecoder.reset(); DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        VbCollect.data()?.clear()
        setText("")
    }

    @AfterTest fun decoderOff() { DecoderShadow.inlineForTest = false; DecoderShadow.reset(); LiveDecoder.reset(); AcroWord.trust = AcroWord.DEFAULT; LearnedCapitals.model.clear() }

    private fun tapKey(ch: Char, dxP: Float = 0f) { t += 180; VbCollect.onTap(TestKb.tap(ch.lowercaseChar().code, t, dxP, 0f)); key(ch.code) }

    /** "cat" with the a tap on the s key (a slip the decoder corrects), typed with Shift for every letter, or Caps Lock ([locked]) */
    private fun slippedCat(capital: Boolean, locked: Boolean = false, shiftFirstOnly: Boolean = false) {
        var first = true
        val up = if (capital) { s: Char -> if (shiftFirstOnly && !first) s else s.uppercaseChar() } else { s: Char -> s }
        FakeKeyboard.element = if (locked) KeyboardElement.ALPHABET_SHIFT_LOCKED else if (capital) KeyboardElement.ALPHABET_MANUAL_SHIFTED else KeyboardElement.ALPHABET
        tapKey(up('c')); first = false
        if (shiftFirstOnly) FakeKeyboard.element = KeyboardElement.ALPHABET
        tapKey(up('s'), dxP = -0.45f); tapKey(up('t'))
        FakeKeyboard.element = KeyboardElement.ALPHABET
    }

    private fun trust(on: Boolean) { AcroWord.trust = on; latinIME.prefs().edit { putBoolean(AcroWord.PREF, on) }; setText("") }

    @Test fun anOrdinaryWordIsCorrectedWhateverTheSetting() {
        for (on in listOf(true, false)) { trust(on); slippedCat(capital = false); type(" "); assertEquals("cat ", text, "setting $on"); setText("") }
    }

    @Test fun anAcronymTypedWithShiftPerLetterIsLeftAloneOnlyWhileTheSettingIsOn() {
        trust(false); slippedCat(capital = true); type(" "); assertEquals("CAT ", text, "off: the decoder corrects it as before")
        setText(""); trust(true); slippedCat(capital = true); type(" "); assertEquals("CST ", text, "on: left alone")
    }

    @Test fun anAcronymTypedUnderCapsLockIsLeftAlone() {
        trust(true); slippedCat(capital = true, locked = true); type(" "); assertEquals("CST ", text)
        setText(""); trust(false); slippedCat(capital = true, locked = true); type(" "); assertEquals("CAT ", text)
    }

    @Test fun aNameWithOnlyItsInitialCapitalIsStillCorrected() {
        trust(true); slippedCat(capital = true, shiftFirstOnly = true); type(" "); assertEquals("Cat ", text)
    }

    @Test fun theReplacementMayBeALearnedAllCapitalsWord() {
        trust(true)
        repeat(3) { LearnedCapitals.model.observe("cat", "CAT", true) }
        slippedCat(capital = true); type(" ")
        assertEquals("CAT ", text, "CAT is a learned all-capitals word: the decoder may make CST into it")
    }

    @Test fun theCountersSeparateWhatActedFromWhatWouldHave() {
        val before = counts()
        trust(true); slippedCat(capital = true); type(" ")
        val onAfter = counts()
        assertEquals(1L, onAfter.getOrDefault("acro.suppressed.decoder", 0L) - before.getOrDefault("acro.suppressed.decoder", 0L))
        setText(""); trust(false); slippedCat(capital = true); type(" ")
        val offAfter = counts()
        assertEquals(1L, offAfter.getOrDefault("acro.would_suppress.decoder", 0L) - onAfter.getOrDefault("acro.would_suppress.decoder", 0L))
        assertEquals(onAfter.getOrDefault("acro.suppressed.decoder", 0L), offAfter.getOrDefault("acro.suppressed.decoder", 0L), "off: nothing acted")
    }

    private fun counts(): Map<String, Long> = listOf("acro.suppressed.decoder", "acro.would_suppress.decoder").associateWith { VbCollect.data()!!.stats.counterTotal(it) }

    // ---- the keyboard's own autocorrection (the decoder off)

    @Test fun theStockAutocorrectionLeavesAnAcronymAlone() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_DECODER_CORRECTS, false) }
        FakeDictionary.typing["wrold"] = listOf(word("world", 20000000))
        for ((on, expect) in listOf(false to "WORLD ", true to "WROLD ")) {
            trust(on); setText("")
            FakeKeyboard.element = KeyboardElement.ALPHABET_SHIFT_LOCKED
            type("WROLD")
            FakeKeyboard.element = KeyboardElement.ALPHABET
            type(" ")
            assertEquals(expect, text, "setting $on")
        }
        trust(true); setText(""); type("wrold "); assertEquals("world ", text, "lower case: corrected")
    }
}
