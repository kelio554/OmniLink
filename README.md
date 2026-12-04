# OmniLink

OmniLink is a local-first Android + Windows companion. The Android app hosts a TCP service on the phone; the Windows app discovers it over UDP and connects directly over the same Wi-Fi network. There is no cloud relay.

## Implemented

### Android
- Device name, persistent six-digit pairing PIN and stable device ID.
- Start/stop local LAN server (TCP 43821) and UDP discovery responder (43822).
- Battery, charging state, Android version and storage status endpoint.
- Receive files from Windows into the app's private Downloads/OmniLink folder.
- List and send stored files back to Windows.
- Set and request clipboard text while Android permits clipboard access.
- Screen sharing through Android MediaProjection with an optional media/game playback-audio stream. Android presents capture and audio permission prompts and displays an ongoing notification while sharing.

### Windows
- Automatic LAN discovery and saved device profiles.
- Group sending of clipboard text and files to all saved phones, with a separate PIN prompt for each device.
- Pairing challenge-response using HMAC-SHA256; the PIN itself is not transmitted directly.
- Device status dashboard.
- File transfer in both directions with streaming I/O (up to 1 GB per file).
- Clipboard transfer in both directions.
- Live screen and available media/game audio viewer for an Android-approved MediaProjection stream.
- Optional Explorer context menu integration through the included PowerShell scripts.

## Setup

1. Install the OmniLink APK on Android.
2. Open OmniLink, set a device name, and tap Start local connection.
3. Keep the phone and PC on the same private Wi-Fi network.
4. Run OmniLink.exe on Windows and choose Discover.
5. Select the phone, enter the six-digit PIN shown on Android, and connect.

To share the phone screen, open the Screen tab on Android and tap Start screen sharing. Approve Android's system confirmation. On Windows, open Screen share and click View phone screen.

Files received by Android are stored in the app-specific Downloads/OmniLink directory. Files can be browsed from Windows in File transfer and downloaded back to the PC.

## Windows Explorer menu

Extract the Windows release so OmniLink.exe and the scripts are in the same folder. Run install-explorer-menu.ps1 from PowerShell (current-user registry only). Right-click a file and choose Send to OmniLink. The app opens with that file queued; connect to the phone and it sends automatically. Run uninstall-explorer-menu.ps1 to remove the menu.

## Security and platform boundaries

- The six-digit PIN is used in a fresh HMAC-SHA256 challenge-response and is not sent directly.
- LAN data payloads are not encrypted in this build. Use a trusted private network only; do not forward TCP 43821 or UDP 43822 to the internet.
- Android clipboard access is restricted by Android versions and foreground state. Clipboard reads may be denied when OmniLink is not the foreground app.
- Screen capture and playback-audio capture are opt-in. Android requires MediaProjection consent and RECORD_AUDIO permission; applications can opt out of playback capture, so some audio will not be available. It stops when Android revokes the capture session.
- Bluetooth bootstrap/pairing and arbitrary Android system toggles are not included in this build. Group clipboard and file sending are supported for saved devices. Android does not permit ordinary apps to silently control protected system settings; these require platform-supported flows or special device-owner privileges.
- The local listener is tied to the app process. Keep OmniLink open during transfer/screen viewing; stop the server when finished.

## Build

GitHub Actions builds a debug APK and a self-contained Windows x64 release. Use the workflow artifacts for installation.
