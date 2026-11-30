// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

class TimingEvent(val day: Long, val stage: String, val ms: Float, val n: Int)

/** Count, sums and a log-scale histogram (4 bins per octave from 0.01 ms) of one stage. */
class StageStats {
    val bins = LongArray(BINS)
    var count = 0L
    var sumMs = 0.0
    var sumN = 0L
    fun copy() = StageStats().also { c -> System.arraycopy(bins, 0, c.bins, 0, bins.size); c.count = count; c.sumMs = sumMs; c.sumN = sumN }
    companion object {
        const val BINS = 96
        const val MIN_MS = 0.01
        fun bin(ms: Double): Int = if (ms <= MIN_MS) 0 else Math.floor(4.0 * Math.log(ms / MIN_MS) / Math.log(2.0)).toInt().coerceIn(0, BINS - 1)
    }
}

/** Per-stage timing: histograms forever, plus a ring of the latest 2000 events. */
class TimingLog(private val day: () -> Long) {
    val stages = HashMap<String, StageStats>()
    val ring = Ring<TimingEvent>(RING_CAPACITY)

    @Volatile var changes = 0L; private set

    @Synchronized fun record(stage: String, ms: Float, n: Int) = record(stage, ms, n, true)

    /** [ring] false: the histogram only (stages recorded for every touch, which would push everything else out of the ring) */
    @Synchronized fun record(stage: String, ms: Float, n: Int, ring: Boolean) {
        changes++
        val s = stages.getOrPut(stage) { StageStats() }
        s.bins[StageStats.bin(ms.toDouble())]++
        s.count++; s.sumMs += ms; s.sumN += n
        if (ring) this.ring.add(TimingEvent(day(), stage, ms, n))
    }

    /** Adds [o]; its ring events are treated as newer when [older] is false, as older otherwise. */
    @Synchronized fun merge(o: TimingLog, older: Boolean = false) {
        changes++
        if (o === this) return
        for ((k, s) in o.stages) {
            val m = stages.getOrPut(k) { StageStats() }
            for (i in s.bins.indices) m.bins[i] += s.bins[i]
            m.count += s.count; m.sumMs += s.sumMs; m.sumN += s.sumN
        }
        // events of the other log are newer than anything already in the ring
        if (older) ring.prepend(o.ring.toList()) else for (e in o.ring.toList()) ring.add(e)
    }

    @Synchronized fun clear() { stages.clear(); ring.clear() }
    @Synchronized fun isEmpty() = stages.isEmpty()

    companion object { const val RING_CAPACITY = 2000 }
}

/** Process-wide entry point: `Timing.record("stage", ms, n)`. Does nothing until a log is installed or when disabled. */
object Timing {
    @Volatile var log: TimingLog? = null
    @Volatile var enabled = true

    @JvmStatic fun record(stage: String, ms: Float, n: Int = 1) {
        if (!enabled || !Keep.allowedLate()) return // nothing is kept from a private field ([Keep])
        try { log?.record(stage, ms, n) } catch (_: Throwable) {}
    }

    /** [record] into the histogram only, not the ring of latest events (per-touch and per-job stages) */
    @JvmStatic fun recordHist(stage: String, ms: Float, n: Int = 1) {
        if (!enabled || !Keep.allowedLate()) return // nothing is kept from a private field ([Keep])
        try { log?.record(stage, ms, n, false) } catch (_: Throwable) {}
    }

    /** Runs [block] and records its duration under [stage]. */
    inline fun <T> measure(stage: String, n: Int = 1, block: () -> T): T {
        val t0 = System.nanoTime()
        try { return block() } finally { record(stage, (System.nanoTime() - t0) / 1e6f, n) }
    }
}

/** One suggestion candidate at a word boundary. Numbers only; the LM fields are filled in later by [TuningLog.attachLm]. */
class TuningCandidate(
    val score: Int,
    val sourceKind: Int,
    val shownSlot: Int, // -1 not shown
    val length: Int,
    val editDistance: Int,
    val sameAsTyped: Boolean,
    var lmFirstTokenLogprob: Float? = null,
    var lmWholeWordLogprob: Float? = null,
    var lmTokenCount: Int? = null,
)

object CommitKind { const val SPACE = 0; const val PUNCTUATION = 1; const val PICK = 2; const val OTHER = 3 }

/**
 * How a word boundary ended. chosenIndex: index into the candidates that was finally committed, -1 none, -2 the literal
 * typed word was committed and is not among them.
 */
data class TuningOutcome(
    val chosenIndex: Int,
    val commitKind: Int,
    val autocorrected: Boolean,
    val undone: Boolean = false,
    val fixedLater: Boolean = false,
    val stageMs: List<Pair<String, Float>> = emptyList(),
)

/**
 * One candidate of the shadow word decoder at a word boundary (numbers only; the strings live in the open event in memory and are
 * dropped when it is finished). [lmWholeWordLogprob] is filled in later by [TuningLog.attachDecoderLm].
 */
class DecoderCandidate(
    var touchLl: Float,
    var uniLp: Float,
    val letters: Int,
    /** 1, or 2 for a hypothesis that hides a space inside the token */
    val words: Int,
    val isLiteral: Boolean,
    var lmWholeWordLogprob: Float? = null,
    var equalsTyped: Boolean = false,
    var equalsCommitted: Boolean = false,
    /** index of the equal word among the keyboard's own candidates, -1 none */
    var hbIndex: Int = -1,
    /** the bundled n-gram's log probability of the candidate given the previous words (null: no n-gram or no context) */
    var ngramLp: Float? = null,
    /** what the user's own words add to [ngramLp] (Hypothesis.lmLogProb - Hypothesis.lmBase: the personal store's weight, a user word's stored frequency, a known typed string's protection; null: no n-gram) */
    var userLp: Float? = null,
    /** the candidate is a word of the user's dictionaries or the personal store that the lexicon lacks (Hypothesis.userWord) */
    var userWord: Boolean = false,
)

/**
 * The mixture's choice ([dev.vibeboard.engine.decode.CascadeRule.decide], the live rule) among the logged decoder candidates [idx] (the typed string [lit] among them),
 * from their logged numbers and the model's scores [model] (null: none): an index into [cands], or null when the typed string has no model score.
 */
internal fun mixtureIndex(cands: List<DecoderCandidate>, strings: List<String>, idx: List<Int>, lit: Int, model: (Int) -> Double?): Int? = mixtureIndex(cands, strings, idx, lit, false, model)

/** [mixtureIndex] for a typed string the lexicon does not know when [unknown] (the learned weights have a margin per class) */
internal fun mixtureIndex(cands: List<DecoderCandidate>, strings: List<String>, idx: List<Int>, lit: Int, unknown: Boolean, model: (Int) -> Double?): Int? =
    mixtureDecision(cands, strings, idx, lit, unknown, model = model)?.index

/** [mixtureIndex] with the number it turned on: [over] is the best other reading'"'"'s mixture score minus the literal'"'"'s minus the margin it needed ([dev.vibeboard.engine.decode.CascadeRule.decideLead]; null: no other reading). [profile]: the catalog entry whose weights the rule reads (the live model'"'"'s by default); [learned]: the weights learned on the phone apply (they are the live model'"'"'s) */
internal class MixDecision(val index: Int, val over: Double?)

