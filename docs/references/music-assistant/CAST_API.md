# Cast API — Mækster → Music Assistant → BluOS

Spec for the Android side. While casting, **Music Assistant (MA) owns the
queue**: the app sends commands and redraws from MA's state and events. This
is MA **2.10.16** exactly (pinned in `docker/docker-compose.yml`); the
WebSocket API has changed between versions, so re-check this file before any
upgrade.

Every command, parameter and enum value below was read from the running
server (`/api-docs/commands.json`, saved as `reference/ma-2.10.16-commands.json`)
or the 2.10.16 source. Each section says how it was verified:

- **live**: called against the running server, or seen in its logs and state
- **source**: read in the 2.10.16 code; not yet exercised by `ma-cast`

**Live test, 2026-12-11:** every command in §4 that `ma-cast` implements was run
against the real speakers (living room at volume 0, kitchen and bathroom at 5),
with each result checked from MA's state. The test is `cast/live-test.py`.
- The first runs failed twice, both because of the app-side rules now written into
  §3 and §4 (finding a member's queue; waiting for a join to finish).
- With those rules followed: **27/27 passed.**

`cast/ma-cast.py` makes exactly these calls; read it alongside this file.

## 1. Connecting

| | |
|---|---|
| URL | `wss://nas.example.ts.net:8095/ws` |
| Reach | **Tailnet only.** MA binds 127.0.0.1; `tailscale serve` terminates TLS with a real Let's Encrypt cert. There is no LAN URL, on purpose: the phone needs Tailscale on to cast, at home too. |
| TLS | Normal public CA; no pinning or custom trust store needed. |
| Server info without auth | `GET https://nas.example.ts.net:8095/info` (JSON, same as the first WS message) |

**Handshake (live):**

1. Open the socket. The server speaks first, unprompted, with a `ServerInfoMessage`:
   ```json
   {"server_id": "0123abcd…", "server_version": "2.10.16", "schema_version": 65,
    "min_supported_schema_version": 28, "onboard_done": true, "name": "Music Assistant (nas)",
    "status": "running", "base_url": "https://nas.example.ts.net:8095",
    "internal_url": "https://nas.example.ts.net:8095", "external_url": null,
    "has_remote_access": false}
   ```
   Check `schema_version` — if it isn't 65, the server was upgraded and this spec
   may be stale. Log it; don't refuse to work.
2. Send `auth` as the first command:
   ```json
   {"message_id": "1", "command": "auth", "args": {"token": "<token>"}}
   ```
   Reply:
   ```json
   {"message_id": "1", "result": {"authenticated": true,
     "user": {"user_id": "…", "username": "maekster", "role": "user", "enabled": true, …}}}
   ```
   Any command before `auth` gets an error (`Authentication required. Please send auth command first.`).
3. **From then on, every event is pushed on the same socket.** There is no
   subscribe command (source: `websocket_client.py`, `_subscribe_to_events` runs
   on successful auth).

### Token (decision for the app)

- Mækster should use **its own MA user with role `user`**, not the owner's
  admin login. `user` has every scope casting needs —
  `players.read/control`, `queues.read/control`, `library.read` — and no
  config writes (live: `auth/scopes`). The owner creates it in MA's web UI
  (Settings → Users) and makes a **long-lived token** for it.
- **Long-lived tokens expire after 365 days and never renew** (source:
  `TOKEN_LONG_LIVED_EXPIRATION = 365`; the UI text says otherwise — trust the
  server). On an auth error, show "Casting needs a new token" with a field to
  paste one, rather than failing silently.
- Alternatively `auth/login {username, password, device_name}` (no token
  needed to call it) returns a token. Short-lived session tokens renew on use
  for 30 days, capped at 90. A pasted long-lived token is simpler.

## 2. Message format (live)

Command:
```json
{"message_id": "42", "command": "player_queues/play_media", "args": {…}}
```
`message_id` is any string, unique per connection. `args` may be omitted.

Success:
```json
{"message_id": "42", "result": <anything, often null>}
```
Error:
```json
{"message_id": "42", "error_code": 999, "details": "Provider can not be disabled."}
```
**Large results arrive in chunks**: several messages with the same
`message_id` and `"partial": true`, each carrying part of a list, then a final
one without `partial`. Concatenate the lists. (`ma-cast.py` `MA._read`.)

Event (no `message_id`):
```json
{"event": "queue_updated", "object_id": "AA0000000003", "data": {…}}
```

## 3. IDs: players, queues and Navidrome

### Players (live)

| player_id | Name | Device |
|---|---|---|
| `AA0000000001` | Living room | NAD C658 — the living room, **always the group leader** (§7.1) |
| `AA0000000002` | Kitchen | Bluesound PULSE 2i |
| `AA0000000003` | Bathroom | Bluesound PULSE FLEX 2i |

IDs are the speakers' MAC addresses, so they're stable. Still, fetch
`players/all` on connect and take names from it; don't hard-code.

**Each player has its own queue, and `queue_id == player_id`.** When players
are grouped, the leader's queue is the one playing. To command "whatever this
speaker is playing", use **`player.synced_to ?? player.player_id`** as the
queue_id, taken from the latest `player_updated` for that speaker (live).
`player_queues/get_active_queue {player_id}` gives the same answer once the
group has settled. Immediately after a group change it returned the member's
own empty queue (live), because a member's state lags the leader's by a moment.

### Navidrome ↔ MA (live)

- **To play**, address Navidrome items directly by their Subsonic id with the
  provider *domain*:
  `opensubsonic://track/<navidromeSongId>`, `opensubsonic://album/<navidromeAlbumId>`.
  The app needs no MA ids and no provider instance id (the instance id —
  `opensubsonic--AbCd1234` — is random per install; both forms resolve, use the
  domain form).
- **Reading back**, MA's own items have `library://track/<n>` URIs. The Navidrome id is in
  `provider_mappings` (filter by `provider_domain == "opensubsonic"`):
  ```json
  "media_item": {"uri": "library://track/1441", "provider_mappings": [
     {"provider_domain": "opensubsonic", "provider_instance": "opensubsonic--AbCd1234",
      "item_id": "exampleTrackId00000001", "available": true,
      "audio_format": {"content_type": "flac", "sample_rate": 44100, "bit_depth": 16, …}}],
   "album": {"uri": "library://album/178", "provider_mappings": [
      {"provider_domain": "opensubsonic", "item_id": "exampleAlbumId00000002", …}]}}
  ```
- **One MA item can carry two Navidrome ids.** MA merges items it considers equal: four
  albums (104 tracks) exist twice in the library, as folders whose names differ only by
  case, one FLAC and one MP3. A fifth such pair (*Push the Button*) stays two albums
  in MA, with some of its tracks merged. For "which Navidrome song is this", prefer
  `queue_item.streamdetails.item_id` — the copy MA is actually streaming — and fall back to
  the first `opensubsonic` mapping when `streamdetails` is null (not yet buffered).
- Queue items for something played from a non-library context can carry a provider URI
  (`opensubsonic--AbCd1234://track/<id>`) instead of `library://…`. Always go through
  `provider_mappings`/`streamdetails`, never parse `uri`.
- **Cover art**: `media_item.metadata.images[].path` and `queue_item.image.path` hold
  Navidrome's own coverArt id (`al-exampleAlbumId00000002_6ad23e4f`, `mf-…`). Pass it to
  Subsonic `getCoverArt` with the app's existing Navidrome session — same cache, same
  images as local playback. Ignore `http://127.0.0.1:4533/share/img/…` paths (unreachable
  from the phone). `player.current_media.image_url` is an MA image-proxy URL on the tailnet
  host; usable as a fallback, but not needed.
- **Library coverage (live):** every Navidrome album and track in all three libraries
  (Music, Discovery, Xmas — 1,788 albums, 18,995 tracks) resolves in MA. MA's own counts are
  4 albums / 105 tracks lower only because of the merges above. MA re-syncs Navidrome
  every 12 hours, but an `opensubsonic://` URI it hasn't synced yet is fetched from
  Navidrome on the spot (source: `media/base.py` `get` falls back to the provider), so a
  just-imported album plays at once; its items carry a provider URI rather than
  `library://` until the next sync (§7.6).

## 4. Commands

`<q>` = queue_id (= the player_id of the leader), `<p>` = player_id. All return
`null` unless noted. Scope in brackets.

### Players [players.read]

| Command | Args | Returns |
|---|---|---|
| `players/all` | — | `Player[]` |
| `players/get` | `player_id` | `Player` |

`Player` fields the app needs (live, `Bathroom` while leading a group of three):
```json
{"player_id": "AA0000000003", "display_name": "Bathroom", "provider": "bluesound",
 "available": true, "playback_state": "playing",
 "volume_level": 8, "volume_muted": false, "volume_control": "native", "mute_control": "native",
 "group_volume": 10, "group_members": ["AA0000000003", "AA0000000002", "AA0000000001"],
 "synced_to": null, "can_group_with": ["AA0000000002", "AA0000000001"],
 "active_source": "AA0000000003",
 "supported_features": ["play_media", "select_source", "seek", "pause", "next_previous",
                        "volume_set", "volume_mute", "set_members"],
 "current_media": {"uri": "library://track/1439", "title": "Midnight Mood", "artist": "Bill Evans",
   "album": "Alone", "duration": 322, "queue_item_id": "7904e8b1…", "image_url": "https://…/imageproxy/…"}}
```
- `playback_state`: `idle` · `paused` · `playing` · `unknown`.
- **Volume is supported iff `volume_control != "none"`** (it is `"native"` on all three).
  Same for mute with `mute_control`.
- Grouping: a leader has itself plus members in `group_members`; a member has
  `group_members: []` and `synced_to: <leader id>`; a standalone player has neither.
- `active_source` = the player's own id means MA's queue is in control. Anything
  else (`"xdynamic-Source6"`, `current_media.title: "Platespiller"`) means the
  speaker is on another input — the turntable, TV, BluOS app. Show that as "not casting";
  don't render MA's queue as if it were playing.
  - Switching a speaker to an input while MA is playing shows up in `player_updated` within
  10 s. On a TV input a speaker reads `playback_state: "playing"`,
  `active_source: "xdynamic-Source1"`, `current_media.title: "TV"`: "playing" is the TV.
  Its queue goes `active: false`, `state: "idle"` and keeps the old items.
  - `player_queues/pause` on a speaker that is on an input never touches the input. It may
  answer `null` or an error. Show neither: treat the speaker as not casting and redraw from
  `player_updated`. Don't send it at all when leaving such a speaker ("This phone", stop
  casting): the error would cancel the switch.

