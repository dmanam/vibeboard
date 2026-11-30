// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.shadow

import dev.vibeboard.collect.TapsWhy
import dev.vibeboard.collect.Timing
import dev.vibeboard.collect.VbCollect
import dev.vibeboard.engine.decode.AssetLm
import dev.vibeboard.engine.decode.BkspTap
import dev.vibeboard.engine.decode.LiveParams
import dev.vibeboard.engine.decode.CaseUtil
import dev.vibeboard.engine.decode.CharModel
import dev.vibeboard.engine.decode.Compounds
import dev.vibeboard.engine.decode.LanguageModel
import dev.vibeboard.engine.decode.NgramAsset
import dev.vibeboard.engine.decode.Decoder
import dev.vibeboard.engine.decode.DecoderParams
import dev.vibeboard.engine.decode.Lexicon
import dev.vibeboard.engine.decode.SpellingModel
import dev.vibeboard.engine.decode.SpellingChannel
import dev.vibeboard.engine.decode.SpellEdit
import dev.vibeboard.engine.decode.UnigramLm
import dev.vibeboard.engine.decode.UserWords
import dev.vibeboard.engine.decode.KeyPrior
import dev.vibeboard.engine.decode.KeyPriorParams
import dev.vibeboard.engine.decode.SubtreeMass
import dev.vibeboard.engine.personal.PersonalLm

/**
 * What the word decoder decided for the composing token: [keep] the typed string, or replace it by [word] (one word, or two with a space when it
 * hypothesizes a hidden space); [alternatives] are its next-best words for the strip.
 */
class LiveDecision(val keep: Boolean, val word: String?, val alternatives: List<String>, /** the decoder's share for each alternative ([dev.vibeboard.engine.decode.DecodeResult.share]); empty: unknown */ val shares: List<Double> = emptyList()) {
    /** the alternatives (lower case) that keep their strip slot against a completion ([dev.vibeboard.engine.decode.CompletionRank.ALT_GUARD]) */
    fun guarded(): Set<String> = alternatives.filterIndexed { i, _ -> shares.getOrElse(i) { 0.0 } >= dev.vibeboard.engine.decode.CompletionRank.ALT_GUARD }.map { it.lowercase() }.toSet()
}

/** State of the bundled n-gram (logged as `ngram_status`). */
object NgramStatus {
    const val LOADED = 0
    const val MISSING = 1           // no asset in the app
    const val FAILED = 2            // the asset could not be read
    const val NOT_ENGLISH = 3       // another language: unigram only
    const val NOT_REQUESTED = 4     // the live decision is off, nothing was loaded
    const val LOADING = 5
}

/** Why the decoder did not make the live decision for a token (logged as `live_reason`); 0 means it did. */
object LiveWhy {
    const val DECIDED = 0
    const val OFF = 1               // the switch vb_decoder_corrects is off
    const val NO_LEXICON = 2
    const val NO_TAPS = 3           // nothing typed by taps in this token
    const val MISMATCH = 4          // the taps do not spell the text the suggestions were computed for
    const val RESUMED = 5           // a re-opened word
    const val NON_TAP = 6           // an apostrophe, popup letter or pasted text in the token
    const val THREAD = 7            // (not used any more: the taps are handed over by an immutable snapshot, from any thread)
    const val OTHER = 8             // an exception
    const val TOO_FEW_TAPS = 9
    const val LAYOUT = 10           // a layout without the 26 letters
    const val NOT_ELIGIBLE = 11     // autocorrection off in this field, a number, cursor inside the word, mostly capitals, digits where slips are not fixed
    const val NOT_ASKED = 12        // the suggestions of this token never asked
    const val COMMIT_STALE = 14     // at the commit there was no decision for the complete word and its taps, and computing it there did not give one either: the keyboard's own rules decided
    const val STOCK_EXPLICIT = 13   // the decoder kept the typed string, but the keyboard's dictionary has an explicit replacement (whitelist, shortcut) and it went through
}

/**
 * The decoder as the autocorrect decision (setting vb_decoder_corrects, experimental, off by default). Called by Suggest whenever suggestions for a
 * composing word are computed, which on the keyboard happens on its handler thread: the taps come from the collector's immutable snapshot, so
 * any thread may ask, and asks are serialized among themselves (the key path takes no lock). Unigram model of the phone lexicon, the live touch
 * model and the operating point the dev-text sweep gave for the unigram decoder (alpha 1.6, margin 3 nats, apostrophe margin 3). The result is
 * null, and the keyboard's own decision stands, whenever the token cannot be decoded; [LiveWhy] says why, and the reason is logged.
 */
