// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A kill at any moment of a save (the system ends a keyboard's process without a call): the file on disk is the old one or the new one, never a cut-off one, and a
 * file that is cut off anyway (a full disk, a failing flash) is never replaced by an empty store. See [SaveHub] for the schedule that bounds what a kill loses.
 */
class SaveKillTest {
    private val dir = Files.createTempDirectory("savekill").toFile()
    private val file = File(dir, "vibeboard/collect.bin")
    private val cipher = FakeCipher()
    @AfterTest fun cleanUp() { SecureStore.onSavePhase = null; dir.deleteRecursively() }

    private val week = 202647
    private fun newData() = CollectData(StatsStore(java.util.Random(1)), TimingLog { 20779L }, TuningLog { 20779L })
    private fun store(d: CollectData = newData(), f: File = file) = SecureStore(f, cipher, d, { 20779L }, { 1_000_000L }, { true })
    private fun taps(d: CollectData) = d.stats.counter(week, "chars_typed")
    private fun copyOf(from: File, to: File) { to.deleteRecursively(); from.copyRecursively(to) }

    /** the directory as a kill would leave it at each phase of a save: the old file complete, a temporary file half written or complete */
    @Test fun aKillAtEveryPhaseOfASaveLeavesTheOldFileWhole() {
        val d = newData(); repeat(30) { d.stats.count(week, "chars_typed") }
        val s = store(d); s.load(); assertTrue(s.save(force = true))
        val old = file.readBytes()
        repeat(20) { d.stats.count(week, "chars_typed") }
        val snaps = LinkedHashMap<String, File>()
        SecureStore.onSavePhase = { _, phase -> snaps[phase] = File(dir.path + "-" + phase).also { copyOf(dir, it) } }
        assertTrue(s.save(force = true))
        SecureStore.onSavePhase = null
        assertEquals(setOf("tmp_open", "tmp_half", "tmp_full"), snaps.keys)
        for ((phase, snap) in snaps) {
            val f = File(snap, "vibeboard/collect.bin")
            assertContentEquals(old, f.readBytes(), "the real file at $phase")
            val d2 = newData(); val s2 = store(d2, f)
            assertEquals(SecureStore.State.READY, s2.load(), phase)
            assertEquals(30L, taps(d2), "what the old file held, at $phase")
            assertFalse(File(f.path + ".tmp").exists(), "the leftover temporary file is removed at load ($phase)")
            assertTrue(s2.save(force = true))
            snap.deleteRecursively()
        }
        // the complete save is the new file
        val d3 = newData(); store(d3).load(); assertEquals(50L, taps(d3))
    }

    @Test fun aCutOffFileIsNeverReplacedByAnEmptyStore() {
        val d = newData(); repeat(30) { d.stats.count(week, "chars_typed") }
        val s = store(d); s.load(); s.save(force = true)
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size / 2))                  // cut off (not what a rename can do, but a disk can)
        val d2 = newData(); val s2 = store(d2)
        assertEquals(SecureStore.State.UNREADABLE, s2.load())
        d2.stats.count(week, "chars_typed")
        assertFalse(s2.save(force = true))                             // nothing is written over it
        assertEquals(whole.size / 2, file.readBytes().size)
    }

    @Test fun anAtomicWriteSurvivesAKilledWrite() {
        val f = File(dir, "plain.txt")
        AtomicFiles.writeText(f, "old\n")
        File(f.path + ".tmp").writeText("ne")                          // a write killed half way: the temporary file is cut off
        assertEquals("old\n", f.readText())
        AtomicFiles.writeText(f, "new\n")
        assertEquals("new\n", f.readText()); assertFalse(File(f.path + ".tmp").exists())
        AtomicFiles.appendLine(f, "more")
        assertEquals("new\nmore\n", f.readText())
        f.writeText("no newline"); AtomicFiles.appendLine(f, "x")      // an older cut-off append: completed, not glued together
        assertEquals("no newline\nx\n", f.readText())
    }

    @Test fun theCorrectionLogsCountersSurviveAKilledWrite() {
        val f = File(dir, "vibeboard/corrlog.bin")
        val log = CorrLogStore(f, cipher)
        repeat(7) { log.countUntouched() }; log.flushCounts()
        val counts = File(dir, "vibeboard/corrlog.count")
        File(counts.path + ".tmp").writeText("")                       // the next write, killed before the rename
        assertEquals(7L, CorrLogStore(f, cipher).readAll().untouched)
        repeat(3) { log.countUntouched() }; log.flushCounts()
        assertEquals(10L, CorrLogStore(f, cipher).readAll().untouched)
    }
}