### Playing [queues.control] (live; `ma-cast play`)

`player_queues/play_media`
```json
{"queue_id": "AA0000000001", "media": "opensubsonic://album/exampleAlbumId00000002",
 "option": "replace", "start_item": "opensubsonic://track/exampleTrackId00000001", "shuffle": false}
```
- `media`: one URI or an array of URIs (a list of tracks plays as one batch, in order).
- `option` (enum `QueueOption`, server doc strings):

  | option | Meaning | Mækster action |
  |---|---|---|
  | `play` | Insert at the current position and start playing; rest of the queue stays after it | "Play now" (keep queue) |
  | `replace` | Clear the queue, play from index 0 | "Play album" / "Play from here" |
  | `next` | Insert after the current/buffered item | "Play next" |
  | `replace_next` | Replace everything after the current/buffered item | — |
  | `add` | Append (at the end unless shuffle is on) | "Add to queue" |

  If `option` is omitted, MA uses the queue's default: `replace` for albums, `play` for
  single tracks. **Always send it explicitly.**
- `start_item`: start an album/playlist at this track (album playback "from track 5").
  **It must be MA's URI for the track, not the Navidrome one** (live):
  1. Call `music/item_by_uri {"uri": "opensubsonic://track/<navidromeId>"}` and pass the
     returned `uri` (`library://track/3275`).
  2. MA matches `start_item` against the album's tracks by its own `uri`/`item_id`, so a
     raw `opensubsonic://` URI matches nothing. MA then drops every track and answers
     `error 2: There is nothing to play here.` (`media_resolver.py`).
  3. The resolve call also works for an album that isn't synced yet: it then returns the
     provider URI, which is what that album's tracks carry.
