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
- Touchpad (Android `TouchpadView`): a tap clicks at once. A touch within 300 ms of a tap and close to it becomes a drag when it moves 10 dp: `b` down, then the moves, `b` up when the finger lifts, a second finger touches, the app is paused or the connection drops. Two taps without moving are a double click. While **DRAG** holds the button the gesture sends no button events; a tap ends the lock.
- Accepted key codes (`codes.rs`): 1–68, 87, 88, 97, 100, 102–111, 125, 126 and, since v1.3.0, Print Screen (99), mute, volume down and up (113–115), next, play/pause and previous (163–165). Others are ignored, also by older receivers. macOS has no key code for next, play/pause and previous; Print Screen is F13 there.
- `m`: relative move; `b`: left, right or middle button; `w`: vertical wheel steps. The phone picks the direction: with **Natural scrolling** (⋮ settings, on by default) dragging two fingers up scrolls down, as if moving the content; off reverses it. It applies to the touchpad and the screen stream.
- `p`: absolute pointer in `0..1` of the screen; with `d` it also presses or releases the left button (tap and drag on the screen stream).
- `reset`, connect and disconnect release everything that is held.
- `--dry-run` on the headless server opens no devices; `--event-log FILE` writes the input events for the replay tests.

## Setup

- Linux: the user needs write access to `/dev/uinput` (group `input` or a udev rule).
- macOS: Accessibility permission for KeyDeck.
