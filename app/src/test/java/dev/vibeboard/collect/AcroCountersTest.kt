// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.typing.AcroWord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The counters of "Trust taps more in acronyms" for one labeled tap, and the sampled row's kt_acro. Synthetic taps: the tap's own key is what was decided; acroAlt
 * is the key the other rule (the full weight while the setting is on, the reduced one while it is off) would have decided.
 */
class AcroCountersTest {
    private val l = 'l'.code; private val n = 'n'.code; private val m = 'm'.code
    private fun tap(code: Int, info: Int, alt: Int = Tap.NO_CODE) = TestKb.tap(code, 1000L, 0f, 0f).also { it.acroInfo = info; it.acroAlt = alt }
    private fun counts(t: Tap, target: Int): Map<String, Int> { val m = HashMap<String, Int>(); AcroWord.onLabel(t, target) { m.merge(it, 1, Int::plus) }; return m }

    @Test fun anOrdinaryTapCountsNothing() { assertTrue(counts(tap(l, 0), l).isEmpty()) }

    @Test fun anAcronymLikeTapThatBothRulesDecideTheSameIsCountedAsATap() {
        val c = counts(tap(l, 2 or 4), l)   // kind capitals, the reduced weight decided
        assertEquals(mapOf("acro.taps" to 1, "acro.taps.capitals" to 1), c)
        assertEquals(mapOf("acro.taps" to 1, "acro.taps.caps_lock" to 1, "acro.taps.wrong" to 1), counts(tap(l, 1 or 4), n))
    }

    @Test fun settingOnTheReducedKeyDecidedAndTheLabelSaysWhichRuleWasRight() {
        // decided l (reduced), the full weight would have decided n
        assertEquals(1, counts(tap(l, 2 or 4 or 8, n), l)["acro.differs.on.reduced_right"])
        assertEquals(1, counts(tap(l, 2 or 4 or 8, n), n)["acro.differs.on.full_right"])
        assertEquals(1, counts(tap(l, 2 or 4 or 8, n), m)["acro.differs.on.neither"])
        assertEquals(1, counts(tap(l, 2 or 4 or 8, n), m)["acro.differs.on.n"])
    }

    @Test fun settingOffTheFullKeyDecidedAndTheShadowCountsTheReducedOne() {
        // decided n (full), the reduced weight would have decided l
        val c = counts(tap(n, 2 or 8, l), l)
        assertEquals(1, c["acro.differs.off.n"]); assertEquals(1, c["acro.differs.off.reduced_right"])
        assertEquals(1, c["acro.taps.wrong"], "the full weight's key was wrong")
        assertEquals(1, counts(tap(n, 2 or 8, l), n)["acro.differs.off.full_right"])
    }

    @Test fun theSampledRowCarriesTheKindTheDecisionAndTheDifference() {
        assertEquals("kt_acro", TapTerms.FIELDS.last())
        val t = tap(l, 2 or 4 or 8, n)
        assertEquals(2 or 4 or 8, TapTerms.of(t, l).v[TapTerms.FIELDS.indexOf("kt_acro")])
        assertEquals(0, TapTerms.of(tap(l, 0), l).v[TapTerms.FIELDS.indexOf("kt_acro")])
        assertEquals(-1, TapTerms.NONE.v[TapTerms.FIELDS.indexOf("kt_acro")], "rows of earlier documents")
    }
}
