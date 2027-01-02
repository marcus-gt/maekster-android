# AA-04: Android Auto Library tab

Status: **DONE in code; checks below; DHU not checked** (1 Jan 2027). Branch `feature/android-auto`, on top of `ded41cb3`.
Spec: [ANDROID_AUTO_SPEC.md](../ANDROID_AUTO_SPEC.md) §4 and §9.

## What the car shows

```
Library                       [list]
├─ "Now playing": Current album, Current artist      only while something plays and the library has them
└─ "Library":     Playlists [grid], Albums, Artists  empty rows hidden
```

- **Current album / artist**: title "Current album" / "Current artist", the name as subtitle, the normal
  `album/<src>/<id>` and `artist/<src>/<id>` nodes (Play, Shuffle, tracks; Shuffle, Artist radio, albums). From
  `PlaybackController.state.item` (`albumId`, `artistId`), only for the active server.
- **Playlists**: online the phone Home's order (`recentlyChangedPlaylists`, newest change first); offline the
  downloaded ones by name, as the phone's offline Home. Up to 100.
- **Albums / Artists**: the Library's name order and `SortNameMode`. Up to 60: the tiles as one grid. Above: one row
  per letter from the Library's letter index (`letterBucketsQuery`), a letter over 100 split into "S (1 of 3)" parts.
  If the parts would exceed 100 rows (about 10,000 entries), the list shows one row per letter and each letter opens its
  parts. Offline, the downloaded lists.
- Ids: `library/playlists|albums|artists`, parts `library/<albums|artists>/<src>/<first>/<last>` (inclusive list
  positions). Another server's id, a negative or reversed range or another kind gives nothing.

## Key changes

- `LibraryPaging.kt`: `albumsPageQuery`, `artistsPageQuery`, `playlistsPageQuery` take an optional `window`
  (`LIMIT/OFFSET`); new `libraryCountQuery`. The phone's calls are unchanged (null window).
- `LibraryDao`: one-shot `albumsWindow`, `artistsWindow`, `playlistsWindow`, `letterBucketsOnce`, `countOnce`.
  No schema change.
- `AutoPlayRouter`: Library nodes, `letterParts`/`letterRows` (pure), `libraryChanges()`; the AA-01 one-album stub is
  gone. `browseItem` takes a subtitle. Constructor takes `sortNameMode` (the service passes `UserPreferences`).
- `PlaybackService.notifyLibraryChanges`: notifies `library` and its three rows, debounced 5 s, when the server,
  offline mode, name sort, playing album/artist, letter indexes (so any sync that adds or removes entries) or
  playlists change.
- Strings: `auto_current_album`, `auto_current_artist`, `auto_letter_part` (English only ships).

## Tests

`AutoLibraryTest` (7): letter splitting, the nested fallback, a small library as one sorted grid, a 271-album library
by letter with every part at most 100 and the parts together the whole name order, rejected part ids, the current rows
while playing, playlists online vs offline and offline Albums. They fail on the old code (Library was one album tile,
and the new ids returned nothing).

`queryTiming` at 200k songs (20,000 albums), new rows: count 0.8 ms, albums letter index 12 ms, albums window at
offset 1000 2.0 ms, downloaded artists window 108 ms (the phone's downloaded artists first page is 113 ms; same filter).
No full-table read.

## Verification

- 1 Jan 2027: `ktlintFormat` (no changes), then `assembleDebug testDebugUnitTest ktlintCheck lintDebug
  -Pkotlin.incremental=false`: BUILD SUCCESSFUL, 2416 tests, 0 failures, 0 errors, 0 skipped.
- DHU: **not checked** (needs the owner's Pixel). To check: Library rows while playing and idle, a big Albums list by
  letter, a split letter, Playlists order, offline Library.

## Git state

Committed on `feature/android-auto` on the owner's standing instruction ("commit when each is done"). Not pushed.

## Known gaps

- `onGetItem` for a part inside a letter of the nested (very large library) layout returns null; browsing works.
- Letter rows have no artwork. Part ids are positions, so a sync while the driver is inside a part can shift it by a
  few entries until the 5 s refresh.

## Next

Owner checks the Library tab on the DHU. Next slice: AA-05.
