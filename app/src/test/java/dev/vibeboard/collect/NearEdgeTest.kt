// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.engine.HitEngine
import dev.vibeboard.engine.SpaceEdgeMode
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The near-edge log: counts of taps within 0.3 P of the space bar's printed top edge, and whether the character was deleted at once. */
class NearEdgeTest {
    private val p = TestKb.P
    private val week = 202647
    /** the printed edge is half a bar height above the bar's center: in P relative to the center */
    private val edgeDy = -0.5f * TestKb.ROW_H / p

    /** a press at [aboveP] pitches above (positive) or below (negative) the printed edge, [dxP] from the bar's center, that produced [key] */
    private fun nearTap(rig: Rig, key: Int, aboveP: Float, dxP: Float): Tap {
        rig.t += 150; rig.now = rig.t
        val tap = TestKb.tap(Keys.SPACE, rig.t, dxP, edgeDy - aboveP, pressed = key)
        rig.c.onTap(tap); rig.c.eventDone()
        return tap
    }
    private fun other(rig: Rig, code: Int = 'a'.code) { rig.tapKey(code) ; rig.c.eventDone() }
    private fun rows(rig: Rig) = rig.store.edge.entries.associate { (k, a) -> k to a.toList() }

    private inline fun withMode(m: SpaceEdgeMode, body: () -> Unit) { val before = HitEngine.spaceMode; HitEngine.setSpaceMode(m); try { body() } finally { HitEngine.setSpaceMode(before) } }

    @Test fun countsSideBucketsKeyAndModeAndNothingElse() = withMode(SpaceEdgeMode.BOLD) {
        val rig = Rig()
        nearTap(rig, 'b'.code, 0.12f, 1.0f)      // above the edge, in the b cell: side 0, 0.10-0.15 -> bucket 2, x = 6 P: third quarter of the bar (2.5..7.5 P)
        other(rig); other(rig)
        nearTap(rig, Keys.SPACE, -0.07f, -1.8f)  // on the bar, 0.07 below: side 1, bucket 1, x = 3.2 P: first quarter... (3.2-2.5)/1.25 = 0.56 -> bucket 0
        other(rig); other(rig)
        nearTap(rig, 'n'.code, 0.35f, 1.0f)      // too far from the edge
        nearTap(rig, Keys.SPACE, -0.31f, 0f)     // too far below
        nearTap(rig, 'm'.code, 0.1f, 3.2f)       // x beyond the bar's right end (8.2 P)
        nearTap(rig, Keys.COMMA, 0.1f, 0f)       // not Space or a letter
        other(rig); other(rig); rig.c.flush()
        val r = rows(rig); val pid = rig.store.profileId(TestKb.geometry)
        assertEquals(2, r.size, "$r")
        assertEquals(listOf(1L, 0L), r[EdgeKey(pid, rig.week, SpaceEdgeMode.BOLD.index, NearEdge.SIDE_LETTER, 2, 2, 'b'.code)])
        assertEquals(listOf(1L, 0L), r[EdgeKey(pid, rig.week, SpaceEdgeMode.BOLD.index, NearEdge.SIDE_BAR, 0, 1, Keys.SPACE)])
    }

    @Test fun theEdgeSettingActiveIsRecorded() {
        for (m in SpaceEdgeMode.entries) withMode(m) {
            val rig = Rig(); nearTap(rig, 'v'.code, 0.02f, 0.5f); other(rig); other(rig)
            assertEquals(m.index, rig.store.edge.keys.single().mode, "$m")
        }
    }

    @Test fun backspaceAmongTheNextTwoPressesMarksItDeleted() {
        val rig = Rig()
        nearTap(rig, 'b'.code, 0.1f, 1.0f); rig.backspace()                                   // next press: deleted
        nearTap(rig, 'b'.code, 0.1f, 1.0f); other(rig); rig.backspace()                       // second press: deleted
        nearTap(rig, 'b'.code, 0.1f, 1.0f); other(rig); other(rig); rig.backspace()           // third press: not
        other(rig); rig.c.flush()
        val a = rig.store.edge.values.single()
        assertEquals(listOf(3L, 2L), a.toList())
    }

