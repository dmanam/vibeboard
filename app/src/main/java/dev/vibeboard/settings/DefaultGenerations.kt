// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

/**
 * The defaults of the settings that were changed on purpose, one [Generation] per change, and the one-time migration that keeps an install made before a
 * change at its old behavior.
 *
 * A default only applies where the user never set the switch, so changing one silently changes every existing install. Therefore, at the first start after
 * an upgrade, every setting that has no stored value is given its OLD default as an explicit stored value ([freezeWrites]): the install behaves exactly as
 * before, and a fresh install (nothing stored, nothing learned) skips the migration and gets the new defaults. A stored "defaults generation"
 * ([MARKER], an int) says which generations an install has seen; it is written at every first start.
 *
 * The next default change needs ONLY a new [Generation] (the next id, a date, one [Change] per changed key with its old value as a literal and its new
 * value), plus the constant itself and the expected row of VbDefaultsTest. Nothing else: the migration, the "Use the recommended defaults" action and the
 * unit tests read this list. A key that a later generation changes again keeps its earlier row; DefaultGenerationsTest checks that the rows chain
 * (the new value of one is the old value of the next) and that the new values of the latest row of every key are what the code uses.
 *
 * Everything in here is a pure function of its arguments (no Android classes), so it is unit tested without a device.
 */
object DefaultGenerations {
    /** the preference that holds the generation an install has seen (int); absent: made by a build before generations */
    const val MARKER = "vb_defaults_generation"

    /**
     * One setting whose default changed: [old] is what the default was (a literal: it is history), [new] what it is now. [aliases] are older preferences that
     * decide the setting when stored (the migration does not write over them). [group] names the setting as the person sees it: rows that share a group are
     * one setting (the two stored switches behind "Move key labels"). A row whose old and new values are equal is dormant (nothing to freeze or to clear): it
     * only holds the place of a default that may change before release.
     */
    class Change(val key: String, val old: Any, val new: Any, val aliases: List<String> = emptyList(), val group: String = key) {
        val active: Boolean get() = old != new
    }

    class Generation(val id: Int, val date: String, val changes: List<Change>)

