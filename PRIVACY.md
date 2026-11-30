# Privacy

Vibeboard is an experimental, personal keyboard (see README.md). This page says what the code does, as of the version in this
repository. It is not a legal policy and not a promise about future versions. The exact data format is in
[docs/vibeboard-collect-schema.md](docs/vibeboard-collect-schema.md); if this page and the code disagree, the code is right and the
page is a bug.

## Summary

- The app has **no INTERNET permission** (none is declared in the app or `:llm` manifests). It cannot send anything over the network by itself.
- By default it **records statistics about your typing on the device**: where your taps land, how fast you type, what the suggestion
  logic did with each word, as numbers. It does not store the text you type, with these exceptions: the word store of "learned capitals", the
  **personal language store** (your words and frequent word pairs and triples, with counts, and also words typed after a leading sign such as `@`, `#` or `/`, and web addresses; below), the
  **learned corrections** (a typed string and the word you corrected it to, with counts; below) and the **correction log**, a debug aid that is off by default and does keep text (below).
- Nothing leaves the device unless **you export a file by hand** and then move it somewhere yourself, **or you tap Share on the optional "Share statistics with the developer" screen** (below), **or you leave "Include learned
  data in Android backup" on** (it is on by default; see "Backup of learned data"), which puts your settings, typing history, clipboard and a plain copy of the learned data into the app's
  Android backup (Google backup and phone-to-phone transfer), **or you make the backup file** (Settings > Advanced > Backup and restore: one plain file, not encrypted) and move it somewhere yourself.
- Two more places that hold what you typed or copied come from HeliBoard and are **plain, not encrypted**: its **typing history** (the words you type and the pairs you repeat, one file per language) and its **clipboard history** (on by default: what you copy, kept 10 minutes unless you change that). Both are in the Android backup and in the settings backup file; "Forget everything I typed" and "Erase collected data" clear them (see "Inherited HeliBoard features" and "Turning it off and erasing").
- The exported file is **not anonymous and not free of information about what you wrote**: see "What an export contains and what it reveals".
- You can turn each part off and erase everything from Settings > Your data and privacy.

The text in the app's data screen says that mostly numbers are stored and lists the four places that hold words (the learned capitals, the personal store, the learned corrections and the correction log); the data screen's list is meant to match this page (the screen "What the keyboard has learned" lists the entries of the personal store, the learned capitals, the learned corrections and the words of HeliBoard's typing history, only on the device, and stores nothing of its own; the clipboard history is not in that list, it is on the keyboard's clipboard screen), and if it does not, this page and the code are right. The data screen's text also names the two plain places above.


## What is recorded, and when

This section is about what Vibeboard records itself (the statistics and its own stores). HeliBoard's typing history and clipboard history follow their own rules, given under "Inherited HeliBoard features". Recording happens only while you type in an ordinary text field. **Nothing at all is recorded in password fields** (every kind, PIN and visible-password fields
included, also while the device is locked): not the text, not a count of words, not a timing, not a log line. **Nothing is recorded** (the words are only counted by field type, without
their text) in fields that ask for no personalized learning, incognito mode (also the keyboard's "always incognito"
setting), e-mail-address and web-address fields, the keyboard's own settings fields, and while the device is locked.
In fields where an app asked for no suggestions the keyboard may show suggestions (the "Always show suggestions" setting, on by default) but learns and records nothing there.

Defaults are on, except where stated. All of it is on the device; "Export logs" is the only way it is copied out.

