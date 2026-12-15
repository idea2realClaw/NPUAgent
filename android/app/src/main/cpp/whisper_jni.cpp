// whisper.cpp JNI bridge for on-device ASR. Built separately (third_party/whisper.cpp,
// ggml Vulkan backend) and shipped as libwhisper_asr.so. Reads a 16 kHz mono PCM16 WAV,
// runs whisper_full on the Adreno GPU (Vulkan) with CPU fallback, returns JSON with the text.
#include <jni.h>
#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <chrono>
#include "whisper.h"

#define LOG_TAG "NPUAgent-Whisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::string from_jstring(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    if (!c) return {};
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

static std::string json_escape(const std::string &s) {
    std::string out;
    out.reserve(s.size() + 16);
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) { char b[8]; snprintf(b, sizeof(b), "\\u%04x", c); out += b; }
                else out += static_cast<char>(c);
        }
    }
    return out;
}

// Decode standard UTF-8 into UTF-16 code units and build a Java String via NewString.
// NewStringUTF() requires *Modified* UTF-8 and aborts the process on ordinary UTF-8
// multi-byte Chinese/emoji (JNI check: "illegal continuation byte"), so never use it for
// whisper transcript text. JSON escaping keeps the buffer ASCII except for raw UTF-8
// Chinese in text values, which this converter handles correctly.
static jstring utf8_to_jstring(JNIEnv *env, const std::string &s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0, n = s.size();
    while (i < n) {
        unsigned char c = (unsigned char)s[i];
        if (c < 0x80) { out.push_back((jchar)c); ++i; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < n) {
            out.push_back((jchar)(((c & 0x1F) << 6) | ((unsigned char)s[i+1] & 0x3F))); i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < n) {
            out.push_back((jchar)(((c & 0x0F) << 12) | (((unsigned char)s[i+1] & 0x3F) << 6) | ((unsigned char)s[i+2] & 0x3F))); i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < n) {
            // Supplementary plane -> surrogate pair.
            uint32_t cp = (((uint32_t)(c & 0x07)) << 18) | (((uint32_t)((unsigned char)s[i+1] & 0x3F)) << 12) |
                          (((uint32_t)((unsigned char)s[i+2] & 0x3F)) << 6) | ((unsigned char)s[i+3] & 0x3F);
            cp -= 0x10000;
            out.push_back((jchar)(0xD800 + (cp >> 10)));
            out.push_back((jchar)(0xDC00 + (cp & 0x3FF)));
            i += 4;
        } else { out.push_back((jchar)c); ++i; } // invalid byte: keep as-is
    }
    return env->NewString(out.data(), (jsize)out.size());
}

// Minimal 44-byte WAV header reader; validates PCM16 mono and returns sample rate.
static bool read_wav(const std::string &path, std::vector<float> &pcmf32, int &sample_rate) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) { LOGE("fopen failed: %s", path.c_str()); return false; }
    char hdr[44];
    if (fread(hdr, 1, 44, f) != 44 || memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) {
        fclose(f); LOGE("bad WAV header"); return false;
    }
    int audio_format = hdr[20] | (hdr[21] << 8);
    int channels = hdr[22] | (hdr[23] << 8);
    sample_rate = hdr[24] | (hdr[25] << 8) | (hdr[26] << 16) | (hdr[27] << 24);
    int bits = hdr[34] | (hdr[35] << 8);
    if (audio_format != 1 || channels != 1 || bits != 16) {
        fclose(f); LOGE("unsupported WAV fmt=%d ch=%d bits=%d", audio_format, channels, bits); return false;
    }
    // Find data chunk (skip any chunks before it).
    fseek(f, 12, SEEK_SET);
    long data_pos = -1; long data_len = -1;
    char cid[4]; uint32_t csz;
    while (fread(cid, 1, 4, f) == 4 && fread(&csz, 4, 1, f) == 1) {
        if (memcmp(cid, "data", 4) == 0) { data_pos = ftell(f); data_len = (long)csz; break; }
        fseek(f, (long)csz + (csz & 1), SEEK_CUR);
    }
    if (data_pos < 0 || data_len <= 0) { fclose(f); LOGE("no data chunk"); return false; }
    fseek(f, data_pos, SEEK_SET);
    std::vector<int16_t> buf(data_len / 2);
    size_t got = fread(buf.data(), 2, buf.size(), f);
    fclose(f);
    buf.resize(got);
    pcmf32.clear();
    pcmf32.reserve(buf.size());
    for (int16_t s : buf) pcmf32.push_back((float)s / 32768.0f);
    LOGI("WAV decoded: rate=%d samples=%zu", sample_rate, pcmf32.size());
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_WhisperAsr_transcribe(
        JNIEnv *env, jobject, jstring wav_path, jstring model_path, jint n_threads,
        jboolean use_gpu) {
    auto t0 = std::chrono::steady_clock::now();
    const std::string wav = from_jstring(env, wav_path);
    const std::string model = from_jstring(env, model_path);
    const bool gpu = use_gpu == JNI_TRUE;
    const char *backend = gpu ? "vulkan" : "cpu";
    auto fail = [&](const std::string &msg) -> jstring {
        std::string j = "{\"ok\":false,\"backend\":\"" + std::string(backend) +
                        "\",\"text\":\"\",\"error\":\"" + json_escape(msg) + "\"}";
        return utf8_to_jstring(env, j);
    };
    if (wav.empty() || model.empty()) return fail("wav/model path empty");

    std::vector<float> pcmf32;
    int rate = 0;
    if (!read_wav(wav, pcmf32, rate)) return fail("WAV 解析失败");
    if (pcmf32.size() < 1600) return fail("录音太短");
    // whisper expects 16 kHz; our recorder captures 16 kHz so no resampling needed.

    whisper_context_params cparams = whisper_context_default_params();
    // IMPORTANT: default to CPU. The bundled ggml Vulkan backend produces garbage/looping
    // text on Adreno GPUs reporting subgroupSize=128 (warptile WM>BM bug,
    // llama.cpp#25734) for medium/large tiles — exactly our ggml-medium-q5_0 case.
    // CPU is correct on the same model. GPU stays available as an explicit opt-in for
    // future upstream fixes. See docs/WHISPER_ASR.md.
    cparams.use_gpu = gpu;
    cparams.gpu_device = 0;
    LOGI("loading model: %s (use_gpu=%d backend=%s)", model.c_str(), gpu ? 1 : 0, backend);
    whisper_context *ctx = whisper_init_from_file_with_params(model.c_str(), cparams);
    if (!ctx) return fail("whisper 模型加载失败");

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.n_threads = n_threads > 0 ? n_threads : 4;
    p.language = "zh";
    p.translate = false;
    p.no_context = true;
    p.single_segment = false;

    int rc = whisper_full(ctx, p, pcmf32.data(), (int)pcmf32.size());
    if (rc != 0) {
        whisper_free(ctx);
        return fail("whisper_full 失败 (rc=" + std::to_string(rc) + ")");
    }
    std::string text;
    const int nseg = whisper_full_n_segments(ctx);
    for (int i = 0; i < nseg; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg) text += seg;
    }
    whisper_free(ctx);

    auto t1 = std::chrono::steady_clock::now();
    long long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("ASR done: backend=%s segments=%d chars=%zu elapsed=%lldms", backend, nseg, text.size(), ms);
    std::string j = "{\"ok\":true,\"backend\":\"" + std::string(backend) + "\",\"text\":\"" +
                    json_escape(text) + "\",\"elapsed_ms\":" + std::to_string(ms) +
                    ",\"segments\":" + std::to_string(nseg) + "}";
    return utf8_to_jstring(env, j);
}
