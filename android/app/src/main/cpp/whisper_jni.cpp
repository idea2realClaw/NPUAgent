// whisper.cpp JNI bridge for on-device ASR. Built separately (third_party/whisper.cpp,
// ggml Vulkan backend) and shipped as libwhisper_asr.so. Reads a 16 kHz mono PCM16 WAV,
// runs whisper_full on the Adreno GPU (Vulkan) with CPU fallback, returns JSON with the text.
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <chrono>
#include <atomic>
#include <cstdlib>
#include <dlfcn.h>
#include "whisper.h"
#include "ggml.h"
#include "ggml-backend.h"
#include "t2s.h"

#define LOG_TAG "NPUAgent-Whisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Forward ggml's own logs (backend load failures, HTP device errors, ...) to logcat.
static void ggml_log_cb(enum ggml_log_level level, const char *text, void *) {
    if (!text) return;
    int pri = (level == GGML_LOG_LEVEL_ERROR) ? ANDROID_LOG_ERROR
            : (level == GGML_LOG_LEVEL_WARN) ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_print(pri, "NPUAgent-ggml", "%s", text);
}

// Overall ASR progress in 0..100 (-1 = idle / nothing running). The Kotlin/JS bridge polls this
// from the UI while a transcription is in flight. whisper_full reports progress per chunk
// (0..100 within one call); for long audio we fold that into one overall percentage across all
// VAD chunks: overall = (chunkIndex * 100 + chunkProgress) / totalChunks.
static std::atomic<int> g_asr_progress(-1);

// Inference backend mode: 0 = CPU (default), 1 = Vulkan (GPU), 2 = NPU/HTP (experimental only).
// NPU/HTP loads ggml-hexagon, which registers HTP0 as ACCEL; whisper-medium's KV cache exceeds
// HTP VTCM (8 MB) and ggml_backend_sched_alloc_graph() aborts. Keep default CPU. See docs/WHISPER_ASR.md.
static std::atomic<int> g_backend_mode(0);
static std::string g_native_lib_dir;

static std::string from_jstring(JNIEnv *env, jstring s); // forward decl (defined below)