internal fun mixtureDecision(cands: List<DecoderCandidate>, strings: List<String>, idx: List<Int>, lit: Int, unknown: Boolean,
                             profile: dev.vibeboard.llm.ModelProfile = dev.vibeboard.llm.ModelProfiles.active, learned: Boolean = true, model: (Int) -> Double?): MixDecision? {
    val litText = strings.getOrNull(lit) ?: return null
    val set = idx.map { j ->
        val c = cands[j]; val lm = (c.ngramLp ?: c.uniLp).toDouble()
        dev.vibeboard.engine.decode.Hypothesis(strings.getOrNull(j) ?: "\u0000$j", c.touchLl.toDouble(), lm, 0.0, j == lit, c.words, lm - (c.userLp ?: 0f).toDouble(), c.userWord)
    }
    val m = DoubleArray(idx.size) { model(idx[it]) ?: Double.NEGATIVE_INFINITY }
    val mp = profile
    val CR = dev.vibeboard.engine.decode.CascadeRule
    // with the switch vb_learned_weights on and something learned: the learned weights, as the live decision (CascadeLive.evaluate); the user's custom weights are the live model's too
    val lw = if (learned) VbLearner.liveWord(mp) else null
    val r = (if (lw == null) {
        if (learned) CR.decideLead(set, litText, m, ngramWeight = dev.vibeboard.llm.MixWeights.ngram(mp), modelWeight = dev.vibeboard.llm.MixWeights.model(mp), margin = dev.vibeboard.llm.MixWeights.margin(CR.MIX_MARGIN))
        else CR.decideLead(set, litText, m, ngramWeight = mp.ngramWeight, modelWeight = mp.modelWeight)
    } else CR.decideLead(set, litText, m, ngramWeight = lw.ngram, modelWeight = lw.model, margin = lw.margin(dev.vibeboard.engine.learn.WordWeights.letters(litText), unknown),
            userWeight = lw.user, shortMargins = lw.shortMargins())) ?: return null
    if (r.text == litText) return MixDecision(lit, r.over)
    val k = set.indexOfFirst { !it.isLiteral && it.text == r.text }
    return MixDecision(if (k < 0) lit else idx[k], r.over)
}

/**
 * What the shadow decoder did for a word. [finalIndex]: index of the candidate equal to the word that finally stood in the text,
 * -1 none, -2 the final word is not known. [committedIsFinal] / [finalIsTyped]: 1 yes, 0 no, -1 not known.
 */
class DecoderEvent(
    val ms: Float,
    val lexiconSize: Int,
    val personal: Boolean,
    val taps: Int,
    val hiddenSpace: Boolean,
    val candidates: List<DecoderCandidate>,
    var finalIndex: Int = -2,
    var committedIsFinal: Int = -1,
    var finalIsTyped: Int = -1,
    /** the decoder made the live autocorrection decision for this word (vb_decoder_corrects was on and it could decode the token) */
    val live: Boolean = false,
    /** why the decoder did not make the live decision (dev.vibeboard.shadow.LiveWhy; 0 = it did) */
    val liveReason: Int = 12,
    /** the on-device model's scores, which arrive after the commit, would have overturned the live decision by more than the margin (the text was not changed) */
    var lateChange: Boolean = false,
    /** how much better (nats, model score + alpha * touch) the model's pick is than what was committed; null if the model's scores or the committed word are missing */
    var lateGain: Float? = null,
    /** the language model the live decision used: 0 unigram, 1 bundled n-gram */
    val lmKind: Int = 0,
    /** state of the bundled n-gram (dev.vibeboard.shadow.NgramStatus) */
    val ngramStatus: Int = -1,
    /** the typed string is not a word of the phone lexicon but a user dictionary (history, personal, contacts, apps) knows it, so the decoder kept it as a word (only the fact, never the word) */
    val knownViaUser: Boolean = false,
    /** what the live rule would do with this word whatever the switch says: 0 keep the typed string, 1 replace it by one word, 2 by two words; and the index of its output among [candidates] (-1 not among them / not computed) */
    val wouldKind: Int = -1,
    val wouldIndex: Int = -1,
    /** switch on only: would the keyboard's own rules have autocorrected this word (1 / 0, -1 not known), and the index of their correction among [candidates] (-1 none or not among them) */
    val stockAutocorrect: Int = -1,
    val stockIndex: Int = -1,
    /** switch on only: the index among [candidates] of the string the live decision actually output (-1 not live / not among them) */
    val liveIndex: Int = -1,
    /** schema 12: the cascade (the on-device model as a second opinion where the decoder is unsure); null where nothing about it was recorded */
    var cascade: CascadeLog? = null,
    /** schema 15: the personal store for the output: -1 not in use, 0 no entry contributed, else round(log2 of its capped weight) + 10 (numbers only, never the word) */
    var personalStore: Int = -1,
    /** schema 16: the version of the decision rule the would-be decision ([wouldKind], [wouldIndex]) was taken with (LiveDecoder.RULE_VERSION); 0: not recorded (older logs, the rule of version 1) */
    var ruleVersion: Int = 0,
    /** the spelling-channel edit kinds (SpellEdit.kind letters) of the live output's reading; memory only, for the counters (section "Spelling mistakes as edits of the channel") */
    @Transient var spellEdit: String? = null,
    /** schema 19: the right-context check of this word once the next word was committed (dev.vibeboard.shadow.PrevCheck); null: not attempted */
    var prev: PrevLog? = null,
    /** schema 22: the best reading of the token as two to four words (the segmentation); null: none was generated */
    var segment: SegLog? = null,
    /** schema 24: the typed string's short-word class (rule version 8): bit 1 the decoder added the short-unknown bonus to it, bit 2 it is a one-letter chat abbreviation (u, r, y, k, n, c, b) */
    var shortKind: Int = 0,
    /** schema 28: the app versionCode that wrote the event (0: not recorded) */
    var build: Int = 0,
    /** schema 28: the first 8 hex digits of the installed language model file's SHA-256 as a number, 0 none (a marker, not an identity); 0 also for older events */
    var modelMarker: Long = 0L,
    /** memory only, never stored: the typed string is not a word of the lexicon (DecodeResult.literalUnknown), for the learner's class margins */
    var literalUnknown: Boolean = false,
    /** schema 40: the head-to-head of the live model and the comparison model on this word (see [DualLog]); null: the comparison was off or no comparison was made */
    var dual: DualLog? = null,
    /** schema 41: what the user changed by hand afterwards or took back, as numbers (see [FixLog]); null: the word stood as committed (or no final word is known) */
    var fix: FixLog? = null,
    /** memory only, never stored: the numbers of this word the learner of the decision weights took ([VbLearner]), so that a lesson of the review screen can be learned too */
    var learnRow: LearnRow? = null,
)


