#!/usr/bin/env bash
# Install the RetroArch udev autoconfig profile for the KeyDeck Gamepad.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../retroarch/udev/KeyDeck Gamepad.cfg"
DEST_DIR="${1:-$HOME/.config/retroarch/autoconfig/udev}"
DEST="$DEST_DIR/KeyDeck Gamepad.cfg"

if [ ! -f "$SRC" ]; then
    echo "Profile not found: $SRC" >&2
    exit 1
fi
mkdir -p "$DEST_DIR"
cp "$SRC" "$DEST"
echo "Installed: $DEST"
echo "Restart RetroArch and select input device 'KeyDeck Gamepad' on Port 1."
