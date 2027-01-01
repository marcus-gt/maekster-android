# CAST-08 — Switch back to this phone

**Complete.** [Issue #99](https://github.com/marcus-gt/maekster-android/issues/99). Started on clean `feature/casting` at `afe28d42`, after CAST-07.

- [x] `player_queues/pause`, then `get` (current index, position by `CastClock`), page the items, map them to Navidrome song ids.
- [x] Write the local queue (song entries) and cursor, target Phone, and start local playback at that track and position.
- [x] Items not in the mirror are skipped, with a message saying how many.
- [x] "Stop casting": pause MA and target Phone without playing.
- [x] Tests against the fake, including a shuffled MA queue and a missing item; each fails without the behaviour.

This phone pauses the selected speaker queue, reads its position and pages its tracks in playback order. The queue and cursor are saved together. The phone resumes at the next mirrored track from zero if the current track is missing, or the last mirrored track if none follow. When nothing can be imported, the phone keeps its saved queue and stays paused. Stop casting also leaves the phone paused and retains its saved queue. (Changed on 1 Jan 2027 at the owner's request: stop casting now takes the speaker's queue paused, without ungrouping. See CAST-15.)

The two-page regression failed against the previous controller. Deliberately omitting pause in Stop casting and retaining elapsed time for a missing current track each failed its own test. After restoring both behaviors, formatting, debug assembly, the full JVM suite, ktlint and Android lint passed with the Android Studio JBR and Gradle wrapper, with Kotlin incremental compilation disabled. No emulator, physical device, live Music Assistant server or speaker was used.

Next: CAST-09, speaker and group volume ([#113](https://github.com/marcus-gt/maekster-android/issues/113)).
