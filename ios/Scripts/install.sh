#!/usr/bin/env bash
# Build, sign, install and launch NPUAgent on a connected iPhone.
#
# Prerequisites:
#   1. Xcode -> Settings -> Accounts -> signed in with the Apple ID used for signing
#   2. iPhone unlocked, USB connected, "Trust This Computer" accepted
#   3. Settings -> Privacy & Security -> Developer Mode enabled
#
# Usage:
#   ./install.sh                    # auto-detect the first connected physical iPhone
#   DEVICE=<ecid-or-udid> ./install.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
IOS="$ROOT/ios"
BUNDLE_ID="com.idea2realSoft.NPUAgent"
CONFIG="${CONFIG:-Release}"

DEVICE="${DEVICE:-}"
if [[ -z "$DEVICE" ]]; then
    DEVICES_JSON="$(mktemp)"
    xcrun devicectl list devices --json-output "$DEVICES_JSON" >/dev/null
    DEVICE="$(python3 - "$DEVICES_JSON" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
for d in data.get("result", {}).get("devices", []):
    p = d.get("properties", {})
    hw = p.get("hardware", {})
    if hw.get("deviceType") != "iPhone" or p.get("reality") == "simulated":
        continue
    if p.get("state", {}).get("bootState") != "booted":
        continue
    print(d.get("identifier") or hw.get("ecid") or "")
    break
PY
)"
    rm -f "$DEVICES_JSON"
fi

if [[ -z "$DEVICE" ]]; then
    echo "No connected, booted physical iPhone found. Unlock it and accept 'Trust This Computer'." >&2
    exit 1
fi

echo "==> target device: $DEVICE"
"$IOS/Scripts/build.sh" device

APP="$IOS/build/DerivedData/Build/Products/$CONFIG-iphoneos/NPUAgent.app"
if [[ ! -d "$APP" ]]; then
    echo "App bundle not found: $APP" >&2
    exit 1
fi

echo "==> installing $APP"
xcrun devicectl device install app --device "$DEVICE" "$APP"

echo "==> launching $BUNDLE_ID"
xcrun devicectl device process launch --device "$DEVICE" "$BUNDLE_ID" || \
    echo "Installed, but automatic launch was refused. Open NPUAgent on the iPhone manually." >&2

echo "==> done"
