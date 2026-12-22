//! LAN discovery: a phone that paired once finds the receiver again after
//! its IP address changed, without a new QR scan (spec/protocol.md).
//!
//! The phone broadcasts a UDP request to the receiver's port:
//! `KDD1 || nonce[16] || zero padding` (64 bytes). The receiver answers to
//! the sender with `KDD2 || HMAC-SHA256(token, "keydeck-discover" || nonce)[..16]
//! || port (u16, big endian)`. Only a phone that holds the token can check
//! the proof, and the token itself never travels. The request is longer
//! than the answer, so the receiver cannot be used to amplify traffic.

use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::secure;
use crate::Logger;

pub const REQUEST_MAGIC: &[u8; 4] = b"KDD1";
pub const REPLY_MAGIC: &[u8; 4] = b"KDD2";
pub const REQUEST_LEN: usize = 64;
pub const PROOF_LEN: usize = 16;
pub const REPLY_LEN: usize = 4 + PROOF_LEN + 2;

/// The proof for one request nonce.
pub fn proof(token: &[u8; 16], nonce: &[u8]) -> [u8; PROOF_LEN] {
    let mac = secure::discovery_mac(token, nonce);
    let mut out = [0u8; PROOF_LEN];
    out.copy_from_slice(&mac[..PROOF_LEN]);
    out
}

/// The answer to one datagram, or `None` when it is not a discovery request.
pub fn answer(token: &[u8; 16], request: &[u8], port: u16) -> Option<Vec<u8>> {
    if request.len() != REQUEST_LEN || &request[..4] != REQUEST_MAGIC {
        return None;
    }
    let nonce = &request[4..4 + secure::NONCE_LEN];
    let mut reply = Vec::with_capacity(REPLY_LEN);
    reply.extend_from_slice(REPLY_MAGIC);
    reply.extend_from_slice(&proof(token, nonce));
    reply.extend_from_slice(&port.to_be_bytes());
    Some(reply)
}

/// Answer discovery requests on UDP `bind:port` until `shutdown` is set.
/// A port that is busy for UDP only disables discovery.
pub fn spawn(
    bind: &str,
    port: u16,
    token: [u8; 16],
    shutdown: Arc<AtomicBool>,
    log: Logger,
) -> Option<JoinHandle<()>> {
    let socket = match UdpSocket::bind((bind, port)) {
        Ok(socket) => socket,
        Err(exc) => {
            log(&format!("[discovery] off: cannot use UDP port {port}: {exc}"));
            return None;
        }
    };
    let _ = socket.set_read_timeout(Some(Duration::from_millis(200)));
    thread::Builder::new()
        .name("keydeck-discovery".into())
        .spawn(move || {
            let mut buf = [0u8; 512];
            while !shutdown.load(Ordering::SeqCst) {
                let Ok((len, peer)) = socket.recv_from(&mut buf) else {
                    continue;
                };
                if let Some(reply) = answer(&token, &buf[..len], port) {
                    let _ = socket.send_to(&reply, peer);
                }
            }
        })
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request(nonce: [u8; 16]) -> Vec<u8> {
        let mut request = REQUEST_MAGIC.to_vec();
        request.extend_from_slice(&nonce);
        request.resize(REQUEST_LEN, 0);
        request
    }

    #[test]
    fn answers_with_the_known_vector() {
        let token: [u8; 16] = core::array::from_fn(|i| i as u8);
        let reply = answer(&token, &request([0x33; 16]), 8090).unwrap();
        let hex: String = reply[4..20].iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(&reply[..4], REPLY_MAGIC);
        assert_eq!(hex, "c701eede12e29a138445fee1d8982278");
        assert_eq!(&reply[20..], &8090u16.to_be_bytes());
        assert_eq!(reply.len(), REPLY_LEN);
        assert!(REPLY_LEN < REQUEST_LEN);
    }

    #[test]
    fn ignores_other_datagrams() {
        let token = [7u8; 16];
        assert!(answer(&token, b"KDD1", 8090).is_none());
        assert!(answer(&token, &[0u8; REQUEST_LEN], 8090).is_none());
        let mut long = request([1; 16]);
        long.push(0);
        assert!(answer(&token, &long, 8090).is_none());
    }
}
