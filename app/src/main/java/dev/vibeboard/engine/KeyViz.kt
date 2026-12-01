// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import dev.vibeboard.engine.decode.Decision
import dev.vibeboard.engine.decode.RegionBorders
import dev.vibeboard.engine.decode.LineArt
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.settings.Settings
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import dev.vibeboard.collect.Keys
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.KeyDetector
import helium314.keyboard.keyboard.Keyboard
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * "Show key targets (debug)" (setting [PREF], off by default): draws over the keys where each key's region is at this moment, i.e. which key a new
 * tap at every point would give, with everything that decides it: the printed cells, the personal hit regions, the space bar's edge and, with the
 * context-aware key targets on ([KeyPriors]), the prior of the current state.
 *
 * Exact by construction: every pixel's key comes from [KeyDetector.vbDecideAt], the same steps (and the same functions) as the first decision of a real
 * touch ([KeyDetector.detectHitKey]); the view only samples it, on a grid of [STEP] px and then pixel by pixel in every block whose corners disagree.
 *
 * Picture: bold lines are the borders in effect; the thin dashed lines the other rule (switch off: where the context-aware borders would be; switch
 * on: the static borders); a light fill marks the area a key gained beyond its printed cell; the first line of text names the overlay ("Key-target overlay")
 * and says what is in effect.
 *
 * Cost: with the setting off, one volatile read in the keyboard view's onDraw and in [KeyPriors]; nothing else runs. With it on, the map is computed
 * on its own low-priority thread after every input event (and when the prior for the state arrives) and drawn as one cached bitmap; onDraw never
 * waits (it draws the last finished picture of the same keyboard, or nothing). Nothing is stored or exported. In private fields (incognito,
 * no-learning, no suggestions asked for, the incognito switch) the priors run as anywhere else and the line starts "Private field: nothing kept".
 * In fields where the machinery is off
 * (password, e-mail, address, the lock screen) nothing is drawn at all (the check is the last line of [drawPicture]; a picture also carries the field it was made for, [fieldGen]).
 */
object KeyViz {
    const val PREF = "vb_show_key_targets"
    const val DEFAULT = false
    /** debug: the thin dashed lines show the model-mixed rule against the n-gram rule (the one of the two not in effect) when the word has a model prior */
    const val PREF_MODEL = "vb_show_key_targets_model"
    const val DEFAULT_MODEL = false
    @Volatile @JvmField var compareModel = DEFAULT_MODEL
    /** coarse sampling step, px */
    const val STEP = 4
    /** how long the render thread waits for the prior of a new state before it draws what a tap would get without it */
    private const val WAIT_MS = 150L

    @Volatile @JvmField var enabled = DEFAULT

    /** "Show key shapes" (user setting, on by default for a fresh install since defaults generation 3, only effective with the key targets on): thin lines at the borders of the regions in effect, no text */
    const val PREF_SHAPES = "vb_show_key_shapes"
    const val DEFAULT_SHAPES = true
    @Volatile @JvmField var shapes = DEFAULT_SHAPES
    /** debug: draw the debug overlay from the pixel-exact map (the reference, slow) instead of the borders as line work */
    const val PREF_EXACT = "vb_show_key_targets_exact"
    /** hidden: trace the lines the former way (no fit), to compare */
    const val PREF_LEGACY = "vb_shape_legacy"
    @JvmStatic fun setLegacy(on: Boolean) { if (on == RegionBorders.legacyThinning) return; RegionBorders.legacyThinning = on; picture = null; pending.set(null); last = null; if (active()) changed() }
    const val DEFAULT_EXACT = false
    @Volatile @JvmField var exactOnly = DEFAULT_EXACT
    /** "Glide between key shapes" (user setting at the end of the data screen, off by default, only with the key shapes on): the key shapes glide from the old lines to the new ones in [MOTION_MS] ms when the regions change instead of jumping */
    const val PREF_MOTION = "vb_shape_motion"
    const val DEFAULT_MOTION = false
    @Volatile @JvmField var motion = DEFAULT_MOTION
    private const val MOTION_MS = 90L

    /** whether any picture is wanted: the debug overlay or the key shapes */
    private fun active() = enabled || shapes

