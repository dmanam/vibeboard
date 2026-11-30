// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.swipe

import dev.vibeboard.collect.Timing
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.collect.VbLearner
import dev.vibeboard.collect.VbTouch
import dev.vibeboard.collect.KeyGeometry
import dev.vibeboard.collect.Keep
import dev.vibeboard.engine.decode.AssetLm
import dev.vibeboard.engine.decode.KeyboardGeometry
import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.NgramAsset
import dev.vibeboard.engine.decode.UnigramLm
import dev.vibeboard.engine.learn.SwipeAlt
import dev.vibeboard.engine.learn.SwipeLearner
import dev.vibeboard.engine.personal.PersonalLm
import dev.vibeboard.engine.swipe.SwipeCandidate
import dev.vibeboard.engine.swipe.SwipeDecoder
import dev.vibeboard.engine.swipe.Resampled
import dev.vibeboard.engine.swipe.SwipeEnds
import dev.vibeboard.engine.swipe.SwipeKeys
import dev.vibeboard.engine.swipe.SwipeScorer
import dev.vibeboard.engine.swipe.SwipeMix
import dev.vibeboard.engine.swipe.SwipePersonal
import dev.vibeboard.engine.swipe.SwipeSums
import dev.vibeboard.engine.swipe.SwipeParams
import dev.vibeboard.engine.swipe.SwipeTrace
import dev.vibeboard.shadow.DecoderShadow
import dev.vibeboard.shadow.LiveDecoder
import dev.vibeboard.shadow.ShadowTouch
import dev.vibeboard.shadow.UserDict
import dev.vibeboard.typing.LearnedCapitals
import dev.vibeboard.typing.LearnedCorrections
import dev.vibeboard.typing.VbDecoderStrip
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.WordComposer
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.common.StringUtils
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.CapsMode
import helium314.keyboard.latin.InputStyle
import java.util.Locale

/**
 * Swipe typing with the Vibeboard decoder (setting vb_swipe_typing, off by default), in place of HeliBoard's closed-source gesture library.
 *
 * [suggestions] runs on InputLogicHandler's non-UI thread for the finished gesture only (TAIL_BATCH; the updates while the finger moves get
 * nothing, so the strip and the floating preview stay empty during the gesture). It reads the lexicon, the n-gram asset and the snapshot of
 * the user's words that the tap decoder keeps ([DecoderShadow]; the user trie is rebuilt only at idle moments, never from here), decodes the
 * trace with the geometry of the keyboard that is shown, and returns the best three words in the user's form. InputLogic commits the first
 * one (vbCommitSwipe). The language model is the tapped words' (the n-gram with the user's own word and pair counts on top, [PersonalLm]).
 * Privacy: the trace of a swipe is held in memory until its outcome is known (two more words committed, or the field's end, as for the taps; a swiped word
 * changed by hand before that is not kept as it was), then reduced to the 25 sums of [SwipeSums] if the collection gating allows it, and dropped; nothing
 * else of it is kept.
 */
object SwipeTyping {
    const val BEAM = 400
    const val SUGGESTIONS = 3

    // counters (numbers only)
    const val C_MADE = "swipe.made"
    const val C_NO_RESULT = "swipe.no_result"
    const val C_DELETED = "swipe.deleted"
    const val C_PAIR_AUTOMATIC = "swipe.pair_automatic"
    const val C_PAIR_OFFERED = "swipe.pair_offered"
    fun keptCounter(slot: Int) = when (slot) { 1 -> "swipe.kept.first"; 2 -> "swipe.kept.second"; 3 -> "swipe.kept.third"; else -> "swipe.kept.none" }
    const val T_DECODE = "swipe_decode"
    const val T_FIT = "swipe_fit"

    private val lock = Any()
    private var decoder: SwipeDecoder? = null
    private var decLex: Lexicon? = null
    private var decGeom: KeyboardGeometry? = null
    private var decParams: SwipeParams? = null
    private var lm: LanguageModel? = null
    private var lmLex: Lexicon? = null
    private var lmAsset: NgramAsset? = null
    private var geomKb: Keyboard? = null
    private var geom: KeyboardGeometry? = null
    private var keyGeom: KeyGeometry? = null

    /** tests: the geometry to decode with (the test keyboard has no keys) */
    @Volatile @JvmField var geometryForTest: KeyboardGeometry? = null
    /** tests: what happened to each swiped word (the counter names, in order) */
    @JvmField val outcomesForTest = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile @JvmField var decodesForTest = 0
    /** tests: the sums of a kept swipe are computed and handed to the collector at once, on the calling thread */
    @Volatile @JvmField var inlineForTest = false

