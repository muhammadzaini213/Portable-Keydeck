# Contributing to KeyDeck

Thanks for helping! Bug reports, ideas and pull requests are all welcome. Please follow the [Code of Conduct](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md), not in public issues.

## Reporting bugs and ideas

Open an [issue](https://github.com/muhammadzaini213/Portable-Keydeck/issues) and include:

- the KeyDeck version (the release tag), the PC OS and the phone's Android version,
- how the phone reaches the PC (Wi-Fi or USB tethering),
- what you did, what you expected, and what happened,
- the log from the receiver window, if there is one.

## Project layout

| Part | Path | Language |
| --- | --- | --- |
| PC server | `tauri/src-tauri/server/` | Rust library, run in-process by the receiver |
| Desktop receiver | `tauri/src-tauri/` | Rust (Tauri 2) + one HTML file (`tauri/ui/`), no npm |
| Android app | `android/` | Java, no Gradle, API 21+ |
| Release pipeline | `.github/workflows/release.yml` | GitHub Actions |

## Development setup

```bash
git clone https://github.com/muhammadzaini213/Portable-Keydeck.git
cd Portable-Keydeck

# Server tests: unit tests plus the protocol replay (no devices needed)
cd tauri/src-tauri && cargo test -p keydeck-server

# Headless server for testing (the receiver runs the same code in-process)
cargo run -p keydeck-server -- --dry-run

# Desktop receiver (WebKitGTK on Linux)
cargo run
cd ../..

# Android APK (JDK 21 + Android SDK build-tools/platform 34)
cd android && ./build.sh
```

## Guidelines

- **Keep dependencies out.** The server needs only a few small crates (`serde_json`, `base64`, `sha1_smol`, `qrcode`, `jpeg-encoder`, plus `libc` / `windows-sys` for OS calls), the Android app uses platform APIs plus the bundled ZXing core, and the receiver has no npm toolchain. Ask in an issue before adding a dependency.
- **Keep the protocol in sync.** A change to a message type touches the server (`tauri/src-tauri/server/src/session.rs`), the Android app, the protocol table in `README.md` and the replay test in `tests/protocol/` together.
- **Mind every platform.** OS-specific code lives behind per-OS backends (`input/`, `capture.rs`, `audio.rs`, `display.rs`) and `cfg` guards, so the server builds and starts on Linux, Windows and macOS. CI runs the server tests on all of them.
- **Write text in both languages.** Every user-facing string goes in English and Indonesian: Android in `android/res/values/strings.xml` with the same keys in `values-in/` and `values-id/`, the receiver window in the `STRINGS` dictionary in `tauri/ui/index.html`. Key caps and the server log stay English.
- **Keep the style.** Match the code around your change; the UI uses the gold `#fed001` on dark `#1b1b1b` / `#2d2d2d` palette.
- **Gamepad name.** If you rename the virtual gamepad, update `retroarch/udev/KeyDeck Gamepad.cfg` too.

## Pull requests

1. Fork the repository and create a branch from `main` (for example `fix/stream-reconnect`).
2. Make focused commits with clear messages in the imperative mood ("Fix stream reconnect").
3. Check your change on the platforms it touches, and describe how you tested it in the pull request.
4. Open the pull request against `main`. CI runs the server tests, builds the APK and the receiver for Linux, Windows and macOS; it must pass.

Every merge into `main` publishes a release automatically, so `main` must always be in a releasable state.

## License

By contributing, you agree that your contributions are licensed under the [GPL-3.0-or-later](LICENSE).
