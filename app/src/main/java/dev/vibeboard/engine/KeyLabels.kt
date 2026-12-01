// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.view.Choreographer
import dev.vibeboard.collect.Timing
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.engine.decode.TapField
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.KeyDetector
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.MainKeyboardView
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Moving key labels ("Move key labels", one switch per mode of "Key targets"; docs/engine-decoder.md "One decision function"): the printed letter of
 * each candidate key (letters, digits, comma, period, the space bar) is drawn at the centroid of the region the decision function
 * ([TapField]) gives that key in the current state, so the labels show where the keys are now. The key backgrounds stay where they are.
 *
 * Centroids: after every new state's prior ([KeyViz.changed] is the hook: every state change and every published prior), a coarse raster of the decision
 * function over the keyboard (a ninth of a key width; the printed key of every raster point computed once per keyboard; the same function a tap gets, through [KeyPriors.Snapshot.field]) on a low-priority thread gives each key's
 * region centroid minus the centroid of its printed cell in the same raster, i.e. the offset by which its label moves. Never on the touch path; a
 * newer state replaces a computation not yet started. No prior for the state (field start, password and other fields where the machinery is off, the
 * setting off): the offsets go to zero; while a new state's prior is computing the last offsets stay.
 *
 * Drawing (main thread): the keyboard view asks [offset] while drawing a key's label; the label moves from where it is towards the target over a few
 * frames ([FRAMES]) and is kept inside its own printed cell, clear of the hint letters at its top right and the popup hint at its bottom right ([place]):
 * labels can never overlap each other (each stays inside its own cell) and never leave the keyboard.
 */
object KeyLabels {
    /** the switch of the live mode */
    @Volatile @JvmField var enabled = false
    /** labels move now: the switch, or the key shapes drive them ([shapeTargets]: "Key borders" with moving shapes puts each label in the middle of its shape) */
    @Volatile @JvmField var on = false
    @Volatile private var shaped = false
    /** the raster step: a ninth of a key width (12 px on a phone of 1080 px), at least 3 px */
    const val STEP_PER_KEY = 9
    fun stepOf(keyboard: Keyboard): Int = maxOf(3, keyboard.mMostCommonKeyWidth / STEP_PER_KEY)
    /** frames over which a label moves to its new place (about 35 ms at 60 Hz; every frame redraws the whole keyboard view, so few) */
    const val FRAMES = 2

