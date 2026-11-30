// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import dev.vibeboard.engine.decode.AssetLm
import dev.vibeboard.engine.decode.CharModel
import dev.vibeboard.engine.decode.Decoder
import dev.vibeboard.engine.decode.Key
import dev.vibeboard.engine.decode.KeyPrior
import dev.vibeboard.engine.decode.KeyPriorParams
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.LiveParams
import dev.vibeboard.engine.decode.NgramAsset
import dev.vibeboard.engine.decode.PhoneLexicon
import dev.vibeboard.engine.decode.PunctuationPrior
import dev.vibeboard.engine.decode.RegionBorders
import dev.vibeboard.engine.decode.SubtreeMass
import dev.vibeboard.engine.decode.TapField
import dev.vibeboard.engine.decode.TapFieldParams
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.decode.TouchModel
import dev.vibeboard.engine.learn.GammaEstimator
import dev.vibeboard.engine.personal.Boundary
import dev.vibeboard.shadow.ShadowTouch
import java.io.File
import java.util.Random

/**
 * The key decision at rest, measured (docs/engine-decoder.md, "Release guards for the key decision"): what every key owns under the decision function the
 * keyboard builds ([KeyPriors.buildFieldWith] over the engine's TapField) for one configuration and one context, on the standard phone layout
 * ([KeyboardGeometry.standard]: number row, 10 / 9 / 7 letters, bottom row 123 | comma | space | period | Enter; 1080 px wide, keys 108 x 142 px) or the
 * same with the emoji key of the default bottom row.
 *
 * The configuration of a fresh install is read from the constants the keyboard itself uses ([KeyPriors.DEFAULT_MODE], [KeyPriors.DEFAULT_TOUCH_TAIL],
 * [KeyPriors.defaultGamma], the touch model ShadowTouch builds before any tap), so a change of a default is measured by the guards that use this object
 * without touching them. The context term comes from the bundled n-gram (assets/ngram-en.bin) over a lexicon of the n-gram's own words, counted by the
 * n-gram's pairs (the keyboard's lexicon comes from the dictionary on the phone, which a unit test cannot read; at a word start the n-gram decides the
 * prior). Shared by AtRestGuardTest (the properties) and DefaultsInteractionTest (the same properties for pairs of changed defaults).
 */
object AtRest {
    /** the grid step of a map (px): 27 x 35 points per letter cell */
    const val STEP = 4.0
    const val SPACE = 32

    /** A layout and its grid of printed keys. */
    class Layout(val name: String, val geo: KeyboardGeometry) {
        /** the keys a person types (candidates of the decision): letters, digits, the space bar, comma, period */
        val typed: IntArray = TapField.candidates(geo)
        /** the keys that are never candidates: Backspace, Enter, Shift, the symbols key, the emoji key */
        val functionKeys: List<Int> = geo.keys.map { it.code }.filter { it < 0 }
        val top = geo.keys.minOf { it.cy - it.h / 2 }
        private val bottom = geo.keys.maxOf { it.cy + it.h / 2 }
        val W = (geo.widthPx / STEP).toInt()
        val H = ((bottom - top) / STEP).toInt()
        val printed: IntArray = IntArray(W * H) { i -> geo.printedKey(px(i % W), py(i / W)).code }
        val touch: TouchModel = TouchModel.simple(geo, ShadowTouch.DEFAULT_SD, tailWeight = ShadowTouch.TAIL_WEIGHT, tailScale = ShadowTouch.TAIL_SCALE, slip = ShadowTouch.SLIP)
        val letterCell = geo.pitch * geo.byCode['a'.code]!!.h
        fun px(i: Int) = (i + 0.5) * STEP
        fun py(j: Int) = top + (j + 0.5) * STEP
        /** the grid point nearest to (x, y) */
        fun index(x: Double, y: Double): Int = ((y - top) / STEP).toInt().coerceIn(0, H - 1) * W + (x / STEP).toInt().coerceIn(0, W - 1)
        fun regions(f: TapField?): Regions {
            val owner = IntArray(W * H) { i -> val k = printed[i]; if (f == null || !f.isCandidate(k)) k else f.decide(px(i % W), py(i / W), k) }
            return Regions(this, owner)
        }
        /** the segments of the drawn borders ("Show key shapes": RegionBorders) that disagree with the decision, as the keyboard view checks them */
        fun drawnMismatches(f: TapField): Int {
            val w = geo.widthPx.toInt(); val h = (bottom - top).toInt()
            val dec = { x: Int, y: Int -> val k = geo.printedKey(x + 0.5, y + top + 0.5); if (f.isCandidate(k.code)) f.decide(x + 0.5, y + top + 0.5, k.code) else k.code }
            val sx = IntArray(geo.keys.size) { geo.keys[it].cx.toInt().coerceIn(0, w - 1) }; val sy = IntArray(geo.keys.size) { (geo.keys[it].cy - top).toInt().coerceIn(0, h - 1) }
            val b = RegionBorders.trace(w, h, sx, sy, { _, _ -> true }) { x, y -> dec(x, y) }
            return RegionBorders.verify(b, 400, 5, { _, _ -> true }) { x, y -> dec(x, y) }
        }
        override fun toString() = name
    }

