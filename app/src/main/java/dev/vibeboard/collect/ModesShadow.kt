// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.engine.ContextWeight
import dev.vibeboard.engine.KeyPriors
import dev.vibeboard.engine.OffsetTable
import dev.vibeboard.engine.decode.PriorRule
import dev.vibeboard.engine.decode.TapField
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.learn.GammaTap
import java.util.concurrent.ArrayBlockingQueue

/**
 * "Compare key-target modes" (a measurement switch, off by default; docs/engine-decoder.md "Comparing the key-target modes on every tap"): every labeled
 * tap that had a context prior is decided again, in the background, by each candidate configuration of the key decision (Protected, Balanced with its
 * context lead capped at 5 and at 6 nats, Free; each with the single Gaussian and with the touch term with a tail), from the touch's own prior snapshot,
 * and counters (numbers only, behind [Keep] like every labeled tap) record how the configurations differ from the one in effect and which of them the
 * final text (the label) agreed with.
 *
 * Context weights: the configuration in effect replays the live decision exactly (its own function, its own weight). Each other one uses the user's own
 * weight when one is set, else the weight its own learner in shadow has learned once that is ready, else what the mode and touch term would use if they
 * were in effect (the live learner's value for them, else the default). The shadow learners (one [GammaEstimator] per configuration, the live learner's
 * estimator) learn from every evaluated tap with that configuration's own touch terms and limits, never act on a real tap, are kept in memory only and
 * start, once per process, from the tap sample ([LearnerSeed.rowTaps]); "Erase collected data" clears them. A learner fed with labels from taps another
 * configuration decided was checked in the public simulation (docs): its estimate moved by at most 0.04 against one fed with the true aims.
 *
 * Counters `modes.ACT.WHAT[.plain]`, ACT the configuration in effect ([CONFIGS] ids): `taps` (taps evaluated: every configuration evaluates each),
 * `replay_differs` (the replay of the configuration in effect gave another key than the touch did: a posture or weight that changed between the touch and
 * the label), then per configuration CFG `CFG.differs` (its key is not the one the configuration in effect gives), `CFG.cfg_right` / `CFG.act_right` (of
 * those, the label is its key / the other's), `CFG.center_lost` (the tap lies in the central half of its printed key, the label is that key, and CFG gives
 * another key: the worst error), `CFG.learned` (taps CFG decided with its shadow learner's weight), and per pair A~B of [PAIRS] `pair.A~B.differs`,
 * `.a_right`, `.b_right`. `.plain`: the same for words kept as typed, whose labels are the key the configuration in effect gave unless the user fixed it
 * (they lean toward it). Also `modes.dropped` (the queue was full), `modes.failed`, `modes.seeded` (sample taps the learners started from).
 *
 * The main thread only copies the tap's numbers and its snapshot into a bounded queue ([QUEUE]; a tap that finds it full is dropped and counted); one
 * low-priority thread builds the configurations' functions, decides and learns. With the switch off nothing is queued and no thread exists.
 */
object ModesShadow {
    const val PREF = "vb_compare_modes"
    const val DEFAULT = false
    /** the switch (read at the start of a field and when the settings change it) */
    @Volatile @JvmField var on = DEFAULT
    const val PREFIX = "modes."
    /** taps waiting at most; more are dropped (counted) */
    const val QUEUE = 64
    /** the central part of a key for center_lost: the central half of the printed cell's width and height (0.25 key from the center) */
    const val CENTRAL = 0.5

    /** one candidate configuration: a mode, a touch term and, for Balanced, the cap on the context lead (NaN: the mode's own) */
    class Config(val id: String, val mode: TapMode, val tail: Boolean, val cap: Double = Double.NaN) {
        /** the cap on the context lead this configuration uses (nats; infinite: none) */
        val capNats: Double get() = if (cap.isNaN()) TapFieldParams.of(mode, 0.5, tail)!!.capNats else cap
        /**
         * Its parameters now: the user's own weight if set; else [learned] (its shadow learner's value) if given; else the mode and touch term's parameters as
         * if they were in effect (the live learner's value, else the default); with [cap].
         */
        fun params(learned: Double? = null): TapFieldParams {
            val p = if (learned != null && ContextWeight.custom() == null) KeyPriors.withSwitches(TapFieldParams.of(mode, learned, tail)!!, mode) else KeyPriors.fieldParams(mode, tail)
            return if (cap.isNaN()) p else p.withCap(cap)
        }
        /** whether this is the configuration in effect */
        fun inEffect(): Boolean = mode == KeyPriors.mode && tail == KeyPriors.touchTail && (cap.isNaN() || cap == KeyPriors.fieldParams(mode, tail).capNats)
    }