    @JvmStatic fun setEnabled(on: Boolean) {
        enabled = on
        this.on = on || shaped
        if (!on) post { liveSet(null, null) }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private fun post(r: () -> Unit) { try { main.post(r) } catch (_: Throwable) {} }
    private val executor by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "vb-key-labels").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } } }
    private val generation = AtomicInteger()

    // main thread only
    private var viewRef: WeakReference<MainKeyboardView>? = null
    private var targetSig: String? = null
    private var target = HashMap<Int, FloatArray>()
    private val current = HashMap<Int, FloatArray>()
    private var framesLeft = 0
    private var computedState = -1L
    private var computedAcro = false   // the labels were computed for a word that was acronym-like (the reduced context weight)
    private var lastSnap: KeyPriors.Snapshot? = null
    private var computedSig: String? = null
    private var computedZero = false
    private var computedMode: dev.vibeboard.engine.decode.TapMode? = null
    /** the keys whose printed middle another key's region covers in the state drawn now (main thread; their labels are dimmed) */
    @Volatile private var covered: Set<Int> = emptySet()
    @JvmStatic fun isCovered(view: Any, key: Key): Boolean = covered.isNotEmpty() && view === viewRef?.get() && VbTouch.mapKey(key.code) in covered
    private val out = FloatArray(2)

    /** the main keyboard view draws (main thread): it is the view whose labels move */
    @JvmStatic fun attach(view: MainKeyboardView) { if (viewRef?.get() !== view) viewRef = WeakReference(view) }

    /** a state changed or a prior was published (any thread) */
    @JvmStatic fun changed() { if (enabled || current.isNotEmpty()) post { request() } }

    /** whether labels may move on [keyboard] now: the switch, a field where the machinery runs (so a prior can exist), an alphabet layout */
    @JvmStatic fun wanted(keyboard: Keyboard): Boolean = enabled && KeyPriors.wanted() && KeyPriors.applicable(keyboard)

    /** the target offsets for [keyboard] now, recomputed if the state moved on (main thread) */
    private fun request() {
        if (shaped) return
        val view = viewRef?.get() ?: return
        val keyboard = view.keyboard ?: return
        if (!wanted(keyboard)) { liveSet(null, null); return }
        val g = try { VbTouch.geometryFor(keyboard) } catch (_: Throwable) { null } ?: run { liveSet(null, null); return }
        val sig = g.profile.signature
        val st = KeyPriors.currentState()
        var snap = KeyPriors.snapshotFor(st, sig)
        val acroNow = KeyPriors.acroNow(keyboard)
        // the weight flipped (second Shift capital, Caps Lock, the word ended) and the prior of the new state is not there yet: move the labels at once from the last prior; the prior's publication asks again
        var stale = false
        if (snap == null && acroNow != computedAcro) lastSnap?.let { if (it.signature == sig) { snap = it; stale = true } }
        snap?.let { if (!stale) lastSnap = it }
        // no prior for this state: one is computing (keep the labels where they are), or none will come: then the same decision function without
        // context (KeyPriors.zeroField), or the printed places if there is none
        val zero = if (snap != null) null else {
            if (!KeyPriors.paused && KeyPriors.whyNotReady() !in NO_PRIOR_COMING) return   // paused: none will come
            val tz = android.os.SystemClock.uptimeMillis(); val zf = KeyPriors.zeroFor(keyboard); android.util.Log.d("VbKeyLabels", "zero field in ${android.os.SystemClock.uptimeMillis() - tz} ms on the main thread")
            zf ?: run { liveSet(null, null); return }
        }
        if (st == computedState && sig == computedSig && (zero != null) == computedZero && KeyPriors.mode == computedMode && acroNow == computedAcro) return
        computedMode = KeyPriors.mode
        computedState = if (stale) -1L else st; computedSig = sig; computedZero = zero != null; computedAcro = acroNow
        val gen = generation.incrementAndGet()
        val mode = KeyPriors.mode
        val dx = view.keyDetectorCorrectionX(); val dy = view.keyDetectorCorrectionY()
        executor.execute {
            if (generation.get() != gen) return@execute
            val t0 = System.nanoTime()
            val cpu0 = dev.vibeboard.collect.Cpu.begin()
            val fld = try { zero ?: snap!!.field(mode, KeyPriors.touchTail, acroNow) } catch (_: Throwable) { null }
            val res = try { if (fld == null) null else centroids(keyboard, fld, dx, dy) } catch (_: Throwable) { null }
            val cov = try { if (fld == null || zero != null) emptySet() else coveredOf(keyboard, fld, dx, dy) } catch (_: Throwable) { emptySet<Int>() }
            dev.vibeboard.collect.Cpu.end(dev.vibeboard.collect.Cpu.Stage.KEY_LABELS, cpu0)
            try { Timing.recordHist("key_label_centroids", (System.nanoTime() - t0) / 1e6f, 1) } catch (_: Throwable) {}
            if (res != null && generation.get() == gen) post { if (generation.get() == gen) { liveCovered = cov; liveSet(sig, res) } }
        }
    }

    private val NO_PRIOR_COMING = intArrayOf(KeyPriors.WHY_FIELD, KeyPriors.WHY_NO_TAPS, KeyPriors.WHY_FAILED, KeyPriors.WHY_GEOMETRY)

    /** the letter keys whose printed middle (the centroid of their printed cell in the raster) [field] gives to another key: covered right now */
    fun coveredOf(keyboard: Keyboard, field: TapField, cx: Int, cy: Int): Set<Int> {
        val g = gridOf(keyboard, cx, cy)
        val out = HashSet<Int>()
        for ((code, p) in g.printed) {
            if (p[0] <= 0 || !field.isCandidate(code) || !Character.isLetter(code)) continue
            if (field.decide(p[1] / p[0] + cx, p[2] / p[0] + cy, code) != code) out.add(code)
        }
        return out
    }

    /**
     * Per mapped key code, the offset (px; x, y) from the centroid of its printed cell to the centroid of its region under [field], on a raster of a ninth of a key width px raster of
     * [keyboard] (view px; the touch is view + ([cx], [cy]), the key detector's correction). Keys whose region is empty keep offset 0. Any thread.
     */
    fun centroids(keyboard: Keyboard, field: TapField, cx: Int, cy: Int): HashMap<Int, FloatArray> {
        val g = gridOf(keyboard, cx, cy)
        // per code: [n, sum x, sum y] of the points the function gives it; the printed sums are the grid's own
        val sums = HashMap<Int, DoubleArray>()
        for (i in 0 until g.n) {
            val pc = g.code[i]
            if (!field.isCandidate(pc)) continue
            val d = field.decide((g.x[i] + cx).toDouble(), (g.y[i] + cy).toDouble(), pc)
            val s = sums[d] ?: DoubleArray(3).also { sums[d] = it }
            s[0] += 1.0; s[1] += g.x[i].toDouble(); s[2] += g.y[i].toDouble()
        }
        val res = HashMap<Int, FloatArray>()
        for ((code, s) in sums) {
            val p = g.printed[code] ?: continue
            if (s[0] <= 0 || p[0] <= 0) continue
            res[code] = floatArrayOf((s[1] / s[0] - p[1] / p[0]).toFloat(), (s[2] / s[0] - p[2] / p[0]).toFloat())
        }
        return res
    }

    /** the raster points of one keyboard with their printed key (computed once per keyboard and correction: the layout does not change) */
    private class Grid(val keyboard: Keyboard, val cx: Int, val cy: Int, val n: Int, val x: IntArray, val y: IntArray, val code: IntArray,
                       val printed: HashMap<Int, DoubleArray>)
    @Volatile private var grid: Grid? = null

    private fun gridOf(keyboard: Keyboard, cx: Int, cy: Int): Grid {
        grid?.let { if (it.keyboard === keyboard && it.cx == cx && it.cy == cy) return it }
        val w = keyboard.mOccupiedWidth; val h = keyboard.mOccupiedHeight
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>(); val cs = ArrayList<Int>()
        val printed = HashMap<Int, DoubleArray>()
        val step = stepOf(keyboard)
        var y = step / 2
        while (y < h) {
            var x = step / 2
            while (x < w) {
                val stock = KeyDetector.stockKeyAt(keyboard, x + cx, y + cy)
                if (stock != null) {
                    val pc = VbTouch.mapKey(stock.code)
                    // only letters, digits, the space bar, comma and period can change hands; every other key keeps its cell
                    if (Character.isLetterOrDigit(pc) || pc == 32 || pc == ','.code || pc == '.'.code) {
                        xs.add(x); ys.add(y); cs.add(pc)
                        val p = printed[pc] ?: DoubleArray(3).also { printed[pc] = it }
                        p[0] += 1.0; p[1] += x.toDouble(); p[2] += y.toDouble()
                    }
                }
                x += step
            }
            y += step
        }
        return Grid(keyboard, cx, cy, xs.size, xs.toIntArray(), ys.toIntArray(), cs.toIntArray(), printed).also { grid = it }
    }

    // ---- "Long-press symbols use": while a long press lasts the letters show the rule's positions (SymbolPos.hold), then return to the live ones

    /** the live targets and covered keys (what the state asks for), kept while a long press shows the rule's picture */
    private var holding = false
    private var liveSig: String? = null
    private var liveTarget = HashMap<Int, FloatArray>()
    private var liveCovered: Set<Int> = emptySet()
    /** when the last switch of the letters was asked for (uptime ms; 0: its timing was logged) */
    private var holdLog = 0L

    /** the live targets are new (main thread): drawn at once unless a long press is showing the rule's picture */
    private fun liveSet(sig: String?, t: HashMap<Int, FloatArray>?) {
        liveSig = sig; liveTarget = t ?: HashMap()
        if (t == null) liveCovered = emptySet()
        if (shaped) return
        if (!holding) { if (t == null) covered = emptySet() else covered = liveCovered; setTargets(sig, t) }
    }

    /**
     * A long press began or ended under "Long-press symbols use" (main thread, [SymbolPos.hold]): the letters glide (the usual [FRAMES] frames) to the context-free learned
     * positions (the cached ones, [SymbolPos.staticOffsets]; none are made at this moment) or the printed ones, and back to the live ones when it ends. Nothing to do while no
     * letter has moved.
     */
    @JvmStatic fun holdChanged() {
        if (shaped) return          // the shapes (hold pictures included) place the labels
        val h = SymbolPos.hold
        if (h != null) {
            if (!enabled && current.isEmpty()) return
            val kb = viewRef?.get()?.keyboard ?: return
            val tg: HashMap<Int, FloatArray> = when (h) { SymbolKeys.PRINTED -> HashMap(); SymbolKeys.LEARNED -> SymbolPos.staticOffsets(kb)?.let { HashMap(it) } ?: return; else -> return }
            holding = true; holdLog = SymbolPos.holdAt; covered = emptySet(); setTargets(liveSig, tg)
        } else if (holding) {
            holding = false; holdLog = SystemClock.uptimeMillis(); covered = liveCovered; setTargets(liveSig, liveTarget)
        }
    }

    /** main thread: new targets ([sig] null: back to the printed places) */
    private fun setTargets(sig: String?, t: HashMap<Int, FloatArray>?) {
        if (shaped) return
        targetSig = sig
        target = t ?: HashMap()
        if (t == null) { computedState = -1L; computedSig = null }
        framesLeft = FRAMES
        frame()
    }

    private val frameCallback = Choreographer.FrameCallback { frame() }

    /** one animation step: every label a 1/framesLeft part of the way to its target; the keys that moved are redrawn */
    private fun frame() {
        if (shaped) return
        val cpu0 = dev.vibeboard.collect.Cpu.begin()
        try { frameImpl() } finally { dev.vibeboard.collect.Cpu.end(dev.vibeboard.collect.Cpu.Stage.KEY_LABELS, cpu0) }
    }

    private fun frameImpl() {
        val view = viewRef?.get() ?: return
        val t0 = System.nanoTime()
        val keyboard = view.keyboard
        val changedCodes = HashSet<Int>()
        val codes = HashSet<Int>(current.keys); codes.addAll(target.keys)
        val k = if (framesLeft <= 1) 1f else 1f / framesLeft
        for (c in codes) {
            val tg = target[c]; val cur = current[c] ?: FloatArray(2)
            val tx = tg?.get(0) ?: 0f; val ty = tg?.get(1) ?: 0f
            val nx = cur[0] + (tx - cur[0]) * k; val ny = cur[1] + (ty - cur[1]) * k
            if (Math.abs(nx - cur[0]) >= 0.5f || Math.abs(ny - cur[1]) >= 0.5f || (k == 1f && (nx != cur[0] || ny != cur[1]))) changedCodes.add(c)
            if (tg == null && Math.abs(nx) < 0.25f && Math.abs(ny) < 0.25f) current.remove(c) else { cur[0] = nx; cur[1] = ny; current[c] = cur }
        }
        if (keyboard != null && changedCodes.isNotEmpty()) {
            for (key in keyboard.sortedKeys) if (!key.isSpacer && VbTouch.mapKey(key.code) in changedCodes) view.invalidateKey(key)
        }
        framesLeft--
        if (framesLeft > 0 && changedCodes.isNotEmpty()) try { Choreographer.getInstance().postFrameCallback(frameCallback) } catch (_: Throwable) {}
        else framesLeft = 0
        if (framesLeft <= 0 && holdLog != 0L) { android.util.Log.d("VbSymbolPos", "letters settled ${android.os.SystemClock.uptimeMillis() - holdLog} ms after the switch (${if (holding) "to the rule" else "back"}, ${changedCodes.size} moved)"); holdLog = 0L }
        try { Timing.recordHist("key_label_frame", (System.nanoTime() - t0) / 1e6f, changedCodes.size) } catch (_: Throwable) {}
    }

    /**
     * Where to draw the label of [key] (main thread, from the keyboard view's onDraw): the offset (px) from its printed place, already clamped by
     * [place]; null for none (the setting off, no offset, another keyboard). [w], [h] the key's drawn size; [lw], [lh] the label's width and height;
     * [hw], [hh] the hint label's box at the top right (0: none); [pw], [ph] the popup hint's box at the bottom right (0: none).
     */
    @JvmStatic fun offset(view: Any, key: Key, w: Float, h: Float, lw: Float, lh: Float, hw: Float, hh: Float, pw: Float, ph: Float): FloatArray? {
        if (current.isEmpty() || view !== viewRef?.get()) return null
        val c = current[VbTouch.mapKey(key.code)] ?: return null
        if (!place(c[0], c[1], w, h, lw, lh, hw, hh, pw, ph, out, !shaped)) return null
        return out
    }

    /**
     * Clamps a label offset ([dx], [dy]) for a key of size [w] x [h] whose label box is [lw] x [lh] around the key's center: the box stays inside the
     * key with a margin of 4 % of its smaller side and clear of the hint box ([hw] x [hh] at the top right) and the popup hint box ([pw] x [ph] at the
     * bottom right); first clamped into the key, then shortened along its direction until it is clear of both hints. Writes [out]; false if the
     * result is no move at all.
     */
    @JvmStatic fun place(dx: Float, dy: Float, w: Float, h: Float, lw: Float, lh: Float, hw: Float, hh: Float, pw: Float, ph: Float, out: FloatArray, inCell: Boolean = true): Boolean {
        val m = 0.04f * minOf(w, h)
        // [inCell] false (the label follows a key SHAPE, which may lie beyond the printed cell): no clamp into the cell, only the clearance from the hints below
        val maxX = if (inCell) maxOf(0f, w / 2 - lw / 2 - m) else Float.MAX_VALUE; val maxY = if (inCell) maxOf(0f, h / 2 - lh / 2 - m) else Float.MAX_VALUE
        var x = dx.coerceIn(-maxX, maxX); var y = dy.coerceIn(-maxY, maxY)
        // the area of the label box over the hint boxes: a move may never cover more of a hint than the printed place does (often 0; on keys whose
        // hint sits close to the label, a small overlap at the printed place that the label may move away from but not further into)
        fun overlap(ox: Float, oy: Float): Float {
            val l = w / 2 + ox - lw / 2; val r = w / 2 + ox + lw / 2; val t = h / 2 + oy - lh / 2; val b = h / 2 + oy + lh / 2
            var a = 0f
            if (hw > 0 && hh > 0) a += maxOf(0f, r - maxOf(l, w - hw)) * maxOf(0f, minOf(b, hh) - t)
            if (pw > 0 && ph > 0) a += maxOf(0f, r - maxOf(l, w - pw)) * maxOf(0f, b - maxOf(t, h - ph))
            return a
        }
        val base = overlap(0f, 0f)
        if (overlap(x, y) > base + 0.5f) {
            var lo = 0f; var hi = 1f
            repeat(12) { val mid = (lo + hi) / 2; if (overlap(x * mid, y * mid) <= base + 0.5f) lo = mid else hi = mid }
            x *= lo; y *= lo
        }
        out[0] = x; out[1] = y
        return x != 0f || y != 0f
    }

    /** "Hint symbols follow the letters": the hint symbol at a key's top right is drawn moved by the same amount as the letter */
    const val HINTS_FOLLOW_PREF = "vb_hints_follow_labels"
    const val HINTS_FOLLOW_DEFAULT = true
    @Volatile @JvmField var hintsFollow = HINTS_FOLLOW_DEFAULT
    private val followOut = FloatArray(2)

    /**
     * The move ([dx], [dy]) of a letter and its hint symbol together, for a key of size [w] x [h] whose hint box ([hw] x [hh], padding included) sits at the top
     * right: shortened (not bent) so that the moved box stays inside the key, with [slack] px allowed into the box's own padding. Returns a shared array (main thread).
     */
    @JvmStatic fun followDelta(dx: Float, dy: Float, w: Float, h: Float, hw: Float, hh: Float, slack: Float): FloatArray {
        val lox = hw - w; val hix = slack; val loy = -slack; val hiy = h - hh   // box left >= 0, right <= w + slack, top >= -slack, bottom <= h
        followOut[0] = dx.coerceIn(minOf(lox, 0f), maxOf(hix, 0f)); followOut[1] = dy.coerceIn(minOf(loy, 0f), maxOf(hiy, 0f))
        return followOut
    }

    /**
     * "Key borders" with moving shapes (main thread, from the keyboard view's draw pass): every label goes at once to the middle of its key's SHAPE ([t]: offset by mapped code,
     * [cov]: the keys with no region, dimmed); the labels' own pipeline stands aside while this holds ([shapesGone] ends it).
     */
    @JvmStatic fun shapeTargets(t: Map<Int, FloatArray>, cov: Set<Int>) {
        shaped = true; on = true
        current.clear(); for ((c, v) in t) current[c] = v.copyOf()
        target = HashMap(t); covered = cov; framesLeft = 0
    }

    /** the shapes no longer drive the labels: the switch's own labels return (or none) */
    @JvmStatic fun shapesGone() {
        if (!shaped) return
        shaped = false; on = enabled
        current.clear(); target = HashMap(); covered = emptySet(); framesLeft = 0; computedState = -1L; computedSig = null
        post { request(); viewRef?.get()?.invalidateAllKeys() }
    }

    /** tests */
    fun resetForTest() { shaped = false; on = false; holding = false; liveSig = null; liveTarget = HashMap(); liveCovered = emptySet(); enabled = false; hintsFollow = HINTS_FOLLOW_DEFAULT; current.clear(); covered = emptySet(); computedMode = null; target = HashMap(); framesLeft = 0; computedState = -1L; computedSig = null; viewRef = null }
    fun currentForTest(): Map<Int, FloatArray> = current
}
