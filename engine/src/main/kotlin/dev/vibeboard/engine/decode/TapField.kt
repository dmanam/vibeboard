// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.decode

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** How the tap decision uses the context (the "Key targets" setting). */
enum class TapMode {
    /** the printed cells (or the personal hit regions): no context */
    OFF,
    /** the single decision function with the protected core and the cap as limits on its prior term */
    PROTECTED,
    /** the single decision function without core and cap (a sure key may cover its neighbors); the space bar's floor stays; beyond one pitch a smooth penalty ([TapFieldParams.softReach]) */
    FREE,
    /** between the two: the context lead capped at [TapFieldParams.BALANCED_CAP] nats (6) and the central 40 % of a key decided without context (stored "balanced"; last in the enum so that no stored ordinal moves) */
    BALANCED;

    /** the stored value of the setting */
    val pref: String get() = name.lowercase()

    companion object {
        fun of(s: String?): TapMode? = entries.firstOrNull { it.pref == s }
    }
}

/**
 * The parameters of [TapField]. [gamma]: the exponent of the next-key probability. [capNats]: the prior term of a key is never more than this many nats
 * below that of the most likely candidate (Protected 3, Balanced 5; infinite: no limit). [core]: inside this central fraction of the printed key's cell
 * ([PriorRule.inCore]) no other key's prior term may exceed the printed key's (Protected 0.5, Balanced 0.4; 0: no core). [reach]: only the printed key and keys whose cell
 * lies within this many letter pitches of the touch can be chosen. [minProb]: every candidate's probability is floored at this inside the prior term.
 * [spaceFloor]: the space bar's probability is floored at this inside the prior term (Free: the bar can never vanish). [minSigma], [maxSigma]: the range
 * (letter pitches) of the shared touch width. Generic values, not fitted to anyone's typing.
 */