    val CONFIGS: List<Config> = listOf(
        Config("protected_gauss", TapMode.PROTECTED, false), Config("protected_tail", TapMode.PROTECTED, true),
        Config("balanced5_gauss", TapMode.BALANCED, false, 5.0), Config("balanced5_tail", TapMode.BALANCED, true, 5.0),
        Config("balanced6_gauss", TapMode.BALANCED, false, 6.0), Config("balanced6_tail", TapMode.BALANCED, true, 6.0),
        Config("free_gauss", TapMode.FREE, false), Config("free_tail", TapMode.FREE, true))

    /** the pairs compared head to head: the configuration new installs get against the one the owner of the data used; the two caps; the tail in each mode */
    val PAIRS: List<Pair<String, String>> = listOf(
        "balanced5_tail" to "free_gauss", "balanced6_tail" to "free_gauss",
        "balanced5_gauss" to "balanced6_gauss", "balanced5_tail" to "balanced6_tail",
        "protected_tail" to "protected_gauss", "balanced5_tail" to "balanced5_gauss", "balanced6_tail" to "balanced6_gauss", "free_tail" to "free_gauss")
    private val pairIdx: List<IntArray> = PAIRS.map { (a, b) -> intArrayOf(CONFIGS.indexOfFirst { it.id == a }, CONFIGS.indexOfFirst { it.id == b }) }

    /** the index in [CONFIGS] of the configuration in effect, -1 if none matches (Off, the old rule, a cap of Balanced other than 5 and 6) */
    @JvmStatic fun acting(): Int = if (!KeyPriors.enabled || KeyPriors.mode == TapMode.OFF || KeyPriors.oldRule) -1 else CONFIGS.indexOfFirst { it.inEffect() }

    /** a labeled tap as the background thread needs it (copied on the main thread); [seed]: the tap sample to start the learners from (the first tap only) */
    class Job(val snap: KeyPriors.Snapshot, val table: OffsetTable?, val x: Double, val y: Double, val printed: Int, val target: Int, val plain: Boolean,
              val given: Int, val acting: Int, val actingParams: TapFieldParams, val week: Int, val store: StatsStore, val epoch: Int,
              val tier: Int = 0, val seed: Seed? = null,
              /** the touch was decided with the reduced context weight of "Trust taps more in acronyms" (Tap.acroInfo bit 4): every configuration is replayed with its weight reduced the same way */
              val acro: Boolean = false)
    /** the tap sample's rows of one profile, copied on the main thread under the store's lock */
    class Seed(val rows: List<TapSample>, val geometry: KeyGeometry, val pitch: Double, val profile: Int)

    /** what the configurations decided for one tap: [keys] per configuration (index of [CONFIGS]); [learned]: decided with the shadow learner's weight; [taps]: the label against its competitor under each */
    class Result(val keys: IntArray, val central: Boolean, val learned: BooleanArray = BooleanArray(keys.size), val taps: Array<GammaTap?> = arrayOfNulls(keys.size))

    private val queue = ArrayBlockingQueue<Job>(QUEUE)
    @Volatile private var epoch = 0
    private var worker: Thread? = null
    /** tests: evaluate on the calling thread */
    @Volatile @JvmField var inlineForTest = false

    // ---- the shadow learners (memory only; the worker thread writes, the export reads: guarded by [learners])
    private val learners = Array(CONFIGS.size) { GammaEstimator(KeyPriors.defaultGamma(CONFIGS[it].mode, CONFIGS[it].tail), CONFIGS[it].capNats) }
    /** each learner's value while it may be used (NaN: not ready), read without the lock */
    private val learnedNow = DoubleArray(CONFIGS.size) { Double.NaN }
    @Volatile private var seedTaken = false
    @Volatile private var seededTaps = 0L

    /** the shadow learner's value of configuration [i] while it may be used, else null */
    @JvmStatic fun learned(i: Int): Double? = learnedNow[i].takeIf { !it.isNaN() }

