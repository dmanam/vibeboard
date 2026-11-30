// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.swipe.SwipeCandidate
import dev.vibeboard.engine.swipe.SwipeTrace
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * One row of numbers per swiped word (export `touch.swipe_log`, docs/vibeboard-collect-schema.md): the decoder's candidates and their score terms, whether
 * the model answered in time, what became of the word and where the word that finally stood ranks among the candidates, and the trace's length, time,
 * speed, edges and start. No letter, word, key or point of the trace is in a row: candidates are rows of scores in the decoder's order, the final word is a
 * rank. The words themselves live in memory ([SwipeTyping]) only until the outcome is known.
 */
object SwipeLog {
    /** rows kept in the store (oldest dropped) */
    const val MAX_ROWS = 500
    /** candidates described per row (the decoder's best) */
    const val CANDS = 5
    /** a number that could not be computed */
    const val NONE = -99999

    // model (field "model")
    const val MODEL_NONE = 0; const val MODEL_SKIPPED = 1; const val MODEL_TIMEOUT = 2; const val MODEL_KEPT = 3; const val MODEL_CHANGED = 4
    // outcome
    const val OUT_UNKNOWN = 0; const val OUT_KEPT = 1; const val OUT_REPLACED = 2; const val OUT_DELETED = 3; const val OUT_RETYPED = 4; const val OUT_RESWIPED = 5; const val OUT_FIXED = 6
    // start_kind
    const val START_UNKNOWN = -1; const val START_DETECTED = 0; const val START_GUARD_MOVED = 1; const val START_GUARD_TIMER = 2; const val START_GUARD_POPUP = 3

    val HEAD = listOf(
        "day", "build", "cands", "listed", "model", "model_wait_ms", "committed", "outcome", "outcome_slot", "final_rank", "final_strip", "final_in_lexicon",
        "final_shape_100", "final_lm_100", "len_100", "duration_ms", "speed_100", "speed_first_100", "speed_last_100", "points", "start_edge", "end_edge",
        "start_popup", "start_kind", "start_ms", "longpress_ms", "trimmed", "posture", "posture_one_100", "personal", "user_cands")
    val CAND = listOf("shape_100", "lm_100", "model_100", "user", "strip")
    /** schema 48, at the end so that rows of schema 42 stay readable ([padded]): the part of a candidate's lm_100 that comes from the user's own words */
    val TAIL = (0 until CANDS).map { "c${it}_user_lm_100" }
    val FIELDS: List<String> = HEAD + (0 until CANDS).flatMap { c -> CAND.map { "c${c}_$it" } } + TAIL
    /** a stored row with this version's fields (a row without the [TAIL] gets [NONE] there); null: not a row */
    fun padded(r: IntArray): IntArray? = when (r.size) {
        FIELDS.size -> r
        FIELDS.size - TAIL.size -> r.copyOf(FIELDS.size).also { it.fill(NONE, r.size, it.size) }
        else -> null
    }
    private val IX = HEAD.withIndex().associate { it.value to it.index }
    fun ix(name: String): Int = IX[name] ?: error(name)

    /** How the swipe started (PointerTracker / GestureGuard, main thread), read when the swipe is decoded. */
    class Start(val kind: Int, val ms: Int, val popup: Boolean, val longPressMs: Int)
    @Volatile @JvmStatic var lastStart: Start? = null

    @JvmStatic fun started(kind: Int, ms: Long, popup: Boolean, longPressMs: Int) { lastStart = Start(kind, ms.coerceIn(0L, 60_000L).toInt(), popup, longPressMs) }

    private fun r100(v: Double): Int = if (v.isFinite()) (v * 100).roundToInt().coerceIn(-9_999_999, 9_999_999) else NONE

