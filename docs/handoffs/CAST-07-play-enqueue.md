# CAST-07 — Play and enqueue while casting

**Complete.** [Issue #98](https://github.com/marcus-gt/maekster-android/issues/98). Started on clean `feature/casting` at `cdd238cf`.

- [x] Intercepted at the controller's `start()`, `startShuffled()` and `enqueue()`, so every play button, mix and radio works without per-screen changes.
- [x] One whole album: `opensubsonic://album/<id>` with `option: replace`; starting mid-album resolves `start_item` with `music/item_by_uri` first (MA's URI, never the Navidrome one). Tracks before it are dropped (approved with the plan, 11 Dec 2026).
- [x] Anything else: the queue is resolved through `QueueRepository` (shuffle and up-next order included) into `opensubsonic://track/<id>` URIs, sent as `replace` with at most 500, then `add` in chunks. `option` is always explicit.
- [x] Play next and Add to queue send `next` and `add`.
- [x] Picking a speaker while the phone plays sends the phone's queue from the current track, seeks to the position, then stops the phone.
- [x] A speaker on another input is taken over without asking (owner decision).
- [x] MA unreachable: an error with "Play on this phone"; the phone never starts playing on its own.
- [x] Exact-argument tests against the fake for each case.

PlaybackController routes start, shuffle and enqueue through CastSession when a speaker is selected. Whole albums use the provider album URI and mid-album starts resolve the MA item URI first. CastQueuePlayback uses a transient QueueRepository snapshot for other requests and sends up to 500 track URIs per command. A handoff uses the phone's existing combined queue from its cursor, then seeks and pauses the phone. Failed cast requests offer a dismissible, explicit phone fallback.

The new mid-album test failed before implementation. The full unit suite, formatting, debug assembly, ktlint and Android lint passed with the Android Studio JBR and Gradle wrapper. Exact fake arguments covered album and track playback, mid-album lookup, shuffled queues, batching, enqueue options, external-input takeover, handoff including Up Next, and fallback without automatic local playback. No emulator, physical speaker, or live MA server check was performed for this slice.

Next: CAST-08, switch back to this phone ([#99](https://github.com/marcus-gt/maekster-android/issues/99)).