object LiveDecoder {
    const val ALPHA = LiveParams.ALPHA
    /** with the unigram model (no asset) / with the n-gram: the language model of the n-gram is sharper, its false corrections are bought back by a larger margin */
    const val MARGIN = LiveParams.MARGIN
    const val MARGIN_NGRAM = LiveParams.MARGIN_NGRAM
    const val APOSTROPHE_MARGIN = LiveParams.APOSTROPHE_MARGIN
    /**
     * with the n-gram: the margin for replacing a typed string that is neither a lexicon word nor one of the user's words (DecoderParams.unknownMargin,
     * docs/engine-decoder.md section 21); the unigram fallback keeps [MARGIN] for every literal
     */
    const val UNKNOWN_MARGIN_NGRAM = LiveParams.UNKNOWN_MARGIN_NGRAM
    /**
     * Version of the decision rule (margins, touch weight, bonuses, the decoder's moves as far as they change decisions), logged with every would-be decision
     * (export decoder.rule_version, schema 16) so that exports which mix versions can be judged per version. Bump it whenever the live rule changes
     * (docs/engine-decoder.md section 21). 1: up to schema 15, one margin per language model; 2: the unknown-literal margin;
     * 3: learned corrections (section 24): a strong pair stands like an explicit replacement, a weaker one is a candidate with its prior;
     * 4: with the model's scores the decision is the mixture of touch, n-gram and model (CascadeRule.decide, section 25), not the model's own operating point.
     * 5: in the mixture what the user's own words add to the language-model score has its own weight (CascadeRule.MIX_USER, 0.5 instead of 0.2; section 33).
     * 6: the decoder reads a token as one to four words in one search (a space tap on a letter, or a space never tapped, as a word boundary), and multi-word readings
     * compete under the same decision rule as one-word readings (DecoderParams.maxWords, pOmitSpace; section "One to four words in one search").
     * 7: an omitted space costs ln 0.001 instead of ln 0.01 (a split by omissions alone needs strong evidence), and a word right after "@" is never
     * corrected or split (dev.vibeboard.typing.Handles).
     * 8: short words (section "Short words"): a token of one tap is decoded too ([MIN_TAPS] 1), the model is asked about words from two letters
     * (CascadeLive.MIN_LETTERS 2), and replacing a typed string of one or two letters needs an extra margin ([SHORT_MARGINS] in the decoder,
     * CascadeRule.SHORT_MARGINS in the mixture); a typed one-letter chat abbreviation (u, r, y, k, n, c, b) gets [CHAT_LETTER_BONUS].
     * 9: a handle (a word typed after "@") is corrected toward handles the user typed before (dev.vibeboard.shadow.HandleCorrect, section "Handles").
     * 10: hyphens (section "Hyphens"): a compound typed with hyphens is decided side by side (each side a word: its taps, candidates and protection; the
     * hyphens stay; every side known: kept as typed), in both correctors' modes; hyphenated dictionary words are candidates of every word ([P_OMIT_HYPHEN]);
     * and the plural or possessive of a learned acronym ("llms" -> "LLMs") is a learned form (dev.vibeboard.typing.LearnedCapitals.pluralOf).
     * 11: the mixture weights and the priming text belong to the installed model (dev.vibeboard.llm.ModelProfiles: the first model keeps 0.2 / 0.45, another
     * known model has its own fit, an unknown one generic weights; section "Another model"); nothing changes for the first model.
     * 12: swipes (docs/engine-swipe.md section 9): the model re-ranks the swipe decoder's best five with swipe weights of the installed model when its answer
     * comes within the wait; a long press and a word swipe exclude each other; a swipe that runs on to the space bar is cut back to its last letter.
     */
    /** 13: the decision weights learned on the phone (dev.vibeboard.collect.VbLearner) act when the switch vb_learned_weights is on (off by default; docs/engine-decoder.md, "Learned decision weights") */
    /** 14: stray spaces inside a word (docs/engine-decoder.md, section "Stray spaces: two tokens joined"): two tokens are joined over a Space tap inside a word when the joined reading beats the pair by a margin (switch vb_repair_stray_spaces) */
    /** 15: one touch model everywhere (section "One touch model everywhere"): the key decision has a width across and one up and down, the space bar's edge is inside the decision function, no context means a context term of zero */
    /** 16: slips (docs/engine-decoder.md, section "Slips"): the touch model gives a share of each letter's taps (generic 1 %) to its adjacent letters, so one tap's evidence against a neighbor saturates; the mixture's margin is 0.5 (was 0) */
    /** 17: stray spaces at a word's end (section "Stray spaces"): a second Space right after a token's Space may make the first Space tap the token's last letter */
    /** 18: learning with doubt (section "Learning with doubt"): a string no dictionary knows that looks like a slip counts half a use towards being known to the store, one the user fixes by hand more often than keeps is not protected, and HeliBoard's history no longer protects a string the store doubts */
    /** 19: the word before a comma, colon, semicolon, closing bracket or quote is the context of the next word (NgramContextUtils; before, a word after such a mark had no previous word; docs section 68) */
    /** 20: the space bar's learned edge inside the key decision function leaves the base rate out when a context prior is in play (docs section "The space bar's edge without the base rate") */
    /** 21: the word-end stray-space reading (rule 17) needs a lead of 4 nats, was 5 (docs section "Repairs": the lead histograms and the simulation, user-like stray geometry) */
    /** 22: the spelling channel (section "Spelling mistakes as edits of the channel"): misspellings are edits by letter and context, priced from public data (setting vb_spelling_channel) */
    /** 23: the model is asked about a lone letter where the decoder is unsure (6 nats; section "The model for one-letter words"): single letters typed as meant (variables, initials) stay, slips of a / I are still repaired */
    /** 24: a single Backspace tap inside a word may be read at the word's decision as a tap aimed at a letter, the letter it deleted restored (DecoderParams.pBkspLetter; acts only with the switch vb_bksp_missed_letter, off by default; docs section "A Backspace tap read as a missed letter") */
    /** 25: the spelling channel is a mixture: an extra letter is priced by the flat letter-blind model (a stray tap at any key, rate 0.03) plus the letter tables (rate 0.2), not the tables alone; an extra letter far from its neighbors costs no more than before the channel (docs section "The spelling channel as a mixture") */
    /** 26: Free keeps every key's middle (the key decision only: context lead capped, a core; docs section "Free keeps every key's middle"); 27: Balanced mode, Free uncapped again with a smooth reach (the key decision only) */
    /** 28: with the learned decision weights acting, a word of one or two letters needs the same margin as without them (the class margin plus the short margin; before, the class margin was left out: 2.5 / 1.0 instead of 3.0 / 1.5; docs section "Learner state across versions"); the cascade's unsure window for a literal of one or two letters sits on that same margin (CascadeRule.unsure took the class margin alone), so the model is asked about a slightly different set of short words; a word typed after a sign (/test) is protected from its second kept use or a restore, not from its first (VbPersonal.tokenKnown) */
    /** 29: the decoder's touch model takes its heavy tail from public taps (4 % x 4, was 4 % x 3) and its per-letter move rates use the letters and doubled letters per word of the public text (4.8 / 0.09, were 4.3 / 0.3) (docs section "Constants from public data") */
    /** 30: swipes only: the likelihood fitted for ranking, a speed-dependent tolerance, stray points and a second search pass when the first finds no word (docs/engine-swipe.md section 10); taps unchanged */
    /** 31: stray spaces: the join of two tokens needs 4 nats (LiveParams.JOIN_MARGIN, was 5); key targets with the touch tail start from (and their learners shrink toward) context weights 0.75 / 1.0 / 1.0 in Protected / Balanced / Free (were 0.5) (docs section "The constants against public typists") */
    /** 32: the number row by touch and Free with Balanced's limits at a word start (the key decision only); 33: "Trust taps more in acronyms" (vb_acronym_trust, on by default): a word typed as an acronym (two capitals typed with Shift, or Caps Lock) is kept by the word decoder unless the replacement is a learned all-capitals word or the typed string is far from any key-plausible reading ([dev.vibeboard.engine.decode.AcronymLike.mayReplace]); in the key decision the context weight is multiplied by [dev.vibeboard.engine.decode.AcronymLike.CONTEXT_FACTOR] there (docs section "Trust taps more in acronyms") */
    const val RULE_VERSION = 33
    /**
     * The first rule version whose word features (the decoder's touch and language-model terms of each reading against the typed string) are those of today:
     * the learner of the decision weights keeps statistics gathered under any version from here to [RULE_VERSION] (dev.vibeboard.collect.VbLearner.sameWordBasis).
     * Rules 26 and 27 changed only the key decision and 28 only the margin a decision takes, none of them the features. Rule 29 changed the
     * touch term only beyond about six spreads from a key and the edit prices by 0.1 to 0.2 nats: the same features, kept. Raise it to the new [RULE_VERSION]
     * when a change alters what the features mean (the decoder's touch model, the language-model terms, the candidate set the learner sees).
     */
    const val WORD_BASIS_SINCE = 25
    /** probability that the hyphen of a hyphenated dictionary word was not typed (DecoderParams.pOmitHyphen; section "Hyphens"; from the public-text simulation) */
    const val P_OMIT_HYPHEN = LiveParams.P_OMIT_HYPHEN
    /** Stray spaces (docs/engine-decoder.md, section "Stray spaces"): the prior of a Space tap inside a word that was not meant at all, and the margin a join needs */
    const val P_STRAY_SPACE = LiveParams.P_STRAY_SPACE
    const val JOIN_MARGIN = LiveParams.JOIN_MARGIN
    /** a word's end and two Space taps both meant (the double-space period): the prior against the first tap read as the word's last letter (section "Stray spaces") */
    const val P_DOUBLE_SPACE = LiveParams.P_DOUBLE_SPACE
    const val END_MARGIN = LiveParams.END_MARGIN
    const val BEAM = LiveParams.BEAM
    /** probability that a word has a mistake of spelling (not of the thumbs), see SpellingModel: raises the share of real misspellings that are corrected, and the false corrections, a little */
    const val SPELLING_RATE = LiveParams.SPELLING_RATE
    /** the spelling channel (dev.vibeboard.engine.decode.SpellingChannel, docs/engine-decoder.md section "Spelling mistakes as edits of the channel"), setting
     *  vb_spelling_channel (default off): on, misspellings are edits by letter and context priced from public data, an extra letter mixed with the flat model (rule 25); off, the flat model of [SPELLING_RATE] alone as before */
    const val PREF_SPELLING_CHANNEL = "vb_spelling_channel"
    const val DEFAULT_SPELLING_CHANNEL = false   // off by default (docs section 99): on public text it costs a little on plain words for about two points on real misspellings
    @Volatile @JvmStatic var spellingChannel = DEFAULT_SPELLING_CHANNEL
    /**
     * A Backspace tap read as a missed letter (DecoderParams.pBkspLetter, docs/engine-decoder.md section "A Backspace tap read as a missed letter"), setting
     * vb_bksp_missed_letter: on, a single Backspace tap inside a word may be read at the word's decision as a tap aimed at a letter (the letter it deleted
     * restored); off (default), the readings are computed in shadow and only counted ([dev.vibeboard.collect.BkspNote]).
     */
    const val PREF_BKSP_LETTER = "vb_bksp_missed_letter"
    const val DEFAULT_BKSP_LETTER = false
    @Volatile @JvmStatic var bkspLetter = DEFAULT_BKSP_LETTER
    /** the prior that a qualifying Backspace tap inside a word was aimed at a letter (section "A Backspace tap read as a missed letter": from geometry and public typing rates) */
    const val P_BKSP_LETTER = LiveParams.P_BKSP_LETTER
    /** the channel every decoder of the keyboard uses now (null: the flat model) */
    fun channelNow(): SpellingChannel? = if (spellingChannel) SpellingChannel.DEFAULT else null
    /** nats added to the language-model score of an out-of-lexicon literal of at most [SHORT_UNKNOWN_MAX_LEN] letters, see DecoderParams.shortUnknownBonus and docs/engine-decoder.md section 14 */
    const val SHORT_UNKNOWN_BONUS = LiveParams.SHORT_UNKNOWN_BONUS
    const val SHORT_UNKNOWN_MAX_LEN = LiveParams.SHORT_UNKNOWN_MAX_LEN
    /** a token of fewer taps is not decoded (the keyboard's own decision stands); 1 since rule version 8: "j" for "I" is a one-tap slip */
    const val MIN_TAPS = 1
    /**
     * extra margin (decoder nats) for replacing a typed string of 1 / 2 letters (index = letters; DecoderParams.shortMargins): a one-letter string meant as typed
     * (a variable, an initial) or a two-letter one ("hm", "ty") is wrongly replaced far more often than a longer one at the same margin (section "Short words")
     */
    val SHORT_MARGINS = LiveParams.SHORT_MARGINS
    /**
     * nats added to the language-model score of a typed one-letter chat abbreviation (engine PhoneLexicon.CHAT_LETTERS: u, r, y, k, n, c, b; DecoderParams.chatLetterBonus):
     * with one-tap tokens decoded, "u" (you) and "k" (ok) next to "i" would otherwise be taken for slips (section "Short words")
     */
    const val CHAT_LETTER_BONUS = LiveParams.CHAT_LETTER_BONUS
    private const val ALTERNATIVES = 2

