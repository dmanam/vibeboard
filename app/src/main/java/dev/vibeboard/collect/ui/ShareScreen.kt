// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect.ui

import android.content.ActivityNotFoundException
import android.graphics.Typeface
import android.text.method.ScrollingMovementMethod
import android.widget.TextView
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.vibeboard.collect.ShareExport
import dev.vibeboard.collect.ShareFiles
import dev.vibeboard.collect.ShareId
import dev.vibeboard.collect.SettingsBlock
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.latin.R
import helium314.keyboard.settings.SearchSettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Share anonymous statistics with the developer" ([ShareExport]): says in plain words what the file holds and never holds, builds the file from the data on the
 * phone when the screen opens (a build is only a calculation: nothing is written or sent), lets the person read the exact text, and only on a tap on Share writes
 * that same text to the app's cache and hands it to Android's share sheet. The app has no internet permission: the person chooses the app that sends it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShareScreen(onClickBack: () -> Unit) {
    val ctx = LocalContext.current
    remember { VbCollect.init(ctx) } // the settings can be opened before the keyboard has ever been shown
    var reload by remember { mutableIntStateOf(0) }
    var showFile by remember { mutableStateOf(false) }
    val built by produceState<Built>(Built.Loading, reload) {
        value = Built.Loading
        value = withContext(Dispatchers.IO) {
            val r = try { ShareFiles.build(ctx) } catch (_: Throwable) { null }
            if (r == null) Built.Unavailable else if (!r.ok) Built.Failed else Built.Ready(r)
        }
    }
    val id = remember(reload) { ShareId.get(ctx) }
    SearchSettingsScreen(onClickBack = { if (showFile) showFile = false else onClickBack() }, title = stringResource(R.string.vb_share_title), settings = emptyList()) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            val b = built
            if (showFile && b is Built.Ready) {
                Column(Modifier.fillMaxSize().padding(innerPadding)) {
                    Text(stringResource(R.string.vb_share_view_title), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                    val fg = MaterialTheme.colorScheme.onSurface.toArgb()   // the text view does not take the Compose theme by itself (its default color was nearly the color of the page)
                    androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp)) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { c -> TextView(c).apply {
                                typeface = Typeface.MONOSPACE; textSize = 10f; movementMethod = ScrollingMovementMethod(); isVerticalScrollBarEnabled = true
                            } },
                            update = { tv -> tv.setTextColor(fg); if (tv.text.length != b.result.text.length) tv.text = b.result.text },
                        )
                    }
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(onClick = { showFile = false }) { Text(stringResource(R.string.vb_share_hide)) }
                        TextButton(onClick = { shareNow(ctx, b.result) }) { Text(stringResource(R.string.vb_share_send)) }
                    }
                }
            } else {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(innerPadding)) {
                    Text(stringResource(R.string.vb_share_intro), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.vb_share_contains_title), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.vb_share_contains), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.vb_share_never_title), Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.vb_share_never), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.vb_share_id_title), Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.vb_share_id_text, id), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when (b) {
                            Built.Loading -> stringResource(R.string.vb_share_preparing)
                            Built.Unavailable -> stringResource(R.string.vb_share_unavailable)
                            Built.Failed -> stringResource(R.string.vb_share_failed_check)
                            is Built.Ready -> stringResource(R.string.vb_share_summary_line, (b.result.text.length + 512) / 1024, b.result.dropped) + "\n" + stringResource(R.string.vb_share_left_out)
                        },
                        Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(enabled = b is Built.Ready, onClick = { showFile = true }) { Text(stringResource(R.string.vb_share_view)) }
                        TextButton(enabled = b is Built.Ready, onClick = { shareNow(ctx, (b as Built.Ready).result) }) { Text(stringResource(R.string.vb_share_send)) }
                        TextButton(onClick = { reload++ }) { Text(stringResource(R.string.vb_share_refresh)) }
                        TextButton(onClick = { ShareId.reset(ctx); reload++; Toast.makeText(ctx, R.string.vb_share_new_id_done, Toast.LENGTH_SHORT).show() }) { Text(stringResource(R.string.vb_share_new_id)) }
                    }
                }
            }
        }
    }
}

private sealed class Built {
    object Loading : Built()
    object Unavailable : Built()
    object Failed : Built()
    class Ready(val result: ShareExport.Result) : Built()
}

/** Writes the exact text that was shown and opens the share sheet. The text is checked against the allowlist once more first; a text that fails is not written. */
private fun shareNow(ctx: android.content.Context, r: ShareExport.Result) {
    if (!r.ok || ShareExport.verify(r.text, SettingsBlock.CHOICES) != 0) { Toast.makeText(ctx, R.string.vb_share_failed_check, Toast.LENGTH_LONG).show(); return }
    Thread {
        val file = try { ShareFiles.write(ctx, r.text, ShareFiles.env(ctx).week) } catch (_: Throwable) { null }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (file == null) { Toast.makeText(ctx, R.string.vb_data_export_failed, Toast.LENGTH_LONG).show(); return@post }
            val chooser = ShareFiles.intent(ctx, file, ctx.getString(R.string.vb_share_chooser), ctx.getString(R.string.vb_share_subject))
            if (dev.vibeboard.engine.TestHook.on) android.util.Log.d(dev.vibeboard.engine.TestHook.TAG, ShareFiles.describeForTest(chooser, file, r.text))   // the hidden test hook: the acceptance step reads it
            try { ctx.startActivity(chooser) }
            catch (_: ActivityNotFoundException) { Toast.makeText(ctx, R.string.vb_share_no_app, Toast.LENGTH_LONG).show() }
        }
    }.start()
}
