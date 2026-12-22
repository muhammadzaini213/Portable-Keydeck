//! macOS input through Quartz CoreGraphics events (needs Accessibility).

use std::collections::BTreeSet;
use std::ffi::c_void;

use super::codes::mac_keycode;
use super::padkeys::PadKeys;
use super::Backend;

#[repr(C)]
#[derive(Clone, Copy)]
struct CGPoint {
    x: f64,
    y: f64,
}

type CGEventRef = *mut c_void;

#[link(name = "CoreGraphics", kind = "framework")]
extern "C" {
    fn CGEventCreate(source: *const c_void) -> CGEventRef;
    fn CGEventCreateMouseEvent(
        source: *const c_void,
        kind: u32,
        point: CGPoint,
        button: u32,
    ) -> CGEventRef;
    fn CGEventCreateKeyboardEvent(source: *const c_void, key: u16, down: bool) -> CGEventRef;
    fn CGEventCreateScrollWheelEvent(
        source: *const c_void,
        units: u32,
        count: u32,
        wheel1: i32,
        ...
    ) -> CGEventRef;
    fn CGEventPost(tap: u32, event: CGEventRef);
    fn CGEventGetLocation(event: CGEventRef) -> CGPoint;
    fn CGWarpMouseCursorPosition(point: CGPoint) -> i32;
    fn CGMainDisplayID() -> u32;
    fn CGDisplayPixelsWide(display: u32) -> usize;
    fn CGDisplayPixelsHigh(display: u32) -> usize;
}

#[link(name = "CoreFoundation", kind = "framework")]
extern "C" {
    fn CFRelease(object: *const c_void);
}

const LEFT_DOWN: u32 = 1;
const LEFT_UP: u32 = 2;
const RIGHT_DOWN: u32 = 3;
const RIGHT_UP: u32 = 4;
const MOVED: u32 = 5;
const LEFT_DRAGGED: u32 = 6;
const OTHER_DOWN: u32 = 25;
const OTHER_UP: u32 = 26;

pub struct MacInput {
    screen_w: f64,
    screen_h: f64,
    keys_down: BTreeSet<u16>,
    buttons_down: BTreeSet<&'static str>,
    left_down: bool,
    pad_keys: PadKeys,
}

/// Main display size in points.
pub fn main_display_size() -> (usize, usize) {
    unsafe {
        let display = CGMainDisplayID();
        (CGDisplayPixelsWide(display), CGDisplayPixelsHigh(display))
    }
}

fn post(event: CGEventRef) {
    if event.is_null() {
        return;
    }
    unsafe {
        CGEventPost(0, event);
        CFRelease(event);
    }
}

fn mouse_event(kind: u32, x: f64, y: f64, button: u32) {
    post(unsafe { CGEventCreateMouseEvent(std::ptr::null(), kind, CGPoint { x, y }, button) });
}

fn current_pos() -> (f64, f64) {
    unsafe {
        let event = CGEventCreate(std::ptr::null());
        if event.is_null() {
            return (0.0, 0.0);
        }
        let point = CGEventGetLocation(event);
        CFRelease(event);
        (point.x, point.y)
    }
}

fn key_event(key: u16, down: bool) {
    post(unsafe { CGEventCreateKeyboardEvent(std::ptr::null(), key, down) });
}

impl MacInput {
    pub fn new() -> Result<Self, String> {
        let (w, h) = main_display_size();
        Ok(MacInput {
            screen_w: w.max(1) as f64,
            screen_h: h.max(1) as f64,
            keys_down: BTreeSet::new(),
            buttons_down: BTreeSet::new(),
            left_down: false,
            pad_keys: PadKeys::default(),
        })
    }
}

impl Backend for MacInput {
    fn key(&mut self, code: i64, down: bool) {
        let Some(key) = mac_keycode(code) else { return };
        key_event(key, down);
        if down {
            self.keys_down.insert(key);
        } else {
            self.keys_down.remove(&key);
        }
    }

    fn move_rel(&mut self, dx: i32, dy: i32) {
        let (x, y) = current_pos();
        let kind = if self.left_down { LEFT_DRAGGED } else { MOVED };
        mouse_event(kind, x + dx as f64, y + dy as f64, 0);
    }

    fn button(&mut self, name: &str, down: bool) {
        let (x, y) = current_pos();
        let name = match name {
            "l" => {
                mouse_event(if down { LEFT_DOWN } else { LEFT_UP }, x, y, 0);
                self.left_down = down;
                "l"
            }
            "r" => {
                mouse_event(if down { RIGHT_DOWN } else { RIGHT_UP }, x, y, 1);
                "r"
            }
            "m" => {
                mouse_event(if down { OTHER_DOWN } else { OTHER_UP }, x, y, 2);
                "m"
            }
            _ => return,
        };
        if down {
            self.buttons_down.insert(name);
        } else {
            self.buttons_down.remove(name);
        }
    }

    fn pointer(&mut self, x: f64, y: f64, down: Option<bool>) {
        let px = x * (self.screen_w - 1.0);
        let py = y * (self.screen_h - 1.0);
        unsafe {
            CGWarpMouseCursorPosition(CGPoint { x: px, y: py });
        }
        match down {
            Some(true) => {
                mouse_event(LEFT_DOWN, px, py, 0);
                self.left_down = true;
            }
            Some(false) => {
                mouse_event(LEFT_UP, px, py, 0);
                self.left_down = false;
            }
            None => mouse_event(MOVED, px, py, 0),
        }
    }

    fn wheel(&mut self, steps: i32) {
        // kCGScrollEventUnitLine = 1, one wheel axis.
        post(unsafe { CGEventCreateScrollWheelEvent(std::ptr::null(), 1, 1, steps) });
    }

    /// macOS has no public virtual gamepad API.
    fn gamepad(&mut self, mask: i64, x: f64, y: f64) {
        for (key, down) in self.pad_keys.update(mask, x, y) {
            self.key(key as i64, down);
        }
    }

    fn release_all(&mut self) {
        self.gamepad(0, 0.0, 0.0);
        let (x, y) = current_pos();
        for key in std::mem::take(&mut self.keys_down) {
            key_event(key, false);
        }
        if self.left_down {
            mouse_event(LEFT_UP, x, y, 0);
            self.left_down = false;
        }
        for name in std::mem::take(&mut self.buttons_down) {
            match name {
                "r" => mouse_event(RIGHT_UP, x, y, 1),
                "m" => mouse_event(OTHER_UP, x, y, 2),
                _ => {}
            }
        }
    }

    fn close(&mut self) {
        self.release_all();
    }
}
