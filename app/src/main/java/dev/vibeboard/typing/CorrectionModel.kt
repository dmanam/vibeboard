// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import dev.vibeboard.collect.SecureStore
import dev.vibeboard.collect.StorePayload
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The pure rules of learned corrections (see [LearnedCorrections]): which changes of a typed string count as a correction,
 * and how capitals are carried over. No Android, no state.
 */
object CorrectionRules {
    /** the key of a string: lower case, the typographic apostrophe as ' */
    fun norm(s: String): String = s.lowercase(Locale.ROOT).replace('’', '\'')

    private fun isWordChar(c: Char) = c.isLetter() || c == '\'' || c == '’' || c == '-'

    /** a word that can be one side of a pair: letters (at least two), apostrophes and hyphens, at most [MAX_LEN] characters */
    fun isWordish(s: String) = s.length in 2..MAX_LEN && s.all(::isWordChar) && s.count { it.isLetter() } >= 2

    /** letter edits a correction of a typed string with [letters] letters may make: none up to 2 letters, 1 for 3 to 4, 2 from 5 on */
    fun allowedEdits(letters: Int) = when { letters <= 2 -> 0; letters <= 4 -> 1; else -> 2 }

    /**
     * Whether [y] is a small edit of the typed string [x], the only kind of change that is learned: the same letters with apostrophes or hyphens
     * added or removed (dont / don't, its / it's), or at most [allowedEdits] letter edits (insert, delete, replace, swap of neighbors; teh / the).
     * Capitals do not count as edits, but a change of capitals only is not a correction here (that is learned capitals' job), and neither is
     * anything longer apart (good / great: a rephrase).
     */
    fun isSmallEdit(x: String, y: String): Boolean {
        if (!isWordish(x) || !isWordish(y)) return false
        if (norm(x) == norm(y)) return false
        val lx = norm(x).filter { it.isLetter() }
        val ly = norm(y).filter { it.isLetter() }
        if (lx == ly) return true
        val max = allowedEdits(lx.length)
        return max > 0 && distance(lx, ly, max) <= max
    }

    /** a pick that only completes what was typed (hel -> hello) is no correction */
    fun isCompletion(typed: String, picked: String) = picked.length > typed.length && norm(picked).startsWith(norm(typed))

    /** optimal string alignment distance (Damerau-Levenshtein with adjacent swaps); anything above [max] is returned as max + 1 */
    fun distance(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        val n = a.length; val m = b.length
        var pp = IntArray(m + 1); var p = IntArray(m + 1) { it }; var c = IntArray(m + 1)
        for (i in 1..n) {
            c[0] = i
            var rowMin = c[0]
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = min(min(p[j] + 1, c[j - 1] + 1), p[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = min(v, pp[j - 2] + 1)
                c[j] = v
                rowMin = min(rowMin, v)
            }
            if (rowMin > max) return max + 1
            val t = pp; pp = p; p = c; c = t
        }
        return min(p[m], max + 1)
    }

    /**
     * The form of [y] that is stored for the typed string [x]: a capital at the start (a sentence start, or the keyboard's automatic capital) is not part of
     * the correction, and neither are all-capitals the typed string had too. Forms with capitals inside (iPhone, NASA) are kept as they are.
     */
    fun storedForm(x: String, y: String): String {
        val xl = x.filter { it.isLetter() }
        val yl = y.filter { it.isLetter() }
        if (yl.isEmpty()) return y
        if (xl.length >= 2 && xl.all { it.isUpperCase() } && yl.all { it.isUpperCase() }) return y.lowercase(Locale.ROOT)
        if (yl[0].isUpperCase() && yl.drop(1).none { it.isUpperCase() }) return y.replaceFirstChar { it.lowercaseChar() }
        return y
    }

    /** [stored] in the capitals of the typed string [typed]: all capitals, a capital first letter, or as stored */
    fun applyCase(typed: String, stored: String): String {
        val tl = typed.filter { it.isLetter() }
        if (tl.isEmpty()) return stored
        if (tl.length >= 2 && tl.all { it.isUpperCase() }) return stored.uppercase(Locale.ROOT)
        if (tl[0].isUpperCase()) return stored.replaceFirstChar { it.uppercaseChar() }
        return stored
    }

    const val MAX_LEN = 32
}

/**
 * The learned pairs: typed string X (the key, [CorrectionRules.norm]) -> word Y, with fading counts of "X was corrected to Y" and "X was typed and
 * left as it was (or ended as something else)", kept apart for the first word of a sentence or message ([START]) and every other position ([MID]).
 * A pair exists only from the user's first correction of X to Y on: typing X without a pair stores nothing.
 *
 * Fading: every count halves in [halfLifeHours] (default [HALF_LIFE_DAYS] days) of wall-clock time, so the share of corrections stays what it was,
 * and only the absolute evidence fades.
 *
 * Decisions ([decision]) per position bucket: see [Decision]; the thresholds are the constants below.
 *
 * What the user taught from the correction log's review screen lives here too (same file, same rules):
 * - blocked pairs X -> Z ([block]): no corrector may turn X into Z (see [blocks]); a pair X -> Z is never created or used while blocked;
 * - protected strings X ([protect]): no corrector may change X at all;
 * - taught pairs ([teach]): a pair created or strengthened by hand, marked so that the list can say so.
 *
 * Swiped words have pairs of their own ([observeSwipe], [swipeDecision]; same counts and thresholds): X is the word a swipe came out as, Y the word the user put in its
 * place. What is blocked or protected holds for them too; nothing else is shared, because a swipe's confusions are words of a similar path, not typed strings.
 *
 * Persisted as text (gzip inside [SecureStore]): a header line, then one line per pair (7 tab-separated fields), then one line per taught mark
 * ("T", X, Y), blocked pair ("B", X, Z), protected string ("P", X) and swiped pair ("S" and the 7 fields). Older readers skip those lines.
 */
class CorrectionModel(private val halfLifeHours: Double = HALF_LIFE_DAYS * 24.0) : StorePayload {
    class Pair internal constructor(val typed: String, val word: String, /** a pair of swiped words */ val swiped: Boolean = false) {
        internal val c = DoubleArray(2)
        internal val k = DoubleArray(2)
        internal var hour = 0L
        /** created or strengthened by hand on the review screen */
        var taught = false; internal set
        fun corrected(pos: Int) = c[pos]
        fun left(pos: Int) = k[pos]
        val correctedTotal get() = c[0] + c[1]
        val leftTotal get() = k[0] + k[1]
    }

