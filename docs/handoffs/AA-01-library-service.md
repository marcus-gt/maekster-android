# AA-01 — Library service and playback routing (#23, M4.5)

**DHU-VERIFIED, awaiting owner review · 21 Dec 2026.** Done-when criteria met on the DHU (see below). Mid-album
selection is deferred by the owner. No real-car result.
Owner approved approach A and phone-only browse starts. Keep speaker transport intact without an automatic
output switch. Committed on `feature/android-auto` with owner authorization (21 Dec 2026). Not pushed.
Branch `feature/android-auto` from fetched `origin/main` at `7600c69e` (casting PR #122 merged).
Clean start. LIB-09 and CAST-15 still list live checks, both branches merged. Older detached UX-44 edits
left untouched (current handoff complete). Added the owner's [20 Dec spec](../ANDROID_AUTO_SPEC.md)
verbatim from Downloads. AA-01 only.

## Implementation

- `PlaybackService.kt` hosts one MediaLibrarySession, keeping STAR, session activity, bitmap loader, history,
  KnownDurationPlayer, speaker swaps and swipe policy. Manifest retains the original binding action, adds
  both library actions and references `automotive_app_desc.xml`. No new dependencies or Play Services.
- `AutoLibraryCallback.kt` returns the root immediately. `AutoPlayRouter.kt` gives Home and Library the
  same single recent album, or a downloaded album offline. Play plus at most 99 tracks, IDs encoded by
  source and context. Room reads only. No account or unusable credentials gives a prompt to open the phone.
  Full shelves, artwork, search and extra actions remain out of scope.
- `PlayerConnection.kt` binds through a MediaController but hands the controller a handle for the actual
  local player. Phone window updates never pass through onSetMediaItems. `PlaybackController.kt` shares
  local start, shuffle, saved restore, offline filtering and bounded window planning. Phone applies as before.
  Auto completes a future with the plan under the transition guard. Media3 owns set/prepare/play.
  `Media3PlayerHandle.kt` shares URI, clipping, history and gain conversion. No direct Auto ExoPlayer calls.
- On the first set or bare Play, join/start the existing connection without an activity. Handle attachment
  completes before restore takes startLock. The session request owns the lock and publishes once. Normal
  connect skips the redundant paused restore when already initialized. A root request now connects too (see the cold-card fix).
  A metadata-only request reads one saved item without applying it.

## Verified in the Gradle sources for androidx.media3:media3-session:1.11.1

Line numbers below refer to the pinned sources JAR under `androidx/media3/session/`.

- `MediaLibraryService.java` 82–167, 185–203, 1047–1065 extends the session service. Its library session
  callback inherits the session callback. Keep one session and existing token binding (`SessionToken.java`
  149–161 prefers the library action). Return an immediate browsable root. Legacy root waits synchronously
  (`MediaLibraryServiceLegacyStub.java` 83–103). Never wait for connection or Room there. Load children from Room asynchronously.
- `MediaSession.java` 1958–1966, 2036–2047 delegates set to add by default, preserving index and time.
  Add rejects any missing local configuration. Override set for a single recognized URI-less browse ID,
  validate active source and availability before mutation, preserve normal configured items via the default.
  Actual legacy queue additions dispatch to add (`MediaSessionLegacyStub.java` 1168–1196). Do not implement enqueue.
- `MediaSessionLegacyStub.java` 579–619, 1113–1165, 1332–1346 maps playFromMediaId to mediaId and
  playFromSearch to default ID plus requestMetadata.searchQuery. Both carry extras, call set with one item
  and unset index/time. Prepare variants use the same callback. Success sets items, prepares if idle or seeks
  to default if ended, then plays only for play requests. Search routing stays deferred. A modern set alone
  just sets (`MediaSessionStub.java` 262–285, 1328–1368).
- **Reject B.** `MediaUtils.java` 227–246 calls setMediaItems even for an empty list when change-items is
  available, clearing the local playlist. Unset index resets position. Failure skips the legacy continuation
  silently but modern failures map to unsupported/unknown and cancellation to skipped (`MediaSessionStub.java`
  209–235). No portable successful no-op. A failed future alone cannot show a driver error.
- `MediaSessionImpl.java` 1316–1389 handles bare Play with a current item normally. Empty player with set/change
  available invokes onPlaybackResumption(true), installs the result and handles Play. Even failure attempts
  Play, so guard against stale requests. System UI recent metadata (false) needs only one local item, no
  mutation or playback. That path is gated on a declared media-button receiver (`MediaLibrarySessionImpl.java`
  142–190, 443–478 and `MediaSessionLegacyStub.java` 203–205, 832–834). It is separate from bound Auto Play.
  No such receiver in the app manifest or requested in §8. Force-stop discovery must be checked on the host.

## Verification and next action

- Final assembleDebug, full testDebugUnitTest (including playback, queues and widgets), ktlintCheck and
  lintDebug passed together in 2m 18s. ktlintFormat and Git whitespace checks also passed. No Nix here,
  used the CLAUDE.md fallback with the wrapper, Android Studio JBR and two workers.
- Three tests failed against old behaviour and passed after implementation (browser tabs, bounded album
  with stale-source rejection, cold saved offset). Robolectric MediaBrowser then selected the second track
  through the real session. The offline test environment initially produced one item. Set an explicit
  online network in the fixture and aligned browsing with controller offline state. Verified both tracks,
  one transition, correct SQL reference and cursor, no autoplay on set. Subscription failed with -6 before
  onGetItem and passed after it. No audible playback or host behaviour inferred from these tests.
- Android lint required MEDIA_PLAY_FROM_SEARCH. Owner approved suppressing only
  MissingIntentFilterForMediaSearch in app/lint.xml until AA-05. Revisit there. No voice intent advertised.

**Takeover check, 21 Dec 2026 (second session).** Working tree matched this handoff (no `PlayerConnection.kt`
edit: it already binds through a MediaController). Clean non-incremental test compile plus a full rerun of
`testDebugUnitTest` passed. Still no `extras/google/auto` in the SDK. The adb server (from 10:50) was wedged
in an exiting state, holding port 5037, so no device was reachable. On the DHU, watch for phone queue sync after
an Auto pick: `updating` covers only publishing the plan, not Media3 applying it later on the app thread.

**DHU results, 21 Dec 2026 (IN PROGRESS).** DHU 2.1 (mac-arm64) with Pixel 9 on GrapheneOS (Android 17), Android Auto
17.9.664044 under sandboxed Play, Unknown sources on. The AA-01 debug build was installed over the owner's nightly (same ID
and key, data kept). adb on port 5038 because the 5037 server is stuck in the kernel. Verified: discovery (mækster tile
appears after an Auto reconnect, with the brand mark). Home and Library both list the recent album. Album page shows Play
and the track. Play starts playback with title, artist and artwork, and the phone session is PLAYING with the same metadata.
The heart fills and clears (left unstarred). Autoplay refill enabled Next, and Next moved to the following autoplay item
(phone session matched it). The Auto Queue view lists the album track, then the playing autoplay item, then the next one.
Finding: Auto shows a search button. Search is out of scope until AA-05, so the button's behaviour is not yet recorded.
Owner confirmed that the phone app's queue matched the car (2013 vol. 1 → 2019 vol. 7 playing → 2017 vol. 5).
Force-stop while playing 2019 vol. 7 at 2:04: Auto restarted the service by itself and browsing worked again. A DHU
`keycode media_play` resumed the same item at 2:01 (last saved position), PLAYING, with the queue window kept.
**Gap:** before that, the dashboard card reads "mækster · Tap to open" with Play greyed out. After a cold start the
session reports state NONE with no metadata until something sends Play, so tapping the card's Play does nothing.
Cause: no paused restore when Auto only browses. Owner decision pending on fixing this in AA-01.
Not yet done: mid-album selection (deferred by the owner, because the recent album is a single-track mix) and the
custom browse action probe.

