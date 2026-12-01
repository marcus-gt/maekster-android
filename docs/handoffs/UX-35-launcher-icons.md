# UX-35 — Launcher icons

**Status: COMPLETE.** [Issue #4](https://github.com/marcus-gt/maekster-android/issues/4).

## Owner decisions

- Asked whether to use the existing brand mark or wait for UX-34. The owner chose the existing brand mark.
- The owner authorized a local renderer for binary PNGs and IDE file actions for superseded XML files. Computer access was unavailable, so the owner then authorized `git rm` for the four tracked originals.

## Acceptance checklist

- [x] Square and round legacy PNGs at mdpi through xxxhdpi, with Ink for the main variant and white on Orange for Nightly.
- [x] Adaptive mipmaps preserve background, foreground and monochrome layers.
- [x] Manifest references mipmaps, old launcher drawables are removed, and the recent-albums widget uses the round mipmap.
- [x] Verify API 24/25 fallback packaging (owner-approved), API 26+ adaptive rendering, themed icons, and launcher mask shapes.
- [x] Update the M1.1 roadmap note.

## Implementation and verification

Started from a clean `ux/polish-3c-visual-identity` at `0b5bc613`. Rendered the committed launcher vectors at 48, 72, 96, 144 and 192 px, preserving the legacy rounded-square and circular silhouettes. Moved both adaptive resources, updated the manifest and recent-albums widget, and removed the superseded XML.

- AAPT2 saw drawable references in the old Debug APK. Both rebuilt APKs pass the mipmap check for manifest references, five legacy PNG densities per icon, and the background, foreground and monochrome adaptive layers. Both large round PNGs were visually checked. No persistent test was added for this resource-only change.
- API 37 Pixel 9 emulator showed the Nightly adaptive icon in orange on the circular mask, and its monochrome icon on the square and seven-sided cookie masks. Checked at 100% and 200% font scale. At 200%, Pixel Launcher abbreviated the label and still showed the full mark. Restored default launcher style, circular mask and 100% font scale, and removed the temporary Home shortcut.
- Debug and Nightly assembled, ktlint format and check passed, and Android lint passed. The initial unit run had one timeout out of 2,151 tests in `PlaybackControllerTest.enteringShuffleOrRepeatTrimsTheGeneratedTail`; all 2,151 tests passed on the standalone rerun. Gradle used Android Studio's JBR and the wrapper because Nix was unavailable.
- API 24/25 device rendering is unverified. Asked: “Issue #4 calls for a launcher check on API 24 or 25, and neither configured emulator runs those versions. Can you provide an API 24 or 25 device or emulator, or approve APK resource verification for the legacy fallback?” Owner answered: “Use APK resource verification for API 24–25.” The AAPT2 results above satisfy that agreed check.

Issue #4 has no checkboxes. Ticked UX-35 in parent #60. This slice stays on `ux/polish-3c-visual-identity` for the owner's Wave C PR. The next Wave C slice, UX-36, requires the owner's priorities for issue #10.
