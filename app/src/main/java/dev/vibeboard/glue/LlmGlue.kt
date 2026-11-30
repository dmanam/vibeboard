// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.glue

import android.content.Context
import android.content.SharedPreferences
import dev.vibeboard.collect.Cpu
import dev.vibeboard.collect.Quiet
import dev.vibeboard.collect.Timing
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbOverlay
import dev.vibeboard.llm.LlmEngine
import dev.vibeboard.llm.LlmPrefs
import dev.vibeboard.llm.LlmResult
import dev.vibeboard.llm.LlmResultListener
import dev.vibeboard.llm.LlmRuntime
import dev.vibeboard.llm.Purpose
import dev.vibeboard.llm.ShadowScorer
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.utils.prefs
import java.util.ArrayDeque
import java.util.Locale

/** Where the text before the cursor comes from (RichInputConnection.getTextBeforeCursor in the keyboard). */
/** set by RichInputConnection.getTextBeforeCursor: whether the last answer came from the keyboard's own text cache (main thread only; for the timing stage of the context read) */
object ContextProbe { @JvmField var fromCache = false }

fun interface TextSource { fun textBeforeCursor(n: Int): CharSequence? }

/** What the glue writes to: the collect package in the keyboard, a recording fake in tests. */
interface GlueSink {
    /** The attach functions return whether the event was still open (and had the candidate). */
    fun attachLm(eventId: Long, candidateIndex: Int, firstTokenLogprob: Float?, wholeWordLogprob: Float?, tokenCount: Int?): Boolean
    fun attachStage(eventId: Long, stage: String, ms: Float): Boolean
    fun timing(stage: String, ms: Float, n: Int)
    fun overlay(line: String)
    /** The language model's score of candidate [index] of the shadow decoder (see [DecoderHook]); false if the event is closed. */
    fun attachDecoderLm(eventId: Long, index: Int, wholeWordLogprob: Float?): Boolean = false
    /** Schema 14: how much context the model had for the request that scored the event (see [dev.vibeboard.collect.ModelCtx]). */
    fun attachCtx(eventId: Long, ctx: dev.vibeboard.collect.ModelCtx): Boolean = false
}

/**
 * The shadow word decoder as the glue sees it. [capture] runs on the main thread just before a word is committed and copies what the decoder
 * needs (null: it does not run for this word); [run] runs on the decoder thread, attaches its numbers to the tuning event and returns its candidate
 * strings, which are scored by the language model in the same request as the keyboard's own candidates.
 */
interface DecoderHook {
    fun wanted(): Boolean
    fun capture(typed: String): Any?
    fun run(eventId: Long, captured: Any, typed: String): List<String>
}

/**
 * Connects the suggestion events of the collect package to the language model, one scoring per committed word:
 *  - [onSuggestions] (keystroke path, any thread) only remembers the latest event: its id, the typed word and a
 *    reference to the suggestion list. It copies no text and touches no engine.
 *  - [onCommit] (main thread, just before the word is committed) is where the work happens: if the remembered event is
 *    still the live one of the collect package, the text before the word is read once and one request is queued.
 *  - requests run strictly one at a time and in order (the engine itself keeps only the newest pending request, which
 *    would lose results); at most [maxPending] wait, the oldest is dropped (and counted) beyond that.
 * Nothing is remembered when [enabled] is false or the collect package gave no event (field excluded, collection off).
 * The scorer, and with it the engine and its thread, is created by the first request ([scorerFactory]).
 */
