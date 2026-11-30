// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.io.Writer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Everything that is collected. Also what is stored on disk (as the same JSON as the export, without device information). */
class CollectData(
    val stats: StatsStore,
    val timing: TimingLog,
    val tuning: TuningLog,
) {
    fun merge(o: CollectData) { stats.merge(o.stats); timing.merge(o.timing); tuning.merge(o.tuning) }
    /** Adds data that was stored earlier than everything in this object. */
    fun mergeOlder(o: CollectData) { stats.merge(o.stats); timing.merge(o.timing, older = true); tuning.merge(o.tuning, older = true) }
    fun changeCount() = stats.changes + timing.changes + tuning.changes
    fun clear() { stats.clear(); timing.clear(); tuning.clear() }
    fun isEmpty() = stats.isEmpty() && timing.isEmpty() && tuning.isEmpty()
}

/**
 * JSON encoding of [CollectData]; the schema is documented in docs/vibeboard-collect-schema.md. Rows are arrays of
 * numbers (booleans as 0/1) whose column names are listed in the same file under "fields". Version 1.
 *
 * Writing and reading are streaming: the document (several MB with a full tap sample) is never held as a text or as a tree of
 * objects, and the live data is only locked for the short time it takes to copy it, so saving cannot stall typing or
 * strain the heap of the input method process.
 */
object CollectCodec {
    /** 14: tuning events gain model_ctx (how much context the model had when it scored the event: buckets of tokens and words, warm or rebuilt, position in the field and the sentence) and pred (next-word prediction events: source and relative score of each shown slot, when the model answered, the tapped slot); 13: touch.swipe_fit (the personal swipe statistics, 25 sums per profile and week, whole batches of kept swipes); 12: cascade (the on-device model as a second opinion) on the decoder element; 11: touch.near_edge (counts of taps near the space bar's printed top edge); 10: every log-probability-like number of the tuning log is relative to the typed string's own value and rounded to 0.25 nat (RelativeScores); 9: would_kind, would_index, stock_autocorrect, stock_index, live_index on the decoder element (the shadow decoder now scores as the live one would, whatever the switch says); 8: known_user on the decoder element; 7: lm_kind, ngram_status, ngram_lp; 6: late_change, late_gain; 5: live_reason; 4: the decoder element has live_decision; 3: tuning events carry the shadow decoder's numbers (element 10); 2: profiles have a geometry signature and a key table (version 1 documents load: no signature, no table) */
    /** 15: decoder.personal_store and the third element of each pred slot (the personal language store's capped weight, as round(log2) + 10; 0 none, -1 not in use), pred slot source 3 (the store's continuations) */
    /** 16: decoder.rule_version (the version of the live decision rule the would-be decision was taken with, LiveDecoder.RULE_VERSION; 0 or absent: older, version 1) */
    /** 17: the cascade element of the decoder gains asked, in_time, answer_ms, commit_ms, would_in_time, would_in_time_index (every-word asking of the model, live and shadow) */
    /** 18: export-only keys learned_corrections_automatic (now: automatic replacements made), _offered, _undone, _automatic_pairs; timing stages of the adaptive commit wait and the model engine's failures and blocks */
    /** 19: decoder.prev_check (the right-context check of the word once the next one was committed: status, alternatives, leads, would-propose, what was kept) */
    /** 20: each decoder candidate gains user_lp (what the user's own words add to its n-gram score, nats, rounded to 0.25; null without the n-gram) and user_word (a word of the user's dictionaries or the personal store outside the lexicon) */
    /** 21: model_ctx rows gain sample_weight (shadow scoring sampled one word in N: 1/p weights); pred arrival 7 (model predictions only after a pause: a touch came first); scorecard counters sc.<arm>.* */
    /** 23: tuning events gain ref (shared with the correction log entry of the word, 0 none) and taught (the corrected outcome the user taught on the review screen, see TaughtOutcome); export-only keys learned_corrections_blocked, _protected, _taught; counters review.* */
    /** 24: decoder.short_kind (the typed string's short-word class for rule version 8: bit 1 the short-unknown bonus was added to it, bit 2 it is a one-letter chat abbreviation, LiveDecoder.CHAT_LETTER_BONUS); decoder_fields also names segment (written since 22) */
    /** 27: export-only keys mix_weights_fields, mix_weights_in_effect ("ngram,model": the word-mixture weights the decision uses now) and mix_weights_custom (1 when they are the user's own, switch vb_custom_mix) */
    /** 28: touch.posture (per profile, posture and key the posterior-weighted landing sums), touch.posture_model (the posture detector's learned sums) and touch.calibration (the user's calibration rounds: per-tap numbers of a fixed public sentence with the posture label; only when the user ran one) */
    /** 29: export-only key mix_margin_in_effect (the mixture's replacement margin as the word decision takes it now; the user's own number while vb_custom_mix is on and the margin is set) */
    /** 30: decoder events gain build (the app versionCode) and model_marker (the first 8 hex digits of the installed model file's SHA-256 as a number, 0 none); sampled taps gain kt_vc (versionCode), kt_why (why no prior was ready, KeyPriors.WHY_*, 0 ready) and kt_cause (what produced a word start, KeyPriors.CAUSE_*, -1 not a word start); counters prior.b<versionCode>.*, prior.ws.cause.*, prior.ws.why.* */
    /** 31: export-only keys personal_store_* (numbers about the personal store: entries, known, kept once or twice, outside the lexicon, slip-like, clean-up list length, doubted, vouched, fixed, frequency bands) and counters personal.* */
    /** 32: top-level battery block and header field quiet (the CPU time account and the quiet switch: docs/vibeboard-collect-schema.md, docs/engine-decoder.md section 67); counters cpu.q0.* and cpu.q1.* */
    /** 33: export-only keys key_gamma_in_effect (the key decision's context weight gamma in effect, three decimals), key_gamma_custom (1 when it is the user's own, switch vb_custom_gamma), key_decision_version (the version of the key decision's touch term, KeyDecision.VERSION) and learner_gamma_resets */
    /** 34: battery.model (what the model cost per build and thread setting: calls, wall and CPU time, CPU time outside calls, words; docs/engine-decoder.md section 71) and counters cpu.m.BUILD.tN.wW.*; the thread settings in effect */
    /** 37: export-only keys learner_word{i}_review (per learned weight: estimate, range over the two label models, standard error, applied; then words not learned and the rule and key decision versions of the block), learner_word_review_fields and learner_word_resets; the margins in learner_word{i}_applied/_estimate are always the defaults (docs/engine-decoder.md section 75) */
    /** 39: counters prior.first_age.KIND.R|P.BIN and prior.first_age.N (the age of the model table's request at the first tap of a word, a small histogram, numbers only) and the export-only key key_table_first_age_edges (the bins' lower edges in ms; docs/vibeboard-collect-schema.md, docs/engine-decoder.md section 82) */
    /** 40: the decoder row gains a 30th element, dual (the head-to-head of the live and the comparison model on the word: status, the readings each rule would commit, margins, in-time flags, call times, which reading the final text matched, how the word ended; docs/engine-decoder.md "Two models at once"); counters dual.* */
    /** 41: the decoder row gains a 31st element, fix (numbers about a word the user changed by hand afterwards or whose correction was restored: the final word's rank and lead in the decoder's full ranking, the edit classes, dictionary membership, length, the typed string's store status, model asked and in time, posture; docs/engine-decoder.md "What the user fixes by hand"); counters personal.fix_pending, personal.fix_pending_known */
    /** 42: touch.swipe_log (one row of numbers per swiped word: the candidates' scores, the model, the outcome and the final word's rank, the trace's length, time, speed, edges and start; docs/vibeboard-collect-schema.md); touch.swipe_fit rows now hold single kept swipes (no batch of ten) */
    /** 45: the top-level settings block (the preferences in effect: key, type, value, default, changed; text settings only as key names in omitted; docs/vibeboard-collect-schema.md) */
    /** 46: the touch term with a tail: header fields key_touch_tail, key_decision_versions, learner_gamma_seeded, learn_gamma_tail_free/_protected/_balanced; counters touch_tail.* (docs/vibeboard-collect-schema.md) */
    /** 47: the comparison of key-target modes: header fields compare_modes, compare_modes_configs, compare_modes_acting, compare_modes_gamma, compare_modes_cap; counters modes.* (docs/vibeboard-collect-schema.md) */
    /** 48: tap position and key group: header fields kpos_positions, kpos_who, kpos_groups, kpos_whats, kpos_rare (the vocabulary); counters kpos.POSITION.WHO.GROUP.WHAT (docs/vibeboard-collect-schema.md) */
    /** 49: sampled taps gain kt_acro (0 an ordinary word; otherwise the kind of acronym-like word, 1 caps lock, 2 capitals typed with Shift, 3 the start of a learned all-capitals word, plus 4 when the reduced context weight decided the key and 8 when the other rule would have decided another key; -1 rows of earlier documents); counters acro.* (setting "Trust taps more in acronyms", vb_acronym_trust; docs/vibeboard-collect-schema.md, docs/engine-decoder.md section 125) */
    const val SCHEMA = 49


