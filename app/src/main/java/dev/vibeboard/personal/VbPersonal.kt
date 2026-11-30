// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.personal

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.text.InputType
import dev.vibeboard.collect.BackupTransport
import dev.vibeboard.collect.KeystoreCipher
import dev.vibeboard.collect.LearnedBackup
import dev.vibeboard.collect.SecureStore
import dev.vibeboard.collect.StorePayload
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.personal.Boundary
import dev.vibeboard.engine.personal.PersonalFilter
import dev.vibeboard.engine.personal.PersonalModel
import dev.vibeboard.engine.personal.PersonalRecorder
import dev.vibeboard.engine.personal.SlipEvidence
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValues
import helium314.keyboard.latin.utils.prefs
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** The preference of the personal language store. */
object PersonalPrefs {
    const val PREF = "vb_personal_store"
    const val DEFAULT = true
}

/** The store's content for [SecureStore]: the file holds the tables and the hourly delta buckets; the backup copy and file hold the tables only. */
class PersonalPayload(val model: PersonalModel) : StorePayload {
    override fun changeCount() = model.changeCount()
    override fun clear() { model.clear() }
    override fun encode(): ByteArray = model.encode(withBuckets = true)
    override fun mergeOlder(bytes: ByteArray): Boolean = model.mergeOlder(bytes)
    override fun encodeForTransport(): ByteArray = model.encode(withBuckets = false)
}

/**
 * The personal language store in the keyboard (see dev.vibeboard.engine.personal and PRIVACY.md): the words and word sequences the user keeps, on the device
 * only, encrypted in files/vibeboard/personal.bin (inside the folder excluded from backup) with its own Keystore keys that work only while the phone is unlocked.
 *
 * Recording: InputLogic's learning hook ([onLearn], the same place and gating as HeliBoard's history dictionary) and its unlearning hook ([onUnlearn]) feed a
 * [PersonalRecorder] on the main thread; a word is kept when the next word comes or the field ends ([endField]). Nothing is recorded with the switch off, with
 * HeliBoard's learning off, in password, no-learning, incognito, e-mail or address fields, in the app's own fields, or while the device is locked. Kept words
 * go to the store's own thread, which counts them and saves the store (a snapshot of the counts) at most every [SAVE_DELAY_S] seconds and when the keyboard
 * hides. Readers ([modelForUse]) never block. Nothing of the store's content is ever logged or exported.
 */
object VbPersonal {
    val model = PersonalModel()

    private class Rt(val app: Context, val prefs: SharedPreferences) {
        private var storeObj: SecureStore? = null
        @Synchronized fun store(): SecureStore = storeObj ?: SecureStore(File(VbCollect.credentialFilesDir(app), "vibeboard/personal.bin"),
            KeystoreCipher(app, "vb_personal_v1", "vb_personal_open_v1"), PersonalPayload(model), { SystemClock.uptimeMillis() },
            { !isLockedNow(app) }).also { storeObj = it }
        @Synchronized fun storeIfCreated(): SecureStore? = storeObj
        @Volatile var saveScheduled = false
    }

