# Library selection: starter handoff

**Status: NOT STARTED.** Planned on 2 Dec 2026, and the owner decided Q1 to Q6. No code has changed. Next: LIB-01 ([#75](https://github.com/marcus-gt/maekster-android/issues/75)).
To start or resume a session, give the agent the [prompt below](#prompt-for-a-new-agent-session).
Parent issue: [#74](https://github.com/marcus-gt/maekster-android/issues/74). The progress tracker is the
[roadmap table](../ANDROID_ROADMAP.md#post-m4--library-selection-server-libraries-on-and-off).

## The request

The owner's Navidrome has two libraries, and a third (Christmas) is coming. Settings should turn each library on
or off, and the separation must be as tight as possible. With library B off, B's albums don't appear even for
artists who also have albums in A. Artists who exist only in B don't appear anywhere. iOS has no equivalent,
so this is Android-only and outside parity. Single-library servers must behave exactly as today.

## Design (proposed; LIB-01 confirms it and records it as D21)

1. **Libraries.** `getMusicFolders` is synced into Room `music_folders (sourceId, id, name, position, enabled)`, per
   server, with a cascade on server delete. Sync never overwrites `enabled`. The last enabled folder can't be disabled.
   It's Room, not DataStore, because the SQL visibility layer has to join it.
2. **Tagging.** When a server has more than one folder, sync pages `getAlbumList2` and `search3` per folder with
   `musicFolderId`. The total request count stays about the same, because every album and song belongs to one library. Each album and song row
   stores its `libraryId`, and null means untagged (always visible). Without empty-query `search3`, songs inherit their
   album's library. Artists are not fetched per folder: `recomputeAggregates` derives `artist_libraries` from the album and song credits.
   Prune still uses the union of ids seen, so a moved album is retagged, not deleted.
3. **Hide, don't delete.** Everything stays mirrored. Deleting would be wrong: `song_downloads` has
   `ON DELETE CASCADE` to `songs` (`data/db/Migrations.kt`, around line 254), so pruning a library would wipe its
   downloads, and re-enabling it would need a full re-sync. Toggling is a local, offline, instant transaction.
4. **Visibility layer, filtered by default.** There are about 234 `FROM`/`JOIN` reads of `songs`/`albums`/`artists` in 18 files
   (`LibraryDao` 97, `QueueDao` 28, `DownloadDao` 20, `MixDao` 19, ...). Editing each one invites leaks. Preferred:
   rename the base tables (for example to `library_songs`) and add `@DatabaseView`s named `songs`/`albums`/`artists` that
   drop rows of disabled folders. Existing reads become filtered unchanged, and new queries are filtered by default.
   Room's compile-time query check fails on writes to a view, so the compiler lists every write site to repoint at the
   base table. Fallback if Room 3 rejects shadowing: explicit `visible_*` views, plus a guard test that fails on
   raw base-table reads in DAO SQL.
5. **Aggregates.** Artist album counts, artist art and album play data are precomputed columns. They must be computed
   over visible rows and recomputed in the toggle transaction.
6. **Outside the mirror.** Playback and queue (LIB-07), playlists with hidden entries (LIB-07: edits must use the real
   server index, because `SubsonicPlaylistWriter` sends `songIndexToRemove`), and server-backed results (LIB-08) are
   intersected with the visible mirror.

## Server facts (verify in LIB-01)

- Navidrome has multi-library since 0.58.0. `getMusicFolders` returns the libraries the user can access, and every endpoint
  respects library permissions ([docs](https://www.navidrome.org/docs/usage/multi-library)).
- `musicFolderId` on `search3` (including repeated values) is documented only by third parties. On `getAlbumList2` and
  `getArtists` it is in the Subsonic spec, but Navidrome's per-library behaviour is unconfirmed.
- Navidrome ids are strings, and gonic's folder ids are integers. Treat ids as opaque strings.

## Key files

`data/source/subsonic/SubsonicSource.kt` (`albums()` pages `getAlbumList2`/`newest`; `songs()` uses `search3` or
`albumSongs`), `data/sync/SyncService.kt` (order, `HashedIds` prune, `recomputeAggregates`, raw-SQL `upsertChanged`
writes by table name), `data/db/LibraryDao.kt` (aggregates, deletes), `data/db/Migrations.kt`,
`data/model/Models.kt` (`Song` entity `tableName = "songs"`), `data/source/subsonic/SubsonicPlaylistWriter.kt`,
`data/db/SourcesDao.kt` (`creditsStale`).

## Owner decisions

**Decided 2 Dec 2026 (owner accepted every recommendation; recorded in #74 and D21):**

- Q1: hide, never remove. Disabled libraries stay mirrored and downloaded.
- Q2: a newly found library starts enabled.
- Q3: on disable, the current song finishes, and the library's songs leave the upcoming queue (LIB-07).
- Q4: playlists show and play only visible entries, with a "n songs hidden" note. Edits use real server positions (LIB-07).
- Q5: in-app stats (Home shelves, Wrapped) skip plays from hidden libraries. Scrobbling is unaffected (LIB-05 and LIB-09).
- Q6: Storage still counts hidden downloads, on a separate line (LIB-09).

The only open question is technical: the mechanism, confirmed by LIB-01.

## Workflow

- **Branch:** `feature/library-selection`, cut on 2 Dec 2026 from `origin/main` at `fa105bb3` (the PR #73 merge).
  It has no upstream on purpose, so never push it. The owner pushes it and opens the PR. Don't build this track on any
  other branch. Only one agent edits a working directory at a time.
- **Slices:** one per session, in table order, and only when the gate in its issue is met. Create
  `docs/handoffs/LIB-<nn>-<topic>.md` (the name is in the issue) at the first checkpoint, and set the roadmap status to In
  progress in the same edit. Keep the issue's acceptance criteria in the handoff as a checklist.
- **Commits:** one per finished slice (code, tests, handoff, roadmap row), after the checks pass and only with owner
  authorization. Message style: `maekster: <user-visible change>`. Never push; the owner opens the PR.
- **GitHub:** always `--repo marcus-gt/maekster-android`. Tick criteria only when verified. Edit bodies with
  `gh api -X PATCH repos/marcus-gt/maekster-android/issues/<n> -F body=@<file>`: on 2 Dec 2026, `gh issue edit` hung
  and a timed-out `gh` batch ran later and created duplicates (#79 to #82 and #84, closed). Check before retrying.
- **Recovery:** trust the files over the handoff. Compare `git diff` with the handoff checklist and run the checks.
  Never discard, stash or reset uncommitted work.

## Prompt for a new agent session

The owner pastes this into Claude Code or Codex, started in the repository root, after an agent times out or a
slice is done. It is the same prompt in both cases, because the agent works out from Git and the handoffs which one applies.

```text
Continue the maekster Android "library selection" track: turning server libraries on and off.
Parent issue #74 on marcus-gt/maekster-android, branch feature/library-selection.

1. Read AGENTS.md, CLAUDE.md, docs/handoffs/LIB-library-selection-starter.md, the "Library selection"
   section of docs/ANDROID_ROADMAP.md (its table is the tracker) and decision D21.
2. Inspect git status (staged, unstaged and untracked), git diff, git log --oneline -5 and git worktree list.
   If you are not on feature/library-selection: switch only if the tree is clean; otherwise stop and report.
3. If a slice is In progress, or the tree has uncommitted changes, a previous agent was interrupted. Read
   that slice's handoff, compare it with the diff, run the build and tests to see what actually works, update
   the handoff, then finish that slice. Never discard, reset, stash or rewrite existing changes. If they look
   wrong or ambiguous, stop and ask me.
4. Otherwise take the first Not started slice in the table whose gate is met. Read its issue with
   `gh issue view <n> --repo marcus-gt/maekster-android`.
5. At the first checkpoint, create docs/handoffs/LIB-<nn>-<topic>.md (the name is in the issue) with the
   acceptance criteria as a checklist, and set the roadmap status to In progress. Update the handoff after
   every meaningful step, so a new agent can resume from the repository alone if you are cut off.
6. Implement only that slice. Every behaviour change gets a test that fails without it. Run the verification
   in the starter handoff and record what was and was not verified.
7. When the slice is done: mark the handoff and the roadmap row Complete, tick only verified criteria on the
   issue (gh api PATCH, see the starter handoff), and stop. Don't start the next slice.
   Commit: ask me first. Never push.

End with: what you did, what was verified and what wasn't, any open question, and the next slice.
```

To let the agent commit without asking, replace "Commit: ask me first." with "Commit the finished slice in one
commit after all checks pass."

## Verification (every slice)

`./gradlew :app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` with
`JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"` (or the devshell `gradle`). New tests must
fail without the change. Room tests that write through `@RawQuery` need `createFileTestDatabase()`. Integration
tests with two Navidrome libraries run through `nix develop .#integration`. Device checks need the owner's phone
(GrapheneOS, no Play Services) and a nightly build.
