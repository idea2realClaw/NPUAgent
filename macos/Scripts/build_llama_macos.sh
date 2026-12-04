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
