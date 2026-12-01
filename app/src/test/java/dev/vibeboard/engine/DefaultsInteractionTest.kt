// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import dev.vibeboard.collect.VbLearner
import dev.vibeboard.collect.VbPosture
import dev.vibeboard.engine.decode.KeyPriorParams
import dev.vibeboard.engine.decode.PunctuationPrior
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.decode.TouchModel
import dev.vibeboard.settings.DefaultGenerations
import dev.vibeboard.shadow.ShadowTouch
import helium314.keyboard.latin.settings.Settings
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Defaults that meet (docs/engine-decoder.md, "Release guards for the key decision"). The distorted keyboard of 0.3.1-rc2 came from three changes checked one at
 * a time that met for the first time on phones. Here every pair of changed defaults that reaches the key decision is measured with the at-rest properties of
 * [AtRestGuardTest] in all four combinations (both as before, each alone, both together), every other factor at its shipped value, in each mode with context
 * and over the learner's range when learning is on. The pairs come from two sources the next change has to go through:
 *  - the settings whose defaults changed in [DefaultGenerations.GENERATIONS] (old and new values read from the table itself); a new row whose key this test
 *    does not know fails [everyChangedDefaultIsClassified] until it is classified here as a factor (with what it does to the decision) or as not reaching it;
 *  - the constants that feed the decision, listed in docs/constants-provenance.md (sections ShadowTouch.kt, TapField.kt, KeyPriors.kt); each is a factor
 *    with its value as recorded here and its previous value, a guard, or not a factor with a reason. A constant whose value in the code differs from the
 *    recorded one fails [everyDecisionConstantIsRecordedAtItsValue]: record the change (previous = the old recorded value), and the pairs test the new value
 *    against the old one with every other factor.
 */
class DefaultsInteractionTest {
    /** One configuration of all factors; [shipped] is what a fresh install of this build has. */
    data class Setup(
        val mode: TapMode, val tail: Boolean, val learn: Boolean, val model: Boolean, val centers: String, val shapes: Boolean, val emoji: Boolean,
        val gammaPlainP: Double, val gammaPlainB: Double, val gammaPlainF: Double, val gammaTailP: Double, val gammaTailB: Double, val gammaTailF: Double,
        val cap: Double, val core: Double, val taperEnd: Double, val softReach: Double, val tailW: Double, val tailS: Double,
        val sd: Double, val slip: Double, val floor: Double, val punctBase: Double,
        val digitsByTouch: Boolean, val digitLead: Double, val restLimits: Boolean,
    )

    /** A factor: its name, the value before and the value now, and what it sets. */
    class Factor(val name: String, val old: Any, val new: Any, val set: (Setup, Any) -> Setup) {
        val active: Boolean get() = old.toString() != new.toString()
    }

    @Test fun everyChangedDefaultIsClassified() {
        val keys = DefaultGenerations.GENERATIONS.flatMap { it.changes }.map { it.key }.distinct()
        val unknown = keys.filter { it !in SETTING_EFFECTS && it !in NOT_DECISION_SETTINGS }
        assertTrue(unknown.isEmpty(), "changed defaults this test does not know: $unknown. Add each to SETTING_EFFECTS (what it does to the key decision) or to NOT_DECISION_SETTINGS (why it does not reach it)")
    }

    @Test fun everySettingThatReachesTheDecisionSaysHowInstallsGetItsDefault() {
        // a NEW setting is a new default too: its default reaches every install that never set it. Every Vibeboard setting is known here; those that reach the key
        // decision or the touch term say how installs made before get the current default: "frozen" (a DefaultGenerations row; only fresh installs get it) or "follows"
        // (a correction row, or no row: every install that never set it). A setting this test does not know fails until it is classified.
        val all = dev.vibeboard.collect.VbSettingDefaults.all().keys
        val unknown = all - KNOWN_SETTINGS
        assertTrue(unknown.isEmpty(), "settings this test does not know: $unknown. Add each to KNOWN_SETTINGS and, if it changes which key a tap gets or the touch term, " +
            "to DECISION_SETTINGS with \"frozen\" (give it a DefaultGenerations row) or \"follows\" (every install that never set it gets the default at once)")
        val wrong = DECISION_SETTINGS.filter { (k, v) -> policyOf(k) != v }
        assertTrue(wrong.isEmpty(), "recorded policies that disagree with the code: " + wrong.map { (k, v) -> "$k recorded $v, is ${policyOf(k)}" })
        assertTrue((DECISION_SETTINGS.keys - all).isEmpty(), "DECISION_SETTINGS names settings that do not exist: ${DECISION_SETTINGS.keys - all}")
    }

