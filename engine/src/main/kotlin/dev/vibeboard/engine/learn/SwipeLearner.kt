// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.learn

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** One candidate of a swipe as the learner sees it: shape log-likelihood, the background's score, the user's own words' part, the model's score (0 without a model). */
class SwipeAlt(val shape: Double, val base: Double, val user: Double, val model: Double)

/**
 * The learner of the swipe ranking's weights (docs/engine-swipe.md, section 12.4): how much the n-gram, the user's own words and, with a model ([w0] has four
 * numbers; three without one), the model weigh against a swipe's shape at weight 1. It is the tapped words' learner ([WordLearner]) without a typed string and its margins:
 *  - a conditional logit over the candidates of a swipe ([LogitSums]), learned only from swipes that the DEFAULT weights decided, so that it never trains on its own decisions;
 *  - two label models for the unknown share of errors that get noticed (a noticed error weighs 1 or [WordLearner.R_HIGH], a kept word 1); a weight moves only to the
 *    value of the two nearer its default, and not at all when they disagree about the side;
 *  - shrunk to the defaults by [PRIOR_EVENTS], kept inside a band, moved by at most [STEP] every [REFRESH] swipes, and only after [MIN_EVENTS] swipes with [MIN_SIGNALS] noticed errors. With a
 *    model the tapped words' caution ([WordLearner.PRIOR_EVENTS], [WordLearner.MIN_SIGNALS]), a narrower band and smaller steps: there the simulation found nothing to gain (section 12.4);
 *  - back to the defaults (and forgotten) when, on swipes where the two differ, the learned choice was flagged clearly more often than the default one.
 */
class SwipeLearner(val w0: DoubleArray) {
    val k = w0.size
    val sums = LogitSums(k)
    val sumsHigh = LogitSums(k)
    var theta = w0.copyOf(); private set
    var thetaHigh = w0.copyOf(); private set
    /** what a live ranking uses (shape weight 1) */
    var applied = w0.copyOf(); private set
    var events = 0L; private set
    var skipped = 0L; private set
    var signals = 0.0; private set
    var fallbacks = 0L; private set
    /** swipes whose first word the applied weights would change, and whose side the final word took (learned, default) */
    var changed = 0L; private set
    var changedLearned = 0L; private set
    var changedDefault = 0L; private set
    private var monDefaultN = 0.0; private var monDefaultErr = 0.0; private var monLearnedN = 0.0; private var monLearnedErr = 0.0
    private val withModel = k == 4
    private val lo = DoubleArray(k) { w0[it] * (if (withModel) BAND_LO_MODEL else BAND_LO) }
    private val hi = DoubleArray(k) { w0[it] * (if (withModel) BAND_HI_MODEL else BAND_HI) }
    private val priorEvents = if (withModel) WordLearner.PRIOR_EVENTS else PRIOR_EVENTS
    private val minSignals = if (withModel) WordLearner.MIN_SIGNALS else MIN_SIGNALS
    private val step = if (withModel) STEP_MODEL else STEP

    init { require(k == 3 || k == 4) }

    fun isDefault() = applied.contentEquals(w0)
    fun ready() = sums.nEff >= MIN_EVENTS && signals >= minSignals

    private fun goal(i: Int): Double {
        val a = (theta[i] / theta[0]).coerceIn(lo[i], hi[i]); val b = (thetaHigh[i] / thetaHigh[0]).coerceIn(lo[i], hi[i])
        val l = min(a, b); val h = max(a, b)
        return if (w0[i] in l..h) w0[i] else if (l > w0[i]) l else h
    }
    /** what the evidence supports before the rate limit and the evidence threshold */
    fun estimate(): DoubleArray = DoubleArray(k) { if (it == 0) 1.0 else goal(it) }

    private fun row(a: SwipeAlt) = if (k == 4) doubleArrayOf(a.shape, a.base, a.user, a.model) else doubleArrayOf(a.shape, a.base, a.user)

    /**
     * One swipe whose fate is known: [alts] its candidates, [y] the index of the word that finally stood, [acting] of the word that was committed, [noticed] the user changed it.
     */
    fun observe(alts: List<SwipeAlt>, y: Int, acting: Int, noticed: Boolean) {
        if (alts.size < 2 || y !in alts.indices || acting !in alts.indices || alts.any { a -> row(a).any { !it.isFinite() } }) return
        events++
        val d = best(alts, w0); val a = best(alts, applied)
        if (a != d) { changed++; if (y == a) changedLearned++ else if (y == d) changedDefault++ }
        val err = if (noticed && y != acting) 1.0 else 0.0
        if (a != d) {
            if (acting == d) { monDefaultN = monDefaultN * MON_DECAY + 1; monDefaultErr = monDefaultErr * MON_DECAY + err }
            else if (acting == a) { monLearnedN = monLearnedN * MON_DECAY + 1; monLearnedErr = monLearnedErr * MON_DECAY + err }
        }
        if (acting != d) skipped++
        else {
            val z = Array(alts.size) { row(alts[it]) }
            sums.add(z, y, 1.0, theta, HALF_LIFE)
            sumsHigh.add(z, y, if (err > 0) WordLearner.R_HIGH else 1.0, thetaHigh, HALF_LIFE)
            if (err > 0) signals = signals * 0.5.pow(1.0 / HALF_LIFE) + 1.0
        }
        if (events % REFRESH == 0L) refresh()
    }

