// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.engine.ContextWeight
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.learn.Alt
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.learn.GammaTap
import dev.vibeboard.engine.learn.WordLearner
import dev.vibeboard.engine.learn.WordWeights
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Random
import kotlin.math.exp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Learner state across versions (docs/engine-decoder.md "Learner state across versions"): the learner file as the build before this one writes it (format 3:
 * word blocks of rule 27, one key-decision version for the three modes' context-weight blocks) is read by this build with the learned context weight still in
 * effect and the word statistics kept; the touch term with the tail starts with its own default and its own blocks, which are due for re-estimation from
 * the tap sample.
 */
@RunWith(RobolectricTestRunner::class)
class LearnerMigrationTest {
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()

    @BeforeTest fun setUp() {
        Keep.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.lockedForTest = false
        ContextWeight.setCustom(null); ctx.prefs().edit { clear() }; KeyPriors.mode = TapMode.FREE; VbLearner.learnGamma = false; KeyPriors.touchTail = false
        VbLearner.markLoadedForTest()
    }
    @AfterTest fun tearDown() { ContextWeight.setCustom(null); VbLearner.learnGamma = false; KeyPriors.touchTail = false; VbLearner.resetForTest(); KeyPriors.mode = TapMode.PROTECTED; Keep.resetForTest() }

    private fun synthetic(r: Random, gammaTrue: Double): GammaTap {
        val u = 3.0 * r.nextGaussian(); val v = 2.0 * r.nextGaussian()
        val a = r.nextDouble() < 1 / (1 + exp(-(u + gammaTrue * v)))
        return if (a) GammaTap(u, v, 0.0) else GammaTap(-u, 0.0, v)
    }
    private fun train(g: GammaEstimator, gammaTrue: Double, n: Int, seed: Long) { val r = Random(seed); repeat(n) { g.observe(synthetic(r, gammaTrue), r.nextInt(3), g.applied) } }

    /** the bytes build 137 writes: format 3, [words] word blocks (rule 27, key version 4), key-decision version 4, three modes */
    private fun format3(words: List<Pair<Int, WordLearner>>, gf: GammaEstimator, gp: GammaEstimator, gb: GammaEstimator): ByteArray {
        val bo = ByteArrayOutputStream()
        DataOutputStream(bo).use { o ->
            o.writeInt(LearnerModel.MAGIC); o.writeInt(3); o.writeInt(words.size)
            for ((k, l) in words) { o.writeInt(k); o.writeInt(27); o.writeInt(4); o.writeDouble(l.w0.ngram); o.writeDouble(l.w0.model); for (v in l.encode()) o.writeDouble(v) }
            o.writeInt(4); o.writeInt(3); o.writeInt(GammaEstimator.STORED)
            for (g in listOf(gf, gp, gb)) for (v in g.encode()) o.writeDouble(v)
        }
        return bo.toByteArray()
    }

    @Test fun theLearnedContextWeightAndTheWordStatisticsSurviveTheUpgrade() {
        // the stored state: Free's context weight learned to about 1.1 and in effect, a word block with some events
        val gf = GammaEstimator(KeyPriors.GAMMA); train(gf, 1.15, 12000, 1)
        assertTrue(gf.inEffect() != null && gf.applied > 1.0, "applied ${gf.applied} ready ${gf.estimate.ready}")
        val gp = GammaEstimator(KeyPriors.GAMMA, KeyPriors.CAP_NATS); val gb = GammaEstimator(KeyPriors.GAMMA, TapFieldParams.BALANCED_CAP)
        val mp = dev.vibeboard.llm.ModelProfiles.active
        val w0 = WordWeights.defaults(mp.ngramWeight, mp.modelWeight)
        val wl = WordLearner(w0)
        repeat(5) { wl.observe(listOf(Alt(-1.0, 0.5, 0.0, 2.0, false)), 4, false, -1, true, -1) }
        val key = VbLearner.keyOf(mp)
        val bytes = format3(listOf(key to wl), gf, gp, gb)

        VbLearner.model.clear(); val resets0 = VbLearner.model.gammaResets; val wordResets0 = VbLearner.model.wordResets; val seeded0 = VbLearner.model.seeded
        assertTrue(VbLearner.model.mergeOlder(bytes))
        VbLearner.learnGamma = true
        // the learned value is in effect, exactly, with the single Gaussian (the touch term in effect by default)
        assertEquals(gf.applied, VbLearner.learnedGamma(TapMode.FREE)!!, 1e-12)
        assertEquals(gf.applied, KeyPriors.fieldParams(TapMode.FREE).gamma, 1e-12)
        assertEquals("learned", KeyPriors.gammaSource(TapMode.FREE))
        assertEquals(resets0 + 1, VbLearner.model.gammaResets)   // Balanced's blocks (rule 0, cap 5) are dropped since its rule 1 (cap 6); Free and Protected are kept
        // the word block of rule 27 is kept under this build's rule
        assertEquals(1, VbLearner.model.wordCount()); assertEquals(wordResets0, VbLearner.model.wordResets)
        val l = VbLearner.model.word(key, w0, create = false)
        assertNotNull(l); assertEquals(wl.events, l.events)
        // the tail's blocks start empty; Free's is due for re-estimation from the tap sample (its sibling has learned; Protected and Balanced have not)
        assertEquals(0L, VbLearner.model.tailFree.taps)
        assertEquals(listOf(TapMode.FREE to true), VbLearner.seedWanted())
        // the tail switched on: its own default until its block has learned; switched off, the learned value of the single Gaussian is back
        KeyPriors.touchTail = true
        assertTrue(KeyPriors.fieldParams(TapMode.FREE).tail); assertEquals(KeyPriors.GAMMA_TAIL_FREE, KeyPriors.fieldParams(TapMode.FREE).gamma, 1e-12)
        KeyPriors.touchTail = false
        assertTrue(!KeyPriors.fieldParams(TapMode.FREE).tail); assertEquals(gf.applied, KeyPriors.fieldParams(TapMode.FREE).gamma, 1e-12)
        // the re-estimate fills the tail's Free block (once: afterwards nothing is due)
        val r = Random(9)
        VbLearner.seedBlocks(mapOf((TapMode.FREE to true) to List(9000) { synthetic(r, 1.6) to 0 }))
        assertEquals(9000L, VbLearner.model.tailFree.taps); assertEquals(seeded0 + 9000, VbLearner.model.seeded)
        assertTrue(VbLearner.seedWanted().isEmpty())
        KeyPriors.touchTail = true
        assertTrue(KeyPriors.fieldParams(TapMode.FREE).gamma > KeyPriors.GAMMA_TAIL_FREE, "tail weight ${KeyPriors.fieldParams(TapMode.FREE).gamma}")
        KeyPriors.touchTail = false
        // written in this build's format and read again: everything kept
        val m2 = LearnerModel(); assertTrue(m2.mergeOlder(VbLearner.model.encode()))
        assertEquals(gf.applied, m2.gammaFree.applied, 1e-12); assertEquals(9000L, m2.tailFree.taps); assertEquals(1, m2.wordCount())
        assertEquals(VbLearner.model.tailFree.applied, m2.tailFree.applied, 1e-12)
    }

    @Test fun aShadowTapIsLearnedButNeverJudgedByTheMonitor() {
        val g = VbLearner.model.tailFree
        val r = Random(4)
        repeat(3000) { VbLearner.observeTap(synthetic(r, 1.0), 0, Double.NaN, TapMode.FREE, true) }
        assertEquals(3000L, g.taps); assertEquals(0.0, g.helped + g.harmed, 0.0)
        assertEquals(0L, VbLearner.model.gammaFree.taps)
    }

    /** the bytes the build before this one (rule 28) writes: format 4, word blocks under rule 28, the context weight's blocks with mode, touch term and key-decision version */
    private fun format4(words: List<Pair<Int, WordLearner>>, blocks: List<Triple<TapMode, Boolean, GammaEstimator>>, balancedRule: Int = dev.vibeboard.engine.decode.KeyDecision.BALANCED_RULE): ByteArray {
        val bo = ByteArrayOutputStream()
        DataOutputStream(bo).use { o ->
            o.writeInt(LearnerModel.MAGIC); o.writeInt(4); o.writeInt(words.size)
            for ((k, l) in words) { o.writeInt(k); o.writeInt(28); o.writeInt(dev.vibeboard.engine.decode.KeyDecision.VERSION); o.writeDouble(l.w0.ngram); o.writeDouble(l.w0.model); for (v in l.encode()) o.writeDouble(v) }
            o.writeInt(blocks.size); o.writeInt(GammaEstimator.STORED)
            for ((m, tail, g) in blocks) { o.writeInt(m.ordinal); o.writeInt(if (tail) 1 else 0); o.writeInt(dev.vibeboard.engine.decode.KeyDecision.version(m, tail) - (if (m == TapMode.BALANCED) 10_000 * (dev.vibeboard.engine.decode.KeyDecision.BALANCED_RULE - balancedRule) else 0)); for (v in g.encode()) o.writeDouble(v) }
        }
        return bo.toByteArray()
    }

    /**
     * Rule 29 (the decoder's touch tail and move rates from public data) changes no stored format and keeps the word features: what a phone learned under
     * rule 28 (the context weight and the decision weights' statistics) is in effect after the upgrade exactly as before.
     */
    @Test fun whatRule28LearnedIsKeptUnderThisRule() {
        assertTrue(dev.vibeboard.shadow.LiveDecoder.RULE_VERSION > 28)
        assertTrue(VbLearner.sameWordBasis(28, dev.vibeboard.shadow.LiveDecoder.RULE_VERSION))
        val gf = GammaEstimator(KeyPriors.GAMMA); train(gf, 1.15, 12000, 3)
        assertTrue(gf.inEffect() != null, "ready ${gf.estimate.ready}")
        val mp = dev.vibeboard.llm.ModelProfiles.active
        val w0 = WordWeights.defaults(mp.ngramWeight, mp.modelWeight)
        val wl = WordLearner(w0)
        repeat(7) { wl.observe(listOf(Alt(-1.0, 0.5, 0.0, 2.0, false)), 4, false, -1, true, -1) }
        val key = VbLearner.keyOf(mp)
        val gb = GammaEstimator(KeyPriors.GAMMA, 5.0); train(gb, 0.8, 12000, 4)
        val bytes = format4(listOf(key to wl), listOf(Triple(TapMode.FREE, false, gf), Triple(TapMode.BALANCED, false, gb)), balancedRule = 0)
        VbLearner.model.clear(); val resets0 = VbLearner.model.gammaResets; val wordResets0 = VbLearner.model.wordResets
        assertTrue(VbLearner.model.mergeOlder(bytes))
        VbLearner.learnGamma = true
        assertEquals(gf.applied, VbLearner.learnedGamma(TapMode.FREE)!!, 1e-12)
        assertEquals(gf.applied, KeyPriors.fieldParams(TapMode.FREE).gamma, 1e-12)
        // Balanced's block of the cap-5 rule is dropped (its own rule number moved to 1 with the cap 6): Balanced starts again from its default
        assertEquals(resets0 + 1, VbLearner.model.gammaResets); assertEquals(0L, VbLearner.model.gammaBalanced.taps)
        assertEquals(KeyPriors.GAMMA_PLAIN_BALANCED, KeyPriors.fieldParams(TapMode.BALANCED).gamma, 1e-12)
        assertEquals(1, VbLearner.model.wordCount()); assertEquals(wordResets0, VbLearner.model.wordResets)
        val l = VbLearner.model.word(key, w0, create = false)
        assertNotNull(l); assertEquals(wl.events, l.events)
    }
}
