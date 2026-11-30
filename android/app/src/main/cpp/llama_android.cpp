#include <jni.h>
#include <android/log.h>
#include <stdlib.h>

#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

// Implemented by llama.cpp's reusable server target (tools/server). This runs the same OpenAI-compatible
// server as llama-server, inside the :llm process and bound to loopback.
int llama_server(int argc, char ** argv);
void llama_server_terminate();

namespace {
std::mutex server_mutex;
std::thread server_thread;
std::atomic<bool> server_running{false};
std::atomic<int> server_exit_code{0};

std::string from_jstring(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_startServer(
        JNIEnv * env, jobject, jstring model_path, jstring mmproj_path, jint context_size, jstring model_id,
        jint port, jstring native_lib_dir) {
    const std::string model = from_jstring(env, model_path);
    const std::string mmproj = from_jstring(env, mmproj_path);
    const std::string alias = from_jstring(env, model_id);
    const std::string lib_dir = from_jstring(env, native_lib_dir);
    if (model.empty() || context_size < 2048 || context_size > 32768 || port <= 0 || lib_dir.empty()) return JNI_FALSE;

    std::lock_guard<std::mutex> guard(server_mutex);
    if (server_running.load()) return JNI_FALSE;
    if (server_thread.joinable()) server_thread.join();

    // FastRPC loads libggml-htp-v*.so from this search path (the APK native lib directory).
    if (!lib_dir.empty()) {
        const std::string adsp = lib_dir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
    }
    setenv("GGML_HEXAGON_DEVICES", "HTP0", 1);

    std::vector<std::string> args = {
        "llama-server",
        "--model", model,
        "--alias", alias.empty() ? "local/model" : alias,
        "--host", "127.0.0.1",
        "--port", std::to_string(port),
        "--ctx-size", std::to_string(context_size),
        "--parallel", "1",
        "--threads", "4",
        "--jinja",
        "--no-webui",
    };
    // HTP is mandatory: fail model startup if the Hexagon backend/device is unavailable.
    args.insert(args.end(), {"--device", "HTP0", "--n-gpu-layers", "all"});
    if (!mmproj.empty()) {
        args.push_back("--mmproj");
        args.push_back(mmproj);
    }

    __android_log_print(ANDROID_LOG_INFO, "lmtest", "starting llama-server on HTP0 (ctx=%d, port=%d)",
                        (int) context_size, (int) port);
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
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_stopServer(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> guard(server_mutex);
    if (!server_thread.joinable()) return;
    while (server_running.load()) {
        // The server installs its graceful-shutdown callback during startup. Retrying
        // also lets Stop cancel a model that is still loading.
        llama_server_terminate();
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    server_thread.join();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_isRunning(JNIEnv *, jobject) {
    return server_running.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_exitCode(JNIEnv *, jobject) {
    return server_exit_code.load();
}
