//! Audio stream (PC -> phone) and "phone only" output routing.
//!
//! Message: `{"t": "a", "r": 16000, "d": "<base64 pcm16le mono>"}`, 80 ms per
//! message, only while a client asked for it.
//!
//! Both halves are per-OS backends. Linux captures the output monitor with
//! ffmpeg (PulseAudio protocol, also served by PipeWire) and routes through a
//! null sink with PipeWire tools or pactl. Windows and macOS capture the
//! default output natively (`audio_native.rs`) and have no routing.

use std::io::Read;
use std::process::{Child, Stdio};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use base64::Engine as _;

use crate::hub::{Hub, SendFn};
use crate::util::{command, run, run4, which};
use crate::Logger;

pub const RATE: u32 = 16000;
/// 80 ms of mono 16-bit samples.
pub const CHUNK: usize = 2560;
const PHONE_SINK: &str = "keydeck_phone";

// ---------------------------------------------------------------------------
// Routing
// ---------------------------------------------------------------------------

/// Sends all PC audio to a sink only the phone hears, and back.
pub trait RouteBackend: Send {
    fn name(&self) -> &'static str;
    fn enable(&mut self) -> Result<(), String>;
    fn disable(&mut self);
    /// Capture source for the current PC output (Pulse source name on Linux).
    fn monitor_source(&self, phone_only: bool) -> String;
}

struct RouterState {
    backend: Option<Box<dyn RouteBackend>>,
    enabled: bool,
    error: Option<String>,
}

pub struct AudioRouter {
    state: Mutex<RouterState>,
    log: Logger,
}

impl AudioRouter {
    pub fn detect(log: Logger) -> AudioRouter {
        let (backend, error): (Option<Box<dyn RouteBackend>>, Option<String>) =
            if !cfg!(target_os = "linux") {
                (
                    None,
                    Some("Linux only: PipeWire/PulseAudio".into()),
                )
            } else if which("pw-cli").is_some()
                && which("wpctl").is_some()
                && which("pw-dump").is_some()
            {
                (Some(Box::new(PipeWire::default())), None)
            } else if which("pactl").is_some() {
                (Some(Box::new(Pulse::default())), None)
            } else {
                (None, Some("no PipeWire (pw-cli/wpctl) or pactl".into()))
            };
        AudioRouter {
            state: Mutex::new(RouterState {
                backend,
                enabled: false,
                error,
            }),
            log,
        }
    }

    pub fn backend_name(&self) -> Option<&'static str> {
        self.state
            .lock()
            .unwrap()
            .backend
            .as_ref()
            .map(|b| b.name())
    }

    pub fn describe(&self) -> String {
        let state = self.state.lock().unwrap();
        match &state.backend {
            Some(backend) => backend.name().to_string(),
            None => format!(
                "unavailable ({})",
                state.error.as_deref().unwrap_or("no audio server tools")
            ),
        }
    }

    pub fn monitor_source(&self) -> String {
        let state = self.state.lock().unwrap();
        match &state.backend {
            Some(backend) => backend.monitor_source(state.enabled),
            None => "@DEFAULT_SINK@.monitor".into(),
        }
    }

    pub fn set_phone_only(&self, on: bool) -> bool {
        let mut state = self.state.lock().unwrap();
        let state = &mut *state;
        let Some(backend) = state.backend.as_mut() else {
            return false;
        };
        if on == state.enabled {
            return true;
        }
        let result = if on {
            backend.enable()
        } else {
            backend.disable();
            Ok(())
        };
        match result {
            Ok(()) => {
                state.enabled = on;
                (self.log)(&format!(
                    "[audio] phone only: {}",
                    if on { "on" } else { "off" }
                ));
                true
            }
            Err(error) => {
                (self.log)(&format!("[audio] phone only failed: {error}"));
                state.error = Some(error);
                false
            }
        }
    }

    /// Restore normal output (server stop).
    pub fn close(&self) {
        self.set_phone_only(false);
    }
}

impl Drop for AudioRouter {
    fn drop(&mut self) {
        self.close();
    }
}

fn pw_default_sink_name() -> Option<String> {
    let out = run4(&["pw-metadata", "-n", "default"]);
    let start = out.find("key:'default.audio.sink'")?;
    let rest = &out[start + "key:'default.audio.sink'".len()..];
    let rest = rest.trim_start().strip_prefix("value:'")?;
    let value = &rest[..rest.find('\'')?];
    let json: serde_json::Value = serde_json::from_str(value).ok()?;
    json.get("name")?.as_str().map(str::to_string)
}

