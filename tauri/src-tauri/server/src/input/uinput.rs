//! Linux uinput logic: which events each protocol message produces on the
//! four virtual devices. The same logic writes either to `/dev/uinput`
//! ([`UinputFds`], Linux only) or to a text log ([`EventLog`], any OS) so the
//! protocol tests can compare event streams.

use std::collections::BTreeSet;
use std::fs::File;
use std::io::{self, BufWriter, Write};
use std::path::Path;

use super::codes::*;
use super::Backend;
use crate::Logger;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Device {
    Keyboard,
    Mouse,
    Touch,
    Gamepad,
}

impl Device {
    pub fn label(self) -> &'static str {
        match self {
            Device::Keyboard => "keyboard",
            Device::Mouse => "mouse",
            Device::Touch => "touch",
            Device::Gamepad => "gamepad",
        }
    }
}

/// Where the events go. `write` sends the events followed by SYN_REPORT.
pub trait Sink: Send {
    fn has(&self, device: Device) -> bool;
    fn write(&mut self, device: Device, events: &[(u16, u16, i32)]) -> io::Result<()>;
    fn destroy(&mut self) {}
}

/// Text log, one event per line: `<device> <type> <code> <value>`.
pub struct EventLog {
    out: BufWriter<File>,
}

impl EventLog {
    pub fn create(path: &Path) -> io::Result<EventLog> {
        Ok(EventLog {
            out: BufWriter::new(File::create(path)?),
        })
    }
}

impl Sink for EventLog {
    fn has(&self, _device: Device) -> bool {
        true
    }

    fn write(&mut self, device: Device, events: &[(u16, u16, i32)]) -> io::Result<()> {
        let name = device.label();
        for (kind, code, value) in events {
            writeln!(self.out, "{name} {kind} {code} {value}")?;
        }
        writeln!(self.out, "{name} {EV_SYN} {SYN_REPORT} 0")?;
        self.out.flush()
    }
}

/// Python-style round(): halves go to the even neighbour.
fn py_round(value: f64) -> i32 {
    value.round_ties_even() as i32
}

pub struct UinputDeck<S: Sink> {
    sink: S,
    log: Logger,
    keys_down: BTreeSet<u16>,
    buttons_down: BTreeSet<u16>,
    pointer_down: bool,
    gamepad_keys: [(u16, i32); GAMEPAD_BUTTON_MAP.len()],
    gamepad_axes: [(u16, i32); GAMEPAD_AXES.len()],
    gamepad_ff: bool,
    closed: bool,
}

impl<S: Sink> UinputDeck<S> {
    pub fn new(sink: S, log: Logger) -> Self {
        let mut gamepad_keys = [(0u16, 0i32); GAMEPAD_BUTTON_MAP.len()];
        for (slot, (_, code)) in gamepad_keys.iter_mut().zip(GAMEPAD_BUTTON_MAP) {
            *slot = (code, 0);
        }
        let mut gamepad_axes = [(0u16, 0i32); GAMEPAD_AXES.len()];
        for (slot, (code, _, _)) in gamepad_axes.iter_mut().zip(GAMEPAD_AXES) {
            *slot = (code, 0);
        }
        UinputDeck {
            sink,
            log,
            keys_down: BTreeSet::new(),
            buttons_down: BTreeSet::new(),
            pointer_down: false,
            gamepad_keys,
            gamepad_axes,
            gamepad_ff: false,
            closed: false,
        }
    }

    fn send(&mut self, device: Device, events: &[(u16, u16, i32)]) {
        if !self.sink.has(device) {
            return;
        }
        if let Err(exc) = self.sink.write(device, events) {
            (self.log)(&format!("[deck] {} write failed: {exc}", device.label()));
        }
    }
}

impl<S: Sink> Backend for UinputDeck<S> {
    fn key(&mut self, code: i64, down: bool) {
        if !is_keyboard_key(code) {
            return;
        }
        let code = code as u16;
        if down {
            self.keys_down.insert(code);
        } else if !self.keys_down.remove(&code) {
            return;
        }
        self.send(Device::Keyboard, &[(EV_KEY, code, down as i32)]);
    }

