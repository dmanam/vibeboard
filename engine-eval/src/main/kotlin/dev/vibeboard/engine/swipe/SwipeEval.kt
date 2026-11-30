// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.AssetLm
import dev.vibeboard.engine.decode.CharModel
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.NgramAsset
import dev.vibeboard.engine.decode.RealLm
import dev.vibeboard.engine.decode.UnigramLm
import java.io.File
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Swipe evaluation runner (docs/engine-swipe.md). Usage: SwipeEvalKt MODE key=value...
 *   sim       simulated swipes of words from a text: data=DIR (test.txt / dev.txt), lexicon=TSV, split, words, seed, noise, threads, + system keys
 *   hws       real swipes of the How-We-Swipe data set: hws=DIR (the unzipped swipelogs), split=test|dev|fit, max, + system keys
 *   hwsfit    fits the likelihood parameters to the fit users of How-We-Swipe: out=FILE, max, rounds
 *   hwsadapt  per-user adaptation on the test users: first half of each user's swipes to fit, second half to test; ks=5,10,20,40
 *   hwsfeat   trace features per user group (meta=metadata.tsv; group=thumb1,thumb2,index,other filters every hws mode)
 *   hwsdump   per swipe, the best candidates with shape, n-gram and model scores (SwipeDump.kt)
 *   hwsclass  per swipe, the trace features, the true word's scores and the whole shortlist (SwipeClassify.kt; the failure table, docs section 10)
 *   classtab  failure table, systems and paired comparisons from hwsclass dumps: dir=DIR or compare=A,B (SwipeClassTab.kt)
 *   shapefit  fits the likelihood for ranking on the fit users (SwipeShapeFit.kt)
 *   tapreplay taps of the public data against the gesture-start rule (SwipeTapReplay.kt)
 *   speed     single-thread time per swipe on simulated swipes: beams=..., userwords=N (adds a user lexicon of N corpus words outside the lexicon)
 *   merge     FILE...: adds RESULT lines up and prints the tables
 * System keys: params=FILE|default, lms=uni,asset,real, alphas=..., beams=..., glide=lambda,... (baseline), asset=PATH (ngram asset), corr=, set.K=V (any SwipeParams key).
 * Output: RESULT<TAB>label<TAB>k=v;k=v... lines (sums), mergeable across shards.
 */
fun main(args: Array<String>) {
    val a = args.drop(1).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    when (args.firstOrNull()) {
        "sim" -> SwipeEval(a).sim()
        "hws" -> SwipeEval(a).hws()
        "hwsfit" -> SwipeEval(a).hwsFit()
        "hwsadapt" -> SwipeEval(a).hwsAdapt()
        "hwspersonal" -> SwipePersonalEval(SwipeEval(a)).run()
        "swipewriters" -> SwipeWriterEval(SwipeEval(a)).run()
        "swipehints" -> SwipeHintEval(SwipeEval(a)).run()
        "swipeevidence" -> SwipeEvidenceEval(SwipeEval(a)).run()
        "swipelab" -> SwipeFeatLab(a).run()
        "taptransfer" -> SwipeTapTransfer(SwipeEval(a)).run()
        "swipefeat" -> SwipeFeatDump(SwipeEval(a)).run()
        "hwsdump" -> SwipeEval(a).hwsDump()
        "hwsclass" -> SwipeEval(a).hwsClass()
        "classtab" -> SwipeClassTab(a).run()
        "shapefit" -> SwipeEval(a).shapeFit()
        "tapreplay" -> SwipeEval(a).tapReplay()
        "hwsfeat" -> SwipeEval(a).hwsFeat()
        "spacetail" -> SwipeEval(a).spaceTail()
        "speed" -> SwipeEval(a).speed()
        "merge" -> SwipeEval.merge(args.drop(1).filter { '=' !in it }, a)
        else -> System.err.println("usage: SwipeEvalKt sim|hws|hwsfit|hwsadapt|hwsfeat|hwsdump|hwsclass|classtab|shapefit|tapreplay|spacetail|speed|merge key=value...")
    }
    System.out.flush(); Runtime.getRuntime().halt(0)   // halt: the native model library crashes in its exit handlers
}

/** Sums of named counters per system label. */
class Acc {
    val m = java.util.TreeMap<String, java.util.LinkedHashMap<String, Double>>()
    @Synchronized fun add(label: String, k: String, v: Double = 1.0) { val x = m.getOrPut(label) { LinkedHashMap() }; x[k] = (x[k] ?: 0.0) + v }
    @Synchronized fun addAll(o: Acc) { for ((l, x) in o.m) for ((k, v) in x) add(l, k, v) }
    fun print() { for ((l, x) in m) println("RESULT\t$l\t" + x.entries.joinToString(";") { "${it.key}=${it.value}" }) }
}

