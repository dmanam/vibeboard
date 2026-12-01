// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.os.SystemClock
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.PopupKeysKeyboard
import java.util.concurrent.ConcurrentHashMap

/**
 * Personal hit regions: which key a touch is assigned to follows where the typist's thumbs land (see [OffsetBuilder]), not the
 * printed cells. HeliBoard's [helium314.keyboard.keyboard.KeyDetector] asks [keyHitFor] when a keyboard is set and when a new
 * touch begins with no other finger down, and keeps what it got for the whole touch, so press, move and release agree.
 *
 * The offsets are built off the main thread from a snapshot of the collector's statistics when a keyboard is shown, at most every
 * [REBUILD_MS] per geometry (and again once the stored statistics have been loaded). Until a table exists, with the setting off,
 * in popups and in layouts that are not an alphabet, the stock detection is used unchanged.
 */
object HitEngine {
    const val PREF = "vb_personal_hit_regions"
    const val DEFAULT = true
    /** how far the space bar's top edge may move up into the letter row: "off", "cautious" or "bold" (see [SpaceEdgeMode]; only effective with the personal hit regions on) */
    const val SPACE_PREF = "vb_space_edge"
    /** the earlier on/off switch; false there means "off" while the new setting has not been chosen */
    const val LEGACY_SPACE_PREF = "vb_hit_regions_space"
    const val SPACE_DEFAULT = SpaceEdgeMode.DEFAULT_PREF
    const val REBUILD_MS = 3 * 60 * 1000L

    /** the setting; read from the preferences at the start of a field */
    @Volatile @JvmField var enabled = DEFAULT
    @Volatile var spaceMode = SpaceEdgeMode.DEFAULT; private set
    /** whether the edge may move at all (not "off") */
    var spaceEnabled: Boolean
        get() = spaceMode != SpaceEdgeMode.OFF
        set(v) { setSpaceMode(if (v) SpaceEdgeMode.DEFAULT else SpaceEdgeMode.OFF) }

    /** A change between "cautious" and "bold" needs new offsets (the guard is part of them): they are rebuilt when the next keyboard is shown. */
    @JvmStatic fun setSpaceMode(mode: SpaceEdgeMode) { if (mode != spaceMode) { spaceMode = mode; invalidate() } }

    /** the mode from the preferences: the new string setting, else the old switch, else the default */
    @JvmStatic fun spaceModeFrom(p: android.content.SharedPreferences): SpaceEdgeMode =
        spaceModeOf(if (p.contains(SPACE_PREF)) p.getString(SPACE_PREF, SPACE_DEFAULT) else null, if (p.contains(LEGACY_SPACE_PREF)) p.getBoolean(LEGACY_SPACE_PREF, true) else null)

    /** [chosen]: the new setting if it was ever set; [legacyOn]: the old on/off switch if it was ever set (false = the user turned the wider bar off) */
    @JvmStatic fun spaceModeOf(chosen: String?, legacyOn: Boolean?): SpaceEdgeMode =
        if (chosen != null) SpaceEdgeMode.of(chosen) else if (legacyOn == false) SpaceEdgeMode.OFF else SpaceEdgeMode.of(SPACE_DEFAULT)

    private class Entry(val table: OffsetTable)

    private val tables = ConcurrentHashMap<String, Entry>()

    /** changes whenever a table is installed or everything is reset: a rebuild that was started earlier must not overwrite a newer table */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    private val requested = ConcurrentHashMap<String, Long>()

    // main thread only
    private var cacheKeyboard: Keyboard? = null
    private var cacheTable: OffsetTable? = null
    private var cacheHit: KeyHit? = null
    private var cacheSpace = true