    @Test fun everyDecisionDefaultChangeSaysWhetherInstallsFollow() {
        // a new default of a setting that feeds the key decision or the touch term must say, on purpose, whether existing installs are frozen at the old value
        // or follow it (a correction): the choice decided what 0.3.1-rc2's installs kept after the tail was turned off again
        val rows = DefaultGenerations.GENERATIONS.flatMap { g -> g.changes.filter { it.key in SETTING_EFFECTS && it.active }.map { "${g.id}:${it.key}" to it.correction } }
        val missing = rows.filter { it.first !in INSTALL_POLICY }.map { it.first }
        assertTrue(missing.isEmpty(), "changed defaults of the key decision without a recorded choice: $missing. Decide whether existing installs are frozen at the old value " +
            "(Change.correction = false) or follow the new default (correction = true), and record it in INSTALL_POLICY")
        val differ = rows.filter { it.first in INSTALL_POLICY && INSTALL_POLICY[it.first] != it.second }
        assertTrue(differ.isEmpty(), "the generations table and INSTALL_POLICY disagree: " + differ.joinToString { "${it.first} correction=${it.second}, recorded ${INSTALL_POLICY[it.first]}" })
        val stale = INSTALL_POLICY.keys - rows.map { it.first }.toSet()
        assertTrue(stale.isEmpty(), "INSTALL_POLICY names rows that do not exist (or no longer change anything): $stale")
    }

    @Test fun everyDecisionConstantIsRecordedAtItsValue() {
        val listed = registryConstants()
        assertTrue(listed.size >= 20, "the registry sections were not read (${listed.size} constants): docs/constants-provenance.md moved?")
        val unknown = listed.filter { it !in CONSTANTS.map { c -> c.name } && it !in GUARDS.map { g -> g.name } && it !in NOT_FACTORS && !it.isNameOrCode() }
        assertTrue(unknown.isEmpty(), "constants of the key decision this test does not know: $unknown. Add each to CONSTANTS (with its previous value), GUARDS or NOT_FACTORS")
        val moved = (CONSTANTS.map { Triple(it.name, it.live(), it.recorded) } + GUARDS.map { Triple(it.name, it.live(), it.recorded) }).filter { it.second.toString() != it.third.toString() }
        assertTrue(moved.isEmpty(), "constants changed since they were recorded: " + moved.joinToString { "${it.first} is ${it.second}, recorded ${it.third}" } +
            ". Record the change in CONSTANTS (previous = the recorded value, recorded = the new one): the pairs then test the new value against the old with every other factor. " +
            "A constant reaches every install at once (nothing can be frozen): if existing installs must keep the old behavior, make it a setting with a row in DefaultGenerations")
    }

    @Test fun everyPairOfChangedDefaultsKeepsTheAtRestProperties() {
        val v = results.violations
        println("INTER factors: " + factors().joinToString { "${it.name} ${it.old} -> ${it.new}" + (if (it.active) "" else " (dormant)") })
        println("INTER pairs ${results.pairs}, setups ${results.setups}, maps ${results.maps}, violations ${v.size}")
        assertTrue(v.isEmpty(), "${v.size} violation(s); the first ones:\n" + v.take(25).joinToString("\n"))
    }

    @Test fun theCombinationOf031rc2IsCaught() {
        // the number row by touch and Free's limits at rest off (0.3.1-rc2), the shipped tail and starting weight: the properties fail on the digits
        val rc2 = shipped().copy(digitsByTouch = false, digitLead = 0.0, restLimits = false)
        val v = check(rc2, "0.3.1-rc2's rule")
        println("INTER 0.3.1-rc2 combination: ${v.size} violations, digits ${v.count { "digit" in it || it.contains("'1'") || it.contains("'5'") }}; first: ${v.firstOrNull()}")
        assertTrue(v.any { it.contains("of its cell (bound ${AtRestGuardTest.MIN_DIGIT_SHARE})") }, "the 0.3.1-rc2 combination passed the digit property")
        // and in that rule, the two changed defaults of the incident one at a time and together (Balanced, empty field, printed centers): the digits' smallest share
        for (tail in listOf(false, true)) for (g in listOf(0.5, KeyPriors.GAMMA_TAIL_BALANCED)) {
            val s = rc2.copy(tail = tail, gammaPlainB = if (tail) rc2.gammaPlainB else g, gammaTailB = g, learn = false, model = false)
            val c = configs(s, TapMode.BALANCED).first()
            val r = AtRest.regions(AtRest.field(c, AtRest.EMPTY_FIELD), c.layout)
            println("INTER 0.3.1-rc2 rule, Balanced, tail=$tail weight $g: digits keep at least %.3f of their cells at an empty field".format(java.util.Locale.ROOT, AtRest.digits.minOf { r.ownShare(it) }))
        }
    }