    /**
     * Main thread, from [StatsStore.addLabel] (the store's lock held): queues the tap if the switch is on and the tap had a usable prior snapshot. [tier]: 0 a
     * word kept as typed (plain), 1 autocorrected, 2 picked or corrected (the live learner's tiers).
     */
    @JvmStatic fun observe(t: Tap, target: Int, plain: Boolean, store: StatsStore, week: Int, tier: Int = if (plain) 0 else 2) {
        if (!on || t.fromFunction) return
        try {
            val s = t.priorSnap as? KeyPriors.Snapshot ?: return
            if (t.priorState != KeyPriors.READY_SAME && t.priorState != KeyPriors.READY_CHANGED) return
            val a = acting()
            if (a < 0) return
            val x = Math.floor(t.x.toDouble()); val y = Math.floor(t.y.toDouble())
            val pc = if (t.stockCode != Tap.NO_CODE) t.stockCode else s.geometry.printedKey(x, y).code
            // the posture's centers the decision uses now (null: the pooled ones of the snapshot), read here as the snapshot's own function reads them
            val table = VbPosture.decidingTable(s.signature, s.offsets)
            var seed: Seed? = null
            if (!seedTaken && t.pitch > 0) { seedTaken = true; if (store.sample.isNotEmpty()) seed = Seed(ArrayList(store.sample), t.geometry, t.pitch.toDouble(), store.profileId(t.geometry)) }
            val j = Job(s, table, x, y, pc, target, plain, t.code, a, KeyPriors.fieldParams(KeyPriors.mode, KeyPriors.touchTail, (t.acroInfo and 4) != 0), week, store, epoch, tier, seed, (t.acroInfo and 4) != 0)
            if (inlineForTest) { process(listOf(j)); return }
            if (!queue.offer(j)) { store.count(week, PREFIX + "dropped"); if (seed != null) seedTaken = false; return }
            startWorker()
        } catch (_: Throwable) {}
    }

