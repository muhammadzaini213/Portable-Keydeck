# Screen, audio and display fit

Code: `tauri/src-tauri/server/src/stream.rs`, `capture.rs`, `audio.rs`, `audio_native.rs`, `display.rs`; Android `ScreenStreamView`, `JpegFrameDecoder`, `H264Decoder`, `AudioPlayer`.

## Screen stream (`s`)

- JPEG frames scaled to 800 px wide at 8 fps, sent as `f` messages to subscribed clients only.
- H.264 when the phone asks for it (`c` in `s`) and ffmpeg has an encoder: `libx264` (all systems), `h264_videotoolbox` (macOS) or `h264_mf` (Windows), checked with `ffmpeg -encoders` at start. Up to 1280 px wide, 24 fps, Constrained Baseline, no B-frames, a keyframe every 2 s, about 4 Mbit/s at most (a still desktop needs far less). One `v` message per access unit; each unit is sent when the next one starts (one frame of delay). A new subscriber or a display-size change restarts the encoder, so the phone starts on a keyframe. If the encoder fails before its first frame, H.264 is turned off and the stream goes on as JPEG. Native capture (no ffmpeg) is JPEG only. `/status` shows the encoder in `h264`, and the banner in an `H.264 stream` line.
- The phone decodes H.264 with MediaCodec onto a TextureView laid over the stream area (touches pass through to the stream view). It asks for H.264 when it has a decoder and **Screen stream** in ⋮ settings is **Smooth (H.264)** (the default); **Compatible (JPEG)** asks for JPEG. If no frame is shown 4 s after asking, or the decoder fails, the phone says so and uses JPEG until the app restarts. When it falls behind it drops frames up to the next keyframe.
- With `ffmpeg` installed: x11grab (Linux), gdigrab (Windows), avfoundation (macOS). After 3 ffmpeg failures it falls back to native capture: X11, GDI or CoreGraphics (macOS needs Screen Recording permission).
- The phone sends frames only while **SCREEN** is on; tap, drag, two-finger tap and two-finger drag on the stream become `p`, `b` and `w` messages.

## Audio stream (`au`)

- 16 kHz mono PCM16, 80 ms chunks (2560 bytes), sent as `a` messages.
- Linux: ffmpeg records the monitor of the current output (PipeWire / PulseAudio tools).
- Windows and macOS (`audio_native.rs`): the default output through WASAPI loopback or a CoreAudio process tap, mixed to mono and averaged down to 16 kHz; no ffmpeg needed. The capture follows the default output within 2 s. An output device that also has inputs (some USB audio interfaces on macOS) is refused, because opening it would record its microphone. Windows sends nothing while the PC is silent.
- macOS needs 14.6 or newer and the System Audio Recording permission (`Info.plist`); without the permission macOS delivers silence. CoreAudio is linked weakly (`build.rs`, checked on CI) so the receiver still starts on older systems.
- The Windows and macOS paths are only compiled and unit-tested on CI, not tried on real machines yet.

## Phone-only audio (`ao`)

- Linux only: moves laptop audio to a `keydeck_phone` sink so it plays on the phone only. The client that turned it on owns it; it is restored when that client turns it off or disconnects.

## Display fit (`v`)

- Linux only (`xrandr` + `cvt`): in fullscreen stream the phone sends its screen size; the PC adds and switches to a matching mode (width in steps of 8), so the stream has no stretch or crop.
- `0, 0`, leaving fullscreen, disconnect or stopping the receiver restores the original mode and removes the added one.
