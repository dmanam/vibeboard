// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The personal fit as the app ships it ([SwipeSums], [SwipePersonal]), under the app's own rule of what is learned from (mode `hwspersonal`;
 * docs/engine-swipe.md, section 11). `hwsadapt` measures [SwipeFit], which the app does not run. Every user of the split with at least `minuser` swipes: the first
 * half is the pool, in the order swiped, the second half is decoded with the defaults and with each variant.
 *
 * What a swipe of the pool teaches follows from where the defaults rank its word: in the strip (rank 0-2) it is kept or picked; further down the
 * list it is deleted and typed again ("corr": learned from the correction); not found: nothing. Variants:
 *  - all: every swipe with its true word (an oracle of the outcome); kept: strip only, against [SwipeParams.mlReference] (the app until schema 47); corr: kept and corrected;
 *  - shipped: corr against the rounded [SwipeParams.appReference], what the app does;
 *  - evid: shipped, and the words that were typed in the place of a wrong swipe count by the fit of the trace ([SwipeDecoder.EVIDENCE_MARGIN]) and not by the list;
 *  - +ref: compared with the population's estimates under the app's own alignment and selection instead of [SwipeParams.mlReference];
 *  - +keys: per-key offsets on top (the app does not collect them).
 */
class SwipePersonalEval(private val e: SwipeEval) {
    private class Pool(val all: List<Item>, val kept: List<Item>, val corr: List<Item>)

    private fun rankOf(dec: SwipeDecoder, t: Item, lm: dev.vibeboard.engine.decode.LanguageModel) = dec.decode(t.trace, t.context, lm, 64).indexOfFirst { it.word == t.word }

    private fun fits(t: Item, lm: dev.vibeboard.engine.decode.LanguageModel): Boolean {
        val dec = SwipeDecoder(e.lex, e.geo, e.params()); val best = dec.decode(t.trace, t.context, lm, 64).maxOfOrNull { it.logLik } ?: return false
        return (dec.shapeOf(t.trace, t.word) ?: return false) >= best - SwipeDecoder.EVIDENCE_MARGIN
    }

    private fun sums(items: List<Item>, p: SwipeParams): DoubleArray {
        val s = DoubleArray(SwipeSums.SIZE)
        for (t in items) SwipeSums.of(t.trace, t.word, e.geo, p)?.let { SwipeSums.add(s, it) }
        return s
    }

    private fun <T> par(n: Int, f: (Int) -> T): List<T> {
        val next = AtomicInteger(0); val out = arrayOfNulls<Any?>(n)
        val pool = Executors.newFixedThreadPool(e.threads)
        val fs = (0 until e.threads).map { pool.submit { while (true) { val i = next.getAndIncrement(); if (i >= n) break; out[i] = f(i) } } }
        for (x in fs) x.get()
        pool.shutdown()
        @Suppress("UNCHECKED_CAST") return out.toList() as List<T>
    }

