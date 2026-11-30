// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.core.content.edit
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.swipe.SwipeLog
import dev.vibeboard.swipe.SwipeTyping
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The swiped words' rows of numbers ([SwipeLog], export touch.swipe_log) through the real LatinIME and InputLogic: what each outcome writes, and the
 * rank of the word that came in place of a deleted swipe. Synthetic traces along the key centers of the reference layout, as in VbSwipeTypingTest.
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
class VbSwipeLogTest : VbInputHarness() {
    private val lexicon = Lexicon.of(
        "the" to 100000L, "hello" to 20000L, "world" to 20000L, "help" to 9000L, "word" to 15000L, "paris" to 3000L, "quiet" to 2000L,
        "to" to 90000L, "too" to 20000L, "went" to 9000L, "want" to 12000L, "would" to 30000L, "wild" to 4000L)
    private val geo = KeyboardGeometry.standard()
    private val rnd = java.util.Random(7)

    @BeforeTest fun swipeOn() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, true) }
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        SwipeTyping.reset(); SwipeTyping.geometryForTest = geo; SwipeTyping.outcomesForTest.clear()
        SwipeTyping.logForTest = true; SwipeTyping.inlineForTest = true
        setText("")
    }

    @AfterTest fun swipeOff() {
        SwipeTyping.geometryForTest = null; SwipeTyping.logForTest = false; SwipeTyping.inlineForTest = false; SwipeTyping.reset()
        DecoderShadow.inlineForTest = false; DecoderShadow.reset()
        FakeKeyboard.element = KeyboardElement.ALPHABET
    }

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

    private fun IntArray.f(name: String) = this[SwipeLog.ix(name)]
    private fun IntArray.c(cand: Int, name: String) = this[SwipeLog.HEAD.size + cand * SwipeLog.CAND.size + SwipeLog.CAND.indexOf(name)]

    @Test fun aKeptSwipeWritesItsRowWithTheTraceNumbers() {
        swipe("hello")
        assertTrue(SwipeTyping.rowsForTest.isEmpty())        // the outcome is not known yet
        swipe("world")                                       // the next swipe settles the first word, which waits for two more words
        assertTrue(SwipeTyping.rowsForTest.isEmpty())
        swipe("quiet")
        assertEquals(1, SwipeTyping.rowsForTest.size)
        val r = SwipeTyping.rowsForTest[0]
        assertEquals(SwipeLog.FIELDS.size, r.size)
        assertEquals(SwipeLog.OUT_KEPT, r.f("outcome"))
        assertEquals(0, r.f("final_rank")); assertEquals(0, r.f("final_strip")); assertEquals(0, r.f("committed"))
        assertTrue(r.f("cands") >= 1 && r.f("listed") >= r.f("cands"), r.toList().toString())
        assertTrue(r.f("len_100") > 300, "length in key pitches x 100: ${r.f("len_100")}")   // h-e-l-l-o runs well over three pitches
        assertTrue(r.f("duration_ms") > 0 && r.f("speed_100") > 0 && r.f("points") > 10)
        assertEquals(SwipeLog.MODEL_NONE, r.f("model"))
        assertEquals(0, r.f("trimmed"))
        assertTrue(r.c(0, "shape_100") != SwipeLog.NONE && r.c(0, "lm_100") != SwipeLog.NONE)
        assertEquals(SwipeLog.NONE, r.c(0, "model_100"))
        assertEquals(0, r.c(0, "strip"))
    }

    @Test fun aStripPickWritesTheSlotAndTheRankOfThePickedWord() {
        swipe("hello")
        val s = strip
        assertTrue(s.size >= 2, "$s")
        pick(s[1])
        SwipeTyping.fieldEnded()
        val r = SwipeTyping.rowsForTest.single()
        assertEquals(SwipeLog.OUT_REPLACED, r.f("outcome")); assertEquals(2, r.f("outcome_slot")); assertEquals(1, r.f("final_strip"))
        assertTrue(r.f("final_rank") >= 1, r.toList().toString())
    }

    @Test fun aDeletedSwipeWaitsForTheWordTypedInItsPlace() {
        setText("the ")
        swipe("world")
        backspace()
        assertTrue(SwipeTyping.rowsForTest.isEmpty())
        type("paris ")                                       // far from the trace: not a candidate, but a lexicon word
        val r = SwipeTyping.rowsForTest.single()
        assertEquals(SwipeLog.OUT_RETYPED, r.f("outcome"))
        assertEquals(-1, r.f("final_rank")); assertEquals(-1, r.f("final_strip"))
        assertEquals(1, r.f("final_in_lexicon"))
        assertTrue(r.f("final_lm_100") != SwipeLog.NONE)
    }

    @Test fun aWordRetypedFromTheCandidatesGetsItsRank() {
        setText("the ")
        swipe("world")
        backspace()
        type("world ")
        val r = SwipeTyping.rowsForTest.single()
        assertEquals(SwipeLog.OUT_RETYPED, r.f("outcome")); assertEquals(0, r.f("final_rank"))
        assertEquals(SwipeLog.NONE, r.f("final_shape_100"))   // scores are computed only for a word the search did not find
    }

    @Test fun aSecondSwipeAfterADeleteIsAReswipe() {
        swipe("hello")
        backspace()
        swipe("help")
        val r = SwipeTyping.rowsForTest.single()
        assertEquals(SwipeLog.OUT_RESWIPED, r.f("outcome"))
        assertTrue(r.f("final_rank") >= -1)
    }

    @Test fun aDeleteWithNothingAfterItStaysDeletedAtTheFieldsEnd() {
        swipe("hello")
        backspace()
        SwipeTyping.fieldEnded()
        val r = SwipeTyping.rowsForTest.single()
        assertEquals(SwipeLog.OUT_DELETED, r.f("outcome")); assertEquals(-2, r.f("final_rank"))
    }

    @Test fun aRowHoldsNoLetters() {
        swipe("quiet"); swipe("went"); swipe("hello")
        val r = SwipeTyping.rowsForTest.single()
        // every element is a number of the row's own fields; no column carries a character code
        assertEquals(SwipeLog.FIELDS.size, r.size)
        assertTrue(SwipeLog.FIELDS.none { it.contains("word") || it.contains("key") || it.contains("char") })
    }
}
