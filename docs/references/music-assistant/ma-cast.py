#!/usr/bin/env python3
"""ma-cast -- talk to Music Assistant over its WebSocket API, the way Mækster will.

Every subcommand is one of the calls cast/CAST_API.md documents, made exactly
as the app should make it. Checked against Music Assistant 2.10.16.

    ma-cast info                         server info + who the token belongs to
    ma-cast players                      players: state, volume, grouping
    ma-cast play <player> track|album <navidrome id> [--option play|replace|next|replace_next|add]
                 [--start <navidrome track id>] [--shuffle]
    ma-cast queue <player> [--items N]   the player's active queue and its items
    ma-cast next|previous|pause|resume|play-pause <player>
    ma-cast seek <player> <seconds>
    ma-cast jump <player> <queue index or queue_item_id>
    ma-cast group <leader> <member>...   native BluOS grouping under <leader>
    ma-cast ungroup <player>...          take players out of their group
    ma-cast volume <player> <0-100>      one speaker
    ma-cast group-volume <leader> <0-100>
    ma-cast transfer <from> <to> [--no-play]   move the queue to another player
    ma-cast watch [--all] [--seconds N]  print events as they arrive
    ma-cast call <command> ['<json>']    any command, raw (args as a JSON object)

<player> is a player_id or any unique part of its name ("living", "kitchen").

Connection: ws://127.0.0.1:8095/ws on the NAS (the API binds loopback only);
anywhere else on the tailnet, --url wss://nas.example.ts.net:8095/ws.

Token: MA_API_TOKEN, from the environment or else /path/to/docker/.env. It is
never printed. Needs the `websockets` package (cast/requirements.txt);
cast/deploy.sh installs this under its own venv as ~/.local/bin/ma-cast.
"""
import argparse
import asyncio
import itertools
import json
import os
import sys

import websockets

DEFAULT_URL = "ws://127.0.0.1:8095/ws"
ENV_FILE = "/path/to/docker/.env"


def load_token():
    if os.environ.get("MA_API_TOKEN"):
        return os.environ["MA_API_TOKEN"]
    try:
        with open(ENV_FILE) as f:
            for line in f:
                if line.startswith("MA_API_TOKEN="):
                    return line.split("=", 1)[1].strip().strip("'\"")
    except OSError:
        pass
    sys.exit(f"no MA_API_TOKEN in the environment or {ENV_FILE}")


class MAError(Exception):
    def __init__(self, msg):
        self.code = msg.get("error_code")
        self.details = msg.get("details")
        super().__init__(f"error {self.code}: {self.details}")


class MA:
    """One WebSocket connection. Commands and events share it, so a reader task
    routes results to their waiting call by message_id and queues the rest."""

    def __init__(self, url, token):
        self.url, self.token = url, token
        self.ids = itertools.count(1)
        self.pending = {}   # message_id -> (future, partial chunks)
        self.events = asyncio.Queue()
        self.server_info = None

    async def __aenter__(self):
        self.ws = await websockets.connect(self.url, max_size=None)
        # The server speaks first: its ServerInfoMessage, before any auth.
        self.server_info = json.loads(await self.ws.recv())
        self.reader = asyncio.create_task(self._read())
        self.user = await self.call("auth", token=self.token)
        return self

    async def __aexit__(self, *exc):
        self.reader.cancel()
        await self.ws.close()

    async def _read(self):
        async for raw in self.ws:
            msg = json.loads(raw)
            mid = msg.get("message_id")
            if mid is None:                      # an event
                await self.events.put(msg)
                continue
            fut, chunks = self.pending.get(mid, (None, None))
            if fut is None:
                continue
            if "error_code" in msg:
                self.pending.pop(mid)
                fut.set_exception(MAError(msg))
            elif msg.get("partial"):
                # Large lists come in chunks: partial=true on all but the last.
                chunks.extend(msg.get("result") or [])
            else:
                self.pending.pop(mid)
                result = msg.get("result")
                fut.set_result(chunks + result if chunks and isinstance(result, list) else result)

    async def call(self, command, **args):
        mid = str(next(self.ids))
        fut = asyncio.get_running_loop().create_future()
        self.pending[mid] = (fut, [])
        msg = {"message_id": mid, "command": command}
        if args:
            msg["args"] = args
        await self.ws.send(json.dumps(msg))
        return await fut


def out(obj):
    print(json.dumps(obj, indent=2, ensure_ascii=False))


async def cmd_info(ma, a):
    user = ma.user["user"]   # auth answers {"authenticated": true, "user": {...}}
    out({"server": ma.server_info, "user": {k: user.get(k) for k in ("username", "role")}})


async def cmd_call(ma, a):
    args = json.loads(a.args) if a.args else {}
    out(await ma.call(a.command, **args))


