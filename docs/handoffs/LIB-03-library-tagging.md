# LIB-03 — Tag albums and songs during sync

**Status: COMPLETE.** [Issue #77](https://github.com/marcus-gt/maekster-android/issues/77) · Parent #74 · Gate: LIB-02 complete.

## Acceptance criteria

- [x] Columns (or a join table, per D21) recording the library of each album and song, with an index on `(sourceId, libraryId)` and a hand-written migration. Existing rows stay untagged (null = always visible) until the next sync.
- [x] When the server has more than one folder: `albums()` pages `getAlbumList2` per folder with `musicFolderId`. Songs are synced per folder through `search3` when empty-query search is supported, and otherwise inherit the library of their album (the `albumSongs` path). A single-folder server keeps today's requests unchanged.
- [x] Pruning still uses the union of ids seen across all folders, so an album that moves between libraries is retagged, not deleted.
- [x] `recomputeAggregates` builds an `artist_libraries` membership from album and song credits (no extra server calls).
- [x] Tests: a fake source with two folders, covering an artist in A and B, an artist only in B, a song inheriting its album's library, an album moving library, and a single-folder server sending no `musicFolderId`. Plus an integration test against navidrome with two libraries, if LIB-01 found it scriptable.
- [x] The sync request count for a two-library server is recorded in the handoff (target: no more than about 1.1× today's).

## Implementation

- Room v67 adds nullable album and song `libraryId` columns, source/library indexes and `artist_libraries`. The migration preserves existing rows with null tags.
- `SyncService` scopes album and song streams when more than one folder is discovered. A failed discovery reuses the saved folder list so a transient failure preserves scoping. A successful zero- or one-folder discovery retains the unscoped request sequence.
- `SubsonicSource` passes a single opaque `musicFolderId` to paged album and song requests. The fallback gets each song from the albums listed for that folder. The empty-query capability probe remains unscoped.
- The existing seen-ID sets span all folders. Retagging updates the same row, and aggregate recomputation rebuilds artist memberships from normalized album and song credits in one transaction.
- The Navidrome prune fixture assigns one Ugress album to each library. The integration test checks the tags and membership before deletion, and pruning and membership after rescanning.

## Verification

- Android Studio JBR and the Gradle wrapper passed `:app:ktlintFormat`, then `:app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug`. An initial combined run checked import order before formatting finished.
- All four new tests failed with the respective migration, request scoping or membership behavior omitted. They passed after restoration.
- `PruneSyncIntegrationTest` passed against the local Navidrome 0.65.0 binary using the same two albums as the harness. Nix and Nushell were unavailable on PATH, so the full four-server harness and the Nushell startup path were not run. No device checks were run.
- Verified on Navidrome 0.65.0 with two libraries, two albums and eight songs. The cold sync made 8 requests, compared with 6 for the equivalent unscoped request sequence (1.33×). Scoping added one album page and one song page. The fixture missed the approximate 1.1× target. The full Nix integration suite and larger libraries were not measured.

## Git and next slice

Started clean on `feature/library-selection` at `f0669b22`. One local commit for LIB-03. Next is LIB-04 ([#78](https://github.com/marcus-gt/maekster-android/issues/78)), album and song visibility.
