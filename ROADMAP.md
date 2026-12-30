# AiPBX Android roadmap

Maintain the Android client across the supported Android versions. When changing
calling or notifications, validate incoming calls while the app is in the background
or the screen is locked, and test how the active call survives a network change.
Use the [build and release instructions](README.md#build) for Android releases.

## QUIC pilot

Start after the gateway has passed a two-way Asterisk call. Prototype the Android
transport, test fallback to WSS when UDP 443 is unavailable, and verify the
fallback creates a single SIP registration and call. Measure call interruption
on Wi-Fi to mobile transitions and compare jitter and latency on lossy networks.

## External messaging inbox

Unified External Inbox support (WhatsApp, Telegram, Messenger, SMS/MMS) is
implemented via `/api/mobile/external_inbox.php`, including conversation threads,
attachments, voice notes, templates, agent actions, and deep-linked FCM push
notifications (`external_channel` / `external_thread_id` & `external_message`)
that open the target external thread directly on tap.

Open proposals belong in [Ideas](IDEAS.md).

## Code maintenance

Reuse the existing shared components under `ui/` (`BaseActivity`, `BrandLook`,
`ImageViewerDialog`), `util/` (`L10n`, `MediaUrls`, `SearchUtils`), and
`data/SimpleImageLoader` instead of duplicating adapter or screen helpers.
`ApiClient` and `SessionRefreshInterceptor` own authenticated mobile HTTP
requests, while `SipWebRtcEngine` and `PbxForegroundService` own SIP/WebRTC and
call lifecycle state. Check responses from the oldest supported PBX when a mobile
endpoint changes, and keep changes aligned with the
[shared code simplification plan](https://github.com/mahirgul/AiPBX/blob/main/docs/code-simplification.md).
