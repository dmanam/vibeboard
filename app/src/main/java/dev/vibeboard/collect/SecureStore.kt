// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** What a [BlobCipher] can say when asked to decrypt. */
sealed class DecryptResult {
    class Ok(val plain: ByteArray) : DecryptResult()
    /** the key cannot be used right now (device locked): try again later, nothing is wrong with the data */
    object Locked : DecryptResult()
    /** the key is permanently gone or invalidated: the file can never be read again */
    object KeyLost : DecryptResult()
    /** anything else (wrong tag, damaged data, provider error): unknown, never touch the file */
    object Failed : DecryptResult()
}

/**
 * Which key encrypted a file. LOCKED needs an unlocked device and can only exist while the phone has a secure lock screen;
 * OPEN has no such requirement and is the fallback for phones without a lock screen (there is no locked state to protect against).
 */
enum class KeyKind { LOCKED, OPEN }

/** Authenticated encryption of one blob. [aad] is authenticated but not stored. A fresh IV must be used for every encrypt. */
interface BlobCipher {
    /** the phone has a secure lock screen (PIN, pattern, password), so the LOCKED key can be used */
    fun isDeviceSecure(): Boolean
    /** returns iv + ciphertext (tag included); throws if the key cannot be created or used */
    fun encrypt(plain: ByteArray, aad: ByteArray, kind: KeyKind): ByteArray
    fun decrypt(blob: ByteArray, aad: ByteArray, kind: KeyKind): DecryptResult
    /** forgets the key of [kind] (the data it protected has been re-encrypted or can never be read) */
    fun deleteKey(kind: KeyKind)
}

/** What a [SecureStore] keeps: something that can be counted, cleared, written as bytes and merged with older bytes. */
interface StorePayload {
    /** grows with every change; the store saves when it differs from the value at the last save */
    fun changeCount(): Long
    fun clear()
    /** the content as bytes (already compressed if that is wanted) */
    fun encode(): ByteArray
    /** adds what was stored earlier than everything in memory; false if [bytes] cannot be parsed */
    fun mergeOlder(bytes: ByteArray): Boolean
    /**
     * The learned part of the content for the backup copy and the backup file, in a format [mergeOlder] reads; null if this payload
     * has nothing worth carrying to another phone.
     */
    fun encodeForTransport(): ByteArray? = null
}

/** The collected data as a [StorePayload]: gzip of the JSON of [CollectCodec]. */
class CollectPayload(val data: CollectData, private val day: () -> Long) : StorePayload {
    override fun changeCount() = data.changeCount()
    override fun clear() = data.clear()
    override fun encode(): ByteArray = CollectCodec.toGzip(data)
    override fun mergeOlder(bytes: ByteArray): Boolean {
        val disk = try { CollectCodec.fromGzip(bytes, day) } catch (_: Exception) { return false }
        data.mergeOlder(disk)
        return true
    }
    /** the touch statistics (cells, confusion, race, near-edge, histograms, counters, key tables, hit offsets) without the tap samples and without the logs */
    override fun encodeForTransport(): ByteArray =
        CollectCodec.toGzip(CollectData(data.stats.snapshot(withSample = false), TimingLog(day), TuningLog(day)))
}

/**
 * An encrypted file on disk: credential-protected app-private file, AES-256-GCM through a [BlobCipher] (Android Keystore).
 * Holds the collected data (see [CollectPayload]) or any other [StorePayload] (the learned capitals), each in its own file with its own keys.
 *
 * File layout: "VBC" 0x02 kind (magic, version, key kind: 0 LOCKED, 1 OPEN; all of it is the AAD), 12-byte IV, ciphertext
 * (GCM tag at the end) of gzip(JSON of [CollectCodec]). Version 1 files ("VBC" 0x01, no kind byte) were always LOCKED.
 *
 * Key choice: LOCKED while the phone has a secure lock screen, OPEN otherwise. The header says which key a file needs, so loading
 * always uses the right one. When the choice changes, the next save re-encrypts with the key that is now right and deletes the
 * other key. If a lock screen was removed and the LOCKED key is gone, the file is set aside (never deleted) and a new one is
 * started with the OPEN key.
 *
 * Rules: reading while locked or any decryption failure never deletes or overwrites the file; new data stays in [data] (memory)
 * and is merged when a later [load] succeeds. Only when the key is permanently gone the file is renamed aside and a new one
 * started. Saves go to a temporary file that atomically replaces the real one. Nothing is saved before the file has been read
 * successfully (or is known not to exist while storage is unlocked). A failed save is never silent: [lastError] says why, [onSaveFailed]
 * is called, and the save is tried again at the next opportunity with the key that is then right.
 *
 * All I/O is blocking: call from a background thread.
 */
