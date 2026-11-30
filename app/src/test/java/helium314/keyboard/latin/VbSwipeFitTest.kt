// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import androidx.core.content.edit
import dev.vibeboard.collect.CollectCodec
import dev.vibeboard.collect.StatsStore
import dev.vibeboard.collect.TestKb
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.engine.swipe.SwipeSums
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.shadow.ShadowTouch
import dev.vibeboard.swipe.SwipeLog
import dev.vibeboard.swipe.SwipeTyping
import dev.vibeboard.typing.VbTypingSettings
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The personal swipe statistics through the real input path: kept swipes are reduced to the 25 sums and stored at once (schema 42: no batch of
 * ten); each swiped word also leaves its row of numbers (touch.swipe_log); deleted swipes add no sums; nothing in password or incognito fields; erase clears them and the fit; the export
 * carries them (schema 13) and a schema 12 document still loads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowLocaleManagerCompat::class,
    ShadowInputMethodManager2::class,
    ShadowInputMethodService::class,
    VbShadowKeyboardSwitcher::class,
    VbShadowHandler::class,
    VbShadowFacilitator::class,
    ShadowBinaryDictionaryUtils::class,
])
class VbSwipeFitTest : VbInputHarness() {
    private val words = listOf("hello", "world", "money", "quiet", "went", "the", "paris", "help", "want", "jumps", "brown", "friend")
    private val lexicon = Lexicon(words.toTypedArray(), LongArray(words.size) { 1000L + 100L * it })
    private val geo = ShadowTouch.keyboardGeometry(TestKb.geometry)
    private val rnd = java.util.Random(11)
    private val stats: StatsStore get() = VbCollect.data()!!.stats

    @BeforeTest fun swipeOn() {
        latinIME.prefs().edit { putBoolean(VbTypingSettings.PREF_SWIPE_TYPING, true) }
        DecoderShadow.reset(); DecoderShadow.inlineForTest = true; DecoderShadow.setAppForTest(null)
        DecoderShadow.installLexiconForTest(lexicon)
        SwipeTyping.reset(); SwipeTyping.forgetPersonal(); SwipeTyping.inlineForTest = true
        SwipeTyping.geometryForTest = geo; SwipeTyping.keyGeometryForTest = TestKb.geometry
        VbCollect.data()?.clear()
        setText("")
    }

    @AfterTest fun swipeOff() {
        SwipeTyping.geometryForTest = null; SwipeTyping.keyGeometryForTest = null; SwipeTyping.inlineForTest = false
        SwipeTyping.reset(); SwipeTyping.forgetPersonal()
        DecoderShadow.inlineForTest = false; DecoderShadow.reset()
    }

    private fun trace(word: String, dyP: Double = 0.0): InputPointers {
        val ks = SwipeKeys.pathKeys(word)!!
        val p = InputPointers(256); var t = 0
        fun add(x: Double, y: Double) { p.addPointer(Math.round(x + 4 * rnd.nextGaussian()).toInt(), Math.round(y + dyP * geo.pitch + 4 * rnd.nextGaussian()).toInt(), 0, t); t += 8 }
        for (i in 0 until ks.size - 1) {
            val a = geo.byCode['a'.code + ks[i]]!!; val b = geo.byCode['a'.code + ks[i + 1]]!!
            val steps = maxOf(2, (Math.hypot(b.cx - a.cx, b.cy - a.cy) / 12).toInt())
            for (s in 0 until steps) { val f = s.toDouble() / steps; add(a.cx + f * (b.cx - a.cx), a.cy + f * (b.cy - a.cy)) }
        }
        val e = geo.byCode['a'.code + ks.last()]!!
        add(e.cx, e.cy)
        return p
    }

    private fun swipe(word: String, dyP: Double = 0.0) {
        latinIME.onStartBatchInput(); handleMessages()
        latinIME.onEndBatchInput(trace(word, dyP)); handleMessages()
    }

