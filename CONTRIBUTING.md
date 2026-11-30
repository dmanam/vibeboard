# Contributing to Vibeboard

Vibeboard is a personal project, maintained by its owner with AI assistance. Issues and pull requests are welcome, from friends who build
their own branches and from people who found the project by chance. They are reviewed when time allows, which can be days or weeks. Small,
focused changes with a test are the easiest to review. For anything large, open an issue first and describe what you want to change.

HeliBoard, the keyboard Vibeboard started from, had its own contribution guide and AI policy; both were removed here (pull request #4) because
their rules and links belong to HeliBoard. This file is the only guide for this repository.

## Building

The README's "Building" section lists the prerequisites. In short: **JDK 21** (the unit tests run Robolectric at SDK 36, which needs Java 21;
on JDK 17 about 160 test classes fail), the Android SDK pieces the README names, and Git for the `llama.cpp` submodule.

```
git clone --recurse-submodules https://github.com/dhilanclaude/vibeboard.git
cd vibeboard
./gradlew assembleDebug                    # debug APK
./gradlew :engine:test :engine-eval:test   # pure JVM tests of the decoder libraries
./gradlew :app:testDebugUnitTest           # the app's unit tests
```

On Nix (Linux, x86_64) `nix develop` opens a shell with the right JDK and Android SDK (`flake.nix`, pull request #2); using it means accepting
the Android SDK license. The first Gradle run downloads dependencies; the app tests take several minutes on a laptop.

## What the maintainer's check expects

A pull request is merged only after a strict check that runs on a build machine: the branch is merged into `main`, then **every** unit test of
`:app:testDebugUnitTest`, `:engine:test` and `:engine-eval:test` runs on JDK 21, and one failing test stops the merge (there is no list of
tolerated failures). Only then is the signed APK built and checked (release certificate, package and version, no INTERNET permission, no build
machine paths in the native libraries) and `main` updated. Run the same tests before you open the pull request.

1. **Unit tests pass**, all of them. Tests that are slow or depend on timing are rerun alone before they are called broken. Do not mark an
   existing test ignored to make a change pass, and do not loosen a bound of a guard test to fit a change: if a bound must move, say so in the
   pull request and why. New behavior comes with a test; a bug fix comes with a test that fails without it.
2. **Guard tests that watch the key decision.** `AtRestGuardTest` and `DefaultsInteractionTest` check the keyboard at rest with the shipped
   settings and every combination of changed defaults. A new or moved constant of the key decision (`docs/constants-provenance.md`) or a new
   default setting must be recorded there (the test says which entry is missing and what to write: the previous value, and for a setting whether
   existing installs keep their old value or follow the new one). `SettingsBlockCoverageTest` wants every new preference listed for the data
   export; `KeepGateTest` wants every new file that stores something to go through the gate that refuses writes in private fields.
3. **American spelling** in everything the project writes: text shown in the keyboard and its settings, documents and comments (color, center,
   behavior, license, canceled). `AmericanSpellingTest` fails on British forms in user-visible strings. Stored keys, counter names and export
   field names keep the spelling they were first given, and **setting keys are never renamed or removed**: other people's installs and branches
   read them.
4. **No private data.** `PrivateDataGuardTest` scans the sources, resources and documents and fails on storage-bucket or machine names,
   personal file paths, export file names and phone model names. Beyond what it can catch: no text typed by a person (not even in a test: use
   made-up sentences or public text), no device identifiers, no keys, passwords or tokens. Tests must not write outside the build directory
   (not to the home folder either).
5. **No network.** The app has no INTERNET permission and must not get one; nothing may be sent anywhere.
6. **Defaults.** A change of a default setting changes what every user sees: say so in the pull request and explain why. New stored data
   (anything new that is written to the phone, or added to the optional export) needs the maintainer's approval first: describe it in the
   pull request, and update PRIVACY.md.
7. **Licenses.** New source files start with `SPDX-License-Identifier: GPL-3.0-only`. Do not copy code or data whose license is not compatible;
   third-party material is listed in NOTICE.
8. **Decoder rules and documents.** If you change how the decoder or the cascade decides, `RULE_VERSION` must go up by one; if you change the
   export fields, the export schema number and `docs/vibeboard-collect-schema.md` must change too. Design notes go in `docs/engine-decoder.md`
   as a new section with the next free number: other branches append there as well, so merge `main` into your branch and renumber before you
   push. (When your pull request and another change take the same version number, the maintainer renumbers yours at merge time; it is not a
   reason for a delay.)

Releases, signing and the version number are the maintainer's: do not change `versionCode` or `versionName`, and do not add signing keys. Do
not add GitHub workflow files or change repository settings in a pull request. The workflows under `.github/workflows` were inherited from
HeliBoard; they are not the maintainer's check.

## How pull requests are merged

Pull requests are merged by the maintainer's build machine, not with the merge button, so GitHub shows a pull request as merged when its commits
are in `main`. **Your commits and authorship are kept**: the branch is merged as it is (a merge commit, no squash, no rewritten messages). If
the check finds something small that needs fixing (a test's list of known constants, a document's section number, a conflict with another change
that landed first), the maintainer adds one commit of its own on top of yours and records what it changed; a larger problem is
sent back to you. Because the check merges `main` first, a conflict with a change that landed after you branched is resolved on the maintainer's
side when it is mechanical, and by you when it is not.

## Reporting bugs

Use the issue templates. Do not attach anything you typed, and do not attach a data export publicly. A privacy or security problem is reported
as SECURITY.md says, not in a public issue.
