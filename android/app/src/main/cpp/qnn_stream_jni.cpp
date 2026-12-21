// qnn_stream_jni.cpp — Direct QNN C API streaming Zipformer ASR.
//
// Bypasses sherpa-onnx's [1,80,T] layout assumption and feeds the AI Hub
// official Zipformer QNN context binaries with their native [1,71,80] layout,
// exactly like MeetingRecording/npu_worker.py does via qai_appbuilder.
//
// Pipeline (per 0.71s = 71*160 samples):
//   PCM -> fbank(80 mel) -> encoder(+cache) -> encoder_out[1,16,512]
//   -> for each of 16 frames: joiner(enc_t, decoder_out) -> argmax(6254)
//   -> non-blank token: update hypothesis, re-run decoder.
//
// QNN C API is header-only function tables; backend/system .so are dlopen'd at
// runtime from the app native library dir.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>

#include <cmath>
#include <complex>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <string>
#include <vector>
#include <deque>
#include <unordered_map>

#include "QnnInterface.h"
#include "System/QnnSystemInterface.h"
#include "System/QnnSystemContext.h"

#define LOG_TAG "NPUAgent-QnnStream"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- Zipformer constants (from MeetingRecording/npu_worker.py) ----
static const uint32_t SR = 16000;
static const uint32_t N_MELS = 80;
static const uint32_t N_FFT = 512;
static const uint32_t WIN = 400;
static const uint32_t HOP = 160;
static const uint32_t CHUNK = 71;                 // frames per fbank block
static const uint32_t CHUNK_SAMPLES = CHUNK * HOP; // 11360
static const int ENC_STRIDE = 4;
static const float OUT_FRAME_S = (float)HOP * ENC_STRIDE / SR; // 0.04s
static const int SILENCE_FRAMES = 20;
static const int MAX_SEG_TOKENS = 60;

// encoder cache specs: {idx, (len), (avg/key/val/val2/conv1/conv2 dims)}
struct CacheSpec {
    int i;
    std::vector<uint32_t> len, avg, key, val, val2, conv1, conv2;
};
static const std::vector<CacheSpec> CACHE_SPECS = {
    {0, {2,1}, {2,1,384}, {2,128,1,192}, {2,128,1,96}, {2,128,1,96}, {2,1,384,30}, {2,1,384,30}},
    {1, {4,1}, {4,1,384}, {4,64, 1,192}, {4,64, 1,96}, {4,64, 1,96}, {4,1,384,30}, {4,1,384,30}},
    {2, {3,1}, {3,1,384}, {3,32, 1,192}, {3,32, 1,96}, {3,32, 1,96}, {3,1,384,30}, {3,1,384,30}},
    {3, {2,1}, {2,1,384}, {2,16, 1,192}, {2,16, 1,96}, {2,16, 1,96}, {2,1,384,30}, {2,1,384,30}},
    {4, {4,1}, {4,1,384}, {4,64, 1,192}, {4,64, 1,96}, {4,64, 1,96}, {4,1,384,30}, {4,1,384,30}},
};

static uint64_t numel(const std::vector<uint32_t>& d) {
    uint64_t n = 1;
    for (auto x : d) n *= x;
    return n;
}

// ---- dlopen'd library handles ----
static void* g_backendLib = nullptr;
static void* g_systemLib  = nullptr;
static QNN_INTERFACE_VER_TYPE g_qnn{};
static QNN_SYSTEM_INTERFACE_VER_TYPE g_qnnSys{};
static bool g_qnnReady = false;

static std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* p = env->GetStringUTFChars(s, nullptr);
    std::string r(p ? p : "");
    if (p) env->ReleaseStringUTFChars(s, p);
    return r;
}

static bool loadQnnLibs(const std::string& libDir) {
    if (g_qnnReady) return true;
    if (!libDir.empty()) {
        std::string adsp = libDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp;/system/lib64";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
        LOGI("ADSP_LIBRARY_PATH=%s", adsp.c_str());
    }
    auto openLib = [&](const char* bare, const std::string& abs) -> void* {
        void* h = abs.empty() ? nullptr : dlopen(abs.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (!h) h = dlopen(bare, RTLD_NOW | RTLD_GLOBAL);
        return h;
    };
    g_backendLib = openLib("libQnnHtp.so", libDir.empty() ? "" : libDir + "/libQnnHtp.so");
    if (!g_backendLib) { LOGE("dlopen libQnnHtp.so FAILED: %s", dlerror()); return false; }
    g_systemLib = openLib("libQnnSystem.so", libDir.empty() ? "" : libDir + "/libQnnSystem.so");
    if (!g_systemLib) { LOGE("dlopen libQnnSystem.so FAILED: %s", dlerror()); return false; }

    using GetProvidersFn = Qnn_ErrorHandle_t (*)(const QnnInterface_t***, uint32_t*);
    auto getProviders = (GetProvidersFn)dlsym(g_backendLib, "QnnInterface_getProviders");
    if (!getProviders) { LOGE("no QnnInterface_getProviders"); return false; }
    const QnnInterface_t** providers = nullptr;
    uint32_t nProv = 0;
    if (QNN_SUCCESS != getProviders(&providers, &nProv) || !providers || nProv == 0) {
        LOGE("getProviders failed n=%u", nProv); return false;
    }
    bool found = false;
    for (uint32_t i = 0; i < nProv; ++i) {
        const QnnInterface_t* p = providers[i];
        if (p->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
            p->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR &&
            p->QNN_INTERFACE_VER_NAME.backendCreate) {
            g_qnn = p->QNN_INTERFACE_VER_NAME; found = true; break;
        }
    }
    if (!found) { LOGE("no compatible backend provider"); return false; }

    using SysGetProvidersFn = Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t***, uint32_t*);
    auto sysGet = (SysGetProvidersFn)dlsym(g_systemLib, "QnnSystemInterface_getProviders");
    if (!sysGet) { LOGE("no QnnSystemInterface_getProviders"); return false; }
    const QnnSystemInterface_t** sysProv = nullptr;
    uint32_t nSys = 0;
    if (QNN_SUCCESS != sysGet(&sysProv, &nSys) || !sysProv || nSys == 0) {
        LOGE("sysGetProviders failed n=%u", nSys); return false;
    }
    bool sysFound = false;
    for (uint32_t i = 0; i < nSys; ++i) {
        const QnnSystemInterface_t* p = sysProv[i];
        if (p->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR &&
            p->systemApiVersion.minor >= QNN_SYSTEM_API_VERSION_MINOR &&
            p->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextCreate) {
            g_qnnSys = p->QNN_SYSTEM_INTERFACE_VER_NAME; sysFound = true; break;
        }
    }
    if (!sysFound) { LOGE("no compatible system provider"); return false; }
    g_qnnReady = true;
    LOGI("QNN libs ready");
    return true;
}

