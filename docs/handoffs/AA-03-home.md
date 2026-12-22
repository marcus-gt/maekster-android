# AA-03 — Android Auto Home: five groups and their play routing (#23, M4.5)

**IN PROGRESS: checks pass, DHU pending · 22 Dec 2026.** Started on `feature/android-auto` on top of AA-02 (`8663fb22`). Nothing committed or pushed.
Spec: [ANDROID_AUTO_SPEC.md](../ANDROID_AUTO_SPEC.md) §4 and §9. Previous: [AA-01](AA-01-library-service.md),
[AA-02](AA-02-artwork.md).

## Plan (decided at start; update as it changes)

- **Routing.** Every Auto play goes through `PlaybackController` session variants that publish one window to
  `onSetMediaItems` (approach A from AA-01). New: `sessionPlay(entries, start)` (album and playlist, from a track or the
  top), `sessionShuffle(entries)` (album, playlist and artist Shuffle) and `sessionMix(sourceId, songIds, label)` (every
  mix). They reuse `startLocal`/`startShuffled`, so queue tables match the phone exactly.
- **Players unchanged for the phone.** `QueueBuilderPlayer`, `SmartShufflePlayer`, `InstantMixPlayer`, `MoodRadioPlayer`
  get an internal `play(..., start = suspend lambda)` overload. The router passes a start that calls `sessionMix`, so
  build logic, `rememberBuilt` and labels stay in one place.
- **Home tree** (`AutoPlayRouter`, Room only): Queue builder (Last build from `queueBuilderBuiltPicks`, Genres >,
  Decades >, Moods >), Pinned (12, `resolvedPins`, `downloadedPins` offline), Recently added and Recently played (6 +
  More up to 100; hidden offline, as the phone's offline Home has no such rows), Radio (Smart shuffle, Artist radio >
  from `MixDao.stationArtists`, Mood radio >). Moods and Mood radio hidden offline or without AudioMuse. Empty groups
  hidden. Group titles via `EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE`; Home children are grid, action tiles category-grid.
- Pins need playlist and artist nodes: playlist = Play, Shuffle, tracks (99); artist = Shuffle, Artist radio, albums.
  Album node gains Shuffle. AA-04 reuses these nodes.
- `notifyChildrenChanged("home")` on source, offline, pins, recent rows and picks changes, debounced 5 s.
- New strings: `auto_last_build`, `auto_radio` (English only ships).
- Out of scope (AA-05): driver-facing error messages and buffering while a mix builds. A failed build fails the
  `onSetMediaItems` future.

## Progress

- [x] Handoff (this file)
- [x] PlaybackController session variants (`sessionPlay`, `sessionShuffle`, `sessionMix`; `startShuffled` split into
  `startShuffledLocal`)
- [x] Player overloads (internal `play(..., start)` on the four players)
- [x] Router: Home tree, nodes, play ids (`AutoPlayRouter.kt`, deps bundle `AutoMixes` in `AppModule`)
- [x] Callback `onGetItem` → `router.item`; service builds the router and runs `notifyHomeChanges` (5 s debounce)
- Found on the way: AA-01's album **Play** used `playAlbum` (follows shuffle mode); the phone's Play button is
  `playAlbumInOrder`. Auto Play now passes `disableShuffle = true`, as the phone.
- [x] Tests written: `AutoHomeTest` (5 tests). `everyHomeTapLeavesTheQueueAsTheSameTapOnThePhone` runs 13 taps
  (album/playlist track, Play, Shuffle; artist Shuffle and radio; Smart shuffle; mood radio; QB genre, decade, last
  build) through the phone call and the car id on one controller and the same player instances, and compares queue
  entries, label, cursor and shuffle state. Passed on first targeted run. `CastPlaybackServiceTest` updated (Home now
  has several items; album node lists Play, Shuffle, tracks).
- [x] Fail-without-change probe: with album Play back on `disableShuffle = false` and the offline hiding of the recent
  rows removed, `everyHomeTapLeaves…` and `offlineHome…` failed (5 run, 2 failed). Probe removed (grep clean).
- [x] Full checks, 22 Dec 2026 (wrapper + Android Studio JBR, no Nix): `ktlintFormat` changed nothing;
  `assembleDebug testDebugUnitTest ktlintCheck lintDebug` passed. Then `compileDebugUnitTestKotlin`, `testDebugUnitTest`
  and `lintDebug` again with `--rerun -Pkotlin.incremental=false`: passed, 2387 tests, 0 failures, 0 errors
  (`AutoHomeTest` 5/5, `CastPlaybackServiceTest` 9/9).
- [ ] **DHU: BLOCKED on the owner's Pixel 9.** No device on adb on 22 Dec. To check on the DHU: Home groups and titles
  (Queue Builder, Pinned, Recently added/played + More, Radio), a pin of each kind, album Play vs Shuffle, a mix tile,
  offline Home (no recent rows, no moods), and Home reloading about 5 s after a play bumps Recently played.

## Known gaps (not covered by tests)

- `homeChanges` watches `pins(src)`, not `downloadedPins`, so offline a finished download doesn't refresh Home's pins
  until another change does.

## Git

Branch `feature/android-auto`, committed with owner authorization on 22 Dec 2026, on top of AA-02 (`8663fb22`), before
the DHU run. Not pushed. **Next action:** DHU run with the phone connected; fix anything it finds in a follow-up commit.
