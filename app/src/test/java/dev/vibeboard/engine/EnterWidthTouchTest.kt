// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.collect.Keys
import dev.vibeboard.collect.StatsStore
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real touches along the Enter / period border at each Enter width setting, with learned offsets (also random ones) in use: the border is the printed one. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodService::class, ShadowLooper::class])
class EnterWidthTouchTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val ks = KeyboardSwitcher.getInstance()
    private var t = 700_000L

    init { ks.onCreateInputView(latinIME, true); ks.reloadMainKeyboard() }

    @BeforeTest fun reset() {
        latinIME.prefs().edit { remove(Settings.PREF_VB_ENTER_WIDTH) }
        helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged(); ks.reloadMainKeyboard()
        ShadowInputMethodService.reset()
        VbCollect.data()!!.clear()
        HitEngine.reset(); HitEngine.enabled = true
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues())
    }

    private val kb get() = ks.keyboard!!
    private fun key(code: Int): Key = kb.getKey(code) ?: error("no key $code")
    private fun setting(v: Int) { latinIME.prefs().edit { putInt(Settings.PREF_VB_ENTER_WIDTH, v) }; helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged(); ks.reloadKeyboard() }

    private fun event(action: Int, x: Float, y: Float, time: Long): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 0.4f })
        return MotionEvent.obtain(time - 20, time, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    /** what a tap at keyboard x, y does: "." for the period key, "ENTER" for Enter, else the text typed */
    private fun tap(x: Float, y: Float): String {
        ShadowInputMethodService.reset()
        ShadowInputMethodService.text = "xy"; ShadowInputMethodService.selectionStart = 2; ShadowInputMethodService.selectionEnd = 2
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        val view = ks.mainKeyboardView!!
        val px = view.paddingLeft; val py = view.paddingTop
        t += 300
        view.onTouchEvent(event(MotionEvent.ACTION_DOWN, x + px, y + py, t)); t += 20
        try { view.onTouchEvent(event(MotionEvent.ACTION_UP, x + px, y + py, t)) } catch (e: NotImplementedError) { return "ENTER:" + "action" } // the shadow input connection has no editor action: that is Enter
        val text = ShadowInputMethodService.text
        return if (text == "xy.") "." else if (text == "xy") "-" else if (text.startsWith("xy ") ) "space" else "ENTER:" + text.removePrefix("xy").replace("\n", "\\n")
    }

    private fun tableWith(enterTaps: Int, periodTaps: Int, seed: Long?): OffsetTable {
        val g = VbTouch.geometryFor(kb)!!
        val stats = StatsStore(); val p = g.profile.pitch
        for (c in "qwertyuiopasdfghjklzxcvbnm") feed(stats, g, c.code, -0.1f * p, -0.1f * p, 40)
        feed(stats, g, Keys.ENTER, 0.3f * p, 0f, enterTaps); feed(stats, g, '.'.code, -0.3f * p, 0f, periodTaps)
        if (seed == null) return OffsetBuilder.build(stats, g)
        val r = Random(seed)
        return OffsetTable(g.profile.signature, g.keyTable().map { k ->
            val limit = 0.5f * minOf(k.width, k.height); KeyOffset(k.code, (r.nextFloat() * 2 - 1) * limit, (r.nextFloat() * 2 - 1) * limit, 5)
        }, emptyList())
    }

    private val out = StringBuilder()

    @Test fun theBorderBetweenPeriodAndEnterIsTheKeyBorderAtEverySetting() {
        for (s in listOf(0, 50, 100)) for (mode in listOf("none", "learned", "random")) {
            setting(s)
            when (mode) { "learned" -> HitEngine.install(tableWith(300, 300, null)); "random" -> HitEngine.install(tableWith(1, 1, 3)); else -> {} }
            val enter = key('\n'.code); val period = key('.'.code)
            val y = enter.y + enter.height * 0.5f
            val border = enter.hitBox.left.toFloat()           // the border between the two cells
            val w = kb.mOccupiedWidth
            val line = StringBuilder("setting $s ($mode): Enter ${"%.1f".format(100f * enter.hitBox.width() / w)}% of the row, border at x=${"%.0f".format(border)} of $w px (${"%.1f".format(100f * border / w)}%): ")
            var x = period.x + period.width * 0.5f
            val stop = enter.x + enter.width - 2f
            var lastKey = "."
            while (x < stop) {
                val r = tap(x, y)
                if (Math.abs(x - border) < 3f) { x += 3f; continue }
                val expected = if (x < border) "." else "ENTER"
                val got = if (r.startsWith("ENTER")) "ENTER" else r
                assertEquals(expected, got, "setting $s $mode: tap at x=$x (border $border) gave '$r'")
                if (got != lastKey) { line.append("'$lastKey' up to x=${"%.0f".format(x)}, then '$got'; "); lastKey = got }
                x += 3f
            }
            out.append(line).append('\n')
        }
        // the table at the two borders: the old (narrow) border is a period tap at the halfway and wide settings, the new border is an Enter tap
        for (s in listOf(0, 50, 100)) {
            setting(s)
            val y = key('\n'.code).y + key('\n'.code).height * 0.5f
            val w = kb.mOccupiedWidth.toFloat()
            val narrowBorder = w * 0.90f; val halfBorder = w * 0.875f; val wideBorder = w * 0.85f
            out.append("setting $s: taps at x=0.84W ${tap(wideBorder - 8, y).take(6)}, 0.86W ${tap((wideBorder + halfBorder) / 2, y).take(6)}, 0.88W ${tap(halfBorder + 8, y).take(6)}, 0.89W ${tap(w * 0.89f, y).take(6)}, 0.91W ${tap(narrowBorder + 8, y).take(6)}\n")
        }
        System.getenv("VB_EW_TAPS_OUT")?.let { File(it).writeText(out.toString()) }   // the report of every border, for reading by hand
    }
}
