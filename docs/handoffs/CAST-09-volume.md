# CAST-09 — Speaker and group volume

**Status: COMPLETE.** Issue #113, parent #3, branch `feature/casting`.

## Acceptance criteria

- [x] Group slider bound to `group_volume` (`players/cmd/group_volume` on the leader); one slider per speaker bound to `volume_level` (`volume_set`).
- [x] Mute where `mute_control != "none"`; no slider where `volume_control == "none"`.
- [x] Sends throttled (about 150 ms, final value on release). The UI redraws from `player_updated` and never computes group levels itself.
- [x] Now Playing shows the target's volume slider while casting.
- [x] Tests against the fake: throttling, group vs single, no-volume speakers. Live testing only with the owner's OK and volume limits.


## Progress

CAST-05 gate and clean starting tree confirmed at `9a5959ea`. App-scoped speaker controls send individual volume and mute to the speaker and group volume to the selected target's leader. The Play on sheet has per-speaker controls and the selected group's slider. Now Playing uses the selected target's volume. Player events supply the displayed levels.

The fake group/routing regression failed with no-op commands. Four further regressions failed with the throttle, volume and mute guards, and Now Playing slider hookup deliberately disabled. All mutations have been restored. With all mutations restored, ktlint formatting, debug assembly, the full JVM suite (including the fake and Robolectric tests), ktlint and Android lint passed. Used the Gradle wrapper with Android Studio’s JBR and Kotlin incremental compilation disabled because Nix was not on the IDE shell’s PATH. No emulator, physical device, live Music Assistant server or speaker was used.

Next: CAST-10 ([#115](https://github.com/marcus-gt/maekster-android/issues/115)), MediaSession, notification and volume keys.
