//! Display fit: while the phone shows the stream fullscreen, switch the PC
//! display to a mode with the phone's aspect ratio (no stretch, no crop), and
//! restore it when the phone leaves fullscreen, disconnects or the server stops.
//!
//! The owner bookkeeping is shared; switching modes is a per-OS
//! [`ModeBackend`]. Linux/X11 uses xrandr + cvt; other systems have none yet.

use std::sync::Mutex;

use crate::util::{run4, which};
use crate::Logger;

/// Changes the display mode of one output.
pub trait ModeBackend: Send {
    /// Native (startup) resolution.
    fn native(&self) -> (u32, u32);
    fn describe(&self) -> String;
    /// Switch to `width`x`height`; `Err` describes why it failed.
    fn set_mode(&mut self, width: u32, height: u32) -> Result<(), String>;
    /// Go back to the startup mode.
    fn restore(&mut self);
}

type ResizeFn = Box<dyn Fn(u32, u32) + Send + Sync>;

struct State {
    owners: Vec<(u64, (i64, i64))>,
    active: Option<(u32, u32)>,
    error: Option<String>,
}

pub struct DisplaySizer {
    backend: Mutex<Option<Box<dyn ModeBackend>>>,
    state: Mutex<State>,
    on_resize: ResizeFn,
    log: Logger,
}

impl DisplaySizer {
    pub fn detect(log: Logger, on_resize: ResizeFn) -> DisplaySizer {
        let (backend, error) = match detect_backend() {
            Ok(backend) => (Some(backend), None),
            Err(error) => (None, Some(error)),
        };
        DisplaySizer {
            backend: Mutex::new(backend),
            state: Mutex::new(State {
                owners: Vec::new(),
                active: None,
                error,
            }),
            on_resize,
            log,
        }
    }

    pub fn describe(&self) -> String {
        match self.backend.lock().unwrap().as_ref() {
            Some(backend) => backend.describe(),
            None => {
                let state = self.state.lock().unwrap();
                format!(
                    "unavailable ({})",
                    state.error.as_deref().unwrap_or("xrandr missing")
                )
            }
        }
    }

    /// The phone `key` wants a `phone_w`x`phone_h` fit; `0, 0` releases it.
    pub fn acquire(&self, key: u64, phone_w: i64, phone_h: i64) {
        let mut backend = self.backend.lock().unwrap();
        let mut state = self.state.lock().unwrap();
        if phone_w <= 0 || phone_h <= 0 {
            state.owners.retain(|(k, _)| *k != key);
        } else if let Some(entry) = state.owners.iter_mut().find(|(k, _)| *k == key) {
            entry.1 = (phone_w, phone_h);
        } else {
            state.owners.push((key, (phone_w, phone_h)));
        }
        if let Some(backend) = backend.as_mut() {
            self.apply(backend.as_mut(), &mut state);
        }
    }

    pub fn release(&self, key: u64) {
        self.acquire(key, 0, 0);
    }

    pub fn close(&self) {
        let mut backend = self.backend.lock().unwrap();
        let mut state = self.state.lock().unwrap();
        state.owners.clear();
        if let Some(backend) = backend.as_mut() {
            self.apply(backend.as_mut(), &mut state);
        }
    }

    fn apply(&self, backend: &mut dyn ModeBackend, state: &mut State) {
        let native = backend.native();
        let target = match state.owners.first() {
            Some(&(_, (w, h))) => target_size(native, w, h),
            None => native,
        };
        if target == native {
            if state.active.take().is_some() {
                backend.restore();
                (self.log)(&format!(
                    "[display] laptop screen restored to {}x{}",
                    native.0, native.1
                ));
                (self.on_resize)(native.0, native.1);
            }
            return;
        }
        if state.active == Some(target) {
            return;
        }
        match backend.set_mode(target.0, target.1) {
            Ok(()) => {
                state.active = Some(target);
                (self.log)(&format!(
                    "[display] laptop screen set to {}x{} (phone aspect)",
                    target.0, target.1
                ));
                (self.on_resize)(target.0, target.1);
            }
            Err(error) => {
                (self.log)(&format!("[display] {error}"));
                state.error = Some(error);
            }
        }
    }
}

