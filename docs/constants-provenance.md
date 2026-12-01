# Where the numbers come from

Vibeboard's rule for numbers in the code: a constant, default or bound is justified by public data, by geometry or a derivation, by a
simulation on public text, or it is a stated assumption or design choice. What is specific to one person (where they land on a key, how often
they slip, how their landing drifts) is learned on their phone from that phone's own counters and stays there; the constants below are only
where that learning starts.

This file is a registry: `PrivateDataGuardTest` reads every `const val` of the files listed here and fails when one is missing, when its value
here differs from the code, or when its class or source is empty. A new constant in these files therefore needs a row that says where it comes
from.

Classes: **public** (a public dataset, named), **geometry** (key geometry, or derived from other constants), **simulation** (chosen on the
simulation of section 4 of docs/engine-decoder.md: public text, simulated typists), **assumption** (a round value chosen without data, said so),
**design** (what a mode is meant to do), **heliboard** (inherited).

Public data cited: How We Type (Jiang et al., CHI 2020; mobile typing log of 30 people in two postures; used for research only, not
redistributed here), the evaluation's public text (OpenAssistant oasst1 and Anthropic hh-rlhf human turns; docs/engine-decoder.md section 4).

## ShadowTouch.kt (the decoder's touch model)

| constant | value | class | source |
|---|---|---|---|
| ShadowTouch.MIN_LETTER_TAPS | 300.0 | assumption | enough labeled letter taps for a per-key fit (round) |
| ShadowTouch.DEFAULT_SD | 0.30 | assumption | a third of a key; How We Type spread about the printed centers without a person's own offsets: 0.26 across, 0.28 up/down |
| ShadowTouch.TAIL_WEIGHT | TapFieldParams.TOUCH_TAIL_WEIGHT | public | How We Type letter taps: narrow + wide mixture, decision log-loss (docs section "Constants from public data") |
| ShadowTouch.TAIL_SCALE | TapFieldParams.TOUCH_TAIL_SCALE | public | as TAIL_WEIGHT |
| ShadowTouch.SLIP | 0.01 | simulation | public text, typists with and without slips (section "Slips"); How We Type: at most 1.5 % of letter taps land in another letter's central half (an upper bound: labels by alignment) |
| ShadowTouch.SLIP_PRIOR_TAPS | 3000.0 | assumption | weight of the generic share against the device's own count |
| ShadowTouch.AVG_LETTERS | 4.8 | public | letters per word of the public text (4.82) |
| ShadowTouch.AVG_DOUBLES | 0.09 | public | doubled-letter positions per word of the public text (0.093) |

## TapField.kt (the key decision's shapes)

| constant | value | class | source |
|---|---|---|---|
| TapFieldParams.BALANCED_CORE | 0.4 | design | Balanced: the context term fades in from 40 % of the way from a key's center to its edge |
| TapFieldParams.BALANCED_TAPER_END | 0.6 | design | ... and is fully in at 60 % |
| TapFieldParams.BALANCED_CAP | 6.0 | simulation | public text with a typist of the How We Type touch shape: about 1.3 fewer wrong keys per 1,000 taps than 5, every center and area kept (section 113) |
| TapFieldParams.DIGITS_BY_TOUCH | true | design | the key prior has no reliable information about digits (only the flat share of an unknown word): the choice between a digit and another key uses the touch term and at most DIGIT_LEAD of context (section 120) |
| TapFieldParams.DIGIT_LEAD | 2.0 | public | How We Type typists (top-row residuals for digit taps: the public data has no digit taps) on public text: digits decided as a letter 65 to 24 per 1,000 at the learned width, letters 26.9 to 28.0; every digit keeps at least 87 % of its cell at weights 0.5 to 2.0 (section 120) |
| TapFieldParams.FREE_REST_LIMITS | true | design | a word-start prior is broad: Free uses Balanced's cap and core until a key of the word is pressed (section 120) |
| TapFieldParams.FREE_SOFT_REACH | 0.25 | geometry | Free's reach penalty in key pitches: half a pitch past one pitch costs 2 nats |
| TapFieldParams.SOFT_MAX | 40.0 | assumption | numerical bound: a key this far beyond the reach is not looked at |
| TapFieldParams.TOUCH_TAIL_WEIGHT | 0.04 | public | How We Type letter taps (4 % x 4 against 4 % x 3, x 5, x 8: section 102) |
| TapFieldParams.TOUCH_TAIL_SCALE | 4.0 | public | as TOUCH_TAIL_WEIGHT |
| TapFieldParams.MAX_TAIL_WEIGHT | 0.2 | assumption | bound of the option |
| TapFieldParams.MAX_SLIP | 0.015 | geometry | the largest slip share that keeps every key's center against the widest gap of Free (section "Slips") |
| TapField.KEEP | Int.MIN_VALUE | design | sentinel: a function key keeps the touch |
| TapField.TOPOLOGIES | 4 | assumption | cache size: the neighbor topologies and slip-neighbor lists kept (one per reach and layout in use; the comparison of key-target modes builds every mode in turn) |
| PunctuationPrior.BASE | 0.01 | assumption | generic prior of a punctuation key |