static std::string readFile(const std::string& path, std::vector<uint8_t>& buf) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return "fopen failed: " + path;
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return "empty file: " + path; }
    buf.resize((size_t)sz);
    size_t got = fread(buf.data(), 1, (size_t)sz, f);
    fclose(f);
    return got == (size_t)sz ? "" : "short read";
}

// ============================================================================
// FFT: iterative radix-2 Cooley-Tukey, in-place, size N (power of 2).
// ============================================================================
static void fft(std::complex<float>* a, int N) {
    for (int i = 1, j = 0; i < N; ++i) {
        int bit = N >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) { auto t = a[i]; a[i] = a[j]; a[j] = t; }
    }
    for (int len = 2; len <= N; len <<= 1) {
        float ang = -2.0f * (float)M_PI / len;
        std::complex<float> wlen(cosf(ang), sinf(ang));
        for (int i = 0; i < N; i += len) {
            std::complex<float> w(1, 0);
            for (int k = 0; k < len / 2; ++k) {
                std::complex<float> u = a[i + k], v = a[i + k + len / 2] * w;
                a[i + k] = u + v;
                a[i + k + len / 2] = u - v;
                w *= wlen;
            }
        }
    }
}

// ---- mel filterbank (256 bins from 512-point rfft) ----
static std::vector<float> g_melFb; // [N_MELS][N_FFT/2+1]
static void initMel() {
    if (!g_melFb.empty()) return;
    g_melFb.assign(N_MELS * (N_FFT / 2 + 1), 0.0f);
    auto hz2mel = [](float f){ return 2595.0f * log10f(1.0f + f / 700.0f); };
    auto mel2hz = [](float m){ return 700.0f * (powf(10.0f, m / 2595.0f) - 1.0f); };
    // MeetingRecording/npu_worker.py uses low=0, high=SR/2 (8000 Hz).
    // The QNN context binary was exported with this mel layout; using
    // sherpa-onnx's high_freq=-400 (7600 Hz) produces near-zero joiner logits.
    const float flow = 0.0f, fmax = SR / 2.0f;
    int nb = N_FFT / 2 + 1;
    std::vector<float> melPts(N_MELS + 2), frPts(nb);
    for (int i = 0; i < N_MELS + 2; ++i) melPts[i] = hz2mel(flow) + (hz2mel(fmax) - hz2mel(flow)) * i / (N_MELS + 1);
    for (int i = 0; i < N_MELS + 2; ++i) melPts[i] = mel2hz(melPts[i]);
    for (int j = 0; j < nb; ++j) frPts[j] = SR / 2.0f * j / (nb - 1);
    for (int i = 0; i < N_MELS; ++i) {
        float lo = melPts[i], ctr = melPts[i+1], hi = melPts[i+2];
        for (int j = 0; j < nb; ++j) {
            float f = frPts[j];
            if (f >= lo && f <= ctr) g_melFb[i*nb+j] = (f - lo) / (ctr - lo + 1e-10f);
            else if (f > ctr && f <= hi) g_melFb[i*nb+j] = (hi - f) / (hi - ctr + 1e-10f);
        }
    }
}

// compute fbank for one 11360-sample chunk -> [CHUNK][N_MELS] (71x80)
static std::vector<float> computeFbank(const std::vector<float>& samples) {
    initMel();
    // preemphasis: x[0], x[i]-0.97*x[i-1]
    std::vector<float> x(samples.size());
    if (!samples.empty()) {
        x[0] = samples[0];
        for (size_t i = 1; i < samples.size(); ++i) x[i] = samples[i] - 0.97f * samples[i-1];
    }
    int pad = WIN / 2;
    std::vector<float> ap(x.size() + 2 * pad, 0.0f);
    for (size_t i = 0; i < x.size(); ++i) ap[i + pad] = x[i];
    // reflect pad
    for (int i = 0; i < pad; ++i) {
        ap[pad - 1 - i] = x[std::min((size_t)(i+1), x.size()-1)];
        ap[pad + x.size() + i] = x[std::max((size_t)0, x.size()-2-i)];
    }
    int nFrames = 1 + (int)((ap.size() - WIN) / HOP);
    // Kaldi povey window = hann^0.85
    std::vector<float> win(WIN);
    for (int i = 0; i < WIN; ++i) {
        float hann = 0.5f * (1.0f - cosf(2.0f * (float)M_PI * i / (WIN - 1)));
        win[i] = powf(hann, 0.85f);
    }
    int nb = N_FFT / 2 + 1;
    std::vector<float> feats(CHUNK * N_MELS, 0.0f);
    std::vector<std::complex<float>> fbuf(N_FFT);
    for (int t = 0; t < nFrames && t < CHUNK; ++t) {
        // remove DC offset (kaldi remove_dc_offset=true): subtract frame mean after windowing
        float mean = 0.0f;
        for (int i = 0; i < WIN; ++i) mean += ap[t*HOP + i] * win[i];
        mean /= WIN;
        for (int i = 0; i < N_FFT; ++i) {
            if (i < WIN) fbuf[i] = std::complex<float>(ap[t*HOP + i] * win[i] - mean, 0.0f);
            else fbuf[i] = std::complex<float>(0, 0);
        }
        fft(fbuf.data(), N_FFT);
        for (int m = 0; m < N_MELS; ++m) {
            float p = 0.0f;
            for (int j = 0; j < nb; ++j) {
                float re = fbuf[j].real(), im = fbuf[j].imag();
                p += g_melFb[m*nb+j] * (re*re + im*im);
            }
            feats[t*N_MELS + m] = logf(std::max(p, 1e-10f));
        }
    }
    return feats; // zero-padded for frames < CHUNK
}

// ============================================================================
// Model wrapper: one context + its graph + tensor maps.
// ============================================================================
struct Model {
    Qnn_ContextHandle_t ctx = nullptr;
    Qnn_GraphHandle_t graph = nullptr;
    std::vector<Qnn_Tensor_t> inTensors, outTensors;
    std::unordered_map<std::string, int> inIdx, outIdx;
    std::vector<std::vector<uint8_t>> inData;  // stable backing buffers for inputs
    std::vector<std::vector<uint8_t>> outData; // backing buffers for outputs
    std::deque<std::string> names;             // persistent tensor name storage
    std::deque<std::vector<uint32_t>> dims;    // persistent tensor dimensions storage
};

