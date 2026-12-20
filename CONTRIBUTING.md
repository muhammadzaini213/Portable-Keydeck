# Contributing to KeyDeck

Thanks for helping! Bug reports, ideas and pull requests are all welcome. Please follow the [Code of Conduct](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md), not in public issues.

## Reporting bugs and ideas

Open an [issue](https://github.com/muhammadzaini213/Portable-Keydeck/issues) and include:

- the KeyDeck version (the release tag), the PC OS and the phone's Android version,
- the connection type (Wi-Fi or Bluetooth),
- what you did, what you expected, and what happened,
- the log from the receiver window, if there is one.

## Project layout

| Part | Path | Language |
| --- | --- | --- |
| PC server | `server.py` | Python 3.8+, standard library only |
| Desktop receiver | `tauri/` | Rust (Tauri 2) + one HTML file, no npm |
| Android app | `android/` | Java, no Gradle, API 21+ |
| Release pipeline | `.github/workflows/release.yml` | GitHub Actions |

## Development setup

```bash
git clone https://github.com/muhammadzaini213/Portable-Keydeck.git
cd Portable-Keydeck

# Server: test the protocol without creating input devices
python3 server.py --dry-run --no-bluetooth

# Desktop receiver (Rust; WebKitGTK on Linux). Without a bundled
# server it runs server.py with the system Python.
cd tauri/src-tauri && cargo run

# Android APK (JDK 21 + Android SDK build-tools/platform 34)
cd android && ./build.sh
```

## Guidelines

- **Keep dependencies out.** The server uses the standard library only, the Android app uses platform APIs plus the bundled ZXing core, and the receiver has no npm toolchain. Ask in an issue before adding a dependency.
- **Keep the protocol in sync.** A change to a message type touches `server.py`, the Android app and the protocol table in `README.md` together.
- **Mind every platform.** Linux-only code (uinput, `fcntl`, BlueZ, PipeWire, xrandr) must be guarded so the server still starts on Windows and macOS. CI starts the bundled server on all of them.
- **Keep the style.** Match the code around your change; the UI uses the gold `#fed001` on dark `#1b1b1b` / `#2d2d2d` palette.
- **Gamepad name.** If you rename the virtual gamepad, update `retroarch/udev/KeyDeck Gamepad.cfg` too.

## Pull requests

1. Fork the repository and create a branch from `main` (for example `fix/bt-reconnect`).
2. Make focused commits with clear messages in the imperative mood ("Fix Bluetooth reconnect").
3. Check your change on the platforms it touches, and describe how you tested it in the pull request.
4. Open the pull request against `main`. CI builds the APK and the receiver for Linux, Windows and macOS; it must pass.

Every merge into `main` publishes a release automatically, so `main` must always be in a releasable state.

## License

By contributing, you agree that your contributions are licensed under the [MIT License](LICENSE).
