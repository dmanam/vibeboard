// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import dev.vibeboard.collect.TapTerms
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.engine.decode.KeyPrior
import dev.vibeboard.engine.decode.KeyPriorParams
import dev.vibeboard.engine.decode.RegionCheck
import dev.vibeboard.engine.decode.TapMode
import dev.vibeboard.engine.decode.TouchModel
import dev.vibeboard.shadow.ShadowTouch
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.keyboard.KeyDetector
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The modes of "Key targets" on the real keyboard (synthetic numbers only): the setting's migration, the regions of the single decision function on the
 * overlay's own pixel map (one connected piece per key, never thin, the map equal to the tap decision), the moving labels' places, and fields without a
 * prior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodService::class, ShadowLooper::class])
class KeyTargetModesTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val ks = KeyboardSwitcher.getInstance()

    init {
        ks.onCreateInputView(latinIME, true)
        ks.reloadMainKeyboard()
    }

    @BeforeTest fun reset() {
        ks.reloadMainKeyboard()
        ShadowInputMethodService.reset()
        VbCollect.data()!!.clear()
        HitEngine.reset(); HitEngine.enabled = true
        KeyPriors.resetForTest(); KeyViz.resetForTest(); KeyLabels.resetForTest()
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false) }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues())
        KeyPriors.setMode(TapMode.PROTECTED)
    }

    @AfterTest fun after() {
        KeyPriors.resetForTest(); KeyPriors.setMode(KeyPriors.DEFAULT_MODE); KeyPriors.mode = TapMode.PROTECTED; KeyPriors.oldRule = false
        KeyViz.resetForTest(); KeyLabels.resetForTest(); HitEngine.reset()
    }

    private val kb: Keyboard get() = ks.keyboard!!
    private fun geometry() = ShadowTouch.keyboardGeometry(VbTouch.geometryFor(kb)!!)

    private fun randomPrior(rnd: Random): KeyPrior {
        val flat = KeyPrior.flat(KeyPriorParams())
        val w = DoubleArray(KeyPrior.CODES.size)
        repeat(1 + rnd.nextInt(4)) { w[rnd.nextInt(KeyPrior.CODES.size)] += rnd.nextDouble() }
        if (rnd.nextInt(3) == 0) w[KeyPrior.CODES.indexOf(32)] += rnd.nextDouble()
        val s = w.sum(); val p = 0.6 + 0.39 * rnd.nextDouble()
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { i -> (1 - p) * flat.prob(KeyPrior.CODES[i]) + p * w[i] / s }, 1 - p, 1)
    }

    private fun peaked(code: Int): KeyPrior {
        val flat = KeyPrior.flat(KeyPriorParams())
        return KeyPrior(DoubleArray(KeyPrior.CODES.size) { i -> 0.05 * flat.prob(KeyPrior.CODES[i]) + if (KeyPrior.CODES[i] == code) 0.95 else 0.0 }, 0.05, 1)
    }

    private fun snapshot(prior: KeyPrior, offsets: OffsetTable? = null, sd: Double = 0.25): KeyPriors.Snapshot {
        val kg = geometry()
        return KeyPriors.Snapshot(KeyPriors.currentState(), VbTouch.geometryFor(kb)!!.profile.signature, prior,
            TouchModel.simple(kg, sd, tailWeight = 0.04, tailScale = 3.0), kg, offsets = offsets)
    }

    private fun randomTable(rnd: Random): OffsetTable {
        val g = VbTouch.geometryFor(kb)!!
        return OffsetTable(g.profile.signature, g.keyTable().map { k ->
            val letter = Character.isLetter(k.code)
            KeyOffset(k.code, if (letter) (rnd.nextFloat() - 0.5f) * 30f else 0f, if (letter) (rnd.nextFloat() - 0.5f) * 20f else 0f, 50)
        }, emptyList())
    }

    @Test fun theOldSwitchIsMigrated() {
        assertEquals(TapMode.BALANCED, KeyPriors.modeOf(null, null))            // a fresh install: Balanced (generation 1)
        assertEquals(TapMode.PROTECTED, KeyPriors.modeOf(null, true))           // the switch on: today's behavior
        assertEquals(TapMode.OFF, KeyPriors.modeOf(null, false))
        assertEquals(TapMode.FREE, KeyPriors.modeOf("free", false))             // the new setting wins
        assertEquals(TapMode.PROTECTED, KeyPriors.modeOf("nonsense", true))
        val p = latinIME.prefs()
        p.edit { remove(KeyPriors.MODE_PREF); putBoolean(KeyPriors.PREF, true) }
        assertEquals(TapMode.PROTECTED, KeyPriors.modeFrom(p))
        assertEquals("protected", p.getString(KeyPriors.MODE_PREF, null))       // written once ...
        assertFalse(p.contains(KeyPriors.PREF))                                 // ... and the old key removed
        p.edit { putString(KeyPriors.MODE_PREF, "free") }
        assertEquals(TapMode.FREE, KeyPriors.modeFrom(p))
        p.edit { putBoolean(KeyPriors.LABELS_FREE_PREF, true); putBoolean(KeyPriors.LABELS_PROTECTED_PREF, false) }   // stated: the defaults are on in both (generation 1); the result depended on what an earlier test left stored
        assertTrue(KeyPriors.labelsFrom(p, TapMode.FREE)); assertFalse(KeyPriors.labelsFrom(p, TapMode.PROTECTED)); assertFalse(KeyPriors.labelsFrom(p, TapMode.OFF))
        p.edit { remove(KeyPriors.MODE_PREF); remove(KeyPriors.LABELS_FREE_PREF); remove(KeyPriors.LABELS_PROTECTED_PREF) }
    }

    /** the exact pixel map of the tap decision (every pixel through the key detector, no sampling), as label indices */
    private fun exactMap(d: KeyDetector, w: Int, h: Int, index: Map<helium314.keyboard.keyboard.Key, Int>): IntArray {
        val g = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) { d.vbRefresh(); g[y * w + x] = d.detectHitKey(x, y)?.let { index[it] } ?: 0 }
        return g
    }

    @Test fun everyRegionIsOneConnectedPieceAndTheOverlayIsExact() {
        val rnd = Random(2611)
        val keys = KeyViz.keysOf(kb); val index = HashMap<helium314.keyboard.keyboard.Key, Int>(); keys.forEachIndexed { i, k -> index[k] = i + 1 }
        val w = kb.mOccupiedWidth; val h = kb.mOccupiedHeight
        var maps = 0; var tips = 0; var overlayDiffer = 0; var oldProblems = 0; var oldMaps = 0
        for (context in 0 until 12) {
            val mode = if (context % 2 == 0) TapMode.PROTECTED else TapMode.FREE
            KeyPriors.setMode(mode); KeyPriors.oldRule = false
            HitEngine.reset(); val table = if (context % 3 != 2) randomTable(rnd) else null
            if (table != null) HitEngine.install(table)
            val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
            val snap = snapshot(if (context == 0) peaked('e'.code) else randomPrior(rnd), table, sd = 0.18 + 0.15 * rnd.nextDouble())
            KeyPriors.publishForTest(snap)
            val g = exactMap(d, w, h, index)
            val res = RegionCheck.check(g, w, h, minWidth = 5, ignore = 0)
            if (res.problems.isNotEmpty()) {
                val m = Regex("at (\\d+),(\\d+)").find(res.problems[0])!!
                val px = m.groupValues[1].toInt(); val py = m.groupValues[2].toInt()
                fun ch(l: Int) = if (l == 0) '#' else VbTouch.mapKey(keys[l - 1].code).let { if (it in 32..126) it.toChar() else '?' }
                for (yy in py - 8..py + 8) println("DBG " + (px - 14..px + 14).joinToString("") { xx -> if (xx in 0 until w && yy in 0 until h) ch(g[yy * w + xx]).toString() else " " } +
                    "   " + (px - 14..px + 14).joinToString("") { xx -> if (xx in 0 until w && yy in 0 until h) (d.detectStockHitKey(xx, yy)?.let { VbTouch.mapKey(it.code).toChar() } ?: '#').toString() else " " })
                val f = snap.field(mode)
                println("DBG terms " + "qwertyuiopasdfghjklzxcvbnm ,.".map { c -> "%c%.2f".format(c, f.term(c.code)) }.joinToString(" ") + " sigma ${f.sigma}")
            }
            assertTrue(res.problems.isEmpty(), "$mode context $context: ${res.problems}")
            tips += res.tips; maps++
            // the overlay's map (sampled on blocks, refined where they disagree) is the exact map, pixel for pixel
            val ov = KeyViz.labels(kb, 0, 0, HitEngine.keyHitFor(kb), snap, w, h)
            for (y in 0 until h) for (x in 0 until w) if ((ov.keyAt(x, y)?.let { index[it] } ?: 0) != g[y * w + x]) overlayDiffer++
            // the rule before, on the same state: counted, not asserted (its slivers are what the single function removes)
            if (mode == TapMode.PROTECTED) {
                KeyPriors.oldRule = true
                oldProblems += RegionCheck.check(exactMap(d, w, h, index), w, h, minWidth = 5, ignore = 0).problems.size; oldMaps++
                KeyPriors.oldRule = false
            }
        }
        assertEquals(0, overlayDiffer, "overlay pixels different from the tap decision")
        println("KEYMODES regions: $maps exact maps (${w}x$h px) one piece per key with a 5x5 square; tips $tips; overlay 0 px different; " +
            "the old rule on the same Protected states: $oldProblems islands or thin pieces in $oldMaps maps")
    }

    @Test fun functionKeysNeverLoseAreaAndTheSpaceBarStays() {
        val rnd = Random(5)
        val w = kb.mOccupiedWidth; val h = kb.mOccupiedHeight
        val bar = kb.sortedKeys.filter { VbTouch.mapKey(it.code) == 32 }.maxByOrNull { it.width }!!
        for (mode in listOf(TapMode.PROTECTED, TapMode.FREE)) {
            KeyPriors.setMode(mode)
            repeat(6) { c ->
                KeyPriors.publishForTest(snapshot(if (c == 0) peaked('v'.code) else randomPrior(rnd), sd = 0.35))
                val d = KeyDetector().also { it.setKeyboard(kb, 0f, 0f) }
                var barPx = 0
                for (i in 0 until 20000) {
                    val x = rnd.nextInt(w); val y = rnd.nextInt(h)
                    d.vbRefresh()
                    val st = d.detectStockHitKey(x, y) ?: continue
                    val k = d.detectHitKey(x, y)
                    val sc = VbTouch.mapKey(st.code)
                    val cand = Character.isLetterOrDigit(sc) || sc == 32 || sc == ','.code || sc == '.'.code
                    if (!cand) assertEquals(st, k, "$mode: a function key lost a touch at ($x,$y)")
                    if (k != null && k !== st) { val kc = VbTouch.mapKey(k.code); assertTrue(Character.isLetterOrDigit(kc) || kc == 32 || kc == 44 || kc == 46, "$mode: ${k.code} gained") }
                    if (k === bar) barPx++
                }
                assertTrue(barPx > 0, "$mode: the space bar vanished")
                // the lower half of the bar is always the bar
                for (x in bar.x + 2 until bar.x + bar.width - 2 step 7) { d.vbRefresh(); assertEquals(bar, d.detectHitKey(x, bar.y + bar.height * 3 / 4)) }
            }
        }
    }

    @Test fun labelPlacesStayInsideTheirKeyAndClearOfTheHints() {
        val rnd = Random(9)
        val out = FloatArray(2)
        repeat(20000) {
            val w = 60f + rnd.nextFloat() * 120f; val h = 80f + rnd.nextFloat() * 80f
            val lw = w * (0.15f + 0.4f * rnd.nextFloat()); val lh = h * (0.2f + 0.3f * rnd.nextFloat())
            val hw = if (rnd.nextBoolean()) w * 0.3f else 0f; val hh = if (hw > 0) h * 0.3f else 0f
            val moved = KeyLabels.place((rnd.nextFloat() - 0.5f) * 3 * w, (rnd.nextFloat() - 0.5f) * 3 * h, w, h, lw, lh, hw, hh, 0f, 0f, out)
            val l = w / 2 + out[0] - lw / 2; val r = w / 2 + out[0] + lw / 2; val t = h / 2 + out[1] - lh / 2; val b = h / 2 + out[1] + lh / 2
            if (moved) {
                assertTrue(l >= 0 && r <= w && t >= 0 && b <= h, "outside its key: $l $r $t $b in $w x $h")
                // never more of the hint covered than at the printed place
                fun ov(ox: Float, oy: Float) = if (hw <= 0) 0f else maxOf(0f, w / 2 + ox + lw / 2 - maxOf(w / 2 + ox - lw / 2, w - hw)) * maxOf(0f, minOf(h / 2 + oy + lh / 2, hh) - (h / 2 + oy - lh / 2))
                assertTrue(ov(out[0], out[1]) <= ov(0f, 0f) + 0.6f, "over the hint")
            }
        }
        // on the real keyboard with a peaked prior: every moved label inside its own key, so no two overlap
        KeyPriors.setMode(TapMode.FREE)
        val snap = snapshot(peaked('g'.code), sd = 0.3)
        val c = KeyLabels.centroids(kb, snap.field(TapMode.FREE), 0, 0)
        val boxes = ArrayList<FloatArray>()
        for (k in kb.sortedKeys) {
            val o = c[VbTouch.mapKey(k.code)] ?: continue
            val lw = k.width * 0.35f; val lh = k.height * 0.35f
            if (!KeyLabels.place(o[0], o[1], k.width.toFloat(), k.height.toFloat(), lw, lh, k.width * 0.3f, k.height * 0.3f, 0f, 0f, out)) continue
            boxes.add(floatArrayOf(k.x + k.width / 2f + out[0] - lw / 2, k.y + k.height / 2f + out[1] - lh / 2, k.x + k.width / 2f + out[0] + lw / 2, k.y + k.height / 2f + out[1] + lh / 2))
        }
        assertTrue(boxes.size >= 4, "labels moved: ${boxes.size}")
        for (i in boxes.indices) for (j in i + 1 until boxes.size) {
            val a = boxes[i]; val b = boxes[j]
            assertFalse(a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3], "labels $i and $j overlap")
        }
        // the neighbors of the likely 'g' give way: f's region and label move left, h's right
        assertTrue(c['f'.code]!![0] < -1f && c['h'.code]!![0] > 1f, "f ${c['f'.code]!![0]} h ${c['h'.code]!![0]}")
        // without a context the labels stay (no offset beyond the staggered corners' rounding)
        val flat = KeyLabels.centroids(kb, snapshot(KeyPrior.flat(KeyPriorParams())).field(TapMode.FREE), 0, 0)
        for ((code, o) in flat) assertTrue(Math.abs(o[0]) < 3f && Math.abs(o[1]) < 5f, "flat prior moved ${code.toChar()} by ${o[0]},${o[1]}")
    }

    @Test fun labelsMoveOnlyWhereAPriorExists() {
        KeyPriors.setMode(TapMode.FREE); KeyLabels.setEnabled(true)
        assertTrue(KeyLabels.wanted(kb), "an ordinary field")
        VbCollect.startField(latinIME, EditorInfo().apply { inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }, Settings.getValues())
        assertFalse(KeyLabels.wanted(kb), "a password field: no prior, the labels go back")
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, true) }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues()); VbCollect.refreshConfig(latinIME)
        KeyPriors.setMode(TapMode.FREE); KeyLabels.setEnabled(true)   // (refreshConfig read the absent preferences)
        assertTrue(KeyLabels.wanted(kb), "a private field: the machinery runs, nothing is kept")
        latinIME.prefs().edit { putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false) }
        VbCollect.startField(latinIME, EditorInfo(), Settings.getValues()); VbCollect.refreshConfig(latinIME)
        KeyPriors.setMode(TapMode.OFF)
        assertFalse(KeyLabels.wanted(kb), "key targets off")
        KeyLabels.setEnabled(false)
        assertFalse(KeyLabels.wanted(kb))
    }

    @Test fun tapTermBinsAndTheDefaultRow() {
        assertEquals(0, TapTerms.sector(1.0, 0.0)); assertEquals(2, TapTerms.sector(0.0, -1.0)); assertEquals(4, TapTerms.sector(-1.0, 0.0)); assertEquals(6, TapTerms.sector(0.0, 1.0))
        assertEquals(1, TapTerms.sector(1.0, -1.0)); assertEquals(7, TapTerms.sector(1.0, 1.0))
        assertEquals(listOf(0, 1, 2, 3), listOf(0.2, 1.0, 2.0, 4.0).map { TapTerms.distBin(it) })
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(50L, 150L, 250L, 400L, 900L).map { TapTerms.dtBin(it) })
        assertEquals(TapTerms.FIELDS.size, TapTerms.NONE.v.size)
        assertNull(null)
    }
}