- **A `start_item` drops the tracks before it** (live): starting *Built on Glass* at
  track 5 of 12 gives a queue of 8, starting at index 0. "Previous" from there can't
  reach track 4. If the app wants the whole album in the queue, play it with
  `replace` and no `start_item`, then `player_queues/play_index` the chosen track. That
  is two calls, and the first track starts briefly.
- `shuffle`: only applies to `play`/`replace`.
- Playing on a member of a group: send it to the **leader's** queue
  (`get_active_queue`).
- Playing switches the NAD off whatever input it was on (turntable, TV) — confirm in the
  UI when `active_source` shows another input.

### Transport [queues.control] (live: next, previous, seek, pause, resume, play_pause, play_index, stop)

| Command | Args | Notes |
|---|---|---|
| `player_queues/play_pause` | `queue_id` | toggle |
| `player_queues/pause` | `queue_id` | |
| `player_queues/resume` | `queue_id`, `fade_in?` | |
| `player_queues/stop` | `queue_id` | |
| `player_queues/next` | `queue_id` | |
| `player_queues/previous` | `queue_id` | |
| `player_queues/seek` | `queue_id`, `position` (int, **seconds**) | within the current item; produces `queue_time_updated` |
| `player_queues/play_index` | `queue_id`, `index` (int **or** `queue_item_id`), `seek_position?` (s) | jump in the queue; prefer `queue_item_id` (indices shift) |
| `player_queues/shuffle` | `queue_id`, `shuffle_enabled` | |
| `player_queues/repeat` | `queue_id`, `repeat_mode` (`off`/`one`/`all`) | |
| `player_queues/delete_item` | `queue_id`, `item_id_or_index` | |
| `player_queues/move_item` | `queue_id`, `queue_item_id`, `pos_shift` | |
| `player_queues/clear` | `queue_id` | |