/**
 * Schema 40, `dual` of the decoder element: the head-to-head of the live model and the comparison model on this word (docs/engine-decoder.md, "Two models at once"), numbers only.
 * Present only while the comparison model is switched on and the live model was asked about the word; the comparison model scores exactly the candidates the live model was asked
 * about, after the same text, in shadow (nothing the user sees depends on it).
 * [status]: 1 compared (both answered), 2 skipped because the live model had work, 3 skipped because the comparison model was not loaded, 4 asked but no answer by the time the event closed
 * (aborted by live work, failed, or still on its way). [liveIndex] / [cmpIndex]: the index among the decoder's candidates of the reading each model's rule would commit (the typed string
 * included; -1 none), from the models' scores whenever they arrived; [liveOver] / [cmpOver]: how far the best other reading is past the margin its rule needed (nats, 0.25 steps; positive: the
 * typed string is replaced; null: no other reading or no score). [liveInTime] / [cmpInTime]: the model's answer was there by the commit plus the wait budget (1 / 0, -1 unknown); the comparison
 * model's is the time it would have had in the live model's place (the live model's turnaround with its own call time replaced by the comparison model's). [liveMs] / [cmpMs]: each model's own call
 * time (5 ms steps). [matched]: which reading is the text the user finally kept: 0 neither, 1 the live model's, 2 the comparison model's, 3 both (they agree), -1 the final text is not known.
 * [how]: how the word ended: 0 kept as committed, 1 restored (undone), 2 fixed later, 3 taught on the review screen, -1 not known.
 */
class DualLog(var status: Int, var liveIndex: Int = -1, var cmpIndex: Int = -1, var liveOver: Float? = null, var cmpOver: Float? = null,
              var liveInTime: Int = -1, var cmpInTime: Int = -1, var liveMs: Float? = null, var cmpMs: Float? = null, var matched: Int = -1, var how: Int = -1) {
    companion object {
        const val COMPARED = 1
        const val SKIPPED_BUSY = 2
        const val SKIPPED_NOT_READY = 3
        const val NO_ANSWER = 4
        const val STEP = 0.25f
        fun round(x: Double?): Float? = x?.takeIf { it.isFinite() }?.let { Math.round(it / STEP) * STEP }
        fun roundMs(x: Double): Float? = if (x > 0.0) Math.round(x / 5.0).toFloat() * 5f else null
    }
}

/** Schema 40: fills [DualLog] when the word's event is completed (pure, for tests). */
object DualLook {
    fun fill(d: DecoderEvent, a: ModelAnswer, strings: List<String>) {
        val st = a.cmpStatus
        if (st == 0) return
        val cands = d.candidates
        val lit = cands.indexOfFirst { it.isLiteral }
        if (lit < 0) return
        val log = DualLog(st)
        // the two readings, each by its own model's scores and its own catalog weights (the live reading as the live rule reads it, with the learned weights where they are on)
        fun reading(scores: DoubleArray?, profile: dev.vibeboard.llm.ModelProfile?, live: Boolean): MixDecision? {
            val lm = scores ?: return null
            fun modelOf(j: Int): Double? { val k = a.answerStrings.indexOf(strings.getOrNull(j) ?: return null); return if (k < 0) null else lm.getOrNull(k)?.takeIf { it.isFinite() } }
            modelOf(lit) ?: return null
            return mixtureDecision(cands, strings, cands.indices.toList(), lit, d.literalUnknown, profile ?: dev.vibeboard.llm.ModelProfiles.active, live) { j -> modelOf(j) }
        }
        val lr = reading(a.scores, a.liveProfile, true)
        val cr = if (st == DualLog.COMPARED) reading(a.cmpScores, a.cmpProfile ?: dev.vibeboard.llm.ModelProfiles.LFM_350M, false) else null
        log.liveIndex = lr?.index ?: -1; log.liveOver = DualLog.round(lr?.over)
        log.cmpIndex = cr?.index ?: -1; log.cmpOver = DualLog.round(cr?.over)
        log.liveMs = DualLog.roundMs(a.liveModelMs); log.cmpMs = DualLog.roundMs(a.cmpModelMs)
        val asked = a.askedNs; val ans = a.answeredNs; val com = a.committedNs
        if (asked != 0L && ans != 0L && com != 0L) {
            val limit = com + a.budgetMs * 1_000_000L
            log.liveInTime = if (ans <= limit) 1 else 0
            if (st == DualLog.COMPARED) log.cmpInTime = if (ans - (a.liveModelMs * 1e6).toLong() + (a.cmpModelMs * 1e6).toLong() <= limit) 1 else 0
        }
        d.dual = log
    }

    /** [matched] and [how] once the final text is known: [finalIndex] is [DecoderEvent.finalIndex] (-2 unknown, -1 not among the candidates) */
    fun settle(log: DualLog, finalIndex: Int, undone: Boolean, fixedLater: Boolean) {
        log.matched = if (finalIndex == -2) -1 else (if (log.liveIndex >= 0 && log.liveIndex == finalIndex) 1 else 0) or (if (log.cmpIndex >= 0 && log.cmpIndex == finalIndex) 2 else 0)
        log.how = if (undone) 1 else if (fixedLater) 2 else 0
    }
}
/**
 * Schema 19, `prev_check` of the decoder element: the right-context check of the word (shadow; dev.vibeboard.engine.decode.PrevWordRule), numbers only.
 * [status]: 1 checked (the model answered while the event was open); 2 asked, no answer while the event was open (canceled by other requests, or late);
 * 3 not asked: the text before the cursor did not end with this word and the next one; 4 no alternatives; 5 not asked: the model had a request for the word being typed.
 * [alts]: alternatives scored; [leadLeft] / [leadRight]: the best alternative's model log-odds over the committed word with the left context only and with the next
 * word (nats, 0.25 steps); [touchLead]: its touch lead (null unknown); [score]: its lead by the rule (touch + weight x right lead, touch units); [source]: 0 decoder
 * candidate, 1 learned pair, 2 lexicon neighbor; [would]: 1 a revision would be proposed (score above the margin), 0 not, -1 no decision; [finalIs]: what the
 * user finally kept: 0 the committed word, 1 the best alternative, 2 another alternative of the set, 3 something else, -1 unknown; [version]: the rule's version.
 */
class PrevLog(var status: Int, var alts: Int = 0, var leadLeft: Float? = null, var leadRight: Float? = null, var touchLead: Float? = null, var score: Float? = null,
              var source: Int = -1, var would: Int = -1, var finalIs: Int = -1, var version: Int = 0) {
    /** memory only, never stored: the best alternative and the alternatives (compared with the final word; the best goes to the opt-in correction log) */
    @Transient var best: String? = null
    @Transient var altStrings: List<String> = emptyList()
}

/**
 * The cascade for one word (schema 12, `cascade` of the decoder element, numbers only).
 * [status], live decisions only (the switch on, the decoder decided): -1 none, 0 not needed (the decoder was sure), 1 used, the result was ready, 2 used, it was waited for,
 * 3 timed out (the decoder's own decision stood), 4 unavailable (unsure but no model, cold context, switch of the cascade off or no answer).
 * [change], status 1 and 2: 0 the model agreed with the decoder, 1 it chose another candidate, 2 it kept the literal where the decoder replaced it; -1 otherwise.
 * [waitMs]: the wait at commit (status 2 and 3), null otherwise.
 * Shadow, whatever the switch says: [unsure] 1/0 (-1 not computed): the decoder's decision was within the threshold of flipping; [setMask]: bit j = decoder candidate j was among those the
 * model would be asked about; [would] (set when the model's scores arrive, -1 until then or without them): 0 not unsure, 1 the model would have agreed with the decoder's decision,
 * 2 it would have chosen another candidate, 3 it would have kept the literal where the decoder replaced it; [wouldIndex] the candidate it would have chosen (-1 none).
 */
