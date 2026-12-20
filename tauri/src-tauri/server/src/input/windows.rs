//! Windows input through `SendInput` (keyboard, relative and absolute mouse).

use std::collections::BTreeSet;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYEVENTF_KEYUP,
    MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
    MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP,
    MOUSEEVENTF_WHEEL, MOUSEINPUT,
};

use super::codes::windows_vk;
use super::Backend;

pub struct WindowsInput {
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
    pub fn new() -> Self {
        WindowsInput {
            keys_down: BTreeSet::new(),
            buttons_down: BTreeSet::new(),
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

    fn release_all(&mut self) {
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
    }
}
