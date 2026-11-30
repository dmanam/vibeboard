// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.content.SharedPreferences
import android.os.SystemClock
import dev.vibeboard.collect.Keep
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Keyboard
import java.io.File
import java.util.Locale

/**
 * The test hook (hidden debug setting [PREF], off by default; no screen, not in the settings search; documented in docs/engine-decoder.md). It
 * exists so that an acceptance run on a release build can assert what the key decision does, which only debug builds could show before. Two things:
 *
 *  1. A synthetic offset table: with the hook on, the file [OFFSETS_FILE] in the app's own files directory (one key per line: the key's character or its
 *     code, then dx and dy in px; # starts a comment) is used as the table of the personal hit regions for every alphabet keyboard instead of the table
 *     built from statistics, so that a test can move key centers by known amounts and check that the decision follows. The file is read again when it
 *     changes (checked at most every [CHECK_MS]).
 *  2. One log line per touch, under the log tag [TAG], with the inputs of the first key decision that are not text: the key decided (its code), whether a
 *     prior was in play and, if not, why not, whether the touch was the first after a word start or a cursor move, whether offsets (and synthetic ones)
 *     were present, the context weight gamma in effect and the key-decision version.
 *
 * Nothing is stored or exported, nothing is logged in a private field or where the machinery is off, and with the hook off the cost is one volatile
 * read per use.
 */
object TestHook {
    const val PREF = "vb_test_hook"
    const val DEFAULT = false
    const val TAG = "VbTestHook"
    const val OFFSETS_FILE = "vb_test_offsets.txt"
    const val HAPTICS_REQUEST = "vb_test_haptics.txt"
    /** the file that starts the stores log (one line per 500 ms with the in-memory sizes of the learned stores) and, with a number in it, the stall in ms inside every save */
    const val STORES_REQUEST = "vb_test_stores.txt"
    const val SAVE_STALL = "vb_test_savedelay.txt"
    const val SHAPES_REQUEST = "vb_test_shapes.txt"
    const val CHECK_MS = 500L
    /** [PriorTouch]: the touch was not in play for a prior at all (setting off, popup or another kind of keyboard) */
    const val NOT_IN_PLAY = -1

    @Volatile @JvmField var on = DEFAULT
    @Volatile private var dir: File? = null

    /** read at the start of a field and when the settings are refreshed */
    @JvmStatic fun apply(p: SharedPreferences, filesDir: File?) {
        dir = filesDir
        set(p.getBoolean(PREF, DEFAULT))
        if (on) { hapticsOnRequest(); storesOnRequest() }
    }

    /**
     * With the hook on, the file [HAPTICS_REQUEST] in the files directory asks for the haptics decision function's table (a pure function, no vibration): one log line per row
     * (`haptics N ROW`) and `haptics done lines=N sha=HASH`; the file is removed. For the acceptance step "haptics-table" ([dev.vibeboard.feedback.HapticPlanner.tableLines]).
     */
    private fun hapticsOnRequest() {
        val d = dir ?: return
        val f = File(d, HAPTICS_REQUEST)
        try {
            if (!f.isFile) return
            f.delete()
            val lines = dev.vibeboard.feedback.HapticPlanner.tableLines()
            for ((i, l) in lines.withIndex()) android.util.Log.d(TAG, "haptics $i $l")
            android.util.Log.d(TAG, "haptics done lines=${lines.size} sha=${dev.vibeboard.feedback.HapticPlanner.tableSha()}")
        } catch (_: Throwable) { android.util.Log.d(TAG, "haptics failed") }
    }


    @Volatile private var storesLoop: Thread? = null
    @Volatile private var stallMs = 0L

