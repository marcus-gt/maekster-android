# AA-05b: Android Auto search and "play … on maekster"

Status: **DONE in code; checks below; DHU not checked** (1 Jan 2027). Branch `feature/android-auto`, on top of AA-05.
Spec: [ANDROID_AUTO_SPEC.md](../ANDROID_AUTO_SPEC.md) §9 (AA-05 "voice search if time allows").

## What changed

- **Search results** (`onSearch` / `onGetSearchResult` in `AutoLibraryCallback`, `AutoPlayRouter.search`): the
  phone's local FTS5 queries (`searchArtists`, `searchAlbums`, `searchSongs`, `searchPlaylists`, the name sort mode;
  offline the downloaded matches), up to 10 per kind, grouped Artists, Albums, Songs, Playlists. Artist, album and
  playlist results are the normal nodes; a song is `song/<src>/<id>/album/<album>/<ordinal>` and plays its album from
  that song, exactly as the album page's track row. No server call. The car's search button (shown since AA-01 because
  Media3 advertises search) now works.
- **Play from search** (`onSetMediaItems` with a search query, `AutoPlayRouter.playFromSearch`): picks a car id and
  runs it through `play`, so the queue is what the matching tile would leave.
  - Assistant focus: artist → artist Shuffle; album → album Play (in order); playlist → playlist Play; song → album
    from that song. Focus terms come from `EXTRA_MEDIA_ARTIST/ALBUM/TITLE` and `android.intent.extra.playlist`, else
    the query.
  - No focus: an exact artist, album or playlist name, then the first song, album, artist, playlist.
  - Empty query ("play maekster"): resume the saved queue; with none, Smart shuffle. A saved queue is never replaced.
  - No match: `auto_search_nothing`, sent to the car through `driverError` (AA-05); the queue stays.
- `app/lint.xml`: `MissingIntentFilterForMediaSearch` stays ignored, with the reason updated: the car's voice search
  uses the session; the phone-side `MEDIA_PLAY_FROM_SEARCH` activity intent is not handled by maekster.
- String: `auto_search_nothing` (English only ships).

## Tests

`AutoLibraryTest` (12 total): `searchFindsLocalMatchesAndASongPlaysItsAlbumFromThere`,
`playFromSearchStartsTheBestMatchAsItsTileWould` (exact album beats a partial one, artist focus shuffles the artist,
no match keeps the queue), `anEmptySearchWithNothingSavedStartsSmartShuffle`. They fail without the change (no
`search` / `playFromSearch`).

## Verification

- 1 Jan 2027: targeted `AutoLibraryTest` 12/12, `AutoHomeTest` 6/6, `CastPlaybackServiceTest` 9/9. `ktlintFormat`, then
  `assembleDebug testDebugUnitTest ktlintCheck lintDebug -Pkotlin.incremental=false`: BUILD SUCCESSFUL, 2421 tests,
  0 failures, 0 errors, 0 skipped. Committed on the owner's standing instruction; not pushed.
- **Not verified:** the car's search screen and Assistant voice requests on the DHU (the DHU has no microphone path
  by default; typed search in the car UI may need parking mode).

## Known gaps

- Results are not cached between `onSearch` and `onGetSearchResult`; both run the four bounded queries.
- An empty query while a queue is already loaded paused fails the resume check (`sessionResume` needs an empty
  player), so the car shows "Could not start playback"; the queue is kept. Untested on the DHU.

## Next

DHU: search button, a typed search, and "play <album> on maekster" if voice works there. Then the owner's review of
AA-04 to AA-05b on the DHU and in the car.
