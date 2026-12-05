// iOS bridge around llama.cpp's reusable server target (tools/server).
// Runs the same OpenAI-compatible llama-server used on Android, but in-process
// on a worker thread (iOS does not permit forked background services) with the
// Metal GPU backend instead of Hexagon HTP.
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

// Implemented by llama-server-impl; C++ linkage, same as the Android bridge.
int llama_server(int argc, char ** argv);
void llama_server_terminate();

namespace {
std::mutex server_mutex;
std::thread server_thread;
std::atomic<bool> server_running{false};
std::atomic<int> server_exit_code{0};

// The vendored llama-server installs process-wide SIGINT/SIGTERM handlers that
// call exit(). In an embedded GUI app that unwinds C++ statics while Metal is
// still tearing down, which can abort in ggml_metal_rsets_free. The build
// scripts patch llama-server to honour NPUAGENT_EMBEDDED and skip those
// handlers. Residency sets also spawn a dispatch worker that must be joined
// during static destruction; disabling it removes that race entirely.
void configure_embedded_runtime() {
    if (std::getenv("NPUAGENT_EMBEDDED") == nullptr) {
        ::setenv("NPUAGENT_EMBEDDED", "1", 0);
    }
    // Keep Metal residency sets disabled: the vendored server spawns a dispatch
    // worker whose static destruction raced with Metal teardown and aborted on
    // app exit. Measured on device: re-enabling residency gave no prefill gain
    // (71.3 -> 71.8 tok/s) and hurt decode (9.4 -> 7.5 tok/s), so the safe
    // setting is also the faster one here.
    if (std::getenv("GGML_METAL_NO_RESIDENCY") == nullptr) {
        ::setenv("GGML_METAL_NO_RESIDENCY", "1", 0);
    }
}

// On iOS the model weights (Qwen3.5-4B Q4_0 ~2.6 GB) plus the mmproj and a
// 12K Metal KV cache leave too little headroom on 6 GB devices: long prompts
// hit std::bad_alloc and, in older builds, a fatal assert. Cap the context to
// what the device can actually hold. Users can still lower it in the UI.
int safe_context_size(int requested) {
#if defined(__APPLE__) && TARGET_OS_IPHONE
    // Keep a hard ceiling regardless of the memory snapshot at launch time:
    // free memory looks ample before the 2.6 GB model + mmproj are mapped, but
    // is gone by the time a long prompt needs its Metal compute buffers.
    // 8K keeps the KV cache small enough for a 6 GB device. Users who still
    // want more can edit the plist, but the default path stays stable.
    const int cap = 8192;
    return requested > cap ? cap : requested;
#else
    return requested;
#endif
}
} // namespace

extern "C" bool npuagent_llama_start(const char * model_path,
                                     const char * mmproj_path,
                                     int context_size,
                                     const char * model_id,
                                     int port) {
    if (model_path == nullptr || context_size < 2048 || context_size > 32768 || port <= 0) return false;

    // Remember the user's UI context choice BEFORE safe_context_size() caps it
    // to 8K. The image-token budget is derived from this value so that e.g. a
    // 16K/32K selection gets more visual detail even though the engine itself
    // runs a capped context on 6 GB devices.
    const int requested_context = context_size;

    configure_embedded_runtime();
    context_size = safe_context_size(context_size);

    std::lock_guard<std::mutex> guard(server_mutex);
    if (server_running.load()) return false;
    if (server_thread.joinable()) server_thread.join();

    std::vector<std::string> args = {
        "llama-server",
        "--model", model_path,
        "--alias", (model_id != nullptr && *model_id != '\0') ? model_id : "local/model",
        "--host", "127.0.0.1",
        "--port", std::to_string(port),
        "--ctx-size", std::to_string(context_size),
        "--parallel", "1",
        "--threads", "4",
        "--jinja",
        "--no-webui",

        // ---- GPU speed optimizations (iOS 2026-12-05) ----
        // Flash attention: O(n) prefill memory instead of O(n^2), and it is the
        // single biggest prefill win on Metal. Explicit "on" so we do not rely
        // on the AUTO default (some builds resolve AUTO to off for GQA models).
        "--flash-attn", "on",
        // q8_0 KV halves the Metal KV buffers (68 MB vs 128 MB at 8K). On the
        // hybrid Qwen3.5 model prefill speed is the same as F16 within noise,
        // but the smaller footprint leaves headroom for the 2.4 GB model +
        // 641 MB mmproj and reduces Jetsam risk on 6 GB devices.
        "--cache-type-k", "q8_0",
        "--cache-type-v", "q8_0",
        // Larger physical batch lets Metal process more prompt tokens per
        // kernel launch. With flash attention + q8 KV the buffers stay small.
        "--ubatch-size", "1024",

        // Pin every layer to the Metal GPU. --fit on measured free memory at
        // startup (before the 2.4 GB model + 641 MB mmproj were mapped) and
        // chose too few layers, leaving part of prefill on CPU. Measured on an
        // A14 iPhone: 34/34 layers on Metal with q8 KV + 8K ctx fits in the
        // ~4 GB GPU budget and lifted prefill from ~65.6 to ~71.3 tok/s.
        "--n-gpu-layers", "99",
        // Verbose boot log so the actual offloaded layer count is inspectable
        // in Documents/llama-engine.log after an app update or a slow run.
        "--verbose",
    };
    if (mmproj_path != nullptr && *mmproj_path != '\0') {
        args.emplace_back("--mmproj");
        args.emplace_back(mmproj_path);

        // Scale the per-image token budget with the context the user selected
        // in the UI. Vision tokens are fed through both the Metal vision
        // encoder and a prefill slot, so they are the single biggest cost of
        // photo inference on a 6 GB A14 device:
        //   < 16K context : 256 tokens  (4K/8K/12K - fastest, tightest memory)
        //   = 16K context : 512 tokens  (balanced)
        //   > 16K context : 1024 tokens (32K - full vision detail)
        // The model's own default is ~1024; Qwen3VL warns that fewer tokens
        // can reduce grounding accuracy, which is the accepted trade-off on
        // the smaller budgets. Use the requested (uncapped) context so a 16K
        // or 32K UI choice still selects its tier.
        int image_max_tokens = 256;
        if (requested_context > 16384) {
            image_max_tokens = 1024;
        } else if (requested_context == 16384) {
            image_max_tokens = 512;
        }
        args.emplace_back("--image-max-tokens");
        args.emplace_back(std::to_string(image_max_tokens));
    }

    server_exit_code.store(0);
    server_running.store(true);
    server_thread = std::thread([args = std::move(args)]() mutable {
        std::vector<char *> argv;
        argv.reserve(args.size() + 1);
        for (auto & arg : args) argv.push_back(arg.data());
        argv.push_back(nullptr);
        const int code = llama_server(static_cast<int>(args.size()), argv.data());
        server_exit_code.store(code);
        server_running.store(false);
    });
    return true;
}

extern "C" void npuagent_llama_stop(void) {
    std::lock_guard<std::mutex> guard(server_mutex);
    if (!server_thread.joinable()) return;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    while (server_running.load() && std::chrono::steady_clock::now() < deadline) {
        llama_server_terminate();
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    if (server_thread.joinable()) server_thread.join();
}

extern "C" bool npuagent_llama_running(void) {
    return server_running.load() ? true : false;
}

extern "C" int npuagent_llama_exit_code(void) {
    return server_exit_code.load();
}
