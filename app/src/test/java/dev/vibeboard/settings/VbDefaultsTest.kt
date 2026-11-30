// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import org.robolectric.RuntimeEnvironment
import android.content.Context
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import dev.vibeboard.typing.VbTypingSettings
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * (generation 1, 2026-11-28: the owner decided the defaults listed in DefaultGenerations; the "expected" column below holds the decided values and stays strict.)
 * The settings were reorganized (screens, merged rows, search) with no default changed. This table has every Vibeboard preference with its default as
 * the code declares it now ([D.now]) and as it was on origin/main before the reorganization ([D.onMain]): they must be equal, and a preference key must
 * not be renamed. Rows that write their own default in a screen's source (`key = X, default = Y`) are compared to the pairs the screens had on main.
 * A default is changed on purpose in a later commit that edits this table, not by a settings change.
 */
@RunWith(RobolectricTestRunner::class)
class VbDefaultsTest {
    private class D(val key: String, val keyConst: String, val now: Any?, val onMain: Any?)

    private val table by lazy { listOf(
        D("vb_absorb_space_after_pick", dev.vibeboard.typing.VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK, dev.vibeboard.typing.VbTypingSettings.DEFAULT_ABSORB_SPACE_AFTER_PICK, true),   // generation 1 (was off)
        D("vb_autocap_line_break", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOCAP_LINE_BREAK, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOCAP_LINE_BREAK, true),
        D("vb_autocap_message_start", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOCAP_MESSAGE_START, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOCAP_MESSAGE_START, true),
        D("vb_correct_on_enter", dev.vibeboard.typing.VbTypingSettings.PREF_CORRECT_ON_ENTER, dev.vibeboard.typing.VbTypingSettings.DEFAULT_CORRECT_ON_ENTER, true),
        D("vb_auto_i", dev.vibeboard.typing.VbTypingSettings.PREF_AUTO_I, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTO_I, true),
        D("vb_autocorrect_indicator", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOCORRECT_INDICATOR, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOCORRECT_INDICATOR, false),
        D("vb_autospace_immediate", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOSPACE_IMMEDIATE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOSPACE_IMMEDIATE, true),
        D("vb_autospace_keep_domains", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOSPACE_KEEP_DOMAINS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOSPACE_KEEP_DOMAINS, true),
        D("vb_autospace_skip_single_letter", dev.vibeboard.typing.VbTypingSettings.PREF_AUTOSPACE_SKIP_SINGLE_LETTER, dev.vibeboard.typing.VbTypingSettings.DEFAULT_AUTOSPACE_SKIP_SINGLE_LETTER, true),
        D("vb_backspace_on_press", dev.vibeboard.typing.VbTypingSettings.PREF_BACKSPACE_ON_PRESS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_BACKSPACE_ON_PRESS, true),
        D("vb_backup_learned", dev.vibeboard.collect.LearnedBackup.PREF, dev.vibeboard.collect.LearnedBackup.DEFAULT, true),   // on by default since 2026-11-28 (the user asked: a lost phone must not lose the learning; the switch turns it off)
        D("vb_best_in_middle", dev.vibeboard.typing.VbTypingSettings.PREF_BEST_IN_MIDDLE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_BEST_IN_MIDDLE, true),
        D("vb_cascade_threshold", dev.vibeboard.typing.VbTypingSettings.PREF_CASCADE_THRESHOLD, dev.vibeboard.typing.VbTypingSettings.DEFAULT_CASCADE_THRESHOLD, 2.5),
        D("vb_cascade_wait_ms", dev.vibeboard.typing.VbTypingSettings.PREF_CASCADE_WAIT_MS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_CASCADE_WAIT_MS, 40L),
        D("vb_collect_tap_sample", dev.vibeboard.collect.CollectPrefs.TAP_SAMPLE, dev.vibeboard.collect.CollectPrefs.DEF_TAP_SAMPLE, true),
        D("vb_collect_timing", dev.vibeboard.collect.CollectPrefs.TIMING, dev.vibeboard.collect.CollectPrefs.DEF_TIMING, false),
        D("vb_collect_touch", dev.vibeboard.collect.CollectPrefs.TOUCH, dev.vibeboard.collect.CollectPrefs.DEF_TOUCH, true),
        D("vb_collect_tuning", dev.vibeboard.collect.CollectPrefs.TUNING, dev.vibeboard.collect.CollectPrefs.DEF_TUNING, false),
        D("vb_collect_warnings", dev.vibeboard.collect.CollectPrefs.WARNINGS, dev.vibeboard.collect.CollectPrefs.DEF_WARNINGS, true),
        D("vb_completions", dev.vibeboard.typing.VbTypingSettings.PREF_COMPLETIONS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_COMPLETIONS, true),
        D("vb_correct_in_overridden_fields", dev.vibeboard.typing.VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN, dev.vibeboard.typing.VbTypingSettings.DEFAULT_CORRECT_IN_OVERRIDDEN, true),
        D("vb_correction_log", dev.vibeboard.collect.CorrLog.PREF, dev.vibeboard.collect.CorrLog.DEFAULT, false),
        D("vb_debug_overlay", dev.vibeboard.collect.CollectPrefs.DEBUG_OVERLAY, dev.vibeboard.collect.CollectPrefs.DEF_DEBUG_OVERLAY, false),
        D("vb_debug_prior", dev.vibeboard.engine.KeyPriors.KNOB_FILE, dev.vibeboard.engine.KeyPriors.DEFAULT, false),
        D("vb_decision_inspector", dev.vibeboard.inspect.DecisionInspector.PREF, dev.vibeboard.inspect.DecisionInspector.DEFAULT, false),
        D("vb_decoder_cascade", dev.vibeboard.typing.VbTypingSettings.PREF_DECODER_CASCADE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_DECODER_CASCADE, true),
        D("vb_decoder_corrects", dev.vibeboard.typing.VbTypingSettings.PREF_DECODER_CORRECTS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_DECODER_CORRECTS, false),
        D("vb_decoder_shadow", dev.vibeboard.shadow.DecoderShadow.PREF, dev.vibeboard.shadow.DecoderShadow.DEFAULT, true),
        D("vb_digits_in_words", dev.vibeboard.typing.VbTypingSettings.PREF_DIGITS_IN_WORDS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_DIGITS_IN_WORDS, true),
        D("vb_expand_shortcuts", dev.vibeboard.typing.VbTypingSettings.PREF_EXPAND_SHORTCUTS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_EXPAND_SHORTCUTS, true),
        D("vb_fix_digit_slips", dev.vibeboard.typing.VbTypingSettings.PREF_FIX_DIGIT_SLIPS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_FIX_DIGIT_SLIPS, true),
        D("vb_hide_composing_underline", dev.vibeboard.typing.VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_HIDE_COMPOSING_UNDERLINE, false),
        D("vb_hit_regions_space", dev.vibeboard.engine.HitEngine.LEGACY_SPACE_PREF, dev.vibeboard.engine.HitEngine.DEFAULT, true),
        D("vb_hold_backspace_words", dev.vibeboard.typing.VbTypingSettings.PREF_HOLD_BACKSPACE_WORDS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_HOLD_BACKSPACE_WORDS, true),
        D("vb_keep_lowercase", dev.vibeboard.typing.VbTypingSettings.PREF_KEEP_LOWERCASE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_KEEP_LOWERCASE, false),
        D("vb_key_labels_free", dev.vibeboard.engine.KeyPriors.LABELS_FREE_PREF, dev.vibeboard.engine.KeyPriors.LABELS_FREE_DEFAULT, true),   // the live default was always on; the old table said off
        D("vb_key_labels_protected", dev.vibeboard.engine.KeyPriors.LABELS_PROTECTED_PREF, dev.vibeboard.engine.KeyPriors.LABELS_PROTECTED_DEFAULT, true),   // generation 1 (was off)
        D("vb_key_priors", dev.vibeboard.engine.KeyPriors.PREF, dev.vibeboard.engine.KeyPriors.DEFAULT, false),
        D("vb_key_priors_model", dev.vibeboard.engine.ModelKeyPriors.PREF, dev.vibeboard.engine.ModelKeyPriors.DEFAULT, true),
        D("vb_key_targets", dev.vibeboard.engine.KeyPriors.MODE_PREF, dev.vibeboard.engine.KeyPriors.DEFAULT_MODE.pref, "balanced"),   // generation 1 (was off)
        D("vb_learn_gamma", dev.vibeboard.collect.VbLearner.PREF_LEARN_GAMMA, dev.vibeboard.collect.VbLearner.DEFAULT_LEARN_GAMMA, true),
        D("vb_learn_on_restore", dev.vibeboard.typing.VbTypingSettings.PREF_LEARN_ON_RESTORE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_LEARN_ON_RESTORE, true),
        D("vb_learned_capitals", dev.vibeboard.typing.VbTypingSettings.PREF_LEARNED_CAPITALS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_LEARNED_CAPITALS, true),
        D("vb_learned_corrections", dev.vibeboard.typing.VbTypingSettings.PREF_LEARNED_CORRECTIONS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_LEARNED_CORRECTIONS, true),
        D("vb_learned_weights", dev.vibeboard.collect.VbLearner.PREF, dev.vibeboard.collect.VbLearner.DEFAULT, false),
        D("vb_model_every_word", dev.vibeboard.typing.VbTypingSettings.PREF_MODEL_EVERY_WORD, dev.vibeboard.typing.VbTypingSettings.DEFAULT_MODEL_EVERY_WORD, true),
        D("vb_offsets_in_url_fields", dev.vibeboard.engine.KeyPriors.URL_PREF, dev.vibeboard.engine.KeyPriors.URL_DEFAULT, true),   // the live default was always on; the old table and the export said off
        D("vb_personal_hit_regions", dev.vibeboard.engine.HitEngine.PREF, dev.vibeboard.engine.HitEngine.DEFAULT, true),
        D("vb_personal_predictions", dev.vibeboard.typing.VbTypingSettings.PREF_PERSONAL_PREDICTIONS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_PERSONAL_PREDICTIONS, true),
        D("vb_personal_store", dev.vibeboard.personal.PersonalPrefs.PREF, dev.vibeboard.personal.PersonalPrefs.DEFAULT, true),
        D("vb_posture_test", dev.vibeboard.collect.VbPosture.PREF_TEST, dev.vibeboard.collect.VbPosture.DEFAULT_TEST, false),
        D("vb_posture_touch", dev.vibeboard.collect.VbPosture.PREF, dev.vibeboard.collect.VbPosture.DEFAULT, true),   // generation 1 (was off)
        D("vb_prev_message_context", dev.vibeboard.typing.VbTypingSettings.PREF_PREV_MESSAGE_CONTEXT, dev.vibeboard.typing.VbTypingSettings.DEFAULT_PREV_MESSAGE_CONTEXT, true),
        D("vb_punct_eats_typed_space", dev.vibeboard.typing.VbTypingSettings.PREF_PUNCT_EATS_TYPED_SPACE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_PUNCT_EATS_TYPED_SPACE, true),
        D("vb_quiet", dev.vibeboard.collect.Quiet.PREF, dev.vibeboard.collect.Quiet.DEFAULT, false),
        D("vb_repair_missing_spaces", dev.vibeboard.shadow.SpaceRepair.PREF, dev.vibeboard.shadow.SpaceRepair.DEFAULT, true),
        D("vb_repair_stray_spaces", dev.vibeboard.shadow.StrayJoin.PREF, dev.vibeboard.shadow.StrayJoin.DEFAULT, true),
        D("vb_shadow_sample_every", dev.vibeboard.glue.LlmGlueCore.PREF_SHADOW_SAMPLE_EVERY, dev.vibeboard.glue.LlmGlueCore.DEFAULT_SHADOW_SAMPLE_EVERY, 4),
        D("vb_shape_legacy", dev.vibeboard.engine.KeyViz.PREF_LEGACY, dev.vibeboard.engine.KeyViz.DEFAULT, false),
        D("vb_shape_motion", dev.vibeboard.engine.KeyViz.PREF_MOTION, dev.vibeboard.engine.KeyViz.DEFAULT_MOTION, false),
        D("vb_show_key_shapes", dev.vibeboard.engine.KeyViz.PREF_SHAPES, dev.vibeboard.engine.KeyViz.DEFAULT_SHAPES, true),   // generation 3 (was off)
        D("vb_show_key_targets", dev.vibeboard.engine.KeyViz.PREF, dev.vibeboard.engine.KeyViz.DEFAULT, false),
        D("vb_show_key_targets_exact", dev.vibeboard.engine.KeyViz.PREF_EXACT, dev.vibeboard.engine.KeyViz.DEFAULT_EXACT, false),
        D("vb_show_key_targets_model", dev.vibeboard.engine.KeyViz.PREF_MODEL, dev.vibeboard.engine.KeyViz.DEFAULT_MODEL, false),
        D("vb_show_posture", dev.vibeboard.engine.PostureBadge.PREF, dev.vibeboard.engine.PostureBadge.DEFAULT, false),
        D("vb_space_after_pick", dev.vibeboard.typing.VbTypingSettings.PREF_SPACE_AFTER_PICK, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SPACE_AFTER_PICK, true),
        D("vb_space_edge", dev.vibeboard.engine.HitEngine.SPACE_PREF, dev.vibeboard.engine.HitEngine.DEFAULT, true),
        D("vb_space_long_press", dev.vibeboard.typing.VbTypingSettings.PREF_SPACE_LONG_PRESS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SPACE_LONG_PRESS, "nothing"),
        D("vb_space_swipe_vertical", dev.vibeboard.typing.VbTypingSettings.PREF_SPACE_SWIPE_VERTICAL, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SPACE_SWIPE_VERTICAL, true),
        D("vb_spellcheck_underline", dev.vibeboard.typing.VbTypingSettings.PREF_SPELLCHECK_UNDERLINE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SPELLCHECK_UNDERLINE, false),
        D("vb_spelling_channel", dev.vibeboard.shadow.LiveDecoder.PREF_SPELLING_CHANNEL, dev.vibeboard.shadow.LiveDecoder.DEFAULT_SPELLING_CHANNEL, false),   // the one default changed on purpose (2026-11-28: the user asked for it off)
        D("vb_strip_paste", dev.vibeboard.strip.PasteStrip.PREF, dev.vibeboard.strip.PasteStrip.DEFAULT, true),
        D("vb_strip_paste_ended", dev.vibeboard.strip.PasteStrip.PREF_ENDED, dev.vibeboard.strip.PasteStrip.DEFAULT, true),
        D("vb_swipe_personal", dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_PERSONAL, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_PERSONAL, true),
        D("vb_swipe_preview_text", dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_PREVIEW_TEXT, false),
        D("vb_swipe_typing", dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_TYPING, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_TYPING, false),
        D("vb_test_hook", dev.vibeboard.engine.TestHook.PREF, dev.vibeboard.engine.TestHook.DEFAULT, false),
        D("vb_test_offsets.txt", dev.vibeboard.engine.TestHook.OFFSETS_FILE, dev.vibeboard.engine.TestHook.DEFAULT, false),
        D("vb_touch_tail", dev.vibeboard.engine.KeyPriors.PREF_TOUCH_TAIL, dev.vibeboard.engine.KeyPriors.DEFAULT_TOUCH_TAIL, false),   // generation 1 turned it on; generation 4 (a correction: installs follow it) turned it off again
        D("vb_number_row_by_touch", dev.vibeboard.engine.KeyPriors.PREF_NUMBER_ROW_TOUCH, dev.vibeboard.engine.KeyPriors.DEFAULT_NUMBER_ROW_TOUCH, true),   // comparison aid, new in 0.3.1-rc7 (the rule of rc4 and rc6: on)
        D("vb_acronym_trust", dev.vibeboard.typing.AcroWord.PREF, dev.vibeboard.typing.AcroWord.DEFAULT, true),   // new key (0.3.2): "Trust taps more in acronyms", on for every install (no earlier state to keep)
        D("vb_free_rest_limits", dev.vibeboard.engine.KeyPriors.PREF_FREE_REST_LIMITS, dev.vibeboard.engine.KeyPriors.DEFAULT_FREE_REST_LIMITS, false),   // comparison aid, new in 0.3.1-rc7 (off: Free as before rc4; a correction)
        D("vb_prevmsg_shadow", dev.vibeboard.predict.VbPredict.PREF_PREVMSG_SHADOW, dev.vibeboard.predict.VbPredict.DEFAULT_PREVMSG_SHADOW, false),   // generation 1 (was on)
        D("show_emoji_key", Settings.PREF_SHOW_EMOJI_KEY, Defaults.PREF_SHOW_EMOJI_KEY, true),   // generation 2 (was off)
        D("theme_colors", Settings.PREF_THEME_COLORS, Defaults.PREF_THEME_COLORS, "light"),   // generation 2 (was swiftkey, the black theme)
        D("vb_swipe_start_ms", VbTypingSettings.PREF_SWIPE_START_MS, VbTypingSettings.DEFAULT_SWIPE_START, "200"),   // generation 1 (was off)
        D("auto_cap", Settings.PREF_AUTO_CAP, Defaults.PREF_AUTO_CAP, true),   // generation 1 (was off)
        D("use_double_space_period", Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, true),   // generation 1 (was off)
        D("backspace_reverts_autocorrect", Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, Defaults.PREF_BACKSPACE_REVERTS_AUTOCORRECT, true),   // generation 1 (was off)
        D("vb_underline_only_in_text", dev.vibeboard.typing.VbTypingSettings.PREF_UNDERLINE_ONLY_IN_TEXT, dev.vibeboard.typing.VbTypingSettings.DEFAULT_UNDERLINE_ONLY_IN_TEXT, true),
        D("vb_url_field_search_mode", dev.vibeboard.typing.VbTypingSettings.PREF_URL_FIELD_SEARCH_MODE, dev.vibeboard.typing.VbTypingSettings.DEFAULT_URL_FIELD_SEARCH_MODE, true),
        D("vb_word_memory", dev.vibeboard.typing.VbTypingSettings.PREF_WORD_MEMORY, dev.vibeboard.typing.VbTypingSettings.DEFAULT_WORD_MEMORY, true),
        D("vb_comma_width", Settings.PREF_VB_COMMA_WIDTH, Defaults.PREF_VB_COMMA_WIDTH, 100),
        D("vb_enter_width", Settings.PREF_VB_ENTER_WIDTH, Defaults.PREF_VB_ENTER_WIDTH, 50),
        D("vb_move_keys_in_url_fields", dev.vibeboard.engine.KeyPriors.URL_MOVE_PREF, dev.vibeboard.engine.KeyPriors.URL_MOVE_DEFAULT, false),
        D("vb_function_key_targets", dev.vibeboard.engine.FnKeys.PREF, dev.vibeboard.engine.FnKeys.DEFAULT, false),
        D("vb_greek_popups", Settings.PREF_VB_GREEK_POPUPS, Defaults.PREF_VB_GREEK_POPUPS, true),
        D("vb_haptic_profile", Settings.PREF_VB_HAPTIC_PROFILE, Defaults.PREF_VB_HAPTIC_PROFILE, "cherry_brown"),
        D("vb_haptic_release", Settings.PREF_VB_HAPTIC_RELEASE, Defaults.PREF_VB_HAPTIC_RELEASE, false),
        D("vb_haptic_strength", Settings.PREF_VB_HAPTIC_STRENGTH, Defaults.PREF_VB_HAPTIC_STRENGTH, 60),
        D("vb_haptic_style", Settings.PREF_VB_HAPTIC_STYLE, Defaults.PREF_VB_HAPTIC_STYLE, "vibeboard"),
        D("vb_number_keys", Settings.PREF_VB_NUMBER_KEYS, Defaults.PREF_VB_NUMBER_KEYS, "none"),
        D("vb_slide_opens_popup", Settings.PREF_VB_SLIDE_POPUP, Defaults.PREF_VB_SLIDE_POPUP, true),
        D("vb_slide_opens_popup_letters", Settings.PREF_VB_SLIDE_POPUP_LETTERS, Defaults.PREF_VB_SLIDE_POPUP_LETTERS, true),
        D("vb_slide_opens_popup_distance", Settings.PREF_VB_SLIDE_POPUP_DISTANCE, Defaults.PREF_VB_SLIDE_POPUP_DISTANCE, 50),
        D("vb_start_suggestions_enabled", Settings.PREF_VB_START_ENABLED, Defaults.PREF_VB_START_ENABLED, true),
        D("vb_symbols_width", Settings.PREF_VB_SYMBOLS_WIDTH, Defaults.PREF_VB_SYMBOLS_WIDTH, 50),
        // defaults that are not constants of their own (read where they are used, or written in the screen)
        D("vb_hints_follow_labels", dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_PREF, dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_DEFAULT, true),
        D("vb_symbol_keys", dev.vibeboard.engine.SymbolPos.PREF, dev.vibeboard.engine.SymbolPos.DEFAULT, "moving"),
        D("vb_self_popup", dev.vibeboard.layout.SelfPopup.PREF, dev.vibeboard.layout.SelfPopup.DEFAULT, false),
        D("vb_debug_editor_trace", VbTypingSettings.PREF_DEBUG_EDITOR_TRACE, scanned("VbTypingSettings.PREF_DEBUG_EDITOR_TRACE"), "false"),
        D("vb_debug_trace_private", VbTypingSettings.PREF_DEBUG_TRACE_PRIVATE, scanned("VbTypingSettings.PREF_DEBUG_TRACE_PRIVATE"), "false"),
        D("vb_custom_gamma", dev.vibeboard.engine.ContextWeight.PREF, scanned("ContextWeight.PREF"), "false"),
    ) }

