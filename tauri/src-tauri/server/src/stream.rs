//! Screen stream (PC -> phone), only while a client asked for it.
//!
//! * JPEG: `{"t": "f", "w": <px>, "h": <px>, "d": "<base64 jpeg>"}`, 800 px
//!   wide at 8 fps. Capture runs ffmpeg first (x11grab, gdigrab,
//!   avfoundation) and falls back to native capture ([`crate::capture`]).
//! * H.264, for phones that ask for it when ffmpeg has an H.264 encoder:
//!   `{"t": "v", "w": <px>, "h": <px>, "d": "<base64 access unit>"}`, up to
//!   1280 px wide at 24 fps. Each message is one Annex B access unit; SPS and
//!   PPS come before every keyframe (one every 2 s). A new subscriber
//!   restarts the encoder, so its first message is a keyframe.

use std::io::Read;
use std::process::{Child, Stdio};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use base64::Engine as _;

use crate::audio::stop_child;
use crate::capture;
use crate::hub::{Hub, SendFn};
use crate::util::{command, run, which};
use crate::Logger;

pub const WIDTH: usize = 800;
pub const FPS: u32 = 8;
/// H.264 stream: widest output and frame rate.
pub const H264_WIDTH: u32 = 1280;
pub const H264_FPS: u32 = 24;
/// Keyframe interval in frames (2 s).
const H264_GOP: u32 = 48;
/// ffmpeg mjpeg quality (-q:v); native capture uses JPEG quality 100 - 5q.
pub const QUALITY: u32 = 7;
/// After this many ffmpeg attempts without a frame, use native capture.
const FFMPEG_FAILURES_BEFORE_FALLBACK: u32 = 3;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Backend {
    Ffmpeg,
    Native,
}

impl Backend {
    fn name(self) -> &'static str {
        match self {
            Backend::Ffmpeg => "ffmpeg",
            Backend::Native => "native",
        }
    }
}

/// Which stream a client asked for (`"c"` in the `s` message).
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Codec {
    Jpeg,
    H264,
}

struct State {
    backend: Option<Backend>,
    native_ok: bool,
    screen: Option<(u32, u32)>,
    error: Option<String>,
    /// ffmpeg H.264 encoder, when there is one that works.
    h264: Option<&'static str>,
    /// What the worker sends now.
    codec: Codec,
    /// Set by a new subscriber: restart the encoder for a fresh keyframe.
    restart: bool,
}

/// The first usable H.264 encoder in this ffmpeg build.
fn detect_h264_encoder() -> Option<&'static str> {
    let list = run(&["ffmpeg", "-hide_banner", "-encoders"], Duration::from_secs(5));
    let has = |name: &str| list.lines().any(|l| l.split_whitespace().nth(1) == Some(name));
    let candidates: &[&'static str] = if cfg!(target_os = "macos") {
        &["libx264", "h264_videotoolbox"]
    } else if cfg!(windows) {
        &["libx264", "h264_mf"]
    } else {
        &["libx264"]
    };
    candidates.iter().copied().find(|name| has(name))
}

/// Encoder options for low latency: no B-frames, keyframe every 2 s.
fn h264_encoder_args(encoder: &str) -> Vec<String> {
    let mut args: Vec<String> = vec!["-c:v".into(), encoder.into()];
    let extra: &[&str] = match encoder {
        "libx264" => &[
            "-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "baseline",
            "-crf", "26", "-maxrate", "4M", "-bufsize", "1M",
        ],
        "h264_videotoolbox" => &["-realtime", "1", "-profile:v", "baseline", "-b:v", "4M"],
        "h264_mf" => &["-rate_control", "cbr", "-b:v", "4M", "-scenario", "display_remoting"],
        _ => &[],
    };
    args.extend(extra.iter().map(|a| a.to_string()));
    let gop = H264_GOP.to_string();
    args.extend(
        [
            "-pix_fmt", "yuv420p", "-g", &gop, "-bf", "0",
            // Access unit delimiters mark frame boundaries; dump_extra puts
            // SPS/PPS in front of every keyframe.
            "-bsf:v", "h264_metadata=aud=insert,dump_extra",
            "-f", "h264", "pipe:1",
        ]
        .iter()
        .map(|a| a.to_string()),
    );
    args
}