    private val lock = Any()
    private var decoder: Decoder? = null
    private var decoderLex: Lexicon? = null
    private var decoderTouch: ShadowTouchModel? = null
    private var decoderAsset: NgramAsset? = null
    private var decoderChars: Any? = null

    private class Last(val typed: String, val why: Int, val context: List<String>? = null, val lm: Int = 0, val userKnown: Boolean = false, val out: String? = null,
                       /** the cascade's say for this decision (CascadeLive.Eval.status; -2: the cascade was not in play), its ticket and the model's change */
                       val cascadeStatus: Int = -2, val cascadeTicket: CascadeLive.Ticket? = null, val cascadeChange: Int = -1,
                       /** the boundary kinds of the output when it is a reading as several words (Hypothesis.bounds); memory only */
                       val bounds: String? = null,
                       /** the kinds of the spelling-channel edits the output's reading used (SpellEdit.kind letters; null none); memory only, for the counters */
                       val spell: String? = null)
    @Volatile private var last: Last? = null
    @Volatile var decisions = 0L; private set
    /** the thread of the latest decision (tests check that it is not the one that types) */
    @Volatile var lastThread: Thread? = null; private set

    /** whether the decoder made the live decision for [typed] (read when the word is committed) */
    fun decidedFor(typed: String): Boolean = DecoderShadow.liveCorrects && last?.let { it.typed == typed && it.why == LiveWhy.DECIDED } == true

    /** the reason for [typed], as logged at the commit */
    /** the snapshot of the composing word's taps that the latest decision was made from (null: none usable); see [staleFor] */
    @Volatile private var lastTapsRef: Any? = null

    /**
     * Is the latest decoder decision not one for the complete typed word [typed] with all its taps? True if no decision was made for this string (the suggestion computation for the
     * last letter was still pending, timed out or never ran) or if the taps of the word have changed since (a letter's tap was linked after the decision). The keyboard asks this when
     * the word is committed with the decoder switch on, and computes the decision again, on the spot, if it is true: a commit never rests on the result for an older word.
     */
    fun staleFor(typed: String): Boolean {
        val l = last ?: return true
        if (l.typed != typed) return true
        if (l.why != LiveWhy.DECIDED && l.why != LiveWhy.NO_TAPS && l.why != LiveWhy.MISMATCH) return false
        return lastTapsRef !== VbCollect.composingTapsWhy(typed).first
    }

    /** The decision was computed again at the commit (numbers only: how often and how long). */
    @Volatile var commitRecomputes = 0L; private set
    fun noteCommitRecompute(typed: String, ms: Float, stillStale: Boolean) {
        commitRecomputes++
        if (stillStale) last = Last(typed, LiveWhy.COMMIT_STALE)
        Timing.record(if (stillStale) "decoder_commit_stale" else "decoder_commit_recompute", ms, 1)
    }

    fun reasonFor(typed: String): Int =
        if (!DecoderShadow.liveCorrects) LiveWhy.OFF else last?.takeIf { it.typed == typed }?.why ?: LiveWhy.NOT_ASKED

