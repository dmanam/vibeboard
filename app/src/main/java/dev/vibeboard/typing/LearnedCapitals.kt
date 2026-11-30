// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import android.content.Context
import android.os.SystemClock
import dev.vibeboard.collect.BackupTransport
import dev.vibeboard.collect.KeystoreCipher
import dev.vibeboard.collect.LearnedBackup
import dev.vibeboard.collect.SecureStore
import dev.vibeboard.collect.StorePayload
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.latin.CapsMode
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Learned capitals: a word the user keeps typing with capitals (GPU, NASA, iPhone, a name) comes out in that form even
 * when it is typed in lower case; everything else stays lower case.
 *
 * Only words that have been typed with a capital have an entry. An entry is the last [WINDOW] observations of the word:
 * the case form the user typed, or lower case. A form is learned when it was typed at least [MIN_USES] times within the
 * window and the recency weighted share of it is a strict majority (see [learnedOf]). The data lives on the device only
 * (see [CapsStore]); it is never exported and never written to a log.
 */
object LearnedCapitals {
    const val MIN_USES = 3
    const val WINDOW = 12
    const val DECAY = 0.8
    const val MAX_ENTRIES = 3000
    /**
     * A word typed both ways: with this many lower-case observations in its window (the user's own lower-case typing, a restored form counting twice) its
     * learned form is no longer applied automatically but offered in the strip ([offeredFor]). A word with one habit (GPU, a name) has at most one.
     */
    const val MIXED_LOWER = 2

    /** what is observed when a word is committed */
    sealed class Obs {
        /** the word was typed in lower case */
        object Lower : Obs()
        /** nothing to learn from this use (a capital that a sentence start or the keyboard put there) */
        object Neutral : Obs()
        class Capital(val form: String) : Obs()
    }

    val model = CapsModel()

    /** the form the user's lower-case typing of [word] comes out in, or null (it stays as it is) */
    @JvmStatic fun formFor(word: String): String? = if (word.length < 2) null else model.learnedForm(word) ?: pluralOf(word)

    /**
     * The form of a lower-case hyphen compound ("zkq-based", "non-zkq", "zkq-to-zkq"; [dev.vibeboard.engine.decode.Compounds.parts]) in which each side has its
     * learned form ([formFor]: the learned capitals with their mixed-case rule, and the acronym plural "zkqs" -> "ZKQs"): "ZKQ-based", "non-ZKQ", "ZKQ-to-ZKQ". A side
     * without a learned form is untouched; null when no side has one (or [word] is no compound). A side the user wrote with a capital never gets here
     * (callers skip words with capitals).
     */
    @JvmStatic fun compoundFormFor(word: String): String? {
        val parts = dev.vibeboard.engine.decode.Compounds.parts(word) ?: return null
        var changed = false
        val out = parts.map { p -> val f = if (p.length < 2) null else formFor(p)?.takeIf { it != p }; if (f != null) changed = true; f ?: p }
        return if (changed) out.joinToString("-") else null
    }

    /**
     * Whether a lower-case string is a word of the keyboard's main dictionary in that spelling ("its", "ids"; not "gps", which the dictionary lists only as
     * "GPS"). Set by the keyboard (Suggest); until then every string counts as a word, so no plural form is made.
     */
    @Volatile @JvmField var isDictionaryWord: (String) -> Boolean = { true }

    /**
     * Plurals and possessives of learned acronyms (docs/engine-decoder.md, section "Acronym plurals"): [word] typed in lower case as an all-capitals
     * learned form followed by "s", "'s" or "’s" comes out as that form with the ending as typed ("llms" -> "LLMs", "llm's" -> "LLM's" once "LLM" is
     * learned), without the plural being learned on its own. Null (no form) when:
     *  - [word] has its own entry: its own learned form is used by [formFor] before this; an entry without one whose recency-weighted majority is lower case
     *    means the user's own use keeps it in lower case;
     *  - the lower-case string is a word of the main dictionary ([isDictionaryWord]): "its" is never "ITs" because "IT" is learned;
     *  - the base is not learned in capitals only (two letters or more, none lower case): a learned name ("Paris") makes no plural.
     */
    @JvmStatic fun pluralOf(word: String, automatic: Boolean = true): String? {
        if (word.any { it.isUpperCase() }) return null
        val ending = when {
            word.endsWith("'s") || word.endsWith("’s") -> word.takeLast(2)
            word.endsWith("s") -> "s"
            else -> return null
        }
        val base = word.dropLast(ending.length)
        if (base.length < 2 || !base.all { it.isLetter() }) return null
        val form = (if (automatic) model.learnedForm(base) else model.learnedAnyForm(base)) ?: return null
        if (!dev.vibeboard.engine.decode.PhoneLexicon.isAcronymForm(form) || !form.all { it.isLetter() }) return null
        if (model.mostlyLower(word)) return null
        if (try { isDictionaryWord(word) } catch (_: Throwable) { true }) return null
        return form + ending
    }

