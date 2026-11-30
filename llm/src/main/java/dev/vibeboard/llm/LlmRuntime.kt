// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.llm

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** Preference keys of the language model layer. Defaults: shadow on once a model is imported, rerank off. */
object LlmPrefs {
    const val SHADOW = "vb_llm_shadow"
    const val RERANK = "vb_llm_rerank"
    /** next-word suggestions from the model on the strip (default on; only has an effect when a model is installed and loaded) */
    const val PREDICTIONS = "vb_llm_predictions"
    /** 0 = automatic */
    const val THREADS = "vb_llm_threads"
    /** 0 auto, 1 batched, 2 sequential, 3 flat: how candidates are decoded (see [LlmStrategy]) */
    const val STRATEGY = "vb_llm_strategy"
    /** index into [ThreadSetup.PRESETS]: pool, worker priority and cpu confinement of the compute threads */
    const val THREAD_PRESET = "vb_llm_thread_preset"
    /** advanced, on by default: the model's compute threads sleep between pieces of work instead of spinning (ThreadSetup.POLL_WAIT / POLL_SPIN) */
    const val WAIT = "vb_llm_threads_wait"
    /** the comparison model (a second model that only scores in shadow): off by default; nothing is created or loaded while it is off */
    const val COMPARE = "vb_llm_compare"
    const val DEFAULT_THREADS = 4
    /** when the idle model is unloaded: absent = automatic (never for a model file under [SMALL_MODEL_BYTES], else after 10 minutes), "10m", "1h" or "never" */
    const val IDLE_UNLOAD = "vb_llm_idle_unload"
    const val SMALL_MODEL_BYTES = 150L * 1024 * 1024
    /** advanced, off by default: the two word-mixture weights below replace the catalog's for whatever model is loaded (see [MixWeights]); nothing is stored until the user changes it */
    const val CUSTOM_MIX = "vb_custom_mix"
    /** the custom n-gram weight (a decimal number as text, 0 to 1); absent: the loaded model's catalog value */
    const val CUSTOM_MIX_NGRAM = "vb_custom_mix_ngram"
    /** the custom model weight (a decimal number as text, 0 to 1.5); absent: the loaded model's catalog value */
    const val CUSTOM_MIX_MODEL = "vb_custom_mix_model"
    /** the custom replacement margin (a decimal number as text, 0 to 3): how far another reading must lead the typed string; absent: the default in effect (CascadeRule.MIX_MARGIN) */
    const val CUSTOM_MIX_MARGIN = "vb_custom_mix_margin"

    /** the choice the idle-unload row shows for a model file of [modelBytes] bytes: "10m", "1h" or "never" (the automatic choice resolved) */
    fun idleChoice(prefs: SharedPreferences, modelBytes: Long): String = idleChoiceOf(prefs.getString(IDLE_UNLOAD, ""), modelBytes)
    /** the same from the stored text: the automatic choice (nothing stored) is "never" for a model file under [SMALL_MODEL_BYTES], else "10m" */
    fun idleChoiceOf(stored: String?, modelBytes: Long): String = when (stored) {
        "10m", "1h", "never" -> stored
        else -> if (modelBytes in 1 until SMALL_MODEL_BYTES) "never" else "10m"
    }
    fun idleMs(choice: String): Long = when (choice) { "never" -> 0L; "1h" -> 3_600_000L; else -> 600_000L }
    /** milliseconds without use before the model is unloaded; 0 = never */
    fun idleUnloadMs(prefs: SharedPreferences, modelBytes: Long): Long = idleMs(idleChoice(prefs, modelBytes))
    /** the next choice when the row is tapped: after 10 minutes, after 1 hour, never, after 10 minutes */
    fun nextIdleChoice(choice: String) = when (choice) { "10m" -> "1h"; "1h" -> "never"; else -> "10m" }

