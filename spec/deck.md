# DECK page

Code: Android `ComboPanel` (page and toolbar), `ComboGridView` (grid, touch), `ComboEditor` (editor), `Combo` (data, storage).

- **DECK** in the header swaps the keyboard for a grid of 4 × 4 slots of the same height, so the PC screen or touchpad above keeps its place. The choice is remembered. Fullscreen hides both.
- A button has a name (up to 24 characters; empty = the keys), one of 8 colours and up to four modifiers plus one key.
- Default buttons: copy, paste, undo, switch window (Alt+Tab), screenshot (Print Screen), close tab. Their names are in the app's language until the page is first changed.

## Pressing

- Touching a button sends `k` down for its keys in order; lifting the finger sends `k` up in reverse order. Holding the button holds the keys.
- Several buttons can be held at once. A key they share (CTRL) goes up when the last of them is lifted.
- Everything is released when the page is switched, the app is paused, the gamepad opens or the connection drops; the receiver also releases all input on disconnect. Opening the page lets go of the keyboard's sticky modifiers.

## Editing

- A long press on an empty slot opens the editor. **LAYOUT** mode sends nothing: a drag swaps two slots, a tap opens the editor, **RESET** (asks first) restores the defaults, **DONE** or Back closes it.
- The editor picks the keys on the KeyDeck keyboard, with an extra row for Print Screen and media keys. Nothing is sent to the PC while picking.

## Storage

Shared preference `combos`, JSON: `{"v":1,"slots":[{"n":"Copy","c":0,"k":[29,46]},null,…]}` with name, colour index and Linux key codes. No entry means the defaults; damaged data falls back to them.