    /** whether [word] (any case) has a learned form that is all capitals and applied (GPU), for "Trust taps more in acronyms" */
    @JvmStatic fun isAllCapsLearned(word: String): Boolean = word.length >= 2 && model.isAllCapsLearned(word)

    /** the number of learned words (words with a form that is applied now), for the settings screen */
    @JvmStatic fun learnedCount(): Int = model.learnedCount()

    /** all stored words, learned or not */
    @JvmStatic fun entryCount(): Int = model.size()

    /** the words with a learned capital form: (word in lower case, form), for the list on the data screen */
    @JvmStatic fun learnedList(): List<kotlin.Pair<String, String>> = model.learnedList()

    /** forgets the entry of [word] (the list on the data screen) */
    @JvmStatic fun forgetOne(word: String) { if (model.remove(word)) CapsStore.changed() }

    /** forgets everything, in memory and on disk */
    @JvmStatic fun forget() {
        model.clear()
        CapsStore.erase()
    }

    private fun isWordChar(c: Char) = c.isLetter() || c == '\'' || c == '’' || c == '-'

    /**
     * What typing [typed] means for the learning, or null if the word is no candidate (one letter, digits, other characters).
     * [mode] is the shift state at the start of the word; [sentenceStart] whether a sentence starts where the word does (true
     * when unknown: a capital at a sentence start says nothing about the word).
     */
    fun classify(typed: String, mode: CapsMode, sentenceStart: () -> Boolean): Obs? {
        if (typed.length < 2 || !typed.all(::isWordChar) || typed.count { it.isLetter() } < 2) return null
        // a field that forces capitals (all-caps input type) is not the user's choice of case: nothing typed there is evidence
        if (mode == CapsMode.AUTO_LOCKED) return Obs.Neutral
        val letters = typed.filter { it.isLetter() }
        if (letters.none { it.isUpperCase() }) return Obs.Lower
        val locked = mode == CapsMode.MANUAL_LOCKED // Caps Lock the user switched on
        if (letters.all { it.isUpperCase() }) return Obs.Capital(typed) // all caps counts wherever and however it was typed
        if (locked) return null // Caps Lock says nothing about a mixed form
        val titleShape = letters[0].isUpperCase() && letters.drop(1).none { it.isUpperCase() }
        if (!titleShape) return Obs.Capital(typed) // a capital inside the word: iPhone, McDonald, eBay
        // Title form: evidence only where no sentence starts, and not where the keyboard capitalized
        if (mode == CapsMode.AUTO || sentenceStart()) return Obs.Neutral
        return Obs.Capital(typed)
    }

    /**
     * Whether a sentence starts after [before] (the text in front of the word): at the start of the field or of a line, or after
     * . ! ? … (opening quotes and brackets in between do not matter).
     */
    @JvmStatic fun isSentenceStart(before: CharSequence): Boolean {
        var i = before.length
        var newline = false
        fun skipSpace() { while (i > 0 && before[i - 1].isWhitespace()) { if (before[i - 1] == '\n') newline = true; i-- } }
        skipSpace()
        while (i > 0 && before[i - 1] in OPENERS) { i--; skipSpace() }
        return i == 0 || newline || before[i - 1] in ENDERS
    }
    private const val OPENERS = "\"'([{«“‘¿¡"
    private const val ENDERS = ".!?…"

    /** the text in front of [typed] when [beforeCursor] is the text in front of the cursor and ends with it; null if that cannot be told */
    private fun textBeforeWord(beforeCursor: CharSequence?, typed: String): CharSequence? =
        if (beforeCursor != null && beforeCursor.length >= typed.length && beforeCursor.endsWith(typed)) beforeCursor.subSequence(0, beforeCursor.length - typed.length) else null