class CascadeLog(
    var status: Int = -1, var change: Int = -1, var waitMs: Float? = null,
    var unsure: Int = -1, var setMask: Int = 0, var would: Int = -1, var wouldIndex: Int = -1,
    /** schema 17 (every-word asking, live and shadow): the model was asked about exactly this word (1 / 0; -1 not recorded: no model, setting off, older log) */
    var asked: Int = -1,
    /** schema 17: its answer for exactly this word and candidate set was there by the commit plus the wait budget (1 / 0; -1 not asked) */
    var inTime: Int = -1,
    /** schema 17: ms from the key that made the word and candidate set (its suggestion computation) to the model's answer (null: no answer) and to the commit (null: unknown) */
    var answerMs: Float? = null, var commitMs: Float? = null,
    /** schema 17: the mixture's decision (CascadeRule.decide) from in-time scores only: 0 no in-time answer, the decoder's own decision stands; 1 agrees with the decoder;
     *  2 another candidate; 3 the literal where the decoder replaced it; -1 not computed. [wouldInTimeIndex]: the candidate that would stand (the decoder's when 0) */
    var wouldInTime: Int = -1, var wouldInTimeIndex: Int = -1,
    /** schema 38: why the model was or was not in play when the word was decided (dev.vibeboard.glue.ModelWhy: 0 it could be asked, 1 off, 2 not loaded, 3 loading, 4 loaded but its context not ready, 5 given up on; -1 not recorded) */
    var modelWhy: Int = -1,
) {
    /** memory only, never stored: the model's answer for the word (read when the event is completed) */
    @Transient var answer: ModelAnswer? = null
    /** memory only: every-word asking was on (setting on, model ready) when the word was committed */
    @Transient var askingOn: Boolean = false
}

/** What the log needs of a request of the cascade (dev.vibeboard.shadow.CascadeLive.Ticket): times in System.nanoTime(), 0 = not (yet); the strings and scores stay in memory. */
interface ModelAnswer {
    val answerStrings: List<String>
    /** the ticket was made (0: never asked: no request queued) */
    val askedNs: Long
    val answeredNs: Long
    val committedNs: Long
    val budgetMs: Long
    val scores: DoubleArray?
    /** the comparison model (two models at once, see [DualLog]); 0 = no comparison was made for this word (switch off, private field, no answer of the live model) */
    val cmpStatus: Int get() = 0
    val cmpScores: DoubleArray? get() = null
    /** the models' own call times (ms; 0 unknown), for the time each would have answered in the live model's place */
    val liveModelMs: Double get() = 0.0
    val cmpModelMs: Double get() = 0.0
    /** the catalog entries the two rules read when the word was asked (null: the live model's / the first model's) */
    val liveProfile: dev.vibeboard.llm.ModelProfile? get() = null
    val cmpProfile: dev.vibeboard.llm.ModelProfile? get() = null
}

/**
 * Schema 10: no absolute model score leaves the device. Every log-probability-like number of an event is stored relative to the typed string's own
 * value in the same list (the typed or literal entry reads 0; where it has no value, relative to the first entry that has one) and rounded to
 * [STEP] nat. Applied when an event is finished and again to every event read from a stored document or an older export, so a document never mixes
 * the two forms; it is idempotent (a relative value stays itself).
 */
object RelativeScores {
    const val STEP = 0.25f
    fun round(x: Float): Float = if (x.isFinite()) Math.round(x / STEP) * STEP else x
    /** relative to [ref]; a reference that is not finite gives no value at all (null), never the absolute one */
    private fun rel(x: Float?, ref: Float?): Float? = if (x == null) null else if (ref == null || !ref.isFinite()) null else if (!x.isFinite()) x else round(x - ref)

    fun apply(candidates: List<TuningCandidate>, d: DecoderEvent?) {
        val firstTok = (candidates.firstOrNull { it.sameAsTyped && it.lmFirstTokenLogprob != null } ?: candidates.firstOrNull { it.lmFirstTokenLogprob != null })?.lmFirstTokenLogprob
        val whole = (candidates.firstOrNull { it.sameAsTyped && it.lmWholeWordLogprob != null } ?: candidates.firstOrNull { it.lmWholeWordLogprob != null })?.lmWholeWordLogprob
        for (c in candidates) { c.lmFirstTokenLogprob = rel(c.lmFirstTokenLogprob, firstTok); c.lmWholeWordLogprob = rel(c.lmWholeWordLogprob, whole) }
        if (d == null) return
        val cs = d.candidates
        val lit = cs.firstOrNull { it.isLiteral }
        val touch = (lit ?: cs.firstOrNull())?.touchLl
        val uni = (lit ?: cs.firstOrNull())?.uniLp
        val lm = (lit?.takeIf { it.lmWholeWordLogprob != null } ?: cs.firstOrNull { it.lmWholeWordLogprob != null })?.lmWholeWordLogprob
        val ng = (lit?.takeIf { it.ngramLp != null } ?: cs.firstOrNull { it.ngramLp != null })?.ngramLp
        for (c in cs) {
            c.touchLl = rel(c.touchLl, touch) ?: Float.NaN; c.uniLp = rel(c.uniLp, uni) ?: Float.NaN   // NaN is written as null
            c.lmWholeWordLogprob = rel(c.lmWholeWordLogprob, lm); c.ngramLp = rel(c.ngramLp, ng)
            c.userLp = c.userLp?.let { round(it) }
        }
        d.lateGain = d.lateGain?.let { round(it) }
    }
}

/**
 * Schema 14: how much context the model had when it scored the words of an event (numbers only, all small buckets, see engine LogBuckets).
 * [kind]: 1 shadow scoring of the keyboard's candidates, 2 cascade, 4 prediction of the next word. [tokens]: tokens of text in the model's context (without
 * the priming prefix), 0 none, 1-3, 4-7, 8-15, 16-31, 32-63, 64-127, 128+ -> 0..7. [words]: words in the context window the model read: 0, 1, 2-3, 4-7, 8-15, 16+ -> 0..5.
 * [warmth]: 0 warm (only the new tokens were run), 1 partly rebuilt (a window jump or a restored state), 2 rebuilt from scratch. [fieldPos]: words before the
 * word in the field (same buckets, 6 = more than what was read). [sentencePos]: words before it in its sentence (same buckets).
 * [sampleWeight] (schema 21): for a shadow scoring (kind 1), 1 / the chance that its word was scored: N when one word in N is drawn at random, 1 when every word
 * is scored (and for every word while the model's context is cold); 1 for the other kinds. Weight the shadow events by it.
 */
class ModelCtx(val kind: Int, val tokens: Int, val words: Int, val warmth: Int, val fieldPos: Int, val sentencePos: Int, val sampleWeight: Int = 1)

/** One slot of the strip of next-word predictions: [source] 0 the user's history, 1 table (dictionary and bundled pairs), 2 model, 3 the personal store's continuations (schema 15); [score] relative to the best shown, rounded, null when the model did not score it. */
class PredSlot(val source: Int, val score: Float?, /** schema 15: the personal store's weight of the word: 0 none contributed (or the store is off), else round(log2 of the capped weight) + 10 */ val personal: Int = 0)

