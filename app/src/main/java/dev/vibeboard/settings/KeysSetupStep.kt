// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import android.content.SharedPreferences
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dev.vibeboard.engine.KeyPriors
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.prefs

/**
 * The key targets choice of the setup wizard ("How should the keys adapt to you?"), between the language model step and the switch to the keyboard. Two choices, Balanced (the default,
 * preselected) and Free; they are two of the values of the one existing preference [KeyPriors.MODE_PREF] ("Settings > Typing accuracy > Key targets"), and that is the only thing the step writes.
 * Leaving the step with Balanced still chosen writes nothing, so the keyboard stays on the default and follows it if it is changed in a later release.
 */
object KeysSetup {
    const val BALANCED = "balanced"
    const val FREE = "free"

    /** the mode the keyboard has now (the default, Balanced, while nothing is stored) */
    fun current(prefs: SharedPreferences): String = KeyTargets.mode(prefs)

    /** the step is for people on Balanced or Free; anyone who already chose another mode (Off, Protected) keeps it and is not asked */
    fun offered(prefs: SharedPreferences): Boolean = current(prefs).let { it == BALANCED || it == FREE }

    /** stores [chosen] if it is Balanced or Free and not what the keyboard has now; true when something was written */
    fun apply(prefs: SharedPreferences, chosen: String): Boolean {
        if ((chosen != BALANCED && chosen != FREE) || chosen == current(prefs)) return false
        prefs.edit { putString(KeyPriors.MODE_PREF, chosen) }
        return true
    }
}

/** The wizard step: two cards with a picture and one sentence each, "Continue", and where to change it later. [header] is the step indicator; [onDone] returns to the wizard. */
@Composable
fun KeysSetupStep(header: @Composable () -> Unit = {}, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    val bg = Color(ContextCompat.getColor(ctx, R.color.setup_step_background))
    var chosen by rememberSaveable { mutableStateOf(KeysSetup.current(prefs)) }
    @Composable fun Option(mode: String, @StringRes name: Int, @StringRes text: Int, @DrawableRes picture: Int, @StringRes description: Int) {
        val on = chosen == mode
        Spacer(Modifier.height(4.dp))
        Column(
            Modifier.fillMaxWidth().selectable(selected = on, role = Role.RadioButton) { chosen = mode }
                .background(bg).border(if (on) 3.dp else 0.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent).padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = on, onClick = null)
                Text(stringResource(name), Modifier.padding(start = 8.dp))
            }
            Text(stringResource(text), Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyLarge)
            Image(painterResource(picture), stringResource(description), Modifier.fillMaxWidth(0.7f).align(Alignment.CenterHorizontally), contentScale = ContentScale.FillWidth)
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        header()
        Column(Modifier.fillMaxWidth().background(bg).padding(16.dp)) {
            Text(stringResource(R.string.vb_keys_setup_title))
            Text(stringResource(R.string.vb_keys_setup_intro), style = MaterialTheme.typography.bodyLarge)
        }
        Option(KeysSetup.BALANCED, R.string.vb_keys_setup_balanced, R.string.vb_keys_setup_balanced_text, R.drawable.setup_keys_balanced, R.string.vb_keys_setup_balanced_picture)
        Option(KeysSetup.FREE, R.string.vb_keys_setup_free, R.string.vb_keys_setup_free_text, R.drawable.setup_keys_free, R.string.vb_keys_setup_free_picture)
        Text(stringResource(R.string.vb_keys_setup_later), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        Row(
            Modifier.fillMaxWidth().clickable {
                if (KeysSetup.apply(prefs, chosen)) dev.vibeboard.collect.VbCollect.refreshConfig(ctx)
                onDone()
            }.background(bg).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { Text(stringResource(R.string.vb_keys_setup_continue), Modifier.weight(1f)) }
    }
}