static Qnn_BackendHandle_t g_backend = nullptr;
static Qnn_DeviceHandle_t g_device = nullptr;
static Model g_enc, g_dec, g_join;
static bool g_inited = false;

static void appendTensorDesc(std::string& out, const char* tag, const Qnn_Tensor_t& t) {
    const Qnn_TensorV1_t& v = t.v1;
    char b[256];
    int n = snprintf(b, sizeof(b), "%s %s(", tag, v.name ? v.name : "?");
    for (uint32_t i = 0; i < v.rank; ++i) n += snprintf(b+n, sizeof(b)-n, "%s%u", i?",":"", v.dimensions?v.dimensions[i]:0);
    n += snprintf(b+n, sizeof(b)-n, ") dtype=%d type=%d mem=%d", (int)v.dataType, (int)v.type, (int)v.memType);
    out += b; out += "\n";
}

static bool loadModel(const std::string& path, Model& m, std::string& out) {
    std::vector<uint8_t> buf;
    std::string err = readFile(path, buf);
    if (!err.empty()) { out += "ERROR read " + err + "\n"; return false; }
    char line[256];
    snprintf(line, sizeof(line), "load %s size=%zu\n", path.c_str(), buf.size()); out += line;

    Qnn_ContextHandle_t ctx = nullptr;
    Qnn_ErrorHandle_t st = g_qnn.contextCreateFromBinary(g_backend, g_device, nullptr,
                                                          buf.data(), buf.size(), &ctx, nullptr);
    if (st != QNN_CONTEXT_NO_ERROR) {
        snprintf(line, sizeof(line), "ERROR contextCreateFromBinary ret=%d\n", (int)st); out += line;
        return false;
    }
    m.ctx = ctx;

    // get graph info from binary (system API)
    QnnSystemContext_Handle_t sysCtx = nullptr;
    g_qnnSys.systemContextCreate(&sysCtx);
    const QnnSystemContext_BinaryInfo_t* bi = nullptr;
    Qnn_ContextBinarySize_t infoSz = 0;
    g_qnnSys.systemContextGetBinaryInfo(sysCtx, buf.data(), buf.size(), &bi, &infoSz);
    QnnSystemContext_GraphInfo_t* graphs = nullptr;
    uint32_t nGraphs = 0;
    if (bi && bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
        graphs = bi->contextBinaryInfoV3.graphs; nGraphs = bi->contextBinaryInfoV3.numGraphs;
    } else if (bi && bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) {
        graphs = bi->contextBinaryInfoV2.graphs; nGraphs = bi->contextBinaryInfoV2.numGraphs;
    } else if (bi) {
        graphs = bi->contextBinaryInfoV1.graphs; nGraphs = bi->contextBinaryInfoV1.numGraphs;
    }
    Qnn_Tensor_t* ins = nullptr; Qnn_Tensor_t* outs = nullptr;
    uint32_t nIn = 0, nOut = 0; const char* gname = nullptr;
    if (nGraphs > 0 && graphs) {
        auto& gi = graphs[0];
        if (gi.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3) {
            gname=gi.graphInfoV3.graphName; ins=gi.graphInfoV3.graphInputs; nIn=gi.graphInfoV3.numGraphInputs;
            outs=gi.graphInfoV3.graphOutputs; nOut=gi.graphInfoV3.numGraphOutputs;
        } else if (gi.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) {
            gname=gi.graphInfoV2.graphName; ins=gi.graphInfoV2.graphInputs; nIn=gi.graphInfoV2.numGraphInputs;
            outs=gi.graphInfoV2.graphOutputs; nOut=gi.graphInfoV2.numGraphOutputs;
        } else {
            gname=gi.graphInfoV1.graphName; ins=gi.graphInfoV1.graphInputs; nIn=gi.graphInfoV1.numGraphInputs;
            outs=gi.graphInfoV1.graphOutputs; nOut=gi.graphInfoV1.numGraphOutputs;
        }
    }
    if (gname) {
        st = g_qnn.graphRetrieve(ctx, gname, &m.graph);
        if (st != QNN_GRAPH_NO_ERROR) { out += "ERROR graphRetrieve\n"; return false; }
    }
    // copy tensor descriptors and allocate output buffers.
    // IMPORTANT: binaryInfo's name/dimensions pointers point INTO buf, which is
    // freed when this function returns. Deep-copy them into persistent storage.
    m.inTensors.clear(); m.outTensors.clear(); m.inIdx.clear(); m.outIdx.clear();
    m.inData.clear(); m.outData.clear();
    m.names.clear(); m.dims.clear();
    auto deepCopyTensor = [&](const Qnn_Tensor_t& src) -> Qnn_Tensor_t {
        Qnn_Tensor_t t = src;
        // deep-copy name
        if (src.v1.name) {
            m.names.push_back(src.v1.name);
            t.v1.name = m.names.back().c_str();
        }
        // deep-copy dimensions
        if (src.v1.dimensions && src.v1.rank > 0) {
            m.dims.emplace_back(src.v1.dimensions, src.v1.dimensions + src.v1.rank);
            t.v1.dimensions = m.dims.back().data();
        }
        t.v1.memType = QNN_TENSORMEMTYPE_RAW;
        return t;
    };
    for (uint32_t i = 0; i < nIn; ++i) {
        Qnn_Tensor_t t = deepCopyTensor(ins[i]);
        uint64_t n = numel(std::vector<uint32_t>(t.v1.dimensions, t.v1.dimensions + t.v1.rank));
        size_t bytes = n * 4; // float32 or int32 (both 4 bytes) for our models
        m.inData.emplace_back(bytes, 0);
        t.v1.clientBuf.data = m.inData.back().data();
        t.v1.clientBuf.dataSize = bytes;
        m.inIdx[t.v1.name] = (int)m.inTensors.size();
        m.inTensors.push_back(t);
    }
    for (uint32_t i = 0; i < nOut; ++i) {
        Qnn_Tensor_t t = deepCopyTensor(outs[i]);
        uint64_t n = numel(std::vector<uint32_t>(t.v1.dimensions, t.v1.dimensions + t.v1.rank));
        size_t bytes = n * 4; // float32 or int32 (both 4 bytes) for our models
        m.outData.emplace_back(bytes, 0);
        t.v1.clientBuf.data = m.outData.back().data();
        t.v1.clientBuf.dataSize = bytes;
        m.outIdx[t.v1.name] = (int)m.outTensors.size();
        m.outTensors.push_back(t);
    }
    if (sysCtx) g_qnnSys.systemContextFree(sysCtx);
    snprintf(line, sizeof(line), "graph=%s in=%u out=%u OK\n", gname?gname:"?", nIn, nOut); out += line;
    return true;
}

