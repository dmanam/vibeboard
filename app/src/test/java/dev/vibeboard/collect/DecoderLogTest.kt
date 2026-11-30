// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bookkeeping of the shadow decoder's candidates in the tuning log, with fake inputs: flags, the final-word index, and the schema round trip. */
class DecoderLogTest {
    private fun hbCands(words: List<String>, typed: String) = words.map { TuningCandidate(0, 0, 0, it.length, 0, it == typed) }
    private fun dc(literal: Boolean = false, words: Int = 1) = DecoderCandidate(-3f, -9f, 5, words, literal)
    private val outcome = TuningOutcome(0, CommitKind.SPACE, false)

    private fun open(log: TuningLog, typed: String, hb: List<String>): Long = log.begin(0, typed.length, hbCands(hb, typed), typed, hb)

    @Test fun flagsAreComputedFromTheStringsAndTheStringsAreNotKept() {
        val log = TuningLog { 20779L }
        val id = open(log, "Hrllo", listOf("Hrllo", "hello", "Hello's"))
        val strings = listOf("hello", "hullo", "hrllo")
        assertTrue(log.attachDecoder(id, DecoderEvent(0.3f, 100000, true, 5, false, listOf(dc(), dc(), dc(literal = true))), strings))
        assertTrue(log.attachDecoderLm(id, 0, -4.5f)); assertTrue(log.attachDecoderLm(id, 2, null))
        log.setCommitted(id, "hello")
        log.finish(id, outcome, finalWord = "Hrllo")
        val d = log.ring.toList().single().decoder!!
        assertEquals(listOf(true, false, false), d.candidates.map { it.equalsCommitted })
        assertEquals(listOf(false, false, true), d.candidates.map { it.equalsTyped })
        assertEquals(listOf(1, -1, 0), d.candidates.map { it.hbIndex })          // "hello" is HeliBoard's candidate 1, "hrllo" its candidate 0 (case-insensitive)
        assertEquals(0f, d.candidates[0].lmWholeWordLogprob); assertNull(d.candidates[2].lmWholeWordLogprob)
        assertEquals(2, d.finalIndex)                                            // the final word is the literal
        assertEquals(0, d.committedIsFinal); assertEquals(1, d.finalIsTyped)
        assertEquals(strings.size, d.candidates.size)
    }

    @Test fun finalWordInTheCandidatesWhenHeliBoardWasRight() {
        val log = TuningLog { 20779L }
        val id = open(log, "teh", listOf("teh", "the", "ten"))
        log.attachDecoder(id, DecoderEvent(0.2f, 1, false, 3, false, listOf(dc(), dc(literal = true))), listOf("the", "teh"))
        log.setCommitted(id, "the")
        log.finish(id, outcome, finalWord = "the")
        val d = log.ring.toList().single().decoder!!
        assertEquals(0, d.finalIndex); assertEquals(1, d.committedIsFinal); assertEquals(0, d.finalIsTyped)
    }

    @Test fun finalWordNotAmongTheCandidatesOrNotKnown() {
        val log = TuningLog { 20779L }
        val a = open(log, "xyz", listOf("xyz")); log.attachDecoder(a, DecoderEvent(0.2f, 1, false, 3, false, listOf(dc(literal = true))), listOf("xyz")); log.setCommitted(a, "xyz")
        log.finish(a, outcome, finalWord = "something else")
        val b = open(log, "xyz", listOf("xyz")); log.attachDecoder(b, DecoderEvent(0.2f, 1, false, 3, false, listOf(dc(literal = true))), listOf("xyz")); log.setCommitted(b, "xyz")
        log.finish(b, outcome, finalWord = null)
        val (x, y) = log.ring.toList().map { it.decoder!! }
        assertEquals(-1, x.finalIndex); assertEquals(0, x.committedIsFinal); assertEquals(0, x.finalIsTyped)
        assertEquals(-2, y.finalIndex); assertEquals(-1, y.committedIsFinal); assertEquals(-1, y.finalIsTyped)
    }

    @Test fun anEventClosedOrDroppedTakesNoDecoderData() {
        val log = TuningLog { 20779L }
        val id = open(log, "a", listOf("a"))
        log.discard(id)
        assertFalse(log.attachDecoder(id, DecoderEvent(0f, 1, false, 1, false, emptyList()), emptyList()))
        assertFalse(log.attachDecoderLm(id, 0, 1f))
        val e = open(log, "b", listOf("b")); log.finish(e, outcome)
        assertNull(log.ring.toList().single().decoder)      // no decoder: the event is as before
    }

