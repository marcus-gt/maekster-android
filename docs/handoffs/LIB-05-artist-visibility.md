# LIB-05 — Artists and aggregates follow the enabled libraries

**Status: COMPLETE.** [Issue #83](https://github.com/marcus-gt/maekster-android/issues/83) · Parent #74 · Gate LIB-04 complete.

## Acceptance criteria

- [x] An artist is visible only if they have at least one visible album or song credit. Artists with no credits at all keep today's behaviour (record what that is).
- [x] `recomputeAggregates` (artist album counts, artist art, downloaded artist art, album play data) computes over visible rows and runs on every toggle, inside the toggle transaction.
- [x] Artist pages: albums, appears-on, top and liked songs and Latest release only show visible items. An artist whose only visible credits are as a featured artist still behaves correctly.
- [x] Tests: an artist only in B is absent from the artist list, search, Home Artist picks and the radio artist grid. The album count of an A+B artist drops when B is disabled and returns when it is re-enabled.

## Implementation

- Room v69 adds the `artists` visibility view over `library_artists`. The view checks primary and featured credits, preserves artist rowids for FTS, and leaves artists without any credits subject to the existing rules. The existing browse and search filter excludes uncredited artists after a successful sync when the source has credit rows. Sources without credit rows and sources with stale credits retain their fallback. A hidden-only artist remains hidden even while credits are stale.
- Folder toggles update the flag and recompute visible artist counts, artwork, downloaded artwork and album play data in one writer transaction. The migration rebuilds artist FTS and refreshes aggregates for sources with disabled folders. Sync and prune retain the full mirror.
- Artist pages use the album, song and credit views for discography, appearances, cached top songs, liked songs and Latest release.

## Verification

- The expanded file-backed test failed on LIB-04 because the hidden-only artist stayed in the list. Skipping the aggregate refreshes also failed both the toggle and migration tests because the two-album count stayed stale. Restored the refreshes.
- The final run passed `:app:ktlintFormat`, `:app:assembleDebug`, the full `:app:testDebugUnitTest` suite, `:app:ktlintCheck` and `:app:lintDebug` using the Gradle wrapper and Android Studio JBR. The tests cover offline disable and re-enable, artist list and FTS, Home Artist picks and radio queries, featured credits, artist pages, album play data, artwork and retained downloads.
- Nix was unavailable on PATH, so the live-server integration suite was skipped. Physical-device verification was skipped.

**Post-completion fix (LIB-06):** `MIGRATION_68_69` created the `artists` view from the untrimmed constant, so Room's verbatim view check crashed every upgraded install. Tests missed it because they checked only tables. LIB-06 fixed it with `.trim()` and added a view-verbatim migration test. See [LIB-06](LIB-06-libraries-settings.md).

Started from clean `feature/library-selection` at `c4b5a89b`. Next is LIB-06, [Settings library toggles](https://github.com/marcus-gt/maekster-android/issues/85).
