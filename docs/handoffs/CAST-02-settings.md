# CAST-02: Settings toggle, server URL and token

**Status: COMPLETE.** Branch `feature/casting`, issue [#93](https://github.com/marcus-gt/maekster-android/issues/93).
CAST-01 is committed at `00bd9c90`. The owner authorized the CAST-02 commit.

## Acceptance criteria

- [x] `UserPreferences.musicAssistant()` stores enabled (default off), server URL, bound `sourceId`, MA username and preferred group leader. `CredentialStore` seals the token.
- [x] Settings > Integrations > Music Assistant offers the switch, URL and token, Test connection (server name and version, user and role, non-65 schema note), and Disconnect.
- [x] Rejected or unreadable tokens show “Casting needs a new token” and a replacement field.
- [x] The casting configuration is eligible only for the active bound server. Speaker selection belongs to CAST-05.
- [x] Off or unconfigured makes zero MA requests (fake test). Now Playing retains the UX-30 system output switcher path.
- [x] `PRIVACY.md` documents the test connection and data it sends.
- [x] Compose form tests, recorded Roborazzi screenshot and emulator smoke check.

## Implementation

- `data/prefs/MusicAssistantSettings.kt` and `UserPreferences.kt`: DataStore configuration and eligibility check.
- `data/musicassistant/MusicAssistantSettingsRepository.kt`: only an explicit enabled test can open a temporary client.
  Success saves the bound server and sealed token. A saved token is reusable only for the same URL and source.
  Rejection of the saved token clears it. Disconnect clears the MA configuration.
- `ui/settings/MusicAssistantSettingsDialog.kt`, `SettingsScreen.kt`, `AppModule.kt` and string resources wire the form.
  Token input is masked and stays out of saved UI state.

## Verification

- Used the Gradle wrapper with Android Studio JBR because Nix was unavailable. `ktlintFormat`, `assembleDebug`, the
  full `testDebugUnitTest` suite (2,295 tests), `ktlintCheck`, `lintDebug` and Roborazzi passed.
- Removing the repository off guard and forcing the connection form visible made their off-state tests fail.
  Both temporary changes were restored and the tests passed again.
- Screenshot: `app/src/test/screenshots/settings_music_assistant.png` (gitignored).
- Emulator: opened the actual settings entry, checked the default off state and enabled fields and the disabled
  Test connection button with empty input. Confirmed the labeled row was focusable and toggled the form, then restored off.
- Live MA authentication, playback and the physical phone were outside this verification. No contact with the owner's
  Music Assistant. The system output switcher was covered by the existing Compose callback test and source inspection.

## Next slice

CAST-03, one Music Assistant connection and speaker state ([#94](https://github.com/marcus-gt/maekster-android/issues/94)).
