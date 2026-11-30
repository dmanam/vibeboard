// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.decode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The context weight in an acronym-like word: [TapFieldParams.withGamma] with [AcronymLike.CONTEXT_FACTOR] keeps every other limit, and with a prior that is
 * sure of the wrong neighbor (what a language model has after "the LL") a touch near a key's middle stays on that key where the full weight takes it away.
 */
class AcronymContextTest {
    private val geo = KeyboardGeometry.standard()
    private val cands = TapField.candidates(geo)
    private val m = 'm'.code; private val n = 'n'.code

    private fun sureOf(code: Int): KeyPrior {
        val lexNext = DoubleArray(KeyPrior.CODES.size); lexNext[KeyPrior.indexOf(code)] = 1.0
        return KeyPrior.mix(lexNext, 1.0, 0.001, KeyPriorParams(), 1)
    }

    private fun field(params: TapFieldParams) = TapField(geo, cands, { null }, 0.23, sureOf(n), params)

    @Test fun withGammaChangesOnlyTheWeight() {
        for (p in listOf(TapFieldParams.free(1.2), TapFieldParams.protected(0.5), TapFieldParams.balanced(0.75), TapFieldParams.free(1.0).withTail(true).withRestLimits(true))) {
            val q = p.withGamma(p.gamma * AcronymLike.CONTEXT_FACTOR)
            assertEquals(p.gamma * AcronymLike.CONTEXT_FACTOR, q.gamma)
            assertEquals(p.capNats, q.capNats); assertEquals(p.core, q.core); assertEquals(p.reach, q.reach); assertEquals(p.spaceFloor, q.spaceFloor)
            assertEquals(p.softReach, q.softReach); assertEquals(p.taper, q.taper); assertEquals(p.digitsByTouch, q.digitsByTouch); assertEquals(p.digitLead, q.digitLead)
            assertEquals(p.restLimits, q.restLimits); assertEquals(p.tailWeight, q.tailWeight); assertEquals(p.tail, q.tail)
        }
        val p = TapFieldParams.free(1.2)
        assertTrue(p.withGamma(1.2) === p, "the same weight: the same object")
    }

    @Test fun aSurePredictionOfTheNeighborTakesTheKeyAtFullWeightButNotAtTheReducedOne() {
        val km = geo.keys.first { it.code == m }
        val full = TapFieldParams.free(1.2)
        val reduced = full.withGamma(1.2 * AcronymLike.CONTEXT_FACTOR)
        val ff = field(full); val fr = field(reduced)
        // along the row from the middle of m toward n, the first offset (in key pitches) where the key changes
        fun border(f: TapField): Double {
            var d = 0.0
            while (d <= 1.0) { if (f.decide(km.cx - d * geo.pitch, km.cy, m) != m) return d; d += 0.01 }
            return 1.01
        }
        val bf = border(ff); val br = border(fr)
        println("ACRO borders: full weight $bf pitch, reduced $br pitch")
        assertEquals(n, ff.decide(km.cx - bf * geo.pitch, km.cy, m), "the key it changes to is the predicted one")
        assertTrue(bf < 0.15, "at full weight the confident wrong prediction takes the key almost from its middle (border at $bf pitch)")
        assertTrue(br > 0.35, "at the reduced weight the key keeps most of its cell (border at $br pitch)")
        assertEquals(m, fr.decide(km.cx, km.cy, m)); assertEquals(m, fr.decide(km.cx - 0.25 * geo.pitch, km.cy, m))
        assertNotEquals(m, ff.decide(km.cx - 0.5 * geo.pitch, km.cy, m))
    }
}