async def player_id(ma, ref):
    """A player_id, or a unique, case-insensitive part of a player's name."""
    players = await ma.call("players/all")
    if any(p["player_id"] == ref for p in players):
        return ref
    hits = [p for p in players if ref.lower() in (p.get("display_name") or p["name"]).lower()]
    if len(hits) != 1:
        names = ", ".join(f'{p["player_id"]} ({p.get("display_name") or p["name"]})' for p in players)
        sys.exit(f"{ref!r} matches {len(hits)} players; have: {names}")
    return hits[0]["player_id"]


def player_summary(p):
    return {k: p.get(k) for k in (
        "player_id", "display_name", "provider", "available", "playback_state",
        "volume_level", "volume_muted", "volume_control", "group_volume",
        "group_members", "synced_to", "active_group", "can_group_with", "active_source")} | {
        "now": (p.get("current_media") or {}).get("uri"),
        "supports": p.get("supported_features")}


async def cmd_players(ma, a):
    out([player_summary(p) for p in await ma.call("players/all")])


async def queue_id(ma, ref):
    # A grouped member plays its leader's queue; that is the one to command.
    # Not player_queues/get_active_queue: for a BluOS group member it returned
    # the member's own (empty) queue in testing. synced_to names the leader.
    p = await ma.call("players/get", player_id=await player_id(ma, ref))
    return p.get("synced_to") or p["player_id"]


def queue_item_summary(it):
    pm = [m for m in ((it.get("media_item") or {}).get("provider_mappings") or [])
          if m["provider_domain"] == "opensubsonic"]
    return {"queue_item_id": it["queue_item_id"], "name": it.get("name"),
            "duration": it.get("duration"), "uri": (it.get("media_item") or {}).get("uri"),
            "navidrome_ids": [m["item_id"] for m in pm]}


async def cmd_queue(ma, a):
    qid = await queue_id(ma, a.player)
    q = await ma.call("player_queues/get", queue_id=qid)
    summary = {k: q.get(k) for k in (
        "queue_id", "display_name", "state", "current_index", "index_in_buffer",
        "elapsed_time", "elapsed_time_last_updated", "items", "shuffle_enabled",
        "repeat_mode", "active")}
    summary["current_item"] = queue_item_summary(q["current_item"]) if q.get("current_item") else None
    summary["next_item"] = queue_item_summary(q["next_item"]) if q.get("next_item") else None
    items = await ma.call("player_queues/items", queue_id=qid, limit=a.items, offset=0)
    summary["first_items"] = [queue_item_summary(i) for i in items]
    out(summary)


async def cmd_play(ma, a):
    qid = await queue_id(ma, a.player)
    # The provider *domain* works in place of the instance id, so the app
    # needs nothing but the Navidrome id: opensubsonic://track/<id>.
    args = {"queue_id": qid, "media": f"opensubsonic://{a.kind}/{a.id}", "option": a.option}
    if a.start:
        # start_item is matched against the album's tracks by MA's own uri/item_id
        # (library://track/N once synced), never by Navidrome id: a raw
        # opensubsonic:// uri matches nothing, every track is dropped, and MA
        # answers "There is nothing to play here." Resolve it first.
        track = await ma.call("music/item_by_uri", uri=f"opensubsonic://track/{a.start}")
        args["start_item"] = track["uri"]
    if a.shuffle:
        args["shuffle"] = True
    await ma.call("player_queues/play_media", **args)
    print(f"{a.option}: {args['media']} on {qid}")


def simple(command, arg_name="queue_id"):
    async def fn(ma, a):
        qid = await queue_id(ma, a.player)
        await ma.call(command, **{arg_name: qid})
        print(f"{command} {qid}")
    return fn


async def cmd_seek(ma, a):
    qid = await queue_id(ma, a.player)
    await ma.call("player_queues/seek", queue_id=qid, position=a.seconds)
    print(f"seek {qid} to {a.seconds}s")


async def cmd_jump(ma, a):
    qid = await queue_id(ma, a.player)
    index = int(a.index) if a.index.isdigit() else a.index
    await ma.call("player_queues/play_index", queue_id=qid, index=index)
    print(f"play_index {qid} {index}")


async def cmd_group(ma, a):
    leader = await player_id(ma, a.leader)
    members = [await player_id(ma, m) for m in a.members]
    await ma.call("players/cmd/set_members", target_player=leader, player_ids_to_add=members)
    print(f"set_members {leader} +{members}")


async def cmd_ungroup(ma, a):
    for ref in a.players:
        pid = await player_id(ma, ref)
        await ma.call("players/cmd/ungroup", player_id=pid)
        print(f"ungroup {pid}")


