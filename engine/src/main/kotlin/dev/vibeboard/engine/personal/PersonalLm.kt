// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.personal

import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.UserWords
import kotlin.math.roundToInt

/** The personal weights of one list of candidates. [bg] is the background after raising the store's own words outside the lexicon to their user-word level. */
class PersonalWeights(val lnW: DoubleArray, val contributed: BooleanArray, val bg: DoubleArray) {
    /** the log value of a weight: 0 when no entry contributed, else the capped weight rounded to the nearest of 1/2, 1, 2, 4, ... as round(log2) + 10 (1..17) */
    fun logCode(i: Int): Int = if (i !in lnW.indices || !contributed[i]) 0 else (lnW[i] / Math.log(2.0)).roundToInt().coerceIn(-9, 7) + 10
}

object PersonalWeigher {
    /**
     * Weights of [cands] (folded) after [context] from [model]: [bgLp] the background's ln P(candidate | context), [uniLp] its ln unigram probability.
     * A word of the store that [lexicon] lacks is given at least the probability a user-dictionary word of its frequency has ([UserWords.lpOf]), in
     * both, so that the store's own words (names, slang) are not buried by the background's unknown-word mass. Null when the store is empty or busy.
     */
    fun weigh(model: PersonalModel, context: List<String>, cands: List<String>, bgLp: DoubleArray, uniLp: DoubleArray, lexicon: Lexicon?): PersonalWeights? {
        val bg = bgLp.copyOf(); val uni = uniLp.copyOf()
        if (lexicon != null) for (i in cands.indices) {
            if (lexicon.indexOf(cands[i]) >= 0) continue
            val f = model.userF(cands[i])
            if (f < 1) continue
            val fl = UserWords.lpOf(lexicon, f)
            if (fl > bg[i]) bg[i] = fl
            if (fl > uni[i]) uni[i] = fl
        }
        val contributed = BooleanArray(cands.size)
        val lw = model.lnWeights(context, cands, bg, uni, contributed) ?: return null
        return PersonalWeights(lw, contributed, bg)
    }
}

/**
 * A language model with the personal weight on top of [base]: ln P_base + ln w (see [PersonalModel.lnWeights]), normalized over the candidates of each call.
 * [unigram] gives the background's ln unigram probability of a candidate; [source] the store to use now (null: switched off, locked, not loaded: [base]
 * unchanged). Single-threaded use per instance like any [LanguageModel]; [last] keeps the weights of the latest call for the log.
 */
class PersonalLm(val base: LanguageModel, private val unigram: (String) -> Double, private val lexicon: Lexicon?, private val source: () -> PersonalModel?) : LanguageModel {
    override val name: String get() = base.name + "+personal"
    var lastCands: List<String> = emptyList(); private set
    var last: PersonalWeights? = null; private set
    /** the background's scores ([base]) of the latest [score] call, before the personal weight (the decoder's Hypothesis.lmBase) */
    var lastBase: DoubleArray? = null; private set

    /** before a new decision: forget the weights of the previous one */
    fun startDecision() { last = null; lastCands = emptyList() }

    override fun score(context: List<String>, candidates: List<String>): DoubleArray {
        val s = base.score(context, candidates)
        lastBase = s.copyOf()
        // the log reads the call that scored the decoder's candidates; the one-word calls of hidden-space halves do not replace it
        val keep = candidates.size > 1 || last == null
        if (keep) { lastCands = candidates; last = null }
        val m = source() ?: return s
        val w = PersonalWeigher.weigh(m, context, candidates, s, DoubleArray(candidates.size) { unigram(candidates[it]) }, lexicon) ?: return s
        if (keep) last = w
        return DoubleArray(s.size) { w.bg[it] + w.lnW[it] }
    }

    /** the log code ([PersonalWeights.logCode]) of [word] in the latest call; 0 if it was not scored or nothing contributed */
    fun logCodeOf(word: String): Int { val w = last ?: return 0; return w.logCode(lastCands.indexOf(word)) }

    /** the words the user continued [context] with most (the store's [PersonalModel.continuations]; none with the store off): for the key prior */
    fun continuations(context: List<String>, n: Int, knownOnly: Boolean = false): List<String> = source()?.continuations(context, n, knownOnly) ?: emptyList()

    /** [score] without touching what the log reads ([last]): for the key prior, which asks between decisions */
    fun scoreQuiet(context: List<String>, candidates: List<String>): DoubleArray {
        val s = base.score(context, candidates)
        val m = source() ?: return s
        val w = PersonalWeigher.weigh(m, context, candidates, s, DoubleArray(candidates.size) { unigram(candidates[it]) }, lexicon) ?: return s
        return DoubleArray(s.size) { w.bg[it] + w.lnW[it] }
    }
}