/**
 * Schema 14: a next-word prediction event. [arrival]: 1 the model's result replaced the strip, 2 its result equalled what was shown (nothing changed), 3 it arrived
 * too late and was dropped, 4 it was dropped because something was typed or touched since, 5 no result (superseded, model unavailable or failed), 6 skipped: no word of context before the cursor, no request was made. [ms]: time from the
 * request to the result (0 when there was none), rounded to 5. [slots]: what the strip shows, left, middle, right (null = empty). [tappedSlot]: the slot the user
 * tapped, -1 none.
 */
class PredEvent(val arrival: Int, val ms: Float, val slots: List<PredSlot?>, var tappedSlot: Int = -1)

class TuningEvent(val day: Long, val fieldClass: Int, val typedLength: Int, val candidates: List<TuningCandidate>, val outcome: TuningOutcome,
                  val decoder: DecoderEvent? = null,
                  /** schema 14: how much context the model had, per kind of request that scored this event */
                  val ctx: List<ModelCtx> = emptyList(),
                  /** schema 14: the next-word prediction record (events of predictions only) */
                  val pred: PredEvent? = null) {
    /** schema 23: the number shared with this event's correction log entry (0: none; only while the log is on) */
    var ref: Int = 0
    /** schema 23: what the user taught on the review screen about this word (see [TaughtOutcome]); null nothing */
    @Volatile var taught: IntArray? = null
}

/**
 * Schema 23: the corrected outcome of a word event that the user taught something about on the correction log's review screen, numbers only:
 * `[label, final_is_typed, committed_is_final, final_index, blocked]`. [label]: 0 nothing about the final word (only blocked), 1 "it should have been"
 * another word, 2 "keep as typed" (the final word is the typed string), 3 "the final text was right" (the logged final word is confirmed).
 * The next three restate the decoder's `final_is_typed`, `committed_is_final` and `final_index` with the taught final word (-1 / -1 / -2 when label is 0;
 * final_index -1: not among the decoder's candidates, -3: the decoder did not run). [blocked] 1: the correction that acted was blocked ("never make it").
 */
object TaughtOutcome {
    const val NONE = 0
    const val SHOULD = 1
    const val KEEP = 2
    const val RIGHT = 3
    const val SIZE = 5
}

/**
 * Ring of the last 5000 word-boundary events. An event is opened by [begin] when suggestions for a word are computed
 * and written to the ring by [finish], which the collector calls when the word has become final (so that the undone
 * and fixed-later flags are known).
 */
class TuningLog(private val day: () -> Long) {
    /** The strings ([typed], [words], [committed], [decoderStrings]) are kept in memory only while the event is open, to compare them; they are never stored. */
    private class Open(val day: Long, val fieldClass: Int, val typedLength: Int, val candidates: List<TuningCandidate>,
                       val typed: String?, val words: List<String>?) {
        val stages = ArrayList<Pair<String, Float>>()
        var committed: String? = null
        var decoder: DecoderEvent? = null
        var decoderStrings: List<String> = emptyList()
        /** schema 41, memory only: what a later fix log needs of the decision (the full ranking, the layout's neighbors, the typed string's store entry) */
        var fixSnap: FixSnap? = null
        val ctx = ArrayList<ModelCtx>(2)
        var pred: PredEvent? = null
        /** debug correction log only (null while it is off): what the keyboard's own corrector knew and the decoder's context words */
        var corrHb: CorrHb? = null
        /** the keyboard's dictionary knows the typed string (memory only, for the word-into-word counters; never exported) */
        var typedValid: Boolean? = null
        var corrTexts: CorrDecoderTexts? = null
        /** debug correction log only: the missing-space repair committed this word as two words */
        var spaceSplit = false
        /** the split's word count and boundary kinds (debug correction log only) */
        var splitWords = 0; var splitBounds = ""
    }

    /** Schema 41: which dictionaries know a word (1 the main dictionary, 2 the user's store), for the fix log; replaced by tests */
    @Volatile var fixDict: (String) -> Int = FixLook.defaultDict

    /** Debug: the correction log ([CorrLog]); null unless its switch is on. It receives each finished word event with its strings, see [finish]. */
    @Volatile var corrSink: CorrSink? = null

    /** Debug correction log: the keyboard's own view of the typed string of an open event (only called while the log is on). */
    /** whether the keyboard's dictionary knows the typed string of [eventId] (memory only) */
    @Synchronized fun noteTypedValid(eventId: Long, valid: Boolean) { open[eventId]?.typedValid = valid }
    @Synchronized fun attachCorrHb(eventId: Long, hb: CorrHb) { open[eventId]?.corrHb = hb }
    /** Debug correction log: the missing-space repair split this event's word (only called while the log is on). */
    @Synchronized fun markSpaceSplit(eventId: Long, words: Int = 2, bounds: String = "") { open[eventId]?.let { it.spaceSplit = true; it.splitWords = words; it.splitBounds = bounds } }

    val ring = Ring<TuningEvent>(RING_CAPACITY)
    private val open = LinkedHashMap<Long, Open>()
    private var nextId = 1L

    /** [typed] and [words] (the keyboard's candidate strings, in the order of [candidates]) are only used to compare with the decoder's strings. */
    @Synchronized fun begin(fieldClass: Int, typedLength: Int, candidates: List<TuningCandidate>, typed: String? = null, words: List<String>? = null): Long {
        if (!Keep.allowed()) return 0L // nothing is kept from a private field ([Keep]): no event, so nothing can be attached to one
        val id = nextId++
        open[id] = Open(day(), fieldClass, typedLength, candidates.take(MAX_CANDIDATES), typed, words?.take(MAX_CANDIDATES))
        while (open.size > MAX_OPEN) open.remove(open.keys.first())
        return id
    }

    /** The word the keyboard committed for this event (memory only). */
    @Synchronized fun setCommitted(eventId: Long, text: String) { open[eventId]?.committed = text }

    /** Attaches the shadow decoder's numbers ([strings]: its candidate strings in the order of the candidates; memory only). True if the event was still open. */
    @Synchronized fun attachDecoder(eventId: Long, event: DecoderEvent, strings: List<String>, texts: CorrDecoderTexts? = null): Boolean {
        val o = open[eventId] ?: return false
        o.decoder = event; o.decoderStrings = strings; o.corrTexts = texts
        return true
    }

    /** Attaches what a decision leaves in memory for a possible [FixLog] to an event that is still open (never stored). True if the event was still open. */
    @Synchronized fun attachFixSnap(eventId: Long, snap: FixSnap): Boolean { val o = open[eventId] ?: return false; o.fixSnap = snap; return true }

    /** Fills the language-model score of decoder candidate [index] of an event that is still open. */
    @Synchronized fun attachDecoderLm(eventId: Long, index: Int, wholeWordLogprob: Float?): Boolean {
        val c = open[eventId]?.decoder?.candidates?.getOrNull(index) ?: return false
        c.lmWholeWordLogprob = wholeWordLogprob
        return true
    }

