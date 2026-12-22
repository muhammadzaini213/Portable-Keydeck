//! Gamepad to keyboard mapping, for systems without a virtual gamepad.
//!
//! The keys are RetroArch's default RetroPad keys, so its keyboard player 1
//! works without any setup. The stick acts as the D-pad.

use std::collections::BTreeSet;

use super::codes::{
    GAMEPAD_BIT_DOWN, GAMEPAD_BIT_FAST_FORWARD, GAMEPAD_BIT_LEFT, GAMEPAD_BIT_RIGHT,
    GAMEPAD_BIT_UP, KEY_SPACE,
};

const KEY_UP: u16 = 103;
const KEY_LEFT: u16 = 105;
const KEY_RIGHT: u16 = 106;
const KEY_DOWN: u16 = 108;
/// Stick travel (of 32767) that counts as a direction.
const STICK_THRESHOLD: f64 = 16384.0;

/// Mask bit -> Linux key code.
const KEYS: [(i64, u16); 13] = [
    (1 << 0, 31),                          // Triangle: S
    (1 << 1, 45),                          // Circle: X
    (1 << 2, 44),                          // Cross: Z
    (1 << 3, 30),                          // Square: A
    (1 << 4, 16),                          // L: Q
    (1 << 5, 17),                          // R: W
    (1 << 6, 54),                          // Select: right Shift
    (1 << 7, 28),                          // Start: Enter
    (GAMEPAD_BIT_UP, KEY_UP),
    (GAMEPAD_BIT_DOWN, KEY_DOWN),
    (GAMEPAD_BIT_LEFT, KEY_LEFT),
    (GAMEPAD_BIT_RIGHT, KEY_RIGHT),
    (GAMEPAD_BIT_FAST_FORWARD, KEY_SPACE), // hold to fast-forward
];

#[derive(Default)]
pub struct PadKeys {
    held: BTreeSet<u16>,
}

impl PadKeys {
    /// The key changes (Linux code, down) for a new pad state, releases first.
    pub fn update(&mut self, mask: i64, x: f64, y: f64) -> Vec<(u16, bool)> {
        let mut now: BTreeSet<u16> = KEYS
            .iter()
            .filter(|(bit, _)| mask & bit != 0)
            .map(|&(_, key)| key)
            .collect();
        for (active, key) in [
            (x <= -STICK_THRESHOLD, KEY_LEFT),
            (x >= STICK_THRESHOLD, KEY_RIGHT),
            (y <= -STICK_THRESHOLD, KEY_UP),
            (y >= STICK_THRESHOLD, KEY_DOWN),
        ] {
            if active {
                now.insert(key);
            }
        }
        let mut changes: Vec<(u16, bool)> =
            self.held.difference(&now).map(|&key| (key, false)).collect();
        changes.extend(now.difference(&self.held).map(|&key| (key, true)));
        self.held = now;
        changes
    }
}

#[cfg(test)]
mod tests {
    use super::super::codes::{mac_keycode, windows_vk};
    use super::*;

    #[test]
    fn sends_only_changes_and_releases_everything_at_rest() {
        let mut pad = PadKeys::default();
        assert_eq!(pad.update(1 << 2, 0.0, 0.0), [(44, true)]);
        assert_eq!(pad.update(1 << 2, 0.0, 0.0), []);
        assert_eq!(pad.update(1 << 1, 0.0, 0.0), [(44, false), (45, true)]);
        assert_eq!(pad.update(0, 0.0, 0.0), [(45, false)]);
    }

    #[test]
    fn stick_and_dpad_share_the_arrow_keys() {
        let mut pad = PadKeys::default();
        // y grows downwards, as on the phone.
        assert_eq!(pad.update(0, 0.0, -32768.0), [(KEY_UP, true)]);
        assert_eq!(pad.update(GAMEPAD_BIT_UP, 0.0, -32768.0), []);
        assert_eq!(pad.update(GAMEPAD_BIT_UP, 0.0, 0.0), []);
        assert_eq!(pad.update(0, 8000.0, 0.0), [(KEY_UP, false)]);
    }

    #[test]
    fn every_key_exists_on_windows_and_macos() {
        for (_, key) in KEYS {
            assert!(windows_vk(key as i64).is_some(), "windows {key}");
            assert!(mac_keycode(key as i64).is_some(), "macos {key}");
        }
    }
}