    /** [n] swipes, each kept (a swipe teaches once two more words were committed: the last one after the two typed words) */
    private fun keptSwipes(n: Int, dyP: Double = 0.0) {
        repeat(n) { swipe(words[it % words.size], dyP) }
        type("x y ")
    }

    private fun storedSwipes() = stats.swipeSumsTotal()?.get(SwipeSums.N)?.toInt() ?: 0

    @Test fun eachKeptSwipeIsStoredOnceTwoMoreWordsCame() {
        keptSwipes(9)
        assertEquals(9, storedSwipes())
        assertEquals(0, VbCollect.swipeBatchSizeForTest())
        assertEquals(9, stats.swipeLog.size)
        assertTrue(stats.swipeLog.all { it.size == SwipeLog.FIELDS.size && it[SwipeLog.ix("outcome")] == SwipeLog.OUT_KEPT })
        swipe("hello"); type("x ")                                        // the tenth: one word is not enough
        assertEquals(9, storedSwipes())
        type("y ")
        assertEquals(10, storedSwipes())
        assertEquals(0, VbCollect.swipeBatchSizeForTest())
        assertEquals(1, stats.swipeSums.size)
    }

    @Test fun aDeletedSwipeContributesNothing() {
        repeat(9) { swipe(words[it]) }
        swipe("world"); backspace()                                       // the ninth is kept by this swipe; this one is deleted
        assertEquals(0, VbCollect.swipeBatchSizeForTest())
        swipe("money"); type("x y ")
        assertEquals(10, storedSwipes())                                  // nine and "money"; nothing for the deleted one
    }

    @Test fun aStripPickCountsForThePickedWord() {
        swipe("hello")
        val s = strip
        assertTrue(s.size >= 2, "$s")
        pick(s[1])
        type("x "); assertEquals(0, storedSwipes())                       // the picked word's own commit is no later word
        type("y "); assertEquals(1, storedSwipes())
        assertEquals(SwipeLog.OUT_REPLACED, stats.swipeLog.single()[SwipeLog.ix("outcome")])
    }

    @Test fun aSwipeFixedByHandBeforeTwoMoreWordsDoesNotTeachTheWrongWord() {
        swipe("hello")
        type("x "); repeat(2) { backspace() }                             // back to "hello "
        repeat(6) { backspace() }                                         // and the word itself goes
        type("paris "); type("x y ")
        assertEquals(0, storedSwipes())                                   // "paris" is no word the search found for the trace of "hello"
        assertEquals(SwipeLog.OUT_FIXED, stats.swipeLog.single()[SwipeLog.ix("outcome")])
    }

    @Test fun theLastSwipeOfAFieldIsKeptWhenTheFieldEnds() {
        swipe("hello"); swipe("world")
        assertEquals(0, storedSwipes())
        SwipeTyping.fieldEnded()                                          // what VbCollect.fieldEnded calls before the collection's own field end
        assertEquals(2, storedSwipes())
    }

    @Test fun aSwipeWaitingWhenIncognitoIsSwitchedOnTeachesNothing() {
        swipe("hello")
        dev.vibeboard.collect.Keep.setPrivate(true)
        SwipeTyping.fieldEnded()
        dev.vibeboard.collect.Keep.setPrivate(false)
        assertEquals(0, storedSwipes())
        assertEquals(0, stats.swipeLog.size)
    }

    @Test fun rowsOfSchema42AreReadWithTheNewColumnsEmpty() {
        val old = IntArray(SwipeLog.FIELDS.size - SwipeLog.TAIL.size) { it }
        val r = assertNotNull(SwipeLog.padded(old))
        assertEquals(SwipeLog.FIELDS.size, r.size)
        assertEquals(old.toList(), r.toList().take(old.size))
        assertTrue(r.drop(old.size).all { it == SwipeLog.NONE })
        assertNull(SwipeLog.padded(IntArray(3)))
    }