    /**
     * A word has been committed. Called by InputLogic where the history dictionary would learn the word (not in password,
     * incognito or no-learning fields, not with personalized dictionaries off, not for gestures), with the word as it was
     * committed ([chosen]), as it was typed ([typed], empty if it was not typed) and the shift state at its start.
     * [textBeforeCursor] is asked only when needed.
     */
    @JvmStatic fun onCommit(vb: VbTypingSettings, chosen: String, typed: String, mode: CapsMode?, textBeforeCursor: (Int) -> CharSequence?) {
        if (!vb.learnedCapitals || typed.isEmpty() || !dev.vibeboard.collect.Keep.allowed()) return // nothing is learned in a private field
        val changed = observe(chosen, typed, mode ?: CapsMode.OFF, vb.learnedCapitalsActive) { // the shift state is unknown for a word that did not start with a letter key
            val before = textBeforeWord(textBeforeCursor(typed.length + 40), typed)
            before == null || isSentenceStart(before)
        }
        if (changed) CapsStore.changed()
    }

    /** the part of [onCommit] without settings and editor: true if the model changed */
    fun observe(chosen: String, typed: String, mode: CapsMode, formsApply: Boolean = true, sentenceStart: () -> Boolean): Boolean {
        // only what the user typed is evidence: a correction or a tapped suggestion (including a learned form that was applied) is neutral
        if (chosen != typed) return model.touch(chosen)
        return when (val obs = classify(typed, mode, sentenceStart)) {
            null -> false
            Obs.Neutral -> model.touch(typed)
            Obs.Lower -> {
                // a hyphen compound is observed side by side: each side is a word of its own (undoing the form of a compound is a lower-case use of its sides)
                val vbParts = dev.vibeboard.engine.decode.Compounds.parts(typed)
                if (vbParts != null) return observeSides(vbParts, formsApply && compoundFormFor(typed) != null)
                // a lower-case word that had an automatic form and was committed in lower case all the same: the user undid the form (restored the typed
                // word): strong evidence, two lower-case observations
                val rejected = formsApply && formFor(typed) != null
                // a lower-case plural of a learned acronym is remembered too: the user's own lower-case use of it can then keep it as typed ([pluralOf])
                val c = model.observe(typed, "", createIfMissing = pluralOf(typed) != null)
                if (rejected) model.observe(typed, "", createIfMissing = false)
                c
            }
            is Obs.Capital -> model.observe(typed, obs.form, createIfMissing = true)
        }
    }

    private fun observeSides(parts: List<String>, rejected: Boolean): Boolean {
        var c = false
        for (p in parts) {
            if (p.length < 2 || !p.all { it.isLetter() || it == '\'' || it == '’' }) continue
            val hadForm = formFor(p) != null
            c = model.observe(p, "", createIfMissing = pluralOf(p) != null) or c
            if (rejected && hadForm) c = model.observe(p, "", createIfMissing = false) or c   // the form was undone: two lower-case uses, as for a word alone
        }
        return c
    }

    /**
     * A learned form that is not automatic because the user demonstrably types the word both ways ([MIXED_LOWER] lower-case observations or more in its
     * window): it is offered in the strip instead (Suggest), null otherwise. The same for the plural of such an acronym.
     */
    @JvmStatic fun offeredFor(word: String): String? {
        if (word.length < 2 || formFor(word) != null || word.any { it.isUpperCase() }) return null
        return model.learnedAnyForm(word) ?: pluralOf(word, automatic = false)
    }

    internal fun learnedOf(observations: List<String>): String? {
        // newest observation last; weight 1 for the newest, DECAY less for each older one
        val weight = HashMap<String, Double>()
        val uses = HashMap<String, Int>()
        var w = 1.0
        var total = 0.0
        for (i in observations.indices.reversed()) {
            val form = observations[i]
            weight[form] = (weight[form] ?: 0.0) + w
            uses[form] = (uses[form] ?: 0) + 1
            total += w
            w *= DECAY
        }
        val best = weight.entries.filter { it.key.isNotEmpty() && (uses[it.key] ?: 0) >= MIN_USES }.maxByOrNull { it.value } ?: return null
        return if (best.value * 2 > total) best.key else null
    }

    /**
     * The entries, least recently used first. Persisted as text (gzip, inside [SecureStore]): a header line, then one line
     * per word: the folded word and its observations, tab separated, "~" for lower case.
     */
    class CapsModel : StorePayload {
        private class Entry(val obs: ArrayList<String>) { var learned: String? = null }

        private val entries = LinkedHashMap<String, Entry>()
        private var changes = 0L

