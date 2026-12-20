#!/usr/bin/env bash
# Stamp a semver version (X.Y.Z) into the Tauri and Android app metadata.
# Used by CI when building a vX.Y.Z tag:  bash scripts/ci-set-version.sh 1.2.3
set -euo pipefail

VERSION="${1:?usage: ci-set-version.sh X.Y.Z}"
if ! [[ "$VERSION" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
    echo "Not a semver X.Y.Z version: $VERSION" >&2
    exit 1
fi
MAJOR="${BASH_REMATCH[1]}"
MINOR="${BASH_REMATCH[2]}"
PATCH="${BASH_REMATCH[3]}"
# Android versionCode must grow with every release: MMmmpp (e.g. 1.2.3 -> 10203).
CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

python3 - "$ROOT" "$VERSION" "$CODE" <<'EOF'
import json, re, sys
root, version, code = sys.argv[1], sys.argv[2], sys.argv[3]

conf_path = f"{root}/tauri/src-tauri/tauri.conf.json"
with open(conf_path, encoding="utf-8") as f:
    conf = json.load(f)
conf["version"] = version
with open(conf_path, "w", encoding="utf-8") as f:
    json.dump(conf, f, indent=2)
    f.write("\n")

cargo_path = f"{root}/tauri/src-tauri/Cargo.toml"
with open(cargo_path, encoding="utf-8") as f:
    cargo = f.read()
cargo = re.sub(r'(?m)^version = "[^"]*"', f'version = "{version}"', cargo, count=1)
with open(cargo_path, "w", encoding="utf-8") as f:
    f.write(cargo)

manifest_path = f"{root}/android/AndroidManifest.xml"
with open(manifest_path, encoding="utf-8") as f:
    manifest = f.read()
manifest = re.sub(r'android:versionCode="[^"]*"', f'android:versionCode="{code}"', manifest, count=1)
manifest = re.sub(r'android:versionName="[^"]*"', f'android:versionName="{version}"', manifest, count=1)
with open(manifest_path, "w", encoding="utf-8") as f:
    f.write(manifest)
EOF

echo "Version set to $VERSION (Android versionCode $CODE)"
