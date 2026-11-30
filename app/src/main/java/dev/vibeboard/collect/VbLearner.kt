// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.content.Context
import android.os.SystemClock
import dev.vibeboard.engine.learn.Alt
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.learn.GammaTap
import dev.vibeboard.engine.learn.SwipeAlt
import dev.vibeboard.engine.learn.SwipeLearner
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.learn.WordLearner
import dev.vibeboard.engine.learn.WordWeights
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * What the learner of the decision weights keeps (docs/engine-decoder.md, section "Learned decision weights"): numbers only, never a word. Per language
 * model (at most [MAX_MODELS], keyed by a number derived from the model's profile, the least recently used dropped first) the defaults it started from
 * and [WordLearner.STORED] numbers; for the key targets' context weight, per mode (Free, Protected), [GammaEstimator.STORED] numbers and the key-decision
 * version they were gathered under (docs/engine-decoder.md, "Learning the context weight").
 */
class LearnerModel : StorePayload {
    private val words = LinkedHashMap<Int, WordLearner>(8, 0.75f, true)
    /** the swipe ranking's weights: per model (0: without a model) */
    private val swipes = LinkedHashMap<Int, SwipeLearner>(8, 0.75f, true)
    val gammaFree = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA)
    // Balanced: the margin under its cap on the context lead; its own statistics (a copy written before Balanced existed has none: it starts empty)
    val gammaBalanced = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA, dev.vibeboard.engine.decode.TapFieldParams.BALANCED_CAP)
    val gammaProtected = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA, dev.vibeboard.engine.KeyPriors.CAP_NATS)
    // the touch term with the tail (dev.vibeboard.engine.KeyPriors.touchTail): its own statistics per mode, learned whichever term is in effect (shadow for the other),
    // centered on its own default (docs/engine-decoder.md "A touch term with a tail")
    val tailFree = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA_TAIL_FREE)
    val tailBalanced = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA_TAIL_BALANCED, dev.vibeboard.engine.decode.TapFieldParams.BALANCED_CAP)
    val tailProtected = GammaEstimator(dev.vibeboard.engine.KeyPriors.GAMMA_TAIL_PROTECTED, dev.vibeboard.engine.KeyPriors.CAP_NATS)
    fun gamma(m: TapMode): GammaEstimator? = gamma(m, false)
    fun gamma(m: TapMode, tail: Boolean): GammaEstimator? = if (tail) when (m) { TapMode.FREE -> tailFree; TapMode.BALANCED -> tailBalanced; TapMode.PROTECTED -> tailProtected; TapMode.OFF -> null }
        else when (m) { TapMode.FREE -> gammaFree; TapMode.BALANCED -> gammaBalanced; TapMode.PROTECTED -> gammaProtected; TapMode.OFF -> null }
    /** every block with its mode and touch term (the stored order) */
    private fun blocks(): List<Triple<TapMode, Boolean, GammaEstimator>> = listOf(Triple(TapMode.FREE, false, gammaFree), Triple(TapMode.PROTECTED, false, gammaProtected),
        Triple(TapMode.BALANCED, false, gammaBalanced), Triple(TapMode.FREE, true, tailFree), Triple(TapMode.PROTECTED, true, tailProtected), Triple(TapMode.BALANCED, true, tailBalanced))
    /** the learned value each mode may use now (null: the default), read without the lock by the key decision */
    @Volatile var effectFree: Double? = null; private set
    @Volatile var effectProtected: Double? = null; private set
    @Volatile var effectBalanced: Double? = null; private set
    @Volatile var effectTailFree: Double? = null; private set
    @Volatile var effectTailProtected: Double? = null; private set
    @Volatile var effectTailBalanced: Double? = null; private set
    @Synchronized fun publish() {
        effectFree = gammaFree.inEffect(); effectProtected = gammaProtected.inEffect(); effectBalanced = gammaBalanced.inEffect()
        effectTailFree = tailFree.inEffect(); effectTailProtected = tailProtected.inEffect(); effectTailBalanced = tailBalanced.inEffect()
    }
    @Volatile private var changes = 0L

    override fun changeCount() = changes
    @Synchronized override fun clear() { words.clear(); swipes.clear(); for (b in blocks()) b.third.clear(); publish(); changes++ }
    @Synchronized fun touched() { changes++ }

    /**
     * The learner of the model [key] (its file's identity, see [VbLearner.keyOf]) with defaults [w0], gathered under the decision rule version [rule] (made if
     * [create]). Statistics of a rule version whose word features differ ([VbLearner.sameWordBasis]), or of the same model with other defaults, are not used:
     * with [create] they are replaced by an empty learner (counted in [wordResets]), without it there is none. The key decision's version does not matter
     * here: the word learner's features (the decoder's touch and language-model terms of each reading against the typed string) do not depend on it.
     */
    @Synchronized fun word(key: Int, w0: WordWeights, create: Boolean, rule: Int = VbLearner.ruleVersion(), keyV: Int = VbLearner.keyVersion()): WordLearner? {
        words[key]?.let {
            if (it.w0 == w0 && VbLearner.sameWordBasis(it.ruleVersion, rule)) return it
            if (!create) return null
            words.remove(key); wordResets++
        }
        if (!create) return null
        val l = WordLearner(w0).also { it.ruleVersion = rule; it.keyVersion = keyV }
        words[key] = l
        while (words.size > MAX_MODELS) words.remove(words.keys.first())
        return l
    }

    /** The swipe learner of the model [key] (0: none) with defaults [w0] (made if [create]; one of other defaults is replaced then, and not used otherwise). */
    @Synchronized fun swipe(key: Int, w0: DoubleArray, create: Boolean): SwipeLearner? {
        swipes[key]?.let { if (it.w0.contentEquals(w0)) return it; if (!create) return null }
        if (!create) return null
        return SwipeLearner(w0).also { swipes[key] = it; while (swipes.size > MAX_MODELS + 1) swipes.remove(swipes.keys.first()) }
    }
    @Synchronized fun <T> withSwipes(block: (Map<Int, SwipeLearner>) -> T): T = block(swipes)

    /** how many word-weight blocks (this one's, or of a copy read since the start) were dropped because they were gathered under another version of the decision rule */
    @Volatile var wordResets = 0
    /** how many copies read since the start had gamma statistics of another key-decision version (dropped; docs section "Key-decision version") */
    @Volatile var gammaResets = 0
    /** labeled taps of the tap sample learned by blocks re-estimated since the start ([LearnerSeed]) */
    @Volatile var seeded = 0
    @Synchronized fun wordCount() = words.size
    @Synchronized fun <T> withWords(block: (Map<Int, WordLearner>) -> T): T = block(words)


    @Synchronized override fun encode(): ByteArray {
        val bo = ByteArrayOutputStream()
        DataOutputStream(bo).use { o ->
            o.writeInt(MAGIC); o.writeInt(VERSION); o.writeInt(words.size)
            for ((k, l) in words) {
                o.writeInt(k); o.writeInt(l.ruleVersion); o.writeInt(l.keyVersion); o.writeDouble(l.w0.ngram); o.writeDouble(l.w0.model)
                for (v in l.encode()) o.writeDouble(v)
            }
            // format 4: each block of the context weight's statistics with its mode, its touch term and the key-decision version of that pair it was gathered under
            val bl = blocks()
            o.writeInt(bl.size); o.writeInt(GammaEstimator.STORED)
            for ((m, tail, g) in bl) {
                o.writeInt(m.ordinal); o.writeInt(if (tail) 1 else 0); o.writeInt(dev.vibeboard.engine.decode.KeyDecision.version(m, tail))
                for (v in g.encode()) o.writeDouble(v)
            }
            // format 5: the swipe learners, each with the version of the features it was gathered under and its defaults
            o.writeInt(swipes.size)
            for ((k, l) in swipes) {
                o.writeInt(k); o.writeInt(SWIPE_BASIS); o.writeInt(l.k)
                for (v in l.w0) o.writeDouble(v)
                for (v in l.encode()) o.writeDouble(v)
            }
        }
        return bo.toByteArray()
    }

    /**
     * An older copy (the file, a backup) is added: a model block that has learned nothing here is taken whole, else its sums are added to ours. A block of the
     * context weight is used only if the key decision of its mode and touch term has the version it was gathered under (each block on its own: a change of
     * Balanced's rule leaves Free's statistics alone); copies of format 3 (one version for every mode, the single Gaussian) are read as such.
     */
    @Synchronized override fun mergeOlder(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        val blocks = ArrayList<Pair<Int, WordLearner>>()
        val read = ArrayList<Pair<GammaEstimator, GammaEstimator>>()   // (ours, the copy's)
        val readSwipes = ArrayList<Pair<Int, SwipeLearner>>()
        var gammaOld = 0   // blocks of the copy gathered under another version of their key decision, or by the older learner (format 1): dropped
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { i ->
                if (i.readInt() != MAGIC) return false
                val format = i.readInt()
                if (format != VERSION && format != 4 && format != 3 && format != 2 && format != 1) return false
                val n = i.readInt()
                if (n < 0 || n > 64) return false
                if (format <= 2) {
                    // formats 1 and 2: word blocks of the first learner (kept words at a quarter, signals at four times that, no version): read past, not used
                    // (docs/engine-decoder.md, "Learner review")
                    repeat(n) { i.readInt(); i.readDouble(); i.readDouble(); repeat(OLD_STORED) { i.readDouble() } }
                    wordResets += n
                } else repeat(n) {
                    val k = i.readInt(); val rv = i.readInt(); val kv = i.readInt(); val ng = i.readDouble(); val m = i.readDouble()
                    val l = WordLearner(WordWeights.defaults(ng, m)).also { it.ruleVersion = rv; it.keyVersion = kv }
                    if (!l.decode(DoubleArray(WordLearner.STORED) { i.readDouble() })) return false
                    blocks.add(k to l)
                }
                when (format) {
                    1 -> gammaOld++   // the earlier learner of gamma (15 numbers, a weighted estimator): its statistics are not used
                    2, 3 -> {
                        // one key-decision version for every block; Free, Protected (and Balanced since it exists), all of the single Gaussian
                        val gv = i.readInt(); val modes = i.readInt(); val stored = i.readInt()
                        if ((modes != 2 && modes != 3) || stored != GammaEstimator.STORED) gammaOld++
                        else for (m in listOf(TapMode.FREE, TapMode.PROTECTED, TapMode.BALANCED).take(modes)) {
                            val ours = gamma(m, false)!!
                            val g = GammaEstimator(ours.g0, ours.cap)
                            if (!g.decode(DoubleArray(stored) { i.readDouble() })) return false
                            if (gv == dev.vibeboard.engine.decode.KeyDecision.version(m, false)) read.add(ours to g) else gammaOld++
                        }
                    }
                    else -> {
                        val nb = i.readInt(); val stored = i.readInt()
                        if (nb < 0 || nb > 16 || stored != GammaEstimator.STORED) return false
                        repeat(nb) {
                            val mo = i.readInt(); val tail = i.readInt() == 1; val v = i.readInt()
                            val vals = DoubleArray(stored) { i.readDouble() }
                            val m = TapMode.entries.getOrNull(mo)
                            val ours = m?.let { gamma(it, tail) }
                            if (ours == null) return@repeat
                            if (v != dev.vibeboard.engine.decode.KeyDecision.version(m, tail)) { gammaOld++; return@repeat }
                            val g = GammaEstimator(ours.g0, ours.cap)
                            if (!g.decode(vals)) return false
                            read.add(ours to g)
                        }
                    }
                }
                if (format >= 5) {
                    val ns = i.readInt()
                    if (ns < 0 || ns > 16) return false
                    repeat(ns) {
                        val key = i.readInt(); val basis = i.readInt(); val k = i.readInt()
                        if (k != 3 && k != 4) return false
                        val l = SwipeLearner(DoubleArray(k) { i.readDouble() })
                        val vals = DoubleArray(SwipeLearner.stored(k)) { i.readDouble() }
                        if (basis == SWIPE_BASIS && l.w0.all { it.isFinite() && it > 0 } && l.decode(vals)) readSwipes.add(key to l)
                    }
                }
            }
        } catch (_: Exception) { return false }
        for ((k, old) in blocks) {
            if (!VbLearner.sameWordBasis(old.ruleVersion, VbLearner.ruleVersion())) { wordResets++; continue }   // gathered under other word features: not used
            val cur = words[k]
            if (cur == null || cur.events == 0L || cur.w0 != old.w0 || !VbLearner.sameWordBasis(cur.ruleVersion, old.ruleVersion)) words[k] = old
            else cur.addOlder(old)
        }
        for ((k, old) in readSwipes) {
            val cur = swipes[k]
            if (cur == null || cur.events == 0L) swipes[k] = old else cur.addOlder(old)
        }
        while (swipes.size > MAX_MODELS + 1) swipes.remove(swipes.keys.first())
        if (gammaOld > 0) gammaResets++
        for ((cur, old) in read) { if (cur.taps == 0L) cur.decode(old.encode()) else cur.add(old) }
        publish()
        while (words.size > MAX_MODELS) words.remove(words.keys.first())
        changes++
        return true
    }

    override fun encodeForTransport(): ByteArray = encode()

    companion object {
        const val MAX_MODELS = 3
        const val MAGIC = 0x56424c57   // "VBLW"
        /**
         * 3: word blocks carry the decision rule and key decision versions and the two label models' sums ([WordLearner.STORED] numbers); copies of formats 1 and 2
         * are read past (their word statistics are not used; format 1 also drops its gamma statistics). 4: the context weight's blocks each carry their mode,
         * touch term and key-decision version (six blocks: Free, Protected, Balanced with the single Gaussian, then with the tail); format 3 is still read.
         * 5: the swipe learners follow ([SWIPE_BASIS]); format 4 is still read.
         */
        const val VERSION = 5
        /** the version of what a swipe learner's numbers mean (the shape likelihood and the language-model terms of a candidate): statistics of another one are dropped */
        const val SWIPE_BASIS = 1
        /** the numbers of a word block of formats 1 and 2 */
        const val OLD_STORED = 82
    }
}