    fun run() {
        val a = e.a
        val d = e.params()
        val lmName = a["lm"] ?: "asset"
        val minUser = (a["minuser"] ?: "30").toInt()
        val n0 = (a["n0"] ?: "20").toDouble()
        val ks = (a["ks"] ?: "10,20,1000").split(',').map { it.toInt() }
        // population reference under the app's alignment: estimates of the fit users, all swipes and kept ones only
        val fitItems = e.hwsItems("fit").shuffled(java.util.Random(3)).take((a["refn"] ?: "12000").toInt())
        val lms = ThreadLocal.withInitial { e.lm(lmName) }
        val decs = ThreadLocal.withInitial { SwipeDecoder(e.lex, e.geo, d) }
        val ranks = par(fitItems.size) { rankOf(decs.get(), fitItems[it], lms.get()) }
        fun reference(items: List<Item>): SwipeParams { val ml = SwipeParams.mlReference().also { it.alpha = d.alpha }; return SwipePersonal.fit(sums(items, d), ml, n0 = 0.0, reference = ml).params }
        val refKept = reference(fitItems.filterIndexed { i, _ -> ranks[i] in 0..2 })
        val refCorr = reference(fitItems.filterIndexed { i, _ -> ranks[i] >= 0 })
        println("reference kept+corr:\n" + refCorr.toText().lines().filter { l -> l.startsWith("mu") || l.startsWith("s") || l.startsWith("end") || l.startsWith("kappa") || l.startsWith("trans") }.joinToString(" "))

        val users = e.hwsItems(a["split"] ?: "dev").groupBy { it.user }.filter { it.value.size >= minUser }.toSortedMap()
        val names = users.keys.toList()
        System.err.println("${names.size} users")
        // per user: variant -> (top1, top3, n)
        val res = par(names.size) { ui ->
            val its = users[names[ui]]!!.sortedBy { it.order }
            val train = its.subList(0, its.size / 2); val test = its.subList(its.size / 2, its.size)
            val lm = lms.get()
            val rk = train.map { rankOf(decs.get(), it, lm) }
            val out = LinkedHashMap<String, IntArray>()
            fun judge(name: String, p: SwipeParams) {
                val dec = SwipeDecoder(e.lex, e.geo, p); var c1 = 0; var c3 = 0
                for (t in test) { val r = rankOf(dec, t, lm); if (r == 0) c1++; if (r in 0..2) c3++ }
                out[name] = intArrayOf(c1, c3, test.size)
            }
            judge("default", d)
            for (k in ks) {
                if (k < 1000 && k > train.size) continue
                val idx = train.indices.take(k)
                val pool = Pool(idx.map { train[it] }, idx.filter { rk[it] in 0..2 }.map { train[it] }, idx.filter { rk[it] >= 0 }.map { train[it] })
                fun fit(items: List<Item>, ref: SwipeParams = SwipeParams.mlReference()) = SwipePersonal.fit(sums(items, d), d, n0 = n0, reference = ref).params
                val tag = if (k >= 1000) "half" else "k$k"
                judge("$tag all", fit(pool.all)); judge("$tag kept", fit(pool.kept)); judge("$tag corr", fit(pool.corr))
                val evid = idx.filter { i -> rk[i] in 0..2 || fits(train[i], lm) }.map { train[it] }
                judge("$tag evid", fit(evid, SwipeParams.appReference()))
                judge("$tag kept+ref", fit(pool.kept, refKept)); judge("$tag shipped", fit(pool.corr, SwipeParams.appReference()))
                val pc = fit(pool.corr, refCorr)
                judge("$tag corr+ref", pc)
                val keyed = SwipeFit.fit(e.geo, pool.corr.map { KeptSwipe(it.trace, it.word) }, pc, prior = pc, n0 = 1e9, rounds = 1)
                judge("$tag corr+ref+keys", keyed.params)
            }
            out
        }
        val variants = res.flatMap { it.keys }.distinct()
        val rnd = java.util.Random(1)
        println("variant\tusers\tswipes\ttop1\ttop3\tdiff1\t[95%]\tdiff3\t[95%]\tbetter/same/worse")
        for (v in variants) {
            val us = res.filter { v in it }
            val n = us.sumOf { it[v]!![2] }
            fun diff(list: List<Map<String, IntArray>>, i: Int) = 100.0 * list.sumOf { it[v]!![i] - it["default"]!![i] } / list.sumOf { it[v]!![2] }
            fun ci(i: Int): String { val b = DoubleArray(2000) { diff(List(us.size) { us[rnd.nextInt(us.size)] }, i) }.sorted(); return "[%.2f, %.2f]".format(b[50], b[1949]) }
            println("%s\t%d\t%d\t%.2f\t%.2f\t%+.2f\t%s\t%+.2f\t%s\t%d/%d/%d".format(v, us.size, n, 100.0 * us.sumOf { it[v]!![0] } / n, 100.0 * us.sumOf { it[v]!![1] } / n,
                diff(us, 0), ci(0), diff(us, 1), ci(1), us.count { it[v]!![0] > it["default"]!![0] }, us.count { it[v]!![0] == it["default"]!![0] }, us.count { it[v]!![0] < it["default"]!![0] }))
        }
    }
}
