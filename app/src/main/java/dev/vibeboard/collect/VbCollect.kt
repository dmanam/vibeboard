// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import helium314.keyboard.latin.R
import android.text.InputType
import android.view.inputmethod.EditorInfo
import helium314.keyboard.latin.LastComposedWord
import helium314.keyboard.latin.settings.SettingsValues
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.utils.prefs
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Preference keys and defaults of the collection (all prefixed vb_). */
object CollectPrefs {
    const val TOUCH = "vb_collect_touch"
    const val TUNING = "vb_collect_tuning"
    const val TIMING = "vb_collect_timing"
    const val TAP_SAMPLE = "vb_collect_tap_sample"
    const val DEBUG_OVERLAY = "vb_debug_overlay"
    const val WARNINGS = "vb_collect_warnings"
    // rate limiting state of the warnings (ordinary preferences)
    const val WARN_STATE = "vb_collect_warn_state"
    const val WARN_LAST = "vb_collect_warn_last"
    const val DEF_TOUCH = true
    const val DEF_TUNING = false
    const val DEF_TIMING = false
    const val DEF_TAP_SAMPLE = true // the sample of taps is on by default; the data screen says what it keeps and the switch turns it off
    const val DEF_DEBUG_OVERLAY = false
    const val DEF_WARNINGS = true
}

/**
 * The collection runtime: owns the data, the encrypted store and the [Collector], and is the only thing the hooks in
 * HeliBoard's files call. Every entry point is cheap and swallows all exceptions: collecting must never slow down or
 * crash the keyboard. All calls except [onSuggestions], [timing] and the persistence tasks happen on the main thread.
 */
