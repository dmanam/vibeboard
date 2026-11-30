// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.content.Context
import android.media.AudioManager
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import dev.vibeboard.feedback.HapticPlanner
import dev.vibeboard.layout.VbLayout
import dev.vibeboard.feedback.VbHaptics
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.AudioAndHapticFeedbackManager
import helium314.keyboard.latin.R
import helium314.keyboard.latin.database.ClipboardDao
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.getActivity
import helium314.keyboard.latin.utils.locale
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.settings.preferences.ListPreference
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.preferences.ReorderSwitchPreference
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.SettingsActivity
import helium314.keyboard.settings.preferences.SliderPreference
import helium314.keyboard.settings.preferences.SwitchPreference
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.SwitchPreferenceWithEmojiDictWarning
import helium314.keyboard.latin.utils.previewDark

@Composable
fun PreferencesScreen(
    onClickBack: () -> Unit,
) {
    val prefs = LocalContext.current.prefs()
    val b = (LocalContext.current.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()
    if ((b?.value ?: 0) < 0)
        Log.v("irrelevant", "stupid way to trigger recomposition on preference change")
    val clipboardHistoryEnabled = prefs.getBoolean(Settings.PREF_ENABLE_CLIPBOARD_HISTORY, Defaults.PREF_ENABLE_CLIPBOARD_HISTORY)
    val items = listOf(
        R.string.settings_category_input,
        Settings.PREF_SHOW_HINTS,
        if (prefs.getBoolean(Settings.PREF_SHOW_HINTS, Defaults.PREF_SHOW_HINTS))
            Settings.PREF_POPUP_KEYS_HINT_ORDER else null,
        Settings.PREF_POPUP_KEYS_ORDER,
        Settings.PREF_SHOW_POPUP_HINTS,
        Settings.PREF_SHOW_TLD_POPUP_KEYS,
        Settings.PREF_VB_URL_FIELD_KEYS, // vibeboard
        Settings.PREF_POPUP_ON,
        if (AudioAndHapticFeedbackManager.getInstance().hasVibrator())
            Settings.PREF_VIBRATE_ON else null,
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON))
            Settings.PREF_VB_HAPTIC_STYLE else null, // vibeboard
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON) && vbHapticVibeboard(prefs))
            Settings.PREF_VB_HAPTIC_STRENGTH else null, // vibeboard
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON) && vbHapticVibeboard(prefs))
            Settings.PREF_VB_HAPTIC_PROFILE else null, // vibeboard
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON) && vbHapticVibeboard(prefs))
            Settings.PREF_VB_HAPTIC_RELEASE else null, // vibeboard
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON) && !vbHapticVibeboard(prefs))
            Settings.PREF_VIBRATION_DURATION_SETTINGS else null,
        if (prefs.getBoolean(Settings.PREF_VIBRATE_ON, Defaults.PREF_VIBRATE_ON))
            Settings.PREF_VIBRATE_IN_DND_MODE else null,
        Settings.PREF_SOUND_ON,
        if (prefs.getBoolean(Settings.PREF_SOUND_ON, Defaults.PREF_SOUND_ON))
            Settings.PREF_KEYPRESS_SOUND_VOLUME else null,
        Settings.PREF_SAVE_SUBTYPE_PER_APP,
        Settings.PREF_SHOW_EMOJI_DESCRIPTIONS,
        R.string.settings_category_additional_keys,
        Settings.PREF_SHOW_NUMBER_ROW,
        if (SubtypeSettings.getEnabledSubtypes(true).any { it.locale().language in localesWithLocalizedNumberRow })
            Settings.PREF_LOCALIZED_NUMBER_ROW else null,
        if (prefs.getBoolean(Settings.PREF_SHOW_HINTS, Defaults.PREF_SHOW_HINTS)
            && prefs.getBoolean(Settings.PREF_SHOW_NUMBER_ROW, Defaults.PREF_SHOW_NUMBER_ROW))
            Settings.PREF_SHOW_NUMBER_ROW_HINTS else null,
        if (!prefs.getBoolean(Settings.PREF_SHOW_NUMBER_ROW, Defaults.PREF_SHOW_NUMBER_ROW))
            Settings.PREF_SHOW_NUMBER_ROW_IN_SYMBOLS else null,
        Settings.PREF_SHOW_LANGUAGE_SWITCH_KEY,
        Settings.PREF_LANGUAGE_SWITCH_KEY,
        Settings.PREF_SHOW_EMOJI_KEY,
        Settings.PREF_SHOW_DPAD_KEY,
        Settings.PREF_REMOVE_REDUNDANT_POPUPS,
        R.string.vb_category_layout, // vibeboard
        Settings.PREF_VB_GREEK_POPUPS, // vibeboard
        Settings.PREF_VB_ENTER_WIDTH, // vibeboard
        Settings.PREF_VB_SYMBOLS_WIDTH, // vibeboard
        Settings.PREF_VB_COMMA_WIDTH, // vibeboard
        Settings.PREF_VB_NUMBER_KEYS, // vibeboard
        Settings.PREF_VB_SLIDE_POPUP, // vibeboard
        if (prefs.getBoolean(Settings.PREF_VB_SLIDE_POPUP, Defaults.PREF_VB_SLIDE_POPUP)) Settings.PREF_VB_SLIDE_POPUP_LETTERS else null, // vibeboard
        R.string.settings_category_clipboard_history,
        Settings.PREF_ENABLE_CLIPBOARD_HISTORY,
        if (clipboardHistoryEnabled) Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME else null,
        if (clipboardHistoryEnabled) Settings.PREF_CLIPBOARD_HISTORY_PINNED_FIRST else null,
        if (clipboardHistoryEnabled) Settings.PREF_CLIPBOARD_USE_FILES else null,
        if (clipboardHistoryEnabled && prefs.getBoolean(Settings.PREF_CLIPBOARD_USE_FILES, Defaults.PREF_CLIPBOARD_USE_FILES))
            Settings.PREF_CLIPBOARD_FILES_SIZE_LIMIT else null,
    )
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.settings_screen_preferences),
        settings = items
    )
}

