// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import androidx.core.content.edit
import dev.vibeboard.collect.Keep
import dev.vibeboard.collect.LearnerModel
import dev.vibeboard.collect.TestKb
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbLearner
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.learn.SwipeAlt
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.engine.swipe.SwipeSums
import dev.vibeboard.personal.LearnedEntries
import dev.vibeboard.personal.VbPersonal
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.shadow.ShadowTouch
import dev.vibeboard.swipe.SwipeTyping
import dev.vibeboard.typing.CorrectionModel
import dev.vibeboard.typing.LearnedCorrections
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What swipes learn from (docs/engine-swipe.md, section 12): learned corrections of swiped words, the mixture's weights, and the hints from the personal store. */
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
class VbSwipeLearnTest : VbInputHarness() {
    // "to" and "too" have the same path: a swipe of either comes out as the more frequent "to"
    private val lexicon = Lexicon.of("the" to 100000L, "hello" to 20000L, "world" to 20000L, "help" to 9000L, "to" to 90000L, "too" to 20000L, "went" to 9000L, "want" to 12000L)
    private val geo = ShadowTouch.keyboardGeometry(TestKb.geometry)
    private val rnd = java.util.Random(11)

    @BeforeTest fun swipeOn() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, true) }
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        SwipeTyping.reset(); SwipeTyping.forgetPersonal(); SwipeTyping.inlineForTest = true
        SwipeTyping.geometryForTest = geo; SwipeTyping.keyGeometryForTest = TestKb.geometry
        LearnedCorrections.resetForTest(); LearnedCorrections.lockedForTest = false; LearnedCorrections.nowHourForTest = 500_000L
        VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.markLoadedForTest()
        VbCollect.data()?.clear()
        setText("we ")
    }

    @AfterTest fun swipeOff() {
        SwipeTyping.geometryForTest = null; SwipeTyping.keyGeometryForTest = null; SwipeTyping.inlineForTest = false
        SwipeTyping.reset(); SwipeTyping.forgetPersonal()
        LearnedCorrections.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = false
        Keep.resetForTest()
        DecoderShadow.inlineForTest = false; DecoderShadow.reset()
    }

    private fun swipe(word: String) {
        val ks = SwipeKeys.pathKeys(word)!!
        val p = InputPointers(256); var t = 0
        fun add(x: Double, y: Double) { p.addPointer(Math.round(x + 3 * rnd.nextGaussian()).toInt(), Math.round(y + 3 * rnd.nextGaussian()).toInt(), 0, t); t += 8 }
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val steps = maxOf(2, (Math.hypot(b.cx - a.cx, b.cy - a.cy) / 12).toInt())
            for (s in 0 until steps) { val f = s.toDouble() / steps; add(a.cx + f * (b.cx - a.cx), a.cy + f * (b.cy - a.cy)) }
        }
        val e = geo.byCode['a'.code + ks.last()]!!
        add(e.cx, e.cy)
        latinIME.onStartBatchInput(); handleMessages()
        latinIME.onEndBatchInput(p); handleMessages()
    }

    private fun pickToo() { swipe("to"); assertEquals("to", strip.first()); pick("too"); type("x y ") }

    @Test fun aWordTheUserKeepsReplacingByTheSameOtherComesOutAsThatOne() {
        repeat(2) { pickToo() }
        swipe("to"); assertTrue(text.endsWith(" to "), text)                // twice is not enough
        pick("too"); type("x y ")
        assertEquals(1, LearnedCorrections.swipePairs().size)
        assertEquals(0, LearnedCorrections.pairCount())                      // the typed strings' pairs are their own
        swipe("to")
        assertTrue(text.endsWith(" too "), text)
        assertTrue("to" in strip, "$strip")                                  // and what the swipe came out as is one tap away
        type("x y ")
        assertEquals(4.0, LearnedCorrections.swipePairs().single().correctedTotal, 1e-6)  // kept: one more
    }

    @Test fun takingItBackStopsIt() {
        repeat(3) { pickToo() }
        swipe("to"); assertTrue(text.endsWith(" too "), text)
        pick("to"); type("x y ")
        assertEquals(3.0, LearnedCorrections.swipePairs().single().leftTotal, 1e-6)
        swipe("to")
        assertTrue(text.endsWith(" to "), text)
    }

    @Test fun aSwipeTheUserLeavesCountsAgainstThePair() {
        pickToo()
        swipe("to"); type("x y ")
        val p = LearnedCorrections.swipePairs().single()
        assertEquals(1.0, p.correctedTotal, 1e-6); assertEquals(1.0, p.leftTotal, 1e-6)
    }

    @Test fun nothingIsLearnedInAPrivateFieldNorWithTheSwitchOff() {
        Keep.setPrivate(true)
        repeat(3) { pickToo() }
        Keep.setPrivate(false)
        assertTrue(LearnedCorrections.swipePairs().isEmpty())
        assertTrue(VbLearner.swipeSummaries().isEmpty())
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_LEARNED_CORRECTIONS, false) }
        setText("we ")
        repeat(3) { pickToo() }
        assertTrue(LearnedCorrections.swipePairs().isEmpty())
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_LEARNED_CORRECTIONS, true) }
    }

    @Test fun thePairsAreListedForgottenAndErased() {
        repeat(3) { pickToo() }
        val item = LearnedEntries.load(latinIME).single { it.text == "to → too" }
        assertEquals(LearnedEntries.SWIPED, item.detail)
        assertEquals(3, LearnedCorrections.statusOf(LearnedCorrections.swipePairs().single()))
        LearnedEntries.forget(latinIME, item)
        assertTrue(LearnedCorrections.swipePairs().isEmpty())
        pickToo(); LearnedCorrections.forgetAll()
        assertTrue(LearnedCorrections.swipePairs().isEmpty())
    }

    @Test fun swipedPairsSurviveTheStoreAndKeepOutOfTheTypedOnes() {
        val m = CorrectionModel()
        repeat(3) { m.observeSwipe("to", "too", CorrectionModel.MID, true, null, 10L) }
        m.observe("teh", "the", CorrectionModel.MID, true, null, 10L)
        assertNull(m.decision("to", CorrectionModel.MID, 10L)); assertTrue(m.swipeDecision("to", CorrectionModel.MID, 10L)!!.automatic)
        assertNull(m.swipeDecision("to", CorrectionModel.MID, 10L) { it != "too" })   // not among the swipe's candidates
        val n = CorrectionModel(); assertTrue(n.mergeOlder(m.encode()))
        assertEquals(listOf("to" to "too"), n.swipePairs().map { it.typed to it.word }); assertEquals(listOf("teh"), n.pairs().map { it.typed })
        assertTrue(n.mergeOlder(m.encode())); assertEquals(6.0, n.swipePairs().single().correctedTotal, 1e-6)   // merged, not doubled as a pair
        n.block("to", "too"); assertNull(n.swipeDecision("to", CorrectionModel.MID, 10L))                        // a blocked correction is blocked for swipes too
        assertTrue(n.forget("to", "too", swiped = true)); assertTrue(n.swipePairs().isEmpty()); assertEquals(1, n.pairCount())
        assertEquals(CorrectionModel.Effect.NONE, n.observeSwipe("a", "to", CorrectionModel.MID, true, null, 10L))
    }

    @Test fun keptAndChangedSwipesTeachTheMixtureAndTheSwitchIsOffByDefault() {
        swipe("hello"); swipe("to"); swipe("world"); swipe("help"); swipe("want")
        val s = VbLearner.swipeSummaries().single()
        assertFalse(s.withModel)
        assertTrue(s.events >= 1, "${s.events}")
        assertEquals(s.default.toList(), s.applied.toList())                 // nothing moves on a few swipes
        val before = s.noticed
        pickToo()
        assertTrue(VbLearner.swipeSummaries().single().noticed > before)
        assertFalse(VbLearner.live)
        assertNull(VbLearner.liveSwipe(0, s.default))
    }

    @Test fun theLearnersNumbersSurviveTheStoreAndResetForgetsThem() {
        val w = doubleArrayOf(1.0, 4.0 / 3, 4.0 / 3)
        val m = LearnerModel()
        val l = assertNotNull(m.swipe(0, w, create = true))
        repeat(120) { l.observe(listOf(SwipeAlt(-1.0, -6.0, 0.0, 0.0), SwipeAlt(-2.0, -5.0, 1.0, 0.0)), it % 2, 0, it % 2 == 1) }
        val n = LearnerModel(); assertTrue(n.mergeOlder(m.encode()))
        assertEquals(l.encode().toList(), n.swipe(0, w, create = false)!!.encode().toList())
        assertNull(n.swipe(0, doubleArrayOf(1.0, 1.0, 1.0), create = false))  // other defaults: not used
        n.clear(); assertNull(n.swipe(0, w, create = false))
    }

    // ---- a swipe deleted with Backspace and typed by taps: evidence for the typed word wherever the trace fits it (section 13)

    private fun taught() = VbCollect.data()!!.stats.swipeSumsTotal()?.get(SwipeSums.N)?.toInt() ?: 0
    private fun withStore(block: () -> Unit) {
        VbPersonal.inlineForTest = true; VbPersonal.lockedForTest = false; VbPersonal.resetForTest(); VbPersonal.init(latinIME)
        try { block() } finally { VbPersonal.resetForTest(); VbPersonal.lockedForTest = null; VbPersonal.inlineForTest = false }
    }

    @Test fun aNameTypedInThePlaceOfItsSwipeIsLearnedFromTheSwipeToo() = withStore {
        type("hellomo x y "); setText("we ")                                 // typed only: kept once, not known yet
        assertTrue(VbPersonal.model.userF("hellomo") < 1)
        VbPersonal.model.clear()
        swipe("hellomo")                                                      // no dictionary has it: another word comes out
        assertTrue(strip.isNotEmpty() && "hellomo" !in strip, "$strip")
        backspace(); assertEquals("we ", text)
        type("hellomo x y ")
        assertEquals(1, taught())                                             // the trace teaches the shape, for a word the search could not find
        setText("we ")
        assertTrue(VbPersonal.model.userF("hellomo") >= 1, "known at once: written twice, in two ways")
    }

    @Test fun aSlipLikeStringIsNotVouchedForByASwipe() = withStore {
        swipe("hello"); backspace()
        type("helloo x y "); setText("we ")                                   // the trace fits it, but it is one letter from a common word
        assertTrue(VbPersonal.model.userF("helloo") < 1)
    }

    @Test fun anotherWordTypedInItsPlaceIsNoEvidence() {
        swipe("hello"); backspace()
        type("want x y ")
        assertEquals(0, taught()); assertTrue(LearnedCorrections.swipePairs().isEmpty())
    }

    @Test fun everyAttemptBeforeTheTypedWordCounts() {
        swipe("to"); backspace(); swipe("to"); backspace()
        type("too x y ")
        assertEquals(2, taught())
        assertEquals(2.0, LearnedCorrections.swipePairs().single().correctedTotal, 1e-6)
        assertEquals("too", LearnedCorrections.swipePairs().single().word)
    }

    @Test fun aTypedReplacementThatIsItselfChangedTeachesTheLastWord() {
        swipe("to"); backspace()
        type("want "); repeat(5) { backspace() }                              // not it either
        type("too x y ")
        assertTrue(LearnedCorrections.swipePairs().none { it.word == "want" })
    }

    @Test fun nothingOfThisInAPrivateField() = withStore {
        Keep.setPrivate(true)
        swipe("hellomo"); backspace(); type("hellomo x y ")
        Keep.setPrivate(false); setText("we ")
        assertEquals(0, taught()); assertEquals(0.0, VbPersonal.model.countOf("hellomo"), 0.0)
    }

    @Test fun theMostUsedWordsAreHintsAndAreForgottenWithTheStore() {
        VbPersonal.inlineForTest = true; VbPersonal.lockedForTest = false; VbPersonal.resetForTest(); VbPersonal.init(latinIME)
        try {
            SwipeTyping.idleMoment(); assertEquals(0, SwipeTyping.hintCountForTest())
            repeat(3) { VbPersonal.model.observe("hello", null, null, 480_000L); VbPersonal.model.observe("world", null, null, 480_000L) }
            SwipeTyping.forgetHints(); SwipeTyping.idleMoment()
            assertEquals(2, SwipeTyping.hintCountForTest())
            VbPersonal.removeWord("hello"); assertEquals(0, SwipeTyping.hintCountForTest())
            SwipeTyping.idleMoment(); assertEquals(1, SwipeTyping.hintCountForTest())
            swipe("world"); assertTrue(text.endsWith(" world "), text)
            VbPersonal.forgetAll(); assertEquals(0, SwipeTyping.hintCountForTest())
        } finally { VbPersonal.resetForTest(); VbPersonal.lockedForTest = null; VbPersonal.inlineForTest = false }
    }
}