    /** Fills the LM fields of candidate [index] of an event that is still open; ignored otherwise. True if they were filled. */
    @Synchronized fun attachLm(eventId: Long, index: Int, firstTokenLogprob: Float?, wholeWordLogprob: Float?, tokenCount: Int?): Boolean {
        val c = open[eventId]?.candidates?.getOrNull(index) ?: return false
        c.lmFirstTokenLogprob = firstTokenLogprob; c.lmWholeWordLogprob = wholeWordLogprob; c.lmTokenCount = tokenCount
        return true
    }

    /** Adds the time of a stage (for example a language model call) to an event that is still open; ignored otherwise. True if added. */
    @Synchronized fun attachStage(eventId: Long, stage: String, ms: Float): Boolean {
        return open[eventId]?.stages?.add(stage to ms) ?: false
    }

    /** Schema 14: how much context the model had for a request of [ModelCtx.kind] that scored this event (at most one row per kind). True if attached. */
    @Synchronized fun attachCtx(eventId: Long, ctx: ModelCtx): Boolean {
        val o = open[eventId] ?: return false
        o.ctx.removeAll { it.kind == ctx.kind }
        o.ctx.add(ctx)
        return true
    }

    /** Schema 14: the next-word prediction record of an event that is still open. True if attached. */
    @Synchronized fun attachPred(eventId: Long, pred: PredEvent): Boolean {
        val o = open[eventId] ?: return false
        o.pred = pred
        return true
    }

    /** The user tapped slot [slot] of the strip of an event that carries a prediction record. */
    @Synchronized fun tapPred(eventId: Long, slot: Int): Boolean {
        val p = open[eventId]?.pred ?: return false
        p.tappedSlot = slot
        return true
    }

    @Synchronized fun hasPred(eventId: Long): Boolean = open[eventId]?.pred != null

    /** What the right-context check of the previous word needs of an open event (memory only). */
    class PrevInput(val committed: String, val cands: List<dev.vibeboard.engine.decode.PrevWordRule.Cand>, val committedTouch: Double?)

    /** The committed word and the decoder's single-word candidates with their touch log-likelihoods; null if the event is closed, has no decoder element or committed word, or has a check already. */
    @Synchronized fun prevInput(eventId: Long): PrevInput? {
        val o = open[eventId] ?: return null
        val d = o.decoder ?: return null
        val c = o.committed ?: return null
        if (d.prev != null) return null
        val cands = ArrayList<dev.vibeboard.engine.decode.PrevWordRule.Cand>(d.candidates.size)
        var ct: Double? = null
        for ((j, x) in d.candidates.withIndex()) {
            val s = o.decoderStrings.getOrNull(j) ?: continue
            if (x.words != 1) continue
            cands.add(dev.vibeboard.engine.decode.PrevWordRule.Cand(s, x.touchLl.toDouble()))
            if (ct == null && norm(s) == norm(c)) ct = x.touchLl.toDouble()
        }
        return PrevInput(c, cands, ct)
    }

    /** Sets the right-context check of an open event that has a decoder element. True if set. */
    @Synchronized fun setPrev(eventId: Long, log: PrevLog): Boolean { val d = open[eventId]?.decoder ?: return false; d.prev = log; return true }

    /** Changes the right-context check of an event that is still open (under this log's lock). False if the event is closed or has none. */
    @Synchronized fun updatePrev(eventId: Long, block: (PrevLog) -> Unit): Boolean { val pl = open[eventId]?.decoder?.prev ?: return false; block(pl); return true }

    /** Whether the event is still open, that is, results can still be attached to it. */
    @Synchronized fun isOpen(eventId: Long): Boolean = open.containsKey(eventId)

    @Volatile var changes = 0L; private set

    /**
     * Writes the event to the ring. [finalWord]: the word that finally stands in the text (after an undo or a retype), null if not known;
     * it is compared in memory with the decoder's strings and the keyboard's, and not stored.
     */
    @Synchronized fun finish(eventId: Long, outcome: TuningOutcome, finalWord: String? = null, how: Int = CorrHow.AUTO) {
        changes++
        val o = open.remove(eventId) ?: return
        val d = o.decoder
        // section "Slips": a word the keyboard knows replaced by another word while the decoder decided (counted, the strings are not kept)
        try { countWordToWord(o.typed, o.committed, o.typedValid, d, outcome) } catch (_: Throwable) {}
        try { for (c in spellingCounters(o.typed, o.committed, d, outcome)) VbCollect.countOnly(c) } catch (_: Throwable) {}
        if (d != null) completeDecoder(o, d, finalWord)
        if (d != null) try { d.dual?.let { DualLook.settle(it, d.finalIndex, outcome.undone, outcome.fixedLater); countDual(it) } } catch (_: Throwable) {}
        // schema 41: a word changed by hand afterwards or restored: numbers about the decision and the edit (the strings are compared here and not kept)
        if (d != null) try { o.fixSnap?.let { sn -> d.fix = FixLook.fill(o.typed, o.committed, finalWord, outcome, how, sn, d.cascade, fixDict) } } catch (_: Throwable) {}
        if (d != null) try { VbLearner.onWord(o.fieldClass, d, o.decoderStrings, outcome, how) } catch (_: Throwable) {} // the learner of the decision weights (numbers only)
        RelativeScores.apply(o.candidates, d)   // after the late look, which needs the absolute values
        val ev = TuningEvent(o.day, o.fieldClass, o.typedLength, o.candidates, if (o.stages.isEmpty()) outcome else outcome.copy(stageMs = outcome.stageMs + o.stages), d, o.ctx.toList(), o.pred)
        val sink = corrSink
        // schema 23: a random number shared by this event and its correction log entry, so that what the user teaches on the review screen can be attached here
        if (sink != null && o.fieldClass == FieldClass.NORMAL.id && !o.typed.isNullOrEmpty()) ev.ref = newRef()
        ring.add(ev)
        // debug correction log (off by default): gets the strings of this word once, here, and keeps nothing of the event
        sink?.let { s -> try { s.word(CorrWord(o.fieldClass, o.typed, o.committed, o.corrHb, d, o.decoderStrings, o.corrTexts, outcome, finalWord, how, o.spaceSplit, o.splitWords, o.splitBounds, ev.ref)) } catch (_: Throwable) {} }
    }

    private fun countWordToWord(typed: String?, committed: String?, typedValid: Boolean?, d: DecoderEvent?, outcome: TuningOutcome) {
        for (c in wordToWordCounters(typed, committed, typedValid, d, outcome)) VbCollect.countOnly(c)
    }

    private val refRandom = java.util.Random()
    private fun newRef(): Int { var r: Int; do { r = refRandom.nextInt(Int.MAX_VALUE) } while (r == 0); return r }

    /**
     * The review screen taught something about the event with [ref] (schema 23): [taught] is its corrected outcome (numbers only, see
     * [TaughtOutcome]), null to take it back. False if the event is no longer in the ring.
     */
    @Synchronized fun teach(ref: Int, taught: IntArray?): Boolean {
        if (ref == 0) return false
        val e = ring.toList().lastOrNull { it.ref == ref } ?: return false
        e.taught = taught
        try { settleTaught(e.decoder, taught) } catch (_: Throwable) {}
        try { VbLearner.onTaught(e.decoder, taught) } catch (_: Throwable) {}
        changes++
        return true
    }