    companion object {
        fun shipped() = Setup(
            mode = KeyPriors.DEFAULT_MODE, tail = KeyPriors.DEFAULT_TOUCH_TAIL, learn = VbLearner.DEFAULT_LEARN_GAMMA, model = ModelKeyPriors.DEFAULT,
            // posture centers are dormant until both calibration rounds exist: a fresh install has none
            centers = "none", shapes = KeyViz.DEFAULT_SHAPES, emoji = helium314.keyboard.latin.settings.Defaults.PREF_SHOW_EMOJI_KEY,
            gammaPlainP = KeyPriors.GAMMA_PLAIN_PROTECTED, gammaPlainB = KeyPriors.GAMMA_PLAIN_BALANCED, gammaPlainF = KeyPriors.GAMMA_PLAIN_FREE,
            gammaTailP = KeyPriors.GAMMA_TAIL_PROTECTED, gammaTailB = KeyPriors.GAMMA_TAIL_BALANCED, gammaTailF = KeyPriors.GAMMA_TAIL_FREE,
            cap = TapFieldParams.BALANCED_CAP, core = TapFieldParams.BALANCED_CORE, taperEnd = TapFieldParams.BALANCED_TAPER_END, softReach = TapFieldParams.FREE_SOFT_REACH,
            tailW = TapFieldParams.TOUCH_TAIL_WEIGHT, tailS = TapFieldParams.TOUCH_TAIL_SCALE, sd = ShadowTouch.DEFAULT_SD, slip = ShadowTouch.SLIP,
            floor = KeyPriors.UNKNOWN_FLOOR, punctBase = PunctuationPrior.BASE,
            // the Developer switches of 0.3.1-rc7 at their defaults: the number row by touch on, Free's limits at a word start off
            digitsByTouch = KeyPriors.DEFAULT_NUMBER_ROW_TOUCH, digitLead = TapFieldParams.DIGIT_LEAD, restLimits = KeyPriors.DEFAULT_FREE_REST_LIMITS,
        )

        /** what a changed default of [DefaultGenerations] does to the key decision (key: the stored preference) */
        val SETTING_EFFECTS: Map<String, (Setup, Any) -> Setup> = mapOf(
            KeyPriors.MODE_PREF to { s, v -> s.copy(mode = TapMode.of(v as String) ?: TapMode.OFF) },
            KeyPriors.PREF_TOUCH_TAIL to { s, v -> s.copy(tail = v as Boolean) },
            VbLearner.PREF_LEARN_GAMMA to { s, v -> s.copy(learn = v as Boolean) },
            ModelKeyPriors.PREF to { s, v -> s.copy(model = v as Boolean) },
            // "Key centers per posture": once both calibration rounds exist, the centers the decision uses are the posture's learned ones
            VbPosture.PREF to { s, v -> s.copy(centers = if (v as Boolean) "typical" else "none") },
            // "Show key shapes": the decision is drawn; the drawn borders must then be the decision
            KeyViz.PREF_SHAPES to { s, v -> s.copy(shapes = v as Boolean) },
            // the emoji key in the bottom row: the space bar is one key narrower
            Settings.PREF_SHOW_EMOJI_KEY to { s, v -> s.copy(emoji = v as Boolean) },
            // "Free: Balanced's limits until a word's first key" (Developer; off since 0.3.1-rc7)
            KeyPriors.PREF_FREE_REST_LIMITS to { s, v -> s.copy(restLimits = v as Boolean) },
        )

        /**
         * For every change of a default that reaches the key decision or the touch term (a row of [DefaultGenerations] whose key is in [SETTING_EFFECTS]): whether
         * existing installs FOLLOW it (true: a correction, [DefaultGenerations.Change.correction]; they get the new default) or are FROZEN at the old value (false;
         * only fresh installs get the new one). Written down on purpose for each row: [everyDecisionDefaultChangeSaysWhetherInstallsFollow] fails for a new row
         * that is missing here or that disagrees with its row. Key: "generation:preference".
         */
        val INSTALL_POLICY: Map<String, Boolean> = mapOf(
            "1:" + KeyPriors.MODE_PREF to false,                 // Key targets Balanced: fresh installs only (an install made before keeps Off)
            "1:" + ModelKeyPriors.PREF to false,
            "1:" + VbLearner.PREF_LEARN_GAMMA to false,
            "1:" + KeyPriors.PREF_TOUCH_TAIL to false,           // the tail on for fresh installs (0.3.0 / 0.3.1-rc2) ...
            "1:" + VbPosture.PREF to false,
            "2:" + Settings.PREF_SHOW_EMOJI_KEY to false,
            "3:" + KeyViz.PREF_SHAPES to false,
            "4:" + KeyPriors.PREF_TOUCH_TAIL to true,            // ... and off again for every install that never set it (0.3.1-rc7, a correction)
            "4:" + KeyPriors.PREF_FREE_REST_LIMITS to true,      // Free's limits at a word start off for everyone (0.3.1-rc7, a correction)
        )

        /** every Vibeboard setting (dev.vibeboard.collect.VbSettingDefaults) known to [everySettingThatReachesTheDecisionSaysHowInstallsGetItsDefault] */
        val KNOWN_SETTINGS: Set<String> = "vb_absorb_space_after_pick vb_acronym_trust vb_auto_i vb_autocap_line_break vb_autocap_message_start vb_autocorrect_indicator vb_autospace_immediate vb_autospace_keep_domains vb_autospace_skip_single_letter vb_backspace_on_press vb_backup_learned vb_best_in_middle vb_bksp_missed_letter vb_cascade_threshold vb_cascade_wait_ms vb_collect_tap_sample vb_collect_timing vb_collect_touch vb_collect_tuning vb_collect_warnings vb_comma_width vb_compare_modes vb_completions vb_correct_in_overridden_fields vb_correct_on_enter vb_correction_log vb_custom_gamma vb_custom_gamma_value vb_custom_mix vb_custom_mix_margin vb_custom_mix_model vb_custom_mix_ngram vb_debug_editor_trace vb_debug_overlay vb_debug_prior vb_debug_trace_private vb_decision_inspector vb_decoder_cascade vb_decoder_corrects vb_decoder_shadow vb_defaults_generation vb_digits_in_words vb_enter_width vb_expand_shortcuts vb_fix_digit_slips vb_free_rest_limits vb_function_key_targets vb_greek_popups vb_haptic_profile vb_haptic_release vb_haptic_strength vb_haptic_style vb_hide_composing_underline vb_hints_follow_labels vb_hit_regions_space vb_hold_backspace_words vb_keep_lowercase vb_key_labels_free vb_key_labels_protected vb_key_priors vb_key_priors_model vb_key_targets vb_key_targets_pause_button vb_learn_gamma vb_learn_on_restore vb_learned_capitals vb_learned_corrections vb_learned_weights vb_llm_compare vb_llm_idle_unload vb_llm_predictions vb_llm_shadow vb_llm_strategy vb_llm_thread_preset vb_llm_threads vb_llm_threads_wait vb_model_every_word vb_move_keys_in_url_fields vb_number_keys vb_number_row_by_touch vb_offsets_in_url_fields vb_personal_hit_regions vb_personal_predictions vb_personal_store vb_posture_test vb_posture_touch vb_prev_message_context vb_prevmsg_shadow vb_punct_eats_typed_space vb_quiet vb_repair_missing_spaces vb_repair_stray_spaces vb_self_popup vb_shadow_sample_every vb_shape_legacy vb_shape_motion vb_show_key_shapes vb_show_key_targets vb_show_key_targets_exact vb_show_key_targets_model vb_show_posture vb_slide_opens_popup vb_slide_opens_popup_distance vb_slide_opens_popup_letters vb_space_after_pick vb_space_edge vb_space_long_press vb_space_swipe_sensitivity vb_space_swipe_vertical vb_spellcheck_underline vb_spelling_channel vb_start_suggestion_1 vb_start_suggestion_2 vb_start_suggestion_3 vb_start_suggestions_enabled vb_strip_paste vb_strip_paste_ended vb_swipe_personal vb_swipe_preview_text vb_swipe_start_ms vb_swipe_typing vb_symbol_keys vb_symbols_width vb_test_hook vb_touch_tail vb_underline_only_in_text vb_url_field_search_mode vb_word_memory ".trim().split(' ').toSet()

        /** the settings that change which key a tap gets (or the touch term, or draw the decision), with how installs made before get the current default */
        val DECISION_SETTINGS: Map<String, String> = mapOf(
            "vb_key_targets" to "frozen", "vb_key_priors" to "follows", "vb_key_priors_model" to "frozen", "vb_learn_gamma" to "frozen", "vb_custom_gamma" to "follows",
            "vb_touch_tail" to "follows", "vb_number_row_by_touch" to "follows", "vb_free_rest_limits" to "follows", "vb_posture_touch" to "frozen",
            "vb_personal_hit_regions" to "follows", "vb_offsets_in_url_fields" to "follows", "vb_move_keys_in_url_fields" to "follows", "vb_acronym_trust" to "follows",
            "vb_space_edge" to "follows", "vb_hit_regions_space" to "follows", "vb_comma_width" to "follows", "vb_enter_width" to "follows", "vb_symbols_width" to "follows",
            "vb_number_keys" to "follows", "vb_symbol_keys" to "follows", "vb_show_key_shapes" to "frozen", "vb_function_key_targets" to "follows",
        )

        /** "frozen" when the latest DefaultGenerations row of [key] keeps installs made before at the old value, else "follows" (a correction, or no row at all) */
        fun policyOf(key: String): String {
            val rows = DefaultGenerations.GENERATIONS.flatMap { it.changes }.filter { it.key == key && it.active }
            return if (rows.isNotEmpty() && !rows.last().correction) "frozen" else "follows"
        }

        /** changed defaults that do not reach the key decision, and why */
        val NOT_DECISION_SETTINGS: Map<String, String> = mapOf(
            KeyPriors.LABELS_PROTECTED_PREF to "labels drawn at the decided regions; the decision does not read it",
            KeyPriors.LABELS_FREE_PREF to "as above",
            KeyLabels.HINTS_FOLLOW_PREF to "hint labels follow the key labels; drawing only",
            dev.vibeboard.typing.VbTypingSettings.PREF_COMPLETIONS to "suggestions",
            dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_START_MS to "when a touch becomes a swipe: gesture, not the tap decision",
            dev.vibeboard.collect.CollectPrefs.TUNING to "on-device records",
            dev.vibeboard.collect.CollectPrefs.TIMING to "on-device records",
            dev.vibeboard.predict.VbPredict.PREF_PREVMSG_SHADOW to "predictions (shadow)",
            Settings.PREF_AUTO_CAP to "capitalization of the committed text",
            Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD to "text editing",
            Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT to "text editing",
            dev.vibeboard.typing.VbTypingSettings.PREF_KEEP_LOWERCASE to "capitalization of the committed text",
            dev.vibeboard.typing.VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK to "text editing",
            Settings.PREF_THEME_COLORS to "colors",
        )

        class Recorded(val name: String, val live: () -> Any, val recorded: Any, val previous: Any, val set: (Setup, Any) -> Setup)

        /**
         * The constants of the key decision with the value recorded here and the value before (the history: a change adds its own row's previous value). The
         * starting weights with the tail went from 0.5 to 0.75 / 1.0 / 1.0 in the re-tune of 2026-11-30 (docs "The constants against public typists");
         * Balanced's cap from 5 to 6 on 2026-11-29 (section 113). The others have not changed since they were introduced: dormant factors (previous = recorded).
         */
        val CONSTANTS: List<Recorded> = listOf(
            Recorded("KeyPriors.GAMMA_TAIL_PROTECTED", { KeyPriors.GAMMA_TAIL_PROTECTED }, 0.75, 0.5) { s, v -> s.copy(gammaTailP = v as Double) },
            Recorded("KeyPriors.GAMMA_TAIL_BALANCED", { KeyPriors.GAMMA_TAIL_BALANCED }, 1.0, 0.5) { s, v -> s.copy(gammaTailB = v as Double) },
            Recorded("KeyPriors.GAMMA_TAIL_FREE", { KeyPriors.GAMMA_TAIL_FREE }, 1.0, 0.5) { s, v -> s.copy(gammaTailF = v as Double) },
            Recorded("TapFieldParams.BALANCED_CAP", { TapFieldParams.BALANCED_CAP }, 6.0, 5.0) { s, v -> s.copy(cap = v as Double) },
            // the plain touch term's starts went from the common 0.5 to 0.75 / 0.55 / 0.55 in 0.3.2 (the public fit of the re-tune; docs section 126)
            Recorded("KeyPriors.GAMMA_PLAIN_PROTECTED", { KeyPriors.GAMMA_PLAIN_PROTECTED }, 0.75, 0.5) { s, v -> s.copy(gammaPlainP = v as Double) },
            Recorded("KeyPriors.GAMMA_PLAIN_BALANCED", { KeyPriors.GAMMA_PLAIN_BALANCED }, 0.55, 0.5) { s, v -> s.copy(gammaPlainB = v as Double) },
            Recorded("KeyPriors.GAMMA_PLAIN_FREE", { KeyPriors.GAMMA_PLAIN_FREE }, 0.55, 0.5) { s, v -> s.copy(gammaPlainF = v as Double) },
            Recorded("TapFieldParams.BALANCED_CORE", { TapFieldParams.BALANCED_CORE }, 0.4, 0.4) { s, v -> s.copy(core = v as Double) },
            Recorded("TapFieldParams.BALANCED_TAPER_END", { TapFieldParams.BALANCED_TAPER_END }, 0.6, 0.6) { s, v -> s.copy(taperEnd = v as Double) },
            Recorded("TapFieldParams.FREE_SOFT_REACH", { TapFieldParams.FREE_SOFT_REACH }, 0.25, 0.25) { s, v -> s.copy(softReach = v as Double) },
            Recorded("TapFieldParams.TOUCH_TAIL_WEIGHT", { TapFieldParams.TOUCH_TAIL_WEIGHT }, 0.04, 0.04) { s, v -> s.copy(tailW = v as Double) },
            Recorded("TapFieldParams.TOUCH_TAIL_SCALE", { TapFieldParams.TOUCH_TAIL_SCALE }, 4.0, 4.0) { s, v -> s.copy(tailS = v as Double) },
            Recorded("ShadowTouch.DEFAULT_SD", { ShadowTouch.DEFAULT_SD }, 0.30, 0.30) { s, v -> s.copy(sd = v as Double) },
            Recorded("ShadowTouch.SLIP", { ShadowTouch.SLIP }, 0.01, 0.01) { s, v -> s.copy(slip = v as Double) },
            Recorded("KeyPriors.UNKNOWN_FLOOR", { KeyPriors.UNKNOWN_FLOOR }, 0.05, 0.05) { s, v -> s.copy(floor = v as Double) },
            Recorded("PunctuationPrior.BASE", { PunctuationPrior.BASE }, 0.01, 0.01) { s, v -> s.copy(punctBase = v as Double) },
        )

        /** the guards of the number row fix (0.3.1-rc4): not varied in pairs (their old values are the defect); [theCombinationOf031rc2IsCaught] uses them */
        val GUARDS: List<Recorded> = listOf(
            Recorded("TapFieldParams.DIGITS_BY_TOUCH", { TapFieldParams.DIGITS_BY_TOUCH }, true, false) { s, v -> s.copy(digitsByTouch = v as Boolean) },
            Recorded("TapFieldParams.DIGIT_LEAD", { TapFieldParams.DIGIT_LEAD }, 2.0, 0.0) { s, v -> s.copy(digitLead = v as Double) },
            Recorded("TapFieldParams.FREE_REST_LIMITS", { TapFieldParams.FREE_REST_LIMITS }, true, false) { s, v -> s.copy(restLimits = v as Boolean) },
            // the Developer switch "Number row decided by touch" (0.3.1-rc7): its default is the guard's
            Recorded("KeyPriors.DEFAULT_NUMBER_ROW_TOUCH", { KeyPriors.DEFAULT_NUMBER_ROW_TOUCH }, true, false) { s, v -> s.copy(digitsByTouch = v as Boolean) },
        )

        /** registry constants of those sections that are not factors of the decision at rest */
        val NOT_FACTORS: Map<String, String> = mapOf(
            "ShadowTouch.MIN_LETTER_TAPS" to "when the fitted touch model replaces the fresh one: learning, not a fresh install",
            "ShadowTouch.TAIL_WEIGHT" to "the decoder's touch model: TapFieldParams.TOUCH_TAIL_WEIGHT (a factor)",
            "ShadowTouch.TAIL_SCALE" to "the decoder's touch model: TapFieldParams.TOUCH_TAIL_SCALE (a factor)",
            "ShadowTouch.SLIP_PRIOR_TAPS" to "learning of the slip share",
            "ShadowTouch.AVG_LETTERS" to "the decoder's word model",
            "ShadowTouch.AVG_DOUBLES" to "the decoder's word model",
            "TapFieldParams.SOFT_MAX" to "numerical bound",
            "TapFieldParams.MAX_TAIL_WEIGHT" to "clamp of the option",
            "TapFieldParams.MAX_SLIP" to "clamp of the slip share",
            "TapField.TOPOLOGIES" to "cache size", "TapField.KEEP" to "sentinel (a function key keeps the touch)",
            "KeyPriors.DEFAULT" to "the earlier on/off switch (aliased by the mode)",
            "KeyPriors.LABELS_PROTECTED_DEFAULT" to "drawing", "KeyPriors.LABELS_FREE_DEFAULT" to "drawing", "KeyPriors.PAUSE_KEY_DEFAULT" to "a button",
            "KeyPriors.DEFAULT_TOUCH_TAIL" to "a setting of the defaults generations (a factor there)",
            "KeyPriors.DEFAULT_FREE_REST_LIMITS" to "a setting of the defaults generations (a factor there)",
            "KeyPriors.CAP_NATS" to "the rule before the decision function (KeyPriors.RULE, comparisons only)",
            "KeyPriors.GAMMA" to "the rule before the decision function (KeyPriors.RULE); no longer a start of the decision since 0.3.2",
            "KeyPriors.CORE" to "the rule before the decision function", "KeyPriors.REACH" to "the rule before the decision function",
            "KeyPriors.YIELD_REPAIR_MS" to "timing", "KeyPriors.KEEP" to "cache", "KeyPriors.AHEAD_QUEUE" to "queue", "KeyPriors.AHEAD_ID" to "sentinel",
            "KeyPriors.DOWN_MAX_MS" to "timing",
            "KeyPriors.URL_DEFAULT" to "address fields only", "KeyPriors.URL_MOVE_DEFAULT" to "address fields only",
        )

        /** preference keys, names and counter codes of the registry (string values, WHY_ / CAUSE_ codes) are not numbers of the decision */
        private fun String.isNameOrCode() = Regex("\\.(WHY_|CAUSE_|NOT_IN|NOT_READY|READY_)").containsMatchIn(this)

        /** the constants of the decision's sections of docs/constants-provenance.md (rows whose value is not a quoted name) */
        fun registryConstants(): List<String> {
            val out = ArrayList<String>(); var on = false
            for (l in File("../docs/constants-provenance.md").readLines()) {
                if (l.startsWith("## ")) on = l.startsWith("## ShadowTouch.kt") || l.startsWith("## TapField.kt") || l.startsWith("## KeyPriors.kt")
                if (!on || !l.startsWith("| ") || l.startsWith("| constant") || l.startsWith("|---")) continue
                val cells = l.split('|').map { it.trim() }
                if (cells.size > 2 && !cells[2].startsWith("\"")) out += cells[1]
            }
            return out
        }

        fun factors(): List<Factor> {
            val out = ArrayList<Factor>()
            // one factor per change (a key changed twice, like the tail, is two factors: on in generation 1, off again in generation 4)
            for (g in DefaultGenerations.GENERATIONS) for (c in g.changes) if (c.key in SETTING_EFFECTS) out += Factor("${c.key} (generation ${g.id})", c.old, c.new, SETTING_EFFECTS[c.key]!!)
            for (r in CONSTANTS) out += Factor(r.name, r.previous, r.live(), r.set)
            return out
        }

        private val touches = java.util.concurrent.ConcurrentHashMap<String, TouchModel>()

        /** the configurations a setup is measured in: its mode or, when it has context, every mode with context (a person chooses); the learner's range when learning is on */
        fun configs(s: Setup, only: TapMode? = null): List<AtRest.Config> {
            if (s.mode == TapMode.OFF) return listOf(AtRest.Config(TapMode.OFF, s.tail, 0.0, label = "Off"))
            val layout = if (s.emoji) AtRest.withEmojiKey else AtRest.standard
            val touch = touches.computeIfAbsent("${layout.name} ${s.sd} ${s.slip} ${s.tailW} ${s.tailS}") {
                TouchModel.simple(layout.geo, s.sd, tailWeight = s.tailW, tailScale = s.tailS, slip = s.slip)
            }
            val kp = KeyPriorParams(unknownFloor = s.floor)
            val out = ArrayList<AtRest.Config>()
            for (m in if (only != null) listOf(only) else listOf(TapMode.PROTECTED, TapMode.BALANCED, TapMode.FREE)) {
                val start = if (!s.tail) (when (m) { TapMode.PROTECTED -> s.gammaPlainP; TapMode.BALANCED -> s.gammaPlainB; else -> s.gammaPlainF }) else when (m) { TapMode.PROTECTED -> s.gammaTailP; TapMode.BALANCED -> s.gammaTailB; else -> s.gammaTailF }
                val gs = if (s.learn) listOf(start, AtRest.gammaLo, AtRest.gammaHi).distinct() else listOf(start)
                for (g in gs) for (sharp in if (s.model) listOf(false, true) else listOf(false)) {
                    val b = TapFieldParams.of(m, g, s.tail)!!
                    val bal = m == TapMode.BALANCED
                    val p = TapFieldParams(gamma = b.gamma, capNats = if (bal) s.cap else b.capNats, core = b.core, reach = b.reach, minProb = b.minProb,
                        spaceFloor = b.spaceFloor, minSigma = b.minSigma, maxSigma = b.maxSigma, walls = b.walls, maxAxisRatio = b.maxAxisRatio,
                        softReach = if (m == TapMode.FREE) s.softReach else b.softReach, taper = if (bal) s.core else b.taper, taperEnd = if (bal) s.taperEnd else b.taperEnd,
                        tailWeight = if (s.tail) s.tailW else 0.0, tailScale = s.tailS, digitsByTouch = s.digitsByTouch, digitLead = s.digitLead,
                        restLimits = if (m == TapMode.FREE) s.restLimits else b.restLimits)
                    val prior = { x: AtRest.Ctx -> val pr = AtRest.prior(x, kp, s.punctBase); if (sharp) AtRest.sharpened(pr) else pr }
                    out += AtRest.Config(m, s.tail, g, s.centers, params = p, label = if (sharp) "the model's table (sharpened prior)" else "", layout = layout, touch = touch,
                        priorOf = prior, checkDrift = m == TapMode.BALANCED && g == start && !sharp && s.centers == "none")
                }
            }
            return out
        }

        /** the at-rest properties of [s] (the bounds of AtRestGuardTest), each violation prefixed with [what] */
        fun check(s: Setup, what: String): List<String> {
            val cs = configs(s)
            AtRest.REST_CONTEXTS.forEach { x -> cs.forEach { c -> c.priorOf?.invoke(x) } }   // priors first, on this thread
            val (rows, maps) = AtRestGuardTest.measure(cs, AtRest.REST_CONTEXTS) { _, x -> s.shapes && x.atRest }
            val r = AtRestGuardTest.Companion.Results(cs, rows, maps)
            return listOf("center", "pieces", "rest", "digits", "function", "drift", "drawn").flatMap { p -> r.violations(p) }.map { "$what: $it" }
        }

        class Out(val pairs: Int, val setups: Int, val maps: Int, val violations: List<String>)

        val results: Out by lazy {
            val base = shipped()
            val fs = factors().filter { it.active }
            val setups = LinkedHashMap<Setup, String>()
            for (i in fs.indices) for (j in i + 1 until fs.size) for (a in listOf(fs[i].old, fs[i].new)) for (b in listOf(fs[j].old, fs[j].new)) {
                val s = fs[j].set(fs[i].set(base, a), b)
                setups.putIfAbsent(s, "${fs[i].name}=$a with ${fs[j].name}=$b")
            }
            var maps = 0
            val v = ArrayList<String>()
            for ((s, what) in setups) { maps += configs(s).size * AtRest.REST_CONTEXTS.size; v += check(s, what) }
            Out(fs.size * (fs.size - 1) / 2, setups.size, maps, v)
        }
    }
}
