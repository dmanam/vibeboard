// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.engine.decode.KeyPrior
import dev.vibeboard.engine.decode.KeyPriorParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.decode.TouchModel
import dev.vibeboard.shadow.ShadowTouch
import dev.vibeboard.typing.AcroWord
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.KeyDetector
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.CapsMode
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The picture is the decision inside an acronym: the key-target view (and with it the shapes and the key borders) draws the regions a tap gets NOW, and inside an acronym-like word a tap is
 * decided with the reduced context weight ("Trust taps more in acronyms"), so the picture must be drawn with it too.
 * Synthetic numbers only: a prior that is sure of one letter makes the difference visible.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodService::class, ShadowLooper::class])
class AcroPictureTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val ks = KeyboardSwitcher.getInstance()

    init { ks.onCreateInputView(latinIME, true); ks.reloadMainKeyboard() }

    @BeforeTest fun reset() {
        ShadowInputMethodService.reset()
        VbCollect.data()!!.clear()
        HitEngine.reset(); HitEngine.enabled = true
        KeyPriors.resetForTest(); KeyViz.resetForTest(); KeyLabels.resetForTest()
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false); putString(KeyPriors.MODE_PREF, "free") }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues())
        KeyPriors.setMode(TapMode.FREE)
        AcroWord.trust = true; AcroWord.update("", CapsMode.OFF)
    }

    @AfterTest fun after() {
        latinIME.prefs().edit { remove(KeyPriors.MODE_PREF) }
        KeyPriors.resetForTest(); KeyPriors.setMode(KeyPriors.DEFAULT_MODE); KeyPriors.mode = TapMode.PROTECTED
        KeyViz.resetForTest(); KeyLabels.resetForTest(); HitEngine.reset()
        helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged()
        AcroWord.trust = AcroWord.DEFAULT; AcroWord.update("", CapsMode.OFF)
    }

    private val kb: Keyboard get() = ks.keyboard!!
    private fun peaked(code: Int): KeyPrior {
        val flat = KeyPrior.flat(KeyPriorParams())
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { i -> 0.01 * flat.prob(KeyPrior.CODES[i]) + if (KeyPrior.CODES[i] == code) 0.99 else 0.0 }, 0.01, 1)
    }
    private fun snapshot(prior: KeyPrior): KeyPriors.Snapshot {
        val g = VbTouch.geometryFor(kb)!!
        val kg = ShadowTouch.keyboardGeometry(g)
        return KeyPriors.Snapshot(KeyPriors.currentState(), g.profile.signature, prior, TouchModel.simple(kg, 0.25, tailWeight = 0.04, tailScale = 3.0), kg)
    }
    private fun word(typed: String, start: CapsMode = CapsMode.OFF) { AcroWord.update(typed, start) }

    /** the key of every sampled point as the picture draws it, and as a real touch of the key detector decides it */
    private fun picture(s: KeyPriors.Snapshot): List<Key?> {
        val ov = KeyViz.labels(kb, 0, 0, HitEngine.keyHitFor(kb), s, kb.mOccupiedWidth, kb.mOccupiedHeight)
        val out = ArrayList<Key?>()
        for (y in 0 until kb.mOccupiedHeight step 2) for (x in 0 until kb.mOccupiedWidth step 2) out.add(ov.keyAt(x, y))
        return out
    }
    private fun taps(): List<Key?> {
        val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
        val out = ArrayList<Key?>()
        for (y in 0 until kb.mOccupiedHeight step 2) for (x in 0 until kb.mOccupiedWidth step 2) { d.vbRefresh(); out.add(d.detectHitKey(x, y)) }
        return out
    }
    private fun differ(a: List<Key?>, b: List<Key?>) = a.indices.count { a[it] !== b[it] }

    @Test fun thePictureIsTheDecisionInAnAcronymAndInOrdinaryWords() {
        for (c in listOf('n'.code, 32, 'x'.code, 'm'.code)) {
            val s = snapshot(peaked(c)); KeyPriors.publishForTest(s)
            for (w in listOf("hello", "LLM", "GPUs")) {
                word(w)
                assertEquals(0, differ(picture(s), taps()), "prior ${c.toChar()}, word $w: the picture is what a tap gets")
            }
        }
    }

    @Test fun theAcronymPictureIsNotTheOrdinaryOne() {
        val s = snapshot(peaked('n'.code)); KeyPriors.publishForTest(s)
        word("hello"); val ordinary = picture(s)
        word("LLM"); val acro = picture(s)
        assertTrue(differ(ordinary, acro) > 0, "the reduced context moves the borders, and the picture shows it")
        word("hello"); assertEquals(0, differ(picture(s), ordinary), "back in an ordinary word: the ordinary picture again")
        AcroWord.trust = false
        word("LLM"); assertEquals(0, differ(picture(s), ordinary), "setting off: an acronym is drawn as any word")
    }

    @Test fun theRuleKeyOfThePictureFollowsTheAcronymState() {
        word("hello"); val ordinary = KeyViz.ruleKey(kb)
        word("LLM"); val acro = KeyViz.ruleKey(kb)
        assertNotEquals(ordinary, acro, "a picture made in an ordinary word is not reused in an acronym")
        word("hello"); assertEquals(ordinary, KeyViz.ruleKey(kb))
    }

}