    /** the setting (read at the start of a field): with it on, the prior is also computed with the key targets off ([KeyPriors.preview]) */
    @JvmStatic fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        KeyPriors.preview = on
        picture = null; pending.set(null); last = null; baseCache = null
    }

    @JvmStatic fun setShapes(on: Boolean) {
        if (on == shapes) return
        shapes = on
        picture = null; pending.set(null); last = null
        if (on) changed()
    }

    // ---- the decision map (any thread)

    /** The key a new touch gets at every pixel of a [w] x [h] view: index + 1 into [keys], 0 for none. */
    class Labels(val w: Int, val h: Int, val keys: Array<Key>, val grid: IntArray) {
        fun keyAt(x: Int, y: Int): Key? {
            if (x < 0 || y < 0 || x >= w || y >= h) return null
            val i = grid[y * w + x]
            return if (i == 0) null else keys[i - 1]
        }
    }

    fun keysOf(keyboard: Keyboard): Array<Key> = keyboard.sortedKeys.filter { !it.isSpacer }.toTypedArray()

    /**
     * What does not depend on the prior, for one keyboard, set of regions and view (cached by the render thread): the printed cells ([stock],
     * [KeyDetector.stockKeyAt]) and the static decision ([static], [KeyDetector.vbDecideAt] without a prior) at EVERY pixel (both are cheap, and
     * the static regions can have features of one pixel), and per [STEP] block whether either of them changes inside it.
     */
    class Base(val keyboard: Keyboard, val hit: KeyHit?, val cx: Int, val cy: Int, val w: Int, val h: Int, val keys: Array<Key>,
               val index: IdentityHashMap<Key, Int>, val stock: Labels, val static: Labels, val nx: Int, val ny: Int, val mixed: BooleanArray,
               /** the decision function without context the static map was made with (Protected, Free), null: the hit regions or the printed cells */
               val zero: dev.vibeboard.engine.decode.TapField? = null,
               /** the address-field alias function when it decides (no zero field of its own), see [KeyPriors.aliasFor] */
               val alias: KeyPriors.AliasField? = null) {
        fun matches(keyboard: Keyboard, hit: KeyHit?, cx: Int, cy: Int, w: Int, h: Int) =
            keyboard === this.keyboard && hit === this.hit && cx == this.cx && cy == this.cy && w == this.w && h == this.h && KeyPriors.zeroFor(keyboard) === zero && (zero != null || KeyPriors.aliasFor(keyboard) === alias)
    }

    /** the key a touch at ([x], [y]) gets with no prior: the zero function or the hit regions, and in an address field the learned centers of the ordinary layout ([alias]) */
    private fun vizAt(keyboard: Keyboard, hit: KeyHit?, prior: KeyPriors.Snapshot?, zero: dev.vibeboard.engine.decode.TapField?, alias: KeyPriors.AliasField?, x: Int, y: Int): Key? {
        val s = KeyDetector.vbDecideAt(keyboard, hit, prior, zero, x, y, null) ?: return null
        if (alias == null || prior != null || zero != null) return s
        val stock = KeyDetector.stockKeyAt(keyboard, x, y) ?: return s
        return KeyPriors.decideAlias(alias, keyboard, x, y, s, stock)
    }
    private fun machineryOrUrl() = VbCollect.machinery() || KeyPriors.urlWanted() || KeyPriors.urlMove
    private fun wantedOrUrl() = KeyPriors.wanted() || KeyPriors.urlWanted()

    fun base(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, w: Int, h: Int): Base {
        val keys = keysOf(keyboard)
        val index = IdentityHashMap<Key, Int>(keys.size * 2)
        for (i in keys.indices) index[keys[i]] = i + 1
        val stock = IntArray(maxOf(0, w * h)); val static = IntArray(maxOf(0, w * h))
        val zero = KeyPriors.zeroFor(keyboard)
        val alias = if (zero == null) KeyPriors.aliasFor(keyboard) else null
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x
            val s = KeyDetector.stockKeyAt(keyboard, x + cx, y + cy)
            stock[p] = if (s == null) 0 else index[s] ?: 0
            val d = vizAt(keyboard, hit, null, zero, alias, x + cx, y + cy)
            static[p] = if (d == null) 0 else index[d] ?: 0
        }
        val nx = maxOf(0, (w + STEP - 1) / STEP); val ny = maxOf(0, (h + STEP - 1) / STEP)
        val mixed = BooleanArray(nx * ny)
        for (j in 0 until ny) for (i in 0 until nx) {
            val x0 = i * STEP; val x1 = minOf(x0 + STEP, w); val y0 = j * STEP; val y1 = minOf(y0 + STEP, h)
            val a = stock[y0 * w + x0]; val b = static[y0 * w + x0]
            var m = false
            for (y in y0 until y1) { for (x in x0 until x1) { val p = y * w + x; if (stock[p] != a || static[p] != b) { m = true; break } }; if (m) break }
            mixed[j * nx + i] = m
        }
        return Base(keyboard, hit, cx, cy, w, h, keys, index, Labels(w, h, keys, stock), Labels(w, h, keys, static), nx, ny, mixed, zero, alias)
    }

    /**
     * The decision map with the prior [prior] (null: [Base.static]): touch = view + ([Base.cx], [Base.cy]) (the key detector's correction). Every value
     * is [KeyDetector.vbDecideAt] at that pixel, or at the four corners of a [STEP] block that agree, inside which the printed cell and the static
     * decision do not change, and at whose corners the rule weighed the same two choices (its smooth inputs: the touch model's choice and the choice
     * with the prior, each an argmax of smooth scores over regions much wider than a block); a block next to one decided pixel by pixel is decided
     * pixel by pixel too, so a border that only grazes a block is not missed.
     */
    fun labels(b: Base, prior: KeyPriors.Snapshot?): Labels {
        if (prior == null) return b.static
        val w = b.w; val h = b.h; val grid = IntArray(w * h)
        if (w <= 0 || h <= 0) return Labels(w, h, b.keys, grid)
        val why = IntArray(2)
        fun at(x: Int, y: Int): Int { val k = KeyDetector.vbDecideAt(b.keyboard, b.hit, prior, x + b.cx, y + b.cy, why); return if (k == null) 0 else b.index[k] ?: 0 }
        val nx = b.nx; val ny = b.ny; val cw = nx + 1
        val xs = IntArray(nx + 1) { minOf(it * STEP, w - 1) }; val ys = IntArray(ny + 1) { minOf(it * STEP, h - 1) }
        val corner = IntArray(cw * (ny + 1)); val k0 = IntArray(cw * (ny + 1)); val k1 = IntArray(cw * (ny + 1))
        for (j in 0..ny) for (i in 0..nx) { val c = j * cw + i; corner[c] = at(xs[i], ys[j]); k0[c] = why[0]; k1[c] = why[1] }
        fun agree(c: Int, d: Int) = corner[c] == corner[d] && k0[c] == k0[d] && k1[c] == k1[d]
        val fine = BooleanArray(nx * ny)
        for (j in 0 until ny) for (i in 0 until nx) {
            val c = j * cw + i
            if (b.mixed[j * nx + i]) fine[j * nx + i] = true            // the static map has its own pixels here: no neighbors needed
            if (!agree(c, c + 1) || !agree(c, c + cw) || !agree(c, c + cw + 1)) {
                for (jj in maxOf(0, j - 1)..minOf(ny - 1, j + 1)) for (ii in maxOf(0, i - 1)..minOf(nx - 1, i + 1)) fine[jj * nx + ii] = true
            }
        }
        for (j in 0 until ny) for (i in 0 until nx) {
            val x0 = i * STEP; val x1 = minOf(x0 + STEP, w); val y0 = j * STEP; val y1 = minOf(y0 + STEP, h)
            if (!fine[j * nx + i]) { val a = corner[j * cw + i]; for (y in y0 until y1) java.util.Arrays.fill(grid, y * w + x0, y * w + x1, a) }
            else for (y in y0 until y1) for (x in x0 until x1) grid[y * w + x] = at(x, y)
        }
        return Labels(w, h, b.keys, grid)
    }

    /** one map from scratch (tests): [stockOnly] gives the printed cells */
    fun labels(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, w: Int, h: Int, stockOnly: Boolean = false): Labels {
        val b = base(keyboard, cx, cy, hit, w, h)
        return if (stockOnly) b.stock else labels(b, prior)
    }

    /** What one picture shows, also returned for tests and the legend. [reach]: how far (px) a region reaches at most beyond its printed cell. */
    class Summary(val reach: Int, val altReach: Int, val spaceReach: Int, val altSpaceReach: Int, val changedPx: Int, val altChangedPx: Int)

    class Picture(val keyboard: Keyboard, val w: Int, val h: Int, val bitmap: Bitmap?, val summary: Summary, val effective: Labels,
                  /** the line of text drawn over the view (what is in effect, and "Private field: nothing kept" where that holds) */
                  val text: String = "",
                  /** the picture as line work (the fast path): the borders in effect, the other rule's borders (dashed), the text as a small bitmap; [bitmap] is then null */
                  val eff: Path? = null, val alt: Path? = null, val textBitmap: Bitmap? = null,
                  /** the key shapes setting's picture: only the thin lines, in the theme's color */
                  val shapesOnly: Boolean = false,
                  /** when the input event that asked for this picture happened (uptime ms), and whether its latency was logged yet */
                  val eventAt: Long = 0L) {
        @Volatile var logged = false
        /** the borders this picture was drawn from (shapes), the previous picture's borders to blend from, and when the blend began (main thread; [motion]) */
        @JvmField var lines: RegionBorders? = null
        @JvmField var from: RegionBorders? = null
        @JvmField var animStart = 0L
        /** the field this picture was asked for ([fieldGen] at the request): a picture of another field is never drawn nor published */
        @JvmField var gen = -1L
        /** "Key borders" with moving shapes ([KeyBorders]): the keys' backgrounds as their regions, drawn by the keyboard view itself under the labels; no lines then */
        @JvmField var borders: KeyBorders.Shapes? = null
        fun withKeyboard(kb: Keyboard) = Picture(kb, w, h, bitmap, summary, effective, text, eff, alt, textBitmap, shapesOnly, eventAt).also { it.gen = gen; it.lines = lines; it.borders = borders }
    }

    /**
     * Counts the fields: it changes when a field starts to start ([dev.vibeboard.collect.VbCollect.fieldStarting]), when its class is set and when it
     * ends or the keyboard is hidden (main thread). A request carries the value it was made under; a picture computed for another field (a render
     * that was running while the field switched, or a request made before the new field's class was known) is dropped instead of published, and a
     * published one of another field is not drawn.
     */
    @Volatile @JvmField var fieldGen = 0L

    /** a field started, ended or got its class: nothing computed so far belongs to the field that follows (main thread) */
    @JvmStatic fun fieldChanged() {
        fieldGen++
        picture = null; pending.set(null); last = null; heldFor = -1L
    }

    /** whether a field is open: from its class being known ([fieldOpened]) to its end, the hiding of the keyboard or the start of the next one ([fieldClosed]); between fields nothing is drawn, whatever class the last field had */
    @Volatile @JvmField var fieldOpen = false

    /** a field started to start (onStartInput), ended or the keyboard was hidden: nothing is shown until the next field's class is known (main thread) */
    @JvmStatic fun fieldClosed() { fieldOpen = false; fieldChanged() }

    /** the class of the new field is known (end of [dev.vibeboard.collect.VbCollect.startField], main thread) */
    @JvmStatic fun fieldOpened() { fieldChanged(); fieldOpen = true }

    /** whether a picture made for field [gen] may be published or drawn now: a field is open, it is the one the picture was made for and it has the machinery */
    @JvmStatic fun mayShow(gen: Long, machinery: Boolean) = machinery && fieldOpen && gen == fieldGen

    /** the overlay's text laid out: [lines] at text size [size] px, the widest being [width] px */
    class TextLayout(val lines: List<String>, val size: Float, val width: Float)

    /**
     * The overlay's text line fitted into [maxW] px ([measure]: width of a string at a text size): one line at the largest size from 22 down to 12 px that
     * fits; if even 12 px is too wide, two lines (split at the " | " or ", " or space nearest the middle) at the largest size that fits both, so that
     * nothing is cut off at the right edge. As a last resort a line that still does not fit is cut with an ellipsis.
     */
    fun layoutText(text: String, maxW: Float, measure: (String, Float) -> Float): TextLayout {
        var size = 22f
        while (size > 12f && measure(text, size) > maxW) size -= 1f
        if (measure(text, size) <= maxW) return TextLayout(listOf(text), size, measure(text, size))
        val mid = text.length / 2
        var cut = -1; var sepUsed = " "
        for (sep in listOf(" | ", "; ", ", ", " ")) {
            var best = -1
            var i = text.indexOf(sep)
            while (i >= 0) { if (best < 0 || Math.abs(i - mid) < Math.abs(best - mid)) best = i; i = text.indexOf(sep, i + 1) }
            if (best > 0) { cut = best; sepUsed = sep; break }
        }
        val keep = if (sepUsed == "; " || sepUsed == ", ") 1 else 0     // the punctuation stays at the end of the first line
        val a = if (cut > 0) text.substring(0, cut + keep) else text.substring(0, mid)
        val b = if (cut > 0) text.substring(cut + sepUsed.length) else text.substring(mid)
        size = 22f
        while (size > 12f && maxOf(measure(a, size), measure(b, size)) > maxW) size -= 1f
        fun fit(s: String): String { var t = s; while (t.length > 1 && measure(t, size) > maxW) t = t.dropLast(2) + "…"; return t }
        val lines = listOf(fit(a), fit(b))
        return TextLayout(lines, size, lines.maxOf { measure(it, size) })
    }

    /** a light fill on the area a key gained beyond its printed cell (the border lines say which key it went to) */
    private const val GAINED = 0x40FFFFFF
    private const val BOLD = 0xFFFF2BD6.toInt()
    private const val THIN = 0xFF00E5FF.toInt()
    private const val LIMIT = 200

    /** steps along the four axes from (x, y) to the nearest pixel of [g] labeled [target] (Int.MAX_VALUE: none within [LIMIT]) */
    private fun axisDist(g: IntArray, w: Int, h: Int, x: Int, y: Int, target: Int): Int {
        var best = Int.MAX_VALUE
        for (d in 1..LIMIT) {
            if (d >= best) break
            if ((x + d < w && g[y * w + x + d] == target) || (x - d >= 0 && g[y * w + x - d] == target) ||
                (y + d < h && g[(y + d) * w + x] == target) || (y - d >= 0 && g[(y - d) * w + x] == target)) best = d
        }
        return best
    }

    fun ruleKeys(keys: Array<Key>): BooleanArray = BooleanArray(keys.size + 1) { i ->
        i > 0 && VbTouch.mapKey(keys[i - 1].code).let { Keys.isAlignable(it) || it == 32 || it == 44 || it == 46 }   // the candidates of the decision function
    }

    /** reach of [eff] beyond the printed cells [stock] (max px into another key's printed cell), and that of the space bar; marks tints into [px] if given */
    private fun reach(stock: Labels, eff: Labels, rule: BooleanArray, space: Int, px: IntArray?): IntArray {
        val w = stock.w; val h = stock.h; var maxR = 0; var maxS = 0; var n = 0
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x; val e = eff.grid[p]; val s = stock.grid[p]
            if (e == s || e == 0 || s == 0 || !(rule[e] || rule[s])) continue
            n++
            val dA = axisDist(stock.grid, w, h, x, y, e)          // into the printed cell of the key that lost it, from the gaining key's printed cell
            if (dA != Int.MAX_VALUE) { if (dA > maxR) maxR = dA; if (e == space && dA > maxS) maxS = dA }
            if (px != null) px[p] = GAINED
        }
        return intArrayOf(maxR, maxS, n)
    }

    private fun borders(l: Labels, rule: BooleanArray, px: IntArray, color: Int, dashed: Boolean) {
        val w = l.w; val h = l.h; val g = l.grid
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x; val a = g[p]
            val right = x + 1 < w && g[p + 1] != a && (rule[a] || rule[g[p + 1]])
            val down = y + 1 < h && g[p + w] != a && (rule[a] || rule[g[p + w]])
            if (!right && !down) continue
            if (dashed) { if (((x + y) / 6) % 2 == 0) px[p] = color }
            else { px[p] = color; if (right) px[p + 1] = color; if (down) px[p + w] = color }
        }
    }

    /** the picture for one state (render thread) */
    fun render(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, priorInEffect: Boolean, priorExpected: Boolean, w: Int, h: Int,
               privateField: Boolean = dev.vibeboard.collect.Keep.isPrivate() && dev.vibeboard.collect.VbCollect.machinery(), eventAt: Long = 0L): Picture {
        val b = baseCache?.takeIf { it.matches(keyboard, hit, cx, cy, w, h) } ?: base(keyboard, cx, cy, hit, w, h).also { baseCache = it }
        val keys = b.keys
        val rule = ruleKeys(keys)
        var space = 0
        for (i in keys.indices) if (VbTouch.mapKey(keys[i].code) == 32 && (space == 0 || keys[i].width > keys[space - 1].width)) space = i + 1
        val stock = b.stock
        val eff = labels(b, if (priorInEffect) prior else null)
        // the other rule: static vs context-aware, or (selected, a model prior there) the model-mixed vs the n-gram rule, through the same decision function
        val modelAlt = if (compareModel && priorInEffect) prior?.modelOther() else null
        val alt = if (prior == null) null else labels(b, modelAlt ?: if (priorInEffect) null else prior)
        val px = IntArray(w * h)
        val r = reach(stock, eff, rule, space, px)
        val ra = if (alt == null) intArrayOf(0, 0, 0) else reach(stock, alt, rule, space, null)
        if (alt != null) borders(alt, rule, px, THIN, dashed = true)
        borders(eff, rule, px, BOLD, dashed = false)
        val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bm.setPixels(px, 0, w, 0, 0, w, h)
        val kw = maxOf(1, keyboard.mMostCommonKeyWidth)
        fun f(v: Int) = "%dpx (%.2f key)".format(v, v.toDouble() / kw)
        val on = KeyPriors.mode.name + (if (KeyLabels.enabled) " (labels move)" else "")
        // what the "static" decision is (no prior): the personal hit regions when they are on, else the printed keys
        val stat = if (b.zero != null) "the same function without context" else if (hit != null) "your personal hit regions (used when no context is ready)" else "printed keys"
        val mode = (if (privateField) "Private field: nothing kept; " else "") + when {
            KeyPriors.paused && prior == null -> "Key targets $on, key resizing paused: $stat in effect"
            modelAlt != null && prior!!.modelLive -> "Key targets $on, model-mixed in effect; dashed: n-gram only"
            modelAlt != null -> "Key targets $on, n-gram context in effect; dashed: model-mixed"
            priorInEffect && prior != null && compareModel -> "Key targets $on, context in effect; no model prior for this word; dashed: $stat"
            priorInEffect && prior != null -> "Key targets $on, context in effect; dashed: $stat"
            priorInEffect -> "Key targets $on, no prior for this state: $stat in effect"
            prior != null -> "Key targets OFF: $stat in effect; dashed: ${KeyPriors.mode.name}"
            priorExpected -> "Key targets OFF; no prior for this state"
            else -> "No prior in this field: $stat"
        }
        // the text is drawn over the top of the view (the number row or the top padding); one short line: the mode, then the reach figures
        val fw = try { prior?.field(KeyPriors.mode) ?: b.zero } catch (_: Throwable) { null }   // the decision function's shared touch widths (across, up and down)
        val text = "Key-target overlay: $mode" + KeyPriors.gammaNote() + (if (fw != null) " (widths %.2f x %.2f key)".format(fw.sigma, fw.sigmaY) else "") + " | bold = in effect now: reach ${f(r[0])}, space ${f(r[1])}" + (if (alt != null) "; dashed: reach ${f(ra[0])}, space ${f(ra[1])}" else "")
        try {
            val c = Canvas(bm)
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            val lay = layoutText(text, (w - 12).toFloat()) { s, size -> tp.textSize = size; tp.measureText(s) }
            tp.textSize = lay.size
            val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
            c.drawRect(0f, 0f, minOf(w.toFloat(), lay.width + 12f), lay.size * lay.lines.size + 7f, bg)
            for ((i, line) in lay.lines.withIndex()) c.drawText(line, 6f, lay.size * (i + 1) + 1f, tp)
        } catch (_: Throwable) {}
        return Picture(keyboard, w, h, bm, Summary(r[0], ra[0], r[1], ra[1], r[2], ra[2]), eff, text, eventAt = eventAt)
    }

    // ---- the fast path: the borders as line work (RegionBorders), drawn as paths; the pixel-exact picture above stays as the reference

    /** the keys of a keyboard as the regions see them, for the last keyboard (render thread) */
    internal class KeyIndex(val keyboard: Keyboard, val keys: Array<Key>, val index: IdentityHashMap<Key, Int>, val rule: BooleanArray, val space: Int)
    @Volatile private var keyIndexCache: KeyIndex? = null
    private fun keyIndex(keyboard: Keyboard): KeyIndex {
        keyIndexCache?.let { if (it.keyboard === keyboard) return it }
        val keys = keysOf(keyboard)
        val index = IdentityHashMap<Key, Int>(keys.size * 2)
        for (i in keys.indices) index[keys[i]] = i + 1
        var space = 0
        for (i in keys.indices) if (VbTouch.mapKey(keys[i].code) == 32 && (space == 0 || keys[i].width > keys[space - 1].width)) space = i + 1
        return KeyIndex(keyboard, keys, index, ruleKeys(keys), space).also { keyIndexCache = it }
    }

    /** the real decision of a new touch at view pixel (x, y) with [prior] (null: none in play) as a label: index + 1 into the keys, 0 for none */
    internal fun decider(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, ki: KeyIndex, printed: Boolean = false): Decision {
        if (printed) return Decision { x, y -> val k = KeyDetector.stockKeyAt(keyboard, x + cx, y + cy); if (k == null) 0 else ki.index[k] ?: 0 }   // a long press under "printed keys"
        val zero = KeyPriors.zeroFor(keyboard)
        val alias = if (zero == null && prior == null) KeyPriors.aliasFor(keyboard) else null
        return Decision { x, y -> val k = vizAt(keyboard, hit, prior, zero, alias, x + cx, y + cy); if (k == null) 0 else ki.index[k] ?: 0 }
    }

    /** The borders of the regions of [KeyDetector.vbDecideAt] with [prior] as line work (view px), traced from the decision function itself. Borders against "no key" (the margins of the keyboard) are not drawn. */
    fun borders(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, w: Int, h: Int, printed: Boolean = false): RegionBorders {
        val ki = keyIndex(keyboard)
        val n = ki.keys.size
        val sx = IntArray(n) { (ki.keys[it].hitBox.centerX() - cx).coerceIn(0, maxOf(0, w - 1)) }
        val sy = IntArray(n) { (ki.keys[it].hitBox.centerY() - cy).coerceIn(0, maxOf(0, h - 1)) }
        return RegionBorders.trace(w, h, sx, sy, { a, b -> a != 0 && b != 0 && (ki.rule[a] || ki.rule[b]) }, (keyboard.mMostCommonKeyWidth * 9 / 20).coerceIn(6, 48), decider(keyboard, cx, cy, hit, prior, ki, printed))
    }

    /** the self-check of a fast result: random short segments whose ends are decided differently must cross a drawn line; the number that do not */
    private fun selfCheck(b: RegionBorders, keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, printed: Boolean = false): Int {
        val ki = keyIndex(keyboard)
        return RegionBorders.verify(b, SELF_CHECKS, System.nanoTime(), { a, c -> a != 0 && c != 0 && (ki.rule[a] || ki.rule[c]) }, decider(keyboard, cx, cy, hit, prior, ki, printed))
    }
    private const val SELF_CHECKS = 60

    /** the reach of the regions beyond the printed cells, from the lines: px (max over the border's points of the distance into a printed cell it gained) and that of the space bar */
    private fun reachOfLines(b: RegionBorders, ki: KeyIndex, keyboard: Keyboard, cx: Int, cy: Int): IntArray {
        var maxR = 0; var maxS = 0
        for (l in b.lines) {
            for (i in 0 until l.size) {
                var k = 0
                val steps = if (i + 1 < l.size) maxOf(1, (Math.hypot((l.xs[i + 1] - l.xs[i]).toDouble(), (l.ys[i + 1] - l.ys[i]).toDouble()) / 8.0).toInt()) else 1
                while (k < steps) {
                    val t = if (steps == 1) 0f else k.toFloat() / steps
                    val x = if (i + 1 < l.size) l.xs[i] + (l.xs[i + 1] - l.xs[i]) * t else l.xs[i]
                    val y = if (i + 1 < l.size) l.ys[i] + (l.ys[i + 1] - l.ys[i]) * t else l.ys[i]
                    k++
                    val st = KeyDetector.stockKeyAt(keyboard, Math.round(x) + cx, Math.round(y) + cy) ?: continue
                    val si = ki.index[st] ?: continue
                    val e = if (si == l.a) l.b else if (si == l.b) l.a else continue
                    if (e <= 0 || !(ki.rule[e] || ki.rule[si])) continue
                    val r = ki.keys[e - 1].hitBox
                    val px = Math.round(x) + cx; val py = Math.round(y) + cy
                    val d = maxOf(maxOf(r.left - px, px - (r.right - 1), 0), maxOf(r.top - py, py - (r.bottom - 1), 0))
                    if (d > maxR) maxR = d
                    if (e == ki.space && d > maxS) maxS = d
                }
            }
        }
        return intArrayOf(maxR, maxS)
    }

    private fun pathOf(b: RegionBorders): Path {
        val p = Path()
        for (l in b.lines) addCurve(p, l.xs, l.ys, l.size)
        return p
    }

    /** a smooth curve through the vertices (straight where they are collinear, crisp at corners: [LineArt.curve]) added to [p]; trace coordinates are pixel centers, the canvas's pixel corners: +0.5 */
    private fun addCurve(p: Path, xs: FloatArray, ys: FloatArray, n: Int) {
        val c = LineArt.curve(xs, ys, n, 0.5f, 0.5f)
        if (c.isEmpty()) return
        p.moveTo(c[0], c[1])
        var k = 2
        while (k + 5 < c.size) { p.cubicTo(c[k], c[k + 1], c[k + 2], c[k + 3], c[k + 4], c[k + 5]); k += 6 }
    }

    /** pictures made by the fast path, and those whose self-check failed (then the pixel-exact picture is drawn instead) */
    val fastPictures = java.util.concurrent.atomic.AtomicInteger()
    val fastFailed = java.util.concurrent.atomic.AtomicInteger()
    /** the last trace: ms and calls of the decision function (debug, tests) */
    @Volatile var lastTraceMs = 0f
    @Volatile var lastTraceCalls = 0
    /** the last trace's shape: lines, vertices, and for the letter-to-letter lines that are straight to within 2 px: how many and their largest and mean deviation from the chord (debug log) */
    @Volatile var lastStat = ""

    private fun straightStat(b: RegionBorders, ki: KeyIndex): String {
        var n = 0; var worst = 0.0; var sum = 0.0; var v = 0
        for (l in b.lines) {
            v += l.size
            val ka = ki.keys.getOrNull(l.a - 1)?.code ?: continue; val kb = ki.keys.getOrNull(l.b - 1)?.code ?: continue
            if (l.size < 2 || !Character.isLetter(ka) || !Character.isLetter(kb)) continue
            val dx = (l.xs[l.size - 1] - l.xs[0]).toDouble(); val dy = (l.ys[l.size - 1] - l.ys[0]).toDouble(); val len = Math.hypot(dx, dy); if (len < 1e-6) continue
            var d = 0.0
            for (i in 1 until l.size - 1) d = maxOf(d, Math.abs(-dy * (l.xs[i] - l.xs[0]) + dx * (l.ys[i] - l.ys[0])) / len)
            if (d >= 2.0) continue
            n++; sum += d; if (d > worst) worst = d
        }
        return "shape ${b.lines.size} lines ${v} vertices, $n straight letter lines: chord deviation max %.2f mean %.3f px".format(worst, if (n > 0) sum / n else 0.0)
    }

    /**
     * The picture for one state from the borders as line work (render thread), or null if the trace hit a limit or failed its self-check (the caller then
     * draws [render]). [shapesOnly]: the key shapes setting: only the lines in effect, no text.
     */
    fun renderFast(keyboard: Keyboard, cx: Int, cy: Int, hit: KeyHit?, prior: KeyPriors.Snapshot?, priorInEffect: Boolean, priorExpected: Boolean, w: Int, h: Int,
                   shapesOnly: Boolean = false, eventAt: Long = 0L, printed: Boolean = false,
                   look: KeyBorders.Look? = null, padL: Int = 0, padT: Int = 0,
                   privateField: Boolean = dev.vibeboard.collect.Keep.isPrivate() && dev.vibeboard.collect.VbCollect.machinery()): Picture? {
        if (w <= 0 || h <= 0) return null
        val t0 = System.nanoTime()
        val ki = keyIndex(keyboard)
        if (look != null && shapesOnly) {      // "Key borders" with moving shapes: the keys' backgrounds as their regions (KeyBorders), no lines
            val sh = KeyBorders.build(keyboard, ki, hit, if (priorInEffect) prior else null, w, h, padL, padT, printed, look)
            lastTraceMs = (System.nanoTime() - t0) / 1e6f; lastStat = "borders " + (sh?.outlines?.size ?: -1) + " outlines (" + KeyBorders.phases + ")"
            if (sh == null) { fastFailed.incrementAndGet(); return null }
            fastPictures.incrementAndGet()
            return Picture(keyboard, w, h, null, Summary(0, 0, 0, 0, 0, 0), Labels(0, 0, ki.keys, IntArray(0)), "", null, null, null, true, eventAt).also { it.borders = sh }
        }
        val effPrior = if (priorInEffect) prior else null
        val eff = borders(keyboard, cx, cy, hit, effPrior, w, h, printed)
        lastTraceMs = (System.nanoTime() - t0) / 1e6f; lastTraceCalls = eff.evals; lastStat = straightStat(eff, ki)
        if (!eff.complete || selfCheck(eff, keyboard, cx, cy, hit, effPrior, printed) > 0 || eff.lines.isEmpty()) { fastFailed.incrementAndGet(); return null }
        val empty = Labels(0, 0, ki.keys, IntArray(0))
        if (shapesOnly) { fastPictures.incrementAndGet(); return Picture(keyboard, w, h, null, Summary(0, 0, 0, 0, 0, 0), empty, "", pathOf(eff), null, null, true, eventAt).also { it.lines = eff } }
        // the other rule: static vs context-aware, or (selected, a model prior there) the model-mixed vs the n-gram rule, through the same decision function
        val modelAlt = if (compareModel && priorInEffect) prior?.modelOther() else null
        val altPrior = modelAlt ?: if (priorInEffect) null else prior
        val alt = if (prior == null) null else borders(keyboard, cx, cy, hit, altPrior, w, h)
        if (alt != null && (!alt.complete || selfCheck(alt, keyboard, cx, cy, hit, altPrior) > 0)) { fastFailed.incrementAndGet(); return null }
        val r = reachOfLines(eff, ki, keyboard, cx, cy)
        val ra = if (alt == null) intArrayOf(0, 0) else reachOfLines(alt, ki, keyboard, cx, cy)
        val kw = maxOf(1, keyboard.mMostCommonKeyWidth)
        fun f(v: Int) = "%dpx (%.2f key)".format(v, v.toDouble() / kw)
        val on = KeyPriors.mode.name + (if (KeyLabels.enabled) " (labels move)" else "")
        val zero = KeyPriors.zeroFor(keyboard)
        val alias = if (zero == null && prior == null) KeyPriors.aliasFor(keyboard) else null
        val stat = if (zero != null) "the same function without context" else if (alias != null) "the learned key centers without context (address field)" else if (hit != null) "your personal hit regions (used when no context is ready)" else "printed keys"
        val mode = (if (privateField) "Private field: nothing kept; " else "") + when {
            printed -> "Long press using the printed keys: the printed cells"
            KeyPriors.paused && prior == null -> "Key targets $on, key resizing paused: $stat in effect"
            modelAlt != null && prior!!.modelLive -> "Key targets $on, model-mixed in effect; dashed: n-gram only"
            modelAlt != null -> "Key targets $on, n-gram context in effect; dashed: model-mixed"
            priorInEffect && prior != null && compareModel -> "Key targets $on, context in effect; no model prior for this word; dashed: $stat"
            priorInEffect && prior != null -> "Key targets $on, context in effect; dashed: $stat"
            priorInEffect -> "Key targets $on, no prior for this state: $stat in effect"
            prior != null -> "Key targets OFF: $stat in effect; dashed: ${KeyPriors.mode.name}"
            priorExpected -> "Key targets OFF; no prior for this state"
            else -> "No prior in this field: $stat"
        }
        val fw = try { prior?.field(KeyPriors.mode) ?: zero ?: alias?.field } catch (_: Throwable) { null }
        val text = "Key-target overlay (lines): $mode" + KeyPriors.gammaNote() + (if (fw != null) " (widths %.2f x %.2f key)".format(fw.sigma, fw.sigmaY) else "") + " | bold = in effect now: reach ${f(r[0])}, space ${f(r[1])}" + (if (alt != null) "; dashed: reach ${f(ra[0])}, space ${f(ra[1])}" else "")
        var tb: Bitmap? = null
        try {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = themeText() }
            val lay = layoutText(text, (w - 12).toFloat()) { s, size -> tp.textSize = size; tp.measureText(s) }
            tp.textSize = lay.size
            val bw = minOf(w, lay.width.toInt() + 12); val bh = (lay.size * lay.lines.size + 7f).toInt()
            tb = Bitmap.createBitmap(maxOf(1, bw), maxOf(1, bh), Bitmap.Config.ARGB_8888)
            val c = Canvas(tb)
            c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), Paint().apply { color = themeBack() })
            for ((i, line) in lay.lines.withIndex()) c.drawText(line, 6f, lay.size * (i + 1) + 1f, tp)
        } catch (_: Throwable) {}
        fastPictures.incrementAndGet()
        return Picture(keyboard, w, h, null, Summary(r[0], ra[0], r[1], ra[1], 0, 0), empty, text, pathOf(eff), alt?.let { pathOf(it) }, tb, false, eventAt)
    }

    /** the theme's colors for the overlay (the fast path): its text in the key text color on the key color, the bold lines in the key text color, the dashed ones in the action key's color (not the pixel reference) */
    private fun themeText(): Int = try { Settings.getValues().mColors.get(ColorType.KEY_TEXT) or (0xFF shl 24) } catch (_: Throwable) { Color.WHITE }
    private fun themeBack(): Int = try { (Settings.getValues().mColors.get(ColorType.KEY_BACKGROUND) and 0x00FFFFFF) or (0xE0 shl 24) } catch (_: Throwable) { Color.argb(170, 0, 0, 0) }
    private var overlayColors: Any? = null

    private val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = BOLD; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = THIN; pathEffect = DashPathEffect(floatArrayOf(9f, 7f), 0f) }
    /** the key shapes: thin, in the theme's text color (HeliBoard has no separate key-border color) at about 40 % */
    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private var shapeColors: Any? = null
    private const val SHAPE_ALPHA = 0x66

    // ---- requests (main thread), the render thread, drawing

    private class Req(val view: WeakReference<View>, val keyboard: Keyboard, val signature: String?, val cx: Int, val cy: Int, val hit: KeyHit?,
                      val state: Long, val inEffect: Boolean, val expected: Boolean, val w: Int, val h: Int, val shapesOnly: Boolean = false, val eventAt: Long = 0L,
                      /** [fieldGen] when the request was made */
                      val gen: Long = 0L,
                      /** a picture of the rule of a long press ([SymbolPos.hold]) instead of the live one */
                      val hold: SymbolKeys? = null,
                      /** "Key borders" with moving shapes: the theme's key look (null: not wanted) and the view's padding (view px = key position + padding) */
                      val look: KeyBorders.Look? = null, val padL: Int = 0, val padT: Int = 0)

    // ---- "Long-press symbols use": while a long press lasts the shapes are those of the rule (the cached static picture, drawn at once), then the live picture returns

    /** main thread: the live picture while a long press shows the rule's */
    private var holdingPic = false
    private var liveSaved: Picture? = null
    /** the pictures of the rules, per choice: the key they were made for, and the picture (kept so that a long press draws one at once) */
    private class HoldPic(val key: String, val picture: Picture)
    private val holdPics = java.util.concurrent.ConcurrentHashMap<SymbolKeys, HoldPic>()

    private fun holdKey(kb: Keyboard, h: SymbolKeys, d: KeyDetector, w: Int, hgt: Int): String =
        "$h|${fingerprint(kb)}|$w|$hgt|${d.getTouchX(0)},${d.getTouchY(0)}|${System.identityHashCode(HitGuard.keyHitFor(kb))}|${System.identityHashCode(KeyPriors.zeroFor(kb))}|${ruleKey()}|$enabled"

    /** a request for the picture of rule [h] for the keyboard shown (main thread) */
    private fun requestHold(h: SymbolKeys) {
        val v = viewRef?.get() ?: return
        val d = detector ?: return
        val kb = d.keyboard ?: return
        if (v.width <= 0 || v.height <= 0 || !KeyPriors.applicable(kb)) return
        val sig = try { VbTouch.geometryFor(kb)?.profile?.signature } catch (_: Throwable) { null }
        pending.set(Req(viewRef!!, kb, sig, d.getTouchX(0), d.getTouchY(0), HitGuard.keyHitFor(kb), KeyPriors.currentState(), false, false, v.width, v.height, !enabled, SystemClock.uptimeMillis(), fieldGen, h, KeyBorders.wantedLook(v), v.paddingLeft, v.paddingTop))
        executor.execute { runPending() }
    }

    /**
     * A long press began or ended under "Long-press symbols use" (main thread, [SymbolPos.hold]): the shapes become the regions of that rule at once (the cached picture; one is
     * rendered if there is none yet) and return to the live picture when it ends.
     */
    @JvmStatic fun holdChanged() {
        if (!active()) return
        try {
            val v = viewRef?.get() ?: return
            val h = SymbolPos.hold
            if (h != null) {
                val d = detector ?: return
                val kb = d.keyboard ?: return
                if (!holdingPic) { holdingPic = true; liveSaved = picture }
                val c = holdPics[h]
                if (c != null && c.key == holdKey(kb, h, d, v.width, v.height) && c.picture.gen == fieldGen) { picture = c.picture; v.invalidate(); android.util.Log.d("VbSymbolPos", "shapes: cached picture of $h set ${SystemClock.uptimeMillis() - SymbolPos.holdAt} ms after the long press") } else { android.util.Log.d("VbSymbolPos", "shapes: no cached picture of $h, rendering"); requestHold(h) }
            } else if (holdingPic) {
                holdingPic = false
                val s = liveSaved; liveSaved = null
                if (s != null) picture = s
                v.invalidate(); changed()
            }
        } catch (_: Throwable) {}
    }

    /** render thread: the picture of rule [r].hold; shown if that long press still lasts, kept for the next one */
    private fun runHold(r: Req) {
        val h = r.hold ?: return
        try {
            val d = detector ?: return
            val key = holdKey(r.keyboard, h, d, r.w, r.h)
            if (holdPics[h]?.key == key) { if (SymbolPos.hold == h) main.post { showHold(h, key, r) }; return }
            val pic = renderFast(r.keyboard, r.cx, r.cy, if (h == SymbolKeys.PRINTED) null else r.hit, null, false, false, r.w, r.h, r.shapesOnly, r.eventAt, h == SymbolKeys.PRINTED, r.look, r.padL, r.padT) ?: return
            pic.gen = r.gen
            if (r.gen != fieldGen) return
            holdPics[h] = HoldPic(key, pic)
            if (SymbolPos.hold == h) main.post { showHold(h, key, r) }
        } catch (_: Throwable) {}
    }

    private fun showHold(h: SymbolKeys, key: String, r: Req) {
        val c = holdPics[h] ?: return
        if (SymbolPos.hold == h && active() && r.gen == fieldGen && mayShow(r.gen, machineryOrUrl())) { picture = c.picture; r.view.get()?.invalidate(); android.util.Log.d("VbSymbolPos", "shapes: rendered picture of $h set ${SystemClock.uptimeMillis() - SymbolPos.holdAt} ms after the long press") }
    }

    /** after a live picture: the pictures of the rules in play are made ahead, so that a long press finds them cached (render thread) */
    private fun prewarmHold(r: Req) {
        val c = SymbolPos.effective()
        if (c == SymbolKeys.MOVING) return
        val d = detector ?: return
        if (holdPics[c]?.key == holdKey(r.keyboard, c, d, r.w, r.h)) return
        runHold(Req(r.view, r.keyboard, r.signature, r.cx, r.cy, r.hit, r.state, false, false, r.w, r.h, r.shapesOnly, r.eventAt, r.gen, c))
    }

    /** what the last picture was made from (render thread): an identical request draws nothing new */
    private class Made(val keyboard: Keyboard, val hit: KeyHit?, val prior: KeyPriors.Snapshot?, val inEffect: Boolean, val expected: Boolean, val w: Int, val h: Int, val cx: Int, val cy: Int,
                       val hitId: Any? = null, val compareModel: Boolean = false,
                       /** the rule the regions were made under (mode, its parameters, the hold state, the acronym state): a picture is reused only under the same rule */
                       val rule: String = ruleKey(keyboard),
                       /** whether the regions were made with the reduced context weight of an acronym-like word ([KeyPriors.acroNow]) */
                       val acro: Boolean = KeyPriors.acroNow(keyboard))

    /** pictures reused without rendering; pictures kept while a new state's prior was pending (tests) */
    val reused = java.util.concurrent.atomic.AtomicInteger()
    val held = java.util.concurrent.atomic.AtomicInteger()
    /** the state whose missing prior already kept the last picture once (render thread) */
    @Volatile private var heldFor = -1L
    private const val HOLD_MS = 1500L

    /** the keys of a keyboard as the regions see them: geometry signature, then per key its mapped code (case folded) and hit box; one cached per keyboard */
    private class Fp(val keyboard: Keyboard, val fp: String)
    @Volatile private var fpA: Fp? = null
    @Volatile private var fpB: Fp? = null
    fun fingerprint(kb: Keyboard): String {
        fpA?.let { if (it.keyboard === kb) return it.fp }
        fpB?.let { if (it.keyboard === kb) return it.fp }
        val sig = try { VbTouch.geometryFor(kb)?.profile?.signature } catch (_: Throwable) { null }
        val b = StringBuilder(sig ?: "-")
        for (k in kb.sortedKeys) { if (k.isSpacer) continue; val c = VbTouch.mapKey(k.code); val r = k.hitBox
            b.append('|').append(if (c in 0..0xFFFF) Character.toLowerCase(c.toChar()).code else c).append(':').append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom) }
        val f = Fp(kb, b.toString()); fpB = fpA; fpA = f
        return f.fp
    }

    /** whether a request [r] with snapshot [snap] would draw exactly the regions of the picture made as [l] */
    /** the decision rule in force: switching Protected and Free, a new context weight or holding the key targets must redraw the shapes even when the prior is the same */
    internal fun ruleKey(keyboard: Keyboard? = null): String = try { val m = KeyPriors.mode; val p = KeyPriors.fieldParams(m); "$m|${p.gamma}|${p.capNats}|${p.core}|${p.digitsByTouch}|${p.restLimits}|${KeyPriors.touchTail}|${KeyPriors.isStatic}|${KeyPriors.enabled}|${KeyBorders.lookId()}" + (if (KeyPriors.acroNow(keyboard)) "|acro" else "") + (if (FnKeys.on) "|fn${System.identityHashCode(FnKeys.rates)}" else "") } catch (_: Throwable) { "" }

    private fun sameRegions(l: Made, r: Req, snap: KeyPriors.Snapshot?, hitId: Any?): Boolean {
        if (l.rule != ruleKey(r.keyboard)) return false
        if (l.inEffect != r.inEffect || l.expected != r.expected || l.w != r.w || l.h != r.h || l.cx != r.cx || l.cy != r.cy || l.compareModel != compareModel) return false
        if ((l.hit == null) != (r.hit == null) || l.hitId != hitId) return false
        if (l.keyboard !== r.keyboard && fingerprint(l.keyboard) != fingerprint(r.keyboard)) return false
        val a = l.prior
        if (a == null || snap == null) return a == null && snap == null
        return a.touch === snap.touch && a.signature == snap.signature && a.modelLive == snap.modelLive && a.prior.sameAs(snap.prior) && a.ngram.sameAs(snap.ngram) &&
            (if (a.model == null) snap.model == null else snap.model != null && a.model.sameAs(snap.model))
    }

    private val pending = AtomicReference<Req?>()

    /** the process is trimmed or the keyboard service destroyed (audit finding 31): the kept keyboard, detector, base maps and pictures go; the next change makes them again */
    @JvmStatic fun release() { try { pending.set(null); picture = null; last = null; baseCache = null; askedFor = null; detector = null; holdPics.clear(); liveSaved = null; holdingPic = false } catch (_: Throwable) {} }
    @Volatile private var picture: Picture? = null
    @Volatile private var last: Made? = null
    /** the prior-independent maps of the last keyboard/regions (render thread) */
    @Volatile private var baseCache: Base? = null
    private var viewRef: WeakReference<View>? = null
    private var detector: KeyDetector? = null
    private var askedFor: Keyboard? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val executor by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "vb-key-viz").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } } }
    private val requestRunnable = Runnable { request() }

    /** the composing state changed (any thread; [KeyPriors]): a new picture after this event */
    @Volatile private var eventAt = 0L
    @JvmStatic fun changed() { KeyLabels.changed(); SymbolPos.changed(); if (active()) { eventAt = SystemClock.uptimeMillis(); changes.incrementAndGet(); try { main.post(requestRunnable) } catch (_: Throwable) {} } }

    /** how many redraws were asked for (tests) */
    val changes = java.util.concurrent.atomic.AtomicInteger()

    /** the prior for the current state was published (prior thread) */
    @JvmStatic fun published() = changed()

    /**
     * Whether a prior is on its way for the current state (the picture may wait for it a moment, and holds the last one on screen up to [HOLD_MS] meanwhile). Never while the key targets
     * are held still: no prior is computed then, the picture is the decision without context and is drawn at once (it used to wait for a prior that could not come: 150 ms,
     * and 1.5 s more when the last picture had one).
     */
    internal fun priorExpected(): Boolean = KeyPriors.computeWanted() && !KeyPriors.paused

    private fun request() {
        if (!active()) return
        try {
            val v = viewRef?.get() ?: return
            val d = detector ?: return
            val kb = d.keyboard ?: return
            askedFor = kb
            if (!KeyPriors.applicable(kb) || !fieldOpen || !machineryOrUrl() || (!enabled && !wantedOrUrl())) { if (picture != null) { picture = null; v.invalidate() }; if (KeyPriors.applicable(kb)) askedFor = null; return }   // (key shapes: only with the key targets on; asked again at the next draw)
            val sig = try { VbTouch.geometryFor(kb)?.profile?.signature } catch (_: Throwable) { null }
            if (v.width <= 0 || v.height <= 0) return
            android.util.Log.d("VbKeyViz", "request: hold ${KeyPriors.pauseState}, expected ${KeyPriors.wanted() && !KeyPriors.paused}, ${SystemClock.uptimeMillis() - eventAt} ms after the event")
            pending.set(Req(viewRef!!, kb, sig, d.getTouchX(0), d.getTouchY(0), HitGuard.keyHitFor(kb), KeyPriors.currentState(),
                KeyPriors.wanted() && !KeyPriors.paused, priorExpected(), v.width, v.height, !enabled, eventAt, fieldGen, null, KeyBorders.wantedLook(v), v.paddingLeft, v.paddingTop))   // paused: no prior is expected, the picture is the decision without context
            executor.execute { runPending() }
        } catch (_: Throwable) {}
    }

    private fun runPending() {
        val r = pending.getAndSet(null) ?: return
        if (r.gen != fieldGen) return                               // asked for in another field
        if (r.hold != null) { runHold(r); return }                  // the picture of a long press's rule (SymbolPos)
        try {
            var snap = if (r.signature == null) null else KeyPriors.snapshotFor(r.state, r.signature)
            if (snap == null && r.expected && r.signature != null) {
                val until = SystemClock.uptimeMillis() + WAIT_MS
                while (snap == null && SystemClock.uptimeMillis() < until && pending.get() == null && KeyPriors.currentState() == r.state) {
                    Thread.sleep(4)
                    snap = KeyPriors.snapshotFor(r.state, r.signature)
                }
            }
            if (pending.get() != null) return                       // a newer request follows: skip this picture
            // the context weight of the regions follows the acronym state (second Shift capital, Caps Lock, a learned all-capitals prefix; the word ends, Caps Lock off): when it flips, the picture is made AT ONCE
            // from the last prior (the word did not change for a Shift or a Caps Lock; after a key the prior of the new word draws it again when it is published) instead of holding the old picture for the new prior
            val acroNow = KeyPriors.acroNow(r.keyboard)
            val lastMade = last
            val flipped = lastMade != null && lastMade.acro != acroNow
            if (snap == null && flipped && r.signature != null && lastMade!!.prior?.signature == r.signature) snap = lastMade.prior
            // the prior of a new state is not there yet (Shift, any event that leaves the word as it was): the last picture with a prior stays on
            // screen until it comes (its publication asks for a picture); asked again after HOLD_MS in case none comes, and then drawn without it
            val l0 = last; val lp0 = picture
            if (snap == null && !flipped && r.expected && r.signature != null && heldFor != r.state && l0?.prior != null && lp0 != null && lp0.keyboard === l0.keyboard &&
                l0.prior.signature == r.signature && lp0.w == r.w && lp0.h == r.h &&
                (lp0.keyboard === r.keyboard || fingerprint(lp0.keyboard) == fingerprint(r.keyboard))) {
                android.util.Log.d("VbKeyViz", "waits for a prior: the last picture stays, asked again in $HOLD_MS ms (hold ${KeyPriors.pauseState})")
                heldFor = r.state
                held.incrementAndGet()
                main.postDelayed(requestRunnable, HOLD_MS)
                if (lp0.keyboard !== r.keyboard) main.post { if (active() && picture === lp0) { picture = lp0.withKeyboard(r.keyboard); last = Made(r.keyboard, l0.hit, l0.prior, l0.inEffect, l0.expected, l0.w, l0.h, l0.cx, l0.cy, l0.hitId, l0.compareModel, l0.rule, l0.acro); r.view.get()?.invalidate() } }
                return
            }
            val l = last
            if (l != null && l.keyboard === r.keyboard && l.hit === r.hit && l.prior === snap && l.inEffect == r.inEffect && l.expected == r.expected
                && l.w == r.w && l.h == r.h && l.cx == r.cx && l.cy == r.cy && l.acro == acroNow) return
            // the same regions on another keyboard object (Shift, a redraw of the same layout) or a new state with the same prior: the picture stands
            val lp = picture
            val hitId = HitEngine.hitIdentity(r.keyboard)
            if (l != null && lp != null && lp.keyboard === l.keyboard && sameRegions(l, r, snap, hitId)) {
                last = Made(r.keyboard, r.hit, snap, r.inEffect, r.expected, r.w, r.h, r.cx, r.cy, hitId, compareModel)
                reused.incrementAndGet()
                if (lp.keyboard !== r.keyboard) main.post { if (active() && picture === lp) { picture = lp.withKeyboard(r.keyboard); r.view.get()?.invalidate() } }
                return
            }
            val t0 = SystemClock.uptimeMillis()
            android.util.Log.d("VbKeyViz", "picture started ${t0 - r.eventAt} ms after the event (expected ${r.expected}, snapshot ${snap != null})")
            val fastPic = if (exactOnly && !r.shapesOnly) null else renderFast(r.keyboard, r.cx, r.cy, r.hit, snap, r.inEffect, r.expected, r.w, r.h, r.shapesOnly, r.eventAt, false, r.look, r.padL, r.padT)
            if (fastPic == null && r.shapesOnly) { main.post { if (active() && picture != null) { picture = null; r.view.get()?.invalidate() } }; return }   // the shapes never fall back to the slow picture
            val pic = fastPic ?: render(r.keyboard, r.cx, r.cy, r.hit, snap, r.inEffect, r.expected, r.w, r.h, eventAt = r.eventAt)
            pic.gen = r.gen
            if (r.gen != fieldGen) return                           // the field changed while this was computed: nothing of it is kept or shown
            TestHook.shapesOnRequest(r.keyboard, r.cx, r.cy, r.hit, if (r.inEffect) snap else null, r.w, r.h, r.expected)
            last = Made(r.keyboard, r.hit, snap, r.inEffect, r.expected, r.w, r.h, r.cx, r.cy, hitId, compareModel)
            android.util.Log.d("VbKeyViz", "picture in ${SystemClock.uptimeMillis() - t0} ms (${if (fastPic != null) "lines, ${lastTraceCalls} calls, trace ${lastTraceMs} ms, ${lastStat}" else "pixels"}), reach ${pic.summary.reach} px, space ${pic.summary.spaceReach} px, model prior ${snap?.model != null}, compared ${compareModel}")
            main.post { if (active() && mayShow(r.gen, machineryOrUrl())) {
                val old = picture; val ol = old?.lines; val nl = pic.lines
                if (motion && pic.shapesOnly && old != null && ol != null && nl != null && old.w == pic.w && old.h == pic.h) { pic.from = ol; pic.animStart = SystemClock.uptimeMillis() }
                if (holdingPic) liveSaved = pic else { picture = pic; r.view.get()?.invalidate() } } }
            prewarmHold(r)
        } catch (_: Throwable) {}
    }

    @JvmStatic fun setExact(on: Boolean) {
        if (on == exactOnly) return
        exactOnly = on
        picture = null; pending.set(null); last = null
        if (active()) changed()
    }

    /** onDraw's cost (debug log every [DRAW_LOG] draws with a picture): ns summed, and the number */
    private var drawNs = 0L
    private var drawN = 0
    private const val DRAW_LOG = 200

    /** main thread: one picture drawn (a cached bitmap, or paths) */
    private var density = 0f
    private fun drawPicture(canvas: Canvas, p: Picture, view: View) {
        // the lines are a fixed fraction of a dp, so that they look the same on every display
        val dm = view.resources.displayMetrics.density
        if (dm != density) { density = dm; shapePaint.strokeWidth = maxOf(1f, 0.6f * dm); dashPaint.strokeWidth = maxOf(1f, 0.6f * dm); boldPaint.strokeWidth = maxOf(2f, 1.2f * dm) }
        val t0 = System.nanoTime()
        val bmp = p.bitmap
        // the last line of defense, for the debug overlay and the key shapes alike: nothing where the machinery is off (password, e-mail, address, the lock screen),
        // and nothing of another field's picture
        if (!mayShow(p.gen, machineryOrUrl())) return
        if (p.shapesOnly && !wantedOrUrl()) return                    // the key targets were switched off: nothing
        if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, null)
        else if (p.shapesOnly) {
            val cols = Settings.getValues().mColors
            if (cols !== shapeColors) { shapeColors = cols; shapePaint.color = (cols.get(ColorType.KEY_TEXT) and 0x00FFFFFF) or (SHAPE_ALPHA shl 24) }
            val f = p.from; val ln = p.lines
            val t = if (f != null && ln != null) (SystemClock.uptimeMillis() - p.animStart) / MOTION_MS.toFloat() else 1f
            if (f != null && ln != null && motion && t < 1f) {
                val e = t * t * (3f - 2f * t)
                val path = Path()
                for (b in LineArt.blend(f, ln, e)) addCurve(path, b.first, b.second, b.first.size)
                canvas.drawPath(path, shapePaint); view.postInvalidateOnAnimation()
            } else { p.from = null; p.eff?.let { canvas.drawPath(it, shapePaint) } }
        } else {
            val cols = Settings.getValues().mColors
            if (cols !== overlayColors) {
                overlayColors = cols
                boldPaint.color = cols.get(ColorType.KEY_TEXT) or (0xFF shl 24)
                dashPaint.color = cols.get(ColorType.ACTION_KEY_BACKGROUND) or (0xFF shl 24)
            }
            p.alt?.let { canvas.drawPath(it, dashPaint) }
            p.eff?.let { canvas.drawPath(it, boldPaint) }
            p.textBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        }
        drawNs += System.nanoTime() - t0; drawN++
        if (!p.logged && p.eventAt > 0L) { p.logged = true; android.util.Log.d("VbKeyViz", "drawn ${SystemClock.uptimeMillis() - p.eventAt} ms after the input event (${if (bmp != null) "pixels" else if (p.shapesOnly) "shapes" else "lines"})") }
        if (drawN >= DRAW_LOG) { android.util.Log.d("VbKeyViz", "onDraw of the picture: mean ${drawNs / drawN / 1000} us over $drawN draws"); drawNs = 0L; drawN = 0 }
    }

    /** From the main keyboard view's onDraw: the last finished picture of the keyboard shown, never waiting for one. */
    @JvmStatic fun draw(canvas: Canvas, view: View, detector: KeyDetector) {
        if (!active()) return
        try {
            if (viewRef?.get() !== view || this.detector !== detector) { viewRef = WeakReference(view); this.detector = detector; askedFor = null }
            val kb = detector.keyboard ?: return
            val p = picture
            // "Key borders": a picture made for another look (theme, setting) is replaced, whatever its keyboard
            if (p != null && (p.borders != null || p.shapesOnly) && p.borders?.look !== KeyBorders.wantedLook(view)) {
                if (p.borders != null || KeyBorders.wantedLook(view) != null) { picture = null; last = null; askedFor = null; request(); return }
            }
            if ((p == null || p.keyboard !== kb) && askedFor !== kb) request()
            // the last picture stays until a new one is ready, also on another keyboard object with the same keys (Shift); never on other keys
            if (p == null || p.w != view.width || p.h != view.height) return
            if (p.keyboard !== kb && fingerprint(p.keyboard) != fingerprint(kb)) return
            if (p.borders != null) return            // the keys' own backgrounds (KeyBorders), drawn by the keyboard view under the labels
            drawPicture(canvas, p, view)
        } catch (_: Throwable) {}
    }

    /** the shapes to draw for [keyboard] on [view] now (main thread, from the keyboard view's draw pass): the picture's, if it is made for this keyboard, size, theme and field; else null */
    internal fun borderShapes(view: View, kb: Keyboard): KeyBorders.Shapes? {
        val p = picture ?: return null
        val sh = p.borders ?: return null
        if (!active() || p.w != view.width || p.h != view.height) return null
        if (p.keyboard !== kb && fingerprint(p.keyboard) != fingerprint(kb)) return null
        if (!mayShow(p.gen, machineryOrUrl()) || !wantedOrUrl()) return null
        if (KeyBorders.wantedLook(view) !== sh.look) return null
        return sh
    }

    /** tests */
    fun resetForTest() { holdingPic = false; liveSaved = null; holdPics.clear(); enabled = false; shapes = false; exactOnly = false; eventAt = 0L; KeyPriors.preview = false; picture = null; fpA = null; fpB = null; reused.set(0); pending.set(null); last = null; baseCache = null; viewRef = null; detector = null; askedFor = null }
}