    /** what a fresh install of this build gets that earlier builds did not give; ids rise by one */
    val GENERATIONS: List<Generation> = listOf(
        Generation(1, "2026-11-28", listOf(
            Change("vb_key_targets", "off", dev.vibeboard.engine.decode.TapMode.BALANCED.pref, aliases = listOf(dev.vibeboard.engine.KeyPriors.PREF)),
            Change(dev.vibeboard.engine.KeyPriors.LABELS_PROTECTED_PREF, false, dev.vibeboard.engine.KeyPriors.LABELS_PROTECTED_DEFAULT, group = "vb_key_labels"),
            Change(dev.vibeboard.engine.KeyPriors.LABELS_FREE_PREF, true, dev.vibeboard.engine.KeyPriors.LABELS_FREE_DEFAULT, group = "vb_key_labels"),   // dormant: Free already moved the labels
            Change(dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_PREF, false, dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_DEFAULT),
            Change(dev.vibeboard.engine.ModelKeyPriors.PREF, false, dev.vibeboard.engine.ModelKeyPriors.DEFAULT),
            Change(dev.vibeboard.collect.VbLearner.PREF_LEARN_GAMMA, false, dev.vibeboard.collect.VbLearner.DEFAULT_LEARN_GAMMA),
            Change(dev.vibeboard.engine.KeyPriors.PREF_TOUCH_TAIL, false, dev.vibeboard.engine.KeyPriors.DEFAULT_TOUCH_TAIL),
            Change(dev.vibeboard.typing.VbTypingSettings.PREF_COMPLETIONS, false, dev.vibeboard.typing.VbTypingSettings.DEFAULT_COMPLETIONS),
            Change(dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_START_MS, "off", dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_START),
            Change(dev.vibeboard.collect.CollectPrefs.TUNING, true, dev.vibeboard.collect.CollectPrefs.DEF_TUNING),
            Change(dev.vibeboard.collect.CollectPrefs.TIMING, true, dev.vibeboard.collect.CollectPrefs.DEF_TIMING),
            Change(dev.vibeboard.predict.VbPredict.PREF_PREVMSG_SHADOW, true, dev.vibeboard.predict.VbPredict.DEFAULT_PREVMSG_SHADOW),
            Change(helium314.keyboard.latin.settings.Settings.PREF_AUTO_CAP, false, helium314.keyboard.latin.settings.Defaults.PREF_AUTO_CAP),
            Change(helium314.keyboard.latin.settings.Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, false, helium314.keyboard.latin.settings.Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD),
            Change(helium314.keyboard.latin.settings.Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, false, helium314.keyboard.latin.settings.Defaults.PREF_BACKSPACE_REVERTS_AUTOCORRECT),
            Change(dev.vibeboard.typing.VbTypingSettings.PREF_KEEP_LOWERCASE, true, dev.vibeboard.typing.VbTypingSettings.DEFAULT_KEEP_LOWERCASE),
            Change(dev.vibeboard.typing.VbTypingSettings.PREF_ABSORB_SPACE_AFTER_PICK, false, dev.vibeboard.typing.VbTypingSettings.DEFAULT_ABSORB_SPACE_AFTER_PICK),   // after a pick or an automatic space after a mark
            // "Key centers per posture": on for fresh installs since 2026-11-28 (VbPosture.DEFAULT); this row freezes
            // existing installs at off and the "recommended defaults" action covers it.
            Change(dev.vibeboard.collect.VbPosture.PREF, false, dev.vibeboard.collect.VbPosture.DEFAULT),
        )),
        Generation(2, "2026-11-29", listOf(
            // a friend must be able to type an emoji out of the box
            Change(helium314.keyboard.latin.settings.Settings.PREF_SHOW_EMOJI_KEY, false, helium314.keyboard.latin.settings.Defaults.PREF_SHOW_EMOJI_KEY),
            // the keyboard follows the system's light / dark setting: light by day (this row), the project's own dark theme by night (unchanged; "day/night mode" is on by default).
            // An install made before keeps the black theme by day.
            Change(helium314.keyboard.latin.settings.Settings.PREF_THEME_COLORS, "swiftkey", helium314.keyboard.latin.settings.Defaults.PREF_THEME_COLORS),
        )),
        Generation(3, "2026-11-29", listOf(
            // "Show key shapes" (thin outlines of the key areas, next to Key targets): on for a fresh install; an install made before keeps it off unless it was switched on
            Change(dev.vibeboard.engine.KeyViz.PREF_SHAPES, false, dev.vibeboard.engine.KeyViz.DEFAULT_SHAPES),
        )),
    )

    val CURRENT: Int get() = GENERATIONS.last().id

