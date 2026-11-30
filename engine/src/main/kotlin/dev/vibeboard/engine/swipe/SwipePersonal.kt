// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry

/**
 * The personal swipe statistics (docs/engine-swipe.md 8.1): 25 additive sums per kept swipe, none of which depends on which keys the path
 * visits: averages and spreads over the whole trace, distances at its two ends, how many alignment moves of each kind, and the total
 * log-likelihood at each corner-cut grid value. Sums of swipes add up in any order; nothing in them names a key or a word.
 */
object SwipeSums {
    const val SIZE = 25
    const val N = 0          // kept swipes
    const val INV_W = 1      // sum of 1 / W (W = effective number of trace points)
    const val RX = 2         // sum of the per-swipe global offset, x and y
    const val RY = 3
    const val RX2 = 4        // sum of its squares
    const val RY2 = 5
    const val SSX = 6        // sum of the weighted squared deviations around the offset, x and y
    const val SSY = 7
    const val W = 8          // sum of the weights W
    const val START_X = 9    // sum of the touch-down deviation, x and y
    const val START_Y = 10
    const val START2 = 11    // sum of its squared norm
    const val ALONG = 12     // sum of the lift-off deviation along the last direction of motion
    const val ALONG2 = 13    // sum of its square
    const val PERP2 = 14     // sum of the squared lift-off deviation across the motion
    const val MOVES = 15     // 15..18: counts of the alignment moves stay, +1, +2, +3
    const val KAPPA_LL = 19  // 19..24: sum of the log-likelihood at each value of KAPPAS
    val KAPPAS = doubleArrayOf(0.0, 0.1, 0.2, 0.3, 0.4, 0.5)

    /** column names of the export, in index order */
    val FIELDS = listOf("n", "sum_inv_w", "sum_offset_x", "sum_offset_y", "sum_offset_x2", "sum_offset_y2", "sum_ss_x", "sum_ss_y", "sum_w",
        "sum_start_x", "sum_start_y", "sum_start_norm2", "sum_end_along", "sum_end_along2", "sum_end_perp2",
        "moves_stay", "moves_1", "moves_2", "moves_3", "ll_kappa_0", "ll_kappa_1", "ll_kappa_2", "ll_kappa_3", "ll_kappa_4", "ll_kappa_5")

    /** The sums of one kept swipe of [word] under the parameters [p] (the defaults, never a personal fit: the fit compares them with [SwipeParams.appReference]); null if the trace is a tap or the word's path cannot be aligned to it. */
    fun of(trace: SwipeTrace, word: String, geometry: KeyboardGeometry, p: SwipeParams): DoubleArray? {
        val keys = SwipeKeys.pathKeys(word) ?: return null
        if (keys.size < 2) return null
        val r = Resampled.of(trace, geometry.pitch, p.step, p.minPoints, p.maxPoints, p.minLength) ?: return null
        val sc = SwipeScorer(SwipeKeys(geometry, p), p)
        val st = AlignStats()
        if (!sc.logLik(r, keys, st).isFinite()) return null
        val out = DoubleArray(SIZE)
        out[N] = 1.0; out[INV_W] = 1 / st.w
        out[RX] = st.rbarX; out[RY] = st.rbarY; out[RX2] = st.rbarX * st.rbarX; out[RY2] = st.rbarY * st.rbarY
        out[SSX] = st.ssX; out[SSY] = st.ssY; out[W] = st.w
        out[START_X] = st.startX; out[START_Y] = st.startY; out[START2] = st.startX * st.startX + st.startY * st.startY
        out[ALONG] = st.endAlong; out[ALONG2] = st.endAlong * st.endAlong; out[PERP2] = st.endPerp * st.endPerp
        for (d in 0 until 4) out[MOVES + d] = st.trans[d].toDouble()
        for (k in KAPPAS.indices) {
            val l = sc.logLik(r, keys, null, KAPPAS[k])
            if (!l.isFinite()) return null
            out[KAPPA_LL + k] = l
        }
        return if (out.all { it.isFinite() }) out else null
    }

