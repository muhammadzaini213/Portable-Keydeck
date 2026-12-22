# Gamepad

Code: Android `GamepadView`; server `input/mod.rs`, `input/uinput.rs`, `input/windows.rs`, `input/macos.rs`, `input/padkeys.rs`; `retroarch/udev/KeyDeck Gamepad.cfg`, `scripts/keydeck-autoconfig.sh`.

## Phone

- **GAMEPAD** in the header opens the gamepad layer and **KEYDECK** returns, without reconnecting. Switching to the gamepad stops the screen stream and audio; switching back restarts them with the saved settings.
- Layout: the MHFU Pad (left stick, D-pad, L/R, △ ○ × □, SELECT/START, COMBO = △+○, FF = hold fast-forward). **LAYOUT** lets the user drag and resize controls, **RESET** restores defaults, **DONE** saves. The layout and the last mode are stored on the phone.
- Each change sends one `g` message with the full state.

## Mask bits

0 Triangle, 1 Circle, 2 Cross, 3 Square, 4 L, 5 R, 6 Select, 7 Start, 8 Up, 9 Down, 10 Left, 11 Right, 12 Fast-forward (hold).

## PC

- Linux: a uinput device named `KeyDeck Gamepad` (vendor 7531 = `0x1D6B`, product 18244 = `0x4744`).
- RetroArch autoconfig profile: `KeyDeck-Gamepad-RetroArch.cfg` in each release. Renaming the device means updating that profile.
- Windows: a virtual Xbox 360 pad through the ViGEmBus driver, plugged in while the receiver runs. △ ○ × □ = Y B A X, L/R = LB/RB, SELECT/START = Back/Start, plus D-pad and left stick. Without the driver the log says so and the pad presses keys.
- macOS, and Windows without ViGEmBus: keyboard keys, the RetroArch defaults. × Z, ○ X, □ A, △ S, L Q, R W, SELECT right Shift, START Enter; the D-pad and the stick (past half way) press the arrow keys.
- Fast-forward holds Space on every system.
- `/status` and the banner name what is in use (`KeyDeck Gamepad`, `Xbox 360 pad (ViGEmBus)` or `keyboard keys`).
- The Windows and macOS paths are only compiled and unit-tested on CI, not tried on real machines yet.
