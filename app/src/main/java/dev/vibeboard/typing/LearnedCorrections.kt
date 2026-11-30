// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import android.content.Context
import android.os.SystemClock
import android.text.InputType
import dev.vibeboard.collect.BackupTransport
import dev.vibeboard.collect.KeystoreCipher
import dev.vibeboard.collect.LearnedBackup
import dev.vibeboard.collect.SecureStore
import dev.vibeboard.collect.VbCollect
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValues
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Learned corrections (switch vb_learned_corrections, default on): a typed string the user keeps correcting the same way by hand (dont -> don't,
 * teh -> the) is corrected automatically once that is clearly what they want, and offered in the strip before that.
 *
 * Learning ([CorrectionTracker], hooks in InputLogic): only the user's own corrections create or strengthen a pair: picking another word in the strip
 * instead of the typed string (not a completion), or re-opening a committed word within [CorrectionTracker.WINDOW_MS] in the same field and picking,
 * editing or retyping it. The new word must be a small edit of the typed string ([CorrectionRules.isSmallEdit]). A correction the keyboard made by
 * itself never creates a pair. Typing the string and leaving it counts against its pairs; restoring the typed string over an automatic correction
 * counts twice against. Counts are kept apart for the first word of a sentence or message and for every other position (see [CorrectionModel]).
 *
 * Use ([lookup], Suggest): a pair that is automatic for the position is applied like a text replacement (the usual autocorrection, undone by
 * Backspace or by tapping the typed string); a weaker pair is put in the strip next to what Space inserts, and, with the decoder switch on,
 * given to the decoder as a candidate whose prior is the log-odds of its corrected share, so the decoder's n-gram can take it in context.
 *
 * Swiped words ([swipeLookup], [swipeFinished]; docs/engine-swipe.md, section 12.3): a word a swipe came out as that the user keeps replacing by the same other word, one the
 * swipe's own candidates hold. The pairs are kept apart from the typed strings' and work the same way: in the strip first, in its place once that is clearly meant.
 *
 * Nothing is learned or used in password, incognito, no-learning, e-mail or address fields, in the app's own fields, with HeliBoard's
 * personalized learning off, or while the phone is locked. The pairs (the only text stored) live in their own encrypted file next to the
 * personal store; the numbers-only export gets counts only; the backup copy carries them only with "back up learned data" on.
 */
object LearnedCorrections {
    val model = CorrectionModel()
    private val tracker = CorrectionTracker(::finished, { SystemClock.uptimeMillis() }) { VbCollect.countOnly("corrections.path_$it") }
    @Volatile private var lockedField = false

    // ---- tests
    @Volatile @JvmField var nowHourForTest: Long? = null
    @Volatile @JvmField var lockedForTest: Boolean? = null
    @JvmStatic fun trackerForTest() = tracker
    /** tests: nothing learned, nothing pending, real clock */
    @JvmStatic fun resetForTest() { model.clear(); tracker.reset(); nowHourForTest = null; lockedForTest = null; lockedField = false }

    private fun nowHour(): Long = nowHourForTest ?: (System.currentTimeMillis() / 3_600_000L)

    /**
     * Whether words typed with [sv] may be learned from: [usable], and a field where something may be kept (not incognito, no-learning, a field
     * that asked for no suggestions, nor the user's incognito switch; [dev.vibeboard.collect.Keep]).
     */
    @JvmStatic fun allowed(sv: SettingsValues?): Boolean {
        if (!usable(sv) || sv!!.mIncognitoModeEnabled || sv.mInputAttributes.mNoLearning) return false
        return dev.vibeboard.collect.Keep.allowed()
    }

