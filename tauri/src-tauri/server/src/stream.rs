//! Screen stream (PC -> phone): JPEG frames, 800 px wide at 8 fps.
//!
//! Message: `{"t": "f", "w": <px>, "h": <px>, "d": "<base64 jpeg>"}`, only
//! while a client asked for it. Capture runs ffmpeg first (x11grab, gdigrab,
//! avfoundation) and falls back to native capture ([`crate::capture`]).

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

struct State {
    backend: Option<Backend>,
    native_ok: bool,
    screen: Option<(u32, u32)>,
    error: Option<String>,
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
        let mut screen = None;
        let mut native_ok = false;
        #[cfg(target_os = "linux")]
        if display.is_some() {
            screen = xrandr_current_size();
            let native = capture::x11_display_size(display.as_deref());
            native_ok = native.is_some();
            screen = screen.or(native);
        }
        #[cfg(not(target_os = "linux"))]
        {
            screen = capture::screen_size();
            native_ok = cfg!(any(windows, target_os = "macos"));
        }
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
        ScreenStreamer {
            state: Arc::new(Mutex::new(State {
                backend,
                native_ok,
                screen,
                error,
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

    pub fn subscribe(&self, key: u64, send: SendFn) {
        if !self.available() {
            return;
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
        while let Some(subscribers) = self.hub.snapshot() {
            let started = Instant::now();
            let (backend, screen) = {
                let state = self.state.lock().unwrap();
                (state.backend, state.screen.unwrap_or((0, 0)))
            };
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
        stop_child(&self.child);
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
            let fps = FPS.to_string();
            let size = format!("{}x{}", screen.0, screen.1);
            let input = format!("{}+0,0", self.display.as_deref().unwrap_or(":0"));
            let input_args: Vec<&str> = if cfg!(windows) {
                vec![
                    "-f",
                    "gdigrab",
                    "-draw_mouse",
                    "1",
                    "-framerate",
                    &fps,
                    "-i",
                    "desktop",
                ]
            } else if cfg!(target_os = "macos") {
                vec![
                    "-f",
                    "avfoundation",
                    "-capture_cursor",
                    "1",
                    "-framerate",
                    &fps,
                    "-i",
                    "1",
                ]
            } else {
                vec![
                    "-f",
                    "x11grab",
                    "-draw_mouse",
                    "1",
                    "-framerate",
                    &fps,
                    "-video_size",
                    &size,
                    "-i",
                    &input,
                ]
            };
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
