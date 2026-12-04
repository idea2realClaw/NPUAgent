#!/usr/bin/env bash
# Build (and optionally launch) the macOS NPUAgent app.
#
# Usage:
#   ./build.sh          # build Release app
#   ./build.sh run      # build, then open the app
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MACOS="$ROOT/macos"
CONFIG="${CONFIG:-Release}"
APP="$MACOS/build/DerivedData/Build/Products/$CONFIG/NPUAgent.app"

XCODEGEN="${XCODEGEN:-$(command -v xcodegen || true)}"
if [[ -z "$XCODEGEN" && -x /tmp/npuagent-tools/xcodegen-pkg/xcodegen/bin/xcodegen ]]; then
    XCODEGEN=/tmp/npuagent-tools/xcodegen-pkg/xcodegen/bin/xcodegen
fi
if [[ -z "$XCODEGEN" ]]; then
    echo "xcodegen not found. Set XCODEGEN=/path/to/xcodegen" >&2
    exit 1
fi

if [[ ! -f "$MACOS/NPUAgentMac.xcodeproj/project.pbxproj" || "${FORCE_PROJECT:-0}" == "1" ]]; then
    echo "==> generating Xcode project"
    (cd "$MACOS" && "$XCODEGEN" generate --spec project.yml)
fi

if [[ ! -d "$MACOS/build/llama-libs/macos/lib" || "${FORCE_NATIVE:-0}" == "1" ]]; then
    "$MACOS/Scripts/build_llama_macos.sh"
fi

echo "==> building NPUAgent for macOS ($CONFIG)"
xcodebuild \
    -project "$MACOS/NPUAgentMac.xcodeproj" \
    -scheme NPUAgentMac \
    -configuration "$CONFIG" \
    -derivedDataPath "$MACOS/build/DerivedData" \
    CODE_SIGN_IDENTITY="${CODE_SIGN_IDENTITY:--}" \
    CODE_SIGNING_ALLOWED=YES \
    CODE_SIGNING_REQUIRED=NO \
    build

if [[ ! -d "$APP" ]]; then
    echo "App bundle not found: $APP" >&2
    exit 1
fi
echo "==> app: $APP"

if [[ "${1:-}" == "run" ]]; then
    echo "==> launching"
    open "$APP"
fi
