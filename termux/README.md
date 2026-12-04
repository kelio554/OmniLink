# Pegasus Termux / MCP bridge

The Android app starts a small HTTP API on **127.0.0.1:43823**. It is loopback-only; the API is not exposed to other devices on the Wi-Fi network.

## First-time setup

1. Install the new Pegasus APK and open the app once.
2. Leave its device/network service running.
3. Open the app's **Settings** tab and choose **Open Accessibility settings**.
4. Enable the Pegasus accessibility service in Android Settings.
5. Open the **Screen** tab, choose **Share this phone screen**, and approve Android's screen-capture prompt.
6. In Termux, install the CLI link (the repository includes the script at `termux/pegasus`):

   ```sh
   mkdir -p "$HOME/.local/bin"
   chmod +x "$HOME/OmniLink/termux/pegasus"
   ln -sf "$HOME/OmniLink/termux/pegasus" "$HOME/.local/bin/pegasus"
   # Optional compatibility alias for older scripts:
   ln -sf "$HOME/OmniLink/termux/omnilink" "$HOME/.local/bin/omnilink"
   ```

7. Run `pegasus pair` and enter the six-digit PIN shown on the Pegasus home screen. The CLI stores a separate random 256-bit bearer token in `~/.config/omnilink/token` with owner-only permissions.

## Commands

```sh
pegasus health
pegasus pair
pegasus status
pegasus screen
pegasus tap 500 900
pegasus swipe 500 1500 500 500 --duration 400
pegasus type "search text"
pegasus key BACK
pegasus open com.android.chrome
pegasus open https://www.youtube.com --browser com.android.chrome
pegasus info
pegasus control VOLUME media 50
pegasus unpair
```

`pegasus screen` saves a JPEG at `~/OmniLink/termux/screen.jpg` by default. The file can be read by Desktop Commander so an AI agent can inspect the phone screen before choosing the next action.

## API routes

- `GET /health` — unpaired local health check.
- `POST /pair` — pair with the six-digit app PIN and receive the local bearer token.
- `GET /v1/status`, `GET /v1/info`, `GET /v1/screen`.
- `POST /v1/tap`, `/v1/swipe`, `/v1/type`, `/v1/key`, `/v1/open`, `/v1/control`.

All routes except `/health` and the first `/pair` require `Authorization: Bearer <token>`.

## Important Android limits

- Android requires the owner to enable Accessibility in Settings. It cannot be silently enabled by an app or a shell command.
- Screen capture requires the Android MediaProjection confirmation. Android may require a new approval after the capture session ends or the app process is restarted.
- Text entry uses Android's accessibility action for the currently focused editable field. Apps that block accessibility text actions may not accept it.
- Some secure, DRM, banking, or anti-cheat screens may block screenshots or gestures.
- The Termux API is bound to loopback only and protected by a random token after pairing. Do not change its bind address to `0.0.0.0` or forward port 43823 to the internet.
- The Android service must remain running. Disable battery optimization for Pegasus/Termux if the phone's vendor power manager terminates background services.