    /** what the pair says for one position: [automatic] (replace the typed string), [offer] (show the word in the strip), and the decoder's prior in nats */
    class Decision(val pair: Pair, val automatic: Boolean, val offer: Boolean, val prior: Double)

    /** what an observation did to the pairs of its typed string (for the numbers-only counters) */
    enum class Effect { NONE, AGAINST, NEW_PAIR, CORRECTED, UNDONE }

    private val byKey = LinkedHashMap<String, ArrayList<Pair>>() // least recently used first
    /** the pairs of swiped words, by the word the swipe came out as */
    private val swipes = LinkedHashMap<String, ArrayList<Pair>>()
    private var changes = 0L
    /** blocked pairs "X\tZ" (normalized), oldest first */
    private val blocked = LinkedHashSet<String>()
    /** protected typed strings (normalized), oldest first */
    private val protectedSet = LinkedHashSet<String>()

    private fun bkey(typed: String, word: String) = CorrectionRules.norm(typed) + "\t" + CorrectionRules.norm(word)

    /**
     * Whether a corrector must not turn [typed] into [out]: [typed] is protected, or the pair is blocked. A two-word output ("a b") is blocked as one
     * string. Equal strings (only capitals differ) are never blocked. Any thread; a hash lookup.
     */
    @Synchronized fun blocks(typed: String, out: String?): Boolean {
        if (out == null || (blocked.isEmpty() && protectedSet.isEmpty())) return false
        val t = CorrectionRules.norm(typed)
        val o = CorrectionRules.norm(out)
        if (t == o) return false
        return t in protectedSet || (t + "\t" + o) in blocked
    }
    @Synchronized fun isBlocked(typed: String, word: String) = bkey(typed, word) in blocked
    @Synchronized fun isProtected(typed: String) = CorrectionRules.norm(typed) in protectedSet

    /** "never make this correction": true if it was not blocked before */
    @Synchronized fun block(typed: String, word: String): Boolean {
        if (CorrectionRules.norm(typed) == CorrectionRules.norm(word) || !blocked.add(bkey(typed, word))) return false
        while (blocked.size > MAX_TAUGHT) blocked.remove(blocked.first())
        changes++; return true
    }
    @Synchronized fun unblock(typed: String, word: String): Boolean = blocked.remove(bkey(typed, word)).also { if (it) changes++ }

