// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import helium314.keyboard.latin.utils.prefs
import java.io.File

/**
 * What an Android backup (Google backup, phone-to-phone transfer) carries, in the two positions of the one switch "Include learned data in Android backup"
 * ([LearnedBackup.PREF], on by default). A static backup-rule file cannot follow a switch, so the files are chosen here, at backup time.
 *
 * Never, in either position (as the XML rules said before): the encrypted stores in `vibeboard/` (their keys stay on the phone; the learned data goes as the plain
 * copy in `vb_backup/`, see [BackupTransport]), the imported language model in `llm/` (hundreds of MB: import it again on the new phone) and `gesture_data/`.
 *
 * On: everything else, as before (the settings, the inherited typing history, the clipboard, custom layouts), and the plain copy of the learned data in `vb_backup/`.
 * Off: the settings only: no typing history (`UserHistoryDictionary*`), no user dictionaries, no clipboard (its database and files), and no `vb_backup/` (which is
 * also deleted from the phone while the switch is off, see [BackupTransport]).
 */
object BackupPolicy {
    private val never = listOf("vibeboard/", "llm/", "gesture_data/")

    /** what only the position "on" carries: typing history, user dictionaries, clipboard, the learned copy */
    private val learned = listOf(
        Regex("vb_backup/.*"),
        Regex("UserHistoryDictionary.*"),
        Regex("dicts/[^/]*/[^/]*user\\.dict"),
        Regex("clipboard/.*"),
        Regex("heliboard\\.db.*"),   // the clipboard database (helium314.keyboard.latin.database.Database.NAME and its journal files)
    )

    /** whether the file at [relPath] (relative to files/, databases/ or shared_prefs/, with "/" as separator) goes into the backup */
    fun included(relPath: String, includeLearned: Boolean): Boolean {
        if (never.any { relPath.startsWith(it) }) return false
        if (!includeLearned && learned.any { it.matches(relPath) }) return false
        return true
    }

    /** the files under [roots] that the backup carries: every file of every root, with the path below its root judged by [included] */
    fun select(roots: List<File>, includeLearned: Boolean): List<File> {
        val out = ArrayList<File>()
        val seen = HashSet<String>()
        for (root in roots) {
            if (!root.isDirectory || !seen.add(root.canonicalPath)) continue
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                if (included(f.relativeTo(root).path.replace(File.separatorChar, '/'), includeLearned)) out.add(f)
            }
        }
        return out
    }
}

/**
 * The backup agent of the app: with the switch on it does what the framework does by itself (the files minus the ones [BackupPolicy] never carries, which the
 * XML rules name too); with the switch off it hands the framework only the files [BackupPolicy.select] picks. Full backup only; restores are the framework's.
 */
class VbBackupAgent : BackupAgent() {
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) {}
    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) {}

    override fun onFullBackup(data: FullBackupDataOutput) {
        val includeLearned = try { prefs().getBoolean(LearnedBackup.PREF, LearnedBackup.DEFAULT) } catch (_: Throwable) { LearnedBackup.DEFAULT }
        if (includeLearned) { super.onFullBackup(data); return }
        for (f in BackupPolicy.select(roots(), false)) try { fullBackupFile(f, data) } catch (_: Throwable) {}
    }

    /** files, databases and shared preferences, of the credential-protected and of the device-protected storage */
    private fun roots(): List<File> {
        // the default storage (device protected here: android:defaultToDeviceProtectedStorage), its device-protected twin, and the credential-protected one (no public API for it)
        val dirs = ArrayList<File>()
        filesDir?.let { dirs.add(it) }
        if (Build.VERSION.SDK_INT >= 24) try { createDeviceProtectedStorageContext().filesDir?.let { dirs.add(it) } } catch (_: Throwable) {}
        try { dirs.add(VbCollect.credentialFilesDir(this)) } catch (_: Throwable) {}
        val roots = ArrayList<File>()
        for (files in dirs) {
            roots.add(files)
            roots.add(File(files.parentFile, "databases"))
            roots.add(File(files.parentFile, "shared_prefs"))
        }
        return roots
    }
}

/**
 * The learned data in the one backup file ("Backup and restore", a zip): entries `vb_backup/<part>.vbt`, the plain copies of the learned stores as the Android backup carries them
 * (statistics, capitals, the personal store, learned corrections, learned weights: the same five parts the older passphrase file held). The file always carries them, whatever the
 * switch "Include learned data in Android backup" says: that switch is about Android's own backup, the file is the user's explicit act. The entries are made in memory from the
 * stores as they are now; nothing is left on the phone. A restore puts them back where [BackupTransport] looks; the keyboard merges them into the encrypted stores at its next
 * start (what is on the phone is never overwritten). A file from before this existed has no such entries and restores as before.
 */
object BackupZip {
    const val ENTRY_DIR = "vb_backup/"

    private fun dir(ctx: Context) = File(VbCollect.credentialFilesDir(ctx), "vb_backup")

    /** the zip entries (name, bytes) of [parts]: one `vb_backup/<part>.vbt` copy per part, made with [transport]'s instance id; null when a copy cannot be made */
    fun entriesOf(parts: Map<BackupTransport.Part, ByteArray>, transport: BackupTransport): List<Pair<String, ByteArray>>? =
        parts.map { (part, bytes) -> (ENTRY_DIR + part.fileName) to (transport.encodeCopy(bytes) ?: return null) }

    /**
     * The entries for the file, from every learned store as it is NOW, loading stores that are not loaded (blocking: background thread). Null: the learned data could not be read
     * (phone locked, keyboard never started in this process): the caller must stop and say so instead of making a file that silently lacks it.
     */
    fun entries(ctx: Context): List<Pair<String, ByteArray>>? {
        VbCollect.init(ctx)
        val parts = VbCollect.transportParts() ?: return null
        return entriesOf(parts, LearnedBackup.of(ctx))
    }

    /** restores one entry, named [name] (`vb_backup/<part>.vbt`), from [input]; false: not a name of a part */
    fun restore(ctx: Context, name: String, input: java.io.InputStream): Boolean = restoreInto(dir(ctx), name, input)

    fun restoreInto(dir: File, name: String, input: java.io.InputStream): Boolean {
        val file = name.removePrefix(ENTRY_DIR)
        if (BackupTransport.Part.values().none { it.fileName == file }) return false
        val target = File(dir, file)
        target.parentFile?.mkdirs()
        target.outputStream().use { input.copyTo(it) }
        return true
    }
}
