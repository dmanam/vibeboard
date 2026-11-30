// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.learn.SwipeAlt
import dev.vibeboard.engine.learn.SwipeLearner
import java.io.File
import java.util.Random

/**
 * `swipelab`: experiments on the dumps of SwipeFeatDump.kt (docs/engine-swipe.md, section 12). dev=FILE (weights are chosen there) test=FILE (judged there).
 *  part=mix: the model's mixture: the weight of the user's own words (and of the n-gram and the model) fitted on dev, judged on test;
 *  part=extra: candidates named by the user's history or the n-gram added to the search's;
 *  part=learn: the mixture weights learned online per writer, in order, from what the writer kept (noticed share q of the errors);
 *  part=pairs: learned swipe corrections (a word the user keeps replacing by the same other word), in order.
 */
class SwipeFeatLab(val a: Map<String, String>) {
    class C(val w: String, val shape: Double, val base: Double, val user: Double, val model: Double, val src: Char)
    class Row(val writer: Int, val idx: Int, val word: String, val inList: Boolean, val c: List<C>)

    fun read(f: String): List<Row> = File(f).readLines().map { l ->
        val t = l.split('\t')
        Row(t[0].toInt(), t[1].toInt(), t[2], t[3] == "1", t.drop(5).map { x -> val p = x.split('|'); C(p[0], p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble(), p[5][0]) })
    }

    private val ai = 1 / 0.75
    private fun noModel(c: C) = c.shape + ai * (c.base + c.user)
    /** the decoder's order over the sources [src] */
    private fun order(r: Row, src: String = "s") = r.c.filter { it.src in src }.sortedByDescending { noModel(it) }
    private fun mix(l: List<C>, n: Double, u: Double, m: Double): List<C> = l.take(5).sortedByDescending { it.shape + n * it.base + u * it.user + m * it.model } + l.drop(5)
    private fun hit(r: Row, l: List<C>, k: Int) = l.take(k).any { it.w == r.word }

    /** "+x.xx [lo, hi]" of per-writer paired counts */
    private fun ci(rows: List<Row>, f: (Row) -> Int): String {
        val g = rows.groupBy { it.writer }.values.map { l -> l.sumOf(f) to l.size }
        val rnd = Random(1)
        val d = { l: List<Pair<Int, Int>> -> 100.0 * l.sumOf { it.first } / l.sumOf { it.second } }
        val q = DoubleArray(2000) { d(List(g.size) { g[rnd.nextInt(g.size)] }) }.sorted()
        return "%+.2f [%.2f, %.2f]".format(d(g), q[50], q[1949])
    }
    private fun pct(n: Int, d: Int) = "%.2f".format(100.0 * n / d)
    private fun Boolean.i() = if (this) 1 else 0

    fun run() {
        val test = read(a["test"]!!)
        val dev = a["dev"]?.let { read(it) } ?: emptyList()
        println("dev ${dev.size} swipes of ${dev.map { it.writer }.distinct().size} writers, test ${test.size} of ${test.map { it.writer }.distinct().size}")
        when (a["part"]) { "mix" -> mixPart(dev, test); "extra" -> extraPart(dev, test); "learn" -> learnPart(dev, test); "pairs" -> pairsPart(dev, test) }
    }

    private fun mixPart(dev: List<Row>, test: List<Row>) {
        fun top1(rows: List<Row>, n: Double, u: Double, m: Double): Int { var s = 0; for (r in rows) { val l = order(r).take(5); var b: C? = null; var bs = Double.NEGATIVE_INFINITY
            for (c in l) { val v = c.shape + n * c.base + u * c.user + m * c.model; if (v > bs) { bs = v; b = c } }; if (b != null && b.w == r.word) s++ }; return s }
        println("dev: user weight at the shipped n-gram 0.3 / model 1.4: " + listOf(0.0, 0.15, 0.3, 0.5, 0.7, 0.9, 1.1, 1.4).joinToString { u -> "$u:${pct(top1(dev, 0.3, u, 1.4), dev.size)}" })
        var best = -1; var bw = Triple(0.3, 0.5, 1.4)
        for (n in listOf(0.0, 0.15, 0.3, 0.45, 0.6, 0.8)) for (u in listOf(0.3, 0.5, 0.7, 0.9, 1.1)) for (m in listOf(0.6, 0.8, 1.0, 1.2, 1.4, 1.6)) { val t = top1(dev, n, u, m); if (t > best) { best = t; bw = Triple(n, u, m) } }
        println("dev: best grid cell ${bw} ${pct(best, dev.size)}")
        val bu = listOf(0.0, 0.15, 0.3, 0.5, 0.7, 0.9, 1.1, 1.4).maxByOrNull { top1(dev, 0.3, it, 1.4) }!!
        fun rep(name: String, f: (Row) -> List<C>) = println("%-34s top-1 %s top-3 %s | against shipped top-1 %s top-3 %s".format(name, pct(test.sumOf { hit(it, f(it), 1).i() }, test.size), pct(test.sumOf { hit(it, f(it), 3).i() }, test.size),
            ci(test) { hit(it, f(it), 1).i() - hit(it, mix(order(it), 0.3, 0.5, 1.4), 1).i() }, ci(test) { hit(it, f(it), 3).i() - hit(it, mix(order(it), 0.3, 0.5, 1.4), 3).i() }))
        rep("no model") { order(it) }
        rep("model, no user part") { r -> mix(r.c.filter { it.src == 's' }.sortedByDescending { it.shape + ai * it.base }, 0.3, 0.0, 1.4) }
        rep("shipped 0.3/0.5/1.4") { mix(order(it), 0.3, 0.5, 1.4) }
        rep("user weight fitted $bu") { mix(order(it), 0.3, bu, 1.4) }
        rep("shipped n-gram and model, user 1.1") { mix(order(it), 0.3, 1.1, 1.4) }
        rep("all fitted $bw") { mix(order(it), bw.first, bw.second, bw.third) }
    }

