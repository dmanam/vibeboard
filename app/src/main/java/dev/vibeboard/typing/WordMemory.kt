// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.common.CoordinateUtils
import helium314.keyboard.latin.InputStyle
import helium314.keyboard.latin.LastComposedWord
import helium314.keyboard.latin.RichInputConnection
import helium314.keyboard.latin.WordComposer
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.SettingsValues
import helium314.keyboard.latin.suggestions.PunctuationSuggestions
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.SuggestedWords

/**
 * Remembers the last [MAX_WORDS] words committed in the current field (RAM only), so that going back to a word
 * (backspace over the separator, or a tap) shows the candidates the word had while it was typed, with the original touch
 * data. A remembered word is only used if the text in the field really matches (the word itself and the few characters
 * in front of it), never by position.
 *
 * Owned by InputLogic; see the hooks marked "vibeboard" there.
 */
class WordMemory {
    enum class Kind { TYPED, AUTOCORRECTED, PICKED }

    private class Entry(
        var committed: String,
        val typed: String,
        var kind: Kind,
        val pointers: InputPointers,
        val candidates: List<SuggestedWordInfo>,
        val typedWordInfo: SuggestedWordInfo?,
        val typedWordValid: Boolean,
        val inputStyle: InputStyle,
        /** the characters in front of the word when it was committed; empty if it was the start of the field */
        val contextBefore: String,
        /** made outside the composing path ([rememberCorrection]): the strip shows the word and the typed string even without candidates */
        val forced: Boolean = false,
        /** a swiped word ([onSwipe]): it has no touch points to restore (a trace is never kept here) */
        val swiped: Boolean = false,
    )

    // newest first
    private val entries = ArrayList<Entry>()
    private var jumped = false

    // what the composer shows right now, if it came from the memory
    private var resumedEntry: Entry? = null
    private var resumedText: String? = null
    private var resumedSuggestions: SuggestedWords? = null
    /** characters of a resumed split in front of the composing word (see [splitPrefixLength]); 0: not a split */
    private var resumedSplitBefore = 0

    val size get() = entries.size

    /** set by InputLogic around the commit of a join over a stray Space (dev.vibeboard.shadow.StrayJoin): the two tokens as typed ("hel lo"), the entry's typed string */
    @JvmField var joinTyped: String? = null

    /** Text was deleted: an entry whose word (with the characters in front of it) is no longer in [remaining], the whole text before the cursor, is dropped. */
    fun dropDeleted(remaining: CharSequence) {
        val text = remaining.toString()
        entries.removeAll { !text.contains(it.contextBefore + it.committed) && !text.contains(it.contextBefore + it.typed) }
        if (resumedEntry != null && resumedEntry !in entries) { resumedEntry = null; resumedText = null; resumedSuggestions = null; resumedSplitBefore = 0 }
    }

    fun clear() {
        entries.clear()
        resumedEntry = null
        resumedText = null
        resumedSuggestions = null
        resumedSplitBefore = 0
        jumped = false
    }

    /** the cursor was moved by something else than our own input: forget everything unless the next resume finds a remembered word */
    fun onCursorJump() {
        if (entries.isNotEmpty()) jumped = true
    }

    /** called before a composing word is committed */
    fun onCommit(
        sv: SettingsValues, committed: String, info: SuggestedWordInfo?, commitType: Int, composer: WordComposer,
        suggested: SuggestedWords, connection: RichInputConnection
    ) {
        if (!sv.mVbTyping.wordMemory) return
        if (jumped) clear()
        val typed = joinTyped ?: composer.typedWord
        if (sv.mInputAttributes.mIsPasswordField || !composer.isComposingWord || composer.isBatchMode
            || composer.isCursorFrontOrMiddleOfComposingWord || info?.wordToReplace != null
            || typed.isEmpty() || typed.length > MAX_WORD_LENGTH || typed.none { it.isLetter() } || committed.isEmpty()
        ) return
        val kind = when {
            commitType == LastComposedWord.COMMIT_TYPE_MANUAL_PICK -> Kind.PICKED
            committed != typed -> Kind.AUTOCORRECTED
            else -> Kind.TYPED
        }
        val resumed = resumedEntry
        if (resumed != null && composer.isResumedFromMemory && resumedText == typed) {
            // the user looked at the remembered word and committed it again (or picked another candidate): same candidates
            // a split resumed on its last word: only a restore changes the entry (committing the word as it stands leaves the split as it was)
            if (resumedSplitBefore == 0 || committed == resumed.typed) { resumed.committed = committed; resumed.kind = kind }
            resumedEntry = null; resumedSplitBefore = 0
            return
        }
        val before = connection.getTextBeforeCursor(typed.length + CONTEXT_CHARS, 0)?.toString() ?: return
        if (!before.endsWith(typed)) return // not what we think we are committing (combining, lagging editor...)
        val context = before.dropLast(typed.length)
        val candidates = if (suggested !is PunctuationSuggestions && suggested.typedWordInfo?.word == typed) suggested.suggestedWordInfoList else emptyList()
        val pointers = InputPointers(MAX_WORD_LENGTH)
        pointers.copy(composer.inputPointers)
        entries.removeAll { it.typed == typed && it.contextBefore == context }
        entries.add(0, Entry(committed, typed, kind, pointers, candidates.toList(), suggested.typedWordInfo, suggested.typedWordValid,
            suggested.inputStyle, context))
        while (entries.size > MAX_WORDS) entries.removeAt(entries.size - 1)
    }

