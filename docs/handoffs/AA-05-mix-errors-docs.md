# AA-05: Now Playing Instant Mix, driver messages, docs

Status: **DONE in code; checks below; DHU not checked** (1 Jan 2027). Branch `feature/android-auto`, on top of AA-04.
Voice search (the spec's "if time allows" part) is a separate change: see `AA-05b-search.md` once it exists.
Spec: [ANDROID_AUTO_SPEC.md](../ANDROID_AUTO_SPEC.md) §5, §7 (failures), §9.

## What changed

- **Instant Mix on the car's Now Playing.** `MIX_COMMAND` (`maekster.INSTANT_MIX`), a `CommandButton.ICON_RADIO`
  titled "Instant Mix". `AutoPlayRouter.mixFromPlaying()` seeds `MixSeed.Song` on `PlaybackController.state.item` and
  calls `InstantMixPlayer.play`, as the phone's song menu does (server online, cached or local mix of downloads
  offline). It starts through the phone path (`playMix`), not the session, because the car is already connected to the
  playing session.
- **Button while a car is connected.** `PlaybackService.publishButtons()` sets the session-wide list to heart +
  Instant Mix while any car controller (`isAutoCompanionController` / `isAutomotiveController`) is connected, and to
  the heart alone otherwise; `onPostConnect` and `onDisconnected` of a car republish it. Fix of 2 Jan 2027: the first
  version set heart + mix per car controller, and the DHU showed no mix button. `dumpsys media_session` showed
  the platform session carrying only "Add to Favorites": Android Auto 17.9 is a legacy controller and reads the platform
  session's custom actions, which Media3 builds from the session-wide list (the notification's). So during a drive the
  phone's notification also shows Instant Mix; outside the car it keeps the heart alone.
- **Driver messages.** `AutoPlayException(messageRes)`; `driverError()` in `AutoLibraryCallback.kt` maps failures to
  a `SessionError` with a localized message, sent with `MediaSession.sendError(controller, …)` from `onSetMediaItems`
  and from the mix command. Mapping: nothing to mix `mix_empty`; mix crashes `mix_failed`; mood radio results by the
  phone's `moodRadioMessage` (else `mood_radio_failed`); stale/unknown ids `auto_item_unavailable`; a tap while casting
  `auto_casting`; anything else `auto_play_failed`. Unknown mood keys are now a bad id, not a crash.
- Docs: README (Android Auto feature and the Unknown sources steps), `PRIVACY.md` (Android Auto section: browsing is
  offline, artwork provider URIs carry identity only), `docs/RELEASE_READINESS.md` (M4.5 DHU and car checklist).
- Strings: `auto_item_unavailable`, `auto_play_failed`, `auto_casting` (English only ships).

## Tests

`AutoLibraryTest`: `instantMixStartsFromThePlayingSongAsTheSongMenuDoes` (no song: `mix_empty`; after an album plays,
the queue is an Instant Mix containing the seed), `aTapThatCannotStartTellsTheDriverWhy` (Smart shuffle with no songs,
mood radio with AudioMuse unreachable, stale album, unknown mood, generic). Both fail without the change (no
`mixFromPlaying`, no `driverError`).

## Verification

- 1 Jan 2027: targeted `AutoLibraryTest` 9/9, `AutoHomeTest` 6/6, `CastPlaybackServiceTest` 9/9. `ktlintFormat`, then
  `assembleDebug testDebugUnitTest ktlintCheck lintDebug -Pkotlin.incremental=false`: BUILD SUCCESSFUL, 2418 tests,
  0 failures, 0 errors, 0 skipped. Committed on the owner's standing instruction; not pushed.
- **Not verified:** that Android Auto 17.9 shows the Instant Mix button (Media3 sends it as a legacy custom action) and
  shows `sendError` messages (Media3 sets a non-fatal error on the legacy playback state). Needs the DHU.
- 2 Jan 2027 fix: `CastPlaybackServiceTest.instantMixJoinsTheSessionWideButtonsOnlyWhileACarIsConnected` treats a
  browser with a `car` connection hint as the car (`PlaybackService.carControllerForTest`). The session-wide list
  gains the mix button while the browser is connected and loses it after release. Fails on the per-controller version.
  Full checks: BUILD SUCCESSFUL, 2422 tests, 0 failures. On the Pixel 9 nightly, `dumpsys media_session` lists
  "Add to Favorites" and "Instant Mix", and the owner saw the Instant Mix button on the DHU's Now Playing.
  Still unchecked on the DHU: what tapping it does, and the `sendError` messages.

## Known gaps

- No buffering state while a mix or mood radio builds (spec §7); the car keeps the previous state until it starts.
- `auto_casting`: the car can't play from its tiles while the phone casts; switching back is done on the phone.

## Next

DHU: Instant Mix button visible and working, messages for a mood radio without AudioMuse and a tap while casting.
Then AA-05b (voice search), or stop if the owner prefers.
