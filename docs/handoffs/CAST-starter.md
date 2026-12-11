# Casting through Music Assistant: starter handoff

**Status: PLAN APPROVED (11 Dec 2026). CAST-00 complete (reference files redacted and licensed, see
[its handoff](CAST-00-references.md)). CAST-01 complete (MA client and fake, [its handoff](CAST-01-client.md)).**
Next: CAST-02 ([#93](https://github.com/marcus-gt/maekster-android/issues/93)). Parent issue: [#3](https://github.com/marcus-gt/maekster-android/issues/3)
(former M4.7, D16), with one sub-issue per slice. Progress tracker: the
[roadmap table](../ANDROID_ROADMAP.md#post-m4--casting-to-speakers-through-music-assistant).
To start or resume a session, give the agent the [prompt below](#prompt-for-a-new-agent-session).

## The request

Cast to the owner's BluOS speakers through their self-hosted Music Assistant (MA) 2.10.16, which already plays from
the same Navidrome. The server side is finished and live-tested; this track is the app side only. **Never change
anything on the server.** If the spec looks wrong or incomplete, stop and tell the owner.

- Spec: `docs/references/music-assistant/CAST_API.md` is the source of truth. Trust it over memory or other MA versions'
  docs. Each section says "live" (verified) or "source" (read in MA's code only).
- `ma-2.10.16-commands.json` / `-schemas.json`: the server's own command list and object schemas.
- `ma-cast.py`: reference client, live-tested 27/27. The NAS repo it came from is private; don't fetch it.

While casting, **MA owns the queue**. The app sends commands and redraws from MA's state and events. "Switch back to
this phone" reads MA's queue and position, pauses MA and resumes locally there. Casting is **off by default**, behind
a "Cast to speakers" switch in Settings > Integrations > Music Assistant.

## Architecture (D22)

**Agreed: a playback target inside `PlaybackController`, an app-scoped `CastSession`, and an MA-backed
`SimpleBasePlayer` swapped into the existing `MediaSession` for system surfaces only.**

```
UI, widgets, shortcuts ──> PlaybackController ──(target = phone)──> PlayerHandle ─> MediaController ─> ExoPlayer
                                  │                                                     (session player: ExoPlayer)
                                  └──(target = speaker)──> CastSession ──> MusicAssistantApi (OkHttp WebSocket)
Notification, lock screen,                                     ▲
headset, volume keys ──> MediaSession ──> MusicAssistantPlayer ┘   (session player while casting)
```

- `PlaybackController` stays the only UI entry. It owns `target: StateFlow<PlaybackTarget>` (`Phone` or
  `Speaker(playerId)`). Its public methods route by target. Its `state`/`positionMs` emit the local state or the
  cast-derived state, so the mini player, Now Playing, queue view and widgets need no second source. Keep the cast
  logic in a composed `CastPlayback` class so the 2,400-line controller barely grows. Speaker management (volume,
  grouping) is reached through the controller (`playback.speakers`) but lives in its own class.
- While casting, the controller ignores the local player's callbacks and never touches the window. All play actions
  already funnel through `start()`/`startShuffled()`/`enqueue()`: those are the three interception points.
- `CastSession` (Koin singleton): the one connection, players, the target's queue, the interpolated clock, command
  routing (`queue_id = synced_to ?? player_id`), the group coordinator. Both the controller and the session player
  read it, so the app and the system surfaces cannot disagree.
- `MusicAssistantPlayer : SimpleBasePlayer` in `PlaybackService`, set with `MediaSession.setPlayer` while casting and
  swapped back to the `KnownDurationPlayer(ExoPlayer)` on hand-back. It exposes the current item (plus a few
  neighbours), play/pause, next/previous, seek, and `DeviceInfo(PLAYBACK_TYPE_REMOTE, 0, 100)` with volume commands,
  so the volume keys drive the speaker or group. `PlaybackHistoryRecorder` stays attached to the ExoPlayer only.
- **Trap:** `Scrobbler` reads `PlaybackController.state`. The scrobbling gate must land in CAST-05, the same slice
  that starts feeding cast state into it, or every cast play is scrobbled twice.

Alternatives considered:

| Option | Verdict |
|---|---|
| **A. Target in the controller + session player swap (recommended)** | Keeps the reference queue and window untouched, rich MA commands (Play next on a group, volume per speaker) stay typed Kotlin calls, and the notification, lock screen, Bluetooth buttons and volume keys keep working |
| B. MA player only, driven through `MediaController` like ExoPlayer | `PlayerHandle` is window-based (`setWindow`, `addFirst`, `removeLast`); MA owns the queue, so that contract can't be met. Grouping, per-speaker volume and enqueue options would need custom session commands with Bundles for an in-process call |
| C. App-only cast UI, ExoPlayer stays in the session | Smallest, but the notification shows the stale local track, lock screen and headset buttons control the phone, volume keys change phone volume |
| D. Second `MediaSession` for casting | Two notifications, media buttons go to whichever was active last, widgets ambiguous |
| E. Expose speakers as system routes (`MediaRoute2ProviderService`) | Framework API, no dependency, would put the speakers in the system output switcher. Large and poorly documented for non-Cast routes; consider only after CAST-15 |

## Rules from the spec (each needs a test)

- Server speaks first (`ServerInfoMessage`); log `schema_version` if not 65, don't refuse. Then `auth` first; events
  follow on the same socket with no subscribe.
- `partial: true` results concatenate until the final message. Errors are `error_code` + `details`.
- Play by Navidrome id: `opensubsonic://album/<id>`, `opensubsonic://track/<id>`. `start_item` must be MA's URI from
  `music/item_by_uri`, and drops the tracks before it. Always send `option` explicitly.
- Queue to command: `player.synced_to ?? player_id`, from the latest `player_updated`, never read in the same tick as
  a group command.
- One group change at a time, done only when every member's `synced_to` confirms. The owner's preferred leader (a
  setting, the living-room amplifier) is always `target_player`; to add it to a group led by another speaker,
  `transfer` to it first, then regroup.
- `active_source != player_id` means another input (turntable, TV): show it in the status line and don't render MA's
  queue as playing. Playing to it takes over without asking (owner, Q2; this overrides the spec's "ask first").
- Position: no per-second events. Interpolate from `elapsed_time` and `elapsed_time_last_updated` (NAS clock) with an
  estimated clock offset; reset on `queue_updated`/`queue_time_updated`.
- Navidrome id of an item: `streamdetails.item_id`, else the first `opensubsonic` provider mapping. Never parse `uri`.
  Cover art from `image.path` through the app's `getCoverArt`; ignore `127.0.0.1` paths.
- Reconnect on drop and on network change; events are not replayed, so re-auth, re-read `players/all` and the queue.
- **No scrobbling while casting**: no Subsonic scrobble or now-playing, no ListenBrainz, no local play-count bump.
- Token expiry (365 days, no renewal): an `auth` error becomes a "Casting needs a new token" state, not a retry loop.

## Slices

The acceptance criteria live in each sub-issue (linked from the roadmap table); copy them into the slice handoff as a
checklist. In short: CAST-00 reference files, 01 client and fake, 02 settings switch/URL/token, 03 connection, 04 queue
mapping and clock, 05 "Play on" sheet and target (with the scrobbling gate), 06 transport, 07 play and enqueue,
08 switch back to the phone, 09 volume, 10 media session player, 11 swipe-away setting, 12 move to another speaker,
13 grouping, 14 cast plays in local history, 15 error states, docs and live check.

## UI

- **Entry:** with casting on, Now Playing's output button (UX-30) opens a "Play on" sheet. With casting off it opens
  the system output switcher exactly as today. The mini player shows a speaker glyph and the speaker name in the
  accent colour while casting.
- **Speaker sheet** (modal bottom sheet, artwork-tinted dark): "This phone" first, showing the phone's current output
  (phone speaker, a Bluetooth speaker or headset, wired) with a button that opens the system output switcher, so
  Bluetooth and wired devices work as before (API 34+, as UX-30). Then each speaker with a status line (Playing ·
  title, Paused, Idle, "<input> in use", Unavailable). Selecting a speaker makes it the target. Under the target:
  "Play together" checkboxes for the other speakers, a group slider and per-speaker sliders, a spinner on a speaker
  while its group change is in flight. Errors in the sheet: "Can't reach Music Assistant. Is Tailscale on?",
  "Casting needs a new token" (to Settings).
- **Now Playing while casting:** same layout; the header says "Playing on <speaker> (+n)" and a volume slider for the
  target is added. The queue is MA's, tap to jump; up-next editing and Clear upcoming are hidden.
- **Notification while casting:** the same media notification, driven by the session player: MA's track, artwork
  and interpolated progress; play/pause, previous, next and favourite; volume keys move the speaker or group volume.
  How the system labels a remote-volume session (output chip) is unverified; check on the phone in CAST-10.

## Owner decisions (11 Dec 2026)

- **Q1 cast plays in local history: the phone's rule.** `play_events` is the app's own history (Wrapped, Home
  shelves), never sent anywhere. A cast play is recorded after 30 s listened, from `media_item_played.seconds_played`.
  Plays while the app is disconnected are missed (events are not replayed).
- **Q2 another input: take over without asking.** The status line still shows the input.
- **Q3 MA account: the app's own MA user with role `user`** and a long-lived token. The owner creates both once
  CAST-02 has a field to paste the token into.
- **Q4 swipe-away: a setting, "Stop music when the app is swiped away", on by default** (CAST-11, changes D8). On:
  the phone pauses and the service stops (today's D8); while casting, the speakers are paused too. Off: music keeps
  playing on the phone (paused playback still stops the service) or on the speakers.
- **Casting is off by default**, behind a settings switch.
- **Plan approved, including the default** that starting an album at track n uses `start_item` (no audible blip of
  track 1, but Previous can't reach earlier tracks) rather than `replace` + `play_index`.

## Licensing and privacy (CAST-00)

- The JSON files are generated by MA 2.10.16 from its Apache-2.0 code (doc strings and schemas). Apache-2.0 may be
  included in this GPL-3.0 repo; keep attribution and ship the licence text with them. MA's `NOTICE` at tag `2.10.16`
  lists only bundled third-party models, which don't pertain to these files, so it needn't be carried.
- `CAST_API.md` and `ma-cast.py` are the owner's own work, not MA code: the owner chooses their licence. They are
  reference only, never built or run by the app.
- **The repository is public.** These files contain the tailnet hostname, speaker ids (MAC addresses), room names,
  the Navidrome username and NAS paths. Redact them before any commit or keep them out of Git. The app never
  hard-codes them: the URL and preferred leader are settings, and tests use made-up ids. Never put them in issues,
  commit messages or handoffs either.

## Live testing

Prefer the fake. Agents never contact the owner's MA without asking first. In any live test: living room at volume 0,
kitchen and bathroom at 5 or lower, set before playing anything, and never send a higher volume.

## Workflow

- **Branch:** `feature/casting`, created 11 Dec 2026 from `origin/main` at `8e18fa42`, with no upstream on purpose:
  never push it; the owner pushes and opens the PR. Don't build this track on any other branch. One agent per working
  directory.
- **Plan docs committed** on the branch with CAST-00 (11 Dec 2026), including the redacted
  `docs/references/music-assistant/`. Never commit the unredacted originals, which live outside the repository.
- **Slices:** one per session, in table order, only when the gate in its issue is met. At the first checkpoint create
  `docs/handoffs/CAST-<nn>-<topic>.md` (the name is in the issue) with the acceptance criteria as a checklist, and set
  the roadmap status to In progress in the same edit. Update the handoff after every meaningful step.
- **Commits:** one per finished slice (code, tests, handoff, roadmap row), after the checks pass and only with the
  owner's OK. Message style: `maekster: <user-visible change>`.
- **GitHub:** always `--repo marcus-gt/maekster-android`. Tick criteria only when verified. Edit bodies with
  `gh api -X PATCH repos/marcus-gt/maekster-android/issues/<n> -F body=@<file>`. **A `gh` command that "times out"
  in the IDE shell can still run later:** on 11 Dec 2026 two timed-out batches created duplicates (#100 to #112 and
  #114, closed). Run one `gh` write per command and check GitHub before any retry.
- **No new dependencies:** OkHttp 5.5.0 has `newWebSocket` and `mockwebserver`; JSON is org.json. No Play Services.
- **Recovery:** trust the files over the handoff. Compare `git diff` with the handoff checklist and run the checks.
  Never discard, stash, reset or overwrite uncommitted work.

## Prompt for a new agent session

The owner pastes this into Claude Code or Codex, started in the repository root, after a session times out or a
slice is done. It is the same prompt in both cases: the agent works out from Git and the handoffs which applies.

```text
Continue the maekster Android casting track: casting to BluOS speakers through Music Assistant.
Parent issue #3 on marcus-gt/maekster-android, branch feature/casting.

1. Read AGENTS.md, CLAUDE.md, docs/handoffs/CAST-starter.md, the "Casting to speakers through Music
   Assistant" section of docs/ANDROID_ROADMAP.md (its table is the tracker) and
   docs/references/music-assistant/CAST_API.md (the spec; trust it over anything you remember about MA).
2. Inspect git status (staged, unstaged and untracked), git diff, git log --oneline -5 and git worktree list.
   If you are not on feature/casting: switch only if the tree is clean; otherwise stop and report.
3. If a slice is In progress, or the tree has uncommitted changes beyond the plan docs, a previous agent was
   interrupted. Read that slice's handoff, compare it with the diff, run the build and tests to see what
   actually works, update the handoff, then finish that slice. Never discard, reset, stash or rewrite existing
   changes. If they look wrong or ambiguous, stop and ask me.
4. Otherwise take the first Not started slice in the table whose gate is met. Read its issue with
   `gh issue view <n> --repo marcus-gt/maekster-android`.
5. At the first checkpoint, create docs/handoffs/CAST-<nn>-<topic>.md (the name is in the issue) with the
   acceptance criteria as a checklist, and set the roadmap status to In progress. Update the handoff after
   every meaningful step, so a new agent can resume from the repository alone if you are cut off.
6. Implement only that slice. Every behaviour change gets a test that fails without it. No new dependencies.
   Never contact my Music Assistant server without asking me first. Never write the private details listed
   in the starter handoff into code, tests, issues or commits. Run the verification in the starter handoff and
   record what was and was not verified.
7. When the slice is done: mark the handoff and the roadmap row Complete, tick only verified criteria on the
   issue (gh api PATCH, one gh write per command, check before any retry), and stop. Don't start the next
   slice. Commit: ask me first. Never push.

End with: what you did, what was verified and what wasn't, any open question, and the next slice.
```

To let the agent commit without asking, replace "Commit: ask me first." with "Commit the finished slice in one
commit after all checks pass."

## Verification (every slice)

`./gradlew :app:ktlintFormat :app:assembleDebug :app:testDebugUnitTest :app:ktlintCheck :app:lintDebug` with
`JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"` (or the devshell `gradle`), and
`-Pkotlin.incremental=false --rerun` on test compilation before any push. Known flakes (paged UI tests,
`PlaybackControllerTest`, `PendingServerActionSinkTest`): rerun in isolation first. Device checks need the owner's
phone (GrapheneOS, Tailscale on) and a nightly build.

## Next action

Start CAST-02 ([#93](https://github.com/marcus-gt/maekster-android/issues/93)) in a new session with the prompt
above. CAST-00 and CAST-01 are complete and committed on `feature/casting` (not pushed).
