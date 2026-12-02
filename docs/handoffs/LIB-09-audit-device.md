# LIB-09 — Library selection audit, docs and device check

**Status: IN PROGRESS.** [Issue #88](https://github.com/marcus-gt/maekster-android/issues/88). LIB-06 to LIB-08 are complete. Started from clean `feature/library-selection` at `19caeb57`.

## Acceptance criteria

- [ ] A surface checklist in the handoff, each item verified with B disabled: Library tabs (artists, albums, songs, genres, playlists, favorites), Home shelves and genre grids, Discover, search and search history, pins, Downloads and Storage (Q6), Wrapped and stats (Q5), all widgets, launcher shortcuts and the media session/notification.
- [ ] `docs/architecture.md` describes the music folders, tagging and visibility layer. `docs/FEATURE_PARITY.md` marks this as Android-only. The roadmap row and D21 are final.
- [x] Emulator run against Navidrome 0.65.0 with two libraries using the LIB-01 fixture.
- [ ] The owner checks the nightly on the Pixel against their Navidrome, including the new Christmas library. Record what was and wasn't verified on the device.

## Surface checklist

Checked items have direct two-folder test evidence. Partial items show the remaining UI or device checks.

- [x] Library albums and artists: paging, shared artist and hidden-only artist, plus song and genre visibility in the Room fixture.
- [x] Library songs: the emulator rendered only the four Ugress tracks from Music Library.
- [ ] Library genres, playlists and favorites: verify the rendered lists. The Room fixture covers genre tags, favorite albums and offline playlist eligibility.
- [ ] Home shelves and genre grids: recently played/added and offline download count covered in Room. Check remaining shelves and rendered grids.
- [ ] Discover: LIB-08 covers the similar-song and artist caches, Fresh releases and mix selection. Check the rendered feed and all actions.
- [ ] Search and search history: the emulator returned no matches for Brad with Second disabled. Room checks song, album and artist results and offline playlist history. Check the rendered history.
- [ ] Pins: offline playlist pin disappears and returns in Room. Check Home presentation.
- [x] Downloads and Storage (Q6): Room and Compose tests passed. On the emulator, the Downloads list hid the 12 downloaded songs from Second while Storage counted them separately.
- [ ] Wrapped and stats (Q5): the two-folder fixture covers visible album and artist play aggregates. Wrapped is on hold per feature parity. Scrobble behavior is unchanged at its call site.
- [ ] Widgets: check Recently Added, Recently Played, Favorite Songs, Queue Builder, Radio Stations and Now Playing after toggle on the launcher. Code audit found they use visible library queries or playback state.
- [ ] Launcher shortcuts: Resume and Smart Shuffle delegate to the existing queue and mix paths. Check launch from the launcher with B disabled.
- [ ] Media session and notification: LIB-07 covers current-song continuation and upcoming queue visibility in playback tests. Check system controls and the notification.

## Checkpoints

- Read the starter, D21, the preceding slice handoff, and issue #88. Git had no staged, unstaged or untracked changes.
- Audit found that the offline Home count includes completed downloads from hidden folders, and offline playlist pins can resolve when their only completed download is hidden. Added regression assertions and started the baseline run. Storage still needs the Q6 count. The owner's Pixel check is pending.
- Baseline confirmed the Home count expected 1 but was 2. After the count fix, the offline pin assertion and the missing Storage row failed as expected. Added the visibility join to the pin and the separate Storage count. A wider SQL audit found the same playlist eligibility gap in offline Library, search and search history. Added assertions for those paths.
- Added architecture and Android-only parity documentation. Offline Library, search, history and pins now require a visible completed playlist download. Downloaded playlist paging observes folder visibility and counts only qualifying songs. The focused baseline failed in offline playlist search before applying the shared predicate.
- Debug assembly, ktlint format/check, Android lint and all 2,182 unit tests passed with the Gradle wrapper and Android Studio JBR. Nix is unavailable on this host. An intervening full run exposed a stale test-channel event in the new repeated-toggle assertion; the next full run passed after consuming the event immediately after the first re-enable.
- Pixel 9 emulator, local Navidrome 0.65.0, two folders with 20 songs and three albums. With Second hidden, the Albums list showed one Retroconnaissance, Artists showed Ugress only, Songs showed four Ugress tracks, and the remaining folder switch was locked. Storage showed 12 hidden downloads and the Downloads screen was empty. After re-enable, Downloads showed the same 12 songs (60.93 MB). Restored the emulator's original active server. The audit fixture entry remains inactive. The emulator used the debug APK before the final shared playlist predicate changes, which the final unit run covered. The full Nix server suite was not run.
- Built the minified nightly with `:app:assembleNightly`. The APK is at `app/build/outputs/apk/nightly/app-nightly.apk`. The owner is needed for the physical Pixel test against their Navidrome, including the Christmas library.
- Installed the nightly over the existing app via USB on the owner's Pixel 9. ADB confirmed success and the installed package path. The owner synced, then confirmed the Libraries row appeared. Both reported toggles persisted but crashed the app. The Pixel crash buffer records Media3 rejecting access from Dispatchers.Default. Added a playback regression that enforces the Media3 thread requirement.
- PlaybackController now launches library reconciliation on its own playback scope, which is Main.immediate in the app. The focused regression failed with the background dispatcher restored, reporting wrong-thread access to the player in reconciliation. A full run exposed that the test fake also enforced thread affinity for unrelated calls from the Robolectric test thread. Limited the check to reconciliation. The corrected nightly built and installed successfully on the Pixel 9. The final full run passed debug and nightly assembly, 2,182 unit tests, ktlint format/check, Android lint and git diff --check. The owner confirmed on the Pixel 9 that the app stays open and music keeps playing after toggling a library on the corrected nightly. The specific Christmas-library result and the upcoming queue were not reported.

## Git and next step

The owner authorized a local checkpoint commit of the verified implementation on `feature/library-selection`. LIB-09 remains In progress. `git diff --check` passed. Issue #88 remains open.

Confirm the Christmas-library and upcoming queue results on the Pixel and finish the unchecked surface checks. Then finalize the roadmap and D21, patch the verified issue criteria, and commit the closeout. LIB-09 is the last slice in this track.