// QNN HTP binds raw clientBuf pointers into the graph execution context. Changing
// the pointer between executions makes later frames read stale/zero data. The
// official SampleApp / qai_appbuilder keep ONE buffer per input tensor and copy
// new values into it. Do the same: setInput() memcpy's into the stable buffer.
static bool setInput(Model& m, const char* name, const void* data, size_t bytes) {
    auto it = m.inIdx.find(name);
    if (it == m.inIdx.end()) { LOGE("no input %s", name); return false; }
    Qnn_Tensor_t& t = m.inTensors[it->second];
    if (!t.v1.clientBuf.data || t.v1.clientBuf.dataSize < bytes) {
        LOGE("input %s has no stable buffer (%zu < %zu)", name, (size_t)t.v1.clientBuf.dataSize, bytes);
        return false;
    }
    memcpy(t.v1.clientBuf.data, data, bytes);
    return true;
}
static float* outFloat(Model& m, const char* name) {
    auto it = m.outIdx.find(name);
    if (it == m.outIdx.end()) return nullptr;
    return (float*)m.outData[it->second].data();
}

// Read from the tensor's currently bound client buffer, which may be rotated
// between executions to work around HTP pointer caching.
static float* outFloatBound(Model& m, const char* name) {
    auto it = m.outIdx.find(name);
    if (it == m.outIdx.end()) return nullptr;
    return (float*)m.outTensors[it->second].v1.clientBuf.data;
}

// ---- encoder cache buffers ----
struct EncCache {
    std::vector<std::vector<int32_t>> len;
    std::vector<std::vector<float>> avg, key, val, val2, conv1, conv2;
};
static EncCache g_cache;
static void initCache(EncCache& c) {
    c.len.clear(); c.avg.clear(); c.key.clear(); c.val.clear(); c.val2.clear(); c.conv1.clear(); c.conv2.clear();
    for (auto& s : CACHE_SPECS) {
        c.len.emplace_back(numel(s.len), 0);
        c.avg.emplace_back(numel(s.avg), 0.0f);
        c.key.emplace_back(numel(s.key), 0.0f);
        c.val.emplace_back(numel(s.val), 0.0f);
        c.val2.emplace_back(numel(s.val2), 0.0f);
        c.conv1.emplace_back(numel(s.conv1), 0.0f);
        c.conv2.emplace_back(numel(s.conv2), 0.0f);
    }
}

// ---- tokens ----
static std::unordered_map<int, std::string> g_id2tok;
static int g_blank = 0;
static bool loadTokens(const std::string& path) {
    g_id2tok.clear();
    FILE* f = fopen(path.c_str(), "r");
    if (!f) { LOGE("open tokens failed %s", path.c_str()); return false; }
    char line[512];
    while (fgets(line, sizeof(line), f)) {
        char tok[256]; int id;
        if (sscanf(line, "%255s %d", tok, &id) == 2) g_id2tok[id] = tok;
    }
    fclose(f);
    for (auto& kv : g_id2tok) {
        if (kv.second == "<blk>" || kv.second == "<blank>" || kv.second == "<eps>" || kv.second == "<SIL>") {
            g_blank = kv.first; break;
        }
    }
    return !g_id2tok.empty();
}
static std::string tokensToText(const std::vector<int>& ids) {
    std::string r;
    for (int id : ids) {
        auto it = g_id2tok.find(id);
        if (it == g_id2tok.end()) continue;
        const std::string& s = it->second;
        // UTF-8 "▁" (U+2581) = E2 96 81. Use unsigned comparison.
        if (s.size() >= 3 && (unsigned char)s[0] == 0xE2 && (unsigned char)s[1] == 0x96 && (unsigned char)s[2] == 0x81) {
            r += " ";
            r += s.substr(3);
        } else if (s != "<unk>" && s != "<sos/eos>" && s != "<blk>" && s != "<blank>") {
            r += s;
        }
    }
    return r;
}

// Escape a UTF-8 string for safe embedding inside a JSON string literal.
// Recognized tokens / diagnostic text can contain '"' or '\' which otherwise
// break JSON.parse and make the whole recognition result unreadable.
static std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            default:
                if (c < 0x20) {
                    char b[8];
                    snprintf(b, sizeof(b), "\\u%04x", c);
                    out += b;
                } else {
                    out += (char)c;
                }
        }
    }
    return out;
}

// diagnostic: external fbank override (kaldi features fed from Kotlin)
static bool g_useExtFbank = false;
static std::vector<float> g_extFbank; // 71*80

// ---- streaming decode state ----
static std::vector<int> g_hyp;
static std::vector<float> g_decOut(512, 0.0f);
static std::vector<int> g_emissions;  // token ids for current segment
static std::vector<float> g_emissionTimes; // seconds, one per emission
static int g_blankCount = 0;
static uint64_t g_chunkIdx = 0;
static std::string g_logitDiag;
static std::vector<float> g_savedEncOut(16 * 512, 0.0f); // diagnostic: first chunk encoder_out
static void resetDecode() {
    g_hyp = {g_blank, g_blank};
    std::fill(g_decOut.begin(), g_decOut.end(), 0.0f);
    g_emissions.clear();
    g_emissionTimes.clear();
    g_blankCount = 0;
    g_chunkIdx = 0;
}

static void runDecoder() {
    int32_t hy[2] = {g_hyp[0], g_hyp[1]};
    setInput(g_dec, "y", hy, sizeof(hy));
    g_qnn.graphExecute(g_dec.graph, g_dec.inTensors.data(), g_dec.inTensors.size(),
                       g_dec.outTensors.data(), g_dec.outTensors.size(), nullptr, nullptr);
    float* d = outFloat(g_dec, "decoder_out");
    if (d) std::copy(d, d + 512, g_decOut.begin());
    // diagnostic: decoder_out stats after refresh
    float s=0,mn=1e9,mx=-1e9; for(float v:g_decOut){s+=v;if(v<mn)mn=v;if(v>mx)mx=v;}
    char db[128]; snprintf(db,sizeof(db),"DEC y=[%d,%d] mean=%.4f min=%.4f max=%.4f | ",hy[0],hy[1],s/512,mn,mx);
    g_logitDiag += db;
}