    fun shadowEnabled(prefs: SharedPreferences, modelInstalled: Boolean) = prefs.getBoolean(SHADOW, modelInstalled)
    fun rerankEnabled(prefs: SharedPreferences) = prefs.getBoolean(RERANK, false)
    fun predictionsEnabled(prefs: SharedPreferences) = prefs.getBoolean(PREDICTIONS, true)
    fun compareEnabled(prefs: SharedPreferences) = prefs.getBoolean(COMPARE, false)
    fun strategy(prefs: SharedPreferences) = prefs.getInt(STRATEGY, LlmStrategy.DEFAULT).coerceIn(0, LlmStrategy.COUNT - 1)
    fun threadPreset(prefs: SharedPreferences) = prefs.getInt(THREAD_PRESET, 0).coerceIn(0, ThreadSetup.PRESETS.size - 1)
    fun wait(prefs: SharedPreferences) = prefs.getBoolean(WAIT, true)
    /** the preset chosen, with the waiting setting applied */
    fun threadSetup(prefs: SharedPreferences): ThreadSetup = ThreadSetup.PRESETS[threadPreset(prefs)].withWait(wait(prefs))
    /** what the thread count row shows: 0 = automatic, else the number (1 to 4; an older build allowed up to 6) */
    fun threadChoice(prefs: SharedPreferences) = prefs.getInt(THREADS, 0).coerceAtLeast(0)
    /** the next choice when the row is tapped: automatic, 1, 2, 3, 4, automatic */
    fun nextThreadChoice(choice: Int) = if (choice >= 4) 0 else choice.coerceAtLeast(0) + 1
    fun threads(prefs: SharedPreferences) = prefs.getInt(THREADS, 0).let { if (it <= 0) autoThreads() else it.coerceAtMost(16) }

    /**
     * Automatic thread count: the number of fast cores (maximum frequency within 75% of the fastest one), 2 to 4.
     * More threads than that put work on the slow cores and make every step wait for them. [DEFAULT_THREADS] when
     * the frequencies cannot be read.
     */
    fun autoThreads(): Int = try {
        val max = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { cpu ->
            File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }
                ?.readText()?.trim()?.toLongOrNull()
        }
        val fastest = max.maxOrNull()
        if (max.size < 2 || fastest == null) DEFAULT_THREADS else max.count { it * 4 >= fastest * 3 }.coerceIn(2, 4)
    } catch (_: Throwable) {
        DEFAULT_THREADS
    }
}

/**
 * Process-wide engines and model stores. Nothing here costs anything while there is no model: [modelInstalled] is two
 * stat calls (cached), and the engine (with its worker thread) is only created by [get], which callers make when
 * there is a request to run. The native library is loaded by the first request that reaches the loaded model.
 * The engine unloads the model after ten idle minutes and when the service forwards [onTrimMemory].
 *
 * Two models can be installed (docs/engine-decoder.md, "Two models at once"): the live one, which decides, and the comparison model, which only scores in shadow. They live
 * in two fixed slots (directories files/llm and files/llm2, native slot 0 and 1, one engine each); which slot is live is the file files/llm-swapped (present: slot 1).
 * [swapRoles] flips the file and the roles in memory; both models stay loaded, nothing restarts. Everything not named "comparison" is about the live model.
 */
object LlmRuntime {
    class Instance(val engine: LlmEngine, val store: ModelStore)

    private val instances = arrayOfNulls<Instance>(2)   // by slot
    @Volatile private var installedCache: Boolean? = null
    @Volatile private var comparisonCache: Boolean? = null
    @Volatile private var liveSlotCache = -1

    private fun slotDir(app: Context, slot: Int) = File(app.filesDir, if (slot == 0) "llm" else "llm2")
    private fun swappedFlag(app: Context) = File(app.filesDir, "llm-swapped")
    private fun slotOnDisk(app: Context) = if (swappedFlag(app).exists()) 1 else 0
    /** the slot of the live model (the flag is read once per process, again by [refreshIfFileChanged] and [swapRoles]) */
    private fun liveSlot(app: Context): Int = liveSlotCache.takeIf { it >= 0 } ?: slotOnDisk(app).also { liveSlotCache = it }
    private fun dir(app: Context) = slotDir(app, liveSlot(app))
    private fun comparisonDir(app: Context) = slotDir(app, 1 - liveSlot(app))

