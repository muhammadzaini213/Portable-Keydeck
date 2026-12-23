//! Actions the phone may start on this PC.
//!
//! The commands are registered in the receiver window and never leave the PC.
//! The phone gets the names and random IDs, and can only send back an ID. The
//! list is empty and the feature is off until the user turns it on.

use std::collections::{BTreeMap, HashMap};
use std::process::{Child, Stdio};
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::hub::SendFn;
use crate::{util, Logger};

pub const MAX_ACTIONS: usize = 32;
/// The phone's limit for a button name.
pub const MAX_NAME: usize = 24;
pub const MAX_COMMAND: usize = 1000;
const ID_LEN: usize = 16;
/// The same action does not start twice within this time (double tap).
const REPEAT_GUARD: Duration = Duration::from_millis(500);

#[derive(Clone, Debug, PartialEq)]
pub struct Action {
    pub id: String,
    pub name: String,
    /// Shell command line, typed by the user on this PC.
    pub command: String,
}

/// The switch and the list, as saved in the receiver's settings.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ActionSet {
    pub on: bool,
    pub list: Vec<Action>,
}

fn is_id(text: &str) -> bool {
    text.len() == ID_LEN && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

fn new_id() -> Result<String, String> {
    crate::generate_token().map(|token| token[..ID_LEN].to_string())
}

impl Action {
    /// Checks one entry; an entry without a valid ID gets a new one.
    fn from_json(value: &Value) -> Result<Action, String> {
        let text = |key: &str| value[key].as_str().unwrap_or("").trim().to_string();
        let (name, command) = (text("name"), text("command"));
        if name.is_empty() || name.chars().count() > MAX_NAME || name.chars().any(char::is_control) {
            return Err(format!("the name needs 1 to {MAX_NAME} characters"));
        }
        if command.is_empty()
            || command.chars().count() > MAX_COMMAND
            || command.chars().any(char::is_control)
        {
            return Err(format!("the command needs 1 to {MAX_COMMAND} characters on one line"));
        }
        let id = match value["id"].as_str() {
            Some(id) if is_id(id) => id.to_string(),
            _ => new_id()?,
        };
        Ok(Action { id, name, command })
    }
}

impl ActionSet {
    /// Strict: one bad entry refuses the list (input from the window).
    pub fn from_json(value: &Value) -> Result<ActionSet, String> {
        let entries = value["list"].as_array().cloned().unwrap_or_default();
        if entries.len() > MAX_ACTIONS {
            return Err(format!("at most {MAX_ACTIONS} actions"));
        }
        let mut list: Vec<Action> = Vec::new();
        for entry in &entries {
            let mut action = Action::from_json(entry)?;
            if list.iter().any(|a| a.id == action.id) {
                action.id = new_id()?;
            }
            list.push(action);
        }
        // Only a real `true` switches the feature on.
        Ok(ActionSet { on: value["on"] == Value::Bool(true), list })
    }

    /// Saved settings: a damaged list turns the feature off.
    pub fn from_saved(value: &Value) -> ActionSet {
        ActionSet::from_json(value).unwrap_or_default()
    }

    pub fn to_json(&self) -> Value {
        let list: Vec<Value> = self
            .list
            .iter()
            .map(|a| json!({"id": a.id, "name": a.name, "command": a.command}))
            .collect();
        json!({"on": self.on, "list": list})
    }

    /// What the phone may know: names and IDs, and nothing while it is off.
    fn message(&self) -> String {
        let list: Vec<Value> = self
            .list
            .iter()
            .filter(|_| self.on)
            .map(|a| json!({"i": a.id, "n": a.name}))
            .collect();
        json!({"t": "al", "on": self.on as u8, "a": list}).to_string()
    }
}

/// Why an action did not start; the code is sent to the phone.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Refusal {
    Off,
    Unknown,
    Repeated,
    Failed,
}

impl Refusal {
    pub fn code(self) -> &'static str {
        match self {
            Refusal::Off => "off",
            Refusal::Unknown => "unknown",
            Refusal::Repeated => "repeated",
            Refusal::Failed => "failed",
        }
    }
}

/// The live list, shared by the receiver window and the phone session.
#[derive(Default)]
pub struct Actions {
    set: Mutex<ActionSet>,
    started: Mutex<HashMap<String, Instant>>,
    subscribers: Mutex<BTreeMap<u64, SendFn>>,
    /// Held while lists go out, so an older one never arrives last.
    publish: Mutex<()>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}

impl Actions {
    pub fn new(set: ActionSet) -> Actions {
        Actions { set: Mutex::new(set), ..Actions::default() }
    }

    pub fn get(&self) -> ActionSet {
        lock(&self.set).clone()
    }

    /// Replace the list and tell the phone that asked for it. May block on a
    /// slow phone.
    pub fn set(&self, set: ActionSet) {
        let _order = lock(&self.publish);
        *lock(&self.set) = set;
        let message = lock(&self.set).message();
        let subscribers: Vec<SendFn> = lock(&self.subscribers).values().cloned().collect();
        for send in subscribers {
            let _ = send(&message);
        }
    }

    /// Send the list now and again after every change.
    pub fn subscribe(&self, key: u64, send: SendFn) {
        let _order = lock(&self.publish);
        lock(&self.subscribers).insert(key, send.clone());
        let message = lock(&self.set).message();
        let _ = send(&message);
    }