    /**
     * Whether the pairs may correct words typed with [sv], as read-only knowledge: the switch, HeliBoard's personalized suggestions, the field and the
     * lock. Also in private fields (incognito, no-learning, no suggestions asked for), where nothing is learned ([allowed]); never in password, e-mail
     * and address fields or the keyboard's own app.
     */
    @JvmStatic fun usable(sv: SettingsValues?): Boolean {
        if (sv == null || !sv.mVbTyping.learnedCorrections || lockedField) return false
        if (!sv.mUsePersonalizedDicts || !sv.needsToLookupSuggestions()) return false
        val ia = sv.mInputAttributes
        if (ia.mIsPasswordField) return false
        CorrStore.appPackage()?.let { if (ia.mTargetApplicationPackageName == it) return false }
        if (ia.mInputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT) {
            val v = ia.mInputType and InputType.TYPE_MASK_VARIATION
            if (v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_URI
                || v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return false
        }
        return true
    }

    // ---- hooks (InputLogic, main thread)

    @JvmStatic fun startField() {
        try {
            tracker.endField()
            lockedField = lockedForTest ?: CorrStore.keyguardLocked()
            if (lockedField) tracker.reset()
        } catch (_: Throwable) {}
    }

    @JvmStatic fun endField() { try { tracker.endField() } catch (_: Throwable) {} }

    /**
     * A typed word is committed: [typed] as typed, [chosen] what goes into the field, [pick] a tap on the strip, [wouldCorrectTo] the autocorrection
     * that was pending when the strip was tapped (null if none), [sentenceStart] the word starts a sentence or message.
     */
    @JvmStatic fun onCommit(sv: SettingsValues, typed: String, chosen: String, pick: Boolean, wouldCorrectTo: String?, sentenceStart: Boolean,
                            textBefore: (Int) -> CharSequence?, textAfter: (Int) -> CharSequence?) {
        try {
            if (!allowed(sv)) { tracker.reset(); VbCollect.countOnly("corrections.path_not_allowed"); return }
            // what the pairs did for this word (numbers only): replaced it automatically, or offered a correction in the strip
            noteFor(typed)?.let { n ->
                if (n.startsWith("automatic|") && !pick && chosen.equals(n.substringAfterLast('|'), ignoreCase = true)) VbCollect.countOnly(COUNT_AUTOMATIC)
                else if (n.startsWith("offered|")) VbCollect.countOnly(COUNT_OFFERED)
            }
            tracker.onCommit(typed, chosen, pick, wouldCorrectTo, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, textBefore, textAfter)
        } catch (_: Throwable) {}
    }

    /** a committed [word] was re-opened as the composing word; [charsBeforeCursorInWord] of it are in front of the cursor */
    @JvmStatic fun onResume(sv: SettingsValues, word: String, charsBeforeCursorInWord: Int, textBefore: (Int) -> CharSequence?) {
        try {
            if (!allowed(sv)) { tracker.reset(); return }
            val before = textBefore(charsBeforeCursorInWord + CorrectionTracker.CONTEXT + 1)
            val wordStart = before?.let { if (it.length >= charsBeforeCursorInWord) it.subSequence(0, it.length - charsBeforeCursorInWord) else null }
            tracker.onResume(word, wordStart)
        } catch (_: Throwable) {}
    }

    /** the composing word was finished in place by a cursor move ([word] empty: nothing was composing) */
    @JvmStatic fun onFinishComposing(word: String) { try { tracker.onFinishComposing(word) } catch (_: Throwable) {} }

    /** Backspace right after an automatic correction restored [typed] over [committed] */
    @JvmStatic fun onRevert(typed: String, committed: String) { try { tracker.onRevert(typed, committed) } catch (_: Throwable) {} }

    /** whether [word] may become the target of a learned correction: not a string the personal store doubts (used twice and slip-like or fixed by hand more often than kept: a fragment the user left behind, section "Learning with doubt") */
    @JvmStatic fun acceptsTarget(word: String): Boolean = try { dev.vibeboard.personal.VbPersonal.modelForUse()?.doubts(CorrectionRules.norm(word)) != true } catch (_: Throwable) { true }

    internal fun finished(o: CorrectionTracker.Outcome) {
        if (o.create && !acceptsTarget(o.outcome)) { VbCollect.countOnly(COUNT_TARGET_DOUBTED); return }
        if (o.create && o.via.isNotEmpty()) VbCollect.countOnly("corrections.via_" + o.via) // how corrections are seen (numbers only)
        val effect = model.observe(o.typed, o.outcome, o.pos, o.create, o.undoOf, nowHour())
        when (effect) {
            CorrectionModel.Effect.NONE -> return
            CorrectionModel.Effect.NEW_PAIR -> { VbCollect.countOnly(COUNT_NEW); VbCollect.countOnly(COUNT_CORRECTED) }
            CorrectionModel.Effect.CORRECTED -> VbCollect.countOnly(if (o.create) COUNT_CORRECTED else COUNT_APPLIED)
            CorrectionModel.Effect.UNDONE -> VbCollect.countOnly(COUNT_UNDONE)
            CorrectionModel.Effect.AGAINST -> {}
        }
        CorrStore.changed()
    }

    // ---- swiped words (dev.vibeboard.swipe.SwipeTyping)

    /** What the pairs say of a swipe that came out as [word]: the word to put in its place ([CorrectionModel.Decision.automatic]) or to offer, one of [candidates]; null: nothing. */
    @JvmStatic fun swipeLookup(word: String, sentenceStart: Boolean, vb: VbTypingSettings, candidates: Set<String>): CorrectionModel.Decision? {
        if (!vb.learnedCorrectionsActive || !usable(Settings.getValues())) return null
        return model.swipeDecision(word, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, nowHour()) { it in candidates }
    }

    /** A swipe that came out as [word] ended as [outcome]; [create]: the user put it there and the swipe's candidates hold it; [undoOf]: the pair's word that had been put in and was taken back. */
    @JvmStatic fun swipeFinished(word: String, outcome: String, sentenceStart: Boolean, create: Boolean, undoOf: String?) {
        try {
            if (create && !acceptsTarget(outcome)) return
            val effect = model.observeSwipe(word, outcome, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, create, undoOf, nowHour())
            when (effect) {
                CorrectionModel.Effect.NONE -> return
                CorrectionModel.Effect.NEW_PAIR -> VbCollect.countOnly("swipe.pair_new")
                CorrectionModel.Effect.CORRECTED -> VbCollect.countOnly(if (create) "swipe.pair_corrected" else "swipe.pair_kept")
                CorrectionModel.Effect.UNDONE -> VbCollect.countOnly("swipe.pair_undone")
                CorrectionModel.Effect.AGAINST -> {}
            }
            CorrStore.changed()
        } catch (_: Throwable) {}
    }

    // ---- use (Suggest, any thread)

    /** What a pair says for the composing word: [word] in the typed capitals, [automatic], the decoder's [decoderWord] and [prior] (nats). */
    class Match(val word: String, val automatic: Boolean, val decoderWord: String, val prior: Double)

    /**
     * The learned correction for [typed] at a sentence start or not, or null. [english]: the automatic I forms apply to the word;
     * capitals follow what was typed, then learned capitals for a word typed in lower case.
     */
    @JvmStatic fun lookup(typed: String, sentenceStart: Boolean, vb: VbTypingSettings, english: Boolean): Match? {
        if (!vb.learnedCorrectionsActive || !CorrectionRules.isWordish(typed) || model.isEmpty()) return null
        if (!usable(Settings.getValues())) return null // applied as read-only knowledge also in private fields
        val d = model.decision(typed, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, nowHour()) ?: return null
        val stored = d.pair.word
        var out = CorrectionRules.applyCase(typed, stored)
        if (out == stored && stored.none { it.isUpperCase() }) {
            out = (if (vb.autoIActive && english) VbTyping.automaticIForm(stored) else null)
                ?: (if (vb.learnedCapitals) LearnedCapitals.formFor(stored) else null) ?: stored
        }
        if (out == typed) return null
        return Match(out, d.automatic, CorrectionRules.norm(stored), d.prior)
    }

    /** What the pairs did for the latest composing word (memory only): read by the debug correction log, never stored elsewhere. */
    private class Use(val typed: String, val note: String?, val start: Boolean)
    @Volatile private var lastUse: Use? = null

    /** Suggest computed [typed]: [m] the pair's say (null: none), [applied] it replaces the typed string, [sentenceStart] the position bucket. */
    @JvmStatic fun noteUse(typed: String, m: Match?, applied: Boolean, sentenceStart: Boolean) {
        lastUse = Use(typed, m?.let { (if (applied) "automatic" else "offered") + "|" + (if (sentenceStart) "start" else "mid") + "|" + it.word }, sentenceStart)
    }

    /** "start" / "mid": the position bucket of the latest composing word [typed] (for the correction log entry), null if unknown */
    @JvmStatic fun positionFor(typed: String): String? = lastUse?.takeIf { it.typed == typed }?.let { if (it.start) "start" else "mid" }

    // ---- what the user taught on the review screen (dev.vibeboard.collect.ui.CorrectionLogScreen): block list, protected strings, taught pairs

    /**
     * Whether a corrector must not turn [typed] into [out] (blocked pair, or [typed] protected). Every corrector asks this before it acts: the keyboard's
     * own autocorrection and its forced corrections (Suggest), the decoder (dev.vibeboard.shadow.LiveDecoder), the missing-space repair
     * (dev.vibeboard.shadow.SpaceRepair) and the pairs themselves ([CorrectionModel.decision]). [who] names the corrector for the counter
     * review.blocked_<who> (numbers only). It holds in every field: it stores nothing and only ever leaves the typed string alone.
     */
    @JvmStatic fun blocks(typed: String, out: String?, who: String): Boolean {
        if (out == null || typed.isEmpty()) return false
        val b = try { model.blocks(typed, out) } catch (_: Throwable) { false }
        if (b) VbCollect.countOnly("review.blocked_$who")
        return b
    }

    /** [blocks] without counting (a second look at the same word) */
    @JvmStatic fun isBlockedQuiet(typed: String, out: String?): Boolean = out != null && typed.isNotEmpty() && try { model.blocks(typed, out) } catch (_: Throwable) { false }
    @JvmStatic fun isBlocked(typed: String, word: String) = model.isBlocked(typed, word)
    @JvmStatic fun isProtected(typed: String) = model.isProtected(typed)
    @JvmStatic fun blockedPairs(): List<kotlin.Pair<String, String>> = model.blockedPairs()
    @JvmStatic fun protectedWords(): List<String> = model.protectedWords()
    @JvmStatic fun blockedCount() = model.blockedCount()
    @JvmStatic fun protectedCount() = model.protectedCount()
    @JvmStatic fun taughtCount() = model.taughtCount()

    /** "This correction was wrong, never make it" */
    @JvmStatic fun block(typed: String, word: String): Boolean = model.block(typed, word).also { if (it) CorrStore.rewrite() }
    @JvmStatic fun unblock(typed: String, word: String): Boolean = model.unblock(typed, word).also { if (it) CorrStore.rewrite() }
    /** "Keep this word as typed" */
    @JvmStatic fun protect(typed: String): Boolean = model.protect(typed).also { if (it) CorrStore.rewrite() }
    @JvmStatic fun unprotect(typed: String): Boolean = model.unprotect(typed).also { if (it) CorrStore.rewrite() }
    /** "It should have been [word]": the pair is automatic at once in the entry's position ([sentenceStart]); returns the corrections added, negative if impossible */
    @JvmStatic fun teach(typed: String, word: String, sentenceStart: Boolean): Double =
        model.teach(typed, word, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, nowHour()).also { if (it >= 0) CorrStore.rewrite() }
    @JvmStatic fun untaught(typed: String, word: String, sentenceStart: Boolean, added: Double): Boolean =
        model.untaught(typed, word, if (sentenceStart) CorrectionModel.START else CorrectionModel.MID, added).also { if (it) CorrStore.rewrite() }

    /** "automatic|start|word" / "offered|mid|word" for the correction log entry of [typed], or null if no pair acted or was offered */
    @JvmStatic fun noteFor(typed: String): String? = lastUse?.takeIf { it.typed == typed }?.note

    /**
     * Shows [word] prominently in [list] (index 0 is the typed word, which the strip does not show): next to the autocorrection and the typed string
     * when an autocorrection is pending, next to the typed string when that is in the middle, else as the first suggestion. Space still inserts what
     * it inserted before.
     */
    @JvmStatic fun offer(list: MutableList<SuggestedWordInfo>, word: String, willAutoCorrect: Boolean) {
        if (list.isEmpty()) return
        if (willAutoCorrect && list.getOrNull(1)?.word == word) return
        val typed = list[0].word
        val i = (1 until list.size).firstOrNull { list[it].word == word }
        val info = if (i != null) list.removeAt(i) else VbDecoderStrip.correction(word)
        val at = when {
            willAutoCorrect -> 3
            list.getOrNull(1)?.word == typed -> 2
            else -> 1
        }.coerceAtMost(list.size)
        list.add(at, info)
    }

    // ---- what the user can do (settings, any thread)

    @JvmStatic fun pairs(): List<CorrectionModel.Pair> = model.pairs()
    /** the pairs of swiped words */
    @JvmStatic fun swipePairs(): List<CorrectionModel.Pair> = model.swipePairs()
    /** The other side of the learned pairs that have [word] on one side (at most two; memory only): alternatives for the right-context check of the previous word. */
    @JvmStatic fun otherSides(word: String): List<String> {
        if (model.isEmpty()) return emptyList()
        val w = CorrectionRules.norm(word)
        return model.pairs().mapNotNull { p -> when { CorrectionRules.norm(p.typed) == w -> p.word; CorrectionRules.norm(p.word) == w -> p.typed; else -> null } }.distinct().take(2)
    }
    @JvmStatic fun pairCount(): Int = model.pairCount()
    @JvmStatic fun automaticCount(): Int = model.automaticCount(nowHour())

    /** "automatic at the start of a sentence" / "automatic" / "suggested" for the list (0 none, 1 suggested, 2 automatic at a sentence start, 3 automatic) */
    @JvmStatic fun statusOf(p: CorrectionModel.Pair): Int {
        val h = nowHour()
        fun d(pos: Int) = (if (p.swiped) model.swipeDecision(p.typed, pos, h) else model.decision(p.typed, pos, h))?.takeIf { it.pair === p }
        val s = d(CorrectionModel.START)
        val m = d(CorrectionModel.MID)
        return when {
            m?.automatic == true -> 3
            s?.automatic == true -> 2
            s != null || m != null -> 1
            else -> 0
        }
    }

    @JvmStatic fun forget(p: CorrectionModel.Pair) { if (model.forget(p.typed, p.word, p.swiped)) { if (p.swiped) dev.vibeboard.swipe.SwipeTyping.forgetHints(); CorrStore.rewrite() } }

    /** "Forget all" (and "Delete everything collected"): memory, file and backup copy */
    @JvmStatic fun forgetAll() {
        try { android.os.Handler(android.os.Looper.getMainLooper()).post { tracker.reset() } } catch (_: Throwable) {}
        model.clear()
        dev.vibeboard.swipe.SwipeTyping.forgetHints()
        CorrStore.erase()
    }

    const val COUNT_NEW = "corrections.new_pair"
    const val COUNT_TARGET_DOUBTED = "corrections.target_doubted"
    const val COUNT_CORRECTED = "corrections.corrected"
    const val COUNT_APPLIED = "corrections.applied_kept"
    const val COUNT_UNDONE = "corrections.undone"
    /** a committed word was replaced by a learned pair automatically (kept or undone later) */
    const val COUNT_AUTOMATIC = "corrections.automatic"
    /** a committed word had a learned pair's correction offered in the strip (whatever the user then chose) */
    const val COUNT_OFFERED = "corrections.offered"
}

/**
 * The learned corrections on disk: files/vibeboard/corrections.bin (inside the folder excluded from backup and device transfer), encrypted with its
 * own Keystore keys that work only while the phone is unlocked. Loaded and saved on a background thread; the backup copy follows the backup switch.
 */
object CorrStore {
    private class Rt(val app: Context) {
        private var storeObj: SecureStore? = null
        @Synchronized fun store(): SecureStore = storeObj ?: SecureStore(File(VbCollect.credentialFilesDir(app), "vibeboard/corrections.bin"),
            KeystoreCipher(app, "vb_corr_v1", "vb_corr_open_v1"), LearnedCorrections.model, { SystemClock.uptimeMillis() },
            { !KeystoreCipher.isDeviceLocked(app) }).also { storeObj = it }
        @Volatile var saveScheduled = false
    }