    fn move_rel(&mut self, dx: i32, dy: i32) {
        let mut events = Vec::with_capacity(2);
        if dx != 0 {
            events.push((EV_REL, REL_X, dx));
        }
        if dy != 0 {
            events.push((EV_REL, REL_Y, dy));
        }
        self.send(Device::Mouse, &events);
    }

    fn button(&mut self, name: &str, down: bool) {
        let Some(code) = button_code(name) else {
            return;
        };
        if down {
            self.buttons_down.insert(code);
        } else if !self.buttons_down.remove(&code) {
            return;
        }
        self.send(Device::Mouse, &[(EV_KEY, code, down as i32)]);
    }

    fn pointer(&mut self, x: f64, y: f64, down: Option<bool>) {
        if !self.sink.has(Device::Touch) {
            return;
        }
        let mut events = vec![
            (EV_ABS, ABS_X, py_round(x * 32767.0)),
            (EV_ABS, ABS_Y, py_round(y * 32767.0)),
        ];
        if let Some(state) = down {
            events.push((EV_KEY, BTN_LEFT, state as i32));
            self.pointer_down = state;
        }
        self.send(Device::Touch, &events);
    }

    fn wheel(&mut self, steps: i32) {
        self.send(Device::Mouse, &[(EV_REL, REL_WHEEL, steps)]);
    }

    fn gamepad(&mut self, mask: i64, x: f64, y: f64) {
        let fast_forward = mask & GAMEPAD_BIT_FAST_FORWARD != 0;
        if self.sink.has(Device::Gamepad) {
            let mut events = Vec::new();
            for ((bit, _), slot) in GAMEPAD_BUTTON_MAP.iter().zip(self.gamepad_keys.iter_mut()) {
                let value = (mask & bit != 0) as i32;
                if slot.1 != value {
                    slot.1 = value;
                    events.push((EV_KEY, slot.0, value));
                }
            }
            let flag = |bit: i64| (mask & bit != 0) as i32;
            let targets = [
                py_round(x),
                py_round(y),
                0,
                0,
                0,
                0,
                flag(GAMEPAD_BIT_RIGHT) - flag(GAMEPAD_BIT_LEFT),
                flag(GAMEPAD_BIT_DOWN) - flag(GAMEPAD_BIT_UP),
            ];
            for (slot, value) in self.gamepad_axes.iter_mut().zip(targets) {
                if slot.1 != value {
                    slot.1 = value;
                    events.push((EV_ABS, slot.0, value));
                }
            }
            // Like the original server this always writes, so an unchanged
            // state still produces a lone SYN_REPORT.
            self.send(Device::Gamepad, &events);
        }
        if self.gamepad_ff != fast_forward {
            self.gamepad_ff = fast_forward;
            // Fast-forward = hold Space on the KeyDeck Keyboard device.
            self.key(KEY_SPACE as i64, fast_forward);
        }
    }

    fn release_all(&mut self) {
        self.gamepad(0, 0.0, 0.0);
        let keys: Vec<u16> = self.keys_down.iter().copied().collect();
        for code in keys {
            self.key(code as i64, false);
        }
        let buttons: Vec<u16> = self.buttons_down.iter().rev().copied().collect();
        for code in buttons {
            if let Some(name) = button_name(code) {
                self.button(name, false);
            }
        }
        if self.pointer_down {
            self.pointer_down = false;
            if self.sink.has(Device::Touch) {
                let _ = self.sink.write(Device::Touch, &[(EV_KEY, BTN_LEFT, 0)]);
            }
        }
    }

    fn close(&mut self) {
        if self.closed {
            return;
        }
        self.release_all();
        self.sink.destroy();
        self.closed = true;
    }
}

// ---------------------------------------------------------------------------
// /dev/uinput devices (Linux)
// ---------------------------------------------------------------------------

#[cfg(target_os = "linux")]
pub use linux::open_devices;

#[cfg(target_os = "linux")]
mod linux {
    use std::ffi::CString;
    use std::io;
    use std::thread;
    use std::time::Duration;

    use super::super::codes::*;
    use super::super::{GAMEPAD_NAME, KEYBOARD_NAME, MOUSE_NAME, TOUCH_NAME};
    use super::{Device, Sink, UinputDeck};
    use crate::Logger;