// ============================================================================
// JNI API
// ============================================================================

// Diagnostic probe (unchanged): dump a single context binary's metadata.
extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_probe(JNIEnv* env, jclass, jstring jLibDir, jstring jBinPath) {
    std::string libDir = jstr(env, jLibDir), binPath = jstr(env, jBinPath);
    std::string out; char line[512];
    if (!loadQnnLibs(libDir)) return env->NewStringUTF("ERROR: loadQnnLibs failed");
    std::vector<uint8_t> buf;
    std::string err = readFile(binPath, buf);
    if (!err.empty()) { out = "ERROR: " + err; return env->NewStringUTF(out.c_str()); }
    snprintf(line, sizeof(line), "binary %s size=%zu\n", binPath.c_str(), buf.size()); out += line;
    Qnn_BackendHandle_t backend = nullptr;
    Qnn_ErrorHandle_t st = g_qnn.backendCreate(nullptr, nullptr, &backend);
    if (st != QNN_BACKEND_NO_ERROR) { out += "ERROR backendCreate\n"; return env->NewStringUTF(out.c_str()); }
    QnnSystemContext_Handle_t sysCtx = nullptr;
    g_qnnSys.systemContextCreate(&sysCtx);
    const QnnSystemContext_BinaryInfo_t* bi = nullptr;
    Qnn_ContextBinarySize_t infoSz = 0;
    g_qnnSys.systemContextGetBinaryInfo(sysCtx, buf.data(), buf.size(), &bi, &infoSz);
    if (!bi) { out += "ERROR getBinaryInfo\n"; g_qnn.backendFree(backend); return env->NewStringUTF(out.c_str()); }
    uint32_t nG = 0; QnnSystemContext_GraphInfo_t* graphs = nullptr;
    if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) { nG=bi->contextBinaryInfoV3.numGraphs; graphs=bi->contextBinaryInfoV3.graphs; }
    else if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) { nG=bi->contextBinaryInfoV2.numGraphs; graphs=bi->contextBinaryInfoV2.graphs; }
    else { nG=bi->contextBinaryInfoV1.numGraphs; graphs=bi->contextBinaryInfoV1.graphs; }
    out += "binaryInfo ver=" + std::to_string((int)bi->version) + " graphs=" + std::to_string(nG) + "\n";
    for (uint32_t g = 0; g < nG; ++g) {
        out += "GRAPH[" + std::to_string(g) + "]\n";
        auto& gi = graphs[g];
        Qnn_Tensor_t* ins=nullptr; Qnn_Tensor_t* outs=nullptr; uint32_t nI=0,nO=0;
        if (gi.version==QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3){ins=gi.graphInfoV3.graphInputs;nI=gi.graphInfoV3.numGraphInputs;outs=gi.graphInfoV3.graphOutputs;nO=gi.graphInfoV3.numGraphOutputs;}
        else if (gi.version==QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2){ins=gi.graphInfoV2.graphInputs;nI=gi.graphInfoV2.numGraphInputs;outs=gi.graphInfoV2.graphOutputs;nO=gi.graphInfoV2.numGraphOutputs;}
        else {ins=gi.graphInfoV1.graphInputs;nI=gi.graphInfoV1.numGraphInputs;outs=gi.graphInfoV1.graphOutputs;nO=gi.graphInfoV1.numGraphOutputs;}
        for (uint32_t i=0;i<nI;++i) appendTensorDesc(out,"IN ",ins[i]);
        for (uint32_t i=0;i<nO;++i) appendTensorDesc(out,"OUT",outs[i]);
    }
    g_qnnSys.systemContextFree(sysCtx);
    Qnn_DeviceHandle_t dev = nullptr; g_qnn.deviceCreate(nullptr,nullptr,&dev);
    Qnn_ContextHandle_t ctx = nullptr;
    st = g_qnn.contextCreateFromBinary(backend, dev, nullptr, buf.data(), buf.size(), &ctx, nullptr);
    out += st==QNN_CONTEXT_NO_ERROR ? "contextCreateFromBinary OK\n" : "ERROR contextCreateFromBinary ret="+std::to_string((int)st)+"\n";
    if (ctx) g_qnn.contextFree(ctx,nullptr);
    if (dev) g_qnn.deviceFree(dev);
    g_qnn.backendFree(backend);
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_init(JNIEnv* env, jclass, jstring jLibDir, jstring jModelDir) {
    std::string libDir = jstr(env, jLibDir), modelDir = jstr(env, jModelDir);
    std::string out; char line[256];
    if (g_inited) return env->NewStringUTF("already initialized");
    if (!loadQnnLibs(libDir)) return env->NewStringUTF("ERROR loadQnnLibs");

    // backend + device (mirrors sherpa-onnx QnnBackend; probe proved nullptr logHandle works)
    Qnn_ErrorHandle_t st = g_qnn.backendCreate(nullptr, nullptr, &g_backend);
    if (st != QNN_BACKEND_NO_ERROR) { snprintf(line,sizeof(line),"ERROR backendCreate %d\n",(int)st); out+=line; return env->NewStringUTF(out.c_str()); }
    st = g_qnn.deviceCreate(nullptr, nullptr, &g_device);
    if (st != QNN_SUCCESS) { snprintf(line,sizeof(line),"ERROR deviceCreate %d\n",(int)st); out+=line; return env->NewStringUTF(out.c_str()); }

    if (!loadModel(modelDir + "/encoder.bin", g_enc, out)) return env->NewStringUTF(out.c_str());
    if (!loadModel(modelDir + "/decoder.bin", g_dec, out)) return env->NewStringUTF(out.c_str());
    if (!loadModel(modelDir + "/joiner.bin",  g_join, out)) return env->NewStringUTF(out.c_str());
    if (!loadTokens(modelDir + "/tokens.txt")) { out += "ERROR tokens\n"; return env->NewStringUTF(out.c_str()); }

    initCache(g_cache);
    resetDecode();
    // Initial decoder_out from hypothesis [blank,blank] (standard transducer).
    runDecoder();
    char db[160];
    float ds = 0, dmn = 1e9, dmx = -1e9;
    for (float v : g_decOut) { ds += v; if (v<dmn) dmn=v; if (v>dmx) dmx=v; }
    snprintf(db, sizeof(db), "decOut mean=%.4f min=%.4f max=%.4f v0=%.4f\n", ds/512, dmn, dmx, g_decOut[0]);
    out += db;
    g_inited = true;
    out += "INIT OK blank=" + std::to_string(g_blank) + " tokens=" + std::to_string(g_id2tok.size()) + "\n";
    LOGI("INIT OK");
    return env->NewStringUTF(out.c_str());
}