        private fun key(word: String) = word.lowercase(Locale.ROOT)

        /** the automatic form of [word]: its learned form unless the window also holds [MIXED_LOWER] lower-case observations or more */
        @Synchronized fun learnedForm(word: String): String? = entries[key(word)]?.takeIf { e -> e.obs.count { it.isEmpty() } < MIXED_LOWER }?.learned

        /** the learned form of [word], automatic or not */
        @Synchronized fun learnedAnyForm(word: String): String? = entries[key(word)]?.learned

        /** whether [word] has an entry whose observations are, recency weighted, mostly lower case (strictly more than half) */
        @Synchronized fun mostlyLower(word: String): Boolean {
            val e = entries[key(word)] ?: return false
            var w = 1.0; var lower = 0.0; var total = 0.0
            for (i in e.obs.indices.reversed()) { if (e.obs[i].isEmpty()) lower += w; total += w; w *= DECAY }
            return lower * 2 > total
        }

        /** the learned words whose applied form is all capitals (two letters or more), lower case; rebuilt when the store changed ("Trust taps more in acronyms") */
        private var capsWords: List<String> = emptyList()
        private var capsWordsAt = -1L
        @Synchronized private fun allCapsWords(): List<String> {
            if (capsWordsAt != changes) {
                capsWords = entries.entries.mapNotNull { (k, e) -> if (e.obs.count { it.isEmpty() } < MIXED_LOWER && e.learned?.let { f -> dev.vibeboard.engine.decode.PhoneLexicon.isAcronymForm(f) } == true) k else null }
                capsWordsAt = changes
            }
            return capsWords
        }
        /** whether a learned all-capitals word (applied form) starts with [prefix] and is longer than it ([prefix] in lower case) */
        @Synchronized fun hasAllCapsStartingWith(prefix: String): Boolean = prefix.isNotEmpty() && allCapsWords().any { it.length > prefix.length && it.startsWith(prefix) }
        /** whether [word]'s applied learned form is all capitals */
        @Synchronized fun isAllCapsLearned(word: String): Boolean = learnedForm(word)?.let { dev.vibeboard.engine.decode.PhoneLexicon.isAcronymForm(it) } == true

        @Synchronized fun learnedCount() = entries.values.count { it.learned != null }
        @Synchronized fun learnedList(): List<kotlin.Pair<String, String>> = entries.entries.mapNotNull { (k, e) -> e.learned?.let { k to it } }
        @Synchronized fun remove(word: String): Boolean { val r = entries.remove(key(word)) != null; if (r) changes++; return r }
        @Synchronized fun size() = entries.size

        /** [form]: the form typed, "" for lower case. True if something changed. */
        @Synchronized fun observe(word: String, form: String, createIfMissing: Boolean): Boolean {
            val k = key(word)
            var e = entries.remove(k) // goes to the end: most recently used
            if (e == null) {
                if (!createIfMissing) return false
                e = Entry(ArrayList())
            }
            e.obs.add(form)
            while (e.obs.size > WINDOW) e.obs.removeAt(0)
            e.learned = learnedOf(e.obs)
            entries[k] = e
            while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
            changes++
            return true
        }

        /** the word was used without being evidence: it only counts as recently used */
        @Synchronized fun touch(word: String): Boolean {
            val k = key(word)
            if (entries.size < 2 || k !in entries || entries.keys.last() == k) return false
            val e = entries.remove(k) ?: return false
            entries[k] = e
            changes++
            return true
        }

        override fun changeCount() = changes

        @Synchronized override fun clear() { entries.clear(); changes++ }

        @Synchronized override fun encode(): ByteArray {
            val sb = StringBuilder(HEADER).append('\n')
            for ((k, e) in entries) {
                sb.append(k)
                for (o in e.obs) sb.append('\t').append(if (o.isEmpty()) LOWER_MARK else o)
                sb.append('\n')
            }
            return SecureStore.gzip(sb.toString().toByteArray(Charsets.UTF_8))
        }