// vibeboard
private fun vbHapticVibeboard(prefs: android.content.SharedPreferences) =
    HapticPlanner.usesVibeboardStyle(prefs.getString(Settings.PREF_VB_HAPTIC_STYLE, Defaults.PREF_VB_HAPTIC_STYLE))

fun createPreferencesSettings(context: Context) = listOf(
    // vibeboard
    Setting(context, Settings.PREF_VB_HAPTIC_STYLE, R.string.vb_haptic_style) {
        ListPreference(
            it,
            listOf(
                stringResource(R.string.vb_haptic_style_vibeboard) to HapticPlanner.STYLE_VIBEBOARD,
                stringResource(R.string.vb_haptic_style_classic) to HapticPlanner.STYLE_CLASSIC
            ),
            Defaults.PREF_VB_HAPTIC_STYLE,
            enabled = !dev.vibeboard.feedback.HapticSettingsUi.rowsOff(LocalContext.current)
        )
    },
    Setting(context, Settings.PREF_VB_HAPTIC_STRENGTH, R.string.vb_haptic_strength) { setting ->
        val prefs = LocalContext.current.prefs()
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VB_HAPTIC_STRENGTH,
            description = { it.toInt().toString() },
            range = 1f..100f,
            enabled = !dev.vibeboard.feedback.HapticSettingsUi.rowsOff(LocalContext.current),
            onValueChanged = { it?.let { s -> VbHaptics.preview(prefs.getString(Settings.PREF_VB_HAPTIC_PROFILE, Defaults.PREF_VB_HAPTIC_PROFILE), s.toInt()) } }
        )
    },
    Setting(context, Settings.PREF_VB_HAPTIC_PROFILE, R.string.vb_haptic_profile) {
        val prefs = LocalContext.current.prefs()
        ListPreference(
            it,
            HapticPlanner.profiles.map { p -> "${p.name} (${p.kind})" to p.id },
            Defaults.PREF_VB_HAPTIC_PROFILE,
            enabled = !dev.vibeboard.feedback.HapticSettingsUi.rowsOff(LocalContext.current)
        ) { id -> VbHaptics.preview(id, prefs.getInt(Settings.PREF_VB_HAPTIC_STRENGTH, Defaults.PREF_VB_HAPTIC_STRENGTH)) }
    },
    Setting(context, Settings.PREF_VB_HAPTIC_RELEASE, R.string.vb_haptic_release, R.string.vb_haptic_release_summary) {
        SwitchPreference(it, Defaults.PREF_VB_HAPTIC_RELEASE, enabled = !dev.vibeboard.feedback.HapticSettingsUi.rowsOff(LocalContext.current))
    },
    // vibeboard
    Setting(context, Settings.PREF_VB_SLIDE_POPUP, R.string.vb_slide_popup, R.string.vb_slide_popup_summary) {
        SwitchPreference(it, Defaults.PREF_VB_SLIDE_POPUP)
    },
    Setting(context, Settings.PREF_VB_SLIDE_POPUP_LETTERS, R.string.vb_slide_popup_letters) {
        SwitchPreference(it, Defaults.PREF_VB_SLIDE_POPUP_LETTERS)
    },
    Setting(context, Settings.PREF_VB_GREEK_POPUPS, R.string.vb_greek_popups, R.string.vb_greek_popups_summary) {
        SwitchPreference(it, Defaults.PREF_VB_GREEK_POPUPS) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_VB_NUMBER_KEYS, R.string.vb_number_keys, R.string.vb_number_keys_summary) { setting ->
        ListPreference(
            setting,
            listOf(
                stringResource(R.string.vb_number_keys_none) to VbLayout.NUMKEYS_NONE,
                stringResource(R.string.vb_number_keys_latex) to VbLayout.NUMKEYS_LATEX,
                stringResource(R.string.vb_number_keys_shift) to VbLayout.NUMKEYS_SHIFT,
                stringResource(R.string.vb_number_keys_super) to VbLayout.NUMKEYS_SUPER,
            ),
            Defaults.PREF_VB_NUMBER_KEYS
        ) { KeyboardLayoutSet.onKeyboardThemeChanged(); KeyboardSwitcher.getInstance().reloadKeyboard() } // the keyboard cache is keyed by the layout, not by this setting
    },
    Setting(context, Settings.PREF_VB_ENTER_WIDTH, R.string.vb_enter_width, R.string.vb_enter_width_summary) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VB_ENTER_WIDTH,
            description = { VbLayout.enterWidthDescription(it.toInt()) },
            range = 0f..100f,
            stepSize = 10,
        ) { KeyboardLayoutSet.onKeyboardThemeChanged(); KeyboardSwitcher.getInstance().reloadKeyboard() } // the keyboard cache is keyed by the layout, not by this setting
    },
    Setting(context, Settings.PREF_VB_SYMBOLS_WIDTH, R.string.vb_symbols_width, R.string.vb_symbols_width_summary) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VB_SYMBOLS_WIDTH,
            description = { VbLayout.enterWidthDescription(it.toInt()) },
            range = 0f..100f,
            stepSize = 10,
        ) { KeyboardLayoutSet.onKeyboardThemeChanged(); KeyboardSwitcher.getInstance().reloadKeyboard() } // the keyboard cache is keyed by the layout, not by this setting
    },
    Setting(context, Settings.PREF_VB_COMMA_WIDTH, R.string.vb_comma_width, R.string.vb_comma_width_summary) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VB_COMMA_WIDTH,
            description = { VbLayout.enterWidthDescription(it.toInt()) },
            range = 0f..100f,
            stepSize = 10,
        ) { KeyboardLayoutSet.onKeyboardThemeChanged(); KeyboardSwitcher.getInstance().reloadKeyboard() } // the keyboard cache is keyed by the layout, not by this setting
    },
    Setting(context, Settings.PREF_SAVE_SUBTYPE_PER_APP, R.string.save_subtype_per_app) {
        SwitchPreference(it, Defaults.PREF_SAVE_SUBTYPE_PER_APP)
    },
    Setting(context, Settings.PREF_SHOW_HINTS, R.string.show_hints, R.string.show_hints_summary) {
        SwitchPreference(it, Defaults.PREF_SHOW_HINTS) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_POPUP_KEYS_HINT_ORDER, R.string.hint_source) {
        ReorderSwitchPreference(it, Defaults.PREF_POPUP_KEYS_HINT_ORDER)
    },
    Setting(context, Settings.PREF_POPUP_KEYS_ORDER, R.string.popup_order) {
        ReorderSwitchPreference(it, Defaults.PREF_POPUP_KEYS_ORDER)
    },
    Setting(
        context, Settings.PREF_SHOW_TLD_POPUP_KEYS, R.string.show_tld_popup_keys,
        R.string.show_tld_popup_keys_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SHOW_TLD_POPUP_KEYS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_VB_URL_FIELD_KEYS, R.string.vb_url_field_keys_title, R.string.vb_url_field_keys_summary) { // vibeboard
        SwitchPreference(it, Defaults.PREF_VB_URL_FIELD_KEYS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_SHOW_POPUP_HINTS, R.string.show_popup_hints, R.string.show_popup_hints_summary) {
        SwitchPreference(it, Defaults.PREF_SHOW_POPUP_HINTS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_POPUP_ON, R.string.popup_on_keypress) {
        SwitchPreference(it, Defaults.PREF_POPUP_ON) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_VIBRATE_ON, R.string.vibrate_on_keypress) {
        SwitchPreference(it, Defaults.PREF_VIBRATE_ON)
        dev.vibeboard.feedback.HapticSystemNote() // vibeboard: the system's Keyboard vibration / Touch feedback switches (Android 15 and later), when they decide
    },
    Setting(context, Settings.PREF_VIBRATE_IN_DND_MODE, R.string.vibrate_in_dnd_mode) {
        SwitchPreference(it, Defaults.PREF_VIBRATE_IN_DND_MODE)
    },
    Setting(context, Settings.PREF_SOUND_ON, R.string.sound_on_keypress) {
        SwitchPreference(it, Defaults.PREF_SOUND_ON)
    },
    Setting(context, Settings.PREF_SHOW_EMOJI_DESCRIPTIONS, R.string.show_emoji_descriptions) {
        SwitchPreferenceWithEmojiDictWarning(it, Defaults.PREF_SHOW_EMOJI_DESCRIPTIONS)
    },
    Setting(context, Settings.PREF_SHOW_NUMBER_ROW, R.string.number_row, R.string.number_row_summary) {
        SwitchPreference(it, Defaults.PREF_SHOW_NUMBER_ROW) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_SHOW_NUMBER_ROW_IN_SYMBOLS, R.string.number_row_in_symbols) {
        SwitchPreference(it, Defaults.PREF_SHOW_NUMBER_ROW_IN_SYMBOLS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_LOCALIZED_NUMBER_ROW, R.string.localized_number_row, R.string.localized_number_row_summary) {
        SwitchPreference(it, Defaults.PREF_LOCALIZED_NUMBER_ROW) {
            KeyboardLayoutSet.onSystemLocaleChanged()
            KeyboardSwitcher.getInstance().reloadKeyboard()
        }
    },
    Setting(context, Settings.PREF_SHOW_NUMBER_ROW_HINTS, R.string.number_row_hints) {
        SwitchPreference(it, Defaults.PREF_SHOW_NUMBER_ROW_HINTS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_SHOW_LANGUAGE_SWITCH_KEY, R.string.show_language_switch_key) {
        SwitchPreference(it, Defaults.PREF_SHOW_LANGUAGE_SWITCH_KEY) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_LANGUAGE_SWITCH_KEY, R.string.language_switch_key_behavior) {
        ListPreference(
            it,
            listOf(
                stringResource(R.string.switch_language) to "internal",
                stringResource(R.string.language_switch_key_switch_input_method) to "input_method",
                stringResource(R.string.language_switch_key_switch_both) to "both"
            ),
            Defaults.PREF_LANGUAGE_SWITCH_KEY
        ) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_SHOW_EMOJI_KEY, R.string.show_emoji_key) {
        SwitchPreference(it, Defaults.PREF_SHOW_EMOJI_KEY) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_SHOW_DPAD_KEY, R.string.show_dpad_key) {
        SwitchPreference(it, Defaults.PREF_SHOW_DPAD_KEY) { KeyboardSwitcher.getInstance().reloadKeyboard() }
    },
    Setting(context, Settings.PREF_REMOVE_REDUNDANT_POPUPS,
        R.string.remove_redundant_popups, R.string.remove_redundant_popups_summary)
    {
        SwitchPreference(it, Defaults.PREF_REMOVE_REDUNDANT_POPUPS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_ENABLE_CLIPBOARD_HISTORY,
        R.string.enable_clipboard_history, R.string.enable_clipboard_history_summary)
    {
        val ctx = LocalContext.current
        SwitchPreference(it, Defaults.PREF_ENABLE_CLIPBOARD_HISTORY) { ClipboardDao.getInstance(ctx)?.clearNonPinned() }
    },
    Setting(context, Settings.PREF_CLIPBOARD_HISTORY_RETENTION_TIME, R.string.clipboard_history_retention_time) { setting ->
        val ctx = LocalContext.current
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_CLIPBOARD_HISTORY_RETENTION_TIME,
            description = {
                if (it > 120) stringResource(R.string.settings_no_limit)
                else stringResource(R.string.abbreviation_unit_minutes, it.toString())
            },
            range = 1f..121f,
        ) { ClipboardDao.getInstance(ctx)?.clearOldClips(true) }
    },
    Setting(context, Settings.PREF_CLIPBOARD_HISTORY_PINNED_FIRST, R.string.clipboard_history_pinned_first) {
        SwitchPreference(it, Defaults.PREF_CLIPBOARD_HISTORY_PINNED_FIRST)
    },
    Setting(context, Settings.PREF_CLIPBOARD_USE_FILES, R.string.clipboard_history_files) {
        val ctx = LocalContext.current
        SwitchPreference(it, Defaults.PREF_CLIPBOARD_USE_FILES) {
            ClipboardDao.getInstance(ctx)?.cleanupFiles(ctx.prefs())
        }
    },
    Setting(context, Settings.PREF_CLIPBOARD_FILES_SIZE_LIMIT, R.string.clipboard_history_max_file_size) { setting ->
        val ctx = LocalContext.current
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_CLIPBOARD_FILES_SIZE_LIMIT,
            description = {
                if (it > 1000) stringResource(R.string.settings_no_limit)
                else stringResource(R.string.abbreviation_unit_mb, it.toString())
            },
            range = 1f..1001f,
        ) { ClipboardDao.getInstance(ctx)?.cleanupFiles(ctx.prefs()) }
    },
    Setting(context, Settings.PREF_VIBRATION_DURATION_SETTINGS, R.string.prefs_keypress_vibration_duration_settings) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VIBRATION_DURATION_SETTINGS,
            description = {
                if (it < 0) stringResource(R.string.settings_system_default)
                else stringResource(R.string.abbreviation_unit_milliseconds, it.toString())
            },
            range = -1f..100f,
            enabled = !dev.vibeboard.feedback.HapticSettingsUi.rowsOff(LocalContext.current),
            onValueChanged = { it?.let { AudioAndHapticFeedbackManager.getInstance().vibrate(it.toLong()) } }
        )
    },
    Setting(context, Settings.PREF_KEYPRESS_SOUND_VOLUME, R.string.prefs_keypress_sound_volume_settings) { setting ->
        val audioManager = LocalContext.current.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_KEYPRESS_SOUND_VOLUME,
            description = {
                if (it < 0) stringResource(R.string.settings_system_default)
                else (it * 100).toInt().toString()
            },
            range = -0.01f..1f,
            onValueChanged = { it?.let { audioManager.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, it) } }
        )
    },
)

private val localesWithLocalizedNumberRow = listOf("ar", "bn", "ckb", "fa", "gu", "hi", "kn", "mr", "ne", "th", "ur")

@Preview
@Composable
private fun Preview() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            PreferencesScreen { }
        }
    }
}
