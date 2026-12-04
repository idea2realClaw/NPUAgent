#!/usr/bin/env bash
# Build the llama.cpp static libraries (including the reusable llama-server
# implementation) for iOS. Metal is compiled in with the embedded shader
# library, so no metallib needs to be loaded from the app bundle at runtime.
#
# Usage: ./build_llama_ios.sh [simulator|device|all]
# Requires: cmake >= 3.28 (e.g. python3 -m pip install --user cmake), Xcode.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LLAMA="$ROOT/third_party/llama.cpp"
BUILD="$ROOT/ios/build/llama"
OUT="$ROOT/ios/build/llama-libs"
MODE="${1:-all}"

CMAKE="${CMAKE:-$(command -v cmake || true)}"
if [[ -z "$CMAKE" && -x /tmp/npuagent-tools/cmake/data/bin/cmake ]]; then
    CMAKE=/tmp/npuagent-tools/cmake/data/bin/cmake
fi
if [[ -z "$CMAKE" ]]; then
    echo "cmake not found. Install with: python3 -m pip install --user cmake" >&2
    exit 1
fi

if [[ ! -f "$LLAMA/CMakeLists.txt" ]]; then
    echo "llama.cpp submodule missing. Run: git submodule update --init --recursive" >&2
    exit 1
fi

JOBS="${JOBS:-$(sysctl -n hw.logicalcpu 2>/dev/null || echo 4)}"

# llama.cpp's server/CMakeLists.txt installs the example executable with
# `install(TARGETS llama-server RUNTIME)`, which CMake rejects for iOS bundles.
# Patch it only for the duration of configure/build, then restore the submodule.
SERVER_CMAKE="$LLAMA/tools/server/CMakeLists.txt"
SERVER_BACKUP="$(mktemp)"
cp "$SERVER_CMAKE" "$SERVER_BACKUP"
restore_server_cmake() { cp "$SERVER_BACKUP" "$SERVER_CMAKE"; rm -f "$SERVER_BACKUP"; }
python3 - "$SERVER_CMAKE" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
old = "install(TARGETS ${TARGET} RUNTIME)"
new = "if(NOT IOS)\n    install(TARGETS ${TARGET} RUNTIME)\nendif()"
if old in text and new not in text:
    open(path, "w", encoding="utf-8").write(text.replace(old, new))
PY

# Same embedded-server signal fix as the macOS build. Restore both vendored
# files on exit so the submodule stays clean.
SERVER_CPP="$LLAMA/tools/server/server.cpp"
SERVER_CPP_BACKUP="$(mktemp)"
cp "$SERVER_CPP" "$SERVER_CPP_BACKUP"
restore_server_cpp() { cp "$SERVER_CPP_BACKUP" "$SERVER_CPP"; rm -f "$SERVER_CPP_BACKUP"; }
SERVER_CTX="$LLAMA/tools/server/server-context.cpp"
SERVER_CTX_BACKUP="$(mktemp)"
cp "$SERVER_CTX" "$SERVER_CTX_BACKUP"
restore_server_ctx() { cp "$SERVER_CTX_BACKUP" "$SERVER_CTX"; rm -f "$SERVER_CTX_BACKUP"; }
trap 'restore_server_cmake; restore_server_cpp; restore_server_ctx' EXIT
python3 - "$SERVER_CPP" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
inc_old = "#include <signal.h>\n"
inc_new = "#include <signal.h>\n#include <cstdlib>\n"
if inc_old in text and inc_new not in text:
    text = text.replace(inc_old, inc_new, 1)
call_old = "    const int result = server_run(params, argc, argv, role, server_run_opts{});"
call_new = """    server_run_opts opts;
    if (std::getenv("NPUAGENT_EMBEDDED") != nullptr) {
        // Embedded in a GUI app: the host owns process lifecycle.
        opts.install_signal_handlers = false;
    }
    const int result = server_run(params, argc, argv, role, opts);"""
if call_old in text and call_new not in text:
    text = text.replace(call_old, call_new, 1)
open(path, "w", encoding="utf-8").write(text)
PY

# Upstream server-context.cpp: when decode()/pre_decode()/process_*_slots()
# throws (e.g. std::bad_alloc under memory pressure), abort_all_slots() releases
# the slots but leaves a half-built `batch`. The following
#   GGML_ASSERT(batch.slot_batched || batch.size() == 0)
# then aborts the whole process, taking the GUI app down with it. Clear the
# half-built batch after each abort so the loop can recover and serve the next
# request. Restore on exit to keep the vendored submodule pristine.
python3 - "$SERVER_CTX" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
for label in ["decode()", "pre_decode()", "post_decode()", "process_tts_slots()", "process_realtime_slots()"]:
    old = 'abort_all_slots("%s failed: " + std::string(e.what()));' % label
    new = old + '\n                batch.clear(); // NPUAGENT: drop half-built batch to avoid assert abort'
    if old in text and new not in text:
        text = text.replace(old, new)
open(path, "w", encoding="utf-8").write(text)
PY

build_one() {
    local sdk="$1" sysroot="$2" deployment="$3"
    echo "==> building llama.cpp for $sdk ($sysroot)"
    "$CMAKE" -S "$LLAMA" -B "$BUILD/$sdk" -G Xcode \
        -DCMAKE_SYSTEM_NAME=iOS \
        -DCMAKE_OSX_SYSROOT="$sysroot" \
        -DCMAKE_OSX_ARCHITECTURES=arm64 \
        -DCMAKE_OSX_DEPLOYMENT_TARGET="$deployment" \
        -DCMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_REQUIRED=NO \
        -DCMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_ALLOWED=NO \
        -DCMAKE_XCODE_ATTRIBUTE_CODE_SIGN_IDENTITY="" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SKIP_INSTALL_RULES=ON \
        -DCMAKE_INSTALL_BUNDLEDIR=/Applications \
        -DCMAKE_INSTALL_BINDIR=/bin \
        -DBUILD_SHARED_LIBS=OFF \
        -DLLAMA_BUILD_SERVER=ON \
        -DLLAMA_BUILD_COMMON=ON \
        -DLLAMA_BUILD_TOOLS=ON \
        -DLLAMA_BUILD_APP=OFF \
        -DLLAMA_BUILD_EXAMPLES=OFF \
        -DLLAMA_BUILD_TESTS=OFF \
        -DLLAMA_OPENSSL=OFF \
        -DLLAMA_SUBPROCESS=OFF \
        -DLLAMA_BUILD_MTMD=ON \
        -DGGML_METAL=ON \
        -DGGML_METAL_EMBED_LIBRARY=ON \
        -DGGML_NATIVE=OFF \
        -DGGML_OPENMP=OFF \
        -DGGML_BLAS_DEFAULT=OFF \
        -DGGML_LLAMAFILE=OFF

    "$CMAKE" --build "$BUILD/$sdk" --config Release --target llama-server-impl --parallel "$JOBS"

    mkdir -p "$OUT/$sdk/lib"
    find "$BUILD/$sdk" -type f -name '*.a' -path '*/Release-*/*' -exec cp -f {} "$OUT/$sdk/lib/" \;
    echo "==> libraries for $sdk:"
    ls -1 "$OUT/$sdk/lib"
}

case "$MODE" in
    simulator) build_one iphonesimulator iphonesimulator 16.4 ;;
    device)    build_one iphoneos iphoneos 16.4 ;;
    all)       build_one iphonesimulator iphonesimulator 16.4; build_one iphoneos iphoneos 16.4 ;;
    *) echo "unknown mode: $MODE" >&2; exit 2 ;;
esac

echo "llama.cpp iOS libraries ready under $OUT"
