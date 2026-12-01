// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.settings.oldDefaults
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.engine.ContextWeight
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.decode.KeyDecision
import dev.vibeboard.engine.decode.KeyPrior
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.TapField
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.learn.GammaTap
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.util.Random
import kotlin.math.exp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Learn the context weight from my typing" (vb_learn_gamma): precedence, the switch off, the Keep gate, reset, versions, what is stored and exported. */
@RunWith(RobolectricTestRunner::class)
class GammaLearnTest {
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()

    @BeforeTest fun setUp() {
        Keep.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.lockedForTest = false
        ContextWeight.setCustom(null); ctx.prefs().edit { clear(); oldDefaults() }; KeyPriors.mode = TapMode.FREE; VbLearner.learnGamma = false; KeyPriors.touchTail = false; KeyPriors.numberRowByTouch = KeyPriors.DEFAULT_NUMBER_ROW_TOUCH; KeyPriors.freeRestLimits = KeyPriors.DEFAULT_FREE_REST_LIMITS
        VbLearner.markLoadedForTest()
    }
    @AfterTest fun tearDown() { ContextWeight.setCustom(null); VbLearner.learnGamma = false; VbLearner.resetForTest(); KeyPriors.mode = TapMode.PROTECTED; Keep.resetForTest() }

    /** synthetic labeled taps of a typist whose best gamma is [gammaTrue], decided at the gamma in effect, until the mode's estimate is ready */
    private fun train(m: TapMode, gammaTrue: Double, n: Int = 9000, seed: Long = 1) {
        val r = Random(seed)
        repeat(n) {
            val u = 3.0 * r.nextGaussian(); val v = 2.0 * r.nextGaussian()
            val a = r.nextDouble() < 1 / (1 + exp(-(u + gammaTrue * v)))
            VbLearner.observeTap(if (a) GammaTap(u, v, 0.0) else GammaTap(-u, 0.0, v), r.nextInt(3), KeyPriors.fieldParams(m).gamma, m)
        }
    }

    @Test fun precedenceCustomThenLearnedThenDefault() {
        train(TapMode.FREE, 1.2)
        val est = VbLearner.model.gammaFree
        assertTrue(est.estimate.ready && est.applied > 0.9, "ready ${est.estimate.ready} applied ${est.applied}")
        // switch off: the default, exactly main's parameters
        assertNull(VbLearner.learnedGamma(TapMode.FREE))
        assertTrue(KeyPriors.fieldParams(TapMode.FREE) === KeyPriors.FIELD_FREE); assertEquals("default", KeyPriors.gammaSource())
        // switch on: the learned value in Free; Protected has learned nothing and keeps the default
        VbLearner.learnGamma = true
        val g = assertNotNull(VbLearner.learnedGamma(TapMode.FREE))
        assertEquals(est.applied, g, 0.0)
        assertEquals(g, KeyPriors.fieldParams(TapMode.FREE).gamma, 0.0); assertEquals("learned", KeyPriors.gammaSource())
        assertTrue(KeyPriors.fieldParams(TapMode.PROTECTED) === KeyPriors.FIELD_PROTECTED); assertEquals("default", KeyPriors.gammaSource(TapMode.PROTECTED))
        assertEquals(TapFieldParams.free(g).spaceFloor, KeyPriors.fieldParams(TapMode.FREE).spaceFloor, 0.0)
        assertTrue(KeyPriors.gammaNote().endsWith(" (learned)"))
        // the custom number wins; the learner keeps learning
        ctx.prefs().edit { putBoolean(ContextWeight.PREF, true); putString(ContextWeight.PREF_VALUE, "1.7") }; ContextWeight.load(ctx.prefs())
        assertEquals(1.7, KeyPriors.fieldParams(TapMode.FREE).gamma, 0.0); assertEquals("custom", KeyPriors.gammaSource())
        val n = est.taps; VbLearner.observeTap(GammaTap(0.5, 0.0, -1.0), 0, 1.7, TapMode.FREE); assertEquals(n + 1, est.taps)
        ctx.prefs().edit { putBoolean(ContextWeight.PREF, false) }; ContextWeight.load(ctx.prefs())
        assertEquals("learned", KeyPriors.gammaSource())
        // the old switch of the learned word weights does not touch gamma
        VbLearner.learnGamma = false; VbLearner.live = true
        assertTrue(KeyPriors.fieldParams(TapMode.FREE) === KeyPriors.FIELD_FREE)
        VbLearner.live = false
    }

    /** with the switch off every key decision is the one of main (each mode's starting weight), however far the learner has moved: a large random sample */
    @Test fun switchOffDecidesExactlyAsMain() {
        train(TapMode.FREE, 1.8); train(TapMode.PROTECTED, 1.8, seed = 2)
        assertTrue(VbLearner.model.gammaFree.inEffect()!! > 1.0)
        VbLearner.learnGamma = false
        val geo = KeyboardGeometry.standard(); val codes = TapField.candidates(geo, true)
        val r = Random(77)
        var n = 0
        for (t in 0 until 400) {
            val p = DoubleArray(KeyPrior.CODES.size) { exp(3 * r.nextGaussian()) }; val s = p.sum()
            val prior = KeyPrior(DoubleArray(p.size) { p[it] / s }, 0.0, 0)
            for (m in listOf(TapMode.FREE, TapMode.PROTECTED)) {
                val live = TapField(geo, codes, { null }, 0.22, prior, KeyPriors.fieldParams(m))
                val main = TapField(geo, codes, { null }, 0.22, prior, KeyPriors.withSwitches(TapFieldParams.of(m, KeyPriors.defaultGamma(m, false))!!, m))
                repeat(25) {
                    val k = geo.keys[r.nextInt(geo.keys.size)]
                    val x = k.cx + k.w * (r.nextDouble() - 0.5) * 1.6; val y = k.cy + k.h * (r.nextDouble() - 0.5) * 1.6
                    val pc = geo.printedKey(x, y).code
                    assertEquals(main.decide(x, y, pc), live.decide(x, y, pc)); n++
                }
            }
        }
        assertEquals(20_000, n)
    }

