// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import dev.vibeboard.settings.oldDefaults
import android.os.Handler
import android.os.Message
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.typing.TextReplacements
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowInputMethodService.Companion.composingEnd
import helium314.keyboard.ShadowInputMethodService.Companion.composingStart
import helium314.keyboard.ShadowInputMethodService.Companion.selectionEnd
import helium314.keyboard.ShadowInputMethodService.Companion.selectionStart
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.event.Event
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.MainKeyboardView
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.FakeDictionary.shortcut
import helium314.keyboard.latin.FakeDictionary.whitelisted
import helium314.keyboard.latin.FakeDictionary.word
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.common.StringUtils
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.inputlogic.InputLogic
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.utils.ScriptUtils
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drives InputLogic through the fake input connection with a fake dictionary (see [FakeDictionary]), so that
 * suggestions are computed for real after every key press and Space/punctuation commit what the strip announces.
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
class VbInputTest : VbInputHarness() {

    // ---------- rule 3: no unrequested capitals ----------

    @Test fun `word typed in lowercase is committed in lowercase`() {
        FakeDictionary.defaultTyping = listOf(word("Paris", 1500000), word("Parish", 600000))
        type("paris")
        assertEquals(listOf("paris", "paris", "parish"), strip) // typed word is the middle suggestion
        assertFalse(suggestedWords.willAutoCorrect)
        type(" ")
        assertEquals("paris ", text)

        FakeDictionary.typing["monday"] = listOf(word("Monday", 1500000))
        FakeDictionary.typing["nasa"] = listOf(word("NASA", 1500000))
        type("monday nasa ")
        assertEquals("paris monday nasa ", text)
    }

    @Test fun `autocorrection is lowercase and can be reverted with backspace`() {
        FakeDictionary.defaultTyping = listOf(word("Monday", 700000), word("Money", 500000))
        type("monady")
        assertTrue(suggestedWords.willAutoCorrect)
        assertEquals(listOf("monady", "monday", "monady", "money"), strip)
        type(" ")
        assertEquals("monday ", text)
        backspace()
        assertEquals("monady", text)
        type(" and")
        assertEquals("monady and", text)
    }

    @Test fun `picking a suggestion from the strip commits the lowercase word`() {
        FakeDictionary.defaultTyping = listOf(word("Monday", 100), word("Money", 90))
        type("mon")
        assertEquals(listOf("mon", "mon", "monday", "money"), strip)
        pick("monday")
        assertEquals("monday ", text)
        type("x")
        assertEquals("monday x", text)
    }

    @Test fun `typed capitals are committed as typed`() {
        FakeDictionary.defaultTyping = listOf(word("Monday", 700000), word("Money", 500000), word("McDonald's", 400000))
        typeShifted("monady ")
        assertEquals("Monday ", text) // Shift on the first letter: normal capitalized autocorrection
        dev.vibeboard.typing.AcroWord.trust = false // HeliBoard: an all-capitals word is autocorrected like any other ("Trust taps more in acronyms" off)
        FakeKeyboard.element = KeyboardElement.ALPHABET_SHIFT_LOCKED
        type("MONADY")
        FakeKeyboard.element = KeyboardElement.ALPHABET
        type(" ")
        assertEquals("Monday MONDAY ", text)
        type("McDonalds ")
        assertEquals("Monday MONDAY McDonalds ", text) // capital in the middle: left alone
        dev.vibeboard.typing.AcroWord.trust = true // the default: an all-capitals word typed with Caps Lock is an acronym, left alone
        setText("")
        FakeKeyboard.element = KeyboardElement.ALPHABET_SHIFT_LOCKED
        type("MONADY")
        FakeKeyboard.element = KeyboardElement.ALPHABET
        type(" ")
        assertEquals("MONADY ", text)
    }

