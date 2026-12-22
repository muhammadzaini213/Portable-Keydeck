# Versions and releases

## Version

- Format `MAJOR.MINOR.PATCH+BUILD_COUNT`, stored in `VERSION` at the repo root (no `v`).
- `scripts/version.py` writes it into `tauri/src-tauri/tauri.conf.json` (`X.Y.Z`), both `Cargo.toml` files and the repo's packages in `Cargo.lock` (`X.Y.Z`), and `android/AndroidManifest.xml` (`versionName` = `X.Y.Z`, `versionCode` = `BUILD_COUNT`).
- `BUILD_COUNT` goes up on every merged pull request and never resets, so every APK installs as an update. It continues from 29, the last Android `versionCode` the old run-number scheme shipped.
- Per pull request: `set X.Y.0` for the first one of a milestone, `bump build` for later ones, `bump patch` for a fix to a released version. See [CONTRIBUTING.md](../CONTRIBUTING.md#versions).

## CI (`.github/workflows/release.yml`)

| Trigger | Does |
| --- | --- |
| pull request, push to `main`, manual run | `version.py check`, server tests (all OSes), parity test against the old Python server (Linux), APK and receiver builds; files kept as workflow artifacts |
| tag `v*` | the same, then checks that the tag equals `v` + `VERSION` and publishes one GitHub release with that tag and name, marked latest |

## Release

When a milestone is done (or a patch is merged): `T=$(python3 scripts/version.py tag)`, `git tag -a "$T" -m "$T"`, `git push origin "$T"`. Release assets: `KeyDeck.apk`, the installers listed in [apps.md](apps.md), and `KeyDeck-Gamepad-RetroArch.cfg`.

## Signing

- APK: signed with `android/debug.keystore`. In CI it comes from the `ANDROID_KEYSTORE_BASE64` secret, with `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and optionally `ANDROID_KEY_PASSWORD` (defaults `android`, `keydeck`, the keystore password).
- Tag builds set `ANDROID_REQUIRE_KEYSTORE=1`: without the keystore secret they fail instead of shipping a throwaway key that could not update the previous release. Pull requests and `main` builds fall back to a throwaway key.
- Escape hatch until the keystore exists: the repository variable `ANDROID_ALLOW_THROWAWAY_KEY=true` lets tag builds use a throwaway key. Such a release must say in its notes that its APK cannot update, or be updated by, a properly signed one. Delete the variable once the secrets are set.
- Desktop installers are not code-signed.
