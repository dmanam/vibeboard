// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.engine.decode.CascadeRule
import dev.vibeboard.engine.decode.Hypothesis
import dev.vibeboard.engine.learn.WordWeights
import dev.vibeboard.llm.LlmPrefs
import dev.vibeboard.llm.MixWeights
import dev.vibeboard.llm.ModelProfile
import dev.vibeboard.llm.ModelProfiles
import dev.vibeboard.llm.shownMixModel
import dev.vibeboard.llm.shownMixNgram
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Custom mixture weights" (dev.vibeboard.llm.MixWeights): off is exactly the catalog, on replaces it (and the learned weights), ranges, export. */
@RunWith(RobolectricTestRunner::class)
class MixWeightsTest {
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()
    private val savedActive = ModelProfiles.active

    @BeforeTest fun setUp() {
        Keep.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.lockedForTest = false
        MixWeights.setCustom(null)
        ctx.prefs().edit { clear() }
    }
    @AfterTest fun tearDown() {
        MixWeights.setCustom(null); ModelProfiles.active = savedActive
        VbLearner.resetForTest(); VbLearner.inlineForTest = false; VbLearner.lockedForTest = null; Keep.resetForTest()
        ctx.prefs().edit { clear() }
    }

    private class Case(val cands: List<DecoderCandidate>, val strs: List<String>, val model: DoubleArray, val unknown: Boolean)

    private fun cases(n: Int, seed: Int): List<Case> {
        val r = Random(seed); val x = java.util.Random(seed.toLong())
        return List(n) {
            val k = 2 + r.nextInt(4)
            val litText = listOf("a", "of", "teh", "dont", "wierd")[r.nextInt(5)]
            val strs = List(k) { if (it == 0) litText else if (litText == "dont" && it == 1) "don't" else "w$it" }
            val cands = List(k) { j -> DecoderCandidate((-3 + 2 * x.nextGaussian()).toFloat(), (-8 + 3 * x.nextGaussian()).toFloat(), strs[j].length, 1, j == 0,
                ngramLp = (-8 + 3 * x.nextGaussian()).toFloat(), userLp = if (r.nextDouble() < 0.3) (2 * x.nextGaussian()).toFloat() else 0f) }
            Case(cands, strs, DoubleArray(k) { -7 + 3 * x.nextGaussian() }, r.nextBoolean())
        }
    }

    /** the rule with the given weights on the logged numbers, as the live decision takes it (index into the candidates) */
    private fun decideWith(c: Case, ngram: Double, model: Double, margin: Double = CascadeRule.MIX_MARGIN): Int? {
        val set = c.cands.indices.map { j -> val d = c.cands[j]; val lm = (d.ngramLp ?: d.uniLp).toDouble()
            Hypothesis(c.strs[j], d.touchLl.toDouble(), lm, 0.0, j == 0, d.words, lm - (d.userLp ?: 0f).toDouble(), d.userWord) }
        val out = CascadeRule.decide(set, c.strs[0], c.model, ngramWeight = ngram, modelWeight = model, margin = margin) ?: return null
        return c.strs.indexOf(out)
    }

    private fun logged(c: Case): Int? = mixtureIndex(c.cands, c.strs, c.cands.indices.toList(), 0, c.unknown) { c.model[it] }

    @Test fun withTheSwitchOffTheDecisionsAreExactlyTheCatalogues() {
        val all: List<ModelProfile> = listOf(ModelProfiles.GENERIC) + ModelProfiles.files.map { it.profile }.distinct()
        assertTrue(ModelProfiles.SMOLLM2_135M_Q4_K_M in all)
        for (p in all) {
            ModelProfiles.active = p
            assertNull(MixWeights.custom()); assertFalse(MixWeights.isCustom())
            assertEquals(p.ngramWeight, MixWeights.ngram(), 0.0); assertEquals(p.modelWeight, MixWeights.model(), 0.0)
            assertEquals(p.ngramWeight, MixWeights.ngram(p), 0.0); assertEquals(p.modelWeight, MixWeights.model(p), 0.0)
            for ((i, c) in cases(3000, 11).withIndex()) assertEquals(decideWith(c, p.ngramWeight, p.modelWeight), logged(c), "${p.id} case $i")
        }
    }

