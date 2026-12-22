# Gamepad

Code: Android `GamepadView`; server `input/mod.rs`, `input/uinput.rs`; `retroarch/udev/KeyDeck Gamepad.cfg`, `scripts/keydeck-autoconfig.sh`.

## Phone

- **GAMEPAD** in the header opens the gamepad layer and **KEYDECK** returns, without reconnecting. Switching to the gamepad stops the screen stream and audio; switching back restarts them with the saved settings.
- Layout: the MHFU Pad (left stick, D-pad, L/R, △ ○ × □, SELECT/START, COMBO = △+○, FF = hold fast-forward). **LAYOUT** lets the user drag and resize controls, **RESET** restores defaults, **DONE** saves. The layout and the last mode are stored on the phone.
- Each change sends one `g` message with the full state.

## Mask bits

0 Triangle, 1 Circle, 2 Cross, 3 Square, 4 L, 5 R, 6 Select, 7 Start, 8 Up, 9 Down, 10 Left, 11 Right, 12 Fast-forward (hold).

## PC

- Linux only: a uinput device named `KeyDeck Gamepad` (vendor 7531 = `0x1D6B`, product 18244 = `0x4744`).
- RetroArch autoconfig profile: `KeyDeck-Gamepad-RetroArch.cfg` in each release. Renaming the device means updating that profile.