/// H.264 output size for a screen: at most [`H264_WIDTH`] wide, even sides.
pub fn h264_size(screen: (u32, u32)) -> (u32, u32) {
    let (sw, sh) = (screen.0.max(2), screen.1.max(2));
    let w = sw.min(H264_WIDTH) & !1;
    let h = ((sh as u64 * w as u64 / sw as u64) as u32).max(2) & !1;
    (w, h)
}

/// Splits an Annex B byte stream into access units at access unit
/// delimiters (NAL type 9).
#[derive(Default)]
pub struct AccessUnits {
    buffer: Vec<u8>,
    /// Start of the access unit being collected, if one began.
    started: bool,
    /// Where to look for the next start code.
    scan: usize,
}

impl AccessUnits {
    /// Add bytes; returns every access unit that is complete.
    pub fn push(&mut self, data: &[u8]) -> Vec<Vec<u8>> {
        self.buffer.extend_from_slice(data);
        let mut out = Vec::new();
        loop {
            let from = self.scan;
            let Some(pos) = find(&self.buffer, b"\x00\x00\x01", from) else {
                self.scan = self.buffer.len().saturating_sub(3).max(from);
                break;
            };
            let Some(&header) = self.buffer.get(pos + 3) else {
                self.scan = pos;
                break;
            };
            // A 4-byte start code begins one byte earlier.
            let start = if pos > 0 && self.buffer[pos - 1] == 0 { pos - 1 } else { pos };
            if header & 0x1F == 9 {
                if self.started && start > 0 {
                    out.push(self.buffer[..start].to_vec());
                }
                self.buffer.drain(..start);
                self.started = true;
                self.scan = 4;
            } else {
                self.scan = pos + 3;
            }
            if self.buffer.len() > 16 * 1024 * 1024 {
                // Never a frame this big: drop and resync at the next delimiter.
                self.buffer.clear();
                self.started = false;
                self.scan = 0;
            }
        }
        out
    }
}

pub struct ScreenStreamer {
    state: Arc<Mutex<State>>,
    display: Option<String>,
    hub: Arc<Hub>,
    child: Arc<Mutex<Option<Child>>>,
    log: Logger,
}

fn xrandr_current_size() -> Option<(u32, u32)> {
    let out = run(&["xrandr", "--current"], Duration::from_secs(3));
    let rest = &out[out.find("current ")? + "current ".len()..];
    let mut parts = rest.split_whitespace();
    let w = parts.next()?.parse().ok()?;
    if parts.next()? != "x" {
        return None;
    }
    let h = parts.next()?.trim_end_matches(',').parse().ok()?;
    Some((w, h))
}

impl ScreenStreamer {
    pub fn detect(log: Logger) -> ScreenStreamer {
        let linux = cfg!(target_os = "linux");
        let mut display = None;
        if linux {
            display = std::env::var("DISPLAY").ok().filter(|d| !d.is_empty());
            if display.is_none()
                && std::env::var("XDG_SESSION_TYPE")
                    .map(|s| s.eq_ignore_ascii_case("x11"))
                    .unwrap_or(false)
            {
                display = Some(":0".into());
            }
        }
        #[cfg(target_os = "linux")]
        let (mut screen, native_ok) = match display.as_deref() {
            Some(name) => {
                let native = capture::x11_display_size(Some(name));
                (xrandr_current_size().or(native), native.is_some())
            }
            None => (None, false),
        };
        #[cfg(not(target_os = "linux"))]
        let (mut screen, native_ok) = (
            capture::screen_size(),
            cfg!(any(windows, target_os = "macos")),
        );
        let has_ffmpeg = which("ffmpeg").is_some();
        let mut error = None;
        let mut backend = None;
        if linux && (display.is_none() || screen.is_none()) {
            error = Some("no X11 display found".to_string());
        } else if has_ffmpeg {
            backend = Some(Backend::Ffmpeg);
        } else if native_ok {
            backend = Some(Backend::Native);
        } else {
            error = Some("ffmpeg missing and native capture failed".to_string());
        }
        if !linux && backend == Some(Backend::Ffmpeg) && screen.is_none() {
            screen = Some((1920, 1080));
        }
        if backend.is_some() && screen.is_none() {
            backend = None;
            error = Some("cannot read the screen size".into());
        }
        let h264 = if backend.is_some() && has_ffmpeg {
            detect_h264_encoder()
        } else {
            None
        };
        ScreenStreamer {
            state: Arc::new(Mutex::new(State {
                backend,
                native_ok,
                screen,
                error,
                h264,
                codec: Codec::Jpeg,
                restart: false,
            })),
            display,
            hub: Arc::default(),
            child: Arc::default(),
            log,
        }
    }

