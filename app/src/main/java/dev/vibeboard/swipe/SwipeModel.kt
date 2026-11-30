// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.swipe

import dev.vibeboard.collect.Keep
import dev.vibeboard.collect.Timing
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.swipe.SwipeCandidate
import dev.vibeboard.engine.swipe.SwipeMix
import dev.vibeboard.glue.LlmGlue
import dev.vibeboard.glue.TextSource
import dev.vibeboard.shadow.AdaptiveWait
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The on-device model re-ranks a swipe's best candidates before the word is committed (docs/engine-swipe.md, "The model re-ranks swipes").
 *
 *  1. [swipeStarted] (main thread, the finger starts a word swipe): reads the text before the cursor as the model reads it and asks the model to evaluate
 *     it now, at its lowest priority, while the finger is still moving (a swipe takes several hundred ms), so that the question at finger-up only has to
 *     decode the candidates.
 *  2. [rerank] (InputLogicHandler's thread, the finished swipe was decoded): the decoder's best [SwipeMix.CANDIDATES] go to the model through the tapped
 *     words' request ([LlmGlue.submitCascade], first priority). The commit waits for the answer as long as [answerTimes] plans from this device's
 *     recent swipe answers (not at all when it cannot plausibly come in time, never longer than [WAIT_MS]); an answer within the wait orders the words
 *     by the mixture ([SwipeMix], the installed model's swipe weights), otherwise the decoder's order stands and the late answer changes nothing on the
 *     screen. No word is ever replaced after it was committed.
 * The waiting happens on InputLogicHandler's thread, never on the main thread. Privacy: the model reads only what the tapped words' requests read; in a
 * private field the answer is used the same way but nothing is kept (no timing entries, and the answer times teach the wait nothing), see [Keep].
 */
object SwipeModel {
    /** the longest the commit of a swipe waits for the model's answer after the decode (ms) */
    const val WAIT_MS = 60L

    /** this device's recent answer times to swipe requests (asked at finger-up, so the request is always new: age 0) */
    @JvmField val answerTimes = AdaptiveWait()

    /** the context read at the start of the current swipe, null: none (model off or not loaded, unreadable text) */
    @Volatile private var context: String? = null

    /** tests: the model's answer for the next request (scores per word, null: no answer) instead of the glue; and whether the model counts as ready */
    @Volatile @JvmField var answerForTest: ((String, List<String>) -> DoubleArray?)? = null
    /** tests: the test answer arrives this many ms after the request, on another thread (0: at once) */
    @Volatile @JvmField var answerDelayMsForTest = 0L

    /**
     * The emulator check's hook: the system property `debug.vibeboard.swipe_model_wait_ms` (adb shell setprop; nobody sets it on a phone) makes every
     * swipe wait up to that long for the model, whatever the wait plan says, so that a slow emulator's answers count as in time. Read at each swipe start.
     */
    const val FORCED_WAIT_PROP = "debug.vibeboard.swipe_model_wait_ms"
    @Volatile private var forcedWaitMs = 0L
    private fun readForcedWait(): Long = try {
        (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, FORCED_WAIT_PROP) as? String)?.toLongOrNull() ?: 0L
    } catch (_: Throwable) { 0L }
    @Volatile @JvmField var readyForTest: Boolean? = null
    /** tests: what the last [rerank] did (one of the timing names below) */
    @Volatile @JvmField var lastOutcomeForTest: String? = null

    /** What the model did for the last swipe ([SwipeLog]): [status] one of SwipeLog.MODEL_*, the wait in ms, the scores of the first candidates in time (else null). */
    class Info(val status: Int, val waitMs: Float, val scores: DoubleArray?)
    /** set by [rerank] on its thread before it returns; read right after by the same thread */
    @Volatile @JvmStatic var lastInfo: Info? = null; private set

    // timing entries (numbers only)
    const val T_USED = "swipe_model_used"          // ms = the wait (0: the answer was there), n = 1 if it changed the first word
    const val T_TIMEOUT = "swipe_model_timeout"    // ms = the wait
    const val T_SKIPPED = "swipe_model_skipped"    // the wait plan expected the answer too late: no wait
    const val T_NONE = "swipe_model_none"          // no model, no context or no answer
    const val T_MODEL = "swipe_model"              // ms = the model's own time, n = candidates
    const val T_LATE = "swipe_model_late"          // ms = how long after the commit a late answer came

    private fun ready(): Boolean = readyForTest ?: LlmGlue.swipeReady()

    /** Main thread, a word swipe starts: the context of the word, evaluated by the model while the finger moves. */
    @JvmStatic fun swipeStarted(source: TextSource) {
        context = null
        forcedWaitMs = readForcedWait()
        if (!ready()) return
        val c = (if (answerForTest != null) source.textBeforeCursor(200)?.toString() else try { LlmGlue.swipeContext(source) } catch (_: Throwable) { null }) ?: return
        context = c
        if (answerForTest == null) try { LlmGlue.prefetchContext(c) } catch (_: Throwable) {}
    }

    private class Ask(val keepTicket: Int) {
        @Volatile var scores: DoubleArray? = null
        @Volatile var modelMs = 0.0
        @Volatile var committedAt = 0L
        val latch = CountDownLatch(1)
        val askedAt = System.nanoTime()
    }

    /**
     * InputLogicHandler's thread: [cands] (the decoder's order, best first) re-ranked by the model if its answer comes in time, else [cands] unchanged.
     * [collecting]: timing entries may be kept for this swipe (VbCollect.collecting at the decode).
     */
    @JvmStatic fun rerank(cands: List<SwipeCandidate>, collecting: Boolean): List<SwipeCandidate> {
        val ctx = context
        context = null
        if (cands.size < 2 || ctx == null || !ready()) { lastInfo = Info(SwipeLog.MODEL_NONE, 0f, null); outcome(T_NONE, 0f, 0, collecting); return cands }
        val set = cands.take(SwipeMix.CANDIDATES)
        val words = set.map { it.word }
        val ask = Ask(Keep.ticket())
        val test = answerForTest
        val delay = answerDelayMsForTest
        if (test != null && delay <= 0L) answered(ask, test(ctx, words), 1.0, collecting, words.size)
        else if (test != null) Thread { Thread.sleep(delay); answered(ask, test(ctx, words), delay.toDouble(), collecting, words.size) }.start()
        else LlmGlue.submitCascade(ctx, words) { scores, ms -> answered(ask, scores, ms, collecting, words.size) }
        val forced = forcedWaitMs
        val plan = if (forced > 0L) AdaptiveWait.Plan(AdaptiveWait.Kind.WAIT, forced, 0, 0) else answerTimes.plan(0f, WAIT_MS)
        var waited = 0f
        if (ask.latch.count > 0L) {
            if (plan.waitMs <= 0L) { ask.committedAt = System.nanoTime(); lastInfo = Info(SwipeLog.MODEL_SKIPPED, 0f, null); outcome(T_SKIPPED, 0f, 0, collecting); return cands }
            val t0 = System.nanoTime()
            val ok = try { ask.latch.await(plan.waitMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { false }
            waited = (System.nanoTime() - t0) / 1e6f
            if (!ok) { ask.committedAt = System.nanoTime(); lastInfo = Info(SwipeLog.MODEL_TIMEOUT, waited, null); outcome(T_TIMEOUT, waited, 0, collecting); return cands }
        }
        val sc = ask.scores
        // the learned weights (switch vb_learned_weights) once they moved, else the model's own
        val w = weights() ?: defaults()
        val out = if (sc == null) null else SwipeMix.rerank(set, sc, w[1], w[3], w[2])
        if (out == null) { lastInfo = Info(SwipeLog.MODEL_NONE, waited, null); outcome(T_NONE, waited, 0, collecting); return cands }
        lastInfo = Info(if (out[0] !== set[0]) SwipeLog.MODEL_CHANGED else SwipeLog.MODEL_KEPT, waited, sc?.clone())
        outcome(T_USED, waited, if (out[0] !== set[0]) 1 else 0, collecting)
        return out + cands.drop(set.size)
    }

    private fun answered(ask: Ask, scores: DoubleArray?, ms: Double, collecting: Boolean, n: Int) {
        ask.scores = scores; ask.modelMs = ms
        ask.latch.countDown()
        if (!Keep.allowed(ask.keepTicket)) return                 // a private field's swipe teaches nothing and leaves nothing
        val tookMs = (System.nanoTime() - ask.askedAt) / 1e6f
        if (scores != null) answerTimes.answered(tookMs) else answerTimes.noAnswer(tookMs)
        if (!collecting) return
        if (scores != null) Timing.record(T_MODEL, ms.toFloat(), n)
        val c = ask.committedAt
        if (scores != null && c != 0L) Timing.record(T_LATE, (System.nanoTime() - c) / 1e6f, 1)
    }

    private fun outcome(name: String, ms: Float, n: Int, collecting: Boolean) {
        lastOutcomeForTest = name
        if (collecting && Keep.allowed()) Timing.record(name, ms, if (name == T_USED) n else 1)
    }

    /** the mixture's default weights with the active model: shape 1, n-gram, the user's own words, model */
    fun defaults(): DoubleArray = doubleArrayOf(1.0, profileNgram(), SwipeMix.USER_WEIGHT, profileModel())
    /** the active model as the learner knows it */
    fun learnerKey(): Int = try { dev.vibeboard.collect.VbLearner.keyOf(dev.vibeboard.llm.ModelProfiles.active) } catch (_: Throwable) { 1 }
    private fun weights(): DoubleArray? = try { dev.vibeboard.collect.VbLearner.liveSwipe(learnerKey(), defaults()) } catch (_: Throwable) { null }

    private fun profileNgram(): Double = try { dev.vibeboard.llm.ModelProfiles.active.swipeNgramWeight } catch (_: Throwable) { SwipeMix.NGRAM_WEIGHT }
    private fun profileModel(): Double = try { dev.vibeboard.llm.ModelProfiles.active.swipeModelWeight } catch (_: Throwable) { SwipeMix.MODEL_WEIGHT }

    fun reset() { context = null; answerTimes.reset(); answerForTest = null; answerDelayMsForTest = 0L; readyForTest = null; lastOutcomeForTest = null; forcedWaitMs = 0L; lastInfo = null }
}