    @Test fun twoWordCandidateIsEqualToAFinalWordWithASpace() {
        val log = TuningLog { 20779L }
        val id = open(log, "icecream", listOf("icecream", "ice cream"))
        log.attachDecoder(id, DecoderEvent(0.5f, 1, true, 8, true, listOf(dc(words = 2), dc(literal = true))), listOf("ice cream", "icecream"))
        log.setCommitted(id, "ice cream")
        log.finish(id, outcome, finalWord = "ice cream")
        val d = log.ring.toList().single().decoder!!
        assertEquals(0, d.finalIndex); assertEquals(1, d.committedIsFinal); assertEquals(1, d.candidates[0].hbIndex); assertTrue(d.hiddenSpace)
    }

    @Test fun theLateLookOfTheModelIsLoggedWithoutChangingAnything() {
        val log = TuningLog { 20779L }
        fun event(live: Boolean, lmLit: Float?, lmWord: Float?): DecoderEvent {
            val id = open(log, "cst", listOf("cst", "cat"))
            val lit = DecoderCandidate(-1.0f, -12f, 3, 1, true, lmLit); val word = DecoderCandidate(-3.0f, -5f, 3, 1, false, lmWord)
            log.attachDecoder(id, DecoderEvent(0.2f, 10, true, 3, false, listOf(word, lit), live = live), listOf("cat", "cst"))
            log.setCommitted(id, "cst")                                   // the live decision kept the typed string
            log.finish(id, outcome, finalWord = "cst")
            return log.ring.toList().last().decoder!!
        }
        // the model finds cat 9 nats likelier than cst: far more than the touch evidence costs (1.6 * 2): it would have corrected
        val a = event(true, -20f, -6f)
        assertTrue(a.lateChange); assertTrue(a.lateGain!! > 3f)
        // the model agrees with the keyboard's decision: nothing
        val b = event(true, -6f, -20f); assertFalse(b.lateChange)
        // not a live decision, or no model scores: nothing is logged
        val c = event(false, -20f, -6f); assertFalse(c.lateChange); assertNull(c.lateGain)
        val d = event(true, null, -6f); assertFalse(d.lateChange); assertNull(d.lateGain)
    }


    @Test fun noAbsoluteScoreIsStoredOrExported() {
        val tuning = TuningLog { 20779L }
        val hb = listOf(
            TuningCandidate(100, 0, 0, 4, 0, true, -3.1f, -7.3f, 2),          // the typed string
            TuningCandidate(90, 1, 1, 4, 1, false, -2.0f, -4.9f, 2),
            TuningCandidate(80, 1, 2, 5, 2, false, null, null, null))
        val id = tuning.begin(0, 4, hb, "word", listOf("word", "work", "worked"))
        tuning.attachDecoder(id, DecoderEvent(0.5f, 1, true, 4, false,
            listOf(DecoderCandidate(-1.1f, -9.3f, 4, 1, false, -5.4f, ngramLp = -6.2f), DecoderCandidate(-3.3f, -14.8f, 4, 1, true, -8.8f, ngramLp = -11.9f)), lateGain = 1.37f), listOf("work", "word"))
        tuning.setCommitted(id, "word"); tuning.finish(id, TuningOutcome(0, 0, false), finalWord = "word")
        val e = tuning.ring.toList().single()
        assertEquals(listOf(0f, 1.0f, null), e.candidates.map { it.lmFirstTokenLogprob }, "relative to the typed string, 0.25 nat steps")
        assertEquals(listOf(0f, 2.5f, null), e.candidates.map { it.lmWholeWordLogprob })
        val d = assertNotNull(e.decoder)
        assertEquals(listOf(2.25f, 0f), d.candidates.map { it.touchLl }); assertEquals(listOf(5.5f, 0f), d.candidates.map { it.uniLp })
        assertEquals(listOf(3.5f, 0f), d.candidates.map { it.lmWholeWordLogprob }); assertEquals(listOf(5.75f, 0f), d.candidates.map { it.ngramLp })
        assertEquals(1.25f, d.lateGain)
        // idempotent, and a stored document round-trips unchanged
        RelativeScores.apply(e.candidates, d)
        assertEquals(listOf(2.25f, 0f), d.candidates.map { it.touchLl })
        val text = CollectCodec.toText(CollectData(StatsStore(), TimingLog { 20779L }, tuning))
        assertEquals(text, CollectCodec.toText(CollectCodec.fromText(text, { 20779L })))
    }