object VbCollect {
    /** the numbers of [dev.vibeboard.personal.VbPersonal.storeStats] that the export carries, as personal_store_<key> (schema 30) */
    private val STORE_STAT_KEYS = listOf("entries", "known", "once", "twice", "not_in_lexicon", "not_in_lexicon_known", "slip_like", "slip_like_known", "cleanup", "doubted", "vouched", "fixed", "band0", "band1", "band2", "band3")
    private class Rt(val app: Context) {
        val config = CollectConfig()
        val data = CollectData(StatsStore(), TimingLog { today() }, TuningLog { today() })
        val collector = Collector(data.stats, data.tuning, config, { SystemClock.uptimeMillis() }, { today() }).also { it.keyTargets = dev.vibeboard.shadow.KeyTargetShadow }
        val main = Handler(Looper.getMainLooper())
        val executor: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-collect").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }
        }
        private var storeObj: SecureStore? = null
        fun storeIfCreated() = storeObj
        /** created on the executor thread only: touches credential-encrypted storage */
        @Synchronized fun store(): SecureStore = storeObj ?: SecureStore(File(credentialFilesDir(app), "vibeboard/collect.bin"), KeystoreCipher(app), data,
            { today() }, { SystemClock.uptimeMillis() }, { !KeystoreCipher.isDeviceLocked(app) }).also {
                // a failed save is counted in the timing log (the status line and the warning read the store itself)
                it.onSaveFailed = { _ -> Timing.record("store_save_failed", 0f, 1) }
                storeObj = it
            }
        @Volatile var saveScheduled = false
        @Volatile var overlay = false
        /** the debug correction log (see [CorrLog]): its own file and keys; logging only while its switch is on */
        val corrStore by lazy { CorrLogStore(File(credentialFilesDir(app), CorrLog.FILE), corrCipherForTest ?: KeystoreCipher(app, "vb_corrlog_v1", "vb_corrlog_open_v1")) }
        val corrLogger by lazy { CorrLogger(corrStore, { job -> executor.execute(job) }, { System.currentTimeMillis() }, helium314.keyboard.latin.BuildConfig.VERSION_CODE, { collector.active }) }
        val warn: Runnable = Runnable { try { warnIfDue(this) } catch (_: Throwable) {} }
    }

    /**
     * The app's default storage is device protected (android:defaultToDeviceProtectedStorage, readable before the first unlock);
     * the collected data belongs in credential-encrypted storage, which is only available while the user is unlocked.
     */
    fun credentialFilesDir(c: Context): File {
        val default = c.filesDir
        // the credential-protected twin of /data/user_de/N/pkg/files is /data/user/N/pkg/files (there is no public API for it)
        return if (android.os.Build.VERSION.SDK_INT >= 24 && c.isDeviceProtectedStorage && default.path.contains("/user_de/"))
            File(default.path.replace("/user_de/", "/user/")) else default
    }

    private class LatestEvent(val id: Long, val typed: String, val words: List<String>, val ms: Float)

    @Volatile private var rt: Rt? = null
    @Volatile private var latest: LatestEvent? = null

    private fun today(): Long = (System.currentTimeMillis() + TimeZone.getDefault().getOffset(System.currentTimeMillis())) / 86_400_000L

    private inline fun safe(block: (Rt) -> Unit) {
        val r = rt ?: return
        try { block(r) } catch (_: Throwable) {}
    }

    // ---- life cycle

    /** Call once when the input method service is created. Cheap: the stored data is read later on a background thread. */
    @JvmStatic fun init(context: Context) {
        if (rt?.app === context.applicationContext) return
        try {
            val r = Rt(context.applicationContext)
            rt = r
            Timing.log = r.data.timing
            dev.vibeboard.llm.LlmRuntime.cpuListener = { purpose, nanos -> Cpu.add(when (purpose) { dev.vibeboard.llm.Purpose.DECISION, dev.vibeboard.llm.Purpose.CONTEXT -> Cpu.Stage.LLM_DECISION
                dev.vibeboard.llm.Purpose.PREDICT -> Cpu.Stage.LLM_PREDICT; else -> Cpu.Stage.LLM_SHADOW }, nanos) }
            dev.vibeboard.llm.LlmRuntime.callListener = { _, wall, cpu, threads, poll -> Cpu.modelCall(wall, cpu, threads, poll); dev.vibeboard.shadow.DualModel.liveCall(wall, cpu) }
            val ps = context.prefs()
            ps.registerOnSharedPreferenceChangeListener(incognitoListener)   // held by this object: the preferences keep only a weak reference
            readConfig(r, context.prefs())
            r.main.postDelayed({ scheduleLoad(r); dev.vibeboard.shadow.DecoderShadow.start(r.app) }, 4000) // not on the way to the first frame
        } catch (_: Throwable) { rt = null }
    }

    /** The always-incognito switch changed while a field is open: collection stops at once (see Collector.setSuspended), the open event is dropped. */
    private val incognitoListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == helium314.keyboard.latin.settings.Settings.PREF_ALWAYS_INCOGNITO_MODE) safe { r -> applyIncognito(r, p) }
        if (key == LearnedBackup.PREF) refreshBackupCopies() // vibeboard: the backup copy is written or deleted at once
    }

    /**
     * Writes (switch on) or deletes (off) the backup copy of every learned store now, on the stores' own threads (not blocking): when the switch changes, and before the
     * settings backup file is made, so that the file carries what was learned a minute ago and not an hour ago.
     */
    @JvmStatic fun refreshBackupCopies() = safe { r ->
        r.executor.execute { try { LearnedBackup.of(r.app).sync(BackupTransport.Part.STATS, r.store()) } catch (_: Throwable) {} }
        dev.vibeboard.typing.CapsStore.backupPrefChanged()
        dev.vibeboard.personal.VbPersonal.backupPrefChanged() // the personal store's copy (its tables only)
        dev.vibeboard.typing.CorrStore.backupPrefChanged() // the learned corrections' copy
        VbLearner.backupPrefChanged() // the learned decision weights' copy
    }

    /** sets the gate from the open field: closed where nothing may be kept (private fields, incognito, and every password field, [Keep.isPassword]) */
    private fun closeGate(r: Rt) = Keep.setPrivate(r.collector.keepsNothing, r.collector.fieldClass == FieldClass.PASSWORD)

    private fun applyIncognito(r: Rt, p: SharedPreferences) {
        val on = p.getBoolean(helium314.keyboard.latin.settings.Settings.PREF_ALWAYS_INCOGNITO_MODE, helium314.keyboard.latin.settings.Defaults.PREF_ALWAYS_INCOGNITO_MODE)
        r.collector.setSuspended(on)
        closeGate(r)
        if (on) { latest?.let { r.data.tuning.discard(it.id) }; latest = null }
        forgetWordState() // either way: what was held for the word typed before the switch does not cross it
    }

    /**
     * what the shadow decoder, the live decoder, the missing-space repair, the overlay and the language-model glue remember of the last word (its text
     * and taps, in memory): gone at a field change and when incognito is switched, so nothing of a private field outlives it
     */
    private fun forgetWordState() {
        dev.vibeboard.shadow.LiveDecoder.fieldChanged()
        dev.vibeboard.shadow.SpaceRepair.fieldEnded(); dev.vibeboard.shadow.StrayJoin.fieldEnded()
        dev.vibeboard.glue.LlmGlue.fieldChanged()
        dev.vibeboard.shadow.PrevCheck.reset()
        dev.vibeboard.predict.VbPredict.shadowReset()
        clearOverlayTaps()
    }

    /**
     * whether something may be kept from the current field (not password, incognito, no-learning, no suggestions asked for, the incognito switch ...):
     * for the logs, counters and shadow work that must not run otherwise. The machinery itself asks [machinery].
     */
    @JvmStatic fun collecting(): Boolean = rt?.collector?.active == true

    /**
     * whether the typing machinery runs in the current field ([FieldClass.machinery]): key targets, the decoder, the model's second opinion, missing-space
     * repair, next-word suggestions. Also in private fields, where they read the taps and text in memory and nothing is kept ([Keep]); never in
     * password, e-mail and address fields, the lock screen or the keyboard's own app.
     */
    @JvmStatic fun machinery(): Boolean = rt?.collector?.seeing == true

    @JvmStatic fun refreshConfig(context: Context) = safe { readConfig(it, context.prefs()); dev.vibeboard.engine.TestHook.apply(context.prefs(), context.filesDir) }

    private fun readConfig(r: Rt, p: SharedPreferences) {
        // "Only what typing needs" first: the measuring-only switches below are read through it (the settings themselves keep their values)
        val wasQuiet = Quiet.on
        val quiet = p.getBoolean(Quiet.PREF, Quiet.DEFAULT)
        if (quiet != wasQuiet) flushCpu(r, wasQuiet)   // what was measured so far belongs to the old state
        Quiet.on = quiet
        r.collector.setSuspended(p.getBoolean(helium314.keyboard.latin.settings.Settings.PREF_ALWAYS_INCOGNITO_MODE, helium314.keyboard.latin.settings.Defaults.PREF_ALWAYS_INCOGNITO_MODE))
        closeGate(r)
        r.config.touch = p.getBoolean(CollectPrefs.TOUCH, CollectPrefs.DEF_TOUCH)
        r.config.tuningPref = p.getBoolean(CollectPrefs.TUNING, CollectPrefs.DEF_TUNING)
        r.config.tuning = r.config.tuningPref && !quiet
        r.config.tapSample = !quiet && p.getBoolean(CollectPrefs.TAP_SAMPLE, CollectPrefs.DEF_TAP_SAMPLE)
        Timing.enabled = !quiet && p.getBoolean(CollectPrefs.TIMING, CollectPrefs.DEF_TIMING)
        r.overlay = !quiet && p.getBoolean(CollectPrefs.DEBUG_OVERLAY, CollectPrefs.DEF_DEBUG_OVERLAY)
        r.data.tuning.corrSink = if (!quiet && p.getBoolean(CorrLog.PREF, CorrLog.DEFAULT)) r.corrLogger else null
        dev.vibeboard.engine.HitEngine.enabled = p.getBoolean(dev.vibeboard.engine.HitEngine.PREF, dev.vibeboard.engine.HitEngine.DEFAULT)
        dev.vibeboard.engine.HitEngine.setSpaceMode(dev.vibeboard.engine.HitEngine.spaceModeFrom(p))
        val keyMode = dev.vibeboard.engine.KeyPriors.modeFrom(p) // "Key targets" (the old on/off switch migrated)
        dev.vibeboard.engine.KeyPriors.setMode(keyMode)
        val fnOn = p.getBoolean(dev.vibeboard.engine.FnKeys.PREF, dev.vibeboard.engine.FnKeys.DEFAULT)   // "Key targets over function keys" (off by default)
        if (fnOn) r.executor.execute { try { dev.vibeboard.engine.FnKeys.load(r.data.stats.counterSums(dev.vibeboard.engine.FnKeys.PREFIX)) } catch (_: Throwable) {} }
        if (fnOn != dev.vibeboard.engine.FnKeys.on) { dev.vibeboard.engine.FnKeys.on = fnOn; dev.vibeboard.engine.FnKeys.erased(); dev.vibeboard.engine.KeyViz.changed() }
        dev.vibeboard.engine.ContextWeight.load(p)   // "Custom context weight" (key targets; off by default)
        VbLearner.learnGamma = p.getBoolean(VbLearner.PREF_LEARN_GAMMA, VbLearner.DEFAULT_LEARN_GAMMA)   // "Learn the context weight from my typing" (on by default since generation 1)
        dev.vibeboard.engine.KeyPriors.touchTail = p.getBoolean(dev.vibeboard.engine.KeyPriors.PREF_TOUCH_TAIL, dev.vibeboard.engine.KeyPriors.DEFAULT_TOUCH_TAIL)   // "Touch term with a tail" (off by default; a correction in generation 4)
        dev.vibeboard.engine.KeyPriors.numberRowByTouch = p.getBoolean(dev.vibeboard.engine.KeyPriors.PREF_NUMBER_ROW_TOUCH, dev.vibeboard.engine.KeyPriors.DEFAULT_NUMBER_ROW_TOUCH)   // comparison aids (Developer; on by default)
        dev.vibeboard.engine.KeyPriors.freeRestLimits = p.getBoolean(dev.vibeboard.engine.KeyPriors.PREF_FREE_REST_LIMITS, dev.vibeboard.engine.KeyPriors.DEFAULT_FREE_REST_LIMITS)
        dev.vibeboard.typing.AcroWord.trust = p.getBoolean(dev.vibeboard.typing.AcroWord.PREF, dev.vibeboard.typing.AcroWord.DEFAULT)   // "Trust taps more in acronyms"
        ModesShadow.on = !quiet && p.getBoolean(ModesShadow.PREF, ModesShadow.DEFAULT)   // "Compare key-target modes" (a measurement, off by default)
        GammaFeedHook.apply(p)   // the hidden test hook of that learner (absent: nothing)
        dev.vibeboard.engine.KeyLabels.setEnabled(dev.vibeboard.engine.KeyPriors.labelsFrom(p, keyMode))
        dev.vibeboard.engine.KeyLabels.hintsFollow = p.getBoolean(dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_PREF, dev.vibeboard.engine.KeyLabels.HINTS_FOLLOW_DEFAULT)
        dev.vibeboard.engine.SymbolPos.load(p)   // "Long-press symbols use"
        dev.vibeboard.engine.ModelKeyPriors.live = p.getBoolean(dev.vibeboard.engine.ModelKeyPriors.PREF, dev.vibeboard.engine.ModelKeyPriors.DEFAULT)
        VbPosture.live = p.getBoolean(VbPosture.PREF, VbPosture.DEFAULT)
        dev.vibeboard.engine.PostureBadge.enabled = !quiet && p.getBoolean(dev.vibeboard.engine.PostureBadge.PREF, dev.vibeboard.engine.PostureBadge.DEFAULT)
        VbPosture.forced = when (p.getString(VbPosture.PREF_TEST, "")) { "two" -> dev.vibeboard.engine.decode.Posture.TWO
            "right" -> dev.vibeboard.engine.decode.Posture.RIGHT; "left" -> dev.vibeboard.engine.decode.Posture.LEFT; else -> null }
        VbPosture.forcedUnknown = p.getString(VbPosture.PREF_TEST, "") == "one"
        dev.vibeboard.engine.KeyViz.compareModel = !quiet && p.getBoolean(dev.vibeboard.engine.KeyViz.PREF_MODEL, dev.vibeboard.engine.KeyViz.DEFAULT_MODEL)
        dev.vibeboard.engine.KeyViz.setEnabled(!quiet && p.getBoolean(dev.vibeboard.engine.KeyViz.PREF, dev.vibeboard.engine.KeyViz.DEFAULT))
        dev.vibeboard.engine.KeyViz.setExact(!quiet && p.getBoolean(dev.vibeboard.engine.KeyViz.PREF_EXACT, dev.vibeboard.engine.KeyViz.DEFAULT_EXACT))
        dev.vibeboard.engine.KeyViz.setShapes(!quiet && p.getBoolean(dev.vibeboard.engine.KeyViz.PREF_SHAPES, dev.vibeboard.engine.KeyViz.DEFAULT_SHAPES))
        dev.vibeboard.engine.KeyViz.motion = p.getBoolean(dev.vibeboard.engine.KeyViz.PREF_MOTION, dev.vibeboard.engine.KeyViz.DEFAULT_MOTION)
        dev.vibeboard.engine.KeyViz.setLegacy(p.getBoolean(dev.vibeboard.engine.KeyViz.PREF_LEGACY, false))
        dev.vibeboard.shadow.SpaceRepair.enabled = p.getBoolean(dev.vibeboard.shadow.SpaceRepair.PREF, dev.vibeboard.shadow.SpaceRepair.DEFAULT)
        dev.vibeboard.shadow.StrayJoin.enabled = p.getBoolean(dev.vibeboard.shadow.StrayJoin.PREF, dev.vibeboard.shadow.StrayJoin.DEFAULT)
        dev.vibeboard.shadow.LiveDecoder.spellingChannel = p.getBoolean(dev.vibeboard.shadow.LiveDecoder.PREF_SPELLING_CHANNEL, dev.vibeboard.shadow.LiveDecoder.DEFAULT_SPELLING_CHANNEL)
        dev.vibeboard.shadow.LiveDecoder.bkspLetter = p.getBoolean(dev.vibeboard.shadow.LiveDecoder.PREF_BKSP_LETTER, dev.vibeboard.shadow.LiveDecoder.DEFAULT_BKSP_LETTER)
        dev.vibeboard.inspect.DecisionInspector.apply(p.getBoolean(dev.vibeboard.inspect.DecisionInspector.PREF, dev.vibeboard.inspect.DecisionInspector.DEFAULT))
        dev.vibeboard.typing.VbComplete.on = p.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_COMPLETIONS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_COMPLETIONS)
        dev.vibeboard.shadow.SpaceRepair.decoderOn = p.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_DECODER_CORRECTS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_DECODER_CORRECTS)
        dev.vibeboard.shadow.DecoderShadow.applyPref(!quiet && p.getBoolean(dev.vibeboard.shadow.DecoderShadow.PREF, dev.vibeboard.shadow.DecoderShadow.DEFAULT),
            p.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_DECODER_CORRECTS, dev.vibeboard.typing.VbTypingSettings.DEFAULT_DECODER_CORRECTS),
            p.getBoolean(dev.vibeboard.typing.VbTypingSettings.PREF_SWIPE_TYPING, dev.vibeboard.typing.VbTypingSettings.DEFAULT_SWIPE_TYPING),
            ((dev.vibeboard.shadow.SpaceRepair.enabled || dev.vibeboard.shadow.StrayJoin.enabled) && !dev.vibeboard.shadow.SpaceRepair.decoderOn) || dev.vibeboard.typing.VbComplete.on)
    }

    /** adds what the battery account measured since the last flush to the stored counters (executor thread), under the quiet state it was measured in */
    private fun flushCpu(r: Rt, quiet: Boolean) {
        try { r.executor.execute { try { Cpu.flushInto(r.data.stats, IsoWeek.of(today()), quiet) } catch (_: Throwable) {} } } catch (_: Throwable) {}
    }

    /** the battery line (docs/engine-decoder.md, "Battery"): CPU time per 100 words by group, one line per state of the quiet switch that has words; empty with no data */
    @JvmStatic fun batteryLines(): List<String> {
        val r = rt ?: return emptyList()
        return try {
            Cpu.flushInto(r.data.stats, IsoWeek.of(today()), Quiet.on)
            val s = r.data.stats
            val sums = s.counterSums("cpu.")
            Cpu.lines(Cpu.columns(sums::get)) + Cpu.modelLines(Cpu.modelRows(sums))
        } catch (_: Throwable) { emptyList() }
    }

    private fun scheduleLoad(r: Rt) {
        r.executor.execute {
            try {
                val t0 = System.nanoTime()
                r.store().load()
                try { LearnedBackup.of(r.app).afterLoad(BackupTransport.Part.STATS, r.store()) } catch (_: Throwable) {} // vibeboard: a restored copy is merged now
                Timing.record("store_load", (System.nanoTime() - t0) / 1e6f, 1)
                dev.vibeboard.engine.HitEngine.invalidate() // the statistics are in memory now: the hit regions can use them
                dev.vibeboard.shadow.DecoderShadow.invalidate()
            } catch (_: Throwable) {}
        }
    }

    /**
     * onStartInput, before the keyboard view starts for the field (and before anything of that start is timed): a field that will be private
     * (a password field of any kind, one that asks for no personalized learning or for no suggestions, or the incognito switch is on; not an e-mail or
     * address field, not the keyboard's own app) closes the gate already. The previous field's words were finished at onFinishInput. [startField] decides for good.
     */
    @JvmStatic fun fieldStarting(context: Context, ei: EditorInfo?) = safe { _ ->
        dev.vibeboard.engine.KeyViz.fieldClosed() // the field that follows may be of another kind: nothing is shown until its class is known
        if (ei != null && willBePrivate(context, ei)) Keep.setPrivate(true, isPasswordEditor(ei))
    }

    /**
     * keyboard_start / keyboard_show: timed for the field they belong to, judged from its own EditorInfo, never for one that is private,
     * whatever order the system calls the input method in (seen on the emulator: the first opening of a no-suggestions field after an ordinary
     * one was timed with the gate still open). Nor for a start that is no text field at all (TYPE_NULL): between two apps the launcher starts input with
     * such an editor (logged on the emulator: package of the launcher, input type 0), and its pair of entries sat right before the first private
     * field opened after an ordinary one; no keyboard is shown for it, so there is nothing to time.
     */
    @JvmStatic fun timeFieldStart(stage: String, ms: Float, ei: EditorInfo?) {
        val r = rt ?: return
        try { if (ei != null && (ei.inputType == InputType.TYPE_NULL || willBePrivate(r.app, ei))) return } catch (_: Throwable) { return }
        Timing.record(stage, ms, 1)
    }

    /** a password field of any variation (text, visible, web, number): nothing at all is recorded there ([Keep.isPassword]) */
    internal fun isPasswordEditor(ei: EditorInfo): Boolean = helium314.keyboard.latin.utils.InputTypeUtils.isAnyPasswordInputType(ei.inputType)

    private fun willBePrivate(context: Context, ei: EditorInfo): Boolean {
        if (isPasswordEditor(ei)) return true // before the own-app check: a password field of the keyboard's own app is a password field
        if (context.prefs().getBoolean(helium314.keyboard.latin.settings.Settings.PREF_ALWAYS_INCOGNITO_MODE, helium314.keyboard.latin.settings.Defaults.PREF_ALWAYS_INCOGNITO_MODE)) return true
        if (ei.packageName == context.packageName) return false
        if (ei.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT) {
            val v = ei.inputType and InputType.TYPE_MASK_VARIATION
            if (v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_URI) return false
        }
        return (ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0 || (ei.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
    }

    /** A new text field (or the same one again) is started: decides whether it may be collected from. */
    @JvmStatic fun startField(context: Context, editorInfo: EditorInfo?, sv: SettingsValues) = safe { r ->
        dev.vibeboard.engine.KeyPriors.invalidate(dev.vibeboard.engine.KeyPriors.WHY_FIELD); dev.vibeboard.engine.KeyPriors.fieldStarted(context); dev.vibeboard.engine.KeyPriors.fieldIdentity(editorInfo?.let { "${it.packageName}/${it.fieldId}/${it.fieldName}/${it.inputType}/${it.imeOptions}" }) /* "Pause key resizing" ends with another field */; dev.vibeboard.shadow.SpaceRepair.invalidate(); dev.vibeboard.shadow.StrayJoin.invalidate()
        dev.vibeboard.engine.TestHook.apply(context.prefs(), context.filesDir) // the hidden test hook (off by default)
        dev.vibeboard.engine.FnKeys.forget() // an app that restarts its input ends no field
        SaveHub.shown() // the keyboard is on screen: a pending hide write is dropped ([SaveHub])
        readConfig(r, context.prefs())
        val cls = fieldClassOf(context, editorInfo, sv)
        r.collector.startField(cls) // the previous field's words become statistics first (or are dropped, if it was private) ...
        dev.vibeboard.engine.KeyViz.fieldOpened() // the class is known now: pictures asked for before it was are dropped
        closeGate(r) // ... then the gate is set for this one
        r.collector.arm = armOf(context, sv)
        dev.vibeboard.engine.KeyPriors.urlField = cls == FieldClass.URI && context.prefs().getBoolean(dev.vibeboard.engine.KeyPriors.URL_PREF, dev.vibeboard.engine.KeyPriors.URL_DEFAULT) // an address field: the learned key centers are read, nothing is kept
        dev.vibeboard.engine.KeyPriors.urlMove = dev.vibeboard.engine.KeyPriors.urlMoveWanted(cls, context.prefs().getBoolean(dev.vibeboard.engine.KeyPriors.URL_MOVE_PREF, dev.vibeboard.engine.KeyPriors.URL_MOVE_DEFAULT), dev.vibeboard.engine.KeyPriors.modeFrom(context.prefs()) == dev.vibeboard.engine.decode.TapMode.OFF) // key movement in an address field (nothing is kept)
        maybeWarn(r, cls)
        val st = r.storeIfCreated()
        if (st == null || st.state != SecureStore.State.READY) scheduleLoad(r) // retry after unlocking
        latest = null
        forgetWordState()
        // the model is woken now (it may have been unloaded while idle) and its context primed, so that the first word of the field is decided with it; off the main thread,
        // nothing is read from the field and nothing is kept (not in password, lock-screen or unknown fields)
        if (!excludedFromWarnings(cls) && dev.vibeboard.shadow.CascadeLive.askEveryWord) try { r.executor.execute { dev.vibeboard.glue.LlmGlue.wake() } } catch (_: Throwable) {}
        if (r.collector.seeing) dev.vibeboard.shadow.DecoderShadow.fieldStarted() // the user-word trie for the decoder (read-only), also in private fields
    }

    /** The scorecard's arm ([Arm]) of the switches in force in a field that starts now. */
    private fun armOf(context: Context, sv: SettingsValues): Int = try {
        val p = context.prefs()
        Arm.of(sv.mVbTyping.decoderCorrects,
            dev.vibeboard.llm.LlmRuntime.modelInstalled(context) && dev.vibeboard.llm.LlmPrefs.shadowEnabled(p, true),
            sv.mVbTyping.modelEveryWord,
            dev.vibeboard.engine.KeyPriors.modeFrom(p) != dev.vibeboard.engine.decode.TapMode.OFF,
            sv.mVbTyping.repairMissingSpaces, sv.mVbTyping.learnedCorrections, sv.mAutoCorrectEnabled,
            false, // predict_pause: that switch was removed (the bit stays in the export, always 0 from build 77 on)
            p.getBoolean(dev.vibeboard.engine.HitEngine.PREF, dev.vibeboard.engine.HitEngine.DEFAULT))
    } catch (_: Throwable) { 0 }

    @JvmStatic fun fieldEnded() = safe { r ->
        dev.vibeboard.engine.KeyPriors.urlField = false
        dev.vibeboard.engine.KeyPriors.urlMove = false
        dev.vibeboard.engine.KeyViz.fieldClosed()
        dev.vibeboard.engine.KeyPriors.invalidate(dev.vibeboard.engine.KeyPriors.WHY_FIELD); dev.vibeboard.shadow.SpaceRepair.invalidate(); dev.vibeboard.shadow.StrayJoin.invalidate()
        dev.vibeboard.engine.FnKeys.forget()
        r.collector.endField()
        latest = null
        forgetWordState()
        dev.vibeboard.swipe.SwipeTyping.idleMoment()   // the personal swipe parameters are refitted, off the main thread, if new sums came in
        if (r.collector.seeing) dev.vibeboard.shadow.DecoderShadow.idleMoment()   // no typing to disturb: a stale user-word trie is read now (where the machinery runs)
        // no write here: a chat app ends its field at every message; the one writer ([SaveHub]) writes after a quiet time or when the keyboard hides
    }

    @JvmStatic fun keyboardHidden() = safe { r ->
        dev.vibeboard.engine.KeyViz.fieldClosed()
        dev.vibeboard.engine.KeyPriors.invalidate(dev.vibeboard.engine.KeyPriors.WHY_FIELD); dev.vibeboard.shadow.SpaceRepair.invalidate(); dev.vibeboard.shadow.StrayJoin.invalidate()
        dev.vibeboard.engine.FnKeys.forget()
        r.collector.keyboardHidden()
        latest = null
        if (r.collector.seeing) dev.vibeboard.shadow.DecoderShadow.idleMoment()
        hideNow(r)
    }

    /**
     * The class a field declares by its input type alone: [FieldClass.EMAIL] or [FieldClass.URI] for a text field with that variation, else null (then the
     * other rules decide). Nothing else classes a field as an address: not the package, not the action. (Until build 117 a Mozilla browser's single-line field with
     * the Go action counted as the address bar whatever it declared; Firefox's own bar declares the URI variation, and an input inside a web page that sits in a
     * form gets the Go action too, so that rule took page inputs for the bar. A page input of type url or search declares the URI variation, like the bar: it is
     * an address field; the two cannot be told apart.)
     */
    internal fun variationClass(inputType: Int): FieldClass? {
        if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return null
        return when (inputType and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldClass.EMAIL
            InputType.TYPE_TEXT_VARIATION_URI -> FieldClass.URI
            else -> null
        }
    }

    private fun fieldClassOf(context: Context, ei: EditorInfo?, sv: SettingsValues): FieldClass {
        if (ei == null) return FieldClass.UNKNOWN
        val ia = sv.mInputAttributes
        // a password field is one before everything else, the lock screen included: not even a count is kept there ([Keep.isPassword])
        if (ia.mIsPasswordField || isPasswordEditor(ei)) return FieldClass.PASSWORD
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && (km.isKeyguardLocked || km.isDeviceLocked)) return FieldClass.LOCKED
        variationClass(ei.inputType)?.let { return it } // e-mail or address by the declared variation, nothing else (see variationClass)
        if (ei.packageName == context.packageName) return FieldClass.OWN_APP
        // private fields: the machinery runs, nothing is kept (Keep)
        if (ia.mNoLearning) return FieldClass.NO_LEARNING
        if (sv.mIncognitoWithoutOverride) return FieldClass.INCOGNITO
        if (sv.mSuggestionsOverridden) return FieldClass.NO_LEARNING // the app asked for no suggestions, the keyboard shows them anyway: nothing is kept
        return FieldClass.NORMAL
    }

    /**
     * Tells the user, in the suggestion strip when the keyboard appears, if the collected data is not being saved or is saved
     * without lock-screen protection (see [SaveWarningPolicy] for when; [StripNotice] for how it is shown). Never in password
     * fields or on the lock screen; no toast (Android hides those for apps without notification permission), no permission, no
     * focus. Looked at a moment after the field started, so the keyboard is never delayed.
     */
    private fun maybeWarn(r: Rt, cls: FieldClass) {
        StripNotice.startField()
        r.main.removeCallbacks(r.warn)
        if (excludedFromWarnings(cls)) return
        r.main.postDelayed(r.warn, WARN_DELAY_MS)
    }

    private fun excludedFromWarnings(cls: FieldClass) = cls == FieldClass.PASSWORD || cls == FieldClass.LOCKED || cls == FieldClass.UNKNOWN

    private fun warnIfDue(r: Rt) {
        val sink = noticeSink ?: return
        if (!StripNotice.canShow() || excludedFromWarnings(r.collector.fieldClass)) return
        if (saveWarnIfDue(r, sink)) return
        modelNoticeIfDue(r, sink)
    }

    /**
     * The model is installed and on but not in use (a load failed or did not finish, the engine gave up): one short notice in the strip, at most every
     * [MODEL_NOTICE_EVERY_MS], tapping it opens the Language model screen (where the state row retries the load). Not while the user types, not in private fields.
     */
    private fun modelNoticeIfDue(r: Rt, sink: NoticeSink) {
        val p = r.app.prefs(); val now = System.currentTimeMillis()
        if (!p.getBoolean(CollectPrefs.WARNINGS, CollectPrefs.DEF_WARNINGS)) return
        if (!ModelNoticePolicy.due(now, p.getLong(PREF_MODEL_NOTICE_LAST, 0L), dev.vibeboard.glue.LlmGlue.installedButUnused(), MODEL_NOTICE_EVERY_MS)) return
        if (sink.show(r.app.getString(R.string.vb_warn_model_unused), helium314.keyboard.settings.SettingsDestination.LanguageModel))
            p.edit().putLong(PREF_MODEL_NOTICE_LAST, now).apply()
    }

    private const val PREF_MODEL_NOTICE_LAST = "vb_model_notice_last"
    private const val MODEL_NOTICE_EVERY_MS = 6L * 3600_000L

    /** the save warning, if one is due; true if the sink showed it */
    private fun saveWarnIfDue(r: Rt, sink: NoticeSink): Boolean {
        val st = r.storeIfCreated() ?: return false
        var shown = false
        val p = r.app.prefs()
        val state = SaveWarningPolicy.State(
            p.getString(CollectPrefs.WARN_STATE, null)?.let { n -> SaveHealth.values().firstOrNull { it.name == n } } ?: SaveHealth.UNKNOWN,
            p.getLong(CollectPrefs.WARN_LAST, 0L))
        val before = state.health to state.lastWarnedMs
        SaveWarningPolicy.evaluateAndCommit(state, SaveWarningPolicy.healthOf(st), System.currentTimeMillis(),
            p.getBoolean(CollectPrefs.WARNINGS, CollectPrefs.DEF_WARNINGS)) { kind ->
            val ok = sink.show(when (kind) {
                SaveWarningKind.NOT_SAVED -> r.app.getString(R.string.vb_warn_not_saved, SaveWarningPolicy.reasonOf(st))
                SaveWarningKind.UNPROTECTED -> r.app.getString(R.string.vb_warn_no_lock)
            }, helium314.keyboard.settings.SettingsDestination.VibeboardData)
            if (ok) shown = true
            ok
        }
        if (before != (state.health to state.lastWarnedMs))
            p.edit().putString(CollectPrefs.WARN_STATE, state.health.name).putLong(CollectPrefs.WARN_LAST, state.lastWarnedMs).apply()
        return shown
    }

    /** Where the notice is shown: set by the input method. */
    @Volatile private var noticeSink: NoticeSink? = null
    @JvmStatic fun setNoticeSink(sink: NoticeSink?) { noticeSink = sink }
    private const val WARN_DELAY_MS = 1200L

    // ---- persistence (background thread)

    /**
     * The keyboard was hidden (a field ending writes nothing: a chat app restarts its field at every message): what changed is written by the one writer
     * ([SaveHub]) two minutes later unless the keyboard is shown again by then. The statistics are marked as changed here too: counts that no commit
     * announced (taps, a posture round) go with the round.
     */
    private fun hideNow(r: Rt) {
        SaveHub.dirty("collector") { postWrite(r) }
        SaveHub.hidden()
    }

    /** the one writer's job for the statistics (and the correction log's counts): the collector's own thread writes, never the main thread */
    private fun postWrite(r: Rt) {
        try {
            r.executor.execute {
                save(r, force = true, minIntervalMs = 0)
                if (r.data.tuning.corrSink != null) try { r.corrStore.flushCounts() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /** vibeboard: a posture calibration round is being recorded and the open field is the keyboard's own app (the calibration screen) */
    @JvmStatic fun calibratingHere(): Boolean = VbPosture.calibrating >= 0 && rt?.collector?.fieldClass == FieldClass.OWN_APP

    /** vibeboard: something the user did on a screen (a calibration round) is saved at the next batch, not only after typing */
    @JvmStatic fun saveSoon() = safe { scheduleSave(it) }

    private fun save(r: Rt, force: Boolean, minIntervalMs: Long = 0) {
        try {
            val t0 = System.nanoTime()
            val c0 = Cpu.begin()
            Cpu.flushInto(r.data.stats, IsoWeek.of(today()), Quiet.on)
            val st = r.store()
            val saved = st.save(force = force, minIntervalMs = minIntervalMs)
            Cpu.end(Cpu.Stage.STORE_SAVE, c0)
            if (saved) { Timing.record("store_save", (System.nanoTime() - t0) / 1e6f, 1); backupCopy(r, st) }
            else if (st.lastError != null || (minIntervalMs > 0 && st.dirty())) scheduleSave(r) // failed: try again at the next interval (the key is chosen anew each time); too soon after the last write: the batched save takes it
        } catch (e: Throwable) {
            Timing.record("store_save_failed", 0f, 1)
        }
    }

    /** The statistics changed (a commit, a calibration round, a failed write to retry): written with the next round of the one writer ([SaveHub]). Cheap, any thread. */
    private fun scheduleSave(r: Rt) { SaveHub.dirty("collector") { postWrite(r) } }

    /** vibeboard: with the backup switch on, the learned statistics are copied to the backup directory (at most once an hour); on the executor thread */
    private fun backupCopy(r: Rt, st: SecureStore) {
        try { LearnedBackup.of(r.app).afterSave(BackupTransport.Part.STATS, st) } catch (_: Throwable) {}
    }

    /**
     * vibeboard: the bytes of every learned store as the backup copies and the backup file carry them, read NOW (a store that is not loaded yet is loaded: blocking, call
     * it on a background thread). Null when any store cannot be read (the phone is locked, the keyboard never ran in this process): the caller must not make a file that
     * silently lacks learned data.
     */
    @JvmStatic fun transportParts(): Map<BackupTransport.Part, ByteArray>? {
        val r = rt ?: return null
        return try {
            val st = r.store()
            if (st.load() != SecureStore.State.READY) return null
            val parts = LinkedHashMap<BackupTransport.Part, ByteArray>()
            parts[BackupTransport.Part.STATS] = st.transportBytes() ?: return null
            parts[BackupTransport.Part.CAPS] = dev.vibeboard.typing.CapsStore.transportBytes() ?: return null
            parts[BackupTransport.Part.PERSONAL] = dev.vibeboard.personal.VbPersonal.transportBytes() ?: return null
            parts[BackupTransport.Part.CORRECTIONS] = dev.vibeboard.typing.CorrStore.transportBytes() ?: return null
            parts[BackupTransport.Part.LEARNER] = VbLearner.transportBytes() ?: return null
            parts
        } catch (_: Throwable) { null }
    }

    // ---- backup file (passphrase) and its import, on a background thread

    /** The learned data as an encrypted backup file, or a [BackupResult] that says why not. */
    fun backupFile(passphrase: CharArray, iterations: Int = BackupFile.ITERATIONS): Pair<ByteArray?, BackupResult> {
        val r = rt ?: return null to BackupResult.NOT_READY
        try {
            val parts = LinkedHashMap<BackupTransport.Part, ByteArray>()
            val st = r.store()
            if (st.load() != SecureStore.State.READY) return null to BackupResult.NOT_READY
            st.transportBytes()?.let { parts[BackupTransport.Part.STATS] = it }
            dev.vibeboard.typing.CapsStore.transportBytes()?.let { parts[BackupTransport.Part.CAPS] = it }
            dev.vibeboard.personal.VbPersonal.transportBytes()?.let { parts[BackupTransport.Part.PERSONAL] = it } // vibeboard
            dev.vibeboard.typing.CorrStore.transportBytes()?.let { parts[BackupTransport.Part.CORRECTIONS] = it } // vibeboard
            VbLearner.transportBytes()?.let { parts[BackupTransport.Part.LEARNER] = it } // vibeboard: the learned decision weights (numbers only)
            return BackupFile.encode(passphrase, parts, iterations) to BackupResult.OK
        } catch (_: Throwable) { return null to BackupResult.FAILED }
    }

    /** Merges a backup file into the stores (never replacing what is here); nothing changes unless the result is OK. */
    fun importBackupFile(file: ByteArray, passphrase: CharArray): BackupResult {
        val r = rt ?: return BackupResult.NOT_READY
        try {
            val parts = when (val d = BackupFile.decode(passphrase, file)) {
                is BackupFile.Decoded.Ok -> d.parts
                BackupFile.Decoded.Damaged -> return BackupResult.DAMAGED
                BackupFile.Decoded.WrongPassphraseOrDamaged -> return BackupResult.WRONG_PASSPHRASE
            }
            val st = r.store()
            if (st.load() != SecureStore.State.READY) return BackupResult.NOT_READY
            val caps = parts[BackupTransport.Part.CAPS]
            if (caps != null && !dev.vibeboard.typing.CapsStore.canImport()) return BackupResult.NOT_READY
            val personal = parts[BackupTransport.Part.PERSONAL] // vibeboard
            if (personal != null && !dev.vibeboard.personal.VbPersonal.canImport()) return BackupResult.NOT_READY
            val corrections = parts[BackupTransport.Part.CORRECTIONS] // vibeboard
            if (corrections != null && !dev.vibeboard.typing.CorrStore.canImport()) return BackupResult.NOT_READY
            val learner = parts[BackupTransport.Part.LEARNER] // vibeboard
            if (learner != null && !VbLearner.canImport()) return BackupResult.NOT_READY
            val stats = parts[BackupTransport.Part.STATS]
            if (stats != null) when (st.importOlder(stats)) {
                SecureStore.ImportResult.INVALID -> return BackupResult.DAMAGED
                SecureStore.ImportResult.NOT_READY -> return BackupResult.NOT_READY
                else -> { dev.vibeboard.engine.HitEngine.invalidate(); dev.vibeboard.shadow.DecoderShadow.invalidate() }
            }
            if (caps != null && dev.vibeboard.typing.CapsStore.importOlder(caps) == SecureStore.ImportResult.INVALID) return BackupResult.DAMAGED
            if (personal != null && dev.vibeboard.personal.VbPersonal.importOlder(personal) == SecureStore.ImportResult.INVALID) return BackupResult.DAMAGED // vibeboard
            if (corrections != null && dev.vibeboard.typing.CorrStore.importOlder(corrections) == SecureStore.ImportResult.INVALID) return BackupResult.DAMAGED // vibeboard
            if (learner != null && VbLearner.importOlder(learner) == SecureStore.ImportResult.INVALID) return BackupResult.DAMAGED // vibeboard
            return BackupResult.OK
        } catch (_: Throwable) { return BackupResult.FAILED }
    }

    enum class BackupResult { OK, NOT_READY, DAMAGED, WRONG_PASSPHRASE, FAILED }

    // ---- settings screen

    class Status(val state: SecureStore.State, val keyLostFile: Boolean, val fileBytes: Long, val taps: Long, val labelledTaps: Long,
                 val words: Long, val tuningEvents: Int, val timingEvents: Int, val sample: Int, val profiles: Int,
                 /** wall clock time of the last successful save in this process, 0 if none */ val lastSavedMs: Long = 0L,
                 /** why the last save failed, null if it did not */ val saveError: String? = null,
                 /** the key the file on disk uses: null if no file */ val keyKind: KeyKind? = null)

    @JvmStatic fun status(): Status? {
        val r = rt ?: return null
        val s = r.data.stats
        val labelled = synchronized(s) { s.cells.values.sumOf { it.n + it.far }.toLong() }
        val words = synchronized(s) { s.counters.entries.filter { it.key.name.startsWith("words.") && it.key.name != Counter.MISSED_SPACE && it.key.name != Counter.SPACE_FOR_LETTER }.sumOf { it.value } } // the two space counters count taps, not words
        val st = r.storeIfCreated()
        return Status(st?.state ?: SecureStore.State.NOT_LOADED, st?.keyLostFile != null, st?.fileBytes ?: 0L, s.counterTotal(Counter.CHARS), labelled, words,
            r.data.tuning.ring.size(), r.data.timing.ring.size(), s.sample.size, s.profiles.size,
            st?.lastSavedWallMs ?: 0L, st?.lastError ?: if (st?.state == SecureStore.State.UNREADABLE) "stored data unreadable" else null, st?.keyKind)
    }

    /** Writes the export (gzip JSON) to [out] and closes it; false if nothing could be written. Call on a background thread. */
    @JvmStatic fun export(out: java.io.OutputStream, meta: Map<String, String>): Boolean {
        val r = rt ?: return false
        try { r.store().load() } catch (_: Throwable) {} // data on disk that has not been read yet belongs in the export
        try { Cpu.flushInto(r.data.stats, IsoWeek.of(today()), Quiet.on) } catch (_: Throwable) {}
        val withDay = LinkedHashMap(meta); withDay["exported_day"] = today().toString()
        withDay["quiet"] = if (Quiet.on) "1" else "0"   // schema 30: "Only what typing needs" is on now (the window since it was switched on has no shadow data: see the battery block)
        try { // vibeboard: learned corrections, numbers only (never the pairs)
            // pairs: stored now; automatic / offered / undone: how often the pairs acted on committed words since the data was last erased (the stats
            // counters corrections.*); automatic_pairs: pairs that are automatic now (an undo can take a pair below the threshold again)
            val lc = dev.vibeboard.typing.LearnedCorrections
            val s = r.data.stats
            withDay["learned_corrections_pairs"] = lc.pairCount().toString()
            withDay["learned_corrections_automatic"] = s.counterTotal(lc.COUNT_AUTOMATIC).toString()
            withDay["learned_corrections_offered"] = s.counterTotal(lc.COUNT_OFFERED).toString()
            withDay["learned_corrections_undone"] = s.counterTotal(lc.COUNT_UNDONE).toString()
            withDay["learned_corrections_automatic_pairs"] = lc.automaticCount().toString()
            // schema 26 and 27: the learner of the decision weights and the mixture weights in effect, numbers only (its values, estimates, defaults and counts; docs/vibeboard-collect-schema.md)
            try { dev.vibeboard.llm.MixWeights.load(r.app.prefs()) } catch (_: Throwable) {}   // schema 27: the setting as stored (the export may run before any word was decided in this process)
            try { VbLearner.exportMeta(withDay, VbLearner.live) } catch (_: Throwable) {}
            try { ModesShadow.exportMeta(withDay) } catch (_: Throwable) {}   // schema 47: the comparison of key-target modes
            try { TapPosition.exportMeta(withDay) } catch (_: Throwable) {}   // schema 48: the vocabulary of the kpos.* counters
            // schema 23: what the user taught on the review screen, counts only (never the strings)
            withDay["learned_corrections_blocked"] = lc.blockedCount().toString()
            withDay["learned_corrections_protected"] = lc.protectedCount().toString()
            withDay["learned_corrections_taught"] = lc.taughtCount().toString()
            // schema 30: numbers about the personal store (never a word): entries, known, kept once or twice, outside the lexicon, slip-like, clean-up list, doubted, vouched, fixed, bands
            try { dev.vibeboard.personal.VbPersonal.storeStats()?.let { st -> for (k in STORE_STAT_KEYS) withDay["personal_store_$k"] = (st[k] ?: 0).toString() } } catch (_: Throwable) {}
        } catch (_: Throwable) {}
        CollectCodec.writeGzip(r.data, withDay, out, try { SettingsBlock.renderFor(r.app.prefs()) } catch (_: Throwable) { null })
        return true
    }

    /**
     * The review screen taught something about the word event shared with a correction log entry ([ref]): [taught] its corrected outcome (numbers
     * only, [TaughtOutcome]), null to take it back. Any thread; the collected data is read first if needed and saved at once. False: the event is
     * gone (older than the ring) or collection is not set up.
     */
    @JvmStatic fun teachEvent(ref: Int, taught: IntArray?): Boolean {
        val r = rt ?: return false
        if (ref == 0) return false
        return try {
            r.store().load()
            val ok = r.data.tuning.teach(ref, taught)
            if (ok) r.executor.execute { save(r, force = true) }
            ok
        } catch (_: Throwable) { false }
    }

    /** Deletes everything collected, in memory and on disk; call on a background thread. */
    @JvmStatic fun erase() {
        val r = rt ?: return
        try { dev.vibeboard.swipe.SwipeTyping.forgetPersonal() } catch (_: Throwable) {} // vibeboard: the personal swipe parameters fitted from the erased sums, at once
        try { dev.vibeboard.shadow.DecoderShadow.forgetTouchModels() } catch (_: Throwable) {} // vibeboard: so are the decoder's personal touch models
        try { dev.vibeboard.engine.KeyPriors.forget() } catch (_: Throwable) {} // vibeboard: and the key prior snapshot that holds such a model
        try { dev.vibeboard.shadow.SpaceRepair.forget(); dev.vibeboard.shadow.StrayJoin.forget() } catch (_: Throwable) {} // vibeboard: and the missing-space repair's decode and memory
        try { VbPosture.forget() } catch (_: Throwable) {} // vibeboard: the posture detector's learned sums, centers and a calibration round in progress
        try { ModesShadow.forget() } catch (_: Throwable) {} // vibeboard: the taps waiting for the comparison of key-target modes
        // first drop what is waiting in memory (it would otherwise be counted after the erase), then erase the data and the file
        r.main.post {
            try { r.collector.reset(); latest = null } catch (_: Throwable) {}
            dev.vibeboard.engine.FnKeys.erased()
            r.executor.execute { try { r.store().erase(); dev.vibeboard.engine.FnKeys.load(emptyMap()); LearnedBackup.of(r.app).delete(BackupTransport.Part.STATS) } catch (_: Throwable) {} } // vibeboard: the backup copy goes too
            r.executor.execute { try { r.corrStore.clear() } catch (_: Throwable) {} } // vibeboard: and the debug correction log
            try { dev.vibeboard.typing.LearnedCapitals.forget() } catch (_: Throwable) {} // vibeboard: the learned capitals go with everything else
            try { dev.vibeboard.personal.VbPersonal.forgetAll() } catch (_: Throwable) {} // vibeboard: and the personal language store
            try { dev.vibeboard.typing.LearnedCorrections.forgetAll() } catch (_: Throwable) {} // vibeboard: and the learned corrections
            r.executor.execute { try { dev.vibeboard.personal.InheritedData.eraseAll(r.app) } catch (_: Throwable) {} } // vibeboard: HeliBoard's typing history, the whole clipboard history (pinned too) and every plain backup copy
        }
    }

    @JvmStatic fun overlayEnabled(): Boolean = rt?.overlay == true

    /** The live data (also what tests inspect); null before [init]. */
    @JvmStatic fun data(): CollectData? = rt?.data

    // ---- touch capture

    /** Runs [block] on the low-priority thread of the collection (for work that needs the statistics but not the main thread). */
    @JvmStatic fun background(block: Runnable) {
        val r = rt ?: return
        try { r.executor.execute { try { block.run() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    }

    @JvmStatic fun collectingTaps(): Boolean = rt?.collector?.collectingTaps == true
    /** whether the touch hooks hand taps to the collector: where the machinery runs, also in private fields (followed in memory there, nothing kept) */
    @JvmStatic fun seeingTaps(): Boolean = rt?.collector?.seeingTaps == true

    @JvmStatic fun onTap(tap: Tap) = safe { if (dev.vibeboard.inspect.DecisionInspector.evalActive) return@safe; dev.vibeboard.shadow.DecoderShadow.keyPressed(); it.collector.onTap(tap) }   // vibeboard: keys typed into the inspector are no word's taps

    @JvmStatic @JvmOverloads fun countOnly(name: String, by: Long = 1) = safe { it.collector.countOnly(name, by) }
    /** a count of an action on a settings screen (no field open), numbers only, with collection switched on */
    @JvmStatic fun countOutsideField(name: String) = safe { it.collector.countOutsideField(name) }
    /** A scorecard counter of the open field's arm (`sc.<arm>.<metric>`; same gating as the taps). */
    @JvmStatic fun countArm(metric: String) = safe { it.collector.countArm(metric) }
    /** InputLogic: a Backspace press is being handled ([repeat]: a key repeat of a held Backspace); what it did is counted when the event is done. */
    @JvmStatic fun backspaceKey(repeat: Boolean) = safe { it.collector.backspaceKey(repeat) }

    /** The sums of one kept swipe (any thread): handed to the collector on the main thread, which stores them ([dev.vibeboard.swipe.SwipeFitStore.BATCH]). */
    @JvmStatic fun swipeKept(g: KeyGeometry, sums: DoubleArray, direct: Boolean = false) = safe { r ->
        if (direct) r.collector.swipeKept(g, sums) else r.main.post { try { r.collector.swipeKept(g, sums) } catch (_: Throwable) {} }
    }

    /** One swiped word's row of numbers (any thread): handed to the collector on the main thread. */
    @JvmStatic fun swipeLogRow(row: IntArray, direct: Boolean = false) = safe { r ->
        if (direct) r.collector.swipeLogRow(row) else r.main.post { try { r.collector.swipeLogRow(row) } catch (_: Throwable) {} }
    }

    /** the local day number (days since 1970 in the phone's time zone), as the tuning events' day */
    @JvmStatic fun dayNumber(): Int = today().toInt()

    /** tests: kept swipes waiting for their batch */
    @JvmStatic fun swipeBatchSizeForTest(): Int = rt?.collector?.swipeBatchSize() ?: 0
    /** the test hook's stores log: sizes of the touch statistics in memory (numbers only) */
    @JvmStatic fun testCounts(): String = rt?.data?.stats?.let { s -> "chars=${s.counterTotal(Counter.CHARS)} ctotal=${s.counterSums("").values.sum()} words=${s.counterSums("words.").values.sum()}" } ?: "chars=-1 ctotal=-1 words=-1"

    // ---- composing text and commits

    @JvmStatic fun letterTyped(codePoint: Int) = safe { it.collector.letterTyped(codePoint) }
    @JvmStatic fun backspaceComposing() = safe { it.collector.backspaceComposing() }
    @JvmStatic fun composingCleared() = safe { it.collector.composingCleared() }
    @JvmStatic fun composingRestarted(word: CharSequence) = safe { dev.vibeboard.engine.KeyPriors.invalidate(); dev.vibeboard.shadow.SpaceRepair.invalidate(); dev.vibeboard.shadow.StrayJoin.invalidate(); it.collector.composingRestarted(word) }
    /** HeliBoard reverted the last commit (an autocorrection or a picked suggestion) because of backspace. */
    @JvmStatic fun commitReverted() = safe { it.collector.lastCommitReverted() }
    /** Text with an unknown number of letters is being deleted (all pending words become invalid). */
    @JvmStatic fun committedTextDeleted() = safe { it.collector.committedTextDeleted() }
    /** Text with [letters] letters is being deleted outside the composing word. */
    @JvmStatic fun committedTextDeleted(letters: Int) = safe { it.collector.committedTextDeleted(letters) }
    /** The composing word is being deleted together with its text (word deletion, held backspace); [letters] of it are still to be deleted one by one. */
    @JvmStatic fun composingDeleted(letters: Int) = safe { it.collector.composingDeleted(letters) }
    @JvmStatic fun eventDone() { StripNotice.userInput(); safe { it.collector.eventDone() } }

    @JvmStatic fun userMovedCursor() = safe { r ->
        dev.vibeboard.engine.KeyPriors.invalidate(); dev.vibeboard.shadow.SpaceRepair.invalidate(); dev.vibeboard.shadow.StrayJoin.invalidate()
        r.collector.userMovedCursor()
        latest = null
        dev.vibeboard.shadow.PrevCheck.reset()
        dev.vibeboard.predict.VbPredict.shadowReset()
    }

    /**
     * A word was committed by InputLogic.commitChosenWord. [typed] is the composing text before the commit ("" if none),
     * [chosen] the text committed, [commitType] one of LastComposedWord.COMMIT_TYPE_*, [separator] the separator that caused it.
     */
    @JvmStatic fun onCommit(typed: String, chosen: String, commitType: Int, separator: String, info: SuggestedWordInfo?,
                            shown: SuggestedWords?, batchMode: Boolean) = safe { r ->
        lastCommitId = 0L
        val composing = typed.isNotEmpty()
        if (composing && !batchMode) Cpu.word()   // the denominator of the battery line
        val cpu0 = Cpu.begin()
        if (batchMode) r.collector.composingCleared() // gesture words have no taps
        // a change of case alone (automatic capital I) is not an autocorrection for the statistics
        val autocorrected = commitType == LastComposedWord.COMMIT_TYPE_DECIDED_WORD && !typed.equals(chosen, ignoreCase = true)
        val source = when {
            commitType != LastComposedWord.COMMIT_TYPE_MANUAL_PICK -> CommitSource.TYPED
            composing -> CommitSource.PICK
            else -> CommitSource.PREDICTION
        }
        var slot = -1
        if (info != null && shown != null) for (i in 0 until shown.size) if (shown.getInfo(i) === info) { slot = i; break }
        var outcome: TuningOutcome? = null
        val ev = latest
        latest = null
        if (r.config.tuning && r.collector.active) {
            if (ev != null && ev.typed == typed) {
                val idx = ev.words.indexOf(chosen).let { if (it >= 0) it else if (chosen == typed) -2 else -1 }
                val kind = when {
                    commitType == LastComposedWord.COMMIT_TYPE_MANUAL_PICK -> CommitKind.PICK
                    separator == LastComposedWord.NOT_A_SEPARATOR -> CommitKind.OTHER
                    separator == " " -> CommitKind.SPACE
                    else -> CommitKind.PUNCTUATION
                }
                outcome = TuningOutcome(idx, kind, autocorrected, stageMs = listOf("suggest" to ev.ms))
                r.collector.setCurrentSuggestionEvent(ev.id)
                r.data.tuning.setCommitted(ev.id, chosen)
                // the decoder acting committed a reading as several words: the debug correction log gets its word count and boundary kinds
                if (autocorrected && chosen.contains(' ') && r.data.tuning.corrSink != null) dev.vibeboard.shadow.LiveDecoder.boundsFor(typed)?.let { b -> r.data.tuning.markSpaceSplit(ev.id, b.length + 1, b) }
                lastCommitId = ev.id
            } else if (ev != null) r.data.tuning.discard(ev.id)
        } else if (ev != null) r.data.tuning.discard(ev.id)
        // the decoder acting committed a reading as several words: counted by kind and by size, and the commit is a split for the scorecard (whether or not a tuning event exists)
        if (autocorrected && chosen.contains(' ') && !typed.contains(' ') && !dev.vibeboard.shadow.SpaceRepair.isSplit(typed, chosen) && dev.vibeboard.shadow.LiveDecoder.decidedFor(typed))
            dev.vibeboard.shadow.LiveDecoder.boundsFor(typed)?.let { b -> dev.vibeboard.shadow.SpaceRepair.noteDecoderSplit(typed, chosen, b) }
        Cpu.end(Cpu.Stage.TUNING_LOG, cpu0)
        val cpu1 = Cpu.begin()
        r.collector.onCommit(chosen, source, autocorrected, slot, outcome, typed, if (autocorrected) corrKindOf(typed, chosen) else CorrKind.NONE)
        Cpu.end(Cpu.Stage.TOUCH_LEARN, cpu1)
        clearOverlayTaps()
        r.main.removeCallbacks(idleCheck)
        r.main.postDelayed(idleCheck, Collector.IDLE_MS + 500)
        scheduleSave(r)
    }

    /** Which corrector made the autocorrection of [typed] into [chosen] (main thread, at the commit; reads what each one noted for this word). */
    private fun corrKindOf(typed: String, chosen: String): Int = try {
        val learned = dev.vibeboard.typing.LearnedCorrections.noteFor(typed)
        when {
            dev.vibeboard.shadow.StrayJoin.isJoin(typed, chosen) -> CorrKind.STRAYSPACE
            dev.vibeboard.shadow.SpaceRepair.isSplit(typed, chosen) -> CorrKind.SPACEFIX
            learned != null && learned.startsWith("automatic|") && chosen.equals(learned.substringAfterLast('|'), ignoreCase = true) -> CorrKind.LEARNED
            dev.vibeboard.shadow.LiveDecoder.decidedFor(typed) -> CorrKind.DECODER
            else -> CorrKind.HB
        }
    } catch (_: Throwable) { CorrKind.HB }

    /** Finalizes words after 30 s without activity; asks to be run again while words are waiting and the user is still active. */
    private val idleCheck: Runnable = Runnable {
        try {
            val r = rt ?: return@Runnable
            val again = r.collector.onIdleCheck()
            if (again > 0) r.main.postDelayed(idleCheck, again)
        } catch (_: Throwable) {}
    }

    /**
     * Suggestions for the composing word were computed (any thread). Opens a tuning-log event for them; the previous
     * unfinished event of the same word is dropped. Returns the event id (0 if none) so that other code can call
     * [TuningLog.attachLm] on [tuning]. [ms] is the computation time.
     */
    @JvmStatic fun onSuggestions(words: SuggestedWords?, typed: String, ms: Float): Long {
        val r = rt ?: return 0
        val cpu0 = Cpu.begin()
        try {
            // Only where data is collected: the length of a word typed in a private field must not be recorded.
            if (r.collector.active) Timing.record("suggest", ms, typed.length)
            // the scorecard: a strip of next-word predictions was shown in a collected field
            if (typed.isEmpty() && words != null && words.isPrediction && words.size > 0) r.collector.countArm("pred.shown")
            if (words == null || !r.collector.active) return 0
            if (Quiet.on || !r.config.tuningPref) {   // an off "Suggestion log" (the default since generation 1) must not take the number away either: the model glue follows words that have one
                // "Only what typing needs": no record is made, but the word still gets a number (what makes the model's context requests go on exactly as without the
                // switch: the glue follows words that have one), and it is a number no record has, so every attach to it is refused
                val id = QUIET_ID_BASE + quietIds.incrementAndGet()
                latest = LatestEvent(id, typed, emptyList(), ms)
                return id
            }
            val n = minOf(words.size, TuningLog.MAX_CANDIDATES)
            val cands = ArrayList<TuningCandidate>(n)
            val list = ArrayList<String>(n)
            val shown = words.wordCountToShow
            for (i in 0 until n) {
                val w = words.getInfo(i)
                list.add(w.word)
                cands.add(TuningCandidate(w.score, w.kind, if (i < shown) i else -1, w.word.codePointCount(0, w.word.length),
                    editDistance(w.word, typed), w.word == typed))
            }
            val id = r.data.tuning.begin(r.collector.fieldClass.id, typed.codePointCount(0, typed.length), cands, typed, list)
            if (id == 0L) { latest = null; return 0 } // refused by the log ([Keep])
            r.data.tuning.noteTypedValid(id, words.typedWordValid)
            if (r.data.tuning.corrSink != null) // debug correction log: what the keyboard's own autocorrection would commit (index 1 when it will autocorrect)
                r.data.tuning.attachCorrHb(id, CorrHb(words.typedWordValid, if (words.willAutoCorrect && words.size > 1) words.getWord(1) else typed,
                    dev.vibeboard.typing.LearnedCorrections.noteFor(typed), dev.vibeboard.typing.LearnedCorrections.positionFor(typed))) // vibeboard: what a learned correction did for this word, and its position bucket
            // vibeboard: an event that carries a next-word prediction record is a result in itself: finished (nothing chosen), not dropped
            latest?.let { if (r.data.tuning.hasPred(it.id)) r.data.tuning.finish(it.id, TuningOutcome(-1, CommitKind.OTHER, false)) else r.data.tuning.discard(it.id) }
            latest = LatestEvent(id, typed, list, ms)
            return id
        } catch (_: Throwable) { return 0 } finally { Cpu.end(Cpu.Stage.TUNING_LOG, cpu0) }
    }

    private const val QUIET_ID_BASE = 1L shl 52
    private val quietIds = java.util.concurrent.atomic.AtomicLong()

    /** the tuning event of the word committed last (0: none, or not collected); read by dev.vibeboard.shadow.PrevCheck right after the commit */
    @Volatile private var lastCommitId = 0L
    @JvmStatic fun lastCommitEventId(): Long = lastCommitId

    /** Id of the tuning event of the latest suggestions for the current composing word (0 if none); the word must still be composing. */
    @JvmStatic fun currentEventId(): Long = latest?.id ?: 0L

    /** The missing-space repair commits two words for the latest word event: the debug correction log marks its entry (nothing else is stored). */
    /** a split into [words] words (boundary kinds [bounds], see dev.vibeboard.engine.decode.Hypothesis.bounds) was committed for the latest event: marked for the debug correction log only */
    @JvmStatic fun spaceSplitCommitted(words: Int, bounds: String) = safe { r -> latest?.let { if (r.data.tuning.corrSink != null) r.data.tuning.markSpaceSplit(it.id, words, bounds) } }

    /** Attaches language-model scores to candidate [candidateIndex] of an event returned by [onSuggestions] / [currentEventId]. */
    @JvmStatic fun attachLm(eventId: Long, candidateIndex: Int, firstTokenLogprob: Float?, wholeWordLogprob: Float?, tokenCount: Int?): Boolean {
        return try { rt?.data?.tuning?.attachLm(eventId, candidateIndex, firstTokenLogprob, wholeWordLogprob, tokenCount) == true } catch (_: Throwable) { false }
    }

    /** [FieldClass.id] of the field the keyboard is in; the model layer works only in class 0 (normal). Unknown (not started) reads as excluded. */
    @JvmStatic fun fieldClassId(): Int = try { rt?.collector?.fieldClass?.id ?: FieldClass.UNKNOWN.id } catch (_: Throwable) { FieldClass.UNKNOWN.id }

    /** Schema 14: how much context the model had for a request that scored the event (see [ModelCtx]). */
    @JvmStatic fun attachCtx(eventId: Long, ctx: ModelCtx): Boolean {
        return try { rt?.data?.tuning?.attachCtx(eventId, ctx) == true } catch (_: Throwable) { false }
    }

    /** Schema 14: the next-word prediction record of the event of the strip that showed predictions. */
    @JvmStatic fun attachPred(eventId: Long, pred: PredEvent): Boolean {
        return try { rt?.data?.tuning?.attachPred(eventId, pred) == true } catch (_: Throwable) { false }
    }

    /** The user tapped slot [slot] (0 left, 1 middle, 2 right) of the predictions of the latest event. */
    @JvmStatic fun tapPred(slot: Int): Boolean {
        return try { latest?.id?.let { rt?.data?.tuning?.tapPred(it, slot) } == true } catch (_: Throwable) { false }
    }

    /** Adds the duration of a stage (for example the language model call) to the tuning event [eventId]. */
    @JvmStatic fun attachStage(eventId: Long, stage: String, ms: Float): Boolean {
        return try { rt?.data?.tuning?.attachStage(eventId, stage, ms) == true } catch (_: Throwable) { false }
    }

    /** Read-only copy of the taps of the composing word [typed] (null if they do not spell it exactly, see [Collector.composingTaps]); main thread. */
    @JvmStatic fun composingTaps(typed: String): List<Tap>? = try { rt?.collector?.composingTaps(typed) } catch (_: Throwable) { null }
    /** the letter taps of a composing word typed with hyphens (Collector.composingTapsParts; section "Hyphens"); null if none or they do not fit */
    @JvmStatic fun composingTapsParts(typed: String): List<Tap>? = try { rt?.collector?.composingTapsParts(typed) } catch (_: Throwable) { null }
    /** the entries of a composing word with characters that were not taps on the letter layer (Collector.composingEntries; the key prior treats them as given characters) */
    @JvmStatic fun composingEntries(typed: String): List<Tap?>? = try { rt?.collector?.composingEntries(typed) } catch (_: Throwable) { null }

    /** Same, from any thread, with the reason when there are none ([TapsWhy]). */
    /** the token before the composing word for the join over a stray Space (see [Collector.previousForJoin]); main thread */
    /** the re-opened word was set back to its typed string (see [Collector.resumedAsTyped]) */
    @JvmStatic fun resumedAsTyped(typed: CharSequence) = safe { it.collector.resumedAsTyped(typed) }
    @JvmStatic fun previousForJoin(): Collector.PrevWord? = try { rt?.collector?.previousForJoin() } catch (_: Throwable) { null }
    @JvmStatic fun composingTapsWhy(typed: String): Pair<List<Tap>?, Int> = try { rt?.collector?.composingTapsWhy(typed) ?: (null to TapsWhy.NO_TAPS) } catch (_: Throwable) { null to TapsWhy.NO_TAPS }
    /** the Backspace taps of the composing word [typed] that may have been a missed letter (Collector.composingBksp); empty when none or not known */
    @JvmStatic fun composingBksp(typed: String): List<BkspCand> = try { rt?.collector?.composingBksp(typed) ?: emptyList() } catch (_: Throwable) { emptyList() }
    /** what the missed-letter reading said about the decision about to be committed (memory only; Collector.bkspNote) */
    @JvmStatic fun noteBksp(note: BkspNote?) { try { rt?.collector?.bkspNote = note } catch (_: Throwable) {} }

    /** Attaches the shadow decoder's numbers to an event returned by [onSuggestions]; [strings] stay in memory until the event is finished. */
    /** Schema 41: what the decision leaves in memory for a possible fix log of the word (see [FixLog]) */
    @JvmStatic fun attachFixSnap(eventId: Long, snap: FixSnap): Boolean = try { rt?.data?.tuning?.attachFixSnap(eventId, snap) == true } catch (_: Throwable) { false }

    @JvmStatic fun attachDecoder(eventId: Long, event: DecoderEvent, strings: List<String>, texts: CorrDecoderTexts? = null): Boolean {
        return try { rt?.data?.tuning?.attachDecoder(eventId, event, strings, texts) == true } catch (_: Throwable) { false }
    }

    // ---- debug correction log (see CorrLog)

    /** tests: the cipher of the correction log's file key (Robolectric has no Android Keystore); read when the log's store is first used */
    @Volatile var corrCipherForTest: BlobCipher? = null

    /** whether the correction log is recording (its switch is on); the decoder thread then passes its context words along */
    @JvmStatic fun corrLogOn(): Boolean = rt?.data?.tuning?.corrSink != null

    /** The log's file, for the viewer (null before [init]); read it on a background thread. */
    @JvmStatic fun corrLogStore(): CorrLogStore? = rt?.corrStore

    /** What the log costs per word so far in this process: mean microseconds to build an entry and to append it, and how many of each. */
    class CorrCost(val buildUs: Double, val builds: Int, val appendUs: Double, val appends: Int, val failures: Int, val keyMs: Double = 0.0)
    @JvmStatic fun corrLogCost(): CorrCost? = rt?.let { r ->
        val l = r.corrLogger
        CorrCost(if (l.builds > 0) l.buildNanos / 1e3 / l.builds else 0.0, l.builds, if (l.appends > 0) l.appendNanos / 1e3 / l.appends else 0.0, l.appends, l.appendFailures, if (l.keys > 0) l.keyNanos / 1e6 / l.keys else 0.0)
    }

    /** Runs [block] on the collection's background thread (the one that appends to the log), so that a clear or a read never races an append. */
    @JvmStatic fun corrLogTask(block: () -> Unit) { val r = rt ?: return; r.executor.execute { try { block() } catch (_: Throwable) {} } }

    /** The on-device model's whole-word log probability of decoder candidate [index] of an event. */
    @JvmStatic fun attachDecoderLm(eventId: Long, index: Int, wholeWordLogprob: Float?): Boolean {
        return try { rt?.data?.tuning?.attachDecoderLm(eventId, index, wholeWordLogprob) == true } catch (_: Throwable) { false }
    }

    /** The tuning log, for attaching language-model scores to an event returned by [onSuggestions]. */
    @JvmStatic fun tuning(): TuningLog? = rt?.data?.tuning

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        val x = a.lowercase(); val y = b.lowercase()
        if (x.length > 40 || y.length > 40) return 40
        var prev = IntArray(y.length + 1) { it }
        var cur = IntArray(y.length + 1)
        for (i in 1..x.length) {
            cur[0] = i
            for (j in 1..y.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            val t = prev; prev = cur; cur = t
        }
        return prev[y.length]
    }

    // ---- recent taps for the debug overlay

    private val recent = FloatArray(2 * RECENT)
    private var recentCount = 0
    private const val RECENT = 24

    @JvmStatic fun rememberForOverlay(x: Float, y: Float) {
        if (rt?.overlay != true) return
        recent[(recentCount % RECENT) * 2] = x; recent[(recentCount % RECENT) * 2 + 1] = y; recentCount++
    }

    /** Taps of the current word, newest last, as x/y pairs in keyboard px. */
    @JvmStatic fun recentTapPoints(): FloatArray {
        val n = minOf(recentCount, RECENT)
        val out = FloatArray(2 * n)
        for (i in 0 until n) { val k = ((recentCount - n + i) % RECENT) * 2; out[2 * i] = recent[k]; out[2 * i + 1] = recent[k + 1] }
        return out
    }

    @JvmStatic fun clearOverlayTaps() { recentCount = 0 }
}