    /**
     * With the hook on and the file [STORES_REQUEST] in the files directory (for the save-and-kill test of the acceptance tool): one log line every 500 ms,
     * `stores t=UPTIME chars=N ctotal=N learner=N pw=N pp=N`, the in-memory sizes of the touch statistics (typed characters, all counters), the learner (taps and word
     * events) and the personal store (words, pairs). After a restart the first lines show what the files held. Numbers only. A number in [SAVE_STALL] makes every save wait
     * that many ms after the temporary file is half written and again before the rename (the window a kill can hit).
     */
    private fun storesOnRequest() {
        val d = dir ?: return
        try {
            stallMs = File(d, SAVE_STALL).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
            if (!File(d, STORES_REQUEST).isFile || storesLoop?.isAlive == true) return
            storesLoop = Thread({
                while (on) {
                    try {
                        android.util.Log.d(TAG, "stores t=${SystemClock.uptimeMillis()} ${VbCollect.testCounts()} learner=${dev.vibeboard.collect.VbLearner.testMetric()} " +
                            dev.vibeboard.personal.VbPersonal.counts().let { "pw=${it.words} pp=${it.pairs}" })
                    } catch (_: Throwable) {}
                    try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                }
            }, "vb-test-stores").also { it.isDaemon = true; it.start() }
        } catch (_: Throwable) {}
    }

    /** the phases of a save (hook on): logged, and stalled when [SAVE_STALL] says so (only the half-written and the complete temporary file) */
    private fun logPhase(name: String, phase: String) {
        android.util.Log.d(TAG, "savephase store=$name phase=$phase t=${SystemClock.uptimeMillis()}")
        if (stallMs > 0 && phase != "tmp_open") try { Thread.sleep(stallMs) } catch (_: InterruptedException) {}
    }

    /**
     * With the hook on, the file [SHAPES_REQUEST] in the files directory asks for the next picture of the key shapes as numbers, made with the context in effect
     * (or with none expected: a mode without context): the decision at every pixel of the view ([KeyViz.labels], what a tap gets there) against the printed cells.
     * One log line per key, `shapes key=CODE cell=N own=N area=N` (pixels of its printed cell, of that cell it keeps, of the view it owns), then
     * `shapes done keys=N w=W h=H mode=M tail=T gamma=G prior=yes|no model=yes|no`; the file is removed. For the acceptance step "golden-rest". No text.
     */
    @JvmStatic fun shapesOnRequest(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, w: Int, h: Int, expected: Boolean) {
        if (!on) return
        val d = dir ?: return
        val f = File(d, SHAPES_REQUEST)
        try {
            if (!f.isFile || (expected && prior == null) || w <= 0 || h <= 0) return
            f.delete()
            val eff = KeyViz.labels(keyboard, cx, cy, hit, prior, w, h)
            val stock = KeyViz.labels(keyboard, cx, cy, hit, prior, w, h, stockOnly = true)
            val n = eff.keys.size
            val cell = IntArray(n + 1); val own = IntArray(n + 1); val area = IntArray(n + 1)
            for (i in 0 until w * h) { val s = stock.grid[i]; val e = eff.grid[i]; cell[s]++; area[e]++; if (s == e) own[s]++ }
            for (k in 1..n) android.util.Log.d(TAG, "shapes key=${eff.keys[k - 1].code} cell=${cell[k]} own=${own[k]} area=${area[k]}")
            android.util.Log.d(TAG, "shapes done keys=$n w=$w h=$h mode=${KeyPriors.mode.pref} tail=${KeyPriors.touchTail} gamma=" + String.format(Locale.ROOT, "%.2f", KeyPriors.gammaInEffect()) +
                " prior=${if (prior != null) "yes" else "no"} model=${if (prior?.modelLive == true) "yes" else "no"}")
        } catch (_: Throwable) { android.util.Log.d(TAG, "shapes failed") }
    }

    @JvmStatic fun set(v: Boolean) {
        on = v
        dev.vibeboard.collect.SecureStore.onSaveCall = if (v) ::logSave else null
        dev.vibeboard.collect.SecureStore.onSavePhase = if (v) ::logPhase else null
        if (!v) synchronized(this) { rows = null; table = null; stamp = -1L }
    }

    /** one line per call of a store's save (hook on): which file, whether forced, the minimum interval, whether a file was written, and who called (class.method:line); no text */
    private fun logSave(name: String, force: Boolean, minMs: Long, wrote: Boolean) {
        val c = Throwable().stackTrace.firstOrNull { it.className.startsWith("dev.vibeboard") && !it.className.contains("SecureStore") && !it.className.contains("TestHook") }
        val who = if (c == null) "?" else c.className.substringAfterLast('.') + "." + c.methodName + ":" + c.lineNumber
        android.util.Log.d(TAG, "save store=$name force=${if (force) 1 else 0} min=$minMs wrote=${if (wrote) 1 else 0} caller=$who thread=${Thread.currentThread().name}")
    }

