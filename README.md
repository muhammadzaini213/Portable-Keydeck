<div align="left">

# KeyDeck

**Turn an Android phone into a PC keyboard, touchpad, screen, audio player, and gamepad.**

</div>

[![KeyDeck](https://img.shields.io/badge/KeyDeck-fed001?style=for-the-badge&logo=keyboard&logoColor=1a1a00)](#)
[![Android](https://img.shields.io/badge/Android-2d2d2d?style=for-the-badge&logo=android&logoColor=fed001)](#)
[![Python](https://img.shields.io/badge/Python-2d2d2d?style=for-the-badge&logo=python&logoColor=fed001)](#)
[![Tauri](https://img.shields.io/badge/Tauri-2d2d2d?style=for-the-badge&logo=tauri&logoColor=fed001)](#)
[![Bluetooth](https://img.shields.io/badge/Bluetooth-2d2d2d?style=for-the-badge&logo=bluetooth&logoColor=fed001)](#)
[![License](https://img.shields.io/badge/License-MIT-fed001?style=for-the-badge&logo=opensourceinitiative&logoColor=1a1a00)](LICENSE)

## Preview

<p align="center">
  <img src="docs/preview-phone.png" alt="KeyDeck Android app icon" width="48%">
  <img src="docs/preview-receiver.png" alt="KeyDeck desktop receiver icon" width="48%">
</p>

> Android app icon (left) and the Tauri desktop receiver icon (right) in the gold `#fed001` and dark `#2d2d2d` palette.

## Features

**Keyboard and touchpad:** JSON text messages over Wi-Fi WebSocket or Bluetooth RFCOMM feed `/dev/uinput` devices — KeyDeck Keyboard, KeyDeck Mouse, and absolute KeyDeck Touch.

**Screen stream and audio:** the PC sends JPEG frames and PCM audio to the phone — tap or drag the stream as an absolute pointer, or route all laptop audio to the phone only (PipeWire/PulseAudio).

**Gamepad mode:** the MHFU Pad layout is built into the same app — send button and analog state to a `KeyDeck Gamepad` uinput device, with a RetroArch autoconfig profile.

**Switch mid-session:** the GAMEPAD button in the header and the KEYDECK button on the gamepad layer swap modes without disconnecting — no reconnect, no lost session.

**Desktop receiver:** a Tauri 2 window starts `server.py` and shows the QR code, URL, Bluetooth name, and log — one binary for Linux, Windows, and macOS.

## Requirements

- Python 3.8+ on the PC, standard library only; OpenCV (`cv2`) is optional for the terminal QR code.
- Linux: write access to `/dev/uinput` (for example the `input` group or a udev rule).
- Android: Android 5.0+ (API 21+); build needs JDK (mise) and the Android SDK build-tools/platform.
- Optional: `ffmpeg` for screen capture and audio; PipeWire or PulseAudio tools for audio; `xrandr` + `cvt` for display fit.
- Tauri receiver: Rust/Cargo and WebKitGTK (`libwebkit2gtk-4.1-dev`) on Linux.

## Installation

```bash
# 1. Clone the repository and enter it
git clone https://github.com/Lambdasz/KeyDeck.git && cd KeyDeck

# 2. Start the PC server (creates the uinput devices)
python3 server.py --port 8090

# 3. Optional: protocol test without input devices
python3 server.py --dry-run --no-bluetooth

# 4. Build the Android APK (no Gradle)
cd android && ./build.sh && cd ..

# 5. Install and start the APK on a USB-connected phone
adb install -r android/KeyDeck.apk
adb shell am start -n id.keydeck.app/.MainActivity

# 6. Optional: install the RetroArch profile for KeyDeck Gamepad
bash scripts/keydeck-autoconfig.sh

# 7. Optional: build and install the Tauri desktop receiver
cd tauri/src-tauri && cargo build --release && cd ../..
bash scripts/keydeck-receiver-install.sh
```

> On Linux, grant `/dev/uinput` once with `sudo usermod -aG input "$USER"` and log out, or install a udev rule.
> On macOS, allow Accessibility and Screen Recording for the terminal or Python app.
> On Windows and macOS run `python server.py` or the Tauri receiver; Bluetooth, audio, and display fit are Linux only.

## Usage

```bash
# 1. Run the PC server with the default port 8090
python3 server.py

# 2. Stop the terminal QR code and use the pairing page instead
python3 server.py --no-qr

# 3. Disable Bluetooth and use Wi-Fi only
python3 server.py --no-bluetooth

# 4. Change the Bluetooth RFCOMM channel
python3 server.py --bt-channel 1

# 5. Launch the Android app straight to a server URL
adb shell am start -n id.keydeck.app/.MainActivity --es url http://PC_IP:8090
```

Open `http://127.0.0.1:8090/pair` for the QR code, `http://127.0.0.1:8090/` for the browser keyboard, or `http://127.0.0.1:8090/status` for JSON status.

**Connect the phone:** scan the QR code in the app, type the URL, or tap **Bluetooth · connect to paired PC** and pick the PC from the paired list. The app remembers the last transport.

**Bluetooth pairing (once):** start the server, pair the phone with the PC name shown in the banner, then choose that PC in the app. The server keeps the PC discoverable and auto-accepts the pairing request while it runs.

**Controls:**

- **Keyboard:** ABC / SYM layers, FN row (F1–F12), sticky CTRL/ALT/SHIFT/SUPER, arrows, TAB/CAPS/HOME/END/INS/DEL, auto-shift symbols, repeat on BKSP/DEL.
- **Top area:** **TOUCHPAD** / **SCREEN** swaps between the touchpad and the streamed PC screen; screen frames are sent only in SCREEN mode.
- **Screen stream:** tap = left click, drag = left drag, 2-finger tap = right click, 2-finger drag = scroll. **⛶** makes the stream fullscreen and follows phone rotation; **EXIT** or Back leaves.
- **Audio bar:** **AUDIO OFF / ON** streams PC audio to the phone; **OUT: LAPTOP+PHONE / PHONE ONLY** routes laptop audio to the phone only and restores it on exit or disconnect.
- **Display fit:** in fullscreen stream the phone sends its screen size and the PC switches to a matching xrandr mode (for example 1920x864) with no stretch or crop; restored on exit or disconnect.
- **Bottom navigation bar:** the app hides only the status bar; the phone navigation bar stays visible and its space is reserved.
- **Gamepad:** tap **GAMEPAD** in the header to open the gamepad; tap **KEYDECK** to return. **LAYOUT** edits the controls (drag to move, gold corner to resize), **RESET** restores defaults, **DONE** saves. The layout and last mode are saved on the phone.

> Switching to Gamepad stops the screen stream and audio for that moment; switching back to KeyDeck restarts them with the saved settings.
> The gamepad uses the MHFU Pad layout: left stick, D-pad, L/R, △ ○ × □, SELECT/START, COMBO (△○), and FF (hold Space for fast-forward).

## Platform support

| Feature | Linux | Windows | macOS |
| --- | --- | --- | --- |
| Keyboard + mouse input | uinput (`/dev/uinput`) | `SendInput` | Quartz (needs Accessibility) |
| Gamepad (`KeyDeck Gamepad`) | uinput | no | no |
| Screen stream | ffmpeg x11grab / Pillow | ffmpeg gdigrab / Pillow | Pillow ImageGrab (needs Screen Recording) |
| Wi-Fi WebSocket input | yes | yes | yes |
| Bluetooth RFCOMM | yes (BlueZ) | no (use Wi-Fi) | no (use Wi-Fi) |
| Audio stream + phone-only audio | PipeWire/PulseAudio | no | no |
| Display fit in fullscreen | xrandr | no | no |
| Tauri receiver window | yes | yes | yes |

## Protocol

WebSocket text frames on `/ws`, or JSON lines over Bluetooth RFCOMM channel 1.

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
| `reset` | release everything | — |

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

> Screen frames use 800 px / 8 fps over Wi-Fi and 360 px / 2 fps over Bluetooth; audio uses 16 kHz Wi-Fi and 8 kHz Bluetooth, 80 ms chunks. Both run only while a client asked for them.
> Gamepad mask bits: 0 Triangle, 1 Circle, 2 Cross, 3 Square, 4 L, 5 R, 6 Select, 7 Start, 8 Up, 9 Down, 10 Left, 11 Right, 12 Fast-forward (hold).

## Project structure

```text
keydeck/
├── server.py                  # Python server: uinput devices, WebSocket, BT, stream, audio
├── web/index.html             # Browser keyboard + touchpad
├── android/                   # Native Android app (Java, no Gradle, API 21+)
│   ├── src/id/keydeck/app/    # MainActivity, GamepadView, ScreenStreamView, TouchpadView, transports
│   ├── res/                   # Icon, strings, gold/dark theme
│   ├── build.sh               # Build APK with Android build-tools directly
│   └── AndroidManifest.xml
├── retroarch/udev/            # RetroArch udev autoconfig for KeyDeck Gamepad
├── scripts/                   # Install, start, receiver install, autoconfig helpers
├── tauri/                     # Tauri 2 desktop receiver (Rust, no npm)
│   ├── src-tauri/             # Rust source, icons, tauri.conf.json
│   └── ui/index.html          # Receiver window UI (gold/dark)
├── docs/                      # README preview images
├── LICENSE
└── README.md
```

## Notes

> KeyDeck works over Wi-Fi (WebSocket on port 8090) and Bluetooth (RFCOMM channel 1, newline-delimited JSON).
> The Android app targets API 21+ and uses native widgets, Canvas views, and bundled ZXing core only.
> The gamepad device name is `KeyDeck Gamepad` (vendor 7531, product 18244); keep it in sync with `retroarch/udev/KeyDeck Gamepad.cfg`.

## License

MIT — see [LICENSE](LICENSE).

## Privacy

KeyDeck runs on your own devices and local network. It sends input, screen frames, and audio only between the phone and the PC you connect to. No analytics, no accounts, no cloud.

## Connect

[![GitHub](https://img.shields.io/badge/GitHub-Lambdasz-fed001?style=for-the-badge&logo=github&logoColor=1a1a00)](https://github.com/Lambdasz)