    pub fn available(&self) -> bool {
        let state = self.state.lock().unwrap();
        state.backend.is_some() && state.screen.is_some()
    }

    pub fn describe(&self) -> String {
        let state = self.state.lock().unwrap();
        match (state.backend, state.screen) {
            (Some(backend), Some((w, h))) => format!("{} ({w}x{h})", backend.name()),
            _ => format!(
                "unavailable ({})",
                state.error.as_deref().unwrap_or("no capture backend")
            ),
        }
    }

    /// The laptop display changed size (display fit).
    pub fn set_screen(&self, width: u32, height: u32) {
        if width > 0 && height > 0 {
            self.state.lock().unwrap().screen = Some((width, height));
        }
    }

    /// The H.264 encoder in use, if any.
    pub fn h264_encoder(&self) -> Option<&'static str> {
        self.state.lock().unwrap().h264
    }

    /// Start sending frames to `key`, as H.264 when it asked for it and an
    /// encoder works, else JPEG. The last subscriber picks the codec.
    pub fn subscribe(&self, key: u64, send: SendFn, codec: Codec) {
        if !self.available() {
            return;
        }
        {
            let mut state = self.state.lock().unwrap();
            state.codec = if codec == Codec::H264 && state.h264.is_some() {
                Codec::H264
            } else {
                Codec::Jpeg
            };
            state.restart = true;
        }
        let worker = Worker {
            state: self.state.clone(),
            display: self.display.clone(),
            hub: self.hub.clone(),
            child: self.child.clone(),
            log: self.log.clone(),
        };
        self.hub.subscribe(key, send, move || {
            thread::Builder::new()
                .name("keydeck-stream".into())
                .spawn(move || worker.run())
                .expect("spawn stream thread")
        });
    }

    pub fn unsubscribe(&self, key: u64) {
        self.hub.unsubscribe(key);
    }

    pub fn close(&self) {
        let handle = self.hub.clear();
        stop_child(&self.child);
        if let Some(handle) = handle {
            let _ = handle.join();
        }
        stop_child(&self.child);
    }
}

struct Worker {
    state: Arc<Mutex<State>>,
    display: Option<String>,
    hub: Arc<Hub>,
    child: Arc<Mutex<Option<Child>>>,
    log: Logger,
}

struct Ffmpeg {
    reader: Option<std::process::ChildStdout>,
    screen: (u32, u32),
    buffer: Vec<u8>,
    failures: u32,
}

