#!/usr/bin/env bash
# Install the built KeyDeck APK on the connected phone, grant camera
# permission, and launch the app. Does not build; use keydeck/android/build.sh
# to rebuild the APK during development.
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-/data/SDKs/android/platform-tools/adb}"
if [ ! -x "$ADB" ] && command -v adb >/dev/null 2>&1; then
    ADB="$(command -v adb)"
fi
APK="$APP_DIR/android/KeyDeck.apk"

pause_if_desktop() {
    if [ "${KEYDECK_PAUSE:-0}" = "1" ] && [ -t 0 ]; then
        echo
        read -r -p "Press Enter to close..." _ || true
    fi
}
trap pause_if_desktop EXIT

if [ ! -x "$ADB" ]; then
    echo "adb not found at: $ADB" >&2
    exit 1
fi

if [ ! -f "$APK" ]; then
    echo "APK not found: $APK" >&2
    echo "Build it once with: cd $APP_DIR/android && ./build.sh" >&2
    exit 1
fi

state="$("$ADB" get-state 2>/dev/null || true)"
if [ "$state" != "device" ]; then
    echo "No phone found via USB (adb state: ${state:-none})." >&2
    echo "1. Connect the phone with a data cable." >&2
    echo "2. Enable Developer options -> USB debugging on the phone." >&2
    echo "3. Accept the 'Allow USB debugging' prompt on the phone." >&2
    exit 1
fi

"$ADB" install -r "$APK"
"$ADB" shell pm grant id.keydeck.app android.permission.CAMERA || true
"$ADB" shell am start -n id.keydeck.app/.MainActivity
echo "KeyDeck installed and started on the phone."
