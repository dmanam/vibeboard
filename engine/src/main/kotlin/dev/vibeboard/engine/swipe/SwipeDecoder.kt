// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.Sym
import dev.vibeboard.engine.personal.PersonalLm
import kotlin.math.exp
import kotlin.math.max

/** One ranked word: [logLik] = log P(trace | word), [logLm] = log P(word | context), [score] = logLm + alpha * logLik, [posterior] among the list. */
class SwipeCandidate(val word: String, val logLik: Double, val logLm: Double, val score: Double, var posterior: Double = 0.0,
                     /** true if the word came from the user's lexicon */ val user: Boolean = false,
                     /** the background's share of [logLm]: without the personal weight ([PersonalLm]) and the stored frequency of a user word; the rest is the user's own words' part */
                     val logLmBase: Double = logLm)

/** Words the search found for one trace, before the language model: [lex] index 0 = main lexicon, 1 = user lexicon. */
class Shortlist(val trace: Resampled, val words: List<String>, val lexOf: IntArray, val wordIdx: IntArray, val searchCost: DoubleArray, val tokens: Long)

/**
 * Swipe decoder: P(word | trace, context) proportional to P_lm(word | context) x P(trace | word)^alpha over the words of a lexicon trie (and an
 * optional small trie of the user's own words, [userLex], which the caller may replace at idle moments).
 *
 * Stage 1 (search): time-synchronous token passing over the trie(s), ASR style. A token = (trie node, state on the straight segment from the previous
 * key to the node's key); all live tokens have explained the same prefix of the resampled trace, so their costs compare directly and a beam
 * prunes them. A token that passes its key's via-point continues into the node's children; doubled letters and apostrophes add no segment.
 * Stage 2 (rescoring): the full [SwipeScorer] likelihood for the shortlist, then the language model.
 * Not thread-safe (scratch buffers): one instance per thread; the lexicons are read-only and may be shared.
 */
class SwipeDecoder(val lex: Lexicon, geometry: KeyboardGeometry, val params: SwipeParams = SwipeParams()) {
    val keys = SwipeKeys(geometry, params)
    val scorer = SwipeScorer(keys, params)
    private val pitch = geometry.pitch

    /** Per-trie node tables. */
    private class TrieInfo(val lex: Lexicon) {
        val sym = IntArray(lex.nodeCount) { -1 }       // key of the node (0..25), -1 none
        val prev = IntArray(lex.nodeCount) { -1 }      // key the segment into the node starts at; -1 for a first letter
        val free = BooleanArray(lex.nodeCount)         // doubled letter or apostrophe: no segment of its own
        val nKeys = IntArray(lex.nodeCount)            // keys on the path so far
        init {
            val stack = IntArray(lex.nodeCount); var sp = 0; stack[sp++] = 0
            while (sp > 0) {
                val n = stack[--sp]
                for (e in lex.childStart[n] until lex.childStart[n + 1]) {
                    val c = lex.childNode[e]; val s = lex.childSym[e].toInt()
                    if (s == Sym.APOS || (n != 0 && sym[n] == s)) { sym[c] = sym[n]; prev[c] = prev[n]; free[c] = true; nKeys[c] = nKeys[n] }
                    else if (s in 0 until 26) { sym[c] = s; prev[c] = sym[n]; nKeys[c] = nKeys[n] + 1 }
                    stack[sp++] = c
                }
            }
        }
    }

    private val tries = ArrayList<TrieInfo>().apply { add(TrieInfo(lex)) }

    /** The user's words (history, personal dictionary, contacts) as a second trie, on the main lexicon's probability scale; null for none. */
    var userLex: Lexicon? = null
        set(v) { field = v; while (tries.size > 1) tries.removeAt(1); if (v != null) tries.add(TrieInfo(v)) }

    // tokens: trie, node, state, cost
    private var cT = IntArray(1024); private var cN = IntArray(1024); private var cQ = IntArray(1024); private var cC = DoubleArray(1024); private var cn = 0
    private var nT = IntArray(1024); private var nN = IntArray(1024); private var nQ = IntArray(1024); private var nC = DoubleArray(1024); private var nn = 0
    private var hash = IntArray(1 shl 13); private var used = IntArray(1024); private var nUsed = 0
    private var score = DoubleArray(1024); private var sel = DoubleArray(1024)
    private val lenTab = IntArray(26 * 26)
    private var tokensTouched = 0L

