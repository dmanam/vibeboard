// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.core.content.edit
import dev.vibeboard.collect.Keep
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.shadow.AdaptiveWait
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.swipe.SwipeModel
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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The model's re-ranking of swipes (dev.vibeboard.swipe.SwipeModel) and the end on the space bar, through the real LatinIME, InputLogic and Suggest
 * (the harness of VbSwipeTypingTest). The model's answers come from a test hook, at once or late.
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
class VbSwipeModelTest : VbInputHarness() {
    // "to" and "too" have the same path (t, o): the decoder takes the more frequent "to" unless the model says otherwise
    private val lexicon = Lexicon.of("the" to 100000L, "hello" to 20000L, "world" to 20000L, "help" to 9000L, "to" to 90000L, "too" to 20000L,
        "word" to 15000L, "went" to 9000L, "want" to 12000L)
    private val geo = KeyboardGeometry.standard()
    private val rnd = java.util.Random(7)
    private val asked = ArrayList<Pair<String, List<String>>>()

    @BeforeTest fun swipeOn() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, true) }
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        SwipeTyping.reset(); SwipeTyping.geometryForTest = geo; SwipeTyping.outcomesForTest.clear(); SwipeTyping.decodesForTest = 0
        SwipeModel.reset(); SwipeModel.readyForTest = true
        SwipeModel.answerForTest = { ctx, words -> synchronized(asked) { asked += ctx to words }; DoubleArray(words.size) { if (words[it] == "too") -2.0 else -9.0 } }
        setText("")
    }

    @AfterTest fun swipeOff() {
        SwipeTyping.geometryForTest = null; SwipeTyping.reset(); SwipeModel.reset(); Keep.resetForTest()
        DecoderShadow.inlineForTest = false; DecoderShadow.reset()
        FakeKeyboard.element = KeyboardElement.ALPHABET
    }

    private fun trace(word: String, tail: List<Pair<Double, Double>> = emptyList()): InputPointers {
        val ks = SwipeKeys.pathKeys(word)!!
        val p = InputPointers(256)
        var t = 0
        fun add(x: Double, y: Double) { p.addPointer(Math.round(x + 3 * rnd.nextGaussian()).toInt(), Math.round(y + 3 * rnd.nextGaussian()).toInt(), 0, t); t += 8 }
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val steps = maxOf(2, (Math.hypot(b.cx - a.cx, b.cy - a.cy) / 12).toInt())
            for (s in 0 until steps) { val f = s.toDouble() / steps; add(a.cx + f * (b.cx - a.cx), a.cy + f * (b.cy - a.cy)) }
        }
        val e = geo.byCode['a'.code + ks.last()]!!
        add(e.cx, e.cy)
        for ((x, y) in tail) add(x, y)
        return p
    }

    private fun swipe(word: String, tail: List<Pair<Double, Double>> = emptyList()) {
        latinIME.onStartBatchInput()
        handleMessages()
        latinIME.onEndBatchInput(trace(word, tail))
        handleMessages()
    }

    @Test fun anAnswerInTimeOrdersTheWordsBeforeTheCommit() {
        swipe("to")
        assertEquals("too ", text)
        assertEquals("too", strip.firstOrNull(), "$strip")
        assertTrue("to" in strip, "$strip")                                  // the decoder's first word is still on the strip
        assertEquals(SwipeModel.T_USED, SwipeModel.lastOutcomeForTest)
        assertTrue(asked.single().second.containsAll(listOf("to", "too")), "${asked.single()}")
    }

    @Test fun theModelReadsTheTextBeforeTheSwipe() {
        setText("we met ")
        swipe("to")
        assertEquals("we met ", asked.single().first)
        swipe("hello")
        assertEquals("we met too ", asked[1].first)
    }

    @Test fun withoutAModelTheDecodersOrderStands() {
        SwipeModel.readyForTest = false
        swipe("to")
        assertEquals("to ", text)
        assertEquals(SwipeModel.T_NONE, SwipeModel.lastOutcomeForTest)
        assertTrue(asked.isEmpty())
    }

    @Test fun aLateAnswerChangesNothingOnTheScreen() {
        SwipeModel.answerDelayMsForTest = 400
        val t0 = System.nanoTime()
        swipe("to")
        val ms = (System.nanoTime() - t0) / 1e6
        assertEquals("to ", text)
        assertEquals(SwipeModel.T_TIMEOUT, SwipeModel.lastOutcomeForTest)
        assertTrue(ms < 400, "the commit waited $ms ms")                     // at most the budget, not the answer
        Thread.sleep(500); handleMessages()
        assertEquals("to ", text)                                           // the late answer did not replace the word
    }

    @Test fun anUnscorableCandidateKeepsTheDecodersOrder() {
        SwipeModel.answerForTest = { _, words -> DoubleArray(words.size) { if (words[it] == "too") -2.0 else Double.NEGATIVE_INFINITY } }
        swipe("to")
        assertEquals("to ", text)
        assertEquals(SwipeModel.T_NONE, SwipeModel.lastOutcomeForTest)
    }

    @Test fun aPrivateFieldsAnswersTeachTheWaitNothing() {
        Keep.setPrivate(true)
        repeat(5) { swipe("to") }
        assertTrue(text.startsWith("too too"), text)                        // the model still helps in a private field (memory only)
        assertEquals(AdaptiveWait.Kind.NO_HISTORY, SwipeModel.answerTimes.plan(0f, SwipeModel.WAIT_MS).kind)
        Keep.setPrivate(false)
        repeat(5) { swipe("to") }
        assertNotEquals(AdaptiveWait.Kind.NO_HISTORY, SwipeModel.answerTimes.plan(0f, SwipeModel.WAIT_MS).kind)
    }

    @Test fun theUsersOwnWordsRankSwipesAndOnlyWhereTheStoreMayBeUsed() {
        SwipeModel.readyForTest = false                                     // the decoder's order alone
        dev.vibeboard.personal.VbPersonal.inlineForTest = true
        dev.vibeboard.personal.VbPersonal.lockedForTest = false
        dev.vibeboard.personal.VbPersonal.resetForTest()
        dev.vibeboard.personal.VbPersonal.init(latinIME)
        try {
            swipe("to")
            assertEquals("to ", text)                                       // an empty store: the background's order
            val m = dev.vibeboard.personal.VbPersonal.model
            repeat(3000) { m.observe("too", null, null, 480_000L) }         // a user who writes "too" and never "to"
            setText("")
            swipe("to")
            assertEquals("too ", text)
            latinIME.prefs().edit { putBoolean(helium314.keyboard.latin.settings.Settings.PREF_KEY_USE_PERSONALIZED_DICTS, false) }
            setText("")
            swipe("to")
            assertEquals("to ", text)                                       // personalized suggestions off: the store is not read
        } finally {
            latinIME.prefs().edit { putBoolean(helium314.keyboard.latin.settings.Settings.PREF_KEY_USE_PERSONALIZED_DICTS, true) }
            dev.vibeboard.personal.VbPersonal.resetForTest(); dev.vibeboard.personal.VbPersonal.lockedForTest = null; dev.vibeboard.personal.VbPersonal.inlineForTest = false
        }
    }

    @Test fun aSwipeThatRunsOnToTheSpaceBarIsTheWordAndOneSpace() {
        // "hello", then down from o over l on to the space bar
        swipe("hello", listOf(864.0 to 450.0, 700.0 to 560.0, 600.0 to 640.0, 560.0 to 660.0))
        assertEquals("hello ", text)
        swipe("world", listOf(250.0 to 450.0, 300.0 to 620.0, 330.0 to 660.0))
        assertEquals("hello world ", text)
    }

    @Test fun aSwipeOnlyOnTheSpaceBarIsNoWord() {
        latinIME.onStartBatchInput(); handleMessages()
        val p = InputPointers(16); p.addPointer(400, 650, 0, 0); p.addPointer(500, 655, 0, 16); p.addPointer(600, 660, 0, 32)
        latinIME.onEndBatchInput(p); handleMessages()
        assertEquals("", text)
    }
}