    /**
     * A swiped word was committed after [contextBefore] (the text in front of it): going back to it shows the words the swipe had in the strip ([suggested], its first
     * word the committed one). Words only, no trace.
     */
    fun onSwipe(sv: SettingsValues, word: String, suggested: SuggestedWords, contextBefore: CharSequence?) {
        if (!sv.mVbTyping.wordMemory || sv.mInputAttributes.mIsPasswordField || contextBefore == null || word.isEmpty() || word.length > MAX_WORD_LENGTH) return
        if (jumped) clear()
        val candidates = suggested.suggestedWordInfoList.toList()
        if (candidates.firstOrNull()?.word != word) return
        val ctx = contextBefore.toString().takeLast(CONTEXT_CHARS)
        entries.removeAll { it.typed == word && it.contextBefore == ctx }
        entries.add(0, Entry(word, word, Kind.PICKED, InputPointers(MAX_WORD_LENGTH), candidates, candidates[0], true, InputStyle.RECORRECTION, ctx, swiped = true))
        while (entries.size > MAX_WORDS) entries.removeAt(entries.size - 1)
    }

    /**
     * The composer was just set to [wordText] by the stock resume code (typed word with key center coordinates).
     * If this is a remembered word, restores the touch data (if the text is the typed string), marks the composer and
     * returns the suggestions to show; otherwise null.
     */
    fun resume(
        sv: SettingsValues, composer: WordComposer, wordText: String, connection: RichInputConnection, charsBeforeCursorInWord: Int, cursorCodePoints: Int
    ): SuggestedWords? {
        if (!sv.mVbTyping.wordMemory || sv.mInputAttributes.mIsPasswordField) return null
        // the editor must agree with what we wrote: nothing is resumed at the start of the field, or from more text than the cursor position allows
        val cursor = connection.expectedSelectionStart
        if (cursor <= 0 || charsBeforeCursorInWord > cursor) return null
        val textBeforeWord = (connection.getTextBeforeCursor(charsBeforeCursorInWord + CONTEXT_CHARS, 0) ?: return null)
            .toString().dropLast(charsBeforeCursorInWord)
        val entry = entries.firstOrNull {
            (wordText == it.committed || wordText == it.typed)
                && (if (it.contextBefore.length < CONTEXT_CHARS) textBeforeWord == it.contextBefore else textBeforeWord.endsWith(it.contextBefore))
        }
        if (entry == null) {
            val split = resumeSplit(composer, wordText, connection, charsBeforeCursorInWord, cursorCodePoints)
            if (split != null) { jumped = false; return split }
            if (jumped) clear()
            return null
        }
        jumped = false
        if (wordText == entry.typed && !entry.swiped) {
            composer.inputPointers.copy(entry.pointers)
        }
        composer.setCursorPositionWithinWord(cursorCodePoints)
        composer.markResumedFromMemory()
        val display = displayFor(entry, wordText)
        resumedEntry = entry
        resumedText = wordText
        resumedSuggestions = display
        resumedSplitBefore = 0
        return display
    }

    /**
     * Whether picking [picked] now restores the typed string of an autocorrected word: the composer shows the correction that was committed, resumed from this
     * memory, and [picked] is the string that was typed for it. Read before the pick is committed (the commit changes the entry).
     */
    fun isRestore(composer: WordComposer, picked: String): Boolean {
        val e = resumedEntry ?: return false
        if (e.kind != Kind.AUTOCORRECTED || !composer.isResumedFromMemory || composer.isBatchMode || resumedText != composer.typedWord || picked != e.typed) return false
        // a split: the composer holds the last of its words (see [resumeSplit]); otherwise the composer holds the whole correction
        return resumedSplitBefore > 0 || composer.typedWord == e.committed
    }

