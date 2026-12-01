# Vibeboard collected data: export schema (schema 36)

The export ("Export logs") and the encrypted store on the device use the same JSON document, written by
`dev.vibeboard.collect.CollectCodec`. The export is gzip-compressed. It contains **numbers and key names only**: no typed
text, no words, no raw touch sequences, no timestamps finer than a day number, no absolute model scores (the tuning and timing logs are an ordered record of word shapes, see "Schema 10" in the tuning section) (the only strings are key names, counter
names, stage names, layout names and the device description).

All statistics are additive (counts and sums), so documents from several installations or periods can be merged by
adding the matching rows. Rows are arrays of numbers, column names are given by the `*_fields` arrays in the document.
Booleans are 0/1.

## Conventions

* **P** (pitch) = width of one letter-key cell in px of the profile (portrait QWERTY: keyboard width / 10). All offsets are
  in units of P, for both axes. Key center = center of the key's full cell. Coordinates are keyboard-view pixels as
  delivered by the touch event, before any key-detection correction.
* **side**: L if x < keyboard width / 2, else R. Index 0 = L, 1 = R.
* **week**: ISO 8601 week as `year*100 + week` (e.g. 202647), from the device's local date at the time of the word.
* **day**: days since 1970-01-01 (local).
* **key codes**: letters are the lower-case Unicode code point, number-row keys their digit's code point (`48`..`57`); `32` space, `39` apostrophe, `44` comma, `46` period;
  `-1` backspace, `-2` enter (also the Shift+Enter key that the action key becomes on the manually shifted page of a multi-line field: same key, same cell), `-3` shift, `-4` symbols (123), `-9` other key. The top-level `keys` object maps every code
  that occurs to its name.
* **tier** (index): 0 `plain`, 1 `auto`, 2 `pick`, 3 `gold`. How trustworthy the label (the key the user was aiming at) is:
  * `plain`: the word in the text equals what was typed (ignoring case): label = pressed key. Also all non-letter keys.
  * `auto`: an autocorrection changed the typed word and the user kept it; taps aligned to the corrected word.
  * `pick`: the user picked a suggestion that completes the typed prefix; typed taps are labeled from that prefix.
  * `gold`: explicit evidence: the user picked a suggestion that corrected the whole word; reverted an autocorrection
    (labels are the typed keys); backspaced into a committed word and retyped it as a different word (original taps
    aligned to it); or backspaced a letter and typed a neighboring key at the same position.
* **ctx** (index): 0 `first` (no tap in the previous 1500 ms), 1 `same` (previous tap on the same side), 2 `other`.
* **speed bin**: time from the previous tap's down to this tap's down: 0 <100 ms, 1 <170, 2 <260, 3 <400, 4 <=1500;
  `-1` for ctx `first`.
* A tap is labeled only once its word is final (two further words committed, field left, keyboard hidden, cursor moved
  by the user, or 30 s idle).
* **Never collected**: password fields (every variation, also on a locked device: nothing at all is recorded there, not even a count, no timing, no trace line), fields with no-personalized-learning, fields that ask for no suggestions, incognito mode,
  email-address and URI fields, the app's own fields, a locked device. Private fields (no-personalized-learning, no suggestions
  asked for, incognito; engine-decoder.md section 43) follow the composing word in memory for the typing machinery and keep nothing,
  not even a count. Words typed in the others (e-mail, URI, own app, locked) are only counted in
  `words_skipped.<class>`.

## Document

```
{
  "schema": 14, "kind": "vibeboard-collect",
  "app_version": "...", "device": "...", "exported_day": N,        // export only
  "keys": {"97": "a", "-1": "backspace", ...},
  "profiles": [...], "touch": {...}, "tuning": {...}, "timing": {...}
}
```

**Personal hit regions** (phase 2). `hit_fields` = `["code", "offset_x_px", "offset_y_px", "n", "space_edge_px"]` (the fifth column was added with the
movable space-bar edge; readers that know four columns ignore it) and `hit_offsets` hold, per profile, the table of landing
offsets the engine last built for that geometry and used to decide which key a touch belongs to: for each key the offset (px, x to the right,
y down) of where the typist's thumbs land relative to the center of the key's cell, shrunk toward the key's row/half-keyboard group, and
the number of taps behind it. Empty if the engine never built a table for the profile (switched off, no statistics, old data). Counters
`engine_taps.row<N>` (taps whose key was decided by the engine) and `engine_differs.row<N>` (of those, the key differed from the stock
decision at the same touch point), N = row of the registered key, 0 = top row (the number row if shown).

