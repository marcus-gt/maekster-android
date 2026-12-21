# CAST-11 — Setting for stopping music on swipe-away

**Status: COMPLETE.** Issue #116, parent #3, branch `feature/casting`. Owner device checks pending.

## Acceptance criteria

- [x] On (default): phone playback pauses and the service stops. While casting, pause the target MA queue, wait up to one second for the reply, then stop.
- [x] Off: active phone playback keeps its session and notification; paused phone playback stops the service. While casting, speakers continue while the app closes its connection and service.
- [ ] Queue and position stay saved either way, including for the Resume shortcut. Fake MA verifies queue and position on reconnect; phone shortcut and saved-position behavior still need a device check.
- [x] D8 updated in the roadmap and reflected in feature parity.
- [x] Regression tests for both settings, phone and cast playback.
- [ ] Owner checks swipe-away on the phone in both modes.

## Implementation

- Settings > Playback exposes a default-on DataStore switch.
- PlaybackService applies the task-removal policy, checkpoints phone position through PlaybackController before teardown, and routes speaker pause through CastSession to the current queue.
- CastSession closes its socket until the app returns to foreground, retaining the selected speaker and MA queue.

## Verification

- Passed ktlint formatting and check, debug build, full JVM unit suite, and Android lint with the Gradle wrapper and Android Studio JBR. Nix was unavailable in the IDE shell.
- Both cast regressions failed against the original swipe-away path. Both active-phone tests failed with the decision inverted. Restored the implementation and passed all service regressions, including the paused-phone case and cast queue/position on reconnect.
- No physical phone, emulator, live Music Assistant server or BluOS speakers were used.

Started from clean CAST-10 commit `4fda6519`. Next: CAST-12 ([#117](https://github.com/marcus-gt/maekster-android/issues/117)), moving the queue to another speaker.
