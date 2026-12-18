package com.idea2realSoft.NPUAgent

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * On-device speech recognition via whisper.cpp (ggml Vulkan backend on Adreno GPU).
 * JNI lives in libwhisper_asr.so (built from third_party/whisper.cpp). The WAV produced by
 * AudioRecorder is transcribed and the text is saved to Rec_YYYY_MM_DD_N.txt next to it.
 */
internal object WhisperAsr {
    private const val TAG = "NPUAgent-Asr"
    private const val MODEL_NAME = "ggml-medium-q5_0.bin"
    private var loaded = false

    // Backend mode: 0 = CPU, 1 = Vulkan GPU (buggy on Adreno medium-q5_0), 2 = NPU/HTP (experimental).
    // Default is CPU. NPU/HTP was validated on-device (SM8850): ggml-hexagon loads HTP0, whisper's
    // scheduler picks it up, but ggml_backend_sched_alloc_graph() aborts — whisper medium's KV cache
    // (self 50 MB + cross 151 MB) far exceeds HTP's 8 MB VTCM, so the graph cannot be split onto the
    // DSP (SIGABRT). Mode 2 is kept only for experimentation; do NOT use it as default.
    // See docs/WHISPER_ASR.md.
    @Volatile
    private var backendMode = 0

    init {
        try {
            System.loadLibrary("whisper_asr")
            loaded = true
        } catch (e: Throwable) {
            Log.w(TAG, "libwhisper_asr load failed: ${e.message}")
        }
    }

    private external fun transcribe(
        wavPath: String, modelPath: String, nThreads: Int, useGpu: Boolean
    ): String

    /** Select inference backend at runtime: 0=CPU, 1=Vulkan, 2=NPU-first (default). */
    private external fun setBackendModeNative(mode: Int)

    /** Give native the APK native-lib dir so FastRPC can locate the HTP DSP skels. */
    private external fun setNativeLibDir(dir: String)

    /** Overall transcription progress 0..100, or -1 when idle. Backed by an atomic in the .so. */
    private external fun asrProgress(): Int

    fun progress(): Int = if (loaded) try { asrProgress() } catch (_: Throwable) { -1 } else -1

    fun isAvailable(): Boolean = loaded

    /** Current inference backend label: "cpu" (default) / "npu" (experimental) / "vulkan". */
    fun backend(): String = when (backendMode) {
        1 -> "vulkan"
        2 -> "npu"
        else -> "cpu"
    }

    /** Select the ASR backend at runtime. 0=CPU, 1=Vulkan, 2=NPU-first (default). */
    fun setBackendMode(mode: Int) {
        val m = mode.coerceIn(0, 2)
        backendMode = m
        if (loaded) try { setBackendModeNative(m) } catch (_: Throwable) { }
        Log.i(TAG, "ASR backend set to ${backend()} (mode=$m)")
    }

    /** Kept for the existing JS bridge (asrBackend/setUseGpu): true enables Vulkan. */
    fun setUseGpu(enabled: Boolean) {
        setBackendMode(if (enabled) 1 else 0)
    }