### Reading the queue [queues.read] (live)

`player_queues/get {queue_id}` → `PlayerQueue`:
```json
{"queue_id": "AA0000000003", "display_name": "Bathroom", "active": true, "state": "playing",
 "items": 12, "current_index": 2, "index_in_buffer": 2,
 "elapsed_time": 228.17, "elapsed_time_last_updated": 1796993576.41,
 "shuffle_enabled": false, "repeat_mode": "off", "flow_mode": true,
 "current_item": <QueueItem>, "next_item": <QueueItem>, …}
```
`player_queues/items {queue_id, limit, offset}` → `QueueItem[]`:
```json
{"queue_item_id": "ceab28a74eb94928b926f8014ea7c582", "name": "Bill Evans - Here's That Rainy Day",
 "duration": 323, "index": 0, "available": true,
 "image": {"type": "thumb", "path": "al-exampleAlbumId00000002_6ad23e4f", "provider": "opensubsonic--AbCd1234"},
 "streamdetails": {"provider": "opensubsonic--AbCd1234", "item_id": "exampleTrackId00000001", …} | null,
 "media_item": {"uri": "library://track/1441", "provider_mappings": […], "album": {…}, "artists": […],
                "duration": 323, "track_number": 2, "disc_number": 1}}
```
Page it (`limit` 100–500). A 12-track queue is one call; a 300-track one isn't.

### Grouping [players.control] (live)

