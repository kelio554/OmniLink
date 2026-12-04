# OmniLink
Local-first Android and Windows device ecosystem.

## Implemented in current milestone
- Android device dashboard with local IP, pairing PIN, and local TCP listener.
- Windows desktop client can authenticate using the phone PIN and read battery percentage and free storage.
- Windows can send text to the Android clipboard.
- Windows can send files directly to the Android app's private Downloads/OmniLink folder.
- Dark/light theme controls and a desktop workspace UI.
- No cloud relay. The Android listener only runs after the user starts it and stops when the app closes.

## Current limitations
- This is a functional LAN-transfer milestone, not yet the complete product.
- Android currently requires the app to remain open while the local listener is running.
- Bluetooth discovery/automatic pairing, LAN auto-discovery, screen sharing, remote audio, system toggles, multi-device groups, and Windows Explorer context-menu integration are not implemented yet.
- The six-digit PIN is a first-stage pairing gate; production release must replace this with persistent device keys and TLS before exposing additional control features.

## Build
GitHub Actions builds Android APK and self-contained Windows x64 app.
