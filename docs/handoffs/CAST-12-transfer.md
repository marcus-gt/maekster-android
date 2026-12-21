# CAST-12 — Move the queue to another speaker

**Status: COMPLETE.** Issue #117, parent #3, branch `feature/casting`. Started from clean CAST-11 commit `9fe738fe`; CAST-07 gate is complete.

## Acceptance criteria

- [x] Picking another speaker while casting sends `player_queues/transfer` (source = the current queue, target = the new speaker, auto-play).
- [x] The source keeps its group after a transfer: ungroup the source's members, or move them along, as chosen in the sheet.
- [x] The target follows the moved queue; the UI redraws from events.
- [x] Tests against the fake, including a grouped source.

## Implementation and verification

- Implemented the selection path and group choices. Only compatible speakers can bring the old followers along, and a configured preferred leader cannot become a follower. A destination that follows another speaker is detached and confirmed before transfer. After the move, the app follows the destination's MA queue while group cleanup settles.
- Added controller coverage for queue/position, split, move with members and delayed member confirmation, plus a Compose sheet test.
- Initial pre-change run stopped at a test compiler warning; corrected the test.
- The focused run without the transfer command failed all three transfer regressions. Restored the command. The Compose sheet test passed with the production guard. Automatic approval review rejected a temporary inversion of that guard because it could allow transfer actions in the wrong state. The guard stayed in place.
- Added coverage that waits for a destination speaker to leave its old group before transferring to its queue.
- Passed formatting, debug assembly, the full JVM suite, ktlint and Android lint with the Gradle wrapper and Android Studio JBR. The first combined run checked formatting before formatting finished. The subsequent check on formatted sources passed.
- No owner server, physical phone, emulator or BluOS hardware used. The timing of actual speaker handoff and regrouping remains unverified on hardware.

Next: CAST-13 ([#118](https://github.com/marcus-gt/maekster-android/issues/118)), safe grouping.