    @Volatile private var rt: Rt? = null
    /** the store file has been read (or is known to be absent): counting and use are allowed */
    @Volatile private var loaded = false
    /** kept words that arrived before the file was read (store thread only) */
    private val waiting = ArrayList<Array<Any?>>()
    @Volatile private var lockedField = false
    @Volatile private var enabledCache: Boolean? = null
    private val recorder = PersonalRecorder(sinkAt = { w, c1, c2, restored, b, before -> kept(w, c1, c2, restored, b, before) }) { w, c1, c2, restored -> kept(w, c1, c2, restored) }

    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-personal").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }
    }

    // ---- tests
    @Volatile @JvmField var lockedForTest: Boolean? = null
    @Volatile @JvmField var nowHourForTest: Long? = null
    /** tests: run the store's work on the calling thread */
    @Volatile @JvmField var inlineForTest = false

    private fun run(job: () -> Unit) { val r = Runnable { try { job() } catch (_: Throwable) {} }; if (inlineForTest) r.run() else executor.execute(r) }
    private fun nowHour(): Long = nowHourForTest ?: (System.currentTimeMillis() / 3_600_000L)
    private fun isLockedNow(app: Context): Boolean = lockedForTest ?: KeystoreCipher.isDeviceLocked(app)
    private fun keyguardLocked(app: Context): Boolean = lockedForTest ?: try {
        (app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.let { it.isKeyguardLocked || it.isDeviceLocked } ?: false
    } catch (_: Throwable) { false }

    /** From LatinIME.onCreate and the data screen: the store is read in the background. */
    @JvmStatic fun init(context: Context) {
        val app = context.applicationContext
        if (rt?.app === app) return
        val r = Rt(app, app.prefs())
        rt = r
        enabledCache = null
        run { load(r) }
    }

    private fun load(r: Rt) {
        val st = r.store()
        if (st.load() != SecureStore.State.READY) return
        loaded = true
        if (model.renameAddresses { dev.vibeboard.typing.AddressRule.storedForm(it) }) scheduleSave(r) // vibeboard: addresses kept in an older, longer form are cut to the stored form
        try { LearnedBackup.of(r.app).afterLoad(BackupTransport.Part.PERSONAL, st) } catch (_: Throwable) {}
        if (waiting.isNotEmpty()) {
            for (e in waiting) { model.observe(e[0] as String, e[1] as String?, e[2] as String?, e[3] as Long, e[5] as Int, e[6] as String?, e[7] == true); if (e[4] == true) model.markKnown(e[0] as String) }
            waiting.clear()
            scheduleSave(r)
        }
    }

    /** The switch (default on). */
    @JvmStatic fun enabled(): Boolean = enabledCache ?: (rt?.prefs?.getBoolean(PersonalPrefs.PREF, PersonalPrefs.DEFAULT) ?: false).also { enabledCache = it }

    /** The switch changed (settings screen). Off: nothing is recorded or used from now on (the pending word is dropped); what is stored stays until the user deletes it. */
    @JvmStatic fun prefChanged(on: Boolean) {
        enabledCache = on
        if (!on) recorder.reset()
        dev.vibeboard.shadow.DecoderShadow.userWordLearned()
    }

    /**
     * Whether words typed with [sv] may be recorded: [usable], and a field where something may be kept (not incognito, no-learning, a field that
     * asked for no suggestions, nor the user's incognito switch; [dev.vibeboard.collect.Keep]).
     */
    @JvmStatic fun allowed(sv: SettingsValues?): Boolean {
        if (!usable(sv) || sv!!.mIncognitoModeEnabled || sv.mInputAttributes.mNoLearning) return false
        return dev.vibeboard.collect.Keep.allowed()
    }

    /**
     * Whether the store may be used for words typed with [sv], as read-only knowledge: switch, HeliBoard's personalized suggestions, the field and the
     * lock. Also in private fields, where nothing is recorded ([allowed]); never in password, e-mail and address fields or the keyboard's own app.
     */
    @JvmStatic fun usable(sv: SettingsValues?): Boolean {
        if (sv == null || !enabled() || rt == null || lockedField) return false
        if (!sv.mUsePersonalizedDicts) return false
        val ia = sv.mInputAttributes
        if (ia.mIsPasswordField) return false
        val r = rt
        if (r != null && ia.mTargetApplicationPackageName == r.app.packageName) return false
        if (ia.mInputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT) {
            val v = ia.mInputType and InputType.TYPE_MASK_VARIATION
            if (v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_URI
                || v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return false
        }
        return true
    }

    /** The store for the suggestion pipeline and the decoder right now, or null (switched off, not loaded, empty, locked, or a field where nothing is used). Any thread, never blocks. */
    @JvmStatic fun modelForUse(): PersonalModel? = if (loaded && usable(Settings.getValues())) model else null

    /** The store's words with their user-dictionary frequency, for the decoder's trie of user words (background thread; nothing with the switch off or before the file was read). */
    @JvmStatic fun forEachTrieWord(sink: (String, Int) -> Unit) { if (enabled() && loaded) model.forEachWord(sink) }

    /** The store's most frequent known words (no handles), for the swipe decoder's hints; nothing with the switch off or before the file was read, or while the store is being written. A background thread. */
    @JvmStatic fun frequentWords(n: Int): List<String> = if (enabled() && loaded) model.topWords(n) else emptyList()

    // ---- hooks (main thread)

    /** A field starts (InputLogic.startInput): the previous field's pending word is kept; the lock state is read once for the field. */
    @JvmStatic fun startField() {
        try {
            recorder.endOfField()
            lockedField = rt?.let { keyguardLocked(it.app) } ?: false
            if (lockedField) recorder.reset()
        } catch (_: Throwable) {}
    }

    /**
     * The field ends or the keyboard hides: the pending word is kept and the store is marked as changed; the one writer ([dev.vibeboard.collect.SaveHub]) writes it
     * with the next round. (Before, every field end wrote the file at once when 15 s had passed: a chat app that restarts its field at every message wrote it
     * once per message, 24 writes for 24 two-word messages on the emulator.)
     */
    @JvmStatic fun endField() {
        try {
            recorder.endOfField()
            val r = rt ?: return
            scheduleSave(r)
        } catch (_: Throwable) {}
    }

    /** InputLogic learns [word] (after HeliBoard's own gating) with [ngram] as its previous words; [restored]: the user restored it (vb_learn_on_restore: kept and known at once). */
    @JvmStatic fun onLearn(sv: SettingsValues, word: String, ngram: NgramContext?, restored: Boolean) = onLearn(sv, word, ngram, restored, null)

    /**
     * As above; [before] reads the text before the cursor (the word just committed is at its end): at a sentence start it tells which boundary came before
     * the word (sentence end, line break, field start) and the word before that boundary, kept with the word as a start count (see Boundary). At a field
     * start the word before is the last word of the previous message when the message memory holds one (VbPredict, memory only).
     */
    @JvmStatic fun onLearn(sv: SettingsValues, word: String, ngram: NgramContext?, restored: Boolean, before: dev.vibeboard.glue.TextSource?) {
        val cpu0 = dev.vibeboard.collect.Cpu.begin()
        try { learnImpl(sv, word, ngram, restored, before) } finally { dev.vibeboard.collect.Cpu.end(dev.vibeboard.collect.Cpu.Stage.PERSONAL, cpu0) }
    }

    private fun learnImpl(sv: SettingsValues, word: String, ngram: NgramContext?, restored: Boolean, before: dev.vibeboard.glue.TextSource?) {
        try {
            if (!allowed(sv)) { recorder.reset(); return }
            val prev = (if (ngram == null || ngram.isNthPrevWordBeginningOfSentence(1)) null else ngram.getNthPrevWord(1)?.toString())?.takeIf { !it.contains('@') && !it.contains('#') }   // a handle or hashtag is no context
            var at: Boundary.At? = null
            if (prev == null && before != null) {
                val text = before.textBeforeCursor(START_READ)?.toString()
                if (text != null) at = Boundary.beforeWord(text, word, text.length < START_READ)
                if (at != null && at.type == Boundary.FIELD) at = Boundary.At(Boundary.FIELD, dev.vibeboard.predict.VbPredict.previousMessageLastWord())
                if (at != null && at.type == Boundary.SENTENCE && dev.vibeboard.typing.AutospaceExceptions.isDomainEnding(word)) at = null   // "example. com": the ending of an address, not a sentence
            }
            recorder.onLearn(word, prev, restored, at?.type ?: -1, at?.before)
        } catch (_: Throwable) {}
    }

    /** characters read before a word that starts a sentence (to find the boundary before it) */
    private const val START_READ = 200

    /**
     * InputLogic commits the handle [name] (the text typed after a leading "@", without it; see dev.vibeboard.typing.Handles) instead of learning a word: kept
     * as a handle (the store's own class: PersonalModel.forEachHandle), same gating as words; [restored]: the user restored it over a correction (known at once).
     * Never a word of the store, of HeliBoard's history or of the decoder's user words.
     */
    @JvmStatic fun onHandle(sv: SettingsValues, name: String, restored: Boolean) = onHandle(sv, '@', name, restored)

    /** The same for a token of [kind]: '@' (a handle) or '#' (a hashtag or channel name, its own class: [PersonalModel.HASHTAG_PREFIX]). */
    @JvmStatic fun onHandle(sv: SettingsValues, kind: Char, name: String, restored: Boolean) {
        try {
            if (!allowed(sv)) return
            if (PersonalModel.SIGILS.indexOf(kind) < 0) return
            val key = kind + name.lowercase()
            if (key.length < 2 || key.length > 64 || key.any { it.isWhitespace() }) return
            recorder.endOfField()   // the pending word is kept with what it had: the handle is no context for it, nor it for the handle
            kept(key, null, null, restored)
            VbCollect.countOnly(when (kind) { '#' -> if (restored) "hashtags.restored" else "hashtags.kept"; '@' -> if (restored) "handles.restored" else "handles.kept"; else -> if (restored) "sigils.restored" else "sigils.kept" })
        } catch (_: Throwable) {}
    }

    /** The known handles (without "@") with their stored frequency, for the handle correction and completions (any thread; nothing unless the store may be used here). */
    @JvmStatic fun forEachHandle(sink: (String, Int) -> Unit) { modelForUse()?.forEachHandle(sink) }

    /** the known tokens of [kind] ('@' or '#'), without the sign */
    @JvmStatic fun forEachHandle(kind: Char, sink: (String, Int) -> Unit) { modelForUse()?.forEachHandle(kind, sink) }

    /** how often the handle [name] was kept (0: never, or the store may not be used here) */
    @JvmStatic fun handleUses(name: String): Int = modelForUse()?.handleUses(name.lowercase()) ?: 0

    @JvmStatic fun handleUses(kind: Char, name: String): Int = modelForUse()?.handleUses(kind, name.lowercase()) ?: 0

    /**
     * A web address typed in an ordinary field (dev.vibeboard.typing.AddressRule): kept as one entry of its own class ("~" + [form]), with the same gate
     * and the same skeptical rule as words (known from the second use). [form] is the stored form from AddressRule.storedForm: scheme, host and path only.
     */
    @JvmStatic fun onAddress(sv: SettingsValues, form: String, restored: Boolean) {
        try {
            if (!allowed(sv)) return
            if (form.length < 6 || form.length > 200 || form.any { it.isWhitespace() }) return
            recorder.endOfField()
            kept(PersonalModel.ADDRESS_PREFIX + form, null, null, restored)
            VbCollect.countOnly(if (restored) "addresses.restored" else "addresses.kept")
        } catch (_: Throwable) {}
    }

    /** whether the token [name] after the sign [kind] (sign + name, or "~" + address) is known: kept twice or restored, as a word is (docs/engine-decoder.md, section "Words after a sign"); the correctors leave a known one as typed */
    @JvmStatic fun tokenKnown(kind: Char, name: String): Boolean = modelForUse()?.handleKnown(kind, name) ?: false

    /** The known addresses (without the "~"), most used first. */
    @JvmStatic fun knownAddresses(): List<String> {
        val l = ArrayList<Pair<String, Int>>()
        forEachHandle(PersonalModel.ADDRESS_PREFIX[0]) { a, f -> l += a to f }
        return l.sortedByDescending { it.second }.map { it.first }
    }

    /** "Remove suggestion" on a learned token: the entry [kind] + [name] (or "~" + address) is forgotten. */
    @JvmStatic fun forgetToken(kind: Char, name: String) {
        val r = rt ?: return
        run { if (model.removeWord(kind + name.lowercase()) || (kind == PersonalModel.ADDRESS_PREFIX[0] && model.removeWord(kind + name))) rewrite(r) }
    }


    /**
     * [word] was kept after it was typed by taps in the place of a deleted swipe whose trace fits it: the user wrote it twice, in two ways. A word no dictionary knows and the store has kept only
     * once counts one more use, so that it is known (and can be swiped) now and not after the next time; not a string that looks like a slip ([SlipEvidence]: the tap may be the mistake). Same gate as [onLearn].
     */
    @JvmStatic fun onSwipeConfirmed(word: String) {
        try {
            val r = rt ?: return
            if (!allowed(Settings.getValues())) return
            val w = PersonalFilter.accept(word) ?: return
            run {
                if (!loaded || suspectNow(w)) return@run
                val lex = dev.vibeboard.shadow.DecoderShadow.mainLexicon() ?: return@run
                if (lex.indexOf(w) >= 0 || model.countOf(w) <= 0.0 || model.userF(w) >= 1 || model.doubts(w)) return@run
                if (model.observe(w, null, null, nowHour())) wordBecameKnown()
                VbCollect.countOnly("personal.swipe_confirmed")
                scheduleSave(r)
            }
        } catch (_: Throwable) {}
    }

    /** For the list on the data screen (a background thread): every word of the store with its uses and whether it is known, nothing while the switch is off or the file is not read. */
    @JvmStatic fun listWords(): List<Triple<String, Int, Boolean>> {
        if (!loaded || !enabled()) return emptyList()
        val l = ArrayList<Triple<String, Int, Boolean>>()
        model.forEachEntry { w, i -> l.add(Triple(w, i.uses, i.known)) }
        return l
    }

    /** The same for the known tokens after the sign [kind] (without the sign) or the addresses ("~"), with their frequency. */
    @JvmStatic fun listTokens(kind: Char): List<Pair<String, Int>> {
        if (!loaded || !enabled()) return emptyList()
        val l = ArrayList<Pair<String, Int>>()
        model.forEachHandle(kind) { n, f -> l.add(n to f) }
        return l
    }

    /** the kind of token the strip is working on now (the composing word's or the sign before the cursor): "Remove suggestion" then also forgets that token */
    @Volatile @JvmField var currentKind: Char = '\u0000'

    /** InputLogic unlearns [word] (Backspace into it, a reverted autocorrection, a rejected suggestion). */
    @JvmStatic fun onUnlearn(word: String) { try { recorder.onUnlearn(word) } catch (_: Throwable) {} }

    /** a kept word; [boundary] >= 0: it is the first word after that boundary, [before] the word before the boundary (both kept as start counts) */
    private fun kept(w: String, c1: String?, c2: String?, restored: Boolean, boundary: Int = -1, before: String? = null) {
        val r = rt ?: return
        val hour = nowHour()
        run {
            // a string no dictionary knows that looks like a slip (a typo of, or the beginning of, a common word) counts half a use towards being known
            val sus = !restored && suspectNow(w)
            if (!loaded) { if (waiting.size < 2000) waiting.add(arrayOf(w, c1, c2, hour, restored, boundary, before, sus)); return@run }
            val becameKnown = model.observe(w, c1, c2, hour, boundary, before, sus) or (restored && model.markKnown(w))
            if (sus) VbCollect.countOnly("personal.kept_suspect")
            if (becameKnown) wordBecameKnown()
            scheduleSave(r)
        }
    }

    /** whether the folded word [w] looks like a slip against the decoder's lexicon (false while there is none, or for a word the lexicon knows) */
    private fun suspectNow(w: String): Boolean = try { dev.vibeboard.shadow.DecoderShadow.mainLexicon()?.let { SlipEvidence.suspect(it, w) } ?: false } catch (_: Throwable) { false }

    /**
     * The user changed or deleted the committed word [word] by hand (Backspace into it, a selection deleted), or picked another word from the suggestion strip over it
     * ([onStripPick]): a fix against that string. A word fixed more often than kept stops being known (protected as typed, in the user-word trie) unless the user vouched
     * for it. A word that is still the recorder's pending word was only just typed: the unlearning drops it, no fix. Main thread, before the unlearning.
     */
    @JvmStatic fun onFixed(word: String) {
        try {
            if (!enabled() || rt == null) return
            val f = PersonalFilter.accept(word) ?: return
            if (recorder.pendingWord == f) {
                // rejected right after it was typed: the word was never kept, so no fix is counted against it; how often that happens to a string the store protects is counted
                if (loaded) VbCollect.countOnly(if ((model.entryOf(f)?.get(2) ?: 0).let { it == 1 || it == 3 }) "personal.fix_pending_known" else "personal.fix_pending")
                return
            }
            run {
                if (!loaded) return@run
                if (model.noteFixed(f)) { VbCollect.countOnly("personal.fix_unknown"); wordBecameKnown() }
                VbCollect.countOnly("personal.fix")
                rt?.let { scheduleSave(it) }
            }
        } catch (_: Throwable) {}
    }

    /** The user picked [picked] from the strip while [typed] was composed: a fix against [typed] when they differ (case and apostrophe style apart). */
    @JvmStatic fun onStripPick(typed: String, picked: String) {
        if (PersonalFilter.fold(typed) != PersonalFilter.fold(picked)) onFixed(typed)
    }

    /** a word became known (second kept use or a restore): the decoder's trie of user words and the first-token index are rebuilt at the next idle moment */
    private fun wordBecameKnown() {
        dev.vibeboard.shadow.DecoderShadow.userWordLearned()
        dev.vibeboard.predict.PredictIndexStore.markStale()
    }

    private fun scheduleSave(r: Rt) {
        if (inlineForTest) return   // tests save explicitly
        // written by the one writer ([dev.vibeboard.collect.SaveHub]) with the other stores, on this store's own thread
        dev.vibeboard.collect.SaveHub.dirty("personal") {
            try { executor.execute { try { save(r, force = true, minIntervalMs = 0) } catch (_: Throwable) {} } } catch (_: Throwable) {}
        }
    }

    /** store thread: compaction, then the encrypted snapshot (only while unlocked: SecureStore checks), then the backup copy if it is switched on */
    private fun save(r: Rt, force: Boolean, minIntervalMs: Long) {
        if (!loaded) { load(r); if (!loaded) return }
        model.compact(nowHour())
        val st = r.store()
        if (st.save(force, minIntervalMs)) try { LearnedBackup.of(r.app).afterSave(BackupTransport.Part.PERSONAL, st) } catch (_: Throwable) {}
    }

    /** tests: save now on the calling thread */
    @JvmStatic fun saveNowForTest() { val r = rt ?: return; save(r, force = true, minIntervalMs = 0) }

    // ---- what the user can do (settings screen, any thread)

    class Counts(val words: Int, val pairs: Int, val triples: Int, val starts: Int = 0)
    @JvmStatic fun counts(): Counts = model.counts().let { Counts(it.words, it.pairs, it.triples, it.starts) }
    @JvmStatic fun hasData(): Boolean = !model.isEmpty() || (rt?.storeIfCreated()?.fileBytes ?: 0L) > 0L

    /** "Forget everything I typed" (and "Erase collected data"): memory, file and backup copy, at once. */
    @JvmStatic fun forgetAll() {
        val r = rt
        try { android.os.Handler(android.os.Looper.getMainLooper()).post { recorder.reset() } } catch (_: Throwable) {}
        model.clear()
        dev.vibeboard.swipe.SwipeTyping.forgetHints()
        try { dev.vibeboard.collect.VbLearner.reset() } catch (_: Throwable) {} // vibeboard: the learned decision weights go with everything typed
        if (r == null) return
        run {
            model.clear(); waiting.clear()
            r.store().erase()
            try { LearnedBackup.of(r.app).delete(BackupTransport.Part.PERSONAL) } catch (_: Throwable) {}
            dev.vibeboard.shadow.DecoderShadow.userWordLearned()
        }
    }

    /** "Forget the last hour / day": [hours] 1 subtracts the current and the previous clock hour (about the last hour), 24 all the kept hourly buckets. */
    @JvmStatic fun forgetRecent(hours: Int) {
        val r = rt ?: return
        try { android.os.Handler(android.os.Looper.getMainLooper()).post { recorder.reset() } } catch (_: Throwable) {}
        run {
            waiting.clear()
            model.forgetSince(nowHour() - hours)
            dev.vibeboard.swipe.SwipeTyping.forgetHints()
            rewrite(r)
        }
    }

    /** HeliBoard's "remove suggestion" (DictionaryFacilitatorImpl.removeWord): the word and every pair and triple with it go. */
    @JvmStatic fun removeWord(word: String) {
        val r = rt ?: return
        val f = PersonalFilter.fold(word)
        run { if (model.removeWord(f)) { dev.vibeboard.swipe.SwipeTyping.forgetHints(); rewrite(r) } }
    }

    /**
     * The review screen's "keep this word as typed" when the user also adds it to their words: [word] is kept and known at once, as after a restore.
     * [done] runs on the store's thread with true if the word was not in the store before (so that an undo may remove it again), false if it was or
     * cannot be added (store switched off or not readable).
     */
    @JvmStatic fun addWord(word: String, done: (Boolean) -> Unit) {
        val r = rt
        if (r == null || !enabled()) { done(false); return }
        val f = PersonalFilter.fold(word)
        run {
            if (!loaded) load(r)
            if (!loaded) { done(false); return@run }
            val before = model.countOf(f)
            model.observe(f, null, null, nowHour())
            if (model.markKnown(f)) wordBecameKnown()
            rewrite(r)
            done(before <= 0.0)
        }
    }

    // ---- the one-time clean-up (data screen): words the store learned that the rule for slips would not have learned

    class Doubtful(val word: String, val uses: Int)

    /** the clean-up can be computed (the store is read and the decoder's lexicon is built) */
    @JvmStatic fun cleanupReady(): Boolean = loaded && dev.vibeboard.shadow.DecoderShadow.mainLexicon() != null

    /** a stored word no dictionary knows, kept 2 or 3 times, that looks like a slip now (and the user has not vouched for): [uses] 2..3 are the ones the rule would have kept waiting */
    private fun wouldNotHaveLearned(lex: dev.vibeboard.engine.decode.Lexicon, w: String, i: PersonalModel.WordInfo): Boolean =
        !i.vouched && i.uses in PersonalModel.KNOWN_USES..3 && SlipEvidence.suspect(lex, w)

    /** The words of the clean-up list, sorted (background thread; empty while the decoder's lexicon or the store is not ready). On the device only: never exported, never logged. */
    @JvmStatic fun doubtfulWords(): List<Doubtful> {
        val lex = dev.vibeboard.shadow.DecoderShadow.mainLexicon() ?: return emptyList()
        if (!loaded) return emptyList()
        val l = ArrayList<Doubtful>()
        model.forEachEntry { w, i -> if (wouldNotHaveLearned(lex, w, i)) l.add(Doubtful(w, i.uses)) }
        l.sortBy { it.word }
        return l
    }

    /** the clean-up: forget [words] (each with its pairs and triples) */
    @JvmStatic fun forgetWords(words: Collection<String>) {
        val r = rt ?: return
        run { var any = false; for (w in words) if (model.removeWord(PersonalFilter.fold(w))) any = true; if (any) rewrite(r) }
    }

    /** the clean-up: the user keeps [words]: vouched for, known whatever the rule says, never listed again */
    @JvmStatic fun vouchWords(words: Collection<String>) {
        val r = rt ?: return
        run { var any = false; for (w in words) if (model.markKnown(PersonalFilter.fold(w))) any = true; if (any) wordBecameKnown(); rewrite(r) }
    }

    /**
     * Numbers about the store for the numbers export (never a word): [entries] words, [known], kept [once], kept [twice], [notInLexicon] (outside every dictionary the
     * decoder reads), of those [known] and [slipLike], the clean-up list's length, [doubted] (kept twice or more but not known), [vouched], [fixed] (changed by hand at
     * least once), and the known words by stored frequency band (100-109, 110-119, 120-129, 130-140). Null while the store or the lexicon is not ready.
     */
    @JvmStatic fun storeStats(): Map<String, Int>? {
        val lex = dev.vibeboard.shadow.DecoderShadow.mainLexicon() ?: return null
        if (!loaded) return null
        val m = java.util.LinkedHashMap<String, Int>()
        fun inc(k: String) { m[k] = (m[k] ?: 0) + 1 }
        model.forEachEntry { w, i ->
            inc("entries"); if (i.known) inc("known"); if (i.uses == 1) inc("once"); if (i.uses == 2) inc("twice"); if (i.vouched) inc("vouched"); if (i.fixes > 0) inc("fixed")
            if (i.uses >= PersonalModel.KNOWN_USES && !i.known) inc("doubted")
            if (i.known) inc("band" + ((i.f - 100) / 10).coerceIn(0, 3))
            if (lex.indexOf(w) < 0) { inc("not_in_lexicon"); if (i.known) inc("not_in_lexicon_known"); if (SlipEvidence.suspect(lex, w)) { inc("slip_like"); if (i.known) inc("slip_like_known") }; if (wouldNotHaveLearned(lex, w, i)) inc("cleanup") }
        }
        return m
    }

    /** after a forget: the file and (if switched on) the backup copy are rewritten at once */
    private fun rewrite(r: Rt) {
        if (!loaded) return
        val st = r.store()
        if (st.save(force = true, minIntervalMs = 0)) try { LearnedBackup.of(r.app).sync(BackupTransport.Part.PERSONAL, st) } catch (_: Throwable) {}
        dev.vibeboard.shadow.DecoderShadow.userWordLearned()
    }

    // ---- backup copy and backup file

    @JvmStatic fun backupPrefChanged() { val r = rt ?: return; run { try { LearnedBackup.of(r.app).sync(BackupTransport.Part.PERSONAL, r.store()) } catch (_: Throwable) {} } }

    /** The tables for the backup file (null while the store cannot be read, so the file never holds a partial store). Background thread. */
    @JvmStatic fun transportBytes(): ByteArray? = try { rt?.store()?.let { if (it.load() == SecureStore.State.READY) { loaded = true; it.transportBytes() } else null } } catch (_: Throwable) { null }

    @JvmStatic fun canImport(): Boolean = try { rt?.store()?.load() == SecureStore.State.READY } catch (_: Throwable) { false }

    @JvmStatic fun importOlder(bytes: ByteArray): SecureStore.ImportResult = try {
        rt?.store()?.let { if (it.load() == SecureStore.State.READY) { loaded = true; it.importOlder(bytes).also { _ -> if (model.renameAddresses { a -> dev.vibeboard.typing.AddressRule.storedForm(a) }) rt?.let { r -> scheduleSave(r) } } } else SecureStore.ImportResult.NOT_READY } ?: SecureStore.ImportResult.NOT_READY
    } catch (_: Throwable) { SecureStore.ImportResult.NOT_READY }

    /** tests: forget the runtime (the model is cleared too) */
    @JvmStatic fun resetForTest() { rt = null; loaded = false; waiting.clear(); recorder.reset(); model.clear(); enabledCache = null; lockedField = false }

    /** tests: the pending word of the recorder */
    @JvmStatic fun pendingForTest(): String? = recorder.pendingWord

    private const val SAVE_DELAY_S = 120L
}
