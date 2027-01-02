# Fix — Home's "Recently played" going out of date

**Status: IN PROGRESS. Code and tests are done; the owner's phone check is open. Not committed.**
Branch `fix/cast-foreground-reconnect`, off `main`, together with the cast reconnect fix recorded in the CAST-15 handoff.
The request named `feature/android-auto`; the owner redirected it to this branch.

## Problem

"Recently played" on Home was weeks old until a manual "Sync library now". Cast plays never update local play data:
Music Assistant scrobbles them to the server, and maekster deliberately stays silent. So they only arrived through a
full sync. Automatic sync had fallen behind without any visible sign.

## Step 1: why automatic sync fell behind (not settled)

- The phone wasn't connected, so no `sync` log lines were read.
- `AutoSync`'s `auto-sync due=… mode=… network=…` line is logged at debug level. Nightly and release builds record
  info and above only, so on those builds that line never appears, neither in logcat nor in the shared log file.
- **Metered-VPN theory: unlikely.** Tailscale's Android `IPNService.kt` calls `setMetered(false)` on Android 10 and
  later. Its VPN therefore inherits the underlying network's meteredness, so on unmetered Wi-Fi `networkMode()`
  should report Wi-Fi. This comes from the public source and the Android docs; it wasn't checked on the phone. A
  Wi-Fi network that is itself marked metered would still read as Mobile.
- A confirmed contributor in the code: `runSync` saved `lastSyncAt` before syncing. A sync that failed (for example
  when the app opened before the VPN was up) or was interrupted therefore counted as done for the whole interval,
  silently.

## What changed

- **Recent-plays refresh** (`data/sync/RecentPlays.kt`):
  - Asks for one `getAlbumList2 type=recent` page of 50 albums, via the new `MusicSource.recentlyPlayedAlbums` and
    `albumSongs` (Subsonic: `getAlbum`).
  - For albums the server played later than the local copy, it reads the songs and raises their `played` and
    `playCount` with MAX (`LibraryDao.raiseSongPlay`).
  - It then derives the changed albums' play data with the same SQL as the full recompute
    (`ALBUM_PLAY_DATA_FOR_ALBUMS_SQL`) and reruns the artist aggregates, all in one transaction (`applyServerPlays`).
  - Albums missing locally are skipped. Nothing is upserted or pruned.
- **Scheduling** (`SyncManager`):
  - `refreshRecentPlays()` runs from `HomeRoute`'s `LifecycleStartEffect` (Home shown or app foregrounded), at most
    once a minute.
  - `refreshRecentPlaysAfterCastPlay()` runs 20 s after `castPlayRecorder` saves a cast play, ignoring the throttle.
  - It is skipped when offline, without a server, with sync mode Off, or during a full sync. One `Mutex` guards writes
    for both, and the refresh only `tryLock`s.
  - Mobile data is allowed. Failures are logged only; there is no spinner.
- **Failed syncs:**
  - `lastSyncAt` is saved (as the attempt's start time) only after success.
  - `requestAutoSync()`, now used by `AutoSync`, skips while a sync runs and for 14 min after a failed attempt. 14 min
    rather than 15 so that `AutoSync`'s 15-minute poll is the one that retries.
  - The hold is kept in memory, so it covers reopening the app but not a restarted process. Manual syncs always run.
- No schema change, dependency, setting or scrobbling change. `Scrobbler` is untouched.

## Tests

- `RecentPlaysTest` (new, MockWebServer and Room), covering:
  - a newer server play moves the album and its artist to the front, and survives `recomputeVisibleAggregates`;
  - older server values never move local data back;
  - only play columns change (stars, title, year intact), and unknown albums are neither fetched nor added;
  - offline and sync mode Off, the once-a-minute throttle, and a running full sync;
  - a cast play refreshes, bypasses the throttle and sends no `scrobble`.
- `SyncManagerTest`:
  - `aFailedSyncTellsTheUser` now expects `lastSyncAt` to stay 0. This is a deliberate change; it pinned the old
    behaviour.
  - The new `aFailedSyncHoldsOffAutomaticSyncsForAWhileButNeverAManualOne` covers the hold, the retry after it, an
    immediate manual sync, and `lastSyncAt` after a success.
- `ScrobblerTest` is unchanged and passes.

## Verification

- `:app:ktlintFormat` passed.
- `:app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug -Pkotlin.incremental=false` passed:
  2,389 tests, 0 failures or skips. `git diff --check` passed.
- The first full run failed `LibraryVisibilityTest`: the new `albumPlayed` read used `library_albums`. It now reads
  the `albums` view, so albums in turned-off libraries are skipped.
- **Fail-without-change.** The new tests use new APIs, so they can't run against the old code. Instead, in a
  throwaway worktree, six old behaviours were reintroduced one each:
  - `lastSyncAt` saved before syncing;
  - no failure hold;
  - an unguarded song update;
  - no throttle;
  - no offline or Off gate;
  - a cast play without the refresh.

  Each mutant failed its targeted test, and the other tests passed. The full-sync exclusion test wasn't
  mutation-checked.
- **Not verified:**
  - anything on the phone, including the Step 1 logs;
  - whether Navidrome's `getAlbumList2 type=recent` carries `played` on albums as the tests assume (the OpenSubsonic
    `played` field). Without it, the refresh finds nothing and does nothing;
  - how soon Music Assistant scrobbles after a track ends (the 20 s delay is an assumption);
  - the cost of the whole-library artist recompute on a large library; it runs only when an album changed.

## Owner phone check (open)

1. Phone play: with "Scrobble to server" on, play an album you haven't played recently for 30+ s. Go back to Home: it
   should be first in Recently played right away, as before.
2. Cast play: cast a different album and let a track finish (or skip after 30+ s). Wait about a minute, then open Home
   or bring the app to the foreground. That album and its artist should move to the front without a manual sync.