    @Test fun nothingInPasswordOrIncognitoFields() {
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        keptSwipes(12)
        assertEquals(0, VbCollect.swipeBatchSizeForTest() + storedSwipes())
        assertEquals(0, stats.swipeLog.size)
        setInputType(InputType.TYPE_CLASS_TEXT)
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, true) }
        setText("")
        keptSwipes(12)
        assertEquals(0, VbCollect.swipeBatchSizeForTest() + storedSwipes())
        assertEquals(0, stats.swipeLog.size)
    }

    @Test fun decodeTimingOnlyWhereDataIsCollected() {
        fun timed() = VbCollect.data()!!.timing.stages[SwipeTyping.T_DECODE]?.count ?: 0L
        swipe("hello")
        assertEquals(1L, timed())
        val decodes = SwipeTyping.decodesForTest
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, true) }
        setText("")
        swipe("world"); swipe("money")
        assertEquals(decodes + 2, SwipeTyping.decodesForTest)            // still decoded and committed
        assertEquals(1L, timed())                                        // but not timed
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false) }
        setText("")
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        swipe("quiet")
        assertEquals(1L, timed())
        setInputType(InputType.TYPE_CLASS_TEXT)
        setText("")
        swipe("hello")
        assertEquals(2L, timed())
    }

    @Test fun theFitFollowsTheStoredSumsAndEraseForgetsBoth() {
        keptSwipes(30, dyP = 0.35)
        assertEquals(30, storedSwipes())
        SwipeTyping.refit(stats.swipeSumsTotal())
        assertEquals(30, SwipeTyping.personalSwipes)
        val p = assertNotNull(SwipeTyping.personal)
        assertTrue(p.muY > 0.2, "muY ${p.muY}")                          // pulled from 0.13 toward the swiper's 0.35, by 30 / 50
        swipe("hello")                                                     // the next swipe decodes with it
        assertEquals("hello ", text.takeLast(6))
        VbCollect.erase()                                                  // the fit goes at once; the rows go with the store (below)
        assertNull(SwipeTyping.personal)
        assertEquals(0, SwipeTyping.personalSwipes)
        stats.clear()                                                      // what the store's erase does to the statistics
        assertNull(stats.swipeSumsTotal())
        assertTrue(stats.isEmpty())
    }

    @Test fun belowTenStoredSwipesTheDefaultsStay() {
        val s = DoubleArray(SwipeSums.SIZE); s[SwipeSums.N] = 9.0; s[SwipeSums.W] = 50.0
        SwipeTyping.refit(s)
        assertNull(SwipeTyping.personal)
        assertEquals(0, SwipeTyping.personalSwipes)
    }

    @Test fun theExportCarriesTheSumsAndASchema12DocumentStillLoads() {
        keptSwipes(10)
        val data = VbCollect.data()!!
        val doc = java.io.StringWriter().also { CollectCodec.write(data, emptyMap(), it) }.toString()
        assertTrue("\"swipe_fit\"" in doc && "\"schema\":${CollectCodec.SCHEMA}" in doc.replace(" ", ""))
        val back = CollectCodec.fromText(doc) { 0L }
        assertEquals(10, back.stats.swipeSumsTotal()!![SwipeSums.N].toInt())
        assertTrue("\"swipe_log\"" in doc)
        assertEquals(stats.swipeLog.map { it.toList() }, back.stats.swipeLog.map { it.toList() })
        assertEquals(10, back.stats.swipeLog.size)
        // the document of the previous schema: no swipe_fit section; everything else loads as before
        val old = doc.replace(Regex("\"schema\"\\s*:\\s*${CollectCodec.SCHEMA}"), "\"schema\":12").replace(Regex(",\"swipe_fit\":\\{\"fields\":\\[[^]]*],\"rows\":\\[.*?]]}"), "")
        assertFalse("swipe_fit" in old)
        val prev = CollectCodec.fromText(old) { 0L }
        assertNull(prev.stats.swipeSumsTotal())
        assertEquals(back.stats.counters, prev.stats.counters)
    }
}
