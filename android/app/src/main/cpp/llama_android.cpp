#include <jni.h>
#include <android/log.h>
#include <stdlib.h>

#include <arpa/inet.h>
#include <atomic>
#include <chrono>
#include <cerrno>
#include <cstring>
#include <mutex>
#include <netinet/in.h>
#include <string>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>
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
std::string g_last_error;
std::string g_power_mode = "burst"; // HTP power mode applied at the last successful start

// ggml-hexagon reads GGML_HEXAGON_POWER_MODE when the HTP session opens (session start).
// Only allow the modes defined in ggml-hexagon.cpp's htp_power_mode_names; anything else
// falls back to burst (which is also ggml-hexagon's own default).
const char * sanitize_power_mode(const std::string & m) {
    static const char * allowed[] = {
        "low_power_saver", "power_saver", "high_power_saver", "low_balanced",
        "balanced", "high_performance", "sustained_high_performance", "burst"
    };
    for (const char * a : allowed) if (m == a) return a;
    return "burst";
}

std::string from_jstring(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

// Loopback bind probe using SO_REUSEADDR, matching llama-server's own listener setup.
// A strict (no-reuse) probe sees the port as busy while TIME_WAIT sockets from rapid health polling
// wind down (~60s on Android), producing a bogus "端口仍被占用" on stop/reload. SO_REUSEADDR ignores
// TIME_WAIT but still fails while a real LISTEN socket owns the port, so a stale engine is caught;
// the authoritative stale-process check happens in Kotlin's killEngine() before this is called.
bool port_is_free(int port) {
    int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    int on = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof(on));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    const int ok = ::bind(fd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) == 0;
    ::close(fd);
    return ok;
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_startServer(
        JNIEnv * env, jobject, jstring model_path, jstring mmproj_path, jint context_size, jstring model_id,
        jint port, jstring native_lib_dir, jstring power_mode) {
    const std::string model = from_jstring(env, model_path);
    const std::string mmproj = from_jstring(env, mmproj_path);
    const std::string alias = from_jstring(env, model_id);
    const std::string lib_dir = from_jstring(env, native_lib_dir);
    if (model.empty() || context_size < 2048 || context_size > 32768 || port <= 0 || lib_dir.empty()) return JNI_FALSE;

    std::lock_guard<std::mutex> guard(server_mutex);
    // A previous server thread may still be exiting after a failed load. Force it down before any
    // new bind so an old listener cannot hold the port and turn into a bind error.
    if (server_running.load()) {
        llama_server_terminate();
        for (int i = 0; i < 50 && server_running.load(); ++i)
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    if (server_thread.joinable()) server_thread.join();

    // Fail fast on a busy port rather than letting llama-server die deep inside native init with an
    // opaque "couldn't bind" log. Java reads the detailed error through lastStartError().
    if (!port_is_free(static_cast<int>(port))) {
        g_last_error = "端口 " + std::to_string(port) + " 仍被占用（bind error）：旧推理进程尚未释放监听 socket";
        __android_log_print(ANDROID_LOG_ERROR, "lmtest", "%s", g_last_error.c_str());
        return JNI_FALSE;
    }
    g_last_error.clear();

    // FastRPC loads libggml-htp-v*.so from this search path (the APK native lib directory).
    if (!lib_dir.empty()) {
        const std::string adsp = lib_dir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
    }
    setenv("GGML_HEXAGON_DEVICES", "HTP0", 1);
    // Python/email tools enabled -> lower HTP corner to cut heat; otherwise keep full burst.
    // Must be set before llama-server opens the HTP session (ggml-hexagon reads it at init).
    const char * mode = sanitize_power_mode(from_jstring(env, power_mode));
    setenv("GGML_HEXAGON_POWER_MODE", mode, 1);
    g_power_mode = mode;
    __android_log_print(ANDROID_LOG_INFO, "lmtest", "HTP power mode: %s", mode);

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

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_currentPowerMode(JNIEnv * env, jobject) {
    return env->NewStringUTF(g_power_mode.c_str());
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_NativeBridge_lastStartError(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> guard(server_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}