    private fun prior() = DoubleArray(k) { priorEvents * FISHER * (if (it == 0) 0.01 else 1.0) }

    private fun refresh() {
        if (sums.nEff <= 0.0) return
        theta = sums.solve(prior(), w0, theta)
        thetaHigh = sumsHigh.solve(prior(), w0, thetaHigh)
        if (monLearnedN >= WordLearner.MON_MIN && monDefaultN >= WordLearner.MON_MIN) {
            val pl = monLearnedErr / monLearnedN; val pd = monDefaultErr / monDefaultN
            if (pl - pd > 2.0 * sqrt(pl * (1 - pl) / monLearnedN + pd * (1 - pd) / monDefaultN + 1e-9)) { val f = fallbacks; clear(); fallbacks = f + 1; return }
        }
        val g = if (ready()) estimate() else w0
        applied = DoubleArray(k) { if (it == 0) 1.0 else applied[it] + (g[it] - applied[it]).coerceIn(-step, step) }
    }

    fun clear() {
        sums.clear(); sumsHigh.clear(); theta = w0.copyOf(); thetaHigh = w0.copyOf(); applied = w0.copyOf()
        events = 0; skipped = 0; signals = 0.0; fallbacks = 0; changed = 0; changedLearned = 0; changedDefault = 0
        monDefaultN = 0.0; monDefaultErr = 0.0; monLearnedN = 0.0; monLearnedErr = 0.0
    }

    /** an older copy with the same defaults is added */
    fun addOlder(o: SwipeLearner) {
        if (!o.w0.contentEquals(w0)) return
        for ((s, t) in listOf(sums to o.sums, sumsHigh to o.sumsHigh)) { for (j in s.h.indices) s.h[j] += t.h[j]; for (j in s.b.indices) s.b[j] += t.b[j]; s.nEff += t.nEff }
        signals += o.signals; events += o.events; skipped += o.skipped
    }

    fun encode(): DoubleArray = ArrayList<Double>(stored(k)).apply {
        for (s in listOf(sums, sumsHigh)) { addAll(s.h.toList()); addAll(s.b.toList()); add(s.nEff) }
        addAll(theta.toList()); addAll(thetaHigh.toList()); addAll(applied.toList())
        addAll(listOf(signals, events.toDouble(), skipped.toDouble(), fallbacks.toDouble(), changed.toDouble(), changedLearned.toDouble(), changedDefault.toDouble(), monDefaultN, monDefaultErr, monLearnedN, monLearnedErr))
    }.toDoubleArray()

    fun decode(a: DoubleArray): Boolean {
        if (a.size != stored(k) || a.any { !it.isFinite() }) return false
        var i = 0
        for (s in listOf(sums, sumsHigh)) { for (j in s.h.indices) s.h[j] = a[i++]; for (j in s.b.indices) s.b[j] = a[i++]; s.nEff = a[i++] }
        theta = DoubleArray(k) { a[i++] }; thetaHigh = DoubleArray(k) { a[i++] }
        applied = DoubleArray(k) { val v = a[i++]; if (it == 0) 1.0 else v.coerceIn(lo[it], hi[it]) }
        signals = a[i++]; events = a[i++].toLong(); skipped = a[i++].toLong(); fallbacks = a[i++].toLong(); changed = a[i++].toLong(); changedLearned = a[i++].toLong(); changedDefault = a[i++].toLong()
        monDefaultN = a[i++]; monDefaultErr = a[i++]; monLearnedN = a[i++]; monLearnedErr = a[i]
        return theta[0] > 0 && thetaHigh[0] > 0
    }

    companion object {
        /** the candidates a swipe is judged by (the decoder's best, as the model sees them) */
        const val CANDS = 5
        const val HALF_LIFE = 10_000.0
        /** pseudo-swipes of the defaults, and the information about a weight one swipe is taken to hold (a round value; the simulation is flat from a quarter to four times the product) */
        const val PRIOR_EVENTS = 400.0
        const val FISHER = 0.5
        const val MIN_EVENTS = 150.0
        const val MIN_SIGNALS = 30.0
        const val REFRESH = 50L
        const val STEP = 0.05
        const val BAND_LO = 0.4
        const val BAND_HI = 2.0
        const val BAND_LO_MODEL = 0.7
        const val BAND_HI_MODEL = 1.4
        const val STEP_MODEL = 0.01
        const val MON_DECAY = 1.0 - 1.0 / 400.0
        /** numbers kept per learner of [k] weights */
        fun stored(k: Int) = 2 * (k * k + k + 1) + 3 * k + 11

        fun score(a: SwipeAlt, w: DoubleArray): Double = a.shape + w[1] * a.base + w[2] * a.user + (if (w.size == 4) w[3] * a.model else 0.0)
        /** the first of the best (ties keep the decoder's order) */
        fun best(alts: List<SwipeAlt>, w: DoubleArray): Int {
            var b = 0; var bs = score(alts[0], w)
            for (i in 1 until alts.size) { val s = score(alts[i], w); if (s > bs) { bs = s; b = i } }
            return b
        }
    }
}
