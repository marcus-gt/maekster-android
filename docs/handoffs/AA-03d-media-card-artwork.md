# AA-03d: album art on Android Auto's small media card

Status: **DONE** (checks pass, DHU verified for Music Assistant playback; committed 31 Dec 2026, not pushed).
Branch: `feature/android-auto`, on top of AA-03c.

## Request

Owner, 31 Dec 2026: show the playing album as the background of the small player card (the one beside the map).

## Cause

DHU screenshot before the change: the full Now Playing screen shows the cover, but the media card beside the map is
plain grey. The playing item's `artworkUri` was `subtracks-cover://cover/<id>`. Google's media artwork guide
(training/cars/media/create-media-browser/media-artwork) says the playing item's artwork must be a `content://` or
`android.resource://` URI (`METADATA_KEY_ALBUM_ART_URI` and friends). Media3 puts `artworkUri` in those keys, so the car
could not load it. Now Playing presumably fell back to the bitmap Media3 also sends; the card did not.

## What changed

- `CoverArtArtwork.uri(coverArtId, sourceId)`: with a source it now returns the car's provider URI,
  `content://<applicationId>.autoart/cover/<src>/<coverArtId>`, the same as `AutoArtUris.cover`. Without a source it keeps
  the old `subtracks-cover://` form. New `sourceId(uri)`; `coverArtId(uri)` reads both forms.
- `queueMediaItem` passes `item.sourceId` (Music Assistant items already did).
- `CoverArtBitmapLoader` (notification, lock screen) reads the source from either form.
- No new provider, permission or dependency. The URI carries identity only (AA-02 rule). The provider serves only the
  active server's art, at 320 px.

## Tests

- `CoverArtArtworkTest.withASourceThePlayingArtworkIsTheCarsContentUri` (fails on the old code: the scheme was
  `subtracks-cover`), plus rejection of artist and foreign-authority URIs.
- `MediaItemTest.theItemKeepsItsIdTitleAndCoverArt` checks the content URI when the item has a source.

## Verification

- 31 Dec: `ktlintFormat`, then `assembleDebug testDebugUnitTest ktlintCheck lintDebug -Pkotlin.incremental=false
  --rerun-tasks`: BUILD SUCCESSFUL, 2389 tests, 0 failures, 0 errors (reports checked fresh).
- DHU 2.1 + Pixel 9, `assembleNightly`: the media card beside the map now shows the album cover as a dimmed full
  background (Joe Henderson, Mode for Joe). Before: plain grey card. Checked while playing through Music Assistant
  (`MusicAssistantPlayer`, which already passed the source; only the URI form changed).
- Not checked on the DHU: local phone playback (`queueMediaItem`; covered by `MediaItemTest`), notification and lock
  screen art after the URI change (same bitmap loader, now parsing both forms).

## Next action

Owner checks local phone playback on the DHU and the phone's notification art. Next slice (AA-04 Library) only on
the owner's direction.
