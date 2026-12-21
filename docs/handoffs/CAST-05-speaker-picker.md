# CAST-05 — Play on sheet and playback target

**Status: COMPLETE.** [Issue #96](https://github.com/marcus-gt/maekster-android/issues/96). Started from clean `feature/casting` at `0ba43d23`.

- [x] With casting on, Now Playing opens a “Play on” sheet with This phone first, current output, the API 34+ system output switcher, and speaker status lines for playing with title, paused, idle, external input, and unavailable.
- [x] PlaybackController persists Phone or Speaker(playerId) and restores the speaker only if its queue still has items.
- [x] CastSession drives controller state and position, speaker labels in both players, the read-only queue, and widgets. Local callbacks are gated and the local queue window stays separate.
- [x] Casting suppresses Subsonic now-playing and scrobble, ListenBrainz, and play count changes. Regression test fails without the gate.
- [x] Selecting an idle speaker only selects it.
- [x] Compose and controller tests, sheet screenshot, and emulator check with the fake.

## Implementation

The selected speaker ID lives in DataStore and is cleared when the saved account changes or casting is disabled. Warm selection reads the target queue through CastSession. A cold start validates the saved speaker against the connection snapshot and queue before showing cast state. Choosing This phone returns to the paused local queue. Speaker transport and queue transfer belong to later slices.

## Verification

- `:app:ktlintFormat` followed by `:app:assembleDebug :app:ktlintCheck :app:lintDebug` passed. Used the Gradle wrapper and Android Studio JBR because Nix is absent in the IDE shell.
- The full `:app:testDebugUnitTest` suite passed. The scrobbling test failed before the gate. The picker test failed with partially visible status rows. Deliberately regressing speaker playing state and the idle widget title failed both targeted assertions. Restored both files byte for byte and reran the focused casting, widget and scrobbler tests successfully.
- Recorded and inspected `app/src/test/screenshots/cast_speaker_picker.png` with Roborazzi. The screenshot is gitignored.
- On the API 37 Pixel 9 emulator with loopback Subsonic and Music Assistant fixtures, verified the Play on sheet, This phone’s system output switcher, selecting a speaker, its current item and advancing clock, the read-only queue, speaker restoration after process restart, and selection of This phone showing its previous track paused. The fake saw read-only Music Assistant commands.
- No physical phone, Bluetooth or wired hardware, or live BluOS check. The owner's Music Assistant was never contacted.

Next: CAST-06, transport while casting ([#97](https://github.com/marcus-gt/maekster-android/issues/97)).
