# UX-37: Bottom navigation at the end of a list

**Status: COMPLETE.** The existing bottom navigation behavior is retained.
Issue [#5](https://github.com/marcus-gt/maekster-android/issues/5).

## Owner decision (1 Dec 2026)

- Asked: “For UX-37, after trying the Nightly build on your Pixel 9, do you want to keep the bottom navigation bar reappearing when you reach the end of a list?”
- Answer: “Keep the existing behavior”. No phone test result was reported.

## Branch and changes

- `ux/polish-3c-visual-identity` was originally cut at `bf9407f0` (PR #70). PR #72 merged Wave W at
  `7207a305`. The branch integration preserves the original UX-37 commit `af397af9` in history and
  incorporates the merged widget work. The roadmap marks both earlier waves Merged.
- Restored `AppRoot.kt`, `NavigationBarVisibility.kt` and `NavigationBarVisibilityTest.kt` to the merged
  main versions. This removes the end-of-list reveal, its 96 dp allowance and six prototype-specific tests.
  The existing bar reveal on reverse scroll remains in effect.

## Verification

- Historical prototype checks (27 Nov): debug build, 2,069 unit tests, ktlint and lint passed.
  Ignoring end overscroll failed four tests, removing the 96 dp allowance failed three, and keeping the
  allowance after `show()` failed two. The API 37 emulator confirmed reveal at the end of Home and no
  early reveal through paged Songs. The prototype also passed the full checks after integrating PR #72.
- After restoring the existing behavior, `git diff --exit-code origin/main -- app` and `git diff --check`
  passed. Final debug and Nightly builds, unit tests, ktlint format and check, and Android lint all passed
  using the Gradle wrapper with Android Studio JBR. Device testing of the retained behavior was not rerun.

## Follow-up

Issue #5 has no acceptance checkboxes. The end-of-list change was declined. Stop after UX-37.
UX-34 remains on hold, UX-35 needs an asset decision, and UX-36 needs the owner's priorities for issue #10.
