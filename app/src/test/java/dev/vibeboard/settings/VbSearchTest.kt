// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import android.content.Context
import dev.vibeboard.collect.CollectPrefs
import dev.vibeboard.engine.HitEngine
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.KeyViz
import dev.vibeboard.llm.LlmPrefs
import dev.vibeboard.personal.PersonalPrefs
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.settings.SettingsContainer
import helium314.keyboard.settings.SettingsWithoutKey
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every setting of Vibeboard must be found by the settings search, and a result must open the screen that shows it.
 * What the screens show is read from their source (the rows they build, the lists of keys of HeliBoard's screens),
 * not from a second list: a new row without a search entry fails here.
 */
@RunWith(RobolectricTestRunner::class)
class VbSearchTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val container = SettingsContainer(context)
    init { VbSearch.showStateRowsForTest = true }   // the state rows are found here as if their state applied
    @kotlin.test.AfterTest fun resetStateRows() { VbSearch.showStateRowsForTest = false }

    private val main: File = listOf("src/main/java", "app/src/main/java").map(::File).first { it.isDirectory }
    private fun source(path: String) = File(main, path).readText()
    private fun resName(id: Int) = context.resources.getResourceEntryName(id)

    /** route name -> route string of SettingsDestination */
    private val destinations: Map<String, String> =
        Regex("""const val (\w+) = "([^"]+)"""").findAll(source("helium314/keyboard/settings/SettingsNavHost.kt").substringAfter("object SettingsDestination"))
            .associate { it.groupValues[1] to it.groupValues[2] }

    /** route string -> name of the composable function that the navigation graph shows for it */
    private val graph: Map<String, String> =
        Regex("""composable\(SettingsDestination\.(\w+)[^)]*\)\s*\{[^\n]*\n\s*([\w.]+)\(""")
            .findAll(source("helium314/keyboard/settings/SettingsNavHost.kt"))
            .associate { destinations.getValue(it.groupValues[1]) to it.groupValues[2].substringAfterLast('.') }

    // the Kotlin files of Vibeboard and the composable functions each defines
    private val vbFiles = File(main, "dev/vibeboard").walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList()
    private val composableDefs = Regex("""@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+(?:<[^>]*>\s*)?(\w+)\(""")
    private val definedIn: Map<String, String> =
        vbFiles.flatMap { text -> composableDefs.findAll(text).map { it.groupValues[1] to text } }.toMap()

    /** the source of a screen and of every Vibeboard composable it calls, directly or not */
    private fun screenSource(function: String): String {
        val files = linkedSetOf<String>()
        definedIn[function]?.let { files.add(it) }
        do {
            val before = files.size
            for ((name, text) in definedIn) if (files.any { it.contains("$name(") }) files.add(text)
        } while (files.size != before)
        return files.joinToString("\n")
    }

    private val rowTitles = listOf(
        Regex("""\b(?:Switch|List|Slider)?Preference\(\s*(?:name\s*=\s*)?stringResource\(R\.string\.(\w+)\)"""),
        Regex("""\bSetting\(\s*\w+\s*,\s*[\w.]+\s*,\s*R\.string\.(\w+)"""),
    )

    @Test
    fun everyVibeboardScreenIsInTheNavigationGraph() {
        for (screen in VbScreen.values())
            assertTrue(screen.route in graph, "screen $screen: route ${screen.route} is not shown by SettingsNavHost")
        for (entry in VbSearch.entries) {
            assertTrue(entry.screen.route in graph, "entry ${entry.key} points to a screen that does not exist")
            assertTrue((entry.opens ?: entry.screen).route in graph, "entry ${entry.key} opens a screen that does not exist")
        }
        // a Vibeboard screen added to the graph needs its VbScreen (and with that, a search entry)
        for ((route, function) in graph)
            if (function in definedIn)
                assertTrue(VbScreen.values().any { it.route == route }, "$function (route $route) is a Vibeboard screen without a VbScreen")
    }

    @Test
    fun everyEntryIsInTheSearch() {
        val missing = VbSearch.entries.map { it.key }.filter { it !in container.keys }
        assertTrue(missing.isEmpty(), "entries not in SettingsContainer: $missing")
        assertEquals(VbSearch.entries.size, VbSearch.entries.map { it.key }.toSet().size, "duplicate entry keys")
        for (screen in VbScreen.values())
            assertTrue(screen.entryKey in container.keys, "no entry for the screen $screen")
    }

    @Test
    fun everyRowOfAVibeboardScreenHasAnEntryOnThatScreen() {
        for (screen in VbScreen.values()) {
            val text = screenSource(graph.getValue(screen.route))
            val rows = rowTitles.flatMap { re -> re.findAll(text).map { it.groupValues[1] }.toList() }.toSet()
            assertTrue(rows.isNotEmpty() || screen == VbScreen.CORRECTION_LOG || screen == VbScreen.SWIPE || screen == VbScreen.SHARE, "no rows found on $screen (did the screen's source change?)")
            val searchable = VbSearch.entries.filter { it.screen == screen }.map { resName(it.title) }.toSet()
            assertTrue((rows - searchable).isEmpty(), "rows of $screen without a search entry (VbSearch.entries): ${rows - searchable}")
            // and no entry for something the screen does not show (a stale entry would open a screen without the setting)
            val stale = searchable.filter { !text.contains("R.string.$it") }
            assertTrue(stale.isEmpty(), "entries of $screen that its source does not show: $stale")
        }
    }

    @Test
    fun everyVibeboardSettingOfHeliBoardScreensIsInTheSearch() {
        // the keys in the `items` list of each of HeliBoard's screens are what the screen shows
        val shown = sortedSetOf<String>()
        for (file in listOf("helium314/keyboard/settings/screens", "dev/vibeboard/settings").flatMap { File(main, it).listFiles()!!.filter { f -> f.extension == "kt" } }) {
            val text = file.readText()
            val start = text.indexOf("val items = listOf(")
            if (start < 0) continue
            val block = text.substring(start).substringBefore("\n    )")
            val imports = Regex("""import ([\w.]+)\.(\w+)\s""").findAll(text).associate { it.groupValues[2] to it.groupValues[1] + "." + it.groupValues[2] }
            for (m in Regex("""\b([A-Z]\w+)\.((?:PREF|PREFS|KEY)_\w+)""").findAll(block)) {
                val owner = imports[m.groupValues[1]] ?: continue
                val value = try { Class.forName(owner).getField(m.groupValues[2]).get(null) as? String } catch (_: ReflectiveOperationException) { null } ?: continue
                if (value.startsWith("vb_") || owner.startsWith("dev.vibeboard")) shown.add(value)
            }
        }
        assertTrue(shown.size > 30, "found only ${shown.size} Vibeboard keys on HeliBoard's screens (did the screens' source change?)")
        val missing = shown.filter { it !in container.keys }
        assertTrue(missing.isEmpty(), "shown on HeliBoard's screens but not in the search: $missing")
        println("VbSearchTest counts: searchable total ${container.keys.size}, Vibeboard screens ${VbSearch.entries.size}, " +
            "Vibeboard on HeliBoard screens ${shown.size}, other ${container.keys.size - VbSearch.entries.size - shown.size}")
    }

    private fun find(query: String) = container.filter(query).map { it.key }
    private fun route(key: String) = VbSearch.entries.firstOrNull { it.key == key }?.let { (it.opens ?: it.screen).route }

    @Test
    fun queriesFindTheRightEntries() {
        val expected = mapOf(
            "key targets" to listOf(KeyPriors.MODE_PREF, KeyViz.PREF),
            "decoder" to listOf(VbTypingSettings.PREF_DECODER_CORRECTS, DecoderShadow.PREF),
            "model" to listOf(VbScreen.MODEL.entryKey, LlmPrefs.PREDICTIONS, VbTypingSettings.PREF_MODEL_EVERY_WORD),
            "language model" to listOf(VbScreen.MODEL.entryKey),
            "space" to listOf(VbTypingSettings.PREF_SPACE_SWIPE_VERTICAL, VbTypingSettings.PREF_SPACE_LONG_PRESS, HitEngine.SPACE_PREF),
            "swipe" to listOf(VbTypingSettings.PREF_SWIPE_TYPING, VbTypingSettings.PREF_SPACE_SWIPE_VERTICAL),
            "overlay" to listOf(CollectPrefs.DEBUG_OVERLAY, KeyViz.PREF),
            "incognito" to listOf(Settings.PREF_ALWAYS_INCOGNITO_MODE),
            "backspace" to listOf(VbTypingSettings.PREF_BACKSPACE_ON_PRESS, VbTypingSettings.PREF_HOLD_BACKSPACE_WORDS),
            "personal" to listOf(PersonalPrefs.PREF, VbTypingSettings.PREF_PERSONAL_PREDICTIONS, HitEngine.PREF),
            "completions" to listOf(VbTypingSettings.PREF_COMPLETIONS),
            "trace" to listOf(VbTypingSettings.PREF_DEBUG_EDITOR_TRACE, "vb_debug_editor_trace_file"),
            "export" to listOf("vb_data_export", "vb_corrlog_export", SettingsWithoutKey.BACKUP_RESTORE),
            "start suggestions" to listOf(VbScreen.START.entryKey, Settings.PREF_VB_START_ENABLED),
            "correction log" to listOf(VbScreen.CORRECTION_LOG.entryKey, "vb_corrlog_view"),
            "mixture weights" to listOf(LlmPrefs.CUSTOM_MIX, LlmPrefs.CUSTOM_MIX_NGRAM, LlmPrefs.CUSTOM_MIX_MODEL, "vb_llm_mix_reset"),
            "custom mixture" to listOf(LlmPrefs.CUSTOM_MIX),
            "n-gram weight" to listOf(LlmPrefs.CUSTOM_MIX_NGRAM),
            "model weight" to listOf(LlmPrefs.CUSTOM_MIX_MODEL),
            "reset to the catalog" to listOf("vb_llm_mix_reset"),
            "typing accuracy" to listOf(VbScreen.TYPING.entryKey),
            "developer" to listOf(VbScreen.DEVELOPER.entryKey),
            "swipe typing" to listOf(VbScreen.SWIPE.entryKey, VbTypingSettings.PREF_SWIPE_TYPING),
            "underline" to listOf(VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE, VbTypingSettings.PREF_SPELLCHECK_UNDERLINE),
            "no underline" to listOf(VbTypingSettings.PREF_HIDE_COMPOSING_UNDERLINE),
            "absorb" to listOf(VbTypingSettings.PREF_SPACE_AFTER_PICK),
            "move key labels" to listOf(KeyPriors.LABELS_PROTECTED_PREF),
            "benchmark" to listOf("vb_llm_benchmark"),
            "forget" to listOf("vb_personal_forget_all", "vb_data_caps_forget"),
            "no suggestions" to listOf(VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN),
            // the words of a newcomer (first-hour test, 2026-11-29)
            "moving" to listOf(KeyPriors.MODE_PREF, KeyPriors.LABELS_PROTECTED_PREF),
            "moving keys" to listOf(KeyPriors.MODE_PREF),
            "key size" to listOf(KeyPriors.MODE_PREF),
            "resize" to listOf(KeyPriors.MODE_PREF),
            "balanced" to listOf(KeyPriors.MODE_PREF),
            "protected" to listOf(KeyPriors.MODE_PREF),
            "free" to listOf(KeyPriors.MODE_PREF),
            "adaptive keys" to listOf(KeyPriors.MODE_PREF),
            "turn off corrections" to listOf(Settings.PREF_AUTO_CORRECTION, VbTypingSettings.PREF_DECODER_CORRECTS),
            "delete what it learned" to listOf("vb_personal_forget_all", "vb_personal_forget_day", "vb_data_caps_forget"),
            "backup" to listOf(dev.vibeboard.collect.LearnedBackup.PREF, SettingsWithoutKey.BACKUP_RESTORE),
            "privacy" to listOf(VbScreen.DATA.entryKey, "vb_data_erase"),
            "emoji" to listOf(Settings.PREF_SHOW_EMOJI_KEY),
            "theme" to listOf(Settings.PREF_THEME_COLORS),
            "dark mode" to listOf(Settings.PREF_THEME_COLORS, Settings.PREF_THEME_COLORS_NIGHT, Settings.PREF_THEME_DAY_NIGHT),
            "light mode" to listOf(Settings.PREF_THEME_COLORS, Settings.PREF_THEME_DAY_NIGHT),
        )
        for ((query, keys) in expected) {
            val found = find(query)
            for (key in keys) assertTrue(key in found, "'$query' does not find $key (found $found)")
        }
        // the best match comes first
        assertEquals(KeyPriors.MODE_PREF, find("key targets").first())
        assertTrue(VbScreen.MODEL.entryKey in find("language model").take(3), "the model screen is not among the first results")
        // and a result of a Vibeboard screen opens that screen
        assertEquals(VbScreen.TYPING.route, route(KeyPriors.MODE_PREF))
        assertEquals(VbScreen.DATA.route, route(CollectPrefs.TOUCH))
        assertEquals(VbScreen.TYPING.route, route(KeyViz.PREF_SHAPES))   // next to Key targets since defaults generation 3
        assertEquals(VbScreen.MODEL.route, route(LlmPrefs.THREADS))
        for (k in listOf(LlmPrefs.CUSTOM_MIX, LlmPrefs.CUSTOM_MIX_NGRAM, LlmPrefs.CUSTOM_MIX_MODEL, "vb_llm_mix_reset")) assertEquals(VbScreen.MODEL.route, route(k), k)
        assertEquals(VbScreen.START.route, route(Settings.PREF_VB_START_ENABLED))
        assertEquals(VbScreen.CORRECTION_LOG.route, route("vb_corrlog_view"))
        assertEquals(VbScreen.CORRECTION_LOG.route, route("vb_corrlog_export"))
        // every entry is found by its own title
        for (entry in VbSearch.entries)
            assertTrue(entry.key in find(context.getString(entry.title)), "${entry.key} is not found by its title")
    }

    @Test
    fun everySearchResultKnowsItsScreen() {
        // "show in settings" (a long press on a result) needs the screen of every result
        val noRoute = container.keys.filter { container.routeOf(it) == null }
        assertTrue(noRoute.isEmpty(), "results without a screen: $noRoute")
        assertEquals(helium314.keyboard.settings.SettingsDestination.TextCorrection, container.routeOf(Settings.PREF_AUTO_CORRECTION))
        assertEquals(VbScreen.SWIPE.route, container.routeOf(VbTypingSettings.PREF_SWIPE_TYPING))
        assertEquals(VbScreen.SWIPE.route, container.routeOf(VbTypingSettings.PREF_SWIPE_PERSONAL))
        assertEquals(VbScreen.DEVELOPER.route, container.routeOf(VbTypingSettings.PREF_CORRECT_IN_OVERRIDDEN))
        assertEquals(VbScreen.TYPING.route, container.routeOf(KeyPriors.MODE_PREF))
        assertEquals(VbScreen.DATA.route, container.routeOf(LlmPrefs.SHADOW))
        for (entry in VbSearch.entries) assertEquals(entry.screen.route, container.routeOf(entry.key), entry.key)
    }

    @Test
    fun theJumpTargetIsTheTitleOfTheRow() {
        // the row that is highlighted is found by its title: a result and its row show the same text
        val key = KeyPriors.MODE_PREF
        val title = context.getString(VbSearch.entries.first { it.key == key }.title)
        helium314.keyboard.settings.SettingsJump.request(title)
        assertEquals(title, helium314.keyboard.settings.SettingsJump.target.value)
        helium314.keyboard.settings.SettingsJump.done("another title")
        assertEquals(title, helium314.keyboard.settings.SettingsJump.target.value, "only the row that was asked for ends the request")
        helium314.keyboard.settings.SettingsJump.done(title)
        assertEquals(null, helium314.keyboard.settings.SettingsJump.target.value)
    }

    @Test
    fun noTwoRowsOfOneScreenShareATitle() {
        // the jump finds the row by its title: the titles on one Vibeboard screen are different
        for (screen in VbScreen.values()) {
            val titles = VbSearch.entries.filter { it.screen == screen && it.key != screen.entryKey }.map { context.getString(it.title) }
            assertEquals(titles.size, titles.toSet().size, "titles of $screen: ${titles.groupBy { it }.filter { it.value.size > 1 }.keys}")
        }
    }

    @Test
    fun searchStillWorksAsBefore() {
        assertTrue(find("").size == container.keys.size, "an empty search lists everything")
        assertTrue(find("zzzzqqqq").isEmpty())
        assertTrue(Settings.PREF_ALWAYS_INCOGNITO_MODE in find("incog"))
    }
}
