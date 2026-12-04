# OmniLink local protocol (draft)
- Pairing: Bluetooth LE out-of-band discovery; user-confirmed pairing; exchange public-key fingerprints.
- Transport: direct LAN TCP with TLS 1.3; mDNS advertises a service only while the app is foreground/active.
- Authentication: per-device keypair and explicit trust; revoke pairing locally.
- Discovery fallback: QR/manual local address. Bluetooth is not required after pairing.
- Power: no continuous scanning; bounded discovery windows and reconnect only on network change/user activity.
- Commands: typed, versioned JSON control messages; bulk files use framed streaming with SHA-256 verification.
- Screen: WebRTC over LAN with explicit capture consent on each Android session.
- Clipboard: explicit user action and configurable receive policy.
- No cloud relay, telemetry, or inbound internet listener in the initial design.