class TapFieldParams(
    val gamma: Double = 0.5,
    val capNats: Double = Double.POSITIVE_INFINITY,
    val core: Double = 0.0,
    val reach: Double = 1.0,
    val minProb: Double = 1e-4,
    val spaceFloor: Double = 0.0,
    val minSigma: Double = 0.15,
    val maxSigma: Double = 0.35,
    /** a key past a function key (its cell meets the printed one only across a corner a function key completes) cannot take a touch (an experiment: off) */
    val walls: Boolean = false,
    /** the vertical touch width is kept within this factor of the horizontal one (a guard: equal key shapes, bounded anisotropy) */
    val maxAxisRatio: Double = 1.5,
    /**
     * 0: a key whose cell is farther than [reach] pitches from the touch cannot take it (a hard cut). Above 0: such a key pays (d - reach)^2 / (2 softReach^2)
     * nats (d: the touch's distance to its cell, pitches) and is left out only beyond [SOFT_MAX] nats. The hard cut left slivers of a third key where it ran
     * across the region of a sure key (Free).
     */
    val softReach: Double = 0.0,
    /**
     * 0: [core] as a hard box. Above 0: a smooth core instead: inside the printed key's cell another key's lead in the context term over the printed key is
     * multiplied by w(u), u = ((2dx/w)^4 + (2dy/h)^4)^(1/4) (1 on the cell's edge midpoints, above 1 toward its corners), w = 0 for u <= taper, rising as a
     * smoothstep to 1 at u = [taperEnd]: the middle keeps the decision without context, and the rule is continuous within and across cells (no steps in the borders).
     */
    val taper: Double = 0.0,
    /** where the smooth core reaches its full weight (u; at most 1, on the cell's edge midpoints) */
    val taperEnd: Double = 1.0,
    /**
     * The touch term's tail (the option "Touch term with a tail", off by default; docs/engine-decoder.md "A touch term with a tail"). 0: one Gaussian per
     * key with the shared widths (the function before). Above 0: a key's touch term is the mixture of a narrow Gaussian (weight 1 - [tailWeight]) and a
     * wide one (weight [tailWeight], variance [tailScale] times the shared one), the narrow variance chosen so that the mixture keeps the shared variance
     * (the touch model's parametrization, [TouchModel.tailWeight] / [TouchModel.tailScale]). At most [MAX_TAIL_WEIGHT].
     */
    val tailWeight: Double = 0.0,
    val tailScale: Double = TOUCH_TAIL_SCALE,
    /**
     * The number row by touch alone. The key prior knows nothing reliable about digits: they enter it only through the flat share of an unknown word
     * ([KeyPriorParams.flatDigits]), which sits at the floor whenever the language source is confident, e.g. at the start of a field. With this on, a
     * touch whose touch-best eligible key is a digit goes to that digit, and any other touch is decided among the keys that are not digits, with the
     * context term and the mode's limits as before: the borders between the number row and every other key are those of the decision without context
     * (the learned centers included), and the context moves area only among the other keys. Off: digits take part in the context term at their floor,
     * and a confident prior for the top letter row takes their cells down to the core (the state of 0.3.1-rc2; docs section "The number row by touch").
     */
    val digitsByTouch: Boolean = false,
    /**
     * With [digitsByTouch]: the most a key that is not a digit may gain over the digits through the context term in that choice (nats; its context term
     * less the digits', clamped to [0, this]: a digit never gains area through the context). 0: the touch term alone. The choice among the other keys
     * keeps the full context term.
     */
    val digitLead: Double = 0.0,
    /** at a word start (no tap of the word yet), Balanced's cap and, if the mode has no core, Balanced's smooth core (Free: on; see [TapField]) */
    val restLimits: Boolean = false,
) {
    /** whether the touch term has the tail */
    val tail: Boolean get() = tailWeight > 0.0

    /** these parameters with the touch term's tail ([TOUCH_TAIL_WEIGHT] x [TOUCH_TAIL_SCALE]) on or off, everything else the same */
    fun withTail(on: Boolean): TapFieldParams = if (on == tail) this else TapFieldParams(gamma, capNats, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, if (on) TOUCH_TAIL_WEIGHT else 0.0, TOUCH_TAIL_SCALE, digitsByTouch, digitLead, restLimits)
    /** these parameters with the context lead capped at [c] nats, everything else the same (the comparison of key-target modes compares Balanced's cap at 5 and at 6 on the same taps) */
    fun withCap(c: Double): TapFieldParams = if (c == capNats) this else TapFieldParams(gamma, c, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, tailWeight, tailScale, digitsByTouch, digitLead, restLimits)
    /** these parameters with [TapFieldParams.digitsByTouch] [on] or off, everything else the same (the comparison with the rule before) */
    fun withDigitsByTouch(on: Boolean): TapFieldParams = if (on == digitsByTouch) this else TapFieldParams(gamma, capNats, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, tailWeight, tailScale, on, digitLead, restLimits)
    /** these parameters with [TapFieldParams.restLimits] [on] or off, everything else the same (the comparison with the rule before) */
    fun withRestLimits(on: Boolean): TapFieldParams = if (on == restLimits) this else TapFieldParams(gamma, capNats, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, tailWeight, tailScale, digitsByTouch, digitLead, on)
    /** these parameters with the context weight [g], everything else the same ("Trust taps more in acronyms" multiplies it, [AcronymLike.CONTEXT_FACTOR]) */
    fun withGamma(g: Double): TapFieldParams = if (g == gamma) this else TapFieldParams(g, capNats, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, tailWeight, tailScale, digitsByTouch, digitLead, restLimits)
    /** these parameters with the lead [l] of [digitLead], everything else the same */
    fun withDigitLead(l: Double): TapFieldParams = if (l == digitLead) this else TapFieldParams(gamma, capNats, core, reach, minProb, spaceFloor, minSigma, maxSigma, walls,
        maxAxisRatio, softReach, taper, taperEnd, tailWeight, tailScale, digitsByTouch, l, restLimits)

    companion object {
        /** the operating point of "Protected": today's limits (gamma 0.5, cap 3 nats, core 0.5, reach 1) */
        fun protected(gamma: Double = 0.5, digitsByTouch: Boolean = DIGITS_BY_TOUCH) = TapFieldParams(gamma = gamma, capNats = 3.0, core = 0.5, reach = 1.0, digitsByTouch = digitsByTouch, digitLead = DIGIT_LEAD)
        /** the operating point of "Free": no core, no cap, the space bar floored at 2 %, the reach smooth beyond one pitch ([FREE_SOFT_REACH]) */
        fun free(gamma: Double = 0.5, digitsByTouch: Boolean = DIGITS_BY_TOUCH, restLimits: Boolean = FREE_REST_LIMITS) = TapFieldParams(gamma = gamma, reach = 1.0, spaceFloor = 0.02, softReach = FREE_SOFT_REACH, digitsByTouch = digitsByTouch, digitLead = DIGIT_LEAD, restLimits = restLimits)
        /**
         * The operating point of "Balanced": reach 1; the space bar's probability floored at 2 %; the context term's lead capped at [BALANCED_CAP] nats; and a
         * small core, [BALANCED_CORE]: a tap within the central 40 % of a printed key's width and height (0.2 key widths from its center) never leaves that
         * key for the context. Without the two limits, a context weight above about 0.65 let a confidently predicted key take whole neighbors (up to the
         * hard one-pitch reach, leaving slivers where it cut): the slip tail holds the touch evidence of a clean hit to about 5-6 nats, while the context
         * term opened gamma x ln 10^4 (9.2 nats at gamma 1, 18 at 2). Section "Free keeps every key's middle" of docs/engine-decoder.md.
         */
        fun balanced(gamma: Double = 0.5, digitsByTouch: Boolean = DIGITS_BY_TOUCH) = TapFieldParams(gamma = gamma, capNats = BALANCED_CAP, reach = 1.0, spaceFloor = 0.02, taper = BALANCED_CORE, taperEnd = BALANCED_TAPER_END, digitsByTouch = digitsByTouch, digitLead = DIGIT_LEAD)
        /** Free with the hard one-pitch cut (builds before the smooth reach; tests and the simulation) */
        fun freeWithoutCore(gamma: Double = 0.5) = TapFieldParams(gamma = gamma, reach = 1.0, spaceFloor = 0.02)
        /** the central fraction of a printed key that Balanced keeps for that key (see [balanced]) */
        const val BALANCED_CORE = 0.4
        /** [TapFieldParams.digitsByTouch] in every mode with context: the number row is decided by touch alone (docs section "The number row by touch") */
        const val DIGITS_BY_TOUCH = true
        /** [TapFieldParams.digitLead] of the modes (nats) */
        const val DIGIT_LEAD = 2.0
        /** [TapFieldParams.restLimits] of Free */
        const val FREE_REST_LIMITS = true
        /** where Balanced's smooth core reaches the full (capped) context term: u = 0.6 (0.3 key widths from the center along an axis) */
        const val BALANCED_TAPER_END = 0.6
        /**
         * the largest lead of one key's context term over another's in Balanced (nats; about 400 to 1), at the evidence of a clean hit (see [balanced]):
         * 6 rather than 5 from the public-text simulation (a typist with the touch shape of public taps, How We Type: about 1.3 fewer wrong keys per
         * 1,000 taps at context weight 1; a moderate typist 0.6, a Gaussian one 0.1), with every key keeping its center and an area (FreeCoreTest, TapFieldTailTest; docs section 113)
         */
        const val BALANCED_CAP = 6.0
        /** Free's smooth reach (pitches): half a pitch past the one-pitch reach costs 2 nats, one pitch 8 */
        const val FREE_SOFT_REACH = 0.25
        /** beyond this reach penalty (nats) a key is not looked at */
        const val SOFT_MAX = 40.0
        /**
         * The tail of the touch term ([TapFieldParams.tailWeight], [TapFieldParams.tailScale]): 4 % of the taps from a component whose variance is 4 times the
         * shared one (sd 2 times; the narrow part's sd then 0.94 times). Public tap data (How We Type, Jiang et al. CHI 2020: 30 people, one finger and two
         * thumbs, about 25,000 letter taps labeled by the target sentence, so the labels do not depend on any decision rule) have heavy tails (kurtosis 7
         * against 3) that a width depending on the time since the previous tap does not explain (0.0005 nats per tap); predicting the aimed key against its
         * touch-nearest neighbor (base rates as the prior), the single Gaussian scores 0.148 nats per tap, this tail 0.095, the best fit (4 % x 8) 0.089 (held
         * out by person the best fit gains 0.059). The lighter scale is chosen for robustness and shape: in the public simulation it is better than the single
         * Gaussian, or within noise of it, for each of three simulated typists (heavy-tailed, Gaussian, moderate), where 4 % x 8 loses for the Gaussian typist, and it leaves Balanced's regions
         * in one piece in nearly every synthetic layout (docs/engine-decoder.md "A touch term with a tail").
         */
        const val TOUCH_TAIL_WEIGHT = 0.04
        const val TOUCH_TAIL_SCALE = 4.0
        /** the largest tail weight the function takes */
        const val MAX_TAIL_WEIGHT = 0.2
        fun of(mode: TapMode, gamma: Double = 0.5, tail: Boolean = false): TapFieldParams? = when (mode) {
            TapMode.OFF -> null
            TapMode.PROTECTED -> protected(gamma).withTail(tail)
            TapMode.FREE -> free(gamma).withTail(tail)
            TapMode.BALANCED -> balanced(gamma).withTail(tail)
        }
    }
}