    const BUS_USB: u16 = 0x0003;
    const VENDOR_ID: u16 = 0x1D6B;
    const KEYBOARD_PRODUCT_ID: u16 = 0x4B44; // "KD"
    const MOUSE_PRODUCT_ID: u16 = 0x4D44; // "MD"
    const TOUCH_PRODUCT_ID: u16 = 0x5444; // "TD"
    const GAMEPAD_PRODUCT_ID: u16 = 0x4744; // "GD"
    const VERSION: u16 = 0x0100;
    const INPUT_PROP_POINTER: u32 = 0x00;

    #[repr(C)]
    struct InputId {
        bustype: u16,
        vendor: u16,
        product: u16,
        version: u16,
    }

    #[repr(C)]
    struct UinputSetup {
        id: InputId,
        name: [u8; 80],
        ff_effects_max: u32,
    }

    #[repr(C)]
    struct UinputAbsSetup {
        code: u16,
        _pad: u16,
        value: i32,
        minimum: i32,
        maximum: i32,
        fuzz: i32,
        flat: i32,
        resolution: i32,
    }

    #[repr(C)]
    struct InputEvent {
        time: libc::timeval,
        kind: u16,
        code: u16,
        value: i32,
    }

    const fn ioc(dir: u64, nr: u64, size: usize) -> u64 {
        (dir << 30) | ((size as u64) << 16) | ((b'U' as u64) << 8) | nr
    }
    const UI_DEV_CREATE: u64 = ioc(0, 1, 0);
    const UI_DEV_DESTROY: u64 = ioc(0, 2, 0);
    const UI_DEV_SETUP: u64 = ioc(1, 3, std::mem::size_of::<UinputSetup>());
    const UI_ABS_SETUP: u64 = ioc(1, 4, std::mem::size_of::<UinputAbsSetup>());
    const UI_SET_EVBIT: u64 = ioc(1, 100, 4);
    const UI_SET_KEYBIT: u64 = ioc(1, 101, 4);
    const UI_SET_RELBIT: u64 = ioc(1, 102, 4);
    const UI_SET_ABSBIT: u64 = ioc(1, 103, 4);
    const UI_SET_PROPBIT: u64 = ioc(1, 110, 4);

    const _: () = assert!(std::mem::size_of::<UinputSetup>() == 92);
    const _: () = assert!(std::mem::size_of::<UinputAbsSetup>() == 28);

    /// One open `/dev/uinput` handle; destroyed and closed on drop.
    struct Uinput {
        fd: libc::c_int,
        created: bool,
    }

    impl Uinput {
        fn open() -> io::Result<Uinput> {
            let path = CString::new("/dev/uinput").unwrap();
            let fd = unsafe {
                libc::open(
                    path.as_ptr(),
                    libc::O_WRONLY | libc::O_NONBLOCK | libc::O_CLOEXEC,
                )
            };
            if fd < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(Uinput { fd, created: false })
        }

        fn ioctl_int(&self, request: u64, value: u32) -> io::Result<()> {
            let rc = unsafe { libc::ioctl(self.fd, request as _, value as libc::c_int) };
            if rc < 0 {
                Err(io::Error::last_os_error())
            } else {
                Ok(())
            }
        }

        fn ioctl_ptr<T>(&self, request: u64, data: &T) -> io::Result<()> {
            let rc = unsafe { libc::ioctl(self.fd, request as _, data as *const T) };
            if rc < 0 {
                Err(io::Error::last_os_error())
            } else {
                Ok(())
            }
        }

        fn abs(&self, code: u16, minimum: i32, maximum: i32) -> io::Result<()> {
            self.ioctl_int(UI_SET_ABSBIT, code as u32)?;
            let info = UinputAbsSetup {
                code,
                _pad: 0,
                value: 0,
                minimum,
                maximum,
                fuzz: 0,
                flat: 0,
                resolution: 0,
            };
            self.ioctl_ptr(UI_ABS_SETUP, &info)
        }

        fn create(&mut self, name: &str, product: u16) -> io::Result<()> {
            let mut setup = UinputSetup {
                id: InputId {
                    bustype: BUS_USB,
                    vendor: VENDOR_ID,
                    product,
                    version: VERSION,
                },
                name: [0; 80],
                ff_effects_max: 0,
            };
            setup.name[..name.len()].copy_from_slice(name.as_bytes());
            self.ioctl_ptr(UI_DEV_SETUP, &setup)?;
            let rc = unsafe { libc::ioctl(self.fd, UI_DEV_CREATE as _) };
            if rc < 0 {
                return Err(io::Error::last_os_error());
            }
            self.created = true;
            Ok(())
        }