## FunctionKeys.kt (key targets over the function keys)

| constant | value | class | source |
|---|---|---|---|
| FunctionKeys.SHARE_WEIGHT | 300.0 | assumption | pseudo-presses of the starting share of a function key (round; a few days of typing outweigh it) |
| FunctionKeys.BIAS_WEIGHT | 4.0 | assumption | pseudo-slips of the starting correction (round: a handful of slips moves it) |
| FunctionKeys.BIAS_MIN | -2.0 | assumption | bound of the learned correction (nats, about 1 to 7) |
| FunctionKeys.BIAS_MAX | 2.0 | assumption | bound of the learned correction (nats, about 7 to 1) |
| FunctionKeys.MAX_LEAD | 2.0 | simulation | Gaussian taps with a tail at synthetic keys, leads 2, 3 and 4 compared (docs/engine-decoder.md section 128); as DIGIT_LEAD |
| FunctionKeys.MIN_SHARE | 1e-4 | design | the floor of the probabilities inside the context term ([TapFieldParams.minProb]) |

## SpaceEdge.kt (the space bar's learned edge)

| constant | value | class | source |
|---|---|---|---|
| SpaceParams.MAX_SHIFT_P | 0.30 | design | the edge moves at most 0.3 key into the letter row |
| SpaceParams.MIN_SPACE_TAPS | 150.0 | assumption | data needed before any move |
| SpaceParams.MIN_LETTER_TAPS | 60.0 | assumption | data needed before any move |
| SpaceParams.MIN_KEY_TAPS | 8.0 | assumption | data needed for one letter's move |
| SpaceParams.TAIL_K | 4.5 | assumption | generous guard ("cautious"); How We Type: 0.04 % of bottom-row letter taps beyond 4.5 spreads |
| SpaceParams.TAIL_K_BOLD | 2.0 | public | How We Type bottom-row letter taps beyond 2 own spreads: 2.1 % (normal: 2.3 %) |
| SpaceParams.MIN_COLUMN_SPACE_TAPS | 5.0 | assumption | nothing to win in a column with fewer expected Space taps |
| SpaceEdgeMode.DEFAULT_PREF | "bold" | design | the default setting |

## HitOffsets.kt (learned key centers)

| constant | value | class | source |
|---|---|---|---|
| OffsetBuilder.KEY_PRIOR | 8.0 | assumption | shrinkage of a key's offset toward its group, in taps |
| OffsetBuilder.GROUP_PRIOR | 20.0 | assumption | shrinkage of a group's offset toward zero, in taps |
| OffsetBuilder.CENTRE_TOLERANCE_PX | 2f | geometry | pixel tolerance of a stored layout |
| OffsetBuilder.SIZE_TOLERANCE_PX | 3f | geometry | pixel tolerance of a stored layout |
| OffsetBuilder.SCALAR_TOLERANCE_PX | 0.5f | geometry | pixel tolerance of a stored layout |
| OffsetBuilder.HALF_LIFE_WEEKS | 1.0 | assumption | how fast older weeks fade; no public data follows one person over weeks |