/** The numbers of a judged word the learner needs, kept in memory with the word's log event so that a later lesson of the review screen can be learned too. */
class LearnRow(val key: Int, val w0: WordWeights, val alts: List<Alt>, val letters: Int, val unknown: Boolean, val idx: IntArray, val lit: Int,
               val rule: Int = VbLearner.ruleVersion(), val keyV: Int = VbLearner.keyVersion()) {
    /** what committed, as the learner codes it (null: something else), and what this word added to the sums (null: nothing), so that a later lesson can take it back */
    @Volatile var acting: Int? = null
    @Volatile var receipt: dev.vibeboard.engine.learn.Receipt? = null
}

/**
 * The on-device learner of the decision weights (docs/engine-decoder.md, section "Learned decision weights"). It learns in every field where something may
 * be kept ([Keep]; never from a private field), always (shadow); the setting [PREF] (off by default) makes what it learned live for the word decision
 * (CascadeLive / the mixture); the key targets' context weight has its own switch [PREF_LEARN_GAMMA] (on by default since generation 1; docs/engine-decoder.md "Learning
 * the context weight"). Stored encrypted in files/vibeboard/learner.bin with its own keys (only while the phone is
 * unlocked), in the backup copy and file only when the learned-data backup is on, erased by "Reset learned weights" and with all collected data.
 */