    private fun extraPart(dev: List<Row>, test: List<Row>) {
        for ((name, rows) in listOf("dev" to dev, "test" to test)) {
            println("$name: the search did not find the word in ${pct(rows.count { !it.inList }, rows.size)} % of swipes; named by the store's words after the context ${pct(rows.count { r -> !r.inList && r.c.any { it.w == r.word && it.src == 'p' } }, rows.size)}, " +
                "its most frequent words ${pct(rows.count { r -> !r.inList && r.c.any { it.w == r.word && it.src == 't' } }, rows.size)}, the n-gram's followers ${pct(rows.count { r -> !r.inList && r.c.any { it.w == r.word && it.src == 'n' } }, rows.size)}")
            for (src in listOf("sp", "spt", "sn", "spn", "sptn")) {
                val d = { r: Row, k: Int -> hit(r, order(r, src), k).i() - hit(r, order(r), k).i() }
                val e = { r: Row, k: Int -> hit(r, mix(order(r, src), 0.3, 0.5, 1.4), k).i() - hit(r, mix(order(r), 0.3, 0.5, 1.4), k).i() }
                println("  +%-4s no model top-1 %s (fixed %d broken %d) top-3 %s | model top-1 %s (fixed %d broken %d) top-3 %s".format(src.drop(1), ci(rows) { d(it, 1) }, rows.count { d(it, 1) > 0 }, rows.count { d(it, 1) < 0 }, ci(rows) { d(it, 3) },
                    ci(rows) { e(it, 1) }, rows.count { e(it, 1) > 0 }, rows.count { e(it, 1) < 0 }, ci(rows) { e(it, 3) }))
            }
        }
    }

    private fun learnPart(dev: List<Row>, test: List<Row>) {
        val from = (a["from"] ?: "2000").toInt()
        for (useModel in listOf(false, true)) {
            if (useModel && test.all { r -> r.c.all { it.model == 0.0 } }) continue
            val w0 = if (useModel) (a["w0"] ?: "0.45,1.1,1.2").split(',').map { it.toDouble() }.let { doubleArrayOf(1.0, it[0], it[1], it[2]) } else doubleArrayOf(1.0, ai, ai)
            println((if (useModel) "with" else "without") + " the model, defaults " + w0.drop(1).joinToString(" / ") { "%.2f".format(it) })
            for ((name, rows) in listOf("dev" to dev, "test" to test)) for (q in listOf(0.9, 0.4)) {
                val res = HashMap<Row, Int>(); val finals = ArrayList<DoubleArray>(); val late = ArrayList<Row>()
                for ((wr, rs) in rows.groupBy { it.writer }) {
                    val o = SwipeLearner(w0); val rnd = Random(wr * 13L + 5)
                    for ((j, r) in rs.sortedBy { it.idx }.withIndex()) {
                        val l = order(r).take(SwipeLearner.CANDS)
                        if (l.size < 2) continue
                        val alts = l.map { SwipeAlt(it.shape, it.base, it.user, it.model) }
                        val d = SwipeLearner.best(alts, w0); val x = SwipeLearner.best(alts, o.applied)
                        if (j >= from) { res[r] = (l[x].w == r.word).i() - (l[d].w == r.word).i(); late += r }
                        // the learned choice acts; an error is noticed with probability q and replaced by the right word
                        val noticed = l[x].w != r.word && rnd.nextDouble() < q
                        val y = if (noticed) l.indexOfFirst { it.w == r.word } else x
                        if (y >= 0) o.observe(alts, y, x, noticed)
                        // wide=1: a right word further down the decoder's list is one more candidate of the event
                        else if (a["wide"] == "1") order(r).drop(SwipeLearner.CANDS).firstOrNull { it.w == r.word }?.let { q2 -> o.observe(alts + SwipeAlt(q2.shape, q2.base, q2.user, q2.model), alts.size, x, true) }
                    }
                    finals += o.applied
                }
                if (late.isEmpty()) continue
                println("  %-4s q=%.1f: after %,d swipes learned minus default top-1 %s (fixed %d broken %d); applied weights, mean over writers %s".format(name, q, from, ci(late) { res[it]!! }, res.values.count { it > 0 }, res.values.count { it < 0 },
                    (1 until w0.size).joinToString(" / ") { i -> "%.2f".format(finals.map { it[i] }.average()) }))
            }
        }
    }