class SecureStore(
    private val file: File,
    private val cipher: BlobCipher,
    private val payload: StorePayload,
    private val now: () -> Long,
    /** false while credential-protected storage cannot be read or the screen is locked (a missing file then proves nothing) */
    private val isUnlocked: () -> Boolean = { true },
    private val wallNow: () -> Long = { System.currentTimeMillis() },
) {
    /** the store of the collected data */
    constructor(file: File, cipher: BlobCipher, data: CollectData, day: () -> Long, now: () -> Long,
                isUnlocked: () -> Boolean = { true }, wallNow: () -> Long = { System.currentTimeMillis() })
        : this(file, cipher, CollectPayload(data, day), now, isUnlocked, wallNow)

    /** the collected data of a store made with [CollectData] */
    val data: CollectData get() = (payload as CollectPayload).data

    enum class State {
        /** not read yet */ NOT_LOADED,
        /** read (or absent): saving is allowed */ READY,
        /** device locked: counting in memory, retry later */ LOCKED,
        /** could not be decrypted or parsed: file left untouched, counting in memory */ UNREADABLE,
    }

    @Volatile var state = State.NOT_LOADED; private set
    /** the key was lost and the old file was renamed aside; shown in settings */
    @Volatile var keyLostFile: File? = null; private set
    @Volatile var lastSaveMs = Long.MIN_VALUE; private set
    /** wall clock time of the last successful save, 0 if none in this process */
    @Volatile var lastSavedWallMs = 0L; private set
    @Volatile var fileBytes = 0L; private set
    /** key of the file on disk (null: no file, or not read) */
    @Volatile var keyKind: KeyKind? = null; private set
    /** why the last save failed; null if the last attempt worked or none failed */
    @Volatile var lastError: String? = null; private set
    @Volatile var saveFailures = 0L; private set
    /** called (on the saving thread) for every failed save with a short reason */
    @Volatile var onSaveFailed: ((String) -> Unit)? = null
    private var savedChanges = -1L
    private var lastLoadTryMs = Long.MIN_VALUE
    private val tmp = File(file.path + ".tmp")

    /** Reads the file and merges its content below what has been counted since start. Safe to call repeatedly. */
    @Synchronized fun load(): State {
        if (state == State.READY) return state
        lastLoadTryMs = now()
        if (!isUnlocked()) { state = State.LOCKED; return state }
        try { tmp.delete() } catch (_: Exception) {}
        if (!file.exists()) { state = State.READY; savedChanges = -1; keyKind = null; return state }
        val blob = try { file.readBytes() } catch (_: Exception) { state = State.UNREADABLE; return state }
        val kind: KeyKind
        val headerLength: Int
        when {
            blob.size >= 5 && blob.copyOfRange(0, 4).contentEquals(HEADER_V2) && blob[4].toInt() in 0..1 -> { kind = KeyKind.values()[blob[4].toInt()]; headerLength = 5 }
            blob.size >= 4 && blob.copyOfRange(0, 4).contentEquals(HEADER_V1) -> { kind = KeyKind.LOCKED; headerLength = 4 }
            else -> { state = State.UNREADABLE; return state }
        }
        var result = cipher.decrypt(blob.copyOfRange(headerLength, blob.size), blob.copyOfRange(0, headerLength), kind)
        // a file of the LOCKED key on a phone that no longer has a lock screen: that key is gone for good
        if (kind == KeyKind.LOCKED && !cipher.isDeviceSecure() && (result is DecryptResult.Failed || result is DecryptResult.Locked)) result = DecryptResult.KeyLost
        when (result) {
            is DecryptResult.Ok -> {
                if (!payload.mergeOlder(result.plain)) { state = State.UNREADABLE; return state }
                fileBytes = blob.size.toLong()
                keyKind = kind
                savedChanges = -1
                state = State.READY
            }
            DecryptResult.Locked -> state = State.LOCKED
            DecryptResult.KeyLost -> {
                var n = 1
                var aside = File(file.path + ".lost-$n")
                while (aside.exists()) { n++; aside = File(file.path + ".lost-$n") }
                if (file.renameTo(aside)) {
                    keyLostFile = aside; state = State.READY; savedChanges = -1; keyKind = null
                    try { cipher.deleteKey(kind) } catch (_: Exception) {}
                } else state = State.UNREADABLE
            }
            DecryptResult.Failed -> state = State.UNREADABLE
        }
        return state
    }

    /** The key a save would use now. */
    private fun wantedKind() = if (cipher.isDeviceSecure()) KeyKind.LOCKED else KeyKind.OPEN

    /** whether there is something to write (changed since the last write) */
    @Synchronized fun dirty(): Boolean = state == State.READY && payload.changeCount() != savedChanges

    /** Saves if something changed (or the file needs another key) and at least [minIntervalMs] passed (or [force]). Returns true if a file was written. */
    @Synchronized fun save(force: Boolean = false, minIntervalMs: Long = 60_000): Boolean {
        val wrote = saveInner(force, minIntervalMs)
        onSaveCall?.let { try { it(file.name, force, minIntervalMs, wrote) } catch (_: Throwable) {} }
        return wrote
    }

    private fun saveInner(force: Boolean, minIntervalMs: Long): Boolean {
        if (state != State.READY) {
            // maybe the device has been unlocked since; try to read again, then fall through to saving
            if (state == State.UNREADABLE && !force && lastLoadTryMs != Long.MIN_VALUE && now() - lastLoadTryMs < RETRY_UNREADABLE_MS) return false
            if (load() != State.READY) return false
        }
        if (!isUnlocked()) return false
        val wanted = try { wantedKind() } catch (_: Throwable) { KeyKind.OPEN }
        val previous = keyKind
        val rekey = previous != null && previous != wanted
        val changes = payload.changeCount()
        if (changes == savedChanges && !rekey && lastError == null) return false
        if (!force && lastSaveMs != Long.MIN_VALUE && now() - lastSaveMs < minIntervalMs) return false
        return try {
            val plain = payload.encode()
            val header = header(wanted)
            val blob = header + cipher.encrypt(plain, header, wanted)
            file.parentFile?.mkdirs()
            val phase = onSavePhase
            FileOutputStream(tmp).use { o ->
                phase?.invoke(file.name, "tmp_open")
                val h = blob.size / 2
                o.write(blob, 0, h); phase?.invoke(file.name, "tmp_half")
                o.write(blob, h, blob.size - h); o.fd.sync()
            }
            phase?.invoke(file.name, "tmp_full")
            if (!tmp.renameTo(file)) { tmp.delete(); throw IOException("could not replace the file") } // rename replaces atomically on Android's file systems
            savedChanges = changes; lastSaveMs = now(); lastSavedWallMs = wallNow(); fileBytes = blob.size.toLong()
            keyKind = wanted; lastError = null
            // what the other key protected is now in the new file
            if (previous != null && previous != wanted) try { cipher.deleteKey(previous) } catch (_: Exception) {}
            true
        } catch (e: Throwable) {
            try { tmp.delete() } catch (_: Exception) {}
            fail(e)
            false
        }
    }

    private fun fail(e: Throwable) {
        val reason = reasonOf(e)
        lastError = reason
        saveFailures++
        try { onSaveFailed?.invoke(reason) } catch (_: Throwable) {}
    }

    enum class ImportResult {
        /** merged and saved */ IMPORTED,
        /** merged in memory, the save failed (it is retried like any save) */ IMPORTED_UNSAVED,
        /** the store has not been read yet (locked or unreadable): nothing changed */ NOT_READY,
        /** [bytes] cannot be parsed: nothing changed */ INVALID,
    }

    /** Adds [bytes] (what [transportBytes] of another store wrote) below everything in memory and saves; never replaces newer data. */
    @Synchronized fun importOlder(bytes: ByteArray): ImportResult {
        if (state != State.READY) return ImportResult.NOT_READY
        if (!payload.mergeOlder(bytes)) return ImportResult.INVALID
        return if (save(force = true, minIntervalMs = 0)) ImportResult.IMPORTED else ImportResult.IMPORTED_UNSAVED
    }

    /** The learned part of the content for the backup copy or file (see [StorePayload.encodeForTransport]); only meaningful when [state] is READY. */
    fun transportBytes(): ByteArray? = payload.encodeForTransport()

    /** Deletes the file and everything in memory. */
    @Synchronized fun erase() {
        payload.clear()
        try { file.delete(); tmp.delete() } catch (_: Exception) {}
        keyLostFile?.let { try { it.delete() } catch (_: Exception) {} }
        keyLostFile = null
        savedChanges = -1; fileBytes = 0; keyKind = null
        if (state != State.LOCKED) state = State.READY
    }

    companion object {
        const val RETRY_UNREADABLE_MS = 600_000L
        /** the test hook's observer of every save call: (file name, force, minimum interval, a file was written); null: off */
        @Volatile @JvmField var onSaveCall: ((String, Boolean, Long, Boolean) -> Unit)? = null
        /** the test hook's observer of the phases of a save (file name, "tmp_open" / "tmp_half" / "tmp_full" before the rename); it may stall to widen the window; null: off */
        @Volatile @JvmField var onSavePhase: ((String, String) -> Unit)? = null
        val HEADER_V1 = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 1)
        val HEADER_V2 = byteArrayOf('V'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 2)
        fun header(kind: KeyKind): ByteArray = HEADER_V2 + kind.ordinal.toByte()

        /** A short, text-free reason for the status line and the warning. */
        fun reasonOf(e: Throwable): String = when (e) {
            is GeneralSecurityException -> "encryption key unavailable"
            is IOException -> "file could not be written"
            is OutOfMemoryError -> "out of memory"
            else -> if (e.message?.contains("key", ignoreCase = true) == true) "encryption key unavailable" else "error ${e.javaClass.simpleName}"
        }

        fun gzip(b: ByteArray): ByteArray {
            val o = ByteArrayOutputStream(b.size / 4 + 64)
            GZIPOutputStream(o).use { it.write(b) }
            return o.toByteArray()
        }

        fun gunzip(b: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
    }
}
