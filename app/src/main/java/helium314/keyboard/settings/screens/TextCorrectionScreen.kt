// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.vibeboard.typing.VbTypingSettings
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.R
import helium314.keyboard.latin.permissions.PermissionsUtil
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.ToolbarMode
import helium314.keyboard.latin.utils.getActivity
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.NextScreenIcon
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.SettingsActivity
import helium314.keyboard.settings.SettingsDestination
import helium314.keyboard.settings.SettingsWithoutKey
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.ListPreference
import helium314.keyboard.settings.preferences.SwitchPreference
import helium314.keyboard.settings.preferences.SwitchPreferenceWithEmojiDictWarning
import helium314.keyboard.latin.utils.previewDark
import androidx.core.content.edit
import helium314.keyboard.keyboard.internal.PopupKeySpec
import helium314.keyboard.settings.preferences.SliderPreference
import helium314.keyboard.settings.preferences.TextInputPreference

@Composable
fun TextCorrectionScreen(
    onClickBack: () -> Unit,
) {
    val prefs = LocalContext.current.prefs()
    val b = (LocalContext.current.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()
    if ((b?.value ?: 0) < 0)
        Log.v("irrelevant", "stupid way to trigger recomposition on preference change")
    val autocorrectEnabled = prefs.getBoolean(Settings.PREF_AUTO_CORRECTION, Defaults.PREF_AUTO_CORRECTION)
    val suggestionsVisible = Settings.readToolbarMode(prefs).let { it == ToolbarMode.SUGGESTION_STRIP || it == ToolbarMode.EXPANDABLE }
    val suggestionsEnabled = suggestionsVisible && prefs.getBoolean(Settings.PREF_SHOW_SUGGESTIONS, Defaults.PREF_SHOW_SUGGESTIONS)
    val gestureEnabled = JniUtils.sHaveGestureLib && prefs.getBoolean(Settings.PREF_GESTURE_INPUT, Defaults.PREF_GESTURE_INPUT)
    val items = listOf(
        SettingsWithoutKey.EDIT_PERSONAL_DICTIONARY,
        R.string.settings_category_correction,
        Settings.PREF_BLOCK_POTENTIALLY_OFFENSIVE,
        Settings.PREF_AUTO_CORRECTION,
        if (autocorrectEnabled) Settings.PREF_MORE_AUTO_CORRECTION else null,
        if (autocorrectEnabled) Settings.PREF_AUTOCORRECT_SHORTCUTS else null,
        if (autocorrectEnabled) Settings.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION else null,
        if (autocorrectEnabled) Settings.PREF_AUTO_CORRECT_CONFIDENCE else null,
        if (autocorrectEnabled) Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT else null,
        VbTypingSettings.PREF_CORRECT_ON_ENTER,
        Settings.PREF_AUTO_CAP,
        VbTypingSettings.PREF_AUTOCAP_MESSAGE_START,
        VbTypingSettings.PREF_AUTOCAP_LINE_BREAK,
        R.string.settings_category_space,
        Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD,
        Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION,
        Settings.PREF_AUTOSPACE_AFTER_SUGGESTION,
        if (gestureEnabled) Settings.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING else null,
        if (gestureEnabled) Settings.PREF_AUTOSPACE_AFTER_GESTURE_TYPING else null,
        Settings.PREF_SHIFT_REMOVES_AUTOSPACE,
        R.string.settings_category_suggestions,
        if (suggestionsVisible) Settings.PREF_SHOW_SUGGESTIONS else null,
        if (suggestionsEnabled) Settings.PREF_ALWAYS_SHOW_SUGGESTIONS else null,
        if (suggestionsEnabled && prefs.getBoolean(Settings.PREF_ALWAYS_SHOW_SUGGESTIONS, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS))
            Settings.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT else null,
        if (suggestionsEnabled) Settings.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER else null,
        if (suggestionsEnabled || autocorrectEnabled) Settings.PREF_SUGGEST_EMOJIS else null,
        if (suggestionsEnabled || autocorrectEnabled) Settings.PREF_INLINE_EMOJI_SEARCH else null,
        Settings.PREF_KEY_USE_PERSONALIZED_DICTS,
        Settings.PREF_BIGRAM_PREDICTIONS,
        Settings.PREF_SUGGEST_PUNCTUATION,
        if (prefs.getBoolean(Settings.PREF_SUGGEST_PUNCTUATION, Defaults.PREF_SUGGEST_PUNCTUATION))
            Settings.PREF_PUNCTUATION_SUGGESTIONS else null,
        Settings.PREF_SUGGEST_CLIPBOARD_CONTENT,
        Settings.PREF_USE_CONTACTS,
        Settings.PREF_USE_APPS,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            Settings.PREF_ADD_TO_PERSONAL_DICTIONARY else null,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Settings.PREF_SPELLCHECK_SUGGEST else null,
        // vibeboard: the typing rules of Vibeboard in short categories (everyday first); the key targets are on "Typing accuracy", swipe typing on "Swipe typing"
        R.string.vb_tc_cat_caps,
        VbTypingSettings.PREF_AUTO_I,
        VbTypingSettings.PREF_KEEP_LOWERCASE,
        VbTypingSettings.PREF_LEARNED_CAPITALS,
        VbTypingSettings.PREF_SPELLCHECK_UNDERLINE,
        VbTypingSettings.PREF_SPELLING_CHANNEL,
        R.string.vb_tc_cat_spacing,
        VbTypingSettings.PREF_SPACE_AFTER_PICK, // one row for it and the absorbing of a typed space (MergedRows.kt)
        VbTypingSettings.PREF_AUTOSPACE_IMMEDIATE,
        VbTypingSettings.PREF_PUNCT_EATS_TYPED_SPACE,
        VbTypingSettings.PREF_AUTOSPACE_SKIP_SINGLE_LETTER,
        VbTypingSettings.PREF_AUTOSPACE_KEEP_DOMAINS,
        VbTypingSettings.PREF_DIGITS_IN_WORDS,
        VbTypingSettings.PREF_FIX_DIGIT_SLIPS,
        VbTypingSettings.PREF_REPAIR_MISSING_SPACES,
        VbTypingSettings.PREF_REPAIR_STRAY_SPACES,
        VbTypingSettings.PREF_BEST_IN_MIDDLE,
        R.string.vb_tc_cat_learning,
        VbTypingSettings.PREF_LEARNED_CORRECTIONS,
        VbTypingSettings.KEY_LEARNED_CORRECTIONS_LIST,
        VbTypingSettings.PREF_LEARN_ON_RESTORE,
        VbTypingSettings.PREF_EXPAND_SHORTCUTS,
        VbTypingSettings.PREF_WORD_MEMORY,
        if (prefs.getBoolean(Settings.PREF_BIGRAM_PREDICTIONS, Defaults.PREF_BIGRAM_PREDICTIONS)) VbTypingSettings.PREF_PERSONAL_PREDICTIONS else null,
        if (prefs.getBoolean(Settings.PREF_BIGRAM_PREDICTIONS, Defaults.PREF_BIGRAM_PREDICTIONS)) VbTypingSettings.PREF_PREV_MESSAGE_CONTEXT else null,
        VbTypingSettings.PREF_COMPLETIONS,
        VbTypingSettings.PREF_STRIP_PASTE,
        VbTypingSettings.PREF_URL_FIELD_SEARCH_MODE,
        R.string.vb_tc_cat_underline,
        VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE, // one row for it and "only in text fields" (MergedRows.kt)
        VbTypingSettings.PREF_AUTOCORRECT_INDICATOR,
        VbTypingSettings.PREF_BACKSPACE_ON_PRESS,
        VbTypingSettings.PREF_HOLD_BACKSPACE_WORDS,
        VbTypingSettings.PREF_BKSP_LETTER,
        R.string.vb_tc_cat_experimental,
        VbTypingSettings.PREF_DECODER_CORRECTS,
        VbTypingSettings.PREF_DECODER_CASCADE,
        VbTypingSettings.PREF_MODEL_EVERY_WORD,
    )
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.settings_screen_correction),
        settings = items
    )
}

