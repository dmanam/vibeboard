// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

/** Which thumb a touch belongs to: left half or right half of the keyboard view. */
enum class Side { L, R }

/** How trustworthy the label (the key the user was aiming at) is. */
enum class Tier { PLAIN, AUTO, PICK, GOLD }

/** Relation of a tap to the tap before it. FIRST: no tap in the previous 1500 ms. */
enum class Ctx { FIRST, SAME, OTHER }

/**
 * Privacy class of the current text field. Everything except NORMAL is excluded from collection ([collected]: something may be kept).
 * [machinery]: the typing machinery (key targets, the decoder, the model's second opinion, missing-space repair, learned corrections and personal
 * words applied, next-word suggestions) runs in the field, reading its taps and text in memory only. NO_LEARNING (the app asked for no personalized
 * learning, or for no suggestions and the keyboard shows them anyway) and INCOGNITO are "private": the machinery runs, nothing is kept ([Keep]).
 * Password, e-mail and address fields, the lock screen and the keyboard's own app keep static regions and HeliBoard's behavior.
 */
enum class FieldClass(val id: Int) {
    NORMAL(0), PASSWORD(1), NO_LEARNING(2), INCOGNITO(3), EMAIL(4), URI(5), OWN_APP(6), LOCKED(7), UNKNOWN(8);
    val collected get() = this == NORMAL
    val machinery get() = this == NORMAL || this == NO_LEARNING || this == INCOGNITO
}

/**
 * Key codes used inside the collect package. Letters are their lower-case code point, so space/apostrophe/comma/period
 * are their ASCII values; function keys are negative. The hooks translate HeliBoard's codes into these.
 */
object Keys {
    const val SPACE = 32
    const val APOSTROPHE = 39
    const val COMMA = 44
    const val PERIOD = 46
    const val BACKSPACE = -1
    const val ENTER = -2
    const val SHIFT = -3
    const val SYMBOLS = -4
    const val OTHER = -9 // any other key on the alphabet layout (emoji, language switch, ...): a tap, but no statistics

    fun isLetter(code: Int) = code > 0 && Character.isLetter(code)
    /** number-row keys: their own code is the code point of the digit */
    fun isDigit(code: Int) = code > 0 && Character.isDigit(code)
    /** symbols of a word that taps are aligned to: letters and digits */
    fun isAlignable(code: Int) = isLetter(code) || isDigit(code)
    fun fold(code: Int) = if (code > 0) Character.toLowerCase(code) else code

    /** Keys that have statistics cells: letters and digits (labeled through words) and the others, whose label is always the key itself (tier plain). */
    fun isTargetKey(code: Int) = isAlignable(code) || code == SPACE || code == APOSTROPHE || code == COMMA || code == PERIOD ||
        code == BACKSPACE || code == ENTER || code == SHIFT || code == SYMBOLS

    fun name(code: Int): String = when {
        code == SPACE -> "space"
        code == APOSTROPHE -> "apostrophe"
        code == COMMA -> "comma"
        code == PERIOD -> "period"
        code == BACKSPACE -> "backspace"
        code == ENTER -> "enter"
        code == SHIFT -> "shift"
        code == SYMBOLS -> "symbols"
        code == OTHER -> "other"
        code > 0 -> String(Character.toChars(code))
        else -> "key$code"
    }
}

/**
 * The geometry a statistic was gathered under. P (pitch) is the width of one letter-key cell in px;
 * all offsets are divided by it. Floats are rounded in [of] so equal geometries compare equal.
 */
data class Profile(
    val landscape: Boolean,
    val widthPx: Int,
    val heightPx: Int,
    val pitch: Float,
    val rowHeight: Float,
    val layout: String,
    val oneHanded: Int, // 0 off, 1 left, 2 right
    val split: Boolean,
    val floating: Boolean,
    val numberRow: Boolean,
    /** [GeometrySignature] of the key table: any change of key positions or sizes is another profile; "" for data stored before it existed */
    val signature: String = "",
) {
    companion object {
        fun of(landscape: Boolean, widthPx: Int, heightPx: Int, pitch: Float, rowHeight: Float, layout: String,
               oneHanded: Int = 0, split: Boolean = false, floating: Boolean = false, numberRow: Boolean = false, signature: String = "") =
            Profile(landscape, widthPx, heightPx, Math.round(pitch * 100f) / 100f, Math.round(rowHeight * 100f) / 100f,
                layout, oneHanded, split, floating, numberRow, signature)
    }
}

/** One key of the table of a profile: center of the full cell and the size of the cell, in keyboard-view px. */
class KeyCell(val code: Int, val cx: Float, val cy: Float, val width: Float, val height: Float)

