// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.os.SystemClock
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.engine.decode.FunctionKeys
import dev.vibeboard.engine.decode.FunctionKeys.Kind
import dev.vibeboard.engine.decode.PriorRule
import dev.vibeboard.engine.decode.TapField
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.common.Constants
import java.util.IdentityHashMap
import kotlin.math.exp

/**
 * "Key targets over function keys" (setting [PREF], off by default; docs/engine-decoder.md "Key targets over function keys"): with key targets on and a context
 * ready, a touch in the cell of Shift, 123, the language key, Emoji, Backspace or Enter may go to a neighboring letter, the space bar, comma or period
 * ([TapField.decideFunction]). Off, nothing here runs and nothing is counted.
 *
 * What it learns is in the counters `fnkey.*` of the touch statistics (numbers only; only fields that are collected from; erased with them):
 * how often each key is pressed on purpose, and how often a press in its cell was a slip, as [FnWatch] reads it from what follows.
 */
object FnKeys {
    const val PREF = "vb_function_key_targets"
    const val DEFAULT = false

    @Volatile @JvmField var on = DEFAULT

    @JvmStatic fun kindOf(code: Int): Kind? = when (code) {
        KeyCode.SHIFT -> Kind.SHIFT
        KeyCode.SYMBOL_ALPHA, KeyCode.SYMBOL -> Kind.SYMBOLS
        KeyCode.LANGUAGE_SWITCH -> Kind.LANGUAGE
        KeyCode.EMOJI -> Kind.EMOJI
        KeyCode.DELETE -> Kind.BACKSPACE
        Constants.CODE_ENTER, KeyCode.SHIFT_ENTER -> Kind.ENTER
        else -> null
    }

    /** the learned numbers in effect, immutable: per kind the share at a word start and inside a word, and the correction */
    class Rates(private val start: DoubleArray, private val inside: DoubleArray, private val bias: DoubleArray) {
        fun share(k: Kind, atStart: Boolean) = (if (atStart) start else inside)[k.ordinal]
        fun bias(k: Kind) = bias[k.ordinal]

        companion object {
            /** from the sums of the counters that start with [PREFIX] */
            fun of(sums: Map<String, Long>): Rates {
                fun c(name: String) = sums[PREFIX + name] ?: 0L
                val ks = Kind.entries
                fun share(k: Kind, st: Boolean): Double {
                    val b = bin(st)
                    return FunctionKeys.share(k, st, c("${k.id}.$b.$INTENDED") + c("${k.id}.$b.$TAKEN_BACK"), c("$ALL.$b"))
                }
                return Rates(DoubleArray(ks.size) { share(ks[it], true) }, DoubleArray(ks.size) { share(ks[it], false) }, DoubleArray(ks.size) { i ->
                    val k = ks[i]
                    val slips = listOf(true, false).sumOf { c("${k.id}.${bin(it)}.$SLIP") + c("${k.id}.${bin(it)}.$TAKEN_KEPT") }
                    FunctionKeys.bias(slips, c("${k.id}.$EXPECTED") / 1000.0)
                })
            }
        }
    }

    @Volatile var rates = Rates.of(emptyMap())
        private set

    const val PREFIX = "fnkey."
    const val ALL = "all"
    const val INTENDED = "intended"
    const val SLIP = "slip"
    const val UNKNOWN = "unknown"
    /** the touch went to another key, and that key's character was kept / was deleted at once and the function key pressed */
    const val TAKEN_KEPT = "taken_kept"
    const val TAKEN_BACK = "taken_back"
    const val TAKEN_UNKNOWN = "taken_unknown"
    /** thousandths: the sum over the labeled presses of the slip's probability without the correction */
    const val EXPECTED = "expected"
    fun bin(atStart: Boolean) = if (atStart) "start" else "inside"

    /** the counters were read (off the main thread): the numbers in effect from here on */
    @JvmStatic fun load(sums: Map<String, Long>) { rates = Rates.of(sums) }

    private val watch = FnWatch({ name, by -> VbCollect.countOnly(PREFIX + name, by) }, { SystemClock.uptimeMillis() },
        { android.view.ViewConfiguration.getDoubleTapTimeout().toLong() })

    // ---- the decision (any thread)

    private class Cells(val keyboard: Keyboard, val map: IdentityHashMap<Key, dev.vibeboard.engine.decode.Key>)
    @Volatile private var cells: Cells? = null
    /** the cell of the function key [k] (with its gaps, like the cells of the key table), null for a key that takes no part */
    private fun cellOf(keyboard: Keyboard, k: Key): dev.vibeboard.engine.decode.Key? {
        var c = cells
        if (c == null || c.keyboard !== keyboard) {
            val m = IdentityHashMap<Key, dev.vibeboard.engine.decode.Key>()
            for (key in keyboard.sortedKeys) if (!key.isSpacer && kindOf(key.code) != null)
                m[key] = dev.vibeboard.engine.decode.Key(VbTouch.mapKey(key.code), key.x + key.width / 2.0, key.y + (key.height + keyboard.mVerticalGap) / 2.0,
                    (key.width + key.horizontalGap).toDouble(), (key.height + keyboard.mVerticalGap).toDouble())
            c = Cells(keyboard, m); cells = c
        }
        return c.map[k]
    }

