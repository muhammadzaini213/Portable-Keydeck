//! Windows input through `SendInput` (keyboard, relative and absolute mouse)
//! and a virtual Xbox 360 pad through the ViGEmBus driver.

use std::collections::BTreeSet;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYEVENTF_KEYUP,
    MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
    MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP,
    MOUSEEVENTF_WHEEL, MOUSEINPUT,
};

use super::codes::{windows_vk, GAMEPAD_BIT_FAST_FORWARD};
use super::padkeys::PadKeys;
use super::Backend;
use crate::Logger;

/// The pad's driver handles work from any thread, and `Deck` keeps the
/// backend behind a mutex.
struct Pad(vigem_client::Xbox360Wired<vigem_client::Client>);
unsafe impl Send for Pad {}

impl Pad {
    fn plug_in() -> Result<Pad, vigem_client::Error> {
        let client = vigem_client::Client::connect()?;
        let id = vigem_client::TargetId::XBOX360_WIRED;
        let mut target = vigem_client::Xbox360Wired::new(client, id);
        target.plugin()?;
        target.wait_ready()?;
        Ok(Pad(target))
    }

    fn update(&mut self, mask: i64, x: f64, y: f64) {
        let mut raw = 0u16;
        for (bit, button) in PAD_BUTTONS {
            if mask & bit != 0 {
                raw |= button;
            }
        }
        let _ = self.0.update(&vigem_client::XGamepad {
            buttons: vigem_client::XButtons { raw },
            thumb_lx: x as i16,
            // The phone's y grows downwards, XInput's upwards.
            thumb_ly: (-y).clamp(-32768.0, 32767.0) as i16,
            ..Default::default()
        });
    }
}

/// Gamepad mask bit -> Xbox button, at the same places as the PlayStation ones.
const PAD_BUTTONS: [(i64, u16); 12] = {
    use vigem_client::XButtons as X;
    [
        (1 << 0, X::Y),    // Triangle
        (1 << 1, X::B),    // Circle
        (1 << 2, X::A),    // Cross
        (1 << 3, X::X),    // Square
        (1 << 4, X::LB),   // L
        (1 << 5, X::RB),   // R
        (1 << 6, X::BACK), // Select
        (1 << 7, X::START),
        (1 << 8, X::UP),
        (1 << 9, X::DOWN),
        (1 << 10, X::LEFT),
        (1 << 11, X::RIGHT),
    ]
};

pub struct WindowsInput {
    /// `None` without ViGEmBus: the gamepad presses keys instead.
    pad: Option<Pad>,
    pad_keys: PadKeys,
    keys_down: BTreeSet<u16>,
    buttons_down: BTreeSet<&'static str>,
}

fn button_flags(name: &str, down: bool) -> Option<(&'static str, u32)> {
    Some(match (name, down) {
        ("l", true) => ("l", MOUSEEVENTF_LEFTDOWN),
        ("l", false) => ("l", MOUSEEVENTF_LEFTUP),
        ("r", true) => ("r", MOUSEEVENTF_RIGHTDOWN),
        ("r", false) => ("r", MOUSEEVENTF_RIGHTUP),
        ("m", true) => ("m", MOUSEEVENTF_MIDDLEDOWN),
        ("m", false) => ("m", MOUSEEVENTF_MIDDLEUP),
        _ => return None,
    })
}

fn send(input: INPUT) {
    unsafe {
        SendInput(1, &input, std::mem::size_of::<INPUT>() as i32);
    }
}

fn send_mouse(flags: u32, dx: i32, dy: i32, data: i32) {
    send(INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                mouseData: data as u32,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    });
}

fn send_key(vk: u16, down: bool) {
    send(INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: vk,
                wScan: 0,
                dwFlags: if down { 0 } else { KEYEVENTF_KEYUP },
                time: 0,
                dwExtraInfo: 0,
            },
        },
    });
}

impl WindowsInput {
    pub fn new(log: &Logger) -> Self {
        let pad = match Pad::plug_in() {
            Ok(pad) => Some(pad),
            Err(vigem_client::Error::BusNotFound) => {
                log(
                    "[deck] ViGEmBus driver not installed: the gamepad presses keyboard keys. \
                     Install ViGEmBus and restart the receiver for a virtual Xbox 360 pad.",
                );
                None
            }
            Err(error) => {
                log(&format!(
                    "[deck] virtual Xbox 360 pad failed ({error}): the gamepad presses keyboard keys"
                ));
                None
            }
        };
        WindowsInput {
            pad,
            pad_keys: PadKeys::default(),
            keys_down: BTreeSet::new(),
            buttons_down: BTreeSet::new(),
        }
    }

    pub fn gamepad_name(&self) -> &'static str {
        match self.pad {
            Some(_) => "Xbox 360 pad (ViGEmBus)",
            None => super::GAMEPAD_AS_KEYS,
        }
    }
}

impl Backend for WindowsInput {
    fn key(&mut self, code: i64, down: bool) {
        let Some(vk) = windows_vk(code) else { return };
        send_key(vk, down);
        if down {
            self.keys_down.insert(vk);
        } else {
            self.keys_down.remove(&vk);
        }
    }

    fn move_rel(&mut self, dx: i32, dy: i32) {
        send_mouse(MOUSEEVENTF_MOVE, dx, dy, 0);
    }

    fn button(&mut self, name: &str, down: bool) {
        let Some((name, flags)) = button_flags(name, down) else {
            return;
        };
        send_mouse(flags, 0, 0, 0);
        if down {
            self.buttons_down.insert(name);
        } else {
            self.buttons_down.remove(name);
        }
    }

    fn pointer(&mut self, x: f64, y: f64, down: Option<bool>) {
        let mut flags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE;
        match down {
            Some(true) => flags |= MOUSEEVENTF_LEFTDOWN,
            Some(false) => flags |= MOUSEEVENTF_LEFTUP,
            None => {}
        }
        let ax = (x * 65535.0).round_ties_even() as i32;
        let ay = (y * 65535.0).round_ties_even() as i32;
        send_mouse(flags, ax, ay, 0);
    }

    fn wheel(&mut self, steps: i32) {
        send_mouse(MOUSEEVENTF_WHEEL, 0, 0, steps * 120);
    }

    fn gamepad(&mut self, mask: i64, x: f64, y: f64) {
        // With a real pad only fast-forward is a key (Space), as on Linux.
        let changes = match self.pad.as_mut() {
            Some(pad) => {
                pad.update(mask, x, y);
                self.pad_keys.update(mask & GAMEPAD_BIT_FAST_FORWARD, 0.0, 0.0)
            }
            None => self.pad_keys.update(mask, x, y),
        };
        for (key, down) in changes {
            self.key(key as i64, down);
        }
    }

    fn release_all(&mut self) {
        self.gamepad(0, 0.0, 0.0);
        for vk in std::mem::take(&mut self.keys_down) {
            send_key(vk, false);
        }
        for name in std::mem::take(&mut self.buttons_down) {
            if let Some((_, flags)) = button_flags(name, false) {
                send_mouse(flags, 0, 0, 0);
            }
        }
    }

    fn close(&mut self) {
        self.release_all();
        // Dropping the pad unplugs it.
        self.pad = None;
    }
}
