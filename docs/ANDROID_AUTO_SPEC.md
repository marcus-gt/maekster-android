# Android Auto for maekster: v1 spec (simplified)

Status: proposal, 20 Dec 2026. Roadmap item M4.5, GitHub issue #23.
Audience: Claude Code / Codex in this repo. Read `CLAUDE.md`, `AGENTS.md` and `docs/architecture.md` first, and follow the slice
and handoff workflow there. One slice per change set. No commits or pushes without explicit authorization.

## 1. Goal and principles

A simple, driver-safe way to start and steer music from the car. Artwork-first, one tap to music.

- **Go with the grain.** Use the standard Android Auto media browser (`MediaLibraryService`). The car draws the UI; we only
  supply a tree of items. No custom car UI.
- **Reuse, don't rebuild.** Every shelf uses the query the phone or widgets already use, and every play action calls an existing
  player (`PlaybackController`, `QueueBuilderPlayer`, `SmartShufflePlayer`, `InstantMixPlayer`, `MoodRadioPlayer`). No new
  ranking, mix or queue logic.
- **Browsing is offline-first.** Building any node reads Room only. Only explicit play actions may call the server (D9).
- **Few levels.** Every piece of music is reachable within 3 taps from a tab.

## 2. Scope

**In v1**
- Three tabs: **Home**, **Queue builder** and **Library** (AA-03b, owner decision 22 Dec 2026 after a real drive).
- Home groups, in the owner's order: 1 Pinned, 2 Recently added, 3 Recently played, 4 Radio.
- Queue builder works like the widget: pick one or more genres, decades and moods, then Play builds one queue.
- Library: Playlists, Albums, Artists, plus "Current album" and "Current artist" rows while something plays.
- Now Playing: heart (exists) and a new Instant Mix button for the playing track.
- Album, artist and generated tile artwork everywhere.
- Voice search, as the last slice, if the earlier slices land cleanly.

**Not in v1 (later, if real use asks for it)**
- Like and Instant Mix buttons on every track row (custom browse actions). Google documents these for Android Automotive OS and
  does not say which Android Auto versions render them. AA-01 runs a quick check on the DHU and records the result.
- Tappable album or artist text on Now Playing. Android Auto draws that screen and does not support it.
- A Radio tab, Discover tab, Favorites, Genres, Downloaded and Songs nodes.
- Android Automotive OS, Car App Library (templated) UI, Song Path, Wrapped, lyrics, playlist editing.

## 3. Platform constraints

1. Root children are the tabs, must be browsable, and the car limits them (normally 4). Short labels, monochrome icons.
2. No horizontal carousel. A shelf is a **group title plus a grid of artwork tiles**. Items with the same
   `DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE` form a group and must be contiguous. Styles are set per parent
   (browsable vs playable children): list, grid, category-list, category-grid.
3. Artwork must be a `content://` or `android.resource://` URI. No `http(s)`. Hence the provider in section 6.
4. No pagination. Keep nodes small: shelves of 6 to 12 tiles, lists capped at 100, A-Z buckets for big lists.
5. Driver safety: no text input and no toggle controls. Everything is a tap. Queue builder picks are pages: a chip
   opens the same page with that chip toggled (picks carried in the id), so Back undoes a pick and browsing saves nothing.
6. Non-Play installs (F-Droid, GitHub, Obtainium) only appear after the user enables Android Auto developer settings >
   Unknown sources. Document it in the README.
7. CLAUDE.md's GMS rule holds: the integration is a manifest entry plus a Media3 service. No Play Services dependency.

## 4. Browse tree

`mediaId` grammar. Every id carries the `sourceId`; a stale id from before a server switch is rejected, as the widgets do.

```
root, home, library
album/<src>/<id>   artist/<src>/<id>   playlist/<src>/<id>
song/<src>/<songId>/<ctxKind>/<ctxId>/<ordinal>
act/<verb>/...     (playable actions)
```

```
Home                                      [grid]
├─ "Pinned"           up to 12 tiles (album / playlist / artist), pin order
├─ "Recently added"   6 album tiles + [More >] (up to 100)
├─ "Recently played"  6 album tiles + [More >]
└─ "Radio"            [Smart shuffle] [Artist radio >] [Mood radio >]

Queue builder                             [category grid]
├─ [Play · Jazz · 90s] once something is picked, else [Last build] when there is one
├─ "Genres"   the widget's top 5 main genres (never Other)
├─ "Decades"  the widget's decade groups that the library has
└─ "Moods"    six moods, hidden offline or without AudioMuse
   ids: qb/<src>/<genres>/<decades>/<moods> (comma lists), Play is act/qb/...

Library                                   [list for text rows, grid for albums/artists/playlists]
├─ [Current album]  [Current artist]      only while something plays
├─ Playlists        most recently changed first, as on Home
├─ Albums           A-Z buckets when over 60, else the grid
└─ Artists          A-Z buckets when over 60, else the grid
```

