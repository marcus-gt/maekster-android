# CAST-14 — Cast plays in local history

**Status: COMPLETE.** Issue #119, parent #3. CAST-05 is complete.

- [x] When the target queue's current item changes, record a `play_events` row for the outgoing item if MA's last `media_item_played.seconds_played` for it is at least 30 s, with `listenedMs` from it and the song snapshot from the mirror (or MA's metadata).
- [x] No scrobble, no ListenBrainz, no play-count bump.
- [x] Plays while the app was disconnected are not recorded (known limit, documented).
- [x] Tests: 29 s not recorded, 30 s recorded, skip, missing item; each fails without the behaviour.

## Checkpoints

- Started from a clean `feature/casting` at `7b9575a9`. Read issue #119 and the CAST-13 handoff.
- Added fake-driven tests for the threshold, skips, missing items and reconnect. Started the focused run with the persistence hook unwired to verify the failure baseline.
- Baseline result: the threshold and queue-empty tests failed because no history row was written. Wired the session's current-occurrence tracking to `PlayEventDao`, with a mirror snapshot test added alongside the MA metadata fallback. Started focused verification.
- Focused run passed all 22 tests. A mutation run failed the short-play, reconnect and mirror tests when the cutoff was lowered, occurrence state survived reconnect, and the mirror result was skipped. Restored the implementation and started the full Gradle checks.

- Full verification initially failed only `AudioMuseConnectionTesterTest.aWorkingInstanceReportsHowManyTracksMatchedASmallFixedSearch` (2,353 passed). All three AudioMuse connection tests passed in isolation. Retrying the full checks.

## Behavior and limits

- `CastSession` tracks the observed occurrence by queue item ID and matches MA progress by media URI. The playback timestamp is when the occurrence was first observed. A play is saved when that queue advances or clears.
- `CastQueueMapper` uses the Navidrome ID and the Room song snapshot, falling back to MA metadata when the song is absent from the mirror. If the item lacks a Navidrome ID, it is skipped. Koin wires writes only to `PlayEventDao`.
- Plays while disconnected are missed because MA does not replay progress events. An open occurrence is discarded on disconnect or queue-route change. MA's report identifies the media URI, so simultaneous plays of the same URI on different queues cannot be distinguished by the report alone.

## Verification and handoff

- Android Studio Gradle runner passed `:app:ktlintFormat`, `:app:assembleDebug`, `:app:testDebugUnitTest` (2,354 passed), `:app:ktlintCheck` and `:app:lintDebug`. The suite includes the existing cast scrobble and play-count gate test.
- Verification used the fake Music Assistant API. No owner server, physical device or BluOS speaker was used. Live report timing and attribution remain unverified.
- `git diff --check` passed. GitHub issue #119 has all four verified criteria checked. The slice was prepared as one local commit on `feature/casting`.
- Next is CAST-15 ([#120](https://github.com/marcus-gt/maekster-android/issues/120)), error states, docs and live check. Obtain permission before any live server contact.
