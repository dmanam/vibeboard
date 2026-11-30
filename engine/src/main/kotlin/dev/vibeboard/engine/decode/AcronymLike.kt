// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.decode

/**
 * "Trust taps more in acronyms" (setting `vb_acronym_trust`, on by default; docs/engine-decoder.md section 125).
 *
 * The letters of an acronym or initialism (LLM, GPU, NASA) are nearly unpredictable to a language model trained on running text: its next-letter table is
 * confident there, and wrong. This object decides, from what the user typed, whether the word being typed is "acronym-like", and what then changes:
 * the key decision's context weight is multiplied by [CONTEXT_FACTOR], and the word decoder and the inherited autocorrection leave the typed word alone
 * ([mayReplace]). Pure functions on text and numbers (no Android types), so that the rule is tested in this module.
 *
 * A word is acronym-like at a tap when
 *  1. Caps Lock is on ([Shift.LOCKED]; a field that forces capitals is not the user's choice and never counts), or
 *  2. at least [MIN_CAPITALS] letters of the word, the tap included, were typed as capitals with Shift (manual Shift or Caps Lock). The automatic capital at a
 *     sentence start does not count; a single capital (I, a name's initial) never does; and the letters typed so far must be capitals, optionally followed by
 *     one lower-case "s" (the plural: "GPUs"). A lower-case letter right after capitals ("GPUs", the s) is therefore still decided as acronym-like, and so
 *     is the tap after it; a word with another lower-case letter inside ("McDonald", "iPhone", "JavaScript") is not, from that letter on, or
 *  3. the typed prefix (case ignored, at least [MIN_LEARNED_PREFIX] letters) is the start of a learned all-capitals word of the learned-capitals store
 *     (a word that is still to be completed: a prefix shorter than the learned word).
 */
object AcronymLike {
    /** the factor of the key decision's context weight in an acronym-like word (see docs section 125 for the choice) */
    const val CONTEXT_FACTOR = 0.25
    /** capitals typed with Shift that make a word acronym-like (the tap's own capital counts) */
    const val MIN_CAPITALS = 2
    /** letters of a typed prefix before a learned all-capitals word's start counts */
    const val MIN_LEARNED_PREFIX = 2
    /**
     * "Far from any key-plausible reading" (the decoder rule): the typed string's touch log likelihood (nats, [Hypothesis.touchLogLik]) is below this many nats
     * per letter, i.e. on average a tap lands at about the edge of its key's cell (the density at the center is about +1.1 nats per tap for the generic touch
     * width 0.23 key pitches; -2.0 is a distance of 0.57 pitch from the center)
     */
    const val FAR_NATS_PER_LETTER = -2.0

    /** the shift state the keyboard shows at a tap */
    enum class Shift { NONE, AUTO, MANUAL, LOCKED }

    /** why a word is acronym-like (the numbers are the counter suffixes' order) */
    enum class Kind { NONE, CAPS_LOCK, CAPITALS, LEARNED }

    private fun isLetterOnly(s: String): Boolean = s.all { it.isLetter() }

    /**
     * The capitals of [prefix] (the letters typed so far) that count: all its capital letters, minus the first one when the keyboard put it there ([firstAuto]:
     * automatic capitalization at a sentence start or a field that forces capitals).
     */
    fun capitals(prefix: String, firstAuto: Boolean): Int {
        var n = 0
        for (c in prefix) if (c.isUpperCase()) n++
        if (firstAuto && prefix.isNotEmpty() && prefix[0].isUpperCase()) n--
        return n
    }

    /** the typed letters are capitals, optionally followed by one lower-case "s" ("GPU", "GPUs"; not "McD", "Gpu") */
    fun shapeOk(prefix: String): Boolean {
        if (prefix.isEmpty()) return true
        val body = if (prefix.length >= 2 && prefix.last() == 's' && prefix[prefix.length - 2].isUpperCase()) prefix.dropLast(1) else prefix
        return body.all { it.isUpperCase() }
    }

    /**
     * The state at a tap: [prefix] the letters of the word typed so far (as typed, case kept; "" at a word start), [firstAuto] its first letter was
     * capitalized by the keyboard (sentence start) or the field asks for capitals ([forced]: then nothing in the word counts), [tap] the shift state at this
     * tap, [learnedPrefix] the typed prefix starts a learned all-capitals word.
     */
    fun atTap(prefix: String, firstAuto: Boolean, forced: Boolean, tap: Shift, learnedPrefix: Boolean): Kind {
        if (forced) return Kind.NONE
        if (tap == Shift.LOCKED) return Kind.CAPS_LOCK
        if (prefix.isNotEmpty() && !isLetterOnly(prefix)) return Kind.NONE
        val n = capitals(prefix, firstAuto) + (if (tap == Shift.MANUAL) 1 else 0)
        if (n >= MIN_CAPITALS && shapeOk(prefix)) return Kind.CAPITALS
        if (learnedPrefix && prefix.length >= MIN_LEARNED_PREFIX) return Kind.LEARNED
        return Kind.NONE
    }

    /**
     * Whether a finished (or so far typed) word is acronym-like by what the user typed: at least [MIN_CAPITALS] counted capitals in the right shape, or Caps Lock
     * for a word of at least two letters, all capitals. For the decoder's and the autocorrection's rule at the Space ([mayReplace]). The learned prefix is not
     * used there: an ordinary word that starts like a learned acronym must stay correctable.
     */
    fun typedWord(typed: String, firstAuto: Boolean, forced: Boolean): Boolean =
        !forced && isLetterOnly(typed) && capitals(typed, firstAuto) >= MIN_CAPITALS && shapeOk(typed)

    /**
     * The decoder's rule for an acronym-like typed word: a replacement is allowed only when it is itself a learned all-capitals word ([replacementLearnedCaps]),
     * or the typed string is far from any key-plausible reading ([typedTouchLogLik] below [FAR_NATS_PER_LETTER] x its letters). NaN touch log likelihood: not far.
     */
    fun mayReplace(replacementLearnedCaps: Boolean, typedTouchLogLik: Double, letters: Int): Boolean =
        replacementLearnedCaps || (!typedTouchLogLik.isNaN() && letters > 0 && typedTouchLogLik < FAR_NATS_PER_LETTER * letters)
}