/**
 * A stable signature of a key table: FNV-1a over the keys in code order with their cell center and size rounded to whole pixels,
 * as 16 hex digits. Two keyboards have the same signature exactly when all those numbers agree.
 */
object GeometrySignature {
    fun of(table: Collection<KeyCell>): String {
        var h = -0x340d631b7bdddcdbL // FNV offset basis
        fun mix(v: Int) { for (s in intArrayOf(0, 8, 16, 24)) { h = (h xor ((v ushr s) and 0xff).toLong()) * 0x100000001b3L } }
        for (k in table.sortedBy { it.code }) { mix(k.code); mix(Math.round(k.cx)); mix(Math.round(k.cy)); mix(Math.round(k.width)); mix(Math.round(k.height)) }
        return "%016x".format(h)
    }
}

/**
 * Key cell centers (keyboard-view px, full cell including the gaps) of the alphabet layout under one [Profile]. The rows of
 * [centers] hold x and y, and optionally the cell width and height.
 */
class KeyGeometry(val profile: Profile, private val centres: Map<Int, FloatArray>) {
    fun hasKey(code: Int) = centres.containsKey(code)
    fun centreX(code: Int) = centres[code]?.get(0) ?: Float.NaN
    fun centreY(code: Int) = centres[code]?.get(1) ?: Float.NaN
    /** Distance in units of P from (x, y) to the center of [code]; +infinity if the layout has no such key. */
    fun distanceInPitches(code: Int, x: Float, y: Float): Float {
        val c = centres[code] ?: return Float.POSITIVE_INFINITY
        return Math.hypot((x - c[0]).toDouble(), (y - c[1]).toDouble()).toFloat() / profile.pitch
    }
    fun keyCodes(): Set<Int> = centres.keys

    /**
     * Distance in units of P from (x, y) to the nearest point of the cell of [code] (0 inside it): for a wide key such as the space
     * bar the center says little. Falls back to the distance to the center if the layout has no size for the key.
     */
    fun distanceToCellInPitches(code: Int, x: Float, y: Float): Float {
        val c = centres[code] ?: return Float.POSITIVE_INFINITY
        if (c.size < 4 || c[2] <= 0f || c[3] <= 0f) return distanceInPitches(code, x, y)
        val dx = maxOf(Math.abs(x - c[0]) - c[2] / 2f, 0f)
        val dy = maxOf(Math.abs(y - c[1]) - c[3] / 2f, 0f)
        return Math.hypot(dx.toDouble(), dy.toDouble()).toFloat() / profile.pitch
    }

    /** whether (x, y) lies in the core of the cell of [code] as the context-aware key targets define it (PriorRule.inCore with fraction [core]: for a letter the central part, that fraction of the half width and half height; for the space bar its whole width below a top band) -- formerly: the central [core] part (that fraction of the half width and half height) of the cell of [code]; null if the layout has no such key or no size for it */
    fun inCore(code: Int, x: Float, y: Float, core: Float): Boolean? {
        val c = centres[code] ?: return null
        if (c.size < 4 || c[2] <= 0f || c[3] <= 0f) return null
        // the rule's own core (a letter: the central part; the space bar: its whole width below a top band), so that the key-shadow zones follow the rule
        return dev.vibeboard.engine.decode.PriorRule.inCore(x.toDouble(), y.toDouble(),
            dev.vibeboard.engine.decode.Key(code, c[0].toDouble(), c[1].toDouble(), c[2].toDouble(), c[3].toDouble()), profile.pitch.toDouble(), core.toDouble())
    }

    /** the table of this geometry, by key code (a size is 0 if it is not known) */
    fun keyTable(): List<KeyCell> = centres.entries.sortedBy { it.key }.map { (code, c) -> KeyCell(code, c[0], c[1], c.getOrElse(2) { 0f }, c.getOrElse(3) { 0f }) }

    private val rowMap: Map<Int, Int> by lazy {
        val t = keyTable().filter { it.cy.isFinite() }.sortedBy { it.cy }
        val heights = t.map { it.height }.filter { it > 0f }.sorted()
        val rowHeight = if (heights.isEmpty()) profile.rowHeight.coerceAtLeast(1f) else heights[heights.size / 2]
        val map = HashMap<Int, Int>()
        var row = -1; var rowCy = Float.NEGATIVE_INFINITY
        for (k in t) {
            if (row < 0 || k.cy - rowCy > 0.5f * rowHeight) { row++; rowCy = k.cy }
            map[k.code] = row
        }
        map
    }