    @Test
    fun theExportedDefaultsAreTheTableDefaults() {
        val exported = dev.vibeboard.collect.SettingsBlock.known()
        val wrong = table.filter { it.key != "vb_test_offsets.txt" && exported[it.key].toString() != it.now.toString() }.map { it.key }
        assertTrue(wrong.isEmpty() || wrong.all { it.startsWith("vb_debug_") || it == "vb_custom_gamma" }, "export defaults differ: $wrong")
    }

    @Test
    fun everyDefaultIsWhatItWasOnMain() {
        assertTrue(table.size > 90, "the table lost rows: ${table.size}")
        val changed = table.filter { it.now.toString() != it.onMain.toString() }.map { "${it.key}: ${it.onMain} -> ${it.now}" }
        assertTrue(changed.isEmpty(), "defaults changed: $changed")
    }

    @Test
    fun noPreferenceKeyWasRenamed() {
        val renamed = table.filter { it.keyConst != it.key }.map { "${it.key}: now ${it.keyConst}" }
        assertTrue(renamed.isEmpty(), "preference keys renamed: $renamed")
        assertEquals(table.size, table.map { it.key }.toSet().size, "a key twice in the table")
    }

    // ---- the defaults written in the screens' sources
    private val main: File = listOf("src/main/java", "app/src/main/java").map(::File).first { it.isDirectory }
    private fun sources(): String = listOf("dev/vibeboard", "helium314/keyboard/settings").flatMap { dir ->
        File(main, dir).walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList()
    }.joinToString("\n")