    /** "keep this word as typed": true if it was not protected before */
    @Synchronized fun protect(typed: String): Boolean {
        if (!protectedSet.add(CorrectionRules.norm(typed))) return false
        while (protectedSet.size > MAX_TAUGHT) protectedSet.remove(protectedSet.first())
        changes++; return true
    }
    @Synchronized fun unprotect(typed: String): Boolean = protectedSet.remove(CorrectionRules.norm(typed)).also { if (it) changes++ }

    /** blocked pairs (typed, word), most recent first */
    @Synchronized fun blockedPairs(): List<kotlin.Pair<String, String>> = blocked.toList().asReversed().map { it.substringBefore('\t') to it.substringAfter('\t') }
    /** protected strings, most recent first */
    @Synchronized fun protectedWords(): List<String> = protectedSet.toList().asReversed()
    @Synchronized fun blockedCount() = blocked.size
    @Synchronized fun protectedCount() = protectedSet.size
    @Synchronized fun taughtCount() = byKey.values.sumOf { l -> l.count { it.taught } }

    /**
     * "It should have been [word]": creates the pair [typed] -> [word] or strengthens it so that it is automatic at [pos] now: its corrections there
     * become at least [TAUGHT_CORRECTIONS] and three times what is counted against it there. Unblocks the pair and unprotects [typed] (the newest
     * instruction wins). Returns the corrections added (for an exact undo with [untaught]), or a negative number if the pair cannot be stored.
     */
    @Synchronized fun teach(typed: String, word: String, pos: Int, hour: Long): Double {
        if (!CorrectionRules.isWordish(typed) || !CorrectionRules.isWordish(word) || CorrectionRules.norm(typed) == CorrectionRules.norm(word)) return -1.0
        val key = CorrectionRules.norm(typed)
        val list = byKey.remove(key) ?: ArrayList()
        val stored = CorrectionRules.storedForm(typed, word)
        var p = list.firstOrNull { CorrectionRules.norm(it.word) == CorrectionRules.norm(stored) }
        if (p == null) {
            p = Pair(key, stored); p.hour = hour
            list.add(p)
            if (list.size > MAX_WORDS_PER_KEY) list.remove(list.filter { it !== p }.minByOrNull { it.correctedTotal - it.leftTotal * 0.25 })
        } else decay(p, hour)
        val target = max(TAUGHT_CORRECTIONS, AUTO_SHARE / (1 - AUTO_SHARE) * p.k[pos] + 0.01)
        val added = max(0.0, target - p.c[pos])
        p.c[pos] += added
        p.taught = true
        byKey[key] = list
        while (byKey.size > MAX_PAIRS) byKey.remove(byKey.keys.first())
        blocked.remove(bkey(typed, stored)); protectedSet.remove(key)
        changes++
        return added
    }

    /** undoes [teach]: takes the [added] corrections off again at [pos]; the pair goes when nothing is left of it */
    @Synchronized fun untaught(typed: String, word: String, pos: Int, added: Double): Boolean {
        val key = CorrectionRules.norm(typed)
        val list = byKey[key] ?: return false
        val p = list.firstOrNull { CorrectionRules.norm(it.word) == CorrectionRules.norm(word) } ?: return false
        p.c[pos] = max(0.0, p.c[pos] - added)
        p.taught = false
        list.removeAll { dead(it) }
        if (list.isEmpty()) byKey.remove(key)
        changes++
        return true
    }

    private fun decay(p: Pair, hour: Long) {
        if (hour > p.hour) {
            if (halfLifeHours.isFinite() && halfLifeHours > 0) {
                val f = 0.5.pow((hour - p.hour) / halfLifeHours)
                for (i in 0..1) { p.c[i] *= f; p.k[i] *= f }
            }
            p.hour = hour
        }
    }

    /**
     * One finished occurrence of the typed string [typed] at position [pos], which ended as [outcome] (the typed string itself when it was left).
     * Every pair of [typed] gets one count: a correction if [outcome] is its word, [UNDO_WEIGHT] against it if it is [undoOf] (the word an automatic
     * correction had put there and the user restored the typed string), otherwise one against. [create]: [outcome] is the user's own correction of
     * [typed] (see [CorrectionRules.isSmallEdit]); without a pair for it, one is created with this first correction.
     */
    @Synchronized fun observe(typed: String, outcome: String, pos: Int, create: Boolean, undoOf: String?, hour: Long): Effect = observeIn(byKey, typed, outcome, pos, create, undoOf, hour)

