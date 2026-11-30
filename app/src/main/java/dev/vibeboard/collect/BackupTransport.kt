// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.content.Context
import helium314.keyboard.latin.utils.prefs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The backup copy of the learned data (preference [LearnedBackup.PREF], on by default).
 *
 * The encrypted stores cannot go into an Android backup: their Keystore keys stay on the phone (and the key that protects them
 * cannot be used while the phone is locked, which is when the nightly backup runs). So while the preference is on, every time a
 * store has been saved a plain, compressed copy of its learned part is written to `files/vb_backup/` (not excluded from backup,
 * so the normal backup rules carry it;, with the switch on the agent [VbBackupAgent] lets the framework take them). The statistics part holds numbers only (no tap sample, no
 * logs); the capitals part holds the learned words.
 *
 * After a restore or a phone-to-phone transfer the framework puts the files back before the keyboard starts. A copy is told
 * from the phone's own copy by a random instance id that every copy carries and that is also kept in the no-backup directory
 * ([idFile]): a copy with another id (or no id here at all) comes from another install, is merged into the encrypted store
 * under this phone's key with the store's merge rule (what is on this phone is never overwritten) and is deleted. A damaged
 * copy is deleted unread. All calls are blocking: call them on the store's background thread.
 */
class BackupTransport(
    private val dir: File,
    private val idFile: File,
    private val enabled: () -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** a restored copy has just been merged into the store of this part */
    private val onImported: (Part) -> Unit = {},
) {
    enum class Part(val fileName: String) { STATS("stats.vbt"), CAPS("caps.vbt"), PERSONAL("personal.vbt"), CORRECTIONS("corrections.vbt"), LEARNER("learner.vbt") } // vibeboard: CORRECTIONS (learned corrections)

    private val lastWrite = HashMap<Part, Long>()
    private val imported = HashSet<String>()

    private fun file(p: Part) = File(dir, p.fileName)
    fun exists(p: Part) = file(p).exists()

    // ---- the instance id

    @Synchronized private fun ownId(create: Boolean): ByteArray? {
        try { val b = idFile.readBytes(); if (b.size == ID_BYTES) return b } catch (_: Exception) {}
        if (!create) return null
        val id = ByteArray(ID_BYTES).also { SecureRandom().nextBytes(it) }
        idFile.parentFile?.mkdirs()
        val tmp = File(idFile.path + ".tmp")
        FileOutputStream(tmp).use { it.write(id); it.fd.sync() }
        if (!tmp.renameTo(idFile)) { tmp.delete(); idFile.writeBytes(id) }
        return id
    }

    // ---- the files

    /** The bytes of a copy of [payload] as [write] stores it and the backup file carries it: magic, this install's instance id, length, CRC-32, payload. Null if the id cannot be made. */
    fun encodeCopy(payload: ByteArray): ByteArray? = try {
        val id = ownId(true)!!
        val out = ByteArrayOutputStream(payload.size + 40)
        DataOutputStream(out).apply { write(MAGIC); write(id); writeInt(payload.size); writeInt(crc(payload)); write(payload) }
        out.toByteArray()
    } catch (_: Throwable) { null }

    /** Writes the copy of [part] (atomically). False if it could not be written. */
    fun write(part: Part, payload: ByteArray): Boolean = try {
        val bytes = encodeCopy(payload)!!
        dir.mkdirs()
        val f = file(part)
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
        if (tmp.renameTo(f)) true else { tmp.delete(); false }
    } catch (_: Throwable) { false }

    private class Copy(val id: ByteArray, val payload: ByteArray)

    /** The content of the copy of [part]; null if there is no copy or it is damaged (never throws). */
    private fun read(part: Part): Copy? = try {
        val f = file(part)
        if (!f.isFile || f.length() < HEADER_BYTES || f.length() > MAX_BYTES) null else {
            val inp = DataInputStream(ByteArrayInputStream(f.readBytes()))
            val magic = ByteArray(MAGIC.size).also { inp.readFully(it) }
            val id = ByteArray(ID_BYTES).also { inp.readFully(it) }
            val len = inp.readInt(); val crc = inp.readInt()
            if (!magic.contentEquals(MAGIC) || len < 0 || len > MAX_BYTES || inp.available() != len) null else {
                val payload = ByteArray(len).also { inp.readFully(it) }
                if (crc(payload) == crc) Copy(id, payload) else null
            }
        }
    } catch (_: Throwable) { null }

    private fun crc(b: ByteArray) = CRC32().also { it.update(b) }.value.toInt()

    fun delete(part: Part) { try { file(part).delete(); File(file(part).path + ".tmp").delete() } catch (_: Exception) {} }
    fun deleteAll() { for (p in Part.values()) delete(p) }

    // ---- when things happen

    /**
     * Merges a restored copy of [part] into [store] (which must have been read) and deletes it; returns true if one was merged.
     * The phone's own copy, a copy already merged in this process and a store that is not ready are left alone; a damaged
     * copy is deleted.
     */
    fun importPending(part: Part, store: SecureStore): Boolean {
        if (!file(part).exists()) return false
        val copy = read(part) ?: run { delete(part); return false }
        if (ownId(false)?.contentEquals(copy.id) == true) return false
        val key = part.name + hex(copy.id) + hex(MessageDigest.getInstance("SHA-256").digest(copy.payload))
        if (key in imported) return false
        return when (store.importOlder(copy.payload)) {
            SecureStore.ImportResult.IMPORTED -> { imported.add(key); delete(part); onImported(part); true }
            // kept until a save works; not merged a second time in this process
            SecureStore.ImportResult.IMPORTED_UNSAVED -> { imported.add(key); onImported(part); true }
            SecureStore.ImportResult.NOT_READY -> false
            SecureStore.ImportResult.INVALID -> { delete(part); false }
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** [store] of [part] has been read: take in a restored copy (also when the switch is off: the copy only exists if it was on), and with the switch off remove ours. */
    fun afterLoad(part: Part, store: SecureStore) {
        if (store.state != SecureStore.State.READY) return
        importPending(part, store)
        if (!enabled()) delete(part)
    }

    /** [store] of [part] has just saved something: refresh the copy (at most once an hour). */
    fun afterSave(part: Part, store: SecureStore) {
        if (!enabled()) return
        importPending(part, store)
        val last = lastWrite[part]
        if (last != null && exists(part) && now() - last < MIN_INTERVAL_MS) return
        writeCopy(part, store)
    }

    /** The switch changed (or the settings were opened): on writes the copy now if the store has been read, off deletes it. */
    fun sync(part: Part, store: SecureStore) {
        if (!enabled()) { delete(part); lastWrite.remove(part); return }
        if (store.state != SecureStore.State.READY) return // the first save after reading writes the copy
        importPending(part, store)
        writeCopy(part, store)
    }

    private fun writeCopy(part: Part, store: SecureStore) {
        val bytes = store.transportBytes() ?: return
        if (write(part, bytes)) lastWrite[part] = now()
        if (!enabled()) { delete(part); lastWrite.remove(part) } // switched off while writing
    }

    companion object {
        private val MAGIC = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'T'.code.toByte(), 1)
        private const val ID_BYTES = 16
        private const val HEADER_BYTES = 4 + ID_BYTES + 8
        private const val MAX_BYTES = 64 * 1024 * 1024
        const val MIN_INTERVAL_MS = 3_600_000L
    }
}

/** Preference of the backup copy and the shared instance. */
object LearnedBackup {
    const val PREF = "vb_backup_learned"
    const val DEFAULT = true   // on by default (2026-11-28, the user: everything is backed up unless switched off); off leaves the settings only, see BackupPolicy

    private var instance: BackupTransport? = null

    @Synchronized fun of(app: Context): BackupTransport = instance ?: BackupTransport(
        File(VbCollect.credentialFilesDir(app), "vb_backup"), File(app.noBackupFilesDir, "vb_backup_id"),
        { app.prefs().getBoolean(PREF, DEFAULT) },
        onImported = { part ->
            if (part == BackupTransport.Part.STATS) {
                dev.vibeboard.engine.HitEngine.invalidate() // the restored statistics are in memory now: the hit regions can use them
                dev.vibeboard.shadow.DecoderShadow.invalidate()
            }
        }).also { instance = it }
}

/**
 * The backup file: the learned parts (see [BackupTransport.Part]) encrypted with a passphrase the user types. Nothing is stored
 * of the passphrase.
 *
 * Layout: "VBP" 0x01, iterations (int), salt (16 bytes), IV (12 bytes), AES-256-GCM ciphertext with tag. Everything before the
 * ciphertext is the AAD. The key is PBKDF2-HMAC-SHA256 of the passphrase (UTF-8) with the salt, [ITERATIONS] iterations (stored in
 * the file, so it can be raised later), 256 bits. The plaintext is: count (byte), then per part: ordinal (byte), length (int),
 * the part's bytes (the same as the backup copy). PBKDF2 is not memory hard; the iteration count makes each guess cost about a
 * second on a phone, and a long passphrase is what protects the file.
 */
object BackupFile {
    const val ITERATIONS = 600_000
    private const val MAX_ITERATIONS = 20_000_000
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(), 1)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val HEADER_BYTES = 4 + 4 + SALT_BYTES + IV_BYTES

    /** What a file picked for "Restore" is, from its first bytes: the plain zip of "Backup and restore", the older passphrase file ("Make a backup file" of the pre-release), or neither. */
    enum class Kind { ZIP, PASSPHRASE, UNKNOWN }

    fun kindOf(head: ByteArray): Kind = when {
        head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && ((head[2].toInt() == 3 && head[3].toInt() == 4) || (head[2].toInt() == 5 && head[3].toInt() == 6)) -> Kind.ZIP
        head.size >= 4 && head.copyOfRange(0, 4).contentEquals(MAGIC) -> Kind.PASSPHRASE
        else -> Kind.UNKNOWN
    }

    sealed class Decoded {
        class Ok(val parts: Map<BackupTransport.Part, ByteArray>) : Decoded()
        /** not a Vibeboard backup file, or cut short */
        object Damaged : Decoded()
        /** the tag does not verify: wrong passphrase, or the file was changed (the two cannot be told apart) */
        object WrongPassphraseOrDamaged : Decoded()
    }

    fun encode(passphrase: CharArray, parts: Map<BackupTransport.Part, ByteArray>, iterations: Int = ITERATIONS, random: SecureRandom = SecureRandom()): ByteArray {
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val header = ByteArrayOutputStream().also { DataOutputStream(it).apply { write(MAGIC); writeInt(iterations); write(salt); write(iv) } }.toByteArray()
        val plain = ByteArrayOutputStream().also { o ->
            DataOutputStream(o).apply { writeByte(parts.size); for ((p, b) in parts) { writeByte(p.ordinal); writeInt(b.size); write(b) } }
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(pbkdf2(passphrase, salt, iterations), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(header)
        return header + c.doFinal(plain)
    }

    fun decode(passphrase: CharArray, file: ByteArray): Decoded {
        if (file.size < HEADER_BYTES + 16 || !file.copyOfRange(0, 4).contentEquals(MAGIC)) return Decoded.Damaged
        val inp = DataInputStream(ByteArrayInputStream(file, 4, file.size - 4))
        val iterations = inp.readInt()
        if (iterations < 1 || iterations > MAX_ITERATIONS) return Decoded.Damaged
        val salt = file.copyOfRange(8, 8 + SALT_BYTES)
        val iv = file.copyOfRange(8 + SALT_BYTES, HEADER_BYTES)
        val plain = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(pbkdf2(passphrase, salt, iterations), "AES"), GCMParameterSpec(128, iv))
            c.updateAAD(file, 0, HEADER_BYTES)
            c.doFinal(file, HEADER_BYTES, file.size - HEADER_BYTES)
        } catch (_: GeneralSecurityException) { return Decoded.WrongPassphraseOrDamaged }
        return try {
            val d = DataInputStream(ByteArrayInputStream(plain))
            val parts = LinkedHashMap<BackupTransport.Part, ByteArray>()
            repeat(d.readUnsignedByte()) {
                val part = BackupTransport.Part.values().getOrNull(d.readUnsignedByte())
                val len = d.readInt()
                if (len < 0 || len > d.available()) return Decoded.Damaged
                val b = ByteArray(len).also { d.readFully(it) }
                if (part != null) parts[part] = b // a part of a newer version is skipped
            }
            Decoded.Ok(parts)
        } catch (_: Exception) { Decoded.Damaged }
    }

    /** PBKDF2 with HMAC-SHA256 (RFC 8018), one 32-byte block: written out because the platform class needs API 26 and the app supports 21. */
    internal fun pbkdf2(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val pw = String(passphrase).toByteArray(Charsets.UTF_8)
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(if (pw.isEmpty()) ByteArray(1) else pw, "HmacSHA256"))
            mac.update(salt); mac.update(byteArrayOf(0, 0, 0, 1))
            var u = mac.doFinal()
            val t = u.clone()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            return t
        } finally { pw.fill(0) }
    }
}
