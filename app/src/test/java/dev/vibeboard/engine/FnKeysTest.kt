// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.engine.decode.KeyOutlines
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
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Key targets over function keys" on the real keyboard (synthetic priors): off it changes nothing, on only the function keys' cells, and the picture is the decision. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodService::class, ShadowLooper::class])
class FnKeysTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val ks = KeyboardSwitcher.getInstance()
    private var t = 500_000L

    init { ks.onCreateInputView(latinIME, true); ks.reloadMainKeyboard() }

    @BeforeTest fun reset() {
        latinIME.prefs().edit { putBoolean(Settings.PREF_SHOW_EMOJI_KEY, true) }   // an install made before generation 2 has it off
        helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged(); ks.reloadMainKeyboard()
        ShadowInputMethodService.reset()
        VbCollect.data()!!.clear()
        HitEngine.reset(); HitEngine.enabled = true
        KeyPriors.resetForTest(); KeyViz.resetForTest(); KeyLabels.resetForTest(); FnKeys.resetForTest()
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false); remove(FnKeys.PREF) }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues())
        KeyPriors.setMode(TapMode.BALANCED)
    }

    @AfterTest fun after() {
        KeyPriors.resetForTest(); KeyPriors.setMode(KeyPriors.DEFAULT_MODE); KeyPriors.mode = TapMode.PROTECTED
        KeyViz.resetForTest(); KeyLabels.resetForTest(); HitEngine.reset(); FnKeys.resetForTest(); latinIME.prefs().edit { remove(FnKeys.PREF); remove(Settings.PREF_SHOW_EMOJI_KEY) }
        helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged()
    }

    private val kb: Keyboard get() = ks.keyboard!!
    private fun key(code: Int): Key = kb.sortedKeys.first { it.code == code }
    private fun peaked(code: Int): KeyPrior {
        val flat = KeyPrior.flat(KeyPriorParams())
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { i -> 0.05 * flat.prob(KeyPrior.CODES[i]) + if (KeyPrior.CODES[i] == code) 0.95 else 0.0 }, 0.05, 1)
    }
    private fun snapshot(prior: KeyPrior): KeyPriors.Snapshot {
        val kg = ShadowTouch.keyboardGeometry(VbTouch.geometryFor(kb)!!)
        return KeyPriors.Snapshot(KeyPriors.currentState(), VbTouch.geometryFor(kb)!!.profile.signature, prior, TouchModel.simple(kg, 0.25, tailWeight = 0.04, tailScale = 3.0), kg)
    }
    private fun map(): Map<Pair<Int, Int>, Key> {
        val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
        val out = HashMap<Pair<Int, Int>, Key>()
        for (y in 0 until kb.mOccupiedHeight step 2) for (x in 0 until kb.mOccupiedWidth step 2) { d.vbRefresh(); d.detectHitKey(x, y)?.let { out[x to y] = it } }
        return out
    }
    private fun stock(x: Int, y: Int) = KeyDetector.stockKeyAt(kb, x, y)!!

    @Test fun offByDefaultAndTheKeyIsStable() { assertFalse(FnKeys.DEFAULT); assertEquals("vb_function_key_targets", FnKeys.PREF); assertFalse(FnKeys.on) }

    @Test fun theSettingIsRead() {
        latinIME.prefs().edit { putBoolean(FnKeys.PREF, true) }
        VbCollect.refreshConfig(latinIME)
        assertTrue(FnKeys.on)
        latinIME.prefs().edit { putBoolean(FnKeys.PREF, false) }
        VbCollect.refreshConfig(latinIME)
        assertFalse(FnKeys.on)
    }

    @Test fun onlyTheFunctionKeysCellsChangeAndOnlyWithTheOptionOn() {
        assertTrue(kb.sortedKeys.any { it.code == KeyCode.EMOJI }, "the layout has an emoji key")
        val took = HashSet<Int>()
        for (mode in listOf(TapMode.PROTECTED, TapMode.BALANCED, TapMode.FREE)) for (c in "x a.m".map { it.code } + ','.code) {
            KeyPriors.setMode(mode)
            KeyPriors.publishForTest(snapshot(peaked(c)))
            FnKeys.on = false; val off = map()
            FnKeys.on = true; val on = map()
            for ((p, k) in off) {
                val s = stock(p.first, p.second)
                if (FnKeys.kindOf(s.code) == null) assertEquals(k, on[p], "$mode: a cell that is no function key's changed at $p")
                else {
                    assertEquals(s, k, "$mode: off, a function key lost $p")
                    if (on[p] !== s) { took.add(s.code); assertTrue(VbTouch.mapKey(on[p]!!.code).let { Character.isLetter(it) || it == 32 || it == 44 || it == 46 }) }
                }
            }
            for (s in kb.sortedKeys) if (FnKeys.kindOf(s.code) != null) { val m = s.x + s.width / 2 to s.y + s.height / 2; assertEquals(s, on[m.first / 2 * 2 to m.second / 2 * 2], "$mode: the middle of ${s.code}") }
        }
        assertTrue(took.containsAll(listOf(KeyCode.EMOJI, KeyCode.SHIFT, KeyCode.DELETE, KeyCode.SYMBOL_ALPHA)), "function keys that lost area: $took")
    }

    @Test fun withoutAPriorNothingChanges() {
        FnKeys.on = false; val off = map()
        FnKeys.on = true
        assertEquals(off, map())
    }

    /** "Trust taps more in acronyms": a touch on a function key is decided with the reduced context weight too, and is not compared with the full one */
    @Test fun inAnAcronymAFunctionKeyGivesUpLess() {
        try {
            FnKeys.on = true; AcroWord.trust = true
            KeyPriors.publishForTest(snapshot(peaked('x'.code)))
            fun taken(m: Map<Pair<Int, Int>, Key>) = m.filter { (p, k) -> FnKeys.kindOf(stock(p.first, p.second).code) != null && k.code == 'x'.code }.keys
            AcroWord.update("hello", CapsMode.OFF); val ordinary = taken(map())
            AcroWord.update("LLM", CapsMode.OFF); val acronym = taken(map())
            assertTrue(ordinary.isNotEmpty())
            assertTrue(acronym.size < ordinary.size && ordinary.containsAll(acronym), "${acronym.size} of ${ordinary.size}")
            val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
            for (p in ordinary) {
                KeyPriors.takeDownAcro(); d.vbRefresh(); d.detectHitKey(p.first, p.second)
                assertEquals(6, KeyPriors.takeDownAcro(), "capitals, decided with the reduced weight, not compared")
            }
            val s = snapshot(peaked('x'.code)); KeyPriors.publishForTest(s)
            val w = kb.mOccupiedWidth; val h = kb.mOccupiedHeight
            val ov = KeyViz.labels(kb, 0, 0, HitEngine.keyHitFor(kb), s, w, h)
            var differ = 0
            for (y in 0 until h) for (x in 0 until w) { d.vbRefresh(); if (d.detectHitKey(x, y) !== ov.keyAt(x, y)) differ++ }
            assertEquals(0, differ, "overlay pixels different from the tap decision")
            AcroWord.trust = false
            assertEquals(ordinary, taken(map()), "the setting off: as in any other word")
        } finally { AcroWord.trust = AcroWord.DEFAULT; AcroWord.update("", CapsMode.OFF) }
    }

    @Test fun thePictureIsTheDecision() {
        FnKeys.on = true
        for (c in listOf(32, 'x'.code, 'm'.code)) {
            val s = snapshot(peaked(c)); KeyPriors.publishForTest(s)
            val w = kb.mOccupiedWidth; val h = kb.mOccupiedHeight
            val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
            val ov = KeyViz.labels(kb, 0, 0, HitEngine.keyHitFor(kb), s, w, h)
            var differ = 0
            for (y in 0 until h) for (x in 0 until w) { d.vbRefresh(); if (d.detectHitKey(x, y) !== ov.keyAt(x, y)) differ++ }
            assertEquals(0, differ, "overlay pixels different from the tap decision")
            assertTrue(KeyViz.borders(kb, 0, 0, HitEngine.keyHitFor(kb), s, w, h).lines.isNotEmpty())
        }
        // with key borders: a function key's pixel goes to the letter it was given to, a key that is no function key's as before
        val movers = { l: Int -> l == 1 }; val gives = { l: Int -> l == 2 }
        assertEquals(1, KeyOutlines.partition(2, 1, movers, gives)); assertEquals(3, KeyOutlines.partition(3, 1, movers, gives)); assertEquals(2, KeyOutlines.partition(2, 3, movers, gives))
    }

    private fun event(action: Int, x: Float, y: Float, time: Long): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 0.4f })
        return MotionEvent.obtain(time - 20, time, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }
    private fun touch(x: Int, y: Int, prior: KeyPrior?) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        if (prior != null) KeyPriors.publishForTest(snapshot(prior))
        val view = ks.mainKeyboardView!!
        t += 2000
        view.onTouchEvent(event(MotionEvent.ACTION_DOWN, x + view.paddingLeft.toFloat(), y + view.paddingTop.toFloat(), t)); t += 30
        view.onTouchEvent(event(MotionEvent.ACTION_UP, x + view.paddingLeft.toFloat(), y + view.paddingTop.toFloat(), t))
        ShadowLooper.runUiThreadTasks()
    }
    private fun counter(name: String) = VbCollect.data()!!.stats.counterTotal(FnKeys.PREFIX + name)

    @Test fun aTapOnTheEdgeOfTheEmojiKeyTypesTheLikelySpaceAndOneInTheMiddleIsEmoji() {
        FnKeys.on = true
        val e = key(KeyCode.EMOJI); val bar = key(32)
        val x = if (bar.x > e.x) e.x + e.width - 1 else e.x + 1
        val y = e.y + e.height / 2
        ShadowInputMethodService.text = "xy"; ShadowInputMethodService.selectionStart = 2; ShadowInputMethodService.selectionEnd = 2
        touch(x, y, peaked(32))
        assertTrue(ShadowInputMethodService.text.startsWith("xy "), "'${ShadowInputMethodService.text}'")
        assertEquals(KeyboardElement.ALPHABET, kb.mId.element.let { if (it.isAlphabet) KeyboardElement.ALPHABET else it })
        assertEquals(1L, counter("all.inside"))
        // the next key stays: the touch was a slip
        val a = key('a'.code); touch(a.x + a.width / 2, a.y + a.height / 2, peaked('a'.code))
        assertEquals(1L, counter("emoji.inside.taken_kept"))
    }

    @Test fun aShiftUndoneAtOnceIsCountedAsASlipAndLearnedFrom() {
        FnKeys.on = true
        val s = key(KeyCode.SHIFT); val x = s.x + s.width / 2; val y = s.y + s.height / 2
        touch(x, y, peaked('e'.code)); touch(x, y, peaked('e'.code))
        val z = key('z'.code); touch(z.x + z.width / 2, z.y + z.height / 2, peaked('z'.code))
        assertEquals(1L, counter("shift.inside.slip"), VbCollect.data()!!.stats.counterSums(FnKeys.PREFIX).toString())
        val before = FnKeys.rates.share(dev.vibeboard.engine.decode.FunctionKeys.Kind.SHIFT, false)
        VbCollect.data()!!.stats.count(1, FnKeys.PREFIX + "all.inside", 5000)
        FnKeys.load(VbCollect.data()!!.stats.counterSums(FnKeys.PREFIX))
        assertTrue(FnKeys.rates.share(dev.vibeboard.engine.decode.FunctionKeys.Kind.SHIFT, false) < before)
    }

    @Test fun offNothingIsCounted() {
        val e = key(KeyCode.SHIFT); touch(e.x + e.width / 2, e.y + e.height / 2, peaked('e'.code))
        assertTrue(VbCollect.data()!!.stats.counterSums(FnKeys.PREFIX).isEmpty())
    }
}
