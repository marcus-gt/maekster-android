# UX-37: Bring back the hidden navigation bar at the end of a list

**Status: IN PROGRESS. Implemented and unit-tested; it still needs the owner's confirmation (the slice gate).**
Branch `ux/polish-3c-visual-identity`, cut from `origin/main` at `bf9407f0` (PR #70). Its upstream is unset so it
cannot push to `main` by accident. Wave W (`ux/polish-3w-widgets`) is not merged yet, so this branch does not have it.

Issue: [#5](https://github.com/marcus-gt/maekster-android/issues/5). Gate: "Owner confirms after phone use;
option 1 recommended".

## Owner question (not asked yet)

On 27 Nov 2026 the owner went to bed and asked the agent to keep working: "If you need input and/or can't
progress, fire up another branch and work on the next issue". UX-44 is blocked on its layout, so the agent took this
slice and **implemented option 1, the issue's recommendation, without the owner's confirmation**.

- Q: Keep option 1 (the bar comes back at the end of a list)? Answer pending. If the owner prefers to leave the
  bar as it was, drop this branch's UX-37 commit.

## What changed

- `ui/NavigationBarVisibility.kt`: a scroll step with leftover movement towards the end (`unconsumedY < 0`,
  meaning the content is at its end) shows the bar. Before, that leftover was ignored.
- **End slack.** Showing the bar makes the content about one bar shorter, and the last rows slide under it. While
  the user scrolls those rows into view (up to `END_SLACK` = 96 dp past the point where the end was reached), the
  bar stays up. Without this it would hide and come back in a loop at the bottom; the real-list test failed without
  it. Scrolling further than the slack (a paged list loaded more rows) hides the bar as usual.
- The slack is cleared when the bar comes back from scrolling towards the start (past the threshold), and by
  `show()` (screen change, tab switch, keyboard).
- The `AppRoot.kt` comment now mentions the end of the screen.
- Options 2 (show after scrolling stops) and 3 (tab button on the mini-player) are not implemented.

## Tests

`NavigationBarVisibilityTest`: 6 new tests (15 in total, all pass).

- Reaching the end brings the bar back.
- Rows covered at the end keep the bar.
- Scrolling far past the old end hides the bar again.
- Scrolling back resets the slack.
- `show()` clears the slack.
- A real `LazyColumn` swiped to its end shows the bar (Robolectric).

Full checks (27 Nov 2026, this branch, which does not have wave W): `ktlintFormat`, `assembleDebug`,
`testDebugUnitTest` (2,069 tests, 0 failures), `ktlintCheck` and `lintDebug` all pass.

Mutations, each restored afterwards:

| Mutation | Tests that failed |
|---|---|
| End leftover ignored | 4 |
| No slack | 3, including the real-list test |
| `show()` keeps the slack | 2 |

## Emulator (Pixel_9 AVD, API 37, real server library, debug build)

- Home: a short scroll hides the bar as before. Flinging to the end of Home brings it back, and the last genre row
  is fully visible above it. Further flings at the end keep it up.
- Library > Songs (paged): fast flings across many pages keep the bar hidden. Page loads do not bring it back early.
- The Library root, which is too short to scroll, keeps the bar as before.

## Not verified

- The owner's phone (feel, nightly build) and the Album page.
- 200% font size.
- TalkBack is unchanged, because the bar never hides there.
- Keyboard behaviour is unchanged.

## Remaining work and next action

1. Owner: try it on the phone and answer the question above.
2. If kept: tick #5, set UX-37 to Complete in the roadmap and commit (only with authorisation).
3. Wave C's other slices are all gated. UX-34 is on hold. UX-35 needs UX-34's assets or an owner answer.
   UX-36 needs the owner to say what is still wanted from #10.