    /** whether [stock] is a function key that may lose area on [keyboard] now */
    @JvmStatic fun plays(keyboard: Keyboard, stock: Key) = on && !KeyPriors.oldRule && kindOf(stock.code) != null && KeyPriors.applicable(keyboard)

    /** the code (mapped) that takes a touch printed on the function key [stock], [TapField.KEEP] when it keeps it or takes no part; [acro]: with the reduced context weight of an acronym-like word ([KeyPriors.decide]) */
    fun decide(s: KeyPriors.Snapshot, keyboard: Keyboard, x: Int, y: Int, stock: Key, why: IntArray?, acro: Boolean = false, odds: DoubleArray? = null): Int {
        if (!plays(keyboard, stock)) return TapField.KEEP
        val cell = cellOf(keyboard, stock) ?: return TapField.KEEP
        val k = kindOf(stock.code)!!
        val r = rates
        return s.field(KeyPriors.mode, KeyPriors.touchTail, acro).decideFunction(x.toDouble(), y.toDouble(), cell, r.share(k, s.prior.touches == 0), r.bias(k), why, odds)
    }

    // ---- what became of a press (main thread)

    /** the first decision of a touch with the snapshot [s]: [out] the key it got, [stock] the printed one, [acro]: decided with the reduced context weight */
    fun noteDown(s: KeyPriors.Snapshot, keyboard: Keyboard, x: Int, y: Int, stock: Key, out: Key, acro: Boolean = false) {
        if (!on || !VbCollect.collectingTaps()) return
        val start = s.prior.touches == 0
        VbCollect.countOnly(PREFIX + ALL + "." + bin(start))
        val k = kindOf(stock.code)
        if (k == null || cellOf(keyboard, stock) == null) return
        val odds = DoubleArray(1)
        decide(s, keyboard, x, y, stock, null, acro, odds)
        val near = HashSet<Int>()
        for (c in s.field(KeyPriors.mode).codes) if (!dev.vibeboard.collect.Keys.isDigit(c) && PriorRule.near(s.geometry, c, x.toDouble(), y.toDouble(), KeyPriors.REACH)) near.add(c)
        watch.down(FnWatch.Press(k, start, 1.0 / (1.0 + exp(-odds[0])), near, if (out === stock) FnWatch.NONE else VbTouch.mapKey(out.code)))
    }

    /** a code is about to be handled ([before]: the code point before the cursor, read only for a Backspace that is being watched) */
    @JvmStatic fun onCode(code: Int, repeat: Boolean, before: () -> Int) { if (on) try { if (VbCollect.collectingTaps()) watch.code(code, repeat, before) else watch.drop() } catch (_: Throwable) { watch.drop() } }
    /** a text was put in (an emoji, a paste, a key with a text) */
    @JvmStatic fun onText() { if (on) try { if (VbCollect.collectingTaps()) watch.text() else watch.drop() } catch (_: Throwable) { watch.drop() } }
    /** a swipe, a pick, a moved cursor, the end of a field: what follows says nothing about the press */
    @JvmStatic fun forget() { try { watch.clear() } catch (_: Throwable) { watch.drop() } }
    /** everything collected was erased: nothing waiting is counted any more (main thread) */
    @JvmStatic fun erased() = watch.drop()

    /** tests */
    fun resetForTest() { on = DEFAULT; rates = Rates.of(emptyMap()); cells = null; watch.drop() }
}

/**
 * Reads from the keys that follow whether a press in a function key's cell was meant (main thread, memory only; nothing but the outcome is counted). A press
 * is a slip only when it was undone at once and the next key is one whose cell is within a key of the touch:
 *  - Emoji, 123, the language key: switched back without using what it opened, then such a key;
 *  - Shift: pressed again (not the double tap of caps lock), then such a key;
 *  - Backspace: the deleted character typed again, then such a key;
 *  - Enter: Backspace, then such a key.
 * Used as it is made for (a symbol, an emoji, a capital, another deletion), it was meant. Anything else (a cursor move, a swipe, half a minute, the end of
 * the field) is unknown and counted as that. A touch that went to another key ([Press.taken]) was a slip if its character stays, and meant if it is deleted
 * at once and the function key pressed.
 */
class FnWatch(private val count: (String, Long) -> Unit, private val now: () -> Long, private val doubleTapMs: () -> Long) {
    /** [expected]: the slip's probability without the learned correction; [near]: the mapped codes of the keys within reach of the touch; [taken]: the key it went to, or [NONE] */
    class Press(val kind: Kind, val start: Boolean, val expected: Double, val near: Set<Int>, val taken: Int) {
        internal var deleted = NONE
        internal var at = 0L
        /** 0: its own code is still to come; 1: it came; 2: it was undone, the next key decides */
        internal var step = 0
    }