    private val switchRow = Regex("""SwitchPreference\(\s*(?:name\s*=\s*)?stringResource\(R\.string\.\w+\),\s*(?:modifier\s*=[^,]*,\s*)?key\s*=\s*([\w.]+),\s*default\s*=\s*([^,\n)]+)""")
    private val settingRow = Regex("""Setting\(context,\s*([\w.]+),(?:[^{}]|\n)*?\)\s*\{\s*(?:dev\.vibeboard\.\w+\.)?(?:Dependent)?SwitchPreference\(\s*(?:it|setting),\s*([\w.]+)""")
    private fun norm(s: String) = s.replace(Regex("""dev\.vibeboard\.[a-z]+\."""), "")

    /** key expression -> default expression, as written in the sources now */
    private val scannedPairs: Map<String, String> by lazy {
        val text = sources()
        (switchRow.findAll(text) + settingRow.findAll(text)).associate { norm(it.groupValues[1]) to norm(it.groupValues[2]).trim() }
    }
    private fun scanned(keyExpr: String): String = scannedPairs[keyExpr] ?: "not found"

    /** the rows that were `key = X, default = Y` (or Setting rows with a switch) on main, outside HeliBoard's own */
    private val onMainPairs = """
        CollectPrefs.DEBUG_OVERLAY=CollectPrefs.DEF_DEBUG_OVERLAY
        CollectPrefs.TAP_SAMPLE=CollectPrefs.DEF_TAP_SAMPLE
        CollectPrefs.TIMING=CollectPrefs.DEF_TIMING
        CollectPrefs.TOUCH=CollectPrefs.DEF_TOUCH
        CollectPrefs.TUNING=CollectPrefs.DEF_TUNING
        CollectPrefs.WARNINGS=CollectPrefs.DEF_WARNINGS
        ContextWeight.PREF=false
        CorrLog.PREF=CorrLog.DEFAULT
        DecisionInspector.PREF=DecisionInspector.DEFAULT
        DecoderShadow.PREF=DecoderShadow.DEFAULT
        HitEngine.PREF=HitEngine.DEFAULT
        KeyLabels.HINTS_FOLLOW_PREF=KeyLabels.HINTS_FOLLOW_DEFAULT
        KeyPriors.LABELS_FREE_PREF=KeyPriors.LABELS_FREE_DEFAULT
        KeyPriors.LABELS_PROTECTED_PREF=KeyPriors.LABELS_PROTECTED_DEFAULT
        KeyPriors.URL_PREF=KeyPriors.URL_DEFAULT
        KeyViz.PREF=KeyViz.DEFAULT
        KeyViz.PREF_EXACT=KeyViz.DEFAULT_EXACT
        KeyViz.PREF_MODEL=KeyViz.DEFAULT_MODEL
        KeyViz.PREF_MOTION=KeyViz.DEFAULT_MOTION
        KeyViz.PREF_SHAPES=KeyViz.DEFAULT_SHAPES
        LearnedBackup.PREF=LearnedBackup.DEFAULT
        LlmPrefs.COMPARE=false
        LlmPrefs.CUSTOM_MIX=false
        LlmPrefs.PREDICTIONS=true
        LlmPrefs.SHADOW=inst != null
        LlmPrefs.WAIT=true
        ModelKeyPriors.PREF=ModelKeyPriors.DEFAULT
        PersonalPrefs.PREF=PersonalPrefs.DEFAULT
        PostureBadge.PREF=PostureBadge.DEFAULT
        Quiet.PREF=Quiet.DEFAULT
        Settings.PREF_VB_GREEK_POPUPS=Defaults.PREF_VB_GREEK_POPUPS
        Settings.PREF_VB_HAPTIC_RELEASE=Defaults.PREF_VB_HAPTIC_RELEASE
        Settings.PREF_VB_SLIDE_POPUP=Defaults.PREF_VB_SLIDE_POPUP
        Settings.PREF_VB_SLIDE_POPUP_LETTERS=Defaults.PREF_VB_SLIDE_POPUP_LETTERS
        Settings.PREF_VB_START_ENABLED=Defaults.PREF_VB_START_ENABLED
        VbLearner.PREF=VbLearner.DEFAULT
        VbLearner.PREF_LEARN_GAMMA=VbLearner.DEFAULT_LEARN_GAMMA
        VbPosture.PREF=VbPosture.DEFAULT
        VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK=VbTypingSettings.DEFAULT_ABSORB_SPACE_AFTER_PICK
        VbTypingSettings.PREF_AUTOCORRECT_INDICATOR=VbTypingSettings.DEFAULT_AUTOCORRECT_INDICATOR
        VbTypingSettings.PREF_AUTOSPACE_IMMEDIATE=VbTypingSettings.DEFAULT_AUTOSPACE_IMMEDIATE
        VbTypingSettings.PREF_AUTOSPACE_KEEP_DOMAINS=VbTypingSettings.DEFAULT_AUTOSPACE_KEEP_DOMAINS
        VbTypingSettings.PREF_AUTOSPACE_SKIP_SINGLE_LETTER=VbTypingSettings.DEFAULT_AUTOSPACE_SKIP_SINGLE_LETTER
        VbTypingSettings.PREF_AUTO_I=VbTypingSettings.DEFAULT_AUTO_I
        VbTypingSettings.PREF_BACKSPACE_ON_PRESS=VbTypingSettings.DEFAULT_BACKSPACE_ON_PRESS
        VbTypingSettings.PREF_BEST_IN_MIDDLE=VbTypingSettings.DEFAULT_BEST_IN_MIDDLE
        VbTypingSettings.PREF_COMPLETIONS=VbTypingSettings.DEFAULT_COMPLETIONS
        VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN=VbTypingSettings.DEFAULT_CORRECT_IN_OVERRIDDEN
        VbTypingSettings.PREF_DEBUG_EDITOR_TRACE=false
        VbTypingSettings.PREF_DEBUG_TRACE_PRIVATE=false
        VbTypingSettings.PREF_DECODER_CASCADE=VbTypingSettings.DEFAULT_DECODER_CASCADE
        VbTypingSettings.PREF_DECODER_CORRECTS=VbTypingSettings.DEFAULT_DECODER_CORRECTS
        VbTypingSettings.PREF_DIGITS_IN_WORDS=VbTypingSettings.DEFAULT_DIGITS_IN_WORDS
        VbTypingSettings.PREF_EXPAND_SHORTCUTS=VbTypingSettings.DEFAULT_EXPAND_SHORTCUTS
        VbTypingSettings.PREF_FIX_DIGIT_SLIPS=VbTypingSettings.DEFAULT_FIX_DIGIT_SLIPS
        VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE=VbTypingSettings.DEFAULT_HIDE_COMPOSING_UNDERLINE
        VbTypingSettings.PREF_HOLD_BACKSPACE_WORDS=VbTypingSettings.DEFAULT_HOLD_BACKSPACE_WORDS
        VbTypingSettings.PREF_KEEP_LOWERCASE=VbTypingSettings.DEFAULT_KEEP_LOWERCASE
        VbTypingSettings.PREF_LEARNED_CAPITALS=VbTypingSettings.DEFAULT_LEARNED_CAPITALS
        VbTypingSettings.PREF_LEARNED_CORRECTIONS=VbTypingSettings.DEFAULT_LEARNED_CORRECTIONS
        VbTypingSettings.PREF_LEARN_ON_RESTORE=VbTypingSettings.DEFAULT_LEARN_ON_RESTORE
        VbTypingSettings.PREF_MODEL_EVERY_WORD=VbTypingSettings.DEFAULT_MODEL_EVERY_WORD
        VbTypingSettings.PREF_PERSONAL_PREDICTIONS=VbTypingSettings.DEFAULT_PERSONAL_PREDICTIONS
        VbTypingSettings.PREF_PREV_MESSAGE_CONTEXT=VbTypingSettings.DEFAULT_PREV_MESSAGE_CONTEXT
        VbTypingSettings.PREF_PUNCT_EATS_TYPED_SPACE=VbTypingSettings.DEFAULT_PUNCT_EATS_TYPED_SPACE
        VbTypingSettings.PREF_REPAIR_MISSING_SPACES=VbTypingSettings.DEFAULT_REPAIR_MISSING_SPACES
        VbTypingSettings.PREF_REPAIR_STRAY_SPACES=VbTypingSettings.DEFAULT_REPAIR_STRAY_SPACES
        VbTypingSettings.PREF_SPACE_AFTER_PICK=VbTypingSettings.DEFAULT_SPACE_AFTER_PICK
        VbTypingSettings.PREF_SPACE_SWIPE_VERTICAL=VbTypingSettings.DEFAULT_SPACE_SWIPE_VERTICAL
        VbTypingSettings.PREF_SPELLCHECK_UNDERLINE=VbTypingSettings.DEFAULT_SPELLCHECK_UNDERLINE
        VbTypingSettings.PREF_SPELLING_CHANNEL=VbTypingSettings.DEFAULT_SPELLING_CHANNEL
        VbTypingSettings.PREF_STRIP_PASTE=VbTypingSettings.DEFAULT_STRIP_PASTE
        VbTypingSettings.PREF_SWIPE_PERSONAL=VbTypingSettings.DEFAULT_SWIPE_PERSONAL
        VbTypingSettings.PREF_SWIPE_PREVIEW_TEXT=VbTypingSettings.swipePreviewText
        VbTypingSettings.PREF_SWIPE_TYPING=VbTypingSettings.DEFAULT_SWIPE_TYPING
        VbTypingSettings.PREF_UNDERLINE_ONLY_IN_TEXT=VbTypingSettings.DEFAULT_UNDERLINE_ONLY_IN_TEXT
        VbTypingSettings.PREF_URL_FIELD_SEARCH_MODE=VbTypingSettings.DEFAULT_URL_FIELD_SEARCH_MODE
        VbTypingSettings.PREF_WORD_MEMORY=VbTypingSettings.DEFAULT_WORD_MEMORY
    """.trimIndent().lines().filter { it.isNotBlank() }.map { it.trim().substringBefore("=") to it.trim().substringAfter("=") }