    @Test fun anOlderDocumentWithAbsoluteScoresIsConvertedWhenItIsRead() {
        val old = TuningLog { 20779L }
        // what schema 9 wrote: absolute scores (events added behind finish(), as an old store holds them)
        old.ring.add(TuningEvent(20779L, 0, 4, listOf(TuningCandidate(100, 0, 0, 4, 0, true, -3.1f, -7.3f, 2), TuningCandidate(90, 1, 1, 4, 1, false, -2.0f, -4.9f, 2)), TuningOutcome(0, 0, false),
            DecoderEvent(0.5f, 1, true, 4, false, listOf(DecoderCandidate(-1.1f, -9.3f, 4, 1, false, -5.4f), DecoderCandidate(-3.3f, -14.8f, 4, 1, true, -8.8f)), lateGain = 1.37f)))
        val text = CollectCodec.toText(CollectData(StatsStore(), TimingLog { 20779L }, old))
        assertTrue(text.contains("-3.3") && text.contains("-14.8"), "the old writer put the absolute values in")
        val back = CollectCodec.fromText(text, { 20779L })
        val again = CollectCodec.toText(back)
        assertTrue(!again.contains("-3.3") && !again.contains("-14.8") && !again.contains("-7.3") && !again.contains("-5.4"), "one export never mixes the two: $again")
        val e = back.tuning.ring.toList().single()
        assertEquals(listOf(0f, 2.5f), e.candidates.map { it.lmWholeWordLogprob })
        assertEquals(listOf(2.25f, 0f), e.decoder!!.candidates.map { it.touchLl })
    }

    @Test fun relativeScoresHandleMissingAndOddValues() {
        val c = listOf(TuningCandidate(1, 1, 0, 3, 0, false, null, null, null), TuningCandidate(1, 1, 1, 3, 0, false, null, Float.NaN, null), TuningCandidate(1, 1, 2, 3, 0, false, null, -2.6f, 1))
        RelativeScores.apply(c, null)
        assertEquals(listOf(null, null, null), c.map { it.lmWholeWordLogprob }, "the reference is NaN: no value is stored, in particular no absolute one")
        val dc = listOf(DecoderCandidate(-1.1f, -9.3f, 4, 1, false, null), DecoderCandidate(Float.NaN, -14.8f, 4, 1, true, null))
        RelativeScores.apply(emptyList(), DecoderEvent(0.5f, 1, true, 4, false, dc))
        assertTrue(dc.all { it.touchLl.isNaN() }, "a literal without a finite touch score: nothing absolute is kept (written as null)"); assertEquals(5.5f, dc[0].uniLp)
        assertEquals(1.25f, RelativeScores.round(1.2f)); assertEquals(0f, RelativeScores.round(-0.1f)); assertEquals(-0.25f, RelativeScores.round(-0.2f)); assertEquals(0f, RelativeScores.round(0.12f))
    }
    @Test fun schemaRoundTripKeepsTheDecoderNumbersAndOldDocumentsStillLoad() {
        val tuning = TuningLog { 20779L }
        val id = open(tuning, "hello", listOf("hello", "help"))
        tuning.attachDecoder(id, DecoderEvent(0.31f, 98765, true, 5, false,
            listOf(DecoderCandidate(-2.25f, -8.5f, 5, 1, false, -6.75f), DecoderCandidate(-4f, -12f, 5, 1, true, null)), knownViaUser = true, wouldKind = 1, wouldIndex = 0, stockAutocorrect = 1, stockIndex = 0, liveIndex = 0, cascade = CascadeLog(status = 2, change = 1, waitMs = 12.5f, unsure = 1, setMask = 3, would = 2, wouldIndex = 0), ruleVersion = 2), listOf("hello", "hellp"))
        tuning.setCommitted(id, "hello"); tuning.finish(id, outcome, finalWord = "hello")
        val plain = open(tuning, "x", listOf("x")); tuning.finish(plain, outcome)
        val data = CollectData(StatsStore(), TimingLog { 20779L }, tuning)
        val text = CollectCodec.toText(data, mapOf("app_version" to "t"))
        assertTrue(text.contains("\"schema\":48") || text.contains("\"schema\": 48"))
        assertTrue(text.contains("\"decoder_fields\"") && text.contains("\"decoder_candidate_fields\""))
        System.getenv("VB_SAMPLE_OUT")?.let { java.io.File(it).writeText(text) }   // lets the offline analysis script be tried on the real writer's output
        val back = CollectCodec.fromText(text, { 20779L })
        assertEquals(text, CollectCodec.toText(back, mapOf("app_version" to "t")))
        val cl = back.tuning.ring.toList().first().decoder!!.cascade!!
        assertEquals(listOf(2, 1, 1, 3, 2, 0), listOf(cl.status, cl.change, cl.unsure, cl.setMask, cl.would, cl.wouldIndex)); assertEquals(12.5f, cl.waitMs)
        assertNull(back.tuning.ring.toList().last().decoder)
        val (e1, e2) = back.tuning.ring.toList()
        val d = assertNotNull(e1.decoder)
        assertEquals(0.31f, d.ms); assertEquals(98765, d.lexiconSize); assertTrue(d.personal); assertEquals(5, d.taps); assertEquals(2, d.ruleVersion, "schema 16: the rule version")
        assertEquals(0, d.finalIndex); assertEquals(1, d.committedIsFinal); assertEquals(1, d.finalIsTyped); assertTrue(d.knownViaUser); assertEquals(listOf(1, 0, 1, 0, 0), listOf(d.wouldKind, d.wouldIndex, d.stockAutocorrect, d.stockIndex, d.liveIndex))
        assertEquals(listOf(1.75f, 0f), d.candidates.map { it.touchLl }, "relative to the literal, 0.25 nat steps"); assertEquals(listOf(3.5f, 0f), d.candidates.map { it.uniLp })
        assertEquals(0f, d.candidates[0].lmWholeWordLogprob, "the literal has no model score: relative to the first entry that has one"); assertNull(d.candidates[1].lmWholeWordLogprob)
        assertEquals(listOf(true, false), d.candidates.map { it.equalsCommitted }); assertEquals(listOf(false, true), d.candidates.map { it.isLiteral })
        assertNull(e2.decoder)
        // a schema 2 document (no decoder element) loads
        val v2 = text.replace("\"schema\":23", "\"schema\":2").replace("\"schema\": 23", "\"schema\": 2")
        val old = CollectCodec.fromText(v2, { 20779L })
        assertEquals(2, old.tuning.ring.size())
    }

