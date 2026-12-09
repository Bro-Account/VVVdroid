# VVVdroid

[![android-build](https://github.com/Bro-Account/VVVdroid/actions/workflows/android.yml/badge.svg)](https://github.com/Bro-Account/VVVdroid/actions/workflows/android.yml)
[![release](https://github.com/Bro-Account/VVVdroid/actions/workflows/release.yml/badge.svg)](https://github.com/Bro-Account/VVVdroid/actions/workflows/release.yml)

Android app for VVV 2.0 catalogs (`.vvv`, Firebird 5 ODS 13) — browse
and search them wherever they are stored, catalog Android folders into
them, and create new catalogs entirely on the device. Companion to the
desktop app [eVVVolved](https://github.com/Bro-Account/eVVVolved).

<p align="center">
  <img src="docs/screenshot-volumes.jpg" alt="VVVdroid volume overview with search and options" width="320">
  <img src="docs/screenshot.jpg" alt="VVVdroid browsing a catalog volume" width="320">
</p>
<p align="center">
  <img src="docs/screenshot-tablet.jpg" alt="VVVdroid two-pane tablet layout with volume navigation and folder contents" width="480">
</p>

- Opens the catalog files in place, wherever they are stored (e.g. in a
  synced folder) — multi-GB catalogs are never copied into app storage
  unless you ask for a copy.
- Opens a `.vvv` from any file manager ("Open with"). A source that exposes
  a real path (including the synced folder itself) opens in place; a provider
  that only hands out a stream (some sync/cloud apps) is copied into app
  storage for the session, because Firebird needs a real file.
- **Read-only guarantee:** Firebird has no per-connection read-only attach —
  even a read-only transaction lets the engine update the header page and the
  transaction inventory on attach. A database is provably immutable only when
  its header page carries the persistent read-only flag (`hdr_read_only`),
  which is the storage format of VVV 2.0. VVVdroid reads that flag straight
  from the file *before* attaching (page 0, offset 42, bit `0x20`), opens
  flagged catalogs in place, and never modifies them outside of an explicitly
  started scan (measured: identical MD5 and mtime after open + queries;
  writes are refused by the engine). A scan flips the flag for its single
  write transaction and restores it afterwards — success, failure or
  cancellation alike.
- **Read-write catalogs** (older conversions, or a catalog left unflagged)
  are not opened in place by default: a dialog offers a private copy in app
  storage (original untouched) or an explicit "open in place anyway".
  Private copies live only for the session: closing the catalog deletes the
  copy, and an unclean exit is cleaned up on the next start.
- **Cataloging folders** with the desktop's exact semantics: one write
  transaction per scan, generator-backed ids, the ±10 s mtime diff for
  updates, deletes through the catalog's own stored procedures,
  descriptions kept. Audio files can carry their tags (optional via
  Settings, like the desktop). The folder comes from the in-app browser
  (the system tree picker refuses built-in folders such as Download) or a
  typed path; a synced copy replacing the catalog file mid-scan aborts
  safely without writing.
- **Creates new catalogs** on the device: a pristine empty catalog ships
  with the app; "New catalog…" copies it to the chosen folder, opens it
  and it is ready for its first volume — structurally identical to a
  desktop-created file.
- Browses one hierarchy level per screen (volumes → folders → files, like
  KeePassDroid): no desktop-style tree, system back returns one level.
- On wide screens (600dp and up) a persistent two-pane layout shows the
  volume and path navigation beside the folder contents, with a denser
  variant for short landscape windows; phones keep the one-level-per-screen
  flow. Long-press a volume for its catalog details.
- Searches file names case-insensitively across all volumes (first 500 hits)
  and shows the volume and folder path of every result.
- Uses the official Firebird 5 Android build
  (`Firebird-5.0.4.1812-0-android-embedded.aar` from the FirebirdSQL
  releases) via a thin JNI bridge.

## Install

Download `VVVdroid-<version>.apk` from the
[latest release](https://github.com/Bro-Account/VVVdroid/releases/latest) and
install it on Android 8.0 or newer. Releases are signed with the project's
own key; the `.sha256` file next to the APK verifies the download. Debug
builds from before the first release cannot be updated in place — uninstall
them once.

## Status

Version 0.8 adds the write side: a folder scan catalogs Android storage
into a new volume, or re-scans an existing one recording added, changed
and gone files; audio tags are stored optionally during scans (Settings);
"New catalog…" creates an empty catalog on the device; and the folder
browser is built in, with every folder selectable — including the ones
the system tree picker refuses. Search pages through results with Load
more, offers Contains / Starts with / Exact modes and can be scoped to the
current volume or folder.

Catalogs open in place or as a private copy, browse volumes, folders and
files, show file info and stored audio tags, search file names across all
volumes, and support file-manager hand-offs, recent catalogs, storage-access
controls and display settings. Wide screens (600dp and up) get a persistent
two-pane tablet layout with volume navigation beside the folder contents.

Folder listings come from the `PATHS` tree (`VOLUME_ID` + `FATHER_ID`) and
the files attached to that path (`FILES.PATH_ID`); a folder's own `FILES`
row (`PATH_FILE_ID` points to its `PATHS` entry) is excluded, so a folder
never shows up twice.

## Building

1. Provision the Firebird embedded AAR (downloads from the official
   FirebirdSQL release into `app/libs/`, not stored in git):

   ```powershell
   .\scripts\fetch-firebird-android.ps1
   ```

2. Open the project in Android Studio, or build from the command line:

   ```powershell
   .\gradlew :app:assembleDebug
   ```

JDK 25 (Gradle's daemon JVM criteria downloads it on first use), Android SDK
with platform 37, build-tools 36.0.0 and NDK 28.2.13676358 (cmake 3.22.1),
minSdk 26. The `android-build` workflow runs the same three steps on Linux
and uploads `app-debug.apk` as an artifact.

## Testing

The app accepts launch extras, which makes device/emulator cycles scriptable:

```powershell
adb shell am start -n com.vvvdroid.app/.MainActivity `
    -e vvv.catalog /sdcard/Download/_AndroidTest_ro.vvv `
    -e vvv.mode auto `      # auto | copy | inplace
    -e vvv.search windows   # optional: run a search after opening
```

`auto` asks when the catalog is read-write, `copy` always opens a private
copy, `inplace` opens the file where it is. `scripts/emulator-test.ps1`
builds, installs, pushes test catalogs and dumps the UI text — it needs an
AVD plus roughly 12 GB free disk space and 8 GB RAM (the API 37 image is
large).

`scripts/lifecycle-test.ps1` is the debug-emulator regression test for
file-manager hand-offs: open → Back → open another file, rapid and repeated
opens, replacement while searching, a `VIEW` arriving during a copy,
private-copy cleanup and the open-screen layout. It inspects the app process
through `run-as` and verifies that all test-catalog MD5s remain unchanged.

## License

VVVdroid is free software: you can redistribute it and/or modify it under the
terms of the GNU General Public License as published by the Free Software
Foundation, version 2 (see [`LICENSE`](LICENSE)).

The launcher icon derives from VVV/eVVVolved's `vvv-icon-256.png`
(https://github.com/svenvarkel/vvv), also GPL-2.0; its source and notice are
included under `app/src/main/assets/licenses/`.

Firebird is bundled under the InterBase Public License / Initial
Developer's Public License. The full texts ship inside the APK and in this
repository at `app/src/main/assets/licenses/` (`IDPLicense.txt`,
`IPLicense.txt`).