fn pw_audio_sinks() -> Vec<(i64, String)> {
    let out = run(&["pw-dump"], Duration::from_secs(6));
    let Ok(serde_json::Value::Array(objects)) = serde_json::from_str::<serde_json::Value>(&out)
    else {
        return Vec::new();
    };
    objects
        .iter()
        .filter_map(|obj| {
            let props = obj.get("info")?.get("props")?;
            if props.get("media.class")?.as_str()? != "Audio/Sink" {
                return None;
            }
            let name = props
                .get("node.name")
                .and_then(|n| n.as_str())
                .unwrap_or_default();
            Some((obj.get("id")?.as_i64()?, name.to_string()))
        })
        .collect()
}

#[derive(Default)]
struct PipeWire {
    prev_default_id: Option<i64>,
    node_id: Option<i64>,
}

impl RouteBackend for PipeWire {
    fn name(&self) -> &'static str {
        "pipewire"
    }

    fn enable(&mut self) -> Result<(), String> {
        let prev_name = pw_default_sink_name();
        self.prev_default_id = pw_audio_sinks()
            .into_iter()
            .find(|(_, name)| Some(name) == prev_name.as_ref())
            .map(|(id, _)| id);
        run(
            &[
                "pw-cli",
                "create-node",
                "adapter",
                "{ factory.name = support.null-audio-sink node.name = keydeck_phone \
                 node.description = \"KeyDeck Phone\" media.class = Audio/Sink \
                 object.linger = true audio.position = [ FL FR ] }",
            ],
            Duration::from_secs(6),
        );
        for _ in 0..10 {
            self.node_id = pw_audio_sinks()
                .into_iter()
                .find(|(_, n)| n == PHONE_SINK)
                .map(|(id, _)| id);
            if self.node_id.is_some() {
                break;
            }
            thread::sleep(Duration::from_millis(200));
        }
        let Some(node) = self.node_id else {
            return Err("could not create KeyDeck Phone sink".into());
        };
        run4(&["wpctl", "set-default", &node.to_string()]);
        Ok(())
    }

    fn disable(&mut self) {
        if let Some(prev) = self.prev_default_id.take() {
            run4(&["wpctl", "set-default", &prev.to_string()]);
        }
        if let Some(node) = self.node_id.take() {
            run4(&["pw-cli", "destroy", &node.to_string()]);
        }
    }

    fn monitor_source(&self, phone_only: bool) -> String {
        if phone_only {
            return format!("{PHONE_SINK}.monitor");
        }
        format!(
            "{}.monitor",
            pw_default_sink_name().unwrap_or_else(|| "@DEFAULT_SINK@".into())
        )
    }
}

#[derive(Default)]
struct Pulse {
    prev_default: Option<String>,
    module_id: Option<String>,
}

fn pulse_move_all(sink: &str) {
    for line in run4(&["pactl", "list", "short", "sink-inputs"]).lines() {
        if let Some(id) = line.split_whitespace().next() {
            run4(&["pactl", "move-sink-input", id, sink]);
        }
    }
}

impl RouteBackend for Pulse {
    fn name(&self) -> &'static str {
        "pulse"
    }

    fn enable(&mut self) -> Result<(), String> {
        self.prev_default = Some(run4(&["pactl", "get-default-sink"]).trim().to_string());
        let module = run4(&[
            "pactl",
            "load-module",
            "module-null-sink",
            "sink_name=keydeck_phone",
            "sink_properties=device.description=KeyDeckPhone",
        ])
        .trim()
        .to_string();
        if module.is_empty() || !module.bytes().all(|b| b.is_ascii_digit()) {
            return Err("cannot load module-null-sink".into());
        }
        self.module_id = Some(module);
        pulse_move_all(PHONE_SINK);
        run4(&["pactl", "set-default-sink", PHONE_SINK]);
        Ok(())
    }

    fn disable(&mut self) {
        if let Some(prev) = self.prev_default.as_deref().filter(|p| !p.is_empty()) {
            pulse_move_all(prev);
            run4(&["pactl", "set-default-sink", prev]);
        }
        if let Some(module) = self.module_id.take() {
            run4(&["pactl", "unload-module", &module]);
        }
    }

    fn monitor_source(&self, phone_only: bool) -> String {
        if phone_only {
            return format!("{PHONE_SINK}.monitor");
        }
        let name = run4(&["pactl", "get-default-sink"]).trim().to_string();
        format!(
            "{}.monitor",
            if name.is_empty() {
                "@DEFAULT_SINK@"
            } else {
                &name
            }
        )
    }
}

// ---------------------------------------------------------------------------
// Capture + streaming
// ---------------------------------------------------------------------------

pub struct AudioStreamer {
    router: Arc<AudioRouter>,
    hub: Arc<Hub>,
    child: Arc<Mutex<Option<Child>>>,
    available: bool,
}