    /** the review screen's lesson names the final word: the comparison's [DualLog.matched] and [DualLog.how] follow it (3 taught); a lesson about nothing but the block changes nothing */
    private fun settleTaught(d: DecoderEvent?, taught: IntArray?) {
        val l = d?.dual ?: return
        if (taught == null || taught.size < TaughtOutcome.SIZE || taught[0] == TaughtOutcome.NONE) return
        val fin = taught[3]
        if (fin == -3) return
        l.matched = (if (l.liveIndex >= 0 && l.liveIndex == fin) 1 else 0) or (if (l.cmpIndex >= 0 && l.cmpIndex == fin) 2 else 0)
        l.how = 3
    }

    /** the counters of one finished word of the comparison (numbers only; the per-word record is the export's `dual` element) */
    private fun countDual(l: DualLog) {
        VbCollect.countOnly("dual.words")
        VbCollect.countOnly(when (l.status) { DualLog.COMPARED -> "dual.compared"; DualLog.SKIPPED_BUSY -> "dual.skipped_busy"; DualLog.SKIPPED_NOT_READY -> "dual.skipped_not_ready"; else -> "dual.no_answer" })
        if (l.status == DualLog.COMPARED && l.liveIndex >= 0 && l.cmpIndex >= 0) VbCollect.countOnly(if (l.liveIndex == l.cmpIndex) "dual.agree" else "dual.disagree")
    }

    private fun completeDecoder(o: Open, d: DecoderEvent, finalWord: String?) {
        val typed = o.typed?.let(::norm)
        val committed = o.committed?.let(::norm)
        val fin = finalWord?.let(::norm)
        val hb = o.words?.map(::norm)
        for ((j, c) in d.candidates.withIndex()) {
            val s = o.decoderStrings.getOrNull(j)?.let(::norm) ?: continue
            c.equalsTyped = typed != null && s == typed
            c.equalsCommitted = committed != null && s == committed
            c.hbIndex = hb?.indexOf(s) ?: -1
        }
        d.finalIndex = if (fin == null) -2 else o.decoderStrings.map(::norm).indexOf(fin)
        d.committedIsFinal = if (fin == null || committed == null) -1 else if (fin == committed) 1 else 0
        d.finalIsTyped = if (fin == null || typed == null) -1 else if (fin == typed) 1 else 0
        d.segment?.let { sl -> val t = sl.text?.let(::norm)
            sl.committed = if (committed == null || t == null) -1 else if (committed == t) 1 else 0
            sl.finalIs = when { fin == null || t == null -> -1; fin == t -> 1; fin == typed -> 0; else -> 2 } }
        d.prev?.let { pl -> pl.finalIs = when {
            fin == null || committed == null -> -1
            fin == committed -> 0
            pl.best?.let(::norm) == fin -> 1
            pl.altStrings.any { norm(it) == fin } -> 2
            else -> 3
        } }
        if (d.live) lateLook(d)
        try { cascadeLook(d, o.decoderStrings) } catch (_: Throwable) {}
        try { d.cascade?.answer?.let { DualLook.fill(d, it, o.decoderStrings) } } catch (_: Throwable) {}
        // schema 17: every-word asking, from in-time scores only (the decoder does not decide would_kind 3 tokens: nothing to compute)
        try { d.cascade?.let { c -> if (d.wouldKind in 0..2) InTimeLook.fill(c, d.candidates, o.decoderStrings, if (d.wouldKind == 0) d.candidates.indexOfFirst { it.isLiteral } else d.wouldIndex) } } catch (_: Throwable) {}
        // the speed check after a model import (dev.vibeboard.llm.ModelSpeed): one count per word the model was asked about, in time or not
        try { d.cascade?.let { c -> if (c.asked == 1 && c.inTime >= 0) dev.vibeboard.llm.ModelSpeed.note(dev.vibeboard.llm.ModelProfiles.activeIdentity, c.inTime == 1) } } catch (_: Throwable) {}
        // the test hook (off by default): one line per word the model was asked about, numbers only (the acceptance and timing measurements read it)
        try { d.cascade?.let { c -> if (dev.vibeboard.engine.TestHook.on && c.asked == 1) android.util.Log.d(dev.vibeboard.engine.TestHook.TAG, "cascade asked=1 inTime=${c.inTime} answerMs=${c.answerMs ?: -1f} commitMs=${c.commitMs ?: -1f}") } } catch (_: Throwable) {}
    }

    /**
     * What the cascade would have decided, from the model's scores that arrived after the commit (the same rule as the live cascade, [dev.vibeboard.engine.decode.CascadeRule.decide]; the mixture since rule version 4):
     * for every word whose decoder decision was unsure, whatever the switch says, so that normal typing already shows whether the cascade would help. Nothing is changed in the text.
     */
    private fun cascadeLook(d: DecoderEvent, strings: List<String>) {
        val c = d.cascade ?: return
        if (c.unsure == 0) { c.would = 0; return }
        if (c.unsure != 1 || c.setMask == 0 || d.wouldKind == 3) return
        val lit = d.candidates.indexOfFirst { it.isLiteral }
        if (lit < 0) return
        fun lm(j: Int): Double? = d.candidates[j].lmWholeWordLogprob?.takeIf { it.isFinite() }?.toDouble()
        lm(lit) ?: return
        // the live rule (CascadeRule.decide: the mixture; since rule version 5 with the user's own words weighed on their own)
        val idx = d.candidates.indices.filter { j -> j == lit || (j < 31 && (c.setMask shr j) and 1 != 0) }
        val out = mixtureIndex(d.candidates, strings, idx, lit, d.literalUnknown) { j -> lm(j) } ?: return
        val decoderOut = if (d.wouldKind == 0) lit else d.wouldIndex
        c.wouldIndex = out
        c.would = when { out == decoderOut -> 1; out == lit -> 3; else -> 2 }
    }

    /** What the language model would have changed in a live decision: the same rule as the live one, with the model's whole-word scores instead of the unigram's. */
    private fun lateLook(d: DecoderEvent) {
        val lit = d.candidates.indexOfFirst { it.isLiteral }
        val com = d.candidates.indexOfFirst { it.equalsCommitted }
        if (lit < 0 || com < 0) return
        fun score(c: DecoderCandidate): Double? = c.lmWholeWordLogprob?.let { it + LATE_ALPHA * c.touchLl }
        val litScore = score(d.candidates[lit]) ?: return
        val comScore = score(d.candidates[com]) ?: return
        var best = -1; var bestScore = Double.NEGATIVE_INFINITY
        for ((j, c) in d.candidates.withIndex()) { if (c.isLiteral) continue; val s = score(c) ?: continue; if (s > bestScore) { best = j; bestScore = s } }
        val pick = if (best >= 0 && bestScore - litScore > LATE_MARGIN) best else lit
        val pickScore = if (pick == lit) litScore else bestScore
        d.lateGain = (pickScore - comScore).toFloat()
        d.lateChange = pick != com && pickScore - comScore > LATE_MARGIN
    }

    private fun norm(s: String) = s.lowercase().replace('’', '\'')

    /** Drops an open event without logging it (word never became final in a collectable way). */
    @Synchronized fun discard(eventId: Long) { open.remove(eventId) }