object VbLearner {
    const val PREF = "vb_learned_weights"
    const val DEFAULT = false
    /** "Learn the context weight from my typing": the learned gamma of the mode in effect decides once its evidence suffices (the custom number wins) */
    const val PREF_LEARN_GAMMA = "vb_learn_gamma"
    const val DEFAULT_LEARN_GAMMA = true
    /** that switch (read at the start of a field and when the settings change it) */
    @Volatile @JvmField var learnGamma = DEFAULT_LEARN_GAMMA
    val model = LearnerModel()

    /** the setting (set by Suggest before every decision, like the decoder's switches) */
    @Volatile @JvmField var live = false
    @Volatile private var loaded = false

    private class Rt(val app: Context) {
        private var storeObj: SecureStore? = null
        @Synchronized fun store(): SecureStore = storeObj ?: SecureStore(File(VbCollect.credentialFilesDir(app), "vibeboard/learner.bin"),
            KeystoreCipher(app, "vb_learner_v1", "vb_learner_open_v1"), model, { SystemClock.uptimeMillis() },
            { !(lockedForTest ?: KeystoreCipher.isDeviceLocked(app)) }).also { storeObj = it }
        @Volatile var saveScheduled = false
    }
    @Volatile private var rt: Rt? = null
    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-learner").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }
    }
    /** tests: the lock state the store sees (null: the real one) */
    @Volatile @JvmField var lockedForTest: Boolean? = null
    /** tests: run the learner's work on the calling thread */
    @Volatile @JvmField var inlineForTest = false
    private fun run(job: () -> Unit) {
        val r = Runnable { try { job() } catch (_: Throwable) {} }
        if (inlineForTest) r.run() else try { executor.execute(r) } catch (_: Throwable) {}
    }

    @JvmStatic fun init(context: Context) {
        val app = context.applicationContext
        if (rt?.app === app) return
        val r = Rt(app)
        rt = r
        run { load(r) }
    }

    private fun load(r: Rt) {
        val st = r.store()
        if (st.load() != SecureStore.State.READY) return
        loaded = true
        try { LearnedBackup.of(r.app).afterLoad(BackupTransport.Part.LEARNER, st) } catch (_: Throwable) {}
    }

    // ---- the decisions (any thread; never blocks)

    /** the model the statistics belong to: its profile and, where known, its file (two files of the generic profile are two models) */
    @JvmStatic fun keyOf(p: dev.vibeboard.llm.ModelProfile) = p.id.hashCode() * 31 + dev.vibeboard.llm.ModelProfiles.activeIdentity.toInt()
    /** the versions the statistics belong to: the live word decision rule (see [sameWordBasis]) and the key decision (recorded with a word block, no longer compared) */
    @JvmStatic fun ruleVersion() = dev.vibeboard.shadow.LiveDecoder.RULE_VERSION
    /**
     * Whether word statistics gathered under rule versions [a] and [b] have the same features: every version from [dev.vibeboard.shadow.LiveDecoder.WORD_BASIS_SINCE] on
     * does (rules that changed only the key decision, or only how a decision is taken from the same terms, do not reset the learner); before it, only the same version.
     */
    @JvmStatic fun sameWordBasis(a: Int, b: Int): Boolean {
        val s = dev.vibeboard.shadow.LiveDecoder.WORD_BASIS_SINCE; val r = dev.vibeboard.shadow.LiveDecoder.RULE_VERSION
        return a == b || (a in s..r && b in s..r)
    }
    @JvmStatic fun keyVersion() = dev.vibeboard.engine.decode.KeyDecision.VERSION
    private fun defaultsOf(p: dev.vibeboard.llm.ModelProfile) = WordWeights.defaults(p.ngramWeight, p.modelWeight)

    /** the word weights a live decision uses with the model [p]: null with the switch off, before the store is read, or while nothing was learned (the defaults then act) */
    @JvmStatic fun liveWord(p: dev.vibeboard.llm.ModelProfile): WordWeights? {
        if (!live || !loaded) return null
        if (dev.vibeboard.llm.MixWeights.isCustom()) return null   // the user's own mixture weights win over the learned ones (the learner keeps learning in shadow)
        val l = model.word(keyOf(p), defaultsOf(p), create = false) ?: return null
        return synchronized(model) { if (l.isDefault()) null else l.weights() }
    }

    /** the learned context weight of mode [m] with the touch term [tail] the key decision uses: null with its switch off, before the store is read, or while the evidence is short */
    @JvmStatic @JvmOverloads fun learnedGamma(m: TapMode, tail: Boolean = dev.vibeboard.engine.KeyPriors.touchTail): Double? {
        if (!learnGamma || !loaded) return null
        return if (tail) when (m) { TapMode.FREE -> model.effectTailFree; TapMode.BALANCED -> model.effectTailBalanced; TapMode.PROTECTED -> model.effectTailProtected; TapMode.OFF -> null }
        else when (m) { TapMode.FREE -> model.effectFree; TapMode.BALANCED -> model.effectBalanced; TapMode.PROTECTED -> model.effectProtected; TapMode.OFF -> null }
    }

    /** the swipe ranking's weights a live decision uses for the model [key] (0: none) with defaults [w0]: null with the switch off, before the store is read, or while nothing was learned */
    @JvmStatic fun liveSwipe(key: Int, w0: DoubleArray): DoubleArray? {
        if (!live || !loaded) return null
        val l = model.swipe(key, w0, create = false) ?: return null
        return synchronized(model) { if (l.isDefault()) null else l.applied.copyOf() }
    }

    /** A swipe whose fate is known (SwipeTyping, behind the gate of the swipe's field): the candidates [alts], the index [y] of the word that stood and [acting] of the committed one. */
    @JvmStatic fun onSwipe(key: Int, w0: DoubleArray, alts: List<SwipeAlt>, y: Int, acting: Int, noticed: Boolean) {
        if (Quiet.on || !loaded || !Keep.allowed()) return
        run {
            synchronized(model) { model.swipe(key, w0, create = true)?.observe(alts, y, acting, noticed); model.touched() }
            scheduleSave()
        }
    }

    // ---- learning

    private fun norm(s: String) = s.lowercase().replace("'", "").replace("’", "")

    /**
     * A word's log event was completed (TuningLog.finish, collector's thread): its numbers go to the learner's thread. Only words the model scored with
     * the candidates the mixture looks at, whose final word is known and among them, in a field where something may be kept.
     */
    @JvmStatic fun onWord(fieldClass: Int, d: DecoderEvent, strings: List<String>, outcome: TuningOutcome, how: Int) {
        if (Quiet.on || fieldClass != FieldClass.NORMAL.id || !Keep.allowed() || !loaded) return
        val row = rowOf(d, strings) ?: return
        d.learnRow = row
        val y = finalOf(row, d.finalIndex, d.finalIsTyped) ?: return
        val com = d.candidates.indexOfFirst { it.equalsCommitted }
        val acting: Int? = when { com < 0 -> null; com == row.lit || d.candidates[com].equalsTyped -> -1; else -> row.idx.indexOf(com).takeIf { it >= 0 } }
        val signal = outcome.undone || outcome.fixedLater || outcome.commitKind == CommitKind.PICK ||
            how == CorrHow.RESTORED || how == CorrHow.PICKED || how == CorrHow.RETYPED
        row.acting = acting
        run { learn(row, y, signal, acting) }
    }

    /** The review screen taught the final word of an event still in memory ([TaughtOutcome]): a signal of its own. */
    @JvmStatic fun onTaught(d: DecoderEvent?, taught: IntArray?) {
        val row = d?.learnRow ?: return
        if (Quiet.on || taught == null || taught.size < TaughtOutcome.SIZE || !loaded || !Keep.allowed()) return
        val y = finalOf(row, taught[3], taught[1]) ?: return
        run { learn(row, y, true, row.acting, retract = true) }
    }

    private fun finalOf(row: LearnRow, finalIndex: Int, finalIsTyped: Int): Int? = when {
        finalIsTyped == 1 || finalIndex == row.lit -> -1
        finalIndex < 0 -> null
        else -> row.idx.indexOf(finalIndex).takeIf { it >= 0 }
    }

    private fun rowOf(d: DecoderEvent, strings: List<String>): LearnRow? {
        val c = d.cascade ?: return null
        if (c.setMask == 0) return null
        val lit = d.candidates.indexOfFirst { it.isLiteral }
        if (lit < 0) return null
        fun lm(j: Int): Double? = d.candidates[j].lmWholeWordLogprob?.takeIf { it.isFinite() }?.toDouble()
        val litM = lm(lit) ?: return null
        val litText = strings.getOrNull(lit) ?: return null
        fun user(j: Int) = (d.candidates[j].userLp ?: 0f).toDouble()
        fun base(j: Int) = (d.candidates[j].ngramLp ?: d.candidates[j].uniLp).toDouble() - user(j)
        val idx = d.candidates.indices.filter { j -> j != lit && j < 31 && (c.setMask shr j) and 1 != 0 && lm(j) != null && strings.getOrNull(j).let { it != null && it != litText } }
        val lc = d.candidates[lit]
        val alts = idx.map { j -> val h = d.candidates[j]
            Alt((h.touchLl - lc.touchLl).toDouble(), base(j) - base(lit), user(j) - user(lit), lm(j)!! - litM, norm(strings[j]) == norm(litText)) }
        val p = dev.vibeboard.llm.ModelProfiles.active
        return LearnRow(keyOf(p), defaultsOf(p), alts, WordWeights.letters(litText), d.literalUnknown, idx.toIntArray(), lit)
    }

    private fun learn(row: LearnRow, y: Int, signal: Boolean, acting: Int?, retract: Boolean = false) {
        synchronized(model) {
            val l = model.word(row.key, row.w0, create = true, rule = row.rule, keyV = row.keyV) ?: return
            // a word taught on the review screen was already learned when it was finished, with the label of what acted: that is taken back first
            if (retract) row.receipt?.let { l.retract(it) }
            l.observe(row.alts, row.letters, row.unknown, y, signal, acting)
            row.receipt = l.lastReceipt
            model.touched()
        }
        scheduleSave()
    }

    /**
     * A labeled tap (Stats.addLabel, behind [Keep]; numbers only): the label against its nearest plausible competitor ([TapTerms.gammaTap]) and its tier
     * (0 kept, 1 autocorrected, 2 picked or corrected by the user: every tier weighs the same), learned by the estimator of the mode it was decided in and of the touch term its terms were computed with ([TapTerms.GammaObs.tail]: the term in effect
     * and, in shadow, the other one, whose [TapTerms.GammaObs.gLive] is NaN: it decided nothing, so the monitor does not judge it).
     */
    @JvmStatic fun onTap(o: TapTerms.GammaObs, tier: Int) {
        if (Quiet.on || !loaded || !Keep.allowed()) return
        run { observeTap(o.tap, tier, o.gLive, o.mode, o.tail) }
    }

    /** the learning step itself (the learner's thread; tests and the test hook call it directly) */
    @JvmStatic @JvmOverloads fun observeTap(t: GammaTap, tier: Int, gLive: Double, m: TapMode, tail: Boolean = false) {
        synchronized(model) { val g = model.gamma(m, tail) ?: return; g.observe(t, tier, gLive); model.publish(); model.touched() }
        scheduleSave()
    }

    /** whether the store has been read */
    @JvmStatic fun isLoaded() = loaded

    /** the blocks of the context weight to re-estimate from the tap sample ([LearnerSeed]): empty while the sibling (same mode, other touch term) has learned */
    @JvmStatic fun seedWanted(): List<Pair<TapMode, Boolean>> {
        if (!loaded) return emptyList()
        return synchronized(model) {
            listOf(TapMode.FREE, TapMode.PROTECTED, TapMode.BALANCED).flatMap { m -> listOf(false, true).map { m to it } }
                .filter { (m, tail) -> model.gamma(m, tail)!!.taps == 0L && model.gamma(m, !tail)!!.taps > 0L }
        }
    }

    /** [LearnerSeed]'s taps learned by the blocks they were computed for (each only while still empty), on the learner's thread; counted in [LearnerModel.seeded] */
    @JvmStatic fun seedBlocks(taps: Map<Pair<TapMode, Boolean>, List<Pair<GammaTap, Int>>>) = run {
        synchronized(model) {
            for ((k, list) in taps) {
                val g = model.gamma(k.first, k.second) ?: continue
                if (g.taps != 0L || list.isEmpty()) continue
                for ((t, tier) in list) g.observe(t, tier, Double.NaN)
                g.refresh()
                model.seeded += list.size
            }
            model.publish(); model.touched()
        }
        scheduleSave()
    }

    /** the test hook ([GammaFeedHook]): [n] synthetic labeled taps of a two-key typist whose best gamma is [gammaTrue], decided at the gamma in effect */
    @JvmStatic fun feedSynthetic(m: TapMode, n: Int, gammaTrue: Double, seed: Long) = run {
        val r = java.util.Random(seed)
        repeat(n) {
            val u = 3.0 * r.nextGaussian(); val v = 2.0 * r.nextGaussian()
            val a = r.nextDouble() < 1 / (1 + Math.exp(-(u + gammaTrue * v)))
            observeTap(if (a) GammaTap(u, v, 0.0) else GammaTap(-u, 0.0, v), r.nextInt(3), dev.vibeboard.engine.KeyPriors.fieldParams(m).gamma, m)
        }
    }

    /** the test hook's line: per mode the learned value and its evidence, and the context weight in effect with its source (the learner's thread, after a feed) */
    @JvmStatic fun logGammaState(tag: String) = run {
        fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.2f", v)
        val parts = listOf("free" to TapMode.FREE, "protected" to TapMode.PROTECTED, "balanced" to TapMode.BALANCED).mapNotNull { (name, m) ->
            gammaSummary(m)?.let { s -> "$name est=${f(s.estimate)} lo=${f(s.lo)} hi=${f(s.hi)} neff=${s.nEff.toLong()} ready=${if (s.ready) 1 else 0} applied=${f(s.applied)} inuse=${if (s.inUse) 1 else 0} taps=${s.taps} fallbacks=${s.fallbacks}" }
        }
        android.util.Log.d(tag, "gamma " + parts.joinToString(" | ") + " | effect=${f(dev.vibeboard.engine.KeyPriors.gammaInEffect())} source=${dev.vibeboard.engine.KeyPriors.gammaSource()} learn=${if (learnGamma) 1 else 0} mode=${dev.vibeboard.engine.KeyPriors.mode.name.lowercase()}")
    }

    /** what the data screen shows of the learned context weight of [m] (numbers only) */
    class GammaSummary(val estimate: Double, val lo: Double, val hi: Double, val nEff: Double, val ready: Boolean, val applied: Double, val taps: Long,
                       val autoTaps: Long, val explicitTaps: Long, val fallbacks: Long, val coolingDown: Boolean, val inUse: Boolean, val default: Double)
    @JvmStatic @JvmOverloads fun gammaSummary(m: TapMode, tail: Boolean = dev.vibeboard.engine.KeyPriors.touchTail): GammaSummary? = synchronized(model) {
        val g = model.gamma(m, tail) ?: return null
        val e = g.estimate
        GammaSummary(e.value, e.lo, e.hi, e.nEff, e.ready, g.applied, g.taps, g.autoTaps, g.explicitTaps, g.fallbacks, g.cooldown > 0,
            learnGamma && loaded && tail == dev.vibeboard.engine.KeyPriors.touchTail && dev.vibeboard.engine.ContextWeight.custom() == null && g.inEffect() != null, g.g0)
    }

    private fun scheduleSave() {
        val r = rt ?: return
        if (inlineForTest) return
        // written by the one writer ([dev.vibeboard.collect.SaveHub]) with the other stores, on this store's own thread
        dev.vibeboard.collect.SaveHub.dirty("learner") {
            try {
                executor.execute {
                    try { val st = r.store(); if (st.save(force = true)) LearnedBackup.of(r.app).afterSave(BackupTransport.Part.LEARNER, st) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    // ---- settings screen and export (numbers only)

    class Summary(val model: WordWeights?, val defaults: WordWeights?, val strong: Long, val kept: Long, val changed: Long, val live: Boolean,
                  /** per learned weight: estimate, range over the two label models, standard error, what acts (empty: nothing learned for this model and version yet) */
                  val evidence: List<dev.vibeboard.engine.learn.WeightEvidence> = emptyList(),
                  /** words learned (the default rule decided them), words not learned (something else decided), noticed errors counted (decayed) */
                  val learnedEvents: Double = 0.0, val skipped: Long = 0, val signals: Double = 0.0,
                  /** the evidence needed before a weight may move is there ([WordLearner.MIN_EVENTS], [WordLearner.MIN_SIGNALS]) */
                  val ready: Boolean = false, val fallbacks: Long = 0, val resets: Int = 0, val custom: Boolean = false)

    /** what the learner holds for the active model (null weights: nothing learned for it yet) */
    @JvmStatic fun summary(): Summary {
        val p = dev.vibeboard.llm.ModelProfiles.active
        return synchronized(model) {
            val l = model.word(keyOf(p), defaultsOf(p), create = false)
            Summary(l?.weights(), defaultsOf(p), l?.strongEvents ?: 0, l?.keptEvents ?: 0, l?.changed ?: 0, live, l?.evidence() ?: emptyList(), l?.sums?.nEff ?: 0.0,
                l?.skipped ?: 0, l?.signals ?: 0.0, l != null && l.sums.nEff >= WordLearner.MIN_EVENTS && l.signals >= WordLearner.MIN_SIGNALS, l?.fallbacks ?: 0,
                model.wordResets, dev.vibeboard.llm.MixWeights.isCustom())
        }
    }

    private fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.3f", v)
    private fun ws(w: WordWeights) = listOf(w.ngram, w.user, w.model, w.kWord, w.kUnknown, w.kShort).joinToString(",") { f(it) }

    /** schema 27, numbers only: `mix_weights_in_effect` "ngram,model" as the word decision uses them now; `mix_weights_custom` 1 when they are the user's own */
    @JvmStatic fun exportMix(out: MutableMap<String, String>, liveNow: Boolean) {
        val p = dev.vibeboard.llm.ModelProfiles.active
        val custom = dev.vibeboard.llm.MixWeights.isCustom()
        val lw = if (liveNow && !custom) liveWord(p) else null
        out["mix_weights_fields"] = "ngram,model"
        out["mix_weights_in_effect"] = if (lw != null) dev.vibeboard.llm.MixWeights.pair(lw.ngram, lw.model)
            else dev.vibeboard.llm.MixWeights.pair(dev.vibeboard.llm.MixWeights.ngram(p), dev.vibeboard.llm.MixWeights.model(p))
        out["mix_weights_custom"] = if (custom) "1" else "0"
        // schema 28: the replacement margin of the mixture as it applies to a lexicon word (the user's while custom, else the learned one while it acts, else the default)
        out["mix_margin_in_effect"] = dev.vibeboard.llm.MixWeights.format(if (lw != null) lw.kWord else dev.vibeboard.llm.MixWeights.margin(dev.vibeboard.engine.decode.CascadeRule.MIX_MARGIN))
    }

    /** schema 48, numbers only: one line per swipe learner (in order of last use), `swipe_learner_<n>`: model (1 with a model), events, n_eff, noticed, ready, then default / estimate / applied of each weight */
    private fun exportSwipes(out: MutableMap<String, String>) = model.withSwipes { m ->
        out["swipe_learner_fields"] = "model,events,n_eff,noticed,ready,skipped,fallbacks,changed,changed_learned,changed_default,weights(default/estimate/applied)"
        for ((i, l) in m.values.toList().asReversed().withIndex()) {
            val e = l.estimate()
            out["swipe_learner_$i"] = listOf(if (l.k == 4) "1" else "0", l.events.toString(), f(l.sums.nEff), f(l.signals), if (l.ready()) "1" else "0", l.skipped.toString(), l.fallbacks.toString(),
                l.changed.toString(), l.changedLearned.toString(), l.changedDefault.toString(), (1 until l.k).joinToString(" ") { "${f(l.w0[it])}/${f(e[it])}/${f(l.applied[it])}" }).joinToString(",")
        }
    }

    /** what the data screen shows of the swipe learners (numbers only); empty: none has learned anything */
    class SwipeSummary(val withModel: Boolean, val events: Long, val noticed: Double, val ready: Boolean, val default: DoubleArray, val estimate: DoubleArray, val applied: DoubleArray)
    @JvmStatic fun swipeSummaries(): List<SwipeSummary> = synchronized(model) { model.withSwipes { m ->
        m.values.filter { it.events > 0 }.map { SwipeSummary(it.k == 4, it.events, it.signals, it.ready(), it.w0.copyOf(), it.estimate(), it.applied.copyOf()) }
    } }

    /** export fields (schema 26), numbers only: per model block (in order of last use) its values, estimate, defaults and counts; gamma's */
    @JvmStatic fun exportMeta(out: MutableMap<String, String>, liveNow: Boolean) {
        // schema 27: the word weights the decision uses now (the user's custom ones, else the learned ones while they act, else the catalog's) and whether they are custom
        exportMix(out, liveNow)
        exportSwipes(out)
        // schema 33: the key decision's context weight in effect and whether it is the user's own; the version of its touch term (the learner's gamma statistics belong to one version)
        out["key_gamma_in_effect"] = String.format(java.util.Locale.ROOT, "%.3f", dev.vibeboard.engine.KeyPriors.gammaInEffect())
        out["key_gamma_custom"] = if (dev.vibeboard.engine.ContextWeight.custom() != null) "1" else "0"
        // schema 39: the lower edges (ms) of the bins of the counters prior.first_age.KIND.R|P.BIN (the age of the model table's request at the first tap of a word)
        out["key_table_first_age_edges"] = dev.vibeboard.engine.ModelKeyPriors.AGE_EDGES.joinToString(",")
        out["key_decision_version"] = dev.vibeboard.engine.decode.KeyDecision.VERSION.toString()
        out["learner_gamma_resets"] = model.gammaResets.toString()
        out["learner_gamma_seeded"] = model.seeded.toString()   // schema 46: taps of the tap sample learned by re-estimated blocks (LearnerSeed)
        // schema 35: where the context weight in effect comes from, the switch of the learned one, and per mode the learner's estimate, its evidence and the applied value
        out["key_gamma_source"] = dev.vibeboard.engine.KeyPriors.gammaSource()
        out["learn_gamma_on"] = if (learnGamma) "1" else "0"
        out["learn_gamma_fields"] = "estimate,lo,hi,n_eff,ready,applied,in_use,taps,auto_taps,explicit_taps,fallbacks,cooling_down,default,fewest_wrong"
        // schema 46: the touch term in effect (key_touch_tail 1: with the tail) and the key-decision version of each block; learn_gamma_tail_MODE: the tail's learner, same fields
        out["key_touch_tail"] = if (dev.vibeboard.engine.KeyPriors.touchTail) "1" else "0"
        out["key_decision_versions"] = listOf(false, true).flatMap { t -> listOf(TapMode.FREE, TapMode.PROTECTED, TapMode.BALANCED).map { dev.vibeboard.engine.decode.KeyDecision.version(it, t) } }.joinToString(",")
        for (tail in listOf(false, true)) for ((name, m) in listOf("free" to TapMode.FREE, "protected" to TapMode.PROTECTED, "balanced" to TapMode.BALANCED)) {
            val s = gammaSummary(m, tail) ?: continue
            val fw = synchronized(model) { model.gamma(m, tail)?.fewestWrong() ?: s.default }
            out[if (tail) "learn_gamma_tail_$name" else "learn_gamma_$name"] = listOf(f(s.estimate), f(s.lo), f(s.hi), String.format(java.util.Locale.ROOT, "%.0f", s.nEff), if (s.ready) "1" else "0", f(s.applied),
                if (s.inUse) "1" else "0", s.taps.toString(), s.autoTaps.toString(), s.explicitTaps.toString(), s.fallbacks.toString(), if (s.coolingDown) "1" else "0",
                f(s.default), f(fw)).joinToString(",")
        }
        synchronized(model) {
            out["learner_mode"] = if (liveNow) "live" else "shadow"
            out["learner_fields"] = "ngram,user,model,k_word,k_unknown,k_short"
            var i = 0
            model.withWords { m ->
                for ((_, l) in m) {
                    val p = "learner_word$i"
                    out["${p}_applied"] = ws(l.weights()); out["${p}_estimate"] = ws(l.estimate()); out["${p}_defaults"] = ws(l.w0)
                    out["${p}_counts"] = listOf(l.events, l.strongEvents, l.keptEvents, l.fallbacks, l.changed, l.changedLearned, l.changedDefault, l.changedNeither).joinToString(",")
                    out["${p}_evidence"] = f(l.sums.nEff) + "," + f(l.signals)
                    // schema 37: per learned weight (n-gram, the user's words, model): estimate, low and high over the two label models, standard error, applied; then words not learned, rule and key decision version
                    out["${p}_review"] = l.evidence().joinToString(";") { listOf(it.estimate, it.low, it.high, it.se, it.applied).joinToString(",") { v -> f(v) } } + ";" +
                        l.skipped + "," + l.ruleVersion + "," + l.keyVersion
                    i++
                }
            }
            out["learner_word_review_fields"] = "ngram:estimate,low,high,se,applied;user:...;model:...;skipped,rule_version,key_decision_version"
            out["learner_word_resets"] = model.wordResets.toString()
            out["learner_word_counts_fields"] = "events,signal_events,kept_events,fallbacks,would_change,changed_user_learned,changed_user_default,changed_user_neither"
            // the fields of schema 26 kept for the analysis script, now from the Free estimator: applied, estimate, default; taps, explicit taps, auto taps, fallbacks
            val g = model.gammaFree
            out["learner_gamma"] = f(g.applied) + "," + f(g.estimate.value) + "," + f(g.g0)
            out["learner_gamma_counts"] = listOf(g.taps, g.explicitTaps, g.autoTaps, g.fallbacks).joinToString(",")
        }
    }

    /** "Reset learned weights": memory, file and backup copy */
    @JvmStatic fun reset() {
        model.clear()
        try { ModesShadow.forget() } catch (_: Throwable) {}   // the comparison of key-target modes: its shadow learners start over too
        val r = rt ?: return
        run { r.store().erase(); try { LearnedBackup.of(r.app).delete(BackupTransport.Part.LEARNER) } catch (_: Throwable) {} }
    }

    @JvmStatic fun backupPrefChanged() { val r = rt ?: return; run { try { LearnedBackup.of(r.app).sync(BackupTransport.Part.LEARNER, r.store()) } catch (_: Throwable) {} } }
    @JvmStatic fun transportBytes(): ByteArray? = try { rt?.store()?.let { if (it.load() == SecureStore.State.READY) { loaded = true; it.transportBytes() } else null } } catch (_: Throwable) { null }
    @JvmStatic fun canImport(): Boolean = try { rt?.store()?.load() == SecureStore.State.READY } catch (_: Throwable) { false }
    @JvmStatic fun importOlder(bytes: ByteArray): SecureStore.ImportResult = try {
        rt?.store()?.let { if (it.load() == SecureStore.State.READY) { loaded = true; it.importOlder(bytes) } else SecureStore.ImportResult.NOT_READY } ?: SecureStore.ImportResult.NOT_READY
    } catch (_: Throwable) { SecureStore.ImportResult.NOT_READY }

    @JvmStatic fun saveNowForTest() { val r = rt ?: return; r.store().save(force = true, minIntervalMs = 0) }
    @JvmStatic fun resetForTest() { rt = null; loaded = false; live = false; learnGamma = false; model.clear() }
    @JvmStatic fun markLoadedForTest() { loaded = true }

    private const val SAVE_DELAY_S = 60L
}