/**
 * The single tap decision: for a touch at (x, y) whose printed cell is that of key P, the key k maximizing
 *
 *     log p(x | k) + T(k),     T(k) = gamma * ln P(k | context)   (with the limits of [TapFieldParams])
 *
 * among P and the candidate keys whose cell lies within [TapFieldParams.reach] pitches of the touch (with [TapFieldParams.walls], an experiment left off:
 * if that key lies past a function key (no shared border
 * with P's cell, and a function key among their common neighbors: m beside Backspace, l above Backspace), P keeps the touch). p(x | k) is a Gaussian (with the option [TapFieldParams.tailWeight]: a narrow and a wide Gaussian mixed, the same shared variance) with
 * the shared widths [sigmaP] across and [sigmaYP] up and down (letter pitches; the same for every key, the vertical one kept within
 * [TapFieldParams.maxAxisRatio] of the horizontal one) around the key's center moved by the user's learned offset; a key wider than a letter (the space
 * bar, a wide period) has its center stretched into a horizontal segment (its width minus one pitch), so that with no prior the border between two keys
 * of a row, or between two rows of equal height, is the printed border. Equal shapes make every border a straight line (a parabola between a letter and
 * the bar) that slides with the difference of the two keys' prior terms: the regions are convex pieces cut only by the neighborhood and
 * by the core.
 *
 * The space bar's learned top edge ([spaceEdge], px per letter above the bar, from the personal hit regions' statistics) is part of the bar's touch term:
 * on the printed center line of such a letter the bar's term gets the constant that puts the border between the bar and that letter, with no
 * prior, at the moved edge, and between those lines the constant is interpolated linearly (zero at the outer sides of the outermost columns), so that
 * every border with the bar stays a continuous line. So the same function, with the context term zero, gives the bar about the area the hit regions
 * give it, and with a prior the edge slides with the two keys' prior terms like every other border. Guards: at most 0.3 pitch up, never down, never
 * closer than a quarter pitch below the letter's learned center.
 *
 * Keys that are not candidates (Shift, Backspace, Enter, 123, emoji, any key of a non-letter layout) are never chosen and, with [decide], never lose area: a
 * touch in their printed cell stays theirs (with the option "Key targets over function keys" such a touch is decided by [decideFunction]). Immutable; any thread.
 */