    /** the defaults (section 3 of docs/engine-swipe.md) with the app's beam */
    fun params() = SwipeParams().also { it.beam = BEAM }

    // ---- personal parameters (vb_swipe_personal): fitted at idle moments from the stored sums (older weeks fade, [SwipeSums.faded]), picked up by the next swipe

    /** the parameters fitted from the user's kept swipes; null: the defaults */
    @Volatile var personal: SwipeParams? = null; private set
    /** kept swipes behind [personal], after the fading of older weeks (0: defaults) */
    @Volatile @JvmStatic var personalSwipes = 0; private set
    /** the sums [personal] was fitted from; null: not fitted yet (an empty array: fitted from nothing) */
    @Volatile private var fittedFrom: DoubleArray? = null
    private val fitting = java.util.concurrent.atomic.AtomicBoolean(false)

    /** An idle moment (field ended, keyboard hidden): refits off the main thread if the stored sums changed. Never during typing. */
    @JvmStatic fun idleMoment() {
        val sv = Settings.getValues() ?: return
        if (!sv.mVbTyping.swipeTyping) return
        readHints()
        if (!sv.mVbTyping.swipePersonal) return
        if (!fitting.compareAndSet(false, true)) return
        VbCollect.background(Runnable {
            try { refit(VbCollect.data()?.stats?.swipeSumsForFit()) } finally { fitting.set(false) }
        })
    }

    /** Fits [sums] (null: none) unless they are the ones the current fit came from. */
    @JvmStatic fun refit(sums: DoubleArray?) {
        val key = sums ?: DoubleArray(0)
        if (fittedFrom?.contentEquals(key) == true) return
        val t0 = System.nanoTime()
        val r = if (sums == null) null else SwipePersonal.fit(sums, params())
        if (r == null || r.fallback) { personal = null; personalSwipes = 0 } else { personal = r.params; personalSwipes = r.swipes }
        fittedFrom = key.clone()
        Timing.record(T_FIT, (System.nanoTime() - t0) / 1e6f, 1)
    }

    /** The collected data was erased: the parameters fitted from it go too. */
    @JvmStatic fun forgetPersonal() { personal = null; personalSwipes = 0; fittedFrom = null; pending = null; last = null; afterDelete = null; earlier = null; synchronized(waiting) { waiting.clear() }; forgetHints() }

    private fun current(): SwipeParams {
        val sv = Settings.getValues()
        return if (sv != null && sv.mVbTyping.swipePersonal) personal ?: defaults else defaults
    }
    private val defaults = params()

    // ---- hints: the words the user writes most, scored for every swipe whether or not the search finds them (SwipeDecoder.withHints; memory only)

    /** the most frequent words of the personal store, read at idle moments */
    @Volatile private var hints: List<String> = emptyList()
    @Volatile private var hintsReadMs = 0L
    private val readingHints = java.util.concurrent.atomic.AtomicBoolean(false)
    /** how many of them, and how often they are read at most */
    const val HINT_WORDS = 2000
    const val HINT_NEXT = 15
    private const val HINTS_MS = 60_000L

    private fun readHints() {
        val now = android.os.SystemClock.uptimeMillis()
        if (hintsReadMs != 0L && now - hintsReadMs < HINTS_MS || !readingHints.compareAndSet(false, true)) return
        hintsReadMs = maxOf(1L, now)
        val job = Runnable {
            // and the words the user has put in the place of swipes: what the search missed once it may miss again
            try { val l = LinkedHashSet(dev.vibeboard.personal.VbPersonal.frequentWords(HINT_WORDS)); for (p in LearnedCorrections.swipePairs()) l += p.word.lowercase(Locale.ROOT); if (l.isNotEmpty()) hints = l.toList() } catch (_: Throwable) {} finally { readingHints.set(false) }
        }
        if (inlineForTest) job.run() else VbCollect.background(job).also { if (VbCollect.data() == null) readingHints.set(false) }
    }

    /** tests: how many hint words are held */
    @JvmStatic fun hintCountForTest() = hints.size

    /** Words were removed from the personal store: the list is read again. */
    @JvmStatic fun forgetHints() { hints = emptyList(); hintsReadMs = 0L }

    // ---- the last swipes, until their outcome is known (memory only: dropped at the outcome, never stored)