## LiveParams.kt (the live decision's options)

| constant | value | class | source |
|---|---|---|---|
| LiveParams.ALPHA | 1.6 | simulation | section 5.3 |
| LiveParams.MARGIN | 3.0 | simulation | section 5.3 |
| LiveParams.MARGIN_NGRAM | 3.5 | simulation | section 11.2 |
| LiveParams.APOSTROPHE_MARGIN | 2.0 | simulation | section 5.3 |
| LiveParams.UNKNOWN_MARGIN_NGRAM | 2.0 | simulation | section 21 |
| LiveParams.BEAM | 32 | simulation | section 5.5 |
| LiveParams.SPELLING_RATE | 0.03 | simulation | spelling channel sections; public misspelling lists |
| LiveParams.SHORT_UNKNOWN_BONUS | 2.5 | simulation | section 14 |
| LiveParams.SHORT_UNKNOWN_MAX_LEN | 3 | simulation | section 14 |
| LiveParams.CHAT_LETTER_BONUS | 4.0 | simulation | section "Short words" |
| LiveParams.P_OMIT_HYPHEN | 0.2 | simulation | section "Hyphens" |
| LiveParams.P_STRAY_SPACE | 0.001 | assumption | generic round value (section "Stray spaces") |
| LiveParams.JOIN_MARGIN | 4.0 | simulation | public typists (How We Type per-typist simulation, 40 training / 20 held-out typists), section "The constants against public typists"; earlier 5 (section "Stray spaces") |
| LiveParams.P_DOUBLE_SPACE | 0.0005 | assumption | generic round value (double-space period) |
| LiveParams.END_MARGIN | 4.0 | simulation | rule 21 |
| LiveParams.P_BKSP_LETTER | 0.9 | assumption | round value (section "A Backspace tap read as a missed letter") |

## KeyPriors.kt (key decisions: context weights, caps, preferences)

