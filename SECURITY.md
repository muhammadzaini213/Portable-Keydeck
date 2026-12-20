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
- the affected component (PC receiver / `server.py`, Android app, or the build pipeline), platform and KeyDeck version,
- steps to reproduce, or a proof of concept,
- any fix you have in mind.

You should get a first reply within 7 days. Once the issue is confirmed, a fix goes into the next release and the advisory is published with credit to you, unless you would rather stay anonymous.

## Security model

Keep these in mind when deciding whether something is a vulnerability:

- **KeyDeck controls the PC.** Anything that connects to the receiver can type, click and read the screen. The server listens on the local network (port 8090) and over Bluetooth RFCOMM on Linux, and **has no authentication yet**. Only run the receiver on networks you trust, and stop it when you are not using it.
- **Traffic is not encrypted.** Input, screen frames and audio go over plain WebSocket or RFCOMM.
- **Linux input** goes through `/dev/uinput`; the user running the receiver needs write access to it.
- **Builds are not code-signed** yet. Download installers and the APK only from this repository's Releases page.

Reports that get around these limits (for example, controlling a PC from outside its local network, or running code on the PC or phone through the protocol) are in scope. The limits themselves, such as the missing pairing authentication, are known and tracked as features.
