// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import androidx.core.content.edit
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.start.SlideOpensPopup
import dev.vibeboard.swipe.SwipeTyping
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Swipe typing (vb_swipe_typing) through the real LatinIME, InputLogic and Suggest: a gesture is handed over the way PointerTracker hands it
 * (onStartBatchInput, then onEndBatchInput with the aggregated points), with synthetic traces along the key centers of the reference layout.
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
class VbSwipeTypingTest : VbInputHarness() {
    private val lexicon = Lexicon.of(
        "the" to 100000L, "hello" to 20000L, "world" to 20000L, "help" to 9000L, "i'm" to 40000L, "definitely" to 6000L, "paris" to 3000L,
        "to" to 90000L, "too" to 20000L, "word" to 15000L, "quiet" to 2000L, "money" to 8000L, "went" to 9000L, "want" to 12000L)
    private val geo = KeyboardGeometry.standard()
    private val rnd = java.util.Random(7)

    @BeforeTest fun swipeOn() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, true) }
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        SwipeTyping.reset(); SwipeTyping.geometryForTest = geo; SwipeTyping.outcomesForTest.clear(); SwipeTyping.decodesForTest = 0
        setText("")
    }

    @AfterTest fun swipeOff() {
        SwipeTyping.geometryForTest = null; SwipeTyping.reset()
        DecoderShadow.inlineForTest = false; DecoderShadow.reset()
        FakeKeyboard.element = KeyboardElement.ALPHABET
    }

    /** the ideal path through the key centers of [word] with a little noise: a point every 12 px or so, 8 ms apart */
    private fun trace(word: String, noisePx: Double = 4.0): InputPointers {
        val ks = SwipeKeys.pathKeys(word)!!
        val p = InputPointers(256)
        var t = 0
        fun add(x: Double, y: Double) {
            p.addPointer(Math.round(x + noisePx * rnd.nextGaussian()).toInt(), Math.round(y + noisePx * rnd.nextGaussian()).toInt(), 0, t)
            t += 8
        }
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val steps = maxOf(2, (Math.hypot(b.cx - a.cx, b.cy - a.cy) / 12).toInt())
            for (s in 0 until steps) { val f = s.toDouble() / steps; add(a.cx + f * (b.cx - a.cx), a.cy + f * (b.cy - a.cy)) }
        }
        val e = geo.byCode['a'.code + ks.last()]!!
        add(e.cx, e.cy)
        return p
    }

    private fun swipe(word: String) {
        latinIME.onStartBatchInput()
        handleMessages()
        latinIME.onEndBatchInput(trace(word))
        handleMessages()
    }

    @Test fun aSwipedWordIsCommittedWithASpace() {
        swipe("hello")
        assertEquals("hello ", text)
        swipe("world")
        assertEquals("hello world ", text)
        assertEquals(listOf(SwipeTyping.keptCounter(1)), SwipeTyping.outcomesForTest)   // the first word stayed; the second is still open
        assertEquals(2, SwipeTyping.decodesForTest)
    }

    @Test fun backspaceRightAfterASwipeRemovesTheWholeWord() {
        setText("the ")
        swipe("world")
        assertEquals("the world ", text)
        backspace()
        assertEquals("the ", text)
        assertEquals(listOf(SwipeTyping.C_DELETED, SwipeTyping.keptCounter(0)), SwipeTyping.outcomesForTest)
        backspace()                                                     // then Backspace is ordinary again
        assertEquals("the", text)
    }

    @Test fun backspaceAfterSomethingElseIsOrdinary() {
        swipe("hello")
        type("x")
        backspace()
        assertEquals("hello ", text)
        assertEquals(listOf(SwipeTyping.keptCounter(1)), SwipeTyping.outcomesForTest)
    }

    @Test fun aSentenceMarkAfterASwipeGoesAgainstTheWord() {
        swipe("hello")
        type(".")
        assertEquals("hello. ", text)
        assertEquals(listOf(SwipeTyping.keptCounter(1)), SwipeTyping.outcomesForTest)
    }

    @Test fun aStripPickReplacesTheSwipedWord() {
        swipe("hello")
        val s = strip
        assertEquals("hello", s.firstOrNull(), "$s")
        assertTrue(s.size >= 2, "$s")
        pick(s[1])
        assertEquals(s[1] + " ", text)
        assertEquals(listOf(SwipeTyping.keptCounter(2)), SwipeTyping.outcomesForTest)
    }

    @Test fun lowerCaseUnlessShiftAndTheAutomaticI() {
        setText("the ")
        swipe("hello")
        assertEquals("the hello ", text)
        FakeKeyboard.element = KeyboardElement.ALPHABET_MANUAL_SHIFTED
        swipe("world")
        FakeKeyboard.element = KeyboardElement.ALPHABET
        assertEquals("the hello World ", text)
        swipe("i'm")
        assertEquals("the hello World I'm ", text)
    }

    @Test fun aLearnedCapitalFormComesOutOfASwipe() {
        dev.vibeboard.typing.LearnedCapitals.model.clear()
        repeat(3) { type("so "); typeShifted("Paris ") }                 // learned as VbLearnedCapitalsTest learns it: three shifted uses mid-sentence
        assertEquals("Paris", dev.vibeboard.typing.LearnedCapitals.formFor("paris"))
        setText("to ")
        swipe("paris")
        assertEquals("to Paris ", text)
        dev.vibeboard.typing.LearnedCapitals.model.clear()
    }

    @Test fun aWordSwipedWithShiftTeachesItsCapitals() {
        dev.vibeboard.typing.LearnedCapitals.model.clear()
        setText("so ")
        repeat(3) {
            FakeKeyboard.element = KeyboardElement.ALPHABET_MANUAL_SHIFTED
            swipe("paris")
            FakeKeyboard.element = KeyboardElement.ALPHABET
            swipe("hello"); swipe("world")                             // two more words: kept
        }
        assertEquals("Paris", dev.vibeboard.typing.LearnedCapitals.formFor("paris"))
        repeat(6) { swipe("hello") }
        assertEquals(null, dev.vibeboard.typing.LearnedCapitals.formFor("hello"))  // without Shift nothing is learned
        dev.vibeboard.typing.LearnedCapitals.model.clear()
    }

    @Test fun goingBackToASwipedWordShowsTheWordsItHad() {
        swipe("hello")
        val had = strip
        assertTrue(had.size >= 2, "$had")
        type("x"); backspace(); backspace()                                // over the space after the word: it is re-opened
        assertTrue(strip.containsAll(had.take(2)), "$strip, had $had")
    }

    @Test fun aSwipedWordNeverReachesTheTapDecoderOrTheCascade() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_DECODER_CORRECTS, true); putBoolean(VbTypingSettings.PREF_DECODER_CASCADE, true) }
        setText("")
        val before = dev.vibeboard.shadow.LiveDecoder.decisions
        swipe("hello")
        swipe("world")
        assertEquals("hello world ", text)
        assertEquals(before, dev.vibeboard.shadow.LiveDecoder.decisions)
        assertFalse(dev.vibeboard.shadow.CascadeLive.wantsRequest("hello") || dev.vibeboard.shadow.CascadeLive.wantsRequest("world"))
    }

    @Test fun theSwitchOpensTheGesturePathAndOffLeavesItShut() {
        assertTrue(Settings.getValues().mGestureInputEnabled)
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, false) }
        setText("")
        assertFalse(Settings.getValues().mGestureInputEnabled)       // without the library, as before: PointerTracker never starts a gesture
        swipe("hello")                                                 // and a batch that arrives anyway never reaches the decoder
        assertEquals(0, SwipeTyping.decodesForTest)
        assertTrue(SwipeTyping.outcomesForTest.isEmpty())
    }

    @Test fun theWordBubbleIsOffByDefaultAndHasItsOwnSwitch() {
        assertFalse(Settings.getValues().mGestureFloatingPreviewTextEnabled)     // swipe typing on, the bubble switch never touched: off
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT, true) }
        setText("")
        assertTrue(Settings.getValues().mGestureFloatingPreviewTextEnabled)
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT, false); putBoolean(Settings.PREF_GESTURE_FLOATING_PREVIEW_TEXT, true) }
        setText("")
        assertFalse(Settings.getValues().mGestureFloatingPreviewTextEnabled)     // the own switch decides
        latinIME.prefs().edit { remove(VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT) }
        setText("")
        assertTrue(Settings.getValues().mGestureFloatingPreviewTextEnabled)      // never set: an explicit choice on HeliBoard's switch carries over
        latinIME.prefs().edit { remove(Settings.PREF_GESTURE_FLOATING_PREVIEW_TEXT); putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, false) }
        setText("")
        assertTrue(Settings.getValues().mGestureFloatingPreviewTextEnabled)      // swipe typing off: HeliBoard's value as before (default on)
        swipe("hello")
        assertEquals(0, SwipeTyping.decodesForTest)
    }

    @Test fun slidePopupIsSuspendedOnlyOnLettersAndOnlyWhileGesturesAreHandled() {
        assertTrue(SlideOpensPopup.inputModeFree('a'.code, gesturesHandled = false, keySwipeAllowed = false))
        assertFalse(SlideOpensPopup.inputModeFree('a'.code, gesturesHandled = true, keySwipeAllowed = false))
        assertTrue(SlideOpensPopup.inputModeFree('.'.code, gesturesHandled = true, keySwipeAllowed = false))
        assertTrue(SlideOpensPopup.inputModeFree(','.code, gesturesHandled = true, keySwipeAllowed = false))
        assertTrue(SlideOpensPopup.inputModeFree('1'.code, gesturesHandled = true, keySwipeAllowed = false))
        assertFalse(SlideOpensPopup.inputModeFree(' '.code, gesturesHandled = false, keySwipeAllowed = true))
    }

    @Test fun nothingInAPasswordField() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        swipe("hello")
        assertEquals("", text)
        assertEquals(0, SwipeTyping.decodesForTest)
        val g = helium314.keyboard.keyboard.internal.GestureEnabler()   // and PointerTracker does not start gestures there (HeliBoard's gate)
        g.setMainDictionaryAvailability(true); g.setGestureHandlingEnabledByUser(true)
        g.setPasswordMode(true)
        assertFalse(g.shouldHandleGesture())
    }

    @Test fun aLongWordDecodesQuickly() {
        swipe("definitely")
        assertEquals("definitely ", text)
        val t0 = System.nanoTime()
        repeat(5) { swipe("definitely") }
        val ms = (System.nanoTime() - t0) / 1e6 / 5
        assertTrue(ms < 250, "$ms ms per swipe")
    }

    @Test fun aSwipedWordGetsItsSpaceBeforeALineBreakButNotBeforeAMark() {
        setText("\n")
        setCursorPosition(0)
        swipe("hello")
        assertEquals("hello \n", text)
        setText(".")
        setCursorPosition(0)
        swipe("hello")
        assertEquals("hello.", text)
    }
}
