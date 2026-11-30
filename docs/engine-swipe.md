# Swipe (gesture) typing decoder: design, prototype and measurements

Phase-2 prototype of swipe typing for the keyboard, built offline as a pure-JVM library and then wired into the app as the experimental "Swipe typing" setting (off by default). HeliBoard's own
gesture typing needs a closed-source library; this project does not use it. Everything here builds on the tap decoder of
[engine-decoder.md](engine-decoder.md) (lexicon trie, language models, keyboard geometry, evaluation conventions).

| What | Where |
|---|---|
| Library (no Android classes) | `engine/src/main/kotlin/dev/vibeboard/engine/swipe/`: `SwipeTrace.kt` (input, resampling), `SwipeParams.kt`, `SwipeLikelihood.kt` (paths, alignment, likelihood), `SwipeDecoder.kt` (search, rescoring, ranking), `SwipeFit.kt` (fitting to kept swipes) |
| Unit tests | `engine/src/test/.../swipe/SwipeDecoderTest.kt`, `SwipeTolerancesTest.kt`, `engine-eval/src/test/.../swipe/SwipeSimTest.kt`, `GestureStartRuleTest.kt` |
| Simulator, baseline, evaluation runner | `engine-eval/src/main/kotlin/dev/vibeboard/engine/swipe/`: `SwipeSim.kt`, `SwipeBaseline.kt`, `SwipeEval.kt`, `SwipeClassify.kt`, `SwipeClassTab.kt`, `SwipeShapeFit.kt`, `SwipeTapReplay.kt` (section 10); `engine-eval/tools/swipe-replay.sh` |

Run (on a build machine; data directories as in section 2):

```
./gradlew :engine:test :engine-eval:test
./gradlew :engine-eval:installDist
CP='engine-eval/build/install/engine-eval/lib/*'; M=dev.vibeboard.engine.swipe.SwipeEvalKt
java -cp "$CP" $M hwsfit out=pop.txt                                   # population fit on the "fit" users of How-We-Swipe
java -cp "$CP" $M hws split=test params=pop.txt lms=uni,asset alphas=0.5 glide=0.1 threads=30 > hws.res
java -cp "$CP" $M sim split=test words=20000 params=pop.txt lms=uni,asset alphas=0.5 glide=0.1 noise=1.0 threads=30 > sim.res
java -cp "$CP" $M hwsadapt params=pop.txt ks=5,10,20,40,80 threads=30 > adapt.res
java -cp "$CP" $M speed params=pop.txt beams=200,400,600 userwords=5000          # one thread
java -cp "$CP" $M merge sim.res                                        # table
```