// Feed one 0.71s chunk (float PCM 16k mono). Returns partial text JSON-ish.
extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_feed(JNIEnv* env, jclass, jfloatArray jPcm) {
    if (!g_inited) return env->NewStringUTF("ERROR not initialized");
    jsize n = env->GetArrayLength(jPcm);
    std::vector<float> pcm(n);
    env->GetFloatArrayRegion(jPcm, 0, n, pcm.data());
    // pad/trim to exactly CHUNK_SAMPLES
    std::vector<float> chunk(CHUNK_SAMPLES, 0.0f);
    size_t copy = std::min((size_t)n, (size_t)CHUNK_SAMPLES);
    memcpy(chunk.data(), pcm.data(), copy * sizeof(float));

    std::vector<float> feats = g_useExtFbank ? g_extFbank : computeFbank(chunk); // [71][80]
    if (g_chunkIdx == 0) g_logitDiag.clear();

    // ---- encoder: set x + 35 cache inputs ----
    setInput(g_enc, "x", feats.data(), feats.size() * sizeof(float));
    for (auto& s : CACHE_SPECS) {
        std::string i = std::to_string(s.i);
        setInput(g_enc, ("cached_len_"+i).c_str(),   g_cache.len[s.i].data(),   g_cache.len[s.i].size()*4);
        setInput(g_enc, ("cached_avg_"+i).c_str(),   g_cache.avg[s.i].data(),   g_cache.avg[s.i].size()*4);
        setInput(g_enc, ("cached_key_"+i).c_str(),   g_cache.key[s.i].data(),   g_cache.key[s.i].size()*4);
        setInput(g_enc, ("cached_val_"+i).c_str(),   g_cache.val[s.i].data(),   g_cache.val[s.i].size()*4);
        setInput(g_enc, ("cached_val2_"+i).c_str(),  g_cache.val2[s.i].data(),  g_cache.val2[s.i].size()*4);
        setInput(g_enc, ("cached_conv1_"+i).c_str(), g_cache.conv1[s.i].data(), g_cache.conv1[s.i].size()*4);
        setInput(g_enc, ("cached_conv2_"+i).c_str(), g_cache.conv2[s.i].data(), g_cache.conv2[s.i].size()*4);
    }
    Qnn_ErrorHandle_t st = g_qnn.graphExecute(g_enc.graph, g_enc.inTensors.data(), g_enc.inTensors.size(),
                                              g_enc.outTensors.data(), g_enc.outTensors.size(), nullptr, nullptr);
    if (st != QNN_GRAPH_NO_ERROR) return env->NewStringUTF(("ERROR encoder execute "+std::to_string((int)st)).c_str());

    // copy new caches back
    for (auto& s : CACHE_SPECS) {
        std::string i = std::to_string(s.i);
        auto cp = [&](const char* name, auto& dst) {
            float* src = outFloat(g_enc, name);
            if (src) memcpy(dst.data(), src, dst.size()*4);
        };
        cp(("new_cached_len_"+i).c_str(),   g_cache.len[s.i]);
        cp(("new_cached_avg_"+i).c_str(),   g_cache.avg[s.i]);
        cp(("new_cached_key_"+i).c_str(),   g_cache.key[s.i]);
        cp(("new_cached_val_"+i).c_str(),   g_cache.val[s.i]);
        cp(("new_cached_val2_"+i).c_str(),  g_cache.val2[s.i]);
        cp(("new_cached_conv1_"+i).c_str(), g_cache.conv1[s.i]);
        cp(("new_cached_conv2_"+i).c_str(), g_cache.conv2[s.i]);
    }

    float* encOut = outFloat(g_enc, "encoder_out");
    if (!encOut) return env->NewStringUTF("ERROR no encoder_out");
    if (g_chunkIdx <= 2) {
        char cb[128];
        snprintf(cb, sizeof(cb), "CACHE chunk%u len0=%d avg0=%.4f key0=%.4f conv10=%.4f | ",
                 (unsigned)g_chunkIdx, g_cache.len[0][0], g_cache.avg[0][0], g_cache.key[0][0], g_cache.conv1[0][0]);
        g_logitDiag += cb;
    }
    if (g_chunkIdx == 0) {
        memcpy(g_savedEncOut.data(), encOut, 16 * 512 * sizeof(float));
        char eb[256];
        for (int fr = 0; fr < 4; ++fr) {
            float s = 0, mn = 1e9, mx = -1e9;
            for (int k = 0; k < 512; ++k) {
                float v = encOut[fr*512+k];
                s += v; if (v < mn) mn = v; if (v > mx) mx = v;
            }
            snprintf(eb, sizeof(eb), "ENC_T%d mean=%.3f min=%.3f max=%.3f v0=%.3f | ",
                     fr, s/512, mn, mx, encOut[fr*512]);
            g_logitDiag += eb;
        }
    }
    float tOffset = g_chunkIdx * CHUNK_SAMPLES / (float)SR;
    g_chunkIdx++;

    // ---- joiner over 16 encoder frames ----
    // Use ONE stable descriptor/buffer set for the whole chunk. qai_appbuilder
    // (MeetingRecording/npu_worker.py) reuses the same numpy backing store for
    // every Inference() call; HTP's raw-buffer path copies in/out around each
    // synchronous execute. Rotating clientBuf pointers or executing twice made
    // later frames read stale/zero output buffers, so keep it simple here too.
    static std::vector<float> joinEncBuf(512, 0.0f);
    static std::vector<float> joinDecBuf(512, 0.0f);
    // v0.2.8 on-device log: only the first frame of a chunk produced a non-blank
    // logit; frames 2..16 read 0.00 while the encoder input (ein) kept changing.
    // testJoinerExt() is the only path that reliably returns correct logits and it
    // re-binds the output clientBuf + zeroes it before EVERY execute. Mirror that
    // exact pattern here so each of the 16 frames gets a freshly written result.
    // (bound vs outFloat matched in v0.2.8, so this is a best-effort fix for the
    //  HTP multi-execute write-back, to be confirmed on-device via diagJoiner.)
    auto jLogit = g_join.outIdx.find("logit");
    if (jLogit == g_join.outIdx.end()) return env->NewStringUTF("ERROR no logit output");
    Qnn_Tensor_t& jLogitTensor = g_join.outTensors[jLogit->second];
    for (int t = 0; t < 16; ++t) {
        const float* e = encOut + t * 512;
        memcpy(joinEncBuf.data(), e, 512 * sizeof(float));
        memcpy(joinDecBuf.data(), g_decOut.data(), 512 * sizeof(float));
        setInput(g_join, "encoder_out", joinEncBuf.data(), 512 * sizeof(float));
        setInput(g_join, "decoder_out", joinDecBuf.data(), 512 * sizeof(float));
        // Re-bind + zero the logit output buffer before each execute, matching
        // testJoinerExt() (line ~857), so HTP cannot hand back a stale/zero buffer.
        jLogitTensor.v1.clientBuf.data = g_join.outData[jLogit->second].data();
        jLogitTensor.v1.clientBuf.dataSize = g_join.outData[jLogit->second].size();
        std::fill(g_join.outData[jLogit->second].begin(),
                  g_join.outData[jLogit->second].end(), (uint8_t)0);
        st = g_qnn.graphExecute(g_join.graph, g_join.inTensors.data(), g_join.inTensors.size(),
                                g_join.outTensors.data(), g_join.outTensors.size(), nullptr, nullptr);
        if (st != QNN_GRAPH_NO_ERROR) continue;
        float* logit = outFloatBound(g_join, "logit");
        if (!logit) continue;
        if (g_chunkIdx == 1 && t < 3) {
            char jb[200];
            snprintf(jb, sizeof(jb), "JOIN_T%d ret=%d ein=%.3f/%.3f din=%.3f/%.3f logit0..3=%.2f,%.2f,%.2f,%.2f | ",
                     t, (int)st, e[0], e[1], g_decOut[0], g_decOut[1],
                     logit[0], logit[1], logit[2], logit[3]);
            g_logitDiag += jb;
        }
        int best = 0; float bv = logit[0];
        for (int k = 1; k < 6254; ++k) if (logit[k] > bv) { bv = logit[k]; best = k; }
        // diagnostic: EVERY chunk, first 2 frames — top token + blank logit + a
        // second read via the bound clientBuf. A mismatch (outFloat max vs
        // outFloatBound max) means HTP wrote the result to a re-bound buffer and
        // we are reading a stale/zero one — the prime suspect for "only the first
        // few seconds transcribe". Compact so a 30s take stays under log limits.
        if (t < 2) {
            float* logitBound = outFloatBound(g_join, "logit");
            float bvBound = logitBound ? logitBound[0] : 0.0f;
            int bestBound = 0;
            if (logitBound) {
                for (int k = 1; k < 6254; ++k) if (logitBound[k] > bvBound) { bvBound = logitBound[k]; bestBound = k; }
            }
            char dbg[160];
            snprintf(dbg, sizeof(dbg), "c%uT%d top=%d(%.1f) blank=%.1f bound=%d(%.1f) | ",
                     (unsigned)(g_chunkIdx-1), t, best, bv, logit[g_blank], bestBound, bvBound);
            g_logitDiag += dbg;
        }
        if (best != g_blank) {
            g_emissions.push_back(best);
            g_emissionTimes.push_back(tOffset + t * OUT_FRAME_S);
            // Official greedy search: hyp.append(y); decoder_input = hyp[-context_size:]
            g_hyp = {g_hyp[1], best};
            runDecoder();
            g_blankCount = 0;
            char nb[64]; snprintf(nb, sizeof(nb), "NONBLANK c%u t%d=%d(v%.1f) | ", (unsigned)(g_chunkIdx-1), t, best, bv);
            g_logitDiag += nb;
        } else {
            g_blankCount++;
        }
    }

    std::string text = tokensToText(g_emissions);
    std::string ids, times;
    for (size_t k = 0; k < g_emissions.size() && k < 40; ++k) {
        ids += std::to_string(g_emissions[k]) + ",";
        char tb[32]; snprintf(tb, sizeof(tb), "%.2f,", g_emissionTimes[k]);
        times += tb;
    }
    std::string result = "{\"partial\":\"" + jsonEscape(text) + "\",\"tokens\":" + std::to_string(g_emissions.size())
                       + ",\"blank\":" + std::to_string(g_blankCount) + ",\"ids\":\"" + ids
                       + "\",\"times\":\"" + times
                       + "\",\"hyp0\":" + std::to_string(g_hyp[0]) + ",\"hyp1\":" + std::to_string(g_hyp[1])
                       + ",\"logits\":\"" + jsonEscape(g_logitDiag) + "\"}";
    return env->NewStringUTF(result.c_str());
}

