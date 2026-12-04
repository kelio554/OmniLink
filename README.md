# OmniLink

OmniLink is a local-network device sharing app for Android and Windows. Both platforms can host a peer endpoint and connect to another OmniLink device over the same private Wi-Fi/LAN. There is no cloud relay.

## Current cross-device support

| Source → destination | Status and supported operations |
|---|---|
| Android → Android | Device discovery, PIN-authenticated connection, status check, clipboard send, file send |
| Android → Windows | Device discovery, PIN-authenticated connection, status check, clipboard send, file send |
| Windows → Android | Discovery, status, clipboard, file send/download, Android screen receive, PC audio stream to phone |
| Windows → Windows | Discovery, status, clipboard, file send/download |

Every destination must have OmniLink running and its local peer service enabled. Android must have **Start connection** enabled. Windows starts its peer listener when the app opens. Devices should be on the same private LAN and client isolation must be disabled on the Wi-Fi access point.

## Android

- Thai-first dashboard, device name, stable device ID and six-digit pairing PIN.
- TCP peer endpoint on port 43821 and UDP discovery responder on port 43822, running as a foreground service.
- Search for other OmniLink devices on the local network; connect using discovered IP and the destination's PIN, or enter IP manually.
- Add multiple peers for clipboard broadcast during the current app session.
- Send a file to the currently selected peer (up to 64 MB in this build).
- Receive files from connected Windows clients into the app-specific Downloads/OmniLink folder.
- Battery, charging state, Android version and storage status endpoint.
- Clipboard send/request, subject to Android clipboard access restrictions.
- Screen sharing through Android MediaProjection with optional playback audio capture. Capture is opt-in and requires Android permission prompts.

Android's saved peer list is currently session-only and is cleared when the app process is restarted.

## Windows

- Thai-first WPF dashboard; starts a TCP peer listener and UDP discovery responder when the app opens.
- Displays a six-digit PIN for other devices to connect to this PC.
- Discovers Android and Windows OmniLink peers and saves device profiles locally.
- Multiple saved peers, group status refresh, and group clipboard/file sending.
- Peer host supports status, clipboard, file upload, file listing and file download.
- Two-way clipboard and file transfer with Android.
- Live receiver for Android-approved screen and available playback-audio streams.
- Stream Windows playback audio to Android.
- Optional Windows Explorer context menu integration through the included PowerShell scripts.

Windows peer-to-peer screen/audio streaming is not implemented yet; those media features currently target Android.

## Setup

1. Install OmniLink on each Android phone and open the app.
2. On Android devices that should accept incoming connections, tap **เริ่มการเชื่อมต่อ**.
3. Open OmniLink.exe on Windows. Its peer listener starts automatically and shows the PC's PIN.
4. Keep all devices on the same private Wi-Fi/LAN.
5. Use **ค้นหาอุปกรณ์** to discover peers, select one, and enter that peer's PIN. Android can also add multiple peers and send clipboard text to all of them.
6. Use the file/clipboard controls to transfer data.

For Android screen sharing, start sharing on the phone and approve Android's MediaProjection prompt. On Windows, open the screen tab and choose View phone screen. To send PC audio to Android, use the Windows audio streaming control.

Files received by Android are stored in the app-specific Downloads/OmniLink folder. Files received by Windows are stored in Documents/OmniLink.

## Security and platform boundaries

- Pairing uses a fresh HMAC-SHA256 challenge-response; the PIN is not sent directly.
- The PIN is six digits and captured challenge/proof data can still be brute-forced offline. This is not a production-grade trust model.
- LAN payloads are not encrypted in this build. Use a trusted private network only; do not forward TCP 43821 or UDP 43822 to the internet.
- Android clipboard reads can be denied when OmniLink is not foregrounded.
- Screen capture and Android playback-audio capture require explicit user permission; some apps can opt out of playback capture.
- Bluetooth LE bootstrap/automatic pairing and remote toggles for protected Android system settings are not implemented.
- Android peer entries are not yet persisted across app restarts.
- Large Android-originated files are currently limited to 64 MB. Windows-originated file transfers are streamed and support up to 1 GB.
- Android and Windows media streaming is not yet symmetric; screen/audio receive on Windows currently works with Android as the source.

## Build

Push a version tag such as `v0.4.0` to trigger the release workflow. It builds the Android APK and self-contained Windows x64 ZIP and attaches both to a GitHub Release. Branch pushes run the platform build workflows.