    /**
     * The split of a typed string into several words ("hello world" for "helloworld", dev.vibeboard.shadow.SpaceRepair) is restored like any autocorrection,
     * by tapping the typed string in the strip. The composing word is then only the last of its words: this many characters in front of it (the other words
     * and their spaces) belong to the split and are replaced with it when [picked] is the typed string or the split itself (InputLogic widens the composing region
     * before the pick). 0: not a split, or another pick.
     */
    /**
     * A word the keyboard made outside the composing path ([committed] for the token [typed]: a second Space made the first Space tap the token's last letter,
     * dev.vibeboard.shadow.StrayJoin), with [contextBefore] the text in front of it: remembered like an autocorrection, so that Backspace over its Space
     * re-opens it with the typed token in the strip.
     */
    fun rememberCorrection(sv: SettingsValues, committed: String, typed: String, contextBefore: String) {
        if (!sv.mVbTyping.wordMemory || sv.mInputAttributes.mIsPasswordField || committed.isEmpty() || typed.isEmpty()) return
        if (jumped) clear()
        val ctx = contextBefore.takeLast(CONTEXT_CHARS)
        entries.removeAll { it.typed == typed && it.contextBefore == ctx }
        entries.add(0, Entry(committed, typed, Kind.AUTOCORRECTED, InputPointers(MAX_WORD_LENGTH), emptyList(), null, false, InputStyle.TYPING, ctx, forced = true))
        while (entries.size > MAX_WORDS) entries.removeAt(entries.size - 1)
    }

    /** whether picking [picked] restores the token of a word made at a second Space ([rememberCorrection]) */
    fun isForcedRestore(composer: WordComposer, picked: String): Boolean = resumedEntry?.let { it.forced && !isJoin(it) && isRestore(composer, picked) } == true

    /** whether picking [picked] restores the two tokens of a join over a stray Space (see [isRestore]) */
    fun isJoinRestore(composer: WordComposer, picked: String): Boolean = resumedEntry?.let { isJoin(it) && isRestore(composer, picked) } == true

    private fun isJoin(e: Entry) = e.kind == Kind.AUTOCORRECTED && e.typed.contains(' ') && !e.committed.contains(' ')

    /**
     * A corrected word re-opened from this memory (Backspace over the Space after it) and continued with a letter at its end: the user is extending
     * what they typed ("hel", a stray Space corrected it to another word, Backspace, then "lo"), so the composer is set back to the typed string
     * with its touches and the letter follows it; the whole word is decided at its real end (docs/engine-decoder.md, section "Stray spaces").
     * Returns the typed string (the caller puts it into the editor) or null when this does not apply.
     */
    fun continueTyped(composer: WordComposer): String? {
        val e = resumedEntry ?: return null
        if (e.kind != Kind.AUTOCORRECTED || !composer.isResumedFromMemory || composer.isBatchMode || resumedSplitBefore != 0) return null
        if (composer.isCursorFrontOrMiddleOfComposingWord || resumedText != composer.typedWord || composer.typedWord != e.committed) return null
        if (e.typed == e.committed || e.typed.isEmpty() || !e.typed.all { it.isLetter() || it == '\'' }) return null
        val cps = e.typed.codePoints().toArray()
        composer.setComposingWord(cps, CoordinateUtils.newCoordinateArray(cps.size, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE))
        composer.inputPointers.copy(e.pointers)
        composer.markResumedFromMemory()
        resumedEntry = null; resumedText = null; resumedSuggestions = null
        return e.typed
    }

    fun splitPrefixLength(composer: WordComposer, picked: String): Int =
        resumedEntry?.takeIf { composer.isResumedFromMemory && !composer.isBatchMode && resumedText == composer.typedWord && (picked == it.typed || picked == it.committed) }?.let { resumedSplitBefore } ?: 0

