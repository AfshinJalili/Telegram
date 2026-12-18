# Telegram Android Fork (`org.telegram.messenger.afshin`)

Personal fork of Telegram Android with the **Hidden Chats Vault** feature, kept rebased on `upstream/master`.

## Signing Keystore & API Credentials Backup

Never commit `local.properties`, secret keys, or built APKs (`out/`).

A local backup of both required build files is stored outside this repo at:
- `~/.config/telegram-afshin-secrets/release.keystore`
- `~/.config/telegram-afshin-secrets/local.properties`

If this repo is freshly cloned or either file is missing, restore them before building so release upgrades keep the same signing certificate and dedicated `my.telegram.org` API credentials (`APP_ID` / `APP_HASH` — avoiding `400: API_ID_PUBLISHED_FLOOD` from Telegram's sample `APP_ID=4`):

```bash
cp ~/.config/telegram-afshin-secrets/local.properties local.properties
cp ~/.config/telegram-afshin-secrets/release.keystore TMessagesProj/config/release.keystore
```

- `local.properties` is gitignored and supplies `TELEGRAM_APP_ID` and `TELEGRAM_APP_HASH`, injected into `BuildConfig` by `TMessagesProj/build.gradle` and read in `BuildVars.java`.
- `TMessagesProj/config/release.keystore` must match the keystore used to sign the installed APK so future updates install in place (`adb install -r`) without losing login or vault state.
- Fork-only flags in `BuildVars.java` (`SAFETYNET_KEY = ""`, `SUPPORTS_PASSKEYS = false`, `SUPPORTS_FPNV = false`) must stay disabled for non-official builds.

## Build & Test Commands

```bash
# Fast arm64-v8a signed release APK (for physical Android devices)
./gradlew :TMessagesProj_App:assembleAfatRelease -PabiFilters=arm64-v8a
cp TMessagesProj_App/build/outputs/apk/afat/release/app.apk out/telegram-afshin-release-arm64.apk

# Verify signature & package metadata
$ANDROID_HOME/build-tools/36.0.0/apksigner verify out/telegram-afshin-release-arm64.apk
$ANDROID_HOME/build-tools/36.0.0/aapt2 dump badging out/telegram-afshin-release-arm64.apk | grep -E "package:|native-code:|debuggable|testOnly"

# Hidden Chats unit tests
./gradlew :TMessagesProj:testDebugUnitTest --tests "org.telegram.messenger.HiddenChatsControllerTest"

# Stop Gradle daemon after building to free RAM
./gradlew --stop
```

## Fork Identity & Remotes

- **Package ID:** `org.telegram.messenger.afshin` (installs alongside official Telegram `org.telegram.messenger` / `org.telegram.messenger.web`)
- **App label:** `Telegram`
- **`origin`:** `git@github.com:AfshinJalili/Telegram.git` (`hidden-chats-vault` branch holds our fork commits rebased on `master`; `master` stays synced with `upstream/master`)
- **`upstream`:** `https://github.com/TelegramMessenger/Telegram-Android.git`

## Weekly Upstream Sync & Release Workflow

```bash
gh repo sync AfshinJalili/Telegram --branch master
git fetch --no-recurse-submodules origin master --depth=20
git branch -f master origin/master
git checkout hidden-chats-vault
git rebase master
# If submodules changed between old and new master:
git submodule sync --recursive
git submodule update --init --recursive --depth 1
```

After resolving any rebase/compile issues and verifying unit tests + signed `arm64-v8a` release APK:
- Force-push cleanly: `git push --no-recurse-submodules --force-with-lease origin hidden-chats-vault`
- Publish GitHub Release `v<APP_VERSION_NAME>-hidden-chats` with `out/telegram-afshin-release-arm64.apk` attached.

## Hidden Chats Vault Architecture

- **Core state, encryption & auth:** `TMessagesProj/src/main/java/org/telegram/messenger/HiddenChatsController.java`
  - Per-account encrypted storage (`EncryptedSharedPreferences` + `AndroidKeyStore`, fallback PIN hash).
  - Biometric (`BIOMETRIC_STRONG`) + fallback PIN unlock; auto-locks immediately when app backgrounds.
- **Vault UI & searchable chat picker:** `TMessagesProj/src/main/java/org/telegram/ui/HiddenChatsActivity.java`
  - Opened by long-pressing the **Settings** tab in `MainTabsActivity.java`.
  - Always sets `FLAG_SECURE` on the vault fragment and add-chats sheet.
  - "Hide Chats" sheet uses `BottomSheet.Builder(context, true)` so the keyboard opens and resizes cleanly while searching by title, `@username`, or phone.
- **Stealth unread cues:**
  - Title micro-dot on Chats header (`DialogsActivity.java` + `DialogStoriesCell.java` logo view).
  - Discreet 15ms haptic pulse on app resume when hidden chats have unread messages.
- **Leakage shields:** Hidden dialogs and peers are filtered out of `MessagesController`, `MessagesStorage` (folder/unread counts), `NotificationsController`, `MediaDataController`, `StoriesController`, `ContactsController`, `ContactsAdapter`, `CallLogActivity`, `DialogsSearchAdapter`, `SearchAdapter`, `SearchAdapterHelper`, `FilteredSearchView`, `ShareAlert`, `QuickShareSelectorOverlayLayout`, `DialogsChannelsAdapter`, and `UsersSelectActivity`.
- **Unit tests:** `TMessagesProj/src/test/java/org/telegram/messenger/HiddenChatsControllerTest.java`
