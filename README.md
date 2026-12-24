<div align="left">

# KeyDeck

**Turn an Android phone into a PC keyboard, touchpad, screen, audio player, and gamepad.**

</div>

[![KeyDeck](https://img.shields.io/badge/KeyDeck-fed001?style=for-the-badge&logo=keyboard&logoColor=1a1a00)](#)
[![Android](https://img.shields.io/badge/Android-2d2d2d?style=for-the-badge&logo=android&logoColor=fed001)](#)
[![Rust](https://img.shields.io/badge/Rust-2d2d2d?style=for-the-badge&logo=rust&logoColor=fed001)](#)
[![Tauri](https://img.shields.io/badge/Tauri-2d2d2d?style=for-the-badge&logo=tauri&logoColor=fed001)](#)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-fed001?style=for-the-badge&logo=opensourceinitiative&logoColor=1a1a00)](LICENSE)

## Preview

<p align="center">
  <img src="docs/preview-phone.png" alt="KeyDeck Android app icon" width="48%">
  <img src="docs/preview-receiver.png" alt="KeyDeck desktop receiver icon" width="48%">
</p>

> Android app icon (left) and the Tauri desktop receiver icon (right) in the gold `#fed001` and dark `#2d2d2d` palette.


## Features

**Keyboard and touchpad:** JSON text messages over a Wi-Fi WebSocket become real input on the PC — KeyDeck Keyboard, KeyDeck Mouse, and absolute KeyDeck Touch on Linux, `SendInput` on Windows, Quartz on macOS.

**Screen stream and audio:** the PC sends H.264 video (24 fps, decoded in hardware on the phone; JPEG frames when ffmpeg or the phone cannot do H.264) and PCM audio to the phone — tap or drag the stream as an absolute pointer, or route all laptop audio to the phone only (PipeWire/PulseAudio).

**DECK page:** a grid of 16 buttons you set up yourself — each one has a name, a colour and a key combo (Ctrl+C, Alt+Tab, Print Screen, volume, play/pause, …) a macro that presses keys, types text and waits, or an action that opens an app or runs a script on the PC. Keep a profile per use (coding, Krita, OBS, games) and share it as a file. It takes the place of the keyboard, so the PC screen or touchpad stays in view.

**Gamepad mode:** the MHFU Pad layout is built into the same app — send button and analog state to a `KeyDeck Gamepad` uinput device with a RetroArch autoconfig profile (Linux), a virtual Xbox 360 pad (Windows with ViGEmBus), or RetroArch's default keyboard keys (macOS, Windows without the driver).

**Switch mid-session:** the GAMEPAD button in the header and the KEYDECK button on the gamepad layer swap modes without disconnecting — no reconnect, no lost session.

**Tap feedback and languages:** optional click sound and vibration on key, button and gamepad presses (sound off and vibration on by default). Both apps speak English and Indonesian: on the phone pick **Follow phone**, **English** or **Bahasa Indonesia** in ⋮ settings; the receiver window follows the PC language and has an **EN | ID** switch at the top right.

**Desktop receiver:** one installer per platform with the server built in (Rust, in the same process) — no Python, no terminal. The window starts the server and shows the pairing QR code, URL, stream status, and log. A tray icon (Show, Start/Stop receiver, Quit) keeps it running: closing the window while the receiver runs hides it to the tray, and **Start with the computer** starts KeyDeck in the tray at login with the receiver on.

**Pairing safety and encryption:** the receiver keeps a random 128-bit pairing token and puts it in the QR code and URL; scan once, and the phone reconnects after restarts and finds the PC again when its IP address changes (LAN discovery that never sends the token). **New pairing code** unpairs every phone. The token never goes over the network: the phone and the receiver prove to each other that they hold it, then encrypt and authenticate everything — keys, clicks, screen and audio — with AES-256-GCM and fresh keys per session. Devices without the token are rejected, and a modified or replayed frame ends the session. One phone at a time: while it is connected, a second one is refused until the first disconnects (a phone that leaves the network without closing is dropped after 15 s). The pairing page and QR are served to the PC only, and `/status` never exposes the token.

## Download

Get the latest build from [**GitHub Releases**](https://github.com/muhammadzaini213/Portable-Keydeck/releases/latest):

| Device | File |
| --- | --- |
| Android 5.0+ | `KeyDeck.apk` |
| Windows | `KeyDeck_x.y.z_x64-setup.exe` or `KeyDeck_x.y.z_x64_en-US.msi` |
| macOS (Apple Silicon) | `KeyDeck_x.y.z_aarch64.dmg` |
| macOS (Intel) | `KeyDeck_x.y.z_x64.dmg` |
| Linux | `KeyDeck_x.y.z_amd64.deb` (Debian, Ubuntu, Mint) or `KeyDeck-x.y.z-1.x86_64.rpm` (Fedora, openSUSE) |
| RetroArch (optional) | `KeyDeck-Gamepad-RetroArch.cfg` |

> The builds are not code-signed yet. Windows SmartScreen: **More info → Run anyway**. macOS: right-click the app → **Open**. Android: allow installing from this source when asked.

## Getting started

1. Install the receiver on the PC and `KeyDeck.apk` on the phone.
2. Open **KeyDeck** on the PC and press **Start receiver**; the window shows a QR code with the current pairing token.
3. Open KeyDeck on the phone and scan the QR code (or paste the full URL with the `?t=` token shown under it).

The phone and the PC must be on the same Wi-Fi network (USB tethering works too).

**Per-platform setup (once):**

- **Linux:** the receiver needs write access to `/dev/uinput`: `sudo usermod -aG input "$USER"`, then log out and back in (or install a udev rule).
- **Windows:** allow KeyDeck through the firewall when Windows asks (port 8090).
- **Windows gamepad (optional):** install the [ViGEmBus](https://github.com/nefarius/ViGEmBus/releases) driver and restart the receiver for a virtual Xbox 360 pad; without it the gamepad presses keyboard keys.
- **macOS:** allow **Accessibility** (input), **System Audio Recording** (audio) and **Screen Recording** (screen stream) for KeyDeck in System Settings → Privacy & Security.
- **Linux tray:** the tray icon uses `libayatana-appindicator3` or `libappindicator3` (installed with the `.deb` and `.rpm`); GNOME shows it with the AppIndicator extension. Without a tray the window stays the only way in and closing it quits.
- **Optional:** install `ffmpeg` for a faster screen stream (H.264 at 24 fps when ffmpeg has an H.264 encoder) and for audio (without it the receiver captures the screen natively); PipeWire or PulseAudio tools for audio; `xrandr` + `cvt` for display fit (Linux).

**RetroArch gamepad (optional):** copy `KeyDeck-Gamepad-RetroArch.cfg` from the release into `~/.config/retroarch/autoconfig/udev/` (or run `bash scripts/keydeck-autoconfig.sh` from a checkout).

## Controls

- **Keyboard:** ABC / SYM layers, FN row (F1–F12), sticky CTRL/ALT/SHIFT/SUPER, arrows, TAB/CAPS/HOME/END/INS/DEL, auto-shift symbols, repeat on BKSP/DEL.
- **Header:** connection status, **SCREEN** (shows the PC screen in the top area, gold while on; tap again for the touchpad), **DECK** (combo buttons instead of the keyboard, gold while on), **GAMEPAD**, **⋮** settings and **PAIR**. Screen frames are sent only while SCREEN is on.
- **Touchpad (SCREEN off):** drag = move the pointer, tap = left click, two taps = double click, tap then touch and drag = drag with the left button held, 2-finger tap = right click, 2-finger drag = scroll. The content follows your fingers; untick **Natural scrolling** in ⋮ settings for the opposite direction (also for the screen stream).
- **DECK:** hold an empty slot to add a button: name, colour, and the keys, picked on the KeyDeck keyboard. A button holds its keys while you touch it. **LAYOUT** moves (drag) and edits (tap) buttons, **RESET** brings back the profile's default ones, **DONE** closes. Buttons are saved on the phone.
- **Macros (DECK):** pick **Macro** in the button editor and add steps: **+ Keys**, **+ Text** (US keyboard layout) and **+ Wait**. Touching any button stops a running macro.
- **PC actions (DECK):** in the KeyDeck window on the PC, add a name and a command under **Actions on this PC** (for example `xdg-open https://example.org`, `start notepad` on Windows, `open -a Safari` on macOS), test it with **Try**, and tick **Let the phone start these**. Then pick **PC action** in the button editor on the phone. It is off and empty until you do this; the phone only sends the ID of an entry and never sees or sends a command.
- **Profiles (DECK):** tap the profile name to switch. **MANAGE** adds one (empty, or ready-made for general use, coding, Krita, OBS and games), renames, deletes, exports to a file and imports. Import only files you trust: a macro can type anything on your PC. The OBS set needs the same hotkeys set in OBS.
- **Settings (⋮):** click sound, vibration, touchpad sensitivity and language (**Follow phone** / **English** / **Bahasa Indonesia**; applies at once and reconnects). Also on the scan screen, top right.
- **Screen stream:** tap = left click, drag = left drag, 2-finger tap = right click, 2-finger drag = scroll. **FULL** makes the stream fullscreen and follows phone rotation; **EXIT** or Back leaves. ⋮ settings → **Screen stream** picks **Smooth (H.264)** or **Compatible (JPEG)**.
- **Audio bar:** **AUDIO OFF / ON** streams PC audio to the phone; **OUT: LAPTOP+PHONE / PHONE ONLY** routes laptop audio to the phone only and restores it on exit or disconnect.
- **Display fit:** in fullscreen stream the phone sends its screen size and the PC switches to a matching xrandr mode (for example 1920x864, or 672x1200 with the phone upright; widths come in steps of 8) with no stretch or crop. The original mode is restored and the added mode removed on exit, disconnect or Stop.
- **Bottom navigation bar:** the app hides only the status bar; the phone navigation bar stays visible and its space is reserved.
- **Gamepad:** tap **GAMEPAD** in the header to open the gamepad; tap **KEYDECK** to return. **LAYOUT** edits the controls (drag to move, gold corner to resize), **RESET** restores defaults, **DONE** saves. The layout and last mode are saved on the phone.

> Switching to Gamepad stops the screen stream and audio for that moment; switching back to KeyDeck restarts them with the saved settings.
> The gamepad uses the MHFU Pad layout: left stick, D-pad, L/R, △ ○ × □, SELECT/START, COMBO (△○), and FF (hold Space for fast-forward).

## Platform support

| Feature | Linux | Windows | macOS |
| --- | --- | --- | --- |
| Keyboard + mouse input | uinput (`/dev/uinput`) | `SendInput` | Quartz (needs Accessibility) |
| Print Screen and media keys (DECK) | yes | yes | Print Screen as F13, volume and mute; no play/pause, next, previous |
| Gamepad | uinput (`KeyDeck Gamepad`) | Xbox 360 pad with the [ViGEmBus](https://github.com/nefarius/ViGEmBus/releases) driver, else keyboard keys | keyboard keys |
| Screen stream | ffmpeg x11grab / native X11 | ffmpeg gdigrab / native GDI | ffmpeg avfoundation / native CoreGraphics (needs Screen Recording) |
| H.264 stream (smooth, 24 fps) | ffmpeg libx264 | ffmpeg libx264 / Media Foundation | ffmpeg libx264 / VideoToolbox |
| Wi-Fi WebSocket input | yes | yes | yes |
| Audio stream | PipeWire/PulseAudio (needs `ffmpeg`) | WASAPI loopback | CoreAudio tap (macOS 14.6+, needs System Audio Recording) |
| Phone-only audio | PipeWire/PulseAudio | no | no |
| Display fit in fullscreen | xrandr | no | no |
| Tauri receiver window, tray, start at login | yes | yes | yes |

## Protocol

WebSocket on `/ws`. The token is the 32-character hex value in the pairing URL (`http://host:8090/?t=<token>`); it stays the same until **New pairing code** is pressed and is never sent; paired phones find a moved receiver with a UDP discovery request on the same port. After the upgrade the receiver sends a nonce, the phone answers with an HMAC-SHA256 proof over both nonces, and the receiver proves itself back; both then derive one AES-256-GCM key per direction with HKDF. Every message below is one JSON object, encrypted in one binary frame; plain text frames close the connection. The full handshake is in [spec/protocol.md](spec/protocol.md). `/status` reports the base URL without the token, and the pairing page (`/`, `/pair`, `/qr.png`) answers loopback requests only.

> Phone app and receiver must both be v1.1.0 or newer: older apps sent the token in the URL and get HTTP 426 (“update the KeyDeck app”); a new app shows “update KeyDeck on the PC” for an older receiver.

| Type | Content | Fields |
| --- | --- | --- |
| `k` | key down / up | `c`: Linux key code, `d`: `1` down, `0` up |
| `m` | relative mouse move | `x`, `y`: movement delta |
| `b` | mouse button | `k`: `l`, `r`, or `m`; `d`: `1` down, `0` up |
| `w` | vertical wheel | `y`: wheel steps, positive = up |
| `p` | absolute pointer | `x`, `y`: `0..1`; optional `d`: `1` press, `0` release |
| `s` | screen stream | `on`: `1` start, `0` stop |
| `au` | audio stream | `on`: `1` start, `0` stop |
| `ao` | phone-only audio | `phone`: `1` phone only, `0` normal |
| `v` | display fit | `w`, `h`: phone size in px; `0, 0` restores |
| `g` | gamepad state | `m`: button mask, `x`, `y`: stick `-1..1` |
| `al` | list the PC actions, now and after every change | — |
| `x` | start a PC action | `i`: its ID; nothing else is read |
| `reset` | release everything | — |

Decrypted messages look like this:

```json
{"t":"k","c":30,"d":1}
{"t":"p","x":0.5,"y":0.25,"d":1}
{"t":"g","m":260,"x":0.25,"y":-0.75}
{"t":"s","on":1}
{"t":"reset"}
```

Server to phone messages:

```json
{"t":"f","w":800,"h":500,"d":"<base64 jpeg>"}
{"t":"a","r":16000,"d":"<base64 pcm16le mono>"}
```

> Screen frames are 800 px wide at 8 fps; audio is 16 kHz mono PCM16 in 80 ms chunks. Both run only while a client asked for them.
> Gamepad mask bits: 0 Triangle, 1 Circle, 2 Cross, 3 Square, 4 L, 5 R, 6 Select, 7 Start, 8 Up, 9 Down, 10 Left, 11 Right, 12 Fast-forward (hold).

## Build from source

Only needed to develop KeyDeck; users should take the files from Releases.

```bash
# 1. Clone the repository
git clone https://github.com/muhammadzaini213/Portable-Keydeck.git && cd Portable-Keydeck

# 2. Build the Android APK (no Gradle; JDK + Android SDK build-tools/platform 34)
cd android && ./build.sh && cd ..

# 3. Run the desktop receiver in dev mode (Rust + WebKitGTK on Linux)
cd tauri/src-tauri && cargo run

# 4. Server tests, and a headless server for protocol testing
cargo test -p keydeck-server
cargo run -p keydeck-server -- --dry-run      # no input devices
```

The server is a Rust library (`tauri/src-tauri/server`) that the receiver runs in-process. The headless `keydeck-server` binary is for development and tests only and takes `--port`, `--bind`, `--no-qr`, `--dry-run`, `--event-log FILE`, `--actions FILE` and `--exit-on-stdin-close`. Status JSON is at `http://127.0.0.1:8090/status` (no token), and the pairing page with the token QR is at `/pair` on localhost only.

`tests/protocol/` replays a message sequence against the server and compares the input events with the ones the original Python server produced (`expected-events.txt`); `parity.py` re-runs that comparison live against the old `server.py` from git history.

## Releases

Versions follow `vMAJOR.MINOR.PATCH+BUILD_COUNT` (for example `v1.1.0+30`). The [`VERSION`](VERSION) file at the root is the single source of truth: [`scripts/version.py`](scripts/version.py) writes it into `tauri.conf.json`, both `Cargo.toml` files, `Cargo.lock` and the Android manifest (`versionName` = `X.Y.Z`, `versionCode` = `BUILD_COUNT`, which only goes up, so every APK installs as an update). Every merged pull request bumps it; see [CONTRIBUTING.md](CONTRIBUTING.md#versions).

```bash
python3 scripts/version.py show         # 1.1.0+30
python3 scripts/version.py bump build   # 1.1.0+30 -> 1.1.0+31, syncs every manifest
python3 scripts/version.py check        # fails if a manifest disagrees with VERSION
```

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs `version.py check`, the server tests and every build:

- **Pull request or push to `main`:** build only; the files stay as workflow artifacts.
- **Tag `vX.Y.Z+N`:** builds and publishes one GitHub release with that name, marked latest. The tag must equal `v` + `VERSION`.

A release is made when a milestone is done (or a patch is merged):

```bash
T=$(python3 scripts/version.py tag)
git tag -a "$T" -m "$T" && git push origin "$T"
```

**APK signing key.** Every release must be signed with the same key, or Android refuses to install it as an update. Create the release keystore once, keep a backup of it and its password somewhere safe, and store it in the repository secrets:

```bash
keytool -genkeypair -keystore keydeck-release.keystore -alias keydeck -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 keydeck-release.keystore | gh secret set ANDROID_KEYSTORE_BASE64
gh secret set ANDROID_KEYSTORE_PASSWORD   # the password you chose
gh secret set ANDROID_KEY_ALIAS --body keydeck
```

A tag build fails when `ANDROID_KEYSTORE_BASE64` is missing; pull requests and `main` fall back to a throwaway key. A tag build also checks that the APK carries the release certificate (SHA-256 `003561f2d8eb2b01ae42abc7d3a6e6defe19756fe18bf9cd9e54c3fa7666e6ec`); you can compare it with `apksigner verify --print-certs KeyDeck.apk`. Locally, `android/build.sh` reads the same `ANDROID_KEYSTORE_PASSWORD` / `ANDROID_KEY_ALIAS` / `ANDROID_KEY_PASSWORD` variables (defaults `android` / `keydeck`) and uses `android/debug.keystore`.

## Project structure

```text
Portable-Keydeck/
├── android/                   # Native Android app (Java, no Gradle, API 21+)
│   ├── src/id/keydeck/app/    # MainActivity (screens), KeyboardPanel, ComboPanel (DECK), GamepadView, ScreenStreamView, transports
│   ├── res/                   # Icon, strings, gold/dark theme
│   ├── build.sh               # Build APK with Android build-tools directly
│   └── AndroidManifest.xml
├── tauri/                     # Tauri 2 desktop receiver (Rust, no npm)
│   ├── src-tauri/             # Receiver app: Rust source, icons, tauri.conf.json
│   │   └── server/            # KeyDeck server: WebSocket, input backends, stream, audio, display fit
│   └── ui/index.html          # Receiver window UI (gold/dark)
├── retroarch/udev/            # RetroArch udev autoconfig for KeyDeck Gamepad
├── scripts/                   # version.py, labels.sh, RetroArch profile installer
├── spec/                      # Specification: protocol, pairing, subsystems, roadmap
├── tests/protocol/            # Protocol replay messages, expected events, parity script
├── docs/                      # README preview images
├── .github/                   # Build and release pipeline, issue and PR templates
├── CONTRIBUTING.md, CODE_OF_CONDUCT.md, SECURITY.md
├── VERSION                    # Current version (X.Y.Z+BUILD_COUNT)
├── LICENSE
└── README.md
```

## Notes

> KeyDeck works over Wi-Fi (WebSocket on port 8090).
> The Android app targets API 21+ and uses native widgets, Canvas views, and bundled ZXing core only.
> The gamepad device name is `KeyDeck Gamepad` (vendor 7531, product 18244); keep it in sync with `retroarch/udev/KeyDeck Gamepad.cfg`.

## License

GPL-3.0-or-later — see [LICENSE](LICENSE).

## Privacy

KeyDeck runs on your own devices and local network. It sends input, screen frames, and audio only between the phone and the PC you connect to. No analytics, no accounts, no cloud.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) and the [Code of Conduct](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md).

## Connect

[![GitHub](https://img.shields.io/badge/GitHub-Muhammad%20Zaini-fed001?style=for-the-badge&logo=github&logoColor=1a1a00)](https://github.com/muhammadzaini213)
