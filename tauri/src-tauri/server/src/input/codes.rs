//! Linux input event codes (see linux/input-event-codes.h) and the key maps
//! for the Windows and macOS backends. The phone always sends Linux key codes.

pub const EV_SYN: u16 = 0x00;
pub const EV_KEY: u16 = 0x01;
pub const EV_REL: u16 = 0x02;
pub const EV_ABS: u16 = 0x03;
pub const SYN_REPORT: u16 = 0x00;

pub const REL_X: u16 = 0x00;
pub const REL_Y: u16 = 0x01;
pub const REL_HWHEEL: u16 = 0x06;
pub const REL_WHEEL: u16 = 0x08;

pub const ABS_X: u16 = 0x00;
pub const ABS_Y: u16 = 0x01;
pub const ABS_Z: u16 = 0x02;
pub const ABS_RX: u16 = 0x03;
pub const ABS_RY: u16 = 0x04;
pub const ABS_RZ: u16 = 0x05;
pub const ABS_HAT0X: u16 = 0x10;
pub const ABS_HAT0Y: u16 = 0x11;

pub const BTN_LEFT: u16 = 0x110;
pub const BTN_RIGHT: u16 = 0x111;
pub const BTN_MIDDLE: u16 = 0x112;

pub const BTN_A: u16 = 0x130;
pub const BTN_B: u16 = 0x131;
pub const BTN_X: u16 = 0x133;
pub const BTN_Y: u16 = 0x134;
pub const BTN_TL: u16 = 0x136;
pub const BTN_TR: u16 = 0x137;
pub const BTN_SELECT: u16 = 0x13A;
pub const BTN_START: u16 = 0x13B;
pub const BTN_MODE: u16 = 0x13C;
pub const BTN_THUMBL: u16 = 0x13D;
pub const BTN_THUMBR: u16 = 0x13E;

/// Mouse button name in the protocol ("l", "r", "m") to its Linux code.
pub fn button_code(name: &str) -> Option<u16> {
    match name {
        "l" => Some(BTN_LEFT),
        "r" => Some(BTN_RIGHT),
        "m" => Some(BTN_MIDDLE),
        _ => None,
    }
}

pub fn button_name(code: u16) -> Option<&'static str> {
    match code {
        BTN_LEFT => Some("l"),
        BTN_RIGHT => Some("r"),
        BTN_MIDDLE => Some("m"),
        _ => None,
    }
}

/// Button order in the RetroArch udev autoconfig profile (KeyDeck Gamepad.cfg).
pub const GAMEPAD_KEYS: [u16; 11] = [
    BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR, BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL,
    BTN_THUMBR,
];

/// (code, minimum, maximum), in the order the events are reported.
pub const GAMEPAD_AXES: [(u16, i32, i32); 8] = [
    (ABS_X, -32768, 32767),
    (ABS_Y, -32768, 32767),
    (ABS_Z, 0, 255),
    (ABS_RX, -32768, 32767),
    (ABS_RY, -32768, 32767),
    (ABS_RZ, 0, 255),
    (ABS_HAT0X, -1, 1),
    (ABS_HAT0Y, -1, 1),
];

/// Gamepad mask bit -> button (MHFU Pad layout).
pub const GAMEPAD_BUTTON_MAP: [(i64, u16); 8] = [
    (1 << 0, BTN_Y),      // Triangle
    (1 << 1, BTN_B),      // Circle
    (1 << 2, BTN_A),      // Cross
    (1 << 3, BTN_X),      // Square
    (1 << 4, BTN_TL),     // L
    (1 << 5, BTN_TR),     // R
    (1 << 6, BTN_SELECT), // Select
    (1 << 7, BTN_START),  // Start
];
pub const GAMEPAD_BIT_UP: i64 = 1 << 8;
pub const GAMEPAD_BIT_DOWN: i64 = 1 << 9;
pub const GAMEPAD_BIT_LEFT: i64 = 1 << 10;
pub const GAMEPAD_BIT_RIGHT: i64 = 1 << 11;
pub const GAMEPAD_BIT_FAST_FORWARD: i64 = 1 << 12;

pub const KEY_ESC: u16 = 1;
pub const KEY_SPACE: u16 = 57;
pub const KEY_F10: u16 = 68;

pub const KEY_SYSRQ: u16 = 99; // Print Screen
pub const KEY_MUTE: u16 = 113;
pub const KEY_VOLUMEDOWN: u16 = 114;
pub const KEY_VOLUMEUP: u16 = 115;
pub const KEY_NEXTSONG: u16 = 163;
pub const KEY_PLAYPAUSE: u16 = 164;
pub const KEY_PREVIOUSSONG: u16 = 165;

/// Keys the phone can send: 1..=68 (Esc to F10) plus these. Print Screen and
/// the media keys come from combo buttons on the DECK page.
const EXTRA_KEYS: [u16; 23] = [
    87, 88, 97, 100, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 125, 126,
    KEY_SYSRQ, KEY_MUTE, KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_NEXTSONG, KEY_PLAYPAUSE,
    KEY_PREVIOUSSONG,
];

pub fn is_keyboard_key(code: i64) -> bool {
    (KEY_ESC as i64..=KEY_F10 as i64).contains(&code)
        || EXTRA_KEYS.iter().any(|&k| k as i64 == code)
}

pub fn keyboard_keys() -> impl Iterator<Item = u16> {
    (KEY_ESC..=KEY_F10).chain(EXTRA_KEYS)
}

