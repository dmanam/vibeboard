// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

/**
 * Parameters of the swipe likelihood and of the search. All lengths in key pitches (the width of one letter key). The likelihood part is what a
 * user's kept swipes refine ([SwipeFit]); the search part is a speed / recall trade-off. See docs/engine-swipe.md for the model.
 */
class SwipeParams {
    // resampling
    /** wanted spacing of the resampled trace (and of the discretised word path) */
    var step = 0.25
    var minPoints = 6
    var maxPoints = 96
    /** a trace shorter than this never left its first key: a tap, not a swipe */
    var minLength = 0.6
    /** correlation length of the trace's deviations: each resampled point counts spacing / corr of an independent observation */
    var corr = 1.0

    // likelihood (fitted per user). Defaults: fitted for ranking on the How-We-Swipe "fit" users, rounded (docs/engine-swipe.md, section 10; the
    // population maximum-likelihood values of section 3 are [mlReference]; [appReference] is what the personal fit compares a user with)
    /** mean of the per-swipe global offset of the trace from the word's path (location) */
    var muX = 0.02; var muY = 0.13
    /** sd of the per-swipe global offset */
    var sbX = 0.09; var sbY = 0.14
    /** sd of the local deviations around the offset path (shape) */
    var sX = 0.26; var sY = 0.38
    /** sd of the touch-down point around the first key's via-point (after the global offset) */
    var sStart = 0.23
    /** mean of the touch-down point's deviation beyond the global offset (along-path shifts are invisible to the alignment, so they show here) */
    var startMuX = 0.0; var startMuY = 0.0
    /** lift-off point: mean and sd along the last direction of motion (overshoot > 0, undershoot < 0) and sd across it */
    var endShift = 0.58; var sAlong = 0.35; var sPerp = 0.33
    /** corner cutting: an interior via-point is pulled this fraction of the way toward the chord of its neighbors */
    var kappa = 0.0
    /** probabilities of the alignment moves per resampled point: stay on the path state, advance 1, 2 or 3 states */
    var trans = doubleArrayOf(0.40, 0.54, 0.03, 0.03)
    /** per-key via-point offsets (a..z) */
    var keyDx = DoubleArray(26); var keyDy = DoubleArray(26)

    // combination and search
    /** weight of the trace log-likelihood against the language model's log probability */
    var alpha = 0.75
    /** sd of the search's emission (wider than the rescoring model: the search does not know corner cuts) */
    var searchSigma = 0.6
    /** robust search emission: a point costs at most this (in squared-sigma units / 2) times its weight, so a few stray points do not drop the right word; 0 = off */
    var searchCap = 0.0
    /** live tokens per trace point */
    var beam = 600
    /** tokens worse than the best by more than this (nats of tempered likelihood) are dropped */
    var prune = 12.0
    /** share of the subtree's best unigram probability added to the pruning score (language look-ahead) */
    var lookahead = 1.0
    /** words kept from the search for rescoring: the best [shortlist] by likelihood plus the best [shortlist] by likelihood and unigram */
    var shortlist = 32
    /** alignment passes in rescoring: 1 = offset prior mean; 2 = realign with the estimated offset */
    var iters = 1
    /** a second search pass with this beam (and 1.5 x [prune]) when the first found fewer than [retryMin] words; 0 = none */
    var retryBeam = 1500
    var retryMin = 1

    // tolerances that depend on the swipe (docs/engine-swipe.md, section 10; 0 = off)
    /** the local sds (shape, touch-down, lift-off) scale with (drawing speed / [SPEED_REF] keys per second) to this power: fast swipes are sloppier */
    var speedExp = 0.3
    /** share of trace points that are strays (a uniform density over [TAIL_AREA] square pitches) rather than Gaussian deviations around the path */
    var tailEps = 0.01
    /** the same for the touch-down and lift-off points */
    var endEps = 0.0

    fun copy(): SwipeParams = parse(toText())

    fun toText(): String = buildString {
        fun d(k: String, v: Double) = append(k).append('=').append(v).append('\n')
        fun i(k: String, v: Int) = append(k).append('=').append(v).append('\n')
        fun a(k: String, v: DoubleArray) = append(k).append('=').append(v.joinToString(",")).append('\n')
        d("step", step); i("minPoints", minPoints); i("maxPoints", maxPoints); d("minLength", minLength); d("corr", corr)
        d("muX", muX); d("muY", muY); d("sbX", sbX); d("sbY", sbY); d("sX", sX); d("sY", sY); d("sStart", sStart); d("startMuX", startMuX); d("startMuY", startMuY)
        d("endShift", endShift); d("sAlong", sAlong); d("sPerp", sPerp); d("kappa", kappa); a("trans", trans); a("keyDx", keyDx); a("keyDy", keyDy)
        d("alpha", alpha); d("searchSigma", searchSigma); d("searchCap", searchCap); i("beam", beam); d("prune", prune); d("lookahead", lookahead); i("shortlist", shortlist); i("iters", iters)
        d("speedExp", speedExp); d("tailEps", tailEps); d("endEps", endEps); i("retryBeam", retryBeam); i("retryMin", retryMin)
    }