impl Drop for DisplaySizer {
    fn drop(&mut self) {
        self.close();
    }
}

/// Largest size inside the native screen with the phone's aspect ratio.
pub fn target_size(native: (u32, u32), phone_w: i64, phone_h: i64) -> (u32, u32) {
    let (screen_w, screen_h) = (native.0 as i64, native.1 as i64);
    if phone_w <= 0 || phone_h <= 0 {
        return native;
    }
    let (width, height) = if phone_w * screen_h >= phone_h * screen_w {
        (
            screen_w,
            (screen_w as f64 * phone_h as f64 / phone_w as f64).round_ties_even() as i64,
        )
    } else {
        (
            (screen_h as f64 * phone_w as f64 / phone_h as f64).round_ties_even() as i64,
            screen_h,
        )
    };
    // cvt builds modes in 8-pixel character cells: any other width comes back
    // rounded, and the mode would not match what was asked for.
    let width = (width - width % 8).min(screen_w).max(320);
    let height = (height - height % 2).min(screen_h).max(200);
    (width as u32, height as u32)
}

fn detect_backend() -> Result<Box<dyn ModeBackend>, String> {
    if !cfg!(target_os = "linux") {
        return Err("xrandr display resize is Linux/X11 only".into());
    }
    Xrandr::detect().map(|x| Box::new(x) as Box<dyn ModeBackend>)
}

// ---------------------------------------------------------------------------
// xrandr (Linux / X11)
// ---------------------------------------------------------------------------

struct Xrandr {
    output: String,
    native: (u32, u32),
    orig_mode: String,
    /// The KeyDeck mode added to the output, removed again on restore.
    added_mode: Option<String>,
}

fn parse_size(text: &str) -> Option<(u32, u32)> {
    let (w, h) = text.split_once('x')?;
    if w.is_empty()
        || h.is_empty()
        || !w.bytes().all(|b| b.is_ascii_digit())
        || !h.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    Some((w.parse().ok()?, h.parse().ok()?))
}

/// `(output, (w, h), primary)` for a "<name> connected [primary] WxH+X+Y" line.
fn parse_connected(line: &str) -> Option<(String, (u32, u32), bool)> {
    let mut parts = line.split(' ');
    let name = parts.next().filter(|n| !n.is_empty())?;
    if parts.next()? != "connected" {
        return None;
    }
    let mut geometry = parts.next()?;
    if geometry == "primary" {
        geometry = parts.next()?;
    }
    let (size, _) = geometry.split_once('+')?;
    Some((
        name.to_string(),
        parse_size(size)?,
        line.contains(" primary "),
    ))
}

/// The current mode: an indented "WxH  60.00*" line.
fn parse_current_mode(out: &str) -> Option<String> {
    for line in out.lines() {
        if !line.starts_with(char::is_whitespace) {
            continue;
        }
        let mut parts = line.split_whitespace();
        let (Some(mode), Some(rate)) = (parts.next(), parts.next()) else {
            continue;
        };
        if parse_size(mode).is_none() {
            continue;
        }
        let digits = rate.trim_start_matches(|c: char| c.is_ascii_digit() || c == '.');
        if digits.len() < rate.len() && digits.starts_with('*') {
            return Some(mode.to_string());
        }
    }
    None
}

/// "WxH+0+0" with a word boundary in front.
fn has_geometry(out: &str, width: u32, height: u32) -> bool {
    let needle = format!("{width}x{height}+0+0");
    out.match_indices(&needle).any(|(i, _)| {
        i == 0
            || !out[..i]
                .chars()
                .next_back()
                .is_some_and(|c| c.is_alphanumeric() || c == '_')
    })
}