/// Linux key code -> Windows virtual-key code.
#[allow(dead_code)]
pub fn windows_vk(code: i64) -> Option<u16> {
    let vk = match code {
        1 => 0x1B,
        2..=10 => 0x31 + (code as u16 - 2), // digits 1..9
        11 => 0x30,
        12 => 0xBD,
        13 => 0xBB,
        14 => 0x08,
        15 => 0x09,
        16 => 0x51, // Q
        17 => 0x57,
        18 => 0x45,
        19 => 0x52,
        20 => 0x54,
        21 => 0x59,
        22 => 0x55,
        23 => 0x49,
        24 => 0x4F,
        25 => 0x50,
        26 => 0xDB,
        27 => 0xDD,
        28 => 0x0D,
        29 => 0xA2,
        30 => 0x41, // A
        31 => 0x53,
        32 => 0x44,
        33 => 0x46,
        34 => 0x47,
        35 => 0x48,
        36 => 0x4A,
        37 => 0x4B,
        38 => 0x4C,
        39 => 0xBA,
        40 => 0xDE,
        41 => 0xC0,
        42 => 0xA0,
        43 => 0xDC,
        44 => 0x5A, // Z
        45 => 0x58,
        46 => 0x43,
        47 => 0x56,
        48 => 0x42,
        49 => 0x4E,
        50 => 0x4D,
        51 => 0xBC,
        52 => 0xBE,
        53 => 0xBF,
        54 => 0xA1,
        55 => 0x6A,
        56 => 0xA4,
        57 => 0x20,
        58 => 0x14,
        59..=68 => 0x70 + (code as u16 - 59), // F1..F10
        87 => 0x7A,
        88 => 0x7B,
        97 => 0xA3,
        99 => 0x2C, // Print Screen
        100 => 0xA5,
        102 => 0x24,
        103 => 0x26,
        104 => 0x21,
        105 => 0x25,
        106 => 0x27,
        107 => 0x23,
        108 => 0x28,
        109 => 0x22,
        110 => 0x2D,
        111 => 0x2E,
        125 => 0x5B,
        113 => 0xAD, // mute
        114 => 0xAE,
        115 => 0xAF,
        126 => 0x5C,
        163 => 0xB0, // next track
        164 => 0xB3, // play/pause
        165 => 0xB1, // previous track
        _ => return None,
    };
    Some(vk)
}

/// Linux key code -> macOS virtual key code (ANSI layout). Print Screen is
/// F13, its place on a Mac keyboard. Play/pause, next and previous have no
/// virtual key code there and are ignored.
#[allow(dead_code)]
pub fn mac_keycode(code: i64) -> Option<u16> {
    let key = match code {
        30 => 0,
        31 => 1,
        32 => 2,
        33 => 3,
        35 => 4,
        34 => 5,
        44 => 6,
        45 => 7,
        46 => 8,
        47 => 9,
        48 => 11,
        16 => 12,
        17 => 13,
        18 => 14,
        19 => 15,
        20 => 17,
        21 => 16,
        22 => 32,
        23 => 34,
        24 => 31,
        25 => 35,
        2 => 18,
        3 => 19,
        4 => 20,
        5 => 21,
        7 => 22,
        6 => 23,
        13 => 24,
        9 => 25,
        8 => 26,
        12 => 27,
        10 => 28,
        11 => 29,
        27 => 30,
        26 => 33,
        55 => 67,
        36 => 38,
        37 => 40,
        38 => 37,
        39 => 41,
        40 => 39,
        43 => 42,
        51 => 43,
        53 => 44,
        49 => 45,
        50 => 46,
        52 => 47,
        41 => 50,
        28 => 36,
        15 => 48,
        57 => 49,
        14 => 51,
        1 => 53,
        125 => 55,
        54 => 60,
        100 => 61,
        42 => 56,
        58 => 57,
        56 => 58,
        29 => 59,
        97 => 62,
        59 => 122,
        60 => 120,
        61 => 99,
        62 => 118,
        63 => 96,
        64 => 97,
        65 => 98,
        66 => 100,
        67 => 101,
        68 => 109,
        87 => 103,
        88 => 111,
        102 => 115,
        104 => 116,
        111 => 117,
        107 => 119,
        109 => 121,
        105 => 123,
        106 => 124,
        108 => 125,
        103 => 126,
        110 => 114,
        99 => 105,
        113 => 74,
        114 => 73,
        115 => 72,
        126 => 54,
        _ => return None,
    };
    Some(key)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keyboard_key_set() {
        assert_eq!(keyboard_keys().count(), 68 + 23);
        assert!(is_keyboard_key(57));
        assert!(!is_keyboard_key(69));
        assert!(!is_keyboard_key(0));
        assert!(is_keyboard_key(126));
        assert!(is_keyboard_key(99));
        assert!(is_keyboard_key(164));
        assert!(!is_keyboard_key(116)); // Power
    }

    #[test]
    fn every_keyboard_key_maps_on_windows_and_macos() {
        for key in keyboard_keys() {
            assert!(windows_vk(key as i64).is_some(), "no VK for {key}");
            let no_mac_key = [KEY_NEXTSONG, KEY_PLAYPAUSE, KEY_PREVIOUSSONG].contains(&key);
            assert_eq!(
                mac_keycode(key as i64).is_none(),
                no_mac_key,
                "mac keycode for {key}"
            );
        }
        assert_eq!(windows_vk(2), Some(0x31));
        assert_eq!(windows_vk(10), Some(0x39));
        assert_eq!(windows_vk(68), Some(0x79));
    }
}