/** One test item: the trace, the word it was meant to be, the words before it in the sentence. */
class Item(val trace: SwipeTrace, val word: String, val context: List<String>, val user: String = "", val order: Int = 0,
           /** ok, or why the other modes skip it: err (marked as an error by the data set), oov (not in the lexicon), single (one key) */ val status: String = "ok")

class SwipeEval(val a: Map<String, String>) {
    val geo = KeyboardGeometry.standard()
    val lex: Lexicon = Lexicon.load(a["lexicon"] ?: "${System.getProperty("user.home")}/data/phone/lexicon.tsv", (a["lexsize"] ?: "1000000").toInt())
    val chars = CharModel(lex.words)
    val uni = UnigramLm(lex, chars)
    val threads = (a["threads"] ?: "1").toInt()
    val statusFile: String? = System.getenv("JOB_STATUS")?.takeIf { it.isNotEmpty() }
    fun status(s: String) { if (statusFile != null) File(statusFile).writeText(s + "\n") }
    private val assetBytes: ByteArray? by lazy { File(a["asset"] ?: "${System.getProperty("user.home")}/w/vibeboard/app/src/main/assets/ngram-en.bin").readBytes() }
    private var real: RealLm? = null

    fun params(): SwipeParams {
        val f = a["params"]
        val p = if (f == null || f == "default") SwipeParams() else SwipeParams.parse(File(f).readText())
        for ((k, v) in a) if (k.startsWith("set.")) require(p.set(k.substring(4), v)) { "unknown parameter $k" }
        return p
    }

    fun lm(name: String): LanguageModel = when (name) {
        "uni" -> uni
        "asset" -> AssetLm(NgramAsset.read(assetBytes!!), lex, chars)
        "real" -> real ?: RealLm(System.getProperty("vb.llm.lib") ?: error("-Dvb.llm.lib"), System.getProperty("vb.llm.model") ?: error("-Dvb.llm.model"),
            (System.getProperty("vb.llm.threads") ?: "4").toInt()).also { real = it }
        else -> error("lm=$name")
    }

    private fun list(k: String, def: String) = (a[k] ?: def).split(',').filter { it.isNotEmpty() }

    // ---- word properties for the hard-case tables
    private val sigCount: Map<String, Int> by lazy {
        val m = HashMap<String, Int>()
        for (w in lex.words) { val k = SwipeKeys.pathKeys(w) ?: continue; if (k.size >= 2) { val s = k.joinToString(","); m[s] = (m[s] ?: 0) + 1 } }
        m
    }
    fun isTwin(w: String) = (sigCount[SwipeKeys.pathKeys(w)!!.joinToString(",")] ?: 0) > 1
    /** the straight path between two consecutive letters passes over another letter key's center (within 0.3 pitch, inside the segment) */
    fun isInline(w: String): Boolean {
        val ks = SwipeKeys.pathKeys(w)!!
        val p = geo.pitch
        fun cx(s: Int) = geo.byCode['a'.code + s]!!.cx / p
        fun cy(s: Int) = geo.byCode['a'.code + s]!!.cy / p
        for (i in 0 until ks.size - 1) {
            val ax = cx(ks[i]); val ay = cy(ks[i]); val dx = cx(ks[i + 1]) - ax; val dy = cy(ks[i + 1]) - ay; val l2 = dx * dx + dy * dy
            for (o in 0 until 26) {
                if (o == ks[i] || o == ks[i + 1]) continue
                val t = ((cx(o) - ax) * dx + (cy(o) - ay) * dy) / l2
                if (t <= 0.1 || t >= 0.9) continue
                if (hypot(ax + t * dx - cx(o), ay + t * dy - cy(o)) < 0.3) return true
            }
        }
        return false
    }
    private fun lenBucket(w: String): String { val n = w.count { it != '\'' }; return if (n >= 9) "9+" else n.toString() }