    /**
     * A new row for a decoded swipe: [cands] the decoder's candidates (its order, best first), [strip] the words in strip order, [model] the model's
     * status and scores ([SwipeModel.Info], scores aligned with the first candidates), [trimmed] 0 / 1 run-on cut / 2 cut at the bar.
     */
    fun row(day: Int, build: Int, cands: List<SwipeCandidate>, listed: Int, strip: List<String>, model: SwipeModel.Info?, trace: SwipeTrace, g: KeyboardGeometry,
            trimmed: Int, start: Start?, posture: Int, postureOne: Double, personal: Int): IntArray {
        val r = IntArray(FIELDS.size) { NONE }
        r[ix("day")] = day; r[ix("build")] = build; r[ix("cands")] = cands.size; r[ix("listed")] = listed
        r[ix("model")] = model?.status ?: MODEL_NONE; r[ix("model_wait_ms")] = model?.waitMs?.roundToInt() ?: 0
        r[ix("committed")] = if (strip.isEmpty()) -1 else cands.indexOfFirst { it.word == strip[0] }
        r[ix("outcome")] = OUT_UNKNOWN; r[ix("outcome_slot")] = 0; r[ix("final_rank")] = -2; r[ix("final_strip")] = -2; r[ix("final_in_lexicon")] = -1
        val p = g.pitch
        val n = trace.size
        if (n >= 1) {
            var len = 0.0
            val cum = DoubleArray(n)
            for (i in 1 until n) { len += hypot((trace.xs[i] - trace.xs[i - 1]).toDouble(), (trace.ys[i] - trace.ys[i - 1]).toDouble()) / p; cum[i] = len }
            val dur = (trace.times[n - 1] - trace.times[0]).coerceAtLeast(0)
            r[ix("len_100")] = r100(len); r[ix("duration_ms")] = dur; r[ix("points")] = n
            if (dur > 0) {
                r[ix("speed_100")] = r100(len / dur * 1000)
                val third = dur / 3.0
                fun at(t: Double): Double { var i = 0; while (i < n - 1 && trace.times[i + 1] - trace.times[0] <= t) i++; return cum[i] }
                r[ix("speed_first_100")] = r100(at(third) / third * 1000); r[ix("speed_last_100")] = r100((len - at(2 * third)) / third * 1000)
            }
            r[ix("start_edge")] = edge(trace.xs[0].toDouble(), g); r[ix("end_edge")] = edge(trace.xs[n - 1].toDouble(), g)
        }
        if (start != null) { r[ix("start_popup")] = if (start.popup) 1 else 0; r[ix("start_kind")] = start.kind; r[ix("start_ms")] = start.ms; r[ix("longpress_ms")] = start.longPressMs }
        else { r[ix("start_kind")] = START_UNKNOWN }
        r[ix("trimmed")] = trimmed; r[ix("posture")] = posture; r[ix("posture_one_100")] = r100(postureOne); r[ix("personal")] = personal
        r[ix("user_cands")] = cands.take(CANDS).count { it.user }
        for (c in 0 until minOf(CANDS, cands.size)) {
            val o = HEAD.size + c * CAND.size
            r[o] = r100(cands[c].logLik); r[o + 1] = r100(cands[c].logLm)
            r[o + 2] = model?.scores?.getOrNull(c)?.let { r100(it) } ?: NONE
            r[o + 3] = if (cands[c].user) 1 else 0
            r[o + 4] = strip.indexOf(cands[c].word)
            r[FIELDS.size - TAIL.size + c] = r100(cands[c].logLm - cands[c].logLmBase)
        }
        return r
    }

    /** 0 inside, 1 within half a key of the left edge of the letters, 2 of the right edge */
    fun edge(x: Double, g: KeyboardGeometry): Int {
        val letters = g.keys.filter { it.code in 'a'.code..'z'.code }
        if (letters.isEmpty()) return 0
        val left = letters.minOf { it.cx - it.w / 2 }; val right = letters.maxOf { it.cx + it.w / 2 }
        return if (x < left + g.pitch / 2) 1 else if (x > right - g.pitch / 2) 2 else 0
    }

    /** The outcome: [finalRank] the final word's place in the decoder's whole ranked list (-1 not found by the search, -2 unknown). */
    fun outcome(r: IntArray, outcome: Int, slot: Int, finalRank: Int, finalStrip: Int) {
        r[ix("outcome")] = outcome; r[ix("outcome_slot")] = slot; r[ix("final_rank")] = finalRank; r[ix("final_strip")] = finalStrip
    }

    /** What the scores say of a final word the strip did not hold: in the lexicons, and its shape and language-model scores for this trace (null: not computable). */
    fun finalScores(r: IntArray, inLexicon: Boolean, shape: Double?, lm: Double?) {
        r[ix("final_in_lexicon")] = if (inLexicon) 1 else 0
        r[ix("final_shape_100")] = if (shape == null) NONE else r100(shape)
        r[ix("final_lm_100")] = if (lm == null) NONE else r100(lm)
    }
}