    /**
     * Resume of the last word of a split, with the cursor at its end (Backspace over the space after it, or a tap at its end): the split's words must stand
     * in the text in front of it, after the characters that were in front of the typed string. Shows the word as it is and the typed string to restore.
     */
    private fun resumeSplit(composer: WordComposer, wordText: String, connection: RichInputConnection, charsBeforeCursorInWord: Int, cursorCodePoints: Int): SuggestedWords? {
        if (charsBeforeCursorInWord != wordText.length) return null
        for (e in entries) {
            if (e.kind != Kind.AUTOCORRECTED || !e.committed.contains(' ') || !e.committed.endsWith(" $wordText")) continue
            val prefix = e.committed.dropLast(wordText.length)
            val before = connection.getTextBeforeCursor(wordText.length + prefix.length + CONTEXT_CHARS, 0)?.toString() ?: continue
            if (!before.endsWith(prefix + wordText)) continue
            val ctx = before.dropLast(prefix.length + wordText.length)
            if (if (e.contextBefore.length < CONTEXT_CHARS) ctx != e.contextBefore else !ctx.endsWith(e.contextBefore)) continue
            composer.setCursorPositionWithinWord(cursorCodePoints)
            composer.markResumedFromMemory()
            val inEditor = SuggestedWordInfo(wordText, "", 0, SuggestedWordInfo.KIND_CORRECTION, Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
            val typedInfo = SuggestedWordInfo(e.typed, "", 0, SuggestedWordInfo.KIND_TYPED, Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
            // the strip shows size - 1 items (SuggestedWords.wordCountToShow): the split itself comes third, so that the word and the typed string are both shown;
            // picking the split rewrites the same text (InputLogic widens the composing region over it as for the typed string)
            val splitInfo = SuggestedWordInfo(e.committed, "", 0, SuggestedWordInfo.KIND_CORRECTION, Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
            val display = SuggestedWords(arrayListOf(inEditor, typedInfo, splitInfo), null, inEditor, false, false, false, InputStyle.RECORRECTION, SuggestedWords.NOT_A_SEQUENCE_NUMBER)
            resumedEntry = e; resumedText = wordText; resumedSuggestions = display; resumedSplitBefore = prefix.length
            return display
        }
        return null
    }

    /** the remembered suggestions for the word that is composing right now, if it was resumed from the memory and not edited since */
    fun suggestionsToKeep(composer: WordComposer): SuggestedWords? {
        val text = resumedText ?: return null
        if (!composer.isResumedFromMemory || composer.isBatchMode || composer.typedWord != text) return null
        return resumedSuggestions
    }

    private fun displayFor(entry: Entry, wordText: String): SuggestedWords? {
        if (entry.candidates.size <= 1 && !isJoin(entry) && !entry.forced) return null // nothing worth showing, let the normal code compute suggestions (now with the real touches)
        if (entry.committed == entry.typed) {
            // the word as it was typed: the original list, typed word where it was
            return SuggestedWords(ArrayList(entry.candidates), null, entry.typedWordInfo, entry.typedWordValid,
                false, false, entry.inputStyle, SuggestedWords.NOT_A_SEQUENCE_NUMBER)
        }
        // committed differs from typed: committed word in the middle, typed string to its left, the other candidates after
        val typedInfo = entry.candidates.firstOrNull { it.word == entry.typed && !it.isKindOf(SuggestedWordInfo.KIND_TYPED) }
            ?: entry.typedWordInfo?.takeIf { it.word == entry.typed } ?: SuggestedWordInfo(entry.typed, "", 0, SuggestedWordInfo.KIND_TYPED,
                Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        val committedInfo = entry.candidates.firstOrNull { it.word == entry.committed && !it.isKindOf(SuggestedWordInfo.KIND_TYPED) }
            ?: SuggestedWordInfo(entry.committed, "", 0, SuggestedWordInfo.KIND_CORRECTION,
                Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        val list = ArrayList<SuggestedWordInfo>()
        list.add(committedInfo)
        list.add(typedInfo)
        entry.candidates.filter { it.word != entry.committed && it.word != entry.typed }.distinctBy { it.word }.forEach { list.add(it) }
        // a join: the strip shows size - 1 items (SuggestedWords.wordCountToShow), so the joined word comes once more, third, never shown
        if ((isJoin(entry) || entry.forced) && list.size < 3) list.add(SuggestedWordInfo(entry.committed, "", 0, SuggestedWordInfo.KIND_CORRECTION,
            Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
        // The typed word info of the SuggestedWords is what InputLogic makes the autocorrection (what Space, a mark or Enter commit):
        // it must be the word that is in the editor now, never the other one. The typed string is only restored by tapping it.
        val inEditor = if (wordText == entry.typed) typedInfo else committedInfo
        return SuggestedWords(list, null, inEditor, false, false, false, InputStyle.RECORRECTION, SuggestedWords.NOT_A_SEQUENCE_NUMBER)
    }

    companion object {
        const val MAX_WORDS = 8
        private const val MAX_WORD_LENGTH = 48
        private const val CONTEXT_CHARS = 3
    }
}
