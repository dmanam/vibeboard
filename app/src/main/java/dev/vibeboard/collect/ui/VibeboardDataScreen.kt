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
import dev.vibeboard.llm.LlmPrefs
import dev.vibeboard.llm.rememberLiveImport

/**
 * "Your data and privacy": what is measured for tuning, what is stored, what was learned from the user, and the ways to erase it.
 * (The key-target rows are on "Typing accuracy", the debug views and traces on "Developer".)
 */
@Composable
fun VibeboardDataScreen(onClickBack: () -> Unit) {
    val ctx = LocalContext.current
    var confirmErase by remember { mutableStateOf(false) }
    val inst = rememberLiveImport().installed   // the default of the model measurement switch: on once a model is imported
    remember { VbCollect.init(ctx) } // the settings can be opened before the keyboard has ever been shown
    remember { dev.vibeboard.typing.CapsStore.init(ctx) } // vibeboard: the learned capitals are read in the background
    val swipeFit by pollWhileShown(dev.vibeboard.swipe.SwipeTyping.personalSwipes, 2000L) { dev.vibeboard.swipe.SwipeTyping.personalSwipes }
    val capsCount by pollWhileShown(dev.vibeboard.typing.LearnedCapitals.learnedCount(), 2000L) { dev.vibeboard.typing.LearnedCapitals.learnedCount() }
    remember { dev.vibeboard.personal.VbPersonal.init(ctx) } // vibeboard: the personal store is read in the background
    var confirmPersonalForget by remember { mutableStateOf(false) }
    var showSlips by remember { mutableStateOf(false) }             // vibeboard: the one-time clean-up of learned words that look like slips (docs/engine-decoder.md, "Learning with doubt")
    var showLearned by remember { mutableStateOf(false) }          // vibeboard: the list of what the keyboard has learned
    var confirmCaps by remember { mutableStateOf(false) }          // vibeboard: every irreversible delete asks first
    var confirmRecentHours by remember { mutableStateOf(0) }       // 0: none asked, 1 or 24: the hours to forget
    var askPersonalDelete by remember { mutableStateOf(false) }
    remember { dev.vibeboard.collect.VbLearner.init(ctx) } // vibeboard: the learned decision weights are read in the background
    var confirmLearnerReset by remember { mutableStateOf(false) }
    val swipeLearners by pollWhileShown(dev.vibeboard.collect.VbLearner.swipeSummaries(), 2000L) { dev.vibeboard.collect.VbLearner.swipeSummaries() }
    val learner by pollWhileShown(dev.vibeboard.collect.VbLearner.summary(), 2000L) { dev.vibeboard.collect.VbLearner.summary() }
    val personalCounts by pollWhileShown(dev.vibeboard.personal.VbPersonal.counts(), 2000L) { dev.vibeboard.personal.VbPersonal.counts() }
    val status by pollWhileShown(VbCollect.status(), 2000L) { VbCollect.status() }
    val battery by pollWhileShown(emptyList<String>(), 5000L) { VbCollect.batteryLines() }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        Thread {
            val ok = try {
                dev.vibeboard.collect.SaveHub.flushAll("export") // the user asked for the data: every store that changed is written now (not counted; the one writer, SaveHub)
                val out = ctx.contentResolver.openOutputStream(uri)
                out != null && VbCollect.export(out, mapOf("app_version" to appVersion(ctx), "device" to "${Build.MANUFACTURER} ${Build.MODEL}", "android_sdk" to Build.VERSION.SDK_INT.toString()))
            } catch (_: Throwable) { false }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(ctx, if (ok) R.string.vb_data_exported else R.string.vb_data_export_failed, Toast.LENGTH_LONG).show()
            }
        }.start()
    }
    SearchSettingsScreen(onClickBack = onClickBack, title = stringResource(R.string.vb_data_title), settings = emptyList()) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))) {
                Text(
                    stringResource(R.string.vb_data_intro),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                PreferenceCategory(stringResource(R.string.vb_data_cat_measure))
                SwitchPreference(stringResource(R.string.vb_collect_touch_title), key = CollectPrefs.TOUCH, default = CollectPrefs.DEF_TOUCH,
                    description = stringResource(R.string.vb_collect_touch_summary))
                SwitchPreference(stringResource(R.string.vb_collect_tuning_title), key = CollectPrefs.TUNING, default = CollectPrefs.DEF_TUNING,
                    description = stringResource(R.string.vb_collect_tuning_summary))
                SwitchPreference(stringResource(R.string.vb_collect_timing_title), key = CollectPrefs.TIMING, default = CollectPrefs.DEF_TIMING,
                    description = stringResource(R.string.vb_collect_timing_summary))
                SwitchPreference(stringResource(R.string.vb_collect_tap_sample_title), key = CollectPrefs.TAP_SAMPLE, default = CollectPrefs.DEF_TAP_SAMPLE,
                    description = stringResource(R.string.vb_collect_tap_sample_summary))
                SwitchPreference(stringResource(R.string.vb_decoder_shadow_title), key = dev.vibeboard.shadow.DecoderShadow.PREF, default = dev.vibeboard.shadow.DecoderShadow.DEFAULT,
                    description = stringResource(R.string.vb_decoder_shadow_summary))
                SwitchPreference(stringResource(R.string.vb_compare_modes_title), key = dev.vibeboard.collect.ModesShadow.PREF, default = dev.vibeboard.collect.ModesShadow.DEFAULT,
                    description = stringResource(R.string.vb_compare_modes_summary))
                SwitchPreference(stringResource(R.string.vb_llm_shadow), key = LlmPrefs.SHADOW, default = inst != null,
                    description = stringResource(R.string.vb_llm_shadow_summary))
                SwitchPreference(stringResource(R.string.vb_collect_warnings_title), key = CollectPrefs.WARNINGS, default = CollectPrefs.DEF_WARNINGS,
                    description = stringResource(R.string.vb_collect_warnings_summary))
                PreferenceCategory(stringResource(R.string.vb_quiet_header))
                SwitchPreference(stringResource(R.string.vb_quiet_title), key = dev.vibeboard.collect.Quiet.PREF, default = dev.vibeboard.collect.Quiet.DEFAULT,
                    description = stringResource(R.string.vb_quiet_summary)) { _ -> VbCollect.refreshConfig(ctx) }
                Preference(name = stringResource(R.string.vb_quiet_details_title), description = stringResource(R.string.vb_quiet_details_summary), onClick = {})
                Preference(name = stringResource(R.string.vb_battery_title),
                    description = if (battery.isEmpty()) stringResource(R.string.vb_battery_none) else battery.joinToString("\n") + "\n" + stringResource(R.string.vb_battery_note), onClick = {})
                PreferenceCategory(stringResource(R.string.vb_data_stored_header))
                val s = status
                if (s != null) {
                    Text(
                        stringResource(R.string.vb_data_counts, s.taps, s.labelledTaps, s.words, s.tuningEvents, s.timingEvents, s.sample, s.profiles),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        when (s.state) {
                            SecureStore.State.NOT_LOADED -> stringResource(R.string.vb_data_state_not_loaded)
                            SecureStore.State.READY -> stringResource(R.string.vb_data_state_ready, (s.fileBytes + 512) / 1024)
                            SecureStore.State.LOCKED -> stringResource(R.string.vb_data_state_locked)
                            SecureStore.State.UNREADABLE -> stringResource(R.string.vb_data_state_unreadable)
                        } + if (s.keyLostFile) "\n" + stringResource(R.string.vb_data_key_lost) else "",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    // the save status: never a silent failure
                    val err = s.saveError
                    Text(
                        when {
                            err != null -> stringResource(R.string.vb_data_save_failed, err)
                            s.lastSavedMs > 0 -> stringResource(R.string.vb_data_saved_at, java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(s.lastSavedMs)))
                            s.state == SecureStore.State.READY -> stringResource(R.string.vb_data_save_pending)
                            else -> ""
                        } + if (s.keyKind == KeyKind.OPEN) "\n" + stringResource(R.string.vb_data_key_open) else "",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Preference(
                    name = stringResource(R.string.vb_data_export),
                    description = stringResource(R.string.vb_data_export_summary),
                    onClick = { exportLauncher.launch("vibeboard-data.json.gz") },
                )
                Preference(
                    name = stringResource(R.string.vb_data_erase),
                    description = stringResource(R.string.vb_data_erase_summary),
                    onClick = { confirmErase = true },
                )
                // vibeboard: swipe typing: the number of kept swipes behind the personal fit
                Text(
                    stringResource(R.string.vb_data_swipe_fit, swipeFit),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                // vibeboard: learned capitals: only the number is shown, never the words
                Text(
                    stringResource(R.string.vb_data_caps_count, capsCount),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                PreferenceCategory(stringResource(R.string.vb_data_cat_learned))
                SwitchPreference(stringResource(R.string.vb_personal_store), key = dev.vibeboard.personal.PersonalPrefs.PREF, default = dev.vibeboard.personal.PersonalPrefs.DEFAULT,
                    description = stringResource(R.string.vb_personal_store_summary)) { on ->
                    dev.vibeboard.personal.VbPersonal.prefChanged(on)
                    if (!on && dev.vibeboard.personal.VbPersonal.hasData()) askPersonalDelete = true
                }
                Text(
                    stringResource(R.string.vb_personal_counts, personalCounts.words, personalCounts.pairs, personalCounts.triples, personalCounts.starts),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Preference(name = stringResource(R.string.vb_learned_list_title), description = stringResource(R.string.vb_learned_list_summary), onClick = { showLearned = true })
                SwitchPreference(stringResource(R.string.vb_learned_weights), key = dev.vibeboard.collect.VbLearner.PREF, default = dev.vibeboard.collect.VbLearner.DEFAULT,
                    description = stringResource(R.string.vb_learned_weights_summary)) { on -> dev.vibeboard.collect.VbLearner.live = on }
                Text(
                    learnerLine(learner) + swipeLearnerLines(swipeLearners),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                BackupControls() // vibeboard: backup copy switch and passphrase file
                PreferenceCategory(stringResource(R.string.vb_data_cat_erase))
                Preference(name = stringResource(R.string.vb_personal_forget_hour), description = stringResource(R.string.vb_personal_forget_hour_summary),
                    onClick = { confirmRecentHours = 1 })
                Preference(name = stringResource(R.string.vb_personal_forget_day), description = stringResource(R.string.vb_personal_forget_day_summary),
                    onClick = { confirmRecentHours = 24 })
                Preference(name = stringResource(R.string.vb_personal_forget_all), description = stringResource(R.string.vb_personal_forget_all_summary),
                    onClick = { confirmPersonalForget = true })
                Preference(
                    name = stringResource(R.string.vb_data_caps_forget),
                    description = stringResource(R.string.vb_data_caps_forget_summary),
                    onClick = { confirmCaps = true },
                )
                Preference(name = stringResource(R.string.vb_slips_title), description = stringResource(R.string.vb_slips_summary), onClick = { showSlips = true })
                Preference(name = stringResource(R.string.vb_learner_reset), description = stringResource(R.string.vb_learner_reset_summary),
                    onClick = { confirmLearnerReset = true })
                Preference(
                    name = stringResource(R.string.vb_data_erase),
                    description = stringResource(R.string.vb_data_erase_summary),
                    onClick = { confirmErase = true },
                )
            }
        }
    }
    if (confirmPersonalForget || askPersonalDelete)
        AlertDialog(
            onDismissRequest = { confirmPersonalForget = false; askPersonalDelete = false },
            text = { Text(stringResource(if (askPersonalDelete) R.string.vb_personal_off_ask else R.string.vb_personal_forget_all_confirm)) },
            confirmButton = { TextButton(onClick = { val askedOff = askPersonalDelete; confirmPersonalForget = false; askPersonalDelete = false; dev.vibeboard.personal.VbPersonal.forgetAll(); if (askedOff) dev.vibeboard.personal.InheritedData.clearHistory(ctx.applicationContext) else dev.vibeboard.personal.InheritedData.forgetEverythingTyped(ctx.applicationContext) }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirmPersonalForget = false; askPersonalDelete = false }) { Text(stringResource(if (askPersonalDelete) R.string.vb_personal_keep else android.R.string.cancel)) } },
        )
    if (showLearned) LearnedListDialog(onClose = { showLearned = false })
    if (showSlips) SlipsDialog(onClose = { showSlips = false })
    if (confirmLearnerReset)
        AlertDialog(
            onDismissRequest = { confirmLearnerReset = false },
            text = { Text(stringResource(R.string.vb_learner_reset_confirm)) },
            confirmButton = { TextButton(onClick = { confirmLearnerReset = false; dev.vibeboard.collect.VbLearner.reset() }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirmLearnerReset = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    if (confirmCaps)
        AlertDialog(
            onDismissRequest = { confirmCaps = false },
            text = { Text(stringResource(R.string.vb_data_caps_forget_confirm, capsCount)) },
            confirmButton = { TextButton(onClick = { confirmCaps = false; dev.vibeboard.typing.LearnedCapitals.forget() }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirmCaps = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    if (confirmRecentHours != 0)
        AlertDialog(
            onDismissRequest = { confirmRecentHours = 0 },
            text = { Text(stringResource(if (confirmRecentHours == 1) R.string.vb_personal_forget_hour_confirm else R.string.vb_personal_forget_day_confirm)) },
            confirmButton = { TextButton(onClick = {
                val hours = confirmRecentHours; confirmRecentHours = 0
                dev.vibeboard.personal.VbPersonal.forgetRecent(hours); dev.vibeboard.personal.InheritedData.forgetHistoryRecent(ctx.applicationContext, hours); Toast.makeText(ctx, R.string.vb_personal_forgotten, Toast.LENGTH_SHORT).show()
            }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirmRecentHours = 0 }) { Text(stringResource(android.R.string.cancel)) } },
        )
    if (confirmErase)
        AlertDialog(
            onDismissRequest = { confirmErase = false },
            text = { Text(stringResource(R.string.vb_data_erase_confirm)) },
            confirmButton = { TextButton(onClick = { confirmErase = false; VbCollect.erase() }) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { TextButton(onClick = { confirmErase = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
}


/**
 * The learned decision weights next to their defaults, numbers only: per weight the estimate (its range over the two label models and its standard error), the
 * default and whether it is in use, then the evidence behind them (docs/engine-decoder.md, "Learner review").
 */
/** the swipe ranking's learned weights, one line per learner (English like [learnerLine]); nothing while none has learned */
internal fun swipeLearnerLines(l: List<dev.vibeboard.collect.VbLearner.SwipeSummary>): String = l.joinToString("") { s ->
    fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.2f", v)
    val names = listOf("", "n-gram", "your words", "model")
    "\nSwipes " + (if (s.withModel) "with" else "without") + " the model: " + (1 until s.default.size).joinToString { names[it] + " learned " + f(s.estimate[it]) + ", default " + f(s.default[it]) + ", now " + f(s.applied[it]) } +
        " (" + s.events + " swipes, " + s.noticed.toLong() + " errors you noticed" + (if (s.ready) ")." else ", not enough yet).")
}

internal fun learnerLine(s: dev.vibeboard.collect.VbLearner.Summary): String {
    fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.2f", v)
    val d = s.defaults
    val sb = StringBuilder()
    if (s.evidence.isEmpty()) sb.append("Nothing learned yet for this model.")
    else for (e in s.evidence) {
        val label = when (e.name) { "ngram" -> "N-gram"; "user" -> "Your words"; else -> "Model" }
        val used = s.live && !s.custom && Math.abs(e.applied - e.default) > 0.0005
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(label).append(": learned ").append(f(e.estimate)).append(" (range ").append(f(e.low)).append(" to ").append(f(e.high)).append(", ±").append(f(e.se))
            .append("), default ").append(f(e.default)).append(", ").append(if (used) "in use: ${f(e.applied)}" else "not in use")
    }
    if (d != null) sb.append("\nMargins: not learned, kept at ").append(f(d.kWord)).append(' ').append(f(d.kUnknown)).append(' ').append(f(d.kShort)).append(" (a margin is a protection of typed words, not something the data can tell).")
    sb.append("\nEvidence: ").append(s.learnedEvents.toLong()).append(" words learned (decided by the default weights), ").append(s.skipped).append(" not learned, ")
        .append(s.signals.toLong()).append(" errors you noticed (restored, picked, corrected later); a weight moves only after at least ")
        .append(dev.vibeboard.engine.learn.WordLearner.MIN_EVENTS.toInt()).append(" words and ").append(dev.vibeboard.engine.learn.WordLearner.MIN_SIGNALS.toInt()).append(" noticed errors")
        .append(if (s.ready) " (reached)" else " (not reached)").append(", and only while both label models agree on its side of the default. Would have changed ")
        .append(s.changed).append(" decisions. ")
    if (s.fallbacks > 0) sb.append("Fell back to the defaults ").append(s.fallbacks).append(if (s.fallbacks == 1L) " time. " else " times. ")
    if (s.custom) sb.append("Your own mixture weights decide, the learned ones are not used. ")
    sb.append(if (s.live) "The switch is on." else "The switch is off: learned in shadow only.").append(" The key targets' context weight has its own switch (Key targets: context weight).")
    return sb.toString()
}


private fun appVersion(ctx: android.content.Context): String = try {
    val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    "${ctx.packageName} ${p.versionName}"
} catch (_: Throwable) { ctx.packageName }

/**
 * The one-time clean-up (docs/engine-decoder.md, "Learning with doubt"): the learned words that the rule for slips would not have learned, listed on the phone
 * only (never exported, never logged), all checked to be forgotten; the user unchecks what they meant, forgets the checked ones after a confirmation, or keeps
 * all (the words are then vouched for and never listed again).
 */
@Composable
private fun SlipsDialog(onClose: () -> Unit) {
    val loaded by produceState<Pair<Boolean, List<dev.vibeboard.personal.VbPersonal.Doubtful>>?>(null) {
        value = withContext(Dispatchers.IO) { Pair(dev.vibeboard.personal.VbPersonal.cleanupReady(), dev.vibeboard.personal.VbPersonal.doubtfulWords()) }
    }
    var unchecked by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf(false) }
    val shown = loaded?.second?.take(SLIPS_SHOWN) ?: emptyList()
    val forget = shown.filter { it.word !in unchecked }.map { it.word }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.vb_slips_confirm, forget.size)) },
            confirmButton = { TextButton(onClick = { dev.vibeboard.personal.VbPersonal.forgetWords(forget); onClose() }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val l = loaded
                when {
                    l == null -> Text(stringResource(R.string.vb_slips_loading))
                    !l.first -> Text(stringResource(R.string.vb_slips_not_ready))
                    l.second.isEmpty() -> Text(stringResource(R.string.vb_slips_empty))
                    else -> {
                        Text(stringResource(R.string.vb_slips_intro), style = MaterialTheme.typography.bodyMedium)
                        if (l.second.size > shown.size) Text(stringResource(R.string.vb_slips_more, shown.size, l.second.size), style = MaterialTheme.typography.bodySmall)
                        for (d in shown) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = d.word !in unchecked, onCheckedChange = { unchecked = if (it) unchecked - d.word else unchecked + d.word })
                            Text(d.word)
                        }
                    }
                }
            }
        },
        confirmButton = { if (shown.isNotEmpty()) TextButton(enabled = forget.isNotEmpty(), onClick = { confirm = true }) { Text(stringResource(R.string.vb_slips_forget, forget.size)) } },
        dismissButton = {
            Row {
                if (shown.isNotEmpty()) TextButton(onClick = { dev.vibeboard.personal.VbPersonal.vouchWords(loaded?.second?.map { it.word } ?: emptyList()); onClose() }) { Text(stringResource(R.string.vb_slips_keep)) }
                TextButton(onClick = onClose) { Text(stringResource(android.R.string.cancel)) }
            }
        },
    )
}

private const val SLIPS_SHOWN = 200
