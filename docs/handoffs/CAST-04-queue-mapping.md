# CAST-04 — Queue mapping and position

**Status: COMPLETE.** Gate CAST-03 complete. Started from clean `feature/casting` at `df69391a`.

- [x] `CastQueueMapper`: Navidrome song id from `streamdetails.item_id`, else the first `opensubsonic` provider mapping; never parse `uri`.
- [x] Look the id up in the local Room mirror (visible views, active server) for title, artists, album and cover art. Not in the mirror (added from MA's UI, not synced yet, hidden library): fall back to MA's own name, artists, album, duration and image path. No on-demand metadata fetches.
- [x] Cover art from the item's coverArt id through the app's `getCoverArt` and cache keys; `127.0.0.1` paths ignored.
- [x] Queue items paged with `player_queues/items` (limit 200), refetched on `queue_items_updated`.
- [x] `CastClock` (pure): position from `elapsed_time`, `elapsed_time_last_updated` (the NAS's clock) and an estimated clock offset; advances only while playing; resets on `queue_updated` and `queue_time_updated`.
- [x] Tests: duplicate albums (streamdetails wins), provider-URI items, an item missing from the mirror, clock offset, paused clock, seek jump.

## Implementation and verification

Implemented bounded 200-item Paging loads, a batch lookup through the visible Room views, source-scoped cover art, and a monotonic clock anchored to queue and seek events. Nix is unavailable in the IDE shell, so verification uses the wrapper and Android Studio JBR.

All eight new tests failed under temporary regression changes covering queue refresh, seek events, offset, paused position, ID selection, fallback art, and Room visibility. Those changes were restored. The restored implementation passed the full unit suite, including all eight new tests.

`:app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` passed. No device or live speaker test was run. The owner's server was never contacted.

Next: CAST-05, the Play on sheet, playback target and scrobbling gate ([#96](https://github.com/marcus-gt/maekster-android/issues/96)).
