# LIB-04 — Hide albums and songs from disabled libraries

**Status: COMPLETE.** [Issue #78](https://github.com/marcus-gt/maekster-android/issues/78) · Parent #74 · Gate LIB-03 complete.

## Acceptance criteria

- [x] Add D21 views for albums, songs and dependent discs, genres, labels, release types and credits. Direct all writes to the backing tables.
- [x] Toggle through the LIB-02 repository in one transaction. Room Flow and Paging invalidate once.
- [x] On a real SQLite file database, disabled B hides the shared artist's B album in album lists, discography, genres, favorites, recently added and played, FTS and letter buckets. Re-enable offline and preserve hidden downloads and files.
- [x] Guard DAO reads of base tables outside the sync, prune and downloads housekeeping allow-list.
- [x] Record hot query plans with no newly introduced full scans.

Started from clean feature/library-selection at 9d7a1b5f. Added Room v68 views and migration, repointed sync writes and prune cursors, and wired raw observations to the views. Kotlin compiled. On the file-backed regression test, bypassing the enabled predicate left the B album in the shared artist’s discography. The migration regression also failed because the disabled song remained visible. The enabled predicate was restored. The first full run passed 2,162 of 2,163 tests. Corrected the LIB-03 sync test to inspect backing rows while the library is hidden. Both additional regression tests failed as expected: the guard reported a direct favorites read of the backing table, and filtering download housekeeping through visible songs caused reconciliation to delete the hidden audio file. Both mutations were restored. Final checks passed.

## Implementation

- Room v68 renames eight mirror tables in place. The same-name views keep existing read SQL filtered. Album and song views expose the original rowid, and the migration rebuilds both FTS5 indexes against the renamed content tables.
- The folder flag updates in one Room transaction. Static queries track view dependencies, and raw Paging and Flow queries observe the relevant view classes.
- Sync writes, prune cursors and artist-membership rebuilds use the full mirror. Download housekeeping retains the original song and album references.
- Rows with a null library tag or a tag with no matching folder remain visible. A matching disabled folder hides the row for its source.

## Query plans

Compared v67 and v68 with SQLite 3.51.0, using the exported schemas, ANALYZE, and 20,000 albums and 20,000 songs across two sources. A folder was disabled for one source.

| Read | Access path retained in v68 |
|---|---|
| Album name page | `index_albums_name` by source |
| Home recently added albums | `index_albums_added` by source |
| Album tracks | `index_songs_sourceId_albumId_order` by source and album |
| Album FTS | Trigram virtual index and integer rowid lookup. The temporary sort was present in both versions. |
| Genre tag browse | `index_song_genres_sourceId_genre` by source and genre |

The views add indexed folder primary-key lookups. The genre probe also checks its parent song by primary key. None of these probes introduced a full table scan.

## Final verification

- Android Studio JBR and the Gradle wrapper passed `:app:ktlintFormat`, `:app:assembleDebug`, `:app:testDebugUnitTest`, `:app:ktlintCheck`, `:app:lintDebug` and `:app:queryTiming`. The timing fixture has 20,000 songs and 2,000 albums.
- The file-backed test exercised repository toggling, live discography Flow and raw Paging invalidation, favorites, recent added and played, FTS, genre tags, discs, and letter buckets. It restored visibility offline. The download repository test exercised reconciliation with a real audio fixture on disk.
- Nix was unavailable on PATH, so the live-server integration harness was not run. No physical-device checks were run.

One local slice commit on `feature/library-selection`. Next is LIB-05 ([#83](https://github.com/marcus-gt/maekster-android/issues/83)), artist visibility and aggregates.