| constant | value | class | source |
|---|---|---|---|
| KeyPriors.PREF | "vb_key_priors" | design | preference key of the earlier on/off switch (true means Protected, false Off, until the Key targets setting has been chosen) |
| KeyPriors.DEFAULT | false | design | switch default of the earlier on/off switch |
| KeyPriors.MODE_PREF | "vb_key_targets" | design | preference key of the "Key targets" setting (off, protected, balanced or free) |
| KeyPriors.LABELS_PROTECTED_PREF | "vb_key_labels_protected" | design | preference key of "Move key labels" in Protected |
| KeyPriors.LABELS_FREE_PREF | "vb_key_labels_free" | design | preference key of "Move key labels" in Free (Balanced follows it) |
| KeyPriors.LABELS_PROTECTED_DEFAULT | true | design | switch default: labels move in Protected |
| KeyPriors.LABELS_FREE_DEFAULT | true | design | switch default: labels move in Free and Balanced |
| KeyPriors.PAUSE_KEY_PREF | "vb_key_targets_pause_button" | design | preference key of the setting that shows a button to hold the key targets still |
| KeyPriors.PAUSE_KEY_DEFAULT | false | design | switch default: the pause button is hidden |
| KeyPriors.PREF_TOUCH_TAIL | "vb_touch_tail" | design | preference key of the touch term with a tail |
| KeyPriors.DEFAULT_TOUCH_TAIL | false | design | switch default: the touch term with a tail is off (on in generations 1 to 3; docs/engine-decoder.md "A touch term with a tail" and section 123) |
| KeyPriors.PREF_NUMBER_ROW_TOUCH | "vb_number_row_by_touch" | design | preference key of the comparison aid "Number row decided by touch" (docs/engine-decoder.md section 123) |
| KeyPriors.DEFAULT_NUMBER_ROW_TOUCH | TapFieldParams.DIGITS_BY_TOUCH | design | switch default: on, the number row is decided by touch (the rule since 0.3.1-rc4) |
| KeyPriors.PREF_FREE_REST_LIMITS | "vb_free_rest_limits" | design | preference key of the comparison aid "Free: Balanced's limits until a word's first key" |
| KeyPriors.DEFAULT_FREE_REST_LIMITS | false | design | switch default: off, Free has no limits at a word start (before 0.3.1-rc4; a correction, docs/engine-decoder.md section 123) |
| KeyPriors.GAMMA_TAIL_PROTECTED | 0.75 | public | How We Type per-typist simulation, 40 training / 20 held-out typists (docs/engine-decoder.md "The constants against public typists") |
| KeyPriors.GAMMA_TAIL_BALANCED | 1.0 | public | How We Type per-typist simulation, 40 training / 20 held-out typists (docs/engine-decoder.md "The constants against public typists") |
| KeyPriors.GAMMA_TAIL_FREE | 1.0 | public | How We Type per-typist simulation, 40 training / 20 held-out typists (docs/engine-decoder.md "The constants against public typists") |
| KeyPriors.GAMMA | 0.5 | simulation | public text, simulated typists (docs/engine-decoder.md section 20): the weight of the rule before the decision function (KeyPriors.RULE, KeyTargetShadow's comparison); the plain touch term's common start until 0.3.2 |
| KeyPriors.GAMMA_PLAIN_PROTECTED | 0.75 | public | How We Type per-typist simulation, 40 training / 20 held-out typists, the plain touch term: fewest wrong letter keys; held out -0.60 per 1,000 against 0.5 (docs/engine-decoder.md "The constants against public typists"; at rest: section 127) |
| KeyPriors.GAMMA_PLAIN_BALANCED | 0.55 | public | as GAMMA_PLAIN_PROTECTED: the fit for Balanced (cap 6) is 1.0 (held out -5.3 per 1,000 against 0.5); 0.55 is the largest value with which every point of the empty-field tap test (center and 0.3 key around every digit and q, z, x) gets its printed key (docs section 127) |
| KeyPriors.GAMMA_PLAIN_FREE | 0.55 | public | as GAMMA_PLAIN_BALANCED: the fit for Free is 1.25 (held out -7.7 per 1,000 against 0.5); 0.55 for the empty-field tap test (and from 0.9 up the labels move without a context: KeyTargetModesTest) |
| KeyPriors.CAP_NATS | 3.0 | simulation | public text, simulated typists: the same sweep (docs/engine-decoder.md section 20) |
| KeyPriors.CORE | 0.5 | simulation | public text, simulated typists: the same sweep (docs/engine-decoder.md section 20); the core of a key's cell |
| KeyPriors.UNKNOWN_FLOOR | 0.05 | simulation | public text, simulated typists: the same sweep (docs/engine-decoder.md section 20); floor for a letter the model does not know |
| KeyPriors.REACH | 1.0 | geometry | one letter pitch: the prior may only choose a key whose cell is that close to the touch (docs/engine-decoder.md section 34) |
| KeyPriors.YIELD_REPAIR_MS | 15L | assumption | how long the missing-space repair waits at most for a due prior (milliseconds); a round value for thread scheduling, no data |
| KeyPriors.KEEP | 12 | assumption | number of priors kept for states that may recur or were computed ahead; a round value for the cache, no data |
| KeyPriors.AHEAD_QUEUE | 3 | assumption | number of computations ahead waiting at most; a round value for the queue, no data |
| KeyPriors.THREAD | "vb-key-prior" | design | name of the prior's worker thread |
| KeyPriors.KNOB_FILE | "vb_debug_prior" | design | name of the debug knob file (tests and comparisons only) |
| KeyPriors.AHEAD_ID | -1L | design | sentinel id for a computation ahead |
| KeyPriors.URL_PREF | "vb_offsets_in_url_fields" | design | preference key of "Use my key centers in address fields" |
| KeyPriors.URL_DEFAULT | true | design | switch default: the learned centers are used in web-address fields |
| KeyPriors.URL_MOVE_PREF | "vb_move_keys_in_url_fields" | design | preference key of "Move keys in address fields" |
| KeyPriors.URL_MOVE_DEFAULT | false | design | switch default: off, an address field keeps static learned centers until the user turns movement on |
| KeyPriors.WHY_NONE | 0 | design | counter code (prior.why.NAME): no reason, the prior was ready |
| KeyPriors.WHY_RUNNING | 1 | design | counter code: the job for the state was computing |
| KeyPriors.WHY_QUEUED | 2 | design | counter code: the state was requested, its job had not started |
| KeyPriors.WHY_SUPERSEDED | 3 | design | counter code: the thread was still busy with the job of a replaced state |
| KeyPriors.WHY_LOCK | 4 | design | counter code: the job waited for the decoder, busy with other work |
| KeyPriors.WHY_REBUILD | 5 | design | counter code: the decoder or the lexicon was being built |
| KeyPriors.WHY_FIELD | 6 | design | counter code: the first tap in a field |
| KeyPriors.WHY_MOVED | 7 | design | counter code: the cursor moved or the context changed outside typing |
| KeyPriors.WHY_NO_TAPS | 8 | design | counter code: no prior possible for the state (unknown word, no taps, taps of several layouts) |
| KeyPriors.WHY_FAILED | 9 | design | counter code: the job failed |
| KeyPriors.WHY_ROLLOVER | 10 | design | counter code: a second finger went down while the first was down, and nothing was computed ahead |
| KeyPriors.WHY_GEOMETRY | 11 | design | counter code: the prior of the state was for another layout |
| KeyPriors.WHY_BEHIND_AHEAD | 12 | design | counter code: the thread was busy computing ahead for another state |
| KeyPriors.CAUSE_OTHER | 0 | design | counter code (prior.ws.cause.NAME): any other cause of a word-start state |
| KeyPriors.CAUSE_SPACE | 1 | design | counter code: a plain Space after a word |
| KeyPriors.CAUSE_SPACE_CORRECTED | 2 | design | counter code: a Space that changed the word (an autocorrection) |
| KeyPriors.CAUSE_PUNCT | 3 | design | counter code: a punctuation mark committed the word |
| KeyPriors.CAUSE_ENTER | 4 | design | counter code: Enter |
| KeyPriors.CAUSE_BACKSPACE | 5 | design | counter code: Backspace |
| KeyPriors.CAUSE_PICK | 6 | design | counter code: a suggestion was picked |
| KeyPriors.CAUSE_FIELD | 7 | design | counter code: a field started or the keyboard was shown |
| KeyPriors.CAUSE_MOVED | 8 | design | counter code: the cursor moved or a word was re-opened |
| KeyPriors.DOWN_MAX_MS | 1500L | assumption | how long a computation ahead for a finger that is down stays valid (milliseconds); a round bound on a cache entry, no data |
| KeyPriors.NOT_IN_PLAY | 0 | design | outcome code for the collector: the prior was not in play |
| KeyPriors.NOT_READY | 1 | design | outcome code: in play but not ready (late or missing) |
| KeyPriors.READY_SAME | 2 | design | outcome code: ready and the key unchanged |
| KeyPriors.READY_CHANGED | 3 | design | outcome code: ready and it changed the key |

## AcronymLike.kt (acronym-like words: the context factor and the decoder's limit)

| constant | value | class | source |
|---|---|---|---|
| AcronymLike.CONTEXT_FACTOR | 0.25 | design | the context weight in an acronym-like word is a quarter of the mode's: a sure wrong prediction (11 nats at weight 1.2 in Free) falls below the touch evidence of a clean tap (about 5 nats at the generic width) and keeps a small say at a border; no data of anyone's typing can choose it (docs section 125) |
| AcronymLike.MIN_CAPITALS | 2 | design | two capitals typed with Shift: one capital is a name's initial or I (docs section 125) |
| AcronymLike.MIN_LEARNED_PREFIX | 2 | assumption | two letters of a learned all-capitals word before its start counts, so that a single first letter does not change every word that begins with it |
| AcronymLike.FAR_NATS_PER_LETTER | -2.0 | geometry | the touch density per tap at the generic width 0.23 key pitches is about +1.1 nats at a key's middle and -2.0 nats at 0.57 pitch: on average a tap at the edge of its key |