        fn write_events(&self, events: &[(u16, u16, i32)]) -> io::Result<()> {
            let zero = libc::timeval {
                tv_sec: 0,
                tv_usec: 0,
            };
            let mut buf: Vec<InputEvent> = events
                .iter()
                .map(|&(kind, code, value)| InputEvent {
                    time: zero,
                    kind,
                    code,
                    value,
                })
                .collect();
            buf.push(InputEvent {
                time: zero,
                kind: EV_SYN,
                code: SYN_REPORT,
                value: 0,
            });
            let bytes = std::mem::size_of_val(buf.as_slice());
            let rc = unsafe { libc::write(self.fd, buf.as_ptr() as *const libc::c_void, bytes) };
            if rc < 0 {
                Err(io::Error::last_os_error())
            } else {
                Ok(())
            }
        }
    }

    impl Drop for Uinput {
        fn drop(&mut self) {
            unsafe {
                if self.created {
                    libc::ioctl(self.fd, UI_DEV_DESTROY as _);
                }
                libc::close(self.fd);
            }
        }
    }

    fn keyboard() -> io::Result<Uinput> {
        let mut dev = Uinput::open()?;
        dev.ioctl_int(UI_SET_EVBIT, EV_KEY as u32)?;
        for code in keyboard_keys() {
            dev.ioctl_int(UI_SET_KEYBIT, code as u32)?;
        }
        dev.create(KEYBOARD_NAME, KEYBOARD_PRODUCT_ID)?;
        Ok(dev)
    }

    fn mouse() -> io::Result<Uinput> {
        let mut dev = Uinput::open()?;
        dev.ioctl_int(UI_SET_EVBIT, EV_KEY as u32)?;
        dev.ioctl_int(UI_SET_EVBIT, EV_REL as u32)?;
        for code in [BTN_LEFT, BTN_RIGHT, BTN_MIDDLE] {
            dev.ioctl_int(UI_SET_KEYBIT, code as u32)?;
        }
        for code in [REL_X, REL_Y, REL_WHEEL, REL_HWHEEL] {
            dev.ioctl_int(UI_SET_RELBIT, code as u32)?;
        }
        dev.create(MOUSE_NAME, MOUSE_PRODUCT_ID)?;
        Ok(dev)
    }

    /// Absolute pointer used by touch input on the streamed screen.
    fn touch() -> io::Result<Uinput> {
        let mut dev = Uinput::open()?;
        dev.ioctl_int(UI_SET_EVBIT, EV_KEY as u32)?;
        dev.ioctl_int(UI_SET_EVBIT, EV_ABS as u32)?;
        dev.ioctl_int(UI_SET_KEYBIT, BTN_LEFT as u32)?;
        dev.abs(ABS_X, 0, 32767)?;
        dev.abs(ABS_Y, 0, 32767)?;
        let _ = dev.ioctl_int(UI_SET_PROPBIT, INPUT_PROP_POINTER);
        dev.create(TOUCH_NAME, TOUCH_PRODUCT_ID)?;
        Ok(dev)
    }

    /// Gamepad mode (MHFU Pad layout); RetroArch matches it by name and IDs.
    fn gamepad() -> io::Result<Uinput> {
        let mut dev = Uinput::open()?;
        dev.ioctl_int(UI_SET_EVBIT, EV_KEY as u32)?;
        dev.ioctl_int(UI_SET_EVBIT, EV_ABS as u32)?;
        for code in GAMEPAD_KEYS {
            dev.ioctl_int(UI_SET_KEYBIT, code as u32)?;
        }
        for (code, minimum, maximum) in GAMEPAD_AXES {
            dev.abs(code, minimum, maximum)?;
        }
        dev.create(GAMEPAD_NAME, GAMEPAD_PRODUCT_ID)?;
        Ok(dev)
    }

    pub struct UinputFds {
        keyboard: Option<Uinput>,
        mouse: Option<Uinput>,
        touch: Option<Uinput>,
        gamepad: Option<Uinput>,
    }