| Node | Tap does |
|---|---|
| Album / playlist tile | Opens `Play`, `Shuffle`, then tracks. A track plays the album or playlist from that track (`playAlbum(src, id, ordinal)` / `playPlaylist`), as on the phone (UX-29). |
| Artist tile | Opens `Shuffle`, `Artist radio`, then the artist's albums. |
| Last build | Rebuilds from the remembered `QueueBuilderPicks`. Hidden when there are none. |
| Genre / decade / mood chip | Opens the Queue builder page with that chip toggled; picked chips show a check. Main genres only, no sub-genres (owner decision, 20 Dec). |
| Play (Queue builder) | `QueueBuilderPlayer.play(picks still in the library, remembered length)`, as the widget's Play; becomes Last build. |
| Smart shuffle | `SmartShufflePlayer.play()` |
| Artist radio | `MixDao.stationArtists` as playable artist tiles -> `InstantMixPlayer.playArtistRadio` |
| Mood radio | Mood tiles -> `MoodRadioPlayer.play` |
| Current album / artist | The normal album or artist node for the playing track. This replaces "tap the title on Now Playing". |

Rules:
- Reuse the exact queries of Home and the widgets (`AlbumShelf` in `widget/AlbumShelfWidget.kt`, `LibraryRepository`
  recently-played / recently-added, `PinDao.resolvedPins` / `downloadedPins`, `MixDao.stationArtists`, the widget's Queue Builder
  sets). The car must show what the phone shows.
- Moods and Mood radio are hidden offline or without AudioMuse, the same rule as the widgets. Offline mode shows downloaded
  content only, through the same downloaded variants the phone uses.
- Hide empty groups. No server configured or a server that needs sign-in: one non-playable item, "Open maekster on your phone".
- A-Z buckets reuse `LetterBuckets.kt` and honour `SortNameMode`.
- Call `notifyChildrenChanged` when pins change, a sync ends, the server changes, or the playing track changes (Library's
  current rows). Debounce recently played by 5 s or more so the grid doesn't reorder under the driver's finger.
- The car layout is fixed and does not follow the phone's configurable `HomeLayout`.

## 5. Now Playing

Android Auto draws it. We only add custom playback actions through `setMediaButtonPreferences`, which the service already uses
for the heart:
- Heart (`STAR_COMMAND`): exists. Verify it shows and toggles on the DHU.
- Instant Mix (`MIX_COMMAND`, new): starts an Instant Mix seeded on the playing song through `InstantMixPlayer`, with the same
  seed as the phone's song menu (`MixSeed`, `MixMenuViewModel`). Online it may call the server; offline it uses the cached or
  local fallback.