/** Pass the APK native library dir so FastRPC can find the HTP skels (libggml-htp-v*.so). */
extern "C" JNIEXPORT void JNICALL
Java_com_idea2realSoft_NPUAgent_WhisperAsr_setNativeLibDir(JNIEnv *env, jobject, jstring dir) {
    if (!dir) return;
    g_native_lib_dir = from_jstring(env, dir);
    // Set backend/ADSP search paths as soon as the dir is known, before any ggml registry use.
    const std::string adsp = g_native_lib_dir +
        ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp";
    setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
    setenv("GGML_BACKEND_PATH", g_native_lib_dir.c_str(), 1);
    LOGI("native lib dir for HTP: %s", g_native_lib_dir.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_idea2realSoft_NPUAgent_WhisperAsr_setBackendModeNative(JNIEnv *, jobject, jint mode) {
    if (mode < 0 || mode > 2) mode = 0;
    g_backend_mode.store(mode);
    LOGI("backend mode set to %d (0=cpu,1=vulkan,2=npu)", mode);
}

/** Prepare the process environment so ggml-hexagon can open the HTP device on this device. */
static void configure_npu_env() {
    // DSP skels (libggml-htp-v*.so) ship in the APK native lib dir; FastRPC finds them via
    // ADSP_LIBRARY_PATH. Kotlin passes that dir through setNativeLibDir() at startup.
    if (!g_native_lib_dir.empty()) {
        const std::string adsp = g_native_lib_dir +
            ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
        // ggml-backend-dl searches only exec dir / cwd by default, neither is the APK native
        // lib dir on Android. Point it there so libggml-hexagon.so is discovered and dlopen'd.
        setenv("GGML_BACKEND_PATH", g_native_lib_dir.c_str(), 1);
    }
    setenv("GGML_HEXAGON_DEVICES", "HTP0", 1);
    setenv("GGML_HEXAGON_POWER_MODE", "burst", 1);
}

struct AsrProgressCtx {
    size_t index;
    size_t total;
};

static void asr_progress_cb(whisper_context *, whisper_state *, int progress, void *user_data) {
    const AsrProgressCtx *c = static_cast<const AsrProgressCtx *>(user_data);
    if (!c || c->total == 0) return;
    if (progress < 0) progress = 0;
    if (progress > 100) progress = 100;
    int overall = (int)(((c->index * 100) + progress) / c->total);
    if (overall < 0) overall = 0;
    if (overall > 100) overall = 100;
    int prev = g_asr_progress.load();
    if (overall > prev) g_asr_progress.store(overall);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_idea2realSoft_NPUAgent_WhisperAsr_asrProgress(JNIEnv *, jobject) {
    return (jint)g_asr_progress.load();
}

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
    int audio_format = (unsigned char)hdr[20] | ((unsigned char)hdr[21] << 8);
    int channels = (unsigned char)hdr[22] | ((unsigned char)hdr[23] << 8);
    sample_rate = (unsigned char)hdr[24] | ((unsigned char)hdr[25] << 8) |
                  ((unsigned char)hdr[26] << 16) | ((unsigned char)hdr[27] << 24);
    int bits = (unsigned char)hdr[34] | ((unsigned char)hdr[35] << 8);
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

// ---- Long-audio chunking -------------------------------------------------------------
// whisper_full() carries the decoded text of the previous 30 s window into the next one
// (state->prompt_past1) even with no_context=true, which only clears at the start of a call.
// On a long recording (minutes) with lots of silence this locks onto one hallucinated phrase
// and repeats it for the whole file ("夾住了夾住了..."). Fix: split the audio ourselves into
// short speech chunks (energy VAD, <= ~28 s), transcribe each with its own whisper_full()
// call so every chunk starts with an empty prompt, and drop chunks that are only a repeated
// phrase. Silent-only recordings return an empty transcript without invoking the model.
struct AudioChunk { int start; int end; }; // sample indices [start, end)

static inline double frame_rms(const std::vector<float> &pcm, int start, int len) {
    double s = 0.0;
    for (int i = 0; i < len; ++i) {
        double v = pcm[start + i];
        s += v * v;
    }
    return std::sqrt(s / len);
}

// Build speech chunks from a 16 kHz mono float buffer.
static std::vector<AudioChunk> build_chunks(const std::vector<float> &pcm, int sample_rate) {
    const int n = (int)pcm.size();
    const int fs = sample_rate / 50;            // 20 ms frame (320 samples at 16 kHz)
    const int nf = n / fs;
    if (nf < 1) return {{0, n}};
    std::vector<float> rms(nf);
    for (int i = 0; i < nf; ++i) rms[i] = (float)frame_rms(pcm, i * fs, fs);
    std::vector<float> sorted = rms;
    std::sort(sorted.begin(), sorted.end());
    // Adaptive threshold from the noise floor (20th percentile), clamped so both very quiet
    // and noisy rooms work. Values are RMS of normalized float samples (full scale = 1.0).
    const float noise = sorted[(size_t)(nf * 0.2)];
    float th = noise * 2.8f;
    if (th < 0.0025f) th = 0.0025f;
    if (th > 0.012f) th = 0.012f;
    // If even the loudest frame is below the floor, this is silence: no chunks.
    float max_rms = sorted.back();
    if (max_rms < 0.0015f) return {};

    // Speech frames -> regions (merge gaps <= 0.5 s, drop blips < 0.25 s).
    const int gap = (int)(0.5f * sample_rate / fs);
    const int min_frames = std::max(1, (int)(0.25f * sample_rate / fs));
    std::vector<AudioChunk> regions;
    int i = 0;
    while (i < nf) {
        if (rms[i] > th) {
            int j = i;
            while (j < nf) {
                if (rms[j] > th) { ++j; continue; }
                int k = j;
                while (k < nf && rms[k] <= th && k - j <= gap) ++k;
                if (k < nf && rms[k] > th) j = k;
                else break;
            }
            if (j - i >= min_frames) regions.push_back({i * fs, std::min(n, j * fs)});
            i = j;
        } else {
            ++i;
        }
    }
    if (regions.empty()) return {};

    // Pad 0.3 s, merge nearby regions into <= 28 s groups (gap <= 8 s) so silences between
    // phrases are absorbed and fewer 30 s windows need to be encoded (each window costs the
    // same CPU regardless of how much speech it holds), then split anything longer than
    // 29 s at a quiet point.
    const int pad = (int)(0.3f * sample_rate);
    const int max_span = (int)(28.0f * sample_rate);
    const int join_gap = (int)(8.0f * sample_rate);
    const int hard_max = (int)(29.0f * sample_rate);
    std::vector<AudioChunk> groups;
    for (auto r : regions) {
        r.start = std::max(0, r.start - pad);
        r.end = std::min(n, r.end + pad);
        if (!groups.empty() && r.end - groups.back().start <= max_span &&
            r.start - groups.back().end <= join_gap) {
            groups.back().end = std::max(groups.back().end, r.end);
        } else {
            groups.push_back(r);
        }
    }
    std::vector<AudioChunk> chunks;
    for (auto g : groups) {
        int s = g.start;
        while (g.end - s > hard_max) {
            // Pick the quietest frame in [s+15 s, s+27 s] as the split point.
            int a = s + std::min(g.end - s - 1, (int)(15.0f * sample_rate));
            int b = s + std::min(g.end - s, (int)(27.0f * sample_rate));
            int fa = a / fs, fb = std::max(fa + 1, b / fs);
            if (fb > nf) fb = nf;
            int cutf = fa, f = fa + 1;
            for (; f < fb; ++f) if (rms[f] < rms[cutf]) cutf = f;
            int cut = std::min(g.end - 1, std::max(a, cutf * fs));
            chunks.push_back({s, cut});
            s = cut;
        }
        if (g.end > s) chunks.push_back({s, g.end});
    }
    return chunks;
}

// True when a chunk transcript is dominated by the same short phrase repeated back-to-back
// (whisper hallucination loop, e.g. "夾住了夾住了夾住了..."), in which case it must not be
// appended to the transcript.
static bool is_degenerate_text(const std::string &raw) {
    size_t b = 0, e = raw.size();
    auto is_space = [](unsigned char c) { return c == ' ' || c == '\n' || c == '\r' || c == '\t'; };
    while (b < e && is_space((unsigned char)raw[b])) ++b;
    while (e > b && is_space((unsigned char)raw[e - 1])) --e;
    std::string s = raw.substr(b, e - b);
    if (s.size() < 18) return false;
    for (size_t start = 0; start < s.size(); ++start) {
        if (((unsigned char)s[start] & 0xC0) == 0x80) continue; // skip UTF-8 continuation bytes
        for (size_t p = 1; p <= 64 && start + p * 6 <= s.size(); ++p) {
            size_t cnt = 0, pos = start;
            while (pos + p <= s.size() && s.compare(pos, p, s, start, p) == 0) { cnt++; pos += p; }
            if (cnt >= 6 && cnt * p >= 18 && cnt * p * 100 >= s.size() * 50) return true;
        }
    }
    return false;
}

// Collapse back-to-back repeats of the same phrase (>= 5 copies, phrase >= 8 bytes) to one copy.
// Whisper can loop on a phrase inside a single window, e.g. "(我還沒把雞蛋放進去)" x7 at the end
// of a chunk that otherwise contains real speech; is_degenerate_text() only drops whole chunks.
// Legitimate speech repetition is shorter (2-3 copies) or uses shorter phrases ("放鬆放鬆放鬆").
static std::string collapse_repeats(const std::string &s) {
    std::string out;
    size_t i = 0, n = s.size();
    while (i < n) {
        size_t best_p = 0, best_cnt = 0;
        for (size_t p = 8; p <= 60 && i + p * 5 <= n; ++p) {
            if (i + p < n && ((unsigned char)s[i + p] & 0xC0) == 0x80) continue; // phrase must end on a char boundary
            size_t cnt = 0, pos = i;
            while (pos + p <= n && s.compare(pos, p, s, i, p) == 0) { cnt++; pos += p; }
            if (cnt >= 5 && cnt * p > best_cnt * best_p) { best_p = p; best_cnt = cnt; }
        }
        if (best_p) {
            out.append(s, i, best_p);
            i += best_p * best_cnt;
            continue;
        }
        unsigned char c = (unsigned char)s[i];
        size_t len = c < 0x80 ? 1 : ((c >> 5) == 0x6 ? 2 : ((c >> 4) == 0xE ? 3 : ((c >> 3) == 0x1E ? 4 : 1)));
        if (i + len > n) len = n - i;
        out.append(s, i, len);
        i += len;
    }
    return out;
}

static std::string utf8_trim(const std::string &raw) {
    size_t b = 0, e = raw.size();
    auto is_space = [](unsigned char c) { return c == ' ' || c == '\n' || c == '\r' || c == '\t'; };
    while (b < e && is_space((unsigned char)raw[b])) ++b;
    while (e > b && is_space((unsigned char)raw[e - 1])) --e;
    return raw.substr(b, e - b);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_WhisperAsr_transcribe(
        JNIEnv *env, jobject, jstring wav_path, jstring model_path, jint n_threads,
        jboolean use_gpu) {
    ggml_log_set(ggml_log_cb, nullptr);
    whisper_log_set(ggml_log_cb, nullptr);  // surface "using HTP0 backend" scheduler logs
    auto t0 = std::chrono::steady_clock::now();
    g_asr_progress.store(0);
    const std::string wav = from_jstring(env, wav_path);
    const std::string model = from_jstring(env, model_path);
    const int mode = g_backend_mode.load();
    // mode 0 = CPU, 1 = Vulkan GPU, 2 = NPU/HTP first (ACCEL auto-falls back to CPU per-op).
    // HTP is registered as an ACCEL device, which whisper enables regardless of use_gpu; keep
    // use_gpu=false in NPU mode so the buggy Adreno Vulkan path is never mixed in.
    const bool gpu = (mode == 1);
    const char *backend = mode == 2 ? "npu" : (mode == 1 ? "vulkan" : "cpu");
    if (mode == 2) configure_npu_env();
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
    // Only the experimental NPU mode loads ggml-hexagon. IMPORTANT: loading it registers HTP0 as
    // an ACCEL device, which whisper's scheduler always includes; with whisper-medium's large KV
    // cache that makes ggml_backend_sched_alloc_graph() abort (HTP VTCM is only 8 MB). So in CPU /
    // Vulkan modes we must NOT load it. Types: 0=CPU 1=GPU 2=IGPU 3=ACCEL 4=META.
    if (mode == 2 && !g_native_lib_dir.empty()) {
        std::string hexso = g_native_lib_dir + "/libggml-hexagon.so";
        ggml_backend_reg_t reg = ggml_backend_load(hexso.c_str());
        LOGI("hexagon backend_load probe: reg=%p name=%s", reg,
             reg ? ggml_backend_reg_name(reg) : "(null)");
    }
    {
        size_t ndev = ggml_backend_dev_count();
        LOGI("ggml devices: %zu", ndev);
        for (size_t i = 0; i < ndev; ++i) {
            ggml_backend_dev_t d = ggml_backend_dev_get(i);
            LOGI("  device[%zu]: %s type=%d", i, ggml_backend_dev_name(d), (int)ggml_backend_dev_type(d));
        }
    }
    whisper_context *ctx = whisper_init_from_file_with_params(model.c_str(), cparams);
    if (!ctx) return fail("whisper 模型加载失败");

    // Energy-VAD chunks: each transcribed by its own whisper_full() call with an empty prompt.
    std::vector<AudioChunk> chunks = build_chunks(pcmf32, rate);
    {
        long long speech_samples = 0;
        for (const auto &c : chunks) speech_samples += (c.end - c.start);
        LOGI("VAD: %zu chunks, %.1fs of %.1fs audio after silence skip",
             chunks.size(), (double)speech_samples / rate, (double)pcmf32.size() / rate);
    }
    if (chunks.empty()) {
        g_asr_progress.store(100);
        whisper_free(ctx);
        auto t1 = std::chrono::steady_clock::now();
        long long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
        LOGI("ASR done: backend=%s no speech detected (silence), elapsed=%lldms", backend, ms);
        std::string j = "{\"ok\":true,\"backend\":\"" + std::string(backend) +
                        "\",\"text\":\"\",\"elapsed_ms\":" + std::to_string(ms) +
                        ",\"segments\":0,\"chunks\":0,\"degenerate\":0}";
        return utf8_to_jstring(env, j);
    }

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.n_threads = n_threads > 0 ? n_threads : 4;
    // Chinese + English ASR: force the "zh" language token (Whisper's multilingual medium model
    // transcribes Chinese and embedded/whole English utterances under it — verified on English
    // speech -> exact English text). Chinese output is normalized to Simplified afterwards.
    p.language = "zh";
    p.translate = false;
    p.no_context = true;
    p.single_segment = false;
    AsrProgressCtx progress_ctx{0, chunks.size()};
    p.progress_callback = asr_progress_cb;
    p.progress_callback_user_data = &progress_ctx;

    int total_seg = 0;
    int degenerate = 0;
    int simplified_chars = 0;
    std::string text;
    for (size_t ci = 0; ci < chunks.size(); ++ci) {
        const AudioChunk &c = chunks[ci];
        progress_ctx.index = ci;
        int rc = whisper_full(ctx, p, pcmf32.data() + c.start, c.end - c.start);
        if (rc != 0) {
            LOGE("chunk %zu whisper_full failed rc=%d, skipped", ci, rc);
            continue;
        }
        const int nseg = whisper_full_n_segments(ctx);
        total_seg += nseg;
        std::string piece;
        for (int i = 0; i < nseg; ++i) {
            const char *seg = whisper_full_get_segment_text(ctx, i);
            if (seg) piece += seg;
        }
        // Whisper often emits Traditional Chinese (trained on Taiwanese subtitles); convert
        // Traditional -> Simplified before dedup/text assembly. ASCII/English passes through.
        std::string simp = to_simplified_zh(piece);
        if (simp != piece) simplified_chars++;
        piece.swap(simp);
        if (is_degenerate_text(piece)) {
            degenerate++;
            LOGI("drop repeated chunk %zu (%.1fs): %.120s",
                 ci, (double)(c.end - c.start) / rate, piece.c_str());
            continue;
        }
        std::string trimmed = collapse_repeats(utf8_trim(piece));
        if (trimmed.empty()) continue;
        if (!text.empty() && (unsigned char)text.back() < 0x80 && (unsigned char)trimmed.front() < 0x80) {
            text += ' ';
        }
        text += trimmed;
    }
    whisper_free(ctx);
    g_asr_progress.store(100);

    auto t1 = std::chrono::steady_clock::now();
    long long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("ASR done: backend=%s chunks=%zu degenerate=%d segments=%d chars=%zu simplified_chunks=%d elapsed=%lldms",
         backend, chunks.size(), degenerate, total_seg, text.size(), simplified_chars, ms);
    std::string j = "{\"ok\":true,\"backend\":\"" + std::string(backend) + "\",\"text\":\"" +
                    json_escape(text) + "\",\"elapsed_ms\":" + std::to_string(ms) +
                    ",\"segments\":" + std::to_string(total_seg) +
                    ",\"chunks\":" + std::to_string(chunks.size()) +
                    ",\"degenerate\":" + std::to_string(degenerate) + "}";
    return utf8_to_jstring(env, j);
}
