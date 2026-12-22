# Input

Code: `tauri/src-tauri/server/src/input/` (`mod.rs` = `Deck`, `codes.rs`, `uinput.rs`, `windows.rs`, `macos.rs`).

Key codes on the wire are Linux input key codes on every platform; the Windows and macOS backends translate them.

| Platform | Backend | Devices / API |
| --- | --- | --- |
| Linux | `/dev/uinput` | `KeyDeck Keyboard`, `KeyDeck Mouse` (relative), `KeyDeck Touch` (absolute pointer), `KeyDeck Gamepad`; USB bus, vendor `0x1D6B` |
| Windows | `SendInput` | keyboard, mouse, absolute pointer; no gamepad |
| macOS | Quartz events | keyboard, mouse, absolute pointer (needs Accessibility); no gamepad |

## Behaviour

- `k`: press or release one key. The Android keyboard sends sticky modifiers (CTRL, ALT, SHIFT, SUPER) as normal key events.
- `m`: relative move; `b`: left, right or middle button; `w`: vertical wheel steps.
- `p`: absolute pointer in `0..1` of the screen; with `d` it also presses or releases the left button (tap and drag on the screen stream).
- `reset`, connect and disconnect release everything that is held.
- `--dry-run` on the headless server opens no devices; `--event-log FILE` writes the input events for the replay tests.

## Setup

- Linux: the user needs write access to `/dev/uinput` (group `input` or a udev rule).
- macOS: Accessibility permission for KeyDeck.