    @Test fun theCascadeLookIsLoggedFromTheModelsScoresWhateverTheSwitchSays() {
        val log = TuningLog { 20779L }
        fun event(unsure: Int, wouldKind: Int, wouldIndex: Int, lmLit: Float?, lmWord: Float?): CascadeLog {
            val id = open(log, "cst", listOf("cst", "cat"))
            val lit = DecoderCandidate(-1.0f, -12f, 3, 1, true, lmLit); val word = DecoderCandidate(-3.0f, -5f, 3, 1, false, lmWord)
            log.attachDecoder(id, DecoderEvent(0.2f, 10, true, 3, false, listOf(word, lit), wouldKind = wouldKind, wouldIndex = wouldIndex, cascade = CascadeLog(unsure = unsure, setMask = 3)), listOf("cat", "cst"))
            log.setCommitted(id, "cst"); log.finish(id, outcome, finalWord = "cst")
            return log.ring.toList().last().decoder!!.cascade!!
        }
        // the decoder would replace cst by cat; the model finds cat far likelier: it would agree (1)
        assertEquals(1, event(1, 1, 0, -20f, -6f).would)
        // the decoder would keep cst; the model likes cat: another candidate (2)
        assertEquals(2, event(1, 0, 1, -20f, -6f).would)
        // the decoder would replace; the model likes the literal: it would keep the literal (3)
        assertEquals(3, event(1, 1, 0, -6f, -20f).would)
        // not unsure: 0; no scores: stays -1
        assertEquals(0, event(0, 0, 1, -6f, -20f).would)
        assertEquals(-1, event(1, 1, 0, null, -6f).would)
        // a token the live path does not decide (would_kind 3): nothing
        assertEquals(-1, event(1, 3, 1, -6f, -20f).would)
    }

