//! Subscriber list shared by the screen and audio streamers: one worker
//! thread runs while at least one client is subscribed.

use std::collections::BTreeMap;
use std::io;
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;

/// Sends one text message to a client.
pub type SendFn = Arc<dyn Fn(&str) -> io::Result<()> + Send + Sync>;

#[derive(Default)]
struct State {
    subscribers: BTreeMap<u64, SendFn>,
    running: bool,
    handle: Option<JoinHandle<()>>,
}

#[derive(Default)]
pub struct Hub {
    state: Mutex<State>,
}

impl Hub {
    /// Add a subscriber; `spawn` starts the worker when none is running.
    pub fn subscribe(&self, key: u64, send: SendFn, spawn: impl FnOnce() -> JoinHandle<()>) {
        let mut state = self.state.lock().unwrap();
        state.subscribers.insert(key, send);
        if !state.running {
            state.running = true;
            if let Some(old) = state.handle.take() {
                // The previous worker already left its loop; reap it.
                drop(old);
            }
            state.handle = Some(spawn());
        }
    }

    pub fn unsubscribe(&self, key: u64) {
        self.state.lock().unwrap().subscribers.remove(&key);
    }

    /// Current subscribers for the worker. `None` means none are left: the
    /// worker must exit (it is marked stopped in the same step).
    pub fn snapshot(&self) -> Option<Vec<(u64, SendFn)>> {
        self.snapshot_or_stop(|| {})
    }

    /// Like [`Hub::snapshot`]; `cleanup` runs before the worker is marked
    /// stopped, so it cannot touch what a new worker has just started.
    pub fn snapshot_or_stop(&self, cleanup: impl FnOnce()) -> Option<Vec<(u64, SendFn)>> {
        let mut state = self.state.lock().unwrap();
        if state.subscribers.is_empty() {
            cleanup();
            state.running = false;
            return None;
        }
        Some(
            state
                .subscribers
                .iter()
                .map(|(k, v)| (*k, v.clone()))
                .collect(),
        )
    }

    /// Current subscribers, possibly none; does not stop the worker.
    pub fn peek(&self) -> Vec<(u64, SendFn)> {
        let state = self.state.lock().unwrap();
        state
            .subscribers
            .iter()
            .map(|(k, v)| (*k, v.clone()))
            .collect()
    }

    /// Send to every subscriber, dropping the ones whose connection failed.
    pub fn broadcast(&self, subscribers: &[(u64, SendFn)], payload: &str) {
        for (key, send) in subscribers {
            if send(payload).is_err() {
                self.unsubscribe(*key);
            }
        }
    }

    /// Drop all subscribers and return the worker so the caller can join it.
    pub fn clear(&self) -> Option<JoinHandle<()>> {
        let mut state = self.state.lock().unwrap();
        state.subscribers.clear();
        state.handle.take()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cleanup_runs_only_when_the_worker_stops_and_peek_never_stops_it() {
        let hub = Hub::default();
        let spawned = std::cell::Cell::new(0);
        let spawn = || {
            spawned.set(spawned.get() + 1);
            std::thread::spawn(|| {})
        };
        let send: SendFn = std::sync::Arc::new(|_| Ok(()));
        hub.subscribe(1, send.clone(), spawn);
        assert!(hub.snapshot_or_stop(|| panic!("still subscribed")).is_some());
        hub.unsubscribe(1);
        assert!(hub.peek().is_empty());
        // The worker has not stopped yet, so it serves the new subscriber.
        hub.subscribe(1, send.clone(), spawn);
        assert_eq!(spawned.get(), 1);
        hub.unsubscribe(1);
        let mut cleaned = false;
        assert!(hub.snapshot_or_stop(|| cleaned = true).is_none());
        assert!(cleaned);
        hub.subscribe(1, send, spawn);
        assert_eq!(spawned.get(), 2);
    }
}
