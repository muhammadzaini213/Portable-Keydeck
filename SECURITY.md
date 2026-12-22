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

- **KeyDeck controls the PC.** Anything that connects with the pairing token can type, click and read the screen. Each receiver start generates a random 128-bit token and puts it only in the pairing QR code and URL; `/ws` requires it and rejects missing or wrong tokens with HTTP 401, and only one phone can be connected at a time (a second one gets HTTP 409). The pairing page and QR (`/`, `/pair`, `/qr.png`) answer loopback requests only, and `/status` never includes the token. Restarting the receiver rotates the token, so scan again after a restart. Stop the receiver when you are not using it.
- **Traffic is not encrypted.** Input, screen frames, audio and the pairing token in the URL go over plain HTTP/WebSocket on the local network. Someone who can sniff the network or read the token can still connect; use a network you trust and do not expose port 8090 to the internet.
- **Linux input** goes through `/dev/uinput`; the user running the receiver needs write access to it.
- **Builds are not code-signed** yet. Download installers and the APK only from this repository's Releases page.

Reports that get around these limits (for example, controlling a PC from outside its local network, bypassing or guessing the pairing token, leaking it through `/status` or the pairing page to non-loopback clients, or running code on the PC or phone through the protocol) are in scope. The limits themselves, such as unencrypted traffic and unsigned builds, are known.