    @Test fun learnsOnlyWhereSomethingMayBeKeptAndResetErases() {
        val o = TapTerms.GammaObs(GammaTap(1.0, -0.5, 0.0), 0.5, TapMode.FREE)
        Keep.setPrivate(true); VbLearner.onTap(o, 2); assertEquals(0L, VbLearner.model.gammaFree.taps)
        Keep.setPrivate(false); VbLearner.onTap(o, 2); VbLearner.onTap(TapTerms.GammaObs(GammaTap(1.0, -0.5, 0.0), 0.5, TapMode.PROTECTED), 1)
        assertEquals(1L, VbLearner.model.gammaFree.explicitTaps); assertEquals(1L, VbLearner.model.gammaProtected.autoTaps)
        train(TapMode.FREE, 1.2); VbLearner.learnGamma = true; assertNotNull(VbLearner.learnedGamma(TapMode.FREE))
        VbLearner.reset()
        assertEquals(0L, VbLearner.model.gammaFree.taps); assertEquals(0L, VbLearner.model.gammaProtected.taps)
        assertNull(VbLearner.learnedGamma(TapMode.FREE)); assertEquals(KeyPriors.defaultGamma(KeyPriors.mode, KeyPriors.touchTail), KeyPriors.gammaInEffect(), 0.0)
    }

    @Test fun storedNumbersVersionsAndExport() {
        train(TapMode.FREE, 1.2); train(TapMode.PROTECTED, 0.8, 4000, 3)
        val m = VbLearner.model
        val bytes = m.encode()
        // numbers only: the header, no word blocks here, then six blocks (Free, Protected, Balanced; the single Gaussian, then the tail), each with its mode, touch term
        // and key-decision version and GammaEstimator.STORED numbers (format 4)
        assertEquals(12 + 8 + 6 * (12 + 8 * GammaEstimator.STORED), bytes.size)
        val taps = m.gammaFree.taps; val est = m.gammaFree.estimate.value; val resets = m.gammaResets
        m.clear(); assertTrue(m.mergeOlder(bytes))
        assertEquals(taps, m.gammaFree.taps); assertEquals(est, m.gammaFree.estimate.value, 1e-12); assertEquals(resets, m.gammaResets)
        // another key-decision version of Free's block: that block is dropped (and counted), Protected's stays
        val pTaps = m.gammaProtected.taps
        val other = bytes.copyOf(); ByteBuffer.wrap(other).putInt(28, KeyDecision.version(TapMode.FREE, false) + 1)
        m.clear(); assertTrue(m.mergeOlder(other)); assertEquals(0L, m.gammaFree.taps); assertEquals(pTaps, m.gammaProtected.taps); assertEquals(resets + 1, m.gammaResets)
        // a copy of the earlier format (1: words, the old 15 gamma numbers, the version): its gamma statistics are dropped, the copy is read
        val old = ByteBuffer.allocate(12 + 15 * 8 + 4).putInt(LearnerModel.MAGIC).putInt(1).putInt(0)
        repeat(15) { old.putDouble(0.5) }; old.putInt(KeyDecision.VERSION)
        m.clear(); assertTrue(m.mergeOlder(old.array())); assertEquals(0L, m.gammaFree.taps); assertEquals(resets + 2, m.gammaResets)
        // export: numbers (and the source word) only
        assertTrue(m.mergeOlder(bytes))
        VbLearner.learnGamma = true
        val meta = LinkedHashMap<String, String>(); VbLearner.exportMeta(meta, false)
        assertEquals("learned", meta["key_gamma_source"]); assertEquals("1", meta["learn_gamma_on"])
        val f = meta["learn_gamma_free"]!!.split(','); assertEquals(meta["learn_gamma_fields"]!!.split(',').size, f.size)
        assertEquals("1", f[6])   // in use
        assertEquals(String.format(java.util.Locale.ROOT, "%.3f", KeyPriors.gammaInEffect()), meta["key_gamma_in_effect"])
        for ((k, v) in meta) if (!k.endsWith("_fields") && k != "learner_mode" && k != "key_gamma_source") assertTrue(Regex("[-0-9.,]+").matches(v), "$k = $v")
        // the data screen's text names both modes, the default and the source
        val text = dev.vibeboard.collect.ui.learnedGammaText()
        assertTrue(text.contains("Free: ") && text.contains("Protected: ") && text.contains("Default " + String.format(java.util.Locale.ROOT, "%.2f", KeyPriors.defaultGammaNow())) && text.contains("(learned)"), text)
        assertFalse(text.contains("NaN"))
    }
}