    fun add(into: DoubleArray, x: DoubleArray) { for (i in 0 until SIZE) into[i] += x[i] }

    /** Half-life of the older weeks' swipes in weeks: a round value like the taps' (HitOffsets.HALF_LIFE_WEEKS), longer because far fewer words are swiped than keys tapped. */
    const val HALF_LIFE_WEEKS = 4.0

    /**
     * The sums of all weeks ([byWeek]: week number -> sums) with a week's swipes weighed 0.5^(age / [halfLife]), age = how many weeks with data are newer, scaled so
     * that [N] is the effective number of swipes (sum of weights)^2 / (sum of squared weights): the shrinkage of [SwipePersonal] then knows how much
     * evidence the weighted sums hold. One week: its sums as they are. Null: no weeks.
     */
    fun faded(byWeek: Map<Int, DoubleArray>, halfLife: Double = HALF_LIFE_WEEKS): DoubleArray? {
        if (byWeek.isEmpty()) return null
        val t = DoubleArray(SIZE)
        var sq = 0.0
        for ((age, wk) in byWeek.keys.sortedDescending().withIndex()) {
            val w = Math.pow(0.5, age / halfLife); val a = byWeek.getValue(wk)
            for (i in 0 until SIZE) t[i] += w * a.getOrElse(i) { 0.0 }
            sq += w * w * a[N]
        }
        val n = t[N]
        if (!(n > 0) || !(sq > 0)) return t
        val f = n / sq   // effective swipes n^2 / sq over the weighted count n
        for (i in 0 until SIZE) t[i] *= f
        return t
    }
}

/**
 * The personal parameters from [SwipeSums]: one closed-form step of [SwipeFit] on the sums, shrunk by the number of kept swipes toward the
 * population's own estimates from the same sums ([SwipeParams.appReference]), clamped to hard ranges; the defaults themselves when there are too few
 * swipes or any estimate is not a number or far out of range. The defaults are fitted for ranking (docs/engine-swipe.md, section 10), not for the
 * likelihood of a trace under its own word, so the personal step carries over how this user differs from the population: a spread is the
 * default times (personal estimate / population estimate), a mean the default plus (personal - population), the move probabilities the
 * defaults times their ratios. With defaults equal to the reference this is plain shrinkage toward the defaults.
 */
object SwipePersonal {
    /** pseudo-swipes of the defaults in the shrinkage: theta = (n * estimate + N0 * default) / (n + N0); spreads are shrunk as variances */
    const val N0 = 20.0
    /** below this many kept swipes the defaults are used as they are */
    const val MIN_SWIPES = 10

    /** hard range of every fitted parameter (key pitches; move probabilities as shares) */
    class Range(val lo: Double, val hi: Double) {
        fun sane(v: Double) = v.isFinite() && v >= lo - (hi - lo) && v <= hi + (hi - lo)
        fun clamp(v: Double) = v.coerceIn(lo, hi)
    }
    val OFFSET = Range(-0.4, 0.4)
    val OFFSET_SD = Range(0.03, 0.5)
    val SHAPE_SD = Range(0.1, 0.7)
    val START_SD = Range(0.1, 0.8)
    val END_SHIFT = Range(-0.4, 0.8)
    val ALONG_SD = Range(0.15, 1.0)
    val PERP_SD = Range(0.1, 0.8)
    val KAPPA = Range(0.0, 0.5)
    val MOVE = Range(0.03, 0.9)

    class Result(val params: SwipeParams, val swipes: Int, val fallback: Boolean)

