// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.UserWords
import dev.vibeboard.engine.decode.sentencesOf
import dev.vibeboard.engine.personal.PersonalLm
import dev.vibeboard.engine.personal.PersonalModel
import dev.vibeboard.engine.predict.AssetFollowers
import dev.vibeboard.engine.decode.NgramAsset
import java.io.File
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * `swipefeat`: the swipes of public writers with everything a ranking can use, for the experiments of docs/engine-swipe.md section 12 (SwipeFeatLab.kt). A writer's words
 * [start] .. [start]+[test] are swiped in order while the store goes on learning them (every word kept, as typed before [start]); the trace is a real How-We-Swipe trace of the
 * word by a random user of [split] (or simulated: noise=X > 0 makes every trace a simulated one of that noise). One line per swipe: writer, index, the word, 1 if it could be
 * found (0 otherwise), number of swipe candidates, then per candidate word|shape|base|user|model|src (src s = search, p = store's words after the context, t = the store's most
 * frequent words, n = the n-gram's followers; only s is in the decoder). Keys: writers, only (odd/even/all), shard i/n, model=1 (needs -Dvb.llm.*), top (12), threads.
 */
class SwipeFeatDump(private val e: SwipeEval) {
    fun run() {
        val a = e.a
        val start = (a["start"] ?: "5000").toInt(); val testN = (a["test"] ?: "6000").toInt(); val top = (a["top"] ?: "12").toInt()
        val noise = (a["noise"] ?: "0").toDouble(); val useModel = a["model"] == "1"
        val sh = (a["shard"] ?: "0/1").split('/').map { it.toInt() }
        val files = File(a["writers"] ?: error("writers=DIR")).listFiles()!!.sortedBy { it.name }.withIndex()
            .filter { (i, _) -> when (a["only"] ?: "all") { "odd" -> i % 2 == 1; "even" -> i % 2 == 0; else -> true } }.filter { (i, _) -> (i / 2) % sh[1] == sh[0] }
        val byWord = if (noise > 0) emptyMap() else e.hwsItems(a["split"] ?: "test").groupBy { it.word }
        val p = e.params()
        val asset = NgramAsset.read(File(a["asset"]!!).readBytes())
        val real = if (useModel) e.lm("real") else null
        val out = File(a["out"] ?: error("out=FILE")).bufferedWriter()
        val next = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(e.threads)
        val futs = (0 until e.threads).map { pool.submit {
            val bg = e.lm("asset"); val fol = AssetFollowers(asset)
            while (true) {
                val k = next.getAndIncrement(); if (k >= files.size) break
                val (fi, f) = files[k]
                val sents = ArrayList<List<String>>(); val first = ArrayList<Int>(); var n = 0
                for (line in f.readLines()) for (s in sentencesOf(line)) { sents += s; first += n; n += s.size }
                val m = PersonalModel(); var lastDay = -1L
                fun learn(si: Int) { val s = sents[si]; for (i in s.indices) { val hr = 480_000L + (first[si] + i).toLong() * 24 / 1500; if (hr / 24 != lastDay) { if (lastDay >= 0) m.compact(hr); lastDay = hr / 24 }
                    m.observe(s[i], s.getOrNull(i - 1), s.getOrNull(i - 2), hr) } }
                val dec = SwipeDecoder(e.lex, e.geo, p)
                val plm = PersonalLm(bg, { w -> e.uni.lp(w) }, e.lex) { m }
                val rnd = Random(31L * fi + 7); val sw = SimSwiper().scaled(if (noise > 0) noise else 1.0)
                var sinceTrie = Int.MAX_VALUE
                for (si in sents.indices) {
                    if (first[si] + sents[si].size <= start) { learn(si); continue }
                    if (first[si] >= start + testN) break
                    if (sinceTrie > 500) {   // the user-word trie is rebuilt at idle moments
                        val ents = ArrayList<Pair<String, Int>>(); m.forEachWord { w, fr -> if (w.all { it in 'a'..'z' || it == '\'' }) ents += w to fr }
                        dec.userLex = UserWords.build(e.lex, ents); sinceTrie = 0
                    }
                    val s = sents[si]
                    val frequent = m.topWords(200)
                    for (i in s.indices) {
                        val w = s[i]
                        val ul: Lexicon? = dec.userLex
                        val ks = SwipeKeys.pathKeys(w) ?: continue
                        if (ks.size < 2) continue
                        if (e.lex.indexOf(w) < 0 && (ul == null || ul.indexOf(w) < 0)) continue
                        val r = byWord[w]
                        val t = if (r != null) r[rnd.nextInt(r.size)].trace else sw.swipe(w, e.geo, rnd) ?: continue
                        val ctx = s.subList(maxOf(0, i - 2), i)
                        val sl = dec.shortlist(t) ?: continue
                        val ll = dec.rescore(sl)
                        val ranked = dec.rank(sl, ll, ctx, plm)
                        val inList = HashSet(sl.words)
                        // extra candidates that only the user's history or the n-gram's followers name
                        val extra = LinkedHashMap<String, Char>()
                        for (x in m.continuations(ctx, 15, knownOnly = true)) if (x !in inList) extra.putIfAbsent(x, 'p')
                        for (x in fol.top(ctx, 15, 25)) if (x !in inList) extra.putIfAbsent(x, 'n')
                        for (x in frequent) if (x !in inList) extra.putIfAbsent(x, 't')
                        val xs = extra.keys.filter { x -> x.all { it in 'a'..'z' || it == '\'' } && (SwipeKeys.pathKeys(x)?.size ?: 0) >= 2 }
                        val xl = xs.map { dec.shapeOf(t, it) ?: Double.NEGATIVE_INFINITY }
                        val best = ranked.firstOrNull()?.logLik ?: Double.NEGATIVE_INFINITY
                        // of the extras only those whose shape could still matter
                        val keep = xs.indices.filter { xl[it].isFinite() && xl[it] > best - 12 }.sortedByDescending { xl[it] }.take(8)
                        val cands = ranked.take(top) + ranked.drop(top).filter { it.word == w }
                        val kw = keep.map { xs[it] }
                        val xlm = if (kw.isEmpty()) DoubleArray(0) else plm.score(ctx, kw + cands.map { it.word }).copyOf(kw.size)
                        val xbase = if (kw.isEmpty()) DoubleArray(0) else plm.lastBase!!.copyOf(kw.size)
                        val words = cands.map { it.word } + kw
                        val ms = if (real != null) synchronized(real) { real.score(s.subList(maxOf(0, i - 6), i), words) } else null
                        val sb = StringBuilder("$fi\t${first[si] + i}\t$w\t${if (w in inList) 1 else 0}\t${sl.words.size}")
                        for ((j, c) in cands.withIndex()) sb.append("\t%s|%.3f|%.3f|%.3f|%.3f|s".format(c.word, c.logLik, c.logLmBase, c.logLm - c.logLmBase, ms?.get(j) ?: 0.0))
                        for ((j, q) in keep.withIndex()) sb.append("\t%s|%.3f|%.3f|%.3f|%.3f|%c".format(kw[j], xl[q], xbase[j], xlm[j] - xbase[j], ms?.get(cands.size + j) ?: 0.0, extra[kw[j]]!!))
                        synchronized(out) { out.write(sb.append('\n').toString()) }
                        sinceTrie++
                    }
                    learn(si)
                }
                System.err.println("writer $fi done")
            }
        } }
        for (x in futs) x.get()
        pool.shutdown(); out.close()
    }
}
