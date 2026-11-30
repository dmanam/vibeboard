/*
 * Copyright (C) 2012 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin;

import android.content.Context;
import android.media.AudioManager;
import android.os.Vibrator;
import android.view.HapticFeedbackConstants;
import android.view.View;

import helium314.keyboard.event.HapticEvent;
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode;
import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.settings.SettingsValues;

/**
 * This class gathers audio feedback and haptic feedback functions.
 * <p>
 * It offers a consistent and simple interface that allows LatinIME to forget about the
 * complexity of settings and the like.
 */
public final class AudioAndHapticFeedbackManager {
    private AudioManager mAudioManager;
    private Vibrator mVibrator;

    private SettingsValues mSettingsValues;
    private boolean mSoundOn;
    private boolean mDoNotDisturb;
    private java.lang.ref.WeakReference<View> mVbLastView = new java.lang.ref.WeakReference<>(null); // vibeboard: the keyboard's view of the last key haptic

    private static final AudioAndHapticFeedbackManager sInstance =
            new AudioAndHapticFeedbackManager();

    public static AudioAndHapticFeedbackManager getInstance() {
        return sInstance;
    }

    private AudioAndHapticFeedbackManager() {
        // Intentional empty constructor for singleton.
    }

    public static void init(final Context context) {
        sInstance.initInternal(context);
    }

    private void initInternal(final Context context) {
        mAudioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        mVibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        dev.vibeboard.feedback.VbHaptics.init(context); // vibeboard
    }

    public void performHapticAndAudioFeedback(
        final int code,
        final View viewToPerformHapticFeedbackOn,
        final HapticEvent hapticEvent
    ) {
        performHapticFeedback(viewToPerformHapticFeedbackOn, hapticEvent);
        performAudioFeedback(code, hapticEvent);
    }

    public boolean hasVibrator() {
        return mVibrator != null && mVibrator.hasVibrator();
    }

    public void vibrate(final long milliseconds) {
        if (mVibrator == null || milliseconds <= 0) {
            return;
        }
        mVibrator.vibrate(milliseconds);
    }

    private boolean reevaluateIfSoundIsOn() {
        if (mSettingsValues == null || !mSettingsValues.mSoundOn || mAudioManager == null || mDoNotDisturb) {
            return false;
        }
        return mAudioManager.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
    }

    public void performAudioFeedback(final int code, final HapticEvent hapticEvent) {
        // if mAudioManager is null, we can't play a sound anyway, so return
        if (mAudioManager == null) {
            return;
        }
        if (!mSoundOn) {
            return;
        }
        if (hapticEvent != HapticEvent.KEY_PRESS) {
            return;
        }
        final int sound = switch (code) {
            case KeyCode.DELETE -> AudioManager.FX_KEYPRESS_DELETE;
            case Constants.CODE_ENTER -> AudioManager.FX_KEYPRESS_RETURN;
            case Constants.CODE_SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR;
            default -> AudioManager.FX_KEYPRESS_STANDARD;
        };
        mAudioManager.playSoundEffect(sound, mSettingsValues.mKeypressSoundVolume);
    }

    public void performHapticFeedback(final View viewToPerformHapticFeedbackOn, final HapticEvent hapticEvent) {
        // vibeboard: the own switch and do-not-disturb come first; then the system's Keyboard vibration and Touch feedback switches (Android 15 and later, dev.vibeboard.feedback.HapticPolicy)
        final dev.vibeboard.feedback.HapticPolicy.Mode vbMode = vbHapticMode(mSettingsValues);
        if (vbMode == dev.vibeboard.feedback.HapticPolicy.Mode.NONE) {
            return;
        }
        if (hapticEvent == HapticEvent.NO_HAPTICS) {
            // Avoid surprises with the handling of HapticFeedbackConstants.NO_HAPTICS
            return;
        }
        if (vbMode == dev.vibeboard.feedback.HapticPolicy.Mode.SYSTEM) {
            // Touch feedback is off: the custom effects would be dropped by the system, so the system's standard keyboard haptic from the keyboard's own window is used
            if (viewToPerformHapticFeedbackOn != null) {
                mVbLastView = new java.lang.ref.WeakReference<>(viewToPerformHapticFeedbackOn);
                viewToPerformHapticFeedbackOn.performHapticFeedback(hapticEvent.feedbackConstant);
            }
            return;
        }
        // vibeboard: Lokey-style effects unless the classic style is selected
        if (dev.vibeboard.feedback.VbHaptics.perform(mSettingsValues.mVbHapticStyle, mSettingsValues.mVbHapticProfile, mSettingsValues.mVbHapticStrength, hapticEvent)) {
            return;
        }
        if (hapticEvent.allowCustomDuration && mSettingsValues.mKeypressVibrationDuration >= 0) {
            vibrate(mSettingsValues.mKeypressVibrationDuration);
            return;
        }
        // Go ahead with the system default
        if (viewToPerformHapticFeedbackOn != null) {
            viewToPerformHapticFeedbackOn.performHapticFeedback(
                    hapticEvent.feedbackConstant,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        }
    }

    // vibeboard: key-release haptic (Lokey's return haptics), same on/off and do-not-disturb rules as the key-down haptic
    public void performReleaseHaptic() {
        final SettingsValues sv = mSettingsValues;
        if (sv == null || !sv.mVbHapticRelease || vbHapticMode(sv) != dev.vibeboard.feedback.HapticPolicy.Mode.CUSTOM) { // vibeboard: the release haptic is a Vibeboard style: not with the system's standard haptic
            return;
        }
        dev.vibeboard.feedback.VbHaptics.performRelease(sv.mVbHapticStyle, sv.mVbHapticProfile, sv.mVbHapticStrength);
    }

    private dev.vibeboard.feedback.HapticPolicy.Mode vbHapticMode(final SettingsValues sv) {
        return dev.vibeboard.feedback.HapticPolicy.decide(android.os.Build.VERSION.SDK_INT, sv.mVibrateOn, mDoNotDisturb, sv.mVibrateInDndMode,
                dev.vibeboard.feedback.SystemHaptics.keyboardVibration(), dev.vibeboard.feedback.SystemHaptics.touchFeedback());
    }

    public void onSettingsChanged(final SettingsValues settingsValues) {
        mSettingsValues = settingsValues;
        mSoundOn = reevaluateIfSoundIsOn();
    }

    public void onRingerModeChanged(boolean doNotDisturb) {
        mDoNotDisturb = doNotDisturb;
        mSoundOn = reevaluateIfSoundIsOn();
    }
}