- Keep the total of custom actions small (Google's guidance caps it at 6).

## 6. Artwork

- Read-only exported `ContentProvider`, authority `${applicationId}.autoart`. URIs carry identity only:
  `content://<authority>/cover/<sourceId>/<coverArtId>` and `/artist/<sourceId>/<artistId>`. **No server URL, token or credential
  in any URI.**
- `openFile` resolves the `CoverArtRef` through `SourceRepository`, loads it with the shared Coil `ImageLoader` (custom headers
  and the disk cache keyed by `CoverArtRef.cacheKey` already exist), writes a small JPEG (about 320 px) to the cache dir and
  returns a read-only descriptor. Off the main thread, bounded, never throws; unknown ids get a placeholder.
- Artist tiles use the existing `resolveArtistArt` chain (server image, opt-in external image, cover collage).
- Action tiles (Last build, Smart shuffle, Artist radio, Mood radio, each genre, decade and mood): vector drawables served as
  `android.resource://` URIs, shown with the category-grid style. No bitmap generation.
- Note the provider in `PRIVACY.md`.

## 7. Playback routing: the one hard part

Android Auto starts playback by sending **browse ids**, not stream URIs. If the session loads those into ExoPlayer directly, it
bypasses the SQL queue (`queue_entries`, `playback_cursor`, shuffle seed, up-next block), ReplayGain context and scrobbling
context. Every Auto-started play must go through the existing players and `PlaybackController`.

- Convert `PlaybackService` to `MediaLibraryService` + `MediaLibrarySession`. Keep the STAR command, media button preferences,
  session activity, bitmap loader and `onTaskRemoved` behaviour. The app's own `MediaController` connection must not change.
- One entry point, `AutoPlayRouter.play(mediaId)`, maps ids to the existing calls in section 4.
- **Cold start:** Android Auto can start the service with no activity running. Nothing has called
  `PlaybackController.connect()` then, so the service must make sure the controller connects and restores the queue.
  `onPlaybackResumption` returns the restored queue (paused restore exists in `restore()`).
- **AA-01 starts with a spike** that reads the Media3 1.11.1 source and records a decision in the handoff. Candidates:
  - **A (preferred):** split `PlaybackController.start()` into `plan()` (write the queue, seed and cursor, return the window and
    start index) and `apply()` (`setWindow`). The phone keeps calling both. `onSetMediaItems` for a browse id calls `plan()` and
    returns that window, so the session applies exactly what the controller built.
  - **B:** `onSetMediaItems` hands the id to the router and returns a result the session applies as a no-op. Only if the spike
    shows Media3 allows that without clearing the player or erroring in the car.
  - Tell the two kinds of item apart: the app's own items carry stream URIs, Auto's carry only a `mediaId`.
- Acceptance: an album, a mid-album track, a Queue builder tile, smart shuffle and resume each leave the queue tables exactly as
  the same action on the phone would, with gapless transitions intact and no double load.
- Failures (empty mix, wrong server, no network for a mood radio) reach the driver as a short localized message, reusing
  `mix_empty`, `mix_failed` and the `mood_radio_*` strings. Mood builds can take a few seconds: show buffering, not silence.

## 8. Manifest

- `PlaybackService` intent filter: keep `androidx.media3.session.MediaSessionService`; add
  `androidx.media3.session.MediaLibraryService` and `android.media.browse.MediaBrowserService`.
- `<meta-data android:name="com.google.android.gms.car.application" android:resource="@xml/automotive_app_desc"/>` with
  `res/xml/automotive_app_desc.xml` = `<automotiveApp><uses name="media"/></automotiveApp>`.
- Provider from section 6. New strings in every shipped language ("maekster" lowercase in UI text).
- Add `androidx.media` only if the constants aren't already available; verify version and licence first.

## 9. Slices

One handoff per slice, `docs/handoffs/AA-NN-topic.md`. Checks per CLAUDE.md: `gradle :app:assembleDebug`,
`:app:testDebugUnitTest`, `:app:ktlintCheck :app:lintDebug`, `:app:ktlintFormat`. A test earns its place only if it fails without
the change.

| Slice | Scope | Done when |
|---|---|---|
| AA-01 | Spike (section 7), service conversion, cold start, manifest, a stub tree with one real album. 15-minute DHU check of one custom browse action on a stub track, result recorded for later. | DHU lists maekster; the stub album plays through `PlaybackController`; resume after force-stop works; phone behaviour unchanged (existing tests green) |
| AA-02 | Artwork provider and action icons | Tests: no credential in any URI, placeholder for unknown ids, offline from disk cache. Covers show on the DHU |
| AA-03 | Home: the five groups and their play routing | Each tap gives the same queue state as on the phone (tests with `FakePlayer`); groups hide correctly offline, without AudioMuse, without a server |
| AA-03b | Queue builder tab: multi-pick chips as pages, Play builds every pick (owner feedback after a drive) | Play gives the same queue as the widget's Play with the same picks; picks never saved while browsing; DHU check of the pick flow |
| AA-04 | Library: playlists, albums and artists with A-Z buckets, current album and artist rows | No node over 100 items, no full-table load (check with `queryTiming` on a large mirror) |
| AA-05 | Now Playing Instant Mix button, error states, README (unknown sources), `PRIVACY.md`, release-readiness notes. Voice search (`onGetSearchResult` / `playFromSearch` through the local FTS5 search) if time allows | Mix starts from the playing song, online and offline; messages localized; docs updated |

## 10. Verification

- Desktop Head Unit against an emulator or the owner's Pixel 9. Record real-car results separately; never mark something
  verified that was only seen on the DHU.
- Scenarios: force-stop the app then start Android Auto; clear app data then start; airplane mode; offline mode on; server
  switch; sync running while browsing; a large library.
- On the DHU, check tiles per row (tune the shelf size), group titles, artwork, the heart and the mix button.

## 11. Open questions for the owner

1. Swiping the app away on the phone stops playback (D8). Keep that while a car is connected? Default: keep, and document it.
2. Library data only refreshes when the phone app is in the foreground (`AutoSync`). Accept stale "Recently added" in the car, or
   allow a silent sync when Android Auto connects? Default: accept.
3. v1 for GitHub and F-Droid builds first, Play listing (#26, Google's Auto review) later?
