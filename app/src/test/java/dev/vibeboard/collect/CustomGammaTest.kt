// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.settings.oldDefaults
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.engine.ContextWeight
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Custom context weight" (dev.vibeboard.engine.ContextWeight): off is exactly the decision without it, on is the given gamma, precedence, range, export. */
@RunWith(RobolectricTestRunner::class)
class CustomGammaTest {
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()

    @BeforeTest fun setUp() {
        Keep.resetForTest(); VbLearner.resetForTest(); VbLearner.inlineForTest = true; VbLearner.lockedForTest = false
        ContextWeight.setCustom(null); ctx.prefs().edit { clear(); oldDefaults() }; KeyPriors.mode = TapMode.FREE; VbLearner.learnGamma = false; KeyPriors.touchTail = false; KeyPriors.numberRowByTouch = KeyPriors.DEFAULT_NUMBER_ROW_TOUCH; KeyPriors.freeRestLimits = KeyPriors.DEFAULT_FREE_REST_LIMITS
    }
    @AfterTest fun tearDown() { ContextWeight.setCustom(null); VbLearner.live = false; VbLearner.resetForTest(); KeyPriors.mode = TapMode.PROTECTED }

    private fun setOn(v: String?) { ctx.prefs().edit { putBoolean(ContextWeight.PREF, true); if (v != null) putString(ContextWeight.PREF_VALUE, v) }; ContextWeight.load(ctx.prefs()) }

    @Test fun offIsExactlyTheDecisionWithoutTheSetting() {
        assertNull(ContextWeight.custom())
        ctx.prefs().edit { putString(ContextWeight.PREF_VALUE, "1.7") }   // a number without the switch does nothing
        ContextWeight.load(ctx.prefs()); assertNull(ContextWeight.custom())
        assertTrue(KeyPriors.fieldParams(TapMode.FREE) === KeyPriors.FIELD_FREE)
        assertTrue(KeyPriors.fieldParams(TapMode.PROTECTED) === KeyPriors.FIELD_PROTECTED)
        // and those are main's parameters (the plain term's starting weight of each mode, KeyPriors.defaultGamma), so the decisions are main's (engine test ContextGammaDecisionTest compares them on a large sample)
        for (m in listOf(TapMode.FREE, TapMode.PROTECTED)) {
            val a = KeyPriors.fieldParams(m); val b = TapFieldParams.of(m, KeyPriors.defaultGamma(m, false))!!
            assertEquals(b.gamma, a.gamma, 0.0); assertEquals(b.capNats, a.capNats, 0.0); assertEquals(b.core, a.core, 0.0); assertEquals(b.reach, a.reach, 0.0)
            assertEquals(b.minProb, a.minProb, 0.0); assertEquals(b.spaceFloor, a.spaceFloor, 0.0); assertEquals(b.minSigma, a.minSigma, 0.0)
            assertEquals(b.maxSigma, a.maxSigma, 0.0); assertEquals(b.walls, a.walls); assertEquals(b.maxAxisRatio, a.maxAxisRatio, 0.0)
        }
    }

    @Test fun onIsTheGivenGammaInBothModesAndNothingElseChanges() {
        setOn("1.0")
        assertEquals(1.0, ContextWeight.custom()!!, 0.0)
        for (m in listOf(TapMode.FREE, TapMode.PROTECTED)) {
            val a = KeyPriors.fieldParams(m); val b = TapFieldParams.of(m, 1.0)!!
            assertEquals(1.0, a.gamma, 0.0); assertEquals(b.capNats, a.capNats, 0.0); assertEquals(b.core, a.core, 0.0); assertEquals(b.spaceFloor, a.spaceFloor, 0.0)
        }
    }

    @Test fun customWinsOverTheLearnedValueWhichKeepsLearning() {
        // (the learned value's own precedence and switch: GammaLearnTest)
        VbLearner.learnGamma = true; VbLearner.markLoadedForTest()
        setOn("1.3")
        assertEquals(1.3, KeyPriors.fieldParams(TapMode.FREE).gamma, 0.0)
        assertEquals(1.3, KeyPriors.fieldParams(TapMode.PROTECTED).gamma, 0.0)
        VbLearner.observeTap(dev.vibeboard.engine.learn.GammaTap(0.5, 0.0, -1.0), 2, 1.3, TapMode.FREE); assertEquals(1L, VbLearner.model.gammaFree.taps)   // it keeps learning
        ctx.prefs().edit { putBoolean(ContextWeight.PREF, false) }; ContextWeight.load(ctx.prefs())
        assertEquals(KeyPriors.GAMMA_PLAIN_FREE, KeyPriors.fieldParams(TapMode.FREE).gamma, 0.0)   // one tap is no evidence: the default
        VbLearner.learnGamma = false
    }

    @Test fun rangeValueInEffectAndExport() {
        // the value shown before anything is stored is the one in effect (the mode's default here)
        assertEquals(KeyPriors.gammaInEffect(), ContextWeight.shown(ctx.prefs()), 0.0)
        setOn("3.5"); assertEquals(2.0, ContextWeight.custom()!!, 0.0)   // limited to 0..2
        setOn("-1"); assertEquals(0.0, ContextWeight.custom()!!, 0.0)
        setOn("junk"); assertNull(ContextWeight.custom())
        assertTrue(ContextWeight.inRange(0.0) && ContextWeight.inRange(2.0) && !ContextWeight.inRange(2.01) && !ContextWeight.inRange(-0.01))
        var m = HashMap<String, String>(); VbLearner.exportMeta(m, false)
        assertEquals(String.format(java.util.Locale.ROOT, "%.3f", KeyPriors.gammaInEffect()), m["key_gamma_in_effect"]); assertEquals("0", m["key_gamma_custom"])
        setOn("1.25")
        m = HashMap(); VbLearner.exportMeta(m, false)
        assertEquals("1.250", m["key_gamma_in_effect"]); assertEquals("1", m["key_gamma_custom"])
        assertEquals(dev.vibeboard.engine.decode.KeyDecision.VERSION.toString(), m["key_decision_version"])
        assertTrue(KeyPriors.gammaNote().endsWith("1.25 (custom)"))
        ctx.prefs().edit { putBoolean(ContextWeight.PREF, false) }; ContextWeight.load(ctx.prefs())
        assertEquals(" | gamma " + String.format(java.util.Locale.ROOT, "%.2f", KeyPriors.gammaInEffect()) + " (default)", KeyPriors.gammaNote())
    }
}