impl AudioStreamer {
    pub fn new(router: Arc<AudioRouter>) -> AudioStreamer {
        #[cfg(any(windows, target_os = "macos"))]
        let available = crate::audio_native::unavailable().is_none();
        #[cfg(not(any(windows, target_os = "macos")))]
        let available = which("ffmpeg").is_some() && router.backend_name().is_some();
        AudioStreamer {
            router,
            hub: Arc::default(),
            child: Arc::default(),
            available,
        }
    }

    pub fn available(&self) -> bool {
        self.available
    }

    #[cfg(any(windows, target_os = "macos"))]
    pub fn describe(&self) -> String {
        match crate::audio_native::unavailable() {
            None => crate::audio_native::name().into(),
            Some(why) => format!("unavailable ({why})"),
        }
    }

    #[cfg(not(any(windows, target_os = "macos")))]
    pub fn describe(&self) -> String {
        match self.router.backend_name() {
            Some(name) if self.available => format!("ffmpeg ({name} monitor)"),
            _ => "unavailable (ffmpeg or audio server tools missing)".into(),
        }
    }

    pub fn subscribe(&self, key: u64, send: SendFn) {
        if !self.available {
            return;
        }
        let (router, hub, child) = (self.router.clone(), self.hub.clone(), self.child.clone());
        self.hub.subscribe(key, send, move || {
            thread::Builder::new()
                .name("keydeck-audio".into())
                .spawn(move || {
                    #[cfg(any(windows, target_os = "macos"))]
                    {
                        let _ = child;
                        crate::audio_native::capture_loop(hub, router.log.clone())
                    }
                    #[cfg(not(any(windows, target_os = "macos")))]
                    capture_loop(router, hub, child)
                })
                .expect("spawn audio thread")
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

pub(crate) fn stop_child(slot: &Mutex<Option<Child>>) {
    if let Some(mut child) = slot.lock().unwrap().take() {
        let _ = child.kill();
        let _ = child.wait();
    }
}

/// One `a` message with `chunk` of PCM16 at [`RATE`].
pub(crate) fn payload(chunk: &[u8]) -> String {
    format!(
        "{{\"t\": \"a\", \"r\": {RATE}, \"d\": \"{}\"}}",
        base64::engine::general_purpose::STANDARD.encode(chunk)
    )
}

/// Linux capture: ffmpeg on the monitor of the current output.
#[cfg_attr(any(windows, target_os = "macos"), allow(dead_code))]
fn capture_loop(router: Arc<AudioRouter>, hub: Arc<Hub>, slot: Arc<Mutex<Option<Child>>>) {
    let mut reader: Option<std::process::ChildStdout> = None;
    let mut source_key = String::new();
    let mut source = String::new();
    let mut source_at = Instant::now() - Duration::from_secs(60);
    let mut buffer = Vec::with_capacity(CHUNK);
    while let Some(subscribers) = hub.snapshot_or_stop(|| stop_child(&slot)) {
        // The default output can change; look it up again every 2 s.
        if source_at.elapsed() > Duration::from_secs(2) {
            source = router.monitor_source();
            source_at = Instant::now();
        }
        let exited = slot
            .lock()
            .unwrap()
            .as_mut()
            .is_none_or(|c| !matches!(c.try_wait(), Ok(None)));
        if reader.is_none() || source_key != source || exited {
            stop_child(&slot);
            let spawned = command("ffmpeg")
                .args([
                    "-loglevel",
                    "error",
                    "-nostdin",
                    "-f",
                    "pulse",
                    "-i",
                    &source,
                ])
                .args([
                    "-ac",
                    "1",
                    "-ar",
                    &RATE.to_string(),
                    "-f",
                    "s16le",
                    "-acodec",
                    "pcm_s16le",
                    "pipe:1",
                ])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn();
            match spawned {
                Ok(mut child) => {
                    reader = child.stdout.take();
                    *slot.lock().unwrap() = Some(child);
                    source_key = source.clone();
                    buffer.clear();
                }
                Err(_) => {
                    reader = None;
                    thread::sleep(Duration::from_millis(500));
                    continue;
                }
            }
        }
        let Some(out) = reader.as_mut() else { continue };
        let mut tmp = [0u8; CHUNK];
        while buffer.len() < CHUNK {
            match out.read(&mut tmp[..CHUNK - buffer.len()]) {
                Ok(0) | Err(_) => break,
                Ok(n) => buffer.extend_from_slice(&tmp[..n]),
            }
        }
        if buffer.len() < CHUNK {
            reader = None;
            stop_child(&slot);
            thread::sleep(Duration::from_millis(200));
            continue;
        }
        let payload = payload(&buffer[..CHUNK]);
        buffer.drain(..CHUNK);
        hub.broadcast(&subscribers, &payload);
    }
}
