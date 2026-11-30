// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import android.content.Context
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.settings.DefaultGenerations.Change
import dev.vibeboard.settings.DefaultGenerations.Generation
import dev.vibeboard.settings.DefaultGenerations.Kind
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one-time migration that keeps an install made before a default change at its old behavior (DefaultGenerations, DefaultsMigration): the pure functions
 * over (stored preferences, old defaults table, new defaults table), and the same on real preferences.
 */
@RunWith(RobolectricTestRunner::class)
class DefaultGenerationsTest {
    /** the defaults of build 143 (the build before generation 1) for every setting generation 1 changed, as that build's code declared them */
    private val build143: Map<String, Any> = mapOf(
        "vb_key_targets" to "off", "vb_key_labels_protected" to false, "vb_key_labels_free" to true, "vb_hints_follow_labels" to false,
        "vb_key_priors_model" to false, "vb_learn_gamma" to false, "vb_touch_tail" to false, "vb_completions" to false, "vb_swipe_start_ms" to "off",
        "vb_collect_tuning" to true, "vb_collect_timing" to true, "vb_prevmsg_shadow" to true,
        "auto_cap" to false, "use_double_space_period" to false, "backspace_reverts_autocorrect" to false, "vb_keep_lowercase" to true, "vb_absorb_space_after_pick" to false,
        "vb_posture_touch" to false,   // generation 1 turned it on for fresh installs
    )
    /** the defaults of build 150 (the build before generation 2) for the two settings generation 2 changed */
    private val build150: Map<String, Any> = build143 + mapOf("show_emoji_key" to false, "theme_colors" to "swiftkey", "vb_show_key_shapes" to false)   // 150 + generation 3 (the 0.3.0 release candidates had shapes off)
    private val active get() = DefaultGenerations.GENERATIONS.flatMap { it.changes }.filter { it.active }

    /** the value a setting has in an install: the stored one, else the default of the build */
    private fun effective(stored: Map<String, Any?>, key: String, defaults: Map<String, Any>) = stored[key] ?: defaults[key]

    private fun applied(stored: Map<String, Any?>, writes: Map<String, Any>): Map<String, Any?> = stored + writes

    @Test fun theOldTableIsBuild143sDefaults() {
        assertEquals(build143, DefaultGenerations.oldTable(1))
        assertEquals(build150, DefaultGenerations.oldTable())
    }

    @Test fun aBuild143InstallWithNothingStoredBehavesTheSameAfterTheUpgrade() {
        val stored = emptyMap<String, Any?>()
        val plan = DefaultGenerations.plan(stored, hasLearnedData = false, firstInstallMs = 1_000, lastUpdateMs = 900_000)
        assertEquals(Kind.UPGRADE, plan.kind)
        val after = applied(stored, plan.writes)
        for (c in active) assertEquals(build150[c.key], effective(after, c.key, DefaultGenerations.newTable()), "${c.key} behaves differently after the upgrade")
        // and the settings the generation did not change get no write
        assertTrue(plan.writes.keys.all { it in active.map { c -> c.key } })
        assertEquals(active.size, plan.writes.size)
    }

