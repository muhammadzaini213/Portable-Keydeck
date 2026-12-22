# Protocol

Code: `tauri/src-tauri/server/src/lib.rs` (HTTP), `ws.rs` (framing), `session.rs` (messages), `stream.rs`, `audio.rs`. Tests: `tauri/src-tauri/server/tests/protocol.rs`, `tests/protocol/`.

## Transport

- Plain HTTP/1.1 on one TCP port, `8090` by default, bound to `0.0.0.0`. No TLS.
- Only `GET` is served; other methods get `501`.
- Each connection runs on its own thread; HTTP keep-alive is honoured. At most 16 connections are open at once; more are closed right after accept.

## Endpoints

| Path | Who | Response |
| --- | --- | --- |
| `/ws?t=<token>` | anyone with the current token | WebSocket upgrade; wrong or missing token → `401`, another phone already connected → `409`, both before the upgrade (see [pairing.md](pairing.md)) |
| `/status` | anyone | JSON: `app`, `port`, `pairing_url` (without token), `gamepad`, `screen_stream`, `audio_stream`, `display` |
| `/`, `/index.html`, `/pair` | loopback only | Pairing page with the QR code and URL; others get `403` |
| `/qr.png` | loopback only | QR code PNG of the pairing URL; others get `403`, `503` if the QR cannot be made |
| `/favicon.ico` | anyone | `204` |
| anything else | anyone | `404` |

## WebSocket framing

- RFC 6455, text frames only for data; one JSON object per frame.
- Client frames larger than 8192 bytes close the connection.
- Ping gets a pong; close gets a close. Fragmented frames are not supported.
- Keep-alive: the server pings every 5 s and closes the connection after 15 s without any frame from the phone (pongs count).
- Server frames are unmasked and final; writes time out after 10 s so a phone that stops reading cannot stall the stream threads.
- On connect and on disconnect the server releases every held key, button and gamepad input.

## Phone → PC messages

Field `t` selects the type. Parsing is loose on purpose (it matches the original Python server): numbers may arrive as strings, `d`/`on` are truthy values, and a message with bad fields is ignored.

| `t` | Meaning | Fields |
| --- | --- | --- |
| `k` | key down / up | `c`: Linux key code, `d`: `1` down, `0` up |
| `m` | relative mouse move | `x`, `y`: delta, rounded half-to-even |
| `b` | mouse button | `k`: `l`, `r` or `m`; `d` |
| `w` | vertical wheel | `y`: steps, positive = up |
| `p` | absolute pointer | `x`, `y`: `0..1`; optional `d`: press / release |
| `s` | screen stream | `on` |
| `au` | audio stream | `on` |
| `ao` | phone-only audio | `phone` |
| `v` | display fit | `w`, `h`: phone size in px; `0, 0` restores |
| `g` | gamepad state | `m`: button mask, `x`, `y`: stick `-1..1` |
| `reset` | release everything | — |

Unknown types are ignored.

## PC → phone messages

| `t` | Meaning | Fields |
| --- | --- | --- |
| `f` | screen frame | `w`, `h`: px, `d`: base64 JPEG |
| `a` | audio chunk | `r`: sample rate (16000), `d`: base64 PCM16 little-endian mono, 80 ms |

Frames and audio are sent only to clients that asked for them with `s` / `au`.
