/*
 * Copyright (C) 2012 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.CharacterStyle;

import helium314.keyboard.keyboard.KeyboardSwitcher;
import helium314.keyboard.latin.common.ConstantsKt;
import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.settings.Settings;
import helium314.keyboard.latin.utils.Log;
import android.view.KeyEvent;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.inputmethod.InputConnectionCompat;
import androidx.core.view.inputmethod.InputContentInfoCompat;

import com.android.inputmethod.latin.BinaryDictionary;

import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.common.StringUtils;
import helium314.keyboard.latin.common.StringUtilsKt;
import helium314.keyboard.latin.common.UnicodeSurrogate;
import helium314.keyboard.latin.inputlogic.PrivateCommandPerformer;
import helium314.keyboard.latin.settings.SpacingAndPunctuations;
import helium314.keyboard.latin.utils.CapsModeUtils;
import helium314.keyboard.latin.utils.DebugLogUtils;
import helium314.keyboard.latin.utils.NgramContextUtils;
import helium314.keyboard.latin.utils.StatsUtils;
import helium314.keyboard.latin.utils.TextAtCursor;

import java.util.concurrent.TimeUnit;

/**
 * Enrichment class for InputConnection to simplify interaction and add functionality.
 * <p>
 * This class serves as a wrapper to be able to simply add hooks to any calls to the underlying
 * InputConnection. It also keeps track of a number of things to avoid having to call upon IPC
 * all the time to find out what text is in the buffer, when we need it to determine caps mode
 * for example.
 */
public final class RichInputConnection implements PrivateCommandPerformer {
    private static final String TAG = "RichInputConnection";
    private static final boolean DBG = false;
    private static final boolean DEBUG_PREVIOUS_TEXT = false;
    private static final boolean DEBUG_BATCH_NESTING = false;
    private static final int NUM_CHARS_TO_GET_BEFORE_CURSOR = BinaryDictionary.DICTIONARY_MAX_WORD_LENGTH;
    private static final int NUM_CHARS_TO_GET_AFTER_CURSOR = BinaryDictionary.DICTIONARY_MAX_WORD_LENGTH;
    private static final int INVALID_CURSOR_POSITION = -1;

    /**
     * The amount of time a {@link #reloadTextCache} call needs to take for the keyboard to enter
     * the {@link #hasSlowInputConnection} state.
     */
    private static final long SLOW_INPUT_CONNECTION_ON_FULL_RELOAD_MS = 1000;
    /**
     * The amount of time a {@link #getTextBeforeCursor} or {@link #getTextAfterCursor} call needs
     * to take for the keyboard to enter the {@link #hasSlowInputConnection} state.
     */
    private static final long SLOW_INPUT_CONNECTION_ON_PARTIAL_RELOAD_MS = 200;

    private static final int OPERATION_GET_TEXT_BEFORE_CURSOR = 0;
    private static final int OPERATION_GET_TEXT_AFTER_CURSOR = 1;
    private static final int OPERATION_GET_WORD_RANGE_AT_CURSOR = 2;
    private static final int OPERATION_RELOAD_TEXT_CACHE = 3;
    private static final String[] OPERATION_NAMES = new String[] {
            "GET_TEXT_BEFORE_CURSOR",
            "GET_TEXT_AFTER_CURSOR",
            "GET_WORD_RANGE_AT_CURSOR",
            "RELOAD_TEXT_CACHE"};

    /**
     * The amount of time the keyboard will persist in the {@link #hasSlowInputConnection} state
     * after observing a slow InputConnection event.
     */
    // vibeboard: 10 seconds instead of AOSP's 10 minutes. While it lasts, backspacing into a word brings no suggestions back and
    // nothing is learned or unlearned; one slow answer (an app or the phone busy for a moment) must not cost that for ten minutes.
    // Every slow call starts it again, so an editor that stays slow keeps the keyboard in the slow mode.
    private static final long SLOW_INPUTCONNECTION_PERSIST_MS = TimeUnit.SECONDS.toMillis(10);

    /**
     * This variable contains an expected value for the selection start position. This is where the
     * cursor or selection start may end up after all the keyboard-triggered updates have passed. We
     * keep this to compare it to the actual selection start to guess whether the move was caused by
     * a keyboard command or not.
     * It's not really the selection start position: the selection start may not be there yet, and
     * in some cases, it may never arrive there.
     */
    private int mExpectedSelStart = INVALID_CURSOR_POSITION; // in chars, not code points
    /**
     * The expected selection end.  Only differs from mExpectedSelStart if a non-empty selection is
     * expected.  The same caveats as mExpectedSelStart apply.
     */
    private int mExpectedSelEnd = INVALID_CURSOR_POSITION; // in chars, not code points
    /**
     * This contains the committed text immediately preceding the cursor and the composing
     * text, if any. It is refreshed when the cursor moves by calling upon the TextView.
     */
    private final StringBuilder mCommittedTextBeforeComposingText = new StringBuilder();
    /**
     * This contains the currently composing text, as LatinIME thinks the TextView is seeing it.
     */
    private final StringBuilder mComposingText = new StringBuilder();

    /**
     * This variable is a temporary object used in {@link #commitText(CharSequence,int)}
     * to avoid object creation.
     */
    private final SpannableStringBuilder mTempObjectForCommitText = new SpannableStringBuilder();

    private final InputMethodService mParent;
    private InputConnection mIC;
    private int mNestLevel;
    // vibeboard: this batch contains edits of ours. An editor that applies a batch only at its end (Compose text fields) answers every read
    // inside it with the text from before our edits, so no read may "verify" or "correct" our belief until the batch is over.
    private boolean mVbEditedInBatch = false;

    public boolean vbEditedInBatch() { return mVbEditedInBatch; }

    /** how much text in front of the cursor the keyboard believes it has cached (all of it in a short field) */
    public int vbCachedLength() { return mCommittedTextBeforeComposingText.length() + mComposingText.length(); }

    /**
     * The timestamp of the last slow InputConnection operation
     */
    private long mLastSlowInputConnectionTime = -SLOW_INPUTCONNECTION_PERSIST_MS;

    public RichInputConnection(final InputMethodService parent) {
        mParent = parent;
        mIC = null;
        mNestLevel = 0;
        // vibeboard: what the editor trace shows as the keyboard's own belief
        dev.vibeboard.typing.EditorTrace.belief = new dev.vibeboard.typing.EditorTrace.Belief() {
            @Override public int cursor() { return mExpectedSelStart; }
            @Override public int cacheLength() { return mCommittedTextBeforeComposingText.length() + mComposingText.length(); }
            @Override public int cacheFingerprint() { return dev.vibeboard.typing.EditorTrace.fingerprint(mCommittedTextBeforeComposingText) ^ dev.vibeboard.typing.EditorTrace.fingerprint(mComposingText); }
            @Override public int selectionEnd() { return mExpectedSelEnd; }
            @Override public int nestLevel() { return mNestLevel; }
            @Override public boolean slow() { return hasSlowInputConnection(); }
        };
    }

    // vibeboard: writes of ours that an editor may report late. A selection update that moves the cursor towards what we believe is "belated"
    // (an echo of our own typing) only while we wrote to the editor a moment ago; without a recent write of ours nothing explains it, so it is
    // the editor's news and is applied (a held Backspace on a wrong belief dropped every update of the editor as an echo of its own deletions).
    private long mVbLastWriteMs = -1_000_000L;
    private static final long VB_ECHO_WINDOW_MS = 1500;
    private void vbWrote() { mVbLastWriteMs = SystemClock.uptimeMillis(); }

    // vibeboard: selection updates that arrive while the input view is hidden (a tap in a field whose keyboard was hidden by its search or send
    // action) used to be dropped; the view then restarted from the EditorInfo's initial selection, which an input that was never restarted still
    // holds from the focus time. The newest selection the editor reported is kept until the view is shown again (or the input restarts).
    private int mVbHiddenSelStart = INVALID_CURSOR_POSITION;
    private int mVbHiddenSelEnd = INVALID_CURSOR_POSITION;
    public void vbForgetHiddenSelection() { mVbHiddenSelStart = INVALID_CURSOR_POSITION; mVbHiddenSelEnd = INVALID_CURSOR_POSITION; }
    public void vbNoteHiddenSelection(final int start, final int end) {
        if (start < 0 || end < 0) return;
        mVbHiddenSelStart = start; mVbHiddenSelEnd = end;
    }
    /** the selection a view start works from: the newest one the editor reported while hidden, else the EditorInfo's; consumes the note */
    public int[] vbStartSelection(final int initialStart, final int initialEnd) {
        final int[] r = (mVbHiddenSelStart != INVALID_CURSOR_POSITION && mVbHiddenSelEnd != INVALID_CURSOR_POSITION)
                ? new int[] { mVbHiddenSelStart, mVbHiddenSelEnd } : new int[] { initialStart, initialEnd };
        vbForgetHiddenSelection();
        return r;
    }

