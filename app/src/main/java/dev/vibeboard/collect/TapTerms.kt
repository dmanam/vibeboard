// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.decode.TapMode
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max

/**
 * Schema 25: what a sampled labeled tap ([TapSample.ext]) records of the single decision function and of the thumb's travel, numbers only (see
 * docs/vibeboard-collect-schema.md, "Schema 25"). With them the export can fit the prior's weight gamma (and the touch width) to the user's own taps by
 * maximum likelihood, and test whether where the thumb came from moves the landing point. Computed when the word's labels are stored (the collector's
 * thread), from the touch's own prior snapshot (memory only, [Tap.priorSnap]); same gate as every row of the sample ([Keep]).
 */
object TapTerms {
    val FIELDS = listOf(
        "kt_ready", "kt_mode", "kt_comp", "kt_lt_t_100", "kt_lt_c_100", "kt_sigma_100", "kt_lpn_100", "kt_lpm_100", "kt_model",
        "mv_same_dir", "mv_same_dist", "mv_same_dt", "mv_prev_dir", "mv_prev_dist", "mv_prev_dt", "mv_alt", "mv_rollover",
        "kt_vc", "kt_why", "kt_cause", "kt_acro")
    /** the number of fields written by schemas 25 to 27 (older rows are padded with -1 for the later ones) */
    const val FIELDS_V25 = 17
    /** the values of one row (compared by content, so that equal samples are equal) */
    class Ext(val v: IntArray) {
        override fun equals(other: Any?) = other is Ext && v.contentEquals(other.v)
        override fun hashCode() = v.contentHashCode()
        override fun toString() = v.contentToString()
    }
    /** a row of a document written before schema 25 */
    val NONE = Ext(IntArray(FIELDS.size) { -1 })
    /** a competitor whose touch term is more than this many nats below the target's is no competitor (kt_comp 0) */
    const val PLAUSIBLE_NATS = 8.0
    private const val MIN_PROB = 1e-4

    fun of(t: Tap, target: Int): Ext = try { Ext(compute(t, target)) } catch (_: Throwable) { NONE }

    private fun r100(v: Double) = Math.round(v * 100.0).toInt()

    /** direction of a move (dx right, dy down, any unit) in 8 sectors of 45 degrees: 0 right, 2 up, 4 left, 6 down */
    fun sector(dx: Double, dy: Double): Int = ((Math.round(atan2(-dy, dx) / (Math.PI / 4)).toInt() % 8) + 8) % 8
    /** distance in key pitches: 0 below 0.5, 1 to 1.5, 2 to 3, 3 beyond */
    fun distBin(d: Double): Int = when { d < 0.5 -> 0; d < 1.5 -> 1; d < 3.0 -> 2; else -> 3 }
    /** time between two touches going down: 0 below 120 ms, 1 to 200, 2 to 300, 3 to 500, 4 beyond */
    fun dtBin(ms: Long): Int = when { ms < 120 -> 0; ms < 200 -> 1; ms < 300 -> 2; ms < 500 -> 3; else -> 4 }

    /** what the learner of gamma gets from one labeled tap: the pair's terms, the context weight that decided the tap and the mode it was decided in */
    class GammaObs(val tap: dev.vibeboard.engine.learn.GammaTap, val gLive: Double, val mode: TapMode, val tail: Boolean = false)

    /**
     * For the learner of gamma ([VbLearner.onTap]; docs/engine-decoder.md, "Learning the context weight"): the label against its touch-nearest plausible
     * competitor under the decision function that decided the tap (its touch terms, the floored log priors of its context term, the core of the printed key
     * in Protected) and the context weight of that function; null without a prior snapshot, under the old rule, or without a plausible competitor.
     */
    fun gammaTap(t: Tap, target: Int): GammaObs? = gammaTap(t, target, KeyPriors.touchTail)

    /** [gammaTap] for both touch terms: the one in effect, and the other in shadow (its gLive NaN: it decided nothing; docs/engine-decoder.md "A touch term with a tail") */
    fun gammaTaps(t: Tap, target: Int): List<GammaObs> {
        // "Trust taps more in acronyms": a tap decided with the reduced weight in an acronym-like word is not evidence for the weight of ordinary words (a confident wrong prediction there is what the reduction is for)
        if (t.acroInfo and 4 != 0) return emptyList()
        val live = KeyPriors.touchTail
        val a = gammaTap(t, target, live) ?: return emptyList()
        val b = gammaTap(t, target, !live) ?: return listOf(a)
        return listOf(a, GammaObs(b.tap, Double.NaN, b.mode, b.tail))
    }

