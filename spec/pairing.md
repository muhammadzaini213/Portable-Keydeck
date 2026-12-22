# Pairing

Code: `tauri/src-tauri/server/src/lib.rs` (`generate_token`, `token_matches`, routing), `net.rs` (pairing URL), `qr.rs`; Android `MainActivity.parsePairingToken`.

## Token

- Every server start generates a random 128-bit token (OS random source), written as 32 lowercase hex characters. Restarting the receiver changes it.
- The pairing URL is `http://<host>:<port>/?t=<token>`. The host is the preferred LAN address: USB tethering first, then Ethernet, Wi-Fi, other interfaces and Tailscale last; Docker, bridge and loopback interfaces are skipped.
- `/ws` compares the supplied token with the current one in constant time. A missing or wrong token gets `401` and a log line `[ws] rejected client from <ip>`.

## One phone at a time

- While a phone holds the WebSocket, another `/ws` request with the right token gets `409` (`another phone is connected`) and a log line `[ws] refused <ip>: another phone is connected`. The phone shows **another phone is connected · retrying…** and keeps retrying.
- The slot frees when the phone closes or drops the connection, before its socket is closed, so an immediate reconnect works.
- A phone that leaves the network without closing is dropped by the keep-alive (see [protocol.md](protocol.md)) after 15 s.

## Who sees the token

- The receiver window and the loopback-only pairing page and QR (`/`, `/pair`, `/qr.png`).
- `/status` reports the pairing URL without the token.
- The Android app accepts a URL only when `t` is exactly 32 hex characters (case-insensitive), from the QR scanner or a pasted URL.

## Known limits

- Traffic is plain HTTP/WebSocket: the token, input, frames and audio can be read by anyone who can sniff the network.