    /** Sets one parameter from text (the names of [toText]); false if the name is unknown. */
    fun set(k: String, v: String): Boolean {
        fun arr() = v.split(',').map { it.trim().toDouble() }.toDoubleArray()
        when (k) {
            "step" -> step = v.toDouble(); "minPoints" -> minPoints = v.toInt(); "maxPoints" -> maxPoints = v.toInt()
            "minLength" -> minLength = v.toDouble(); "corr" -> corr = v.toDouble()
            "muX" -> muX = v.toDouble(); "muY" -> muY = v.toDouble(); "sbX" -> sbX = v.toDouble(); "sbY" -> sbY = v.toDouble()
            "sX" -> sX = v.toDouble(); "sY" -> sY = v.toDouble(); "sStart" -> sStart = v.toDouble(); "startMuX" -> startMuX = v.toDouble(); "startMuY" -> startMuY = v.toDouble()
            "endShift" -> endShift = v.toDouble(); "sAlong" -> sAlong = v.toDouble(); "sPerp" -> sPerp = v.toDouble()
            "kappa" -> kappa = v.toDouble()
            "trans" -> { val t = arr(); require(t.size == 4); trans = t }
            "keyDx" -> { val t = arr(); require(t.size == 26); keyDx = t }
            "keyDy" -> { val t = arr(); require(t.size == 26); keyDy = t }
            "alpha" -> alpha = v.toDouble(); "searchSigma" -> searchSigma = v.toDouble(); "searchCap" -> searchCap = v.toDouble(); "beam" -> beam = v.toInt()
            "prune" -> prune = v.toDouble(); "lookahead" -> lookahead = v.toDouble(); "shortlist" -> shortlist = v.toInt(); "iters" -> iters = v.toInt()
            "speedExp" -> speedExp = v.toDouble(); "tailEps" -> tailEps = v.toDouble(); "endEps" -> endEps = v.toDouble()
            "retryBeam" -> retryBeam = v.toInt(); "retryMin" -> retryMin = v.toInt()
            else -> return false
        }
        return true
    }

    /** factor on the local sds for a swipe drawn at [speed] keys per second (1 when [speedExp] is 0 or the speed unknown) */
    fun speedScale(speed: Double): Double = if (speedExp == 0.0 || speed <= 0) 1.0 else Math.pow((speed / SPEED_REF).coerceIn(0.25, 4.0), speedExp)

    companion object {
        /** the drawing speed (keys per second) at which the speed-dependent tolerances equal the fitted sds; about the median of the public traces */
        const val SPEED_REF = 10.0
        /** area (square pitches) of the stray points' uniform density: about the letter area of the keyboard */
        const val TAIL_AREA = 40.0

        /**
         * The population's maximum-likelihood values (`hwsfit` on the How-We-Swipe fit users, rounded; docs/engine-swipe.md, section 3): what a
         * user's kept swipes are compared with in [SwipePersonal.fit]. These were the defaults until the ranking fit of section 10.
         */
        fun mlReference(): SwipeParams = SwipeParams().also {
            it.muX = 0.02; it.muY = 0.13; it.sbX = 0.12; it.sbY = 0.16; it.sX = 0.32; it.sY = 0.29; it.sStart = 0.34; it.startMuX = 0.0; it.startMuY = 0.0
            it.endShift = 0.28; it.sAlong = 0.46; it.sPerp = 0.33; it.kappa = 0.0; it.trans = doubleArrayOf(0.18, 0.76, 0.03, 0.03)
        }

        /**
         * What [SwipeSums] gives for the population under the app's defaults: what a user's kept swipes are compared with in [SwipePersonal.fit]
         * (`hwspersonal` prints it: How-We-Swipe fit users, swipes whose word the search found; docs/engine-swipe.md, section 11). [mlReference] was
         * estimated under its own alignment and from every swipe: against it an average user looked far tighter than average (shape sd 0.18 for 0.32), and the
         * personal fit narrowed everybody's tolerances. To be estimated again whenever the defaults above change.
         */
        fun appReference(): SwipeParams = SwipeParams().also {
            it.muX = 0.016; it.muY = 0.111; it.sbX = 0.064; it.sbY = 0.142; it.sX = 0.181; it.sY = 0.268; it.sStart = 0.237; it.startMuX = -0.002; it.startMuY = -0.023
            it.endShift = 0.190; it.sAlong = 0.417; it.sPerp = 0.288; it.kappa = 0.0; it.trans = doubleArrayOf(0.126, 0.816, 0.029, 0.029)
        }
        fun parse(text: String): SwipeParams {
            val p = SwipeParams()
            for (l in text.lines()) {
                val s = l.trim(); if (s.isEmpty() || s.startsWith("#") || '=' !in s) continue
                p.set(s.substringBefore('=').trim(), s.substringAfter('=').trim())
            }
            return p
        }
    }
}
