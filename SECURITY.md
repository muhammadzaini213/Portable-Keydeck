# Security Policy

## Supported versions

Only the latest release on [GitHub Releases](https://github.com/muhammadzaini213/Portable-Keydeck/releases/latest) gets security fixes. Please update before reporting.

| Version | Supported |
| --- | --- |
| Latest release | Yes |
| Older releases | No |

## Reporting a vulnerability

**Do not open a public issue for security problems.**

Report it privately through GitHub instead:

1. Open the repository's [**Security** tab](https://github.com/muhammadzaini213/Portable-Keydeck/security).
2. Choose **Report a vulnerability** and fill in the form.

Please include:

- what the problem is and what an attacker could do with it,
- the affected component (PC receiver / server in `tauri/src-tauri/server`, Android app, or the build pipeline), platform and KeyDeck version,
- steps to reproduce, or a proof of concept,
- any fix you have in mind.

You should get a first reply within 7 days. Once the issue is confirmed, a fix goes into the next release and the advisory is published with credit to you, unless you would rather stay anonymous.

## Security model

Keep these in mind when deciding whether something is a vulnerability:

- **KeyDeck controls the PC.** Anything that connects with the pairing token can type, click and read the screen. The receiver keeps a random 128-bit token (in its settings file, readable by the user only) and puts it only in the pairing QR code and URL; the token itself is never sent: on `/ws` the phone and the receiver prove they hold it with an HMAC challenge-response, and only one phone can be connected at a time. The pairing page and QR (`/`, `/pair`, `/qr.png`) answer loopback requests for a loopback host name only, requests from web pages (with an `Origin` header) are refused everywhere, and `/status` never includes the token. Press **New pairing code** to unpair every phone. Stop the receiver when you are not using it.
- **Traffic is encrypted and authenticated.** Every WebSocket message is sealed with AES-256-GCM, with one key per direction derived (HKDF-SHA256) from the token and fresh nonces of both sides, and an implicit frame counter, so modified, replayed or reordered frames end the session. Someone on the network sees only frame sizes and timing. Anyone who sees the QR code or the pairing URL (for example on screen) holds the token and can connect; do not expose port 8090 to the internet. The HTTP endpoints (`/status`, the pairing page on loopback) stay plain HTTP. LAN discovery answers only with an HMAC over the phone's nonce and the port, never the token.
- **The phone can start only the actions you registered.** The list under **Actions on this PC** in the receiver window is empty and switched off by default. Commands are typed there, stay in the receiver's settings file and run in the system shell as your user, without asking. The phone gets names and random IDs and can only send an ID back; unknown IDs, and all of them while the switch is off, are refused and logged. Whoever holds the pairing token can start these actions (and can type on the PC anyway), so register nothing you would not want started by accident.
- **DECK macros can type anything on the PC.** They run only when their button is touched. An imported profile file is checked strictly, and the app asks before adding it, but it cannot judge what a macro does: import only files you trust. Macro texts are stored unencrypted on the phone and in exported files, so do not put passwords in them.
- **Linux input** goes through `/dev/uinput`; the user running the receiver needs write access to it.
- **Builds are not code-signed** yet. Download installers and the APK only from this repository's Releases page.

Reports that get around these limits (for example, controlling a PC from outside its local network, bypassing or guessing the pairing token, leaking it through `/status` or the pairing page to non-loopback clients, or running code on the PC or phone through the protocol other than a registered action) are in scope. Breaking the encryption or the handshake (decrypting or forging frames, connecting without the token, replaying a session) is in scope too. The limits themselves, such as unsigned desktop builds, are known.
