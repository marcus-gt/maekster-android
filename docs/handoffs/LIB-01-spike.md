# LIB-01 — Verify library selection assumptions

**Status: COMPLETE.** [Issue #75](https://github.com/marcus-gt/maekster-android/issues/75) · Parent #74 · Gate: none.

## Acceptance criteria

- [x] Verify accessible folders, stable IDs and names via `getMusicFolders`.
- [x] Verify folder scoping and repeated IDs on `getAlbumList2`, empty-query `search3`, and `getArtists`.
- [x] Determine whether the same album ID can occur in two folders.
- [x] Determine whether songs share their album's folder in the tested servers.
- [x] Verify scripting a second Navidrome library for the integration harness.
- [x] Prototype Room 3 view shadowing on a throwaway branch. Verify unchanged read SQL and entity mapping, compile-time write rejection, Flow and Paging invalidation, and external-content FTS5.
- [x] Compare query plans for album and artist lists, FTS and a Home shelf on a large fixture.
- [ ] Choose explicit `visible_*` views and a guard test if shadowing fails. This condition did not arise.
- [x] Record tagging and visibility models with evidence in D21.
- [x] Confirm owner decisions Q1–Q6 in #74.
- [x] Keep production code unchanged and name the retained prototype branch.

## Server results

Official Navidrome 0.65.0 and gonic 0.23.0 macOS binaries ran on loopback with fresh databases. Both roots
contained an identical copy of Ugress's four-track *Retroconnaissance*. Only the second root contained a
different artist's 12-track album. Unscoped responses returned three albums, 20 songs and two artists.

- Navidrome returned folder IDs 1 and 2 with their names and only ID 1 to the restricted user. gonic returned
  configured aliases Main and Second at IDs 0 and 1. IDs and names matched on consecutive reads with the same
  configuration. Treat all folder IDs as opaque strings, including `"0"`. Stability across reconfiguration was untested.
- A single ID scoped all three endpoints on both servers. The first folder yielded one album, four songs and
  one artist. The second yielded two albums, 16 songs and two artists. Repeated IDs gave the union in either
  order on Navidrome. gonic used the first value in either order on all three endpoints.
- Each server gave the copied release two distinct album IDs, with disjoint album ID sets by folder. All 20
  songs had a parent album found in their own folder. Use one nullable `libraryId` on each album and song
  for both implementations. Send one folder ID per request. Infer artist membership from local credits.
  Check for contradictory memberships before assigning tags on other server implementations. No claim about
  every Subsonic server or all historical Navidrome versions follows from this fixture.
- Scripted Navidrome setup worked: create the admin, POST `/auth/login`, then send
  `X-ND-Authorization: Bearer <token>` and `{name, path}` to `POST /api/library`. The second folder appeared
  in Subsonic and indexed its 16 tracks. A restricted user created with `POST /api/user` and
  `libraryIds: [1]` saw only the main folder. Use that setup in LIB-03 and wait for both scans to finish.

## Room and query plans

The isolated clone `/private/tmp/maekster-lib01-room-prototype` retains local branch
`spike/lib-01-room-visibility` with the uncommitted probe, `visibility-plans.sql` and `server-probe.mjs`.
The feature branch has documentation changes only. Room 3 compiled representative unchanged reads from
`songs`, mapping to the renamed base entity with an unused-column warning for projected `rowid`. A
static write failed KSP with `cannot modify songs because it is a view`. Review raw-SQL writes separately.
A folder-only update invalidated Flow, static Paging and raw Paging observing the view. Removing the enabled
predicate failed the test because the hidden row still appeared. Restoring it passed. External-content FTS5
still found the expected rows and respected the toggle. Keep FTS content and triggers attached to base
tables, expose their `rowid` in the views, and include the view dependencies in raw observables.

SQLite 3.51.0, 120,000 albums and 30,000 artists across two sources. Before and after, representative
Library album and artist lists used their name indexes, album FTS retained the name and FTS virtual indexes,
and Home Recently Added used the added index. Views added indexed correlated membership and folder lookups.
The four plans showed no temporary sorts. Full migration, actual app DAO conversion and runtime latency
remain later-slice work.

## Verification and Git

Android Studio JBR / Gradle wrapper built the debug APK and passed ktlint format, ktlint check and Android
lint. The first full unit run had one timeout among 2,151 tests in
`PlaylistHttpCreationTest.retryAfterHttpAppendFailureFinishesTheCreatedPlaylistAndMirrorsItBeforeClosing`
at line 96. The second full run also finished with one timeout among 2,151 tests, this time in
`PlaybackControllerTest.enteringShuffleOrRepeatTrimsTheGeneratedTail` waiting for playback state. Each
failed test passed in the other full run. The targeted rerun produced no result. Neither full invocation
was green. A recovery run on 2 Dec 2026 with Android Studio JBR and the Gradle wrapper finished
successfully in 1m 23s. The full `:app:testDebugUnitTest` task executed and passed, and debug assembly,
ktlint format, ktlint check and Android lint passed in the same invocation. Nix was unavailable on this
host. The Linux integration harness and physical-device checks were not run. The recovery run used the
feature branch and did not repeat the isolated Room prototype or server probes.

Feature branch starts at `fa105bb3`. Its pre-existing planning edits were preserved. No commit or push.
Issue #75 was updated and read back with ten verified criteria checked and the conditional fallback unchecked.
Recovery recheck on 2 Dec 2026: the branch was still at `fa105bb3`, with two modified and two untracked
track documents and no staged changes. Debug assembly, ktlint check and Android lint completed using existing
outputs. A forced unit run executed 2,151 tests and failed only in
`PlaybackControllerTest.enteringShuffleOrRepeatTrimsTheGeneratedTail`; that test passed in isolation.
Formatting, the server probes, Linux integration and device checks were not repeated in this recheck.
The dirty-tree recovery rule paused the transition to LIB-02 pending owner guidance on the documentation.

Next slice is LIB-02 ([#76](https://github.com/marcus-gt/maekster-android/issues/76)).
