# AiPBX Android — Agent Instructions

## Repository Map

- `VERSION` — Single source of truth for `versionName` and `versionCode` (`major*1_000_000 + minor*10_000 + patch*100 + androidBuild`).
- `play-release-notes.json` — Google Play "What's new" notes (max 500 chars/language); `version` MUST match `VERSION` or Play upload falls back to generic text.
- `app/src/main/java/com/mhrgl/aipbx/`:
  - `data/` — `ApiClient`, `AppPreferences`, `ChatWebSocketManager`, `SimpleImageLoader`.
  - `engine/` — `SipWebRtcEngine` (JsSIP inside headless WebView).
  - `service/` — `PbxForegroundService`, `BackgroundModePolicy`, `AiPbxFirebaseMessagingService`, `BootReceiver`, `ResurrectionReceiver`.
  - `ui/` — Activities (`BaseActivity`, `DialerActivity`, `CallActivity`, `IncomingCallActivity`) and tab helpers.
  - `util/` — `BatteryOptimizationHelper`, `BatteryPrompt`, `L10n`, `MediaUrls`.
- `app/src/main/res/values*/strings.xml` — 24 languages (`values` + 23 `values-*`).
- `bin/` — `edge_to_edge_audit.sh`, `tls_audit.sh`, `check_deprecated_window_apis.sh`.

## Architectural & Play Policy Invariants

- **Axiomatic Design:** Keep `util/` and pure policy modules (`BatteryOptimizationHelper`, `BackgroundModePolicy`) decoupled from UI Activities and cover them with JVM unit tests.
- **Android 15+ Edge-to-Edge:** All Activities extend `BaseActivity` and call `applyEdgeToEdgeInsets(...)`. NEVER call `enableEdgeToEdge()`, `setStatusBarColor`, `setNavigationBarColor`, or `setDecorFitsSystemWindows`.
- **AudioManager:** Always obtain `AudioManager` from `applicationContext` and use communication-device APIs on API 31+; guard API 31+ constants like `AudioDeviceInfo.TYPE_BLE_HEADSET` with `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S`.
- **Localization:** Every new string in `values/strings.xml` must be translated across all 24 locale folders (`MissingTranslation: 0`) with identical numbered placeholders (`%1$s`, `%2$d`).
- **Background / Push Mode:** `stayConnected` defaults to `false`. Battery-friendly FCM Push-to-Wake (`BackgroundModePolicy`) activates when FCM is enabled on the server and the server confirmed this device's token; otherwise the service stays connected (`25s` idle sleep, `45s` `ACTION_FCM_WAKE` hold).

## Build, Test & Audit Commands

Requires JDK 17 and Android SDK 36 (`ANDROID_HOME=/opt/android-sdk`):

```bash
./gradlew testDebugUnitTest lintRelease --stacktrace
./gradlew assembleRelease --stacktrace
bash bin/edge_to_edge_audit.sh
bash bin/tls_audit.sh
bash bin/check_deprecated_window_apis.sh \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  app/build/outputs/mapping/release/mapping.txt
```

## Workspace Skills

- Release bump, R8 audit, and Google Play publish: `.agents/skills/android-release/SKILL.md`