    /** The live decision for [typed]: the string it output (lower case, as the decoder works; the typed string itself when it kept it), null if it did not decide. Memory only, never stored. */
    /** The cascade's record for the live decision of [typed] just before it is committed (numbers only; null if the cascade was not in play); counts the outcome in the timing log. */
    fun cascadeLogFor(typed: String): dev.vibeboard.collect.CascadeLog? =
        last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED && it.cascadeStatus != -2 }?.let { CascadeLive.finalLog(it.cascadeStatus, it.cascadeTicket, it.cascadeChange) }

    fun outputFor(typed: String): String? = last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED }?.out
    /** the boundary kinds of the live decision for [typed] when it output several words (null otherwise) */
    fun boundsFor(typed: String): String? = last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED }?.bounds
    /** the spelling-channel edit kinds of the live output for [typed] (null: none, or not the live decision) */
    fun spellFor(typed: String): String? = last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED }?.spell

    /**
     * What the shadow decoder needs from the suggestion computation of the composing word, beyond the taps: the previous words (HeliBoard's NgramContext,
     * turned into words only on the decoder thread), the keyboard's user dictionaries, and (switch on) the keyboard's own autocorrection for the word:
     * [stockAuto] 1 / 0, -1 not noted, and its target [stockWord]. A handful of references: Suggest writes it once per computation, the commit reads it.
     * Memory only, for the one word, never stored or logged (the log gets flags and indices).
     */
    class ShadowNote(val typed: String, val ngram: helium314.keyboard.latin.NgramContext?, val user: UserDict?, val eligible: Boolean, val stockAuto: Int, val stockWord: String?,
                    /** what the live decode of this word passes besides the taps (see [DecodeExtras]): the learned correction as a candidate and the word's Backspace readings; the shadow decode passes the same, so its ranking holds what the live one output */
                    val extras: DecodeExtras = DecodeExtras.NONE)
    /** The candidate and the readings the live decode adds to the taps of a word: a learned correction of it that is not automatic here ((word, prior in nats), a candidate like the others) and the Backspace taps inside it that may have been a missed letter. One definition for the live decision and the shadow decode. */
    class DecodeExtras(val pair: Pair<String, Double>?, val bksp: List<BkspTap>) {
        companion object { val NONE = DecodeExtras(null, emptyList()) }
    }
    /** the extras of the composing word [typed] (the Backspace taps are read now: they belong to the composing state) */
    fun extrasFor(typed: String, pair: Pair<String, Double>?): DecodeExtras =
        DecodeExtras(pair, VbCollect.composingBksp(typed).map { BkspTap(it.pos, it.deleted.x.toDouble(), it.deleted.y.toDouble(), it.deleted.code, it.bksp.x.toDouble(), it.bksp.y.toDouble()) })
    @Volatile private var shadowNote: ShadowNote? = null
    fun noteForShadow(n: ShadowNote) { shadowNote = n }
    /** Field start and end: the last word and its previous words are not kept into the next field. */
    fun clearNote() { shadowNote = null }

    /** A field started or ended: what is held about its last word (the typed string, its taps, the cached decode) is dropped, so nothing of a private field outlives it; the decoder itself stays. */
    fun fieldChanged() { synchronized(lock) { cached = null }; last = null; lastTapsRef = null; shadowNote = null; dev.vibeboard.inspect.DecisionInspector.fieldChanged() }
    fun shadowNoteFor(typed: String): ShadowNote? = shadowNote?.takeIf { it.typed == typed }

    /** The decoder would keep [typed], but the keyboard's own explicit replacement stands: the decoder did not decide this one. */
    fun deferToStock(typed: String) { last = Last(typed, LiveWhy.STOCK_EXPLICIT); if (dev.vibeboard.inspect.DecisionInspector.on) dev.vibeboard.inspect.DecisionInspector.noteStock(typed) }

    private fun note(typed: String, why: Int): LiveDecision? { last = Last(typed, why); if (dev.vibeboard.inspect.DecisionInspector.on) dev.vibeboard.inspect.DecisionInspector.noteNone(typed, why); return null }

    /** Suggest did not ask: the token is not one the decoder decides ([resumed]: a re-opened word); nothing is noted if the switch is off. */
    fun skipped(typed: String, switchOn: Boolean, resumed: Boolean): LiveDecision? =
        if (!switchOn) null else note(typed, if (resumed) LiveWhy.RESUMED else LiveWhy.NOT_ELIGIBLE)

    /** the previous words of a decision as HeliBoard's NgramContext gives them (oldest first, "<S>" a sentence start): at most two, lower case, cut at a sentence start or at anything that is not a word (digits, punctuation) */
    fun contextFrom(prev: Array<String>): List<String> {
        val out = ArrayList<String>(2)
        for (i in prev.indices.reversed()) {
            val w = prev[i].lowercase().replace('\u2019', '\'')
            if (w == "<s>" || !WORD.matches(w)) break
            out.add(0, w)
            if (out.size == 2) break
        }
        return out
    }
    private val WORD = Regex("^[a-z]+('[a-z]+)?\$")

    /** the context and the language model of the latest decision for [typed] (read at the commit, for the log) */
    fun contextFor(typed: String): List<String>? = last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED }?.context
    fun lmKindFor(typed: String): Int = last?.takeIf { it.typed == typed }?.lm ?: 0
    /** whether the decision for [typed] kept it as a word because a user dictionary knows it (it is not in the phone lexicon) */
    fun userKnownFor(typed: String): Boolean = last?.takeIf { it.typed == typed && it.why == LiveWhy.DECIDED }?.userKnown == true

    /**
     * [user]: the keyboard's dictionaries that learn from the user. (a) A typed string that is not in the phone lexicon but is a word there (stored frequency
     * at least 1: personal, contacts, apps, and history once the word was used twice) is protected like a lexicon word, with the probability of its stored
     * frequency; the lookup is made now, so a word learned a moment ago counts. (b) The words of those dictionaries are candidates too, from a small trie
     * built in the background ([DecoderShadow.userWords]), so a slip on a personal word can be corrected to it.
     */
    fun decide(typed: String, context: List<String> = emptyList(), user: UserDict? = null, cascade: CascadeLive.Settings? = null,
               /** a learned correction of [typed] (dev.vibeboard.typing.LearnedCorrections) that is not automatic here: (word, prior in nats), a candidate like the others */
               pair: Pair<String, Double>? = null,
               /** the typed word is acronym-like by what was typed ([dev.vibeboard.typing.AcroWord.typedWordIs]); with "Trust taps more in acronyms" on the decoder then keeps it unless [dev.vibeboard.engine.decode.AcronymLike.mayReplace] says otherwise; off: counted only */
               acroWord: Boolean = false): LiveDecision? {
        if (!DecoderShadow.liveCorrects) return note(typed, LiveWhy.OFF)
        if (typed.length < MIN_TAPS) return note(typed, LiveWhy.TOO_FEW_TAPS)
        try {
            val (taps, why) = VbCollect.composingTapsWhy(typed)
            lastTapsRef = taps
            if (taps == null) return note(typed, when (why) {
                TapsWhy.RESUMED -> LiveWhy.RESUMED; TapsWhy.NON_TAP -> LiveWhy.NON_TAP; TapsWhy.MISMATCH -> LiveWhy.MISMATCH; else -> LiveWhy.NO_TAPS })
            if (taps.size < MIN_TAPS) return note(typed, LiveWhy.TOO_FEW_TAPS)
            val g = taps[0].geometry
            if (taps.any { it.geometry.profile != g.profile }) return note(typed, LiveWhy.MISMATCH)
            val st = DecoderShadow.liveState(g) ?: return note(typed, if (DecoderShadow.lexiconSize == 0) LiveWhy.NO_LEXICON else LiveWhy.LAYOUT)
            val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
            val uc = userContext(st.lexicon, typed, user)
            val uw = uc.words; val knownF = uc.knownF
            val userKnown = knownF >= 1
            // qualifying Backspace taps inside the word (a missed letter?): read live with the setting on, in shadow (counted only) with it off
            val bk = extrasFor(typed, pair).bksp
            val r = synchronized(lock) {
                val d = decoderFor(st)
                d.params.bkspLive = bkspLetter
                val ctx = if (st.asset != null) context else emptyList()
                val c = cached
                // the key prior's job decoded exactly this word already (same taps, context, user words, decoder): its result is this decision
                if (c != null && bk.isEmpty() && !userKnown && pair == null && c.decoder === d && sameTaps(c.taps, taps) && c.typed == typed.lowercase() && c.context == ctx && c.userWords === uw) {
                    cacheHits++
                    c.result
                } else {
                    val t0 = System.nanoTime()
                    d.userWords = uw
                    d.decode(xs, ys, ctx, if (userKnown) UserWords.lpOf(st.lexicon, knownF) else null, typed.lowercase(), extra = pair, bksp = bk).also { Timing.record("decoder_live", (System.nanoTime() - t0) / 1e6f, taps.size) }
                }
            }
            VbCollect.noteBksp(r.bksp?.let { b -> dev.vibeboard.collect.BkspNote(typed.lowercase(), b.best?.text, b.wins, bkspLetter, b.considered, b.inReach, b.lead) })
            if (r.ranked.isEmpty()) return note(typed, LiveWhy.OTHER)
            decisions++; lastThread = Thread.currentThread()
            // the cascade: where the decoder is unsure and the on-device model has answered for exactly this word and these candidates, the model's decision stands in for the decoder's
            val cas = if (cascade != null) CascadeLive.evaluate(typed, r, st.asset != null, cascade) else CascadeLive.Eval(-2, null, null)
            // a correction the user blocked on the review screen (or a protected typed string): the typed string stays
            val output0 = (cas.output ?: r.output).let { o -> if (o != r.literal && dev.vibeboard.typing.LearnedCorrections.blocks(typed, o, "decoder")) r.literal else o }
            // "Trust taps more in acronyms": an acronym-like typed word is replaced only by a learned all-capitals word, or when the typed string is far from any key-plausible reading
            val output = if (acroWord && output0 != r.literal && !dev.vibeboard.engine.decode.AcronymLike.mayReplace(!output0.contains(' ') && dev.vibeboard.typing.LearnedCapitals.isAllCapsLearned(output0),
                    r.ranked.firstOrNull { it.isLiteral }?.touchLogLik ?: Double.NaN, typed.count { it.isLetter() })) {
                dev.vibeboard.typing.AcroWord.suppressed("decoder")
                if (dev.vibeboard.typing.AcroWord.trust) r.literal else output0
            } else output0
            // the edits of the output's reading (and, with the inspector on, of the one-word readings it shows): a small alignment each, under the lock
            val inspect = dev.vibeboard.inspect.DecisionInspector.on
            val editTexts = (if (inspect) r.ranked.filter { !it.isLiteral && it.words == 1 && !it.bksp }.map { it.text }.take(6) else emptyList()).let { l ->
                if (output != r.literal && !output.contains(' ') && output !in l && r.ranked.none { it.text == output && it.bksp }) l + output else l }
            val edits: Map<String, List<SpellEdit>> = if (editTexts.isEmpty()) emptyMap() else synchronized(lock) { val dd = decoderFor(st); editTexts.mapNotNull { t -> dd.editsOf(xs, ys, t)?.let { t to it } }.toMap() }
            val spell = if (output == r.literal) null else edits[output]?.filter { it.spelling }?.takeIf { it.isNotEmpty() }?.joinToString("") { it.kind.toString() }
            last = Last(typed, LiveWhy.DECIDED, context, if (st.asset != null) 1 else 0, userKnown, output, cas.status, cas.ticket, cas.ticket?.change ?: -1,
                if (output.contains(' ')) r.ranked.firstOrNull { it.text == output }?.bounds else null,
                spell)
            // the decision inspector (setting off: this line is one volatile read): the decision's own objects, no copy, no arithmetic
            if (dev.vibeboard.inspect.DecisionInspector.on) decoder?.params?.let { dev.vibeboard.inspect.DecisionInspector.noteLive(typed, r, xs, ys, context, st, uw, it, cas, output, false, edits) }
            val others = r.ranked.filter { !it.isLiteral && it.text != output }.map { it.text }.take(ALTERNATIVES)
            val shares = others.map { r.share(it) }
            if (output == r.literal) return LiveDecision(true, null, others, shares)
            return LiveDecision(false, CaseUtil.apply(typed, output), others.map { CaseUtil.apply(typed, it) }, shares)
        } catch (_: Throwable) {
            Timing.record("decoder_live_failed", 0f, 1)
            return note(typed, LiveWhy.OTHER)
        }
    }

    /**
     * The words a word in progress is heading for (setting vb_completions, [dev.vibeboard.typing.VbComplete]): at most [k] words with more letters than [typed] has, cased like it,
     * best first; empty when there is nothing to offer (not a plain a-z word typed by taps, no lexicon, an exception). Same taps, state, decoder and lock as [decide], but it needs
     * neither [DecoderShadow.liveCorrects] nor touches the decision's state ([last], [cached]). Suggestion thread; never throws.
     */
    fun complete(typed: String, context: List<String>, user: UserDict?, k: Int, minExtra: Int = 1): List<String> {
        val lower = typed.lowercase()
        if (k <= 0 || lower.length < COMPLETE_MIN || lower.length > COMPLETE_MAX || !lower.all { it in 'a'..'z' }) return emptyList()
        try {
            val taps = VbCollect.composingTapsWhy(typed).first ?: return emptyList()
            if (taps.size != lower.length) return emptyList()
            val g = taps[0].geometry
            if (taps.any { it.geometry.profile != g.profile }) return emptyList()
            val st = DecoderShadow.liveState(g) ?: return emptyList()
            val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
            val uc = userContext(st.lexicon, typed, user)
            val t0 = System.nanoTime()
            val found = synchronized(lock) {
                val d = decoderFor(st)
                val mass = decoderMass ?: return@synchronized emptyList()
                d.userWords = uc.words
                d.completions(xs, ys, if (st.asset != null) context else emptyList(), mass, dev.vibeboard.engine.ModelKeyPriors.tableFor(dev.vibeboard.engine.KeyPriors.slot()),
                    dev.vibeboard.engine.decode.CompletionParams(results = k, minExtra = minExtra))
            }
            Timing.record("complete", (System.nanoTime() - t0) / 1e6f, taps.size)
            val ordered = if (minExtra == 0) dev.vibeboard.engine.decode.CompletionRank.byBenefit(found, taps.size, lower) else found
            return ordered.map { CaseUtil.apply(typed, it.word) }
        } catch (_: Throwable) {
            VbCollect.countOnly("complete.failed")
            return emptyList()
        }
    }
    private const val COMPLETE_MIN = 2
    private const val COMPLETE_MAX = 24

    /**
     * Every-word asking in shadow (decoder switch off, vb_model_every_word on, a model ready): decodes the composing word exactly as [decide] would and lets the
     * cascade ask the model about its top hypotheses and the typed string ([CascadeLive.shadowEvaluate]), so that the export can tell whether the answer would have
     * been in time. Nothing of the live decision's state is touched and nothing is returned: what the user sees does not change. Suggestion thread.
     */
    fun shadowAsk(typed: String, context: List<String>, user: UserDict?, s: CascadeLive.Settings) {
        if (typed.count { it.isLetter() } < CascadeLive.MIN_LETTERS || !dev.vibeboard.glue.LlmGlue.cascadeReady()) return
        try {
            val taps = VbCollect.composingTapsWhy(typed).first ?: return
            if (taps.size < MIN_TAPS) return
            val g = taps[0].geometry
            if (taps.any { it.geometry.profile != g.profile }) return
            val st = DecoderShadow.shadowState(g) ?: return   // read-only: asks for and stores no touch model (the shadow must not change what the live path would use)
            val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
            val uc = userContext(st.lexicon, typed, user)
            val r = synchronized(lock) {
                val d = decoderFor(st)
                val t0 = System.nanoTime()
                d.userWords = uc.words
                d.decode(xs, ys, if (st.asset != null) context else emptyList(), if (uc.knownF >= 1) UserWords.lpOf(st.lexicon, uc.knownF) else null, typed.lowercase())
                    .also { Timing.record("decoder_shadow_ask", (System.nanoTime() - t0) / 1e6f, taps.size) }
            }
            if (r.ranked.isNotEmpty()) CascadeLive.shadowEvaluate(typed, r, s)
        } catch (_: Throwable) {
            Timing.record("decoder_shadow_ask_failed", 0f, 1)
        }
    }

    /**
     * The missing-space repair's decode of the composing word ([SpaceRepair], its own thread): the same decoder, user words and operating point as [decide],
     * nothing of the live decision's state touched. (result, whether the typed string is a word of the user's dictionaries) or null.
     */
    fun decodeForRepair(st: LiveState, typed: String, taps: List<dev.vibeboard.collect.Tap>, context: List<String>): Pair<dev.vibeboard.engine.decode.DecodeResult, Boolean>? {
        val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
        val uc = userContext(st.lexicon, typed, shadowNote?.user)
        val userKnown = uc.knownF >= 1
        val ctx = if (st.asset != null) context else emptyList()
        val lit = typed.lowercase()
        dev.vibeboard.engine.KeyPriors.yieldTo(dev.vibeboard.engine.KeyPriors.YIELD_REPAIR_MS)   // the key prior of the next tap is due sooner than the repair (needed at the commit)
        val r = synchronized(lock) {
            val d = decoderFor(st)
            val c = cached
            if (c != null && !userKnown && c.decoder === d && sameTaps(c.taps, taps) && c.typed == lit && c.context == ctx && c.userWords === uc.words) c.result
            else { d.userWords = uc.words; d.decode(xs, ys, ctx, if (userKnown) UserWords.lpOf(st.lexicon, uc.knownF) else null, lit) }
        }
        return if (r.ranked.isEmpty()) null else Pair(r, userKnown)
    }

    /**
     * Stray spaces ([StrayJoin]): the previous token [prev] and the composing word [typed] (its [taps]) as two words or as one word over the Space tap
     * between them ([dev.vibeboard.engine.decode.Decoder.decodeJoin]); [context]: the words before the previous token. Any thread.
     */
    fun decodeJoin(st: LiveState, prev: dev.vibeboard.collect.Collector.PrevWord, typed: String, taps: List<dev.vibeboard.collect.Tap>, context: List<String>): dev.vibeboard.engine.decode.JoinResult? {
        val xs1 = DoubleArray(prev.taps.size) { prev.taps[it].x.toDouble() }; val ys1 = DoubleArray(prev.taps.size) { prev.taps[it].y.toDouble() }
        val xs2 = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys2 = DoubleArray(taps.size) { taps[it].y.toDouble() }
        val lit1 = String(CharArray(prev.taps.size) { Character.toLowerCase(prev.taps[it].code.toChar()) })
        val lit2 = typed.lowercase()
        val u1 = userContext(st.lexicon, lit1, shadowNote?.user); val u2 = userContext(st.lexicon, lit2, shadowNote?.user)
        val ctx = if (st.asset != null) context else emptyList()
        dev.vibeboard.engine.KeyPriors.yieldTo(dev.vibeboard.engine.KeyPriors.YIELD_REPAIR_MS)
        // a decoder of its own (one instance per thread): the join never holds the live decision's lock, whose commit may be waiting
        return synchronized(joinLock) {
            val main = synchronized(lock) { decoderFor(st) }
            var d = joinDecoder
            if (d == null || joinDecoderOf !== main) { d = newDecoder(st.lexicon, st.chars, st.touch, st.asset); joinDecoder = d; joinDecoderOf = main }
            d.compounds = st.compounds
            d.userWords = u2.words ?: u1.words
            d.decodeJoin(xs1, ys1, lit1, prev.word.lowercase(), prev.sep.x.toDouble(), prev.sep.y.toDouble(), xs2, ys2, lit2, lit2, ctx,
                if (u1.knownF >= 1) UserWords.lpOf(st.lexicon, u1.knownF) else null, if (u2.knownF >= 1) UserWords.lpOf(st.lexicon, u2.knownF) else null)
        }
    }

    /** Stray spaces at a word's end ([StrayJoin]): the previous token [prev] with the Space tap that ended it read as its last letter, against it and two Spaces. Any thread. */
    fun decodeLetterEnd(st: LiveState, prev: dev.vibeboard.collect.Collector.PrevWord, context: List<String>): dev.vibeboard.engine.decode.JoinResult? {
        val xs1 = DoubleArray(prev.taps.size) { prev.taps[it].x.toDouble() }; val ys1 = DoubleArray(prev.taps.size) { prev.taps[it].y.toDouble() }
        val lit1 = String(CharArray(prev.taps.size) { Character.toLowerCase(prev.taps[it].code.toChar()) })
        val u1 = userContext(st.lexicon, lit1, shadowNote?.user)
        val ctx = if (st.asset != null) context else emptyList()
        return synchronized(joinLock) {
            val main = synchronized(lock) { decoderFor(st) }
            var d = joinDecoder
            if (d == null || joinDecoderOf !== main) { d = newDecoder(st.lexicon, st.chars, st.touch, st.asset); joinDecoder = d; joinDecoderOf = main }
            d.compounds = st.compounds
            d.userWords = u1.words
            d.decodeLetterEnd(xs1, ys1, lit1, prev.word.lowercase(), prev.sep.x.toDouble(), prev.sep.y.toDouble(), ctx, if (u1.knownF >= 1) UserWords.lpOf(st.lexicon, u1.knownF) else null)
        }
    }

    private val joinLock = Any()
    /** the decoder of [decodeJoin] and the live decoder it was made for (rebuilt with it) */
    private var joinDecoder: Decoder? = null
    private var joinDecoderOf: Decoder? = null

    /** the live decoder for [st] (call with [lock] held): rebuilt when the lexicon, touch model or asset changed */
    private fun decoderFor(st: LiveState): Decoder {
        var d = decoder
        if (d == null || decoderLex !== st.lexicon || decoderTouch !== st.touch || decoderAsset !== st.asset || d.params.channel !== channelNow()) {
            d = newDecoder(st.lexicon, st.chars, st.touch, st.asset)
            decoder = d; decoderLex = st.lexicon; decoderTouch = st.touch; decoderAsset = st.asset
            decoderMass = SubtreeMass.of(d.lm, st.lexicon, st.chars); cached = null
        }
        if (d.compounds !== st.compounds) { d.compounds = st.compounds; cached = null }
        return d
    }

    /**
     * A compound typed with hyphens (engine Compounds, docs section "Hyphens"; [sides] from Compounds.parts of [typed]): each side is decided like a word
     * (its taps, the decoder's candidates, the protection of words the user's dictionaries know), the hyphens stay where they were typed; a compound whose
     * sides are all known, or that is itself a hyphenated dictionary word or a word of the user's dictionaries, is kept as typed. Called by Suggest whichever
     * corrector acts (the keyboard's own has no notion of the sides); [cascade]: the model's second opinion on the last side (decoder acting only).
     */
    fun decideCompound(typed: String, sides: List<String>, context: List<String>, user: UserDict?, cascade: CascadeLive.Settings? = null): LiveDecision? {
        try {
            val taps = VbCollect.composingTapsParts(typed) ?: return note(typed, LiveWhy.NON_TAP)
            if (taps.isEmpty()) return note(typed, LiveWhy.TOO_FEW_TAPS)
            val g = taps[0].geometry
            if (taps.any { it.geometry.profile != g.profile }) return note(typed, LiveWhy.MISMATCH)
            val st = DecoderShadow.liveState(g) ?: return note(typed, if (DecoderShadow.lexiconSize == 0) LiveWhy.NO_LEXICON else LiveWhy.LAYOUT)
            val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
            val lower = sides.map { it.lowercase().replace('’', '\'') }
            val whole = lower.joinToString("-")
            val uc = userContext(st.lexicon, typed, user)
            val known = HashMap<String, Double?>()
            fun sideLp(s: String): Double? = known.getOrPut(s) {
                if (st.lexicon.indexOf(s) >= 0) null else userContext(st.lexicon, s, user).knownF.takeIf { it >= 1 }?.let { UserWords.lpOf(st.lexicon, it) }
            }
            val allKnown = st.compounds?.isKnown(whole) == true || (user?.frequency(typed) ?: -1) >= 1 || (user?.frequency(whole) ?: -1) >= 1 ||
                Compounds.sidesKnown(lower) { s -> st.lexicon.indexOf(s) >= 0 || sideLp(s) != null }
            val ctx = if (st.asset != null) context else emptyList()
            val r = synchronized(lock) {
                val d = decoderFor(st)
                val t0 = System.nanoTime()
                d.userWords = uc.words
                d.decodeCompound(xs, ys, lower, ctx, { _, s -> sideLp(s) }, allKnown).also { Timing.record("decoder_compound", (System.nanoTime() - t0) / 1e6f, taps.size) }
            }
            if (r.ranked.isEmpty()) return note(typed, LiveWhy.OTHER)
            decisions++; lastThread = Thread.currentThread()
            val cas = if (cascade != null && !allKnown && DecoderShadow.liveCorrects) CascadeLive.evaluate(typed, r, st.asset != null, cascade) else CascadeLive.Eval(-2, null, null)
            val output = (cas.output ?: r.output).let { o ->
                if (o != r.literal && (!Compounds.keepsHyphens(r.literal, o) || dev.vibeboard.typing.LearnedCorrections.blocks(typed, o, "decoder"))) r.literal else o }
            last = Last(typed, LiveWhy.DECIDED, context, if (st.asset != null) 1 else 0, allKnown, output, cas.status, cas.ticket, cas.ticket?.change ?: -1)
            VbCollect.countOnly(if (allKnown) "hyphen.kept_known" else if (output != r.literal) "hyphen.corrected" else "hyphen.kept")
            val others = r.ranked.filter { !it.isLiteral && it.text != output }.map { it.text }.take(ALTERNATIVES)
            val shares = others.map { r.share(it) }
            if (output == r.literal) return LiveDecision(true, null, others.map { caseLike(typed, it) }, shares)
            return LiveDecision(false, caseLike(typed, output), others.map { caseLike(typed, it) }, shares)
        } catch (_: Throwable) {
            Timing.record("decoder_compound_failed", 0f, 1)
            return note(typed, LiveWhy.OTHER)
        }
    }

    /** [word] (a decided compound) in the case of the typed compound side by side: "Jean-luc" typed keeps "Jean" capitalized and "luc" as decided */
    fun caseLike(typed: String, word: String): String {
        val a = typed.split('-'); val b = word.split('-')
        if (a.size != b.size) return CaseUtil.apply(typed, word)
        return b.indices.joinToString("-") { i -> if (a[i] == b[i]) a[i] else CaseUtil.apply(a[i], b[i]) }
    }

    /**
     * Completions of the last side of a typed compound ("non-kube" -> "non-kubectl"): the words of the user's dictionaries first, then the lexicon's, that
     * start with the last side (at least two letters) and are longer, most frequent first, written with the sides before it as typed. Suggest offers them in
     * the strip; at most [k].
     */
    fun compoundCompletions(typed: String, sides: List<String>, user: UserDict?, k: Int = 2): List<String> {
        val last = sides.last()
        if (last.length < 2 || sides.size < 2) return emptyList()
        val st = DecoderShadow.lexiconParts() ?: return emptyList()
        val p = last.lowercase()
        val head = typed.substring(0, typed.length - last.length)
        val out = ArrayList<String>(k)
        val uw = if (user != null) (try { DecoderShadow.userWords(st.lexicon, user) } catch (_: Throwable) { null }) else null
        for (lx in listOfNotNull(uw, st.lexicon)) {
            for (w in lx.words) { if (out.size >= k) break; if (w.length > p.length && w.startsWith(p) && w !in out) out += w }
        }
        return out.map { head + CaseUtil.apply(last, it) }
    }
    private var decoderMass: SubtreeMass? = null

    /** A decode the key prior's job made for the composing word (see [priorFor]), reused by [decide] when it asks for the same word: the work is not done twice. Memory only. */
    private class Cached(val decoder: Decoder, val typed: String, val taps: List<dev.vibeboard.collect.Tap>, val context: List<String>, val userWords: Lexicon?, val result: dev.vibeboard.engine.decode.DecodeResult)
    @Volatile private var cached: Cached? = null
    /** decisions that took the key prior's decode (tests) */
    @Volatile var cacheHits = 0L; private set

    /**
     * The key prior for the tap after [taps] (the composing word [typed]; none at a word start), on the live decoder (same lexicon, touch model, n-gram,
     * user words and operating point as the live decision). With the live decision on and enough taps, the word is decoded with the prior read from the
     * same search, and the decode is kept for [decide]. Any thread; serialized with [decide].
     */
    fun priorFor(st: LiveState, typed: String, taps: List<dev.vibeboard.collect.Tap>, context: List<String>, kp: KeyPriorParams): KeyPrior {
        val xs = DoubleArray(taps.size) { taps[it].x.toDouble() }; val ys = DoubleArray(taps.size) { taps[it].y.toDouble() }
        val ctx = if (st.asset != null) context else emptyList()
        val lit = typed.lowercase()
        val user = shadowNote?.user
        priorPhase = PHASE_LOCK
        try {
            synchronized(lock) {
                if (decoderStale(st)) priorPhase = PHASE_REBUILD
                val d = decoderFor(st)
                priorPhase = PHASE_COMPUTE
                val mass = decoderMass!!
                val uw = if (user != null) (try { DecoderShadow.userWords(st.lexicon, user) } catch (_: Throwable) { null }) else null
                d.userWords = uw
                priorEpoch = PriorEpoch(d, uw, try { dev.vibeboard.personal.VbPersonal.modelForUse() } catch (_: Throwable) { null })
                if (DecoderShadow.liveCorrects && taps.size >= MIN_TAPS && lit.isNotEmpty()) {
                    val req = Decoder.PriorRequest(mass, kp)
                    val r = d.decode(xs, ys, ctx, null, lit, req)
                    cached = Cached(d, lit, taps, ctx, uw, r)
                    req.result?.let { return it }
                }
                return d.keyPrior(xs, ys, ctx, mass, kp, if (lit.isEmpty()) null else lit)
            }
        } finally { priorPhase = PHASE_IDLE }
    }

    /** where the key prior's job is in [priorFor] (read by KeyPriors for the reason of a late prior): [PHASE_IDLE], waiting for the decoder (another
     *  decode holds it), rebuilding the decoder, computing */
    @Volatile @JvmField var priorPhase = PHASE_IDLE
    const val PHASE_IDLE = 0
    const val PHASE_LOCK = 1
    const val PHASE_REBUILD = 2
    const val PHASE_COMPUTE = 3

    /**
     * What the prior of the last [priorFor] depended on besides the typing state (composing word, taps, previous words): the decoder (lexicon, touch model,
     * n-gram), the user words and the personal model, compared by identity. A prior kept by KeyPriors for a recurring state is reused only while the
     * latest computation had the same epoch.
     */
    class PriorEpoch(val decoder: Decoder?, val userWords: Lexicon?, val personal: Any?) {
        fun same(o: PriorEpoch?): Boolean = o != null && decoder === o.decoder && userWords === o.userWords && personal === o.personal
    }
    @Volatile var priorEpoch: PriorEpoch? = null; private set
    fun setEpochForTest(personal: Any) { priorEpoch = PriorEpoch(null, null, personal) }

    /** whether [decoderFor] would rebuild for [st] (call with [lock] held) */
    private fun decoderStale(st: LiveState): Boolean = decoder == null || decoderLex !== st.lexicon || decoderTouch !== st.touch || decoderAsset !== st.asset || decoder?.params?.channel !== channelNow()

    /** the decode of [a] is the decode of [b]: the same tap positions (the decoder reads nothing else of a tap) */
    private fun sameTaps(a: List<dev.vibeboard.collect.Tap>, b: List<dev.vibeboard.collect.Tap>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i].x != b[i].x || a[i].y != b[i].y) return false
        return true
    }

    /** The decoder as the live decision builds it (the shadow decoder builds the same one): the operating point is part of it, so the shadow scores as the live rule would. */
    fun newDecoder(lexicon: Lexicon, chars: CharModel, touch: ShadowTouchModel, asset: NgramAsset?): Decoder {
        val base: LanguageModel = asset?.let { AssetLm(it, lexicon, chars) } ?: UnigramLm(lexicon, chars)
        // vibeboard: the personal weight on top (the store of dev.vibeboard.personal; with it switched off, not loaded or not allowed here the scores are the base model's exactly)
        val uni = UnigramLm(lexicon, chars)
        val lm: LanguageModel = PersonalLm(base, { w -> uni.lp(w) }, lexicon) { dev.vibeboard.personal.VbPersonal.modelForUse() }
        return Decoder(lexicon, touch.model, lm,
            LiveParams.decoderParams(ngram = asset != null, moves = touch.moves, channel = channelNow(), bkspLive = bkspLetter))
    }

    /** What the user's dictionaries say about [typed] for a decision: the small trie of their words (null: none or not ready) and the stored frequency of [typed] if the phone lexicon does not have it (-1: unknown). */
    class UserContext(val words: Lexicon?, val knownF: Int)

    fun userContext(lexicon: Lexicon, typed: String, user: UserDict?): UserContext {
        if (user == null) return UserContext(null, -1)
        var uw: Lexicon? = DecoderShadow.userWords(lexicon, user)
        var knownF = -1
        val lit = typed.lowercase()
        if (lexicon.indexOf(lit) < 0) {
            knownF = user.frequency(typed)
            // vibeboard (learning with doubt): HeliBoard's history may know a string the personal store has seen as a slip (kept twice but slip-like, or fixed by hand
            // more often than kept): then it is not protected as typed
            if (knownF >= 1 && dev.vibeboard.personal.VbPersonal.modelForUse()?.doubts(lit) == true) knownF = -1
            // the personal store knows a word from its second kept use (a slip-like use counts half), or when the user restored it
            if (knownF < 1) dev.vibeboard.personal.VbPersonal.modelForUse()?.userF(lit)?.let { if (it >= 1) knownF = it }
            if (knownF >= 1 && uw?.indexOf(lit).let { it == null || it < 0 }) DecoderShadow.markUserStale(lexicon)
            // the dictionary no longer knows a word its snapshot still has (removed, blacklisted): the snapshot is not used for this decision
            if (knownF < 1 && uw != null && uw.indexOf(lit) >= 0) uw = null
        }
        return UserContext(uw, knownF)
    }

    fun reset() { synchronized(lock) { decoder = null; decoderLex = null; decoderTouch = null; cached = null; priorEpoch = null }; last = null; shadowNote = null }
}