    val standard = Layout("standard", KeyboardGeometry.standard())
    /**
     * The default bottom row with the emoji key (defaults generation 2; layouts/functional/swiftkey_functional.json: 123 0.15 | comma | emoji | space |
     * period 0.15 | action 0.1 of the width): the space bar 4 pitches wide instead of 5.
     */
    val withEmojiKey: Layout by lazy {
        val g = KeyboardGeometry.standard(); val p = g.pitch
        val keys = g.keys.filter { it.code != SPACE } + Key(SPACE, 5.5 * p, g.byCode[SPACE]!!.cy, 4 * p, g.byCode[SPACE]!!.h) + Key(-5, 3.0 * p, g.byCode[SPACE]!!.cy, p, g.byCode[SPACE]!!.h)
        Layout("with the emoji key", KeyboardGeometry(g.widthPx, p, keys))
    }
    val geo: KeyboardGeometry get() = standard.geo
    val typed: IntArray get() = standard.typed
    val functionKeys: List<Int> get() = standard.functionKeys
    val digits: List<Int> = "1234567890".map { it.code }
    val letters: List<Int> = ('a'..'z').map { it.code }

    // ---- the shipped fresh-install configuration (the constants the keyboard reads)
    val shippedMode: TapMode get() = KeyPriors.DEFAULT_MODE
    val shippedTail: Boolean get() = KeyPriors.DEFAULT_TOUCH_TAIL
    fun shippedGamma(m: TapMode = shippedMode, tail: Boolean = shippedTail): Double = KeyPriors.defaultGamma(m, tail)
    /** the learner's range of the context weight (GammaEstimator: the value applied is kept in [LO, HI]) */
    val gammaLo: Double get() = GammaEstimator.LO
    val gammaHi: Double get() = GammaEstimator.HI
    /** the touch model before any tap (ShadowTouch.build with fewer than MIN_LETTER_TAPS letter taps) */
    val touch: TouchModel get() = standard.touch

    // ---- contexts
    /** [context] the previous words as the n-gram reads them (oldest first; empty: a sentence start); [typedSoFar] the keys of the word tapped at their printed centers */
    class Ctx(val name: String, val context: List<String>, val typedSoFar: String) {
        /** a word start: no key of the word pressed yet */
        val atRest: Boolean get() = typedSoFar.isEmpty()
        override fun toString() = name
    }
    val EMPTY_FIELD = Ctx("empty field", emptyList(), "")
    /** after "Thanks. ": the keyboard's context ends at a sentence boundary, which the n-gram reads as its sentence start (Boundary.forNgram) */
    val AFTER_PERIOD = Ctx("sentence start after a period", Boundary.forNgram(listOf("thanks", Boundary.marker(Boundary.SENTENCE))), "")
    val AFTER_SPACE = Ctx("word start after a space", listOf("i", "want"), "")
    /** "q" typed: the next letter is u with near certainty */
    val MID_WORD = Ctx("mid-word after q (u near-certain)", listOf("the"), "q")
    /** "2" typed after "at": the decoder reads the tap as the letter nearest to it, as the keyboard does (the lexicon has no digits) */
    val IN_NUMBER = Ctx("in a number after 2", listOf("at"), "2")
    val CONTEXTS = listOf(EMPTY_FIELD, AFTER_PERIOD, AFTER_SPACE, MID_WORD, IN_NUMBER)
    val REST_CONTEXTS = CONTEXTS.filter { it.atRest }