    /** merged into one row (MergedRows.kt): the row reads and writes both preferences, its own test is below */
    private val merged = setOf("VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE", "VbTypingSettings.PREF_UNDERLINE_ONLY_IN_TEXT",
        "VbTypingSettings.PREF_SPACE_AFTER_PICK", "VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK", "KeyPriors.LABELS_PROTECTED_PREF", "KeyPriors.LABELS_FREE_PREF")

    @Test
    fun screensWriteTheDefaultsTheyHadOnMain() {
        assertTrue(onMainPairs.size > 60, "the list of pairs from main is short: ${onMainPairs.size}")
        val wrong = ArrayList<String>()
        for ((key, default) in onMainPairs) {
            if (key in merged) continue
            val now = scannedPairs[key]
            if (now == null) wrong.add("$key: no row writes its default any more (main: $default)")
            else if (now != default) wrong.add("$key: $default -> $now")
        }
        assertTrue(wrong.isEmpty(), "defaults written in the screens changed: $wrong")
    }

    @Test
    fun mergedRowsStartWhereTheOldRowsStarted() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_defaults_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        // nothing stored: the old rows showed "no underline" off, "only in text fields" on, "real space" on, "absorb" off
        assertEquals(UnderlineStyle.TEXT_FIELDS, UnderlineStyle.read(prefs))
        assertEquals(PickSpaceStyle.REAL_ABSORB, PickSpaceStyle.read(prefs))   // generation 1: absorbing is on
        assertEquals(false, VbTypingSettings.DEFAULT_HIDE_COMPOSING_UNDERLINE)
        assertEquals(true, VbTypingSettings.DEFAULT_UNDERLINE_ONLY_IN_TEXT)
        assertEquals(true, VbTypingSettings.DEFAULT_SPACE_AFTER_PICK)
        assertEquals(true, VbTypingSettings.DEFAULT_ABSORB_SPACE_AFTER_PICK)
    }

    @Test
    fun mergedRowsKeepEveryOldState() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_merged_test", Context.MODE_PRIVATE)
        // every combination of the old switches reads as one choice, and writing that choice gives a combination that behaves the same
        for (hide in listOf(false, true)) for (only in listOf(false, true)) {
            prefs.edit().clear().putBoolean(VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE, hide).putBoolean(VbTypingSettings.PREF_UNDERLINE_ONLY_IN_TEXT, only).commit()
            val style = UnderlineStyle.read(prefs)
            assertEquals(when { hide -> UnderlineStyle.NEVER; only -> UnderlineStyle.TEXT_FIELDS; else -> UnderlineStyle.EVERYWHERE }, style)
            UnderlineStyle.write(prefs, style)
            assertEquals(style, UnderlineStyle.read(prefs), "hide=$hide only=$only")
        }
        for (after in listOf(false, true)) for (absorb in listOf(false, true)) {
            prefs.edit().clear().putBoolean(VbTypingSettings.PREF_SPACE_AFTER_PICK, after).putBoolean(VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK, absorb).commit()
            val style = PickSpaceStyle.read(prefs)
            assertEquals(when { !after -> PickSpaceStyle.AUTOMATIC; absorb -> PickSpaceStyle.REAL_ABSORB; else -> PickSpaceStyle.REAL }, style)
            PickSpaceStyle.write(prefs, style)
            assertEquals(style, PickSpaceStyle.read(prefs), "after=$after absorb=$absorb")
        }
        // choosing writes the real preferences, with the effects the old rows had
        UnderlineStyle.write(prefs, UnderlineStyle.EVERYWHERE)
        assertEquals(false, prefs.getBoolean(VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE, true))
        assertEquals(false, prefs.getBoolean(VbTypingSettings.PREF_UNDERLINE_ONLY_IN_TEXT, true))
        PickSpaceStyle.write(prefs, PickSpaceStyle.REAL_ABSORB)
        assertEquals(true, prefs.getBoolean(VbTypingSettings.PREF_SPACE_AFTER_PICK, false))
        assertEquals(true, prefs.getBoolean(VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK, false))
    }

    /**
     * The table above pins the legacy on/off switch (KeyPriors.DEFAULT), not the key-target mode the keyboard actually starts in, nor the per-mode label
     * switches: flipping the mode default would have passed unnoticed. These are the values now; changing one is a decision, made with this test edited.
     */
    @Test
    fun theKeyTargetModeAndLabelDefaultsArePinned() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_defaults_pin_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(dev.vibeboard.engine.decode.TapMode.BALANCED, dev.vibeboard.engine.KeyPriors.DEFAULT_MODE)
        assertEquals(dev.vibeboard.engine.decode.TapMode.BALANCED, dev.vibeboard.engine.KeyPriors.modeFrom(prefs), "a fresh install starts with key targets on Balanced")
        assertEquals(true, dev.vibeboard.engine.KeyPriors.LABELS_PROTECTED_DEFAULT)
        assertEquals(true, dev.vibeboard.engine.KeyPriors.LABELS_FREE_DEFAULT)
        assertEquals(true, dev.vibeboard.engine.KeyPriors.labelsFrom(prefs, dev.vibeboard.engine.decode.TapMode.PROTECTED))
        assertEquals(true, dev.vibeboard.engine.KeyPriors.labelsFrom(prefs, dev.vibeboard.engine.decode.TapMode.BALANCED))
        assertEquals(true, dev.vibeboard.engine.KeyPriors.labelsFrom(prefs, dev.vibeboard.engine.decode.TapMode.FREE))
        assertEquals(false, dev.vibeboard.engine.KeyPriors.labelsFrom(prefs, dev.vibeboard.engine.decode.TapMode.OFF))
    }
}