    /** The same for a swipe that came out as [word] and ended as [outcome] ([create]: the user put it there and the swipe's own candidates hold it). */
    @Synchronized fun observeSwipe(word: String, outcome: String, pos: Int, create: Boolean, undoOf: String?, hour: Long): Effect =
        observeIn(swipes, word, outcome, pos, create && CorrectionRules.isWordish(word) && CorrectionRules.isWordish(outcome) && CorrectionRules.norm(word) != CorrectionRules.norm(outcome), undoOf, hour)

    private fun observeIn(map: LinkedHashMap<String, ArrayList<Pair>>, typed: String, outcome: String, pos: Int, create: Boolean, undoOf: String?, hour: Long): Effect {
        val key = CorrectionRules.norm(typed)
        var list = map.remove(key)
        if (list == null) {
            if (!create) return Effect.NONE
            list = ArrayList()
        }
        val o = CorrectionRules.norm(outcome)
        val u = undoOf?.let { CorrectionRules.norm(it) }
        var effect = Effect.AGAINST
        var matched = false
        for (p in list) {
            decay(p, hour)
            val w = CorrectionRules.norm(p.word)
            when {
                w == o -> { p.c[pos] += 1.0; matched = true; effect = Effect.CORRECTED }
                w == u -> { p.k[pos] += UNDO_WEIGHT; if (effect == Effect.AGAINST) effect = Effect.UNDONE }
                else -> p.k[pos] += 1.0
            }
        }
        if (create && !matched && (key + "\t" + o) !in blocked) { // a blocked pair is never learned again
            val p = Pair(key, CorrectionRules.storedForm(typed, outcome), swiped = map === swipes)
            p.c[pos] = 1.0; p.hour = hour
            list.add(p)
            effect = Effect.NEW_PAIR
            if (list.size > MAX_WORDS_PER_KEY) list.remove(list.minByOrNull { it.correctedTotal - it.leftTotal * 0.25 })
        }
        list.removeAll { dead(it) }
        if (list.isNotEmpty()) map[key] = list
        while (map.size > MAX_PAIRS) map.remove(map.keys.first())
        changes++
        return effect
    }

    /** a pair with almost no evidence or no correction left, or one the user leaves alone nine times out of ten in every position */
    private fun dead(p: Pair): Boolean {
        val c = p.correctedTotal; val n = c + p.leftTotal
        if (n < MIN_MASS || c < MIN_MASS / 4) return true
        return n >= 8.0 && (0..1).all { b -> val nb = p.c[b] + p.k[b]; p.c[b] < 0.5 || (nb >= 8.0 && p.c[b] / nb < 0.1) }
    }

    /** The decision for the typed string [typed] at [pos] now, or null (no pair, or nothing worth offering). Of several words, the best for this position. */
    @Synchronized fun decision(typed: String, pos: Int, hour: Long): Decision? = decisionIn(byKey, typed, pos, hour) { true }

    /** The decision for a swipe that came out as [word], among the pairs whose word [possible] holds (the swipe's own candidates). */
    @Synchronized fun swipeDecision(word: String, pos: Int, hour: Long, possible: (String) -> Boolean = { true }): Decision? = decisionIn(swipes, word, pos, hour, possible)

    private fun decisionIn(map: LinkedHashMap<String, ArrayList<Pair>>, typed: String, pos: Int, hour: Long, possible: (String) -> Boolean): Decision? {
        val key = CorrectionRules.norm(typed)
        val list = map[key] ?: return null
        if (key in protectedSet) return null
        var best: Decision? = null
        for (p in list) {
            if ((key + "\t" + CorrectionRules.norm(p.word)) in blocked || !possible(p.word)) continue // the user said never
            val d = decide(p, pos, hour)
            if (!d.automatic && !d.offer) continue
            if (best == null || (d.automatic && !best.automatic) || (d.automatic == best.automatic && d.prior > best.prior)) best = d
        }
        return best
    }

    private fun decide(p: Pair, pos: Int, hour: Long): Decision {
        // read with fading to now, without changing what is stored
        val f = if (hour > p.hour && halfLifeHours.isFinite() && halfLifeHours > 0) 0.5.pow((hour - p.hour) / halfLifeHours) else 1.0
        val c = p.correctedTotal * f; val k = p.leftTotal * f
        val cb = p.c[pos] * f; val kb = p.k[pos] * f
        val own = cb + kb >= BUCKET_OWN
        val share = share(c, k); val shareB = share(cb, kb)
        val automatic = if (own) cb >= MIN_CORRECTIONS && shareB >= AUTO_SHARE
            else c >= MIN_CORRECTIONS && share >= AUTO_SHARE && cb >= MIN_BUCKET_CORRECTIONS && shareB >= FALLBACK_BUCKET_SHARE
        val used = if (own) shareB else share
        val offer = !automatic && c >= OFFER_MIN && used >= OFFER_SHARE
        val rho = used.coerceIn(0.05, 0.95)
        return Decision(p, automatic, offer, ln(rho / (1 - rho)))
    }

