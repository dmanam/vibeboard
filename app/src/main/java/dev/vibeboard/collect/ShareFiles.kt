// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.security.SecureRandom
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * The random identifier of this installation in the share export: 16 hex digits, made on first use and kept in a file of the app's own storage (never in the settings,
 * so it is not in the settings backup and not in a settings export). The person can replace it at any time: two shares carry the same identifier only until then.
 */
object ShareId {
    private val HEX = Regex("[0-9a-f]{16}")

    private fun file(ctx: Context) = File(File(ctx.applicationContext.filesDir, "vibeboard"), "share_id")

    @JvmStatic @Synchronized fun get(ctx: Context): String {
        val f = file(ctx)
        try { f.readText().trim().takeIf { HEX.matches(it) }?.let { return it } } catch (_: Throwable) {}
        return reset(ctx)
    }

    /** a new random identifier (the old one is gone) */
    @JvmStatic @Synchronized fun reset(ctx: Context): String {
        val b = ByteArray(8); SecureRandom().nextBytes(b)
        val id = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        try { val f = file(ctx); f.parentFile?.mkdirs(); f.writeText(id) } catch (_: Throwable) {}
        return id
    }

    @JvmStatic @Synchronized fun forget(ctx: Context) { try { file(ctx).delete() } catch (_: Throwable) {} }
}

/** Building the share export on the phone, writing it where the share sheet can read it, and the share intent. Nothing here sends anything: the person chooses the app that does. */
object ShareFiles {
    const val DIR = "share"
    const val MIME = "application/json"

    fun authority(ctx: Context): String = ctx.applicationContext.packageName + ".share"   // the manifest says ${applicationId}.share (the debug build has its own id, so the two can be installed together)

    private fun today(): Long = (System.currentTimeMillis() + TimeZone.getDefault().getOffset(System.currentTimeMillis())) / 86_400_000L

    /** the phone's part of the share document: identifier, week, Android version, coarse screen class and the app's version name (never the maker or the model) */
    fun env(ctx: Context): ShareExport.Env {
        val app = ctx.applicationContext
        val info = try { app.packageManager.getPackageInfo(app.packageName, 0) } catch (_: Throwable) { null }
        return ShareExport.Env(
            installId = ShareId.get(app), week = IsoWeek.of(today()), sdk = Build.VERSION.SDK_INT,
            screenClass = ShareExport.screenClass(app.resources.configuration.smallestScreenWidthDp),
            appVersion = info?.versionName ?: "", build = info?.let { PackageInfoCompat.getLongVersionCode(it).toInt() } ?: 0,
            choices = SettingsBlock.CHOICES,
        )
    }

    /** The share document of the data on the phone now. Call on a background thread. Null when collection is not set up. The stores are written first, as for the normal export. */
    fun build(ctx: Context): ShareExport.Result? {
        val buf = ByteArrayOutputStream(256 * 1024)
        val ok = try {
            SaveHub.flushAll("export")
            VbCollect.export(buf, emptyMap()) // no device name, no version: the share export names its own (ShareFiles.env)
        } catch (_: Throwable) { false }
        if (!ok) return null
        return try { ShareExport.build(InputStreamReader(GZIPInputStream(ByteArrayInputStream(buf.toByteArray()), 16 * 1024), Charsets.UTF_8).buffered(16 * 1024), env(ctx)) } catch (_: Throwable) { null }
    }

    /** writes [text] (the exact text that was shown) to the app's cache for the share sheet; older shares are removed */
    fun write(ctx: Context, text: String, week: Int): File {
        val dir = File(ctx.applicationContext.cacheDir, DIR)
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, "vibeboard-statistics-$week.json")
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    /** the share sheet's intent for [file]: a plain text file, read access for the app the person chooses, no other extra than the subject */
    fun intent(ctx: Context, file: File, title: String, subject: String): Intent {
        val uri = FileProvider.getUriForFile(ctx.applicationContext, authority(ctx), file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** one line about what a share intent carries, for the acceptance step through the hidden test hook (no text of the file, only its name, size and the intent's shape) */
    fun describeForTest(chooser: Intent, file: File, text: String): String {
        val send = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)
        val uri = send?.let { IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, android.net.Uri::class.java) }
        return "share action=${send?.action} type=${send?.type} scheme=${uri?.scheme} authority=${uri?.authority} name=${file.name} bytes=${file.length()} " +
            "grant=${if (send != null && (send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) 1 else 0} extras=${send?.extras?.keySet()?.sorted()?.joinToString(",")} " +
            "verify=${ShareExport.verify(text, SettingsBlock.CHOICES)}"
    }

    /** removes what a share left in the cache */
    fun clean(ctx: Context) { try { File(ctx.applicationContext.cacheDir, DIR).listFiles()?.forEach { it.delete() } } catch (_: Throwable) {} }
}