impl Worker {
    fn run(self) {
        let mut ffmpeg = Ffmpeg {
            reader: None,
            screen: (0, 0),
            buffer: Vec::new(),
            failures: 0,
        };
        let mut grabber: Option<Box<dyn capture::Grabber>> = None;
        while let Some(subscribers) = self.hub.snapshot_or_stop(|| stop_child(&self.child)) {
            let started = Instant::now();
            let (backend, screen, codec) = {
                let mut state = self.state.lock().unwrap();
                if state.codec == Codec::Jpeg {
                    state.restart = false;
                }
                (state.backend, state.screen.unwrap_or((0, 0)), state.codec)
            };
            if codec == Codec::H264 && backend == Some(Backend::Ffmpeg) {
                ffmpeg.reader = None;
                stop_child(&self.child);
                self.run_h264(screen);
                stop_child(&self.child);
                continue;
            }
            let frame = match backend {
                Some(Backend::Ffmpeg) => self.capture_ffmpeg(&mut ffmpeg, screen),
                Some(Backend::Native) => self.capture_native(&mut grabber),
                None => None,
            };
            if let Some((w, h, jpeg)) = frame {
                let payload = format!(
                    "{{\"t\": \"f\", \"w\": {w}, \"h\": {h}, \"d\": \"{}\"}}",
                    base64::engine::general_purpose::STANDARD.encode(&jpeg)
                );
                self.hub.broadcast(&subscribers, &payload);
            } else if backend.is_none() {
                thread::sleep(Duration::from_millis(200));
            }
            let period = Duration::from_secs_f64(1.0 / FPS as f64);
            if let Some(rest) = period.checked_sub(started.elapsed()) {
                thread::sleep(rest);
            }
        }
    }

    /// ffmpeg capture input for this OS at `fps`.
    fn input_args(&self, fps: u32, screen: (u32, u32)) -> Vec<String> {
        let fps = fps.to_string();
        let args: Vec<String> = if cfg!(windows) {
            ["-f", "gdigrab", "-draw_mouse", "1", "-framerate", &fps, "-i", "desktop"]
                .iter()
                .map(|a| a.to_string())
                .collect()
        } else if cfg!(target_os = "macos") {
            ["-f", "avfoundation", "-capture_cursor", "1", "-framerate", &fps, "-i", "1"]
                .iter()
                .map(|a| a.to_string())
                .collect()
        } else {
            let size = format!("{}x{}", screen.0, screen.1);
            let input = format!("{}+0,0", self.display.as_deref().unwrap_or(":0"));
            [
                "-f", "x11grab", "-draw_mouse", "1", "-framerate", &fps, "-video_size", &size,
                "-i", &input,
            ]
            .iter()
            .map(|a| a.to_string())
            .collect()
        };
        args
    }

    /// Stream H.264 until the subscribers leave, the codec or the screen
    /// size changes, or a new subscriber needs a keyframe. An encoder that
    /// fails at once is turned off and the stream goes back to JPEG.
    fn run_h264(&self, screen: (u32, u32)) {
        let Some(encoder) = self.state.lock().unwrap().h264 else {
            return;
        };
        self.state.lock().unwrap().restart = false;
        let (w, h) = h264_size(screen);
        let scale = format!("scale={w}:{h}");
        let spawned = command("ffmpeg")
            .args(["-loglevel", "error", "-nostdin"])
            .args(self.input_args(H264_FPS, screen))
            .args(["-vf", &scale])
            .args(h264_encoder_args(encoder))
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn();
        let mut child = match spawned {
            Ok(child) => child,
            Err(exc) => {
                self.h264_failed(encoder, &exc.to_string());
                return;
            }
        };
        let Some(mut reader) = child.stdout.take() else {
            return;
        };
        *self.child.lock().unwrap() = Some(child);
        let mut units = AccessUnits::default();
        let mut chunk = vec![0u8; 65536];
        let mut sent = 0u64;
        loop {
            let n = match reader.read(&mut chunk) {
                Ok(0) | Err(_) => {
                    // close() kills ffmpeg after dropping the subscribers.
                    if sent == 0 && !self.hub.peek().is_empty() {
                        self.h264_failed(encoder, "ffmpeg exited before the first frame");
                    }
                    return;
                }
                Ok(n) => n,
            };
            for unit in units.push(&chunk[..n]) {
                // Only run() marks the worker stopped, after ffmpeg is gone.
                let subscribers = self.hub.peek();
                if subscribers.is_empty() {
                    return;
                }
                let payload = format!(
                    "{{\"t\": \"v\", \"w\": {w}, \"h\": {h}, \"d\": \"{}\"}}",
                    base64::engine::general_purpose::STANDARD.encode(&unit)
                );
                self.hub.broadcast(&subscribers, &payload);
                sent += 1;
            }
            let state = self.state.lock().unwrap();
            if state.codec != Codec::H264 || state.restart || state.screen != Some(screen) {
                return;
            }
        }
    }

