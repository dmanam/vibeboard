// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.llm

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The model-time budget: the order in which the worker serves jobs of each [Purpose], who aborts whom, and that nothing out of date is ever answered as Done. */
class EnginePriorityTest {
    private lateinit var model: File
    private val engines = ArrayList<LlmEngine>()

    @BeforeTest fun setUp() { model = File.createTempFile("vb-llm", ".gguf").apply { writeText("GGUF") } }
    @AfterTest fun tearDown() { engines.forEach { it.shutdown() }; model.delete() }

    /** an engine with the model loaded; each model step of the fake takes [stepMs] */
    private fun engine(b: FakeBackend): LlmEngine {
        b.topTokenList = listOf(TokenScore(1, -1f))   // a prediction has next tokens to gather from
        val e = LlmEngine(b, "", LlmEngine.Settings()).also { engines += it }
        e.setModel(model.path)
        val l = CountDownLatch(1)
        e.score(ScoreRequest("warm up ", listOf("a"))) { l.countDown() }
        assertTrue(l.await(5, TimeUnit.SECONDS), "the model loads")
        return e
    }

    private class Log {
        val order: MutableList<String> = Collections.synchronizedList(ArrayList())
        val outcomes: MutableMap<String, LlmOutcome<*>> = Collections.synchronizedMap(HashMap())
        val latch = CountDownLatch(64)
        fun cb(name: String): (LlmOutcome<*>) -> Unit = { o -> outcomes[name] = o; if (o is LlmOutcome.Done<*>) order += name; latch.countDown() }
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!cond()) { assertTrue(System.currentTimeMillis() < end, "timed out: $what"); Thread.sleep(2) }
    }

    private fun waitDone(log: Log, vararg names: String) = waitFor("outcomes of ${names.toList()}") { names.all { it in log.outcomes } }

    @Test fun aDecisionRequestOvertakesQueuedShadowWorkAndAPrediction() {
        val b = FakeBackend(stepDelayMs = 40)
        val e = engine(b)
        val log = Log()
        // a decision runs (never aborted); behind it wait a shadow scoring, a prediction and then a second decision
        e.score(ScoreRequest("d0 ", listOf("x")), Purpose.DECISION, log.cb("d0"))
        waitFor("d0 runs") { "d0 " in b.contexts }
        e.score(ScoreRequest("shadow ", listOf("x")), Purpose.SHADOW, log.cb("shadow"))
        e.predict("pred ", 5, { listOf("y") }, log.cb("pred"))
        e.score(ScoreRequest("d1 ", listOf("x")), Purpose.DECISION, log.cb("d1"))
        waitDone(log, "d0", "shadow", "pred", "d1")
        assertEquals(listOf("d0", "d1", "pred", "shadow"), log.order.toList(), "decision first, prediction second, shadow last")
        assertTrue(log.outcomes.values.all { it is LlmOutcome.Done<*> })
    }

    @Test fun aRunningShadowScoringIsAbortedForADecisionAndRunsAgainAfterIt() {
        val b = FakeBackend(stepDelayMs = 60)
        val e = engine(b)
        val events = Collections.synchronizedList(ArrayList<String>())
        e.eventListener = LlmEngine.EngineListener { kind, _ -> events += kind }
        val log = Log()
        e.score(ScoreRequest("shadow ", listOf("x")), Purpose.SHADOW, log.cb("shadow"))
        waitFor("the shadow scoring runs") { "shadow " in b.contexts }
        e.score(ScoreRequest("decision ", listOf("x")), Purpose.DECISION, log.cb("decision"))
        waitDone(log, "shadow", "decision")
        assertEquals(listOf("decision", "shadow"), log.order.toList(), "the decision does not wait for the running shadow scoring")
        assertIs<LlmOutcome.Done<*>>(log.outcomes["shadow"], "the shadow scoring is put back, not lost")
        assertEquals(listOf("shadow ", "decision ", "shadow "), b.contexts.filter { it != "warm up " }, "it ran again after the decision")
        assertTrue("llm_preempted_shadow" in events)
    }

    @Test fun aDecisionAbortsARunningPredictionWhichIsNeverAnsweredAsDone() {
        val b = FakeBackend(stepDelayMs = 60)
        val e = engine(b)
        val log = Log()
        e.predict("pred ", 5, { listOf("y") }, log.cb("pred"))
        waitFor("the prediction runs") { "pred " in b.contexts }
        e.score(ScoreRequest("decision ", listOf("x")), Purpose.DECISION, log.cb("decision"))
        waitDone(log, "pred", "decision")
        assertIs<LlmOutcome.Superseded>(log.outcomes["pred"], "the user is typing: the prediction is out of date")
        assertEquals(listOf("decision"), log.order.toList())
    }

    @Test fun aNewerDecisionReplacesAWaitingOneButNeverAbortsARunningOne() {
        val b = FakeBackend(stepDelayMs = 40)
        val e = engine(b)
        val log = Log()
        e.score(ScoreRequest("d0 ", listOf("x")), Purpose.DECISION, log.cb("d0"))
        waitFor("d0 runs") { "d0 " in b.contexts }
        e.score(ScoreRequest("d1 ", listOf("x")), Purpose.DECISION, log.cb("d1"))
        e.score(ScoreRequest("d2 ", listOf("x")), Purpose.DECISION, log.cb("d2"))
        waitDone(log, "d0", "d1", "d2")
        assertIs<LlmOutcome.Superseded>(log.outcomes["d1"], "a waiting decision for an older state of the word is never answered")
        assertEquals(listOf("d0", "d2"), log.order.toList(), "the running decision finishes (its answer belongs to its own word state)")
    }

    @Test fun aContextPrefetchGoesBeforePredictionsAndShadowWorkAndAbortsNothing() {
        val b = FakeBackend(stepDelayMs = 40)
        val e = engine(b)
        val log = Log()
        e.score(ScoreRequest("d0 ", listOf("x")), Purpose.DECISION, log.cb("d0"))
        waitFor("d0 runs") { "d0 " in b.contexts }
        e.score(ScoreRequest("shadow ", listOf("x")), Purpose.SHADOW, log.cb("shadow"))
        e.predict("pred ", 5, { listOf("y") }, log.cb("pred"))
        val ctxDone = CountDownLatch(1)
        e.prefetch("ctx ") { if (it != null) log.order += "ctx"; ctxDone.countDown() }
        waitDone(log, "d0", "shadow", "pred")
        assertTrue(ctxDone.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("d0", "ctx", "pred", "shadow"), log.order.toList())
        assertTrue(log.outcomes["d0"] is LlmOutcome.Done<*>, "the prefetch did not abort the running decision")
    }

    @Test fun aKeyTableRequestIsAContextJobThatAPredictionOfTheSameTextDoesNotAbort() {
        val b = FakeBackend(stepDelayMs = 40)
        val e = engine(b)
        val got = java.util.concurrent.atomic.AtomicReference<String>()
        e.boundaryTap = LlmEngine.BoundaryTap { text, _, _ -> got.set(text) }
        val log = Log()
        e.predictTable("so far ", log.cb("table"))
        waitFor("the table job runs") { "so far " in b.contexts }
        e.predict("so far ", 5, { listOf("y") }, log.cb("pred"))   // the strip's own request for the text arrives while the table job runs
        waitDone(log, "table", "pred")
        assertTrue(log.outcomes["table"] is LlmOutcome.Done<*>, "the prediction did not abort it: ${log.outcomes}")
        assertEquals("so far ", got.get(), "the boundary tap read the distribution")
        assertEquals(listOf("table", "pred"), log.order.toList())
    }

    @Test fun aDecisionPreemptsARunningKeyTableWhichRunsAgainRightAfterIt() {
        // the decision of the word being typed must never wait for the next word's key-target table (asked at the touch-down of Space): the table job stops,
        // goes back to the head of its queue and is answered after the decision; the decision's wait is logged by what held it
        val b = FakeBackend(stepDelayMs = 60)
        val e = engine(b)
        val events = Collections.synchronizedList(ArrayList<String>())
        e.eventListener = LlmEngine.EngineListener { kind, _ -> events += kind }
        val log = Log()
        e.predictTable("next word ", log.cb("table"))
        waitFor("the table job runs") { "next word " in b.contexts }
        val t0 = System.nanoTime()
        e.score(ScoreRequest("the decision ", listOf("x")), Purpose.DECISION, log.cb("decision"))
        waitDone(log, "decision", "table")
        assertEquals(listOf("decision", "table"), log.order.toList(), "the decision went first: ${log.outcomes}")
        assertIs<LlmOutcome.Done<*>>(log.outcomes["table"], "the table was put back and answered, not lost")
        assertEquals(listOf("next word ", "the decision ", "next word "), b.contexts.filter { it != "warm up " }, "it ran again after the decision")
        assertTrue("llm_decision_wait_table" in events, "the decision's wait is timed by its blocker: $events")
        assertTrue("llm_preempted_context" in events)
        assertTrue((System.nanoTime() - t0) / 1e6 < 5000)
    }

    @Test fun aDecisionStillWaitsForARunningContextPrefetchOfItsOwnText() {
        // the prefetch evaluates the text before the word, which the decision needs: aborting it would only lose that work
        val b = FakeBackend(stepDelayMs = 40)
        val e = engine(b)
        val events = Collections.synchronizedList(ArrayList<String>())
        e.eventListener = LlmEngine.EngineListener { kind, _ -> events += kind }
        val log = Log()
        val ctxDone = CountDownLatch(1)
        e.prefetch("before the word ") { if (it != null) log.order += "ctx"; ctxDone.countDown() }
        waitFor("the prefetch runs") { "before the word " in b.contexts }
        e.score(ScoreRequest("before the word ", listOf("x")), Purpose.DECISION, log.cb("decision"))
        waitDone(log, "decision")
        assertTrue(ctxDone.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("ctx", "decision"), log.order.toList())
        assertTrue("llm_decision_wait_context" in events, "$events")
    }

    @Test fun lowPriorityWorkRunsLastOnlyTheNewestWaitsAndAnythingAbortsIt() {
        val b = FakeBackend(stepDelayMs = 30)
        val e = engine(b)
        val log = Log()
        e.score(ScoreRequest("d0 ", listOf("x")), Purpose.DECISION, log.cb("d0"))
        waitFor("d0 runs") { "d0 " in b.contexts }
        for (i in 1..3) e.scoreLow(ScoreRequest("low$i ", listOf("x")), log.cb("low$i"))
        e.score(ScoreRequest("shadow ", listOf("x")), Purpose.SHADOW, log.cb("shadow"))
        waitDone(log, "d0", "low1", "low2", "low3", "shadow")
        assertIs<LlmOutcome.Superseded>(log.outcomes["low1"]); assertIs<LlmOutcome.Superseded>(log.outcomes["low2"])
        assertEquals(listOf("d0", "shadow", "low3"), log.order.toList())
        // a running LOW job is aborted even by a context prefetch, and is not put back
        e.scoreLow(ScoreRequest("low4 ", listOf("x")), log.cb("low4"))
        waitFor("low4 runs") { "low4 " in b.contexts }
        e.prefetch("ctx ")
        waitDone(log, "low4")
        assertIs<LlmOutcome.Superseded>(log.outcomes["low4"])
        waitFor("the prefetch ran") { "ctx " in b.contexts }
        assertEquals(1, b.contexts.count { it == "low4 " })
    }

    @Test fun lowPriorityWorkNeverLoadsTheModel() {
        val b = FakeBackend()
        val e = LlmEngine(b, "", LlmEngine.Settings()).also { engines += it }
        e.setModel(model.path)
        val log = Log()
        e.scoreLow(ScoreRequest("low ", listOf("x")), log.cb("low"))
        waitDone(log, "low")
        assertIs<LlmOutcome.NoModel>(log.outcomes["low"])
        assertEquals(0, b.loadCount.get())
    }

    @Test fun modelTimeIsAccountedByPurpose() {
        val b = FakeBackend(stepDelayMs = 10)
        val e = engine(b)
        val before = e.busyMsByPurpose()
        val log = Log()
        e.score(ScoreRequest("decision ", listOf("x")), Purpose.DECISION, log.cb("decision"))
        waitDone(log, "decision")
        e.predict("pred ", 5, { listOf("y") }, log.cb("pred"))
        waitDone(log, "pred")
        // the time is added when the job returns, just after its answer was delivered
        waitFor("decision time") { e.busyMsByPurpose()[Purpose.DECISION] - before[Purpose.DECISION] >= 15 }   // two model steps of 10 ms
        waitFor("prediction time") { e.busyMsByPurpose()[Purpose.PREDICT] - before[Purpose.PREDICT] >= 15 }
        val after = e.busyMsByPurpose()
        assertEquals(0.0, after[Purpose.LOW] - before[Purpose.LOW], 1e-9)
        assertTrue(e.busyTokensByPurpose()[Purpose.DECISION] > 0)
        assertEquals(e.busyMs, after.sum(), 1e-6)
    }
}
