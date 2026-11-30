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
import kotlin.test.assertTrue

/**
 * "Trust taps more in acronyms" through the live path (key detector -> PriorTouch -> KeyPriors.decide): with the setting off, a word typed as an acronym is decided
 * exactly as an ordinary word (every sampled point, the same key); with it on the context weight is reduced there and only there; an ordinary word, a name's initial,
 * "I", "iPhone" and an automatic capital are decided as before. A prior that is sure of one letter makes the difference visible. Synthetic numbers only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodService::class, ShadowLooper::class])
class AcroLiveTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val ks = KeyboardSwitcher.getInstance()

    init { ks.onCreateInputView(latinIME, true); ks.reloadMainKeyboard() }

    @BeforeTest fun reset() {
        ks.reloadMainKeyboard()
        ShadowInputMethodService.reset()
        VbCollect.data()!!.clear()
        HitEngine.reset(); HitEngine.enabled = true
        KeyPriors.resetForTest(); KeyViz.resetForTest(); KeyLabels.resetForTest()
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false); putString(KeyPriors.MODE_PREF, "free") }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues())
        KeyPriors.setMode(TapMode.FREE)
        AcroWord.trust = true; AcroWord.update("", CapsMode.OFF)
        KeyPriors.setTouchForTest(sig, touch())
        KeyPriors.publishForTest(KeyPriors.Snapshot(KeyPriors.currentState(), sig, peaked('n'.code), touch(), kg))
    }

    @AfterTest fun after() {
        latinIME.prefs().edit { remove(KeyPriors.MODE_PREF) }
        KeyPriors.resetForTest(); KeyPriors.setMode(KeyPriors.DEFAULT_MODE); KeyPriors.mode = TapMode.PROTECTED
        KeyViz.resetForTest(); KeyLabels.resetForTest(); HitEngine.reset()
        AcroWord.trust = AcroWord.DEFAULT; AcroWord.update("", CapsMode.OFF)
    }

    private val kb: Keyboard get() = ks.keyboard!!
    private val sig get() = VbTouch.geometryFor(kb)!!.profile.signature
    private val kg get() = ShadowTouch.keyboardGeometry(VbTouch.geometryFor(kb)!!)
    private fun touch() = TouchModel.simple(kg, 0.25, tailWeight = 0.04, tailScale = 3.0)
    private fun peaked(code: Int): KeyPrior {
        val flat = KeyPrior.flat(KeyPriorParams())
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { i -> 0.01 * flat.prob(KeyPrior.CODES[i]) + if (KeyPrior.CODES[i] == code) 0.99 else 0.0 }, 0.01, 1)
    }

    /** the key every sampled point gets through a new touch of the key detector */
    private fun tapMap(): List<Key?> {
        val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
        val out = ArrayList<Key?>()
        for (y in 0 until kb.mOccupiedHeight step 3) for (x in 0 until kb.mOccupiedWidth step 3) { d.vbRefresh(); out.add(d.detectHitKey(x, y)) }
        return out
    }

    private fun zeroMap(): List<Key?> {
        val z = KeyPriors.zeroFor(kb)!!
        val out = ArrayList<Key?>()
        for (y in 0 until kb.mOccupiedHeight step 3) for (x in 0 until kb.mOccupiedWidth step 3) {
            val stock = KeyDetector.stockKeyAt(kb, x, y)
            out.add(if (stock == null) null else KeyPriors.decideZero(z, kb, x, y, stock, stock, null))
        }
        return out
    }

    private fun differ(a: List<Key?>, b: List<Key?>) = a.indices.count { a[it] !== b[it] }
    private fun word(typed: String, start: CapsMode = CapsMode.OFF) { AcroWord.update(typed, start) }

    @Test fun withTheSettingOffAnAcronymIsDecidedExactlyLikeAnyOtherWord() {
        AcroWord.trust = false
        word("hello"); val ordinary = tapMap()
        word("LLM"); assertEquals(0, differ(tapMap(), ordinary), "off: the same key at every point")
        word("GPUs"); assertEquals(0, differ(tapMap(), ordinary))
        assertTrue(differ(ordinary, zeroMap()) > 0, "the prior changes keys (else the test proves nothing)")
    }

    @Test fun withTheSettingOnTheContextIsReducedInAnAcronymOnly() {
        word("hello"); val ordinary = tapMap()
        val zero = zeroMap()
        word("LLM"); val acro = tapMap()
        assertTrue(differ(acro, ordinary) > 0, "an acronym is decided with less context")
        assertTrue(differ(acro, zero) < differ(ordinary, zero), "closer to the decision without context")
        word("GPUs"); assertEquals(0, differ(tapMap(), acro), "the plural s: still the reduced weight")
        // not acronyms: the same map as an ordinary word
        for ((w, start) in listOf("I" to CapsMode.OFF, "Mark" to CapsMode.OFF, "iPhone" to CapsMode.OFF, "McDonald" to CapsMode.OFF, "Hello" to CapsMode.AUTO, "Lm" to CapsMode.AUTO, "LLM" to CapsMode.AUTO_LOCKED)) {
            word(w, start); assertEquals(0, differ(tapMap(), ordinary), "$w is no acronym")
        }
        word("LLM", CapsMode.AUTO); assertTrue(differ(tapMap(), ordinary) > 0, "an automatic first capital and two more: an acronym")
    }

    @Test fun theTouchNotesWhatItDid() {
        word("hello"); tapMap(); assertEquals(0, KeyPriors.takeDownAcro())
        word("LLM"); tapMap()
        val info = KeyPriors.takeDownAcro()
        assertEquals(2, info and 3, "kind capitals"); assertTrue(info and 4 != 0, "the reduced weight decided")
        AcroWord.trust = false; word("LLM"); tapMap()
        val off = KeyPriors.takeDownAcro()
        assertEquals(2, off and 3); assertEquals(0, off and 4, "setting off: the full weight decided, the shadow is counted")
    }
}
