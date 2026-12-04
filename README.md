# Pegasus

Pegasus is an Android screen-control bridge built for AI agents. An agent can inspect the phone screen, then tap, swipe, type, navigate, and invoke supported device controls through the Termux CLI or MCP-connected Desktop Commander. A Windows companion can also discover paired devices and exchange files over a private LAN. There is no cloud relay.

## Current cross-device support

| Source → destination | Status and supported operations |
|---|---|
| Android → Android | Auto-discovery, PIN-paired device reconnect, status, clipboard, file, screen/audio streaming |
| Android → Windows | Auto-discovery, PIN-paired reconnect, status, clipboard, file, Windows screen/audio receive |
| Windows → Android | Discovery, status, clipboard, file send/download, Android screen receive, PC audio stream to phone |
| Windows → Windows | Auto-discovery, saved secure PIN, status, clipboard, file send/download, screen and audio streaming |

Every destination must have Pegasus running and its local peer service enabled. Android starts its peer service when the app opens. Windows starts its peer listener when the app opens. Both apps search automatically at startup; a manual search also rechecks saved peers and automatically reconnects to trusted devices. Devices should be on the same private LAN and client isolation must be disabled on the Wi-Fi access point.

## Android

- Thai-first dashboard, device name, stable device ID and six-digit pairing PIN.
- TCP peer endpoint on port 43821 and UDP discovery responder on port 43822, running as a foreground service.
- Search for other Pegasus devices on the local network; automatically reconnect to every previously paired device, refreshing its IP by stable device ID when available.
- Automatic discovery/reconnection runs on app launch and every 30 seconds while the app remains open.
- Automatically starts its incoming service and searches for peers on app launch; manually searching also reconnects to saved peers.
- Add multiple peers for clipboard broadcast; saved peer entries persist across app restarts and are encrypted with Android Keystore.
- Send files to one or multiple saved peers using streamed transfer (up to 1 GB; avoids loading the entire file into memory).
- Receive and play remote Android/Windows screen and optional audio streams from paired peers.
- Receive files from connected Windows clients into the app-specific Downloads/Pegasus folder.
- Battery, charging state, Android version and storage status endpoint.
- Clipboard send/request, subject to Android clipboard access restrictions.
- Screen sharing through Android MediaProjection with optional playback audio capture. Capture is opt-in and requires Android permission prompts.


## Termux / ChatGPT phone control

The Android build includes a loopback-only Termux bridge on `127.0.0.1:43823`. It lets a Termux CLI request screenshots and send taps, swipes, focused-field text, navigation keys, app launches, and supported device controls. See [termux/README.md](termux/README.md) for setup and commands.

The first setup requires the phone owner to enable Pegasus Accessibility in Android Settings and approve a MediaProjection screen-capture session. Pair Termux once with the six-digit PIN shown in Pegasus; subsequent calls use a random 256-bit local token. The HTTP API is bound only to loopback and is not available over the Wi-Fi LAN.

When Desktop Commander is connected to the same Termux environment, it can execute the `pegasus` command, read the saved screen image, and send the next action through Termux. Android permission prompts, secure screens, and apps that block accessibility actions still require or enforce the normal Android restrictions.

## Windows

- Thai-first WPF dashboard; starts a TCP peer listener and UDP discovery responder when the app opens.
- Displays a six-digit PIN for other devices to connect to this PC.
- Automatically discovers peers at startup and on demand, then reconnects to saved devices.
- Uses a persistent host PIN and encrypts saved peer PINs with Windows DPAPI.
- Multiple saved peers, selectable multi-device groups, group status refresh, group clipboard/file sending, and group system commands.
- Peer host supports status, clipboard, file upload, file listing and file download.
- Two-way clipboard and file transfer with Android.
- Remote system status and supported controls (volume, Wi-Fi, lock/sleep, settings launch and sounds); Android-only controls are shown as unavailable on Windows.
- Per-device local display aliases and profile pictures; multi-select groups for clipboard, file and supported control actions.
- Live receiver for Android-approved screen and available playback-audio streams.
- Remote Android screen interaction through the owner's enabled AccessibilityService: tap, swipe, type into the focused field, navigation actions, and open apps/URLs.
- Stream Windows playback audio to Android or another Windows device.
- Share the Windows desktop screen with Android or another Windows device.
- Optional Windows Explorer context menu integration through the included PowerShell scripts.

Windows desktop screen and playback-audio streaming are supported to Android and Windows peers. Android screen capture remains subject to Android MediaProjection approval and playback-capture restrictions.

## Setup

1. Install Pegasus on each Android phone and open the app.
2. Android starts its incoming peer service automatically. You can stop it from the main dashboard.
3. Open Pegasus.exe on Windows. Its peer listener and automatic discovery start automatically and show the PC's persistent PIN.
4. Keep all devices on the same private Wi-Fi/LAN.
5. Both platforms search automatically. Search manually to refresh the list. For a new device, select it and enter its PIN once; paired devices reconnect automatically on later launches.
6. Use the file/clipboard controls to transfer data.

For Android screen sharing, start sharing on the phone and approve Android's MediaProjection prompt. On Windows, open the screen tab and choose View phone screen. To send PC audio to Android, use the Windows audio streaming control.

Files received by Android are stored in the app-specific Downloads/Pegasus folder. Files received by Windows are stored in Documents/Pegasus.

## Security and platform boundaries

- Wi-Fi pairing uses a fresh HMAC-SHA256 challenge-response; the PIN is not sent directly over TCP. BLE bootstrap exposes the Wi-Fi endpoint only through an encrypted Bluetooth GATT characteristic that requires a bonded link. Windows stores peer PINs and its host PIN using DPAPI; Android encrypts its peer list using Android Keystore.
- The PIN is six digits and captured challenge/proof data can still be brute-forced offline. This is not a production-grade trust model.
- After the PIN challenge-response, TCP payloads are encrypted and authenticated with AES-256-GCM using independent client-to-server and server-to-client keys derived from the PIN and a fresh server nonce.
- Discovery metadata (device name and ID) is broadcast on the local network. Do not forward TCP 43821 or UDP 43822 to the internet. A six-digit first-pair PIN is not a high-entropy credential; do not reuse it elsewhere.
- All devices must be updated to this encrypted-transport release; older releases use a different protocol and cannot connect to this release.
- Android automatically searches on app launch and retries discovery/reconnection every 30 seconds while the app is open. Windows does the same while its app is open.
- Android clipboard reads can be denied when Pegasus is not foregrounded; clipboard access is user initiated, not silently monitored.
- Screen capture and Android playback-audio capture require explicit user permission; some apps can opt out of playback capture.
- Bluetooth LE bootstrap pairing is currently supported between Android devices for a two-minute owner-initiated window. The GATT PIN characteristic requires an encrypted, bonded Bluetooth link; Android may show its normal system Bluetooth pairing confirmation. After the BLE handoff, the peer is verified and all normal traffic continues over the encrypted Wi-Fi transport. Windows discovery currently uses UDP on the local Wi-Fi network and still requires the six-digit PIN for first pairing; Windows BLE bootstrap is not implemented yet.
- File transfers are streamed and limited to 1 GB per file. The receiving device needs enough free storage.
- Screen/audio sharing is user initiated. Windows can host desktop capture and audio output; Android can receive a remote screen and send permitted screen/audio capture. Android MediaProjection and microphone/playback permissions remain controlled by Android.

## Build

Push a version tag such as `v0.5.0-beta.1` to trigger the release workflow. It builds the Android APK and self-contained Windows x64 ZIP and attaches both to a GitHub Release. Branch pushes run the platform build workflows.
