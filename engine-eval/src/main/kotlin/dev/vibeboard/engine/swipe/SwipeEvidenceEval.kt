// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * `swipeevidence`: a swipe came out wrong, was deleted, and a word was typed by taps in its place: when is the trace evidence for the typed word? (docs/engine-swipe.md, section 13.) On the swipes of
 * [split] whose first word is wrong: how often a rule accepts the word that was meant, and how often it accepts another word (the user changed their mind): a word drawn by frequency,
 * a word of the same first letter drawn by frequency, the word before and the word after it in the list by frequency (no relation), and the n-gram's likely words after the context. Rules: in the search's list (the app until
 * rule 32); shape within m nats of the best candidate's; the same, and no other rule. Also with the meant word taken out of the lexicon (a name the search cannot find).
 */
class SwipeEvidenceEval(private val e: SwipeEval) {
    fun run() {
        val p = e.params(); val margins = listOf(3.0, 6.0, 9.0, 12.0, 16.0, 20.0, 30.0)
        val items = e.hwsItems(e.a["split"] ?: "dev").let { it.take((e.a["max"] ?: "1000000").toInt()) }
        // cumulative frequency for drawing words
        val lp = e.lex.lp; val cum = DoubleArray(lp.size); var c = 0.0
        for (i in lp.indices) { c += Math.exp(lp[i].toDouble()); cum[i] = c }
        fun draw(r: Random): String { val x = r.nextDouble() * c; var i = java.util.Arrays.binarySearch(cum, x); if (i < 0) i = -i - 1; return e.lex.words[minOf(i, lp.size - 1)] }
        val fol = dev.vibeboard.engine.predict.AssetFollowers(dev.vibeboard.engine.decode.NgramAsset.read(java.io.File(e.a["asset"]!!).readBytes()))
        val kinds = listOf("meant", "meant, not listed", "frequency", "same first letter", "likely next")
        class Acc { val n = IntArray(kinds.size); val list = IntArray(kinds.size); val m = Array(kinds.size) { IntArray(margins.size) }; var swipes = 0; var wrong = 0; val miss = ArrayList<Double>() }
        val total = Acc(); val next = AtomicInteger(0); val pool = Executors.newFixedThreadPool(e.threads)
        val futs = (0 until e.threads).map { pool.submit {
            val dec = SwipeDecoder(e.lex, e.geo, p); val lm = e.lm("asset"); val a = Acc()
            while (true) {
                val i = next.getAndIncrement(); if (i >= items.size) break
                val t = items[i]; a.swipes++
                val all = dec.decode(t.trace, t.context, lm, 64)
                if (all.isEmpty() || all[0].word == t.word) continue
                a.wrong++
                val best = all.maxOf { it.logLik }; val rnd = Random(i * 31L + 1); val listed = all.map { it.word }.toSet()
                fun look(k: Int, w: String) {
                    if (w == all[0].word || (SwipeKeys.pathKeys(w)?.size ?: 0) < 2) return
                    a.n[k]++; if (w in listed) a.list[k]++
                    val s = dec.shapeOf(t.trace, w) ?: return
                    for ((j, m) in margins.withIndex()) if (s >= best - m) a.m[k][j]++
                }
                look(0, t.word); if (t.word !in listed) look(1, t.word)
                repeat(5) { look(2, draw(rnd)) }
                repeat(3) { var w = draw(rnd); var g = 0; while (w[0] != t.word[0] && g++ < 400) w = draw(rnd); if (w != t.word && w[0] == t.word[0]) look(3, w) }
                for (w in fol.top(t.context.takeLast(2), 5, 5).filter { it != t.word && it.all { x -> x in 'a'..'z' || x == '\'' } }.take(5)) look(4, w)
            }
            synchronized(total) { total.swipes += a.swipes; total.wrong += a.wrong; for (k in kinds.indices) { total.n[k] += a.n[k]; total.list[k] += a.list[k]; for (j in margins.indices) total.m[k][j] += a.m[k][j] } }
        } }
        for (x in futs) x.get()
        pool.shutdown()
        println("${total.swipes} swipes, ${total.wrong} with a wrong first word. Accepted %, by rule:")
        println("%-20s %7s %7s ".format("typed word", "n", "listed") + margins.joinToString(" ") { "%6s".format("<=" + it.toInt()) })
        for ((k, n) in kinds.withIndex()) println("%-20s %7d %7.1f ".format(n, total.n[k], 100.0 * total.list[k] / maxOf(1, total.n[k])) + margins.indices.joinToString(" ") { "%6.1f".format(100.0 * total.m[k][it] / maxOf(1, total.n[k])) })
    }
}
