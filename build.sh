#!/usr/bin/env sh
# CamRec build helper for Linux/macOS. GitHub Actions runs the same wrapper
# command directly, so a local run of this script mirrors CI.
set -eu
cd "$(dirname "$0")"

if [ "${1:-}" = "clean" ]; then
    exec ./gradlew cleanAll --console=plain
fi

./gradlew assembleDebug --console=plain

echo
echo "===== APK output ====="
if [ -n "${CAMREC_OUTPUT_ROOT:-}" ]; then
    apk="$CAMREC_OUTPUT_ROOT/CamRec/app/outputs/apk/debug/app-debug.apk"
else
    apk="app/build/outputs/apk/debug/app-debug.apk"
fi
if [ -f "$apk" ]; then
    echo "$apk"
else
    echo "APK not found: $apk" >&2
    exit 1
fi
