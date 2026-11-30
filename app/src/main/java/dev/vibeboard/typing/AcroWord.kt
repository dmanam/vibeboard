// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.typing

import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.decode.AcronymLike
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.latin.CapsMode

/**
 * "Trust taps more in acronyms" (setting [PREF], on by default): the state of the word being typed that decides whether it is acronym-like
 * ([AcronymLike], docs/engine-decoder.md section 125), kept for the key decision at the next touch.
 *
 * [update] is called on the main thread after every key the input logic has handled, with the composing word as typed (case kept) and the shift state the word started in;
 * [kindAt] reads it at a touch together with the keyboard's shift state at that moment (the keyboard shows the shifted letters before the tap, so the tap's own Shift counts).
 * The setting only chooses whether the reduced context weight and the decoder's rule act ([trust]); the detection and its counters run either way, so that the
 * shadow counters of the same decisions exist while the setting is off.
 */
object AcroWord {
    const val PREF = "vb_acronym_trust"
    const val DEFAULT = true

    /** the setting (read from the preferences at the start of a field and when the screen changes it) */
    @Volatile @JvmField var trust = DEFAULT

    @Volatile private var prefix = ""
    @Volatile private var firstAuto = false
    @Volatile private var forced = false
    @Volatile private var learnedPrefix = false
    private var counted = false

    /** the composing word [typed] (as typed, "" when none or when the word is not one the keyboard typed itself: re-opened, batch) and the shift state [start] it started in */
    @JvmStatic fun update(typed: String?, start: CapsMode?) {
        val t = typed ?: ""
        prefix = t
        firstAuto = start == CapsMode.AUTO || start == CapsMode.AUTO_LOCKED
        forced = start == CapsMode.AUTO_LOCKED
        learnedPrefix = t.length >= AcronymLike.MIN_LEARNED_PREFIX && try { LearnedCapitals.model.hasAllCapsStartingWith(t.lowercase()) } catch (_: Throwable) { false }
        if (t.isEmpty()) { counted = false; suppressedDecoder = false; suppressedStock = false }
    }

    /** the shift state a keyboard shows */
    @JvmStatic fun shiftOf(keyboard: Keyboard): AcronymLike.Shift = when (keyboard.mId.element.capsMode) {
        CapsMode.MANUAL -> AcronymLike.Shift.MANUAL
        CapsMode.MANUAL_LOCKED -> AcronymLike.Shift.LOCKED
        CapsMode.AUTO, CapsMode.AUTO_LOCKED -> AcronymLike.Shift.AUTO
        else -> AcronymLike.Shift.NONE
    }

    /** the kind of acronym-like word a touch on [keyboard] now is in ([AcronymLike.Kind.NONE]: an ordinary word) */
    @JvmStatic fun kindAt(keyboard: Keyboard): AcronymLike.Kind = AcronymLike.atTap(prefix, firstAuto, forced, shiftOf(keyboard), learnedPrefix)

    /** the word is acronym-like by what was typed (for the decoder's and the autocorrection's rule at the Space), whatever the setting says */
    @JvmStatic fun typedWordIs(typed: String, start: CapsMode?): Boolean =
        AcronymLike.typedWord(typed, start == CapsMode.AUTO || start == CapsMode.AUTO_LOCKED, start == CapsMode.AUTO_LOCKED)

    private var suppressedDecoder = false
    private var suppressedStock = false

    /** a replacement of the acronym-like typed word was left out ([which]: "decoder" or "autocorrect"); counted once per word, as `acro.suppressed.WHICH` with the setting on, `acro.would_suppress.WHICH` (shadow) with it off */
    @JvmStatic fun suppressed(which: String) {
        if (which == "decoder") { if (suppressedDecoder) return; suppressedDecoder = true } else { if (suppressedStock) return; suppressedStock = true }
        VbCollect.countOnly((if (trust) Counters.SUPPRESSED else Counters.WOULD) + which)
    }

    /** a touch was decided in an acronym-like word of [kind]: counted once per word (acro.words_detected, and by kind) */
    @JvmStatic fun detected(kind: AcronymLike.Kind) {
        if (kind == AcronymLike.Kind.NONE || counted) return
        counted = true
        VbCollect.countOnly(Counters.WORDS_DETECTED); VbCollect.countOnly(Counters.WORDS_DETECTED + "." + Counters.kindName(kind))
    }

    /** the counters, numbers only (docs/engine-decoder.md section 125; the export lists them under touch.counters) */
    object Counters {
        const val WORDS_DETECTED = "acro.words_detected"
        /** labeled words with at least one acronym-like tap; `acro.words.CLASS`: by the word class of the labeling */
        const val WORDS = "acro.words"
        /** labeled taps in acronym-like words: `acro.taps`, `.wrong` (the key pressed was not the label), `.KIND` */
        const val TAPS = "acro.taps"
        /** taps where the reduced weight changed the decided key against the full one: `acro.differs.on|off.n|reduced_right|full_right|neither` (on: the setting is on, the reduced key was the decided one; off: shadow) */
        const val DIFFERS = "acro.differs."
        /** decoder replacements left out by the rule: `acro.suppressed.decoder|autocorrect` (setting on), `acro.would_suppress.decoder|autocorrect` (setting off, shadow) */
        const val SUPPRESSED = "acro.suppressed."
        const val WOULD = "acro.would_suppress."
        fun kindName(k: AcronymLike.Kind) = when (k) { AcronymLike.Kind.CAPS_LOCK -> "caps_lock"; AcronymLike.Kind.CAPITALS -> "capitals"; AcronymLike.Kind.LEARNED -> "learned"; else -> "none" }
    }

    /** the counters of one labeled tap (called by the statistics with the tap and its label; numbers only) */
    @JvmStatic fun onLabel(tap: dev.vibeboard.collect.Tap, target: Int, count: (String) -> Unit) {
        val info = tap.acroInfo
        if (info <= 0) return
        val kind = AcronymLike.Kind.values()[info and 3]
        if (kind == AcronymLike.Kind.NONE) return
        count(Counters.TAPS); count(Counters.TAPS + "." + Counters.kindName(kind))
        if (tap.code != target) count(Counters.TAPS + ".wrong")
        if (info and 8 != 0 && tap.acroAlt != dev.vibeboard.collect.Tap.NO_CODE) {
            val state = if (info and 4 != 0) "on." else "off."
            // the decided key is tap.code; the other rule's key is tap.acroAlt; which one is the reduced one depends on the setting
            val reducedKey = if (info and 4 != 0) tap.code else tap.acroAlt
            val fullKey = if (info and 4 != 0) tap.acroAlt else tap.code
            count(Counters.DIFFERS + state + "n")
            count(Counters.DIFFERS + state + when { reducedKey == target -> "reduced_right"; fullKey == target -> "full_right"; else -> "neither" })
        }
    }
}
