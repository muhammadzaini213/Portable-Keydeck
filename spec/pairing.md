# Pairing

Code: `tauri/src-tauri/server/src/lib.rs` (`generate_token`, `token_matches`, routing), `net.rs` (pairing URL), `qr.rs`; Android `MainActivity.parsePairingToken`.

## Token

- Every server start generates a random 128-bit token (OS random source), written as 32 lowercase hex characters. Restarting the receiver changes it.
- The pairing URL is `http://<host>:<port>/?t=<token>`. The host is the preferred LAN address: USB tethering first, then Ethernet, Wi-Fi, other interfaces and Tailscale last; Docker, bridge and loopback interfaces are skipped.
- `/ws` compares the supplied token with the current one in constant time. A missing or wrong token gets `401` and a log line `[ws] rejected client from <ip>`.

## Who sees the token

- The receiver window and the loopback-only pairing page and QR (`/`, `/pair`, `/qr.png`).
- `/status` reports the pairing URL without the token.
- The Android app accepts a URL only when `t` is exactly 32 hex characters (case-insensitive), from the QR scanner or a pasted URL.

## Known limits

- Traffic is plain HTTP/WebSocket: the token, input, frames and audio can be read by anyone who can sniff the network.
- More than one phone with the token can connect at the same time.
