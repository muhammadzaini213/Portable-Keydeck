//! Protocol messages from one phone connection.
//!
//! Field parsing follows the original Python server, including its loose
//! typing: `d` is truthy, numbers may arrive as strings, bad values are ignored.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use serde_json::{json, Map, Value};

use crate::hub::SendFn;
use crate::input::codes::button_code;
use crate::stream::Codec;
use crate::Services;

/// Python's `bool(value)`.
fn truthy(value: Option<&Value>) -> bool {
    match value {
        None | Some(Value::Null) => false,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64().is_some_and(|f| f != 0.0),
        Some(Value::String(s)) => !s.is_empty(),
        Some(Value::Array(a)) => !a.is_empty(),
        Some(Value::Object(o)) => !o.is_empty(),
    }
}

/// Python's `float(msg.get(key, 0))`; `None` where Python raises.
fn py_float(msg: &Map<String, Value>, key: &str) -> Option<f64> {
    match msg.get(key) {
        None => Some(0.0),
        Some(Value::Number(n)) => n.as_f64(),
        Some(Value::Bool(b)) => Some(*b as i64 as f64),
        Some(Value::String(s)) => {
            let t = s.trim().to_ascii_lowercase();
            match t.trim_start_matches(['+', '-']) {
                "inf" | "infinity" => Some(if t.starts_with('-') {
                    f64::NEG_INFINITY
                } else {
                    f64::INFINITY
                }),
                "nan" => Some(f64::NAN),
                _ => t.parse::<f64>().ok(),
            }
        }
        _ => None,
    }
}