    private fun share(c: Double, k: Double) = if (c + k <= 0.0) 0.0 else c / (c + k)

    /** every pair of typed strings, most recently used first (settings list) */
    @Synchronized fun pairs(): List<Pair> = byKey.values.reversed().flatten()

    /** every pair of swiped words, most recently used first */
    @Synchronized fun swipePairs(): List<Pair> = swipes.values.reversed().flatten()

    @Synchronized fun pairCount(): Int = byKey.values.sumOf { it.size }

    /** pairs that are applied automatically in at least one position now */
    @Synchronized fun automaticCount(hour: Long): Int = byKey.values.sumOf { l -> l.count { p -> decide(p, START, hour).automatic || decide(p, MID, hour).automatic } }

    /** forgets one pair ("Forget" in the list); true if it existed */
    @Synchronized fun forget(typed: String, word: String, swiped: Boolean = false): Boolean {
        val key = CorrectionRules.norm(typed)
        val map = if (swiped) swipes else byKey
        val list = map[key] ?: return false
        val removed = list.removeAll { it.word == word }
        if (list.isEmpty()) map.remove(key)
        if (removed) changes++
        return removed
    }

    @Synchronized fun isEmpty() = byKey.isEmpty()

    override fun changeCount() = changes

    @Synchronized override fun clear() { byKey.clear(); swipes.clear(); blocked.clear(); protectedSet.clear(); changes++ }