    private class Lm(val dec: Decoder, val mass: SubtreeMass)
    private val lm: Lm by lazy {
        val asset = File("src/main/assets/ngram-en.bin").inputStream().use { NgramAsset.read(it) }
        // counts: how often a word follows any word or the sentence start in the n-gram's pairs (its unigram as a second word)
        val ids = asset.words()
        val count = LongArray(ids.size + 2)
        for (w1 in 1..asset.vocab) asset.forEachBigramFollower(w1) { w2, c -> if (w2 in 1..ids.size) count[w2] += c }
        val best = HashMap<String, Long>()
        for ((i, w) in ids.withIndex()) { val a = PhoneLexicon.accept(w) ?: continue; val c = count[i + 1]; if (c > 0 && c > (best[a] ?: 0L)) best[a] = c }
        val sorted = best.entries.sortedByDescending { it.value }
        val lex = Lexicon(Array(sorted.size) { sorted[it].key }, LongArray(sorted.size) { sorted[it].value })
        val chars = CharModel(lex.words, 1.0, 3)
        val model = AssetLm(asset, lex, chars)
        val dec = Decoder(lex, touch, model, LiveParams.decoderParams(ngram = true))
        Lm(dec, SubtreeMass.of(model, lex, chars))
    }
    private val priors = HashMap<String, KeyPrior>()

    /** the key prior of [c] as the keyboard computes it (the decoder's prior with KeyPriors.PARAMS, then the punctuation keys' share at a word start) */
    @Synchronized fun prior(c: Ctx, kp: KeyPriorParams = KeyPriors.PARAMS, punctBase: Double = PunctuationPrior.BASE): KeyPrior = priors.getOrPut(c.name + "|" + kp.unknownFloor + "|" + punctBase) {
        val t = c.typedSoFar
        val xs = DoubleArray(t.length) { geo.byCode[t[it].code]!!.cx }; val ys = DoubleArray(t.length) { geo.byCode[t[it].code]!!.cy }
        val p = try { lm.dec.keyPrior(xs, ys, c.context, lm.mass, kp, if (t.isEmpty()) null else t) }
                catch (_: Throwable) { KeyPrior.flat(kp, t.length) }   // a word the decoder cannot read: the flat prior of an unknown word
        PunctuationPrior.apply(p, t.isEmpty(), null, punctBase)
    }

