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

/**
 * `swipehints`: the search's candidates completed by hints ([SwipeDecoder.withHints]), per source, on the writers of [SwipeWriterEval] with the personal store in the ranking (no model). Sources: p the
 * store's words after the context, t its [top] most frequent words, n the n-gram's followers, l1 / l5 / l20 the main lexicon's most frequent 1,000 / 5,000 / 20,000 words (the control: is it the user's
 * history or just common words?). Also the time the hints take. Keys as swipewriters; only=odd/even, sets=p,pt,...
 */
class SwipeHintEval(private val e: SwipeEval) {
    fun run() {
        val a = e.a
        val start = (a["start"] ?: "10000").toInt(); val testN = (a["test"] ?: "1200").toInt(); val h = (a["hist"] ?: "10000").toInt(); val top = (a["top"] ?: "200").toInt()
        val sets = (a["sets"] ?: "p,pt,n,pn,ptn,l1,l5,l20,ptn+l5").split(',')
        val files = File(a["writers"]!!).listFiles()!!.sortedBy { it.name }.filterIndexed { i, _ -> when (a["only"] ?: "all") { "odd" -> i % 2 == 1; "even" -> i % 2 == 0; else -> true } }
        val byWord = e.hwsItems(a["split"] ?: "test").groupBy { it.word }
        val p = e.params(); val asset = dev.vibeboard.engine.decode.NgramAsset.read(File(a["asset"]!!).readBytes())
        val common = e.lex.words.indices.sortedByDescending { e.lex.lp[it] }.map { e.lex.words[it] }
        class R1(val n: Int, val b: IntArray, val f: IntArray, val br: IntArray, val t3: IntArray, val ns: LongArray, val nsBase: Long)
        val rows = java.util.Collections.synchronizedList(ArrayList<R1>())
        val next = java.util.concurrent.atomic.AtomicInteger(0); val pool = java.util.concurrent.Executors.newFixedThreadPool(e.threads)
        val futs = (0 until e.threads).map { pool.submit {
            val bg = e.lm("asset"); val fol = dev.vibeboard.engine.predict.AssetFollowers(asset); val sw = SimSwiper()
            while (true) {
                val fi = next.getAndIncrement(); if (fi >= files.size) break
                val sents = ArrayList<List<String>>(); val first = ArrayList<Int>(); var n = 0
                for (line in files[fi].readLines()) for (s in sentencesOf(line)) { sents += s; first += n; n += s.size }
                if (n < start + testN) continue
                val m = PersonalModel(); var last = -1L
                for (si in sents.indices) { if (first[si] < start - h || first[si] + sents[si].size > start) continue; val s = sents[si]
                    for (i in s.indices) { val hr = 480_000L + (first[si] + i).toLong() * 24 / 1500; if (hr / 24 != last) { if (last >= 0) m.compact(hr); last = hr / 24 }; m.observe(s[i], s.getOrNull(i - 1), s.getOrNull(i - 2), hr) } }
                val ents = ArrayList<Pair<String, Int>>(); m.forEachWord { w, fr -> if (w.all { it in 'a'..'z' || it == '\'' }) ents += w to fr }
                val dec = SwipeDecoder(e.lex, e.geo, p); dec.userLex = UserWords.build(e.lex, ents); val ul = dec.userLex
                val plm = PersonalLm(bg, { w -> e.uni.lp(w) }, e.lex) { m }
                val freq = m.topWords(top); val rnd = Random(31L * fi + 7)
                val b = IntArray(sets.size + 1); val f = IntArray(sets.size); val br = IntArray(sets.size); val t3 = IntArray(sets.size + 1); val ns = LongArray(sets.size); var nsb = 0L; var k = 0
                for (si in sents.indices) {
                    if (first[si] < start || first[si] + sents[si].size > start + testN) continue
                    val s = sents[si]
                    for (i in s.indices) {
                        val w = s[i]
                        if (e.lex.indexOf(w) < 0 && (ul == null || ul.indexOf(w) < 0)) continue
                        if ((SwipeKeys.pathKeys(w)?.size ?: 0) < 2) continue
                        val r = byWord[w]; val t = if (r != null) r[rnd.nextInt(r.size)].trace else sw.swipe(w, e.geo, rnd) ?: continue
                        val ctx = s.subList(maxOf(0, i - 2), i)
                        val t0 = System.nanoTime(); val sl = dec.shortlist(t); k++; if (sl == null) continue
                        val ll = dec.rescore(sl); nsb += System.nanoTime() - t0
                        val r0 = dec.rank(sl, ll, ctx, plm).indexOfFirst { it.word == w }
                        if (r0 == 0) b[sets.size]++; if (r0 in 0..2) t3[sets.size]++
                        for ((q, set) in sets.withIndex()) {
                            val t1 = System.nanoTime()
                            val hs = LinkedHashSet<String>()
                            if ('p' in set) hs += m.continuations(ctx, 15, knownOnly = true)
                            if ('n' in set) hs += fol.top(ctx, 15, 25)
                            if ('t' in set) hs += freq
                            if ("l20" in set) hs += common.subList(0, 20000) else if ("l5" in set) hs += common.subList(0, 5000) else if ("l1" in set) hs += common.subList(0, 1000)
                            val x = dec.withHints(sl, ll, hs); ns[q] += System.nanoTime() - t1
                            val rk = dec.rank(x.sl, x.logLik, ctx, plm).indexOfFirst { it.word == w }
                            if (rk == 0) b[q]++; if (rk in 0..2) t3[q]++
                            if (rk == 0 && r0 != 0) f[q]++; if (r0 == 0 && rk != 0) br[q]++
                        }
                    }
                }
                rows += R1(k, b, f, br, t3, ns, nsb)
            }
        } }
        for (x in futs) x.get()
        pool.shutdown()
        val n = rows.sumOf { it.n }; val z = sets.size; val rnd = Random(1)
        println("${rows.size} writers, $n swipes; without hints top-1 %.2f top-3 %.2f, %.2f ms per swipe".format(100.0 * rows.sumOf { it.b[z] } / n, 100.0 * rows.sumOf { it.t3[z] } / n, rows.sumOf { it.nsBase } / 1e6 / n))
        for ((q, set) in sets.withIndex()) {
            val d = { l: List<R1> -> 100.0 * l.sumOf { it.b[q] - it.b[z] } / l.sumOf { it.n } }
            val bs = DoubleArray(2000) { d(List(rows.size) { rows[rnd.nextInt(rows.size)] }) }.sorted()
            println("  %-8s top-1 %+.2f [%.2f, %.2f] fixed %d broken %d, top-3 %+.2f, %.3f ms".format(set, d(rows), bs[50], bs[1949], rows.sumOf { it.f[q] }, rows.sumOf { it.br[q] }, 100.0 * rows.sumOf { it.t3[q] - it.t3[z] } / n, rows.sumOf { it.ns[q] } / 1e6 / n))
        }
    }
}
