#!/usr/bin/env bash
# Stamp one app version into every place that carries it:
#   tauri/src-tauri/tauri.conf.json   "version"
#   tauri/src-tauri/Cargo.toml        [package] version
#   tauri/src-tauri/Cargo.lock        keydeck package version
#   android/AndroidManifest.xml       versionName + versionCode
#
# Usage: ci-set-version.sh VERSION CODE
#   VERSION  X.Y.Z or X.Y.Z+N (N = build number, numeric)
#   CODE     Android versionCode, a positive integer that must grow with
#            every build (CI passes the workflow run number)
#
# The base version (X.Y.Z) lives in tauri.conf.json; CI reads it from there.
set -euo pipefail

VERSION="${1:?usage: ci-set-version.sh VERSION CODE}"
CODE="${2:?usage: ci-set-version.sh VERSION CODE}"

if ! [[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(\+[0-9]+)?$ ]]; then
    echo "Not a version of the form X.Y.Z or X.Y.Z+N: $VERSION" >&2
    exit 1
fi
if ! [[ "$CODE" =~ ^[1-9][0-9]*$ ]] || [ "$CODE" -gt 2100000000 ]; then
    echo "Android versionCode must be an integer from 1 to 2100000000: $CODE" >&2
    exit 1
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# Windows runners have "python" but not always a working "python3".
PY=python3
if ! python3 -c "" >/dev/null 2>&1; then PY=python; fi

"$PY" - "$ROOT" "$VERSION" "$CODE" <<'EOF'
import json, re, sys
root, version, code = sys.argv[1], sys.argv[2], sys.argv[3]

def rewrite(path, pattern, replacement, flags=0):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    new, count = re.subn(pattern, replacement, text, count=1, flags=flags)
    if count != 1:
        sys.exit(f"{path}: version field not found ({pattern})")
    with open(path, "w", encoding="utf-8") as f:
        f.write(new)

conf_path = f"{root}/tauri/src-tauri/tauri.conf.json"
with open(conf_path, encoding="utf-8") as f:
    conf = json.load(f)
conf["version"] = version
with open(conf_path, "w", encoding="utf-8") as f:
    json.dump(conf, f, indent=2)
    f.write("\n")

src = f"{root}/tauri/src-tauri"
rewrite(f"{src}/Cargo.toml", r'(?m)^version = "[^"]*"', f'version = "{version}"')
rewrite(f"{src}/Cargo.lock", r'(name = "keydeck"\nversion = )"[^"]*"', rf'\g<1>"{version}"')

manifest = f"{root}/android/AndroidManifest.xml"
rewrite(manifest, r'android:versionCode="[^"]*"', f'android:versionCode="{code}"')
rewrite(manifest, r'android:versionName="[^"]*"', f'android:versionName="{version}"')
EOF

echo "Version $VERSION stamped (Android versionCode $CODE)"