    /** Row of a key, 0 for the top row (the number row if shown), -1 if the layout has no such key: keys whose centers are less than half a row apart share a row. */
    fun rowOf(code: Int): Int = rowMap[code] ?: -1
}

/**
 * One key press on the alphabet layout, in memory only. Coordinates are keyboard-view px as delivered by the touch event,
 * before any key-detection correction. Links to earlier taps are filled in by [TapLinker] when the tap arrives.
 */
class Tap(
    code: Int, // pressed key, see [Keys]; letters are folded to lower case
    val x: Float,
    val y: Float,
    val downMs: Long, // uptime
    val geometry: KeyGeometry,
    val pointerId: Int = 0,
    val major: Float = 0f,
    val minor: Float = 0f,
    val orientation: Float = 0f,
    val pressure: Float = 0f,
) {
    val code: Int = Keys.fold(code)
    var upMs: Long = NO_TIME

    val side: Side = if (x < geometry.profile.widthPx / 2f) Side.L else Side.R
    val pitch: Float get() = geometry.profile.pitch
    val durationMs: Long get() = if (upMs == NO_TIME) -1 else upMs - downMs

    // previous tap of any kind
    var hasPrev = false; var prevCode = 0; var prevX = 0f; var prevY = 0f; var prevDownMs = 0L; var prevSameSide = false
    // previous tap on the same side within 1500 ms
    var hasSame = false; var sameCode = 0; var sameX = 0f; var sameY = 0f; var sameDownMs = 0L
    /** the previous tap's pointer was still down when this one went down */
    var rollover = false
    /** the posture posterior after this tap ([VbPosture]; two thumbs, right only, left only), null if none; memory only (the per-posture sums
     *  of the labeled tap are weighted by it) */
    var posture: FloatArray? = null
    /** the posture the decision of this tap used or would use ([dev.vibeboard.engine.decode.Posture] ordinal); memory only */
    var postureDeciding = 0
    /** the right thumb's share of the one-thumb posterior the decision of this tap used (the weight of the side-unknown mixture); memory only */
    var postureRight = 0.5f
    /**
     * A Space press that the stock detection would have given to a letter key: the movable top edge of the space bar decided it. It
     * is kept out of the Space statistics, which describe what the stock edge let through (the edge's own estimate relies on that).
     */
    var engineGained = false

    /** what the key prior did for this press ([dev.vibeboard.engine.KeyPriors]: NOT_IN_PLAY, NOT_READY, READY_SAME, READY_CHANGED); memory only, counted, never stored per tap */
    var priorState = 0
    /** the press of a second finger while the first was down (rollover), with the key prior in play; memory only (prior.rollover*) */
    var priorSecond = false
    /** [priorState] NOT_READY: why ([dev.vibeboard.engine.KeyPriors] WHY_*); memory only, counted (prior.why.*) */
    var priorWhy = 0
    /** the press was the first of a word (no letters typed yet), the prior in play; memory only (prior.wordstart*) */
    var priorWordStart = false
    /** the prior used came from a computation made ahead of the state (at the touch-down of the previous key, or kept from an earlier identical state); memory only (prior.ahead) */
    var priorAhead = false
    /** at the first tap of a word, the model letter table of the word: 0 not wanted (no model, switch off), 1 missing, 2 there; memory only (prior.model_first*) */
    var priorModel = 0
    /** at the first tap of a word, what produced the state ([dev.vibeboard.engine.KeyPriors] CAUSE_*); memory only, counted (prior.ws.cause.*) */
    var priorCause = 0
    /** the press was the first in a word re-opened by a cursor move (the prior in play); [priorModel] then says whether the model's letter table was there; memory only (prior.resumed*) */
    var priorResumed = false
    /** at the first tap of a word, the age bin of the model table's request ([dev.vibeboard.engine.ModelKeyPriors.AGE_EDGES]; AGE_NEVER: nothing asked) and the kind of the first request (0 commit, 1 speculative, 2 strip, 3 other); memory only (prior.first_age.*) */
    var priorAgeBin = 15
    var priorKind = 0

    /** the printed key under the touch (the stock detection's key, [VbTouch.mapKey] code; [NO_CODE] if not known) and, when the key prior changed the key
     *  (priorState READY_CHANGED), the key the static rule gave ([NO_CODE] otherwise): memory only, for the key-target shadow ([KeyTargetTally]) */
    var stockCode = NO_CODE
    /** the touch was printed on a function key and the option "Key targets over function keys" gave it to this key (the shadows of the other rules leave it out: they have no such rule) */
    var fromFunction = false
    var staticCode = NO_CODE
    /** "Trust taps more in acronyms" ([dev.vibeboard.typing.AcroWord]): the touch's first decision in an acronym-like word, packed ([dev.vibeboard.engine.KeyPriors.noteAcro]): bits 0-1 the kind, 4 the reduced context weight decided, 8 the other rule would have decided another key ([acroAlt]); 0: ordinary word; memory only, counted, and one number in the sampled row */
    var acroInfo = 0
    var acroAlt = NO_CODE

    /** the key prior snapshot (dev.vibeboard.engine.KeyPriors.Snapshot) the touch's first decision used, null if none: memory only, for the model-mixed key-target shadow */
    var priorSnap: Any? = null

    /** Time since the previous tap (down to down); may be negative if the key events arrived out of down order. */
    val gapMs: Long get() = downMs - prevDownMs

    val ctx: Ctx get() = if (!hasPrev || gapMs > CONTEXT_MS) Ctx.FIRST else if (prevSameSide) Ctx.SAME else Ctx.OTHER

    /** Speed bin of the time since the previous tap: 0 <100, 1 <170, 2 <260, 3 <400, 4 <=1500 ms; -1 for [Ctx.FIRST]. */
    val speedBin: Int get() = if (ctx == Ctx.FIRST) -1 else speedBinOf(gapMs)

    companion object {
        const val NO_TIME = Long.MIN_VALUE
        const val NO_CODE = Int.MIN_VALUE
        const val CONTEXT_MS = 1500L
        private val SPEED_LIMITS = longArrayOf(100, 170, 260, 400)
        const val SPEED_BINS = 5
        fun speedBinOf(gapMs: Long): Int {
            for (i in SPEED_LIMITS.indices) if (gapMs < SPEED_LIMITS[i]) return i
            return 4
        }
    }
}

