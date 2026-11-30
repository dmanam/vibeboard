// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine.swipe

import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.Lexicon
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwipeDecoderTest {
    private val geo = KeyboardGeometry.standard()

    /** A trace through the key centers of [word] (moved by dx, dy px), a point every 9 px, 8 ms apart, with optional jitter. */
    private fun trace(word: String, dx: Double = 0.0, dy: Double = 0.0, jitter: Double = 0.0, seed: Long = 1): SwipeTrace {
        val ks = SwipeKeys.pathKeys(word)!!
        val rnd = Random(seed)
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>()
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val len = Math.hypot(b.cx - a.cx, b.cy - a.cy); val steps = maxOf(1, (len / 9).toInt())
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

    private val lex = Lexicon.of("the" to 1000, "they" to 300, "then" to 200, "to" to 900, "too" to 150, "hello" to 50, "help" to 80,
        "world" to 60, "word" to 70, "we'll" to 20, "well" to 90, "quiet" to 30, "quit" to 25, "a" to 800, "type" to 40, "tire" to 10, "tie" to 12)

    private val uniform = object : LanguageModel {
        override val name = "uniform"
        override fun score(context: List<String>, candidates: List<String>) = DoubleArray(candidates.size)
    }

    private val unigram = object : LanguageModel {
        override val name = "uni"
        override fun score(context: List<String>, candidates: List<String>) = DoubleArray(candidates.size) { val i = lex.indexOf(candidates[it]); if (i >= 0) lex.lp[i] else -20.0 }
    }

    @Test fun pathKeysCollapseDoublesAndApostrophes() {
        assertTrue(SwipeKeys.pathKeys("too")!!.contentEquals(SwipeKeys.pathKeys("to")!!))
        assertTrue(SwipeKeys.pathKeys("we'll")!!.contentEquals(SwipeKeys.pathKeys("wel")!!))
        assertEquals(1, SwipeKeys.pathKeys("aa")!!.size)
        assertNull(SwipeKeys.pathKeys("café"))
    }

    @Test fun resamplesAtEqualArcLengthAndRejectsTaps() {
        val r = Resampled.of(trace("qp"), 108.0, 0.25, 6, 96, 0.6)!!
        assertEquals(9.0, r.length, 0.05)
        assertEquals(37, r.n)
        for (i in 1 until r.n) assertEquals(r.spacing, Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]), 1e-6)
        assertNull(Resampled.of(SwipeTrace(intArrayOf(500, 510, 505), intArrayOf(300, 302, 301), intArrayOf(0, 8, 16)), 108.0, 0.25, 6, 96, 0.6))
    }

    @Test fun likelihoodPrefersTheTracedWordAndIgnoresDoubles() {
        val p = SwipeParams()
        val sc = SwipeScorer(SwipeKeys(geo, p), p)
        val r = Resampled.of(trace("hello", jitter = 4.0), 108.0, p.step, p.minPoints, p.maxPoints, p.minLength)!!
        val lHello = sc.logLik(r, SwipeKeys.pathKeys("hello")!!)
        assertTrue(lHello > sc.logLik(r, SwipeKeys.pathKeys("help")!!) + 3)
        assertTrue(lHello > sc.logLik(r, SwipeKeys.pathKeys("helo")!!) - 1e-9 && lHello < sc.logLik(r, SwipeKeys.pathKeys("helo")!!) + 1e-9)
    }

    @Test fun decodesCleanTracesTopOne() {
        val d = SwipeDecoder(lex, geo)
        for (w in listOf("the", "they", "hello", "world", "quiet", "help")) {
            val out = d.decode(trace(w, jitter = 3.0), emptyList(), unigram, 3)
            assertEquals(w, out.first().word, "decoding $w: ${out.map { it.word }}")
        }
    }

    @Test fun sameNPathWordsTieOnLikelihoodAndTheLanguageModelChooses() {
        val d = SwipeDecoder(lex, geo)
        val sl = assertNotNull(d.shortlist(trace("to")))
        val ll = d.rescore(sl)
        val i = sl.words.indexOf("to"); val j = sl.words.indexOf("too")
        assertTrue(i >= 0 && j >= 0, "to and too both found: ${sl.words}")
        assertEquals(ll[i], ll[j], 1e-9)
        assertEquals("to", d.rank(sl, ll, emptyList(), unigram).first().word)
        val wells = d.rank(assertNotNull(d.shortlist(trace("well"))), d.rescore(d.shortlist(trace("well"))!!), emptyList(), uniform).map { it.word }
        assertTrue("well" in wells && "we'll" in wells, "$wells")
    }

    @Test fun userWordsAreReachableOnlyThroughTheUserLexicon() {
        val d = SwipeDecoder(lex, geo)
        assertTrue(d.decode(trace("zoe"), emptyList(), uniform, 10).none { it.word == "zoe" })
        d.userLex = Lexicon(arrayOf("zoe"), longArrayOf(5), lex.unkMass, lex.counts.sum().toDouble())
        val out = d.decode(trace("zoe"), emptyList(), unigram, 3)
        assertEquals("zoe", out.first().word)
        assertTrue(out.first().user)
        d.userLex = null
        assertTrue(d.decode(trace("zoe"), emptyList(), uniform, 10).none { it.word == "zoe" })
    }

    @Test fun theUsersOwnCountsWeighInThroughThePersonalLm() {
        // "to" and "too" have the same path; the background prefers "to". A user who keeps writing "me too" gets "too" after "me", and only there
        val d = SwipeDecoder(lex, geo)
        val store = dev.vibeboard.engine.personal.PersonalModel()
        repeat(60) { store.observe("me", null, null, 480_000L + it); store.observe("too", "me", null, 480_000L + it) }
        repeat(60) { store.observe("to", "went", null, 480_000L + it) }
        var on = true
        val plm = dev.vibeboard.engine.personal.PersonalLm(unigram, { w -> unigram.score(emptyList(), listOf(w))[0] }, lex) { if (on) store else null }
        assertEquals("to", d.decode(trace("to"), listOf("me"), unigram, 3).first().word)
        val mine = d.decode(trace("to"), listOf("me"), plm, 3)
        assertEquals("too", mine.first().word)
        assertTrue(mine.first().logLm > mine.first().logLmBase)
        assertEquals("to", d.decode(trace("to"), listOf("went"), plm, 3).first().word)
        // the store switched off: exactly the background's order and scores, and no user part
        on = false
        val off = d.decode(trace("to"), listOf("me"), plm, 3); val bg = d.decode(trace("to"), listOf("me"), unigram, 3)
        assertEquals(bg.map { it.word to it.score }, off.map { it.word to it.score })
        assertTrue(off.all { it.logLm == it.logLmBase })
    }

    @Test fun aHintIsScoredEvenIfTheSearchDroppedItAndOnlyIfItFitsTheTrace() {
        val p = SwipeParams(); p.beam = 1; p.prune = 0.0; p.retryBeam = 0; p.shortlist = 1                 // a search that loses nearly everything
        val d = SwipeDecoder(lex, geo, p)
        val sl = assertNotNull(d.shortlist(trace("hello")))
        val ll = d.rescore(sl)
        val missing = listOf("hello", "quiet", "the").filter { it !in sl.words }
        assertTrue("quiet" in missing && "the" in missing)
        val x = d.withHints(sl, ll, listOf("hello", "quiet", "the", "notaword", "q"))
        assertTrue("hello" in x.sl.words, "${x.sl.words}")
        assertTrue("quiet" !in x.sl.words && "the" !in x.sl.words && "notaword" !in x.sl.words, "${x.sl.words}")   // far from the trace, or in no lexicon
        assertEquals(x.sl.words.size, x.logLik.size); assertEquals(x.sl.words.size, x.sl.words.toSet().size)
        assertEquals(d.shapeOf(trace("hello"), "hello")!!, x.logLik[x.sl.words.indexOf("hello")], 1e-9)
        assertEquals("hello", d.decode(trace("hello"), emptyList(), unigram, 3, listOf("hello")).first().word)
        // no hints: exactly the search's own result
        assertEquals(d.decode(trace("hello"), emptyList(), unigram, 3).map { it.word }, d.decode(trace("hello"), emptyList(), unigram, 3, emptyList()).map { it.word })
    }

    @Test fun tapsAreNotSwipes() {
        val d = SwipeDecoder(lex, geo)
        assertTrue(d.decode(SwipeTrace(intArrayOf(500, 503), intArrayOf(300, 301), intArrayOf(0, 30)), emptyList(), uniform).isEmpty())
    }

    @Test fun fitRecoversAGlobalOffset() {
        val words = listOf("the", "they", "hello", "world", "quiet", "help", "type", "word", "tire", "then")
        val samples = (0 until 60).map { KeptSwipe(trace(words[it % words.size], dx = 10.0, dy = 30.0, jitter = 4.0, seed = it.toLong()), words[it % words.size]) }
        val fit = SwipeFit.fit(geo, samples, SwipeParams(), fitKeys = false)
        assertEquals(60, fit.used)
        assertTrue(abs(fit.params.muY - 30.0 / 108) < 0.05, "muY ${fit.params.muY}")
        // a shift along the path is absorbed by the alignment; it shows in the touch-down offset instead
        assertTrue(abs(fit.params.muX + fit.params.startMuX - 10.0 / 108) < 0.05, "muX ${fit.params.muX} startMuX ${fit.params.startMuX}")
        assertTrue(fit.params.sX < 0.2, "sX ${fit.params.sX}")
    }

    @Test fun paramsRoundTrip() {
        val p = SwipeParams(); p.muY = 0.123; p.keyDx[3] = -0.05; p.trans = doubleArrayOf(0.1, 0.5, 0.3, 0.1); p.beam = 77
        val q = SwipeParams.parse(p.toText())
        assertEquals(p.toText(), q.toText())
    }

    @Test fun quickSelectFindsKth() {
        val r = Random(3); val a = DoubleArray(1000) { r.nextDouble() }; val s = a.sorted()
        for (k in listOf(0, 1, 499, 998, 999)) assertEquals(s[k], SwipeDecoder.quickSelect(a.copyOf(), a.size, k))
    }
}