    @Test fun theRealReadersSeeTheOldBehaviorAfterTheUpgrade() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_gen_readers", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("some_old_setting", "x").commit()   // an install that was used
        DefaultsMigration.apply(prefs, DefaultGenerations.plan(prefs.all, false, 1, 1))
        assertEquals(TapMode.OFF, KeyPriors.modeFrom(prefs))
        assertFalse(KeyPriors.labelsFrom(prefs, TapMode.PROTECTED))
        assertTrue(KeyPriors.labelsFrom(prefs, TapMode.FREE))
        assertEquals(0, VbTypingSettings.swipeStartMs(prefs))
        assertFalse(prefs.getBoolean(VbTypingSettings.PREF_COMPLETIONS, VbTypingSettings.DEFAULT_COMPLETIONS))
        assertTrue(prefs.getBoolean(VbTypingSettings.PREF_KEEP_LOWERCASE, VbTypingSettings.DEFAULT_KEEP_LOWERCASE))
        assertFalse(prefs.getBoolean(Settings.PREF_AUTO_CAP, Defaults.PREF_AUTO_CAP))
        assertFalse(prefs.getBoolean(Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD))
        assertFalse(prefs.getBoolean(Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, Defaults.PREF_BACKSPACE_REVERTS_AUTOCORRECT))
        assertFalse(prefs.getBoolean(dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_PREF, dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_DEFAULT))
        assertFalse(prefs.getBoolean(dev.vibeboard.engine.ModelKeyPriors.PREF, dev.vibeboard.engine.ModelKeyPriors.DEFAULT))
        assertFalse(prefs.getBoolean(dev.vibeboard.collect.VbLearner.PREF_LEARN_GAMMA, dev.vibeboard.collect.VbLearner.DEFAULT_LEARN_GAMMA))
        assertFalse(prefs.getBoolean(KeyPriors.PREF_TOUCH_TAIL, KeyPriors.DEFAULT_TOUCH_TAIL))
        assertTrue(prefs.getBoolean(dev.vibeboard.collect.CollectPrefs.TUNING, dev.vibeboard.collect.CollectPrefs.DEF_TUNING))
        assertTrue(prefs.getBoolean(dev.vibeboard.collect.CollectPrefs.TIMING, dev.vibeboard.collect.CollectPrefs.DEF_TIMING))
        assertTrue(prefs.getBoolean(dev.vibeboard.predict.VbPredict.PREF_PREVMSG_SHADOW, dev.vibeboard.predict.VbPredict.DEFAULT_PREVMSG_SHADOW))
        assertEquals(DefaultGenerations.CURRENT, prefs.getInt(DefaultGenerations.MARKER, -1))
    }

    @Test fun storedValuesAreNeverOverwritten() {
        for (c in active) for (v in listOf(c.old, c.new, if (c.old is Boolean) !(c.old as Boolean) else "other")) {
            val stored = mapOf<String, Any?>("x" to 1, c.key to v)
            val w = DefaultGenerations.freezeWrites(stored, 0)
            assertFalse(c.key in w, "${c.key}=$v was overwritten")
        }
        val all = DefaultGenerations.GENERATIONS.flatMap { it.changes }.associate { it.key to it.new } + mapOf("vb_key_priors" to true)
        assertTrue(DefaultGenerations.freezeWrites(all, 0).isEmpty(), "every setting stored: nothing is written")
    }

    @Test fun aLegacyKeyTargetSwitchDecidesTheMode() {
        val w = DefaultGenerations.freezeWrites(mapOf("vb_key_priors" to true), 0)
        assertFalse("vb_key_targets" in w, "the old on/off switch is stored: the mode is read from it, not frozen over it")
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_gen_legacy", Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean("vb_key_priors", true).commit()
        DefaultsMigration.apply(prefs, DefaultGenerations.plan(prefs.all, false, 1, 1))
        assertEquals(TapMode.PROTECTED, KeyPriors.modeFrom(prefs))
    }

    @Test fun aFreshInstallGetsTheNewDefaults() {
        val plan = DefaultGenerations.plan(emptyMap(), hasLearnedData = false, firstInstallMs = 5_000, lastUpdateMs = 5_000)
        assertEquals(Kind.FRESH, plan.kind)
        assertTrue(plan.writes.isEmpty())
        assertEquals(DefaultGenerations.CURRENT, plan.marker)
        val after = applied(emptyMap(), plan.writes)
        for (c in active) assertEquals(c.new, effective(after, c.key, DefaultGenerations.newTable()))
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_gen_fresh", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        DefaultsMigration.apply(prefs, plan)
        assertEquals(setOf(DefaultGenerations.MARKER), prefs.all.keys)
        assertEquals(TapMode.BALANCED, KeyPriors.modeFrom(prefs))
        assertTrue(KeyPriors.labelsFrom(prefs, TapMode.BALANCED))
        assertEquals(200, VbTypingSettings.swipeStartMs(prefs))
        assertTrue(prefs.getBoolean(Settings.PREF_AUTO_CAP, Defaults.PREF_AUTO_CAP))
    }

    @Test fun aRestoreOntoAFreshInstallIsAnUpgrade() {
        // the preferences of an old install (no marker) arrive before the first start; the package itself is brand new (first install = last update)
        val restored = mapOf<String, Any?>("auto_cap" to true, "vb_completions" to true, "theme_style" to "Material")
        val plan = DefaultGenerations.plan(restored, hasLearnedData = false, firstInstallMs = 5_000, lastUpdateMs = 5_000)
        assertEquals(Kind.UPGRADE, plan.kind)
        assertFalse("auto_cap" in plan.writes)
        assertFalse("vb_completions" in plan.writes)
        assertEquals(true, plan.writes["vb_keep_lowercase"])
        assertEquals("off", plan.writes["vb_key_targets"])
        // learned data alone (a backup of the learned stores) counts too
        assertEquals(Kind.UPGRADE, DefaultGenerations.classify(emptyMap(), true, 5_000, 5_000))
        // a backup made by a build with generations carries its marker: nothing is frozen again
        val withMarker = restored + (DefaultGenerations.MARKER to DefaultGenerations.CURRENT)
        val p2 = DefaultGenerations.plan(withMarker, false, 5_000, 5_000)
        assertEquals(Kind.MARKED, p2.kind)
        assertTrue(p2.writes.isEmpty())
        // a backup of generation 1 (build 150) has not seen generation 2 or 3: those settings are frozen
        assertEquals(setOf("show_emoji_key", "theme_colors", "vb_show_key_shapes"), DefaultGenerations.plan(restored + (DefaultGenerations.MARKER to 1), false, 5_000, 5_000).writes.keys)
    }

    @Test fun theInAppRestoreOfAnOldBackupKeepsItsOldDefaults() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_gen_restore", Context.MODE_PRIVATE)
        prefs.edit().clear().putInt(DefaultGenerations.MARKER, DefaultGenerations.CURRENT).commit()   // a current install ...
        prefs.edit().clear().putString("theme_style", "Holo").commit()                                  // ... whose preferences were replaced by an old backup's (no marker)
        val ctx = RuntimeEnvironment.getApplication()
        val plan = DefaultsMigration.run(ctx, prefs)
        assertEquals(Kind.UPGRADE, plan?.kind)
        assertEquals(TapMode.OFF, KeyPriors.modeFrom(prefs))
    }

    @Test fun theMigrationIsIdempotent() {
        val stored = mapOf<String, Any?>("auto_cap" to true)
        val p1 = DefaultGenerations.plan(stored, false, 1_000, 900_000)
        val after = applied(stored, p1.writes) + (DefaultGenerations.MARKER to p1.marker)
        val p2 = DefaultGenerations.plan(after, false, 1_000, 900_000)
        assertEquals(Kind.MARKED, p2.kind)
        assertTrue(p2.writes.isEmpty())
        assertEquals(after, applied(after, p2.writes))
        // even without the marker, a second look finds nothing left to write
        assertTrue(DefaultGenerations.freezeWrites(applied(stored, p1.writes), 0).isEmpty())
    }

    @Test fun classification() {
        val k = DefaultGenerations::classify
        assertEquals(Kind.FRESH, k(emptyMap(), false, 100, 100))
        assertEquals(Kind.FRESH, k(emptyMap(), false, 100, 100 + DefaultGenerations.UPDATE_GAP_MS))
        assertEquals(Kind.UPGRADE, k(emptyMap(), false, 100, 100 + DefaultGenerations.UPDATE_GAP_MS + 1))   // updated after the first install
        assertEquals(Kind.UPGRADE, k(mapOf("anything" to true), false, 100, 100))
        assertEquals(Kind.UPGRADE, k(emptyMap(), true, 100, 100))
        assertEquals(Kind.MARKED, k(mapOf(DefaultGenerations.MARKER to 1), false, 100, 900_000))
        assertEquals(Kind.FRESH, k(mapOf<String, Any?>(), false, 0, 0))
        // a marker of the wrong type is no marker
        assertEquals(Kind.UPGRADE, k(mapOf(DefaultGenerations.MARKER to "1"), false, 100, 100))
    }

    @Test fun aLaterGenerationNeedsOnlyANewEntry() {
        val g1 = Generation(1, "d", listOf(Change("a", false, true), Change("b", "x", "y")))
        val g2 = Generation(2, "d", listOf(Change("a", true, false), Change("c", 1, 2)))
        val gens = listOf(g1, g2)
        // an install from before generations: 'a' keeps what generation 1 replaced (its old value), 'c' its old value
        assertEquals(mapOf("a" to false, "b" to "x", "c" to 1), DefaultGenerations.freezeWrites(emptyMap(), 0, gens))
        // an install that saw generation 1 (following 'a' = true): only generation 2's change is frozen, at generation 2's old value
        assertEquals(mapOf("c" to 1, "a" to true), DefaultGenerations.freezeWrites(emptyMap(), 1, gens))
        assertEquals(mapOf("a" to false, "b" to "x", "c" to 1), DefaultGenerations.oldTable(2, gens))
        assertEquals(mapOf("a" to false, "b" to "y", "c" to 2), DefaultGenerations.newTable(2, gens))
        val p = DefaultGenerations.plan(mapOf(DefaultGenerations.MARKER to 1, "b" to "z"), false, 1, 100_000, gens)
        assertEquals(2, p.marker)
        assertEquals(mapOf("c" to 1, "a" to true), p.writes)
        // an install from a later build keeps its higher generation
        assertEquals(5, DefaultGenerations.plan(mapOf(DefaultGenerations.MARKER to 5), false, 1, 1, gens).marker)
    }

    @Test fun theRowsChainAndTheLatestNewValuesAreWhatTheCodeUses() {
        val byKey = DefaultGenerations.GENERATIONS.sortedBy { it.id }.flatMap { g -> g.changes.map { g.id to it } }.groupBy { it.second.key }
        for ((key, rows) in byKey) for (i in 1 until rows.size)
            assertEquals(rows[i - 1].second.new, rows[i].second.old, "$key: generation ${rows[i].first} does not start where generation ${rows[i - 1].first} ended")
        assertEquals((1..DefaultGenerations.CURRENT).toList(), DefaultGenerations.GENERATIONS.map { it.id })
        val code = dev.vibeboard.collect.SettingsBlock.known()
        for ((key, v) in DefaultGenerations.newTable()) assertEquals(v.toString(), code[key].toString(), "$key: the generations table and the code's default differ")
        assertEquals(KeyPriors.DEFAULT_MODE.pref, DefaultGenerations.newTable()["vb_key_targets"])
    }

    @Test fun theDecidedDefaultsOfGeneration1() {
        val want = mapOf(
            "vb_key_targets" to "balanced", "vb_key_labels_protected" to true, "vb_key_labels_free" to true, "vb_hints_follow_labels" to true,
            "vb_key_priors_model" to true, "vb_learn_gamma" to true, "vb_touch_tail" to true, "vb_completions" to true, "vb_swipe_start_ms" to "200",
            "vb_collect_tuning" to false, "vb_collect_timing" to false, "vb_prevmsg_shadow" to false,
            "auto_cap" to true, "use_double_space_period" to true, "backspace_reverts_autocorrect" to true, "vb_keep_lowercase" to false, "vb_absorb_space_after_pick" to true,
            "vb_posture_touch" to true,
        )
        assertEquals(want, DefaultGenerations.newTable(1))
        // what stays as it was: the word decoder, swipe typing, learned weights, quiet, the inspector, the second opinion
        val code = dev.vibeboard.collect.SettingsBlock.known()
        for ((k, v) in mapOf("vb_decoder_corrects" to false, "vb_swipe_typing" to false, "vb_learned_weights" to false, "vb_quiet" to false, "vb_decision_inspector" to false,
            "vb_model_every_word" to true, "vb_bksp_missed_letter" to false, "vb_symbol_keys" to "moving", "vb_spelling_channel" to false, "vb_offsets_in_url_fields" to true))
            assertEquals(v.toString(), code[k].toString(), k)
        assertTrue(DefaultGenerations.GENERATIONS.flatMap { it.changes }.none { it.key == "vb_llm_shadow" })
    }

    @Test fun theDecidedDefaultOfGeneration3() {
        // "Show key shapes" is on for a fresh install; an install that has seen generation 2 and stores nothing for it keeps it off, one that switched it on keeps on
        assertEquals(mapOf("vb_show_key_shapes" to true), DefaultGenerations.GENERATIONS.single { it.id == 3 }.changes.associate { it.key to it.new })
        assertEquals(false, DefaultGenerations.GENERATIONS.single { it.id == 3 }.changes.single().old)
        assertEquals(true, dev.vibeboard.engine.KeyViz.DEFAULT_SHAPES)
        assertEquals(3, DefaultGenerations.CURRENT)
        assertEquals(mapOf<String, Any>("vb_show_key_shapes" to false), DefaultGenerations.freezeWrites(mapOf(DefaultGenerations.MARKER to 2), 2))
        assertEquals(emptyMap<String, Any>(), DefaultGenerations.freezeWrites(mapOf(DefaultGenerations.MARKER to 2, "vb_show_key_shapes" to true), 2))
        assertEquals(DefaultGenerations.Kind.FRESH, DefaultGenerations.plan(emptyMap(), false, 1000L, 1000L).kind)
        assertEquals(emptyMap<String, Any>(), DefaultGenerations.plan(emptyMap(), false, 1000L, 1000L).writes)   // fresh: nothing written, so the new default applies
        assertEquals(false, DefaultGenerations.plan(mapOf("show_emoji_key" to true), false, 1000L, 1000L).writes["vb_show_key_shapes"])   // an upgrade from before generations: the old default is stored
    }


    @Test fun theDecidedDefaultsOfGeneration2() {
        // a fresh install has the emoji key, and a keyboard that follows the system: light by day, the project's dark theme by night
        assertEquals(mapOf("show_emoji_key" to true, "theme_colors" to "light"), DefaultGenerations.GENERATIONS.single { it.id == 2 }.changes.associate { it.key to it.new })
        assertEquals(true, helium314.keyboard.latin.settings.Defaults.PREF_SHOW_EMOJI_KEY)
        assertEquals("light", helium314.keyboard.latin.settings.Defaults.PREF_THEME_COLORS)
        assertEquals("swiftkey", helium314.keyboard.latin.settings.Defaults.PREF_THEME_COLORS_NIGHT)   // unchanged: no row
        assertTrue(DefaultGenerations.GENERATIONS.flatMap { it.changes }.none { it.key == "theme_colors_night" })
        assertEquals(true, helium314.keyboard.latin.settings.Defaults.PREF_THEME_DAY_NIGHT)   // Android 10 and later: follow the system
        // an install that has not seen generation 2 (the owner's: stored generation 1, nothing stored for these) keeps no emoji key and the black theme
        val w = DefaultGenerations.plan(mapOf(DefaultGenerations.MARKER to 1, "auto_cap" to true), false, 1, 900_000).writes
        assertEquals(false, w["show_emoji_key"]); assertEquals("swiftkey", w["theme_colors"])
        assertEquals(setOf("show_emoji_key", "theme_colors"), w.keys.filter { it == "show_emoji_key" || it == "theme_colors" }.toSet())
        // an install made before generations too; what the person set stays
        val w0 = DefaultGenerations.plan(mapOf("show_emoji_key" to true, "theme_colors" to "dark"), false, 1, 900_000).writes
        assertFalse("show_emoji_key" in w0); assertFalse("theme_colors" in w0)
        // a fresh install is frozen at nothing
        assertTrue(DefaultGenerations.plan(emptyMap(), false, 5_000, 5_000).writes.isEmpty())
    }

    @Test fun useTheRecommendedDefaults() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("vb_gen_recommended", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("theme_style", "Holo").putBoolean("vb_posture_touch", false).putBoolean("vb_quiet", true).commit()
        DefaultsMigration.apply(prefs, DefaultGenerations.plan(prefs.all, false, 1, 1))   // frozen install
        assertEquals(active.map { it.group }.toSet().size, DefaultsMigration.recommendedCount(prefs))
        assertEquals(20, DefaultsMigration.recommendedCount(prefs))
        val n = DefaultsMigration.useRecommended(prefs)
        assertEquals(20, n)
        assertEquals(0, DefaultsMigration.recommendedCount(prefs))
        // only the covered settings were cleared (posture too): the marker, an unrelated setting and quiet stay
        assertEquals(setOf("theme_style", "vb_quiet", DefaultGenerations.MARKER), prefs.all.keys)
        assertEquals(TapMode.BALANCED, KeyPriors.modeFrom(prefs))
        // asking again changes nothing, and the next start does not freeze again (the marker stays)
        assertEquals(0, DefaultsMigration.useRecommended(prefs))
        val plan = DefaultGenerations.plan(prefs.all, false, 1, 100_000)
        assertEquals(Kind.MARKED, plan.kind); assertTrue(plan.writes.isEmpty())
        // an install that already follows the defaults has nothing to change
        prefs.edit().clear().putInt(DefaultGenerations.MARKER, 1).commit()
        assertEquals(0, DefaultsMigration.recommendedCount(prefs))
        // one stored value that differs counts once; the two label switches count as one setting; the old on/off key counts
        prefs.edit().putBoolean("vb_key_labels_protected", false).putBoolean("vb_key_labels_free", false).putBoolean("vb_key_priors", true).putBoolean("vb_completions", true).commit()
        assertEquals(2, DefaultsMigration.recommendedCount(prefs))   // labels, key targets (the old switch); completions already equals the new default
        DefaultsMigration.useRecommended(prefs)
        assertFalse("vb_key_priors" in prefs.all)
    }
}