    private class PairCount { var c = 0.0; var k = 0.0 }
    private fun pairsPart(dev: List<Row>, test: List<Row>) {
        for ((name, rows) in listOf("dev" to dev, "test" to test)) for (q in listOf(0.9, 0.4)) {
            // variants: automatic (2.5 corrections, share 0.75), offered (in the strip), prior c x log odds added to the other word's score
            val names = listOf("automatic", "automatic+strip", "prior x0.5", "prior x1", "prior x0.5 up only")
            val d1 = Array(names.size) { HashMap<Row, Int>() }; val d3 = Array(names.size) { HashMap<Row, Int>() }
            var pairs = 0; val all = ArrayList<Row>()
            for ((wr, rs) in rows.groupBy { it.writer }) {
                val m = HashMap<String, HashMap<String, PairCount>>(); val rnd = Random(wr * 17L + 3)
                for (r in rs.sortedBy { it.idx }) {
                    val l = order(r); if (l.isEmpty()) continue
                    all += r
                    val top = l[0]
                    val ps = m[top.w] ?: emptyMap<String, PairCount>()
                    fun share(p: PairCount) = p.c / (p.c + p.k)
                    val auto = ps.entries.filter { it.value.c >= 2.5 && share(it.value) >= 0.75 }.maxByOrNull { it.value.c }?.let { e -> l.firstOrNull { it.w == e.key } }
                    val offer = ps.entries.filter { it.value.c >= 0.75 && share(it.value) >= 0.25 }.maxByOrNull { share(it.value) }?.let { e -> l.firstOrNull { it.w == e.key } }
                    fun front(x: C?) = if (x == null) l else listOf(x) + l.filter { it !== x }
                    fun prior(f: Double, up: Boolean) = if (ps.isEmpty()) l else l.sortedByDescending { c -> noModel(c) + (ps[c.w]?.let { p -> val s = ((p.c + 0.5) / (p.c + p.k + 4.0)).coerceIn(0.05, 0.95); val lo = Math.log(s / (1 - s)); f * (if (up) maxOf(0.0, lo) else lo.coerceAtLeast(-1.0)) } ?: 0.0) }
                    val strip = front(auto).let { f -> if (offer == null || f.indexOf(offer) < 3) f else f.take(2) + offer + f.drop(2).filter { it !== offer } }
                    val vs = listOf(front(auto), strip, prior(0.5, false), prior(1.0, false), prior(0.5, true))
                    for ((i, v) in vs.withIndex()) { d1[i][r] = hit(r, v, 1).i() - hit(r, l, 1).i(); d3[i][r] = hit(r, v, 3).i() - hit(r, l, 3).i() }
                    // what the user does: an error is noticed with probability q and the right word put in its place
                    val wrong = top.w != r.word
                    val fin = if (wrong && rnd.nextDouble() < q) r.word else top.w
                    if (fin == top.w) ps.values.forEach { it.k += 1.0 }
                    else { val e = m.getOrPut(top.w) { HashMap() }; for ((w, p) in e) if (w != fin) p.k += 1.0; if (l.any { it.w == fin }) e.getOrPut(fin) { PairCount() }.c += 1.0 }
                }
                pairs += m.values.sumOf { it.size }
            }
            println("$name q=$q: ${all.size} swipes, $pairs pairs at the end")
            for ((i, n) in names.withIndex()) println("  %-20s top-1 %s (fixed %d broken %d) top-3 %s (+%d -%d)".format(n, ci(all) { d1[i][it]!! }, d1[i].values.count { it > 0 }, d1[i].values.count { it < 0 }, ci(all) { d3[i][it]!! }, d3[i].values.count { it > 0 }, d3[i].values.count { it < 0 }))
        }
    }
}