    // per-step emission inputs
    private var ex = 0.0; private var ey = 0.0; private var eh0 = 0.0; private var eW = 0.0; private var cap = 0.0; private var capOn = false

    private fun len(ti: TrieInfo, n: Int): Int { val a = ti.prev[n]; return if (ti.free[n] || a < 0) 0 else lenTab[a * 26 + ti.sym[n]] }

    private fun emit(ti: TrieInfo, n: Int, q: Int): Double {
        val b = ti.sym[n]; val a = ti.prev[n]
        val x: Double; val y: Double
        val l = len(ti, n)
        if (l == 0 || q >= l) { x = keys.x[b]; y = keys.y[b] }
        else { val f = q.toDouble() / l; x = keys.x[a] + f * (keys.x[b] - keys.x[a]); y = keys.y[a] + f * (keys.y[b] - keys.y[a]) }
        val dx = ex - x; val dy = ey - y
        val e = (dx * dx + dy * dy) * eh0
        return eW * (if (capOn && e > cap) cap else e)
    }

    private fun put(t: Int, n: Int, q: Int, cost: Double) {
        val key = (t.toLong() shl 40) or (n.toLong() shl 10) or q.toLong()
        val mask = hash.size - 1
        var h = ((key * -0x61c8864680b583ebL) ushr 40).toInt() and mask
        while (true) {
            val s = hash[h]
            if (s == 0) break
            val i = s - 1
            if (nT[i] == t && nN[i] == n && nQ[i] == q) { if (cost < nC[i]) nC[i] = cost; return }
            h = (h + 1) and mask
        }
        if (nn == nT.size) { val c = nn * 2; nT = nT.copyOf(c); nN = nN.copyOf(c); nQ = nQ.copyOf(c); nC = nC.copyOf(c) }
        nT[nn] = t; nN[nn] = n; nQ[nn] = q; nC[nn] = cost; nn++
        hash[h] = nn
        if (nUsed == used.size) used = used.copyOf(nUsed * 2)
        used[nUsed++] = h
        tokensTouched++
        if (nn * 2 > hash.size) rehash()
    }

    private fun rehash() {
        hash = IntArray(hash.size * 2); nUsed = 0
        val mask = hash.size - 1
        for (i in 0 until nn) {
            val key = (nT[i].toLong() shl 40) or (nN[i].toLong() shl 10) or nQ[i].toLong()
            var h = ((key * -0x61c8864680b583ebL) ushr 40).toInt() and mask
            while (hash[h] != 0) h = (h + 1) and mask
            hash[h] = i + 1
            if (nUsed == used.size) used = used.copyOf(nUsed * 2)
            used[nUsed++] = h
        }
    }

    /** Adds a token with its emission; at a via-point also its free descendants (doubled letters, apostrophes) at the same place. */
    private fun addEmit(t: Int, n: Int, q: Int, cost: Double) {
        val ti = tries[t]
        val c = cost + emit(ti, n, q)
        put(t, n, q, c)
        if (q >= len(ti, n)) closure(t, ti, n, c)
    }

    private fun closure(t: Int, ti: TrieInfo, n: Int, c: Double) {
        val lx = ti.lex
        for (e in lx.childStart[n] until lx.childStart[n + 1]) {
            val ch = lx.childNode[e]
            if (ti.free[ch]) { put(t, ch, 0, c); closure(t, ti, ch, c) }
        }
    }

    /** A token passing its via-point with [rem] states left over continues on the segments into the children. */
    private fun expand(t: Int, ti: TrieInfo, n: Int, rem: Int, cost: Double) {
        val lx = ti.lex
        for (e in lx.childStart[n] until lx.childStart[n + 1]) {
            val ch = lx.childNode[e]
            if (ti.free[ch]) { expand(t, ti, ch, rem, cost); continue }
            if (ti.sym[ch] < 0) continue
            if (rem <= len(ti, ch)) addEmit(t, ch, rem, cost)
        }
    }

    private fun swap() {
        var a = cT; cT = nT; nT = a; a = cN; cN = nN; nN = a; a = cQ; cQ = nQ; nQ = a
        val d = cC; cC = nC; nC = d; cn = nn; nn = 0
        for (i in 0 until nUsed) hash[used[i]] = 0
        nUsed = 0
    }