/// Python's `int(msg.get(key, 0))`; `None` where Python raises.
fn py_int(msg: &Map<String, Value>, key: &str) -> Option<i64> {
    match msg.get(key) {
        None => Some(0),
        Some(Value::Number(n)) => n.as_i64().or_else(|| {
            let f = n.as_f64()?;
            f.is_finite().then(|| f.trunc() as i64)
        }),
        Some(Value::Bool(b)) => Some(*b as i64),
        Some(Value::String(s)) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

/// Python's `round()` for the mouse delta.
fn py_round(value: f64) -> Option<i64> {
    value.is_finite().then(|| value.round_ties_even() as i64)
}

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

/// One connection's subscriptions: screen, audio, audio route, display fit.
pub struct Client {
    services: Arc<Services>,
    send: SendFn,
    key: u64,
    streaming: bool,
    audio: bool,
    phone_owner: bool,
}

impl Client {
    pub fn new(services: Arc<Services>, send: SendFn) -> Client {
        Client {
            services,
            send,
            key: NEXT_ID.fetch_add(1, Ordering::Relaxed),
            streaming: false,
            audio: false,
            phone_owner: false,
        }
    }

    /// `"c"`: the codecs the phone can show, a name or a list in order of
    /// preference. Phones without it get JPEG.
    fn wanted_codec(msg: &Map<String, Value>) -> Codec {
        let wants = |v: &Value| v.as_str().is_some_and(|s| s.eq_ignore_ascii_case("h264"));
        match msg.get("c") {
            Some(Value::Array(list)) if list.first().is_some_and(wants) => Codec::H264,
            Some(v) if wants(v) => Codec::H264,
            _ => Codec::Jpeg,
        }
    }

    fn set_stream(&mut self, on: bool, codec: Codec) {
        let streamer = &self.services.streamer;
        if !streamer.available() {
            return;
        }
        if on {
            // Asking again (a new codec, or the phone's decoder needs a
            // keyframe) restarts the stream.
            self.streaming = true;
            streamer.subscribe(self.key, self.send.clone(), codec);
        } else if self.streaming {
            self.streaming = false;
            streamer.unsubscribe(self.key);
        }
    }

    fn set_audio(&mut self, on: bool) {
        let audio = &self.services.audio;
        if !audio.available() {
            return;
        }
        if on && !self.audio {
            self.audio = true;
            audio.subscribe(self.key, self.send.clone());
        } else if !on && self.audio {
            self.audio = false;
            audio.unsubscribe(self.key);
        }
    }

    fn set_phone_only(&mut self, on: bool) {
        if on {
            if self.services.router.set_phone_only(true) {
                self.phone_owner = true;
            }
        } else if self.phone_owner {
            self.phone_owner = false;
            self.services.router.set_phone_only(false);
        }
    }

    /// Apply one JSON text message.
    pub fn handle(&mut self, text: &str) {
        let Ok(Value::Object(msg)) = serde_json::from_str::<Value>(text) else {
            return;
        };
        let Some(kind) = msg.get("t").and_then(Value::as_str) else {
            return;
        };
        let deck = &self.services.deck;
        match kind {
            "k" => {
                let code = match msg.get("c") {
                    Some(Value::Number(n)) => n.as_i64(),
                    Some(Value::Bool(b)) => Some(*b as i64),
                    _ => None,
                };
                if let Some(code) = code {
                    deck.key(code, truthy(msg.get("d")));
                }
            }
            "m" => {
                let (Some(dx), Some(dy)) = (py_float(&msg, "x"), py_float(&msg, "y")) else {
                    return;
                };
                let (Some(dx), Some(dy)) = (py_round(dx), py_round(dy)) else {
                    return;
                };
                deck.move_rel(dx, dy);
            }
            "b" => {
                let Some(name) = msg.get("k").and_then(Value::as_str) else {
                    return;
                };
                if button_code(name).is_some() {
                    let down = truthy(msg.get("d"));
                    deck.button(name, down);
                    (self.services.log)(&format!(
                        "[deck] button {name} {}",
                        if down { "down" } else { "up" }
                    ));
                }
            }
            "w" => {
                if let Some(steps) = py_int(&msg, "y") {
                    deck.wheel(steps);
                }
            }
            "p" => {
                let (Some(x), Some(y)) = (py_float(&msg, "x"), py_float(&msg, "y")) else {
                    return;
                };
                let down = match msg.get("d") {
                    None | Some(Value::Null) => None,
                    value => Some(truthy(value)),
                };
                deck.pointer(x, y, down);
            }
            "s" => self.set_stream(truthy(msg.get("on")), Self::wanted_codec(&msg)),
            "au" => self.set_audio(truthy(msg.get("on"))),
            "ao" => self.set_phone_only(truthy(msg.get("phone"))),
            "v" => {
                let (Some(w), Some(h)) = (py_int(&msg, "w"), py_int(&msg, "h")) else {
                    return;
                };
                self.services.display.acquire(self.key, w, h);
            }
            "g" => {
                let (Some(mask), Some(x), Some(y)) =
                    (py_int(&msg, "m"), py_float(&msg, "x"), py_float(&msg, "y"))
                else {
                    return;
                };
                deck.gamepad(mask, x, y);
            }
            "al" => self.services.actions.subscribe(self.key, self.send.clone()),
            "x" => {
                // Only an ID from the list; every other field is ignored.
                let Some(id) = msg.get("i").and_then(Value::as_str) else {
                    return;
                };
                let error = match self.services.actions.run_for_phone(id, &self.services.log) {
                    Ok(()) => None,
                    Err(refusal) => Some(refusal.code()),
                };
                let reply = json!({"t": "xr", "ok": error.is_none() as u8, "e": error});
                let _ = (self.send)(&reply.to_string());
            }
            "reset" => deck.release_all(),
            _ => {}
        }
    }
}

impl Drop for Client {
    fn drop(&mut self) {
        if self.streaming {
            self.services.streamer.unsubscribe(self.key);
        }
        if self.audio {
            self.services.audio.unsubscribe(self.key);
        }
        if self.phone_owner {
            self.services.router.set_phone_only(false);
        }
        self.services.actions.unsubscribe(self.key);
        self.services.display.release(self.key);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn obj(v: Value) -> Map<String, Value> {
        v.as_object().unwrap().clone()
    }

    #[test]
    fn phones_pick_h264_only_when_they_ask_for_it_first() {
        let pick = |v: serde_json::Value| Client::wanted_codec(&obj(v));
        assert_eq!(pick(json!({"t": "s", "on": 1})), Codec::Jpeg);
        assert_eq!(pick(json!({"t": "s", "on": 1, "c": "h264"})), Codec::H264);
        assert_eq!(pick(json!({"t": "s", "on": 1, "c": ["h264", "jpeg"]})), Codec::H264);
        assert_eq!(pick(json!({"t": "s", "on": 1, "c": ["jpeg", "h264"]})), Codec::Jpeg);
        assert_eq!(pick(json!({"t": "s", "on": 1, "c": 5})), Codec::Jpeg);
    }

    #[test]
    fn python_style_numbers() {
        let m = obj(json!({"x": "1.5", "y": true, "n": null, "w": 2.9, "s": "3"}));
        assert_eq!(py_float(&m, "x"), Some(1.5));
        assert_eq!(py_float(&m, "y"), Some(1.0));
        assert_eq!(py_float(&m, "n"), None);
        assert_eq!(py_float(&m, "missing"), Some(0.0));
        assert_eq!(py_int(&m, "w"), Some(2));
        assert_eq!(py_int(&m, "s"), Some(3));
        assert_eq!(py_int(&m, "x"), None);
        assert!(truthy(Some(&json!("0"))));
        assert!(!truthy(Some(&json!(0.0))));
    }
}
