cmake_minimum_required(VERSION 3.31.6)
project(local_llm_android LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Build against the pinned, up-to-date llama.cpp submodule.
set(LLAMA_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../../third_party/llama.cpp")
if(NOT EXISTS "${LLAMA_ROOT}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp source tree not found at ${LLAMA_ROOT}")
endif()

set(BUILD_SHARED_LIBS ON CACHE BOOL "Build shared libraries" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "Build llama common" FORCE)
set(LLAMA_BUILD_TOOLS ON CACHE BOOL "Build llama tools (mtmd + server)" FORCE)
set(LLAMA_BUILD_SERVER ON CACHE BOOL "Build llama server" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "Do not build the standalone app" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "No embedded web UI" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "Do not build tests" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "Do not build examples" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "No TLS inside the loopback inference server" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "Use portable ARM64 code" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.6-a+fp16+dotprod+i8mm" CACHE STRING "Baseline for Snapdragon 8 Elite class CPUs" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "Disable OpenMP on Android unless libomp is packaged" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "llamafile is not supported on Android" FORCE)
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "Enable ARM KleidiAI kernels" FORCE)
set(GGML_HEXAGON ON CACHE BOOL "Require the Hexagon HTP backend" FORCE)
# Link the Hexagon backend into the app so --device HTP0 is registered without dlopen.
set(GGML_BACKEND_DL OFF CACHE BOOL "Link backends statically" FORCE)

add_subdirectory("${LLAMA_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp")

add_library(local_llm_android SHARED llama_android.cpp)
target_link_libraries(local_llm_android PRIVATE llama-server-impl android log)
target_compile_options(local_llm_android PRIVATE -Wall -Wextra -Wno-unused-parameter)

# NOTE: OpenCL probe removed. On-device verification showed a normal app's classloader
# namespace cannot dlopen vendor libOpenCL.so; ASR uses whisper.cpp + Vulkan instead.
# libwhisper_asr.so and its libwgml*/libwhisper.so deps are prebuilt into jniLibs/arm64-v8a/
# (see docs/WHISPER_ASR.md); they are NOT built here to keep the llama.cpp ggml isolated.

# ---- Direct QNN C API streaming ASR (bypasses sherpa-onnx layout assumption) ----
# QNN C API is header-only function tables; backend/system .so are dlopen'd at runtime.
# QNN_INCLUDE_ROOT points at a QAIRT install's include/QNN directory.
if(DEFINED QNN_INCLUDE_ROOT AND EXISTS "${QNN_INCLUDE_ROOT}")
    add_library(qnn_stream_jni SHARED qnn_stream_jni.cpp)
    target_include_directories(qnn_stream_jni PRIVATE "${QNN_INCLUDE_ROOT}")
    target_link_libraries(qnn_stream_jni PRIVATE android log dl)
    target_compile_options(qnn_stream_jni PRIVATE -Wall -Wno-unused-parameter)
    message(STATUS "QNN streaming JNI enabled with headers: ${QNN_INCLUDE_ROOT}")
else()
    message(WARNING "QNN_INCLUDE_ROOT not set; qnn_stream_jni will NOT be built")
endif()
