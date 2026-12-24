# Apps

## Android app (`android/`)

- Java, no Gradle, `minSdk` 21, `targetSdk` 34; permissions: internet, camera (QR scanner), vibrate. Built with `android/build.sh` (aapt2, javac, d8, apksigner).
- Launcher icon: adaptive on Android 8+ (`mipmap-anydpi-v26`, dark background layer and gold vector foreground, also used for themed icons on Android 13+); PNGs with transparent corners on older versions.
- Start screen: QR scanner or pasted pairing URL (see [pairing.md](pairing.md)); reconnects automatically after a dropped connection.
- Keyboard: ABC / SYM layers, FN row (F1–F12), sticky CTRL/ALT/SHIFT/SUPER, arrows, TAB/CAPS/HOME/END/INS/DEL, auto-shift symbols, repeat on BKSP/DEL. Touchpad in the top area, or the screen stream while **SCREEN** is on.
- **DECK** swaps the keyboard for a page of combo buttons ([deck.md](deck.md)).
- Header: connection status, **SCREEN**, **DECK**, **GAMEPAD**, **⋮** settings, **PAIR**.
- Settings: click sound (off by default), vibration (on by default), touchpad sensitivity, natural scrolling (on by default), screen stream (**Smooth (H.264)** / **Compatible (JPEG)**, shown only when the phone has an H.264 decoder), language (**Follow phone** / **English** / **Bahasa Indonesia**; applies at once and reconnects). Stored in shared preferences.
- Fullscreen stream follows phone rotation; only the status bar is hidden.
- Code (`src/id/keydeck/app/`): `MainActivity` holds the three screens (scanner, deck, gamepad) and the connection; `KeyboardPanel` the keyboard, `ComboPanel` and the classes listed in [deck.md](deck.md) the DECK page, `SettingsDialog` and `TapFeedback` the settings, `AudioPlayer`, `JpegFrameDecoder` and `H264Decoder` the incoming streams, `PairingAddress` URL parsing, `Ui` and `Prefs` the shared colours, view builders and preference names; `DeckSocketClient` and `SecureChannel` the transport.
- Strings in `res/values/` with the same keys in `values-in/` and `values-id/`.

## Desktop receiver (`tauri/`)

- Tauri 2, one HTML file (`tauri/ui/index.html`), no npm toolchain. Window 920×700 (minimum 720×560).
- **Start receiver** / **Stop** run the server in the same process; the window shows the pairing QR code and URL, stream status and the server log. The port is remembered in `settings.json` in the app config folder (`id.keydeck.desktop`).
- **New pairing code** under the QR code replaces the saved token (second click within 4 s confirms); a running receiver restarts with it and every phone has to scan again.
- **Actions on this PC**: list of names and commands with **Try**, **Edit** and **Remove** (second click confirms), a form to add one, and the **Let the phone start these** switch (off by default). Changes are saved in `settings.json` (`actions`) and reach a connected phone at once; **Try** works while the switch is off. A damaged list loads as empty and off.
- Tray icon (`main.rs`): **Show KeyDeck**, **Start receiver** / **Stop receiver**, **Quit**; left click shows the window where the system reports clicks. Entries follow the window's EN | ID switch. Closing the window while the receiver runs hides it to the tray (logged); closing it while stopped quits. Without a tray (no indicator support) the window behaves as before.
- **Start with the computer** (window checkbox): login entry through `tauri-plugin-autostart` (Linux `~/.config/autostart/KeyDeck.desktop`, Windows `Run` registry value, macOS Launch Agent) that runs `keydeck --hidden`: no window, receiver started on the saved port. If the receiver cannot start, the window opens with the error.
- The window is created hidden and shown after setup, so a `--hidden` start never flashes it.
- Language follows the PC, with an **EN | ID** switch at the top right; strings live in the `STRINGS` dictionary of `index.html`.
- Content-Security-Policy (`tauri.conf.json`): only the app's own scripts and styles (Tauri adds nonces to the inline ones), images from the app and `data:` (the QR code), IPC as the only connection; no `eval`, no inline `style` attributes, no remote content. Text goes in with `textContent` or DOM nodes, never `innerHTML`.
- Installers: `.deb`, `.rpm` (Linux), `.exe` (NSIS) and `.msi` (Windows), `.dmg` (macOS arm64 and x64). Not code-signed yet.
