# OmniLink
Local-first device ecosystem for Android and Windows.

## Current status
This is the initial buildable foundation, not a feature-complete remote-control product. The first milestone establishes matching Android/Windows shells and CI builds. Bluetooth pairing, authenticated LAN transport, file streaming, screen capture, clipboard sync, and Windows Explorer integration are subsequent milestones.

## Build
- Android: GitHub Actions workflow **Android APK** builds a debug APK.
- Windows: GitHub Actions workflow **Windows EXE** publishes a self-contained x64 Windows app.

## Design constraints
- Direct local-network connections only; no cloud relay.
- Bluetooth is used for initial discovery/pairing, Wi-Fi LAN for subsequent data.
- No continuous Bluetooth scanning or frequent polling.
- Sensitive controls require explicit platform permissions and user consent.
