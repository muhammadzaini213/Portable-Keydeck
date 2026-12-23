# DECK page

Code (Android): `ComboPanel` (toolbar, profile menu, files), `ComboGridView` (grid, touch), `ComboEditor` and `KeyPicker` (editor), `Combo` and `MacroStep` (one button), `ComboProfile` (profiles, templates, storage, file format), `MacroRunner` (playback).

- **DECK** in the header swaps the keyboard for a grid of 4 × 4 slots of the same height, so the PC screen or touchpad above keeps its place. The choice is remembered. Fullscreen hides both.
- A button has a name (up to 24 characters), one of 8 colours, and either a key combo (up to four modifiers plus one key) or a macro.
- Everything goes to the PC as ordinary `k` messages. The receiver knows nothing about buttons, macros or profiles.

## Pressing

- Touching a combo button sends `k` down for its keys in order; lifting the finger sends `k` up in reverse order. Holding the button holds the keys.
- Several combo buttons can be held at once. A key they share (CTRL) goes up when the last of them is lifted.
- Touching a macro button lets go of all held buttons and plays its steps once. One macro runs at a time; touching any button stops it, and a different button then does its own job.
- Everything is released and a running macro is stopped when the page or the profile is switched, a button is edited, the stream goes fullscreen, the app is paused, the gamepad opens, or the connection drops or comes back. The receiver also releases all input on disconnect. Opening the page lets go of the keyboard's sticky modifiers.

## Macros

Up to 32 steps, played in order on the phone:

| Step | What happens |
| --- | --- |
| Keys | the combo goes down for 30 ms, then 30 ms pause |
| Text | up to 200 characters, 10 ms down and 10 ms pause each, with SHIFT where needed. Printable ASCII only, as on a US keyboard layout; another layout, or Caps Lock on the PC, gives other characters |
| Wait | 1 ms to 10 s (the editor offers 0.1 to 10 s) |

Macro texts are stored unencrypted on the phone and in exported files; the editor says not to store passwords.

## Profiles

- Up to 20 named sets of 16 buttons; the last one cannot be deleted. The name button in the toolbar switches, **Manage** adds, renames, deletes, imports and exports.
- New profiles start empty or from a template: general, coding (VS Code), Krita, OBS, game. OBS ships without hotkeys, so the same combos have to be set there. **RESET** (asks first) goes back to the template; empty and imported profiles have none and are cleared.

## Editing

- A long press on an empty slot opens the editor. **LAYOUT** mode sends nothing: a drag swaps two slots, a tap opens the editor, **DONE** or Back closes it.
- Keys are picked on the KeyDeck keyboard, with an extra row for Print Screen and media keys. Nothing is sent to the PC while picking.

## Storage and files

Shared preference `combos`:

```json
{"v":2,"active":0,"profiles":[{"n":"General","t":"general","slots":[
  {"n":"Copy","c":0,"k":[29,46]},
  null,
  {"n":"Open","c":4,"s":[{"k":[29,38]},{"t":"example.org"},{"w":500},{"k":[28]}]}]}]}
```

`n` name, `t` template, `c` colour index, `k` Linux key codes, `s` macro steps (`k` keys, `t` text, `w` wait in ms). A page saved by v1.3 (`{"v":1,"slots":[…]}`) becomes the first profile. A damaged button is left out; damaged data falls back to the general template.

An exported file holds one profile: `{"keydeck":"deck-profile","v":1,"name":…,"slots":[…]}` with the same slots. It is written and read through the system file picker, so the app needs no storage permission.

Import is strict, because a macro can type anything on the PC: at most 256 KB, and one wrong type, unknown key code, untypable character or value out of range refuses the whole file. The app then shows the name and the number of buttons and macros and asks. An import is always added as a new profile and nothing runs by itself.
