// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.llm

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The service's onDestroy runs on the main thread: stopping the engine there must never wait for a worker that is inside a native call that does not
 * return at once (audit 26: up to a second per engine, an ANR risk on a keyboard switch).
 */
class LlmShutdownTest {
    /** a backend whose evaluation ignores a cancel for 1.5 s, like a long native call */
    private class Stubborn(private val f: FakeBackend, val entered: CountDownLatch) : LlmBackend by f {
        override fun setContext(text: String): ContextInfo { entered.countDown(); try { Thread.sleep(1500) } catch (_: InterruptedException) {}; return f.setContext(text) }
    }

    private fun busyEngine(): LlmEngine {
        val entered = CountDownLatch(1)
        val model = java.io.File.createTempFile("vb-llm-shutdown", ".gguf").apply { writeText("GGUF"); deleteOnExit() }
        val e = LlmEngine(Stubborn(FakeBackend(), entered), "", LlmEngine.Settings())
        e.setModel(model.path, pinned = false)
        e.score(ScoreRequest("hello", listOf("a", "b"), 1)) { }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the worker never started the evaluation")
        return e
    }

    @Test fun shutdownWithNoWaitReturnsAtOnceWhileTheWorkerIsBusy() {
        val e = busyEngine()
        val t0 = System.nanoTime()
        e.shutdown(0)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 100, "shutdown(0) took $ms ms")
    }

    @Test fun theBoundedWaitStillWaitsForTheWorkerWhereItIsAsked() {
        val e = busyEngine()
        val t0 = System.nanoTime()
        e.shutdown(600)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms in 400..1400, "shutdown(600) took $ms ms")
    }
}
