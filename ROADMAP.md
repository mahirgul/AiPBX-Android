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

Open proposals belong in [Ideas](IDEAS.md).
