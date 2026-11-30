// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.engine.decode.CascadeRule
import dev.vibeboard.engine.decode.Hypothesis
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.learn.GammaTap
import dev.vibeboard.engine.learn.WordLearner
import dev.vibeboard.engine.learn.WordWeights
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class VbLearnerTest {
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()
    private val strings = listOf("helo", "hello", "help")

    @BeforeTest fun setUp() {
        Keep.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.lockedForTest = false
        // the backup transport is a singleton made with the first test's application: make it again for this one
        LearnedBackup::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        VbLearner.init(ctx); VbLearner.markLoadedForTest()
    }
    @AfterTest fun tearDown() { VbLearner.resetForTest(); VbLearner.inlineForTest = false; VbLearner.lockedForTest = null; Keep.resetForTest() }

    /** a judged word as the log holds it: the typed "helo" and two candidates the model scored; the final word is candidate [final] */
    private fun event(final: Int, committed: Int = 0): DecoderEvent {
        val c = listOf(
            DecoderCandidate(-2.0f, -9f, 4, 1, true, lmWholeWordLogprob = -12f, ngramLp = -11f, userLp = 0f),
            DecoderCandidate(-3.0f, -6f, 5, 1, false, lmWholeWordLogprob = -7f, ngramLp = -6f, userLp = 0f),
            DecoderCandidate(-4.5f, -7f, 4, 1, false, lmWholeWordLogprob = -9f, ngramLp = -7f, userLp = 0f))
        c[committed].equalsCommitted = true
        c[0].equalsTyped = true
        return DecoderEvent(1f, 1000, false, 4, false, c, finalIndex = final, committedIsFinal = if (final == committed) 1 else 0,
            finalIsTyped = if (final == 0) 1 else 0, cascade = CascadeLog(setMask = 0b111))
    }
    private val kept = TuningOutcome(-1, CommitKind.SPACE, false)
    private val restored = TuningOutcome(-1, CommitKind.SPACE, true, undone = true)

    private fun block() = VbLearner.model.word(VbLearner.keyOf(dev.vibeboard.llm.ModelProfiles.active),
        WordWeights.defaults(dev.vibeboard.llm.ModelProfiles.active.ngramWeight, dev.vibeboard.llm.ModelProfiles.active.modelWeight), create = false)
    /** the default rule corrected "helo" to "hello" (what acted) and the user restored the typed word: a noticed error */
    private fun restoredEvent() = event(0, committed = 1)

    @Test fun learnsOnlyWhereSomethingMayBeKept() {
        Keep.setPrivate(true)
        VbLearner.onWord(FieldClass.NORMAL.id, event(1), strings, restored, CorrHow.AUTO)
        assertEquals(0, VbLearner.model.wordCount())
        Keep.setPrivate(false)
        for (fc in FieldClass.values()) if (fc != FieldClass.NORMAL) VbLearner.onWord(fc.id, event(1), strings, restored, CorrHow.AUTO)
        assertEquals(0, VbLearner.model.wordCount())
        VbLearner.onWord(FieldClass.NORMAL.id, restoredEvent(), strings, restored, CorrHow.AUTO)
        assertEquals(1L, block()!!.strongEvents)
        // gamma: numbers only arrive here, behind the same gate
        VbLearner.onTap(TapTerms.GammaObs(GammaTap(1.0, -0.5, 0.0), 0.5, TapMode.FREE), 2)
        assertEquals(1L, VbLearner.model.gammaFree.explicitTaps)
    }

    @Test fun aWordWithoutTheModelsScoresOrAKnownFinalWordTeachesNothing() {
        val e = event(1); e.candidates[0].lmWholeWordLogprob = null
        VbLearner.onWord(FieldClass.NORMAL.id, e, strings, restored, CorrHow.AUTO)
        VbLearner.onWord(FieldClass.NORMAL.id, event(-1), strings, restored, CorrHow.AUTO)    // final word not among the candidates
        assertNull(block()?.takeIf { it.events > 0 })
    }

    @Test fun keptWordsCountInFullAndOnlyWhenTheDefaultsDecidedThem() {
        VbLearner.onWord(FieldClass.NORMAL.id, event(0, committed = 0), strings, kept, CorrHow.AUTO)
        val b = block()!!
        // the defaults would replace "helo" by "hello" here; what acted kept "helo": the kept word is not used
        assertEquals(0.0, b.sums.nEff, 0.0)
        VbLearner.onWord(FieldClass.NORMAL.id, event(1, committed = 1), strings, kept, CorrHow.AUTO)
        assertEquals(1.0, b.sums.nEff, 1e-3)
        assertEquals(1.0, b.sumsHigh.nEff, 1e-3)
        assertEquals(1L, b.skipped)
        // a noticed error counts once for each label model: 1 and 4
        VbLearner.onWord(FieldClass.NORMAL.id, restoredEvent(), strings, restored, CorrHow.AUTO)
        assertEquals(2.0, b.sums.nEff, 1e-3); assertEquals(5.0, b.sumsHigh.nEff, 1e-3)
    }

    @Test fun resetForgetsEverything() {
        repeat(5) { VbLearner.onWord(FieldClass.NORMAL.id, restoredEvent(), strings, restored, CorrHow.AUTO) }
        VbLearner.onTap(TapTerms.GammaObs(GammaTap(1.0, -0.5, 0.0), 0.5, TapMode.FREE), 0)
        VbLearner.reset()
        assertEquals(0, VbLearner.model.wordCount())
        assertEquals(0L, VbLearner.model.gammaFree.taps)
        assertFalse(File(VbCollect.credentialFilesDir(ctx), "vibeboard/learner.bin").exists())
    }

    @Test fun theBackupCopyExistsOnlyWhenTheLearnedDataBackupIsOn() {
        repeat(3) { VbLearner.onWord(FieldClass.NORMAL.id, event(1), strings, restored, CorrHow.AUTO) }
        val copy = File(File(VbCollect.credentialFilesDir(ctx), "vb_backup"), BackupTransport.Part.LEARNER.fileName)
        ctx.prefs().edit { putBoolean(LearnedBackup.PREF, false) }
        VbLearner.backupPrefChanged()
        assertFalse(copy.exists())
        ctx.prefs().edit { putBoolean(LearnedBackup.PREF, true) }
        VbLearner.backupPrefChanged()
        assertTrue(copy.exists())
        ctx.prefs().edit { putBoolean(LearnedBackup.PREF, false) }
        VbLearner.backupPrefChanged()
        assertFalse(copy.exists())
        // the backup file's parts include the learner's numbers, and they read back
        val bytes = VbLearner.transportBytes()!!
        val m = LearnerModel(); assertTrue(m.mergeOlder(bytes)); assertEquals(1, m.wordCount())
    }

    @Test fun whatIsStoredIsNumbersOnly() {
        repeat(3) { VbLearner.onWord(FieldClass.NORMAL.id, event(1), strings, restored, CorrHow.AUTO) }
        VbLearner.onTap(TapTerms.GammaObs(GammaTap(1.0, -0.5, 0.0), 0.5, TapMode.FREE), 0)
        val b = VbLearner.model.encode()
        // + the key-decision version, the count of modes, the numbers per mode, and two modes of numbers
        assertEquals(12 + 1 * (12 + 16 + 8 * WordLearner.STORED) + 8 + 6 * (12 + 8 * GammaEstimator.STORED) + 4, b.size)   // format 5: no swipe learner (a count); from format 4: six context-weight blocks, each with mode, touch term, version
        for (s in strings) assertFalse(String(b, Charsets.ISO_8859_1).contains(s))
        val meta = LinkedHashMap<String, String>()
        VbLearner.exportMeta(meta, false)
        assertEquals("shadow", meta["learner_mode"])
        assertTrue(meta["key_gamma_source"] in setOf("default", "learned", "custom"))
        for ((k, v) in meta) if (!k.endsWith("_fields") && k != "learner_mode" && k != "key_gamma_source") assertTrue(Regex("[-0-9.,;]+").matches(v), "$k = $v")
        assertTrue(meta.keys.any { it.startsWith("learner_word0_") })
    }

    @Test fun withTheSwitchOffDecisionsAreExactlyTheDefaults() {
        val mp = dev.vibeboard.llm.ModelProfiles.active
        // a learner that has moved far from the defaults
        val l = VbLearner.model.word(VbLearner.keyOf(mp), WordWeights.defaults(mp.ngramWeight, mp.modelWeight), create = true)!!
        l.applied = doubleArrayOf(1.0, 0.5, 0.8, mp.modelWeight + 0.3, 1.5, -0.4, 1.2)
        VbLearner.model.gammaFree.applied = 0.75
        VbLearner.live = false; VbLearner.learnGamma = false; dev.vibeboard.engine.KeyPriors.touchTail = false   // the context weight learning and the tail are on by default since generation 1: this test is about them off
        assertNull(VbLearner.liveWord(mp)); assertNull(VbLearner.learnedGamma(TapMode.FREE))
        assertTrue(dev.vibeboard.engine.KeyPriors.fieldParams(TapMode.FREE) === dev.vibeboard.engine.KeyPriors.FIELD_FREE)
        assertTrue(dev.vibeboard.engine.KeyPriors.fieldParams(TapMode.PROTECTED) === dev.vibeboard.engine.KeyPriors.FIELD_PROTECTED)
        val r = Random(5); val x = java.util.Random(5)
        var differOn = 0
        for (t in 0 until 20_000) {
            val n = 2 + r.nextInt(4)
            val litText = listOf("a", "of", "teh", "dont", "wierd")[r.nextInt(5)]
            val strs = List(n) { if (it == 0) litText else if (litText == "dont" && it == 1) "don't" else "w$it" }
            val cands = List(n) { j -> DecoderCandidate((-3 + 2 * x.nextGaussian()).toFloat(), (-8 + 3 * x.nextGaussian()).toFloat(), strs[j].length, 1, j == 0,
                ngramLp = (-8 + 3 * x.nextGaussian()).toFloat(), userLp = if (r.nextDouble() < 0.3) (2 * x.nextGaussian()).toFloat() else 0f) }
            val model = DoubleArray(n) { -7 + 3 * x.nextGaussian() }
            val idx = (0 until n).toList()
            val unknown = r.nextBoolean()
            // main's computation: the mixture with the profile's weights
            val set = idx.map { j -> val c = cands[j]; val lm = (c.ngramLp ?: c.uniLp).toDouble()
                Hypothesis(strs[j], c.touchLl.toDouble(), lm, 0.0, j == 0, c.words, lm - (c.userLp ?: 0f).toDouble(), c.userWord) }
            val main = CascadeRule.decide(set, litText, model, ngramWeight = mp.ngramWeight, modelWeight = mp.modelWeight)
            VbLearner.live = false
            val off = mixtureIndex(cands, strs, idx, 0, unknown) { model[it] }
            assertEquals(main, off?.let { strs[it] }, "case $t")
            VbLearner.live = true
            val on = mixtureIndex(cands, strs, idx, 0, unknown) { model[it] }
            if (on != off) differOn++
        }
        VbLearner.live = true
        assertNotNull(VbLearner.liveWord(mp)); assertNull(VbLearner.learnedGamma(TapMode.FREE))
        assertTrue(dev.vibeboard.engine.KeyPriors.fieldParams(TapMode.FREE) === dev.vibeboard.engine.KeyPriors.FIELD_FREE)   // the learned word weights switch no longer moves gamma
        assertTrue(differOn > 0)
    }

    @Test fun statisticsBelongToOneModelFileAndOneVersionOfTheRule() {
        val mp = dev.vibeboard.llm.ModelProfiles.active
        val w0 = WordWeights.defaults(mp.ngramWeight, mp.modelWeight)
        val key = VbLearner.keyOf(mp)
        val l = VbLearner.model.word(key, w0, create = true)!!
        repeat(3) { VbLearner.onWord(FieldClass.NORMAL.id, restoredEvent(), strings, restored, CorrHow.AUTO) }
        assertEquals(3L, l.strongEvents)
        // the same model and version: the same learner
        assertTrue(VbLearner.model.word(key, w0, create = false) === l)
        // another version of the decision rule: none without create, an empty one with it (counted)
        val resets = VbLearner.model.wordResets
        assertNull(VbLearner.model.word(key, w0, create = false, rule = VbLearner.ruleVersion() + 1))
        val fresh = VbLearner.model.word(key, w0, create = true, rule = VbLearner.ruleVersion() + 1)!!
        assertEquals(0L, fresh.events); assertEquals(resets + 1, VbLearner.model.wordResets)
        // the key decision's version does not matter to the word learner, nor does a rule version whose word features are those of today (rule 28: the learner is kept)
        val cur = VbLearner.model.word(key, w0, create = true)!!
        assertTrue(VbLearner.model.word(key, w0, create = false, keyV = VbLearner.keyVersion() + 1) === cur)
        assertTrue(VbLearner.model.word(key, w0, create = false, rule = 27) === cur)
        assertTrue(VbLearner.sameWordBasis(27, VbLearner.ruleVersion()) && VbLearner.sameWordBasis(dev.vibeboard.shadow.LiveDecoder.WORD_BASIS_SINCE, VbLearner.ruleVersion()))
        assertFalse(VbLearner.sameWordBasis(dev.vibeboard.shadow.LiveDecoder.WORD_BASIS_SINCE - 1, VbLearner.ruleVersion()))
        // another file of the generic profile is another model
        val before = dev.vibeboard.llm.ModelProfiles.activeIdentity
        try {
            dev.vibeboard.llm.ModelProfiles.activeIdentity = before + 12345
            assertTrue(VbLearner.keyOf(mp) != key)
        } finally { dev.vibeboard.llm.ModelProfiles.activeIdentity = before }
    }

    @Test fun aCopyOfAnotherVersionOrOfTheFirstFormatIsNotUsed() {
        val mp = dev.vibeboard.llm.ModelProfiles.active
        val w0 = WordWeights.defaults(mp.ngramWeight, mp.modelWeight)
        val m = LearnerModel()
        val l = m.word(VbLearner.keyOf(mp), w0, create = true)!!
        l.observe(listOf(dev.vibeboard.engine.learn.Alt(-1.0, 0.0, 0.0, 2.0, false)), 4, false, -1, true, -1)
        val same = m.encode()
        val a = LearnerModel(); assertTrue(a.mergeOlder(same)); assertEquals(1, a.wordCount()); assertEquals(0, a.wordResets)
        // a copy gathered under a rule version whose word features differ (before LiveDecoder.WORD_BASIS_SINCE)
        val old = LearnerModel(); old.word(VbLearner.keyOf(mp), w0, create = true, rule = dev.vibeboard.shadow.LiveDecoder.WORD_BASIS_SINCE - 1)!!.observe(
            listOf(dev.vibeboard.engine.learn.Alt(-1.0, 0.0, 0.0, 2.0, false)), 4, false, -1, true, -1)
        val b = LearnerModel(); assertTrue(b.mergeOlder(old.encode())); assertEquals(0, b.wordCount()); assertEquals(1, b.wordResets)
        // a copy of format 2 (the first learner): its word block is read past, its gamma part still read
        val bo = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bo).use { o ->
            o.writeInt(LearnerModel.MAGIC); o.writeInt(2); o.writeInt(1)
            o.writeInt(7); o.writeDouble(0.2); o.writeDouble(0.45); repeat(LearnerModel.OLD_STORED) { o.writeDouble(0.0) }
            o.writeInt(dev.vibeboard.engine.decode.KeyDecision.VERSION); o.writeInt(2); o.writeInt(GammaEstimator.STORED)
            val g = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA).encode()
            for (v in g) o.writeDouble(v); for (v in g) o.writeDouble(v)
        }
        val c = LearnerModel(); assertTrue(c.mergeOlder(bo.toByteArray())); assertEquals(0, c.wordCount()); assertEquals(1, c.wordResets); assertEquals(0, c.gammaResets)
    }

    @Test fun aWordTaughtLaterTakesBackWhatItAddedWhenItWasFinished() {
        // the default rule corrected "helo" to "hello", the user kept it (a kept word), then taught on the review screen that "help" was meant
        val e = event(1, committed = 1)
        VbLearner.onWord(FieldClass.NORMAL.id, e, strings, kept, CorrHow.AUTO)
        val b = block()!!
        assertEquals(1.0, b.sums.nEff, 1e-3); assertEquals(1L, b.keptEvents)
        VbLearner.onTaught(e, intArrayOf(0, 0, 0, 2, 0, 0).copyOf(TaughtOutcome.SIZE))
        assertEquals(1.0, b.sums.nEff, 1e-3)     // the kept label was taken back, the taught one added (a noticed error: 1 for the lower label model)
        assertEquals(4.0, b.sumsHigh.nEff, 1e-3)
        assertEquals(0L, b.keptEvents); assertEquals(1L, b.strongEvents)
    }
}