    fn h264_failed(&self, encoder: &str, why: &str) {
        let mut state = self.state.lock().unwrap();
        state.h264 = None;
        state.codec = Codec::Jpeg;
        (self.log)(&format!(
            "[stream] H.264 ({encoder}) failed: {why}; sending JPEG"
        ));
    }

    fn ffmpeg_failed(&self, ffmpeg: &mut Ffmpeg, why: &str) {
        ffmpeg.reader = None;
        stop_child(&self.child);
        ffmpeg.failures += 1;
        let mut state = self.state.lock().unwrap();
        if ffmpeg.failures >= FFMPEG_FAILURES_BEFORE_FALLBACK && state.native_ok {
            state.backend = Some(Backend::Native);
            (self.log)(&format!(
                "[stream] ffmpeg capture failed ({why}); using native capture"
            ));
        }
    }

    fn capture_ffmpeg(
        &self,
        ffmpeg: &mut Ffmpeg,
        screen: (u32, u32),
    ) -> Option<(usize, usize, Vec<u8>)> {
        let exited = self
            .child
            .lock()
            .unwrap()
            .as_mut()
            .is_none_or(|c| !matches!(c.try_wait(), Ok(None)));
        if ffmpeg.reader.is_none() || ffmpeg.screen != screen || exited {
            stop_child(&self.child);
            let input_args = self.input_args(FPS, screen);
            let scale = format!("scale={WIDTH}:-2");
            let quality = QUALITY.to_string();
            let spawned = command("ffmpeg")
                .args(["-loglevel", "error", "-nostdin"])
                .args(&input_args)
                .args([
                    "-vf",
                    &scale,
                    "-c:v",
                    "mjpeg",
                    "-q:v",
                    &quality,
                    "-f",
                    "image2pipe",
                    "pipe:1",
                ])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn();
            match spawned {
                Ok(mut child) => {
                    ffmpeg.reader = child.stdout.take();
                    *self.child.lock().unwrap() = Some(child);
                    ffmpeg.screen = screen;
                    ffmpeg.buffer.clear();
                }
                Err(exc) => {
                    self.state.lock().unwrap().error = Some(exc.to_string());
                    self.ffmpeg_failed(ffmpeg, &exc.to_string());
                    return None;
                }
            }
        }
        let deadline = Instant::now() + Duration::from_millis(2500);
        let mut chunk = vec![0u8; 65536];
        while Instant::now() < deadline {
            if let Some(start) = find(&ffmpeg.buffer, b"\xff\xd8", 0) {
                if let Some(end) = find(&ffmpeg.buffer, b"\xff\xd9", start + 2) {
                    let jpeg = ffmpeg.buffer[start..end + 2].to_vec();
                    ffmpeg.buffer.drain(..end + 2);
                    ffmpeg.failures = 0;
                    let (w, h) = jpeg_size(&jpeg);
                    return Some((w, h, jpeg));
                }
            }
            let Some(reader) = ffmpeg.reader.as_mut() else {
                break;
            };
            match reader.read(&mut chunk) {
                Ok(0) | Err(_) => {
                    self.ffmpeg_failed(ffmpeg, "ffmpeg exited");
                    return None;
                }
                Ok(n) => ffmpeg.buffer.extend_from_slice(&chunk[..n]),
            }
            if ffmpeg.buffer.len() > 8 * 1024 * 1024 {
                let keep = ffmpeg.buffer.len() - 1024 * 1024;
                ffmpeg.buffer.drain(..keep);
            }
        }
        None
    }