class LlmGlueCore(
    private val enabled: () -> Boolean,
    private val currentEventId: () -> Long,
    private val scorerFactory: (LlmResultListener) -> ShadowScorer,
    private val sink: GlueSink,
    private val maxPending: Int = 3,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val hook: DecoderHook? = null,
    private val offload: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    /** the text before the word as the model should read it (second argument: the text starts where the field starts); the default leaves it as it is */
    private val contextTransform: (String, Boolean) -> String = { text, _ -> text },
    /** the model is loaded and answers (the engine's state); the cascade is only asked while it is */
    private val modelReady: () -> Boolean = { true },
    /** a native load runs now (engine.loading) */
    private val modelLoading: () -> Boolean = { false },
    /** the engine gave up on the model: a failed load, a blocked retry or the load guard (State.Unavailable) */
    private val modelUnusable: () -> Boolean = { false },
    /** evaluates a context ahead of a question about it (the engine's lowest-priority job; see [prefetch]); null: none */
    private val prefetcher: ((String) -> Unit)? = null,
    /** energy proxy: the engine's model milliseconds and tokens so far (null: no engine yet); read per committed word */
    private val busy: () -> Pair<Double, Long>? = { null },
    /** the same split by [Purpose] (index = purpose; null: no engine yet) */
    private val busyBy: () -> Pair<DoubleArray, LongArray>? = { null },
    /** shadow scoring of one committed word in this many (1: every word); see [shadowWeight] */
    private val sampleEvery: () -> Int = { 1 },
    /** the sampling coin: uniform in [0, 1), knows nothing of the word */
    private val random: () -> Double = { java.util.concurrent.ThreadLocalRandom.current().nextDouble() },
    /** the right-context check's request (dev.vibeboard.shadow.PrevCheck): words scored after a context, straight to the engine at its lowest priority; null: none */
    private val lowScorer: ((String, List<String>, (DoubleArray?, Double) -> Unit) -> Unit)? = null,
) {
    private class Seen(val id: Long, val typed: String, val words: () -> List<String>)
    /**
     * [words] = the keyboard's candidates ([hbCount] of them) followed by the decoder's strings that are not among them; [extra] = the decoder's strings in its own order.
     * [cascade]: a request of the cascade (the decision rule's second opinion), not of the shadow scoring: its scores go to this callback (null: no scores) and nowhere else.
     */
    private class Request(val id: Long, val context: String, val words: List<String>, val at: Long, val hbCount: Int = words.size, val extra: List<String> = emptyList(),
                          val cascade: ((DoubleArray?, Double) -> Unit)? = null,
                          /** the position of the word in its field and sentence (buckets), and for a cascade request the tuning event of the word (0 none) */
                          val shape: dev.vibeboard.engine.predict.ContextShape? = null, val event: Long = 0,
                          /** a shadow request: 1 / the chance that its word was scored ([shadowWeight]) */
                          val weight: Int = 1)

    @Volatile private var seen: Seen? = null

    private val lock = Any()
    private val queue = ArrayDeque<Request>()
    private var inFlight: Request? = null
    private var inFlightSince = 0L
    private var scorer: ShadowScorer? = null
    /** the cascade's requests at the engine (at most one running and one waiting there; the engine answers a replaced one "superseded"), by their negative ids */
    private val cascadeOut = LinkedHashMap<Long, Request>()
    private var cascadeIds = 0L
    /** when a request of this field was last answered without a full re-evaluation of the text: the model's context is warm (0: not for this field) */
    @Volatile private var warmAt = 0L

    /**
     * Suggestions for the composing word, or the next-word predictions when [typed] is empty, were computed;
     * [eventId] is what [dev.vibeboard.collect.VbCollect.onSuggestions] returned (0: no event).
     */
    fun onSuggestions(eventId: Long, typed: String, words: () -> List<String>) {
        // the collect package drops its previous open event when a new one starts, so only the latest one can be attached to
        seen = if (eventId != 0L && (enabled() || hook?.wanted() == true)) Seen(eventId, typed, words) else null
    }

    /**
     * The composing word [typed] ("" if none: a picked prediction) is about to be committed; the text of the field still
     * contains it as composing text.
     */
    fun onCommit(typed: String, source: TextSource) {
        val cpu0 = Cpu.begin()
        try { commitImpl(typed, source) } finally { Cpu.end(if (Quiet.on) Cpu.Stage.LLM_GLUE_DECISION else Cpu.Stage.LLM_SHADOW, cpu0) }
    }

    private fun commitImpl(typed: String, source: TextSource) {
        accountWord()
        val s = seen ?: return
        seen = null
        if (s.typed != typed || s.id != currentEventId()) return   // not the live event of this word
        val llm = enabled()
        // the shadow decoder: copy the points of the taps now (main thread), run it on its own thread
        // "Only what typing needs": no shadow decoder; the model still gets its request for the word (it keeps the context warm, which the cascade needs
        // before it may ask), but for the typed word only: no candidates to score, no decoder strings
        val quiet = Quiet.on
        val captured = if (!quiet && typed.isNotEmpty() && hook?.wanted() == true) try { hook.capture(typed) } catch (_: Throwable) { null } else null
        if (!llm && captured == null) return
        val words = s.words().take(if (quiet) 1 else MAX_CANDIDATES)
        if (captured == null && words.isEmpty()) return
        // the shadow scoring is log-only work: sampled ([shadowWeight]); a word that is not drawn is not scored (the decoder's shadow still runs)
        val weight = if (llm) shadowWeight() else 0
        // the text before the cursor, for the model (null: no model, not drawn, or the text could not be read: then only the decoder runs)
        val context: String? = if (weight == 0) null else readContext(typed, source)
        if (captured == null) {
            if (context == null) return
            enqueue(Request(s.id, context, words, nowMs(), shape = shapeOf(context), weight = weight))
            return
        }
        val id = s.id; val at = nowMs()
        offload.execute {
            val extra = try { hook!!.run(id, captured, typed) } catch (_: Throwable) { emptyList() }
            if (context != null && (words.isNotEmpty() || extra.isNotEmpty())) {
                val merged = ArrayList<String>(words)
                for (e in extra) if (e !in merged) merged.add(e)
                enqueue(Request(id, context, merged, at, words.size, extra, shape = shapeOf(context), weight = weight))
            }
        }
    }

    /**
     * Whether the committed word gets a shadow scoring, as its weight (0: not scored). One word in [sampleEvery] is drawn by a coin that knows nothing of the word, its
     * text, its timing or the queue (weight N = 1/p); every word is scored (weight 1) when [sampleEvery] is 1 and while the model's context is cold, because the cascade
     * may only ask on a warm context and the shadow requests are what warms it at the start of a field. With 1/p weights the sample stays unbiased (Horvitz-Thompson).
     * Timing (only while sampling, N > 1): llm_shadow_sampled (ms = the weight), llm_shadow_unsampled.
     */
    private fun shadowWeight(): Int {
        val every = (try { sampleEvery() } catch (_: Throwable) { 1 }).coerceIn(1, MAX_SAMPLE_EVERY)
        val w = when {
            every == 1 || !warm() -> 1
            (try { random() } catch (_: Throwable) { 0.0 }) * every < 1.0 -> every
            else -> 0
        }
        if (every > 1) { if (w > 0) sink.timing("llm_shadow_sampled", w.toFloat(), 1) else sink.timing("llm_shadow_unsampled", 0f, 1) }
        return w
    }

    private fun warm(): Boolean = warmAt != 0L && nowMs() - warmAt < WARM_MS

    /**
     * The text before the composing word [typed] as the model should read it (main thread: it reads the connection's cache), null if it cannot be read or does not end in
     * [typed]. The shadow scoring reads it at the commit; the cascade reads it while the word is typed, with exactly the same transformation.
     */
    fun readContext(typed: String, source: TextSource, count: Boolean = true): String? {
        // measured, not changed: the next export shows what the read costs and whether the connection answered from its cache
        val t0 = System.nanoTime()
        val raw = try { source.textBeforeCursor(READ_CHARS + typed.length)?.toString() } catch (_: Throwable) { null }
        if (count) try { sink.timing(if (ContextProbe.fromCache) "llm_context_cache" else "llm_context_ipc", (System.nanoTime() - t0) / 1e6f, READ_CHARS + typed.length) } catch (_: Throwable) {}
        return when {
            raw == null -> null
            typed.isEmpty() -> raw
            raw.endsWith(typed) -> raw.dropLast(typed.length)
            else -> { if (count) sink.timing("llm_skipped_context", 0f, 1); null }
        }?.takeLast(READ_CHARS)?.let { c -> try { contextTransform(c, raw != null && raw.length < READ_CHARS + typed.length) } catch (_: Throwable) { c } }
    }

    private var lastBusyMs = -1.0
    private var lastBusyTokens = 0L
    private var lastBusyBy: DoubleArray? = null
    private var lastBusyTokensBy: LongArray? = null

    /**
     * Energy proxy, once per committed word while the model is on: "llm_word" with ms = model milliseconds spent since the previous committed word
     * (all requests: shadow scoring, cascade, prediction, prefetch) and n = tokens put through the model in that time. Its mean x 100 is the model
     * time per 100 words; sum_n / count the tokens per word. Main thread.
     */
    private fun accountWord() {
        if (!enabled()) return
        val b = try { busy() } catch (_: Throwable) { null } ?: return
        if (lastBusyMs >= 0 && b.first >= lastBusyMs) sink.timing("llm_word", (b.first - lastBusyMs).toFloat(), (b.second - lastBusyTokens).toInt().coerceAtLeast(0))
        lastBusyMs = b.first; lastBusyTokens = b.second
        // the same by purpose: llm_word_<decision|context|predict|shadow|low>, one entry each per committed word (mean x 100 = model ms per 100 words for that purpose)
        val by = try { busyBy() } catch (_: Throwable) { null } ?: return
        val pm = lastBusyBy; val pt = lastBusyTokensBy
        if (pm != null && pt != null) for (p in 0 until minOf(Purpose.COUNT, by.first.size, pm.size)) {
            val d = by.first[p] - pm[p]
            if (d >= 0) sink.timing("llm_word_" + Purpose.NAMES[p], d.toFloat(), (by.second[p] - pt[p]).toInt().coerceAtLeast(0))
        }
        lastBusyBy = by.first; lastBusyTokensBy = by.second
    }

    /**
     * Asks the model to evaluate [context] (the text before the word being typed, as [readContext] gives it) ahead of a question about that word.
     * Also wakes an unloaded model (the engine loads it for the job); never blocks; the engine runs it after every other request. The engine decides about a model it gave up on.
     * on the model. A finished prefetch marks the context warm ([markWarm]): the evaluated text is what the question will need.
     */
    fun prefetch(context: String) {
        if (!enabled()) return
        try { prefetcher?.invoke(context); sink.timing("llm_prefetch", 0f, 1) } catch (_: Throwable) {}
    }

    /**
     * A field started or the keyboard was shown: wakes the model if it is unloaded and primes its context (empty text; the first letter of the first word
     * prefetches the real text), so that the first word of the field is decided with the model. Never blocks, never runs the model on the calling thread.
     */
    fun wake() {
        if (!enabled()) return
        if (!modelReady() || warmAt == 0L) wakeAt = nowMs()
        prefetch("")
        sink.timing("llm_wake", 0f, if (modelReady()) 0 else 1)   // n = 1: the model had to be loaded
    }

    /** A prefetch (or the wake) finished: the engine's context is the one a question will find. Worker thread. */
    fun markWarm() {
        val t = nowMs()
        warmAt = t
        val w = wakeAt
        if (w != 0L) { wakeAt = 0L; sink.timing("llm_wake_ready", (t - w).toFloat(), 1) }
    }

    /** The model was unloaded: what its context held is gone. */
    fun markCold() { warmAt = 0L }

    @Volatile private var wakeAt = 0L

    /** A field started or ended: what was remembered of the last word (its candidates) must not outlive the field. */
    fun clearSeen() { seen = null; warmAt = 0L; wakeAt = 0L }

    /** Forgets what is remembered and queued and lets go of the scorer (its engine was shut down, the next request makes a new one). */
    fun reset() {
        seen = null
        val dropped = synchronized(lock) { queue.clear(); inFlight = null; scorer = null; warmAt = 0L; ArrayList(cascadeOut.values).also { cascadeOut.clear() } }
        for (d in dropped) try { d.cascade?.invoke(null, 0.0) } catch (_: Throwable) {}
    }

    /**
     * Whether the cascade may ask the model for a word of this field: the model is installed, on and loaded, and its context is warm (a request of this field was
     * answered within [WARM_MS] without having to evaluate the whole text again). Cold: no cascade for the word.
     */
    /** tests: the context counts as warm now */
    fun warmForTest() { warmAt = nowMs() }

    /** why the cascade can or cannot ask the model now: one of [ModelWhy]'s constants (READY: it can) */
    fun cascadeWhy(): Int = when {
        !enabled() -> ModelWhy.OFF
        modelUnusable() -> ModelWhy.UNUSABLE
        !modelReady() -> if (modelLoading() || (wakeAt != 0L && nowMs() - wakeAt < WAKE_LOADING_MS)) ModelWhy.LOADING else ModelWhy.NOT_LOADED
        warmAt == 0L || nowMs() - warmAt >= WARM_MS -> ModelWhy.COLD
        else -> ModelWhy.READY
    }

    /** whether a wake or prefetch would be accepted (the model is installed and on; a model the engine gave up on is retried by the engine itself, which knows its blocks) */
    fun canWake(): Boolean = enabled()

    fun cascadeReady(): Boolean = cascadeWhy() == ModelWhy.READY

    /** swipes (dev.vibeboard.swipe.SwipeModel): the model is on and loaded; no warm context needed, the swipe's own prefetch evaluates it while the finger moves */
    fun swipeReady(): Boolean = enabled() && modelReady()

    /**
     * Queues the cascade's request: [words] are scored as whole words after [context] (the text before the composing word, as the model should read it); the scores
     * (one per word, -infinity where the model could not score it) and the model's time in ms go to [done], on the model's worker thread; null scores = no answer
     * (superseded by a newer cascade request, failed, model gone). Never blocks, never runs the model on the calling thread. The request goes straight to the engine as
     * its first priority ([Purpose.DECISION]): it waits only for a running decision or context evaluation; a running prediction or shadow scoring is aborted for it (the
     * shadow scoring runs again afterwards). A newer cascade request replaces one that is still waiting.
     */
    fun submitCascade(context: String, words: List<String>, done: (DoubleArray?, Double) -> Unit) {
        val r: Request
        val evicted = ArrayList<Request>(1)
        synchronized(lock) {
            r = Request(--cascadeIds, context, words, nowMs(), cascade = done, shape = shapeOf(context), event = currentEventId())
            cascadeOut[r.id] = r
            // the engine answers every request; a lost answer must not keep its entry forever
            while (cascadeOut.size > MAX_CASCADE_OUT) { val k = cascadeOut.keys.first(); cascadeOut.remove(k)?.let { evicted.add(it) } }
        }
        for (e in evicted) try { e.cascade?.invoke(null, 0.0) } catch (_: Throwable) {}
        try {
            scorerNow().onSuggestions(r.context, "", r.words, r.id, Purpose.DECISION)
        } catch (_: Throwable) {
            val mine = synchronized(lock) { cascadeOut.remove(r.id) }
            sink.timing("llm_failed", 0f, 1)
            try { mine?.cascade?.invoke(null, 0.0) } catch (_: Throwable) {}
        }
    }

    private fun scorerNow(): ShadowScorer = synchronized(lock) { scorer ?: scorerFactory(listener).also { scorer = it } }

    /** requests not answered yet: the shadow's queued and in-flight ones and the cascade's at the engine */
    val pendingCount: Int get() = synchronized(lock) { queue.size + (if (inFlight != null) 1 else 0) + cascadeOut.size }

    /**
     * The right-context check's request: [words] scored after [context]; scores (one per word, -infinity where not scorable) and the model's ms go to [done]
     * on the model's worker, null scores = no answer (canceled by another request, failed, no model). Only while the model is on and loaded; it bypasses
     * this queue (it must never wait in front of anything) and goes to the engine's lowest-priority slot.
     */
    fun submitPrev(context: String, words: List<String>, done: (DoubleArray?, Double) -> Unit) {
        val ls = lowScorer
        if (ls == null || !enabled() || !modelReady()) { done(null, 0.0); return }
        ls(context, words, done)
    }

    /** whether a cascade request (for the word being typed) waits or runs */
    fun cascadeBusy(): Boolean = synchronized(lock) { cascadeOut.isNotEmpty() }

    val scorerCreated: Boolean get() = scorer != null

    private fun enqueue(r: Request) {
        var dropped = 0
        synchronized(lock) {
            queue.addLast(r)
            while (queue.size > maxPending) { queue.removeFirst(); dropped++ }
        }
        repeat(dropped) { sink.timing("llm_dropped", 0f, 1) }
        pump()
    }

    private fun pump() {
        val r: Request
        var stalled = false
        synchronized(lock) {
            if (inFlight != null) {
                if (nowMs() - inFlightSince < STALL_MS) return
                inFlight = null   // a result that never came back must not block the queue forever
                stalled = true
            }
            r = queue.pollFirst() ?: return
            inFlight = r
            inFlightSince = nowMs()
        }
        if (stalled) sink.timing("llm_stalled", 0f, 1)
        try {
            scorerNow().onSuggestions(r.context, "", r.words, r.id, Purpose.SHADOW)
        } catch (_: Throwable) {
            synchronized(lock) { if (inFlight === r) inFlight = null }
            sink.timing("llm_failed", 0f, 1)
            try { r.cascade?.invoke(null, 0.0) } catch (_: Throwable) {}
            pump()
        }
    }

    private fun finished(eventId: Long) {
        synchronized(lock) { if (inFlight?.id == eventId) inFlight = null }
        pump()
    }

    private val listener = object : LlmResultListener {
        override fun onLlmResult(result: LlmResult) {
            try {
                val id = result.eventId
                // a cascade request has a negative id and is not the shadow's request in flight
                val req = synchronized(lock) { if (id < 0) cascadeOut.remove(id) else inFlight?.takeIf { it.id == id } }
                val cascade = req?.cascade
                // how the scoring was done (numbers only): decodes and rows per request, words answered from the memo, the device's decode cost
                sink.timing(if (cascade != null) "llm_cascade_decodes" else "llm_decodes", result.scoreMs.toFloat(), result.decodes)
                sink.timing("llm_rows", 0f, result.rows)
                if (result.memoHits > 0) sink.timing("llm_memo_hits", 0f, result.memoHits)
                if (result.flatGroups > 0) sink.timing("llm_flat_groups", 0f, result.flatGroups)
                if (result.costFixedMs > 0) { sink.timing("llm_cost_fixed", result.costFixedMs.toFloat(), 1); sink.timing("llm_cost_row", result.costRowMs.toFloat(), 1) }
                if (cascade != null) {
                    // the cascade's request: its scores go to its own callback; nothing is attached to an event
                    val scores = DoubleArray(req.words.size) { i -> result.candidates.getOrNull(i)?.wholeWordLogProb?.toDouble()?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY }
                    if (!result.contextFull) warmAt = nowMs()
                    if (req.event != 0L) sink.attachCtx(req.event, ctxOf(2, result, req.shape))
                    sink.timing("llm_cascade_context", result.contextMs.toFloat(), result.tokensEvaluated)
                    sink.timing("llm_cascade_score", result.scoreMs.toFloat(), req.words.size)
                    cascade(scores, result.contextMs + result.scoreMs)
                    return
                }
                if (!result.contextFull && result.candidates.isNotEmpty()) warmAt = nowMs()
                val age = req?.let { nowMs() - it.at } ?: 0L
                val hbCount = req?.hbCount ?: result.candidates.size
                // Results can only be attached while the collect package keeps the event open. It closes (finishes or
                // drops) an event when the word is final: at once for words without tracked taps, two committed words
                // later, when the field or keyboard is left, the cursor moves, after 30 s idle, or on erase. Candidate 0
                // exists in every event, so a refusal there means the event is closed ("late").
                var attached = 0
                var refused = 0
                for ((i, c) in result.candidates.withIndex()) {
                    if (i >= MAX_CANDIDATES || i >= hbCount) break
                    val ok = sink.attachLm(id, i, c.firstTokenLogProb.takeIf { it.isFinite() }, c.wholeWordLogProb.takeIf { it.isFinite() },
                        c.tokenCount.takeIf { c.wholeWordLogProb.isFinite() })
                    if (ok) attached++ else refused++
                    if (i == 0 && !ok) break
                }
                // the decoder's strings, scored in the same call (a string that is also one of the keyboard's candidates shares its score)
                var decoderAttached = 0
                if (req != null) for ((j, w) in req.extra.withIndex()) {
                    val c = result.candidates.getOrNull(req.words.indexOf(w)) ?: continue
                    if (sink.attachDecoderLm(id, j, c.wholeWordLogProb.takeIf { it.isFinite() })) decoderAttached++
                }
                if (attached == 0 && decoderAttached == 0) {
                    if (result.candidates.isNotEmpty()) sink.timing("llm_late", age.toFloat(), 1)   // ms = how long after the commit
                } else {
                    if (refused > 0) sink.timing("llm_unattached", 0f, refused)   // event open but candidate missing: a bug
                    sink.attachStage(id, "llm_context", result.contextMs.toFloat())
                    sink.attachStage(id, "llm_score", result.scoreMs.toFloat())
                    sink.attachCtx(id, ctxOf(1, result, req?.shape, req?.weight ?: 1))
                }
                // n = tokens actually run through the model (the rest of the window was reused)
                sink.timing("llm_context", result.contextMs.toFloat(), result.tokensEvaluated)
                if (result.contextFull) sink.timing("llm_context_full", result.contextMs.toFloat(), result.tokensEvaluated)
                if (result.windowJump) sink.timing("llm_window_jump", 0f, 1)
                if (result.windowReset) sink.timing("llm_window_reset", 0f, 1)
                sink.timing("llm_score", result.scoreMs.toFloat(), result.candidates.size)
                sink.overlay(scoreLine(result))
            } catch (_: Throwable) {
            } finally {
                finished(result.eventId)
            }
        }

        override fun onLlmFailure(eventId: Long, kind: String) {
            try { sink.timing("llm_$kind", 0f, 1) } catch (_: Throwable) {}
            try { synchronized(lock) { if (eventId < 0) cascadeOut.remove(eventId) else inFlight?.takeIf { it.id == eventId } }?.cascade?.invoke(null, 0.0) } catch (_: Throwable) {}
            finished(eventId)
        }
    }

    companion object {
        /**
         * Characters of text before the word that are read and handed over. The model layer picks the start of its window in
         * them and keeps it from word to word (see Config.window_chars); a window that always began 256 characters before the
         * newest word started somewhere else every time and was evaluated from scratch (30 to 400 ms per word instead of
         * about 10). Under the 1024 characters the connection's cache holds, so no binder call even with a long typed word.
         */
        const val READ_CHARS = 900
        const val MAX_CANDIDATES = 10

        /** the position of the next word in the field and the sentence, from the text the model reads */
        fun shapeOf(context: String) = dev.vibeboard.engine.predict.ContextShape.of(context, context.length < READ_CHARS)

        /** Schema 14: the context the model had for a request, as small buckets ([shape] null: positions unknown, bucket 7) */
        fun ctxOf(kind: Int, r: LlmResult, shape: dev.vibeboard.engine.predict.ContextShape?, weight: Int = 1) = dev.vibeboard.collect.ModelCtx(kind,
            dev.vibeboard.engine.predict.LogBuckets.tokens((r.contextTokens - r.prefixTokens).coerceAtLeast(0)), dev.vibeboard.engine.predict.LogBuckets.words(r.contextWords),
            dev.vibeboard.engine.predict.LogBuckets.warmth(r.contextFull, r.restored || r.windowJump || r.windowReset), shape?.field ?: 7, shape?.sentence ?: 7, weight)
        private const val STALL_MS = 30_000L
        /** cascade requests remembered at most (one runs and one waits at the engine; the rest are answers that never came) */
        private const val MAX_CASCADE_OUT = 4
        /** the sampling of the shadow scoring cannot be sparser than this */
        const val MAX_SAMPLE_EVERY = 64
        /** the setting (no screen; adb or a test) for one shadow scoring in N committed words; 1 = every word */
        const val PREF_SHADOW_SAMPLE_EVERY = "vb_shadow_sample_every"
        const val DEFAULT_SHADOW_SAMPLE_EVERY = 4
        /** a context that was answered longer ago than this is no longer called warm */
        const val WARM_MS = 60_000L
        /** after a wake request the model counts as "loading" this long (the load starts when the engine reaches the job) */
        const val WAKE_LOADING_MS = 5_000L

        /** "LM  the -1.2  then -3.0  I -4.1": the first four candidates; tokens that cannot be scored show as "?" */
        fun scoreLine(r: LlmResult): String = r.candidates.take(4).joinToString("  ", "LM  ") {
            it.word.take(14) + " " + if (it.wholeWordLogProb.isFinite()) String.format(Locale.US, "%.1f", it.wholeWordLogProb) else "?"
        } + String.format(Locale.US, "   %.0f+%.0f ms", r.contextMs, r.scoreMs)
    }
}