    /**
     * A word-start prior sharper than the n-gram's, as the model's letter table can be ("Use the language model for key targets"): [share] of the mass on the
     * n-gram's likeliest first letter, the rest the n-gram's prior (a stress case: no measured distribution of the model's tables is in the repository).
     */
    fun sharpened(p: KeyPrior, share: Double = 0.8): KeyPrior {
        val top = KeyPrior.CODES.filter { it in 'a'.code..'z'.code }.maxByOrNull { p.prob(it) }!!
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { (1 - share) * p.prob(KeyPrior.CODES[it]) + if (KeyPrior.CODES[it] == top) share else 0.0 }, p.unknownShare, p.touches)
    }

    // ---- learned centers
    /**
     * Learned centers, synthetic, within what public typists show. How We Type (Jiang et al., CHI 2020; the public tap data the constants are fitted on),
     * per typist and letter row, the mean landing point relative to the printed centers: |dx| 0.065 and |dy| 0.10 key pitches on average, dy from -0.37 to
     * +0.31, dx from -0.23 to +0.24 (180 typist-rows). "typical": every letter row 0.10 down, each key's horizontal offset drawn with sd 0.065;
     * "far up": the letter rows 0.30 up (toward the number row, the worst case for the digits) and 0.15 toward the middle (two thumbs);
     * "far down": 0.30 down and 0.15 outward. The digits keep their printed centers (few digit taps: shrunk to the group, which carries no row offset).
     */
    val OFFSETS: List<String> = listOf("none", "typical", "far up", "far down")
    fun offsets(name: String): OffsetTable? {
        if (name == "none") return null
        val r = Random(name.hashCode().toLong())
        val p = geo.pitch
        val rows = letters.map { code ->
            val k = geo.byCode[code]!!; val side = if (k.cx < geo.widthPx / 2) 1.0 else -1.0
            val (dx, dy) = when (name) {
                "typical" -> r.nextGaussian() * 0.065 to 0.10
                "far up" -> 0.15 * side to -0.30
                else -> -0.15 * side to 0.30
            }
            KeyOffset(code, (dx * p).toFloat(), (dy * p).toFloat(), 100, 0f, 0f)
        }
        return OffsetTable("at-rest-$name", rows, emptyList())
    }

    // ---- one configuration
    class Config(val mode: TapMode, val tail: Boolean, val gamma: Double, val offsets: String = "none", val params: TapFieldParams? = null, val label: String = "",
                 val layout: Layout = standard, val touch: TouchModel? = null, val priorOf: ((Ctx) -> KeyPrior)? = null, val checkDrift: Boolean = false) {
        /** the parameters as the keyboard makes them: the mode's, then the switches of the number row and of Free's limits at a word start at their defaults (KeyPriors.withSwitches) */
        fun params(): TapFieldParams? = params ?: TapFieldParams.of(mode, gamma, tail)?.let { KeyPriors.withSwitches(it, mode) }
        override fun toString() = (if (label.isEmpty()) "" else "$label: ") + "mode $mode, touch term ${if (tail) "with the tail" else "single Gaussian"}, weight %.2f, learned centers %s".format(java.util.Locale.ROOT, gamma, offsets) +
            (if (layout !== standard) ", $layout" else "")
    }

    /** the decision function the keyboard builds for [c] in context [x] (null in Off: the printed cells) */
    fun field(c: Config, x: Ctx, prior: KeyPrior = c.priorOf?.invoke(x) ?: prior(x)): TapField? {
        val p = c.params() ?: return null
        return KeyPriors.buildFieldWith(c.layout.geo, c.touch ?: c.layout.touch, offsets(c.offsets), prior, p)
    }

    /** the same function without context (the touch term alone, [c]'s touch term and centers): what each key owns by touch */
    fun fieldWithoutContext(c: Config): TapField = KeyPriors.buildFieldWith(c.layout.geo, c.touch ?: c.layout.touch, offsets(c.offsets), null, TapFieldParams.of(TapMode.BALANCED, 0.5, c.tail)!!)

    fun regions(f: TapField?, layout: Layout = standard): Regions = layout.regions(f)

    /** What every key owns: per key its printed cell, the part of it it keeps, the area it owns anywhere, its pieces (grid points). */
    class Regions(val layout: Layout, val owner: IntArray) {
        private val printed = layout.printed
        val cell = HashMap<Int, Int>(); val own = HashMap<Int, Int>(); val area = HashMap<Int, Int>()
        /** per key: the size of the piece that holds its printed center (0: the center is another key's) and the sizes of its other pieces */
        val main = HashMap<Int, Int>(); val detached = HashMap<Int, MutableList<Int>>()
        init {
            val W = layout.W; val H = layout.H
            for (i in owner.indices) {
                cell.merge(printed[i], 1, Int::plus); area.merge(owner[i], 1, Int::plus)
                if (owner[i] == printed[i]) own.merge(printed[i], 1, Int::plus)
            }
            val comp = IntArray(owner.size) { -1 }; val size = ArrayList<Int>(); val lab = ArrayList<Int>()
            val stack = IntArray(owner.size)
            for (s in owner.indices) {
                if (comp[s] >= 0) continue
                val l = owner[s]; val id = size.size; var n = 0; var sp = 0
                stack[sp++] = s; comp[s] = id
                while (sp > 0) {
                    val p = stack[--sp]; n++
                    val x = p % W; val y = p / W
                    if (x > 0 && comp[p - 1] < 0 && owner[p - 1] == l) { comp[p - 1] = id; stack[sp++] = p - 1 }
                    if (x < W - 1 && comp[p + 1] < 0 && owner[p + 1] == l) { comp[p + 1] = id; stack[sp++] = p + 1 }
                    if (y > 0 && comp[p - W] < 0 && owner[p - W] == l) { comp[p - W] = id; stack[sp++] = p - W }
                    if (y < H - 1 && comp[p + W] < 0 && owner[p + W] == l) { comp[p + W] = id; stack[sp++] = p + W }
                }
                size.add(n); lab.add(l)
            }
            val mainId = HashMap<Int, Int>()
            for (k in layout.geo.keys) { val i = layout.index(k.cx, k.cy); if (owner[i] == k.code) { mainId[k.code] = comp[i]; main[k.code] = size[comp[i]] } else main[k.code] = 0 }
            for (id in size.indices) { val l = lab[id]; if (mainId[l] != id) detached.getOrPut(l) { ArrayList() }.add(size[id]) }
        }
        fun ownShare(code: Int) = (own[code] ?: 0).toDouble() / (cell[code] ?: 1)
        fun areaShare(code: Int) = (area[code] ?: 0).toDouble() / (cell[code] ?: 1)
        /** the largest piece of [code] apart from the one holding its printed center, as a share of a letter cell */
        fun largestDetached(code: Int): Double = (detached[code]?.maxOrNull() ?: 0).toDouble() * STEP * STEP / layout.letterCell
        /** the share of the letters' printed cells decided as another key */
        fun lettersChanged(): Double {
            var n = 0; var d = 0
            for (i in owner.indices) if (printed[i] in 'a'.code..'z'.code) { n++; if (owner[i] != printed[i]) d++ }
            return d.toDouble() / n
        }
    }

    fun drawnMismatches(f: TapField, layout: Layout = standard): Int = layout.drawnMismatches(f)

    fun label(code: Int): String = when (code) { SPACE -> "space"; -1 -> "Backspace"; -2 -> "Enter"; -3 -> "Shift"; -4 -> "123"; -5 -> "emoji"; else -> "'${code.toChar()}'" }
}
