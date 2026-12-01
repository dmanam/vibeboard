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
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.preferences.ListPreference
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceCategory
import helium314.keyboard.settings.preferences.SwitchPreference
import kotlinx.coroutines.delay
import dev.vibeboard.llm.LlmDeveloperSection
import helium314.keyboard.settings.SettingsActivity

/**
 * "Developer": overlays and views for looking at what the keyboard decides, traces, the correction log, the key targets' tuning numbers, the language
 * model's benchmark and comparison model, and a compatibility switch. Nothing here is needed for everyday typing.
 */
@Composable
fun DeveloperScreen(onClickBack: () -> Unit) {
    val ctx = LocalContext.current
    var confirmTracePrivate by remember { mutableStateOf(false) }
    var gammaTick by remember { mutableStateOf(0) }             // bumped when the custom context weight changes, so that its rows are read again
    var editingGamma by remember { mutableStateOf(false) }
    var confirmRecommended by remember { mutableStateOf(false) }   // "Use the recommended defaults"
    remember { VbCollect.init(ctx) }
    remember { dev.vibeboard.collect.VbLearner.init(ctx) } // the learned decision weights are read in the background
    // the mode and the switch as stored (this screen may run before the keyboard has read them in this process)
    fun gammaText(): String {
        val p = ctx.prefs()
        dev.vibeboard.collect.VbLearner.learnGamma = p.getBoolean(dev.vibeboard.collect.VbLearner.PREF_LEARN_GAMMA, dev.vibeboard.collect.VbLearner.DEFAULT_LEARN_GAMMA)
        return learnedGammaText(dev.vibeboard.engine.KeyPriors.modeFrom(p))
    }
    val learnedGamma by pollWhileShown(gammaText(), 2000L) { gammaText() }
    val traceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = try { ctx.contentResolver.openOutputStream(uri)?.use { it.write(dev.vibeboard.typing.EditorTrace.export().toByteArray()) } != null } catch (_: Throwable) { false }
        Toast.makeText(ctx, if (ok) R.string.vb_data_exported else R.string.vb_data_export_failed, Toast.LENGTH_LONG).show()
    }
    SearchSettingsScreen(onClickBack = onClickBack, title = stringResource(R.string.vb_developer_title), settings = emptyList()) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))) {
                Text(stringResource(R.string.vb_developer_intro), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                PreferenceCategory(stringResource(R.string.vb_dev_cat_overlays))
                SwitchPreference(stringResource(R.string.vb_show_key_targets_title), key = dev.vibeboard.engine.KeyViz.PREF, default = dev.vibeboard.engine.KeyViz.DEFAULT,
                    description = stringResource(R.string.vb_show_key_targets_summary))
                SwitchPreference(stringResource(R.string.vb_show_key_targets_model_title), key = dev.vibeboard.engine.KeyViz.PREF_MODEL, default = dev.vibeboard.engine.KeyViz.DEFAULT_MODEL,
                    description = (if (dev.vibeboard.llm.LlmRuntime.modelInstalled(ctx)) "" else stringResource(R.string.vb_no_model_note) + "\n") + stringResource(R.string.vb_show_key_targets_model_summary),
                    enabled = dev.vibeboard.llm.LlmRuntime.modelInstalled(ctx))
                SwitchPreference(stringResource(R.string.vb_show_key_targets_exact_title), key = dev.vibeboard.engine.KeyViz.PREF_EXACT, default = dev.vibeboard.engine.KeyViz.DEFAULT_EXACT,
                    description = stringResource(R.string.vb_show_key_targets_exact_summary))
                // vibeboard: the glide between key shapes (next to the key targets setting)
                SwitchPreference(stringResource(R.string.vb_shape_glide_title), key = dev.vibeboard.engine.KeyViz.PREF_MOTION, default = dev.vibeboard.engine.KeyViz.DEFAULT_MOTION,
                    description = stringResource(R.string.vb_shape_glide_summary))
                SwitchPreference(stringResource(R.string.vb_show_posture_title), key = dev.vibeboard.engine.PostureBadge.PREF, default = dev.vibeboard.engine.PostureBadge.DEFAULT,
                    description = stringResource(R.string.vb_show_posture_summary))
                SwitchPreference(stringResource(R.string.vb_debug_overlay_title), key = CollectPrefs.DEBUG_OVERLAY, default = CollectPrefs.DEF_DEBUG_OVERLAY,
                    description = stringResource(R.string.vb_debug_overlay_summary))
                SwitchPreference(stringResource(R.string.vb_decision_inspector_title), key = dev.vibeboard.inspect.DecisionInspector.PREF, default = dev.vibeboard.inspect.DecisionInspector.DEFAULT,
                    description = stringResource(R.string.vb_decision_inspector_summary)) { on -> dev.vibeboard.inspect.DecisionInspector.apply(on) }
                PreferenceCategory(stringResource(R.string.vb_dev_cat_trace))
                SwitchPreference(stringResource(R.string.vb_debug_editor_trace_title), key = dev.vibeboard.typing.VbTypingSettings.PREF_DEBUG_EDITOR_TRACE, default = false,
                    description = stringResource(R.string.vb_debug_editor_trace_summary))
                SwitchPreference(stringResource(R.string.vb_debug_trace_private_title), key = dev.vibeboard.typing.VbTypingSettings.PREF_DEBUG_TRACE_PRIVATE, default = false,
                    description = stringResource(R.string.vb_debug_trace_private_summary),
                    allowCheckedChange = { on -> if (on) { confirmTracePrivate = true; false } else true }) // turning it on asks first
                Preference(name = stringResource(R.string.vb_debug_editor_trace_copy), description = stringResource(R.string.vb_debug_editor_trace_copy_summary), onClick = {
                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("editor trace", dev.vibeboard.typing.EditorTrace.export()))
                    Toast.makeText(ctx, R.string.vb_data_exported, Toast.LENGTH_SHORT).show()
                })
                Preference(name = stringResource(R.string.vb_debug_editor_trace_file), description = null, onClick = { traceLauncher.launch("vibeboard-editor-trace.txt") })
                Preference(name = stringResource(R.string.vb_debug_editor_trace_clear), description = stringResource(R.string.vb_debug_editor_trace_clear_summary), onClick = { dev.vibeboard.typing.EditorTrace.clear() })
                PreferenceCategory(stringResource(R.string.vb_dev_cat_corrlog))
                // vibeboard: the debug correction log (stores text: default off, its own file, never exported with the data or backed up)
                SwitchPreference(stringResource(R.string.vb_corrlog_title), key = dev.vibeboard.collect.CorrLog.PREF, default = dev.vibeboard.collect.CorrLog.DEFAULT,
                    description = stringResource(R.string.vb_corrlog_summary)) { VbCollect.refreshConfig(ctx) }
                Preference(name = stringResource(R.string.vb_corrlog_view), description = stringResource(R.string.vb_corrlog_view_summary),
                    onClick = { helium314.keyboard.settings.SettingsDestination.navigateTo(helium314.keyboard.settings.SettingsDestination.CorrectionLog) })
                PreferenceCategory(stringResource(R.string.vb_gamma_header))
                val gTick = gammaTick
                val customGammaOn = ctx.prefs().getBoolean(dev.vibeboard.engine.ContextWeight.PREF, false)   // the number rows below act only with the custom switch on
                androidx.compose.runtime.key(gTick) {
                    SwitchPreference(stringResource(R.string.vb_gamma_title), key = dev.vibeboard.engine.ContextWeight.PREF, default = false,
                        description = stringResource(R.string.vb_gamma_summary)) { on ->
                        // switching on with no number stored: the number is the value in effect now
                        val p = ctx.prefs()
                        if (on && dev.vibeboard.engine.ContextWeight.stored(p) == null) p.edit { putString(dev.vibeboard.engine.ContextWeight.PREF_VALUE, dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.KeyPriors.gammaInEffect())) }
                        dev.vibeboard.engine.ContextWeight.load(p); gammaTick++
                    }
                }
                Preference(name = stringResource(R.string.vb_gamma_value), enabled = customGammaOn,
                    description = stringResource(R.string.vb_gamma_value_summary, dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.ContextWeight.shown(ctx.prefs())),
                        dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.KeyPriors.defaultGammaNow())),
                    onClick = { editingGamma = true })
                Preference(name = stringResource(R.string.vb_gamma_reset), description = stringResource(R.string.vb_gamma_reset_summary),
                    enabled = customGammaOn || dev.vibeboard.engine.ContextWeight.stored(ctx.prefs()) != null, onClick = {
                    val p = ctx.prefs()
                    p.edit { remove(dev.vibeboard.engine.ContextWeight.PREF); remove(dev.vibeboard.engine.ContextWeight.PREF_VALUE) }
                    dev.vibeboard.engine.ContextWeight.load(p); gammaTick++
                })
                // vibeboard: the learned context weight (its own switch, off by default; docs/engine-decoder.md "Learning the context weight"), and what was learned per mode
                androidx.compose.runtime.key(gTick) {
                    SwitchPreference(stringResource(R.string.vb_learn_gamma_title), key = dev.vibeboard.collect.VbLearner.PREF_LEARN_GAMMA,
                        default = dev.vibeboard.collect.VbLearner.DEFAULT_LEARN_GAMMA, description = stringResource(R.string.vb_learn_gamma_summary)) { on ->
                        dev.vibeboard.collect.VbLearner.learnGamma = on; gammaTick++
                    }
                }
                Preference(name = stringResource(R.string.vb_learned_gamma_title), description = learnedGamma, onClick = { gammaTick++ })
                // vibeboard: the touch term with a tail (off by default; docs/engine-decoder.md "A touch term with a tail"): its own learned context weight, the other term in shadow
                androidx.compose.runtime.key(gTick) {
                    SwitchPreference(stringResource(R.string.vb_touch_tail_title), key = dev.vibeboard.engine.KeyPriors.PREF_TOUCH_TAIL,
                        default = dev.vibeboard.engine.KeyPriors.DEFAULT_TOUCH_TAIL, description = stringResource(R.string.vb_touch_tail_summary)) { on ->
                        dev.vibeboard.engine.KeyPriors.touchTail = on; dev.vibeboard.engine.KeyPriors.invalidate(); gammaTick++
                    }
                }
                // vibeboard: two comparison aids for the number-row fix of 0.3.1-rc4 (both on by default = the shipped rule; they act at once and may be removed later; docs/engine-decoder.md section 123)
                androidx.compose.runtime.key(gTick) {
                    SwitchPreference(stringResource(R.string.vb_number_row_touch_title), key = dev.vibeboard.engine.KeyPriors.PREF_NUMBER_ROW_TOUCH,
                        default = dev.vibeboard.engine.KeyPriors.DEFAULT_NUMBER_ROW_TOUCH, description = stringResource(R.string.vb_number_row_touch_summary)) { on ->
                        dev.vibeboard.engine.KeyPriors.numberRowByTouch = on; dev.vibeboard.engine.KeyPriors.invalidate(); gammaTick++
                    }
                    SwitchPreference(stringResource(R.string.vb_free_rest_limits_title), key = dev.vibeboard.engine.KeyPriors.PREF_FREE_REST_LIMITS,
                        default = dev.vibeboard.engine.KeyPriors.DEFAULT_FREE_REST_LIMITS, description = stringResource(R.string.vb_free_rest_limits_summary),
                        enabled = dev.vibeboard.engine.KeyPriors.modeFrom(ctx.prefs()) == dev.vibeboard.engine.decode.TapMode.FREE) { on ->
                        dev.vibeboard.engine.KeyPriors.freeRestLimits = on; dev.vibeboard.engine.KeyPriors.invalidate(); gammaTick++
                    }
                }
                PreferenceCategory(stringResource(R.string.vb_dev_cat_model))
                LlmDeveloperSection()
                PreferenceCategory(stringResource(R.string.vb_dev_cat_compat))
                SettingsActivity.settingsContainer[dev.vibeboard.typing.VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN]?.Preference()
                Preference(name = stringResource(R.string.vb_recommended_title), description = stringResource(R.string.vb_recommended_summary), onClick = { confirmRecommended = true })
            }
        }
    }
    if (confirmRecommended) {
        val n = dev.vibeboard.settings.DefaultsMigration.recommendedCount(ctx.prefs())
        AlertDialog(
            onDismissRequest = { confirmRecommended = false },
            text = { Text(if (n == 0) stringResource(R.string.vb_recommended_none) else ctx.resources.getQuantityString(R.plurals.vb_recommended_confirm, n, n)) },
            confirmButton = { TextButton(onClick = {
                confirmRecommended = false
                if (n > 0) { dev.vibeboard.settings.DefaultsMigration.useRecommended(ctx.prefs()); Toast.makeText(ctx, R.string.vb_recommended_done, Toast.LENGTH_LONG).show() }
            }) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { TextButton(onClick = { confirmRecommended = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    if (confirmTracePrivate)
        AlertDialog(
            onDismissRequest = { confirmTracePrivate = false },
            text = { Text(stringResource(R.string.vb_debug_trace_private_confirm)) },
            confirmButton = { TextButton(onClick = {
                confirmTracePrivate = false
                ctx.prefs().edit { putBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_DEBUG_TRACE_PRIVATE, true) }
            }) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { TextButton(onClick = { confirmTracePrivate = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    if (editingGamma) {
        helium314.keyboard.settings.dialogs.TextInputDialog(
            onDismissRequest = { editingGamma = false },
            onConfirmed = { text ->
                val v = dev.vibeboard.llm.MixWeights.parse(text)
                if (v != null && dev.vibeboard.engine.ContextWeight.inRange(v)) {
                    val p = ctx.prefs()
                    p.edit { putString(dev.vibeboard.engine.ContextWeight.PREF_VALUE, dev.vibeboard.engine.ContextWeight.format(v)) }
                    dev.vibeboard.engine.ContextWeight.load(p); gammaTick++
                }
                editingGamma = false
            },
            title = { Text(stringResource(R.string.vb_gamma_value)) },
            description = { Text(stringResource(R.string.vb_gamma_range, dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.ContextWeight.MIN), dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.ContextWeight.MAX))) },
            initialText = dev.vibeboard.engine.ContextWeight.format(dev.vibeboard.engine.ContextWeight.shown(ctx.prefs())),
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
            checkTextValid = { t -> dev.vibeboard.llm.MixWeights.parse(t)?.let { dev.vibeboard.engine.ContextWeight.inRange(it) } == true },
        )
    }
}


/** the learned context weight per mode with its evidence, next to the default and the value in effect (numbers only; docs "Learning the context weight") */
internal fun learnedGammaText(km: dev.vibeboard.engine.decode.TapMode = dev.vibeboard.engine.KeyPriors.mode): String {
    fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.2f", v)
    val sb = StringBuilder()
    for ((name, m) in listOf("Free" to dev.vibeboard.engine.decode.TapMode.FREE, "Balanced" to dev.vibeboard.engine.decode.TapMode.BALANCED, "Protected" to dev.vibeboard.engine.decode.TapMode.PROTECTED)) {
        val s = dev.vibeboard.collect.VbLearner.gammaSummary(m) ?: continue
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(name).append(": ")
        if (s.taps == 0L) { sb.append("nothing learned yet"); continue }
        sb.append(f(s.estimate)).append(" (95% interval ").append(f(s.lo)).append(" to ").append(f(s.hi)).append(") from ").append(s.taps).append(" taps; ")
        sb.append(when {
            s.inUse -> "in use: ${f(s.applied)} (it moves toward the estimate a little at a time)"
            s.coolingDown -> "the default is back for now: the learned value did worse on recent taps"
            !s.ready -> "not enough evidence yet (at least ${dev.vibeboard.engine.learn.GammaEstimator.MIN_EVIDENCE.toInt()} taps and an interval at most " +
                "${f(dev.vibeboard.engine.learn.GammaEstimator.MAX_WIDTH)} wide)"
            dev.vibeboard.engine.ContextWeight.custom() != null -> "ready, not in use (your custom number decides)"
            !dev.vibeboard.collect.VbLearner.learnGamma -> "ready, not in use (the switch is off)"
            else -> "ready"
        })
        if (s.fallbacks > 0) sb.append("; fell back to the default ").append(s.fallbacks).append(if (s.fallbacks == 1L) " time" else " times")
    }
    sb.append("\nDefault ").append(f(dev.vibeboard.engine.KeyPriors.defaultGammaNow())).append(". ")
    if (km == dev.vibeboard.engine.decode.TapMode.OFF) sb.append("Key targets are off.")
    else sb.append("In effect now (").append(km.name.lowercase().replaceFirstChar { it.uppercase() }).append("): ")
        .append(f(dev.vibeboard.engine.KeyPriors.fieldParams(km).gamma)).append(" (").append(dev.vibeboard.engine.KeyPriors.gammaSource(km)).append(")")
    return sb.toString()
}
