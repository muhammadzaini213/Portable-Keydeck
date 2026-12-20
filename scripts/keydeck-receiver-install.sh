#!/usr/bin/env bash
# Install the KeyDeck Tauri receiver for the current user:
#   ~/.local/share/keydeck/          binary + server.py + web/
#   ~/.local/bin/keydeck-receiver    launcher (sets KEYDECK_SERVER)
#   ~/.local/share/applications/keydeck-receiver.desktop
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BIN_SRC="$APP_DIR/tauri/src-tauri/target/release/keydeck"
DEST="$HOME/.local/share/keydeck"
BIN_DIR="$HOME/.local/bin"
APPS_DIR="$HOME/.local/share/applications"
ICON_DEST="$HOME/.local/share/icons/hicolor/256x256/apps/keydeck.png"

if [ ! -x "$BIN_SRC" ]; then
    echo "Building Tauri receiver (cargo build --release)..."
    (cd "$APP_DIR/tauri/src-tauri" && cargo build --release)
fi

mkdir -p "$DEST/web" "$BIN_DIR" "$APPS_DIR" "$(dirname "$ICON_DEST")"

install -m 755 "$BIN_SRC" "$DEST/keydeck-receiver.bin"
install -m 644 "$APP_DIR/server.py" "$DEST/server.py"
rm -rf "$DEST/web"
mkdir -p "$DEST/web"
cp -r "$APP_DIR/web/." "$DEST/web/"

cat > "$BIN_DIR/keydeck-receiver" <<'EOF'
#!/usr/bin/env bash
export KEYDECK_SERVER="$HOME/.local/share/keydeck/server.py"
export KEYDECK_PYTHON="${KEYDECK_PYTHON:-python3}"
exec "$HOME/.local/share/keydeck/keydeck-receiver.bin" "$@"
EOF
chmod 755 "$BIN_DIR/keydeck-receiver"

if [ -f "$APP_DIR/tauri/src-tauri/icons/128x128@2x.png" ]; then
    install -m 644 "$APP_DIR/tauri/src-tauri/icons/128x128@2x.png" "$ICON_DEST"
else
    install -m 644 "$APP_DIR/android/res/drawable/ic_launcher.png" "$ICON_DEST"
fi

cat > "$APPS_DIR/keydeck-receiver.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=KeyDeck Receiver
Comment=PC receiver for the KeyDeck phone keyboard, touchpad, screen and audio
Exec=$BIN_DIR/keydeck-receiver
Icon=$ICON_DEST
Terminal=false
Categories=Utility;
Keywords=KeyDeck;keyboard;touchpad;mouse;remote;
StartupNotify=true
EOF
chmod 644 "$APPS_DIR/keydeck-receiver.desktop"

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APPS_DIR" >/dev/null 2>&1 || true
fi

echo "Installed:"
echo "  binary  : $DEST/keydeck-receiver.bin"
echo "  server  : $DEST/server.py (+ web/)"
echo "  launcher: $BIN_DIR/keydeck-receiver"
echo "  menu    : $APPS_DIR/keydeck-receiver.desktop"
