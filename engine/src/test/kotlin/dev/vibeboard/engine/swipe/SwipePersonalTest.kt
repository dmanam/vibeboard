// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.CharModel
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.UnigramLm
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwipePersonalTest {
    private val geo = KeyboardGeometry.standard()
    private val words = listOf("hello", "world", "keyboard", "typing", "quiet", "money", "the", "they", "went", "want", "paris", "definitely")

    /** a trace through the key centers of [word] moved by (dx, dy) px, with jitter */
    private fun trace(word: String, dx: Double, dy: Double, rnd: Random, jitter: Double = 6.0): SwipeTrace {
        val ks = SwipeKeys.pathKeys(word)!!
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>()
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val steps = maxOf(2, (Math.hypot(b.cx - a.cx, b.cy - a.cy) / 12).toInt())
            for (s in 0 until steps) {
                val f = s.toDouble() / steps
                xs += Math.round(a.cx + f * (b.cx - a.cx) + dx + jitter * rnd.nextGaussian()).toInt()
                ys += Math.round(a.cy + f * (b.cy - a.cy) + dy + jitter * rnd.nextGaussian()).toInt()
            }
        }
        val e = geo.byCode['a'.code + ks.last()]!!
        xs += Math.round(e.cx + dx).toInt(); ys += Math.round(e.cy + dy).toInt()
        return SwipeTrace(xs.toIntArray(), ys.toIntArray(), IntArray(xs.size) { it * 8 })
    }

    @Test fun sumsAreAdditiveAndOrderFree() {
        val rnd = Random(1); val p = SwipeParams()
        val parts = words.map { assertNotNull(SwipeSums.of(trace(it, 0.0, 20.0, rnd), it, geo, p)) }
        val a = DoubleArray(SwipeSums.SIZE); for (x in parts) SwipeSums.add(a, x)
        val b = DoubleArray(SwipeSums.SIZE); for (x in parts.reversed()) SwipeSums.add(b, x)
        val c = DoubleArray(SwipeSums.SIZE); for (x in parts.shuffled(Random(3))) SwipeSums.add(c, x)
        for (i in 0 until SwipeSums.SIZE) { assertEquals(a[i], b[i], 1e-9 * (1 + abs(a[i]))); assertEquals(a[i], c[i], 1e-9 * (1 + abs(a[i]))) }
        assertEquals(words.size.toDouble(), a[SwipeSums.N])
        assertEquals(SwipeSums.SIZE, SwipeSums.FIELDS.size)
    }

    @Test fun aTapOrAnUnswipeableWordGivesNoSums() {
        assertNull(SwipeSums.of(SwipeTrace(intArrayOf(500, 502), intArrayOf(300, 301), intArrayOf(0, 8)), "hello", geo, SwipeParams()))
        assertNull(SwipeSums.of(trace("hello", 0.0, 0.0, Random(1)), "a", geo, SwipeParams()))
    }

    @Test fun aKnownOffsetIsRecoveredAndDecodingImproves() {
        val rnd = Random(2); val defaults = SwipeParams()
        val dy = 0.45 * geo.pitch                                         // the swiper lands 0.45 key below the centers (defaults: 0.13)
        val train = (0 until 200).map { words[it % words.size].let { w -> w to trace(w, 0.0, dy, rnd) } }
        val s = DoubleArray(SwipeSums.SIZE)
        for ((w, t) in train) SwipeSums.add(s, SwipeSums.of(t, w, geo, defaults)!!)
        val fit = SwipePersonal.fit(s, defaults)
        assertFalse(fit.fallback)
        assertEquals(200, fit.swipes)
        // the estimate shrunk by 200 / 220 toward 0.13, then clamped to 0.4
        assertTrue(abs(fit.params.muY - 0.4) < 0.05, "muY ${fit.params.muY}")
        assertTrue(abs(fit.params.muX) < 0.08, "muX ${fit.params.muX}")
        // the same swiper's next swipes: the true word is more likely under the personal parameters
        val lex = Lexicon(words.toTypedArray(), LongArray(words.size) { 100L })
        val lm = UnigramLm(lex, CharModel(lex.words))
        var gain = 0.0; var okDef = 0; var okFit = 0
        val dDef = SwipeDecoder(lex, geo, defaults); val dFit = SwipeDecoder(lex, geo, fit.params)
        val sDef = SwipeScorer(SwipeKeys(geo, defaults), defaults); val sFit = SwipeScorer(SwipeKeys(geo, fit.params), fit.params)
        for (i in 0 until 60) {
            val w = words[i % words.size]; val t = trace(w, 0.0, dy, rnd)
            val r = Resampled.of(t, geo.pitch, defaults.step, defaults.minPoints, defaults.maxPoints, defaults.minLength)!!
            gain += sFit.logLik(r, SwipeKeys.pathKeys(w)!!) - sDef.logLik(r, SwipeKeys.pathKeys(w)!!)
            if (dDef.decode(t, emptyList(), lm, 1).firstOrNull()?.word == w) okDef++
            if (dFit.decode(t, emptyList(), lm, 1).firstOrNull()?.word == w) okFit++
        }
        assertTrue(gain / 60 > 0.5, "mean log-likelihood gain ${gain / 60}")
        assertTrue(okFit >= okDef, "top-1 $okFit with the fit against $okDef with the defaults")
    }

    @Test fun tooFewSwipesOrNonsenseFallBackToTheDefaults() {
        val rnd = Random(4); val defaults = SwipeParams()
        val s = DoubleArray(SwipeSums.SIZE)
        repeat(9) { val w = words[it]; SwipeSums.add(s, SwipeSums.of(trace(w, 0.0, 0.0, rnd), w, geo, defaults)!!) }
        assertTrue(SwipePersonal.fit(s, defaults).fallback)               // 9 swipes
        val ok = s.copyOf(); SwipeSums.add(ok, SwipeSums.of(trace("hello", 0.0, 0.0, rnd), "hello", geo, defaults)!!)
        assertFalse(SwipePersonal.fit(ok, defaults).fallback)             // 10 swipes
        val nan = ok.copyOf(); nan[SwipeSums.SSX] = Double.NaN
        assertTrue(SwipePersonal.fit(nan, defaults).fallback)
        val far = ok.copyOf(); far[SwipeSums.RY] = 5.0 * far[SwipeSums.N]   // a mean offset of 5 keys: not a swiper, something broke
        val f = SwipePersonal.fit(far, defaults)
        assertTrue(f.fallback)
        assertEquals(defaults.toText(), f.params.toText())
    }

    @Test fun everyParameterIsClamped() {
        val rnd = Random(5); val defaults = SwipeParams()
        val s = DoubleArray(SwipeSums.SIZE)
        repeat(400) { val w = words[it % words.size]; SwipeSums.add(s, SwipeSums.of(trace(w, 0.6 * geo.pitch, 0.0, rnd, jitter = 1.0), w, geo, defaults)!!) }
        val p = SwipePersonal.fit(s, defaults).params
        for ((v, r) in listOf(p.muX to SwipePersonal.OFFSET, p.muY to SwipePersonal.OFFSET, p.sbX to SwipePersonal.OFFSET_SD, p.sbY to SwipePersonal.OFFSET_SD,
                p.sX to SwipePersonal.SHAPE_SD, p.sY to SwipePersonal.SHAPE_SD, p.sStart to SwipePersonal.START_SD, p.startMuX to SwipePersonal.OFFSET,
                p.startMuY to SwipePersonal.OFFSET, p.endShift to SwipePersonal.END_SHIFT, p.sAlong to SwipePersonal.ALONG_SD, p.sPerp to SwipePersonal.PERP_SD,
                p.kappa to SwipePersonal.KAPPA))
            assertTrue(v >= r.lo && v <= r.hi, "$v outside ${r.lo}..${r.hi}")
        for (t in p.trans) assertTrue(t > 0.02 && t < 0.95)
        assertEquals(1.0, p.trans.sum(), 1e-9)
    }

    @Test fun olderWeeksFadeAndTheCountIsTheEffectiveOne() {
        fun week(n: Double, muY: Double) = DoubleArray(SwipeSums.SIZE).also { it[SwipeSums.N] = n; it[SwipeSums.RY] = n * muY; it[SwipeSums.W] = 10 * n }
        assertNull(SwipeSums.faded(emptyMap()))
        // one week, whatever its number: as it is
        assertEquals(week(30.0, 0.2).toList(), SwipeSums.faded(mapOf(2950 to week(30.0, 0.2)))!!.toList())
        // the mean follows the newer week; a gap in the calendar does not matter, only weeks with data
        val two = SwipeSums.faded(mapOf(100 to week(50.0, 0.0), 500 to week(50.0, 0.4)), halfLife = 1.0)!!
        assertEquals(0.4 / 1.5, two[SwipeSums.RY] / two[SwipeSums.N], 1e-9)
        assertEquals(75.0 * 75.0 / (50.0 + 0.25 * 50.0), two[SwipeSums.N], 1e-9)   // (sum of weights)^2 / (sum of squared weights)
        assertEquals(10.0, two[SwipeSums.W] / two[SwipeSums.N], 1e-9)
        // no fading: the plain sums
        val inf = SwipeSums.faded(mapOf(1 to week(5.0, 0.1), 2 to week(7.0, 0.3)), halfLife = Double.POSITIVE_INFINITY)!!
        assertEquals(12.0, inf[SwipeSums.N], 1e-9); assertEquals(0.5 + 2.1, inf[SwipeSums.RY], 1e-9)
    }
}