    /** Keeps the tokens within [SwipeParams.prune] of the best pruning score and at most [SwipeParams.beam] of them. */
    private var curBeam = 600; private var curPrune = 12.0
    private fun prune(laScale: Double) {
        if (cn == 0) return
        if (score.size < cn) { score = DoubleArray(cn * 2); sel = DoubleArray(cn * 2) }
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until cn) { val s = cC[i] - laScale * tries[cT[i]].lex.maxLp[cN[i]]; score[i] = s; if (s < best) best = s }
        var thr = best + curPrune
        var k = 0
        for (i in 0 until cn) if (score[i] <= thr) sel[k++] = score[i]
        if (k > curBeam) thr = quickSelect(sel, k, curBeam - 1)
        var j = 0
        for (i in 0 until cn) if (score[i] <= thr) { cT[j] = cT[i]; cN[j] = cN[i]; cQ[j] = cQ[i]; cC[j] = cC[i]; j++ }
        cn = j
    }

    /** Stage 1: words whose path fits the trace, or null if the trace is a tap (never left its first key). */
    fun shortlist(trace: SwipeTrace): Shortlist? {
        val r = Resampled.of(trace, pitch, params.step, params.minPoints, params.maxPoints, params.minLength) ?: return null
        val s = search(r)
        // a swipe the first pass found (almost) nothing for gets a second, wider pass: rare, and an empty result types nothing
        if (params.retryBeam > params.beam && s.words.size < params.retryMin) return search(r, params.retryBeam, params.prune * 1.5)
        return s
    }

    fun search(r: Resampled, beam: Int = params.beam, pruneNats: Double = params.prune): Shortlist {
        curBeam = beam; curPrune = pruneNats
        val p = params
        val w = r.spacing / p.corr
        for (a in 0 until 26) for (b in 0 until 26) lenTab[a * 26 + b] = if (a == b) 0 else max(1, Math.round(keys.dist(a, b) / r.spacing).toInt()).coerceAtMost(1000)
        val tc = DoubleArray(4) { -w * kotlin.math.ln(p.trans[it]) }
        eh0 = 1 / (2 * p.searchSigma * p.searchSigma); eW = w; cap = p.searchCap; capOn = p.searchCap > 0
        val laScale = p.lookahead / p.alpha
        tokensTouched = 0
        nn = 0; nUsed = 0
        // first point: the touch-down term plus the first emission
        ex = r.x[0] - p.muX; ey = r.y[0] - p.muY
        val ss = max(p.sStart, p.searchSigma); val sh = 1 / (2 * ss * ss)
        for ((t, ti) in tries.withIndex()) {
            val lx = ti.lex
            for (e in lx.childStart[0] until lx.childStart[1]) {
                val ch = lx.childNode[e]; val s = ti.sym[ch]
                if (s < 0) continue
                val dx = ex - p.startMuX - keys.x[s]; val dy = ey - p.startMuY - keys.y[s]
                addEmit(t, ch, 0, sh * (dx * dx + dy * dy))
            }
        }
        swap(); prune(laScale)
        for (i in 1 until r.n) {
            ex = r.x[i] - p.muX; ey = r.y[i] - p.muY
            for (k in 0 until cn) {
                val t = cT[k]; val n = cN[k]; val q = cQ[k]; val c = cC[k]; val ti = tries[t]
                val l = len(ti, n)
                for (d in 0..3) {
                    val q2 = q + d
                    if (q2 <= l) addEmit(t, n, q2, c + tc[d]) else expand(t, ti, n, q2 - l, c + tc[d])
                }
            }
            swap(); prune(laScale)
        }
        // word ends at their last key's via-point, plus the lift-off term
        val se = max(p.sAlong, p.searchSigma); val eh2 = 1 / (2 * se * se)
        val lastX = r.x[r.n - 1] - p.muX; val lastY = r.y[r.n - 1] - p.muY
        val best = HashMap<Long, Double>()
        for (k in 0 until cn) {
            val t = cT[k]; val n = cN[k]; val ti = tries[t]
            if (cQ[k] < len(ti, n)) continue
            val wi = ti.lex.wordOf[n]
            if (wi < 0 || ti.nKeys[n] < 2) continue
            val s = ti.sym[n]; val dx = lastX - keys.x[s]; val dy = lastY - keys.y[s]
            val cost = cC[k] + eh2 * (dx * dx + dy * dy)
            val key = (t.toLong() shl 32) or wi.toLong()
            val o = best[key]
            if (o == null || cost < o) best[key] = cost
        }
        val all = best.entries.toList()
        val byLik = all.sortedBy { it.value }.take(p.shortlist)
        val byUni = all.sortedBy { it.value - lexOf(it.key).lp[(it.key and 0xffffffffL).toInt()] / p.alpha }.take(p.shortlist)
        val chosen = LinkedHashMap<Long, Double>()
        for (e in byLik) chosen[e.key] = e.value
        for (e in byUni) chosen[e.key] = e.value
        val words = ArrayList<String>(chosen.size); val lexi = IntArray(chosen.size); val wi = IntArray(chosen.size); val sc = DoubleArray(chosen.size)
        var j = 0
        for ((k, v) in chosen) {
            val t = (k ushr 32).toInt(); val i = (k and 0xffffffffL).toInt()
            words += tries[t].lex.words[i]; lexi[j] = t; wi[j] = i; sc[j] = v; j++
        }
        return Shortlist(r, words, lexi, wi, sc, tokensTouched)
    }

    private fun lexOf(key: Long): Lexicon = tries[(key ushr 32).toInt()].lex

    /** Stage 2 likelihood: log P(trace | word) for each word of the shortlist (-inf where the word cannot be aligned). */
    /**
     * The shape log-likelihood of [word] for [trace] as [rescore] gives it to a listed word, whether or not the search found the word; null when the
     * trace is a tap or the word has no path (a character outside a..z and the apostrophe); -infinity when its path cannot be aligned to the trace.
     */
    fun shapeOf(trace: SwipeTrace, word: String): Double? {
        val r = Resampled.of(trace, pitch, params.step, params.minPoints, params.maxPoints, params.minLength) ?: return null
        val k = SwipeKeys.pathKeys(word) ?: return null
        return scorer.logLik(r, k)
    }

    fun rescore(sl: Shortlist): DoubleArray = DoubleArray(sl.words.size) { scorer.logLik(sl.trace, SwipeKeys.pathKeys(sl.words[it])!!) }

    /** A shortlist with its shape log-likelihoods. */
    class Scored(val sl: Shortlist, val logLik: DoubleArray)

    /**
     * [sl] with its scores [logLik], and the words of [hints] the search did not find (the words the user tends to write next, their most frequent words, the
     * n-gram's followers: docs/engine-swipe.md, section 12.2). The search cannot propose every word of the lexicon for a sloppy trace; a word that the context or the user's
     * own writing names is scored even so. A hint counts only if a lexicon has it, its first and last keys lie near the trace's ends ([HINT_START], [HINT_END]) and its path is about
     * as long as the trace (all cheap), and its full shape score comes within [HINT_MARGIN] nats of the best word's; at most [HINT_MAX] are added, the best shapes first.
     */
    fun withHints(sl: Shortlist, logLik: DoubleArray, hints: Collection<String>): Scored {
        if (hints.isEmpty()) return Scored(sl, logLik)
        val r = sl.trace
        val x0 = r.x[0] - params.muX; val y0 = r.y[0] - params.muY; val x1 = r.x[r.n - 1] - params.muX; val y1 = r.y[r.n - 1] - params.muY
        val len = r.spacing * (r.n - 1)
        val have = HashSet(sl.words)
        var best = Double.NEGATIVE_INFINITY
        for (v in logLik) if (v > best) best = v
        val found = ArrayList<Triple<String, IntArray, Double>>()
        for (w in hints) {
            if (!have.add(w)) continue
            val k = SwipeKeys.pathKeys(w) ?: continue
            if (k.size < 2) continue
            val a = k[0]; val z = k[k.size - 1]
            if (Math.hypot(x0 - keys.x[a], y0 - keys.y[a]) > HINT_START || Math.hypot(x1 - keys.x[z], y1 - keys.y[z]) > HINT_END) continue
            var path = 0.0
            for (i in 1 until k.size) path += keys.dist(k[i - 1], k[i])
            if (path > 1.5 * len + 1.5 || len > 2.0 * path + 2.0) continue
            var t = 0; var i = lex.indexOf(w)
            if (i < 0) { if (tries.size < 2) continue; t = 1; i = tries[1].lex.indexOf(w); if (i < 0) continue }
            val l = scorer.logLik(r, k)
            if (l.isFinite()) { found += Triple(w, intArrayOf(t, i), l); if (l > best) best = l }
        }
        val add = found.filter { it.third >= best - HINT_MARGIN }.sortedByDescending { it.third }.take(HINT_MAX)
        if (add.isEmpty()) return Scored(sl, logLik)
        val n = sl.words.size
        return Scored(Shortlist(r, sl.words + add.map { it.first }, IntArray(n + add.size) { if (it < n) sl.lexOf[it] else add[it - n].second[0] },
            IntArray(n + add.size) { if (it < n) sl.wordIdx[it] else add[it - n].second[1] }, DoubleArray(n + add.size) { if (it < n) sl.searchCost[it] else Double.NaN }, sl.tokens),
            DoubleArray(n + add.size) { if (it < n) logLik[it] else add[it - n].third })
    }

    /**
     * Ranks the shortlist with a language model. A word from the user's lexicon gets at least its user-lexicon unigram probability (the main
     * language model knows nothing of names and slang). With a [PersonalLm] the user's own word and pair counts weigh in as they do for tapped words;
     * [SwipeCandidate.logLmBase] keeps the score without anything learned from the user. Posteriors are normalized over the shortlist.
     */
    fun rank(sl: Shortlist, logLik: DoubleArray, context: List<String>, lm: LanguageModel, alpha: Double = params.alpha): List<SwipeCandidate> {
        val lms = lm.score(context, sl.words)
        val base = (lm as? PersonalLm)?.lastBase?.takeIf { it.size == lms.size } ?: lms
        val out = ArrayList<SwipeCandidate>(sl.words.size)
        for (i in sl.words.indices) {
            if (logLik[i] == Double.NEGATIVE_INFINITY) continue
            var l = lms[i]
            if (sl.lexOf[i] == 1) l = max(l, tries[1].lex.lp[sl.wordIdx[i]])
            out += SwipeCandidate(sl.words[i], logLik[i], l, l + alpha * logLik[i], user = sl.lexOf[i] == 1, logLmBase = base[i])
        }
        out.sortByDescending { it.score }
        if (out.isNotEmpty()) {
            val top = out[0].score; var z = 0.0
            for (c in out) z += exp(c.score - top)
            for (c in out) c.posterior = exp(c.score - top) / z
        }
        return out
    }

    /** The whole decoder: ranked words for a gesture (empty if the trace is a tap), best first, at most [n]; [hints]: see [withHints]. */
    fun decode(trace: SwipeTrace, context: List<String>, lm: LanguageModel, n: Int = 3, hints: Collection<String> = emptyList()): List<SwipeCandidate> {
        val sl = shortlist(trace) ?: return emptyList()
        val s = withHints(sl, rescore(sl), hints)
        return rank(s.sl, s.logLik, context, lm).take(n)
    }

    companion object {
        /** [withHints]: how far (key widths) the trace's first and last points may lie from a hint's first and last keys, how far below the best shape a hint may score (nats), and how many are added */
        const val HINT_START = 1.5
        const val HINT_END = 1.8
        const val HINT_MARGIN = 12.0
        const val HINT_MAX = 8

        /**
         * A word put in the place of a wrong swipe is what the swipe was meant for if the trace's shape score for it comes within this many nats of the best candidate's, whether or not the search had found
         * it (docs/engine-swipe.md, section 13): 63 % of the words meant pass, 41 % of those the search missed, and under 1 % of unrelated words.
         */
        const val EVIDENCE_MARGIN = 12.0

        /** k-th smallest (0-based) of a[0 until n]; reorders a. */
        fun quickSelect(a: DoubleArray, n: Int, k: Int): Double {
            var lo = 0; var hi = n - 1
            while (lo < hi) {
                val pv = a[(lo + hi) ushr 1]
                var i = lo; var j = hi
                while (i <= j) {
                    while (a[i] < pv) i++
                    while (a[j] > pv) j--
                    if (i <= j) { val t = a[i]; a[i] = a[j]; a[j] = t; i++; j-- }
                }
                if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
            }
            return a[k]
        }
    }
}