    /** Scores every system on one item into [acc]. */
    inner class Worker(val p: SwipeParams, lmNames: List<String>) {
        val betas = list("beams", "${p.beam}").map { it.toInt() }
        val decs = betas.map { b -> val q = p.copy(); q.beam = b; SwipeDecoder(lex, geo, q) }
        val lms = lmNames.map { it to lm(it) }
        val alphas = list("alphas", "${p.alpha}").map { it.toDouble() }
        val glideL = list("glide", "").map { it.toDouble() }
        val glide = if (glideL.isEmpty()) null else glideBaseline
        val calib = a["calib"] != "0"

        fun run(item: Item, acc: Acc) {
            val w = item.word
            val tags = ArrayList<String>()
            tags += "L" + lenBucket(w)
            if (isTwin(w)) tags += "twin"
            if (isInline(w)) tags += "inline"
            if (item.user.isNotEmpty() && groups.isNotEmpty()) tags += "G" + groupOf(item.user)
            for ((bi, dec) in decs.withIndex()) {
                val t0 = System.nanoTime()
                val sl = dec.shortlist(item.trace)
                val ll = if (sl == null) DoubleArray(0) else dec.rescore(sl)
                val t1 = System.nanoTime()
                if (sl != null && w !in sl.words) {
                    // why the search missed the word: its path cannot be aligned at all, or it would have been the likeliest, or not
                    val lt = dec.scorer.logLik(sl.trace, SwipeKeys.pathKeys(w)!!)
                    val mx = ll.maxOrNull() ?: Double.NEGATIVE_INFINITY
                    val lb = "search b=${betas[bi]}"
                    acc.add(lb, "n")
                    val kind = if (lt == Double.NEGATIVE_INFINITY) "miss_inf" else if (lt >= mx) "miss_best" else if (lt >= mx - 5) "miss_close" else "miss_low"
                    acc.add(lb, kind)
                    for (t in tags) if (t.startsWith("G")) { acc.add(lb, "n_" + t); acc.add(lb, kind + "_" + t) }
                }
                for ((lmName, lm) in lms) {
                    val lp = if (sl == null) DoubleArray(0) else lm.score(item.context, sl.words)
                    for (al in alphas) {
                        val label = "dec b=${betas[bi]} lm=$lmName a=$al"
                        acc.add(label, "n"); acc.add(label, "ms", (t1 - t0) / 1e6)
                        if (sl == null) { acc.add(label, "tap"); continue }
                        acc.add(label, "tok", sl.tokens.toDouble())
                        if (w in sl.words) acc.add(label, "inlist")
                        val order = sl.words.indices.filter { ll[it] > Double.NEGATIVE_INFINITY }.sortedByDescending { lp[it] + al * ll[it] }
                        val rank = order.indexOfFirst { sl.words[it] == w }
                        record(acc, label, rank, tags)
                        if (calib && order.isNotEmpty()) {
                            val top = lp[order[0]] + al * ll[order[0]]; var z = 0.0
                            for (i in order) z += exp(lp[i] + al * ll[i] - top)
                            val post = 1 / z; val bin = minOf(9, (post * 10).toInt())
                            acc.add(label, "cal_n$bin"); acc.add(label, "cal_p$bin", post); if (rank == 0) acc.add(label, "cal_c$bin")
                            acc.add(label, "nll", if (rank >= 0) -(lp[order[rank]] + al * ll[order[rank]] - top - kotlin.math.ln(z)) else 20.0)
                        }
                    }
                }
            }
            if (glide != null) {
                val t0 = System.nanoTime()
                val c = glide.candidates(item.trace)
                val t1 = System.nanoTime()
                for (lam in glideL) {
                    val label = "glide lam=$lam"
                    acc.add(label, "n"); acc.add(label, "ms", (t1 - t0) / 1e6)
                    if (c == null) { acc.add(label, "tap"); continue }
                    val order = c.idx.indices.sortedByDescending { -c.dist[it] + lam * lex.lp[c.idx[it]] }
                    if (c.idx.any { lex.words[it] == w }) acc.add(label, "inlist")
                    record(acc, label, order.indexOfFirst { lex.words[c.idx[it]] == w }, tags)
                }
            }
        }

        private fun record(acc: Acc, label: String, rank: Int, tags: List<String>) {
            if (rank == 0) acc.add(label, "top1"); if (rank in 0..2) acc.add(label, "top3")
            for (t in tags) { acc.add(label, "n_$t"); if (rank == 0) acc.add(label, "top1_$t"); if (rank in 0..2) acc.add(label, "top3_$t") }
        }
    }

    val glideBaseline: GlideBaseline by lazy { GlideBaseline(lex, geo, (a["glideradius"] ?: "1.0").toDouble()) }

