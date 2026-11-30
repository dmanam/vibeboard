// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.vibeboard.personal.LearnedEntries
import dev.vibeboard.personal.LearnedItem
import dev.vibeboard.personal.LearnedKind
import helium314.keyboard.latin.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "What the keyboard has learned" (Your data and privacy): the entries of the personal store (words, tokens after a sign, addresses), the learned capitals and the learned
 * corrections, by kind with the number of each, searchable, each with "Forget". Read on a background thread; shown on this device only; no new data is stored.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LearnedListDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val loaded by produceState<List<LearnedItem>?>(null) { value = withContext(Dispatchers.IO) { LearnedEntries.load(ctx.applicationContext) } }
    var gone by remember { mutableStateOf(setOf<LearnedItem>()) }
    var query by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(LearnedKind.WORDS) }
    val items = loaded?.filter { it !in gone }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.vb_learned_list_title)) },
        text = {
            Column {
                if (items == null) { Text(stringResource(R.string.vb_learned_list_loading)); return@Column }
                Text(stringResource(R.string.vb_learned_list_intro), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    label = { Text(stringResource(R.string.vb_learned_list_search)) })
                val counts = LearnedEntries.counts(items, query)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (k in LearnedKind.values()) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text("${kindName(k)} ${counts[k] ?: 0}") })
                }
                val shown = LearnedEntries.filter(items, kind, query)
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp)) {
                    if (shown.isEmpty()) Text(stringResource(R.string.vb_learned_list_none))
                    for (i in shown.take(LearnedEntries.SHOWN)) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(i.text, style = MaterialTheme.typography.bodyLarge)
                            val d = detailOf(i)
                            if (d != null) Text(d, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { LearnedEntries.forget(ctx.applicationContext, i); gone = gone + i }) { Text(stringResource(R.string.vb_learned_list_forget)) }
                    }
                    if (shown.size > LearnedEntries.SHOWN) Text(stringResource(R.string.vb_learned_list_more, LearnedEntries.SHOWN, shown.size), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(android.R.string.ok)) } },
    )
}

@Composable
private fun kindName(k: LearnedKind): String = stringResource(when (k) {
    LearnedKind.WORDS -> R.string.vb_learned_kind_words
    LearnedKind.CAPITALS -> R.string.vb_learned_kind_capitals
    LearnedKind.SIGNS -> R.string.vb_learned_kind_signs
    LearnedKind.ADDRESSES -> R.string.vb_learned_kind_addresses
    LearnedKind.CORRECTIONS -> R.string.vb_learned_kind_corrections
    LearnedKind.HISTORY -> R.string.vb_learned_kind_history
})

@Composable
private fun detailOf(i: LearnedItem): String? = when (i.kind) {
    LearnedKind.WORDS -> if (i.detail.endsWith("*")) stringResource(R.string.vb_learned_detail_once, i.detail.removeSuffix(" *")) else stringResource(R.string.vb_learned_detail_uses, i.detail)
    LearnedKind.CORRECTIONS -> if (i.detail == dev.vibeboard.personal.LearnedEntries.SWIPED) stringResource(R.string.vb_learned_corrections_swiped) else null
    LearnedKind.HISTORY -> i.detail.toLongOrNull()?.let { stringResource(R.string.vb_learned_detail_last_used, java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(it * 1000L))) }
    else -> null
}