    // vibeboard: the selection a retry of resetCachesUponCursorMoveAndReturnSuccess uses: ours if known, else the last one the editor
    // reported (the retry used to pass -1, so a successful retry still left the cursor unknown when the text before it was long)
    private int mVbReportedSelStart = INVALID_CURSOR_POSITION;
    private int mVbReportedSelEnd = INVALID_CURSOR_POSITION;
    public int vbRetrySelStart() { return mExpectedSelStart != INVALID_CURSOR_POSITION ? mExpectedSelStart : mVbReportedSelStart; }
    public int vbRetrySelEnd() { return mExpectedSelEnd != INVALID_CURSOR_POSITION ? mExpectedSelEnd : mVbReportedSelEnd; }

    // vibeboard: while the cursor is unknown (a read of the text failed) the keyboard addresses no text by absolute position. Edits
    // go to the editor's own cursor (commit, compose, delete before the cursor) and leave the position unknown: counting from -1 made
    // up a cursor near the start of the text (-1 + 1 = 0, and a deletion set 0) that later calls would have used. Only a read of the
    // text, the editor's report of its selection, or the keyboard's own setSelection make the position known again.
    // The counting is kept only for a cursor that is unknown without a failed read (no input started yet, as in some unit tests).
    private boolean mVbReadFailed = false;
    private boolean vbCursorKnown() { return mExpectedSelStart != INVALID_CURSOR_POSITION && mExpectedSelEnd != INVALID_CURSOR_POSITION; }
    private boolean vbUnknownAfterFailedRead() {
        if (vbCursorKnown()) mVbReadFailed = false;
        return mVbReadFailed;
    }
    private void vbMoveExpectedTo(final int newCursor) {
        if (vbUnknownAfterFailedRead()) return;
        mExpectedSelStart = newCursor;
        mExpectedSelEnd = newCursor;
    }

    public boolean isConnected() {
        return mIC != null;
    }

    /**
     * Returns whether or not the underlying InputConnection is slow. When true, we want to avoid
     * calling InputConnection methods that trigger an IPC round-trip (e.g., getTextAfterCursor).
     */
    public boolean hasSlowInputConnection() {
        return (SystemClock.uptimeMillis() - mLastSlowInputConnectionTime)
                        <= SLOW_INPUTCONNECTION_PERSIST_MS;
    }

    public void onStartInput() {
        mLastSlowInputConnectionTime = -SLOW_INPUTCONNECTION_PERSIST_MS;
    }