    pub fn unsubscribe(&self, key: u64) {
        lock(&self.subscribers).remove(&key);
    }

    /// Start an action for the phone. Refused while the feature is off.
    pub fn run_for_phone(&self, id: &str, log: &Logger) -> Result<(), Refusal> {
        if !lock(&self.set).on {
            log("[action] refused: actions are turned off");
            return Err(Refusal::Off);
        }
        self.run(id, log)
    }

    /// Start an action from the receiver window, also while the feature is off.
    pub fn run(&self, id: &str, log: &Logger) -> Result<(), Refusal> {
        let found = lock(&self.set).list.iter().find(|a| a.id == id).cloned();
        let Some(action) = found else {
            // The ID comes from the phone: cut and escaped for the log.
            let shown: String = id.chars().take(ID_LEN).collect();
            log(&format!("[action] refused: unknown ID {shown:?}"));
            return Err(Refusal::Unknown);
        };
        {
            let mut started = lock(&self.started);
            let now = Instant::now();
            if started.get(id).is_some_and(|at| now - *at < REPEAT_GUARD) {
                return Err(Refusal::Repeated);
            }
            started.retain(|_, at| now - *at < REPEAT_GUARD);
            started.insert(id.to_string(), now);
        }
        match spawn(&action.command) {
            Ok(child) => {
                log(&format!("[action] started {:?}", action.name));
                reap(child, action.name, log.clone());
                Ok(())
            }
            Err(error) => {
                log(&format!("[action] cannot start {:?}: {error}", action.name));
                Err(Refusal::Failed)
            }
        }
    }
}

/// Run a command line in the system shell, detached from the receiver.
fn spawn(command: &str) -> std::io::Result<Child> {
    #[cfg(unix)]
    let mut shell = {
        use std::os::unix::process::CommandExt;
        let mut shell = util::command("/bin/sh");
        // Its own process group: Ctrl+C on the receiver does not reach it.
        shell.arg("-c").arg(command).process_group(0);
        shell
    };
    #[cfg(windows)]
    let mut shell = {
        use std::os::windows::process::CommandExt;
        let mut shell = util::command("cmd.exe");
        // With /S, cmd strips the outer quotes and leaves the rest as typed.
        shell.raw_arg(format!("/D /S /C \"{command}\""));
        shell
    };
    let home = std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" });
    if let Some(home) = home.filter(|dir| std::path::Path::new(dir).is_dir()) {
        shell.current_dir(home);
    }
    shell
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
}

/// Wait for the command in the background and log a failure.
fn reap(mut child: Child, name: String, log: Logger) {
    let _ = std::thread::Builder::new()
        .name("keydeck-action".into())
        .spawn(move || {
            let Ok(status) = child.wait() else { return };
            if status.success() {
                return;
            }
            let why = match status.code() {
                Some(127) if cfg!(unix) => "command not found".to_string(),
                Some(code) => format!("exit code {code}"),
                None => "stopped by a signal".to_string(),
            };
            log(&format!("[action] {name:?} ended: {why}"));
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn off_and_empty_unless_the_settings_say_otherwise() {
        for saved in [json!(null), json!({}), json!({"on": 1}), json!({"on": "true"})] {
            assert_eq!(ActionSet::from_saved(&saved), ActionSet::default(), "{saved}");
        }
        let damaged = json!({"on": true, "list": [{"name": "x"}]});
        assert_eq!(ActionSet::from_saved(&damaged), ActionSet::default());
    }

    #[test]
    fn entries_are_checked_and_get_unique_ids() {
        let entry = json!({"name": " Notes ", "command": " true "});
        let mut twin = entry.clone();
        twin["id"] = json!("0123456789abcdef");
        let set = ActionSet::from_json(&json!({"on": true, "list": [entry, twin, twin]})).unwrap();
        assert_eq!((set.list[0].name.as_str(), set.list[0].command.as_str()), ("Notes", "true"));
        assert_eq!(set.list[1].id, "0123456789abcdef");
        assert!(set.list.iter().all(|a| is_id(&a.id)));
        assert_ne!(set.list[2].id, set.list[1].id);
        assert_eq!(ActionSet::from_json(&set.to_json()).unwrap(), set);

        for bad in [
            json!({"name": "", "command": "x"}),
            json!({"name": "x", "command": " "}),
            json!({"name": "x".repeat(25), "command": "x"}),
            json!({"name": "x", "command": "a\nb"}),
            json!({"name": "x", "command": "x".repeat(1001)}),
        ] {
            assert!(ActionSet::from_json(&json!({"list": [bad]})).is_err(), "{bad}");
        }
        let many = vec![entry; MAX_ACTIONS + 1];
        assert!(ActionSet::from_json(&json!({"list": many})).is_err());
    }

    #[test]
    fn the_phone_never_sees_commands_or_a_list_that_is_off() {
        let mut set = ActionSet::from_json(
            &json!({"on": true, "list": [{"name": "Notes", "command": "secret-cmd"}]}),
        )
        .unwrap();
        assert!(set.message().contains("Notes"));
        assert!(!set.message().contains("secret-cmd"));
        set.on = false;
        assert_eq!(serde_json::from_str::<Value>(&set.message()).unwrap(),
            json!({"t": "al", "on": 0, "a": []}));
    }
}
