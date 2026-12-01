// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.settings

import android.content.Context
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.llm.LlmSetup
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The key targets step of the setup wizard: Balanced (default, preselected) or Free, written to the existing preference only. */
@RunWith(RobolectricTestRunner::class)
class KeysSetupTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun prefs() = ctx.getSharedPreferences("keys-setup-test-" + System.nanoTime(), Context.MODE_PRIVATE)

    @Test fun balancedIsTheDefaultAndNothingIsWrittenWhenItStays() {
        val p = prefs()
        assertEquals(KeysSetup.BALANCED, KeysSetup.current(p), "the preselected choice is the default")
        assertTrue(KeysSetup.offered(p))
        assertFalse(KeysSetup.apply(p, KeysSetup.BALANCED), "continuing with Balanced writes nothing")
        assertEquals(emptySet<String>(), p.all.keys)
    }

    @Test fun freeWritesTheExistingKeyTargetsPreferenceAndNothingElse() {
        val p = prefs()
        assertTrue(KeysSetup.apply(p, KeysSetup.FREE))
        assertEquals(mapOf<String, Any?>(KeyPriors.MODE_PREF to "free"), p.all)
        assertEquals("vb_key_targets", KeyPriors.MODE_PREF, "the key did not change")
        assertEquals(KeysSetup.FREE, KeysSetup.current(p))
        assertFalse(KeysSetup.apply(p, KeysSetup.FREE), "no second write for the same choice")
        assertTrue(KeysSetup.apply(p, KeysSetup.BALANCED), "changing back is written")
        assertEquals(mapOf<String, Any?>(KeyPriors.MODE_PREF to "balanced"), p.all)
    }

    @Test fun onlyTheTwoChoicesAreWrittenAndOtherModesAreNotAsked() {
        val p = prefs()
        assertFalse(KeysSetup.apply(p, "protected"))
        assertFalse(KeysSetup.apply(p, "off"))
        assertFalse(KeysSetup.apply(p, "nonsense"))
        assertEquals(emptySet<String>(), p.all.keys)
        p.edit().putString(KeyPriors.MODE_PREF, "protected").commit()
        assertFalse(KeysSetup.offered(p), "someone who chose Protected is not asked")
        p.edit().putString(KeyPriors.MODE_PREF, "off").commit()
        assertFalse(KeysSetup.offered(p))
        p.edit().putString(KeyPriors.MODE_PREF, "free").commit()
        assertTrue(KeysSetup.offered(p), "Free is preselected for someone who has it")
    }

    @Test fun theStepComesAfterTheModelAndBeforeTheSwitch() {
        fun step(enabled: Boolean, selected: Boolean, model: Boolean, keys: Boolean) = LlmSetup.wizardStep(enabled, selected, model, keys)
        val s = LlmSetup.WizardStep.entries
        assertEquals(listOf(s[0], s[1], s[2], s[3], s[4], s[5]), s)
        assertEquals(listOf("WELCOME", "ENABLE", "MODEL", "KEYS", "SWITCH", "DONE"), s.map { it.name })
        assertEquals(LlmSetup.WizardStep.MODEL, step(true, false, model = false, keys = false), "the model first")
        assertEquals(LlmSetup.WizardStep.KEYS, step(true, false, model = true, keys = false), "then the key targets, before the switch")
        assertEquals(LlmSetup.WizardStep.SWITCH, step(true, false, model = true, keys = true))
        assertEquals(LlmSetup.WizardStep.DONE, step(true, true, model = true, keys = true))
        assertEquals(LlmSetup.WizardStep.ENABLE, step(false, false, model = true, keys = false), "never before the keyboard is enabled")
        assertEquals(LlmSetup.WizardStep.SWITCH, LlmSetup.wizardStep(true, false, true), "without the flag the old order holds")
    }

    @Test fun theStillsAreSmall() {
        val appDir = File(".").absoluteFile.let { if (File(it, "src/main").isDirectory) it else File(it, "app") }.canonicalFile
        for (dir in listOf("drawable-nodpi", "drawable-night-nodpi")) for (n in listOf("setup_keys_balanced.png", "setup_keys_free.png")) {
            val f = File(appDir, "src/main/res/$dir/$n")
            assertTrue(f.isFile, "$dir/$n exists")
            assertTrue(f.length() in 1..60_000, "$dir/$n is ${f.length()} bytes")
        }
    }
}