/**
 * The keyboard's instance: reads the switch and the model state, creates the engine on the first request, and forwards
 * the service's life cycle. Every entry point swallows its exceptions: the model layer must never disturb typing.
 */
object LlmGlue {
    /** hidden preference (no setting, not in the search; for measuring): false = the decision request waits for a running key-target table job instead of stopping it (LlmEngine.decisionPreemptsTable); default true */
    const val PREF_DECISION_PREEMPTS_TABLE = "vb_decision_preempts_table"
    @Volatile private var app: Context? = null
    @Volatile private var prefs: SharedPreferences? = null

    private val sink = object : GlueSink {
        override fun attachLm(eventId: Long, candidateIndex: Int, firstTokenLogprob: Float?, wholeWordLogprob: Float?, tokenCount: Int?) =
            VbCollect.attachLm(eventId, candidateIndex, firstTokenLogprob, wholeWordLogprob, tokenCount)
        override fun attachStage(eventId: Long, stage: String, ms: Float) = VbCollect.attachStage(eventId, stage, ms)
        override fun attachDecoderLm(eventId: Long, index: Int, wholeWordLogprob: Float?) = VbCollect.attachDecoderLm(eventId, index, wholeWordLogprob)
        override fun attachCtx(eventId: Long, ctx: dev.vibeboard.collect.ModelCtx) = VbCollect.attachCtx(eventId, ctx)
        override fun timing(stage: String, ms: Float, n: Int) = Timing.record(stage, ms, n)
        override fun overlay(line: String) { if (VbCollect.overlayEnabled()) VbOverlay.scoreLine = line }
    }

