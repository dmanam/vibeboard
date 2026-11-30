// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.llm

import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What became of a request. Callbacks run on the engine's worker thread. */
sealed class LlmOutcome<out T> {
    class Done<T>(val value: T) : LlmOutcome<T>()
    /** a newer request replaced this one (or the model was unloaded while it ran) */
    object Superseded : LlmOutcome<Nothing>()
    /** no model has been set */
    object NoModel : LlmOutcome<Nothing>()
    /** the model or runtime is not usable right now; [reason] never contains user text */
    class Failed(val reason: String) : LlmOutcome<Nothing>()
}

class ScoreRequest(val textBeforeCursor: String, val candidates: List<String>, val eventId: Long = 0)

/**
 * What a model job is for, in the order the worker serves them (lower first; docs/engine-decoder.md, "model-time budget"):
 *  - [DECISION]: the current word's decision request (the cascade, live or measured in shadow). Never waits behind anything but a running decision or
 *    context evaluation; a running prediction is aborted for it (the user is typing: the prediction is out of date) and a running log-only job is
 *    aborted and put back at the head of its queue (it runs again later and is answered then).
 *  - [CONTEXT]: evaluating the text before the word that is being typed, so that its decision request finds it ready. Aborts nothing, is never aborted.
 *  - [PREDICT]: next-word predictions. A newer one aborts a running one; it puts a running log-only job back like a decision does.
 *  - [SHADOW]: log-only shadow scoring of committed words (nothing the user sees depends on it).
 *  - [LOW]: other log-only work (the right-context check of the previous word, [LlmEngine.scoreLow]): last and droppable. It runs only while the model is
 *    loaded (never loads it), and any other job, a context prefetch included, aborts it while it runs ("superseded"; it is not put back).
 * Every purpose keeps only the newest waiting job (a replaced one is answered "superseded").
 */
/** [LlmEngine] job blockers (what ran when a job was queued) */
const val BLOCKER_IDLE = -1
const val BLOCKER_CONTROL = -2

object Purpose {
    const val DECISION = 0
    const val CONTEXT = 1
    const val PREDICT = 2
    const val SHADOW = 3
    const val LOW = 4
    const val COUNT = 5
    /** names used in the timing log (llm_word_<name>) */
    val NAMES = listOf("decision", "context", "predict", "shadow", "low")
}
class ScoreResult(val eventId: Long, val context: ContextInfo, val score: ScoreInfo)
/** [msContext]: evaluating the text; [msTop]: reading the next tokens and gathering candidates; [msScore]: the whole-word scoring of [words] (aligned with [score].words). */
class PredictResult(val context: ContextInfo, val topTokens: List<TokenScore>, val words: List<String>, val score: ScoreInfo,
                    val msContext: Double, val msTop: Double, val msScore: Double)
class NextWordsResult(val context: ContextInfo, val words: List<WordScore>, val ms: Double)

/**
 * One worker thread owns the model. Requests are asynchronous with latest-wins cancellation: a new prediction
 * request replaces the one waiting and aborts the one running. The model loads lazily, unloads after
 * [Settings.idleUnloadMs] without use and on [onTrimMemory], and reloads on the next request. Everything that can
 * fail is contained: a failed load or a native error becomes [LlmOutcome.Failed], never an exception on the
 * caller's thread, and native code is never called with a model that is not loaded.
 */