    @Volatile private var rt: Rt? = null
    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-corr").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }
    }
    private fun run(job: () -> Unit) { try { executor.execute { try { job() } catch (_: Throwable) {} } } catch (_: Throwable) {} }

    /** Call once when the input method service (or the settings screen) is created: the pairs are read in the background. */
    @JvmStatic fun init(context: Context) {
        val app = context.applicationContext
        if (rt?.app === app) return
        val r = Rt(app)
        rt = r
        run {
            r.store().load()
            try { LearnedBackup.of(app).afterLoad(BackupTransport.Part.CORRECTIONS, r.store()) } catch (_: Throwable) {}
        }
    }

    fun appPackage(): String? = rt?.app?.packageName

    fun keyguardLocked(): Boolean = rt?.app?.let { app ->
        try { (app.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.let { it.isKeyguardLocked || it.isDeviceLocked } ?: false } catch (_: Throwable) { false }
    } ?: false

    @JvmStatic fun backupPrefChanged() { val r = rt ?: return; run { LearnedBackup.of(r.app).sync(BackupTransport.Part.CORRECTIONS, r.store()) } }

    @JvmStatic fun transportBytes(): ByteArray? = try { rt?.store()?.let { if (it.load() == SecureStore.State.READY) it.transportBytes() else null } } catch (_: Throwable) { null }

    @JvmStatic fun canImport(): Boolean = try { rt?.store()?.load() == SecureStore.State.READY } catch (_: Throwable) { false }

    @JvmStatic fun importOlder(bytes: ByteArray): SecureStore.ImportResult = try {
        rt?.store()?.let { if (it.load() == SecureStore.State.READY) it.importOlder(bytes) else SecureStore.ImportResult.NOT_READY } ?: SecureStore.ImportResult.NOT_READY
    } catch (_: Throwable) { SecureStore.ImportResult.NOT_READY }

    /** the pairs changed: saved a little later (once for a burst of changes) */
    @JvmStatic fun changed() {
        val r = rt ?: return
        // written by the one writer ([dev.vibeboard.collect.SaveHub]) on this store's own thread, soon (what the user taught is small and changes rarely)
        dev.vibeboard.collect.SaveHub.dirty("corrections") {
            try {
                executor.execute {
                    try { if (r.store().save(force = true)) LearnedBackup.of(r.app).afterSave(BackupTransport.Part.CORRECTIONS, r.store()) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    /** after a forget: the file and (if switched on) the backup copy are rewritten at once */
    @JvmStatic fun rewrite() {
        val r = rt ?: return
        run { if (r.store().save(force = true)) LearnedBackup.of(r.app).sync(BackupTransport.Part.CORRECTIONS, r.store()) }
    }

    @JvmStatic fun erase() {
        val r = rt ?: return
        run { r.store().erase(); LearnedBackup.of(r.app).delete(BackupTransport.Part.CORRECTIONS) }
    }

    private const val SAVE_DELAY_S = 20L
}