    @Synchronized fun merge(o: TuningLog, older: Boolean = false) {
        if (o === this) return
        changes++
        if (older) ring.prepend(o.ring.toList()) else for (e in o.ring.toList()) ring.add(e)
    }
    @Synchronized fun clear() { ring.clear(); open.clear() }
    @Synchronized fun isEmpty() = ring.size() == 0

    companion object {
        const val RING_CAPACITY = 5000
        private const val LATE_ALPHA = 1.6
        private const val LATE_MARGIN = 3.0
        const val MAX_CANDIDATES = 10
        private const val MAX_OPEN = 64
    }
}

/**
 * Schema 17: what the every-word asking did for one word, from its [CascadeLog.answer] (the model's request for exactly this word and candidate set), filled when
 * the word's event is completed: asked, in time (answer by the commit + the wait budget), latencies, and the mixture's decision from in-time scores only (late or
 * missing scores: the decoder's own decision, [decoderOut], stands). [strings]: the decoder candidates' strings (aligned with [cands]). Pure, for tests.
 */
object InTimeLook {
    fun fill(c: CascadeLog, cands: List<DecoderCandidate>, strings: List<String>, decoderOut: Int) {
        val a = c.answer ?: run {
            // asking was on (setting on, model ready) but this word had no request (fewer than MIN_LETTERS letters, not decided by the decoder at the key, model busy with nothing): not asked
            if (c.askingOn) { c.asked = 0; c.wouldInTime = 0; c.wouldInTimeIndex = decoderOut }
            return
        }
        val asked = a.askedNs
        c.asked = if (asked != 0L) 1 else 0
        if (asked == 0L) { c.inTime = -1; c.wouldInTime = 0; c.wouldInTimeIndex = decoderOut; return }
        val ans = a.answeredNs; val com = a.committedNs
        c.answerMs = if (ans != 0L) (ans - asked) / 1e6f else null
        c.commitMs = if (com != 0L) (com - asked) / 1e6f else null
        val ok = ans != 0L && com != 0L && ans <= com + a.budgetMs * 1_000_000L
        c.inTime = if (ok) 1 else 0
        c.wouldInTime = 0; c.wouldInTimeIndex = decoderOut
        val lm = a.scores
        if (!ok || lm == null) return
        val lit = cands.indexOfFirst { it.isLiteral }
        if (lit < 0) return
        fun modelOf(j: Int): Double? {
            val k = a.answerStrings.indexOf(strings.getOrNull(j) ?: return null)
            return if (k < 0) null else lm.getOrNull(k)?.takeIf { it.isFinite() }
        }
        modelOf(lit) ?: return
        val out = mixtureIndex(cands, strings, cands.indices.toList(), lit) { j -> modelOf(j) } ?: return
        c.wouldInTimeIndex = out
        c.wouldInTime = when { out == decoderOut -> 1; out == lit -> 3; else -> 2 }
    }
}

/**
 * Schema 22, `segment` of the decoder element: the decoder's best reading of the token as two to four words (docs/engine-decoder.md, "One to four words in
 * one search"), numbers only. [words]: its word count; [tapBounds] / [omitBounds]: its word boundaries that are a tap aimed at the space bar landing on a
 * letter / a space never tapped; [leadOne]: its score minus that of the best one-word reading (the typed string included; nats of the decoder's score,
 * 0.25 steps); [leadTyped]: its score minus that of the typed string; [rank]: its place in the decoder's ranking (0 best); [committed]: 1 it is what was
 * committed (by the missing-space repair or the decoder), 0 not, -1 unknown; [finalIs]: what the user finally kept: 1 this reading, 0 the typed string,
 * 2 something else, -1 unknown.
 */
class SegLog(var words: Int, var tapBounds: Int, var omitBounds: Int, var leadOne: Float, var leadTyped: Float, var rank: Int,
             var committed: Int = -1, var finalIs: Int = -1) {
    /** memory only, never stored: the reading itself (compared with the committed and the final word when the event closes) */
    @Transient var text: String? = null
}

/** Section "Slips": the decoder (live) replaced a word the keyboard's dictionary knows by another word (counter; the strings are not kept). */
const val WORD_TO_WORD = "decoder.word_to_word"
/** ... and the user restored the typed word (undo through Backspace or the strip). */
const val WORD_TO_WORD_RESTORED = "decoder.word_to_word.restored"

/**
 * The counters a finished word bumps (section "Slips"): [WORD_TO_WORD] when the decoder made the live decision and the committed word differs from a typed
 * string the keyboard's dictionary knows (not by case or apostrophes only, one word), and [WORD_TO_WORD_RESTORED] as well when the user restored the typed word.
 */
fun wordToWordCounters(typed: String?, committed: String?, typedValid: Boolean?, d: DecoderEvent?, outcome: TuningOutcome): List<String> {
    if (d == null || !d.live || typedValid != true || typed == null || committed == null) return emptyList()
    if (committed.contains(' ') || committed.replace("'", "").equals(typed.replace("'", ""), ignoreCase = true)) return emptyList()
    return if (outcome.undone) listOf(WORD_TO_WORD, WORD_TO_WORD_RESTORED) else listOf(WORD_TO_WORD)
}

/** Section "Spelling mistakes as edits of the channel": the decoder (live) committed a reading that used a spelling edit (counters; the strings are not kept). */
const val SPELLING_REPAIRED = "decoder.spelling.repaired"
/** ... by the kind of its first spelling edit: decoder.spelling.repaired.s (a letter for another), .o (a letter left out), .x (an extra letter), .w (two letters swapped) */
const val SPELLING_REPAIRED_BY = "decoder.spelling.repaired."
/** ... and the user restored the typed string (undo through Backspace or the strip). */
const val SPELLING_RESTORED = "decoder.spelling.restored"
/** ... by the kind of its first spelling edit (decoder.spelling.restored.s|o|x|w), */
const val SPELLING_RESTORED_BY = "decoder.spelling.restored."
/** ... the user did not restore it at once but edited or retyped the word later (the repaired word was changed back or into another), and by kind (decoder.spelling.fixed_later.s|o|x|w). repaired minus both is what stayed. */
const val SPELLING_FIXED_LATER = "decoder.spelling.fixed_later"
const val SPELLING_FIXED_LATER_BY = "decoder.spelling.fixed_later."

/** The counters a finished word bumps when the live decision's output used a spelling edit ([DecoderEvent.spellEdit]) and that output was committed. */
fun spellingCounters(typed: String?, committed: String?, d: DecoderEvent?, outcome: TuningOutcome): List<String> {
    val k = d?.spellEdit ?: return emptyList()
    if (!d.live || typed == null || committed == null || k.isEmpty()) return emptyList()
    if (committed.replace("'", "").equals(typed.replace("'", ""), ignoreCase = true)) return emptyList()
    val out = arrayListOf(SPELLING_REPAIRED, SPELLING_REPAIRED_BY + k[0])
    if (outcome.undone) { out += SPELLING_RESTORED; out += SPELLING_RESTORED_BY + k[0] }
    else if (outcome.fixedLater) { out += SPELLING_FIXED_LATER; out += SPELLING_FIXED_LATER_BY + k[0] }
    return out
}
