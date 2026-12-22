# Pairing

Code: `tauri/src-tauri/server/src/lib.rs` (`generate_token`, handshake, routing), `secure.rs`, `net.rs` (pairing URL), `qr.rs`; Android `PairingAddress`, `SecureChannel`.

## Token

- The token is a random 128-bit value (OS random source), written as 32 lowercase hex characters.
- The desktop receiver keeps it in `settings.json` in its config folder (owner-only permissions on Linux and macOS), so a paired phone reconnects after a receiver restart, and finds a receiver that moved to another address by LAN discovery ([protocol.md](protocol.md#discovery-udp)). **New pairing code** in the window makes a new token and restarts a running receiver: every phone must scan again. The headless `keydeck-server` makes a new token on every start.
- The pairing URL is `http://<host>:<port>/?t=<token>`. The host is the preferred LAN address: USB tethering first, then Ethernet, Wi-Fi, other interfaces and Tailscale last; Docker, bridge and loopback interfaces are skipped.
- The token only travels inside the QR code (or the URL the user pastes). On `/ws` the phone proves it holds it with HMAC challenge-response and the receiver proves it back ([protocol.md](protocol.md)); MACs are compared in constant time. A wrong proof gets close code `4401` and a log line `[ws] rejected client from <ip> (bad pairing token)`.
- Apps up to v1.0 put the token in the URL; such requests get `426` and the log says `old KeyDeck app, update it on the phone`. A new app that meets a v1.0 receiver (HTTP `401`) shows **update KeyDeck on the PC · retrying…**.

## One phone at a time

- While a phone holds the session, another phone that proves the right token gets close code `4409` (`another phone is connected`) and a log line `[ws] refused <ip>: another phone is connected`. A device without the token fails the handshake first, so it cannot hold the slot. The phone shows **another phone is connected · retrying…** and keeps retrying.
- The slot frees when the phone closes or drops the connection, before its socket is closed, so an immediate reconnect works.
- A phone that leaves the network without closing is dropped by the keep-alive (see [protocol.md](protocol.md)) after 15 s.

## Who sees the token

- The receiver window and the loopback-only pairing page and QR (`/`, `/pair`, `/qr.png`).
- `/status` reports the pairing URL without the token.
- The Android app accepts a URL only when `t` is exactly 32 hex characters (case-insensitive), from the QR scanner or a pasted URL.

## Known limits

- Anyone who sees the QR code or the pairing URL holds the token.
- The HTTP endpoints (`/status`, the loopback pairing page) are plain HTTP; `/status` carries no secrets.
