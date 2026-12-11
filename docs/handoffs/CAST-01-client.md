# CAST-01: Music Assistant protocol client and fake

**Status: COMPLETE (11 Dec 2026).** Issue [#92](https://github.com/marcus-gt/maekster-android/issues/92),
parent [#3](https://github.com/marcus-gt/maekster-android/issues/3). Branch `feature/casting`. No UI, no playback wiring,
no Koin binding yet (CAST-03 owns the connection), no new dependencies (OkHttp `newWebSocket`, org.json).

## Acceptance criteria

- [x] `data/musicassistant/MusicAssistantApi`: `connect(url, token)`, typed suspend commands for every call in
  `CAST_API.md` §4, `events: Flow`, connection state.
- [x] `OkHttpMusicAssistantApi`: reads the server's first message (`ServerInfoMessage`) before sending `auth`; logs a
  `schema_version` other than 65 without refusing; routes replies by `message_id` while events interleave;
  concatenates `partial: true` chunks; maps `error_code`/`details` to a typed error; ping interval and per-command
  timeout.
- [x] An error reply to `auth` becomes `AuthFailed` (record the real error code at the first live check); a closed
  socket becomes `Disconnected`. *The real MA error code is still unrecorded: no live check was made (CAST-15).*
- [x] org.json models tolerant of unknown and missing fields: server info, `Player`, `PlayerQueue`, `QueueItem`.
- [x] Tests on a MockWebServer WebSocket for each point above; each fails without the behaviour.
- [x] `FakeMusicAssistantApi`: an in-memory MA with players, queues and events, including a member's `synced_to`
  lagging its leader after a group change.
- [x] Logs never contain the token (`Log.setSecrets` or equivalent; test).

## What was built

- `app/src/main/kotlin/com/subtracks/data/musicassistant/`
  - `MusicAssistantApi.kt`: the interface (31 typed commands; seconds for positions, 0–100 volumes), `MaConnectionState`
    (`Disconnected(cause)`, `Connecting`, `Connected(server, user)`, `AuthFailed(code, details)`),
    `MusicAssistantException` (`InvalidAddress`, `AuthFailed`, `Disconnected`, `Timeout`, `Command`, `Protocol`),
    `MaQueueOption`, `MaRepeatMode`, `MaPlaybackState`, `EXPECTED_SCHEMA_VERSION = 65`.
  - `MusicAssistantModels.kt`: `MaServerInfo`, `MaUser`, `MaPlayer` (`queueId = syncedTo ?: playerId`,
    `supportsVolume`, `onOtherSource`), `MaPlayerQueue`, `MaQueueItem`, `MaMediaItem`, `MaProviderMapping`, `MaImage`,
    `MaStreamDetails`, `MaEvent` (player updated/added/removed, queue updated, queue items updated, queue time updated,
    media item played; other events dropped), parsed by `MaJson` (JSON null and missing are the same; an object
    without its id is skipped).
  - `OkHttpMusicAssistantApi.kt`: one `Session` per socket; ping every 30 s; 15 s per command (and for the
    handshake); events on a `SharedFlow` (buffer 256, drop oldest, as every event carries the whole object). Accepts
    `ws`/`wss`/`http`/`https` URLs. A volume outside 0–100 is rejected before sending.
- Logging: `Log.setSecrets(group, secrets)` adds secret groups, so the MA token (group `musicassistant`) doesn't
  replace the Subsonic server's secrets (`Log.setSecrets(secrets)` is unchanged for the server). `redactLogs` also
  removes a JSON `"token": "…"` value. Only command names are logged, never arguments.
- Tests (`app/src/test/kotlin/com/subtracks/data/musicassistant/`): `OkHttpMusicAssistantApiTest` (16, with
  `ScriptedMaServer` on a MockWebServer WebSocket), `MusicAssistantModelsTest` (8), `FakeMusicAssistantApi` +
  `FakeMusicAssistantApiTest` (7), and `LogRedactionTest` (6, two new).

## Decisions

- The fake's `synced_to` changes (joins and leaves) wait for `settleGroupChanges()` (or `settleGroupsImmediately`);
  the leader's `group_members` change at once, and `activeQueue(member)` returns the member's own queue until then,
  as live. Group volume uses MA's snapshot rule; the fake's group volume step is 5 (MA's real step is unverified).
- The fake's error codes (auth 20, nothing to play 2, not found 999) are its own, except 2, which the spec records.
- `playItem` is `play_index` with a `queue_item_id`; `deleteItem` takes only an item id (indices shift).

## Verification (11 Dec 2026, Gradle wrapper with Android Studio JBR; Nix unavailable)

- `ktlintFormat`, `assembleDebug`, the full `testDebugUnitTest` suite, `ktlintCheck` and `lintDebug` pass. The
  final full-suite run (also by a Codex recovery session, `--rerun -Pkotlin.incremental=false`): 2,285 tests in 311
  classes, 0 failures; cast 31 and log 21 of them. `git diff --check` clean.
- Mutation checks (each reverted; no `MUTATION` left in `app/src`): breaking the schema log, partial merge, token
  secret, ping interval, secret groups, JSON token pattern, waiting for the server info, error mapping, routing by
  `message_id`, the command timeout and failing pending commands on close each made its test fail.
- Not verified: anything against a real MA (no live check, by the rules); the real `auth` error code; behaviour on a
  device. No emulator check: there is no UI.

## Git state

Committed with the owner's OK in two commits on `feature/casting` (plan docs and CAST-00, then CAST-01); not pushed.

## Next slice

CAST-02, settings toggle, server URL and token ([#93](https://github.com/marcus-gt/maekster-android/issues/93)), in a
new session.