    private class Decoded(val trace: SwipeTrace, val geometry: KeyboardGeometry, val keyGeometry: KeyGeometry?, val params: SwipeParams, val words: List<String>,
                          /** the decoder's whole ranked list (memory only, for the final word's rank) and the swipe's row of numbers (null: not collected) */
                          val all: List<SwipeCandidate> = emptyList(), val row: IntArray? = null, val context: List<String> = emptyList(),
                          /** whether the taps' statistics were collected at the swipe, and the gate's ticket then: nothing is learned later from a swipe of a private field */
                          val collect: Boolean = false, val ticket: Int = -1,
                          /** what the learned corrections did ([Pairing]) and the numbers the mixture's learner needs ([Judged]); null: nothing may be learned */
                          val pairing: Pairing? = null, val judged: Judged? = null) {
        /** the form with capitals the user gave the swiped word with Shift ([LearnedCapitals.swipedForm]); null: none */
        @Volatile var capital: String? = null
        /** the swipe deleted right before this one, in whose place this one was made (at most [MAX_ATTEMPTS] in a row): perhaps meant for the word that stands in the end */
        @Volatile var earlier: Decoded? = null
    }
    /** the swipe came out as [top]; [placed]: a learned correction's word that was put in its place; [start]: at a sentence start */
    private class Pairing(val top: String, val placed: String?, val start: Boolean)
    /** the candidates a swipe is judged by, with the weights that are the default for them ([key] 0: without the model) */
    private class Judged(val key: Int, val w0: DoubleArray, val words: List<String>, val alts: List<SwipeAlt>)

    @Volatile private var last: Decoded? = null
    @Volatile private var pending: Decoded? = null
    /** the last finished swipe gave no word (InputLogicHandler then hands the previous strip to the commit: it must commit nothing) */
    @Volatile private var noResult = false
    @JvmStatic fun noResult(): Boolean = noResult

