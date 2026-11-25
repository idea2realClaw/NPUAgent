#include <jni.h>

#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <chrono>

// Implemented by llama.cpp's reusable server target. This runs the same OpenAI-compatible
// server used by the desktop UI, but inside the Android app process and bound to loopback.
int llama_server(int argc, char ** argv);
void llama_server_terminate();

namespace {
std::mutex server_mutex;
std::thread server_thread;
std::atomic<bool> server_running{false};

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
Java_com_qualcomm_localllmtest_NativeBridge_startServer(
        JNIEnv * env, jobject, jstring model_path, jstring mmproj_path, jint context_size, jstring model_id) {
    const std::string model = from_jstring(env, model_path);
    const std::string mmproj = from_jstring(env, mmproj_path);
    const std::string alias = from_jstring(env, model_id);
    if (model.empty() || context_size < 2048 || context_size > 32768) return JNI_FALSE;

    std::lock_guard<std::mutex> guard(server_mutex);
    if (server_running.load()) return JNI_FALSE;
    if (server_thread.joinable()) server_thread.join();

    std::vector<std::string> args = {
        "llama-server",
        "--model", model,
        "--alias", alias.empty() ? "local/qwen3.5-4b" : alias,
        "--host", "127.0.0.1",
        "--port", "18181",
        "--ctx-size", std::to_string(context_size),
        "--parallel", "1",
        "--threads", "4",
        "--no-webui",
        "--cors-origins", "http://127.0.0.1:18690"
    };
    if (!mmproj.empty()) {
        args.push_back("--mmproj");
        args.push_back(mmproj);
    }

    server_running.store(true);
    server_thread = std::thread([args = std::move(args)]() mutable {
        std::vector<char *> argv;
        argv.reserve(args.size() + 1);
        for (auto & arg : args) argv.push_back(arg.data());
        argv.push_back(nullptr);
        llama_server(static_cast<int>(args.size()), argv.data());
        server_running.store(false);
    });
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_qualcomm_localllmtest_NativeBridge_stopServer(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> guard(server_mutex);
    if (!server_thread.joinable()) return;
    while (server_running.load()) {
        // The server installs its graceful-shutdown callback during startup. Retrying
        // also lets Stop/Activity-destroy cancel a model that is still loading.
        llama_server_terminate();
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    server_thread.join();
    server_running.store(false);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_qualcomm_localllmtest_NativeBridge_isRunning(JNIEnv *, jobject) {
    return server_running.load() ? JNI_TRUE : JNI_FALSE;
}
