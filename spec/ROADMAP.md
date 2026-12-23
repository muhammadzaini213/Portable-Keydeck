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

## v1.2.0

- Split the Android activity into smaller classes (#23).
- Tray icon, hide to tray and start with the computer (#24).
- Find the receiver on the network without rescanning the QR code (#25).
- H.264 screen stream with JPEG as the fallback (#26).
- Gamepad and audio on Windows and macOS (#27).

## v1.2.2

- Launcher icon follows the launcher's shape (#36).

## After v1.0

Ideas that are not planned into a milestone yet.