    @Test fun twoObservationsInFlightAreBothResolvedByOneBackspace() {
        val rig = Rig()
        nearTap(rig, 'b'.code, 0.1f, 1.0f); nearTap(rig, 'n'.code, 0.2f, 1.2f); rig.backspace(); other(rig); other(rig)
        assertEquals(2, rig.store.edge.size); assertEquals(setOf(1L), rig.store.edge.values.map { it.last() }.toSet())
    }

    @Test fun whatIsStillWaitingWhenTheFieldEndsCountsAsNotDeleted() {
        val rig = Rig(); nearTap(rig, 'b'.code, 0.1f, 1.0f); rig.c.endField()
        assertEquals(listOf(1L, 0L), rig.store.edge.values.single().toList())
    }

    @Test fun nothingIsCountedInPasswordIncognitoOrWithTouchCollectionOff() {
        for (cls in FieldClass.values().filter { !it.collected }) {
            val rig = Rig(); rig.c.startField(cls)
            nearTap(rig, 'b'.code, 0.1f, 1.0f); other(rig); other(rig); rig.c.flush()
            assertTrue(rig.store.edge.isEmpty(), "$cls")
        }
        val rig = Rig(); rig.c.startField(FieldClass.NORMAL); rig.config.touch = false
        nearTap(rig, 'b'.code, 0.1f, 1.0f); other(rig); other(rig); rig.c.flush()
        assertTrue(rig.store.edge.isEmpty())
        // incognito switched on in the open field drops what was waiting, uncounted
        val r2 = Rig(); nearTap(r2, 'b'.code, 0.1f, 1.0f); r2.c.setSuspended(true); other(r2); r2.c.flush()
        assertTrue(r2.store.edge.isEmpty())
    }

    @Test fun theCountsRoundTripThroughTheExportMergeAndSnapshot() {
        val rig = Rig()
        nearTap(rig, 'b'.code, 0.1f, 1.0f); rig.backspace(); nearTap(rig, Keys.SPACE, -0.12f, 1.0f); other(rig); other(rig); rig.c.flush()
        val d = CollectData(rig.store, TimingLog { 20779L }, TuningLog { 20779L })
        val text = CollectCodec.toText(d)
        assertTrue(text.contains("\"near_edge\":{\"fields\":[\"profile\",\"week\",\"mode\",\"side\",\"x_bucket\",\"dist_bucket\",\"key\",\"n\",\"deleted\"]"))
        val back = CollectCodec.fromText(text, { 20779L })
        assertEquals(rows(rig), back.stats.edge.entries.associate { (k, a) -> k to a.toList() })
        assertEquals(text, CollectCodec.toText(back))
        val m = StatsStore(Random(1)); m.merge(rig.store); m.merge(rig.store)
        assertEquals(rows(rig).mapValues { (_, v) -> v.map { it * 2 } }, m.edge.entries.associate { (k, a) -> k to a.toList() })
        assertEquals(rows(rig), rig.store.snapshot().edge.entries.associate { (k, a) -> k to a.toList() })
    }

    @Test fun anOlderDocumentKeepsItsStatisticsWhenLoadedByTheNewSchema() {
        val s = StatsStore(Random(2))
        for (i in 0 until 30) s.addSpecialTap(TestKb.tap(Keys.SPACE, 1000L + i * 300L, 1.2f, -0.3f), week, true)
        s.addWord(Labeller.typed("hellobworld".mapIndexed { i, c -> TestKb.tap(c.code, 1000L + i * 200L) }, "hello world", true), week, true)
        val now = CollectCodec.toText(CollectData(s, TimingLog { 20779L }, TuningLog { 20779L }))
        assertEquals(49, CollectCodec.SCHEMA)
        // what schema 10 wrote: no near_edge element
        val old = now.replaceFirst("\"schema\":17", "\"schema\":10").replace(Regex("\"near_edge\":\\{[^}]*\\},?"), "")
        assertTrue(!old.contains("near_edge"))
        val back = CollectCodec.fromText(old, { 20779L })
        assertTrue(back.stats.edge.isEmpty())
        assertEquals(s.cells.size, back.stats.cells.size); assertEquals(s.sampleSpace.size, back.stats.sampleSpace.size); assertEquals(s.counters, back.stats.counters)
        assertEquals(now, CollectCodec.toText(back))
    }
}