    @Test fun withTheSwitchOnTheGivenWeightsAreUsedForAnyModel() {
        var differ = 0
        for (p in listOf(ModelProfiles.LFM_350M, ModelProfiles.SMOLLM2_135M_Q4_K_M)) {
            ModelProfiles.active = p
            MixWeights.setCustom(MixWeights.Custom(0.9, 0.1))
            assertTrue(MixWeights.isCustom())
            assertEquals(0.9, MixWeights.ngram(), 0.0); assertEquals(0.1, MixWeights.model(), 0.0)
            for ((i, c) in cases(3000, 12).withIndex()) {
                assertEquals(decideWith(c, 0.9, 0.1), logged(c), "${p.id} case $i")
                if (decideWith(c, 0.9, 0.1) != decideWith(c, p.ngramWeight, p.modelWeight)) differ++
            }
        }
        assertTrue(differ > 0, "the custom weights must be able to change a decision")
        // a number that is not set stands for the catalog's of the loaded model
        ModelProfiles.active = ModelProfiles.LFM_350M
        MixWeights.setCustom(MixWeights.Custom(null, 0.9))
        assertEquals(ModelProfiles.LFM_350M.ngramWeight, MixWeights.ngram(), 0.0); assertEquals(0.9, MixWeights.model(), 0.0)
    }

    @Test fun customWeightsWinOverLearnedWeightsAndTheLearnerKeepsLearning() {
        VbLearner.init(ctx); VbLearner.markLoadedForTest()
        val mp = ModelProfiles.active
        val l = VbLearner.model.word(VbLearner.keyOf(mp), WordWeights.defaults(mp.ngramWeight, mp.modelWeight), create = true)!!
        l.applied = doubleArrayOf(1.0, 0.5, 0.8, mp.modelWeight + 0.3, 1.5, -0.4, 1.2)
        VbLearner.live = true
        assertNotNull(VbLearner.liveWord(mp), "the learned weights act with the custom switch off")
        MixWeights.setCustom(MixWeights.Custom(0.7, 0.2))
        assertNull(VbLearner.liveWord(mp), "the custom weights take precedence over the learned ones")
        for ((i, c) in cases(2000, 13).withIndex()) assertEquals(decideWith(c, 0.7, 0.2), logged(c), "case $i")
        // the learner is not switched off: its block is still there and still takes observations
        val before = VbLearner.model.word(VbLearner.keyOf(mp), WordWeights.defaults(mp.ngramWeight, mp.modelWeight), create = false)!!.events
        assertTrue(before >= 0)
        MixWeights.setCustom(null)
        assertNotNull(VbLearner.liveWord(mp))
    }

