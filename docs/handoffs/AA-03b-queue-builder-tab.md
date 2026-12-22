# AA-03b — Android Auto Queue Builder tab: multi-pick like the widget (#23, M4.5)

**DHU-VERIFIED, awaiting owner review · 22 Dec 2026.** On `feature/android-auto`
on top of AA-03 (`5b7cdd77`). Uncommitted. Spec: [ANDROID_AUTO_SPEC.md](../ANDROID_AUTO_SPEC.md) §2–§4 (updated).
Origin: owner feedback after a real drive, recorded in [AA-03](AA-03-home.md).

## Owner decisions (22 Dec 2026)

- Queue Builder must work like the widget: pick one or more genres, decades and moods, then Play builds one queue.
  It gets its own tab, and leaves Home.
- The tab opens with **nothing picked** (not the widget's saved picks).
- "Go to album / artist" on Now Playing: **on hold**. Phone projection doesn't render Now Playing links (AA-03 probe).

## What was built

- Tabs: Home, Queue builder (`queuebuilder`), Library. Auto allows 4 (`KEY_ROOT_CHILDREN_LIMIT`).
- `AutoPicks` (new, `playback/AutoPicks.kt`): genres, decade groups and moods, encoded in the page id
  `qb/<src>/<genres>/<decades>/<moods>` (comma lists, genres `Uri.encode`d, fixed order). Browsing saves nothing,
  because Auto preloads pages; Back undoes the last pick.
- Page (`AutoPlayRouter.builderPage`): Play tile `act/qb/...` (play icon) titled "Jazz · 90s" once something is picked,
  otherwise Last build when there is one; then grouped chips: the widget's top 5 main genres (`widgetGenres`), the decade
  groups the library has, and moods (hidden offline or without AudioMuse). A chip opens the page with that chip toggled;
  a picked chip shows the `check_circle` icon. Category grid style on every page.
- Play: picks → `QueueBuilderSelection` → `QueueBuilderIndex.available` → `QueueBuilderPlayer.play(selection, saved
  length)` through `sessionMix`, as the widget's Play. It becomes Last build.
- Removed from Home: Last build, Genres >, Decades >, Moods > and the single-pick `act/build/genre|decades|mood` ids.
  `act/build/last` remains, now in the tab. The service notifies both `home` and `queuebuilder` on changes.
- New icons `ic_auto_play_arrow`, `ic_auto_check_circle` (Material Icons Round, Apache-2.0). No new strings.

## Tests

- `AutoHomeTest`: phone-vs-car equality now covers a three-pick Play and a decade-only Play; the new
  `queueBuilderTabPicksLikeTheWidgetAndPlaysEveryPick` covers chip order, toggling on and off, the check icon,
  escaped genre names ("R&B, Soul"), `item()` lookups, other-server ids and Last build after Play. Stale or invalid ids
  (unknown genre, other server, no picks, unknown mood, the old single-pick ids) start nothing.
- `CastPlaybackServiceTest`: a cold browser now gets three tabs.
- Fail-without-change probe: with the decade picks dropped from the selection, 2 of 6 `AutoHomeTest` tests failed;
  restored afterwards.

## DHU results (22 Dec 2026, DHU 2.1 800×480, Pixel 9, Android Auto 17.9)

Verified: three tabs (Home, Queue Builder, Library); Home starts with Pinned; the Queue Builder tab shows Last build,
then Genres (Rock, Pop, Jazz, Electronic, "Folk, World, & …"), then Decades (2000+, 90s, 80s, …). Tapping Jazz opened a
page headed "Jazz" with a Play tile and Jazz showing the check icon; tapping 90s there opened "90s" with Play for both.
Play started a Jazz + 90s queue (Bugge Wesseltoft, It's Snowing on My Piano) and the phone session went PLAYING.
Found and fixed: the Play title "Play · Jazz · 9…" was cut off, so the title is now only the picks (fix not
re-checked on the DHU). Not checked: moods (AudioMuse on this server not exercised), Back after a pick, toggling off.

**For the owner:** category-grid tiles are large on the 800×480 DHU (3 per row, one row per screen), so reaching the
decades takes 3–4 scrolls. If that is too slow in the car, switch the pages to the category-list style (small icon +
name per row). The page header is the last tapped chip's name, not the full selection (Auto uses the tapped title).

## Next action

Committed with owner authorization (22 Dec 2026), not pushed. Next: owner drive; then tile size (grid vs list) if
needed, or AA-04 on owner direction.