/**
 * Fills in the links of each arriving tap (previous tap, previous same-side tap, rollover). Taps must be offered in the
 * order the keyboard delivers them; the history is dropped when the geometry changes or [reset] is called.
 */
class TapLinker {
    private var prev: Tap? = null
    private var prevL: Tap? = null
    private var prevR: Tap? = null

    fun reset() { prev = null; prevL = null; prevR = null }

    fun link(tap: Tap) {
        val p = prev
        if (p != null && p.geometry.profile != tap.geometry.profile) reset()
        val pp = prev
        if (pp != null) {
            tap.hasPrev = true; tap.prevCode = pp.code; tap.prevX = pp.x; tap.prevY = pp.y; tap.prevDownMs = pp.downMs
            tap.prevSameSide = pp.side == tap.side
            tap.rollover = pp.upMs == Tap.NO_TIME || pp.upMs > tap.downMs
        }
        val s = if (tap.side == Side.L) prevL else prevR
        if (s != null && tap.downMs - s.downMs <= Tap.CONTEXT_MS) {
            tap.hasSame = true; tap.sameCode = s.code; tap.sameX = s.x; tap.sameY = s.y; tap.sameDownMs = s.downMs
        }
        prev = tap
        if (tap.side == Side.L) prevL = tap else prevR = tap
    }
}

/** ISO 8601 week as year*100+week, computed from a day number since 1970-01-01. */
object IsoWeek {
    fun of(epochDay: Long): Int {
        // 1970-01-01 was a Thursday; ISO weekday 1=Mon..7=Sun
        val dow = (((epochDay + 3) % 7 + 7) % 7 + 1).toInt()
        val thursday = epochDay + (4 - dow) // the Thursday of this ISO week decides the year
        val year = yearOf(thursday)
        val jan1 = daysFromCivil(year, 1, 1)
        return year * 100 + ((thursday - jan1) / 7 + 1).toInt()
    }

    private fun yearOf(epochDay: Long): Int { // Howard Hinnant's civil_from_days, year only
        val z = epochDay + 719468
        val era = Math.floorDiv(z, 146097L)
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val m = if (mp < 10) mp + 3 else mp - 9
        return (yoe + era * 400 + (if (m <= 2) 1 else 0)).toInt()
    }

    fun daysFromCivil(y: Int, m: Int, d: Int): Long {
        val yy = if (m <= 2) y - 1 else y
        val era = Math.floorDiv(yy, 400)
        val yoe = yy - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468
    }
}

/** Why the taps of the composing word are not available to the decoder ([Collector.composingTapsWhy]). */
object TapsWhy {
    const val OK = 0
    /** no tap buffer: nothing typed by taps, or the field is not collected */
    const val NO_TAPS = 1
    /** a re-opened (resumed) word */
    const val RESUMED = 2
    /** a character that is not a tap: apostrophe, popup letter, pasted or gesture text */
    const val NON_TAP = 3
    /** the taps do not spell the text the suggestions were computed for */
    const val MISMATCH = 4
}
