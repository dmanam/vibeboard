// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry

/**
 * The on-device model's re-ranking of a swipe's best candidates (docs/engine-swipe.md, "The model re-ranks swipes"). The form is the tapped words'
 * mixture (CascadeRule.mixScore) with its own weights, because a swipe's shape evidence is not a tap's touch evidence:
 *   score = shape log-likelihood + ngramWeight x the decoder's background language-model score + userWeight x what the user's own words add to it
 *           + modelWeight x the model's whole-word log probability.
 * Without the model the order is the decoder's own: language model + alpha x shape, i.e. shape + (1 / alpha) x language model.
 * Fitted on the development users of the How-We-Swipe data with the sentence context, judged on its held-out test users (SwipeDump.kt of :engine-eval).
 */
object SwipeMix {
    /** the decoder's best this many go to the model */
    const val CANDIDATES = 5
    /** the weights for a model without fitted swipe weights (the catalog of known models has its own, llm ModelProfiles) */
    const val NGRAM_WEIGHT = 0.3
    const val MODEL_WEIGHT = 1.4
    /** weight of what the user's own words add to the language-model score ([SwipeCandidate.logLm] - [SwipeCandidate.logLmBase]); fitted on public writers with the project's small model (docs/engine-swipe.md, section 12.5) */
    const val USER_WEIGHT = 1.1

    fun score(c: SwipeCandidate, model: Double, ngramWeight: Double = NGRAM_WEIGHT, modelWeight: Double = MODEL_WEIGHT, userWeight: Double = USER_WEIGHT): Double =
        c.logLik + ngramWeight * c.logLmBase + userWeight * (c.logLm - c.logLmBase) + modelWeight * model

    /**
     * [cands] (the decoder's order, best first) ordered by the mixture with the model's scores [model] (one per candidate). Null when the answer does not
     * fit (another count, or a candidate the model could not score): then the decoder's order stands. Ties keep the decoder's order.
     */
    fun rerank(cands: List<SwipeCandidate>, model: DoubleArray, ngramWeight: Double = NGRAM_WEIGHT, modelWeight: Double = MODEL_WEIGHT,
               userWeight: Double = USER_WEIGHT): List<SwipeCandidate>? {
        if (cands.isEmpty() || model.size != cands.size || model.any { !it.isFinite() }) return null
        val sc = DoubleArray(cands.size) { score(cands[it], model[it], ngramWeight, modelWeight, userWeight) }
        return cands.indices.sortedWith(compareByDescending<Int> { sc[it] }.thenBy { it }).map { cands[it] }
    }
}

/** Where a swipe ends (docs/engine-swipe.md, "Swipes that end on the space bar"). */
object SwipeEnds {
    /**
     * A word swipe that runs on to the space bar means the word and then a space: the trailing points that lie on the space bar ([KeyboardGeometry] key
     * code 32, its whole cell) are not part of the word. Returns the trace without them, the trace itself if it does not end on the space bar, or null if
     * fewer than two points would remain (nothing of a word is left). A swipe ends on the space bar only if its last point lies [BAR_DEPTH] of the bar's
     * height or more below the bar's top edge: a bottom-row letter's overshoot only grazes the bar (5 of 400 real traces end in its top quarter).
     */
    fun trimSpace(t: SwipeTrace, geo: KeyboardGeometry): SwipeTrace? {
        if (!endsOnSpace(t, geo)) return t
        val space = geo.byCode[32] ?: return t
        var n = t.size
        while (n > 0 && space.contains(t.xs[n - 1].toDouble(), t.ys[n - 1].toDouble())) n--
        if (n == t.size) return t
        if (n < 2) return null
        return SwipeTrace(t.xs.copyOf(n), t.ys.copyOf(n), t.times.copyOf(n))
    }


    /** how far (key widths) the points of a run-on may stray from a straight line to the bar (0.3: the best of 0.08-0.4 on real traces with a synthetic run-on, docs/engine-swipe.md 9.4) */
    const val RUNON_TOLERANCE = 0.3

    /**
     * The word part of a swipe that runs on to the space bar: [trimSpace], then also the stretch that heads down to the bar in an almost straight line
     * (every point within [tolerance] key widths of the line from the stretch's first point to the first point on the bar). The finger turns towards the
     * bar at the word's last letter, so what lies on that line after the turn is the way to the bar, not the word. The trace itself if it does not end on
     * the bar; null if fewer than two points would remain.
     */
    fun trimRunOn(t: SwipeTrace, geo: KeyboardGeometry, tolerance: Double = RUNON_TOLERANCE): SwipeTrace? {
        val a = trimSpace(t, geo) ?: return null
        if (a === t) return t
        val bx = t.xs[a.size].toDouble(); val by = t.ys[a.size].toDouble()     // the first point on the bar
        val tol = tolerance * geo.pitch
        val e = a.size - 1
        var j = e
        for (i in e - 1 downTo 1) {
            val x0 = a.xs[i].toDouble(); val y0 = a.ys[i].toDouble()
            if (by - y0 <= 0) break                                              // the way to the bar goes down
            val len = Math.hypot(bx - x0, by - y0)
            var ok = true
            for (k in i + 1..e) {
                val d = Math.abs((bx - x0) * (a.ys[k] - y0) - (by - y0) * (a.xs[k] - x0)) / len
                if (d > tol) { ok = false; break }
            }
            if (!ok) break
            j = i
        }
        if (j == e) return a
        return SwipeTrace(a.xs.copyOf(j + 1), a.ys.copyOf(j + 1), a.times.copyOf(j + 1))
    }

    /** whether the trace ends on the space bar */
    fun endsOnSpace(t: SwipeTrace, geo: KeyboardGeometry): Boolean {
        val space = geo.byCode[32] ?: return false
        if (t.size == 0) return false
        val x = t.xs[t.size - 1].toDouble(); val y = t.ys[t.size - 1].toDouble()
        return space.contains(x, y) && y >= space.cy - space.h / 2 + BAR_DEPTH * space.h
    }

    /** how deep into the space bar (share of its height below its top edge) a swipe must end to have run on to it */
    const val BAR_DEPTH = 0.25
}
