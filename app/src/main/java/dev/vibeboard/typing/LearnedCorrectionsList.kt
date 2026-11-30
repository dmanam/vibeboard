// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.R
import helium314.keyboard.settings.dialogs.ThreeButtonAlertDialog
import helium314.keyboard.settings.preferences.Preference
import java.util.Locale

/**
 * "Learned corrections" on the Text correction screen: the number of pairs; a tap opens the list with "Forget" for each entry and "Forget all": the
 * pairs (typed -> corrected, taught by hand or not, state and counts), the corrections blocked and the strings kept as typed on the correction log's
 * review screen. They are shown only here, on the device.
 */
@Composable
fun LearnedCorrectionsList(title: String) {
    val ctx = LocalContext.current
    remember { CorrStore.init(ctx) } // read in the background if the keyboard has not done it yet
    var show by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    var ask by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) } // vibeboard: what to forget, asked first (a sentence and the action)
    val count = remember(version, show) { LearnedCorrections.pairCount() + LearnedCorrections.swipePairs().size }
    val auto = remember(version, show) { LearnedCorrections.automaticCount() + LearnedCorrections.swipePairs().count { LearnedCorrections.statusOf(it) >= 2 } }
    val blockedN = remember(version, show) { LearnedCorrections.blockedCount() }
    val protectedN = remember(version, show) { LearnedCorrections.protectedCount() }
    Preference(
        name = title,
        description = if (blockedN + protectedN == 0) stringResource(R.string.vb_learned_corrections_list_summary, count, auto)
            else stringResource(R.string.vb_learned_corrections_list_summary_taught, count, auto, blockedN, protectedN),
        onClick = { show = true },
    )
    if (!show) return
    val pairs = remember(version) { LearnedCorrections.pairs() + LearnedCorrections.swipePairs() }
    val blocked = remember(version) { LearnedCorrections.blockedPairs() }
    val protectedWords = remember(version) { LearnedCorrections.protectedWords() }
    val nothing = pairs.isEmpty() && blocked.isEmpty() && protectedWords.isEmpty()
    val allMsg = stringResource(R.string.vb_learned_corrections_forget_all_confirm, pairs.size, blocked.size, protectedWords.size)
    val oneFmt = stringResource(R.string.vb_learned_corrections_forget_one_confirm)
    ThreeButtonAlertDialog(
        onDismissRequest = { show = false },
        onConfirmed = { show = false },
        title = { Text(title) },
        scrollContent = true,
        cancelButtonText = stringResource(android.R.string.ok),
        confirmButtonText = null,
        neutralButtonText = if (nothing) null else stringResource(R.string.vb_learned_corrections_forget_all),
        onNeutral = { ask = allMsg to { LearnedCorrections.forgetAll() } },
        content = {
            Column {
                if (nothing) Text(stringResource(R.string.vb_learned_corrections_none))
                if (pairs.isNotEmpty() && (blocked.isNotEmpty() || protectedWords.isNotEmpty()))
                    Text(stringResource(R.string.vb_learned_corrections_pairs_title), style = MaterialTheme.typography.titleSmall)
                for (p in pairs) {
                    val state = when (LearnedCorrections.statusOf(p)) {
                        3 -> R.string.vb_learned_corrections_auto
                        2 -> R.string.vb_learned_corrections_auto_start
                        1 -> R.string.vb_learned_corrections_offered
                        else -> R.string.vb_learned_corrections_inactive
                    }
                    ForgetRow("${p.typed} → ${p.word}", (if (p.taught) stringResource(R.string.vb_learned_corrections_taught) + " · " else "") +
                        (if (p.swiped) stringResource(R.string.vb_learned_corrections_swiped) + " · " else "") +
                        stringResource(state) + " · " + stringResource(R.string.vb_learned_corrections_counts, fmt(p.correctedTotal), fmt(p.leftTotal))) {
                        ask = String.format(oneFmt, "${p.typed} → ${p.word}") to { LearnedCorrections.forget(p) }
                    }
                }
                if (blocked.isNotEmpty()) Text(stringResource(R.string.vb_learned_corrections_blocked_title), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 8.dp))
                for ((t, w) in blocked) ForgetRow("$t → $w", null) { ask = String.format(oneFmt, "$t → $w") to { LearnedCorrections.unblock(t, w) } }
                if (protectedWords.isNotEmpty()) Text(stringResource(R.string.vb_learned_corrections_protected_title), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 8.dp))
                for (x in protectedWords) ForgetRow(x, null) { ask = String.format(oneFmt, x) to { LearnedCorrections.unprotect(x) } }
            }
        },
    )
    ask?.let { (message, action) ->
        AlertDialog(
            onDismissRequest = { ask = null },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { ask = null; action(); version++ }) { Text(stringResource(R.string.vb_personal_delete)) } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun ForgetRow(main: String, sub: String?, onForget: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(main, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onForget) { Text(stringResource(R.string.vb_learned_corrections_forget)) }
    }
}

private fun fmt(v: Double) = if (v >= 10) String.format(Locale.ROOT, "%.0f", v) else String.format(Locale.ROOT, "%.1f", v)
