---
name: android-release
description: >-
  Use when bumping the AiPBX-Android version, updating Play Store release notes,
  auditing the R8 release APK, merging next to main, or publishing a GitHub
  Release to Google Play.
---

# AiPBX Android Release Workflow

Follow this checklist whenever cutting a new `mahirgul/AiPBX-Android` release.

## Workflow

1. **Bump `VERSION` and `play-release-notes.json` together:**
   - Update root `VERSION` (e.g. `1.85.3` -> `1.85.4`). Never reuse a `versionCode` already uploaded to Google Play.
   - Update `play-release-notes.json` so `"version"` matches `VERSION` verbatim and every locale entry is `<= 500` characters.
2. **Verify all 24 locales and lint:**
   - Run `./gradlew testDebugUnitTest lintRelease --stacktrace`.
   - Confirm `app/build/reports/lint-results-release.sarif` reports `0` errors, `0` `MissingTranslation`, `0` `InlinedApi`, and `0` `Deprecated`.
3. **Run R8 release build and Play Policy audits locally:**
   - `./gradlew assembleRelease --stacktrace`
   - `bash bin/edge_to_edge_audit.sh`
   - `bash bin/tls_audit.sh`
   - `bash bin/check_deprecated_window_apis.sh app/build/outputs/apk/release/app-release-unsigned.apk app/build/outputs/mapping/release/mapping.txt`
4. **Promote `next` → `main` and publish GitHub Release:**
   - Fast-forward `main` to `next` and push both branches (`git push origin next main`).
   - Create the release targeting `main`:
     `gh release create v<VERSION> --repo mahirgul/AiPBX-Android --target main --title v<VERSION> --notes-file <notes.md>`
5. **Verify CI & Google Play deployment:**
   - Watch the triggered `Android CI` release workflow run (`gh run watch <run-id> --exit-status`).
   - Verify the job logs show `AAB uploaded!`, `Mapping file uploaded.`, no `WARNING: play-release-notes.json` fallback, and `SUCCESS: version <VERSION> ... uploaded to Google Play Console track 'production'!`.
   - Verify `aipbx-latest.apk` is attached to the GitHub Release.

## Gotchas

- **Pushing to `main` or `next` does NOT run R8 or upload to Google Play:** `.github/workflows/build.yml` only builds Debug on push. Always run `assembleRelease` + `check_deprecated_window_apis.sh` locally before publishing a release, especially after Gradle/AGP/R8 or dependency updates.
- **Stale `play-release-notes.json` silently falls back:** `upload_to_play_console.py` compares `play-release-notes.json["version"]` against `VERSION`. If they differ, Google Play gets generic *"Bug fixes and improvements."* text.
- **500-character Play Store limit:** `upload_to_play_console.py` truncates at 500 chars; keep every language entry cleanly under 480 chars so sentences are never cut mid-word.
- **Local offline Gradle builds:** When `~/.gradle` is cached locally, `./gradlew ... --offline` works without network access once `ANDROID_HOME=/opt/android-sdk` is set.
