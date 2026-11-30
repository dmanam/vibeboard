// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.content.Context
import helium314.keyboard.latin.settings.Settings
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Schema 44: the settings block of the export has switches, numbers and allowlisted choices; no text setting's value is ever written. */
@RunWith(RobolectricTestRunner::class)
class SettingsBlockTest {
    private val MARKER = "zq-secret-marker-9137"
    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences("vb_settings_block_test", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
    private fun block(p: android.content.SharedPreferences) = SettingsBlock.renderFor(p)
    private fun entry(b: String, key: String): String? = Regex("\\{\"key\":\"" + Regex.escape(key) + "\"[^}]*\\}").find(b)?.value
    private fun omitted(b: String): List<String> = Regex("\"omitted\":\\[([^\\]]*)\\]").find(b)!!.groupValues[1].split(",").filter { it.isNotEmpty() }.map { it.trim('"') }

    @Test fun knownSwitchesNumbersAndChoicesAreWrittenWithChangedFlags() {
        val p = prefs()
        p.edit().putBoolean("vb_auto_i", false).putInt("vb_shadow_sample_every", 9).putString("vb_haptic_style", "classic").commit()
        val b = block(p)
        assertEquals("{\"key\":\"vb_auto_i\",\"type\":\"bool\",\"value\":0,\"default\":1,\"changed\":1}", entry(b, "vb_auto_i"))
        assertEquals("{\"key\":\"vb_shadow_sample_every\",\"type\":\"int\",\"value\":9,\"default\":4,\"changed\":1}", entry(b, "vb_shadow_sample_every"))
        assertEquals("{\"key\":\"vb_haptic_style\",\"type\":\"choice\",\"value\":\"classic\",\"default\":\"vibeboard\",\"changed\":1}", entry(b, "vb_haptic_style"))
        // untouched ones are in effect at their defaults
        assertEquals("{\"key\":\"vb_digits_in_words\",\"type\":\"bool\",\"value\":1,\"default\":1,\"changed\":0}", entry(b, "vb_digits_in_words"))
        assertEquals("{\"key\":\"vb_haptic_profile\",\"type\":\"choice\",\"value\":\"cherry_brown\",\"default\":\"cherry_brown\",\"changed\":0}", entry(b, "vb_haptic_profile"))
        assertTrue(b.contains("\"key\":\"vb_cascade_threshold\""))
        // HeliBoard's own preferences are listed too (written out, not found by reflection, so that code shrinking cannot remove them)
        assertEquals("{\"key\":\"theme_colors\",\"type\":\"choice\",\"value\":\"light\",\"default\":\"light\",\"changed\":0}", entry(b, "theme_colors"))
        assertTrue(b.contains("\"key\":\"toolbar_mode\""))
        assertTrue(SettingsBlock.known().keys.count { !it.startsWith("vb_") } > 100)
    }

    @Test fun aFreeTextPreferenceNeverAppearsAndItsKeyIsOmitted() {
        val p = prefs()
        p.edit().putString(Settings.PREF_SPACE_BAR_TEXT, MARKER).putString("vb_future_text_setting", MARKER).putString("some_user_layout_$MARKER", MARKER)
            .putStringSet("vb_some_set", setOf(MARKER)).putString(Settings.PREF_TOOLBAR_KEYS, MARKER).putString("vb_haptic_style", MARKER).commit()
        val b = block(p)
        assertFalse(b.contains(MARKER), "a text value or a user-named key leaked")
        val o = omitted(b)
        assertTrue(Settings.PREF_SPACE_BAR_TEXT in o)
        assertTrue("vb_future_text_setting" in o, "a string not on the allowlist is omitted by default")
        assertTrue("vb_some_set" in o)
        assertTrue(Settings.PREF_TOOLBAR_KEYS in o)
        assertTrue("vb_haptic_style" in o, "a choice setting holding a value outside its closed set is omitted")
        assertEquals(null, entry(b, "vb_haptic_style"))
        // a key that is neither defined nor ours is counted, never named
        assertTrue(b.contains("\"unlisted\":1"))
    }

    @Test fun onlyChoiceStringsAreEverWrittenAsText() {
        val p = prefs()
        val b = block(p)
        val texts = Regex("\\{\"key\":\"([^\"]+)\",\"type\":\"(choice)\"").findAll(b).map { it.groupValues[1] }.toSet()
        assertTrue(texts.isNotEmpty() && texts.all { it in SettingsBlock.CHOICES })
        assertFalse(b.contains("\"type\":\"text\""))
    }

    @Test fun theBlockIsInTheExportAndOlderReadersSkipIt() {
        val d = CollectData(StatsStore(), TimingLog { 20779L }, TuningLog { 20779L })
        val text = CollectCodec.toText(d, mapOf("app_version" to "0.1.0"), block(prefs()))
        assertTrue(text.contains("\"settings\":{\"version\":1,\"entries\":["))
        assertEquals(49, CollectCodec.SCHEMA)
        val back = CollectCodec.fromText(text, { 20779L })
        assertEquals(CollectCodec.toText(d), CollectCodec.toText(back))
    }
}