    /** Model events (load time, unloads and why) go to the timing log: the phase gate counts how often Android makes us reload. */
    private val engineEvents = LlmEngine.EngineListener { kind, ms -> Timing.record(kind, ms, 1)
        if (dev.vibeboard.engine.TestHook.on && (kind.startsWith("llm_decision_wait_") || kind.startsWith("llm_preempted_"))) android.util.Log.d(dev.vibeboard.engine.TestHook.TAG, "model $kind ms=" + String.format(java.util.Locale.ROOT, "%.1f", ms))
        if (kind.startsWith("llm_unload")) try { core.markCold() } catch (_: Throwable) {} }

    /**
     * The model was replaced or removed (an import over the old one, a deletion; also by another process, see [fieldChanged]): everything that was derived
     * from the old model is dropped here or by its own generation check (the next-word index: PredictIndexStore): waiting and queued requests, the cascade's
     * tickets (their scores are the old model's), the key-target letter table. Called on the thread that changed the model; quick.
     */
    private val modelEvents = LlmEngine.ModelListener { _ ->
        try { core.reset() } catch (_: Throwable) {}
        try { dev.vibeboard.shadow.CascadeLive.reset() } catch (_: Throwable) {}
        try { dev.vibeboard.engine.ModelKeyPriors.forget() } catch (_: Throwable) {}
        Timing.record("model_changed", 0f, 1)
    }

