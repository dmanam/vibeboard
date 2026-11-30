// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * `taptransfer`: does where a person's taps land say anything about their swipes? (docs/engine-swipe.md, section 12.1.) How-We-Swipe's single-letter words are taps of the
 * same people on the same keyboard, few per person. Per user: the mean tap offset from the key (touch-down, taps moving less than [MOVE] key widths) and their swipes' touch-down offset from
 * the first key and whole-trace offset ([SwipeSums]). Reported: correlations over users (with the swipes' own split-half correlation as the ceiling), the
 * regression of the swipe's offsets on the tap's on the fit users, and held-out decoding with the swipe's offset means shifted by that prediction, next to the same shift taken from
 * the user's own other swipes (the most any knowledge of the offset can give).
 */
class SwipeTapTransfer(private val e: SwipeEval) {
    private class U(val tx: Double, val ty: Double, val nt: Int, val tsd: Double, val sx: DoubleArray, val sy: DoubleArray, val rx: DoubleArray, val ry: DoubleArray, val sw: List<Item>)
    private fun corr(a: List<Double>, b: List<Double>): Double { val ma = a.average(); val mb = b.average(); var s = 0.0; var x = 0.0; var y = 0.0
        for (i in a.indices) { s += (a[i] - ma) * (b[i] - mb); x += (a[i] - ma) * (a[i] - ma); y += (b[i] - mb) * (b[i] - mb) }; return s / sqrt(x * y) }
    /** slope of the weighted regression of [y] on [x] through the means */
    private fun slope(x: List<Double>, y: List<Double>, w: List<Double>): Double { val sw = w.sum(); val mx = x.indices.sumOf { w[it] * x[it] } / sw; val my = y.indices.sumOf { w[it] * y[it] } / sw
        return x.indices.sumOf { w[it] * (x[it] - mx) * (y[it] - my) } / x.indices.sumOf { w[it] * (x[it] - mx) * (x[it] - mx) } }

    private fun users(split: String, minTaps: Int, minSwipes: Int): List<U> {
        val p = e.params(); val pitch = e.geo.pitch
        return e.hwsItems(split, keepAll = true).groupBy { it.user }.toSortedMap().mapNotNull { (_, its) ->
            val taps = its.filter { it.status == "single" && (0 until it.trace.size).all { j -> hypot((it.trace.xs[j] - it.trace.xs[0]).toDouble(), (it.trace.ys[j] - it.trace.ys[0]).toDouble()) < MOVE * pitch } }
                .mapNotNull { t -> val k = e.geo.byCode['a'.code + SwipeKeys.pathKeys(t.word)!![0]]!!; val dx = (t.trace.xs[0] - k.cx) / pitch; val dy = (t.trace.ys[0] - k.cy) / pitch; if (hypot(dx, dy) < 0.9) dx to dy else null }
            val sw = its.filter { it.status == "ok" }.sortedBy { it.order }
            if (taps.size < minTaps || sw.size < minSwipes) return@mapNotNull null
            val sx = DoubleArray(sw.size) { (sw[it].trace.xs[0] - e.geo.byCode['a'.code + SwipeKeys.pathKeys(sw[it].word)!![0]]!!.cx) / pitch }
            val sy = DoubleArray(sw.size) { (sw[it].trace.ys[0] - e.geo.byCode['a'.code + SwipeKeys.pathKeys(sw[it].word)!![0]]!!.cy) / pitch }
            val r = sw.map { SwipeSums.of(it.trace, it.word, e.geo, p) }
            val mx = taps.map { it.first }.average(); val my = taps.map { it.second }.average()
            U(mx, my, taps.size, sqrt(taps.sumOf { (it.first - mx) * (it.first - mx) + (it.second - my) * (it.second - my) } / (2.0 * maxOf(1, taps.size - 1))), sx, sy,
                DoubleArray(sw.size) { r[it]?.get(SwipeSums.RX) ?: Double.NaN }, DoubleArray(sw.size) { r[it]?.get(SwipeSums.RY) ?: Double.NaN }, sw)
        }
    }
    private fun mean(a: DoubleArray, f: (Int) -> Boolean = { true }): Double { var s = 0.0; var n = 0; for (i in a.indices) if (f(i) && a[i].isFinite()) { s += a[i]; n++ }; return if (n == 0) 0.0 else s / n }

    fun run() {
        val minTaps = (e.a["mintaps"] ?: "2").toInt(); val minSw = (e.a["minswipes"] ?: "10").toInt()
        val fit = users("fit", minTaps, minSw)
        println("fit users with >= $minTaps taps and >= $minSw swipes: ${fit.size}, taps ${fit.sumOf { it.nt }}, swipes ${fit.sumOf { it.sw.size }}")
        for ((name, t, s) in listOf(Triple("x", { u: U -> u.tx }, { u: U -> u.sx }), Triple("y", { u: U -> u.ty }, { u: U -> u.sy }))) {
            val g = if (name == "x") { u: U -> u.rx } else { u: U -> u.ry }
            println("$name: tap mean ~ swipe touch-down r=%.3f; ~ swipe whole-trace offset r=%.3f | ceiling: touch-down even~odd swipes r=%.3f, whole-trace even~odd r=%.3f".format(
                corr(fit.map(t), fit.map { mean(s(it)) }), corr(fit.map(t), fit.map { mean(g(it)) }),
                corr(fit.map { u -> mean(s(u)) { it % 2 == 0 } }, fit.map { u -> mean(s(u)) { it % 2 == 1 } }), corr(fit.map { u -> mean(g(u)) { it % 2 == 0 } }, fit.map { u -> mean(g(u)) { it % 2 == 1 } })))
        }
        val wide = fit.filter { it.nt >= 3 }
        println("spread: tap sd ~ swipe touch-down sd over ${wide.size} users with 3+ taps r=%.3f".format(corr(wide.map { it.tsd }, wide.map { u -> val m = mean(u.sy); sqrt(u.sy.sumOf { (it - m) * (it - m) } / u.sy.size) })))
        val w = fit.map { it.nt.toDouble() / (it.nt + 2.0) }
        val bx = slope(fit.map { it.tx }, fit.map { mean(it.rx) }, w); val by = slope(fit.map { it.ty }, fit.map { mean(it.ry) }, w)
        val bsx = slope(fit.map { it.tx }, fit.map { mean(it.sx) - mean(it.rx) }, w); val bsy = slope(fit.map { it.ty }, fit.map { mean(it.sy) - mean(it.ry) }, w)
        val mtx = fit.sumOf { it.tx * it.nt } / fit.sumOf { it.nt }; val mty = fit.sumOf { it.ty * it.nt } / fit.sumOf { it.nt }
        val mrx = fit.map { mean(it.rx) }.average(); val mry = fit.map { mean(it.ry) }.average(); val msx = fit.map { mean(it.sx) - mean(it.rx) }.average(); val msy = fit.map { mean(it.sy) - mean(it.ry) }.average()
        println("regression on the tap offset: whole-trace x %.3f y %.3f; touch-down beyond it x %.3f y %.3f".format(bx, by, bsx, bsy))
        for (split in listOf("dev", "test")) {
            val us = users(split, minTaps, minSw)
            val next = AtomicInteger(0); val pool = Executors.newFixedThreadPool(e.threads)
            val res = arrayOfNulls<IntArray>(us.size)   // default1, tap1, own1, default3, tap3, own3, n
            val futs = (0 until e.threads).map { pool.submit {
                val lm = e.lm("asset")
                while (true) {
                    val i = next.getAndIncrement(); if (i >= us.size) break
                    val u = us[i]; val d = e.params(); val o = IntArray(7)
                    val tp = d.copy().also { it.muX += bx * (u.tx - mtx); it.muY += by * (u.ty - mty); it.startMuX += bsx * (u.tx - mtx); it.startMuY += bsy * (u.ty - mty) }
                    val half = u.sw.size / 2
                    val sh = half / (half + 5.0)
                    val op = d.copy().also { it.muX += sh * (mean(u.rx) { j -> j < half } - mrx); it.muY += sh * (mean(u.ry) { j -> j < half } - mry)
                        it.startMuX += sh * (mean(u.sx) { j -> j < half } - mean(u.rx) { j -> j < half } - msx); it.startMuY += sh * (mean(u.sy) { j -> j < half } - mean(u.ry) { j -> j < half } - msy) }
                    for ((k, p) in listOf(d, tp, op).withIndex()) { val dec = SwipeDecoder(e.lex, e.geo, p)
                        for (j in half until u.sw.size) { val rk = dec.decode(u.sw[j].trace, u.sw[j].context, lm, 8).indexOfFirst { it.word == u.sw[j].word }; if (rk == 0) o[k]++; if (rk in 0..2) o[3 + k]++; if (k == 0) o[6]++ } }
                    res[i] = o
                }
            } }
            for (x in futs) x.get(); pool.shutdown()
            val rs = res.map { it!! }; val n = rs.sumOf { it[6] }; val rnd = java.util.Random(1)
            fun ci(a: Int, b: Int): String {
                fun d(l: List<IntArray>) = 100.0 * l.sumOf { it[a] - it[b] } / l.sumOf { it[6] }
                val q = DoubleArray(2000) { d(List(rs.size) { rs[rnd.nextInt(rs.size)] }) }.sorted(); return "%+.2f [%.2f, %.2f]".format(d(rs), q[50], q[1949]) }
            println("$split: ${us.size} users, $n swipes; default top-1 %.2f top-3 %.2f; shifted by taps: top-1 ${ci(1, 0)} top-3 ${ci(4, 3)}; by own other swipes: top-1 ${ci(2, 0)} top-3 ${ci(5, 3)}".format(100.0 * rs.sumOf { it[0] } / n, 100.0 * rs.sumOf { it[3] } / n))
        }
    }
    companion object { const val MOVE = 0.35 }
}
