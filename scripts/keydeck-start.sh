#!/usr/bin/env bash
# Desktop launcher: start the KeyDeck server and open the pairing QR page.
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${KEYDECK_PORT:-8090}"
LOG_DIR="/tmp/opencode"
LOG="$LOG_DIR/keydeck_$PORT.log"

mkdir -p "$LOG_DIR"

if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
    echo "KeyDeck server already listening on port $PORT"
else
    cd "$APP_DIR"
    setsid -f python3 server.py --port "$PORT" --no-qr > "$LOG" 2>&1 < /dev/null
    sleep 1
    echo "KeyDeck server started (log: $LOG)"
fi

URL="http://127.0.0.1:$PORT/pair"
if command -v xdg-open >/dev/null 2>&1; then
    xdg-open "$URL" >/dev/null 2>&1 &
elif command -v brave-browser >/dev/null 2>&1; then
    brave-browser "$URL" >/dev/null 2>&1 &
else
    echo "Open this URL in a browser: $URL"
fi
echo "Pairing page: $URL"
