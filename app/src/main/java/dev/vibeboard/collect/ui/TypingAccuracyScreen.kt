// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect.ui

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.ui.Alignment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.State
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.remember
import androidx.core.content.edit
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.utils.prefs
import dev.vibeboard.collect.CollectPrefs
import dev.vibeboard.collect.KeyKind
import dev.vibeboard.collect.SecureStore
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.latin.R
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.preferences.ListPreference
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceCategory
import helium314.keyboard.settings.preferences.SwitchPreference
import kotlinx.coroutines.delay
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.settings.KeyTargets
import androidx.compose.material3.Switch
import androidx.compose.runtime.collectAsState
import helium314.keyboard.latin.utils.getActivity
import helium314.keyboard.settings.SettingsActivity

/**
 * "Typing accuracy": how Vibeboard reads where the thumbs land: the key targets (off, Protected or Free) and what goes with them, the key
 * regions and space bar edge learned from the user's taps, and the key centers per posture.
 */
@Composable
fun TypingAccuracyScreen(onClickBack: () -> Unit) {
    val ctx = LocalContext.current
    remember { VbCollect.init(ctx) } // the settings can be opened before the keyboard has ever been shown
    var showCalibration by remember { mutableStateOf(false) }      // the posture calibration (docs/engine-decoder.md, "Posture")
    var confirmCalibrationDelete by remember { mutableStateOf(false) }
    val postureLine by pollWhileShown(postureSummary(), 2000L) { postureSummary() }
    SearchSettingsScreen(onClickBack = onClickBack, title = stringResource(R.string.vb_typing_accuracy_title), settings = emptyList()) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))) {
                Text(stringResource(R.string.vb_typing_accuracy_intro), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                PreferenceCategory(stringResource(R.string.vb_cat_key_targets))
                // "Key targets": which key a tap goes to. One selector for the mode; "Move key labels" is one switch for whichever mode is active (see KeyTargets)
                val prefs = ctx.prefs()
                @Suppress("UNUSED_VARIABLE") val changes = (ctx.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()?.value // composed again when a preference changed
                val keyTargetsSetting = remember { Setting(ctx, KeyPriors.MODE_PREF, R.string.vb_key_targets_title) { } }
                val modeNames = KeyTargets.modes().map { m -> stringResource(when (m) { "off" -> R.string.vb_key_targets_off; "protected" -> R.string.vb_key_targets_protected; "free" -> R.string.vb_key_targets_free
                    "balanced" -> R.string.vb_key_targets_balanced; else -> R.string.vb_key_targets_other }, m) to m }
                val keyMode = KeyTargets.mode(prefs)
                ListPreference(keyTargetsSetting, modeNames, keyMode, description = stringResource(R.string.vb_key_targets_summary)) { VbCollect.refreshConfig(ctx) }
                val keyOn = keyMode != "off"
                // which keys the targets may take area from (about the decision, not the drawing: directly under the mode)
                SwitchPreference(stringResource(R.string.vb_function_keys_title), key = dev.vibeboard.engine.FnKeys.PREF, default = dev.vibeboard.engine.FnKeys.DEFAULT,
                    description = stringResource(R.string.vb_function_keys_summary), enabled = keyOn) { VbCollect.refreshConfig(ctx) }
                // vibeboard: "Show key shapes": the outlines of the areas the keys have right now, next to the key targets (on for a fresh install since defaults generation 3)
                SwitchPreference(stringResource(R.string.vb_show_key_shapes_title), key = dev.vibeboard.engine.KeyViz.PREF_SHAPES, default = dev.vibeboard.engine.KeyViz.DEFAULT_SHAPES,
                    description = stringResource(R.string.vb_show_key_shapes_summary), enabled = keyOn)
                val symbolChoice = dev.vibeboard.engine.SymbolKeys.of(prefs.getString(dev.vibeboard.engine.SymbolPos.PREF, dev.vibeboard.engine.SymbolPos.DEFAULT))
                val labelsOn = KeyTargets.labelsOn(prefs)
                Preference(name = stringResource(R.string.vb_key_labels_title), description = stringResource(R.string.vb_key_labels_summary), enabled = keyOn,
                    onClick = { KeyTargets.setLabels(prefs, !labelsOn); VbCollect.refreshConfig(ctx) }) {
                    Switch(checked = labelsOn, enabled = keyOn, onCheckedChange = { KeyTargets.setLabels(prefs, it); VbCollect.refreshConfig(ctx) })
                }
                SwitchPreference(stringResource(R.string.vb_hints_follow_title), key = dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_PREF, default = dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_DEFAULT,
                    description = stringResource(R.string.vb_hints_follow_summary) + (if (keyOn && symbolChoice != dev.vibeboard.engine.SymbolKeys.MOVING) "\n" + stringResource(R.string.vb_symbol_keys_follow_note) else ""), enabled = keyOn && labelsOn && symbolChoice == dev.vibeboard.engine.SymbolKeys.MOVING)
                // "Long-press symbols use": which key a long press takes its symbol from (the moving keys, the learned positions without context, the printed keys); grayed while key targets are off
                val symbolSetting = remember { Setting(ctx, dev.vibeboard.engine.SymbolPos.PREF, R.string.vb_symbol_keys_title) { } }
                ListPreference(symbolSetting,
                    dev.vibeboard.engine.SymbolKeys.entries.map { k -> // the default is marked from the constant, not from the text
                        (stringResource(when (k) { dev.vibeboard.engine.SymbolKeys.MOVING -> R.string.vb_symbol_keys_moving; dev.vibeboard.engine.SymbolKeys.LEARNED -> R.string.vb_symbol_keys_learned
                            else -> R.string.vb_symbol_keys_printed }) + if (k.pref == dev.vibeboard.engine.SymbolPos.DEFAULT) " " + stringResource(R.string.vb_default_marker) else "") to k.pref },
                    dev.vibeboard.engine.SymbolPos.DEFAULT, description = stringResource(R.string.vb_symbol_keys_summary), enabled = keyOn,
                    note = if (keyOn) null else stringResource(R.string.vb_symbol_keys_off_note)) { VbCollect.refreshConfig(ctx) }
                // vibeboard: the key's own letter in its long-press menu (reaches a key a neighbor covers); the keyboard is built again
                SwitchPreference(stringResource(R.string.vb_self_popup_title), key = dev.vibeboard.layout.SelfPopup.PREF, default = dev.vibeboard.layout.SelfPopup.DEFAULT,
                    description = stringResource(R.string.vb_self_popup_summary)) { helium314.keyboard.keyboard.KeyboardLayoutSet.onKeyboardThemeChanged(); helium314.keyboard.keyboard.KeyboardSwitcher.getInstance().reloadKeyboard() } // the keyboard cache is keyed by the layout, not by this setting
                // vibeboard: sliding off a key opens its long-press menu: the switch, how far the finger must move, and whether letter keys take part (these rows used to be on the Preferences screen)
                val slideOn = prefs.getBoolean(Settings.PREF_VB_SLIDE_POPUP, Defaults.PREF_VB_SLIDE_POPUP)
                val swipeOn = prefs.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_TYPING, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_TYPING)
                SwitchPreference(stringResource(R.string.vb_slide_popup), key = Settings.PREF_VB_SLIDE_POPUP, default = Defaults.PREF_VB_SLIDE_POPUP,
                    description = stringResource(R.string.vb_slide_popup_summary) + (if (swipeOn) "\n" + stringResource(R.string.vb_slide_popup_swipe_note) else ""))
                helium314.keyboard.settings.preferences.SliderPreference(
                    name = stringResource(R.string.vb_slide_popup_distance), key = Settings.PREF_VB_SLIDE_POPUP_DISTANCE,
                    default = Defaults.PREF_VB_SLIDE_POPUP_DISTANCE,
                    range = dev.vibeboard.start.SlideOpensPopup.MIN_PERCENT.toFloat()..dev.vibeboard.start.SlideOpensPopup.MAX_PERCENT.toFloat(),
                    stepSize = dev.vibeboard.start.SlideOpensPopup.STEP_PERCENT, enabled = slideOn,
                    description = { stringResource(R.string.vb_slide_popup_distance_value, it) },
                )
                SwitchPreference(stringResource(R.string.vb_slide_popup_letters), key = Settings.PREF_VB_SLIDE_POPUP_LETTERS, default = Defaults.PREF_VB_SLIDE_POPUP_LETTERS,
                    enabled = slideOn && !swipeOn)
                // vibeboard: the button that pauses the key targets' context (the button is only shown with key targets on)
                SwitchPreference(stringResource(R.string.vb_key_targets_pause_title), key = KeyPriors.PAUSE_KEY_PREF, default = KeyPriors.PAUSE_KEY_DEFAULT,
                    description = stringResource(R.string.vb_key_targets_pause_summary), enabled = keyOn)
                SwitchPreference(stringResource(R.string.vb_key_priors_model_title), key = dev.vibeboard.engine.ModelKeyPriors.PREF, default = dev.vibeboard.engine.ModelKeyPriors.DEFAULT,
                    description = (if (dev.vibeboard.llm.LlmRuntime.modelInstalled(ctx)) "" else stringResource(R.string.vb_no_model_note) + "\n") + stringResource(R.string.vb_key_priors_model_summary),
                    enabled = keyOn && dev.vibeboard.llm.LlmRuntime.modelInstalled(ctx))
                // vibeboard: "Trust taps more in acronyms" (on by default): less context in a word typed as an acronym; the word decoder and the autocorrection leave it alone (docs section 125)
                SwitchPreference(stringResource(R.string.vb_acronym_trust_title), key = dev.vibeboard.typing.AcroWord.PREF, default = dev.vibeboard.typing.AcroWord.DEFAULT,
                    description = stringResource(R.string.vb_acronym_trust_summary)) { on -> dev.vibeboard.typing.AcroWord.trust = on }
                PreferenceCategory(stringResource(R.string.vb_cat_touch_learning))
                SwitchPreference(stringResource(R.string.vb_hit_title), key = dev.vibeboard.engine.HitEngine.PREF, default = dev.vibeboard.engine.HitEngine.DEFAULT,
                    description = stringResource(R.string.vb_hit_summary))
                val spaceEdgeSetting = remember { Setting(ctx, dev.vibeboard.engine.HitEngine.SPACE_PREF, R.string.vb_hit_space_title) { } }
                ListPreference(spaceEdgeSetting,
                    listOf("off", "cautious", "bold").map { k -> // the default is marked from the constant, not from the text
                        (stringResource(when (k) { "off" -> R.string.vb_hit_space_off; "cautious" -> R.string.vb_hit_space_cautious; else -> R.string.vb_hit_space_bold }) +
                            if (k == dev.vibeboard.engine.HitEngine.SPACE_DEFAULT) " " + stringResource(R.string.vb_default_marker) else "") to k },
                    dev.vibeboard.engine.HitEngine.SPACE_DEFAULT, description = stringResource(R.string.vb_hit_space_summary)) { VbCollect.refreshConfig(ctx) }
                SwitchPreference(stringResource(R.string.vb_offsets_in_url_title), key = dev.vibeboard.engine.KeyPriors.URL_PREF, default = dev.vibeboard.engine.KeyPriors.URL_DEFAULT,
                    description = stringResource(R.string.vb_offsets_in_url_summary))
                SwitchPreference(stringResource(R.string.vb_move_in_url_title), key = dev.vibeboard.engine.KeyPriors.URL_MOVE_PREF, default = dev.vibeboard.engine.KeyPriors.URL_MOVE_DEFAULT,
                    description = stringResource(R.string.vb_move_in_url_summary), enabled = keyOn)
                PreferenceCategory(stringResource(R.string.vb_posture_header))
                SwitchPreference(stringResource(R.string.vb_posture_touch_title), key = dev.vibeboard.collect.VbPosture.PREF, default = dev.vibeboard.collect.VbPosture.DEFAULT,
                    description = stringResource(R.string.vb_posture_touch_summary)) { on -> dev.vibeboard.collect.VbPosture.live = on }
                Text(postureLine, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                Preference(name = stringResource(R.string.vb_posture_calibrate), description = stringResource(R.string.vb_posture_calibrate_summary),
                    onClick = { showCalibration = true })
                Preference(name = stringResource(R.string.vb_posture_calibration_delete), description = stringResource(R.string.vb_posture_calibration_delete_summary),
                    onClick = { confirmCalibrationDelete = true })
            }
        }
    }
    if (showCalibration) PostureCalibrationDialog(onClose = { showCalibration = false })
    if (confirmCalibrationDelete)
        AlertDialog(
            onDismissRequest = { confirmCalibrationDelete = false },
            text = { Text(stringResource(R.string.vb_posture_calibration_delete_confirm)) },
            confirmButton = { TextButton(onClick = { confirmCalibrationDelete = false; VbCollect.data()?.stats?.clearCalibration(); VbCollect.saveSoon() }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirmCalibrationDelete = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
}
