// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The correction log's own file (see [CorrLog]): append-only, one encrypted frame per entry, capped at [maxEntries] entries or [maxBytes]
 * bytes (the oldest are dropped).
 *
 * Encryption: each file has a random AES-256 file key that is stored only wrapped by a Keystore key ([BlobCipher], the LOCKED kind on a phone
 * with a lock screen, like the collected data); every entry is sealed with that file key (AES-GCM, fresh IV), so an append is one small write
 * and the viewer can read thousands of entries without a Keystore call each. Clearing deletes the file and the Keystore keys.
 *
 * File: "VBCL" 1, key kind (1 byte), wrapped key length (2 bytes), wrapped key; then frames: length (4 bytes), IV (12) + ciphertext + tag (16).
 * A frame cut short by a crash is cut off at the next append. Next to it, a small plain file holds two counters (words only counted, entries
 * appended); both files live in the folder that the backup rules exclude.
 */
class CorrLogStore(
    private val file: File,
    private val cipher: BlobCipher,
    val maxEntries: Int = 20_000,
    val maxBytes: Long = 4L shl 20,
) {
    private val tmp = File(file.path + ".tmp")
    private val countFile = File(file.path.removeSuffix(".bin") + ".count")
    private var fileKey: SecretKeySpec? = null
    /** offsets of the frames in the file (-1 entries: not scanned yet) */
    private var frames = -1
    private var headerLen = 0
    private val rnd = SecureRandom()
    @Volatile var untouched = 0L; private set
    private var countsRead = false
    private var countsDirty = false

    enum class Problem { NONE, LOCKED, UNREADABLE }
    /** why the last append or read could not use the file */
    @Volatile var problem = Problem.NONE; private set
    /** why the last new file could not be started (for the viewer and tests) */
    @Volatile var lastError: String? = null; private set
    /** the last [append] started a new file: it made a file key and wrapped it with the Keystore (the expensive, once-only part) */
    @Volatile var madeKey = false; private set

    /** A word that nobody changed: only counted (the number is written with the next append or [flushCounts]). */
    @Synchronized fun countUntouched() { readCounts(); untouched++; countsDirty = true }

    /** Appends one entry; false if it could not be written (device locked, key unusable, disk error). */
    @Synchronized fun append(plain: ByteArray): Boolean {
        if (!Keep.allowed()) return false // nothing is kept from a private field ([Keep]); a row of an ordinary field written while one is open is lost too
        readCounts()
        madeKey = false
        val key = openForAppend() ?: return false
        val iv = ByteArray(IV).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        val ct = c.doFinal(plain)
        val frame = ByteArray(4 + IV + ct.size)
        putInt(frame, 0, IV + ct.size)
        System.arraycopy(iv, 0, frame, 4, IV); System.arraycopy(ct, 0, frame, 4 + IV, ct.size)
        FileOutputStream(file, true).use { it.write(frame) }
        frames++
        if (frames > maxEntries || file.length() > maxBytes) trim()
        flushCounts()
        problem = Problem.NONE
        return true
    }

    /** Writes the counters if they changed. */
    @Synchronized fun flushCounts() {
        if (!countsDirty) return
        try { file.parentFile?.mkdirs(); AtomicFiles.writeText(countFile, "$untouched\n"); countsDirty = false } catch (_: Exception) {}
    }

    class Read(val entries: List<String>, val unreadable: Int, val untouched: Long, val problem: Problem)

    /** All entries, oldest first (frames that cannot be decrypted are counted, not returned). */
    @Synchronized fun readAll(): Read {
        readCounts()
        if (!file.exists()) return Read(emptyList(), 0, untouched, Problem.NONE)
        val key = openKey() ?: return Read(emptyList(), 0, untouched, problem)
        val out = ArrayList<String>()
        var bad = 0
        forEachFrame { blob ->
            try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IV))
                c.updateAAD(MAGIC)
                out.add(String(c.doFinal(blob, IV, blob.size - IV), Charsets.UTF_8))
            } catch (_: Exception) { bad++ }
        }
        return Read(out, bad, untouched, Problem.NONE)
    }

    /** Number of entries in the file (scans the frame lengths, decrypts nothing). */
    @Synchronized fun size(): Int {
        if (!file.exists()) return 0
        if (frames < 0) scan()
        return maxOf(frames, 0)
    }

    /** Deletes the entries, the counters and the Keystore keys of the log. */
    @Synchronized fun clear() {
        try { file.delete(); tmp.delete(); countFile.delete() } catch (_: Exception) {}
        for (k in KeyKind.values()) try { cipher.deleteKey(k) } catch (_: Exception) {}
        fileKey = null; frames = -1; headerLen = 0; untouched = 0; countsDirty = false; countsRead = true; problem = Problem.NONE
    }

    // ---- internals

    private fun readCounts() {
        if (countsRead) return
        countsRead = true
        untouched = try { if (countFile.exists()) countFile.readText().trim().toLong() else 0L } catch (_: Exception) { 0L }
    }

    /** The file key of an existing file (null: locked or unreadable, see [problem]). */
    private fun openKey(): SecretKeySpec? {
        fileKey?.let { return it }
        val head = try { RandomAccessFile(file, "r").use { f ->
            val b = ByteArray(minOf(f.length(), 8 + 4096L).toInt()); f.readFully(b); b } } catch (_: Exception) { problem = Problem.UNREADABLE; return null }
        if (head.size < 8 || !head.copyOfRange(0, 5).contentEquals(MAGIC) || head[5].toInt() !in 0..1) { problem = Problem.UNREADABLE; return null }
        val kind = KeyKind.values()[head[5].toInt()]
        val wl = ((head[6].toInt() and 0xff) shl 8) or (head[7].toInt() and 0xff)
        if (head.size < 8 + wl) { problem = Problem.UNREADABLE; return null }
        return when (val r = cipher.decrypt(head.copyOfRange(8, 8 + wl), aad(kind), kind)) {
            is DecryptResult.Ok -> { headerLen = 8 + wl; SecretKeySpec(r.plain, "AES").also { fileKey = it; problem = Problem.NONE } }
            DecryptResult.Locked -> { problem = Problem.LOCKED; null }
            DecryptResult.KeyLost, DecryptResult.Failed -> { problem = Problem.UNREADABLE; null }
        }
    }

    /** The key to append with: of the existing file, or of a new file (an existing file whose key is gone for good is replaced). */
    private fun openForAppend(): SecretKeySpec? {
        if (file.exists()) {
            val k = openKey()
            if (k == null) {
                if (problem == Problem.LOCKED) return null
                // the file can never be read again (key lost, damaged header): start a new one rather than log nothing forever
                try { file.delete() } catch (_: Exception) {}
            } else {
                if (frames < 0) scan()
                return k
            }
        }
        return try {
            val raw = ByteArray(32).also { rnd.nextBytes(it) }
            val kind = if (cipher.isDeviceSecure()) KeyKind.LOCKED else KeyKind.OPEN
            val wrapped = cipher.encrypt(raw, aad(kind), kind)
            file.parentFile?.mkdirs()
            val head = ByteArray(8 + wrapped.size)
            System.arraycopy(MAGIC, 0, head, 0, 5); head[5] = kind.ordinal.toByte()
            head[6] = (wrapped.size shr 8).toByte(); head[7] = wrapped.size.toByte()
            System.arraycopy(wrapped, 0, head, 8, wrapped.size)
            FileOutputStream(file).use { it.write(head) }
            headerLen = head.size; frames = 0; madeKey = true
            SecretKeySpec(raw, "AES").also { fileKey = it }
        } catch (e: Exception) { problem = Problem.LOCKED; lastError = e.toString(); null }
    }

    /** The length of the header (magic, kind, wrapped key) of the file on disk, read without decrypting anything; 0 if it is not a log file. */
    private fun headerLength(): Int = try {
        RandomAccessFile(file, "r").use { f ->
            if (f.length() < 8) 0 else {
                val b = ByteArray(8); f.readFully(b)
                if (!b.copyOfRange(0, 5).contentEquals(MAGIC)) 0 else 8 + (((b[6].toInt() and 0xff) shl 8) or (b[7].toInt() and 0xff))
            }
        }
    } catch (_: Exception) { 0 }

    /** Counts the frames; a frame cut short at the end (a crash during a write) is cut off. */
    private fun scan() {
        if (headerLen == 0) headerLen = headerLength()
        if (headerLen == 0) { frames = 0; return }
        var n = 0
        var end = headerLen.toLong()
        try {
            RandomAccessFile(file, "rw").use { f ->
                val len = f.length()
                var pos = headerLen.toLong()
                while (pos + 4 <= len) {
                    f.seek(pos)
                    val l = f.readInt()
                    if (l <= IV || pos + 4 + l > len) break
                    pos += 4 + l; n++; end = pos
                }
                if (end < len) f.setLength(end)
            }
        } catch (_: Exception) {}
        frames = n
    }

    private inline fun forEachFrame(block: (ByteArray) -> Unit) {
        val all = file.readBytes()
        var pos = headerLen
        var n = 0
        while (pos + 4 <= all.size) {
            val l = getInt(all, pos)
            if (l <= IV || pos + 4 + l > all.size) break
            block(all.copyOfRange(pos + 4, pos + 4 + l))
            pos += 4 + l; n++
        }
        frames = n
    }

    /** Drops the oldest frames down to 95 % of the limits (so that this happens about once every thousand entries). */
    private fun trim() {
        val all = file.readBytes()
        val offs = ArrayList<Int>()
        var pos = headerLen
        while (pos + 4 <= all.size) {
            val l = getInt(all, pos)
            if (l <= IV || pos + 4 + l > all.size) break
            offs.add(pos); pos += 4 + l
        }
        val end = pos
        val keepEntries = maxEntries * 95 / 100
        val keepBytes = maxBytes * 95 / 100 - headerLen
        var first = maxOf(0, offs.size - keepEntries)
        while (first < offs.size && end - offs[first] > keepBytes) first++
        val out = ByteArrayOutputStream(headerLen + (end - (offs.getOrNull(first) ?: end)))
        out.write(all, 0, headerLen)
        if (first < offs.size) out.write(all, offs[first], end - offs[first])
        FileOutputStream(tmp).use { it.write(out.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.delete(); return }
        frames = offs.size - first
    }

    companion object {
        private const val IV = 12
        val MAGIC = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'L'.code.toByte(), 1)
        private fun aad(kind: KeyKind) = MAGIC + kind.ordinal.toByte()
        private fun putInt(b: ByteArray, at: Int, v: Int) { b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte() }
        private fun getInt(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 24) or ((b[at + 1].toInt() and 0xff) shl 16) or ((b[at + 2].toInt() and 0xff) shl 8) or (b[at + 3].toInt() and 0xff)
    }
}
