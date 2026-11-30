// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The learned-capitals side of "Trust taps more in acronyms": the start of a learned all-capitals word, and what counts as a learned all-capitals replacement. Synthetic words. */
class AcroLearnedPrefixTest {
    @BeforeTest @AfterTest fun clean() { LearnedCapitals.model.clear() }

    @Test fun theStartOfALearnedAllCapitalsWordIsFoundAndNothingElse() {
        repeat(3) { LearnedCapitals.model.observe("zqx", "ZQX", true); LearnedCapitals.model.observe("kitty", "Kitty", true) }
        val m = LearnedCapitals.model
        assertTrue(m.hasAllCapsStartingWith("zq"))
        assertTrue(m.hasAllCapsStartingWith("z"))
        assertFalse(m.hasAllCapsStartingWith("zqx"), "the word itself: nothing is left to type")
        assertFalse(m.hasAllCapsStartingWith("kit"), "a learned name is not an acronym")
        assertFalse(m.hasAllCapsStartingWith("ab")); assertFalse(m.hasAllCapsStartingWith(""))
        assertTrue(LearnedCapitals.isAllCapsLearned("zqx")); assertTrue(LearnedCapitals.isAllCapsLearned("ZQX"))
        assertFalse(LearnedCapitals.isAllCapsLearned("kitty")); assertFalse(LearnedCapitals.isAllCapsLearned("z"))
    }

    @Test fun aWordTheUserAlsoTypesInLowerCaseIsNotApplied() {
        repeat(3) { LearnedCapitals.model.observe("zqx", "ZQX", true) }
        repeat(2) { LearnedCapitals.model.observe("zqx", "", true) }   // typed in lower case twice: offered, not applied
        assertFalse(LearnedCapitals.model.hasAllCapsStartingWith("zq"))
        assertFalse(LearnedCapitals.isAllCapsLearned("zqx"))
        assertEquals(null, LearnedCapitals.model.learnedForm("zqx"))
    }
}