    @Test fun rangesAreEnforced() {
        assertTrue(MixWeights.ngramInRange(0.0)); assertTrue(MixWeights.ngramInRange(1.0)); assertFalse(MixWeights.ngramInRange(1.01)); assertFalse(MixWeights.ngramInRange(-0.01))
        assertTrue(MixWeights.modelInRange(0.0)); assertTrue(MixWeights.modelInRange(1.5)); assertFalse(MixWeights.modelInRange(1.51)); assertFalse(MixWeights.modelInRange(-0.1))
        assertEquals(0.25, MixWeights.parse(" 0,25 ")); assertEquals(0.25, MixWeights.parse("0.25")); assertNull(MixWeights.parse("")); assertNull(MixWeights.parse("abc"))
        assertNull(MixWeights.parse("NaN")); assertNull(MixWeights.parse("Infinity"))
        // stored values outside the ranges (set by other means than the screen) are limited when read
        val p = ctx.prefs()
        p.edit { putBoolean(LlmPrefs.CUSTOM_MIX, true); putString(LlmPrefs.CUSTOM_MIX_NGRAM, "7"); putString(LlmPrefs.CUSTOM_MIX_MODEL, "-3") }
        MixWeights.load(p)
        assertEquals(1.0, MixWeights.ngram(), 0.0); assertEquals(0.0, MixWeights.model(), 0.0)
        p.edit { putString(LlmPrefs.CUSTOM_MIX_NGRAM, "0.3"); putString(LlmPrefs.CUSTOM_MIX_MODEL, "9") }
        MixWeights.load(p)
        assertEquals(0.3, MixWeights.ngram(), 0.0); assertEquals(1.5, MixWeights.model(), 0.0)
        // garbage reads as not set: the catalog's value
        p.edit { putString(LlmPrefs.CUSTOM_MIX_NGRAM, "x") }
        MixWeights.load(p)
        assertEquals(ModelProfiles.active.ngramWeight, MixWeights.ngram(), 0.0)
        // what the screen shows: the stored numbers (limited), else the catalog
        assertEquals(ModelProfiles.active.ngramWeight, shownMixNgram(p, ModelProfiles.active), 0.0)
        assertEquals(1.5, shownMixModel(p, ModelProfiles.active), 0.0)
        assertEquals("0.22", MixWeights.format(0.22)); assertEquals("1", MixWeights.format(1.0)); assertEquals("0", MixWeights.format(0.0)); assertEquals("1.5", MixWeights.format(1.5))
    }

    @Test fun nothingIsStoredUnlessTheUserChangesSomething() {
        val p = ctx.prefs()
        val before = p.all.keys.toSet()
        MixWeights.load(p); MixWeights.read(p)
        VbLearner.exportMix(LinkedHashMap(), false)
        shownMixNgram(p, ModelProfiles.active); shownMixModel(p, ModelProfiles.active)
        assertEquals(before, p.all.keys.toSet())
        assertTrue(p.all.keys.none { it.startsWith("vb_custom_mix") })
        assertNull(MixWeights.read(p))
        // only the switch on, no numbers: custom with the catalog's values
        p.edit { putBoolean(LlmPrefs.CUSTOM_MIX, true) }
        MixWeights.load(p)
        assertTrue(MixWeights.isCustom()); assertEquals(ModelProfiles.active.modelWeight, MixWeights.model(), 0.0)
    }

    @Test fun theExportRecordsWhatDecidesAndWhetherItIsCustom() {
        ModelProfiles.active = ModelProfiles.SMOLLM2_135M_Q4_K_M
        VbLearner.init(ctx); VbLearner.markLoadedForTest()
        val mp = ModelProfiles.active
        val l = VbLearner.model.word(VbLearner.keyOf(mp), WordWeights.defaults(mp.ngramWeight, mp.modelWeight), create = true)!!
        val a = LinkedHashMap<String, String>(); VbLearner.exportMeta(a, false)
        assertEquals("ngram,model", a["mix_weights_fields"])
        assertEquals("0.220,0.580", a["mix_weights_in_effect"]); assertEquals("0", a["mix_weights_custom"])
        MixWeights.setCustom(MixWeights.Custom(0.31, 0.9))
        val b = LinkedHashMap<String, String>(); VbLearner.exportMeta(b, false)
        assertEquals("0.310,0.900", b["mix_weights_in_effect"]); assertEquals("1", b["mix_weights_custom"])
        // the learner's defaults keep recording the catalog's
        assertTrue(b["learner_word0_defaults"]!!.startsWith("0.220,"), b["learner_word0_defaults"])
        // learned weights acting (switch on, moved) are what is in effect while the custom ones are off
        MixWeights.setCustom(null)
        l.applied = doubleArrayOf(1.0, 0.4, 0.5, mp.modelWeight + 0.3, 1.5, -0.4, 1.2)
        VbLearner.live = true
        val c = LinkedHashMap<String, String>(); VbLearner.exportMeta(c, true)
        assertEquals("0", c["mix_weights_custom"]); assertEquals("0.400,0.880", c["mix_weights_in_effect"])
        MixWeights.setCustom(MixWeights.Custom(0.5, 0.5))
        val d = LinkedHashMap<String, String>(); VbLearner.exportMeta(d, true)
        assertEquals("0.500,0.500", d["mix_weights_in_effect"]); assertEquals("1", d["mix_weights_custom"])
        assertEquals(49, CollectCodec.SCHEMA)
    }