    fn capture_native(
        &self,
        grabber: &mut Option<Box<dyn capture::Grabber>>,
    ) -> Option<(usize, usize, Vec<u8>)> {
        if grabber.is_none() {
            match capture::open(self.display.as_deref()) {
                Ok(g) => *grabber = Some(g),
                Err(error) => {
                    self.state.lock().unwrap().error = Some(error);
                    return None;
                }
            }
        }
        let quality = (100 - QUALITY as i32 * 5).clamp(25, 90) as u8;
        let result = grabber
            .as_mut()?
            .grab()
            .and_then(|frame| capture::encode(&frame, WIDTH, quality));
        match result {
            Ok(frame) => Some(frame),
            Err(error) => {
                self.state.lock().unwrap().error = Some(error);
                *grabber = None;
                None
            }
        }
    }
}

fn find(haystack: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if from >= haystack.len() {
        return None;
    }
    haystack[from..]
        .windows(needle.len())
        .position(|w| w == needle)
        .map(|i| i + from)
}

/// (width, height) from a JPEG SOF marker, or (0, 0).
pub fn jpeg_size(data: &[u8]) -> (usize, usize) {
    let n = data.len();
    let mut i = 2;
    while i + 9 < n {
        if data[i] != 0xFF {
            i += 1;
            continue;
        }
        let marker = data[i + 1];
        if matches!(marker, 0xC0..=0xC2) {
            let height = ((data[i + 5] as usize) << 8) | data[i + 6] as usize;
            let width = ((data[i + 7] as usize) << 8) | data[i + 8] as usize;
            return (width, height);
        }
        if marker == 0xD8 || marker == 0xD9 || (0xD0..=0xD7).contains(&marker) || marker == 0xFF {
            i += if marker == 0xFF { 1 } else { 2 };
            continue;
        }
        if i + 3 >= n {
            break;
        }
        let seg_len = ((data[i + 2] as usize) << 8) | data[i + 3] as usize;
        if seg_len < 2 {
            break;
        }
        i += 2 + seg_len;
    }
    (0, 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    const AUD: &[u8] = &[0, 0, 0, 1, 0x09, 0xF0];

    fn nal(kind: u8, len: usize) -> Vec<u8> {
        let mut out = vec![0, 0, 0, 1, kind];
        out.extend(std::iter::repeat_n(0xAB, len));
        out
    }

    #[test]
    fn access_units_split_at_delimiters_in_any_chunking() {
        let frame1 = [AUD, &nal(0x67, 8), &nal(0x68, 4), &nal(0x65, 300)].concat();
        let frame2 = [AUD, &nal(0x41, 120)].concat();
        let frame3 = [AUD, &nal(0x41, 90)].concat();
        let stream = [&frame1[..], &frame2, &frame3].concat();
        for chunk in [1usize, 2, 3, 5, 7, 64, stream.len()] {
            let mut units = AccessUnits::default();
            let mut out = Vec::new();
            for piece in stream.chunks(chunk) {
                out.extend(units.push(piece));
            }
            // The last unit is sent when the next delimiter arrives.
            assert_eq!(out, vec![frame1.clone(), frame2.clone()], "chunk {chunk}");
        }
    }

    #[test]
    fn access_units_skip_bytes_before_the_first_delimiter() {
        let mut units = AccessUnits::default();
        let garbage = nal(0x41, 10);
        let frame = [AUD, &nal(0x65, 20)].concat();
        let mut out = units.push(&garbage);
        out.extend(units.push(&frame));
        out.extend(units.push(AUD));
        assert_eq!(out, vec![frame]);
    }

    #[test]
    fn h264_size_is_even_and_capped() {
        assert_eq!(h264_size((1920, 1080)), (1280, 720));
        assert_eq!(h264_size((1280, 800)), (1280, 800));
        assert_eq!(h264_size((1081, 2401)), (1080, 2398));
        assert_eq!(h264_size((800, 600)), (800, 600));
    }

    #[test]
    fn encoder_args_ask_for_low_latency_annex_b() {
        let args = h264_encoder_args("libx264").join(" ");
        assert!(args.contains("-tune zerolatency"), "{args}");
        assert!(args.contains("-bf 0"), "{args}");
        assert!(args.contains("aud=insert"), "{args}");
        assert!(args.ends_with("-f h264 pipe:1"), "{args}");
    }
}
