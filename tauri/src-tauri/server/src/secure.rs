//! Encrypted transport (protocol v2): the pairing token never crosses the
//! network. After the WebSocket opens, both sides prove they hold the token
//! with HMAC challenge-response over fresh nonces, derive one AES-256-GCM key
//! per direction with HKDF, and every data frame is sealed.
//!
//! Handshake (binary WebSocket frames):
//!
//! ```text
//! server -> phone  "KDS1" || ns[16]
//! phone  -> server "KDC1" || nc[16] || HMAC(token, "keydeck-auth-c" || ns || nc)
//! server -> phone  "KDS2" ||          HMAC(token, "keydeck-auth-s" || ns || nc)
//! ```
//!
//! `token` is the 16 raw bytes of the 32-hex-character pairing token.
//! Keys: HKDF-SHA256(salt = ns || nc, ikm = token), info "keydeck v2 c2s" and
//! "keydeck v2 s2c", 32 bytes each. Data frames are binary:
//! AES-256-GCM(key, nonce = 0u32 || counter u64 big-endian, JSON text), with
//! a counter per direction that starts at 0 and is not sent: a dropped,
//! replayed, reordered or modified frame fails to open.

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use sha2::Sha256;

pub const NONCE_LEN: usize = 16;
pub const MAC_LEN: usize = 32;
pub const SERVER_HELLO: &[u8; 4] = b"KDS1";
pub const CLIENT_AUTH: &[u8; 4] = b"KDC1";
pub const SERVER_PROOF: &[u8; 4] = b"KDS2";
/// AES-GCM tag added to every sealed frame.
pub const TAG_LEN: usize = 16;

const LABEL_CLIENT: &[u8] = b"keydeck-auth-c";
const LABEL_DISCOVER: &[u8] = b"keydeck-discover";
const LABEL_SERVER: &[u8] = b"keydeck-auth-s";
const INFO_C2S: &[u8] = b"keydeck v2 c2s";
const INFO_S2C: &[u8] = b"keydeck v2 s2c";

/// WebSocket close codes the phone acts on.
pub const CLOSE_BAD_TOKEN: u16 = 4401;
pub const CLOSE_BUSY: u16 = 4409;

/// The 16 raw bytes of a 32-character hex token; `None` if malformed.
pub fn token_bytes(token: &str) -> Option<[u8; 16]> {
    let hex = token.as_bytes();
    if hex.len() != 32 {
        return None;
    }
    let digit = |c: u8| (c as char).to_digit(16).map(|d| d as u8);
    let mut out = [0u8; 16];
    for (i, byte) in out.iter_mut().enumerate() {
        *byte = digit(hex[2 * i])? << 4 | digit(hex[2 * i + 1])?;
    }
    Some(out)
}

pub fn random_nonce() -> Result<[u8; NONCE_LEN], String> {
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::fill(&mut nonce).map_err(|e| format!("random source failed: {e}"))?;
    Ok(nonce)
}

fn mac(token: &[u8; 16], label: &[u8], ns: &[u8], nc: &[u8]) -> [u8; MAC_LEN] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(token).expect("HMAC takes any key");
    mac.update(label);
    mac.update(ns);
    mac.update(nc);
    mac.finalize().into_bytes().into()
}

/// The phone's proof that it holds the token.
pub fn client_mac(token: &[u8; 16], ns: &[u8], nc: &[u8]) -> [u8; MAC_LEN] {
    mac(token, LABEL_CLIENT, ns, nc)
}

/// The receiver's proof that it holds the token.
pub fn server_mac(token: &[u8; 16], ns: &[u8], nc: &[u8]) -> [u8; MAC_LEN] {
    mac(token, LABEL_SERVER, ns, nc)
}

/// The receiver's answer to a discovery request (see `discovery.rs`).
pub fn discovery_mac(token: &[u8; 16], nonce: &[u8]) -> [u8; MAC_LEN] {
    mac(token, LABEL_DISCOVER, nonce, &[])
}

/// Constant-time comparison of two MACs.
pub fn mac_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// One direction of the session: a key and its frame counter.
pub struct Channel {
    cipher: Aes256Gcm,
    counter: u64,
}

impl Channel {
    fn derive(token: &[u8; 16], ns: &[u8], nc: &[u8], info: &[u8]) -> Channel {
        let mut salt = Vec::with_capacity(ns.len() + nc.len());
        salt.extend_from_slice(ns);
        salt.extend_from_slice(nc);
        let mut key = [0u8; 32];
        Hkdf::<Sha256>::new(Some(&salt), token)
            .expand(info, &mut key)
            .expect("32 bytes is a valid HKDF length");
        Channel {
            cipher: Aes256Gcm::new_from_slice(&key).expect("32-byte key"),
            counter: 0,
        }
    }

    fn nonce(&mut self) -> Option<[u8; 12]> {
        let mut nonce = [0u8; 12];
        nonce[4..].copy_from_slice(&self.counter.to_be_bytes());
        self.counter = self.counter.checked_add(1)?;
        Some(nonce)
    }

