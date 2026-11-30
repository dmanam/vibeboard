// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import dev.vibeboard.engine.OffsetBuilder
import dev.vibeboard.engine.feed
import dev.vibeboard.engine.testGeometry
import dev.vibeboard.typing.LearnedCapitals
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The backup copy (restore path) and the passphrase backup file. */
class BackupTransportTest {
    private val week = 202647
    private val day = { 20779L }
    private var clock = 1_000_000L

    /** one phone: its own files, store, keys and instance id */
    private inner class Phone(name: String) {
        val root = createTempDirectory("vbphone-$name").toFile()
        val cipher = FakeCipher()
        var unlocked = true
        var backupOn = true
        val data = CollectData(StatsStore(java.util.Random(1)), TimingLog(day), TuningLog(day))
        val store = SecureStore(File(root, "files/vibeboard/collect.bin"), cipher, data, day, { clock }, { unlocked })
        val caps = LearnedCapitals.CapsModel()
        val capsStore = SecureStore(File(root, "files/vibeboard/caps.bin"), cipher, caps, { clock }, { unlocked })
        val imported = mutableListOf<BackupTransport.Part>()
        val dir = File(root, "files/vb_backup")
        val transport = BackupTransport(dir, File(root, "nobackup/vb_backup_id"), { backupOn }, { clock }, { imported.add(it) })
        fun fill(taps: Int, seed: Long) { val g = SyntheticTyper(seed); while (g.totalTaps < taps) g.typeWord(data.stats, week) }
        fun letters() = data.stats.cells.values.sumOf { it.n }
        /** what the keyboard does when the stores have been read */
        fun start() { store.load(); capsStore.load(); transport.afterLoad(BackupTransport.Part.STATS, store); transport.afterLoad(BackupTransport.Part.CAPS, capsStore) }
        fun save() {
            store.save(force = true, minIntervalMs = 0); transport.afterSave(BackupTransport.Part.STATS, store)
            capsStore.save(force = true, minIntervalMs = 0); transport.afterSave(BackupTransport.Part.CAPS, capsStore)
        }
        fun copyOf(p: BackupTransport.Part) = File(dir, p.fileName)
        fun copies() = dir.list()?.size ?: 0
    }

    /** the framework puts the backed-up files of [from] back on [to] (a fresh install: no instance id here) */
    private fun restore(from: Phone, to: Phone) {
        to.dir.mkdirs()
        for (p in BackupTransport.Part.values()) if (from.copyOf(p).exists()) from.copyOf(p).copyTo(to.copyOf(p), overwrite = true)
    }

    private fun learnCapital(m: LearnedCapitals.CapsModel, word: String, form: String, times: Int = 4) { repeat(times) { m.observe(word, form, createIfMissing = true) } }

    @Test fun savingWritesACopyWithoutSamplesAndLogs() {
        val a = Phone("a"); a.fill(2000, 1); a.data.timing.record("suggest", 3f, 1); learnCapital(a.caps, "nasa", "NASA")
        a.store.load(); a.capsStore.load(); a.save()
        assertTrue(a.copyOf(BackupTransport.Part.STATS).exists()); assertTrue(a.copyOf(BackupTransport.Part.CAPS).exists())
        val t = CollectCodec.fromGzip(a.store.transportBytes()!!, day)
        assertTrue(t.stats.cells.isNotEmpty()); assertEquals(a.letters(), t.stats.cells.values.sumOf { it.n })
        assertTrue(t.stats.sample.isEmpty() && t.stats.sampleSpace.isEmpty() && t.stats.sampleSeen == 0L && t.stats.sampleSpaceSeen == 0L)
        assertEquals(0, t.timing.ring.size()); assertEquals(0, t.tuning.ring.size())
        assertTrue(a.data.timing.ring.size() > 0)
        // the copy is a plain file, not the encrypted store
        assertFalse(String(a.copyOf(BackupTransport.Part.CAPS).readBytes(), Charsets.ISO_8859_1).startsWith("VBC"))
    }