    private fun gammaTap(t: Tap, target: Int, tail: Boolean): GammaObs? {
        val s = t.priorSnap as? KeyPriors.Snapshot ?: return null
        if (t.priorState != KeyPriors.READY_SAME && t.priorState != KeyPriors.READY_CHANGED) return null
        if (KeyPriors.oldRule) return null
        val mode = if (KeyPriors.mode == TapMode.OFF) TapMode.PROTECTED else KeyPriors.mode
        val field = s.field(mode, tail)
        if (!field.isCandidate(target)) return null
        val x = Math.floor(t.x.toDouble()); val y = Math.floor(t.y.toDouble())
        val pc = if (t.stockCode != Tap.NO_CODE) t.stockCode else s.geometry.printedKey(x, y).code
        val tap = gammaTapOf(field, x, y, pc, target) ?: return null
        return GammaObs(tap, field.params.gamma, mode, tail)
    }

    /** the label [target] of a touch at ([x], [y]) printed on [pc] against its touch-nearest plausible competitor under [field] (null: none); the comparison of key-target modes uses it per configuration */
    fun gammaTapOf(field: dev.vibeboard.engine.decode.TapField, x: Double, y: Double, pc: Int, target: Int): dev.vibeboard.engine.learn.GammaTap? {
        if (!field.isCandidate(target)) return null
        val comp = field.competitor(x, y, pc, target)
        if (comp < 0) return null
        val ltT = field.logTouch(target, x, y); val ltC = field.logTouch(comp, x, y)
        if (!ltT.isFinite() || !ltC.isFinite() || ltC < ltT - PLAUSIBLE_NATS || ltT < ltC - PLAUSIBLE_NATS) return null
        val mx = field.maxLnPrior
        val rl = field.lnPrior(target) - mx; val rc = field.lnPrior(comp) - mx
        if (!rl.isFinite() || !rc.isFinite()) return null
        val rp = if (field.isCandidate(pc)) field.lnPrior(pc) - mx else rl
        return dev.vibeboard.engine.learn.GammaTap(ltT - ltC, rl, rc, if (rp.isFinite()) rp else rl, field.inCore(x, y, pc), target == pc, comp == pc, field.capInEffect)
    }

    private fun compute(t: Tap, target: Int): IntArray {
        val out = IntArray(FIELDS.size) { -1 }
        out[0] = t.priorState
        for (i in 1..8) out[i] = 0
        val s = t.priorSnap as? KeyPriors.Snapshot
        if (s != null && (t.priorState == KeyPriors.READY_SAME || t.priorState == KeyPriors.READY_CHANGED)) {
            val mode = if (KeyPriors.oldRule) 3 else when (KeyPriors.mode) { TapMode.FREE -> 2; TapMode.BALANCED -> 4; else -> 1 }   // kt_mode: 4 Balanced
            val field = s.field(when (mode) { 2 -> TapMode.FREE; 4 -> TapMode.BALANCED; else -> TapMode.PROTECTED })
            val x = Math.floor(t.x.toDouble()); val y = Math.floor(t.y.toDouble())
            val pc = if (t.stockCode != Tap.NO_CODE) t.stockCode else s.geometry.printedKey(x, y).code
            out[1] = mode
            if (field.isCandidate(target)) {
                val comp = field.competitor(x, y, pc, target)
                val ltT = field.logTouch(target, x, y)
                val ltC = if (comp < 0) Double.NEGATIVE_INFINITY else field.logTouch(comp, x, y)
                if (comp >= 0 && ltC >= ltT - PLAUSIBLE_NATS) {
                    fun lr(p: dev.vibeboard.engine.decode.KeyPrior) = ln(max(p.prob(target), MIN_PROB)) - ln(max(p.prob(comp), MIN_PROB))
                    out[2] = comp; out[3] = r100(ltT); out[4] = r100(ltC); out[5] = r100(field.sigma)
                    out[6] = r100(lr(s.ngram))
                    val m = s.model
                    if (m != null) { out[7] = r100(lr(m)); out[8] = 1 }
                }
            }
        }
        val p = t.pitch.toDouble()
        if (p > 0 && t.hasSame) {
            val dx = (t.x - t.sameX) / p; val dy = (t.y - t.sameY) / p
            out[9] = sector(dx, dy); out[10] = distBin(hypot(dx, dy)); out[11] = dtBin(t.downMs - t.sameDownMs)
        }
        if (p > 0 && t.hasPrev) {
            val dx = (t.x - t.prevX) / p; val dy = (t.y - t.prevY) / p
            out[12] = sector(dx, dy); out[13] = distBin(hypot(dx, dy)); out[14] = dtBin(t.downMs - t.prevDownMs)
            out[15] = if (t.prevSameSide) 0 else 1
        }
        out[16] = if (t.rollover) 1 else 0
        out[17] = BuildMark.versionCode
        out[18] = t.priorWhy
        out[19] = if (t.priorWordStart) t.priorCause else -1
        out[20] = t.acroInfo   // schema 49: 0 ordinary word; else kind (1 caps lock, 2 capitals, 3 learned) + 4 reduced weight decided + 8 the other rule would have decided another key
        return out
    }
}
