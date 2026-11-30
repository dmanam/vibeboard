# Vibeboard documentation

Start with the [README](../README.md) (what the project is, how to build it, how to import a language model) and
[PRIVACY.md](../PRIVACY.md) (what the keyboard stores on the device and what an export contains). The documents in this folder are
the detail behind them.

## Where to start, by question

| You want to know | Read |
|---|---|
| What data is stored, where, how to see it, how to delete it | [PRIVACY.md](../PRIVACY.md), then the data format in [vibeboard-collect-schema.md](vibeboard-collect-schema.md) |
| How the word decoder, the personal word store, the key targets and the language-model cascade work and how well they were measured | [engine-decoder.md](engine-decoder.md) (see "How to read engine-decoder.md" below) |
| How swipe typing works and how it was measured | [engine-swipe.md](engine-swipe.md) |
| Where a number in the code comes from (public data, geometry, simulation, or a stated assumption) | [constants-provenance.md](constants-provenance.md) |
| How to check by hand that learned data survives a backup and restore | [vibeboard-backup-check.md](vibeboard-backup-check.md) |
| Licenses and credits | [NOTICE](../NOTICE), [LICENSE](../LICENSE), [README.md](../README.md#license) |
| HeliBoard's own features and layouts | [README-HeliBoard.md](../README-HeliBoard.md), [layouts.md](../layouts.md) (they describe HeliBoard, not this project) |

## How to read engine-decoder.md

It is a long, numbered design log (one section per piece of work, in the order the pieces were built), not a manual. Words such as
"branch p2-...", "build phase2a-..." and "rule version N" are the maintainer's internal labels; ignore them. Read in this order:

1. Sections 1 to 7: what the decoder is, the data it was fitted on, the simulator and what simulation cannot show.
2. Section 8 (shadow mode) and section 9 (the decoder as the autocorrect decision): what runs on the phone by default and what is off.
3. Sections 11, 12, 16, 19 and 22: the background n-gram, the user's own words, the optional language model and the personal word store.
4. Section 20 and the later "key targets" sections: how the keyboard decides which key a touch belongs to.
5. Everything else on demand: each section states its setting and its default.

Defaults are stated in each section heading, for example "(`vb_personal_store`, default on)". The settings screens are
Settings > Typing accuracy, Swipe typing, Language model, Your data and privacy and, for debugging aids, Developer.

## Conventions

- American spelling in everything written (see the README).
- Stored keys, counter names and export field names keep the spelling they were first given, so old data stays readable.
- Design notes are added as a new numbered section at the end of engine-decoder.md; changes to the export format are documented in
  vibeboard-collect-schema.md together with a schema number.
