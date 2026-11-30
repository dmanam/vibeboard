// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.feedback

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Which key vibration the keyboard uses, from the system's switches (Android 15 and later; below that, or when a switch cannot be read, nothing changes from before).
 *
 * The system has two switches that matter: "Keyboard vibration" (settings key `keyboard_vibration_enabled`) governs the system's own keyboard haptic (a View's
 * performHapticFeedback from the keyboard's window), and "Touch feedback" (`haptic_feedback_enabled`, with the touch intensity) governs the custom effects an app builds
 * itself (Vibeboard's styles, a vibration of a chosen duration): the system drops those when touch feedback is off. So:
 *  - the keyboard's own "Vibrate on keypress" switch, and "do not disturb" with "Vibrate in do not disturb mode", stay the first conditions: NONE;
 *  - Keyboard vibration off: NONE (no vibration on key presses in any style);
 *  - Keyboard vibration on, Touch feedback off: SYSTEM, the system's standard keyboard haptic (the custom styles would be dropped);
 *  - both on, or the state unknown, or before Android 15: CUSTOM, Vibeboard's styles as configured.
 * Pure functions: unit tested as a table; the settings screen reads [reason] for its note and its disabled rows.
 */
object HapticPolicy {
    const val FIRST_API = 35   // Android 15: the "Keyboard vibration" switch

    enum class Mode { NONE, CUSTOM, SYSTEM }
    enum class Reason { NONE, KEYBOARD_VIBRATION_OFF, TOUCH_FEEDBACK_OFF }

    /** why the Vibeboard-specific haptic rows are inactive (and what the keyboard does instead), NONE when they work as configured */
    @JvmStatic fun reason(api: Int, keyboardVibration: Boolean?, touchFeedback: Boolean?): Reason = when {
        api < FIRST_API || keyboardVibration == null -> Reason.NONE
        !keyboardVibration -> Reason.KEYBOARD_VIBRATION_OFF
        touchFeedback == false -> Reason.TOUCH_FEEDBACK_OFF
        else -> Reason.NONE
    }

    @JvmStatic fun decide(api: Int, ownSwitch: Boolean, doNotDisturb: Boolean, vibrateInDnd: Boolean, keyboardVibration: Boolean?, touchFeedback: Boolean?): Mode {
        if (!ownSwitch || (doNotDisturb && !vibrateInDnd)) return Mode.NONE
        return when (reason(api, keyboardVibration, touchFeedback)) {
            Reason.KEYBOARD_VIBRATION_OFF -> Mode.NONE
            Reason.TOUCH_FEEDBACK_OFF -> Mode.SYSTEM
            Reason.NONE -> Mode.CUSTOM
        }
    }
}

/**
 * The system's vibration switches, read by their string names from Settings.System (no hidden API), never throwing: a refused read gives "unknown" and everything stays as before.
 * The values are kept while the keyboard is shown ([register] / [unregister] in LatinIME.onWindowShown / onWindowHidden, a ContentObserver for the changes).
 */
object SystemHaptics {
    const val KEY_KEYBOARD_VIBRATION = "keyboard_vibration_enabled"
    const val KEY_TOUCH_INTENSITY = "haptic_feedback_intensity"

    class State(val keyboardVibration: Boolean?, val touchFeedback: Boolean?)

    @Volatile private var cached = State(null, null)
    private var observer: ContentObserver? = null

    @JvmStatic fun keyboardVibration(): Boolean? = cached.keyboardVibration
    @JvmStatic fun touchFeedback(): Boolean? = cached.touchFeedback

    /** the state now; unknown (null, null) before Android 15 or when the system refuses the read */
    @JvmStatic fun read(ctx: Context, api: Int = Build.VERSION.SDK_INT): State {
        if (api < HapticPolicy.FIRST_API) return State(null, null)
        return try {
            val cr = ctx.contentResolver
            val kv = Settings.System.getInt(cr, KEY_KEYBOARD_VIBRATION, 1) != 0   // absent: on
            val touchOn = Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0 &&
                    Settings.System.getInt(cr, KEY_TOUCH_INTENSITY, -1) != 0       // intensity "off" is 0 where the system has the setting
            State(kv, touchOn)
        } catch (_: Throwable) { State(null, null) }
    }

    @Synchronized @JvmStatic fun refresh(ctx: Context) { cached = read(ctx) }

    @Synchronized @JvmStatic fun register(ctx: Context) {
        try {
            refresh(ctx)
            if (observer != null || Build.VERSION.SDK_INT < HapticPolicy.FIRST_API) return
            val o = object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(selfChange: Boolean) { refresh(ctx) } }
            val cr = ctx.contentResolver
            for (name in listOf(KEY_KEYBOARD_VIBRATION, Settings.System.HAPTIC_FEEDBACK_ENABLED, KEY_TOUCH_INTENSITY))
                cr.registerContentObserver(Settings.System.getUriFor(name), false, o)
            observer = o
        } catch (_: Throwable) { }
    }

    @Synchronized @JvmStatic fun unregister(ctx: Context) {
        try { observer?.let { ctx.contentResolver.unregisterContentObserver(it) } } catch (_: Throwable) { }
        observer = null
    }
}