    /// Encrypt the next frame.
    pub fn seal(&mut self, plaintext: &[u8]) -> Option<Vec<u8>> {
        let nonce = self.nonce()?;
        self.cipher
            .encrypt(Nonce::from_slice(&nonce), plaintext)
            .ok()
    }

    /// Decrypt the next frame; `None` if it was modified, replayed or out of order.
    pub fn open(&mut self, sealed: &[u8]) -> Option<Vec<u8>> {
        let nonce = self.nonce()?;
        self.cipher.decrypt(Nonce::from_slice(&nonce), sealed).ok()
    }
}

/// Both directions, as seen from one side.
pub struct Session {
    pub send: Channel,
    pub recv: Channel,
}

impl Session {
    /// The receiver's side: sends with the s2c key, receives with c2s.
    pub fn server(token: &[u8; 16], ns: &[u8], nc: &[u8]) -> Session {
        Session {
            send: Channel::derive(token, ns, nc, INFO_S2C),
            recv: Channel::derive(token, ns, nc, INFO_C2S),
        }
    }

    /// The phone's side (used by tests and tools).
    pub fn client(token: &[u8; 16], ns: &[u8], nc: &[u8]) -> Session {
        Session {
            send: Channel::derive(token, ns, nc, INFO_C2S),
            recv: Channel::derive(token, ns, nc, INFO_S2C),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const TOKEN: &str = "000102030405060708090a0b0c0d0e0f";

    #[test]
    fn token_hex_parses() {
        assert_eq!(token_bytes(TOKEN).unwrap()[15], 15);
        assert!(token_bytes("00").is_none());
        assert!(token_bytes("zz0102030405060708090a0b0c0d0e0f").is_none());
        assert_eq!(token_bytes("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF").unwrap(), [0xFF; 16]);
    }

    #[test]
    fn both_sides_talk_and_reject_tampering() {
        let token = token_bytes(TOKEN).unwrap();
        let (ns, nc) = ([1u8; 16], [2u8; 16]);
        let mut phone = Session::client(&token, &ns, &nc);
        let mut pc = Session::server(&token, &ns, &nc);
        for text in ["{\"t\":\"k\"}", "{\"t\":\"m\",\"x\":1}"] {
            let sealed = phone.send.seal(text.as_bytes()).unwrap();
            assert_eq!(sealed.len(), text.len() + TAG_LEN);
            assert_eq!(pc.recv.open(&sealed).unwrap(), text.as_bytes());
        }
        let back = pc.send.seal(b"frame").unwrap();
        assert_eq!(phone.recv.open(&back).unwrap(), b"frame");

        // A replayed frame (old counter) fails, and so does a modified one.
        let first = phone.send.seal(b"a").unwrap();
        assert!(pc.recv.open(&first).is_some());
        assert!(pc.recv.open(&first).is_none());
        let mut forged = phone.send.seal(b"b").unwrap();
        forged[0] ^= 1;
        assert!(pc.recv.open(&forged).is_none());
    }

    #[test]
    fn wrong_token_gives_other_keys_and_macs() {
        let a = token_bytes(TOKEN).unwrap();
        let b = token_bytes("ffffffffffffffffffffffffffffffff").unwrap();
        let (ns, nc) = ([3u8; 16], [4u8; 16]);
        assert!(!mac_eq(&client_mac(&a, &ns, &nc), &client_mac(&b, &ns, &nc)));
        assert!(!mac_eq(&client_mac(&a, &ns, &nc), &server_mac(&a, &ns, &nc)));
        let sealed = Session::client(&b, &ns, &nc).send.seal(b"x").unwrap();
        assert!(Session::server(&a, &ns, &nc).recv.open(&sealed).is_none());
    }

    /// Fixed vectors shared with the Android app and tests/protocol/parity.py.
    #[test]
    fn known_vectors() {
        let token = token_bytes(TOKEN).unwrap();
        let (ns, nc) = ([0x11u8; 16], [0x22u8; 16]);
        let hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();
        let c = client_mac(&token, &ns, &nc);
        let s = server_mac(&token, &ns, &nc);
        let sealed = Session::client(&token, &ns, &nc).send.seal(b"{\"t\":\"reset\"}").unwrap();
        assert_eq!(hex(&c), KNOWN_CLIENT_MAC);
        assert_eq!(hex(&s), KNOWN_SERVER_MAC);
        assert_eq!(hex(&sealed), KNOWN_SEALED);
    }

    // Computed independently with Python's hmac/hashlib and `cryptography`.
    const KNOWN_CLIENT_MAC: &str =
        "6d94ff9c7011f5910b55a2d927e12cf7f73e68c934471284f6cfe7b367be04a7";
    const KNOWN_SERVER_MAC: &str =
        "4a42e55b887b702f1d35cb9d4ff44e9ce9f3259442ee658fe0f3c9496800c2af";
    const KNOWN_SEALED: &str = "89328395df7bf72ad1646874164fa5a55ff9cab1c7d3b5f6e90a0258c7";
}