    val CELL_FIELDS = listOf("n", "sum_dx", "sum_dy", "sum_dxdx", "sum_dydy", "sum_dxdy",
        "n_m", "m_sum_dx", "m_sum_dy", "m_sum_dxdx", "m_sum_dydy", "m_sum_dxdy",
        "sum_mx", "sum_my", "sum_mxmx", "sum_mymy", "sum_mxmy", "sum_mxdx", "sum_mxdy", "sum_mydx", "sum_mydy", "far")
    val SAMPLE_FIELDS = listOf("profile", "tier", "target", "pressed", "dx_100", "dy_100", "ctx", "interval_prev_ms",
        "interval_same_ms", "duration_ms", "prev_same_key", "prev_same_dx_100", "prev_same_dy_100", "prev_key",
        "major_100", "minor_100", "orientation_100", "swapped", "position", "length_class") + TapTerms.FIELDS
    val TUNING_FIELDS = listOf("day", "field_class", "typed_length", "chosen_index", "commit_kind", "autocorrected",
        "undone", "fixed_later", "stage_ms", "candidates", "decoder", "model_ctx", "pred", "ref", "taught")
    val DECODER_FIELDS = listOf("ms", "lexicon_size", "personal", "taps", "hidden_space", "final_index", "committed_is_final", "final_is_typed", "candidates", "live_decision", "live_reason", "late_change", "late_gain", "lm_kind", "ngram_status", "known_user", "would_kind", "would_index", "stock_autocorrect", "stock_index", "live_index", "cascade", "personal_store", "rule_version", "prev_check", "segment", "short_kind", "build", "model_marker", "dual", "fix")
    val DECODER_CANDIDATE_FIELDS = listOf("touch_ll", "uni_lp", "lm_whole_word_logprob", "letters", "words", "is_literal", "equals_typed", "equals_committed", "hb_index", "ngram_lp", "user_lp", "user_word")
    val KEY_FIELDS = listOf("code", "cx", "cy", "cell_width", "cell_height")
    val HIT_FIELDS = listOf("code", "offset_x_px", "offset_y_px", "n", "space_edge_px")
    val CANDIDATE_FIELDS = listOf("score", "source_kind", "shown_slot", "length", "edit_distance", "same_as_typed",
        "lm_first_token_logprob", "lm_whole_word_logprob", "lm_token_count")

    // ---- writing

    fun toText(data: CollectData, meta: Map<String, String> = emptyMap(), settings: String? = null): String =
        StringWriter().also { write(data, meta, it, settings) }.toString()

    /** gzip of the document, as stored on disk and exported. */
    fun toGzip(data: CollectData, meta: Map<String, String> = emptyMap()): ByteArray {
        val o = ByteArrayOutputStream(64 * 1024)
        writeGzip(data, meta, o)
        return o.toByteArray()
    }

    /** Writes the gzip document to [out] and closes it. */
    fun writeGzip(data: CollectData, meta: Map<String, String>, out: OutputStream, settings: String? = null) {
        BufferedWriter(OutputStreamWriter(GZIPOutputStream(out, 16 * 1024), Charsets.UTF_8), 16 * 1024).use { write(data, meta, it, settings) }
    }

    fun write(data: CollectData, meta: Map<String, String>, out: Writer, settings: String? = null) {
        val stats = data.stats.snapshot()
        val stages = synchronized(data.timing) { data.timing.stages.entries.sortedBy { it.key }.map { it.key to it.value.copy() } }
        val timingRing = data.timing.ring.toList()
        val tuningEvents = data.tuning.ring.toList()
        Enc(out).document(stats, stages, timingRing, tuningEvents, meta, settings)
    }

    private class Enc(val w: Writer) {
        fun raw(s: String) = w.write(s)
        fun str(v: String) {
            w.write("\"")
            for (ch in v) when {
                ch == '"' -> w.write("\\\"")
                ch == '\\' -> w.write("\\\\")
                ch < ' ' -> w.write("\\u%04x".format(ch.code))
                else -> w.write(ch.code)
            }
            w.write("\"")
        }
        fun name(n: String) { str(n); w.write(":") }
        fun i(v: Int) = w.write(v.toString())
        fun l(v: Long) = w.write(v.toString())
        fun b(v: Boolean) = w.write(if (v) "1" else "0")
        /** JSON has no NaN or infinity (a log-probability of -inf is possible): those become null */
        fun d(v: Double) = w.write(if (v.isFinite()) v.toString() else "null")
        fun f(v: Float?) = w.write(if (v == null || !v.isFinite()) "null" else v.toString())
        fun strs(v: List<String>) = list(v) { str(it) }
        inline fun <T> list(items: Iterable<T>, each: (T) -> Unit) {
            w.write("[")
            var first = true
            for (x in items) { if (!first) w.write(","); first = false; each(x) }
            w.write("]")
        }
        /** a row of integers */
        fun ints(vararg v: Int) { w.write("["); for (k in v.indices) { if (k > 0) w.write(","); w.write(v[k].toString()) }; w.write("]") }

