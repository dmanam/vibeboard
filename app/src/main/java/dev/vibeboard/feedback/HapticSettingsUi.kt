// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.feedback

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.R

/** What the settings screen shows about the system's vibration switches ([HapticPolicy.reason]): a note with a button to the system screen, and the Vibeboard-specific rows gray. */
object HapticSettingsUi {

    fun reasonNow(ctx: Context): HapticPolicy.Reason {
        val s = SystemHaptics.read(ctx)
        return HapticPolicy.reason(Build.VERSION.SDK_INT, s.keyboardVibration, s.touchFeedback)
    }

    /** the Vibeboard-specific haptic rows (style, strength, pattern, release, duration) are shown gray while the system decides */
    fun rowsOff(ctx: Context) = reasonNow(ctx) != HapticPolicy.Reason.NONE

    /** the system's sound and vibration screen, when the phone has one */
    fun systemIntent(ctx: Context): Intent? =
        listOf(Intent(Settings.ACTION_SOUND_SETTINGS), Intent(Settings.ACTION_SETTINGS)).firstOrNull { it.resolveActivity(ctx.packageManager) != null }

    fun reasonText(ctx: Context, reason: HapticPolicy.Reason): String? = when (reason) {
        HapticPolicy.Reason.KEYBOARD_VIBRATION_OFF -> ctx.getString(R.string.vb_haptic_note_keyboard_off)
        HapticPolicy.Reason.TOUCH_FEEDBACK_OFF -> ctx.getString(R.string.vb_haptic_note_touch_off)
        HapticPolicy.Reason.NONE -> null
    }
}

@Composable
fun HapticSystemNote() {
    val ctx = LocalContext.current
    val text = HapticSettingsUi.reasonText(ctx, HapticSettingsUi.reasonNow(ctx)) ?: return
    val intent = HapticSettingsUi.systemIntent(ctx)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        if (intent != null)
            TextButton(onClick = { try { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { } }) { Text(stringResource(R.string.vb_haptic_open_system)) }
    }
}