    /** The suggestions for a batch input (a gesture); empty for the updates during the gesture, a password field, or a trace that is not a swipe. */
    @JvmStatic fun suggestions(composer: WordComposer, ngramContext: NgramContext, keyboard: Keyboard, inputStyle: InputStyle, sequenceNumber: Int,
                               capsMode: CapsMode, locale: Locale, user: UserDict?): SuggestedWords {
        if (inputStyle != InputStyle.TAIL_BATCH) return SuggestedWords.emptyInstance
        val sv = Settings.getValues()
        last = null
        noResult = true
        if (sv.mInputAttributes.mIsPasswordField) return SuggestedWords.emptyInstance
        VbLearner.live = sv.mVbTyping.learnedWeights   // the learned decision weights act (switch, off by default), as Suggest sets it for typed words
        val d = try { decode(composer.inputPointers, ngramContext, keyboard, user) } catch (_: Throwable) { timing("swipe_failed", 0f); null }
        if (d == null || d.words.isEmpty()) { count(C_NO_RESULT); return SuggestedWords.emptyInstance }
        val out = ArrayList<SuggestedWordInfo>(d.words.size)
        val raw = ArrayList<String>(d.words.size)
        for (w in d.words) {
            val shown = form(w, capsMode, locale, SwipeLanguage.autoI(sv.mVbTyping.autoIActive, locale), sv.mVbTyping.learnedCapitalsActive)
            if (out.any { it.word == shown }) continue
            out += SuggestedWordInfo(shown, "", SuggestedWordInfo.MAX_SCORE - out.size, SuggestedWordInfo.KIND_CORRECTION, Dictionary.DICTIONARY_USER_TYPED,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
            raw += w
        }
        noResult = false
        // the strip's words in strip order, for the outcome; the row's strip columns follow what is shown
        d.row?.let { r -> for (c in 0 until minOf(SwipeLog.CANDS, d.all.size)) r[SwipeLog.HEAD.size + c * SwipeLog.CAND.size + 4] = raw.indexOf(d.all[c].word) }
        d.row?.let { r -> r[SwipeLog.ix("committed")] = d.all.indexOfFirst { it.word == raw[0] } }
        last = Decoded(d.trace, d.geometry, d.keyGeometry, d.params, raw, d.all, d.row, d.context, d.collect, d.ticket, d.pairing, d.judged)
        return SuggestedWords(out, null, out[0], true, false, false, inputStyle, sequenceNumber)
    }

    /**
     * The word as it is committed: Shift (or caps lock) as HeliBoard applies it to gestures; otherwise the learned capital form if there is
     * one, the automatic I forms, else lower case (the lexicon is lower case).
     */
    @JvmStatic fun form(word: String, capsMode: CapsMode, locale: Locale, autoI: Boolean, learned: Boolean): String = when (capsMode) {
        CapsMode.MANUAL_LOCKED -> word.uppercase(locale)
        CapsMode.OFF -> (if (learned) LearnedCapitals.formFor(word) else null) ?: VbDecoderStrip.decoderWord(word, autoI)
        else -> StringUtils.capitalizeFirstCodePoint(VbDecoderStrip.decoderWord(word, autoI), locale)
    }

    private fun decode(p: InputPointers, ngramContext: NgramContext, keyboard: Keyboard, user: UserDict?): Decoded? {
        val n = p.pointerSize
        if (n < 2) return null
        val kg = geometryForTest ?: geometryOf(keyboard) ?: return null
        val parts = DecoderShadow.lexiconParts() ?: return null
        val lexicon = parts.lexicon
        val uw = if (user != null) DecoderShadow.userWords(lexicon, user) else null
        val context = if (parts.asset != null) LiveDecoder.contextFrom(ngramContext.extractPrevWordsContextArray()) else emptyList()
        val pad = VbTouch.viewPadding()
        val xs = IntArray(n) { p.xCoordinates[it] - pad[0] }
        val ys = IntArray(n) { p.yCoordinates[it] - pad[1] }
        val ts = IntArray(n) { p.times[it] }
        val params = current()
        val found = synchronized(lock) {
            var d = decoder
            // new parameters are picked up here, at the start of a swipe, never during one
            if (d == null || decLex !== lexicon || decGeom !== kg || decParams !== params) {
                d = SwipeDecoder(lexicon, kg, params); decoder = d; decLex = lexicon; decGeom = kg; decParams = params
            }
            if (d.userLex !== uw) d.userLex = uw
            var m = lm
            if (m == null || lmLex !== lexicon || lmAsset !== parts.asset) {
                // the tapped words' language model (LiveDecoder.newDecoder): the background with the user's own words on top; with the store switched off, not loaded or
                // not allowed here the scores are the background's exactly. An instance of its own (scratch state), used under [lock] only
                val base: LanguageModel = parts.asset?.let { AssetLm(it, lexicon, parts.chars) } ?: UnigramLm(lexicon, parts.chars)
                val uni = UnigramLm(lexicon, parts.chars)
                m = PersonalLm(base, { w -> uni.lp(w) }, lexicon) { dev.vibeboard.personal.VbPersonal.modelForUse() }
                lm = m; lmLex = lexicon; lmAsset = parts.asset
            }
            // a word swipe that runs on to the space bar means the word, then the space: the way down to the bar is not part of the word (the commit adds the
            // space; SwipeEnds); if nothing decodes from what is left, the trace cut only at the bar
            val raw = SwipeTrace(xs, ys, ts)
            val atBar = SwipeEnds.trimSpace(raw, kg) ?: return null
            var trace = SwipeEnds.trimRunOn(raw, kg) ?: atBar
            val t0 = System.nanoTime()
            // the whole ranked list is kept in memory until the outcome (the final word's rank); the strip and the model see the best of it, as before
            val own = if (dev.vibeboard.personal.VbPersonal.modelForUse() == null) emptyList() else (m as PersonalLm).continuations(context, HINT_NEXT, knownOnly = true) + hints
            var all = d.decode(trace, context, m, ALL, own)
            if (all.isEmpty() && trace !== atBar) { trace = atBar; all = d.decode(trace, context, m, ALL, own) }
            timing(T_DECODE, (System.nanoTime() - t0) / 1e6f)
            decodesForTest++
            val trimmed = if (trace === raw) 0 else if (trace === atBar) 2 else 1
            Found(trace, all, if (geometryForTest != null) keyGeometryForTest else keyGeom, trimmed)
        }
        // the model's re-ranking (SwipeModel): waits at most SwipeModel.WAIT_MS on this thread, never on the main thread; else the decoder's order
        // without an answer in time the decoder's order stands, or that of the learned weights (switch vb_learned_weights) once they moved
        val w0 = doubleArrayOf(1.0, 1 / params.alpha, 1 / params.alpha)
        val learned = VbLearner.liveSwipe(0, w0)
        val ordered = if (learned == null) found.all else found.all.sortedByDescending { SwipeLearner.score(alt(it, 0.0), learned) }
        val best = ordered.take(maxOf(SUGGESTIONS, SwipeMix.CANDIDATES))
        var ranked = SwipeModel.rerank(best, VbCollect.collecting())
        val info = SwipeModel.lastInfo
        val sv = Settings.getValues()
        val start = ngramContext.isBeginningOfSentenceContext
        // a learned correction: the word the user keeps putting in the place of this one, if it is among the swipe's candidates
        val top = ranked.firstOrNull()?.word
        var placed: String? = null
        if (top != null && sv != null) {
            val byWord = found.all.associateBy { it.word }
            val pair = LearnedCorrections.swipeLookup(top, start, sv.mVbTyping, byWord.keys)
            val c = pair?.let { byWord[it.pair.word] }
            if (pair != null && c != null && c.word != top) {
                if (pair.automatic) { ranked = listOf(c) + ranked.filter { it !== c }; placed = c.word; count(C_PAIR_AUTOMATIC) }
                else if (ranked.take(SUGGESTIONS).none { it === c }) { ranked = ranked.take(SUGGESTIONS - 1) + c + ranked.drop(SUGGESTIONS - 1).filter { it !== c }; count(C_PAIR_OFFERED) }
            }
        }
        ranked = ranked.take(SUGGESTIONS)
        val pairing = if (top != null && sv != null && LearnedCorrections.allowed(sv)) Pairing(top, placed, start) else null
        // the model's scores, aligned with the decoder's own order (it was asked about the same words, perhaps in another order)
        val asked = best.take(SwipeMix.CANDIDATES).map { it.word }
        val five = found.all.take(SwipeLearner.CANDS)
        val scores = info?.scores?.let { s -> DoubleArray(five.size) { i -> asked.indexOf(five[i].word).let { j -> if (j in s.indices) s[j] else Double.NaN } } }
        val judged = if (Keep.ticket() < 0 || five.size < 2) null
            else if (scores == null) Judged(0, w0, five.map { it.word }, five.map { alt(it, 0.0) })
            else Judged(SwipeModel.learnerKey(), SwipeModel.defaults(), five.map { it.word }, five.mapIndexed { i, c -> alt(c, scores[i]) })
        val row = if (logging()) try {
            SwipeLog.row(VbCollect.dayNumber(), dev.vibeboard.collect.BuildMark.versionCode, found.all, found.all.size, ranked.map { it.word },
                info?.let { SwipeModel.Info(it.status, it.waitMs, scores) }, found.trace, kg, found.trimmed, SwipeLog.lastStart, dev.vibeboard.collect.VbPosture.deciding.ordinal,
                1.0 - dev.vibeboard.collect.VbPosture.posterior()[0], if (params === defaults) 0 else personalSwipes)
        } catch (_: Throwable) { null } else null
        SwipeLog.lastStart = null
        return Decoded(found.trace, kg, found.keyGeometry, params, ranked.map { it.word }, found.all, row, context, VbCollect.collectingTaps(), Keep.ticket(), pairing, judged)
    }

    private fun alt(c: SwipeCandidate, model: Double) = SwipeAlt(c.logLik, c.logLmBase, c.logLm - c.logLmBase, model)

    private class Found(val trace: SwipeTrace, val all: List<SwipeCandidate>, val keyGeometry: KeyGeometry?, val trimmed: Int)

    /** the swipe's row of numbers is made where the taps' statistics are collected (the same gate), and in tests */
    private fun logging(): Boolean = logForTest || VbCollect.collectingTaps()
    /** tests: rows are made without a collection runtime */
    @Volatile @JvmField var logForTest = false

    /** the most words of the decoder's ranked list kept for the final word's rank (the search shortlists at most 64) */
    const val ALL = 64

    /** Decode timings only where data is collected (numbers only, as for "suggest"): a swipe in a password, incognito or no-learning
     *  field, or with collection off, leaves no trace in the statistics, not even a count. */
    private fun timing(stage: String, ms: Float) { if (VbCollect.collecting()) Timing.record(stage, ms, 1) }

    /** tests: the collection's geometry that goes with [geometryForTest] */
    @Volatile @JvmField var keyGeometryForTest: KeyGeometry? = null

    private fun geometryOf(kb: Keyboard): KeyboardGeometry? = synchronized(lock) {
        if (kb === geomKb) return geom
        val k = VbTouch.geometryFor(kb)
        val g = k?.let { ShadowTouch.keyboardGeometry(it) }?.takeIf { ShadowTouch.usable(it) }
        geomKb = kb; geom = g; keyGeom = k
        return g
    }

    // ---- what became of a swiped word (InputLogic reports, main thread): counters, and the sums of a kept swipe

    @JvmStatic @JvmOverloads fun committed(capital: String? = null) {
        finishDeleted()
        pending = last?.also { it.capital = capital; it.earlier = earlier }
        last = null; earlier = null
        count(C_MADE); dev.vibeboard.collect.VbPosture.onSwipe()
        if (hints.isEmpty()) readHints()   // the first swipes after a start (the list is otherwise read when a field ends)
    }

    /** a swipe that was kept, for [word] (lower case as in the lexicon), until [WINDOW] more words were committed; [row] null: nothing to log (its row is written) */
    private class Waiting(val d: Decoded, val word: String, val slot: Int, var later: Int, val row: IntArray?) {
        /** the word was re-opened or deletion into it began: the next committed word says what became of it */
        var reopened = false
    }
    private val waiting = ArrayDeque<Waiting>()
    /** words committed after a kept swipe before it teaches (as the taps' labels wait, Collector.advanceWindow) */
    const val WINDOW = 2
    /** deleted swipes in a row that are held for the word typed or swiped in the end */
    const val MAX_ATTEMPTS = 3

    /**
     * The word stayed (slot 1) or the strip's second or third word replaced it: its swipe is kept, for that word, and waits for [WINDOW] more words before it
     * teaches anything. [recommitted]: the kept word is about to be committed again (a strip pick), which is no later word.
     */
    @JvmStatic @JvmOverloads fun kept(slot: Int, recommitted: Boolean = false) {
        count(keptCounter(slot))
        val d = pending ?: return
        pending = null
        val word = d.words.getOrNull(slot - 1)
        if (word == null) { d.row?.let { SwipeLog.outcome(it, SwipeLog.OUT_REPLACED, slot, -2, slot - 1); submit(it) }; return }
        synchronized(waiting) { waiting.addLast(Waiting(d, word, slot, if (recommitted) -1 else 0, d.row)) }
    }

    /** The swiped [text] was re-opened as the composing word, or the user began to delete into it: what is committed next says whether it stays (main thread). */
    @JvmStatic fun reopened(text: CharSequence?) {
        val w = text?.toString()?.trim()?.lowercase(Locale.ROOT)?.replace('\u2019', '\'') ?: return
        synchronized(waiting) { waiting.lastOrNull { it.word == w }?.reopened = true }
    }

    /** The window of [x] is over: the swipe taught its word (a re-opened one whose fate is unknown teaches nothing). */
    private fun settle(x: Waiting) {
        if (x.reopened) { x.row?.let { SwipeLog.outcome(it, SwipeLog.OUT_FIXED, 0, -2, -2); submit(it) }; return }
        x.row?.let { r ->
            SwipeLog.outcome(r, if (x.slot <= 1) SwipeLog.OUT_KEPT else SwipeLog.OUT_REPLACED, if (x.slot <= 1) 0 else x.slot, x.d.rankOf(x.word), x.slot - 1)
            submit(r)
        }
        if (x.slot > 0) { learn(x.d, x.word); outcome(x.d, x.word, x.slot != 1); teachAttempts(x.d.earlier, x.word) }
        else {   // typed by taps after the swipe (and those before it) was deleted: evidence for the typed word wherever a trace fits it
            teachAttempts(x.d, x.word)
            if (Keep.allowed(x.d.ticket)) dev.vibeboard.personal.VbPersonal.onSwipeConfirmed(x.word)
        }
        if (x.slot <= 1) x.d.capital?.let { if (Keep.allowed(x.d.ticket)) LearnedCapitals.swipeKept(it) }
    }

    /** [w] was committed in place of the kept word of [x], changed by hand: the trace was meant for [w] if the search had found it, else it teaches nothing. */
    private fun fixed(x: Waiting, w: String) {
        x.row?.let { SwipeLog.outcome(it, SwipeLog.OUT_FIXED, 0, x.d.rankOf(w), x.d.words.indexOf(w)); submit(it) }
        if (w == x.word) return
        if (x.slot > 0 || x.d.meant(w)) {
            if (x.d.fits(w)) learn(x.d, w)
            outcome(x.d, w, true)
        }
        teachAttempts(x.d.earlier, w)
    }

    /** [d] and the swipes deleted right before it ([Decoded.earlier]) */
    private fun attempts(d: Decoded?): Sequence<Decoded> = generateSequence(d) { it.earlier }
    /** Each of those swipes that was meant for [w], the word that stands in their place, teaches it. */
    private fun teachAttempts(d: Decoded?, w: String) { for (a in attempts(d)) if (a.meant(w)) { learn(a, w); outcome(a, w, true) } }

    /** What [d]'s swipe ended as, for the learned corrections and the mixture's learner ([byUser]: the user put it there); nothing from a private field, at the swipe or now. */
    private fun outcome(d: Decoded, word: String, byUser: Boolean) {
        if (!Keep.allowed(d.ticket)) return
        d.pairing?.let { p -> LearnedCorrections.swipeFinished(p.top, word, p.start, byUser && word != p.top && d.fits(word), if (p.placed != null && word == p.top) p.placed else null) }
        d.judged?.let { j ->
            val y = j.words.indexOf(word); val acting = j.words.indexOf(d.words.getOrNull(0))
            if (y >= 0 && acting >= 0) VbLearner.onSwipe(j.key, j.w0, j.alts, y, acting, byUser && y != acting)
        }
    }

    private fun Decoded.rankOf(w: String) = all.indexOfFirst { it.word == w }
    /**
     * Whether the trace fits [w], a word that came in this swipe's place: its shape score is within [SwipeDecoder.EVIDENCE_MARGIN] of the best candidate's, whether or not the search found it or
     * any dictionary has it (a name). Otherwise the user changed their mind, and the trace says nothing about it.
     */
    private fun Decoded.fits(w: String): Boolean = try {
        val best = all.maxOfOrNull { it.logLik }
        val shape = all.getOrNull(rankOf(w))?.logLik ?: if (best == null) null else shapeFor(w)
        best != null && shape != null && shape >= best - SwipeDecoder.EVIDENCE_MARGIN
    } catch (_: Throwable) { false }
    private fun Decoded.shapeFor(w: String): Double? {
        val k = SwipeKeys.pathKeys(w)?.takeIf { it.size >= 2 } ?: return null
        val r = Resampled.of(trace, geometry.pitch, params.step, params.minPoints, params.maxPoints, params.minLength) ?: return null
        return SwipeScorer(SwipeKeys(geometry, params), params).logLik(r, k)
    }
    /** whether this swipe, which was not kept, was meant for [w]: the trace fits it, and it is not the word that was rejected */
    private fun Decoded.meant(w: String) = w != words.getOrNull(0) && fits(w)

    /** The sums of [d]'s trace for [word]: the same gating as every other statistic, at the swipe and now; nothing is computed otherwise. */
    private fun learn(d: Decoded, word: String) {
        val g = d.keyGeometry ?: return
        if (!d.collect || !Keep.allowed(d.ticket) || !VbCollect.collectingTaps()) return
        val job = Runnable { SwipeSums.of(d.trace, word, d.geometry, defaults)?.let { if (Keep.allowed(d.ticket)) VbCollect.swipeKept(g, it, inlineForTest) } }
        if (inlineForTest) job.run() else VbCollect.background(job)
    }

    /** The waiting swipes are decided now, and the last one ([andLast]) counts as kept: the field ends or was emptied (a send), the keyboard hides. */
    private fun flush(andLast: Boolean) {
        if (andLast && pending != null) kept(1)
        val all = synchronized(waiting) { waiting.toList().also { waiting.clear() } }
        for (x in all) settle(x)
        finishDeleted()
    }

    /** The cursor was moved by something else than typing. [emptied]: the field lost its text (a send). Otherwise the last swipe's fate is unknown: it teaches nothing. */
    @JvmStatic fun cursorMoved(emptied: Boolean) {
        if (!emptied) { pending?.row?.let { submit(it) }; pending = null }
        flush(emptied)
    }

    /** Backspace right after the swipe removed the word: it teaches nothing for that word; it waits for the word typed or swiped in its place, which it teaches if the trace fits it ([fits]) */
    @JvmStatic fun deleted() {
        finishDeleted()
        val d = pending
        pending = null
        if (d != null) { d.row?.let { SwipeLog.outcome(it, SwipeLog.OUT_DELETED, 0, -2, -2) }; afterDelete = d }
        count(C_DELETED); count(keptCounter(0))
    }

    /** a deleted swipe whose row waits for the next word (memory only) */
    @Volatile private var afterDelete: Decoded? = null
    /** a deleted swipe whose candidates hold the word just swiped in its place, until that swipe's [committed] */
    @Volatile private var earlier: Decoded? = null

    /**
     * A word was committed (VbCollect.onCommit, main thread): if a swiped word was just deleted, this is what came in its place: typed by taps or
     * swiped again ([batch]), and the words kept before see one more word. Its rank among the deleted swipe's candidates goes into that swipe's row; if the search had not found it, whether it is in
     * the lexicons and its shape and language-model scores for that trace (computed off the main thread). The word itself is not kept.
     */
    @JvmStatic fun wordCommitted(word: String, batch: Boolean) {
        val w = word.trim().lowercase(Locale.ROOT).replace('\u2019', '\'')
        val isWord = w.isNotEmpty() && w.all { it.isLetter() || it == '\'' }
        val done = ArrayList<Waiting>()
        synchronized(waiting) {
            // a re-opened swiped word: committed as it was it goes on waiting; anything else is what it was changed into
            val x = waiting.lastOrNull { it.reopened }
            if (x != null && x.word == w) x.reopened = false
            else if (x != null) { waiting.remove(x); done += x }
            for (o in waiting) if (o !== x) o.later++
            while (waiting.isNotEmpty() && waiting.first().later >= WINDOW && !waiting.first().reopened) done += waiting.removeFirst()
        }
        for (x in done) if (x.reopened) fixed(x, w) else settle(x)
        afterDeleted(w, isWord, batch)
    }

    private fun afterDeleted(w: String, isWord: Boolean, batch: Boolean) {
        val d = afterDelete ?: return
        afterDelete = null
        if (batch) earlier = d.also { if (attempts(it).count() >= MAX_ATTEMPTS) it.earlier = null }   // judged by the word that stands in the end (settle)
        else if (isWord && attempts(d).any { it.meant(w) }) synchronized(waiting) { waiting.addLast(Waiting(d, w, 0, 0, null)) }
        val r = d.row ?: return
        if (!isWord) { submit(r); return }   // not a word (punctuation, digits): the row stays "deleted"
        val rank = d.rankOf(w)
        SwipeLog.outcome(r, if (batch) SwipeLog.OUT_RESWIPED else SwipeLog.OUT_RETYPED, 0, rank, d.words.indexOf(w))
        if (rank >= 0) { submit(r); return }
        val job = Runnable {
            try {
                val sc = scoreWord(d, w)
                SwipeLog.finalScores(r, sc.first, sc.second, sc.third)
            } catch (_: Throwable) {}
            submit(r)
        }
        if (inlineForTest) job.run() else VbCollect.background(job)
    }

    /** a deleted swipe's row that nothing came after (field ended, another swipe): stored as "deleted" */
    private fun finishDeleted() { afterDelete?.row?.let { submit(it) }; afterDelete = null }

    /** In the lexicons; the shape log-likelihood of [w] for the swipe's trace (null: no path); its language-model score in the swipe's context. */
    private fun scoreWord(d: Decoded, w: String): Triple<Boolean, Double?, Double?> = synchronized(lock) {
        val dec = decoder ?: return Triple(false, null, null)
        val inLex = dec.lex.indexOf(w) >= 0 || (dec.userLex?.indexOf(w) ?: -1) >= 0
        val shape = dec.shapeOf(d.trace, w)?.takeIf { it.isFinite() }
        // the background alone: a personal weight is relative to the other candidates, there are none here
        val lmScore = ((lm as? PersonalLm)?.base ?: lm)?.score(d.context, listOf(w))?.getOrNull(0)?.takeIf { it.isFinite() }
        Triple(inLex, shape, lmScore)
    }

    private fun submit(r: IntArray) { if (logForTest) rowsForTest.add(r.clone()) else try { VbCollect.swipeLogRow(r, inlineForTest) } catch (_: Throwable) {} }
    /** tests: the rows that would have been stored */
    @JvmField val rowsForTest = java.util.Collections.synchronizedList(ArrayList<IntArray>())

    /** A field's end or the keyboard hidden: nothing waits longer (before the collection's own field end, which closes the gate). */
    @JvmStatic fun fieldEnded() = flush(true)

    private fun count(name: String) {
        if (name.startsWith("swipe.kept") || name == C_DELETED) outcomesForTest.add(name)
        try { VbCollect.countOnly(name) } catch (_: Throwable) {}
    }

    fun reset() {
        synchronized(lock) { decoder = null; decLex = null; decGeom = null; decParams = null; lm = null; lmLex = null; lmAsset = null; geomKb = null; geom = null; keyGeom = null }
        last = null; pending = null; afterDelete = null; earlier = null; synchronized(waiting) { waiting.clear() }; rowsForTest.clear()
    }
}

/** Which typing rules of the swipe path depend on the language: the automatic "I" forms are English only (the typing path guards them the same way, Suggest). */
object SwipeLanguage {
    /** whether the automatic "I" applies to swiped words in [locale], given the setting [autoI] */
    @JvmStatic fun autoI(autoI: Boolean, locale: java.util.Locale): Boolean = autoI && locale.language == "en"
}