// Diagnostic: dump fbank of one chunk for A/B comparison with MeetingRecording.
extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_getFbank(JNIEnv* env, jclass, jfloatArray jPcm, jint jFrames) {
    jsize n = env->GetArrayLength(jPcm);
    std::vector<float> pcm(n);
    env->GetFloatArrayRegion(jPcm, 0, n, pcm.data());
    std::vector<float> chunk(CHUNK_SAMPLES, 0.0f);
    size_t copy = std::min((size_t)n, (size_t)CHUNK_SAMPLES);
    memcpy(chunk.data(), pcm.data(), copy * sizeof(float));
    std::vector<float> feats = computeFbank(chunk);
    int frames = std::min((int)jFrames, (int)CHUNK);
    std::string out;
    char b[64];
    for (int t = 0; t < frames; ++t) {
        snprintf(b, sizeof(b), "F%d:", t); out += b;
        for (int m = 0; m < N_MELS; ++m) {
            snprintf(b, sizeof(b), "%.5f,", feats[t*N_MELS+m]); out += b;
        }
        out += "\n";
    }
    return env->NewStringUTF(out.c_str());
}

// Diagnostic: execute joiner 3x with the SAME input, report logit[0] each time.
extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_diagJoiner(JNIEnv* env, jclass) {
    std::string out;
    if (!g_inited) return env->NewStringUTF("not initialized");
    std::vector<float> dec(512, 0.0f);
    char b[200];
    auto runCase = [&](const char* name, float* enc) {
        setInput(g_join, "encoder_out", enc, 512*4);
        setInput(g_join, "decoder_out", dec.data(), 512*4);
        Qnn_ErrorHandle_t st = g_qnn.graphExecute(g_join.graph,
            g_join.inTensors.data(), g_join.inTensors.size(),
            g_join.outTensors.data(), g_join.outTensors.size(), nullptr, nullptr);
        float* logit = outFloat(g_join, "logit");
        int best=0; float bv=logit?logit[0]:0;
        if (logit) for(int k=1;k<6254;++k) if(logit[k]>bv){bv=logit[k];best=k;}
        snprintf(b, sizeof(b), "%s ret=%d logit0=%.2f top=%d(%.2f)\n", name, (int)st,
                 logit?logit[0]:-9999, best, bv);
        out += b;
    };
    float* fr1 = g_savedEncOut.data() + 512; // real encoder_out frame 1
    std::vector<float> enc(512, 0.5f);
    char b2[200];
    // Vary decoder_out while keeping encoder fixed — isolate which input causes -1040
    struct DCase { const char* name; int kind; };
    DCase cases[] = {{"REALFR1/dec=0",0},{"REALFR1/dec=decOut",1},{"REALFR1/dec=0.5",2},{"REALFR1/dec=1.0",3},{"CONST0.5/dec=decOut",4}};
    for (auto& c : cases) {
        float* e = (c.kind==4) ? enc.data() : fr1;
        if (c.kind==0) std::fill(dec.begin(), dec.end(), 0.0f);
        else if (c.kind==1 || c.kind==4) std::copy(g_decOut.begin(), g_decOut.end(), dec.begin());
        else if (c.kind==2) std::fill(dec.begin(), dec.end(), 0.5f);
        else if (c.kind==3) std::fill(dec.begin(), dec.end(), 1.0f);
        setInput(g_join, "encoder_out", e, 512*4);
        setInput(g_join, "decoder_out", dec.data(), 512*4);
        Qnn_ErrorHandle_t st = g_qnn.graphExecute(g_join.graph,
            g_join.inTensors.data(), g_join.inTensors.size(),
            g_join.outTensors.data(), g_join.outTensors.size(), nullptr, nullptr);
        float* logit = outFloat(g_join, "logit");
        int best=0; float bv=logit?logit[0]:0;
        if (logit) for(int k=1;k<6254;++k) if(logit[k]>bv){bv=logit[k];best=k;}
        snprintf(b2, sizeof(b2), "%s ret=%d logit0=%.2f top=%d(%.2f) dec0=%.3f\n", c.name, (int)st,
                 logit?logit[0]:-9999, best, bv, dec[0]);
        out += b2;
    }
    return env->NewStringUTF(out.c_str());
}

