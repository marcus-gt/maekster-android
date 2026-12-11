# CAST-03 — Music Assistant connection and speaker state

**Status: COMPLETE.** Issue #94, branch `feature/casting`. CAST-02 was complete at `87dd2f63`.

## Acceptance criteria

- [x] Koin singleton. Connects only while casting is on and configured, and the app is in the foreground or a speaker is the playback target. Disconnects otherwise.
- [x] States: Off, Connecting, Connected, Unreachable ("Can't reach Music Assistant. Is Tailscale on?"), NeedsToken. NeedsToken stops reconnecting until a new token is saved.
- [x] Reconnects with backoff after a drop and on network changes (`NetworkMonitor`). After each (re)connect: `auth`, `players/all`, and the target's queue; missed events are never assumed replayed.
- [x] Players flow from `players/all` plus `player_added`, `player_removed`, `player_updated`; redraws debounced.
- [x] Offline mode on: no connection.
- [x] Tests with the fake and virtual time for each state change, reconnect and re-read; each fails without the behaviour.

## Implementation

- `CastSession` is wired as a Koin singleton using the Activity foreground signal and the saved settings for the active bound source. A speaker target keeps the socket open in the background. The settings probe and runtime session share exclusive access.
- The existing `networkAvailable` callback flow reports route changes even while connectivity remains available. Socket failures retry after 1 second, doubling to 30 seconds. An auth rejection stops retries for that token in the running app. Offline mode closes the runtime socket and blocks explicit probes.
- An authenticated connection reads fresh players and the selected speaker’s queue using `syncedTo ?: playerId`. Full events received during reads take precedence over older snapshots. Speaker display updates use a 100 ms debounce, with queue routing driven by the latest speaker state.

## Verification

- Android Studio’s Gradle tool passed `:app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug`. All 2,304 tests passed. The initial run used the wrapper with Android Studio JBR because Nix was unavailable.
- The initial full run exposed a lint error for a duplicate message resource and a failure in an existing library test. The message now reuses the existing resource. The library test passed in isolation and in the full rerun.
- Nine new virtual-time and repository tests failed under temporary regression changes and passed after those changes were restored. This covered eligibility, reconnect timing, same-availability network changes, token rejection, speaker updates and debounce, snapshot races, exclusive socket access, and offline mode.
- No emulator or physical-phone checks for this slice. The owner’s Music Assistant server was never contacted. BluOS and Tailscale transitions on real hardware remain unverified.

## Next slice

CAST-04, map MA’s queue to library items and keep the position ([#95](https://github.com/marcus-gt/maekster-android/issues/95)).
