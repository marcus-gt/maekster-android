# LIB-02 — Mirror server libraries

**Status: COMPLETE.** [Issue #76](https://github.com/marcus-gt/maekster-android/issues/76) · Parent #74 · Gate: LIB-01 complete.

## Acceptance criteria

- [x] `MusicSource.musicFolders()` and Subsonic XML parsing. Failed and empty discovery allow sync to continue with the implicit library.
- [x] Room `music_folders` table with source cascade and a tested hand-written migration.
- [x] Sync upserts and prunes folders, defaults new folders to enabled, and preserves existing choices.
- [x] DAO and repository expose per-source Flow and refuse to disable the last enabled folder.
- [x] Regression tests cover opaque and integer IDs, discovery fallback, migration, sync reconciliation, and the last-folder guard.

## Implementation

- `SubsonicSource` calls `getMusicFolders` before the usual metadata sync. `SubsonicXml` preserves opaque folder IDs and response order.
- `MusicFolderDao` reconciles each source in a single transaction. Successful empty discovery removes explicit folder rows. A failed request leaves saved folder choices intact and sync continues. LIB-03 should use the current discovery result to select scoped requests.
- Room v66 adds the composite-key table with source deletion cascade. `MusicFolderRepository` exposes the ordered folder Flow and uses a single conditional SQL update for toggles.
- If the server removes the only enabled folder and all remaining folders were disabled, reconciliation preserves their flags. The toggle guard applies to local disable requests.

## Verification and Git

Android Studio JBR and Gradle wrapper passed `:app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` in one invocation. Nix was unavailable on PATH.

All five new tests passed before and after the regression probe. They failed as expected when temporarily coercing opaque IDs, collapsing the failed-response fallback, removing the source cascade, and bypassing pruning and the last-folder guard. All probe changes were restored.

The live-server integration harness and physical-device checks were not run. Started from clean `feature/library-selection` at `b5d7c401`. Issue #76 was updated through the GitHub API and the response confirmed all five checked criteria. Changes await owner commit authorization.

Next slice is LIB-03 ([#77](https://github.com/marcus-gt/maekster-android/issues/77)), tagging albums and songs during sync.
