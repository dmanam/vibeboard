// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.UserWords
import dev.vibeboard.engine.decode.sentencesOf
import dev.vibeboard.engine.personal.PersonalLm
import dev.vibeboard.engine.personal.PersonalModel
import java.io.File
import java.util.Random

/**
 * What the personal store does for swiped words (mode `swipewriters`; docs/engine-swipe.md, section 11). Stand-in users: public writers, one text file of
 * messages each, oldest first ([writers]=DIR). The store learns the [hist] words before word [start] (every word counts as kept), the next [test] words are
 * swiped: each with a real How-We-Swipe trace of that word by a random participant of the [split] users where one exists, else a simulated one. Systems, all
 * with the user-word trie as the app has it: ngram (the app until schema 47) and personal ([PersonalLm] on top). Reported pooled and paired, 95 % intervals over writers.
 */
class SwipeWriterEval(private val e: SwipeEval) {
    fun run() {
        val a = e.a
        val start = (a["start"] ?: "10000").toInt(); val testN = (a["test"] ?: "1500").toInt()
        val hists = (a["hist"] ?: "100,1000,10000").split(',').map { it.toInt() }
        val files = File(a["writers"] ?: error("writers=DIR")).listFiles()!!.sortedBy { it.name }
        val byWord = e.hwsItems(a["split"] ?: "test").groupBy { it.word }
        val p = e.params()
        class Row(val n: Int, val real: Int, val b1: Int, val b3: Int, val q1: Int, val q3: Int, val up: Int, val down: Int)
        val out = java.util.TreeMap<Int, MutableList<Row>>()
        val next = java.util.concurrent.atomic.AtomicInteger(0); val pool = java.util.concurrent.Executors.newFixedThreadPool(e.threads)
        val futs = (0 until e.threads).map { pool.submit { val bg = e.lm(a["lm"] ?: "asset"); val sw = SimSwiper(); while (true) {
            val fi = next.getAndIncrement(); if (fi >= files.size) break
            val f = files[fi]
            val sents = ArrayList<List<String>>(); val first = ArrayList<Int>(); var n = 0
            for (line in f.readLines()) for (s in sentencesOf(line)) { sents += s; first += n; n += s.size }
            if (n < start + testN) continue
            for (h in hists) {
                val m = PersonalModel(); var last = -1L
                for (si in sents.indices) {
                    if (first[si] < start - h || first[si] + sents[si].size > start) continue
                    val s = sents[si]
                    for (i in s.indices) { val hr = 480_000L + (first[si] + i).toLong() * 24 / 1500; if (hr / 24 != last) { if (last >= 0) m.compact(hr); last = hr / 24 }; m.observe(s[i], s.getOrNull(i - 1), s.getOrNull(i - 2), hr) }
                }
                val ents = ArrayList<Pair<String, Int>>(); m.forEachWord { w, fr -> if (w.all { it in 'a'..'z' || it == '\'' }) ents += w to fr }
                val ul: Lexicon? = UserWords.build(e.lex, ents)
                val dec = SwipeDecoder(e.lex, e.geo, p); dec.userLex = ul
                val plm = PersonalLm(bg, { w -> e.uni.lp(w) }, e.lex) { m }
                val rnd = Random(31L * fi + 7)
                var k = 0; var real = 0; var b1 = 0; var b3 = 0; var q1 = 0; var q3 = 0; var up = 0; var down = 0
                for (si in sents.indices) {
                    if (first[si] < start || first[si] + sents[si].size > start + testN) continue
                    val s = sents[si]
                    for (i in s.indices) {
                        val w = s[i]
                        if (e.lex.indexOf(w) < 0 && (ul == null || ul.indexOf(w) < 0)) continue
                        val ks = SwipeKeys.pathKeys(w) ?: continue
                        if (ks.size < 2) continue
                        val r = byWord[w]
                        val t = if (r != null) { real++; r[rnd.nextInt(r.size)].trace } else sw.swipe(w, e.geo, rnd) ?: continue
                        val ctx = s.subList(maxOf(0, i - 2), i)
                        val sl = dec.shortlist(t); k++
                        if (sl == null) continue
                        val ll = dec.rescore(sl)
                        val rb = dec.rank(sl, ll, ctx, bg).indexOfFirst { it.word == w }; val rq = dec.rank(sl, ll, ctx, plm).indexOfFirst { it.word == w }
                        if (rb == 0) b1++; if (rb in 0..2) b3++; if (rq == 0) q1++; if (rq in 0..2) q3++
                        if (rq == 0 && rb != 0) up++; if (rb == 0 && rq != 0) down++
                    }
                }
                synchronized(out) { out.getOrPut(h) { ArrayList() } += Row(k, real, b1, b3, q1, q3, up, down) }
            }
            e.status("writer ${fi + 1}/${files.size}")
        } } }
        for (x in futs) x.get()
        pool.shutdown()
        println("hist\twriters\tswipes\treal%\tngram1\tpersonal1\tdiff1\t[95%]\tngram3\tpersonal3\tdiff3\tfixed\tbroken\twriters better/worse")
        val rnd = Random(1)
        for ((h, rows) in out) {
            val n = rows.sumOf { it.n }
            fun d(l: List<Row>) = 100.0 * l.sumOf { it.q1 - it.b1 } / l.sumOf { it.n }
            val b = DoubleArray(2000) { d(List(rows.size) { rows[rnd.nextInt(rows.size)] }) }.sorted()
            println("%d\t%d\t%d\t%.0f\t%.2f\t%.2f\t%+.2f\t[%.2f, %.2f]\t%.2f\t%.2f\t%+.2f\t%d\t%d\t%d/%d".format(h, rows.size, n, 100.0 * rows.sumOf { it.real } / n, 100.0 * rows.sumOf { it.b1 } / n,
                100.0 * rows.sumOf { it.q1 } / n, d(rows), b[50], b[1949], 100.0 * rows.sumOf { it.b3 } / n, 100.0 * rows.sumOf { it.q3 } / n, 100.0 * rows.sumOf { it.q3 - it.b3 } / n,
                rows.sumOf { it.up }, rows.sumOf { it.down }, rows.count { it.q1 > it.b1 }, rows.count { it.q1 < it.b1 }))
        }
    }
}
