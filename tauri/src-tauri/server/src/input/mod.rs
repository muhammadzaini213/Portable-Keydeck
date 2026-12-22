//! Virtual input: the phone's key, mouse, touch and gamepad events become
//! real input on this PC through a per-OS backend.
//!
//! * Linux: `/dev/uinput` devices (KeyDeck Keyboard, Mouse, Touch, Gamepad)
//! * Windows: `SendInput`, and a virtual Xbox 360 pad through ViGEmBus
//! * macOS: Quartz `CGEvent`s
//!
//! Without a virtual gamepad (macOS, or Windows without ViGEmBus) the pad
//! presses keyboard keys (`padkeys.rs`).
//!
//! [`Deck`] does the clamping and range checks shared by every backend, then
//! hands the event to the backend.

pub mod codes;
#[cfg(any(windows, target_os = "macos", test))]
mod padkeys;
mod uinput;

#[cfg(target_os = "macos")]
mod macos;
#[cfg(windows)]
mod windows;

use std::path::Path;
use std::sync::Mutex;

use crate::Logger;

#[cfg(target_os = "macos")]
pub use macos::main_display_size as macos_display_size;
pub use uinput::{Device, EventLog};

pub const KEYBOARD_NAME: &str = "KeyDeck Keyboard";
pub const MOUSE_NAME: &str = "KeyDeck Mouse";
pub const TOUCH_NAME: &str = "KeyDeck Touch";
pub const GAMEPAD_NAME: &str = "KeyDeck Gamepad";
#[cfg(any(windows, target_os = "macos"))]
const GAMEPAD_AS_KEYS: &str = "keyboard keys";

/// One platform's way to inject input. Values are already clamped by [`Deck`].
pub trait Backend: Send {
    fn key(&mut self, code: i64, down: bool);
    fn move_rel(&mut self, dx: i32, dy: i32);
    fn button(&mut self, name: &str, down: bool);
    /// Absolute pointer in 0..1 screen coordinates; `down` presses or
    /// releases the left button at that point.
    fn pointer(&mut self, x: f64, y: f64, down: Option<bool>);
    fn wheel(&mut self, steps: i32);
    /// Button mask (0..0x1FFF) and left stick (-32768..32767).
    fn gamepad(&mut self, _mask: i64, _x: f64, _y: f64) {}
    fn release_all(&mut self);
    /// Release everything and remove the virtual devices.
    fn close(&mut self);
}

/// Accepts everything and does nothing (`--dry-run`).
struct NullBackend;

impl Backend for NullBackend {
    fn key(&mut self, _: i64, _: bool) {}
    fn move_rel(&mut self, _: i32, _: i32) {}
    fn button(&mut self, _: &str, _: bool) {}
    fn pointer(&mut self, _: f64, _: f64, _: Option<bool>) {}
    fn wheel(&mut self, _: i32) {}
    fn release_all(&mut self) {}
    fn close(&mut self) {}
}

/// Python-style `min`/`max`: the first argument wins ties and NaN comparisons.
fn py_min(a: f64, b: f64) -> f64 {
    if b < a {
        b
    } else {
        a
    }
}

fn py_max(a: f64, b: f64) -> f64 {
    if b > a {
        b
    } else {
        a
    }
}

pub struct Deck {
    backend: Mutex<Box<dyn Backend>>,
    pub description: &'static str,
    /// The virtual gamepad, or what stands in for it.
    pub gamepad_name: Option<&'static str>,
}

impl Deck {
    /// Open the input backend for this OS. `dry_run` creates no devices; with
    /// `event_log` the Linux uinput logic runs against a file instead of
    /// `/dev/uinput` on every OS (used by the protocol tests).
    pub fn open(dry_run: bool, event_log: Option<&Path>, log: Logger) -> Result<Deck, String> {
        if let Some(path) = event_log {
            let sink =
                EventLog::create(path).map_err(|e| format!("event log {}: {e}", path.display()))?;
            return Ok(Deck::with_backend(
                Box::new(uinput::UinputDeck::new(sink, log)),
                "event log (uinput logic)",
                Some(GAMEPAD_NAME),
            ));
        }
        if dry_run {
            return Ok(Deck::with_backend(
                Box::new(NullBackend),
                "dry-run",
                cfg!(target_os = "linux").then_some(GAMEPAD_NAME),
            ));
        }
        #[cfg(target_os = "linux")]
        {
            let deck = uinput::open_devices(log)?;
            Ok(Deck::with_backend(Box::new(deck), "uinput", Some(GAMEPAD_NAME)))
        }
        #[cfg(windows)]
        {
            let backend = windows::WindowsInput::new(&log);
            let gamepad = backend.gamepad_name();
            Ok(Deck::with_backend(
                Box::new(backend),
                "Windows SendInput",
                Some(gamepad),
            ))
        }
        #[cfg(target_os = "macos")]
        {
            let _ = log;
            let backend = macos::MacInput::new().map_err(|e| {
                format!("Cannot start virtual input on this system: {e}\nOn macOS allow Accessibility for KeyDeck.")
            })?;
            Ok(Deck::with_backend(
                Box::new(backend),
                "macOS Quartz events",
                Some(GAMEPAD_AS_KEYS),
            ))
        }
        #[cfg(not(any(target_os = "linux", windows, target_os = "macos")))]
        {
            let _ = log;
            Err("Unsupported platform for virtual input".into())
        }
    }

    pub fn with_backend(
        backend: Box<dyn Backend>,
        description: &'static str,
        gamepad_name: Option<&'static str>,
    ) -> Deck {
        Deck {
            backend: Mutex::new(backend),
            description,
            gamepad_name,
        }
    }

    fn with<R>(&self, f: impl FnOnce(&mut dyn Backend) -> R) -> R {
        let mut guard = self.backend.lock().unwrap_or_else(|p| p.into_inner());
        f(guard.as_mut())
    }

    pub fn key(&self, code: i64, down: bool) {
        self.with(|b| b.key(code, down));
    }

    pub fn move_rel(&self, dx: i64, dy: i64) {
        let dx = dx.clamp(-32767, 32767) as i32;
        let dy = dy.clamp(-32767, 32767) as i32;
        if dx == 0 && dy == 0 {
            return;
        }
        self.with(|b| b.move_rel(dx, dy));
    }

    pub fn button(&self, name: &str, down: bool) {
        if codes::button_code(name).is_none() {
            return;
        }
        self.with(|b| b.button(name, down));
    }

    pub fn pointer(&self, x: f64, y: f64, down: Option<bool>) {
        let nx = py_max(0.0, py_min(1.0, x));
        let ny = py_max(0.0, py_min(1.0, y));
        self.with(|b| b.pointer(nx, ny, down));
    }

    pub fn wheel(&self, steps: i64) {
        let steps = steps.clamp(-50, 50) as i32;
        if steps == 0 {
            return;
        }
        self.with(|b| b.wheel(steps));
    }

    pub fn gamepad(&self, mask: i64, x: f64, y: f64) {
        let mask = mask & 0x1FFF;
        let x = py_max(-32768.0, py_min(32767.0, x * 32767.0));
        let y = py_max(-32768.0, py_min(32767.0, y * 32767.0));
        self.with(|b| b.gamepad(mask, x, y));
    }

    pub fn release_all(&self) {
        self.with(|b| b.release_all());
    }

    pub fn close(&self) {
        self.with(|b| b.close());
    }
}

impl Drop for Deck {
    fn drop(&mut self) {
        self.close();
    }
}
