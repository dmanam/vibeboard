// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.feedback

import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.vibeboard.feedback.HapticPolicy.Mode
import dev.vibeboard.feedback.HapticPolicy.Reason
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which key vibration is used: the own switch and do-not-disturb first, then the system's Keyboard vibration and Touch feedback (Android 15 and later). */
@RunWith(RobolectricTestRunner::class)
class HapticPolicyTest {
    private class Case(val api: Int, val own: Boolean, val dnd: Boolean, val inDnd: Boolean, val kv: Boolean?, val tf: Boolean?, val want: Mode, val reason: Reason)

    private val cases = buildList {
        // Android 15 and later: the four combinations of the two system switches, own switch on, no do-not-disturb
        for (api in listOf(35, 36)) {
            add(Case(api, true, false, false, true, true, Mode.CUSTOM, Reason.NONE))                    // both on: Vibeboard's styles as configured
            add(Case(api, true, false, false, true, false, Mode.SYSTEM, Reason.TOUCH_FEEDBACK_OFF))      // touch feedback off: the system's standard keyboard haptic
            add(Case(api, true, false, false, false, true, Mode.NONE, Reason.KEYBOARD_VIBRATION_OFF))    // keyboard vibration off: nothing
            add(Case(api, true, false, false, false, false, Mode.NONE, Reason.KEYBOARD_VIBRATION_OFF))
            // the own switch is the first condition in every case
            for (kv in listOf(true, false)) for (tf in listOf(true, false)) add(Case(api, false, false, false, kv, tf, Mode.NONE, if (!kv) Reason.KEYBOARD_VIBRATION_OFF else if (!tf) Reason.TOUCH_FEEDBACK_OFF else Reason.NONE))
            // do not disturb: no vibration unless "Vibrate in do not disturb mode" is on
            add(Case(api, true, true, false, true, true, Mode.NONE, Reason.NONE))
            add(Case(api, true, true, false, true, false, Mode.NONE, Reason.TOUCH_FEEDBACK_OFF))
            add(Case(api, true, true, true, true, true, Mode.CUSTOM, Reason.NONE))
            add(Case(api, true, true, true, true, false, Mode.SYSTEM, Reason.TOUCH_FEEDBACK_OFF))
            add(Case(api, true, true, true, false, true, Mode.NONE, Reason.KEYBOARD_VIBRATION_OFF))
            // a system state that could not be read: as before
            add(Case(api, true, false, false, null, null, Mode.CUSTOM, Reason.NONE))
            add(Case(api, true, false, false, null, false, Mode.CUSTOM, Reason.NONE))
            add(Case(api, true, false, false, true, null, Mode.CUSTOM, Reason.NONE))                    // keyboard vibration on, touch feedback unknown: the styles as configured
        }
        // before Android 15 everything stays as today, whatever the values say
        for (api in listOf(26, 30, 33, 34)) for (kv in listOf(true, false, null)) for (tf in listOf(true, false, null)) {
            add(Case(api, true, false, false, kv, tf, Mode.CUSTOM, Reason.NONE))
            add(Case(api, false, false, false, kv, tf, Mode.NONE, Reason.NONE))
            add(Case(api, true, true, false, kv, tf, Mode.NONE, Reason.NONE))
            add(Case(api, true, true, true, kv, tf, Mode.CUSTOM, Reason.NONE))
        }
    }

    @Test fun theTable() {
        for (c in cases) {
            assertEquals(c.want, HapticPolicy.decide(c.api, c.own, c.dnd, c.inDnd, c.kv, c.tf), "api ${c.api} own ${c.own} dnd ${c.dnd}/${c.inDnd} keyboard ${c.kv} touch ${c.tf}")
            assertEquals(c.reason, HapticPolicy.reason(c.api, c.kv, c.tf), "reason: api ${c.api} keyboard ${c.kv} touch ${c.tf}")
        }
        assertTrue(cases.size > 150, "cases: ${cases.size}")
    }

    @Test fun theSettingsScreenAndTheKeyboardAgree() {
        // the rows are gray exactly when the policy is not "custom styles as configured" for a keyboard whose own switch is on and no do-not-disturb
        for (api in listOf(34, 35)) for (kv in listOf(true, false, null)) for (tf in listOf(true, false, null)) {
            val mode = HapticPolicy.decide(api, true, false, false, kv, tf)
            assertEquals(mode != Mode.CUSTOM, HapticPolicy.reason(api, kv, tf) != Reason.NONE, "api $api keyboard $kv touch $tf")
        }
    }

    // ---- reading the system's switches

    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun put(kv: Int?, touch: Int?, intensity: Int?) {
        val cr = ctx.contentResolver
        fun p(k: String, v: Int?) { if (v != null) Settings.System.putInt(cr, k, v) else Settings.System.putString(cr, k, null) }
        p(SystemHaptics.KEY_KEYBOARD_VIBRATION, kv); p(Settings.System.HAPTIC_FEEDBACK_ENABLED, touch); p(SystemHaptics.KEY_TOUCH_INTENSITY, intensity)
    }

    @Test fun beforeAndroid15NothingIsRead() {
        put(0, 0, 0)
        val s = SystemHaptics.read(ctx, api = 34)
        assertNull(s.keyboardVibration); assertNull(s.touchFeedback)
    }

    @Test fun onAndroid15TheSwitchesAreRead() {
        put(null, null, null)   // nothing stored: keyboard vibration on (absent = on), touch feedback on
        SystemHaptics.read(ctx, api = 35).let { assertEquals(true, it.keyboardVibration); assertEquals(true, it.touchFeedback) }
        put(0, 1, null); SystemHaptics.read(ctx, api = 35).let { assertEquals(false, it.keyboardVibration); assertEquals(true, it.touchFeedback) }
        put(1, 0, null); SystemHaptics.read(ctx, api = 36).let { assertEquals(true, it.keyboardVibration); assertEquals(false, it.touchFeedback) }
        put(1, 1, 0); SystemHaptics.read(ctx, api = 35).let { assertEquals(false, it.touchFeedback, "touch intensity off counts as touch feedback off") }
        put(1, 1, 2); SystemHaptics.read(ctx, api = 35).let { assertEquals(true, it.touchFeedback) }
    }
}
