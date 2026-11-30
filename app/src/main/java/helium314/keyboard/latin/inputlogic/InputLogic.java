/*
 * Copyright (C) 2013 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin.inputlogic;

import static helium314.keyboard.latin.common.SuggestionSpanUtilsKt.getTextWithSuggestionSpan;

import android.graphics.Color;
import android.os.Build;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.SuggestionSpan;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import dev.vibeboard.collect.VbCollect; // vibeboard
import helium314.keyboard.compat.AppWorkarounds;
import helium314.keyboard.event.Event;
import helium314.keyboard.event.InputTransaction;
import helium314.keyboard.keyboard.Keyboard;
import helium314.keyboard.keyboard.KeyboardElement;
import helium314.keyboard.keyboard.KeyboardLayoutSet;
import helium314.keyboard.keyboard.KeyboardSwitcher;
import helium314.keyboard.keyboard.emoji.EmojiSearchActivity;
import helium314.keyboard.keyboard.emoji.RecentEmojis;
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode;
import helium314.keyboard.latin.CapsMode;
import helium314.keyboard.latin.InputStyle;
import helium314.keyboard.latin.common.CoordinateUtils;
import helium314.keyboard.latin.dictionary.Dictionary;
import helium314.keyboard.latin.DictionaryFacilitator;
import helium314.keyboard.latin.LastComposedWord;
import helium314.keyboard.latin.LatinIME;
import helium314.keyboard.latin.NgramContext;
import helium314.keyboard.latin.RichInputConnection;
import helium314.keyboard.latin.SingleDictionaryFacilitator;
import helium314.keyboard.latin.WordComposer;
import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.common.InputPointers;
import helium314.keyboard.latin.common.StringUtils;
import helium314.keyboard.latin.common.StringUtilsKt;
import helium314.keyboard.latin.common.SuggestionSpanUtilsKt;
import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.settings.Settings;
import helium314.keyboard.latin.settings.SettingsValues;
import helium314.keyboard.latin.settings.SpacingAndPunctuations;
import helium314.keyboard.latin.suggestions.PunctuationSuggestions;
import helium314.keyboard.latin.suggestions.Suggest;
import helium314.keyboard.latin.suggestions.Suggest.OnGetSuggestedWordsCallback;
import helium314.keyboard.latin.suggestions.SuggestedWords;
import helium314.keyboard.latin.suggestions.SuggestedWordInfo;
import helium314.keyboard.latin.suggestions.SuggestionStripViewAccessor;
import helium314.keyboard.latin.utils.AsyncResultHolder;
import helium314.keyboard.latin.utils.GestureDataGatheringKt;
import helium314.keyboard.latin.utils.InputTypeUtils;
import helium314.keyboard.latin.utils.IntentUtils;
import helium314.keyboard.latin.utils.Log;
import helium314.keyboard.latin.utils.BackgroundGatheringCache;
import helium314.keyboard.latin.utils.RecapitalizeMode;
import helium314.keyboard.latin.utils.RecapitalizeStatus;
import helium314.keyboard.latin.utils.ScriptUtils;
import helium314.keyboard.latin.utils.StatsUtils;
import helium314.keyboard.latin.utils.TextAtCursor;
import helium314.keyboard.latin.utils.TextPlacement;
import helium314.keyboard.latin.utils.TimestampKt;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * This class manages the input logic.
 */
public final class InputLogic {
    private static final String TAG = InputLogic.class.getSimpleName();
    private static final char INLINE_EMOJI_SEARCH_MARKER = ':';
    private static final int[] EMPTY_CODE_POINTS = new int[0];

    // TODO : Remove this member when we can.
    final LatinIME mLatinIME;
    private final SuggestionStripViewAccessor mSuggestionStripViewAccessor;

    @NonNull private final InputLogicHandler mInputLogicHandler;

    // TODO : make all these fields private as soon as possible.
    // Current space state of the input method. This can be any of the above constants.
    private int mSpaceState;
    // Never null
    public SuggestedWords mSuggestedWords = SuggestedWords.getEmptyInstance();
    private final dev.vibeboard.typing.WordMemory mVbWordMemory = new dev.vibeboard.typing.WordMemory(); // vibeboard
    private final dev.vibeboard.typing.AutoSpace mVbAutoSpace = new dev.vibeboard.typing.AutoSpace(); // vibeboard
    private final dev.vibeboard.typing.HeldBackspace mVbHeldBackspace = new dev.vibeboard.typing.HeldBackspace(); // vibeboard
    private boolean mVbAutoSpaceActive; // vibeboard: the space in front of the cursor is an automatic one (after a pick or a mark)
    private int mVbAutoSpaceKind = dev.vibeboard.typing.AutoSpace.NONE; // vibeboard: PICK or MARK
    private String mVbSwipeWord; // vibeboard: the swiped word just committed with its automatic space (see vbCommitSwipe)
    private boolean mVbAddrPick = false; // vibeboard: a learned address is being picked (it replaces the whole token and is kept as an address)
    private int mVbAutoSpaceWordStart = -1; // vibeboard: where a word starts that follows the automatic space after a period
    private int mVbPeriodSpaceWordStart = -1; // vibeboard: where a word starts that follows the automatic space after a period, whatever the "keep domains" setting: it follows a period the user typed no space after, so it starts no sentence (the personal store)
    private int mVbAutoIEnd = -1; // vibeboard: where the word after the period of an automatic I starts
    public Suggest mSuggest; // non-final for active gesture data gathering, revert when data gathering phase is done (end of 2026 latest)
    private DictionaryFacilitator mDictionaryFacilitator; // non-final for active gesture data gathering, revert when data gathering phase is done (end of 2026 latest)
    private SingleDictionaryFacilitator mEmojiDictionaryFacilitator;
    public void setFacilitator(DictionaryFacilitator facilitator) { // only for active gesture data gathering, remove when data gathering phase is done (end of 2026 latest)
        if (mDictionaryFacilitator == facilitator) return;
        mDictionaryFacilitator = facilitator;
        mSuggest = new Suggest(mDictionaryFacilitator);
    }

    public LastComposedWord mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD;
    // This has package visibility so it can be accessed from InputLogicHandler.
    /* package */ final WordComposer mWordComposer;
    public final RichInputConnection mConnection;
    private final RecapitalizeStatus mRecapitalizeStatus = new RecapitalizeStatus();

    private int mDeleteCount;
    private long mLastKeyTime;
    // todo: this is not used, so either remove it or do something with it
    public final TreeSet<Long> mCurrentlyPressedHardwareKeys = new TreeSet<>();

    // Keeps track of most recently inserted text (multi-character key) for reverting
    private String mEnteredText;

    // TODO: This boolean is persistent state and causes large side effects at unexpected times.
    // Find a way to remove it for readability.
    private boolean mIsAutoCorrectionIndicatorOn;
    private long mDoubleSpacePeriodCountdownStart;

    private boolean mJustRevertedACommit = false;
    private String mVbCommitSeparator = null; // vibeboard: the separator of the commit in progress (Handles.endsHandle)
    private boolean mVbRestoring = false; // vibeboard: the word being committed is one the user restored (rejected the autocorrection of): learned at once, see vbRestoreLearning

    private long mCursorMoveExpectedUntil = 0L;

    /**
     * Create a new instance of the input logic.
     * @param latinIME the instance of the parent LatinIME. We should remove this when we can.
     * @param suggestionStripViewAccessor an object to access the suggestion strip view.
     * @param dictionaryFacilitator facilitator for getting suggestions and updating user history
     * dictionary.
     */
    public InputLogic(final LatinIME latinIME,
            final SuggestionStripViewAccessor suggestionStripViewAccessor,
            final DictionaryFacilitator dictionaryFacilitator) {
        mLatinIME = latinIME;
        mSuggestionStripViewAccessor = suggestionStripViewAccessor;
        mWordComposer = new WordComposer();
        dev.vibeboard.typing.EditorTrace.composerLength = () -> mWordComposer.getTypedWord().length(); // vibeboard: editor trace
        mConnection = new RichInputConnection(latinIME);
        mInputLogicHandler = new InputLogicHandler(mLatinIME.mHandler, this);
        // vibeboard: when the model's answer for the cascade arrives, the suggestions of the composing word are computed again (which uses it)
        dev.vibeboard.shadow.CascadeLive.refresh = () -> mLatinIME.mHandler.postUpdateSuggestionStrip(InputStyle.TYPING);
        dev.vibeboard.predict.VbPredict.specHook = this::vbSpeculateAtDown; // vibeboard: the model's letter table of the next word, asked at the touch-down of Space or a mark
        mSuggest = new Suggest(dictionaryFacilitator);
        mDictionaryFacilitator = dictionaryFacilitator;
    }

    /**
     * Initializes the input logic for input in an editor.
     * <p>
     * Call this when input starts or restarts in some editor (typically, in onStartInputView).
     *
     * @param combiningSpec the combining spec string for this subtype (from extra value)
     * @param settingsValues the current settings values
     */
    public void startInput(String combiningSpec, SettingsValues settingsValues) {
        vbMessageStart(settingsValues); // vibeboard: before the connection forgets the previous text (an app that restarts its field at a send)
        mConnection.onStartInput();
        mVbUnverified = true; // vibeboard: not read from the live field yet (see vbVerifyAgainstEditor)
        if (!mWordComposer.getTypedWord().isEmpty()) {
            // For messaging apps that offer send button, the IME does not get the opportunity
            // to capture the last word. This block should capture those uncommitted words.
            // The timestamp at which it is captured is not accurate but close enough.
            vbCommitAtEnd(); // vibeboard
            StatsUtils.onWordCommitUserTyped(mWordComposer.getTypedWord(), mWordComposer.isBatchMode());
        }
        mWordComposer.restartCombining(combiningSpec);
        resetComposingState(true /* alsoResetLastComposedWord */);
        mVbWordMemory.clear(); // vibeboard: new field
        mVbSwipeWord = null; // vibeboard: the last swipe was decided with its field (SwipeTyping.fieldEnded)
        dev.vibeboard.personal.VbPersonal.startField(); // vibeboard: the personal store keeps the previous field's last word
        dev.vibeboard.typing.LearnedCorrections.startField(); // vibeboard
        mVbHeldBackspace.end(); // vibeboard
        mDeleteCount = 0;
        mSpaceState = SpaceState.NONE;
        mRecapitalizeStatus.disable(); // Do not perform recapitalize until the cursor is moved once
        mCurrentlyPressedHardwareKeys.clear();
        mSuggestedWords = SuggestedWords.getEmptyInstance();
        // In some cases (e.g. after rotation of the device, or when scrolling the text before bringing up keyboard)
        // editorInfo.initialSelStart is not the actual cursor position, so we try using some heuristics to find the correct position.
        mConnection.tryFixIncorrectCursorPosition();
        cancelDoubleSpacePeriodCountdown();
        mInputLogicHandler.reset();
        mConnection.requestCursorUpdates(true, true);
        setInlineEmojiSearchAction(false);
    }

    /**
     * Call this when the subtype changes.
     * @param combiningSpec the spec string for the combining rules
     * @param settingsValues the current settings values
     */
    public void onSubtypeChanged(final String combiningSpec, final SettingsValues settingsValues) {
        finishInput();
        startInput(combiningSpec, settingsValues);
    }

    /**
     * Call this when the orientation changes.
     * @param settingsValues the current values of the settings.
     */
    public void onOrientationChange(final SettingsValues settingsValues) {
        // If !isComposingWord, #commitTyped() is a no-op, but still, it's better to avoid
        // the useless IPC of {begin,end}BatchEdit.
        if (mWordComposer.isComposingWord()) {
            mConnection.beginBatchEdit();
            // If we had a composition in progress, we need to commit the word so that the
            // suggestionsSpan will be added. This will allow resuming on the same suggestions
            // after rotation is finished.
            commitTyped(settingsValues, LastComposedWord.NOT_A_SEPARATOR);
            mConnection.endBatchEdit();
        }
    }

    /**
     * Clean up the input logic after input is finished.
     */
    public void finishInput() {
        mVbUnverified = true; // vibeboard: until a start (or the check on the next key) has read the field from the live connection
        if (mWordComposer.isComposingWord()) {
            mConnection.finishComposingText();
            vbCommitAtEnd(); // vibeboard
            StatsUtils.onWordCommitUserTyped(mWordComposer.getTypedWord(), mWordComposer.isBatchMode());
        }
        resetComposingState(true);
        mInputLogicHandler.reset();
        mVbWordMemory.clear(); // vibeboard: keyboard hides
        mVbSwipeWord = null; // vibeboard
        dev.vibeboard.personal.VbPersonal.endField(); // vibeboard
        dev.vibeboard.typing.LearnedCorrections.endField(); // vibeboard
        mVbHeldBackspace.end(); // vibeboard
        mSpaceState = SpaceState.NONE;
    }