**Cold-card fix (owner approved).** `AutoLibraryCallback.onGetLibraryRoot` now calls `AutoPlayRouter.prepareResume()`,
which calls the idempotent `PlaybackController.connect()`. On connect, that does the same paused `restore()` as opening the
app. The root still returns immediately. This reverses the earlier "no self-bind for browse alone" choice. Test
`aColdBrowserGetsTwoTabsAndTheSavedQueuePausedSoTheCarCanResumeIt` replaces the old cold-browser test. It seeds a saved
queue and needs a `SubsonicSource` so stream URIs build. It failed without the call (9 run, 1 failed) and passes with it.
On the DHU, after reinstall and a reconnect, the service restored 2019 vol. 7 at 8:24. Android Auto's own autoplay
("autoplay should trigger: any media duration higher than threshold") then resumed it at 8:39, and it did the same again
on the next reconnect. Not directly observed: a manual tap on the card's Play while restored but paused, because
Auto autoplayed first. The legacy state stays NONE until Play, because the restore does not prepare, as on the phone.

**Custom browse action probe (12:52–12:55, removed).** A temporary Media3 `setCommandButtonsForMediaItems` "Like"
button with an `android.resource` icon URI, plus `setSupportedCommands` on the stub track. Nothing rendered on the track row.
Logged root request from `com.google.android.projection.gearhead`: controllerVersion=0 (legacy browser),
maxCommandsForMediaItems=0, and its hints have no `BROWSER_ROOT_HINTS_KEY_CUSTOM_BROWSER_ACTION_LIMIT`. **Android Auto
17.9 (phone projection) does not advertise custom browse actions.** Do not plan row hearts or Instant Mix row buttons
for Android Auto. Useful hints from the same log: `KEY_ROOT_CHILDREN_LIMIT=4` (at most 4 root tabs, for AA-03/04) and
`BrowserIconSize=56` (for AA-02). Probe code fully removed; grep shows no remnants.

**For AA-05:** Auto shows a search button because Media3 sets `SEARCH_SUPPORTED` whenever `COMMAND_CODE_LIBRARY_SEARCH`
is available (`MediaLibraryServiceLegacyStub` ~line 122), and it is by default. Remove that command in `onConnect` until
search exists. Tapping it was not tested.

**Final checks** (after the probe was removed, wrapper + Android Studio JBR, no Nix): `ktlintFormat` passed, then
`assembleDebug testDebugUnitTest ktlintCheck lintDebug --rerun-tasks -Pkotlin.incremental=false` passed
(2376 tests, 0 failures, 0 errors). Device state: the clean AA-01 build is on the Pixel
in place of the nightly. Reinstall a nightly to go back. adb server on port 5037 (pid 12212) is unkillable until a Mac reboot.

**Next action:** push or open a PR only when the owner asks. Mid-album selection on the DHU needs a
multi-track album (offline mode or AA-03/04 lists). Do not start AA-02 without direction.