    @Volatile private var staleCheckedDir: String? = null   // one directory per process in the keyboard; tests use several

    /** Told when the model changes (see [LlmEngine.ModelListener]); the glue of the app sets it once, every engine made here passes its changes on. */
    @Volatile var modelListener: LlmEngine.ModelListener? = null
    /** the same for the comparison model's engine (what it derived from its model: nothing beyond the native caches; the app counts it) */
    @Volatile var comparisonListener: LlmEngine.ModelListener? = null
    /**
     * What the device reports about memory now (ActivityManager.MemoryInfo: available memory, isLowRamDevice), for the memory rule before a load ([ModelMemory]);
     * null when the system does not answer.
     */
    fun memoryProbe(context: Context): ModelMemory.Probe? = try {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        if (am == null) null else {
            val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            ModelMemory.Probe(mi.availMem, am.isLowRamDevice, mi.totalMem)
        }
    } catch (_: Throwable) { null }

    /** the memory rule's verdict on a model file of [sizeBytes] now (the model screen warns on WARN and REFUSE; the load itself refuses on REFUSE) */
    fun memoryVerdict(context: Context, sizeBytes: Long): ModelMemory.Verdict = memoryProbe(context)?.let { ModelMemory.decide(sizeBytes, it) } ?: ModelMemory.Verdict.OK

    /**
     * Whether a model is imported, without creating the engine or the store. The first call in a process also removes
     * the partial file of an import that was interrupted by the app being killed (in the background, and only if there
     * is one); an import running in this process is never touched.
     */
    fun modelInstalled(context: Context): Boolean = installedCache ?: run {
        val d = dir(context.applicationContext)
        if (staleCheckedDir != d.path) { staleCheckedDir = d.path; ModelStore.cleanStaleInBackground(d) }
        ModelStore.looksInstalled(d).also { installedCache = it }
    }

    /** [prefs] are the keyboard's preferences (device protected storage), used for the thread count. */
    /** the battery account (the app sets it): CPU ns of the model threads per job, by [Purpose] */
    @Volatile var cpuListener: ((Int, Long) -> Unit)? = null
    /** the battery account, per model call: (purpose, wall ns, CPU ns of the model threads, threads in effect, poll level in effect) */
    @Volatile var callListener: ((Int, Long, Long, Int, Int) -> Unit)? = null
    /** the same two for the comparison model's engine (its own threads: [ThreadCpu.NAME2]) */
    @Volatile var comparisonCpuListener: ((Int, Long) -> Unit)? = null
    @Volatile var comparisonCallListener: ((Int, Long, Long, Int, Int) -> Unit)? = null
    /** engine events (loads, unloads and why) of the comparison model */
    @Volatile var comparisonEvents: LlmEngine.EngineListener? = null

    fun get(context: Context, prefs: SharedPreferences? = null): Instance {
        val app = context.applicationContext
        val s = liveSlot(app)
        return instances[s] ?: synchronized(this) { instances[s] ?: create(app, prefs, s).also { instances[s] = it; wire(app) } }
    }

    /** the app version, for the unfinished-load count (a count written by another version does not count) */
    private fun appVersion(app: Context): String = try {
        val pi = app.packageManager.getPackageInfo(app.packageName, 0)
        pi.versionName + "/" + (if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong())
    } catch (_: Throwable) { "" }

    private fun create(app: Context, prefs: SharedPreferences?, slot: Int): Instance {
        val store = ModelStore(slotDir(app, slot))
        val p = prefs ?: app.getSharedPreferences(app.packageName + "_preferences", Context.MODE_PRIVATE)
        idlePrefs = p
        ModelSpeed.attach(PrefsSwitchStore(p))   // the speed check after the import (docs/models.md): its counts live in the preferences
        val engine = LlmEngine(
            NativeBackend(slot),
            app.applicationInfo.nativeLibraryDir ?: "",
            LlmEngine.Settings(threads = LlmPrefs.threads(p), strategy = LlmPrefs.strategy(p), thread = LlmPrefs.threadSetup(p), appVersion = appVersion(app), memoryProbe = { memoryProbe(app) }),
            threadName = if (slot == 0) ThreadCpu.NAME else ThreadCpu.NAME2,
        )
        val live = slot == liveSlot(app)
        bindRole(engine, live)
        if (live) {
            seenFingerprint = ModelStore.fingerprint(slotDir(app, slot))
            applyModel(engine, store.installed(), true)
        } else applyModel(engine, store.installed(), false)
        return Instance(engine, store)
    }

