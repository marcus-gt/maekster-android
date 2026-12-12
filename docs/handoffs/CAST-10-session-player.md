# CAST-10 — Media session, notification and volume keys while casting

**Status: COMPLETE.** Issue #115, parent #3, branch `feature/casting`. Owner phone checks pending.

## Acceptance criteria

- [x] `MusicAssistantPlayer : SimpleBasePlayer` reading `CastSession`: current item and neighbours with metadata and artwork, play/pause, next, previous, seek, interpolated position.
- [x] `DeviceInfo(PLAYBACK_TYPE_REMOTE, 0, 100)` with volume commands, so the hardware volume keys move the target's (group) volume in small steps.
- [x] `PlaybackService` swaps it in with `MediaSession.setPlayer` when casting starts and back to the ExoPlayer on hand-back. The ExoPlayer is paused and holds no audio focus while casting. `PlaybackHistoryRecorder` stays on the ExoPlayer.
- [x] The notification's favourite button follows the cast item (hidden for items not in the mirror).
- [x] Robolectric tests for state mapping and command handling.
- [ ] Owner checks on the phone: notification, lock screen, headset buttons, volume keys; how the system labels the output.

## Implementation

- `MusicAssistantPlayer` publishes the current item and a bounded window of adjacent items from `CastSession`, including the first item at repeat-all wrap. It uses the cast clock, Music Assistant's transport commands and the selected speaker's group leader for group volume.
- `PlaybackService` swaps players in the existing MediaSession and disables ExoPlayer's audio-focus handling while casting. The app's controller keeps the session binding for lifecycle and accesses the service-owned phone player for its local window. Playback history remains attached to that phone player.
- The notification resolves cover art by cast source and cover-art ID, and observes the cast song's mirrored Room row for the favourite button.

## Verification

- Passed formatting, debug assembly, the full JVM unit suite, ktlint and Android lint. Used the Gradle wrapper with Android Studio’s JBR and disabled Kotlin incremental compilation because Nix was unavailable in the IDE shell.
- Robolectric covered state, metadata, artwork, clock, transport, repeat wrap, group volume, the session swap and favourite visibility as the mirror changes. Deliberately disabling artwork, group routing, repeat wrap and the mirror requirement made their respective regressions fail. Restored all mutations before final checks.
- No emulator, physical phone, live Music Assistant server or speakers were used. The owner still needs to check the actual notification and lock screen, headset buttons, hardware volume keys and Android's remote output label.

Started from the clean CAST-09 commit `25247e71`. Next: CAST-11 ([#116](https://github.com/marcus-gt/maekster-android/issues/116)), the stop-on-swipe-away setting.