| What | Content | Default |
|---|---|---|
| Touch statistics (`vb_collect_touch`) | Sums and counts per key: the offset of each tap from the key center, tap timing and gaps, touch size and pressure as the screen reports them, which keys were confused, key races, counters (words typed by class, backspaces, autocorrections fired and undone, suggestion picks by slot, ...). Grouped by keyboard geometry (screen size, layout, key table) and by ISO week. | on |
| Tap sample (`vb_collect_tap_sample`) | A random sample of up to 20,000 labeled taps (and up to 4,000 space-bar taps): target key, key pressed, offset, intervals to the previous tap, touch size. In random order, no timestamps. | on |
| Suggestion log (`vb_collect_tuning`) | The last 5,000 word boundaries: for each, the day number, word length, the candidates' scores relative to the typed word, which one won, whether it was undone or fixed later. Since schema 14 also, as small buckets: how much text the model had as context (tokens and words), whether that context was warm, where the word stood in the field and sentence, and for next-word predictions which of the three shown words came from your history, the keyboard's word pairs or the model, their relative scores, how fast the model answered and which of the three you tapped. Since schema 15, for suggestions and decoder decisions, whether the personal language store contributed and its rounded factor. No letters. | on |
| Timing log (`vb_collect_timing`) | The last 2,000 timings of keyboard stages (suggestion computation, keyboard start, decoder, language-model reads), with the day number. | on |
| Word decoder, shadow mode (`vb_decoder_shadow`) | Runs the experimental decoder next to the keyboard and adds numbers about what it would have done to the suggestion log. Changes nothing you see. Words are compared in memory while the event is open and are not stored. | on |
| Learned capitals (`vb_learned_capitals`) | **Words.** For every word you have typed with a capital at least once (GPU, NASA, iPhone, a name): the lower-case word and its last 12 observations (the form typed, or "~" for lower case). At most 3,000 words, least recently used dropped. A word that was only ever typed in lower case is not stored. | on |
| Personal language store (`vb_personal_store`) | **Words and short word sequences.** Every word you type and keep (case-folded), with a count that fades as you type more (half-life about 30,000 typed words); the word pairs and triples you typed one after the other, with their counts, kept once they repeat (a pair or triple used once is dropped after about a week); the first word you type after a sentence end, a line break or at the start of a message, counted alone and together with the one word before that boundary (for example the name you write after "Thanks," and a line break), under the same rules as the pairs; the day each entry was last used; and, for the last 25 hours only, how much each entry grew in each clock hour (unordered within the hour). A word counts only once you keep it: it is learned when the next word is typed or the field ends, and a word you delete or correct right away is not learned (the corrected word is). **Also kept in this store, as entries of their own** (same gate, same rules, kept once they repeat; they appear in the counts and are deleted with everything else here): the word typed right after a leading sign `@` or `#` (a handle or a tag), stored with the sign in lower case, at most 64 characters; the word typed right after `/`, `!`, `$`, `:`, `.` or `-` at the start of a token (a command, a name, a shortcode), stored with its sign, and also counted as an ordinary word (so `/test` typed often teaches the plain word "test"); and **web addresses** typed in ordinary text fields (not in address fields): scheme (if typed) and host in lower case and at most the first path segment as typed (`https://example.org/docs` of `https://example.org/docs/a/b`), stored as one entry per address; anything deeper, the query and the fragment are dropped, and an address with a user name or password in front of the host is not kept. Not stored: numbers, anything with three or more digits, mixes of letters and digits of 8+ characters, e-mail addresses, ordinary words over 24 characters; text you did not type yourself (the field's existing content, pasted or clipboard text, text other apps insert). Nothing is recorded in the fields listed above, with HeliBoard's own learning ("personalized suggestions") off, or with this switch off. Used to rank next-word suggestions and corrections. | on |
| Learned corrections (`vb_learned_corrections`) | **Pairs of words.** When you change a word you typed into a small variant yourself (an apostrophe, a letter or two), within two minutes in the same field: the typed string (lower case) and the word you changed it to, with fading counts (half-life 90 days) of how often you corrected it and how often you left it, kept apart for the first word of a sentence and elsewhere, and the hour of the last change. Nothing else: no context words, no time line. Corrections the keyboard made by itself are not stored. At most 1,000 typed strings. Not recorded in the fields listed above, with HeliBoard's own learning off, while the phone is locked, or with this switch off. The list is on the Text correction screen, with "Forget" for each pair and "Forget all". The export gets only the number of pairs and counters (corrections counted, automatic corrections kept and undone, which way a correction was seen). | on |
| Personal hit regions, space-bar edge | Use the touch statistics to move key regions. They store the offset table they built (numbers) inside the same data. | on |
| Context-aware key targets (`vb_key_priors`) | Near the border between two keys, the tap goes to the key that is likelier next in the word being typed, computed in memory from the decoder (dictionary, the user words it already reads, the previous two words). Nothing is stored about the words; it adds counters only (how often the prior was ready, how often it changed a key, how often such a key was deleted right after) and a timing stage. Never in password, incognito, no-learning, e-mail or URI fields. | **off** |
| Key targets over function keys (`vb_function_key_targets`) | Counts only, in the touch statistics: how often Shift, 123, the language key, Emoji, Backspace and Enter were pressed on purpose, by accident or unclear. To tell, the keyboard looks at the next few keys in memory (for Backspace also the one character it deletes, forgotten once the next keys tell what the press was, or with the field); no key or text is stored. Only in fields that are collected from; erased with the touch statistics. | **off** |
| Editor trace (`vb_debug_editor_trace`) | A debugging aid. The last 4,000 calls between the keyboard and the app's text field, in memory only: lengths, positions, flags, key codes of key events, a 16-bit fingerprint of some texts, and the **package name** of the app of each text field. Kept in RAM, cleared when switched off, written only when you export or copy it. | **off** |
| Learned decision weights (`vb_learned_weights`) | **Numbers only.** What the keyboard estimates, from words you correct, pick or keep, about how much to trust your taps against the language models, with counts (file `learner.bin`, encrypted; in the backup copy and file only when those are used). Learned in every field where something may be kept; the switch only decides whether the values act. Deleted with "Reset learned weights" and with everything else. | on |
| Correction log (`vb_corrlog`, developer settings) | **Text.** A debugging aid: for every word that a corrector changed or wanted to change, or that you changed afterwards: the typed string, up to two previous words, what each corrector would have made of it and what you finally kept (file `corrlog.bin`, encrypted). Never in the export or in any backup; cleared with "Clear correction log" in its viewer, and with "Erase collected data". Not recorded in the fields listed above. | **off** |
| Debug overlay | Shows live numbers on screen. Nothing is stored. | off |

Other things the code does with your words, in memory only: the decoder reads your user dictionary, your keyboard history and (with the
contacts permission that HeliBoard already asks for) contact names, to know which words are yours. A short-term word memory keeps the
suggestions of recent words until the field changes or the keyboard closes. Neither is written to the statistics.

Three later additions store nothing new that holds words. **Long-press symbols use** (Settings > Typing accuracy) adds three counters (long presses per
choice in effect, how many the choice moved to another key, how many a second choice would have moved), numbers only. The **one combined ranking of
the next word** (your own words, the language model and the dictionary are ranked together for the suggestion strip) is computed in memory; it adds
counters of how often the strip was redrawn (numbers only) and writes no words. The **Decision inspector** (Developer settings, off) shows those
rankings and the arithmetic of word decisions on the screen for the current position only, and drops them at the next key; nothing is stored or exported.
The screen **"What the keyboard has learned"** (Your data and privacy) only lists, on this device, the entries that the personal store, the learned
capitals, the learned corrections and HeliBoard's typing history (kind "Typing history", with the time each word was last used) already hold, with a "Forget" button for each; it creates no data of its own. "Forget" on a word of the personal store also removes that word from the typing history.

## Where it is stored

- The statistics are one file, `files/vibeboard/collect.bin`, the learned capitals another, `files/vibeboard/caps.bin`, the personal language store a third, `files/vibeboard/personal.bin`, and the learned corrections a fourth, `files/vibeboard/corrections.bin`, in the app's
  private storage (the credential-protected area, not the device-protected one). All are encrypted with AES-256-GCM using a key in the
  Android Keystore that needs an unlocked device. If the phone has no screen lock the Keystore refuses that key, a second key without the
  unlocked-device requirement is used, and the data screen and the suggestion strip say so.
- The folder `vibeboard/` (the encrypted stores), the folder of the language model `llm/` and `gesture_data/` are **never** in an Android backup or a device transfer, whatever the switch says; the backup agent `VbBackupAgent` (`dev.vibeboard.collect`, rules in `BackupPolicy`) decides at backup time what else goes, following the one switch "Include learned data in Android backup" (`vb_backup_learned`, **on by default**). **On:** everything else the app has, as `allowBackup="true"` always meant: the settings, the typing history the inherited HeliBoard code keeps (its history and user dictionaries), the clipboard history and its database, custom layouts, and the plain copy of the learned data in `vb_backup/` (below). **Off:** the settings only, with no typing history, no user dictionaries, no clipboard and no learned data. The imported language model is in neither position (it is hundreds of megabytes: import it again on the new phone).
- Encryption protects the files at rest from other apps and from someone reading the storage. It does not protect against code running
  inside the app, a rooted device, or a person using your unlocked phone and the export button.

### What the personal language store can and cannot reveal

Someone who could read `personal.bin` (or the backup copy or file, if you made one) would learn **which words you use and roughly how
often**, **which word pairs and triples you repeat** (for example a phrase you often type, a name next to a word), **which words you
often start a sentence, a line or a message with, and after which word** (for example a name after "Thanks," on its own line), and the day
each was last used; from `personal.bin` alone, also **which clock hour of the last day** an entry was used in. It holds **no sentences and
no order of your words** beyond the pairs, triples and starts themselves, no time finer than the hour, no field or app, and nothing older than
the counts. The word you are typing and the link to the word before it exist only in memory.

**Previous message as context (`vb_prev_message_context`).** When an app empties its text field after you send a message and you type the
next message in the same field, the keyboard gives the language model (switch on by default) the last one or two messages (each on its own line) as context for
its next-word suggestions. Those messages are held **in memory only**: never written to a file, a log, a backup or an export; dropped five
minutes after the last use, when you switch to another app or field, when the screen turns off or the phone is locked, and when the switch is
turned off; never taken from or used in the fields listed above. The store is never written to a log, logcat, the editor
trace or any export; the suggestion log records only whether it contributed to a suggestion or correction and how strongly (a rounded
factor), never the word. It is read and written only while the phone is unlocked; while it is locked nothing is learned and nothing is used.

## Backup of learned data

The encrypted files cannot be backed up as they are (their Keystore keys never leave the phone, so a copy would be unreadable on a new
phone). What the keyboard learned can be carried to a new phone in two ways: the Android backup (on by default, switch below) and a backup file you make yourself (off until you use it).

**1. "Include learned data in Android backup" (`vb_backup_learned`, default ON).** While it is on, after the stores are saved (at most
once an hour, so the copy can lag behind the stores by up to an hour: a backup taken in that time carries the state of the last copy) the keyboard writes a copy of the learned data to `files/vb_backup/` (`stats.vbt`, `caps.vbt`, `personal.vbt`, `corrections.vbt`, `learner.vbt`), a folder that is *not*
excluded from backup, so Android's normal backup (Google backup, phone-to-phone transfer) includes it. The copy contains:
the touch statistics (numbers per key and keyboard geometry: offsets, spreads, counters, near-edge counts, the personal swipe sums, and the posture calibration rounds: numbers per tap; no text, no tap sample, no logs) and the learned
capitals (**the words themselves**, with their last 12 observations), and the personal language store: **your words and your frequent word
pairs and triples, with your handles, tags and web addresses, in readable form, with their counts and last-used day**, the learned corrections (typed strings and what you changed them to) and the learned decision weights (numbers) (not the hourly part, so "forget the last hour" on a new phone
cannot remove what came from a copy). It is **a plain file, not encrypted by the keyboard**, because a
key that stays on the old phone could not open it on the new one.
  - On the phone it is protected like HeliBoard's own dictionaries are: by Android's file encryption (readable only after you unlock the
    phone once after boot, and not by other apps); it is **not** protected by the keyboard's unlocked-device Keystore key, so it is weaker
    than `collect.bin` against a rooted device or a backup tool.
  - In Google's backup it is protected the way the rest of the app's backup is: on current Android with a screen lock the backup is
    encrypted with a key derived from your lock-screen secret; **without a screen lock Google can read it**. In a phone-to-phone transfer it
    is encrypted in transit. `adb backup`, where still possible, writes it unencrypted to the computer.
  - After a restore the keyboard merges the copy into the encrypted stores under the new phone's key the first time it starts, never
    overwriting anything that is already on the phone, and deletes the copy; then it writes its own. Statistics made on a different screen
    are kept under their own keyboard profile and are used only for keys that sit at the same place on the new keyboard.
  - Switching the setting off, "Erase collected data", "Forget learned capitals" and "Forget everything I typed" delete the copy on the phone at once ("Forget the last hour / day" and removing a suggestion rewrite it). Copies already
    uploaded to Google's backup are not under the app's control and age out under Google's rules.
**2. The passphrase backup file of an earlier version** (the pre-release 0.3.0-rc2 offered "Make a backup file" on this screen; it is gone: there is ONE backup, number 3 below). Such a file can still be restored: the one Restore button recognizes it by its first bytes and asks for its passphrase only then. It holds the learned data (statistics without sample and logs, learned capitals, the personal language store, the learned corrections and the learned weights), encrypted with the passphrase typed when it was made (PBKDF2-HMAC-SHA256, 600,000 iterations, AES-256-GCM). Restoring it adds its data to the phone (never overwriting; a wrong passphrase or a damaged file changes nothing). Importing the same file twice counts its statistics twice.

**3. The backup file** (Settings > Advanced > "Backup and restore"; Your data and privacy has a row that opens the same dialog). This is THE backup: one zip file written to a place you choose, **not encrypted, and it contains your vocabulary**: the settings, custom layouts and dictionaries, the typing history and the clipboard (as in HeliBoard) and, always (whatever the switch above says: that switch is about Android's own backup only), the plain copies of the learned data (`vb_backup/*.vbt`, the same files the Android backup carries: **your words, pairs, triples, handles and addresses in readable form**). Restore takes this file, or an older passphrase file (number 2). Restoring a zip brings the settings, history and clipboard back at once and merges the learned data into the keyboard's encrypted stores at its next start; what is on the phone is never overwritten, and the encrypted stores and the model already on the phone stay. A file from an earlier version has no learned data and restores as before. Settings named `vb_test_*` and `vb_debug_*` are not restored. The zip is made from the learned data as it is at the moment you make it (nothing is left on the phone) (it stops with a message if they cannot be read, for example while the phone is locked). It is about 25 KB for a few hundred typed words; restoring it after a reinstall (also with a different signing key) brings back the learned words, capitals, sign words, addresses, learned corrections, key centers and spreads, posture calibration, the context weight and the settings; the language model file, the tap sample and the suggestion and timing logs are not in it.

## Inherited HeliBoard features

Vibeboard still contains HeliBoard's own features, and they are not changed by the statements above. Two matter for privacy, and both are **plain and not encrypted**:

**Typing history** (HeliBoard's "history dictionary"). The words you type and the word pairs you repeat, with counts and the time each entry was last used, in one binary dictionary per language, `files/UserHistoryDictionary.<language>.dict`. It is used for suggestions and is on while HeliBoard's "personalized suggestions" is on. Nothing is added to it in password fields, in fields that ask for no personalized learning, in incognito mode, and in address and e-mail fields (URI and e-mail input types). It has no age limit of its own (old entries fade). The words are readable to anyone who can read the file (they are not scrambled). It is in the Android backup and the settings backup file (see "Backup of learned data"). It is listed on the screen "What the keyboard has learned" (kind "Typing history"), and cleared as described under "Turning it off and erasing".

**Clipboard history** (HeliBoard's, "Enable clipboard history", **on by default**). What you copy while the keyboard runs: the text (or, if you switch that on, images and other files) goes into the database `databases/heliboard.db` (files in `files/clipboard/`), plain. Kept for the "History retention time" you set under Settings > Preferences (**10 minutes by default**; up to 120 minutes, or until removed), except pinned clips, which stay until you unpin and delete them. The retention time is applied when the keyboard starts, at the start of every text field, when you leave the clipboard view, when a clip is added, and by a timer set for the moment the oldest clip is due (before this version it was applied only when a clip was added or the clipboard view was opened, so a clip could stay in the database for as long as nothing was copied; a row was found 26 minutes after a 10-minute limit). While the keyboard is serving a **password field, a field that asks for no personalized learning, or an incognito field** (the keyboard's incognito switch, "always incognito", or an app that asked for no suggestions), **a clip that is copied is not added to the history**; nor is a clip that the app that copied it marked as sensitive. The clip itself stays in Android's own clipboard, which is Android's. (The field is the one the keyboard served last: a clip copied after you left a private field and before another field starts is judged by that last field.) The clipboard history is in the Android backup and in the settings backup file (also with its pinned clips). Clear it: "Clear clipboard" in the clipboard view and swiping a clip away (unpinned clips), "Forget everything I typed" (unpinned clips), "Erase collected data" (everything, pinned clips too), or switch the clipboard history off in Settings > Preferences (this stops recording; entries already there leave when their retention time is over). Deleting rows also rewrites the database file so that the text does not stay in its free space.

HeliBoard's **gesture data gathering** (an upstream research feature that stored swiped words with their traces in the app database and offered
to share them) is removed from this fork: it has no screens or strings, nothing can switch it on, and the database upgrade deletes its table
(see `GestureDataGatheringSettings.AVAILABLE` and `VbNoGestureDataTest`). Vibeboard's own swipe typing is a different thing and does not store traces.

## What leaves the device

Nothing, unless you act (or leave the Android backup on, which it is by default: see "Backup of learned data"):

- **Export logs** (Settings > Your data and privacy) writes one gzip-compressed JSON file through the system file picker, to a place you choose.
- **Share statistics with the developer** (same screen, optional) shows you a numbers-only file and, only when you tap Share, gives it to Android's share sheet; you choose the app that sends it (see "Sharing statistics with the developer (optional)").
  What happens to the file afterwards is up to you.
- The editor trace can be saved to a file or copied to the clipboard. A clipboard is readable by clipboard managers and, on some Android
  versions, by other apps.
- The language-model file is downloaded by **your browser**, from a link the app opens; the app only imports the file you chose.
  The browser's connection is the browser's.

## What an export contains and what it reveals

The export is the same document that is stored on the device (docs/vibeboard-collect-schema.md), plus the app version, the export day
number, and the device description (manufacturer and model) and Android version. It contains the statistics and samples above, the
suggestion and timing logs, every keyboard geometry used (screen size in pixels, layout name, one-handed or split mode, key table), and the
offset tables of the personal hit regions. It does **not** contain: typed text, words, the learned capitals, the personal language store, or raw touch sequences.

It is not anonymous. In particular:

- **The suggestion and timing logs are an ordered record of word shapes** (word lengths, numbers of candidates, edit distances, relative
  scores, the day), in the order the words were typed. There is no letter of text in them, but whoever has the file can see how long the
  words were that were typed one after the other. A person who suspects a particular text can check whether its word lengths match.
- The statistics describe how you hold and use the phone: which thumb lands where, whether you type one-handed, your typing speed, your
  error and autocorrection-undo rates, which keys you confuse, how often you use backspace and swipe on the space bar. This is personal,
  can recognize you across files, and says something about the phone, the layout and the screen you use.
- Day and week numbers show on which days and in which weeks you typed, and how much.
- The device model and screen geometry can identify the phone.

Treat an export like a recording of how you type, and do not publish or share one without thinking about that.

## Sharing statistics with the developer (optional)

Settings > Your data and privacy > "Share statistics with the developer" makes a second, much smaller file, for people who want to help tune the defaults. It is **opt-in and manual**: nothing is built, written or sent until you open that screen, and nothing leaves the phone until you have read the file there and tapped Share, which hands the exact file you saw to Android's share sheet; you choose the app that sends it (the keyboard itself still cannot send anything, it has no INTERNET permission). The file is made by an allowlist from the normal export, so only numbers and fixed identifiers get through: counts and sums (where your taps land on each key, which keys are confused, how often each correction acted, how long the keyboard's steps take), the settings' switches, numbers and choices, the key layout in units of the key width, the Android version, a rough screen class (small, phone or tablet), the app version, the week, and a random identifier that you can replace at any time. It **never** holds a word or any text, learned entries, fragments or fingerprints of text, app names, the phone's maker or model, the screen's pixel size, text settings, or any time finer than a week; everything that is not on the list is left out, and the screen shows how many items were. Two files carry the same identifier until you make a new one, so they can be linked to each other, and by nothing else. The developer uses the files in aggregate (pooled numbers, to choose better defaults) and never publishes a person's file or its rows. It is still a description of how you tap, how fast and how accurately you type, and in which weeks. The format is in docs/vibeboard-collect-schema.md ("The share export").

## Turning it off and erasing

- Settings > Your data and privacy has one switch each for touch statistics, tap sample, suggestion log, timing log and the shadow decoder. Switching
  off stops new recording; **it does not delete what is already stored**. Personal hit regions need the touch statistics to improve.
- The "Learn capitals" switch (category "Vibeboard typing" in the Text correction settings) turns learned capitals off. "Forget learned capitals" on the data screen deletes the words.
- "Learn my words and phrases" (section "Your words" on the data screen) turns the personal language store off: nothing is learned or used from then on, and you are asked whether to delete what is stored (and the typing history with it). The same section shows only counts (words, pairs, triples) and has "Forget about the last hour", "Forget the last day" and "Forget everything I typed"; each deletes at once, in memory and on disk, and what each reaches is:
  - **Forget everything I typed**: the personal store, the learned decision weights, the typing history of **every language** (the dictionaries in memory and their files), the clipboard clips that are **not pinned** (pinned clips are things you chose to keep: only "Erase collected data" removes them) and the plain backup copy of the personal store. The learned capitals, the learned corrections and the statistics are separate (their own buttons and "Erase collected data").
  - **Forget about the last hour** (this clock hour and the one before) and **Forget the last day** (the last 25 hours): in the personal store what it learned in those hours, and from the typing history **every word whose entry was last used in that time**. HeliBoard's history keeps the time of last use for each entry, so this can be done: a word you typed long ago and typed again in that time goes too (its entry carries the later time), and a pair of two older words stays; the files are rewritten at once, without the removed words. The clipboard history is **not** touched by these two (clips leave by their retention time, "Clear clipboard" or the other two buttons). The plain backup copy of the personal store is rewritten without the removed words.
  - Removing a suggestion with HeliBoard's long press, and "Forget" on a word in "What the keyboard has learned", remove the word from the personal store with every pair and triple that contains it, and from the typing history of every language.
- "Erase collected data" on the data screen deletes all statistics and logs, the learned capitals, the personal language store (words, pairs, triples, handles, tags and addresses), the learned corrections, the learned decision weights and the correction log, **the typing history of every language, the whole clipboard history (pinned clips too) and every plain copy for the Android backup**, on this device, and cannot be undone. A backup that Android or Google already made, and a settings backup file you wrote, are not changed: they keep what they held then. The learned corrections can also be removed one by one or all at once on the Text correction screen, and the correction log in its own viewer.
- Uninstalling the app deletes its private storage (and its folder on shared storage, if any). Files you exported are yours to delete.

## Crash reports

When the keyboard or its settings crash, a text file `crash_report_<date>.txt` is written to the app's **private folder** (`no_backup`, which Android does not back up; if that is not available yet after a restart, to the device-protected files folder). Reports written by older versions are in the app's folder on shared storage (`Android/data/<package>/files/`). A report holds: the thread name, the app version, the phone's brand and device name, the Android version, the system language, the stack trace (code locations, no typed text) and the last 100 lines of the keyboard's own log. It is never sent anywhere. The settings tell you when reports exist ("Crash report files found": **ignore**, **delete** them, or **get** them, which writes a zip file to a place you choose); uninstalling deletes them. The settings open with a bad or hostile request from another app (a screen name that does not exist, a link that is not a readable dictionary file, a file that is too large) by saying so or by ignoring it, not by crashing.
- To delete the language model: Settings > Language model > Delete model.

## Changes

This page describes this version of the code. When the recorded data or the export changes, the schema document and this page should be
updated together; if you find a difference, please treat it as a bug.
