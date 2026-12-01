// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.llm

import android.content.Context
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The optional language model step of the setup wizard, and the entry on the main settings screen. */
@RunWith(RobolectricTestRunner::class)
class LlmSetupTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun prefs() = ctx.getSharedPreferences("llm-setup-test-" + System.nanoTime(), Context.MODE_PRIVATE)
    @Test fun theModelStepIsDoneOnceLeftOrWhenAModelIsImported() {
        val p = prefs()
        assertFalse(LlmSetup.modelStepDone(p, modelInstalled = false))
        assertFalse(LlmSetup.modelStepDone(p, modelInstalled = false), "not done until it was left")
        assertTrue(LlmSetup.modelStepDone(p, modelInstalled = true), "done when a model is there")
        LlmSetup.markSeen(p)                                   // continued without a model, or continued after an import
        assertTrue(LlmSetup.modelStepDone(p, modelInstalled = false), "shown once")
        assertTrue(LlmSetup.modelStepDone(p, modelInstalled = true))
    }

    @Test fun theStepsComeInTheOrderEnableModelSwitchDone() {
        fun step(enabled: Boolean, selected: Boolean, done: Boolean) = LlmSetup.wizardStep(enabled, selected, done)
        val enable = LlmSetup.WizardStep.ENABLE; val model = LlmSetup.WizardStep.MODEL
        val switch = LlmSetup.WizardStep.SWITCH; val done = LlmSetup.WizardStep.DONE
        assertEquals(enable, step(enabled = false, selected = false, done = false))
        assertEquals(enable, step(enabled = false, selected = false, done = true), "a model from before does not skip enabling")
        assertEquals(model, step(enabled = true, selected = false, done = false), "enabled: the model comes before the switch")
        assertEquals(model, step(enabled = true, selected = true, done = false), "already selected: the model step is still not skipped")
        assertEquals(switch, step(enabled = true, selected = false, done = true), "model imported or skipped: switch")
        assertEquals(done, step(enabled = true, selected = true, done = true))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), LlmSetup.WizardStep.entries.map { it.number }, "the numbers are the step indicator's, in order")
    }

    @Test fun theWholePathFollowsTheStateAtEachStage() {
        val p = prefs()
        fun now(enabled: Boolean, selected: Boolean, installed: Boolean) = LlmSetup.wizardStep(enabled, selected, LlmSetup.modelStepDone(p, installed))
        assertEquals(LlmSetup.WizardStep.ENABLE, now(false, false, false))
        assertEquals(LlmSetup.WizardStep.MODEL, now(true, false, false))              // back from the system settings
        assertEquals(LlmSetup.WizardStep.SWITCH, now(true, false, true))              // imported (the person may leave before Continue)
        assertEquals(LlmSetup.WizardStep.DONE, now(true, true, true))
        val q = prefs()                                                               // the other path: continue without a model
        LlmSetup.markSeen(q)
        assertEquals(LlmSetup.WizardStep.SWITCH, LlmSetup.wizardStep(true, false, LlmSetup.modelStepDone(q, false)))
        assertEquals(LlmSetup.WizardStep.DONE, LlmSetup.wizardStep(true, true, LlmSetup.modelStepDone(q, false)))
    }

    @Test fun theRelaunchAfterTheDownloadPageStartsAtTheModelStepEvenWithTheKeyboardSelected() {
        val p = prefs()
        LlmSetup.markBrowserTrip(p)
        assertTrue(LlmSetup.browserTripPending(p, modelInstalled = false), "the settings activity shows the wizard")
        assertEquals(LlmSetup.WizardStep.MODEL, LlmSetup.wizardStep(true, true, LlmSetup.modelStepDone(p, false)))
        assertEquals(LlmSetup.WizardStep.MODEL, LlmSetup.wizardStep(true, false, LlmSetup.modelStepDone(p, false)))
        LlmSetup.markSeen(p)
        assertFalse(LlmSetup.browserTripPending(p, modelInstalled = false), "leaving the step ends the trip")
    }

    @Test fun theMainCardIsForThoseWithoutAModelAndNotDismissed() {
        assertTrue(LlmSetup.mainCardShown(modelInstalled = false, dismissed = false), "skipped in the wizard: the card is there (skipping does not dismiss it)")
        assertFalse(LlmSetup.mainCardShown(modelInstalled = true, dismissed = false), "imported in the wizard: not shown again")
        assertFalse(LlmSetup.mainCardShown(modelInstalled = false, dismissed = true))
        assertFalse(LlmSetup.mainCardShown(modelInstalled = true, dismissed = true))
        val p = prefs(); LlmSetup.markSeen(p)
        assertFalse(p.contains(PREF_MODEL_CARD_DISMISSED), "continuing without a model writes only the seen flag")
    }

    @Test fun aTripToTheDownloadPageReopensTheModelStepUntilItIsShownAgain() {
        val p = prefs()
        assertFalse(LlmSetup.browserTripPending(p, modelInstalled = false))
        LlmSetup.markBrowserTrip(p)
        assertTrue(LlmSetup.browserTripPending(p, modelInstalled = false), "the setup opens at the step with the import button")
        assertFalse(LlmSetup.browserTripPending(p, modelInstalled = true), "not when the model is already there")
        LlmSetup.endBrowserTrip(p)                             // the step was shown again
        assertFalse(LlmSetup.browserTripPending(p, modelInstalled = false))
        assertEquals(emptySet<String>(), p.all.keys, "nothing stays stored")
        LlmSetup.endBrowserTrip(p)                             // harmless when nothing is stored
    }

    @Test fun skippingChangesNothingElse() {
        val p = prefs()
        LlmSetup.markSeen(p)
        assertEquals(setOf(LlmSetup.PREF_SEEN), p.all.keys, "only the seen flag is written")
        assertFalse(LlmPrefs.shadowEnabled(p, modelInstalled = false), "the measurement switch stays off without a model")
    }

    @Test fun summaryIsNoneKnownOrUnverified() {
        val f = File("m.gguf")
        assertEquals(LlmSetup.Summary.NONE, LlmSetup.summary(null))
        assertEquals(LlmSetup.Summary.KNOWN, LlmSetup.summary(InstalledModel(f, 1, "a".repeat(64), ModelCatalog.default)))
        assertEquals(LlmSetup.Summary.UNVERIFIED, LlmSetup.summary(InstalledModel(f, 1, "b".repeat(64), null)))
    }

    @Test fun stateAfterAnImportIsReadWithoutCreatingAnEngine() {
        val dir = File(ctx.filesDir, "llm-setup-" + System.nanoTime())
        assertEquals(null, ModelStore.installedIn(dir), "nothing created, nothing found")
        assertFalse(dir.exists(), "reading the state creates no directory")
        val bytes = "GGUF".toByteArray() + ByteArray(2000) { it.toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val pinned = PinnedModel("t", "Test model", "t.gguf", bytes.size.toLong(), sha, "https://example.invalid/t")
        val store = ModelStore(dir, listOf(pinned))
        val r = store.stage({ bytes.inputStream() }, "t.gguf", bytes.size.toLong())
        assertTrue(r is ImportResult.Verified)
        assertNotNull(store.install(r.staged))
        val after = ModelStore.installedIn(dir, listOf(pinned))
        assertEquals("Test model", after?.known?.title)
        assertEquals(LlmSetup.Summary.KNOWN, LlmSetup.summary(after))
        assertTrue(LlmSetup.modelStepDone(prefs(), modelInstalled = ModelStore.looksInstalled(dir)), "no step once imported")
    }

    @Test fun theOfferedFileIsTheCatalogDefaultWithAPinnedLink() {
        val m = ModelCatalog.default
        assertEquals("LFM2.5-350M-Q4_K_M.gguf", m.fileName)
        assertTrue(m.downloadUrl.startsWith("https://huggingface.co/") && m.downloadUrl.endsWith(m.fileName))
        assertTrue(m.downloadUrl.contains(ModelCatalog.COMMIT))
    }
}