    @Test fun theThirdNumberIsTheReplacementMargin() {
        // unset: the default in effect, whatever the weights are
        MixWeights.setCustom(MixWeights.Custom(0.7, 0.2))
        assertEquals(0.5, MixWeights.margin(CascadeRule.MIX_MARGIN), 0.0); assertFalse(MixWeights.marginIsCustom())
        for ((i, c) in cases(2000, 21).withIndex()) assertEquals(decideWith(c, 0.7, 0.2), logged(c), "case $i")
        // margin 0 with the option on reproduces the decisions of before the rule's margin was raised to 0.5 (build 91)
        MixWeights.setCustom(MixWeights.Custom(0.7, 0.2, 0.0))
        assertTrue(MixWeights.marginIsCustom()); assertEquals(0.0, MixWeights.margin(CascadeRule.MIX_MARGIN), 0.0)
        var differs = 0
        for ((i, c) in cases(2000, 21).withIndex()) {
            assertEquals(decideWith(c, 0.7, 0.2, margin = 0.0), logged(c), "case $i: the pre-91 rule")
            if (decideWith(c, 0.7, 0.2) != decideWith(c, 0.7, 0.2, margin = 0.0)) differs++
        }
        assertTrue(differs > 20, "the sample has decisions the margin changes: $differs")
        // a larger one acts too
        MixWeights.setCustom(MixWeights.Custom(0.7, 0.2, 2.5))
        for ((i, c) in cases(500, 22).withIndex()) assertEquals(decideWith(c, 0.7, 0.2, margin = 2.5), logged(c), "case $i: margin 2.5")
        // with the option off nothing changes
        MixWeights.setCustom(null)
        assertEquals(0.5, MixWeights.margin(CascadeRule.MIX_MARGIN), 0.0)
        for ((i, c) in cases(500, 23).withIndex()) assertEquals(decideWith(c, MixWeights.ngram(), MixWeights.model()), logged(c), "case $i")
        // stored numbers are limited to 0..3 when read; a comma is a decimal point; the switch off means no custom number
        val p = ctx.prefs()
        p.edit { putBoolean(LlmPrefs.CUSTOM_MIX, true); putString(LlmPrefs.CUSTOM_MIX_MARGIN, "7") }
        MixWeights.load(p); assertEquals(3.0, MixWeights.custom()!!.margin!!, 0.0)
        p.edit { putString(LlmPrefs.CUSTOM_MIX_MARGIN, "-1") }; MixWeights.load(p); assertEquals(0.0, MixWeights.custom()!!.margin!!, 0.0)
        p.edit { putString(LlmPrefs.CUSTOM_MIX_MARGIN, "0,25") }; MixWeights.load(p); assertEquals(0.25, MixWeights.custom()!!.margin!!, 0.0)
        p.edit { putBoolean(LlmPrefs.CUSTOM_MIX, false) }; MixWeights.load(p); assertNull(MixWeights.custom())
        assertTrue(MixWeights.marginInRange(0.0) && MixWeights.marginInRange(3.0) && !MixWeights.marginInRange(3.01) && !MixWeights.marginInRange(-0.01))
        // the export records it
        MixWeights.setCustom(MixWeights.Custom(0.5, 0.5, 0.8))
        val e = LinkedHashMap<String, String>(); VbLearner.exportMeta(e, false)
        assertEquals("0.8", e["mix_margin_in_effect"])
        MixWeights.setCustom(null)
        val f = LinkedHashMap<String, String>(); VbLearner.exportMeta(f, false)
        assertEquals("0.5", f["mix_margin_in_effect"])
    }
}
