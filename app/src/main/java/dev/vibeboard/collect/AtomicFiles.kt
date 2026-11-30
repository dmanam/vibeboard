// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Files that are replaced whole: written to a temporary file next to the real one, then renamed over it. The process can be killed at any moment (the system
 * does it without a call): the real file is then either the old one or the new one, never a cut-off one. [SecureStore], [BackupTransport] and the correction log's
 * trimming do the same inline; this is for the small plain files that used to be written in place.
 */
object AtomicFiles {
    fun tmpOf(file: File) = File(file.path + ".tmp")

    /** writes [bytes] as the whole content of [file]; throws [IOException] if it cannot (the old file is then untouched) */
    @JvmStatic @JvmOverloads fun write(file: File, bytes: ByteArray, sync: Boolean = false) {
        val tmp = tmpOf(file)
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(tmp).use { it.write(bytes); if (sync) it.fd.sync() }
            if (!tmp.renameTo(file)) throw IOException("could not replace ${file.name}")
        } catch (e: IOException) {
            try { tmp.delete() } catch (_: Exception) {}
            throw e
        }
    }

    @JvmStatic fun writeText(file: File, text: String) = write(file, text.toByteArray(Charsets.UTF_8))

    /** adds [line] and a newline to the text of [file] (a missing newline at the end, from an older cut-off write, is completed first) */
    @JvmStatic fun appendLine(file: File, line: String) {
        val old = if (file.isFile) file.readText() else ""
        writeText(file, (if (old.isEmpty() || old.endsWith("\n")) old else old + "\n") + line + "\n")
    }
}