    /** the press whose code is still to come, and the one that is waiting for its outcome */
    private var fresh: Press? = null
    private var open: Press? = null

    fun down(p: Press) { p.at = now(); fresh = p }

    /** what is waiting is unknown */
    fun clear() { fresh = null; settle(UNKNOWN) }
    /** what is waiting is not counted at all */
    fun drop() { fresh = null; open = null }

    fun text() {
        fresh = null
        val o = open ?: return
        settle(if (o.taken != NONE) KEPT else if (o.kind == Kind.SHIFT || o.kind == Kind.BACKSPACE || o.kind == Kind.ENTER || o.step == 1) MEANT else UNKNOWN)
    }

    fun code(code: Int, repeat: Boolean, before: () -> Int) {
        val f = fresh?.takeIf { it.step == 0 }
        fresh = null
        val own = f != null && (if (f.taken != NONE) mapped(code) == f.taken else FnKeys.kindOf(code) == f.kind)
        val o = open
        if (o != null) {
            if (now() - o.at > MAX_MS) settle(UNKNOWN) else next(o, code, repeat)
            // the press is part of undoing the one before: it was meant, whatever follows it
            if (open != null && own && f!!.taken == NONE) { outcome(f, MEANT); return }
        }
        if (own) {
            f!!.step = 1; f.at = now()
            if (f.taken == NONE && f.kind == Kind.BACKSPACE) f.deleted = before()
            if (open == null) open = f
        }
    }

    private fun next(o: Press, code: Int, repeat: Boolean) {
        val k = FnKeys.kindOf(code)
        if (o.taken != NONE) {
            if (o.step == 1) { if (k == Kind.BACKSPACE) o.step = 2 else settle(KEPT) }
            else settle(if (k == o.kind) BACK else TAKEN_LOST)
            return
        }
        if (o.step == 2) {
            if (o.kind == Kind.LANGUAGE && k == Kind.LANGUAGE) return   // on to the next language
            settle(if (mapped(code) in o.near) SLIPPED else UNKNOWN)
            return
        }
        val back = code == KeyCode.ALPHA || k == Kind.SYMBOLS
        when (o.kind) {
            Kind.EMOJI -> if (back || k == Kind.EMOJI) o.step = 2 else settle(if (code > 0 && code != Constants.CODE_SPACE && code != Constants.CODE_ENTER) MEANT else UNKNOWN)
            Kind.SYMBOLS -> if (back) o.step = 2 else settle(if (code > 0) MEANT else UNKNOWN)
            Kind.LANGUAGE -> if (k == Kind.LANGUAGE) o.step = 2 else settle(if (code > 0) MEANT else UNKNOWN)
            Kind.SHIFT -> when {
                k == Kind.SHIFT -> if (now() - o.at <= doubleTapMs()) settle(MEANT) else o.step = 2
                // inside a word a capital of a key beside the touch may be the second try at that letter
                code > 0 -> settle(if (!o.start && mapped(code) in o.near) UNKNOWN else MEANT)
                else -> settle(UNKNOWN)
            }
            Kind.BACKSPACE -> when {
                repeat || k == Kind.BACKSPACE -> settle(MEANT)
                o.deleted > 0 && code == o.deleted -> o.step = 2
                else -> settle(if (code > 0) MEANT else UNKNOWN)
            }
            Kind.ENTER -> if (k == Kind.BACKSPACE && !repeat) o.step = 2 else settle(if (code > 0) MEANT else UNKNOWN)
        }
    }

    private fun mapped(code: Int) = VbTouch.mapKey(code)

    private fun settle(what: String) { val o = open ?: return; open = null; outcome(o, if (what == UNKNOWN && o.taken != NONE) TAKEN_LOST else what) }

    private fun outcome(p: Press, what: String) {
        count("${p.kind.id}.${FnKeys.bin(p.start)}.$what", 1)
        if (what != UNKNOWN && what != TAKEN_LOST) Math.round(p.expected * 1000).let { if (it > 0) count("${p.kind.id}.${FnKeys.EXPECTED}", it) }
    }

    companion object {
        const val NONE = Int.MIN_VALUE
        /** a press whose outcome is not known after this time is unknown */
        const val MAX_MS = 30_000L
        private const val MEANT = FnKeys.INTENDED
        private const val SLIPPED = FnKeys.SLIP
        private const val UNKNOWN = FnKeys.UNKNOWN
        private const val KEPT = FnKeys.TAKEN_KEPT
        private const val BACK = FnKeys.TAKEN_BACK
        private const val TAKEN_LOST = FnKeys.TAKEN_UNKNOWN
    }
}