    @Test fun switchOffRemovesTheCopyAndWritesNone() {
        val a = Phone("a"); a.fill(500, 1); a.store.load(); a.capsStore.load(); a.save()
        assertTrue(a.copyOf(BackupTransport.Part.STATS).exists())
        a.backupOn = false
        a.transport.sync(BackupTransport.Part.STATS, a.store); a.transport.sync(BackupTransport.Part.CAPS, a.capsStore)
        assertEquals(0, a.copies())
        a.fill(500, 2); clock += BackupTransport.MIN_INTERVAL_MS * 2; a.save()
        assertEquals(0, a.copies())
        // a copy that is still there when the stores are read with the switch off is removed too
        a.backupOn = true; a.save(); assertTrue(a.copyOf(BackupTransport.Part.STATS).exists())
        a.backupOn = false; a.start()
        assertEquals(0, a.copies())
    }

    @Test fun switchOnWritesTheCopyAtOnceButOnlyOnceTheStoreWasRead() {
        val a = Phone("a"); a.backupOn = false; a.fill(500, 1)
        a.backupOn = true
        a.transport.sync(BackupTransport.Part.STATS, a.store) // not read yet: a copy of the memory alone would lack what is on disk
        assertFalse(a.copyOf(BackupTransport.Part.STATS).exists())
        a.store.load(); a.transport.sync(BackupTransport.Part.STATS, a.store)
        assertTrue(a.copyOf(BackupTransport.Part.STATS).exists())
    }

    @Test fun theCopyIsRefreshedAtMostOncePerHour() {
        val a = Phone("a"); a.fill(500, 1); a.store.load(); a.capsStore.load(); a.save()
        val first = a.copyOf(BackupTransport.Part.STATS).readBytes()
        a.fill(500, 2); clock += 60_000; a.save()
        assertContentEquals(first, a.copyOf(BackupTransport.Part.STATS).readBytes())
        clock += BackupTransport.MIN_INTERVAL_MS; a.fill(500, 3); a.save()
        assertFalse(first.contentEquals(a.copyOf(BackupTransport.Part.STATS).readBytes()))
    }

    @Test fun restoredCopyIsMergedUnderTheNewKeyAndDeleted() {
        val a = Phone("a"); a.fill(2000, 1); learnCapital(a.caps, "nasa", "NASA"); a.store.load(); a.capsStore.load(); a.save()
        val fromA = a.letters()
        // the old phone's own start does not import its own copy
        a.start(); assertEquals(fromA, a.letters()); assertTrue(a.copyOf(BackupTransport.Part.STATS).exists()); assertTrue(a.imported.isEmpty())

        val b = Phone("b") // another phone: other Keystore, other instance id
        b.fill(300, 7); learnCapital(b.caps, "iphone", "iPhone", 2)
        val localOnly = b.letters()
        restore(a, b)
        b.start()
        assertEquals(fromA + localOnly, b.letters())
        assertEquals("NASA", b.caps.learnedForm("nasa")); assertEquals(null, b.caps.learnedForm("iphone")) // 2 uses: not learned yet, but kept
        assertEquals(setOf(BackupTransport.Part.STATS, BackupTransport.Part.CAPS), b.imported.toSet())
        assertEquals(0, b.copies())
        // it was saved under this phone's key: a new process reads it back
        val d2 = CollectData(StatsStore(java.util.Random(1)), TimingLog(day), TuningLog(day))
        val s2 = SecureStore(File(b.root, "files/vibeboard/collect.bin"), b.cipher, d2, day, { clock }, { true })
        assertEquals(SecureStore.State.READY, s2.load()); assertEquals(fromA + localOnly, d2.stats.cells.values.sumOf { it.n })
        // after the import this phone writes its own copy, which is not imported again
        b.save(); assertEquals(2, b.copies()); b.start(); assertEquals(fromA + localOnly, b.letters())
    }

    @Test fun restoredCopyIsImportedEvenWithTheSwitchOffAndLocalDataIsKept() {
        val a = Phone("a"); a.fill(1000, 1); a.store.load(); a.capsStore.load(); a.save()
        val b = Phone("b"); b.backupOn = false; b.fill(400, 9); val localOnly = b.letters()
        restore(a, b); b.start()
        assertEquals(a.letters() + localOnly, b.letters())
        assertEquals(0, b.copies())
    }

    @Test fun waitsWhileTheStoreCannotBeReadAndThenImportsOnce() {
        val a = Phone("a"); a.fill(1000, 1); a.store.load(); a.capsStore.load(); a.save()
        val b = Phone("b"); b.unlocked = false
        restore(a, b); b.start()
        assertEquals(0.0, b.letters()); assertTrue(b.copyOf(BackupTransport.Part.STATS).exists())
        b.unlocked = true; b.start()
        assertEquals(a.letters(), b.letters()); assertFalse(b.copyOf(BackupTransport.Part.STATS).exists())
        b.start(); assertEquals(a.letters(), b.letters())
    }