    @Synchronized private fun startWorker() {
        if (worker != null) return
        worker = Thread({ loop() }, "vb-modes").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private fun loop() {
        val batch = ArrayList<Job>(QUEUE)
        while (true) {
            try {
                batch.clear()
                batch.add(queue.take())
                queue.drainTo(batch, 15)
                process(batch)
            } catch (_: InterruptedException) { return } catch (_: Throwable) {}
        }
    }

    /** "Erase collected data" (and "Reset learned weights"): what waits is dropped, what is being evaluated is not counted, and the shadow learners start over */
    @JvmStatic fun forget() {
        epoch++; queue.clear()
        synchronized(learners) { for (l in learners) l.clear(); learnedNow.fill(Double.NaN); seededTaps = 0 }
        seedTaken = false
    }

    /** evaluates [jobs], feeds the shadow learners and adds the counts to their store at once */
    private fun process(jobs: List<Job>) {
        val counts = HashMap<Pair<StatsStore, Pair<Int, String>>, Long>()
        val t0 = System.nanoTime(); var n = 0
        val e0 = epoch
        for (j in jobs) {
            if (j.epoch != e0) continue
            fun c(w: String, by: Long = 1) { val k = j.store to (j.week to w); counts[k] = (counts[k] ?: 0L) + by }
            j.seed?.let { sd -> try { c(PREFIX + "seeded", seedFrom(j, sd)) } catch (_: Throwable) {} }
            val r = try { evaluate(j) } catch (_: Throwable) { null }
            if (r == null) { c(PREFIX + "failed"); continue }
            n++
            tally(j, r) { w -> c(w); if (j.plain) c("$w.plain") }
            learn(r.taps, j.tier)
        }
        if (n > 0) Timing.record("modes_shadow", (System.nanoTime() - t0) / 1e6f, n)
        if (epoch != e0) return
        for ((k, v) in counts) { val (store, wn) = k; store.count(wn.first, wn.second, v) }
    }

    private fun learn(taps: Array<GammaTap?>, tier: Int) = synchronized(learners) {
        for (i in taps.indices) { val t = taps[i] ?: continue; learners[i].observe(t, tier, Double.NaN) }
        for (i in learners.indices) learnedNow[i] = learners[i].inEffect() ?: Double.NaN
    }

    /** starts the shadow learners from the tap sample's rows of the job's layout, each with its own configuration's touch terms and limits; returns the taps learned */
    private fun seedFrom(j: Job, sd: Seed): Long {
        val s = j.snap
        val fields = CONFIGS.indices.associateWith { KeyPriors.buildFieldWith(s.geometry, s.touch, j.table ?: s.offsets, s.prior, CONFIGS[it].params()) }
        val taps = LearnerSeed.rowTaps(sd.rows, sd.geometry, sd.pitch, sd.profile, s, fields)
        var n = 0L
        synchronized(learners) {
            for ((i, list) in taps) for ((t, tier) in list) { learners[i].observe(t, tier, Double.NaN); n++ }
            for (i in learners.indices) learnedNow[i] = learners[i].inEffect() ?: Double.NaN
            seededTaps += n
        }
        return n
    }

    /** the counters of one evaluated tap ([PREFIX]ACT.WHAT, without the .plain copies) */
    fun tally(j: Job, r: Result, c: (String) -> Unit) {
        val k = r.keys
        val a = j.acting; val ka = k[a]; val t = j.target
        val pre = PREFIX + CONFIGS[a].id + "."
        c(pre + "taps")
        if (ka != j.given) c(pre + "replay_differs")
        for (i in CONFIGS.indices) {
            val id = pre + CONFIGS[i].id
            if (k[i] != ka) {
                c("$id.differs")
                if (k[i] == t) c("$id.cfg_right") else if (ka == t) c("$id.act_right")
            }
            if (r.central && t == j.printed && k[i] != j.printed) c("$id.center_lost")
            if (r.learned[i]) c("$id.learned")
        }
        for ((p, ix) in PAIRS.zip(pairIdx)) {
            val kA = k[ix[0]]; val kB = k[ix[1]]
            if (kA == kB) continue
            val id = pre + "pair." + p.first + "~" + p.second
            c("$id.differs")
            if (kA == t) c("$id.a_right") else if (kB == t) c("$id.b_right")
        }
    }

    /**
     * The key each configuration gives the tap of [j] (any thread). The configuration in effect replays the decision with the function the touch used
     * (the snapshot's own, built when the prior was computed); each other one is built from the same snapshot (prior, touch model, centers) with its own
     * parameters. Also the label against its competitor under each (the shadow learners' input). Null when the label is not a candidate of the decision.
     */
    fun evaluate(j: Job): Result? {
        val s = j.snap
        val ca = CONFIGS[j.acting]
        val offsets = j.table ?: s.offsets
        val n = CONFIGS.size
        val keys = IntArray(n); val learnedUsed = BooleanArray(n); val taps = arrayOfNulls<GammaTap>(n)
        for (i in CONFIGS.indices) {
            val f = if (i == j.acting) (if (j.table == null && !j.acro) s.builtField(ca.mode, ca.tail) else null) ?: KeyPriors.buildFieldWith(s.geometry, s.touch, offsets, s.prior, j.actingParams)
                else {
                    val lg = learned(i)
                    learnedUsed[i] = lg != null && ContextWeight.custom() == null
                    KeyPriors.buildFieldWith(s.geometry, s.touch, offsets, s.prior, CONFIGS[i].params(lg).let { if (j.acro) KeyPriors.acroScaled(it) else it })
                }
            if (i == 0 && !f.isCandidate(j.target)) return null
            keys[i] = f.decide(j.x, j.y, j.printed)
            taps[i] = TapTerms.gammaTapOf(f, j.x, j.y, j.printed, j.target)
        }
        val pk = s.geometry.byCode[j.printed]
        val central = pk != null && PriorRule.inCore(j.x, j.y, pk, s.geometry.pitch, CENTRAL)
        return Result(keys, central, learnedUsed, taps)
    }

    private fun f3(v: Double) = String.format(java.util.Locale.ROOT, "%.3f", v)

    /** export header fields (schema 47): the switch, the configurations in order, the one in effect, the weight and cap each would use now, its shadow learner */
    @JvmStatic fun exportMeta(out: MutableMap<String, String>) {
        out["compare_modes"] = if (on) "1" else "0"
        out["compare_modes_configs"] = CONFIGS.joinToString(",") { it.id }
        val a = acting()
        out["compare_modes_acting"] = if (a < 0) "none" else CONFIGS[a].id
        out["compare_modes_gamma"] = CONFIGS.indices.joinToString(",") { i -> f3(if (i == a) KeyPriors.fieldParams(KeyPriors.mode).gamma else CONFIGS[i].params(learned(i)).gamma) }
        out["compare_modes_cap"] = CONFIGS.joinToString(",") { String.format(java.util.Locale.ROOT, "%.1f", it.capNats) }
        out["compare_modes_learn_fields"] = "estimate,lo,hi,n_eff,ready,in_use,taps"
        out["compare_modes_learn"] = synchronized(learners) {
            learners.joinToString(";") { g -> val e = g.estimate; listOf(f3(e.value), f3(e.lo), f3(e.hi), String.format(java.util.Locale.ROOT, "%.0f", e.nEff), if (e.ready) "1" else "0",
                if (g.inEffect() != null) "1" else "0", g.taps.toString()).joinToString(",") }
        }
        out["compare_modes_seeded"] = seededTaps.toString()
    }

    /** tests */
    @JvmStatic fun resetForTest() { on = DEFAULT; inlineForTest = false; forget() }
}
