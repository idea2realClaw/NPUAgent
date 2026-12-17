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

    // CPU is the default backend. The bundled ggml Vulkan backend produces garbage/looping
    // multi-language text on Adreno GPUs with subgroupSize=128 (warptile WM>BM bug,
    // llama.cpp#25734) for medium/large matmul tiles — exactly our ggml-medium-q5_0 model.
    // The CPU backend is correct on the same model. GPU remains an explicit opt-in so users
    // can re-enable it once the upstream ggml fix is picked up. See docs/WHISPER_ASR.md.
    @Volatile
    private var useGpu = false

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

    fun isAvailable(): Boolean = loaded

    /** Current inference backend: "cpu" (default, correct) or "vulkan" (opt-in, may be buggy on Adreno). */
    fun backend(): String = if (useGpu) "vulkan" else "cpu"

    /** Opt into the Vulkan GPU backend. False = CPU (recommended). */
    fun setUseGpu(enabled: Boolean) {
        useGpu = enabled
        Log.i(TAG, "ASR backend set to ${backend()}")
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
            transcribe(wavTmp.absolutePath, modelPath, 6, useGpu)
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
