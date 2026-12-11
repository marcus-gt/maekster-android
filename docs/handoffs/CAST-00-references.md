# CAST-00: Music Assistant reference files, licences and redaction

**Status: COMPLETE (11 Dec 2026), not committed.** Issue [#91](https://github.com/marcus-gt/maekster-android/issues/91),
parent [#3](https://github.com/marcus-gt/maekster-android/issues/3). Branch `feature/casting`. Docs only, no app code.

## Acceptance criteria

- [x] `README.md` in `docs/references/music-assistant/`: provenance, what each file is, "reference only, not part of
  the build", and the stale `cast/` and `reference/` paths.
- [x] `LICENSE-Apache-2.0.txt` next to the MA-generated JSON files, and an attribution paragraph in the README. MA's
  `NOTICE` is not carried (reason in the README).
- [x] The owner chose **GPL-3.0** (like the repository) for `CAST_API.md` and `ma-cast.py` (11 Dec 2026); recorded in
  the README.
- [x] Private details redacted with readable placeholders; the owner approved the redacted diff as is (11 Dec 2026).
- [x] `git grep --untracked` for the redacted values finds nothing in the tree (re-run after the build). "marcus"
  appears only in the public `marcus-gt` repository URL.

## What was done

- Originals backed up **outside the repository**, byte-identical (shasum checked), in
  `../maekster-cast-private-originals/` (`CAST_API.md`, `ma-cast.py`). Never copy that folder into the repository.
- Redacted `CAST_API.md` and `ma-cast.py` only. Placeholders: host `nas.example.ts.net`, server id `0123abcd…`,
  speakers `AA0000000001` (Living room, the leader), `AA0000000002` (Kitchen), `AA0000000003` (Bathroom), provider
  instance `opensubsonic--AbCd1234`, Navidrome ids `exampleTrackId00000001` / `exampleAlbumId00000002`, the owner's
  Navidrome user as "the owner's Navidrome user" / `<owner>`, env path `/path/to/docker/.env`. Later slices and tests
  should use these same made-up ids.
- The two MA-generated JSON files contain no private values and are unmodified.
- Kept, with the owner's OK: speaker models, artist and album names, library names and counts, the turntable input
  name, the `cast/` and `reference/` paths (mapped in the README).
- Apache 2.0 text from a standard local copy (no network fetch). The plan docs contain none of the private values.

## Verification

- `./gradlew :app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` (Android
  Studio JBR): BUILD SUCCESSFUL, 11 Dec 2026. ktlintFormat changed no files. No build input changed in this slice.
- No tests added: there is no behaviour change. No emulator or device check needed.

## Git state

Uncommitted: `CLAUDE.md`, `docs/ANDROID_ROADMAP.md` (CAST-00 Complete), `CAST-starter.md`, this handoff and
`docs/references/music-assistant/` (redacted, with README and licence). Safe to commit now. Commit only with the
owner's OK; the plan docs can go in the same commit.

## Next slice

CAST-01, Music Assistant protocol client and fake ([#92](https://github.com/marcus-gt/maekster-android/issues/92)),
in a new session.