class LlmEngine(
    private val backend: LlmBackend,
    private val libDir: String = "",
    private val settings: Settings = Settings(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** the worker thread's name ([ThreadCpu.NAME], or [ThreadCpu.NAME2] for the comparison model): its compute threads inherit it, which is how the CPU of each model is told apart */
    private val threadName: String = ThreadCpu.NAME,
) {
    data class Settings(
        val contextTokens: Int = 512,
        @Volatile var threads: Int = 4,
        /** one of [LlmStrategy]: how candidates are decoded */
        @Volatile var strategy: Int = LlmStrategy.DEFAULT,
        /** pool, priority, cpu confinement of the compute threads */
        @Volatile var thread: ThreadSetup = ThreadSetup(),
        var idleUnloadMs: Long = 10 * 60_000L,
        /** after a failed load, wait this long before trying again; also the longest block after repeated errors */
        val retryAfterFailureMs: Long = 5 * 60_000L,
        /**
         * [maxConsecutiveFailures] failed model calls in a row (a native error status or exception; a canceled call is not a failure) block the model
         * for [firstBlockMs], doubling with every further block that follows without a successful call in between, at most [retryAfterFailureMs]
         */
        val maxConsecutiveFailures: Int = 3,
        val firstBlockMs: Long = 30_000L,
        /** the app version: an unfinished-load count written by another version does not count */
        val appVersion: String = "",
        /** the memory the device has free now (ActivityManager), asked before every load; null: not known, no check ([ModelMemory]) */
        val memoryProbe: () -> ModelMemory.Probe? = { null },
    )

    enum class State { NoModel, Unloaded, Ready, Unavailable }

    /**
     * Model life cycle events, called on the worker thread: "llm_load" (ms to load), "llm_unload_<reason>", "llm_fail_<reason>" (a model call failed: context,
     * score, no_tokens, prefetch, exception; ms = the call's time), "llm_blocked" (ms = the length of the block that starts), "llm_refused_blocked" (a request
     * dropped during a block; ms = what is left of it) and "llm_gather_error" (a prediction's candidate gathering threw: not a model failure).
     */
    fun interface EngineListener { fun onEngineEvent(kind: String, ms: Float) }
    @Volatile var eventListener: EngineListener? = null
    /** a decision request stops a running key-target table job (put back, answered after it); false: it waits for it, the order before (a hidden preference, for measuring) */
    @Volatile @JvmField var decisionPreemptsTable = true

    /**
     * Keeps the next-token distribution of a word boundary: after [predict] has evaluated the text before the next word, it gets that text, the best
     * [boundaryTokens] word-start tokens of the same distribution (at least the prediction's own top k; best first) and their texts. Worker thread; must
     * be quick (it delays the prediction's scoring); what it throws is contained ("llm_boundary_tap_error"). Not called when the context evaluation
     * failed or was canceled; no other request calls it.
     */
    fun interface BoundaryTap {
        fun boundary(textBeforeCursor: String, tokens: List<TokenScore>, pieces: List<String>)
        /** just before [boundary] when [boundaryMarks] > 0: the best [boundaryMarks] tokens of the WHOLE distribution (punctuation included) and their texts */
        fun marks(textBeforeCursor: String, tokens: List<TokenScore>, pieces: List<String>) {}
    }
    @Volatile var boundaryTap: BoundaryTap? = null
    @Volatile var boundaryTokens: Int = 0
    @Volatile var boundaryMarks: Int = 0

    @Volatile var state: State = State.NoModel
        private set
    /** features of the CPU backend in use, "" until the first load */
    @Volatile var features: String = ""
        private set
    @Volatile var lastError: String = ""
        private set
    /**
     * The marker file `<model>.loading` is written before the model is loaded and removed when the load has returned (success or error). If it is
     * there when the next process starts to load, the last load did not finish (the process died inside the native loader, or the system killed it for
     * lack of memory): the model is not loaded again at once but after a back-off ([unfinishedBackoffMs], counted from the marker's time), and not at all
     * after two unfinished loads and the one automatic retry, until [retryAfterInterruption]. True from that moment, and for the screen: [lastLoadDidNotFinish].
     * The guard covers every model, the hash-verified known ones included: a known file can be killed for lack of memory as well as any other.
     */
    @Volatile var loadInterrupted = false
        private set
    @Volatile private var loadingNow = false
    /** true while a native load runs (the inspector and the screens say "loading") */
    val loading: Boolean get() = loadingNow
    /**
     * The guard is set: this process refused to load, or the marker shows two unfinished loads AND the one automatic retry ([autoRetried]) did not return
     * either. A marker with two unfinished loads and no retry yet is not reported: the next load by this process tries once more by itself.
     */
    fun lastLoadDidNotFinish(): Boolean = loadInterrupted || (!loadingNow && modelPath?.let { val m = File(it + LOAD_MARKER); unfinishedLoads(m) >= REFUSE_AFTER && autoRetried(m) } == true)

    /**
     * Milliseconds the next load still has to wait because the last one did not finish (the marker is there, the screen says so); 0: none. The wait grows with
     * the unfinished loads in a row ([unfinishedBackoffMs]) and counts from the marker's time, so that a process that dies in the load does not retry it at
     * every key press or at every restart of the keyboard.
     */
    fun loadWaitMs(): Long = if (loadingNow) 0L else modelPath?.let { loadWaitMs(File(it + LOAD_MARKER)) } ?: 0L

    private fun loadWaitMs(marker: File): Long {
        val n = unfinishedLoads(marker)
        if (n < 1) return 0L
        val now = nowMs()
        val last = try { marker.lastModified() } catch (_: Throwable) { 0L }
        if (last <= 0L) return 0L
        return (minOf(last, now) + unfinishedBackoffMs(n) - now).coerceAtLeast(0L)   // a marker from the future (the clock was set back) counts from now
    }

    /** the marker says that the one automatic retry was made (third line "auto"; same app version) */
    private fun autoRetried(marker: File): Boolean = try { val l = marker.readLines(); l.size >= 3 && l[1] == settings.appVersion && l[2] == "auto" } catch (_: Throwable) { false }
    /** this process makes the automatic retry (set by the first load attempt that finds the guard); the marker it writes carries "auto" */
    private var autoRetrying = false

    /** consecutive loads that started and never finished, from the marker file; 0 if there is none, or it was written by another app version */
    private fun unfinishedLoads(marker: File): Int = try {
        val lines = marker.readLines()
        if (lines.size >= 2 && lines[1] == settings.appVersion) lines[0].toIntOrNull() ?: 0 else 0
    } catch (_: Throwable) { 0 }

    private abstract class JobBase : Job { override var epoch = 0; override var queuedNs = 0L; override var blocker = BLOCKER_IDLE }
    private interface Job {
        /** the engine's [generation] when the job was queued: a job of an older generation was asked for a model that has been replaced */
        var epoch: Int
        /** [Purpose]: decides the order and who may abort whom */
        val purpose: Int get() = Purpose.SHADOW
        /** a key-target table request ([predictTable]): kept apart from the prefetches of its purpose (a prefetch never replaces it), first in its queue, and it may abort a running prediction (docs section 76) */
        val table: Boolean get() = false
        fun run(): Boolean          // false: the model must be considered broken
        fun drop(outcome: String)   // never ran: "superseded" or "stopped"
        /** when it was queued ([System.nanoTime]) and what ran then ([blockerOf]): the decision requests time their wait by what held them */
        var queuedNs: Long
        var blocker: Int
    }

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val controls = ArrayDeque<Runnable>()
    /** the jobs waiting, one queue per [Purpose] (index = purpose; see there for how many each keeps) */
    private val waiting = Array(Purpose.COUNT) { ArrayDeque<Job>() }
    /** the purpose of the running job, -1 when none runs or the running task is a control task */
    private var runningPurpose = -1
    /** the running job is a key-target table request (a newer one aborts it: only the newest word slot can use its answer) */
    private var runningTable = false
    private var runningRef: Job? = null
    /** a job of a higher priority aborted the running log-only job: if it stops because of that, it is put back instead of being answered */
    private var preempting = false
    /** set by the running job when it stopped because of [preempting] */
    private var yielded = false
    private var running = false
    private var stopped = false

    // worker-thread state
    @Volatile private var modelPath: String? = null
    /** the identity of the model at [modelPath] (see [setModel]), and the text it reads before the user's text; worker thread */
    private var modelIdentity: String? = null
    private var modelPriming: String? = null
    private val keyLock = Any()
    private var requestedKey: String? = null

    /** Changes (to a value no engine has had before) whenever [setModel] is given another model, also at the first model. Caches derived from a model carry the generation they were made for. */
    @Volatile var generation: Int = nextGeneration.incrementAndGet()
        private set

    /** Called on the thread of [setModel] when the model is replaced, removed or set for the first time; quick, never blocks. */
    fun interface ModelListener { fun onModelChanged(generation: Int) }
    @Volatile var modelListener: ModelListener? = null
    private var loaded = false
    private var backendReady = false
    private var blockedUntil = 0L
    private var markerChecked = false
    private var failures = 0
    /** blocks after repeated failures since the last successful call (the next block is twice as long) */
    private var blocks = 0
    /** why the running job failed ("" = no reason given) */
    private var jobFailure = ""
    private var lastUse = 0L

    private val thread = Thread({ try { backend.bindThread() } catch (_: Throwable) {}; loop() }, threadName).apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    // ---- public API ----

    /**
     * Use the model file at [path] (null: none). Replaces and unloads the current one. [identity] says which model the file is (see
     * [InstalledModel.identity]; null: the path is the identity): a different identity at the same path (a model imported over the old one, which
     * keeps its file name) is a different model, unloaded and loaded again like a different path. [priming]: the text the model reads before the user's
     * text (null or [ModelProfiles.DEFAULT_PRIMING]: the native default).
     *
     * When the model changes, [generation] changes at once (caller's thread) and [modelListener] is told, so that what was derived from the old model
     * is dropped; requests that were waiting for the old model are answered "superseded" when the worker switches.
     */
    fun setModel(path: String?, pinned: Boolean = false, identity: String? = null, priming: String? = null) {
        val key = if (path == null) null else path + "\u0001" + (identity ?: "")
        val changed = synchronized(keyLock) {
            if (key == requestedKey) false else { requestedKey = key; generation = nextGeneration.incrementAndGet(); true }
        }
        if (changed) try { modelListener?.onModelChanged(generation) } catch (_: Throwable) {}
        setModelOnWorker(path, pinned, identity ?: path, priming)
    }

    private fun setModelOnWorker(path: String?, pinned: Boolean, identity: String?, priming: String?) = control {
        // no model is exempt from the unfinished-load guard (a verified known file can be killed for lack of memory too); [pinned] is kept for the callers
        markerChecked = false; loadInterrupted = false; autoRetrying = false   // a model that was just imported is a new chance, whatever happened to the last one
        modelPriming = priming
        if (path != modelPath || identity != modelIdentity) {
            unloadModel("model_change")
            if (modelPath != null) emit("llm_model_change", 0f)   // a model replaced or removed (not the first one)
            dropWaiting()
            modelPath = path
            modelIdentity = identity
            blockedUntil = 0L
            failures = 0
            blocks = 0
        }
        state = if (path == null) State.NoModel else if (loaded) State.Ready else State.Unloaded
    }

    /** The user asks to try again after an interrupted load: the marker goes, the model loads on the next request. */
    fun retryAfterInterruption() {
        modelPath?.let { try { File(it + LOAD_MARKER).delete() } catch (_: Throwable) {} }   // at once, so that the screen is right when it looks again
        loadInterrupted = false
        control { retryOnWorker() }
    }

    private fun retryOnWorker() {
        modelPath?.let { try { File(it + LOAD_MARKER).delete() } catch (_: Throwable) {} }
        markerChecked = true; autoRetrying = false; blockedUntil = 0L; failures = 0; blocks = 0
        state = if (modelPath == null) State.NoModel else State.Unloaded
    }

    /** Loads the model now (otherwise it loads on the first request). [done] gets (success, message). */
    fun preload(done: (Boolean, String) -> Unit = { _, _ -> }) = control {
        val ok = ensureLoaded()
        try { done(ok, if (ok) "" else lastError) } catch (_: Throwable) {}
    }

    /** Unloads and loads again, for timing: [done] gets (milliseconds or null, error). Ignores a failure cool-down. */
    fun reload(done: (Double?, String) -> Unit) = control {
        unloadModel(null)
        blockedUntil = 0L
        val t0 = System.nanoTime()
        val ok = ensureLoaded()
        val ms = (System.nanoTime() - t0) / 1e6
        try { done(if (ok) ms else null, if (ok) "" else lastError) } catch (_: Throwable) {}
    }

    fun setThreads(n: Int) = control {
        settings.threads = n.coerceIn(1, 16)
        if (loaded) guarded { backend.setThreads(settings.threads) }
    }

    fun threads(): Int = settings.threads

    /** The idle unload (the setting on the Language model screen): milliseconds without use before the model is unloaded; 0 = never. Takes effect at once. */
    fun setIdleUnload(ms: Long) = control { settings.idleUnloadMs = ms.coerceAtLeast(0L) }

    fun idleUnloadMs(): Long = settings.idleUnloadMs

    fun setStrategy(strategy: Int) = control {
        settings.strategy = strategy
        if (loaded) guarded { backend.setStrategy(strategy) }
    }

    fun strategy(): Int = settings.strategy

    fun setThreadSetup(setup: ThreadSetup) = control {
        settings.thread = setup
        if (loaded) {
            guarded { backend.setWorkerPriority(setup.priority) }
            guarded { backend.configureThreads(setup, settings.threads) }
        }
    }

    fun threadSetup(): ThreadSetup = settings.thread

    fun unloadNow(reason: String = "trim") = control { unloadModel(reason) }

    /** For ComponentCallbacks2.onTrimMemory / onLowMemory: drop the model, it reloads lazily. */
    fun onTrimMemory() = unloadNow("trim")

    // ---- two models at once (the comparison model; see docs/engine-decoder.md, "Two models at once") ----

    /** Nothing runs or waits in this engine (no job, no control task): the CPU is free for the other model's lowest-priority work. */
    fun idleNow(): Boolean = lock.withLock { !running && controls.isEmpty() && waiting.all { it.isEmpty() } }

    /**
     * The other engine (the comparison model's), set on the live model's engine: a job queued here that is not a [Purpose.LOW] one aborts the other engine's running
     * lowest-priority call (it ends as superseded), so that the work of the live model never waits for, or shares the CPU with, the comparison.
     */
    @Volatile var peer: LlmEngine? = null

    /** Aborts the call that runs now if it is a [Purpose.LOW] one (it ends as superseded); any thread. */
    fun abortLow() { lock.withLock { if (running && runningPurpose == Purpose.LOW) backend.cancelSafely() } }

    /**
     * A score request at the lowest priority ([Purpose.LOW]; the right-context check of the previous word): it runs only when nothing else waits, and only while
     * the model is loaded (it never loads it: without a loaded model it is dropped at once); any other request or prefetch aborts it while it runs
     * ([LlmOutcome.Superseded]). A newer one replaces one that waits.
     */
    fun scoreLow(request: ScoreRequest, callback: (LlmOutcome<ScoreResult>) -> Unit) = score(request, Purpose.LOW, callback)

    /** Scores [request] as a log-only job ([Purpose.SHADOW]). */
    fun score(request: ScoreRequest, callback: (LlmOutcome<ScoreResult>) -> Unit) = score(request, Purpose.SHADOW, callback)

    /** Scores [request] as a job of [forPurpose] ([Purpose.SHADOW] by default: log-only; the cascade uses [Purpose.DECISION]). */
    fun score(request: ScoreRequest, forPurpose: Int = Purpose.SHADOW, callback: (LlmOutcome<ScoreResult>) -> Unit) = enqueue(object : JobBase() {
        override val purpose: Int get() = forPurpose
        override fun run(): Boolean {
            val ctx = backend.setContext(request.textBeforeCursor)
            if (ctx.status == LlmStatus.CANCELLED) { if (!yieldIfPreempted()) deliver(callback, LlmOutcome.Superseded); return true }
            if (ctx.status != LlmStatus.OK) return failJob(callback, "context", "context evaluation failed")
            val s = backend.scoreWords(request.candidates)
            if (s.status == LlmStatus.CANCELLED) { if (!yieldIfPreempted()) deliver(callback, LlmOutcome.Superseded); return true }
            if (s.status != LlmStatus.OK || s.words.size != request.candidates.size) return failJob(callback, "score", "scoring failed")
            account(ctx, s)
            deliver(callback, LlmOutcome.Done(ScoreResult(request.eventId, ctx, s)))
            return true
        }
        override fun drop(outcome: String) =
            deliver(callback, dropped(outcome))
    })

    /** The model's own best whole-word continuations of [textBeforeCursor] for the typed [prefix]. */
    fun nextWords(textBeforeCursor: String, prefix: String, k: Int, callback: (LlmOutcome<NextWordsResult>) -> Unit) =
        enqueue(object : JobBase() {
            override fun run(): Boolean {
                val ctx = backend.setContext(textBeforeCursor)
                if (ctx.status == LlmStatus.CANCELLED) { deliver(callback, LlmOutcome.Superseded); return true }
                if (ctx.status != LlmStatus.OK) return failJob(callback, "context", "context evaluation failed")
                val t0 = System.nanoTime()
                val words = backend.nextWords(k, prefix)
                deliver(callback, LlmOutcome.Done(NextWordsResult(ctx, words, (System.nanoTime() - t0) / 1e6)))
                return true
            }
            override fun drop(outcome: String) =
                deliver(callback, dropped(outcome))
        })


    /**
     * [nextWords] at the lowest priority ([Purpose.LOW]): the comparison of two models' next words (a sampled share of the predictions). Runs only when nothing else waits and the model is
     * loaded, is aborted by any other request ([LlmOutcome.Superseded]) and by the live model's work (see [peer], [startGate]).
     */
    fun nextWordsLow(textBeforeCursor: String, prefix: String, k: Int, callback: (LlmOutcome<NextWordsResult>) -> Unit) =
        enqueue(object : JobBase() {
            override val purpose: Int get() = Purpose.LOW
            override fun run(): Boolean {
                val ctx = backend.setContext(textBeforeCursor)
                if (ctx.status == LlmStatus.CANCELLED) { deliver(callback, LlmOutcome.Superseded); return true }
                if (ctx.status != LlmStatus.OK) return failJob(callback, "context", "context evaluation failed")
                val t0 = System.nanoTime()
                val words = backend.nextWords(k, prefix)
                deliver(callback, LlmOutcome.Done(NextWordsResult(ctx, words, (System.nanoTime() - t0) / 1e6)))
                return true
            }
            override fun drop(outcome: String) = deliver(callback, dropped(outcome))
        })
    /**
     * Next-word prediction in ONE worker job: the context (the text before the cursor, ending where the next word starts) is evaluated, the best [topK]
     * next word-start tokens are read, [gather] (runs on the worker, must be quick) turns them into the candidate words, and those are scored as whole words
     * in one batch. Latest wins like every request. [LlmOutcome.Done] with an empty word list when [gather] returned none.
     */
    fun predict(textBeforeCursor: String, topK: Int, gather: (List<TokenScore>) -> List<String>, callback: (LlmOutcome<PredictResult>) -> Unit) =
        predictAs(Purpose.PREDICT, textBeforeCursor, topK, gather, callback)

    /** The same at the lowest priority ([Purpose.LOW]: only when nothing else waits, never loads the model, any other request cancels it; the shadow comparisons). */
    fun predictLow(textBeforeCursor: String, topK: Int, gather: (List<TokenScore>) -> List<String>, callback: (LlmOutcome<PredictResult>) -> Unit) =
        predictAs(Purpose.LOW, textBeforeCursor, topK, gather, callback)

    /**
     * The model's reading of [textBeforeCursor] for the key targets' letter table (ModelKeyPriors, via [boundaryTap]), asked the moment a word slot begins: a job of
     * [Purpose.CONTEXT]. The next-word prediction of the suggestion strip comes only after the strip's delay and not at all when a letter is typed first; this request does
     * not wait for it, is not aborted by it (a prediction of the same text then finds the context ready), and needs no candidates.
     */
    fun predictTable(textBeforeCursor: String, callback: (LlmOutcome<PredictResult>) -> Unit = {}): Any =
        predictAs(Purpose.CONTEXT, textBeforeCursor, 1, { emptyList() }, callback, isTable = true)

    /**
     * The key-target table request [job] (what [predictTable] returned) is dropped when it waits (answered "superseded") and aborted when it runs: a speculative request
     * (docs section 82) whose word did not come out as asked. No other request is touched. True if it was waiting or running.
     */
    fun cancelTable(job: Any?): Boolean {
        var found = false
        val dropped = ArrayList<Job>(1)
        if (job == null) return false
        lock.withLock {
            val q = waiting[Purpose.CONTEXT]
            q.firstOrNull { it === job }?.let { q.remove(it); dropped.add(it); found = true }
            if (!found && running && runningTable && runningRef === job) { backend.cancelSafely(); found = true }
        }
        dropped.forEach { it.drop("superseded") }
        return found
    }

    private fun predictAs(forPurpose: Int, textBeforeCursor: String, topK: Int, gather: (List<TokenScore>) -> List<String>, callback: (LlmOutcome<PredictResult>) -> Unit, isTable: Boolean = false): Any =
        enqueueJob(object : JobBase() {
            override val purpose: Int get() = forPurpose
            override val table: Boolean get() = isTable
            override fun run(): Boolean {
                val t0 = System.nanoTime()
                val ctx = backend.setContext(textBeforeCursor)
                if (ctx.status == LlmStatus.CANCELLED) { if (!(isTable && yieldIfPreempted())) deliver(callback, LlmOutcome.Superseded); return true }
                if (ctx.status != LlmStatus.OK) return failJob(callback, "context", "context evaluation failed")
                val t1 = System.nanoTime()
                // the same distribution, read further when the key prior keeps it ([boundaryTap]): one partial sort, no extra decode
                val tap = boundaryTap
                val all = backend.topTokens(if (tap != null) maxOf(topK, boundaryTokens) else topK, true)
                val top = if (all.size > topK) all.subList(0, topK) else all
                if (top.isEmpty()) return failJob(callback, "no_tokens", "no next tokens")
                if (tap != null) try {
                    val nm = boundaryMarks
                    if (nm > 0) { val mk = backend.topTokens(nm, false); tap.marks(textBeforeCursor, mk, backend.tokenPieces(IntArray(mk.size) { mk[it].id })) }
                    tap.boundary(textBeforeCursor, all, backend.tokenPieces(IntArray(all.size) { all[it].id }))
                } catch (_: Throwable) { emit("llm_boundary_tap_error", 0f) }
                // the caller's code: if it throws, the request fails but the model did nothing wrong
                val words = try { gather(top) } catch (_: Throwable) { emit("llm_gather_error", 0f); deliver(callback, LlmOutcome.Failed("gathering failed")); return true }
                val t2 = System.nanoTime()
                val s = if (words.isEmpty()) ScoreInfo(LlmStatus.OK) else backend.scoreWords(words)
                if (s.status == LlmStatus.CANCELLED) { if (!(isTable && yieldIfPreempted())) deliver(callback, LlmOutcome.Superseded); return true }
                if (s.status != LlmStatus.OK || s.words.size != words.size) return failJob(callback, "score", "scoring failed")
                val t3 = System.nanoTime()
                account(ctx, s)
                deliver(callback, LlmOutcome.Done(PredictResult(ctx, top, words, s, (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6)))
                return true
            }
            override fun drop(outcome: String) = deliver(callback, dropped(outcome))
        })

    /**
     * Evaluates [textBeforeCursor] as the context now, so that a request that comes later for the same text finds it ready and only decodes its
     * candidates (the cascade asks at the end of the word, the context is the text before it). [Purpose.CONTEXT]: it waits only behind a decision
     * request, a newer prefetch replaces a waiting one, and a running prefetch is not canceled by a score request (that request needs the same
     * context and would evaluate it anyway). [done] (worker thread) gets the context info, null if it did not run.
     */
    fun prefetch(textBeforeCursor: String, done: (ContextInfo?) -> Unit = {}) = enqueue(object : JobBase() {
        override val purpose: Int get() = Purpose.CONTEXT
        override fun run(): Boolean {
            val ctx = backend.setContext(textBeforeCursor)
            if (ctx.status == LlmStatus.CANCELLED) { deliver(done, null); return true }
            if (ctx.status != LlmStatus.OK) { jobFailure = "prefetch"; deliver(done, null); return false }
            account(ctx, null)
            deliver(done, ctx)
            return true
        }
        override fun drop(outcome: String) = deliver(done, null)
    })

    /**
     * Energy proxy: milliseconds the worker spent in model jobs (scoring, prediction, prefetch; not loading) since the engine was made, and the
     * tokens they put through the model (context tokens evaluated + scoring rows). Any thread; the glue reads differences per committed word.
     */
    /** the battery account: (purpose, CPU ns of the model threads) after each job; the threads are those named vb-llm ([ThreadCpu]). Worker thread. */
    @Volatile var cpuListener: ((Int, Long) -> Unit)? = null
    /** the battery account of the thread settings, per model call: (purpose, wall ns, CPU ns of the model threads, threads in effect, poll level in effect); set with [cpuListener] */
    @Volatile var callListener: ((Int, Long, Long, Int, Int) -> Unit)? = null
    @Volatile var busyMs = 0.0
        private set
    @Volatile var busyTokens = 0L
        private set
    /** [busyMs] and [busyTokens] split by [Purpose] (index = purpose); written by the worker only, read by any thread (a copy, never torn by more than one job) */
    private val busyMsBy = DoubleArray(Purpose.COUNT)
    private val busyTokensBy = LongArray(Purpose.COUNT)
    @Volatile private var accountPurpose = Purpose.SHADOW
    fun busyMsByPurpose(): DoubleArray = busyMsBy.copyOf()
    fun busyTokensByPurpose(): LongArray = busyTokensBy.copyOf()
    /** called by the jobs on the worker thread */
    private fun account(ctx: ContextInfo?, score: ScoreInfo?) {
        val t = (ctx?.tokensEvaluated ?: 0) + (score?.rows?.takeIf { it > 0 } ?: score?.nodes ?: 0)
        busyTokens += t
        busyTokensBy[accountPurpose] += t.toLong()
    }

    /**
     * Runs [task] with exclusive access to a loaded backend on the worker thread (benchmarks). Waits behind and
     * cancels the running prediction. [done] gets null if the model could not be loaded or the task threw.
     */
    fun <T> exclusive(task: (LlmBackend) -> T, done: (T?) -> Unit) = control {
        val result = if (ensureLoaded()) guarded { task(backend) } else null
        lastUse = nowMs()
        try { done(result) } catch (_: Throwable) {}
    }

    fun shutdown(waitMs: Long = 5000) {
        lock.withLock {
            stopped = true
            if (running) backend.cancelSafely()
            wake.signalAll()
        }
        if (waitMs > 0) thread.join(waitMs)   // waitMs <= 0: never wait (the service's main thread calls it from onDestroy)
    }

    // ---- scheduling ----

    private fun control(task: () -> Unit) {
        lock.withLock {
            controls.add(Runnable(task))
            if (running) backend.cancelSafely()
            wake.signalAll()
        }
    }

    /**
     * Queues [job] by its [Purpose] (see there): the newest replaces a waiting one of the same purpose (LOW: the oldest beyond [LOW_MAX] goes), and a
     * running job is aborted when it is out of date (a newer prediction or shadow request of its own purpose) or when a decision, a prediction or a
     * shadow request arrives while a job of a lower priority from PREDICT down runs: a prediction then ends as superseded, a log-only job is put back.
     */
    /** [enqueue] returning the job (the handle of [cancelTable]) */
    private fun enqueueJob(job: Job): Job { enqueue(job); return job }

    private fun enqueue(job: Job) {
        val p = job.purpose
        job.epoch = generation
        job.queuedNs = System.nanoTime()
        val replaced = ArrayList<Job>(1)
        var refused = false
        var refusedWhy = "stopped"
        lock.withLock {
            if (stopped) refused = true
            else if (p == Purpose.LOW && !loaded) { refused = true; refusedWhy = "no model" }
            else {
                val q = waiting[p]
                if (p == Purpose.LOW) { q.addLast(job); while (q.size > LOW_MAX) replaced.add(q.removeFirst()) }
                else { q.firstOrNull { it.table == job.table }?.let { q.remove(it); replaced.add(it) }; if (job.table) q.addFirst(job) else q.addLast(job) }
                val r = runningPurpose
                job.blocker = if (!running) BLOCKER_IDLE else if (r < 0) BLOCKER_CONTROL else r * 2 + (if (runningTable) 1 else 0)
                if (running && r >= 0) {
                    if (r == p && (p == Purpose.PREDICT || p == Purpose.SHADOW || (job.table && runningTable))) backend.cancelSafely()
                    // the decision of the word being typed never waits for the next word's key-target table (a speculation at the touch-down of Space, or the table at a word start): the table
                    // job stops and is put back at the head of its queue, so it runs right after the decision and is answered then
                    else if (p == Purpose.DECISION && r == Purpose.CONTEXT && runningTable && decisionPreemptsTable) { preempting = true; backend.cancelSafely() }
                    else if (p < r && r >= Purpose.PREDICT && (p != Purpose.CONTEXT || r == Purpose.LOW || job.table)) {
                        if (r == Purpose.SHADOW) preempting = true   // put back; a prediction or a LOW job ends as superseded
                        backend.cancelSafely()
                    }
                }
                wake.signalAll()
            }
        }
        if (p < Purpose.LOW) try { peer?.abortLow() } catch (_: Throwable) {}
        if (refused) job.drop(refusedWhy)
        replaced.forEach { it.drop("superseded") }
    }

    /** The running job saw a cancellation: true if it came from a job of a higher priority and the job must stop without answering (it is put back). */
    private fun yieldIfPreempted(): Boolean = lock.withLock { if (preempting) { yielded = true; true } else false }

    /** the next job to run, highest priority first (under the lock) */
    private fun nextWaiting(): Job? {
        for (p in 0 until Purpose.COUNT) {
            if (p == Purpose.LOW && !loaded) continue   // LOW never loads the model
            waiting[p].pollFirst()?.let { return it }
        }
        return null
    }

    private fun dropped(why: String): LlmOutcome<Nothing> = when (why) {
        "superseded" -> LlmOutcome.Superseded
        "no model" -> LlmOutcome.NoModel
        else -> LlmOutcome.Failed(why)
    }

    /** a job's model call failed (an error status, not a cancellation): [code] names it in the timing log ("llm_fail_<code>") */
    private fun <T> failJob(callback: (LlmOutcome<T>) -> Unit, code: String, message: String): Boolean {
        jobFailure = code
        deliver(callback, LlmOutcome.Failed(message))
        return false
    }

    /** A listener that throws must neither kill the worker nor count as a model failure. */
    private fun <T> deliver(callback: (T) -> Unit, value: T) { try { callback(value) } catch (_: Throwable) {} }

    /**
     * Aborts the running call. Never while the model is loading: the load evaluates the priming text with the same cancel flag, and a request that arrives meanwhile (the next word, a
     * prediction, a control task) would make the load fail with "priming evaluation failed" and keep the model unavailable for [Settings.retryAfterFailureMs].
     */
    private fun LlmBackend.cancelSafely() { if (loadingNow) return; try { cancel() } catch (_: Throwable) {} }

    private fun loop() {
        while (true) {
            var task: Runnable? = null
            var job: Job? = null
            var idleUnload = false
            lock.withLock {
                while (true) {
                    if (stopped) return@withLock
                    task = controls.poll()
                    if (task != null) { running = true; break }
                    val next = nextWaiting()
                    if (next != null) { job = next; running = true; runningPurpose = next.purpose; runningTable = next.table; runningRef = next; break }
                    if (loaded) {
                        val idle = settings.idleUnloadMs
                        if (idle <= 0L) wake.await()   // never unload by idle (the setting): the loaded model stays; the worker sleeps until a request comes
                        else {
                            val remaining = lastUse + idle - nowMs()
                            if (remaining <= 0) { idleUnload = true; running = true; break }
                            wake.awaitNanos(remaining.coerceAtMost(60_000L) * 1_000_000L)
                        }
                    } else wake.await()
                }
                if (running) { preempting = false; yielded = false; guarded { backend.clearCancel() } }   // under the lock: a cancel() for this job cannot be lost
            }
            if (stopped) break
            try {
                when {
                    task != null -> task!!.run()
                    job != null -> runJob(job!!)
                    idleUnload -> unloadModel("idle")
                }
            } catch (_: Throwable) {
                // a callback threw: the engine must survive it
            } finally {
                lock.withLock { running = false; runningPurpose = -1; runningTable = false; runningRef = null; preempting = false; yielded = false }
            }
        }
        unloadModel("shutdown")
        loaded = false
        val left = lock.withLock { val l = ArrayList<Job>(); for (q in waiting) { l.addAll(q); q.clear() }; l }
        left.forEach { it.drop("stopped") }
    }

    // ---- worker-thread helpers ----

    /**
     * Asked on the worker just before a [Purpose.LOW] job starts (the comparison model's engine; null: no gate): false drops the job ("busy"; the comparison model skips
     * its turn while the live model has work). It may wait a few milliseconds for the live model to finish what it has just answered.
     */
    @Volatile var startGate: (() -> Boolean)? = null

    private fun runJob(job: Job) {
        if (job.purpose == Purpose.LOW && startGate != null && !(try { startGate!!.invoke() } catch (_: Throwable) { true })) { emit("llm_low_skipped_busy", 0f); job.drop("busy"); return }
        if (modelPath == null) {
            state = State.NoModel
            job.drop("no model")
            return
        }
        if (!ensureLoaded()) {
            val left = blockedUntil - nowMs()
            if (left > 0 && !loadInterrupted) emit("llm_refused_blocked", left.toFloat())
            job.drop(lastError.ifEmpty { "model unavailable" })
            return
        }
        val t0 = System.nanoTime()
        val cpuL = cpuListener
        val cpu0 = if (cpuL != null) ThreadCpu.modelNanos(threadName) else 0L
        if (job.purpose == Purpose.DECISION && job.queuedNs != 0L) emit("llm_decision_wait_" + blockerName(job.blocker), (System.nanoTime() - job.queuedNs) / 1e6f)
        jobFailure = ""
        accountPurpose = job.purpose
        val ok = try { job.run() } catch (t: Throwable) { lastError = "native error"; jobFailure = "exception"; false }
        val wallNs = System.nanoTime() - t0
        val ms = wallNs / 1e6
        busyMs += ms
        busyMsBy[job.purpose] += ms
        if (cpuL != null) {
            val d = ThreadCpu.modelNanos(threadName) - cpu0
            if (d > 0) try { cpuL(job.purpose, d) } catch (_: Throwable) {}
            val callL = callListener
            if (callL != null) try { callL(job.purpose, wallNs, d.coerceAtLeast(0L), settings.threads, settings.thread.poll) } catch (_: Throwable) {}
        }
        lastUse = nowMs()
        // aborted for a job of a higher priority: back to the head of its queue (unless a newer job of its kind replaced it meanwhile), answered when it has run
        var putBack = false
        var lost = false
        lock.withLock {
            if (yielded) {
                yielded = false; preempting = false
                val q = waiting[job.purpose]
                if (q.isEmpty() || (job.table && q.none { it.table })) { q.addFirst(job); putBack = true } else lost = true
            }
        }
        if (putBack || lost) emit("llm_preempted_" + Purpose.NAMES[job.purpose], ms.toFloat())
        if (lost) job.drop("superseded")
        if (ok) { failures = 0; blocks = 0 }
        else {
            emit("llm_fail_" + jobFailure.ifEmpty { "other" }, ms.toFloat())
            if (++failures >= settings.maxConsecutiveFailures) {
                // something is wrong with this model or runtime: stop using it for a while, longer each time it happens again without a success between
                unloadModel("failure")
                val block = blockLengthMs(blocks)
                blocks++
                blockedUntil = nowMs() + block
                failures = 0
                state = State.Unavailable
                emit("llm_blocked", block.toFloat())
            }
        }
    }

    /** the block after repeated failures: [Settings.firstBlockMs] doubled [previous] times, at most [Settings.retryAfterFailureMs] */
    internal fun blockLengthMs(previous: Int): Long {
        var b = settings.firstBlockMs.coerceAtLeast(1L)
        repeat(previous.coerceAtMost(20)) { b *= 2 }
        return b.coerceAtMost(settings.retryAfterFailureMs)
    }

    /** the wait after [unfinished] loads in a row that never finished: [BACKOFF_FIRST_MS], doubling, at most [BACKOFF_MAX_MS] */
    internal fun unfinishedBackoffMs(unfinished: Int): Long {
        var b = BACKOFF_FIRST_MS
        repeat((unfinished - 1).coerceIn(0, 20)) { b *= 2 }
        return b.coerceAtMost(BACKOFF_MAX_MS)
    }

    /** what the memory rule says about the file at [path] now; null: no probe, or the probe failed (no objection) */
    private fun memoryVerdict(path: String): ModelMemory.Verdict? = try {
        settings.memoryProbe()?.let { ModelMemory.decide(File(path).length(), it) }
    } catch (_: Throwable) { null }

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        val path = modelPath ?: return false
        val marker = File(path + LOAD_MARKER)
        if (!markerChecked) {
            markerChecked = true
            val n = unfinishedLoads(marker)
            if (n >= 1) emit("llm_load_unfinished", n.toFloat())   // a leftover marker: the process died inside a load (counted per start that finds it)
            if (n >= REFUSE_AFTER) {
                if (autoRetried(marker)) { loadInterrupted = true; emit("llm_load_refused", n.toFloat()) }   // the retry did not return either: give up until the user retries
                else { autoRetrying = true; emit("llm_load_auto_retry", n.toFloat()) }                      // one automatic retry at this start
            }
            val wait = loadWaitMs(marker)
            if (wait > 0L) { blockedUntil = maxOf(blockedUntil, nowMs() + wait); emit("llm_load_backoff", wait.toFloat()) }   // not at every key press, not at every restart
        }
        if (loadInterrupted) { lastError = "the last load of the model did not finish"; state = State.Unavailable; return false }
        if (nowMs() < blockedUntil) return false
        if (!File(path).isFile) return fail("model file missing")
        // the file against the memory the device has free now: a load that does not fit is killed by the system, at every try. Not tried; asked again after [MEMORY_RETRY_MS]
        memoryVerdict(path)?.let { v ->
            if (v == ModelMemory.Verdict.REFUSE) {
                blockedUntil = nowMs() + MEMORY_RETRY_MS
                lastError = "not enough free memory to load the model"; state = State.Unavailable; emit("llm_load_no_memory", 0f)
                return false
            }
        }
        if (!backendReady) {
            val f = guarded { backend.init(libDir) } ?: ""
            if (f.isEmpty()) return fail("no usable CPU backend on this device")
            features = f
            backendReady = true
        }
        // the threads the model creates inherit the priority of this one
        guarded { backend.setWorkerPriority(settings.thread.priority) }
        val t0 = System.nanoTime()
        loadingNow = true
        guarded { backend.clearCancel() }   // a cancel that came before the load started belongs to the request that is being replaced
        // the marker counts the loads in a row that never finished (it stays until a load returns; this load is one more), for every model, known or not
        try { marker.writeText((unfinishedLoads(marker) + 1).toString() + "\n" + settings.appVersion + "\n" + (if (autoRetrying || autoRetried(marker)) "auto\n" else "")) } catch (_: Throwable) {}
        // the priming text of the model's profile goes in inside the same window (nothing may cancel it); the default text is the native one, nothing to do
        val err = try {
            (guarded { backend.load(path, settings.contextTokens, settings.threads) } ?: "native error").ifEmpty {
                val p = modelPriming?.takeIf { it != ModelProfiles.DEFAULT_PRIMING }
                if (p == null) "" else (guarded { backend.setPriming(p) } ?: "native error").also { if (it.isNotEmpty()) guarded { backend.unload() } }
            }
        } finally {
            try { marker.delete() } catch (_: Throwable) {}
            loadingNow = false
        }
        if (err.isNotEmpty()) return fail(err.take(200))
        emit("llm_load", (System.nanoTime() - t0) / 1e6f)
        guarded { backend.setStrategy(settings.strategy) }
        if (settings.thread.affinity || settings.thread.singleThreads > 0 || settings.thread.poll != ThreadSetup.POLL_WAIT || !settings.thread.pool)
            guarded { backend.configureThreads(settings.thread, settings.threads) }
        loaded = true; ThreadCpu.forget()
        lastUse = nowMs()
        lastError = ""
        state = State.Ready
        return true
    }

    /** Answers every waiting request "superseded": they were asked for the model that has just been replaced. Worker thread. */
    private fun dropWaiting() {
        val left = lock.withLock {
            val l = ArrayList<Job>(); val g = generation
            for (q in waiting) { val it = q.iterator(); while (it.hasNext()) { val j = it.next(); if (j.epoch != g) { l.add(j); it.remove() } } }   // requests made after setModel are for the new model
            l
        }
        left.forEach { it.drop("superseded") }
    }

    private fun fail(message: String): Boolean {
        lastError = message
        blockedUntil = nowMs() + settings.retryAfterFailureMs
        state = State.Unavailable
        return false
    }

    /** [reason] (idle, trim, shutdown, failure, model_change) is reported as "llm_unload_<reason>"; null: not reported. */
    private fun unloadModel(reason: String?) {
        if (loaded) {
            val t0 = System.nanoTime()
            guarded { backend.unload() }
            if (reason != null) emit("llm_unload_$reason", (System.nanoTime() - t0) / 1e6f)
        }
        loaded = false
        if (state == State.Ready) state = State.Unloaded
    }

    /** the name of a decision's blocker in the timing log: idle (nothing ran), control (a load, an unload, a model task), or the purpose of the running job ("table": a key-target table) */
    private fun blockerName(b: Int): String = when (b) { BLOCKER_IDLE -> "idle"; BLOCKER_CONTROL -> "control"; Purpose.CONTEXT * 2 + 1 -> "table"; else -> Purpose.NAMES.getOrElse(b / 2) { "other" } }

    private fun emit(kind: String, ms: Float) {
        try { eventListener?.onEngineEvent(kind, ms) } catch (_: Throwable) {}
    }

    private inline fun <T> guarded(block: () -> T): T? = try { block() } catch (t: Throwable) { lastError = "native error"; null }

    companion object {
        /** appended to the model path: the file that says a load is (or was, if the process died) in progress */
        /** one counter for all engines: a generation is never seen twice, even by an engine made after another was shut down */
        private val nextGeneration = java.util.concurrent.atomic.AtomicInteger()

        const val LOAD_MARKER = ".loading"
        /** the wait before the load that follows an unfinished one, doubling with every unfinished load in a row (the marker's count), at most [BACKOFF_MAX_MS] */
        const val BACKOFF_FIRST_MS = 60_000L
        const val BACKOFF_MAX_MS = 30 * 60_000L
        /** a load refused for lack of free memory is asked again after this long */
        const val MEMORY_RETRY_MS = 5 * 60_000L
        /** an unknown model is refused when this many loads in a row have started and not finished */
        const val REFUSE_AFTER = 2
        /** log-only jobs of [Purpose.LOW] that may wait; beyond that the oldest is dropped */
        const val LOW_MAX = 1
    }
}