        fun document(s: StatsStore, stages: List<Pair<String, StageStats>>, timingRing: List<TimingEvent>, tuningEvents: List<TuningEvent>, meta: Map<String, String>, settings: String? = null) {
            val keyCodes = sortedSetOf<Int>()
            val cells = s.cells.entries.sortedWith(compareBy({ it.key.week }, { it.key.profile }, { it.key.tier.ordinal }, { it.key.target }, { it.key.ctx.ordinal }, { it.key.speed }))
            val conf = s.confusion.entries.sortedWith(compareBy({ it.key.week }, { it.key.profile }, { it.key.tier.ordinal }, { it.key.target }, { it.key.pressed }))
            val race = s.race.entries.sortedWith(compareBy({ it.key.week }, { it.key.profile }, { it.key.tier.ordinal }, { it.key.gapBin }, { it.key.cross }, { it.key.rollover }, { it.key.travelBin }, { it.key.swapped }))
            val counters = s.counters.entries.sortedWith(compareBy({ it.key.week }, { it.key.name }))
            val edgeRows = s.edge.entries.sortedWith(compareBy({ it.key.week }, { it.key.profile }, { it.key.mode }, { it.key.side }, { it.key.xBucket }, { it.key.distBucket }, { it.key.key }))
            val swipeRows = s.swipeSums.entries.sortedWith(compareBy({ it.key.week }, { it.key.profile }))
            val hists = s.hists.entries.sortedWith(compareBy({ it.key.name }, { it.key.profile }, { it.key.side }))
            for (c in cells) keyCodes.add(c.key.target)
            for (c in conf) { keyCodes.add(c.key.target); keyCodes.add(c.key.pressed) }
            for (table in s.keyTables.values) for (k in table) keyCodes.add(k.code)
            for (rows in s.hitOffsets.values) for (h in rows) keyCodes.add(h.code)
            for (t in s.sampleSpace) { keyCodes.add(t.target); keyCodes.add(t.pressed); if (t.prevSameKey != 0) keyCodes.add(t.prevSameKey); if (t.prevKey != 0) keyCodes.add(t.prevKey) }
            for (t in s.sample) { keyCodes.add(t.target); keyCodes.add(t.pressed); if (t.prevSameKey != 0) keyCodes.add(t.prevSameKey); if (t.prevKey != 0) keyCodes.add(t.prevKey) }

            raw("{"); name("schema"); i(SCHEMA)
            raw(","); name("kind"); str("vibeboard-collect")
            for ((k, v) in meta) { raw(","); name(k); str(v) }
            raw(","); name("keys"); raw("{")
            var first = true
            for (k in keyCodes) { if (!first) raw(","); first = false; name(k.toString()); str(Keys.name(k)) }
            raw("}")
            raw(","); name("profiles"); list(s.profiles.withIndex()) { (id, p) ->
                raw("{"); name("id"); i(id); raw(","); name("landscape"); b(p.landscape)
                raw(","); name("width_px"); i(p.widthPx); raw(","); name("height_px"); i(p.heightPx)
                raw(","); name("pitch_px"); f(p.pitch); raw(","); name("row_height_px"); f(p.rowHeight)
                raw(","); name("layout"); str(p.layout); raw(","); name("one_handed"); i(p.oneHanded)
                raw(","); name("split"); b(p.split); raw(","); name("floating"); b(p.floating); raw(","); name("number_row"); b(p.numberRow)
                raw(","); name("signature"); str(p.signature)
                raw(","); name("key_fields"); strs(KEY_FIELDS)
                raw(","); name("key_table"); list(s.keyTables[id] ?: emptyList()) { k -> raw("["); i(k.code); raw(","); f(k.cx); raw(","); f(k.cy); raw(","); f(k.width); raw(","); f(k.height); raw("]") }
                raw(","); name("hit_fields"); strs(HIT_FIELDS)
                raw(","); name("hit_offsets"); list(s.hitOffsets[id] ?: emptyList()) { h -> raw("["); i(h.code); raw(","); f(h.offsetX); raw(","); f(h.offsetY); raw(","); i(h.n); raw(","); f(h.spaceEdge); raw("]") }
                raw("}")
            }

            raw(","); name("touch"); raw("{")
            name("cell_fields"); strs(CELL_FIELDS)
            raw(","); name("cells"); list(cells) { (k, c) ->
                raw("["); i(k.profile); raw(","); i(k.week); raw(","); i(k.tier.ordinal); raw(","); i(k.target); raw(","); i(k.ctx.ordinal); raw(","); i(k.speed)
                for (v in c.v) { raw(","); d(v) }
                raw("]")
            }
            raw(","); name("confusion"); list(conf) { (k, n) ->
                raw("["); i(k.profile); raw(","); i(k.week); raw(","); i(k.tier.ordinal); raw(","); i(k.target); raw(","); i(k.pressed); raw(","); l(n); raw("]")
            }
            raw(","); name("race"); raw("{"); name("gap_edges_ms"); list(StatsStore.GAP_EDGES_MS) { i(it) }
            raw(","); name("rows"); list(race) { (k, n) ->
                raw("["); i(k.profile); raw(","); i(k.week); raw(","); i(k.tier.ordinal); raw(","); i(k.gapBin); raw(","); b(k.cross); raw(","); b(k.rollover)
                raw(","); i(k.travelBin); raw(","); b(k.swapped); raw(","); l(n); raw("]")
            }
            raw("}")
            raw(","); name("near_edge"); raw("{"); name("fields"); strs(NearEdge.FIELDS)
            raw(","); name("rows"); list(edgeRows) { (k, a) ->
                raw("["); i(k.profile); raw(","); i(k.week); raw(","); i(k.mode); raw(","); i(k.side); raw(","); i(k.xBucket); raw(","); i(k.distBucket); raw(","); i(k.key)
                raw(","); l(a[0]); raw(","); l(a[1]); raw("]")
            }
            raw("}")
            raw(","); name("swipe_fit"); raw("{"); name("fields"); strs(dev.vibeboard.engine.swipe.SwipeSums.FIELDS)
            raw(","); name("rows"); list(swipeRows) { (k, a) ->
                raw("["); i(k.profile); raw(","); i(k.week); for (v in a) { raw(","); d(v) }; raw("]")
            }
            raw("}")
            raw(","); name("counters"); list(counters) { (k, n) -> raw("["); i(k.week); raw(","); str(k.name); raw(","); l(n); raw("]") }
            raw(","); name("histograms"); list(hists) { (k, h) ->
                val spec = HistSpecs.byName(k.name)
                raw("{"); name("profile"); i(k.profile); raw(","); name("name"); str(k.name); raw(","); name("side"); i(k.side)
                raw(","); name("lo"); d(spec?.lo ?: 0.0); raw(","); name("width"); d(spec?.width ?: 1.0); raw(","); name("zero_bin"); b(spec?.zeroBin ?: false)
                raw(","); name("bins"); list(h.asList()) { l(it) }; raw("}")
            }
            raw(","); name("sample"); raw("{"); name("seen"); l(s.sampleSeen); raw(","); name("fields"); strs(SAMPLE_FIELDS)
            raw(","); name("rows"); list(s.sample) { t ->
                ints(t.profile, t.tier, t.target, t.pressed, t.dx100, t.dy100, t.ctx, t.intervalPrevMs, t.intervalSameMs, t.durationMs,
                    t.prevSameKey, t.prevSameDx100, t.prevSameDy100, t.prevKey, t.major100, t.minor100, t.orientation100,
                    if (t.swapped) 1 else 0, t.pos, t.lenClass, *t.ext.v)
            }
            raw("}")
            raw(","); name("sample_space"); raw("{"); name("seen"); l(s.sampleSpaceSeen); raw(","); name("fields"); strs(SAMPLE_FIELDS)
            raw(","); name("rows"); list(s.sampleSpace) { t ->
                ints(t.profile, t.tier, t.target, t.pressed, t.dx100, t.dy100, t.ctx, t.intervalPrevMs, t.intervalSameMs, t.durationMs,
                    t.prevSameKey, t.prevSameDx100, t.prevSameDy100, t.prevKey, t.major100, t.minor100, t.orientation100,
                    if (t.swapped) 1 else 0, t.pos, t.lenClass, *t.ext.v)
            }
            raw("}")
            // schema 28: posture (docs/engine-decoder.md, "Posture")
            val pcells = s.postureCells.entries.sortedWith(compareBy({ it.key.profile }, { it.key.posture }, { it.key.target }))
            raw(","); name("posture"); raw("{"); name("fields"); strs(listOf("profile", "posture", "target") + StatsStore.POSTURE_FIELDS)
            raw(","); name("rows"); list(pcells) { (k, a) -> raw("["); i(k.profile); raw(","); i(k.posture); raw(","); i(k.target); for (v in a) { raw(","); d(v) }; raw("]") }
            raw("}")
            raw(","); name("posture_model"); list((s.postureModel ?: DoubleArray(0)).asList()) { d(it) }
            raw(","); name("swipe_log"); raw("{"); name("fields"); strs(dev.vibeboard.swipe.SwipeLog.FIELDS)
            raw(","); name("rows"); list(s.swipeLog) { r -> ints(*r) }
            raw("}")
            raw(","); name("bksp_log"); raw("{"); name("fields"); strs(BkspLog.FIELDS)
            raw(","); name("rows"); list(s.bkspLog) { r -> ints(*r) }
            raw("}")
            raw(","); name("calibration"); raw("{"); name("fields"); strs(VbPosture.CALIB_FIELDS)
            raw(","); name("rows"); list(s.calibration.entries.sortedBy { it.key }.flatMap { it.value }) { r -> ints(*r) }
            raw("}")
            raw("}") // touch

            raw(","); name("tuning"); raw("{"); name("fields"); strs(TUNING_FIELDS); raw(","); name("candidate_fields"); strs(CANDIDATE_FIELDS)
            raw(","); name("decoder_fields"); strs(DECODER_FIELDS); raw(","); name("decoder_candidate_fields"); strs(DECODER_CANDIDATE_FIELDS)
            raw(","); name("events"); list(tuningEvents) { e ->
                val o = e.outcome
                raw("["); l(e.day); raw(","); i(e.fieldClass); raw(","); i(e.typedLength); raw(","); i(o.chosenIndex); raw(","); i(o.commitKind)
                raw(","); b(o.autocorrected); raw(","); b(o.undone); raw(","); b(o.fixedLater)
                raw(","); list(o.stageMs) { raw("["); str(it.first); raw(","); f(it.second); raw("]") }
                raw(","); list(e.candidates) { c ->
                    raw("["); i(c.score); raw(","); i(c.sourceKind); raw(","); i(c.shownSlot); raw(","); i(c.length); raw(","); i(c.editDistance)
                    raw(","); b(c.sameAsTyped); raw(","); f(c.lmFirstTokenLogprob); raw(","); f(c.lmWholeWordLogprob)
                    raw(",")
                    val tokens = c.lmTokenCount
                    if (tokens == null) raw("null") else i(tokens)
                    raw("]")
                }
                raw(",")
                val dec = e.decoder
                if (dec == null) raw("null") else {
                    raw("["); f(dec.ms); raw(","); i(dec.lexiconSize); raw(","); b(dec.personal); raw(","); i(dec.taps); raw(","); b(dec.hiddenSpace)
                    raw(","); i(dec.finalIndex); raw(","); i(dec.committedIsFinal); raw(","); i(dec.finalIsTyped); raw(",")
                    list(dec.candidates) { c ->
                        raw("["); f(c.touchLl); raw(","); f(c.uniLp); raw(","); f(c.lmWholeWordLogprob); raw(","); i(c.letters); raw(","); i(c.words)
                        raw(","); b(c.isLiteral); raw(","); b(c.equalsTyped); raw(","); b(c.equalsCommitted); raw(","); i(c.hbIndex); raw(","); f(c.ngramLp); raw(","); f(c.userLp); raw(","); b(c.userWord); raw("]")
                    }
                    raw(","); b(dec.live); raw(","); i(dec.liveReason); raw(","); b(dec.lateChange); raw(","); f(dec.lateGain); raw(","); i(dec.lmKind); raw(","); i(dec.ngramStatus); raw(","); b(dec.knownViaUser); raw(","); i(dec.wouldKind); raw(","); i(dec.wouldIndex); raw(","); i(dec.stockAutocorrect); raw(","); i(dec.stockIndex); raw(","); i(dec.liveIndex); raw(",")
                    dec.cascade.let { cl -> if (cl == null) raw("null") else { raw("["); i(cl.status); raw(","); i(cl.change); raw(","); f(cl.waitMs); raw(","); i(cl.unsure); raw(","); i(cl.setMask); raw(","); i(cl.would); raw(","); i(cl.wouldIndex); raw(","); i(cl.asked); raw(","); i(cl.inTime); raw(","); f(cl.answerMs); raw(","); f(cl.commitMs); raw(","); i(cl.wouldInTime); raw(","); i(cl.wouldInTimeIndex); raw(","); i(cl.modelWhy); raw("]") } }
                    raw(","); i(dec.personalStore); raw(","); i(dec.ruleVersion)
                    raw(","); dec.prev.let { pl -> if (pl == null) raw("null") else { raw("["); i(pl.status); raw(","); i(pl.alts); raw(","); f(pl.leadLeft); raw(","); f(pl.leadRight); raw(","); f(pl.touchLead); raw(","); f(pl.score); raw(","); i(pl.source); raw(","); i(pl.would); raw(","); i(pl.finalIs); raw(","); i(pl.version); raw("]") } }
                    raw(","); dec.segment.let { sl -> if (sl == null) raw("null") else { raw("["); i(sl.words); raw(","); i(sl.tapBounds); raw(","); i(sl.omitBounds); raw(","); f(sl.leadOne); raw(","); f(sl.leadTyped); raw(","); i(sl.rank); raw(","); i(sl.committed); raw(","); i(sl.finalIs); raw("]") } }
                    raw(","); i(dec.shortKind)
                    raw(","); i(dec.build); raw(","); l(dec.modelMarker)
                    raw(","); dec.dual.let { dl -> if (dl == null) raw("null") else { raw("["); i(dl.status); raw(","); i(dl.liveIndex); raw(","); i(dl.cmpIndex); raw(","); f(dl.liveOver); raw(","); f(dl.cmpOver); raw(","); i(dl.liveInTime); raw(","); i(dl.cmpInTime); raw(","); f(dl.liveMs); raw(","); f(dl.cmpMs); raw(","); i(dl.matched); raw(","); i(dl.how); raw("]") } }
                    raw(","); dec.fix.let { fl -> if (fl == null) raw("null") else { raw("["); i(fl.how); raw(","); i(fl.rank); raw(","); f(fl.lead); raw(","); i(fl.cls); raw(","); i(fl.corrCls); raw(","); i(fl.dict); raw(","); i(fl.len); raw(","); i(fl.typedStatus); raw(","); i(fl.typedUses); raw(","); i(fl.typedFixes); raw(","); i(fl.asked); raw(","); i(fl.inTime); raw(","); i(fl.posture); raw("]") } }
                    raw("]")
                }
                raw(","); list(e.ctx) { c ->
                    raw("["); i(c.kind); raw(","); i(c.tokens); raw(","); i(c.words); raw(","); i(c.warmth); raw(","); i(c.fieldPos); raw(","); i(c.sentencePos); raw(","); i(c.sampleWeight); raw("]")
                }
                raw(",")
                val pr = e.pred
                if (pr == null) raw("null") else {
                    raw("["); i(pr.arrival); raw(","); f(pr.ms); raw(","); list(pr.slots) { s ->
                        if (s == null) raw("null") else { raw("["); i(s.source); raw(","); f(s.score); raw(","); i(s.personal); raw("]") }
                    }; raw(","); i(pr.tappedSlot); raw("]")
                }
                raw(","); i(e.ref); raw(",")
                val tg = e.taught
                if (tg == null) raw("null") else { raw("["); tg.forEachIndexed { j, v -> if (j > 0) raw(","); i(v) }; raw("]") }
                raw("]")
            }
            raw("}")

            raw(","); name("timing"); raw("{"); name("bin_min_ms"); d(StageStats.MIN_MS); raw(","); name("bins_per_octave"); i(4)
            raw(","); name("stages"); raw("{")
            first = true
            for ((k, st) in stages) {
                if (!first) raw(","); first = false
                name(k); raw("{"); name("count"); l(st.count); raw(","); name("sum_ms"); d(st.sumMs); raw(","); name("sum_n"); l(st.sumN)
                raw(","); name("bins"); list(st.bins.asList()) { l(it) }; raw("}")
            }
            raw("}")
            raw(","); name("ring_fields"); strs(listOf("day", "stage", "ms", "n"))
            raw(","); name("ring"); list(timingRing) { raw("["); l(it.day); raw(","); str(it.stage); raw(","); f(it.ms); raw(","); i(it.n); raw("]") }
            raw("}")
            // schema 30: the battery account (docs/engine-decoder.md, "Battery"): thread CPU time in microseconds, summed over the weeks, one row for the time the quiet switch was off (quiet 0)
            // and one for the time it was on (quiet 1); the counters cpu.q0.* and cpu.q1.* hold the same per week. "quiet_now": the switch is on at this export (a window in which it was on has no shadow data)
            raw(","); name("battery"); raw("{"); name("quiet_now"); i(if (Quiet.on) 1 else 0)
            raw(","); name("groups"); strs(Cpu.GROUPS)
            raw(","); name("stages"); strs(Cpu.Stage.values().map { it.key + ":" + Cpu.GROUPS[it.group] })
            raw(","); name("fields"); strs(listOf("quiet", "words", "proc_us") + Cpu.GROUPS.map { it + "_us" } + Cpu.Stage.values().map { it.key + "_us" })
            val cpuSums = s.counterSums("cpu.")
            raw(","); name("rows"); list(Cpu.columns(cpuSums::get)) { c ->
                raw("["); i(if (c.quiet) 1 else 0); raw(","); l(c.words); raw(","); l(c.procUs)
                for (g in c.groupUs) { raw(","); l(g) }
                for (s2 in Cpu.Stage.values()) { raw(","); l(c.stageUs[s2.key] ?: 0L) }
                raw("]")
            }
            raw(","); name("model"); raw("{"); name("fields"); strs(listOf("build", "threads", "wait", "calls", "wall_us", "cpu_us", "idle_us", "words"))
            raw(","); name("rows"); list(Cpu.modelRows(cpuSums)) { m ->
                raw("["); l(m.build); raw(","); i(m.threads); raw(","); i(if (m.wait) 1 else 0); raw(","); l(m.calls); raw(","); l(m.wallUs); raw(","); l(m.cpuUs); raw(","); l(m.idleUs); raw(","); l(m.words); raw("]")
            }
            raw(","); name("in_effect"); raw("{"); name("build"); i(BuildMark.versionCode)
            val eff = Cpu.modelInEffect()
            raw(","); name("threads"); i(eff?.first ?: 0); raw(","); name("wait"); i(eff?.second ?: -1); raw(","); name("cpus"); i(Runtime.getRuntime().availableProcessors()); raw("}")
            raw("}")
            raw("}")
            // schema 44: the settings in effect (SettingsBlock): switches, numbers and choices; the keys of text settings only, in "omitted"
            if (settings != null) { raw(","); name("settings"); raw(settings) }
            raw("}")
            w.flush()
        }
    }