fun createCorrectionSettings(context: Context) = listOf(
    Setting(context, SettingsWithoutKey.EDIT_PERSONAL_DICTIONARY, R.string.edit_personal_dictionary) {
        Preference(
            name = stringResource(R.string.edit_personal_dictionary),
            onClick = { SettingsDestination.navigateTo(SettingsDestination.PersonalDictionaries) },
        ) { NextScreenIcon() }
    },
    Setting(context, Settings.PREF_BLOCK_POTENTIALLY_OFFENSIVE,
        R.string.prefs_block_potentially_offensive_title, R.string.prefs_block_potentially_offensive_summary
    ) {
        SwitchPreference(it, Defaults.PREF_BLOCK_POTENTIALLY_OFFENSIVE)
    },
    Setting(context, Settings.PREF_AUTO_CORRECTION,
        R.string.autocorrect, R.string.auto_correction_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTO_CORRECTION)
    },
    Setting(context, Settings.PREF_MORE_AUTO_CORRECTION,
        R.string.more_autocorrect, R.string.more_autocorrect_summary
    ) {
        SwitchPreference(it, Defaults.PREF_MORE_AUTO_CORRECTION)
    },
    Setting(context, Settings.PREF_AUTOCORRECT_SHORTCUTS,
        R.string.auto_correct_shortcuts, R.string.auto_correct_shortcuts_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOCORRECT_SHORTCUTS)
    },
    Setting(context, Settings.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION,
        R.string.auto_correct_capitalized_suggestions, R.string.auto_correct_capitalized_suggestions_description
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION)
    },
    Setting(context, Settings.PREF_AUTO_CORRECT_CONFIDENCE, R.string.auto_correction_confidence) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_AUTO_CORRECT_CONFIDENCE,
            range = 0f..1f,
            description = {
                val text = when (it) {
                    in 0f..0.40f -> stringResource(R.string.auto_correction_threshold_mode_modest)
                    in 0f..0.80f -> stringResource(R.string.auto_correction_threshold_mode_aggressive)
                    else -> stringResource(R.string.auto_correction_threshold_mode_very_aggressive)
                }
                "${(it * 1000).toInt().toFloat() / 1000} ($text)"
            }
        )
    },
    Setting(context, Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, R.string.backspace_reverts_autocorrect) {
        SwitchPreference(it, Defaults.PREF_BACKSPACE_REVERTS_AUTOCORRECT)
    },
    Setting(context, Settings.PREF_AUTO_CAP,
        R.string.auto_cap, R.string.auto_cap_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTO_CAP)
    },
    // vibeboard: Enter ends a word like Space does; off: the word is committed exactly as typed (on = what the keyboard always did)
    Setting(context, VbTypingSettings.PREF_CORRECT_ON_ENTER,
        R.string.vb_correct_on_enter, R.string.vb_correct_on_enter_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_CORRECT_ON_ENTER)
    },
    // vibeboard: two exceptions to the sentence capital, shown gray while auto-capitalization is off; on = what the keyboard always did
    Setting(context, VbTypingSettings.PREF_AUTOCAP_MESSAGE_START,
        R.string.vb_autocap_message_start, R.string.vb_autocap_message_start_summary
    ) { s ->
        val ctx = LocalContext.current
        @Suppress("UNUSED_VARIABLE") val changes = (ctx.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()?.value
        SwitchPreference(s.title, key = s.key, default = VbTypingSettings.DEFAULT_AUTOCAP_MESSAGE_START, description = s.description,
            enabled = ctx.prefs().getBoolean(Settings.PREF_AUTO_CAP, Defaults.PREF_AUTO_CAP))
    },
    Setting(context, VbTypingSettings.PREF_AUTOCAP_LINE_BREAK,
        R.string.vb_autocap_line_break, R.string.vb_autocap_line_break_summary
    ) { s ->
        val ctx = LocalContext.current
        @Suppress("UNUSED_VARIABLE") val changes = (ctx.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()?.value
        SwitchPreference(s.title, key = s.key, default = VbTypingSettings.DEFAULT_AUTOCAP_LINE_BREAK, description = s.description,
            enabled = ctx.prefs().getBoolean(Settings.PREF_AUTO_CAP, Defaults.PREF_AUTO_CAP))
    },
    Setting(context, Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD,
        R.string.use_double_space_period, R.string.use_double_space_period_summary
    ) {
        SwitchPreference(it, Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION,
        R.string.autospace_after_punctuation, R.string.autospace_after_punctuation_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_PUNCTUATION)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_SUGGESTION, R.string.autospace_after_suggestion) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_SUGGESTION)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_GESTURE_TYPING, R.string.autospace_after_gesture_typing) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_GESTURE_TYPING)
    },
    Setting(context, Settings.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING, R.string.autospace_before_gesture_typing) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING)
    },
    Setting(context, Settings.PREF_SHIFT_REMOVES_AUTOSPACE, R.string.shift_removes_autospace, R.string.shift_removes_autospace_summary) {
        SwitchPreference(it, Defaults.PREF_SHIFT_REMOVES_AUTOSPACE)
    },
    Setting(context, Settings.PREF_SHOW_SUGGESTIONS,
        R.string.prefs_show_suggestions, R.string.prefs_show_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SHOW_SUGGESTIONS)
    },
    Setting(context, Settings.PREF_ALWAYS_SHOW_SUGGESTIONS,
        R.string.prefs_always_show_suggestions, R.string.prefs_always_show_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS)
    },
    Setting(context, Settings.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT,
        R.string.prefs_always_show_suggestions_except_web_text, R.string.prefs_always_show_suggestions_except_web_text_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT)
    },
    Setting(context, VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN,
        R.string.vb_correct_in_overridden, R.string.vb_correct_in_overridden_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_CORRECT_IN_OVERRIDDEN)
    },
    Setting(context, Settings.PREF_KEY_USE_PERSONALIZED_DICTS,
        R.string.use_personalized_dicts, R.string.use_personalized_dicts_summary
    ) { setting ->
        var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
        SwitchPreference(setting, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS,
            allowCheckedChange = {
                showConfirmDialog = !it
                it
            }
        )
        if (showConfirmDialog) {
            val prefs = LocalContext.current.prefs()
            ConfirmationDialog(
                onDismissRequest = { showConfirmDialog = false },
                onConfirmed = {
                    prefs.edit { putBoolean(setting.key, false) }
                },
                content = { Text(stringResource(R.string.disable_personalized_dicts_message)) }
            )
        }

    },
    Setting(context, Settings.PREF_BIGRAM_PREDICTIONS,
        R.string.bigram_prediction, R.string.bigram_prediction_summary
    ) {
        SwitchPreference(it, Defaults.PREF_BIGRAM_PREDICTIONS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, VbTypingSettings.PREF_PERSONAL_PREDICTIONS, // vibeboard
        R.string.vb_personal_predictions, R.string.vb_personal_predictions_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_PERSONAL_PREDICTIONS)
    },
    Setting(context, VbTypingSettings.PREF_PREV_MESSAGE_CONTEXT, // vibeboard
        R.string.vb_prev_message_context, R.string.vb_prev_message_context_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_PREV_MESSAGE_CONTEXT, { true }, needsModel = true) { dev.vibeboard.predict.VbPredict.prevMessagePrefChanged() }
    },
    Setting(context, Settings.PREF_SUGGEST_PUNCTUATION, R.string.suggest_punctuation, R.string.suggest_punctuation_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SUGGEST_PUNCTUATION) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_PUNCTUATION_SUGGESTIONS, R.string.custom_punctuation_suggestions) { setting ->
        val defaultSpecs = PopupKeySpec.splitKeySpecs(stringResource(R.string.suggested_punctuations))
            ?.joinToString(" ") { if (it.length > 1 && it.startsWith('\\')) it.substring(1) else it }
        TextInputPreference(setting, defaultSpecs ?: "")
    },
    Setting(context, Settings.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER,
        R.string.center_suggestion_text_to_enter, R.string.center_suggestion_text_to_enter_summary
    ) {
        SwitchPreference(it, Defaults.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER)
    },
    Setting(context, Settings.PREF_SUGGEST_CLIPBOARD_CONTENT,
        R.string.suggest_clipboard_content, R.string.suggest_clipboard_content_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SUGGEST_CLIPBOARD_CONTENT)
    },
    Setting(context, Settings.PREF_USE_CONTACTS,
        R.string.use_contacts_dict, R.string.use_contacts_dict_summary
    ) { setting ->
        val activity = LocalContext.current.getActivity() ?: return@Setting
        var granted by remember { mutableStateOf(PermissionsUtil.checkAllPermissionsGranted(activity, Manifest.permission.READ_CONTACTS)) }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
            if (granted)
                activity.prefs().edit { putBoolean(setting.key, true) }
        }
        SwitchPreference(setting, Defaults.PREF_USE_CONTACTS,
            allowCheckedChange = {
                if (it && !granted) {
                    launcher.launch(Manifest.permission.READ_CONTACTS)
                    false
                } else true
            }
        )
    },
    Setting(context, Settings.PREF_USE_APPS,
        R.string.use_apps_dict, R.string.use_apps_dict_summary
    ) { setting ->
        SwitchPreference(setting, Defaults.PREF_USE_APPS)
    },
    Setting(
        context, Settings.PREF_SUGGEST_EMOJIS, R.string.suggest_emojis, R.string.suggest_emojis_summary
    ) {
        SwitchPreferenceWithEmojiDictWarning(it, Defaults.PREF_SUGGEST_EMOJIS)
    },
    Setting(
        context, Settings.PREF_INLINE_EMOJI_SEARCH, R.string.inline_emoji_search, R.string.inline_emoji_search_summary) {
        SwitchPreferenceWithEmojiDictWarning(it, Defaults.PREF_INLINE_EMOJI_SEARCH)
    },
    Setting(context, Settings.PREF_ADD_TO_PERSONAL_DICTIONARY,
        R.string.add_to_personal_dictionary, R.string.add_to_personal_dictionary_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ADD_TO_PERSONAL_DICTIONARY)
    },
    Setting(context, Settings.PREF_SPELLCHECK_SUGGEST,
        R.string.spell_check_suggestions, R.string.spell_check_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SPELLCHECK_SUGGEST)
    },
    Setting(context, VbTypingSettings.PREF_SPELLCHECK_UNDERLINE,
        R.string.vb_spellcheck_underline, R.string.vb_spellcheck_underline_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_SPELLCHECK_UNDERLINE)
    },
    // vibeboard typing
    Setting(context, VbTypingSettings.PREF_AUTO_I,
        R.string.vb_auto_i, R.string.vb_auto_i_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_AUTO_I)
    },
    Setting(context, VbTypingSettings.PREF_KEEP_LOWERCASE,
        R.string.vb_keep_lowercase, R.string.vb_keep_lowercase_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_KEEP_LOWERCASE)
    },
    Setting(context, VbTypingSettings.PREF_LEARNED_CAPITALS,
        R.string.vb_learned_capitals, R.string.vb_learned_capitals_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_LEARNED_CAPITALS)
    },
    Setting(context, VbTypingSettings.PREF_LEARNED_CORRECTIONS,
        R.string.vb_learned_corrections, R.string.vb_learned_corrections_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_LEARNED_CORRECTIONS)
    },
    Setting(context, VbTypingSettings.KEY_LEARNED_CORRECTIONS_LIST, R.string.vb_learned_corrections_list) {
        dev.vibeboard.typing.LearnedCorrectionsList(it.title)
    },
    Setting(context, VbTypingSettings.PREF_BEST_IN_MIDDLE,
        R.string.vb_best_in_middle, R.string.vb_best_in_middle_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_BEST_IN_MIDDLE)
    },
    Setting(context, VbTypingSettings.PREF_EXPAND_SHORTCUTS,
        R.string.vb_expand_shortcuts, R.string.vb_expand_shortcuts_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_EXPAND_SHORTCUTS)
    },
    Setting(context, VbTypingSettings.PREF_WORD_MEMORY,
        R.string.vb_word_memory, R.string.vb_word_memory_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_WORD_MEMORY)
    },
    Setting(context, VbTypingSettings.PREF_AUTOCORRECT_INDICATOR,
        R.string.vb_autocorrect_indicator, R.string.vb_autocorrect_indicator_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_AUTOCORRECT_INDICATOR)
    },
    // vibeboard: "no underline while typing" and "underline only in text fields" are one choice (both preferences stay)
    Setting(context, VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE,
        R.string.vb_underline_style, R.string.vb_underline_style_summary,
        "underline composing word hide no underline only text fields address bar email number filter everywhere never"
    ) { dev.vibeboard.settings.UnderlineStyleRow(it) },
    Setting(context, VbTypingSettings.PREF_BACKSPACE_ON_PRESS,
        R.string.vb_backspace_on_press, R.string.vb_backspace_on_press_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_BACKSPACE_ON_PRESS)
    },
    Setting(context, VbTypingSettings.PREF_HOLD_BACKSPACE_WORDS,
        R.string.vb_hold_backspace_words, R.string.vb_hold_backspace_words_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_HOLD_BACKSPACE_WORDS)
    },
    Setting(context, VbTypingSettings.PREF_URL_FIELD_SEARCH_MODE,
        R.string.vb_url_field_search_mode, R.string.vb_url_field_search_mode_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_URL_FIELD_SEARCH_MODE)
    },
    // vibeboard: "real space after a tapped suggestion" and "absorb a space typed after it" are one choice (both preferences stay)
    Setting(context, VbTypingSettings.PREF_SPACE_AFTER_PICK,
        R.string.vb_pick_space, R.string.vb_pick_space_summary,
        "space after tapped picking suggestion real absorb swallow typed space automatic autospace"
    ) { dev.vibeboard.settings.PickSpaceStyleRow(it) },
    Setting(context, VbTypingSettings.PREF_PUNCT_EATS_TYPED_SPACE,
        R.string.vb_punct_eats_typed_space, R.string.vb_punct_eats_typed_space_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_PUNCT_EATS_TYPED_SPACE)
    },
    Setting(context, VbTypingSettings.PREF_DIGITS_IN_WORDS,
        R.string.vb_digits_in_words, R.string.vb_digits_in_words_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_DIGITS_IN_WORDS)
    },
    Setting(context, VbTypingSettings.PREF_FIX_DIGIT_SLIPS,
        R.string.vb_fix_digit_slips, R.string.vb_fix_digit_slips_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_FIX_DIGIT_SLIPS)
    },
    Setting(context, VbTypingSettings.PREF_AUTOSPACE_IMMEDIATE,
        R.string.vb_autospace_immediate, R.string.vb_autospace_immediate_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_AUTOSPACE_IMMEDIATE)
    },
    Setting(context, VbTypingSettings.PREF_AUTOSPACE_SKIP_SINGLE_LETTER,
        R.string.vb_autospace_skip_single_letter, R.string.vb_autospace_skip_single_letter_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_AUTOSPACE_SKIP_SINGLE_LETTER)
    },
    Setting(context, VbTypingSettings.PREF_AUTOSPACE_KEEP_DOMAINS,
        R.string.vb_autospace_keep_domains, R.string.vb_autospace_keep_domains_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_AUTOSPACE_KEEP_DOMAINS)
    },
    Setting(context, VbTypingSettings.PREF_REPAIR_MISSING_SPACES,
        R.string.vb_repair_missing_spaces, R.string.vb_repair_missing_spaces_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_REPAIR_MISSING_SPACES)
    },
    Setting(context, VbTypingSettings.PREF_REPAIR_STRAY_SPACES,
        R.string.vb_repair_stray_spaces, R.string.vb_repair_stray_spaces_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_REPAIR_STRAY_SPACES)
    },
    Setting(context, VbTypingSettings.PREF_SPELLING_CHANNEL,
        R.string.vb_spelling_channel, R.string.vb_spelling_channel_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_SPELLING_CHANNEL, { p -> dev.vibeboard.settings.decoderCorrectsOn(p) })
    },
    Setting(context, VbTypingSettings.PREF_BKSP_LETTER,
        R.string.vb_bksp_missed_letter, R.string.vb_bksp_missed_letter_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_BKSP_LETTER, { p -> dev.vibeboard.settings.decoderCorrectsOn(p) })
    },
    Setting(context, VbTypingSettings.PREF_STRIP_PASTE,
        R.string.vb_strip_paste, R.string.vb_strip_paste_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_STRIP_PASTE)
    },
    Setting(context, VbTypingSettings.PREF_DECODER_CORRECTS,
        R.string.vb_decoder_corrects, R.string.vb_decoder_corrects_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_DECODER_CORRECTS, { true }, noModelNote = R.string.vb_decoder_no_model_note)
    },
    Setting(context, VbTypingSettings.PREF_DECODER_CASCADE,
        R.string.vb_decoder_cascade, R.string.vb_decoder_cascade_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_DECODER_CASCADE, { p -> dev.vibeboard.settings.decoderCorrectsOn(p) }, needsModel = true)
    },
    Setting(context, VbTypingSettings.PREF_MODEL_EVERY_WORD,
        R.string.vb_model_every_word, R.string.vb_model_every_word_summary
    ) {
        dev.vibeboard.settings.DependentSwitchPreference(it, VbTypingSettings.DEFAULT_MODEL_EVERY_WORD, { true }, needsModel = true)
    },
    Setting(context, VbTypingSettings.PREF_SWIPE_TYPING,
        R.string.vb_swipe_typing, R.string.vb_swipe_typing_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_SWIPE_TYPING)
    },
    Setting(context, VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT,
        R.string.vb_swipe_preview_text, R.string.vb_swipe_preview_text_summary
    ) {
        SwitchPreference(it, VbTypingSettings.swipePreviewText(LocalContext.current.prefs()))
    },
    Setting(context, VbTypingSettings.PREF_SWIPE_PERSONAL,
        R.string.vb_swipe_personal, R.string.vb_swipe_personal_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_SWIPE_PERSONAL)
    },
    Setting(context, VbTypingSettings.PREF_LEARN_ON_RESTORE,
        R.string.vb_learn_on_restore, R.string.vb_learn_on_restore_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_LEARN_ON_RESTORE)
    },
    Setting(context, VbTypingSettings.PREF_COMPLETIONS, // vibeboard
        R.string.vb_completions, R.string.vb_completions_summary
    ) {
        SwitchPreference(it, VbTypingSettings.DEFAULT_COMPLETIONS)
    },
    Setting(context, VbTypingSettings.PREF_SWIPE_START_MS, // vibeboard: last
        R.string.vb_swipe_start_ms, R.string.vb_swipe_start_ms_summary
    ) {
        val items = listOf(stringResource(R.string.vb_swipe_start_off) to VbTypingSettings.SWIPE_START_OFF) +
            VbTypingSettings.SWIPE_START_CHOICES.map { stringResource(R.string.vb_swipe_start_ms_value, it) to it.toString() }
        ListPreference(it, items, VbTypingSettings.DEFAULT_SWIPE_START)
    },
)

@Preview
@Composable
private fun PreferencePreview() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            TextCorrectionScreen {  }
        }
    }
}