    /** Runs [items] through a Worker per thread; prints the RESULT lines. */
    fun runItems(items: List<Item>, p: SwipeParams, extraLabel: String = "") {
        val lmNames = list("lms", "uni,asset")
        if (list("glide", "").isNotEmpty()) glideBaseline
        val acc = Acc()
        val next = AtomicInteger(0); val done = AtomicInteger(0)
        val nt = if ("real" in lmNames) 1 else threads
        val pool = Executors.newFixedThreadPool(nt)
        val t0 = System.currentTimeMillis()
        val futures = (0 until nt).map {
            pool.submit {
                val wk = Worker(p, lmNames); val local = Acc()
                while (true) {
                    val i = next.getAndIncrement(); if (i >= items.size) break
                    try { wk.run(items[i], local) } catch (e: Exception) { local.add("errors", "n"); if (local.m["errors"]!!["n"] == 1.0) e.printStackTrace() }
                    val d = done.incrementAndGet()
                    if (d % 200 == 0) { val s = (System.currentTimeMillis() - t0) / 1000.0; status("$d/${items.size} items, ${"%.0f".format(d / s)}/s, eta ${"%.0f".format((items.size - d) / (d / s))} s") }
                }
                acc.addAll(local)
            }
        }
        for (f in futures) f.get()
        pool.shutdown()
        if (extraLabel.isNotEmpty()) { val o = Acc(); for ((l, x) in acc.m) for ((k, v) in x) o.add("$extraLabel $l", k, v); o.print() } else acc.print()
        status("done ${items.size} items")
    }

    // ---- simulation
    fun simItems(n: Int, seed: Long, noise: Double, sw: SimSwiper = SimSwiper().scaled(noise)): List<Item> {
        val data = a["data"] ?: "${System.getProperty("user.home")}/data/decoder"
        val lines = File("$data/${a["split"] ?: "test"}.txt").readLines()
        val rnd = Random(seed)
        val out = ArrayList<Item>()
        var li = rnd.nextInt(lines.size)
        while (out.size < n) {
            val toks = lines[li].lowercase().split(Regex("[^a-z']+")).filter { it.isNotEmpty() && it.any { c -> c != '\'' } }
            for ((k, w) in toks.withIndex()) {
                if (out.size >= n) break
                if (lex.indexOf(w) < 0) continue
                val ks = SwipeKeys.pathKeys(w) ?: continue
                if (ks.size < 2) continue
                val t = sw.swipe(w, geo, rnd) ?: continue
                out += Item(t, w, toks.subList(maxOf(0, k - 6), k))
            }
            li = (li + 1 + rnd.nextInt(50)) % lines.size
        }
        return out
    }

    fun sim() {
        val n = (a["words"] ?: "5000").toInt(); val seed = (a["seed"] ?: "1").toLong()
        val p = params()
        for (noise in list("noise", "1.0").map { it.toDouble() }) {
            status("simulating noise $noise")
            runItems(simItems(n, seed, noise), p, if ((a["noise"] ?: "1.0").contains(',')) "noise=$noise" else "")
        }
    }