    // ---- reading

    /** Parses a document written by [write]; throws on a newer schema or malformed input. */
    fun fromText(text: String, day: () -> Long): CollectData = fromReader(StringReader(text), day)

    fun fromGzip(bytes: ByteArray, day: () -> Long): CollectData =
        InputStreamReader(GZIPInputStream(ByteArrayInputStream(bytes), 16 * 1024), Charsets.UTF_8).use { fromReader(it.buffered(16 * 1024), day) }

    fun fromReader(reader: Reader, day: () -> Long): CollectData {
        val p = Pull(reader)
        var schema = -1
        val stats = StatsStore()
        val tuning = TuningLog(day)
        val timing = TimingLog(day)
        p.obj { name ->
            when (name) {
                "schema" -> schema = p.int()
                "profiles" -> p.array { readProfile(p, stats) }
                "touch" -> readTouch(p, stats)
                "tuning" -> readTuning(p, tuning)
                "timing" -> readTiming(p, timing)
                else -> p.skip() // kind, keys, device information, unknown additions
            }
        }
        require(schema in 1..SCHEMA) { if (schema < 0) "no schema" else "unsupported schema $schema" }
        return CollectData(stats, timing, tuning)
    }

    private fun readProfile(p: Pull, stats: StatsStore) {
        var landscape = 0; var w = 0; var h = 0; var pitch = 0f; var rowH = 0f; var layout = ""; var one = 0; var split = 0; var floating = 0; var number = 0
        var signature = ""; val table = ArrayList<KeyCell>()
        val hit = ArrayList<HitOffsetRow>()
        p.obj { n ->
            when (n) {
                "landscape" -> landscape = p.int()
                "width_px" -> w = p.int()
                "height_px" -> h = p.int()
                "pitch_px" -> pitch = p.float()
                "row_height_px" -> rowH = p.float()
                "layout" -> layout = p.string()
                "one_handed" -> one = p.int()
                "split" -> split = p.int()
                "floating" -> floating = p.int()
                "number_row" -> number = p.int()
                "signature" -> signature = p.string()
                "hit_offsets" -> p.array {
                    val v = FloatArray(5)
                    p.array { k -> if (k < 5) v[k] = p.float() else p.skip() }
                    hit.add(HitOffsetRow(v[0].toInt(), v[1], v[2], v[3].toInt(), v[4]))
                }
                "key_table" -> p.array {
                    val v = FloatArray(5)
                    p.array { k -> if (k < 5) v[k] = p.float() else p.skip() }
                    table.add(KeyCell(v[0].toInt(), v[1], v[2], v[3], v[4]))
                }
                else -> p.skip()
            }
        }
        val id = stats.profileId(Profile(landscape == 1, w, h, pitch, rowH, layout, one, split == 1, floating == 1, number == 1, signature))
        if (table.isNotEmpty()) stats.keyTables[id] = table
        if (hit.isNotEmpty()) stats.hitOffsets[id] = hit
    }

