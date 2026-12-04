#!/usr/bin/env bash
# Build llama.cpp static libraries for Apple Silicon macOS, including the
# reusable llama-server implementation and the Metal GPU backend.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LLAMA="$ROOT/third_party/llama.cpp"
BUILD="$ROOT/macos/build/llama/macos"
OUT="$ROOT/macos/build/llama-libs/macos/lib"

CMAKE="${CMAKE:-$(command -v cmake || true)}"
if [[ -z "$CMAKE" && -x /tmp/npuagent-tools/cmake/data/bin/cmake ]]; then
    CMAKE=/tmp/npuagent-tools/cmake/data/bin/cmake
fi
if [[ -z "$CMAKE" ]]; then
    echo "cmake not found. Install with: python3 -m pip install cmake" >&2
    exit 1
fi

if [[ ! -f "$LLAMA/CMakeLists.txt" ]]; then
    echo "llama.cpp submodule missing. Run: git submodule update --init --recursive" >&2
    exit 1
fi

JOBS="${JOBS:-$(sysctl -n hw.logicalcpu 2>/dev/null || echo 4)}"

# Embedded builds must not let llama-server install process-wide SIGTERM
# handlers that call exit() from signal context: that races with Metal device
# teardown and aborts in ggml_metal_rsets_free. Patch the vendored source only
# for this build and restore it afterwards.
SERVER_CPP="$LLAMA/tools/server/server.cpp"
SERVER_CPP_BACKUP="$(mktemp)"
cp "$SERVER_CPP" "$SERVER_CPP_BACKUP"
restore_server_cpp() { cp "$SERVER_CPP_BACKUP" "$SERVER_CPP"; rm -f "$SERVER_CPP_BACKUP"; }
SERVER_CTX="$LLAMA/tools/server/server-context.cpp"
SERVER_CTX_BACKUP="$(mktemp)"
cp "$SERVER_CTX" "$SERVER_CTX_BACKUP"
restore_server_ctx() { cp "$SERVER_CTX_BACKUP" "$SERVER_CTX"; rm -f "$SERVER_CTX_BACKUP"; }
trap 'restore_server_cpp; restore_server_ctx' EXIT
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

# Same half-built batch fix as iOS: under memory pressure an exception in the
# slot pipeline would otherwise trip an assert and abort the host app.
python3 - "$SERVER_CTX" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
for label in ["pre_decode()", "process_tts_slots()", "process_realtime_slots()"]:
    old = 'abort_all_slots("%s failed: " + std::string(e.what()));' % label
    new = old + '\n            batch.clear(); // NPUAGENT: drop half-built batch to avoid assert abort'
    text = text.replace(old, new)
open(path, "w", encoding="utf-8").write(text)
PY

echo "==> configuring llama.cpp for macOS arm64 (Metal)"
"$CMAKE" -S "$LLAMA" -B "$BUILD" -G Xcode \
    -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET=12.0 \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_SKIP_INSTALL_RULES=ON \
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

echo "==> building llama-server-impl"
"$CMAKE" --build "$BUILD" --config Release --target llama-server-impl --parallel "$JOBS"

mkdir -p "$OUT"
find "$BUILD" -type f -name '*.a' -path '*/Release*/*' -exec cp -f {} "$OUT/" \;
echo "==> libraries for macOS:"
ls -1 "$OUT"