    /** A keyboard was set on the main keyboard view: schedules the rebuild of the offsets for its geometry if due. */
    @JvmStatic fun keyboardShown(keyboard: Keyboard) {
        if (!enabled || !applicable(keyboard)) return
        val geometry = VbTouch.geometryFor(keyboard) ?: return
        val signature = geometry.profile.signature
        val now = SystemClock.uptimeMillis()
        val last = requested[signature]
        if (last != null && now - last < REBUILD_MS) return
        requested[signature] = now
        val started = generation.get(); val mode = spaceMode
        VbCollect.background {
            val data = VbCollect.data() ?: return@background
            val table = OffsetBuilder.build(data.stats.snapshot(), geometry, OffsetBuilder.Params(space = mode.params()))
            if (generation.get() == started) { tables[signature] = Entry(table); KeyViz.changed() }   // the regions changed: the key-target view redraws
            data.stats.setHitOffsets(geometry, table.rows()) // for the export; refused in a private field ([dev.vibeboard.collect.Keep]), the table above is used all the same
        }
    }

    /** The statistics changed a lot (loaded from disk): rebuild at the next opportunity. */
    @JvmStatic fun invalidate() { requested.clear() }

    /** Installs a table (tests, and the builder's result for other geometries). */
    @JvmStatic fun install(table: OffsetTable) { generation.incrementAndGet(); tables[table.signature] = Entry(table); KeyViz.changed() }

    @JvmStatic fun reset() { generation.incrementAndGet(); tables.clear(); requested.clear(); cacheKeyboard = null; cacheTable = null; cacheHit = null; cacheSpace = true }

    private fun applicable(keyboard: Keyboard) = keyboard !is PopupKeysKeyboard && keyboard.mId.element.isAlphabet

    /** The regions to use for [keyboard] now (main thread), null for the stock detection. Allocation-free when the table did not change. */
    /** what the personal hit regions of [keyboard] are built from (table and space mode; null: none): equal = the same regions on any keyboard object of that layout */
    /** the table of a geometry: the test hook's synthetic one if it is on and has a file ([TestHook]; one volatile read when off), else the built one */
    private fun tableOf(signature: String): OffsetTable? = (if (TestHook.on) TestHook.tableFor(signature) else null) ?: tables[signature]?.table

    @JvmStatic fun hitIdentity(keyboard: Keyboard): Any? = try {
        if (!enabled || !applicable(keyboard)) null else VbTouch.geometryFor(keyboard)?.let { g -> tableOf(g.profile.signature)?.let { listOf(it, spaceMode) } }
    } catch (_: Throwable) { null }

    @JvmStatic fun keyHitFor(keyboard: Keyboard): KeyHit? {
        if (!enabled || !applicable(keyboard)) return null
        val geometry = VbTouch.geometryFor(keyboard) ?: return null
        val table = tableOf(geometry.profile.signature) ?: return null
        val space = spaceMode != SpaceEdgeMode.OFF
        if (keyboard === cacheKeyboard && table === cacheTable && space == cacheSpace) return cacheHit
        val hit = try { KeyHit.build(keyboard, table, VbTouch::mapKey, space = space) } catch (_: Throwable) { null }
        cacheKeyboard = keyboard; cacheTable = table; cacheHit = hit; cacheSpace = space
        return hit
    }

    /** The table in use for a geometry, for tests and the export. */
    @JvmStatic fun tableFor(signature: String): OffsetTable? = tables[signature]?.table
}

/** The guarded entry points the key detector uses: an exception in the personal hit regions means the stock detection for that touch, and a counter. */
object HitGuard {
    /** [block], or [fallback] and one count if it throws (inline: no lambda is allocated) */
    inline fun <T> safely(fallback: T, block: () -> T): T = try { block() } catch (_: Throwable) { failed(); fallback }

    // the three entry points the key detector calls on every touch: plain try/catch, no lambda, no boxing
    @JvmStatic fun keyHitFor(keyboard: helium314.keyboard.keyboard.Keyboard?): KeyHit? =
        try { if (keyboard == null) null else HitEngine.keyHitFor(keyboard) } catch (_: Throwable) { failed(); null }

