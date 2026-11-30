// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.personal

import android.content.Context
import dev.vibeboard.engine.personal.PersonalModel
import dev.vibeboard.typing.CorrStore
import dev.vibeboard.typing.CorrectionModel
import dev.vibeboard.typing.LearnedCapitals
import dev.vibeboard.typing.LearnedCorrections
import java.util.Locale

/** The kinds of what the keyboard keeps about the user's writing, as the list on the data screen groups them. */
enum class LearnedKind { WORDS, CAPITALS, SIGNS, ADDRESSES, CORRECTIONS, HISTORY }

/**
 * One learned entry as the list shows it: [text] (what is searched and shown), [detail] (a short second line: uses, the learned form, the correction), and what is
 * needed to forget it ([sign] and [name] for a token after a sign or an address, [payload] for a correction pair).
 */
class LearnedItem(val kind: LearnedKind, val text: String, val detail: String, val sign: Char = '\u0000', val name: String = "", val payload: Any? = null)

/**
 * "What the keyboard has learned" (Your data and privacy): every entry of the personal store (words, tokens after a sign, addresses), the learned capitals, the
 * learned corrections and the words of HeliBoard's typing history (all languages), listed so that single entries can be searched and forgotten. Nothing new is stored: the lists are read from the existing stores, on a background
 * thread, and are shown on this device only (never exported, never logged). The stores keep nothing from private fields, so nothing from them can be listed.
 */
object LearnedEntries {
    /** most entries of a kind that the list draws at once (search narrows it) */
    const val SHOWN = 150
    /** the detail of a pair of swiped words */
    const val SWIPED = "swiped"

    /** Reads all entries (a background thread: it waits for a store write to finish). The personal store is listed only while its switch is on and its file was read. */
    @JvmStatic fun load(ctx: Context): List<LearnedItem> {
        val out = ArrayList<LearnedItem>()
        try { for ((w, uses, known) in VbPersonal.listWords().sortedWith(compareByDescending<Triple<String, Int, Boolean>> { it.third }.thenByDescending { it.second }.thenBy { it.first })) out.add(LearnedItem(LearnedKind.WORDS, w, "$uses${if (known) "" else " *"}", name = w)) } catch (_: Throwable) {}
        try { for ((w, form) in LearnedCapitals.learnedList().sortedBy { it.first }) out.add(LearnedItem(LearnedKind.CAPITALS, form, "", name = w)) } catch (_: Throwable) {}
        try {
            for (sign in PersonalModel.SIGILS) for ((n, f) in VbPersonal.listTokens(sign).sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first }))
                out.add(LearnedItem(LearnedKind.SIGNS, sign + n, "$f", sign = sign, name = n))
        } catch (_: Throwable) {}
        try { for ((a, f) in VbPersonal.listTokens(PersonalModel.ADDRESS_PREFIX[0]).sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })) out.add(LearnedItem(LearnedKind.ADDRESSES, a, "$f", sign = PersonalModel.ADDRESS_PREFIX[0], name = a)) } catch (_: Throwable) {}
        try {
            CorrStore.init(ctx)
            for (p in (LearnedCorrections.pairs() + LearnedCorrections.swipePairs()).sortedBy { it.typed }) out.add(LearnedItem(LearnedKind.CORRECTIONS, "${p.typed} → ${p.word}", if (p.swiped) SWIPED else "", payload = p))
        } catch (_: Throwable) {}
        // HeliBoard's typing history (plain files, one dictionary per language): the words it kept, with the time each was last used (seconds, "" if unknown)
        try { for (h in InheritedData.listHistory(ctx).sortedBy { it.word.lowercase(Locale.ROOT) }) out.add(LearnedItem(LearnedKind.HISTORY, h.word, if (h.seconds > 0) h.seconds.toString() else "", name = h.word)) } catch (_: Throwable) {}
        return out
    }

    /** Forgets one entry from its store (the stores write the change themselves, soon). */
    @JvmStatic fun forget(ctx: Context, item: LearnedItem) {
        when (item.kind) {
            LearnedKind.WORDS -> { VbPersonal.removeWord(item.name); InheritedData.forgetHistoryWord(ctx, item.name) } // the history keeps the word too: it goes from both
            LearnedKind.HISTORY -> InheritedData.forgetHistoryWord(ctx, item.name)
            LearnedKind.CAPITALS -> LearnedCapitals.forgetOne(item.name)
            LearnedKind.SIGNS, LearnedKind.ADDRESSES -> VbPersonal.forgetToken(item.sign, item.name)
            LearnedKind.CORRECTIONS -> (item.payload as? CorrectionModel.Pair)?.let { LearnedCorrections.forget(it) }
        }
    }

    /** whether [item] matches the search text [query] (case-insensitive, any part of the text; an empty query matches everything) */
    fun matches(item: LearnedItem, query: String): Boolean = query.isBlank() || item.text.lowercase(Locale.ROOT).contains(query.trim().lowercase(Locale.ROOT))

    /** the number of entries of each kind that match [query] */
    fun counts(items: List<LearnedItem>, query: String): Map<LearnedKind, Int> {
        val m = LinkedHashMap<LearnedKind, Int>()
        for (k in LearnedKind.values()) m[k] = 0
        for (i in items) if (matches(i, query)) m[i.kind] = (m[i.kind] ?: 0) + 1
        return m
    }

    /** the entries of [kind] that match [query], in list order */
    fun filter(items: List<LearnedItem>, kind: LearnedKind, query: String): List<LearnedItem> = items.filter { it.kind == kind && matches(it, query) }
}