    private void checkConsistencyForDebug() {
        final ExtractedTextRequest r = new ExtractedTextRequest();
        r.hintMaxChars = 0;
        r.hintMaxLines = 0;
        r.token = 1;
        r.flags = 0;
        final ExtractedText et = mIC.getExtractedText(r, 0);
        final CharSequence beforeCursor = getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE,
                0);
        final StringBuilder internal = new StringBuilder(mCommittedTextBeforeComposingText)
                .append(mComposingText);
        if (null == et || null == beforeCursor) return;
        final int actualLength = Math.min(beforeCursor.length(), internal.length());
        if (internal.length() > actualLength) {
            internal.delete(0, internal.length() - actualLength);
        }
        final String reference = (beforeCursor.length() <= actualLength) ? beforeCursor.toString()
                : beforeCursor.subSequence(beforeCursor.length() - actualLength,
                        beforeCursor.length()).toString();
        if (et.selectionStart != mExpectedSelStart
                || !(reference.equals(internal.toString()))) {
            String context = "Expected selection start = " + mExpectedSelStart
                    + "\nActual selection start = " + et.selectionStart
                    + "\nExpected text = " + internal.length() + " " + internal
                    + "\nActual text = " + reference.length() + " " + reference;
            throw new RuntimeException(context);
        } else {
            Log.e(TAG, DebugLogUtils.getStackTrace(2));
            Log.e(TAG, "Exp <> Actual : " + mExpectedSelStart + " <> " + et.selectionStart);
        }
    }

    public void beginBatchEdit() {
        if (++mNestLevel == 1) {
            mVbEditedInBatch = false; // vibeboard
            mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
            if (isConnected()) {
                mIC.beginBatchEdit();
            }
        } else {
            if (DBG) {
                throw new RuntimeException("Nest level too deep");
            }
            Log.e(TAG, "Nest level too deep : " + mNestLevel);
        }
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
    }

    public void endBatchEdit() {
        if (mNestLevel <= 0) Log.e(TAG, "Batch edit not in progress!"); // TODO: exception instead
        if (--mNestLevel == 0 && isConnected()) {
            mIC.endBatchEdit();
        }
        if (mNestLevel <= 0) mVbEditedInBatch = false; // vibeboard
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
    }

    /**
     * Reset the cached text and retrieve it again from the editor.
     * <p>
     * This should be called when the cursor moved. It's possible that we can't connect to
     * the application when doing this; notably, this happens sometimes during rotation, probably
     * because of a race condition in the framework. In this case, we just can't retrieve the
     * data, so we empty the cache and note that we don't know the new cursor position, and we
     * return false so that the caller knows about this and can retry later.
     *
     * @param newSelStart the new position of the selection start, as received from the system.
     * @param newSelEnd the new position of the selection end, as received from the system.
     * @param shouldFinishComposition whether we should finish the composition in progress.
     * @return true if we were able to connect to the editor successfully, false otherwise. When
     *   this method returns false, the caches could not be correctly refreshed so they were only
     *   reset: the caller should try again later to return to normal operation.
     */
    public boolean resetCachesUponCursorMoveAndReturnSuccess(final int newSelStart,
            final int newSelEnd, final boolean shouldFinishComposition) {
        mComposingText.setLength(0);
        final boolean didReloadTextSuccessfully = reloadTextCache();
        if (!didReloadTextSuccessfully) {
            Log.d(TAG, "Will try to retrieve text later.");
            mVbReportedSelStart = newSelStart; // vibeboard: where the editor says the selection is, for the retry
            mVbReportedSelEnd = newSelEnd;
            // selection is set to INVALID_CURSOR_POSITION if reloadTextCache return false
            // vibeboard: the composition ends even if the text could not be read. Returning before this left the editor's composing
            // region in place (e.g. on a word the user tapped before); the keyboard had already forgotten it, so the next letter's
            // setComposingText replaced that word instead of going in at the cursor.
            if (isConnected() && shouldFinishComposition) mIC.finishComposingText();
            return false;
        }
        if (mExpectedSelStart != newSelStart || mExpectedSelEnd != newSelEnd) {
            mExpectedSelStart = newSelStart;
            mExpectedSelEnd = newSelEnd;
            reloadTextCache();
            if (mExpectedSelStart != newSelStart || mExpectedSelEnd != newSelEnd) {
                Log.i(TAG, "resetCachesUponCursorMove: tried to set "+newSelStart+"/"+newSelEnd+", but input field has "+mExpectedSelStart+"/"+mExpectedSelEnd);
            }
        }
        if (isConnected() && shouldFinishComposition) {
            mIC.finishComposingText();
        }
        return true;
    }

    /**
     * Reload the cached text from the InputConnection.
     *
     * @return true if successful
     */
    private boolean reloadTextCache() {
        mCommittedTextBeforeComposingText.setLength(0);
        // Clearing composing text was not in original AOSP and OpenBoard, but why? should actually
        // be necessary when reloading text. Only when called by setSelection, mComposingText isn't
        // always empty, but looks like things still work normally
        mComposingText.setLength(0);
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        // Call upon the inputconnection directly since our own method is using the cache, and
        // we want to refresh it.
        final CharSequence textBeforeCursor = getTextBeforeCursorAndDetectLaggyConnection(
                OPERATION_RELOAD_TEXT_CACHE,
                SLOW_INPUT_CONNECTION_ON_FULL_RELOAD_MS,
                Constants.EDITOR_CONTENTS_CACHE_SIZE,
                0 /* flags */);
        if (null == textBeforeCursor) {
            // For some reason the app thinks we are not connected to it. This looks like a
            // framework bug... Fall back to ground state and return false.
            mExpectedSelStart = INVALID_CURSOR_POSITION;
            mExpectedSelEnd = INVALID_CURSOR_POSITION;
            dev.vibeboard.typing.EditorTrace.callback("reload-failed", ""); // vibeboard
            mVbReadFailed = true; // vibeboard
            Log.e(TAG, "Unable to connect to the editor to retrieve text.");
            return false;
        }
        mCommittedTextBeforeComposingText.append(vbCapToCursor(textBeforeCursor)); // vibeboard
        return true;
    }

    private void reloadCursorPosition() {
        if (!isConnected()) return;
        final ExtractedText et = mIC.getExtractedText(new ExtractedTextRequest(), 0);
        if (et == null) return;
        mExpectedSelStart = et.selectionStart + et.startOffset;
        mExpectedSelEnd = et.selectionEnd + et.startOffset;
    }

    private void checkBatchEdit() {
        if (mNestLevel != 1) {
            // TODO: exception instead
            Log.e(TAG, "Batch edit level incorrect : " + mNestLevel);
            Log.e(TAG, DebugLogUtils.getStackTrace(4));
        }
    }

    public void finishComposingText() {
        vbWrote(); // vibeboard
        vbRefreshIc(); // vibeboard
        if (mNestLevel > 0) mVbEditedInBatch = true; // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        // TODO: this is not correct! The cursor is not necessarily after the composing text.
        // In the practice right now this is only called when input ends so it will be reset so
        // it works, but it's wrong and should be fixed.
        mCommittedTextBeforeComposingText.append(mComposingText);
        mComposingText.setLength(0);
        if (isConnected()) {
            mIC.finishComposingText();
        }
    }

    public void commitCodePoint(final int codePoint) {
        vbWrote(); // vibeboard
        commitText(StringUtils.newSingleCodePointString(codePoint), 1);
    }

    /**
     * Replaces text at the cursor, by first deleting the surrounding text containing textToReplace,
     * and then calling commitText.
     * If textToReplace is not found, text is committed without removing anything.
     *
     * @param textToReplace The text to be replaced
     * @param textToCommit The text to commit. This may include styles.
     * @param newCursorPosition The new cursor position around the text.
     */
    public void replaceTextAtCursor(String textToReplace, CharSequence textToCommit, int newCursorPosition) {
        vbWrote(); // vibeboard
        if (mComposingText.toString().equals(textToReplace)) {
            commitText(textToReplace, newCursorPosition);
            return;
        }
        // find length to delete before / after cursor, at start assume cursor is after the word
        int lengthBefore = textToReplace.length();
        int lengthAfter = 0;
        CharSequence before = getTextBeforeCursor(textToReplace.length(), 0);
        if (!TextUtils.equals(before, textToReplace)) { // not actually after the word
            CharSequence after = getTextAfterCursor(textToReplace.length(), 0);
            if (before == null || after == null) {
                commitText(textToReplace, newCursorPosition);
                return;
            }
            String both = before.toString() + after;
            int startIndex = both.indexOf(textToReplace);
            if (startIndex == -1) {
                commitText(textToReplace, newCursorPosition);
                return;
            }
            lengthBefore = textToReplace.length() - startIndex;
            lengthAfter = startIndex;
        }
        beginBatchEdit(); // batch to avoid getting unwanted selection updates
        mIC.deleteSurroundingText(lengthBefore, lengthAfter);
        commitText(textToCommit, newCursorPosition);
        endBatchEdit();
    }

    /**
     * Calls {@link InputConnection#commitText(CharSequence, int)}.
     *
     * @param text The text to commit. This may include styles.
     * @param newCursorPosition The new cursor position around the text.
     */
    public void commitText(final CharSequence text, final int newCursorPosition) {
        vbWrote(); // vibeboard
        if (mNestLevel > 0) mVbEditedInBatch = true; // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        if (DebugFlags.DEBUG_ENABLED)
            Log.d(TAG, "committing "+text.length()+" characters");
        mCommittedTextBeforeComposingText.append(text);
        // TODO: the following is exceedingly error-prone. Right now when the cursor is in the
        //  middle of the composing word mComposingText only holds the part of the composing text
        //  that is before the cursor, so this actually works, but it's terribly confusing. Fix this.
        vbMoveExpectedTo(mExpectedSelStart + text.length() - mComposingText.length()); // vibeboard: stays unknown when unknown
        mComposingText.setLength(0);
        if (isConnected()) {
            mTempObjectForCommitText.clear();
            mTempObjectForCommitText.append(text);
            final CharacterStyle[] spans = mTempObjectForCommitText.getSpans(
                    0, text.length(), CharacterStyle.class);
            for (final CharacterStyle span : spans) {
                final int spanStart = mTempObjectForCommitText.getSpanStart(span);
                final int spanEnd = mTempObjectForCommitText.getSpanEnd(span);
                final int spanFlags = mTempObjectForCommitText.getSpanFlags(span);
                // We have to adjust the end of the span to include an additional character.
                // This is to avoid splitting a unicode surrogate pair.
                // See helium314.keyboard.latin.common.Constants.UnicodeSurrogate
                // See https://b.corp.google.com/issues/19255233
                if (0 < spanEnd && spanEnd < mTempObjectForCommitText.length()) {
                    final char spanEndChar = mTempObjectForCommitText.charAt(spanEnd - 1);
                    final char nextChar = mTempObjectForCommitText.charAt(spanEnd);
                    if (UnicodeSurrogate.isLowSurrogate(spanEndChar)
                            && UnicodeSurrogate.isHighSurrogate(nextChar)) {
                        mTempObjectForCommitText.setSpan(span, spanStart, spanEnd + 1, spanFlags);
                    }
                }
            }
            mIC.commitText(mTempObjectForCommitText, newCursorPosition);
        }
    }

    @Nullable
    public CharSequence getSelectedText(final int flags) {
        return isConnected() ?  mIC.getSelectedText(flags) : null;
    }

    public boolean canDeleteCharacters() {
        return mExpectedSelStart > 0;
    }

    // vibeboard: the text before the cursor as the cache holds it, never read from the editor (null: no valid cache or nothing). The message memory reads the
    // text an app has just emptied this way (dev.vibeboard.predict.VbPredict); a partial cache gives the end of the text.
    @Nullable public String vbCachedTextBeforeCursor() {
        if (INVALID_CURSOR_POSITION == mExpectedSelStart || mExpectedSelStart <= 0) return null;
        final String s = mCommittedTextBeforeComposingText.toString() + mComposingText;
        return s.isEmpty() ? null : s;
    }

    public boolean hasTextAfterCursor() {
        final CharSequence after = getTextAfterCursor(1, 0);
        return !TextUtils.isEmpty(after);
    }

    /**
     * Gets the caps modes we should be in after this specific string.
     * <p>
     * This returns a bit set of TextUtils#CAP_MODE_*, masked by the inputType argument.
     * This method also supports faking an additional space after the string passed in argument,
     * to support cases where a space will be added automatically, like in phantom space
     * state for example.
     * Note that for English, we are using American typography rules (which are not specific to
     * American English, it's just the most common set of rules for English).
     *
     * @param inputType a mask of the caps modes to test for.
     * @param spacingAndPunctuations the values of the settings to use for locale and separators.
     * @param hasSpaceBefore if we should consider there should be a space after the string.
     * @return the caps modes that should be on as a set of bits
     */
    public int getCursorCapsMode(final int inputType,
            final SpacingAndPunctuations spacingAndPunctuations, final boolean hasSpaceBefore) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return Constants.TextUtils.CAP_MODE_OFF;
        }
        if (!TextUtils.isEmpty(mComposingText)) {
            if (hasSpaceBefore) {
                // If we have some composing text and a space before, then we should have
                // MODE_CHARACTERS and MODE_WORDS on.
                return (TextUtils.CAP_MODE_CHARACTERS | TextUtils.CAP_MODE_WORDS) & inputType;
            }
            // We have some composing text - we should be in MODE_CHARACTERS only.
            return TextUtils.CAP_MODE_CHARACTERS & inputType;
        }
        // TODO: this will generally work, but there may be cases where the buffer contains SOME
        //  information but not enough to determine the caps mode accurately. This may happen after
        //  heavy pressing of delete, for example DEFAULT_TEXT_CACHE_SIZE - 5 times or so.
        //  getCapsMode should be updated to be able to return a "not enough info" result so that
        //  we can get more context only when needed.
        if (TextUtils.isEmpty(mCommittedTextBeforeComposingText) && 0 != mExpectedSelStart) {
            if (!reloadTextCache()) {
                Log.w(TAG, "Unable to connect to the editor. "
                        + "Setting caps mode without knowing text.");
            }
        }
        // This never calls InputConnection#getCapsMode - in fact, it's a static method that
        // never blocks or initiates IPC.
        // TODO: don't call #toString() here. Instead, all accesses to
        //  mCommittedTextBeforeComposingText should be done on the main thread.
        final helium314.keyboard.latin.settings.SettingsValues vbSv = helium314.keyboard.latin.settings.Settings.getValues(); // vibeboard: the two "capitalize" switches (on = as before)
        return CapsModeUtils.getCapsMode(mCommittedTextBeforeComposingText.toString(), inputType,
                spacingAndPunctuations, hasSpaceBefore,
                vbSv == null || vbSv.mVbTyping.getAutocapMessageStart(), vbSv == null || vbSv.mVbTyping.getAutocapAfterLineBreak());
    }

    public int getCodePointBeforeCursor() {
        final CharSequence text = mComposingText.length() == 0 ? mCommittedTextBeforeComposingText : mComposingText;
        final int length = text.length();
        if (length < 1) return Constants.NOT_A_CODE;
        return Character.codePointBefore(text, length);
    }

    public int getCharBeforeBeforeCursor() {
        if (mComposingText.length() >= 2) return mComposingText.charAt(mComposingText.length() - 2);
        final int length = mCommittedTextBeforeComposingText.length();
        if (mComposingText.length() == 1) {
            if (length < 1) return Constants.NOT_A_CODE;
            return mCommittedTextBeforeComposingText.charAt(length - 1);
        }
        if (length < 2) return Constants.NOT_A_CODE;
        return mCommittedTextBeforeComposingText.charAt(length - 2);
    }

    @Nullable public CharSequence getTextBeforeCursor(final int n, final int flags) {
        final int cachedLength = mCommittedTextBeforeComposingText.length() + mComposingText.length();
        // If we have enough characters to satisfy the request, or if we have all characters in
        // the text field, then we can return the cached version right away.
        // However, if we don't have an expected cursor position, then we should always
        // go fetch the cache again (as it happens, INVALID_CURSOR_POSITION < 0, so we need to
        // test for this explicitly)
        if (INVALID_CURSOR_POSITION != mExpectedSelStart
                && (cachedLength >= n || cachedLength >= mExpectedSelStart)) {
            dev.vibeboard.glue.ContextProbe.fromCache = true; // vibeboard: timing of the language-model context read
            final StringBuilder s = new StringBuilder(mCommittedTextBeforeComposingText.toString());
            // We call #toString() here to create a temporary object.
            // In some situations, this method is called on a worker thread, and it's possible
            // the main thread touches the contents of mComposingText while this worker thread
            // is suspended, because mComposingText is a StringBuilder. This may lead to crashes,
            // so we call #toString() on it. That will result in the return value being strictly
            // speaking wrong, but since this is used for basing bigram probability off, and
            // it's only going to matter for one getSuggestions call, it's fine in the practice.
            s.append(mComposingText.toString());
            if (s.length() > n) {
                s.delete(0, s.length() - n);
            }
            return s;
        }
        dev.vibeboard.glue.ContextProbe.fromCache = false; // vibeboard
        return getTextBeforeCursorAndDetectLaggyConnection(
                OPERATION_GET_TEXT_BEFORE_CURSOR,
                SLOW_INPUT_CONNECTION_ON_PARTIAL_RELOAD_MS,
                n, flags);
    }

    @Nullable private CharSequence getTextBeforeCursorAndDetectLaggyConnection(
            final int operation, final long timeout, final int n, final int flags) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return null;
        }
        final long startTime = SystemClock.uptimeMillis();
        final CharSequence result = mIC.getTextBeforeCursor(n, flags);
        detectLaggyConnection(operation, timeout, startTime);

        // only do the consistency check if we actually have text (i.e. we're not coming from some reload / reset)
        if (!mVbEditedInBatch && (mCommittedTextBeforeComposingText.length() > 0 || mComposingText.length() > 0)
                && result != null && !checkTextBeforeCursorConsistency(result)) {
            // inconsistent state can occur for (at least) two reasons
            // 1. the app actively changes text field content, e.g. joplin when deleting list markers like "2."
            // 2. the app has outdated contents in the text field, e.g. com.farmerbb.notepad returns the
            //     just deleted char right after deletion, instead of the correct one
            //     todo: understand where this inconsistent state comes from, is it really the other app's fault, or is it HeliBoard?
            Log.w(TAG, "cached text out of sync, reloading");
            reloadCursorPosition();
            reloadTextCache();
        }
        return vbCapToCursor(result); // vibeboard
    }

    // vibeboard: there cannot be more text in front of the cursor than its position. An editor that answers with text from before our
    // last deletions (a message box that applies changes later) is cut to what can be there, so the deleted text cannot come back
    // through the cache, into a resumed word or into the decision whether the cursor touches a word.
    private CharSequence vbCapToCursor(final CharSequence text) {
        if (text == null || mExpectedSelStart < 0 || text.length() <= mExpectedSelStart) return text;
        return text.subSequence(text.length() - mExpectedSelStart, text.length());
    }

    // checks whether the end of cached text before cursor is the same as end of the given CharSequence
    // this is done to find inconsistencies that arise in some text fields when characters are deleted, but also in some other cases
    // only checks the end for performance reasons
    // may need to check more than just the last character, because the text may end in e.g. rrrrr and even there a single car offset should be found
    private boolean checkTextBeforeCursorConsistency(final CharSequence textField) {
        final int lastIndex = textField.length() - 1;
        if (lastIndex == -1) return true;
        final char lastChar = textField.charAt(lastIndex);
        final int composingLength = mComposingText.length();
        for (int i = 0; i <= lastIndex; i++) {
            // get last minus i character and compare
            final char currentTextFieldChar = textField.charAt(lastIndex - i);
            final char currentCachedChar;
            if (i < composingLength) {
                // take char from composing text
                currentCachedChar = mComposingText.charAt(composingLength - 1 - i);
            } else {
                // take last char from mCommittedTextBeforeComposingText, consider composing length
                final int index = mCommittedTextBeforeComposingText.length() - 1 - (i - composingLength);
                if (index < mCommittedTextBeforeComposingText.length() && index >= 0)
                    // todo: this can still cause an exception if mCommittedTextBeforeComposingText changes just at the right time (different threads!)
                    currentCachedChar = mCommittedTextBeforeComposingText.charAt(index);
                else return lastIndex > 100; // still let it pass if the same character is repeated many times, but cached text too short
            }

            if (currentTextFieldChar != currentCachedChar)
                // different character -> inconsistent
                return false;

            if (lastChar != currentTextFieldChar)
                // not the same, and no inconsistency found so far -> unlikely there is one that won't be found later -> return early
                return true;
        }
        return true; // no inconsistency found after going through everything
    }

    @Nullable public CharSequence getTextAfterCursor(final int n, final int flags) {
        return getTextAfterCursorAndDetectLaggyConnection(
                OPERATION_GET_TEXT_AFTER_CURSOR,
                SLOW_INPUT_CONNECTION_ON_PARTIAL_RELOAD_MS,
                n, flags);
    }

    @Nullable private CharSequence getTextAfterCursorAndDetectLaggyConnection(
            final int operation, final long timeout, final int n, final int flags) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return null;
        }
        final long startTime = SystemClock.uptimeMillis();
        final CharSequence result = mIC.getTextAfterCursor(n, flags);
        detectLaggyConnection(operation, timeout, startTime);
        return result;
    }

    private void detectLaggyConnection(final int operation, final long timeout, final long startTime) {
        final long duration = SystemClock.uptimeMillis() - startTime;
        if (duration >= timeout) {
            final String operationName = OPERATION_NAMES[operation];
            Log.w(TAG, "Slow InputConnection: " + operationName + " took " + duration + " ms.");
            StatsUtils.onInputConnectionLaggy(operation, duration);
            mLastSlowInputConnectionTime = SystemClock.uptimeMillis();
            dev.vibeboard.typing.EditorTrace.callback("slow", "op=" + operationName + " d=" + duration); // vibeboard
        } else if (duration < timeout / 5 && hasSlowInputConnection()) {
            // we have a fast connection now, maybe the slowness was just a hickup
            mLastSlowInputConnectionTime -= SLOW_INPUTCONNECTION_PERSIST_MS / 2;
            dev.vibeboard.typing.EditorTrace.callback("slow-eased", "d=" + duration); // vibeboard
            Log.d(TAG, "InputConnection: much faster now, reducing persist time");
        }
    }

    public void deleteTextBeforeCursor(final int beforeLength) {
        vbWrote(); // vibeboard
        vbRefreshIc(); // vibeboard
        dev.vibeboard.typing.EditorTrace.write("deleteSurroundingText", "before=" + beforeLength + " cursor=" + mExpectedSelStart + " cache=" + vbCachedLength(), mIC);
        if (mNestLevel > 0) mVbEditedInBatch = true; // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        // TODO: the following is incorrect if the cursor is not immediately after the composition.
        //  Right now we never come here in this case because we reset the composing state before we
        //  come here in this case, but we need to fix this.
        if (DebugFlags.DEBUG_ENABLED)
            Log.d(TAG, "deleting "+beforeLength+" characters before cursor");
        final int remainingChars = mComposingText.length() - beforeLength;
        if (remainingChars >= 0) {
            mComposingText.setLength(remainingChars);
        } else {
            mComposingText.setLength(0);
            // Never cut under 0
            final int len = Math.max(mCommittedTextBeforeComposingText.length()
                    + remainingChars, 0);
            mCommittedTextBeforeComposingText.setLength(len);
        }
        if (vbUnknownAfterFailedRead()) {
            // vibeboard: unknown stays unknown (the branch below made it 0,0)
        } else if (mExpectedSelStart > beforeLength) {
            mExpectedSelStart -= beforeLength;
            mExpectedSelEnd -= beforeLength;
        } else {
            // There are fewer characters before the cursor in the buffer than we are being asked to
            // delete. Only delete what is there, and update the end with the amount deleted.
            mExpectedSelEnd -= mExpectedSelStart;
            mExpectedSelStart = 0;
        }
        if (isConnected()) {
            mIC.deleteSurroundingText(beforeLength, 0);
        }
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
    }

    public void performEditorAction(final int actionId) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (isConnected()) {
            mIC.performEditorAction(actionId);
        }
    }

    public void sendKeyEvent(final KeyEvent keyEvent) {
        vbWrote(); // vibeboard
        vbRefreshIc(); // vibeboard
        dev.vibeboard.typing.EditorTrace.write("sendKeyEvent", "act=" + keyEvent.getAction() + " key=" + keyEvent.getKeyCode() + " cursor=" + mExpectedSelStart + " cache=" + vbCachedLength(), mIC);
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DebugFlags.DEBUG_ENABLED) // no details, might be too sensitive
            Log.d(TAG, "key event with action "+keyEvent.getAction()+", is control: "+Character.isISOControl(keyEvent.getUnicodeChar()));
        if (keyEvent.getAction() == KeyEvent.ACTION_DOWN) {
            if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
            // This method is only called for enter or backspace when speaking to old applications
            // (target SDK <= 15 (Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1)), or for digits.
            // When talking to new applications we never use this method because it's inherently
            // racy and has unpredictable results, but for backward compatibility we continue
            // sending the key events for only Enter and Backspace because some applications
            // mistakenly catch them to do some stuff.
            switch (keyEvent.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
                mCommittedTextBeforeComposingText.append("\n");
                vbMoveExpectedTo(mExpectedSelStart + 1); // vibeboard: stays unknown when unknown
                mExpectedSelEnd = mExpectedSelStart;
                break;
            case KeyEvent.KEYCODE_DEL:
                if (0 == mComposingText.length()) {
                    if (mCommittedTextBeforeComposingText.length() > 0) {
                        mCommittedTextBeforeComposingText.delete(
                                mCommittedTextBeforeComposingText.length() - 1,
                                mCommittedTextBeforeComposingText.length());
                    }
                } else {
                    mComposingText.delete(mComposingText.length() - 1, mComposingText.length());
                }
                if (mExpectedSelStart > 0 && mExpectedSelStart == mExpectedSelEnd) {
                    // TODO: Handle surrogate pairs.
                    mExpectedSelStart -= 1;
                }
                mExpectedSelEnd = mExpectedSelStart;
                break;
            case KeyEvent.KEYCODE_UNKNOWN:
                if (null != keyEvent.getCharacters()) {
                    mCommittedTextBeforeComposingText.append(keyEvent.getCharacters());
                    vbMoveExpectedTo(mExpectedSelStart + keyEvent.getCharacters().length()); // vibeboard
                    mExpectedSelEnd = mExpectedSelStart;
                }
                break;
            default:
                final int codePoint = keyEvent.getUnicodeChar();
                if (Character.isISOControl(codePoint))
                    break; // don't append text if there is no actual text
                final String text = StringUtils.newSingleCodePointString(codePoint);
                mCommittedTextBeforeComposingText.append(text);
                vbMoveExpectedTo(mExpectedSelStart + text.length()); // vibeboard
                mExpectedSelEnd = mExpectedSelStart;
                break;
            }
        }
        if (isConnected()) {
            mIC.sendKeyEvent(keyEvent);
        }
    }

    public void setComposingRegion(final int start, final int end) {
        vbWrote(); // vibeboard
        if (mNestLevel > 0) mVbEditedInBatch = true; // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        if (!vbCursorKnown()) { dev.vibeboard.typing.EditorTrace.tag("refused:region-cursor-unknown"); return; } // vibeboard: positions would be made up
        final int moveBy = mExpectedSelStart - start; // determine now, as mExpectedSelStart may change in getTextBeforeCursor
        final CharSequence textBeforeCursor =
                getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE + (end - start), 0);
        mCommittedTextBeforeComposingText.setLength(0);
        // also clear composing text, otherwise we may append existing text
        // this can happen when we're a little out of sync with the editor
        mComposingText.setLength(0);
        if (!TextUtils.isEmpty(textBeforeCursor)) {
            // The cursor is not necessarily at the end of the composing text, but we have its
            // position in mExpectedSelStart and mExpectedSelEnd. In this case we want the start
            // of the text, so we should use mExpectedSelStart. In other words, the composing
            // text starts (mExpectedSelStart - start) characters before the end of textBeforeCursor
            final int indexOfStartOfComposingText = Math.max(textBeforeCursor.length() - moveBy, 0);
            mComposingText.append(textBeforeCursor.subSequence(indexOfStartOfComposingText,
                    textBeforeCursor.length()));
            mCommittedTextBeforeComposingText.append(
                    textBeforeCursor.subSequence(0, indexOfStartOfComposingText));
        }
        if (isConnected()) {
            mIC.setComposingRegion(start, end); // vibeboard: never rewritten to restyle it, a resumed word keeps the editor's default look
        }
    }

    // vibeboard: composing text with an invisible style (vb_hide_composing_underline, vb_underline_only_in_text); the editor then adds no underline of its own
    private static CharSequence vbStyled(final CharSequence text) {
        return dev.vibeboard.typing.ComposingUnderline.hiddenFor(Settings.getValues()) ? dev.vibeboard.typing.ComposingStyle.style(text) : text;
    }

    // return whether the text was (probably) set correctly
    // unfortunately this is necessary in some cases
    public boolean setComposingText(final CharSequence text, final int newCursorPosition) {
        vbWrote(); // vibeboard
        if (mNestLevel > 0) mVbEditedInBatch = true; // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        vbMoveExpectedTo(mExpectedSelStart + text.length() - mComposingText.length()); // vibeboard: stays unknown when unknown
        mExpectedSelEnd = mExpectedSelStart;
        mComposingText.setLength(0);
        mComposingText.append(text);
        // TODO: support values of newCursorPosition != 1. At this time, this is never called with
        //  newCursorPosition != 1.
        if (isConnected()) {
            if (DebugFlags.DEBUG_ENABLED)
                Log.d(TAG, "setting composing text of length "+text.length()); // don't log actual text
            mIC.setComposingText(vbStyled(text), newCursorPosition); // vibeboard: invisible composing style, no default underline
            // vibeboard: not where the keyboard suggests anyway (SettingsValues.mSuggestionsOverridden): the editor is not known to mishandle composing text there
            if (!Settings.getValues().mInputAttributes.mShouldShowSuggestions && !Settings.getValues().mSuggestionsOverridden && text.length() > 0) {
                // We have a field that disables suggestions, but still committed text is set.
                // This might lead to weird bugs (e.g. https://github.com/HeliBorg/HeliBoard/issues/225), so better do
                // a sanity check whether the wanted text has been set.
                // Note that the check may also fail because the text field is not yet updated, so we don't want to check everything!
                final CharSequence lastChar = mIC.getTextBeforeCursor(1, 0);
                if (lastChar == null || lastChar.length() == 0 || text.charAt(text.length() - 1) != lastChar.charAt(0)) {
                    Log.w(TAG, "did set " + text + ", but got " + mIC.getTextBeforeCursor(text.length(), 0) + " as last character");
                    return false;
                }
            }
        }
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        return true;
    }

    /**
     * Set the selection of the text editor.
     * <p>
     * Calls through to {@link InputConnection#setSelection(int, int)}.
     *
     * @param start the character index where the selection should start.
     * @param end the character index where the selection should end.
     * @return Returns true on success, false on failure: either the input connection is no longer
     * valid when setting the selection or when retrieving the text cache at that point, or
     * invalid arguments were passed.
     */
    public boolean setSelection(final int start, final int end) {
        vbWrote(); // vibeboard
        vbRefreshIc(); // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        if (DebugFlags.DEBUG_ENABLED)
            Log.d(TAG, "setting selection from "+start+" to "+end);

        if (!vbCursorKnown()) { dev.vibeboard.typing.EditorTrace.tag("refused:selection-cursor-unknown"); return false; } // vibeboard: computed from an unknown cursor
        if (start < 0 || end < 0) {
            return false;
        }
        if (start > end) {
            mExpectedSelStart = end;
            mExpectedSelEnd = start;
        } else {
            mExpectedSelStart = start;
            mExpectedSelEnd = end;
        }
        if (isConnected()) {
            final boolean isIcValid = mIC.setSelection(start, end);
            if (!isIcValid) {
                return false;
            }
        }
        return reloadTextCache();
    }

    public void selectAll() {
        if (!isConnected()) return;
        if (mExpectedSelStart != mExpectedSelEnd && mExpectedSelStart == 0 && !hasTextAfterCursor()) { // all text already selected
            mIC.setSelection(mExpectedSelEnd, mExpectedSelEnd);
        } else mIC.performContextMenuAction(android.R.id.selectAll);
    }

    public void selectWord(SpacingAndPunctuations spacingAndPunctuations) {
        if (!vbCursorKnown()) return; // vibeboard: the word would be selected around a made-up position
        if (!isConnected()) return;
        if (mExpectedSelStart != mExpectedSelEnd) { // already something selected
            mIC.setSelection(mExpectedSelEnd, mExpectedSelEnd);
            return;
        }
        TextAtCursor text = getTextAtCursor();
        if (text == null) return;
        TextAtCursor.WordAtCursor wordAtCursor = text.getWordAtCursor(spacingAndPunctuations);
        mIC.setSelection(mExpectedSelStart - wordAtCursor.getNumberOfCharsBeforeCursor(), mExpectedSelStart + wordAtCursor.getNumberOfCharsAfterCursor());
    }

    public void copyText(final boolean getSelection) {
        CharSequence text = null;
        if (getSelection) {
            // copy selected text, and if nothing is selected copy the whole text
            text = getSelectedText(InputConnection.GET_TEXT_WITH_STYLES);
        }
        if (text == null || text.length() == 0) {
            // we have no selection, get the whole text
            final ExtractedTextRequest etr = new ExtractedTextRequest();
            etr.flags = InputConnection.GET_TEXT_WITH_STYLES;
            etr.hintMaxChars = Integer.MAX_VALUE;
            final ExtractedText et = mIC.getExtractedText(etr, 0);
            if (et == null) return;
            text = et.text;
        }
        if (text == null || text.length() == 0) return;
        final ClipboardManager cm = (ClipboardManager) mParent.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("copied text", text));
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            KeyboardSwitcher.getInstance().showToast(mParent.getString(R.string.toast_msg_clipboard_copy), true);
        }
    }

    public void commitCorrection(final CorrectionInfo correctionInfo) {
        vbWrote(); // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        // This has no effect on the text field and does not change its content. It only makes
        // TextView flash the text for a second based on indices contained in the argument.
        if (isConnected() && vbCursorKnown()) { // vibeboard: its offset is counted from the cursor; none while it is unknown
            mIC.commitCorrection(correctionInfo);
        }
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
    }

    public void commitCompletion(final CompletionInfo completionInfo) {
        vbWrote(); // vibeboard
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
        CharSequence text = completionInfo.getText();
        if (DebugFlags.DEBUG_ENABLED)
            Log.d(TAG, "committing completion of length "+text.length()); // don't log actual text
        // text should never be null, but just in case, it's better to insert nothing than to crash
        if (null == text) text = "";
        mCommittedTextBeforeComposingText.append(text);
        vbMoveExpectedTo(mExpectedSelStart + text.length() - mComposingText.length()); // vibeboard: stays unknown when unknown
        mExpectedSelEnd = mExpectedSelStart;
        mComposingText.setLength(0);
        if (isConnected()) {
            mIC.commitCompletion(completionInfo);
        }
        if (DEBUG_PREVIOUS_TEXT) checkConsistencyForDebug();
    }

    @NonNull
    public NgramContext getNgramContextFromNthPreviousWord(
            final SpacingAndPunctuations spacingAndPunctuations, final int n) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return NgramContext.EMPTY_PREV_WORDS_INFO;
        }
        final CharSequence prev = getTextBeforeCursor(NUM_CHARS_TO_GET_BEFORE_CURSOR, 0);
        if (DEBUG_PREVIOUS_TEXT && null != prev) {
            final int checkLength = NUM_CHARS_TO_GET_BEFORE_CURSOR - 1;
            final String reference = prev.length() <= checkLength ? prev.toString()
                    : prev.subSequence(prev.length() - checkLength, prev.length()).toString();
            // TODO: right now the following works because mComposingText holds the part of the
            //  composing text that is before the cursor, but this is very confusing. We should
            //  fix it.
            StringBuilder internal = new StringBuilder().append(mCommittedTextBeforeComposingText).append(mComposingText);
            if (internal.length() > checkLength) {
                internal.delete(0, internal.length() - checkLength);
                if (!(reference.equals(internal.toString()))) {
                    throw new RuntimeException("Expected text = " + internal + "\nActual text = " + reference);
                }
            }
        }
        return NgramContextUtils.getNgramContextFromNthPreviousWord(prev, spacingAndPunctuations, n);
    }

    /**
     * Returns the text surrounding the cursor, without the current selection (if any).
     */
    @Nullable public TextAtCursor getTextAtCursor() {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return null;
        }
        CharSequence before = getTextBeforeCursorAndDetectLaggyConnection(
                OPERATION_GET_WORD_RANGE_AT_CURSOR,
                SLOW_INPUT_CONNECTION_ON_PARTIAL_RELOAD_MS,
                NUM_CHARS_TO_GET_BEFORE_CURSOR,
                InputConnection.GET_TEXT_WITH_STYLES);
        CharSequence after = getTextAfterCursorAndDetectLaggyConnection(
                OPERATION_GET_WORD_RANGE_AT_CURSOR,
                SLOW_INPUT_CONNECTION_ON_PARTIAL_RELOAD_MS,
                NUM_CHARS_TO_GET_AFTER_CURSOR,
                InputConnection.GET_TEXT_WITH_STYLES);
        if (before == null || after == null) {
            return null;
        }
        return new TextAtCursor(before, after);
    }

    public boolean isCursorTouchingWord(final SpacingAndPunctuations spacingAndPunctuations,
            boolean checkTextAfter) {
        if (checkTextAfter && isCursorFollowedByWordCharacter(spacingAndPunctuations)) {
            // If what's after the cursor is a word character, then we're touching a word.
            return true;
        }
        if (mComposingText.length() > 0) {
            // a composing region should always count as a word
            return true;
        }
        return StringUtilsKt.endsWithWordCodepoint(mCommittedTextBeforeComposingText.toString(), spacingAndPunctuations);
    }

    public boolean isCursorFollowedByWordCharacter(
            final SpacingAndPunctuations spacingAndPunctuations) {
        final CharSequence after = getTextAfterCursor(1, 0);
        if (TextUtils.isEmpty(after)) {
            return false;
        }
        final int codePointAfterCursor = Character.codePointAt(after, 0);
        return !spacingAndPunctuations.isWordSeparator(codePointAfterCursor)
                && !spacingAndPunctuations.isWordConnector(codePointAfterCursor);
    }

    public void removeTrailingSpace() {
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        final int codePointBeforeCursor = getCodePointBeforeCursor();
        if (Constants.CODE_SPACE == codePointBeforeCursor) {
            deleteTextBeforeCursor(1);
        }
    }

    public boolean sameAsTextBeforeCursor(final CharSequence text) {
        final CharSequence beforeText = getTextBeforeCursor(text.length(), 0);
        return TextUtils.equals(text, beforeText);
    }

    public boolean revertDoubleSpacePeriod(final SpacingAndPunctuations spacingAndPunctuations) {
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        // Here we test whether we indeed have a period and a space before us. This should not
        // be needed, but it's there just in case something went wrong.
        final CharSequence textBeforeCursor = getTextBeforeCursor(2, 0);
        if (!TextUtils.equals(spacingAndPunctuations.mSentenceSeparatorAndSpace,
                textBeforeCursor)) {
            // Theoretically we should not be coming here if there isn't ". " before the
            // cursor, but the application may be changing the text while we are typing, so
            // anything goes. We should not crash.
            Log.d(TAG, "Tried to revert double-space combo but we didn't find \""
                    + spacingAndPunctuations.mSentenceSeparatorAndSpace
                    + "\" just before the cursor.");
            return false;
        }
        // Double-space results in ". ". A backspace to cancel this should result in a single
        // space in the text field, so we replace ". " with a single space.
        deleteTextBeforeCursor(2);
        final String singleSpace = " ";
        commitText(singleSpace, 1);
        return true;
    }

    public boolean revertSwapPunctuation() {
        if (DEBUG_BATCH_NESTING) checkBatchEdit();
        // Here we test whether we indeed have a space and something else before us. This should not
        // be needed, but it's there just in case something went wrong.
        final CharSequence textBeforeCursor = getTextBeforeCursor(2, 0);
        // NOTE: This does not work with surrogate pairs. Hopefully when the keyboard is able to
        // enter surrogate pairs this code will have been removed.
        if (TextUtils.isEmpty(textBeforeCursor)
                || (Constants.CODE_SPACE != textBeforeCursor.charAt(1))) {
            // We may only come here if the application is changing the text while we are typing.
            // This is quite a broken case, but not logically impossible, so we shouldn't crash,
            // but some debugging log may be in order.
            Log.d(TAG, "Tried to revert a swap of punctuation but we didn't "
                    + "find a space just before the cursor.");
            return false;
        }
        deleteTextBeforeCursor(2);
        final String text = " " + textBeforeCursor.subSequence(0, 1);
        commitText(text, 1);
        return true;
    }

    /**
     * Heuristic to determine if this is an expected update of the cursor.
     * <p>
     * Sometimes updates to the cursor position are late because of their asynchronous nature.
     * This method tries to determine if this update is one, based on the values of the cursor
     * position in the update, and the currently expected position of the cursor according to
     * LatinIME's internal accounting. If this is not a belated expected update, then it should
     * mean that the user moved the cursor explicitly.
     * This is quite robust, but of course it's not perfect. In particular, it will fail in the
     * case we get an update A, the user types in N characters so as to move the cursor to A+N but
     * we don't get those, and then the user places the cursor between A and A+N, and we get only
     * this update and not the ones in-between. This is almost impossible to achieve even trying
     * very very hard.
     *
     * @param oldSelStart The value of the old selection in the update.
     * @param newSelStart The value of the new selection in the update.
     * @param oldSelEnd The value of the old selection end in the update.
     * @param newSelEnd The value of the new selection end in the update.
     * @return whether this is a belated expected update or not.
     */
    public boolean isBelatedExpectedUpdate(final int oldSelStart, final int newSelStart,
            final int oldSelEnd, final int newSelEnd, final int composingSpanStart, final int composingSpanEnd) {
        // vibeboard: with the cursor position unknown nothing is expected, so no update is belated. Without this, every update that
        // moves the cursor to the left (each Backspace sent as a key event, a tap before the cursor) passed the last test below against
        // -1 and was ignored: the cursor stayed unknown, Backspace deleted one character at a time (held too) and no suggestions came
        // back until something moved the cursor to the right.
        if (mExpectedSelStart == INVALID_CURSOR_POSITION || mExpectedSelEnd == INVALID_CURSOR_POSITION) return false;
        // This update is "belated" if we are expecting it. That is, mExpectedSelStart and
        // mExpectedSelEnd match the new values that the TextView is updating TO.
        if (mExpectedSelStart == newSelStart && mExpectedSelEnd == newSelEnd) {
            if (composingSpanEnd - composingSpanStart < mComposingText.length()) {
                // composing span is smaller than expected, maybe changed by the app (see #1141)
                // larger composing span is ok, because mComposingText only contains the word up to the cursor
                return false;
            }
            return true;
        }
        // This update is not belated if mExpectedSelStart and mExpectedSelEnd match the old
        // values, and one of newSelStart or newSelEnd is updated to a different value. In this
        // case, it is likely that something other than the IME has moved the selection endpoint
        // to the new value.
        if (mExpectedSelStart == oldSelStart && mExpectedSelEnd == oldSelEnd
                && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) return false;
        // If neither of the above two cases hold, then the system may be having trouble keeping up
        // with updates. If 1) the selection is a cursor, 2) newSelStart is between oldSelStart
        // and mExpectedSelStart, and 3) newSelEnd is between oldSelEnd and mExpectedSelEnd, then
        // assume a belated update.
        // vibeboard: ... but only as the echo of something we wrote a moment ago, and only for an update that moves the cursor
        if (SystemClock.uptimeMillis() - mVbLastWriteMs > VB_ECHO_WINDOW_MS || (newSelStart == oldSelStart && newSelEnd == oldSelEnd)) return false;
        return (newSelStart == newSelEnd)
                && (newSelStart - oldSelStart) * (mExpectedSelStart - newSelStart) >= 0
                && (newSelEnd - oldSelEnd) * (mExpectedSelEnd - newSelEnd) >= 0;
    }

    /**
     * Looks at the text just before the cursor to find out if it looks like a URL.
     * <p>
     * The weakest point here is, if we don't have enough text bufferized, we may fail to realize
     * we are in URL situation, but other places in this class have the same limitation and it
     * does not matter too much in the practice.
     */
    public boolean textBeforeCursorLooksLikeURL() {
        return StringUtils.lastPartLooksLikeURL(mCommittedTextBeforeComposingText);
    }

    /**
     * vibeboard: whether the text before the cursor is an address in an ordinary text field (dev.vibeboard.typing.AddressRule): the committed
     * text, the composing word and, when it is not NOT_A_CODE_POINT, the character about to be typed. No IPC call: it reads the cache.
     */
    public boolean addressBeforeCursor(@NonNull final CharSequence composingWord, final int nextCodePoint, final boolean withEmail) {
        if (composingWord.length() == 0 && nextCodePoint < 0) return dev.vibeboard.typing.AddressRule.isAddress(mCommittedTextBeforeComposingText, withEmail);
        final StringBuilder sb = new StringBuilder(mCommittedTextBeforeComposingText).append(composingWord);
        if (nextCodePoint >= 0) sb.appendCodePoint(nextCodePoint);
        return dev.vibeboard.typing.AddressRule.isAddress(sb, withEmail);
    }

    /** vibeboard: the form in which the address before the cursor (the composing word included) is kept, or null (dev.vibeboard.typing.AddressRule.storedForm) */
    public String addressFormBeforeCursor() {
        final CharSequence before = getTextBeforeCursor(200, 0); // the composing word included (the cache of the committed text alone is not relied on here)
        return before == null ? null : dev.vibeboard.typing.AddressRule.storedForm(before);
    }

    public boolean nonWordCodePointAndNoSpaceBeforeCursor(final SpacingAndPunctuations spacingAndPunctuations) {
        return StringUtilsKt.nonWordCodePointAndNoSpaceBeforeCursor(mCommittedTextBeforeComposingText, spacingAndPunctuations);
    }

    public boolean spaceBeforeCursor() {
        return mCommittedTextBeforeComposingText.indexOf(" ") != -1;
    }

    public int getGraphemeLengthBeforeCursor() {
        int lastCodePoint = getCodePointBeforeCursor();
        if (StringUtils.mightBeEmoji(lastCodePoint) || Character.isSupplementaryCodePoint(lastCodePoint) || ConstantsKt.getCombiningRange().contains(lastCodePoint)) {
            CharSequence text = getTextBeforeCursor(NUM_CHARS_TO_GET_BEFORE_CURSOR, 0);
            if (TextUtils.isEmpty(text)) return 1;
            return StringUtilsKt.getLastGraphemeLength(text);
        }
        return 1;
    }

    public int getWordLengthBeforeCursor(SpacingAndPunctuations spacingAndPunctuations) {
        CharSequence text = getTextBeforeCursor(NUM_CHARS_TO_GET_BEFORE_CURSOR, 0);
        if (TextUtils.isEmpty(text)) return 1;
        return StringUtilsKt.getLastWordLength(text, spacingAndPunctuations);
    }

    public boolean hasLetterBeforeLastSpaceBeforeCursor() {
        return StringUtilsKt.hasLetterBeforeLastSpaceBeforeCursor(mCommittedTextBeforeComposingText);
    }

    public boolean wordBeforeCursorMayBeEmail() {
        return mCommittedTextBeforeComposingText.lastIndexOf(" ") < mCommittedTextBeforeComposingText.lastIndexOf("@");
    }

    public CharSequence textBeforeCursorUntilLastWhitespaceOrDoubleSlash() {
        int startIndex = 0;
        boolean previousWasSlash = false;
        for (int i = mCommittedTextBeforeComposingText.length() - 1; i >= 0; i--) {
            final char c = mCommittedTextBeforeComposingText.charAt(i);
            if (Character.isWhitespace(c)) {
                startIndex = i + 1;
                break;
            }
            if (c == '/') {
                if (previousWasSlash) {
                    startIndex = i + 2;
                    break;
                }
                previousWasSlash = true;
            } else {
                previousWasSlash = false;
            }
        }
        return mCommittedTextBeforeComposingText.subSequence(startIndex, mCommittedTextBeforeComposingText.length());
    }

    /**
     * Looks at the text just before the cursor to find out if we are inside a double quote.
     * <p>
     * As with #textBeforeCursorLooksLikeURL, this is dependent on how much text we have cached.
     * However this won't be a concrete problem in most situations, as the cache is almost always
     * long enough for this use.
     */
    public boolean isInsideDoubleQuoteOrAfterDigit() {
        return StringUtils.isInsideDoubleQuoteOrAfterDigit(mCommittedTextBeforeComposingText);
    }

    /**
     * Try to get the text from the editor to expose lies the framework may have been
     * telling us. Concretely, when the device rotates and when the keyboard reopens in the same
     * text field after having been closed with the back key, the frameworks tells us about where
     * the cursor used to be initially in the editor at the time it first received the focus; this
     * may be completely different from the place it is upon rotation. Since we don't have any
     * means to get the real value, try at least to ask the text view for some characters and
     * detect the most damaging cases: when the cursor position is declared to be much smaller
     * than it really is.
     * (renamed the method, because we clearly ask the editorInfo to provide initial selection, no reason to complain about it
     * being initial and thus possibly outdated)
     */
    public void tryFixIncorrectCursorPosition() {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        // vibeboard: the text is read from the live editor, not from the cache: the cache is what is under suspicion here, and after a reload at a
        // wrong position it holds nothing (see vbCapToCursor), which let a position of 0 stand over 8 characters of text
        final CharSequence textBeforeCursor = isConnected() ? mIC.getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE, 0) : null;
        final CharSequence selectedText = isConnected() ? mIC.getSelectedText(0 /* flags */) : null;
        if (null == textBeforeCursor ||
                (!TextUtils.isEmpty(selectedText) && mExpectedSelEnd == mExpectedSelStart)) {
            // If textBeforeCursor is null, we have no idea what kind of text field we have or if
            // thinking about the "cursor position" actually makes any sense. In this case we
            // remember a meaningless cursor position. Contrast this with an empty string, which is
            // valid and should mean the cursor is at the start of the text.
            // Also, if we expect we don't have a selection but we DO have non-empty selected text,
            // then the framework lied to us about the cursor position. In this case, we should just
            // revert to the most basic behavior possible for the next action (backspace in
            // particular comes to mind), so we remember a meaningless cursor position which should
            // result in degraded behavior from the next input.
            // Interestingly, in either case, chances are any action the user takes next will result
            // in a call to onUpdateSelection, which should set things right.
            mExpectedSelStart = mExpectedSelEnd = Constants.NOT_A_CURSOR_POSITION;
        } else {
            final int textLength = textBeforeCursor.length();
            if (textLength < Constants.EDITOR_CONTENTS_CACHE_SIZE
                    && (textLength > mExpectedSelStart
                            ||  mExpectedSelStart < Constants.EDITOR_CONTENTS_CACHE_SIZE)) {
                // It should not be possible to have only one of those variables be
                // NOT_A_CURSOR_POSITION, so if they are equal, either the selection is zero-sized
                // (simple cursor, no selection) or there is no cursor/we don't know its pos
                final boolean wasEqual = mExpectedSelStart == mExpectedSelEnd;
                if (mExpectedSelStart != textLength) // vibeboard: the position was wrong; the text that was read is right, so the cache follows it
                    EditorTrace_callbackFix(mExpectedSelStart, textLength);
                mExpectedSelStart = textLength;
                mVbReadFailed = false;
                mCommittedTextBeforeComposingText.setLength(0);
                mCommittedTextBeforeComposingText.append(textBeforeCursor, 0, Math.max(0, textLength - mComposingText.length()));
                // We can't figure out the value of mLastSelectionEnd :(
                // But at least if it's smaller than mLastSelectionStart something is wrong,
                // and if they used to be equal we also don't want to make it look like there is a
                // selection.
                if (wasEqual || mExpectedSelStart > mExpectedSelEnd) {
                    mExpectedSelEnd = mExpectedSelStart;
                }
            } else {
                // better re-read the correct position instead of guessing from incomplete data
                reloadCursorPosition();
            }
        }
    }

    @Override
    public boolean performPrivateCommand(final String action, final Bundle data) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return false;
        }
        return mIC.performPrivateCommand(action, data);
    }

    public int getExpectedSelectionStart() {
        return mExpectedSelStart;
    }

    public int getExpectedSelectionEnd() {
        return mExpectedSelEnd;
    }

    /**
     * @return whether there is a selection currently active.
     */
    public boolean hasSelection() {
        return mExpectedSelEnd != mExpectedSelStart;
    }

    private static void EditorTrace_callbackFix(final int believed, final int read) {
        dev.vibeboard.typing.EditorTrace.callback("cursor-corrected", "believed=" + believed + " read=" + read);
    }

    // vibeboard: the editor connection the system hands out now (writes and live reads never use one remembered from earlier)
    private void vbRefreshIc() { mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); }

    /**
     * vibeboard: the editor's own selection, read from the live connection now, not from what the keyboard believes: {start, end} or null when the
     * connection is gone or the editor does not answer (getExtractedText without text, then the text before the cursor as a second source).
     * Never touches the keyboard's caches.
     */
    public int[] vbLiveSelection() {
        vbRefreshIc();
        if (!isConnected()) return null;
        final ExtractedTextRequest r = new ExtractedTextRequest();
        r.hintMaxChars = 0; r.hintMaxLines = 0; r.token = 1; r.flags = 0;
        final ExtractedText et = mIC.getExtractedText(r, 0);
        if (et != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            return new int[] { et.selectionStart + et.startOffset, et.selectionEnd + et.startOffset };
        }
        final CharSequence before = mIC.getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE, 0);
        if (before == null) return null;
        final CharSequence selected = mIC.getSelectedText(0);
        final int s = before.length();
        return new int[] { s, s + (selected == null ? 0 : selected.length()) }; // short fields only: the length of the text before the cursor is the position
    }

    /** vibeboard: forget the position (reads failed): the next backspace is a plain key event and no composing state is assumed */
    public void vbForgetPosition() {
        mExpectedSelStart = mExpectedSelEnd = INVALID_CURSOR_POSITION;
        mCommittedTextBeforeComposingText.setLength(0);
        mComposingText.setLength(0);
        mVbReadFailed = true;
    }

    public boolean isCursorPositionKnown() {
        return INVALID_CURSOR_POSITION != mExpectedSelStart;
    }

    /**
     * Requests the editor to call back {@link InputMethodManager#updateCursorAnchorInfo}.
     * @param enableMonitor {@code true} to request the editor to call back the method whenever the
     * cursor/anchor position is changed.
     * @param requestImmediateCallback {@code true} to request the editor to call back the method
     * as soon as possible to notify the current cursor/anchor position to the input method.
     * @return {@code true} if the request is accepted. Returns {@code false} otherwise, which
     * includes "not implemented" or "rejected" or "temporarily unavailable" or whatever which
     * prevents the application from fulfilling the request. (TODO: Improve the API when it turns
     * out that we actually need more detailed error codes)
     */
    public boolean requestCursorUpdates(final boolean enableMonitor, final boolean requestImmediateCallback) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (!isConnected()) {
            return false;
        }
        final int cursorUpdateMode = (enableMonitor ? InputConnection.CURSOR_UPDATE_MONITOR : 0)
            | (requestImmediateCallback ? InputConnection.CURSOR_UPDATE_IMMEDIATE : 0);
        return mIC.requestCursorUpdates(cursorUpdateMode);
    }

    // doesn't work in many apps that support normal clipboard pasting, possibly just because they don't have mime types in editorInfo
    public void commitContent(InputContentInfoCompat contentInfo, @NonNull EditorInfo editorInfo) {
        mIC = dev.vibeboard.typing.EditorTrace.wrap(mParent.getCurrentInputConnection()); // vibeboard
        if (isConnected())
            InputConnectionCompat.commitContent(mIC, editorInfo, contentInfo, InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null);
    }
}
