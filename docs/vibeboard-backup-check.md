# Acceptance check: learned data comes back after backup and restore (emulator, local transport)

Needs a debug build (for `run-as`), an emulator image with the local backup transport (a "Google APIs" image), and `adb`.
Package `dev.vibeboard.keyboard`. Everything below is `adb shell` unless stated.

1. Backup on, local transport, a lock screen (so the Keystore key that protects the stores is the unlocked-device one):
   `bmgr enable true`; `bmgr transport com.android.localtransport/.LocalTransport` (`bmgr list transports` shows the name);
   `locksettings set-pin 1234`.
2. Install the APK, enable and select Vibeboard, open Settings > Your data and privacy and switch on **Include learned data in Android backup**.
3. Teach it: in a text field type a sentence with the same capitalized word in the middle four times ("we saw NASA today"), and about 300 more
   letters. Hide the keyboard (this saves the statistics). Wait 25 s (the capitals are saved 20 s after a change). The data screen shows
   "Learned capitals: 1 words" and the tap counts; note them. Typing `nasa ` now gives `NASA `.
4. The copies exist: `run-as dev.vibeboard.keyboard ls -l files/vb_backup` lists `stats.vbt` and `caps.vbt`. Switch the setting off and on
   once: the folder empties and refills (off means no copy).
5. Back up while the phone is locked: `input keyevent 26` (screen off, PIN set), then
   `bmgr backupnow dev.vibeboard.keyboard`: expect `Backup finished with result: Success`.
6. `exit`, then on the host: `adb uninstall dev.vibeboard.keyboard`. Take the token from `bmgr list sets`. `adb install` the same APK, and
   before opening it: `bmgr restore <token> dev.vibeboard.keyboard`.
7. Restored files are there but not yet imported: `run-as dev.vibeboard.keyboard ls files/vb_backup` shows both copies;
   `ls files/vibeboard` shows nothing (the encrypted stores are not part of any backup).
8. Unlock, enable and select the keyboard, open a text field (the import runs about 4 s after the keyboard starts; give it 10 s). Then:
   - `ls files/vb_backup` no longer shows the restored copies (they were merged and deleted; fresh ones appear after the next save);
   - Settings > Your data and privacy shows the same learned-capitals count and the same tap counts as in step 3 (plus anything typed since);
   - typing `nasa ` gives `NASA ` again (learned capitals are back);
   - personal hit regions are back: Export logs, open the file's `profiles[].hit_offsets` (host side, after `adb pull`): non-empty with the
     same `n` as before the restore; with the debug overlay on, the key regions are the personal ones from the first tap.
9. Different screen: repeat 6 after `wm size 1080x1800` (and `wm size reset` afterwards). The data screen then shows 2 profiles; the old
   statistics are kept under their own profile and only keys at the same place use them; the swipe sums count at once.
10. Off check: switch the setting off, `bmgr backupnow`, uninstall, install, `bmgr restore`: no `vb_backup` folder, no learned capitals.
11. Backup file: make the backup under Advanced > Backup and restore (with the Android-backup switch OFF as well as ON) before step 6, restore it after a fresh install (no `bmgr restore`):
    the counts return and the settings come back. An older passphrase file (`VBP` header) is restored through the same Restore button: it asks for the passphrase; a wrong passphrase or a file with one byte changed shows a message and changes nothing.