    fun fit(s: DoubleArray, defaults: SwipeParams, n0: Double = N0, minSwipes: Int = MIN_SWIPES, reference: SwipeParams = SwipeParams.appReference()): Result {
        val n = s[SwipeSums.N]
        val nInt = if (n.isFinite()) n.toInt() else 0
        if (s.size != SwipeSums.SIZE || !(n >= minSwipes) || s.any { !it.isFinite() } || s[SwipeSums.W] <= 0) return Result(defaults.copy(), nInt, true)
        val vsX = s[SwipeSums.SSX] / s[SwipeSums.W]; val vsY = s[SwipeSums.SSY] / s[SwipeSums.W]
        val muX = s[SwipeSums.RX] / n; val muY = s[SwipeSums.RY] / n
        val vbX = maxOf(0.0025, s[SwipeSums.RX2] / n - muX * muX - vsX * s[SwipeSums.INV_W] / n)
        val vbY = maxOf(0.0025, s[SwipeSums.RY2] / n - muY * muY - vsY * s[SwipeSums.INV_W] / n)
        val smx = s[SwipeSums.START_X] / n; val smy = s[SwipeSums.START_Y] / n
        val vStart = maxOf(0.0025, s[SwipeSums.START2] / (2 * n) - (smx * smx + smy * smy) / 2)
        val al = s[SwipeSums.ALONG] / n
        val vAl = maxOf(0.0025, s[SwipeSums.ALONG2] / n - al * al)
        val vPe = maxOf(0.0025, s[SwipeSums.PERP2] / n)
        var kBest = 0
        for (k in SwipeSums.KAPPAS.indices) if (s[SwipeSums.KAPPA_LL + k] > s[SwipeSums.KAPPA_LL + kBest]) kBest = k
        val moves = DoubleArray(4) { s[SwipeSums.MOVES + it] + 2.0 }
        val mt = moves.sum()

        // every estimate must be a sane number before anything is used
        val checks = listOf(OFFSET to muX, OFFSET to muY, OFFSET_SD to Math.sqrt(vbX), OFFSET_SD to Math.sqrt(vbY), SHAPE_SD to Math.sqrt(vsX),
            SHAPE_SD to Math.sqrt(vsY), START_SD to Math.sqrt(vStart), OFFSET to smx, OFFSET to smy, END_SHIFT to al, ALONG_SD to Math.sqrt(vAl),
            PERP_SD to Math.sqrt(vPe))
        if (checks.any { !it.first.sane(it.second) } || !(mt > 0)) return Result(defaults.copy(), nInt, true)

        val d = defaults; val ref = reference
        val w = n / (n + n0)
        fun mean(est: Double, refV: Double, def: Double, r: Range) = r.clamp(def + w * (est - refV))
        fun sd(estVar: Double, refV: Double, def: Double, r: Range) = r.clamp(def * Math.sqrt(w * estVar + (1 - w) * refV * refV) / refV)
        val p = d.copy()
        p.muX = mean(muX, ref.muX, d.muX, OFFSET); p.muY = mean(muY, ref.muY, d.muY, OFFSET)
        p.sbX = sd(vbX, ref.sbX, d.sbX, OFFSET_SD); p.sbY = sd(vbY, ref.sbY, d.sbY, OFFSET_SD)
        p.sX = sd(vsX, ref.sX, d.sX, SHAPE_SD); p.sY = sd(vsY, ref.sY, d.sY, SHAPE_SD)
        p.startMuX = mean(smx, ref.startMuX, d.startMuX, OFFSET); p.startMuY = mean(smy, ref.startMuY, d.startMuY, OFFSET)
        p.sStart = sd(vStart, ref.sStart, d.sStart, START_SD)
        p.endShift = mean(al, ref.endShift, d.endShift, END_SHIFT); p.sAlong = sd(vAl, ref.sAlong, d.sAlong, ALONG_SD); p.sPerp = sd(vPe, ref.sPerp, d.sPerp, PERP_SD)
        p.kappa = mean(SwipeSums.KAPPAS[kBest], ref.kappa, d.kappa, KAPPA)
        val t = DoubleArray(4) { MOVE.clamp(d.trans[it] * (w * moves[it] / mt + (1 - w) * ref.trans[it]) / ref.trans[it]) }
        val ts = t.sum()
        p.trans = DoubleArray(4) { t[it] / ts }
        return Result(p, nInt, false)
    }
}
