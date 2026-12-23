# KeyDeck specification

This folder describes what KeyDeck does, so that a change to the behaviour and to its description land in the same pull request. The README is the user-facing summary; the files here are the reference for contributors.

| File | Covers |
| --- | --- |
| [protocol.md](protocol.md) | HTTP endpoints, WebSocket framing, phone → PC and PC → phone messages |
| [pairing.md](pairing.md) | Pairing token, QR code, who may open which endpoint |
| [input.md](input.md) | Keyboard, mouse, touch and wheel input on Linux, Windows and macOS |
| [deck.md](deck.md) | DECK page: combo, macro and PC action buttons set up by the user |
| [screen-audio.md](screen-audio.md) | Screen stream, audio stream, phone-only audio, display fit |
| [gamepad.md](gamepad.md) | Gamepad layer on the phone, `KeyDeck Gamepad` device, RetroArch profile |
| [apps.md](apps.md) | Android app and desktop receiver window |
| [release.md](release.md) | Versions, CI, releases |
| [ROADMAP.md](ROADMAP.md) | Planned work, one section per milestone |

## Parts

- **Server** (`tauri/src-tauri/server/`): Rust library that the receiver runs in-process. A headless `keydeck-server` binary exists for development and tests only.
- **Desktop receiver** (`tauri/src-tauri/`, `tauri/ui/index.html`): Tauri 2 window that starts and stops the server and shows the pairing QR code, status and log.
- **Android app** (`android/`): Java, no Gradle, API 21+, bundled ZXing core for QR scanning.

## Rules

- A change to a message type updates the server, the Android app, [protocol.md](protocol.md), the README protocol table and `tests/protocol/` together.
- Platform differences are listed in the platform table of the README and of `docs/index.html`; keep both in step with these files.