async def cmd_volume(ma, a):
    pid = await player_id(ma, a.player)
    await ma.call("players/cmd/volume_set", player_id=pid, volume_level=a.level)
    print(f"volume_set {pid} {a.level}")


async def cmd_group_volume(ma, a):
    pid = await player_id(ma, a.leader)
    await ma.call("players/cmd/group_volume", player_id=pid, volume_level=a.level)
    print(f"group_volume {pid} {a.level}")


async def cmd_transfer(ma, a):
    src, dst = await queue_id(ma, a.source), await player_id(ma, a.target)
    await ma.call("player_queues/transfer", source_queue_id=src, target_queue_id=dst,
                  auto_play=not a.no_play)
    print(f"transfer {src} -> {dst}")


# Events the app redraws from. queue_time_updated is the per-second clock.
CAST_EVENTS = {"player_updated", "player_added", "player_removed", "queue_updated",
               "queue_items_updated", "queue_time_updated", "media_item_played"}


async def cmd_watch(ma, a):
    loop = asyncio.get_running_loop()
    end = loop.time() + a.seconds if a.seconds else None
    while True:
        timeout = None if end is None else max(0.0, end - loop.time())
        try:
            ev = await asyncio.wait_for(ma.events.get(), timeout)
        except asyncio.TimeoutError:
            return
        if not a.all and ev.get("event") not in CAST_EVENTS:
            continue
        data = ev.get("data")
        if ev.get("event") == "player_updated" and isinstance(data, dict):
            data = player_summary(data)
        elif ev.get("event") == "queue_updated" and isinstance(data, dict):
            data = {k: data.get(k) for k in ("queue_id", "state", "current_index", "elapsed_time", "items")} | {
                "current": (data.get("current_item") or {}).get("name")}
        print(json.dumps({"t": round(loop.time(), 2), "event": ev.get("event"),
                          "object_id": ev.get("object_id"), "data": data}, ensure_ascii=False), flush=True)


async def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", default=os.environ.get("MA_URL", DEFAULT_URL))
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("info").set_defaults(fn=cmd_info)
    sub.add_parser("players").set_defaults(fn=cmd_players)
    c = sub.add_parser("play")
    c.add_argument("player")
    c.add_argument("kind", choices=["track", "album"])
    c.add_argument("id")
    c.add_argument("--option", default="play", choices=["play", "replace", "next", "replace_next", "add"])
    c.add_argument("--start")
    c.add_argument("--shuffle", action="store_true")
    c.set_defaults(fn=cmd_play)
    c = sub.add_parser("queue")
    c.add_argument("player")
    c.add_argument("--items", type=int, default=10)
    c.set_defaults(fn=cmd_queue)
    for name, command in (("next", "player_queues/next"), ("previous", "player_queues/previous"),
                          ("pause", "player_queues/pause"), ("resume", "player_queues/resume"),
                          ("play-pause", "player_queues/play_pause")):
        c = sub.add_parser(name)
        c.add_argument("player")
        c.set_defaults(fn=simple(command))
    c = sub.add_parser("seek")
    c.add_argument("player")
    c.add_argument("seconds", type=int)
    c.set_defaults(fn=cmd_seek)
    c = sub.add_parser("jump")
    c.add_argument("player")
    c.add_argument("index")
    c.set_defaults(fn=cmd_jump)
    c = sub.add_parser("group")
    c.add_argument("leader")
    c.add_argument("members", nargs="+")
    c.set_defaults(fn=cmd_group)
    c = sub.add_parser("ungroup")
    c.add_argument("players", nargs="+")
    c.set_defaults(fn=cmd_ungroup)
    c = sub.add_parser("volume")
    c.add_argument("player")
    c.add_argument("level", type=int)
    c.set_defaults(fn=cmd_volume)
    c = sub.add_parser("group-volume")
    c.add_argument("leader")
    c.add_argument("level", type=int)
    c.set_defaults(fn=cmd_group_volume)
    c = sub.add_parser("transfer")
    c.add_argument("source")
    c.add_argument("target")
    c.add_argument("--no-play", action="store_true")
    c.set_defaults(fn=cmd_transfer)
    c = sub.add_parser("watch")
    c.add_argument("--all", action="store_true", help="every event, not just the cast ones")
    c.add_argument("--seconds", type=float)
    c.set_defaults(fn=cmd_watch)
    c = sub.add_parser("call")
    c.add_argument("command")
    c.add_argument("args", nargs="?")
    c.set_defaults(fn=cmd_call)
    a = p.parse_args()
    try:
        async with MA(a.url, load_token()) as ma:
            await a.fn(ma, a)
    except MAError as e:
        sys.exit(str(e))


if __name__ == "__main__":
    asyncio.run(main())
