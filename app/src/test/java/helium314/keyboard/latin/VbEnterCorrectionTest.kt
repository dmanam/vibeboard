// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.latin.FakeDictionary.word
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Correct the word when Enter is pressed" (vb_correct_on_enter, on by default = as before). Every path where Enter ends a word: Enter as a line break (the inherited separator
 * handling, which also serves Shift+Enter) and Enter as the field's action (send, search, go, done, next), which never corrected and still does not. Synthetic text only.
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
class VbEnterCorrectionTest : VbInputHarness() {
    private fun monady() { FakeDictionary.typing["monady"] = listOf(word("Monday", 700000), word("Money", 500000), word("Mondays", 400000)) }
    private fun option(on: Boolean) = latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_CORRECT_ON_ENTER, on) }
    private fun multiLine() { ShadowInputMethodService.currentImeOptions = EditorInfo.IME_ACTION_NONE; setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE) }
    private fun action(id: Int) { ShadowInputMethodService.currentImeOptions = id; setInputType(InputType.TYPE_CLASS_TEXT) }

    @BeforeTest fun setUp() { ShadowInputMethodService.recordEditorActions = true; monady(); latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CORRECTION, true); putBoolean(Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, false) } }

    @Test fun onByDefaultAndTodaysBehaviorIsKept() {
        assertTrue(VbTypingSettings.DEFAULT_CORRECT_ON_ENTER)
        assertTrue(Settings.getValues().mVbTyping.correctOnEnter)
        multiLine(); typeAt("monady"); type("\n")
        assertEquals("monday\n", text, "default: Enter ends the word like Space and corrects it")
    }

    @Test fun offLineBreakCommitsTheWordAsTyped() {
        option(false); multiLine()
        typeAt("monady"); type("\n")
        assertEquals("monady\n", text)
        typeAt("monady "); assertEquals("monady\nmonday ", text, "Space still corrects with the option off")
        // the next word after the line break is still decided as usual; Enter again as typed
        type("\n"); typeAt("monady"); type("\n")
        assertEquals("monady\nmonday \nmonady\n", text)
    }

    @Test fun offNoAutomaticIAndNoReplacementOnEnter() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_AUTO_I, true) }
        multiLine(); typeAt("i"); type("\n")
        assertEquals("I\n", text, "default: automatic I at Enter")
        setText(""); option(false); typeAt("i"); type("\n")
        assertEquals("i\n", text, "off: exactly as typed")
        typeAt("i "); assertEquals("i\nI ", text, "Space still does it")
    }

    @Test fun offTheStripStillWorksBeforeEnter() {
        option(false); multiLine()
        typeAt("monady")
        assertTrue("monday" in strip || "Monday" in strip, "the strip still offers the correction: $strip")
        pick(strip.first { it.equals("monday", true) })
        type("\n")
        assertTrue(text.startsWith("monday"), "a tapped suggestion is kept: [$text]")
    }

    @Test fun offTheWordIsStillLearnedAsTypedNotAsARejection() {
        option(false); multiLine()
        typeAt("monady"); type("\n")
        assertTrue(VbShadowFacilitator.learnedWords.any { it.equals("monady", true) }, "learned like any word typed with the correction off: ${VbShadowFacilitator.learnedWords}")
        assertTrue(VbShadowFacilitator.restoredWords.isEmpty(), "no correction was offered, so nothing counts as a rejected correction: ${VbShadowFacilitator.restoredWords}")
    }

    @Test fun enterAsTheFieldsActionSendsTheWordAsTypedWhateverTheOption() {
        for (on in listOf(true, false)) for (id in listOf(EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_NEXT)) {
            option(on); setText(""); ShadowInputMethodService.editorActions.clear()
            action(id); typeAt("monady"); type("\n")
            assertEquals(listOf(id to "monady"), ShadowInputMethodService.editorActions, "option $on, action $id: the word goes out as typed")
        }
    }

    @Test fun aFieldWhoseEnterIsALineBreakKeepsItsOwnBehaviorInOtherFields() {
        // the option is global: a chat field (action) and a multi-line field both follow it, a search field with autocorrection off is untouched either way
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CORRECTION, false) }
        multiLine(); typeAt("monady"); type("\n")
        assertEquals("monady\n", text)
        setText(""); option(false); typeAt("monady"); type("\n")
        assertEquals("monady\n", text)
    }
}