class TapField(
    val geometry: KeyboardGeometry,
    /** the candidates (letters, digits, the space bar, comma, period) */
    val codes: IntArray,
    /** the learned offset (px, x and y) of a candidate's center; null: none */
    centreOffset: (Int) -> DoubleArray?,
    sigmaP: Double,
    /** null: no prior (every term 0) */
    val prior: KeyPrior?,
    val params: TapFieldParams,
    /** the vertical touch width (letter pitches); by default [sigmaP]: one width for both axes */
    sigmaYP: Double = sigmaP,
    /** how far the space bar's top edge moves up into the column of a letter key above it (px; null or 0: the printed edge) */
    spaceEdge: ((Int) -> Double)? = null,
    /**
     * the touch model's slip share ([TouchModel.slip], section "Slips"): a letter's touch term is the mixture of its own Gaussian and, with this share,
     * its adjacent letters' Gaussians by [slipDirections] ([TouchModel.slipNeighbours]); kept at most [MAX_SLIP]. 0: the function before.
     */
    slip: Double = 0.0,
    slipDirections: DoubleArray = TouchModel.SLIP_DIRECTIONS,
) {
    /** the slip share in use (at most [MAX_SLIP]) */
    val slip: Double = slip.coerceIn(0.0, MAX_SLIP)
    private val slipTo: Array<IntArray>
    private val slipLn: Array<DoubleArray>
    private val lnStay: Double = ln(1 - this.slip)
    // the touch term's tail (TapFieldParams.tailWeight; 0: the single Gaussian): weights and variance factors of the narrow and the wide part
    private val tailW: Double = params.tailWeight.coerceIn(0.0, TapFieldParams.MAX_TAIL_WEIGHT)
    private val tailS: Double = max(1.0, params.tailScale)
    private val coreV: Double = if (tailW > 0) max(0.15, (1 - tailW * tailS) / (1 - tailW)) else 1.0
    private val lnCoreV = ln(coreV); private val lnTailS = ln(tailS)
    private val lnTailW = if (tailW > 0) ln(tailW) else Double.NEGATIVE_INFINITY
    /** ln of the narrow part's weight: for a key without slips and for one with them (the slip share comes out of the narrow part, as in TouchModel) */
    private val lnCoreW0 = ln(1 - tailW)
    private val lnCoreWSlip = ln(max(1e-12, 1 - tailW - this.slip))
    /** the horizontal touch width (letter pitches) */
    val sigma: Double = sigmaP.coerceIn(params.minSigma, params.maxSigma)
    /** the vertical touch width (letter pitches) */
    val sigmaY: Double = sigmaYP.coerceIn(params.minSigma, params.maxSigma).coerceIn(sigma / params.maxAxisRatio, sigma * params.maxAxisRatio)
    private val n = codes.size
    private val pitch = geometry.pitch
    private val keys = Array(n) { geometry.byCode[codes[it]] ?: error("no key ${codes[it]}") }
    private val x0 = DoubleArray(n); private val x1 = DoubleArray(n); private val yc = DoubleArray(n)
    /** which candidates are digits, and whether the number row is decided by touch alone ([TapFieldParams.digitsByTouch], with digits among the candidates) */
    private val isDigit = BooleanArray(n) { keys[it].isDigit }
    private val digitsApart: Boolean = params.digitsByTouch && isDigit.any { it }
    /** the context term of the digits (all equal: their prior is the flat share; the largest if not), set with the terms */
    private var digitTerm = 0.0
    /**
     * At rest (a word start: the prior was computed from no tap of the word) with [TapFieldParams.restLimits], the mode borrows Balanced's limits: the
     * context lead capped at [TapFieldParams.BALANCED_CAP] and, when the mode has no core of its own, Balanced's smooth core. A word-start prior is broad
     * (no key is near-certain there), so no key may cover a neighbor before a key of the word is pressed.
     */
    private val atRest: Boolean = params.restLimits && prior != null && prior.touches == 0
    private val capE: Double = if (atRest) min(params.capNats, TapFieldParams.BALANCED_CAP) else params.capNats
    private val restCore: Boolean = atRest && params.taper == 0.0 && params.core == 0.0
    private val taperE: Double = if (restCore) TapFieldParams.BALANCED_CORE else params.taper
    private val taperEndE: Double = if (restCore) TapFieldParams.BALANCED_TAPER_END else params.taperEnd
    /** the cap on the context lead this field applies (nats; [TapFieldParams.capNats], or Balanced's at rest with [TapFieldParams.restLimits]): the learner of the context weight models the decision with it */
    val capInEffect: Double get() = capE
    /** the prior term of each candidate (cap applied, core not: that depends on the touch) */
    private val term = DoubleArray(n)
    /** the floored log prior of each candidate the context term is made of (NaN without a prior) and the largest of them (the learner of gamma reads them) */
    private val lnP = DoubleArray(n) { Double.NaN }
    var maxLnPrior: Double = Double.NaN
        private set
    private val inv: Double
    private val invY: Double
    /** the space bar's candidate index (-1: none) and the knots of its edge term: x ([colL]; [colR] the same array) and the added term */
    private val spaceIdx: Int
    private val colL: DoubleArray; private val colR: DoubleArray; private val colAdd: DoubleArray
    private val index = HashMap<Int, Int>(n * 2)
    /** per candidate: the candidates that can be eligible for a touch near its cell (itself first) */
    private val nearList: Array<IntArray>
    private val slack = 0.5 * geometry.pitch
    private val pair: Array<BooleanArray>

    init {
        val sPx = sigma * pitch; val sYPx = sigmaY * pitch
        inv = 1.0 / (2 * sPx * sPx); invY = 1.0 / (2 * sYPx * sYPx)
        for (i in 0 until n) {
            index[codes[i]] = i
            val k = keys[i]
            val o = centreOffset(codes[i])
            val ox = o?.get(0) ?: 0.0; val oy = o?.get(1) ?: 0.0
            val half = max(0.0, (k.w - pitch) / 2)
            x0[i] = k.cx - half + ox; x1[i] = k.cx + half + ox; yc[i] = k.cy + oy
        }
        // the bar's learned edge, inside its touch term: per letter column the constant that equalizes bar and letter at the moved edge (no prior)
        spaceIdx = index[KeyPrior.SPACE] ?: -1
        // knots: (x, term) at each column's center line, zero at the outer ends of the outermost columns; linear in between, zero outside (a term
        // continuous in x, so that every border with the bar is a continuous line: a step at a column's side would cut pieces off the letters there)
        val kx = ArrayList<Double>(); val kv = ArrayList<Double>()
        if (spaceIdx >= 0 && spaceEdge != null) {
            val bar = keys[spaceIdx]; val barTop = bar.cy - bar.h / 2
            val bl = bar.cx - bar.w / 2; val br = bar.cx + bar.w / 2
            val cols = ArrayList<DoubleArray>()   // center x, term, left, right
            for (i in 0 until n) {
                val k = keys[i]
                if (!(k.isLetter || k.isDigit) || Math.abs(k.cy + k.h / 2 - barTop) > 3.0) continue
                val l = max(k.cx - k.w / 2, bl); val r = min(k.cx + k.w / 2, br)
                if (r - l < 0.2 * k.w) continue
                // a guard as in the hit regions: never more than 0.3 pitch up (SpaceParams.MAX_SHIFT_P), never down
                val shift = spaceEdge(codes[i]).coerceIn(0.0, 0.30 * pitch)
                // and never closer than a quarter pitch below the letter's learned center: the letter keeps its own center and the taps around it
                val yb = max(barTop - shift, yc[i] + 0.25 * pitch)
                val add = if (shift > 0.0 && yb < barTop) max(0.0, ownTouch(rawTouch(i, k.cx, yb)) - ownTouch(rawTouch(spaceIdx, k.cx, yb))) else 0.0
                cols += doubleArrayOf(k.cx, add, l, r)
            }
            cols.sortBy { it[0] }
            if (cols.any { it[1] > 0.0 }) {
                kx += cols.first()[2]; kv += 0.0
                for (c in cols) { kx += c[0]; kv += c[1] }
                kx += cols.last()[3]; kv += 0.0
            }
        }
        colL = kx.toDoubleArray(); colAdd = kv.toDoubleArray(); colR = colL
        val nb = if (this.slip > 0) slipNeighboursOf(geometry, codes, slipDirections) else null
        slipTo = Array(n) { i -> nb?.get(i)?.first ?: IntArray(0) }
        slipLn = Array(n) { i -> nb?.get(i)?.second?.let { s -> DoubleArray(s.size) { ln(this.slip * s[it]) } } ?: DoubleArray(0) }
        if (prior != null) {
            val lp = DoubleArray(n)
            var maxLp = Double.NEGATIVE_INFINITY
            for (i in 0 until n) {
                var p = max(prior.prob(codes[i]), params.minProb)
                if (codes[i] == KeyPrior.SPACE && params.spaceFloor > 0) p = max(p, params.spaceFloor)
                lp[i] = ln(p); maxLp = max(maxLp, lp[i])
            }
            for (i in 0 until n) term[i] = max(params.gamma * (lp[i] - maxLp), -capE)
            digitTerm = (0 until n).filter { isDigit[it] }.maxOfOrNull { term[it] } ?: 0.0
            System.arraycopy(lp, 0, lnP, 0, n); maxLnPrior = maxLp
        }
        // the neighbor lists depend only on the layout: computed once per geometry and candidate set (a snapshot per key press reuses them)
        val t = topologyOf(geometry, codes, keys, index, params.reach + params.softReach * sqrt(2 * TapFieldParams.SOFT_MAX))
        nearList = t.near; pair = t.pair
    }

    fun isCandidate(code: Int): Boolean = index.containsKey(code)

    /** the center (x of the segment start, y; for a wide key the segment is [x0, x1]) the function uses for [code], px: (left, right, y); null for a non-candidate (debugging, tests) */
    fun centreOf(code: Int): DoubleArray? = index[code]?.let { doubleArrayOf((x0[it] + x1[it]) / 2, yc[it], x0[it], x1[it]) }

    /** the floored log prior of [code] inside the context term (NaN without a prior or for a key that is not a candidate) */
    fun lnPrior(code: Int): Double = index[code]?.let { lnP[it] } ?: Double.NaN

    /** whether a touch at ([x], [y]) lies in the core of the key [printed] (false without a core in the params or for a non-candidate) */
    fun inCore(x: Double, y: Double, printed: Int): Boolean = index[printed]?.let { (params.core > 0 && PriorRule.inCore(x, y, keys[it], pitch, params.core)) || (taperE > 0 && taperWeight(keys[it], x, y) == 0.0) } == true

    /** the prior term of [code] (no core limit), 0 for a key that is not a candidate */
    fun term(code: Int): Double = index[code]?.let { term[it] } ?: 0.0

    /** log p(x | [code]) up to the constant shared by all keys (natural log, per px^2 omitted); NEGATIVE_INFINITY for a non-candidate */
    fun logTouch(code: Int, x: Double, y: Double): Double = index[code]?.let { logTouchIdx(it, x, y) } ?: Double.NEGATIVE_INFINITY

    private fun rawTouch(i: Int, x: Double, y: Double): Double {
        val dx = if (x < x0[i]) x0[i] - x else if (x > x1[i]) x - x1[i] else 0.0
        val dy = y - yc[i]
        return -dx * dx * inv - dy * dy * invY
    }

    /** a key's own touch term from its Gaussian exponent [l]: [l] itself without the tail, else the narrow and the wide part mixed (narrow weight ln [lnCore]) */
    private fun ownTouch(l: Double, lnCore: Double = lnCoreW0): Double {
        if (tailW <= 0) return l
        val a = lnCore - lnCoreV + l / coreV; val b = lnTailW - lnTailS + l / tailS
        return if (a >= b) a + Math.log1p(Math.exp(b - a)) else b + Math.log1p(Math.exp(a - b))
    }

    private fun logTouchIdx(i: Int, x: Double, y: Double): Double {
        val l = rawTouch(i, x, y)
        val to = slipTo[i]
        if (tailW > 0) {
            // with the tail: the key's narrow and wide parts and, with the slip share, its adjacent letters' narrow parts (TouchModel's composition)
            var m = ownTouch(l, if (to.isEmpty()) lnCoreW0 else lnCoreWSlip)
            if (to.isNotEmpty()) {
                var s = 1.0
                val sl = slipLn[i]
                for (k in to.indices) {
                    val t = sl[k] - lnCoreV + rawTouch(to[k], x, y) / coreV
                    if (t > m) { s = s * Math.exp(m - t) + 1.0; m = t } else s += Math.exp(t - m)
                }
                return m + ln(s)
            }
            return withEdge(i, x, m)
        }
        if (to.isNotEmpty()) {
            // the letter's own Gaussian and, with the slip share, its adjacent letters' (the same widths, so the shared constant cancels)
            var m = lnStay + l; var s = 1.0
            val sl = slipLn[i]
            for (k in to.indices) {
                val t = sl[k] + rawTouch(to[k], x, y)
                if (t > m) { s = s * Math.exp(m - t) + 1.0; m = t } else s += Math.exp(t - m)
            }
            return m + ln(s)
        }
        return withEdge(i, x, l)
    }

    /** [l] plus the space bar's learned edge term at [x] when [i] is the bar (the knots' linear interpolation), else [l] */
    private fun withEdge(i: Int, x: Double, l: Double): Double {
        if (i != spaceIdx || colL.isEmpty() || x <= colL[0] || x >= colL[colL.size - 1]) return l
        var c = 1
        while (x > colL[c]) c++
        return l + colAdd[c - 1] + (colAdd[c] - colAdd[c - 1]) * (x - colL[c - 1]) / (colL[c] - colL[c - 1])
    }

    /** the knots of the bar's learned edge term: (x px, term) (tests, the key-target view); empty when the edge does not move */
    fun spaceColumns(): List<DoubleArray> = colL.indices.map { doubleArrayOf(colL[it], colAdd[it]) }

    /**
     * The key for a touch at ([x], [y]) (keyboard px) whose printed cell is that of [printed]. [why] (null or size >= 2): why[0] identifies the discrete
     * inputs of the decision at this point (which neighbors were eligible, whether the core applied), why[1] the chosen code; within a block of
     * points with equal why[0] the decision is an argmax of smooth scores (the key-target view samples it on that basis). For a non-candidate [printed]:
     * [printed], why = -1, -1. With [TapFieldParams.digitsByTouch] the side of the number row is part of why[0]: on each side the decision is an argmax
     * of smooth scores (on the digits' side the touch term alone).
     */
    fun decide(x: Double, y: Double, printed: Int, why: IntArray? = null): Int {
        val pi: Int = index[printed] ?: run { if (why != null) { why[0] = -1; why[1] = -1 }; return printed }
        val pk = keys[pi]
        // a touch given to [printed] from further outside its cell than the slack (keyboard margins): every candidate is looked at
        val far = x < pk.cx - pk.w / 2 - slack || x > pk.cx + pk.w / 2 + slack || y < pk.cy - pk.h / 2 - slack || y > pk.cy + pk.h / 2 + slack
        val list = if (far) null else nearList[pi]
        val m = list?.size ?: n
        // the number row by touch alone: if the eligible key whose touch term (less the reach penalty) is highest is a digit, the touch is that digit's;
        // otherwise it is decided among the keys that are not digits, as before. The prior knows nothing reliable about digits (see the parameter).
        if (digitsApart) {
            // the touch-best digit against the other keys, each with its context lead over the digits clamped at digitLead
            var bdT = Double.NEGATIVE_INFINITY; var bdI = -1; var bnS = Double.NEGATIVE_INFINITY
            var dm = (1 shl 27) or (if (far) 1 shl 28 else 0)
            for (q in -1 until m) {
                val i = if (q < 0) pi else if (list != null) list[q] else q
                if (q >= 0 && i == pi) continue
                val pen = if (i == pi) 0.0 else reachPenalty(i, x, y)
                if (pen < 0) continue
                if (i != pi) dm = dm xor ((i + 1) * 0x9E3779B1.toInt() ushr 4)
                val s = logTouchIdx(i, x, y) - pen
                if (isDigit[i]) { if (s > bdT) { bdT = s; bdI = i } }
                else { val v = s + min(params.digitLead, max(0.0, term[i] - digitTerm)); if (v > bnS) bnS = v }
            }
            if (bdI >= 0 && bdT >= bnS) { if (why != null) { why[0] = dm; why[1] = codes[bdI] }; return codes[bdI] }
        }
        // printed on a digit but going to the other side (learned centers moved a letter's up): the letters compete without the digit's core
        val pDigit = digitsApart && isDigit[pi]
        val core = !pDigit && params.core > 0 && PriorRule.inCore(x, y, pk, pitch, params.core)
        val wP = if (!pDigit && taperE > 0) taperWeight(pk, x, y) else 1.0
        val tP = term[pi]
        var best = if (pDigit) -1 else pi; var bs = if (pDigit) Double.NEGATIVE_INFINITY else logTouchIdx(pi, x, y) + tP
        var mask = (if (core) 1 shl 30 else 0) or (if (far) 1 shl 28 else 0) or (if (digitsApart) 1 shl 26 else 0)
        for (q in 0 until m) {
            val i = if (list != null) list[q] else q
            if (i == pi || (digitsApart && isDigit[i])) continue
            val pen = reachPenalty(i, x, y)
            if (pen < 0) continue
            mask = mask xor ((i + 1) * 0x9E3779B1.toInt() ushr 4)
            var t = term[i]
            if (core && t > tP) t = tP else if (wP < 1.0 && t > tP) t = tP + wP * (t - tP)
            val s = logTouchIdx(i, x, y) + t - pen
            if (s > bs) { bs = s; best = i }
        }
        if (best < 0) best = pi   // cannot happen (the touch-best key is eligible and not a digit); kept total
        // a key past a function key (meeting P's cell only at a corner a function key completes) never takes the touch: P keeps it
        if (params.walls && !pDigit && best != pi && !pair[pi][best]) { best = pi; mask = mask or (1 shl 29) }
        if (why != null) { why[0] = mask; why[1] = codes[best] }
        return codes[best]
    }

    /**
     * The key for a touch at ([x], [y]) printed on the function key with the cell [cell] (not a candidate): the code of the candidate that takes it, or
     * [KEEP]. The function key scores with the same touch term as a candidate (its center stretched to a segment when it is wide) and no context; a
     * candidate that shares a border with it (digits left out) with its touch term and its lead: gamma (ln P(k) - ln [share]) + [bias], at most [FunctionKeys.MAX_LEAD], times the weight
     * of the smooth core around the function key's middle ([TapFieldParams.BALANCED_CORE], in every mode), in which the key keeps the touch whatever
     * the candidates' learned centers say. A candidate that does not have the nearest point of its own cell takes nothing (no islands). A candidate the context does not expect leads by a negative amount, and a candidate's own cell is never
     * touched by this function: the function keys only lose area. Without a prior: [KEEP]. [why] as in [decide]. [odds] (null or size >= 1): the best
     * candidate's score less the function key's without [bias] (nats; negative infinity when none is in play), for the learner of the correction.
     */
    fun decideFunction(x: Double, y: Double, cell: Key, share: Double, bias: Double, why: IntArray? = null, odds: DoubleArray? = null): Int {
        if (why != null) { why[0] = -2; why[1] = -2 }
        if (odds != null) odds[0] = Double.NEGATIVE_INFINITY
        if (prior == null) return KEEP
        val w = taperWeight(cell, x, y, TapFieldParams.BALANCED_CORE, TapFieldParams.BALANCED_TAPER_END)
        if (w <= 0.0) return KEEP
        val half = max(0.0, (cell.w - pitch) / 2)
        val dx = max(max(cell.cx - half - x, x - cell.cx - half), 0.0); val dy = y - cell.cy
        val sf = ownTouch(-dx * dx * inv - dy * dy * invY)
        val lnShare = ln(max(share, FunctionKeys.MIN_SHARE))
        var best = -1; var bs = sf; var ob = Double.NEGATIVE_INFINITY
        var mask = 1 shl 25
        for (i in 0 until n) {
            if (isDigit[i] || !adjacent(cell, keys[i], pitch)) continue
            val pen = reachPenalty(i, x, y)
            if (pen < 0) continue
            mask = mask xor ((i + 1) * 0x9E3779B1.toInt() ushr 4)
            val raw = params.gamma * (lnP[i] - lnShare)
            val t = logTouchIdx(i, x, y) - pen
            fun lead(v: Double) = min(v, FunctionKeys.MAX_LEAD).let { if (it > 0) w * it else it }
            val s = t + lead(raw + bias)
            if (s > bs) { bs = s; best = i }
            if (odds != null) ob = max(ob, t + lead(raw) - sf)
        }
        if (odds != null) odds[0] = ob
        // only a key that has the point of its own cell nearest to the touch: what it takes is then one piece with the rest of its region
        if (best >= 0) {
            val k = keys[best]; val e = 0.01 * pitch
            val px = x.coerceIn(k.cx - k.w / 2 + e, k.cx + k.w / 2 - e); val py = y.coerceIn(k.cy - k.h / 2 + e, k.cy + k.h / 2 - e)
            if (decide(px, py, codes[best]) != codes[best]) { best = -1; mask = mask or (1 shl 29) }
        }
        val c = if (best < 0) KEEP else codes[best]
        if (why != null) { why[0] = mask; why[1] = c }
        return c
    }

    /**
     * Among the keys this function could give a touch at ([x], [y]) printed on [printed] (near the touch and not past a function key, as in [decide]),
     * the one other than [exclude] whose touch term is highest; -1 if there is none. The competitor of a tap in the per-tap record.
     */
    fun competitor(x: Double, y: Double, printed: Int, exclude: Int): Int {
        val pi = index[printed] ?: return -1
        var best = -1; var bl = Double.NEGATIVE_INFINITY
        for (i in 0 until n) {
            if (codes[i] == exclude || (params.walls && !pair[pi][i]) || (i != pi && !PriorRule.near(geometry, codes[i], x, y, params.reach))) continue
            val l = logTouchIdx(i, x, y)
            if (l > bl) { bl = l; best = codes[i] }
        }
        return best
    }

    /** the score [decide] gives [code] for a touch at ([x], [y]) printed on [printed] (touch term, context term with the mode's limits, reach penalty); NEGATIVE_INFINITY when [code] is not looked at (tests: continuity) */
    fun score(code: Int, x: Double, y: Double, printed: Int): Double {
        val pi = index[printed] ?: return Double.NEGATIVE_INFINITY; val i = index[code] ?: return Double.NEGATIVE_INFINITY
        if (i == pi) return logTouchIdx(pi, x, y) + term[pi]
        val pen = reachPenalty(i, x, y); if (pen < 0) return Double.NEGATIVE_INFINITY
        val core = params.core > 0 && PriorRule.inCore(x, y, keys[pi], pitch, params.core)
        val wP = if (taperE > 0) taperWeight(keys[pi], x, y) else 1.0
        val t = if (core) min(term[i], term[pi]) else if (wP < 1.0 && term[i] > term[pi]) term[pi] + wP * (term[i] - term[pi]) else term[i]
        return logTouchIdx(i, x, y) + t - pen
    }

    /** the smooth core's weight on another key's context lead over the printed key [pk] at ([x], [y]) (see [TapFieldParams.taper]) */
    private fun taperWeight(pk: Key, x: Double, y: Double, u0: Double = taperE, u1: Double = taperEndE): Double {
        val ax = 2 * (x - pk.cx) / pk.w; val ay = 2 * (y - pk.cy) / pk.h
        val a2 = ax * ax; val b2 = ay * ay
        val u = sqrt(sqrt(a2 * a2 + b2 * b2))
        if (u <= u0) return 0.0
        if (u >= u1) return 1.0
        val t = (u - u0) / (u1 - u0)
        return t * t * (3 - 2 * t)
    }

    /** the reach's cost (nats) of candidate [i] for a touch at ([x], [y]): 0 within [TapFieldParams.reach] pitches of its cell, the smooth penalty beyond (with [TapFieldParams.softReach]), -1 when it is not looked at */
    private fun reachPenalty(i: Int, x: Double, y: Double): Double {
        val k = keys[i]
        val dx = max(max(k.cx - k.w / 2 - x, x - (k.cx + k.w / 2)), 0.0); val dy = max(max(k.cy - k.h / 2 - y, y - (k.cy + k.h / 2)), 0.0)
        val d = sqrt(dx * dx + dy * dy) / pitch
        if (d <= params.reach) return 0.0
        if (params.softReach <= 0.0) return -1.0
        val e = (d - params.reach) / params.softReach; val pen = e * e / 2
        return if (pen > TapFieldParams.SOFT_MAX) -1.0 else pen
    }

    /** [decide] by the definition, over every candidate (tests) */
    fun decideBrute(x: Double, y: Double, printed: Int): Int {
        val pi = index[printed] ?: return printed
        // the number row by touch (with the digits' lead bounded): every candidate in reach, the touch-best digit against the other keys
        if (digitsApart) {
            var bdT = Double.NEGATIVE_INFINITY; var bdI = -1; var bnS = Double.NEGATIVE_INFINITY
            for (i in 0 until n) {
                val pen = if (i == pi) 0.0 else reachPenalty(i, x, y)
                if (pen < 0) continue
                val s = logTouchIdx(i, x, y) - pen
                if (isDigit[i]) { if (s > bdT) { bdT = s; bdI = i } } else { val v = s + min(params.digitLead, max(0.0, term[i] - digitTerm)); if (v > bnS) bnS = v }
            }
            if (bdI >= 0 && bdT >= bnS) return codes[bdI]
        }
        val pDigit = digitsApart && isDigit[pi]
        val core = !pDigit && params.core > 0 && PriorRule.inCore(x, y, keys[pi], pitch, params.core)
        val wP = if (!pDigit && taperE > 0) taperWeight(keys[pi], x, y) else 1.0
        var best = if (pDigit) -1 else pi; var bs = if (pDigit) Double.NEGATIVE_INFINITY else logTouchIdx(pi, x, y) + term[pi]
        for (i in 0 until n) {
            if (i == pi || (digitsApart && isDigit[i])) continue
            val pen = reachPenalty(i, x, y)
            if (pen < 0) continue
            val t = if (core) min(term[i], term[pi]) else if (wP < 1.0 && term[i] > term[pi]) term[pi] + wP * (term[i] - term[pi]) else term[i]
            val s = logTouchIdx(i, x, y) + t - pen
            if (s > bs) { bs = s; best = i }
        }
        if (best < 0) best = pi
        return if (pDigit || !params.walls || adjacentOrVia(pi, best)) codes[best] else codes[pi]
    }

    private fun adjacentOrVia(pi: Int, k: Int): Boolean {
        if (pi == k || adjacent(keys[pi], keys[k], pitch)) return true
        val via = geometry.keys.filter { g -> g.code != codes[pi] && g.code != codes[k] && adjacent(keys[pi], g, pitch) && adjacent(g, keys[k], pitch) }
        return via.isNotEmpty() && via.all { index.containsKey(it.code) }
    }

    companion object {
        /** [decideFunction]: the function key keeps the touch */
        const val KEEP = Int.MIN_VALUE

        /**
         * The largest slip share the decision function takes: at a letter's center an adjacent letter's touch term stays at least ln(1 / (0.015 x 1/2)) = 4.9
         * nats below the letter's own (a neighbor's share is at most a half), above the widest gap the context term could open at the first context weight (0.5 x ln 10^4 = 4.6). A
         * learned context weight goes up to 2 (18 nats), so the slip tail alone no longer protects a center: Balanced and Protected keep every key's middle
         * with their core ([TapFieldParams.BALANCED_CORE], 0.5); Free, by its own choice, lets a sure key cover its neighbors).
         */
        const val MAX_SLIP = 0.015

        /**
         * Whether the cells of [a] and [b] share a border: they touch (a gap of at most a twentieth of a pitch) along one axis and overlap by more than
         * that along the other. Cells that meet only at a corner are not neighbors: a region that crossed such a corner would join its key only at a
         * point.
         */
        fun adjacent(a: Key, b: Key, pitch: Double): Boolean {
            val tol = 0.05 * pitch
            val gapX = max(a.cx - a.w / 2 - (b.cx + b.w / 2), b.cx - b.w / 2 - (a.cx + a.w / 2))
            val gapY = max(a.cy - a.h / 2 - (b.cy + b.h / 2), b.cy - b.h / 2 - (a.cy + a.h / 2))
            return (gapX <= tol && gapX >= -tol && gapY < -tol) || (gapY <= tol && gapY >= -tol && gapX < -tol)
        }

        private class Topology(val geometry: KeyboardGeometry, val codes: IntArray, val reach: Double, val near: Array<IntArray>, val pair: Array<BooleanArray>)
        /** the last few topologies (one per reach in use: the modes' reaches differ, and the comparison of key-target modes builds them in turn) */
        private val topologies = java.util.concurrent.atomic.AtomicReferenceArray<Topology?>(TOPOLOGIES)
        @Volatile private var topologyNext = 0
        private const val TOPOLOGIES = 4

        /**
         * Which candidate can take a touch printed on which: the cells share a border, or every key that borders both is a candidate (two keys meeting
         * at a corner of four letters, a key across the corner of the row below or above); never past a function key (Backspace beside m and below l:
         * a region crossing there would join its key only at a point). With the reach, the touch decides which of them are near enough.
         */
        private fun topologyOf(geometry: KeyboardGeometry, codes: IntArray, keys: Array<Key>, index: Map<Int, Int>, reach: Double): Topology {
            for (i in 0 until TOPOLOGIES) topologies.get(i)?.let { if (it.geometry === geometry && it.reach == reach && it.codes.contentEquals(codes)) return it }
            val n = codes.size; val pitch = geometry.pitch; val all = geometry.keys
            val pair = Array(n) { i -> BooleanArray(n) { j -> i == j || adjacent(keys[i], keys[j], pitch) || run {
                val via = all.filter { g -> g.code != codes[i] && g.code != codes[j] && adjacent(keys[i], g, pitch) && adjacent(g, keys[j], pitch) }
                via.isNotEmpty() && via.all { index.containsKey(it.code) }
            } } }
            // per key: the candidates whose cell lies within the reach (plus half a pitch of slack) of its cell: all that can be near a touch it is given
            val r = reach * pitch + 0.5 * pitch
            val near = Array(n) { i -> (listOf(i) + (0 until n).filter { j -> j != i && rectDist(keys[i], keys[j]) <= r }).toIntArray() }
            return Topology(geometry, codes.copyOf(), reach, near, pair).also { topologies.set(topologyNext++ and (TOPOLOGIES - 1), it) }
        }

        private class Slips(val geometry: KeyboardGeometry, val codes: IntArray, val directions: DoubleArray, val nb: Array<Pair<IntArray, DoubleArray>>)
        private val slipsCache = java.util.concurrent.atomic.AtomicReferenceArray<Slips?>(TOPOLOGIES)
        @Volatile private var slipsNext = 0
        /** [TouchModel.slipNeighbours], kept for the last few layouts (it depends only on the layout, the candidates and the directions; a function is built per key press) */
        private fun slipNeighboursOf(geometry: KeyboardGeometry, codes: IntArray, directions: DoubleArray): Array<Pair<IntArray, DoubleArray>> {
            for (i in 0 until TOPOLOGIES) slipsCache.get(i)?.let { if (it.geometry === geometry && it.codes.contentEquals(codes) && it.directions.contentEquals(directions)) return it.nb }
            val nb = TouchModel.slipNeighbours(geometry, codes, directions)
            slipsCache.set(slipsNext++ and (TOPOLOGIES - 1), Slips(geometry, codes.copyOf(), directions.copyOf(), nb))
            return nb
        }

        /** distance between two cells (0 when they touch or overlap) */
        fun rectDist(a: Key, b: Key): Double {
            val dx = max(max(a.cx - a.w / 2 - (b.cx + b.w / 2), b.cx - b.w / 2 - (a.cx + a.w / 2)), 0.0)
            val dy = max(max(a.cy - a.h / 2 - (b.cy + b.h / 2), b.cy - b.h / 2 - (a.cy + a.h / 2)), 0.0)
            return sqrt(dx * dx + dy * dy)
        }

        /** whether the cells of [a] and [b] meet only at a corner */
        fun cornerOnly(a: Key, b: Key, pitch: Double): Boolean {
            val tol = 0.05 * pitch
            val gapX = max(a.cx - a.w / 2 - (b.cx + b.w / 2), b.cx - b.w / 2 - (a.cx + a.w / 2))
            val gapY = max(a.cy - a.h / 2 - (b.cy + b.h / 2), b.cy - b.h / 2 - (a.cy + a.h / 2))
            return Math.abs(gapX) <= tol && Math.abs(gapY) <= tol
        }

        /** the candidates of a geometry: letters, digits, the space bar, and (with [punctuation]) comma and period */
        fun candidates(g: KeyboardGeometry, punctuation: Boolean = true): IntArray =
            g.keys.filter { it.isLetter || it.isDigit || it.code == KeyPrior.SPACE || (punctuation && (it.code == ','.code || it.code == '.'.code)) }
                .map { it.code }.distinct().toIntArray()

        /** the shared width (letter pitches) of a touch model: the root mean of the letters' per-axis variances (before clamping) */
        fun sharedSigma(tm: TouchModel): Double {
            var s = 0.0; var c = 0
            for (p in tm.params) if (p.code in 'a'.code..'z'.code) { s += (p.cov.a + p.cov.d) / 2; c++ }
            return if (c == 0) 0.3 else sqrt(s / c)
        }

        /** the shared widths (letter pitches) across and up and down: the root means of the letters' horizontal and vertical variances (before clamping) */
        fun sharedSigmas(tm: TouchModel): DoubleArray {
            var sa = 0.0; var sd = 0.0; var c = 0
            for (p in tm.params) if (p.code in 'a'.code..'z'.code) { sa += p.cov.a; sd += p.cov.d; c++ }
            return if (c == 0) doubleArrayOf(0.3, 0.3) else doubleArrayOf(sqrt(sa / c), sqrt(sd / c))
        }

        /** the learned offsets of a touch model as px offsets (letters and digits; other keys none) */
        fun offsetsOf(tm: TouchModel): (Int) -> DoubleArray? = { code ->
            if ((code in 'a'.code..'z'.code || code in '0'.code..'9'.code) && tm.covers(code)) {
                val k = tm.geometry.byCode[code]!!; val c = tm.shiftedCentre(code)
                doubleArrayOf(c[0] - k.cx, c[1] - k.cy)
            } else null
        }
    }
}