    /** the defaults before generation [id] (key to value of every key a generation up to and including [id] changed): the "old defaults table" */
    fun oldTable(upTo: Int = CURRENT, gens: List<Generation> = GENERATIONS): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for (g in gens.sortedBy { it.id }) if (g.id <= upTo) for (c in g.changes) if (c.key !in out) out[c.key] = c.old
        return out
    }

    /** the defaults as of generation [upTo]: the new value of the latest row of every key: the "new defaults table" */
    fun newTable(upTo: Int = CURRENT, gens: List<Generation> = GENERATIONS): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for (g in gens.sortedBy { it.id }) if (g.id <= upTo) for (c in g.changes) out[c.key] = c.new
        return out
    }

    /**
     * The writes that keep an install that has seen generation [from] (0: none) at the behavior it has: for every changed setting with no stored value (in
     * [stored], the preferences as they are, key to value) the old default as an explicit value. A stored value is never overwritten, a setting an alias of
     * which is stored is left to that alias, a row whose old and new values are equal needs nothing. Generations are taken in order, so a key that two
     * generations changed gets the old value of the first one the install has not seen. Idempotent: applying the writes and asking again gives none.
     */
    fun freezeWrites(stored: Map<String, Any?>, from: Int, gens: List<Generation> = GENERATIONS): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for (g in gens.sortedBy { it.id }) {
            if (g.id <= from) continue
            for (c in g.changes) {
                if (!c.active || c.key in stored || c.key in out) continue
                if (c.aliases.any { it in stored }) continue
                out[c.key] = c.old
            }
        }
        return out
    }

    enum class Kind { FRESH, UPGRADE, MARKED }

    /** a package whose last update is later than its first install by more than this was updated (a fresh install sets both to the same moment) */
    const val UPDATE_GAP_MS = 2000L

    /**
     * Whether this start is the first of a fresh install, of an upgrade (or of a restore of the preferences of an install that was made before generations),
     * or of an install that already carries a generation ([MARKED]). Without a marker, ANY sign of earlier use makes it an upgrade: stored preferences other
     * than the marker (a restore from backup onto a fresh install brings the old install's preferences, so it lands here), learned data on the device, or an
     * install time earlier than the update time. Wrongly taking an upgrade for a fresh install changes someone's settings; the other mistake only keeps the
     * old defaults, so doubt means upgrade.
     */
    fun classify(stored: Map<String, Any?>, hasLearnedData: Boolean, firstInstallMs: Long, lastUpdateMs: Long): Kind {
        if (stored[MARKER] is Int) return Kind.MARKED
        val hadPreferences = stored.isNotEmpty()   // a marker of the wrong type is a sign of earlier use too
        return if (hadPreferences || hasLearnedData || lastUpdateMs - firstInstallMs > UPDATE_GAP_MS) Kind.UPGRADE else Kind.FRESH
    }

    /** what the first start does: the preferences to write and the generation to store ([marker]; an install from a later build keeps its higher one) */
    class Plan(val kind: Kind, val writes: Map<String, Any>, val marker: Int)

    fun plan(stored: Map<String, Any?>, hasLearnedData: Boolean, firstInstallMs: Long, lastUpdateMs: Long, gens: List<Generation> = GENERATIONS): Plan {
        val current = gens.maxOf { it.id }
        return when (val kind = classify(stored, hasLearnedData, firstInstallMs, lastUpdateMs)) {
            Kind.FRESH -> Plan(kind, emptyMap(), current)
            Kind.UPGRADE -> Plan(kind, freezeWrites(stored, 0, gens), current)
            Kind.MARKED -> { val seen = stored[MARKER] as Int; Plan(kind, freezeWrites(stored, seen, gens), maxOf(seen, current)) }
        }
    }

    /** the keys that "Use the recommended defaults" removes: every key of a setting (group) with a changed default, and their aliases; dormant settings stay untouched */
    fun clearKeys(gens: List<Generation> = GENERATIONS): Set<String> {
        val rows = gens.flatMap { it.changes }
        val activeGroups = rows.filter { it.active }.map { it.group }.toSet()
        return rows.filter { it.group in activeGroups }.flatMap { listOf(it.key) + it.aliases }.toSet()
    }

    /** how many settings (as the person counts them) "Use the recommended defaults" would change now: those with a stored value that differs from the current default */
    fun changeCount(stored: Map<String, Any?>, gens: List<Generation> = GENERATIONS): Int {
        val newest = LinkedHashMap<String, Change>()
        for (g in gens.sortedBy { it.id }) for (c in g.changes) newest[c.key] = c
        val activeGroups = gens.flatMap { it.changes }.filter { it.active }.map { it.group }.toSet()
        val groups = HashSet<String>()
        for (c in newest.values) {
            if (c.group !in activeGroups) continue
            val v = stored[c.key]
            if (v != null && !sameValue(v, c.new)) groups.add(c.group)
            if (c.aliases.any { it in stored }) groups.add(c.group)
        }
        return groups.size
    }

    private fun sameValue(a: Any?, b: Any?): Boolean = if (a is Boolean || b is Boolean) a.toString() == b.toString() else a == b
}
