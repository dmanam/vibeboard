// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.learn

import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SwipeLearnerTest {
    private val d3 = doubleArrayOf(1.0, 1.33, 1.33)

    /** a swiper whose words are drawn from the logit with weights [w]; errors are noticed with probability [q] */
    private fun feed(l: SwipeLearner, w: DoubleArray, n: Int, q: Double, seed: Long, act: (List<SwipeAlt>) -> Int = { SwipeLearner.best(it, l.w0) }) {
        val r = Random(seed)
        repeat(n) {
            val alts = List(5) { SwipeAlt(-2.0 * abs(r.nextGaussian()) - 1, -6 + 1.2 * r.nextGaussian(), if (r.nextInt(3) == 0) r.nextDouble() * 2 else 0.0, -6 + 1.2 * r.nextGaussian()) }
            val g = alts.indices.maxByOrNull { SwipeLearner.score(alts[it], w) - ln(-ln(r.nextDouble())) }!!
            val a = act(alts); val noticed = a != g && r.nextDouble() < q
            l.observe(alts, if (noticed) g else a, a, noticed)
        }
    }

    @Test fun nothingMovesBeforeTheEvidence() {
        val l = SwipeLearner(d3); feed(l, doubleArrayOf(1.0, 2.4, 2.4), 100, 1.0, 1)
        assertTrue(l.isDefault()); assertFalse(l.ready())
    }

    @Test fun aUserWhoIsAtTheDefaultsStaysNearThem() {
        val l = SwipeLearner(d3); feed(l, d3, 4000, 0.9, 2)
        assertTrue(abs(l.applied[1] - 1.33) < 0.25 && abs(l.applied[2] - 1.33) < 0.35, l.applied.toList().toString())
    }

    @Test fun theWeightsMoveTowardTheUsersAndStayInTheBand() {
        val l = SwipeLearner(d3); feed(l, doubleArrayOf(1.0, 0.7, 1.33), 6000, 0.9, 3)
        assertTrue(l.applied[1] < 1.15, l.applied.toList().toString())
        val h = SwipeLearner(d3); feed(h, doubleArrayOf(1.0, 9.0, 9.0), 6000, 1.0, 4)
        for (i in 1..2) assertTrue(h.applied[i] <= d3[i] * SwipeLearner.BAND_HI + 1e-9)
        assertEquals(1.0, h.applied[0], 0.0)
    }

    @Test fun onlySwipesTheDefaultsDecidedTeach() {
        val l = SwipeLearner(d3)
        feed(l, doubleArrayOf(1.0, 0.6, 0.6), 500, 1.0, 5) { a -> (SwipeLearner.best(a, l.w0) + 1) % a.size }
        assertEquals(0.0, l.sums.nEff, 0.0); assertEquals(500L, l.skipped); assertTrue(l.isDefault())
    }

    @Test fun allOfItSurvivesEncodingAndGarbageIsRefused() {
        val w = doubleArrayOf(1.0, 0.45, 1.1, 1.2)
        val l = SwipeLearner(w); feed(l, doubleArrayOf(1.0, 0.9, 1.1, 0.8), 1500, 0.8, 6)
        val e = l.encode(); assertEquals(SwipeLearner.stored(4), e.size)
        val m = SwipeLearner(w); assertTrue(m.decode(e)); assertEquals(e.toList(), m.encode().toList())
        assertFalse(SwipeLearner(d3).decode(e)); assertFalse(SwipeLearner(w).decode(e.clone().also { it[3] = Double.NaN }))
        l.observe(listOf(SwipeAlt(-1.0, Double.NEGATIVE_INFINITY, 0.0, 0.0), SwipeAlt(-2.0, -1.0, 0.0, 0.0)), 0, 0, false)   // not a number: not learned
        assertEquals(e.toList(), l.encode().toList())
        l.clear(); assertTrue(l.isDefault()); assertEquals(0L, l.events)
    }
}