    @Test fun restoreOntoAnotherProfileKeepsTheDataUnderItsOwnProfile() {
        val old = testGeometry("sigA")
        val a = Phone("a"); feed(a.data.stats, old, 'q'.code, 12f, 0f, 200)
        a.data.stats.addSwipeSums(0, week, DoubleArray(25) { it + 1.0 }) // personal swipe sums: in key pitches, the same on every screen
        a.store.load(); a.capsStore.load(); a.save()
        // the new phone has a bigger screen: every key sits somewhere else
        val centres = HashMap<Int, FloatArray>()
        for (code in old.keyCodes()) centres[code] = floatArrayOf(old.centreX(code) * 1.5f, old.centreY(code) * 1.5f, TestKb.P * 1.5f, TestKb.ROW_H * 1.5f)
        val big = KeyGeometry(Profile.of(false, 1620, 840, TestKb.P * 1.5f, TestKb.ROW_H * 1.5f, "qwerty", signature = "sigB"), centres)
        val b = Phone("b"); feed(b.data.stats, big, 'q'.code, -5f, 0f, 20)
        restore(a, b); b.start()
        assertEquals(listOf("sigB", "sigA"), b.data.stats.profiles.map { it.signature })
        assertEquals(220.0, b.letters())
        // the swipe sums do not depend on the key geometry: they count on the new screen at once
        assertEquals(25.0, b.data.stats.swipeSumsTotal()!![24]); assertEquals(1.0, b.data.stats.swipeSumsTotal()!![0])
        // the hit regions of the new screen use only the taps made on it; the restored ones are kept and count again wherever keys sit the same
        val onNew = OffsetBuilder.build(b.data.stats, big).offsets.first { it.code == 'q'.code }
        assertTrue(onNew.n in 15..20, "new screen: ${onNew.n}")
        val onOld = OffsetBuilder.build(b.data.stats, old).offsets.first { it.code == 'q'.code }
        assertTrue(onOld.n in 150..200, "old geometry: ${onOld.n}")
    }

