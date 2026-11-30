// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class SwipeMixTest {
    private fun c(w: String, shape: Double, lm: Double) = SwipeCandidate(w, shape, lm, lm + 0.5 * shape)

    @Test fun modelReordersByTheMixture() {
        // the decoder prefers "if" (shape + 2 lm: -3 - 8 = -11 against -2 - 12 = -14); the model prefers "of" strongly enough to turn it
        val cands = listOf(c("if", -3.0, -4.0), c("of", -2.0, -6.0), c("or", -9.0, -5.0))
        val r = SwipeMix.rerank(cands, doubleArrayOf(-8.0, -2.0, -6.0), ngramWeight = 1.0, modelWeight = 1.0)!!
        assertEquals(listOf("of", "if", "or"), r.map { it.word })
        // weight 0 on the model and 2 on the n-gram: the decoder's own order
        assertEquals(listOf("if", "of", "or"), SwipeMix.rerank(cands, doubleArrayOf(-8.0, -2.0, -6.0), 2.0, 0.0)!!.map { it.word })
    }

    @Test fun anUnscorableCandidateOrAWrongCountKeepsTheDecodersOrder() {
        val cands = listOf(c("a", -1.0, -1.0), c("b", -1.0, -2.0))
        assertNull(SwipeMix.rerank(cands, doubleArrayOf(-1.0, Double.NEGATIVE_INFINITY)))
        assertNull(SwipeMix.rerank(cands, doubleArrayOf(-1.0)))
        assertNull(SwipeMix.rerank(emptyList(), DoubleArray(0)))
    }

    @Test fun whatTheUsersOwnWordsAddHasItsOwnWeight() {
        // same shape and background; the second word's score carries 4 nats from the user's own words
        val cands = listOf(c("to", -1.0, -3.0), SwipeCandidate("too", -1.0, -1.0, -1.75, logLmBase = -5.0))
        assertEquals(-1.0 + 0.3 * -5.0 + 0.5 * 4.0 + 1.0 * -2.0, SwipeMix.score(cands[1], -2.0, 0.3, 1.0, 0.5), 1e-12)
        assertEquals("too", SwipeMix.rerank(cands, doubleArrayOf(-2.0, -2.0), 0.3, 1.0, 0.5)!![0].word)
        assertEquals("to", SwipeMix.rerank(cands, doubleArrayOf(-2.0, -2.0), 0.3, 1.0, 0.0)!![0].word)
        // without a user part the score is the old one, whatever the weight
        assertEquals(SwipeMix.score(cands[0], -2.0, 0.3, 1.0, 0.0), SwipeMix.score(cands[0], -2.0, 0.3, 1.0, 0.9), 0.0)
    }

    @Test fun tiesKeepTheDecodersOrder() {
        val cands = listOf(c("x", -1.0, -1.0), c("y", -1.0, -1.0))
        assertEquals(listOf("x", "y"), SwipeMix.rerank(cands, doubleArrayOf(-3.0, -3.0))!!.map { it.word })
    }

    private val geo = KeyboardGeometry.standard()
    private fun trace(vararg p: Pair<Int, Int>) = SwipeTrace(IntArray(p.size) { p[it].first }, IntArray(p.size) { p[it].second }, IntArray(p.size) { it * 16 })

    @Test fun theTailOnTheSpaceBarIsCut() {
        // l (row 3, x 864) -> i -> k -> e, then down on to the space bar (y 657, x 540)
        val t = trace(864 to 372, 810 to 229, 810 to 372, 270 to 229, 400 to 500, 500 to 650, 540 to 660)
        assertTrue(SwipeEnds.endsOnSpace(t, geo))
        val r = SwipeEnds.trimSpace(t, geo)!!
        assertEquals(5, r.size)
        assertEquals(400, r.xs.last()); assertEquals(500, r.ys.last())
        assertEquals(t.times[4], r.times.last())
    }

    @Test fun aTraceThatDoesNotEndOnTheSpaceBarIsUntouchedEvenIfItCrossesIt() {
        val t = trace(300 to 372, 540 to 650, 700 to 372, 800 to 229)
        assertFalse(SwipeEnds.endsOnSpace(t, geo))
        assertSame(t, SwipeEnds.trimSpace(t, geo))
    }

    @Test fun nothingLeftGivesNull() {
        assertNull(SwipeEnds.trimSpace(trace(300 to 372, 540 to 650, 560 to 660), geo))
        assertNull(SwipeEnds.trimSpace(trace(500 to 650, 540 to 660), geo))
    }

    @Test fun theWayDownToTheBarIsCutBackToTheLastLetter() {
        // l, i, k, e, then straight down from e (270, 229) on to the space bar
        val t = trace(972 to 372, 810 to 229, 864 to 372, 270 to 229, 300 to 320, 330 to 410, 360 to 500, 390 to 590, 400 to 640)
        val r = SwipeEnds.trimRunOn(t, geo)!!
        assertEquals(4, r.size)
        assertEquals(270, r.xs.last()); assertEquals(229, r.ys.last())
        // a trace that does not end on the bar is untouched
        val u = trace(972 to 372, 810 to 229, 864 to 372, 270 to 229)
        assertSame(u, SwipeEnds.trimRunOn(u, geo))
        // the last letter in the bottom row, then a turn down to the bar: the cut stops at the turn
        val v = trace(756 to 229, 864 to 514, 700 to 600, 650 to 650)
        assertEquals(2, SwipeEnds.trimRunOn(v, geo)!!.size)
    }

    @Test fun aBottomRowOvershootThatGrazesTheBarIsNotARunOn() {
        // i, then down to n (756, 514) and a little beyond, into the top of the bar (top edge 586): untouched
        val t = trace(810 to 229, 790 to 372, 757 to 514, 757 to 588, 755 to 601)
        assertFalse(SwipeEnds.endsOnSpace(t, geo))
        assertSame(t, SwipeEnds.trimSpace(t, geo)); assertSame(t, SwipeEnds.trimRunOn(t, geo))
    }

    @Test fun theCommaAndPeriodAreNotTheSpaceBar() {
        // ends on the period key (x 891, row 4): kept as it is
        val t = trace(300 to 372, 700 to 400, 891 to 657)
        assertSame(t, SwipeEnds.trimSpace(t, geo))
    }
}
