# OmniLink

OmniLink is a local-first Android + Windows companion. The Android app hosts a TCP service on the phone; the Windows app discovers it over UDP and connects directly over the same Wi-Fi network. There is no cloud relay.

## Implemented

### Android
- Device name, persistent six-digit pairing PIN and stable device ID.
- Start/stop local LAN foreground service (TCP 43821) and UDP discovery responder (43822); the service continues when the app is backgrounded and displays an ongoing Android notification.
- Battery, charging state, Android version and storage status endpoint.
- Receive files from Windows into the app's private Downloads/OmniLink folder.
- List and send stored files back to Windows.
- Set and request clipboard text while Android permits clipboard access.
- Screen sharing through Android MediaProjection with an optional media/game playback-audio stream. Android presents capture and audio permission prompts and displays an ongoing notification while sharing.

### Windows
- Automatic LAN discovery and saved device profiles.
- Group status refresh and group sending of clipboard text/files to saved phones, with a separate PIN prompt for each device.
- Custom per-device profile photos stored locally on Windows.
- Pairing challenge-response using HMAC-SHA256; the PIN itself is not transmitted directly.
- Device status dashboard.
- File transfer in both directions with streaming I/O (up to 1 GB per file).
- Clipboard transfer in both directions.
- Live screen and available media/game audio receiver for an Android-approved MediaProjection stream.
- Stream Windows playback audio to the Android phone over the LAN using its local audio output.
- Optional Explorer context menu integration through the included PowerShell scripts.

## Setup

1. Install the OmniLink APK on Android.
2. Open OmniLink, set a device name, and tap Start local connection.
3. Keep the phone and PC on the same private Wi-Fi network.
4. Run OmniLink.exe on Windows and choose Discover.
5. Select the phone, enter the six-digit PIN shown on Android, and connect.

To share the phone screen/audio, open the Screen tab on Android and tap Start screen sharing. Approve Android's system confirmation and audio permission. On Windows, open Screen share and click View phone screen. Use Stream PC audio to phone to play Windows output on Android.

Files received by Android are stored in the app-specific Downloads/OmniLink directory. Files can be browsed from Windows in File transfer and downloaded back to the PC.

## Windows Explorer menu

Extract the Windows release so OmniLink.exe and the scripts are in the same folder. Run install-explorer-menu.ps1 from PowerShell (current-user registry only). Right-click a file and choose Send to OmniLink. The app opens with that file queued; connect to the phone and it sends automatically. Run uninstall-explorer-menu.ps1 to remove the menu.

## Security and platform boundaries

- The six-digit PIN is used in a fresh HMAC-SHA256 challenge-response and is not sent directly; Android also rate-limits failed online attempts per source IP. Because the PIN has only six digits, a captured challenge/proof can still be brute-forced offline. This is not a production-grade trust model.
- LAN data payloads are not encrypted in this build. Use a trusted private network only; do not forward TCP 43821 or UDP 43822 to the internet.
- Android clipboard access is restricted by Android versions and foreground state. Clipboard reads may be denied when OmniLink is not the foreground app.
- Screen capture and Android playback-audio capture are opt-in. Android requires MediaProjection consent and RECORD_AUDIO permission; applications can opt out of playback capture, so some audio will not be available. Windows-to-Android playback sends the Windows loopback device format to the phone speaker. It stops when either endpoint closes the stream.
- Bluetooth LE bootstrap/automatic pairing and arbitrary Android system toggles are not included in this build. Group status, clipboard and file operations are available for saved devices. Android does not permit ordinary apps to silently control protected system settings; these require platform-supported flows or special device-owner privileges.
- The LAN listener runs as a connected-device foreground service and can remain active when the app is backgrounded. Android may still pause network access under some battery/doze policies; stop the server when finished.

## Build

Push a version tag such as v0.3.0 to trigger the release workflow. It builds the APK and self-contained Windows x64 ZIP, then attaches both files to a GitHub Release. Branch pushes also build debug artifacts through the CI workflows.
