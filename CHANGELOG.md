# Changelog

All published versions of Vibeboard, newest first. Every one so far is a pre-release (a test build for friends, not a finished release);
see "Versioning" below. The full release notes are on the repository's Releases page.

## Versioning

Version names look like `0.3.1-rc7`. The part before the dash is the plan: `0.3.1` is the release the pre-releases lead up to. `rc` means
"release candidate": a build the maintainer thinks could be the release, offered for testing; `rc7` is the seventh of them, and a later number
replaces an earlier one. `dev` (for example `0.3.2-dev1`) means a development build between releases, which is not published as a release.
Until a version has no dash, expect bugs and changes from one build to the next. Builds are signed with one release key, so each installs over
the one before it as an ordinary update and keeps what the keyboard learned.

## Not yet in a published build (on the main branch)

These changes are in the source, built and tested, and will come with the next pre-release. Development builds (`0.3.2-devN`) and the
release candidates built from `main` (`0.3.1-rc8`) are not published as releases.

- **Share statistics with the developer (optional).** Settings > Your data and privacy > "Share statistics with the developer" makes a small
  file of numbers only (how taps land on the keys, how often corrections act, which switches are on; no text of any kind, no device model),
  shows you exactly what it holds, and only if you tap Share hands it to Android's share sheet. Nothing is sent by the keyboard, which still
  has no internet permission.
- **Trust taps more in acronyms** (Settings > Typing accuracy, on by default). In a word that looks like an acronym or initialism (Caps Lock on,
  two or more capitals typed with Shift, or the start of an acronym you have typed before) the keyboard leans less on its guess of the next
  letter and the word correction leaves the word alone, so "the LLM and the GPU" stays as typed.
  The key-shape picture and the moving labels follow it: they are drawn with the same reduced weight from the moment the word becomes acronym-like until it stops.
- **Setup asks how the keys should adapt** (Balanced, the default, or Free), with a picture of each, after the language model step and before the switch to the keyboard. Skipping the step keeps Balanced; the choice can be changed later in Settings > Typing accuracy > Key targets.
- The language model's answer for the word you are typing comes before the model's key table for the next word.
- More tests before a release: the keyboard at rest with the shipped settings and every combination of changed defaults are checked, so that
  the distorted key areas of 0.3.1-rc2 cannot return unnoticed. No default setting changed.
- For people who build the project: JDK 21 is documented as the requirement (the unit tests need it); a Nix development shell (`flake.nix`);
  a test no longer writes to the home folder; the inherited HeliBoard contribution guide was replaced by this repository's CONTRIBUTING.md; issue
  and pull request templates, SECURITY.md and this changelog. Thanks to dmanam for pull requests #1, #2 and #4.

## 0.3.1-rc7 (2026-11-30, pre-release)

- Fixes a serious problem of 0.3.1-rc2: on a new install, in an empty text field, the number keys shrank to small patches and the letters
  likely to start a message (t, i, w) reached up between them, so taps on the lower part of a number key could type the letter below.
  The experimental wide touch model ("Touch term with a tail", Settings > Developer) is off again by default, and the number row is now
  decided by where the tap lands in every key-target mode.
- No forced capital after an abbreviation: "Main St. is" stays as typed (titles, street words, month and weekday abbreviations, "etc.", "vs.",
  initials; English only).
- The first text field shows suggestions at once after the keyboard starts, from a small list of common sentence starters that ships with the app.
- The optional second ("comparison") language model runs at the lowest priority so it cannot slow the main one.
- The sliding-off-a-key long-press menu has a slider, "How far the finger must slide"; the period key's menu has "?" and "!" in English fields.
- A text box on a web page in Firefox is an ordinary field again.
- New switch "Move keys in address fields" (Settings > Typing accuracy), off by default.
- With key borders, key targets and key shapes all on, key borders follow the key areas.
- The optional data export counts, as numbers only, how often key areas change at the first tap of a field and later; nothing typed is stored.

## 0.3.1-rc2 (2026-11-30, pre-release)

- The README shows the keyboard in action in two short clips.
- "Add each key's own letter to its long-press menu" now works at once, without a restart.
- "Show key shapes" is on for new installs and moved to Settings > Typing accuracy, next to Key targets.
- One backup instead of two: Settings > Advanced > Backup and restore makes a single file with settings, typing history, clipboard history and
  everything learned. It is not encrypted; keep it private. The old password-protected files can still be restored.
- A word typed after the automatic space that follows a period (the "com" of "example.com") is no longer learned as a sentence start.
- Auto-capitalization has two new options: capitalize the first word of a message, and after a line break (both on, as before).
- New option "Correct the word when Enter is pressed" (on, as before).
- On Android 15 and later, key vibration follows the phone's vibration switches.
- Better starting accuracy for the key areas before the keyboard has learned your own values, tuned on typing from other people.
- Per-posture key centers wait until both one-thumb calibration rounds are done.

## 0.3.0-rc2 (2026-11-29, pre-release)

The first published build (it follows an earlier candidate that was not published).

- Web and e-mail addresses typed in ordinary text keep their small letters ("www.site.com" stays as typed).
- Nothing typed in an address or e-mail field is learned as a word any more.
- New installs: the emoji key is on and the keyboard follows the phone's light or dark theme.
- The model file picker opens in Downloads; the setup screen offers the language model before it asks to switch keyboards, and shows a picture
  of the keyboard; "Continue without a model" is a clear choice.
- Settings search understands more everyday words.
- The first text field after start-up gets its next-word suggestions.
- Swipe typing (off by default, experimental) picks the right word first slightly more often.
- In the default key-target mode (Balanced) the keyboard leans a little more on the word you are likely typing.
- "Forget everything I typed" and "Erase collected data" also clear the typing history and the clipboard history.
- Sturdier start-up: if one start-up task fails or is slow, the keyboard still starts.