    private var rows: List<KeyOffset>? = null
    private var table: OffsetTable? = null
    private var stamp = -1L
    private var checkedMs = 0L

    /** the synthetic table for the keyboard geometry [signature], or null (hook off, no file); any thread */
    @JvmStatic @Synchronized fun tableFor(signature: String): OffsetTable? {
        if (!on) return null
        val d = dir ?: return null
        val now = SystemClock.uptimeMillis()
        if (stamp == -1L || now - checkedMs >= CHECK_MS) {
            checkedMs = now
            val f = File(d, OFFSETS_FILE)
            val st = try { if (f.isFile) f.lastModified() xor (f.length() shl 40) or 1L else 0L } catch (_: Throwable) { 0L }
            if (st != stamp) {
                stamp = st; table = null
                rows = if (st == 0L) null else try { parse(f.readLines()) } catch (_: Throwable) { null }
            }
        }
        val r = rows ?: return null
        table?.let { if (it.signature == signature) return it }
        return OffsetTable(signature, r, emptyList()).also { table = it }
    }

    /** the lines of an offsets file: "KEY DX DY" (KEY a single character or a code); bad lines are skipped */
    fun parse(lines: List<String>): List<KeyOffset> {
        val out = ArrayList<KeyOffset>()
        for (raw in lines) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val t = line.split(Regex("\\s+"))
            if (t.size < 3) continue
            val code = if (t[0].length == 1) t[0][0].lowercaseChar().code else t[0].toIntOrNull() ?: continue
            val dx = t[1].toFloatOrNull() ?: continue; val dy = t[2].toFloatOrNull() ?: continue
            val edge = t.getOrNull(3)?.toFloatOrNull() ?: 0f   // optional fourth number: how far the space bar's top edge moves up into this letter's column, px
            out.add(KeyOffset(code, dx, dy, 100, edge, edge))
        }
        return out
    }

    private val WHY = arrayOf("none", "running", "queued", "superseded", "lock", "rebuild", "field", "moved", "no_taps", "failed", "rollover", "geometry", "behind_ahead")
    fun whyName(why: Int): String = if (why == NOT_IN_PLAY) "not_in_play" else WHY.getOrNull(why) ?: "other"

    /** the log line of one touch's first key decision (see the class comment); [why]/[info]: [KeyPriors.noteBegin]'s reason and packed info */
    fun line(code: Int, prior: Boolean, why: Int, info: Int, offsets: Boolean, synthetic: Boolean, gamma: Double): String =
        "tap key=$code prior=${if (prior) "yes" else "no"} why=${if (prior) "none" else whyName(why)} wordstart=${if (info and 64 != 0) 1 else 0} resumed=${if (info and (1 shl 14) != 0) 1 else 0}" +
            " offsets=${if (offsets) "yes" else "no"} synthetic=${if (synthetic) "yes" else "no"} gamma=${String.format(Locale.ROOT, "%.2f", gamma)} kdv=${dev.vibeboard.engine.decode.KeyDecision.VERSION}"

    @JvmStatic fun tap(keyboard: Keyboard, out: Key, prior: Boolean, why: Int, info: Int, extra: String = "") {
        try {
            val url = KeyPriors.urlWanted()   // an address field: no machinery, but the learned centers may decide (the line says so)
            if (!on || (!url && (!VbCollect.machinery() || Keep.isPrivate()))) return
            val sig = dev.vibeboard.collect.VbTouch.geometryFor(keyboard)?.profile?.signature
            val synthetic = sig != null && tableFor(sig) != null
            android.util.Log.d(TAG, line(out.code, prior, why, info, HitEngine.hitIdentity(keyboard) != null, synthetic, KeyPriors.gammaInEffect()) + " gsrc=" + KeyPriors.gammaSource() + extra + (if (url) " url=1 alias=" + (if (KeyPriors.aliasFor(keyboard) != null) "1" else "0") else ""))   // the source of the context weight (docs section 73)
        } catch (_: Throwable) {}
    }
}
