# Pegasus LAN protocol — implementation 0.3

## Transport

- TCP command/file/screen stream: port 43821.
- UDP device discovery: port 43822.
- Both ports are used only on the phone's local network while the Android server is running.
- UTF-8 line framing uses LF. Binary data is sent immediately after its length header.
- Protocol revision advertised by UDP discovery: 1.

## Discovery

Windows sends the UTF-8 datagram:

    OMNILINK_DISCOVER

Android replies to the sender with:

    OMNILINK|1|43821|<device-id>|<base64url-device-name>

The PIN is never included in discovery.

## Authentication

1. Windows opens TCP and reads CHALLENGE|<base64url-nonce>.
2. Windows calculates HMAC-SHA256 using the UTF-8 six-digit PIN as key and nonce bytes as data.
3. Windows sends AUTH|<base64url-hmac>.
4. Android replies OK|AUTH or ERR|Authentication failed.

A new random 24-byte nonce is generated for every TCP connection. This prevents sending the PIN directly and blocks simple proof replay. It does not encrypt later traffic and the short PIN is not a replacement for a certificate-backed secure channel.

## Commands

Each connection handles one command after authentication.

- PING → OK|PONG
- STATUS → OK|STATUS|<name-b64>|<battery-percent>|<free-MB>|<total-MB>|<charging-boolean>|<sdk>|<ip>
- CLIP then <utf8-byte-length> then UTF-8 bytes → OK|CLIP
- GETCLIP → OK|CLIP|<utf8-byte-length> followed by UTF-8 bytes
- LISTFILES → OK|LIST|<count>, followed by <name-b64>|<size>|<modified-ms> per file
- FILE then <filename>|<size> then exactly that many bytes → OK|FILE|<name-b64>
- GETFILE|<name-b64> → OK|FILE|<size>|<name-b64> then exactly that many bytes
- SCREEN → OK|SCREEN, then repeated packets: one type byte (V for video or A for audio), 4-byte big-endian payload length, and payload bytes. Video payloads are JPEG images. Android audio payloads are 44.1 kHz, stereo, signed PCM16. Audio packets are attempted only when RECORD_AUDIO permission is granted and the source application allows playback capture.
- AUDIO_IN|<sample-rate>|<channels>|<bits> → OK|AUDIO_IN, then repeated 4-byte big-endian length + PCM16 or IEEE float32 audio data. Closing the TCP stream stops playback on Android.

The maximum supported file size is 1 GiB. Clipboard payloads are limited to 1 MB.

## Platform constraints

- Clipboard retrieval is subject to Android foreground and clipboard privacy rules.
- Screen capture requires an Android MediaProjection consent prompt and runs in a foreground service with an ongoing notification.
- Screen capture sends JPEG frames. On Android 10+ it also attempts to capture media/game playback audio, which is subject to RECORD_AUDIO consent and the source app playback-capture policy. Windows can stream its default playback output to Android using AUDIO_IN.
- Bluetooth LE bootstrap is used only for first-pair endpoint handoff; its GATT characteristic requires an encrypted bonded Bluetooth link. Normal commands and file/screen/audio streams continue over the AES-256-GCM authenticated TCP transport. Group status, clipboard and file operations are available in the Windows app. Protected Android system controls remain subject to Android permissions and OS restrictions.