/**
 * The next-key probability of the comma and period keys for the decision function. The n-gram knows no punctuation: its prior gives the end of a word a
 * probability and splits it by fixed shares ([KeyPriorParams]: period 6 %, comma 4 %). At a word start (nothing typed yet) the model's next-token
 * distribution at the boundary, when it was read for this word slot, gives the mass of the tokens that begin with a comma or a period directly after the
 * previous word (a mark typed after the space attaches to that word). Every value is floored at [BASE], so the keys keep their own area where nothing
 * is known.
 */
object PunctuationPrior {
    const val BASE = 0.01
    private val CODES = intArrayOf(','.code, '.'.code)

    /** [prior] with the comma and period entries set: [model] = (comma, period) masses at a word start, or null */
    fun apply(prior: KeyPrior, wordStart: Boolean, model: DoubleArray?, base: Double = BASE): KeyPrior {
        val c = if (wordStart && model != null) model[0] else prior.prob(','.code)
        val p = if (wordStart && model != null) model[1] else prior.prob('.'.code)
        return prior.withProbs(CODES, doubleArrayOf(maxOf(c, base), maxOf(p, base)))
    }

    /** the (comma, period) masses among [pieces] (token texts) with natural-log probabilities [logProbs]: tokens whose text begins with that mark */
    fun masses(pieces: List<String>, logProbs: DoubleArray): DoubleArray {
        val out = DoubleArray(2)
        for (i in 0 until minOf(pieces.size, logProbs.size)) {
            val s = pieces[i]
            if (s.isEmpty() || logProbs[i].isNaN()) continue
            when (s[0]) { ',' -> out[0] += kotlin.math.exp(logProbs[i]); '.' -> out[1] += kotlin.math.exp(logProbs[i]) }
        }
        return out
    }
}

