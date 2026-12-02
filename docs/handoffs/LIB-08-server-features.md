# LIB-08 — Server-backed features stay within enabled libraries

**Status: COMPLETE.** [Issue #87](https://github.com/marcus-gt/maekster-android/issues/87). Gate LIB-05 complete. Started from clean `feature/library-selection` at `5296fe8f`.

## Acceptance criteria

- [x] Audit Instant Mix and similar songs, artist radio, mood radio and AudioMuse, top songs, similar artists, random songs, Fresh releases, lyrics, and starred sync. List each here.
- [x] Intersect results with the visible mirror before display or queueing, and use folder parameters on endpoints that support them to keep results useful.
- [x] Filter cached similar songs, similar artists and top songs on read, preserving results for re-enable.
- [x] With fake server results, a mix seeded from A never queues B songs when B is disabled.

## Endpoint audit

- Instant Mix and artist radio use `getSimilarSongs` / `getSimilarSongs2`. Playback already resolves results through the songs view, but fetching while B is disabled discards B's candidates before caching.
- Mood radio and Song Path use AudioMuse sonic search / path endpoints. The resolver reads the songs view for both ID matches and metadata fallback. Queue Builder reads visible local candidates before requesting mood scores. Connection testing exposes only a match count.
- `getTopSongs` caches ordered IDs. TopSongsDao joins the songs view and applies the download filter for offline mode.
- `getArtistInfo2` recommendations cache raw payloads. A hidden artist currently falls through to the external recommendation UI. The separate biography call consumes only biography metadata.
- Random songs, Smart Shuffle and mix fallback use MixDao and the visible songs view. There is no `getRandomSongs` call. The [Subsonic API](https://www.subsonic.org/pages/api.jsp#getrandomsongs) documents a folder filter for random songs. The recommendation endpoints used here have no documented folder filter.
- Fresh Releases queries MusicBrainz for artists with visible albums. Its cached feed currently lacks local artist attribution and can keep displaying a hidden-only artist after a toggle.
- Lyrics are per-song text. The app reads stars from mirrored artist, album and song metadata and uses `star` / `unstar` for writes. There is no standalone starred pull. Favorite reads and playback use visible views.
- Core library and playlist fetches intentionally preserve the mirror (including hidden downloads and playlist positions). Multi-folder album and song sync already sends `musicFolderId` on supported endpoints under D21.

## Checkpoints

- Baseline focused Gradle run compiled and ran 20 tests. The three new regressions failed as intended: re-enabled similar song missing from the cache, hidden artists leaking as external, and hidden-artist Fresh Releases remaining visible.
- Implemented visibility on similar-song cache reads while retaining mirrored candidates during fetch, hidden-artist identity checks before external fallback, and Fresh Releases cache attribution to local album artists (schema 70). Existing unattributed Fresh Releases are hidden while selection is active until the next refresh.
- Focused verification passed after the fixes (`InstantMixTest`, `SimilarArtistsRepositoryTest`, `FreshReleasesTest`, `LibraryVisibilityTest`, `MigrationsTest`). The fake mix delivers only visible song IDs to the playback path, and re-enabling B restores the cached match without a server response. Room exported schema 70 and the full migration chain test passed.
- `ktlintFormat`, `assembleDebug`, the full `testDebugUnitTest` suite, `ktlintCheck` and `lintDebug` passed with Android Studio JBR and the Gradle wrapper.
- The live integration harness could not start because `nix` was unavailable. No physical-device verification was performed.
- Similar artists still supports genuinely external recommendations. Matching mirrored artists are subject to library visibility.

Next slice: LIB-09 ([#88](https://github.com/marcus-gt/maekster-android/issues/88)), audit, docs and device check.