    @Test fun theUserPartOfEachDecoderCandidateIsExportedAndTheShadowMixtureUsesIt() {
        val tuning = TuningLog { 20779L }
        val hb = listOf(TuningCandidate(100, 0, 0, 3, 0, true, -3.1f, -7.3f, 2))
        val id = tuning.begin(0, 3, hb, "ngl", listOf("ngl"))
        tuning.attachDecoder(id, DecoderEvent(0.5f, 1, true, 3, false,
            listOf(DecoderCandidate(-3f, -5f, 3, 1, false, -6f, ngramLp = -5f, userLp = 0f),
                DecoderCandidate(0f, -14f, 3, 1, true, -16f, ngramLp = -9f, userLp = 5.1f, userWord = true))), listOf("not", "ngl"))
        tuning.setCommitted(id, "ngl"); tuning.finish(id, TuningOutcome(0, 0, false), finalWord = "ngl")
        val d = assertNotNull(tuning.ring.toList().single().decoder)
        assertEquals(listOf(0f, 5f), d.candidates.map { it.userLp }, "a difference already: rounded to 0.25 nat, not made relative")
        assertEquals(listOf(false, true), d.candidates.map { it.userWord })
        val text = CollectCodec.toText(CollectData(StatsStore(), TimingLog { 20779L }, tuning))
        assertTrue(text.contains("\"user_lp\"") && text.contains("\"user_word\""))
        assertEquals(text, CollectCodec.toText(CollectCodec.fromText(text, { 20779L })))
        // the shadow replay is CascadeRule.decide on the logged numbers: the user's slang the model dislikes is kept ...
        val cands = listOf(DecoderCandidate(-3f, -5f, 3, 1, false, null, ngramLp = -5f, userLp = 0f),
            DecoderCandidate(0f, -9f, 3, 1, true, null, ngramLp = -6f, userLp = 8f, userWord = true))
        val model = { j: Int -> if (j == 0) -6.0 else -16.0 }
        assertEquals(1, mixtureIndex(cands, listOf("not", "ngl"), listOf(0, 1), 1, model))
        // ... and without the user part (a document before the field existed) the rule is version 4's: replaced
        val v4 = cands.map { DecoderCandidate(it.touchLl, it.uniLp, it.letters, it.words, it.isLiteral, null, ngramLp = it.ngramLp) }
        assertEquals(0, mixtureIndex(v4, listOf("not", "ngl"), listOf(0, 1), 1, model))
        // no model score for the typed string: no decision
        assertNull(mixtureIndex(cands, listOf("not", "ngl"), listOf(0, 1), 1) { j -> if (j == 0) -6.0 else null })
    }

    @Test fun theSegmentRowRoundTripsWithNumbersOnly() {
        val tuning = TuningLog { 20779L }
        val id = open(tuning, "seeyou", listOf("seeyou"))
        tuning.attachDecoder(id, DecoderEvent(0.3f, 100, true, 6, true, listOf(DecoderCandidate(-2f, -8f, 6, 1, true, null)))
            .also { it.segment = SegLog(2, 0, 1, 2.5f, 4f, 0).also { s -> s.text = "see you" } }, listOf("seeyou"))
        tuning.setCommitted(id, "see you"); tuning.finish(id, outcome, finalWord = "see you")
        val text = CollectCodec.toText(CollectData(StatsStore(), TimingLog { 20779L }, tuning), mapOf("app_version" to "t"))
        assertTrue(!text.contains("see you") && !text.contains("seeyou"), "the strings are never stored")
        val s = CollectCodec.fromText(text, { 20779L }).tuning.ring.toList().single().decoder!!.segment!!
        assertEquals(listOf(2, 0, 1, 0, 1, 1), listOf(s.words, s.tapBounds, s.omitBounds, s.rank, s.committed, s.finalIs))
        assertEquals(2.5f, s.leadOne); assertEquals(4f, s.leadTyped)
    }

    @Test fun theReasonTheModelWasNotInPlayIsExportedPerWordAndReadBack() {
        val tuning = TuningLog { 20779L }
        val id = tuning.begin(0, 3, listOf(TuningCandidate(100, 0, 0, 3, 0, true, -3.1f, -7.3f, 2)), "ngl", listOf("ngl"))
        tuning.attachDecoder(id, DecoderEvent(0.5f, 1, true, 3, false, listOf(DecoderCandidate(0f, -14f, 3, 1, true, -16f)),
            cascade = CascadeLog(status = 4, unsure = 1, setMask = 1, asked = -1, modelWhy = 4)), listOf("ngl"))
        tuning.setCommitted(id, "ngl"); tuning.finish(id, TuningOutcome(0, 0, false), finalWord = "ngl")
        val text = CollectCodec.toText(CollectData(StatsStore(), TimingLog { 20779L }, tuning))
        val back = CollectCodec.fromText(text, { 20779L })
        assertEquals(4, back.tuning.ring.toList().single().decoder!!.cascade!!.modelWhy, "the 14th number of the cascade element")
        assertEquals(text, CollectCodec.toText(back))
        assertEquals(48, CollectCodec.SCHEMA)
    }
}
