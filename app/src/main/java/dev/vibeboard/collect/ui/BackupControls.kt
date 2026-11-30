// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import dev.vibeboard.collect.LearnedBackup
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.SettingsWithoutKey
import helium314.keyboard.settings.preferences.BackupRestorePreference
import helium314.keyboard.settings.preferences.SwitchPreference

/**
 * The backup on the Vibeboard data screen: the switch for Android's own backup copy, and a row that opens the ONE backup ("Backup and restore", the same dialog as under
 * Advanced). There is no separate file or passphrase here any more; an older passphrase-protected file is restored through the one Restore button
 * ([restorePassphraseFile], asked for only when such a file is picked).
 */
@Composable
fun BackupControls() {
    val ctx = LocalContext.current
    SwitchPreference(stringResource(R.string.vb_backup_title), key = LearnedBackup.PREF, default = LearnedBackup.DEFAULT,
        description = stringResource(R.string.vb_backup_summary))
    val oneBackup = remember { Setting(ctx, SettingsWithoutKey.BACKUP_RESTORE, R.string.backup_restore_title, R.string.vb_backup_one_summary) { } }
    BackupRestorePreference(oneBackup)
}

private fun onMain(block: () -> Unit) { android.os.Handler(android.os.Looper.getMainLooper()).post(block) }

/**
 * Restores an older passphrase-protected backup file ([uri], recognized by [BackupFile.kindOf]) with [pass]: the learned data is MERGED into what is on this phone (nothing
 * already here is overwritten). The passphrase lives only in the dialog while it is typed and in the thread that uses it; it is wiped when done. Says the result in a toast.
 */
fun restorePassphraseFile(ctx: android.content.Context, uri: Uri, pass: CharArray) {
    Thread {
        val result = try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.size > 64 * 1024 * 1024) VbCollect.BackupResult.DAMAGED else VbCollect.importBackupFile(bytes, pass)
        } catch (_: Throwable) { VbCollect.BackupResult.FAILED }
        pass.fill(' ')
        onMain {
            Toast.makeText(ctx, when (result) {
                VbCollect.BackupResult.OK -> R.string.vb_backup_imported
                VbCollect.BackupResult.NOT_READY -> R.string.vb_backup_not_ready
                VbCollect.BackupResult.DAMAGED -> R.string.vb_backup_damaged
                VbCollect.BackupResult.WRONG_PASSPHRASE -> R.string.vb_backup_wrong
                VbCollect.BackupResult.FAILED -> R.string.vb_backup_failed
            }, Toast.LENGTH_LONG).show()
        }
    }.start()
}

@Composable
internal fun PassphraseDialog(onCancel: () -> Unit, onOk: (CharArray) -> Unit) {
    var a by remember { mutableStateOf("") }
    val valid = a.isNotEmpty()   // an older file was made with a passphrase of at least 8 characters; a wrong one is reported after the attempt, nothing changes
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.vb_backup_pass_title)) },
        text = {
            Column {
                Text(stringResource(R.string.vb_backup_pass_text), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(a, { a = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    label = { Text(stringResource(R.string.vb_backup_pass_title)) })
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onOk(a.toCharArray()) }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) } },
    )
}

/** The setup wizard's paragraph about learned data, with the switch (on by default) right there. */
@Composable
fun BackupSetupRow(background: Color) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var on by remember { mutableStateOf(prefs.getBoolean(LearnedBackup.PREF, LearnedBackup.DEFAULT)) }
    Spacer(Modifier.height(4.dp))
    Column(Modifier.fillMaxWidth().background(background).padding(16.dp)) {
        Text(stringResource(R.string.vb_backup_setup_title))
        Text(stringResource(R.string.vb_backup_setup_text), style = MaterialTheme.typography.bodyLarge)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.vb_backup_title), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(checked = on, onCheckedChange = { on = it; prefs.edit { putBoolean(LearnedBackup.PREF, it) } })
        }
    }
}