    private fun readTouch(p: Pull, stats: StatsStore) {
        val row = DoubleArray(6 + TouchCell.SIZE)
        p.obj { name ->
            when (name) {
                "cells" -> p.array {
                    p.array { k -> if (k < row.size) row[k] = p.double() else p.skip() }
                    val cell = TouchCell()
                    for (i in 0 until TouchCell.SIZE) cell.v[i] = row[6 + i]
                    stats.cells[CellKey(row[0].toInt(), row[1].toInt(), tierOf(row[2].toInt()), row[3].toInt(), ctxOf(row[4].toInt()), row[5].toInt())] = cell
                }
                "confusion" -> p.array {
                    p.array { k -> if (k < 6) row[k] = p.double() else p.skip() }
                    stats.confusion[ConfusionKey(row[0].toInt(), row[1].toInt(), tierOf(row[2].toInt()), row[3].toInt(), row[4].toInt())] = row[5].toLong()
                }
                "race" -> p.obj { n ->
                    if (n == "rows") p.array {
                        p.array { k -> if (k < 9) row[k] = p.double() else p.skip() }
                        stats.race[RaceKey(row[0].toInt(), row[1].toInt(), tierOf(row[2].toInt()), row[3].toInt(), row[4] == 1.0, row[5] == 1.0,
                            row[6].toInt(), row[7] == 1.0)] = row[8].toLong()
                    } else p.skip()
                }
                "near_edge" -> p.obj { n ->
                    if (n == "rows") p.array {
                        p.array { k -> if (k < 9) row[k] = p.double() else p.skip() }
                        stats.edge[EdgeKey(row[0].toInt(), row[1].toInt(), row[2].toInt(), row[3].toInt(), row[4].toInt(), row[5].toInt(), row[6].toInt())] = longArrayOf(row[7].toLong(), row[8].toLong())
                    } else p.skip()
                }
                "swipe_fit" -> p.obj { n ->
                    if (n == "rows") p.array {
                        val v = ArrayList<Double>()
                        p.array { _ -> v += p.double() }
                        if (v.size == 2 + dev.vibeboard.engine.swipe.SwipeSums.SIZE)
                            stats.swipeSums[SwipeSumKey(v[0].toInt(), v[1].toInt())] = DoubleArray(dev.vibeboard.engine.swipe.SwipeSums.SIZE) { v[2 + it] }
                    } else p.skip()
                }
                "counters" -> p.array {
                    var week = 0; var cname = ""; var count = 0L
                    p.array { k ->
                        when (k) {
                            0 -> week = p.int()
                            1 -> cname = p.string()
                            2 -> count = p.long()
                            else -> p.skip()
                        }
                    }
                    stats.counters[CounterKey(week, cname)] = count
                }
                "histograms" -> p.array {
                    var profile = 0; var hname = ""; var side = 0; var bins = LongArray(0)
                    p.obj { n ->
                        when (n) {
                            "profile" -> profile = p.int()
                            "name" -> hname = p.string()
                            "side" -> side = p.int()
                            "bins" -> { val l = ArrayList<Long>(); p.array { l.add(p.long()) }; bins = l.toLongArray() }
                            else -> p.skip()
                        }
                    }
                    stats.hists[HistKey(profile, hname, side)] = bins
                }
                "sample", "sample_space" -> {
                    val space = name == "sample_space"
                    p.obj { m ->
                        when (m) {
                            "seen" -> if (space) stats.restoreSampleSpaceSeen(p.long()) else stats.restoreSampleSeen(p.long())
                            "rows" -> {
                                val nx = TapTerms.FIELDS.size
                                val a = IntArray(20 + nx)
                                p.array {
                                    var len = 0
                                    p.array { k -> if (k < 20 + nx) { a[k] = p.int(); len = k + 1 } else p.skip() }
                                    val ext = if (len >= 20 + nx) TapTerms.Ext(a.copyOfRange(20, 20 + nx))
                                        else if (len >= 20 + TapTerms.FIELDS_V25) TapTerms.Ext(IntArray(nx) { i -> if (i < TapTerms.FIELDS_V25) a[20 + i] else -1 })   // schema 25-27 rows: the later fields are not recorded
                                        else TapTerms.NONE   // rows before schema 25 have none
                                    (if (space) stats.sampleSpace else stats.sample).add(TapSample(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8], a[9], a[10], a[11], a[12], a[13], a[14],
                                        a[15], a[16], a[17] == 1, a[18], a[19], ext))
                                }
                            }
                            else -> p.skip()
                        }
                    }
                }
                "posture" -> p.obj { m ->
                    if (m == "rows") p.array {
                        val v = ArrayList<Double>()
                        p.array { _ -> v += p.double() }
                        val nf = StatsStore.POSTURE_FIELDS.size
                        if (v.size == 3 + nf) stats.postureCells[PostureKey(v[0].toInt(), v[1].toInt(), v[2].toInt())] = DoubleArray(nf) { v[3 + it] }
                    } else p.skip()
                }
                "posture_model" -> {
                    val v = ArrayList<Double>(); p.array { v += p.double() }
                    if (v.size == dev.vibeboard.engine.decode.PostureLearned.SIZE) stats.postureModel = v.toDoubleArray()
                }
                "bksp_log" -> p.obj { m ->
                    if (m == "rows") {
                        val nf = BkspLog.FIELDS.size
                        p.array {
                            val r = ArrayList<Int>(); p.array { _ -> r += p.int() }
                            if (r.size == nf) stats.bkspLog.add(r.toIntArray())
                        }
                    } else p.skip()
                }
                "swipe_log" -> p.obj { m ->
                    if (m == "rows") {
                        val nf = dev.vibeboard.swipe.SwipeLog.FIELDS.size
                        p.array {
                            val r = ArrayList<Int>(); p.array { _ -> r += p.int() }
                            if (r.size == nf) stats.swipeLog.add(r.toIntArray())
                        }
                    } else p.skip()
                }
                "calibration" -> p.obj { m ->
                    if (m == "rows") {
                        val by = HashMap<Int, ArrayList<IntArray>>()
                        val nf = VbPosture.CALIB_FIELDS.size
                        p.array {
                            val r = ArrayList<Int>(); p.array { _ -> r += p.int() }
                            if (r.size == nf) by.getOrPut(r[1]) { ArrayList() }.add(r.toIntArray())
                        }
                        for ((k, rows) in by) stats.calibration[k] = rows
                    } else p.skip()
                }
                else -> p.skip()
            }
        }
    }

    private fun tierOf(i: Int) = Tier.values()[i]
    private fun ctxOf(i: Int) = Ctx.values()[i]

    private fun readTuning(p: Pull, tuning: TuningLog) {
        p.obj { name ->
            if (name != "events") p.skip()
            else p.array {
                var day = 0L; var fieldClass = 0; var typedLength = 0; var chosen = 0; var kind = 0; var ac = false; var undone = false; var fixed = false
                val stage = ArrayList<Pair<String, Float>>(); val cands = ArrayList<TuningCandidate>(); var decoder: DecoderEvent? = null
                val mctx = ArrayList<ModelCtx>(); var pred: PredEvent? = null
                var ref = 0; var taught: IntArray? = null
                p.array { k ->
                    when (k) {
                        0 -> day = p.long()
                        1 -> fieldClass = p.int()
                        2 -> typedLength = p.int()
                        3 -> chosen = p.int()
                        4 -> kind = p.int()
                        5 -> ac = p.int() == 1
                        6 -> undone = p.int() == 1
                        7 -> fixed = p.int() == 1
                        8 -> p.array {
                            var sn = ""; var ms = 0f
                            p.array { j -> if (j == 0) sn = p.string() else if (j == 1) ms = p.float() else p.skip() }
                            stage.add(sn to ms)
                        }
                        9 -> p.array {
                            val v = IntArray(6); var first: Float? = null; var whole: Float? = null; var tokens: Int? = null
                            p.array { j ->
                                when (j) {
                                    in 0..5 -> v[j] = p.int()
                                    6 -> first = if (p.isNull()) null else p.float()
                                    7 -> whole = if (p.isNull()) null else p.float()
                                    8 -> tokens = if (p.isNull()) null else p.int()
                                    else -> p.skip()
                                }
                            }
                            cands.add(TuningCandidate(v[0], v[1], v[2], v[3], v[4], v[5] == 1, first, whole, tokens))
                        }
                        10 -> if (!p.isNull()) {
                            var ms = 0f; var lex = 0; var personal = false; var taps = 0; var hidden = false; var fin = -2; var cif = -1; var fit = -1; var live = false; var liveReason = 12; var lateChange = false; var lateGain: Float? = null; var lmKind = 0; var ngramStatus = -1; var knownUser = false; var wouldKind = -1; var wouldIndex = -1; var stockAuto = -1; var stockIndex = -1; var liveIndex = -1; var cascade: CascadeLog? = null; var personalStore = -1
                            var ruleVersion = 0
                            var shortKind = 0
                            var build = 0
                            var modelMarker = 0L
                            var dualLog: DualLog? = null
                            var fixLog: FixLog? = null
                            var prevLog: PrevLog? = null
                            var segLog: SegLog? = null
                            val dc = ArrayList<DecoderCandidate>()
                            p.array { j ->
                                when (j) {
                                    0 -> ms = p.float()
                                    1 -> lex = p.int()
                                    2 -> personal = p.int() == 1
                                    3 -> taps = p.int()
                                    4 -> hidden = p.int() == 1
                                    5 -> fin = p.int()
                                    6 -> cif = p.int()
                                    7 -> fit = p.int()
                                    8 -> p.array {
                                        var touch = 0f; var uni = 0f; var lm: Float? = null; var letters = 0; var wc = 1; var lit = false; var et = false; var ec = false; var hb = -1; var ngLp: Float? = null; var uLp: Float? = null; var uw = false
                                        p.array { m ->
                                            when (m) {
                                                0 -> touch = if (p.isNull()) 0f else p.float()
                                                1 -> uni = if (p.isNull()) 0f else p.float()
                                                2 -> lm = if (p.isNull()) null else p.float()
                                                3 -> letters = p.int()
                                                4 -> wc = p.int()
                                                5 -> lit = p.int() == 1
                                                6 -> et = p.int() == 1
                                                7 -> ec = p.int() == 1
                                                8 -> hb = p.int()
                                                9 -> ngLp = if (p.isNull()) null else p.float()
                                                10 -> uLp = if (p.isNull()) null else p.float()
                                                11 -> uw = p.int() == 1
                                                else -> p.skip()
                                            }
                                        }
                                        dc.add(DecoderCandidate(touch, uni, letters, wc, lit, lm, et, ec, hb, ngLp, uLp, uw))
                                    }
                                    9 -> live = p.int() == 1
                                    10 -> liveReason = p.int()
                                    11 -> lateChange = p.int() == 1
                                    12 -> lateGain = if (p.isNull()) null else p.float()
                                    13 -> lmKind = p.int()
                                    14 -> ngramStatus = p.int()
                                    15 -> knownUser = p.int() == 1
                                    16 -> wouldKind = p.int()
                                    17 -> wouldIndex = p.int()
                                    18 -> stockAuto = p.int()
                                    19 -> stockIndex = p.int()
                                    20 -> liveIndex = p.int()
                                    21 -> if (!p.isNull()) {
                                        val cl = CascadeLog()
                                        p.array { m ->
                                            when (m) {
                                                0 -> cl.status = p.int()
                                                1 -> cl.change = p.int()
                                                2 -> cl.waitMs = if (p.isNull()) null else p.float()
                                                3 -> cl.unsure = p.int()
                                                4 -> cl.setMask = p.int()
                                                5 -> cl.would = p.int()
                                                6 -> cl.wouldIndex = p.int()
                                                7 -> cl.asked = p.int()
                                                8 -> cl.inTime = p.int()
                                                9 -> cl.answerMs = if (p.isNull()) null else p.float()
                                                10 -> cl.commitMs = if (p.isNull()) null else p.float()
                                                11 -> cl.wouldInTime = p.int()
                                                12 -> cl.wouldInTimeIndex = p.int()
                                                13 -> cl.modelWhy = p.int()
                                                else -> p.skip()
                                            }
                                        }
                                        cascade = cl
                                    }
                                    22 -> personalStore = p.int()
                                    23 -> ruleVersion = p.int()
                                    24 -> if (!p.isNull()) {
                                        val pl = PrevLog(-1)
                                        p.array { m ->
                                            when (m) {
                                                0 -> pl.status = p.int()
                                                1 -> pl.alts = p.int()
                                                2 -> pl.leadLeft = if (p.isNull()) null else p.float()
                                                3 -> pl.leadRight = if (p.isNull()) null else p.float()
                                                4 -> pl.touchLead = if (p.isNull()) null else p.float()
                                                5 -> pl.score = if (p.isNull()) null else p.float()
                                                6 -> pl.source = p.int()
                                                7 -> pl.would = p.int()
                                                8 -> pl.finalIs = p.int()
                                                9 -> pl.version = p.int()
                                                else -> p.skip()
                                            }
                                        }
                                        prevLog = pl
                                    }
                                    25 -> if (!p.isNull()) {
                                        val sl = SegLog(0, 0, 0, 0f, 0f, -1)
                                        p.array { m ->
                                            when (m) {
                                                0 -> sl.words = p.int()
                                                1 -> sl.tapBounds = p.int()
                                                2 -> sl.omitBounds = p.int()
                                                3 -> sl.leadOne = p.float()
                                                4 -> sl.leadTyped = p.float()
                                                5 -> sl.rank = p.int()
                                                6 -> sl.committed = p.int()
                                                7 -> sl.finalIs = p.int()
                                                else -> p.skip()
                                            }
                                        }
                                        segLog = sl
                                    }
                                    26 -> shortKind = p.int()
                                    27 -> build = p.int()
                                    28 -> modelMarker = p.long()
                                    29 -> if (!p.isNull()) {
                                        val dl = DualLog(0)
                                        p.array { m ->
                                            when (m) {
                                                0 -> dl.status = p.int()
                                                1 -> dl.liveIndex = p.int()
                                                2 -> dl.cmpIndex = p.int()
                                                3 -> dl.liveOver = if (p.isNull()) null else p.float()
                                                4 -> dl.cmpOver = if (p.isNull()) null else p.float()
                                                5 -> dl.liveInTime = p.int()
                                                6 -> dl.cmpInTime = p.int()
                                                7 -> dl.liveMs = if (p.isNull()) null else p.float()
                                                8 -> dl.cmpMs = if (p.isNull()) null else p.float()
                                                9 -> dl.matched = p.int()
                                                10 -> dl.how = p.int()
                                                else -> p.skip()
                                            }
                                        }
                                        dualLog = dl
                                    }
                                    30 -> if (!p.isNull()) {
                                        val v = IntArray(FixLog.SIZE); var lead: Float? = null
                                        p.array { m -> when (m) { 2 -> lead = if (p.isNull()) null else p.float(); in 0 until FixLog.SIZE -> v[m] = p.int(); else -> p.skip() } }
                                        fixLog = FixLog(v[0], v[1], lead, v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11], v[12])
                                    }
                                    else -> p.skip()
                                }
                            }
                            decoder = DecoderEvent(ms, lex, personal, taps, hidden, dc, fin, cif, fit, live, liveReason, lateChange, lateGain, lmKind, ngramStatus, knownUser, wouldKind, wouldIndex, stockAuto, stockIndex, liveIndex, cascade) .also { it.personalStore = personalStore; it.ruleVersion = ruleVersion; it.prev = prevLog; it.segment = segLog; it.shortKind = shortKind; it.build = build; it.dual = dualLog; it.fix = fixLog; it.modelMarker = modelMarker }
                        }
                        11 -> if (!p.isNull()) p.array {
                            val v = IntArray(7).also { it[6] = 1 }   // the sample weight came with schema 21: older rows weigh 1
                            p.array { j -> if (j in 0..6) v[j] = p.int() else p.skip() }
                            mctx.add(ModelCtx(v[0], v[1], v[2], v[3], v[4], v[5], v[6].coerceAtLeast(1)))
                        }
                        12 -> if (!p.isNull()) {
                            var arrival = 5; var ms = 0f; var tapped = -1; val slots = ArrayList<PredSlot?>()
                            p.array { j ->
                                when (j) {
                                    0 -> arrival = p.int()
                                    1 -> ms = if (p.isNull()) 0f else p.float()
                                    2 -> p.array {
                                        if (p.isNull()) slots.add(null)
                                        else { var src = 1; var sc: Float? = null; var pw = 0; p.array { q -> when (q) { 0 -> src = p.int(); 1 -> sc = if (p.isNull()) null else p.float(); 2 -> pw = p.int(); else -> p.skip() } }; slots.add(PredSlot(src, sc, pw)) }
                                    }
                                    3 -> tapped = p.int()
                                    else -> p.skip()
                                }
                            }
                            pred = PredEvent(arrival, ms, slots, tapped)
                        }
                        13 -> ref = p.int()
                        14 -> if (!p.isNull()) {
                            val v = IntArray(TaughtOutcome.SIZE) { -1 }
                            p.array { j -> if (j < v.size) v[j] = p.int() else p.skip() }
                            taught = v
                        }
                        else -> p.skip()
                    }
                }
                RelativeScores.apply(cands, decoder)   // documents before schema 10 hold absolute scores: converted here, so the next write and every export are relative
                tuning.ring.add(TuningEvent(day, fieldClass, typedLength, cands, TuningOutcome(chosen, kind, ac, undone, fixed, stage), decoder, mctx, pred).also { it.ref = ref; it.taught = taught })
            }
        }
    }

    private fun readTiming(p: Pull, timing: TimingLog) {
        p.obj { name ->
            when (name) {
                "stages" -> p.obj { stage ->
                    val s = StageStats()
                    p.obj { n ->
                        when (n) {
                            "count" -> s.count = p.long()
                            "sum_ms" -> s.sumMs = p.double()
                            "sum_n" -> s.sumN = p.long()
                            "bins" -> p.array { k -> if (k < s.bins.size) s.bins[k] = p.long() else p.skip() }
                            else -> p.skip()
                        }
                    }
                    timing.stages[stage] = s
                }
                "ring" -> p.array {
                    var day = 0L; var stage = ""; var ms = 0f; var n = 0
                    p.array { k ->
                        when (k) {
                            0 -> day = p.long()
                            1 -> stage = p.string()
                            2 -> ms = p.float()
                            3 -> n = p.int()
                            else -> p.skip()
                        }
                    }
                    timing.ring.add(TimingEvent(day, stage, ms, n))
                }
                else -> p.skip()
            }
        }
    }

    /** Minimal pull parser for the JSON this codec writes (and any JSON with the same structure). */
    internal class Pull(private val r: Reader) {
        private var peeked = -2

        private fun peek(): Int { if (peeked == -2) peeked = r.read(); return peeked }
        private fun read(): Int { val c = peek(); peeked = -2; return c }
        private fun ws(): Int {
            while (true) {
                val c = peek()
                if (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) read() else return c
            }
        }
        private fun fail(msg: String): Nothing = throw IllegalArgumentException("malformed document: $msg")
        private fun expect(ch: Char) { if (ws() != ch.code) fail("expected $ch"); read() }
        private fun tryChar(ch: Char): Boolean { if (ws() == ch.code) { read(); return true }; return false }

        fun string(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                val c = read()
                when {
                    c < 0 -> fail("unterminated string")
                    c == '"'.code -> return sb.toString()
                    c == '\\'.code -> when (val e = read()) {
                        'n'.code -> sb.append('\n')
                        't'.code -> sb.append('\t')
                        'r'.code -> sb.append('\r')
                        'b'.code -> sb.append('\b')
                        'f'.code -> sb.append('\u000c')
                        'u'.code -> { var v = 0; repeat(4) { v = v * 16 + Character.digit(read(), 16) }; sb.append(v.toChar()) }
                        else -> if (e < 0) fail("unterminated string") else sb.append(e.toChar())
                    }
                    else -> sb.append(c.toChar())
                }
            }
        }

        /** an unquoted literal: number, true, false, null */
        private fun token(): String {
            ws()
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                if (c < 0 || c == ','.code || c == ']'.code || c == '}'.code || c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) break
                sb.append(read().toChar())
            }
            if (sb.isEmpty()) fail("value expected")
            return sb.toString()
        }

        fun double(): Double = token().toDouble()
        fun float(): Float = token().toFloat()
        fun long(): Long = token().let { it.toLongOrNull() ?: it.toDouble().toLong() }
        fun int(): Int = long().toInt()
        fun isNull(): Boolean { if (ws() != 'n'.code) return false; token(); return true }

        inline fun array(each: (Int) -> Unit) {
            beginArray()
            if (endArrayIfEmpty()) return
            var i = 0
            do { each(i++) } while (nextElement())
            endArray()
        }
        inline fun obj(each: (String) -> Unit) {
            beginObject()
            if (endObjectIfEmpty()) return
            do { val n = string(); colon(); each(n) } while (nextElement())
            endObject()
        }
        fun beginArray() = expect('[')
        fun endArray() = expect(']')
        fun endArrayIfEmpty(): Boolean = tryChar(']')
        fun beginObject() = expect('{')
        fun endObject() = expect('}')
        fun endObjectIfEmpty(): Boolean = tryChar('}')
        fun colon() = expect(':')
        fun nextElement(): Boolean = tryChar(',')

        /** Reads one value of any type into maps, lists, numbers (Long, or Double for a fraction or exponent), strings, booleans and null; used for the parts the share export keeps. */
        fun any(): Any? = when (ws()) {
            '"'.code -> string()
            '['.code -> { val l = ArrayList<Any?>(); array { l.add(any()) }; l }
            '{'.code -> { val m = LinkedHashMap<String, Any?>(); obj { n -> m[n] = any() }; m }
            else -> token().let { t -> when (t) { "null" -> null; "true" -> true; "false" -> false; else -> t.toLongOrNull() ?: t.toDouble() } }
        }

        /** Skips one value of any type. */
        fun skip() {
            when (ws()) {
                '"'.code -> string()
                '['.code -> array { skip() }
                '{'.code -> obj { skip() }
                else -> token()
            }
        }
    }
}