**Movable top edge of the space bar** (setting `vb_space_edge`: `off` = the printed rectangle, never moves; `cautious` = the guard `tailK` 4.5; `bold` (default) = `tailK` 2.0; the earlier on/off switch `vb_hit_regions_space` set to off counts as `off` until the new setting is chosen; effective only with the personal hit regions). `space_edge_px` is, for
each letter directly above the space bar, how far (px, >= 0, at most 0.30 P) the boundary between the bar and that letter's column moves up into
the letter row; 0 for every other key and where there is too little data (fewer than 150 Space taps, 60 taps on the letters above the bar, 8 on the
letter). The bar's ends and every other function or punctuation key keep their stock cells. The boundary is where a touch is as likely to be a Space
as that letter (two Gaussians along the vertical axis: the Space taps that registered as Space, corrected for being cut off at the bar's stock edge,
and the letter's own taps; weights: how often each is typed in the column). Counter `engine_space_gained`: Space presses that the stock detection
would have given to a letter. Such a press is not added to the tier-plain cell of target 32 (those cells describe what the stock edge let through,
which is what the estimate of the edge assumes); it is a Space press for everything else.

**Space sample** (`touch.sample_space`, since the build after phase2a-8). Space-bar taps in a reservoir of their own, so that Space taps (about one tap
in six) do not crowd the letter rows out of `touch.sample`: `{"seen": N, "fields": SAMPLE_FIELDS, "rows": [...]}`, rows exactly like `touch.sample` rows
(target 32; offsets `dx_100`/`dy_100` in key widths x 100 from the center of the space bar's cell, so dx spans about +-250; taps further than 2.5 P from
the center are left out, as for the cells). Rows: the taps that registered as Space (tier plain, pressed 32), including the presses that the movable top
edge of the bar gained (they are in no cell, see above), and the taps labeled as aimed at Space that landed on a letter key (tiers auto/gold, pressed =
that letter key). At most 4,000 rows, uniform over everything seen, random order, no timestamp or sequence number; `seen` counts every Space tap offered.
The `touch.sample` is unchanged. A Space tap labeled as aimed at a letter (`words.space_for_letter`) is a row of `touch.sample` (target = the letter).
Old documents without the list load with an empty one. Controlled by the same switch as the tap sample (`vb_collect_tap_sample`).

**Missed spaces and spaces typed for letters** (since the build after phase2a-7). A tap on a letter key at the place of a space between two words
of the final text is labeled as aimed at the space bar: target key 32 (space), tier as usual (auto when the keyboard split the token and the
user kept it, gold when the user picked the two-word suggestion or fixed it), counted in `words.missed_space` (taps, not words; it is not part
of the words total). It needs the tap to have landed within 1.6 P of the space bar's cell (rectangle, not center: the bar is wide); otherwise the
tap stays an unlabelled extra tap. Three ways it arrives: (1) the committed text contains a space (a split suggestion committed by autocorrection,
picked, or the retype of a re-opened word): the one extra tap that the alignment places at that space; (2) the user backspaced a letter tap and
pressed Space right at its place (`hellob` to `hello` + space): the deleted tap is labeled gold; the mirror case (3) a Space tap deleted at once and
a letter typed in its place (`ca` + space, backspace, `n`) labels the Space tap as aimed at that letter (gold, `words.space_for_letter`, tap within
1.6 P of the letter's center). Nothing else is re-segmented: two words that were typed separately and later merged by hand are not one unit.
In the cell data these labeled taps are in the cells of target 32 / the letter with the tier above, and in `touch.confusion` (target 32, pressed the
letter key, or the reverse). The Space taps that registered as Space stay in the tier-plain cell of target 32 (and the Space tap of case 3 stays there too).

**Digits** (since the build that follows schema 2): number-row keys are taps like letters and the ten digits are target keys with cells
of their own. Digits in a word are aligned like letters: a word typed and committed with digits (`h2o`, `2023`, `abc123`) is exact (tier
plain, each digit tap labeled with its own key). A digit slip that is corrected to a letter (`5he` to `the`) or the reverse is an ordinary
substitution under the usual rules (cost limit, tap within 1.6 P of the target key's center): the tap is labeled with the key it was aimed
at, lands in that key's cell (about one row off) and in `touch.confusion` as (target, pressed digit or letter), and `touch.sample` rows can
have digit codes as `pressed` or `target`. A digit tap outside any word is not labeled. `chars_typed` counts letters and digits.

### profiles

One object per geometry the statistics were gathered under; `id` is its index and is used as `profile` in all rows.
`landscape`, `width_px`, `height_px`, `pitch_px` (P), `row_height_px`, `layout` (layout name), `one_handed` (0 off, 1 left,
2 right), `split`, `floating`, `number_row` (number row shown).

**A profile is the actual key geometry** (schema 2). `signature` is a hash of the key table: FNV-1a (64 bit, 16 hex digits) over the
keys in code order of (code, cell center x, cell center y, cell width, cell height), each number rounded to whole pixels, so any
change of key positions or sizes of one pixel or more is another profile (statistics of different geometries are never mixed in
a cell), while sub-pixel noise is not. `key_fields` = `["code", "cx", "cy", "cell_width", "cell_height"]`; `key_table` has one row
per key of the layout, in px of the keyboard view: the center of the key's full cell (the frame all offsets are measured in) and
the size of that cell (key width + horizontal gap, key height + vertical gap). Keys are the letters (lower-case code point), space
(32), apostrophe (39), comma (44), period (46), backspace (-1), enter (-2), shift (-3), symbols (-4) and the digits of the number row
(48..57, if the number row is shown). The keys that have no code of their own (emoji, language key, ...) are not in the table.
Profiles of data stored before schema 2 (version 1 documents, and files written by earlier builds) have `signature` "" and an empty
`key_table`; they keep their ids. After the update the same layout gets a new profile with a signature (the old one is not merged
into it, its geometry was not recorded).

### touch.cells

Row: `[profile, week, tier, target, ctx, speed, <22 sums>]`; the sums are named by `touch.cell_fields`:

* `n, sum_dx, sum_dy, sum_dxdx, sum_dydy, sum_dxdy`: over all taps in the cell, d = (touch - target center) / P.
* `n_m, m_sum_dx, m_sum_dy, m_sum_dxdx, m_sum_dydy, m_sum_dxdy`: the same sums of d over the subset of taps that have a
  previous same-side tap within 1500 ms (the spec lists only n_m and the sums of d; the second moments of d over this
  subset are added so the residual covariance of the regression can be computed).
* `sum_mx, sum_my, sum_mxmx, sum_mymy, sum_mxmy, sum_mxdx, sum_mxdy, sum_mydx, sum_mydy`: over the same subset,
  m = (target center - previous same-side touch point) / P.
* `far`: taps with |d| > 2.5, counted here instead of being added to the sums.

The target of a tap is the key it was aiming at; for a substituted tap it differs from the key it pressed (see
`touch.confusion`). For taps of a swapped pair the target is the key actually hit.

**Fitting** (see `TouchFit.regression`): d = b + A m + noise with one intercept b per cell and a shared slope A:
with centered sums per cell, `A = (sum Cmm)^-1 (sum Cmd)`, residual covariance = `(sum Cdd - A sum Cmd) / (n_m total - cells - 2)`.
Spread by speed bin comes from fitting the cells of one speed bin.

### touch.confusion

Row `[profile, week, tier, target, pressed, count]` for labeled taps whose target differs from the pressed key.

### touch.race

`gap_edges_ms` = [20,40,60,80,100,130,170,220,300]; rows `[profile, week, tier, gap_bin, cross, rollover, travel_bin, swapped, count]`
for each pair of consecutive taps inside a labeled word whose targets are consecutive letters of the final word (not
swapped) or are the two halves of a transposition (swapped). Pairs around an extra or missed letter are not counted.

**Everything in a race row is in the order the user MEANT the two keys** ("first" = the key meant first). For a pair that
was not swapped that is also the order the taps arrived; for a swapped pair the tap that arrived second was meant first.
This way the same bin means the same thing in swapped and not swapped rows, so P(swapped | covariates) is simply
swapped rows / all rows of the cell. Each tap of a swapped pair is labeled with the key it hit (that is what its thumb aimed at).

* `gap_bin`: (down time of the key meant second - down time of the key meant first), signed. `>= 0`: index into the edges,
  0 <20 ms ... 9 >=300 ms. Negative gaps (the key meant second went down first: it won the race) are `-1 - bin(|gap|)`, so
  `-1` is 0..19 ms earlier, `-2` 20..39 ms earlier, ... `-10` 300 ms or more earlier.
* `cross`: the two taps are on different sides. `rollover`: the finger that went down first was still down when the other
  went down (the two touches overlapped in time).
* `travel_bin`: log2(D2/P+1) - log2(D1/P+1), D1 and D2 = distance from that tap's previous same-side touch to its key's center
  (key meant first / second); 0 < -0.5 (the key meant second is much closer to its thumb), 1 middle, 2 > 0.5, 3 unknown (a tap had
  no same-side predecessor within 1500 ms).
* `swapped`: the text received the two letters in the wrong order (adjacent transposition).

### touch.near_edge

Schema 11. `{"fields": [...], "rows": [...]}`, rows `[profile, week, mode, side, x_bucket, dist_bucket, key, n, deleted]`: additive counts of the key presses that land
within 0.3 P of the space bar's printed top edge, so that what the movable edge does can be measured without labels. A press qualifies if its x is within the bar's printed
width (the cell in the key table), its distance to the printed top edge (y, in P) is below 0.3, and the key it produced is Space or a letter. One row per combination:

* `mode`: the edge setting active (`vb_space_edge`): 0 off, 1 cautious, 2 bold. Plus 3 (modes 3, 4, 5) for a press decided with a key prior in hand (`vb_key_priors`), so presses with and without it are never mixed.
* `side`: 0 the press landed above the printed edge (in the bottom letter row's cell), 1 below it (on the bar).
* `x_bucket`: 0..3, the quarter of the bar's printed width the press landed in, from the left.
* `dist_bucket`: 0..5, the distance to the printed edge in steps of 0.05 P (0 = within 0.05 P).
* `key`: the key code the press produced (32 space, or the letter).
* `n`: presses; `deleted`: of those, how many had a Backspace press among the next two key presses on the alphabet layout (a cheap sign that the key was wrong, not a proof: a Backspace
  as the second press usually removes the second character). A press still waiting when the field ends or the keyboard is hidden counts as not deleted.

Same gating as the other taps: only where the touch statistics are collected (nothing in password, incognito or no-learning fields, nothing with collection off). No per-press rows,
no order, no time, no text. With the edge moved (`engine_space_gained` > 0) the presses that stock detection would have called a letter appear as Space on side 0.

### touch.swipe_fit

Schema 13. `{"fields": [...], "rows": [...]}`, rows `[profile, week, n, sum_inv_w, sum_offset_x, sum_offset_y, sum_offset_x2, sum_offset_y2, sum_ss_x, sum_ss_y,
sum_w, sum_start_x, sum_start_y, sum_start_norm2, sum_end_along, sum_end_along2, sum_end_perp2, moves_stay, moves_1, moves_2, moves_3, ll_kappa_0 .. ll_kappa_5]`:
the personal swipe statistics (setting `vb_swipe_personal`, used only with `vb_swipe_typing`), additive sums over kept swipes from which the swipe decoder's personal
parameters are fitted (docs/engine-swipe.md 8.1; `dev.vibeboard.engine.swipe.SwipeSums`). Per kept swipe (the swiped word stayed, or the strip's second or third word
replaced it; a swipe deleted by Backspace right after adds nothing), the trace is aligned to the kept word's path with the parameters in use, and these numbers are added,
all in key pitches: `n` 1; `sum_inv_w` 1/W (W = the trace's effective number of points, its length in pitches); the global offset of the trace from the path (x, y) and
its square; the weighted squared deviations around that offset (x, y) and W; the touch-down point's deviation (x, y) and its squared norm; the lift-off point's
deviation along the last direction of motion, its square, and the squared deviation across it; the counts of the four alignment moves (stay, advance 1, 2, 3 path
points); the swipe's log-likelihood at each corner-cut value 0, 0.1 .. 0.5. Then the trace is dropped. Doubles; `null` never occurs (a swipe whose numbers are not
finite is not added).

**What one row can and cannot reveal.** Every number is a sum over swipes of a quantity that does not depend on which keys the path visits: offsets and spreads are
averages over the whole trace, the move counts only say how long the path was, the end terms are distances from whatever the first and last keys were. No key code,
no letter, no order, no time and no text is in a row. Until schema 41 the sums were stored only in batches of at least 10 kept swipes of one keyboard profile and week (a partial batch was lost when the keyboard process ended), so that no stored difference isolated one swipe; someone who swipes a few words a day never filled a batch and the personal fit never started. **Schema 42 stores a kept swipe's sums at once** (one swipe per row change): each swiped word has its own row of numbers in `touch.swipe_log` anyway. Per-key offsets are deliberately not collected (per-key sums would tell which keys the words used).

Same gating as the taps: only where the touch statistics are collected (nothing in password, incognito or no-learning fields, nothing with collection off, nothing
while the incognito switch is on). "Erase collected data" removes the rows and the parameters fitted from them. The fit (`SwipePersonal`) runs off
the main thread at idle moments (field end, keyboard hidden) from all rows added up; the decoder takes the new parameters at the next swipe. Settings > Vibeboard data
shows how many kept swipes are behind the current fit (0 below 10: the defaults).

### touch.counters

Rows `[week, name, count]`. Names: `words.<class>` with class one of `exact, sub1, several, missed_double, missed_other,
extra_repeat, extra_adjacent, extra_other, transposition_same, transposition_cross, rejected` (labeled words by alignment
class; `rejected`: cost above max(1, letters/4) or a substitution further than 1.6 P: spelling or word choice, not a slip,
nothing learned); `words.untracked` (the taps do not spell the composing text: a letter that was not a tap, a popup letter, text
changed behind the keyboard); `words.edited_unlabelled` (text of a pending word was deleted, or a re-opened word was changed and
left without being committed again: it is no longer the word whose taps we have); `words_skipped.<field class>`;
`autocorrect.fired` (a change of case alone, such as automatic capital I, is not counted), `autocorrect.undone` (an autocorrected word that was
resumed by backspace and committed again as the string that had been typed, by tapping that string in the strip or by Space; also the old
backspace revert if that setting is on), `autocorrect.fixed_retype`; `mid_word_fixes`;
`pick.slot.N`, `pick.letters.N` (suggestion picks by strip slot and by letters typed), `pick.prediction`; `chars_typed`;
`backspaces`; `popup_longpress`, `symbol_lp.total.<choice>`, `symbol_lp.differs.<choice>`, `symbol_lp.shadow_differs.<rule>` (long presses per "Long-press symbols use" choice; those where the choice moved the symbol to another key; in shadow with the default choice, those where each rule would have), `key_repeat`, `swipe_space`, `swipe_backspace`; `space_slide_typed_space` (a touch on the space bar that slid at least one cursor step, about 26 px, sideways and still ended as a typed space: how often the "Instant" space bar swipe setting would have swallowed a space), `space_swipe_cursor_moved` (a space bar swipe that really moved the cursor); `taps_off_alphabet_layout`;
`taps_other_keys`; `taps_inverted_order`; `labels_without_key_centre`. Context-aware key targets (`vb_key_priors`, off by default; docs/engine-decoder.md section 20): `prior.touches` (presses on the alphabet layout with the prior in play), `prior.ready` (of those, the prior for the current composing state was there when the finger went down), `prior.changed` (of those, it changed the key against the static rule), `prior.changed_deleted` and `prior.kept_deleted` (a changed / an unchanged press with the prior ready that had a Backspace press among the next two key presses; a press still waiting at the end of a field counts as not deleted). Key priors in time (docs/engine-decoder.md "Key priors in time"; no schema change): `prior.why.NAME` (a first-finger press without a ready prior, by reason: `running`, `queued`, `superseded`, `behind_ahead`, `lock`, `rebuild`, `field_start`, `moved`, `no_taps`, `failed`, `geometry`; their sum is `prior.touches - prior.ready`), `prior.rollover` / `prior.rollover_ready` / `prior.why.rollover` (presses of a second finger while the first was down; not in `prior.touches`), `prior.wordstart` / `prior.wordstart_ready` (first presses of a word), `prior.ahead` (ready presses whose prior was computed ahead or kept), `prior.model_first` / `prior.model_first_ready` (first presses of a word with a model loaded, and with the model's letter table there); timing stages (histogram only, not in the ring) `key_prior_late`, `key_prior_lead`, `key_prior_cpu`, `key_prior_ahead`, `key_prior_ahead_cpu`, `touch_main_down`, `touch_main_up`, `key_model_after_slot`, and `key_prior_ahead_wrong` (a second finger's prior assumed a state that did not come). With the prior on, `engine_taps.row<N>` and `engine_differs.row<N>` also count the presses it decided (the comparison is always with the printed cells), and a Space it gained from a letter cell is an `engine_space_gained` press (kept out of the tier-plain Space cell like the movable edge's). Shadow evaluation of the key targets (docs/engine-decoder.md section 23; no schema change): `keyshadow.MODE.TIER.ZONE.WHAT` with MODE `off` (switch off: b is the key the context-aware targets would have given) or `on` (switch on: b is the static key), TIER `plain`/`auto`/`pick`/`gold`, ZONE `core` (inside the inner half of the printed cell, where the prior never acts) or `edge`, WHAT `taps` (labeled taps judged), `a_wrong_only` (the assigned key is not the label's target, b is), `b_wrong_only`, `both_wrong`, `differ` (a != b); per word `keyshadow.MODE.words`, `keyshadow.off.no_state`, `keyshadow.off.no_note`, `keyshadow.off.failed`; timing stages `key_shadow` (n = taps of the word) and `key_shadow_build`.
Model-mixed key targets (`vb_key_priors_model`, off by default; docs/engine-decoder.md "Model-mixed key targets, in shadow"; no schema change): with key targets in play and a model loaded, `keyshadow.mix.TIER.ZONE.WHAT` as above with a = the key assigned (n-gram targets) and b = the model-mixed rule's key, only for taps whose word had the model's letter table in time (`keyshadow.mixon.*`: the switch on, a = model-mixed, b = n-gram), `keyshadow.mix.words`, `keyshadow.mix.check_differ` (built-in check, expected 0); per word `keymodel.words`, `keymodel.words_all` / `words_some` / `words_none` (every, some, no tap had the table), `keymodel.first_model` (the first tap had it), `keymodel.taps`, `keymodel.taps_model`. In modes mix and mixon a third ZONE `punct` holds the taps where the comma or period key took part (the shadow rule lets them move; never live).
**Scorecard** (schema 21, docs/engine-decoder.md "The model-time budget and the scorecard"): counters named `sc.<arm>.<metric>`, same rows and gating as every
counter (only where taps are collected: never in password, no-learning, incognito, e-mail address or URI fields, the app's own fields or a locked device;
numbers only). `arm` is a small integer of the switches in force when the field started, one bit each: 1 the word decoder decides corrections
(`vb_decoder_corrects`; otherwise HeliBoard's autocorrection acts), 2 a language model is installed and on, 4 every-word asking (`vb_model_every_word`),
8 key targets (`vb_key_priors`), 16 missing-space repair, 32 learned corrections, 64 HeliBoard's autocorrection on in the field, 128 model predictions only
after a pause (`vb_model_predict_pause`), 256 personal hit regions. With the week of the row, periods with different settings are told apart within one
export without any finer time. Metrics: `words` (committed words; a split by the repair counts its words), `taps` (letter and digit taps);
`taps_labelled` (letter taps of final words that got a label) and `taps_wrong` (of those, the key that registered was not the one aimed at: a wrong
letter shown); `corr.<kind>` (a committed word changed by a corrector: `hb` HeliBoard, `decoder` the word decoder's live decision, `learned` an automatic
learned correction, `spacefix` the missing-space repair) and `restored.<kind>` (that correction taken back: Backspace right after, or the typed string
picked after re-opening the word); `fix.later_typed` / `fix.later_corrected` (a committed word, kept as typed / corrected, re-opened and committed as
another word: a hand fix), `fix.midword` (a backspaced letter replaced by a neighboring key, labeled), `words.edited` (a word deleted or changed and left);
`bs.<kind>` per Backspace press by what it did, decided when the keyboard has handled it: `letter` (a letter of the composing word), `reopen` (re-opened a
committed word), `word` (deleted the composing word with its text), `restore` (restored the typed string over a correction), `committed` (deleted committed
text without re-opening a word: a space, punctuation), `other` (nothing the collector saw), `held` (each key repeat of a held Backspace);
`pred.shown` (a strip of next-word predictions), `pred.model_shown` (the model's predictions replaced it), `pred.taken` (a prediction picked);
`commit_wait.<0..4>` (time from the release of the key that committed a word, Space or punctuation, to the commit: <10, <20, <40, <80, >=80 ms) and
`commit_wait_ms` (their sum). New names only (no schema change for them).
One ranking of the next word (docs/engine-decoder.md, section on one ranking of the next word): `pred.strip_first` (a next-word strip drawn after a key), `pred.strip_replaced_500` (that strip redrawn with other words within 500 ms of the key), `pred.strip_hist_out_500` (redrawn so that a word of the user's history on the first picture was gone), `pred.take_hist` / `pred.take_dict` (a prediction picked from the keyboard's own strip: its history or its dictionary), `pred.take_table` / `pred.take_model` / `pred.take_store` / `pred.take_other` (picked from a strip the model's pipeline or the personal ranking made, by the source of the word). New names only: no schema change.
Missing-space repair (`vb_repair_missing_spaces`, docs/engine-decoder.md section 27): `spacefix.proposed` (a strip showed a split), `spacefix.split` (committed), `spacefix.restored` (the user restored the typed string), `spacefix.not_ready` (no decode in time at a commit), `spacefix.blocked` (a string restored before); timing stage `space_repair`. New names only: no schema change.
Stray spaces (`vb_repair_stray_spaces`, docs/engine-decoder.md section 57): `strayspace.checked` (a joinable pair had a result at the commit), `strayspace.joined` and `strayspace.joined.removed` / `.letter` / `.other` (the Space tap read as not meant, as a letter, or the joined word has other corrections too), `strayspace.restored` (the two tokens restored from the strip), `strayspace.not_ready`, `strayspace.blocked` (a pair restored before in the session); scorecard `corr.strayspace` / `restored.strayspace`; timing stage `stray_join`. New names only: no schema change.

### touch.histograms

Objects `{profile, name, side, lo, width, zero_bin, bins}`; bin i covers [lo + i*width, lo + (i+1)*width), the first bin also
holds underflow and the last overflow; with `zero_bin` 1, bin 0 counts exact zeros ("not reported by the screen") and the
other bins are shifted by one. Names: `interval_ms` (down-to-down interval between consecutive taps up to 1500 ms; side 0 =
same side, 1 = other side), `duration_ms`, `major_p`, `minor_p` (touch major/minor axis divided by P), `orientation_rad`,
`pressure` (side 0 = L, 1 = R).

### touch.sample

A uniform reservoir of at most 20,000 labeled taps in random order, with no timestamps or sequence numbers; `seen` is how
many taps were offered. Row fields (`touch.sample.fields`): `profile, tier, target, pressed, dx_100, dy_100` (offset in P x 100),
`ctx`, `interval_prev_ms`, `interval_same_ms` (rounded to 5 ms, -1 none), `duration_ms`, `prev_same_key` (0 none),
`prev_same_dx_100`, `prev_same_dy_100` (that touch's offset from its own key), `prev_key` (0 none), `major_100`, `minor_100`
(in P x 100), `orientation_100` (rad x 100), `swapped`, `position` (0 first, 1 inner, 2 last letter of the word),
`length_class` (0 <=3, 1 4-6, 2 7+ letters). Taps with |d| > 2.5 are not sampled.

### touch.swipe_log

Schema 42. `{"fields": [...], "rows": [...]}`: one row of integers per swiped word, oldest first, at most 500 (the oldest goes), same gating as the
taps (nothing from password, incognito or no-learning fields, nothing with collection off). Left out of the backup copy with the tap samples. A row is
written when the word's outcome is known. **No letter, word, key code or trace point is in a row**: the candidates are rows of scores in the
decoder's order and the final word is a rank. Scores are natural logs x 100; `-99999` means "not computed" (no model answer, a fifth candidate that
does not exist, a word without a path).

- `day` (local day number), `build` (versionCode), `cands` (candidates the decoder returned, at most 64), `listed` (the same; the whole ranked list is
  kept in memory until the outcome).
- `model`: 0 no model, no context or no answer; 1 skipped (the wait plan expected the answer too late); 2 timeout; 3 answered in time, order kept;
  4 answered in time and changed the first word. `model_wait_ms`: how long the swipe waited for it.
- `committed`: the decoder's rank of the word that was committed (the strip's first word; above 0 when the model reordered).
- `outcome`: 1 kept; 2 replaced by a strip word (`outcome_slot` 2 or 3); 3 deleted by Backspace right after, with nothing (no word) typed in its
  place before the field ended or the next swipe; 4 deleted and a word typed by taps in its place; 5 deleted and swiped again.
- `final_rank`: the final word's place in the decoder's whole ranked list (0 = the decoder's first word; -1 not found by the search at all;
  -2 unknown). For outcome 4 and 5 the final word is the next word committed after the delete. `final_strip`: its place in the strip (0..2; -1 not
  shown). For a final word the search did not find (`final_rank` -1): `final_in_lexicon` (1 in the main or the user's lexicon), `final_shape_100`
  (its shape log-likelihood for this trace: `-99999` when its path cannot be aligned) and `final_lm_100` (its n-gram score in the swipe's context);
  these tell a word the search missed (shape close to the candidates') from a word the trace never drew.
- the trace: `len_100` (drawn length, key pitches x 100), `duration_ms`, `speed_100` (pitches per second x 100) and the speeds of its first and last
  third of time, `points`; `start_edge`, `end_edge` (0 inside, 1 within half a key of the letters' left edge, 2 of the right edge).
- the start: `start_popup` (1 the key under the touch-down has a long-press popup), `start_kind` (0 HeliBoard's own gesture detection, 1 the guard:
  moved half a key before the long-press timer, 2 the guard: still moving when the timer fired, 3 the guard with the swipe start allowance (vb_swipe_start_ms): the finger moved like a swipe start while a long press popup was open and not final yet, the popup closed, -1 unknown), `start_ms` (touch-down to the swipe's
  start), `longpress_ms` (the configured long-press timeout); `trimmed` (0 whole trace, 1 a run-on to the space bar cut, 2 cut at the bar).
- `posture` (0 two thumbs, 1 right thumb, 2 left thumb: what the touch model decides with) and `posture_one_100` (P(one thumb) x 100);
  `personal` (kept swipes behind the personal swipe parameters in use, 0 the defaults); `user_cands` (candidates from the user's words).
- per candidate `c0` .. `c4` in the decoder's order: `shape_100` (shape log-likelihood), `lm_100` (the decoder's language-model score),
  `model_100` (the model's whole-word log probability when it answered in time), `user` (1 from the user's words), `strip` (place in the strip, -1).

Counters (no schema change): `swipe.guard.timer_moving` / `swipe.guard.timer_resting` (what the long-press timer found on a letter or digit while
gestures were handled: a swipe starting, or a long press); `longpress.letter` (long presses on a letter or digit that stayed long presses, counted at
the lift) and of those `longpress.letter.slid1` / `slid2` (the finger then went at least one / two key widths from where the press fired) and
`longpress.letter.down1` (at least one key width downward: the popup opens above the key, so this is no choice among its entries: most likely a swipe
that the long press took).

### touch.bksp_log

Schema 43. `{"fields": [...], "rows": [...]}`: one row of integers per qualifying Backspace tap inside a committed word (docs/engine-decoder.md, "A
Backspace tap read as a missed letter": one press that deleted one letter of a word typed here, not its first letter, no repeat, not one of a run of
deletions; at most the last two of a word), oldest first, at most 500 (the oldest goes), same gating as the taps, left out with the tap samples
(backup copy, "Only what typing needs"). The privacy class of `touch.sample`: key codes and offsets of single taps, no text. The outcome is filled in
when the word is final.

- `day`, `build` (versionCode), `profile` (keyboard profile index).
- `pos`: where the deleted letter stood in the word (0 = first); `letters`: letters of the word as committed by the taps.
- `deleted`: key code the deleted tap typed; `next`: key code of the first tap after the Backspace (-1: the word ended there).
- `bk_dx_100`, `bk_dy_100`: the Backspace tap's offset from Backspace's center; `del_dx_100`, `del_dy_100`: the deleted tap's from the center of the
  key it typed (hundredths of the letter pitch, y down; -9999 unknown).
- `gap_before_ms` (deleted tap's touch-down to the Backspace's), `gap_after_ms` (Backspace's to the next tap's; -1 none), `duration_ms` (the
  Backspace's own; -1 unknown).
- `considered`, `in_reach`: the word's qualifying taps given to the decoder and searched (-1: the decoder did not decide the word).
- `lead_4`: the best letter reading's lead over the typed string in quarter nats (-9999: none); `wins`: it won (or, setting off, would have won) the
  decision; `live`: the setting `vb_bksp_missed_letter` was on.
- `outcome`: 0 kept, 1 changed by hand to the letter reading's word, 2 changed by hand to another word, 3 restored to the typed string, -1 not known.

### tuning

`events`: ring of the last 5000 word-boundary events, oldest first. Row fields (`tuning.fields`): `day, field_class`
(0 normal, 1 password, ... see `FieldClass`; only normal fields are logged), `typed_length`, `chosen_index` (index into
`candidates` that was finally committed, -1 none, -2 the literal typed word, not among them), `commit_kind` (0 space,
1 punctuation, 2 pick, 3 other), `autocorrected`, `undone`, `fixed_later`, `stage_ms` (list of `[stage, ms]`), `candidates`, `decoder`
(at most 10). Event rows end with `model_ctx` and `pred` (schema 14, below), then `ref` and `taught` (schema 23, below). Candidate fields (`candidate_fields`): `score, source_kind, shown_slot` (-1 not shown), `length,
edit_distance, same_as_typed`, `lm_first_token_logprob, lm_whole_word_logprob, lm_token_count` (null when no language
model score was attached).

**Shadow decoder** (schema 3; schema 4 added `live_decision`, schema 5 `live_reason`, schema 6 `late_change` and `late_gain`, schema 7 `lm_kind`, `ngram_status` and, per candidate, `ngram_lp`, schema 8 `known_user`, schema 9 `would_kind`, `would_index`, `stock_autocorrect`, `stock_index`, `live_index`, schema 10 stores every score relative to the typed string (see below); setting `vb_decoder_shadow`, default on). The event row has an eleventh element, `decoder` (named in `tuning.fields`),
null when the decoder did not run for that word (setting off, lexicon not ready, the taps do not spell exactly the composing word, a layout without
the 26 letters, the word has an apostrophe or other character that is not a tap, a re-opened word). Otherwise it is an array named by
`tuning.decoder_fields`:

`ms` (decoder time on the phone, ms), `lexicon_size` (words in the lexicon), `personal` (1: the touch model was fitted from the collected statistics,
0: the printed-center model with default spreads, used below 300 labeled letter taps), `taps` (taps in the token), `hidden_space` (1: a two-word
hypothesis, a space hidden inside the token, was generated), `final_index` (index into its `candidates` of the candidate equal to the word that finally
stood in the text after any undo or retype, -1 none, -2 the final word is not known: the word was edited away or the event ended unlabelled),
`committed_is_final` (1/0/-1 unknown: the word HeliBoard committed is the final word), `final_is_typed` (1/0/-1: the typed, composing string is the final
word), `candidates`: rows named by `tuning.decoder_candidate_fields`, and (schema 4) `live_decision` (1: the decoder made the live autocorrection decision for this word, because `vb_decoder_corrects` was on and it could decode the token; 0: the keyboard's own rules decided). `live_reason` (schema 5, why the decoder did not make the live decision: 0 it did, 1 switch off, 2 no lexicon, 3 no taps, 4 the taps do not spell the text, 5 resumed word, 6 a character that is not a tap such as an apostrophe or popup letter, 8 exception, 9 too few taps, 10 layout without the 26 letters, 11 not eligible (autocorrection off in the field, number, cursor inside the word, mostly capitals), 12 never asked, 13 the decoder kept the typed string but the keyboard's explicit replacement went through, 14 at the commit there was no decision for the complete word and its taps and computing it there did not give one either, so the keyboard's own rules decided; the timing stages `decoder_commit_recompute` (a decision had to be computed at the commit: n, ms) and `decoder_commit_stale` (it still failed) count these), and (schema 6) `late_change` / `late_gain` (for a live decision when the on-device model's scores arrived: 1 if the model, scoring the decoder's candidates with the live rule (model log probability + 1.6 x touch, margin 3), would have overturned what was committed by more than the margin; `late_gain` = how much better in nats the model's pick scored than the committed word, null without scores; the text is never changed by it). `lm_kind` (schema 7: the language model the live decision used, 0 unigram, 1 the bundled n-gram) and `ngram_status` (state of the bundled n-gram: 0 loaded, 1 missing from the app, 2 could not be read, 3 not English, 4 not requested because the live decision is off, 5 loading) and `known_user` (schema 8: 1 if the live decision kept the typed string as a word because a dictionary that learns from the user (history, personal, contacts, apps) knows it while the phone lexicon does not; a fact only, never the word; 0 otherwise). From schema 9 the shadow decoder scores every word exactly as the live decision would, whatever `vb_decoder_corrects` says (same decoder, operating point alpha 1.6, margin 3.5 with the n-gram and 3 with the unigram, previous words, user dictionaries), so `lm_kind`, `ngram_status`, `ngram_lp` and `known_user` describe that scoring; and it logs `would_kind` (the decision the live rule would take: 0 keep the typed string, 1 replace it by one word, 2 by two words, 3 the live path would not ask the decoder for this token (a number, a field or token it does not decide, fewer than two taps) and the keyboard's own rules decide, -1 not computed) and `would_index` (its output as an index into `candidates`, -1 not among them). With the switch on it also logs `stock_autocorrect` (1 / 0: the keyboard's own rules would have / would not have autocorrected the word; -1 not known), `stock_index` (index among `candidates` of their correction, -1 none or not among them) and `live_index` (index among `candidates` of the string the live decision actually output, -1 not a live decision). Indices and flags only. The candidate rows:

`touch_ll` (log P(touches | candidate), nats, density per key-width squared), `uni_lp` (unigram log probability of the candidate: the keyboard's
dictionary frequencies on a logarithmic scale, slope documented in `LexiconBuilder`; the literal string pays the unknown-word term), `lm_whole_word_logprob`
(the on-device model's whole-word log probability, null if no model is installed or the result came after the event was closed), `letters` (a-z
letters), `words` (1, or 2 for a two-word split), `is_literal` (the string of the keys under the taps), `equals_typed`, `equals_committed`, `hb_index`
(index of the equal word among this event's `candidates`, -1 none), `ngram_lp` (schema 7: the bundled n-gram's log probability of the candidate given the previous words of the live decision, null without one). The rows are the decoder's five best words (not the literal) by its own score with
the unigram model, then the literal, which appears once (as the last row, with `is_literal` 1 even if it is also a word of the dictionary).
Strings are compared in memory (case-insensitively, apostrophes straightened) while the event is open and never stored: the export holds only the
numbers and flags. `final_index` is set when the event is finished, that is when the collector knows the final word: two words later, when the field is
left, the keyboard hidden, the cursor moved or after 30 s idle.

Relation to the missed-space labels: the collector labels a tap as aimed at the space bar (`words.missed_space`) after the fact, from the final text
containing a space where the taps have a letter. The decoder hypothesizes the same thing before the commit (`hidden_space`, a candidate with `words` 2).
They agree when the final word has a space: that two-word string is then the candidate `final_index` points to, and the Labeller labels the tap at the
split as Space. The decoder does not change what the collector labels.

**Schema 14: how much context the model had, and next-word predictions.** An event row has two more elements after `decoder`, named in `tuning.fields`: `model_ctx` and `pred`. Numbers only, in small buckets; nothing about the words.

`model_ctx` (an array of rows, empty when no model request scored the event; one row per kind of request): `[kind, tokens, words, warmth, field_pos, sentence_pos]`
(schema 21: `, sample_weight]`, see "Schema 21").
* `kind`: 1 the shadow scoring of the keyboard's candidates, 2 the cascade's request, 4 the next-word prediction.
* `tokens`: tokens of text the model had as context (its fixed priming text not counted): 0 none, 1 = 1-3, 2 = 4-7, 3 = 8-15, 4 = 16-31, 5 = 32-63, 6 = 64-127, 7 = 128 or more. The model reads at most the last 600 characters (a window that moves forward in steps of about 300).
* `words`: words (word-start tokens) in the part of the text that was evaluated: 0 none, 1 = 1, 2 = 2-3, 3 = 4-7, 4 = 8-15, 5 = 16 or more.
* `warmth`: 0 warm (only the new tokens were run through the model), 1 partly rebuilt (the window moved forward or a saved model state was restored), 2 rebuilt from scratch (after a load, in a new field, after a far edit).
* `field_pos`: words in the field before the word, same buckets as `words`, 6 = more than the 900 characters that were read, 7 = not known.
* `sentence_pos`: words since the last sentence end before the word, same buckets, 7 = not known.
`words` is a count of word-start tokens in the evaluated window and can differ by a little from the count of words in the text.

`pred` (null for events that are not next-word predictions, that is, suggestions with nothing typed): `[arrival, ms, slots, tapped]`.
* `arrival`: 1 the model's result replaced the strip (or the personal predictions without the model did, `vb_personal_predictions`: then every `score` is null and no `ctx` is attached), 2 the result equalled what was shown (nothing changed), 3 it arrived later than 250 ms after the request and was dropped, 4 it was dropped because something was typed or touched since the request, 5 there was no result (superseded, model unavailable or failed), 6 skipped: there was no word of text before the cursor (the start of a field), so no request was made and HeliBoard's own strip stayed (`ms` 0, the slots are HeliBoard's). A strip shows HeliBoard's own predictions first; the result replaces it only if it arrives within 250 ms of the request (the target is 120 ms), nothing was typed, no touch went down since and no finger is down.
* `ms`: time from the request to the result on the main thread, rounded to 5 ms; 0 when there was no result.
* `slots`: what the strip showed in the end, left, middle, right (null = empty slot); each `[source, score]`: `source` 0 the user's history, 1 table (the keyboard's dictionary pairs and the bundled word pairs), 2 the model's own next-token candidates (the first of these a candidate came from); `score` is the model's whole-word log-probability relative to the best of the three shown, rounded to 0.25 nat (the best reads 0), null where the model did not score it (arrival 3, 4 and 5 show HeliBoard's own slots).
* `tapped`: the slot (0 left, 1 middle, 2 right) the user tapped, -1 none. Predictions that were not picked are logged as well (an event whose outcome is `chosen_index` -1).
**Schema 15: the personal language store.** Each slot is `[source, score, personal]`: `source` 3 means the word came from the personal store's continuations; `personal` is the store's capped weight of the word as `round(log2(weight)) + 10` (1..17, 10 = factor 1), 0 when no entry of the store contributed or the store is not in use. The decoder element has a last element `personal_store` (named in `decoder_fields`): -1 the store was not in use for the decision (switched off, not loaded, locked, or a field where it is not used), 0 no entry contributed to the output, else the same code for the output string. Never a word. Readers of schema 14 documents treat a missing third slot element as 0 and a missing `personal_store` as -1.

**Schema 16: the version of the decision rule.** The decoder element has a last element `rule_version` (named in `decoder_fields`): the version of the live decision rule (`LiveDecoder.RULE_VERSION`) that the would-be decision (`would_kind`, `would_index`) was taken with. 1: the rule up to schema 15 (one margin per language model: 3.5 nats with the n-gram, 3 with the unigram, 2 for apostrophe-only changes); 2: a literal outside the lexicon and the user's dictionaries needs only 2 nats with the n-gram (docs/engine-decoder.md section 21). It is bumped whenever the live rule changes. Readers of older documents treat a missing `rule_version` as 0 = recorded before schema 16, i.e. version 1. The candidates' scores do not depend on it; a judgment over a document that mixes versions either replays one stated rule from the logged scores or splits the logged decisions by version.

**Schema 17: every-word asking of the model** (setting `vb_model_every_word`, default on; branch p2-llmfast). The `cascade` element grows from seven to
thirteen numbers: `[status, change, wait_ms, unsure, set_mask, would, would_index, asked, in_time, answer_ms, commit_ms, would_in_time, would_in_time_index]`.
They describe the model's request for exactly this word and candidate set (the decoder's top 4 hypotheses and the typed string), live (decoder switch
on: the answer decides by the mixture when it is there in time) and shadow (decoder switch off: the same request is made and timed; nothing visible changes).
`asked` 1 / 0 (-1 not recorded: no model ready, setting off, an older build); `in_time` 1 the answer was there by the commit plus the wait budget
(`vb_cascade_wait_ms`, default 40 ms), 0 not, -1 not asked; `answer_ms` ms from the suggestion computation of the key that made the word and set to the
answer (null: none), `commit_ms` from the same moment to the commit; `would_in_time` the mixture (CascadeRule.decide) from in-time scores only: 0 no in-time
answer, the decoder's own decision stands, 1 it agrees with the decoder, 2 another candidate, 3 the typed string where the decoder replaced it (-1 not
computed: the decoder does not decide the token); `would_in_time_index` the candidate that would stand (the decoder's when 0). `would` / `would_index` stay
the replay from the scores as logged (late scores included, unsure words only). Readers of older documents find seven numbers.

**Schema 18: what the learned corrections did; the adaptive commit wait and the model's failures** (branch p2-llmwait). Export-only top-level keys (strings,
like `exported_day`): `learned_corrections_pairs` pairs stored now; `learned_corrections_automatic` committed words that a learned pair replaced automatically
(kept or undone later) since the data was last erased; `learned_corrections_offered` committed words for which a pair's correction was in the strip, whatever
was chosen; `learned_corrections_undone` automatic replacements the user undid; `learned_corrections_automatic_pairs` pairs that are automatic now. Before
schema 18 `learned_corrections_automatic` was the number of pairs automatic at export time (an undo takes a pair back below the threshold, so it was often 0
although automatic corrections had happened). The three event counts are the stats counters `corrections.automatic`, `corrections.offered` and
`corrections.undone` (counted, like every counter, only while taps are collected). New timing stages (numbers only): `cascade_wait_skipped` (ms = age of the
request at the commit), `cascade_wait_taken`, `cascade_wait_nohistory`, `cascade_wait_grace` (ms = the wait, n = 1 if the answer came within it),
`cascade_wait_skip_lost` (a skipped wait whose answer came within the budget after the commit; ms = how long after), the shadow's `cascade_wait_shadow_skip`,
`cascade_wait_shadow_wait`, `cascade_wait_shadow_skip_lost`; and the model engine's `llm_fail_<reason>` (context, score, no_tokens, prefetch, exception;
ms = the call), `llm_blocked` (ms = length of the block that starts), `llm_refused_blocked` (a request dropped during a block; ms = time left) and
`llm_gather_error`. Events are unchanged.

**Schema 19: the right-context check of the previous word** (shadow, branch p2-prevshadow; docs/engine-decoder.md, "Right-context check of the previous
word"). The decoder element has a last element `prev_check` (named in `decoder_fields`), null where no check was attempted (no model ready for the field,
the word not checkable, an older build), else an array of ten numbers:
`[status, alts, lead_left, lead_right, touch_lead, score, source, would, final_is, version]`. `status`: 1 checked (the model answered while the word's event
was open), 2 asked but no answer while it was open (canceled by other model requests, or late), 3 not asked: the text before the cursor did not end with
this word, one space and the next word (edited, cursor moved, punctuation between them), 4 no alternatives (none passed the cost gate: a touch prior of at least -5 nats, or a learned pair), 5 not asked: the model had a request for the
word being typed. `alts`: alternatives scored (at most 5). For the best alternative by the rule: `lead_left` / `lead_right` its model log-odds over the
committed word with the text before the word only / with the next word too (nats, model only, 0.25 steps; null when not checked), `touch_lead` its touch
lead (null: not among the decoder's candidates), `score` its lead by the rule (touch lead, or -6 when unknown and not an apostrophe-only form, + 0.45 x
`lead_right`), `source` 0 the decoder's candidates, 1 a learned-correction pair, 2 a real-word neighbor from the lexicon (-1 none), `would` 1 a revision
would be proposed (score above the margin, 3 in version 1), 0 not, -1 no decision. `final_is`, filled in when the event closes: what the user finally kept
for this word: 0 the committed word, 1 the best alternative, 2 another alternative of the set, 3 something else, -1 not known. `version`: the rule's
version (`PrevWordRule.VERSION`). Numbers only: the strings stay in memory and are compared there. Timing stages: `prev_check_call` (n = strings),
`prev_check_model` (ms = the model's time for the check, n = strings), `prev_check_dropped` (canceled or failed), `prev_check_late` (answered after the
event closed), `prev_check_busy`, `prev_check_stale`, `prev_check_none` (no alternatives). Readers of older documents find no `prev_check`.
**Schema 23: what the user taught on the review screen** (branch p2-review; docs/engine-decoder.md, "Review my corrections"). (1) A tuning event row
has two more elements after `pred`, named in `tuning.fields`: `ref` and `taught`. `ref` is a random positive number that the event shares with its entry in
the correction log (the opt-in debug log of text, see "Review my corrections" below); 0 when the log was off or the field was not a normal one. It says
nothing about the word; it only lets the analysis attach what the user taught. `taught` is null, or `[label, final_is_typed, committed_is_final,
final_index, blocked]` for a word the user taught something about on the review screen (`TaughtOutcome`): `label` 0 nothing about the final word (only
blocked), 1 "it should have been" another word, 2 "keep as typed" (the final word is the typed string), 3 "the final text was right" (the logged final
word confirmed); the next three restate the decoder's `final_is_typed`, `committed_is_final` and `final_index` with the taught final word (-1 / -1 / -2
when `label` is 0; `final_index` -1 not among the decoder's candidates, -3 the decoder did not run for this word); `blocked` 1: the correction that acted
was blocked ("never make it"). The comparison is made on the phone against the strings of the log entry; nothing of them is exported. An undo on the
review screen sets `taught` back (null when nothing is left). Only events still in the ring (the last 5000) can be taught. (2) Export-only top-level keys
`learned_corrections_blocked` (blocked pairs stored now), `learned_corrections_protected` (strings kept as typed), `learned_corrections_taught` (pairs
created or strengthened by hand). (3) Counters (numbers only): `review.wrong`, `review.should`, `review.keep`, `review.keep_added_word`, `review.right`,
`review.undo_wrong`, `review.undo_label` (one per action on the review screen), and `review.blocked_<heliboard|forced|decoder|space>` (a corrector wanted
to make a blocked correction or change a protected string and left the typed string; `forced` = automatic I and text replacements). Readers of older
documents find event rows without `ref` and `taught`.
**Schema 22: the segmentation** (branch p2-segment; docs/engine-decoder.md, "One to four words in one search"). The decoder element gains `segment`
(named in `tuning.decoder_fields`, after `prev_check`): null when the decoder generated no reading of the token as two or more words, otherwise
`[words, tap_bounds, omit_bounds, lead_one, lead_typed, rank, committed, final_is]`, numbers only:
* `words`: the word count (2 to 4) of the decoder's best multi-word reading;
* `tap_bounds` / `omit_bounds`: its word boundaries that are a tap aimed at the space bar that landed on a letter / a space that was never tapped;
* `lead_one`: its score minus the score of the best one-word reading (the typed string included), `lead_typed`: minus the score of the typed string
  (nats of the decoder's combined score, 0.25 steps; positive = the reading is ahead);
* `rank`: its place in the decoder's ranking (0 = the best reading);
* `committed`: 1 it is what was committed (by the missing-space repair or the decoder), 0 not, -1 unknown;
* `final_is`: what the user finally kept: 1 this reading, 0 the typed string, 2 something else, -1 unknown.
The reading itself is compared in memory while the event is open and never stored. `would_kind` 2 now means "two or more words". Counters (no schema
change): `spacefix.offered` (the strip offered a split the rule did not take), `spacefix.split_3plus`, `spacefix.split_omitted`, splits by the kind of their boundaries `spacefix.split.tap` / `.omit` / `.mixed` (the repair) and `spacefix.decoder_split.*` (the decoder acting), restores by kind `spacefix.restored.*`; `spacefix.restored`
now counts restores through the strip. Counters added by p2-tidy (docs/engine-decoder.md section 52; new names only, no schema change): `spacefix.decoder_split` (every committed split of the acting decoder) and `spacefix.decoder_split_3plus`; the scorecard's `corr.spacefix` counts every committed split whoever made it, `restored.spacefix` the restores through the strip, and the previous-word check (`prev_check`) is off by default (no element).

**Schema 21: the model-time budget and the scorecard** (branch p2-scorecard; docs/engine-decoder.md, "The model-time budget"). (1) A `model_ctx` row has a
seventh element `sample_weight`: for a shadow scoring (kind 1), 1 / the chance that its word was scored. The shadow scoring is sampled: one committed word in
N (setting `vb_shadow_sample_every`, default 4, no screen) is drawn by a random coin that knows nothing of the word; those rows carry N. While the model's
context is cold (a new field, before an answer that reused the context) every word is scored and carries 1, and so does every row when N is 1. Weight shadow
events by `sample_weight` (Horvitz-Thompson); older rows read as 1. (2) `pred.arrival` 7: model predictions only after a pause (switch
`vb_model_predict_pause`, off by default) and a touch, a key or a change came before the pause was over: the model was not asked. (3) Scorecard counters
`sc.<arm>.<metric>` (below, "touch.counters"). (4) Timing stages (numbers only): `llm_word_<decision|context|predict|shadow|low>` once per committed word
with the model on (ms = model milliseconds of that purpose since the previous word, n = tokens; mean x 100 = ms per 100 words), `llm_shadow_sampled` (ms =
the weight) and `llm_shadow_unsampled` once per committed word with the model on, `llm_preempted_<purpose>` (a log-only or prediction job aborted for one
of a higher priority; ms = what it had run), `predict_pause_asked` / `predict_pause_skipped`.
From build 77 (branch p2-boundary; no schema change): the pause switch is removed, so `pred.arrival` 7, `predict_pause_*` and the scorecard arm bit 128
(`predict_pause`) no longer occur (the bit is always 0). New names only: timing stages `predict_start` (a model request at a sentence, line or field start,
n = 1) and `predict_prev_message` (one with the previous message as context); scorecard counters `sc.<arm>.pred.start_sentence|start_line|start_field`
(a prediction strip at that kind of start), `sc.<arm>.pred.start_filled` (the table's sentence starts filled empty slots without the model),
`sc.<arm>.pred.prev_message` (the previous message was the model's context). No text, no words.
From build 85 (branch p2-shiftfix; no schema change, new names only; docs/engine-decoder.md section 54): `pick.space_absorbed` (a space typed right after the automatic
space of a tapped suggestion was swallowed, setting `vb_absorb_space_after_pick`, off by default); `hashtags.kept`, `hashtags.restored`, `hashtags.corrected` (as
`handles.*`, for a token that starts with "#"). The previous message as the model's context, shadow comparison, counts only (`prevmsg.<name>`, same rows and gating as
every counter; nothing in a private field, where the message memory is off): `msgs` (messages in which the model was asked at least once) and `msgs_with_prev` (of
those, a previous message was in memory); `sampled` (a prediction request made with a previous message was drawn, one in `vb_shadow_sample_every`, by a coin that
knows nothing of the text), `answered` (both low-priority model answers came), `late` (the next word was committed before they did), `dropped` (a low-priority
request was canceled or failed), `unused` (a new text came before a commit); and, per cell `all`, `pos2`, `pos3`, `pos4` (the committed word was the 2nd, 3rd or
4th-or-later of its message) and `punct` / `nopunct` (the previous message ended with `. ! ?` or not): `<cell>.n` (compared: both answers in, the next word
committed), `.w1` / `.w3` (the committed word was the model's top-1 / within its top-3 with the previous message), `.o1` / `.o3` (the same without it), `.b1` /
`.c1` (top-1 only with / only without), `.b3` / `.c3` (top-3 only with / only without): the paired differences for the confidence interval. Timing stages
`prevmsg_with` and `prevmsg_without` (ms of the model's context, token and scoring steps of each low-priority request, n = candidates scored). The words are compared
and forgotten on the device. Analysis: `scripts/vibeboard_decoder_shadow_analysis.py --prevmsg EXPORT` (section 19).
With the personal store in use its weight replaces the rank-based history boost in the ranking; without it the history boost (history candidates get up to 64 times their probability, never less than half, see docs/engine-decoder.md) is part of the ranking and is not logged. Gating: the same as every other log (nothing in password, no-learning, incognito, email, address and the app's own fields; the switch `vb_collect_tuning`).

**Schema 20: the user's words in the decoder's scores** (branch p2-mixstore). Each decoder candidate gains two fields (named in
`decoder_candidate_fields`): `user_lp`, what the user's own words add to the candidate's language-model score (`ngram_lp` minus the same score without
anything learned from the user: the personal store's weight, the stored frequency of a user word, the protection of a typed string the user's dictionaries
know; nats, rounded to 0.25; not made relative, it is a difference already; null without the n-gram), and `user_word` (1: a word of the user's dictionaries
or of the personal store that the lexicon lacks, or a typed string they know). Rule version 5 weighs `user_lp` on its own in the mixture
(docs/engine-decoder.md section 33), so with these fields an export can replay versions 4 and 5 side by side. Readers of older documents find ten
candidate fields.

**Schema 12: the cascade.** The decoder element has a last element, `cascade` (null where nothing was recorded), an array of seven numbers: `[status, change, wait_ms, unsure, set_mask, would, would_index]`.
*Live decisions* (the decoder switch on, the decoder decided; `live_decision` 1): `status` 0 the decoder was sure (the on-device model was not asked), 1 the model's answer was ready when the word was committed and its decision was used, 2 it was waited for (at most the wait budget, default 40 ms) and used, 3 timed out (the decoder's own decision stood; `wait_ms` is how long the commit waited), 4 unsure but no cascade possible (no model, model not loaded, the context not warm for the field, the cascade switch `vb_decoder_cascade` off, no answer); -1 where the cascade was not in play. `change` (status 1 and 2): 0 the model agreed with the decoder, 1 it chose another candidate, 2 it kept the typed string where the decoder replaced it; -1 otherwise. `wait_ms`: the wait at commit, null if there was none.
*Shadow, whatever the switches say:* `unsure` 1 / 0 (-1 not computed): the decoder's decision was within the cascade threshold (default 2.5 nats) of flipping (the best hypothesis less than that above the runner-up, or the best non-literal hypothesis within it of the margin that decides about the literal); `set_mask`: bit j set = decoder candidate j (the candidates of this element, in their order) is among the best four hypotheses plus the literal, the strings the model would be asked about; `would` (filled in when the model's scores for the candidates arrive after the commit, -1 until then or without them): 0 not unsure, 1 the model would have agreed with the decoder's would-be decision, 2 it would have chosen another candidate, 3 it would have kept the typed string where the decoder replaced it; `would_index`: the candidate it would have chosen (-1 none). The model's rule: whole-word log probability + 1.3 x touch log-likelihood, replace the typed string if better by 3.0 nats (apostrophe-only forms 2.0). From `decoder.rule_version` 4 the rule is the live one, the mixture of `CascadeRule.decide` (docs/engine-decoder.md section 25): touch + 0.2 x the decoder's language model + 0.45 x the model, margin 0 (apostrophe-only 1.25). The timing stages `cascade_not_needed`, `cascade_ready`, `cascade_waited` (ms = the wait), `cascade_timeout` (ms = the wait), `cascade_unavailable` count the live decisions by outcome; `cascade_call` counts the model requests (n = strings), `cascade_model` / `llm_cascade_score` / `llm_cascade_context` their time on the worker. `would_kind` value 3 (schema 10 and later logs): the live path does not ask the decoder for this token (a number, an ineligible field or token, fewer than two taps) and the keyboard's own rules decide.

**Schema 10: relative scores, and what the tuning and timing logs are.** No absolute model score leaves the device. Every log-probability-like number of a
tuning event is stored relative to the typed string's own value in the same list, and rounded to 0.25 nat:
* the keyboard's candidates (`candidates` of the event): `lm_first_token_logprob` and `lm_whole_word_logprob` are relative to the candidate that equals the
  typed string (the first one with a value, if several), which reads 0;
* the decoder's candidates: `touch_ll`, `uni_lp`, `lm_whole_word_logprob` and `ngram_lp` are relative to the literal entry (`is_literal`), which reads 0;
* where the reference entry has no value for a field (for example the typed string was not scored by the language model), the field is relative to the first
  entry of the list that has one, which then reads 0; if no entry has a value the field is null;
* `late_gain` is a difference already; it is only rounded to 0.25 nat.
Differences between entries are what the decoder's decision and every analysis use (`score = lm + alpha * touch_ll`, margin on the difference), so nothing that
the analysis needs is lost except the rounding (at most 0.125 nat per value). `score` (the keyboard's integer suggestion score), counts, flags, indices and
milliseconds are unchanged. Events written by older versions held absolute values: they are converted when the stored file is read, so the next save and every
export hold relative values only; one document never mixes the two. The conversion is idempotent.

The order of the events is kept, and so is the order of the timing ring: **the tuning and timing logs are an ordered record of word shapes** (word lengths,
numbers of candidates, edit distances, relative scores, the day), in the order the words were typed. They contain no letter of text, but whoever has the file
can see how long the words were that were typed one after the other.

### timing

Stage `key_prior` (vb_key_priors: one computation of the key prior on its own thread, n = taps of the word so far; with the live decision on it includes the decode of the word, which the suggestions then reuse), `key_prior_failed`. Stages added with the decoder and the language-model glue: `decoder_capture` (the main thread's share of the shadow decoder at a commit, n = taps), `decoder_user_words` (one read of the user dictionaries, n = words), `llm_context_cache` and `llm_context_ipc` (the read of the text before the cursor for the language model, n = characters asked for: answered from the keyboard's own cache, or by a call to the editor application on the main thread), `store_load`, `store_save`.
Stages of the model-mixed key targets: `key_prior_model` (the letter-table lookup and mix for one key state, n = letters typed), `key_model_build` (the table of one word on the model worker, n = tokens), `key_model_stale` (a boundary answer dropped: the word had moved on), `key_shadow_model` and `key_shadow_model_failed` (the model-mixed shadow of one word, n = taps).

`stages`: per stage `{count, sum_ms, sum_n, bins}` with log-scale bins, 4 per octave starting at `bin_min_ms` (bin i covers
`bin_min_ms * 2^(i/4)` up to the next); `ring`: the last 2000 events, rows `[day, stage, ms, n]`.

**Schema 24: short words** (branch p2-shortwords; docs/engine-decoder.md, "Short words"). The decoder element gains `short_kind` (named in
`tuning.decoder_fields` after `segment`, which is now named there as well; it was written since schema 22): the typed string's class for the short-word rule
of rule version 8, a number: bit 1 (value 1) the decoder added the short-unknown bonus to it (not a lexicon word, not known through the user's dictionaries,
at most three letters), bit 2 (value 2) it is a one-letter chat abbreviation (u, r, y, k, n, c, b) and got the chat-letter bonus; 0 neither (or an older export).
No text: the analysis replays the short-word rule from it exactly where HeliBoard's candidate rows only approximate "not a lexicon word".

**Schema 37: what the word-decision learner estimates and under which version** (branch p2-learnreview; docs/engine-decoder.md section 75, "Learner review"). Export-only header fields, numbers only. Per word block `learner_word{i}_review` is `ngram;user;model;extra`: each of the first three is `estimate,low,high,se,applied` (the estimate the evidence supports, its range over the two label models, its standard error as a ratio to the touch weight, the value that acts when the switch is on) and `extra` is `skipped,rule_version,key_decision_version` (words not learned because something other than the default weights decided them, and the decision rule and key decision versions the block was gathered under); `learner_word_review_fields` names them; `learner_word_resets` counts word blocks dropped because they were gathered under another version. The fields `learner_word{i}_applied`, `_estimate`, `_defaults`, `_counts`, `_evidence` keep their names: the margins (k_word, k_unknown, k_short) in `_applied` and `_estimate` are now always the defaults (they are no longer learned), `signal_events` in `_counts` counts noticed errors only (restored, picked, corrected later, taught, where the final word differs from what acted), and `_evidence` is the effective number of words learned and the decayed number of noticed errors. Older readers ignore the new fields.

**Schema 35: the learned context weight** (branch p2-learngamma; docs/engine-decoder.md section 73, "Learning the context weight"). Export-only header fields, numbers only except one word: `key_gamma_source` (`default`, `learned` or `custom`: where the context weight in effect comes from), `learn_gamma_on` (1: the switch "Learn the context weight from my typing" is on), `learn_gamma_fields` (the names of the values below) and per mode `learn_gamma_free`, `learn_gamma_protected`: estimate, lo, hi (its 95 % interval), n_eff (effective taps after forgetting), ready (1: enough evidence), applied (the value that acts once ready and switched on), in_use (1: it decides now), taps, auto_taps, explicit_taps (labeled contested taps learned from, of them from autocorrected and from user-corrected words), fallbacks (times the monitor brought the default back), cooling_down (1: the default is back for now), default, fewest_wrong (the grid gamma with the fewest wrong keys by the labels; a diagnostic). The fields of schema 26 `learner_gamma` (applied, estimate, default) and `learner_gamma_counts` keep their names and now come from the Free estimator; the counts are now taps, explicit taps, auto taps, fallbacks (before: taps, strong, kept, changed). The learner's stored format is 2 (see section 73); a copy of format 1 keeps its word weights and drops its gamma statistics, counted in `learner_gamma_resets`.

**Schema 34: what the model costs per build and thread setting** (branch p2-spin; docs/engine-decoder.md section 71). One new object `model` inside the `battery` block, numbers only, and new counter names `cpu.m.BUILD.tN.wW.calls|wall_us|cpu_us|idle_us|words` (BUILD the app versionCode, N the thread count in effect, W 1 when the model's threads wait between pieces of work, 0 when they spin; summed over the weeks; counted whatever `vb_quiet` says). `fields` is `["build", "threads", "wait", "calls", "wall_us", "cpu_us", "idle_us", "words"]` and each row of `rows` holds those numbers: model calls under that build and setting, their wall time, the CPU time of the model's threads inside the calls, the CPU time of the model's threads outside any call (spinning, waking, load; approximate) and the words typed under the setting. `in_effect` is `{"build", "threads", "wait" (-1 when no call has been made yet), "cpus"}`. Older readers ignore the object.

**Schema 33: the key decision's context weight** (branch p2-gamma; docs/engine-decoder.md, "A custom context weight"). Four more export-only header fields, numbers only: `key_gamma_in_effect` (three decimals, e.g. `0.500`: the context weight gamma the key decision uses now, in the mode in effect: the user's own while "Custom context weight" is on (`vb_custom_gamma`), else the learned one while learned weights act, else the default 0.5), `key_gamma_custom` (`1` when it is the user's own, else `0`), `key_decision_version` (the version of the key decision's touch term, `KeyDecision.VERSION`; the learner's gamma statistics are valid for one version only) and `learner_gamma_resets` (how many learner copies read since the app started had gamma statistics of another version and were dropped). Older exports lack them: the default 0.5 and version unknown.

**Schema 32: the battery account and the quiet switch** (branch p2-quiet; docs/engine-decoder.md, "Battery"). One new top-level header field and one new top-level block, numbers only,
and new counter names (new names need no bump on their own; the block does). `quiet` (a string, "1" or "0"): the setting "Only what typing needs" (`vb_quiet`) is on at the export. While it is
on the keyboard records no tuning events, timing, tap sample, statistics, correction log or shadow data, so a window of the export in which it was on has none of them by design (the
counters `cpu.q1.*` and `words.*`, `chars_typed` still grow). `battery`: `quiet_now` (0/1), `groups` (`needed`, `decisions`, `predictions`, `measure`), `stages` (rows
`"stage:group"`), `fields` (`quiet`, `words`, `proc_us`, one `<group>_us` per group, then one `<stage>_us` per stage) and `rows`: one row for the time the quiet switch was off (quiet 0)
and one for the time it was on (quiet 1), summed over the weeks, in microseconds of thread CPU time (`words` = committed words typed or picked, `proc_us` = CPU time of the whole
keyboard process while the account was running). The same numbers are the per-week counters `cpu.q0.<stage>.us` / `cpu.q0.<stage>.n` (calls) / `cpu.q0.words` / `cpu.q0.proc_us` and the
same with `q1`. The model's stages (`llm_decision`, `llm_predict`, `llm_shadow`) are the CPU time of the threads named `vb-llm` per job, filed by purpose. Readers skip the block. The
analysis script prints it with `--battery` (section 23).

**Schema 30: which build and which model wrote a record** (branch p2-coverage; docs/engine-decoder.md, section 65). Numbers only, nothing is text and nothing is recorded
in private fields (the same gate as every other row). A counter row is keyed by calendar week, so an export that mixes builds could not say which build a figure came from; now it can:
- every decoder event (the row `tuning.events[].decoder`, fields `decoder_fields`) ends with `build` (the app's versionCode when the event was written, 0 older) and `model_marker` (the first 8 hex digits of the
  installed language model file's SHA-256 read as a number, so a value up to 4294967295; 0 when no model is installed and for older events). The marker says "the same file as before / another file", it is not an
  identity and cannot be reversed to anything but a hash prefix of a public model file;
- every sampled tap (`touch.sample.rows`, `touch.sample_space.rows`) ends with three more fields: `kt_vc` (the versionCode), `kt_why` (why no prior was ready for it: 0 ready, else a `KeyPriors.WHY_*` code, 1 running,
  2 queued, 3 superseded, 4 lock, 5 rebuild, 6 field start, 7 moved, 8 no taps, 9 failed, 10 rollover, 11 geometry, 12 behind ahead) and `kt_cause` (for the first tap of a word: what produced the state it was typed
  in, 0 other, 1 space, 2 space that corrected the word, 3 punctuation, 4 Enter, 5 Backspace, 6 a picked suggestion, 7 field or keyboard start, 8 cursor move or re-opened word; -1 not a word start). Rows of schemas 25-27
  have the 17 earlier fields only; a reader pads the three with -1;
- counters `prior.b<versionCode>.touches`, `.ready`, `.wordstart`, `.wordstart_ready`, `.model_first`, `.model_first_ready`, `.resumed`, `.resumed_model`: the `prior.*` counters of the same names, per build, so "ready at word starts" can be read
  per build (their sum over builds is the unsplit counter from this schema on); counters `prior.ws.cause.<name>` and `prior.ws.cause.<name>_ready` (first taps of a word by `kt_cause` name: other, space,
  space_corrected, punct, enter, backspace, pick, field, moved, and how many of them had a ready prior) and `prior.ws.why.<name>` (first taps of a word without a ready prior by the `prior.why.*` names).
  Also per build `keymodel.b<versionCode>.words`, `.words_all`, `.taps`, `.taps_model`, `.first_model` (the `keymodel.*` counters of the same names: words typed with the model's letter table on every tap, taps that had it);
  and `prior.resumed` / `prior.resumed_model` (the first press in a word re-opened by a cursor move, and of those with the model's letter table there; not counted with the word starts).

**Schema 28: posture** (branch p2-posture; docs/engine-decoder.md, "Posture"). Three new members of `touch`, numbers only, behind the same gate
(nothing from a private field), erased with the collected data:
- `posture`: `{"fields": ["profile", "posture", "target", "w", "sum_dx", "sum_dy", "sum_dxdx", "sum_dydy"], "rows": [...]}`: per profile,
  posture (0 two thumbs, 1 right thumb only, 2 left thumb only) and key the labeled taps' landing sums (key pitches from the printed center, as
  in `cells`), each tap weighted by the posture detector's posterior at that tap. The same taps as `cells`, split by posture; no order, no time.
- `posture_model`: 38 numbers, the detector's learned sums (`PostureLearned`: same-half movement law, cross-half two-thumb law, rollover rate,
  touch-angle histograms of each half, summed posterior); empty list before any.
- `calibration`: `{"fields": [...], "rows": [...]}`, present with rows only when the user ran the posture calibration on the data screen: one
  row per tap of a round, fields `profile, posture` (the round's label), `seq` (order in the round), `t_ms` (down time since the round's first
  tap), `gap_ms` (-1 first), `key`, `prev_key`, `dx_100, dy_100` (offset from the key's center, P x 100), `x_100, y_100` (position, P x 100),
  `duration_ms, major_100, minor_100` (P x 100), `orientation_100` (rad x 100), `pressure_100`, `rollover`. The text typed is the fixed public
  sentence of the calibration; the rows keep the order of the round (this is the only part of the export with an order, and only for that
  sentence). At most 400 rows per posture; a redone round replaces the earlier one; left out of the backup copy like the tap samples.
Counters (no schema change): `posture.*`, listed in docs/engine-decoder.md, "Posture".
**Schema 29: the replacement margin in effect** (branch p2-inspector). One more export-only header field, a number: `mix_margin_in_effect` (three decimals, e.g. `0.500`): the mixture's replacement margin as the word decision takes it for a lexicon word now: the user's own third number of "Custom mixture weights" while that switch is on and the margin is set, else the learned margin while `vb_learned_weights` acts, else the default (`CascadeRule.MIX_MARGIN`). The short-word and apostrophe extras are not part of it.

**Schema 31: numbers about the personal store** (branch p2-fragments; docs/engine-decoder.md, "Learning with doubt"). Sixteen more export-only header fields, numbers only, never a word: `personal_store_entries` (words in the store), `_known` (known to the decoder), `_once` and `_twice` (kept once or twice), `_not_in_lexicon` and `_not_in_lexicon_known` (outside every dictionary the decoder reads), `_slip_like` and `_slip_like_known` (of those, the ones that are a typo of or the beginning of a common word), `_cleanup` (the length of the one-time clean-up list on the data screen), `_doubted` (kept twice or more but not known), `_vouched` (the user vouched for them), `_fixed` (changed by hand at least once), `_band0` .. `_band3` (known words by stored frequency, 100-109, 110-119, 120-129, 130-140). Absent when the store or the lexicon was not ready at the export. Counters (`touch.counters`, as every counter): `personal.kept_suspect` (kept uses that looked like a slip), `personal.fix` (a committed word changed by hand or replaced from the strip), `personal.fix_unknown` (of those, the ones that made a word unknown).

**Schema 27: the mixture weights in effect** (branch p2-sliptail-cw; docs/engine-decoder.md, section 49). Export-only header fields, numbers only:
`mix_weights_fields` (`ngram,model`), `mix_weights_in_effect` (the two weights of the word decision as it takes them now, three decimals, e.g. `0.220,0.580`: the
user's own numbers while the setting `vb_custom_mix` is on, else the learned ones while `vb_learned_weights` is on and something was learned, else the loaded
model's catalog values) and `mix_weights_custom` (1 when they are the user's own numbers, else 0). `learner_word0_defaults` keeps recording the catalog's
values; a reader that wants the weights that decided uses `mix_weights_in_effect` when present (earlier schemas: `learner_word0_defaults`). Swipe weights are not
affected by the setting.

**Schema 26: the learner of the decision weights** (branch p2-learner; docs/engine-decoder.md, "Learned decision weights"). Header fields, strings of
numbers only (never a word): `learner_mode` (`shadow`: the switch `vb_learned_weights` is off and the defaults decide; `live`: the learned values
decide), `learner_fields` (the order of the six word weights: ngram, user, model, k_word, k_unknown, k_short). Per language-model block N (0 = least
recently used; at most three): `learner_wordN_applied` (what a decision uses with the switch on), `learner_wordN_estimate` (the shrunk, banded
estimate before the rate limit), `learner_wordN_defaults`, `learner_wordN_counts` (named by `learner_word_counts_fields`: events, signal_events,
kept_events, fallbacks, would_change, changed_user_learned, changed_user_default, changed_user_neither: judged words seen, those with the user's own
signal, kept words used, monitor fallbacks, words where the applied and the default weights decide differently, and of those whether the final word
was the learned decision's, the default's or neither), `learner_wordN_evidence` (decayed event weight, decayed signal weight). `learner_gamma`
(applied, estimate, default) and `learner_gamma_counts` (taps, explicit-label taps, kept taps used, taps where the applied gamma would choose the
other key of the two). Counts run since the last reset of the learned weights.

**Schema 25: the decision function's terms and the thumb's travel per sampled tap** (branch p2-freekeys; docs/engine-decoder.md, "One decision
function"). Every row of `touch.sample` and `touch.sample_space` gains 17 elements after `length_class`, named in the `fields` list (rows of earlier
documents load with the "none" values below). Same reservoirs (at most 20,000 and 4,000 rows), same gate (nothing from a private field), no letters
beyond the key codes the rows already hold, no order. About 45 more bytes per row in the JSON (about 1.1 MB more for full reservoirs before gzip).
- `kt_ready`: the key prior at this press: 0 not in play, 1 in play but not ready, 2 ready and the key unchanged, 3 ready and it changed the key
  (-1: a row before schema 25).
- `kt_mode`: the rule in effect when the press used a prior (`kt_ready` 2 or 3): 1 Protected, 2 Free, 3 the rule before the single function (tests
  only); 0 otherwise.
- `kt_comp`: the best competing neighbor (key code): among the keys the decision function could give this touch, other than the target, the one with
  the highest touch term; 0 when the press had no prior, the target is not a candidate key, or the competitor's touch term is more than 8 nats below
  the target's.
- `kt_lt_t_100`, `kt_lt_c_100`: the decision function's touch term of the target and of `kt_comp`, natural log x 100: -d^2 / (2 sigma^2) with d the
  distance (key pitches) from the touch to the key's learned center (to the center segment of a wide key), up to a constant shared by all keys.
- `kt_sigma_100`: the shared width sigma (key pitches x 100) that term used.
- `kt_lpn_100`: 100 x (ln P(target) - ln P(kt_comp)) under the n-gram's next-key prior (probabilities floored at 1e-4 as the function does; comma and
  period as the function sees them). `kt_lpm_100`: the same under the model-mixed prior; 0 when `kt_model` is 0. `kt_model`: 1 the model's letter table
  of the word was there for this press.
- `mv_same_dir`, `mv_same_dist`, `mv_same_dt`: the travel from the previous touch on the same half of the keyboard (the one `prev_same_key` names) to
  this touch: direction in 8 sectors of 45 degrees (0 right, 2 up, 4 left, 6 down), distance (0 below 0.5, 1 to 1.5, 2 to 3, 3 beyond, key widths),
  time between the two touches going down (0 below 120 ms, 1 to 200, 2 to 300, 3 to 500, 4 beyond); -1 none. `mv_prev_dir`, `mv_prev_dist`,
  `mv_prev_dt`: the same for the previous touch of any kind. `mv_alt`: 1 the previous touch was on the other half, 0 the same half, -1 none.
  `mv_rollover`: 1 this touch went down before the previous finger lifted.
- `kt_vc`, `kt_why`, `kt_cause` (schema 30): the build (versionCode) the press was sampled under; why no prior was ready for it (0 ready, else the `prior.why.*` code: 1 running, 2 queued, 3 superseded, 4 lock, 5 rebuild, 6 field start, 7 moved, 8 no taps, 9 failed, 10 rollover, 11 geometry, 12 behind ahead); for the first press of a word what produced its state (0 other, 1 space, 2 space that corrected the word, 3 punctuation, 4 Enter, 5 Backspace, 6 a picked suggestion, 7 field or keyboard start, 8 cursor move or re-opened word; -1 not a word start). Rows of schemas 25-27 end at `mv_rollover`.
(The same-half travel is also computable exactly from `prev_same_key`, `prev_same_dx_100`, `prev_same_dy_100` and the key table, as before; the
coarse fields add the travel from the previous touch of any kind, alternation and rollover.)
Counters (no schema change): `keyshadow.vs_off|vs_old|vs_protected|vs_free.TIER.ZONE.WHAT` and `.words` (the key each mode of "Key targets" would
have given every labeled tap whose touch had a prior, against the key the live mode gave; ZONE core, edge or punct), `keyshadow.live_MODE.words`
(the live mode). Timings (histograms): `key_label_centroids` (the moving labels' raster per state), `key_label_frame` (one animation step, main
thread), `key_shadow_modes`.

## How taps are captured (frame of the offsets)

* A tap is recorded when a key press on the alphabet layout is sent to the input logic: the finger must have gone down on the
  key that is finally pressed (sliding onto another key, long-presses that open a popup, key repeats, swipes on space and
  backspace, gestures and anything on another layout are not tap records; they are only counted).
* The position is the raw float x/y of the finger **going down**, in the keyboard view minus the view's padding (the frame
  of `Key` coordinates), before the key detector's vertical correction is applied. Down and up times are the event times
  (uptime ms). Touch major/minor/orientation/pressure are the values of the touch event at the down: on devices that do
  not report them they are 0 (counted in the zero bin of the histograms).
* The cell of a key is x: `key.x - gap/2 .. key.x + key.width + gap/2` (center `key.x + key.width/2`), y: `key.y .. key.y +
  key.height + vertical gap`. The visible key is drawn in the upper part of its cell, so a touch exactly on the visible
  center has dy of about `-vertical gap / (2 P)`; this is a constant that the per-key offsets absorb.
* P is the median over letter keys of (key width + horizontal gap); "keyboard width" is the keyboard's occupied width (the
  view is narrower than the screen in one-handed mode).
* Words typed in fields without a composing word (suggestions off, as in password fields) produce no word events: their
  letters are not buffered at all and `words_skipped.*` only counts words of fields that do compose (email, URI, the app's own fields, locked device; never password, incognito or no-learning fields).
* Stages recorded: `suggest` (every suggestion computation, n = typed length), `keyboard_start` (onStartInputView),
  `keyboard_show` (onWindowShown), `store_load`, `store_save`. Other code adds stages with `Timing.record(stage, ms, n)`, and
  adds a stage to one tuning event with `VbCollect.attachStage(eventId, stage, ms)`.

## Where the data lives

`files/vibeboard/collect.bin` in the credential-protected storage of the app (`/data/user/N/...`, not the device-protected
default), AES-256-GCM with a Keystore key that needs an unlocked device; excluded from backup and device transfer. Nothing
leaves the device except through "Export logs", and, only when the user switches them on or uses them, the backup copy and the backup
file (see "Backup copy and backup file" below).

File header (version 2): `"VBC"`, `0x02`, key kind (0 = LOCKED, 1 = OPEN); the header is the GCM AAD. Version 1 files (`"VBC" 0x01`) were always LOCKED.
The LOCKED key (Keystore, unlocked-device-required) is used while the phone has a secure lock screen; without one the Keystore
refuses that key, so the OPEN key (same AES-256-GCM, no unlocked-device requirement) is used. When the situation changes, the next save
re-encrypts with the right key and deletes the other. A save that fails is shown in the data screen ("Not saved: reason"), counted as
timing stage `store_save_failed`, and retried at the next save interval. The keyboard also shows a one-line notice in the suggestion strip when it appears (about 1 s after the field starts, only before the user has typed, gone after 6 s or when suggestions replace it; tapping it opens the Vibeboard data screen) if data is not
being saved (at most every 24 h) or is saved without lock-screen protection (once); `vb_collect_warnings` switches that off. Toasts are not used: Android hides them for apps without notification permission.

Tuning events of words without tracked taps (a tapped prediction, a word typed while touch collection is off, an untracked word) stay open
for the same window as any other word (two further committed words, field left, keyboard hidden, 30 s idle), so that language-model
fields attached late (`attachLm`, `attachStage`, which return false once the event is closed) still end up in the logged event.

## Backup copy and backup file (learned data)

Not part of the export document. Both carry the *learned* part of the stores in the formats the stores merge: the statistics as the
gzip of this schema's document with `touch.sample`/`sample_space` empty (and their seen counters 0) and empty `tuning` and `timing`
(everything else is kept: profiles with key tables and hit offsets, cells, confusion, race, near_edge, `swipe_fit` sums, counters
including the swipe counters, histograms); the learned capitals as the gzip of the `caps.bin` text; the personal store as its tables (words, pairs, triples with counts, last day and uses; **without** the hourly delta buckets). Import is `StorePayload.mergeOlder` (statistics add up
with profile ids remapped; capitals: what is on the phone is newer and wins; personal store: counts and uses add up).

- Backup copy (`vb_backup_learned`, default false): `files/vb_backup/stats.vbt`, `caps.vbt`, `personal.vbt` in the credential-protected storage, in the
  backup set (the exclusions cover `vibeboard/` and `llm/` only; no BackupAgent). Plain. Container: `"VBT"` `0x01`, 16-byte instance id,
  payload length (int), CRC-32 of the payload (int), payload. The instance id is random, kept in `noBackupFilesDir/vb_backup_id` (never
  backed up) and written into every copy; a copy whose id differs from the phone's (or when the phone has none) came from another
  install and is merged then deleted; the phone's own copy is left alone; a damaged copy is deleted. Written after a successful store
  save, at most once an hour, only while the setting is on; deleted when it is switched off, on "Erase collected data" and on "Forget
  learned capitals"; a restored copy is merged and deleted even when the setting is off.
- Backup file of the pre-release 0.3.0-rc2 (no longer made; still restored through "Backup and restore", which recognizes the header): `"VBP"` `0x01`, iterations (int, now 600000), salt (16), IV (12), AES-256-GCM ciphertext+tag; the first 36 bytes are the
  AAD; key = PBKDF2-HMAC-SHA256(passphrase UTF-8, salt, iterations) 256 bit. Plaintext: part count (byte), then per part: ordinal (byte,
  0 statistics, 1 capitals, 2 personal store, 3 corrections, 4 learner weights), length (int), the same bytes as the backup copy's payload. No passphrase or key is stored.

## Learned capitals (stored on the device, never exported)

`vb_learned_capitals` (default on) lets a word that the user keeps typing with capitals (GPU, NASA, iPhone, a name) come out in that
form when it is typed in lower case. The words behind it are **stored on the device, never exported**: they are not part of the export
document, not in the logs, not in logcat and not in the editor trace.

- File: `files/vibeboard/caps.bin`, next to `collect.bin` (so inside the folder that is excluded from backup and device transfer),
  written by the same `SecureStore` (AES-256-GCM, same file layout, own Keystore keys `vb_caps_v1` and `vb_caps_open_v1`).
- Content: for each word that has been typed with a capital at least once, the case-folded word and its last 12 observations (the
  form typed, or "~" for lower case). At most 3000 words; the least recently used are dropped. No other word is stored: a word that
  was only ever typed in lower case has no entry.
- What is observed: a word the user typed and committed (space, punctuation or a tap on the typed word in the strip) in an ordinary
  text field, only where the keyboard's own learning is on. Nothing is observed in password fields, fields that ask for no suggestions
  or no personalized learning, in incognito mode, with "personalized suggestions" off, for gestures, or for a word that was committed
  only because the user left it. A word the keyboard corrected or the user picked from the strip is no evidence either way.
- Evidence for a capital: an all-caps form of at least 2 letters (anywhere, also under Caps Lock that the user switched on), a capital
  inside the word (iPhone), or a first-letter capital in the middle of a sentence. Nothing typed in a field that forces capitals (all-caps input type) is evidence, capital or lower case. A first-letter capital at the start of a sentence
  (field, line, after . ! ? or an opening quote) or put there by automatic capitalization is neutral. A lower-case use counts against the
  capital forms, but only for words that already have an entry: lower-case uses before the first capital are not counted.
- Rule: a form is learned when it is among the last 12 observations at least 3 times and its weight (1 for the newest observation, 0.8
  times less for each older one) is more than half of all weights. One tap on the typed word after a correction does not unlearn a form,
  two do.
- Settings > Vibeboard data shows the number of learned words (never the words) and "Forget learned capitals"; "Erase collected data"
  clears them as well.

## Personal language store (stored on the device, never exported)

`vb_personal_store` (default on) keeps the words the user types and keeps, and the word pairs and triples they repeat, to rank next-word
suggestions and corrections (dev.vibeboard.engine.personal, dev.vibeboard.personal). **Stored on the device, never exported**: not part of
the export document, not in the logs (they get only the numeric codes above), not in logcat and not in the editor trace.

- File: `files/vibeboard/personal.bin` (inside the folder excluded from backup and device transfer), written by `SecureStore` (AES-256-GCM,
  same layout, own Keystore keys `vb_personal_v1` and `vb_personal_open_v1`; usable only while the device is unlocked where it has a lock
  screen). A snapshot of aggregates, rewritten at most every 2 minutes while it changes and when the keyboard hides; no append log (a log
  of small appends would keep the order of what was typed).
- Content (gzip of a binary format, `PersonalModel.encode`): magic `VBPS`, version 1, flags; the words (UTF-8, case-folded, effective
  count as a float, day of last use, uses); the pairs and the triples (indexes into the words, count, day, uses); in the file only, the
  hourly delta buckets of the last 25 clock hours: per hour, an unordered set of (entry, amount, uses). Counts fade on a word clock (one tick
  per kept word): half-life 30,000 kept words. Compaction (at every save): buckets older than 25 hours are dropped, pairs and triples used
  once and last used more than 7 days ago are dropped, entries that faded below 0.02 (words) or 0.05 (pairs, triples) are dropped.
- What is recorded: a word is kept when the keyboard learns the next word or the field ends, unless the keyboard unlearned it first
  (Backspace into it, a reverted autocorrection, a rejected suggestion) or the next word was committed in its place; a pair or triple only
  for words typed one after the other in the same field and sentence. The same gating as HeliBoard's history dictionary plus: nothing with
  `vb_personal_store` off, with "personalized suggestions" off, in password, no-learning, incognito, e-mail-address, web-address and the
  app's own fields, or while the device is locked; tokens with no letter, three or more digits, a letter-digit mix of 8+ characters, @ or
  ://, other symbols, more than 24 characters, or a case pattern that flips three or more times in 8+ characters are not stored and break
  the chain. A word is known to the decoder (protected as typed, in its trie of user words) from its second kept use, or at once when the user
  restored it (rejected its correction); in e-mail and address fields the store is not used at all.
- Settings > Vibeboard data, section "Your words": the switch (switching it off asks whether to delete the store), the numbers of words,
  pairs and triples (never a word), "Forget about the last hour" (subtracts the buckets of this clock hour and the previous one), "Forget
  the last day" (all buckets), "Forget everything I typed" (memory, file and backup copy at once). "Erase collected data" clears it too;
  HeliBoard's "remove suggestion" removes the word with every pair and triple containing it.

## Review my corrections (stored on the device, never exported)

The correction log's viewer (`vb_correction_log`, debug, off by default) is also a review screen: a tap on an entry offers four teaching actions, each
undoable from the entry, and the learned-corrections list (Text correction screen) shows everything taught with "Forget". What each stores:

| Action | Stored for the correctors (`files/vibeboard/corrections.bin`) | Stored in the log's own file (`files/vibeboard/corrlog.bin`) |
|---|---|---|
| "This correction was wrong, never make it" (an entry where a correction acted) | blocked pair `B` typed, committed word | mark `wrong: true` |
| "It should have been …" (a one-tap candidate or a typed word) | the learned pair typed -> word, its corrections in the entry's position raised to at least 4 and three times what is counted against it (automatic at once), marked `T` (taught) | mark `label: 1`, `final`, `pos`, `added` (for an exact undo) |
| "Keep this word as typed" | protected string `P` typed; with "Add to my words" also a kept and known word in the personal store (`personal.bin`), as after a restore | mark `label: 2`, `final` = typed, `personal` (the word was new to the store, so an undo removes it) |
| "The final text was right" | nothing | mark `label: 3`, `final` = the logged final word |

- **Blocked pairs and protected strings** are text: they live in the learned corrections' file next to the pairs, under the same rules: encrypted with
  that file's Keystore keys (`vb_corr_v1`, `vb_corr_open_v1`, usable only while the phone is unlocked), in the folder excluded from backup and device
  transfer; in the learned-data backup copy and backup file (part `CORRECTIONS`) only with "back up learned data" on; "Forget" in the list removes one,
  "Forget all" and "Delete everything collected" remove them all. File lines after the pairs: `T\ttyped\tword` (a taught pair), `B\ttyped\tword`
  (blocked), `P\ttyped` (protected); the header stays `VBCORR1` and older readers skip these short lines. At most 2000 blocked pairs and 2000 protected
  strings (the oldest go first). The numbers-only export gets their counts only.
- **Marks** (the per-entry flag) are one more encrypted frame in the correction log's own file, a JSON object
  `{"mark": key, "wrong", "label", "final", "pos", "added", "personal", "t"}` where key is `r<ref>` (or time, typed string and previous words for entries
  written before format 2); the newest mark of an entry holds its whole state (an undo writes a mark with nothing set). "Clear correction log" deletes
  them with the entries; it does not take back what was taught (the list does). The log's "Export to file" writes each entry with a `taught` object
  (`wrong`, `label`: should_have_been / keep_as_typed / final_was_right / none, `final`) instead of the marks.
- **Nothing is created from private fields**: the log has no entries from password, e-mail, address or no-learning fields, incognito or while collection
  is suspended, and every action starts from an entry. The block list and protected strings are applied in every field: they only ever leave the typed
  string.
- **Who respects them** (`LearnedCorrections.blocks`): HeliBoard's own autocorrection and the forced corrections (automatic I, text replacements) in
  Suggest, the decoder (`LiveDecoder.decide`: the typed string stays), the missing-space repair (`SpaceRepair.inSuggest` / `atCommit`: no split) and the
  learned pairs themselves (a blocked pair is neither used nor learned again).

**Schema 36: lead histograms and the one writer's rounds** (branch p2-repairs; docs/engine-decoder.md section 74). No new fields, only new counter names (numbers only): `strayspace.lead.VARIANT.BLOCKER.FIRST.BUCKET` (VARIANT `mid` or `end`, BLOCKER `joined`, `margin`, `noreading`, `other`, FIRST `t` or `c`, BUCKET `none`, `m20`, `m10`, `m5`, `m2`, `m0`, `p2`, `p5`, `p10`, `p10up`: the one-word reading's lead in nats), `spacefix.lead.BLOCKER.BUCKET` (BLOCKER `margin`, `known`, `stock`, `other`) and `save.round.typing|hide|trim|low_memory|destroy|shutdown` (rounds of writes of the stores). Rule version 21 (word-end stray-space margin 4).

**Schema 39: the age of the model's letter table at the first tap of a word** (branch p2-spacetouch; docs/engine-decoder.md section 82). Counters, numbers only: `prior.first_age.KIND.R.BIN` and
`prior.first_age.KIND.P.BIN` count the first taps of a word (model loaded, key priors in play) by the age of the table's request at the tap, in bins, with the table there (`R`) or not yet
(`P`); `KIND` is who asked first: `start` (the commit of the word before), `spec` (the touch-down of Space or a mark), `strip` (the strip's next-word prediction), `other`; `prior.first_age.N`
counts first taps where nothing had been asked in the word's slot. The export-only key `key_table_first_age_edges` lists the bins' lower edges in milliseconds ("0,25,50,75,100,150,200,300,500";
the last bin is open). New counters (no schema change): `pred.spec.asked` (requests at the touch-down), `pred.spec.hit` / `pred.spec.hit_ready` (taken over by the commit; the answer already there),
`pred.spec.wasted` with `pred.spec.wasted_differs|moved|expired|replaced` (the reason), `pred.spec.wasted_ran` (the model had answered before it was dropped), `pred.spec.aborted` (aborted in the engine
before it ran or while it ran), `pred.spec.failed`, `pred.key_table_spec` (commits that found their request already made); timing stage `key_spec_main` (the main thread's share of one request at a touch-down).
Analysis: `--tableage` of scripts/vibeboard_decoder_shadow_analysis.py (section 25).

**Schema 38: why the model was not used for a word** (branch p2-warmstart; docs/engine-decoder.md section 77). The decoder row's `cascade` element has a 14th number
`model_why`: 0 the model could be asked (loaded and its context warm), 1 off or not installed, 2 not loaded, 3 loading, 4 loaded but its context of the field not ready,
5 the engine gave up on it (failed load, block, load guard), -1 not recorded; it is the state at the word's last live decision (at the commit for a word the decoder did
not decide). New timing stages: `llm_wake` (n 1: the wake had to load the model), `llm_wake_ready` (ms from the wake to the warm mark), `llm_load_unfinished`,
`llm_load_auto_retry`, `llm_load_refused` (counts of load-guard events; ms = the count in the marker).

**Schema 40: two models at once** (docs/engine-decoder.md section 84). The decoder row's last element `dual` (named in `tuning.decoder_fields`; it follows
the elements of the earlier schemas) is null where the comparison model was off or nothing was recorded for the word, otherwise an array of eleven numbers
`[status, live_index, cmp_index, live_over, cmp_over, live_in_time, cmp_in_time, live_ms, cmp_ms, matched, how]`:
`status` 1 compared (both models answered), 2 skipped because the live model had work queued, 3 skipped because the comparison model was not loaded, 4 asked but no
answer when the event closed (fields the model did not produce are -1 or null). `live_index` / `cmp_index`: index in the decoder row's
`candidates` list (the typed string is the candidate with `is_literal` 1) of the reading each model's rule would commit, -1 none. `live_over` / `cmp_over`: how far the
best other reading is past the margin that model's rule needed, in nats at 0.25 steps; above 0 the typed string is replaced; null unknown. `live_in_time` /
`cmp_in_time`: 1 the model's answer was there by the commit plus the wait budget, 0 not, -1 unknown; the comparison model's flag is hypothetical, as if it had been the
live model (the live turnaround with its own call time replaced by the comparison model's). `live_ms` / `cmp_ms`: each model's own call time in ms, null unknown.
`matched`: which reading equals the text the user finally kept: 0 neither, 1 the live model's, 2 the comparison model's, 3 both (the two agree), -1 final unknown.
`how`: how the word ended: 0 kept, 1 restored (undone), 2 fixed later, 3 taught, -1 unknown. Only words the live model was asked about carry the element. Numbers only:
no strings. Readers of older documents find no `dual` name in `decoder_fields` and treat it as null.

New counters (numbers only; counted like every counter while taps are collected): `dual.words` (words with a dual element), `dual.compared`, `dual.skipped_busy`,
`dual.skipped_not_ready`, `dual.no_answer` (the four statuses), `dual.agree` / `dual.disagree` (compared words with the same / a different reading);
the comparison worker's own requests `dual.asked`, `dual.answered`, `dual.busy`, `dual.not_ready`, `dual.failed`, `dual.preempted` (aborted by a live request);
the cost of each model's calls `dual.live.calls`, `dual.live.wall_us`, `dual.live.cpu_us` and `dual.cmp.calls`, `dual.cmp.wall_us`, `dual.cmp.cpu_us` (CPU = the CPU time
of that model's threads, microseconds); and the next word on a sample, each model's own top words after the same text: `dual.pred.sampled`, `answered`, `late`,
`unused`, `dropped`, `n` (compared samples), `live1`, `live3`, `cmp1`, `cmp3` (the actual next word was the model's top 1 / among its top 3), `only_live1`, `only_cmp1`,
`only_live3`, `only_cmp3` (hit by one model only); same layout as `prevmsg.*`. New timing stages (numbers only; the mean is `sum_ms / count`, the value is in the ms
field): `dual_pss_both_mb`, `dual_pss_one_mb`, `dual_rss_both_mb`, `dual_rss_one_mb` (process memory in MB with both models loaded / only one).

**Schema 41: what the user fixes by hand** (docs/engine-decoder.md section 87). The decoder row gains a 31st element `fix` (named in `tuning.decoder_fields`): null for a word that
stood as committed, otherwise for a word the user changed by hand afterwards or whose correction was restored, an array of thirteen numbers
`[how, rank, lead, cls, corr_cls, dict, len, typed_status, typed_uses, typed_fixes, asked, in_time, posture]`. `how`: 1 restored, 2 picked from the strip, 3 re-opened and committed as
another word, 4 changed otherwise. `rank`: the final word's index in the decoder's FULL ranking at the decision (0 first; -1 not a candidate). `lead`: its score minus the score of the word
the decoder output, nats at 0.25 steps (null: not a candidate). `cls` / `corr_cls`: edit class from the typed string to the final word / to the committed word: 0 the same string, 1 one
letter for a neighboring key's, 2 one letter for another, 3 one extra letter, 4 one letter missing, 5 two adjacent letters swapped, 6 a doubled letter single in the other string, 7 space only,
8 apostrophe only, 9 hyphen only, 10 capital letters only, 11 two or three edits, 12 anything else. `dict`: bit 1 the final word is in the main dictionary, bit 2 in the user's store (a user word of the decoder at the
decision, or known to the personal store now; never the keyboard's history). `len`: its letters. `typed_status`: -1 no store in use, 0 absent or kept once, 1 known, 2 doubted, 3 vouched (the typed string, at the decision); `typed_uses`,
`typed_fixes`: 0..15. `asked`, `in_time`: 1 / 0, -1 not recorded. `posture`: 0 two thumbs, 1 right, 2 left, +3 one thumb assumed without knowing which. Numbers only: no strings. Readers of older
documents find no `fix` name in `decoder_fields` and treat it as null. New counters: `personal.fix_pending` (a string was rejected right after it was typed, so no fix was counted against it),
`personal.fix_pending_known` (the same for a string the store knows).

**Schema 44: Balanced** (branch p2-bigkeys2; docs/engine-decoder.md section 96). Export-only header field `learn_gamma_balanced` (the same fields as `learn_gamma_free`, for the mode Balanced); `kt_mode` gains the value 4 (Balanced).

### settings

Schema 45. `{"version": 1, "entries": [...], "omitted": [...], "unlisted": N}`: the keyboard's preferences in effect, so that a configuration can be reviewed from an export.
One entry per preference the code defines (HeliBoard's and Vibeboard's `vb_` ones; unset ones are at their default): `key`, `type` (`bool`, `int`, `long`,
`float`, `choice`), `value` (switches 0/1), `default` (null where the code supplies none) and `changed` (1 differs from the default, 0 equal, null unknown).
Only switches, numbers and choices are written. A string preference is written (`choice`) only when it is on the allowlist in `SettingsBlock.CHOICES`
(a closed set of values) and holds one of them. Every other string, every string set and everything that can hold the user's text (text shortcuts,
toolbar and key codes, pinned clipboard items, layout and file names, a model file's name) is left out: its key (never a value) is in `omitted`, so a
reviewer knows it exists. A string setting added later is omitted until it is put on the allowlist on purpose. `unlisted` counts stored keys that are
neither defined by the code nor start with `vb_` (their names could be typed by the user); they are not named. Older documents have no block.
Since defaults generation 1 (docs/engine-decoder.md section 107) an install made before it keeps its old defaults as stored values: for a setting whose default changed, a stored value equal to the OLD default reads `changed` 1 although the person never touched it. The entry `vb_defaults_generation` (int, no default, `changed` null) tells which generation the install has seen (absent: before generations).

**Schema 46: the touch term with a tail** (branch p2-audit2; docs/engine-decoder.md section 102, "A touch term with a tail"). Export-only header fields, numbers only: `key_touch_tail` (1: the option "Touch term with a tail" is on and the key decision uses the tail), `key_decision_versions` (six numbers: the key-decision version each block of the context weight's learner is stored with, Free, Protected, Balanced with the single Gaussian, then with the tail; `KeyDecision.version`), `learner_gamma_seeded` (labeled taps of the tap sample learned by blocks re-estimated since the app started, `LearnerSeed`), and `learn_gamma_tail_free`, `learn_gamma_tail_protected`, `learn_gamma_tail_balanced` (the learner of the context weight of the touch term with the tail, the same fields as `learn_gamma_free`; it learns whichever term is in effect). From this schema on, `learn_gamma_free`, `learn_gamma_protected` and `learn_gamma_balanced` are always the single Gaussian's. New counters (no schema change needed, listed here): `touch_tail.STATE.MODE.WHAT` and `touch_tail.STATE.MODE.WHAT.plain`: STATE `off` (the single Gaussian decides, the tail is computed in shadow) or `on`; MODE `protected`, `balanced`, `free`; WHAT `taps` (labeled letter taps with a context prior), `differs` (the two touch terms chose different keys), `tail_right`, `gauss_right` (of those, the term whose key equals the label); `.plain`: the same for words kept as typed, whose labels are the decided key unless the user fixed it. The learner's stored format is 4 (each context-weight block with its mode, touch term and version; format 3 is still read).

**Schema 47: the comparison of key-target modes** (branch p3-modes; docs/engine-decoder.md "Comparing the key-target modes on every tap"). Export-only header fields, numbers and fixed identifiers only: `compare_modes` (1: the measurement switch "Compare key-target modes" is on), `compare_modes_configs` (the eight configurations in order: `protected_gauss`, `protected_tail`, `balanced5_gauss`, `balanced5_tail`, `balanced6_gauss`, `balanced6_tail`, `free_gauss`, `free_tail`; `gauss` the single Gaussian, `tail` the touch term with a tail, `balanced5` / `balanced6` Balanced with the context lead capped at 5 / 6 nats), `compare_modes_acting` (the configuration in effect, or `none`), `compare_modes_gamma` (the context weight each configuration uses now, in that order), `compare_modes_cap` (the cap of each, nats), `compare_modes_learn_fields` and `compare_modes_learn` (each configuration's learner of the context weight in shadow, separated by `;`: estimate, lo, hi, n_eff, ready, in_use, taps), `compare_modes_seeded` (taps of the tap sample those learners started from since the app started). New counters (no schema change needed, listed here): `modes.ACT.taps` (labeled taps with a context prior evaluated; every configuration evaluates each), `modes.ACT.replay_differs` (the replay of the configuration in effect gave another key than the touch did), per configuration `modes.ACT.CFG.differs`, `.cfg_right`, `.act_right`, `.center_lost`, `.learned`, per pair `modes.ACT.pair.A~B.differs`, `.a_right`, `.b_right` (pairs: `balanced5_tail~free_gauss`, `balanced6_tail~free_gauss`, `balanced5_gauss~balanced6_gauss`, `balanced5_tail~balanced6_tail`, `protected_tail~protected_gauss`, `balanced5_tail~balanced5_gauss`, `balanced6_tail~balanced6_gauss`, `free_tail~free_gauss`), each also with `.plain` (words kept as typed); ACT is the configuration in effect when the tap was labeled, CFG a configuration; `differs`: its key is not the one the configuration in effect gives (for a pair: A's and B's keys differ); `cfg_right` / `act_right` (`a_right` / `b_right`): of those, the label is its key / the other's; `center_lost`: the tap is in the central half of its printed key, the label is that key, and the configuration gives another key; `learned`: decided with its shadow learner's weight. Also `modes.dropped` (a full queue dropped the tap), `modes.failed`, `modes.seeded`. Timing stage `modes_shadow` (the background thread's time per batch, n = taps).

**Schema 48: tap position and key group** (branch p3-maint; docs/engine-decoder.md section 122, "How often the context changes a key, by tap position and key group"). Export-only header fields, fixed identifiers only: `kpos_positions` (`field,word,later`), `kpos_who` (`dec,prt`), `kpos_groups` (`digit,top,home,bottom,rare,space,other`), `kpos_whats` (`taps,ready,changed,wrong,harm,help`) and `kpos_rare` (the rare letters, `qzxj`): the vocabulary of the new counters, so that a reader needs no source. Counters (no other change): `kpos.POSITION.WHO.GROUP.WHAT`. POSITION: `field` the first tap after a field started (or the keyboard was shown), `word` the first tap of any other word, `later` every later tap of a word. WHO: `dec` the key the keyboard decided, `prt` the key printed under the touch point (the stock detection's key). GROUP of that key: `digit`; `top`, `home`, `bottom` the letter rows (the top letter row is `top` whether or not a number row sits above it) without the rare letters; `rare` q z x j; `space`; `other` (punctuation, other letters, unknown). WHAT: `taps` (labeled taps made with key targets in play), `ready` (the context was ready for the tap), `changed` (the context changed the key from the plain rule's), and of the changed taps `wrong` (the final text says the decided key was not the intended one: the labeling of the `keyshadow.*` counters), `harm` (the plain rule's key was the intended one and the decided key was not) and `help` (the decided key was the intended one and the plain rule's was not). They are made where the labels of the key-target shadow are made, so they follow its rules: only fields that are collected from (never a password, e-mail, address, incognito or other private field), only words whose final text is known, only taps made with key targets in play (a word typed with them off has none); numbers only, nothing stored that is text. Older documents have none of them.

**Schema 49: "Trust taps more in acronyms"** (branch p3-acronym; docs/engine-decoder.md section 125; setting `vb_acronym_trust`, on by default; rule version 33). Every row of `touch.sample` and `touch.sample_space` gains one element after `kt_cause`, named `kt_acro` in the `fields` list: 0 the tap was in an ordinary word; otherwise the kind of acronym-like word, 1 Caps Lock on, 2 at least two capitals typed with Shift (the automatic capital at a sentence start does not count), 3 the typed prefix starts a learned all-capitals word, plus 4 when the reduced context weight decided the key (the setting on), plus 8 when the other rule (the full weight while the setting is on, the reduced one while it is off) would have decided another key; -1 in rows of earlier documents. New counters (numbers only, under `touch.counters`): `acro.words_detected` and `acro.words_detected.caps_lock|capitals|learned` (words whose first acronym-like tap was of that kind), `acro.words` and `acro.words.CLASS` (labeled words with an acronym-like tap, by the word classes of `words.CLASS`), `acro.taps`, `acro.taps.wrong` and `acro.taps.KIND` (labeled taps in such words; the key pressed was not the label), `acro.differs.on.n|reduced_right|full_right|neither` and the same under `acro.differs.off.` (taps where the reduced and the full weight give different keys, with the setting on and, as a shadow, off; how often the final text agreed with the reduced weight's key, the full weight's key, neither), `acro.suppressed.decoder|autocorrect` and `acro.would_suppress.decoder|autocorrect` (a replacement of an acronym-like typed word was left out, once per word; with the setting off, as a shadow). Same gate as every tap row: nothing from a private field. No letters are stored.

**Function keys** (branch function-key-targets; docs/engine-decoder.md section 128; no schema change). Only with the option "Key targets over function keys" on, and only in fields that are collected from: counters `fnkey.all.BIN` (first decisions of touches with a ready context; BIN `start` at a word start, `inside` inside a word), `fnkey.KEY.BIN.WHAT` (KEY `shift`, `symbols`, `language`, `emoji`, `backspace`, `enter`; WHAT `intended`, `slip`, `unknown` for presses the key got, `taken_kept`, `taken_back`, `taken_unknown` for touches in its cell that went to another key) and `fnkey.KEY.expected` (thousandths: the sum of the slip probabilities of the presses with a known outcome). They are what the option learns from, so they are kept with "Only what typing needs" on as well. No text, no order, no time.

## The share export

`dev.vibeboard.collect.ShareExport`, reached from Settings > Your data and privacy > "Share statistics with the developer". A second, much smaller document for people who send their numbers to the developer. It is **opt-in and manual**
(nothing is built before the screen is opened, nothing is written to a shared place before the tap on Share, and the app has no internet permission: the person chooses the app that sends the file) and it is **built by an allowlist from the normal export**, not by removing what looks private:
the builder reads the document of `CollectCodec` and writes a new one that contains only what its rules let through. Every field, row, counter, setting or section that is not on the list is left out and counted in `dropped`, which the screen shows;
a field added to the normal export later stays out until someone adds it to the list on purpose (`ShareExportTest` plants marker strings in every place of the normal export that can hold text and asserts that none reaches the share export, and that a new counter or header field does not).
The finished text is checked once more against the same rules (`ShareExport.verify`) before it is shown, written or shared; a text that fails is never used.

```
{ "kind": "vibeboard-share", "share_schema": 1, "source_schema": 48,
  "install_id": "16 hex digits", "app_version": "0.3.2-dev1", "build": N, "android_sdk": N, "screen_class": "small|phone|tablet", "exported_week": 202649,
  "dropped": N, "dropped_in": ["header", "tuning", ...],
  "header": {numeric fields of the decision learners and the comparison of modes: strings that are numbers or lists of numbers, or one of a closed set of words},
  "keys": {"97": "a", ...}, "profiles": [...], "touch": {...}, "timing": {...}, "settings": {"entries": [...]} }
```

* `install_id`: random, made on first use, kept in a file of the app's private storage (not in the settings, so not in a settings backup), replaced by "New identifier" on the share screen. Two files with the same identifier can be linked; nothing else links them.
* `exported_week`: the ISO week (`year*100 + week`) of the share; no day number, no time. `screen_class` comes from the smallest screen width in dp (under 360 small, under 600 phone, else tablet); `android_sdk` is the API level.
  Never in the file: the device maker or model, pixel sizes (`width_px`, `height_px`, `pitch_px`, `row_height_px`), the geometry signature, the app's package name.
* `header`: only the numeric fields (learned corrections that acted, the learners' estimates and counts, the context weight in effect, the comparison of key-target modes' numbers) and three closed-vocabulary words (`key_gamma_source`, `learner_mode`, `compare_modes_acting`).
  Left out: `device`, `app_version`, `exported_day`, every `*_fields` list, the personal store's numbers (`personal_store_*`), the number of stored learned-correction pairs, `kpos_rare`.
* `keys`: code to name; a name is one letter or digit of any script or one of space, apostrophe, comma, period, backspace, enter, shift, symbols, other.
* `profiles`: `id`, `landscape`, `one_handed`, `split`, `floating`, `number_row`, `layout` (a short list of well-known layouts, any other reads `other`), and the geometry in key pitches: `key_table` rows `[code, cx_p, cy_p, width_p, height_p]` and `hit_offsets` rows `[code, offset_x_p, offset_y_p, n, space_edge_p]` (px of the normal export divided by the pitch, three decimals).
* `touch`: `cells` (the landing statistics of `touch.cells`, summed over the weeks and the speed bins: columns `profile, tier, target, ctx` and the sums of `CELL_FIELDS`, seven significant digits), `confusion`, `race` (rows and `gap_edges_ms`), `near_edge`, `counters` (`[week, name, n]`) and `histograms` (names `interval_ms, duration_ms, major_p, minor_p, orientation_rad, pressure`).
  **Counter names** pass only if they match `ShareAllowlist` (fixed identifiers of the code; `#` in a name is a number); left out on purpose: the counters of what kinds of things were typed (handles, sigils, addresses), of the fields typed in (`words_skipped.*`) and of the personal store (`personal.*`).
  Left out: `sample`, `sample_space` (per-tap rows with the previous key, which would spell letter pairs), `swipe_log`, `bksp_log`, `calibration`, `posture`, `posture_model`, `swipe_fit`.
* `timing`: `stages` (count, sum, bins) of the stopwatches named in `ShareAllowlist`, and the two bin constants; no ring of timed events.
* `settings`: the entries of the settings block whose values are switches (0 or 1), numbers up to 1,000,000 in size (a time stamp or an id is larger and stays out) and choices that are in `SettingsBlock.CHOICES`; `omitted` (the keys of text settings) and `unlisted` are not shared.
* Left out entirely: `tuning` (the word-shape logs), `battery`.

Size: a typical file is a few tens of kilobytes (about 40 KB for 20,000 synthetic taps; real use has more counters, still under 200 KB). `dropped` is the number of named fields and rows of the normal export that were left out (about 30 for an ordinary phone).
The share screen shows the exact text in a scrollable view, the size, the number left out and the identifier, and hands that same text to the share sheet as `application/json` through a file provider whose only folder is the cache's `share/` folder (older shares are deleted when a new one is written).
