# Protocol

Code: `tauri/src-tauri/server/src/lib.rs` (HTTP, sessions), `ws.rs` (framing), `secure.rs` (handshake, encryption), `discovery.rs` (LAN discovery), `session.rs` (messages), `actions.rs` (PC actions), `stream.rs`, `audio.rs`; Android `DeckSocketClient`, `SecureChannel`, `ReceiverFinder`. Tests: `tauri/src-tauri/server/tests/protocol.rs`, `tests/protocol/`.

## Transport

- HTTP/1.1 on one TCP port, `8090` by default, bound to `0.0.0.0`. The HTTP endpoints are plain; everything on the WebSocket is encrypted (see below).
- UDP on the same port number answers discovery requests (below). If that UDP port is busy, discovery is off and the log says so; the rest works.
- Only `GET` is served; other methods get `501`.
- Each connection runs on its own thread; HTTP keep-alive is honoured. At most 16 connections are open at once; more are closed right after accept.
- A request head must arrive within 10 s, and a keep-alive connection may idle that long; then it is closed.
- A request with an `Origin` header gets `403` on every path: it comes from a web page, and the app never sends one. No CORS headers are sent.

## Endpoints

| Path | Who | Response |
| --- | --- | --- |
| `/ws` | anyone | WebSocket upgrade, then the pairing handshake below. A `t` query parameter (apps up to v1.0 sent the token in the URL) gets `426` before the upgrade. The app sends `/ws?v=2`. |
| `/status` | anyone | JSON: `app`, `port`, `pairing_url` (without token), `gamepad`, `screen_stream`, `audio_stream`, `display`, `h264` (ffmpeg H.264 encoder or `null`) |
| `/`, `/index.html`, `/pair` | loopback only, and `Host` must be `localhost`, `127.0.0.1` or `[::1]` | Pairing page with the QR code and URL; others get `403` |
| `/qr.png` | same as `/pair` | QR code PNG of the pairing URL; others get `403`, `503` if the QR cannot be made |
| `/favicon.ico` | anyone | `204` |
| anything else | anyone | `404` |

## WebSocket framing

- RFC 6455. After the handshake, data travels only in binary frames, each one encrypted JSON object; a text frame closes the connection (close code 1008).
- Client frames larger than 8192 bytes close the connection.
- Ping gets a pong; close gets a close. Fragmented frames are not supported.
- Keep-alive: the server pings every 5 s and closes the connection after 15 s without any frame from the phone (pongs count).
- Server frames are unmasked and final; writes time out after 10 s so a phone that stops reading cannot stall the stream threads.
- On connect and on disconnect the server releases every held key, button and gamepad input.

## Pairing handshake and encryption

All handshake frames are binary. `token` is the 16 raw bytes of the 32-hex-character pairing token; `ns` and `nc` are 16 random bytes from the receiver and the phone.

| Step | Direction | Payload |
| --- | --- | --- |
| 1 | PC → phone | `"KDS1"` ‖ `ns` |
| 2 | phone → PC | `"KDC1"` ‖ `nc` ‖ HMAC-SHA256(`token`, `"keydeck-auth-c"` ‖ `ns` ‖ `nc`) |
| 3 | PC → phone | `"KDS2"` ‖ HMAC-SHA256(`token`, `"keydeck-auth-s"` ‖ `ns` ‖ `nc`) |

- The phone must send step 2 within 5 s. Anything else (no reply, a text frame, a wrong length) gets close code `1002`.
- A wrong proof gets close code `4401` (`pairing token rejected`); the phone forgets the receiver and opens the scanner.
- A right proof while another phone holds the session gets close code `4409` (`another phone is connected`); only a phone that proved the token can take the slot.
- The phone checks the step 3 proof (constant time) and drops the connection if it is wrong: whatever answered does not hold the token.

Keys: HKDF-SHA256 with salt `ns` ‖ `nc` and the token as input key material; info `"keydeck v2 c2s"` gives the phone → PC key, `"keydeck v2 s2c"` the PC → phone key, 32 bytes each.

Frames: AES-256-GCM, nonce = 4 zero bytes ‖ frame counter (u64, big-endian), no associated data, 16-byte tag appended. Each direction counts from 0 and the counter is not sent, so a dropped, replayed, reordered or modified frame fails to open and ends the session (close code `1008`). Control frames (ping, pong, close) are not encrypted and carry no data.

Test vectors (token `000102…0f`, `ns` = 16 × `0x11`, `nc` = 16 × `0x22`) are in `secure.rs` and computed independently with Python's `cryptography`; the Android `SecureChannel` gives the same bytes.