    // ---- How-We-Swipe
    /** Strokes of correctly swiped words, mapped to this keyboard: x in key widths (W / 10), y in rows (H / 3.7, the canvas has 3 rows + a 0.7 row). */
    /** How-We-Swipe user groups from metadata.tsv (swipe_finger, swipe_hand): thumb1 = one thumb (right or left hand), thumb2 = thumb with both hands, index, other */
    val groups: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        val f = File(a["meta"] ?: "${System.getProperty("user.home")}/data/hws/metadata.tsv")
        if (f.exists()) {
            val lines = f.readLines(); val h = lines[0].split('\t')
            val iu = h.indexOf("uid"); val iF = h.indexOf("swipe_finger"); val iH = h.indexOf("swipe_hand")
            for (l in lines.drop(1)) { val t = l.split('\t'); if (t.size <= maxOf(iu, iF, iH)) continue
                m[t[iu]] = when { t[iF] == "thumb" && t[iH] == "both" -> "thumb2"; t[iF] == "thumb" -> "thumb1"; t[iF] == "index" -> "index"; else -> "other" } }
        }
        m
    }
    fun groupOf(uid: String) = groups[uid] ?: "unknown"
    private val groupFilter: Set<String>? = a["group"]?.split(',')?.toSet()

    fun hwsItems(split: String, keepAll: Boolean = false): List<Item> {
        val dir = a["hws"] ?: "${System.getProperty("user.home")}/data/hws/swipelogs/swipelogs"
        val files = File(dir).listFiles { f -> f.name.endsWith(".log") }!!.sortedBy { it.name }
        val out = ArrayList<Item>()
        var pseudo = 0; var short = 0; var err = 0
        for (f in files) {
            val uid = f.name.removeSuffix(".log")
            val bucket = abs(uid.hashCode()) % 10
            val s = when (bucket) { 0, 1 -> "test"; 2 -> "dev"; else -> "fit" }
            if (s != split && split != "all") continue
            if (groupFilter != null && groupOf(uid) !in groupFilter) continue
            val xs = ArrayList<Int>(); val ys = ArrayList<Int>(); val ts = ArrayList<Int>()
            var word = ""; var sentence = ""; var isErr = "1"; var order = 0
            fun flush() {
                if (xs.size >= 2) {
                    val w = word.lowercase()
                    val ks = SwipeKeys.pathKeys(w)
                    val stt = if (isErr != "0") "err" else if (ks == null || lex.indexOf(w) < 0) "oov" else if (ks.size < 2) "single" else "ok"
                    if (stt == "err") err++ else if (stt == "oov") pseudo++ else if (stt == "single") short++
                    if (stt == "ok" || keepAll) {
                        val toks = sentence.lowercase().split('_')
                        val k = toks.indexOf(w).let { if (it < 0) 0 else it }
                        out += Item(SwipeTrace(xs.toIntArray(), ys.toIntArray(), ts.toIntArray()), w, toks.subList(maxOf(0, k - 6), k), uid, order++, stt)
                    }
                }
                xs.clear(); ys.clear(); ts.clear()
            }
            var t00 = 0L
            f.useLines { lines ->
                for (l in lines) {
                    val t = l.split(' ')
                    if (t.size < 12 || t[0] == "sentence") continue
                    val ev = t[4]
                    val W = t[2].toDoubleOrNull() ?: continue; val H = t[3].toDoubleOrNull() ?: continue
                    val x = t[5].toDoubleOrNull() ?: continue; val y = t[6].toDoubleOrNull() ?: continue
                    val time = t[1].toLongOrNull() ?: continue
                    if (ev == "touchstart") { flush(); word = t[10]; sentence = t[0]; isErr = t[11]; t00 = time }
                    else if (xs.isEmpty()) continue
                    val kw = W / 10; val kh = H / 3.7
                    xs += Math.round(x / kw * geo.pitch).toInt(); ys += Math.round(229.0 + (y / kh - 0.5) * 142.5).toInt(); ts += (time - t00).toInt()
                    if (ev == "touchend") flush()
                }
            }
            flush()
        }
        System.err.println("hws $split: ${out.size} swipes of lexicon words; skipped $err marked as errors, $pseudo not in the lexicon (pseudo-words etc.), $short single-key")
        return out
    }

    /** Trace features per user group (hwsfeat): lengths in pitches, speeds in pitches per second. */
    fun hwsFeat() {
        val items = hwsItems(a["split"] ?: "all")
        val p = geo.pitch
        val names = listOf("len_ratio", "dur_ms", "speed", "speed_first", "speed_last", "last_over_first", "start_d", "start_dx", "start_dy", "end_d", "end_dx", "end_dy",
            "int_d", "int_dx", "int_dy", "cut_frac", "letters", "path_len")
        val sums = java.util.TreeMap<String, DoubleArray>(); val sq = java.util.TreeMap<String, DoubleArray>(); val cnt = java.util.TreeMap<String, DoubleArray>()
        for (it in items) {
            val ks = SwipeKeys.pathKeys(it.word) ?: continue
            if (ks.size < 2) continue
            val cx = DoubleArray(ks.size) { i -> geo.byCode['a'.code + ks[i]]!!.cx / p }; val cy = DoubleArray(ks.size) { i -> geo.byCode['a'.code + ks[i]]!!.cy / p }
            var pathLen = 0.0; for (i in 1 until ks.size) pathLen += hypot(cx[i] - cx[i - 1], cy[i] - cy[i - 1])
            if (pathLen < 0.5) continue
            val t = it.trace; val n = t.size; if (n < 3) continue
            val xs = DoubleArray(n) { i -> t.xs[i] / p }; val ys = DoubleArray(n) { i -> t.ys[i] / p }
            val cum = DoubleArray(n); for (i in 1 until n) cum[i] = cum[i - 1] + hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
            val len = cum[n - 1]; val dur = (t.times[n - 1] - t.times[0]).coerceAtLeast(1).toDouble()
            fun posAt(tm: Double): Double { var i = 0; while (i < n - 1 && t.times[i + 1] - t.times[0] <= tm) i++; return cum[i] }
            val third = dur / 3.0
            val sF = posAt(third) / third * 1000; val sL = (len - posAt(2 * third)) / third * 1000
            val v = DoubleArray(names.size) { Double.NaN }
            v[0] = len / pathLen; v[1] = dur; v[2] = len / dur * 1000; v[3] = sF; v[4] = sL; v[5] = if (sF > 0.05) sL / sF else Double.NaN
            v[6] = hypot(xs[0] - cx[0], ys[0] - cy[0]); v[7] = xs[0] - cx[0]; v[8] = ys[0] - cy[0]
            val l = ks.size - 1
            v[9] = hypot(xs[n - 1] - cx[l], ys[n - 1] - cy[l]); v[10] = xs[n - 1] - cx[l]; v[11] = ys[n - 1] - cy[l]
            var dS = 0.0; var dxS = 0.0; var dyS = 0.0; var ni = 0; var cutS = 0.0; var nc = 0
            for (k in 1 until l) {
                var best = 1e9; var bx = 0.0; var by = 0.0
                for (i in 0 until n) { val d = hypot(xs[i] - cx[k], ys[i] - cy[k]); if (d < best) { best = d; bx = xs[i] - cx[k]; by = ys[i] - cy[k] } }
                dS += best; dxS += bx; dyS += by; ni++
                val mx = (cx[k - 1] + cx[k + 1]) / 2 - cx[k]; val my = (cy[k - 1] + cy[k + 1]) / 2 - cy[k]; val ml = hypot(mx, my)
                if (ml > 0.5) { cutS += (bx * mx + by * my) / (ml * ml); nc++ }
            }
            if (ni > 0) { v[12] = dS / ni; v[13] = dxS / ni; v[14] = dyS / ni }
            if (nc > 0) v[15] = cutS / nc
            v[16] = ks.size.toDouble(); v[17] = pathLen
            for (g in listOf(groupOf(it.user), "all")) {
                val su = sums.getOrPut(g) { DoubleArray(names.size) }; val s2 = sq.getOrPut(g) { DoubleArray(names.size) }; val c = cnt.getOrPut(g) { DoubleArray(names.size) }
                for (j in v.indices) if (!v[j].isNaN() && v[j].isFinite()) { su[j] += v[j]; s2[j] += v[j] * v[j]; c[j] += 1.0 }
            }
        }
        for ((g, su) in sums) {
            val s2 = sq[g]!!; val c = cnt[g]!!
            println("FEAT\t$g\t" + names.indices.joinToString(";") { j -> val m = su[j] / c[j]; "${names[j]}=${"%.3f".format(m)}~${"%.3f".format(Math.sqrt(maxOf(0.0, s2[j] / c[j] - m * m)))}/${c[j].toInt()}" })
        }
    }

    fun hws() {
        var items = hwsItems(a["split"] ?: "dev")
        val max = (a["max"] ?: "0").toInt()
        if (max > 0 && items.size > max) items = items.shuffled(Random(7)).take(max)
        runItems(items, params())
    }

    fun hwsFit() {
        var items = hwsItems("fit")
        val max = (a["max"] ?: "20000").toInt()
        if (items.size > max) items = items.shuffled(Random(11)).take(max)
        val start = params()
        val res = SwipeFit.fit(geo, items.map { KeptSwipe(it.trace, it.word) }, start, rounds = (a["rounds"] ?: "4").toInt())
        val txt = res.params.toText()
        File(a["out"] ?: "hws-params.txt").writeText("# fitted to ${res.used} How-We-Swipe swipes (fit users), mean log-likelihood ${res.meanLogLik}\n$txt")
        println("fitted on ${res.used}, mean ll ${res.meanLogLik}\n$txt")
    }

    /**
     * Per-user adaptation: for every test user with at least [minUser] swipes, the first half fits (prior = population parameters, k swipes each),
     * the second half is decoded with: the repository defaults, the population fit, and the personal fits.
     */
    fun hwsAdapt() {
        val pop = params()
        // the hand-set likelihood values of the first design (before any data), with the population's search settings
        val defaults = pop.copy().also {
            it.muX = 0.0; it.muY = 0.0; it.sbX = 0.2; it.sbY = 0.2; it.sX = 0.25; it.sY = 0.25; it.sStart = 0.35; it.startMuX = 0.0; it.startMuY = 0.0
            it.endShift = 0.0; it.sAlong = 0.45; it.sPerp = 0.3; it.kappa = 0.25; it.trans = doubleArrayOf(0.15, 0.6, 0.15, 0.1)
            it.keyDx = DoubleArray(26); it.keyDy = DoubleArray(26)
        }
        val ks = list("ks", "5,10,20,40,80").map { it.toInt() }
        val minUser = (a["minuser"] ?: "30").toInt()
        val lmName = a["lm"] ?: "uni"
        val n0 = (a["n0"] ?: "20").toDouble()
        val byUser = hwsItems("test").groupBy { it.user }.filter { it.value.size >= minUser }
        status("${byUser.size} users")
        val acc = Acc()
        val users = byUser.keys.sorted()
        val next = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        val futs = (0 until threads).map {
            pool.submit {
                val lm = lm(lmName); val local = Acc()
                while (true) {
                    val ui = next.getAndIncrement(); if (ui >= users.size) break
                    val its = byUser[users[ui]]!!.sortedBy { it.order }
                    val half = its.size / 2
                    val train = its.subList(0, half); val test = its.subList(half, its.size)
                    val variants = ArrayList<Pair<String, SwipeParams>>()
                    variants += "defaults" to defaults; variants += "population" to pop
                    for (k in ks) {
                        if (k > train.size) continue
                        val f = SwipeFit.fit(geo, train.take(k).map { KeptSwipe(it.trace, it.word) }, pop, prior = pop, n0 = n0, rounds = 2)
                        variants += "personal k=$k" to f.params
                    }
                    val correct = HashMap<String, Int>()
                    for ((name, p) in variants) {
                        val dec = SwipeDecoder(lex, geo, p)
                        var c1 = 0; var c3 = 0
                        for (t in test) {
                            val sl = dec.shortlist(t.trace) ?: continue
                            val ll = dec.rescore(sl); val lp = lm.score(t.context, sl.words)
                            val order = sl.words.indices.filter { ll[it] > Double.NEGATIVE_INFINITY }.sortedByDescending { lp[it] + p.alpha * ll[it] }
                            val rank = order.indexOfFirst { sl.words[it] == t.word }
                            if (rank == 0) c1++; if (rank in 0..2) c3++
                        }
                        correct[name] = c1
                        // every variant is reported on the users that have k fitting swipes, next to the population and defaults on the same users
                        val groups = if (name.startsWith("personal")) listOf(name.substringAfter("personal ")) else ks.filter { it <= train.size }.map { "k=$it" } + "all"
                        for (g in groups) {
                            val label = "$g ${name.substringBefore(" k=")}"
                            local.add(label, "n", test.size.toDouble()); local.add(label, "top1", c1.toDouble()); local.add(label, "top3", c3.toDouble())
                            local.add(label, "users"); local.add(label, "u_acc", c1.toDouble() / test.size)
                        }
                    }
                    for (k in ks) {
                        val c = correct["personal k=$k"] ?: continue; val pc = correct["population"]!!
                        local.add("k=$k personal", if (c > pc) "u_better" else if (c < pc) "u_worse" else "u_same")
                    }
                    // users for whom each personal variant beats the population parameters
                    status("user ${ui + 1}/${users.size}")
                }
                acc.addAll(local)
            }
        }
        for (f in futs) f.get()
        pool.shutdown()
        acc.print()
    }

    // ---- speed (one thread)
    fun speed() {
        val n = (a["words"] ?: "2000").toInt()
        val items = simItems(n, (a["seed"] ?: "5").toLong(), (a["noise"] ?: "1.0").toDouble())
        val p = params()
        val userWords = (a["userwords"] ?: "0").toInt()
        var userLex: Lexicon? = null
        if (userWords > 0) {
            // the commonest corpus words that are not in the lexicon (names, slang, typos kept): a realistic user lexicon of that size
            val counts = HashMap<String, Int>()
            val data = a["data"] ?: "${System.getProperty("user.home")}/data/decoder"
            File("$data/train.txt").useLines { ls -> for (l in ls) for (w in l.lowercase().split(Regex("[^a-z']+"))) if (w.length >= 2 && lex.indexOf(w) < 0) counts[w] = (counts[w] ?: 0) + 1 }
            val top = counts.entries.sortedByDescending { it.value }.take(userWords)
            // as the keyboard builds it: stored frequency 120 (mid-range of a learned word), on the main lexicon's scale
            userLex = dev.vibeboard.engine.decode.UserWords.build(lex, top.map { it.key to 120 })
            // accuracy on swipes of the user words themselves (with and without the user lexicon)
            val rnd = Random(3); val sw = SimSwiper()
            val uItems = top.shuffled(rnd).take(500).mapNotNull { e -> val ks = SwipeKeys.pathKeys(e.key); if (ks == null || ks.size < 2 || sigCount.containsKey(ks.joinToString(","))) null else sw.swipe(e.key, geo, rnd)?.let { Item(it, e.key, emptyList()) } }
            val d = SwipeDecoder(lex, geo, p)
            for (withUser in listOf(false, true)) {
                d.userLex = if (withUser) userLex else null
                var c1 = 0; var c3 = 0
                for (it in uItems) { val r = d.decode(it.trace, it.context, uni, 3); if (r.firstOrNull()?.word == it.word) c1++; if (r.any { c -> c.word == it.word }) c3++ }
                println("USERWORDS\tuserLex=$withUser\tn=${uItems.size}\ttop1=${"%.3f".format(c1.toDouble() / uItems.size)}\ttop3=${"%.3f".format(c3.toDouble() / uItems.size)}")
            }
        }
        val lmNames = list("lms", "uni,asset")
        for (b in list("beams", "${p.beam}").map { it.toInt() }) {
            val q = p.copy(); q.beam = b
            val dec = SwipeDecoder(lex, geo, q); dec.userLex = userLex
            for (lmName in lmNames) {
                val lm = lm(lmName)
                // warm-up
                for (i in 0 until minOf(300, items.size)) dec.decode(items[i].trace, items[i].context, lm)
                val ms = DoubleArray(items.size); var c1 = 0; var tok = 0L
                for ((i, it) in items.withIndex()) {
                    val t0 = System.nanoTime()
                    val sl = dec.shortlist(it.trace)
                    val r = if (sl == null) emptyList() else dec.rank(sl, dec.rescore(sl), it.context, lm)
                    ms[i] = (System.nanoTime() - t0) / 1e6
                    if (r.firstOrNull()?.word == it.word) c1++
                    tok += sl?.tokens ?: 0
                }
                ms.sort()
                println("SPEED\tbeam=$b\tlm=$lmName\tuser=${userLex?.size ?: 0}\tn=${items.size}\tmedian=${"%.2f".format(ms[ms.size / 2])}\tp90=${"%.2f".format(ms[ms.size * 9 / 10])}" +
                    "\tp99=${"%.2f".format(ms[ms.size * 99 / 100])}\tmean=${"%.2f".format(ms.average())}\ttokens=${tok / items.size}\ttop1=${"%.3f".format(c1.toDouble() / items.size)}")
            }
        }
    }

    companion object {
        /** Adds RESULT lines of shard outputs; prints one row per label (percentages), or the column [col] by tag. */
        fun merge(files: List<String>, a: Map<String, String>) {
            val acc = Acc()
            for (f in files) File(f).forEachLine { l ->
                if (!l.startsWith("RESULT\t")) return@forEachLine
                val t = l.split('\t')
                for (kv in t[2].split(';')) { val (k, v) = kv.split('='); acc.add(t[1], k, v.toDouble()) }
            }
            val tags = listOf("L2", "L3", "L4", "L5", "L6", "L7", "L8", "L9+", "twin", "inline")
            println("label\tn\ttop1\ttop3\tinlist\tms\tnll\tece\t" + tags.joinToString("\t") { "top1_$it" })
            for ((l, m) in acc.m) {
                val n = m["n"] ?: 0.0
                fun pc(k: String, d: Double = n) = if (d > 0) "%.1f".format(100 * (m[k] ?: 0.0) / d) else "-"
                var ece = 0.0; var cn = 0.0
                for (b in 0 until 10) { val nb = m["cal_n$b"] ?: 0.0; if (nb > 0) { ece += abs((m["cal_p$b"] ?: 0.0) - (m["cal_c$b"] ?: 0.0)); cn += nb } }
                val e = if (cn > 0) "%.3f".format(ece / cn) else "-"
                val row = listOf(l, "%.0f".format(n), pc("top1"), pc("top3"), pc("inlist"), "%.2f".format((m["ms"] ?: 0.0) / maxOf(1.0, n)),
                    if (m.containsKey("nll")) "%.3f".format(m["nll"]!! / n) else "-", e) +
                    tags.map { t -> val d = m["n_$t"] ?: 0.0; if (d > 0) pc("top1_$t", d) + " (" + "%.0f".format(d) + ")" else "-" }
                println(row.joinToString("\t"))
                if (l.startsWith("search")) println("  misses: " + listOf("miss_inf", "miss_best", "miss_close", "miss_low").joinToString(" ") { "$it=${(m[it] ?: 0.0).toInt()}" })
                if (m.containsKey("users")) println("  users=${m["users"]!!.toInt()} mean per-user top1=${"%.3f".format(m["u_acc"]!! / m["users"]!!)}" +
                    if (m.containsKey("u_better") || m.containsKey("u_worse")) " better/same/worse than population: ${(m["u_better"] ?: 0.0).toInt()}/${(m["u_same"] ?: 0.0).toInt()}/${(m["u_worse"] ?: 0.0).toInt()}" else "")
            }
        }
    }
}