    @Synchronized override fun encode(): ByteArray {
        val sb = StringBuilder(HEADER).append('\n')
        for (map in listOf(byKey, swipes)) for ((key, list) in map) for (p in list) {
            if (p.swiped) sb.append("S\t")
            sb.append(key).append('\t').append(p.word)
            for (v in doubleArrayOf(p.c[START], p.k[START], p.c[MID], p.k[MID])) sb.append('\t').append(String.format(Locale.ROOT, "%.4f", v))
            sb.append('\t').append(p.hour).append('\n')
        }
        for ((key, list) in byKey) for (p in list) if (p.taught) sb.append("T\t").append(key).append('\t').append(p.word).append('\n')
        for (b in blocked) sb.append("B\t").append(b).append('\n')
        for (x in protectedSet) sb.append("P\t").append(x).append('\n')
        return SecureStore.gzip(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** a taught string: not empty, no tab or line break, at most twice [CorrectionRules.MAX_LEN] (a two-word split) */
    private fun taughtString(s: String) = s.isNotEmpty() && s.length <= 2 * CorrectionRules.MAX_LEN && s.none { it == '\t' || it == '\n' || it == '\r' }

    /** what was stored before everything in memory: pairs unknown here are added (older first), counts of a pair known here are added to it */
    @Synchronized override fun mergeOlder(bytes: ByteArray): Boolean {
        val lines = try { String(SecureStore.gunzip(bytes), Charsets.UTF_8).split('\n') } catch (_: Exception) { return false }
        if (lines.firstOrNull() != HEADER) return false
        val disk = LinkedHashMap<String, ArrayList<Pair>>()
        val swipesOnDisk = LinkedHashMap<String, ArrayList<Pair>>()
        val taughtOnDisk = HashSet<String>()
        val blockedOnDisk = LinkedHashSet<String>(); val protectedOnDisk = LinkedHashSet<String>()
        for (line in lines.drop(1)) {
            var f = line.split('\t')
            val swiped = f.size == 8 && f[0] == "S"
            if (swiped) f = f.drop(1)
            when {
                f.size == 3 && f[0] == "T" -> { taughtOnDisk.add(f[1] + "\t" + f[2]); continue }
                f.size == 3 && f[0] == "B" -> { if (taughtString(f[1]) && taughtString(f[2])) blockedOnDisk.add(CorrectionRules.norm(f[1]) + "\t" + CorrectionRules.norm(f[2])); continue }
                f.size == 2 && f[0] == "P" -> { if (taughtString(f[1])) protectedOnDisk.add(CorrectionRules.norm(f[1])); continue }
            }
            if (f.size != 7) continue
            val v = f.subList(2, 6).map { it.toDoubleOrNull() ?: return@map Double.NaN }
            val hour = f[6].toLongOrNull() ?: continue
            if (v.any { it.isNaN() || it < 0 } || !CorrectionRules.isWordish(f[0]) || !CorrectionRules.isWordish(f[1])) continue
            val p = Pair(f[0], f[1], swiped); p.c[START] = v[0]; p.k[START] = v[1]; p.c[MID] = v[2]; p.k[MID] = v[3]; p.hour = hour
            (if (swiped) swipesOnDisk else disk).getOrPut(f[0]) { ArrayList() }.add(p)
        }
        for (l in disk.values) for (p in l) if ((p.typed + "\t" + p.word) in taughtOnDisk) p.taught = true
        // what was blocked or protected on disk stays so, after what was taught in memory since (the older first)
        val b = LinkedHashSet(blockedOnDisk); b.addAll(blocked); blocked.clear(); blocked.addAll(b)
        val pr = LinkedHashSet(protectedOnDisk); pr.addAll(protectedSet); protectedSet.clear(); protectedSet.addAll(pr)
        while (blocked.size > MAX_TAUGHT) blocked.remove(blocked.first())
        while (protectedSet.size > MAX_TAUGHT) protectedSet.remove(protectedSet.first())
        mergeInto(byKey, disk); mergeInto(swipes, swipesOnDisk)
        changes++ // an import (backup copy, backup file) has to be saved
        return true
    }

    private fun mergeInto(mineAll: LinkedHashMap<String, ArrayList<Pair>>, disk: Map<String, ArrayList<Pair>>) {
        val merged = LinkedHashMap<String, ArrayList<Pair>>()
        for ((key, l) in disk) if (key !in mineAll) merged[key] = l
        for ((key, l) in mineAll) {
            disk[key]?.let { old ->
                for (o in old) {
                    val mine = l.firstOrNull { it.word == o.word }
                    if (mine == null) { l.add(0, o); continue }
                    if (o.taught) mine.taught = true
                    val h = max(mine.hour, o.hour)
                    decay(mine, h); decay(o, h)
                    for (i in 0..1) { mine.c[i] += o.c[i]; mine.k[i] += o.k[i] }
                }
            }
            merged[key] = l
        }
        mineAll.clear(); mineAll.putAll(merged)
        while (mineAll.size > MAX_PAIRS) mineAll.remove(mineAll.keys.first())
    }

    /** the backup copy and the backup file carry the same text as the store's file */
    override fun encodeForTransport(): ByteArray = encode()

    companion object {
        const val START = 0
        const val MID = 1
        const val HALF_LIFE_DAYS = 90.0
        /** "at least 3 corrections": 2.5 lets fading take half a correction (about 70 days for a pair corrected three times and not typed since) */
        const val MIN_CORRECTIONS = 2.5
        /** "corrected at least three times out of four since the first correction" */
        const val AUTO_SHARE = 0.75
        /** a position bucket with this much evidence (3 uses, less fading) decides alone; with less, the pooled counts decide (see [decide]) */
        const val BUCKET_OWN = 2.5
        /** with the pooled counts deciding, the user must have corrected the pair at least once in this position ... */
        const val MIN_BUCKET_CORRECTIONS = 0.75
        /** ... and the position's own share must not contradict (at most as many "left" as corrections) */
        const val FALLBACK_BUCKET_SHARE = 0.5
        /** offered in the strip: at least one correction, and corrected at least one time in four */
        const val OFFER_MIN = 0.75
        const val OFFER_SHARE = 0.25
        /**
         * restoring the typed string after the pair (or the keyboard) replaced it: counts as three "left". A new pair (3 corrections) is off after one
         * undo; for someone who means the typed word one time in five, about one such use in six is replaced wrongly in the long run (two would give one in three)
         */
        const val UNDO_WEIGHT = 3.0
        const val MIN_MASS = 0.2
        const val MAX_PAIRS = 1000
        const val MAX_WORDS_PER_KEY = 3
        /** a taught pair's corrections in its position: automatic at once, and still after about 60 days without use (fading to 2.5) */
        const val TAUGHT_CORRECTIONS = 4.0
        /** at most this many blocked pairs, and this many protected strings (the oldest go first) */
        const val MAX_TAUGHT = 2000
        private const val HEADER = "VBCORR1"
    }
}