## Discovery (UDP)

A paired phone whose saved address stops answering looks for the receiver on the LAN, so a new IP address (DHCP, another network) or port does not need a new QR scan.

- Request, phone → broadcast (every interface broadcast address and `255.255.255.255`) on the last known port: `KDD1 || nonce[16] || zero padding`, exactly 64 bytes. Sent every 500 ms for up to 2.5 s.
- Answer, receiver → sender: `KDD2 || HMAC-SHA256(token, "keydeck-discover" || nonce)[0..16] || port (u16, big endian)`, 22 bytes. Any other datagram is ignored.
- The phone accepts only an answer whose proof matches its saved token (constant-time compare), then connects to the sender's address and the given port and runs the normal handshake. It saves the new address.
- The token never travels and a fresh nonce gives an unrelated proof, so a listener learns only that a KeyDeck receiver runs at that address (as a port scan would). The request is longer than the answer, so the receiver cannot amplify traffic.
- The phone starts searching after 2 failed connects in a row and again after every 3 more; a busy receiver, an old receiver or a rejected token do not count.
- Test vector: token `000102…0f`, nonce 16 × `0x33` → proof `c701eede12e29a138445fee1d8982278` (Rust test, Python, Android `SecureChannel`).

## Phone → PC messages

Each message is the decrypted plaintext of one binary frame. Field `t` selects the type. Parsing is loose on purpose (it matches the original Python server): numbers may arrive as strings, `d`/`on` are truthy values, and a message with bad fields is ignored.

| `t` | Meaning | Fields |
| --- | --- | --- |
| `k` | key down / up | `c`: Linux key code (accepted ones: [input.md](input.md)), `d`: `1` down, `0` up |
| `m` | relative mouse move | `x`, `y`: delta, rounded half-to-even |
| `b` | mouse button | `k`: `l`, `r` or `m`; `d` |
| `w` | vertical wheel | `y`: steps, positive = up |
| `p` | absolute pointer | `x`, `y`: `0..1`; optional `d`: press / release |
| `s` | screen stream | `on`; optional `c`: codecs the phone can show, a name or a list in order of preference (`["h264", "jpeg"]`). H.264 is used when it comes first and the receiver has an encoder; otherwise JPEG. Sending `s` with `on` again restarts the stream (fresh keyframe). |
| `au` | audio stream | `on` |
| `ao` | phone-only audio | `phone` |
| `v` | display fit | `w`, `h`: phone size in px; `0, 0` restores |
| `g` | gamepad state | `m`: button mask, `x`, `y`: stick `-1..1` |
| `al` | subscribe to the list of PC actions | — ; answered with `al`, and again after every change |
| `x` | start a PC action | `i`: ID from the list, a string; answered with `xr`. Any other field is ignored |
| `reset` | release everything | — |

Unknown types are ignored.

## PC → phone messages

| `t` | Meaning | Fields |
| --- | --- | --- |
| `f` | screen frame | `w`, `h`: px, `d`: base64 JPEG |
| `v` | H.264 access unit | `w`, `h`: px, `d`: base64 Annex B access unit (starts with an access unit delimiter; SPS and PPS precede every keyframe) |
| `a` | audio chunk | `r`: sample rate (16000), `d`: base64 PCM16 little-endian mono, 80 ms |
| `al` | PC actions | `on`: `1` / `0`, `a`: list of `{"i": ID, "n": name}`, empty while off |
| `xr` | answer to `x` | `ok`: `1` started, `0` not; `e`: `null`, `off`, `unknown`, `repeated` or `failed` |

Frames and audio are sent only to clients that asked for them with `s` / `au`, and the action list only after `al`, so older apps never get it. Receivers before v1.5 ignore `al`; the app then hides PC actions.

## PC actions

- An action is a name (1 to 24 characters), a command line (1 to 1000 characters, one line) and a random 64-bit ID (16 hex digits) made by the receiver. At most 32. Commands never leave the PC and the protocol has no way to add or change one.
- Off and empty by default. Switching off or removing an entry works at once, also for a phone that still shows the button.
- `x` with an ID that is not in the list, or while the feature is off, is refused and logged. The same action does not start twice within 500 ms.
- The command runs in the system shell (`/bin/sh -c`, `cmd /D /S /C`) as the receiver's user, in the home folder, without input or output, in its own process group so it outlives the receiver. `ok: 1` means the shell started; a command that ends with an error is logged with its exit code.
