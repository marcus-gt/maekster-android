# LIB-06 — Settings library selection

**Status: COMPLETE.** [Issue #85](https://github.com/marcus-gt/maekster-android/issues/85) · Parent #74 · Gate LIB-05 complete.
Started from clean `feature/library-selection` at `b9b7f494`. The first session was interrupted before commit, and a second session finished it.

## Acceptance criteria

- [x] A Libraries entry in Settings for the active server, shown only when it has more than one library. The wording is plain, lowercase and Android-styled ("Choose which libraries to show from the active server").
- [x] One switch per library in server order, applied immediately and offline. The last enabled library can't be turned off: its switch is disabled and the row says "Keep at least one library visible."
- [x] A note says hidden libraries stay synced and downloaded. A snackbar confirms each change ("Hid xmas" / "Showing xmas"), and a failure shows "Couldn't change library visibility."
- [x] Widgets and launcher shortcuts refresh after a committed toggle (see verification for the level).
- [x] Route/Screen split, ViewModel test, Roborazzi render, TalkBack labels and 200% font checked on the emulator.

## Implementation

- `SettingsPage.Libraries` sits first among the pages. `SettingsScreen` hides it unless the active source has more than one `music_folders` row. `AppRoot` routes `settings/Libraries` to `LibrariesSettingsRoute`.
- `LibrariesSettingsViewModel` observes the active source's folders (with `flatMapLatest`) and ignores a toggle for a folder that is no longer on the active source. It calls `MusicFolderRepository.setEnabled`: the LIB-05 writer transaction, which refuses the last enabled folder and recomputes aggregates. A successful commit shows a message and calls `refreshSurfaces`. A failure or no-op shows the failure message and refreshes nothing.
- The Koin `refreshSurfaces` lambda refreshes Now Playing, every album-shelf widget, Favorite Songs, Radio Stations and Queue Builder (the last four only on API 31+, per D20), and republishes launcher shortcuts on the io scope.
- Each row is one `toggleable` node with `Role.Switch`, so the name, the lock explanation and the state are read together.
- **LIB-05 fix found here:** `MIGRATION_68_69` interpolated the untrimmed `"""` `VISIBLE_ARTISTS_SQL`. Room trims the `@DatabaseView` value and compares view SQL verbatim, so every upgraded install crashed on start with `Migration didn't properly handle: artists`. Room rolls the failed migration back, so no install is left on a bad v69. The fix applies `.trim()` in the migration.

## Key files

`ui/settings/LibrariesSettingsScreen.kt`, `ui/settings/LibrariesSettingsViewModel.kt`, `ui/settings/SettingsScreen.kt`, `ui/AppRoot.kt`, `di/AppModule.kt`,
`res/values/strings.xml`, `data/db/Migrations.kt`. Tests: `LibrariesSettingsViewModelTest`, `LibrariesSettingsScreenshotTest`,
`AppScreenshotTest.librariesSettingsEntryRequiresMultipleFoldersFromTheActiveServer`, `SettingsScreenTest`,
`MigrationsTest.theMigrationChainCreatesViewsRoomAcceptsVerbatim`.

## Verification

- The first session broke the entry gate, the last-switch lock and the refresh callback one at a time, and each focused test failed. The new view test failed on the untrimmed migration and passed after the fix.
- `./gradlew :app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` passed with Android Studio's JBR (Nix isn't on PATH): 2169 unit tests, 0 failures, including the migration fix.
- `recordRoborazziDebug` rendered `settings_libraries.png` (reviewed; screenshots are gitignored).
- **Emulator** (Pixel 9 AVD, nightly debug build, owner's Navidrome with three libraries: Music Library, Discovery, xmas). An existing v65 database migrated to v69 without a crash, after the fix. The entry appeared only after a sync filled `music_folders`. Hide and re-enable showed "Hid xmas" and "Showing xmas". At 200% font the layout fit, and with two libraries hidden the remaining switch was disabled with its explanation. The accessibility tree shows one checkable node per row holding name, state and explanation. The emulator was restored (all libraries on, 100% font).
- **Not verified:** spoken TalkBack output (only the accessibility tree was inspected). Visible widget content after a toggle: only the Now Playing widget, which has no library-dependent content, is on the emulator home screen. Refresh is verified at the ViewModel level, and the DI lambda only calls existing updaters. The owner's GrapheneOS phone and the two-library integration suite (needs Nix) were not checked.

## Known issues and follow-ups

- On a library of 18.8k songs, the switch moves about 1 to 2 s after the tap, because it reflects the committed Room state and the transaction recomputes aggregates. That is acceptable for now. LIB-09 could add an optimistic state or a progress hint.
- The view-verbatim test now guards every future view migration.

## Git state and next step

One commit on `feature/library-selection` (not pushed). Next slice: **LIB-07** ([#86](https://github.com/marcus-gt/maekster-android/issues/86)), playback, queue and playlists.