    /** the listeners and the peer link follow the roles: the live engine reports to the keyboard, the comparison engine to the comparison account */
    private fun wire(app: Context) {
        val ls = liveSlot(app)
        val live = instances[ls]?.engine; val cmp = instances[1 - ls]?.engine
        if (live != null) { bindRole(live, true); live.peer = cmp }
        if (cmp != null) { bindRole(cmp, false); cmp.peer = null }
    }

    private fun bindRole(e: LlmEngine, live: Boolean) {
        // the comparison model computes at the lowest priority, the live one with the user's preset (the roles swap, so this follows the role, not the slot)
        if (!live) e.setThreadSetup(ThreadSetup.forComparison()) else idlePrefs?.let { e.setThreadSetup(LlmPrefs.threadSetup(it)) }
        if (live) {
            e.modelListener = LlmEngine.ModelListener { g -> modelListener?.onModelChanged(g) }
            e.cpuListener = { purpose, nanos -> cpuListener?.invoke(purpose, nanos) }
            e.callListener = { purpose, wall, cpu, threads, poll -> callListener?.invoke(purpose, wall, cpu, threads, poll) }
            e.eventListener = null   // the glue sets the live engine's listener at each use
        } else {
            e.modelListener = LlmEngine.ModelListener { g -> comparisonListener?.onModelChanged(g) }
            e.cpuListener = { purpose, nanos -> comparisonCpuListener?.invoke(purpose, nanos) }
            e.callListener = { purpose, wall, cpu, threads, poll -> comparisonCallListener?.invoke(purpose, wall, cpu, threads, poll) }
            e.eventListener = LlmEngine.EngineListener { kind, ms -> comparisonEvents?.onEngineEvent(kind, ms) }
        }
    }

    /** a short stable marker of the installed model for the export (numbers only): the first 8 hex digits of its SHA-256 as a number, 0 for none */
    @Volatile @JvmStatic var modelMarker: Long = 0L
        private set
    @JvmStatic fun markerOf(sha256: String?): Long = sha256?.take(8)?.toLongOrNull(16) ?: 0L

    /** the comparison model's marker and catalog entry (its own weights: what its rule uses), 0 / the first model's entry when none is installed */
    @Volatile @JvmStatic var comparisonMarker: Long = 0L
        private set
    @Volatile @JvmStatic var comparisonProfile: ModelProfile = ModelProfiles.LFM_350M
        private set

    /** the profile first (the rule reads it at once), then the engine: a model of another identity at the same path is a different model to it */
    private fun applyModel(engine: LlmEngine, m: InstalledModel?, live: Boolean) {
        if (live) {
            modelMarker = markerOf(m?.sha256)
            ModelProfiles.active = m?.profile ?: ModelProfiles.LFM_350M
            ModelProfiles.activeIdentity = modelMarker
        } else {
            comparisonMarker = markerOf(m?.sha256)
            comparisonProfile = m?.profile ?: ModelProfiles.LFM_350M
        }
        engine.setModel(m?.file?.path, m?.verified == true, m?.identity, m?.profile?.priming)
        idlePrefs?.let { engine.setIdleUnload(LlmPrefs.idleUnloadMs(it, m?.file?.length() ?: 0L)) }   // the idle unload setting (a small model stays loaded by default; the comparison model obeys it too)
    }

    @Volatile private var idlePrefs: SharedPreferences? = null
    @Volatile private var seenFingerprint: String? = null
    @Volatile private var seenComparisonFingerprint: String? = null

