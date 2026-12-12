# CAST-06 — Transport while casting

**Complete.** [Issue #97](https://github.com/marcus-gt/maekster-android/issues/97). Started on clean `feature/casting` at `276918a9`.

- [x] Play/pause, next, previous, seek (whole seconds), jump in the queue (`play_index` by `queue_item_id`), shuffle and repeat map to the `player_queues/*` commands in `CAST_API.md` §4.
- [x] Every command goes to `synced_to ?? player_id` from the latest `player_updated`, so a grouped member commands its leader's queue.
- [x] The UI redraws from MA's events; failures show a snackbar.
- [x] Up-next editing and Clear upcoming are hidden while casting.
- [x] Exact-argument tests against the fake for each command, including a grouped member.

CastSession serializes commands and resolves the current target's leader at dispatch. PlaybackController routes transport through it while a speaker is selected, and Music Assistant events drive the displayed state. Queue rows jump by stable item ID. The cast queue still omits local editing controls. Command failures use the app snackbar.

The fake controller test failed before transport routing, then passed with exact command names and arguments, a grouped member, authoritative state updates, and a rejected command. Formatting, debug assembly, full unit tests, ktlint and Android lint all passed using the Gradle wrapper and Android Studio JBR. This slice was verified with the fake in JVM tests. No device, live BluOS or owner-server check was performed.

Next: CAST-07, play and enqueue while casting ([#98](https://github.com/marcus-gt/maekster-android/issues/98)).
