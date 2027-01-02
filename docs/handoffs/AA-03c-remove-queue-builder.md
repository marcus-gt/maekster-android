# AA-03c: remove the Queue Builder from Android Auto

Status: **DONE** (checks pass; committed on the owner's request, 31 Dec 2026).
Branch: `feature/android-auto`. Spec: `docs/ANDROID_AUTO_SPEC.md` §2, §3.5, §9.

## Why

Owner review on the DHU, 31 Dec 2026: the AA-03b Queue Builder tab needed 5-6 screens of scrolling to make a
selection, which is unsafe while driving. Owner decision: "Lets build it into one screen. Compact buttons for the
genres, decades and moods. If this is not possible its not a feature we can have at all."

It is not possible with the media browse UI (`MediaLibraryService`): Android Auto draws those screens and offers only
lists and grids of tiles, with no toggles. Each pick has to open a new page. Pills exist only as Chips in the Car App
Library 1.9 alpha, inside templated media apps (beta, Play test tracks only, behind "Enable CAL Beta Features"), and that
would replace the whole car UI. So the feature is removed.

## What changed

- `AutoPlayRouter`: root has `home` and `library` only. Removed the Queue Builder page builder, chips, picks title,
  `act/qb/...` and `act/build/last/...` play routing, the `QUEUE_BUILDER`/`BUILDER_PAGE` ids and `categoryGridChildren`.
  `homeChanges` no longer watches the last build. Old ids now return nothing and start nothing.
- `AutoMixes`: drops `queueBuilder`, `index`, `picks`, `builtPicks` (AppModule updated).
- `PlaybackService.notifyHomeChanges`: notifies `home` only.
- `QueueBuilderPlayer`: the session-start overload added for the car in AA-03 is folded back into `play`.
- Deleted `AutoPicks.kt`, the `auto_last_build` string, the car-only `AutoIcon`s (LastBuild, BuildPlay, Picked, Genres,
  Decades, Moods, the six Queue Builder moods, `of(QueueBuilderMood)`) and their drawables (`ic_auto_replay`,
  `ic_auto_play_arrow`, `ic_auto_check_circle`, `ic_auto_category`, `ic_auto_calendar_month`, `ic_auto_mood`,
  `ic_auto_mood_bad`, `ic_auto_celebration`, `ic_auto_music_note`).
- The phone's Queue Builder, its widget and `QueueCollection.QueueBuilder` are untouched.

## Tests

- `AutoHomeTest.theCarHasNoQueueBuilderTabOrPages`: root is `[home, library]`; `queuebuilder`, `qb/...`, `act/qb/...`
  and `act/build/last/...` give no children and no item. Fails on the AA-03b code (root had three tabs).
- `AutoHomeTest.aTileFromAnotherServerOrAnUnknownTileStartsNothing` now includes `act/qb/1/Rock//` and `act/build/last/1`.
- `CastPlaybackServiceTest.aColdBrowserGetsHomeAndLibraryTabs...` expects two tabs.
- Removed the Queue Builder parts of the routing-parity and offline tests.

## Verification

- 31 Dec: `ktlintFormat`, then `assembleDebug testDebugUnitTest ktlintCheck lintDebug -Pkotlin.incremental=false
  --rerun-tasks`: BUILD SUCCESSFUL, 2388 tests, 0 failures, 0 errors (reports checked fresh).
- The new tab test fails on the AA-03b code by reasoning (root had three tabs); not run against it.
- `assembleNightly` installed on the owner's Pixel 9 (13:08). DHU: not yet checked by me; the owner is reviewing.

## Git state

Committed on `feature/android-auto` on top of `e594d6a2` ("remove the Queue Builder from Android Auto (AA-03c)").
Not pushed.

## Next action

None for this slice. The owner has not explicitly confirmed the two-tab root on the DHU yet.