| Command | Args |
|---|---|
| `players/cmd/set_members` | `target_player` (leader), `player_ids_to_add?`, `player_ids_to_remove?` |
| `players/cmd/group_many` | `target_player`, `child_player_ids` |
| `players/cmd/ungroup` | `player_id` (takes it out of whatever group it's in) |
| `players/cmd/ungroup_many` | `player_ids` |

- **Native BluOS grouping (live):** MA's Bluesound provider sends BluOS `AddSlave`
  / `RemoveSlave` itself. No MA "universal group" player is involved, so sync
  is BluOS's own. The owner tested grouping, regrouping and leader removal in MA's
  web UI across all three rooms and reported that it all works.
- **Joining restarts the leader's stream (live, logs):** every membership change logs
  `Player … disconnected from the flow stream … ClientConnectionResetError` followed by
  `Start Queue Flow stream`. The owner heard no problem; expect at most a brief
  rebuffer in the leader's room.
- **A joining speaker keeps its own volume** — MA sends no volume on join (source).
- **Removing the leader keeps the queue (live):** `players/cmd/ungroup` on the
  leader of a bathroom+kitchen group left the kitchen playing the same track
  with all 19 queue items, ungrouped. The bathroom's queue was emptied. MA logs
  `Transferring leadership of … to … (N remaining member(s))`.
  The takeover took 0.9–3.2 s, with a short silence in the remaining room while
  its stream restarts.
- `players/cmd/ungroup` on a member removes just that member; the leader keeps
  playing (live).
- **A join isn't done when the leader says so (live).** MA lists the new member in the
  leader's `group_members` at once, before BluOS has done the join. The member's own
  `synced_to` turns to the leader only once BluOS confirms it.
  - Removing the leader 0.24 s after a join left the kitchen following the old leader
    with an idle queue, and it stayed that way (23 s and counting) until the kitchen was
    ungrouped. MA logged `Resume queue requested but queue Kitchen is empty`.
  - **Treat a group change as done only when every member's `player_updated` shows
    the expected `synced_to`, and send no further group command before that.**
    Disable the grouping controls while one is in flight.
- After `set_members`, the NAD's own `/SyncStatus` showed the kitchen and bathroom
  as its followers and no master of its own (live): real BluOS grouping.

### Volume [players.control] (live)

| Command | Args | |
|---|---|---|
| `players/cmd/volume_set` | `player_id`, `volume_level` 0–100 | one speaker |
| `players/cmd/volume_mute` | `player_id`, `muted` | |
| `players/cmd/group_volume` | `player_id` (leader), `volume_level` 0–100 | whole group |
| `players/cmd/group_volume_up` / `_down` | `player_id` | step |

**Group volume is not a simple ratio (source, `set_group_volume`):**
- `group_volume` = the **loudest** member's volume.
- MA snapshots each member's level the first time you set group volume.
  - **Down:** every member is scaled toward 0 by the same fraction, so their balance
    is kept.
  - **Up:** every member moves toward 100 by the same fraction of its remaining
    headroom, so quiet speakers catch up and all reach 100 together.
- The snapshot resets when a single speaker's volume or the membership changes.
- Live, with members at 0 / 5 / 5:
  - `group_volume` read 5 (the loudest member).
  - Setting it to 2 gave 0 / 2 / 2.
  - Setting it back to 5 gave 0 / 5 / 5.
  - `volume_set` on a single member inside the group changed only that member.
- **UI:** one group slider bound to `group_volume`, plus per-speaker sliders bound to
  `volume_level`. After any change, re-read from `player_updated` rather than computing
  locally.

### Moving the queue [queues.control] (live)

`player_queues/transfer {source_queue_id, target_queue_id, auto_play?}`: moves
the whole queue and position to another player and plays it there
(`auto_play` defaults to playing). This is "cast to a different speaker".

Live, living room → bathroom:
- The bathroom picked up the same track at the same position (5.0 s; it had been at 4.4 s when the call went out), with all 19 items.
- The living room's queue was emptied (idle, 0 items).
- **The source keeps its group.** The kitchen stayed grouped under the now-silent
  living room. Ungroup the source's members, or move them too, as part of a
  "move to another speaker" action.

### Handing back to the phone ("cast → this phone")

1. `player_queues/get {queue_id}` → `current_index`, `state`, `elapsed_time` and
   `elapsed_time_last_updated`. Compute the position as in §5.
2. `player_queues/items` (paged) → map each item to a Navidrome song id (§3).
3. `player_queues/pause` (or `stop`) on the MA queue, then start local playback at
   that index and position.

Pausing first, then reading the position, gives the most accurate hand-off.

## 5. Events (live)

Volume of events: during the 3-minute live test (about 25 commands) the socket
carried 109 `queue_updated`, 74 `player_updated`, 11 `queue_items_updated`,
10 `queue_time_updated`, 8 `media_item_played` and 7 `playlog_updated`.
Every `queue_updated` and `player_updated` carries the full object, so
debounce redraws.

Events the app needs (all others can be ignored):

| event | object_id | data | When |
|---|---|---|---|
| `player_updated` | player_id | full `Player` | volume, state, grouping, now-playing change |
| `player_added` / `player_removed` | player_id | `Player` / null | speaker on/offline |
| `queue_updated` | queue_id | full `PlayerQueue` | track change, play/pause, shuffle/repeat, items count |
| `queue_items_updated` | queue_id | `PlayerQueue` | items added/removed/moved — re-fetch `player_queues/items` |
| `queue_time_updated` | queue_id | float seconds | **only on a jump > 2 s** (seek, correction) — see below |
| `media_item_played` | media uri | progress report | every 30 s while playing (`seconds_played`, `fully_played`) |

**There is no per-second clock.** Measured: 60 s of steady playback produced
two `media_item_played` events and nothing else. MA sends `queue_time_updated`
only when elapsed time jumps by more than 2 s (`playback_tracker.py`). The app
interpolates:

```
position = queue.elapsed_time
         + (state == "playing" ? (serverNow - queue.elapsed_time_last_updated) : 0)
```
`elapsed_time_last_updated` is the **NAS's** Unix time. Don't use the phone's
clock directly. Record the offset `phoneNow - elapsed_time_last_updated` when a
fresh queue arrives (it was 0.5–1 s old in tests) and advance from there.
Reset on every `queue_updated` / `queue_time_updated`.

## 6. Play counts and scrobbling (live)

- MA's **Subsonic Scrobbler** reports plays to Navidrome as the owner's Navidrome user. Navidrome
  forwards them to ListenBrainz (`discover` depends on that). Verified: two Bill
  Evans tracks played via MA appear once each in Navidrome (`Scrobbled … user=<owner>`),
  and Navidrome's outgoing ListenBrainz queue is empty.
- **Mækster must not scrobble while casting** (no `scrobble`, no now-playing
  submissions), or every play counts twice.
- MA counts a track as played only after **≥ 90%** of it has played (or the last
  10 s of the current item). Tracks skipped earlier don't count, while most Subsonic
  clients count at 50%. Known difference; nothing to fix in the app.
- Plays go to the owner's Navidrome user whoever casts: the scrobbler uses MA's Navidrome login,
  not the app's user.

## 7. Gotchas, and what the app should do

1. **The NAD must always be the group leader.** The owner's iOS Shortcut and
   AtomS3 button go through `bluos-group`, which assumes the living room leads. If MA
   makes another speaker leader (this happened in testing: bathroom leading, NAD
   following), `bluos-group` refuses with `409 primary_not_master` until the group is
   rebuilt. **App rule:** whenever `AA0000000001` is in a group, it is the
   `target_player`. To add the living room to a playing group led by another
   speaker, `player_queues/transfer` the queue to the living room first, then group
   the others under it.
2. **Playing anything on the NAD switches its input** away from the turntable or
   TV. If `active_source` isn't the player's own id, ask before taking over.
3. **Loudness normalisation is off for tracks** (owner's decision, 2026-12-11; MA's
   default levels everything to -14 LUFS). Live: `streamdetails.volume_normalization_mode`
   is `"disabled"`. Nothing for the app to do.
4. **No per-second events** (§5). Interpolate.
5. **`partial` results** (§2). Concatenate.
6. **New albums play at once, but look different until synced.** Until MA's
   12-hourly Navidrome sync, their queue items carry `opensubsonic--…://track/<id>`
   URIs instead of `library://`. Harmless if the app reads ids from
   `provider_mappings`/`streamdetails` as §3 says.
7. **Token expiry** after a year (§1).
8. **One connection, reconnect on drop.** Tailscale on Android drops connections
   on network changes. On reconnect, re-`auth`, then re-read `players/all` and
   the active queue. Events missed while disconnected are not replayed.
9. **Duplicates**: one MA item, two Navidrome ids (§3). Use `streamdetails.item_id`.
10. **`start_item` needs MA's URI**, and drops the tracks before it (§4, Playing).
11. **A member's state lags its leader's** right after a group change (§3). Drive
    the UI from events; don't read a member's queue in the same tick as the
    group command.
12. **One group change at a time** (§4, Grouping): wait for the members'
    `synced_to` before the next one, or a leader removal can leave a speaker stuck
    following a silent leader. Recovery: `players/cmd/ungroup` that speaker.

## 8. Reference

- `reference/ma-2.10.16-commands.json`: every command (310), with parameters,
  types, required scope and return type, exactly as the server reports them.
- `reference/ma-2.10.16-schemas.json`: the object schemas (`Player`,
  `PlayerQueue`, `QueueItem`, `Track`, …).
- `ma-cast.py`: a working client for every call above.
