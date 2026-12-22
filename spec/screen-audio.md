# Screen, audio and display fit

Code: `tauri/src-tauri/server/src/stream.rs`, `capture.rs`, `audio.rs`, `display.rs`; Android `ScreenStreamView`, `JpegFrameDecoder`, `AudioPlayer`.

## Screen stream (`s`)

- JPEG frames scaled to 800 px wide at 8 fps, sent as `f` messages to subscribed clients only.
- With `ffmpeg` installed: x11grab (Linux), gdigrab (Windows), avfoundation (macOS). After 3 ffmpeg failures it falls back to native capture: X11, GDI or CoreGraphics (macOS needs Screen Recording permission).
- The phone sends frames only while **SCREEN** is on; tap, drag, two-finger tap and two-finger drag on the stream become `p`, `b` and `w` messages.

## Audio stream (`au`)

- Linux only (PipeWire / PulseAudio tools): 16 kHz mono PCM16, 80 ms chunks (2560 bytes), sent as `a` messages.

## Phone-only audio (`ao`)

- Linux only: moves laptop audio to a `keydeck_phone` sink so it plays on the phone only. The client that turned it on owns it; it is restored when that client turns it off or disconnects.

## Display fit (`v`)

- Linux only (`xrandr` + `cvt`): in fullscreen stream the phone sends its screen size; the PC adds and switches to a matching mode (width in steps of 8), so the stream has no stretch or crop.
- `0, 0`, leaving fullscreen, disconnect or stopping the receiver restores the original mode and removes the added one.