        @Synchronized override fun mergeOlder(bytes: ByteArray): Boolean {
            val lines = try { String(SecureStore.gunzip(bytes), Charsets.UTF_8).split('\n') } catch (_: Exception) { return false }
            if (lines.firstOrNull() != HEADER) return false
            val disk = LinkedHashMap<String, Entry>()
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val parts = line.split('\t')
                if (parts.size < 2) continue
                disk[parts[0]] = Entry(ArrayList(parts.drop(1).map { if (it == LOWER_MARK) "" else it }.takeLast(WINDOW)))
            }
            val merged = LinkedHashMap<String, Entry>()
            for ((k, e) in disk) if (k !in entries) merged[k] = e
            for ((k, e) in entries) {
                disk[k]?.let { d -> e.obs.addAll(0, d.obs); while (e.obs.size > WINDOW) e.obs.removeAt(0) }
                merged[k] = e
            }
            entries.clear(); entries.putAll(merged)
            while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
            for (e in entries.values) e.learned = learnedOf(e.obs)
            changes++ // an import (backup copy, backup file) has to be saved
            return true
        }

        /** the same text as the store's file: what the backup copy and the backup file carry */
        override fun encodeForTransport(): ByteArray = encode()

        private companion object {
            const val HEADER = "VBCAPS1"
            const val LOWER_MARK = "~"
        }
    }
}

/**
 * The learned capitals on disk: an encrypted file of its own (files/vibeboard/caps.bin, inside the folder that is excluded
 * from backup and device transfer), with its own keys. Never part of the export. Loaded and saved on a background thread.
 */
object CapsStore {
    private class Rt(val app: Context) {
        private var storeObj: SecureStore? = null
        @Synchronized fun store(): SecureStore = storeObj ?: SecureStore(File(VbCollect.credentialFilesDir(app), "vibeboard/caps.bin"),
            KeystoreCipher(app, "vb_caps_v1", "vb_caps_open_v1"), LearnedCapitals.model, { SystemClock.uptimeMillis() },
            { !KeystoreCipher.isDeviceLocked(app) }).also { storeObj = it }
        @Volatile var saveScheduled = false
    }

    @Volatile private var rt: Rt? = null
    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-caps").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }
    }

    /** Call once when the input method service is created. Cheap: the stored words are read later on a background thread. */
    @JvmStatic fun init(context: Context) {
        val app = context.applicationContext
        if (rt?.app === app) return
        val r = Rt(app)
        rt = r
        executor.execute {
            try { r.store().load() } catch (_: Throwable) {}
            try { LearnedBackup.of(app).afterLoad(BackupTransport.Part.CAPS, r.store()) } catch (_: Throwable) {} // vibeboard: a restored copy is merged now
        }
    }

    /** The backup switch changed: the copy of the capitals is written or deleted. */
    @JvmStatic fun backupPrefChanged() {
        val r = rt ?: return
        executor.execute { try { LearnedBackup.of(r.app).sync(BackupTransport.Part.CAPS, r.store()) } catch (_: Throwable) {} }
    }

    /** The learned capitals for the backup file (null if the file could not be read yet, so that it never holds a partial list). */
    @JvmStatic fun transportBytes(): ByteArray? = try { rt?.store()?.let { if (it.load() == SecureStore.State.READY) it.transportBytes() else null } } catch (_: Throwable) { null }

    @JvmStatic fun canImport(): Boolean = try { rt?.store()?.load() == SecureStore.State.READY } catch (_: Throwable) { false }

    @JvmStatic fun importOlder(bytes: ByteArray): SecureStore.ImportResult = try {
        rt?.store()?.let { if (it.load() == SecureStore.State.READY) it.importOlder(bytes) else SecureStore.ImportResult.NOT_READY } ?: SecureStore.ImportResult.NOT_READY
    } catch (_: Throwable) { SecureStore.ImportResult.NOT_READY }

    /** The words changed: saved a little later (once for a burst of changes). */
    @JvmStatic fun changed() {
        val r = rt ?: return
        // written by the one writer ([dev.vibeboard.collect.SaveHub]) on this store's own thread, soon (what the user taught is small and changes rarely)
        dev.vibeboard.collect.SaveHub.dirty("caps") {
            try {
                executor.execute {
                    try {
                        if (r.store().save(force = true)) try { LearnedBackup.of(r.app).afterSave(BackupTransport.Part.CAPS, r.store()) } catch (_: Throwable) {} // vibeboard: backup copy
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    /** Deletes the file (the words in memory are cleared by the caller). */
    @JvmStatic fun erase() {
        val r = rt ?: return
        executor.execute { try { r.store().erase(); LearnedBackup.of(r.app).delete(BackupTransport.Part.CAPS) } catch (_: Throwable) {} }
    }

    private const val SAVE_DELAY_S = 20L
}