Keys: `lexicon=TSV` (default `~/data/phone/lexicon.tsv`), `data=DIR` (simulation text), `hws=DIR` (unzipped swipe logs), `asset=PATH` (n-gram asset,
default the app's `ngram-en.bin`), `lms=uni,asset,real` (the real model needs `-Dvb.llm.lib=... -Dvb.llm.model=...` as in the tap decoder),
`alphas`, `beams`, `glide=lambda,...` (baseline), `noise`, `set.NAME=VALUE` for any parameter of `SwipeParams`.

## 1. Design

### 1.1 Generative model of a trace given a word

All lengths are in key pitches (the width of one letter key; 108 px on the reference layout), x to the right, y down.

1. **Keys of the word.** Apostrophes are dropped and repeated letters collapsed (`too` and `to` both give t-o, `we'll` and `well` both w-e-l): neither
   can be drawn, so the decoder treats them as free and the language model chooses. A word needs at least two distinct keys; a trace that never
   leaves its first key (shorter than 0.6 pitch) is a tap, not a swipe.
2. **Via-points.** Key center plus a per-key offset (learned per user, default 0). Interior via-points are pulled a fraction kappa of the way toward
   the chord of their neighbors (corner cutting). The expected finger path is the polyline through them.
3. **Location.** The whole trace is displaced by one per-swipe offset b ~ N(mu, diag(sbX², sbY²)): people swipe consistently a little high or low.
4. **Shape.** Around the displaced path, local deviations e ~ N(0, diag(sX², sY²)).
5. **End points.** The touch-down point deviates from the first via-point (beyond b) by N(startMu, sStart²), like a tap. The lift-off point
   deviates along the last direction of motion by N(endShift, sAlong²) (overshoot > 0, undershoot < 0) and across it by N(0, sPerp²).
6. **Speed.** Not modeled as error: see the alignment.

### 1.2 Likelihood P(trace | word)

- **Resampling.** The trace is resampled at equal arc length (0.25 pitch; 6 to 96 points, the spacing grows for very long traces), after
  dropping points within 0.04 pitch of the previous one (sensor jitter). The word's path is discretised at the same spacing. Equal arc-length
  sampling removes the speed profile, so slowing down at corners and speeding along straight runs costs nothing.
- **Alignment (time warping).** A monotone alignment of trace points to path states (Viterbi; per trace point the alignment stays, or advances
  1, 2 or 3 states, with learned move probabilities), first point tied to the first state and last point to the last. Skips absorb corner cuts,
  stays absorb overshoot and wiggles. Cost O(N x M) for N trace points and M path states (both about 4 per key pitch of length).
- **Score on the alignment.** With residuals r_i = trace_i - path(a(i)), per axis, the exact Gaussian density with the global offset b integrated
  out: `shape = -SS/(2 s²) - (W/2) ln(2 pi s²)` (SS = weighted squared deviations from their weighted mean r̄) and
  `location = ½ ln(2 pi s²/W) + ln N(r̄; mu, sb² + s²/W)`, plus the move probabilities, plus the touch-down and lift-off terms.
  The shape term is translation-free; the location term says where the trace actually is. A shift along the path direction is absorbed by
  the alignment (a straight run can slide along itself); it shows up in the touch-down term instead, which is why that term has its own mean.
- **Calibration.** Neighboring resampled points are strongly correlated, so treating them as independent would make the likelihood
  sharper the finer the sampling. Each point's terms are weighted spacing / corr (corr = 1 pitch): the effective number of observations is
  the trace length in pitches, independent of the sampling rate and of the resampling step. Every word explains the *same* resampled points,
  so the densities of words of different lengths compare. alpha then measures the remaining over- or under-confidence; the measured
  calibration (expected calibration error of the top word's posterior, section 4) checks it. One pass aligns with the offset at its prior
  mean; a second pass (`iters=2`) realigns around the estimated offset; on real data the second pass changed top-1 by less than 0.1 point,
  so the default is one pass.

### 1.3 Search

- **Stage 1, token passing over the lexicon trie** (as in speech recognition with a lexical tree). A token is (trie node, state on the
  straight segment from the previous key to the node's key, cost). All live tokens are advanced one trace point at a time with the same moves
  as the alignment (stay, +1, +2, +3), so every token has explained the same prefix of the trace and their costs compare directly. A token that
  passes its key's via-point continues into the node's children; doubled letters and apostrophes are children with no segment (they share
  the parent's position), so `too`, `we'll` and `don't` are found wherever `to`, `wel`, `dont` are. Emission: an isotropic Gaussian around
  the path displaced by mu, wider than the rescoring model (searchSigma 0.6). Pruning after every trace point: within `prune` (12 nats) of
  the best and at most `beam` (600) tokens, ranked by cost minus the language look-ahead `lookahead x maxLp(subtree) / alpha` (the best unigram
  probability below the node). Words end at their last key's via-point after the last trace point (plus the lift-off term). The touch-down
  point is scored against every first key, so no hard first-letter filter.
- **User words.** A second, small trie of the user's own words (history, personal dictionary, contacts; built by `UserWords.build` exactly as
  for the tap decoder, at most 5,000 words on the main lexicon's probability scale) is searched in the same pass (`SwipeDecoder.userLex`,
  replaceable at idle moments). A word found there gets at least its user-lexicon unigram probability, so names and slang the user typed
  before are reachable. Cost measured in section 4.6.
- **Stage 2, rescoring.** The best 32 words by search cost plus the best 32 by search cost and unigram (usually overlapping, about 40 words)
  get the full likelihood of 1.2, then the language model: `score = log P_lm(w | context) + alpha x log P(trace | w)`, posteriors normalized
  over the list. The language model is any `LanguageModel` of the tap decoder: unigram, the trigram asset (`ngram-en.bin`), the on-device model.
- **Complexity.** Search O(N x B x c): N <= 96 trace points, B = beam, c = moves and child expansions (a few). Rescoring O(K x N x M) for K
  shortlisted words. Measured times in section 4.6.

### 1.4 Parameters learned per user

`SwipeParams`: mu (2), sb (2), s (2), sStart and startMu (3), endShift, sAlong, sPerp, kappa, the four move probabilities and 52 per-key
via offsets. `SwipeFit.fit(geometry, keptSwipes, start, prior, n0)` is hard EM: align every kept swipe with the current parameters, closed-form
Gaussian updates, kappa on a grid, three rounds; with a prior (the population values) every estimate is shrunk toward it by n0 = 20
pseudo-swipes and each key offset by 15 observations of that key; move probabilities are floored at 0.03 (hard EM otherwise drives rare moves
to zero and makes the alignment rigid). The search settings, corr and alpha are not fitted from kept swipes; alpha is tuned from logs
(top-1 of committed words), as for the tap decoder.

### 1.5 Interface for the app

```kotlin
val dec = SwipeDecoder(lexicon, geometry, params)          // geometry: KeyboardGeometry from the keyboard's key rectangles (px of the view)
dec.userLex = UserWords.build(lexicon, userEntries)          // refreshed at idle moments; null for none
val words = dec.decode(SwipeTrace(xs, ys, times), contextWords, languageModel, 3)   // InputPointers' int arrays as they are
// or, when the caller scores the language model itself (the on-device model, batched):
val sl = dec.shortlist(trace); val ll = dec.rescore(sl); val ranked = dec.rank(sl, ll, context, lm)
```

`SwipeCandidate(word, logLik, logLm, score, posterior, user)`. One decoder per thread; the lexicons are shared read-only.

## 2. Data and licenses (downloaded at run time on the build machine, never committed)

| Use | Source | License as stated by the source |
|---|---|---|
| Real swipe traces with word labels: evaluation, and the population fit that the default parameters come from | "How We Swipe" shape-writing data set (Leiva, Kim, Cui, Bi, Oulasvirta, MobileHCI 2021), OSF project https://osf.io/sj67f/ : `swipelogs.zip` (raw touch logs), `metadata.tsv` | MIT (see below) |
| Keyboard layout of that data set (to map its coordinates) | the authors' typing-test code, https://github.com/luileito/swipetest (`js/keyboard-impl.js`, `js/main.js`) | read only, nothing copied; the repository states no license |
| Lexicon | the keyboard's own bundled English dictionary through `PhoneLexicon` (engine-decoder.md), 150,000 words | as the app's dictionary |
| Simulation text (test and dev sentences), the n-gram of `lms=ngram` | as in engine-decoder.md section 2 (oasst1 Apache-2.0, hh-rlhf MIT) | |
| Trigram language model | the app's `ngram-en.bin` asset (engine-decoder.md, n-gram asset section) | shipped with the app |

**License of How We Swipe**, as found on its own page on 2026-11-22 (https://osf.io/sj67f/, license field of the project, read through
https://api.osf.io/v2/nodes/sj67f/): *"License: MIT License"* (http://opensource.org/licenses/MIT), *"Copyright Holders: L. A. Leiva, S. Kim,
W. Cui, X. Bi, A. Oulasvirta"*, *"Year: 2021"*. Use here: evaluation, and choosing default parameters. Nothing from the data set is in this
repository except **the rounded scalar defaults of `SwipeParams`** (offset mean and spreads, shape spreads, touch-down and lift-off spreads,
overshoot, corner cut, move probabilities: 17 numbers fitted to 19,867 swipes of the "fit" users, section 3), which are the result of a
fit, not a copy or a substantial portion of the data; the MIT license permits this use without conditions beyond keeping the notice with copies
of the data, which this repository does not contain. The fitted per-key offsets were used in the evaluation but are not in the defaults.
This document credits the source above.

**Format and mapping.** One `.log` per participant (1,338), space-separated rows `sentence timestamp keyb_width keyb_height event x y
x_radius y_radius angle word is_err`, events touchstart / touchmove / touchend in CSS px of a canvas keyboard. The layout (from the authors' code)
is 10 columns of key width W/10, letter rows of height H/3.7 (the canvas has three letter rows and a 0.7-high bottom row), rows offset 0, 0.5
and 1.5 keys; checked on the data: touch-down points of words starting on each row lie at y/H = 0.144 / 0.431 / 0.697 against row centers
0.135 / 0.405 / 0.676 (slightly low, as the fitted mu says), and at x within 0.03 key of the column centers. Coordinates are mapped to key units
of the reference layout (x / (W/10) x 108 px, row center to row center). Only strokes with `is_err = 0` whose word is in the lexicon and has at
least two keys are used (strokes marked as errors 25%, pseudo-words and words outside the lexicon 7%, one-key words 2% are dropped).
Users are split by a hash of their id: 20% test (17,057 swipes, used only for the final tables), 10% dev (6,761 swipes, every tuning decision),
70% fit (53,170 swipes; 19,867 drawn for the population fit).

## 3. Parameters: hand-set, population fit

| | mu (x, y) | sb (x, y) | s (x, y) | sStart | endShift, sAlong, sPerp | kappa | moves stay/+1/+2/+3 |
|---|---|---|---|---|---|---|---|
| hand-set (first design) | 0, 0 | 0.20, 0.20 | 0.25, 0.25 | 0.35 | 0, 0.45, 0.30 | 0.25 | .15/.60/.15/.10 |
| population fit (How We Swipe) | 0.02, 0.13 | 0.12, 0.16 | 0.32, 0.29 | 0.34 | 0.28, 0.46, 0.33 | 0.0 | .18/.77/.03/.03 |

Real swipers land 0.13 key below the key centers, overshoot the last key by 0.28 key on average, and stray 0.3 key around the path; the fit
finds no corner cutting beyond what the alignment's skips absorb (kappa 0 on every round). The search settings were chosen on the dev users:
search sd 0.6, prune 12, beam 600, look-ahead 1.0, one alignment pass, alpha 0.5 (sections 4.3, 4.4). These are the repository defaults.

## 4. Results

Top-1 / top-3: share of swipes whose intended word is first / in the first three. "in list": the intended word is in the rescored shortlist
(the search's recall; the ceiling for top-k). ECE: expected calibration error of the first word's posterior (10 bins). Glide baseline: the
method of the Lokey keyboard's `Glide.kt` as described to us (about 90 lines; not copied), re-implemented in `SwipeBaseline.kt`: words whose
first and last keys are within one key of the trace ends, trace and key-center path both resampled to 32 points, score = -(mean point distance)
+ lambda x ln P_unigram, lambda = 0.1 (the best of 0.05 / 0.1 / 0.15 on dev users; 0.2 was worse on the first dev run). A geometric distance
with a hand-tuned bonus, not a probability.

### 4.1 Real swipes: How We Swipe, test users (17,057 swipes of 20% of the participants)

| System | top-1 | top-3 | in list | ECE |
|---|---|---|---|---|
| Glide baseline (unigram bonus) | 70.3 | 81.6 | 89.4 | - |
| Decoder, hand-set parameters, trigram asset, alpha 0.5 | 66.4 | 80.7 | 88.6 | 0.228 |
| Decoder, population fit, unigram, alpha 0.5 | 76.6 | 86.1 | 89.3 | 0.097 |
| Decoder, population fit, unigram, alpha 0.3 | 76.2 | 86.3 | 89.3 | **0.045** |
| **Decoder, population fit, trigram asset, alpha 0.5** | **77.6** | **86.3** | 89.3 | 0.121 |
| Decoder, population fit, trigram asset, alpha 0.8 | 77.7 | 86.3 | 89.3 | 0.142 |

Real model (LFM2.5-350M through the host library), random 500 of the test swipes (standard error about 1.8 points):

| LM (alpha) | uni (0.5) | asset (0.5) | real (0.3) | real (0.5) | real (0.8) |
|---|---|---|---|---|---|
| top-1 | 79.2 | 79.4 | 79.4 | 81.6 | 82.4 |
| top-3 | 87.6 | 87.2 | 86.8 | 87.8 | 88.2 |

By word length (letters), test users, trigram asset, alpha 0.5, against the baseline:

| letters | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9+ |
|---|---|---|---|---|---|---|---|---|
| swipes | 2,106 | 2,850 | 3,254 | 2,198 | 1,950 | 1,559 | 1,158 | 1,850 |
| decoder top-1 | 88.3 | 79.0 | 78.7 | 75.2 | 73.1 | 75.5 | 76.9 | 76.3 |
| glide top-1 | 79.2 | 73.5 | 72.0 | 68.6 | 66.4 | 67.0 | 69.3 | 67.0 |

Hard cases: words with a same-path twin in the lexicon (to/too, well/we'll, its/it's...: 4,037 swipes) 73.7 top-1 (glide 67.4): the
likelihoods of the twins are identical by construction and only the language model separates them. On these prompted sentences the trigram
does not help there (unigram 74.9, asset 73.7); on simulated conversational text, where the context is real, it gains 2 points on twins (4.2).

### 4.2 Simulated swipes (test sentences, 20,000 words; simulator at noise 1.0)

| System | top-1 | top-3 | in list | ECE |
|---|---|---|---|---|
| Glide baseline | 82.4 | 91.4 | 96.0 | - |
| Decoder, unigram, alpha 0.5 | 90.5 | 96.2 | 97.1 | 0.004 |
| **Decoder, trigram asset, alpha 0.5** | **92.9** | **96.5** | 97.1 | 0.022 |
| Decoder, trigram asset, alpha 0.8 | 93.4 | 96.6 | 97.1 | 0.032 |
| Decoder, real model, alpha 0.5 (500 words) | 93.6 | 96.8 | 97.6 | - |
| Decoder, trigram asset, alpha 0.5, same 500 words | 94.0 | 97.6 | 97.6 | - |

By length (asset, alpha 0.5): 2 letters 96.9, 3: 96.4, 4: 93.5, 5: 88.1, 6: 88.9, 7: 89.9, 8: 91.2, 9+: 90.4 (glide 89.8, 89.4, 82.3, 76.8,
72.7, 77.5, 77.3, 76.3). Same-path twins (6,034 words): 94.1 (unigram 92.2).

### 4.3 Sensitivity

Noise level of the simulator (every noise magnitude scaled; 5,000 words each; asset, alpha 0.5):

| noise | 0.5 | 1.0 | 1.5 | 2.0 |
|---|---|---|---|---|
| decoder top-1 / in list | 96.6 / 99.2 | 92.2 / 96.5 | 80.3 / 86.9 | 65.5 / 74.3 |
| glide top-1 | 91.5 | 81.0 | 63.5 | 42.9 |

Alpha (dev users, population fit, beam 600): asset 0.3 / 0.4 / 0.5 / 0.6 / 0.8 = 76.4 / 76.9 / 77.4 / 77.5 / 77.0 top-1; unigram 76.8 / 77.1 /
76.8 / 76.2 / 75.3. ECE grows with alpha (unigram 0.036 at 0.3, 0.132 at 0.8): the tempered likelihood is still somewhat overconfident on
real traces, so alpha below 1 is right, and the best-calibrated alpha (0.3) is close to the most accurate one.

Beam (test users and simulation, asset, alpha 0.5; time = mean per swipe with 30 threads sharing the machine, single-thread times in 4.6):

| beam | 100 | 200 | 400 | 600 | 1000 |
|---|---|---|---|---|---|
| real top-1 / in list | 66.6 / 72.2 | 73.8 / 82.2 | 76.9 / 87.6 | 77.6 / 89.3 | 77.7 / 90.4 |
| simulated top-1 / in list | 82.0 / 84.0 | 88.8 / 91.5 | 92.0 / 95.4 | 92.9 / 96.8 | 93.5 / 97.7 |

Search settings on dev users (population fit, beam 400 unless stated, asset alpha 0.5): search sd 0.45, prune 8: 74.5 top-1, 84.3 in list;
sd 0.6: 75.7 / 86.8; prune 12: 75.2 / 85.5; sd 0.6 + prune 12 + beam 600: 76.7 / 89.0; plus look-ahead 1.0 (instead of 0.5): 77.4 / 90.7;
look-ahead 0.25: 74.3 / 84.2; a capped (robust) search emission: no gain; shortlist 64 instead of 32: no change; second alignment pass: +0.1.

**Where the errors are** (test users, beam 600): of the 10.7% of swipes whose word is not in the shortlist, 0.7 points are words whose path
cannot be aligned at all (the trace is far shorter than the path), 2.9 points are words the full likelihood would have ranked first
(search errors), 0.6 points are within 5 nats of the best, 5.8 points are words the model itself finds unlikely (sloppy or partial traces),
and the rest are traces too short to be a swipe. Of the 89.3% in the list, 77.6 are
ranked first. So the next gains are in the search (a two-pass search that estimates the swipe's offset first, or fewer alignment states per
trie node) and in the shape model of sloppy swipes (heavier tails than a Gaussian).

### 4.5 Personal adaptation on real users (the evidence for the "personal" part)

`hwsadapt`: every test user with at least 30 usable swipes (197 users); in the order they swiped, the first half is the pool of kept swipes,
the second half is decoded (8,181 swipes). Personal = `SwipeFit.fit` on the user's first k swipes with the population values as prior
(n0 = 20 pseudo-swipes, per-key offsets shrunk by 15 observations), two rounds. Every row compares on the same users and the same test
swipes (users need k swipes in their first half). Trigram asset, alpha 0.5, beam 600.

| kept swipes k | users | hand-set top-1 | population top-1 | personal top-1 | gain over population | users better / same / worse |
|---|---|---|---|---|---|---|
| 5 | 197 | 66.1 | 77.7 | 78.1 | +0.4 | 40 / 142 / 15 |
| 10 | 197 | 66.1 | 77.7 | 78.0 | +0.3 | 52 / 113 / 32 |
| 20 | 186 | 66.4 | 77.8 | 78.6 | +0.8 | 64 / 85 / 37 |
| 40 | 50 | 64.4 | 76.2 | 77.4 | +1.2 | 25 / 15 / 10 |

With weaker shrinkage (n0 = 5) the gains are the same (+0.5, +0.4, +0.9, +1.2) with more users made worse (35, 53, 50, 13), so n0 = 20 stays.

Reading: the large step is from hand-set values to parameters fitted on real swipes (+11.6 points): the *form* of the model is right but its
numbers must come from data. Personal fitting on top of a good population prior adds about +0.4 point from 5 swipes, +0.8 from 20 and +1.2
from 40; the gain is consistent (at k = 20, 64 users better against 37 worse, sign test p < 0.01) but small, because the population is already
a mix of the same kinds of swipers and the users here have at most 40 kept swipes to fit. **A user needs about 20 kept swipes before the
personal fit helps measurably**; under 10 it is harmless (shrinkage) and nearly useless. On the target keyboard the first fit should still be worth more
than these numbers say: the population comes from a different keyboard (web canvas, smaller keys, other key aspect), and the first fit
corrects that systematic difference (offset, spreads, overshoot) for every later swipe; that part cannot be measured until the phone logs
kept swipes (section 6).

### 4.6 Speed and the user lexicon

One thread on a 32-vCPU x86-64 build machine (JDK 21), 2,000 simulated swipes, after 300 warm-up decodes; search + rescoring + language model:

| beam | median ms | p90 | p99 | tokens per swipe | simulated top-1 |
|---|---|---|---|---|---|
| 200 | 1.9 | 3.4 | 4.2 | 25,000 | 87.8 |
| 400 | 3.3 | 5.9 | 7.5 | 41,000 | 91.7 |
| 600 (default) | 4.3 | 8.3 | 10.3 | 52,000 | 92.6 |
| 1000 | 5.3 | 11.7 | 15.1 | 68,000 | 93.0 |

The unigram and the trigram asset cost the same (one call for about 40 words); the on-device model costs one scoring call per gesture (60 to
120 ms per call on the build machine, engine-decoder.md), so with the real model the language model, not the search, is the cost. The time target of the
design (3 ms on the build machine, 15-25 ms on a phone) is met at beam 400, not at 600. The tap decoder runs 0.3 to 0.6 ms on that machine and about 6 ms
median on a recent phone inside the app; if that ratio holds, beam 600 is 40 to 80 ms per gesture on the phone, beam 400 30 to 60 ms. A gesture
is decoded once, after lift-off, so this is tolerable but must be measured on the device first; beam 400 loses 0.7 point of top-1 on real
swipes (4.3).

**User lexicon** (`userwords=5000`: the 5,000 commonest corpus words outside the lexicon, at the stored frequency 120 of a learned word, built
by `UserWords.build`): swipes of those words (451 words whose path is not also the path of a lexicon word) are found first 83.8% of the time
(top-3 89.1%) with the user trie and never without it. Cost: no measurable time (median 4.35 against 4.37 ms, the user trie is small next to
the 150,000-word main trie), and 1.2 points of top-1 on ordinary words (92.6 to 91.4) because 5,000 extra words compete; a real user's list is
shorter and cleaner (names and slang the user actually kept) than this corpus list, so this is an upper bound on the cost.

## 5. What simulation (and this real data set) cannot show

- The simulator is a model of swiping written for this document; the decoder wins on it partly because both assume smooth, roughly centered
  traces. On real traces (How-We-Swipe) every system is 15 points worse, and the ranking of design choices was decided on real data
  (dev users), not on the simulator.
- How-We-Swipe was recorded on a web page with a 10-column canvas keyboard on many phones, with words from prompted sentences (many of them
  unusual) and pseudo-words; people knew they were being tested and saw their trail. The target keyboard (1080 px wide, letter keys
  108 x 142 px) differs in key aspect ratio and size, and its users will be new to swiping on it: first swipes of a new swiper are slower
  and more careful, later ones sloppier. Nothing here measures that drift.
- Context: the prompted sentences are not the user's texts, so the language-model gain measured here (about 1 point from the trigram) is not
  the gain in chat, where the tap decoder found context matters much more.
- Two-thumb and one-thumb swiping, swiping while walking, and gestures that begin on a non-letter key are not in either source.
- The decision between a swipe and a tap, and between swiping and the slide-to-popup behavior, is a property of the app's touch handling;
  the library only rejects traces shorter than 0.6 pitch.

## 6. What the phone must log to fit the personal parameters

Per gesture that produced a committed word (numbers only, as for the tap logs; nothing leaves the phone without an export that you make by hand):
the resampled trace or the raw points (x, y, t relative to the touch-down, in keyboard px), the keyboard geometry id (layout, width, key
rectangles, as the tap logs already record), the word that was finally committed for it, and how it was committed: first choice accepted,
picked from the strip (which rank), corrected afterwards (backspace + retype or a later edit of that word), or deleted. Only swipes whose word
was kept (accepted, picked, or not edited within the next few words) feed `SwipeFit`; corrected ones are the error log for tuning alpha and
the search. Also: the shortlist rank of the committed word and its posterior (calibration), decode time, the number of tokens, and whether
the user word trie produced the committed word. Aggregates that need no trace: swipes per day, share of words typed by swipe, rate of
first-choice acceptance. Section 4.5 says how many kept swipes the personal fit needs.

## 7. Plan for wiring it into the app (the plan before version 1; section 8 says what was built)

- **Turning gestures on.** HeliBoard decides whether a finger movement starts a gesture in `PointerTracker` (`sGestureEnabler.shouldHandleGesture()`,
  `mBatchInputArbiter.mayStartBatchInput`); `GestureEnabler` requires the main dictionary and the user's setting, and the settings screens show
  gesture typing only when `JniUtils.sHaveGestureLib` is true. Vibeboard needs its own switch (setting "Swipe typing", default off at first)
  that sets the user preference and makes the settings visible without the closed-source library.
- **Input.** Batch input already flows `PointerTracker` -> `BatchInputArbiter` (aggregated `InputPointers`: int x, y, time, pointer id per point,
  in keyboard-view coordinates) -> `LatinIME.onUpdateBatchInput` / `onEndBatchInput` -> `InputLogic` -> `Suggest.getSuggestedWords(...)` ->
  `getSuggestedWordsForBatchInput`, which today asks `DictionaryFacilitator.getSuggestionResults` (the native gesture path). Replace that call,
  when the swipe decoder is enabled, by `SwipeDecoder.decode(SwipeTrace(xs, ys, times), contextWords, lm, 3)` on
  `wordComposer.composedDataSnapshot`'s pointers, with the geometry built from the current `Keyboard`'s key rectangles (the same conversion the
  tap decoder's live adapter uses), context words from `ngramContext`, the language model and lexicon of the live tap decoder (`LiveDecoder`),
  and the user trie from `FacilitatorUserDict` / `UserWords.build`. Keep HeliBoard's post-processing (capitalization for the gesture's caps mode,
  `keepLowercase`, rejected-suggestion handling) on the returned words.
- **Timing.** Decode on `onEndBatchInput` only (one decode per gesture; 40 to 80 ms expected on a phone at beam 600 from section 4.6, to be measured), on the
  suggestion thread HeliBoard already uses for batch input; `onUpdateBatchInput` previews (word under the finger while swiping) can run a
  cheaper decode (beam 200) on the trace so far, or show nothing at first.
- **Suggestion strip.** First word committed with a trailing space as HeliBoard does for gestures; the other two in the strip, a tap on one
  replaces the committed word (HeliBoard's batch-input replace path). Words whose posterior is close to the first (to / too) are the natural
  strip alternatives. The gesture trail drawing (`GestureStrokeDrawingPoints`, `showGestureTrail`) is already there.
- **Coexistence with tap typing.** A gesture starts only after the finger leaves the first key (HeliBoard's batch arbiter thresholds); a tap
  goes to the tap decoder as now. The previous word committed by swipe is context for the next tap word and vice versa (both use the same
  context words). The tap decoder's corrections must not re-correct a swiped word (it is a lexicon word chosen with full knowledge of the trace).
- **Popup on slide.** The keyboard currently opens a key's popup when the finger slides off a letter key (`SlideOpensPopup`, eligible only while
  `!sGestureEnabler.shouldHandleGesture()`), because swiping did not exist. With swipe typing on, a slide off a letter key must start a gesture
  instead; the popup stays on long press only. The existing eligibility test already switches it off when gestures are handled; the setting
  must say so (the two cannot share the same movement).
- **Learning.** Log kept swipes (section 6) and refit `SwipeParams` at idle moments with `SwipeFit.fit(..., prior = defaults)` once 20 or more
  kept swipes exist; store the parameters as text (`SwipeParams.toText`).

## 8. In the app, version 1 (setting `vb_swipe_typing`, off by default)

With the setting off nothing changes: every hook below is behind it, and without HeliBoard's gesture library the gesture path stays shut as before.

- **Opening the gesture path.** Upstream gates gesture typing in `SettingsValues` (`mGestureInputEnabled = JniUtils.sHaveGestureLib && PREF_GESTURE_INPUT`),
  which `LatinIME` hands to `MainKeyboardView.setGestureHandlingEnabledByUser` and from there to `PointerTracker`'s `GestureEnabler` (which also
  requires a main dictionary, a non-password field and no touch exploration). The hook ORs `vb_swipe_typing` into that one value; nothing
  else of the library is enabled (its background data gathering still requires the library, so it stays off). The gesture trail uses upstream's
  trail setting (on by default). A movement that never leaves its first key stays a tap: upstream's batch arbiter starts a gesture only after
  the finger has moved enough, and the decoder rejects traces shorter than 0.6 key.
- **Decoding.** `Suggest.getSuggestedWordsForBatchInput` hands the batch to `dev.vibeboard.swipe.SwipeTyping` when the setting is on. It runs on
  InputLogicHandler's non-UI thread, never on the main thread, and only for the finished gesture (TAIL_BATCH); the updates while the finger moves
  get no words, so the strip and the floating preview stay empty during the gesture. Points: the aggregated `InputPointers` (x, y, time) minus the
  keyboard view's padding. Geometry: the shown keyboard's key cells (`VbTouch.geometryFor`, as the tap decoder). Lexicon, n-gram asset and user
  trie: those of the tap decoder (`DecoderShadow`, which now also builds them when this setting is on); the user trie is the snapshot rebuilt at
  idle moments, never a dictionary read during typing. Parameters: the defaults of section 3 with beam 400. Context: the previous two words for the
  n-gram. Time: the timing stage `swipe_decode` (numbers only; only where data is collected, as `suggest`: none in password, incognito or
  no-learning fields).
- **Committing, spacing, Backspace, strip.** The first word is committed at once and a real automatic space follows it (Vibeboard's `AutoSpace`,
  new kind SWIPE next to PICK and MARK; HeliBoard would keep the word composing with a phantom space). Before the word, upstream's
  "autospace before gesture" rule applies (a phantom space after a letter or a sentence mark). Backspace right after the swipe removes the word and
  its space in one press (as upstream's Backspace removes a composing gesture word) and unlearns it (upstream's rejection); after anything else
  Backspace is ordinary. The strip shows the three words; tapping the second or third right after the swipe replaces the word (it and its space go,
  the pick commits the new word with its space, the swiped word is unlearned). Because the space is a Vibeboard automatic space, a sentence mark
  typed next swaps with it ("hello." with the space after the mark), and a typed space counts for double-space-period as after a pick. Fields
  that take no automatic space (URL, email, or upstream's "autospace after gesture" off) keep upstream's composing word and phantom space.
- **Capitals.** Shift, caps lock and automatic capitals as upstream applies them to gesture words; otherwise the word's learned capital form
  (`LearnedCapitals`), the automatic I forms (`i'm` becomes `I'm`), else lower case.
- **Word memory and learning.** A swiped word is not put in the word memory (`WordMemory` keeps the touch points of a word, and a trace must not be
  kept), so going back to it gives the ordinary suggestions. Learned capitals do not learn from swiped words (no typed capitals to learn from;
  the observer skips batch input as before). "Restore teaches the word" needs a typed string, which a swipe does not have; its counterpart here
  is the strip pick, which unlearns the swiped word and learns the picked one like any pick.
- **Popups on slide.** While gestures are handled, a slide that starts on a LETTER key belongs to the gesture and no longer opens the key's
  popup (`SlideOpensPopup.inputModeFree`); the period, comma, digits and other keys keep their popup on slide; long press is unchanged.
- **Not in password fields:** upstream's gate (`GestureEnabler.setPasswordMode`), and `SwipeTyping` returns nothing there as well.
- **Recorded (privacy).** No trace, no resampled path and no per-word residual is stored, exported or logged; the points live only during the
  decode call. Counters only: `swipe.made`, `swipe.kept.first` / `.second` / `.third` / `.none`, `swipe.deleted` (Backspace right after),
  `swipe.no_result`; and the timing stage `swipe_decode` (only where data is collected).
- **Tests.** `VbSwipeTypingTest` (InputLogic level, synthetic traces along the key centers with 4 px noise): a swiped word is committed with a
  space, twice in a row; Backspace right after removes the whole word, later Backspace is ordinary; a strip pick replaces the word; lower case,
  Shift, automatic I; the switch opens the gesture value and off leaves the decoder untouched; popups on slide suspended only on letters and only
  while gestures are handled; nothing in a password field; a 10-letter word under 250 ms per swipe through the whole app path.
  `SwipeSpeedTest` (engine): a 10-letter word against 60,000 words at beam 400 under 100 ms per decode.

### 8.1 Personal parameters from kept swipes (approved and built; storage: docs/vibeboard-collect-schema.md, touch.swipe_fit)

`SwipeFit` needs only sums. Per kept swipe (the first word stayed, or the strip's second or third replaced it), align the trace to the kept
word with the current parameters, add these numbers to an accumulator of the current keyboard geometry, and drop the trace:

| Statistic | Numbers |
|---|---|
| count n, sum of 1/W | 2 |
| sums of the global offset (x, y) and of its squares | 4 |
| sums of the weighted squared deviations around the offset (x, y) and of the weights W | 3 |
| sums of the touch-down deviation (x, y) and of its squared norm | 3 |
| sums of the lift-off deviation along the motion, its square, and the squared deviation across | 3 |
| counts of the four alignment moves | 4 |
| sum of the log-likelihood for each corner-cut grid value | 6 |

These 25 numbers are exactly what one round of `SwipeFit` uses (the per-key offsets are left out). **Privacy argument.** Every number is a
sum over swipes of a quantity that is invariant to which keys the path visits: offsets and spreads are averages over the whole trace, the
move counts only say how long the path was, the end terms are distances from whatever the first and last keys were. A single swipe's
contribution therefore says at most how long the path was and how sloppily it was drawn, which many words share; the path, its order of
keys and the word cannot be recovered. To keep even that out of reach, the accumulator would take swipes in batches of at least 10, held in
memory until then (so no stored or exported difference ever isolates one swipe), and would be part of the existing weekly statistics export
(numbers only). Per-key via offsets are deliberately NOT proposed: per-key sums and counts would tell which keys a word used (its letters up
to order); they could only be added with the same batching and a decision that this is acceptable. Fitting would then run at idle moments with
the population values as prior (section 4.5: helps from about 20 kept swipes).

### 8.2 As built

- **Collection.** `SwipeTyping` holds the last swipe's trace in memory until its outcome is known; for a kept swipe (first word stayed, or the strip's second or
  third replaced it, for the picked word) `SwipeSums.of` reduces it to the 25 sums on the collection thread and the trace is dropped; a deleted swipe adds nothing.
  `Collector` adds the sums per profile and ISO week in memory and writes them to the statistics store once `SwipeFitStore.BATCH` swipes have come together (10 until schema 41, now 1: at once). Same gating as
  the tap statistics; schema 13 (`touch.swipe_fit`); "Erase collected data" clears rows, batch and fit.
- **Fit.** `SwipePersonal.fit(sums, defaults)` at idle moments, off the main thread: one closed-form step of `SwipeFit` on the sums; every estimate is then
  shrunk toward the default: `theta = (n x estimate + 20 x default) / (n + 20)` (spreads as variances; n = kept swipes; 20 from section 4.5); then clamped:
  offsets and touch-down means [-0.4, 0.4], offset spread [0.03, 0.5], shape spread [0.1, 0.7], touch-down spread [0.1, 0.8], overshoot [-0.4, 0.8], lift-off
  spreads [0.15, 1.0] along and [0.1, 0.8] across, corner cut [0, 0.5], each move probability [0.03, 0.9] (renormalised). Fewer than 10 swipes, any estimate that is
  not a number or lies more than one range-width outside its range: the defaults. The decoder takes new parameters at the start of the next swipe. Setting
  `vb_swipe_personal` (on by default; only with `vb_swipe_typing`).
- **Tests.** `SwipePersonalTest` (engine: additive and order-free; taps give no sums; a known offset is recovered and the true words get more likely;
  fallback below 10 swipes and on nonsense; every parameter clamped), `VbSwipeFitTest` (app: nothing written below 10; a deleted swipe adds nothing; a strip pick
  counts; nothing in password or incognito fields; fit, use and erase; export and a schema-12 document).

### 8.3 Word bubble, private-field timings, the app path on real traces

See [engine-decoder.md](engine-decoder.md) section 29: the word bubble after a swipe has its own switch (`vb_swipe_preview_text`, off by
default), decode timings are recorded only where data is collected, and the app commits what the offline decoder ranks first.


## 9. The model re-ranks swipes; long press or swipe; the end on the space bar (branch p2-swipemodel, rule version 12)

### 9.1 The model re-ranks the decoder's best five
Until now the on-device model was not used for swipes: the decoder ranked by n-gram + alpha x shape (alpha 0.5) only. Now the decoder's best
`SwipeMix.CANDIDATES` = 5 words go to the model as whole words after the text before the cursor, and are ordered by the tapped words' mixture with
weights of their own (a swipe's shape evidence is not a tap's touch evidence):

    score = shape log-likelihood + w_ngram x the decoder's language-model score + w_model x the model's whole-word log probability

Fit and judgment (engine-eval `SwipeEvalKt hwsdump`, How-We-Swipe: development users to fit by top-1 on a grid, held-out test users to report;
sentence context = up to six words before the word in its sentence; beam 400 as in the app; 17,057 test swipes of 257 users; differences paired,
95% intervals by a bootstrap over users):

| test users, 17,057 swipes                | today top-1 | model top-1 | diff (95%)        | today top-3 | model top-3 |
|------------------------------------------|-------------|-------------|-------------------|-------------|-------------|
| with the sentence context                | 78.01       | 80.28       | +2.27 (1.93-2.65) | 86.23       | 86.62       |
| no context at all (every swipe)          | 72.77       | 77.34       | +4.57 (4.06-5.06) | 84.56       | 85.65       |
| first word of a sentence (3,998)         | 71.81       | 77.16       | +5.35 (4.33-6.36) | 84.72       | 85.62       |

The model closes 28% of the 8.2-point gap between first choice and top three. Weights: LFM2.5 350M 0.5 / 0.95 (the best development cells lie on a
flat ridge, 0.4-0.6 / 0.9-1.15); SmolLM2 135M Q8_0 0.3 / 1.05 (+2.52 with context); a model outside the table 0.4 / 1.0. Refitting the n-gram weight
alone (no model) gains only +0.5, so the gain is the model's. Eight candidates instead of five add 0.04 points; three lose 0.06. The weights live in
`ModelProfile.swipeNgramWeight/swipeModelWeight` next to the tapped words' weights.

### 9.2 When the model answers: the commit waits briefly, never replaces
A swipe commits at finger-up. Three ways to use an answer that needs a few tens of milliseconds on the phone:
(a) wait for it before committing, (b) commit at once and replace the word when the answer disagrees, (c) only order the strip's alternatives.
(c) leaves first choice where it is (78.01) and gains 0.46 points of top three only. (b) gains what (a) gains but changes the committed word on the
screen after the fact in 5.6% of swipes (956 of 17,057 test swipes change their first word; 284 of those for the worse): a word that jumps after it
appeared is the thing a swipe typist notices most. (a) gains +1.7 points if 78% of answers come in time, +2.1 at 90%, for a delay of the answer's time
on a swipe that already takes several hundred ms. Chosen: (a), with the tapped words' machinery: `SwipeModel` asks the model to evaluate the context
when the swipe starts (lowest priority, while the finger moves), asks about the five words at finger-up (first priority, the cascade's request), and
waits on InputLogicHandler's thread (never the main thread) as long as an `AdaptiveWait` of this device's swipe answers plans, at most 60 ms; a late
answer changes nothing on the screen (timing `swipe_model_late`). In a private field the answer is used but nothing is kept (`Keep`): no timing
entries, and the answer times teach the wait nothing. Timing entries: `swipe_model_used` (n = 1 if the first word changed), `swipe_model_timeout`,
`swipe_model_skipped`, `swipe_model_none`, `swipe_model` (model ms), `swipe_model_late`. Test hook: the system property
`debug.vibeboard.swipe_model_wait_ms` makes every swipe wait up to that long (a slow emulator's answers then count as in time).

### 9.3 Long press or swipe, never both
The user's rule: once a long press has fired on a letter or number key (its popup shows, or its one popup character was typed), the gesture stays a
long press: sliding only selects among the popup's entries and it can never become a word swipe. And the reverse: a finger that went more than half a
key width from where it went down before the long press fired has started a swipe; the long-press timer is canceled and not started again for that
finger, and the word swipe starts as soon as the finger is on another letter key, however slowly it moved (HeliBoard's start needs a fast move first,
which a creeping start never makes: that is how 3 of 400 real swipes became popups). `GestureGuard`, one per PointerTracker. Of the How-We-Swipe test
users' swipes 95.7% are half a key from their start before the 300 ms timeout (median 107 ms); 4.3% get there later and are still decided by the timer.
A finger that leaves a popup after a long press types nothing when it lifts (before, the key under the finger was typed once the popup had gone). The space bar's hold-then-slide cursor control, Backspace's delete swipe, the modifiers and every key with swipe typing off are not guarded and behave as before.

The rule has a price on real traces: 17 of the 400 test-user traces of the emulator check rest on their first key past the timeout (up to 960 ms) before they move. The old build let such a swipe take over from the popup and typed the word; now the popup wins. On the emulator that cost 7 of the 400 words (1.75 points). A longer long-press timeout (the existing setting) would win them back at the price of slower popups; that is the user's choice.

### 9.4 The end on the space bar
A word swipe that runs on to the space bar means the word and then a space. Cutting the points on the bar is not enough: the way down to the bar
crosses the bottom rows. On real test-user traces with a synthetic run-on (the finger keeps its direction a little, then bends down to a random point
on the bar; 2,392 development-user swipes, three run-ons each), first choice: the trace alone 79.9%, with the run-on as it is 15.1% (an earlier run of 2,989 swipes; the "like" -> "lev" of the first emulator test), cut at the bar 26.0%, cut back along the straight way down to the bar 73.1% (tolerance 0.3 key widths; 0.08: 65; 0.15: 67.5; 0.25: 72.8; 0.4: 73.0). Decoding twice (two tolerances) and keeping the more confident answer reached 74.2% for twice the work and was not taken. The cut costs words whose last letter is in the bottom row (54.5% against 70.2% for a cut at the bar; 12% of swipes).
`SwipeEnds` cuts the points on the bar and then, walking back, every point that lies within 0.3 key widths of a straight line from it to the first point on the bar (the finger turns towards the bar at the last letter). The finger must end a quarter of the bar's height or more inside the bar (`SwipeEnds.BAR_DEPTH`): 5 of the 400 real traces end in its top quarter, overshoots of bottom-row letters, and are left alone (cutting them lost 3 words). If nothing decodes from what is left, the trace cut only at the bar is decoded. The commit then adds the one automatic space every swipe gets. A swipe that is all on the space bar gives no word, and a swipe
without a word now commits nothing: before, InputLogicHandler handed the PREVIOUS strip to the commit when a batch had no suggestions, so its first
word was typed.

### 9.5 Backspace, the number row, comma and period
A swipe that starts on Backspace is still a delete swipe. Emulator checks (section 9.6) cover word swipes that cross Backspace, start or end on the
number row, start on the comma key and end on the period key.

### 9.6 On the emulator
Emulator, the 400 real test-user traces of section 8.3 injected with their own timing, model imported: the emulator's model needs about 1.2 s per answer, so with the wait as built (at most 60 ms) no answer comes in time and the order is the decoder's: 283/400 words right. With the test hook forcing every answer in time: 292/400 (16 gained, 7 lost: +2.25 points, as offline). Against phase2a-81 (293/400) the build lost 10: 7 to the long-press rule (above) and 3 bottom-row overshoots that grazed the top of the space bar, which led to the depth rule of 9.4. Finger-up to text without the wait: 81 ms median (82 before). Synthetic swipes that run on to the space bar commit the word and one space; a word swipe that crosses Backspace types its word; a swipe that starts on Backspace still deletes; swipes that start on the number row decode as before. 0 crashes.

### 9.7 A starting swipe against a resting finger at any long-press timeout (branch p2-swipepress)
Section 9.3's test (half a key from the start before the timer fires) assumed the 300 ms default; at a 100 ms timeout most swipes have not got half a key
out yet. Now the decision is taken when the timer fires, at the timeout the user set: the finger rests only if it is less than a fifth of a key
(`SLOP_KEY_WIDTHS`, about Android's 8 dp touch slop) from where it went down and moved slower than 1.5 key widths a second (HeliBoard's own fast-move speed)
over the last 40 ms. A resting finger gets its popup and is a long press for good, as before; any other finger is a swipe starting: no popup opens. Share of
swipes still resting when the timer fires (they become long presses), public test users (18,534) / the emulator's 400 recorded swipes:

| timeout | half a key (9.3) | this criterion |
|---------|------------------|----------------|
| 100 ms  | 55.5 / 52.2 %    | 25.4 / 25.5 %  |
| 150 ms  | 23.1 / 23.8 %    | 10.1 / 10.2 %  |
| 200 ms  | 10.9 / 11.0 %    | 5.4 / 5.2 %    |
| 300 ms  | 4.7 / 4.2 %      | 2.8 / 2.8 %    |

About 20% of these recorded swipes have moved less than 0.05 key after 100 ms: no movement test can tell them from a long press, so at 100 ms they stay
long presses (the user's rule; a keyboard with the same rule and timeout did not lose the user's own swipes).

## 10. Where swipes fail, and a likelihood fitted for ranking (branch p2-swipe2)

Everything here is measured on the public How-We-Swipe traces (section 2) with the users split as before (test 20 %, dev 10 %, fit 70 %, by user):
parameters were fitted on fit users, choices made on dev users, and the numbers below are the held-out test users (17,057 usable swipes),
with 95 % intervals from a bootstrap over users (paired for differences). The decoder runs as in the app: beam 400, the bundled n-gram with the
sentence's earlier words as context, no user lexicon. `engine-eval/tools/swipe-replay.sh` reproduces every table (section 10.6).

### 10.1 The failure table (before)

`hwsclass` dumps one line per swipe: the trace's features, the true word's own scores (shape, n-gram, model) whether or not the search found it,
and the whole shortlist with every score; `classtab` classifies each swipe the decoder gets wrong at top-1:

| class | wrong swipes | of 3,751 |
|---|---|---|
| no word at all (the search's beam emptied, or the trace counts as a tap) | 247 | 6.6 % |
| true word's path cannot be aligned (trace far shorter than the path) | 126 | 3.4 % |
| search fault: not in the shortlist, but the full score would have put it first | 502 | 13.4 % |
| not in the shortlist and the full score would not have put it first (sloppy or partial traces) | 1,137 | 30.3 % |
| ranking: outranked by a word with the same path (to/too, its/it's) | 242 | 6.5 % |
| ranking: true word fits the trace better, the language model preferred the other | 678 | 18.1 % |
| ranking: true word is likelier in context, the shape preferred the other | 504 | 13.4 % |
| ranking: shape and language model both preferred the other | 315 | 8.4 % |

Ranking faults (1,739) are mostly close: the true word is second in 1,094 of them, within 1 nat of the winner in 493; the small model as a
re-ranker (section 9.1) fixes 663 of them. By trace and word (top-1 within the group; all 78.0 %):

| group | swipes | top-1 % |
|---|---|---|
| 2 letters / 3 / 4-5 / 6-8 / 9+ | 2,111 / 2,886 / 5,485 / 4,711 / 1,864 | 87.8 / 79.3 / 77.6 / 74.5 / 74.8 |
| doubled letter (yes / no) | 2,254 / 14,803 | 67.9 / 79.5 |
| path returns to a key (that, eye; yes / no) | 5,092 / 11,965 | 74.7 / 79.4 |
| touch-down on the wrong key: under 1 key away / 1 key or more | 910 / 244 | 68.9 / 21.7 |
| lift-off on the wrong key: under 1 key away / 1 key or more | 3,299 / 1,638 | 78.4 / 51.6 |
| speed quintiles (slowest to fastest; cuts 7.7, 10.5, 13.4, 17.7 keys/s) | 3,412 each | 72.7 / 80.2 / 82.4 / 80.1 / 74.6 |
| trace length / path length quintiles (cuts 1.03, 1.10, 1.16, 1.27) | 3,412 each | 67.8 / 86.0 / 86.5 / 82.6 / 67.1 |
| finger: one thumb / thumbs of both hands / index / other / not stated | 6,732 / 2,159 / 5,334 / 990 / 1,842 | 77.7 / 77.2 / 79.2 / 85.9 / 72.7 |
| touch-down in the left / right edge column | 932 / 1,183 | 78.0 / 71.9 |
| lift-off in the left / right edge column | 208 / 880 | 63.0 / 76.5 |

Outside the table: 6,025 test swipes the data set itself marks as the participant's error (167 of them decode to the prompted word), 1,615 of words
outside the lexicon (884 distinct; at least 249 are contractions prompted without the apostrophe: im, whats, dont, youre, ive, isnt; the rest
mostly company and person names, which only the user lexicon can supply) and 610 single-letter words (taps, section 10.5).

Reading: about half the errors are the shape model's (sloppy, partial and fast traces, and close calls against the language model), a sixth are
the search's, and lift-off a key or more away from the last letter is the largest single trace feature (793 errors, 21 %). One-thumb swipes
are not a class of their own (77.7 against 79.2 for the index finger). A near-exhaustive search (beam 3,000,
prune 20) gains only 1.4 points of top-1 on fit users at 7.5 times the time: most of the "not in the list" class is not a search problem.

### 10.2 What changed

1. **The likelihood's parameters are fitted for ranking** (`shapefit`, SwipeShapeFit.kt). The population fit of section 3 maximizes the
   likelihood of each trace under its own word; the decoder needs the true word to beat its neighbors. Coordinate search on 19,867 fit swipes
   for the most top-1 among the decoder's shortlist (found with beam 1,000, plus the true word, so the search is not part of the fit), with
   the dev users watched. (Maximizing the mean log posterior instead flattens the model, alpha 0.3 and shape sd 1.5 after one round: it buys
   the hopeless swipes at the price of the close ones.) Result, rounded: alpha 0.5 to 0.75, shape sd 0.32 / 0.29 to 0.26 / 0.38 (across /
   along the rows), offset sd 0.12 / 0.16 to 0.09 / 0.14, touch-down sd 0.34 to 0.23, lift-off mean overshoot 0.28 to 0.58 key and sd along
   0.46 to 0.35, stay probability 0.18 to 0.40. The old values remain as `SwipeParams.mlReference()`.
2. **Speed-dependent tolerance**: every local sd (shape, touch-down, lift-off) is multiplied by (speed / 10 keys per second)^0.3, clamped to
   speeds 2.5 to 40 keys/s (`speedExp`, `Resampled.speed`). Fitted with the rest; a fast swipe is allowed to be sloppier, a slow one is held to
   its path.
3. **Stray points**: each trace point is Gaussian around the path with probability 0.99, else uniform over 40 square keys (`tailEps`), so
   one wild point no longer decides the word. The same mixture for the touch-down and lift-off points (`endEps`) was tried and fitted to 0.
4. **A second search pass**: when the first pass finds no word at all, the search runs once more with beam 1,500 and 1.5 x the pruning
   margin (`retryBeam`, `retryMin`). It runs for under 1 % of swipes; 1,500 does as well as 3,000 at half the worst-case time.
5. **The personal fit carries over a difference** (SwipePersonal): kept swipes still give maximum-likelihood estimates, now compared with the
   population's own maximum-likelihood values; a spread becomes the default times (personal / population), a mean the default plus the
   difference, the move probabilities the defaults times their ratios. Without this, 20 kept swipes would pull the ranking-fitted defaults
   back toward the likelihood fit. With defaults equal to the reference the old shrinkage is unchanged.
6. **Model mixture weights** refitted on dev users for the new likelihood (SwipeMix generic weights and the catalog's per-model weights).

### 10.3 Results (test users, top-1 / top-3 %, difference from before with 95 % interval)

| decoder (beam 400, n-gram, no model) | top-1 | top-3 | top-1 difference | top-3 difference | no word |
|---|---|---|---|---|---|
| before | 78.01 | 86.23 | - | - | 247 |
| alpha 0.75 only | 78.64 | 86.34 | +0.63 [0.38, 0.85] | +0.11 [-0.04, 0.22] | 247 |
| second pass only | 78.13 | 86.40 | +0.12 [0.07, 0.18] | +0.17 [0.11, 0.24] | 151 |
| ranking fit of the existing parameters (1) | 79.82 | 87.31 | +1.81 [1.46, 2.15] | +1.07 [0.76, 1.36] | 211 |
| (1) + speed-dependent tolerance (2) | 79.94 | 87.55 | +1.93 [1.55, 2.26] | +1.32 [0.98, 1.63] | 201 |
| (1) + (2) + stray points (3) | 80.11 | 87.59 | +2.10 [1.75, 2.43] | +1.36 [1.04, 1.65] | 203 |
| **all, the new defaults (rounded)** | **80.21** | **87.68** | **+2.20 [1.83, 2.54]** | **+1.45 [1.10, 1.76]** | 139 |
| all, beam 600 (not the app's) | 80.44 | 88.20 | +2.43 [2.04, 2.81] | +1.96 [1.62, 2.30] | 138 |

Each step was positive on dev users before it was looked at on test users (dev: +1.85, +2.14, +2.19, +2.25 for the same rows).
With a model re-ranking the best five (section 9.1, the sentence context given), each with its own weights before and its refitted weights after
(the after rows were dumped with the unrounded fit; rounding moved the no-model numbers by under 0.05):

| model | before top-1 / top-3 | after top-1 / top-3 | top-1 difference | top-3 difference | weights (n-gram, model) before, after |
|---|---|---|---|---|---|
| tt38m, experimental (generic weights) | 80.38 / 86.55 | 82.27 / 88.08 | +1.88 [1.46, 2.26] | +1.52 [1.24, 1.80] | 0.4, 1.0; 0.3, 1.4 |
| LFM2.5 350M | 80.34 / 86.60 | 81.67 / 87.98 | +1.34 [0.93, 1.68] | +1.38 [1.08, 1.66] | 0.5, 0.95; 0.6, 0.8 |
| SmolLM2 135M Q8_0 | 80.50 / 86.57 | 82.18 / 88.08 | +1.68 [1.21, 2.13] | +1.50 [1.17, 1.79] | 0.3, 1.05; 0.4, 1.4 |

The generic weights (SwipeMix, and every catalog model without its own) are the tt38m fit; SmolLM2's fit is nearly the same.

After the change the largest class is still "not in the shortlist and would not win" (1,113 of 3,378 errors), dominated by lift-offs a key or
more from the last letter (794 errors, top-1 51.5 % as before) and touch-downs a key or more from the first (197 errors). These are
partial or offset traces; a lift-off model that lets the finger stop short of the last key, or a second shortlist built from the
touch-down and lift-off keys, would be the next step.

### 10.4 Time

One thread on the 32-vCPU x86-64 evaluation machine, 3,000 dev swipes after 300 warm-up decodes, search + rescoring:
before, median 3.7 ms, 90th percentile 5.9, 99th 7.3, worst 9.4; after, 4.0 / 6.3 / 10.3, worst 30.8 (a swipe that needed the second pass);
after with beam 600, 5.6 / 8.9 / 11.7. The tap decoder runs about 10 to 20 times slower on a recent phone than on such a machine (section 4.6),
so the estimate on the phone is about 40 to 80 ms median (before 37 to 74), 100 to 200 ms at the 99th percentile and up to 0.3 to 0.6 s for the
rare second pass; the language model's call (section 9.2) comes on top as before. Not measured on a phone. The app keeps beam 400.

### 10.5 Taps that start a swipe

Whether a tap can start a swipe is HeliBoard's gesture-start rule (GestureStrokeRecognitionPoints with the default parameters and the
fast-typing cooldown of 500 ms): after a move faster than 1.5 keys/s, a stroke becomes a gesture once it has gone 0.35 key (6 keys, falling
over 450 ms, within 500 ms after the previous tap). `tapreplay` replays it (GestureStartRule, integer arithmetic as on the device) on recorded
traces:

- The How-We-Swipe single-letter words are taps with full traces (2,705 over all users). 2,012 move less than 0.1 key; 113 move a key or more
  (they are small swipes, not taps). Replayed as if no tap came within the cooldown before: 230 would start a swipe, 106 of them among the 113
  small swipes; of the 2,592 that move less than a key, 124 (4.8 %); of the 2,479 that move less than 0.6 key, 33 (1.3 %). 208 of the 230 then
  decode to a word (a wrong word in place of the letter), 22 to nothing (the letter is lost). Inside the cooldown 9 of the 2,592 start (0.35 %).
- How We Type (Jiang et al., CHI 2020; 31,266 taps with timing, no traces) tells how often a tap comes later than the cooldown after the previous
  tap: 15.4 % (32.7 % later than 350 ms).
- Together (15.4 % of taps at 4.8 %, the rest at 0.35 %): about 1.0 % of taps, one in a hundred, would start a swipe if every touch that moves
  less than a key is a tap; about 0.3 %, one in three hundred, if a slide of 0.6 key or more is taken as a meant swipe. Nearly all of them come
  from slow typing (a pause of half a second or more before the tap) with a slide of 0.35 to 1 key.
- Real swipes start as they should: 76,335 of 76,988 (99.2 %); a swipe begun 200 ms after a tap starts in 89.9 % (the cooldown).

What the public data cannot tell: the taps come from a swipe study (people who were also swiping, typing single letters) and How We Type has
no traces, so the slide of a tap during fast typing on this keyboard is unknown; the decoder's export counters (swipe.made and the outcome of
each swiped word, section 8) are the measure once swipe typing is on.

### 10.6 Reproducing

`engine-eval/tools/swipe-replay.sh REPO OUT [MODEL HOST_LIB] [HWT_DIR]` (needs `:engine-eval:installDist` and the data of section 2): dumps
the decoder before (the old values as a parameter file) and after, the failure tables, both side by side with paired intervals, the ranking fit,
and the tap replay. Modes: `hwsclass` (SwipeClassify.kt), `classtab` (SwipeClassTab.kt; `compare=A,B alpha2=0.75` for decoders with another
alpha, `csys=ngram+model wn= wm= wn2= wm2=` for the model mixture, `fit=1` for the per-swipe alpha and mixture weight fits), `shapefit`,
`tapreplay` (SwipeTapReplay.kt).

## 11. Learning on a par with taps (branch swipe-parity, rule version 31, export schema 48)

What tapped words learned and swiped words did not, what was done about it, and what was left out on evidence.

### 11.1 The user's own words rank swipes

Until now the decoder ranked with the n-gram alone; the personal store reached swipes only as a trie of words outside the lexicon. The language model
is now the tapped words' `PersonalLm` (an instance of its own, same gating: `VbPersonal.modelForUse`). In the model's mixture (`SwipeMix`) the part the
user's words add (`logLm - logLmBase`) has its own weight, `USER_WEIGHT` = `CascadeRule.MIX_USER` (0.5): **taken from the taps, not fitted for swipes**
(refitted in section 12.5: 1.1).

Measured (`swipewriters`, SwipeWriterEval.kt): the 29 public writers of engine-decoder.md (IRC 2012, 15,000 words or more); the store learns the words before
word 10,000, the next 1,500 are swiped. 72 to 74 % of the swipes are real How-We-Swipe traces of the same word by a random test participant, the rest are
simulated. Both systems have the user-word trie; beam 400, no model; 95 % interval over writers.

| words learned | swipes | n-gram top-1 | personal top-1 | difference | top-3 difference | fixed / broken | writers better / worse |
|---|---|---|---|---|---|---|---|
| 100 | 38,654 | 83.31 | 83.35 | +0.03 [0.01, 0.06] | +0.00 | 24 / 11 | 11 / 3 |
| 1,000 | 38,832 | 83.10 | 83.35 | +0.25 [0.16, 0.35] | +0.07 | 202 / 105 | 23 / 3 |
| 10,000 | 39,287 | 83.08 | 83.82 | +0.74 [0.62, 0.86] | +0.22 | 482 / 191 | 29 / 0 |

The trace and the writer are different people, and chat text is not a phone's text.

### 11.2 The personal shape fit did not help; its reference was wrong

Section 4.5 measured `SwipeFit` (several rounds, per-key offsets). The app runs `SwipePersonal` (one step on the sums), which nothing had measured
(`hwspersonal`, SwipePersonalEval.kt, does, under the app's rule of which swipes are kept). It compared a user with `mlReference`, estimated under another alignment
and from every swipe, kept or not; under the app's own alignment the population's shape sd is 0.18, not 0.32, its touch-down sd 0.24, not 0.34. So an
average user looked far tighter than average and everybody's tolerances were narrowed. Changes: the reference is `appReference` (fit users, the app's
sums); sums are computed under the defaults, not under the personal parameters they produce. Held-out test users, n-gram, beam 400, against no fit:

| fit | 20 swipes (186 users) top-1 / top-3 | half of the user's swipes (197 users) top-1 / top-3 |
|---|---|---|
| before | -0.24 [-0.63, 0.21] / -0.03 [-0.23, 0.19] | -0.37 [-0.88, 0.18] / -0.16 [-0.43, 0.16] |
| shipped now | +0.13 [-0.22, 0.52] / +0.24 [0.03, 0.50] | +0.11 [-0.23, 0.54] / +0.22 [-0.04, 0.53] |
| now, and per-key offsets | +0.29 [-0.10, 0.72] / +0.24 [-0.01, 0.53] | +0.26 [-0.13, 0.68] / +0.31 [0.02, 0.62] |

So the fit no longer hurts and helps the strip a little; on this data it is not a top-1 gain, whatever section 4.5's numbers suggest. Per-key offsets add
nothing reliable (on dev users their top-3 is worse), and they are the one statistic that would tell which keys a word used: **not collected**. A one-thumb shape
model was already measured and dropped (engine-decoder.md, section 89). `appReference` must be estimated again when the defaults change (`hwspersonal` prints it).

### 11.3 What a swipe teaches, and when

- **Fading.** `SwipeSums.faded`: a week's swipes weigh 0.5^(age / 4), age in weeks with data; N becomes the effective number of swipes, so the shrinkage
  knows how much evidence is left. Four weeks is a round value (no public data follows one swiper over weeks).
- **Two more words.** A kept swipe teaches (and writes its row) once two more words were committed, as a tapped word's labels wait; the field's end, a
  hidden keyboard or an emptied field (a send) decide at once. Before, the next key decided, a later fix by hand changed nothing, and the last swipe before an
  app's own Send button was lost. Any other cursor move drops the swipe whose fate is unknown.
- **Corrections.** A swiped word changed by hand within those two words (outcome 6), or deleted and typed or swiped again, teaches its trace for the word
  that came in its place, if the search had found that word for the trace and the new word is kept; otherwise nothing (section 13 replaces this condition). On the public data this is
  neither better nor worse than kept swipes alone (`corr` against `kept`).
- **Capitals.** A word swiped with Shift (not at a sentence start, not with an automatic capital) is an observation of the learned capitals once it is
  kept; a swipe without Shift is none.
- **Word memory.** Going back to a swiped word shows the words its strip had (words only; the trace is not kept).
- **Privacy.** A trace stays in memory for up to two more words of the same field. Whether it may teach is checked at the swipe, when it is decided and when
  the sums land (`Keep` tickets); a waiting swipe of a field that becomes private is dropped.

Not on a par here: per-key geometry and tap-learned offsets (11.2, 12.1), learned corrections and the learned mixture weights (section 12).

## 12. What typing knows that swiping can use; learned corrections and weights for swipes (rule version 32)

Data: the 29 public writers of section 11.1 (14 to choose on, 15 held out; traces of the How-We-Swipe fit users for the former, of its test users for the
latter), the project's model vibeboard-tt38m, and How-We-Swipe itself. Dumps: `swipefeat`, analyses: `swipelab`, `swipehints`, `taptransfer` (12.6).

### 12.1 Where the taps land: not useful

How-We-Swipe has taps and swipes of the same people: its single-letter words (2 or 3 per person; 416 fit users with two or more). A person's mean tap offset does go with their swipes' touch-down
(r = 0.36 across, 0.43 along y; the swipes' own split-half correlation is 0.66 and 0.81) and less with the whole trace (0.32, 0.20). But shifting the swipe's offset means
by what the taps predict changes nothing on held-out users (116 users, 5,693 swipes: top-1 +0.07 [-0.07, 0.21], top-3 +0.02 [-0.13, 0.16]), and even the
user's own other swipes, the most any knowledge of the offset can give, do no more (+0.11 [-0.14, 0.42], +0.18 [-0.09, 0.47]). The likelihood integrates a
per-swipe offset out already. Not built. Posture: no thumb model (engine-decoder.md, section 89). A tap's timing and the learned key decision have no counterpart.

### 12.2 The words the user writes: hints

The search does not propose the right word for 8 to 9 % of these swipes; no ranking can repair that. `SwipeDecoder.withHints` scores words the search did not
find if the user's own writing names them: the store's known continuations of the context (15) and its 2,000 most frequent words. Cheap tests first (first and last keys near the trace's ends, a path about as
long as the trace), then the full shape score, at most 8 words within 12 nats of the best. Held-out writers (store of 10,000 words, no model, personal ranking on):

| candidates added | top-1 | fixed / broken | top-3 | time (desktop, the decode itself 8 to 13 ms) |
|---|---|---|---|---|
| continuations | +0.22 [0.15, 0.31] | 24 / 0 | +0.26 | 0.1 ms |
| **and the 2,000 most frequent words** | **+1.72 [1.45, 2.00]** | 189 / 4 | +2.13 | 1 to 2 ms |

On the other 14 writers (for choosing): 200 words +0.67, 500 +1.05, 2,000 +1.46; with a store of only 1,000 words +0.43; the n-gram's followers add 0.05 and are left out. With the model re-ranking
(200 words, followers included) +1.09 [0.91, 1.26] held out. **Control:** part of this is the search losing common words, whoever writes them: the lexicon's commonest 1,000 / 5,000 / 20,000 words as hints give +0.37 /
+0.57 / +1.12 at 1.6 / 8 / 32 ms, and beams of 800 / 1,600 alone reach +1.0 / +1.6 over beam 400 at 7 / 15 ms more. The user's own words are the cheap way there.
Used only where the store may be used (`VbPersonal.modelForUse`); the list is read at idle moments, in memory only, and dropped when words are forgotten.

### 12.3 Learned corrections

A swipe that comes out as A and that the user replaces by B (a strip pick; deleted and typed or swiped again; changed within the window of 11.3), B being among the swipe's own candidates,
is one correction of the pair A, B; a swipe left as A is one against it. Counts, fading, thresholds and the undo are the typed pairs' (`CorrectionModel`), kept
apart from them (line "S" of the same store): offered third in the strip, then put in A's place. Blocked and protected words hold for both. In order, held-out
writers, 81,402 swipes, errors noticed with probability q:

| q | automatic: top-1 | fixed / broken | with the strip: top-3 |
|---|---|---|---|
| 0.9 | +0.21 [0.12, 0.31] | 200 / 31 | +0.19 [0.13, 0.26] |
| 0.4 | +0.02 [0.00, 0.05] | 26 / 9 | +0.12 [0.07, 0.18] |

(For choosing: +0.05 and 0.00.) A prior from the pair's log odds instead of the rule did less. The errors of one real swiper repeat more than these, whose every trace is
another person's, so the numbers are a lower bound. The typed strings' pairs are not used for swipes: "its" corrected to "it's" says how the user taps, not what a swipe of that path means.

### 12.4 Learned mixture weights

`SwipeLearner`: the taps' learner without a typed string, for the weights of the n-gram and the user's words against the shape (and of the model, kept per model).
Learns in the background, acts with "Use learned decision weights" (off by default), erased with "Reset learned weights". After 2,000 swipes against the defaults, no model:

| swiper | q = 0.9 | q = 0.4 |
|---|---|---|
| real traces, held-out writers | +0.09 [-0.01, 0.19] | +0.07 [-0.02, 0.16] |
| simulated, noise 0.7 / 1.5 | +0.14 / +0.12 | +0.09 / +0.03 |
| simulated, noise 2.0 (sloppy) | +0.67 [0.56, 0.78] | +0.21 [0.15, 0.27] |

With the model nothing was gained (choosing writers -0.27 [-0.42, -0.15], held out +0.05 [-0.13, 0.21] with the same settings), so there the learner has the taps' caution (a prior worth 1,600
swipes, 100 noticed errors), a band of 0.7 to 1.4 and small steps: it moved nothing in the 2,000 swipes per writer of the dump. Not shown to help.

### 12.5 The weight of the user's own words with a model

`USER_WEIGHT` 1.1 (was 0.5, the taps'): held-out writers +0.20 [0.02, 0.40] top-1, +0.09 [0.05, 0.13] top-3. A joint refit of all three (n-gram 0.45, model 1.2) was no better there and
worse on How-We-Swipe's sentences (-0.18 [-0.36, -0.02], 17,057 swipes), so the n-gram and model weights stay. One model only (tt38m).

### 12.6 Reproducing

`taptransfer`; `swipehints writers=DIR only=odd|even split=fit|test top=2000 sets=p,pt`; `swipefeat writers=DIR only= split= [model=1] [noise=X] out=FILE`, then
`swipelab part=mix|extra|learn|pairs dev=FILE test=FILE`. DIR: one text file of messages per writer (engine-decoder.md). The held-out numbers come from text and traces of different people; nothing here was tried on a phone.

## 13. A swipe that is deleted and typed by taps is evidence for the typed word

Section 11.3 accepted the word that came in a swipe's place only if the search had found it, so the swipes that say most (the search missed the word, no dictionary has the name) taught
nothing. Now the trace decides: its shape score for the word is within `EVIDENCE_MARGIN` = 12 nats of the best candidate's, found or not, in a dictionary or not. `swipeevidence`, the swipes whose
first word is wrong (How-We-Swipe test users, 3,237; dev users alike), accepted in %:

| word that came in its place | listed (before) | within 12 nats |
|---|---|---|
| the word that was meant | 49.5 | **62.8** |
| the word that was meant, where the search had missed it | 0.0 | **40.7** |
| another word, drawn by frequency | 0.1 | 0.0 |
| another word of the same first letter | 1.4 | 0.5 |
| a likely next word of the sentence (a change of mind) | 0.5 | 0.1 |

- **Attempts.** Up to three swipes deleted in a row are held; each whose trace fits the word that stands in the end teaches it (swipe, Backspace, swipe, Backspace, typed). The typed word itself
  waits for two more words; changed by hand before that, the traces are judged by what it was changed into.
- **What it teaches.** The shape sums (11.2), the learned corrections (12.3; a pair's word is also a hint from then on, since what the search missed once it may miss again), the mixture's learner only where the word is among the
  decoder's best five (a wider set was worse on real traces: +0.07 to -0.02 on the writers for choosing), and the personal store: a word no dictionary knows that was kept once
  counts one more use, so that it is known, and can be swiped, at once. Not a string that looks like a slip (`SlipEvidence`).
- **Effect on the shape fit** (test users, half of their swipes, against no fit): +0.24 [-0.11, 0.64] top-1 and +0.27 [-0.02, 0.61] top-3, with the list's rule +0.11 [-0.25, 0.54] and +0.22 [-0.05, 0.52]. Within the noise.
- **Not evidence:** another word (the trace does not fit it), a swipe that gave no word at all (there is no best candidate to compare with), hyphenated words and words of one key, anything after the cursor moved or the field ended, private fields.