    /**
     * For a place that runs often (the start of a field): two to four stat calls tell whether the model files changed since this process last looked,
     * which they do when another process (the settings) imported or deleted a model, or swapped the two. If so, [modelChanged] runs.
     */
    fun refreshIfFileChanged(context: Context) {
        val app = context.applicationContext
        if (liveSlotCache >= 0 && slotOnDisk(app) != liveSlotCache) { applyRoles(app, slotOnDisk(app)); return }
        val fp = ModelStore.fingerprint(dir(app))
        val before = seenFingerprint
        if (fp != before) {
            seenFingerprint = fp
            if (before != null) modelChanged(context)
        }
        val cfp = ModelStore.fingerprint(comparisonDir(app))
        val cb = seenComparisonFingerprint
        if (cfp != cb) {
            seenComparisonFingerprint = cfp
            if (cb != null) comparisonChanged(context)
        }
    }

    /**
     * Forward ComponentCallbacks2.onTrimMemory of the input method service: drops the model when the system is short
     * of memory. Not for TRIM_MEMORY_UI_HIDDEN and the like: the keyboard is hidden all the time.
     */
    fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) for (i in instances) i?.engine?.onTrimMemory()
    }

    fun onLowMemory() { for (i in instances) i?.engine?.onTrimMemory() }

    /** The service is being destroyed: unloads the models and stops the workers; the next [get] creates new engines. */
    /** [shutdown] without waiting for the workers: for the main thread (LatinIME.onDestroy), where a join of up to a second per engine risked an ANR */
    fun shutdownNoWait() = shutdown(0)

    fun shutdown(waitMs: Long = 1000) {
        val gone = synchronized(this) { instances.toList().also { instances.fill(null) } }
        for (i in gone) i?.engine?.shutdown(waitMs)
    }

    /** The store for imports from screens that do not need the engine (the setup wizard): no engine, no thread. */
    fun storeFor(context: Context): ModelStore = instances[liveSlot(context.applicationContext)]?.store ?: ModelStore(dir(context.applicationContext))

    /** The imported model (read from its small info file), or null; creates nothing. */
    fun installedModel(context: Context): InstalledModel? = ModelStore.installedIn(dir(context.applicationContext))

    /** Call after importing or deleting a model. */
    fun modelChanged(context: Context) {
        installedCache = null
        val app = context.applicationContext
        val d = dir(app)
        seenFingerprint = ModelStore.fingerprint(d)
        val i = instances[liveSlot(app)]
        if (i == null) {   // no engine yet: it will see the new model when it is created; the rule's weights are the new model's from now on
            val inst = ModelStore.installedIn(d)
            ModelProfiles.active = inst?.profile ?: ModelProfiles.LFM_350M
            ModelProfiles.activeIdentity = markerOf(inst?.sha256)
            modelMarker = ModelProfiles.activeIdentity
            return
        }
        applyModel(i.engine, i.store.installed(), true)
    }

    // ---- the comparison model ----

    /** a model is imported in the comparison slot (two stat calls, cached) */
    fun comparisonInstalled(context: Context): Boolean = comparisonCache ?: ModelStore.looksInstalled(comparisonDir(context.applicationContext)).also { comparisonCache = it }

    /** the comparison model (read from its small info file), or null; creates nothing */
    fun comparisonModel(context: Context): InstalledModel? = ModelStore.installedIn(comparisonDir(context.applicationContext))

    /** the store for imports into the comparison slot */
    fun comparisonStoreFor(context: Context): ModelStore = instances[1 - liveSlot(context.applicationContext)]?.store ?: ModelStore(comparisonDir(context.applicationContext))

    /**
     * The comparison model's engine, created on the first call (its worker thread starts then; the model is loaded by a request that wakes it, not here), or null
     * when no comparison model is installed. Callers check the switch first ([LlmPrefs.compareEnabled]): nothing is created while it is off.
     */
    fun comparisonEngine(context: Context, prefs: SharedPreferences? = null): LlmEngine? {
        val app = context.applicationContext
        if (!comparisonInstalled(app)) return null
        val s = 1 - liveSlot(app)
        instances[s]?.let { return it.engine }
        return synchronized(this) { (instances[s] ?: create(app, prefs, s).also { instances[s] = it; wire(app) }).engine }
    }

    /** the comparison engine if it exists already (no thread is started) */
    fun comparisonEngineIfCreated(): LlmEngine? = instances[1 - liveSlotCache.coerceAtLeast(0)]?.engine

    /**
     * The switch of the comparison model changed ([LlmPrefs.COMPARE], from the settings screen): switching it off unloads the comparison model at once (nothing of it stays in memory while it is off);
     * switching it on needs nothing here (the first request or the next field start loads it).
     */
    fun comparisonSwitched(on: Boolean) { if (!on) instances[1 - liveSlotCache.coerceAtLeast(0)]?.engine?.unloadNow("comparison_off") }

    /** The idle-unload row changed (the Language model screen sets the live engine itself): the comparison model, if its engine exists, follows the same setting by its own file size. */
    fun idleSettingChanged(context: Context, prefs: SharedPreferences) {
        val app = context.applicationContext
        val e = instances[1 - liveSlot(app)]?.engine ?: return
        e.setIdleUnload(LlmPrefs.idleUnloadMs(prefs, comparisonModel(app)?.file?.length() ?: 0L))
    }

    /** Call after importing or deleting a model in the comparison slot. */
    fun comparisonChanged(context: Context) {
        comparisonCache = null
        val app = context.applicationContext
        val d = comparisonDir(app)
        seenComparisonFingerprint = ModelStore.fingerprint(d)
        val i = instances[1 - liveSlot(app)]
        if (i == null) { val inst = ModelStore.installedIn(d); comparisonProfile = inst?.profile ?: ModelProfiles.LFM_350M; comparisonMarker = markerOf(inst?.sha256); return }
        applyModel(i.engine, i.store.installed(), false)
    }

    /**
     * The comparison model becomes the live one and the live one the comparison model, both staying loaded: no restart. False when no comparison model is installed.
     * The flag file is flipped first (another process of the app follows it in [refreshIfFileChanged]), then the roles in this process ([applyRoles]).
     */
    fun swapRoles(context: Context): Boolean {
        val app = context.applicationContext
        synchronized(this) {
            if (!comparisonInstalled(app)) return false
            val now = liveSlot(app)
            val flag = swappedFlag(app)
            val ok = if (now == 0) (flag.exists() || flag.createNewFile()) else (!flag.exists() || flag.delete())
            if (!ok) return false
            applyRoles(app, 1 - now)
            return true
        }
    }

    /** the roles in this process: [newLive] is the slot of the live model now */
    private fun applyRoles(app: Context, newLive: Int) = synchronized(this) {
        if (liveSlotCache == newLive) return@synchronized
        liveSlotCache = newLive
        installedCache = null; comparisonCache = null
        val live = ModelStore.installedIn(slotDir(app, newLive)); val cmp = ModelStore.installedIn(slotDir(app, 1 - newLive))
        modelMarker = markerOf(live?.sha256)
        ModelProfiles.active = live?.profile ?: ModelProfiles.LFM_350M
        ModelProfiles.activeIdentity = modelMarker
        comparisonMarker = markerOf(cmp?.sha256)
        comparisonProfile = cmp?.profile ?: ModelProfiles.LFM_350M
        seenFingerprint = ModelStore.fingerprint(slotDir(app, newLive)); seenComparisonFingerprint = ModelStore.fingerprint(slotDir(app, 1 - newLive))
        wire(app)
        // idle unload follows the model of each role (its size); everything derived from the old live model is dropped as for an import
        idlePrefs?.let { p ->
            instances[newLive]?.engine?.setIdleUnload(LlmPrefs.idleUnloadMs(p, live?.file?.length() ?: 0L))
            instances[1 - newLive]?.engine?.setIdleUnload(LlmPrefs.idleUnloadMs(p, cmp?.file?.length() ?: 0L))
        }
        if (idlePrefs?.let { LlmPrefs.compareEnabled(it) } != true) instances[1 - newLive]?.engine?.unloadNow("comparison_off")   // the old live model is the comparison model now: not loaded while the switch is off
        try { modelListener?.onModelChanged(instances[newLive]?.engine?.generation ?: 0) } catch (_: Throwable) {}
    }
}
