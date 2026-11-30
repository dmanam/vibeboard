// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import android.content.Context
import dev.vibeboard.collect.SettingsBlock
import helium314.keyboard.settings.SettingsContainer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The settings block of the data export lists every preference the settings screens define, or names it in `omitted`. The generated default lists
 * (HeliSettingDefaults, VbSettingDefaults, SettingsBlock.CHOICES) had gaps: a preference that none of them knows is only written when it happens to be stored
 * and when its stored type says what it is, and then without a default. A new setting must be added to the lists on purpose; this test says which one is missing.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsBlockCoverageTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    /** rows of the screens that are no preference (they open a screen, start an action or show a number) */
    private val notPreferences = setOf(
        "app", "background_image", "background_image_landscape", "backup_restore", "custom_emoji_font", "custom_font", "edit_personal_dictionary", "github", "hidden_features",
        "license", "load_gesture_library", "long_press_symbols_for_numpad", "notices", "save_log", "screen_debug", "version",
        "vb_backup_one", "vb_battery", "vb_corrlog_clear", "vb_corrlog_export", "vb_corrlog_view", "vb_data_caps_forget", "vb_data_erase", "vb_data_export",
        "vb_debug_editor_trace_clear", "vb_debug_editor_trace_copy", "vb_debug_editor_trace_file", "vb_gamma_reset", "vb_learned_corrections_list", "vb_learned_gamma", "vb_learner_reset",
        "vb_recommended_defaults", "vb_llm_benchmark", "vb_llm_cmp_import", "vb_llm_cmp_remove", "vb_llm_cmp_swap", "vb_llm_delete", "vb_llm_download", "vb_llm_import", "vb_llm_import_all", "vb_llm_interrupted", "vb_llm_mix_reset",
        "vb_learned_list_title", "vb_personal_forget_all", "vb_personal_forget_day", "vb_personal_forget_hour", "vb_posture_calibrate", "vb_posture_calibration_delete", "vb_quiet_details", "vb_slips_title",
        "vb_screen_correction_log", "vb_screen_data", "vb_screen_developer", "vb_screen_model", "vb_screen_share", "vb_screen_start", "vb_screen_swipe", "vb_screen_typing", "vb_share_open",
    ) + listOf("CLIPBOARD_BOTTOM", "DPAD", "EMOJI_BOTTOM", "FUNCTIONAL", "MORE_SYMBOLS", "NUMBER", "NUMBER_ROW", "NUMPAD", "NUMPAD_LANDSCAPE", "PHONE", "PHONE_SYMBOLS", "SYMBOLS").map { "layout_$it" }

    @Test fun everyPreferenceOfTheScreensIsInTheBlockOrOmitted() {
        val known = SettingsBlock.known().keys + SettingsBlock.CHOICES.keys
        val missing = SettingsContainer(context).keys.filter { it !in known && it !in notPreferences }.sorted()
        assertTrue(missing.isEmpty(), "settings the export block does not know (add them to HeliSettingDefaults, VbSettingDefaults or SettingsBlock.CHOICES): $missing")
    }

    @Test fun everyStringSettingWithAClosedSetOfValuesIsAChoiceOrOmitted() {
        // a string preference outside CHOICES is omitted by design; the ones below have a closed set and are listed as choices
        for (k in listOf(dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_START_MS)) assertTrue(k in SettingsBlock.CHOICES, "$k is a closed choice")
    }
}
