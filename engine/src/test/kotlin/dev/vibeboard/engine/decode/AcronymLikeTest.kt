// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.decode

import dev.vibeboard.engine.decode.AcronymLike.Kind
import dev.vibeboard.engine.decode.AcronymLike.Shift
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Trust taps more in acronyms": when a word is acronym-like (the detection rule), what the context factor is, and the decoder's rule for replacing such a word.
 * Synthetic letters only.
 */
class AcronymLikeTest {
    private fun at(prefix: String, tap: Shift, firstAuto: Boolean = false, forced: Boolean = false, learned: Boolean = false) =
        AcronymLike.atTap(prefix, firstAuto, forced, tap, learned)

    @Test fun capsLockIsAcronymLikeFromTheFirstLetter() {
        assertEquals(Kind.CAPS_LOCK, at("", Shift.LOCKED))
        assertEquals(Kind.CAPS_LOCK, at("LL", Shift.LOCKED))
    }

    @Test fun shiftPerLetterIsAcronymLikeFromTheSecondCapital() {
        // "the LLM": Shift for each letter, in the middle of a sentence
        assertEquals(Kind.NONE, at("", Shift.MANUAL), "the first capital alone says nothing (a name's initial, I)")
        assertEquals(Kind.CAPITALS, at("L", Shift.MANUAL), "the second Shift in the word")
        assertEquals(Kind.CAPITALS, at("LL", Shift.MANUAL))
        // the third letter typed without Shift (Shift is not needed again with Caps Lock off? no: a lower-case tap after two capitals is still decided as acronym-like)
        assertEquals(Kind.CAPITALS, at("LL", Shift.NONE))
    }

    @Test fun theAutomaticCapitalAtASentenceStartDoesNotCount() {
        assertEquals(Kind.NONE, at("", Shift.AUTO, firstAuto = true))
        assertEquals(Kind.NONE, at("L", Shift.NONE, firstAuto = true), "Lm: the L was the keyboard's")
        assertEquals(Kind.NONE, at("L", Shift.MANUAL, firstAuto = true), "the first manual capital alone")
        assertEquals(Kind.CAPITALS, at("LL", Shift.MANUAL, firstAuto = true), "two manual capitals after the automatic one")
        assertEquals(Kind.NONE, at("Th", Shift.NONE, firstAuto = true), "an ordinary sentence start")
    }

    @Test fun aFieldThatForcesCapitalsIsNotTheUsersChoice() {
        assertEquals(Kind.NONE, at("LLM", Shift.NONE, forced = true))
        assertEquals(Kind.NONE, at("", Shift.LOCKED, forced = true))
    }

    @Test fun theLowerCaseSAfterCapitalsIsAcronymLike() {
        assertEquals(Kind.CAPITALS, at("GPU", Shift.NONE), "the s of GPUs is decided as acronym-like")
        assertEquals(Kind.CAPITALS, at("GPUs", Shift.NONE), "and the tap after the plural s")
        assertTrue(AcronymLike.typedWord("GPUs", firstAuto = false, forced = false))
        assertTrue(AcronymLike.typedWord("GPU", false, false))
    }

    @Test fun singleCapitalsAndMixedCaseNamesAreNotAcronyms() {
        assertEquals(Kind.NONE, at("", Shift.MANUAL), "I, the initial of a name")
        assertEquals(Kind.NONE, at("I", Shift.NONE), "I")
        assertEquals(Kind.NONE, at("M", Shift.NONE), "Mark")
        assertEquals(Kind.NONE, at("Ma", Shift.NONE), "Mark")
        assertEquals(Kind.NONE, at("i", Shift.MANUAL), "iPhone: one capital")
        assertEquals(Kind.NONE, at("iP", Shift.NONE), "iPhone")
        assertEquals(Kind.NONE, at("iPh", Shift.NONE), "iPhone")
        assertEquals(Kind.NONE, at("Mc", Shift.MANUAL), "McDonald: the lower-case c between the capitals")
        assertEquals(Kind.NONE, at("McD", Shift.NONE), "McDonald")
        assertEquals(Kind.NONE, at("hello", Shift.NONE))
        assertFalse(AcronymLike.typedWord("iPhone", false, false))
        assertFalse(AcronymLike.typedWord("Mark", false, false))
        assertFalse(AcronymLike.typedWord("I", false, false))
        assertFalse(AcronymLike.typedWord("Hello", true, false))
        assertFalse(AcronymLike.typedWord("McDonald", false, false))
    }

    @Test fun anAcronymTypedAfterAnAutomaticCapital() {
        assertTrue(AcronymLike.typedWord("LLM", firstAuto = true, forced = false), "L (automatic), L, M with Shift")
        assertFalse(AcronymLike.typedWord("Lm", firstAuto = true, forced = false))
        assertTrue(AcronymLike.typedWord("NASA", false, false))
        assertFalse(AcronymLike.typedWord("LLM", firstAuto = true, forced = true))
    }

    @Test fun aLearnedAllCapitalsPrefixIsAcronymLikeFromTwoLetters() {
        assertEquals(Kind.LEARNED, at("gp", Shift.NONE, learned = true))
        assertEquals(Kind.NONE, at("g", Shift.NONE, learned = true), "one letter: every word with that first letter")
        assertEquals(Kind.NONE, at("gp", Shift.NONE, learned = false))
        assertEquals(Kind.CAPITALS, at("GP", Shift.MANUAL, learned = true), "the capitals say it before the learned word does")
    }

    @Test fun anApostropheOrADigitEndsTheDetection() {
        assertEquals(Kind.NONE, at("GPU'", Shift.NONE))
        assertEquals(Kind.NONE, at("G5", Shift.MANUAL))
    }

    @Test fun theDecoderMayReplaceOnlyForALearnedAllCapitalsWordOrAFarTypedString() {
        assertTrue(AcronymLike.mayReplace(true, 5.0, 3), "the replacement is a learned all-capitals word")
        assertFalse(AcronymLike.mayReplace(false, 5.0, 3), "typed string explained by the touches: leave it")
        assertFalse(AcronymLike.mayReplace(false, -5.9, 3), "just inside the limit (-2 nats per letter = -6)")
        assertTrue(AcronymLike.mayReplace(false, -6.1, 3), "on average a tap at the edge of its key")
        assertFalse(AcronymLike.mayReplace(false, Double.NaN, 3), "no touch evidence: not far")
        assertFalse(AcronymLike.mayReplace(false, -100.0, 0))
    }

    @Test fun theFactorIsSmallButNotZero() {
        assertTrue(AcronymLike.CONTEXT_FACTOR in 0.1..0.3)
    }
}