    impl UinputFds {
        fn get(&self, device: Device) -> Option<&Uinput> {
            match device {
                Device::Keyboard => self.keyboard.as_ref(),
                Device::Mouse => self.mouse.as_ref(),
                Device::Touch => self.touch.as_ref(),
                Device::Gamepad => self.gamepad.as_ref(),
            }
        }
    }

    impl Sink for UinputFds {
        fn has(&self, device: Device) -> bool {
            self.get(device).is_some()
        }

        fn write(&mut self, device: Device, events: &[(u16, u16, i32)]) -> io::Result<()> {
            match self.get(device) {
                Some(dev) => dev.write_events(events),
                None => Ok(()),
            }
        }

        fn destroy(&mut self) {
            // Same order as the original server: gamepad, touch, mouse, keyboard.
            self.gamepad = None;
            self.touch = None;
            self.mouse = None;
            self.keyboard = None;
        }
    }

    pub fn open_devices(log: Logger) -> Result<UinputDeck<UinputFds>, String> {
        let keyboard = keyboard().map_err(|exc| {
            if exc.kind() == io::ErrorKind::PermissionDenied
                || exc.kind() == io::ErrorKind::NotFound
            {
                "Cannot open /dev/uinput.\n\
                 Run once (then log out and back in):\n  \
                 sudo usermod -aG input \"$USER\"\n\
                 or install a udev rule granting access to /dev/uinput."
                    .to_string()
            } else {
                format!("cannot create {KEYBOARD_NAME}: {exc}")
            }
        })?;
        let mouse = mouse().map_err(|exc| format!("cannot create {MOUSE_NAME}: {exc}"))?;
        // Optional: relative mouse and keyboard still work without them.
        let touch = touch()
            .map_err(|exc| log(&format!("[deck] touch device not created: {exc}")))
            .ok();
        let gamepad = gamepad()
            .map_err(|exc| log(&format!("[deck] gamepad device not created: {exc}")))
            .ok();
        // Give udev / X time to notice the new devices.
        thread::sleep(Duration::from_millis(300));
        let fds = UinputFds {
            keyboard: Some(keyboard),
            mouse: Some(mouse),
            touch,
            gamepad,
        };
        Ok(UinputDeck::new(fds, log))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};

    #[derive(Clone, Default)]
    struct Memory(Arc<Mutex<Vec<String>>>);

    impl Sink for Memory {
        fn has(&self, _: Device) -> bool {
            true
        }
        fn write(&mut self, device: Device, events: &[(u16, u16, i32)]) -> io::Result<()> {
            let mut out = self.0.lock().unwrap();
            for (k, c, v) in events {
                out.push(format!("{} {k} {c} {v}", device.label()));
            }
            out.push(format!("{} 0 0 0", device.label()));
            Ok(())
        }
    }

    fn deck() -> (UinputDeck<Memory>, Memory) {
        let mem = Memory::default();
        let log: Logger = Arc::new(|_| {});
        (UinputDeck::new(mem.clone(), log), mem)
    }

    #[test]
    fn key_up_without_down_is_ignored() {
        let (mut deck, mem) = deck();
        deck.key(30, false);
        deck.key(999, true);
        assert!(mem.0.lock().unwrap().is_empty());
        deck.key(30, true);
        deck.key(30, false);
        assert_eq!(
            *mem.0.lock().unwrap(),
            [
                "keyboard 1 30 1",
                "keyboard 0 0 0",
                "keyboard 1 30 0",
                "keyboard 0 0 0"
            ]
        );
    }

    #[test]
    fn gamepad_fast_forward_holds_space() {
        let (mut deck, mem) = deck();
        deck.gamepad(GAMEPAD_BIT_FAST_FORWARD | 1, 0.0, 0.0);
        let out = mem.0.lock().unwrap().clone();
        assert_eq!(
            out,
            [
                "gamepad 1 308 1",
                "gamepad 0 0 0",
                "keyboard 1 57 1",
                "keyboard 0 0 0"
            ]
        );
    }

    #[test]
    fn rounding_is_bankers() {
        assert_eq!(py_round(16383.5), 16384);
        assert_eq!(py_round(2.5), 2);
        assert_eq!(py_round(-2.5), -2);
    }
}