    /**
     * Transcribes a WAV from the SAF tree and writes the transcript to a .txt beside it.
     * @param wavUri SAF Uri string of the WAV (from AudioRecorder.latestWav()).
     * @return JSON with ok/text/error/elapsed_ms/txt_path.
     */
    @Synchronized
    fun transcribeToTxt(context: Context, wavUri: String): String {
        if (!loaded) return result(false, error = "whisper ASR 库未加载")
        if (wavUri.isBlank()) return result(false, error = "没有可识别的录音文件，请先录一段")
        val app = context.applicationContext
        // Provide the native-lib dir for HTP skel loading (FastRPC). Safe to set every call.
        if (backendMode == 2) try { setNativeLibDir(app.applicationInfo.nativeLibraryDir) } catch (_: Throwable) { }
        // Resolve through the unified store so both SAF (content://) and the app-private
        // fallback (file://) recordings work. A blank/missing handle is the only "no file" case.
        val rec = Recordings.RecFile.resolve(app, wavUri)
            ?: return result(false, error = "录音文件不存在：$wavUri")
        val wavName = rec.name.ifBlank { "Rec_unknown.wav" }

        // Native filesystem path for JNI: SAF Uris are content:// and cannot be fopen()'d.
        // Copy the WAV into app-private filesDir (whisper runs in the main process, which can read it).
        val tmp = java.io.File(app.filesDir, "asr_tmp").apply { mkdirs() }
        val wavTmp = java.io.File(tmp, "asr_input.wav")
        try {
            rec.openInput(app)?.use { input ->
                java.io.FileOutputStream(wavTmp).use { out -> input.copyTo(out) }
            } ?: return result(false, error = "无法读取录音文件")
        } catch (e: Exception) {
            return result(false, error = "复制录音失败：${e.message}")
        }

        // Cache the model in app-private filesDir so repeated transcriptions don't recopy 500MB.
        // Two ways to reach /sdcard/NPUAgent/models/: the SAF tree grant (primary), or the literal
        // path when the user granted "All files access" (common after adb push).
        val modelTmp = File(app.filesDir, MODEL_NAME)
        val modelsDir = ExternalStorage.root(app)?.let { it.findFile("models")?.takeIf { d -> d.isDirectory } }
        val modelDoc = modelsDir?.findFile(MODEL_NAME)?.takeIf { it.exists() }
        val directModel = if (modelDoc == null) {
            ExternalStorage.directChild(app, "models")?.let { File(it, MODEL_NAME) }?.takeIf { it.exists() }
        } else null
        if (modelDoc == null && directModel == null) {
            return result(false, error = "模型 $MODEL_NAME 未找到：请授权 /sdcard/NPUAgent 工作目录，或开启“所有文件访问”")
        }
        val expectedSize = modelDoc?.length() ?: directModel?.length() ?: -1L
        val source: InputStream = try {
            if (modelDoc != null) app.contentResolver.openInputStream(modelDoc.uri)
            else FileInputStream(directModel!!)
        } catch (e: Exception) {
            Log.w(TAG, "open ASR model failed: ${e.message}")
            null
        } ?: return result(false, error = "无法读取 ASR 模型（工作目录授权失效或所有文件访问未生效）")
        try {
            if (!modelTmp.exists() || modelTmp.length() != expectedSize) {
                Log.i(TAG, "copying ASR model to private storage ($expectedSize bytes)…")
                source.use { input ->
                    FileOutputStream(modelTmp).use { out -> input.copyTo(out) }
                }
            }
        } catch (e: Exception) {
            return result(false, error = "复制 ASR 模型失败：${e.message}")
        } finally {
            try { source.close() } catch (_: Exception) { }
        }
        val modelPath = modelTmp.absolutePath

        val raw = try {
            transcribe(wavTmp.absolutePath, modelPath, 6, backendMode == 1)
        } catch (e: Throwable) {
            Log.w(TAG, "JNI transcribe failed: ${e.message}")
            return result(false, error = "识别失败：${e.message}")
        }
        val json = try { JSONObject(raw) } catch (_: Exception) {
            return result(false, error = "识别返回格式错误")
        }
        if (!json.optBoolean("ok", false)) {
            return result(false, error = json.optString("error", "识别失败"), backend = json.optString("backend", backend()))
        }
        val text = json.optString("text", "")

        // Derive txt name from the WAV name: Rec_YYYY_MM_DD_N.wav -> Rec_YYYY_MM_DD_N.txt
        val txtName = wavName.removeSuffix(".wav") + ".txt"
        var txtPath = ""
        try {
            val txtTarget = Recordings.createForWrite(app, txtName, "text/plain")
                ?: throw IllegalStateException("无法创建识别结果文件")
            txtTarget.openOutput(app)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            txtPath = txtTarget.displayPath
        } catch (e: Exception) {
            Log.w(TAG, "write txt failed: ${e.message}")
        }

        // Clean temp WAV; keep the cached model in filesDir for the next transcription.
        try { wavTmp.delete() } catch (_: Exception) { }
        return JSONObject()
            .put("ok", true)
            .put("file", wavName)
            .put("text", text)
            .put("txt_path", txtPath)
            .put("elapsed_ms", json.optLong("elapsed_ms", 0))
            .put("segments", json.optInt("segments", 0))
            .put("backend", json.optString("backend", backend()))
            .toString()
    }

    private fun result(ok: Boolean, error: String? = null, backend: String = "cpu"): String =
        JSONObject().put("ok", ok).put("error", error ?: "").put("backend", backend).toString()
}