    private val realCore by lazy {
        LlmGlueCore(::enabled, VbCollect::currentEventId, { l -> ShadowScorer(engine(), l) }, sink,
            hook = dev.vibeboard.shadow.DecoderShadow, offload = dev.vibeboard.shadow.DecoderShadow.executor,
            contextTransform = { text, whole -> dev.vibeboard.typing.Truecase.apply(text, whole, prefs?.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_LEARNED_CAPITALS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_LEARNED_CAPITALS) ?: false) }, // vibeboard: the model reads normally capitalized text
            modelReady = { engine().state == LlmEngine.State.Ready },
            modelLoading = { engine().loading },
            modelUnusable = { engine().state == LlmEngine.State.Unavailable },
            prefetcher = { c -> engine().prefetch(c) { info -> if (info != null) core.markWarm() } },
            busy = { engine().let { it.busyMs to it.busyTokens } },
            busyBy = { engine().let { it.busyMsByPurpose() to it.busyTokensByPurpose() } },
            sampleEvery = { (try { prefs?.getString(LlmGlueCore.PREF_SHADOW_SAMPLE_EVERY, null)?.toIntOrNull() } catch (_: Throwable) { null }) ?: LlmGlueCore.DEFAULT_SHADOW_SAMPLE_EVERY },
            lowScorer = { c, w, done -> lowScore(c, w, done) })
    }

    /** the right-context check's request at the engine's lowest priority (see [LlmEngine.scoreLow]) */
    private fun lowScore(context: String, words: List<String>, done: (DoubleArray?, Double) -> Unit) {
        engine().scoreLow(dev.vibeboard.llm.ScoreRequest(context.takeLast(ShadowScorer.MAX_CONTEXT_CHARS), words, 0L)) { o ->
            if (o is dev.vibeboard.llm.LlmOutcome.Done) {
                val r = o.value
                done(DoubleArray(words.size) { i -> r.score.words.getOrNull(i)?.logProb?.toDouble()?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY }, r.context.ms + r.score.ms)
            } else done(null, 0.0)
        }
    }
    /** tests: a core on a fake model */
    @Volatile private var testCore: LlmGlueCore? = null
    private val core: LlmGlueCore get() = testCore ?: realCore
    @JvmStatic fun setCoreForTest(c: LlmGlueCore?) { testCore = c }

    /** Whether the cascade may ask the model for the word being typed (see [LlmGlueCore.cascadeReady]). Any thread. */
    @JvmStatic fun cascadeReady(): Boolean = try { core.cascadeReady() } catch (_: Throwable) { false }
    /** why the cascade can or cannot ask the model now ([ModelWhy]); any thread */
    @JvmStatic fun modelWhy(): Int = try { core.cascadeWhy() } catch (_: Throwable) { ModelWhy.UNKNOWN }
    /** the model is installed and on: a wake or a prefetch would be accepted */
    @JvmStatic fun canWake(): Boolean = try { core.canWake() } catch (_: Throwable) { false }
    /** A field started or the keyboard was shown (from VbCollect): wakes an unloaded model and primes its context, off the main thread; see [LlmGlueCore.wake]. */
    @JvmStatic fun wake() { try { core.wake() } catch (_: Throwable) {}; try { dev.vibeboard.shadow.DualModel.wake() } catch (_: Throwable) {} }
    /** the model is installed and on but the engine does not use it (a failed load, a block, the load guard): the strip says so */
    @JvmStatic fun installedButUnused(): Boolean = try { app?.let { LlmRuntime.modelInstalled(it) && LlmPrefs.shadowEnabled(prefs ?: return false, true) && engine().let { e -> e.lastLoadDidNotFinish() || e.state == LlmEngine.State.Unavailable } } == true } catch (_: Throwable) { false }
    /** swipes: the model may be asked (on and loaded) */
    @JvmStatic fun swipeReady(): Boolean = try { core.swipeReady() } catch (_: Throwable) { false }
    /** swipes: the text before the cursor as the model reads it (nothing is composing at a swipe's start), null: unreadable. Main thread. */
    @JvmStatic fun swipeContext(source: TextSource): String? = try { core.readContext("", source, count = false) } catch (_: Throwable) { null }

    /** Whether a cascade request waits or runs (any thread). */
    @JvmStatic fun cascadeBusy(): Boolean = try { core.cascadeBusy() } catch (_: Throwable) { true }

    /** The text before [words] (the previous word, a space and the word just committed) as the model reads it; null if the text does not end with them. Main thread. */
    @JvmStatic fun prevContext(words: String, source: TextSource): String? = try { core.readContext(words, source, count = false) } catch (_: Throwable) { null }

    /** The right-context check's request (never blocks); see [LlmGlueCore.submitPrev]. */
    @JvmStatic fun submitPrev(context: String, words: List<String>, done: (DoubleArray?, Double) -> Unit) {
        try { core.submitPrev(context, words, done) } catch (_: Throwable) { try { done(null, 0.0) } catch (_: Throwable) {} }
    }

    /** The text before the composing word as the model reads it (main thread), null if not available. */
    @JvmStatic fun cascadeContext(typed: String, source: TextSource): String? { val c = Cpu.begin(); try { return core.readContext(typed, source) } catch (_: Throwable) { return null } finally { Cpu.end(Cpu.Stage.LLM_GLUE_DECISION, c) } }

    /** Evaluates the text before the word being typed ahead of the cascade's question (never blocks); see [LlmGlueCore.prefetch]. */
    @JvmStatic fun prefetchContext(context: String) { try { core.prefetch(context) } catch (_: Throwable) {} }

    /** Queues the cascade's request (never blocks, never runs the model here); see [LlmGlueCore.submitCascade]. */
    @JvmStatic fun submitCascade(context: String, words: List<String>, done: (DoubleArray?, Double) -> Unit) {
        val c = Cpu.begin()
        try { core.submitCascade(context, words, done) } catch (_: Throwable) { try { done(null, 0.0) } catch (_: Throwable) {} }
        Cpu.end(Cpu.Stage.LLM_GLUE_DECISION, c)
    }

    private fun engine(): LlmEngine {
        val a = app ?: throw IllegalStateException("not initialized")
        return LlmRuntime.get(a, prefs).engine.also { it.eventListener = engineEvents; it.decisionPreemptsTable = prefs?.getBoolean(PREF_DECISION_PREEMPTS_TABLE, true) != false }
    }

    /** whether a model is installed and loaded now (no load is started; the key-target shadow of model-mixed key targets counts only then) */
    @JvmStatic fun modelLoaded(): Boolean = try { val a = app; a != null && LlmRuntime.modelInstalled(a) && engine().state == LlmEngine.State.Ready } catch (_: Throwable) { false }

    /** Free of cost: no model, no switch or no collected event means no work at all. */
    private fun enabled(): Boolean {
        val a = app ?: return false
        return LlmRuntime.modelInstalled(a) && LlmPrefs.shadowEnabled(prefs ?: return false, true)
    }

    /** From LatinIME.onCreate. Stores the context only. */
    @JvmStatic fun init(context: Context) {
        try { app = context.applicationContext; prefs = context.applicationContext.prefs() } catch (_: Throwable) {}
        LlmRuntime.modelListener = modelEvents
        try { dev.vibeboard.shadow.DualModel.init(context, prefs) } catch (_: Throwable) {}
    }

    /** Next to VbCollect.onSuggestions, with its result. Keystroke path (any thread): remembers references only. */
    @JvmStatic fun onSuggestions(eventId: Long, words: SuggestedWords?, typed: String) {
        try {
            if (words == null || words.size == 0) core.onSuggestions(0L, typed) { emptyList() }
            else core.onSuggestions(eventId, typed) { List(minOf(words.size, LlmGlueCore.MAX_CANDIDATES)) { words.getWord(it) } }
        } catch (_: Throwable) {}
    }

    /** Before the word is committed; [source] reads the text before the cursor, from the connection's cache. */
    @JvmStatic fun onCommit(typed: String, source: TextSource) {
        try { core.onCommit(typed, source) } catch (_: Throwable) {}
    }

    /** Field start and end (from VbCollect): forgets the last word's candidate references. */
    @JvmStatic fun fieldChanged() {
        try { core.clearSeen(); dev.vibeboard.shadow.CascadeLive.reset(); dev.vibeboard.predict.DualPredict.reset() } catch (_: Throwable) {}
        // a model imported or deleted by another process (the settings) since this process looked: the same change as an import here
        try { app?.let { LlmRuntime.refreshIfFileChanged(it) } } catch (_: Throwable) {}
    }

    @JvmStatic fun onTrimMemory(level: Int) { try { LlmRuntime.onTrimMemory(level) } catch (_: Throwable) {} }
    @JvmStatic fun onLowMemory() { try { LlmRuntime.onLowMemory() } catch (_: Throwable) {} }

    /** From LatinIME.onDestroy: unloads the model and stops the worker thread (the next request starts a new one). */
    @JvmStatic fun shutdown() {
        try {
            core.reset()
            LlmRuntime.shutdownNoWait()   // never a join on the main thread
        } catch (_: Throwable) {}
    }
}

/**
 * Why the cascade could or could not ask the model for a word (also exported per decided word, the 14th number of the decoder row's cascade element,
 * schema 38). 0 = the model could be asked. Never reordered: the numbers are in exports.
 */
object ModelWhy {
    const val READY = 0
    /** no model installed, or the model switch is off */
    const val OFF = 1
    /** installed but not loaded (unloaded after idle, trimmed, or not woken yet) */
    const val NOT_LOADED = 2
    /** the model is loading */
    const val LOADING = 3
    /** loaded, but its context of this field is not warm yet (nothing evaluated since the field started or since a pause) */
    const val COLD = 4
    /** the engine gave up on the model (a failed load, a block after failures, the load guard) */
    const val UNUSABLE = 5
    /** not recorded (older builds, words the cascade was not in play for) */
    const val UNKNOWN = -1

    @JvmStatic fun text(why: Int): String = when (why) {
        READY -> "ready"
        OFF -> "model off or not installed"
        NOT_LOADED -> "model not loaded (unloaded while idle)"
        LOADING -> "model loading"
        COLD -> "model loaded, its context not ready yet"
        UNUSABLE -> "model not usable (a load failed or did not finish)"
        else -> "no model"
    }
}