    /**
     * React to a string input.
     * <p>
     * This is triggered by keys that input many characters at once, like the ".com" key or
     * some additional keys for example.
     *
     * @param settingsValues the current values of the settings.
     * @param event the input event containing the data.
     * @return the complete transaction object
     */
    public InputTransaction onTextInput(SettingsValues settingsValues, Event event, CapsMode keyboardCapsMode, LatinIME.UIHandler handler) {
        String rawText = event.getTextToCommit().toString();
        InputTransaction inputTransaction = new InputTransaction(settingsValues, event,
                SystemClock.uptimeMillis(), mSpaceState,
                getActualCapsMode(settingsValues, keyboardCapsMode));
        mConnection.beginBatchEdit();
        if (GestureDataGatheringKt.useBackgroundGathering && mConnection.hasSelection())
            BackgroundGatheringCache.INSTANCE.onEditSelection(mConnection.getSelectedText(0), mConnection.getTextBeforeCursor(40, 0), mConnection.getTextAfterCursor(40, 0));
        if (mWordComposer.isComposingWord()) {
            if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
                if (GestureDataGatheringKt.useBackgroundGathering)
                    BackgroundGatheringCache.INSTANCE.onEditWord(mWordComposer.getTypedWord());

                // stop composing, otherwise the text will end up at the end of the current word
                mConnection.finishComposingText();
                resetComposingState(false);
            } else {
                commitCurrentAutoCorrection(settingsValues, rawText, handler);
                addToHistoryIfEmoji(rawText, settingsValues); // add emoji after committing text
            }
        } else {
            addToHistoryIfEmoji(rawText, settingsValues); // add emoji before resetting, otherwise lastComposedWord is empty
            resetComposingState(true /* alsoResetLastComposedWord */);
        }
        handler.postUpdateSuggestionStrip(InputStyle.TYPING);
        final String text = performSpecificTldProcessingOnTextInput(rawText);
        if (SpaceState.PHANTOM == mSpaceState) {
            insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
        }
        mConnection.commitText(text, 1);
        mConnection.endBatchEdit();
        // Space state must be updated before calling updateShiftState
        mSpaceState = SpaceState.NONE;
        inputTransaction.setDidAffectContents();
        inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
        vbKeyPrior(dev.vibeboard.engine.KeyPriors.CAUSE_OTHER); // vibeboard: a text input (an emoji, a pasted text, a key with a text) changed the text: the next key's prior is asked for it
        return inputTransaction;
    }

    /**
     * A suggestion was picked from the suggestion strip.
     * @param settingsValues the current values of the settings.
     * @param suggestionInfo the suggestion info.
     * @param keyboardCapsMode the shift state of the keyboard, as returned by
     *     {@link helium314.keyboard.keyboard.KeyboardSwitcher#getKeyboardCapsMode()}
     * @return the complete transaction object
     */
    // Called from {@link SuggestionStripView} through the {@link SuggestionStripView#Listener}
    // interface
    public InputTransaction onPickSuggestionManually(SettingsValues settingsValues, SuggestedWordInfo suggestionInfo,
            CapsMode keyboardCapsMode, LatinIME.UIHandler handler) {
        if (isInlineEmojiSearchAction()) {
            deleteTextReplacedByEmoji();
        }

        SuggestedWords suggestedWords = mSuggestedWords;
        String suggestion = suggestionInfo.getWord();
        // If this is a punctuation picked from the suggestion strip, pass it to onCodeInput
        if (suggestion.length() == 1 && suggestedWords instanceof PunctuationSuggestions) {
            // We still want to log a suggestion click.
            StatsUtils.onPickSuggestionManually(mSuggestedWords, suggestionInfo, mDictionaryFacilitator);
            // Word separators are suggested before the user inputs something.
            // Rely on onCodeInput to do the complicated swapping/stripping logic consistently.
            Event event = Event.createPunctuationSuggestionPickedEvent(suggestionInfo);
            return onCodeInput(settingsValues, event, keyboardCapsMode, handler);
        }
        if (mWordComposer.isComposingWord() && !mWordComposer.isBatchMode()) dev.vibeboard.typing.VbComplete.onPick(mWordComposer.getTypedWord(), suggestion); // vibeboard: counts a picked completion
        if (mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !suggestionInfo.isEmoji()) dev.vibeboard.personal.VbPersonal.onStripPick(mWordComposer.getTypedWord(), suggestion); // vibeboard: picking another word over the typed string counts against it in the personal store
        if (GestureDataGatheringKt.useBackgroundGathering) {
            if (mWordComposer.isBatchMode())
                // should only happen selecting different suggestion for gesture typed word
                BackgroundGatheringCache.INSTANCE.onPickSuggestionAfterGesturing(suggestionInfo, mWordComposer.getTypedWord());
            else
                BackgroundGatheringCache.INSTANCE.onPickSuggestion(suggestionInfo, mWordComposer.getTypedWord());
        }

        vbSwipeReplace(settingsValues, suggestionInfo); // vibeboard: a pick right after a swipe replaces the swiped word
        mVbAutoSpace.disarm(); // vibeboard
        vbUpdateSearching(settingsValues); // vibeboard
        Event event = Event.createSuggestionPickedEvent(suggestionInfo);
        InputTransaction inputTransaction = new InputTransaction(settingsValues, event,
            SystemClock.uptimeMillis(), mSpaceState, keyboardCapsMode);
        // Manual pick affects the contents of the editor, so we take note of this. It's important
        // for the sequence of language switching.
        inputTransaction.setDidAffectContents();
        mConnection.beginBatchEdit();
        if (SpaceState.PHANTOM == mSpaceState && suggestion.length() > 0
                // In the batch input mode, a manually picked suggested word should just replace
                // the current batch input text and there is no need for a phantom space.
                && !mWordComposer.isBatchMode()
                // when a commit was reverted and user chose a different suggestion, we don't want
                // to insert a space before the picked word
                && !mJustRevertedACommit) {
            final int firstChar = Character.codePointAt(suggestion, 0);
            if (!settingsValues.isWordSeparator(firstChar)
                    || settingsValues.isUsuallyPrecededBySpace(firstChar)) {
                insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
            }
        }
        // vibeboard: a picked next-word prediction (nothing is being typed) never joins the text before the cursor: where no separator stands there
        // (the automatic space was refused: an address, or the cursor sits right after a word) the space is inserted here
        if (!mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && suggestion.length() > 0 && Character.isLetterOrDigit(suggestion.codePointAt(0))
                && !suggestionInfo.isKindOf(SuggestedWordInfo.KIND_APP_DEFINED) && !vbUriOrEmailField(settingsValues)
                && settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpaces && Character.isLetterOrDigit(mConnection.getCodePointBeforeCursor())) {
            mConnection.commitCodePoint(Constants.CODE_SPACE);
        }
        mJustRevertedACommit = false;

        // TODO: We should not need the following branch. We should be able to take the same
        // code path as for other kinds, use commitChosenWord, and do everything normally. We will
        // however need to reset the suggestion strip right away, because we know we can't take
        // the risk of calling commitCompletion twice because we don't know how the app will react.
        if (suggestionInfo.isKindOf(SuggestedWordInfo.KIND_APP_DEFINED)) {
            mSuggestedWords = SuggestedWords.getEmptyInstance();
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
            resetComposingState(true /* alsoResetLastComposedWord */);
            mConnection.commitCompletion(suggestionInfo.getApplicationSpecifiedCompletionInfo());
            mConnection.endBatchEdit();
            return inputTransaction;
        }

        // vibeboard: tapping the typed string of an autocorrected word (it was remembered with its candidates) restores it: the correction is unlearned, the word learned at once
        // (or, before Space: tapping the typed string while the keyboard was going to correct it)
        // vibeboard: the two tokens of a join over a stray Space restored (dev.vibeboard.shadow.StrayJoin): two strings, no word to unlearn or to learn
        final boolean vbJoinRestore = mVbWordMemory.isJoinRestore(mWordComposer, suggestion);
        if (mVbWordMemory.isForcedRestore(mWordComposer, suggestion)) dev.vibeboard.shadow.StrayJoin.onEndRestore(suggestion);
        if (vbJoinRestore) dev.vibeboard.shadow.StrayJoin.onRestore(suggestion);
        final boolean vbMemoryRestore = !vbJoinRestore && settingsValues.mVbTyping.getLearnOnRestore() && mVbWordMemory.isRestore(mWordComposer, suggestion);
        final boolean vbRestore = vbMemoryRestore || (settingsValues.mVbTyping.getLearnOnRestore() && mSuggestedWords.getWillAutoCorrect()
                && mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed() && suggestion.equals(mWordComposer.getTypedWord()));
        // vibeboard: a split of the typed string into words (dev.vibeboard.shadow.SpaceRepair) is restored the same way: the composing word is its last word, so the
        // composing region is widened over the other words first, and the pick replaces the whole split; nothing was learned as one word to unlearn
        final int vbSplitBefore = mVbWordMemory.splitPrefixLength(mWordComposer, suggestion);
        if (vbSplitBefore > 0) {
            final int vbEnd = mConnection.getExpectedSelectionStart();
            mConnection.setComposingRegion(vbEnd - mWordComposer.getTypedWord().length() - vbSplitBefore, vbEnd);
            if (mVbWordMemory.isRestore(mWordComposer, suggestion)) dev.vibeboard.shadow.SpaceRepair.onRestore(suggestion, true);
        } else if (vbMemoryRestore) unlearnWord(mWordComposer.getTypedWord(), settingsValues, DictionaryFacilitator.UnlearnEvent.REVERT);
        mVbRestoring = vbRestore;
        // vibeboard: a learned address picked while its first part is typed replaces the whole token: the composing region is widened over the part before the
        // composing word (kept as an address when the Space after it comes, never as a word); a word picked right after a sign (/ @ # ...) is kept as that sign's word
        final boolean vbAddrPick = mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !vbUriOrEmailField(settingsValues)
                && mWordComposer.getVbTokenBefore() != null && dev.vibeboard.shadow.HandleCorrect.offeredAddresses.contains(suggestion);
        if (vbAddrPick && !mWordComposer.getVbTokenBefore().isEmpty()) {
            final int vbEnd = mConnection.getExpectedSelectionStart();
            mConnection.setComposingRegion(vbEnd - mWordComposer.getTypedWord().length() - mWordComposer.getVbTokenBefore().length(), vbEnd);
        }
        final char vbPickSign = (!mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !vbUriOrEmailField(settingsValues) && suggestion.length() > 0
                && Character.isLetter(suggestion.codePointAt(0))) ? dev.vibeboard.typing.Handles.signBeforeCursor(mConnection.getTextBeforeCursor(8, 0)) : dev.vibeboard.typing.Handles.NONE;
        mVbAddrPick = vbAddrPick;
        try {
            commitChosenWord(settingsValues, suggestion, suggestionInfo, LastComposedWord.COMMIT_TYPE_MANUAL_PICK, LastComposedWord.NOT_A_SEPARATOR);
        } finally { mVbRestoring = false; mVbAddrPick = false; }
        if (vbPickSign != dev.vibeboard.typing.Handles.NONE) dev.vibeboard.personal.VbPersonal.onHandle(settingsValues, vbPickSign, suggestion, false);
        if (vbRestore) dev.vibeboard.shadow.DecoderShadow.userWordLearned(); // vibeboard: the decoder's small trie of user words is read again soon
        mConnection.endBatchEdit();
        // Don't allow cancellation of manual pick
        mLastComposedWord.deactivate();

        if (suggestionInfo.isEmoji()) {
            RecentEmojis.add(suggestion);
        }

        // Space state must be updated before calling updateShiftState
        if (settingsValues.mAutospaceAfterSuggestion) {
            // vibeboard: a real space (WEAK space state) instead of the phantom space
            if (dev.vibeboard.typing.AutoSpace.Companion.usesRealSpace(settingsValues, suggestionInfo))
                vbInsertSpaceAfterPick(settingsValues);
            else
                mSpaceState = SpaceState.PHANTOM;
        }
        inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
        setInlineEmojiSearchAction(false);

        // If we're not showing the "Touch again to save", then update the suggestion strip.
        // That's going to be predictions (or punctuation suggestions), so INPUT_STYLE_NONE.
        handler.postUpdateSuggestionStrip(InputStyle.NONE);

        StatsUtils.onPickSuggestionManually(mSuggestedWords, suggestionInfo, mDictionaryFacilitator);
        StatsUtils.onWordCommitSuggestionPickedManually(suggestionInfo.getWord(), mWordComposer.isBatchMode());
        vbKeyPrior(dev.vibeboard.engine.KeyPriors.CAUSE_PICK); // vibeboard
        return inputTransaction;
    }

    // vibeboard: a field started or the cursor moved ([why] KeyPriors.WHY_FIELD / WHY_MOVED): the key prior of the first tap is asked for now instead of after
    // that tap (dev.vibeboard.engine.KeyPriors.stateAfterReset); nothing else of the typing state is touched
    public void vbKeyPriorAfterReset(final int why) {
        try {
            if (!dev.vibeboard.engine.KeyPriors.aheadWanted()) return;
            final String[] prev = mConnection.getNgramContextFromNthPreviousWord(Settings.getValues().mSpacingAndPunctuations,
                    mWordComposer.isComposingWord() ? 2 : 1).extractPrevWordsContextArray();
            String typed = "";
            if (mWordComposer.isComposingWord()) { // the letters before the cursor: the next key goes there
                final String w = mWordComposer.getTypedWord();
                final int c = mWordComposer.getVbCursorPositionWithinWord();
                typed = c >= 0 && c < w.codePointCount(0, w.length()) ? w.substring(0, w.offsetByCodePoints(0, c)) : w;
            }
            dev.vibeboard.engine.KeyPriors.stateAfterReset(typed, prev, why);
            // the cursor moved to a word start or a boundary (not into a word): its model table too (docs section 76; only a re-opened word had one)
            if (why == dev.vibeboard.engine.KeyPriors.WHY_MOVED && !mWordComposer.isComposingWord())
                dev.vibeboard.predict.VbPredict.keyTableAtWordStart(Settings.getValues(), n -> mConnection.getTextBeforeCursor(n, 0));
        } catch (final Throwable ignored) { }
    }

    // vibeboard: a finger went down on Space or a mark that ends a word (VbTouch -> VbPredict.specAtDown, main thread): the model's letter table of the word that follows is asked for
    // now, for the text the key will leave when it is released (the strip's automatic correction in place of the typed word, else the typed word, then the key's character), instead
    // of at the commit (dev.vibeboard.engine.ModelKeyPriors.speculate / adoptSpeculation, docs section 82)
    private void vbSpeculateAtDown(final int code) {
        try {
            if (!mWordComposer.isComposingWord() || mWordComposer.isBatchMode() || mWordComposer.isCursorFrontOrMiddleOfComposingWord()) return;
            final String typed = mWordComposer.getTypedWord();
            if (typed.isEmpty()) return;
            final SuggestedWordInfo auto = mWordComposer.getAutoCorrectionOrNull();
            dev.vibeboard.predict.VbPredict.keyTableSpeculate(Settings.getValues(), n -> mConnection.getTextBeforeCursor(n, 0), typed,
                    auto != null ? auto.getWord() : typed, new String(Character.toChars(code)));
        } catch (final Throwable ignored) { }
    }

    // vibeboard: what produced the state after this key (counters prior.ws.cause.*, KeyPriors.CAUSE_*)
    private static int vbKeyPriorCause(final Event event, final InputTransaction transaction) {
        final int code = event.getCodePoint();
        if (event.getKeyCode() == KeyCode.DELETE) return dev.vibeboard.engine.KeyPriors.CAUSE_BACKSPACE;
        if (code == Constants.CODE_ENTER) return dev.vibeboard.engine.KeyPriors.CAUSE_ENTER;
        if (code == Constants.CODE_SPACE)
            return transaction.didAutoCorrect() ? dev.vibeboard.engine.KeyPriors.CAUSE_SPACE_CORRECTED : dev.vibeboard.engine.KeyPriors.CAUSE_SPACE;
        if (code > 0 && !Character.isLetterOrDigit(code)) return dev.vibeboard.engine.KeyPriors.CAUSE_PUNCT;
        return dev.vibeboard.engine.KeyPriors.CAUSE_OTHER;
    }

    // vibeboard: the composing state changed; the key prior for the next tap is computed for it off the main thread (vb_key_priors, see
    // dev.vibeboard.engine.KeyPriors). The previous words come from the text before the cursor as the suggestions read them.
    private void vbKeyPrior(final int cause) {
        dev.vibeboard.engine.KeyPriors.noteCause(cause); // what produced the state (counters prior.ws.cause.*)
        final boolean prior = dev.vibeboard.engine.KeyPriors.computeWanted(); // vibeboard: also for the key-target view (KeyViz)
        final boolean repair = dev.vibeboard.shadow.SpaceRepair.active();
        if (!prior) dev.vibeboard.engine.KeyPriors.stateChanged(null, null);
        if (!repair) dev.vibeboard.shadow.SpaceRepair.stateChanged(null, null);
        final boolean join = dev.vibeboard.shadow.StrayJoin.active();
        if (!join) dev.vibeboard.shadow.StrayJoin.stateChanged(null, null);
        if (!prior && !repair && !join) return;
        String[] prev = null;
        try {
            prev = mConnection.getNgramContextFromNthPreviousWord(Settings.getValues().mSpacingAndPunctuations,
                    mWordComposer.isComposingWord() ? 2 : 1).extractPrevWordsContextArray();
        } catch (final Throwable ignored) { }
        String vbTyped = mWordComposer.isComposingWord() ? mWordComposer.getTypedWord() : "";
        if (prior && mWordComposer.isComposingWord() && mWordComposer.isCursorFrontOrMiddleOfComposingWord()) { // a re-opened word with the cursor inside it: the next key goes there (the letters before the cursor, as after the move)
            final int c = mWordComposer.getVbCursorPositionWithinWord();
            if (c >= 0 && c < vbTyped.codePointCount(0, vbTyped.length())) vbTyped = vbTyped.substring(0, vbTyped.offsetByCodePoints(0, c));
        }
        if (prior) dev.vibeboard.engine.KeyPriors.stateChanged(vbTyped, prev);
        // vibeboard: a key was handled and the word goes on: a request made at the touch-down of Space or a mark did not come out (docs section 82)
        if (mWordComposer.isComposingWord()) dev.vibeboard.engine.ModelKeyPriors.discardSpeculation("moved");
        // vibeboard: a word was committed: the model's letter table for the word that follows is asked for now, not by the strip's prediction 100 ms later (which a quick first letter makes moot)
        // (every cause: a Backspace that empties the word, a text input, a correction have a word start too; asking twice for the same text is skipped by ModelKeyPriors.alreadyAsked)
        if (prior && !mWordComposer.isComposingWord())
            dev.vibeboard.predict.VbPredict.keyTableAtWordStart(Settings.getValues(), n -> mConnection.getTextBeforeCursor(n, 0));
        // vibeboard: the missing-space repair decodes the composing word off the main thread for the commit (dev.vibeboard.shadow.SpaceRepair)
        if (repair) dev.vibeboard.shadow.SpaceRepair.stateChanged(mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed()
                && !mWordComposer.isCursorFrontOrMiddleOfComposingWord() && !mWordComposer.isVbHandle() ? mWordComposer.getTypedWord() : null, prev);
        // vibeboard: stray spaces: the composing word and the token before the Space in front of it, decoded as one word too (dev.vibeboard.shadow.StrayJoin)
        if (join) dev.vibeboard.shadow.StrayJoin.stateChanged(mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed()
                && !mWordComposer.isCursorFrontOrMiddleOfComposingWord() && !mWordComposer.isVbHandle() ? mWordComposer.getTypedWord() : null, prev);
    }

    // vibeboard: "google. com " -> "google.com ": the word after the automatic space that follows a period was a domain ending, or the part of an
    // e-mail address up to its "@" ("sam. jones@example." -> "sam.jones@example.": the period was inside the address, no sentence ended there)
    private void vbRejoinDomain(final boolean wasComposingWord, final String typedWord, final int separator) {
        final int wordStart = mVbAutoSpaceWordStart;
        mVbAutoSpaceWordStart = -1;
        if (wordStart < 0 || !wasComposingWord || !mVbKeepDomains()
                || !(dev.vibeboard.typing.AutospaceExceptions.INSTANCE.isDomainEnding(typedWord) || typedWord.indexOf('@') > 0)) return;
        final CharSequence committed = mLastComposedWord.mCommittedWord;
        if (committed == null || !typedWord.equalsIgnoreCase(committed.toString())) return;
        final String wordAndSeparator = committed + new String(Character.toChars(separator));
        final int cursor = mConnection.getExpectedSelectionEnd();
        if (cursor - wordAndSeparator.length() != wordStart) return; // not the word that followed the automatic space
        final CharSequence before = mConnection.getTextBeforeCursor(wordAndSeparator.length() + 3, 0);
        if (before == null) return;
        final String rejoined = dev.vibeboard.typing.AutospaceExceptions.INSTANCE.rejoined(before.toString(), wordAndSeparator);
        if (rejoined == null) return;
        // the capital that the automatic space brought ("google. Com") goes with the space: no sentence starts inside an address. A capital the user
        // typed with Shift stays (only CapsMode.AUTO is the keyboard's own; AUTO_LOCKED is a field that asks for capitals)
        final String again = mLastComposedWord.mCapitalizedMode == CapsMode.AUTO && Character.isUpperCase(rejoined.charAt(0))
                ? rejoined.substring(0, 1).toLowerCase(java.util.Locale.ROOT) + rejoined.substring(1) : rejoined;
        mConnection.deleteTextBeforeCursor(again.length() + 1);
        mConnection.commitText(again, 1);
    }

    private boolean mVbKeepDomains() {
        return Settings.getValues().mVbTyping.getAutospaceKeepDomains();
    }

    // vibeboard: automatic I turns the i of "i.e." into I because of the period. When the next word, typed right behind that period,
    // turns out to be a single letter, the lowercase i comes back ("i.e"). "so do i." stays "so do I.".
    private void vbFixAutoI(final boolean wasComposingWord, final String typedWord, final int separator) {
        final int wordStart = mVbAutoIEnd;
        mVbAutoIEnd = -1;
        final CharSequence committed = mLastComposedWord.mCommittedWord;
        if (!wasComposingWord || committed == null) return;
        if (typedWord.equals("i") && committed.toString().equals("I") && separator == Constants.CODE_PERIOD) {
            mVbAutoIEnd = mConnection.getExpectedSelectionEnd(); // where the next word starts if it follows the period directly
            return;
        }
        if (wordStart < 0 || typedWord.codePointCount(0, typedWord.length()) != 1 || !Character.isLetter(typedWord.codePointAt(0))) return;
        final String wordAndSeparator = committed + new String(Character.toChars(separator));
        if (mConnection.getExpectedSelectionEnd() - wordAndSeparator.length() != wordStart) return;
        final CharSequence before = mConnection.getTextBeforeCursor(wordAndSeparator.length() + 2, 0);
        if (before == null || !before.toString().equals("I." + wordAndSeparator)) return;
        mConnection.deleteTextBeforeCursor(wordAndSeparator.length() + 2);
        mConnection.commitText("i." + wordAndSeparator, 1);
        mLastComposedWord.deactivate();
    }

    // vibeboard: a URL field (address bar) is a search as soon as its text contains a space. The text before the cursor comes from
    // the cached copy of RichInputConnection (no editor access unless the text is longer than the cache).
    private void vbUpdateSearching(final SettingsValues settingsValues) {
        final dev.vibeboard.typing.VbTypingSettings vb = settingsValues.mVbTyping;
        if (!vb.getSearchModeAvailable()) return;
        final CharSequence before = mConnection.getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE, 0);
        boolean space = false;
        if (before != null) for (int i = 0; i < before.length() && !space; i++) space = Character.isWhitespace(before.charAt(i));
        vb.setSearching(space);
    }

    // vibeboard: autocorrection as HeliBoard has it, and also in a URL field while it is a search
    private boolean vbAutoCorrectEnabled(final SettingsValues settingsValues) {
        return settingsValues.mAutoCorrectEnabled || (settingsValues.mVbTyping.getSearchActive() && settingsValues.mVbSearchAutoCorrect);
    }

    // vibeboard: this double quote closes a quotation if the paragraph before the cursor has an odd number of double quotes
    private boolean vbQuoteCloses() {
        final CharSequence before = mConnection.getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE, 0);
        if (before == null) return false;
        int quotes = 0;
        for (int i = before.length() - 1; i >= 0 && before.charAt(i) != '\n'; i--) if (before.charAt(i) == Constants.CODE_DOUBLE_QUOTE) quotes++;
        return quotes % 2 == 1;
    }

    // vibeboard: marks that go against the word when typed after a word and a space: . , ! ? : ; closing brackets, a closing double quote
    private boolean vbIsPullingMark(final int codePoint) {
        return dev.vibeboard.typing.AutoSpace.Companion.isSwapMark(codePoint) || (codePoint == Constants.CODE_DOUBLE_QUOTE && vbQuoteCloses());
    }

    // vibeboard: what is in front of the cursor: 1 = a word character and exactly one space ("word |"), 2 = exactly two spaces after a
    // character that is not a space, 0 = anything else
    private int vbSpacesBeforeMark() {
        final CharSequence before = mConnection.getTextBeforeCursor(4, 0);
        if (before == null) return 0;
        int spaces = 0;
        while (spaces < before.length() && before.charAt(before.length() - 1 - spaces) == Constants.CODE_SPACE) spaces++;
        final int rest = before.length() - spaces;
        if (spaces == 0 || spaces > 2 || rest < 1 || Character.isWhitespace(before.charAt(rest - 1))) return 0;
        if (spaces == 1 && !Character.isLetterOrDigit(Character.codePointBefore(before, rest))) return 0;
        // a URL field: without another space the text would look like a URL once the space is gone, and get no space after the mark
        if (spaces == 1 && InputTypeUtils.isUriOrEmailType(Settings.getValues().mInputAttributes.mInputType)) {
            final CharSequence all = mConnection.getTextBeforeCursor(Constants.EDITOR_CONTENTS_CACHE_SIZE, 0);
            if (all == null) return 0;
            for (int i = 0; i < all.length() - 1; i++) if (Character.isWhitespace(all.charAt(i))) return 1;
            return 0;
        }
        return spaces;
    }

    // vibeboard: the automatic space after a tapped suggestion, in the place of the phantom space
    private void vbInsertSpaceAfterPick(final SettingsValues settingsValues) {
        final int r = vbInsertAutoSpace(settingsValues, VB_SPACE_PICK, false);
        if (r == VB_SPACE_BLOCKED_WORD) mSpaceState = SpaceState.NONE; // the cursor is inside a word
        // a space or a mark follows (a word typed right here still gets its space, as with the phantom space before the real one),
        // or no automatic space here (URL, email...): as before
        else if (r != VB_SPACE_ADDED) mSpaceState = SpaceState.PHANTOM;
    }

    // vibeboard: swipe typing (vb_swipe_typing, see dev.vibeboard.swipe.SwipeTyping). The first word is committed at once with a real automatic
    // space after it; Backspace right after removes both (vbUndoSwipe), a pick from the strip replaces them (vbSwipeReplace). Where the field takes
    // no automatic space (URL, email, the setting off) this returns false and HeliBoard's path runs: a composing gesture word with a phantom space.
    private boolean vbCommitSwipe(final SettingsValues sv, final SuggestedWords suggestedWords, final KeyboardSwitcher keyboardSwitcher) {
        if (dev.vibeboard.swipe.SwipeTyping.noResult()) return true; // a swipe without a word commits nothing (not the previous strip's first word)
        final String word = suggestedWords.isEmpty() ? null : suggestedWords.getWord(0);
        if (TextUtils.isEmpty(word) || !sv.mAutospaceAfterGestureTyping || !sv.mVbTyping.treatsAsOrdinaryText(sv.mInputAttributes.mInputType)) return false;
        mConnection.beginBatchEdit();
        if (SpaceState.PHANTOM == mSpaceState) insertAutomaticSpaceIfOptionsAndTextAllow(sv);
        mSpaceState = SpaceState.NONE;
        mWordComposer.setBatchInputWord(word);
        final CharSequence vbBefore = mConnection.getTextBeforeCursor(40, 0);
        final String vbCapital = vbSwipedCapital(sv, word, vbBefore);
        commitChosenWord(sv, word, suggestedWords.getInfo(0), LastComposedWord.COMMIT_TYPE_DECIDED_WORD, LastComposedWord.NOT_A_SEPARATOR);
        mVbWordMemory.onSwipe(sv, word, suggestedWords, vbBefore);
        final boolean spaced = vbInsertAutoSpace(sv, VB_SPACE_SWIPE, false) == VB_SPACE_ADDED;
        mConnection.endBatchEdit();
        mLatinIME.mHandler.setSuggestions(suggestedWords); // the strip was set before the commit, when an empty field showed the start suggestions
        dev.vibeboard.swipe.SwipeTyping.committed(vbCapital);
        if (spaced) {
            mVbAutoSpace.armSwipe();
            mVbSwipeWord = word;
        } else {
            mSpaceState = SpaceState.PHANTOM;
            dev.vibeboard.swipe.SwipeTyping.kept(1);
        }
        keyboardSwitcher.updateShiftState(getCurrentAutoCapsState(sv), getCurrentRecapitalizeState());
        return true;
    }

    // vibeboard: the capital form the user gave a swiped word with Shift, where learned capitals may learn (the conditions of vbLearnCapitals); null: none
    private String vbSwipedCapital(final SettingsValues sv, final String word, final CharSequence before) {
        if (!sv.mVbTyping.getLearnedCapitals() || before == null || !sv.needsToLookupSuggestions() || sv.mIncognitoModeEnabled || !sv.mUsePersonalizedDicts
                || mConnection.hasSlowInputConnection()) return null;
        return dev.vibeboard.typing.LearnedCapitals.swipedForm(word, mWordComposer.getCapitalizedMode(), () -> dev.vibeboard.typing.LearnedCapitals.isSentenceStart(before));
    }

    // vibeboard: the swiped word stays (anything but Backspace or a strip pick came next)
    private void vbSwipeSettled() {
        if (mVbSwipeWord == null) return;
        mVbSwipeWord = null;
        dev.vibeboard.swipe.SwipeTyping.kept(1);
    }

    // vibeboard: Backspace right after a swipe removes the swiped word with its automatic space (as HeliBoard's Backspace removes a gesture word)
    private boolean vbUndoSwipe(final InputTransaction inputTransaction) {
        final String word = mVbSwipeWord;
        mVbSwipeWord = null;
        final CharSequence before = mConnection.getTextBeforeCursor(word.length() + 1, 0);
        if (before == null || !TextUtils.equals(before, word + " ")) {
            dev.vibeboard.swipe.SwipeTyping.kept(1);
            return false;
        }
        mConnection.deleteTextBeforeCursor(word.length() + 1);
        unlearnWord(word, inputTransaction.getSettingsValues(), DictionaryFacilitator.UnlearnEvent.REJECTION);
        dev.vibeboard.swipe.SwipeTyping.deleted();
        inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
        return true;
    }

    // vibeboard: a pick from the strip right after a swipe replaces the swiped word: it and its automatic space go, the pick commits the new word
    private void vbSwipeReplace(final SettingsValues sv, final SuggestedWordInfo picked) {
        final String word = mVbSwipeWord;
        if (word == null) return;
        mVbSwipeWord = null;
        int slot = 0;
        for (int i = 0; i < mSuggestedWords.size() && i < dev.vibeboard.swipe.SwipeTyping.SUGGESTIONS; i++)
            if (mSuggestedWords.getWord(i).equals(picked.getWord())) { slot = i + 1; break; }
        final CharSequence before = mConnection.getTextBeforeCursor(word.length() + 1, 0);
        if (!mVbAutoSpace.isSwipe() || slot == 0 || before == null || !TextUtils.equals(before, word + " ")) {
            dev.vibeboard.swipe.SwipeTyping.kept(1);
            return;
        }
        dev.vibeboard.swipe.SwipeTyping.kept(slot, true);
        mConnection.deleteTextBeforeCursor(word.length() + 1);
        if (slot != 1) unlearnWord(word, sv, DictionaryFacilitator.UnlearnEvent.REVERT);
        mSpaceState = SpaceState.NONE;
    }

    // vibeboard: what asked for an automatic space (vbInsertAutoSpace), and what came of it
    private static final int VB_SPACE_PICK = 0, VB_SPACE_SWIPE = 1, VB_SPACE_MARK = 2;
    private static final String[] VB_SPACE_TRACE = { "pick-space", "swipe-space", "mark-space" };
    private static final int VB_SPACE_ADDED = 0, VB_SPACE_BLOCKED = 1, VB_SPACE_REFUSED = 2, VB_SPACE_BLOCKED_WORD = 3;

    // vibeboard: inserts a real automatic space (after a pick, a swiped word or a mark) where the phantom space would have been inserted later,
    // and puts the input in the WEAK space state. What follows the cursor decides, with one rule for all three (dev.vibeboard.typing.NextChar):
    // a space, a mark such as . or ) or a letter blocks it; the end of the text, a line break, invisible characters and a failed read do not.
    // Returns VB_SPACE_ADDED, VB_SPACE_BLOCKED (by a space or mark after the cursor), VB_SPACE_BLOCKED_WORD (by a letter: the cursor is inside a\n    // word) or VB_SPACE_REFUSED (the settings or the text before allow none: URL...).
    // The editor trace gets one line per decision: cb=pick-space|swipe-space|mark-space args=[added:CLASS] or [skipped:CLASS|not-allowed:CLASS].
    // movedSpace: the mark took the space that stood before it, which goes back after the mark even before the next word
    private int vbInsertAutoSpace(final SettingsValues settingsValues, final int kind, final boolean movedSpace) {
        dev.vibeboard.typing.EditorTrace.tag("autospace");
        final CharSequence after = mConnection.getTextAfterCursor(1, 0);
        final String nextClass = dev.vibeboard.typing.NextChar.classOf(after);
        final String described = dev.vibeboard.typing.NextChar.describe(after, nextClass);
        if (dev.vibeboard.typing.NextChar.blocksSpace(nextClass, movedSpace)) {
            dev.vibeboard.typing.EditorTrace.callback(VB_SPACE_TRACE[kind], "skipped:" + described);
            return dev.vibeboard.typing.NextChar.WORD.equals(nextClass) ? VB_SPACE_BLOCKED_WORD : VB_SPACE_BLOCKED;
        }
        mConnection.beginBatchEdit();
        final boolean inserted = insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues); // its own answer: the cursor position may be unknown
        mConnection.endBatchEdit();
        dev.vibeboard.typing.EditorTrace.callback(VB_SPACE_TRACE[kind], (inserted ? "added:" : "skipped:not-allowed:") + described);
        if (!inserted) return VB_SPACE_REFUSED;
        mSpaceState = SpaceState.WEAK;
        if (kind != VB_SPACE_MARK) { mVbAutoSpace.armPick(); mDoubleSpacePeriodCountdownStart = SystemClock.uptimeMillis(); } // vibeboard: with double-space-period on, a typed space now counts as the second one
        else mVbAutoSpace.armMark();
        mLastComposedWord.deactivate(); // Backspace deletes just the space
        return VB_SPACE_ADDED;
    }

    /** indicates that the next selection update is expected to be a cursor move (though not needed for arrow keys) */
    // vibeboard: the composing word is left as it is (input finished or restarted): a commit without autocorrection
    private void vbCommitAtEnd() {
        final String typed = mWordComposer.getTypedWord();
        dev.vibeboard.glue.LlmGlue.onCommit(typed, n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard
        dev.vibeboard.swipe.SwipeTyping.wordCommitted(typed, mWordComposer.isBatchMode()); // vibeboard: a deleted swipe's row learns what came in its place
        VbCollect.onCommit(typed, typed, LastComposedWord.COMMIT_TYPE_USER_TYPED_WORD, LastComposedWord.NOT_A_SEPARATOR,
                null, null, mWordComposer.isBatchMode());
    }

    public void setExpectCursorMove() {
        mCursorMoveExpectedUntil = SystemClock.elapsedRealtime() + 500;
    }

    private boolean mightBeExpectedCursorMove() {
        boolean isMove = mCursorMoveExpectedUntil > SystemClock.elapsedRealtime();
        mCursorMoveExpectedUntil = 0L;
        return isMove;
    }

    /**
     * Consider an update to the cursor position. Evaluate whether this update has happened as
     * part of normal typing or whether it was an explicit cursor move by the user. In any case,
     * do the necessary adjustments.
     * @param oldSelStart old selection start
     * @param oldSelEnd old selection end
     * @param newSelStart new selection start
     * @param newSelEnd new selection end
     * @param settingsValues the current values of the settings.
     * @return whether the cursor has moved as a result of user interaction.
     */
    public boolean onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart,
             int newSelEnd, int composingSpanStart, int composingSpanEnd, SettingsValues settingsValues) {
        boolean expectCursorMove = mightBeExpectedCursorMove(); // reset the timer
        if (mConnection.isBelatedExpectedUpdate(oldSelStart, newSelStart, oldSelEnd, newSelEnd, composingSpanStart, composingSpanEnd)) {
            dev.vibeboard.typing.EditorTrace.callback("update-belated", ""); // vibeboard
            // return whether we expect a user-initiated explicit cursor move (i.e. not as result of other input, but e.g. space swipe)
            // note that arrow keys are not considered, because for them isBelatedExpectedUpdate returns false
            return expectCursorMove;
        }
        VbCollect.userMovedCursor(); // vibeboard

        mVbWordMemory.onCursorJump(); // vibeboard
        mVbSwipeWord = null; // vibeboard
        dev.vibeboard.swipe.SwipeTyping.cursorMoved(newSelStart == 0 && newSelEnd == 0 && oldSelStart > 0 && !mConnection.hasTextAfterCursor()); // vibeboard
        if (newSelStart == 0 && newSelEnd == 0) { // vibeboard: the field is empty or the cursor is at its start: nothing of earlier text may act on what comes next
            // the editor emptied the field after it held text (a send): the text, from the connection's cache, may stay in memory as the model's context
            if (oldSelStart > 0 && dev.vibeboard.predict.VbPredict.prevMessageWanted() && !mConnection.hasTextAfterCursor())
                dev.vibeboard.predict.VbPredict.onFieldEmptied(settingsValues, mConnection.vbCachedTextBeforeCursor());
            mVbWordMemory.clear();
            mVbAutoSpace.disarm();
            mVbAutoSpaceWordStart = -1;
            mVbPeriodSpaceWordStart = -1;
            mVbAutoIEnd = -1;
        }

        // if all text is gone, we treat it like onStartInput
        if (GestureDataGatheringKt.useBackgroundGathering && newSelStart == 0 && newSelEnd == 0 && !mConnection.hasTextAfterCursor())
            BackgroundGatheringCache.saveOrClear(mLatinIME);

        // TODO: the following is probably better done in resetEntireInputState().
        // it should only happen when the cursor moved, and the very purpose of the
        // test below is to narrow down whether this happened or not. Likewise with
        // the call to updateShiftState.
        // We set this to NONE because after a cursor move, we don't want the space
        // state-related special processing to kick in.
        mSpaceState = SpaceState.NONE;

        final boolean selectionChangedOrSafeToReset =
                oldSelStart != newSelStart || oldSelEnd != newSelEnd // selection changed
                || !mWordComposer.isComposingWord(); // safe to reset
        final boolean hasOrHadSelection = (oldSelStart != oldSelEnd || newSelStart != newSelEnd);
        final int moveAmount = newSelStart - oldSelStart;
        // As an added small gift from the framework, it happens upon rotation when there
        // is a selection that we get a wrong cursor position delivered to startInput() that
        // does not get reflected in the oldSel{Start,End} parameters to the next call to
        // onUpdateSelection. In this case, we may have set a composition, and when we're here
        // we realize we shouldn't have. In theory, in this case, selectionChangedOrSafeToReset
        // should be true, but that is if the framework had taken that wrong cursor position
        // into account, which means we have to reset the entire composing state whenever there
        // is or was a selection regardless of whether it changed or not.
        if (hasOrHadSelection || !settingsValues.needsToLookupSuggestions()
                || (selectionChangedOrSafeToReset
                        && !mWordComposer.moveCursorByAndReturnIfInsideComposingWord(moveAmount))) {
            // If we are composing a word and moving the cursor, we would want to set a
            // suggestion span for recorrection to work correctly. Unfortunately, that
            // would involve the keyboard committing some new text, which would move the
            // cursor back to where it was. Latin IME could then fix the position of the cursor
            // again, but the asynchronous nature of the calls results in this wreaking havoc
            // with selection on double tap and the like.
            // Another option would be to send suggestions each time we set the composing
            // text, but that is probably too expensive to do, so we decided to leave things
            // as is.
            // Also, we're posting a resume suggestions message, and this will update the
            // suggestions strip in a few milliseconds, so if we cleared the suggestion strip here
            // we'd have the suggestion strip noticeably janky. To avoid that, we don't clear
            // it here, which means we'll keep outdated suggestions for a split second but the
            // visual result is better.
            resetEntireInputState(newSelStart, newSelEnd, false /* clearSuggestionStrip */);
        } else {
            // resetEntireInputState calls resetCachesUponCursorMove, but forcing the
            // composition to end. But in all cases where we don't reset the entire input
            // state, we still want to tell the rich input connection about the new cursor
            // position so that it can update its caches.
            mConnection.resetCachesUponCursorMoveAndReturnSuccess(
                    newSelStart, newSelEnd, false /* shouldFinishComposition */);
        }

        if (!mConnection.isCursorPositionKnown()) mLatinIME.mHandler.postResetCachesSlow(true, 1); // vibeboard: the editor did not answer the read after the move: read again later, suggestions come back with it
        vbKeyPriorAfterReset(dev.vibeboard.engine.KeyPriors.WHY_MOVED); // vibeboard: the key prior of the next tap, asked now (not after that tap)
        // The cursor has been moved : we now accept to perform recapitalization
        mRecapitalizeStatus.enable();
        // We moved the cursor. If we are touching a word, we need to resume suggestion.
        // vibeboard: while Backspace is held nothing is resumed, whatever the source (the word is resumed once, at the release)
        if (mVbHeldBackspace.getActive()) mLatinIME.mHandler.cancelResumeSuggestions();
        else mLatinIME.mHandler.postResumeSuggestions(true /* shouldDelay */);
        // Stop the last recapitalization, if started.
        mRecapitalizeStatus.stop();
        return true;
    }

    public boolean moveCursorByAndReturnIfInsideComposingWord(int distance) {
        return mWordComposer.moveCursorByAndReturnIfInsideComposingWord(distance);
    }

    /**
     * React to a code input. It may be a code point to insert, or a symbolic value that influences
     * the keyboard behavior.
     * <p>
     * Typically, this is called whenever a key is pressed on the software keyboard. This is not
     * the entry point for gesture input; see the onBatchInput* family of functions for this.
     *
     * @param settingsValues the current settings values.
     * @param event the event to handle.
     * @param keyboardCapsMode the current shift mode of the keyboard, as returned by
     *     {@link helium314.keyboard.keyboard.KeyboardSwitcher#getKeyboardCapsMode()}
     * @return the complete transaction object
     */
    private boolean mVbNumberSymbol; // vibeboard: the key code being processed was chosen from the popup of a number key (no automatic space after it)

    // vibeboard: the keys that only change the layout (the same keys after which HeliBoard keeps the last composed word active)
    private static boolean vbOnlySwitchesLayout(final int keyCode) {
        return keyCode == KeyCode.SHIFT || keyCode == KeyCode.CAPS_LOCK || keyCode == KeyCode.SYMBOL_ALPHA || keyCode == KeyCode.ALPHA || keyCode == KeyCode.SYMBOL;
    }

    public InputTransaction onCodeInput(SettingsValues settingsValues, @NonNull Event event,
            CapsMode keyboardCapsMode, LatinIME.UIHandler handler) {
        mVbNumberSymbol = dev.vibeboard.layout.VbLayout.takeNumberSymbol(); // vibeboard
        mJustRevertedACommit = false;
        if (event.getCodePoint() > 0) mLatinIME.vbTyped(); // vibeboard: a character is typed (the paste chip's offer)
        dev.vibeboard.typing.EditorTrace.tag(event.isKeyRepeat() ? "repeat" : "key"); // vibeboard
        // vibeboard: a key that only changes the layout (Shift, the symbols and letters keys) leaves the automatic space armed: a ")" or a closing quote
        // typed from the symbols layout right after "word. " takes the space in front of it, as a mark typed without a layout change does
        mVbAutoSpaceKind = vbOnlySwitchesLayout(event.getKeyCode()) ? dev.vibeboard.typing.AutoSpace.NONE : mVbAutoSpace.consume(mSpaceState == SpaceState.WEAK); // vibeboard
        mVbAutoSpaceActive = mVbAutoSpaceKind != dev.vibeboard.typing.AutoSpace.NONE;
        if (!(mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.SWIPE && event.getKeyCode() == KeyCode.DELETE)) vbSwipeSettled(); // vibeboard
        vbUpdateSearching(settingsValues); // vibeboard
        // vibeboard: any other key ends held deletion (the release callback may not have arrived)
        if (mVbHeldBackspace.getActive() && !(event.getKeyCode() == KeyCode.DELETE && event.isKeyRepeat()))
            onBackspaceReleased(settingsValues);
        vbRelearnCursor(); // vibeboard
        if (!event.isKeyRepeat()) vbVerifyAgainstEditor(settingsValues, event.getKeyCode() == KeyCode.DELETE); // vibeboard

        if (GestureDataGatheringKt.useBackgroundGathering && mConnection.hasSelection())
            BackgroundGatheringCache.INSTANCE.onEditSelection(mConnection.getSelectedText(0), mConnection.getTextBeforeCursor(40, 0), mConnection.getTextAfterCursor(40, 0));
        if (GestureDataGatheringKt.useBackgroundGathering && mWordComposer.isComposingWord() && mWordComposer.isCursorFrontOrMiddleOfComposingWord())
            BackgroundGatheringCache.INSTANCE.onEditWord(mWordComposer.getTypedWord());

        Event processedEvent = mWordComposer.processEvent(event);
        InputTransaction inputTransaction = new InputTransaction(settingsValues,
                processedEvent, SystemClock.uptimeMillis(), mSpaceState,
                getActualCapsMode(settingsValues, keyboardCapsMode));
        if (processedEvent.getKeyCode() != KeyCode.DELETE
                || inputTransaction.getTimestamp() > mLastKeyTime + settingsValues.mKeyLongpressTimeout) {
            mDeleteCount = 0;
        }
        mLastKeyTime = inputTransaction.getTimestamp();
        mConnection.beginBatchEdit();
        if (!mWordComposer.isComposingWord()) {
            // TODO: is this useful? It doesn't look like it should be done here, but rather after
            // a word is committed.
            mIsAutoCorrectionIndicatorOn = false;
        }

        // TODO: Consolidate the double-space period timer, mLastKeyTime, and the space state.
        if (processedEvent.getCodePoint() != Constants.CODE_SPACE) {
            cancelDoubleSpacePeriodCountdown();
        }

        Event currentEvent = processedEvent;
        while (null != currentEvent) {
            if (currentEvent.isConsumed()) {
                handleConsumedEvent(currentEvent, inputTransaction);
            } else if (currentEvent.isFunctionalKeyEvent()) {
                handleFunctionalEvent(currentEvent, inputTransaction, handler);
            } else {
                handleNonFunctionalEvent(currentEvent, inputTransaction, handler);
            }
            currentEvent = currentEvent.getNextEvent();
        }
        if (!inputTransaction.didAutoCorrect() && processedEvent.getKeyCode() != KeyCode.SHIFT
                && processedEvent.getKeyCode() != KeyCode.CAPS_LOCK
                && processedEvent.getKeyCode() != KeyCode.SYMBOL_ALPHA
                && processedEvent.getKeyCode() != KeyCode.ALPHA
                && processedEvent.getKeyCode() != KeyCode.SYMBOL)
            mLastComposedWord.deactivate();
        // vibeboard: at a line start the strip asks for next-word predictions: HeliBoard sets the neutral strip after a line break and does not update it
        // (after ". " its space branch already updates an empty strip; asking there too would change the automatic-space handling of the next key).
        if (processedEvent.getCodePoint() == Constants.CODE_ENTER && !inputTransaction.requiresUpdateSuggestions() && vbAtStart(settingsValues)) {
            inputTransaction.setRequiresUpdateSuggestions();
            VbCollect.countArm("pred.start_ask");
        }
        mConnection.endBatchEdit();
        VbCollect.eventDone(); // vibeboard
        vbKeyPrior(vbKeyPriorCause(processedEvent, inputTransaction)); // vibeboard
        return inputTransaction;
    }

    public void onStartBatchInput(SettingsValues settingsValues, KeyboardSwitcher keyboardSwitcher, LatinIME.UIHandler handler) {
        mInputLogicHandler.onStartBatchInput();
        mLatinIME.vbTyped(); // vibeboard: a swipe is typing
        vbSwipeSettled(); // vibeboard
        if (settingsValues.mVbTyping.getSwipeTyping()) dev.vibeboard.swipe.SwipeModel.swipeStarted(n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard: the model evaluates the context during the swipe
        handler.showGesturePreviewAndSetSuggestions(SuggestedWords.getEmptyBatchInstance(), false);
        handler.cancelUpdateSuggestionStrip();
        ++mAutoCommitSequenceNumber;

        if (GestureDataGatheringKt.useBackgroundGathering && mConnection.hasSelection())
            BackgroundGatheringCache.INSTANCE.onEditSelection(mConnection.getSelectedText(0), mConnection.getTextBeforeCursor(40, 0), mConnection.getTextAfterCursor(40, 0));
        if (GestureDataGatheringKt.useBackgroundGathering && mWordComposer.isComposingWord() && mWordComposer.isCursorFrontOrMiddleOfComposingWord())
            BackgroundGatheringCache.INSTANCE.onEditWord(mWordComposer.getTypedWord());

        mConnection.beginBatchEdit();
        if (mWordComposer.isComposingWord()) {
            if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
                // If we are in the middle of a recorrection, we need to commit the recorrection
                // first so that we can insert the batch input at the current cursor position.
                // We also need to unlearn the original word that is now being corrected.
                unlearnWord(mWordComposer.getTypedWord(), settingsValues, DictionaryFacilitator.UnlearnEvent.BACKSPACE);
                resetEntireInputState(mConnection.getExpectedSelectionStart(), mConnection.getExpectedSelectionEnd(), true);
            } else if (mWordComposer.isSingleLetter() && ! isInlineEmojiSearchAction()) {
                // We auto-correct the previous (typed, not gestured) string iff it's one character
                // long. The reason for this is, even in the middle of gesture typing, you'll still
                // tap one-letter words and you want them auto-corrected (typically, "i" in English
                // should become "I"). However for any longer word, we assume that the reason for
                // tapping probably is that the word you intend to type is not in the dictionary,
                // so we do not attempt to correct, on the assumption that if that was a dictionary
                // word, the user would probably have gestured instead.
                commitCurrentAutoCorrection(settingsValues, LastComposedWord.NOT_A_SEPARATOR,
                        handler);
            } else {
                commitTyped(settingsValues, LastComposedWord.NOT_A_SEPARATOR);
            }
        } else if (mConnection.hasSelection()) {
            final CharSequence selectedText = mConnection.getSelectedText(0);
            if (selectedText != null)
                // set selected text as rejected to avoid glide typing resulting in exactly the selected word again
                mWordComposer.setRejectedBatchModeSuggestion(selectedText.toString());
        }
        final int codePointBeforeCursor = mConnection.getCodePointBeforeCursor();
        if (Character.isLetterOrDigit(codePointBeforeCursor)
                || settingsValues.isUsuallyFollowedBySpace(codePointBeforeCursor)) {
            // autoShiftHasBeenOverridden is weird
            // before switching CapsMode to enum, it was CapsMode != autoCapsState
            // autoCapsState is 0 (off), 0x1000, 0x2000, 0x4000 or a combination
            // old CapsMode was 0 (off), 1, 3, 5, 7
            // meaning both were incompatible, and the check was just returning whether both were 0
            // todo: maybe adjust this?
            boolean autoShiftHasBeenOverridden =
                (keyboardSwitcher.getKeyboardCapsMode() == CapsMode.OFF) != (getCurrentAutoCapsState(settingsValues) == 0);
            if (settingsValues.mAutospaceBeforeGestureTyping)
                mSpaceState = SpaceState.PHANTOM; // influences autoCapsState
            if (!autoShiftHasBeenOverridden) {
                // When we change the space state, we need to update the shift state of the
                // keyboard unless it has been overridden manually. This is happening for example
                // after typing some letters and a period, then gesturing; the keyboard is not in
                // caps mode yet, but since a gesture is starting, it should go in caps mode,
                // unless the user explicitly said it should not.
                keyboardSwitcher.updateShiftState(getCurrentAutoCapsState(settingsValues), getCurrentRecapitalizeState());
            }
        }
        mConnection.endBatchEdit();
        mWordComposer.setCapitalizedModeAtStartComposingTime(
                getActualCapsMode(settingsValues, keyboardSwitcher.getKeyboardCapsMode()));
    }

    /* The sequence number member is only used in onUpdateBatchInput. It is increased each time
     * auto-commit happens. The reason we need this is, when auto-commit happens we trim the
     * input pointers that are held in a singleton, and to know how much to trim we rely on the
     * results of the suggestion process that is held in mSuggestedWords.
     * However, the suggestion process is asynchronous, and sometimes we may enter the
     * onUpdateBatchInput method twice without having recomputed suggestions yet, or having
     * received new suggestions generated from not-yet-trimmed input pointers. In this case, the
     * mIndexOfTouchPointOfSecondWords member will be out of date, and we must not use it lest we
     * remove an unrelated number of pointers (possibly even more than are left in the input
     * pointers, leading to a crash).
     * To avoid that, we increase the sequence number each time we auto-commit and trim the
     * input pointers, and we do not use any suggested words that have been generated with an
     * earlier sequence number.
     */
    private int mAutoCommitSequenceNumber = 1;
    public void onUpdateBatchInput(final InputPointers batchPointers) {
        mInputLogicHandler.onUpdateBatchInput(batchPointers, mAutoCommitSequenceNumber);
    }

    public void onEndBatchInput(final InputPointers batchPointers) {
        mInputLogicHandler.updateTailBatchInput(batchPointers, mAutoCommitSequenceNumber);
        ++mAutoCommitSequenceNumber;
    }

    public void onCancelBatchInput(final LatinIME.UIHandler handler) {
        mInputLogicHandler.onCancelBatchInput();
        handler.showGesturePreviewAndSetSuggestions(
                SuggestedWords.getEmptyInstance(), true /* dismissGestureFloatingPreviewText */);
    }

    // TODO: on the long term, this method should become private, but it will be difficult.
    // Especially, how do we deal with InputMethodService.onDisplayCompletions?
    // vibeboard: the cascade. After the suggestions of the composing word were shown, if the decoder was unsure about it and the model could be asked, the request is queued
    // (main thread, never blocking: the model runs on its own worker) right after the key (CascadeLive.debounceMs, 0 since p2-llmfast), so that the answer can come before the space.
    private final android.os.Handler mVbCascadeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable mVbCascadeSubmit = this::vbCascadeSubmit;

    private void vbCascadeAfterSuggestions() {
        if (!mWordComposer.isComposingWord() || mWordComposer.isBatchMode()) return;
        dev.vibeboard.shadow.CascadeLive.INSTANCE.maybePrefetch(mWordComposer.getTypedWord(), () -> vbCascadeContext(mWordComposer.getTypedWord())); // vibeboard: at a word's first letter the model evaluates the text before it (p2-llmfast)
        if (!dev.vibeboard.shadow.CascadeLive.INSTANCE.wantsRequest(mWordComposer.getTypedWord())) return;
        mVbCascadeHandler.removeCallbacks(mVbCascadeSubmit);
        if (dev.vibeboard.shadow.CascadeLive.debounceMs <= 0) vbCascadeSubmit();
        else mVbCascadeHandler.postDelayed(mVbCascadeSubmit, dev.vibeboard.shadow.CascadeLive.debounceMs);
    }

    private void vbRecomputeAtCommit(final SettingsValues settingsValues) {
        final long t0 = System.nanoTime();
        final String typed = mWordComposer.getTypedWord();
        try {
            getSuggestedWords(InputStyle.TYPING, mConnection.getTextAtCursor(), SuggestedWords.NOT_A_SEQUENCE_NUMBER, suggestedWords -> {
                if (!suggestedWords.isEmpty() && typed.equals(mWordComposer.getTypedWord())) mSuggestionStripViewAccessor.setSuggestions(suggestedWords);
            });
        } catch (Throwable ignored) { /* the committed word is then what the keyboard had */ }
        dev.vibeboard.shadow.LiveDecoder.INSTANCE.noteCommitRecompute(typed, (System.nanoTime() - t0) / 1e6f,
                dev.vibeboard.shadow.LiveDecoder.INSTANCE.staleFor(mWordComposer.getTypedWord()));
    }

    private void vbCascadeSubmit() {
        if (!mWordComposer.isComposingWord()) return;
        final String typed = mWordComposer.getTypedWord();
        dev.vibeboard.shadow.CascadeLive.INSTANCE.submitPending(typed, () -> vbCascadeContext(typed));
    }

    private String vbCascadeContext(final String typed) {
        return dev.vibeboard.glue.LlmGlue.cascadeContext(typed, n -> mConnection.getTextBeforeCursor(n, 0));
    }

    public void setSuggestedWords(final SuggestedWords suggestedWords) {
        if (!suggestedWords.isEmpty()) {
            final SuggestedWordInfo suggestedWordInfo;
            if (suggestedWords.getWillAutoCorrect()) {
                suggestedWordInfo = suggestedWords.getInfo(SuggestedWords.INDEX_OF_AUTO_CORRECTION);
            } else {
                // We can't use suggestedWords.getWord(SuggestedWords.INDEX_OF_TYPED_WORD)
                // because it may differ from mWordComposer.mTypedWord.
                suggestedWordInfo = suggestedWords.getTypedWordInfo();
            }
            mWordComposer.setAutoCorrection(suggestedWordInfo);
        }
        mSuggestedWords = suggestedWords;
        vbCascadeAfterSuggestions(); // vibeboard
        // vibeboard: the indicator (a suggestion span flagged as autocorrection, drawn by editors as an underline that comes and goes) is optional
        final boolean newAutoCorrectionIndicator = suggestedWords.getWillAutoCorrect() && Settings.getValues().mVbTyping.getAutocorrectIndicator();

        // Put a blue underline to a word in TextView which will be auto-corrected.
        if (mIsAutoCorrectionIndicatorOn != newAutoCorrectionIndicator && mWordComposer.isComposingWord()) {
            mIsAutoCorrectionIndicatorOn = newAutoCorrectionIndicator;
            final CharSequence textWithUnderline = getTextWithUnderline(mWordComposer.getTypedWord());
            setComposingTextInternal(textWithUnderline, 1);
        }
    }

    /**
     * Handle a consumed event.
     * <p>
     * Consumed events represent events that have already been consumed, typically by the
     * combining chain.
     *
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleConsumedEvent(final Event event, final InputTransaction inputTransaction) {
        // A consumed event may have text to commit and an update to the composing state, so
        // we evaluate both. With some combiners, it's possible than an event contains both
        // and we enter both of the following if clauses.
        final CharSequence textToCommit = event.getTextToCommit();
        if (!TextUtils.isEmpty(textToCommit)) {
            mConnection.commitText(textToCommit, 1);
            inputTransaction.setDidAffectContents();
        }
        if (mWordComposer.isComposingWord()) {
            // Khipro auto-space after suggestion: when user picks a suggestion and starts composing the next word,
            // insert space automatically, but skip it if the next character is punctuation (. , ; : ! ?) or word connector.
            final int codePoint = event.getCodePoint();
            final SettingsValues settingsValues = inputTransaction.getSettingsValues();
            if (SpaceState.PHANTOM == inputTransaction.getSpaceState()
                    && "bn_khipro".equals(mWordComposer.getCombiningSpec())
                    && !settingsValues.isWordConnector(codePoint)
                    && !settingsValues.isUsuallyFollowedBySpace(codePoint)) {
                insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
                mSpaceState = SpaceState.NONE;
            }
            setComposingTextInternal(mWordComposer.getTypedWord(), 1);
            inputTransaction.setDidAffectContents();
            inputTransaction.setRequiresUpdateSuggestions();
        }
    }

    /**
     * Handle a functional key event.
     * <p>
     * A functional event is a special key, like delete, shift, emoji, or the settings key.
     * Non-special keys are those that generate a single code point.
     * This includes all letters, digits, punctuation, separators, emoji. It excludes keys that
     * manage keyboard-related stuff like shift, language switch, settings, layout switch, or
     * any key that results in multiple code points like the ".com" key.
     *
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleFunctionalEvent(Event event, InputTransaction inputTransaction, LatinIME.UIHandler handler) {
        int keyCode = event.getKeyCode();
        SettingsValues sv = inputTransaction.getSettingsValues();
        if (sv.mIsLocked && KeyCode.isIsBlockedWhenLocked(keyCode)) {
            Log.w(TAG, "Blocked keycode while device was locked, this should not happen");
        }
        switch (keyCode) {
            case KeyCode.DELETE:
                handleBackspaceEvent(event, inputTransaction, false);
                // Backspace is a functional key, but it affects the contents of the editor.
                inputTransaction.setDidAffectContents();
                break;
            case KeyCode.DELETE_WORD:
                handleBackspaceEvent(event, inputTransaction, true);
                inputTransaction.setDidAffectContents();
                break;
            case KeyCode.SHIFT: {
                var keyboard = KeyboardSwitcher.getInstance().getKeyboard();
                if (keyboard != null) {
                    KeyboardElement element = keyboard.mId.getElement();
                    if (!element.isAlphabet() && element != KeyboardElement.DPAD) {
                        // recapitalization and follow-up code should only trigger for alphabet/d-pad shift, see #1256
                        break;
                    }
                }
                performRecapitalization(sv);
                inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
                inputTransaction.setRequiresUpdateSuggestions();
                if (mSpaceState == SpaceState.PHANTOM && sv.mShiftRemovesAutospace)
                    mSpaceState = SpaceState.NONE;
                break;
            }
            case KeyCode.CAPS_LOCK: {
                var keyboard = KeyboardSwitcher.getInstance().getKeyboard();
                if (keyboard == null || keyboard.mId.getElement().isAlphabet())
                    inputTransaction.setRequiresUpdateSuggestions();
                break;
            }
            case KeyCode.SETTINGS:
                mLatinIME.launchSettings();
                break;
            case KeyCode.ACTION_NEXT:
                performEditorAction(EditorInfo.IME_ACTION_NEXT);
                break;
            case KeyCode.ACTION_PREVIOUS:
                performEditorAction(EditorInfo.IME_ACTION_PREVIOUS);
                break;
            case KeyCode.LANGUAGE_SWITCH:
                handleLanguageSwitchKey();
                break;
            case KeyCode.CLIPBOARD:
                // Note: If clipboard history is enabled, switching to clipboard keyboard
                // is being handled in {@link KeyboardState#onEvent(Event,int)}.
                // If disabled, current clipboard content is committed.
                if (!sv.mClipboardHistoryEnabled) {
                    mLatinIME.getClipboardHistoryManager().vbPasted(); // vibeboard: the clip is pasted
                paste(mLatinIME.getCurrentInputEditorInfo().packageName);
                }
                break;
            case KeyCode.CLIPBOARD_PASTE:
                paste(mLatinIME.getCurrentInputEditorInfo().packageName);
                break;
            case KeyCode.SHIFT_ENTER:
                // todo: try using sendDownUpKeyEventWithMetaState() and remove the key code maybe
                final Event tmpEvent = Event.createSoftwareKeypressEvent(Constants.CODE_ENTER,
                        keyCode, 0, event.getX(), event.getY(), event.isKeyRepeat());
                handleNonSpecialCharacterEvent(tmpEvent, inputTransaction, handler);
                // Shift + Enter is treated as a functional key but it results in adding a new
                // line, so that does affect the contents of the editor.
                inputTransaction.setDidAffectContents();
                break;
            case KeyCode.MULTIPLE_CODE_POINTS:
                // added in the hangul branch, createEventChainFromSequence
                // this introduces issues like space being added behind cursor, or input deleting
                // a word, but the keepCursorPosition applyProcessedEvent seems to help here
                mWordComposer.applyProcessedEvent(event, true);
                break;
            case KeyCode.CLIPBOARD_SELECT_ALL:
                mConnection.selectAll();
                break;
            case KeyCode.CLIPBOARD_SELECT_WORD:
                mConnection.selectWord(sv.mSpacingAndPunctuations);
                break;
            case KeyCode.CLIPBOARD_COPY:
                mConnection.copyText(true);
                break;
            case KeyCode.CLIPBOARD_COPY_ALL:
                mConnection.copyText(false);
                break;
            case KeyCode.CLIPBOARD_CLEAR_HISTORY:
                mLatinIME.getClipboardHistoryManager().clearHistory();
                break;
            case KeyCode.CLIPBOARD_CUT:
                if (mConnection.hasSelection()) {
                    mConnection.copyText(true);
                    // fake delete keypress to remove the text
                    final Event backspaceEvent = Event.createSoftwareKeypressEvent(KeyCode.DELETE, 0,
                            event.getX(), event.getY(), event.isKeyRepeat());
                    handleBackspaceEvent(backspaceEvent, inputTransaction, false); // todo: this is unlearning the word (we should reconsider this anyway)
                    inputTransaction.setDidAffectContents();
                }
                break;
            case KeyCode.WORD_LEFT:
                sendDownUpKeyEventWithMetaState(
                    ScriptUtils.isScriptRtl(sv.mLocale.getScript()) ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.META_CTRL_ON | event.getMetaState());
                break;
            case KeyCode.WORD_RIGHT:
                sendDownUpKeyEventWithMetaState(
                    ScriptUtils.isScriptRtl(sv.mLocale.getScript()) ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.META_CTRL_ON | event.getMetaState());
                break;
            case KeyCode.MOVE_START_OF_PAGE:
                final int selectionEnd1 = mConnection.getExpectedSelectionEnd();
                final int selectionStart1 = mConnection.getExpectedSelectionStart();
                sendDownUpKeyEventWithMetaState(KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.META_CTRL_ON | event.getMetaState());
                if (mConnection.getExpectedSelectionStart() == selectionStart1 && mConnection.getExpectedSelectionEnd() == selectionEnd1) {
                    // unchanged -> try a different method (necessary for compose fields)
                    final int newEnd = (event.getMetaState() & KeyEvent.META_SHIFT_MASK) != 0 ? selectionEnd1 : 0;
                    mConnection.setSelection(0, newEnd);
                }
                break;
            case KeyCode.MOVE_END_OF_PAGE:
                final int selectionStart2 = mConnection.getExpectedSelectionStart();
                final int selectionEnd2 = mConnection.getExpectedSelectionEnd();
                sendDownUpKeyEventWithMetaState(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_CTRL_ON | event.getMetaState());
                if (mConnection.getExpectedSelectionStart() == selectionStart2 && mConnection.getExpectedSelectionEnd() == selectionEnd2) {
                    // unchanged, try fallback e.g. for compose fields that don't care about ctrl + end
                    // we just move to a very large index, and hope the field is prepared to deal with this
                    // getting the actual length of the text for setting the correct position can be tricky for some apps...
                    try {
                        final int newStart = (event.getMetaState() & KeyEvent.META_SHIFT_MASK) != 0 ? selectionStart2 : Integer.MAX_VALUE;
                        mConnection.setSelection(newStart, Integer.MAX_VALUE);
                    } catch (Exception e) {
                        // better catch potential errors and just do nothing in this case
                        Log.i(TAG, "error when trying to move cursor to last position: " + e);
                    }
                }
                break;
            case KeyCode.UNDO:
                if (GestureDataGatheringKt.useBackgroundGathering)
                    BackgroundGatheringCache.INSTANCE.onUndo(mWordComposer.isComposingWord() ? mWordComposer.getTypedWord() : mLastComposedWord.mCommittedWord);
                sendDownUpKeyEventWithMetaState(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON);
                break;
            case KeyCode.REDO:
                sendDownUpKeyEventWithMetaState(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON);
                break;
            case KeyCode.SPLIT_LAYOUT:
                KeyboardSwitcher.getInstance().toggleSplitKeyboardMode();
                break;
            case KeyCode.TIMESTAMP:
                mLatinIME.onTextInput(TimestampKt.getTimestamp(mLatinIME));
                break;
            case KeyCode.EMOJI_SEARCH:
                commitTyped(sv, LastComposedWord.NOT_A_SEPARATOR);
                mLatinIME.launchEmojiSearch();
                break;
            case KeyCode.SEND_INTENT_ONE, KeyCode.SEND_INTENT_TWO, KeyCode.SEND_INTENT_THREE:
                IntentUtils.handleSendIntentKey(mLatinIME, event.getKeyCode());
            case KeyCode.IME_HIDE_UI:
                mLatinIME.requestHideSelf(0);
                break;
            case KeyCode.INLINE_EMOJI_SEARCH_DONE:
                setInlineEmojiSearchAction(false);
                inputTransaction.setRequiresUpdateSuggestions();
                break;
            case KeyCode.SYSTEM_INPUT_METHOD_PICKER:
                mLatinIME.showInputPickerDialog();
                break;
            case KeyCode.VOICE_INPUT:
                // switching to shortcut IME, shift state, keyboard,... is handled by LatinIME,
                // {@link KeyboardSwitcher#onEvent(Event)}, or {@link #onPressKey(int,int,boolean)} and {@link #onReleaseKey(int,boolean)}.
                // We need to switch to the shortcut IME. This is handled by LatinIME since the
                // input logic has no business with IME switching.
            case KeyCode.EMOJI, KeyCode.TOGGLE_ONE_HANDED_MODE, KeyCode.SWITCH_ONE_HANDED_MODE, KeyCode.TOGGLE_FLOATING_WINDOW,
                 KeyCode.KEY_REPEAT: // can be configured on main layout using !code/-11000, and we shouldn't crash on this in debug mode
                break;
            default:
                if (KeyCode.INSTANCE.isModifier(keyCode))
                    return; // continuation of previous switch case above, but modifiers are held in a separate place
                final int keyEventCode = keyCode > 0
                    ? keyCode
                    : event.getCodePoint() >= 0
                        ? KeyCode.codePointToKeyEventCode(event.getCodePoint())
                        : KeyCode.keyCodeToKeyEventCode(keyCode);
                if (keyEventCode != KeyEvent.KEYCODE_UNKNOWN) {
                    sendDownUpKeyEventWithMetaState(keyEventCode, event.getMetaState());
                    return;
                }
                if (event.getMetaState() != 0 && event.getCodePoint() >= 32) {
                    // Try handling it as normal key event, this essentially just ignore the meta state.
                    // The conversion is good, as this way we are able to use e.g. ctrl + V. But if we don't have a codePointToKeyEventCode
                    // for that key, we will just input the normal key now, e.g. ctrl + @ will (probably) do nothing, but ctrl + _ will input _
                    // Maybe we should just return instead?
                    handleNonFunctionalEvent(event, inputTransaction, handler);
                    return;
                }
                // unknown event
                Log.e(TAG, "unknown event, key code: "+keyCode+", codepoint "+event.getCodePoint()+", meta: "+event.getMetaState());
                if (DebugFlags.DEBUG_ENABLED)
                    throw new RuntimeException("Unknown event");
        }
    }

    /**
     * Handle an event that is not a functional event.
     * <p>
     * These events are generally events that cause input, but in some cases they may do other
     * things like trigger an editor action.
     *
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleNonFunctionalEvent(final Event event, final InputTransaction inputTransaction, final LatinIME.UIHandler handler) {
        inputTransaction.setDidAffectContents();
        if (event.getCodePoint() == Constants.CODE_ENTER) {
            // vibeboard: a line does not end in the automatic space
            if (mVbAutoSpaceActive && !mWordComposer.isComposingWord() && mConnection.getCodePointBeforeCursor() == Constants.CODE_SPACE)
                mConnection.deleteTextBeforeCursor(1);
            final EditorInfo editorInfo = getCurrentInputEditorInfo();
            final int imeOptionsActionId = InputTypeUtils.getImeOptionsActionIdFromEditorInfo(editorInfo);
            if (InputTypeUtils.IME_ACTION_CUSTOM_LABEL == imeOptionsActionId) {
                // Either we have an actionLabel and we should performEditorAction with
                // actionId regardless of its value.
                performEditorAction(editorInfo.actionId);
            } else if (EditorInfo.IME_ACTION_NONE != imeOptionsActionId) {
                // We didn't have an actionLabel, but we had another action to execute.
                // EditorInfo.IME_ACTION_NONE explicitly means no action. In contrast,
                // EditorInfo.IME_ACTION_UNSPECIFIED is the default value for an action, so it
                // means there should be an action and the app didn't bother to set a specific
                // code for it - presumably it only handles one. It does not have to be treated
                // in any specific way: anything that is not IME_ACTION_NONE should be sent to
                // performEditorAction.
                performEditorAction(imeOptionsActionId);
            } else {
                // No action label, and the action from imeOptions is NONE: this is a regular
                // enter key that should input a carriage return.
                handleNonSpecialCharacterEvent(event, inputTransaction, handler);
            }
        } else {
            handleNonSpecialCharacterEvent(event, inputTransaction, handler);
        }
    }

    /**
     * Handle inputting a code point to the editor.
     * <p>
     * Non-special keys are those that generate a single code point.
     * This includes all letters, digits, punctuation, separators, emoji. It excludes keys that
     * manage keyboard-related stuff like shift, language switch, settings, layout switch, or
     * any key that results in multiple code points like the ".com" key.
     *
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleNonSpecialCharacterEvent(final Event event,
            final InputTransaction inputTransaction,
            final LatinIME.UIHandler handler) {
        final int codePoint = event.getCodePoint();
        // vibeboard: vb_absorb_space_after_pick (on by default since generation 1): the first space typed right after the automatic space of a tapped suggestion or of a
        // mark (the immediate space after . , ; : ! ?; a person who types ". " gets one space, not two) (nothing in between, the cursor
        // not moved: mVbAutoSpaceKind is PICK or MARK only then) is swallowed. The space before the cursor stays, so the state stays WEAK (a mark typed next still
        // replaces it); nothing is counted as a double space, so no ". " comes of it.
        if (Constants.CODE_SPACE == codePoint && mVbAutoSpaceActive && (mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.PICK || mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.MARK)
                && !mWordComposer.isComposingWord() && inputTransaction.getSettingsValues().mVbTyping.getAbsorbSpaceAfterPick()) {
            cancelDoubleSpacePeriodCountdown();
            mSpaceState = SpaceState.WEAK;
            VbCollect.countOnly(mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.MARK ? "mark.space_absorbed" : "pick.space_absorbed");
            return;
        }
        mSpaceState = SpaceState.NONE;
        final SettingsValues sv = inputTransaction.getSettingsValues();

        // wrap / unwrap selected text in codepoint pairs
        if (!mWordComposer.isComposingWord() && mConnection.hasSelection()) { // we should never be composing when something is selected
            final int pairedCodepoint = sv.mSpacingAndPunctuations.getSecondInSymbolPair(codePoint);
            if (pairedCodepoint != Constants.NOT_A_CODE) {
                wrapSelection(codePoint, pairedCodepoint);
                inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
                return;
            }
        }

        // don't treat separators as for handling URLs and similar
        //  otherwise it would work too, but whenever a separator is entered, the word is not selected
        //  until the next character is entered, and the word is added to history
        //  -> the changing selection would be confusing, and adding partial URLs to history is probably bad
        if (Character.getType(codePoint) == Character.OTHER_SYMBOL
                || (Character.getType(codePoint) == Character.UNASSIGNED && StringUtils.mightBeEmoji(codePoint)) // outdated java doesn't detect some emojis
                || (sv.isWordSeparator(codePoint)
                    && (Character.isWhitespace(codePoint) // whitespace is always a separator
                        || !textBeforeCursorMayBeUrlOrSimilar(sv, false, codePoint) // if text before is not URL or similar, it's a separator
                        || (codePoint == '/' && mWordComposer.lastChar() == '/') // break composing at 2 consecutive slashes
                    )
                )
        ) {
            handleSeparatorEvent(event, inputTransaction, handler);
            addToHistoryIfEmoji(StringUtils.newSingleCodePointString(codePoint), sv);
        } else {
            if (SpaceState.PHANTOM == inputTransaction.getSpaceState()) {
                if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
                    // If we are in the middle of a recorrection, we need to commit the recorrection
                    // first so that we can insert the character at the current cursor position.
                    // We also need to unlearn the original word that is now being corrected.
                    unlearnWord(mWordComposer.getTypedWord(), sv, DictionaryFacilitator.UnlearnEvent.BACKSPACE);
                    resetEntireInputState(mConnection.getExpectedSelectionStart(),
                            mConnection.getExpectedSelectionEnd(), true /* clearSuggestionStrip */);
                } else {
                    commitTyped(sv, LastComposedWord.NOT_A_SEPARATOR);
                }
            }
            handleNonSeparatorEvent(event, sv, inputTransaction);
        }
    }

    /**
     * Handle a non-separator.
     * @param event The event to handle.
     * @param settingsValues The current settings values.
     * @param inputTransaction The transaction in progress.
     */
    private void handleNonSeparatorEvent(final Event event, final SettingsValues settingsValues,
            final InputTransaction inputTransaction) {
        final int codePoint = event.getCodePoint();
        // TODO: refactor this method to stop flipping isComposingWord around all the time, and
        // make it shorter (possibly cut into several pieces). Also factor
        // handleNonSpecialCharacterEvent which has the same name as other handle* methods but is
        // not the same.
        boolean isComposingWord = mWordComposer.isComposingWord();
        mWordComposer.unsetBatchMode(); // relevant in case we continue a batch word with normal typing

        // if we continue directly after a sometimesWordConnector, restart suggestions for the whole word
        // (only with URL detection and suggestions enabled)
        if (settingsValues.mUrlDetectionEnabled && settingsValues.needsToLookupSuggestions()
                && !isComposingWord && SpaceState.NONE == inputTransaction.getSpaceState()
                && settingsValues.mSpacingAndPunctuations.isSometimesWordConnector(mConnection.getCodePointBeforeCursor())
                // but not if there are two consecutive sometimesWordConnectors (e.g. "...bla")
                && !settingsValues.mSpacingAndPunctuations.isSometimesWordConnector(mConnection.getCharBeforeBeforeCursor())
                // and not if there is no letter before the separator
                && mConnection.hasLetterBeforeLastSpaceBeforeCursor()
        ) {
            // todo: this needs to be improved
            CharSequence text = mConnection.textBeforeCursorUntilLastWhitespaceOrDoubleSlash();
            isComposingWord = true;
            restartSuggestions(new TextAtCursor(text, "").getAsWord());
        }
        // TODO: remove isWordConnector() and use isUsuallyFollowedBySpace() instead.
        // See onStartBatchInput() to see how to do it.
        if (SpaceState.PHANTOM == inputTransaction.getSpaceState()
                && !settingsValues.isWordConnector(codePoint)
                && !settingsValues.isUsuallyFollowedBySpace(codePoint) // only relevant in rare cases
        ) {
            if (isComposingWord) {
                // Sanity check
                throw new RuntimeException("Should not be composing here");
            }
            final boolean vbAfterPeriod = mConnection.getCodePointBeforeCursor() == Constants.CODE_PERIOD; // vibeboard
            final int vbCursorBefore = mConnection.getExpectedSelectionEnd(); // vibeboard
            insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
            // vibeboard: remember where the word starts that follows the automatic space after a period
            mVbAutoSpaceWordStart = settingsValues.mVbTyping.getAutospaceKeepDomains() && vbAfterPeriod && mConnection.getExpectedSelectionEnd() > vbCursorBefore
                    ? mConnection.getExpectedSelectionEnd() : -1;
            mVbPeriodSpaceWordStart = vbAfterPeriod && mConnection.getExpectedSelectionEnd() > vbCursorBefore ? mConnection.getExpectedSelectionEnd() : -1;
        }

        if (mWordComposer.isCursorInFrontOfComposingWord()) {
            // we add something in front of the composing word, this is likely for adding something
            // and not for a correction
            // keep composing and don't unlearn word in this case
            resetEntireInputState(mConnection.getExpectedSelectionStart(), mConnection.getExpectedSelectionEnd(), false);
            isComposingWord = false;
        } else if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
            // If we are in the middle of a recorrection, we need to commit the recorrection
            // first so that we can insert the character at the current cursor position.
            // We also need to unlearn the original word that is now being corrected.
            unlearnWord(mWordComposer.getTypedWord(), inputTransaction.getSettingsValues(), DictionaryFacilitator.UnlearnEvent.BACKSPACE);
            resetEntireInputState(mConnection.getExpectedSelectionStart(), mConnection.getExpectedSelectionEnd(), true);
            isComposingWord = false;
        }
        // We want to find out whether to start composing a new word with this character. If so,
        // we need to reset the composing state and switch isComposingWord. The order of the
        // tests is important for good performance.
        // We only start composing if we're not already composing.
        if (!isComposingWord
        // We only start composing if this is a word code point. Essentially that means it's a
        // a letter or a word connector.
                && settingsValues.isWordCodePoint(codePoint)
        // We never go into composing state if suggestions are not requested.
                && settingsValues.needsToLookupSuggestions() &&
        // In languages with spaces, we only start composing a word when we are not already
        // in the middle or at the end of a word. In languages without spaces, the above conditions are sufficient.
        // NOTE: If the InputConnection is slow, we skip the text-after-cursor check since it
        // can incur a very expensive getTextAfterCursor() lookup, potentially making the
        // keyboard UI slow and non-responsive.
        // TODO: Cache the text after the cursor so we don't need to go to the InputConnection
        // each time. We are already doing this for getTextBeforeCursor().
                (!settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpaces
                        || !mConnection.isCursorTouchingWord(settingsValues.mSpacingAndPunctuations,
                                !mConnection.hasSlowInputConnection() /* checkTextAfter */)
                        || isCursorAtStartOrAfterSeparator(settingsValues))) {
            // Reset entirely the composing state anyway, then start composing a new word unless
            // the character is a word connector. The idea here is, word connectors are not
            // separators and they should be treated as normal characters, except in the first
            // position where they should not start composing a word.
            isComposingWord = !settingsValues.mSpacingAndPunctuations.isWordConnector(codePoint);
            // Here we don't need to reset the last composed word. It will be reset
            // when we commit this one, if we ever do; if on the other hand we backspace
            // it entirely and resume suggestions on the previous word, we'd like to still
            // have touch coordinates for it.
            resetComposingState(false /* alsoResetLastComposedWord */);
        }

        enterInlineEmojiSearchIfNeeded(codePoint, settingsValues);

        if (isComposingWord) {
            // vibeboard: a corrected word re-opened over its Space and continued at its end continues from the string that was typed (dev.vibeboard.shadow.StrayJoin)
            if (dev.vibeboard.shadow.StrayJoin.active() && mWordComposer.isResumedFromMemory()) {
                final String vbTyped = mVbWordMemory.continueTyped(mWordComposer);
                if (vbTyped != null) {
                    mConnection.setComposingText(vbTyped, 1);
                    VbCollect.resumedAsTyped(vbTyped);
                }
            }
            vbCheckComposerConsistent(); // vibeboard
            mWordComposer.applyProcessedEvent(event);
            VbCollect.letterTyped(codePoint); // vibeboard
            // If it's the first letter, make note of auto-caps state
            if (mWordComposer.isSingleLetter()) {
                mWordComposer.setCapitalizedModeAtStartComposingTime(inputTransaction.getShiftState());
                { final CharSequence vbBefore = mConnection.getTextBeforeCursor(dev.vibeboard.typing.Handles.WINDOW, 0); // vibeboard: a word right after "@" is a handle
                  final char vbKind = dev.vibeboard.typing.Handles.kindOf(vbBefore, mWordComposer.getTypedWord()); // vibeboard: "@" or "#" before the word
                  mWordComposer.setVbHandle(dev.vibeboard.typing.Handles.isProtected(vbKind));
                  mWordComposer.setVbHandleKind(vbKind);
                  mWordComposer.setVbHandlePrefix(vbKind == dev.vibeboard.typing.Handles.NONE ? null : dev.vibeboard.typing.Handles.namePrefix(vbBefore, vbKind));
                  mWordComposer.setVbTokenBefore(dev.vibeboard.typing.Handles.tokenBefore(vbBefore));
                  dev.vibeboard.personal.VbPersonal.currentKind = vbKind; }
            }
            setComposingTextInternal(getTextWithUnderline(mWordComposer.getTypedWord()), 1);
        } else {
            final boolean swapWeakSpace = tryStripSpaceAndReturnWhetherShouldSwapInstead(event, inputTransaction);

            if (swapWeakSpace && trySwapSwapperAndSpace(event, inputTransaction)) {
                mSpaceState = SpaceState.WEAK;
            } else if ((settingsValues.mInputAttributes.mInputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT
                    && codePoint >= '0' && codePoint <= '9') {
                // weird issue when committing text: https://github.com/HeliBorg/HeliBoard/issues/585
                // but at the same time we don't always want to do it for numbers because it might interfere with url detection
                // todo: consider always using sendDownUpKeyEvent for non-text-inputType
                sendDownUpKeyEvent(codePoint - '0' + KeyEvent.KEYCODE_0);
            } else {
                mConnection.commitCodePoint(codePoint);
            }
        }
        inputTransaction.setRequiresUpdateSuggestions();
    }

    private boolean isCursorAtStartOrAfterSeparator(SettingsValues settingsValues) {
        var codePointBeforeCursor = mConnection.getCodePointBeforeCursor();
        return codePointBeforeCursor == Constants.NOT_A_CODE
                || settingsValues.mSpacingAndPunctuations.isWordSeparator(codePointBeforeCursor);
    }

    /**
     * Handle input of a separator code point.
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleSeparatorEvent(final Event event, final InputTransaction inputTransaction,
            final LatinIME.UIHandler handler) {
        final int codePoint = event.getCodePoint();
        final SettingsValues settingsValues = inputTransaction.getSettingsValues();
        final boolean wasComposingWord = mWordComposer.isComposingWord();
        final String vbTypedWord = mWordComposer.getTypedWord(); // vibeboard
        // vibeboard: a Space or Enter after a web address typed in an ordinary field keeps the address (scheme, host and path only; the Keep gate and the skeptical rule are the store's)
        if (Character.isWhitespace(codePoint) && !vbUriOrEmailField(settingsValues) && !settingsValues.mIncognitoModeEnabled) {
            final String vbForm = mConnection.addressFormBeforeCursor();
            if (vbForm != null) dev.vibeboard.personal.VbPersonal.onAddress(settingsValues, vbForm, false);
        }
        // vibeboard: a number (digits only) is no word: no automatic space after a mark that follows it (3.14, 10.30)
        final boolean vbDigitsOnly = !vbTypedWord.isEmpty() && vbTypedWord.codePoints().allMatch(Character::isDigit);
        // We avoid sending spaces in languages without spaces if we were composing.
        final boolean shouldAvoidSendingCode = Constants.CODE_SPACE == codePoint
                && !settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpaces
                && wasComposingWord;

        if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
            // If we are in the middle of a recorrection, we need to commit the recorrection
            // first so that we can insert the separator at the current cursor position.
            // We also need to unlearn the original word that is now being corrected.
            unlearnWord(mWordComposer.getTypedWord(), inputTransaction.getSettingsValues(), DictionaryFacilitator.UnlearnEvent.BACKSPACE);
            resetEntireInputState(mConnection.getExpectedSelectionStart(),
                    mConnection.getExpectedSelectionEnd(), true /* clearSuggestionStrip */);
        }
        // vibeboard: "Correct the word when Enter is pressed" off: Enter (a line break; Shift+Enter too) commits the word exactly as typed, whatever else would act on it
        final boolean vbEnterAsTyped = Constants.CODE_ENTER == codePoint && !settingsValues.mVbTyping.getCorrectOnEnter();
        // isComposingWord() may have changed since we stored wasComposing
        if (mWordComposer.isComposingWord()) {
            // vibeboard: automatic I and text replacements are committed even where the normal autocorrection is off
            if (!vbEnterAsTyped && (vbAutoCorrectEnabled(settingsValues) || settingsValues.mVbTyping.mayForceCorrectionFor(mWordComposer.getTypedWord())) && ! isInlineEmojiSearchAction()) {
                final String separator = shouldAvoidSendingCode ? LastComposedWord.NOT_A_SEPARATOR
                        : StringUtils.newSingleCodePointString(codePoint);
                commitCurrentAutoCorrection(settingsValues, separator, handler);
                inputTransaction.setDidAutoCorrect();
            } else {
                commitTyped(settingsValues, StringUtils.newSingleCodePointString(codePoint));
            }
        }

        // vibeboard: right after the automatic space of a suggestion pick, a mark replaces that space, and a typed space
        // is a real second space. A space the user typed is never removed.
        boolean vbSwappedPickSpace = false;
        boolean vbImmediateSpace = false;
        if (mVbAutoSpaceActive && !wasComposingWord && !event.isSuggestionStripPress()
                && mConnection.getCodePointBeforeCursor() == Constants.CODE_SPACE) {
            if (dev.vibeboard.typing.AutoSpace.Companion.isSwapMark(codePoint)
                    || (codePoint == Constants.CODE_DOUBLE_QUOTE && vbQuoteCloses())) {
                mConnection.deleteTextBeforeCursor(1);
                vbSwappedPickSpace = true;
            }
        }

        // vibeboard: a mark typed after a word and exactly one space goes against the word, whoever typed the space ("word " + "," gives
        // "word, "). Exactly two spaces become one with the mark behind it ("word  " + "." gives "word ."), that mark follows no word and
        // gets no automatic space. Three or more spaces are left alone.
        if (!vbSwappedPickSpace && settingsValues.mVbTyping.getPunctEatsTypedSpace() && !event.isSuggestionStripPress()
                && settingsValues.shouldInsertSpacesAutomatically() && settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpaces
                && !isInlineEmojiSearchAction() && vbIsPullingMark(codePoint)) {
            final int spacesBeforeMark = vbSpacesBeforeMark();
            if (spacesBeforeMark > 0) {
                mConnection.deleteTextBeforeCursor(1);
                vbSwappedPickSpace = spacesBeforeMark == 1; // after a word the immediate space rule applies as usual
            }
        }
        final boolean vbBarePeriod = dev.vibeboard.typing.AutospaceExceptions.INSTANCE.spaceAfterBarePeriod( // vibeboard
                settingsValues.mVbTyping.getAutospaceSkipSingleLetter(), wasComposingWord, vbSwappedPickSpace, codePoint);
        final boolean swapWeakSpace = tryStripSpaceAndReturnWhetherShouldSwapInstead(event, inputTransaction);

        final boolean isInsideDoubleQuoteOrAfterDigit = Constants.CODE_DOUBLE_QUOTE == codePoint
                && mConnection.isInsideDoubleQuoteOrAfterDigit();

        final boolean needsPrecedingSpace;
        if (SpaceState.PHANTOM != inputTransaction.getSpaceState()) {
            needsPrecedingSpace = false;
        } else if (Constants.CODE_DOUBLE_QUOTE == codePoint) {
            // Double quotes behave like they are usually preceded by space iff we are
            // not inside a double quote or after a digit.
            needsPrecedingSpace = !isInsideDoubleQuoteOrAfterDigit;
        } else if (settingsValues.mSpacingAndPunctuations.isClusteringSymbol(codePoint)
                && settingsValues.mSpacingAndPunctuations.isClusteringSymbol(
                        mConnection.getCodePointBeforeCursor())) {
            needsPrecedingSpace = false;
        } else {
            needsPrecedingSpace = settingsValues.isUsuallyPrecededBySpace(codePoint) || StringUtilsKt.isEmoji(codePoint);
        }

        if (needsPrecedingSpace) {
            insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
        }

        if (Constants.CODE_SPACE == codePoint && !wasComposingWord && vbTryLetterEnd(event, settingsValues)) {
            // vibeboard: the first Space tap was the word's last letter (dev.vibeboard.shadow.StrayJoin); this Space is the word's one Space
            mSpaceState = SpaceState.WEAK;
            inputTransaction.setRequiresUpdateSuggestions();
        } else if (tryPerformDoubleSpacePeriod(event, inputTransaction)) {
            mSpaceState = SpaceState.DOUBLE;
            inputTransaction.setRequiresUpdateSuggestions();
            StatsUtils.onDoubleSpacePeriod();
        } else if (swapWeakSpace && trySwapSwapperAndSpace(event, inputTransaction)) {
            mSpaceState = SpaceState.SWAP_PUNCTUATION;
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            inputTransaction.setRequiresUpdateSuggestions(); // vibeboard: the word picked, then a mark that took the space: predictions for what follows the mark
        } else if (Constants.CODE_SPACE == codePoint) {
            if (!(mSuggestedWords instanceof PunctuationSuggestions)) {
                mSpaceState = SpaceState.WEAK;
            }

            startDoubleSpacePeriodCountdown(inputTransaction);
            if (wasComposingWord || mSuggestedWords.isEmpty()) {
                inputTransaction.setRequiresUpdateSuggestions();
            }

            if (!shouldAvoidSendingCode) {
                mConnection.commitCodePoint(codePoint);
            }
        } else {
            if (SpaceState.PHANTOM == inputTransaction.getSpaceState()
                    && !mVbNumberSymbol && (settingsValues.isUsuallyFollowedBySpace(codePoint) || isInsideDoubleQuoteOrAfterDigit)) {
                // If we are in phantom space state, and the user presses a separator, we want to
                // stay in phantom space state so that the next keypress has a chance to add the
                // space. For example, if I type "Good dat", pick "day" from the suggestion strip
                // then insert a comma and go on to typing the next word, I want the space to be
                // inserted automatically before the next word, the same way it is when I don't
                // input the comma. Also when closing a quote the phantom state should be preserved.
                // The case is a little different if the separator is a space stripper. Such a
                // separator does not normally need a space on the right (that's the difference
                // between swappers and strippers), so we should not stay in phantom space state if
                // the separator is a stripper. Hence the additional test above.
                mSpaceState = SpaceState.PHANTOM;
            } else {
                // mSpaceState is still SpaceState.NONE, but some characters should typically
                // be followed by space. Set phantom space state for such characters if the user
                // enabled the setting and was not composing a word. The latter avoids setting
                // phantom space state when typing decimal numbers, with the drawback of not
                // setting phantom space state after ending a sentence with a non-word.
                // A double quote behaves like it's usually followed by space if we're inside
                // a double quote.
                if (((wasComposingWord && !vbDigitsOnly) || vbSwappedPickSpace || vbBarePeriod) // vibeboard: vbSwappedPickSpace, vbDigitsOnly, vbBarePeriod
                        && !(settingsValues.mVbTyping.getAutospaceSkipSingleLetter() && dev.vibeboard.typing.AutospaceExceptions.INSTANCE.noSpaceAfter(vbTypedWord, codePoint))
                        && settingsValues.mAutospaceAfterPunctuation
                        && !mVbNumberSymbol && (settingsValues.isUsuallyFollowedBySpace(codePoint) || isInsideDoubleQuoteOrAfterDigit)) {
                    mSpaceState = SpaceState.PHANTOM;
                }
            }

            enterInlineEmojiSearchIfNeeded(codePoint, settingsValues);

            final boolean vbClosingQuote = codePoint == Constants.CODE_DOUBLE_QUOTE && vbQuoteCloses(); // vibeboard: read before the quote is in the text
            mConnection.commitCodePoint(codePoint);
            // vibeboard: the space after . , ; : ! ? and closing brackets and quotes that follow a word is inserted at once, see the end of this method
            vbImmediateSpace = !mVbNumberSymbol && ((wasComposingWord && !vbDigitsOnly) || vbSwappedPickSpace || vbBarePeriod) && settingsValues.mVbTyping.getAutospaceImmediate()
                    && settingsValues.mAutospaceAfterPunctuation && (dev.vibeboard.typing.AutoSpace.Companion.isSwapMark(codePoint) || vbClosingQuote) // . , ; : ! ? and closing ) ] } and quotes
                    && !(settingsValues.mVbTyping.getAutospaceSkipSingleLetter() && dev.vibeboard.typing.AutospaceExceptions.INSTANCE.noSpaceAfter(vbTypedWord, codePoint))
                    && !isInlineEmojiSearchAction();

            if (isInlineEmojiSearchAction()) {
                inputTransaction.setRequiresUpdateSuggestions();
            } else {
                // Set punctuation right away. onUpdateSelection will fire but tests whether it is
                // already displayed or not, so it's okay.
                mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
                vbShowSignWords(settingsValues); // vibeboard: right after a sign that starts a token the learned words of that sign replace the punctuation
            }
        }

        if (!vbEnterAsTyped) { // vibeboard
            vbRejoinDomain(wasComposingWord, vbTypedWord, codePoint);
            vbFixAutoI(wasComposingWord, vbTypedWord, codePoint);
        }
        if (vbImmediateSpace && vbInsertAutoSpace(settingsValues, VB_SPACE_MARK, vbSwappedPickSpace) == VB_SPACE_ADDED) {
            if (codePoint == Constants.CODE_PERIOD) {
                mVbPeriodSpaceWordStart = mConnection.getExpectedSelectionEnd();
                if (settingsValues.mVbTyping.getAutospaceKeepDomains())
                    mVbAutoSpaceWordStart = mConnection.getExpectedSelectionEnd(); // vibeboard: where a domain ending would start
            }
            // vibeboard: the mark and its space are in: the strip shows the predictions for the word that follows (after a sentence end its starts, after a comma and the like
            // the continuation of the sentence); the neutral strip set for the mark would otherwise stay until a Space is typed, which nobody types after the automatic space
            inputTransaction.setRequiresUpdateSuggestions();
        }
        inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
    }

    /**
     * Handle a press on the backspace key.
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     */
    private void handleBackspaceEvent(Event event, InputTransaction inputTransaction, boolean deleteWord) {
        mSpaceState = SpaceState.NONE;
        mDeleteCount++;
        VbCollect.backspaceKey(event.isKeyRepeat()); // vibeboard: the scorecard counts what this Backspace does
        if (mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.SWIPE && mVbSwipeWord != null && vbUndoSwipe(inputTransaction)) return; // vibeboard
        SettingsValues sv = inputTransaction.getSettingsValues();

        // In many cases after backspace, we need to update the shift state. Normally we need
        // to do this right away to avoid the shift state being out of date in case the user types
        // backspace then some other character very fast. However, in the case of backspace key
        // repeat, this can lead to flashiness when the cursor flies over positions where the
        // shift state should be updated, so if this is a key repeat, we update after a small delay.
        // Then again, even in the case of a key repeat, if the cursor is at start of text, it
        // can't go any further back, so we can update right away even if it's a key repeat.
        final int shiftUpdateKind = event.isKeyRepeat() && mConnection.getExpectedSelectionStart() > 0
                ? InputTransaction.SHIFT_UPDATE_LATER
                : InputTransaction.SHIFT_UPDATE_NOW;
        inputTransaction.requireShiftUpdate(shiftUpdateKind);

        // vibeboard: from the first key repeat to the release only plain deletion calls are used
        if (!deleteWord && event.isKeyRepeat() && vbHeldBackspace(inputTransaction)) return;

        if (mWordComposer.isCursorFrontOrMiddleOfComposingWord()) {
            // If we are in the middle of a recorrection, we need to commit the recorrection
            // first so that we can remove the character at the current cursor position.
            // We also need to unlearn the original word that is now being corrected.
            unlearnWord(mWordComposer.getTypedWord(), sv, DictionaryFacilitator.UnlearnEvent.BACKSPACE);
            resetEntireInputState(mConnection.getExpectedSelectionStart(),
                    mConnection.getExpectedSelectionEnd(), true /* clearSuggestionStrip */);
            // When we exit this if-clause, mWordComposer.isComposingWord() will return false.
        }
        if (mWordComposer.isComposingWord()) {
            if (mWordComposer.isBatchMode()) {
                final String rejectedSuggestion = mWordComposer.getTypedWord();
                if (GestureDataGatheringKt.useBackgroundGathering)
                    BackgroundGatheringCache.INSTANCE.onRejectedSuggestion(rejectedSuggestion);
                mWordComposer.reset();
                VbCollect.composingCleared(); // vibeboard
                mWordComposer.setRejectedBatchModeSuggestion(rejectedSuggestion);
                if (!TextUtils.isEmpty(rejectedSuggestion)) {
                    unlearnWord(rejectedSuggestion, sv, DictionaryFacilitator.UnlearnEvent.REJECTION);
                }
                StatsUtils.onBackspaceWordDelete(rejectedSuggestion.length());
            } else {
                if (GestureDataGatheringKt.useBackgroundGathering)
                    BackgroundGatheringCache.INSTANCE.removeLast(mWordComposer.getTypedWord());
                if (deleteWord) {
                    int length = mWordComposer.size();
                    mWordComposer.reset();
                    VbCollect.composingDeleted(0); // vibeboard: the word goes with its text
                    StatsUtils.onBackspaceWordDelete(length);
                } else {
                    mWordComposer.applyProcessedEvent(event);
                    VbCollect.backspaceComposing(); // vibeboard
                    StatsUtils.onBackspacePressed(1);
                }
            }
            if (mWordComposer.isComposingWord()) {
                setComposingTextInternal(getTextWithUnderline(mWordComposer.getTypedWord()), 1);
            } else {
                mConnection.commitText("", 1);
            }
            updateInlineEmojiSearch();
            inputTransaction.setRequiresUpdateSuggestions();
            return;
        }
        if (mLastComposedWord.canRevertCommit() && sv.mBackspaceRevertsAutocorrect) {
            String lastComposedWord = mLastComposedWord.mTypedWord;
            revertCommit(inputTransaction);
            VbCollect.commitReverted(); // vibeboard
            StatsUtils.onRevertAutoCorrect();
            StatsUtils.onWordCommitUserTyped(lastComposedWord, mWordComposer.isBatchMode());
            // Restart suggestions when backspacing into a reverted word. This is required for
            // the final corrected word to be learned, as learning only occurs when suggestions
            // are active.
            restartSuggestionsAfterDelete(inputTransaction);
            return;
        }
        if (SpaceState.DOUBLE == inputTransaction.getSpaceState()) {
            cancelDoubleSpacePeriodCountdown();
            if (mConnection.revertDoubleSpacePeriod(sv.mSpacingAndPunctuations)) {
                // No need to reset mSpaceState, it has already be done (that's why we
                // receive it as a parameter)
                inputTransaction.setRequiresUpdateSuggestions();
                mWordComposer.setCapitalizedModeAtStartComposingTime(CapsMode.OFF);
                StatsUtils.onRevertDoubleSpacePeriod();
                return;
            }
        } else if (SpaceState.SWAP_PUNCTUATION == inputTransaction.getSpaceState()) {
            if (mConnection.revertSwapPunctuation()) {
                StatsUtils.onRevertSwapPunctuation();
                // Likewise
                return;
            }
        }

        // No cancelling of commit/double space/swap: we have a regular backspace.
        // We should backspace one char and restart suggestion if at the end of a word.
        if (mConnection.hasSelection()) {
            // If there is a selection, remove it.
            // We also need to unlearn the selected text.
            CharSequence selection = mConnection.getSelectedText(0);
            if (!TextUtils.isEmpty(selection)) {
                dev.vibeboard.personal.VbPersonal.onFixed(selection.toString()); // vibeboard
                dev.vibeboard.swipe.SwipeTyping.reopened(selection); // vibeboard
                unlearnWord(selection.toString(), sv, DictionaryFacilitator.UnlearnEvent.BACKSPACE);
            }
            int numCharsDeleted = mConnection.getExpectedSelectionEnd() - mConnection.getExpectedSelectionStart();
            VbCollect.committedTextDeleted(vbLetterCount(selection)); // vibeboard
            mConnection.setSelection(mConnection.getExpectedSelectionEnd(), mConnection.getExpectedSelectionEnd());
            mConnection.deleteTextBeforeCursor(numCharsDeleted);
            StatsUtils.onBackspaceSelectedText(numCharsDeleted);
            restartSuggestionsAfterDelete(inputTransaction);
            return;
        }

        boolean hasUnlearnedWordBeingDeleted = false;
        // There is no selection, just delete one character.
        if (sv.mInputAttributes.isTypeNull()
                || Constants.NOT_A_CURSOR_POSITION == mConnection.getExpectedSelectionEnd()) {
            // There are three possible reasons to send a key event: either the field has
            // type TYPE_NULL, in which case the keyboard should send events, or we are
            // running in backward compatibility mode, or we don't know the cursor position.
            // Before Jelly bean, the keyboard would simulate a hardware keyboard event on
            // pressing enter or delete. This is bad for many reasons (there are race
            // conditions with commits) but some applications are relying on this behavior.
            // As for the case where we don't know the cursor position, it can happen
            // because of bugs in the framework. But the framework should know, so the next
            // best thing is to leave it to whatever it thinks is best.
            VbCollect.committedTextDeleted(); // vibeboard: unknown text
            sendDownUpKeyEvent(KeyEvent.KEYCODE_DEL);
            int totalDeletedLength = 1;
            if (mDeleteCount > Constants.DELETE_ACCELERATE_AT) {
                // If this is an accelerated (i.e., double) deletion, then we need to
                // consider unlearning here because we may have already reached
                // the previous word, and will lose it after next deletion.
                hasUnlearnedWordBeingDeleted |= unlearnWordBeingDeleted(sv);
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DEL);
                totalDeletedLength++;
            }
            StatsUtils.onBackspacePressed(totalDeletedLength);
        } else {
            int codePointBeforeCursor = mConnection.getCodePointBeforeCursor();
            if (codePointBeforeCursor == Constants.NOT_A_CODE) {
                // HACK for backward compatibility with broken apps that haven't realized
                // yet that hardware keyboards are not the only way of inputting text.
                // Nothing to delete before the cursor. We should not do anything, but many
                // broken apps expect something to happen in this case so that they can
                // catch it and have their broken interface react. If you need the keyboard
                // to do this, you're doing it wrong -- please fix your app.
                //  To make this more interesting, web browsers, and apps that are basically
                // browsers under the hood, in many cases don't understand "deleteSurroundingText".
                // So we try to send a backspace keypress instead.
                if ((sv.mInputAttributes.mInputType & InputType.TYPE_MASK_VARIATION)
                        == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)
                    sendDownUpKeyEvent(KeyEvent.KEYCODE_DEL);
                else mConnection.deleteTextBeforeCursor(1);
                return;
            }
            int lengthToDelete = deleteWord
                ? mConnection.getWordLengthBeforeCursor(sv.mSpacingAndPunctuations)
                : mConnection.getGraphemeLengthBeforeCursor();
            vbDeleting(lengthToDelete); // vibeboard
            mConnection.deleteTextBeforeCursor(lengthToDelete);
            int totalDeletedLength = lengthToDelete;
            if (mDeleteCount > Constants.DELETE_ACCELERATE_AT) {
                // If this is an accelerated (i.e., double) deletion, then we need to
                // consider unlearning here because we may have already reached
                // the previous word, and will lose it after next deletion.
                hasUnlearnedWordBeingDeleted |= unlearnWordBeingDeleted(sv);
                int codePointBeforeCursorToDeleteAgain = mConnection.getCodePointBeforeCursor();
                if (codePointBeforeCursorToDeleteAgain != Constants.NOT_A_CODE) {
                    int lengthToDeleteAgain = deleteWord
                        ? mConnection.getWordLengthBeforeCursor(sv.mSpacingAndPunctuations)
                        : mConnection.getGraphemeLengthBeforeCursor();
                    vbDeleting(lengthToDeleteAgain); // vibeboard
                    mConnection.deleteTextBeforeCursor(lengthToDeleteAgain);
                    totalDeletedLength += lengthToDeleteAgain;
                }
            }
            StatsUtils.onBackspacePressed(totalDeletedLength);
        }
        if (!hasUnlearnedWordBeingDeleted) {
            // Consider unlearning the word being deleted (if we have not done so already).
            unlearnWordBeingDeleted(inputTransaction.getSettingsValues());
        }
        restartSuggestionsAfterDelete(inputTransaction);
    }

    // vibeboard: one key repeat of a held Backspace. No composing region and no suggestions until the key is released, so an
    // editor that re-applies its own text and drops composing spans cannot get out of sync with us. Returns false if the stock
    // code has to handle it (selection, TYPE_NULL fields, cursor position unknown, nothing before the cursor).
    private boolean vbHeldBackspace(final InputTransaction inputTransaction) {
        final SettingsValues sv = inputTransaction.getSettingsValues();
        if (mConnection.hasSelection() || sv.mInputAttributes.isTypeNull()
                || Constants.NOT_A_CURSOR_POSITION == mConnection.getExpectedSelectionEnd()) {
            mLatinIME.vbDeletionFeedback(); // the stock code deletes the selection or sends a delete key event (the raw key repeat is silent)
            return false;
        }
        if (mConnection.getCodePointBeforeCursor() == Constants.NOT_A_CODE) return mVbHeldBackspace.getActive(); // start of the field: nothing more to delete
        boolean vbBatch = false; // vibeboard: leaving the composing text and the first deletion reach the editor as one batch, never as two calls with a gap
        if (!mVbHeldBackspace.getActive()) {
            mVbHeldBackspace.begin();
            mLatinIME.mHandler.cancelResumeSuggestions();
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
        }
        // vibeboard: a composing word, whatever its source, is finished before anything is deleted: the composer never holds text that is about to go.
        // Leaving it and the deletion reach the editor as one batch.
        if (mWordComposer.isComposingWord()) {
            VbCollect.composingDeleted(vbLetterCount(mWordComposer.getTypedWord()));
            mConnection.beginBatchEdit();
            vbBatch = true;
            mConnection.finishComposingText();
            resetComposingState(true);
            VbCollect.composingCleared();
        }
        mLatinIME.mHandler.cancelResumeSuggestions();
        final boolean wordMode = sv.mVbTyping.getHoldBackspaceWords();
        final CharSequence before = wordMode ? mConnection.getTextBeforeCursor(HELD_BACKSPACE_WINDOW, 0) : null;
        final int length = mVbHeldBackspace.next(inputTransaction.getTimestamp(), wordMode, before, mConnection.getGraphemeLengthBeforeCursor());
        if (length <= 0) { if (vbBatch) mConnection.endBatchEdit(); return true; } // paced: nothing to delete at this repeat
        if (before != null && before.length() < HELD_BACKSPACE_WINDOW) // vibeboard: the whole text before the cursor is known: remembered words that go are forgotten
            mVbWordMemory.dropDeleted(before.subSequence(0, before.length() - Math.min(length, before.length())));
        final boolean wordStep = before != null && length > 1 && vbHasLetter(before.subSequence(before.length() - length, before.length())); // vibeboard: a word, not just punctuation
        if (wordStep) unlearnWordBeingDeleted(sv);
        vbDeleting(length);
        mConnection.deleteTextBeforeCursor(length);
        int deleted = length;
        if (!wordMode && mDeleteCount > Constants.DELETE_ACCELERATE_AT
                && mConnection.getCodePointBeforeCursor() != Constants.NOT_A_CODE) {
            final int again = mConnection.getGraphemeLengthBeforeCursor();
            vbDeleting(again);
            mConnection.deleteTextBeforeCursor(again);
            deleted += again;
        }
        if (vbBatch) mConnection.endBatchEdit();
        mLatinIME.vbDeletionFeedback(); // vibeboard: the feedback of a key press for every step that deletes
        vbHeldFill(sv); // vibeboard: the strip is not left on the punctuation or empty while Backspace is held
        StatsUtils.onBackspacePressed(deleted);
        return true;
    }

    private static boolean vbHasLetter(final CharSequence text) { // vibeboard
        return vbLetterCount(text) > 0;
    }

    // vibeboard: safety net, checked before every letter goes into the composing text. A composing word cannot be longer than the text in front of
    // the cursor (so none exists in an empty field): if it is, the composer holds text that is not in the editor any more, and it is dropped
    // together with the word memory instead of being written again. Violations show in the editor trace (call "invariant").
    private void vbCheckComposerConsistent() {
        if (!mWordComposer.isComposingWord() || mWordComposer.isCursorFrontOrMiddleOfComposingWord()) return;
        final int cursor = mConnection.getExpectedSelectionStart();
        final int cached = mConnection.vbCachedLength(); // what we believe is in front of the cursor, not just its position
        if (mWordComposer.getTypedWord().length() <= cached) return;
        dev.vibeboard.typing.EditorTrace.callback("invariant", "composer=" + mWordComposer.getTypedWord().length() + " cursor=" + cursor + " cached=" + cached);
        mConnection.finishComposingText(); // whatever the editor marks as composing stays as it is, the next letter starts a new word
        resetComposingState(true);
        mVbWordMemory.clear();
    }

    // vibeboard: how many letters and digits the text has that is about to be deleted (the pending words of the statistics are measured by it)
    private static int vbLetterCount(@Nullable final CharSequence text) {
        if (text == null) return 0;
        int letters = 0;
        for (int i = 0; i < text.length(); ) {
            final int cp = Character.codePointAt(text, i);
            if (Character.isLetterOrDigit(cp)) letters++;
            i += Character.charCount(cp);
        }
        return letters;
    }

    // vibeboard: the [length] chars before the cursor are about to be deleted
    private void vbDeleting(final int length) {
        VbCollect.committedTextDeleted(vbLetterCount(mConnection.getTextBeforeCursor(length, 0)));
    }

    private static final int HELD_BACKSPACE_WINDOW = 120; // vibeboard: chars before the cursor that word steps look at

    /** vibeboard: Backspace was released (or something else happened): the word at the cursor is resumed once. */
    public void onBackspaceReleased(final SettingsValues settingsValues) {
        if (!mVbHeldBackspace.getActive()) return;
        mVbHeldBackspace.end();
        dev.vibeboard.typing.EditorTrace.tag("held-release"); // vibeboard
        mConnection.resetCachesUponCursorMoveAndReturnSuccess(mConnection.getExpectedSelectionStart(), mConnection.getExpectedSelectionEnd(), false);
        if (mConnection.getExpectedSelectionStart() <= 0) { // vibeboard: everything is deleted, nothing to resume
            mVbWordMemory.clear();
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            return;
        }
        if (settingsValues.needsToLookupSuggestions() && settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpacesOrWordIterator)
            restartSuggestionsOnWordTouchedByCursor(settingsValues);
        else mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
    }

    private void restartSuggestionsAfterDelete(InputTransaction inputTransaction) {
        if (mConnection.hasSlowInputConnection()) {
            dev.vibeboard.typing.EditorTrace.tag("no-resume:slow"); // vibeboard
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
        } else if (inputTransaction.getSettingsValues().needsToLookupSuggestions()
            && inputTransaction.getSettingsValues().mSpacingAndPunctuations.mCurrentLanguageHasSpacesOrWordIterator) {
            restartSuggestionsOnWordTouchedByCursor(inputTransaction.getSettingsValues());
        }
    }

    private String getWordAtCursor(SettingsValues settingsValues) {
        if (!mConnection.hasSelection()
                && settingsValues.needsToLookupSuggestions()
                && settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpacesOrWordIterator) {
            TextAtCursor text = mConnection.getTextAtCursor();
            if (text != null) {
                return text.getWordAtCursor(settingsValues.mSpacingAndPunctuations).getWord().toString();
            }
        }
        return "";
    }

    boolean unlearnWordBeingDeleted(SettingsValues settingsValues) {
        if (mConnection.hasSlowInputConnection()) {
            Log.w(TAG, "Skipping unlearning due to slow InputConnection.");
            return false;
        }
        // If we just started backspacing to delete a previous word (but have not
        // entered the composing state yet), unlearn the word.
        // TODO: Consider tracking whether or not this word was typed by the user.
        if (!mConnection.isCursorFollowedByWordCharacter(settingsValues.mSpacingAndPunctuations)) {
            String wordBeingDeleted = getWordAtCursor(settingsValues);
            if (!TextUtils.isEmpty(wordBeingDeleted)) {
                dev.vibeboard.personal.VbPersonal.onFixed(wordBeingDeleted); // vibeboard: a committed word changed by hand counts against it in the personal store
                dev.vibeboard.swipe.SwipeTyping.reopened(wordBeingDeleted); // vibeboard: so does a swiped one against its trace
                unlearnWord(wordBeingDeleted, settingsValues, DictionaryFacilitator.UnlearnEvent.BACKSPACE);
                return true;
            }
        }
        return false;
    }

    void unlearnWord(String word, SettingsValues settingsValues, DictionaryFacilitator.UnlearnEvent event) {
        NgramContext ngramContext = mConnection.getNgramContextFromNthPreviousWord(settingsValues.mSpacingAndPunctuations, 2);
        long timeStampInSeconds = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
        mDictionaryFacilitator.unlearnFromUserHistory(word, ngramContext, timeStampInSeconds, event);
        dev.vibeboard.personal.VbPersonal.onUnlearn(word); // vibeboard: a pending word of the personal store is not kept
    }

    /**
     * Handle a press on the language switch key (the "globe key")
     */
    private void handleLanguageSwitchKey() {
        mLatinIME.switchToNextSubtype();
    }

    /**
     * Swap a space with a space-swapping punctuation sign.
     * <p>
     * This method will check that there are two characters before the cursor and that the first
     * one is a space before it does the actual swapping.
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     * @return true if the swap has been performed, false if it was prevented by preliminary checks.
     */
    private boolean trySwapSwapperAndSpace(final Event event,
            final InputTransaction inputTransaction) {
        final int codePointBeforeCursor = mConnection.getCodePointBeforeCursor();
        if (Constants.CODE_SPACE != codePointBeforeCursor) {
            return false;
        }
        mConnection.deleteTextBeforeCursor(1);
        final String text = event.getTextToCommit() + " ";
        mConnection.commitText(text, 1);
        inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
        return true;
    }

    /*
     * Strip a trailing space if necessary and returns whether it's a swap weak space situation.
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     * @return whether we should swap the space instead of removing it.
     */
    private boolean tryStripSpaceAndReturnWhetherShouldSwapInstead(final Event event,
            final InputTransaction inputTransaction) {
        final int codePoint = event.getCodePoint();
        if (codePoint == INLINE_EMOJI_SEARCH_MARKER && mEmojiDictionaryFacilitator != null) {
            // Avoid interfering with inline emoji search
            return false;
        }

        final boolean isFromSuggestionStrip = event.isSuggestionStripPress();
        if (Constants.CODE_ENTER == codePoint &&
                SpaceState.SWAP_PUNCTUATION == inputTransaction.getSpaceState()) {
            mConnection.removeTrailingSpace();
            return false;
        }
        if ((SpaceState.WEAK == inputTransaction.getSpaceState()
                || SpaceState.SWAP_PUNCTUATION == inputTransaction.getSpaceState())
                && isFromSuggestionStrip) {
            if (inputTransaction.getSettingsValues().isUsuallyPrecededBySpace(codePoint)) {
                return false;
            }
            if (inputTransaction.getSettingsValues().isUsuallyFollowedBySpace(codePoint)) {
                return true;
            }
            mConnection.removeTrailingSpace();
        }
        return false;
    }

    public void startDoubleSpacePeriodCountdown(final InputTransaction inputTransaction) {
        mDoubleSpacePeriodCountdownStart = inputTransaction.getTimestamp();
    }

    public void cancelDoubleSpacePeriodCountdown() {
        mDoubleSpacePeriodCountdownStart = 0;
    }

    public boolean isDoubleSpacePeriodCountdownActive(final InputTransaction inputTransaction) {
        return inputTransaction.getTimestamp() - mDoubleSpacePeriodCountdownStart
                < inputTransaction.getSettingsValues().mDoubleSpacePeriodTimeout;
    }

    /**
     * Apply the double-space-to-period transformation if applicable.
     * <p>
     * The double-space-to-period transformation means that we replace two spaces with a
     * period-space sequence of characters. This typically happens when the user presses space
     * twice in a row quickly.
     * This method will check that the double-space-to-period is active in settings, that the
     * two spaces have been input close enough together, that the typed character is a space
     * and that the previous character allows for the transformation to take place. If all of
     * these conditions are fulfilled, this method applies the transformation and returns true.
     * Otherwise, it does nothing and returns false.
     *
     * @param event The event to handle.
     * @param inputTransaction The transaction in progress.
     * @return true if we applied the double-space-to-period transformation, false otherwise.
     */
    // vibeboard: stray spaces at a word's end (dev.vibeboard.shadow.StrayJoin, docs/engine-decoder.md "Stray spaces"): a Space right after the Space that ended
    // a word, before the double-space period acts. If the decoder reads the first Space tap as the word's last letter ("whe" + n on the bar), the word gets
    // that letter and keeps one Space; Backspace over it re-opens the word with the typed token in the strip.
    private boolean vbTryLetterEnd(final Event event, final SettingsValues settingsValues) {
        if (event.isSuggestionStripPress() || settingsValues.mIncognitoModeEnabled || !dev.vibeboard.shadow.StrayJoin.active()) return false;
        final CharSequence before = mConnection.getTextBeforeCursor(64, 0);
        final String word = dev.vibeboard.shadow.StrayJoin.atSecondSpace(before);
        if (word == null) return false;
        final String b = before.toString();
        final int n = dev.vibeboard.shadow.StrayJoin.lastPrefixLength();
        if (n <= 1 || b.length() < n) return false;
        final String typed = b.substring(b.length() - n, b.length() - 1);
        final int end = mConnection.getExpectedSelectionStart();
        mVbWordMemory.rememberCorrection(settingsValues, word, typed, b.substring(0, b.length() - n));
        mConnection.setComposingRegion(end - n, end);
        mConnection.commitText(word + " ", 1);
        mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD;
        VbCollect.committedTextDeleted(typed.length());
        return true;
    }

    private boolean tryPerformDoubleSpacePeriod(final Event event,
            final InputTransaction inputTransaction) {
        // Check the setting, the typed character and the countdown. If any of the conditions is
        // not fulfilled, return false.
        if (!inputTransaction.getSettingsValues().mUseDoubleSpacePeriod
                || Constants.CODE_SPACE != event.getCodePoint()
                || !isDoubleSpacePeriodCountdownActive(inputTransaction)
                || (mVbAutoSpaceActive && mVbAutoSpaceKind == dev.vibeboard.typing.AutoSpace.MARK)) { // vibeboard: never after the automatic space of a mark
            return false;
        }
        // We only do this when we see one space and an accepted code point before the cursor.
        // The code point may be a surrogate pair but the space may not, so we need 3 chars.
        final CharSequence lastTwo = mConnection.getTextBeforeCursor(3, 0);
        if (null == lastTwo) return false;
        final int length = lastTwo.length();
        if (length < 2) return false;
        if (lastTwo.charAt(length - 1) != Constants.CODE_SPACE) {
            return false;
        }
        // We know there is a space in pos -1, and we have at least two chars. If we have only two
        // chars, isSurrogatePairs can't return true as charAt(1) is a space, so this is fine.
        final int firstCodePoint = Character.isSurrogatePair(lastTwo.charAt(0), lastTwo.charAt(1))
                        ? Character.codePointAt(lastTwo, length - 3)
                        : lastTwo.charAt(length - 2);
        if (canBeFollowedByDoubleSpacePeriod(firstCodePoint)) {
            cancelDoubleSpacePeriodCountdown();
            mConnection.deleteTextBeforeCursor(1);
            final String textToInsert = inputTransaction.getSettingsValues().mSpacingAndPunctuations
                    .mSentenceSeparatorAndSpace;
            mConnection.commitText(textToInsert, 1);
            inputTransaction.requireShiftUpdate(InputTransaction.SHIFT_UPDATE_NOW);
            inputTransaction.setRequiresUpdateSuggestions();
            return true;
        }
        return false;
    }

    /**
     * Returns whether this code point can be followed by the double-space-to-period transformation.
     * <p>
     * See #maybeDoubleSpaceToPeriod for details.
     * Generally, most word characters can be followed by the double-space-to-period transformation,
     * while most punctuation can't. Some punctuation however does allow for this to take place
     * after them, like the closing parenthesis for example.
     *
     * @param codePoint the code point after which we may want to apply the transformation
     * @return whether it's fine to apply the transformation after this code point.
     */
    private static boolean canBeFollowedByDoubleSpacePeriod(final int codePoint) {
        // TODO: This should probably be language-dependant...
        return Character.isLetterOrDigit(codePoint)
                || codePoint == Constants.CODE_SINGLE_QUOTE
                || codePoint == Constants.CODE_DOUBLE_QUOTE
                || codePoint == Constants.CODE_CLOSING_PARENTHESIS
                || codePoint == Constants.CODE_CLOSING_SQUARE_BRACKET
                || codePoint == Constants.CODE_CLOSING_CURLY_BRACKET
                || codePoint == Constants.CODE_CLOSING_ANGLE_BRACKET
                || codePoint == Constants.CODE_PLUS
                || codePoint == Constants.CODE_PERCENT
                || Character.getType(codePoint) == Character.OTHER_SYMBOL;
    }

    /**
     * Performs a recapitalization event.
     * @param settingsValues The current settings values.
     */
    private void performRecapitalization(SettingsValues settingsValues) {
        if (!mConnection.hasSelection() || !mRecapitalizeStatus.isEnabled()) {
            return; // No selection or recapitalize is disabled for now
        }
        int selectionStart = mConnection.getExpectedSelectionStart();
        int selectionEnd = mConnection.getExpectedSelectionEnd();
        int numCharsSelected = selectionEnd - selectionStart;
        if (numCharsSelected > Constants.MAX_CHARACTERS_FOR_RECAPITALIZATION
                || numCharsSelected < -Constants.MAX_CHARACTERS_FOR_RECAPITALIZATION) {
            // We bail out if we have too many characters for performance reasons. We don't want
            // to suck possibly multiple-megabyte data.
            return;
        }
        // If we have a recapitalize in progress, use it; otherwise, start a new one.
        if (!mRecapitalizeStatus.isStarted()
                || !mRecapitalizeStatus.isSetAt(selectionStart, selectionEnd)) {
            CharSequence selectedText = mConnection.getSelectedText(0 /* flags, 0 for no styles */);
            if (TextUtils.isEmpty(selectedText)) return; // Race condition with the input connection
            mRecapitalizeStatus.start(selectedText.toString(), selectionStart, settingsValues.mLocale,
                    settingsValues.mSpacingAndPunctuations.mSortedWordSeparators);
        }
        mConnection.finishComposingText();
        mRecapitalizeStatus.rotate();
        mConnection.setSelection(selectionEnd, selectionEnd);
        mConnection.deleteTextBeforeCursor(numCharsSelected);
        TextPlacement replacement = mRecapitalizeStatus.textReplacement();
        mConnection.commitText(replacement.text, 0);
        mConnection.setSelection(replacement.startPosition, replacement.endPosition());
    }

    // vibeboard: Backspace reverting an autocorrection (Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, off by default in Vibeboard) restores the typed word too: learned at once, same gating
    private void vbRestoreLearning(final SettingsValues settingsValues, final String typedWord) {
        if (!settingsValues.mVbTyping.getLearnOnRestore() || settingsValues.mSuggestionsOverridden || TextUtils.isEmpty(typedWord)) return; // overridden field: nothing is learned
        mVbRestoring = true;
        try {
            performAdditionToUserHistoryDictionary(settingsValues, typedWord,
                    mConnection.getNgramContextFromNthPreviousWord(settingsValues.mSpacingAndPunctuations, 2));
        } finally { mVbRestoring = false; }
        dev.vibeboard.shadow.DecoderShadow.userWordLearned();
    }

    private void performAdditionToUserHistoryDictionary(final SettingsValues settingsValues,
            final String suggestion, @NonNull final NgramContext ngramContext) {
        // For addition to user history we want suggestions (even if just for autocorrect) or a gestured word.
        // That's to avoid unintended additions in some sensitive fields, or fields that
        // expect to receive non-words.
        if ((!settingsValues.needsToLookupSuggestions() && !mWordComposer.isBatchMode()) || TextUtils.isEmpty(suggestion))
            return;
        // vibeboard: a number is not a word, it is never learned
        if (suggestion.codePoints().allMatch(Character::isDigit)) return;
        boolean wasAutoCapitalized = mWordComposer.wasAutoCapitalized() && !mWordComposer.isMostlyCaps();
        String word = StringUtilsKt.stripTrailingSeparatorsAndConnectors(suggestion, settingsValues.mSpacingAndPunctuations);
        if (settingsValues.mIncognitoModeEnabled) {
            // don't add to history, but still adjust confidences
            // otherwise incognito input fields can be very annoying when the wrong language is active
            mDictionaryFacilitator.adjustConfidences(word, wasAutoCapitalized);
            return;
        }
        if (mConnection.hasSlowInputConnection()) {
            // Since we don't unlearn when the user backspaces on a slow InputConnection,
            // turn off learning to guard against adding typos that the user later deletes.
            Log.w(TAG, "Skipping learning due to slow InputConnection.");
            // but we still want to adjust confidences for multilingual typing
            mDictionaryFacilitator.adjustConfidences(word, wasAutoCapitalized);
            return;
        }
        final int timeStampInSeconds = (int)TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
        // vibeboard: a handle (a word typed right after "@") is never a word of HeliBoard's history or of the personal store; a username is kept as a handle when
        // it ends (not at the "_" or "." inside it), with what was typed of it before this word (dev.vibeboard.typing.Handles, VbPersonal.onHandle)
        if (mVbAddrPick) return; // vibeboard: a picked address is kept as an address (below), never as a word
        if (mWordComposer.isComposingWord() && mWordComposer.getVbHandleKind() != dev.vibeboard.typing.Handles.NONE) {
            final String vbPrefix = mWordComposer.getVbHandlePrefix();
            if (vbPrefix != null && dev.vibeboard.typing.Handles.endsToken(mVbCommitSeparator, mWordComposer.getVbHandleKind()))
                dev.vibeboard.personal.VbPersonal.onHandle(settingsValues, mWordComposer.getVbHandleKind(), vbPrefix + word, mVbRestoring);
            // vibeboard: the word after a handle, hashtag or TeX command is no word of the store or the history; after any other sign (/test) it is one as before
            if (mWordComposer.isVbHandle()) return;
        }
        // vibeboard: in an address or e-mail field (URI and e-mail input types) no word is learned, as the personal store has never learned there
        // (VbPersonal.usable). Nothing corrects a word in such a field (no autocorrection while it holds an address), so a word kept there is no
        // evidence that the user meant it: a typo typed into address and e-mail fields became known after two or three such fields and was then
        // protected as typed everywhere ("teh" stayed "Teh" at the start of a message). The confidences of the languages still follow the word.
        if (vbUriOrEmailField(settingsValues)) {
            mDictionaryFacilitator.adjustConfidences(word, wasAutoCapitalized);
            return;
        }
        // vibeboard: a word that follows the automatic space after a period (the "com" of "example.com", the "bar" of "foo.bar") starts no sentence: no start is read for it
        boolean vbJoined = mVbPeriodSpaceWordStart >= 0 && mConnection.getExpectedSelectionEnd() - word.length() == mVbPeriodSpaceWordStart;
        if (vbJoined) { final CharSequence vbT = mConnection.getTextBeforeCursor(word.length() + 2, 0); vbJoined = vbT != null && vbT.length() == word.length() + 2 && vbT.charAt(0) == '.' && vbT.charAt(1) == ' '; }
        mVbPeriodSpaceWordStart = -1;
        dev.vibeboard.personal.VbPersonal.onLearn(settingsValues, word, ngramContext, mVbRestoring, vbJoined ? null : n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard: the personal store, same gating (a restored word is known at once); the text tells the boundary before a sentence's first word
        if (mVbRestoring) // vibeboard: the same gating as above, but the word is valid at once (see DictionaryFacilitator.learnRestoredWord)
            mDictionaryFacilitator.learnRestoredWord(word, wasAutoCapitalized, ngramContext, timeStampInSeconds, settingsValues.mBlockPotentiallyOffensive);
        else
            mDictionaryFacilitator.addToUserHistory(word, wasAutoCapitalized, ngramContext,
                timeStampInSeconds, settingsValues.mBlockPotentiallyOffensive);
    }

    private void addToHistoryIfEmoji(final String text, final SettingsValues settingsValues) {
        if (mLastComposedWord == LastComposedWord.NOT_A_COMPOSED_WORD // we want a last composed word, also to avoid storing consecutive emojis
            || mWordComposer.isComposingWord() // emoji will be part of the word in this case, better do nothing
            || !settingsValues.mBigramPredictionEnabled // this is only for next word suggestions, so they need to be enabled
            || settingsValues.mIncognitoModeEnabled
            || !settingsValues.needsToLookupSuggestions()
            || !StringUtilsKt.isEmoji(text)
            || mConnection.hasSlowInputConnection()
        ) return;
        mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD; // avoid storing consecutive emojis

        // commit emoji to dictionary, so it ends up in history and can be suggested as next word
        mDictionaryFacilitator.addToUserHistory(
            text,
            false,
            mConnection.getNgramContextFromNthPreviousWord(settingsValues.mSpacingAndPunctuations, 2),
            (int) TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
            settingsValues.mBlockPotentiallyOffensive
        );
    }

    public void performUpdateSuggestionStripSync(SettingsValues settingsValues, InputStyle inputStyle) {
        long startTimeMillis = 0;
        if (DebugFlags.DEBUG_ENABLED) {
            startTimeMillis = SystemClock.elapsedRealtime();
            Log.d(TAG, "performUpdateSuggestionStripSync()");
        }
        // Check if we have a suggestion engine attached.
        if (!settingsValues.needsToLookupSuggestions()) {
            if (mWordComposer.isComposingWord()) {
                Log.w(TAG, "Called updateSuggestionsOrPredictions but suggestions were not "
                        + "requested!");
            }
            // Clear the suggestions strip.
            mSuggestionStripViewAccessor.setSuggestions(SuggestedWords.getEmptyInstance());
            return;
        }

        // vibeboard: right after a sign that starts a token (/ @ # a backslash, $ ! : . -) the strip offers the words the user has kept after that sign, most used
        // (and most recent: the store fades old counts) first; where none is known the usual predictions show
        if (vbShowSignWords(settingsValues)) return;
        if (!mWordComposer.isComposingWord() && !settingsValues.mBigramPredictionEnabled) {
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            return;
        }
        // vibeboard: right after an address (nothing being typed, no space after it) a next-word prediction would not belong: the strip offers completions of the
        // token instead, by re-opening its last word, the way it does where the cursor touches a word; right after a "/" or "." there is no word to complete
        if (!mWordComposer.isComposingWord() && !vbUriOrEmailField(settingsValues) && vbAddressRefusesSpace(settingsValues)) {
            if (!mConnection.hasSelection() && mConnection.isCursorTouchingWord(settingsValues.mSpacingAndPunctuations, true)) {
                mSpaceState = SpaceState.NONE;
                restartSuggestionsOnWordTouchedByCursor(settingsValues);
            } else mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            return;
        }

        AsyncResultHolder<SuggestedWords> holder = new AsyncResultHolder<>("Suggest");
        TextAtCursor textAtCursor = mConnection.getTextAtCursor(); // get it now, because in callback we time out (thread issue with InputConnection?)
        String typedWordString = mWordComposer.getTypedWord(); // get it now, because in edge cases it might have changed by the time we execute the callback
        mInputLogicHandler.getSuggestedWords(() -> getSuggestedWords(
            inputStyle, textAtCursor, SuggestedWords.NOT_A_SEQUENCE_NUMBER,
            suggestedWords -> {
                SuggestedWordInfo typedWordInfo = new SuggestedWordInfo(
                    typedWordString, "", SuggestedWordInfo.MAX_SCORE, SuggestedWordInfo.KIND_TYPED,
                    Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE, null
                );
                // Show new suggestions if we have at least one. Otherwise keep the old
                // suggestions with the new typed word. Exception: if the length of the
                // typed word is <= 1 (after a deletion typically) we clear old suggestions.
                if (suggestedWords.size() > 1 || typedWordString.length() <= 1) {
                    holder.set(suggestedWords);
                } else {
                    holder.set(retrieveOlderSuggestions(typedWordInfo, mSuggestedWords));
                }
            }
        ));
        // This line may cause the current thread to wait.
        final SuggestedWords suggestedWords = holder.get(null,
                Constants.GET_SUGGESTED_WORDS_TIMEOUT);
        if (suggestedWords != null) {
            // Prefer clipboard suggestions (if available and setting is enabled) over beginning of sentence predictions.
            if (!(suggestedWords.getInputStyle() == InputStyle.BEGINNING_OF_SENTENCE_PREDICTION
                    && mLatinIME.tryShowClipboardSuggestion())) {
                mSuggestionStripViewAccessor.setSuggestions(suggestedWords);
                vbPredictAfterSyncStrip(settingsValues); // vibeboard
            }
            if (!suggestedWords.isEmpty() && settingsValues.mSuggestionsEnabled && isInlineEmojiSearchAction()) {
                mSuggestionStripViewAccessor.showSuggestionStrip();
            }
        }
        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "performUpdateSuggestionStripSync() : " + runTimeMillis + " ms to finish");
        }
    }

    // vibeboard: next-word predictions from the model. HeliBoard's own predictions are on the strip; the model's answer may replace them a moment later
    // (main thread, never blocking: the model runs on its own worker; the rule that decides lives in dev.vibeboard.predict.PredictController)
    private void vbPredictAfterStrip(final SettingsValues settingsValues) { vbPredictAfterStrip(settingsValues, false); }

    private void vbPredictAfterStrip(final SettingsValues settingsValues, final boolean atFieldStart) { vbPredictAfterStrip(settingsValues, atFieldStart, false); }

    // [asNeutral]: the strip shows an earlier fill (held Backspace: the text under it changed): the pipeline is asked as for an empty strip, the earlier words give way
    private void vbPredictAfterStrip(final SettingsValues settingsValues, final boolean atFieldStart, final boolean asNeutral) {
        if (mWordComposer.isComposingWord()) return;
        final SuggestedWords vbShown = mSuggestedWords;
        dev.vibeboard.predict.VbPredict.onStripShown(settingsValues, asNeutral ? SuggestedWords.getEmptyInstance() : vbShown,
                dev.vibeboard.typing.VbTyping.textAsksCapital(getCurrentAutoCapsState(settingsValues)), // vibeboard: what the TEXT asks for (auto-capitalization at a sentence start), never the Shift key
                n -> mConnection.getTextBeforeCursor(n, 0), mDictionaryFacilitator,
                () -> !mWordComposer.isComposingWord() && mSuggestedWords == vbShown,
                words -> mSuggestionStripViewAccessor.setSuggestions(dev.vibeboard.typing.VbTyping.predictionsInCase(words, // vibeboard: Shift and Caps Lock set the case of the words, they do not choose them
                    getActualCapsMode(settingsValues, KeyboardSwitcher.getInstance().getKeyboardCapsMode()), mDictionaryFacilitator.getMainLocale())),
                atFieldStart, asNeutral);
    }

    // vibeboard: a field starts, or restarts empty after a message was sent (the keyboard has just set its neutral strip, which in an empty field is the start
    // suggestions or their hint): the sentence-start suggestions are asked for like at any other sentence start (nothing here changes the text, the space
    // state or the composing state; the user's own start suggestions, when set, stay: dev.vibeboard.predict.PredictController)
    public void vbPredictAtFieldStart(final SettingsValues settingsValues) {
        try {
            if (mWordComposer.isComposingWord() || mConnection.getCodePointBeforeCursor() != Constants.NOT_A_CODE || mConnection.hasSelection()) return;
            mVbStartToken++;
            vbPredictAfterStrip(settingsValues, true);
            vbStartRetry(settingsValues, mVbStartToken, 0);
        } catch (final Throwable ignored) { }
    }

    // vibeboard: the first field after the keyboard process started finds the n-gram tables still being made (they start with the first request), so its strip stayed empty (it showed the
    // hint of the start suggestions) until the next field. While the strip of an empty field is still neutral the request is repeated, with growing pauses (0.3, 0.6, 1.2, 2.4, then every 3 s, 25 tries: the first lexicon of a fresh install takes up to a minute on a slow phone), until
    // words come, a key is typed, or another field starts.
    private int mVbStartToken;
    private static final int VB_START_RETRIES = 25;
    private void vbStartRetry(final SettingsValues settingsValues, final int token, final int tries) {
        if (tries >= VB_START_RETRIES || !vbNeutralNow()) return;
        mLatinIME.mHandler.postDelayed(() -> {
            try {
                if (token != mVbStartToken || !vbNeutralNow()) return;
                if (mWordComposer.isComposingWord() || mConnection.getCodePointBeforeCursor() != Constants.NOT_A_CODE || mConnection.hasSelection()) return;
                vbPredictAfterStrip(settingsValues, true);
                vbStartRetry(settingsValues, token, tries + 1);
            } catch (final Throwable ignored) { }
        }, Math.min(300L << tries, 3000L));
    }

    // vibeboard: the strip is essentially never empty (dev.vibeboard.strip.NeverEmpty). Where HeliBoard's neutral strip (nothing, or the punctuation list) stands in an ordinary
    // field with suggestions on, the keyboard's own pipeline fills it: sentence starts, the n-gram's followers of the words before the cursor, the model where it is allowed.
    // Called one loop turn after the neutral strip was set (LatinIME.setNeutralSuggestionStrip), so that the update of the strip that follows a key comes first.
    private SuggestedWords mVbFillShown;
    private int mVbFillCursor = -2;
    private long mVbFillAt;
    private long mVbHeldFillAt;

    private boolean vbNeutralNow() {
        final SuggestedWords s = mSuggestedWords;
        if (s instanceof dev.vibeboard.start.StartSuggestions) return ((dev.vibeboard.start.StartSuggestions) s).isHint(); // the hint to set start suggestions is the neutral strip of an empty field
        return s instanceof dev.vibeboard.predict.PredictedWords ? false
                : s instanceof helium314.keyboard.latin.suggestions.PunctuationSuggestions || (!s.isPrediction() && s.isEmpty());
    }

    private boolean vbFillWanted(final SettingsValues sv) {
        return sv != null && dev.vibeboard.strip.NeverEmpty.INSTANCE.wanted(sv.needsToLookupSuggestions(), sv.mBigramPredictionEnabled,
                sv.mInputAttributes.mApplicationSpecifiedCompletionOn, mWordComposer.isComposingWord(), mConnection.hasSelection(),
                mConnection.getExpectedSelectionStart() >= 0, mInputLogicHandler.isInBatchInput(), mConnection.hasSlowInputConnection(),
                sv.mSpacingAndPunctuations.mCurrentLanguageHasSpaces);
    }

    public void vbNeutralFill(final SettingsValues sv) {
        try {
            if (!vbNeutralNow() || mLatinIME.mHandler.hasPendingUpdateSuggestions() || mLatinIME.mHandler.hasPendingResumeSuggestions() || !vbFillWanted(sv)) return;
            final int cursor = mConnection.getExpectedSelectionStart();
            final long now = SystemClock.uptimeMillis();
            if (dev.vibeboard.strip.NeverEmpty.INSTANCE.duplicate(mSuggestedWords == mVbFillShown, cursor, mVbFillCursor, now, mVbFillAt)) return;
            mVbFillShown = mSuggestedWords; mVbFillCursor = cursor; mVbFillAt = now;
            vbPredictAfterStrip(sv, cursor <= 0);
        } catch (final Throwable ignored) { }
    }

    // the strip update after a key found nothing to show (the neutral strip is on): the same fill, unless the neutral strip's own fill is already on its way
    private void vbPredictAfterSyncStrip(final SettingsValues sv) {
        if (dev.vibeboard.strip.NeverEmpty.INSTANCE.duplicate(mSuggestedWords == mVbFillShown, mConnection.getExpectedSelectionStart(), mVbFillCursor,
                SystemClock.uptimeMillis(), mVbFillAt)) return;
        vbPredictAfterStrip(sv);
    }

    // Backspace is held: the text under the strip changes at every step, so its words are refreshed now and then (not at every step: each looks at the editor's text)
    private void vbHeldFill(final SettingsValues sv) {
        try {
            final long now = SystemClock.uptimeMillis();
            if (!dev.vibeboard.strip.NeverEmpty.INSTANCE.heldRefreshDue(now, mVbHeldFillAt) || !vbFillWanted(sv)) return;
            mVbHeldFillAt = now;
            vbPredictAfterStrip(sv, mConnection.getExpectedSelectionStart() <= 0, true);
        } catch (final Throwable ignored) { }
    }

    // vibeboard: no paste chip in the strip while a word is being composed or text is selected (dev.vibeboard.strip.PasteStrip)
    public boolean vbPasteBlocked() {
        return mWordComposer.isComposingWord() || mConnection.hasSelection();
    }

    // vibeboard: the text before the cursor ends at a sentence or line start (dev.vibeboard.engine.personal.Boundary) and predictions are on
    private boolean vbAtStart(final SettingsValues settingsValues) {
        if (!settingsValues.needsToLookupSuggestions() || !settingsValues.mBigramPredictionEnabled || mWordComposer.isComposingWord()) return false;
        final CharSequence before = mConnection.getTextBeforeCursor(48, 0);
        return before != null && dev.vibeboard.engine.personal.Boundary.INSTANCE.at(before.toString(), false) != null;
    }

    // vibeboard: a field starts; the message memory (dev.vibeboard.predict.VbPredict) learns which field it is and whether the same field started again
    // empty after it held text (a send). The previous text comes from the connection's cache only, never from the editor.
    private void vbMessageStart(final SettingsValues settingsValues) {
        try {
            final EditorInfo ei = mLatinIME.getCurrentInputEditorInfo();
            if (ei == null || !dev.vibeboard.predict.VbPredict.prevMessageWanted()) {
                dev.vibeboard.predict.VbPredict.onFieldStart(null, null, 0, 0, -1, -1, null, null);
                return;
            }
            final CharSequence after = androidx.core.view.inputmethod.EditorInfoCompat.getInitialTextAfterCursor(ei, 1, 0);
            dev.vibeboard.predict.VbPredict.onFieldStart(settingsValues, ei.packageName, ei.fieldId, ei.inputType, ei.initialSelStart, ei.initialSelEnd,
                    after, mConnection.vbCachedTextBeforeCursor());
        } catch (Throwable ignored) {
        }
    }

    /**
     * Check if the cursor is touching a word. If so, restart suggestions on this word, else
     * do nothing.
     *
     * @param settingsValues the current values of the settings.
     */
    public void restartSuggestionsOnWordTouchedByCursor(SettingsValues settingsValues) {
        // vibeboard: no resume of any kind while Backspace is held, and none inside a batch that holds edits of ours (an editor that applies
        // a batch at its end answers reads with the old text): it is posted again and runs after the batch
        if (mVbHeldBackspace.getActive()) { mLatinIME.mHandler.cancelResumeSuggestions(); return; }
        if (mConnection.vbEditedInBatch()) { dev.vibeboard.typing.EditorTrace.tag("resume-deferred"); mLatinIME.mHandler.postResumeSuggestions(false); return; }
        // HACK: We may want to special-case some apps that exhibit bad behavior in case of
        // recorrection. This is a temporary, stopgap measure that will be removed later.
        // TODO: remove this.
        if (!settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpacesOrWordIterator
                // If no suggestions are requested, don't try restarting suggestions.
                || !settingsValues.needsToLookupSuggestions()
                // If we are currently in a batch input, we must not resume suggestions, or the result
                // of the batch input will replace the new composition. This may happen in the corner case
                // that the app moves the cursor on its own accord during a batch input.
                || mInputLogicHandler.isInBatchInput()
                // If the cursor is not touching a word, or if there is a selection, return right away.
                || mConnection.hasSelection()
                // If we don't know the cursor location, return.
                || mConnection.getExpectedSelectionStart() < 0) {
            dev.vibeboard.typing.EditorTrace.tag(mConnection.getExpectedSelectionStart() < 0 ? "no-resume:cursor-unknown" // vibeboard
                    : mConnection.hasSelection() ? "no-resume:selection" : "no-resume:other");
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
            return;
        }

        updateInlineEmojiSearch();
        if (isInlineEmojiSearchAction()) {
            mInputLogicHandler.getSuggestedWords(() -> getSuggestedWords(InputStyle.TYPING,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER, this::doShowSuggestionsAndClearAutoCorrectionIndicator));
            return;
        }

        if (!mConnection.isCursorTouchingWord(settingsValues.mSpacingAndPunctuations, true /* checkTextAfter */)) {
            // Show predictions.
            mWordComposer.setCapitalizedModeAtStartComposingTime(CapsMode.OFF);
            mLatinIME.mHandler.postUpdateSuggestionStrip(InputStyle.RECORRECTION);
            // "unselect" the previous text
            mConnection.finishComposingText();
            return;
        }
        TextAtCursor text = mConnection.getTextAtCursor();
        if (null == text) return; // Happens if we don't have an input connection at all
        // If for some strange reason (editor bug or so) we measure the text before the cursor as
        // longer than what the entire text is supposed to be, the safe thing to do is bail out.
        TextAtCursor.WordAtCursor word = text.getWordAtCursor(settingsValues.mSpacingAndPunctuations);
        if (word.getWord().length() <= 0) {
            // Race condition, or touching a word in a non-supported script.
            mLatinIME.setNeutralSuggestionStrip();
            mConnection.finishComposingText();
            return;
        }
        // If there are links, we don't resume suggestions. Making
        // edits to a linkified text through batch commands would ruin the URL spans, and unless
        // we take very complicated steps to preserve the whole link, we can't do things right so
        // we just do not resume because it's safer.
        if (word.getHasUrlSpans()) return;
        restartSuggestions(word);
    }

    private void restartSuggestions(TextAtCursor.WordAtCursor word) {
        dev.vibeboard.typing.EditorTrace.tag("resume"); // vibeboard
        int numberOfCharsInWordBeforeCursor = word.getNumberOfCharsBeforeCursor();
        int expectedCursorPosition = mConnection.getExpectedSelectionStart();
        if (numberOfCharsInWordBeforeCursor > expectedCursorPosition) return;
        ArrayList<SuggestedWordInfo> suggestions = new ArrayList<>();
        String typedWordString = word.getWord().toString();
        SuggestedWordInfo typedWordInfo = new SuggestedWordInfo(typedWordString,
                "", SuggestedWords.MAX_SUGGESTIONS + 1,
                SuggestedWordInfo.KIND_TYPED, Dictionary.DICTIONARY_USER_TYPED,
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE, null);
        suggestions.add(typedWordInfo);
        int i = 0;
        for (SuggestionSpan span : word.getSuggestionSpansAtWord()) {
            for (String s : span.getSuggestions()) { // the spans should be non-null
                ++i;
                if (!TextUtils.equals(s, typedWordString)) {
                    suggestions.add(new SuggestedWordInfo(s,
                            "", SuggestedWords.MAX_SUGGESTIONS - i,
                            SuggestedWordInfo.KIND_RESUMED, Dictionary.DICTIONARY_RESUMED,
                            SuggestedWordInfo.NOT_AN_INDEX,
                            SuggestedWordInfo.NOT_A_CONFIDENCE, null));
                }
            }
        }
        int[] codePoints = StringUtils.toCodePointArray(typedWordString);
        mWordComposer.setComposingWord(codePoints, getCoordinatesForCurrentKeyboard(codePoints));
        { // vibeboard: a resumed word right after "@" is a handle (dev.vibeboard.typing.Handles)
            final CharSequence vbBefore = mConnection.getTextBeforeCursor(numberOfCharsInWordBeforeCursor + dev.vibeboard.typing.Handles.WINDOW, 0);
            final char vbKind = vbBefore != null && vbBefore.length() >= numberOfCharsInWordBeforeCursor
                    ? dev.vibeboard.typing.Handles.kindOf(vbBefore.subSequence(0, vbBefore.length() - numberOfCharsInWordBeforeCursor), typedWordString) : dev.vibeboard.typing.Handles.NONE;
            mWordComposer.setVbHandle(dev.vibeboard.typing.Handles.isProtected(vbKind));
            mWordComposer.setVbHandleKind(vbKind);
            mWordComposer.setVbTokenBefore(vbBefore == null ? null : dev.vibeboard.typing.Handles.tokenBefore(vbBefore.subSequence(0, Math.max(0, vbBefore.length() - numberOfCharsInWordBeforeCursor))));
            dev.vibeboard.personal.VbPersonal.currentKind = vbKind;
            mWordComposer.setVbHandlePrefix(vbKind == dev.vibeboard.typing.Handles.NONE ? null
                    : dev.vibeboard.typing.Handles.namePrefix(vbBefore.subSequence(0, vbBefore.length() - numberOfCharsInWordBeforeCursor), vbKind));
        }
        VbCollect.composingRestarted(typedWordString); // vibeboard
        dev.vibeboard.swipe.SwipeTyping.reopened(typedWordString); // vibeboard: a swiped word re-opened: the next commit says what became of it
        mWordComposer.setCursorPositionWithinWord(typedWordString.codePointCount(0, numberOfCharsInWordBeforeCursor));
        mConnection.setComposingRegion(expectedCursorPosition - numberOfCharsInWordBeforeCursor,
                expectedCursorPosition + word.getNumberOfCharsAfterCursor());
        vbKeyPriorAfterReset(dev.vibeboard.engine.KeyPriors.WHY_MOVED); // vibeboard: the re-opened word is the state now: its prior is asked for at once
        dev.vibeboard.predict.VbPredict.keyTableAfterResume(Settings.getValues(), n -> mConnection.getTextBeforeCursor(n, 0), numberOfCharsInWordBeforeCursor); // vibeboard: and the model's letter table for it (the text before the word)
        dev.vibeboard.typing.LearnedCorrections.onResume(Settings.getValues(), typedWordString, numberOfCharsInWordBeforeCursor, n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard
        // vibeboard: a word that is in the word memory comes back with the suggestions it had
        dev.vibeboard.typing.EditorTrace.tag("mem-resume");
        final SuggestedWords remembered = mVbWordMemory.resume(Settings.getValues(), mWordComposer, typedWordString, mConnection,
                numberOfCharsInWordBeforeCursor, typedWordString.codePointCount(0, numberOfCharsInWordBeforeCursor));
        if (remembered != null) {
            doShowSuggestionsAndClearAutoCorrectionIndicator(remembered);
            return;
        }
        if (suggestions.size() <= 1) {
            // If there weren't any suggestion spans on this word, suggestions#size() will be 1
            // if shouldIncludeResumedWordInSuggestions is true, 0 otherwise. In this case, we
            // have no useful suggestions, so we will try to compute some for it instead.
            mInputLogicHandler.getSuggestedWords(() -> getSuggestedWords(InputStyle.TYPING, word.getText(),
                SuggestedWords.NOT_A_SEQUENCE_NUMBER, this::doShowSuggestionsAndClearAutoCorrectionIndicator));
        } else {
            // We found suggestion spans in the word. We'll create the SuggestedWords out of
            // them, and make willAutoCorrect false. We make typedWordValid false, because the
            // color of the word in the suggestion strip changes according to this parameter,
            // and false gives the correct color.
            final SuggestedWords suggestedWords = new SuggestedWords(suggestions,
                    null /* rawSuggestions */, typedWordInfo, false /* typedWordValid */,
                    false /* willAutoCorrect */, false /* isObsoleteSuggestions */,
                    InputStyle.RECORRECTION, SuggestedWords.NOT_A_SEQUENCE_NUMBER);
            doShowSuggestionsAndClearAutoCorrectionIndicator(suggestedWords);
        }
    }

    private void doShowSuggestionsAndClearAutoCorrectionIndicator(final SuggestedWords suggestedWords) {
        mIsAutoCorrectionIndicatorOn = false;
        mLatinIME.mHandler.setSuggestions(suggestedWords);
    }

    /**
     * Reverts a previous commit with auto-correction.
     * <p>
     * This is triggered upon pressing backspace just after a commit with auto-correction.
     *
     * @param inputTransaction The transaction in progress.
     */
    private void revertCommit(final InputTransaction inputTransaction) {
        final CharSequence originallyTypedWord = mLastComposedWord.mTypedWord;
        final CharSequence committedWord = mLastComposedWord.mCommittedWord;
        final String committedWordString = committedWord.toString();
        final int cancelLength = committedWord.length();
        final String separatorString = mLastComposedWord.mSeparatorString;
        // If our separator is a space, we won't actually commit it,
        // but set the space state to PHANTOM so that a space will be inserted
        // on the next keypress
        final boolean usePhantomSpace = separatorString.equals(Constants.STRING_SPACE);
        // We want java chars, not codepoints for the following.
        final int separatorLength = separatorString.length();
        // TODO: should we check our saved separator against the actual contents of the text view?
        final int deleteLength = cancelLength + separatorLength;
        if (DebugFlags.DEBUG_ENABLED) {
            if (mWordComposer.isComposingWord()) {
                throw new RuntimeException("revertCommit, but we are composing a word");
            }
            final CharSequence wordBeforeCursor =
                    mConnection.getTextBeforeCursor(deleteLength, 0).subSequence(0, cancelLength);
            if (!TextUtils.equals(committedWord, wordBeforeCursor)) {
                throw new RuntimeException("revertCommit check failed: we thought we were "
                        + "reverting \"" + committedWord
                        + "\", but before the cursor we found \"" + wordBeforeCursor + "\"");
            }
        }
        mConnection.deleteTextBeforeCursor(deleteLength);
        if (!TextUtils.isEmpty(committedWord)) {
            unlearnWord(committedWordString, inputTransaction.getSettingsValues(), DictionaryFacilitator.UnlearnEvent.REVERT);
        }
        vbRestoreLearning(inputTransaction.getSettingsValues(), originallyTypedWord.toString()); // vibeboard
        dev.vibeboard.typing.LearnedCorrections.onRevert(originallyTypedWord.toString(), committedWordString); // vibeboard
        if (dev.vibeboard.shadow.SpaceRepair.isSplit(originallyTypedWord, committedWordString)) dev.vibeboard.shadow.SpaceRepair.onRestore(originallyTypedWord.toString()); // vibeboard: HeliBoard's own "Backspace reverts autocorrection" (off for this user) restores a split like any autocorrection, and it counts against it
        final String stringToCommit = originallyTypedWord +
                (usePhantomSpace ? "" : separatorString);
        final SpannableString textToCommit = new SpannableString(stringToCommit);
        if (committedWord instanceof SpannableString committedWordWithSuggestionSpans) {
            final Object[] spans = committedWordWithSuggestionSpans.getSpans(0,
                    committedWord.length(), Object.class);
            final int lastCharIndex = textToCommit.length() - 1;
            // We will collect all suggestions in the following array.
            final ArrayList<String> suggestions = new ArrayList<>();
            // First, add the committed word to the list of suggestions.
            suggestions.add(committedWordString);
            for (final Object span : spans) {
                // If this is a suggestion span, we check that the word is not the committed word.
                // That should mostly be the case.
                // Given this, we add it to the list of suggestions, otherwise we discard it.
                if (span instanceof final SuggestionSpan suggestionSpan) {
                    for (final String suggestion : suggestionSpan.getSuggestions()) {
                        if (!suggestion.equals(committedWordString)) {
                            suggestions.add(suggestion);
                        }
                    }
                } else {
                    // If this is not a suggestion span, we just add it as is.
                    textToCommit.setSpan(span, 0, lastCharIndex, committedWordWithSuggestionSpans.getSpanFlags(span));
                }
            }
            // Add the suggestion list to the list of suggestions.
            textToCommit.setSpan(new SuggestionSpan(mLatinIME, inputTransaction.getSettingsValues().mLocale,
                    suggestions.toArray(new String[0]), 0, null),
                    0, lastCharIndex, 0);
        }

        if (inputTransaction.getSettingsValues().mSpacingAndPunctuations.mCurrentLanguageHasSpaces) {
            mConnection.commitText(textToCommit, 1);
            if (usePhantomSpace) {
                mJustRevertedACommit = true;
                mSpaceState = SpaceState.PHANTOM;
            }
        } else {
            // For languages without spaces, we revert the typed string but the cursor is flush
            // with the typed word, so we need to resume suggestions right away.
            final int[] codePoints = StringUtils.toCodePointArray(stringToCommit);
            mWordComposer.setComposingWord(codePoints, getCoordinatesForCurrentKeyboard(codePoints));
            setComposingTextInternal(textToCommit, 1);
        }
        // Don't restart suggestion yet. We'll restart if the user deletes the separator.
        mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD;

        // We have a separator between the word and the cursor: we should show predictions.
        inputTransaction.setRequiresUpdateSuggestions();
    }

    /**
     * @param codePoints code points to get coordinates for.
     * @return x,y coordinates for this keyboard, as a flattened array.
     */
    private int[] getCoordinatesForCurrentKeyboard(int[] codePoints) {
        Keyboard keyboard = KeyboardSwitcher.getInstance().getKeyboard();
        if (null == keyboard) {
            return CoordinateUtils.newCoordinateArray(codePoints.length,
                Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE);
        }
        return keyboard.getCoordinates(codePoints);
    }

    /**
     * Factor in auto-caps and manual caps and compute the current caps mode.
     * @param settingsValues the current settings values.
     * @param keyboardCapsMode the current shift mode of the keyboard. See
     *   KeyboardSwitcher#getKeyboardShiftMode() for possible values.
     * @return the actual caps mode the keyboard is in right now.
     */
    private CapsMode getActualCapsMode(SettingsValues settingsValues, CapsMode keyboardCapsMode) {
        if (keyboardCapsMode != CapsMode.AUTO) {
            return keyboardCapsMode;
        }
        int auto = getCurrentAutoCapsState(settingsValues);
        if (0 != (auto & TextUtils.CAP_MODE_CHARACTERS)) {
            return CapsMode.AUTO_LOCKED;
        }
        if (0 != auto) {
            return CapsMode.AUTO;
        }
        return CapsMode.OFF;
    }

    /**
     * Gets the current auto-caps state, factoring in the space state.
     * <p>
     * This method tries its best to do this in the most efficient possible manner. It avoids
     * getting text from the editor if possible at all.
     * This is called from the KeyboardSwitcher (through a trampoline in LatinIME) because it
     * needs to know auto caps state to display the right layout.
     *
     * @param settingsValues the relevant settings values
     * @return a caps mode from TextUtils.CAP_MODE_* or Constants.TextUtils.CAP_MODE_OFF.
     */
    public int getCurrentAutoCapsState(SettingsValues settingsValues) {
        if (!settingsValues.mAutoCap) return Constants.TextUtils.CAP_MODE_OFF;

        final EditorInfo ei = getCurrentInputEditorInfo();
        if (ei == null) return Constants.TextUtils.CAP_MODE_OFF;
        final int inputType = ei.inputType;
        // Warning: this depends on mSpaceState, which may not be the most current value. If
        // mSpaceState gets updated later, whoever called this may need to be told about it.
        // vibeboard: the phantom space counts as a space before the cursor only where it will really be inserted. Where the text refuses it (the
        // period inside an address such as "www.site.com", or automatic spaces are off), no space follows the mark and no sentence starts there:
        // the capital follows what the text will be, not the event that asked for the space.
        return mConnection.getCursorCapsMode(inputType, settingsValues.mSpacingAndPunctuations,
                SpaceState.PHANTOM == mSpaceState && vbAutomaticSpaceAllowed(settingsValues));
    }

    @Nullable
    public RecapitalizeMode getCurrentRecapitalizeState() {
        if (!mRecapitalizeStatus.isStarted()
                || !mRecapitalizeStatus.isSetAt(mConnection.getExpectedSelectionStart(),
                        mConnection.getExpectedSelectionEnd())) {
            // Not recapitalizing at the moment
            return null;
        }
        return mRecapitalizeStatus.getCurrentMode();
    }

    /**
     * @return the editor info for the current editor
     */
    private EditorInfo getCurrentInputEditorInfo() {
        return mLatinIME.getCurrentInputEditorInfo();
    }

    /**
     * Get n-gram context from the nth previous word before the cursor as context
     * for the suggestion process.
     * @param spacingAndPunctuations the current spacing and punctuations settings.
     * @param nthPreviousWord reverse index of the word to get (1-indexed)
     * @return the information of previous words
     */
    public NgramContext getNgramContextFromNthPreviousWordForSuggestion(
            final SpacingAndPunctuations spacingAndPunctuations, final int nthPreviousWord) {
        if (spacingAndPunctuations.mCurrentLanguageHasSpaces) {
            // If we are typing in a language with spaces we can just look up the previous
            // word information from textview.
            return mConnection.getNgramContextFromNthPreviousWord(spacingAndPunctuations, nthPreviousWord);
        }
        if (LastComposedWord.NOT_A_COMPOSED_WORD == mLastComposedWord) {
            return NgramContext.BEGINNING_OF_SENTENCE;
        }
        return new NgramContext(new NgramContext.WordInfo(mLastComposedWord.mCommittedWord.toString()));
    }

    /**
     * @param actionId the action to perform
     */
    private void performEditorAction(final int actionId) {
        mConnection.performEditorAction(actionId);
    }

    /**
     * Perform the processing specific to inputting TLDs.
     * <p>
     * Some keys input a TLD (specifically, the ".com" key) and this warrants some specific
     * processing. First, if this is a TLD, we ignore PHANTOM spaces -- this is done by type
     * of character in onCodeInput, but since this gets inputted as a whole string we need to
     * do it here specifically. Then, if the last character before the cursor is a period, then
     * we cut the dot at the start of ".com". This is because humans tend to type "www.google."
     * and then press the ".com" key and instinctively don't expect to get "www.google..com".
     *
     * @param text the raw text supplied to onTextInput
     * @return the text to actually send to the editor
     */
    private String performSpecificTldProcessingOnTextInput(final String text) {
        if (text.length() <= 1 || text.charAt(0) != Constants.CODE_PERIOD
                || !Character.isLetter(text.charAt(1))) {
            // Not a tld: do nothing.
            return text;
        }
        // We have a TLD (or something that looks like this): make sure we don't add
        // a space even if currently in phantom mode.
        mSpaceState = SpaceState.NONE;
        final int codePointBeforeCursor = mConnection.getCodePointBeforeCursor();
        // If no code point, #getCodePointBeforeCursor returns NOT_A_CODE_POINT.
        if (Constants.CODE_PERIOD == codePointBeforeCursor) {
            return text.substring(1);
        }
        return text;
    }

    /**
     * Resets the whole input state to the starting state.
     * <p>
     * This will clear the composing word, reset the last composed word, clear the suggestion
     * strip and tell the input connection about it so that it can refresh its caches.
     *
     * @param newSelStart the new selection start, in java characters.
     * @param newSelEnd the new selection end, in java characters.
     * @param clearSuggestionStrip whether this method should clear the suggestion strip.
     */
    /**
     * vibeboard: a key press while the cursor is unknown (a read of the text failed after the editor reported a cursor move) tries once
     * to read the text again at the selection the editor last reported, so the key acts with the text around the editor's cursor known
     * (the typed word is composed as one word). If the read fails again the key still acts at the editor's cursor: the connection
     * addresses nothing by position while the cursor is unknown and no composing region is left in the editor.
     */
    /**
     * vibeboard: the keyboard never acts on a field with a state it did not read from a live connection. Set when input finishes (and before the
     * first start); cleared when a start has read the field (vbFieldVerified) or the check on a key has. While it is set, and on every Backspace
     * while the keyboard believes there is no text before the cursor, the selection is read from the live editor first and, when it differs from
     * the belief, the caches are rebuilt from the editor (so Backspace deletes word by word on hold and suggestions come back). When the editor
     * does not answer, the position is forgotten and Backspace is a plain key event (one character, no composing state assumed).
     * Seen in a field the keyboard had finished input on and was shown again without a start the trace could show (see EditorTrace).
     */
    private boolean mVbUnverified = true;
    private int mVbVerifyFailures = 0;
    public void vbFieldVerified() { mVbUnverified = false; mVbVerifyFailures = 0; }
    private void vbVerifyAgainstEditor(final SettingsValues settingsValues, final boolean isBackspace) {
        final boolean believesNoText = mConnection.getExpectedSelectionStart() <= 0 || mConnection.vbCachedLength() == 0;
        // a composing word over a belief of "no text before the cursor" is itself the contradiction (a word resumed at the wrong place): read on
        if (mWordComposer.isComposingWord() && !(isBackspace && believesNoText)) return;
        if (!mVbUnverified && !(isBackspace && believesNoText)) return;
        final String why = mVbUnverified ? "unverified" : "backspace-believed-empty";
        final int[] sel = mConnection.vbLiveSelection();
        if (sel == null) { // no live answer: the dumb but correct behavior (plain key events, no position, no composing state), asked again a few keys later
            mConnection.vbForgetPosition();
            mVbUnverified = ++mVbVerifyFailures < 3;
            dev.vibeboard.typing.EditorTrace.callback("verify", why + " live=none known=0");
            return;
        }
        mVbUnverified = false;
        mVbVerifyFailures = 0;
        final boolean same = sel[0] == mConnection.getExpectedSelectionStart() && sel[1] == mConnection.getExpectedSelectionEnd()
                && (mConnection.vbCachedLength() > 0 || sel[0] == 0);
        dev.vibeboard.typing.EditorTrace.callback("verify", why + " live=" + sel[0] + "," + sel[1] + " believed=" + mConnection.getExpectedSelectionStart() + "," + mConnection.getExpectedSelectionEnd() + " cache=" + mConnection.vbCachedLength() + " same=" + (same ? 1 : 0));
        if (same) return;
        resetEntireInputState(sel[0], sel[1], false);
        mConnection.tryFixIncorrectCursorPosition();
        if (isBackspace) restartSuggestionsOnWordTouchedByCursor(settingsValues);
    }

    // vibeboard: the editor did not answer a read (cursor unknown). Every key press and every Backspace repeat tries again, but with a growing pause after
    // each failure (250 ms, 500, 1000, 2000, 4000), so a slow editor costs a read now and then, not one per key; a success brings the suggestions back.
    private int mVbRelearnFailures = 0;
    private long mVbRelearnNextMs = 0;
    private void vbRelearnCursor() {
        if (mConnection.isCursorPositionKnown()) { mVbRelearnFailures = 0; return; }
        if (mWordComposer.isComposingWord()) return;
        final long now = SystemClock.uptimeMillis();
        if (now < mVbRelearnNextMs) return;
        final int start = mConnection.vbRetrySelStart();
        final int end = mConnection.vbRetrySelEnd();
        if (start < 0 || end < 0) return;
        if (mConnection.resetCachesUponCursorMoveAndReturnSuccess(start, end, true)) {
            mVbRelearnFailures = 0;
            mVbRelearnNextMs = 0;
            mConnection.tryFixIncorrectCursorPosition(); // the text before the cursor decides when the reported position is stale
            dev.vibeboard.typing.EditorTrace.tag("cursor-relearned");
            if (!mVbHeldBackspace.getActive()) mLatinIME.mHandler.postResumeSuggestions(true); // the word at the cursor is resumed; a held Backspace resumes it at its release
        } else {
            mVbRelearnFailures = Math.min(mVbRelearnFailures + 1, 5);
            mVbRelearnNextMs = SystemClock.uptimeMillis() + (250L << (mVbRelearnFailures - 1));
            dev.vibeboard.typing.EditorTrace.tag("cursor-still-unknown");
        }
    }

    // TODO: how is this different from startInput ?!
    private void resetEntireInputState(final int newSelStart, final int newSelEnd,
            final boolean clearSuggestionStrip) {
        final boolean shouldFinishComposition = mWordComposer.isComposingWord();
        dev.vibeboard.typing.LearnedCorrections.onFinishComposing(shouldFinishComposition ? mWordComposer.getTypedWord() : ""); // vibeboard
        resetComposingState(true /* alsoResetLastComposedWord */);
        if (clearSuggestionStrip) {
            mSuggestionStripViewAccessor.setNeutralSuggestionStrip();
        }
        if (!mConnection.resetCachesUponCursorMoveAndReturnSuccess(newSelStart, newSelEnd, shouldFinishComposition)
                && !shouldFinishComposition) {
            // vibeboard: the text could not be read and the composer was just reset: no composing region may stay in the editor either
            // (the next letter would replace it wherever it is). The connection already ended it when we were composing.
            mConnection.finishComposingText();
        }
    }

    /**
     * Resets only the composing state.
     * <p>
     * Compare #resetEntireInputState, which also clears the suggestion strip and resets the
     * input connection caches. This only deals with the composing state.
     *
     * @param alsoResetLastComposedWord whether to also reset the last composed word.
     */
    private void resetComposingState(final boolean alsoResetLastComposedWord) {
        mWordComposer.reset();
        VbCollect.composingCleared(); // vibeboard
        if (alsoResetLastComposedWord) {
            mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD;
        }
    }

    /**
     * Make a {@link helium314.keyboard.latin.suggestions.SuggestedWords} object containing a typed word
     * and obsolete suggestions.
     * See {@link helium314.keyboard.latin.suggestions.SuggestedWords#getTypedWordAndPreviousSuggestions(
     *      SuggestedWordInfo, helium314.keyboard.latin.suggestions.SuggestedWords)}.
     * @param typedWordInfo The typed word as a SuggestedWordInfo.
     * @param previousSuggestedWords The previously suggested words.
     * @return Obsolete suggestions with the newly typed word.
     */
    static SuggestedWords retrieveOlderSuggestions(SuggestedWordInfo typedWordInfo,
            SuggestedWords previousSuggestedWords) {
        SuggestedWords oldSuggestedWords = previousSuggestedWords instanceof PunctuationSuggestions
                ? SuggestedWords.getEmptyInstance() : previousSuggestedWords;
        List<SuggestedWordInfo> typedWordAndPreviousSuggestions =
                SuggestedWords.getTypedWordAndPreviousSuggestions(typedWordInfo, oldSuggestedWords);
        return new SuggestedWords(typedWordAndPreviousSuggestions, null, typedWordInfo, false,
            false, true, oldSuggestedWords.getInputStyle(), SuggestedWords.NOT_A_SEQUENCE_NUMBER);
    }

    /**
     * @return the current {@link Locale} of the {@link #mDictionaryFacilitator} if available. Otherwise
     * {@link Locale#ROOT}.
     */
    @NonNull
    private Locale getDictionaryFacilitatorLocale() {
        return mDictionaryFacilitator != null ? mDictionaryFacilitator.getCurrentLocale() : Locale.ROOT;
    }

    /**
     * Gets a chunk of text with or the auto-correction indicator underline span as appropriate.
     * <p>
     * This method looks at the old state of the auto-correction indicator to put or not put
     * the underline span as appropriate. It is important to note that this does not correspond
     * exactly to whether this word will be auto-corrected to or not: what's important here is
     * to keep the same indication as before.
     * When we add a new code point to a composing word, we don't know yet if we are going to
     * auto-correct it until the suggestions are computed. But in the mean time, we still need
     * to display the character and to extend the previous underline. To avoid any flickering,
     * the underline should keep the same color it used to have, even if that's not ultimately
     * the correct color for this new word. When the suggestions are finished evaluating, we
     * will call this method again to fix the color of the underline.
     *
     * @param text the text on which to maybe apply the span.
     * @return the same text, with the auto-correction underline span if that's appropriate.
     */
    // TODO: Shouldn't this go in some *Utils class instead?
    private CharSequence getTextWithUnderline(final String text) {
        return mIsAutoCorrectionIndicatorOn
                ? SuggestionSpanUtilsKt.getTextWithAutoCorrectionIndicatorUnderline(
                        mLatinIME, text, getDictionaryFacilitatorLocale())
                : text;
    }

    /**
     * Sends a DOWN key event followed by an UP key event to the editor.
     * <p>
     * If possible at all, avoid using this method. It causes all sorts of race conditions with
     * the text view because it goes through a different, asynchronous binder. Also, batch edits
     * are ignored for key events. Use the normal software input methods instead.
     *
     * @param keyCode the key code to send inside the key event.
     */
    public void sendDownUpKeyEvent(final int keyCode) {
        sendDownUpKeyEventWithMetaState(keyCode, 0);
    }

    /**
     * Sends a DOWN key event followed by an UP key event to the editor.
     * <p>
     * If possible at all, avoid using this method. It causes all sorts of race conditions with
     * the text view because it goes through a different, asynchronous binder. Also, batch edits
     * are ignored for key events. Use the normal software input methods instead.
     *
     * @param keyCode the key code to send inside the key event.
     * @param metaState the meta state to send inside the key event, e.g. KeyEvent.META_CTRL_ON
     */
    public void sendDownUpKeyEventWithMetaState(final int keyCode, final int metaState) {
        final long eventTime = SystemClock.uptimeMillis();
        mConnection.sendKeyEvent(new KeyEvent(eventTime, eventTime,
                KeyEvent.ACTION_DOWN, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE));
        mConnection.sendKeyEvent(new KeyEvent(SystemClock.uptimeMillis(), eventTime,
                KeyEvent.ACTION_UP, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE));
    }

    /**
     * Insert an automatic space, if the options allow it.
     * <p>
     * This checks the options and the text before the cursor are appropriate before inserting
     * an automatic space.
     *
     * @param settingsValues the current values of the settings.
     */
    private boolean insertAutomaticSpaceIfOptionsAndTextAllow(final SettingsValues settingsValues) { // vibeboard: true if the space was committed
        if (vbAutomaticSpaceAllowed(settingsValues)) {
            mConnection.commitCodePoint(Constants.CODE_SPACE);
            // todo: why not remove phantom space state?
            return true;
        }
        return false;
    }

    // vibeboard: whether the options and the text before the cursor allow an automatic space here (what insertAutomaticSpaceIfOptionsAndTextAllow
    // asks before it commits one; getCurrentAutoCapsState asks it of a phantom space, which only counts as a space where it will be inserted)
    private boolean vbAutomaticSpaceAllowed(final SettingsValues settingsValues) {
        return settingsValues.shouldInsertSpacesAutomatically()
                && settingsValues.mSpacingAndPunctuations.mCurrentLanguageHasSpaces
                && !vbAddressRefusesSpace(settingsValues); // HeliBoard's three address tests in URI and e-mail fields, dev.vibeboard.typing.AddressRule in ordinary fields
    }

    // vibeboard: right after a sign that starts a token (/ @ # a backslash, $ ! : . -) the strip offers the words the user has kept after that sign: most used (and
    // most recent: the store fades old counts) first. False where none is known (the usual strip shows); nothing in URI and e-mail fields or private modes.
    private boolean vbShowSignWords(final SettingsValues settingsValues) {
        if (mWordComposer.isComposingWord() || vbUriOrEmailField(settingsValues) || settingsValues.mIncognitoModeEnabled || mConnection.hasSelection()) return false;
        final char vbSign = dev.vibeboard.typing.Handles.signBeforeCursor(mConnection.getTextBeforeCursor(8, 0));
        dev.vibeboard.personal.VbPersonal.currentKind = vbSign;
        if (vbSign == dev.vibeboard.typing.Handles.NONE) return false;
        final java.util.List<String> learned = dev.vibeboard.shadow.HandleCorrect.learned(vbSign, "", 3);
        if (learned.isEmpty()) return false;
        final ArrayList<SuggestedWordInfo> list = new ArrayList<>();
        for (int i = 0; i < learned.size(); i++) list.add(new SuggestedWordInfo(learned.get(i), "", SuggestedWordInfo.MAX_SCORE - i, SuggestedWordInfo.KIND_PREDICTION,
                Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE, null));
        mLatinIME.mHandler.setSuggestions(new SuggestedWords(list, null, null, false, false, false, InputStyle.NONE, SuggestedWords.NOT_A_SEQUENCE_NUMBER));
        return true;
    }

    // vibeboard: whether the field is a URI or e-mail field, which keeps HeliBoard's broad address heuristics (everywhere else AddressRule decides)
    private static boolean vbUriOrEmailField(final SettingsValues settingsValues) {
        return InputTypeUtils.isUriOrEmailType(settingsValues.mInputAttributes.mInputType);
    }

    // vibeboard: the automatic space is withheld because the text before the cursor is an address. URI and e-mail fields: the three tests as before.
    // Ordinary fields: AddressRule (positive evidence only: a scheme, www., a domain with a path, an e-mail address after a period).
    private boolean vbAddressRefusesSpace(final SettingsValues settingsValues) {
        final boolean period = mConnection.getCodePointBeforeCursor() == Constants.CODE_PERIOD;
        if (vbUriOrEmailField(settingsValues))
            return textBeforeCursorMayBeUrlOrSimilar(settingsValues, true, -1) || mConnection.textBeforeCursorLooksLikeURL()
                    || (period && mConnection.wordBeforeCursorMayBeEmail());
        return mConnection.addressBeforeCursor(mWordComposer.getTypedWord(), -1, period);
    }

    // nextCodePoint: the separator about to be typed (-1 for none), part of the text the address test sees
    private boolean textBeforeCursorMayBeUrlOrSimilar(final SettingsValues settingsValues, final Boolean forAutoSpace, final int nextCodePoint) {
        // URL / mail field and no space -> may be URL
        if (InputTypeUtils.isUriOrEmailType(settingsValues.mInputAttributes.mInputType) &&
                // we never want to commit the first part of the url, but we want to insert autospace if text might be a normal word
                (forAutoSpace ? mConnection.nonWordCodePointAndNoSpaceBeforeCursor(settingsValues.mSpacingAndPunctuations) // avoid detecting URL if it could be a word
                : !mConnection.spaceBeforeCursor()))
            return true;
        // already contains a SometimesWordConnector -> may be URL (not so sure, only do with detection enabled
        // vibeboard: in ordinary fields the word with such a connector is kept together only where the text is an address (AddressRule), not for any "e.g" or "a.m"
        if (settingsValues.mUrlDetectionEnabled && (vbUriOrEmailField(settingsValues)
                ? settingsValues.mSpacingAndPunctuations.containsSometimesWordConnector(mWordComposer.getTypedWord())
                : mConnection.addressBeforeCursor(mWordComposer.getTypedWord(), nextCodePoint, true)))
            return true;
        // "://" before typed word -> very much looks like URL
        final CharSequence textBeforeCursor = mConnection.getTextBeforeCursor(mWordComposer.getTypedWord().length() + 3, 0);
        if (textBeforeCursor != null && textBeforeCursor.toString().startsWith("://"))
            return true;
        return false;
    }

    /**
     * Do the final processing after a batch input has ended. This commits the word to the editor.
     * @param settingsValues the current values of the settings.
     * @param suggestedWords suggestedWords to use.
     */
    public void onUpdateTailBatchInputCompleted(final SettingsValues settingsValues,
            final SuggestedWords suggestedWords, final KeyboardSwitcher keyboardSwitcher) {
        if (settingsValues.mVbTyping.getSwipeTyping() && vbCommitSwipe(settingsValues, suggestedWords, keyboardSwitcher)) return; // vibeboard
        final String batchInputText = suggestedWords.isEmpty() ? null : suggestedWords.getWord(0);
        if (TextUtils.isEmpty(batchInputText)) {
            return;
        }
        mConnection.beginBatchEdit();
        if (SpaceState.PHANTOM == mSpaceState) {
            insertAutomaticSpaceIfOptionsAndTextAllow(settingsValues);
            mSpaceState = SpaceState.NONE;
        }
        mWordComposer.setBatchInputWord(batchInputText);
        enterInlineEmojiSearchIfNeeded(batchInputText.codePointAt(0), settingsValues);
        setComposingTextInternal(batchInputText, 1);
        mConnection.endBatchEdit();
        // Space state must be updated before calling updateShiftState
        if (settingsValues.mAutospaceAfterGestureTyping)
            mSpaceState = SpaceState.PHANTOM;
        keyboardSwitcher.updateShiftState(getCurrentAutoCapsState(settingsValues), getCurrentRecapitalizeState());

        if (isInlineEmojiSearchAction()) {
            searchForEmojiInline(SuggestedWords.NOT_A_SEQUENCE_NUMBER, mLatinIME::setSuggestions);
        }
    }

    /**
     * Commit the typed string to the editor.
     * <p>
     * This is typically called when we should commit the currently composing word without applying
     * auto-correction to it. Typically, we come here upon pressing a separator when the keyboard
     * is configured to not do auto-correction at all (because of the settings or the properties of
     * the editor). In this case, `separatorString' is set to the separator that was pressed.
     * We also come here in a variety of cases with external user action. For example, when the
     * cursor is moved while there is a composition, or when the keyboard is closed, or when the
     * user presses the Send button for an SMS, we don't auto-correct as that would be unexpected.
     * In this case, `separatorString' is set to NOT_A_SEPARATOR.
     *
     * @param settingsValues the current values of the settings.
     * @param separatorString the separator that's causing the commit, or NOT_A_SEPARATOR if none.
     */
    public void commitTyped(SettingsValues settingsValues, String separatorString) {
        if (!mWordComposer.isComposingWord()) return;
        String typedWord = mWordComposer.getTypedWord();
        if (typedWord.length() > 0) {
            boolean isBatchMode = mWordComposer.isBatchMode();
            commitChosenWord(settingsValues, typedWord, null, LastComposedWord.COMMIT_TYPE_USER_TYPED_WORD, separatorString);
            StatsUtils.onWordCommitUserTyped(typedWord, isBatchMode);
        }
    }

    /**
     * Commit the current auto-correction.
     * <p>
     * This will commit the best guess of the keyboard regarding what the user meant by typing
     * the currently composing word. The IME computes suggestions and assigns a confidence score
     * to each of them; when it's confident enough in one suggestion, it replaces the typed string
     * by this suggestion at commit time. When it's not confident enough, or when it has no
     * suggestions, or when the settings or environment does not allow for auto-correction, then
     * this method just commits the typed string.
     * Note that if suggestions are currently being computed in the background, this method will
     * block until the computation returns. This is necessary for consistency (it would be very
     * strange if pressing space would commit a different word depending on how fast you press).
     *
     * @param settingsValues the current value of the settings.
     * @param separator the separator that's causing the commit to happen.
     */
    private void commitCurrentAutoCorrection(SettingsValues settingsValues, String separator, LatinIME.UIHandler handler) {
        // Complete any pending suggestions query first
        if (handler.hasPendingUpdateSuggestions()) {
            handler.cancelUpdateSuggestionStrip();
            // To know the input style here, we should retrieve the in-flight "update suggestions"
            // message and read its arg1 member here. However, the Handler class does not let
            // us retrieve this message, so we can't do that. But in fact, we notice that
            // we only ever come here when the input style was typing. In the case of batch
            // input, we update the suggestions synchronously when the tail batch comes. Likewise
            // for application-specified completions. As for recorrections, we never auto-correct,
            // so we don't come here either. Hence, the input style is necessarily
            // INPUT_STYLE_TYPING.
            performUpdateSuggestionStripSync(settingsValues, InputStyle.TYPING);
        }
        // vibeboard: with the word decoder deciding, the word that is committed must be its decision for the complete typed word, however soon this key follows the last letter. The
        // suggestions of the last letters are computed after a delay, on another thread, and the synchronous update above waits for them at most GET_SUGGESTED_WORDS_TIMEOUT; if there is no
        // decision for exactly this word and its taps (pending update dropped, timed out, a tap linked late) it is computed here, now (a few ms), never taken from an older word.
        if (settingsValues.mVbTyping.getDecoderCorrects() && mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed()
                && dev.vibeboard.shadow.LiveDecoder.INSTANCE.staleFor(mWordComposer.getTypedWord())) {
            vbRecomputeAtCommit(settingsValues);
        }
        // vibeboard: the cascade. The model's answer for this word is used if it is there, or waited for, at most the budget (default 40 ms, the one place where typing waits for the model);
        // then the decoder's own decision stands. The suggestions are computed again only if an answer has come that no decision used yet.
        if (settingsValues.mVbTyping.getDecoderCorrects() && settingsValues.mVbTyping.getDecoderCascade() && mWordComposer.isComposingWord() && !mWordComposer.isBatchMode()
                && dev.vibeboard.shadow.CascadeLive.INSTANCE.beforeCommit(mWordComposer.getTypedWord(), settingsValues.mVbTyping.getCascadeWaitMs(), () -> vbCascadeContext(mWordComposer.getTypedWord()))) {
            performUpdateSuggestionStripSync(settingsValues, InputStyle.TYPING);
        }
        SuggestedWordInfo autoCorrectionOrNull = mWordComposer.getAutoCorrectionOrNull();
        // vibeboard: missing spaces (dev.vibeboard.shadow.SpaceRepair): with the keyboard's own corrector acting, a token the decoder reads as two to four words
        // (a tap meant for the space bar landed on a letter, or a space was never tapped) is committed as those words, like an autocorrection; it only reads a decode made off this thread
        if (!settingsValues.mVbTyping.getDecoderCorrects() && mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed() && !mWordComposer.isVbHandle()
                && !mWordComposer.isCursorFrontOrMiddleOfComposingWord() && !settingsValues.mIncognitoModeEnabled) {
            final String vbSplit = dev.vibeboard.shadow.SpaceRepair.atCommit(mWordComposer.getTypedWord(),
                    autoCorrectionOrNull != null ? autoCorrectionOrNull.getWord() : null,
                    settingsValues.mVbTyping.getAutoIActive() && "en".equals(mDictionaryFacilitator.getMainLocale().getLanguage()));
            if (vbSplit != null && (autoCorrectionOrNull == null || !vbSplit.equals(autoCorrectionOrNull.getWord())))
                autoCorrectionOrNull = dev.vibeboard.typing.VbDecoderStrip.INSTANCE.correction(vbSplit);
        }
        String typedWord = mWordComposer.getTypedWord();
        String stringToCommit = (autoCorrectionOrNull != null) ? autoCorrectionOrNull.getWord() : typedWord;
        // vibeboard: a word the user kept after a sign (/test) is not corrected away, whichever corrector acted
        if (autoCorrectionOrNull != null && !mWordComposer.isVbHandle() && mWordComposer.getVbHandleKind() != dev.vibeboard.typing.Handles.NONE
                && mWordComposer.getVbHandlePrefix() != null && !mWordComposer.isBatchMode() && !typedWord.isEmpty()
                && dev.vibeboard.personal.VbPersonal.tokenKnown(mWordComposer.getVbHandleKind(), (mWordComposer.getVbHandlePrefix() + typedWord).toLowerCase())) {
            autoCorrectionOrNull = null;
            stringToCommit = typedWord;
        }
        // vibeboard: stray spaces (dev.vibeboard.shadow.StrayJoin): the token before the Space in front of this word and this word read as ONE word with a stray
        // Space tap between them, by the decoder's score, whichever corrector acts: both are replaced by it like an autocorrection (the composing region is
        // widened over the token and its Space); the strip restores the two tokens after Backspace re-opens the word, as for a split
        String vbJoinTyped = null;
        if (mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() && !mWordComposer.isResumed() && !mWordComposer.isVbHandle()
                && !mWordComposer.isCursorFrontOrMiddleOfComposingWord() && !settingsValues.mIncognitoModeEnabled) {
            final CharSequence vbBefore = mConnection.getTextBeforeCursor(typedWord.length() + 64, 0);
            final String vbBeforeWord = vbBefore != null && vbBefore.toString().endsWith(typedWord) ? vbBefore.toString().substring(0, vbBefore.length() - typedWord.length()) : null;
            final String vbJoin = dev.vibeboard.shadow.StrayJoin.atCommit(typedWord, stringToCommit, vbBeforeWord);
            final int vbPrefix = vbJoin == null ? 0 : dev.vibeboard.shadow.StrayJoin.lastPrefixLength();
            if (vbJoin != null && vbPrefix > 0 && vbBeforeWord.length() >= vbPrefix) {
                final int vbEnd = mConnection.getExpectedSelectionStart();
                mConnection.setComposingRegion(vbEnd - typedWord.length() - vbPrefix, vbEnd);
                vbJoinTyped = vbBeforeWord.substring(vbBeforeWord.length() - vbPrefix) + typedWord;
                stringToCommit = vbJoin;
                autoCorrectionOrNull = dev.vibeboard.typing.VbDecoderStrip.INSTANCE.correction(vbJoin);
            }
        }
        if (autoCorrectionOrNull != null && mWordComposer.isVbHandle() && !typedWord.equals(stringToCommit)) VbCollect.countOnly(mWordComposer.getVbHandleKind() == '#' ? "hashtags.corrected" : "handles.corrected"); // vibeboard: toward a handle typed before
        boolean isBatchMode = mWordComposer.isBatchMode();
        if (dev.vibeboard.inspect.DecisionInspector.on) dev.vibeboard.inspect.DecisionInspector.committed(typedWord, stringToCommit); // vibeboard: the decision inspector
        mVbWordMemory.joinTyped = vbJoinTyped;
        try {
            commitChosenWord(settingsValues, stringToCommit, autoCorrectionOrNull, LastComposedWord.COMMIT_TYPE_DECIDED_WORD, separator);
        } finally { mVbWordMemory.joinTyped = null; }
        // vibeboard: a join is not reverted by Backspace (that would put back only this word's typed string): the strip restores both tokens
        if (vbJoinTyped != null) mLastComposedWord = LastComposedWord.NOT_A_COMPOSED_WORD;
        if (!typedWord.equals(stringToCommit)) {
            // This will make the correction flash for a short while as a visual clue
            // to the user that auto-correction happened. It has no other effect; in particular
            // note that this won't affect the text inside the text field AT ALL: it only makes
            // the segment of text starting at the supplied index and running for the length
            // of the auto-correction flash. At this moment, the "typedWord" argument is
            // ignored by TextView.
            mConnection.commitCorrection(new CorrectionInfo(mConnection.getExpectedSelectionEnd() - stringToCommit.length(),
                    typedWord, stringToCommit));
            String prevWordsContext = (autoCorrectionOrNull != null)
                    ? autoCorrectionOrNull.getPrevWordsContext()
                    : "";
            StatsUtils.onAutoCorrection(typedWord, stringToCommit, isBatchMode, mDictionaryFacilitator, prevWordsContext);
            StatsUtils.onWordCommitAutoCorrect(stringToCommit, isBatchMode);
        } else {
            StatsUtils.onWordCommitUserTyped(stringToCommit, isBatchMode);
        }
    }

    // vibeboard: learned capitals watch the committed word where the history dictionary would learn it (never in password, incognito or
    // no-learning fields, with personalized dictionaries off, for gestures, or when the word is committed only because the user left it)
    private void vbLearnCapitals(final SettingsValues settingsValues, final String chosenWord, final int commitType, final String separatorString) {
        if (!settingsValues.mVbTyping.getLearnedCapitals() || !mWordComposer.isComposingWord() || mWordComposer.isBatchMode()
                || !settingsValues.needsToLookupSuggestions() || settingsValues.mIncognitoModeEnabled || !settingsValues.mUsePersonalizedDicts
                || mConnection.hasSlowInputConnection()
                || (commitType == LastComposedWord.COMMIT_TYPE_USER_TYPED_WORD && LastComposedWord.NOT_A_SEPARATOR.equals(separatorString))) return;
        final SpacingAndPunctuations sp = settingsValues.mSpacingAndPunctuations;
        dev.vibeboard.typing.LearnedCapitals.onCommit(settingsValues.mVbTyping,
                StringUtilsKt.stripTrailingSeparatorsAndConnectors(chosenWord, sp),
                StringUtilsKt.stripTrailingSeparatorsAndConnectors(mWordComposer.getTypedWord(), sp),
                mWordComposer.getCapitalizedMode(), n -> mConnection.getTextBeforeCursor(n, 0));
    }

    // vibeboard: learned corrections follow every typed word that is committed (dev.vibeboard.typing.LearnedCorrections decides where it may learn)
    private void vbLearnCorrections(final SettingsValues settingsValues, final String chosenWord, final int commitType) {
        if (commitType == LastComposedWord.COMMIT_TYPE_MANUAL_PICK && mWordComposer.isComposingWord() && dev.vibeboard.typing.VbComplete.isPlaced(mWordComposer.getTypedWord(), chosenWord)) return; // a completion is no correction
        if (!mWordComposer.isComposingWord() || mWordComposer.isBatchMode()) return;
        try {
            final SpacingAndPunctuations sp = settingsValues.mSpacingAndPunctuations;
            final boolean pick = commitType == LastComposedWord.COMMIT_TYPE_MANUAL_PICK;
            final String pending = pick && mSuggestedWords.getWillAutoCorrect() && mSuggestedWords.size() > 1 ? mSuggestedWords.getWord(1) : null;
            final boolean start = mConnection.getNgramContextFromNthPreviousWord(sp, 2).isBeginningOfSentenceContext();
            dev.vibeboard.typing.LearnedCorrections.onCommit(settingsValues,
                    StringUtilsKt.stripTrailingSeparatorsAndConnectors(mWordComposer.getTypedWord(), sp),
                    StringUtilsKt.stripTrailingSeparatorsAndConnectors(chosenWord, sp), pick, pending, start, n -> mConnection.getTextBeforeCursor(n, 0), n -> mConnection.getTextAfterCursor(n, 0));
        } catch (final Throwable ignored) { }
    }

    /**
     * Commits the chosen word to the text field and saves it for later retrieval.
     *
     * @param settingsValues the current values of the settings.
     * @param chosenWord the word we want to commit.
     * @param chosenWordInfo SuggestedWordInfo with the word we want to commit.
     * @param commitType the type of the commit, as one of LastComposedWord.COMMIT_TYPE_*
     * @param separatorString the separator that's causing the commit, or NOT_A_SEPARATOR if none.
     */
    private void commitChosenWord(SettingsValues settingsValues, String chosenWord,
                                  @Nullable SuggestedWordInfo chosenWordInfo, int commitType, String separatorString) {
        mVbCommitSeparator = separatorString; // vibeboard: whether a handle ends with this commit
        mVbWordMemory.onCommit(settingsValues, chosenWord, chosenWordInfo, commitType, mWordComposer, mSuggestedWords, mConnection); // vibeboard
        dev.vibeboard.glue.LlmGlue.onCommit(mWordComposer.isComposingWord() && !mWordComposer.isBatchMode() ? mWordComposer.getTypedWord() : "", n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard: not for a gesture word
        vbLearnCapitals(settingsValues, chosenWord, commitType, separatorString); // vibeboard
        vbLearnCorrections(settingsValues, chosenWord, commitType); // vibeboard
        long startTimeMillis = 0;
        if (DebugFlags.DEBUG_ENABLED) {
            startTimeMillis = SystemClock.elapsedRealtime();
            Log.d(TAG, "commitChosenWord() : [" + chosenWord + "]");
        }
        // essentially reverted https://github.com/lineageos/android_packages_inputmethods_LatinIME/commit/ee6de1466bc98e27bd414c9a7451f2aee3f9e721
        // can't find any drawback (performance, neither when setting nor when reading)
        final CharSequence chosenWordWithSuggestions = getTextWithSuggestionSpan(mLatinIME, chosenWord,
                mSuggestedWords, getDictionaryFacilitatorLocale());
        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "commitChosenWord() : " + runTimeMillis + " ms to run "
                    + "SuggestionSpanUtils.getTextWithSuggestionSpan()");
            startTimeMillis = SystemClock.elapsedRealtime();
        }
        // When we are composing word, get n-gram context from the 2nd previous word because the
        // 1st previous word is the word to be committed. Otherwise get n-gram context from the 1st
        // previous word.
        final NgramContext ngramContext = mConnection.getNgramContextFromNthPreviousWord(
                settingsValues.mSpacingAndPunctuations, mWordComposer.isComposingWord() ? 2 : 1);
        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "commitChosenWord() : " + runTimeMillis + " ms to run "
                    + "Connection.getNgramContextFromNthPreviousWord()");
            Log.d(TAG, "commitChosenWord() : NgramContext = " + ngramContext);
            startTimeMillis = SystemClock.elapsedRealtime();
        }

        if (chosenWordInfo != null && chosenWordInfo.getWordToReplace() != null) {
            // we want to replace more than just the composing span
            mConnection.replaceTextAtCursor(chosenWordInfo.getWordToReplace(), chosenWordWithSuggestions, 1);
        } else
            mConnection.commitText(chosenWordWithSuggestions, 1);

        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "commitChosenWord() : " + runTimeMillis + " ms to run "
                    + "Connection.commitText");
            startTimeMillis = SystemClock.elapsedRealtime();
        }
        // Add the word to the user history dictionary
        performAdditionToUserHistoryDictionary(settingsValues, chosenWord, ngramContext);
        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "commitChosenWord() : " + runTimeMillis + " ms to run "
                    + "performAdditionToUserHistoryDictionary()");
            startTimeMillis = SystemClock.elapsedRealtime();
        }
        // TODO: figure out here if this is an auto-correct or if the best word is actually
        // what user typed. Note: currently this is done much later in
        // LastComposedWord#didCommitTypedWord by string equality of the remembered
        // strings.
        dev.vibeboard.swipe.SwipeTyping.wordCommitted(chosenWord, mWordComposer.isBatchMode()); // vibeboard: a deleted swipe's row learns what came in its place
        VbCollect.onCommit(mWordComposer.isComposingWord() ? mWordComposer.getTypedWord() : "", chosenWord, commitType, // vibeboard
                separatorString, chosenWordInfo, mSuggestedWords, mWordComposer.isBatchMode());
        dev.vibeboard.shadow.PrevCheck.afterCommit(chosenWord, n -> mConnection.getTextBeforeCursor(n, 0)); // vibeboard: shadow right-context check of the word before (lowest model priority, nothing visible)
        dev.vibeboard.predict.VbPredict.onWordCommitted(chosenWord); // vibeboard: the previous-message shadow comparison (numbers only)
        mLastComposedWord = mWordComposer.commitWord(commitType, chosenWord, separatorString, ngramContext);
        if (DebugFlags.DEBUG_ENABLED) {
            long runTimeMillis = SystemClock.elapsedRealtime() - startTimeMillis;
            Log.d(TAG, "commitChosenWord() : " + runTimeMillis + " ms to run "
                    + "WordComposer.commitWord()");
        }
    }

    /**
     *  Wraps the selected text into the codepoints. If the same codepoints are
     *  already present before and after the selection, they are removed instead.
     *  (unfortunately Android long-press selection may select one of those codepoints, so unwrap may not work well)
     */
    private void wrapSelection(final int start, final int end) {
        final CharSequence selected = mConnection.getSelectedText(0);
        if (mConnection.getCodePointBeforeCursor() == start) {
            // maybe we want to revert it
            final CharSequence afterCursor = mConnection.getTextAfterCursor(1, 0);
            if (afterCursor.length() > 0 && afterCursor.charAt(0) == end) {
                mConnection.setSelection(mConnection.getExpectedSelectionStart() - 1, mConnection.getExpectedSelectionEnd() + 1);
                mConnection.commitText(selected, 1);
                return;
            }
        }
        mConnection.commitText(StringUtils.newSingleCodePointString(start) + selected + StringUtils.newSingleCodePointString(end), 1);
    }

    /**
     * Retry resetting caches in the rich input connection.
     * <p>
     * When the editor can't be accessed we can't reset the caches, so we schedule a retry.
     * This method handles the retry, and re-schedules a new retry if we still can't access.
     * We only retry up to 5 times before giving up.
     *
     * @param tryResumeSuggestions Whether we should resume suggestions or not.
     * @param remainingTries How many times we may try again before giving up.
     * @return whether true if the caches were successfully reset, false otherwise.
     */
    /** vibeboard: after the immediate retries (they all run within a few milliseconds, so an editor that is busy for longer fails them all) slower ones follow:
     *  step 1..VB_SLOW_STEPS, delays in LatinIME.UIHandler.postResetCachesSlow. Until one succeeds the cursor is unknown and no suggestions are shown. */
    public static final int VB_SLOW_STEPS = 9;
    public boolean retryResetCachesAndReturnSuccess(final boolean tryResumeSuggestions,
            final int remainingTries, final LatinIME.UIHandler handler) {
        if (remainingTries < 0 && mConnection.isCursorPositionKnown()) return false; // a key already read the field (vbRelearnCursor): nothing to retry
        final boolean shouldFinishComposition = mConnection.hasSelection()
                || !mConnection.isCursorPositionKnown();
        if (!mConnection.resetCachesUponCursorMoveAndReturnSuccess(
                mConnection.vbRetrySelStart(), mConnection.vbRetrySelEnd(), // vibeboard: not -1 when the first attempt failed
                shouldFinishComposition)) {
            if (0 < remainingTries) {
                handler.postResetCaches(tryResumeSuggestions, remainingTries - 1);
                return false;
            }
            final int step = remainingTries == 0 ? 1 : -remainingTries + 1; // vibeboard: the next slow try, each later than the one before
            if (step < VB_SLOW_STEPS) {
                dev.vibeboard.typing.EditorTrace.callback("retry-slow", "step=" + step);
                handler.postResetCachesSlow(tryResumeSuggestions, step);
                return false;
            }
            // out of tries: stop waiting, but still return true as we need to perform other tasks (for example, loading the keyboard).
        }
        mConnection.tryFixIncorrectCursorPosition();
        if (tryResumeSuggestions && mConnection.isCursorPositionKnown() && !mVbHeldBackspace.getActive()) {
            handler.postResumeSuggestions(true /* shouldDelay */);
        }
        return true;
    }

    void getSuggestedWords(InputStyle inputStyle, int sequenceNumber, OnGetSuggestedWordsCallback callback) {
        getSuggestedWords(inputStyle, null, sequenceNumber, callback);
    }

    void getSuggestedWords(InputStyle inputStyle, @Nullable TextAtCursor textAtCursor, int sequenceNumber, OnGetSuggestedWordsCallback callback) {
        Keyboard keyboard = KeyboardSwitcher.getInstance().getKeyboard();
        if (keyboard == null) {
            callback.onGetSuggestedWords(SuggestedWords.getEmptyInstance());
            return;
        }
        if (inputStyle != InputStyle.UPDATE_BATCH && inputStyle != InputStyle.TAIL_BATCH
                        && isInlineEmojiSearchAction()) {
            searchForEmojiInline(sequenceNumber, callback);
            return;
        }
        vbUpdateSearching(Settings.getValues()); // vibeboard
        // vibeboard: keep showing the remembered suggestions of a word resumed from the word memory until it is edited
        final SuggestedWords remembered = mVbWordMemory.suggestionsToKeep(mWordComposer);
        if (remembered != null) {
            callback.onGetSuggestedWords(remembered);
            return;
        }
        final SettingsValues settingsValues = Settings.getValues();
        mWordComposer.adviseCapitalizedModeBeforeFetchingSuggestions(
                getActualCapsMode(settingsValues, KeyboardSwitcher.getInstance().getKeyboardCapsMode()));
        try {
            final long vbStart = System.nanoTime(); // vibeboard
            final String vbTyped = mWordComposer.getTypedWord(); // vibeboard
            SuggestedWords suggestedWords = mSuggest.getSuggestedWords(
                    mWordComposer.copy(),
                    textAtCursor,
                    getNgramContextFromNthPreviousWordForSuggestion(
                        settingsValues.mSpacingAndPunctuations,
                        // Get the word on which we should search the bigrams. If we are composing
                        // a word, it's whatever is *before* the half-committed word in the buffer,
                        // hence 2; if we aren't, we should just skip whitespace if any, so 1.
                        mWordComposer.isComposingWord() ? 2 : 1),
                    keyboard,
                    settingsValues.mSettingsValuesForSuggestion,
                    vbAutoCorrectEnabled(settingsValues), // vibeboard
                    inputStyle, sequenceNumber);
            final long vbEvent = VbCollect.onSuggestions(suggestedWords, vbTyped, (System.nanoTime() - vbStart) / 1e6f); // vibeboard
            dev.vibeboard.glue.LlmGlue.onSuggestions(vbEvent, suggestedWords, vbTyped); // vibeboard
            callback.onGetSuggestedWords(suggestedWords);
        } catch (Exception e) {
            // better go without suggestions than have the keyboard crash
            Log.e(TAG, "Error fetching suggested words, using empty words instead", e);
            callback.onGetSuggestedWords(SuggestedWords.getEmptyInstance());
            KeyboardSwitcher.getInstance().showToast("Error getting suggestions", true);
        }
    }

    /**
     * Used as an injection point for each call of
     * {@link RichInputConnection#setComposingText(CharSequence, int)}.
     *
     * <p>Currently using this method is optional and you can still directly call
     * {@link RichInputConnection#setComposingText(CharSequence, int)}, but it is recommended to
     * use this method whenever possible.<p>
     * <p>TODO: Should we move this mechanism to {@link RichInputConnection}?</p>
     *
     * @param newComposingText the composing text to be set
     * @param newCursorPosition the new cursor position
     */
    private void setComposingTextInternal(final CharSequence newComposingText,
            final int newCursorPosition) {
        setComposingTextInternalWithBackgroundColor(newComposingText, newCursorPosition,
                Color.TRANSPARENT, newComposingText.length());
    }

    /**
     * Equivalent to {@link #setComposingTextInternal(CharSequence, int)} except that this method
     * allows to set {@link BackgroundColorSpan} to the composing text with the given color.
     *
     * <p>TODO: Currently the background color is exclusive with the black underline, which is
     * automatically added by the framework. We need to change the framework if we need to have both
     * of them at the same time.</p>
     * <p>TODO: Should we move this method to {@link RichInputConnection}?</p>
     *
     * @param newComposingText the composing text to be set
     * @param newCursorPosition the new cursor position
     * @param backgroundColor the background color to be set to the composing text. Set
     * {@link Color#TRANSPARENT} to disable the background color.
     * @param coloredTextLength the length of text, in Java chars, which should be rendered with
     * the given background color.
     */
    private void setComposingTextInternalWithBackgroundColor(final CharSequence newComposingText,
            final int newCursorPosition, final int backgroundColor, final int coloredTextLength) {
        final CharSequence composingTextToBeSet;
        if (backgroundColor == Color.TRANSPARENT) {
            composingTextToBeSet = newComposingText;
        } else {
            final SpannableString spannable = new SpannableString(newComposingText);
            final BackgroundColorSpan backgroundColorSpan = new BackgroundColorSpan(backgroundColor);
            final int spanLength = Math.min(coloredTextLength, spannable.length());
            spannable.setSpan(backgroundColorSpan, 0, spanLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE | Spanned.SPAN_COMPOSING);
            composingTextToBeSet = spannable;
        }
        if (!mConnection.setComposingText(composingTextToBeSet, newCursorPosition))
            // inconsistency in set and found composing text, better cancel composing (should be restarted automatically)
            mWordComposer.reset();
    }

    /**
     * Gets an object allowing private IME commands to be sent to the
     * underlying editor.
     * @return An object for sending private commands to the underlying editor.
     */
    public PrivateCommandPerformer getPrivateCommandPerformer() {
        return mConnection;
    }

    /**
     * Gets the expected index of the first char of the composing span within the editor's text.
     * Returns a negative value in case there appears to be no valid composing span.
     *
     * @see #getComposingLength()
     * @see RichInputConnection#hasSelection()
     * @see RichInputConnection#isCursorPositionKnown()
     * @see RichInputConnection#getExpectedSelectionStart()
     * @see RichInputConnection#getExpectedSelectionEnd()
     * @return The expected index in Java chars of the first char of the composing span.
     */
    // TODO: try and see if we can get rid of this method. Ideally the users of this class should
    // never need to know this.
    public int getComposingStart() {
        if (!mConnection.isCursorPositionKnown() || mConnection.hasSelection()) {
            return -1;
        }
        return mConnection.getExpectedSelectionStart() - mWordComposer.size();
    }

    /**
     * Gets the expected length in Java chars of the composing span.
     * May be 0 if there is no valid composing span.
     * @see #getComposingStart()
     * @return The expected length of the composing span.
     */
    // TODO: try and see if we can get rid of this method. Ideally the users of this class should
    // never need to know this.
    public int getComposingLength() {
        return mWordComposer.size();
    }

    private void paste(String packageName) {
        // some apps ignore KeyEvent.KEYCODE_PASTE, other apps ignore CRTL+V
        // we try to deal with this by committing the text if the clipboard content is simply text,
        // and use KeyEvent.KEYCODE_PASTE otherwise except for apps that are known to ignore it
        String primaryClip = mLatinIME.getClipboardHistoryManager().getPrimaryClipIfText();
        if (primaryClip != null) {
            mConnection.commitText(primaryClip, 1);
            return;
        }
        Log.d(TAG, "pasting non-text content");
        if (AppWorkarounds.INSTANCE.doesntCareAboutKeycodePaste(packageName) || Build.VERSION.SDK_INT < Build.VERSION_CODES.N)
            sendDownUpKeyEventWithMetaState(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON);
        else sendDownUpKeyEvent(KeyEvent.KEYCODE_PASTE);
    }

    private void enterInlineEmojiSearchIfNeeded(int codePoint, SettingsValues settingsValues) {
        if (mEmojiDictionaryFacilitator == null || isInlineEmojiSearchAction()) {
            return;
        }

        if (isStartOfInlineEmojiSearch(codePoint, mConnection.getCodePointBeforeCursor(), mConnection.getCharBeforeBeforeCursor(),
                                       settingsValues)) {
            if (mWordComposer.isBatchMode())
                // when entering inline emoji search with glide typing, the action is not set when the word is added
                // this means we don't detect inline search mode, so we remove to word now
                BackgroundGatheringCache.INSTANCE.removeLast(mWordComposer.getTypedWord());
            setInlineEmojiSearchAction(true);
        }
    }

    private void updateInlineEmojiSearch() {
        setInlineEmojiSearchAction(getInlineEmojiSearchString() != null);
    }

    private void setInlineEmojiSearchAction(boolean on) {
        if (on != isInlineEmojiSearchAction()) {
            KeyboardSwitcher.getInstance().loadKeyboard(mLatinIME.getCurrentInputEditorInfo(), Settings.getValues(),
                            mLatinIME.getCurrentAutoCapsState(), mLatinIME.getCurrentRecapitalizeState(),
                            on? new KeyboardLayoutSet.InternalAction(KeyCode.INLINE_EMOJI_SEARCH_DONE,"!icon/close_history") : null);
        }
    }

    private static boolean isInlineEmojiSearchAction() {
        var keyboard = KeyboardSwitcher.getInstance().getKeyboard();
        var internalAction = keyboard != null ? keyboard.mId.getInternalAction() : null;
        return internalAction != null && internalAction.getCode() == KeyCode.INLINE_EMOJI_SEARCH_DONE;
    }

    private void searchForEmojiInline(int sequenceNumber, OnGetSuggestedWordsCallback callback) {
        var input = getInlineEmojiSearchString();
        if (StringUtils.isEmpty(input)) {
            callback.onGetSuggestedWords(SuggestedWords.getEmptyInstance());
            return;
        }

        var suggestions = mEmojiDictionaryFacilitator.getSuggestions(StringUtilsKt.splitOnWhitespace(input));
        if (suggestions.isEmpty()) {
            callback.onGetSuggestedWords(SuggestedWords.getEmptyInstance());
            return;
        }

        var typedWordInfo = new SuggestedWordInfo(input, "", SuggestedWordInfo.MAX_SCORE, SuggestedWordInfo.KIND_TYPED,
                                 Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE, null);
        var suggestedWordInfos = new ArrayList<SuggestedWordInfo>(suggestions.size() + 1);
        suggestedWordInfos.add(typedWordInfo);
        for (var suggestion: suggestions) {
            if (suggestion.isEmoji()) {
                Suggest.addDebugInfo(suggestion, input);
                suggestedWordInfos.add(Suggest.useDefaultEmojiSkinTone(suggestion));
            }
        }
        callback.onGetSuggestedWords(new SuggestedWords(suggestedWordInfos, suggestions.getRawSuggestions(), typedWordInfo,
                                     false, false, false, InputStyle.TYPING, sequenceNumber));
    }

    private void deleteTextReplacedByEmoji() {
        mConnection.finishComposingText();
        var inlineEmojiSearchString = getInlineEmojiSearchString();
        if (inlineEmojiSearchString != null) {
            mConnection.deleteTextBeforeCursor(inlineEmojiSearchString.length() + 1);
        } else {
            Log.e("inlineEmojiSearch", "Inconsistent state - inlineEmojiSearchString is null");
        }
    }

    private String getInlineEmojiSearchString() {
        if (mEmojiDictionaryFacilitator == null) {
            return null;
        }

        return getInlineEmojiSearchString(mConnection.getTextBeforeCursor(50, 0));
    }

    /**
     * Gets the inline emoji search string. Rules:
     * - string starts with last colon before the cursor
     * - the character before the colon has to be non-word, non-digit
     * - the character after the colon has to be non-space
     * - the string cannot contain newlines
     * <p>
     * Public for testing.
     */
    public static String getInlineEmojiSearchString(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null) {
            return null;
        }

        var text = textBeforeCursor.toString();
        var markerIndex = text.lastIndexOf(INLINE_EMOJI_SEARCH_MARKER);
        if (markerIndex < 0 || text.length() < markerIndex + 2) {
            return null;
        }

        if (markerIndex > 0 && ! isValidInlineEmojiSearchPreviousChar(text.codePointAt(markerIndex - 1), Settings.getValues())) {
            return null;
        }

        if (Character.isWhitespace(text.codePointAt(markerIndex + 1))) {
            return null;
        }

        if (text.indexOf('\n', markerIndex + 2) >= 0) {
            return null;
        }

        return text.substring(markerIndex + 1);
    }

    // public for testing
    public static boolean isStartOfInlineEmojiSearch(int codePoint, int codePointBeforeCursor, int charBeforeBeforeCursor,
                                                      SettingsValues settingsValues) {
        return codePointBeforeCursor == INLINE_EMOJI_SEARCH_MARKER && codePoint != INLINE_EMOJI_SEARCH_MARKER
                && ! Character.isWhitespace(codePoint) && isValidInlineEmojiSearchPreviousChar(charBeforeBeforeCursor, settingsValues);
    }

    private static boolean isValidInlineEmojiSearchPreviousChar(int charBeforeBeforeCursor, SettingsValues settingsValues) {
        return ! Character.isDigit(charBeforeBeforeCursor) && ! settingsValues.isWordCodePoint(charBeforeBeforeCursor);
    }

    public void updateEmojiDictionary(Locale locale) {
        if (Settings.getValues().mInlineEmojiSearch && Settings.getValues().needsToLookupSuggestions() && ! mLatinIME.isEmojiSearch()) {
            if (mEmojiDictionaryFacilitator == null || ! mEmojiDictionaryFacilitator.isForLocale(locale)) {
                closeEmojiDictionary();
                mEmojiDictionaryFacilitator = EmojiSearchActivity.createEmojiDictFacilitatorForCurrentSettings(mLatinIME);
            }
        } else {
            closeEmojiDictionary();
        }
    }

    private void closeEmojiDictionary() {
        if (mEmojiDictionaryFacilitator != null) {
            mEmojiDictionaryFacilitator.closeDictionaries();
            mEmojiDictionaryFacilitator = null;
        }
    }
}
