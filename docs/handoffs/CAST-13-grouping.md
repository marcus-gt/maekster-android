# CAST-13 — Group speakers safely

**Status: COMPLETE.** Issue #118, parent #3. CAST-09 and CAST-12 are complete.

- [x] "Play together" checkboxes for the other speakers under the target in the sheet.
- [x] GroupCoordinator serializes group changes, waits for every member's expected synced_to in player_updated, and disables controls with a spinner during the change.
- [x] Timeout offers "Ungroup <speaker>" recovery.
- [x] Preferred leader is target_player when grouped. Transfer the queue to it before regrouping.
- [x] Removing the leader preserves the queue on the remaining speaker and follows it.
- [x] Fake lag tests cover join, leave, immediate leader removal, preferred-leader sequencing and timeout.

## Checkpoints

- Started from a clean feature/casting at 229a45cb. Read issue #118 and confirmed its gates.
- Implemented the shared coordinator for grouping and CAST-12 transfers, preferred-leader handover, leader removal, and recovery in the picker. Added fake-driven and Compose regressions. Build and test verification are pending.
- Nix and standalone Gradle were unavailable in the IDE shell and standard system paths. The shell wrapper invocation timed out before a session appeared. Android Studio's Gradle task runner passed the focused CastSessionTest and SpeakerPickerTest run (20 tests). Confirmations require fresh player_updated events following each command, including each affected follower.
- Temporarily bypassed confirmation and hid the grouping section. The focused run failed all five added regression tests (four fake session tests and one Compose picker test). Restored both changes before formatting and the full verification run.

## Verification and handoff

- Android Studio Gradle runner passed `:app:ktlintFormat`, `:app:assembleDebug`, `:app:testDebugUnitTest` (2,349 passed), `:app:ktlintCheck` and `:app:lintDebug`. `git diff --check` passed.
- Grouping and queue handover were tested with the fake Music Assistant API and the sheet with Robolectric. No owner server, physical device or BluOS speakers were used. Live timing and speaker behavior remain unverified.
- CAST-14 ([#119](https://github.com/marcus-gt/maekster-android/issues/119)), cast plays in local history, is next.