impl Xrandr {
    fn detect() -> Result<Xrandr, String> {
        if std::env::var_os("DISPLAY").is_none_or(|d| d.is_empty()) {
            return Err("no X11 display".into());
        }
        if which("xrandr").is_none() || which("cvt").is_none() {
            return Err("xrandr/cvt not available".into());
        }
        let out = run4(&["xrandr"]);
        let mut chosen = None;
        for line in out.lines() {
            let Some((name, size, primary)) = parse_connected(line) else {
                continue;
            };
            if primary {
                chosen = Some((name, size));
                break;
            }
            if chosen.is_none() {
                chosen = Some((name, size));
            }
        }
        let (output, native) = chosen.ok_or("no connected output")?;
        let orig_mode =
            parse_current_mode(&out).unwrap_or_else(|| format!("{}x{}", native.0, native.1));
        Ok(Xrandr {
            output,
            native,
            orig_mode,
            added_mode: None,
        })
    }
}

impl Xrandr {
    fn forget_mode(&self, mode: &str) {
        run4(&["xrandr", "--delmode", &self.output, mode]);
        run4(&["xrandr", "--rmmode", mode]);
    }
}

impl ModeBackend for Xrandr {
    fn native(&self) -> (u32, u32) {
        self.native
    }

    fn describe(&self) -> String {
        format!("xrandr {} {}x{}", self.output, self.native.0, self.native.1)
    }

    fn set_mode(&mut self, width: u32, height: u32) -> Result<(), String> {
        let cvt = run4(&["cvt", &width.to_string(), &height.to_string(), "60"]);
        let modeline = cvt.lines().find_map(|line| {
            let rest = line.trim_start().strip_prefix("Modeline")?;
            let rest = rest.trim_start().strip_prefix('"')?;
            let (_, params) = rest.split_once('"')?;
            Some(
                params
                    .split_whitespace()
                    .map(str::to_string)
                    .collect::<Vec<_>>(),
            )
        });
        let Some(params) = modeline.filter(|p| !p.is_empty()) else {
            return Err(format!("cvt failed for {width}x{height}"));
        };
        let mode_name = format!("KeyDeck-{width}x{height}");
        let mut newmode = vec!["xrandr", "--newmode", &mode_name];
        newmode.extend(params.iter().map(String::as_str));
        run4(&newmode);
        run4(&["xrandr", "--addmode", &self.output, &mode_name]);
        if let Some(old) = self.added_mode.replace(mode_name.clone()) {
            if old != mode_name {
                self.forget_mode(&old);
            }
        }
        run4(&["xrandr", "--output", &self.output, "--mode", &mode_name]);
        if !has_geometry(&run4(&["xrandr"]), width, height) {
            // Never leave the laptop in a mode nobody is going to undo.
            self.restore();
            return Err(format!("could not set mode {width}x{height}"));
        }
        Ok(())
    }

    fn restore(&mut self) {
        run4(&[
            "xrandr",
            "--output",
            &self.output,
            "--mode",
            &self.orig_mode,
        ]);
        if let Some(mode) = self.added_mode.take() {
            self.forget_mode(&mode);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn target_keeps_phone_aspect() {
        assert_eq!(target_size((1920, 1080), 2400, 1080), (1920, 864));
        assert_eq!(target_size((1920, 1080), 1080, 2400), (480, 1080));
        // An upright 540x960 phone on a 1920x1200 laptop: 675 rounds to 672.
        assert_eq!(target_size((1920, 1200), 540, 960), (672, 1200));
        assert_eq!(target_size((1920, 1080), 0, 0), (1920, 1080));
        assert_eq!(target_size((1920, 1080), 16, 9), (1920, 1080));
    }

    #[test]
    fn parses_xrandr_output() {
        let out = "Screen 0: minimum 8 x 8, current 1920 x 1080, maximum 32767 x 32767\n\
                   eDP-1 connected primary 1920x1080+0+0 (normal left inverted) 344mm x 194mm\n   \
                   1920x1080     60.01*+  59.97\n   1680x1050     59.95\n\
                   HDMI-1 disconnected (normal left inverted right x axis y axis)\n";
        let line = out.lines().nth(1).unwrap();
        assert_eq!(
            parse_connected(line),
            Some(("eDP-1".into(), (1920, 1080), true))
        );
        assert_eq!(parse_current_mode(out).as_deref(), Some("1920x1080"));
        assert!(has_geometry(out, 1920, 1080));
        assert!(!has_geometry("11920x1080+0+0", 1920, 1080));
    }
}
