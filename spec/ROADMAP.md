# Roadmap

One section per milestone. Every item has an issue in that milestone; an item is done when its issue is closed.

## v1.0.0 (released)

Keyboard, touchpad, screen stream, audio, gamepad and display fit over Wi-Fi; Rust server inside the Tauri receiver; per-session pairing token (#9).

## v1.1.0 (released)

- Align the repo with the project workflow: `VERSION`, tag-only releases, `spec/`, issue and PR templates (#11).
- One phone per session and a cap on open connections (#13).
- Strict Content-Security-Policy in the receiver window (#14).
- Sign every APK with the same key from CI secrets (#15).
- Encrypt and authenticate all phone-PC traffic (#16).

## v1.2.0 (released)

- Split the Android activity into smaller classes (#23).
- Tray icon, hide to tray and start with the computer (#24).
- Find the receiver on the network without rescanning the QR code (#25).
- H.264 screen stream with JPEG as the fallback (#26).
- Gamepad and audio on Windows and macOS (#27).

## v1.2.2 (released)

- Launcher icon follows the launcher's shape (#36).

## v1.3.0 (released)

- DECK page: a grid of buttons with a name, a colour and a key combo, set up on the phone (#38).
- Tap and drag on the touchpad (#42).

## v1.4.0 (released)

- Macros and profiles for the DECK page: steps in order with delays, a set of buttons per use, export and import (#39).

## v1.5.0 (released)

- DECK buttons that open apps or run scripts on the PC (#40). Actions are registered in the receiver; the phone only sends an ID from that list and can never send a command. Off and empty by default.

## v1.5.1 (released)

- APK signed with a permanent release key, so later versions install as an update (#46).

## v1.5.2

- Two-finger scrolling follows the fingers, with a setting for the old direction (#48).

## After v1.0

Ideas that are not planned into a milestone yet.