/** A prior with everything but the flat floor of [kp] on [code]: the confidently wrong context of the worst-case simulation and tests. */
fun peakedPrior(code: Int, kp: KeyPriorParams): KeyPrior {
    val lexNext = DoubleArray(KeyPrior.CODES.size); lexNext[KeyPrior.indexOf(code)] = 1.0
    return KeyPrior.mix(lexNext, 1.0, kp.unknownFloor, kp, 1)
}

/** Connectivity and thinness of a label map (the tests of the decision function and of the key-target overlay use it). */
object RegionCheck {
    class Result(val problems: List<String>, val tips: Int, val pieces: Int)

    /**
     * Problems of the label map [g] ([w] x [h]): every label must be ONE 4-connected piece containing a [minWidth] x [minWidth] square of its own label,
     * apart from raster tips: pieces of at most [tipPx] pixels that touch a pixel of the same label diagonally (where a region narrows to a point, at
     * a corner where three regions meet, the pixel centers inside it can touch only at their corners). Anything else (an island, a second piece, a
     * piece without a square of [minWidth]) is a problem.
     */
    fun check(g: IntArray, w: Int, h: Int, minWidth: Int, tipPx: Int = 3, ignore: Int? = null, crumbsOk: Boolean = false): Result {
        val out = ArrayList<String>()
        val comp = IntArray(w * h) { -1 }
        val stack = IntArray(w * h)
        val sq = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x
            sq[p] = if (x == 0 || y == 0 || g[p - 1] != g[p] || g[p - w] != g[p] || g[p - w - 1] != g[p]) 1 else 1 + minOf(sq[p - 1], sq[p - w], sq[p - w - 1])
        }
        class Piece(val lab: Int, val size: Int, val thick: Boolean, val start: Int, val diag: Boolean)
        val pieces = ArrayList<Piece>()
        var nc = 0
        for (p0 in 0 until w * h) {
            if (comp[p0] >= 0) continue
            val lab = g[p0]; var sp = 0; stack[sp++] = p0; comp[p0] = nc
            var thick = false; var size = 0; var diag = false
            while (sp > 0) {
                val p = stack[--sp]; size++
                if (sq[p] >= minWidth) thick = true
                val x = p % w; val y = p / w
                if (x > 0 && comp[p - 1] < 0 && g[p - 1] == lab) { comp[p - 1] = nc; stack[sp++] = p - 1 }
                if (x < w - 1 && comp[p + 1] < 0 && g[p + 1] == lab) { comp[p + 1] = nc; stack[sp++] = p + 1 }
                if (y > 0 && comp[p - w] < 0 && g[p - w] == lab) { comp[p - w] = nc; stack[sp++] = p - w }
                if (y < h - 1 && comp[p + w] < 0 && g[p + w] == lab) { comp[p + w] = nc; stack[sp++] = p + w }
                for (dy in intArrayOf(-1, 1)) for (dx in intArrayOf(-1, 1)) {
                    val xx = x + dx; val yy = y + dy
                    if (xx in 0 until w && yy in 0 until h && g[yy * w + xx] == lab && g[y * w + xx] != lab && g[yy * w + x] != lab) diag = true
                }
            }
            pieces.add(Piece(lab, size, thick, p0, diag)); nc++
        }
        var tips = 0
        for ((lab, ps) in pieces.groupBy { it.lab }) {
            if (lab == ignore) continue   // no key (the keyboard's margins): any shape
            val main = ps.maxByOrNull { it.size }!!
            if (!main.thick) out.add("label $lab: its largest piece (${main.size} px) has no ${minWidth}x$minWidth square at ${main.start % w},${main.start / w}")
            for (p in ps) if (p !== main) {
                if (p.size <= tipPx && (p.diag || crumbsOk)) tips++
                else out.add("label $lab: a second piece of ${p.size} px at ${p.start % w},${p.start / w}")
            }
        }
        return Result(out, tips, pieces.size)
    }
}