// Diagnostic: dump first chunk encoder_out (16*512 floats).
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_dumpEncOut(JNIEnv* env, jclass) {
    jfloatArray arr = env->NewFloatArray((jsize)g_savedEncOut.size());
    if (arr) env->SetFloatArrayRegion(arr, 0, (jsize)g_savedEncOut.size(), g_savedEncOut.data());
    return arr;
}

// Diagnostic: enable/disable external fbank override. Pass 71*80 floats; empty disables.
extern "C" JNIEXPORT void JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_setExtFbank(JNIEnv* env, jclass, jfloatArray jFb) {
    if (jFb == nullptr) { g_useExtFbank = false; return; }
    jsize n = env->GetArrayLength(jFb);
    g_extFbank.assign(n, 0.0f);
    env->GetFloatArrayRegion(jFb, 0, n, g_extFbank.data());
    g_useExtFbank = (n == 71 * 80);
}

// Diagnostic: feed an externally supplied encoder_out frame + decoder_out to joiner.
extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_testJoinerExt(JNIEnv* env, jclass,
        jfloatArray jEnc, jfloatArray jDec) {
    if (!g_inited) return env->NewStringUTF("not initialized");
    jsize ne = env->GetArrayLength(jEnc), nd = env->GetArrayLength(jDec);
    std::vector<float> enc(512,0), dec(512,0);
    env->GetFloatArrayRegion(jEnc, 0, std::min(ne,(jsize)512), enc.data());
    env->GetFloatArrayRegion(jDec, 0, std::min(nd,(jsize)512), dec.data());
    setInput(g_join, "encoder_out", enc.data(), 512*4);
    setInput(g_join, "decoder_out", dec.data(), 512*4);
    auto oit = g_join.outIdx.find("logit");
    if (oit == g_join.outIdx.end()) return env->NewStringUTF("no logit output");
    Qnn_Tensor_t& ot = g_join.outTensors[oit->second];
    ot.v1.clientBuf.data = g_join.outData[oit->second].data();
    ot.v1.clientBuf.dataSize = g_join.outData[oit->second].size();
    auto st = g_qnn.graphExecute(g_join.graph, g_join.inTensors.data(), g_join.inTensors.size(),
                                  g_join.outTensors.data(), g_join.outTensors.size(), nullptr, nullptr);
    float* logit = outFloatBound(g_join, "logit");
    std::string out = "ret=" + std::to_string((int)st);
    if (logit) {
        int best=0; float bv=logit[0];
        for(int k=1;k<6254;++k) if(logit[k]>bv){bv=logit[k];best=k;}
        char b[128]; snprintf(b,sizeof(b)," logit0=%.2f top=%d(%.2f) l1=%.2f l2=%.2f",
                              logit[0],best,bv,logit[1],logit[2]);
        out += b;
    }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_flush(JNIEnv* env, jclass) {
    if (!g_inited) return env->NewStringUTF("ERROR not initialized");
    std::string text = tokensToText(g_emissions);
    std::string ids, times;
    for (size_t k = 0; k < g_emissions.size(); ++k) {
        ids += std::to_string(g_emissions[k]) + ",";
        char tb[32]; snprintf(tb, sizeof(tb), "%.2f,", g_emissionTimes[k]);
        times += tb;
    }
    g_emissions.clear();
    g_emissionTimes.clear();
    g_blankCount = 0;
    std::string r = "{\"text\":\"" + jsonEscape(text) + "\",\"ids\":\"" + ids + "\",\"times\":\"" + times + "\"}";
    return env->NewStringUTF(r.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_reset(JNIEnv* env, jclass) {
    initCache(g_cache);
    resetDecode();
    if (g_inited) runDecoder();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_idea2realSoft_NPUAgent_QnnStreamJni_close(JNIEnv* env, jclass) {
    if (!g_inited) return env->NewStringUTF("not initialized");
    auto freeModel = [&](Model& m) {
        if (m.ctx) { g_qnn.contextFree(m.ctx, nullptr); m.ctx = nullptr; }
    };
    freeModel(g_enc); freeModel(g_dec); freeModel(g_join);
    if (g_device) { g_qnn.deviceFree(g_device); g_device = nullptr; }
    if (g_backend) { g_qnn.backendFree(g_backend); g_backend = nullptr; }
    g_inited = false;
    return env->NewStringUTF("closed");
}
