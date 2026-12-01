# Word decoder prototype (phase 2): design, simulator and measurements

Branch `p2-decoder`. Two Gradle modules: `:engine` (package `dev.vibeboard.engine.decode`: geometry, touch model, lexicon trie, unigram model,
beam decoder; pure JVM, Java 17 bytecode, nothing the keyboard's minSdk 21 lacks; the app depends on it and runs it in shadow mode, section 8) and
`:engine-eval` (simulator, evaluation runner, baselines, n-gram model, export reader, host adapter of the on-device model; tools for the dev VM that the
app does not include). Sections 1 to 7 were measured offline on a dev VM against simulated typing. Nothing in them is a measurement of the phone, and
the simulated typist is one typist's touch statistics (the maintainer's, not published here) plus assumptions that are listed below. Wherever this
document says "the user" or "the export" in sections 1 to 7 it means that one export.

Contents: 1 what exists and how to rerun it; 2 data; 3 the model and every judgment call; 4 the simulator; 5 results; 6 limits of
simulation and what the phone should log; 7 unfinished; 8 shadow mode on the phone.

## 1. What exists

| Part | File |
|---|---|
| Key geometry (the user's layout, or any export profile's key table) | `engine/.../Geometry.kt` |
| Touch model: fit from per-key sums, hand-made, density, sampling | `engine/.../TouchModel.kt` |
| Lexicon trie (built from sorted words, no per-node objects), character model, unigram model | `engine/.../Lexicon.kt`, `LanguageModel.kt` |
| Beam decoder | `engine/.../Decoder.kt` |
| Export reader, held-out validation of the touch model on the real tap sample | `engine-eval/.../ExportReader.kt`, `TouchValidation.kt` |
| N-gram model | `engine-eval/.../NgramLm.kt` |
| Adapter to the on-device model (host build of `libvb_llm.so`) | `engine-eval/.../RealLm.kt`, `engine-eval/src/main/kotlin/dev/vibeboard/llm/HostNativeLlm.kt` |
| Baselines: literal key, personal hit regions, plain edit-distance corrector | `engine-eval/.../Baselines.kt` |
| Typing simulator | `engine-eval/.../Simulator.kt` |
| Evaluation runner and metrics | `engine-eval/.../Eval.kt`, `EvalMain.kt` |
| Shadow mode in the keyboard | `app/src/main/java/dev/vibeboard/shadow/` (section 8) |

Unit tests: `engine/src/test` (decoder cases, touch model) and `engine-eval/src/test` (language models, plain corrector, simulator and scoring, export
parsing), 27 in all. Run `./gradlew :engine:test :engine-eval:test`.

Rerun (all on the dev VM; the export is read from the path in `VB_EXPORT`, never copied; data directory from section 2):

```
./gradlew :engine-eval:installDist
CP='engine-eval/build/install/engine-eval/lib/*'
java -cp "$CP" dev.vibeboard.engine.decode.EvalMainKt touchval          # touch-model validation (section 5.1)
java -cp "$CP" dev.vibeboard.engine.decode.EvalMainKt selfcheck         # simulator calibration (section 4)
java -cp "$CP" dev.vibeboard.engine.decode.EvalMainKt run data=$DATA split=test words=5000 seed=1001 systems=SYSFILE > shard1.res
java -cp "$CP" dev.vibeboard.engine.decode.EvalMainKt merge --csv shard*.res   # adds shards up, prints the table
```

`SYSFILE` has one system per line: `label kind key=value ...` with kind `literal`, `hit`, `plain1`, `plain2` or `dec` (keys: `lm=uni|ngram|real`,
`alpha`, `margin`, `beam`, `prune`, `edits`, `topk`, `tk`, `moves`, `touch=personal|half|group|printed|printedL`, `tscale`, `hidden`, `hsprior`, `pot`,
`ooctx`); global keys `tail=W,S` (the typist's wide component), `dtail=W,S` (the decoding systems' touch models'; both default to the app's 4 % at 4 times), `spread` (default 1), `unk`, `charw`, `ool`, `lexicon`. The real model needs
`-Dvb.llm.lib=<libvb_llm.so> -Dvb.llm.model=<gguf>`. Shards with different `seed=` are independent and run in parallel (one JVM each).
The seeds used for tuning (dev text) and for the final table (test text) are disjoint.

## 2. Data (downloaded on the VM at run time, never committed)

| Use | Source | License as stated by the source |
|---|---|---|
| Lexicon: 100,000 words with counts (conversational) | FrequencyWords `en_full` (OpenSubtitles 2018 word counts) | README: code MIT, content CC-BY-SA-4.0 |
| Junk filter for the lexicon (rank only, none of its counts used) | Norvig `count_1w.txt` | no license stated for the data |
| Text for the n-gram and for the simulated sentences | OpenAssistant oasst1 English messages (both roles) | Apache-2.0 |
| | GoEmotions (Reddit comments) | Apache-2.0 (dataset card) |
| | Anthropic hh-rlhf, human turns | MIT |

Conflict between the spec and reality: the spec asks for a permissive license for the word list; the best conversational list is CC-BY-SA-4.0
(attribution and share-alike) and contains estimated contraction counts (FrequencyWords splits "don't" into "don" and "'t"; the contractions were
rebuilt from the clitic totals, so their counts are estimates). The list is used only to build the lexicon inside the evaluation; it is not in the
repository, and the document contains only aggregate results. Anyone shipping a dictionary derived from it must follow CC-BY-SA; the keyboard
itself should keep using its own dictionary (the same question exists for the OpenSubtitles terms). Cleaning: lower case, letters and apostrophe
only, punctuation removed, sentences of 3 to 30 words, no digits, split by source document (not by line) 85 / 7.5 / 7.5 % into train (3.6 M tokens, 20 MB),
dev (332 k tokens, used for every tuning decision) and test (326 k tokens, used only for the final table). The lexicon covers 98.1 % of test tokens.

## 3. The model and the judgment calls

**Channel.** The decoder chooses the string `w` that maximizes `log P_LM(w | previous words) + alpha * log P(touches | w)`; the second term
is a sum over alignments (here the best alignment) of the touches with the letters of `w`.

**Touch model** (`TouchModel.kt`). Per key a two-scale Gaussian mixture in key-width units plus a uniform share over the keyboard: 96 %
a core Gaussian, 4 % a wide Gaussian (3 times the covariance), 0.2 % uniform; the mean is the key center plus a learned offset, the covariance
`Sigma` is fitted from the export's statistics cells (all tiers, all profiles with the same letter geometry) and then shrunk
toward the key's row-and-hand group (10 pseudo-taps for the mean, 15 for the covariance) and the groups toward the pooled letters (30). Keys without
data (the digits, mostly) take their group. The space bar: vertical offset and spread are fixed at truncation-corrected values
estimated from the export (not published), horizontal ones come from the cells. The simulated typist and the decoder use the same fitted model with the covariance
scaled by `spread` (default 1: as fitted; section 4); "wrong model" runs scale the decoder's covariance, use the half-sample fit, the row-and-hand-only fit or the
printed centers. Digits are keys like any other, so "5 for t" is an ordinary touch whose density under `t` is small but not negligible
(the wide component and the uniform share provide the tail).

**Lexicon and language models** (`Lexicon.kt`, `LanguageModel.kt`). A trie over the 100,000 words (apostrophe inside words allowed). Three models
with one interface, `score(context, candidates)`:
1. *Unigram*: the lexicon's counts, `(1 - u)` of the mass, with `u = 0.02` reserved for strings that are not in the lexicon.
2. *Trigram*, interpolated absolute discounting (D = 0.75), backing off to the lexicon unigram; trained on the 20 MB train text in about ten
   seconds. Out-of-lexicon words are one class (UNK) whose probability in each context is learned from the text like any word's.
3. *Real model* (`RealLm.kt`): the on-device model (LFM2.5-350M Q4_K_M) through the host build of `libvb_llm.so`, whole-word log probabilities for a
   list of candidates given the committed words as text; it scores any string, so the literal needs no special handling. Results are cached.

**Unknown words and the literal.** The string of keys under the touches (the literal) is always a hypothesis. A word outside the lexicon costs
`log P_LM(UNK | context) + w_c * log P_chars(string)`, where `P_chars` is a character trigram trained on the lexicon's word types (so a plausible name
costs about 2 nats per letter, a random string more) and `w_c = 1` (the weight was varied, 5.3). The literal's touch term is the all-match alignment
(each touch on the key under it), the same channel as for any word, so the two terms are comparable. A lexicon word that equals the literal is the same
hypothesis (the better of the two touch scores). The reserved mass `u` barely matters (0.02 against 0.15 changed the false-correction rate by under
0.1 point, section 5.3): the character-model term dominates.

**Moves of the beam search** (`Decoder.kt`; trie search with per-touch pruning to keys within 9 nats of the touch's best key, beam 96, at most 2 edits).
The substitution by a neighboring key and the number-row slip are not moves: they fall out of the touch model. The other moves have per-letter
probabilities set from the export's counters of labeled words (a small number of extra taps, missed letters and transpositions among about
1.7 thousand labeled words; none with a missed doubled letter; the counts and the resulting rates are the typist's own and are not published here;
`MoveModel.fromCounters` computes them from any export):

| Move | Probability | How set |
|---|---|---|
| spurious touch (insertion), before any intended letter | per letter, from the counters | extra-tap words / labeled words / average letters per word; the touch's density is a mixture of a repeat of the previous key, a neighbor of it and anywhere, with shares from the counters, add-one smoothed |
| omitted letter, not a repeat of the previous letter | per letter, from the counters | missed-letter words / labeled words / average letters per word |
| omitted letter that repeats the previous one (doubled letter) | per doubled letter | 8 times the other: the spec says doubled letters are likelier, the export has no example, so the factor is an assumption |
| two adjacent letters touched in swapped order | per adjacent pair, from the counters | transposed words / labeled words / average pairs per word |
| apostrophe | free (cost 0) | the keyboard has no apostrophe on the letter layer: `dont` = `don't`; the lexicon decides |
| space bar touch that landed on a letter (a space hidden inside the token) | no extra cost; the touch's density under the space key is the cost | splits the token into two lexicon words; one hidden space per token |

The same counters give the simulator's rates (section 4), so the decoder's priors are matched to the simulation; `moves=` scales them for the
sensitivity runs.

**Decision rule and margin.** All hypotheses (lexicon words from the search, the literal, and two-word splits) are ranked by the combined score.
The literal is replaced by the best other hypothesis only if that hypothesis beats it by `margin` nats; the top three of the ranking go to the strip.
`alpha` and `margin` are chosen on dev text by minimizing "wrong after correction plus twice the false-correction rate" (a false correction costs
three times a missed one: the user must notice and undo it); the curve is in section 5.3. When the best other hypothesis differs from the literal only
by apostrophes (`dont` / `don't`, `its` / `it's`) it needs its own margin, `apostropheMargin`: the touches are identical, so with 0 only the language model decides, and the
context does (`its` stays after "of", `it's` wins after "we"; unit test). The code default is 0 (most rows below); the dev runs found 2 nats better and it is the recommended value (5.3). Case: the decoder is case-insensitive and returns lower case; the caller gives
the replacement the typed case pattern (`CaseUtil.apply`: `Teh` gives `The`, `TEH` gives `THE`). Names, slang and typos the user keeps are protected only
by the margin and the unknown-word term.

**Not built.** The mirror case (a space pressed inside a word, two tokens to merge): the decoder needs nothing new for it (decode the concatenated touches
as one token), but the export used shows none (`space_for_letter` is absent) and the simulator never produces it, so the caller-side merge rule is
untested.

## 4. The simulator

`Simulator.kt`, deterministic for a seed. Sentences come from the held-out text (dev text for every tuning run, test text for the final table; the
seed sets of the two are disjoint). For each word:

- one touch per letter, drawn from the user's fitted touch model (section 3) for the key aimed at; apostrophes are never touched (the layout has none);
- the mistakes the touch model does not produce, at the per-word rates of the export (counters of its labeled words, not published here): an extra touch
  (a repeat of the previous key, a neighbor of it, or any letter, by the measured shares), a missed letter (a doubled letter 8
  times as likely: assumption), two adjacent letters swapped;
- substitutions by a neighboring key and number-row slips arise from the touch model itself (a touch aimed at `t` that lands on `5` is a
  literal `5`); a touch that lands on shift, backspace, enter or symbols is drawn again (up to three times: the typist would notice);
- between words a touch aimed at the space bar, drawn from the space model; if it lands on a letter key the two words become ONE token
  (a missed space; how often depends on the typist's space model: on public taps, How We Type, 2.6 % of the taps aimed at Space land on a letter key); a space that lands on any other
  key is drawn again;
- words that are not in the lexicon: those of the text itself (1.9 % of tokens) plus words drawn, by frequency, from the out-of-lexicon types
  of the train text (names, slang, abbreviations, e.g. "lol"), replacing ordinary words, up to 2.5 % of tokens in all. These are strings the user
  keeps, so the right output is the typed string;
- the language model sees the words committed so far in the sentence by the system under test (its own mistakes included); `ctx-true` in section 5.3
  uses the true words instead.

**Calibration.** The simulated typist is drawn from the fitted model with the covariance as fitted (`spread=1`, the default: nothing is calibrated in the
code). Whether drawn taps are noisier than the labeled tap sample of an export can be checked with `EvalMain selfcheck` (the wrong-key rate of the sample
against that of taps drawn from the fitted model; `spread=A,B,...` scans several factors); an operator who finds the drawn taps noisier than their own
sample may pass a `spread` below 1 on the command line. That is the operator's choice against their own data, and no such value is built into the code or
published here (the rates of the sample are not published either, section 5.1). The decoder gets the same model by default. `tail=W,S` sets the
typist's wide component (share, variance factor) and `dtail=W,S` that of every decoding system's touch model; both default to the app's tail
(`TapFieldParams.TOUCH_TAIL_WEIGHT` x `TOUCH_TAIL_SCALE`: 4 % at 4 times the covariance, fitted on public How We Type taps), so a run can give the
typist a different tail from the one the decoder assumes.

## 5. Results

All rates are percentages. "Token" = the touches between two registered spaces (98,188 words in 96,193 tokens on test; a token with a missed
space holds two words). Definitions: *wrong after correction* = tokens whose output is not the intended string (apostrophes count); *wrongly
changed* = tokens that were typed right (the keys under the touches spell the word, apostrophes ignored) and whose output is neither the typed string
nor the intended one, as a share of the typed-right tokens (second figure: among the out-of-lexicon words); *still wrong* = share of the typed-wrong
tokens (a letter slip, extra, missing or swapped letter; missed-space tokens are counted separately) whose output is not the intended string;
*top-3* = intended string among the three best hypotheses (the literal included); *missed space* = share of the tokens that hide one space
(1,902 of them, 2.0 % of tokens: a little under the intended share because the space spread is scaled with the rest) that come out as the two
intended words. Time = decoder milliseconds per token, JVM 17 on a 30-core x86 server, after warm-up.

### 5.1 The touch model against the real tap sample

The touch model was validated against the uniform reservoir of labeled taps in one typist's export (the maintainer's, taken on one phone and one key
geometry): five folds, each fold fitted from the other four (the statistics cells contain the sample's taps and are not used here); held-out log-likelihood
per tap, split by thumb. The variants compared were: an isotropic Gaussian at the printed key centers; the row-and-hand group only (mean and covariance);
per key without shrinkage; per key shrunk toward its group; per key shrunk plus the tail (4 %; the factor is the `tail=` option, default the app's), which is the model used; and
heavier tails (10 % and 20 % at 5 times). The personal model beat the printed isotropic one clearly; most of the gain was already in the row-and-hand
group, the per-key part added a little, and the heavier tails were worse. The key decision on the same folds was also compared (nearest printed
center, nearest shifted center as in the personal hit-region rule, most likely key under the model): the shifted center and the model both made
clearly fewer wrong decisions than the printed center.

The numbers of this validation, the fitted offsets per hand and row, the space bar's offset and spread, and the counts of the sample are the typist's
personal touch statistics and are **not published in this repository**. They can be reproduced from an export of one's own phone
(`EvalMain touchval`, see section 1). The sample has almost no number-row taps, so number-row slips are not measured here; they enter only through
the model's wide component.


### 5.2 Main table (test text, simulated typing, 96,193 tokens, 14 independent shards)

| System | wrong after correction | wrongly changed (typed-right) | of which out-of-lexicon words | still wrong (typed-wrong) | out-of-lexicon tokens wrong | top-3 | missed space recovered | ms / token |
|---|---|---|---|---|---|---|---|---|
| literal (nearest printed key) | 27.02 | 0 | 0 | 100 | 37.0 | 73.0 | 0 | 0.001 |
| personal hit regions (nearest shifted center) | 17.08 | 2.50 | 2.9 | 50.2 | 22.3 | 82.9 | 0 | 0.004 |
| plain corrector, edit distance <= 1 | 13.39 | 2.11 | 63.9 | 39.5 | 77.8 | 88.8 | 0 | 0.015 |
| plain corrector, edit distance <= 2 | 12.10 | 2.52 | 81.9 | 32.7 | 89.5 | 90.5 | 0 | 0.044 |
| decoder, unigram (alpha 1.6, margin 3) | 4.53 | 0.85 | 12.1 | 14.9 | 44.9 | 98.5 | 88.2 | 0.30 |
| decoder, unigram, apostrophe margin 3 | 4.33 | 0.52 | 12.1 | 14.9 | 44.8 | 98.5 | 88.2 | 0.30 |
| decoder, n-gram (alpha 1.6, margin 1.5) | 3.07 | 0.61 | 14.7 | 9.7 | 46.5 | 98.7 | 90.5 | 0.26 |
| **decoder, n-gram, apostrophe margin 2 (recommended)** | **3.04** | **0.47** | **14.6** | **9.7** | **46.5** | **98.7** | **90.5** | **0.26** |
| the same, beam 32 | 3.06 | 0.47 | 14.4 | 9.7 | 46.3 | 98.7 | 90.4 | 0.17 |
| decoder, n-gram, eager (alpha 1.3, margin 0) | 2.87 | 1.09 | 31.5 | 7.3 | 57.2 | 98.7 | 90.4 | - |
| decoder, n-gram, cautious (alpha 1.6, margin 4) | 3.59 | 0.44 | 8.9 | 12.4 | 42.8 | 98.7 | 90.2 | - |
| decoder, on-device model (alpha 1.3, margin 3; 8,658 tokens, section 5.4) | 2.77 | 0.19 | 6.0 | 8.9 | 47.8 | 98.6 | 88.0 | 86 |

Rows without a note were run with an apostrophe margin of 0; times are one thread on a quiet VM (section 5.5), the on-device model's is per token with 4 threads.
Reading it: the literal (nearest printed key) is wrong for 27 % of the tokens; the personal hit-region rule cuts that to 17 %; a plain autocorrect
fixes more (12 to 13 %) but changes 2 % of the correct words and ruins 64 to 82 % of the correct names and slang (the out-of-lexicon column). The recommended
decoder (n-gram) leaves 3.0 % wrong, 9 times fewer than the literal and 4 times fewer than the plain corrector, while changing 0.47 % of the correct
words (234 of the 338 changes are out-of-lexicon words: 14.6 % of them; 104 are ordinary words: 0.15 %) and putting the intended string in the strip's top three for 98.7 %.
Of the 2,929 wrong tokens of the n-gram decoder with apostrophe margin 2: about 1,140 are out-of-lexicon tokens (some 900 typed with a slip, which the decoder
cannot repair by design since it produces lexicon words or the literal, and 234 false corrections), 104 are false corrections of ordinary words, 227 are
missed-space tokens, and about 1,450 are ordinary typed-wrong words that were not fixed. The unigram decoder is 1.5 points worse than the n-gram (context
matters: 0.85 % false corrections against 0.61 %, both with apostrophe margin 0). The out-of-lexicon floor is the literal's own error: 37 % of those words are
typed with a slip, and no lexicon decoder can fix them; the decoder adds about 9 points to that 37 % by changing correct names.

### 5.3 Sensitivity (dev text, simulated typing, 48 k to 62 k words per row; tuning decisions come from here, never from the test text)

**Operating point (alpha, margin).** Rows: wrong after correction / wrongly changed (% of typed-right) / still wrong (% of typed-wrong); the rule
picks the minimum of "wrong + 2 x false corrections as a share of all tokens" (a false correction counts three times).

| LM | alpha | margin (nats) | wrong | wrongly changed | still wrong |
|---|---|---|---|---|---|
| n-gram | 1.6 | 0 | 2.87 | 0.74 | 8.3 |
| n-gram | 1.6 | 1 | 2.95 | 0.61 | 9.0 |
| **n-gram** | **1.6** | **1.5** | **2.99** | **0.53** | **9.5** (minimum of the rule) |
| n-gram | 1.6 | 2 | 3.08 | 0.50 | 9.9 |
| n-gram | 1.6 | 3 | 3.27 | 0.44 | 10.9 |
| n-gram | 1.6 | 4 | 3.55 | 0.42 | 12.0 |
| n-gram | 1.6 | 8 | 4.94 | 0.35 | 18.1 |
| n-gram | 1.6 | 12 | 6.93 | 0.32 | 26.4 |
| n-gram | 1.3 | 0 / 2 / 4 | 2.83 / 2.91 / 3.10 | 1.13 / 0.78 / 0.49 | 7.0 / 8.3 / 10.0 |
| n-gram | 2.0 | 0 / 2 | 3.23 / 3.67 | 0.51 / 0.42 | 10.5 / 12.6 |
| unigram | 1.6 | 0 / 2 / **3** / 6 | 3.97 / 4.29 / **4.45** / 5.52 | 1.24 / 0.95 / **0.84** / 0.76 | 11.3 / 13.5 / **14.5** / 19.2 |

The curve is flat near its minimum: from margin 0 to 4 the total wrong tokens move by 0.7 point while the false corrections halve (0.74 to 0.42 %) and the
missed corrections grow by half (8.3 to 12.0 % of typed-wrong). Beyond margin 6 everything gets worse: missed corrections grow without any more protection,
because the false corrections that remain are mostly the apostrophe pairs (`its` / `it's`, `ill` / `i'll`, `were` / `we're`) and proper names: at margin 12 34 of 37 false
corrections (per 11,666 typed-right tokens) are apostrophe-only, whose margin is waived (below); at the operating point 35 of 62. Recommended operating point: **n-gram, alpha 1.6,
margin 1.5 nats, apostrophe margin 2 nats** (the real model: alpha 1.3, margin 3, section 5.4), with the move probabilities of section 3; a "cautious" setting
(margin 4: 0.42 % false corrections, 12 % of typed-wrong words not fixed) if false corrections are felt as much worse than the 3 times assumed here; an "eager" one
(alpha 1.3, margin 0) minimizes wrong tokens but changes 1.1 % of correct words and 31 % of the correct names.

**Apostrophe margin** (dev, n-gram alpha 1.6, margin 1.5; 24 k words): a replacement that differs from the literal only by apostrophes needs this many nats:

| apostrophe margin | 0 | 1 | 2 | 3 | 5 | never |
|---|---|---|---|---|---|---|
| wrong | 2.94 | 2.92 | 2.91 | 3.01 | 3.13 | 3.86 |
| wrongly changed | 0.50 | 0.45 | 0.39 | 0.38 | 0.34 | 0.22 |

(unigram, margin 3: 4.30 / 4.10 / 4.98 wrong for 0 / 3 / never, 0.80 / 0.47 / 0.17 % false corrections.) A little protection is better than none: the language model alone decides these pairs and gets some of them wrong;
with 2 nats the false corrections fall from 0.50 to 0.39 % on dev, and from 0.61 to 0.47 % on the test text (same typed streams). The first rows of the
test table were run with 0 and are kept as they were; the apostrophe margin is the only change made after them, and it was chosen on dev.

**Touch model** (test text, alpha 1.6, margin 1.5; the same rows on dev agree to 0.1 point):

| Decoder's touch model | wrong | wrongly changed | still wrong | missed space recovered |
|---|---|---|---|---|
| personal per key (the model used) | 3.07 | 0.61 | 9.7 | 90.5 |
| personal, row-and-hand group only | 3.19 | 0.62 | 10.1 | 90.0 |
| printed key centers for the letters, personal space bar | 3.82 | 0.72 | 12.2 | 86.3 |
| printed key centers, isotropic everywhere | 5.21 | 0.72 | 12.3 | 17.8 |
| personal, missed-space hypothesis off | 4.88 | 0.60 | 9.8 | 0 |
| printed centers, missed-space hypothesis off | 5.57 | 0.71 | 12.3 | 0 |

The personal letter model is worth 0.7 point of wrong tokens and 0.1 point of false corrections (typed-wrong words left unfixed:
12.3 against 9.7 %: a fifth fewer), most of it already in the row-and-hand group; the personal space bar is worth much more, because the missed spaces land
on b and n in a narrow band and the printed bar model does not know it (18 % recovered against 90 %), but that is a statement about this simulation's 2 %
missed spaces. Estimation error: a model fitted from half of the tap sample (half the taps) leaves 3.32 against 3.12 on dev (missed spaces 82 against 90 %,
because the sample has few space taps); a decoder that assumes a covariance 0.7 or 2.0 times the true one: 3.24 / 3.14 against 3.12 (0.85: 3.17; 1.2 and 1.5: 3.10).

**Moves, space hypothesis, search** (dev, n-gram, alpha 1.6, margin 2; base row: 3.12 wrong, 0.51 % false corrections, 10.0 % still wrong, 0.35 ms):

| Change | wrong | wrongly changed | still wrong | ms per token |
|---|---|---|---|---|
| move probabilities x 0.1 / x 0.3 / x 3 / x 10 | 3.59 / 3.36 / 3.05 / 3.05 | 0.43 / 0.45 / 0.65 / 0.91 | 12.1 / 11.1 / 9.2 / 8.4 | 0.29 / 0.28 / 0.33 / 0.40 |
| hidden-space hypothesis off | 5.01 | 0.51 | 10.1 | 0.26 |
| hidden-space prior -4 / +4 nats | 3.16 / 3.11 | 0.51 | 10.0 | 0.26 / 0.24 |
| beam 8 / 16 / 32 / 64 / 200 | 3.29 / 3.18 / 3.14 / 3.13 / 3.12 | 0.51 | 10.7 / 10.2 / 10.1 / 10.0 / 9.95 | 0.13 / 0.14 / 0.18 / 0.23 / 0.39 |
| touch pruning 5 / 7 / 9 (base) / 12 nats | 3.74 / 3.31 / 3.12 / 3.10 | 0.48 / 0.50 / 0.51 / 0.51 | 12.6 / 10.8 / 10.0 / 9.9 | 0.13 / 0.16 / 0.35 / 2.7 |
| at most 1 / 2 (base) / 3 edits | 3.17 / 3.12 / 3.12 | 0.50 / 0.51 / 0.51 | 10.2 / 10.0 / 10.0 | 0.15 / 0.35 / 0.39 |
| shortlist size 5 / 10 / 40 (base 20), none by touch alone | 3.12 for all | 0.51 | 9.96 | 0.25 to 0.29 |
| no unigram bound in the beam order / half / double | 3.15 / 3.13 / 3.14 | 0.51 | 10.1 / 10.0 / 10.1 | 0.47 / 0.29 / 0.29 |
| true previous words as context instead of committed ones | 3.10 | 0.50 | 9.9 | 0.27 |

The moves matter little to the totals but trade off like a margin does (x 0.3 or less misses more corrections; x 10 changes more correct names). The
hidden-space hypothesis is worth 1.9 points. Beam 32, pruning 9 nats and at most 2 edits are enough; the decoder time is under 0.4 ms per token here,
seven times under the 2 ms target on a quiet VM (section 5.5). Wrong context
(committed words rather than true words) costs 0.02 point.

**Unknown words** (dev, n-gram): the reserved mass `u` of 0.02 / 0.06 / 0.15 gives 3.11 / 3.14 / 3.17 wrong and 0.52 / 0.50 / 0.48 % false corrections at
alpha 1.6, margin 2: not a lever. The weight of the character model for an unknown string matters: 0.5 / 0.75 / 1 / 1.25 / 1.5 times gives 5.7 / 3.8 / 2.9 / 2.9 / 3.1
wrong and 0.31 / 0.36 / 0.50 / 0.96 / 1.40 % false corrections at alpha 1.6, margin 1.5: below 1 the literal becomes too cheap (so nothing is corrected), above 1 it
becomes too expensive (so names are changed); 1 is also the minimum of the cost rule, with no tuning needed.

### 5.4 The on-device model

LFM2.5-350M (Q4_K_M) through the host build of the `:llm` library, used as the language model of the same decoder (the shortlist of about 28 words and the
literal are scored as whole words given the committed words as text, up to 24 of them; the model sees lower-case text without punctuation, with its priming
prefix; scores are cached). Costly, so it ran on a smaller sample: operating point chosen on a separate dev sample of 5,524 tokens by the same rule (alpha 1.3,
margin 3: cost 3.46; alpha 1.6, margin 1.5: 3.49; alpha 1.0: 3.9 to 4.1; alpha 2.0: 4.2 to 4.3), then 8,658 tokens of test text (8 shards, seeds disjoint from
dev), all systems on the same typed streams:

| System (test, 8,658 tokens) | wrong | wrongly changed (typed-right 6,428) | of which out-of-lexicon | still wrong | top-3 | missed space recovered (191) |
|---|---|---|---|---|---|---|
| literal | 27.05 | 0 | 0 | 100 | 73.0 | 0 |
| unigram (1.6 / 3) | 4.53 | 0.72 | 13.4 | 15.0 | 98.3 | 85.3 |
| n-gram (1.6 / 1.5) | 3.33 | 0.62 | 15.7 | 10.4 | 98.4 | 86.9 |
| **on-device model (1.3 / 3)** | **2.77** | **0.19** (12 tokens) | 6.0 | 8.9 | 98.6 | 88.0 |
| on-device model (1.6 / 1.5) | 2.86 | 0.20 | 6.0 | 9.3 | 98.5 | 88.0 |

(apostrophe margin 0 in all rows.) The on-device model gives the fewest false corrections by a factor of three and the lowest wrong rate, because it knows
names, slang and contractions in context that the lexicon-bound n-gram calls unknown. The sample is small: 12 false corrections give a 95 % interval of
roughly 0.1 to 0.35 %, and the wrong rate is good to about +-0.35 points; the n-gram here is in-domain, the model is not. Cost: about 60 ms per scoring call
(14 candidates on average, 1.4 calls per token, 4 threads, a quiet-ish VM; about 110 ms at 8 processes in parallel), so about 85 ms per token on the VM
against 0.2 ms for the search, which is therefore not the cost; on the phone expect more (the phone measurements of the `:llm` work apply, not repeated here). In a keyboard
the model would score fewer candidates (the beam's top few), and only when the literal is not obviously fine.

### 5.5 Speed of the search

One thread, JVM 17, 100,000-word lexicon, after warm-up, 7,825 test tokens, quiet VM (n-gram language model, hidden-space hypothesis on):

| Setting | ms per token | wrong |
|---|---|---|
| beam 96, at most 2 edits (default) | 0.26 | 3.16 |
| beam 32 | 0.17 | 3.17 |
| beam 16 | 0.14 | 3.22 |
| beam 32, 1 edit | 0.09 | 3.23 |
| beam 32, touch pruning 7 nats | 0.12 | 3.30 |
| unigram, beam 96 | 0.30 | 4.55 |
| plain corrector, edit distance 1 / 2 | 0.015 / 0.044 | 13.6 / 12.5 |

The target was under 2 ms per token for a 100,000-word lexicon on the VM: met by a factor of seven; the unit test (100,000 random pseudo-words, a harder trie)
measures about 1.6 ms. These are x86 server cores; the phone will be slower by a factor that this document cannot give.

## 6. What simulation cannot show, and what the phone should log next

Cannot show:
1. **Real taps are not independent draws.** The touch model is static per key; the export also records the previous tap, the gap, the hand, the
   touch ellipse and orientation (not used here). Correlated errors (a whole word drifting, one-handed typing, walking) are absent; the validation on
   real taps (5.1) checks only the per-tap distribution, not word-level behavior. The simulator is also calibrated to be a little noisier than the labeled
   sample, which is biased toward correct taps.
2. **The real error mix.** Missed doubled letters, spaces typed for letters and number-row slips have no or almost no data (none, none, almost none), so their
   rates here are assumptions (section 3); spelling and word-choice errors (the export's `rejected` class) and slips that
   happen to spell another real word are not simulated; the labeled words are a biased sample of all typing.
3. **The text.** The sentences are lower-case English from assistant chats and Reddit comments with punctuation and digits removed: no capitals, no
   numbers, URLs, emoji, code, other languages, names beyond the corpus; the user's messages and commands will differ. The n-gram is trained on text of the
   same kind as the test sentences (optimistic) while the lexicon comes from subtitles (a domain mismatch, realistic); the on-device model is used as is.
4. **Context and behavior.** The user sees the strip, undoes false corrections, retypes and learns the keyboard; the committed context in real use differs from
   the simulated one; nothing here measures how annoying a false correction is (it is weighted 3 times a miss in the operating-point rule, a guess).
5. **The out-of-lexicon words.** Drawn from the train text's rare types by frequency; the user's real kept strings (names of people, abbreviations,
   code words, dialect) may be less word-like and so easier or harder to protect.
6. **Time.** Measured on x86 and JVM 17; the phone runs Kotlin on ART on ARM, with other work in the keyboard, and the real model costs about 60 ms
   per scoring call on this VM (5.4), to be measured on a phone.

What the phone should log next (numbers only, no text, in the existing collect export):
- **Shadow decoding** in the keyboard (the decoder runs, the stock corrector decides): per word, whether the decoder's output equals the committed word,
  its rank among the top three, the score gap to the literal (to pick the margin on real text), the number of touches and whether the hidden-space gate
  fired; whether the user undid or edited the word within the next two words. This gives the true wrong-after-correction and false-correction rates on
  the user's own text, which no simulation can.
- **Tap sequences in word order** (offset from the intended key, gap to the previous tap, side, no letters), kept with the final word's length and
  class, so that the simulated typist can be replaced by replaying real words; today's sample is an unordered reservoir.
- **Counters for the rare classes**: doubled letters missed, space taps that landed on a letter (with the position along the bar) and letter taps that
  landed on the bar, digits pressed for letters, apostrophes typed against omitted (long-press or symbols page), extra taps by kind, rejected words by cause.
- **The space bar**: confirm that `sample_space` is present in the next export (it was added after the export used here); the space cells are cut off at the
  bar's top edge, so the vertical spread used here is a truncation-corrected value, not a direct measurement.
- **Decoder and model latency** on the phone (histograms per token), and the share of kept out-of-dictionary words (with a few features: capitalized,
  contains an apostrophe) to set the unknown-word term and the margin on real data.

## 7. Unfinished

- Nothing is in the app: no Android integration, no preference, no dictionary loading from the keyboard's own format, no case handling in a real input path.
- The merge of a space pressed inside a word (section 3, not built); at most one hidden space per token; the beam keeps the best alignment, not the sum.
- Touch timing, the previous-tap regression terms, speed bins and thumb inference from the touch ellipse are not used by the decoder.
- The tuning grids are coarse and the operating point is one setting per language model; alpha and margin interact with the unknown-word term, which was
  varied but not co-optimized. The n-gram is in-domain; the real-model numbers rest on a small sample (5.4).
- The word list carries a share-alike license and estimated contraction counts (section 2); a shipped dictionary needs its own source.
- Case, punctuation, digits, emoji and other languages are not simulated.

## 8. Shadow mode on the phone

Setting `vb_decoder_shadow` (default on; a switch on the Vibeboard data screen). The decoder runs next to the keyboard for every committed token whose taps are
known and logs numbers about what it would have done; nothing the user sees depends on it. The numbers are attached to the token's existing tuning-log
event (schema 3, docs/vibeboard-collect-schema.md, section "tuning"); an offline analysis script (not in this repository) reads them.

**Where it hooks in.** InputLogic already calls `LlmGlue.onCommit` just before a word is committed, before the collector sees the commit. There the glue asks
`DecoderShadow.capture` (main thread: copies the points of the composing word's taps, nothing else); the decoder and the log run on a daemon thread of
minimum priority (`vb-decoder`); the lexicon is built on another (`vb-lexicon`), the touch model on the collection's thread. Every entry point swallows
exceptions and counts failures in the timing log (`decoder_failed`, `decoder_skipped_taps`, `decoder_skipped_layout`, `decoder_lexicon_*`). With the setting
off `capture` is never called, the lexicon is dropped and the glue behaves as before (unit test).

**The taps.** Added to the collect package, read-only: `Collector.composingTaps(typed)` (and `VbCollect.composingTaps`), a copy of the composing word's taps
in order, number-row taps and bottom-row letter taps included, or null unless every character came from a tap of a letter or digit key and the taps spell
exactly the composing text. Words with an apostrophe or other character that is not a tap (a popup key), re-opened words, pasted text and layouts without
the 26 letters are not decoded (counted). Also added: `TuningLog.begin(..., typed, words)`, `setCommitted`, `attachDecoder`, `attachDecoderLm`,
`finish(id, outcome, finalWord)`; the collector passes the final word at each place it finishes an event (the committed word; for a re-opened word the word that
replaced it; after a reverted autocorrection the typed string; unknown when the text was edited away). Strings are held in the open event only, to compare.

**The lexicon.** Built once in the background from the main dictionary's native file, read through `BinaryDictionary.getNextWordProperty` on a second
read-only handle (the iteration `DictIO` uses), plus the system personal dictionary (`UserDictionary.Words`, empty without the permission). Words are
lower-cased and kept if they are a-z with at most one inner apostrophe, at most 24 letters, and not a single letter other than a and i. The dictionary's
frequency (0..255, logarithmic) becomes a count `1e9 * exp(0.055 * (f - 255))` (the least frequent words about 1e-6 below the most frequent: the true slope is
not known, alpha and the margin absorb part of an error); personal words have at least frequency 100. The main dictionary's words are cached in
`filesDir/vibeboard/decoder-lexicon.bin` keyed by file name, dictionary id, version and size (a new dictionary or version rebuilds it; personal words are
not cached, so no word of the user's is stored); every 3 minutes at most the keyboard checks the dictionary identity and a fingerprint of the personal words and
rebuilds if they changed. Until the lexicon is ready the decoder does not run. At most 150,000 words (highest frequency first). Memory, measured in a JVM test
with 100,000 words: 373,000 trie nodes, 15.4 MB, built in 0.24 s; 150,000 words are about 23 MB plus 1.2 MB of search arrays (ART will differ by object
headers: the strings are the largest part). The one-time enumeration of the dictionary takes seconds on a background thread; later starts read the cache.

**The touch model.** Rebuilt on the collection's thread when a keyboard is set (next to the hit regions' table, at most every 3 minutes per geometry) from
a snapshot of the collector's live statistics: the same cell sums an export carries, taken from the stored profiles whose keys sit where the current ones
do (the rule of the hit regions), fitted with the offline model (per key, shrunk to row and hand, tail 4 % at 3 times, space bar vertical values fixed).
With fewer than 300 labeled letter taps, or before the first build, the printed-center model with sd 0.30 key widths is used and `personal` is logged as 0.
The move probabilities come from the live word-class counters like the offline ones.

**What is decoded and logged.** The unigram decoder (alpha 1.6, beam 32; the decision itself is not made: the margin is applied offline) on the token's
touches; the logged candidates are its five best words and the literal. The glue adds those strings to the request it already makes for HeliBoard's
candidates (deduplicated: one model call per token); when a model is installed the model's whole-word log probability is attached to each. Per candidate: touch
log-likelihood, unigram log probability, model log probability, letters, words (1 or 2), flags: literal, equals the typed string, equals what HeliBoard committed,
equals one of HeliBoard's candidates (and which); per event: decoder ms, lexicon size, personal or default model, taps, whether a two-word hypothesis was
generated, and, when the event is final, which candidate equals the final word and whether HeliBoard's commit and the typed string equal it.

**Relation to the missed-space labels.** The collector labels a tap as aimed at the space bar (`words.missed_space`) after the fact, when the final text has a space
where the taps have a letter; the decoder's hidden-space hypothesis is the same event seen before the commit. Nothing was changed in the Labeller or Collector for it:
a two-word candidate equals the final word exactly when the collector sees a split, so the two agree by construction (a split that a later edit undoes is not a
final word for either). One case differs: the collector's label needs the stray tap to be within 1.6 pitches of the bar; the decoder uses the touch model's density.

**Tests.** `LexiconBuilderTest` (word rules, merge, frequency mapping, cache round trip and invalidation, memory), `ShadowTouchTest`, `DecoderLogTest` (flags and the
final-word index with fake inputs, the schema round trip, schema 2 documents still load), `DecoderGlueTest` (one model call, deduplication, no model, hook not
wanted), `DecoderInputLogicTest` (real InputLogic with synthetic coordinates: events carry decoder fields; the final index after a kept autocorrection, a
reverted one and a retyped word; nothing runs with the setting off; words whose taps do not spell the text are not decoded).

## 9. The decoder as the autocorrect decision (experimental, switch `vb_decoder_corrects`, off by default)

Text correction screen, "Vibeboard typing" section. With the switch off nothing changes (the existing suites run unchanged, and a test checks that the decoder is never asked).

**The decision.** `LiveDecoder.decide` runs where the suggestions of a composing word are computed (`Suggest.getSuggestedWordsForNonBatchInput`, main thread, on every
update, so the strip shows what Space will do). Unigram model of the phone lexicon, the live touch model, and the operating point the dev-text sweep gave for the
unigram decoder: alpha 1.6, margin 3 nats, apostrophe margin 3, beam 32 (constants in `LiveDecoder`). Result: keep the typed string, or replace it by the
decoder's best word, or by two words when it hypothesizes a hidden space ("hellobworld" gives "hello world"). It replaces the keyboard's own `hasAutoCorrection`
for that token in both directions. It acts only where the keyboard's autocorrection runs today (`isCorrectionEnabled`), not for numbers, resumed words, words
with the cursor inside, mostly-capital words, and for tokens with digits only where digit slips are allowed (number row shown, not URL, email or password fields).
Without a decision (taps do not spell the composing text, an apostrophe or popup letter was typed, no lexicon yet, layout without letters, fewer than 2 taps, not
on the main thread) the keyboard's own decision applies unchanged, including its digit-slip rule.

**Plug-in.** The decision becomes a forced correction (`VbDecoderStrip.correction` through `VbTyping.putAutoCorrection`) or a forced "no correction": the strip, the
commit, the undo by tapping the typed string, the word memory, the pick space, the punctuation rules and the data collection see an ordinary autocorrection.
Precedence: text replacements and the automatic I (`VbTyping.forcedCorrection`) first; then the decoder; the digit-slip rule stands down when the decoder decided; the
decoder's word follows the usual capital rules (it is lower case, capitalized only as the caps mode asks, or as the typed word's case pattern; automatic I forms are
applied). Strip: middle = what Space will insert, left = the typed string when a correction will fire, then the decoder's second and third words when they are
not there already, then the keyboard's own suggestions (a correction the keyboard would have made is among them, one tap away). Completions and next-word
predictions are the keyboard's.

**Log.** Shadow logging continues unchanged (it has its own setting); the decoder element has a new field `live_decision` (schema 4): 1 when the decoder made the live
decision for the word, so that exports can compare periods with the switch on and off (the offline analysis splits by it). The lexicon and
touch model are built when either switch is on.

**Missed-space labeling.** A two-word result is committed as "hello world" followed by the usual separator, exactly what the keyboard's own split correction produces.
Verified by `VbDecoderCorrectsTest` through the real Suggest and InputLogic: one `words.missed_space`, one AUTO label on the space bar, the confusion (space, b), ten
AUTO letter labels, as in `CollectInputLogicTest.aMissedSpaceCorrectedByTheKeyboardIsLabelledAsASpace`.

**Speed.** `LiveSpeedTest`: a 150,000-word lexicon (pseudo-words, English-like letter skew, heavier branching than real words), beam 32, 4 to 8 noisy touches: mean 0.59 ms,
median 0.45 ms, p99 2.3 ms on a VM core (JVM, warm); with the real 100,000-word lexicon the offline measurement was 0.17 ms at beam 32. The phone is slower by a factor
this document cannot give: if it is too slow the beam or the pruning (7 nats: 0.12 ms) are the knobs.

**Tests** (`VbDecoderCorrectsTest`, 12): a neighboring-key slip the stock corrector leaves alone is corrected (stock run first); a correct word the stock corrector would
change is kept; an out-of-lexicon word typed cleanly is kept; a missed space becomes two words and is labeled; a number-row slip; tokens that cannot be decoded fall back
to the keyboard's rules; undo by tapping the typed string before and after Space; Backspace then Space keeps the correction; automatic I wins; capitals; switch off never asks
the decoder; the log flag.

**Thread (fix after the first emulator run).** The keyboard computes the suggestions of a word on its handler thread, not on the thread that types; the first version refused to
decide off the main thread and therefore never decided on a device (the tests ran on one thread). The collector now publishes an immutable snapshot of the composing word's taps
after each change (`Collector.composingTapsWhy`, no locks on the key path), `LiveDecoder.decide` reads it from any thread (decisions are serialized among themselves), and
`VbDecoderCorrectsTest.theDecisionIsMadeWhenTheSuggestionsAreComputedOnAnotherThread` runs the suggestion computation on a second thread. Schema 5 logs `live_reason`
(why there was no live decision, 0 = there was) in the decoder element of every event the shadow decoder logs.

## 10. Spelling mistakes, the keyboard's explicit replacements and apostrophe forms

The motor model alone explains a wrong letter only near the right key and doubled-letter mistakes only as rare extra taps, so real misspellings ("definately", "recieve") were left alone or
turned into other words. Three changes (live decision and offline evaluation; with the spelling rate 0 the decoder is exactly as before).

**1. A second error channel** (`Spelling.kt`, `SpellingModel`, `DecoderParams.spelling`). The typist taps the keys they mean, accurately, but the word they have in mind is spelled differently. Moves, none of
them depending on key distance and none removed by the per-touch pruning: a wrong letter anywhere (vowel for vowel is likelier than any other letter), a missing letter, an extra letter, a doubled letter typed
single or a single one doubled (per opportunity much likelier than the other omissions and insertions), an adjacent swap. At most two edits per word (the same budget as the motor moves); a spelling
move costs far more than a motor slip, so ordinary slips are still explained by the motor model (when both explain an omission, an insertion or a swap the two probabilities are added). Per-opportunity
probability = rate x share of the operation / opportunities per word; `rate` = probability that a word has a mistake of spelling.
*Source of the shares:* Wikipedia, "Lists of common misspellings / For machines" (4,310 `misspelling->correction` lines, 4,255 usable pairs; text license CC BY-SA, current Wikipedia terms; downloaded on the VM for evaluation
only, never committed). Split by position into halves; the edits of each pair by restricted Damerau-Levenshtein (at most two edits, 98 % of the pairs): shares on part A / part B: wrong vowel 0.161 / 0.156, other wrong letter
0.118 / 0.120, doubled letter missing 0.106 / 0.105, other letter missing 0.269 / 0.287, doubled letter extra 0.068 / 0.068, other extra letter 0.142 / 0.142, swap 0.136 / 0.121 (the halves agree; part A's shares are the defaults).
The absolute rate is not in the list (it has no frequencies): chosen below.

**2. Evaluation.** (b) Held-out misspellings (part B, the right word in the lexicon and the misspelling not: 1,853), typed with clean taps and with the user's motor noise; unigram decoder alpha 1.6, margin 3, apostrophe margin 3:

| System | corrected to the right word, clean taps | kept as typed | with motor noise | kept as typed |
|---|---|---|---|---|
| plain edit distance 1 | 76.7 % | 11.2 % | 46.1 % | 5.9 % |
| plain edit distance 2 | 84.5 % | 0.6 % | 70.6 % | 0.5 % |
| decoder, no spelling channel (as before) | 31.2 % | 67.4 % | 43.3 % | 40.3 % |
| decoder, spelling rate 0.01 | 40.6 % | 57.6 % | 52.2 % | 35.2 % |
| **decoder, spelling rate 0.03 (chosen)** | **47.5 %** | 50.2 % | **57.2 %** | 31.0 % |
| decoder, spelling rate 0.10 | 58.1 % | 38.8 % | 64.4 % | 24.1 % |

The plain corrector corrects more of these because it changes every string that is not a word, names and slang included (it ruins 64 to 82 % of correct out-of-lexicon words, section 5.2).
(a) and (c) on the simulated motor-slip test set (test text, 96,193 tokens, same streams as section 5.2; the simulated typist makes no spelling mistakes, so this is the price of the channel):

| unigram decoder | wrong after correction | correct words wrongly changed | of which out-of-lexicon words | ms per token |
|---|---|---|---|---|
| no spelling channel | 4.33 | 0.52 | 12.0 | 0.26 |
| spelling rate 0.01 | 4.23 | 0.64 | 17.5 | 0.57 |
| **spelling rate 0.03 (chosen)** | **4.15** | **0.73** | **21.1** | **0.59** |

Wrong after correction is a little better (the channel also explains some extra and missing taps), but the false corrections are **not** within noise of before: +0.2 point of the correct words, and a third more of the correct out-of-lexicon words
(12 to 21 %). That is the price, and the knob: the rate. On the dev text the table of (rate, margin) was: rate 0.1 gives 0.97 % / 29 %, rate 0.3 gives 1.31 % / 39 %; a larger margin buys the false corrections back (rate 0.1, margin 5: 0.68 % / 18 %)
at the cost of the corrections. The operating point chosen for the unigram decoder: **rate 0.03, margin 3, apostrophe margin 3, beam 32** (`LiveDecoder.SPELLING_RATE`). Search time with the channel: 0.26 to 0.59 ms per token on the VM
(the spelling substitution adds a move per trie child): 2.3 times slower; the knobs are the beam and the pruning. Known gap: two doubled-letter mistakes in one word ("tommorow": an extra m and a missing r) cost more than the language
model gains and stay as typed; with clean taps 11 of 12 words of the emulator lines are corrected in the InputLogic tests (small fake lexicon).

**3. The keyboard's explicit replacements and apostrophe forms.** When the decoder would keep the typed string, a correction the keyboard proposes still goes through if it is one of its dictionary's explicit replacements, marked
`KIND_WHITELIST` or `KIND_SHORTCUT` in the suggestion results (`im` to `I'm`, `ill` to `I'll`, `id` to `I'd`); the log says so (`live_reason` 13). Automatic I and text replacements already came first. On the decoder's side the lexicon takes the main
dictionary's words as they are (apostrophe words are accepted: one inner apostrophe), with one correction: contraction spellings without the apostrophe that a dictionary may list as words of their own ("im", "dont", "thats", "cant", ...: a table of 30
spellings in `LexiconBuilder`) are dropped where the apostrophe form is present and replaced by it (with the typo's frequency) where it is not, so that the typo cannot win because it is also an entry; real words that are also contractions without the
apostrophe (its, ill, id, well, were, hell) stay. I could not enumerate the real dictionary here (the native library is not on the VM): what the dictionary gives for "im" has to be read from the emulator (`decoder_lexicon` timing counters and a debug
dump are not in the app); the table makes the result independent of it. Tests (`VbDecoderCorrectsTest`, with the fake lexicon): im, ill, id through the explicit replacements (the stock run is asserted first), dont and thats by the decoder, its and well stay,
the misspellings of the emulator lines, the lines that keep their words (lokey, heliboard, gguf, llama, brb, tbh, idk).

**The late look of the on-device model (task C).** Nothing changes in the typed text. When the model's scores for the decoder's candidates have been attached (about 100 ms after the commit) and the event is finished, `TuningLog` applies the live rule (model whole-word log probability + 1.6 x touch log-likelihood, margin 3) to the candidates; `late_change` says the model would have overturned the committed word by more than the margin, `late_gain` how much better its pick scored (schema 6). Unit-tested with fake scores (`DecoderLogTest`); the scores themselves exist only where a model is installed.

## 11. Context for the live decoder: the bundled background n-gram

**License decision.** The asset ships inside the APK of a GPL-3.0 repository, so only corpora whose license plainly allows redistributing derived counts: **OpenAssistant oasst1** (English messages; Apache-2.0, one-way compatible with GPL-3.0)
and **Anthropic hh-rlhf** (the human turns of the "chosen" transcripts, helpful-base only; MIT). Excluded: GoEmotions (the dataset is Apache-2.0 but the text is Reddit comments whose rights are not clear), OpenSubtitles
(the word list of the evaluation, CC BY-SA with unclear rights in the subtitles), anything NC or ND, scraped forums. Attribution is in `app/src/main/assets/ngram-en.NOTICE.txt` and here; URLs: https://huggingface.co/datasets/OpenAssistant/oasst1 and
https://huggingface.co/datasets/Anthropic/hh-rlhf. The asset holds counts of word pairs and triples (no sentences). The clean choice is less conversational than the corpus of the simulation's trigram (which also had Reddit
comments): assistant prompts and crowd-worker questions, about 3.25 M tokens of training text against 3.6 M. Loss against the simulation trigram trained on all three sources, on the same typed streams: see the table (the chosen asset is as good: 3.19 against 3.12 wrong,
0.57 against 0.51 false corrections). Open: a clean, more conversational source (public-domain fiction dialogue) was not tried. The harmless-base split (red-team conversations) is not used at all (see the filters in the build description below).

**Format** (`NgramAsset.kt`, :engine, no Android classes). One little-endian file: header, the vocabulary (words by descending frequency, at most 65,534), a bigram table (row per word and for the sentence start: first entry, context total, distinct followers), bigram entries
(follower id u16 + quantized count u8), a trigram table (context pair, first entry, total, distinct), trigram entries. Counts are quantized in 7.5 % steps; the totals and distinct counts are those of the full corpus, so pruned entries still leave the
right back-off weight. Reading is one pass; lookups are binary searches in the byte array. `AssetLm` matches the words to the lexicon **by string** at load time (the phone's lexicon is the native dictionary's, not the asset's), uses interpolated absolute discounting (D = 0.75)
backing off to the lexicon's unigram, a lexicon word without counts gets the back-off weight times its unigram, and a string outside the lexicon is the unknown word times the character model (as in the offline trigram).

**Size against accuracy** (test text, 96,193 tokens, the same typed streams as section 5.2; unigram = no context; alpha 1.6, margin 3, apostrophe margin 2, spelling rate 0.03, beam 32). Held-out misspellings (part B, 1,853, typed in the context of a test sentence containing the right word, true previous words; apostrophe margin 3 in these runs):

| Language model | asset | wrong after correction | false corrections (all correct words) | of the correct out-of-lexicon words | top-3 | load | heap | lookup per token | misspellings corrected, clean taps / motor noise |
|---|---|---|---|---|---|---|---|---|---|
| unigram (the live decoder before) | - | 4.14 | 0.74 | 21.2 % | 98.43 | - | - | - | 47.5 / 56.1 % |
| simulation trigram (3 sources, 20 MB of text) | - | 3.12 | 0.51 | 16.8 % | 98.64 | - | - | - | 38.1 / 48.1 % |
| bigram, 8k words | 0.46 MB | 3.62 | 0.45 | 13.4 % | 98.65 | 13 ms | 0.5 MB | 0.005 ms | |
| bigram, 30k words | 1.31 MB | 3.27 | 0.58 | 20.1 % | 98.57 | 21 ms | 1.3 MB | 0.006 ms | |
| bigram, all (34.7k words) | 2.76 MB | 3.22 | 0.60 | 21.6 % | 98.56 | 24 ms | 4 MB | 0.006 ms | 48.6 / 57.1 % |
| trigram | 1.04 MB | 3.41 | 0.48 | 14.4 % | 98.62 | 18 ms | 1 MB | 0.007 ms | |
| **trigram** | **2.56 MB** | **3.19** | **0.57** | **18.9 %** | **98.59** | **22 ms** | **4 MB** | **0.007 ms** | 37.1 / 47.5 % |
| trigram | 4.03 MB | 3.17 | 0.60 | 20.0 % | 98.58 | 23 ms | 4 MB | 0.007 ms | |
| trigram | 5.39 MB | 3.12 | 0.60 | 20.6 % | 98.58 | 27 ms | 8 MB | 0.0075 ms | 41.2 / 51.2 % |
| trigram, everything (all pairs and triples seen) | 16.8 MB | 3.10 | 0.60 | 20.5 % | 98.59 | 29 ms | 17 MB | 0.008 ms | 43.1 / 52.3 % |

(The corpus has 3.25 M tokens: even every triple is 16.8 MB, so the 10 and 20 MB points do not exist for it. Heap: JVM measurement of the asset bytes plus the lexicon matching.) The curve is flat above about 2.5 MB: from 2.56 to 16.8 MB the words wrong fall by 0.09
points (3 %); a bigram of 2.8 MB is as good on the motor set as a 4 MB trigram but costs more false corrections of names. Lookup time is negligible next to the search (0.007 against about 0.4 ms). **Recommended asset: the 2.56 MB trigram** (30,000 words, bigrams seen at least twice, trigrams at least three times): committed as
`app/src/main/assets/ngram-en.bin`. What context does and does not do: wrong after correction falls from 4.14 to 3.19 (the unigram's 4.14 is with the spelling channel); the false corrections fall from 0.74 to 0.57 but not below the 0.53 of the unigram without the channel,
and the corrected share of real misspellings falls (47.5 to 37.1 % with clean taps): in context the unknown word, which a misspelling is, is not rare after the words that precede it, so it keeps more of them.

**Retuning with context** (dev text, the 5.4 MB trigram; same trends with the chosen one): alpha 1.6, margin 3 stays (wrong 2.81, false corrections 0.54); a more cautious point, alpha 2.0, margin 2, gets 2.97 wrong and 0.35 false corrections (out-of-lexicon 13 %) at
the price of the corrected misspellings (clean 37 against 43.5 %, part A); the spelling rate: 0.01 gives 2.86 / 0.40, 0.03 gives 2.81 / 0.54, 0.1 gives 2.82 / 0.76: the cost-weighted optimum has moved to about 0.01 to 0.03, so **0.03 is still defensible** (the real
misspellings are the reason for it), 0.01 is the cheaper choice. Apostrophe margin 2 beats 0 and 5 (wrong 2.70, false 0.55). Chosen live operating point: alpha 1.6, margin 3, apostrophe margin 2, spelling rate 0.03, beam 32 (`LiveDecoder`), with the "cautious" alternative above.

**In the app.** `DecoderShadow` loads `assets/ngram-en.bin` when the live decision is on (not otherwise: the switch off changes nothing, not even memory) and the main locale is English; a missing or damaged file leaves the unigram model and the status is logged
(`ngram_status`: 0 loaded, 1 missing, 2 failed, 3 not English, 4 not requested, 5 loading). `LiveDecoder.decide` takes the previous words as HeliBoard's `NgramContext` gives them (`extractPrevWordsContextArray`: at most two, lower case, cut at a sentence start `<S>` and at
anything that is not a word: digits, punctuation). Schema 7 adds to the decoder element `lm_kind` (0 unigram, 1 n-gram for the live decision) and `ngram_status`, and to each candidate `ngram_lp` (the n-gram's log probability given the context, where the live decision had one).
The interface stays open for personal counts: a `LanguageModel` over the same lexicon; nothing that stores the user's words or word sequences was built.

**Build.** `engine-eval/tools/ngram-asset.sh` (downloads the two corpora into `$NGRAM_DATA` (default `build/ngram-data`), `clean_corpus.py` cleans and splits them by source document, `EvalMain buildasset` counts and writes). Tests: `NgramAssetTest` (round trip, backoff, matching by string, probabilities summing to about one, damaged files),
`VbDecoderCorrectsTest` (context flips a decision the unigram does not make and never takes one away; strong touch evidence is not overridden; missing asset; the context as HeliBoard gives it).

### 11.1 What the asset learns from (second pass; supersedes the corpus choice above)

**Filters.** hh-rlhf: `helpful-base` human turns only; `harmless-base` (red-team: crowd workers trying to provoke harmful answers) is dropped entirely. oasst1: dropped are messages that are deleted, synthetic, rejected in review (`review_result` false), that have a crowd label
`spam`, `toxicity`, `hate_speech`, `violence`, `sexual_content` or `not_appropriate` of 0.5 or more (the mean of the reviewers' votes), or a `detoxify` score (toxicity, severe toxicity, obscene, identity attack, insult, threat, sexual explicit) of 0.5 or more.
Result: 2.6 M training tokens (oasst1 2.15 M, helpful-base 0.46 M) against 3.25 M before.

**Evaluation on casual text.** GoEmotions (Reddit comments, short chatty lower-case texts) is used as held-out evaluation text only, like the misspelling list: never shipped, never counted for any asset (7,330 sentences, 67,703 tokens: its dev and test documents; the simulation trigram below was trained on its train documents). Licenses were read on each
source's own page: Schema-Guided Dialogue CC BY-SA 4.0 (repo LICENSE.txt and README), MultiWOZ MIT (repo LICENSE and README): both clean, tried; Tatoeba: default CC BY 2.0 FR with attribution of each sentence's author, only "a part" also CC0 and no CC0 file found: left out; PersonaChat / ConvAI2: the dataset card I could fetch states no license: left out;
no NC/ND source, no subtitles or forums, no machine-generated corpus (SODA and the like) was considered.

| Language model (asset of 2.3 to 2.7 MB, same pruning) | casual: mean log P of the true word, lexicon tokens | casual: perplexity | own text: mean log P | casual decoder: wrong / false corrections / out-of-lexicon words changed | own test set (section 5.2): wrong / false corrections / out-of-lexicon changed |
|---|---|---|---|---|---|
| unigram | -7.09 | 1201 | -7.53 | 4.14 / 0.92 / 31.5 % | 4.15 / 0.75 / 21.3 % |
| committed asset before this pass (oasst1 + hh-rlhf incl. harmless-base) | -6.74 | 842 | -6.12 | 3.71 / 0.92 / 29.7 % | 3.16 / 0.57 / 18.4 % |
| **oasst1 filtered + helpful-base** | **-6.89** | **986** | **-6.25** | **3.74 / 0.92 / 29.3 %** | **3.22 / 0.57 / 18.5 %** |
| + Schema-Guided Dialogue user turns | -6.99 | 1085 | -6.35 | 3.78 / 0.95 / 30.5 % | 3.23 / 0.58 / 18.9 % |
| + MultiWOZ 2.2 user turns | -6.95 | 1040 | -6.31 | 3.77 / 0.92 / 29.9 % | 3.23 / 0.58 / 18.9 % |
| + both | -7.03 | 1126 | -6.39 | 3.76 / 0.95 / 30.4 % | 3.21 / 0.58 / 18.7 % |
| simulation trigram (has seen GoEmotions train text and 20 MB of text; upper reference) | -6.07 | 432 | -5.74 | 3.53 / 0.85 / 28.1 % | 3.10 / 0.51 / 16.3 % |

(Decoder runs: unigram-or-asset decoder, alpha 1.6, margin 3, apostrophe margin 2, spelling rate 0.03; 55,000 tokens casual, 82,000 tokens own test text, simulated taps; differences of 0.05 in "wrong" are noise.) Findings: dropping the red-team turns and filtering oasst1 costs 0.15 nats on casual text and 0.05 points of
words wrong; the task-oriented dialogues (hotel, restaurant, travel bookings) do not help casual language, they dilute it (each addition lowers the log probability on casual text and changes the decoder by nothing outside noise), so they are not in the asset. On casual text the clean asset is worth much less than on its own
kind of text: against the unigram, words wrong 4.14 to 3.74 and false corrections not reduced (0.92 against 0.92), where the simulation trigram that has seen Reddit text gets 3.53 and 0.85; the language model alone gains 0.2 nats on casual text (1.0 nat for the in-domain one). There is no clean source here that is chatty
enough; the gap is in the data, not in the size (the asset is on the flat part of the curve). **Chosen asset: `oasst1 filtered + hh-rlhf helpful-base`, 2.28 MB** (30,000 words, pairs seen at least twice, triples at least three times), committed as `app/src/main/assets/ngram-en.bin` with its NOTICE; load about 20 ms.

**Trade-off line of the two operating points with context** (dev text, simulated taps, 39,000 tokens; the chosen asset; misspellings: part A of the list, typed with the context of a sentence, spelling rate 0.03, apostrophe margin 2):

| Operating point | words wrong after correction | false corrections (all correct words) | correct out-of-lexicon words changed | misspellings corrected, clean taps | with motor noise |
|---|---|---|---|---|---|
| alpha 1.6, margin 3 (live) | 2.97 | 0.56 | 19.4 % | 40.1 % | 50.2 % |
| alpha 2.0, margin 2 (cautious) | 3.15 | 0.39 | 13.1 % | 33.5 % | 45.0 % |

The cautious point trades 0.17 points of false corrections and 6 points of corrected misspellings for 0.18 points of words wrong; the live point is kept. The choice between them belongs to the maintainer's real logs (`late_change`, `committed_is_final` and the shadow log of the two decisions).

### 11.2 Why context corrected fewer misspellings, and the fix

**Diagnosis.** Two causes. (1) *An artifact of my evaluation*: for a misspelling whose right word occurs in no test sentence (most of the rare ones) I had used an empty context, which the model reads as a sentence start, where a rare word is truly unlikely;
245 of the 283 cases the unigram corrected and the n-gram did not had that context. With an ordinary mid-sentence context for them the gap was 48.1 / 56.3 % against 48.6 / 56.5 % (clean / noisy taps, part A). (2) *A real modeling defect in `AssetLm`*: the corpus' unknown word is a class (every token outside the 30,000-word vocabulary:
the rarer words of the lexicon as well as strings in no lexicon), but all of its probability went to out-of-lexicon strings, while a rare lexicon word, which is typically the right word, only got the back-off weight times its unigram. Aggregated over the 129 cases that the unigram decoder corrected and the n-gram decoder did not (mid-sentence contexts):
log P_LM of the literal -27.4 (unigram) against -28.2 (n-gram), of the right word -13.2 against -16.4; the touch and spelling term (right word minus literal) is the same in both, -6.3 nats, times alpha 1.6; the score margin of the right word over the literal fell from +4.2 to +1.8 (3 to beat). So the right word's term moved (by -3.2), the literal's did not rise
(-0.8): suspect (b), not (a) and not (c).
**Fix** (proper distribution, no bonus): the class' probability in a context, U(ctx) (interpolated like any word, backing off to the class' unigram mass), is shared among its members by the lexicon's own unigram: a lexicon word outside the vocabulary gets U x its unigram / classMass, a string outside the lexicon gets U x pi / classMass x its character probability, with classMass = pi + the unigram mass of the lexicon words outside the vocabulary.
With nothing known about the context this is exactly the unigram model; the probabilities of a context sum to one over the lexicon and the unknown strings (tested, with the identity that the shares inside the class follow the lexicon's unigram). The asset file is unchanged.

| | before the fix (margin 3) | after the fix, margin 3 | after the fix, **margin 3.5 (live now)** | unigram |
|---|---|---|---|---|
| misspellings corrected, clean / noisy taps, part A (dev) | 48.1 / 56.3 % (ordinary contexts) | 52.0 / 59.2 % | 49.4 / 57.4 % | 48.6 / 56.5 % |
| part B (test) | 47.5 / 55.6 (empty context for rare words) | 51.1 / 58.6 % | 48.6 / 56.5 % | 47.5 / 55.6 % |
| own test set: words wrong / false corrections | 3.22 / 0.57 | 3.21 / 0.65 | 3.29 / 0.58 | 4.15 / 0.75 |
| casual set: words wrong / false corrections | 3.74 / 0.92 | 3.68 / 0.94 | 3.79 / 0.87 | 4.14 / 0.92 |

Frontier on the dev text (wrong / false corrections / clean and noisy misspellings, alpha, margin): 1.6 / 3: 2.98 / 0.61 / 52.0, 59.2; 1.6 / 3.5: 3.03 / 0.55 / 49.4, 57.4; 1.6 / 4: 3.17 / 0.50 / 45.9, 54.9; 1.8 / 2.5: 3.06 / 0.51 / 47.5, 55.6; 1.8 / 3: 3.15 / 0.46 / 44.7, 53.7; 2.0 / 2: 3.16 / 0.43 / 43.4, 52.7.
The fix lifts the misspelling correction above the unigram's at the old margin, but with the fix the false corrections at margin 3 are a little higher than before (0.65 against 0.57 on the own test set); the targets (misspellings at least the unigram's, words wrong <= 3.25, false corrections <= 0.57, casual not worse than 3.74 / 0.92)
hold within noise (0.04 points) at **margin 3.5**, which is now the live margin with the n-gram (`LiveDecoder.MARGIN_NGRAM`; the unigram fallback keeps 3: the emulator lines brwon and freind need it); alpha 1.6, apostrophe margin 2, spelling rate 0.03 are unchanged.

## 12. The user's own words (history, personal, contacts)

**What the live lexicon held before.** The main dictionary and the system personal dictionary (content provider), nothing else. It is built in the background on the `vb-lexicon` thread about four seconds after the service starts, and rebuilt (the whole 150,000-word trie) at most every 3 minutes, and only when the main dictionary's identity or the personal dictionary's fingerprint changed. The user history (the words typed and kept), the contacts and the apps dictionaries were not in it, so every name or slang word the user had typed was an out-of-lexicon string for the decoder: in the simulation 17.5 % of correct out-of-lexicon words were changed.

**What it does now** (all of it only with `vb_decoder_corrects` on; nothing changes with the switch off, and nothing is read in a field where HeliBoard shows no suggestions, such as a password field).
(a) *Decision time, always fresh.* If the typed string is not in the phone lexicon, `LiveDecoder.decide` asks `DictionaryFacilitator.getUserFrequency` (a lookup in the personal, history, contacts and apps dictionaries; the typed, lower-case and capitalized forms; removed (blacklisted) words and, with HeliBoard's "block possibly offensive words", words the main dictionary lists with frequency 0 are not known). A stored frequency of at least 1 makes the string a known word: the decoder gives the literal the unigram probability of that frequency (`Decoder.decode(..., literalLp)`), so it is protected like a lexicon word. A word learned a moment ago counts at once.
(b) *Candidates.* The words of the personal, history and contacts dictionaries (apps are only looked up) are a second, small trie (`UserWords`, at most 5,000 words, those the phone lexicon does not have, probability from the stored frequency on the scale of the main lexicon, between 100 and 140), searched like the main one and merged into the same candidate list (`Decoder.userWords`), so a slip on a personal word is corrected to it. It is built from `DictionaryFacilitator.forEachUserWord`, which reads the dictionaries HeliBoard has open (`ExpandableBinaryDictionary.forEachWord`: read-only, under the dictionary's own read lock, nothing reloaded or changed). Nothing is stored by the decoder: the trie lives in memory, is never written to disk and never logged; HeliBoard's own gating decides which dictionaries exist (personalized dictionaries off: no history; contacts off: no contacts) and what they contain (nothing is learned in incognito, no-learning or password fields). *When it is refreshed:* on the first decision, then at most every 60 seconds while typing (the dictionaries are read again, on the `vb-lexicon` thread, at minimum priority; the main thread only reads a field), and at most every 15 seconds on demand when a typed word turns out to be known by a user dictionary but is not in the small trie yet. A rebuilt phone lexicon needs the user words filtered again, so they are rebuilt with it (small: ms). The 150,000-word trie is never rebuilt for a user word. The time of each read and the word count are in the timing log (`decoder_user_words`); it has not been measured on a device yet. If a word was removed since the last read, the decision-time lookup says unknown and the trie is not used for that decision; the trie loses it at the next read.

**How fast a word becomes known: HeliBoard's rule.** A word outside the main dictionary goes into the history dictionary as "invalid" 25 seconds after it is committed, unless the user corrects it in that time (`DictionaryFacilitatorImpl.addWordToUserHistory`, `unlearnDuration`). The native forgetting curve gives an entry no probability below level 2 (`MIN_VISIBLE_LEVEL`), and every use raises the level by one (`OCCURRENCES_TO_RAISE_THE_LEVEL = 1`): one use leaves the word invisible, two uses make it visible with frequency about 111, three about 121 and then it rises slowly (HeliBoard's own comment; it copies words above 120 to the personal dictionary when that option is on). So a word the user typed and kept, or restored after a correction (the restore commits the typed word, which counts as a use), is known after **two uses**: one explicit restore plus one plain use. That is the "one restore and two or three plain uses" the plan asks for, a little better. What a single use does not give is protection: the first restore is not enough, the word is corrected once more and has to be restored again. Making one use enough would need a rule of HeliBoard's own (visible at level 1) or a separate store of the decoder, which is not built.

**Simulation** (dev text, 313,375 tokens, 8 independent shards, live operating point: asset, alpha 1.6, margin 3.5, apostrophe margin 2, spelling 0.03; `usermode`, `userf`, `userclean` of `EvalMain`). Every out-of-lexicon word of the text (5,136 typed correctly, 2,350 with a slip) is in the user dictionary with the stored frequency F; the other tokens (228,364 correct, 70,995 slipped) are ordinary words.

| seen before | stored F | out-of-lexicon words typed correctly, changed | slips on them corrected to them | other tokens: slips fixed | other tokens: correct ones changed | all tokens wrong |
|---|---|---|---|---|---|---|
| 0 (and 1, by HeliBoard's rule) | none | 17.5 % | 0 % | 93.41 % | 0.101 % | 3.00 % |
| (1, if one use sufficed) | 100 | 1.60 % | 95.1 % | 92.68 % | 0.109 % | 2.26 % |
| 2 | 111 | 1.17 % | 95.5 % | 92.55 % | 0.112 % | 2.38 % |
| 3 | 121 | 0.88 % | 95.8 % | 92.40 % | 0.114 % | 2.44 % |
| 5 and more (the personal dictionary's 250 is capped to the same) | 140 | 0.49 % | 96.3 % | 92.10 % | 0.121 % | 2.67 % |

Only the decision-time lookup (no candidates): 1.93 % changed, no slip corrected to them (they cannot be: they are not candidates); only the candidates: the same as both. Without the cap at 140 the personal dictionary's stored 250 (thousands of such words in the simulation, a few dozen in a real one) puts the user words above the commonest words: other slips fixed 89.1 %, correct changed 0.40 %.
Reading it: the gain is large and comes with the second use; what it costs is a slip whose typed string happens to be a word the user keeps (0.9 to 1.3 points of other slips fixed, 0.01 points more false changes). The pool of out-of-lexicon words is taken from the training text and includes its typos, so this is an upper bound: with only words that are no single typing mistake away from a lexicon word (names, slang, jargon: `userclean=1`) the other tokens do not change at all (slips fixed 93.39 %, correct changed 0.100 %), but then the out-of-lexicon words that are changed (15.7 %) are exactly the ones one mistake away from a real word, which stay unprotected. In other words the real risk is a user word that looks like a typo of a word; those are the ones protection helps and also the ones that cost slips.

**The log.** Schema 8 adds `known_user` to the decoder element: 1 if the live decision kept the typed string because a user dictionary knows it while the phone lexicon does not. A fact only; the word is never logged.

**Limits.** The apps dictionary is only looked up. Words with characters outside a-z and the apostrophe cannot be in the trie (the lookup protects them anyway if the literal is such a string). The stored frequency scale of history is HeliBoard's own and only partly known; the table shows the effect of the range. Reading the dictionaries on a device is untested (the unit tests use a fake facilitator).

## 13. The shadow decoder scores as the live one would (task H, schema 9)

**Why.** The maintainer will mostly type with `vb_decoder_corrects` off. Until now the shadow element then held the unigram scores at a margin of 1.5 and nothing about the trigram or the user words, so the real decoder could not be judged on that typing. The shadow decoder now builds the same decoder as the live decision (`LiveDecoder.newDecoder`: alpha 1.6, margin 3.5 with the n-gram and 3 with the unigram fallback, apostrophe margin 2, spelling 0.03, beam 32), with the n-gram language model, the previous words, the user-dictionary lookups and the small trie of user words of section 12, whatever the switch says.

**Where it runs.** `capture` (main thread, at the commit of a word whose tuning-log event is open) copies the taps and picks up references that Suggest left for the word (`LiveDecoder.ShadowNote`: the NgramContext, the user-dictionary adapter, the keyboard's own autocorrection) and, the first time, asks the builder thread to load the asset; it decodes nothing and reads no dictionary (measured 0.02 ms per word in the unit test, and the timing log has the stage `decoder_capture` for the device). `run` is on the `vb-decoder` thread (single, minimum priority, the glue's offload executor): previous words from the NgramContext, the dictionary lookup, the decode, the log. The asset is read on the `vb-lexicon` thread. Suggest's note is a few references written once per suggestion computation, only while the shadow is wanted and not in an incognito, no-learning or password field.

**Loading.** The asset is requested at the first captured word of a collected field (tuning log on, eligible field, English), never at a field start, never when the tuning log is off or the field is not collected from; until it is there the element says `lm_kind` 0 and `ngram_status` 5 (loading) and the unigram scores; a missing or damaged file leaves the unigram with status 1 or 2. A rebuilt phone lexicon keeps what was loaded. Heap with the asset loaded (measured on the real asset): the asset 2.5 MiB, and one more `AssetLm` for the shadow decoder (the live one has its own) about 0.4 MiB per 100,000 lexicon words, so about 3.2 MiB in all at the 150,000-word lexicon.

**What is logged** (schema 9): on every element `lm_kind`, `ngram_status`, per candidate `ngram_lp` (the language model's score as the live decoder uses it, user words and a typed string a user dictionary knows included; `uni_lp` is now the unigram's, also with the user words), `known_user`, `would_kind` and `would_index`; with the switch on also `stock_autocorrect`, `stock_index` and `live_index`. Indices and flags only, never a word. The analysis script (`vibeboard_decoder_shadow_analysis.py`) takes the logged decision where there is one, compares the decoder with the keyboard's own decision (observed when the keyboard decided, logged when the decoder did) and replays the operating points from `ngram_lp`.

**Typing is unchanged**: nothing in this change touches what is typed or shown: with the switch off the output is the keyboard's own, with it on it is the live decision of section 12. The shadow only reads, on its own thread.

**Task J (audit fixes), decoder-related parts.** Schema 10 stores every score relative to the typed string (`RelativeScores` in `collect/Logs.kt`, applied when an event is finished and when an older document is read), rounded to 0.25 nat; the analysis replays decisions from differences, so only the rounding (at most 0.125 nat a value) changes what it sees. The decoder's own scoring is untouched. Incognito switched on in an open field now stops the collector, the shadow decoder, its language-model scoring and the user-dictionary lookups at once (`Collector.setSuspended`, from a preference listener in `VbCollect`).

**Task K (review of phase2a-21).** (1) The walk of the user dictionaries (it holds a dictionary's read lock) no longer starts from a decision: a decision only marks the user-word trie stale; the walk happens when no key has been pressed for 3 s, or at field start, field end or keyboard hidden, in collected fields only, and at most every 60 s (`DecoderShadow.userWords`, `markUserStale`, `idleMoment`, `fieldStarted`; section 12 gave 60 s and 15 s). A decision before the first walk has no user-word candidates; the per-word lookup of the typed string (literal protection) stays direct and always fresh. The duration of a walk is the timing stage `decoder_user_words`. (2) The n-gram asset follows the lexicon's language: a rebuilt non-English lexicon drops it (`ngram_status` 3), a return to English loads it again at the next need. (3) Scores whose reference is not finite are stored as null, never as absolute values.

## 14. Round 3: the first export from a phone, chat abbreviations and rare dictionary entries, one restore protects a word

Branch `p2-decoder3`. Three pieces of work, each with its measurement. Simulation numbers below use the lexicon the phone builds from its bundled English dictionary (`EvalMain phonelex`, section 14.2), not the subtitle word list of sections 2 to 11, so they differ from those tables.

### 14.1 What the first export from a phone said (schema 10)

(Numbers from the maintainer's export are not recorded in this repository.) The analysis report of the first export with shadow-decoder data contradicted itself: section 2 counted the decoder's output as "same as HeliBoard" for almost every word the user typed and kept, while section 3 said the decoder would change about a third of them and the replay of section 7 agreed with section 3. **Section 2 was right; sections 3 and 7 counted something that changes no text.**

Cause. The decoder's *literal* (the hypothesis a replacement has to beat) was the string of the **printed** key under each tap (`Decoder.literalOf`), while the text the keyboard typed comes from the key each tap was **assigned** to (`Tap.code`), which differs wherever the personal hit regions shift a border tap to another key; in the export this was a large minority of the words (more than a quarter). For those words the typed string came back as an ordinary lexicon row with a better touch term than the literal row, as it should (the touches really were aimed at it), won by the margin, and was logged as `would_kind` 1, "replace the literal". In every such case the chosen row had `equals_typed` 1 and `equals_committed` 1: the same letters as what the keyboard typed and committed, so the text did not change. On the phone with the switch on `LiveDecoder.decide` would have returned `LiveDecision(keep=false, word=typed)`: no change of text, but the word counted as an autocorrection in the strip and in the commit and undo logic.

The genuine false corrections were 1 of 28 words: a short string unknown to the lexicon replaced by a rare dictionary word (language model +15 nats, touch term 6 nats worse: the case of section 14.2, not a touch-model problem; the touch term there was an ordinary one-key slip, and the touch term of the harmless rows was positive, so the personal model is not too wide). The simulation said about 0.5 % of correctly typed words are changed; one in 28 is compatible with that.

Fixes. (1) `Decoder.decode(..., literalText)`: the app passes the typed string (lower case; one letter or digit per tap, which `composingTapsWhy` has already checked), the literal hypothesis is that string with the touch term of its own keys, and a lexicon word that equals it is the same hypothesis; the simulator, which has no keyboard, keeps the printed keys (`DecoderTest.theLiteralCanBeTheStringTheKeyboardTypedForTheTouches`, `VbDecoderCorrectsTest.aTapTheKeyboardGaveToAnotherKeyThanTheOneUnderItIsNotACorrection`). (2) The analysis script treats a replacement by the typed string as a keep, takes the typed row as the replay's literal, and prints a consistency line between its sections 2 and 3, which agree on that export.

### 14.2 Chat abbreviations and rare dictionary entries (switch on)

**Measured defects** (emulator: `idk` became `ifk`, later `id`; `tbh` became `the`; `wierd` became `wired`). The bundled dictionary (`dict_dump.py` reads it; 160,669 entries) has none of idk, tbh, brb, omg, lol, ikr, smh, nvm, thx, plz, ty, lmk, ily, hbu, wyd, tmrw, lmao, jk, gtg, omw, wtf, wth; it has btw, imo, imho, ngl, irl, np, idc, rofl, fyi, bc, dm only as acronyms (`BTW` 100, `IRL` 83), and it has **`IFK` 87 and `IDL` 66** as acronym entries, which the lower-casing of the lexicon turned into ordinary words ("ifk" at 97,000 per 1e9 against "idk" an unknown string). 39,914 of its 158,014 lower-case keys have no lower-case form; 2,117 exist only in capitals. `weird` is 96 and `wired` 99 on the dictionary's scale, while in casual text `weird` is about 100 times as frequent (GoEmotions: 398 against 4). With the old rules the typed abbreviations were left alone only 78.2 % of the time (noisy taps), `idk` 0 of 263, `tbh` 7 of 251, `omg` 39 of 227, `thx` 0 of 242.

**Rules** (`PhoneLexicon`, shared by the keyboard's `LexiconBuilder` and the evaluation tools; the cache format is bumped, the dictionary is read with its written forms kept): (a) an entry that exists only in capitals (two or more letters, none lower case) keeps its frequency minus 54 steps of the dictionary scale, a factor 20 (3 nats; `ACRONYM_PENALTY`); capitalized-only entries (names) are unchanged, a word with a lower-case or capitalized form keeps the plain maximum as before. (b) `CHAT_WORDS`: 44 abbreviations and interjections with a frequency (f = 222 + ln(count / count("the")) / 0.055 on the training documents of GoEmotions only, rounded to 5, between 60 and 150, 60 to 70 where too rare to count; the dev and test documents stay held out), added where the dictionary has less. (c) the probability of a short unknown string: `shortUnknownBonus` 1.5 nats for an out-of-lexicon literal of at most three letters (`LiveDecoder.SHORT_UNKNOWN_BONUS`). (d) `SpellingModel.ieEiFactor` 14.5: in the Wikipedia misspelling list a swap of i and e is 13.6 % of the swaps (part A; 13.8 % in part B) but 0.94 % (0.80 %) of the adjacent letter pairs of the right words, so per opportunity it is 14.5 (17.2) times likelier than another swap; `wierd` and `wired` are one swap each and are now ranked by the spelling statistic first and frequency second, which `DecoderTest.aSwapOfIAndEIIsLikelierThanAnotherSwap...` checks (`weird` ahead of `wired` by more than 1.5 nats, level without the factor).

**Before and after** (test text, simulated taps with the personal touch model, live operating point: asset, alpha 1.6, margin 3.5, apostrophe margin 2, spelling 0.03, beam 32; phone lexicon of 150,000 words; sim: 10 shards, 58,800 tokens; casual: GoEmotions dev+test sentences, 6 shards, 35,300 tokens; "before" = old rules and no i/e factor, "after" = all four rules; differences below 0.05 points of words wrong are noise):

| | before | after |
|---|---|---|
| sim: words wrong after correction | 2.76 % | 2.78 % |
| sim: correct words wrongly changed | 0.523 % | 0.405 % |
| sim: out-of-lexicon words changed | 19.6 % (of 1,074) | 16.2 % (of 999) |
| casual: words wrong | 3.77 % | 3.80 % |
| casual: correct words wrongly changed | 0.855 % | 0.689 % |
| casual: out-of-lexicon words changed | 28.0 % (of 690) | 24.3 % (of 604) |
| casual, out-of-lexicon words changed, by length 1 / 2 / 3 / 4 / 5 / 6 letters | 43 / 27 / 29 / 36 / 36 / 14 % | 29 / 22 / 17 / 42 / 36 / 16 % |
| held-out misspellings (part B, 1,853), corrected, clean / noisy taps | 64.2 / 70.1 % | 64.8 / 70.5 % |
| **chat abbreviations kept** (51 words typed 300 times each in held-out contexts, noisy / clean taps) | **78.2 / 80.5 %** | **99.9 / 100.0 %** |
| clean taps, no context: recieve, beleive, teh; with context "a": wierd | recieve kept; wierd kept | receive, believe, the; weird |

(The sets of out-of-lexicon words differ between the two columns because the chat words are now in the lexicon, which is part of the change; the by-length counts are 56 to 190 per cell, so a cell is good to about +-8 points.) Costs: casual words wrong rises 0.10 points, outside noise, with the short-string bonus; it is the price of 0.1 points fewer false corrections (a false correction counts three times in the objective of section 3). Sweeps behind the choices (own text / casual, wrong % / false corrections %): unknown mass 0.02 (live) 2.77 / 0.51, 3.70 / 0.80; 0.05: 2.85 / 0.39, 3.91 / 0.71; 0.10: 2.95 / 0.35, 4.03 / 0.66; character-model weight 0.8: 3.29 / 0.21, 4.44 / 0.49; 0.6: 4.65 / 0.08, 6.08 / 0.40: both knobs only move along the trade-off line (wrong plus twice false stays flat), the short-string bonus does better because it is aimed at the lengths that are changed most: bonus 1.0 / 1.5 / 2.0 / 3.0 for at most three letters: 2.78 / 0.43, 2.79 / 0.40, 2.82 / 0.36, - on own text and 3.79 / 0.73, 3.80 / 0.69, 3.86 / 0.67, - on casual; for at most four letters bonus 2.0 / 3.0: 2.86 / 0.35, 2.96 / 0.30 and 3.99 / 0.64, 4.16 / 0.58. 1.5 for three letters keeps words wrong within noise on own text. What is not fixed: four-letter and longer unknown words in casual text are still changed 25 to 40 % of the time (names and slang typed in lower case); the user's own words are protected by the history (section 12 and 14.3).

Rebuild: `engine-eval/tools/eval-data.sh REPO` downloads the public data on a development machine and builds `~/data/decoder`, `~/data/casual` and the phone-lexicon directories; `build_lexicon.py` makes the subtitle lexicon, `clean_corpus.py` the texts, `dict_dump.py` dumps the bundled dictionary, `EvalMain phonelex` applies `PhoneLexicon`; `EvalMain abbrev` is the chat-abbreviation count and the named misspellings.

### 14.3 One restore protects a word (`vb_learn_on_restore`, default on)

What happens today when the user restores a typed word (Backspace after the autocorrection, then the left token of the strip, which `WordMemory` filled with the typed string): the correction was committed with `commitChosenWord` and queued for the history dictionary (held 25 s: `wordsWaitingForHistory`). Backspace (it no longer reverts) removes the separator, resumes the word from the memory and calls `unlearnWordBeingDeleted`, which cancels that queued addition of the correction. Tapping the typed string is `onPickSuggestionManually` -> `commitChosenWord(typed, MANUAL_PICK)` -> `performAdditionToUserHistoryDictionary` -> `addToUserHistory`, which queues the typed word for 25 s and adds it as **invalid** (`isValid = main dictionary frequency > 0`, false for a word no dictionary has). The native `Ver4PatriciaTriePolicy::updateEntriesForWordWithNgramContext` then does, for a word not yet in the history, `addUnigramEntry` with count 0 and **`if (!isValidWord) return true;`**: the first use only creates an entry that `getWordAttributes` treats as not a word (count 0); counting starts with the second addition (count 1, frequency about 111). That is HeliBoard's "visible at the second use", and why one restore protected nothing.

Now: a pick of the typed string of an autocorrected word that the memory resumed (`WordMemory.isRestore`: the composer shows the remembered correction, the pick is the remembered typed string), a pick of the typed string before Space while the keyboard was going to correct it, and (with Backspace-reverts on) `revertCommit`, are **restores** and, with `vb_learn_on_restore` on: the correction is unlearned (`UnlearnEvent.REVERT`: cancels its queued addition), and the typed word goes through the same `performAdditionToUserHistoryDictionary` but to the new `DictionaryFacilitator.learnRestoredWord`, which adds it **valid** (the native call then counts it at once: the state of the second use) and **immediately** instead of after 25 s. No new store: it is HeliBoard's user history dictionary. Gating is the whole of HeliBoard's own: `needsToLookupSuggestions` (nothing in password and no-suggestion fields; the memory does not even resume there), digits, incognito (confidences only), a slow input connection, no history dictionary (personalized suggestions off), a word auto-capitalized away from a sentence start, a blocked offensive word, `determineWordToUse`. `DecoderShadow.userWordLearned()` makes the decoder read the user dictionaries again at the next idle moment (3 s without a key) instead of after up to 60 s, so a slip on the restored word is corrected to it soon; the decision-time lookup (`known_user`) sees the word at once.

**What it changes with the decoder switch off** (intended, listed): (1) the restored word is valid in the user history from the restore on, so the keyboard's own autocorrect stops changing it one use sooner (before: after the second use); (2) it is offered by the history as a candidate (completions and next-word predictions from the history's unigram and the bigram with the previous word) one use sooner; (3) a word picked from the left token of a pending autocorrection before Space counts the same; (4) the addition is immediate and not cancellable by deleting the word within 25 s afterwards (the restored word is one the user chose explicitly); (5) its later life is HeliBoard's (use counts, decay, copy to the personal dictionary above frequency 120 when that option is on). Not changed: a correction that was already in the history (restore later than 25 s after the commit) stays there; with the preference off everything is as before.

Tests (`VbLearnOnRestoreTest`, through the real InputLogic; the history dictionary is a fake that does what the native code does for a restored word, which a JVM test cannot run): restore once, typed again, not corrected, with the switch on and with it off; a slip on the restored word is corrected to it (switch on); the preference off leaves the old behavior; the pick before Space; Backspace-revert; nothing is learned in a password field or while incognito. **Not verified on a device**: that the native history shows the word right after the call (derived from the C++ above); the check for the emulator is: restore a word once, type it again, `known_user` 1 in the shadow element and no correction.

## 15. Round 4: unknown words of four letters and more in casual text

Task: with the switch on, out-of-lexicon words of 4+ letters typed in casual text were still changed 25 to 40 % of the time. All numbers below: phone lexicon of 150,000 words, live operating point (asset, alpha 1.6, margin 3.5, apostrophe margin 2, spelling 0.03, beam 32), simulated taps with the personal touch model; own text = 10 shards, 58,800 tokens; casual = GoEmotions dev+test sentences, 10 shards, 58,800 tokens (evaluation only, never trained on). "Before" is the main branch of section 14.

**Where the changes came from.** The raw figure was mostly not names and slang. Of the 977 out-of-lexicon tokens of the casual set that were typed right: 121 are contractions without the apostrophe (dont, thats, cant), which the decoder repairs on purpose (94 % of them: the keyboard's own whitelist does the same and the apostrophe form is free in the decoder); 81 are British spellings and similar words of the en-GB dictionary (15 % changed); 16 are known misspellings of the Wikipedia list (changed 44 %: correct); 759 are "other" (names, slang, product names, other typos, deliberate lengthenings such as "sooooo"). Of the changed "other" words many were real typos (probaby, theough, yesturday) or lengthenings. The simulator cannot tell a typo that the user kept from a name, so the table splits by class (`vb_oovclass.py`-style classes: contraction list, misspelling list, en-GB dictionary, other).

**What was tried, each alone** (own text wrong % / false corrections % / out-of-lexicon changed %; casual the same; misspellings corrected clean / noisy):

| change | own text | casual | misspellings |
|---|---|---|---|
| none (main) | 2.78 / 0.405 / 16.2 | 3.78 / 0.694 / 25.3 | 64.8 / 70.5 |
| (a) character model also learns the corpus' out-of-lexicon strings (trigram, strings seen at least twice: 6,398) | 2.70 / 0.222 / 8.3 | 3.78 / 0.577 / 20.0 | 65.0 / 70.5 |
| (a) the same, every string seen once (18,399) | 2.72 / 0.218 / 8.1 | 3.82 / 0.557 / 19.2 | 64.8 / 70.5 |
| (a) four-gram instead of trigram, strings seen at least twice | 2.58 / 0.259 / 9.9 | 3.55 / 0.616 / 21.2 | 58.2 / 67.4 |
| (a) four-gram on the dictionary's words alone | 2.95 / 0.876 / 36.5 | 3.74 / 1.007 / 38.7 | - |
| (b) corpus words missing from the dictionary become lexicon words (seen at least 10 times: 908 words, 10 KB; at least 30: 199 words) | 2.86 / 0.411 / 16.1 and 2.86 / 0.374 / 14.5 | 3.75 / 0.688 / 25.1 and 3.82 / 0.673 / 25.6 | - |
| (d) bonus for an unknown literal of at most 3 letters: 0 / 1.5 / 2.5 nats | 2.66 / 0.301 / 11.7; 2.70 / 0.222 / 8.3; 2.78 / 0.204 / 7.5 | 3.61 / 0.649 / 22.9; 3.78 / 0.577 / 20.0; 3.86 / 0.537 / 18.2 | same |
| (d) 1.5 nats up to 5 / up to 8 letters | 2.77 / 0.213 / 7.9; 2.85 / 0.204 / 7.5 | 3.98 / 0.557 / 19.1; 4.07 / 0.546 / 18.6 | same |
| deliberate lengthening ("sooooo" scores like the word it shortens to, times 1e-3 or 1e-4) | no change in the out-of-lexicon rate (208 against 205 words changed) | | not kept |

(a) is the large effect: a character model that has also seen names, slang, product names and jargon makes a plausible unknown string much likelier than the dictionary's words alone do, at no cost in words wrong and none in misspellings corrected (the trigram; the four-gram buys 0.2 points of words wrong for 7 points of misspellings, because it makes misspelt real words more probable, and costs a 1 MB table in an asset, so it was not taken). The strings are the corpus' tokens that occur at least twice, are not words of the English dictionary and are a-z with at most one apostrophe (`EvalMain buildchars`; `assets/chars-extra-en.txt`, 6,398 strings, 54 KB, same cleared sources and filters as the n-gram asset, GoEmotions not used; attribution in the NOTICE). It is read at lexicon build time, English only. (b) does nothing here: what the cleared corpora have frequently and the dictionary lacks is assistant-chat jargon (api, json, github), not what people type in chats; not shipped. (d) is a point on the trade-off line, as the margin and the unknown-word mass were in section 14: words wrong plus twice the false corrections stays flat; 2.5 nats for up to three letters is taken because with the character model it costs 0.08 points of words wrong on casual text (0.00 on own text) for 0.16 and 0.20 points fewer false corrections.

**(c) Touch cleanliness: the touch term already expresses it.** Moving a tap from the center of the aimed key (shifted by the personal offset) toward its neighbor, the log density of the aimed key minus the neighbor's is +8.55, +5.40, -0.06, -5.52, -8.43 nats at 0, 0.25, 0.5, 0.75, 1.0 key widths (mean of 12 horizontal pairs; times alpha 1.6 against a margin of 3.5): a clean tap costs a replacement hypothesis 8 to 14 score nats, a tap on the border costs nothing. The model is not flat near the centers; no rule was added. In the simulation the out-of-lexicon words that were changed did not have unclean taps (changed share by the largest tap deviation: below 0.35 key widths 3 %, below 0.5 8 %, beyond 8 %, after the change).

**Result** (before / after; own text, casual):

| | before | after |
|---|---|---|
| words wrong after correction | 2.78 / 3.78 % | 2.78 / 3.86 % |
| correct words wrongly changed | 0.405 / 0.694 % | 0.204 / 0.537 % |
| out-of-lexicon words changed, raw | 16.2 / 25.3 % | 7.5 / 18.2 % |
| ... without the apostrophe repairs (121 contractions), casual | 15.5 % | 7.6 % |
| casual, class "other" (names, slang, other typos) | 15 % | 6 % |
| by length 3 / 4 / 5 / 6 / 7+ letters, own text | 11 / 29 / 23 / 15 / 12 % | 0 / 26 / 14 / 9 / 10 % |
| by length 3 / 4 / 5 / 6 / 7+ letters, casual | 15 / 43 / 45 / 17 / 17 % | 4 / 35 / 43 / 13 / 16 % |
| casual, class "other", by length 3 / 4 / 5 / 6 / 7+ | 17 / 22 / 20 / 9 / 10 % | 1 / 10 / 17 / 5 / 8 % |
| misspellings corrected (clean / noisy taps) | 64.8 / 70.5 % | 65.0 / 70.5 % |
| chat abbreviations kept (51 words, noisy / clean) | 99.9 / 100 % | 99.9 / 100 % |

The raw casual figure stays near 18 % because 12 points of it are the apostrophe repairs (kept by design) and the rest are real typos and British spellings that are corrected; the target of about 10 % is met without them (7.6 %, own text 7.5 %) but not on the raw count. Words wrong casual rises 0.08 points (within the 0.3 allowed); the four-gram would have lowered it by 0.2 at the price of misspellings. The frontier of the same change: no bonus: casual 3.61 wrong, 0.649 false, 22.9 % raw; 1.5 nats: 3.78, 0.577, 20.0 %; 2.5 nats: 3.86, 0.537, 18.2 %.

**What the shadow said (a correction to section 13).** The shadow decoder scored every token as if the live path would decide it, including numbers, tokens with a digit where slips are not fixed, tokens in a field the decoder does not decide, and tokens of a single tap, which `LiveDecoder.decide` never decides (`MIN_TAPS` 2, `NOT_ELIGIBLE`). Their would-be replacements were counted as false corrections: in an export from a phone a share of the would-be changes of out-of-lexicon strings were numbers and one-letter strings. The shadow now logs `would_kind` 3 for such tokens ("the keyboard's own rules decide"; `Suggest` hands it the eligibility in the `ShadowNote`), and the analysis script counts the keyboard's decision for them (for logs without the value: a literal without a letter or a token of one tap). Where HeliBoard's correction is a whitelist or shortcut one (`KIND_WHITELIST`, `KIND_SHORTCUT`, logged as `source_kind` 3 or 7 of the committed candidate) the live path lets it through when the decoder keeps the typed string (`live_reason` 13); the logs show whether any such event exists, and in the exports so far the decoder's "keep" never met one: the events where the decoder would keep and HeliBoard corrected were plain corrections (kind 1), which the decoder genuinely does not make.

Rebuild: `eval-data.sh` (section 14), then `EvalMain buildchars data=~/data/phone-sim-new min=2 out=app/src/main/assets/chars-extra-en.txt`; the experiments are `EvalMain run` with `chars=lexcorp charmin=2` and `ushort=2.5` in the system line, `EvalMain touchcurve` for (c), `EvalMain buildextra` for (b); `OOVDUMP=file` makes `run` write every out-of-lexicon word typed right with its output and its largest tap deviation.

## 16. The cascade in the app: the on-device model as a second opinion (`vb_decoder_cascade`, default on, only with `vb_decoder_corrects` on)

Offline result (experiment of 2026-11-22, branch p2-lmexp; the report is not in this repository): letting the model rescore the decoder's best candidates only where the decoder is unsure gets the whole gain of always asking the model (words wrong 2.97 to 2.34 % on the motor-slip set, 3.80 to 3.18 % on casual text, correct out-of-lexicon words changed on casual text 28 to 17.5 %) for 4 to 6 % of the words (4 to 7 model calls per 100 words). This section is how it is built; nothing here has been measured on a device.

**The rule** (`CascadeRule` in `:engine`, tested in `DecoderTest`). *Unsure*: the best hypothesis is less than T nats above the runner-up (hypotheses of the decoder's ranking, the literal included), or the best non-literal hypothesis is within T nats of the margin that decides about the literal, on either side (the decoder's own margin: 3.5 with the n-gram, 3 with the unigram; apostrophe-only forms 2). T = 2.5 (hidden preference `vb_cascade_threshold`, string, 0 to 20). *Asked*: the best 4 hypotheses plus the literal, as whole words (two-word hypotheses as one string), in one batch. *Decision*: model log probability of the whole word + 1.3 x touch log-likelihood; the best non-literal replaces the literal if better by 3.0 nats (apostrophe-only forms 2.0); a literal the model cannot score leaves the decoder's decision standing, a candidate it cannot score is no candidate. These are the experiment's values (alpha 1.3, margin 3, apostrophe margin 2, top 4, T knee 2 to 3); they were not re-tuned for the app, and the model's strings are lower case as in the shadow's late look.

**Latency design** (`CascadeLive`, `LlmGlueCore`, `InputLogic`). Typing never waits for the model except in one place, bounded by a budget.
1. *Ahead of time.* Suggestions are recomputed after every key. `LiveDecoder.decide` runs the rule on the decoder's result; if the decoder is unsure, the word has at least three letters, the model is loaded and its context is warm, a ticket (typed word + candidate strings) is noted. After the suggestions are shown (main thread) and 60 ms after the last key (so a word still being typed makes one request, not one per key) the text before the word is read from the connection's cache, with the transformation the shadow scoring uses, and one request is queued at the glue. The model's single worker runs it; on its answer the ticket is finished and the suggestions are recomputed (a posted message), which now uses the model's decision (the strip shows it, Space inserts it).
2. *At the commit.* Space or a mark: a finished ticket is used at once; a ticket still on its way is waited for **at most 40 ms** (hidden preference `vb_cascade_wait_ms`, 0 to 500), on the main thread, then the decoder's own decision stands and the late answer is dropped (the shadow's late look has the model's scores for the log). So a commit waits at most the budget plus one synchronous recomputation of the suggestions (about a millisecond). A ticket that was not yet queued (typed very fast) is queued at the commit and waited for the same way. No ticket (decoder sure, cold context, model off): no wait at all.
3. *No model call on the main thread*: the request is queued and answered on the engine's worker (`CascadeGlueTest`, `VbCascadeTest.theCascadesRequestGoesBefore...`).
4. *The worker's order.* The engine keeps one running request and cancels it when another is submitted, so every request goes through the glue, which has one in flight at a time. The cascade's request has its own slot (only the newest is kept; a replaced one gets no answer), taken before the queued shadow scoring and the context appends of committed words, never in front of the request that runs (a running model call cannot be taken back; it is at most one scoring call). The shadow requests keep their order and their limit of three waiting.
5. *Warm context.* The model's context is warm for a field when a request of this field was answered, within 60 s, without evaluating the whole text again (`contextFull` false: the first answer after a load or a field change is a full evaluation and does not count); a field start clears it. Cold: no cascade for the word (status 4). Appending the committed word to the context (about 25 ms) is the shadow scoring's request at each commit, in the background as before.
6. *Gates.* Switch `vb_decoder_corrects` on, `vb_decoder_cascade` on, model installed, loaded and warm; nothing in password fields (the decoder decides nothing there), nothing while incognito (no cascade settings; the shadow does not run), nothing for tokens the decoder does not decide.

**Log** (schema 12, `cascade` of the decoder element, docs/vibeboard-collect-schema.md): per live decision the status (not needed / used ready / used after waiting / timed out / unavailable), the model's change (agreed / another candidate / kept the literal) and the wait in ms; per word whatever the switch says: whether the decoder was unsure, which candidates the model would be asked about, and, when the model's scores arrive after the commit (the late look), what the cascade would have decided (agree / another / keep literal) and which candidate. Timing stages: `cascade_not_needed`, `cascade_ready`, `cascade_waited` and `cascade_timeout` (ms = the wait), `cascade_unavailable` (live decisions by outcome), `cascade_call` (requests, n = strings), `cascade_model` and `llm_cascade_score` / `llm_cascade_context` (model time): requests per 100 words = calls over the sum of the five outcome counters. The analysis script has a section 8 for it. With the decoder switch off the shadow logs the would-be cascade decision for every unsure word, so the user's normal typing judges the cascade before it is switched on.

**Tests** (fake model, through the real InputLogic, Suggest, glue and engine): `VbCascadeTest` (a sure decision never asks; an unsure one asks and the model's choice is applied; a model that agrees changes nothing; an answer that is late is waited for within the budget and then the decoder stands; one that arrives within the budget is used; a cold context means no cascade; the switch off changes nothing and the shadow logs the would-be decision; the cascade preference off gives the decoder's own output; password and incognito: nothing; no model call on the main thread), `CascadeGlueTest` (warm rule, the cascade goes before queued shadow requests and is answered on the worker, a newer request replaces a waiting one), `DecoderTest` (the rule), `DecoderLogTest` (schema round trip, the would-be decision).

**Limits.** Measured offline on simulated typing with the model on a host CPU; the 28 ms per call and 25 ms per context append on the target phone are planning figures, not measured for this document. The first two words of a field are never cascaded (cold). The request goes out 60 ms after the last key: a word typed in less than the model's time per call plus that delay (about 60 + 55 ms) is waited for up to the budget and then falls back to the decoder, which the log counts as timed out.

## 17. Next-word suggestions from the model (`vb_llm_predictions`, default on, branch p2-predict)

**What it does.** After a space the strip shows HeliBoard's own predictions at once. In the background the model fills all three slots: candidates are gathered from (a) HeliBoard's own next-word list (the user's history first), (b) the bundled n-gram's followers of the last one or two words (15 + 25 words), (c) every known word whose first token is among the model's best 50 next word-start tokens (the 6 most frequent words per token; the first-token index is built from the phone lexicon plus the user's words, in chunks on the model's worker and a builder thread, never from the dictionary files). About 227 candidates are found on average; a cheap score (the model's first-token log-probability plus the word's unigram share of its token class, blended 60/40 with the n-gram's log-probability) keeps 24 (history candidates are always kept); the model scores the 24 as whole words in one batch (`Llm::score_words`); the final score is the model's log-probability + a weight times the n-gram's log-probability + the personal boost. The best three are shown, best in the middle. Code: `engine/.../predict/PredictCore.kt` (pure), `app/.../predict` (hooks, strip rule, index), native `Llm::top_tokens` / `first_tokens`.

**Personal boost** (history candidates only; HeliBoard's history predictions carry no usable counts, so it is by rank): the keyboard's first history prediction gets a factor of 64 on its probability (ln 64 = 4.2 nats), the second 32, and so on halving, never below 0.5 (and never above 64). Cap 64x and floor 0.5x are starting values from the plan's range (50-100x, 0.5x); there is no user data offline, so they are not tuned. A history word 4 nats behind the model's favorite still wins, one 6 nats behind does not (unit test).

**The weight of the table by context.** The model alone is poor with little text and good with a lot; the n-gram weight beta (by words of context the model really had: 0, 1, 2-3, 4-7, 8-15, 16+) was chosen on the oasst/hh **dev** split (sweep 0, 0.25, 0.5, 1, 2 by hit rate of the first three): 2, 2, 1, 0.5, 0.25, 0.25. Bucket 0 and 1 are not better than the table alone.

**Strip rule.** With no word of text before the cursor (the start of a field) no request is made at all: the model is worse than the table there (casual text, 0 words: top-1 2.7 % against 12.0 %), HeliBoard's strip stays and the event is logged as skipped (arrival 6). Otherwise the model's result replaces the strip only if (1) it arrives within 250 ms of the request (the target is 120 ms; the arrival time is logged either way), (2) no touch went down on the keyboard or the strip since the request started and no pointer is down now, (3) nothing was typed or changed since (no composing word, the strip object is still the one shown). A late or invalidated result is dropped. A result that equals the strip changes nothing (no flicker). Words HeliBoard already showed keep their slot where they are among the model's top three; the others fill the free slots, the best of them in the middle when the middle was empty or its word is gone (`StripArranger`). Tapping a suggestion is HeliBoard's own prediction pick (KIND_PREDICTION). Nothing runs in password, no-learning, incognito, email, address or the app's own fields, or with the switch off; the offensive-word setting filters the added words (the main dictionary marks them with frequency 0, as `forEachUserWord` already assumes). Predictions are a job of their own at the model's worker: a prediction never replaces or cancels a waiting or running score request of the shadow scoring or the cascade, and goes before waiting ones.

**Offline hit rates** (`EvalMain predict`, real model Q4_K_M through the host library, the same Kotlin code as the keyboard, true previous words of the sentence as context, a target word outside the lexicon counts as a miss; in-lexicon share of targets 97-99 %). *pairs* = the n-gram's bigram followers of the previous word (stand-in for the keyboard's dictionary pairs); *trigram* = the n-gram with both words, ranked by its interpolated estimate; *table-candidates + model* (noc) = the pipeline without the model's own tokens; *pipeline* = as built. Hit rate in percent of the first (top-1) and the best three (top-3).

Casual text (GoEmotions dev + test documents, never used for the asset; 1,120 sentences, 10,285 words):

| words of context | n | pairs 1 / 3 | trigram 1 / 3 | table + model 1 / 3 | pipeline 1 / 3 |
|---|---|---|---|---|---|
| 0 | 1,120 | 12.0 / 16.2 | 12.0 / 16.2 | 0.6 / 15.3 | 2.7 / 16.2 |
| 1 | 1,120 | 10.5 / 18.9 | 10.4 / 20.4 | 13.2 / 20.5 | 13.7 / 23.4 |
| 2-3 | 2,128 | 8.8 / 17.7 | 12.2 / 21.2 | 14.1 / 23.5 | 15.5 / 26.6 |
| 4-7 | 2,977 | 9.8 / 17.8 | 11.5 / 19.5 | 15.0 / 24.5 | 17.2 / 29.1 |
| 8-15 | 2,407 | 9.4 / 17.4 | 10.0 / 18.0 | 16.1 / 25.8 | 18.6 / 33.2 |
| 16+ | 533 | 10.3 / 17.3 | 12.2 / 20.1 | 21.2 / 29.1 | 22.3 / 35.7 |
| all | 10,285 | 9.8 / 17.6 | 11.3 / 19.3 | 13.6 / 23.4 | **15.5 / 27.9** |

The oasst/hh test split (the asset's own kind of text; 1,120 sentences, 14,598 words):

| words of context | n | pairs 1 / 3 | trigram 1 / 3 | table + model 1 / 3 | pipeline 1 / 3 |
|---|---|---|---|---|---|
| 0 | 1,120 | 5.7 / 17.8 | 5.7 / 17.8 | 1.2 / 12.2 | 5.4 / 17.8 |
| 1 | 1,120 | 23.0 / 38.3 | 27.1 / 42.2 | 13.9 / 28.6 | 24.9 / 41.2 |
| 2-3 | 2,192 | 16.3 / 29.8 | 24.1 / 37.5 | 20.6 / 35.1 | 26.2 / 40.4 |
| 4-7 | 3,687 | 16.0 / 27.0 | 20.5 / 31.0 | 25.0 / 37.4 | 28.6 / 42.6 |
| 8-15 | 4,430 | 16.2 / 26.4 | 19.2 / 29.9 | 27.1 / 39.5 | 32.3 / 49.1 |
| 16+ | 2,049 | 16.4 / 26.7 | 19.8 / 30.5 | 31.3 / 41.0 | 39.0 / 56.8 |
| all | 14,598 | 15.9 / 27.4 | 19.9 / 31.4 | 23.2 / 35.6 | **28.7 / 44.2** |

**Does the model only do well with enough context?** Yes. With no or one word of context the table is as good or better (casual 0 words: table 12.0 / 16.2 against the pipeline's 2.7 / 16.2; the pure model without the table, beta 0, is at 0.6 / 3.3 there); with one word it is mixed (the pipeline is ahead on casual text, the trigram on the asset's own kind of text); from two or three words on the pipeline is ahead, and the lead grows with the context: top-3 at 16+ words is 35.7 % against 20.1 % for the trigram on casual text, 56.8 against 30.5 on the asset's own kind of text. The pure model (beta 0) is at 14.7 / 25.2 over all words of casual text, the weighted pipeline at 15.5 / 27.9. On the app side the logs say the same for the phone (`scripts/vibeboard_lm_analysis.py`, sections 8 and 9: by words of context, how often the model's favorite is what the user kept, and how often a shown prediction is tapped).

**How much the strip would change.** Against the table's own top three (the stand-in for what HeliBoard shows), the pipeline's three words are a different set in 82.7 % of the positions on casual text (86.2 % on oasst), its best word differs in 69.5 % (69.2 %), and its best word is not among the table's three in 41.0 % (42.6 %). So the strip changes at nearly every space once the result is in time; the rule of keeping HeliBoard's words in their slots limits how far the eye has to move.

**Speed** (c2d-standard-16 server, 4 threads, idle; the phone numbers come from the `predict_*` timing stages): appending the word to the context 5.9 ms, reading the best 50 next tokens 0.3 ms, scoring 24 candidates as whole words 81 ms (the phone measures about 25-30 ms for a scoring call); 227 candidates are gathered on average, 24 kept. First-token index: tokenizing the 150,000-word lexicon takes a few seconds, once per kind of position (mid-sentence, sentence start) and lexicon.
**Not tested offline:** the personal history candidates (there is no user data), the offensive filter on real dictionaries, the arrival time on the phone (the 250 ms rule), HeliBoard's real dictionary pairs (the n-gram stands in for them).

## 18. The live decision and typing pace

**The report.** Replaying the same simulated taps into the keyboard on the emulator (decoder switch on, 802 words, build phase2a-26): 39 words wrong at a slow pace, 55 at about 8 taps/s, 69 at full speed (18 taps/s), 40 at full speed with a 300 ms pause after each word; the decoder off was not pace-sensitive. It looked as if the word committed at Space was often not the decoder's decision when Space followed the last letter quickly.

**What was checked.** (1) The commit path: `commitCurrentAutoCorrection` runs the suggestion update synchronously if one is pending (it is computed on another thread, the caller waits at most `GET_SUGGESTED_WORDS_TIMEOUT`, 200 ms); a word's autocorrection is cleared with every letter, so a commit can never use an older prefix's result, but a dropped or timed-out update left the word uncorrected (the decoder had no decision, `live_reason` 12). (2) The tap snapshot the decision reads is published by the key thread after each letter and after every event; the live reasons of a turbo run on the emulator (build 37, 860 events) were: decided 814, too few taps 23 (one-letter words), not eligible 22, none "taps do not spell the text"; for all 816 live decisions the committed word was the word the decision output. (3) The same runs on the emulator: build 37 at full speed 37 words wrong, build 26 at full speed 37 words wrong with a 60-word clean control before the run and **69 with the 280-word control the earlier runs used**. So the difference is not pace and not the commit.

**The cause.** Each run starts with a clean control (taps on the key centers), then "Erase collected data", then the simulated taps. The personal touch model is rebuilt from the collected statistics at most every three minutes, and **erasing did not drop the model that had been fitted from the control**: for up to three minutes the decoder kept deciding with a model of perfectly centered taps, which reads every ordinary off-center tap as evidence for a neighboring key. Evidence from the replay rows: in all runs about 70 % of the sentences typed in the first 180 s of the run came out wrong against about 45 % afterwards (turbo 43 of 61 sentences against 12 of 26, slow 16 of 23 against 26 of 64): the bad period is a fixed span of wall-clock time, and at a fast pace more of the run falls inside it. The pause after each word and the slower paces lengthen the run, so fewer words fall inside it. The decoder off does not use the personal touch model for its decision, which is why it showed no pace effect. For a real user the same fault is smaller but real: after "Erase collected data" the decoder kept a personal model fitted from the erased taps.

**What was changed.** (1) Erasing the collected data drops the decoder's personal touch models at once (`DecoderShadow.forgetTouchModels`); a model that is still the printed-center default is rebuilt after 20 s, not after three minutes (it becomes personal soon after the 300th labeled tap). (2) The commit is made safe against any stale or missing decision: with the decoder switch on, if there is no decision for exactly the typed word and its taps (`LiveDecoder.staleFor`: no decision for this string, or the tap snapshot changed since), it is computed at the commit on the spot (about 4 ms on the phone, `Suggest` on the main thread, `InputLogic.vbRecomputeAtCommit`); if that still gives nothing, `live_reason` 14 says so. The cascade keeps its own rule (it waits at most its budget, after this check). Timing stages `decoder_commit_recompute` and `decoder_commit_stale` count how often.

**Tests.** `VbPaceTest` (the handler answers `hasMessages` like the real one): the last letter and Space or a mark posted back to back with the update pending; with the update dropped or timed out the committed word is the decoder's decision for the complete word (these two fail without the change); the same sentence at two paces gives the same text; the decoder off is unchanged; the recompute is counted only when needed; erasing drops the touch models.

## 19. The personal language store (`vb_personal_store`, default on, branch p2-personal)

**What it is.** `dev.vibeboard.engine.personal`: case-folded words with counts that fade on a word clock (half-life 30,000 kept words),
the word pairs and triples the user typed one after the other (one-offs dropped after a week), in a primitive hash table; the app side
(`dev.vibeboard.personal.VbPersonal`) records only words the user keeps and stores the counts encrypted (see PRIVACY.md and the schema
document). **Personal weight** of a candidate w after the last words u v: Witten-Bell smoothing toward the background at every level,

    r0(w)    = [(c(w) + l0 P_bg1(w)) / (N + l0)] / P_bg1(w),            l0 = T0 + 3000   (T0 word types, N kept words, P_bg1 unigram)
    P1(w|v)  = (c(v w) + l1 P_bg(w|ctx) r0(w)) / (c(v .) + l1),          l1 = T(v) + 3
    P2(w|uv) = (c(u v w) + l2 P1(w|v)) / (c(u v .) + l2),               l2 = T(u v) + 3
    weight   = P2 / P_bg(w|ctx), clamped to [0.5, 50], normalized so that sum P_bg w over the candidates is unchanged, clamped again.

P_bg is the bundled trigram (or the unigram without it); a store word outside the lexicon gets at least the user-dictionary probability
of its count (`UserWords.lpOf`), so names and slang are not buried by the unknown-word mass. The pseudo-counts (3000 at the word level,
3 at the pair and triple levels) keep the weight near 1 until the user has typed enough: pure Witten-Bell (no pseudo-counts) costs 2.9
points of next-word top-1 after 100 words of history. Uses: the decoder's language model (`PersonalLm`, live and shadow), the typed
string protected and the user-word trie once a word was kept twice (or at once when the user restored it: a single unnoticed typo must not
become protected; the counts start at the first use, a word's weight and known status at the second), personal continuations as
prediction candidates, and the weight
in place of the rank-based history boost. A word that becomes known marks the first-token index stale; it is rebuilt at the next idle
moment (with the trie of user words), at most every 5 minutes. In e-mail and address fields the store is neither recorded nor used
(no weight, no known words, a trie without its words). Without the model the store reaches the strip through the personal predictions
of section 22 (before that, only through the model pipeline); HeliBoard's own history predictions are unchanged.

**Offline evaluation** (`EvalMain personal`, engine-eval `PersonalEval.kt`). Stand-in users: three writers A, B, C, the most active
participants of one public chat channel's logs for one year (irclogs.ubuntu.com; selection: most words; evaluation only, nothing of the
text is kept in the repository). For each: the test text is 4,000 words from word 10,000 on; the store learns the 0 / 100 / 1,000 /
10,000 words right before it. Next word: candidates are the asset's followers plus the store's continuations, all positions (about
12,000 per history size); `boost` ranks the store's continuations like today's history boost. Decoder: the live operating point with the
asset, a simulated typist on the standard geometry with a generic touch model (no personal touch data), about 11,000 tokens. Mean of
the three writers (decoder) or pooled (next word):

| history | next word top-1 / top-3, trigram | boost | personal weight | decoder words wrong / false corrections, without | with |
|---:|---|---|---|---|---|
| 0 | 11.18 / 19.35 | 11.18 / 19.35 | 11.18 / 19.35 | 8.24 / 1.54 % | 8.24 / 1.54 % |
| 100 | | 10.53 / 19.13 | 10.45 / 19.10 | | 8.02 / 1.53 % |
| 1,000 | | 10.65 / 19.03 | 10.41 / 19.35 | | 7.37 / 1.64 % |
| 10,000 | | 11.91 / 20.49 | 11.42 / 20.53 | | 6.19 / 0.96 % |

The decoder rows were measured with a store word known from its first kept use; the app now waits for the second use (or a restore), which
gives up part of the protection of words used once in exchange for not protecting unnoticed typos (not re-measured).
Through PredictCore with the real model (300 positions per writer and history size, with a word of context): top-1 / top-3 17.1 / 29.4
with no history; at 1,000 words 17.4 / 30.0 (boost) and 17.9 / 29.6 (weight); at 10,000 words 18.3 / 29.7 and 18.2 / 29.7. The weight
is as good as the boost for next words (the differences are within noise) and is the one formula that also helps the decoder: a quarter
fewer wrong words and a third fewer false corrections after 10,000 words. Sweeps: cap 20 / 50 / 100 differ by less than 0.1 point; a
floor of 1 instead of 0.5 gives +0.4 top-1 at 1,000 words but 0.3 points more wrong words in the decoder at 10,000; the half-life (5,000,
20,000 words or none) changes nothing measurable here (the test follows its history directly), so it was set long enough to forget only
over weeks. Size after 45,000 kept words (a heavy month): 4,600-5,300 words, about 8,000 pairs and 7,000-8,600 triples, 210-220 KB on
disk (about 100,000 entries per MB), encode about 80 ms on the VM.

**Not measured:** the effect of the kept-word rule on typing on a phone (deleted words), the store on a phone (memory, save time), drift
over months.

## 20. Context-aware key targets (`vb_key_priors`, off by default)

Each key's touch region grows or shrinks with how likely that key is next. The keys are drawn as always.

**The prior** (`Decoder.keyPrior`, `KeyPrior.kt`). After every tap, P(next key | taps of the word so far, previous two words) is built from the beam search that the decoder runs over those taps anyway. The search leaves prefix hypotheses (trie node n, P(taps | prefix n)). Each hypothesis spreads its weight over the letters that can follow n, in proportion to the language model's mass of the words below each child (`SubtreeMass`). It also gives weight to the end of the word, in proportion to the probability of the word that ends at n. For the bundled n-gram these subtree sums are exact: interpolated absolute discounting is a discounted part, nonzero only for the context's followers, plus back-off weights times the unigram, and the unigram's subtree sums are fixed. So one pass over the followers per context is enough, and every lookup after it is O(1). The user words take part with their stored frequencies. A word outside the lexicon is one more hypothesis: P(unknown | context) x the character model's prefix probability x the likelihood of the taps under the keys that were typed. It spreads its weight flat (letters alike, digits 2 %, end of word 15 %), and its share never falls below `unknownFloor` (0.05). So a name or slang word stays typable, and after a long prefix that no word begins with, the prior goes flat by itself. The end of the word is split between the space (0.88) and the period, comma, question mark and exclamation mark. Because each hypothesis keeps its own weight, an earlier slip in the word does not distort the prior (a slipped first tap still leaves the right prefix with most of the weight). At a word start the prior is the context's distribution of first letters.

**The decision** (`PriorRule`). Only letters, digits and the space bar can be chosen. A tap that the stock cells give to a function or punctuation key is never touched, and such a key is never chosen. The score of key k is ln P(touch | k) + max(gamma (ln pi_k - ln pi_max), -cap). The prior acts only where it changes the touch model's own choice. With a flat prior, or where prior and touch model agree, the static decision stands (personal hit regions, space edge, or the stock cells when those are off), so the rule composes with whatever the static regions are. Safeguards: (1) the cap bounds what the prior can contribute, so only a key whose touch likelihood is within `cap` nats of the best can win; (2) a tap inside the inner `core` fraction (half width and half height) of its printed cell always keeps the static decision; (3) the unknown-word floor keeps every letter at a minimum probability, which with gamma 0.5 already bounds the prior at about 3 nats, so the cap is a second, rarely binding guard. Operating point: gamma 0.5, cap 3 nats, core 0.5, floor 0.05 (generic values, `KeyPriors`).

**Measured** (`EvalMain keyprior`, merge `keyprior-merge`: simulated typing tap by tap, the decision of every tap under each rule, the decoder at the live operating point on the phone lexicon with the bundled n-gram; letters may land on the space bar and spaces on letters; dev text for the choice, test text for the final table; standard errors over independent shards, differences paired). Systems compared: printed cells, static personal regions, static plus an approximation of the space edge (the baseline), the touch model's own argmax, and the prior at several gamma, cap and core values, all on the same taps. The results are kept outside the repository because the simulated typist is fitted to one writer's statistics. Qualitatively: the prior removes a large share of the wrong letters left by the static regions in dictionary words. Out-of-lexicon words come out slightly better on net, but with a small number of correct taps flipped to a wrong key (the worst case; gamma 0.5 halves it against gamma 1 at equal gain). Spaces lost to the bottom row and letters lost to the space both fall. Words wrong after the decoder's correction change very little, as the plan expected, because the decoder re-reads the raw touch points at the space. A core of 0.5 costs almost nothing against no core; larger cores cost visibly. Cost: well under a millisecond per keystroke on a server core (median); the first tap of a word costs most, because of the context pass.

**In the keyboard** (`dev.vibeboard.engine.KeyPriors`, `PriorTouch`; hooks in `InputLogic.vbKeyPrior`, `KeyDetector`, `PointerTracker`). After every input event (and after a strip pick) the main thread gives the composing state a new id and hands the composing word, its taps (the collector's immutable snapshot) and the previous words to a latest-wins job on its own thread. That job works on the live decoder's instance (`LiveDecoder.priorFor`: same lexicon, touch model, n-gram, user words). With `vb_decoder_corrects` on and at least two taps, it decodes the word and reads the prior from the same search. The decode is kept, and the suggestion pass takes it instead of decoding again when it asks for the same word (same taps snapshot, context and user words). The result is published as one immutable snapshot carrying the state id. When the first finger goes down, the key detector takes the snapshot only if its id is the current one and its geometry is the keyboard's. A cursor move, field change, restarted word or newer event makes it stale. Without a current snapshot, for a second finger while another is down, in fields whose taps are not collected (password, incognito, no-learning, e-mail, URI, lock screen), and on any exception (`HitGuard`), the static decision stands. Nothing waits for the prior. The first decision of a touch is kept while the finger stays within a quarter key of where it went down, so press, small moves and release agree.

**With the pace fix (section 18) and the personal store (section 19).** The commit-time recompute asks the live decision again. When the prior's job has already decoded exactly this word (same taps snapshot, context and user words, and no user-known literal), that decision takes the job's decode instead of decoding a second time. A snapshot is published only if its state is still the current one: the check and the publish happen under the same lock that every new state takes. So a word that was committed (or any event) while its prior was being computed never gets a snapshot. "Erase collected data" drops the snapshot and makes any job in flight stale, together with the decoder's fitted touch models. The prior works on the live decoder's language model, so it carries the personal weight. Its subtree sums (`PersonalMass`) move the words the user continued the context with (the store's pair and triple followers) to their personally weighted probability, reading them without touching the decision's log (`PersonalLm.scoreQuiet`). The store's words outside the lexicon are in the user-word trie, which the prior reads with their stored frequencies. With the store off, the sums are the background's exactly.

**Statistics stay comparable.** Taps are labeled by the final text, and the cells hold the offset from the labeled key, so pooled cells do not depend on which key was pressed. No separate profile is needed. Two places are handled: a Space that the prior gained from a letter cell is kept out of the tier-plain Space cell (as for the movable edge, whose estimate assumes those cells describe the stock edge), and the near-edge log marks presses decided with a prior in hand (mode + 3). The per-tier split (more words become tier plain when the prior fixes a slip) and the confusion counts do change meaning with the prior on. Analyzes of those should use the `prior.*` counters to know when it was on.

**Logged** (counters, docs/vibeboard-collect-schema.md): presses with the prior in play, ready in time, changed against the static rule, and for changed and unchanged ready presses whether a Backspace followed within two presses; timing stage `key_prior`.

**Tests.** Engine (`KeyPriorTest`): sums to one; flat with nothing known and after a long unknown prefix; concentrates on the obvious continuation; an earlier slip does not distort it; the unknown-word floor; n-gram context changes it; the n-gram subtree sums equal the model's word scores; a decode that asks for the prior gives the same one; the decision moves a border tap, keeps a core tap, respects the cap, leaves function keys. App (`KeyPriorsTest`, real keyboard and key detector, fake prior): a border tap goes to the likely key; a center tap never flips; a stale snapshot is ignored; only the current state's snapshot is used; a second finger gets none; switch off = today's detection exactly; incognito = none; an exception = the decision without the prior. `VbKeyPriorInputTest` (real InputLogic): every event asks with the composing word and previous words; the switch off, a password field and incognito ask nothing.

**Not done.** Drawing the keys differently (a later, separate step). The phone's cost per keystroke is not measured yet (the timing stage will show it). The space edge in the simulation is an approximation of the shipped rule.

## 21. A margin of its own for a typed string outside the lexicon (`LiveDecoder.UNKNOWN_MARGIN_NGRAM`, branch p2-decoder5)

**What changed.** `DecoderParams.unknownMargin`: the margin a replacement needs when the literal is neither a lexicon word nor given a probability by the caller (the user's dictionaries, `literalLp`); null = `margin`, as before. `DecodeResult.literalUnknown` says which margin applied. The live decoder uses 2.0 nats with the n-gram (`UNKNOWN_MARGIN_NGRAM`); every other literal keeps 3.5, apostrophe-only replacements keep 2.0, the unigram fallback keeps 3.0 for everything. The cascade measures "unsure" against the margin that applies (`CascadeRule.unsure(..., unknownMargin)`, used by `CascadeLive` and by the shadow's cascade log), so the model is asked around the decision the decoder actually takes.

**Why.** A string outside the lexicon and the typist's own dictionaries is mostly a slip, not a word meant as typed: in the simulation, of the one-word tokens whose literal is outside the lexicon, 92 % (own text) and 85 % (casual text) are slips (metric `litunk_intended` / `litunk_slip` of `EvalMain run`). Replacing such a string needs less evidence than replacing a real word. The cases this is about are one-letter typos whose correction leads the literal by a little less than the ordinary margin. (The maintainer's export was used as a check of the direction; its numbers are not recorded in this repository.)

**Measurements without the on-device model** (phone lexicon of 150,000 words, live operating point, simulated taps with the personal touch model; own text 14 shards, 54,768 tokens; casual GoEmotions text 14 shards, 54,751 tokens; every rule scored on the same taps). Words wrong after correction % / correctly typed words wrongly changed % / out-of-lexicon words typed right and changed % / cost3 = words wrong + 2 x false corrections per token (a false correction counts three times, section 3). Paired differences against the old rule have standard errors (across shards) of 0.015 to 0.04 points for words wrong and 0.02 to 0.06 for cost3.

| rule | own text | casual |
|---|---|---|
| before: margin 3.5 for every literal | 2.841 / 0.201 / 7.0 / 3.126 | 4.144 / 0.557 / 17.7 / 4.959 |
| unknown margin 3.0 | 2.768 / 0.216 / 7.7 / 3.075 | 4.088 / 0.587 / 18.9 / 4.946 |
| unknown margin 2.5 | 2.721 / 0.267 / 9.8 / 3.100 | 4.022 / 0.636 / 21.0 / 4.953 |
| **unknown margin 2.0 (taken)** | **2.662 / 0.306 / 11.5 / 3.097** | **3.925 / 0.661 / 21.9 / 4.893** |
| unknown margin 1.5 | 2.604 / 0.357 / 13.7 / 3.111 | 3.839 / 0.696 / 23.4 / 4.858 |
| unknown margin 1.0 | 2.587 / 0.414 / 16.1 / 3.175 | 3.770 / 0.744 / 25.2 / 4.858 |
| unknown margin 0 | 2.580 / 0.512 / 20.2 / 3.307 | 3.682 / 0.816 / 28.2 / 4.877 |
| margin 3.0 for every literal | 2.741 / 0.221 / 7.7 / 3.055 | 4.053 / 0.607 / 18.9 / 4.941 |
| margin 2.0 for every literal | 2.611 / 0.337 / 11.5 / 3.089 | 3.832 / 0.699 / 21.9 / 4.855 |
| short-unknown bonus 1.5 / 0 (instead of 2.5) | 2.794 / 0.231 / 8.3 / 3.122; 2.719 / 0.314 / 11.8 / 3.164 | 4.075 / 0.607 / 19.7 / 4.962; 3.874 / 0.674 / 22.3 / 4.860 |
| missed letter 3 / 10 times likelier in the decoder (`omit=`) | 2.828 / 0.226 / 7.9 / 3.150; 2.874 / 0.296 / 10.8 / 3.294 | 4.142 / 0.607 / 19.1 / 5.030; 4.170 / 0.674 / 21.4 / 5.156 |

Held-out misspellings of the Wikipedia list (part B, `spelleval`) corrected to the right word, clean / noisy taps: 65.9 / 72.1 % before, 73.3 / 76.6 % with the unknown margin 2.0 (a misspelling is a literal outside the lexicon); chat abbreviations kept (`abbrev`, 51 words, noisy and clean taps): 99.9 % in both.

**With the on-device model** (LFM2.5-350M through the host library, capitalized context as in section 16; 7 + 7 shards of 1,200 words, 8,208 and 8,226 tokens, the same seeds for every rule). Paired difference against the cascade as shipped (model asked when unsure, 4 to 6 % of tokens), words wrong / cost3, own text; casual:

| rule | own text | casual | tokens that ask the model |
|---|---|---|---|
| cascade as shipped | 2.083 / 2.449 | 3.319 / 4.097 | 4 % / 6 % |
| + unknown margin 2.0 | -0.025 +- 0.025 / 0.000 +- 0.037 | 0.000 +- 0.032 / +0.048 +- 0.036 | 3.5 % / 5.9 % |
| + the model asked for every unknown literal, its score mixed half and half with the decoder's (touch weight 1.6, margin 2.0) | -0.012 +- 0.012 / -0.012 +- 0.012 | -0.049 +- 0.017 / -0.073 +- 0.034 | 31 % / 32 % |
| + the model asked for every unknown literal, its own rule (1.3, margin 3.0) | +0.073 +- 0.051 / +0.098 +- 0.086 | +0.073 +- 0.094 / +0.122 +- 0.143 | 31 % / 32 % |

**Judgment.** Without the model, 2.0 is the point where the objective of both texts is at or below the old rule's (own text -0.03, casual -0.07) while words wrong fall by 0.18 / 0.22 points; the price is 0.10 points more false corrections of correctly typed words, almost all on out-of-lexicon words (+4.5 points of them changed). With the cascade answering, the change is invisible: it matters where the model does not answer (not loaded, cold context, timed out, cascade switched off) and for the shadow's would-be decision, which is the decoder's without the cascade. Not taken: a smaller short-unknown bonus and a cheaper missed letter (worse by the objective); asking the model for every unknown literal (no gain beyond the noise on own text, a small one on casual text, at five to eight times the model calls; the model's own rule alone is worse).

**The shadow log and the rule version.** No field changes its meaning: `would_kind` / `would_index` are the decision of the live rule, which now applies the unknown margin; a replay of logged scores has to apply 2.0 to a literal outside the lexicon. Because exports are cumulative and would mix decisions of the old and the new rule, every decoder element now carries `rule_version` (schema 16): `LiveDecoder.RULE_VERSION`, 1 for the rule before this section (and for older logs, which have no such element), 2 from here on. **Bump `RULE_VERSION` whenever the live decision rule changes** (a margin, the touch weight, a bonus, the moves as far as they change decisions), in the same commit, and say in this document what the new version means. The model's whole-word scores of the decoder's candidates (`lm_whole_word_logprob`) are already logged for every word the model scores in the background, so the question "what would the model say about an unknown literal" is answered by the existing exports.

**Tools.** `EvalMain run` keys `oovmargin=` (unknown margin), `omit=F` (missed letters F times likelier in the decoder, other moves unchanged); metrics `litunk_intended`, `litunk_slip`; `casc` keys `ask=unsure|oov|oovunsure|always`, `w=` (weight of the model in the second decision, the rest the decoder's own language model), `wo=`, `alphao=`, `margino=` (the rule when the model was asked only because the literal is unknown); `spelleval` and `abbrev` take `oovmargin=`. Tests: `DecoderTest.anUnknownLiteralIsDecidedByTheUnknownMarginAndEveryOtherLiteralByTheMargin`, `DecoderTest.theCascadeMeasuresAnUnknownLiteralAgainstTheUnknownMargin`.

**Tried after the unknown margin, not taken** (same simulation, 14 + 14 shards of 4,000 words, every rule on the same taps; paired differences against the rule of this section, own text / casual): a missed letter 2, 3 or 5 times likelier in the decoder (`omit=`): words wrong -0.007 / +0.004, +0.011 / -0.004, +0.031 / +0.011 points, false corrections 0.306 % -> 0.337, 0.355, 0.391 % (own text), objective +0.037 / +0.055, +0.080 / +0.066, +0.152 / +0.128: worse. The public misspellings list already makes a missed letter likelier than an extra one in the spelling channel (`SpellingModel.DEFAULT_SHARES`, section 10); there is no public record of thumb-typing mistakes on the dev VM to set the motor rate from. Candidate generation: beam 64 / 128 (live 32) puts the intended word among the candidates of a mistyped word 97.20 / 97.27 % of the time instead of 97.04 % (casual 96.51 / 96.56 % instead of 96.29 %), words wrong -0.037 +- 0.007 / -0.049 +- 0.009 points (casual -0.016 / -0.027), at 22 % / 53 % more time per token (0.94 -> 1.14 / 1.44 ms on the dev VM); a third edit per word (`edits=3`) and 40 candidates for the language model (`topk=40`) change no decision. The beam is left at 32: the gain is a few hundredths of a point and the live budget is a millisecond. (`cands=all` in a `dec` system line makes the "top 3" metrics count every hypothesis: candidate recall.)

## 22. Personal next-word predictions (`vb_personal_predictions`, default on, branch p2-ppred)

**What it does.** The word pairs and triples of the personal store (section 19) feed the next-word strip, as a mixture with the
background: P(w) = (1 - lambda) P_bg(w | context) + lambda P_user(w | context). P_user is the store's own estimate (Witten-Bell within
the store over triples, pairs and words) from the words it **knows** (kept at least twice): a word kept once gets 0 and is never a
candidate, so a single unnoticed typo is never predicted. lambda = 0.7 c / (c + 8), where c is the (faded) count of the last word as a
context in the store; with no followers of the last word, or at a sentence start (the store keeps no sentence starts), lambda = 0 and
nothing changes. `PersonalModel.userNext`, `PersonalPredict` (engine). No new data is stored and nothing new is exported or logged:
it reads the counts the store already has; it is used exactly where the store is (`VbPersonal.modelForUse`: not in password,
incognito, no-learning, e-mail and address fields, not while locked), and only after a space like every next-word prediction.

- **With the model** (`Predictor`, switch on): the store's personal weight of section 19 stays (the mixture factor in its place measured
  no better, see below); the store's continuations taken as candidates are restricted to the words it knows.
- **Without the model** (not installed, not loaded, its switch off, its index not built yet, the start of a field; `PersonalPredict.rankTable`,
  `PredictController.personalWithoutModel`): the n-gram ranks HeliBoard's own predictions, its followers of the last words and the store's
  continuations with the factor applied. HeliBoard's strip is replaced only if a word the store lifted is among the best three
  (`replacesStrip`), so at a sentence start and wherever the store has nothing on the last word, HeliBoard's strip stays exactly as it was.
  The ranking runs on its own worker thread (`vb-personal-predict`, one thread, its own n-gram instance because `AssetLm` keeps scratch
  state), never on the main thread: for each space the main thread only copies HeliBoard's words (at most 10) and the last two words
  and hands them over; the worker reads the store (its known continuations of the last words, up to 6, and their counts: hash look-ups
  under the store's read lock, which never waits), takes the n-gram's followers of the last words (up to 15 pair-context and 25 word
  followers, read and sorted from the n-gram's rows) and scores the candidates (24 on average, at most about 45) with the n-gram. The
  result replaces the strip only under the rule of the model's answer (nothing typed, touched or newer since); until then HeliBoard's
  strip stays, words HeliBoard showed keep their slot (`StripArranger`). Cost on the phone: timing stage `predict_personal_table` (ms
  on the worker, n = candidates; only while data is collected). Offline (`EvalMain ppbench`, one thread on a server core, 4,000 positions of
  another writer): a heavy month's store (45,000 kept words: 4,700 words, 8,900 pairs, 9,000 triples) p50 0.08 ms, p95 0.86 ms, p99
  1.1 ms, 42 KB allocated at p50 and 480 KB at p95 (mostly the n-gram's follower lists of frequent words); a store far beyond any real
  one (956,000 words kept with no compaction: 31,000 words, 284,000 pairs, 514,000 triples) p95 2.4 ms. The log records a replaced strip
  as shown (arrival 1, no model scores; source 3 for a word the store put there, with the store's factor code in the existing personal
  field).

**Offline evaluation** (`EvalMain ppred`, engine-eval `PersonalPredictEval.kt`). Stand-in users: 24 writers, the most active participants
of one public chat channel's logs for one year (irclogs.ubuntu.com; 19,000 to 160,000 words each; evaluation only, nothing of the text is
in the repository). For each: test text = 4,000 words from word 10,000 on; the store (shipped parameters) and a stand-in of HeliBoard's
own history dictionary learn the 0 / 100 / 1,000 / 10,000 words right before it. *hb* = the stand-in of HeliBoard's strip (the words the
writer typed after the last word or at a sentence start in the history, most often first, also words typed once; then the n-gram's pair
followers of the last word); *table* = the n-gram's ranking of those and its followers. A hit among the three saves the word's letters
(keystrokes saved = letters saved / (letters + spaces)). The settings were chosen on the odd-numbered writers (dev) by the mean top-3
rate at 100, 1,000 and 10,000 words (grid lambdaMax 0.3-0.9, k 0.5-8, a words-only share 0 or 0.1 with or without the store's most
frequent words as candidates; and three strip rules: replace when a lifted word is among the three, when the store changed the
n-gram's three, or always); the numbers below are the even-numbered writers (held out), pooled, top-1 / top-3 / keystrokes saved %.

Without the model (`hb` = today; `hb + personal` = shipped rule; 12 held-out writers, 47,907 positions per history size):

| history | system | all: top-1 / top-3 / saved | 0-1 words of context | 2+ words |
|---:|---|---|---|---|
| 0 | hb (today) = hb + personal | 9.30 / 16.30 / 7.66 | 7.52 / 11.55 / 4.49 | 9.97 / 18.10 / 8.87 |
| 100 | hb (today) | 7.12 / 14.73 / 7.32 | 3.72 / 8.25 / 4.30 | 8.41 / 17.19 / 8.48 |
| 100 | **hb + personal** | 8.41 / 15.70 / 7.81 | 3.86 / 8.54 / 4.47 | 10.13 / 18.41 / 9.10 |
| 1,000 | hb (today) | 7.75 / 14.65 / 7.65 | 7.79 / 13.20 / 6.95 | 7.74 / 15.20 / 7.91 |
| 1,000 | **hb + personal** | 10.38 / 18.54 / 9.47 | 8.50 / 14.82 / 7.64 | 11.10 / 19.95 / 10.18 |
| 10,000 | hb (today) | 10.11 / 18.10 / 9.67 | 9.74 / 16.70 / 9.32 | 10.26 / 18.62 / 9.80 |
| 10,000 | **hb + personal** | 11.63 / 20.68 / 11.01 | 9.57 / 17.18 / 9.27 | 12.41 / 22.01 / 11.68 |
| 0 | table only (reference) | 10.39 / 17.72 / 8.73 | 7.56 / 11.87 / 4.96 | 11.47 / 19.93 / 10.18 |
| 10,000 | table only | 10.60 / 18.21 / 9.03 | 8.00 / 12.96 / 5.50 | 11.59 / 20.20 / 10.38 |
| 10,000 | table + personal, always | 11.53 / 20.12 / 10.33 | 9.21 / 15.09 / 6.76 | 12.41 / 22.03 / 11.70 |

With the model (`pipeline` = today, which already has the store's weight and continuations; first 1,000 test positions of each held-out
writer, 12,000 per history size; at a sentence start both use the strip without the model):

| history | system | all: top-1 / top-3 / saved | 0-1 words of context | 2+ words |
|---:|---|---|---|---|
| 0 | pipeline (today) = blend | 14.54 / 24.00 / 12.82 | 8.91 / 13.19 / 5.15 | 16.86 / 28.46 / 16.02 |
| 100 | pipeline (today) | 13.53 / 22.95 / 12.71 | 5.31 / 9.56 / 4.90 | 16.92 / 28.47 / 15.97 |
| 100 | pipeline, blend instead of weight | 13.43 / 22.98 / 12.77 | 5.20 / 9.65 / 4.93 | 16.82 / 28.48 / 16.04 |
| 1,000 | pipeline (today) | 14.71 / 24.79 / 13.52 | 9.71 / 15.59 / 7.74 | 16.77 / 28.59 / 15.93 |
| 1,000 | pipeline, blend | 14.53 / 24.49 / 13.45 | 9.36 / 15.64 / 7.75 | 16.65 / 28.14 / 15.83 |
| 10,000 | pipeline (today) | 14.79 / 24.94 / 13.69 | 9.76 / 15.76 / 7.82 | 16.86 / 28.73 / 16.14 |
| 10,000 | pipeline, blend | 14.54 / 24.70 / 13.66 | 9.68 / 16.07 / 8.06 | 16.55 / 28.26 / 15.99 |

Choice on the dev writers (mean top-3 over 100 / 1,000 / 10,000 words): without the model hb 15.61, hb + personal (lifted word among
the three; lambdaMax 0.7, k 8) 17.93, "only if the store changed the n-gram's three" at most 17.24, table + personal always 18.26 (18.63
with a small words-only share and the store's top words as candidates). "Always" would replace HeliBoard's strip even where the store has
nothing to say, a change judged only against a stand-in of HeliBoard, and it loses at sentence starts (dev, 10,000 words, 0-1 words of
context: 14.22 against 16.27); the shipped rule keeps HeliBoard's strip there. With the model the best blend was 23.23 against 23.40 for
today's weight, so the model's pipeline keeps the weight.

**Not measured:** HeliBoard's real dictionaries (its history dictionary and main dictionary pairs are stood in for; the stand-in is
weak with a short history, which flatters the gain at 100 and 1,000 words), a phone (the ranking's real cost there: see the timing stage; the
thread, the strip in use), the store's fading over months (the test text follows its history directly), sentences after the first
in a message as context (each sentence starts afresh here), and any writer other than these 24 chat writers.

## 23. Context-aware key targets judged in shadow on a phone (counters `keyshadow.*`, branch p2-keyshadow)

The simulation cannot say how the prior does on a person's typing on a phone, and with the switch off nothing about it was logged; the exports hold no text and no per-tap context, so it cannot be replayed afterwards. The phone therefore judges it in shadow, as the word decoder was judged (section 13); the prior itself is section 20.

**What is compared.** Every labeled tap of a word whose final text is known, with the labels the touch statistics get (tiers plain, auto, pick, gold, the gold mid-word fixes included): the intended key (the label's target) against (a) the key the keyboard assigned and (b) the key the other rule would have assigned. Switch off: b is the context-aware key, from the prior the switch would have used for that tap (the taps of the word before it, the previous words Suggest noted for the word, the live decoder's lexicon, n-gram, touch model and user words, `KeyPriors.PARAMS` and `KeyPriors.RULE`, the printed key the touch landed on, the static key). Switch on: the roles swap; b is the static key, which the touch remembers where the prior changed it (`Tap.staticCode`). Counters `keyshadow.MODE.TIER.ZONE.WHAT`, MODE `off` or `on`, ZONE `core` (inside the prior rule's core of the printed cell, where the prior never acts: with the switch off a == b there by construction, a built-in check) or `edge`, WHAT `taps`, `a_wrong_only`, `b_wrong_only`, `both_wrong`, `differ`; per word `keyshadow.MODE.words`, and `keyshadow.off.no_state` (no lexicon yet, layout not usable), `keyshadow.off.no_note` (evaluated without the previous words), `keyshadow.off.failed`. The verdict is a sign test of `a_wrong_only` against `b_wrong_only`.

**Where it runs.** Nothing on the key path. At a commit the collector keeps a reference to the note Suggest left for the word (its previous words and user dictionaries); when the word is final and labeled (two words later, or at a field end, keyboard hide, cursor move or 30 s idle) it hands the taps and labels to `KeyTargetShadow`, which with the switch off queues the work on the decoder shadow's low-priority thread. There, one beam search over the word's taps gives the prior of every tap as it was about to be made (`Decoder.keyPriorsOfPrefixes`: layer i of the search over all taps is exactly the last layer of a search over the first i taps, so a word costs about one prior of the whole word, not one per tap; a test checks equality with the per-prefix prior), and `PriorRule` decides each tap. It has its own decoder instance (rebuilt when the lexicon, touch model or n-gram changes; timing `key_shadow_build`), so nothing the live decision, the live prior or the shadow decoder hold is touched; it reads the touch models without asking for or storing one (`DecoderShadow.shadowState`). Timing stage `key_shadow` (n = taps of the word). Same gating as the rest of the collection (only fields whose taps are collected; nothing in incognito), and counts of a word in flight are dropped by an erase.

**Which taps.** Only words whose every letter came from a tap that is still in the word (then the taps before each one are the composing state it was typed in); a mid-word fix is judged only if the taps before the replaced one were all typed before it. A word whose autocorrection was undone or that was retyped is judged on its original taps with the original word's note.

**Not covered.** The live prior can be late (not ready when the finger goes down) or dropped for a second finger; the shadow assumes it was always ready, so with the switch off it describes the prior at its best, and with the switch on the late presses simply count as a == b. Taps the keyboard never labels (a word left wrong and uncorrected, edits the collector loses track of) are not seen, as for every other statistic. The shadow's touch point is the tap's down point rounded down to whole pixels, as the key detector sees it.

**Tests.** Engine: the priors of all prefixes from one search equal the per-prefix priors (with and without user words). App (`KeyTargetsTest`): labels and their states, the capture travels with an undone autocorrection, mid-word fixes and their states, no job in fields that are not collected or in incognito, nothing for a word with a non-tap letter, an erase drops counts in flight, the switch-on static keys, the core zone. `VbKeyTargetShadowTest` (real keyboard and decoder): with the switch off the shadow computes and counts on labeled words and the text does not depend on it; with it on only counts are made.

## 24. Learned corrections (`vb_learned_corrections`, default on, branch p2-corrmem)

A typed string the user keeps correcting by hand the same way (dont -> don't, teh -> the) is corrected automatically once that is clearly
what they want, and offered in the strip before. Code: `dev.vibeboard.typing` (`CorrectionModel`, `CorrectionTracker`, `LearnedCorrections`).

**What counts as a correction.** Only the user's own: picking a strip word instead of the typed string (not a completion: hel -> hello is
none), or re-opening a committed word (Backspace or a tap) within 120 s, among the last 16 words of the same field, and picking, editing or
retyping it in place (same 24 characters in front). The new word must be a small edit of the typed string: the same letters with
apostrophes or hyphens changed, or at most 0 / 1 / 2 letter edits (insert, delete, replace, swap) for 2 / 3-4 / 5+ letters; a change of
capitals only is left to learned capitals. A correction the keyboard (HeliBoard or the decoder) made by itself never creates a pair.
A word's fate is counted when it ends (120 s, pushed out, field end): typed and left counts once against every pair of the typed string;
restoring the typed string over an automatic correction (Backspace revert, tapping the typed string after re-opening, or before Space)
counts three times against; an automatic correction kept counts for its pair.

**Thresholds.** Counts are kept apart for the first word of a sentence or message and for every other position, and fade with a 90-day
half-life. Automatic in a position with at least 2.5 uses of evidence there: at least 2.5 corrections (3, less half a correction of
fading) and corrected at least 3 times in 4 there. With less evidence in the position, the pooled counts decide (same thresholds) but
only if the user corrected it at least once in that position and the position's own share is at least one half. Offered (strip) from one
correction while corrected at least one time in four.

**With each acting system.** HeliBoard (default): a strong pair is a forced correction like a text replacement (only with
autocorrection on): middle of the strip, typed string next to it, Space commits it, Backspace or a tap undoes it. The decoder switch on:
the same, and the decoder notes `STOCK_EXPLICIT`; a weaker pair is given to `Decoder.decode(extra = word to prior)`, a candidate whose
language-model score gets the log-odds of the corrected share (clipped to 0.05..0.95, at most 2.94 nats), so the n-gram decides in context
whether it beats the literal by the usual margin. This changes the live rule: `RULE_VERSION` 3. The shadow decoder does not add the pair
(its would-be decisions are the rule without learned corrections).

**With the correction log** (`vb_correction_log`, debug, branch p2-corrlog): an entry whose word a learned correction replaced or
offered carries why `learned` and `learned: {state: automatic|offered, pos: start|mid, word}`; the viewer's row says "learned automatic
(start)". The log's "how the word ended" (Collector.endTuning) and this memory's tracker are two observers of the same hooks: the collector
runs only while taps are collected, the memory must also learn with collection off, so they are not merged into one; both treat a word
resumed twice unchanged as still open, and `VbLearnedCorrLogTest` checks that they agree (picked / re-opened and picked = a correction,
kept = against, restored = an undo).

**Why no language model on HeliBoard's path.** The decision is taken at Space, before the following word exists, and the following word is
what mostly separates a possessive from a contraction; the position buckets carry the part of the context that is known.

**Simulation** (`LearnedCorrectionsModelTest`, random intentions): someone who means the valid typed word one time in five gets about one
in six of those uses replaced wrongly (and undoes them), and about one in six of the wanted corrections made automatically, the rest
offered in the strip; one time in ten: about four in five of the wanted corrections automatic. A pair that is meant at sentence starts
(95%) but half and half elsewhere is automatic at sentence starts only.

## 25. Mixing the on-device model with touch and n-gram (`CascadeRule.decide`, rule version 4, branch p2-decoder6)

**Question.** The cascade (section 20 and after) lets the model overrule the decoder by its own operating point: model log probability + 1.3 x touch,
margin 3. That operating point was tuned only where the decoder is unsure. How should the model's score combine with the other evidence, and should the
model weigh in on every word? A natural guess is that raw model probabilities are too confident: the score should use p_model^beta with beta below 1.

**Family.** All scores are relative to the typed string, and the touch weight is fixed at 1 (taken at face value):

    score(w) = dTouch(w) + l x dLM(w) + beta x dModel(w),   replace the typed string by the best w if score(w) > K   (apostrophe-only forms: 1.25)

where dLM is the decoder's own language-model score (the n-gram, including the short-unknown bonus). In these units the decoder alone is
l = 1/1.6, beta = 0, K = 3.5/1.6 (2.0/1.6 for a typed string outside the lexicon). The model's own rule is l = 0, beta = 1/1.3, K = 3/1.3.
Variants: beta by how much context the model had, and separate margins for dictionary, unknown and unknown short (<= 3 letters) typed strings.

**Method.** A new eval system kind `dump` (`FeatureDump.kt`, :engine-eval) runs the decoder at the live operating point (rule version 2/3 margins).
For every token, the model (case mode b) scores the decoder's top 8 and the literal, and one line of numbers is written per token (no text).
The rule is fitted offline in two ways that agree: a conditional logit (softmax over the typed string and the candidates, with a free overall scale;
profile-likelihood interval for beta), and a grid that maximizes words right (center of the plateau). It is judged in held-out blocks and across corpora
(fit on own text, judge on casual, and back). Data: 7 + 7 shards x 2,500 words (34,269 tokens: 17,138 own text, 17,131 casual), phone lexicon 150k,
personal touch model, the asset n-gram, the on-device model through the host JNI library.

**Fitted weights.**

| | own text | casual | pooled |
|---|---|---|---|
| beta (logit), 95 % profile interval | 0.43 [0.40, 0.45] | 0.44 [0.45, 0.45] (grid step 0.05) | 0.44 [0.425, 0.45] |
| l (n-gram weight) | 0.24 | 0.18 | 0.20 |
| overall scale s (exponent of the touch likelihood) | 1.07 | 1.08 | 1.07 |
| margins dict / unknown / unknown short | -0.20 / 0.67 / 0.01 | -0.07 / 0.17 / -0.69 | -0.10 / 0.31 / -0.46 |
| negative log-likelihood at beta 0 / 0.5 / 0.75 / 1.0 | 845 / 476 / 539 / 644 | 1430 / 910 / 1019 / 1203 | |

* **beta is clearly below 1, and below the model rule's implied 0.77.** As an exponent in the posterior, the model gets about 0.46 and the n-gram 0.2 to 0.26
  (touch about 1.07). The n-gram keeps a small weight next to the model: l = 0 (model only) is worse in both corpora.
* **Context size: no dependence.** By the words before the token in the sentence (<= 5, 6-23, >= 24), beta is 0.40 / 0.45 / 0.41 (own text) and
  0.44 / 0.44 / 0.23 (casual; only 28 tokens in the last group). Likelihood-ratio test against one beta: p = 0.18 and 0.88. In the held-out blocks a
  context-dependent beta never beat a single one.
* **One margin is enough.** A single margin of 0 matches the three fitted margins in both corpora (below), so the rule has three numbers: 0.2, 0.45 and 0.

**Words wrong (%) of fixed rules on each corpus** (no fitting on the judged corpus, except where noted). [mix] is every word, [band] only where the
decoder is unsure (the cascade's band), with the model scoring the top 4 + literal as live.

| rule | own text | casual | false corrections (% of typed-correct), own / casual |
|---|---|---|---|
| decoder (rule v2) | 2.515 | 4.203 | 0.275 / 0.684 |
| decoder + cascade as shipped (model rule in the band) | 2.124 | 3.473 | 0.316 / 0.709 |
| **mixture 0.2 / 0.45 / margin 0, every word (top 4)** | **1.786** | **2.977** | 0.333 / 0.767 |
| mixture, only in the band | 2.077 | 3.345 | 0.333 / 0.750 |
| mixture with three fitted margins, every word | 1.768 | 2.977 | |
| mixture, margin 0.5 / -0.5, every word | 1.821 / 1.780 | 3.024 / 2.907 | |
| mixture, beta 0.35 / 0.6, every word | 1.966 / 1.931 | 3.106 / 2.954 | |
| the model's own rule (l 0, beta 0.77, K 2.31), every word | 2.071 | 3.316 | |
| held-out fit (4 blocks, logit) | 1.768 | 2.954 | |
| cross-corpus fit (logit on the other corpus) | 1.774 | 2.971 | |

Paired against the shipped cascade (replayed as on the phone), the every-word mixture is right where the cascade is wrong in 81 / 23 (own text) and 123 / 38 (casual) tokens.
That is -0.34 and -0.50 points of words wrong (SE about 0.06 to 0.08), about 15 % of the cascade's remaining errors. It costs a few false corrections.
**Most of the gain needs the model on every word.** In the band alone the mixture gains -0.05 and -0.13 points. Of the held-out gain over the cascade,
+18 / -9 and +38 / -13 tokens fall in the band, and +66 / -14 and +92 / -28 fall on words where the decoder is sure.

The "cascade as shipped" rows above are the cascade replayed as on the phone: top 4 + literal, at least 3 letters.

**End-to-end check: the Kotlin rule in the loop** (`casc ... mix=1`, LmExpMain sim, the same 7 + 7 shards x 2,500 words, so the tokens are identical). Paired
differences are against the eval's cascade, which has no 3-letter minimum and is therefore a little stronger than the phone-like replay above:

| system | own text wrong % | casual wrong % | false corrections % own / casual |
|---|---|---|---|
| decoder (rule v2, `dec`) | 2.515 | 4.203 | 0.288 / 0.674 |
| cascade as shipped (`ask=unsure`, model's own rule) | 2.054 | 3.275 | 0.296 / 0.665 |
| mixture in the band only (`ask=unsure mix=1`: what rule version 4 changes live today) | 1.961 (-0.09 +- 0.04) | 3.105 (-0.17 +- 0.04) | 0.345 / 0.754 |
| mixture on every word (`ask=always mix=1`) | 1.768 (-0.29 +- 0.06) | 2.971 (-0.30 +- 0.05) | 0.337 / 0.770 |

The decoder rows equal the offline replay exactly, and the every-word mixture is within 0.02 points of it. The remainder is the context, which
follows each system's own output. A second sample (other seeds, 7 + 7 x 1,500 words) gives -0.10 / -0.13 points for the band only and -0.13 / -0.20 for every
word, against the same cascade. The cost3 objective (wrong + 2 x false corrections) also improves: 2.47 -> 2.24 (own text) and 4.24 -> 4.09 (casual).

**What was built.** `CascadeRule.decide` is now the mixture (`MIX_NGRAM` 0.2, `MIX_MODEL` 0.45, `MIX_MARGIN` 0, `MIX_APOSTROPHE_MARGIN` 1.25,
`mixScore`). The model's own operating point stays as `decideModelOnly`. The live cascade (CascadeLive) and the shadow's cascade log
(`cascade.would`, Logs.cascadeLook) use it, so `LiveDecoder.RULE_VERSION` = 4. Live today it changes decisions only in the unsure band, because the model
is asked only there. Eval: `casc ... mix=1` (second decision by the mixture; with `ask=always` on every word) and the `dump` system kind.

**What the gain needs from the model path.** The model's whole-word scores for the decoder's top 4 + literal of every word with at least 3 letters,
ready when the word is committed: one scoring call per word instead of one per unsure word. Until that is fast enough, the rule applies wherever the
answer is there in time, and elsewhere the decoder's own decision stands. The shadow already scores (nearly) every word after the commit, so exports can
replay the every-word rule exactly.

**Limits.** Simulated typing is independent noise drawn from the same touch model the decoder uses, so the touch likelihood is calibrated here
(s about 1). On typing on a phone it need not be: if the touch is over-confident, the best weights of both language models relative to touch are larger. The margin of 0
gives the typed string no prior beyond the language models; real typists may keep unusual strings more or less often than the simulated 2.5 % out-of-lexicon words.
Judge both on exports, by rule version.

## 26. The model's answer in time: word memo, flat scoring, context prefetch (branch p2-llmfast)

**The problem.** On a phone one scoring call of the shadow (about 11 candidates) took 122 ms on average, and the cascade (section 16) waits at
most 40 ms at Space for its answer. Its request left 60 ms after the last key; on about a third of the unsure words the answer came too late.

**Where the time goes.** A call is: reading the text (from the connection's cache, ~0.01 ms), tokenizing it (~0.1 ms), making the model state
match it (sticky window and snapshots: about 2 new tokens per word, the rest reused), then decoding the candidates' token trie, one `llama_decode`
per token depth (2.7 for the cascade's five candidates, 3.1 for the shadow's eleven), every candidate's first token read for free from the
context's own next-token row. JNI, copying the state to branch sequences and the log-softmax of each row cost well under a millisecond each. A
decode costs a fixed amount plus an amount per token it carries: on a desktop core (4 threads on 4 cores, host test `rowcost`) 4.3 ms + 1.9 ms per
token; on the phone, assumed from the host benchmark (one-token decode
~30 ms), about 24-30 ms + 2.5-3 ms per token. So on the phone the number of decodes decides: the cascade's call was ~2.7 decodes ≈ 90 ms, plus one
more for the previous word when no next-word prediction had evaluated it, plus the 60 ms debounce, plus waiting behind a running request.

**What changed.**
- *Flat scoring* (`Strategy::Flat`): every candidate path that is not a token prefix of another gets a sequence of its own and all of its tokens in
  ONE decode, padded to the longest path (the hybrid memory splits a batch into equal-length runs per sequence; equal lengths keep it one
  computation). It trades padding and repeated prefixes (12 tokens instead of 7 for the cascade's five words) for the decodes of the depths.
- *Cost-chosen scoring* (`Strategy::Cost`, the new default, `vb_llm_strategy` = 4): every decode the model makes feeds a weighted least-squares
  fit of ms = fixed + per-token × tokens; each group of candidates is scored flat or batched, whichever the fit predicts to be faster. A phone
  (large fixed cost) gets flat, a desktop core mostly batched. The fit is reported with every scoring (timing `llm_cost_fixed`, `llm_cost_row`)
  and in the benchmark ("Decode cost"), which also times flat next to batched and sequential.
- *Word memo* (native): whole-word scores kept for the last 4 evaluated contexts, 256 words each. The key is the exact token sequence of the
  context (priming prefix included) and the word's own tokens, so a score is only reused after the very same tokens: any edit, cursor move,
  field change or window move that changes one token is a miss; the memo is cleared with the cache, on a priming change and on a strategy change.
  What it saves: the prediction after a space scores its ~24 likeliest next words, so a cascade candidate that is one of them costs nothing; the
  shadow scoring at the commit finds the cascade's words (literal and top hypotheses).
- *Context prefetch*: at the first letter of a word, while the cascade is in use and the model loaded, the text before the word is evaluated as the
  engine's lowest-priority job (`LlmEngine.prefetch`; a question never cancels it, it never delays a question). With next-word predictions on the
  prediction has usually done it already and the prefetch costs no decode.
- *No debounce* (`CascadeLive.DEBOUNCE_MS` 60 -> 0): keys come 100-300 ms apart, so the delay never saved a request (each key makes a new typed word
  and a new ticket anyway); it only moved the answer 60 ms towards the Space.

**What a caller can ask, and by when it gets an answer** (for the decision rule): `LlmGlue.submitCascade(context, words, done)` scores whole words
after the text; with the context evaluated (prediction or prefetch) it costs one decode on a phone (~55-65 ms for five words, less for words the
memo knows), started at the key that made the candidate set; the answer comes on the model's worker. `CascadeLive.evaluate` makes and queues that
request for every unsure word; with `CascadeLive.askEveryWord = true` also for words the decoder is sure of (since every-word asking they are decided like unsure ones, see below;
the scores can also be read with `CascadeLive.scoresFor(typed, strings)`, null until answered, never for another word or candidate set or
after a field change). `beforeCommit` waits at most the budget (40 ms) as before.

**Timing entries for the next export** (numbers only): `cascade_answer_before_end` (ms the answer was there before the Space) and
`cascade_answer_after_end` (ms after it; within the 40 ms wait or too late), `cascade_turnaround` (request queued -> answer), the existing
`cascade_ready/waited/timeout/unavailable` (share answered in time), `llm_word` per committed word (ms = model time since the previous word, n =
tokens through the model: its mean × 100 is the model time per 100 words), `llm_decodes` / `llm_cascade_decodes` / `predict_decodes` (n =
decodes per call), `llm_rows`, `llm_memo_hits`, `predict_memo_hits`, `llm_flat_groups`, `llm_prefetch`, `llm_cost_fixed` / `llm_cost_row`.

**Measured on a desktop core** (host test `flow`, 160 words of running text, 4 threads on 4 physical cores of an x86 server, the app's order of
calls per word: prediction after the space, the cascade's question at the end of the word (asked here for every word, five candidates: the
word, a typo of it, an inflection, two others), the shadow's scoring at the commit (eleven candidates); means):

| call | before: ms | decodes | tokens decoded | after (cost): ms | decodes | tokens decoded | memo hits |
|---|---|---|---|---|---|---|---|
| prediction (context + 24 words) | 72.6 | 1 | 24 | 72.5 | 1 | 24 | 0 |
| cascade question, predictions on | 30.2 | 2.66 | 7.0 | 27.6 | 1.69 | 8.6 | 0.81 of 5 |
| cascade question, predictions off | 38.4 (8.6 of it the context) | 2.66 | 7.0 + 2 context | 29.8 (context prefetched) | 1.90 | 9.2 | 0 |
| shadow scoring | 56.7 | 3.12 | 16.2 | 47.8 | 3.01 | 13.1 | 3.25 of 11.5 |

On this machine a decode costs 4.3 ms + 1.9 ms per token (`rowcost`: 1 token 6.0 ms, 8: 20.8, 16: 32.6, 32: 64.1, 48: 95.7; the same for a trie
level and a context chunk), so few decodes buy little and the cost strategy picks flat for about half of the cascade's groups only. With a
phone's cost pinned (`--cost 30,1.8` and `--cost 24,3`) it picks flat for 96 % of the cascade's groups and all of the shadow's: 1.00 decode
and 10.8 tokens for the cascade (25.4 for the shadow). Flat agrees with batched as well as batched agrees with naive scoring (host test `acc`,
60 contexts, 1,020 scorings; plausible candidates, lp > -10: Q8_0 max difference 0.0000 for both; Q4_K_M p50 0.084 / max 0.48 nats for both,
the batch-shape effect of K-quant files, llm/NOTICE).

**Projected for the phone** (decode ≈ 24-30 ms + 1.8-3 ms per token, assumed from the host benchmark): the cascade's call goes from about 2.7 decodes (≈ 85-92 ms; ≈ 120 ms when the previous word's tokens had to be evaluated
too) to one decode ≈ 50-57 ms, and it starts at the last key instead of 60 ms after it: the answer is due about 50-60 ms after the last key
instead of 145-190 ms, against a deadline of the next key interval (100-300 ms) + 40 ms. The shadow's scoring goes from ~123 ms to 76-100 ms.
Model time per word (predictions on, cascade on 6 % of words): ~230-260 ms before, ~180-235 ms after. `askEveryWord` would add about one
more call per word (~50-60 ms; a word typed with pauses can make several).

**On the emulator** (x86-64 AVD with 4 cores, model imported, decoder switch on, a simulated tap script replayed at ~8 taps/s, the
same text for main and this branch): the model is far too slow there to be in time in either build: the app's own cost fit says ~140 ms per
decode + ~48 ms per token with 2 threads (with the default 4 threads on 4 cores, seconds per decode: the AVD's own threads and ggml's spinning
threads starve each other), so no answer came within the 40 ms wait in either build (11 timeouts each, 250 words). What it does show: no
native or Java crash in 800 replayed words per build (three replays); the decoder-off text identical (16 of 16 replayed sentences); all new timing
entries are written; the branch asked the cascade 140 times instead of 25 (a request per key without the debounce; waiting requests that are
replaced cost nothing) and got 32 answers instead of 16; the cost strategy chose flat for 24 of 57 groups at that device's costs.

**Against the decision rule's need** (section 25: the model's scores for the top 4 hypotheses and the typed string, for every word of 3
or more letters, at the commit): `askEveryWord` asks exactly that set (`CascadeRule.candidateSet`) at every key from the third letter on. On
a phone the answer for the last key is due ~50-60 ms after it (one decode on a warm context), against a deadline of the next key interval +
40 ms; the work queued at the start of the word (prediction ~100-130 ms, previous word's shadow scoring ~75-100 ms) is done before a third
letter at phone pace. Projected share in time: nearly every word (main: ~60 %, 43 of ~70 unsure words); NOT measured: the emulator is too slow
and no phone run exists yet. The cost: about one decode per key from the third letter (~2.5 per word, ~140 ms of model time per word on a
phone, roughly +60 % over the ~200 ms that prediction and shadow scoring take now).


**Every-word asking (`vb_model_every_word`, default on, Text correction screen).** Suggest sets `CascadeLive.askEveryWord` before every decision. With
the decoder switch and the cascade on, every word of three or more letters is treated like an unsure one while a model is ready: the request leaves at
the key, the commit waits at most the budget, and an answer there in time decides by the mixture (section 25). With the decoder switch off,
`LiveDecoder.shadowAsk` decodes the composing word as the live path would (read-only touch state, no live-decision state touched) and
`CascadeLive.shadowEvaluate` makes the same request; nothing waits for it and its answer never refreshes the strip. Without a ready model nothing is asked
and a sure word stays NOT_NEEDED. The export (schema 17, docs/vibeboard-collect-schema.md) records per word whether the model was asked, whether its
answer was in time, the latencies and the mixture's decision from in-time scores only.
**Risks.** A memo hit returns the score of an earlier batch shape (K-quant files: ~0.08 nats typical, 0.5 max); a stale context is
impossible by construction (exact token key) and tested. Memory: the memo holds at most 4 x 256 small entries; flat decodes use at most 64
extra KV cells of the existing 512. The prefetch never cancels and is never ahead of a question. On a phone the model's threads compete with
typing for the cores during every decode; priority and thread count are unchanged (Language model screen presets).

## 27. Missing-space repair (`vb_repair_missing_spaces`, default on, branch p2-spacefix)

**What.** A tap meant for the space bar that lands on a letter (most often a bottom-row letter just above the bar) leaves two words glued
together: `hellobworld`. The keyboard's own corrector rarely splits such a token; the decoder's hidden-space hypotheses (section 5) do, but
the decoder only acts with its switch on. The repair is a feature of its own, for the case where the keyboard's own corrector acts (decoder
switch off): when the decoder's reading of the finished token is a two-word string whose score beats both the typed string and the
keyboard's own choice by `SpaceRepair.MARGIN` nats, the two words are committed instead, as an autocorrection.

**Rule.** `score = lm + 1.6 x touch` (the live decoder: same lexicon, n-gram, user words, touch model). Split if
`score(best two-word reading) - max(score(typed string), score(the keyboard's choice)) > MARGIN`. A keyboard choice the decoder did not rank is
stood in for by the decoder's best one-word reading. Never when the typed string is a word of the user's dictionaries, when an explicit
replacement stands (text replacement, automatic I, learned correction, whitelist or shortcut), for gestures, resumed words, a cursor inside
the word, digits, mostly-capital tokens, fewer than 3 taps, or outside fields whose taps are collected (so never in password, incognito,
no-learning, e-mail or address fields). The hidden-space prior stays 0: within the hypotheses the decoder ranks, a prior d moves every
two-word score by 1.6 d, i.e. it is the margin moved by -1.6 d; the margin is the one knob.

**Timing.** Nothing is computed on the typing path. After every input event (`InputLogic.vbKeyPrior`, main thread) the composing state gets
a new id and a job on its own thread (`vb-space-repair`) decodes the word (`LiveDecoder.decodeForRepair`, serialized with the live decoder)
and publishes the result for that id. The strip (`Suggest`, suggestion thread) and the commit (`InputLogic.commitCurrentAutoCorrection`)
only read it; a result for an older state (a letter added, a cursor move, a pick, a field change: `SpaceRepair.invalidate`) or none yet
means the keyboard's own decision stands (counted as `spacefix.not_ready`). With the repair on, the decoder's lexicon and n-gram are
loaded as for the decoder switch (`DecoderShadow.applyPref(repair = ...)`).

**What the user sees.** When the result is ready before the strip is computed (the usual case: the strip waits about 100 ms after a key),
the two words are the middle suggestion in bold, like any autocorrection; Space or a punctuation mark commits them (the punctuation follows the
second word), the correction flashes. Capitals follow the typed string (a capital first letter, or all capitals); the automatic I forms apply
to each word. Backspace right after the commit restores the typed string (HeliBoard's revert, used for this commit only; other
autocorrections keep Vibeboard's re-open-with-strip behavior). A restored string is committed, not composed, so the repair cannot fire on
it again; re-opening it makes it a resumed word, which the repair never touches. A restore counts against the split: the same typed string
is not split again in this session (memory only, at most 64 strings, nothing stored), and with "learn restored words" on the restored
string becomes a word of the user's dictionaries, which blocks it for good.

**Measured.** Counters (numbers-only export, no schema change): `spacefix.proposed` (the strip showed a split), `spacefix.split`
(committed), `spacefix.restored` (restored by the user), `spacefix.not_ready`, `spacefix.blocked`; timing stage `space_repair` (ms per
decode, n = taps). The debug correction log marks the entry with `"space_split": true` and `why` gains `space-split`; the viewer shows
"space-split" in the details line. With the repair on, the decoder event's `committed_is_final` and `equals_committed` describe the
committed two words: the judgment of "the keyboard's decision" then includes the repair's splits (`spacefix.split` counts them).

**Why this default.** Chosen in the simulation on public text (engine-eval system kind `spacefix`, on top of the plain corrector as the stand-in for
the keyboard's own; run key `slipspace` for the stress variant). The simulated typist misses the bar now and then, as a real one does. At
every margin tried (0 to 24 nats) and on both text sets the repair recovers most glued tokens and the net gain in words right is clearly
positive, so the feature is on by default. The false splits (a one-word token split in two) fall steadily as the margin grows, while the
recoveries hardly move up to about 10 nats and drop faster beyond; 10 keeps nearly all of the recoveries of a margin of 0 with far fewer
false splits. A hidden-space prior is the same as a margin shift (checked by decoding with the prior itself), so the prior stays 0. A slip
deep inside a bottom-row letter (far from the bar) is outside the decoder's gate (`spaceGateNats` 7) and is not repaired; widening the gate
would catch such slips only at many more false splits, so the gate is unchanged.

**Context-aware key targets.** With `vb_key_priors` on, a tap outside the 0.5 core of its letter's cell can go to the space bar when the
prior favors a space (a complete word so far) by at least twice the touch evidence for the letter, capped at 3 nats. A glued tap deep in
the letter's cell, or more than about 3 nats closer to the letter than to the bar, is beyond it; the repair works after the fact and does
not depend on where the tap landed. The key-target rule is unchanged.

**Not covered.** A space that was never tapped at all (`helloworld`): the hidden-space hypothesis replaces a tap, it does not insert one
(the keyboard's own corrector often splits those). The model's mixture (section 25) is not consulted: on the real events it agreed with every
split the rule made. With key targets also on, the word is decoded twice per key (once for the prior, once for the repair).
## 28. The commit waits only for an answer that can come; failures, cancellations and the block (branch p2-llmwait)

**The adaptive wait** (`AdaptiveWait`, used by `CascadeLive.beforeCommit`). In live mode a word whose model answer is not there at the commit used to wait
the whole budget (`vb_cascade_wait_ms`, 40 ms). Where the model is usually late that is 40 ms on nearly every word for nothing. Now every request of the
cascade (live and shadow) leaves an answer time: answered after T ms (request queued to answer, also when the answer came after the commit), or ended
without an answer after d ms (replaced by a newer request, failed: all that is known is T > d). The last 16 of each are kept for the process (a field change keeps
them: they describe the device; the two kinds are kept apart, so that the many short unanswered times of a slow device, where each key's request replaces the waiting one, cannot push the answer times out). At a commit whose answer is still out, with the request queued `age` ms ago and the budget `max`:
- hits = answers with age < T <= age + max; misses = answers with T > age + max and requests without an answer whose d > age + max (answers faster than
  `age`, and unanswered requests that ended inside the window, say nothing about this request);
- fewer than 4 requests seen: wait up to max (as before); fewer than 2 hits + misses: wait at most 10 ms (this request is slower than every recent one);
- hits below 20 % of hits + misses: no wait;
- else wait until the latest hit would have arrived plus 4 ms, at most max.
The wait ends when the answer arrives. Added commit latency per word: no wait 0 ms (the plan is a pass over 16 numbers, microseconds); otherwise at most
min(max, latest hit - age + 4 ms), 10 ms in the grace case; worst case max = 40 ms, as before, which only the first 4 requests after the keyboard starts and
a device whose recent answers are mostly within reach can cost. Expected per word = share of commits whose answer is still out x mean wait among them: on a
device where answers come seconds late (the emulator) it is 0 after the first 4 requests; on a fast device it is at most what it was, because each wait
stops at the time the recent answers came. The late answer is kept for the log (in_time, answer_ms as in schema 17; `in_time` still means "within the full
budget", so words that were skipped although the answer came within 40 ms are visible as `cascade_wait_skip_lost`). With the decoder switch off nothing
waits; the shadow records what the rule would do (`cascade_wait_shadow_skip` / `_wait`). Timing entries: schema 18 in docs/vibeboard-collect-schema.md.

**The five-minute block.** `LlmEngine` blocked the model for 5 minutes after 3 failed calls in a row. A canceled call is not supposed to count, and the
Kotlin side maps the native status CANCELED to a superseded request. But the native `sync_tokens` turned one kind of cancellation into ERROR: a cancel
during a context evaluation resets the cache (`reset_cache`), so the next call evaluates the priming prefix again (`build_prefix`); a cancel there made
`build_prefix` return false and `sync_tokens` return ERROR. On a slow device, where a newer prediction cancels the running one every word, three of these
in a row block the model. The host test `vb_llm_test MODEL cancel` shows it: a cancel during the priming prefix returned ERROR before the fix, CANCELED
after; with a second thread canceling every 2-100 ms, 59 of 400 context calls returned ERROR before the fix, 0 after. Changes: `sync_tokens` returns
CANCELED when the prefix evaluation was canceled; the block starts at 30 s and doubles with each further block that follows without a successful call
between (30 s, 1, 2, 4, then 5 min at most); every failed call is logged as `llm_fail_<reason>`, a block as `llm_blocked` (its length), a request refused
during a block as `llm_refused_blocked`; a prediction whose candidate gathering (app code) throws fails that request without counting as a model failure
(`llm_gather_error`). A slow answer never counted: the engine has no timeout (the glue's 30 s stall guard logs `llm_stalled` and does not block).

**Learned corrections in the export.** `learned_corrections_automatic` was the number of pairs automatic at export time; an undo takes a pair back below the
threshold, so it read 0 after automatic corrections that were undone. It now counts committed words replaced automatically by a pair (stats counter
`corrections.automatic`), with `learned_corrections_offered` and `learned_corrections_undone` beside it and the old number as
`learned_corrections_automatic_pairs` (schema 18).

## 29. Swipe typing in the app: word bubble switch, timings in private fields, the app path on real traces (branch p2-swipefix)

**Word bubble.** After a finished gesture HeliBoard draws its first word in a floating bubble for a moment (above the keyboard, or at the
finger with the "dynamic" variant), governed by its own "floating preview" switch. That switch sits on HeliBoard's gesture-typing screen,
which is hidden without the gesture library, so with Vibeboard's swipe typing the bubble was always shown and could not be turned off.
New switch `vb_swipe_preview_text` ("Show the swiped word in a bubble", Text correction, next to the swipe-typing switch), **off by
default**. With `vb_swipe_typing` on it alone decides `SettingsValues.mGestureFloatingPreviewTextEnabled` (both variants); when it was never
set, an explicitly stored value of HeliBoard's switch is taken over (only reachable with the gesture library), else off, so existing
installs read off without any write. Swipe typing off: HeliBoard's value as before. The trail is unchanged. While the finger moves nothing
else is drawn: the gesture updates carry no words, so neither the bubble nor the strip shows anything until lift-off.

**Timings in private fields.** `swipe_decode` and `swipe_failed` are recorded only where data is collected (`VbCollect.collecting()`, the
rule of the `suggest` stage), so a swipe in an incognito or no-learning field, with "Force incognito" or with collection off leaves no
count; password fields were never decoded. The swipe counters and the swipe-fit sums were already gated.

**The app path against the offline decoder.** 400 swipes of test users of How-We-Swipe (section 2 of engine-swipe.md), mapped in key
units onto a 1080 px keyboard and replayed on an emulator as touch streams with their recorded timing (points at most 16 ms apart), each
after its sentence context: the app's first word was right for 293 (73.2%), its three strip words for 329 (82.2%); the offline decoder
with the app's settings (beam 400) on exactly the replayed points: 293 (73.2%) top-1, and the two agree on 390 of the 400 items; on the
original traces 295 (73.8%), at beam 600 300 (75.0%) (77.6 is beam 600 on all 17,057 test swipes; beam 400 gives 76.9 there). The
remaining differences are the keyboard's own gesture handling, not the decoder: the stroke keeps a point only when it is more than 1/6 key
from the last one (offline with that thinning: 297), a start that creeps (about 1 key/s for 150-300 ms) gets the letter's long-press popup
or a late gesture start (3 of 400: an accented letter, two wrong words), and a trace that starts on Backspace is a delete swipe (2 of 400).
Finger-up to committed text: 71 ms median, 97 ms p90 (emulator; decode alone 12.6 ms mean). A swipe that starts on the space bar is the
cursor swipe (no word); a word swipe that runs on to the space bar is decoded with that tail (a wrong word). With the switch off, swipes
type what they typed before swipe typing existed (12 of 12 identical to a build without it).

## 30. Seeing the key targets: a debug overlay (`vb_show_key_targets`, default off, branch p2-keyviz)

What decides the key of a tap is invisible: the printed cells, the personal hit regions (section on `vb_personal_hit_regions`), the space bar's
edge (`vb_space_edge`) and, when switched on, the context-aware key targets (`vb_key_priors`). The switch "Show key targets (debug)" on the
Vibeboard data screen, directly under the key-targets switch, draws over the keys where each key's region is at this moment.

**What it draws.** Bold lines: the borders in effect now, i.e. where the key a new tap would get changes. Thin dashed lines: the borders of the
other rule: with the key targets off, where the context-aware borders would be for the current state; with them on, the static borders.
Tint: green where a key's region reaches beyond its printed cell, orange where a printed cell lost area to another key; a strip that moved from
key B to key A is green on A's side and orange on B's side (every such point is gained by one key and lost by another, so a single color could not
say both). Only borders that touch a letter, a digit or the space bar are drawn. One line of text says what is in effect and how far the regions
reach at most beyond their printed cells (px and key widths), overall and for the space bar.

**Exact by construction.** There is no second copy of the rule. `KeyDetector.vbDecideAt(keyboard, regions, snapshot, x, y)` runs the same three
steps as the first decision of a real touch (`detectHitKey`): the stock cell (`stockKeyAt`, the former body of `detectStockHitKey`), the personal
regions (`KeyHit.detect`) and the prior (`KeyPriors.decide`, which `PriorTouch` calls), with the same fallbacks and no counters. The overlay
evaluates it per pixel of the keyboard view (touch = view + the detector's correction):
- the printed cells and the static decision at every pixel (cheap; the static regions can have features of a single pixel where moved cells
  meet), cached per keyboard, regions and view size;
- with a prior: on a 4 px grid, and pixel by pixel in every 4 px block whose four corners differ or inside which the printed cell or the static
  decision changes. Elsewhere the rule's inputs are smooth, so a uniform block is uniform.
The snapshot used is the one a touch beginning now would use: the current state's (`KeyPriors.snapshotFor`, same state id and geometry), and only
if `KeyPriors.wanted()` (setting on, field collected), exactly as `PriorTouch.begin`. Test `KeyVizTest`: 12 random contexts (random priors over
1-4 letters and the space bar, random personal offsets with a moved space edge, with and without regions, key targets on and off, random detector
corrections) x 4000 random points: the drawn key is the key the real detector gives a new touch there, every time, the printed map is
`detectStockHitKey`, and the core of a printed letter never moves; one whole map is compared pixel by pixel (0 differences); with the key targets
off the drawn map is the static decision and the dashed map is what the detector gives with them on.

**With the key targets off.** The prior is computed for the overlay only (`KeyPriors.preview`, set by the overlay switch;
`KeyPriors.computeWanted()`), on the prior's own thread as usual; no timing is recorded for such a job, and no touch uses it (`PriorTouch.begin`
asks `wanted()`, the setting). In fields that are not collected (password, incognito, no-learning) nothing is computed, so only the static regions
are drawn.

**Cost and safety.** Switch off: one volatile read in the keyboard view's `onDraw` and in `KeyPriors.stateChanged`; nothing is computed, rendering
is unchanged. Switch on: after every input event (`KeyPriors.stateChanged`, `invalidate`, `forget`) and when the prior for the state is published,
the main thread posts one request (keyboard, regions, state id, the detector's correction); a single low-priority thread renders the newest request
only (it waits up to 150 ms for the prior of that state, then draws what a tap would get without it) into one bitmap; `onDraw` draws the last
finished picture of the keyboard shown and never waits. Nothing is stored or exported; logcat gets one debug line per picture (time, reach).
Decision rule, export schema: unchanged.

## 31. The core of a wide key: the space bar is protected across its whole width (branch p2-keycore)

The key-target overlay (section 30) showed a flaw in the core of the context-aware key targets (`PriorRule`): the core was the central half of a
printed cell's width and height for every key. For a letter that leaves a quarter of a cell next to each neighbor open to the prior. For the space
bar, five cells wide, it left the outer cell and a quarter at each end open: when a space was unlikely (a second space for the double-space
period, a space right after another, a space at a word start) the letters above took those ends down to the bar's bottom edge.

Rule now (`PriorRule.inCore`, used by `PriorRule.decide` and by the key-shadow zones): a key up to `WIDE_KEY` = 1.5 letter cells wide keeps the
central half of its width and height, exactly as before; a wider key (the space bar) is a core everywhere at least (1 - core) / 2 = a quarter of
its height below its top edge, across its whole width. The protected depth from the shared border is then the same on both sides of the
letter/space border (a quarter of a row height), and the bar's ends need no margin of their own: the keys beside it are function or punctuation
keys, which the prior never chooses. Function and punctuation keys were and are untouched: a tap whose printed cell or static key is not a
candidate (letters, digits, space) keeps the static key before anything is weighed.

Tests (`KeyCoreTest`, synthetic geometry and priors): 200,000 random taps on letter and digit cells with random static keys and random priors decide
exactly as the former rule; the space bar holds across its width at every depth from a quarter of its height down with the prior on any letter of the
row above, where the former rule gave some of those taps to the letters; in the top band the prior still acts; a second space at either end stays a
space; function and punctuation keys never move. `KeyVizTest` adds the real key detector and the overlay's map on the space bar and function keys.
The key-shadow counters' zone `core` follows the rule's core, so a space-bar tap below the top band now counts as `core` (it counted as `edge`
outside the central half of the bar before); counter names are unchanged. The decoder's and the cascade's rule are untouched (no rule version bump).

## 32. Right-context check of the previous word, in shadow (branch p2-prevshadow)

**Why.** Most words that neither the keyboard's own autocorrection nor the decoder gets right are real words typed for another real word
("form" for "from", "its" for "it's", "then" for "than"). Nothing can catch them when Space is pressed: the typed string is a valid word and the word
that decides has not been typed yet. Once the next word exists, the on-device model can compare the committed word with a few alternatives with both
sides of the context. This branch measures that, in shadow: nothing the user sees changes, and no decision of the decoder or the cascade changes
(`LiveDecoder.RULE_VERSION` is unchanged; the check has its own `PrevWordRule.VERSION`, 1).

**When.** Right after word N+1 is committed (InputLogic.commitChosenWord, after the collector saw the commit), `dev.vibeboard.shadow.PrevCheck` checks the
word committed just before it, N, if: the field is collected (not password, incognito, no-learning, e-mail or URL fields: the collector is not active
there), both words have word events, the model is on, loaded and warm for the field (the cascade's condition), N has the decoder's shadow candidates, and
N has at least two letters (letters and apostrophes only). The text before the cursor must end with exactly "N N+1" (one space): a word edited since or a
punctuation mark between them makes the check stale (status 3); a field change, a cursor move or incognito forget the previous word, and an answer still
on its way is then not attached. One check per word: a second one after N+2 would come too late, because N's word event closes at the commit of N+2
(the collector's two-word window), and with it the label.

**Alternatives** (`PrevWordRule.alternatives`, at most 5): the other side of a learned-correction pair that has N on one side (at most two), the decoder's
candidates for N that are lexicon words (at most three, in its order), then real-word neighbors from the phone lexicon (one letter deleted, inserted or
replaced, two neighboring letters swapped, an apostrophe added or removed), written with N's capitals. **Cost gate:** only alternatives whose touch prior
is at least -5 nats are kept (touch lead over N from the decoder; an apostrophe-only form 0; a neighbor the decoder did not list -6), plus learned pairs;
a word with none is not asked about (status 4). So in practice: learned pairs, the decoder's close runners-up and apostrophe forms. Without the gate every
word would be asked about with about 4.6 alternatives, which costs the model more than every-word asking (see the numbers below); the gate keeps about a
third of the words, with 1.4 alternatives.

**Request.** One model request per checked word, at the engine's lowest priority (`LlmEngine.scoreLow`): it runs only when no other request, prediction or
prefetch waits, never loads the model, and any other request or prefetch cancels it while it runs (it then counts as dropped). It is not asked at all
while the cascade has a request waiting or running (status 5). The strings, all scored after the text before N: N and each alternative alone, then each
followed by a space and N+1 ("its", "it's", "its going", "it's going"). The whole-word score of a two-word string is log P(a, then N+1 | left); the single
words give the left-context-only lead for the log.

**Rule** (`PrevWordRule.decide`): for each alternative a,
lead(a) = touch(a) - touch(N) + 0.45 x (log P(a N+1 | left) - log P(N N+1 | left)),
the mixture's model weight (section 25): the model's probabilities are over-trusted at face value. An alternative without a touch value pays 6 nats
(only learned pairs reach the rule that way). A revision would be proposed for the best alternative if its lead is above 3 nats.

**Simulation** (`:engine-eval` system `prev`, PrevSim.kt; public text, the simulated typist of section 25, the decoder with the bundled n-gram; 16 shards,
about 24,000 words, 19,069 checkable). 1% of the words are typed as a real-word neighbor instead (taps drawn for the neighbor, the intended word is
the target); natural real-word errors of the typist come on top (333 natural + 149 injected = 482, 2.5 per 100 checkable words). Precision = proposals
equal to the intended word among all proposals; recall = real-word errors fixed among all real-word errors. The same tokens without the gate
(`-Dvb.prev.gate=Infinity`) and with it:

| | words asked | alternatives | margin 2: precision / recall | margin 3 | margin 4 |
|---|---|---|---|---|---|
| no gate, unseen price 3 | 100% | 4.6 | 0.76 / 19% | 0.82 / 13% | 0.88 / 9% |
| no gate, unseen price 6 | 100% | 4.6 | 0.86 / 19% | 0.92 / 13% | 0.94 / 9% |
| no gate, left context only (price 3) | 100% | 4.6 | 0.63 / 9% | 0.67 / 3% | 0.79 / 2% |
| **gate (the rule), price 6** | **34%** | **1.4** | 0.78 / 14% | **0.84 / 9%** | 0.87 / 6% |
| gate, natural errors only (of 333) | | | 0.82 / 20% | 0.88 / 14% | 0.88 / 9% |

The next word is what makes this work: with the left context alone the same rule finds a third as many. The gate keeps the natural slips (the decoder's
runner-up is close in touch) and loses the injected "typed cleanly as another word" errors, whose intended word is far in touch (2 of 48 reachable);
an apostrophe form always passes. Raising the model weight to 0.6-0.7 trades precision for recall about evenly (not taken: one simulation, and 0.45
is the calibrated value). Host scripts: vb_prev_sim.sh, vb_prev_simsum.py, vb_prev_gate.py.

**Cost.** On the emulator (model 6-7x slower than the phone per row) an ungated check took 322 ms for 12 strings against 194 ms for a cascade request of 4
strings; at every word that would be about 1.5-1.8x the model time of every-word asking. Gated: about a third of the words with about 4.7 strings, about a
third of every-word asking (on the phone, where the fixed cost of a decode dominates, the ratio is lower). The export measures it: timing stage
`prev_check_model` per 100 words with the model on, next to `cascade_model` (analysis script section 11).

**Log** (export schema 19, `prev_check` of the decoder element; docs/vibeboard-collect-schema.md): status, alternatives, the best alternative's model lead
with the left context only and with N+1, its touch lead, its score by the rule, where it came from, whether a revision would be proposed, and, when the
event closes, what the user finally kept for N: the committed word, the best alternative, another alternative, or something else (the collector's
final-word logic: a word the user re-opened and changed within the two-word window is the label; a fix made later than that is not seen). The opt-in
correction log (`vb_correction_log`, text) gets the proposed alternative in the word's entry (`prev_check`, why "prev-check"). Timing stages:
`prev_check_call` (n = strings), `prev_check_model`, `prev_check_dropped`, `prev_check_late`, `prev_check_busy`, `prev_check_stale`, `prev_check_none`.

## 33. The user's words in the mixture (`CascadeRule.MIX_USER`, rule version 5, branch p2-mixstore)

**Question.** The personal store (section 19) and the user's dictionaries reach a decision through the decoder's language-model score. `PersonalLm` puts
the store's weight on top of the n-gram. The store's words outside the lexicon are candidates (user-word trie) and are raised to their stored frequency,
and so is a typed string the store or the dictionaries know. Where the decoder alone decides, that score weighs 1/1.6 = 0.625 of a touch nat. A known
typed string also keeps the margin of a dictionary word (3.5/1.6) instead of the smaller margin for unknown strings (2.0/1.6). The mixture (section 25,
rule version 4) weighs the whole language-model score 0.2, uses one margin (0) for every typed string, and adds 0.45 x the model, which knows nothing about
the user. Its weights were fitted without a store. So inside the mixture the store's part weighs about a third of what it weighed when its gain was
measured (section 19, no model), and the model can vote against the user's own words. Two changes were tested: (b) the user part of the score gets its
own weight; (c) the model abstains on user words (a user word's model score moves part of the way to the best model score of the set).

**What the decoder now reports.** `Hypothesis.lmBase` is the language-model score without anything learned from the user. It is the background
model's score (`PersonalLm.lastBase`, before the personal weight), plus the typed string's short-unknown bonus, before the user-word raise and before
the known typed string's protection. So `lmLogProb - lmBase` is what the user's own words add. `Hypothesis.userWord` marks a word of the user-word trie
and a typed string the caller knows. The decoder's own decisions do not change.

**Rule (version 5).** For each hypothesis of the cascade's set (top 4 and the typed string):

    score = touch + 0.2 x lmBase + MIX_USER x (lmLogProb - lmBase) + 0.45 x model,   MIX_USER = 0.5

The margin is unchanged (0; apostrophe-only forms 1.25). Without a user part, or with MIX_USER = 0.2, the score is version 4's exactly.

**Method.** `EvalMain mixstore` (:engine-eval) used 29 public writers: everyone with at least 15,000 words in one public IRC channel's 2012 logs, bots
excluded. For each writer the store learns 0, 1,000 or 10,000 words of their own history (the same learning as `EvalMain personal`). A simulated
typist (standard geometry, generic touch model, sd 0.30, nothing from any real user) types their next 3,000 words once. At each history size the live
decoder (the phone's operating point with the bundled n-gram) decodes every token. The on-device model (host library, case mode b) scores each set,
with the sentence's true previous words as context. One line of numbers per token and history size is written, with no text: 81,459 tokens per history
size. The Python replay of version 4 matches `CascadeRule.decide` on all 189,777 decided tokens. As on the phone, words of fewer than 3 letters are left
to the decoder, and the model's answer is taken as in time for every word. The weights were fitted on the odd-ranked writers (words wrong, summed over
the 1,000 and 10,000 histories, center of the minimum) and judged on the 14 even-ranked writers.

**Fit (development writers, words wrong relative to version 4, histories 1,000 + 10,000).** MIX_USER 0.3: -83, 0.4: -136, **0.5: -157**, 0.6: -126,
0.7: -80, 0.8: +8. Abstention alone (MIX_USER 0.2): gamma 0.5: -64, 1: -85. On top of MIX_USER 0.5 abstention never helped (best joint point: gamma 0).
So only (b) was built.

**Held-out writers** (14 writers, 39,345 tokens per history size). Each cell: words wrong % / false corrections as % of correctly typed tokens.

| rule | history 0 | 1,000 | 10,000 |
|---|---|---|---|
| decoder alone | 8.77 / 1.91 | 7.61 / 1.64 | 6.16 / 1.04 |
| (a) mixture, version 4 | 7.28 / 1.63 | 6.46 / 1.53 | 5.39 / 1.18 |
| (b) user term 0.5 (version 5) | 7.28 / 1.63 | **6.34** / 1.51 | **5.17** / 1.15 |
| (c) model abstains on user words (gamma 1) | 7.28 / 1.63 | 6.42 / 1.51 | 5.26 / 1.10 |

Against (a), (b) is -49 words at 1,000 (tokens only (b) right 70, only (a) right 21; per writer -3.5 +- 2.6, 2 SE) and -87 words at 10,000 (140 against
53; per writer -6.2 +- 4.3). (c) is -18 (27/9) and -49 (69/20). At history 0 nothing changes, by construction.
The store's own gain (words wrong at 10,000 minus at 0): decoder alone -2.61 points, version 4 -1.89, version 5 -2.12. So under the version 4
mixture the store kept about 73 % of its effect, not a third: it still chooses the candidates and protects known strings through the decoder's ranking.
On tokens whose typed string is a store word outside the lexicon (841 held-out tokens at 10,000), words wrong were 62 (decoder alone), 75 (version 4)
and 59 (version 5).

**Export (schema 20).** Exports before schema 20 cannot replay version 5: `ngram_lp` holds the user part, and no background score was logged. Each
decoder candidate now gains `user_lp` (lmLogProb - lmBase, rounded to 0.25) and `user_word`, so exports can judge versions 4 and 5 side by side. The
shadow's would-be decisions (`cascade.would`, `would_in_time`) call `CascadeRule.decide` on the logged numbers instead of repeating its formula.

**Not verified.** The simulated store learns every word of the history; the phone learns kept words only, from the second use. The context was the true
previous words, not the decisions made. The touch model was generic. A larger weight on the user part also makes a learned typo stronger; in the
simulation the writers' own typos were learned too, and words wrong (which count a typo kept as typed) still fell.
## 34. Only a key next to the touch (`KeyPriors.REACH`, branch p2-keynear)

After section 31 a tap in the space bar's top band at a word start could still give "a", two rows up. Mechanism: where every key's Gaussian has
faded, the touch model's densities are all close to its heavy tail and its uniform outlier floor, so they differ by less than the 3-nat cap and the
prior alone picks the key, wherever it is. With the generic spread (0.30 key) that region is outside the keys; with a narrow fitted spread (very
regular taps, e.g. an emulator tapping key centers) it covers most of the keyboard outside the cores.

Rule now: the prior may only choose a key whose cell lies within `reach` = 1 letter pitch of the touch point (Euclidean distance from the point to
the nearest point of the cell, `PriorRule.near`), or the printed or static key itself. The touch model's own choice (k0) and the prior's
normaliser (its most likely candidate) are still taken over all candidates, so a decision changes only where the former winner lay more than a
pitch from the touch. Neighborhood in practice: from a letter's non-core part, the letters across the nearer borders and corners (a key two over in
the same row is at least a pitch away); from the space bar's top band (a quarter of a row deep), the bottom-row letters above the touch and the one
beside it on the nearer side, never the row above them (more than a row height away). `PriorRuleParams.reach` defaults to infinity (the former
rule; the simulations' default); the app uses 1.

Tests (`KeyNearTest`, synthetic geometry, random taps over every candidate cell with random static keys and random priors, 251,440 taps per model):
with the generic spread 0.30 no decision changes (7,453 flips by the prior, all to keys within a pitch); with spread 0.15, 2,169 taps change (0.86 %
of taps, 31 % of the former flips); with 0.08, 29 % of taps (90 % of the former flips). Every changed decision had chosen a key more than a pitch
from the touch (a few of those, from touches at the far side of a cell, were its diagonal neighbors). The top band of the space bar never gives a
key outside the bottom row within a pitch; before, with the narrow spread, "a" took part of it.

The key-target view (section 30) now also redraws when the personal regions are rebuilt (`HitEngine` installs a new table off the main thread),
not only after the next key.
## 35. The model-time budget and the scorecard (branch p2-scorecard)

**Why.** On a phone the model spent most of its time on the log-only shadow scoring of every word, and the user took few of the next-word predictions. The current word's decision
request (the cascade, live or measured in shadow) waited behind a queued prediction and never overtook a running shadow scoring.

**One worker, five priorities** (`dev.vibeboard.llm.Purpose`, `LlmEngine`). Every model job has a purpose, served in this order: `DECISION` (the cascade's
request for the word being typed), `CONTEXT` (the prefetch of the text before that word), `PREDICT` (next-word predictions), `SHADOW` (log-only shadow
scoring), `LOW` (other log-only work: the right-context check of the previous word, `LlmEngine.scoreLow`; it runs only while the model is loaded and never
loads it). The newest waiting job of a purpose replaces an older one (answered "superseded"). A running job is aborted (at the next decode) when it is out of
date (a newer prediction or shadow request of its own purpose) or when a decision, a prediction or a shadow request arrives while a job of a lower priority
from PREDICT down runs (a LOW job also for a context prefetch): a prediction then ends as superseded (the user is typing, it is out of date), so does a LOW
job, and a SHADOW job is put back at the head of its queue and runs again later (timing `llm_preempted_<purpose>`). A running decision or context
evaluation is never aborted: its answer belongs to its own word state and fills
the word memo. The glue sends the cascade's request straight to the engine as DECISION (no longer through the shadow queue); a replaced one gets null scores,
and CascadeLive's tickets keep an answer to its exact word and candidate set, so nothing out of date is used.

**Sampled shadow scoring** (`LlmGlueCore.shadowWeight`). One committed word in N (`vb_shadow_sample_every`, default 4; 1 = every word) is scored, drawn by a
uniform random coin that sees nothing of the word, its timing or the queue. While the model's context is cold every word is scored, because the cascade may
only ask on a warm context and the shadow requests warm it at a field's start; the export carries the weight 1/p per scored event (`model_ctx` sample_weight:
N, or 1 when cold), so weighted counts are unbiased (Horvitz-Thompson). Expected saving: about three quarters of the shadow time, roughly 55-60% of all model
time on the phone with the mix of that build.

**Model time by purpose.** The engine adds each job's milliseconds and tokens to its purpose; once per committed word the glue writes `llm_word_<purpose>`
(ms since the previous word): mean x 100 = model ms per 100 words for that purpose, next to the old total `llm_word`.

**Model predictions only after a pause** (`vb_model_predict_pause`, OFF by default, Text correction screen). When on: after a space HeliBoard's (and the
personal) predictions appear at once as always; the model is asked only if nothing was touched, typed or changed for 350 ms after the strip appeared, and its
answer replaces the strip under the usual rule (within 250 ms of the request, no touch since, nothing typed). A touch or a key during the pause means no
model work for that strip (`pred.arrival` 7). Off, nothing changes.

**The scorecard** (`dev.vibeboard.collect.Scorecard`, `Arm`): per-arm counters `sc.<arm>.<metric>` (docs/vibeboard-collect-schema.md) for words and taps (the
denominators), corrections made and restored per corrector, hand fixes, wrong letters shown per labeled tap, backspaces by what they did, predictions shown
and taken, and the time from the committing key to the commit. The arm is the bit set of the switches in force when the field started, so a change of
settings starts a new arm and both can be compared in one export. Analysis: section 13 of the shadow analysis script (`--scorecard A [B]`: the table per arm,
and with a later export of the same phone the period between the two).

## 36. One to four words in one search (rule versions 6 and 7, branch p2-segment)

**What changed.** The decoder used to read a token as one word, plus a narrow extension: exactly one tap re-read as a space, scored by two separate
searches per candidate tap, with the missing-space repair (section 27) on top under its own 10-nat rule and its own Backspace undo. Now the beam over the
lexicon trie itself carries word boundaries, and a token is read as one to four words in one search (`DecoderParams.maxWords`, default 4).

**Hypothesis space.** A beam state is (trie node, edits used, record of the words completed before the current one). Where a state ends a word and
another word may follow (at least one tap before and after), a boundary returns to the root of the trie in one of two ways, each with its own prior:
* a *space tap on a letter*: the next tap is read as a tap aimed at the space bar that landed on a letter key. Its touch term is the space key's density
  at that tap (the touch model already has it), plus `hiddenSpacePrior` (0) and ln(1 - pOmitSpace); only taps whose space density is within
  `spaceGateNats` (7) of their best letter are tried, as before;
* an *omitted space*: no tap at all, at the price ln(`pOmitSpace`) = ln 0.001 per omitted space (x alpha 1.6: 11 nats).

The words of a multi-word reading are scored by the language model over the word sequence: the n-gram chain, each word given the real previous words
of the text and the words before it in the token (the personal store's weight and the background share `lmBase` are summed the same way). Score =
lm + alpha x touch (the touch term includes the boundary costs), exactly as for one word. One-word and multi-word readings are then ranked together and
the decision rule is the same for both: the best reading replaces the typed string if it beats it by the margin of the typed string's class (3.5 for a
known word, 2.0 for an unknown string, with the n-gram). No margin of its own: multi-word margins of 6 and 10 (`splitMargin`) were tried; they cut
false splits but cost more recovered words than they saved at every rate of omitted spaces tried, and tied at none. `Hypothesis.bounds` records one
character per boundary (`t` a space tap on a letter, `o` an omitted space); `DecodeResult.bestMulti` is the best multi-word reading.

**Bounded fan-out, one-word search unchanged.** Multi-word states compete for their own beam slots (`segBeam` 8) and never take a slot of a one-word
state, so the one-word part of the search is the same as without them: the same states, scores and pruning. The key prior reads only one-word states.
Per layer only the best `segCutsPerLayer` (2) word ends open a boundary; multi-word states more than `segPrune` (15) nats below the best one-word state
(touch + unigram) leave the beam; at most `segTopK` (4) readings are scored by the n-gram. Tokens of fewer than 3 taps are never split. Checked: on 600
random noisy tokens (unit test `SegmentTest`) and on about 540,000 simulated tokens of public text (engine-eval `seg ... check=1`), the one-word
hypotheses, their scores, the key prior and every one-word decision are identical to those of the decoder with `maxWords = 1`; and the previous build's
decoder (main's library) and this one with `legacy=1` (the earlier two-word extension, kept for comparisons) give byte-identical results on 20,938
simulated tokens.

**Priors and where they come from.** No public study gives a rate of omitted spaces per intended space on phones. Literature: 13% of non-word
misspellings are run-ons (Kukich 1992, not mobile); a patent background (US 11,347,352) cites an unnamed study with 37% of virtual-keyboard errors being
omitted spaces; with the 2.3% uncorrected character error rate of the 37,000-volunteer mobile study (Palin et al. 2019) that suggests about 1% per space,
plausibly 0.3 to 3%. The space taps that land on a letter are not a parameter: their rate is the space key's touch density (generic or personal). The
user expects to miss a space by a wrong letter far more often than by forgetting it, and the simulation agrees on where the risk is: nearly every false
split is an omission split (below). `pOmitSpace` = 0.001, a tenth of the public central estimate: it has fewer false splits than 0.003 / 0.01 and the
same words wrong where omissions are rare (0 to 0.3%), at the price of fewer recovered omissions where they are common.

**Cost per token** (decoder alone, engine-eval at the live operating point: n-gram asset, alpha 1.6, beam 32, spelling model; idle build VM): previous
decoder 0.58 ms, with the segmentation 0.78 ms; under a load of 28 processes 0.95 / 1.19 ms. `LiveSpeedTest` (150k words, beam 32, 4-8 touches, idle
VM): mean 0.545 ms on main, 0.760 ms with the segmentation (median 0.42 / 0.70, p99 2.06 / 2.10); its bound is 1 ms. Multi-word readings are scored for
5-8% of tokens. On the phone the decoder runs on its own threads (live decision, shadow, repair), never on the typing path.

**The on-device model.** The candidate set the cascade sends to the model (`CascadeRule.candidateSet`: the best 4 readings and the typed string) can
contain a multi-word string, which the model scores as a whole string ("see you later") like any other candidate: a token or two more than a word
(about 2-3 ms per token on the phone), and only when such a reading is among the best four. The mixture weighs its touch term (boundary costs
included), n-gram chain and model score like those of a word.

**Simulation** (public text; the simulated typist of section 9, which by itself gives a space tap on
a letter for about 2.8% of tokens; omitted spaces injected at 0 / 0.3 / 1 / 3% of intended spaces; 7 + 7 shards x 5,000 words per rate, about 67,000
tokens each, identical taps for every system). "HeliBoard acting": a plain edit-distance corrector stands in for the keyboard's own; "old" is the previous
rule (repair margin 10 over the typed string and the keyboard's choice; the decoder with the two-word extension), "new" this rule (`pOmitSpace` 0.001).
Differences are paired per token, with 95% intervals.

| omitted spaces | words wrong per 1,000 words, HeliBoard acting: old -> new (difference [95% CI]) | same, decoder acting | false splits per 1,000 one-word tokens (HeliBoard acting): old -> new, of which omission splits |
|---|---|---|---|
| 0 | 132.5 -> 128.3 (-4.2 [-5.0, -3.3]) | 37.1 -> 33.9 (-3.2 [-4.0, -2.4]) | 0.65 -> 1.82, 1.79 |
| 0.3% | 138.1 -> 130.4 (-7.7 [-8.7, -6.7]) | 41.6 -> 35.1 (-6.6 [-7.5, -5.6]) | 0.67 -> 2.10, 2.07 |
| 1% | 148.4 -> 131.5 (-16.9 [-18.4, -15.5]) | 54.1 -> 38.0 (-16.1 [-17.5, -14.6]) | 0.59 -> 2.01, 1.99 |
| 3% | 179.7 -> 137.9 (-41.8 [-44.0, -39.6]) | 90.2 -> 48.8 (-41.4 [-43.6, -39.2]) | 0.77 -> 2.05, 1.94 |

False splits by boundary kind: splits at a space tap on a letter fall from 0.6-0.8 (old) to 0.02-0.11 per 1,000 one-word tokens; omission splits add
1.8-2.1. With `pOmitSpace` 0.01 they would be 2.9-3.1 (and 1.3-1.4 at 0.0003). Recovery at 1% omitted spaces: space tap on a letter, 2 words 92% (old
90%), 3 words 77% (41/53; old 0), 4 words 2/2; omitted spaces, 2 words 74% (446/606; old 0%; 85% with 0.01), 3 words 1/4; both kinds in one token,
3 words 58% (22/38), 4 words 3/3. At 3%: omitted, 2 words 71%, 3 words 22% (10/46); 3 words by taps 91% (49/54).

**False splits on things meant as one token.** A look-alike run (one string meant as one token in every sentence, 6,744 in all, from synthetic lists:
compounds that are words such as everyday, into, cannot, maybe; names; usernames; hashtags without their sign; web and e-mail fragments; code-like
identifiers; chat run-ons): 121 per 1000 split (old rule 4), 811 of the 814 splits omission splits. Compounds that are words are never split (0 of 94
per 1000), names 29, chat run-ons 31, web fragments 77, code identifiers 293, hashtags 451, usernames 366 (0.01 would give 35 / 39 / 97 / 462 / 535 / 513).
Glued real words in a username or tag cannot be told from omitted spaces by the taps; the old decoder already changed 42% of the usernames and 35% of
the identifiers to something else. In the app, a word typed directly after "@" (a handle such as @name or @first_last, or the part after the @ of an
address) is never corrected, split or capitalized (`dev.vibeboard.typing.Handles`: an "@" after the last whitespace before the word; the composing word
carries the flag, `WordComposer.isVbHandle`, set when it starts or is resumed); "@" is neither a word separator nor followed by an automatic space. A
hashtag is not protected: "#" commits and the word after it is an ordinary word (stock HeliBoard already split "#throwbackthursday" into two words before
this branch). A bare run-on in a plain field ("johnsmith") is judged like any other token; one restore protects it.

**Typing on a phone.** The exports have no taps, only the decoder's logged rows, so readings with an omitted space or with three or four words cannot be generated from them. The decoder element of the export gains `segment` (schema 22) with the boundary kinds, and counters count splits and restores by kind, so that later exports can confirm or correct the omission prior. No numbers from typing on a phone are recorded in this repository.

**How it acts and how it is undone.** With the keyboard's own corrector acting (the decoder switch off), `vb_repair_missing_spaces` commits the decoder's
decision whenever it is a multi-word reading, exactly like an autocorrection: the same strip position, the same flash, the same commit path, so the
learned corrections and the word memory see it like any other. The special Backspace undo of section 27 is removed: Backspace deletes, and the typed
string is restored through the strip. Backspace over the space after a split (or a tap at the end of its last word) resumes the last word from the word
memory and shows it with the typed string to its left; tapping the typed string widens the composing region over the whole split and replaces it
(`WordMemory.resumeSplit`, `splitPrefixLength`; the strip shows size - 1 items, so the split itself is the third, unshown item). A restore protects the
string: not split again in the session, and with "learn restored words" on it becomes a user word, which the decoder never splits. A multi-word reading
that the rule does not take but that is among the decoder's best three readings is offered in the strip. With the decoder acting, multi-word readings are
part of its decision and its strip. Nothing in password, incognito, no-learning, e-mail or address fields. The debug correction log marks splits with
their word count and boundary kinds. Counters: `spacefix.split.{tap,omit,mixed}` (the repair), `spacefix.decoder_split.*` (the decoder acting),
`spacefix.restored.*` (either), with `spacefix.offered`, `spacefix.split_3plus`, `spacefix.split_omitted`.

**Not verified.** The rate of omitted spaces of real phone typing (public numbers are indirect); the share
of glued look-alikes in typing on a phone; the decoder's cost on the phone with the segmentation (the timing log's `decoder_shadow`, `decoder_live` and
`space_repair` stages will show it).

## 37. Review my corrections: the correction log teaches (branch p2-review)

**The row.** The viewer of the correction log (`vb_correction_log`, debug, off by default) used to print `typed → keyboard / decoder / decoder + model →
kept (how)` and `acted: heliboard (X) · after: …`, which needed a legend and read wrongly ("after" were the words before). Each row now explains itself:
line 1 `… previous words [typed]  →  final word` (the final word taught on this screen if there is one, marked "(taught)"); line 2 three labeled chips
`HeliBoard: …`, `Decoder: …`, `Decoder + model: …`, each what that corrector would have put in the text ("no change" when it would leave the typed string,
"as HeliBoard" / "as Decoder" where it defers), with ✓ (green) when that is the final word and ✗ (red) when not; line 3 in words what acted and what the
user did ("HeliBoard changed it to typing · you picked typing in the strip · 2026-11-23 16:59 UTC"); line 4 what was taught. A header over the current
filter: entries shown, with a known final word, taught; how often each corrector gave the final word, and how often each was the only one right
(`CorrReview.summary`). Plain Compose (FlowRow for the chips, so a narrow phone wraps them).

**Teaching** (tap a row; `CorrTeach`, all on the log's background thread, each undoable from the entry; the list on the Text correction screen shows
taught pairs, blocked pairs and protected strings, each with Forget):
(a) "This correction was wrong: never change X to Y" (only where a correction acted): blocks X -> Y.
(b) "It should have been …": one-tap candidates (the final word, what was committed, each corrector's output, the decoder's candidates, a learned
pair's word; the typed string left out) or a typed word: creates or strengthens the learned pair X -> W in the entry's position bucket so that it is
automatic at once (`CorrectionModel.teach`: corrections there at least `TAUGHT_CORRECTIONS` = 4, which fades to the threshold 2.5 in about 60 days without
use, and at least three times the count against it); the entry's final word becomes W, the label nothing else can give for a typo sent unnoticed.
(c) "Keep X as typed": X is protected (no corrector changes it); on confirmation also a kept and known personal word, as after a restore.
(d) "The final text was right": confirms the logged final word as the label.
The newest instruction wins: teaching a pair unblocks it and unprotects X; an undo takes back exactly what its action added (`CorrectionModel.untaught`
subtracts the corrections it added; the pair goes if nothing is left).

**The block list reaches every corrector** through one question, `LearnedCorrections.blocks(typed, out, who)` (a hash lookup, any thread, counter
`review.blocked_<who>`): HeliBoard's own autocorrection (Suggest: `hasAutoCorrection` is false when its first suggestion is blocked; the same place where
learned corrections hook in), the forced corrections (automatic I, text replacements), the decoder (`LiveDecoder.decide`: a blocked output becomes the
typed string, so the strip keeps the typed string in the middle), the missing-space repair (`SpaceRepair.inSuggest` and `atCommit`: no split) and the
learned pairs (`CorrectionModel.decision` skips a blocked pair and `observe` does not learn it again). A protected string blocks every output. Equal
strings (capitals only) are never blocked, so learned capitals are unaffected. The block applies in every field: it stores nothing and only ever leaves
the typed string. It is not a change of the decoder's decision rule (`RULE_VERSION` unchanged): with an empty list everything is as before, and the shadow
decoder's would-be decisions in the export still show what the rule alone would do.

**For the analysis.** The log entry (format 2) gains `ref` (shared with the word event of the numbers-only export, schema 23), `pos`, the decoder's
candidates up to five with their index `i`, and `lit` (the typed string's index among them). On each action the phone compares the taught final word with
the entry's strings and writes the corrected outcome `[label, final_is_typed, committed_is_final, final_index, blocked]` into the event (`taught`), so the
judgment of the correctors can use labels that only the user can give; scripts/ analysis: `taught` rows replace the event's final-word fields.
The log's file export writes each entry with a `taught` object. Storage and privacy: docs/vibeboard-collect-schema.md, "Review my corrections".

**Tests.** `CorrectionModelTaughtTest` (block, protect, teach and its exact undo, storage and older readers), `CorrReviewTest` (marks, summary, corrected
outcome, file export), `VbReviewTest` (each action and its undo through InputLogic, the block respected by HeliBoard, the decoder, the missing-space repair
and the learned pairs, nothing taught from private fields, the numbers export and the backup copy).

## 38. Model-mixed key targets, in shadow (`vb_key_priors_model`, branch p2-keymodel)

The key prior of section 20 takes P(next key) from the n-gram table. The on-device model knows more about the next word, most of all at its first
letters, where the trigram knows least. This section adds the model's next-token distribution to that prior without any model work per key.

**Source.** The next-word prediction after a space (`LlmEngine.predict`, asked by `VbPredict`) evaluates the text before the next word and reads its
best word-start tokens (`topTokens`, 50 for the strip). When key targets are computed (the setting or the key-target view) in a collected field,
`ModelKeyPriors.requested` asks that same job to read its distribution further: the best 1,024 word-start tokens and their texts
(`LlmEngine.boundaryTap`, `NativeLlm.tokenPieces`; one partial sort over the vocabulary, no extra decode). The job hands them to
`ModelKeyPriors.boundary` on the model worker, which builds the letter table (`ModelLetterTable`, a trie of the lower-cased token texts without their
leading space, cut at the first character that is not a-z or 0-9; tokens of the same text add up). The table belongs to the word slot
(`KeyPriors.slot`) that was current when the prediction was asked for; the slot changes whenever the word being typed may follow other text (previous
words changed, the word emptied after letters, unknown state, pick, cursor move, field change, erase). An answer for another text or a slot that has
moved on is dropped (`key_model_stale`). No prediction for a word (model predictions off or paused and skipped, model not loaded, a field start
without text, the request replaced or canceled): no table, and the n-gram's prior stands for that word. A table that arrives while the word is
being typed is used from then on (`KeyPriors.modelArrived` recomputes the current state).

**Letter prior.** At the typed prefix p, the table gives: for each letter or digit c the probability of the tokens that extend p by c; E, the
probability of the tokens equal to p; S, that of tokens that are shorter prefixes of p. P_model(c) = (ext(c) + E fill(c) + S P_ngram(c)) / (sum ext + E + S),
where fill spreads E over the keys that no extending token covers (the space, punctuation, rare letters) in the n-gram's proportions: a token
equal to the prefix ends there or continues in a way no single listed token spells. Tokens shorter than the prefix (the word is longer than one
token) contribute the n-gram's own prior: beyond the first token the model has nothing more to say without another decode, so the mixed prior
degrades to the n-gram's as the word grows longer than its first token. Nothing consistent with p (a slip, a rare word): no model prior, the
n-gram's stands unchanged (the same object, so the decision is the n-gram rule's exactly). The typed prefix is the literal of the taps (not the
decoder's hypotheses).

**Mix.** log P = 0.25 ln P_ngram + 0.75 ln((1 - 0.05) P_model + 0.05 P_ngram), normalized over the keys (`ModelKeyPrior.mix`,
`ModelKeyPriors.MIX`), then the unchanged rule of section 20 with its gamma 0.5, 3-nat cap, protected core (section 31) and one-pitch reach
(section 34). The decision function is the same; it gets a different prior. Off (`vb_key_priors_model`, default off): the touches use the n-gram's
prior and the mixed one is only kept in the snapshot (`KeyPriors.Snapshot.model`) for the shadow and the view.

**Cost.** Per word (model worker, inside the prediction job): the longer top list (one partial sort) and the table build; on the VM 2.5 ms for the
top 4,096 with texts and 0.35 ms for a 1,024-token table (`key_model_build` on the phone). Per key state (the key prior's own thread, never the key
path): one walk of the prefix and of one node's children plus the mix over 41 keys; on the VM p50 3 us, p95 14 us (`key_prior_model`).

**Shadow.** With key targets on and a model loaded, every touch remembers the snapshot its first decision used (`Tap.priorSnap`, memory only). When a
word is final, `KeyTargetShadow` counts, on the decoder thread, `keyshadow.mix.TIER.ZONE.WHAT` (a = the key assigned, b = the model-mixed rule's key
for the taps whose snapshot had a model prior; `mixon` when the switch is on, b = the n-gram rule's key), `keyshadow.mix.check_differ` (taps where the
table had nothing for the letters and b still differs: 0 by construction), and per word `keymodel.words`, `keymodel.words_all|words_some|words_none`,
`keymodel.first_model`, `keymodel.taps`, `keymodel.taps_model`. Timing `key_shadow_model`. No schema change (new counter and stage names only).

**View.** With the key-target view on, the debug switch `vb_show_key_targets_model` draws as its dashed "other rule" the one of the n-gram and the
model-mixed priors that is not in effect (`Snapshot.modelOther`), through the same `KeyDetector.vbDecideAt` as every pixel.

**Comma and period in the shadow rule** (not live). The model-mixed shadow rule also lets the comma and period keys move and expand: they join the
candidates (where the layout has them and the touch model scores them), with the same gamma, cap, one-pitch reach and their own protected core (the
central half of their cells, as letters); the space bar's core is unchanged. Their prior is the word end's probability times the fixed shares of
`KeyPriorParams` (period 0.06, comma 0.04 of a word end): the n-gram table has no punctuation, and the boundary decode predicts the next word, not
what follows the current one, so neither knows more about a comma than "the word may end here". Labeled taps where the comma or period key is the
printed key, either rule's key or the target are counted in zone `punct` (`keyshadow.mix.TIER.punct.WHAT`). The labels come from words, so a
comma or period the user meant is never a label: the zone shows letters the punctuation keys would take (harm), not punctuation they would gain.

**View: Shift and other redraws.** A picture now stays on screen until a new one is ready, also on another keyboard object with the same keys
(Shift, a reload: `KeyViz.fingerprint` = geometry signature plus every key's case-folded code and hit box). A request whose regions are certainly
the same as the last picture's (same keys, the same personal regions table and space mode, a prior with the same numbers and touch model, the same
switches) reuses the picture instead of rendering it again. While the prior of a new state is not yet there (Shift and any event that leaves the word as it was get a new state), the last picture with a prior stays on screen until it is published, at most 1.5 s, after which the picture is drawn without it.

**Simulation** (`EvalMain keyprior` with `mix=A,B [floor=F] [k=K]` systems; the model LFM2.5-350M Q4_K_M on the host library, asked once per word of a
sentence after the first with the intended words before it as text, so a sentence's first word has no model prior, as at a field start). Simulated
typist fitted to a touch model; base = static regions with the approximate space edge; the n-gram rule = gamma 0.5 cap 3 core 0.5 reach 1. Chosen on
the development split (24 shards x 1,500 words): the mix 0.25/0.75 with floor 0.05 and 1,024 tokens: the most wrong letters removed among the mixes
that do not add bad flips against the n-gram rule (sharper mixes, exponents summing to 1.5-2, removed up to 0.1 per 1,000 more but added 0.1-0.25
bad flips per 1,000); 256 tokens were slightly worse, 4,096 no better.

Held out (no numbers here came from anyone's typing; the simulated typist's touch model is the only fitted input), paired differences with their
standard error over shards:

| per 1,000 taps unless marked | no prior | n-gram rule | model-mixed | model alone (mix 0/1) |
|---|---|---|---|---|
| test split, 30 x 2,500 words: wrong letters (in lexicon) | 32.96 | 19.82 | 18.54 (-1.28 +- 0.08) | 18.62 (-1.19 +- 0.09) |
| correct taps flipped wrong | 0 | 0.48 | 0.45 (-0.02 +- 0.04) | 0.52 (+0.05 +- 0.05) |
| wrong at a word's first letter | 31.07 | 25.06 | 23.07 (-1.99 +- 0.21) | 23.13 (-1.92 +- 0.23) |
| spaces lost per 1,000 spaces | 3.16 | 2.36 | 2.31 (-0.04 +- 0.02) | 2.33 (-0.03 +- 0.03) |
| words with a wrong letter (%, need a correction) | 17.64 | 12.25 | 11.68 (-0.58 +- 0.03) | 11.70 (-0.55 +- 0.04) |
| words wrong after the decoder (%) | 3.04 | 2.96 | 2.90 (-0.07 +- 0.01) | 2.89 (-0.08 +- 0.01) |
| casual text, 24 x 2,000 words: wrong letters | 33.67 | 21.57 | 20.18 (-1.39 +- 0.10) | 20.30 (-1.27 +- 0.14) |
| casual: wrong at a word's first letter | 31.97 | 27.18 | 25.58 (-1.60 +- 0.28) | 25.71 (-1.47 +- 0.29) |
| casual: words with a wrong letter (%) | 19.03 | 14.69 | 14.15 (-0.54 +- 0.04) | 14.19 (-0.50 +- 0.06) |

The model adds about a tenth to what the n-gram rule removes (1.3-1.4 of 14), most at word starts (2 of 6 there); the space bar's region at word
ends barely changes (the n-gram already knows most word ends; the model's word-end evidence is weak by construction: a token equal to the prefix may
continue). The proposal's estimate of 2-5 per 1,000 on typing on a phone assumed a larger share of context-dependent slips; typing on a phone differs from the
simulated typist (and the model's context in the simulation is the intended text, a little optimistic). The shadow counters decide.

## 39. Enter key width (setting `vb_enter_width`, branch p2-enterwidth)

The bottom row of the Vibeboard layout is 123 (0.15 of the row), comma (0.1), space (the rest), period (0.15), Enter. Enter was 0.15 and the period key
0.1 until the bottom row was changed to a wider period and a narrower Enter (0.1); the space bar stayed at 0.5 in both. Setting "Enter key width"
(Settings, Preferences, "Vibeboard layout") is a slider from 0 (narrow, Enter 10% of the row) to 100 (wide, 15%) in steps of 10; the default 50 is halfway
(12.5%). Installs that never stored a value get the default; nothing was stored before the setting existed, so nobody had chosen the narrow width.
The width is applied to the "action" key of the swiftkey functional layout in `KeyboardParser.getFunctionalKeysBySide` (`VbLayout.applyEnterWidth`); the
space bar has a variable width, so it takes the difference when the row is fitted: the period key keeps 0.15 and moves left. The row fills the width at
every setting on the letters page, both symbols pages, the e-mail and URL variants and with the emoji key (tests `EnterWidthLayoutTest`).

Everything else follows the geometry. Each setting is its own geometry signature and so its own stored profile, but the personal hit regions pool stored
profiles key by key: letters, digits, 123 and comma did not move, so their taps and offsets carry over unchanged; the period key and Enter moved or changed
size, so their old taps are not used (their offsets are zero by design); the space bar only changes its width, and its taps feed the boundary to the letters
above, so `OffsetBuilder` matches the bar by row (center y and height) alone. Enter and the period key are not letters or digits: they are not in the hit
table and no offset can shrink them, and they are not candidates of the key-target rule (letters, digits, space), whose space core is the whole bar width
below its top band at every setting (`EnterWidthProfileTest`, `EnterWidthTouchTest`: real touches across the border at every setting, with learned and random
offsets, give the period key left of the printed border and Enter right of it). The slider clears the keyboard cache before reloading, because the cache is keyed by layout, not by settings.


Symbols (same branch): the first symbols page gets the backslash beside the slash (the plus sign, which stays on the period and `h` long-press menus, moved to the second page where the backslash was); the `m` key (hint "/") gets the backslash as its second long-press entry. Before this a word right after a backslash was corrected like any other (`\iff` became `\off`, `\mapsto` became `\maps to`; `\alpha \frac \sqrt \cdot \nabla \varphi \xi \ell \tilde \hat` stayed): `Handles.follows` now also holds for a word that starts directly after a backslash, so it is not replaced, split or given learned capitals, like a handle after "@".

## 40. One next-character rule for the automatic space (`NextChar`, branch p2-pickspace)

The automatic (weak) space after a tapped suggestion, after a swiped word and right after `. , ; : ! ?` looks at the character after
the cursor. The pick path had a test of its own, `Character.isWhitespace`, which is also true for a line break: a pick right before a
line break got no space at all (space state NONE, so not even the phantom space). The mark path (since 0.2.45) and the swipe path
stopped only at a space or tab. Some apps keep characters after the end of the message (line breaks, placeholders), so in those apps
every pick lost its space.

One rule now serves all three (`dev.vibeboard.typing.NextChar`, called by `InputLogic.vbInsertAutoSpace`):

| next character | class | automatic space |
|---|---|---|
| space, tab, other horizontal spaces (no-break, thin, ideographic) | `space` | no |
| `. , ; : ! ? ) ] } " '` ellipsis, closing quotes and other closing punctuation | `mark` | no |
| letter, digit, combining mark (the cursor is inside a word) | `word` | no |
| nothing (end of the text) | `end` | yes |
| the read failed | `read-failed` | yes |
| `\n`, `\r`, U+2028, U+2029, U+0085, VT, FF | `line-break` | yes |
| format and control characters, U+FFFC (object), U+FFFD | `invisible` | yes |
| anything else: opening brackets, symbols, emoji | `other` | yes |

Blocked after a pick by a space or a mark: the phantom space, so a word typed right there still gets its space with its first letter
(as before the real space existed; until now the state was NONE and that word was glued to the pick); by a letter: NONE. Blocked after
a swipe: the phantom space, as before.
Whether the space went in is now the answer of `insertAutomaticSpaceIfOptionsAndTextAllow` (URL and email fields, settings), no
longer a comparison of the expected cursor before and after: while the cursor position is unknown after a failed read (0.2.50 on) both
are -1, so the comparison said "no space" although one had been committed, and the pick path then set the phantom space as well, which
put a second space before the next word.

Other changes in behavior: a pick or a mark right before a closing mark no longer puts a space in front of it (`(we.)`, not
`(we. )`); none is added before a no-break space or a letter. A space typed right after the automatic space stays a real second space
(unchanged decision: a typed space is never absorbed).

Editor trace: one line per decision, `cb=pick-space|swipe-space|mark-space args=[added:CLASS]`, `[skipped:CLASS]` (the next character)
or `[skipped:not-allowed:CLASS]` (the field or the settings take no automatic space). CLASS carries the code point only for spaces,
line breaks and invisible characters (`line-break:u+000a`, `invisible:u+200b`, `space:u+0020`), never for letters, digits or marks.

## 41. Short words: one-tap tokens, the model from two letters, extra margins (rule version 8, branch p2-shortwords)

**Before.** Three rules kept the decoder away from the shortest words: a token of one tap was not decoded at all (`LiveDecoder.MIN_TAPS` 2: the keyboard's own
decision stood, so a lone "j" meant as "I" stayed "j"), the model was asked only about words of three letters or more (`CascadeLive.MIN_LETTERS` 3), and a typed
string outside the lexicon and the user's words of up to three letters gets +2.5 nats (`SHORT_UNKNOWN_BONUS`, section 14). Words of one and two letters are about
a fifth of what is typed (public text: about 5 % one letter, 16 % two letters).

**Evaluation.** `EvalMain` (via `LmExpMain sim`) system kind `sdump` (`ShortDump.kt`): the decoder at the live operating point (alpha 1.6, margins 3.5 / 2.0 /
apostrophe 2.0, bonus 2.5 up to 3 letters) decodes every token, one-tap tokens included, and the model scores its top 4 and the literal of every token; one line per
token with the typed and intended lengths, the class of the intended string and whether the literal carries the bonus. Option `shortinject=R` replaces a random
word of a share R of the sentences by a string that must stay (`ShortWords.INJECT`: idk, tbh, ok, hm, hmm, lol, ty, np, jk, ... and the single letters other
than a and i, used as variables or initials). Rules are replayed from the dump (host script, `vb_short_sim.py`): the decoder rule, the mixture of rule version 5,
and the phone's gates. Three sets on held-out text, simulated typist, model in the loop: own text (8 x 3,000 words, 23,288 tokens), casual (8 x 3,000, 23,324),
casual with must-stay strings in half the sentences (6 x 3,000, 17,506; 443 keep-list strings and 413 single letters typed correctly).

Words wrong per 1,000 tokens of the bucket / false corrections per 1,000 correctly typed tokens of the bucket (bucket = typed letters), all tokens wrong:

| rule | set | 1 letter | 2 letters | 3 letters | 4+ | 1-2 letters | must-stay changed: keep-list / single letters | all wrong |
|---|---|---|---|---|---|---|---|---|
| rule 7 (one tap not decoded, model from 3 letters) | own | 92.7 / 0.0 | 27.1 / 1.3 | 18.7 / 4.9 | 21.6 / 4.0 | 42.0 / 1.0 | 0 / 0 of 42 | 2.619 % |
| **rule 8** | own | 27.2 / 1.0 | 19.0 / 3.0 | 18.7 / 4.9 | 21.6 / 4.0 | 20.8 / 2.5 | 0 / 1 of 42 | **2.186 %** |
| rule 7 | casual | 87.2 / 0.0 | 42.9 / 4.2 | 30.4 / 8.5 | 28.1 / 10.6 | 54.3 / 3.1 | 0 of 139 / 0 of 42 | 3.597 % |
| **rule 8** | casual | 27.4 / 2.8 | 34.0 / 4.8 | 30.4 / 8.5 | 28.1 / 10.6 | 32.6 / 4.3 | 1 / 3 | **3.138 %** |
| rule 7 | must-stay | 102.8 / 0.0 | 55.7 / 7.0 | 29.5 / 11.5 | 27.1 / 6.7 | 71.3 / 4.7 | 13 of 443 / 0 of 413 | 4.176 % |
| **rule 8** | must-stay | 60.5 / 12.7 | 46.7 / 7.0 | 29.5 / 11.5 | 27.1 / 6.7 | 51.4 / 8.9 | 15 / 15 | **3.696 %** |

Against rule 7 on identical tokens: own +115 / -14 words, casual +126 / -19, must-stay +121 / -37.

The steps, all tokens wrong (own / casual / must-stay):

| | own | casual | must-stay |
|---|---|---|---|
| rule 7 | 2.619 % | 3.597 % | 4.176 % |
| (a) one-tap tokens decoded, no extra margin | 2.297 | 3.263 | 4.147 (single letters changed 79 of 413) |
| (b) + the model for words of every length | 2.134 | 3.074 | 3.976 (70 of 413; keep-list 31 of 443) |
| (d) (b) + extra margin 2.5 for one letter, 1.0 for two | 2.181 | 3.134 | 3.713 (10; 15) |
| (d) without the model below 3 letters | 2.340 | 3.310 | 3.879 |
| **rule 8: (d) with the model from 2 letters** | **2.186** | **3.138** | **3.696** (15; 15) |
| (d) without the short-unknown bonus | 2.168 | 3.083 | 3.742 (15; 26) |
| (d) with the bonus only for 3 letters | 2.173 | 3.083 | 3.742 (15; 25) |
| (d) with the bonus 4.0 | 2.207 | 3.164 | 3.724 (8; 14) |

Margins (one letter / two letters) on (b), must-stay set: 2 / 1: 3.713 %, 15 single letters changed; 2.5 / 1: 3.713 %, 10; 3 / 1: 3.702 %, 4; on the natural sets 2.5 / 1
costs 2-3 words against 2 / 1 and 3 / 1 another 4. A false correction counts three times in this project's objective, and the must-stay set has single letters
about eight times as often as natural text: 2.5 / 1.

**Rule version 8.** (1) `LiveDecoder.MIN_TAPS` 1: a token of one tap is decoded like any other (its candidates are the one-letter words a and i, the literal and
words reachable with a missed letter). (2) An extra margin for replacing a literal of one or two letters (letters and digits counted, so "5he" is a three-key
word): `DecoderParams.shortMargins` = `LiveDecoder.SHORT_MARGINS` (0, 2.5, 1.0) decoder nats on top of the class margin, and `CascadeRule.SHORT_MARGINS`
(0, 2.5, 1.0) touch nats on top of `MIX_MARGIN` in the mixture; apostrophe-only forms keep their own margins. (3) `CascadeLive.MIN_LETTERS` 2: the model is asked
from the second letter (live, and in shadow with every-word asking). One-letter words gain nothing measurable from the model (rule 8 with the model for every
length: 2.181 / 3.134 / 3.713 %), and a request at every word's first letter would be work for nothing on nearly every word. (4) The short-unknown bonus stays
(2.5 up to three letters): without it (on (d)) the natural sets gain 0.01-0.05 points, but keep-list strings are changed 1.7 times as often (26 against 15 of 443). It
does not need to depend on an abbreviation list: the chat abbreviations are lexicon words (`PhoneLexicon.CHAT_WORDS`) and the user's own words are protected
as words (`literalLp`), so the bonus only ever applies to strings that are neither.

**One-letter chat abbreviations.** On the emulator (fresh install, generic touch model, no model) "see u soon" typed with clean taps became "see I soon":
"u" (you) sits next to "i" and is not a lexicon word. (5) `PhoneLexicon.CHAT_LETTERS` = u, r, y, k, n, c, b (you, are, why, ok, and, see, be) get
`DecoderParams.chatLetterBonus` = `LiveDecoder.CHAT_LETTER_BONUS` 4.0 nats on top of the short-unknown bonus when typed as a whole token. They stay out of the
lexicon, so nothing is ever corrected to them. A second dump (`sdump` with a `chatLetter` column; own 6 x 2,000 words, casual 6 x 2,000, must-stay 9 x 2,000 with
111 chat letters typed correctly) on rule 8:

| chat-letter bonus | own wrong | casual wrong | must-stay wrong | chat letters changed (casual / must-stay) | other single letters changed (must-stay) |
|---|---|---|---|---|---|
| 0 | 2.230 % | 3.222 % | 3.686 % | 2 of 12 / 2 of 111 | 11 of 306 |
| 2 | 2.230 | 3.205 | 3.686 | 0 / 0 | 11 |
| **4** | 2.230 | 3.222 | 3.686 | 0 / 0 | 11 |
| 6 | 2.230 | 3.239 | 3.698 | 0 / 0 | 11 |
| 9 | 2.255 | 3.273 | 3.732 | 0 / 0 | 11 |

2 is enough for the simulated typist (whose touch model is the personal one); 4 leaves room for the wider generic touch model of a fresh install and costs nothing
measurable. This is the only place where the short-unknown protection depends on the string rather than its length: the longer chat abbreviations are lexicon words
already.

**Export (schema 24).** `decoder.short_kind`: bit 1 the typed string got the short-unknown bonus, bit 2 it is a chat letter (got the chat-letter bonus), so the
next export replays rule 8 exactly (before, "not a lexicon word" could only be read from HeliBoard's candidate rows, which disagree for the chat words of
`PhoneLexicon.CHAT_WORDS`). `segment` (schema 22) is now named in `decoder_fields` too: it was written but not named, so readers by name never saw it.

**With the automatic I.** A typed "i" stays a forced correction to "I" (the decoder is not asked); a "j" the decoder reads as "i" goes through
`VbDecoderStrip.decoderWord` with the automatic-I switch and is committed as "I" (VbShortWordsTest).

**Cost.** One more model request per word of two letters or more (at its second letter; for a longer word the answer is superseded by the next letter's).
In the simulation a request for a 1-2 letter string costs about two thirds of one for a longer word (4.1 strings, mostly single tokens). A whole-word score
needs the row after the word's last token (the probability that the word ends there), so the context's next-token distribution, which the prediction pass
and the context prefetch already have, does not make these requests free: each is about one decode. At the phone's measured cost of a decision request
(about 43 ms for 4 strings) that is about 3 to 4 s of model time per 100 words. Asking at the first letter as well would double it for no measured gain.

**What the simulation cannot show.** The simulated typist has no context-aware key targets (section 20): on the phone they already move many one-tap slips to
the likelier letter before the decoder sees them, so the one-letter gain on the phone is smaller than 93 -> 27 per 1,000. The share of single letters meant as
typed is a guess (natural text: 4 % of one-letter tokens; the must-stay set: a third).

Tests: engine `ShortWordsTest` (one-tap decoding and the margin, letters and digits counted, apostrophe forms, the mixture's short margin, the model-only rule
unchanged), app `VbShortWordsTest` (a slipped "j" becomes "I"; k, x, a tapped cleanly stay; switch off: nothing changes; a typed i is still the automatic I).

## 42. Handles: a word after "@" is corrected only toward handles typed before (rule version 9, branch p2-handles)

Since section 36 a word typed directly after "@" (and, since section 39, after a backslash: the same mechanism, `Handles.follows`) (since the last whitespace) is a handle: no corrector replaces it, nothing splits it or capitalizes
it, and "@" starts nothing else (it is neither a word separator nor followed by an automatic space). The user's rule on top: "@blah should still be
potentially corrected to other @blahs I've typed before".

**What is stored.** A *username* is a handle whose "@" starts its chunk (after whitespace, an opening bracket or quote, or at the start of the text); the
part after the @ of an address (name@example) stays protected but is not learned. When a username ends (the commit's separator is not "_", "." or
"-"), the whole text after the "@" (for "@john_smith" the string "john_smith", lower case) is kept by the personal store as the entry "@john_smith":
the store's own file and encryption, fading counts, known from the second use (or at once when the user restores it over a correction), the same
gating as words (nothing in password, incognito, no-learning, e-mail or address fields, with learning or the store switched off, or while the phone is
locked), forgotten with the store, in the learned-data backup only with that option on. A handle is its own class: it has no pairs or triples, is no
context for the next word, is not part of the words' mass, and the readers of words (the decoder's user words, predictions, the store's weights)
never see it (`PersonalModel.forEachHandle` is its only reader); HeliBoard's history never learns a handle. Ordinary words are never handle
candidates. The numbers-only export gets counters only: `handles.kept`, `handles.restored`, `handles.corrected`.

**Correction** (`dev.vibeboard.shadow.HandleCorrect`). The taps of a handle typed right after the "@" are decoded against the known handles alone, by
the decoder with the live touch model, moves, alpha (1.6) and beam: a known handle's prior is its share of the known handles' use (x 0.95), the typed
string's prior is a flat 0.05 (a new handle: no character model, any spelling of a new handle is as likely as another), and the margin is 1.5 nats.
So the typed string wins unless the touch model itself reads the taps as a known handle: in the unit test a tap 0.05 key across the h|j border
gives a lead of 2.0 and is corrected; a tap at the center of another key, a new handle, and any handle kept even once before are left alone. A
correction is shown and committed like any autocorrection and restored through the strip; a restore makes the typed handle known at once. It works
whichever corrector acts (both leave handles to it), only with autocorrection on, never for a resumed word.

**Completions.** While a username is typed, the strip offers known handles that begin with what was typed of it so far (most used first; after "_"
or "." the rest of the handle), then the decoder's near matches; tapping one commits it like any suggestion.

**Not verified.** The share of the user's handles that are corrected or completed in real use (the counters will show it); handles with digits or
other characters are completed but not corrected (the decoder's alphabet is letters).

## 43. Private fields: the machinery runs, nothing is kept (`Keep`, branch p2-everywhere)

**The rule.** Until this change every part of the typing machinery read the taps through the collector, and the collector was switched off in
every field where nothing may be learned: incognito (the user's switch), fields that ask for no personalized learning, and fields that ask for no
suggestions where the keyboard shows them anyway ("overridden"). So key targets, the decoder, the model's second opinion, missing-space repair and
next-word suggestions silently did nothing there. The rule now separates two questions:

* *May the machinery see this field's taps and text, in memory?* (`FieldClass.machinery`, `VbCollect.machinery()`): ordinary fields and the
  private ones (NO_LEARNING, which includes overridden fields, and INCOGNITO). Not in password fields (including visible and web passwords),
  e-mail address and URI fields, the keyboard's own app or on the lock screen: a language prior is wrong for what is typed there, so they keep
  static regions and HeliBoard's behavior. These classes are decided before the privacy flags (an e-mail field with the incognito switch on
  stays an e-mail field).
* *May anything be kept?* (`Keep.allowed()`): only outside private fields, and never while the user's incognito switch is on (then every field is
  private in this sense).

**Where the coupling was.** The per-field decision is `VbCollect.fieldClassOf` -> `Collector.startField`; `Collector.active` gated both the tap
buffer and the statistics. Consumers that needed it for the machinery: the touch hooks (`VbTouch`, taps handed to the collector), the composing
word's taps (`composingTapsWhy`, read by `LiveDecoder`, `KeyPriors`, `SpaceRepair`), `KeyPriors.wanted/computeWanted` (and through them the
model-mixed key targets), `SpaceRepair.active`, the every-word model request and the cascade in `Suggest` (gated on HeliBoard's
`mIncognitoModeEnabled`), next-word suggestions in `VbPredict` (field class 0 only), learned corrections and the personal store
(`allowed()` meant both "apply" and "learn"). The collector now follows the composing word's taps wherever the machinery runs
(`seeingTaps`); in a field where nothing is kept a commit just drops the buffer (no pending word, no labels, no counters). The others switch to
`machinery()`, as does the reading of the user dictionaries into the decoder's user-word trie; learned corrections and the personal store split
into `usable()` (applied as read-only knowledge) and `allowed()` (learned).
Shadow work stays where something is kept: the shadow decoder, the shadow every-word ask, the key-target shadow and the previous-word check.

**The choke point.** `Keep` is the one gate for everything that is kept, and it is checked by the stores, not by their consumers:
`StatsStore` (every mutator: counters, tap cells, samples, histograms, near-edge rows, swipe sums, hit offsets), `Timing.record`,
`TuningLog.begin` (no event, so nothing can be attached to one or exported), `CorrLogStore.append`, the editor trace, the recording entry
points of the personal store, learned capitals and learned corrections, and the in-memory learning that outlives a word (missing-space
repair's restore memory; the model's answer-time estimate via a ticket taken when the request is made). The gate closes when a private field's input
starts (`VbCollect.fieldStarting` at onStartInput: on the phone the keyboard's start for a field was timed before its view started)
starts (or the incognito switch is turned on) and opens when the next ordinary field starts; a private field's buffer, its word state in the
live decoder, the repair's per-field block list and the overlay's tap points are dropped when it ends. Timing entries are refused for 2 s after
a private field so that a late answer (model, background job) from it is not kept. `KeepGateTest` fails when a file of the app's own code
starts persisting something without being one of the gated stores or a reviewed exception (settings screens, backups of data already kept).

**What is not covered.** HeliBoard's own learning (user history dictionary) keeps HeliBoard's own gating (`mIncognitoModeEnabled`), which
already learns nothing in these fields. A key-target job that finishes after the next ordinary field has started, more than 2 s after the private
field ended, could still record its timing entry (the jobs take milliseconds). Counters `words_skipped.incognito` and `words_skipped.no_learning`
stop counting (nothing is kept from those fields); `words_skipped.email/uri/...` count as before; a password field keeps nothing at all (the gate is closed for it, [Keep.isPassword]: no counter, timing entry or trace line), and a password field on the lock screen is a password field. No export field and no decision
rule changed (no schema or rule-version bump).

**Tests.** `VbPrivateFieldsTest` types a scripted session (slips, a decoder correction, a missed space, Backspace, a pick, a capital, an
undone correction) through the real InputLogic with every feature on, in each private class, and compares the export, every file of the app,
the editor trace and the learned data byte for byte before and after; the same session must get a decoder decision (`LiveWhy.DECIDED`) and
key-target computations. Password, e-mail and address fields (with and without the incognito switch) get neither. `KeepGateTest` checks the
stores refuse and the source scan above.

## 44. Suggestions at sentence, line and message starts (branch p2-boundary)

**What happened before.** After `. `, `? `, `! ` (typed or automatic space) and after a line break HeliBoard kept its neutral (punctuation) strip:
the space branch of `handleSeparatorEvent` updates the strip only after a word or when the strip is empty, a line break sets the neutral strip, and
with `suggest_punctuation` off (the default) that strip is empty; and when the strip was updated there, HeliBoard's dictionary has no sentence
starts, its empty list becomes the neutral strip again, which is not a prediction strip, so the prediction hook (`VbPredict.onStripShown`) returned
at once. Neither the model nor the personal table was asked (a log of typing on a phone showed model requests with no word before them in their
sentence). In an empty field the start suggestions or their hint ("Tap to set suggestions for empty messages", since section 110 no longer shown) took the strip, and the model was
never asked with no word in the field (arrival 6). Emulator, build phase2a-74 (auto-capitalization off): empty strip after
". ", "? ", a line break and "thanks," + line break; the hint in an empty field; only words of HeliBoard's own history where it had learned some.

**Now.**
- `VbPredict.onStripShown`: an EMPTY neutral strip at a sentence, line or field start counts as an empty prediction strip (counter
  `pred.start_from_neutral`); after ". " HeliBoard's space branch already updates the (empty) strip. `InputLogic.onCodeInput`: after a line break
  (`vbAtStart`, `Boundary.at`) the strip asks for predictions (`pred.start_ask`), since HeliBoard sets the neutral strip there and does not update it.
  Tried and dropped: re-asking whenever the neutral strip is set (it looped: the empty answer is turned into the neutral strip again); asking for
  predictions at a field's start (a unit test then saw a typed space after ". " become a second space and lost its sentence-start predictions;
  the cause was not traced); asking after every key at a sentence start (not needed once the empty neutral strip counts). So an empty field still
  shows the start-suggestion hint until something updates the strip there (an app that empties its field after a send does, through HeliBoard's
  cursor-move path).
- `Boundary` (engine, personal): SENTENCE (0), LINE (1), FIELD (2, an empty field: a new message). `Boundary.at(text, whole)` gives the type and
  the folded word before the boundary (`Thanks,\n` gives LINE, `thanks`); a period after a single letter or a number ends no sentence, an ender with
  no space after it is no boundary. The context of the store and the pipeline is then `[word before, marker]` (`ContextWords.withBoundary`); a marker
  is a two-character token no filter accepts as a word; the n-gram reads its sentence-start row for it (`Boundary.forNgram`; the bundled table's
  `<s>` row has 6,056 followers: i, the, what, how, this, can, it, you, ...).
- The model is asked at every sentence and line start with the text before the cursor as it is (Truecased; punctuation and line breaks kept: the
  native split gives lead `" "` after `. ` and `""` after a line break). Its text capitalizes the word after a boundary, so the capitalized
  first-token index is used (`predictor(lead, true)`) and capitalized forms are scored; the strip shows the keyboard's own form (`req.capitalize`,
  the keyboard's caps mode, follows the user's auto-capitalization setting): with it off the lower-case form (`display(word, false)`, which keeps
  learned capitals and the I forms), with it on the capitalized form as before. When the model gives nothing or is late (> 250 ms) at a start, the
  table's starts are asked instead (timing `predict_start_fallback`).
- Without the model, and at a field start: `rankTable` with the boundary context; at a start it also runs without a usable store
  (`PredictEnv.startTable`, the n-gram's starts alone) and, even when the store lifted nothing, fills the empty slots and the slots of the keyboard's
  dictionary words with its best (HeliBoard's dictionary has no useful sentence starts); words from the user's history keep their slots; a strip of
  three history words is left alone (counter `pred.start_filled`).
- Empty field: the hint counts as an empty strip and gives way; start suggestions the user set stay. Strips made by the controller are
  `PredictedWords`, which `VbStart.apply` leaves alone.

**The store's start counts** (`PersonalModel`, file version 2; a store without starts is still written as version 1, readable by older builds).
For a kept word that is the first after a boundary (`VbPersonal.onLearn` reads up to 200 characters before the committed word, `Boundary.beforeWord`;
`PersonalRecorder` keeps the boundary with the pending word and drops it with it): entry (boundary, word) [key tag 3] and, when the word before the
boundary is in the store, (word before, boundary, word) [tag 4]; at a field start the word before is the last word of the in-memory previous
message, when there is one. Context sums and follower lists of (boundary) and (word before, boundary) are rebuilt from the entries (tags 5/6, never
in files). They are the pair and triple levels of a context that ends in a marker (`lnWeights`, `continuations`, `userNext`), under the rules of
pairs and triples: fading counts, a word offered only once known (second kept use), one-offs dropped after a week, hourly buckets (forget the last
hour), removed with their words, cleared with the store, in the backup only if that is on, never exported (the data screen shows their number). No
boundary is ever a word: no word count, decoder word, `topWords` entry or suggestion. Size: on three public IRC writers (#ubuntu-uk 2012, 86k-156k
words each) the start entries are +9.3 / +10.4 / +15.4 % of the pair and triple entries (+8.1 / +9.3 / +15.0 % of those used twice or more), in the
same table slots and a file encoding like a pair's (tag, boundary, one or two word indexes, count, day, uses).

**The previous message as context** (`MessageMemory`, switch `vb_prev_message_context`, default ON). When the app empties the field after text was
in it (an editor-made move of the cursor from > 0 to 0 with nothing after it, `InputLogic.onUpdateSelection`; or the same field starting again
empty, `InputLogic.startInput`), the text the keyboard held (`RichInputConnection.vbCachedTextBeforeCursor`: its cache only, never read from the
editor) is kept in memory, the last two, each at most 400 characters. While the next message is typed in the same field (package, field id, input
type), the model's text is `message1\nmessage2\n` + the field's text (`StripRequest.prefix`; never joined into one sentence). Dropped 5 minutes after
the last use, on another app or field, when the screen turns off (receiver) or the device is locked, when the switch is turned off; never kept from
or used in private fields (password, no-learning, incognito, e-mail address, URL, the app's own fields, any field class but the normal one; and only while `Keep.allowed()`, section 43). Only
predictions use it; the cascade's decisions do not.
Offline (`EvalMain boundary`, branch p2-boundary-eval; IRC #ubuntu-uk 2012, a writer's message within 5 minutes of their previous one; test =
July-December, 7,299 message starts, 19,038 positions; LFM2.5-350M Q4_K_M): first word hit@1 / hit@3:
table 10.42 / 13.70 %, model alone 2.25 / 13.70, model with the previous message 8.39 / 13.57; words 2-3: model alone 13.30 / 24.22 %, with the
previous message 14.37 / 25.67 (+1.07 +-0.20 / +1.46 +-0.23 points); two previous messages add nothing (+0.14 +-0.11); joined with a space instead
of a line break: -0.92 +-0.16 hit@1 over positions 1-3, and at the first word -4.05 points when the previous message had no terminal mark (70.6 % of
them), where the line break matters most. Correction (cascade, simulated noisy typing, first three words): words wrong 6.69 -> 6.56 % (-0.13
+-0.08), false corrections +0.17 +-0.09 per 100: no use, so the decisions do not get it. Hence: the first word of a message stays the table's (no
model request at an empty field, as before), the previous message is the model's context from the second word on, switch on.

**Removed:** the switch `vb_model_predict_pause` and its path (`PredictController.pauseMs`, `PredictEnv.postMainDelayed`). Export fields unchanged:
the scorecard arm bit 128 (`predict_pause`) stays and is always 0, arrival 7 is no longer produced.

**Cost and priority.** The extra requests are ordinary PREDICT jobs (`LlmEngine.predict`), below the current word's DECISION and CONTEXT jobs in
the engine's priority queue and aborted by them. A start adds at most one prediction request where there was none (one per sentence or line
start; none at the first word of a field); the previous message adds its tokens once to the model's context per message (then cached). Two more
first-token indexes (capitalized, leads " " and "") are built once per process when the first start needs them. Timing stages `predict_start`,
`predict_prev_message`, `predict_start_fallback` count them; model time by purpose stays in `llm_word_predict`.

## 45. Key priors in time: computed at touch-down, kept, and for the second finger (branch p2-keyready)

The context-aware key targets (section 20) need, at the moment a finger goes down, the prior of the state the keyboard is in: the letters typed so far,
the positions of their taps and the previous words. Until now the prior of a state was computed only after the state began, that is after the previous
key was committed at its touch-up, on a thread at a low priority (Java NORM - 1, nice 10) that shares the live decoder with the missing-space repair and
log-only decodes. With fast two-thumb typing the next finger often goes down a few tens of milliseconds after the previous one is lifted, and sometimes
before (rollover: the second finger went down while the first was still down, and such a touch never had a prior).

What changed (all in `KeyPriors`, `PriorTouch`, `KeyDetector`, `LiveDecoder`):
- **Computed at touch-down.** The key a finger will type is known when it goes down (the key detector decides at the touch-down; HeliBoard commits that
  key at the touch-up unless the finger slides to another key). `KeyPriors.touchDown` (called by `VbTouch.downKey`) builds the request of the state
  after that key: a letter extends the composing word by this tap (same position, same layout, same previous words); Space ends the word, so the request
  is the word start of the next word with the word as the last previous word. The request goes to a small queue behind the job of the current state
  (at most 3, the oldest dropped). One key per touch (no fan-out over other keys): a slide to another key is rare and only costs the computation.
- **Kept priors.** Every computed prior is kept with its `StateKey` (composing word in lower case, tap positions, previous words, layout signature) and
  the decoder's epoch (`LiveDecoder.PriorEpoch`: decoder instance, i.e. lexicon, touch model and n-gram, the user words and the personal model, compared
  by identity); at most 12. When a state begins (`stateChanged`, main thread), a kept prior with an equal key and the latest epoch is published at once
  with the new state's id (the model's letter table of the new word slot mixed in again); a computation ahead still running for an equal key stands for
  the state's job. Nothing else is ever published for a state: equality of the key is the only way a prior computed for another state can be taken.
  The same mechanism serves a state that recurs after a Backspace, and a model letter table that arrives late (the prior is mixed again from the kept
  n-gram prior instead of decoding again).
- **The second finger.** Each finger has its own `PriorTouch` (`KeyDetector.vbPointer`). A finger going down while another is down takes the prior
  computed ahead for the state after the other finger's key (`KeyPriors.secondFor`), if it is there; the keys are committed in the order the fingers
  went down. If the first finger's key then commits to another state (it slid), the timing `key_prior_ahead_wrong` counts it.
- **A field start and a cursor move** ask for the prior of the first tap at once (`InputLogic.vbKeyPriorAfterReset`), instead of after that tap.
- **Thread priority and yielding.** The prior's thread runs one step below the main thread (nice of the main thread + 1, at most 1); the missing-space
  repair waits at most 15 ms for a prior that is due before it takes the decoder. The log-only decode of the suggestion thread does not wait (the main
  thread waits for that thread).
- `LiveDecoder`'s kept decode of the composing word (reused by the decision at the commit and by the repair) is now matched by tap positions instead of
  list identity, so a decode made ahead serves the commit.

Measurement (numbers only; no schema change, new counter and timing names):
- `prior.why.NAME`: why a first finger had no ready prior (their sum is `prior.touches - prior.ready`): `running` (its job was computing), `queued`
  (asked, not started), `superseded` (the thread was busy with a state already replaced), `behind_ahead` (busy computing ahead for another state),
  `lock` (waiting for the decoder), `rebuild` (decoder or lexicon being built), `field_start`, `moved` (cursor moved, a pick, a re-opened word),
  `no_taps` (no prior possible: unknown word, no taps), `failed`, `geometry` (a prior for another layout).
- `prior.rollover` / `prior.rollover_ready` / `prior.why.rollover`: second fingers (kept out of `prior.touches`, whose meaning is unchanged);
  `prior.wordstart` / `prior.wordstart_ready`; `prior.ahead` (ready touches whose prior was computed ahead or kept); `prior.model_first` /
  `prior.model_first_ready` (first taps of a word with a model loaded, and of those with the model's letter table there).
- Timings (histogram only, not in the ring of latest events): `key_prior_late` (touch-down to the publication of a prior that was due), `key_prior_lead`
  (publication to the touch-down of a ready first finger), `key_prior_cpu` and `key_prior_ahead_cpu` (thread CPU time per job), `key_prior_ahead`
  (wall time of a computation ahead), `touch_main_down` / `touch_main_up` (main-thread time of one touch event), `key_model_after_slot` (start of
  the word slot to the model's letter table).
- Test switch: a file `vb_debug_prior` in the app's files directory (only a rooted test device can write it; the app never does): `legacy=1` restores
  the earlier scheduling (the counters stay), `slow=F` / `add=MS` make every job of the prior's thread take F times as long plus MS.

A deterministic test (`KeyPriorsAheadTest`, fake clock, synthetic two-thumb timing with rollover) compares both schedulings at job times of 6, 20
and 40 ms. The decision of a tap still never waits: no prior means the static regions, as before.

## 46. Hyphens, acronym plurals, words typed both ways, the strip under Shift (rule version 10, branch p2-compound)

### Hyphens
Before: "-" joins a composing word for the keyboard (a hyphenated string is one word), the keyboard's dictionary has hyphenated entries ("well-known",
"t-shirt"), but the decoder decoded no token containing a hyphen (the collector published no taps for it) and its lexicon had no hyphenated words.

- **A typed hyphen is a visible boundary.** A token that `Compounds.parts` accepts (two to four runs of letters joined by single hyphens; a trailing hyphen
  allowed) is decided side by side by `Decoder.decodeCompound`: each side with its own taps, one word only (no segmentation, no hyphenated candidates), after
  the previous words and the sides before it as decided; each side has the protection a word has (the lexicon's probability, a user word's stored frequency).
  A side of one letter stays as typed ("x-ray", "e-mail"). The hyphens are never moved or removed: the output is the decided sides joined by them. The
  ranked list reads like a one-word result: the last side's hypotheses written with the sides before it, scores summed over the sides, the typed compound
  among them, so the model's second opinion (cascade) works on it unchanged.
- **Who decides.** The keyboard's own corrector has no notion of sides, so a typed compound is decided by the decoder in both modes (Suggest:
  `LiveDecoder.decideCompound`); the model is asked only with the decoder acting. Anything else with a hyphen (digits "3-4", "covid-19"; a leading or doubled
  hyphen "--force", "a--b") is left to the keyboard as before, and the keyboard's own autocorrection may not remove or move a typed hyphen
  (`Compounds.keepsHyphens`).
- **Known sides are kept.** A compound whose sides are all known stays as typed: a lexicon word, a word of the user's dictionaries or personal store,
  one of `Compounds.PREFIXES` before a hyphen (non, pre, anti, re, co, self, post, semi, multi, ...: a fixed list from common style-guide rules), a single
  letter; or the whole compound is a hyphenated dictionary word or a user word. So "non-" + a personal technical word is accepted and keeps the
  protection the word has alone; a slip in it is corrected toward it like any user word. A side that is unknown is treated exactly as the same string typed
  alone (corrected toward a close known word at the usual rate); no extra protection.
- **Completions.** While a compound is typed, the strip offers its last side's completions (the user's words first, then the lexicon's, last side of two
  letters or more): "non-kube" -> "non-kubectl".
- **Hyphenated dictionary words are candidates.** `CompoundLexicon`: the dictionary's hyphenated words (decoder form: lower case, a-z sides) as a small trie
  of their letters, frequency on the user-word scale (`UserWords.countOf`), searched with every one-word decode like the user words; a candidate's touch
  term gets ln `pOmitHyphen` per hyphen (the hyphen was not typed). Entries whose letters are a lexicon word ("email", "online", "startup") are not in the
  trie: such a run-on is a word as typed. So a run-on "wellknown" competes as "well-known" with the one-word and the multi-word readings under the same rule.
  The phone keeps the hyphenated words in a cache beside the lexicon's (`decoder-hyphenated.bin`).
- **Key targets.** The key prior of a hyphenated composing word is that of its last side, after the previous words and the sides before it; the model's
  letter table (which is per word slot) is not mixed in after a hyphen.
- **Collector.** A hyphen (long press, symbols page) no longer taints the composing word: `composingTapsParts` gives the letter taps of a hyphenated word
  when its hyphens sit where they were typed; `composingTapsWhy` still refuses it, so every other user of the taps sees what it saw before.

**Simulation** (public text, 996,770 words, 2,915 hyphenated tokens, generic typist; engine-eval kind `hyph`): typed compounds, words wrong per 1,000
hyphenated tokens 502 (main: kept as typed) -> 144 (slips fixed 72 %, wrongly changed 6.7 %; clean tokens 8.3 false corrections per 1,000, none on
hyphenated dictionary words); run-ons recovered as the hyphenated entry 0 % (main) -> 78 % at pOmitHyphen 0.05, 91 % at 0.2, 93 % at 0.3; ordinary text
unchanged within noise up to 0.2 (one false "todo" -> "to-do" in 500,000 words). **pOmitHyphen = 0.2.** Must-stay strings kept (ranges, covid-19,
--force, my-app-v2, names typed right). Not repaired: slips in hyphenated words whose sides are not words themselves (wi-fi, sci-fi, co-op): each
side is decided as a word on its own, and the side decode does not know the whole entry (rare; left as is).

### Acronym plurals (LearnedCapitals.pluralOf)
A word typed in lower case as a learned all-capitals form followed by "s", "'s" or "’s" comes out as that form with the ending as typed: "llms" -> "LLMs",
"llm's" -> "LLM's" as soon as "LLM" is learned, without learning the plural. It is a learned form like the base, so it is a forced correction in both
modes (protected from any correction). Not when: the plural has its own entry (its own learned form wins; an entry whose recency-weighted majority is lower
case keeps it in lower case: the user's own use says otherwise; undoing the form once records two lower-case uses); the lower-case string is a word of the
main dictionary in that spelling ("its" is never "ITs"; "gps" is not a word, "GPS" is an acronym entry); the base's learned form is not capitals only.

### Words typed both ways (LearnedCapitals.MIXED_LOWER)
A learned form is applied automatically only while its window holds fewer than two lower-case observations; otherwise it is offered in the strip
(`offeredFor`) and the typed word stays. A lower-case typing that had an automatic form and was committed in lower case anyway (the user restored it)
counts as two lower-case observations. "LOL" typed three times then "lol" restored once: no automatic form; "LOL, lol, LOL, lol, LOL, LOL": LOL learned
(recent majority) but offered, not applied. GPU typed in capitals every time (at most one stray lower case): automatic as before. The plural of such an
acronym follows its base: offered, not applied.

### The strip under Shift and Caps Lock
Rule: the shift state changes the case of what the strip shows, not which words it shows. With Shift (or an automatic capital) at the word start the words
are chosen and ranked in lower case as without Shift (`VbTyping.mustKeepLowercase`); at the end every entry, whatever source added it, gets the case of the
shift state (`VbTyping.applyShiftCase`: Caps Lock all capitals; Shift the first letter unless the word has a capital after its first letter, so a mixed
form such as "iPhone" keeps its form). Next-word predictions under Caps Lock are put in capitals the same way (`predictionsInCase`). Known remainders:
the keyboard's native lookup still sees the shifted capital of the typed word (it may score capitalized dictionary words differently); a learned form is not
applied while Shift is on.

## 47. One decision function: key targets Off, Protected and Free, moving labels (branch p2-freekeys)

**Why.** The tap decision was three rules stacked on each other: the personal hit regions (learned offsets, `HitEngine`/`KeyHit`), the context rule
(`PriorRule`: protected core, 3-nat cap, one-pitch neighborhood) and inside it a touch model whose borders differ slightly from the hit regions'.
Each had its own border, and where they disagreed the overlay showed slivers and spikes: strips a few pixels wide where the context rule gave a key
the touch model's border but the static regions another key's, islands of a far key, a tint painted in two halves.

**The function** (`engine/decode/TapField.kt`). For a touch at x whose printed cell is that of key P, the key k maximizing

    log p(x | k) + T(k),   T(k) = gamma * ln P(k | context)

over P and the candidate keys whose cell shares a border with P's (or meets it at a corner of four candidate keys) and lies within one letter pitch of
the touch. p(x | k) is an isotropic Gaussian of one shared width sigma (the root mean of the letters' variances in the user's touch model, clamped to
0.15 to 0.35 pitch) around the key's center moved by the personal hit regions' learned offset (none when that setting is off); a key wider than a
letter (the space bar, the period) has its center stretched to a horizontal segment one pitch shorter than the key, so that with no prior two keys of
a row, or two rows of equal height, meet at their printed border (the corners of staggered rows and the ends of a letter above the bar differ: 0.84 %
of the keyboard on the standard layout). Equal widths make every border a straight line (a parabola between a letter and the bar) that slides with
the difference of the two prior terms by sigma^2 * dT / d: the regions are convex pieces cut only by the neighborhood and the core. Candidates:
letters, digits, the space bar, comma and period. Shift, Backspace, Enter, 123, emoji and the rest are never chosen and never lose area: a touch in
their cell stays theirs. Corners completed by a function key (m beside Backspace below l) are not crossed: a region there would join its key at a point.
P(k | context) is the key prior in effect (n-gram, or model-mixed with that switch), probabilities floored at 1e-4.
- **Off**: no function; the printed cells plus the personal hit regions, exactly as before (Off typed text is the earlier Off's).
- **Protected** (the old switch's "on"): T(k) = max(gamma (ln P(k) - max ln P), -3) (the cap), and inside the core of P (`PriorRule.inCore`: the central
  half of a letter cell, the bar below its top quarter) no key's T may exceed T(P): there only the touch term can move a tap, never the prior.
- **Free**: T(k) = gamma ln P(k), no cap, no core; the bar's probability is floored at 2 % inside its term (it can never vanish; its lower half is always
  the bar in every test).
gamma 0.5 in both (the value the context rule had; the simulation below). Setting "Key targets" (`vb_key_targets`: off / protected / free) replaces the
switch `vb_key_priors` (true -> protected, false -> off, written once, the old key removed; a fresh install: off, as before). No RULE_VERSION change (not
the decoder's rule). Without a prior for the state (field start, password and other fields where the machinery is off, the prior late) the static
decision stands, as before.

**Punctuation** (`PunctuationPrior`). The n-gram has no punctuation: its prior splits the end of a word by fixed shares (period 6 %, comma 4 % of the
end). At a word start (nothing typed yet) the boundary decode of the next-word prediction now also reads the best 64 tokens of the WHOLE distribution
(`LlmEngine.BoundaryTap.marks`, one more partial sort, no decode): the mass of tokens beginning with a comma or a period after the previous word is the
prior of those keys for the slot (a mark typed after the space attaches to the previous word). Both floored at 1 %. Enter never takes part.

**Regions** (tests). `TapFieldTest` (engine): the fast decision (neighbor lists) equals the definition on 400,000 random points of 200 random states
(personal offsets up to 0.15 pitch, widths 0.15-0.35, gamma 0.3-1); 120 maps of random states at gamma 0.5 on a 2 px grid: every key one
4-connected piece containing a 6 x 6 px square apart from 6 crumbs of at most 3 cells in 6 maps (where a region narrows to a point, or at the corner
where Backspace meets m, k and l); at gamma 1, 1 of 120 maps has a larger extra piece. Function keys keep exactly their cells; the core keeps the
printed key against any prior. `KeyTargetModesTest` (app, real keyboard): 12 exact
pixel maps through the key detector (every pixel, no sampling) of random states in both modes: one piece per key with a 5 x 5 square; the overlay's
sampled map equals them pixel for pixel; the rule before, on the same 6 Protected states, has 69 islands or thin pieces. Keeping a key past a
function key from taking a touch (`walls`, tried) changed nothing measurable (5 crumbs against 6) and is left off. At gamma 2 a key can shrink to a sliver
(it is not done).

**How often Protected differs from the rule before** (simulation below, n-gram and model-mixed prior; the old rule = PriorRule over the static
regions with the space edge): 0.71 % of the simulated taps (0.72 % n-gram only), 3.5 % of uniform points of the letter rows and the bar's row. Of the
taps that differ: 49 % lie where the two old base rules disagreed (the static regions against the touch model: the seams), 44 % within 0.1 pitch of an
old border, 5 % where the space edge of the hit regions decided, 0.5 % involve comma or period, 0.7 % elsewhere. Of the area: seams 17 %, old borders
41 %, space edge 16 %, comma and period 21 %, elsewhere 5 % (far keys the old rule let win, outside 0.1 pitch of its border).

**Simulation** (public text, `EvalMain keyprior`, the simulated typist, test split, 20 shards x 2,500 words, about 235,000 taps; wrong
letters per 1,000 letter taps of lexicon words; differences against Off with standard errors over shards):

| system | wrong/1000 | flipped wrong /1000 | spaces lost /1000 spaces | wrong/1000 out-of-lexicon |
|---|---|---|---|---|
| Off (static regions + space edge) | 34.56 | 0 | 3.49 | 33.64 |
| Protected, rule before, n-gram | 20.59 | 0.55 | 2.57 | 29.69 |
| Protected, rule before, model-mixed | 19.09 | 0.42 | 2.59 | 29.51 |
| Protected, single function, n-gram | 17.60 | 0.83 | 3.69 | 30.05 |
| Protected, single function, model-mixed, gamma 0.3 / 0.5 / 0.7 | 18.91 / 15.93 / 15.58 | 0.37 / 0.71 / 0.87 | 4.66 / 3.71 / 3.56 | 29.2 / 30.2 / 30.2 |
| Free, model-mixed, gamma 0.3 / 0.5 / 0.7 / 1.0 | 18.80 / 14.20 / 11.60 / 9.97 | 0.37 / 0.75 / 1.12 / 2.04 | 4.61 / 3.60 / 2.93 / 2.26 | 29.2 / 29.3 / 29.6 / 33.0 |

The single function gains 3.2 wrong letters per 1,000 over the rule before at the same gamma (Protected, model-mixed), Free another 1.7; spaces lost
rise by about 1.1 per 1,000 spaces (the hit regions' movable space edge is not part of the function). Comma and period took 0.03-0.04 letter or space
taps per 1,000 (the simulated text has no punctuation).
**Worst case** (`adv=1`: every letter tap's prior confidently wrong, its nearest neighbor 0.95, the aimed key at the floor; wrong per 1,000 taps by
distance from the aimed center): below 0.2 pitch: rule before 0, Protected 0, Free 0.5 11.4, Free 1.0 145; 0.2-0.35 pitch: 13.8, 19.7, 40.4, 373;
beyond: 229, 237, 254, 575. Free at gamma 0.5 can take a tap near the center of a key the context finds very unlikely about once in 90 such taps;
gamma 1 is not usable.

**Moving labels** (`KeyLabels`, "Move key labels", one switch per mode: on in Free, off in Protected). After every state change and published prior
(`KeyViz.changed` is the hook) a low-priority thread rasterises the function over the keyboard on a raster of a ninth of a key width (12 px on the phone; the same `TapField` a tap gets; the printed key of each point once per keyboard) and
takes per key the centroid of its region minus the centroid of its printed cell; the main thread moves each label half of the remaining way per
frame (two frames, about 35 ms: each frame redraws the whole keyboard view), only when a label moved by half a pixel or more. A label stays inside its own printed cell (4 % margin) and never covers more of the hint letter at the
top right than at its printed place, so labels never overlap or leave the keyboard; the space bar's label moves too. No prior (field start, password fields, the setting off):
the labels go back. Key backgrounds stay.

**Overlay**: the first line now says "Key-target overlay: ..." with the mode (and "labels move"); the green/orange tint is replaced by one light fill on
the area a key gained beyond its printed cell; comma and period count as candidates. The older debug overlay names itself ("Debug overlay: hit cells,
taps").

**Shadow and per-tap terms.** Counters `keyshadow.vs_off|vs_old|vs_protected|vs_free.*` compare, on every labeled tap whose touch had a prior, the key
each mode would have given (from the touch's own snapshot) with the live key; `keyshadow.live_MODE.words`. Export schema 25 adds to every sampled tap
the decision function's terms (touch terms of the target and its best competitor, the width, the n-gram's and the model's log prior ratio, whether the
prior was ready, the mode) and the thumb's travel (direction, distance and time bins from the previous same-half and any touch, alternation,
rollover): the analysis fits gamma and the width by maximum likelihood on the user's own taps (`--taps`); the shipped gamma stays the public
simulation's.

## 48. Number key long press (setting `vb_number_keys`, branch p2-numkeys)

The number row of the Vibeboard layout used to offer superscripts and fractions on a long press (1: ¹ ½ ⅓ ¼ ⅛, ...). The setting "Number key long press" (Settings, Preferences, "Vibeboard layout", string preference, values `none` / `latex` / `shift` / `super`) chooses: **Nothing** (default: no popup and no hint label), **LaTeX symbols**, **Shift symbols** (1 ! 2 @ 3 # 4 $ 5 % 6 ^ 7 & 8 * 9 ( 0 )), **Superscripts and fractions** (as before). Nothing was stored for the old behavior, so every install gets the default until it chooses a value; an unknown stored value is the default too (`VbLayout.normalizeNumberKeyMode`). In the two symbol modes each key has one popup entry, and it is also the small hint label of the key (also on the first symbols page, whose number row is the same). The setting is applied in `KeyboardParser` to the number row of subtypes with the Vibeboard functional layout (`VbLayout.numberKeys`), so portrait, landscape and the first symbols page agree; other layouts are not touched.

LaTeX order, for the keys 1 2 3 4 5 6 7 8 9 0: `%` `~` `|` `{` `\` `}` `_` `^` `$` `&`. The command backslash and its group braces sit on 4 5 6 in the middle, where a thumb reaches best; `_` `^` (sub- and superscript) are neighbors on 7 8, `$` and `&` (math mode, table cells) on 9 0; the least used, `~` `|` and the tenth character `%` (comment, percent) are on the left edge (1 2 3). A symbol chosen from a popup is an ordinary key press of that character: no automatic space, and a word typed right after a backslash is not corrected (`Handles.follows`, section 39). Tests `NumberKeysTest`; emulator `scripts/vibeboard_nk_emu.sh`.

Destructive buttons (same branch). Audit of the Vibeboard screens, every action that deletes learned or collected data: "Erase collected data" asks (since before); correction log "Clear" asks; personal store "Forget everything I typed" and the "also delete?" question after switching it off ask; "Delete model" asks. Added in this branch, each with a plain sentence and a "Delete" / "Cancel" pair: "Forget learned capitals" (says how many words), "Forget about the last hour" and "Forget the last day", the learned corrections list's "Forget all" (counts of pairs, blocked corrections and kept-as-typed strings) and every single "Forget" / unblock / unprotect row in it (the list has no undo, so one item asks too). Not asked, on purpose: "Clear editor trace" (a temporary debug buffer; its summary now says so); the review screen's teaching actions (each has its own Undo); "Restore from a backup file" (it only adds, nothing is overwritten); making a backup (the system file picker asks before it overwrites). Not checked: HeliBoard's own data buttons beyond a grep (dictionary, backup and layout dialogs use ConfirmationDialog). The confirm button of the new dialogs is "Delete", which acceptance step 9's `lc_forget` taps (it accepts Forget/Erase/Delete/OK/Yes/Clear after "Forget learned capitals"); the screens' layout and the button title are unchanged.

## 49. Another language model (rule version 11, branch p2-anymodel)

The user imports a GGUF file and the keyboard runs it with llama.cpp. Until now everything assumed one model (the first one shipped with the catalog). This section is what changed so that a different model can replace it without a restart, and what is fitted per model.

**Identity.** A model is identified by `InstalledModel.identity`: the first 16 hex digits of the SHA-256 of the whole file and its size in bytes (the full hash is kept in `model.info`, written while the file is copied). The file is always `files/llm/model.gguf`, so the path says nothing: a model imported over another one has the same path and another identity. `model.info` also keeps the facts of the GGUF header (architecture, vocabulary size, file type, context length, name); an info file from before them is completed by reading the header of the model file.

**What is keyed to the identity, and how a change is detected.**
- `LlmEngine.setModel(path, pinned, identity, priming)` unloads the loaded model when the path or the identity changes, answers the waiting requests "superseded", and bumps `LlmEngine.generation` at once (one counter for all engines, so a generation is never seen twice). A `ModelListener` is told on the caller's thread. Importing and deleting call it through `LlmRuntime.modelChanged`; `LlmRuntime.refreshIfFileChanged` (four stat calls, at the start of each field) notices an import or deletion made by another process.
- The next-word index (`PredictIndexStore`) holds its predictors for one generation. A request with another generation drops them and builds again from the new model's tokens; a build that was running for the old model stores nothing (its chunks would mix two vocabularies). Timing entries: `predict_index_reset`, `predict_index_build`.
- The glue (`LlmGlue.modelEvents`) drops the queued and in-flight requests, the cascade's tickets (their scores are the old model's) and the key-target letter table (`ModelKeyPriors.forget`), and records `model_changed`.
- Native: a load builds a new context, so the token caches, the snapshot and the word memo of the old model do not survive it.
- Nothing persisted is keyed by a model other than `model.info` itself.

**Per-model settings** (`ModelProfiles`, table keyed by SHA-256 and size): the n-gram weight and the model weight of the mixture (section 25; the model weight is the exponent of the model's probability), and the priming text. `PrevWordRule` takes the model weight too. Entries: the first model (all three quantisations of the catalog) 0.2 / 0.45, as before; SmolLM2-135M Q8_0 0.22 / 0.58 (conditional-logit fit on the development split of public text; the first model's own fit on the same data is 0.22 / 0.49); any other file gets the generic 0.2 / 0.5 (the fits of the small models lie between 0.49 and 0.58). Priming text: unchanged for all; a profile with another text has it evaluated inside the load window (`NativeLlm.setPriming`). The settings screen shows the model's name (the table's, else the header's), size, hash prefix, architecture and vocabulary size, and whether the correction settings are fitted for it or generic.

**Rule version 11**: the weights are read from the installed model's profile instead of constants. For the first model nothing changes.

**Later additions to the table, and the user's own weights.** SmolLM2-135M Q4_K_M (101,016,128 bytes) is a third known file; until it has its own fit it uses the 8-bit file's weights, set in two constants (`SMOLLM2_135M_Q4_K_M_NGRAM_WEIGHT`, `..._MODEL_WEIGHT`). On the Language model screen, last, an advanced switch "Custom mixture weights" (`vb_custom_mix`, off by default) with two numbers (`vb_custom_mix_ngram`, 0 to 1, and `vb_custom_mix_model`, 0 to 1.5; a number outside its range is not accepted, and a stored one outside it is limited when read) and "Reset to the catalog" lets the user replace the word-decision weights for whatever model is loaded. Everything that decides a word (`CascadeLive`, the log's replay in `Logs`, `PrevCheck`) reads the weights through `MixWeights` (`ngram()`, `model()`, `custom()`); with the switch off they are exactly the profile's values, with it on the custom ones win over the learned weights (the learner keeps learning in shadow; `VbLearner.liveWord` returns null). Swipe weights stay the catalog's. The export (schema 27) records `mix_weights_in_effect` and `mix_weights_custom`. No rule version change: with the switch off the decisions are the same.

**Import checks.** The first block decides "not a GGUF" at once (no copy of the rest); after the copy the header is read: version 2 or 3, architecture, vocabulary, tensor table, and where the tensor types are known the end of the last tensor must lie inside the file ("cut short"). Free space: the whole file plus 64 MB must fit next to the old model (which stays until the new one is complete); a full disk during the copy gives the same message.

**Two experimental small models.** The catalog (`ModelProfiles`) also lists two small models, trained for the keyboard from scratch with a 16,384-token vocabulary (18.9 and 37.9 million parameters, Q8_0, 21 and 41 MB), by file identity only, labeled "experimental" on the Language model screen. They are not bundled, not offered for download and not recommended: part of their training text does not allow shipping a model, so they exist to be imported by hand for trials. Their correction settings come from a refit on public text (n-gram weight 0.25 / 0.27, model weight 0.53), the swipe weights are the generic ones. The glue needed no change for the shorter vocabulary: the next-word index, the letter table of the key targets and the whole-word scoring work from whatever tokens the loaded file has.

## 50. Swipes and the model (rule version 12, branch p2-swipemodel)

The on-device model now re-ranks swipe typing's best five words: shape log-likelihood + w_ngram x the decoder's language model + w_model x the model's
whole-word log probability, the mixture of section 25 with weights fitted for swipes per model (`ModelProfile.swipeNgramWeight/swipeModelWeight`;
LFM2.5 350M 0.5 / 0.95). On held-out public swipes it lifts first choice from 78.0 to 80.3% with sentence context and from 72.8 to 77.3% without
any. The commit waits for the answer on InputLogicHandler's thread as an `AdaptiveWait` of swipe answers plans (at most 60 ms; the context is
evaluated while the finger moves) and never replaces a committed word. Also: a long press and a word swipe exclude each other (`GestureGuard`), and a
swipe that runs on to the space bar is cut back to its last letter (`SwipeEnds.trimRunOn`). Details, numbers and the reasons for each choice:
docs/engine-swipe.md section 9.

## 51. Learned decision weights (rule version 13, schema 26, branch p2-learner)

*(Later: the learner's gamma statistics are versioned by the key decision's touch term and reset when it changes; estimates do not carry across versions. See section 69.)*

The word decision's weights (section 25: touch 1, n-gram 0.2, the user's own words 0.5, the model per profile, margin 0, the short-word margins
of section 44) and the key targets' gamma (section 47) were fitted on public text. A small learner on the phone estimates them from the user's own
outcomes, numbers only. It always learns (shadow); the switch `vb_learned_weights` (Vibeboard data screen, OFF by default) makes the learned values
decide: `CascadeLive.evaluate` and the logged mixture (`mixtureIndex`) call `CascadeRule.decide` with them, and `KeyPriors.fieldParams` builds the
decision function with the learned gamma. With the switch off, or while nothing has moved, the calls are exactly the old ones.

**What is learned, from which signal.** Word decision (`engine.learn.WordLearner`, one per language model, at most three): the n-gram weight, the
user-words weight, the model weight, the margin for a typed string the lexicon knows and for one it does not (three letters or more), and one shift of
the two short-word margins. A judged word is one whose final word is known and is the typed string or one of the candidates the model scored.
Its weight in the estimate: 1 when the user acted (restored, picked from the strip, retyped or edited later, taught on the review screen; the last is
the only label that does not depend on who acted); 0.25 when the word was simply kept AND what acted is what the default weights decide; 0 when it was
kept and what acted differs from the defaults. So a kept word, whose label favors whatever acted (an unnoticed error counts for it), can never speak
for a departure from the defaults; the bias that remains pulls toward the defaults, the safe side. Key targets (`GammaLearner`): every labeled tap
whose nearest competitor is within 8 nats of touch log-likelihood: the label's touch term and ln P minus the competitor's; weight 1 for gold and
pick tiers, 0.1 for plain and auto taps whose registered key is the one the default gamma prefers, else 0. The touch width is not a separate
parameter: the touch model already learns it, and the decisions depend only on the ratio of the prior's weight to it.

**Estimator.** A conditional logit (softmax over the typed string and the scored candidates; utilities = scale x (touch + weights x terms − class
margin)) learned online by adding each event's quadratic approximation at the current estimate (a Laplace / assumed-density step): the sums H (7x7)
and b (7) are sufficient for the penalized maximum, so no rows are kept. Estimate = argmax of the sums plus a Gaussian prior around the defaults
(worth 1,600 public words of information; the scale, which no decision depends on, is free), solved by a 7x7 elimination every 100 judged words.
Chosen over gradient steps on a buffer because it needs no step size, stores 56 numbers instead of rows, and forgets exactly by decay. Guards:
every weight in a band around its default (n-gram 0.05-0.6, user words 0.1-0.9, model default −0.2 to +0.35, margins −0.5 to 2, short shift −1 to
+1.5; gamma 0.25-0.8); nothing moves before 150 weighted events of which 100 (decayed) carry the user's own signal; the weights a decision uses move at
most 0.01 (margins 0.02) per 100 judged words toward the estimate; half-life 10,000 judged words (gamma 20,000 taps); a counterfactual monitor
on words where the user acted and the learned and default decisions differ falls back to the defaults and forgets when the learned side is behind by
more than 2·sqrt(discordant) (at least 8). Gamma: the likelihood's gamma is 1 for a calibrated touch model and prior; the default 0.5 is
deliberately below it, so the live gamma is 0.5 x the user's likelihood gamma (the same caution at the user's calibration).

**Stored** (files/vibeboard/learner.bin, encrypted with its own keys, readable only while the phone is unlocked; `collect.LearnerModel`): per model
block (key = a number derived from the model profile) the two default weights it started from and 75 numbers (H 49, b 7, estimate 7, applied 7,
evidence and signal weight, 6 counts, 2 monitor sums, fallbacks, 4 shadow counts: decisions the applied weights would change and whether the
final word was the learned, the default or neither); for gamma 15 numbers. No word, no candidate, no text, no time. Nothing is learned from a
private field ([Keep] and field class NORMAL). "Reset learned weights" (with a confirmation), "Forget everything I typed" and "Erase collected data"
delete it; the backup copy and the backup file carry it only when the learned-data backup is on. A lesson of the review screen is learned only while
its word is still in memory. The export (schema 26) has the values, estimates, defaults and counts.

**Simulated writers** (public text, the decoder and the model in the loop, 40,000 words x 5 seeds per writer; a writer's intended word is drawn from
the logit with its true weights; labels as on the phone: 3 % strip picks, 60 % of the acting rule's errors noticed, 5 % of the rest taught, the
others kept as committed; shadow = the defaults act, live = the learned weights act). Wrong words per 1,000 against the defaults in words
10,000-20,000 (oracle = the true weights in brackets), shadow / live: sloppy typist (touch weighs less: n-gram 0.33, model 0.75) −7.1 / −4.4
(−7.5 / −6.9); a writer the model predicts worse (model 0.25) −1.7 / −1.1 (−2.2 / −2.0); heavy slang (unknown-word margin 1.5, short +1) −0.4 /
−0.7 (−0.8 / −1.3); weights beyond the bands −18.7 / −18.4 (−26.6 / −25.9; the learned values stop at the band edges). A writer at the defaults:
+0.4 / +0.4, the worst seed in any window +2.0. Nothing moves in the first ~2,500 words (100 signals at the simulated 4 % signal rate). Gamma on
synthetic two-key taps (touch spread 0.8 / 1 / 1.3 / 1.7 x the touch model's): live gamma after 100,000 taps 0.35 / 0.47 / 0.73 / 0.80, key
errors per 1,000 taps +0.6 / +0.4 / −6.2 / −12.6 against 0.5 (a precise typist gets a more cautious prior: a little accuracy for fewer flips).

Tests: `engine.learn.DecisionLearnerTest` (recovery of a synthetic writer, bands, minimum evidence, shrinkage and rate, the kept-word rule, the
monitor, storage round trip, the learner's decision equals `CascadeRule.decide`, gamma), `collect.VbLearnerTest` (private fields, reset, backup
gating, numbers only, and 20,000 random decisions identical to the default mixture with the switch off).

## 52. Splits counted whoever makes them, and a tidy list (branch p2-tidy)

**Missing-space repair, investigated.** With the decoder acting (key targets, the model, every-word asking and personal hit regions on) the scorecard showed no "corr spacefix". Cause: the scorecard's kind of a correction came from `SpaceRepair.isSplit`, which knew only the splits of the repair that runs when the
keyboard's own autocorrection acts. With the decoder acting, its multi-word reading is part of its decision; the commit was counted as an ordinary decoder correction
(`sc.<arm>.corr.decoder`) and, apart from `spacefix.decoder_split.<kind>`, nowhere else. The splits were made, but readings with an omitted space (nothing tapped there) are almost never taken by the
user prior (`pOmitSpace` 0.001). A decoder split was also counted when the keyboard's own autocorrection did the splitting in HeliBoard-acting mode (a stale
decoder note): emulator, `spacefix.decoder_split.tap +1` next to `spacefix.split +2`. The personal space-bar edge (`engine_space_gained`) takes some space presses from letter keys, which
is a plausible, not a proven, reason why few slips become glued tokens.

Emulator (72b, synthetic glued strings, 9 strings: a space tap on b or n, 0.46 key heights low): decoder acting + key targets on / key targets
off / model imported: 7 of 9 split in every configuration (the three n-strings and "how/are" stay glued everywhere, as on 67b), `spacefix.decoder_split.tap +7`, scorecard
`corr.decoder +7` (model: +6, `corr.spacefix` +1). HeliBoard acting + key targets on: the same 7 split, `corr.hb +5`, `corr.spacefix +2`. So splits happen in the user's configuration;
they were only miscounted.

Changed: `SpaceRepair.noteDecoderSplit(typed, committed, bounds)` runs for every committed split of the acting decoder (whether or not a tuning event exists; only when the decoder
decided: `LiveDecoder.decidedFor`), counts `spacefix.decoder_split`, `.decoder_split.tap|omit|mixed`, `.decoder_split_3plus`, and makes `isSplit` true for the commit: the
scorecard's `corr.spacefix` counts every committed split, whoever made it; `restored.spacefix` counts the restores through the strip (`onRestore(typed, scorecard = true)`;
the Backspace revert is counted by the collector as before). `spacefix.split*` stays the repair of the keyboard's own autocorrection. New counter names only (no schema change).
The analysis script's scorecard section prints the new counters.

**Previous-word check off.** `PrevCheck.DEFAULT_ENABLED = false`: nothing is asked or recorded (no `prev_check` element) unless a build turns `PrevCheck.enabled` on; the code and
its tests stay (they turn it on).

**Timing entries of a private field.** The entries `keyboard_start` / `keyboard_show` seen right before the first private field after an ordinary one were the launcher's: between
two apps the launcher starts input with an editor that is no text field (input type 0), logged on the emulator (VbTiming, temporary build). `VbCollect.timeFieldStart` now skips
an editor of type TYPE_NULL as well as a private one.

**Start suggestions at a field start.** A field that starts empty, or restarts empty after a message was sent (the keyboard gets no selection update then, so nothing asked
for predictions and the strip stayed the start suggestions' hint), now asks for sentence-start suggestions like any other sentence start (`InputLogic.vbPredictAtFieldStart`,
called at the end of `LatinIME.onStartInputViewInternal` after the neutral strip is set); the hint gives way to the table's and the store's field starts, the user's own start
suggestions stay (`PredictController`). Nothing but the strip is touched (no strip update, no change to the text, the space state or the composing state). A test app that empties
and restarts its field: phase2a-82 shows the hint ("Tap"), this build [the] [see] [what]; one typed Space after the restart is one space.

Also in main since phase2a-79: each debug overlay names itself ("Debug overlay: hit cells, taps"; "Key-target overlay: ..."); checked on the emulator.

The field-start request is made with the model switched off for it (`VbPredict.onStripShown(..., atFieldStart = true)`): `PredictEnv.modelReady()` preloads an unloaded model, and the first version of the hook loaded it at the first field start after the import, outside a collected field, so acceptance step 6 saw no `llm_load` timing (phase2a-83: FAIL, 83b: PASS). A field start has no word before the cursor, so the model was never asked there anyway.

## 53. The learned offsets in the decision function (branch p2-keyshape)

The key-target decision function (section 47) takes its centers as the printed center plus the learned landing offset of the personal hit regions
(`HitEngine`, `OffsetBuilder`; `Snapshot.offsets`). The prior of a state is computed ahead for every key that may come next and kept; a kept or ahead
prior is published for its state as a NEW `Snapshot` object (`KeyPriors.adoptFor`), and that constructor call did not pass the offsets. So nearly every
state after the first one of a field was decided with the printed centers, while the decision without a prior (the personal hit regions) used the moved
cells: in the key-target view the dashed picture (the same touch with no prior) was the strongly warped one and the bold picture sat near the printed
grid. A state whose snapshot was computed directly (no kept prior of that state, or a decoder change since) did carry them, so the bold picture also
jumped between the two after a pause. Measured on a test device with synthetic offsets (top row 25 px down, middle 10, bottom row 35 px up, a few keys
30 px sideways): learned offsets present in 1 of 329 taps before, 329 of 329 after; the widest reach of the bold picture, median over pictures, 34 px
before and 56 px after.

Fix: `adoptFor` and the second finger's snapshot take the offsets from the table installed now (`HitEngine.tableFor`, null with the regions off), not
from the snapshot they are made from, which may be older or may have been made before the table existed. Tests: `KeyPriorOffsetsTest` (a snapshot
published from a prior computed ahead keeps the offsets; a kept prior takes the table installed now) and `KeyShapeTest` (with a uniform prior and the
same offsets the decision function and the hit regions give a different key to under 5 % of the pixels; without the offsets the function's picture is
the printed cells'). The decision rule is unchanged (rule version too).

What still differs with a uniform prior, on the same offsets: the hit regions are rectangles (a touch inside exactly one moved rectangle goes to its
key) and the function takes the nearest moved center, which is not the same where staggered rows meet (slanted borders), and the space bar is not a
moved rectangle in the function (only the regions move its top edge, and only where the setting for the bar's edge says so).

**After a cursor move (86b).** A tap inside the text moves the cursor. `onUpdateSelection` invalidated the prior (`VbCollect.userMovedCursor`) and the request that follows
(`vbKeyPriorAfterReset`) passed no word while one was composing, so none was asked for; the delayed resume of the word under the cursor
(`restartSuggestions` -> `composingRestarted` -> `KeyPriors.invalidate`) never asked either. The next key had no prior ("no prior for this state" in the
key-target view) until the key after it, however long the pause: on a test device 24 of 24 real taps after a cursor move (inside a word, at a word start,
between words; pauses 0.3 to 5 s) found none. Now both paths ask at once for the state at the new position: the letters before the cursor (the composing
word's prefix, or a word start) with the previous words there (`KeyPriors.stateAfterReset`); a word whose taps are not known is taken as tapped at the
key centers of the layout shown (`centreTaps`), and a prior computed earlier for the same state is taken again for the new state id. Tests:
`VbKeyPriorMoveTest`.

## 54. Shift only sets the case; hashtags; an absorbed space after a pick; the previous message as context in shadow (branch p2-shiftfix)

**Shift and Caps Lock (the bug).** With the text "yes, it " and nothing typed, pressing Shift changed which words the strip showed, not only their case.
Cause: `InputLogic.vbPredictAfterStrip` passed `getActualCapsMode(...) != OFF` as the request's "capitalize", i.e. the keyboard's shift state, which is on after
a manual Shift press, with Caps Lock and (automatically) at a sentence start. `PredictController` took that as "this is a sentence start": it asked the model
for the capitalized index (the model reads Truecased text, and the capitalized index maps the capitalized words, the sentence-start words such as "Does",
"The", "What") instead of the lower-case one. Reproduced on the emulator with the model imported: after "so " the strip was `the | you | it` with Shift off and
`You | The | What` with Shift pressed (phase2a-85 baseline build, twice); the n-gram-only strip was already right (case only, since p2-compound). Fix: the request
carries what the text asks for (`VbTyping.textAsksCapital(getCurrentAutoCapsState())`: the automatic capital of a sentence, line or field start with
auto-capitalization on, read from the text and the setting, never from the shift state), and `VbTyping.predictionsInCase` applies Shift (first letter) and Caps
Lock (all capitals) to every prediction strip the model or the table puts there, so the same words come in the same order in every state. A real sentence,
line or message start is still decided by `Boundary.at(text)` (the capitalized index, as before; a word typed with Shift held is committed capitalized as
before, Shift only changes how typed words are cased). A learned capital form ("GPU") is a form of the word, not another word: it never changes the set or the
order. Tests: `ShiftCaseTest`, `PredictControllerTest` (words and order equal with Shift off, on and locked; a sentence start keeps its start words).
Not changed: while a word is being typed with Shift held, the dictionary's mixed-case entries (a typed "Da" also finds "DA") still take a slot that lower-case
typing gives to another word; that is the keyboard's own rule for a typed capital, not the strip's.

**Hashtags.** A token that starts with `#` is handled like a handle, as a kind of its own (`Handles.kindOf`, `WordComposer.getVbHandleKind`): the `#` joins the
following letters (digits and `_` inside) into one token that is never autocorrected, split, given learned capitals or turned into a word; it is kept in the
personal store as `#` + name (`PersonalModel.HASHTAG_PREFIX`, outside the words' mass, from the second use, never in HeliBoard's history), corrected or
completed only toward other `#` tokens the user typed (`HandleCorrect` has one trie per kind), and an `@` token only toward `@` tokens. Left alone: `#` before
a digit (`#1`, `#42`), a `#` followed by a space (a Markdown heading), a `#` inside a word (`c#x`). Nothing is kept in private fields (the same gate as
handles). Counters `hashtags.kept|restored|corrected`. Tests: `VbHashtagTest`.

**Absorb a space typed after a pick (`vb_absorb_space_after_pick`, off by default).** A tapped suggestion inserts a real space (`vb_space_after_pick`); a
space typed by hand right after it is normally a second space (or, with double-space-period, a period). With the setting on, the first space typed directly after
a pick (nothing in between, the cursor not moved: `AutoSpace.PICK` is still armed) is swallowed and cancels the double-space countdown; the space state stays
weak, so a mark typed next still replaces the automatic space. With the setting off nothing changed (`VbSpaceAfterPickTest` unchanged and passing,
`VbAbsorbSpaceTest` states today's behavior). Counter `pick.space_absorbed`. Text correction screen, after "Real space after a tapped suggestion".

**The previous message as context, shadow comparison (`prevmsg.*`).** `PrevMessageShadow`: for one in `vb_shadow_sample_every` (4) of the prediction requests made
with a previous message in memory (`MessageMemory`, setting `vb_prev_message_context`, default on; never in private fields), the model's top three next words are
computed twice at its lowest priority (`LlmEngine.predictLow`, `Purpose.LOW`: only when nothing else waits, never loads the model, any request cancels it) with
and without the previous message; when the user commits the next word, the hits (top-1, top-3) with and without, and the discordant pairs for a paired interval,
are counted by place in the message (2nd, 3rd, 4th or later word) and by whether the previous message ended with `. ! ?`. Also per message whether a previous message was
available (`msgs`, `msgs_with_prev`). Counts only, the words are compared and forgotten in memory. Counter names and the analysis: docs/vibeboard-collect-schema.md,
`vibeboard_decoder_shadow_analysis.py --prevmsg` (section 19). Extra model time on the emulator (2 model threads, which answer in about 1.4 s there; every request sampled, ten synthetic messages, 49 compared next words): a sampled request costs about 0.38 s (with the previous message, the context is warm) and 1.16 s (without it, the context is rebuilt) of low-priority model time, about 1.5 s together, against 1.4 s for one live prediction request; sampled one in four, that is about 0.4 s per prediction request, and the next live request has to rebuild its context after a low-priority one. The shadow never delays a live request (it is canceled by any other); on the phone the times are a fraction of these. With so few messages the hit rates with and without agree (top-1 39.5 % both, top-3 55.3 % both): nothing can be said yet, the phone export decides.

**The key-target overlay (wording).** The dashed lines of the overlay are "your personal hit regions (used when no context is ready)" when those are on, else
"printed keys"; bold is "in effect now". Nothing in the decision path changed. (Why the dashed figure can exceed the bold one: with no prior the key detector uses
the personal hit regions, with a prior the single decision function with the protected core.)

**Learned capitals inside hyphen compounds.** Each side of a compound that `Compounds.parts` accepts is given its learned form (`LearnedCapitals.compoundFormFor`:
the same rule as a word alone, with its mixed-case rule, the "typed both ways" rule and the acronym plural): with `ZKQ` learned, `zkq-based` -> `ZKQ-based`,
`non-zkq` -> `non-ZKQ`, `zkq-to-zkq` -> `ZKQ-to-ZKQ`, `zkqs-based` -> `ZKQs-based`; a side not learned in capitals is untouched. It is a forced correction in both
modes (HeliBoard acting, decoder acting), so the sides of such a compound are not decided by the decoder's compound decision (a learned word alone is protected
the same way); the strip shows the forms on completions too (`showLearnedForms`). Restoring the typed string (tapping it, Backspace) counts as a lower-case use of
each learned side, as for a word alone (`observeSides`). Nothing is learned or applied in private fields (the same gates as the single words). Tests:
`LearnedCapitalsCompoundTest`, `VbLearnedCapitalsCompoundTest`.

**The model's next-word predictions switch.** There is one already: `vb_llm_predictions` ("Next-word suggestions from the model", Language model screen, default on).
Off: no prediction request and no prediction-only prefetch (`ModelKeyPriors.requested` is part of the request), the context prefetch of the correction decisions stays,
the strip shows the n-gram's and the personal store's predictions, and the previous-message shadow does not run (it starts from a prediction request).
`PredictGatingTest` covers it (no request, no low-priority request).

## 55. 123 and comma key widths (settings `vb_symbols_width`, `vb_comma_width`, branch p2-fieldfix-keys)

The left end of the bottom row mirrors the right: two sliders next to "Enter key width" (Settings, Preferences, "Vibeboard layout"), same scale as the
Enter slider (0..100 in steps of 10: 0 = 10% of the row, 50 = 12.5%, 100 = 15%). "123 key width" (`vb_symbols_width`, default 50) sets the 123 / abc key,
"Comma key width" (`vb_comma_width`, default 100) the comma key (on the letters page and the first symbols page; the e-mail and URL variants' "@" and "/"
key in the comma place too). The defaults are the mirror of the right side: 123 = Enter (12.5%), comma = the period key (15%, which has no setting). The
bottom row of a fresh install is therefore 0.125, 0.15, space 0.45, 0.15, 0.125 (it was 0.15, 0.1, space 0.475, 0.15, 0.125). The second symbols page has no
comma: abc takes the 123 width there, the space bar is 0.35 at the defaults. Nothing was stored before, so every install gets the new row until it moves a slider.

Applied in `KeyboardParser.getFunctionalKeysBySide` (`VbLayout.applyBottomKeyWidth`) for the Vibeboard functional layout only, so every variant that goes
through it follows: number row on or off, landscape and any width, the symbols pages, e-mail and URL, with the emoji and language keys. The space bar has a
variable width and takes the difference. At the widest settings the four keys use 0.6 and leave the bar 0.4; the optional language and emoji keys (0.1 each)
could take it to 0.2, so `VbLayout.keepSpaceUsable` shrinks 123, comma and Enter together (not below 10%) until the bar has `MIN_SPACE` = 0.25 of the row.

Hit data: the geometry signature is a hash over every key's center and size, so each width combination is its own signature and so its own stored profile; the
key-by-key pooling keeps what was learned for keys that did not move or change size. Changing the comma width moves the space bar's left end and the keys left of
it keep their data (letters, digits, 123, the period key, Enter); the comma key itself starts again; changing the 123 width does the same for 123 and comma. The
space bar is matched by row alone, as for the Enter slider. Neither key is alignable (no offsets) and neither is a candidate of the key-target rule. The symbols
pages have no letters, so they have no key-target data at all. Tests: `SideKeyWidthLayoutTest` (defaults, every combination of the three sliders on the
letters and symbols pages with the number row on and off, the clamp, pixels at three widths, signatures), `SideKeyProfileTest` (pooling).

## 56. The field is read from the live editor before the keyboard acts on it; a trace that shows the whole life cycle; settings search (branch p2-fieldfix)

**Backspace after returning to a field.** A phone trace showed a field start routine (selection, cursor updates, text reads) with no start callback before it, and then Backspace deleting one character at a time with no suggestions. Two causes were separated:
- *The missing callbacks were a trace artifact, reproduced.* The editor trace passes every entry through the privacy gate (`Keep.allowed`). A field the keyboard counts as private (no suggestions, no personalized learning, incognito) closes the gate; the next field's `onStartInput` and `onStartInputView` callbacks come before `VbCollect.startField` reopens it, so they were refused and the first kept entry was the first editor call. The trace now counts the refusals (`the entry `private-gap events=N` (section 59) on the next kept one).
- *The state the keyboard was left in is inferred, not reproduced.* A keyboard that believes the field is empty (cursor 0, nothing cached) while the editor holds text takes the stock branch of Backspace for "nothing before the cursor": `deleteSurroundingText(1, 0)`, one character, no composing word, no suggestions, and the same on a held key. A start that did not read the field live, or text the keyboard was not told about, leaves exactly this state; the writes also used the connection remembered from the last read instead of the one the system hands out now.

**Rule.** The keyboard never acts on a field with a state it did not read from a live connection. `InputLogic.mVbUnverified` is set when input finishes or starts and cleared when a start has read the field. While it is set, and on every Backspace key press while the keyboard believes there is no text before the cursor, the selection is read from the live editor (`RichInputConnection.vbLiveSelection`: `getExtractedText` without text, else the text before the cursor); when it differs from the belief, the caches are rebuilt from the editor and, on Backspace, the word at the cursor is resumed (word deletion on hold, suggestions). When the editor does not answer, the position is forgotten (Backspace is a plain key event, one character, no composing state assumed) and the check is repeated on up to three later keys. Writes (`sendKeyEvent`, `deleteTextBeforeCursor`, `setSelection`, `finishComposingText`) take the connection the system hands out at that moment.

**Editor trace (numbers only, as before).** New entries: `onBindInput`, `onUnbindInput`, `onWindowShown`, `onWindowHidden`, `onFinishInputView`, `subtype-changed` (a subtype change restarts the input logic with no start callback), `verify` (the check above), `write-sendKeyEvent` and `write-deleteSurroundingText` with `via=proxy|raw|none`. Every entry carries `life=` (b bound, i input started, v input view started, w window shown) and `ic=` (how often the connection handed out changed).

**Settings search.** The search indexed only the settings built by HeliBoard's own `create*Settings` functions; the Compose screens of Vibeboard (data, correction log, start suggestions, language model) build their rows directly and were not in the index, and a multi-word query could not match inside a title. `dev/vibeboard/settings/VbSearch.kt` lists every setting of those screens with title, summary and keywords; `SettingsContainer` includes them and matches multi-word queries. `VbSearchTest` reads the screens' sources and fails when a row shown there has no entry, when an entry points to a screen that does not show it, or to a route that does not exist.

## 57. Stray spaces: two tokens joined over a Space tap inside a word (setting `vb_repair_stray_spaces`, branch p2-strayspace)

A fast two-thumb typist sometimes produces a Space inside a word: a thumb brushes the bar between two letters ("hel lo"), or the tap meant for a
bottom-row letter (c v b n m) lands on the bar ("thi g" for "thing"). It is the mirror of the missing space (section "One to four words in one
search"), and it is treated the same way: a Space tap is a noisy tap like any other, which may have been meant as a Space, as a neighboring letter,
or not at all.

**The hypothesis.** When the token after the Space ends (Space or punctuation), `Decoder.decodeJoin` compares, with the score of every other decision
(language model + alpha x touch), the two tokens right before the cursor:

* as two words: each token decoded on its own (one word, its own corrections; its best three readings, the committed or decided string and the typed
  string among them), the second after the first in the n-gram, plus the bar's touch density at the Space tap and ln(1 - p) for "the Space was meant";
* as one word over all the taps, searched in the same trie beam as any token, where the Space tap is either a tap of a letter (that letter's touch
  density at the tap: a tap just below the bar's top edge in the column of n is a plausible n, one in the middle of the bar is not) or a tap not meant
  at all: `DecoderParams.pStraySpace` (p, default 0.001, a generic round value) and the bar's density, the prior counted once like a language-model
  term (it is not scaled by alpha). The stray tap is not one of the word's edits; spelling and swap moves do not use it.

If the best one-word reading leads by more than `DecoderParams.joinMargin` (5 nats), the previous token, its Space and the word are replaced by the
joined word, like an autocorrection, whichever corrector acts (the decoder, or HeliBoard's own with the decoder in shadow). The case follows the first
token (a capital at a sentence start stays; two all-capital tokens give an all-capital word). The join concerns only the two tokens before the
cursor: nothing pays off only if an error is left standing for several words.

**Where it runs.** `dev.vibeboard.shadow.StrayJoin` decodes off the main thread after every input event (the pattern of the missing-space repair) when
the token before the composing word is joinable (`Collector.previousForJoin`: committed by a Space tap, nothing committed since, one known tap per letter
a-z, not re-opened or edited) and the composing word is letters only, not a handle, not resumed, cursor at its end. The commit only reads the result
(none ready: nothing joined, counter `not_ready`) and checks that the editor's text in front of the word ends with the first token and one Space.
Numbers, `@`/`#` tokens, hyphenated tokens and digits are never joined (they are not eligible); a token the user's dictionaries know is scored with
its stored frequency like any typed string (`literalLp`), and a word of the user's dictionaries can be the joined word (user-word trie). Nothing is
learned from a join; learned corrections are not consulted (a join is not a correction of one typed string). A split (two or more words read from one
token) and a join never apply to the same commit: a token whose own decision is several words is not joined.

**Undo.** As for a split: Backspace removes the Space after the joined word and re-opens it; the strip shows the word and the two tokens as typed
(`WordMemory`: the entry's typed string is "hel lo"); picking them restores the text, counts `strayspace.restored` and blocks that pair for the
session (memory only). The HeliBoard Backspace revert (off by default) is disabled for a join, because it would restore only the second token.

**Backspace over a stray Space.** If the user sees the stray Space and deletes it at once, HeliBoard re-opens the first token and the next letters
extend it. Before this section the collector published no taps for a re-opened word, so the decoder never decided it (reason RESUMED) and the
keyboard's own corrector did. Now a re-opened word into which letters were typed, with every tap known, is one token of taps again: the decoder
decides "hel" + "lo" as one word from all five taps. Unchanged re-opened words stay the keyboard's. If the fragment had been corrected at the stray Space ("hel" -> "he'll"), the
re-opened word is that correction; the first letter typed at its end then sets the word back to the string that was typed, with its taps
(`WordMemory.continueTyped`, `Collector.resumedAsTyped`), and the letter follows it: "hel" + "lo" again, decided as one word at its real end, in both
modes. On the emulator (build phase2a-90) Backspace over the stray Space after "hel" gave "he'lllo" four times out of four: the correction was resumed
and extended. This applies only with the setting on; a corrected word re-opened and left as it stands is unchanged.

**A fragment left as typed.** The first plan held back a correction of a fragment that begins likely words (`Decoder.decode(fragment = true)` adds
p x the best unigram below the fragment to the typed string's probability). In the simulation below it changed few stray pairs (the join already
compares against every reading of the first token, so a corrected fragment is joined just as well) and moved ordinary words: total words wrong
37.44 -> 37.71 (formal) and 44.13 -> 44.38 (casual) per 1000 words with it. It is built but off (`fragment` defaults to false).

**A Space tap that was the word's last letter.** The most common stray tap in the first measurements was the LAST letter of a word (meant for n,
landing just below the bar's top edge), followed by the user's own Space: "whe" + bar + Space. At that second Space, before the double-space period
acts, `Decoder.decodeLetterEnd` compares the token followed by two Spaces both meant (the bar's density at the first tap and
`DecoderParams.pDoubleSpace` 0.0005) with ONE word over the token's taps and the first Space tap read as a letter (that letter's density), followed by
one Space; the second tap is in both and cancels. A lead above `endMargin` (5) gives "when " (the word and one Space, cased like the token); the strip
restores the token after Backspace re-opens the word (`WordMemory.rememberCorrection`), and the token is then blocked for the session. Counters
`strayspace.end_checked`, `strayspace.end_joined`, `strayspace.end_restored`; scorecard `corr.strayspace`. A word whose last letter is a key
decision (key targets) is a letter tap and never reaches this reading: nothing is counted twice.
Simulation (public text, 32k words formal + 32k casual; the last letter c v b n m of 15% of such words drawn on the bar, the user's Space after it in
half of them; every sentence end also typed with two Spaces on the bar): recovered 56% [50-63] formal / 36% [29-43] casual of those word ends; the
word-end reading fired on 1 of 5,666 sentence ends typed with two Spaces (and on 0 of 8,403 in a second run at a stricter setting). The prior is the
lever: 0.05 recovers 21% / 11%; 0.00005 recovers about 60% / 45% but fires on 0.06% of sentence ends. When no second Space follows and the next word is typed at once ("whe" + bar +
"you"), the reading needs the tap as a letter AND an omitted Space; carried as several words in the join's search (`DecoderParams.joinSplit`) it
recovered 2-3% at the join's margin, so it is off.

**Timing.** No timing term: the few labeled stray taps available came at ordinary intervals. A thumb roll (the bar touched while another finger is
down) is a candidate signal for a later version.

**Evidence** (engine-eval `EvalMain stray`, StrayEval.kt; public text, formal and casual, 8 x 8,000 words each, the phone's live parameters, n-gram;
strays injected into 1% + 1% of words: a bottom-row letter's tap drawn on the bar, or an extra bar tap between two letters drawn just below the bar's
edge in a bottom-row letter's column; 5% of sentences get a real two-word pair whose letters make a word, "a way", "can not", "for got", ...):

| p = 0.001, margin 5 | formal | casual |
|---|---|---|
| stray pairs recovered (joined into the intended word) | 73.5% [70.5-76.2] | 63.6% [60.2-66.9] |
| joined into another word | 7 of 924 | 29 of 794 |
| false joins of ordinary pairs, per 1000 words | 0.078 (5 in 64,485) | 0.124 (8 in 64,691) |
| deliberately typed look-alike pairs joined | 3.4% (7/206) | 1.3% (4/313) |

The false joins include pairs that are errors of the corpus itself ("her e", "us e", "co nfused") and single letters left by its apostrophe
stripping; the rest are names and rare compounds ("cam pos", "junk yard"). Other error classes: sentences without a stray change only by the false joins.
Margins 4 / 6 give 77 / 71% (formal) and 68 / 59% (casual) recovered at 0.093 / 0.031 and 0.201 / 0.077 false joins per 1000 words; p = 0.0003 or 0.003
move the same curve. With strays drawn anywhere on the bar instead of near its edge, recovery is 76% / 67% at margin 5. A join costs about 2 ms on
the build machine (three decodes), off the main thread.

**Counters** (no schema change): `strayspace.checked` (pairs with a result at the commit), `strayspace.joined` and `strayspace.joined.removed` /
`.letter` / `.other` (the Space tap read as not meant, as a letter, or the joined word has other corrections too), `strayspace.restored`,
`strayspace.not_ready`, `strayspace.blocked`; scorecard `corr.strayspace` and `restored.strayspace` (correction kind 5); timing stage `stray_join`.
RULE_VERSION is bumped (a new decision).
## 58. One touch model everywhere: two widths, the space bar's edge inside the function, no context = context term zero (branch p2-onefield)

**What changed.** The decision function of Protected and Free ([TapField], section 47) keeps one Gaussian shape for every key, but the shape now has a
width across (`sigma`) and one up and down (`sigmaY`) instead of one width for both: `log p(x | k) = -dx^2 / (2 sigma^2) - dy^2 / (2 sigmaY^2)`
around the key's learned center (printed center + the hit regions' offset; the space bar a horizontal segment as before). Both widths come from the
touch model the keyboard already fits from the collector's statistics: `TapField.sharedSigmas` = the root mean of the letters' horizontal and
vertical variances (`TouchModel` per-key `Cov2.a`, `Cov2.d`, which come from the cells' second moments that were stored before this change). No new
statistic is stored.

The space bar's learned top edge ([SpaceEdge], the hit regions' move per letter column, section on the movable edge) is now part of the bar's touch
term instead of a rule outside the function: on the printed center line of each letter above the bar the bar's term gets the constant that puts the
border between the bar and that letter, with no prior, at the moved edge; between those lines the constant is interpolated linearly, zero at the
outer sides of the outermost columns. With a prior the edge slides with the two keys' prior terms like every other border. The term only ever adds
to the bar: where the function's own border is already above the learned edge (a letter that lands high moves its center up and the border with it)
nothing changes.

**No context.** In Protected and Free, a touch with no prior in play (none computed yet for the state, a second finger without one, a field where
the machinery is off such as a password field) is decided by the same function with the context term zero (`KeyPriors.zeroField`), not by the
personal hit regions: the map no longer jumps between two models when a prior arrives or goes (with a flat prior the function decides every pixel as
without context: KeyZeroFieldTest). The no-context function is built on the prior's thread from the touch model of the last prior computed for the
layout in this process; until there is one (the keyboard process started in a password field) the hit regions decide. "Erase collected data"
drops that touch model (`KeyPriors.forget`). The key-target view's "static" map and the moving labels use the same function.
Off is unchanged: the personal hit regions, pixel for pixel (KeyZeroFieldTest).

**Why not per-key shapes.** The comparison of touch models on recorded taps (fit on earlier taps, test on later ones, plus 5-fold; wrong keys and
held-out log-likelihood, with and without a letter-bigram context term whose weight was fitted per touch model) found: per-key covariances
(shrunk toward the pooled one, with the log-determinant) and per row-and-hand covariances raise the touch log-likelihood but do not reduce wrong keys
on LATER taps, with or without context, and they cost the space bar (a bottom-row letter with a tall spread takes Space taps); a rectangle-like
likelihood (flat inside the moved cell, Gaussian outside) fits best with no flat part at all, i.e. it is the Gaussian with two widths; the two-width
Gaussian is a small gain, the space bar's edge inside the function a larger one (Space taps the bare function gave to letters). Equal shapes also keep
every border a straight line or a parabola, so the guards below are cheap. The numbers stay out of this repository (they are the user's).

**Guards.** `sigmaY` within `TapFieldParams.maxAxisRatio` = 1.5 of `sigma` (both within 0.15..0.35 pitch as before); the edge at most 0.3 pitch up,
never down, never closer than a quarter pitch below the letter's learned center. Tests (OneFieldTest, standard geometry, synthetic numbers): the fast
decision equals the definition (400k points); with equal widths and no edge it is exactly the earlier function (200k points); every key keeps its
own learned center with no prior (offsets up to 0.3 pitch: asserted; up to 0.5: counted, none lost); the bar never vanishes in Free; with no prior
the border is at the moved edge on the letter's center line; region maps (2 px grid) under random, adversarial (one key 95 %) and no priors: no
island or thin region beyond crumbs of at most 12 cells; three of 240 maps have a crumb of 4-9 cells at the corner where Shift or Backspace meets
two letters that the earlier function did not have on the same map (the same corners where section 47 found its crumbs of up to 3 cells).
A per-column constant (steps at the column sides) was tried first and cut pieces off the letters there; the interpolation fixed it.

**Simulation.** `EvalMain keyprior` takes `axes=1` (two widths), `edge=1` (the static base's space edge inside the function, as a move per column)
and `zero=1` (no context term) on a `field=` system, and `typist=iso` (a typist who lands at the printed centers with one spread: where the earlier
one-width assumption is exact). RULE_VERSION 15.

**The model's letter prior at a field start.** The model's letter table for the key targets ("Key targets use the language model") is read from the
next-word prediction request after a space. At a field start (no word before the cursor) the prediction controller asks the model nothing (the strip
keeps HeliBoard's, section 44), so the first word of every field had no model prior. There the controller now makes a key-table-only request
(`PredictEnv.submitKeyTable`: the boundary distribution of the empty context, or of the previous message when that is the context; nothing reaches
the strip). Words resumed after a cursor move into a word still have none (no boundary request), as before.

## 59. A failed read after a tap is read again; the editor trace in private fields (branch p2-fieldfix, phase2a-87b)

**What the user saw.** In the search field of a chat app (no-suggestions field, search action; the keyboard suggests there anyway, section 43): type, press the search action (the app hides the keyboard), tap in the middle of the text, hold Backspace: one character at a time, no suggestions, until a letter is typed. The editor trace of section 56 was empty for the whole episode because the field is private (nothing is kept from it, `Keep`).

**Cause (reproduced with a test app that has the same input type 0x80001 and imeOptions 0xe000003, a search action that hides the keyboard and a touch that shows it).** When the editor does not answer the keyboard's read of the text after the tap (a busy app: null), the cursor is unknown (`reload-failed`, `no-resume:cursor-unknown`): no word is resumed, so no suggestions, and Backspace is a plain key event per character. The only retries were five that run within a few milliseconds of each other (an editor busy for longer fails them all); after a move reported by `onUpdateSelection` there was no retry at all, and a key press tried once per reported selection. The state ended with the first typed letter. Not tied to the search field: any field where a read fails after a cursor move.

**Fix.** (1) After the immediate retries, slower ones follow (`UIHandler.postResetCachesSlow`: 150, 300, 600, 1000, 1500, 2000, 3000, 4000 ms), also after a failed read on `onUpdateSelection`; the first success resumes the word at the cursor. (2) Every key press and every Backspace repeat tries the read again (`vbRelearnCursor`), with a growing pause after each failure (250 ms doubling to 4 s), so a hold goes over to word deletion as soon as the editor answers again. (3) While the editor never answers the behavior is unchanged: plain key events, no composing state, no position assumed. Trace entry `retry-slow step=N`.

**Editor trace in private fields.** New switch `vb_debug_trace_private` (Vibeboard data, next to the editor trace switch; off by default; effective only while the editor trace is on; turning it on asks for confirmation in a dialog that says what it does). With it on, entries from fields that are private for the keyboard (incognito, no personalized learning, no suggestions) are recorded: names of calls, timings, lengths and cursor numbers, never text, no fingerprints (`res=[len=N]`, `cache=N` without `/hash`), each entry marked `priv=1`. Password (including visible and web), e-mail and address fields, the keyboard's own app and the lock screen are never recorded, whatever the switch says. With it off nothing is recorded from a private field (not even its package name); the first entry after it is `cb=private-gap args=[events=N]`, so a trace says why it is empty. The `dropped=` field of section 56 is replaced by that entry. Tests `VbTracePrivateTest`, `VbCursorRetryTest`; the switch has a search entry (`VbSearchTest`).

## 60. Key shapes: the borders of the key regions as line work

The key-target overlay (setting "Show key targets (debug)") used to draw the regions in effect from a pixel map: every pixel of the keyboard
sampled through the real decision (`KeyDetector.vbDecideAt`), then refined pixel by pixel next to a change. Exact, but about 0.7 s per picture
on the emulator (about 0.1 s on a phone), on a low-priority thread, so the lines trailed behind the key labels, which move at once.

**Fast path.** `RegionBorders` (engine, `decode/RegionBorders.kt`) computes the borders as polylines from the decision function alone: it is
given `decide(x, y) -> label` and knows nothing of its formula, so it stays correct when the function changes (a slip tail on the touch
term, a different prior). Method: a border is followed like a contour. Seeds come from rays from every key's center (gallop to the first
change of label, then bisection to 1 px). Each step goes along the tangent (taken over a baseline of about 24 px); the point is put back on
the border by looking at the two labels on either side of the predicted point (two calls accept a straight border; otherwise bisection in a
bracket that grows with the step); the step doubles while the border is straight and halves where it bends. A step that no longer shows the
same two labels, down to 1 px, is the end of the border: a ring of eight points round the end names the labels there, every other pair of labels it
shows starts a border from that junction (its direction from a second ring point further out), and the junction is remembered so that later
borders stop on it at once. A last pass puts the ends of the lines that meet at a junction on the least-squares intersection of their last
stretches. Every segment of 10 px or more is checked at its midpoint and split where the border is more than 0.6 px off the chord. A coarse
grid (32 px) of the function is the net under all of this: two neighbors that differ for a wanted pair of labels with no line of that pair near
get their border traced too. Borders between two function keys are not wanted (the overlay never drew them).

**Self-check, fallback.** After each trace `RegionBorders.verify` takes 60 random short segments whose ends the function decides differently and
requires a drawn line to cross each (about 120 more calls). If the trace hit a limit or fails the check, the debug overlay falls back to the pixel-exact
picture (`KeyViz.render`, kept as the reference and as the debug setting "Key-target view: pixel-exact picture"); the key shapes draw nothing.

**Drawing.** The result is cached per snapshot as `Path`s; `onDraw` only draws the paths (the picture is rebuilt on the render thread when
the state changes, at normal priority). The overlay keeps its meaning: bold lines in effect, dashed the comparison, a text line (as a small
bitmap). The user setting "Show key shapes" (`vb_show_key_shapes`, off by default, effective only with Key targets Protected or Free) draws
only the borders in effect as thin lines in the theme's text color (about 40 % alpha; HeliBoard has no separate key-border color), no
text, no dashes, no fill; nothing is stored or exported; private fields draw as anywhere else; where the machinery is off nothing is drawn.

**Tests.** `RegionBordersTest` (engine): the lines against the pixel-exact map of the real `TapField` on the phone-like layout (1080 x 717) and
three others (squat rows, four rows without digits, a tablet), both modes, no prior, uniform, random and adversarial priors, with and without
learned offsets and a moved space edge: every exact border pixel within 2 px of a line and every line point within 2 px of an exact border
pixel for all but 0.007 % of the border pixels (24 of 112 maps have a few pixels beyond 2 px, at junctions of tiny regions; the worst map is 6.3 px,
a few pixels of a border at the right edge of a layout), no region of 25 px or more missed. `KeyVizTest` repeats the comparison through the real

Smooth lines (branch p2-smoothshapes). The first version joined the traced points, which sit on whole pixels (the decision is only asked at integer touch positions), so each point is off the true border by up to about half a pixel at random, and thinning at 0.35 px kept that noise as small kinks; ring-found junction ends (about 2 px off) made the corners untidy. Now `RegionBorders.fit` cuts every traced line into the fewest runs that each lie within 1.1 px (and 0.5 px RMS) of one straight line (total least squares), and draws a run as one exact segment on that line; neighboring runs meet at the intersection of their lines when it is within 1.6 px of the traced corner, else at the traced vertex (sharp) or the mean projection (gentle); short stubs (under 12 px) are left as traced; junction ends are solved as the least-squares common point of the fitted end lines (moves of at most 2 px). The drawing (`LineArt.curve`) is a cubic through the vertices with the mean tangent, so collinear vertices stay straight, gentle bends are smooth and corners (turns over 35 degrees) stay crisp; strokes are 0.6 dp wide, anti-aliased, round joins and caps, on the canvas at display resolution. The same lines serve the debug overlay. Calls of the decision function are unchanged. "Glide between key shapes" (off by default, with Show key shapes) blends the previous lines into the new ones (`LineArt.blend`, 24 samples per line, about 90 ms, replaced at once by a newer state); it never touches the key decision or the labels. Debug: the hidden setting vb_shape_legacy traces with the former thinning on the same build.

`KeyDetector.vbDecideAt` with personal regions, priors and the printed cells on the app's keyboard.

## 61. A view restart without an input restart works from what the editor reported (branch p2-viewrestart, phase2a-93)

Symptom: in a single-line field with the no-suggestions flag whose search action hides the keyboard without clearing focus, typing two words,
pressing the action, tapping into the middle of the text and holding Backspace deleted one character at a time with no suggestions, until a
letter was typed. The editor trace (private-field switch on) showed the keyboard's belief "cursor 0, cache empty" while the editor had just
answered 8 characters before the cursor.

Cause, four links:
1. The view was shown again without a new input (`onStartInputView(restarting=false)` and no `onStartInput`), so the EditorInfo still held the
   selection from the focus time (an empty field: 0). The start reset the caches from it. The tap's selection update, which arrived while the view
   was hidden, had been dropped (`onUpdateSelection` only acts on a shown view).
2. The reload after that reset cut the text it read to the believed position (`vbCapToCursor`, meant for editors that answer with text from before
   our deletions) and so cached nothing; the stock fix-up for a lying initial position (`tryFixIncorrectCursorPosition`) read the text before the
   cursor through the cache, found it empty, and let the position 0 stand over 8 characters.
3. `isBelatedExpectedUpdate` accepted any cursor update lying between the old position and the believed one as an echo of our own typing, whatever
   the time since our last write, and also updates that did not move the cursor at all. Every later update of the editor (8, then 7, 6, ...) was dropped.
4. `vbVerifyAgainstEditor` returned early whenever a word was composing, and a word composing over a believed empty field is the contradiction itself
   (the word had been resumed at the wrong place: region 0..3 instead of 5..11).

Fix:
- `RichInputConnection.vbNoteHiddenSelection` keeps the newest selection reported while the view is hidden (forgotten at a real `onStartInput` and
  at `onFinishInputView`); the view start uses it (`vbStartSelection`) instead of the EditorInfo's.
- `tryFixIncorrectCursorPosition` reads the live editor and rebuilds position and cache from that text ("cursor-corrected" in the trace). A read that
  contradicts the belief corrects the belief, not the other way round.
- An update counts as an echo of our own writes only within 1.5 s of a write of ours and only if it moves the cursor (`vbWrote`, `VB_ECHO_WINDOW_MS`).
- The Backspace check also runs when a word is composing and the keyboard believes there is no text before the cursor, and acts on what it reads.
Tests: `VbViewRestartTest` (7 tests, all failing before). Existing tests for fast typing against lagging editors (`VbAsyncEditorTest`,
`VbCursorRetryTest`, `VbFieldReturnTest`) are unchanged and pass.

## 62. Slips: the evidence one tap gives against a neighboring key saturates (branch p2-sliptail, rule version 16)

**Why.** The touch term of the decoder is a Gaussian per key (with a 4 % wide component) and that of the tap decision a Gaussian with two
widths (section 58). A tap at the center of one key then counts 8 to 11 nats against the neighboring key at the usual widths (0.2 to 0.24 of a key), so
replacing a typed word by another word that differs in one such letter needs the language models to prefer it by a factor of thousands to hundreds of
thousands. Typing on a phone has slips: taps that land squarely on the wrong key. A Gaussian calls them nearly impossible; the decision weights were fitted on
simulated typists whose taps were drawn from that same Gaussian, so the simulation could not see the cost.

**The model.** `TouchModel` gains a slip share `slip` (`FitOptions.slip`): a share `slip` of the taps aimed at a letter lands on an adjacent letter
(`TapField.adjacent`: cells that share a border), drawn from that letter's core Gaussian; the neighbors share it by direction weights (same row, row
above, row below; generic: all alike), normalized over the neighbors the letter has. Only letters slip, and only onto letters: a letter tap landing on
the space bar is the stray-space case of section 57, a Space tap landing on a letter the hidden-space case of the segmentation, each with its own prior. So at a
letter's center an adjacent letter's density never falls below about `slip x share` times the letter's own, and the evidence of one tap against it is
at most about `ln(1 / (slip x share))`. With `slip = 0` the model is the one before, value for value and random draw for random draw (tests).
The decoder (`Decoder`, including the segmentation and the stray-space join, which call the same densities) uses it unchanged. The tap decision
(`TapField`, parameter `slip`) uses the same mixture with its shared widths; `KeyPriors.buildField` passes the touch model's share. It is kept at most
`TapField.MAX_SLIP` = 0.015 there: an adjacent letter's term at a key's center then stays at least 4.9 nats below the key's own, above the widest gap the
context term can open (Free: 0.5 x ln 10^4 = 4.6), so no context takes a key's own center (test with random and extreme priors). Without context the
map hardly moves (fewer than 0.2 % of points change key at the largest share).

**The share.** Generic `ShadowTouch.SLIP` = 0.01, chosen on public text (below). The user's share comes from the tap sample the collector already keeps
(`ShadowTouch.userSlip`, no new stored data): labeled letter taps that landed in the central half of an adjacent letter's cell, over all labeled letter
taps, shrunk toward the generic share with 3,000 pseudo-taps, never below the generic share (labels see only the slips that were corrected or fixed by
hand) and at most twice it. With the collected data erased it is the generic share.

**Refit with the model in the loop** (:engine-eval `tdump`, `TailDump.kt`: one decoder per assumed slip share 0 / 0.003 / 0.01 / 0.02 / 0.04, the model
scoring the union of their top-4 sets; `slip=` gives the simulated typist slips, `rwinject=` forces real-word slips; public text, own-style and casual,
dev split for fitting, test split for the numbers below; typists: no slips, 0.3 % and 1.5 % of letter taps; 2,500-word shards, 3 own + 3 casual test
shards per typist = 14,600 words of ordinary text, 2 casual shards with must-stay short strings injected (`shortinject=0.5`), 3 own shards with 8 % of words
given a forced real-word slip).

* The assumed share matters more than the weights. Refitting the n-gram and model weights, the margin and the short-word margins on the dev split for each
  assumed share gained at most 0.06 points over the weights of today, within noise, and a fit on all typists together cost must-stay strings; so the weights
  stay. Words wrong on the dev split (typist 0.3 %, first model, weights of today): assumed share 0: 2.98 %, 0.003: 2.85 %, 0.01: 2.81 %, 0.02: 2.86 %,
  0.04: 2.92 %; the second model 2.84 / 2.72 / 2.70 / 2.77 / 2.84 %. A share of 0.01 is the minimum for both.
* With share 0.01 and margin 0 the small model changes 4 to 6 more must-stay strings (of about 245) for the typists with few slips; a margin of 0.5 removes
  that and also brings the number of real words wrongly replaced below today's. Shipped: share 0.01, margin 0.5, weights and short margins unchanged.

Changes against today on the test split (words; "repl." = intended real words wrongly replaced, net; "rw" = real-word errors repaired, net; first model /
second model):

| typist | ordinary text: words wrong | repl. | rw | non-word repaired | must-stay set: words wrong, must-stay changed (+/-) | forced real-word slips: rw (+/-), repl. |
|---|---|---|---|---|---|---|
| no slips | -6 / +6 | -6 / -7 | -1 / -3 | 0 / -10 | -1, +2-2 / 0, +4-4 | +49-1, 0 / (not tabulated) |
| 0.3 % | -20 / -13 | -4 / -2 | -1 / -4 | +16 / +14 | -4, +1-2 / -4, +3-4 | +34-4, +2 / +35-0, +1 |
| 1.5 % | -108 / -107 | -4 / -3 | +9 / +7 | +84 / +85 | -49 / -33 | (as 0.3 %) |

Of the real-word errors in the forced set (350 per typist) the first model repaired 51 % before and 59 % now (0.3 %: 34 more, 4 lost, against 2 more
wrong replacements in the same 7,300 words: about 15 repairs per wrong replacement); on ordinary text the net count of wrong replacements falls for every typist and both models. Most of the gain on
ordinary text is non-word repairs: deep slips whose correction the Gaussian used to veto.

The third known model (SmolLM2 135M Q4_K_M) keeps the weights of the 8-bit file (0.22 / 0.58): with them and share 0.01, margin 0.5, its ordinary-text
words wrong change by +2 / -3 / -91 (typists none / 0.3 % / 1.5 %) and must-stay strings are unchanged on balance; a refit for it (0.3 / 0.6) gained more
on ordinary text (-18 / -32 / -121) but changed 9 to 10 more must-stay strings of about 245, so it was not taken.

**What changed.** `TouchModel` / `FitOptions` slip share and directions, `TouchModel.slipNeighbours`, `withSlip`; `TapField` parameter `slip` (at most
`MAX_SLIP`); `ShadowTouch.SLIP` 0.01 and `userSlip`; `KeyPriors.buildField` passes the share; `CascadeRule.MIX_MARGIN` 0 -> 0.5; rule version bumped. A
setting for how bold corrections are was not built: the share and the margin trade repairs against must-stay strings in the same direction for every
typist, and the custom mixture weights (section 49) already allow experiments.

**Counters.** `decoder.word_to_word`: the decoder (live) replaced a typed string the keyboard's dictionary knows by another word (not by case or apostrophe
only); `decoder.word_to_word.restored`: the user restored such a word. Counted through the tuning log, which refuses private fields; the strings are not kept.

## 63. Posture: two thumbs, the right thumb only, the left thumb only (branch p2-posture, schema 28)

**Why.** One touch model for every way of holding the phone averages two different typists: with one thumb the far half of the keyboard is
reached at a stretch, so the landing points there move and spread. The plan's posture mixture is built here as a detector that runs per tap, the
per-posture centers it allows, a shadow that measures what they would change, and a calibration the user may run. A switch
(`vb_posture_touch`, off by default) lets the posture's centers decide.

**The detector** (`engine/.../decode/Posture.kt`, `PostureDetector`): a hidden Markov filter over {two thumbs, right only, left only}, updated
at every tap on the collector's thread (a few multiplications; about a microsecond). The prior is sticky: before a tap inside a word the posture
changes with probability 0.002, before the first tap of a word 0.03, after a pause of 3 s or more 0.3, each time toward the base shares (generic
0.8 / 0.1 / 0.1, then the long-run average of the user's own posterior). Evidence per tap:
- *Timing across the halves.* One thumb must travel: the time between two taps grows with the distance between them (a movement law of the
  Fitts kind, ln t ~ N(a1 + b1 log2(1 + D), s1^2), D in key pitches). Two thumbs make a pair on different halves fast whatever the distance
  (the other thumb was waiting near its key): ln t ~ N(a2, s2^2). A pair on different halves adds the log ratio of the two (capped at 4 nats).
  Same-half pairs are made by one thumb in every posture: no evidence, but they teach the movement law. Pairs more than 1 s apart are ignored.
- *Rollover.* Two touches down at once across the halves: impossible for one thumb (generic rates 5 % of two-thumb cross pairs, 0.3 %
  for one thumb as a sensor allowance).
- *The touch ellipse's angle.* A thumb reaching across keeps its own angle. The detector learns the angle histogram of each half (12 bins)
  from taps it attributes to two thumbs; a tap on the far half then adds half the log ratio of the other half's histogram to its own (capped
  at 2 nats) to the posture whose single thumb belongs to the other half. Until 100 taps per half are learned there is no such evidence: the
  detector then tells one thumb from two but not which thumb (right and left keep their base ratio).
- *A swipe gesture.* One-handed typing is more often swiped: a committed swipe multiplies the odds of one thumb by 3 and starts a new word.

Everything it learns are sums (movement law, cross-half law, rollover rate, two angle histograms, summed posterior: `PostureLearned`, 38
numbers), stored as `touch.posture_model` behind Keep. Generic starting values: a1 = ln 120 ms, b1 = 0.25, s1 = 0.35; a2 = ln 120 ms, s2 =
0.5. On synthetic sequences (PostureTest: a generic typist with mirrored thumb angles) two-thumb typing is decided as one thumb on at most
0.5 % of taps, a change to one thumb is found within 25 taps (a few words) and the thumb is right on at least 150 of the next 160 taps.

**The posture's centers** (`PostureCentres`, `VbPosture.tableFor`): the labeled taps' landing sums are kept per profile, posture and key,
weighted by the posterior at the tap (`touch.posture`, the same kind of numbers as the touch cells). A posture's center of a key is the pooled
center (today's learned center) plus the posture's mean difference from it, shrunk twice: per group (same row, same half) with 20 taps of zero,
then per key toward the group's difference with 8 taps; capped like the pooled centers (half the key's smaller side). A posture with few taps is
today's model; it moves only as far as its own taps show. Widths stay shared: a per-posture width would need labeled data to be trusted.

**The decision** (switch on, key targets Protected or Free with the personal hit regions): the posterior after the previous tap decides which
centers the next touch uses: a one-thumb posture when its posterior is at least 0.6, else the pooled centers. Two thumbs therefore use exactly
today's function, whatever the switch; a posterior-weighted mixture of the three Gaussians was compared with this rule in simulation and gave the
same decisions within noise, so the simpler rule ships. `KeyPriors.Snapshot.field` and `zeroField` take the posture's table from
`VbPosture.decidingTable` (null: unchanged); with the switch off nothing changes (PostureStoreTest).

**Shadow** (counters, no schema change): `posture.taps.two|right|left` (most probable posture after each tap), `posture.switches` (changes of
it), `posture.deciding.right|left` (taps whose decision would use a one-thumb posture), `posture.live_taps` (it did: switch on),
`posture.swipes`; section 81 adds the state "one thumb, side unknown"; for labeled taps with a one-thumb deciding posture `posture.shadow.taps`, `.decided`, `.differs` (the posture's centers
and the pooled ones, both without context, give different keys), `.posture_right` and `.pooled_right` (which of the two was the final
text's key). The debug overlay's third line shows the posterior and which centers decide.

**Calibration** (data screen, at the end): three short rounds, one per posture, each typing the public sentence "the quick brown fox jumps over
the lazy dog" twice in the dialog's field. The keyboard's own app is otherwise never looked at; during a round its taps' numbers (relative time,
gap, key, previous key, offset from the key's center, position, duration, touch axes, angle, pressure, rollover, with the round's posture and
order) are held in memory and kept, in the collector's encrypted store, only when the user taps Done (`touch.calibration`; a round can be
redone and replaces the earlier one; at most 400 taps a round; not with incognito on). Erased with the collected data, left out of the backup
copy like the tap samples, exported with the numbers. Nothing needs it: it is evidence for evaluating the detector on labeled sequences.

**Test hook.** A stored preference `vb_posture_test` ("two", "right", "left") forces the posterior ("one": one thumb, side unknown, section 81; the emulator cannot make thumb ellipses or
two-thumb timing); nothing in the UI sets it.

**Not yet.** (The calibration now seeds the side evidence: section 83.) The far-half angle of a thumb was assumed to be the angle it has on its own half (replaced, section 83);
the swipe evidence is a generic constant; per-posture widths; the overlay's region view does not show the posture's map separately.


**94b: two-thumb centers that one-handed typing does not move.** With the switch on, every posture uses its own centers, the two-thumb
posture included: the two-thumb centers come from the taps attributed to two thumbs only (posterior-weighted sums, posture 0 of
`touch.posture`), so a stretch of one-handed tapping (attributed to a one-thumb posture) no longer moves them. While the detector is unsure
(no one-thumb posture at 0.6 or more) the decision uses the two-thumb centers: two thumbs are the usual posture, and an unsure tap is
mostly a two-thumb one. The pooled history from before the posture was tracked cannot be re-attributed: it is each posture's starting
point (20 taps per group, 8 per key, as above), so each key's two-thumb center becomes the mean of its own two-thumb taps within a few
dozen of them. With the switch off the decision uses the pooled centers, exactly as before. Shadow counters `posture.shadow_two.taps|decided|
differs|posture_right|pooled_right`: labeled taps decided with two thumbs, the two-thumb centers against the pooled ones.
The angle evidence starts once each half has 100 learned taps (was 300): a 12-bin histogram with one pseudo-count per bin already ranks the
bins that hold a tenth of the taps or more after about 100 taps, and the evidence is halved and capped at 2 nats, so a rough histogram
cannot decide alone. Calibration rounds typed one-handed show that a thumb reaching across the keyboard keeps roughly the angle it has on its
own half in two-thumb typing, while the near half of a one-hand grip can differ (the near half gives no angle evidence in the detector).

## 64. The decision inspector: the arithmetic of a word decision on the phone (setting `vb_decision_inspector`, branch p2-inspector)

**Why.** The decoder decides each word by a score (touch log-likelihood + weighted n-gram + weighted model + weighted own-words term, a margin before it replaces the typed
string). When a prediction is wrong the numbers were all there and none of them could be seen. The inspector shows them, for the word just decided and for the word being
typed, with an input for any other word.

**Switch and button.** `vb_decision_inspector` (Vibeboard data screen, a debug row at the end of the screen; in the settings search), off by default. On, the strip gets one
more pinned key, `ToolbarKey.INSPECTOR`, at the right end (opposite the expand arrow). The key is in no list the user edits (not in the toolbar or pinned defaults, not in the
customiser); the setting adds and removes it (`SuggestionStripView.updateInspectorKey`). A tap opens or closes the panel; a second tap or the close mark closes it.

**Panel** (`dev.vibeboard.inspect.InspectorPanel`, drawn programmatically). The first child of the keyboard frame, above the strip, so strip and keys keep their places;
its height counts as content for the insets and the touchable region (`InspectorUi.heightOf` in `KeyboardSwitcher.updateInsets`; without that the panel was not touchable).
Scrollable both ways, monospace table. From the top: previous / next through the last ten decided words of the field (the word being typed is the newest, updating per key),
the "evaluate a word" control, the close mark; one plain sentence ("Kept as typed: the best other reading, "x", led by 1.3, needed more than 1.5." / "Replaced: "x" led by
4.2, needed more than 0.5."); the weights in effect and where they come from (catalog: which model, "custom weights (set by you)", "learned on this phone"), the margin
("margin (custom)" when the third number of the custom weights is set), the rule version, whether the decoder or HeliBoard's own corrector acted, whether the model's answer
was in time, late (with how late) or not asked; the odds of the typed string against the best other reading ("about 40 to 1 for ..."); then the table, one row per reading:
the typed string, the winner, and the best other readings (up to five; the best multi-word reading is always among them if there is one), each with touch, n-gram raw and
weighted, model raw and weighted (or "not asked", "late", "no model", "asked, no answer yet", "model could not score", with the model's own time), the own-words term raw
and weighted ("none" when the reading is not a user word), the margin that applies to replacing the typed string (base, short-word extra, or the apostrophe margin), the total
and the lead over the typed string. A factor that does not exist for a reading is said, never shown as 0; a total that cannot be compared (a factor missing) is "n/a". Under the
table: the stray-space join reading of the word with the word before it when the repair computed one. Numbers are nats with one decimal.

**Which rule.** The breakdown is built from the decision's own objects (`DecisionBreakdown.of`): the decoder's hypotheses (touch, background n-gram `lmBase`, user part
`lmLogProb - lmBase`), the cascade ticket's whole-word model scores, the weights captured when the mixture decided. When the model's scores were used (`CascadeLive` status
ready or waited) the rule is the mixture (touch + n-gram weight x n-gram + user weight x own words + model weight x model; margin = base + short-word extra, or the apostrophe
margin), computed with the same arithmetic as `CascadeRule.mixScore`, so the totals are bit-identical to the decision's. Otherwise (no model, not asked, or the answer came
late) the rule is the decoder's own (alpha x touch + language model; margins of `DecoderParams`) and the totals are the hypotheses' own scores. The model's term of a reading
outside the five the model scored is "not asked". What the decision finally committed (a learned or blocked correction, an explicit keyboard replacement) is added to the
sentence when it differs from the rule's output.

**Evaluate a word.** "evaluate a word" switches the keyboard to typing into the panel: letters and the apostrophe go into a one-word buffer, Backspace edits it, Space or Enter
finishes it; a bar says "KEYBOARD TYPES INTO THE INSPECTOR". Nothing reaches the editor: `LatinIME.onEvent`, `onTextInput`, the four batch (swipe) entries, `pickSuggestionManually`
and hardware keys return before the input logic; the taps are not given to the collector (`VbCollect.onTap`). Leaving the mode (the control, the close mark, a field change, the
setting off) restores normal typing. The row for the string is scored against the SAME taps, context and user words as the shown decision, on the inspector's own thread:
- touch term: `Decoder.alignTouch`, the decoder's own search (omissions, insertions, swaps, spelling moves, the same edit limit) over a lexicon holding just that word; several
  words are laid end to end over the taps with a boundary that is a tap read as a space (the space key's density) or a space never tapped (`pOmitSpace`). No alignment within the
  edit limit: the row says so and why. A string that was one of the decoder's readings takes the decision's own numbers.
- n-gram and own-words terms: the language model's score of the string after the same previous words (`Decoder.evaluateWord`).
- model term: the cascade's own score if the string was one of the readings it scored, else a whole-word question after the same text the model read for the decision
  (kept on the ticket while the inspector is on), through `LlmGlue.submitPrev`, the engine's lowest priority; the row fills in when it answers. Without a ticket the model reads
  the previous words only, and the panel says so.
- rank among the readings with a total in the same scale (under the mixture only once the model answered); if the string was not a reading, why not
  (`DecisionBreakdown.whyNot`): not in any dictionary; its taps cannot be aligned; cut at the shortlist (the decoder keeps the best 20 words by touch + unigram and 8 by touch
  alone: the numbers are given); dropped by the beam search; a reading of several words behind the best one-word reading by more than the segmentation's prune, or beyond the best four.
Limits: one word per evaluation (Space finishes it, so a reading of several words cannot be typed in; the engine takes them); a word the beam search lost but that is cut at the
shortlist by the numbers above is reported at the shortlist (the decoder does not keep which stage dropped a word).

**Memory.** The last ten decisions (typed string, taps' arrays, the decoder's result, the model's ticket) are references held by `DecisionInspector` in memory only: never stored,
exported, logged, counted by name or put in the editor trace. They are dropped at a field start or end and when incognito is switched (`LiveDecoder.fieldChanged`), and when
the setting goes off (also the text the tickets kept). Private fields behave like any other where the keyboard's machinery runs (nothing outlives the field); where the machinery is
off (password, e-mail, address, lock screen, this keyboard's own screens) nothing is held and the panel says "not available here".

**Cost.** Setting off: every hook is one read of a volatile boolean; nothing is computed or held (`VbInspectorTest.offIsIdenticalAndDoesNoWork`: the text typed is identical, the work
counter stays 0). Setting on: a decision keeps references (one small object, no copy, no arithmetic); the breakdown is computed when the panel draws it. Timing check
(`theHookCostsLessThanTheDecisionItself`, the live decision on the cached decode of the test lexicon, median of five runs of 150): 0.040 ms per call off, 0.042 ms on. Only the evaluate
row costs a model call, at the lowest priority.

**Custom weights, third number.** The "Custom mixture weights" option has a third number, the replacement margin (the base margin of the mixture, `CascadeRule.MIX_MARGIN` 0.5; the
short-word and apostrophe extras stay on top), range 0 to 3, pre-filled with the default, same switch and reset, `vb_custom_mix_margin`. Margin 0 reproduces the decisions of before
build 91 (`MixWeightsTest.theThirdNumberIsTheReplacementMargin`). Export schema 29: `mix_margin_in_effect`. The inspector shows "margin (custom)".

**Tests.** `DecisionBreakdownTest` (engine): 20,000 random mixture decisions reproduce `CascadeRule.decide` bit for bit and the terms add up; 3,000 real decodes reproduce
`DecodeResult.output` under the decoder's rule; the alignment equals the decoder's touch term for at least 90 % of its candidates and is never worse; impossible strings,
two-word readings and their boundary kinds, why-not, wording. `VbInspectorTest` (14 tests through the real Suggest and InputLogic): off = identical text and no work; the
breakdown of corrected and kept words; 200 random decisions reproduced, 16 of them replacements; keys typed into the inspector never reach the editor (also popup text, swipe);
evaluated rows against the same taps; a field change and the setting off drop everything; private and password fields; the key is in no editable list.
## 65. Key priors at word starts: why many had none, and the export split (branch p2-coverage, schema 30)

A key prior (section 45) is asked for when the state changes and computed ahead at touch-down. A first press of a word found it not ready far more often than any later press of a
word, and the counters of one export could not say which build they came from. This section lists every way a press at a word start can find no prior, what was found by
typing at human speed on the emulator, what was fixed, and the numbers that now make the share readable per build.

**How a press at a word start finds no prior.** `prior.wordstart` counts the first press after a state with no letters typed (after a Space, a punctuation mark, Enter, a pick, a
cursor move, at a field start); `prior.why.*` says why a press found none. The causes, from the code and from the emulator:

| cause | `why` | found | fixed |
|---|---|---|---|
| the letters geometry was unknown: a state with no letters needs the shown geometry to be asked for; the geometry was set by every `KeyDetector.setKeyboard`, also by the detector of a long-press popup, which is no letters keyboard, so every long press made the geometry unknown until the main keyboard was set again (a Shift change, a page switch) | `no_taps` | reproduced: 19 long presses in 209 words gave 65 % of word starts with a prior (97 of the 108 misses were this) | yes: only the main view tells the geometry (`MainKeyboardView.setKeyboard`), a popup keyboard is ignored |
| the same on the symbols page: a word start announced while that page was shown (a `?`, `!` or `:` typed there, then Space) got no request, and nothing asked again when the letters came back | `no_taps` | by code and in the same run | yes: `KeyPriors.geometryShown` asks again for the state that had no request |
| a state the input logic never announced: `onTextInput` (an emoji, a pasted text, a key with a text) changed the text and ended without telling the prior | none: the old prior counted as ready, for the old context | by code | yes: announced at its end |
| the job of the state had not finished at the touch-down (a thread busy, a second finger, a rebuild) | `running`, `queued`, `superseded`, `lock`, `rebuild`, `behind_ahead` | 2-3 % of word starts, mostly the press right after a punctuation mark (nothing is computed ahead for punctuation keys) | no (timing, not a missing request) |
| after a cursor move or a re-opened word | `moved` | asked at once since section 53; all ready in the runs below | the model's table for a re-opened word was never asked for: yes |
| the first press of a field, or after the keyboard was shown | `field_start` | asked in `onStartInputView`; none missed | - |
| after an autocorrection, a pick, a split, a stray-space join, Enter, Backspace into the previous word | - | announced at the end of every key and pick; 99-100 % ready | - |
| a word with an apostrophe typed on the symbols page, or a letter typed through a popup, in it | `no_taps` (mid-word, not a word start) | the taps do not spell the word, so no prior for its later letters | no (6.8 % of all presses in the run below) |
| swipe typing: no state announced after a swiped word | none: a stale prior | by code; swipe typing is off by default | no |

New counters tell the cause of each press: `prior.ws.cause.<name>` and `_ready` (`other`, `space`, `space_corrected`, `punct`, `enter`, `backspace`, `pick`, `field`, `moved`) and
`prior.ws.why.<name>`; `prior.resumed` / `prior.resumed_model` count the first press in a re-opened word and whether the model's table was there; the stage `key_prior_reask` counts how
often the symbols-page case was repaired.

**Emulator, before and after** (synthetic text of common words; the tap rig at a 105 ms cycle +- 25 % and about 135 ms per tap with the injection; commas, periods, `?`/`!`/`:` on the
symbols page, line breaks, typos that get autocorrected, a suggestion picked, Backspace into the previous word, cursor moves, contractions, long presses; no model):

| | word-start presses | with a prior | without: `no_taps` | not finished: running or queued |
|---|---|---|---|---|
| before (the same build without the fix) | 306 | 198 (64.7 %) | 97 | 8 |
| after | 308 | 299 (97.1 %) | 0 | 9 |

By cause, before / after (with a prior of all): Space 50/69 -> 68/68, Space that corrected the word 98/141 -> 141/143, punctuation 23/59 -> 52/59, Enter 5/7 -> 7/7, cursor move
9/12 -> 13/13, Backspace 1/3 -> 3/3, pick 2/2 -> 2/2. The same typing without long presses gave 95.1 % of word starts with a prior (313 of 329) before the fix.

**The model's letter table.** It is made inside a model request (section 38) and used for the word slot it was asked for. Two things kept it from the word start:
(1) a re-opened word (after a cursor move) never asked for one: `VbPredict.keyTableAfterResume` now does, from the text before the word; (2) at a word start the only request was the
next-word prediction of the suggestion strip, which HeliBoard posts 100 ms after the Space and which is moot when a letter is typed first, so a word whose first letter followed the
Space quickly never had a table at all. `VbPredict.keyTableAtWordStart` now asks the model for the table when the word is committed (a Space, a punctuation mark, Enter, a pick): a job of
`Purpose.CONTEXT` (`LlmEngine.predictTable`: not aborted by the prediction that follows for the same text, which then finds the context ready; the prefetch of the cascade is skipped
for a text already asked). Counters `pred.key_table_start` and `pred.key_table_resume` count the requests. The emulator's model needs over a second per request (about 40 times a
phone's), so a table never arrives in time for a word typed at human speed there: the share of presses with the table could not be measured on it, only that the requests are made.

**Export split (schema 29).** `docs/vibeboard-collect-schema.md`, "Schema 30": decoder events carry `build` (versionCode) and `model_marker` (the first 8 hex digits of the model file's
hash as a number, 0 none); sampled taps carry `kt_vc`, `kt_why`, `kt_cause`; counters `prior.b<versionCode>.*` and `keymodel.b<versionCode>.*` give the ready share per build.
The analysis script's `render_key_split` and `vibeboard_split_by_rule.py` read them.

**The hidden switch of the previous-message shadow comparison.** `vb_prevmsg_shadow` (a boolean preference, default on) is now one tested function (`VbPredict.shadowDraw`): off, no
request is drawn whatever `vb_shadow_sample_every` says. On the emulator (model imported, every request sampled, the stored value read back, eight messages): switch on, 33 requests
sampled and answered, the low-priority purpose took 25.3 s of 75.3 s of model time; switch off, none sampled, no `prevmsg_*` stage, 0.0 s of 54.1 s.

**Not verified.** The share of presses with the model's table on a phone (the emulator's model is too slow); the effect of the new table request on a phone's model time (one more
context job per word whose strip prediction did not come, none extra when it did); the symbols-page case with a keyboard that returns to the letters by itself.

## 66. Learning with doubt: strings that look like slips are not yet the user's words (branch p2-fragments, rule version 18, export schema 31)

**The hazard.** The personal store (section 19) counts every word the keyboard learns and KNOWS it from its second kept use; a string it knows that the
lexicon lacks is protected as typed (the decoder keeps it, margin 3.5 instead of the unknown string's 2.0, no stray-space fragment hypothesis; the mixture
weighs the user's part by `MIX_USER`; the string enters the trie of user words and is raised to its stored frequency). A typo or the fragment a stray Space
leaves behind ("whe" for "when") that the user does not fix, left twice, thus became the user's own word and protected itself from then on: the same slip was
then kept instead of repaired. HeliBoard's own history dictionary does the same on its own account (the second use; `UserDict.frequency` reads it), and "Add
to dictionary" or a restore makes a word known at once. Nothing reduced a stored word before: protection did not fade (an entry is dropped only when its faded
count falls below 0.02, 5.6 half-lives of 30,000 kept words), and fixing the word by hand did not matter.

**The rule** (decision rule version 18; store file written as version 3 only when a word carries evidence, else as before):
1. A kept use of a string that the decoder's lexicon (the dictionaries' words, the user's dictionary included) does not know is *slip-like* when it is a
   typo of a common word (one letter more, less, another or two swapped gives a word of unigram log probability >= -8, strings of 4+ letters) or the beginning
   of a common word (a strict prefix of a word of log probability >= -8, 2+ letters): `SlipEvidence`. A slip-like use counts half a use: a string is known
   after two ordinary uses, or four slip-like ones, or one of each and one more. The first and every later use are judged when they are kept.
2. A committed word the user changes or deletes by hand later (Backspace into it, a selection deleted) or replaces by picking another word from the strip while
   it is the typed string is a *fix* against it (`VbPersonal.onFixed`, `onStripPick`; a word still pending, typed a moment ago, is only the old unlearning).
   A word fixed more than half as often as it was kept (two fixes after two keeps) stops being known, until kept more.
3. Restoring a corrected word, "Add to my words" and "Keep" in the clean-up vouch for a word: known at once, never doubted again.
4. HeliBoard's history no longer protects a string the store has seen as a slip (`PersonalModel.doubts`: kept twice or more, but not known).
Tap evidence (the Space tap near the bar's upper edge, an immediate second Space) is not used: the recorder does not see
taps, and the stray-space repair (section 57) already acts on those before the fragment is committed.

**Simulation on public text** (`EvalMain frag`, `FragEval.kt`): 29 writers of a public IRC channel-year (>= 15,000 words each; odd = development,
even = held-out), 60,000 words each, typed by a simulated typist: typos (4 % of words, half the typist's habit), stray-Space fragments (0.5 %, repair fails half
the time), slips left with probability 0.25 (0.9 while the store knows them), fixed later by hand with probability 0.3 (a pick from the strip over a protected
string 0.4). Genuine strings are the writers' own tokens outside the lexicon used >= 3 times (N: names, usually capitalized in mid-sentence; S: the rest with
>= 5 uses: slang, technical terms and the writer's habitual slips; the labels cannot tell the last apart, so S is an upper bound of the delay). The real
`PersonalModel` replays what is committed. Thresholds and the half weight were chosen on the development writers (grid over log probability -8..-14, minimum
lengths, divisor 2..4, fix share 0.34..1); the table is the held-out writers:

| held-out writers, typist | slips known at end | slips kept per 100k words | names (N) known after 2 uses | other (S) known after 2 uses | mean use at which known (N / S) |
|---|---|---|---|---|---|
| default, before | 486 / 3,294 | 121 | 99.2 % | 98.4 % | 2.00 / 2.00 |
| default, after | 299 (-38 %) | 68 (-44 %) | 97.3 % | 91.8 % | 2.02 / 2.14 |
| sloppy (8 % typos, 0.4 left), before -> after | 1,432 -> 951 (-34 %) | 586 -> 394 (-33 %) | 98.1 -> 96.2 % | 98.4 -> 92.0 % | 2.00 -> 2.03 / 2.13 |
| careful (2 % typos, habits 0.8), before -> after | 199 -> 118 (-41 %) | 38.9 -> 20.1 (-48 %) | 99.5 -> 97.5 % | 99.4 -> 92.6 % | 2.00 -> 2.02 / 2.14 |

The delay: of the genuine strings that are slip-like (2 % of names, 7 % of the others) the ones that would have been known at the second use are known at
the fourth; after four uses 98.8 % / 98.7 % are known, as before. The parts alone (default typist): fixes by hand only: -19 % slips known, -30 % kept, no delay;
evidence only: -30 % / -29 %; neighbors or fragments alone plus fixes: -31 % / -39 % and -29 % / -35 %. Slips that stay known are the ones no common word is
near (typos of rare words, strings under four letters) and the habitual ones used four times. Divisor 3 or 4 cut a little more (-43 % / -48 %) but delay the
slip-like genuine words to six or eight uses. The simulated slips and their rates are assumptions; the numbers say how the rule behaves, not how many slips the
phone's store holds (the export had no counter for that: schema 30 adds them).

**The one-time clean-up** (data screen, at its end: "Check learned words that look like slips"): lists, on the phone only, the words kept 2 or 3 times that no
dictionary knows and that look like a slip now (the ones the rule would not have learned); all are checked to be forgotten; the user unchecks what they meant,
forgets the checked ones after a confirmation (each with its pairs and triples), or keeps all (vouched, never listed again). Never exported, never logged: the export
carries its length (`personal_store_cleanup`). The review screen's block list is unchanged.

**Numbers** (export schema 30, header fields `personal_store_*`, counters `personal.*`; docs/vibeboard-collect-schema.md): entries, known, kept once or twice,
outside the lexicon (and known), slip-like (and known), clean-up length, doubted, vouched, fixed, known words by frequency band; `personal.kept_suspect`,
`personal.fix`, `personal.fix_unknown`. Analysis: `--store`.

## 67. Battery: what the keyboard computes per word, and the quiet switch (setting `vb_quiet`, branch p2-quiet, schema 32)

**Why.** The keyboard looked power-hungry and nobody had measured it; only the language model's wall time was known (most of it decisions, next-word predictions and shadow scoring). This section is the account of everything the keyboard computes per key press and per word, a
switch that stops all work that only measures, and a line that shows the effect on the phone itself. Real battery drain is not measured and cannot be from here: the account
is processor time of the keyboard's own threads (`Debug.threadCpuTimeNanos`, the model's threads read from `/proc/self/task/TID/schedstat`), not the screen, radio or other apps.

**The account** (`dev.vibeboard.collect.Cpu`; stages and groups in the table below). `Cpu.begin()` / `Cpu.end(stage, t0)` take the calling thread's CPU time around a stage (two
clock reads and three atomic additions, about a microsecond; no stage is measured inside another on the same thread, so sums do not count twice). The model's threads (the
worker and the compute pool inherit the name `vb-llm`) are read per job by `LlmEngine.cpuListener` (`dev.vibeboard.llm.ThreadCpu`) and filed by purpose: decision and context
requests as "model decisions", predictions as "model predictions", shadow and low-priority scoring as "shadow scoring". The meter's own cost is estimated (pairs x the cost of one
pair, measured once) and counted in "measuring only" (stage `meter`). The totals live in memory and are added to the stored counters at every save, export and change of the
switch: `cpu.q0.<stage>.us` / `.n` while the quiet switch was off, `cpu.q1....` while on, `cpu.q?.words` (committed words typed or picked, the denominator of every figure) and
`cpu.q?.proc_us` (CPU time of the whole process, added with the first activity after a quiet spell, so a flush that finds nothing new changes nothing: it must not make the store
look changed). Numbers only.

| stage (counter name) | group | what it is | measured where |
|---|---|---|---|
| `tap_link` | needed | the tap is tied to the word it spells (decoder input) | `Collector.onTap`, main thread |
| `key_prior` | needed | the key targets computed ahead of the touch (and the decode of the word with the live decision) | `KeyPriors` job thread (its own thread CPU reading) |
| `key_labels` | needed | positions of the moving key labels | `KeyLabels` executor and frame callback |
| `decode_live` | needed | the decoder's decision for the word | `Suggest` (reuses the key-prior thread's decode where it has one) |
| `touch_learn` | needed | labeling the word's taps, the cells of the touch statistics, the commit's bookkeeping | `Collector.onTap` rest, `VbCollect.onCommit` |
| `touch_model` | needed | the decoder's touch model rebuilt from the statistics | `DecoderShadow.requestTouchModel`, collect thread |
| `lexicon` | needed | lexicon, n-gram and user words (when the decoder decides, repairs spaces or reads swipes; else it counts as `decoder_shadow`) | `DecoderShadow` builder thread |
| `personal` | needed | the personal store learns the committed word | `VbPersonal.onLearn` |
| `posture` | needed | the posture posterior, with the posture setting on | `Collector.postureTap` |
| `llm_decision` | decisions | model threads' CPU for decision and context requests | `LlmEngine.runJob` via `ThreadCpu` |
| `llm_glue_decision` | decisions | the keyboard's side of the model decisions: reading the context, the request; in quiet mode the one request per word | `LlmGlue` |
| `key_model` | decisions | the model-mixed key table of a word | `ModelKeyPriors.boundary` |
| `llm_predict` | predictions | model threads' CPU for next-word predictions | `LlmEngine.runJob` |
| `llm_glue_predict` | predictions | the keyboard's side of the predictions (strip request, ranking) | `PredictController.onStripShown` |
| `llm_shadow` | measuring only | model threads' CPU for shadow and low-priority scoring, and the glue's commit work for it | `LlmEngine.runJob`, `LlmGlue.onCommit` |
| `decoder_shadow` | measuring only | the shadow decoder's run per word (and the lexicon work when nothing but the shadow reads it) | `DecoderShadow.run`, decoder thread |
| `key_shadow` | measuring only | the key-target shadow of a word | `KeyTargetShadow` jobs |
| `tap_collect` | measuring only | per-tap statistics (histograms, near-edge, prior watch) | `Collector.onTap` |
| `stats_extra` | measuring only | confusion table, race table, shadow of the posture centers in the labeled taps | `StatsStore.addLabel` |
| `posture_shadow` | measuring only | the posture posterior with the posture setting off | `Collector.postureTap` |
| `tuning_log` | measuring only | the word records (candidates, outcome) | `VbCollect.onSuggestions`, `onCommit` |
| `learner` | measuring only | the learner of the decision weights | `StatsStore.addLabel` |
| `overlay` | measuring only | debug overlay and key target drawing (off by default) | `MainKeyboardView.onDraw` |
| `store_save` | measuring only | encoding, encrypting and writing the statistics file | `VbCollect.save` |
| `meter` | measuring only | this account itself (estimated: pairs x the cost of one pair) | `Cpu.flushInto` |


**The quiet switch** ("Only what typing needs", `Quiet.PREF` = `vb_quiet`, off by default; Vibeboard data screen, the last rows of the screen, in the settings search). It is read at
every field start (and when the row is switched) in `VbCollect.readConfig`, which applies it to the individual switches without changing their stored values: they work again
the moment it is off. On, it stops: the shadow decoder (`DecoderShadow.enabled` false: no capture, no shadow run, no key-target shadow, no decoder events) and with it the
comparisons; the shadow scoring of the candidates by the model (the glue still sends one request per word, for the typed word only: a request answered without evaluating the whole
text again is what makes the context "warm", and the cascade may only ask the model while it is warm; without that request the model decisions would stop. The word still gets a
number that no record has, `VbCollect.QUIET_ID_BASE`, so the glue follows it exactly as before); the learner (`VbLearner.onTap/onWord/onTaught`; its learned values stay as they are
and stay in use where its switch is on); the posture and key-target shadows and the posture posterior while the posture setting is off (a posture setting that is on keeps it:
it decides); the word records (tuning log), the timing log, the sample of single taps and the space sample, the statistics that only the export reads (histograms, confusion, race
table, near-edge, prior watch), every counter but `words.*`, `chars_typed` and `cpu.*` (`Quiet.countsAnyway`), the scorecard, the correction log, the overlays (debug overlay, key
target drawing), the editor trace, the previous-message check and the previous-message shadow comparison. It keeps: the decoder and its decisions, key targets and their prior
computation, the model's decisions and predictions, HeliBoard's own work, the personal store's learning of words and corrections, learned capitals and corrections, and the touch
statistics the decoder's touch model and the personal hit regions are built from. The numbers export says so: header field `quiet` ("1" while on at the export) and the `battery`
block (`quiet_now`); the counters `cpu.q1.*` hold only the windows in which it was on, and a window with `quiet` on has no tuning events, no sample and no shadow data by design.

**The battery line** (`VbCollect.batteryLines`, shown in the last row of the Vibeboard data screen and in the export's `battery` block): CPU time per 100 words by group (needed
for typing, language model decisions, language model predictions, measuring only) and for the whole process, one line for the time the quiet switch was off and one for the time it
was on, from the counters above (at least 20 words). Turning the model's predictions off removes the "predictions" group; the quiet switch removes most of "measuring only".

**Tests.** `CpuTest` (clock, groups, flush, battery line, counters rule, export block), `VbQuietTest` (360 words typed with noisy taps through Suggest and InputLogic: the strips,
decisions and text are identical with the switch on and off; with it on nothing is recorded that the list says is off; the touch statistics go on), `VbQuietLearnerTest`,
`QuietGlueTest` (the model still gets the typed word), `ThreadCpuTest` (the engine reports the model threads' CPU per purpose), `SecureStoreTest.aSaveTooSoon...`.

**Measured (emulator and phone).** The emulator is an x86_64 Android 34 virtual processor, 4 vCPUs, on an n2-standard-8 server core (Intel Xeon 2.80 GHz), nested virtualization;
a window is 250 to 311 words of one tap script replayed at a human pace (8 taps/s asked, 4.5 achieved), the decoder on, the first model (LFM2.5 350M, Q4_K_M) imported. Ratios carry
over to a phone, absolute numbers do not: the model runs about 20 times slower here than on the phone (110 s of model wall time per 100 words against 5.2 s), so it saturates the
worker (about 3 cores busy: the compute pool's threads, which spin between operations, make model CPU time 2.2 to 3.1 times its wall time), and how that CPU is shared between decisions,
predictions and shadow scoring moves with the queue from run to run. CPU time per 100 words, ms:

| window | needed | model decisions | model predictions | measuring only (of it: not the model) | whole process |
|---|---|---|---|---|---|
| A, quiet off, predictions on (302 words) | 60 | 197,197 | 43,339 | 27,167 (1,138) | 317,631 |
| A again, other build (266 words) | 73 | 118,267 | 111,257 | 28,542 (1,350) | 307,989 |
| B, quiet on, predictions on (266) | 54 | 198,608 | 42,050 | 12,417 (346) | 302,198 |
| C, quiet off, predictions off (311) | 53 | 193,868 | 21 | 59,595 (1,204) | 303,296 |
| D, quiet on, predictions off (266) | 43 | 196,191 | 13 | 7,657 (380) | 257,834 |

Largest non-model entries in A (ms per 100 words): `key_shadow` 626, `decoder_shadow` 304, `store_save` 130, `touch_learn` 34, `tuning_log` 23, `meter` 22 (the account's own cost: under 0.01% of the process). What
the numbers say: the language model is more than 95% of what the keyboard computes on the emulator; "needed for typing" apart from the model is about 0.06 s per 100 words; the quiet
switch takes the non-model measuring-only work from 1.1 to 1.35 s to 0.35 s per 100 words (-74%; what is left is the saving of the statistics and the meter) and the shadow scoring of the model from
27 s to 12 s (-56%: one request for the typed word instead of about ten candidates; the context evaluation, which keeps the cascade's context warm, stays); predictions off removes the
predictions group; both together took the process from 308 to 258 s per 100 words (-16%), because the emulator's model stays saturated by the decisions.

On the phone, the timing stages (wall time, which includes waiting) showed the model's decisions and predictions, the key priors, the key labels and, far above all of them, the store saves; the measured values of one person's phone are not recorded in this repository.

**Models for the battery**. distilgpt2 Q8_0 (91,293,952 bytes) and pythia-70m Q8_0 (76,721,760 bytes) were imported over the installed model through
the Language model screen with no restart of the keyboard process, mapped and loaded within a second, scored words (cascade requests answered, `llm_cascade_score` 298 and 316 in 160-word windows), gave next-word
predictions (137 and 141 contexts, 130 strips shown), corrected the synthetic lines ("wierd" to "weird", "wrold" to "world", "becuase" to "because", "hte" to "the", "dont" to "don't"), survived the swap back to the first model, 0
crashes. Nothing in the glue needed a change. Both are in the catalog (`ModelProfiles.DISTILGPT2_Q8_0` weights 0.25 / 0.52, `PYTHIA_70M_Q8_0` 0.24 / 0.53, generic swipe weights; known by SHA-256 and size, so the Language model screen
shows them as known and does not ask "Unknown model file"). CPU time per 100 words, emulator, quiet off, predictions on:

| model | decisions | predictions | shadow scoring | whole process | model wall time per 100 words |
|---|---|---|---|---|---|
| LFM2.5 350M Q4_K_M | 193,127 | 55,787 | 38,822 | 339,057 | 111.8 s |
| distilgpt2 Q8_0 | 101,857 | 36,127 | 11,949 | 223,959 (-34%) | 69.5 s (-38%) |
| pythia-70m Q8_0 | 93,998 | 28,897 | 5,348 | 206,977 (-39%) | 62.1 s (-44%) |

Not checked: that the decisions equal the evaluation tool's for the same inputs (only that the corrections above come out), the quality of the suggestions on typing on a phone, and the phone's speed
(survey: about 35% and 57% less time per call on x86). Memory held by the loaded model (the process on the emulator): resident 201 MB with no model, 519 MB with the first model loaded (its 229 MB file is mapped), 261 MB after the
10-minute idle unload.

**Waste removed** (no decision changed; each with its before and after).

1. *The statistics file was rewritten at every hide and every field end.* `VbCollect.keyboardHidden` and `fieldEnded` saved the whole encrypted file at once whenever anything had changed, although every
   commit has queued its own save a minute after the typing. On a phone the saves were the largest single item of the account (more than all the model's decisions together).
   Now they write only when the last write is older than a minute, else the queued save takes the change (`SecureStore.dirty`, `HIDE_SAVE_GAP_MS`); an export still writes at once. Emulator, 20 messages of 3 words with the keyboard hidden after each (35 s apart, slower than the one-minute batch, so the file is written about once a minute either way): 11 writes before, 10 after (`store_save` timing count, 400 words); the emulator's cadence cannot show the effect, the phone's (0.64 writes per word) is the case this is for: not verified on a phone.
2. *The Vibeboard data screen kept seven polling timers alive after it was left.* Its status, learner, personal, posture and counter lines were read every 2 s with `produceState` loops that ran for as long as the
   settings activity existed, also stopped behind another app, with the keyboard hidden (the statistics are summed under a lock at each read). They now run only while the screen is shown (`pollWhileShown`, STARTED).
   Emulator, keyboard hidden after the screen was opened, threads without the model's: 67.3 ms CPU per minute and 3.54 wake-ups per second before (5 min), 1.4 ms per minute and 0.07 wake-ups per second after.
3. *A flush of the account must not make the store look changed* (found while building it: the process CPU time added at every flush would have made every hide write the file): the process time comes with the next flush that has activity.

Examined, not changed: the shadow decoder decodes each word a second time (0.3 s CPU per 100 words on the emulator; its numbers are the logged data and need the same decoder state, so reusing the live
decode is a separate, tested change); the user-word walk every 60 s (0.9 s per 100 words); `key_label_centroids` (1.8 s per 100 words, a visible feature). Wake-ups while hidden otherwise: none periodic found in the keyboard's own code (idle check after a
commit, the lexicon check at 3 minutes only on a change, the model's 10-minute unload timer); a hidden process with the data screen closed used 1.4 ms of CPU a minute.


**What is not verified.** Real battery drain on a phone (screen, radio, thermal state, big and little cores) is not measurable here: the emulator is an x86 virtual processor on a
server core, so only the ratios between stages carry over to a phone, not the absolute numbers; the stage that dominates on a phone (the model) runs on the emulator at another
speed. The account's own cost is estimated, not measured separately. A phone export with the new build is the first real figure.
## 68. Suggestions after punctuation (branch p2-coverage, phase2a-95b; rule version 19)

Reported: no predictions after commas or periods. Measured on the emulator (the strip after `we met at the station` plus the mark; n-gram only, and with the model imported), builds
phase2a-77b (when sentence starts were built), phase2a-84 (before the shift fix), phase2a-85b (with it), phase2a-94 and phase2a-99: the same on every build, so no change broke it;
after a comma it never worked, and after a sentence end it worked only when a Space was tapped after the mark.

| typed | strip before | strip now |
|---|---|---|
| mark, then a tapped Space: `.` `?` `!` | sentence starts | sentence starts |
| mark, then a tapped Space: `,` `:` `;` closing quote or bracket | empty | predictions (the word before the mark is the context) |
| mark alone (the automatic space follows at once, nobody taps another): all of them | empty | predictions |
| a picked suggestion, then a mark that takes its space: `,` `.` | empty | predictions |
| a double space turned into a period | predictions (that path already updated the strip) | unchanged |

Two causes. (1) The strip was only updated by a Space tap: a mark sets the neutral strip, and the automatic space after it (section "Autospace") was inserted without asking for an
update, as was the swapped space of a pick. `InputLogic.handleSeparatorEvent` now requests the update when the automatic space was added, and for the swap. (2) HeliBoard's
`NgramContextUtils.getNgramContextFromNthPreviousWord` returns no context when the word before the cursor ends in a word separator that is not a sentence terminator ("station,": a TODO
in the stock code), so the keyboard's own n-gram had nothing to predict from, the personal table only re-ranks the keyboard's words, and the key prior had no previous word either.
The marks (comma, colon, semicolon, closing brackets and quotes, also before the word) are now cut off and the word is the context; a sentence terminator inside the marks still ends the
sentence. This changes what the decoder reads as the previous word after such a mark, so RULE_VERSION is 19.

With the model the strip after a comma gave the model's words in the same tests (the model gets the text with the comma). Tests: `NgramContextAfterMarksTest` (the context after each mark), `VbStripAfterMarksTest`
(the strip after each mark, without and with a tapped Space, after a pick, after a double-space period). The key prior and the model's letter table of the word after the mark are asked for in the
same states (section 65: cause `punct`, `space`, `pick`), now with the previous word as context.

**Not verified.** A double space turned into a period could not be produced by the emulator's tap rig (the unit test covers it); the strip after a mark in a language other than English.
## 69. A custom context weight for the key targets, and the learner's key-decision version (branch p2-gamma, export schema 33)

**Custom context weight.** The key decision picks the key maximizing `log p(x | key) + gamma ln P(key | context)` (section 47, `TapField`); gamma is the context
weight, 0.5 by default (generic, chosen in the simulation of section 20), or the learner's value while "Learned weights" is on. A new switch at the end of the
Vibeboard data screen, "Custom context weight" (key `vb_custom_gamma`, off by default), with one number (`vb_custom_gamma_value`, 0 to 2, written as
typed, a comma counts as the decimal point; the row starts with the value in effect when nothing is stored, and switching the setting on stores that value)
and a reset row, lets the user set gamma themselves. While it is on, `KeyPriors.fieldParams` returns the user's gamma in the modes Protected and Free (not in
Off, where no context is used) and it takes precedence over the learner's value; the learner keeps learning in shadow and its own numbers are untouched. Only
gamma changes: the cap and core of Protected and the floor of the space bar stay as they are. With the switch off `fieldParams` returns the very same
objects as before, so every decision is unchanged. The setting is read with the other key-target settings at the start of a field (`ContextWeight.load`).
The key-target overlay's text line shows `| gamma 0.50` (and `(custom)` for the user's own number), and so does the decision inspector, in a line
under the word's sentence ("key targets (free): gamma 1.00 (custom)"). The default stays 0.5: a different default would need public data to justify it.

Tests: `ContextGammaDecisionTest` (engine: with the defaults 200,000 random points decide exactly as at gamma 0.5; with a given gamma 300,000 points equal
the brute-force argmax of the definition, and in Free each key's context term is exactly gamma / 0.5 times the one at 0.5), `CustomGammaTest` (app: off
returns the default parameters themselves, on returns the number in both modes, precedence over the learned value, range, shown value, export).

**Key-decision version.** The learner of gamma estimates the weight of the context against the touch term it saw (section 51): its statistics describe one
touch function. When that function changes (widths, learned centers, a slip share, edge terms: anything that moves the touch term's numbers) the old statistics
describe another function and must not be mixed with new taps; estimates do not carry across versions. `KeyDecision.VERSION` (engine, currently 4) is raised by
one in the commit that changes the touch term. The learner file stores the version after its gamma block; reading a copy (the file, a backup, an import)
whose version differs, or that records none (copies written before this), drops the gamma statistics (the estimate starts again from the default; the word
weights are untouched) and counts it in `learner_gamma_resets`. Statistics gathered under the current version are not added to a copy of another one.
Tests: `GammaVersionTest`.

**Export, schema 33.** Export-only header fields: `key_gamma_in_effect` (gamma the decision uses now, three decimals), `key_gamma_custom` (1 when it is the
user's own), `key_decision_version` and `learner_gamma_resets`.

**Not verified.** Protected with a custom gamma on a device (the emulator check uses Free); whether a number above 1 is good for anybody in particular.

## 70. The space bar's edge without the base rate (branch p2-edge, rule version 20)

Since the single decision function (section 58) the space bar's learned top edge is part of the bar's touch term: in each letter column above
the bar a constant is added to the bar's term so that, with the context term zero, the border lies where the personal hit regions put it
(`SpaceEdge`). That border is a two-class decision whose weights are how often Space and the letter are typed in the column:
ln(nS_column / nL) = ln(how often Space is typed against the letter) + ln(share of the Space taps that land in the column). The first part is a
base rate; the context term gamma x ln P(k | context) of the function already carries how likely a Space is at that point (at a word's end
nearly certain, in the middle of a word nearly impossible). Inside a function with a context prior the edge counted the base rate a second
time, the more so the larger gamma. The second part is not a prior: the bar is wide and its taps do not land evenly along it, so where they
land belongs to the bar's likelihood.

Change: `SpaceEdge` computes each column twice from the same statistics, with the base rate (as before) and without it (`SpaceParams.baseRate`
false: the weights are only the share of the Space taps in the column). `KeyOffset.spaceEdgeContext` holds the second; `KeyPriors.buildField`
takes it when a prior is given and the first when none is (the function without context, the key-target view's "static" map). The hit regions
(Off) and the export's `space_edge_px` are unchanged. Guards (0.3 pitch, never down, the tail guard, a quarter pitch below the letter's center)
apply to both.

Which taps the edge is learned from was checked as well: a Space press that the stock rectangles would have given to a letter is kept out of the
Space statistics (section on the movable edge), so the edge does not feed on its own decisions on the Space side.

Simulation (public text, typist fitted to an export, n-gram prior, test split, 16 x 4,000 words, the keyboard's stray-space joins on; paired
differences with standard errors over shards). Without the joins, as in section 58, the edge as built cost end to end +0.11 +- 0.01 points of
words (a letter read as Space breaks a word for good, a lost Space is mostly repaired by the decoder's split); with the joins this is +0.01 +- 0.01.
Edge without the base rate against the edge as built:

| rule | wrong keys per 1,000 taps | words wrong end to end (points) |
|---|---|---|
| Free, gamma 0.5 | -0.075 +- 0.025 | -0.016 +- 0.006 |
| Free, gamma 1.0 | -0.100 +- 0.036 | -0.025 +- 0.008 |
| Protected, gamma 0.5 | -0.080 +- 0.028 | -0.012 +- 0.004 |
| Free 0.5, Space taps landing 0.1 pitch higher | -0.056 +- 0.041 | -0.009 +- 0.011 |
| Free 1.0, Space taps landing 0.1 pitch higher | -0.086 +- 0.028 | -0.011 +- 0.008 |

Without context the base rate belongs in the edge: leaving it out there costs +0.17 +- 0.04 wrong keys per 1,000 taps, which is why the
function without a prior keeps it. A base rate weighted by 1 - gamma (Free 0.5) lies between the two (-0.050 +- 0.018). The effect is small
because the context term decides most taps near the bar's edge on its own.

Tests: `SpaceEdgeTest` (without the base rate the edge moves no more, and equals the edge with the base rate scaled away; off is off),
`KeyPriorEdgeTest` (a prior takes the edge without the base rate in Free and Protected, no prior the edge with it; a one-edge `KeyOffset` decides
as before).

## 71. The model's threads: waiting instead of spinning, the thread count, and the model's cost in the export (branch p2-spin, export schema 34)

Why: the battery account (section 67) found that the model's threads burn about two to three times their wall time in CPU time, and that the
model is the largest item. ggml's compute pool spins: between two graphs its threads busy-wait (`poll`, 0 to 100, default 50 = 6.5 million `yield`/`pause`
rounds before a thread goes to sleep on a condition variable), and inside a graph every operation ends in a barrier where the threads busy-wait for the slowest
one (no setting changes that). The keyboard asks the model in short calls (tens of milliseconds, several per word) with idle gaps between words.

How the threads were created and used (pinned llama.cpp a59247d7, `Llm::configure_threads`): one persistent `ggml_threadpool` per loaded context
(`ThreadConfig.pool`, on since 0.2.7; before that threads were created and joined in every decode), as many threads as `Settings.threads` (the thread count
row, automatic = the number of fast cores, 2 to 4), created by the worker thread `vb-llm` and inheriting its priority (normal) and, if asked, its
cpu mask (the "Compute threads" presets); a smaller thread count than the pool has is not possible (a pool is as large as its decodes use, a smaller count hung ggml in
the JVM tests), so a count change builds a new pool. `poll` was left at ggml's default 50. No parking between words (the pool's pause call is not reachable through the
backend registry of the shared-library build). A scoring call is: JNI crossing, `set_context` (window, cache lookup, 0 or 1 or a few tokens decoded), `score_words`
(trie, memo lookup, flat or batched groups, one decode per group) and the top-token selection of a prediction. Measured on c4a (below) a decode costs 5.1 ms + 1.5 ms per
row; a prediction call (24 rows) 55 ms of which about 7 ms are not decodes (token selection, strings, trie); the cascade question 26 ms and the shadow scoring 41 ms.

Measurement (host test binary `vb_llm_test MODEL --threads 4 spin`, source llm/src/test/cpp/vb_llm_test.cpp; c4a-standard-8, eight Neoverse V2 cores, the same core family as
a recent phone's big cores but no little cores, no governor; LFM2.5-350M Q4_K_M). The keyboard's call pattern: per word three calls (prediction, cascade question, shadow
scoring) 4 ms apart, then 700 ms idle (a word every 0.85 s, about 70 words per minute: faster than typing, so the idle spin is if anything undercounted); 30 measured words per row.
Process CPU time (all threads, calls and gaps) against wall time of the calls:

| setting                     | wall per call p50 / p90 ms | CPU per call ms | CPU / wall | CPU per 100 words s (calls + gaps) |
|-----------------------------|----------------------------|-----------------|------------|-------------------------------------|
| 4 threads, poll 50 (default until 0.2.102) | 41.6 / 55.8 | 157.7 | 3.93 | 50.8 |
| 4 threads, poll 10          | 41.7 / 55.8                | 148.6           | 3.72       | 46.1                                |
| **4 threads, poll 0 (ships)** | 41.8 / 56.3              | 145.5           | 3.61       | **43.7 (-14 %)**                    |
| 4 threads, poll 50, pool parked at the end of each word | 41.8 / 55.6 | 156.7 | 3.92  | 48.9                                |
| 4 threads, no pool (threads made per call, before 0.2.7) | 42.4 / 56.0 | 146.1 | 3.60 | 43.8                    |
| 3 threads, poll 0           | 52.6 / 69.3                | 140.5           | 2.79       | 42.1                                |
| 2 threads, poll 0           | 76.8 / 100.5               | 138.9           | 1.93       | 41.7                                |
| 1 thread, poll 0            | 138.3 / 189.6              | 134.3           | 1.00       | 40.3                                |
| 2 threads, poll 50, parked  | 75.9 / 100.0               | 142.7           | 1.98       | 43.4                                |

Reading: (1) the pool with the default poll costs 16 % more CPU than no pool and 14 % more than a pool that sleeps at once; polling 0 is free: p90 56.3 against 55.8 ms (+0.5 ms), the wake-up of
four sleeping threads is below what this measurement resolves; poll 10 takes about half of the saving. (2) Parking the pool at the end of each word (ggml's pause) gains
only 2 of the 7 s and is not reachable in the shipped build; poll 0 does it without a call. (3) On these cores threads scale almost perfectly (1 thread 138 ms, 4 threads 42 ms), so the CPU
per call hardly moves with the thread count (134 to 146 ms: the barrier spin is 8 % at 4 threads) and the answer time is inversely proportional to it: fewer threads would save
at most 8 % CPU at three times the latency. Not a trade worth making by default. (4) The barrier is the danger: 4 threads on 3 cpus (`taskset`) did not finish 16 words in 170 s (about 6 s
on four cpus), 3 threads on 3 cpus ran as usual: when the system gives the pool fewer cores than it has threads (other apps), spinning barriers make every call collapse; poll does not touch
that. The automatic count stays at the number of fast cores and the user can lower it.

The same window in the emulator (n2-standard-8 host, 4 virtual cpus, x86-64 baseline CPU backend; absolute values 25 times a phone's: 1 s per call; this guest does not speed up with threads, so only the
CPU column carries over; 73 words per row, tapscript-a at human pace, build phase2a-103-t1, new battery.model counters of the keyboard itself):

| setting (emulator)  | wall per call ms | model CPU per call ms | model CPU outside calls, per 100 words s | process CPU per 100 words s |
|---------------------|------------------|-----------------------|------------------------------------------|-----------------------------|
| 4 threads spinning (before) | 1004      | 2344                  | 8.3                                      | 324.4                       |
| 4 threads waiting (after)   | 1012      | 2317                  | 2.7 (-67 %)                              | 307.0 (-5 %)                |
| 3 threads waiting   | 755               | 1514                  | 2.4                                      | 278.9                       |
| 2 threads waiting   | 1011              | 1480                  | 3.2                                      | 222.9                       |
| 2 threads spinning  | 1012              | 1493                  | 3.3                                      | 223.5                       |
| 1 thread waiting    | 1152              | 918                   | 3.6                                      | 148.3                       |

Here the idle spin is a smaller share because a call lasts a second, but it disappears, and the table shows what the host cannot: where extra threads do not shorten the answer, each one costs its full CPU time
(1 thread: -54 % process CPU against 4 for +15 % wall). Whether a phone is closer to the c4a (scales) or to the emulator (does not) is the open question the new rows and the export answer.

Decision: ship `poll` 0 as the default ("Threads wait instead of spinning", on; the native default `ThreadConfig.poll` is 0 as well so that nothing has to be reconfigured at load). Assumed about a real phone: a futex
wake-up of four threads costs well below a millisecond (it is 0.5 ms or less here), one wake per decode (one graph); the cores the threads wake on may have dropped their clock while idle (the phone's governor; a
spinning pool kept them up), which the host cannot show: if a phone's answers got slower, the switch is one tap away and the export says by how much. The thread count stays automatic.

Settings (both advanced, at the end of the Language model screen, both in the settings search): "Model threads" (`vb_llm_threads`, 0 automatic, 1 to 4; this is the old row, moved to the end, cycling automatic, 1, 2, 3, 4; a larger number
stored by an older build stays in effect until the row is tapped) and "Threads wait instead of spinning" (`vb_llm_threads_wait`, default on = `ThreadSetup.POLL_WAIT`, off = `POLL_SPIN` 50). Both take effect at once on a loaded model
(`LlmEngine.setThreads`, `setThreadSetup(... .withWait(...))`). The "Compute threads" presets keep their meaning (pool, priority, cores); the wait switch is applied on top of whichever is chosen. The benchmark's
rows are unchanged except that the plain preset is now waiting and a spinning row ("poll50") exists.

What the export records (schema 34, `battery.model`, counters `cpu.m.BUILD.tN.wW.{calls,wall_us,cpu_us,idle_us,words}` summed over the weeks, counted whatever the quiet switch says): per build and per setting in effect (threads N, wait W=1 or spinning W=0)
the number of model calls, their wall time, the CPU time of the model's threads inside the calls (the threads named `vb-llm`, as the stage account of section 67 reads them), the CPU time of those threads outside any call (measured between flushes: what
spinning and waking cost; includes load and priming; approximate when the pool is rebuilt), and the words typed under that setting. `in_effect` gives build, threads, wait (-1: no call yet) and the cpu count. The data screen shows the latest
rows as lines ("Model, build N, 4 threads waiting: ... CPU per call ... ms, wall per call ... ms, CPU per 100 words ..."). The analysis script prints them in its battery section. The user's next export therefore shows, for the build with waiting and for any
build with other settings the user tried, CPU and wall time per call and per 100 words side by side.

Tests: `ThreadWaitTest` (llm: waiting is the default; presets keep their identity whatever the poll; the thread row cycles automatic, 1 to 4; spinning is applied at load and on change; the thread count reaches a loaded model; every call reports wall time, CPU time, threads and poll),
`CpuModelTest` (app: counters per build and setting, idle and words attribution, rows read back, lines, the export block and its fields, older readers skip it), host harness `vb_llm_test ... equiv` (60 contexts x 6 candidates under 11 settings of pool, thread count 1 to 4, poll 0/10/50 and parking:
log-probabilities bit-identical (max difference 0.0) and the best candidate the same in all 60). Not verified: anything on a phone (battery drain, answer time with sleeping threads on a real governor, a phone's big and little cores).
## 72. Key shapes belong to their field, the overlay's text, and the test hook (branch p2-pwshape)

**A picture belongs to the field it was made for.** The key shapes (setting "Show key shapes") and the debug overlay are drawn from a picture computed on a render thread and published on the main thread
a little later. Between the end of one field and the class of the next being known (`onFinishInput`, `onStartInput`, then `onStartInputView`, where `VbCollect.startField` sets the field class) the keyboard
still redraws as the old field's, and a render that was running when the field switched published its picture afterwards. In 2 of about 7 acceptance runs a shape appeared in a password field about 1.9 s after it opened.
Now `KeyViz.fieldGen` counts the fields (it changes at `fieldStarting`, when the class is set, at `fieldEnded` and when the keyboard is hidden); a request carries it, the render thread drops a result whose value is not the
current one, the main thread does not publish it, and `draw` does not draw a picture of another field. The last line, at draw time and for the shapes and the overlay alike: nothing is drawn where the keyboard's
machinery is off (password, e-mail and address fields, the lock screen, `VbCollect.machinery()`); before, the overlay drew the static regions there. Unit test: `KeyVizFieldTest`.

**The overlay's text** is one line while it fits (text size 22 down to 12 px); if it does not fit at 12 px it wraps to two lines at the " | " (or ";" "," space) nearest the middle, so that nothing is cut off at the right edge.

**The test hook** (hidden setting `vb_test_hook`, boolean, off; no screen, not in the settings search; the acceptance rig writes it into the preferences like the other test switches). It exists so that a release build can show what the
key decision does:
- With it on, the file `vb_test_offsets.txt` in the app's own files directory, one key per line (`f 0 110`, or `n 0 10 40` with the space edge move in px: the character or the key code, then dx and dy in px; `#` comments), replaces the table of the personal
  hit regions on every alphabet keyboard. The file is read again when it changes (checked every 500 ms). Nothing is stored, exported or learned from it.
- Per touch, one line under the log tag `VbTestHook` with the inputs of the first key decision that are not text: `tap key=CODE prior=yes|no why=NAME wordstart=0|1 resumed=0|1 offsets=yes|no synthetic=yes|no gamma=0.50 kdv=N`
  (the key code decided; whether a prior was in play and, if not, why not (`running`, `queued`, `moved`, `field`, `no_taps`, `not_in_play`, ...); whether the touch was the first of a word start or of a word re-opened by a cursor move; whether personal
  offsets were present and whether they are the synthetic ones; the context weight in effect; `KeyDecision.VERSION`).
- Private fields and fields without the machinery log nothing. With the hook off the cost is one volatile read where it is used (`HitEngine.tableOf`, `PriorTouch`).
Acceptance steps 31 (a tap after a cursor move has a prior, `resumed=1`) and 32 (the same tap is decided `c` without the file and `f` with it) of accept12 assert on these lines.

## 73. Learning the context weight (branch p2-learngamma, export schema 35)

The key decision is `log p(x | key) + gamma ln P(key | context)` (section "One decision function"); gamma is 0.5 by default, and "Custom context weight"
(section 69) lets the user type a number. This section is the learner that finds the number for a typist from their own labeled taps, and its own
switch **"Learn the context weight from my typing"** (`vb_learn_gamma`, off by default; last rows of the Vibeboard data screen, after the custom
context weight; in the settings search). The earlier learner of gamma (section 51; `GammaLearner`, made live by "Use learned decision weights") is
replaced: that switch now acts on the word decision's weights only.

**The estimand.** The decision for a tap is the sign of the margin of a key over its rival, z(g) = (touch term of A - of B) + (context term of A - of
B) at g. Scaling both terms by the same factor changes nothing: only the ratio of their weights matters. The touch term is a log-likelihood in nats
fitted to the typist's own taps (centers, widths, slip share), so its weight is held at 1 and gamma is that ratio. What gamma should minimize is the
number of wrong keys under the touch term in force (one key-decision version). The estimator reads the decision's score as posterior log odds,
P(label beats its rival) = sig(z(g)), and maximizes that log-likelihood (log-loss, a proper scoring rule) over g. Three readings of "the" gamma of the
same taps differ and should not be mixed up:
- g0 x c / a (section 51): the ratio c / a of a two-coefficient logit `a dTouch + c dPrior`, multiplied by the default 0.5 "for caution". The halving
  is a convention, not a decision gamma: the decision boundary of that logit is at c / a.
- c / a with a free: a free scale on the touch term lets taps far in the tails (where a Gaussian touch term is least right) pull a below 1 and push
  the ratio up; in simulated typists it overshot the fewest-wrong-keys gamma clearly for a typist whose scatter is wider than the touch model.
- the fewest-wrong-keys gamma itself (a count on a grid): the estimand, but a step function, too noisy for a few thousand taps. With the touch
  weight held at 1 the log-loss optimum stayed close to it in every simulated typist and has a likelihood interval.

**Which taps, which weight.** Every labeled tap whose label has a plausible rival (the touch-nearest other key the decision could give the tap,
within 8 nats; TapTerms) counts, with weight 1 whatever the tier of its word's label: kept as typed (the label is the key that registered, so it can
only argue against moving away from the gamma that decided it), autocorrected (the label comes from the correction, so it can only argue for the
context), picked or corrected by the user. The tiers split the taps by what happened to the word, so a weight per tier is a selection on the
outcome: the earlier learner's 10 x for explicit labels pushed its estimate to the top of any range, and either tier alone gives an estimate biased
in its own direction. Together, with equal weights, they are the taps as typed. The old filter "only where the default would have chosen the same" is
dropped for the same reason.

**What the labels can do to it.** (1) An error the user never notices keeps the wrong key as its label; this pulls the estimate toward the gamma that
decided the taps (in shadow: the default). When the learned value decides (switch on), that pull is toward the learned value, so the learned value is
a fixed point only where the labels agree with it: the bias shrinks the step, it does not create a drift. (2) A wrong autocorrection the user keeps
labels in favor of the context: a pull upward. (3) Words whose letters cannot be aligned to a label (a lost or an extra space, a missed letter) give
no labels; their taps are missing, and they are the taps where the space bar and the letters next to it are confused. In simulated typists
(public text, known truth) (1) pulled the estimate down as predicted, (2) hardly moved it, and (3) was the largest: the fewest-wrong-keys gamma of the
labeled taps lies above that of all taps, a little for a typical typist and more for very sloppy ones. The upper bound and the monitor are there for that.

**Per mode, per version.** Free and Protected have their own estimator (`LearnerModel.gammaFree`, `gammaProtected`): in Protected the cap (3 nats) and
the core change what gamma does, and the margin z(g) is computed with them (`GammaTap.margin`: a key's context term is max(g (ln P - max ln P), -cap);
inside the core no key but the printed one gains more than the printed key). Statistics are stored with `KeyDecision.VERSION` and dropped when it
changes (section 69).

**The estimator** (`GammaEstimator`, engine learn). On a grid of gamma 0 to 3 by 0.05, the forgotten sums of log(1 + exp(-z(g))) and of the wrong
count, and the sums of the weights and of their squares (forgetting: half-life 30,000 labeled contested taps, a few days of typing). Every 500 taps:
the log-likelihood is scaled to the effective sample ((sum w)^2 / sum w^2) and a normal prior around the default (sd 0.5) is added; the estimate is
the maximum (a parabola through the grid minimum), its 95 % interval is where the likelihood alone is within 1.92 of its maximum.
- Evidence before it may act: at least 3,000 effective taps and an interval at most 0.6 wide. A typist's day gives several thousand labeled
  contested taps, so the evidence is reached within a day of ordinary typing.
- How fast it moves: the applied value moves toward the estimate by at most 0.05 per 500 taps (0.5 to 1.0 takes 5,000 taps); while the estimate is
  not ready it moves back toward the default.
- Live range 0.2 to 2.0. The upper bound comes from the worst case, a confidently wrong context: the touch term's slip share s bounds how sure the
  touch can be (a tap in the middle of a key has a margin of about ln((1 - s) / (s w)) over a neighbor that takes the share w of its slips: about
  5 nats at s = 0.03, w = 1/4), so at gamma g a context
  more than exp(5 / g) to 1 against the key moves even a tap in its middle: about 150:1 at g = 1, 12:1 at 2, 7:1 at 2.5, 5:1 at 3. Contexts of 10:1
  against the key typed are common enough (about one letter in a hundred on public text) that beyond 2 the clean taps would start to pay; the
  simulated typists that need more than 2 have an error rate far above any real one. The lower bound keeps some context in every learned value.
- The monitor: on the taps the learned value decided (switch on, value in effect), the taps where it and the default disagree are counted by the
  labels (helped: the learned value had the label; harmed: the default had it), forgotten with a half-life of 3,000 taps. When harmed - helped >
  2 sqrt(harmed + helped) with at least 20 such taps, the default comes back for 5,000 taps and the count of fallbacks rises. By (1) above the labels
  favor whatever decided, so the monitor is conservative: it fires on corrected flips, not on unnoticed ones.

**Precedence** (`KeyPriors.fieldParams`): the custom number while its switch is on, else the learned value of the mode while "Learn the context
weight from my typing" is on and the estimate is ready, else the default. The learner keeps learning in every case (in shadow while it does not
decide). With the switch off every decision is exactly main's (a test compares 20,000 random taps in both modes). The overlay's text line and the
decision inspector show the gamma in effect and its source: `gamma 0.50 (default)`, `gamma 0.87 (learned)`, `gamma 1.00 (custom)`.
`KeyPriors.gammaSource()`. The data screen's row "Learned context weight" shows per mode the estimate, its interval and the taps behind it, whether it
is in use, ready or still short of evidence, and the fallbacks, next to the default and the value in effect, whether or not the switch is on.

**What is stored** (learner.bin, format 2; numbers only, behind Keep like every learned number, in the learned-data backup when that is on, erased
by "Reset learned weights" and with all collected data): after the word weights, the key-decision version, the count of modes (2), the numbers
per mode (133) and per mode 61 log-loss sums, 61 wrong counts, the two weight sums, the counts of taps (all, autocorrected, explicit), the applied
value, the monitor's two counts, the cooldown, the fallbacks and the taps since the last refresh. A copy of format 1 keeps its word weights and drops
its gamma statistics (counted in `learner_gamma_resets`). The export (schema 35, docs/vibeboard-collect-schema.md) records the source of the value in
effect, the switch, and per mode the estimate, its evidence and the applied value.

**Test hook** (hidden setting `vb_test_gamma_feed`, a string, absent by default; no screen, not in the settings search): `free 9000 1.2 7` feeds once
9,000 synthetic labeled taps of a two-key typist whose best gamma is 1.2 into the Free learner (as if typed), and while the setting is present every
field start logs one line under the tag `VbTestHook`: `gamma free est=.. lo=.. hi=.. neff=.. ready=.. applied=.. inuse=.. taps=.. fallbacks=.. |
protected ... | effect=.. source=.. learn=.. mode=..`. Used by the emulator check of the plumbing. The per-tap line of the test hook `vb_test_hook` (section 72) ends with `gsrc=default|learned|custom`.

**Tests**: GammaEstimatorTest (engine: known synthetic truths 0.2 to 1.6 recovered within 0.15 and inside the interval; the default until the
evidence suffices; shrinkage; one step per refresh; the live range; the monitor's fallback after the typist changes; stored numbers; the margin equals
TapField's score difference with its floors and cap), GammaLearnTest (app: precedence; switch off = main's decisions on 20,000 random taps; the Keep
gate; reset; versions and format 1; export and the data screen's text).

## 74. Repairs: why the stray-space join rarely fires, its lead histograms, and one writer for the stores (branch p2-repairs, rule version 21, export schema 36)

### 74.1 The stray-space repairs: every condition, and what the lead histograms show

A join (section 57) has to pass, in this order: (1) the setting `vb_repair_stray_spaces` is on and the field is one where the machinery runs; (2) the previous token was committed by a Space tap, nothing
has been committed since, every letter has a known tap (a-z), it was not re-opened or edited (`Collector.previousForJoin`) and its text in the editor still ends with it and one Space; (3) the
composing word is letters and apostrophes only, not mostly capitals, not resumed, cursor at its end, at most 24 taps in both tokens, one keyboard profile; (4) the pair is not blocked for the session by an
earlier restore; (5) the n-gram context of the first token is known; (6) the decode for exactly these taps was ready at the commit (else `strayspace.not_ready`); (7) a one-word reading was found at all (the
search runs over all taps with the Space tap read as a letter or as not meant); (8) its lead over the best two-word reading (the first token's best three readings and its committed string, the second after it,
plus the bar's density at the tap and ln(1 - p)) is above `joinMargin` (5 nats); (9) the corrector's choice for the second token is not itself several words, and the editor's text in front of the word ends with
the first token as committed and one Space. The one-word reading may be any dictionary word, a word of the user's dictionaries or an unknown string at the usual unknown-word price. When the first token was
autocorrected at the stray Space, its committed word (not the typed letters) is what the editor holds and what the two-word reading uses, so a corrected fragment does not stop a join. The Space tap as a
letter costs that letter's touch density at the tap; the prior p = 0.001 (not scaled by alpha) is paid only when the tap is read as not meant. There is no timing term. A join is blocked again for the session
after the user restores the pair.

The word-end variant (rule 17) runs only when the user taps a second Space right after the token's Space (`StrayJoin.atSecondSpace`, before the double-space period acts): the token plus its Space tap read as a
word whose last letter is that tap, against the token and two Spaces both meant (the bar's density at the tap, `pDoubleSpace` 0.0005), lead above `endMargin` (rule 21: 4 nats, was 5). A person who sees the stray Space
and deletes it at once never reaches either variant: nothing is left to join. Only strays the writer did not notice, or did not fix before the next word ended, are opportunities.

**Why a key decision does not catch them.** A tap meant for n that lands about one pitch below the center of n is inside the space bar, among the ordinary Space taps: the touch model
cannot tell it from a Space by position, and the key decision (key targets Free, context weight 0.5, learned centers and learned edge, even with the edge moved up 12 to 20 px) decided n for none of 123
such taps on the emulator. Only the repairs after the fact can help.

**What the emulator showed** (public-style synthetic sentences, a typist whose taps reach up installed through the test hook, a real model imported, 40 to 42 stray events per scenario): with the learned
centers of such a typist the n key's center sits 1.18 pitches above the stray tap, so the touch density of n is lower than without a table: word-end strays followed by the user's Space were joined 12 to 14 times
of 42 (30 of 42 with no table), mid-word strays 1 to 6 of 41 (11 of 41). Of the word-end strays that were not joined, 14 to 16 of about 22 had a lead between 2 and 5 nats, just under the margin of 5; every joined
one had a lead of 5 or more. 776 ordinary words with proper taps gave no false join.

**What the simulation says** (public text, 280k words per text, a synthetic geometry: the last letter n tapped about one pitch below the key's center, the second Space always typed, every sentence end typed with two Spaces):
at the live word-end settings (p = 0.0005, margin 5) 40% (formal) and 33% (casual) are recovered, against 53% / 44% with the simulation's own stray taps (they land a little over 0.9 pitch below the center, sd 0.29). Margin 4 gives
51% / 42% in the synthetic geometry (59.8 / 51.5 with the simulation's taps), with the double-space period wrongly turned in 0.04% / 0.02% of sentence ends typed with two Spaces (6 of 15,127 and 5 of 22,008), about 0.03 per
1,000 words even if every sentence end were typed that way. Margin 3 breaks the limit (0.055 / 0.075%), as do p = 0.0001 and 0.0002. For the mid-word join no change of prior or margin passed the limit of 0.2 false
joins per 1,000 words on both texts (live: 0.19 / 0.21; p = 0.003 gives 0.23 / 0.31): unchanged. **Rule version 21**: the word-end margin is 4.

**What the next export shows.** Counters `strayspace.lead.VARIANT.BLOCKER.FIRST.BUCKET` for every pair (mid) or word end (end) that was decoded: BLOCKER `joined`, `margin` (a reading whose lead was at or under the
margin), `noreading` (no one-word reading), `other` (a reading that passed but the commit refused it); FIRST `t` (the first token was committed as typed) or `c` (corrected); BUCKET `none`, `m20` (below -20), `m10`
(-20 to -10), `m5`, `m2`, `m0` (-2 to 0), `p2` (0 to 2), `p5` (2 to 5), `p10` (5 to 10), `p10up`. And `spacefix.lead.BLOCKER.BUCKET` for a commit that had a two-word reading which the missing-space
split did not take (BLOCKER `margin`: the kept reading scored higher; `known`: a word of the user's dictionaries; `stock`: the keyboard's own correction already was that reading; `other`), the bucket being the two-word
reading's score minus the kept reading's. Analysis: the analysis script's `--stray` section (section 20).

### 74.2 One writer for the stores

Every store of learned or counted data (statistics, learner weights, personal language store, learned capitals, learned corrections) is an encrypted file rewritten whole (an fsync and about 0.1 to 0.5 s of CPU each
time on a phone). Each had a timer of its own (20 to 120 s after the first change); the statistics were also written at every keyboard hide and field end, and the personal store at every field end after 15 s. A chat app
that restarts its field at every message therefore caused one write round per message. Counted in the code and on the emulator (24 messages of two words, one every 75 s, field restart at each): per message one write
of the statistics (timer), one of the personal store (field end), and the hide-time and field-end calls of the statistics that were skipped as too soon (27 calls, 1 write).

Now `SaveHub` (`dev.vibeboard.collect`) decides for all of them. A store that changed is written once it has waited 5 minutes (`SavePolicy.TYPING_GAP_MS`), or 2 minutes after the keyboard was hidden and not shown again
(`HIDE_WAIT_MS`), whichever is first; the learned capitals and corrections (what the user taught, small and rare) wait 30 seconds; stores due within half a minute of each other go in one round. A field ending or a
message being sent writes nothing. A final write of everything that changed runs when the process may be stopped: `onTrimMemory` at background level or below or at running-critical, `onLowMemory`, `onDestroy`
of the keyboard service, and the system's shutdown broadcast, and the data screen's export (not counted). The hub only keeps time (one daemon thread); the write itself is posted to each store's own thread, never the main thread, and the files are written
atomically as before (temporary file, fsync, rename). Counters `save.round.typing|hide|trim|low_memory|destroy|shutdown` count the rounds.

What can be lost: when the system kills the process without a signal (the low-memory killer after the trim notice was missed, a crash, `kill`, the package being replaced) the changes of the last 5 minutes of
typing, or of the last 2 minutes before the hide, are gone: statistics and learned weights, personal word counts; the stores' files stay whole. The keyboard cannot detect a kill in advance. On the emulator
(build with the hub): 10 words typed with the keyboard shown and the process restarted after 5.5 minutes were saved; restarted at once they were lost; hidden for 2.5 minutes before the restart they were saved; a trim
notice (sent after the keyboard was hidden) wrote them at once.

Test hook (hidden `vb_test_hook`): one log line per save call under the tag `VbTestHook` with the store file, whether forced, the interval, whether a file was written and the calling class, method and line; and
the offsets file takes an optional fourth number per line: how far the space bar's top edge moves up into that letter's column, in px. Unit tests: `SaveHubTest`, `VbStrayJoinTest` (lead counters).
## 75. Learner review: what the word-decision learner learns from, and what it does not (branch p2-learnreview, export schema 37)

The learner of the word decision (section 51) estimates, in shadow, how much the n-gram, the user's own words and the model weigh against the touch term. The
switch "Use learned decision weights" (off by default) lets what it learned act. This section records the review of that learner and what changed. Nothing here
changes a decision with the switch off (tested: 20,000 random sets) and the learner still starts in shadow.

**Flaws found in the learner as built (builds 84 to 106b)**
1. *The label weights were an unstated assumption.* A word with the user's own signal weighed 1 and a kept word 0.25, which is right only if one error in four is
   noticed. The right ratio is about 1/q for any share q of noticed errors, and q is not known. What
   the learner recovered then depended on q without saying so (simulated sloppy typist, shadow: -3.7 wrong words per 1,000 at q = 0.1, -7.5 at q = 0.6).
2. *Live, the learner trained on its own decisions.* With the switch on, kept words where the learned weights acted counted 0 and noticed errors counted 1, so the
   only events with a learned decision in the sums were its own errors: the estimate was pulled back to the defaults, and the fallback monitor (judged on signal events
   only, the same selection) fired 2 to 6 times per 40,000 words per simulated writer whose weights differ. The live gain fell up to half below the shadow gain (q = 0.6: -3.8 against -7.5).
3. *The margins were learned as the point where right and wrong replacement are equally likely.* The margins (k_word 0.5, k_unknown 0.5, the short-word shift 0) are a
   deliberate protection of typed words. A conditional logit fitted on 120,000 public words puts the offsets at 0.20, 0.60 and -1.47. As built the learner moved the
   short-word shift to the band edge (-1.0): the weights it had applied after 40,000 public words (n-gram 0.21, model 0.57, margins 0.50, 0.49, -1.00) make 2.6 wrong
   replacements per 1,000 words against 1.4 for the defaults (wrong words 10.4 against 13.0; the margins alone account for 0.2 of the increase).
4. *Statistics were not versioned.* They were kept per model profile only. The touch, n-gram and user terms change meaning with the decision rule (margin 0 to 0.5 at
   rule version 16, the slip share, the key decision's touch term) and the profile "generic" stands for every unknown model file; sums of two versions or two files were
   added together.
5. *The bands were wide.* n-gram 0.05 to 0.6 and model -0.2 to +0.35: on public text the worst corner costs 16 wrong words per 1,000 (the defaults make 10.9).
6. *The monitor compared rules on different samples* (the rule that did not act is judged on the user's corrections of the other one) and used the weights applied at the
   time of the label, not of the decision.
7. *A word taught on the review screen counted twice*: once as a kept word with the label of what acted, once as the lesson.
8. *The minimum of 100 signals counted picks that equal what acted*, which flag no error.
9. *The earlier simulation had its margins at 0 (the product's are 0.5)*, so its "writer at the defaults" was not the product's rule.
Not fixed, cannot be: errors where no candidate was right are never seen, and a word kept after an error nobody noticed counts as right for whoever acted.

**What it does now (shadow unless the switch is on)**
- *Estimand*: the three weights (n-gram, the user's words, model) as ratios to the touch weight, which is all a decision depends on. The margins stay at their
  defaults; the logit still carries them, around the public offsets (`WordLearner.K_PUBLIC`), so that the three weights are estimated next to a typed-string bonus.
- *Which events speak*: only words that the default weights decided (what committed equals what the defaults decide). The learned weights never train on their own
  decisions; selection on the covariates only, which a conditional model tolerates.
- *Label tiers*: a kept word weighs 1. A noticed error (restored, picked, corrected later, taught) says what the user meant but only errors get noticed; since q is not
  known there are two estimators, one where a noticed error weighs 1 (q = 0.9) and one where it weighs 4 (q = 0.25). A weight moves to whichever of the two estimates lies
  nearer the default, and not at all where they lie on both sides of it. Whatever q is, the applied value is no further from the default than the truth (it is the
  conservative end: with few noticed errors it moves less than it could).
- *Evidence and limits*: prior worth 1,600 public words, half-life 10,000 words, at least 150 words and 100 noticed errors before anything moves, steps of 0.01 per 100
  words, bands n-gram [default - 0.10, default + 0.20], user's words [0.3, 0.8], model [default - 0.10, default + 0.25] (public text: one weight at its band edge costs at
  most 1.6 wrong words per 1,000, the two lower edges together 4.3; the user's-words band cannot be measured on public text and is narrow).
- *Monitor*: on events where the learned and the default decision differ, noticed errors per event for the rule that acted, learned against default; the learned weights
  fall back to the defaults (and are forgotten) when their rate is more than two standard errors above the default's (at least 30 events each).
- *Versions and identity*: a block of statistics belongs to one model file (its identity: first 8 hex digits of the SHA-256 with the profile; `ModelProfiles.activeIdentity`),
  one decision rule version (`LiveDecoder.RULE_VERSION`) and one key decision version (`KeyDecision.VERSION`). A change of any of them gives an empty block
  (`learner_word_resets`); copies of an older version are not merged. Store format 3; copies of formats 1 and 2 are read past (their word statistics are not used).
- *A lesson taught later* takes back what the word added when it was finished (`Receipt`, exact for the sums) before it is learned again.
- *Data screen* (Vibeboard data, "Learned decision weights"): per weight the learned value with its range over the two label models and its standard error, the default,
  and whether it is in use; then the words learned, the words not learned (something else decided), the noticed errors and whether the evidence minimum is reached.

**Evidence (public text, the model in the loop: 40,000 words per writer, 4 seeds)**: late window (10,000 to 40,000 words), learned minus default wrong
words per 1,000, mean over seeds, for q = 0.1 / 0.3 / 0.6 / 0.9 (negative is better; "oracle" is the true weights' own decisions).

| writer | mode | as built | reviewed | oracle |
|---|---|---|---|---|
| sloppy typist | shadow | -3.7 / -5.7 / -7.5 / -6.8 | -1.4 / -3.8 / -5.6 / -6.9 | -7.7 |
| sloppy typist | live | -4.4 / -4.7 / -3.8 / -4.0 (5.5 fallbacks) | -1.7 / -4.3 / -5.8 / -6.9 (0) | -7.4 |
| model worse than assumed | shadow | -0.8 / -1.9 / -1.6 / -1.7 | -0.1 / -0.9 / -1.7 / -1.2 | -2.0 |
| model worse than assumed | live | -1.0 / -0.9 / -0.7 / -0.5 (4.8) | -0.1 / -0.9 / -1.5 / -1.5 (0) | -2.0 |
| at the defaults | shadow | 0.0 / -0.1 / 0.0 / +0.1 | 0.0 / -0.1 / 0.0 / +0.1 | 0 |
| at the defaults | live | 0.0 / 0.0 / +0.1 / -0.1 | 0.0 / 0.0 / 0.0 / +0.1 | 0 |
| bolder margins (true k = 0) | live | -0.3 / 0.0 / -0.1 / -0.2 | 0.0 / 0.0 / 0.0 / -0.1 | -0.1 to -0.3 |

The reviewed learner never does worse than the defaults by more than 0.3 per 1,000 (worst seed), keeps the live gain at the shadow gain and never falls back for a writer whose
weights it can reach. It gives up what the margins could have gained (heavy slang writer: -0.3 to -0.6 against -0.6 to -0.9) and gains little where few errors are noticed (q = 0.1): the price of
not knowing q. A writer whose weights lie beyond the bands (true n-gram 0.8) gains 16 instead of 21 to 25 per 1,000 for q = 0.9.

**Export (schema 37)**: per word block `learner_word{i}_review` = `ngram;user;model;extra` where each of the first three is `estimate,low,high,se,applied` (the estimate, its range
over the two label models, its standard error, the applied value) and `extra` is `skipped,rule_version,key_decision_version` (words not learned, versions the block was gathered
under); `learner_word_review_fields`; `learner_word_resets`. The fields `learner_word{i}_applied|estimate|defaults|counts|evidence` keep their names: the margins in `estimate` and
`applied` are now the defaults, `signal_events` counts noticed errors, `evidence` is the effective number of words learned and the decayed noticed errors.

**Not verified**: the effect of the learned weights on a real writer's wrong words (no real writer has reached the evidence minimum); the user's-words term on anything but
simulated store terms; the monitor against a real change of habits; touch terms are not versioned by the gamma in effect (it moves slowly inside 0.25 to 0.8).

## 76. Key priors for words with given characters, and the model table's requests (branch p2-ctxgaps)

Two gaps of the context prior (sections 58, 65, 68) were measured with the test hook (section 72) on an emulator with a model imported, typing realistic synthetic text at
120 to 150 ms per tap with apostrophes, long-press letters, marks, picks, corrections, line breaks and cursor moves. The hook's per-tap line now also says why a tap had no
prior or no model table.

**Test hook line** (tag `VbTestHook`, one per touch, no text): the fields of section 72 and ` slot=` (the word slot), ` ctx=` (number of previous words), ` cause=` (what produced
the state: space, space_corrected, punct, enter, backspace, pick, field, moved, other), ` tlen=` and ` tk=` (the composing word's length and kind: start, letters, apos = it holds an
apostrophe or another mark, unknown), ` nt=` (why the taps of the word were missing: 1 none, 2 re-opened, 3 a character that was not a tap, 4 mismatch; -1 they were there),
` snapmodel=` (the snapshot of the touch held the model's table), ` ahead=`, and the table's own state: ` tbl=have|pending|stale|dropped|never|off` (there; asked and not answered;
an answer was thrown away; the model job ended without one; nothing was asked in this word slot; no model), ` tblage=` (ms from the slot's first request to its answer, or to now
while pending), ` asks=`, ` kind=` (who asked first: start, resume, strip), ` slotage=` (ms since the slot began).

**Words with an apostrophe or a long-press letter.** An apostrophe typed on the symbols page or from the period key's popup, or a letter or digit chosen in a long-press popup,
is a character without a tap on its own key on the letter layer. The collector refused the whole word's taps (`TapsWhy.NON_TAP`) and the key prior asked for nothing for the rest of
the word. Now `Collector.composingEntries` hands the entries of such a word (one per character, null where there was no tap) to `KeyPriors.givenTaps`, which treats those characters as
given: an apostrophe or other mark has no key and no tap (the decoder's search treats an apostrophe as free), a popup letter is placed at the center of its key (an accented letter at its
base letter's), real taps are kept. A character that cannot be placed (no base letter, no key of the layout shown) leaves the word without a prior as before. Every other reader of the
taps still sees NON_TAP; hyphenated words and re-opened words keep their paths. Approximation: the prior of the letters after an apostrophe is that of the word without it (a contraction's
tail competes with the words of the same letters).

**The model's table at every word start.** The table (`ModelKeyPriors`) is the model's distribution after the text before the next word. Its request now (1) is made for every
word start (any cause: Backspace, text input, a cursor move to a boundary; it was only for a space, a mark, Enter and a pick), skipped when the same text (up to trailing spaces: a
mark and the space after it) was asked in the slot; (2) shares its answer: the requests of one word slot (the table's own, the strip's prediction 100 ms later with its own text, a
resume) are all remembered and an answer to any of them serves the slot, where only the latest was remembered and the first answer was thrown away as stale; (3) has its own place in the
engine's CONTEXT queue (`LlmEngine.predictTable`, `Job.table`): a prefetch never replaces it (it dropped the table while it waited), it runs before the prefetches, and it aborts a running
prediction or puts back a running log-only job instead of waiting behind it. The state after a mark that ends a word (`,` `;` `:`, and `.` `!` `?` with an empty context) is computed ahead at the
mark's touch-down like the one after a Space.

**Tests**: KeyPriorsCtxGapsTest (app: given taps for an apostrophe, a popup letter, what cannot be placed; the rest of a word after an apostrophe gets its prior; marks ahead),
ModelKeyPriorsShareTest (app: answers shared in a slot, asking up to trailing spaces, the hook's table states), EngineTableTest (llm: a prefetch does not replace a table request and
comes after it; a table request aborts a running prediction and puts back a shadow job; a prefetch still does not abort a prediction); VbKeyPriorMoveTest reads the asked state from
`KeyPriors.lastAsk` (a word typed without taps of its own keys now has priors while it is typed, so the state after the move may be a kept one).

**Emulator** (synthetic text, 135 ms per tap, 258 words, same seed; the emulator's model needs 200 ms and more per request, about 40 times the phone's, so the table is rarely there at this
speed and only the causes that do not depend on speed can be compared): taps with a prior 87.3 % -> 92.7 %, word starts with a prior 90.5 % -> 95.5 %; taps without a prior because of a
non-tap character 98 -> 32 (the rest: letters typed into a re-opened word); table requests lost (taps whose slot's table was dropped, never asked or thrown away) 478 -> 226 of 1,472.
With 900 ms per tap (the model keeps up; 70 words): taps with a prior 94.1 % -> 100 %, word starts with a prior 100 % -> 100 %, taps with the model's table 87.9 % -> 91.4 %, word starts 97.4 %
-> 98.2 %. Left: words that begin with a long-press character have no table in the slot of their first letter.

## 77. Warm start: the model is woken with the field, and the reason it was not used is recorded (branch p2-warmstart)

Finding: the live decision of the FIRST word of a field almost never had the model's answer in time, while later words usually did, and the inspector said "no model ready". Cause:  needed the model loaded AND the field's context warm (a request of
this field answered within `WARM_MS` = 60 s without a full re-evaluation), the warm mark was cleared at every field start, and only an answered request set it; the
context prefetch also required `cascadeReady()`, so a cold field could never warm itself before the prediction after its first space.

Changes:
- `LlmGlueCore.wake()` (field start and keyboard shown, `VbCollect.fieldStarted`, off the main thread, only when every-word asking is on and not in password,
  lock-screen or unknown fields): the engine's prefetch job loads an unloaded model and evaluates the empty context; its completion sets the warm mark
  (`markWarm`), recorded as the timing stages `llm_wake` (n 1: a load was needed) and `llm_wake_ready` (ms from the wake to the warm mark).
- `prefetch` needs only "model installed and on" (the engine decides about a model it gave up on). `CascadeLive.maybePrefetch` (first letter of a word) wakes an
  unloaded model and re-prefetches when the context is no longer warm, instead of dropping the model after a pause; the same text is skipped only while warm.
  The 60 s warm rule stays: it protects the request from a stale context (its answer would need a full re-evaluation and be late); what changed is that a stale
  context is refreshed ahead of the word. An engine unload (`llm_unload_*`) clears the mark at once.
- `ModelWhy` (0 ready, 1 off or not installed, 2 not loaded, 3 loading, 4 loaded but the context not ready, 5 given up on): `LlmGlueCore.cascadeWhy()`;
  `cascadeReady()` is `cascadeWhy() == READY`. The inspector shows the reason in the model column and the meta line ("model not loaded (unloaded while idle)" ...);
  the word being typed asks again at every redraw, a decided word keeps the reason of its moment.
- Export schema 38: a 14th number in the decoder row's `cascade` element, `model_why` (the ModelWhy at the word's last decision; -1 not recorded).
  New counters: `llm_load_unfinished` (a start found a leftover load marker), `llm_load_auto_retry`, `llm_load_refused`.
- Load guard: two unfinished loads in a row no longer refuse at once: the next load makes ONE automatic retry (the marker gets a third line `auto`); a retry that
  does not return either sets the guard as before (shown on the Language model screen; the row is a settings-search result only then, `VbEntry.appliesWhen`). While the
  model is installed but not in use, the suggestion strip shows one notice at a field start (at most every 6 hours; tapping it opens the Language model screen).
- "Unload the model when idle" (end of the Language model screen, in the search): after 10 minutes / after 1 hour / never. Default: never for a model file under
  150 MB, 10 minutes above. With "never" the engine keeps the model mapped while the process lives (the worker sleeps; no CPU) and loads it at the first wake after a
  process start.
- Address fields ("Use my key centers in address fields", `vb_offsets_in_url_fields`, default on, at the end of the key-target rows on the Vibeboard data screen, in the
  search): in a field whose input type is a web address the machinery stays off (nothing is learned, counted, sampled or stored; the Keep gate stays closed) but the tap
  decision reads the learned centers: `KeyPriors.aliasFor` finds the ordinary layout of this process whose 26 letters sit where the address layout's do (its signature
  differs by the bottom row, so it has no data of its own) and `decideAlias` applies that layout's no-context function (context term zero, the same function Protected
  and Free use where no prior is in play) between keys whose cell is the same on both layouts; a touch on a key the ordinary layout does not have (a slash, a ".com" key)
  keeps the printed key. Off keeps the hit regions; password fields are untouched. It needs an ordinary field to have been used since the keyboard process started.

## 78. Completions: the word you are heading for, in the strip while you type (setting `vb_completions`, default off, branch p2-complete)

Two questions share the suggestion strip. *Correction*: given the taps of a finished word, what was meant. *Completion*: given the taps so far, which word is the
user heading for. A correction is judged against the typed string and may change what Space commits; a completion only has to be offered. This section keeps them
apart: the middle slot stays what Space will commit, and one side slot offers the likeliest word the taps are heading for.

**What the strip showed before.** While a word is composed, the suggestion list has the typed string at index 0 (never shown), then index 1 = the middle slot (what
Space inserts), index 2 = left, index 3 = right. The middle slot is the pending correction if there is one, else the typed string ("Word to enter in the middle",
default on); with a correction pending the typed string moves to the left, so it stays one tap away. Left and right depend on who acts:
- *The keyboard's own corrector acts* (decoder switch off): its dictionary engine's best suggestions for the typed string in its own order: completions of what was
  typed (ranked by frequency and its pair context) and near corrections. The model plays no part while the word is typed.
- *The word decoder acts* (switch on): its two best other readings of the same taps (words of about the same length, corrections) go to the left and right slots
  ahead of the keyboard's own suggestions (`VbDecoderStrip.putAlternatives`), so with two alternatives the keyboard's completions never appear: the strip offers no
  completion at all. The on-device model, when it has answered, can change the decision (the middle slot) through the cascade, never the alternatives and never a
  completion; its next-word answer reaches the strip only at a word start.
- Handles after "@" and compounds with hyphens have their own completions (sections 42 and 46) and are left as they are.

**The ranking** (`Decoder.completions`, engine). For every word `w` with more letters than there are taps (or at least as many: see the layout):
`score(w) = ln P(taps so far | first letters of w) + ln P(w | previous words)`.
- The touch term is the beam search the key priors already run (section 20): its last layer holds the prefix hypotheses (trie node, probability of the taps given
  that prefix, including an omitted, an extra or a swapped tap and the adjacent-key slip tail of section 62), so a slip in the prefix costs what it costs there and
  does not hide the word; a word under several hypotheses sums them. A literal-prefix list has nothing for "ont" heading for "international"; this finds it.
- `P(w | previous words)` is the language model's mass of the decoder (n-gram with the personal weight on top, so the user's own words are in it); the user's words
  that the dictionaries know (the small trie of section 12) are searched as a second lexicon with their stored frequencies.
- When the on-device model has answered at the word start, its view of the word reweights the n-gram: `P_ngram(w) (1 - a + a R)` with `R` the sum, over the prefixes
  of `w` that are tokens in the model's word-start table (the table of section 38, the first 1,024 tokens), of the token's probability over the n-gram's mass of the
  words below that prefix; `a` = 0.75. No model call is made: the table is read from the distribution of the call the next-word prediction already makes at the word
  start (with completions on, the request keeps it as key priors do; with next-word predictions off that request is the only model call a word start makes, as for key priors).
- Candidates are taken best first from the subtrees below the prefix hypotheses (touch score plus the n-gram's subtree mass, a priority queue, 40 words, at most 800
  trie nodes) and scored exactly.
Cost per key: one beam search over the m taps of the word (the key prior's), plus about 40 pops of the trie and the table walk for 40 words; no model call. Measured on
a server core (JVM, warm, 259,000 calls inside the simulation below, other jobs running): 1.4 ms mean (2.4 ms in a second run under more load); the phone has not been
measured (the live decision's own cost there is a few times the server's). It runs on the suggestion thread, never on the thread that types.

**Evidence** (`EvalMain cdump`, `CompleteDump.kt`; simulated typists on public text, model in the loop). Three typists (no slips, 0.3 % and 1.5 % of taps slipping to a
neighbor), two public texts (chat-like dialogue and casual comments), 3 seeds, 50,432 words found in the lexicon, 7,499 of them long (8 letters or more); the n-gram
and a 350M-parameter model read the true previous words. Today's strips are stand-ins (the keyboard's own: the two likeliest words that begin with the printed keys
under the taps, in n-gram order; the decoder's: its two best other readings). The simulated typist taps a strip word the first time the intended word is in a side slot
(a tap on it replaces the rest of the word and inserts the usual space): keystrokes saved = letters not typed. Absolute numbers are higher than a person's (the
typist scans the strip after every letter, the stand-in shares the n-gram that built the text's statistics); the comparison between rows is the evidence.

| strip after n letters | saved per word (all / long) | intended word shown after 2 / 3 / 4 letters (all) | (long) |
|---|---|---|---|
| today, keyboard's corrector | 2.20 / 3.75 | 47 / 52 / 53 % | 20 / 30 / 39 % |
| today, word decoder | 0.83 / 1.07 | 21 / 22 / 18 % | 0 / 0 / 0 % |
| one completion slot, keyboard's corrector | 2.53 / 4.85 | 51 / 60 / 64 % | 21 / 33 / 48 % |
| one completion slot, word decoder | 2.17 / 4.40 | 38 / 44 / 49 % | 14 / 25 / 40 % |
| two completion slots | 2.40 / 4.88 | 46 / 59 / 66 % | 16 / 28 / 45 % |

(one slot = the right one, the left unchanged; "saved" as a share of keystrokes: 35.8 % today with the keyboard's corrector against 41.2 % with one slot.) The ranking
alone, one slot against the literal-prefix list (1.79 saved per word, 2.88 long): touch term and n-gram 1.92 / 3.73, plus the model's table 2.13 / 4.28. Typists
(no slips / 0.3 % / 1.5 %): today 2.24 / 2.21 / 2.15, one slot 2.58 / 2.56 / 2.51 (the keyboard's corrector); weights (language-model weight 1 or 1.6, model share 0.5,
0.75 or 0.9) moved the saved keystrokes by at most 0.04 on the dev texts: generic values kept.
Two slots lose to one slot because the left slot keeps what the keyboard already offered there (a different word) and two completions are mostly the same family of
words. **Corrections**: with the decoder acting, a completion that took the second alternative's place for good (completions only) cost the correction its place: of the
words the decoder got wrong (about 2 to 3 % of words) the intended word was in a side slot for 76.6 % today, 58.4 % with completions only, 73.5 % with the ranking
below. So the slot is shared by one ranking: the same score also ranks words with exactly as many letters as taps (the near words a correction would offer); the right
slot takes the best word of that list that is not the typed string, the middle word or the left word, a completion only when it beats the near words. That still
costs 3 points of that 2 to 3 % (about 1 word in 1,300), which is why the switch is off by default: what Space commits, the middle slot and the typed string's place
are exactly as before, but the second alternative can be displaced.

**Behavior.** Setting "Show completions while typing" (`vb_completions`, default off; Text correction screen, last row, and the settings search). On: after each key the
right slot holds the best completion (a word with more letters than typed, or a near word of the same length when that ranks higher); picking it commits it with the
usual automatic space and is no correction (nothing is learned from it as one). With a correction pending the typed string stays at the left and the completion goes
right; nothing is added where the list has no right slot yet (the first free place is taken). Words typed with digits, hyphens or apostrophes, a resumed word, a
handle, a word with the cursor inside, batch input, incognito and private fields get none; at least two letters. The middle slot, `hasAutoCorrection`, the decision and
what Space commits are computed before and are not touched (`VbCompleteSuggestTest` compares them with the switch on and off). Turning it on builds the lexicon and the
n-gram as the repair of missing spaces does and keeps the model's word-start table for each word slot.
Counters (numbers only; counted in collected fields, never in private ones): `complete.shown` (a completion shown, once per word and distinct completion),
`complete.taken` (a shown completion picked), `complete.saved_letters` (their letters minus the letters typed), `complete.taken_long` (picks of words of 8 letters or
more), `complete.failed`; timing `complete` (n = taps).
Tests: engine `CompletionTest` (9), app `VbCompletePlaceTest`, `VbCompleteSuggestTest`.

**Not verified.** The keyboard's own strip is a stand-in (its real dictionary engine corrects spelling and uses the keyboard's user history); real people do not look at
the strip after every letter; the phone's cost per key; the model's table is missing for the first word of a field and while the model has not answered (the n-gram alone
then); the effect on typing speed and attention; a user's own taps (no private data was used: the simulated typists' touch statistics come from a fitted model).
## 79. Spelling mistakes as edits of the channel (branch p2-spelling, rule version 22)

**Question.** The decoder explains a typed string by finger slips (touch likelihood per tap, a slip tail to adjacent keys), missing or stray spaces,
apostrophes and hyphens, and, since section 10, by spelling mistakes priced by one flat rate per operation (a wrong vowel, another wrong letter, a
missing letter, an extra letter, a swap). How much of real misspelling does that leave, and can the spelling part be a proper channel (letters and
contexts priced from data, composed with the touch term) inside the same score (touch + n-gram + model)?

**Data (evaluation only, nothing committed).** Wikipedia "Lists of common misspellings / For machines" (CC BY-SA 4.0; split by position into part A,
used for the fit, and part B, held out); R. Mitton's files of the Birkbeck spelling error corpus (missp.dat: Birkbeck; aspell.dat; holbrook-missp.dat;
distributed by the author and the Oxford Text Archive for research use: used here for evaluation only, no data or derived numbers shipped); and the
public chat text of the simulator (section 1) for typos typed on keyboards. Pairs kept: right word in the 150,000-word lexicon, misspelling not, letters
only, 3+ letters.

### 79.1 The measured gap

Edit operations of the pairs (restricted Damerau-Levenshtein, one alignment per pair). "Slips" = every edit is a keyboard-neighbor substitution or an
extra letter next to a neighbor key (what the touch model and the motor moves already explain); "either" = only omissions, doubled-letter insertions and
swaps (both the thumb and the speller make them); "spelling" = at least one edit no slip explains (a non-neighbor substitution, an extra letter far from
its neighbors).

| List | pairs | 1 edit | 2 edits | more | slips | either | spelling |
|---|---|---|---|---|---|---|---|
| Wikipedia, part A | 2,051 | 85.9 % | 12.3 % | 1.9 % | 14.4 % | 31.6 % | 54.0 % |
| Wikipedia, part B | 2,062 | 86.0 % | 12.6 % | 1.4 % | 14.5 % | 33.3 % | 52.2 % |
| Mitton aspell | 487 | 53.4 % | 26.7 % | 19.9 % | 16.7 % | 21.5 % | 61.8 % |
| Birkbeck (missp) | 30,151 | 31.8 % | 24.7 % | 43.6 % | 12.8 % | 12.9 % | 74.4 % |
| Holbrook | 913 | 57.0 % | 27.8 % | 15.2 % | 11.4 % | 14.5 % | 74.2 % |
| typed chat text, 1-edit typos (1,793 tokens, 996 types) | | | | | 29.4 % | 9.4 % | 61.1 % |

(slips / either / spelling: shares of the pairs within two edits; the chat line counts out-of-lexicon tokens one edit from a word at least 300 times
as frequent, so it also holds variant spellings and non-native forms.) Operations of part B: letter missing 27.2 % (consonant 13.9, vowel 13.3), swap
13.3 % (i/e 1.8), doubled letter missing 10.9 %, neighbor substitution 10.2 %, vowel for vowel 9.3 %, doubled letter extra 7.5 %, extra letter next to a
neighbor 6.5 %, other substitutions 7.6 %, other extra letters 7.5 %; 1.9 % of the edits fall on the first letter (11 % of the letters).
Two-edit pairs spread over many combinations (part A: vowel and consonant missing 27 of 252, two cross substitutions 24, two doubled letters missing 11);
"a doubling moved" (tommorow) is not among the eight most common, so no joint operation was added.

What is corrected today: the decoder alone (n-gram, alpha 1.6, live margins) with the flat spelling model corrects 74.1 % of part B on clean taps
(77.8 % with motor noise), 39.8 % of aspell, 28.3 % of Holbrook, 23.1 % of Birkbeck; plain edit distance 2 (most frequent word within two edits,
no protection of intended words) 87.1 / 58.2 / 42.8 / 37.7 %. On the emulator (section 79.5) the keyboard's own corrector repairs 68 % of 120 held-out
misspellings, the decoder 64 % without the model and 75 % with it. "tommorow" and "definately" are borderline for today's decoder: in a sentence it
replaces them by 0.1-0.2 nats over the unknown-string margin; after other misspellings (no n-gram help) it keeps them.

### 79.2 The channel

`SpellingChannel` (engine, `Spelling.kt`), counts in `SpellingCounts.kt` (part A of the Wikipedia list, generated by the evaluation tooling):
four single-letter edits, each a probability per opportunity given that the word is misspelled, times one rate:

- substitution x -> y (26 x 26): count of x typed as y over the occurrences of x, shrunk toward its class (vowel -> vowel, consonant -> consonant,
  vowel <-> consonant) with one pseudo-event; keyboard neighbors are counted like any other pair (a/e, i/o are both neighbors and schwa confusions);
- omission of x: not doubled / one of a doubled pair, by letter, shrunk toward the vowel / consonant (doubled: all-letter) rate with two pseudo-events;
- insertion of y: per place; doubling the letter before it / any other letter, by letter, shrunk the same way;
- swap of two adjacent letters: i/e (40 of 140 i/e pairs in part A) and any other pair (250 of 16,399);
- the first letter: factors per kind from part A's first-letter counts (substitution 0.30, omission 0.04, insertion 0.11, swap 0.50, smoothed);
- rate 0.2 = the probability that a word like the list's (8 to 9 letters) is misspelled; a 4-letter word about half as often.

Composition with the touch term, inside the beam search (moves of `Decoder.expand`, the same edit limit of two): an omitted letter has no tap (the
channel's probability alone, added to the motor omission); an extra letter's tap is evidence for the key tapped: ln sum over keys y of P(extra y after
the previous letter) x density(tap | y); a substitution: ln sum over y of P(x typed as y) x density(tap | y) (both sums memoized per tap); a swap: the
channel's swap probability added to the motor swap. The prices at the shipped rate on centered taps (nats, flat model -> channel): "definately" a for i
-7.25 -> -5.37; "seperate" e for a -7.25 -> -4.91; "recieve" -3.97 -> -2.83; "tommorow" extra m -6.24 -> -5.17 and the doubled r -3.49 -> -2.89;
"ocasion" -3.49 -> -2.88. With the setting off (`channel` null) the decoder is the flat model exactly (unit test).

Candidates: no list of misspellings and no extra candidate generation; the trie search reaches every word within two edits as before, the channel only
changes the prices, so the beam keeps the right word where the flat prices pruned it.

**Speed** (`EvalMain spellspeed`, 3,006 tokens of public chat text typed with motor noise, both decoders interleaved on a loaded build VM): flat 1.89 ms
mean per token (p95 4.40), channel at 0.2 2.02 ms (4.64): +7 %; at 0.3 +15 %.

**Margins.** No margin of its own: a reading that uses a spelling edit replaces the typed string under the same rule as any reading (the unknown-string
margin of the decoder, the mixture's margin). A typed string the user's dictionaries know (names, their own words) keeps its stored probability and so
stays (unit test); the must-stay strings of the simulation are below.

### 79.3 Evidence on public text

Simulation (`LmExpMain sim` with `tdump chans=`, public test texts of the simulator, own and casual, typist with 0.3 % slips; real misspellings of part B
typed for 15 % of the words that have one: 706 tokens; plus two casual shards with must-stay strings): one decoder per channel variant on the same
tokens, the model in the loop (LFM2.5 350M Q4_K_M, SmolLM2 135M Q8), decisions replayed by the decoder's own rule (no model) and by the mixture (n-gram 0.2,
model 0.45, margin 0.5).

| Texts with misspellings (19,471 tokens) | misspellings repaired | wrong changes / 1000 typed right (n of 12,480) | other errors repaired | joined words repaired | words wrong |
|---|---|---|---|---|---|
| no model: flat 0.03 (today) | 86.3 % | 10.74 (134) | 90.4 % | 90.7 % | 4.27 % |
| no model: channel 0.2 | 87.3 % | 10.42 (130) | 90.2 % | 90.4 % | 4.30 % |
| no model: channel 0.3 | 88.7 % | 10.58 (132) | 90.2 % | 89.7 % | 4.27 % |
| LFM mixture: today | 90.2 % | 7.53 (94) | 92.7 % | 92.2 % | 3.22 % |
| LFM mixture: channel 0.2 | 90.9 % | 7.05 (88) | 92.5 % | 91.2 % | 3.25 % |
| LFM mixture: channel 0.3 | 91.2 % | 7.45 (93) | 92.5 % | 90.7 % | 3.28 % |
| SmolLM2 mixture: today | 87.5 % | 7.05 (88) | 92.3 % | 91.0 % | 3.42 % |
| SmolLM2 mixture: channel 0.2 | 88.4 % | 6.81 (85) | 92.2 % | 90.9 % | 3.41 % |

Must-stay set (4,876 tokens, 242 must-stay strings, 52 out-of-lexicon intended words): wrong changes no model 70 -> 64 (must-stay changed 26 -> 22),
LFM 39 -> 39 (6 -> 6), SmolLM2 39 -> 39 (4 -> 4). Intended out-of-lexicon words changed (texts above, 289): no model 70 -> 69, LFM 50 -> 43, SmolLM2 36 -> 33.

Held-out lists, decoder alone (clean taps / motor noise): Wikipedia part B 74.1 -> 79.1 %; aspell 39.8 -> 49.6;
Holbrook 28.3 -> 33.0; Birkbeck 23.1 -> 26.5 (channel 0.3: 81.4, 53.3, 34.3, 28.4).

The gain is small on the simulated texts because the flat model already repairs most common misspellings; it is larger on the lists of harder words
(aspell, Holbrook, Birkbeck: +5 to +10 points), where the letter and context priors matter. Wrong changes do not rise at 0.2 (134 -> 130, 94 -> 88, 88 -> 85); other errors and joined words
lose 0.1-1.0 points (1 to 6 tokens), words wrong move by -0.01 to +0.03 points. Shipped: rate 0.2, setting on.

### 79.4 The setting, counters, inspector

- Setting "Correct spelling mistakes" (`vb_spelling_channel`, Text correction, last row; default on): every decoder of the keyboard (live decision, shadow,
  key priors, joins, inspector) is rebuilt with the channel when it changes; off = the flat model of section 10 exactly.
- Rule version 22.
- Counters (export, no strings): `decoder.spelling.repaired` (the live decision committed a reading that used a spelling edit), `.repaired.s|o|x|w` by
  the kind of its first spelling edit (letter for another, left out, extra, swapped), `decoder.spelling.restored` (the user restored the typed string).
  The edits are found by `Decoder.editsOf` (a small alignment of the output over the taps with the search's own prices) when the output differs from
  the typed string.
- Decision inspector: next to each one-word reading, its edits, each marked (spelling) or (thumb): "definitely  (a for i (spelling))".
- Tests: engine `SpellingChannelTest` (the fit, repairs on clean taps, edits reported, an extra tap is evidence for its key, off = flat model exactly,
  intended words and known strings stay, edit limit), app `VbSpellingTest` (counters, setting).

### 79.5 Emulator

120 held-out misspellings of part B (4 per line, key centers, the replay rig), the build before (keyboard's own corrector / decoder / decoder + model):
82 / 77 / 90 corrected (68 / 64 / 75 %); tommorow kept / kept / corrected, definately corrected / kept / corrected. This build,
decoder without the model: setting off 77 (the same output, word for word, as the build before), setting on 89 (74 %; kept as typed 34 -> 24, other
words 9 -> 7); the 18 control words typed right stay right in every run; definately corrected, tommorow (first word of a line of misspellings, no
context) still kept, while in "the definately and tommorow" both are corrected with and without the channel (the channel adds 1.75-2 nats to the
right word's touch term: definitely -7.25 -> -5.25, tomorrow -9.75 -> -8.0). With the model (LFM2.5 350M imported, the cascade on), two runs each: setting off 86 and 91, on 86
and 88; kept as typed 12-19 either way; the model's timing moves single words between runs, so this sample does not separate the two (the simulation
above: +0.7 to +0.9 points). The first run of the setting on directly after the inspector check below matched the keyboard's own corrector word for
word (the decoder did not act in that run; cause not found; the rerun from a fresh install acted). Decision inspector: typing "definately" with the inspector on,
the panel's chosen row reads "→ definitely  (a for i (spelling))". 0 crashes.

### 79.6 Not verified

Typing on a phone by a person who misspells (the counters will say how often the channel acts and is undone); the priors come
from a list of common misspellings of edited text, not from phone typing; multi-letter phonetic edits (ph/f, tion/sion) are two or more single-letter
edits and stay expensive; the speed on a phone (measured on the build VM).

## 80. Small items: settings placement, hint symbols that follow the letters (branch p2-smallitems)

- "Show key shapes" and "Glide between key shapes" sit on the Vibeboard data screen right after the "Key targets" setting (they were at its end). Both stay findable by title and in the settings search.
- The width sliders of the 123 key and the comma key were checked in one-handed mode: the bottom row fills the narrower keyboard at every slider position tried (no change needed).
- "Hint symbols follow the letters" (`vb_hints_follow_labels`, off by default): with moving key labels on, the small symbol at a key's top right is drawn moved by the same amount as the letter ([KeyLabels.followDelta] shortens the common move so that the symbol's box stays inside the key, so the symbol and its letter keep their printed distance and cannot cover a neighbor's label). One arithmetic call per hinted key while drawing, only when the setting and moving labels are on. Off: drawing is exactly as before.

## 81. Posture: one thumb, side unknown (branch p2-posture2; no schema change, counters only)

Section 63's detector tells one thumb from two by timing and rollover; it tells the right thumb from the left only by the angles of the touches on
the far half, and only to the extent those angles differ from what the two-thumb halves taught it. So there are stretches in which one thumb is
likely but neither side reaches the threshold (`PostureDetector.DECIDE_MIN`, 0.6). Until now those taps were decided with the two-thumb centers.

**The state.** `PostureDetector.oneSideUnknown(post)`: the deciding posture is two thumbs, yet P(right) + P(left) >= `ONE_MIN` (0.75). A side at
the threshold wins as before, and two thumbs stay two thumbs. In that state the decision uses `VbPosture.unknownTable`: for every letter key,
`PostureCentres.mixUnknown(two, right, left, wRight, UNKNOWN_SHRINK)` = the two-thumb center moved 75 % of the way to the mix of the right-thumb and
left-thumb centers, weighted by the one-thumb posterior's right share (in tenths, cached per layout; rebuilt when one of the three tables is).
Each of the three tables is itself the pooled center shrunk by the posture's own taps (section 63), so a thumb without data contributes the
pooled value, and the mixture needs no table of its own: when the angle evidence has not told the sides apart, the soft attribution gives both
one-thumb tables the same taps and the mixture is the pooled one-thumb center. The space bar is not moved. Switch: the existing "Key centers per
posture" (`vb_posture_touch`); off: pooled centers exactly. The decision rule of the cascade is unchanged (no `RULE_VERSION` change).

**Choices.** A mixture of both one-thumb models and a pooled one-thumb model (the right and left sums together) gave the same keys in the
simulation (their sums are the same taps), so the mixture is built as the posterior-weighted one: it keeps working when the angles do tell the sides
apart partly. Shrink 0.75 and the 0.75 threshold sit where the simulated typist's one-thumb stretches gained most per two-thumb tap put at risk: a
smaller shrink gains less, a lower threshold decides more two-thumb taps with one-thumb centers. The swipe evidence weight stays ln 3: swipe rows
carry neither the posture nor the order, so it cannot be fitted from an export, and in the simulation a weight anywhere from ln 1 to ln 10 moved
the wrong keys per 1,000 by under 0.2 for any assumed swipe share of one-thumb and two-thumb typing.

**Test hook.** `vb_posture_test` = `one` forces the posterior to two 0.2, right 0.4, left 0.4 (this state).

**Counters** (no schema change). `posture.deciding.one_unknown` (taps whose decision used the mixture: shadow or switch on),
`posture.one_side_known` / `posture.one_side_unknown` (taps with P(one thumb) >= 0.5 whose side did / did not reach the threshold);
the shadow of labeled taps is split by the state of the decision: `posture.shadow.*` (one thumb, side known), `posture.shadow_unknown.*` (side
unknown, mixture), `posture.shadow_two.*` (two thumbs), each with `.taps`, `.decided`, `.differs`, `.posture_right`, `.pooled_right`. The analysis
(section 21 of the export analysis) prints the net keys right per state with its 95 % interval, so the next export shows whether the posture centers
help with the side known, with it unknown, and with two thumbs separately.

**Badge.** "1 thumb (side?) 80% *": the star marks that the mixture decides (switch on and the one-thumb probability at `ONE_MIN`).

**Tests.** `PostureTest` (the state's rule, the mixture arithmetic, without learned angles one thumb is decided with the mixture and two-thumb typing
never is), `PostureStoreTest` (the table between the two one-thumb tables and shrunk toward two thumbs, the space bar unmoved), `PostureLabelTest`.

**Not verified.** On a phone with real one-handed typing: the shadow counters above are the measure. The angle evidence itself is a separate
weakness (a grip whose angles resemble the other half's is called with confidence); seeding the detector from the calibration rounds is not built.
- Address fields (web-address fields covered by `vb_offsets_in_url_fields`): the key shapes and the overlay show the regions that decide there (the learned centers of the ordinary layout without context, the zero-prior regions); the overlay line says "address field". A Firefox address bar is recognized as an address field whatever variation it declares (a text field of an `org.mozilla.*` app with the Go action, single line; password and e-mail fields are decided first). The ordinary layout's touch model is made on demand (off the main thread) when an address field opens before any ordinary field, so the first address field has the learned centers too. The test hook's log line also appears in address fields (`url=1 alias=0|1`). Nothing typed there is learned or stored.

## 82. The model's letter table, asked at the touch-down of Space (branch p2-spacetouch, export schema 39)

The model's letter table for the next word (sections 38, 76) was asked when the previous word committed, that is when the finger left Space (or a mark). On a phone the table is ready at
about 69 to 72 % of word starts: the gap before the first letter is under 125 ms for about 30 % of them and the table arrives about 123 ms after its request.

**Speculative request.** `VbTouch.downKey` tells `VbPredict.specAtDown` which key went down. For Space and the marks that end a sentence or a clause (`. , ; : ! ?`) with a word composing, the input
logic (`InputLogic.vbSpeculateAtDown`) asks `VbPredict.keyTableSpeculate` for the table of the text the key will leave: the text before the composing word, the word the commit would leave there
(the strip's automatic correction when the suggestions of the word's last letter are in, else the typed word), and the key's character. `ModelKeyPriors.speculate` makes the request as a
table job (purpose CONTEXT: it runs before the prefetches and after a pending decision, a running decision is never aborted, a running prediction or shadow job yields as for every table request)
about the press time of the key earlier than the commit. The answer is built into a table and kept with the speculation, not in the word slot (the slot of the word being typed is not the next one).

**At the commit.** `keyTableAtWordStart` reads the real text and first asks `ModelKeyPriors.adoptSpeculation`. Same text (up to trailing spaces: a mark and the space after it read the same words):
the speculation becomes the request of the new slot, its ledger starts at the speculative request (so `tblage` in the hook counts from the touch-down and `lead=` says by how much), a table that has
arrived is held at once, and nothing is asked again (no extra request when the speculation is right). Different text, which is what a correction does (the strip changed the word, the cascade's
decision came late, a pick, another mark, a join of stray spaces): the speculation is dropped and aborted in the engine (`LlmEngine.cancelTable(job)`: a waiting job is answered "superseded",
a running one is canceled; no other job is touched) and the commit asks for the real text as before. A table job that is newer than a running table job aborts it too (only the newest
slot can use an answer). A speculation that no commit takes up (the finger slid off, a long press on Space, the word went on with another key: `discardSpeculation("moved")` at the next
input event, or after 700 ms at the next touch) is dropped the same way. A late answer to a dropped speculation is nobody's: it is not counted as stale for the word slot now.
The context the model reads for the next word depends on the committed previous word, hence the comparison of the whole text; the table of a corrected word is never taken from the
speculation about the typed one.

**Two gaps of section 76 closed.** (1) Slot of the first character: a word's table belongs to its slot (`KeyPriors.slot`), which changed whenever the previous words read differently. They read
differently between the state of a word start and the state with its first character after a line break (three words before the break at the start, none once a letter is composing), and a first
character from a long-press popup or a text input has no start state of its own: the slot changed at the first character, the table's answer was thrown away as stale and the rest of the word had no table. The
first character of a word now keeps the slot of the word start (a later change of the words before still starts a slot). (2) Letters typed into a re-opened word: the collector keeps no taps for it
(`TapsWhy.RESUMED`, or `NON_TAP` without entries for a word whose positions were lost), so only the first tap after the cursor move had a prior; the letters are now taken as tapped at the key centers
of the layout shown, as the state after the move already did (`KeyPriors.reopenedTaps`), and with the cursor inside the word the state is that of the letters before it (`InputLogic.vbKeyPrior`).

**Test hook line**: ` lead=` (ms by which the first request preceded the slot's start; the speculative request), and ` kind=spec`.

**Export (schema 39)**: counters `prior.first_age.KIND.R|P.BIN` (the age of the table's request at the first tap of a word, bins from the export key `key_table_first_age_edges`, table there or not,
by who asked) and `prior.first_age.N`; `pred.spec.*` (asked, hit, hit_ready, wasted with its reason, wasted_ran, canceled, failed), `pred.key_table_spec`; timing stage `key_spec_main`. See
docs/vibeboard-collect-schema.md; analysis `--tableage`. RULE_VERSION and the key decision's version are unchanged (when the table is there changes, not the rule).

**Tests**: ModelKeyPriorsSpecTest (taken over with an answer before and after the commit, dropped on a correction without a stale mark, replaced, moved, expired, failed job, age bins, the first
character's slot), KeyPriorsCtxGapsTest (letters typed into a re-opened word), EngineTableTest (a newer table request aborts a running one; `cancelTable` drops a waiting and aborts a running request and
touches nothing else, a pending decision included).

**Hidden switch** `vb_table_speculate` (adb; default true): false asks nothing at the touch-down (the behavior of section 76), for measuring on a phone with and without.

**Emulator** (synthetic typing, the driver of section 76, 100 or 50 words of the same script, press 45 ms, tap cycles 220 to 450 ms; the emulator's model needs about 270 ms per table request, ten times a phone's,
and its word decisions about 1 s, so the model is the bottleneck below about 450 ms per tap and the numbers are NOT the phone's):
* Speculation made: 712 requests over six installs of the same script (about 119 different words), all taken over by the commit (2 or 3 of every 118 with the answer already there), 0 dropped; corrected words (typos
  the strip corrected) were asked for with the strip's correction, so the committed text was the speculated one every time. The commit's own request was needed only for the 48 word starts where no
  speculation had been made (after Enter, a pick, a cursor move). Lead of the request before the commit: p50 55 to 58 ms (the press time of the driver, 45 ms, plus the key release's handling). The main
  thread's share of one request (`key_spec_main`): mean 0.1 ms. A dropped speculation (the correction path) is covered by the unit tests only: this typing never produced one.
* Word starts with the table at the first tap: not resolved. Same build, different installs: up to 17 points apart at a tap cycle of 300 ms (34.1 and 17.4 % for the baseline with the cascade off, 16.3 and 18.5 %
  with it on; at 450 ms 85.9 to 91.3 %, except one install with a model 45 % slower: 39 %). Baseline (phase2a-112) against this branch, pooled over the runs at 300 ms: about 20 % against 15 %; at 450 ms 86 to 91 % for both:
  within that spread, not shown to be an effect either way. The request-to-arrival time of a speculative table was longer by about its lead (p50 324 ms against 269 to 273 ms at a 450 ms cycle), that is: the table
  was there at the same time after the commit as before. Not explained: the first candidate is the model's job competing with the key prior's computation ahead, which starts at the same touch-down
  (8 vCPUs shared by a four-thread model, the key prior, the typing driver and the emulator itself). On a phone, where a table takes 30 to 60 ms and the queue is idle, the lead should count in full; that is
  to be read from the user's next export (`--tableage`), not from this emulator.
* From the distribution of gaps between a word's first tap and the slot start in simulated typing, a table that arrives 60 ms earlier leaves fewer word starts without it. An estimate from marginal distributions, not a measurement; no numbers from typing on a phone are recorded here.
* Model time per 100 words (`battery.model`, same script, same pace, cascade off, 128 words): baseline 459 and 470 s CPU, 173 and 177 s wall; this branch 468 and 540 s CPU, 177 and 199 s wall; table requests
  per 100 words 547/501 against 448/463 calls: no more calls because a speculation replaces the commit's request and none was wasted; the spread between installs (the model's speed) is larger than the difference.
* Words after a line break, a popup character or a cursor move: word slots changed at the first character in the baseline, the table was asked for but never used (`tbl=never` at 293 of 8,440 taps in 18 baseline runs, 3.5 %; for example 51 of 639 in a run with long presses and cursor moves, and `stale` 30) against 18 of 7,740 taps in 17 runs of this branch (0.2 %; all after a cursor move into a word: a word re-opened by several moves in a row is asked for only at the last, not looked into). Taps without a prior in the run with cursor moves 41 -> 28 of 639 (letters typed into a re-opened word or a word with lost positions 18 -> 0; the rest: running or locked computations and apostrophe words).
* Crashes: 0 in every run.

## 83. Posture: which thumb (branch p2-posture2, second step; no schema change, counters only)

Sections 63 and 81 left a weakness: the right thumb and the left thumb were told apart by comparing a far-half touch's angle with the angles
learned for the two halves under two thumbs, on the assumption that a thumb keeps its angle when it reaches across. Calibration rounds showed the
assumption fails for some grips: a thumb reaching across spreads its angle, and the near half's angle can change in a one-handed grip. The half
whose two-thumb angles are broad then makes every tap look like "the other thumb", and the more taps were learned the more confidently the detector
named the wrong side. (Not a sign or axis convention: the angles of the thumb's own half agree between two-thumb typing and its round.)

**Which thumb, now.** The side evidence only splits the one-thumb probability between right and left (`PostureDetector.splitOneThumb`: the odds
change, P(one thumb) does not), so one thumb versus two stays decided by timing and rollover alone and a wrong side can no longer make two-thumb
typing look like one thumb.
- With the person's calibration rounds (a right-thumb and a left-thumb round, each with at least 8 letter taps on each half, touch ellipse reported):
  `SideModel`, built by `VbPosture.buildSide` from the stored rows (nothing new is stored; rebuilt when a round is redone or deleted). Per thumb and
  half: the angle (12 bins over the half turn, smoothed around the circle), the minor axis and the pressure (normal distributions, spread shrunk
  toward both thumbs' spread on that half). A tap's evidence is the log likelihood ratio of right over left, times 0.5, at most 2 nats.
- Without them: only a tap on the right half counts, its angle compared with the two halves' learned angles as before; a tap on the left half
  gives no side evidence. The calibration data showed the right-half comparison to be reliable and the left-half one not, so the detector stays
  "side unknown" (section 81) rather than guess.
Counters: `posture.one_side_calibrated` / `posture.one_side_proxy` (taps with one thumb likely, by the source of the side evidence).

**Evaluation** (one person's calibration rounds, held out by blocks, aggregates only in the project notes): the side is called correctly far more
often with the model than with the old comparison, and two-thumb taps are never taken for one thumb by it. Landing offsets were tried and not
used (they need the intended key and added little); about 30 taps per thumb are enough for the model, more do not help within a session.

**Tests.** `SideModelTest`, `PostureTest` (each thumb named with a model, two thumbs stay two, the side evidence leaves P(one thumb) as it is, no
calibration: a spread right-thumb angle on the left half is never called left), `PostureStoreTest` (the model from stored rows, the store's rows).

**Not verified.** Real one-handed typing: the shadow split of section 81 shows it. The calibration is one session; a different grip on another day
may need a redo.
## 84. Two models at once (schema 40)

**Purpose.** To judge a candidate language model, the user wants to test it against the current one directly, on the same words, instead of switching models and comparing different stretches of typing.

**The slot.** A comparison model is a second file chosen at the end of the Language model screen. It is off by default (a switch next to the slot). The live model keeps deciding exactly as before: nothing the comparison model computes ever reaches the strip, the commit or the learned data.

**How it asks.** Once the live model has answered for a word, the comparison model is asked the same candidates after the same text. It runs at the lowest priority on its own worker thread and starts only when the live model has nothing queued; otherwise the word is counted as skipped (status 2). Any live request aborts a running comparison call; that word is counted as not answered (status 4). A comparison model that is not loaded gives status 3. Each model uses its own catalog weights; the comparison model's rule never uses the user's custom or learned weights.

**The per-word record.** The decoder row's `dual` element (see the collect schema, schema 40) holds numbers only: the reading each model's rule would commit, its margin in 0.25 nat steps, whether its answer was there in time, each model's call time, which reading matched the text the user finally kept, and how the word ended (kept, restored, fixed later, taught). It covers only words the live model was asked about, because the comparison model is asked only after the live one has answered. "In time" for the live model is the wait budget as before; for the comparison model it is hypothetical: the live turnaround with the live model's own call time replaced by the comparison model's.

**Next word.** On a sample of words both models are also asked for the next word after the same text. This is each model's own top words, not what the strip shows (which is the live model's, mixed with the other sources). The export counts the actual next word being the top 1 or among the top 3 for each model and the words only one model got right (`dual.pred.*`).

**Swap.** The swap action exchanges the roles: the comparison model becomes the live one and the live model the comparison one. Both stay loaded and nothing restarts. If the comparison switch is off, the old live model unloads after the swap.

**Memory.** The second model is resident while the switch is on. It unloads per the idle-unload setting, like the live model, and is unloaded at once when the switch is turned off. Measured on the emulator (x86, distilgpt2 live 91 MB file, a 41 MB model as the comparison model): process PSS 275 MB with one model loaded and 314 to 319 MB with both, resident set 406 MB and 445 to 447 MB; after the switch is turned off the second model is unloaded again (406 MB). The comparison model costs about its file size plus its compute buffers.

**Private fields and quiet mode.** In private fields and in quiet mode nothing is asked and nothing is recorded for the comparison model.

**Native slots and CPU.** The engine has two native model slots, one per role. CPU is accounted per model by thread name (`dual.live.cpu_us`, `dual.cmp.cpu_us`); on the emulator (150-word windows, predictions on, every-word asking on) the comparison model used 9.5 s of CPU per 100 words against 73 s for the live model (per call 121 ms against 302 ms; the guest does not speed up with threads, so only ratios carry over), and the whole process 222.4 s per 100 words with the comparison on against 220.1 s with it off (within the noise between two windows). On the same run 258 of 681 comparison requests were skipped because the live model had work (the emulator's live calls are slow: a phone leaves more idle gaps), 11 were aborted by live work, none failed.

**Reading the result.** The analysis (section 26 of the export analysis, `--dual`) prints coverage by status, how often the two readings agree, among the disagreements who matched the final text (with a 95 % interval and the net), the same by how the word ended, by word length and by in-time cell, how often each model would replace the typed string and how often that replacement was right, the cost per model, and the next-word hits with the paired difference.

**Limits.** The CPU time of the two models can overlap for a few milliseconds when live work arrives while a comparison call is still running. The comparison model's weights are the catalog's and were never fitted on this phone, so a comparison model that decides differently may do so partly because of its weights rather than its text model.


## 85. Paste in the suggestion strip (setting `vb_strip_paste`, branch p2-paste)

**What HeliBoard does.** After a copy, `ClipboardHistoryManager.getClipboardSuggestionView` builds a chip that replaces the whole strip (`setExternalSuggestionView`)
whenever the strip is made "neutral" (`setNeutralSuggestionStrip`, the first strip of a field) and for 3 minutes after the clip's timestamp. Vibeboard's strip
fights it in three ways: the sentence-start predictions of an empty field arrive a moment after the field opens and are set straight into the strip
(`vbPredictAfterStrip`, no clipboard check), so they replace the chip; completions and predictions replace it from the first letter; and with "Auto show toolbar"
the toolbar takes the row at a line start.

**The setting** "Paste button in the suggestions" (`vb_strip_paste`, Text correction, last row, in the settings search, default on). With it on HeliBoard's chip is
never built (one paste affordance only) and a paste chip takes the RIGHT slot of the strip (the third suggestion's; the two other slots keep their suggestions; with
one suggestion it keeps two thirds, with none or punctuation the right third is the chip). The chip is a paste icon and a preview of the clip (whitespace collapsed,
at most 40 characters, ellipsized to the slot); an image clip shows "Image". Tapping it pastes exactly as HeliBoard's chip does (`onTextInput`, or the paste key
for an image). Never in password fields (also not masked); a clip whose description carries `android.content.extra.IS_SENSITIVE` shows the icon and four dots,
never any of its text or its length.

**The life of the chip is a function of events on the clip, not of time** (`PasteOffer`, unit tests one per event):
- a copy (a different clip timestamp than the offer's) creates an offer; a newer copy replaces the offer;
- the offer is shown whenever a text field is open, no word is being composed and nothing is selected, and nothing was typed in the field since it opened (or since
  the copy: a copy made inside the app while the keyboard is open shows it at once, in the strip on screen);
- it ends when the clip is pasted (the chip, the paste key, a pick from the clipboard history of the same text), when a character is typed or a swipe is started
  while the chip is visible (the user chose not to paste: not offered again for that clip, also not when the field is emptied), when the chip is swiped sideways
  or long-pressed away;
- typing while the chip was NOT visible (another word being composed, another field) does not end it: it is there again when the next field opens;
- nothing is removed by time. The only thing kept is the timestamp of the last ended offer (`vb_strip_paste_ended`, a number, no text), so a restart of the
  keyboard does not bring an ended offer back. A clip that was never offered (copied while the keyboard was not running) is offered at first sight.

**HeliBoard's own 3-minute limit is not used.** Public documentation of Microsoft SwiftKey says only that the last copied clip can be shown as a quick paste
option in the prediction bar (Rich input, Clipboard, "Show last copied clip as quick paste option in prediction bar"), that unpinned clips expire after 1 hour
and that a newer copy replaces the clip; it says nothing about when the shortcut leaves the bar and nothing about sensitive clips or password fields. Differences:
here no expiry at all, and typing with the chip visible ends the offer.

**Counters** (no schema change): `strip.paste.pasted`, `strip.paste.dismissed`, `strip.paste.typed_instead`. **Not verified:** a paste made by the editor's own
menu (long press in the text) is invisible to the keyboard, so that offer stays until the next event; apps that restart input on every keystroke reset the "typed
since the field opened" count each time (the chip is hidden by composing then anyway).

## 86. The model for one-letter words (rule version 23, branch p2-paste)

**Today.** A one-letter token is decoded (one tap is enough since rule 8) and the cascade never asked the model about it (`MIN_LETTERS` 2): the decoder alone decides
with the extra margin `SHORT_MARGINS[1]` 2.5 and the protection of the chat letters u r y k n c b. The model was never asked, not outweighed.

**Evaluation** (public text, the typist's touch statistics from an export on the simulator only, model in the loop, `TailDump` with `ctxtext=1`; 39 shards,
201,000 tokens; the replay reproduces the decoder's own decision for all but 0.007 % of tokens). Must-stay sets: mathematical abstracts (arXiv) and Mathematics
Stack Exchange text (CC BY-SA, evaluation only) cleaned to lower-case prose with lone-letter variables kept, 17,298 one-letter tokens (6,365 variables, 4,114
chat letters, 4,943 a / i, 350 slips of a / i). Rows: today (decoder alone) against asking the model at every one-letter token with extra margin g, against
asking only where the decoder is unsure within t nats:

| rule (MATHVAR, 17,298 one-letter tokens) | slips repaired /350 | variables changed /6,365 | chat letters changed /4,114 | wrong tokens vs today |
|---|---|---|---|---|
| today, decoder alone | 320 | 287 (4.5 %) | 9 | 0 |
| model at every lone letter, g 2.5 | 292 | 26 (0.4 %) | 4 | -214 |
| g 3.5 | 273 | 12 (0.2 %) | 2 | -181 |
| g 5 | 229 | 3 (0.05 %) | 1 | -132 |
| model only where unsure, t 6, g 2.5 (shipped) | 299 | 34 (0.5 %) | 4 | -213 |
| t 4 | 313 | 107 (1.7 %) | 4 | -171 |
| t 2.5 | 320 | 265 | 10 | -24 |

Today's harm is mostly f to "of" (55 of 1,038 f), s to a (69 of 430), q to a, m to "me", t to "it". Other sets (wrong tokens vs today, t 6): own text -0 (of 20,027
words), casual +3, casual with must-stay strings +4, the held-out mathematical test text -4. A hand-made context rule (after let, for each, where, if, then ... a lone
letter other than a / i is never replaced) was worse than the model's own context: it removed 40 % of the repaired slips and kept the harm at 160 variables.

**Shipped.** `CascadeRule.asks`: a lone letter is asked about only where the decoder is unsure with `ONE_LETTER_THRESHOLD` 6 nats; the decision is the mixture with the
margin 0.5 + 2.5 as for two-letter words. Cost: 0.4 to 2.7 requests per 100 words in ordinary text, 0.7 to 9 in mathematical prose (the model costs about 30 to 45 ms
a request on the phone, against 80 to 90 requests per 100 words today). Rule version 23. Variables inside a formula are not evaluated (the corpus has no formulas:
sentences with symbols were dropped), nor are initials (not identifiable in the dump).

## 87. What the user fixes by hand: the fix log, and how fast a fixed string loses its protection (branch p2-fixlog, export schema 41)

**Why.** An analysis of the exports (words the user fixes by hand later) could not tell most fixes apart: the export holds no final word, so a fix whose final word is
among the decoder's top candidates showed only that the final word trailed by some nats, and a fix whose final word is not among them showed nothing about the edit.
The phone can compare the strings; this section records what it computes, as numbers, and discards the strings.

**What is recorded.** For a word the user changes by hand afterwards (the word is re-opened and committed as another word, deleted and retyped, another word is picked from
the strip) and for a correction the user restored, the decoder row's last element `fix` (31st, named in `decoder_fields`; null for every other word). Thirteen numbers:
`how` (1 the correction was restored, 2 a strip pick, 3 re-opened and committed as another word, 4 changed otherwise), `rank` (the final word's index in the decoder's full
ranking at the decision, 0 first, -1 not a candidate; the logged `candidates` list holds only the top five and the typed string), `lead` (the final word's score minus the score of
the word the decoder output, nats in 0.25 steps; negative: it trailed; null: not a candidate), `cls` (edit class from the typed string to the final word), `corr_cls`
(from the typed string to the committed word; 0 when the typed string was kept), `dict` (the final word is in the main dictionary: 1, in the user's store: 2, both 3,
neither 0; the user's store is what the decoder had as a user word at the decision, the keyboard's user dictionaries and the personal store's known words, or for a word
that was no candidate the personal store as it is now; the keyboard's history is not asked, since a word committed just now is in it), `len` (its letters), `typed_status` (the typed string in the personal store when it was decided: -1 no store
in use, 0 absent or kept once, 1 known, 2 doubted, 3 vouched), `typed_uses` and `typed_fixes` (its kept uses and the fixes counted against it, 0..15), `asked` and `in_time`
(the model was asked about this word, its answer was in time; -1 not recorded), `posture` (0 two thumbs, 1 right, 2 left; +3 one thumb assumed without knowing which).
A restored correction has `cls` 0 (the final word is the typed string) and the decoder's change in `corr_cls`; a correction fixed later carries both. No event is opened in a
private field, so nothing is recorded there.

**Edit classes** (`EditClass`, from the typist's side: an insertion means the typed string has a letter too many): 0 the same string (the style of an apostrophe apart),
1 one letter replaced by the letter of a neighboring key, 2 one letter replaced by another, not a neighbor, 3 one extra letter, 4 one letter missing, 5 two adjacent letters
swapped, 6 a doubled letter that is single in the other string (either way), 7 a space only, 8 an apostrophe only, 9 a hyphen only, 10 capital letters only, 11 two or three
edits (at most half the longer string), 12 anything else. Neighbors come from the geometry of the layout the word was typed on (same or adjacent row, at most one key apart),
the standard rows where there is none. The classifier runs when the word is final, on the two strings in memory, and the strings are dropped with the event. The full ranking
and the typed string's store entry are kept in memory from the decision until then (a reference to the decoder's own list; nothing is copied or stored).

**Reading it.** Counts by kind, class, rank and lead bands, dictionary, length, store status, model asked and in time, and posture; the rate of fixes by the typed string's
store status; for known strings the uses and fixes they had. Exports hold rolling windows of the newest words: overlapping exports count a word twice.

**Does a string the user fixes lose its protection fast enough?** The store knows a string from its second kept use (a slip-like use counts half) and the decoder then
protects it as typed (margin 3.5, section 66). Today's rule, as a unit test (`FixProtectionTest`): a string stops being known when its fixes exceed half its kept uses, so
a string kept 2..8 times needs 2, 2, 3, 3, 4, 4, 5 fixes; one fix never removes the protection of a string kept twice or more. And a fix is counted only against a string
that was KEPT: a word rejected while still the recorder's pending word (typed a moment ago, before the next word is learned) is only unlearned: no use, no fix. A known string
that the user rejects right after typing it therefore keeps its protection however often that happens. The counters `personal.fix` and `personal.fix_unknown` say how many fixes
were counted and how many of them made a known string unknown. The rule was tuned on public text (section 66: fix share 0.34..1 on held-out writers, 0.5 chosen), where the
simulated slips and the user's fixes are assumptions. **No rule change** (a lower share, or counting the rejection of a known pending string as a fix, would speed it up but delays
genuine words by one to two fixes each; to be decided from real numbers). What now exists to decide
with: the counters `personal.fix_pending` and `personal.fix_pending_known` (rejections of a just-typed string, of a string the store knows), and in the fix log `typed_status`,
`typed_uses`, `typed_fixes` of every fixed word, so the next export says how many fixes hit known strings, how many uses and fixes those strings had, and whether the first fix
or the second removed them.

## 88. Completions: one slot by expected benefit (branch p2-complete2, rule version unchanged: no decision rule of the decoder or cascade changes; counters only)

Section 78 gave the right slot of the strip to the likeliest candidate of one list: completions and near words of the same length ranked together by the
score of the taps and the word. With the decoder acting that ranking cost the strip some of its correction reach: when the decoder's main guess was wrong, the
intended word was in a side slot less often than before. This section changes how the slot is decided; the setting, the layout (left slot, center slot,
what Space commits) and the pick behavior are those of section 78.

### 88.1 The rule

1. Candidates: the words `Decoder.completions` returns with no minimum of extra letters (up to 8: near words of the same length and longer completions).
   Their scores are log probabilities of the taps and the word together, so the softmax over the list reads as the chance that each word is the one meant.
2. Benefit of a candidate = its chance times what it gives the user: the letters not yet typed for a completion (a pick commits the word and a space, so the
   saving is the length minus the taps), plus `CompletionRank.MISS_COST` (14 keystrokes: deleting the typed string and typing the word again, about a long
   word's worth) when the candidate's first letters differ from the typed string, which makes it a correction. `CompletionRank.byBenefit` sorts by it.
3. Guard: the decoder's own alternative that would stand in the right slot is kept there, with no completion, when its share of the decoder's readings
   (`DecodeResult.share`, the softmax over the readings' scores) is at least `CompletionRank.ALT_GUARD` = 1 %.
4. Otherwise the first candidate of the benefit order that is not the typed string, the center word or the left word takes the slot.

Only the choice of the word for the right slot changes: `LiveDecoder.complete` returns its list in benefit order, `LiveDecision.guarded()` names the protected
alternatives, `VbComplete.place` keeps index 3 when it holds one.

### 88.2 Measurement

Same simulation as section 78 (public text, two kinds of text, three simulated typists, the bundled model in the loop, the decoder acting; strips computed after
every tap of a word that is in the lexicon). The first 18 runs (seeds 1,000k + 41 and 1,000k + 541) were used to choose the rule; 18 further runs with new
seeds (1,000k + 7,041 and + 7,541) are held out. Saved = keystrokes saved per word, all words / words of 8 or more letters; reach = how often the intended word
is in a side slot after the last tap when the decoder's main guess was wrong (75,524 words in all, 2,145 of them wrong).

| strip (decoder acting)                              | saved all | saved long | reach, choice seeds | reach, held out | reach, both |
|-----------------------------------------------------|----------:|-----------:|--------------------:|----------------:|------------:|
| today without completions (the decoder's 2 others)  | 0.83 | 1.10 | 76.9 | 75.8 | 76.4 |
| section 78 (one shared ranking, no guard)           | 2.17 | 4.38 | 72.8 | 70.8 | 71.8 |
| benefit order only, miss cost 6                     | 2.15 | 4.42 | 72.2 | 70.4 | 71.3 |
| benefit order, miss cost 14, guard 1 % (this rule)  | 1.75 | 3.99 | 76.9 | 74.6 | 75.8 |
| same, guard 3 %                                     | 1.87 | 4.13 | 76.3 | 73.5 | 74.9 |

The cost fell from 4.6 points of reach (1 word in about 770) to 0.6 points (12 words in 75,524, 1 in about 6,300); the keystroke saving fell from 2.17 to
1.75 keystrokes per word (long words 4.38 to 3.99), which is 70 % of the gain over today's strip for all words and 88 % for long ones. Intended word shown after
3 letters 21.7 % (today) to 36.7 %. With the keyboard's own corrector acting nothing of this changes the numbers of section 78 materially (2.53 to 2.51).
What did not work: giving the slot to a completion only when the decoder is confident in its main guess (0.5 to 0.999: reach 61 to 76 % at a saving of 2.0
to 1.3); asking for completions of at least 3, 4, 5 letters more than typed (the loss is not in the short ones); replacing the decoder's second alternative by a completion or by the unified list's near word without the guard (the unified list's near words alone reach 78.0 % against 76.9 % for the decoder's second alternative, so the guard keeps the decoder's only where it has a real chance).

Remaining trade: with the setting on, in about 1 word in 6,000 (decoder acting, simulation) the intended correction is not in the strip where it was before;
the held-out seeds put it at 1.2 points rather than 0.0. The setting therefore stays off by default.

### 88.3 Counters of the spelling channel (section 79)

`decoder.spelling.repaired` (the live decision committed a reading with a spelling edit) and `.repaired.s|o|x|w` existed; `decoder.spelling.restored` counted
only the immediate undo. Added, numbers only: `decoder.spelling.restored.s|o|x|w` (the restore, by the kind of the first edit), `decoder.spelling.fixed_later`
and `.fixed_later.s|o|x|w` (the user did not undo but edited or retyped the word afterward). Exclusive: a repair is restored, fixed later, or stayed
(repaired minus the other two). The analysis script (section 13, week counters) prints the three shares and the kinds, and the completion counters
(`complete.shown`, `.taken`, `.saved_letters`, `.taken_long`).

### 88.4 Tests

Engine: `CompletionRankTest` (benefit order, miss cost, guard threshold, `DecodeResult.share`). App: `VbCompletePlaceTest` (a guarded alternative keeps the
slot, only at index 3), `VbSpellingTest` (restored and fixed-later counters by kind).

## 89. One row of numbers per swiped word; one-thumb swipes; the personal swipe fit stored at once (schema 42, branch p2-swipethumb)

Why: what goes wrong with swiped words could not be read from an export (swipe events carried no candidates and no outcome). Now each swiped word leaves a row of numbers (`touch.swipe_log`, docs/vibeboard-collect-schema.md): the five best candidates' shape,
n-gram, model and user terms, whether the model answered in time and reordered, the outcome (kept, replaced from the strip, deleted, deleted and
retyped by taps, deleted and swiped again), the rank of the word that finally stood in the decoder's whole list (or "not found by the search", with
that word's own shape and n-gram scores), the trace's length, time, speeds, edges, how the swipe started and the posture. With it the next exports
separate candidate generation (the right word never proposed), the weights (proposed but outranked), the model and the start of the swipe.

One-thumb swipes on public data (How-We-Swipe, whose participants state their swipe finger and hand): test users swiping with one thumb (6,709
swipes) are decoded right first 78.3% of the time (n-gram, no model), index-finger swipers (5,296) 80.2%; the search misses the right word for 10.0% and
9.4%. Their traces barely differ (drawn length over the word's path 1.15 against 1.19, 17% less time per swipe, corner cutting toward the neighbors' chord
3.4% against 2.6% of the way), the likelihood fitted to one-thumb users alone sets no corner cutting (kappa 0, as for every group) and decodes their
test users no better than the shipped parameters (77.6% against 78.3%). So no separate thumb shape model is built; the per-user fit, which already
estimates corner cutting, offsets and spreads from kept swipes, is what adapts to one swiper's thumb.

That fit rarely ran: kept swipes' sums were stored only in batches of ten of one keyboard profile and week, held in memory until
then and lost with the keyboard process, so someone who swipes a few words a day rarely completed a batch. Each kept swipe's sums are now stored at once
(`SwipeFitStore.BATCH` 1); the fit starts after 10 kept swipes as before.

The long-press guard (sections on long press or swipe) is unchanged; counters now show what it does on the phone: `swipe.guard.timer_moving` /
`timer_resting` and, after a long press on a letter, `longpress.letter.slid1` / `slid2` / `down1` (a slide down from a popup that opens upward is
most likely a swipe the press took).

Measured on the emulator with 400 public one-thumb test swipes (How-We-Swipe test users who swipe with one thumb, injected with their recorded
timing; no model): with a 300 ms long-press timeout 296 were typed right (an offline decode of the same traces: 300); with 100 ms only 216: 99
became long presses (a popup character or nothing: at 100 ms the guard finds 102 of these traces resting, 25.5%), and 8 more came out as a wrong
word where the offline decode was right (12 against 4 at 300 ms: the start of the trace is cut). Of the traces resting at 100 ms, 46 slide down a
key or more afterwards, which no choice in a popup above the key does. Whether a phone's swipes rest like these is what the counters will show.

Learned key centers follow a drift (`OffsetBuilder.HALF_LIFE_WEEKS`, 1): a stored week's taps weigh 0.5^(age), age = the number of newer weeks with
data, when the per-key landing offsets are averaged (the counts behind the shrinkage stay plain tap counts). A person's landing point drifts with
grip, posture or a new phone case, and with every stored week weighing the same the centers lag behind it; a directional lean of the wrong keys
(pressed key left of or below the target more often than the other way) is not by itself a sign of an offset the centers failed to absorb: it also
follows from where the learned centers of neighboring keys sit (rows whose taps land low have the row below closer) and from taps decided by
builds before the learned offsets reached every decision. Check against the residual of the taps from the learned centers instead.


## 90. Swipe start allowance: a long press is final only after a while (setting vb_swipe_start_ms, off by default; branch p2-swipestart, rule version unchanged)

Trigger: with a long-press timeout of 100 ms, 25% of one-thumb swipes are still resting when the timer fires (section 89); the popup opens and, by the rule
of section 50 and docs/engine-swipe.md section 9 (a long press is never a swipe), the swipe is lost: 99 of 400 recorded traces became a popup character or nothing. The setting
"Swipe start allowance" (Text correction, last row; off, 150, 200 or 300 ms; off by default) keeps the popup opening at the timeout but changes when the
long press becomes final: at the later of the timeout and the allowance, counted from the touch-down.

- Until then (`GestureGuard.tentative`), the finger is judged by the rule of the timer: it has moved 0.2 key from where it went down, or it moves at 1.5 key
  widths a second or more over the last 40 ms. If it does, and it is not on its way to a popup key, the popup closes without typing anything and the
  gesture goes on as a word swipe from the original touch-down: the trace is kept (the moves made under the popup are added to it), and the swipe starts
  as soon as the finger is on another letter key, as for a swipe that started before the timer (`start_kind` 3 in the swipe log, counter
  `swipe.guard.popup_to_swipe`).
- On its way to a popup key (`headingToPopup`): the finger is on a popup key or within a quarter of a key of one, or it goes within 25 degrees of the
  direction of a popup key's center, not more than half a key past it. Then the long press is final at once and sliding selects among the entries as before.
  The popup panel gives its keys' rectangles (`PopupKeysPanel.getVbKeyRects`). A swipe whose first stretch goes up toward the popup keys is therefore still
  taken for a long press: popups sit where the row above the key is.
- A key whose long press types its single popup character at once (no panel) waits for the allowance too: the timer starts again for the rest of it,
  moving by then is a swipe, a lift before it is that long press (`deferLongPress`).
- Off, or an allowance not above the timeout: nothing changes (as before). Keys other than letters and digits are not guarded.

Measured on the emulator (400 public one-thumb swipe traces, long-press timeout 100 ms, injected touch events, no model; each deliberate long press is a
rest of 120, 150, 200 or 250 ms on one of the letters e a o i s n, then a lift, or a slide up (straight, left, right) into the popup: 96 trials per row):

| allowance | right | lost to long presses (popup char, one letter, nothing) | wrong word | deliberate long presses that became swipes |
|---|---|---|---|---|
| off | 212 | 105 | 83 | 0 of 96 |
| 150 ms | 259 | 53 | 88 | 1 of 96 |
| 200 ms | 272 | 38 | 90 | 2 of 96 |
| 300 ms | 275 | 34 | 91 | 4 of 96 |

(For comparison, section 89: a 300 ms timeout 296 right.) The deliberate long presses that became swipes are all the same case: a rest on "a", then a slide
up and to the left, away from the popup keys, within the allowance. A lift, a straight slide and a slide to the right into the popup
never became a swipe. Recommended value: 200 ms (nearly all the recovery of 300 ms, half the window in which a slide away from a popup is read as a
swipe). The rest of the gap to 296 is wrong words (88 to 91 against 83 without the allowance); their cause was not investigated. Whether the user's own long presses and swipes behave like these traces is for the counters to show (`longpress.letter.*`,
`swipe.guard.*`, `swipe.guard.popup_to_swipe`, swipe log `start_kind`).

## 91. A Backspace tap read as a missed letter (setting `vb_bksp_missed_letter`, default off; branch p2-bksp, rule version 24, export schema 43)

Backspace sits beside m in the bottom row and under the left two thirds of l. A tap aimed at one of those letters that lands on Backspace in the middle
of a word does two things at once: the letter meant is missing, and the letter before it is deleted ("hel" + a tap meant for l that hits Backspace + "o"
shows "heo"). The keyboard does not undo the Backspace: that would misread every deliberate press. Instead, when the word is decided (at the Space or a
mark), the decoder also scores the reading "that Backspace tap was a tap aimed at a letter", with the deleted letter restored, and lets it compete on
equal terms with the reading as typed ("the user meant to delete").

**What qualifies.** A Backspace tap of the composing word qualifies when (`Collector.composingBksp`, memory only):

* it is one press that deleted one letter: not a held Backspace (no key repeat), not one of a run of deletions (the change before it was not a deletion,
  and the next change is not one either);
* its coordinates are known (with Backspace sent at the touch-down, `vb_backspace_on_press`, its tap arrives at the release and is attached then);
* it is inside a word typed here: the deleted letter had a tap of its own and is not the word's first letter, the word was not re-opened, every letter of
  the word has its tap, the taps before the deleted one are unchanged since and every tap after it was typed after the Backspace;
* the tap lies within the reach of the key decision (`DecoderParams.bkspReach`, 1 letter pitch, the value of `TapFieldParams.reach`) of some letter
  key's cell (`Decoder.bkspInReach`); a tap in the far corner of the key is never a letter.

**How the reading enters the decoder.** `Decoder.decode(..., bksp)` is given the qualifying taps (`BkspTap`: where the deleted letter stood, its tap and
the key it typed, the Backspace tap). For each it searches the word's taps with the deleted letter's tap put back in its place and the Backspace tap
after it, as one more tap of the word (the same trie beam, the same touch model, the same moves and spelling channel as every other reading), except that
the Backspace tap may only be a letter of the word: it cannot be an extra tap, a spelling edit or half of a swap (the mechanism of the stray Space read as
a letter, section 57). Its touch term is that letter's density at the tap, with the learned centers and the two widths of the touch model in use.

The two readings explain the same taps. The typed reading prices the deleted tap with the density of the key it typed and the Backspace tap with
Backspace's own density (its cell center plus the learned offset of its row-and-hand group, or its own learned center where its taps are in the store);
the letter reading prices both as letters of the word. In the ranking a letter reading's touch term is therefore relative:

    touch(letter reading) = ll(all taps, both as letters) - [log d_typed key(deleted tap) + log d_Backspace(Backspace tap)] + ln(p / (1 - p)) / alpha

so that its score `lm + alpha x touch` compares with the typed reading's on the same evidence, the prior counted once like a language-model term (as
`pStraySpace`). The readings are ordinary hypotheses (`Hypothesis.bksp`): the decoder's rule (margins, unknown-word margin, short words), the cascade's
model rescoring and the mixture see them like any other candidate. A reading whose text equals the typed string is dropped; one whose text another
reading already has replaces it only if it scores higher.

**Several Backspaces in one word.** Each reading restores one letter; at most the last two qualifying taps of a word are read (`BkspTap.MAX`), each in
a reading of its own, never both at once. Two mis-hits in one word would need two events of about 1 in 1,000 words each (below one in a million words);
a word with two single in-word deletions is common (two typos fixed), so both stay candidates.

**The prior.** Integrated over the key, a Backspace tap inside a word is intentional with a probability far above 99 %: the touch model puts a tap aimed
at l or m into Backspace's cell with probability about 0.005 and 0.02 (a generic 0.25-pitch spread around the printed centers: l's center is 0.66
pitch above the cell's top edge, z = 2.6; m's center 0.5 pitch left of its left edge, z = 2), so letter taps land on Backspace about 0.7 times per
1,000 letter taps (English letter frequencies: l 4 %, m 2.4 %). For the rate of deliberate in-word Backspace taps this section assumes one per
about 20 letter taps (about 1.1 keystrokes per character; the public study of mobile typing by Palin et al., MobileHCI 2019, 37,000 volunteers, reports
2.3 % uncorrected errors and records keystrokes per character and Backspace counts, but the figure here is an assumed round value). A tap registered as Backspace inside a word is then a
mis-hit about once in 70 to 100: intentional with probability about 0.99. In the score, though, the location is carried by the touch densities, so the
prior that multiplies them is the prior before the location is known: how often the next tap inside a word is aimed at a letter rather than at
Backspace, times the share of mis-hits the typist does not notice (a noticed one is retyped, and then the letter reading spells a non-word and loses by
itself). Letter taps outnumber in-word Backspace taps about 20 to 1; with half of the mis-hits unnoticed (an assumption, nothing measures it), the odds
are about 10 to 1, `DecoderParams.pBkspLetter` p = 0.9 (`LiveDecoder.P_BKSP_LETTER`). The simulation below shows the deliberate pattern keeps its word
across priors from 0.005 to 0.97, so the value is not on a knife edge.

**"Wrong letter, Backspace, right letter".** This is by far the most common in-word use of Backspace, and the typed reading must win there. It does,
for a structural reason the numbers below confirm: the letter reading of that pattern spells the typed word with two extra letters inside it (the wrong
letter and a letter for the Backspace tap: "th" + w + [l, m, k or p] + "e"), which is almost never a word, while the typed reading is the word the user
fixed; the margin the decoder needs to replace a typed word adds to that. The same holds for an extra letter deleted at the word's end ("the" + y +
Backspace + Space: "they" + a letter is not a word). Only a word that is a known word with two letters added in exactly that place, near a Backspace tap
at the edge toward l or m, could flip, and the language model has to prefer it by the margin.

**Shadow and counters.** The setting is off by default. Off, the readings are still computed for words with qualifying taps (one extra trie search per
qualifying tap, about 10 % of words), but the ranking and the decision are exactly those without them (`DecoderParams.bkspLive` false; the unit tests
check that the ranking is identical); `DecodeResult.bksp` says what they would have done. Counted at the commit (numbers only, `touch.counters`):
`bksp.qualified` (words), `bksp.considered` and `bksp.in_reach` (taps), `bksp.lead.BUCKET` (the best letter reading's lead over the typed string, the
buckets of `StrayJoin.leadBucket`), `bksp.would_win` (off) or `bksp.won` (on); when the word is final: `bksp.kept` (never changed), `bksp.fix_agreed` (re-
opened and changed by hand to the letter reading's word), `bksp.fix_other` (changed to another word), `bksp.restored` (a won reading undone).

**The export.** Earlier exports hold no Backspace tap with its coordinates (the tap sample holds letter taps only; Backspace presses are in
`touch.cells` as moments), so nothing could be replayed. Schema 43 adds `touch.bksp_log`: one row of numbers per qualifying Backspace tap of a committed
word (docs/vibeboard-collect-schema.md), with the tap's offset from Backspace's center, the deleted tap's offset, the two key codes, the times around it,
what the decision did and how the word ended. Its rows make the replay possible on the next export.

**The decision inspector** shows a letter reading's row with "a Backspace tap read as the missed letter" and the prior in its touch term, and, under the
rule line, how many taps qualified, the best reading's lead and whether it won (or would have won, in shadow).

**Where it acts.** Only where the decoder decides the word (`vb_decoder_corrects`); HeliBoard's own corrector does not see the readings.

**Simulation** (engine-eval `EvalMain bksp`, `BkspEval.kt`): public text (the phone-sim and casual test splits, 72,063 words in 12 shards), a simulated
two-thumb typist, the phone's live decoder parameters with the n-gram and the spelling channel, the decision with and without the readings on the same
taps. Mis-hits: in 1,256 words a tap aimed at a letter (in proportion to its chance of landing on Backspace: l, m, rarely k) is drawn until it lands in
Backspace's cell, the letter before it is deleted and typing goes on. Controls, the deliberate uses: "wrong neighbor, Backspace (drawn from Backspace's own
touch model), right letter" (10,288 words); an extra letter at the end deleted before the word ends (6,856); and a worst case, the first pattern with the
Backspace tap within 0.2 pitch of the top edge under l or of the left edge beside m (10,087).

| p | mis-hit words right (of 1,256) | gained | wrong letter, Backspace, right letter: damaged (of 10,288) | extra letter at the end: damaged (of 6,856) | Backspace tap at the edge: damaged (of 10,087) |
|---|---|---|---|---|---|
| off | 157 | | | | |
| 0.005 | 604 | +447 | 0 | 0 | 0 |
| 0.1 | 762 | +605 | 0 | 0 | 0 |
| 0.5 | 862 | +705 | 0 | 0 | 1 |
| **0.9** | **942** | **+785** | **0** | **0** | **2** |
| 0.97 | 987 | +830 | 0 | 0 | 2 |

No mis-hit word that was right without the readings became wrong at any prior. At p = 0.9 three quarters of the mis-hit words come out right (one in
eight without). The typist's taps land on Backspace about 0.73 times per 1,000 words, so the gain is about 0.45 words per 1,000; the damage is at most 2
in 10,000 deliberate patterns even with every Backspace tap at the edge, under 0.01 words per 1,000 at a few dozen in-word deletions per 1,000 words.
## 92. The spelling channel as a mixture: a stray tap is not a speller's extra letter (branch p2-chanfix, rule version 25)

**Problem.** The regression benchmark on public text (simulated typists, fixed seeds) compared the build before the channel of section 78 with the
build after it: words wrong on plain text 3.90 -> 3.99 % (decoder only) and 2.84 -> 2.98 % (with the model); an extra letter repaired 65 -> 52 % and
82 -> 68 %; a missing letter and real misspellings repaired more often. With the channel off, the later build gives the earlier numbers exactly, shard by shard.

**Cause.** The channel replaced the flat model of section 10 instead of adding to it. For an extra letter the flat model paid one price whatever the
letter: ln(0.03 x 0.142 / 5.3) = -7.13 nats per place, at the density of the key the tap landed on. The channel's table prices the letter, from 462
extra letters in the misspelling list (part A): ln P(extra y) = -7.53 (e), -7.73 (i), -8.27 (a), -8.6 to -8.7 (o, n, r, t, u), -9.1 to -9.5
(c, d, h, s, l), -10.0 to -10.7 (y, k, p, g, b, j, q, w), -11.12 (f, m, v, x, z), and 0.109 times that (-2.22 nats) at the first letter. A doubled
letter became cheaper (an extra l after l: -5.2 against -7.65), every other extra letter 0.4 to 4 nats dearer. A speller's extra letter has a
letter (an extra e is common, an extra k is not), but a tap the typist did not mean as any letter (a thumb brushing a key, two keys at once) lands
on whatever key it lands on: its price cannot depend on that key's letter, and the touch model's own spurious-tap term (a repeat, a neighbor of the
previous key, anywhere at the mean density) is small at the live touch weight.

Per token (the benchmark's test shards, decoder only, channel off and on, the same taps): plain text 910 -> 930 words wrong of 23,328; lost 43,
gained 23. Lost: an extra letter 18 (16 of them left as typed; the right word's touch term fell by 2.4 nats, median), of which far from both
neighbors 16 (11 of them at the first or last letter), a neighbor of the previous or next key 2, a doubled letter 0; a missed space 8 (a stray
letter where the space was); two or more edits 6; typed right 5; a missing letter 4; a replaced letter 2. Gained: typed right 8 (the flat model had
read a tap of a word typed right as an extra letter and dropped it), a missing letter 5, a replaced letter 6, other 4. Mathematical prose 590 -> 600
(extra letters 24 -> 31 wrong). Extra letters on a neighbor key of the previous or next letter are 29 of 130 on plain text (repaired 22 -> 20):
the timing of the two taps would separate a double tap from a slip, but the decoder has positions only.

**Change.** The channel is a mixture of the two processes ([SpellingChannel.blind], [blindOps]): an extra letter costs the sum of the
letter-blind stray tap (the flat model's extra letter, rate 0.03, at the tap's own key; a repeat of the previous letter) and the speller's table
(rate 0.2); the other edits keep the tables alone. The mixture never prices a reading below the tables alone, nor an extra-letter reading below
the flat model alone (unit test). The edits found by `Decoder.editsOf` count the letter-blind part as the thumbs' (inspector, counters
`decoder.spelling.repaired.x`): a far stray tap is "extra k (thumb)", the doubled m of "tommorow" stays a spelling edit. Constants: none new (the
flat model's shares and the tables are part A of the Wikipedia list). Rule version 25.

**Chosen on a separate split.** The train split of both public corpora (8 shards of 4,000 words, other seeds), two shards of casual train text
with misspellings of part A injected and must-stay strings, two mathematical sets the benchmark does not use; decoder only; words wrong (false
corrections = typed right, changed):

| train split | plain (30,957) | false corr. | extra letter wrong (144) | missing letter wrong (261) | stress (7,752) | false corr. | math (7,685) | false corr. |
|---|---|---|---|---|---|---|---|---|
| no channel (flat, as rule 21) | 968 | 119 | 33 | 133 | 366 | 40 | 261 | 31 |
| tables alone (rules 22, 23) | 977 | 110 | 47 | 131 | 370 | 36 | 268 | 33 |
| mixture, extra letter (shipped) | 959 | 118 | 32 | 131 | 356 | 38 | 261 | 33 |
| mixture, every edit | 941 | 120 | 32 | 119 | 357 | 41 | 261 | 34 |

The same at 8,000 words a shard (61,950 plain tokens): no channel 1,914 wrong (247 typed right changed), tables alone 1,942 (236), the shipped
mixture 1,899 (248), the letter-blind price as a floor under the tables instead of a sum 1,903 (248); with the model in the loop (the mixture rule,
23,276 plain tokens of the train split): no channel 557 (64), tables alone 571 (63), the shipped mixture 564 (68), the floor 563 (67). The floor
changes nothing that matters and is not shipped. With the model the tables alone lose missing letters (73 -> 76 wrong) and the mixture does not
change that.

Mixing every edit repairs more missing letters but changes more words typed right than the flat model did (+1, +1, +3 here; on the benchmark's
test shards +7, +6, +4, checked once afterwards): the flat model's other edits are a letter-blind copy of the speller's tables, so mixing them counts
the speller twice. Only the extra letter has a second process, the stray tap. In public typed chat text (the casual corpus's train split) extra
letters left in the text are 6.0e-5 per place after filters (977 tokens per 2.87 M words; 68 % of them far from both neighbors): the flat price
(8.0e-4) is not a measured stray-tap rate but the price the live decision (touch weight 1.6, margins) was tuned with in section 10.

**Held out: the regression benchmark** (test shards of the same corpora, misspellings of part B; decoder only / with the model in the loop;
differences from the build before the channel with 95 % jackknife intervals over shards):

| row | before the channel | tables alone | mixture (rule 24) |
|---|---|---|---|
| words wrong, plain text % | 3.90 / 2.84 | 3.99 / 2.98 | 3.92 (+0.02 +-0.05) / 2.89 (+0.06 +-0.05) |
| words wrong, mathematical prose % | 5.11 / 4.36 | 5.19 / 4.35 | 5.13 (+0.02 +-0.10) / 4.40 (+0.03 +-0.02) |
| extra letter repaired % | 65.4 / 81.9 | 52.1 / 68.1 | 66.5 (+1.1 +-1.4) / 81.9 (+0.0) |
| missing letter repaired % | 34.9 / 48.5 | 34.2 / 49.2 | 33.9 (-1.0 +-1.6) / 48.2 (-0.3 +-1.7) |
| missed space repaired % | 85.0 / 85.3 | 84.1 / 84.1 | 84.7 (-0.3 +-0.4) / 84.8 (-0.5 +-0.3) |
| typed right, changed, per 1,000 | 5.7 / 5.6 | 5.5 / 5.4 | 6.0 (+0.3 +-0.3) / 6.2 (+0.5 +-0.5) |
| lone letters in mathematical prose changed % | 2.3 / 0.2 | 1.9 / 0.2 | 1.9 / 0.2 |
| real misspellings repaired % (stress shards) | - | 81.8 / 86.6 | 83.0 / 87.1 |
| chat words changed % (stress shards) | - | 3.8 / 3.8 | 3.8 / 4.8 |

The extra letter is back (and the plain-text words with it, decoder only); the price is the one the flat model always had: a tap of a word typed
right is read as a stray tap a little more often (+0.3 per 1,000 against the build before the channel, +0.5 against the tables alone). With the
model, plain text stays 0.06 points above the build before the channel (the tables' missing letters, above), half of the regression of the tables alone.

## 93. Free keeps every key's middle; the key-resizing hold key (branch p2-bigkeys)

**What went wrong.** In Free the context term was `gamma ln P(k)` with no limit but the one-pitch reach and the 1e-4 floor. The slip tail
(section "Slips") holds the touch evidence of a clean hit on a key against an adjacent letter to about `ln(1 / (slip x share))`: 5.3 to 6.4 nats
at a slip share of 0.01, 4.9 at the largest share the function takes (0.015, two adjacent letters). At the first context weight (0.5) the
context could open at most `0.5 x ln 10^4 = 4.6` nats, below that, which is why the slip tail's cap was chosen as it was. Once the context
weight is learned (section 72) it can reach 2 (18 nats); above about 0.65 a letter the model's table is sure of (others at the floor) took the
whole of its adjacent letters, centers included, up to where the hard one-pitch reach cut it off, which left slivers of a third key along the
cut. Synthetic check (standard phone geometry, slip 0.01, widths 0.22 x 0.25 key): a prior sure of `e` takes the centers of `w r s d` at every
gamma from 0.8 on, a prior sure of `v` those of `b c g` (and `f h` at 2); over 52 priors x 3 gammas x 3 widths, 125 of 468 maps had extra pieces
or slivers and 995 letters had no area at all.

**The rule now (part of Free's definition, not a new default).** `TapFieldParams.free`: the context term's lead is capped at `FREE_CAP` = 5 nats
(about 150 to 1), and a core `FREE_CORE` = 0.4: a tap within the central 40 % of a printed key's width and height (0.2 key widths from its center)
keeps the decision without context (inside the core no other key's context term may exceed the printed key's, as in Protected, whose core is the
central half and whose cap is 3 nats). The cap keeps a sure key from going past the evidence of a clean hit, so it grows into its neighbors' edges
but not over them; the core is the guarantee where the cap alone is not enough (the largest slip share, a learned center moved toward a neighbor,
wide touch widths). The gamma learner's margin uses the same cap (`GammaEstimator(cap = FREE_CAP)`). RULE_VERSION is bumped.

Tests: `FreeCoreTest` (engine): with the cap and core no center is lost and no letter covers more than half of a neighbor's cell at gamma 0.2 to 2;
every tap in a core keeps the decision without context (187,200 points, random priors, offsets, widths, slip shares); 468 maps (sure and random
priors, gamma 0.5 / 1 / 2, widths 0.18 / 0.22 / 0.3, slip 0.01): every letter one piece holding its own center (raster crumbs of up to 4 cells of
2 px aside); at the largest slip share the cores still hold every center and 54 of 468 maps keep an extra piece where a core binds.
`SlipTest` runs its center check at gamma 0.5 to 2 in both modes. `RegionBordersTest.coveredKeysAreDrawnAsTheDecisionHasThem`: 432 maps with sure
priors in Protected and Free (gamma 0.5 / 1 / 2, two width settings including the floor): the fast lines stay within the usual tolerance of the
pixel-exact borders and draw no key without area. App: `KeyCoreLiveTest` taps the center of every letter through the key detector with sure
priors (Protected and Free, gamma default to 2): every tap keeps its letter.

**Simulation** (public text, n-gram prior, typist fitted to an export, test split, 12 x 1,500 words; wrong letters per 1,000, +- standard error over
shards; difference to the former Free at the same gamma): gamma 1.0: former 12.95, cap and core 14.78 (+1.60 +- 0.30); gamma 1.2: 13.18 v 14.99
(+1.82 +- 0.26); gamma 1.5: 15.95 v 15.69 (-0.26); gamma 2: 23.80 v 17.06 (-6.7). No context 39.61, gamma 0.5 18.41: the limits keep about 93 % of
the context's gain at gamma 1 to 1.2 and remove most of the loss of an overconfident gamma. Confidently wrong prior (0.9999 on the aimed key's
nearest neighbor), taps within 0.2 key widths of the aimed center: wrong 1,000 per 1,000 before at gamma 1.2, 0 after.

**Key shapes in these states.** The fast borders (section 60) draw these states as the decision has them: in the sure states above the lines
stay within the usual tolerance of the pixel-exact map in Protected and in Free with the limits; a covered key was a real decision of the former Free,
not a missing line (a key with no area has no border to draw). The former Free also gave the tracer states it could not follow (a few maps at gamma 2
on the squat and tablet layouts), which the limits remove. One drawing fault is fixed: a picture was reused when the prior was the same even if the
mode, the context weight or the hold state had changed (`KeyViz.sameRegions` now compares the rule too), so after switching from Free to Protected the
shapes could keep showing Free's regions until the prior changed. What Protected guarantees, unchanged: a tap within the central half of a printed
key's width and height (0.25 key widths from the printed center, the printed cell, not the learned center) keeps the decision without context, and
no key's context term is more than 3 nats above another's.

**Hold key resizing** (toolbar key `KEY_TARGETS_PAUSE`, setting "Show the hold key resizing button", off by default, in the settings search). It
works like Shift: one tap = static key targets (the decision function without context: printed / learned centers) for the next key press only,
long presses and symbol hints included; a double tap within the system's double-tap timeout = static until the key is tapped again (also across
fields; not stored: a restart of the keyboard ends it); a tap in either state returns to moving targets. Three icons (outline, filled, filled
with a bar). It sits at the right end of the suggestion strip, to the right of the decision inspector's key when both are shown. The key shapes
and the moving labels show the static layout at once.

## 94. An address needs positive evidence in ordinary text fields (branch p2-urlrule, rule version unchanged)
HeliBoard's address heuristics were broad: a run starting with one slash after whitespace (`/test`), or containing both a period and a slash (`e.g./i.e`), counted as a URL, so the automatic space after a tapped suggestion was refused and a following next-word prediction was glued on (`/testtest`). In ordinary text fields the test is now `dev.vibeboard.typing.AddressRule.isAddress` (one pure function, table-driven test `AddressRuleTest`): the run of non-whitespace characters before the cursor is an address only when it contains a scheme (`://`), starts with `www.` (after opening brackets or quotes), is a domain followed by a path (labels, the last of two or more letters, optional `:port`, then `/`), or, where the old code had it (a period before the cursor), is an e-mail address being typed (`john@ex`). A lone leading slash, `and/or`, `km/h`, `1/2`, `@name`, a word after `e.g.` are ordinary text. Fields whose input type is URI or e-mail keep the old functions (`StringUtils.lastPartLooksLikeURL`, `wordBeforeCursorMayBeEmail`, the old clauses) unchanged.

Consumers (InputLogic): the automatic space after a pick, a swipe or a mark, the phantom space before a typed character or text, and the batch start (all through `insertAutomaticSpaceIfOptionsAndTextAllow`, now `vbAddressRefusesSpace`); the separator test while typing (`textBeforeCursorMayBeUrlOrSimilar`, with the separator about to be typed): with URL detection on, a word with a connector (`.:_@`) keeps its following separators only where the text is an address, not for any `e.g` or `a.m`. Kept as before: the restart of a word after a connector (it only keeps dotted words together; it refuses no space), `://` before the typed word, the URI / e-mail field clauses, the autocorrection switch for such fields. Capitalization and the double-space period do not consult an address test.

A next-word prediction picked with no separator before the cursor (an address, or the cursor right after a word) inserts its separating space itself, so two words are never joined. Right after an address the strip offers completions of the token's last word (the word is re-opened as when the cursor touches it) instead of next-word predictions; right after `/`, `.` or `://` there is nothing to complete and the neutral strip shows.

## 95. Words after a sign and web addresses are learned and offered (branch p2-learnaddr, rule version unchanged)
One mechanism in the personal store: a word typed right after a sign that starts a token (after whitespace, an opening bracket or quote, or at the start of the text) is kept as an entry of that sign's class, key = sign + word, counted, faded and known exactly like a word (known from the second use or a restore, no pairs or triples, outside the words' mass, never given out as a word). The signs: `@` (handles) and `#` (hashtags), which were already kept this way, a backslash (TeX commands such as `\alpha`), and the new `/` and `!` (commands), `$`, `:` (shortcodes), `.` and `-` (names). `and/or`, `www.x`, `...word` and `a-b` have no sign. `@`, `#` and the backslash keep their protection (never corrected, split or given learned capitals); the others only get learned words: a word the store knows after such a sign (`/test`: kept twice or restored, as a word is known; `VbPersonal.tokenKnown`) is not corrected away, and the word itself is also learned as an ordinary word exactly as before. (Until the audit of section 102 a single kept use protected it.) Own class `~` + address: a web address typed in an ordinary field (the positive-evidence test of section 94) is kept when the Space or Enter after it comes, in the form scheme (if typed), host and at most the first path segment (`https://example.org/docs` of `https://example.org/docs/a/b`; the one function `AddressRule.storedForm` decides it): anything deeper and everything from the first `?` or `#` is dropped; an address with user-info before the host is never kept; the scheme and host in lower case). The automatic space after the colon of a scheme (`https:` before `//`) is now skipped, as after `e.g.`, so that typing an address no longer breaks it into `https: //`.

Offered: right after a sign the strip shows the words kept after that sign, most used (the store's counts fade, so recent use counts more) first; while the word is typed those words come first among the completions, and a token typed so far that is a prefix of a known address (with or without its scheme and `www.`) offers the address, which replaces the whole token when picked. Not offered or learned: URI and e-mail fields, password fields, private and incognito modes, with the learning switch off (the same Keep gate and switch as words). Visible and forgotten where words are: "Remove suggestion" on one of these suggestions forgets the entry; forget recent and forget all remove them with everything else. No app or conversation is stored; ranking by the preceding text would need pairs of the word before the sign with the entry, which is a new kind of stored data and is not done. Counter names `sigils.kept`, `sigils.restored`, `addresses.kept`, `addresses.restored`; no export field changes, no schema bump.

## 96. The settings reorganized, and "show in settings" from the search (branch p2-settings, no rule version change, no default changed; the final defaults list at its end: section 107)

What moved (no preference key was renamed, removed or given another default; `VbDefaultsTest` holds every `vb_` default as it was on origin/main and fails on any change):
- Main list: Languages and layouts, Preferences, Appearance, Toolbar, Gesture typing, Text correction, **Typing accuracy**, **Swipe typing**, Layouts, Dictionaries, Start suggestions, Language model, Advanced, **Your data and privacy** (the old "Vibeboard data"), **Developer** (last before About), About.
- Typing accuracy: key targets as ONE selector for the mode (`vb_key_targets`: Off, Protected, Free and the modes the engine adds between them, listed from the engine) described as what decides which key a tap goes to; "Move key labels" as ONE switch for whichever mode is active, grayed while the mode is Off, replacing the per-mode label switches (`vb_key_labels_protected` and `vb_key_labels_free` stay stored: the row shows the value of the active mode's key, so nobody's picture changes at an upgrade, and writes both, so that switching the mode later keeps the labels the user chose; `KeyTargets` in `MergedRows.kt`, `KeyTargetsLiveTest`); the hint symbols switch is grayed unless labels move, hint symbols, key targets with the language model, the pause key resizing button; learned from your taps: personal hit regions, space bar edge, key centers in address fields; posture (key centers per posture, calibration, delete calibration).
- Swipe typing: `vb_swipe_typing`, the preview bubble, the personal fit (the three stay Settings of the text correction code, found by the search, shown on this screen).
- Developer: overlays and views (key targets, language model comparison, pixel-exact view, key shapes and glide, posture badge, debug overlay, decision inspector), editor trace, correction log, the key targets' context weight (custom and learned), the language model's benchmark and comparison model (moved from Language model), and `vb_correct_in_overridden` (a compatibility switch for fields that ask for no suggestions).
- Your data and privacy: measurements for tuning (touch, suggestion log, timing log, tap sample, shadow decoder, model measurement (moved from Language model), save warnings, only what typing needs and the battery read-out), stored data and the export, what was learned from you (personal store, learned weights, backup), and one Erase category (forget last hour, day or everything, forget learned capitals, check slips, reset learned weights, erase collected data).
- Text correction: HeliBoard's rows first, then Vibeboard's in categories: capitalization and spelling, spacing and punctuation, learning and suggestions, underlines and deleting (with the missed-letter Backspace of section 91), experimental correction. Language model: model, download, options, advanced (strategy, threads, memory, mixture weights). Preferences: the "Vibeboard layout" category is called "Keys".
- Merged rows (`MergedRows.kt`; both stored preferences stay, each old combination is one of the choices): "Underline while typing" (Text fields only, Everywhere, Never = `vb_underline_only_in_text` and `vb_hide_composing_underline`; `vb_autocorrect_indicator` stays its own row) and "Space after a tapped suggestion" (Automatic, Real space, Real space and swallow a typed space = `vb_space_after_pick` and `vb_absorb_space_after_pick`).

Show in settings: a long press on a search result, or the arrow at the end of it, opens the setting's screen scrolled to the row, which is highlighted for about two seconds; a tapped result of a Vibeboard screen does the same. A tap on a result of HeliBoard's own screens still works in place. The row is found by its title (`SettingsJump`, one request at a time, expires after six seconds; `Preference` is the one place that highlights), the screen of every result by `SettingsContainer.routeOf` (the group that created the setting; `VbSearch.routeOverrides` for the Vibeboard rows that the text correction code creates but another screen shows). The long press is watched in the initial pointer pass without consuming, so a row's own click is untouched until the press fires.

Not verified: the layout on a phone (only the emulator), small screens, right-to-left, and TalkBack for the new arrow.

**Defaults (FINAL, decided by the user 2026-11-28; applied by the branch p2-defaults, section 107).** The effective defaults of a fresh install are (generation 2, section 110: the emoji key is on and the keyboard follows the system, light by day): key targets Balanced; Move key labels on (both stored switches); hint symbols follow the letters on; key targets use the language model's letter table on; learning the context weight on; the touch term with a tail OFF (it was on in generations 1 to 3 and is off again since generation 4, section 123: existing installs follow); key centers per posture on; completions on; swipe start allowance 200 ms; sentence auto-capitalization on; double-space period on; Backspace undoes an autocorrection on; "Keep suggestions lowercase" off; a space typed right after an automatic space (a picked suggestion, or the immediate space after . , ; : ! ?) is absorbed (a person who types ". " gets one space; before, two); the suggestion log, the timing log and the previous-message shadow off (measurement only); "Use my key centers in address fields" on (the live default always was; the old table and the export said off). Unchanged: the word decoder (switched on when a model is imported), swipe typing, learned decision weights, Backspace tap as a missed letter, "Long-press symbols use" the moving keys, hold key, inspector key, quiet, second opinion and every-word asking. Installs made before generation 1 keep their old values (section 107).

Checked for the mode: a change of `vb_key_targets` in the settings reaches the live decision at once (the selector calls `VbCollect.refreshConfig`, which every field start runs as well; the decision reads `KeyPriors.mode` per tap and builds one decision function per mode), `KeyTargetsLiveTest`. The reports that switching Protected and Free "did not work" came from the two per-mode label switches of builds up to 125, which only choose where letters are drawn and never the mode.

## 97. One switch for the key changes in URL fields (setting vb_url_field_keys, default on; branch p2-urlkeys)
In URL fields HeliBoard replaces the comma key with a slash key and lists top level domains in the long press of the period key. Switch "Special keys in URL fields" (Preferences, next to "Show TLD popup keys"; searchable like the other rows there), default on = unchanged. Off: the ordinary comma key and the ordinary period popups in URL fields; e-mail fields keep their keys. A comma is always reachable where the comma key is replaced: it is in the long press of the replacing key, whatever "Show TLD popup keys" says (before, it was there only with that switch on). The decision is `dev.vibeboard.typing.UrlKeys` (unit test `UrlKeysTest`); the layout is rebuilt when the switch changes.


## 98. Three modes: Protected, Balanced, Free; Free's smooth reach; covered labels (branch p2-bigkeys2, RULE_VERSION 27, export schema 44)

Section 93's limits become their own mode and Free returns to its earlier rule. Stored values of `vb_key_targets`: `protected`, `balanced` (new),
`free` (unchanged meaning: the rule before section 93). No default changes.
- **Protected**: context lead capped at 3 nats; a tap in the central half of the printed cell (box) keeps the decision without context. Unchanged.
- **Balanced**: lead capped at 5 nats (6 since section 113); a smooth core instead of a box: inside the printed cell another key's lead over the printed key is
  multiplied by w(u), u = ((2dx/w)^4 + (2dy/h)^4)^(1/4), w = 0 for u <= 0.4, a smoothstep to 1 at u = 0.6 (`TapFieldParams.taper`, `taperEnd`).
  Every score is continuous (FreeCoreTest: 217,473 point pairs 0.5 px apart, no change above 0.18 nats; the 0.4 box jumped on 266), so the
  borders have no steps; the box's steps were visible as notches. Simulation (public text, 12 x 1,500 words, wrong letters per 1,000): see the
  table in the test notes; the box cost +1.8 against Free at gamma 1.2, the smooth core about 1 more.
- **Free**: no cap, no core (a key the context is sure of may cover its neighbors), and the one-pitch reach is smooth: a key whose cell is
  d > 1 pitch from the touch pays (d - 1)^2 / (2 x 0.25^2) nats (`softReach`), left out only beyond 40 nats. The hard cut left slivers of a
  third key where it crossed a large region. Synthetic sure priors (156 maps, gamma 1 and 2, three widths): maps with a thin piece or second
  piece 46 with the hard cut, 26 with the smooth reach, 25 with no reach at all: the rest is the rule's own (a neighbor squeezed between two
  large regions, at gamma 2 and wide touch widths). Decisions: Free with the smooth reach and with the cut agree on the simulation to 0.01
  wrong letters per 1,000 at gamma 1.2.
- **Covered labels**: with moving labels on, a letter whose printed middle another key's region holds is drawn at 40 % opacity
  (`KeyLabels.coveredOf`, `isCovered`), so a covered key reads as covered, not as a missing border.
- Learner: Balanced has its own statistics (`VbLearner.gammaBalanced`, cap 5, 6 since section 113; stored as a third block, a copy with two blocks starts it
  empty); Free's margin is uncapped again. Export: `learn_gamma_balanced` (schema 44); `kt_mode` 4 = Balanced.
- The key shapes and the moving labels are recomputed when the mode changes under the same state.

## 99. Audit fixes: private data out of the docs, the privacy text, the model load guard, the key-shape cache (branch p2-auditfix, no rule version change)
- **Private data.** The docs carry no numbers from anyone's own typing, no phone model, no machine or storage names and no host paths; where such a number justified a statement, the statement now rests on the public-data measurements of the same section or says that the value is not recorded here. `PrivateDataGuardTest` fails when one of those patterns (storage names, machine names, export file names, device models, host paths) comes back into the docs, the sources or the string resources.
- **Privacy text.** PRIVACY.md and the data screen now say what the personal store keeps: words typed after a leading sign (`@`, `#`, and `/ ! $ : . -`, stored with the sign and, for the last group, also as ordinary words) and web addresses typed in ordinary fields (scheme, host and the first path segment, section 101), plus the learned decision weights (numbers) and the debug correction log (text, off by default). The data screen's intro, the Erase summary, the export summary, the backup summary and the personal-store summary were rewritten; every kind of stored data is deletable on the data screen or the text says where (learned corrections: Text correction screen; correction log: its viewer). The editor trace holds 4,000 calls, not 600, and drops the key code of a key event in a private field.
- **Model load guard.** The unfinished-load marker (`<model>.loading`) now covers every model, the hash-verified known ones too. A load that did not finish waits before the next one (1 minute, doubling with each unfinished load in a row, at most 30 minutes, counted from the marker's time), so a load that kills the process is not repeated at every key press or restart; after two unfinished loads and the one automatic retry the model is refused until "Try again", as before. Before a load the file is checked against the memory the device reports free (`ModelMemory`: needed = file x 1.25 + 128 MB against `ActivityManager.MemoryInfo.availMem`; refused when it does not fit, asked again after 5 minutes; a warning when it fits by less than 30 % or on a low-RAM device with a file over 200 MB). The Language model screen shows the wait, the refusal and the warning. Tests: `ModelMemoryTest` (the decision), `LlmEngineGuardTest`, `LlmEngineTest`.
- **Key-shape cache.** With a custom or learned context weight `KeyPriors.fieldParams` made a new params object on every call, so the no-context field and the key-shape base map (both compared by identity) were rebuilt on every draw. The params are made once per mode and weight (`KeyZeroCacheTest`).
- **Settings.** Rows that act only with another switch are grayed, not hidden: the key-target pause button and the model key table (without key targets), the cascade, the spelling channel and Backspace as a letter (without the word decoder correcting), the context-weight number rows (without the custom switch), the comparison-model switch (without a comparison model). The key-targets summary is shown once. The default marker of the space-bar edge choices is derived from the constant. The "Use the model to order suggestions" row, which had no reader, is gone. The decoder, swipe and model summaries say English only; the automatic "I" is English only in swipe typing as it is in typing (`SwipeLanguageTest`). A settings backup file never restores `vb_test_*` and `vb_debug_*` (`RestorableTest`).
- **Left for decisions** (see the audit of 2026-11-28): the history of the repository, the stored form of addresses, the backup exclusions, the key decision's tails and widths, the label defaults.


- **Spelling channel default.** `vb_spelling_channel` ("Correct spelling mistakes") is now off by default (`LiveDecoder.DEFAULT_SPELLING_CHANNEL`): on public text the channel costs about 0.6 wrong words per 1,000 typed words for about two points on genuinely misspelled words. Anyone who never touched the switch gets off after the update. The rule version is unchanged (the rule is the same, only the default of one of its inputs). The benchmark script mirrors the app: its default systems line now has `chan=0` (the stored baseline of build 110 was made without the channel too).
- **Backup.** One switch, "Include learned data in Android backup" (`vb_backup_learned`), now on by default; on, the Android backup (cloud and device transfer) carries everything but the encrypted stores and the model: the settings, the inherited typing history and clipboard, and the plain copies of the learned data in `vb_backup/` (statistics and learned centers, learned capitals, the personal store with its handles, tags, signed words and addresses, learned corrections, learner weights). Off, only the settings go. A static rule file cannot follow a switch, so `VbBackupAgent` chooses at backup time (`BackupPolicy`, tested in `BackupPolicyTest`): on it lets the framework apply the XML rules as before, off it passes only the files `BackupPolicy.select` picks. The imported model is in neither position. The inherited settings backup file now carries the same plain copies (`vb_backup/*.vbt`, written fresh when the user starts the backup) and its restore puts them back, to be merged into the encrypted stores at the next start; a restore no longer removes the encrypted stores or the model from the files folder; an older file restores as before.
- **The hold key.** The strip's hold button keeps one icon, the diagonal arrows, in every state; the state shows in its look like Shift's: dimmed (the key targets move), full color (still for the next key), full color on a highlighted background (still until tapped again; `PauseButton.look`). Its redraw was slow because the key-shape picture waited for a prior that cannot come while the key targets are held still: `Req.expected` was `computeWanted()`, true while held, so a hold waited `WAIT_MS` (150 ms) and, when the last picture had a prior, `HOLD_MS` (1.5 s) more. It is now `KeyViz.priorExpected()` (false while held) and the static picture is drawn at once. Emulator, Free, shapes on, labels on, custom context weight 1.0, `scripts/vibeboard_hold_measure_vm.sh`: ms from the tap to the drawn picture, hold start 1833 (first), 184, 183, 183 before and 50, 33, 74, 50, 51 after; hold end 53 to 71 before and 42 to 59 after. (The emulator's CPU is several times slower than a phone's.) Debug lines `VbKeyViz` / `VbKeyLabels` give the stages.
- **The export's settings block** lists every preference the screens define or names it in `omitted`: `VbSettingDefaults` gained the missing ones (Backspace as a letter, the hold button, the model's predictions, comparison and custom-mixture switches, and the numbers and texts kept as strings, listed without a default), `SettingsBlock.CHOICES` the swipe start allowance, and `SettingsBlockCoverageTest` fails for a new setting that none of the lists knows. Auto-capitalization is listed with default off, which is the code's default (`Defaults.PREF_AUTO_CAP`, off for new installs), not a gap.

## 100. The settings in the data export (branch p2-exportsettings, no rule version change, no default changed)

So that a configuration can be reviewed from an export, schema 45 adds a `settings` block (docs/vibeboard-collect-schema.md, "settings"): every preference
with its value in effect, its default and whether it differs. Booleans, integers, longs and floats always; strings only for the closed-choice settings on
`SettingsBlock.CHOICES` (themes, swipe actions, haptic style and profile, number keys, key targets, space bar edge, toolbar mode, language key); all other
strings and string sets are left out and only their key goes into `omitted`. The defaults of the `vb_` preferences come from `VbSettingDefaults`
(VbDefaultsTest compares it to its table). `scripts/vibeboard_decoder_shadow_analysis.py --settings` prints the block as a table. The export screen
and its search entry say that the settings are included.

## 101. The stored form of addresses: scheme, host and the first path segment (branch p2-addrform, no rule version change)
Section 95 first kept a typed address as scheme, host and the whole path. It is now kept as scheme (if typed), host and at most the first path segment only (`https://example.org/docs` of `https://example.org/docs/a/b`); anything deeper, the query and the fragment are dropped, an address with user-info is never kept. The one function that decides the form is `AddressRule.storedForm`. Entries stored in the longer form are cut to the new form when the store is read (and after an import of an older backup): entries that become equal are merged (counts, uses and last day added), an entry that has no valid form is dropped (`PersonalModel.renameAddresses`, test `addressesKeptInALongerFormAreCutAndMerged`). Completions offer the stored form.

## 102. Audit, second batch: a touch term with a tail (option, off), learner state across versions, short words, the word decoder's fixes (branch p2-audit2, RULE_VERSION 28, export schema 46, learner format 4)

### A touch term with a tail (setting `vb_touch_tail`, Developer, off by default)
**Why.** The key decision's touch term ([TapField]) is one Gaussian per key with the shared widths. The word decoder's touch model has had a tail since its first fit (4 % of taps from a component of three times the variance), the key decision none. Taps vary in width from tap to tap, and the contested ones (those near a border, or far from their aim) come from the wide part, so one Gaussian with the pooled variance is too sure about a tap deep in a neighbor's cell.

**Public data.** How We Type (Jiang et al., CHI 2020; 30 people, one finger and two thumbs, Finnish transcription; about 25,000 letter taps). Labels come from the target sentence aligned to the final text (a deleted tap takes the target letter of its position), so they do not depend on any decision rule. Per person: per-key offsets (shrunk) and per-axis widths removed (median widths 0.210 across, 0.232 up and down, letter pitches). The normalized taps have kurtosis 7.1 across and 6.5 up and down (Gaussian 3); 0.86 % lie beyond 3 sd (Gaussian 0.27 %).
- A width that depends on the time since the previous tap explains nothing (best factor exp(-0.02 u), u the standardized log interval: held out by person +0.0005 nats per tap).
- A narrow plus wide scale mixture with the shared variance (the touch model's parametrization) explains most: held out by person +0.066 nats per tap of density. For the decision (the aim against its touch-nearest other key, letter base rates as the prior, the prior's weight refitted per term), log-loss per tap: single Gaussian 0.148; 4 % x 3 0.102; 4 % x 4 0.095; 4 % x 8 (the best) 0.089. Wrong keys with only base rates: no difference (the tail matters where the context is strong).
- Choice: a two-component mixture, not a speed-dependent width (the data show no speed effect; the mixture is the decoder's own family). Weight 4 %, wide variance 4 times the shared one (`TapFieldParams.TOUCH_TAIL_WEIGHT`, `TOUCH_TAIL_SCALE`). The heavier best fit (x 8) is not taken: it loses to the single Gaussian for a Gaussian typist at the higher weights the learner can apply, and in Balanced a sure key's slowly decaying tail takes small second pieces at the border of two other keys within its reach (128 of 468 synthetic maps against 16 with x 4 and 0 with the single Gaussian; centers and areas are kept in all).
- What changes: between a letter and its neighbor one pitch away (sd 0.21), the log-odds at the border stay 0, at 0.1 pitch from it the tail is a little surer (the narrow part's sd is 0.94 of the shared one), at the neighbor's center the tail gives about 7 nats against the aim where the Gaussian gives 11: the context can decide taps far from their aim. Without context the borders between letters of equal widths do not move.

**Public simulation** (public text, n-gram prior, 14 shards of 1,200 test words, live options: two widths, space edge, slip 0.01; wrong letter keys per 1,000 letter taps, single Gaussian / tail, each at its best context weight; paired standard errors about 0.3): heavy-tailed typist (printed centers, widths 0.21 / 0.232, the 4 % x 8 shape): Protected 21.6 / 20.1, Balanced 19.4 / 16.8, Free 14.3 / 12.8; Gaussian typist: 8.44 / 8.00, 6.79 / 6.64, 6.51 / 6.59. At the default weight 0.5 the tail is better in every mode for both typists. Best weights with the tail: Protected 0.75, Balanced 1.0, Free 1.0 (single Gaussian 0.75, 1.0, 1.25): never higher. The default weight of the tail is therefore 0.5 in every mode, like the single Gaussian's (`KeyPriors.GAMMA_TAIL_*`).

**Balanced with the tail.** Every key keeps its center and an area at context weights 0.5 to 2 and widths 0.18 to 0.3, for priors sure of each letter and random ones, at slip 0.01 and at the largest slip share; a tap in the core keeps the decision without context (`TapFieldTailTest`). The cap (5 nats) and the fade (0.4 to 0.6) were checked again in the simulation (numbers below in the project notes): a larger cap gains about as much with the tail as with the single Gaussian, a smaller one loses as much; both stay, since they are what keeps every key's middle.

**Shadow comparison.** While the switch is off, every labeled letter tap that had a context prior is decided again with the tail from its own prior snapshot (the mode in effect, the tail's own context weight); counters `touch_tail.off.MODE.{taps,differs,tail_right,gauss_right}` and the same with `.plain` (words kept as typed: their labels are the decided key unless the user fixed it, so they lean toward the term in effect). With the switch on the same counters run under `touch_tail.on.` with the single Gaussian in shadow. Numbers only, behind the keep gate (`TailShadow`).

**Its own context weight.** Each touch term has its own learner blocks per mode (`VbLearner`: `tailFree`, `tailProtected`, `tailBalanced`, centered on the tail's default). Every labeled tap feeds both terms: the one in effect as before, the other in shadow (its monitor does not judge it: it decided nothing). Switching the option on uses the tail's learned value once it is ready; switching it off brings the single Gaussian's back. The weight is never learned jointly with the width (section 73).

### Learner state across versions
- **The word learner** (decision weights) is reset only when its features change: the decoder's touch and language-model terms of each reading against the typed string. `LiveDecoder.WORD_BASIS_SINCE` (25) is the first rule version with today's features; statistics of any version from it to `RULE_VERSION` are kept (`VbLearner.sameWordBasis`). The key decision's version is no longer compared for word blocks (it is still recorded). Rules 26 and 27 changed only the key decision and 28 only how a decision is taken from the same terms: none of them resets the word learner any more.
- **The context weight's learner** stores each block (mode x touch term) with its own version, `KeyDecision.version(mode, tail)`: the touch term's version (`VERSION` 4 for the single Gaussian, `TAIL_VERSION` for the tail) and the mode's margin rule (`FREE_RULE`, `PROTECTED_RULE`, `BALANCED_RULE`, all 0). A change drops only the blocks it concerns. Learner file format 4; format 3 (one version for every block) is read as the single Gaussian's blocks.
- **Re-estimation where a reset happens** (`LearnerSeed`): a block that is empty while its sibling (same mode, other term) has learned is re-estimated once from the tap sample the phone keeps (up to 20,000 labeled taps, schema 25 fields): position relative to the label's center, label, logged touch-nearest competitor, the pair's log-prior ratio. The touch terms are computed again with the block's term (today's centers and widths). Free is re-estimated exactly up to the rows' rounding; Protected and Balanced approximately (the rows keep only the pair's prior ratio, so the cap is applied as if the more probable of the two were the most probable of all, and the printed key's prior is taken as the lower of the two when it is neither). This fills the tail's blocks at the upgrade from the user's past taps. Never after "Reset learned weights" (both siblings are empty then).
- **What cannot be re-estimated:** word blocks. The decision events the phone keeps (the last 5,000 words) carry each reading's terms and the outcome but no strings, so the apostrophe-only flag and readings equal to the typed string cannot be told apart; a re-estimate would be approximate. Not built, since nothing in this branch resets a word block.

### Short words under learned weights (rule 28)
With the learned decision weights acting, `WordWeights.margin` gave a literal of one or two letters a class margin of 0, so it needed 2.5 / 1.0 nats where the rule without learned weights needs 3.0 / 1.5 (class margin 0.5 plus the short margin): as soon as the learner left its defaults, short words were replaced 0.5 nats more easily. A short literal now takes the known-word margin plus its short margin; the learner's features are unchanged (the fitted typed-string offsets are not used by any decision). Test: `LearnedDefaultsTest` (the learned path with the defaults decides exactly as `CascadeRule.decide`, 20,000 random cases).

### The word decoder's fixes

- **One live operating point.** `LiveParams` (engine) holds the options the keyboard decodes words with (margins, short margins, chat bonus, spelling rate and channel, stray-space and Backspace priors); `LiveDecoder.newDecoder` and the evaluators `StrayEval`, `KeyPriorEval`, `ChatEval`, `PersonalEval`, `MixStoreEval` and `BkspEval` build their `DecoderParams` from it, and `LiveDecoderParamsTest` compares every field with the options the app used before. The evaluators took copies that had drifted (the join margin 4 against 5, the double-space prior 0.05 against 0.0005, the end margin 5 against 4, and no spelling channel, short margins or chat bonus in four of them); their numbers move to the phone's operating point, so an earlier number of these evaluators is not comparable with a new one. The switches stay keys of the evaluators (`channel=0`, `lm=`, the stray-space keys).
- **The unsure window of the cascade** (`CascadeRule.unsure`) sits on the margin the decision uses: for a literal of one or two letters the short margin is part of it (before, the window was off by that margin, 2.5 or 1.0 nats, and the model was asked about a slightly different set of short words).
- **The shadow decode passes what the live decode passes**: the learned correction as a candidate and the Backspace readings (`LiveDecoder.extrasFor`, kept in the `ShadowNote`), so the live output is among the shadow's ranked readings (the logged `live_index` was -1 when the live output was one of those). Shadow rows of words with a learned correction or a Backspace reading now carry those candidates.
- **A word after a sign is protected from its second kept use** (section 95 says so; the code protected it from the first): `VbPersonal.tokenKnown` uses the store's own notion of known (twice, or restored, slip-like uses counting half), which `VbPersonal.tokenUses` did not.
- **A learned correction does not take a target the store doubts** (`LearnedCorrections.acceptsTarget`): a string used twice or more that looks like a slip or was fixed by hand more often than kept, a fragment left behind, is not made the target of a new pair. Counter `corrections.target_doubted`.
- **Not changed, on purpose.** Words after `/ ! $ : . -` also enter the ordinary word store (section 95): `/test` typed three times teaches `test` for prose. That is the intended design; a word typed after a sign in code or chat is also a word.

## 103. The suggestion strip is never left empty, and the list of what the keyboard has learned (branch p2-audit3, no rule version change, no default changed)
- **Neutral strip filled.** HeliBoard's neutral strip (nothing, or the punctuation list when that setting is on) now asks the keyboard's own next-word pipeline for words in an ordinary field with suggestions and next-word predictions on: the table's and the store's sentence starts, the n-gram's followers of the words before the cursor, the model where it is allowed (`StripRequest.neutral`; the rules of when are `dev.vibeboard.strip.NeverEmpty`). Where no plain word stands before the cursor (after "/", "://", a mark) the sentence starts of the table are the fallback, as at a sentence start. States: after a sign, after "://", an emptied field (after Backspace taps or a hold: the hint to set start suggestions counts as neutral, the user's own start suggestions stay), while Backspace is held (refreshed at most every 350 ms, only where the cursor is not inside a word), a plain empty strip in the middle of a line. Unchanged: suggestions or next-word predictions off, password, no-learning, e-mail and address fields and the keyboard's own app (the pipeline's gates), completions the app supplies, a selection, an unknown cursor, a batch input, a slow input connection, a language without spaces, and the paste chip (it is put on the neutral strip first). Inside a word during a hold nothing can be offered without composing text, which the hold avoids by design; completions return at the release.
- **Learned entries list** (Your data and privacy, "What the keyboard has learned"; in the settings search): the personal store's words, the learned capitals, the sign words, the addresses and the learned corrections, each kind with its count, searchable, each entry with "Forget". It reads the existing stores on a background thread, stores nothing new, is shown on the device only and lists nothing from private fields (nothing from them is stored).
- Key-shape caches are released on trim memory and destroy (audit finding 31). Benchmark: the regression benchmark now also has "app defaults" rows (decoder options read from the build's own constants, so a changed default is seen).
- While Backspace is held the refresh is shown though a finger is down (`StripRequest.held`: the finger is the Backspace's, no key is under it); with no context the table knows (names, other languages) the neutral fill falls back to the sentence starts. Digit slips ("5he") are read only where the QWERTY top row sits under the digits of the layout shown (`DigitSlips.rowIsQwerty`, audit finding 29); other layouts get no digit-to-letter reading.

## 104. Constants from public data (branch p2-publicconst, rule version 29; export schema unchanged)

**Rule.** A constant, default or bound in the code is justified by public data, by geometry or a derivation, by the public-text simulation (section 4), or
it is a stated assumption or design choice. What is specific to one person is learned on that person's phone from its own counters, with the constant only
as the starting point. `docs/constants-provenance.md` is the registry for the touch and decision files (ShadowTouch, TapField, SpaceEdge, HitOffsets,
LiveParams): every `const val` there has a row with its value, its class and its source, and `PrivateDataGuardTest` fails when a constant is missing,
when its value differs, or when a row names no source.

**Public data.** How We Type (Jiang et al., CHI 2020): the mobile typing log of 30 people in two postures (one finger, two thumbs), 28,111 taps labeled by
the target sentence (so the labels do not depend on any decision rule), key pitch P = 130 px. Used for research only and not redistributed; only the
numbers below are quoted. The text statistics come from the evaluation's public text (oasst1 and hh-rlhf human turns, train split).

**What changed.**

| constant | before | now | source |
|---|---|---|---|
| decoder touch tail (ShadowTouch.TAIL_WEIGHT x TAIL_SCALE) | 4 % x 3 | 4 % x 4 (the key decision's TapFieldParams.TOUCH_TAIL_*) | How We Type letter taps, decision log-loss: Gaussian 0.148, 4 % x 3 0.102, 4 % x 4 0.095, 4 % x 8 0.089 (section 102; x 4 for the reasons given there) |
| letters per word for the move rates (ShadowTouch.AVG_LETTERS) | 4.3 | 4.8 | public text: 4.82 letters per word |
| doubled-letter positions per word (ShadowTouch.AVG_DOUBLES) | 0.3 | 0.09 | public text: 0.093; the simulation has always used these two values (engine-eval textStats) |
| space edge: spread with no data (SpaceParams.sigmaPriorP) | 0.25 | 0.23 | median vertical spread of one person's letter taps 0.232 P (60 typist-postures; Space taps, robust: 0.235) |
| simulated typist's covariance factor (engine-eval `spread`) | 0.9 | 1 | no calibration by default; an operator may calibrate against their own labeled sample on the command line |
| simulated typist's tail (engine-eval `tail`) and the decoders' tail (`dtail`, new) | 4 % x 3, one option | both 4 % x 4 by default, separate options | as the app |

Kept, now with a public source: the space edge's floors (Space 0.12 P: the smallest robust spread of one person's Space taps is 0.12; letters 0.15 P: the
smallest letter spread is 0.14) and the "bold" guard of two spreads (bottom-row letter taps beyond two of their typist's own spreads: 2.1 % of 2,545, a
normal distribution 2.3 %; beyond 4.5, the "cautious" guard, 0.04 %). Kept as assumptions, said so in their comments: the half-life of the learned key
centers (one week: no public data follows one person's taps over weeks; where the centers go is learned on the device), the generic slip share 0.01 (How
We Type puts at most 1.5 % of letter taps in another letter's central half, an upper bound because labels come from aligning the final text). For
comparison, How We Type has 2.6 % of the taps aimed at Space landing on a letter key and 3.5 % above the bar's top edge.

**Learned on the device, unchanged.** The touch model's per-key centers and spreads (ShadowTouch fits the phone's own cell sums once it has 300 labeled
letter taps), the slip share (the phone's own core slips against the generic share), the per-word mistake rates behind the move model
(MoveModel.fromCounters on the phone's own counters, the defaults only before 50 labeled words), the learned key centers and the space edge, the context
weight and the decision weights. Rule 29 changes no stored format, and the word features are kept (the touch term differs only beyond about six spreads
from a key; the edit prices by 0.1 to 0.2 nats): LearnerMigrationTest checks that what rule 28 learned is in effect after the upgrade.

**Password fields record nothing.** A password field of any kind, including number, visible and web passwords and a password field on the lock screen,
keeps nothing at all: no statistic, no count of words, no timing, no trace line (even with the private-field trace on) and no learned value; typing in one
leaves every store byte for byte unchanged. The gate closes as the field's input starts and stays closed until the next ordinary field begins, so a late
result from a password field is refused. Other fields that keep nothing (e-mail and web-address fields) still count words by field type, without their text.
Tests: VbPrivateFieldsTest (every password variation closes the gate; nothing kept, not even a count; nothing typed there lands later), VbTracePrivateTest.

**Not verified.** The effect of the new tail and move rates on a phone (the simulation's numbers are in the change's notes); How We Type is Finnish
transcription typing on one phone model, so its numbers are a reference, not every typist.

## 105. One ranking of the next word, the inspector's Suggestions page, and a strip drawn once (branch p2-predinspect, no rule version change, no default changed)

**The case.** A word the user often types after another (synthetic: "lmao" followed by "purple monkey", six times) appeared on the strip
right after the space and was replaced about 90 ms later by generic words. Emulator, build 139, editor trace: the keyboard's own strip at
the space (one word, from its history), then the model's strip 91 ms later with three other words. The keyboard's strip comes first
(HeliBoard's next-word prediction from its history dictionary); the model's answer replaces it (`PredictController.deliver`; words of the
first picture keep their slot only if they are among the model's best three, `StripArranger`). The model's ranking did take the user's
evidence into account, but only as a bounded factor: the personal store's weight (section 19) is capped at 50x and normalized, the history
boost at 64x. The inspector's page shows the numbers of the case: the model gives the follower ln P -14.4, "the" -7.5 and "lmao" -5.3; the
store's weight is at its cap (x50, +3.9 nats), so the follower stays 3 nats behind and is pushed out, however often the user typed it.
Not the cause: the key-target table request at the space (no strip result), completions (not used after a space), the paste chip and the
neutral strip (not drawn in this case).

**The rule.** With the model, the strip's next words come from one ranking that mixes the pipeline's own distribution with the user's:

    P(w) = (1 - lambda) P_bg(w) + lambda P_user(w | context),   lambda = 0.7 c / (c + 4 t)

P_bg is the pipeline's score as before (model, n-gram, the store's personal weight) turned into probabilities over the candidates with the
model's own mass on them (M exp(s_w) / sum exp(s), M = sum of the candidates' model probabilities); P_user is the store's own estimate
(`PersonalModel.userNext`: Witten-Bell over its triples, pairs and words, known words only); c is the faded count of the last word as a context
in the store and t the number of different words that followed it (the Witten-Bell form: a word the user always continues the same way gets a
large share, a word with many different followers a small one). With no evidence for the context (c = 0) the ranking is exactly the old one.
A known word of the user that the model cannot score keeps lambda P_user. `PersonalPredictParams.mix`, `Predictor.rank` (`mixRank`),
`PersonalPredict.WITH_MODEL`. The strip without the model keeps its own mixture (section 22). A later stage can still change the strip, but a
slot backed by the user's evidence is pushed out only if the combined ranking puts another word above it.

**Public data** (`EvalMain ppred` with `mix=L:K:B:T`, the 24 public chat writers of section 22, history = the words right before the test
text, test = the next 1,000 positions with the model; settings chosen on the odd writers by the mean top-3 rate at 100 / 1,000 / 10,000
words over lambdaMax 0.5-1, k 0.5-32, with and without the follower count t, with and without the store's weight in the background;
held-out even writers, 12,000 positions per history size, top-1 / top-3 %):

| history | model only | the store only | today | one ranking |
|---:|---|---|---|---|
| 100 | 13.43 / 22.96 | 0.78 / 0.84 | 13.53 / 22.95 | 13.56 / 22.97 |
| 1,000 | 14.59 / 24.52 | 4.03 / 6.28 | 14.71 / 24.80 | 14.73 / 24.73 |
| 10,000 | 14.62 / 24.54 | 8.15 / 13.80 | 14.79 / 24.94 | 15.00 / 25.65 |
| 10,000, contexts with c >= 3 (7,206) | 15.81 / 26.28 | 11.62 / 20.46 | 16.00 / 26.82 | 16.25 / 27.98 |

"Model only" = the model and the n-gram without the user's history; "the store only" = the store's three most frequent continuations.
Without the follower count (lambda = 0.7 c / (c + 4)) the mixture lost top-3 at 1,000 words (24.04 against 24.80): frequent words have
large counts and many followers. The dev writers gave the same picture (mean top-3 23.41 against 23.40 today, top-1 13.47 against 13.38).
So the rule costs nothing measurable on average and helps where the user has a real habit; the reported case is the extreme of it.

**The user's exports** (aggregates only, six exports, 12,662 next-word events): the model's answer replaced the strip in 4,490 events,
equalled it in 100, was late in 94 and was voided by typing or a touch in 7,111; its time to the main thread p50 65 ms, p75 80 ms, p90
105 ms. Strips the keyboard kept had a slot from the user's history in 89 % of events, strips the model replaced in 66 %. 14 predictions
were taken (10 history, 3 model, 1 table): too few to measure the rule's effect on what the user takes; the exports carry no words, so the
rule cannot be replayed on them.

**A strip drawn once** (`StripHold`): when the model is warm and quick (at least 4 answers, the last within 60 s, 3 of 4 recent answers
within 105 ms), the keyboard's own next-word strip waits the 75th percentile of the recent answer times plus 15 ms (at most 120 ms) and
the model's answer is drawn in its place; every other outcome (same words, late, void, no request, a touch, a key) draws the keyboard's
strip at once, at the latest at the end of the wait. Only the drawing waits. On the user's phone (p75 80 ms) that is about 95 ms.

**The Suggestions page** (decision inspector, second tab): the pictures of the strip since the last key (stage: keyboard, model,
personal, start, typing, neutral, paste chip; ms after the key; the words by slot), what each stage did with its answer (shown, same words,
late, typed or touched since, newer request), then the candidates: the words on the strip first, then the best others (about 13), each with
the numbers of its sources (the keyboard's rank and dictionary with its score, the n-gram's ln P, the model's ln P, the personal weight or
history boost, the store's P_user and share), the combined score and rank of the stage that decided, and why a better-ranked word is not
shown. Live data only: references to what the stages computed anyway, held for the current position while the inspector's setting is on;
nothing is stored or exported. On the emulator, in the minutes after an install the model's next-word answers came late (800 to 920 ms,
so the page showed the keyboard's picture and "late"); after a restart they came within 10 ms of the keyboard's strip again, with the
inspector on or off. Not explained.

**Emulator, after** (test build of this branch, same learned data): the keyboard's strip "purple" in the middle, the model's strip 9 ms later
"lmao | purple | so": the follower keeps its slot, generic words fill the others. The page shows it first with the store's P_user 86 %, share
0.42 (c = 6, t = 1), the model's ln P -16.4 and the personal weight at its cap.

**Counters** (numbers only, `pred.*`, docs/vibeboard-collect-schema.md): `pred.strip_first`, `pred.strip_replaced_500`,
`pred.strip_hist_out_500`, `pred.take_hist|dict|table|model|store|other`. The editor trace's `cb=strip` lines carry the stage, the
per-slot fingerprints and the history slots (never the words).

**Not measured:** the hold and the page's cost on a phone; HeliBoard's real history dictionary when the personal store is not usable in a
field (then the old history boost applies and a strong follower can still be pushed out); writers other than the public chat writers.
## 106. Long-press symbols use (branch p2-symbolpos; no rule version change, no default changed, export schema unchanged)

The keyboard decides which key a touch goes to with one function (`TapField`): learned key centers (per posture) plus, in the moving modes (Protected, Balanced, Free), a context term from the language model. The language model predicts letters, not symbols, so when a long press asks for a symbol the context should not decide which key that was.

- Setting "Long-press symbols use" (`vb_symbol_keys`, Typing accuracy, beside the key-target rows and in the settings search), three choices: `moving` (default: the key the tap decision gave, so the symbols move with the key targets, exactly as before), `learned` (the same decision function with the context term zero: the learned centers of the posture in effect and the touch term in effect, no language-model term, `KeyPriors.zeroFor`), `printed` (the printed cell, `KeyDetector.stockKeyAt`). Shown grayed while key targets are Off, with the line that applies there: nothing changes, a long press uses the key a tap on that spot gets (the printed keys, or the learned regions when the personal hit regions are on). Also not in play in fields where the key-target machinery is off (password, e-mail, address fields, the lock screen, the keyboard's own app) and on every keyboard that is not the main alphabet one.
- Behavior (`SymbolPos`, `PointerTracker.onLongPressed`): a tap is decided exactly as before. When a press becomes a long press (the popup, or the single popup character that types at once, including the swipe-start allowance of build 124) the key whose symbol is used is chosen from the touch-DOWN point by the rule. If it is another key than the tap picked at touch-down, the pressed-key highlight moves to it, its popup opens (or its single popup character is typed) and nothing of the tap's key is typed. If that key has no symbol, no popup opens and the press stays a tap of its own key (a release types it). The timer also starts for a key that has no long press of its own when the rule gives one that has. Applies to the letters, digits, comma and period; not to a finger that has left the key it went down on, nor Shift, Backspace, Enter, 123 or the space bar. The hold key and the password / own-app fields behave as before.
- Drawing: under `learned` each hint symbol is drawn at a FIXED place per key: the printed place moved by the offset between the centroid of the key's context-free region and the centroid of its printed cell (the same raster as the moving letters, `KeyLabels.centroids` on the zero function, kept inside the key by `KeyLabels.followDelta`), a little up and to the right of the middle of the region. It changes only when the learned centers, the posture, the touch term or the mode change, never with the context, also while "Move key labels" moves the letters; the letters keep clear of the symbol's box (widened by the offset). Under `printed` the symbols stay at the printed places. "Hint symbols follow the letters" applies only to `moving`; the switch is shown grayed with a line saying why under the other two.
- While a long press lasts (under `learned` and `printed`, from the moment it fires until the finger lifts) what is drawn switches to the rule's picture: the moved letters glide (the usual two frames) to the context-free learned positions (the cached offsets of the hint symbols, nothing is computed at the long press) or to the printed ones, and the key shapes (and the developer overlay) show that rule's regions (a cached picture, rendered ahead after every live picture, shown at once; the live one is kept and returns at the release). An ordinary tap that ends before the long-press timeout draws nothing of this.
- Counters (numbers only): `symbol_lp.total.<choice>` long presses on a swappable tap key per choice in effect; `symbol_lp.differs.learned` / `.printed` those where the choice in effect gave another key than the tap's; `symbol_lp.shadow_differs.learned` / `.printed` while the choice is `moving`: those where that rule would have.
- Emulator check (synthetic input, fresh install, Free, context weight 1.2, long-press timeout 100 ms, key shapes on, after typing "becau" so that the prior is sure of one letter): a long press at the middle of a key the context has covered opens the popup of the key under `learned` (that key's symbols) and of the covered-over neighbor under `moving`; the letters and the key shapes switch to the context-free picture 0 ms (cached shapes) and 8 ms (letters, two frames) after the long press fires, and back 17 ms after the release; five quick taps switch nothing.

## 107. The decided defaults, and why an existing install does not change (branch p2-defaults, defaults generation 1, 2026-11-28; no rule version change)

**What changed for a fresh install** (table: setting, old default, new default; the list is `DefaultGenerations.GENERATIONS`, generation 1):

| Setting (stored key) | Old | New |
|---|---|---|
| Key targets (`vb_key_targets`) | off | balanced |
| Move key labels (`vb_key_labels_protected`; `vb_key_labels_free` was already on) | off | on |
| Hint symbols follow the letters (`vb_hints_follow_labels`) | off | on |
| Key targets use the language model (`vb_key_priors_model`) | off | on |
| Learn the context weight (`vb_learn_gamma`) | off | on |
| Touch term with a tail (`vb_touch_tail`) | off | on |
| Key centers per posture (`vb_posture_touch`) | off | on |
| Completions (`vb_completions`) | off | on |
| Swipe start allowance (`vb_swipe_start_ms`) | off | 200 |
| Suggestion log (`vb_collect_tuning`) | on | off |
| Timing log (`vb_collect_timing`) | on | off |
| Previous-message shadow (`vb_prevmsg_shadow`, hidden) | on | off |
| Auto-capitalization (`auto_cap`) | off | on |
| Double-space period (`use_double_space_period`) | off | on |
| Backspace undoes an autocorrection (`backspace_reverts_autocorrect`) | off | on |
| Keep suggestions lowercase (`vb_keep_lowercase`) | on | off |
| Absorb a space typed after an automatic space (`vb_absorb_space_after_pick`; now also after the immediate space of . , ; : ! ?) | off | on |

**Generation 2 (2026-11-29, section 110):** Emoji key (`show_emoji_key`) off to on; Theme colors, day (`theme_colors`) swiftkey to light (night theme unchanged: swiftkey; the keyboard follows the system).

**Generation 3 (2026-11-29, section 116):** Show key shapes (`vb_show_key_shapes`) off to on, and its row moves from Developer to the Key targets section of Typing accuracy. An install that has seen generation 2 keeps it off unless it switched it on.

Not changed on purpose: "Measure suggestions with the model" (`vb_llm_shadow`) is, in the code, the switch that lets the model take part at all (the cascade, the second opinion, swipe and the wake all ask `LlmGlue.enabled()`), not only a measurement, so it stays as it was (on once a model is imported). "Use my key centers in address fields" (`vb_offsets_in_url_fields`) was already on in the code; only the bookkeeping (the export's default table and VbDefaultsTest) said off and now agrees.

The suggestion log off needed one code change: a word's event number (what the model glue and the decoder follow) used to come only from the log's record, so switching the log off silently switched the per-word machinery off. With the log off the word now gets its number without a record, the way "Only what typing needs" does (`VbCollect.onSuggestions`).

**Existing installs keep their behavior.** A default only applies where nothing is stored, so changing one changes every install that never set the switch. At the first start after an upgrade (`DefaultsMigration.run`, from `App.onCreate`, before anything reads a preference), every setting of the table with no stored value is given its OLD default as an explicit stored value (`DefaultGenerations.freezeWrites`, a pure function; stored values are never overwritten; a setting whose older alias is stored, the old key-target switch `vb_key_priors`, is left to the alias). The generation the install has seen is stored (`vb_defaults_generation`, an int) at every first start. Without it:
- stored preferences, learned data or an imported model on the device, or a last-update time later than the first-install time: an UPGRADE (freeze); a restore from backup onto a fresh install brings the old install's preferences before the first start and lands here; the in-app restore of a settings backup runs the migration again (an old backup has no marker);
- none of these: a FRESH install; nothing is written but the marker.
A wrong "fresh" would change someone's settings, a wrong "upgrade" only keeps the old defaults, so any doubt means upgrade (known case: after "clear storage" on a phone that was updated earlier, the install reads as an upgrade). The NEXT default change needs one new `Generation` entry (next id, date, old value as a literal, new value) plus the constant and the expected row of `VbDefaultsTest`; the migration, the action below and `DefaultGenerationsTest` read the list (rows must chain; the latest new values must equal the code's defaults; a row whose old and new values are equal is dormant).

**"Use the recommended defaults"** (Developer, last row; searchable): after a confirmation that names how many settings will change, it removes the stored values of the settings of the table (and their aliases), so the install follows the current and future defaults; the marker, other settings and everything learned stay. This is how an install that was frozen opts in.

**Export.** The `settings` block marks a setting `changed` when its value differs from the default of the build that wrote it: a frozen old default now reads as changed (`changed` 1) though the person never touched it. The block lists `vb_defaults_generation` (no default, `changed` null): 0 or absent means an install from before generations.

**Posture on, before the calibration.** With "Key centers per posture" on and no calibration done the side is unknown: the detector starts at two thumbs, so taps are decided with the two-thumb centers (the pooled centers shrunk by the posture's own taps, which start at the pooled values); a stretch of one-thumb typing whose side is not yet known uses the mixture of both one-thumb centers (section 81) and is not added to the two-thumb centers (they learn from taps attributed to two thumbs only); the calibration (Your data and privacy) is offered, never required.

**One space after a typed ". ".** The immediate automatic space after a mark (section 80ff, `vb_autospace_immediate`) made a typed space a real second space ("word.  Next"). With the new defaults that would hit every new user, so the existing switch "Absorb a space typed after an automatic space" (`vb_absorb_space_after_pick`, formerly only after a picked suggestion) is on by default and also applies after the immediate space of a mark: the typed space is swallowed, the state stays weak (a mark typed next still goes against the previous one) and no double-space period comes of it; a double space after a word still makes ". ". Existing installs keep the old behavior (generation 1 row). The key targets choice dialog puts a long description below the choices (`ListPickerDialog`) so that on a small screen all modes are visible.

## 108. The key's own letter in its long-press menu (branch p2-selfpopup; no rule version change, no default changed, export schema unchanged)

Why: with key targets in a moving mode (Free) a key the language model is nearly sure of can take over a neighbor's whole area, and the neighbor cannot be tapped. "Long-press symbols use" (106) already lets a long press at that place reach the covered key's popup (learned positions, or printed keys). If that popup holds the key's own letter, the covered letter is typed with a long press and a short slide, without the hold key.

- Setting "Add each key's own letter to its long-press menu" (`vb_self_popup`, Typing accuracy, right under "Long-press symbols use", in the settings search), OFF by default. Changing it builds the keyboard again. No existing default changes.
- Contents (`SelfPopup`, called from `Key.KeyParams`): with the switch on, every letter key of an alphabet keyboard (a single letter code point as its label, no icon, no explicit other code) gets its own character in its popup, in the shift state of the keyboard it is built for (the same upper-casing as the other entries: a capital on the shifted and caps-lock keyboards). Symbol pages, digits, punctuation and function keys are untouched. A popup that already holds the letter is left as it is. The redundant-popup filter of multi-language layouts keeps the own letter (it would otherwise remove it because the letter is on the base layout).
- The default entry (what a release without sliding types) does not change: it is entry 0, the hint symbol or the first popup character. The own letter is entry 1. In the automatic popup order (all bundled layouts) entry 1 is the one directly beside the default entry on the side toward the inside of the keyboard: right of it, and left of it where the popup is flipped at the right edge of the keyboard (`PopupKeysKeyboard`: the first extra entry goes right, to the left when the right side has no room). So on every key the own letter is one entry of sliding away, the same direction as the first extra entry has always been; the other entries keep their order and move one place further out. A second row "below" is not possible: the popup grows only upward and sideways. A popup in a fixed order (an explicit arrangement by a layout author; one bundled layout) is left alone.
- Keys with a single popup character: they showed a popup of one entry that types on release (nothing in the bundled alphabet layouts types at once; `!noPanelAutoPopupKey!` is only on the phone and number layouts and the Shift key); with the switch on the popup has two entries: the symbol (default) and the own letter next to it. A key with no popup at all gets a popup of just its own letter, entry 0, so a long press opens a one-entry popup and types the letter on release (a long press used to do nothing there). Long presses of the symbol keys are a little slower with the switch on: the finger must lift, and the popup is wider by one entry. The flag that types a single character at once is cleared for letter keys so the popup always shows.
- Typing: the entry is chosen in the popup like any other, which sends the key's code without coordinates (`PopupKeysKeyboardView.onKeyInput`: coordinates only where the popup keyboard has proximity-character correction, which it does not): the character goes through the normal typing path (composing word, decoder, capitalization) as a tap of that key would, with the word decoder seeing a letter without a touch position. DECISION on the touch statistics: such a letter is EXCLUDED from them: it was not a tap at that place, and a tap position taken as the key's center would teach the learned centers and the spreads a perfect tap. `VbTouch` ignores everything typed on a popup keyboard, so nothing was added for this (unit-tested: the entry has the key's code, no output text, and the popup keyboard sends no coordinates).
- With "Long-press symbols use": all three choices work, because the popup is part of the key the choice picks (the popup of a covered key under `learned` / `printed`, the tap's key under `moving`); with the switch on every letter key has a popup, so the long press of a pick without a popup that used to stay a tap now opens one. The hold key (a long press while the hold is on finds the keys as taps do), the swipe-start allowance of build 124 (a slide toward a popup entry is not a swipe: the guard is unchanged and is checked with the new entries on the same side) and the drawing switch of build 144 (the picture switches at the long press as before) are untouched code paths.
- Tests: `SelfPopupTest` (popup contents of every letter key of the shipped English layout with the switch off and on, in the unshifted, shifted, automatic-shift and caps-lock keyboards; the default entry unchanged; the own entry's code; the popup geometry, one step from the default, left at the right edge; no proximity correction), `InputLogicTest.popupLetterWithoutCoordinatesContinuesTheWord` (the typed path), the settings tests (default off, search).

## 109. Capitals follow the text; nothing is learned in address and e-mail fields (branch capfix; no rule version change, no default changed, export schema unchanged)

Found by typing in ordinary apps with the shipped defaults (auto-capitalization on, double-space period on, a model imported, so the word decoder on),
a combination the earlier tests had not used.

**A capital after a period only where a sentence starts.** After a mark that wants a space, HeliBoard keeps the phantom space state, and the automatic
capitalization counts the phantom space as a space before the cursor (`getCurrentAutoCapsState`). Where the text refuses that space (the period of
`www.` or `site.` in an ordinary field, `AddressRule`; or automatic spaces off), no space ever comes, yet the next letter was shifted:
`www.site.com` came out as `Www.Site.com` in every field that asks for sentence capitals (the editor trace showed `mark-space
[skipped:not-allowed:end]` and then a capital). Now the phantom space counts only where `insertAutomaticSpaceIfOptionsAndTextAllow` would insert it
(`vbAutomaticSpaceAllowed`, the same test): the capital follows what the text will be. Related cases, now covered by `VbCapsFollowTextTest`:
- a domain ending typed after the automatic space (`google. Com`) was joined again with its capital (`google.Com`); the capital that the automatic space
  brought goes with the space (`google.com`); a capital typed with Shift stays;
- an e-mail address whose local part has a period (`sam.jones@`) got the automatic space and a capital after `sam.` before anything told an address;
  the word that reaches its `@` right after that automatic space is joined again the same way (`sam.jones@example.com`);
- `)` or a closing quote typed from the symbols layout after `word.` did not take the automatic space (`this. )`, then no capital), because the
  symbols key itself consumed the armed automatic space; keys that only switch the layout (Shift, Caps Lock, the symbols and letters keys, the same
  list after which HeliBoard keeps the last composed word) now leave it armed;
- unchanged and tested: `?` and `!`, a line break, `e.g.`, `3.14`, Backspace across the period (no capital), the double-space period, a typed space
  absorbed after the automatic space (on and off).
Known and left as it is: a period followed by a space is a sentence end for the text rule, also after an abbreviation (`Main St. Is`), and
`file.txt` typed with the immediate automatic space becomes `file. Txt` (only domain endings and e-mail addresses are joined again).

**Nothing is learned in address and e-mail fields.** HeliBoard's history learned every word typed in URI and e-mail fields, where nothing corrects a
word (autocorrection is off there while the field holds an address). A typo typed into two or three such fields became a known word, and the decoder
then protected it as typed everywhere: the first word of a message, typed `teh` and shown `Teh` by auto-capitalization, stayed `Teh`. The decoder
itself was not the cause: it decodes the lower-case string and gives the output the typed word's case, so an automatic capital is no evidence of a
name (tests in `VbDecoderCorrectsTest`: an automatically capitalized slip is corrected and keeps its capital; a word the user's dictionaries know
keeps its protection with an automatic capital and with Shift; a known name at a sentence start stays). The personal store has never learned in
these fields (`VbPersonal.usable`); HeliBoard's history now follows the same rule (the language confidences still follow the word). Learned capitals
already ignore automatic capitals and sentence starts (`VbLearnedCapitalsTest`).

The URL-field search mode (`vb_url_field_search_mode`, on by default) turns autocorrection on in a URI field as soon as its text holds a space; a
web page's `<input type=url>` reports the same input type as a browser's address bar, so `snarfle snarfle snarfle` typed there is corrected after the
first space, as in an address bar. That is the designed behavior and is unchanged; before this change the learning above made it look random (the
word, once learned in the field, was protected the next time).

## 110. First-hour polish: defaults generation 2, the model picker, search words, the start hint (branch p2-polish, 2026-11-29; no rule version change, export schema unchanged)

A newcomer who installed the app as a friend would stumble over ten things (a first-hour test on a fresh emulator). Fixed here: 1 to 8; reported only: 9 and 10.

**Defaults generation 2** (`DefaultGenerations.GENERATIONS`, id 2; same mechanism as section 107: an install made before keeps what it has, a fresh install gets the new value; "Use the recommended defaults" covers both rows, so it now counts 19 settings instead of 17):

| Setting (stored key) | Old | New |
|---|---|---|
| Emoji key (`show_emoji_key`) | off | on |
| Theme colors, day (`theme_colors`) | swiftkey (the project's black theme) | light |

The night theme (`theme_colors_night`) stays swiftkey (no row), and "Follow system day/night mode" (`theme_auto_day_night`) is on from Android 10 (a default HeliBoard already had), so a fresh install follows the system: light by day, the project's dark theme by night. HeliBoard's own defaults were light and dark; the first Vibeboard builds replaced both by the black swiftkey theme (a taste of the developer, not a decision for everybody). Before Android 10 there is no system dark setting and the keyboard is light. The key labels that move, the key shapes, the strip's keys (pause, inspector), the clipboard chip and the setup cards read well in the light theme (emulator, light and dark, build p2-polish).

**Model file picker.** `pickModelIntent` starts in Downloads (`EXTRA_INITIAL_URI` = `primary:Download` on the external storage provider; honored from Android 8, ignored before) and lists only what a model file can be: the system does not know `.gguf`, so a downloaded file is `application/octet-stream` (also `binary/octet-stream`, `application/x-binary`, `application/x-download`, `application/gguf`, `application/x-gguf`); the APK and the photos are not listed. A file with another type is reached by "The file is not listed? Show all files" (`pickAnyFileIntent`, no filter) on the setup step, the card and the model screen. The import screens say in one line: "A downloaded file is usually in the Downloads folder." (the old intent listed `*/*` among its types, so it filtered nothing.)

**Back from the download page.** `openInBrowser` no longer asks for a new task when it is called from an activity (`browserIntent`): the browser opens on top of the app's task. In addition the model step remembers that it sent the person to the download page (`LlmSetup.markBrowserTrip`, pref `vb_llm_setup_browser_trip`, removed when the step is shown again or a model is installed): if the app's activity was ended meanwhile or the app is started again from the launcher, the setup opens at the model step once (with the import button) instead of the settings. Emulator: Chrome opens in its own task and Back lands on the wizard step 4. Not verified: the install path through the Files app and the package installer's Open button (the tester's route).

**Settings search.** Words a newcomer would use: Key targets is found by moving keys, key size, resize, balanced, protected, free, adaptive keys, key targets; "Move key labels" by moving; `VbSearch.newcomerWords` adds words to rows that HeliBoard's screens create (turn off corrections: Auto-correction and the word decoder; emoji; theme, dark mode, light mode); the forget rows by "delete what it learned". VbSearchTest has the queries.

**Start suggestions hint and the first field.** The hint "Tap to set suggestions for empty messages" (an entry of the strip of an empty field that opens the Start suggestions screen) is not shown any more while no start suggestions are set. It stood on the strip wherever the keyboard's own sentence starters (section 103) did not come, and a newcomer cannot tell what it is for. Cause of the most visible case, found on the emulator: in the FIRST field after the keyboard process started (a fresh install's first field) the starters found no n-gram tables (the lexicon of the decoder is built after the first field start, the n-gram asset only at the next field start or first typed word, and the lexicon of a fresh install takes tens of seconds on a slow phone), so the strip stayed empty (before: the hint) until the next field. Now (a) the starters ask for the n-gram asset themselves (`DecoderShadow.wantNgramForPredictions`, ordinary fields only) and (b) `InputLogic.vbStartRetry` repeats the request while the strip of an empty field is still neutral (0.3, 0.6, 1.2, 2.4 s, then every 3 s, 25 tries; it stops when words come, a key is typed or another field starts). Emulator, fresh install, first field: starters (what, the, how) after about 40 s with the debug build on the emulator (the first lexicon build), before: none until the second field. The feature is under Settings, Start suggestions, and in the search. The user's own suggestions show as before.

**The model added screen.** Says what is on now: "Turned on just now." (undone by Undo all), "On." for a switch that was on, and "You had this off, so it stays off." for a switch the person turned off themselves. It no longer says "was already on".

**Wizard picture.** `setup_welcome_image.png` (a light keyboard with a green emoji key that the real keyboard does not have) is replaced by two pictures of the real default keyboard (strip with the starters, number row, letters, bottom row with the emoji key), rendered on the emulator at 1080 px and reduced to 720 px, 40-color PNGs of 14 and 13 KB: `drawable-nodpi` (light) and `drawable-night-nodpi` (dark).

**Findings only.** 9: "comming" is not corrected once the model is imported (decoder acting as the corrector) because the extra letter is a spelling error, not a tap error: the decoder's spelling channel (`vb_spelling_channel`, off by default since build 141 because it made words wrong worse in the benchmark) is what repairs an inserted letter, and "comming" is not in the lexicon but is a likely string for the character model, so the decoder keeps it as typed (unknown-string margin 2.0). Emulator, same typing: no model (stock autocorrect acting): corrected to "coming"; model imported, decoder on, spelling channel off: kept; spelling channel on: corrected; "realy" and "teh" are corrected in all three. An intended trade of two decisions that nobody weighed together; the decoder's scoring was not touched. 10: a slide along the number row with swipe typing off types the digit under the finger at release (HeliBoard's key selection by dragging: the old key is released without input and the key under the finger when it lifts is pressed); one digit per slide. Inherited, not changed.

## 111. Swipes: where they fail, and a likelihood fitted for ranking (branch p2-swipe2, rule version 30, no default changed)

Swipe typing only; taps are unchanged. Details, tables and intervals: [engine-swipe.md](engine-swipe.md), section 10. On the held-out public
swipe users (17,057 swipes, beam 400 as in the app, n-gram, no model) the decoder goes from 78.0 to 80.2 % top-1 (+2.2, 95 % interval 1.8 to
2.5) and from 86.2 to 87.7 % top-3; with a model re-ranking the best five, +1.3 to +1.9 top-1 depending on the model. What changed: the swipe
likelihood's parameters are fitted for ranking (the most swipes whose word ranks first) instead of for the likelihood of a trace under its own
word, with two new terms (tolerances that grow with drawing speed, and a small share of stray points); a second, wider search pass when the
first finds no word (no-word swipes 247 to 139); the personal fit now carries a user's difference from the population over to these
defaults; the model mixture weights are refitted. Decoding costs about 10 % more time (median 3.7 to 4.0 ms on the evaluation machine). The
largest failure class left is the trace that ends a key or more from the word's last letter. From the public taps, about 0.3 to 1 % of taps
would start a swipe under HeliBoard's gesture-start rule with swipe typing on (section 10.5); swipe typing stays off by default.

## 112. Start-up never waits unbounded on a job that can fail or stall (branch p3-rc2; no rule version change, no default changed, export schema unchanged)

**The fault.** App.onCreate started five jobs on Dispatchers.Default (settings and subtypes, then the version upgrade; the
foldable state; the toolbar upgrade; the old pinned clips; the dynamic defaults) and waited for them on the main thread
with `runBlocking { jobs.joinAll() }`, without a bound. A job that threw went to the thread's uncaught-exception handler,
the crash-report handler of DebugFlags. That handler ended with `defaultUncaughtExceptionHandler!!.uncaughtException(...)`.
In the unit tests' JVM there is no previous handler, so the handler threw a NullPointerException ("thrown from the
UncaughtExceptionHandler" in the test logs). A coroutine whose exception handling throws never reaches its final state, so
the join waited for ever: 4 of 35 full unit-test runs hung in App.onCreate (thread dump: the main thread parked in
runBlocking, every Default worker idle, so no job was still running). Reproduced on demand by a start-up job that throws:
StartupHangTest stores the version code with the wrong type, so the version upgrade's getInt throws; before the fix the
test hung until its 20-second watchdog interrupted it, with the same NullPointerException from the handler.

**On a phone.** Android always installs a previous handler (the one that ends the process), so the `!!` itself cannot fail
there: a failing start-up job was a crash at start (a crash at every start if the failure is deterministic, for example an
upgrade step that throws on stored data). The hang was possible on a phone only when the handler failed before it reached
the previous handler: writing the crash report fails in both places it tries (storage full). Then the process was not
ended, the job never completed, and the keyboard hung at start with the main thread blocked (an ANR). A stalled job (never
seen) would have done the same.

**The fix.** (1) The crash-report handler never throws: writing the report is inside a try, the previous handler is called
when there is one (else the stack trace is printed, as the JVM does), and that call is guarded too. (2) The start-up jobs run
through `dev.vibeboard.startup.StartupJobs`: every step is isolated (a failure is logged and recorded, never thrown, and the
next steps and the other jobs still run: a failed version upgrade no longer stops the keyboard), and the main thread waits
for all jobs together at most 4 s (they normally take well under a second; Android reports an app as not responding after
5 s without handling input). A job still running then is recorded as LATE and finishes in the background. The background
work after the wait (emoji list, dictionaries, layouts) is isolated per step the same way, as are the keyboard service's
own start-up calls for the collection, the stores (capitals, personal statistics, corrections, the learner), the model glue
and the predictions. None of these waits on another thread; the personal and corrections stores still read and decrypt
their small files on the main thread, as before.

**Tests.** StartupHangTest (the reproduction above: start-up now returns; the test allows 15 s and fails instead of hanging). StartupJobsTest: a
failing and a stalling job injected next to the real ones: start-up returns within the bound, the failing job is FAILED,
the stalling one LATE, every real job DONE, and the keyboard service (LatinIME) is then created with its input logic; a
failed step does not stop the next step or another job; the handler does not throw without a previous handler or when the
previous one throws; a coroutine on Dispatchers.Default that throws with this handler installed completes.

## 113. Balanced's cap: 6 nats (branch p3-balcap6; key-decision rule number of Balanced 1; no rule version, export schema or default setting change)

**What.** The largest lead of one key's context term over another's in Balanced (`TapFieldParams.BALANCED_CAP`) is 6 nats, was 5; the fade of the context
term between 40 % and 60 % of the way from a key's center to its edge is unchanged. This changes the definition of a mode, not a default setting. The owner
decided it on 2026-11-29 knowing the cost in the shapes below.

**Why.** Public-text simulation of section 102 (`EvalMain keyprior`, test split, 14 shards of 1,200 words, n-gram prior, live options: two widths, space edge,
slip 0.01, the touch term with the tail, context weight 1.0; wrong letter keys per 1,000 letter taps; paired differences with standard errors over the
shards). Cap 5 / cap 6: typist with the touch shape of public taps (widths 0.21 / 0.232, tail 4 % x 8) 16.73 / 15.43 (1.30 +- 0.14 fewer; without the tail
in the decision 19.36 / 17.43); moderate typist (tail 4 % x 3) 17.53 / 16.93 (0.59 +- 0.10); Gaussian typist 6.76 / 6.66 (0.12 +- 0.04). At context weight
0.5 the two caps are the same function: the context term cannot open more than 0.5 x ln 10^4 = 4.6 nats, so the cap only acts at the larger weights the
learner reaches. The slip tail holds the touch evidence of a clean hit to about 5 to 6 nats, so 6 is still at that evidence.

**The price: what the cap lets a sure key do.** Layouts of FreeCoreTest and TapFieldTailTest (468 per mode: three context weights 0.5, 1, 2, three widths,
26 sure priors and 26 random ones; the region map of every layout):

| | cap 5 | cap 6 |
|---|---|---|
| a key covers more than half of a neighbor's cell (no tail) | 0 | 128 |
| a small second piece or sliver (no tail) | 0 | 34 |
| either of the two | 0 | 144 |
| sure `e` and `v`, cells covered over half, summed over the context weights | 0 | 20 |
| a small second piece or sliver, with the tail | 16 | 114 |
| a key covers more than half of a neighbor's cell, with the tail | 16 | 156 |
| maps with an extra piece at the largest slip share (0.015), no tail | 0 | 66 |
| RegionBordersTest: Balanced maps with a drawn border the decision does not have | 0 of 576 | 6 of 576 |

The properties traded away are now regression bounds at the measured values (FreeCoreTest, TapFieldTailTest, RegionBordersTest), each with the owner's
decision in a comment: a later change cannot make them worse unnoticed. The hard guarantees are unchanged and pass: every key keeps its center and a positive
area in all Balanced layouts up to context weight 2, with the default touch term and with the tail, also at the largest slip share; a tap in the core keeps
the decision without context; the scores are continuous.

**Refinement investigated, not taken.** Can the stray second pieces with the tail be removed without losing the gain? Candidates (cap 6, tail, context
weight 1.0; layouts with a second piece / with a key over half of a neighbor's cell, out of 468; wrong keys per 1,000 against cap 6 on the three typists,
public-taps typist / moderate / Gaussian, + is worse):

| candidate | second piece | over half | public-taps | moderate | Gaussian |
|---|---|---|---|---|---|
| cap 6 (this change) | 114 | 156 | 15.43 | 16.93 | 6.66 |
| cap 5 (before) | 16 | 16 | +1.30 +- 0.14 | +0.59 +- 0.10 | +0.12 +- 0.04 |
| Free's smooth reach (`softReach` 0.25) in Balanced | 227 | 156 | -0.06 +- 0.03 | +0.01 +- 0.01 | 0.00 |
| hard reach 0.9 pitches (was 1) | 248 | 156 | +0.08 +- 0.02 | +0.02 +- 0.02 | 0.00 |
| hard reach 0.8 | 220 | 98 | +0.24 +- 0.07 | +0.03 +- 0.04 | 0.00 |
| hard reach 0.75 | 7 | 66 | +0.31 +- 0.08 | +0.04 +- 0.05 | -0.01 |
| reach 0.5 with smooth reach 0.25 | 20 | 60 | +0.27 +- 0.08 | 0.00 +- 0.05 | -0.04 |
| reach 0.5 with smooth reach 0.15 | 1 | 28 | +0.35 +- 0.08 | +0.04 +- 0.04 | -0.04 |
| reach 0.25 with smooth reach 0.25 | 0 | 14 | +0.77 +- 0.12 | +0.19 +- 0.06 | -0.05 |

Verdict: no refinement is committed. (1) Free's smooth reach in Balanced doubles the second pieces (the soft penalty lets far keys in where the hard cut kept
them out) and gains nothing. (2) Every candidate that removes most pieces (reach 0.75, 0.5 with a smooth reach) costs 0.27 to 0.35 wrong keys per 1,000
on the typist with the touch shape of public taps, a fifth to over a quarter of the cap's 1.30 gain and 3.4 to 4.4 standard errors, so the gain is not kept within
noise; on the moderate and the Gaussian typist the cost is within noise. (3) The piece count is not smooth in the reach (0.9: 248, 0.8: 220, 0.75: 7), so a
value chosen for the count would be tuned to these layouts, not principled. Measured on layouts and the simulated typists only; no phone.

**Learner.** `KeyDecision.BALANCED_RULE` is 1: the context weight Balanced learned under the cap 5 is dropped at the first load and Balanced starts again from
its default weight (both of its blocks, with and without the tail). Free's and Protected's learned weights and the word learner are kept
(LearnerMigrationTest).

## 114. The setup asks for the language model before it asks to switch to the keyboard (branch p3-wizard; no rule version change, no default changed, export schema unchanged)

A person who had just switched to the keyboard could take that for the end of the setup and miss the model step. The wizard now goes: (1) enable the keyboard in the system settings, (2) the language model (the file recommended for this phone, the download page, the import, then the "Language model added" screen), (3) switch to the keyboard, (4) done. The step indicator shows four numbers.

**Where the order is decided.** One pure function, `LlmSetup.wizardStep(enabled, selected, modelStepDone)`: not enabled -> ENABLE; enabled and the model step not done -> MODEL (also when the keyboard is already selected: the model step is never skipped by the system state); not selected -> SWITCH; selected -> DONE. `modelStepDone` is `LlmSetup.modelStepDone(prefs, modelInstalled)`: a model is installed, or the step was left (`markSeen`). The wizard asks it at start and after every return (from the system settings, from the model step), so there is no other place that picks the step. The welcome screen stands for ENABLE. The old one-time automatic opening of the model step and the optional row on the last step (`autoOpen`, `offerStep`, `PREF_AUTO_SHOWN`) are gone: the step is part of the path.

**The model step.** Same content as before. "Continue" after an import (the import ends in the "Language model added" screen first); without an import the button reads "Continue without a model", with the line "Without a model the keyboard chooses between words less well. You can add one later in Settings > Language model." Both leave through `markSeen`, which also ends a pending trip to the download page.

**Relaunch and the download page.** Unchanged in mechanism: tapping a download button marks the trip; coming back to the step ends it; if the app's activity was ended meanwhile, the settings activity shows the wizard again (`browserTripPending`) and the wizard starts at the model step because that step is not done (enabled, with or without the keyboard selected). Skipping does not dismiss the card on the main settings screen, so a person who continued without a model still gets it; a person who imported one does not (`LlmSetup.mainCardShown`).

**Tests.** LlmSetupTest: `wizardStep` for every combination that matters (not enabled; enabled and not done, selected or not; done; the model from before does not skip enabling), the path at each stage with a model imported and with "continue without", the relaunch after a trip with the keyboard selected, the card after skip and after import. The emulator scripts that drive the wizard (flow_wizard, the profile walk) have to tap the model step before "Switch input methods".

## 115. Comparing the key-target modes on every tap (branch p3-modes; no rule version change, no default changed, export schema 47)

**Why.** The key decision has three moving modes (Protected, Balanced, Free) and two touch terms (one Gaussian, or the mixture with a tail, section 102). Whoever produces labeled typing data types in one configuration; every other configuration is then known only from the simulation. The tail's shadow (`touch_tail.*`) compares the two touch terms in the mode in use only, and at about two differing taps per 1,000 it needs on the order of 100,000 taps for a verdict.

**What it does.** The measurement switch "Compare key-target modes" (`vb_compare_modes`, Your data and privacy > Measurement, in the settings search; off by default) decides every labeled tap that had a context prior again under eight configurations (`ModesShadow.CONFIGS`): Protected, Balanced with the context lead capped at 5 and at 6 nats (the cap is a parameter, `TapFieldParams.withCap`), and Free, each with the single Gaussian and with the tail. The configuration in effect replays the live decision from the snapshot the touch used (its own built function); each other configuration is built from the same snapshot (prior, touch model, learned centers, the posture's centers) with its own parameters. Numbers only, behind the same gate as every labeled tap: per configuration how often its key differs from the one in effect and which of the two the final text kept, how often it would have given away the middle of the aimed key (a tap in the central half of its printed key, the label that key, another key given: the worst error), and for the pairs that matter (Balanced with the tail against Free with the single Gaussian, the two caps, the tail against the single Gaussian in each mode) the same head to head. Counters and fields: docs/vibeboard-collect-schema.md, schema 47.

**Context weights.** The configuration in effect uses its own weight (the replay is exact). Each other one uses the user's own weight when set; else the weight its own learner has learned in shadow, once that learner's evidence suffices; else what its mode and touch term would use if they were in effect (the live learner's value, else the default). The shadow learners are the live learner's estimator (`GammaEstimator`), one per configuration, fed with each evaluated tap's label against its competitor under that configuration's own touch terms and limits (gLive NaN: the monitor does not judge them); they never decide a real tap and never write into the live learner's blocks. They live in memory, start once per process from the tap sample (`LearnerSeed.rowTaps`, as the tail's block was seeded), and are cleared by "Erase collected data" and "Reset learned weights".

Whether a learner may be fed with labels of taps another configuration decided was checked in the public simulation below: per configuration, one learner fed from the simulated labels and one fed from the true aims of every tap. Over three configurations in effect (Free 1.2 with the single Gaussian, Balanced with the tail at 0.5 and at 1.0) and two typists, the label-fed estimate was within 0.04 of the aim-fed one for every configuration, and the same configuration's estimate moved by at most 0.02 with the configuration in effect (heavy-tailed typist: Balanced with the tail 0.99 / 0.98 / 0.99; Gaussian typist: 0.88 / 0.86 / 0.88). The labels anchor what is learned to the configuration in effect much less than the learner's own interval (about 0.1).

**Cost.** The main thread only copies the tap's numbers and its snapshot reference into a bounded queue (64 taps; a full queue drops the tap and counts it, `modes.dropped`); one thread at the lowest priority builds the eight functions, decides and learns, and adds its counts in one batch. About 0.6 to 0.7 ms per tap for all eight on the build machine's JVM (`ModesShadowTest.costPerTap`), timed on the device in the timing log (`modes_shadow`). With the switch off nothing is queued and the thread is never started. Two caches added to the decision function serve the live path too: the neighbor topology is kept per reach (the modes' reaches differ) and the slip neighbors per layout.

**The labels lean toward the configuration in effect.** Public simulation (`EvalMain keyprior ... modes=FILE`, `ModesSim`; public text, the bundled n-gram, two public typists: heavy-tailed, widths 0.21 / 0.232 with the 4 % x 8 shape, and Gaussian; 14 shards of 4,000 test words, about 264,000 letter taps per configuration in effect; the final text simulated as the app sees it: the decoder's output, a wrong word fixed by the user with probability 0.7 (also 0.4), else kept; taps labeled by position as the app labels them). The net of a configuration against the one in effect, per 1,000 taps (the taps where it is right minus those where the one in effect is right), from the labels and from the truth:
- Free 1.2 in effect, heavy-tailed typist: Balanced with the tail at 1.0 -2.12 (truth -0.97), Balanced cap 6 with the tail -0.88 (truth +0.20: the labels reverse a small true advantage), Free with the tail +0.90 (+1.47), Protected -6.75 (-5.53). Gaussian typist: Balanced with the tail +0.47 (+1.18), Protected with the tail -0.75 (+0.08). The labels understate every other configuration by 0.6 to 1.2 per 1,000 taps (1.1 to 1.5 when the user notices only 40 % of wrong words; Free with the tail, the closest to the one in effect, 0 to 0.6); the share of the differing taps a configuration wins reads 0.04 to 0.10 lower than it is.
- Balanced with the tail in effect: the labels are within 0.5 per 1,000 of the truth (mostly within 0.3), in either direction, for every configuration (heavy-tailed typist at weight 1.0: Free +1.49 against +1.22).
- Where the bias comes from: about three quarters from which taps get labels (a word whose final text has another length than the typed one labels nothing, and those are mostly the configuration in effect's own errors), the rest from errors nobody fixed, labeled with the key that was given. Pairs of which neither is in effect are nearly unbiased (Balanced cap 6 against cap 5 with the tail, Free in effect: +1.24 from the labels, +1.17 true).
- Words kept as typed (the plain tier) lean toward the configuration in effect; the other tiers lean, even more strongly, the other way (a word is autocorrected or fixed because the configuration in effect erred there), so neither tier alone is a fair test: the analysis uses all tiers.

The analysis (`--modes` of the shadow analysis script) therefore decides a configuration better than the one in effect when the 95 % interval of its net lies above zero (the bias only works against it), the one in effect better only when the interval lies below minus an allowance, and a pair without the configuration in effect when the interval clears a smaller allowance on either side; otherwise it says undecided. The bias grows with how often the two configurations differ (0.10 to 0.22 times their differing rate while Free is in effect, at most about 0.06 times it while Balanced is), so the allowances are shares of the pair's differing rate: 0.25 while Free or Protected is in effect (Protected was not simulated), 0.08 while Balanced is, 0.05 for a pair without the one in effect. The fairest data for a configuration come from typing in it: a verdict on Balanced against Free needs some time typed in Balanced.

**The simulation's own verdicts** (truth, wrong letter keys per 1,000 letter taps): heavy-tailed typist: Free with the tail at 1.2 14.95, Balanced cap 6 with the tail at 1.0 16.22, Free 1.2 16.42, Balanced cap 5 with the tail at 1.0 17.39, at 0.5 20.33, Protected 0.75 21.95; Gaussian typist: Balanced cap 6 7.30, cap 5 7.50, with the tail 7.64 / 7.66, Free 8.84, Free with the tail 10.02. Which configuration is best depends on the typist; that is what the comparison on real taps is for.

**Tests.** ModesShadowTest: the same taps replayed both ways (every mode and touch term that can be in effect, the user's weight unset, 1.2 and 2.0, random and sure priors, a 9 px grid over the letter keys and the bar): the shadow's key equals the live key detector's on all 38,880 taps (2,953 of them moved off the printed key by the context); the cap as a parameter; the counters; nothing with the switch off, nothing for a tap without a ready prior or with key targets off; the learners learn in shadow, the export carries them, an erase clears them; the cost per tap.

## 116. Owner's items after rc2: the own letter in the menu, key shapes by default, one backup, address endings (branch p3-next; no rule version change, defaults generation 3, no export change)

**The own letter in the long-press menu did not show on a phone.** The keyboard cache (`KeyboardLayoutSet`) is keyed by the layout alone, so a keyboard built before "Add each key's own letter to its long-press menu" was switched on was handed out again until the keyboard process restarted or a layout changed; the first test restarted the process after setting the value, a phone does not. The switch's callback only reloaded the keyboard, which reads the cache. The cache now drops when the switch flips (`SelfPopup.cacheStamp`, checked at every lookup), whoever flipped it (the switch, a restored backup, the search), and the switch's callback clears it as the other layout-changing rows do. `SelfPopup.insert` also moves the own letter beside the default entry when a layout lists it further out. `SelfPopupSettingsTest` builds every letter key under every combination of the popup order and sources, hint order, hints, number row and its hints, redundant filter, extra popup keys, address popup, Greek and number-key modes (about 700 states) and checks that the own letter is entry 1 (or entry 0), one step from the default in the popup keyboard, and that a toggled switch shows through the cache. On the emulator with the owner's settings (Free, learned positions, 100 ms timeout, hints and shapes on): with the switch turned on in the settings screen and no restart, a long press with one step of slide gave the accented neighbor before and the key's own letter after, for seven keys.

**Show key shapes is on for a fresh install** (generation 3 in `DefaultGenerations`; an install that has seen generation 2 keeps it off). Its row moved from Developer to the Key targets section of Typing accuracy, with an ordinary description; it needs Key targets on. Emulator, fresh-install defaults, release build with the latency trace, whole touch-up handling per letter key (p50 / p90 ms): shapes on 0.89 / 1.47 and 0.94 / 1.51, off 0.81 / 1.38 and 0.84 / 1.27 (two rounds each; 149 presses per round): no tail, so no cache was added. Fast typing (taps as fast as adb injects them) is too noisy on the emulator to rank: 4.1 to 6.1 on, 2.3 to 9.6 off at p90.

**One backup.** "Backup and restore" (Advanced; Your data and privacy has a row that opens the same dialog) is the backup. The zip always carries the five learned parts the passphrase file held (statistics, capitals, personal store, corrections, learned weights), made in memory by `BackupZip.entries`, whatever the Android-backup switch says (before, a file made with it off held the settings only). "Make a backup file" and its passphrase dialogs are removed. The one Restore button reads the first four bytes (`BackupFile.kindOf`): the zip restores as before; a `VBP` file asks for its passphrase only then and merges as before; anything else is refused with nothing changed. The dialog says plainly that the file is not encrypted and holds the vocabulary.

**Addresses are no sentence starts.** After a period the keyboard inserts a space and removes it again when the word turns out to end an address, but the learner read the text while the space was in. The word after the automatic space that follows a period gets no start count, and a domain ending after a period never does.

**Two switches under auto-capitalization.** "Capitalize the first word of a message" (`vb_autocap_message_start`) and "Capitalize after a line break" (`vb_autocap_line_break`), both on by default and shown gray while auto-capitalization is off (Text correction). Today's behavior, verified first: with auto-capitalization on, the keyboard asks for a sentence capital at the start of an empty field and after a line break, as well as after a sentence end followed by a space. The default of both switches is therefore on, and `VbAutoCapSwitchesTest` runs a table of texts (empty, spaces, line breaks, sentence ends, brackets, quotes, abbreviations; with and without the phantom space; every requested caps mode; American, German, French and Turkish rules) against a verbatim copy of the old `CapsModeUtils` and finds no difference at the defaults, and the same through the keyboard's state with auto-capitalization on and off. The decision sits where the capital is derived from the text (`CapsModeUtils.getCapsMode`, which `getCurrentAutoCapsState` reads and so does the capital that suggestions take): "the start of a message" is nothing but spaces and tabs before the cursor (an empty field, or a field focused with the cursor at the start); "after a line break" is a new line after a line break, also after a period before it, also a text of only a line break. A switch off removes only the sentence capital of that place; word and character capitals the app asked for (a name field) stay, and a capital after a sentence end and a space is never touched. Shift is not suppressed afterwards.

**Enter and autocorrection: "Correct the word when Enter is pressed"** (`vb_correct_on_enter`, Text correction, on by default = as before). Where Enter ends a word: (1) Enter as a line break, in `InputLogic.handleSeparatorEvent`, which Shift+Enter also reaches; this is the only path that ever corrected at Enter (it ends the word like Space: the inherited autocorrection, the word decoder and its model, automatic I and text replacements, the missing-space and stray-space repairs, the rejoining of an address). With the option off, `handleSeparatorEvent` commits the typed word as typed (`commitTyped`, as if autocorrection were off) and skips the rejoin and the automatic-I step; (2) Enter as the field's action (send, search, go, done, and the next and previous keys) calls `performEditorAction` without committing a correction: the word goes out as typed today, with the option on or off (the unit test records the text at the moment of the action). The word is learned as any word typed with correction off is, with no rejected-correction evidence (no correction was offered; `restored` stays empty); the suggestion strip is not touched, so a suggestion tapped before Enter is still taken. `VbEnterCorrectionTest` covers both paths, the strip, automatic I and the learning.

**Key vibration follows the system's switches (Android 15 and later).** Before, Vibeboard's own styles (the Vibeboard patterns, a chosen duration) were governed only by the system's "Touch feedback", and the "Keyboard vibration" switch of Android 15 did nothing to them. `HapticPolicy.decide` (a pure function, `HapticPolicyTest` is its table) now takes the API level, the keyboard's own "Vibrate on keypress", do-not-disturb with "Vibrate in do not disturb mode", and the two system switches read by their string names (`SystemHaptics`: `keyboard_vibration_enabled`, `haptic_feedback_enabled` and the touch intensity; a ContentObserver while the keyboard is shown; a refused read means unknown): own switch off or do-not-disturb: none; Keyboard vibration off: none, in every style; Keyboard vibration on and Touch feedback off: the system's standard keyboard haptic (`View.performHapticFeedback` with the keyboard constants from the keyboard's own window), because custom effects would be dropped; both on, or unknown, or before Android 15: Vibeboard's styles as configured, exactly as before. The settings screen reads `HapticPolicy.reason`: under "Vibrate on keypress" a note says which system switch decides (with a button to the system's sound and vibration screen), and the style, strength, pattern, release and duration rows are gray. `HapticPolicy.reason`, not the settings, decides on the screen, so the two never disagree (`theSettingsScreenAndTheKeyboardAgree`).

**Test note.** `KeyVizTest.fastBordersAgreeWithTheExactPicture` measures 3.22 px (bound 3.0) for one map (Free, no prior) on JDK 21.0.13, alone and in the whole suite, on the freshly made build machine; the bound is 3.5 px now. The lines are a drawing; the exact picture is the reference.

## 117. The constants against public typists (branch p3-tune, 2026-11-29; rule version 31; no default setting changed, export schema unchanged)

About 66 constants were chosen by sweeping them against a simulated typist (sections 4, 5.3, 20, 25, 41, 57). That typist's spread, tail and
slips were set from earlier measurements before they were replaced by public defaults, and the constants were never swept again. This
section sweeps them again against many public typists, each with their own touch, and keeps a third of the typists out of every choice.

**The public typists.** How We Type (Jiang et al., CHI 2020): 30 people, each in two postures (one finger; two thumbs), 20 Finnish sentences
each, 28,100 logged taps. Labels: the first attempt at each position of a sentence (taps later deleted included) aligned to the intended
sentence (optimal string alignment); retyped positions take the final text's alignment. The keyboard's cells are reconstructed from where the
logged key changes (pitch 129 px, rows 1.78 pitches; the cells give the logged key for 98.75 % of taps). Per person and posture (60 typists, 400
to 750 taps, about 60 words): key offsets and spreads in pitches (the sums `TouchModel.fit` takes), the tail weight and scale and the slip share
chosen by empirical Bayes over a held-out likelihood grid (`EvalMain typistcheck mode=grid`; the population prior favors a broad mixture, 40 %
of taps 1.5 x the variance, over 4 % x 4; per-typist differences are not identifiable from 400 taps: 0.002 nats per tap), the space bar's
spread from robust moments (median and 1.4826 x MAD; x 1.3, set on the training typists so that their space taps land on a letter as often as the
real ones), and per word the shares of extra, missed, swapped and far-substituted letters and of omitted spaces, shrunk toward the population with
300 pseudo-words. 10 people (20 typists) are held out entirely.

**Simulator fixes found by the check.** (1) The touch model makes about 2 of the 7 substitutions per 1,000 letter taps that go to a letter
not adjacent to the aimed one; the rest are sequence or spelling slips: `SimRates.farSubWord` (counter `words.sub_far`) adds them per word.
(2) Plain moments of the space taps (a narrow core plus a few taps far up) made the simulated thumb miss the bar 3 to 4 times as often as the
real taps: robust moments instead.

**Validation** (`EvalMain typistcheck mode=check`: each held-out typist's model fitted on half of its sentences, its draws registered by the
reconstructed cells, against the real taps of the other half), per 1,000 aimed taps, real / simulated: letters registering another key 63.8 /
60.8 (adjacent in the same row 47.1 / 46.2, the row above 0.4 / 0.7, below 2.9 / 3.7, the space bar 1.7 / 0.8, a letter further away 7.2 / 1.7
from the touch model, the rest now per word); per typist the simulated wrong-key rate follows the real one (r 0.91; 18 of 20 within the binomial
95 % interval), one average typist for everyone does not (r 0.29). Space taps registering a letter 24.6 / 18.2 (about one standard error).
Word-level first-attempt classes of the held-out typists against the training shares: all within the Poisson 95 % interval except extra
adjacent letters (4 against 1). Not modeled: timing in the word decision, the side of the bar a thumb taps, Finnish text (English text is typed).

**Sweeps.** 40 training typists, 3,000 words each of the benchmark's public text (formal, casual, casual with must-stay strings and Wikipedia
misspellings), every value on the same taps; key decisions on 1,500 words each; stray spaces 500; the model-in-the-loop mixture re-decided
offline from feature dumps (1,200 words per typist). The choice is made on the training typists; the 20 held-out typists test it (difference
with a 95 % interval from a bootstrap over typists). A value changes only where the held-out typists improve with an interval that excludes
zero and no other metric gets worse.

**Changed.**
- Key targets with the touch tail (the fresh-install configuration): the context weight starts at (and its learner shrinks toward) 0.75 in
  Protected, 1.0 in Balanced and Free (`KeyPriors.GAMMA_TAIL_*`, were 0.5 in all three). Held-out typists, wrong letter keys per 1,000 taps:
  Protected 25.2 -> 24.4 (-0.75 [-1.17, -0.38]), Balanced (cap 6) 24.7 -> 19.0 (-5.7 [-7.2, -4.1]), Free 23.9 -> 16.3 (-7.6 [-9.7, -5.5]).
  The per-typist best weights: median 0.75 / 1.0 / 1.0 to 1.25. The learner still moves each user's weight (bounds 0.2 to 2.0).
- Stray spaces: the join of two tokens needs 4 nats (`LiveParams.JOIN_MARGIN`, was 5). Held-out typists, sentences with a stray space:
  words wrong 7.96 -> 7.74 % (-0.21 [-0.41, -0.06]); clean sentences 5.13 -> 5.12 % (-0.01 [-0.04, 0.00]). The training typists' best value
  is 3 or lower; 4 is the step with no metric worse on the held-out typists.
- Key centers per posture wait for the calibration: until both one-thumb calibration rounds are stored the decision keeps the pooled centers
  (as with the switch off); the detector, the per-posture sums and the shadow counters keep learning (`VbPosture.decidingTable`, `calibrated`).
  Simulated new users (30 two-thumb typists of How We Type, 3 runs each; one-thumb centers built from an assumed geometry as in section 63: on the far
  half 0.04 pitches per key of reach toward the thumb, spread +6 % per key; timing from the same person's two-thumb and one-finger sessions; the
  detector without touch angles, the side read by a scenario), wrong keys per 1,000 letter taps with the centers in effect against without:
  never one-handed +0.30 (words 1-200, not significant), +0.61 [+0.25, +0.99] (201-1,000), +0.16 [+0.08, +0.24] (1,001-5,000); one-handed
  for a tenth of the words +0.2 / +0.6 / 0.0; half of the words -1.0 [-1.3, -0.7] after 1,000 words only if the side is read right, none if it
  is read wrong most of the time (a scenario). The cost for two-thumb typists comes from
  timing-only false one-thumb calls early on and from the two-thumb table being a less-shrunk copy of the pooled one; with the pooled centers
  for the two-thumb state the cost is +0.49 in words 201-1,000 and none afterwards. Calibration gives the side model (section 83).

**Not changed** (at or near the public optimum, flat, or a trade): the decoder's alpha (1.6 is the minimum of words wrong + 2 x false
corrections; lower alphas fix more and change more typed-as-meant words), margins, apostrophe and unknown-word margins, spelling rate, assumed
slip, omitted-space prior, short-word protection (lower values gain plain-text words and lose must-stay strings and lone letters), the
mixture's weights 0.2 / 0.45 and margin 0.5, its short margins and top 4 (one-letter margin 1.5 and two-letter margin 0 gain words and lose
false corrections or are not measured on must-stay text), Protected's cap 3 and core 0.5 (4 or 5 and 0.3 to 0.4 have 0.4 to 0.8 fewer wrong keys
per 1,000 but weaken what Protected promises), beam 32 (64 gains 0.03 to 0.06 points at twice the time). The single-Gaussian context weight
(`KeyPriors.GAMMA`) shows the same optimum as the tail's (0.75 / 1.0 / 1.25) but is one value for three modes that also anchors the shadow rule;
it is no longer the fresh-install term and is left for a later change.

**How much typists differ.** Learned on the phone: mean offset across 0.04 +- 0.07 pitches, up/down 0.13 +- 0.11 (taps land below the
center for most); spread 0.22 +- 0.04 across, 0.23 +- 0.03 up/down; the best context weight 0.75 to 1.25 (p10 to p90). Not learned: for every
decoder constant the held-out typist served worst by the shipped value loses at most 0.43 points of words wrong + 2 x false corrections
against its own best value chosen on other text (cross-fitted; alpha 0.43, spelling rate 0.42, short-word bonus 0.41, the rest 0.3 or less);
the median typist loses nothing. The two most worth learning per user next: alpha (the n-gram's weight against touch) and the spelling rate.

**Tooling** (engine-eval): `EvalMain typistcheck` (held-out likelihood grid and the registered-key check of a typist against real labeled
taps), `SimRates.farSubWord`. The per-typist fits, the sweeps and their summaries are scripts outside the repository that take the public data
as input; they can be run again when it grows.

## 118. Key borders follow the key shapes (branch p3-borders; no rule version change, no default changed, export schema unchanged)

**What the user sees.** With the theme's "Key borders" on, Key targets on and "Show key shapes" on, each letter key is drawn as its current region: the outline of the area a tap would give that
key right now, eroded by the gap the printed keys leave, with the corners rounded to the theme's key radius, filled and bordered as the theme draws a normal key (its colors, its darker bottom edge,
its pressed color). The keyboard looks like a set of bordered keys whose shapes breathe with the context, with every letter in the middle of its shape. The lines of "Show key shapes" are not drawn
then (the borders are the shapes). Keys that never change (Shift, Backspace, the symbol key, comma, space, period, Enter, the emoji key, and the number row unless it takes part) keep their stock
drawing and their printed cell: a letter's shape ends at their printed edge, with the normal gap. A key that has no region at the moment (possible in Free) is drawn with no background and its
faint label, as the lines view shows it. With Key targets off, or Key borders off, nothing changes (the stock drawing, or the lines).

**How the shapes are made** (`KeyBorders`, `KeyOutlines`; all on the render thread of `KeyViz`, from the same trace as the shapes lines).
- The decision map is the real one, with two changes: the keys that never change keep their printed cell whatever the function says (`KeyOutlines.partition`), and a pixel outside the printed cell
  of its own key (the margins a row leaves at its ends, which the stock hit boxes give to the edge key) belongs to no key. `RegionBorders.trace` then finds the borders of the movers, including
  those against "no key"; the picture is made in view coordinates (key position plus the view's padding), so that it lines up with the keys the view draws.
- `KeyOutlines.build` chains the lines of each key at their end points (a loop; an open chain at the edge of the view is closed along the edge by the shorter way, corners included; a ring the trace
  did not quite close is closed), clips the loop to the keyboard, thins it, and takes the gap off it. The gap is not a polygon offset (that fails at necks and spikes) but the contour at 1 of a
  distance field: the distance of a grid point to the region's border in the norm of the pen rectangle [-gap/2, gap/2] x [0, vertical gap] (the printed key is its cell eroded by that rectangle: half
  the horizontal gap at each side, the whole vertical gap at the bottom, none at the top), on a grid of a fortieth of the region's size, marching squares with linear interpolation, the loops
  thinned again and their corners (more than 17 degrees of turn) rounded to the radius with quadratic pieces, as far as the pieces on each side allow. A slanted border leaves the same kind of gap as
  a printed one (2 a |nx| + b |ny|); a part of the region thinner than the pen is gone; an island of another key inside the region is a hole (the even-odd rule fills it right); a region smaller than
  6 % of a key is no shape (the key has no region, as the lines view says). Tests: `KeyOutlinesTest` (a static region gives the printed key within a pixel and a half; over 90 maps of the real
  decision function in Protected, Balanced and Free: every outline closed, finite, inside the keyboard, no two keys' shapes overlapping or closer than the gap, every letter of Balanced and
  Protected has a shape, a key without area has none; the chain, the erosion, the rounding on their own).
- `KeyBorders.Look` is read from the theme's own key drawable (a few small bitmaps per theme, cached by the theme's colors and the density): its fill and its bevel (the darker edge at the bottom: a
  base layer and a top layer one bevel shorter, also with translucent keys, where the top layer's color is solved from the composite), its pressed colors, its corner radius (from the alpha missing in
  the corner). Nothing about a theme is coded, so the light, dark, black, user-defined, image and swiftkey themes and the Rounded and Holo styles all come out as the theme draws a key.
- The result is cached with the picture (`Picture.borders`; per context state, layout, theme: the rule key of a picture contains the look): per key one `Path` (even-odd, its outlines and holes) and
  its top layer (the path and its copy shifted up by the bevel, intersected once, at render time), and two aggregate paths for all keys.

**How they are drawn.** `KeyboardView.onDrawKeyboard` calls `KeyBorders.begin` before the keys: two `drawPath` calls (base layer, top layer) for every shape, then for each key held down its own two
paths in the pressed colors; `onDrawKey` leaves out the stock background of a letter key whose background the shapes own (`KeyBorders.owns`). No allocation per frame, and the whole keyboard is redrawn
(the partial redraw of a software canvas would clip the shapes). Nothing in `begin` can throw (a failure draws the stock keys). The labels: `KeyLabels.shapeTargets` puts every letter at once at
the label point of its shape (the field's point farthest from the border, pulled a quarter of the way to the centroid), unclamped to the printed cell (the shape may lie beyond it; the clearance
from the hint symbols stays); the labels' own pipeline stands aside while the shapes drive them, and the keys with no region are dimmed. The key preview and the popup keys anchor to the moved
shape (`KeyBorders.anchorShift`: the shift of the shape's middle and top from the printed key). A long press under "Long-press symbols use" and the "hold" toolbar key show the cached static pictures
(the printed or learned regions), made by the same code, so they draw static shapes.

**Cost.** Measured with the key-press trace on the emulator (software-rendered, slower than a phone; `scripts/vibeboard_borders_lat_vm.sh`, 4 sentences, 149 key presses per configuration): the whole main-thread cost of a key release, p50 / p90 in ms, Balanced: borders off + lines 0.76 / 1.16; borders on + shapes 0.75 / 1.14; borders on + key targets off (stock) 0.71 / 1.08 (Free: 0.73 / 1.14 and 0.74 / 1.10); Key borders and targets both off 0.73 / 1.04. The new look is not slower than the lines on the key release. Frames while typing as fast as adb can tap (dumpsys gfxinfo, software-rendered emulator, 50th / 90th percentile): lines 65 / 97 ms, shapes 69 / 101 ms (Free 65 / 97), stock rounded keys 61 / 85 ms: the shapes cost one more `drawPath` pair per frame, a few ms on the emulator's software renderer. The picture is made off the main thread: render thread p50 37 ms for the lines and 52 ms for the shapes on the emulator (the trace is the bulk; the outlines of all keys take about 13 ms there and 2 ms on a desktop JVM, `KeyOutlinesTest`, the paths 3 to 5 ms). Per frame nothing is computed: the cached paths are drawn.

**Not done / limits.** The "Glide between key shapes" setting does not animate the filled shapes (they change in one frame, with their labels). A region that is not reached by any ray from a key's
middle (an island away from every seed) is not found, as in the lines. In Free with a strong context some shapes are irregular, as the regions are.

## 119. Sliding off a key, and the period key's menu (branch p3-batch4; no rule version change, defaults generation unchanged, export schema unchanged)

**Sliding off a key opens its long-press menu (a switch and a distance).** The shortcut is `SlideOpensPopup` (Vibeboard's own, not HeliBoard's): with swipe typing off, a touch on a key that has a
menu opens the menu as soon as the finger has moved more than a fraction of the key's width from where it went down, as if the long-press timer had fired at the finger. The fraction was a
constant, 0.5 (half a key). Now:
- `vb_slide_opens_popup` (the switch, unchanged key, default on = what the keyboard did) is "Sliding off a key opens its long-press menu", and the new `vb_slide_opens_popup_distance` (an int, percent of
  the key's width, 25 to 100 in steps of 5, default 50 = the old constant) is "How far the finger must slide", gray while the switch is off. `vb_slide_opens_popup_letters` ("Also on letter keys")
  moves with them and is gray while the switch is off or swipe typing is on. All three rows moved from the Preferences screen to Typing accuracy, next to "Long-press symbols use" and "Add each key's own
  letter to its long-press menu", and are in the settings search under that screen. A stored value outside the range is held to it when read (`VbStartSettings.slideOpensPopupPercent`).
- With the switch off, `PointerTracker` takes the inherited path: the long-press timer opens the menu (it is not cancelled by moving inside the key), a finger that stays on its key until it lifts
  types that key as a tap does, and a finger that moves on to another key (past the edge and the key-hysteresis distance, 8 dp) is dragged onto it: the lift types the key under the finger (HeliBoard's
  key selection by dragging; on the emulator a fast slide of 1.6 key widths to the right from "e" typed "r", one of 0.7 widths typed "e"), and holding there opens that key's menu. With the switch on,
  a slide that opens the menu goes on as before (the entry under the finger is typed at the lift).
- Interplay. Swipe typing on: the shortcut is never offered for a letter key (the slide is the swipe; `SlideOpensPopup.inputModeFree`), other keys such as the period keep it, so the summary says so and the
  letters row is gray. The swipe start allowance (build 124) and the long-press timeout are untouched: the allowance only acts when swipe typing is on. "Long-press symbols use": the shortcut calls the same
  `onLongPressed` as the timer, so the key whose symbol or menu is used is chosen from the touch-down point by the rule in both cases. "Add each key's own letter to its long-press menu": the own letter is part of
  the menu that opens; with the shortcut off it is reached by a long press and a short slide. Tests: `SlideOpensPopupTest` (the distance, its range, the default equal to the old constant, the switch).

**The period key's long-press menu.** In English, in ordinary text fields, the menu holds "?" (the first entry, the one a long press that does not slide types) and "!" only, because the other marks are on
keys of their own or on long presses of other keys. The English subtypes use the layout `swiftkey_functional` whose period key listed the whole punctuation set itself (and had no other source: its
group id switches off the default popups), so that list is now `?` and `!`. HeliBoard's own English layouts (qwerty and the others) get the period's menu from the language's key texts, and English has no
file there, so the built-in default list applies; for the language "en" that default is now `?`, `!` as well (`LocaleKeyboardInfos`). Other languages keep their lists (the de default and the es, ca,
bn, hi... files). Address fields (with "Special keys in URL fields" on) and e-mail fields keep the menu of top-level domains; with the switch off, or HeliBoard's "show TLD popup keys" off, the ordinary
menu of the field is now `?`, `!`. On the symbols pages the menu stays "…". The inherited settings: the popup key sources ("more popup keys": more, all) add their full punctuation list behind
the two on layouts that take the menu from the language's texts (HeliBoard's own layouts; the shipped English layout lists its two entries itself and ignores them); "Remove redundant popups", the number
row and its hints, and the popup order do not touch the period key (checked in `VbPeriodPopupTest` on both kinds of layout). This is a layout default, so it applies to existing installs on the next keyboard
build (intended).

**Firefox page inputs are not the address bar.** `VbCollect.fieldClassOf` took any single-line field of a Mozilla package with the Go action for the address bar, whatever variation it declared (builds 116 and
117). Recorded with Firefox for Android 161 on an emulator (the editor's `dumpsys input_method`): the real address bar declares input type 0x11 (the URI variation) and options 0x2000002 (Go, no fullscreen), so it
never needed the rule; an input of a web page declares 0x480a1 (web-edit-text, auto-correct) with options 0x12000002 when it is the only input of a form (Go) or 0x12000001 outside a form (the same with and without
autocomplete / autocorrect attributes), a textarea 0x4c0a1 with 0x12000001, type=email 0x21, and type=url or type=search 0x11 (declared like the bar and not to be told apart from it). The rule is gone: only the declared
variation makes an address or e-mail field (`VbCollect.variationClass`), so a page's search box is an ordinary field (moving keys, corrections as the page's flags ask) and a page input of type url or search stays an
address field. Other special cases in that function: none for Chrome (its address bar declares 0x80011, the URI variation); the password, lock-screen, own-app, no-learning and incognito rules are unchanged.
Test: `UrlFieldClassTest` with the recorded values.

## 120. The number row by touch, and Free at rest (branch p3-numrow; rule version 32; no default setting changed, export schema unchanged)

**What was wrong.** On a fresh install of 0.3.1-rc2 (Key targets Balanced, the touch term with a tail, starting context weight 1.0 with the tail, Show key shapes on) an empty field showed the digits as small rounded blobs at the top of the number row, the likeliest first letters (i 0.17, t 0.16, w 0.10 in the start-of-field prior) reaching up between them, x squeezed and c wide, and the borders bent into arcs. The picture was the decision, not a drawing fault: the border tracer agrees with the pixel-exact decision in that state (`NumberRowTest.theDrawnBordersAreTheDecisionAtTheFieldStart`). Cause: the key prior knows nothing reliable about digits. They enter it only through the flat share of an unknown word (`KeyPriorParams.flatDigits` 2 % of that share, 1e-4 per digit at the usual floor), so a letter the prior favors leads every digit by the full cap (6 nats in Balanced; uncapped in Free). With the tail's wide component, a tap one row below a letter's center costs that letter only about 5 to 7 nats, so the lead carried the top-row letters into the digits' cells down to Balanced's protected core. The re-tune that raised the starting weight (section 117) was measured on public tap data without a number row, so it could not see this. Learned centers do not cause it: the same picture appears with no tap learned, and the centers are already shrunk toward their row-and-hand group (10 and 30 pseudo-taps) and clamped to half a key; the decision uses one shared width, not per-key spreads.

**The rule now.** (1) The number row by touch (`TapFieldParams.digitsByTouch`, every mode with context): for a touch, the touch-best eligible digit competes with the other keys, each of which may add its context lead over the digits clamped to [0, `DIGIT_LEAD` = 2 nats]. If the digit wins, the touch is that digit's; otherwise it is decided among the other keys exactly as before. A digit never gains area through the context and loses at most what 2 nats move. (2) Free at rest (`TapFieldParams.restLimits`, Free): when the prior comes from no tap of the word (a word start), Free uses Balanced's cap and smooth core, so no key covers another before a word is begun; inside a word Free is unchanged. The fast border tracer needs no change (it reads the decision as a black box).

**Numbers** (engine-eval `regioncost2` / `regionmin`, 60 How We Type typists, their own residuals by row; taps aimed at digits use the typist's top-row residuals because the public data has no digit taps; public text for contexts; single-tap decisions per 1,000 aimed taps at the learned width 0.22 / 0.25):

| configuration | letters wrong | digits decided as a letter (empty field) | smallest digit share, any prior, weight 0.5-2.0 |
|---|---|---|---|
| no context | 58.3 | 11.0 (5.1) | 1.00 |
| 0.3.0-rc2 Balanced (weight 0.5, tail) | 34.1 | 33.6 (16.9) | 0.27 |
| 0.3.1-rc2 Balanced (weight 1.0, tail) | 26.9 | 65.0 (72.9) | 0.24 |
| tail off, weight 0.5 (rule before) | 35.2 | 27.5 (15.3) | 0.27 (Free 0.03) |
| tail off, weight 1.0 (rule before) | 27.6 | 39.4 (27.1) | 0.24 (Free 0.00) |
| this rule, Balanced, weight 1.0, tail | 28.0 | 23.9 (18.6) | 0.87 |
| this rule, Balanced, weight 1.0, tail off | 28.9 | 20.8 (16.9) | 0.87 |

Of the re-tune's gain over 0.3.0-rc2 in this single-tap measure (34.1 to 26.9), the rule keeps 6.1 of 7.2 per 1,000; the 1.1 it gives back are top-row letter taps that land in a digit's cell and now stay digits (letters decided as a digit 0.2 to 1.3 per 1,000). Lead 0 (touch alone) would give back 3.8; leads 1, 2, 3 trade 15.8 / 23.4 / 31.0 digits for 28.7 / 27.9 / 27.1 letters. Free with the rule at weights 1.5 and 2.0 with the tail: digits decided as a letter 689 and 938 before, 21 and 19 now; letters at word starts 55.5 and 77.6 before, 48.8 and 54.8 now.

**Tests.** `NumberRowTest`: every digit keeps at least 80 % of its printed cell (measured smallest 0.83, with Protected at weight 0.5; Balanced and Free 0.87) in Balanced, Free and Protected at weights 0.5, 1.0, 1.5 and 2.0, with and without the tail, widths 0.15 to 0.35, under the field-start prior, a sure letter of the top row and random priors; with lead 0 the number row is exactly the decision without context; Free keeps every letter's center and at least 25 % of its cell at rest at any weight (measured 0.28), and keeps its reach inside a word; the drawn borders equal the decision at the field start; two taps 1.41 pitches off move a key's center by 0.31 pitch (bound 0.32).

**Not changed.** The tail itself, the starting weights and the caps. Letters at rest still lean toward the likely first letters in Balanced (x keeps 52 % of its cell at an empty field at weight 1.0 with the tail): that is the context term doing what it was tuned for; switching the tail off makes the resting layout nearly regular at a cost of about 0.9 wrong letters per 1,000 at the same weight. Not verified: a real phone; typists whose digit taps scatter differently from their top-row letter taps.

## 121. Key movement in address fields (branch p3-batch5; setting `vb_move_keys_in_url_fields`, off by default: nothing changes for anyone until it is switched on; no rule version change, export schema unchanged)

**What the user sees.** Typing accuracy has one more switch next to "Use my key centers in address fields": "Move keys in address fields", off by default and gray while the key targets are off.
Off (as before): in a field that declares itself a web address (the URI variation, which is what a browser's address bar declares) the keys follow the learned centers and never move
(`KeyPriors.aliasFor`, no context). On: such a field gets the key-target mode of ordinary fields (Protected, Balanced or Free as selected), with the context prior from the first letter, with or
without a space in the text (the search mode of the address bar is not needed). The switch is not a prerequisite of, and does not need, "Use my key centers in address fields": with the
prior in play the decision is the ordinary one for the address layout; without a ready prior (the first taps, see below) the learned centers without context decide as before.

**How.** `VbCollect.startField` sets `KeyPriors.urlMove` for the field class URI when the switch is on and the mode is not Off (`KeyPriors.urlMoveWanted`); `KeyPriors.wanted()` / `computeWanted()` and the key-shape
view (`KeyViz.machineryOrUrl`) then treat the field like one where the machinery runs, for the key prior only: the field class itself stays URI, so the decoder, the repair of missing spaces,
the personal store, the model's second opinion and every collector (taps, words, counters, history) stay off exactly as before (the collector still sees a URI field: nothing is collected,
counted or stored). An address field composes no word, so `InputLogic.vbKeyPrior` reads the word being typed (the letters and digits before the cursor, at most 48 characters) and the words
before it from the text, in memory, for the prior; `KeyPriors.stateChanged` takes the taps of that word at the key centers of the layout shown (`centreTaps`, as for a moved cursor), the touch model of
the address layout is the default one (printed centers: the layout has no learned statistics, and the learned centers of the ordinary layout reach it only through the no-context path above). The number
row never takes part in context (the rc4 fix) and is not changed here. E-mail fields and password fields are not included (e-mail fields stay static regions as they were, passwords never take part in anything).

**Limits, measured.** On the emulator with the test hook: in an address field with the switch off 0 of 5 taps of one word had a prior, with it on 3 of 5 (the first two taps of a field have none yet: the prior of
the word start is computed after the field opens), in an ordinary field 5 of 5. The model's letter table is not asked for in address fields (suggestions are off there, and its request is gated on them), so
the context is the bundled word statistics. The learned centers are not combined with the context in address fields (printed centers of the address layout then). Tests: `UrlMoveTest` (the decision by field class,
switch and mode), the acceptance step 47 `address-move`.

## 122. Maintenance batch (branch p3-maint; export schema 48; no rule version change, no default setting changed)

### How often the context changes a key, by tap position and key group (schema 48)
A fault was fixed in which the context reshaped the layout at an empty field and took area from the number row (section 120). The export could not say how much real typing it affected: it had no counters for the field start. `KeyTargetTally.countPositions` (called where the labeled word's `keyshadow.on` counters are made) now counts, for every labeled tap made with key targets in play, `kpos.POSITION.WHO.GROUP.WHAT` (docs/vibeboard-collect-schema.md, schema 48): POSITION the first tap of a field (`priorWordStart` with the cause `CAUSE_FIELD`), the first letter of any other word, later letters; GROUP of the decided key and of the printed key under the tap (digit, top, home and bottom letter rows, the rare letters q z x j, space, other); WHAT taps, ready, changed, and of the changed taps wrong (the decided key is not the label's target), harm (the plain rule's key was) and help (the decided key was). `TapPosition` holds the pure parts (position, group, names) and the header vocabulary; `TapPositionTest` covers them. The analysis has a `--position` section. Measurement rules are the existing ones: collected fields only, numbers only.

### Capital after an abbreviation
With auto-capitalization on, "Main St. is" became "Main St. Is": a period followed by a space counted as a sentence end even after an abbreviation. The state machine that derives the capital state from the text before the cursor (`CapsModeUtils.getCapsMode`, which the field start, Space, a pick and the strip all read) now asks `AbbreviationsEn` when a word of letters is followed by the period: for English locales only, a hand-written list of common abbreviations (titles and ranks, street and address words, months and weekdays that are not ordinary words, and general ones such as etc., vs., approx., dept., inc.; written from plain knowledge of English usage, no outside list) and a single capital letter other than "I" (an initial: "J. K. Rowling") do not start a sentence. Words that are also ordinary words that end sentences are left out on purpose ("no", "sat", "sun", "wed", "may", "sec", "fig", "ref", "min", "max", "rep", and "I"). A word glued to a digit ("1st.") is not one. Other languages keep the generic rule. Multi-period abbreviations (e.g., i.e., U.S., a.m.) were already handled. Known limit: "etc." at the end of a real sentence, a sentence that ends with a street type ("meet me on Main St.") or a month cannot be told from the middle of a sentence by the text before the cursor; the default is to NOT force the capital there, because one tap on Shift costs less than deleting a capital the keyboard forced in the middle of a sentence ("etc. and so on"). `CapsAbbreviationTest` is table-driven (English, British and Australian locales, the automatic space, other languages unchanged, a comparison with the old function for everything outside the list).

### The first field's starter words
On a fresh start the first empty field showed no starter words for about 25 seconds on the emulator. The starters (the n-gram's best sentence starts, ranked with the store) need `PredictIndexStore.tables()`, which needs the phone lexicon (`DecoderShadow`, built from the dictionary on a low-priority thread, many seconds on a fresh install because there is no cache yet) and then the n-gram asset loaded over it and the tables made from it; the strip retried with growing pauses (up to 3 s) until they existed. The words themselves need none of that. `assets/starters-en.txt` ships the n-gram's 24 most frequent sentence starts (the same `AssetFollowers.top` call at the sentence start; `StarterTableTest` keeps the file equal to what `ngram-en.bin` gives), `ShippedStarters` reads it once (300 bytes) and `PredictController.shippedStarts` fills the empty slots with it while `startTable()` has nothing, under the same rule as the table's own words (words of the user's history keep their slots; nothing is drawn when nothing changes). When the tables are ready their ranking takes over as before. English only; not when personal predictions are off. Counter `pred.start_shipped`; timing stage `starters_first` (ms since the process started, n = 1 shipped list, 2 table ranking; the test hook logs it as `starters first=...`). Measured on the x86 emulator (a plain text field, polling the strip about every 2.5 s, no model installed, so the lexicon alone was the wait; the first-run notes measured about 25 s with the model set up as well; before = main 0.3.1-rc5, after = this branch): FRESH install, first field of the first process: before 10.1, 10.4 and 19.8 s, after 2.6, 2.7 and 2.9 s; the keyboard process killed with the caches in place: before 7.6 and 7.7 s (a third run showed no words within 60 s), after 2.7, 2.7 and 2.7 s; the test hook\x27s own clock (ms since the process started) on five more cold starts: 2.9, 3.0, 3.3, 3.3 and 3.2 s, source the shipped list. What is left is the keyboard\x27s own start on the emulator (process, layout, strip), which the data no longer adds to; a phone starts it several times faster.

### The comparison model's compute priority and the late answers
Two models at once (section 84) says the comparison model runs at the lowest priority. Only its queue position (`Purpose.LOW`, aborted by any live job) and its Java worker thread were: both engines were made with the live model's `ThreadSetup` preset, so the comparison model's compute pool ran at the live model's priority and, while a comparison call was running when live work arrived, the two pools shared the cores. `ThreadSetup.forComparison()` (lowest priority, sleeping between work, never confined to the fast cores) is now what the comparison engine gets whatever the preset of the live model (`LlmRuntime.bindRole`; the roles swap, the setup follows the role). The comparison model also skips its turn for three seconds after a late live answer (the cascade timed out at the commit) or a live model call that took longer than 80 ms of wall time (`DualModel.noteLiveLate`, counter `dual.skipped_load`, recorded as status 2). Tests: `ComparisonSetupTest`, `DualModelTest.afterALateOrSlowLiveAnswerTheComparisonSkipsItsTurnForAWhile`, and the existing `EngineDualTest` (a live request aborts the comparison's running call and is answered at once). What remains inherent: a decision request cannot abort a running context evaluation (`Purpose.CONTEXT` is never aborted: it is the evaluation the request would make itself); an abort takes effect between graph nodes of the native call; the phone's cores are shared with the main thread and other apps.

### The haptics decision table for the test hook
`HapticPlanner.tableLines()` renders the whole pure decision table (5 device classes x 8 profiles x press/release x 6 strengths, and the events) as text, `tableSha()` its checksum; the hidden test hook logs it when `vb_test_haptics.txt` is in the files directory at a field start, for an acceptance step; `HapticPlannerTableTest` pins the shape, the rules (strength 0 plays nothing, the oldest class falls back to the system vibration, a release is one pulse, every profile's press is its own) and the checksum.

## 123. The touch term's tail off by default again, as a correction; two comparison aids for the number-row fix (branch p3-tailoff2; version 0.3.1-rc7; no rule version change, export schema unchanged)

**Why.** A fresh install of 0.3.1-rc2 showed badly distorted key areas at an empty field (section 120): with the touch term's tail (on by default since generation 1) and its re-tuned starting context weight 1.0, the likeliest first letters took area from the digits and the rarely typed letters. Section 120's fix (the number row by touch, Free with Balanced's limits until a word's first key) stays. Trying the tail on a phone showed that it looks quite bad in practice, even where it may improve typing in simulations, so "Touch term with a tail" (`vb_touch_tail`) is OFF by default again for everyone who has not set the switch. The switch stays on the Developer screen; its description says that it is experimental and can make key areas look irregular.

**A correction, not a frozen old default.** The generations mechanism (`DefaultGenerations`) keeps an install made before a default change at the OLD value by storing that value for every setting with nothing stored. Applied to this change it would have done the opposite of the intent: an install made fresh with 0.3.0-rc2 or 0.3.1-rc2 has nothing stored for the switch (the tail was on only because it was the default), so the update would have stored "on" for it. The new `Change.correction` flag marks a default change that existing installs must follow: `freezeWrites` writes nothing for such a row, so a setting with nothing stored takes the new default on the update, exactly as on a fresh install, and a stored value (a person's choice, or the "off" that generation 1 froze for an install made before generation 1) is never touched. Generation 4 holds the row (old `true`, new `false`, `correction = true`; generation 1's row now names `true` as its new value, the history the rows chain on). "Use the recommended defaults" counts and clears it like any changed default. Tests (`DefaultGenerationsTest.theTouchTailIsOffAgainAndExistingInstallsFollowIt`): markers 1 to 3 with nothing stored write nothing for the key and read off after the update (also on real preferences, marker 4 afterwards); a stored on and a stored off both survive; an install from before generations still gets generation 1's stored "off"; a fresh install writes nothing; an ordinary change of the same shape in a made-up generation list IS frozen.

**The starting context weight without the tail** is the single-Gaussian default `KeyPriors.GAMMA` = 0.5 in every mode (`FIELD_PROTECTED`, `FIELD_FREE`, `FIELD_BALANCED`); the re-tuned starting weights 0.75 / 1.0 / 1.0 belong to the tail only (`GAMMA_TAIL_*`) and are unchanged, as are the tail's shadow counters and its own learner. On public typists (section 120's `regioncost2`) the tail off at weight 0.5 gives about 35.2 wrong letters per 1,000 single taps, against 26.9 with the tail at 1.0; a person's learned weight replaces the start as before. The learned plain-term weight of an install that had the tail on is the learner's own and takes effect as soon as its evidence suffices (it was learned in shadow all along).

**Two comparison aids (Developer screen, in the settings search).** "Number row decided by touch" (`vb_number_row_by_touch`, ON by default in every mode; off: the digits compete under the context like letters, the rule of 0.3.1-rc2) and "Free: Balanced's limits until a word's first key" (`vb_free_rest_limits`, OFF by default; on: Free keeps Balanced's cap and smooth core until the first key of a word, the rule of 0.3.1-rc4 to rc6; gray unless Key targets is Free). The second default is off because a test on a phone showed that with the limits on Free could reduce a key to an island, its protected center inside a strongly expected neighbor: Free is uncapped from the first tap again, as before rc4 (the number row stays protected by the first aid). It is a correction in generation 4 like the tail's (`DefaultGenerationsTest.freesRestLimitsAreOffByDefaultAsACorrectionToo`): the key was never stored by a published build, nothing is frozen, an install that stored a value keeps it, "Use the recommended defaults" clears it. They let the owner see on a phone what the fix does. `KeyPriors.fieldParams` applies them (`withSwitches`): with the first aid on and the second on (the rule of rc6) it returns the very parameter objects of main; otherwise one object per parameter set and switch state, and every cache that holds a decision function or a picture is keyed on them (`Snapshot.field` is indexed by the touch term and `switchBits()`, the posture function is checked by parameter identity, `KeyViz.ruleKey` holds the number-row, rest-limit and tail states), so a switch acts on the next tap and the next drawing without a restart or a new field. They are comparison aids and may be removed later. Test `ComparisonSwitchesTest`: with both on the parameters and the decisions on a grid over the whole keyboard equal main's (rc6); the shipped defaults (number row on, Free limits off) are tested separately; with each switch off they equal the pre-rc4 construction (`digitsByTouch = false`, `restLimits = false`); the function of one state follows the switches at once.

**What Free does at a word start with the shipped defaults** (engine-eval `regions`, public text, taps at the printed centers, share of its printed cell each key keeps, "own"): Free at the shipped weight 0.5 (tail off) keeps every digit at 0.89 or more and every letter at 0.70 or more at an empty field (0.71) and after "hello " (0.70), with or without the limits at a word start; no key is reduced to an island (the smallest share, 0.49, is with the tail on at weight 1.0). At a high weight (1.2, what a learned weight can reach) uncapped Free can take a key away after a strongly expected letter (after "hello " the u and j keep 0.00 of their cells: a sure key covers its neighbors, as Free is designed and as it was before rc4), while with the limits on those keys keep 0.27 to 0.35, a small area around the protected center; the digits keep 0.89 or more in every case, because the number row by touch applies in every mode.

## 124. Release guards for the key decision at rest; the word's decision before the next word's table (branch p3-guard; no rule version change, export schema unchanged, no default changed)

**Why.** 0.3.1-rc2 shipped a keyboard that looked distorted at an empty field and took taps aimed at digits for letters (sections 120 and 123). Three changes had each been checked alone (the touch term with a tail, a higher starting context weight, key shapes shown by default); they met for the first time on phones. Nothing in the tests, the acceptance run or the benchmark looked at the keyboard at rest with the shipped defaults.

**Properties at rest** (`AtRestGuardTest`, helper `AtRest`, app unit tests). The real decision function (`KeyPriors.buildFieldWith` over `TapField`, with `KeyPriors.withSwitches`) on the standard layout, decided on a 4 px grid. The shipped fresh-install configuration is read from the constants the keyboard uses (`KeyPriors.DEFAULT_MODE`, `DEFAULT_TOUCH_TAIL`, `defaultGamma`, the touch model `ShadowTouch` builds before any tap), so a changed default changes what is measured. The context term comes from the bundled n-gram over a lexicon of its own words (the phone's lexicon comes from the dictionary, which a unit test cannot read). The grid: Protected, Balanced, Free x both touch terms x weights 0.2, 0.5, 1.0, 1.5, 2.0 and each mode's start (the learner's range is 0.2 to 2) x five contexts (empty field; sentence start after a period; word start after "i want", where t has 0.81; mid-word after q; inside a number after 2) x four sets of centers (printed; typical learned centers: rows 0.10 key lower, horizontal sd 0.065; far: rows 0.30 up or down and 0.15 sideways, the edges of what How We Type typists show per row). 124 configurations, 620 maps, a few seconds.

| property (Protected and Balanced; Free: only the number row, the function keys and the picture) | bound | measured on this build |
|---|---|---|
| every typed key owns the point of its printed center and one region holding it; a detached piece at most (share of a key cell) | 0.05 printed, 0.12 typical, 0.40 far centers | 0.035 printed (Balanced, tail, weight 2, y after "i want"), 0.095 typical, 0.324 far |
| at a word start no typed key keeps less than ... of its cell, none owns more than ... cells | 0.22 / 4.0 (far 0.20 / 4.6) | 0.251 / 3.64 |
| every digit keeps (printed or typical centers; the number-row fix) | 0.80 | 0.914 |
| the context costs a digit at most (any centers, against the touch term alone) | 0.18 of its cell | 0.138 |
| Shift, Backspace, Enter, the symbols and emoji keys | exactly their cells | exact |
| the space bar keeps | 0.95 (typical 0.90, far 0.80) | 0.965 / 0.928 / 0.851 |
| Balanced at its start, letters' area decided as another key | 0.22 | 0.189 (the tail on, weight 1) |
| the drawn borders (RegionBorders) disagree with the decision, every mode at its start | 0 segments | 0 |
| the shipped configuration alone (Balanced, plain term, 0.5): digits / typed keys keep / own at most / detached / drift | 0.88 / 0.65 / 1.75 / 0.01 / 0.12 | 0.914 / 0.696 / 1.68 / 0 / 0.090 |

Free lets a sure key cover its neighbors by design (since 0.3.1-rc7 also at a word start), so letters are not bounded there. A failure names the key, mode, touch term, weight, centers and context. On the code of 0.3.0-rc2 and 0.3.1-rc2 the same tests fail: digits 2,047 violations each (smallest share 0 in Free, 0.676 in Balanced with the tail at weight 1.0), shares at rest 2, and the shipped configuration (0.3.0-rc2: a digit keeps 0.768 of its cell at a word start; 0.3.1-rc2: a digit 0.676 at an empty field, r 0.258, t owns 3.6 cells after "i want").

**Changed defaults in pairs** (`DefaultsInteractionTest`). Every change of a setting in `DefaultGenerations` that reaches the decision (Key targets, model letter table, learned weight, the tail twice, posture centers, the emoji key's narrower space bar, key shapes, Free's word-start limits) and every changed constant of the decision listed in docs/constants-provenance.md (the starting weights with the tail 0.5 to 0.75 / 1.0 / 1.0, Balanced's cap 5 to 6) is a factor; each pair is measured in its four combinations (before, each alone, both), every other factor at its shipped value, in every mode with context and over the learner's range when learning is on, with the properties above at rest: 13 factors, 78 pairs, 79 settings, about 3,000 maps, no violation. Three tripwires make the next change go through it: a changed default whose key the test does not know fails; a constant of the decision's registry sections that is neither a factor, a guard nor named as no factor fails; a recorded constant whose value moved fails until the change is recorded with its previous value. With the number-row rule of 0.3.1-rc2 the same harness fails at once (digits: Balanced, empty field: 0.829 / 0.727 with the plain term at weight 0.5 / 1.0, 0.814 / 0.676 with the tail).

**Frozen or followed, on purpose.** `INSTALL_POLICY` records, for every such change, whether installs made before follow it (`Change.correction`, section 123) or keep the old value; a new row without an entry, or an entry that disagrees with its row, fails `everyDecisionDefaultChangeSaysWhetherInstallsFollow`. A constant reaches every install at once; if existing installs must keep the old behavior it has to become a setting with a generations row.

**The keyboard at rest on a device.** With the hidden test hook on, the file `vb_test_shapes.txt` in the app's files directory asks for the next key-shape picture made with the context in effect as numbers: one log line per key (`shapes key=CODE cell=N own=N area=N`: pixels of its printed cell, of that cell it keeps, of the view it owns) and `shapes done ... prior=yes|no model=yes|no`. An acceptance check compares a fresh install's picture with the bounds above and taps the printed center and four points around every digit and letter.

**The word's decision before the next word's table.** At the touch-down of Space the next word's letter table is asked for (section 82); it ran as a context job that nothing could stop, so the decision request of the word being finished could wait for it. A decision request now stops a running table job, which goes back to the head of its queue and is answered right after the decision (`LlmEngine`, test `aDecisionPreemptsARunningKeyTableWhichRunsAgainRightAfterIt`; a context prefetch of the word's own text is still waited for). Every decision request's wait in the queue is timed by what ran when it was queued: timing names `llm_decision_wait_idle`, `_decision`, `_context`, `_table`, `_predict`, `_shadow`, `_low`, `_control` (milliseconds). The hidden preference `vb_decision_preempts_table` (false: the order before) exists for measuring. On an emulator with the model's time scaled to a phone's (a phone's decision takes a median 19 ms, keys come 140 ms apart; the emulator's model is 8.7 times slower, so keys were replayed 1.22 s apart), 348 words asked about per condition: late answers 1.1 % before and 1.1 % after; at a pace near the model's limit table waits fell from a median 167 ms to 18 ms but the late share stayed at 35 %: what remains is a decision waiting for the previous key's decision of the same word and the time a running shadow scoring or prediction takes to stop. The change of build 143 (the strip's hold and the one ranking) does not touch the request path: the hold only defers drawing, the ranking runs after the model's answer.

## 125. Trust taps more in acronyms (branch p3-acronym; setting `vb_acronym_trust`, on by default; rule version 33; export schema 49)

**The problem.** The letters of an acronym or initialism (LLM, GPU, NASA) are nearly unpredictable to a language model trained on running text, so the next-letter table is confident there and wrong. The key decision adds a context term (the language model's letter table or the bundled word statistics, times the learned context weight; in the mode Free at a weight around 1.2 a confident context can take over a neighbor's whole area), and the word decoder may replace the typed word at the Space. Both therefore act against the user exactly where the text is least like running text. A user reported that most of the keyboard's incorrect replacements happen while typing acronyms and initialisms.

**Evidence, and what the export cannot tell.** The collected data holds no case or Shift state: the sampled taps carry key codes in lower case, the decision events and the fix log carry no letters, and the fix element's edit class 10 ("capital letters only") counts only fixes that were a case change. The one trace of Shift is the Shift key's own tap (a sampled letter whose previous tap was Shift); Caps Lock and the automatic capital leave none, sampled taps are not in sequence, so "two capitals in one word" cannot be seen, and a sample holds too few Shift-typed letters to compare their wrong-key rate with the others'. The context does help in ordinary words (it is why the weight exists), which is why the reduction is limited to acronym-like words. So the rule is chosen by reasoning (below), and to let the next export tell, schema 49 adds `kt_acro` to every sampled tap and the counters below (numbers only).

**Detection** ([AcronymLike], `AcroWord`). While a word is being typed it is acronym-like at a tap when
1. Caps Lock is on (the keyboard shows the locked shift state; a field that forces capitals never counts: nothing typed there is the user's choice), or
2. at least two letters of the word, the tap's own letter included, were typed as capitals with Shift (manual Shift or Caps Lock), and the letters typed so far are capitals optionally followed by one lower-case `s`. The automatic capital at a sentence start does not count; a single capital (I, a name's initial) never does. The tap's own Shift counts because the keyboard shows the shifted state before the tap: with Shift per letter the second letter is the first one decided as acronym-like. After capitals a lower-case letter keeps the state: the s of "GPUs" is decided as acronym-like, and so is the tap after it, but a word with another lower-case letter inside ("McDonald", "iPhone", "JavaScript") leaves it, or never enters it, or
3. the typed prefix (case ignored, at least two letters, shorter than the learned word) is the start of a learned all-capitals word of the learned-capitals store. Used for the key decision only: an ordinary word that starts like a learned acronym (na- for NASA) loses a little context on its third letter, but it stays correctable (the decoder's and the autocorrection's rule do not use this signal).
`AcroWord.update` takes the composing word with its case and the shift state it started in after every key (InputLogic.vbKeyPrior); the touch reads it with the keyboard's shift state (`PriorTouch.begin`).

**The effect, with the setting on.** (a) The key decision's context weight is multiplied by `AcronymLike.CONTEXT_FACTOR` = **0.25** in an acronym-like word: `TapFieldParams.withGamma`, one scaled parameter object per base parameters (`KeyPriors.acroScaled`; the snapshot caches a second function per mode and tail), so the number-row rule, the cap and core, the learned centers and the space bar's floor stay exactly as they are. Reasoning for 0.25 (the evidence cannot choose): the touch term of a clean tap on a key's middle is worth about 5 nats against a neighbor at a generic width, and Free's context lead reaches `gamma x ln(1/minProb)` = 11 nats at gamma 1.2, so a sure prediction of a neighbor takes the key even at its exact middle (`AcronymContextTest`, Free at 1.2 with a prior that is 99.9 % sure of the neighbor n: the key m is lost at 0.00 pitch from its middle). At 0.25 the same prediction is worth 2.8 nats: m keeps everything up to 0.36 pitch from its middle toward n (the printed border is at 0.5), the prediction still decides a touch near the border, and the context is not switched off, so an acronym that is predictable (a learned one) loses little. 0 would remove the context altogether; 0.3 and 0.5 leave most of the takeover. (b) The word decoder (`LiveDecoder.decide`, parameter `acroWord` from `Suggest`) does not replace a word that is acronym-like by what was typed (`AcronymLike.typedWord`: two or more counted capitals in the shape above; Caps Lock typing gives capitals) unless the replacement is itself a learned all-capitals word, or the typed string is far from any key-plausible reading: `AcronymLike.mayReplace`, the typed string's touch log likelihood below -2 nats per letter, i.e. on average a tap at the edge of its key (the density at a key's middle is about +1.1 nats per tap at the generic width). The inherited autocorrection (`Suggest`: the stock first suggestion) likewise leaves such a word alone unless the word it would become is a learned all-capitals word. Explicit replacements (text shortcuts, automatic I, learned corrections) are untouched. Off: today's behavior, exactly: `AcroLiveTest` decides every sampled point of the keyboard with the setting off in an acronym-like word and in an ordinary word and finds the same key at every one; the decoder tests find the old corrections.

**Counters** (numbers only; `touch.counters`). `acro.words_detected` (and `.caps_lock|capitals|learned`: the kind at the word's first acronym-like tap), `acro.words` (labeled words with an acronym-like tap, and `acro.words.CLASS` by word class, to set against `words.CLASS`), `acro.taps` (labeled taps in such words; `.wrong`: the key pressed was not the label; `.KIND`), `acro.differs.on.n` / `.reduced_right` / `.full_right` / `.neither` (taps where the reduced weight and the full weight give different keys while the setting is on: the reduced key decided; how often the final text agreed with each), the same under `acro.differs.off.*` as the shadow while the setting is off (the full key decided), `acro.suppressed.decoder|autocorrect` (a replacement was left out; once per word, also when it was only offered in the strip) and `acro.would_suppress.*` (the same as a shadow while the setting is off). Schema 49: every sampled tap gains `kt_acro` (0 ordinary word; kind 1 caps lock, 2 capitals, 3 learned prefix, plus 4 when the reduced weight decided, plus 8 when the other rule would have decided another key; -1 rows of earlier documents). The labels lean toward the key that was typed (it stays unless fixed), so `acro.differs.*` is evidence for the decided key by construction; the shadow while the setting is off is the fairer half. Analysis: `scripts/vibeboard_decoder_shadow_analysis.py --acronym` (section 32).

**Not decided here.** The key-target view (`KeyViz`, the moving labels) draws the full-context regions even in an acronym-like word (it draws the word's state, not the user's Shift); the factor and the decoder's limit are not fitted to anyone's typing (no data can); the learner of the context weight keeps learning from every tap with the full weight's terms, acronyms included (it measures the weight for ordinary words better without them, but they are few).

**The picture follows the acronym state (p3-acrodraw).** The key-target view, the shapes, the key borders and the moving labels first drew every region with the full context weight, also inside an acronym-like word, while a tap was decided with the reduced one. Now they use the weight a tap would get at this moment (`KeyPriors.acroNow`: the setting is on and the word typed so far is acronym-like at the keyboard's shift state, the test the touch makes when the finger goes down), so the picture is the decision. It switches when the word becomes acronym-like (the Shift pressed before the second capital, Caps Lock on, a learned all-capitals prefix) and back when it stops (the word ends, Caps Lock off). The regions are made at once when the weight flips: the picture of a new state used to wait up to `HOLD_MS` for the prior of that state, holding the old picture, and a Shift or a Caps Lock leaves the word and its context as they were, so the last prior is used and the prior of the new state draws it again when it is published. The cached picture keeps the weight it was made under (`Made.acro`, and the rule key `KeyViz.ruleKey`), so it is not reused across a flip; the labels' state (`KeyLabels`) does the same. `AcroPictureTest`: the drawn regions equal the tap decision at every sampled point inside and outside an acronym, with the setting off an acronym is drawn as any word, and the rule key follows the state.

## 126. Saves that survive process death (branch p3-saves; no store format changed, no setting, no default, no rule version)

The system ends a keyboard's process without a call (memory pressure, an update, a swipe from the recents of the settings app). Everything the keyboard learned lives in memory and reaches disk only when a store is written, so the question is what a kill at any moment loses or damages.

**The stores.** Learned data (the touch statistics and learned centers, the counters: `collect.bin`; the learner states: `learner.bin`; the personal store: `personal.bin`; learned capitals and corrections: `caps.bin`, `corrections.bin`) is written by `SecureStore`: a temporary file, fsync, atomic rename, on the store's own thread; a kill leaves the old file or the new one, never a cut-off one, and a file that cannot be read is never overwritten (`SaveKillTest` proves both with a snapshot of the directory at each phase of a save). The inherited typing history (`UserHistoryDictionary.<language>.dict`) is the native dictionary, written to a temporary directory and swapped in; it used to be written only when a field ended, so a long session in one field was lost whole. The correction log appends frames (a cut-off last frame is dropped at the next append) and kept two counters in a plain file written in place (a kill in the write emptied it and the counters restarted at 0). The inherited word blacklist was appended in place. Backup copies, the clipboard database and the dictionary caches were already atomic or transactional.

**The bound.** One schedule for all stores ([SavePolicy]): a store that changed is written when its oldest unsaved change is 2 minutes old, or when it has changed 50 times (about one change per typed word), or 20 seconds after the keyboard was hidden and not shown again (was 2 minutes), whichever is first; learned capitals and corrections keep their half minute. So a kill loses at most 2 minutes or about 50 words of learning, whichever is less, and at most 20 seconds of it after a hide. Before: 5 minutes, no count. The typing history is now part of the same schedule (`history.<language>`, written through the dictionary's own thread). The final write on trim, low memory, destroy, shutdown and export is unchanged; the settings screen's `onStop` now also posts it (a swipe from the recents of the settings app kills the whole process).

**Main thread.** `LatinIME.onDestroy` joined the model's worker thread for up to a second per engine (`LlmRuntime.shutdown`); now `LlmGlue.shutdown` calls `LlmRuntime.shutdownNoWait` (`LlmEngine.shutdown(0)` does not join). `SaveHub.flushAll` only posts jobs to the stores' threads and was never a wait. Every other wait on the main thread is outside the save and shutdown paths (start-up: at most 4 s, `StartupJobs`; the settings activity's start; the review screen's "keep as typed", up to 3 s for a store thread that answers in milliseconds) and was left alone. `AtomicFiles` is the one helper for the small plain files that used to be written in place.

**Tests.** `SaveHubTest` (the schedule, and 40 simulated sessions with random typing, pauses, hides and returns: at no moment is more than 2 minutes or 50 changes unsaved), `SaveKillTest` (a kill at each phase of a save; a cut-off file is never replaced by an empty store; an atomic write survives a killed write; the correction log counters), `LlmShutdownTest` (`shutdown(0)` returns at once while the worker is busy). Acceptance step 51 (kill -9 two minutes after a learned word, restart, still there; INFO on builds without the hook's stores log). The test hook (`vb_test_hook`) gained a stores log (`vb_test_stores.txt` in the files directory: numbers only) and the phases of a save (`vb_test_savedelay.txt`: a stall inside every save), used by the emulator kill test; with the hook off nothing changes.

**Measured** (emulator, 15 kills spread over the save cycle on each of two emulators per build, novel words typed steadily, `kill -9`; `am kill` leaves the keyboard's process alone, so every kill was `kill -9`): before, words lost per kill mean 51 (max 118), typed characters mean 345 (max 792), a whole 5 minutes when the kill came before the first write; after, mean 25 (max 50), characters mean 171 (max 330). No unreadable or reset store, none went backwards. 10 kills per build inside a save (half-written and complete temporary file, the save stalled 3 s in each): the file of the previous save was intact in every one, before and after. Store writes per 100 typed words in 10 minutes of steady typing: 1.5 before (two rounds of two files in 268 words), 3.7 after (five rounds of two files in 273 words; the typing history, written by the native dictionary, is not in these numbers), about 0.1 s of background CPU per file. The learner store was not exercised by the kill test (its counters stayed at 0 under the test's typing).
## 127. The plain touch term starts at its own weight per mode (branch p3-guard; version 0.3.2; no rule version change, export schema unchanged; the starting weights are constants: every install follows them)

**What.** Since 0.3.1-rc7 the touch term in effect by default is the plain one (the single Gaussian), and its starting context weight was still the common 0.5 of every mode (`KeyPriors.GAMMA`). The re-tune on public typists (section 116) measured the plain term's best starts (How We Type, 40 training and 20 held-out typists: Protected 0.75, Balanced 1.0, Free 1.25, with 0.60, 5.3 and 7.7 fewer wrong letter keys per 1,000 than 0.5 on the held-out typists) and deferred them because one value served three modes. Now each mode has its own start: `KeyPriors.GAMMA_PLAIN_PROTECTED` = 0.75 (the fit), `GAMMA_PLAIN_BALANCED` = 0.55 and `GAMMA_PLAIN_FREE` = 0.55 (below the fit, see below). They are what `defaultGamma(m, false)`, the mode objects `FIELD_*`, the plain learners' centers in `LearnerModel`, the comparison of modes (`ModesShadow`, through `defaultGamma`) and the Developer screen's "default" (`defaultGammaNow`) use. `KeyPriors.GAMMA` stays 0.5 as the weight of the rule before the decision function (`KeyPriors.RULE`, `KeyTargetShadow`'s comparison) and nothing else. The tail's constants and every learned value are unchanged.

**Learned values.** A learner whose estimate is ready keeps its applied value (stored), so its decision does not change at the update (`LearnerMigrationTest`); its estimate's prior (sd 0.5) is now centered on the new start, a small pull after 3,000 or more labeled taps, and the monitor compares the learned value with the new default. A learner that is not ready yet (fewer than 3,000 effective labeled taps, about 600 words if every letter tap of a word is labeled) uses the new default at once and moves toward its own estimate from there once ready.

**Why Balanced and Free start below the fit.** A fresh install must still give every point of the empty-field tap test its printed key: the center and 0.3 key left, right, up and down of every digit and of q, z and x (the 65 points of the 0.3.1-rc4 proof). With the plain term the right edge of q goes to w (a likely first letter) from 0.6 on, and the right edge of x to c from 0.7 on, in Balanced, Free and Protected alike; on the emulator, 1.0 gave 63 of 65 in Balanced with exactly those two points. 0.55 keeps all 65 (`AtRestGuardTest.theEmptyFieldTapPointsGetTheirPrintedKeysInBalancedAndFree`). Free above 0.9 also fails the rule that labels stay put without a context (`KeyTargetModesTest`, 3 px: the comma moves 3.06 px at 0.9, 3.2 at 1.0, the period 3.2 at 1.1, the comma 4.7 at 1.25). Protected keeps the fit (0.75; it gives 64 of 65 on the tap test, which binds Balanced and Free only).

**Checked at rest** (section 124). Every property of the grid holds at the new starts and over the learner's range (0 violations; pairs: 120, 4,905 maps, 0 violations). The shipped shape detector (`theShippedConfigurationKeepsItsMeasuredShape`) tripped at the fit as designed (Balanced 1.0: letters decided as another key 0.090 -> 0.160 at an empty field and 0.186 after "i want", smallest share kept at a word start 0.696 -> 0.269, largest area 1.68 -> 2.89 cells, digits 0.914 unchanged) and is set to the shape at 0.55 (0.660 / 1.75 / 0.099). The benchmark's digit rows (Balanced, shipped, against 0.5): at 0.55 digits wrong 58.0 -> 58.6 per 1,000, digits taken for letters 21.7 -> 22.3, letters taken for digits 1.65 -> 1.64, first tap of a field letters wrong 43.5 -> 42.7, letters wrong 31.0 -> 30.1, comma and period wrong 63.4 -> 65.0; at the fit 1.0 letters wrong 25.4 and first-tap letters 38.1, but comma and period 92.2 per 1,000 (the punctuation keys' prior is a fixed share of the word end, which a higher weight lets the letters and the space bar outbid).

## 128. Key targets over function keys (branch function-key-targets; setting `vb_function_key_targets`, off by default: nothing changes and nothing is counted until it is switched on; no rule version change, export schema unchanged)

**What the user sees.** Typing accuracy has "Key targets over function keys" directly under the Key targets mode, off by default and gray while the key targets are off. On: a tap near the edge of Shift, 123, the language key, Emoji, Backspace or Enter may go to the letter, space bar, comma or period beside it. The middle of these keys always stays theirs, and they never gain area. Without a ready context (the first tap of a field, a password field, key targets paused) they keep their whole key as before.

**The decision** (`TapField.decideFunction`, `FunctionKeys`, `FnKeys`). Only a touch whose printed cell is a function key's comes here, so every letter's border with every other letter is what it was. The function key scores with the touch term alone, a neighbor (sharing a border with it; digits left out) with its touch term plus its lead gamma (ln P(k | context) - ln share) + correction, at most 2 nats (`MAX_LEAD`), faded out toward the middle of the function key by Balanced's smooth core, in every mode. A neighbor that does not have the nearest point of its own cell takes nothing, so what it takes is one piece with its region. The text does not say when a function key is wanted, so its share is not a prediction: it is how often that key is pressed on purpose among all presses, at a word start and inside a word, learned from the counters and shrunk to a starting value (300 pseudo-presses).

**Slips** (`FnWatch`, main thread, memory only). What a press was is read from the keys after it. It was a slip if it was undone at once and the next key is one whose cell is within a key of the touch: Emoji, 123 or the language key switched back without being used; Shift pressed again, not as a double tap; the character Backspace deleted typed again; Enter followed by Backspace. Used for what it is, it was meant. Everything else is unknown and is not learned from. A touch that went to a neighbor was a slip if its character stays, and meant if it is deleted at once and the function key pressed. Only meant presses make up a key's share; the correction is ln((slips + 4) / (expected + 4)) within 2 nats, where expected is the sum of the slip's probabilities the touch term and the context gave the same presses. An Enter that sends a message cannot be recognized as a slip.

**Numbers.** No public data has taps on function keys, so this is a simulation only (`FunctionKeysTest.whatItCostsAndWhatItGains`: Gaussian taps with a 4 % x 4 tail aimed at an emoji key and at x, z, comma and the space bar's end beside it; Balanced without the touch tail at weight 0.5 (its start is 0.55 since section 127) and with it at 1.0; the context gives the neighbor 0.1, 0.5 or 0.9; share 0.0005 or 0.004):

| largest lead | taps meant for Emoji lost, tail off (width 0.22 / 0.28) | slips that go to the aimed key, tail off | lost, tail on | slips, tail on | smallest share of its cell a function key keeps, any prior and width | new islands in 60 maps |
|---|---|---|---|---|---|---|
| 2 (taken) | 2-4 % / 6-17 % | 55-74 % | 2-5 % / 8-16 % | 61-72 % | 0.44 | 0 |
| 3 | 2-5 % / 8-19 % | 55-83 % | 4-10 % / 11-29 % | 72-85 % | 0.35 | 1 |
| 4 | 2-6 % / 8-20 % | 55-86 % | 6-16 % / 15-38 % | 78-88 % | 0.24 | 3 |

At weight 1.0 with the tail off (the public fit, which a learned weight can reach) the largest lead 2 loses 2-5 % / 9-18 % of the meant taps and gives 59-73 % of the slips to the aimed key (share 0.05: 0.3-5 % and 37-72 %); the smallest share kept and the islands are the same. Lead 3 and 4 lose up to 31 % and 38 % at width 0.28, so 2 stays.

With a share of 0.05 (Backspace's start) and lead 2, 0.2-3 % of the meant taps are lost and 25-63 % of the slips caught with the tail off (0.4-4 % and 36-71 % with it on): a key often pressed on purpose gives up less. A slip that is caught goes to a third key at most 4 % of the time. The starting shares, the weights and the bounds are assumptions (docs/constants-provenance.md).

**Drawing.** The shapes' lines follow the decision. With Key borders on, a letter's shape is drawn over the part of the function key it took; the space bar, comma and period keep their printed shape there, as they do everywhere, though their taps follow the decision.

**Not changed, not verified.** The shadows that compare other rules and the learner of the context weight leave out a tap that came from a function key. In an acronym-like word (section 125) these touches are decided with the reduced context weight like every other, and left out of `acro.differs.*`: only those that went to another key get a label. Moving labels ignore what a key took of a function key. Not verified: a phone, and whether the slip rules find most slips.