    @Test fun `automatic capitalisation of sentences still works when it is switched on`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CAP, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        FakeDictionary.nextWord = listOf(word("paris", 300), word("the", 280))
        assertTrue(inputLogic.getCurrentAutoCapsState(Settings.getValues()) != 0) // start of text
        type("hello. ")
        assertTrue(inputLogic.getCurrentAutoCapsState(Settings.getValues()) != 0) // after a sentence end
        // predictions at the start of a sentence are capitalized: the automatic capitals are requested by the user
        FakeKeyboard.element = KeyboardElement.ALPHABET_AUTOMATIC_SHIFTED
        inputLogic.performUpdateSuggestionStripSync(Settings.getValues(), InputStyle.TYPING)
        handleMessages()
        assertEquals(listOf("Paris", "The"), strip)
        FakeKeyboard.element = KeyboardElement.ALPHABET
        type("hello ")
        assertEquals(0, inputLogic.getCurrentAutoCapsState(Settings.getValues())) // mid sentence
        assertEquals(listOf("paris", "the"), strip)
    }

    @Test fun `sentence capitalisation is off by default`() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        assertFalse(Settings.getValues().mAutoCap)
        type("hello. ")
        assertEquals(0, inputLogic.getCurrentAutoCapsState(Settings.getValues()))
    }

    @Test fun `next word predictions are lowercase except I forms`() {
        FakeDictionary.nextWord = listOf(word("Paris", 300), word("I", 290), word("I'm", 280), word("Monday", 250))
        type("see ")
        assertEquals(listOf("paris", "I", "I'm", "monday"), strip)
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_KEEP_LOWERCASE, false) }
        type("x ")
        assertEquals(listOf("Paris", "I", "I'm", "Monday"), strip)
    }

    @Test fun `keep lowercase switched off restores the dictionary's capitals`() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_KEEP_LOWERCASE, false) }
        FakeDictionary.defaultTyping = listOf(word("Paris", 1500000), word("Parish", 600000))
        type("paris ")
        assertEquals("Paris ", text)
    }

    // ---------- rule 2: automatic I ----------

    @Test fun `i and contractions become I when committed by space or punctuation`() {
        listOf(true, false).forEach { keepLowercase ->
            latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_KEEP_LOWERCASE, keepLowercase) }
            listOf(
                "i " to "I ", "i'm " to "I'm ", "i'll " to "I'll ", "i've " to "I've ", "i'd " to "I'd ",
                "i. " to "I. ", "i? " to "I?  ", "i! " to "I!  ", "i: " to "I:  ", "i; " to "I;  ",
                "i'm, " to "I'm,  ",
            ).forEach { (typed, committed) ->
                setText("")
                type(typed)
                assertEquals(committed, text, "keepLowercase=$keepLowercase typed '$typed'")
            }
        }
    }

    @Test fun `automatic I does not depend on sentence capitalisation`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CAP, false) }
        type("so i ")
        assertEquals("so I ", text)
        setText("")
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CAP, true) }
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        type("so i ")
        assertEquals("so I ", text)
    }

    @Test fun `automatic I works where the normal autocorrection is off, and when it is switched off`() {
        // this is HeliBoard's default: "more autocorrection" is off, so autocorrect is off in this single line field
        latinIME.prefs().edit { putBoolean(Settings.PREF_MORE_AUTO_CORRECTION, false) }
        assertFalse(Settings.getValues().mAutoCorrectEnabled)
        type("i ")
        assertEquals("I ", text)
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CORRECTION, false) }
        setText("")
        type("i ")
        assertEquals("I ", text)
        // and the setting restores the plain behavior
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_AUTO_I, false) }
        setText("")
        type("i ")
        assertEquals("i ", text)
    }

    @Test fun `backspace right after automatic I undoes it, like an autocorrection`() {
        type("i ")
        assertEquals("I ", text)
        backspace()
        assertEquals("i", text)
        type(" am")
        assertEquals("i am", text)
        // the next word is not affected
        setText("")
        type("i'm")
        type(",")
        assertEquals("I'm, ", text)
        backspace()
        assertEquals("I'm,", text) // Backspace deletes the automatic space only
        backspace()
        assertEquals("I'm", text) // and the word is back with its candidates, I'm in the middle
        assertTrue(composer.isResumedFromMemory)
    }

    @Test fun `ill, id, im and ive are committed as the dictionary's I forms`() {
        FakeDictionary.typing["ill"] = listOf(word("ill", 1500000), whitelisted("I'll"))
        FakeDictionary.typing["id"] = listOf(word("id", 1500000), whitelisted("I'd"))
        FakeDictionary.typing["im"] = listOf(whitelisted("I'm"), word("in", 600000))
        FakeDictionary.typing["ive"] = listOf(whitelisted("I've"))
        type("ill id im ive ")
        assertEquals("I'll I'd I'm I've ", text)
        listOf("ill" to "I'll ", "id" to "I'd ", "im" to "I'm ", "ive" to "I've ").forEach { (typed, committed) ->
            setText("")
            type("$typed ")
            assertEquals(committed, text)
            backspace()
            assertEquals(typed, text) // undone like any autocorrection
        }
        // automatic I off: the dictionary result is lower-cased by rule 3
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_AUTO_I, false) }
        setText("")
        type("ill ")
        assertEquals("i'll ", text)
    }

    @Test fun `i is left alone in URL, email and password fields`() {
        listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        ).forEach {
            ShadowInputMethodService.text = ""
            setInputType(it)
            type("i i'm ")
            // a URL field is a search once its text has a space: automatic I applies to the second one
            val search = (it and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_URI
            assertEquals(if (search) "i I'm " else "i i'm ", text, "inputType $it")
        }
    }

    @Test fun `autocorrection is on by default in text fields and off in password, URL and email fields`() {
        latinIME.prefs().edit { clear(); oldDefaults() } // the real defaults
        assertTrue(Settings.getValues().mAutoCorrectEnabled)
        FakeDictionary.defaultTyping = listOf(word("Monday", 700000), word("Money", 500000))
        setText("")
        type("monady ")
        assertEquals("monday ", text)
        listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        ).forEach {
            ShadowInputMethodService.text = ""
            setInputType(it)
            type("monady ")
            assertEquals("monady ", text, "inputType $it")
        }
    }

    @Test fun `typed capital I stays`() {
        typeShifted("i ")
        assertEquals("I ", text)
        type("I'M ")
        assertEquals("I I'M ", text)
    }

    @Test fun `no automatic I when a word that contains i is resumed`() {
        setText("x i y")
        setCursorPosition(3) // behind the i
        assertTrue(composer.isResumed)
        assertFalse(suggestedWords.willAutoCorrect)
        type("m")
        assertEquals("x im y", text)
    }

    @Test fun `no automatic I for a language that is not English`() {
        FakeDictionary.locale = java.util.Locale("pl")
        type("i ")
        assertEquals("i ", text)
    }

    // ---------- rule 6: text replacements ----------

    @Test fun `shortcut is expanded on space and punctuation, exactly as written`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way,  see you at Home!"))
        type("omw ")
        assertEquals("On my way,  see you at Home! ", text)
        setText("")
        type("omw,")
        assertEquals("On my way,  see you at Home!, ", text)
        setText("")
        type("omw.")
        assertEquals("On my way,  see you at Home!. ", text)
        setText("")
        typeShifted("omw ")
        assertEquals("On my way,  see you at Home! ", text)
    }

    @Test fun `shortcut is expanded where the normal autocorrection is off`() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_MORE_AUTO_CORRECTION, false) }
        assertFalse(Settings.getValues().mAutoCorrectEnabled)
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        type("omw ")
        assertEquals("On my way ", text)
        backspace()
        assertEquals("omw", text)
    }

    @Test fun `shortcut is the middle suggestion with the typed word next to it`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        type("omw")
        assertTrue(suggestedWords.willAutoCorrect)
        assertEquals(listOf("omw", "On my way", "omw"), strip)
    }

    @Test fun `one backspace right after an expansion brings back the shortcut`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        type("omw ")
        assertEquals("On my way ", text)
        backspace()
        assertEquals("omw", text)
        setText("")
        type("omw,")
        assertEquals("On my way, ", text)
        backspace()
        assertEquals("On my way,", text) // the first Backspace deletes the automatic space after the comma
        backspace()
        assertEquals("On my way", text) // a multi word expansion is not resumed as a word (the cursor touches only "way")
    }

    @Test fun `picking the shortcut expansion from the strip`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        type("omw")
        pick("On my way")
        assertEquals("On my way ", text)
        type("!")
        assertEquals("On my way! ", text)
    }

    @Test fun `shortcuts switched off`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_EXPAND_SHORTCUTS, false) }
        type("omw ")
        assertEquals("omw ", text)
    }

    @Test fun `no shortcut expansion in a password field`() {
        TextReplacements.publish("en", mapOf("omw" to "On my way"))
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        type("omw ")
        assertEquals("omw ", text)
    }

    // ---------- rule 5: space before punctuation ----------

    @Test fun `punctuation after a picked suggestion goes right behind the word`() {
        FakeDictionary.defaultTyping = listOf(word("hello", 100))
        listOf(".", ",", "!", "?", ":", ";", ")").forEach { mark ->
            setText("")
            type("hel")
            pick("hello")
            type(mark)
            assertEquals("hello$mark" + (if (".,;:!?)".contains(mark)) " " else ""), text, "mark $mark")
            type(" x")
            assertEquals("hello$mark" + (if (".,;:!?)".contains(mark)) "  x" else " x"), text, "mark $mark")
        }
    }

    @Test fun `punctuation after a glide typed word goes right behind the word`() {
        listOf(".", ",", "!", "?", ":", ";", ")").forEach { mark ->
            setText("")
            val info = word("hello", 1500000)
            val sw = SuggestedWords(ArrayList(listOf(info)), null, info, true, false, false, InputStyle.NONE, 0)
            inputLogic.onUpdateTailBatchInputCompleted(Settings.getValues(), sw, KeyboardSwitcher.getInstance())
            handleMessages()
            assertEquals("hello", text)
            type(mark)
            assertEquals("hello$mark" + (if (".,;:!?)".contains(mark)) " " else ""), text, "mark $mark")
        }
    }

    @Test fun `a space typed by the user does not stay before the mark`() {
        type("hello .")
        assertEquals("hello. ", text)
        latinIME.prefs().edit { putBoolean(Settings.PREF_MORE_AUTO_CORRECTION, true) }
        setText("")
        FakeDictionary.defaultTyping = listOf(word("hello", 700000))
        type("helo .")
        assertEquals("hello. ", text)
    }

    @Test fun `next word after a picked suggestion gets its space`() {
        FakeDictionary.defaultTyping = listOf(word("hello", 100))
        type("hel")
        pick("hello")
        type("w")
        assertEquals("hello w", text)
    }

    // ---------- rule 7 ----------

    @Test fun `suggestions and autocorrection work in fields that ask for no personalised learning, without learning`() {
        FakeDictionary.defaultTyping = listOf(word("Monday", 700000), word("Money", 500000))
        latinIME.prefs().edit { putBoolean(Settings.PREF_MORE_AUTO_CORRECTION, true) }
        type("monady ")
        assertEquals("monday ", text)
        assertTrue(VbShadowFacilitator.learnedWords.contains("monday"))

        VbShadowFacilitator.learnedWords.clear()
        ShadowInputMethodService.currentImeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setText("")
        assertTrue(Settings.getValues().mIncognitoModeEnabled)
        assertTrue(Settings.getValues().needsToLookupSuggestions())
        type("monady")
        assertTrue(suggestedWords.willAutoCorrect)
        assertEquals(listOf("monady", "monday", "monady", "money"), strip)
        type(" ")
        assertEquals("monday ", text)
        assertTrue(VbShadowFacilitator.learnedWords.isEmpty())
    }

}