    @JvmStatic fun detect(hit: KeyHit, x: Int, y: Int, stock: helium314.keyboard.keyboard.Key): helium314.keyboard.keyboard.Key =
        try { hit.detect(x, y, stock) } catch (_: Throwable) { failed(); stock }

    @JvmStatic fun squaredDistanceToEdge(hit: KeyHit, key: helium314.keyboard.keyboard.Key, newKey: helium314.keyboard.keyboard.Key?, x: Int, y: Int): Int =
        try { hit.squaredDistanceToEdge(key, newKey, x, y) } catch (_: Throwable) { failed(); key.squaredDistanceToEdge(x, y) }

    // the key prior (KeyPriors): an exception means no prior for that touch, the decision as it was without it
    @JvmStatic fun keyboardSet(keyboard: helium314.keyboard.keyboard.Keyboard?) =
        try { KeyPriors.keyboardSet(keyboard) } catch (_: Throwable) { failed() }

    @JvmStatic fun priorBegin(touch: PriorTouch, keyboard: helium314.keyboard.keyboard.Keyboard?) =
        try { touch.begin(keyboard) } catch (_: Throwable) { failed(); touch.otherFinger() }

    // a second finger went down while another was down (rollover)
    @JvmStatic fun priorSecond(touch: PriorTouch, keyboard: helium314.keyboard.keyboard.Keyboard?) =
        try { touch.beginSecond(keyboard) } catch (_: Throwable) { failed(); touch.otherFinger() }

    // main-thread time of one touch event (down or up), for the timing log (histogram only)
    @JvmStatic fun touchMainTime(action: Int, ns: Long) =
        try { KeyPriors.touchMainTime(action, ns) } catch (_: Throwable) {}

    @JvmStatic fun prior(touch: PriorTouch, keyboard: helium314.keyboard.keyboard.Keyboard?, x: Int, y: Int, decided: helium314.keyboard.keyboard.Key, stock: helium314.keyboard.keyboard.Key): helium314.keyboard.keyboard.Key =
        try { if (keyboard == null) decided else touch.detect(keyboard, x, y, decided, stock) } catch (_: Throwable) { failed(); decided }

    // the same two steps for the key-target view (KeyDetector.vbDecideAt, any thread): the same functions and the same fallbacks, but nothing is counted
    @JvmStatic fun detectQuiet(hit: KeyHit, x: Int, y: Int, stock: helium314.keyboard.keyboard.Key): helium314.keyboard.keyboard.Key =
        try { hit.detect(x, y, stock) } catch (_: Throwable) { stock }

    /** what [PriorTouch.detect] decides for the first decision of a touch with snapshot [s] */
    @JvmStatic fun priorQuiet(s: KeyPriors.Snapshot, keyboard: helium314.keyboard.keyboard.Keyboard, x: Int, y: Int, decided: helium314.keyboard.keyboard.Key, stock: helium314.keyboard.keyboard.Key, why: IntArray?): helium314.keyboard.keyboard.Key =
        try { KeyPriors.decide(s, keyboard, x, y, decided, stock, why, KeyPriors.acroNow(keyboard)) } catch (_: Throwable) { if (why != null) { why[0] = -1; why[1] = -1 }; decided }

    /** what [PriorTouch.detect] decides for the first decision of a touch with no prior in play, through the decision function without context [f] */
    @JvmStatic fun zeroQuiet(f: dev.vibeboard.engine.decode.TapField, keyboard: helium314.keyboard.keyboard.Keyboard, x: Int, y: Int, decided: helium314.keyboard.keyboard.Key, stock: helium314.keyboard.keyboard.Key, why: IntArray?): helium314.keyboard.keyboard.Key =
        try { KeyPriors.decideZero(f, keyboard, x, y, decided, stock, why) } catch (_: Throwable) { if (why != null) { why[0] = -1; why[1] = -1 }; decided }

    @PublishedApi internal fun failed() { try { dev.vibeboard.collect.VbTouch.counted(dev.vibeboard.collect.Counter.HIT_FAILED) } catch (_: Throwable) {} }
}