    @Test fun damagedOrForeignFilesAreIgnoredAndRemoved() {
        val b = Phone("b"); b.fill(300, 7); b.store.load(); b.capsStore.load(); val before = b.letters()
        b.dir.mkdirs()
        val f = b.copyOf(BackupTransport.Part.STATS)
        val a = Phone("a"); a.fill(500, 1); a.store.load(); a.capsStore.load(); a.save()
        val good = a.copyOf(BackupTransport.Part.STATS).readBytes()
        val flipped = good.clone().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 0x55).toByte() }
        // a well-formed copy of another install whose payload is not a statistics document
        val other = Phone("c"); other.transport.write(BackupTransport.Part.STATS, "not a document".toByteArray())
        val wrongPayload = other.copyOf(BackupTransport.Part.STATS).readBytes()
        for (bytes in listOf(ByteArray(5000) { it.toByte() }, good.copyOf(good.size / 2), flipped, wrongPayload, ByteArray(0))) {
            f.writeBytes(bytes)
            b.transport.afterLoad(BackupTransport.Part.STATS, b.store)
            assertFalse(f.exists(), "damaged copy removed"); assertEquals(before, b.letters())
        }
        b.save() // and the phone still works normally
        assertTrue(b.copyOf(BackupTransport.Part.STATS).exists())
    }

    // ---- passphrase file

    private val pass = "correct horse battery".toCharArray()
    private fun parts(a: Phone) = mapOf(BackupTransport.Part.STATS to a.store.transportBytes()!!, BackupTransport.Part.CAPS to a.capsStore.transportBytes()!!)

    @Test fun backupFileRoundTripAndMerge() {
        val a = Phone("a"); a.fill(1500, 1); learnCapital(a.caps, "nasa", "NASA"); a.store.load(); a.capsStore.load()
        val file = BackupFile.encode(pass, parts(a), iterations = 1000)
        assertFalse(String(file, Charsets.ISO_8859_1).contains("NASA")); assertEquals("VBP", String(file, 0, 3, Charsets.ISO_8859_1))
        val d = BackupFile.decode(pass, file)
        assertIs<BackupFile.Decoded.Ok>(d)
        val b = Phone("b"); b.fill(200, 5); b.store.load(); b.capsStore.load(); val local = b.letters()
        assertEquals(SecureStore.ImportResult.IMPORTED, b.store.importOlder(d.parts[BackupTransport.Part.STATS]!!))
        assertEquals(SecureStore.ImportResult.IMPORTED, b.capsStore.importOlder(d.parts[BackupTransport.Part.CAPS]!!))
        assertEquals(a.letters() + local, b.letters()); assertEquals("NASA", b.caps.learnedForm("nasa"))
        // each file is different (fresh salt and IV)
        assertFalse(file.contentEquals(BackupFile.encode(pass, parts(a), iterations = 1000)))
    }

    @Test fun wrongPassphraseAndDamagedFileChangeNothing() {
        val a = Phone("a"); a.fill(500, 1); a.store.load(); a.capsStore.load()
        val file = BackupFile.encode(pass, parts(a), iterations = 1000)
        assertIs<BackupFile.Decoded.WrongPassphraseOrDamaged>(BackupFile.decode("wrong passphrase".toCharArray(), file))
        assertIs<BackupFile.Decoded.WrongPassphraseOrDamaged>(BackupFile.decode(pass, file.clone().also { it[file.size - 20] = (it[file.size - 20].toInt() xor 1).toByte() }))
        assertIs<BackupFile.Decoded.WrongPassphraseOrDamaged>(BackupFile.decode(pass, file.clone().also { it[10] = (it[10].toInt() xor 1).toByte() })) // the salt is authenticated
        assertIs<BackupFile.Decoded.Damaged>(BackupFile.decode(pass, file.copyOf(20)))
        assertIs<BackupFile.Decoded.Damaged>(BackupFile.decode(pass, ByteArray(200) { 3 }))
        assertIs<BackupFile.Decoded.Damaged>(BackupFile.decode(pass, ByteArray(0)))
        // an absurd iteration count in the header is refused before any work is done
        assertIs<BackupFile.Decoded.Damaged>(BackupFile.decode(pass, file.clone().also { it[4] = 0x7f }))
    }

    @Test fun importOfInvalidBytesLeavesTheStoreUntouched() {
        val b = Phone("b"); b.fill(200, 5); b.store.load(); val local = b.letters()
        assertEquals(SecureStore.ImportResult.INVALID, b.store.importOlder(ByteArray(100) { 1 }))
        assertEquals(local, b.letters())
        val c = Phone("c")
        assertEquals(SecureStore.ImportResult.NOT_READY, c.store.importOlder(ByteArray(1)))
    }

    // ---- the one backup (2026-11-29): the zip carries every learned part, whatever the Android-backup switch says; an older passphrase file is still restorable

    private fun allParts(a: Phone): Map<BackupTransport.Part, ByteArray> {
        val m = LinkedHashMap<BackupTransport.Part, ByteArray>()
        m[BackupTransport.Part.STATS] = a.store.transportBytes()!!; m[BackupTransport.Part.CAPS] = a.capsStore.transportBytes()!!
        for (p in listOf(BackupTransport.Part.PERSONAL, BackupTransport.Part.CORRECTIONS, BackupTransport.Part.LEARNER)) m[p] = "synthetic ${p.name}".toByteArray()
        return m
    }

    @Test fun theZipCarriesEveryLearnedPartEvenWithTheAndroidBackupSwitchOff() {
        val a = Phone("a"); a.backupOn = false; a.fill(1200, 1); learnCapital(a.caps, "nasa", "NASA"); a.store.load(); a.capsStore.load()
        val entries = assertNotNull(BackupZip.entriesOf(allParts(a), a.transport))
        assertEquals(BackupTransport.Part.values().map { BackupZip.ENTRY_DIR + it.fileName }.toSet(), entries.map { it.first }.toSet(), "one entry per part the passphrase file could hold")
        assertEquals(0, a.copies(), "nothing is left on the phone: the entries are made in memory")
        // a new phone restores the file: the entries land where the transport looks and are merged at the next start (the local data stays)
        val b = Phone("b"); b.fill(200, 5); b.store.load(); b.capsStore.load(); val local = b.letters()
        for ((name, bytes) in entries) assertTrue(BackupZip.restoreInto(b.dir, name, bytes.inputStream()), name)
        assertTrue(BackupTransport.Part.values().all { b.copyOf(it).exists() })
        assertTrue(b.transport.importPending(BackupTransport.Part.STATS, b.store)); assertTrue(b.transport.importPending(BackupTransport.Part.CAPS, b.capsStore))
        assertEquals(a.letters() + local, b.letters()); assertEquals("NASA", b.caps.learnedForm("nasa"))
        // an entry that is no part's name is refused
        assertFalse(BackupZip.restoreInto(b.dir, BackupZip.ENTRY_DIR + "../evil", ByteArray(3).inputStream()))
    }

    @Test fun theSamePartsGoIntoTheZipAndIntoThePassphraseFile() {
        val a = Phone("a"); a.fill(800, 3); a.store.load(); a.capsStore.load()
        val parts = allParts(a)
        val zip = assertNotNull(BackupZip.entriesOf(parts, a.transport)).associate { it.first.removePrefix(BackupZip.ENTRY_DIR) to it.second }
        val file = assertIs<BackupFile.Decoded.Ok>(BackupFile.decode(pass, BackupFile.encode(pass, parts, iterations = 1000)))
        assertEquals(file.parts.keys.map { it.fileName }.toSet(), zip.keys, "what a move needs is in the one file: the parts the passphrase file carried")
    }

    @Test fun theRestoreButtonRecognizesTheKindOfFile() {
        val a = Phone("a"); a.fill(300, 1); a.store.load(); a.capsStore.load()
        val passFile = BackupFile.encode(pass, parts(a), iterations = 1000)
        assertEquals(BackupFile.Kind.PASSPHRASE, BackupFile.kindOf(passFile.copyOf(4)))
        val zipHead = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4)
        assertEquals(BackupFile.Kind.ZIP, BackupFile.kindOf(zipHead))
        assertEquals(BackupFile.Kind.ZIP, BackupFile.kindOf(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 5, 6)))   // an empty zip
        assertEquals(BackupFile.Kind.UNKNOWN, BackupFile.kindOf(ByteArray(4)))
        assertEquals(BackupFile.Kind.UNKNOWN, BackupFile.kindOf(ByteArray(2) { 'P'.code.toByte() }))
        assertEquals(BackupFile.Kind.UNKNOWN, BackupFile.kindOf("{\"a\":1}".toByteArray()))
        // a zip made by the real writer starts with the zip signature
        val bo = java.io.ByteArrayOutputStream(); java.util.zip.ZipOutputStream(bo).use { z -> z.putNextEntry(java.util.zip.ZipEntry("preferences.json")); z.write(1); z.closeEntry() }
        assertEquals(BackupFile.Kind.ZIP, BackupFile.kindOf(bo.toByteArray().copyOf(4)))
    }

    @Test fun anOlderPassphraseFileStillRestoresThroughTheSameButton() {
        // the old file of the published pre-release: recognized by its first bytes, then (and only then) opened with the passphrase and merged
        val a = Phone("a"); a.fill(1500, 1); learnCapital(a.caps, "nasa", "NASA"); a.store.load(); a.capsStore.load()
        val file = BackupFile.encode(pass, parts(a), iterations = 1000)
        assertEquals(BackupFile.Kind.PASSPHRASE, BackupFile.kindOf(file.copyOf(4)))
        val b = Phone("b"); b.fill(200, 5); b.store.load(); b.capsStore.load(); val local = b.letters()
        assertIs<BackupFile.Decoded.WrongPassphraseOrDamaged>(BackupFile.decode("not it, not it".toCharArray(), file))   // a wrong passphrase changes nothing
        assertEquals(local, b.letters())
        val d = assertIs<BackupFile.Decoded.Ok>(BackupFile.decode(pass, file))
        assertEquals(SecureStore.ImportResult.IMPORTED, b.store.importOlder(d.parts[BackupTransport.Part.STATS]!!))
        assertEquals(SecureStore.ImportResult.IMPORTED, b.capsStore.importOlder(d.parts[BackupTransport.Part.CAPS]!!))
        assertEquals(a.letters() + local, b.letters()); assertEquals("NASA", b.caps.learnedForm("nasa"))
    }

    @Test fun pbkdf2MatchesTheRfcVector() {
        val dk = BackupFile.pbkdf2("passwd".toCharArray(), "salt".toByteArray(), 1)
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", dk.joinToString("") { "%02x".format(it) })
    }
}
