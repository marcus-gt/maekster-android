# AA-02 — Artwork provider and action icons (#23, M4.5)

**DHU-VERIFIED, awaiting owner review · 21 Dec 2026.** Done-when met: tests below and covers on the DHU. Branch
`feature/android-auto` on top of AA-01 (`a5288236`). Committed with owner authorization (21 Dec 2026). Not pushed.
No real-car result.

## Implementation

- `playback/AutoArtwork.kt`
  - `AutoArtUris`: `content://${applicationId}.autoart/cover/<sourceId>/<coverArtId>` and `/artist/<sourceId>/<artistId>`.
    Identity only: no server address, token or credential. `icon(context, AutoIcon)` gives
    `android.resource://<package>/drawable/<name>`.
  - `AutoIcon`: the action-tile icons for AA-03 (Last build, Genres, Decades, Moods, Smart shuffle, Artist radio, Mood
    radio, the six Queue Builder moods, the five radio moods). They use the phone's symbols (Material Icons Round,
    Apache-2.0) and are white so the car can tint them. Ten new `ic_auto_*` vectors. The bolt, spa, nights_stay,
    fitness_center and headphones icons are reused from the widget.
  - `AutoArtwork` renders a URI to a 320 px square JPEG in `cacheDir/autoart`. Covers come from
    `SourceRepository.coverArtForSource` (downloaded art first, then the server through the shared Coil `ImageLoader`
    with its headers and disk cache keyed by `CoverArtRef.cacheKey`). In offline mode the server is not asked: the image
    comes straight from the Coil disk cache snapshot (thumbnail key, then full-size key). Artists follow `artistArt`
    (`resolveArtistArt`: server image, opt-in external image, own cover, then a collage of up to four covers: 1 full,
    2 side by side, 3 as one left and two right, 4 as 2x2; the phone's 3-cover Y split is simplified). Bounded: 3 renders
    in parallel, 10 s timeout, waits up to 3 s for the active source on a cold start, keeps at most 400 tiles.
    Unknown, stale (another server) or malformed ids, and any failure, give a placeholder (the widget's music note on the
    art surface). It never throws.
- `playback/AutoArtProvider.kt`: an exported, read-only `ContentProvider` (`openFile` mode `r` only; query, insert,
  update and delete do nothing). Gets `AutoArtwork` from Koin. Manifest entry with `tools:ignore="ExportedContentProvider"`
  and a comment. Registered in `di/AppModule.kt` with `SingletonImageLoader`.
- `AutoPlayRouter`: album tiles and track rows carry `artworkUri` (the track uses the album's cover). The Play row has none.

## Decisions

- Rendered tiles are cached as files so the car's repeated reads are cheap. Server art rarely changes under the same id
  (the phone's Coil cache has the same staleness).
- No new dependency. `PRIVACY.md` note stays with AA-05 (spec §9). The provider exposes only artwork the phone shows,
  to any app that asks for an exact id; it cannot list anything.
- Now Playing art is unchanged: the session's `subtracks-cover` URIs plus `CoverArtBitmapLoader`.

## Tests

`AutoArtworkTest` (Robolectric, native graphics, a recording interceptor in place of the network, a real Coil disk cache):
no secrets in either URI kind (while the phone's server URL does carry the user), a cover rendered square from the
loader, the placeholder for unknown, stale, malformed and foreign-authority URIs, offline mode served from the disk cache
with zero network requests, the artist collage, and every `AutoIcon` URI resolving back to its drawable.
`CastPlaybackServiceTest` now checks the album tile's and track rows' `artworkUri` through a real `MediaBrowser`.
The offline test failed with the disk-cache fallback disabled and passes with it. The first run caught covers not being
normalised to 320 px; every cover is now cropped square.

## Checks and DHU

`ktlintFormat` passed, then `assembleDebug testDebugUnitTest ktlintCheck lintDebug -Pkotlin.incremental=false` passed
(2382 tests, 0 failures, 0 errors). Wrapper with the Android Studio JBR, no Nix.
DHU 2.1 with the Pixel 9 (GrapheneOS, Android Auto 17.9), debug build installed over the AA-01 build (data kept,
adb on port 5038). The Library tab's album tile and the album page's track row both show the real cover. `run-as`
shows one rendered tile in `cache/autoart` serving both. The Home tab showed the list cached before the reinstall
until a tab switch reloaded it.

## Not verified

- Auto's Queue view art (its items carry `subtracks-cover` URIs, which only the session's bitmap loader understands;
  probably no art there). Not checked, to avoid starting playback. Candidate for AA-03 or AA-05.
- Offline mode, artist tiles and the placeholder in the car (unit-tested only; artist tiles arrive in AA-04).
- `android.resource` vector icons in the car: first exercised in AA-03, when tiles use them.

**Next action:** push or open a PR only when the owner asks. Do not start AA-03 without direction.
