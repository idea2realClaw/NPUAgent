#!/usr/bin/env bash
# Build the iPhone app.
#   ./build.sh simulator   (default, runs on Xcode Simulator, no signing needed)
#   ./build.sh device      (requires a signing team: pass DEVELOPMENT_TEAM=XXXX)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
IOS="$ROOT/ios"
MODE="${1:-simulator}"
CONFIG="${CONFIG:-Release}"
# Use the team Xcode has selected unless the caller overrides it.
DEVELOPMENT_TEAM="${DEVELOPMENT_TEAM:-$(defaults read com.apple.dt.Xcode IDEProvisioningTeamManagerLastSelectedTeamID 2>/dev/null || true)}"
CODE_SIGN_STYLE="${CODE_SIGN_STYLE:-Automatic}"

XCODEGEN="${XCODEGEN:-$(command -v xcodegen || true)}"
if [[ -z "$XCODEGEN" && -x /tmp/npuagent-tools/xcodegen-pkg/xcodegen/bin/xcodegen ]]; then
    XCODEGEN=/tmp/npuagent-tools/xcodegen-pkg/xcodegen/bin/xcodegen
fi
if [[ -z "$XCODEGEN" ]]; then
    echo "xcodegen not found. Download XcodeGen release or set XCODEGEN=/path/to/xcodegen" >&2
    exit 1
fi

if [[ ! -f "$IOS/NPUAgent.xcodeproj/project.pbxproj" ]]; then
    echo "==> generating Xcode project"
    (cd "$IOS" && "$XCODEGEN" generate --spec project.yml)
fi

case "$MODE" in
    simulator)
        SDK=iphonesimulator
        NATIVE_LIBS="$IOS/build/llama-libs/iphonesimulator/lib"
        if [[ ! -d "$NATIVE_LIBS" || "${FORCE_NATIVE:-0}" == "1" ]]; then
            "$IOS/Scripts/build_llama_ios.sh" simulator
        fi
        ;;
    device)
        SDK=iphoneos
        NATIVE_LIBS="$IOS/build/llama-libs/iphoneos/lib"
        if [[ ! -d "$NATIVE_LIBS" || "${FORCE_NATIVE:-0}" == "1" ]]; then
            "$IOS/Scripts/build_llama_ios.sh" device
        fi
        ;;
    *) echo "unknown mode: $MODE" >&2; exit 2 ;;
esac

if [[ "$MODE" == "device" ]]; then
    SIGN_ALLOWED=YES
    SIGN_REQUIRED=YES
else
    SIGN_ALLOWED=NO
    SIGN_REQUIRED=NO
fi

echo "==> building NPUAgent for $SDK ($CONFIG)"
XCODEBUILD_ARGS=()
if [[ "$MODE" == "device" ]]; then
    XCODEBUILD_ARGS+=(CODE_SIGN_STYLE="$CODE_SIGN_STYLE")
    if [[ "$CODE_SIGN_STYLE" == "Automatic" ]]; then
        XCODEBUILD_ARGS+=(-allowProvisioningUpdates)
    fi
fi
if [[ -n "${PROVISIONING_PROFILE_SPECIFIER:-}" ]]; then
    XCODEBUILD_ARGS+=(PROVISIONING_PROFILE_SPECIFIER="$PROVISIONING_PROFILE_SPECIFIER")
fi
if [[ -n "${CODE_SIGN_IDENTITY:-}" ]]; then
    XCODEBUILD_ARGS+=(CODE_SIGN_IDENTITY="$CODE_SIGN_IDENTITY")
fi
xcodebuild \
    -project "$IOS/NPUAgent.xcodeproj" \
    -scheme NPUAgent \
    -configuration "$CONFIG" \
    -sdk "$SDK" \
    -derivedDataPath "$IOS/build/DerivedData" \
    CODE_SIGNING_ALLOWED="$SIGN_ALLOWED" \
    CODE_SIGNING_REQUIRED="$SIGN_REQUIRED" \
    ${DEVELOPMENT_TEAM:+DEVELOPMENT_TEAM="$DEVELOPMENT_TEAM"} \
    "${XCODEBUILD_ARGS[@]}" \
    build

echo "==> products:"
find "$IOS/build/DerivedData/Build/Products" -maxdepth 2 -name 'NPUAgent.app' -type d
