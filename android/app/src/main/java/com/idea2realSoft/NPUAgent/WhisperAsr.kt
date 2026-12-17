package com.idea2realSoft.NPUAgent

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device speech recognition via whisper.cpp (ggml Vulkan backend on Adreno GPU).
 * JNI lives in libwhisper_asr.so (built from third_party/whisper.cpp). The WAV produced by
 * AudioRecorder is transcribed and the text is saved to Rec_YYYY_MM_DD_N.txt next to it.
 */
internal object WhisperAsr {
    private const val TAG = "NPUAgent-Asr"
    private const val RECORD_DIR = "recording"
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
    fun transcribeToTxt(context: Context, wavUri: String): String {
        if (!loaded) return result(false, error = "whisper ASR 库未加载")
        if (wavUri.isBlank()) return result(false, error = "没有可识别的录音文件")
        val app = context.applicationContext
        val doc = try {
            DocumentFile.fromSingleUri(app, Uri.parse(wavUri))
        } catch (_: Exception) { null }
        if (doc == null || !doc.exists()) return result(false, error = "录音文件不存在")
        val wavName = doc.name ?: "Rec_unknown.wav"

        // Native filesystem path for JNI: SAF Uris are content:// and cannot be fopen()'d.
        // Copy the WAV into app-private filesDir (whisper runs in the main process, which can read it).
        val tmp = java.io.File(app.filesDir, "asr_tmp").apply { mkdirs() }
        val wavTmp = java.io.File(tmp, "asr_input.wav")
        try {
            app.contentResolver.openInputStream(doc.uri)?.use { input ->
                java.io.FileOutputStream(wavTmp).use { out -> input.copyTo(out) }
            } ?: return result(false, error = "无法读取录音文件")
        } catch (e: Exception) {
            return result(false, error = "复制录音失败：${e.message}")
        }

        // Cache the model in app-private filesDir so repeated transcriptions don't recopy 500MB.
        val modelTmp = java.io.File(app.filesDir, MODEL_NAME)
        val modelsDir = ExternalStorage.root(app)?.let { it.findFile("models")?.takeIf { d -> d.isDirectory } }
        val modelDoc = modelsDir?.findFile(MODEL_NAME)
        val expectedSize = modelDoc?.length() ?: -1L
        if (modelDoc == null || !modelDoc.exists()) {
            return result(false, error = "模型 $MODEL_NAME 未找到（应放在 /sdcard/NPUAgent/models/）")
        }
        if (!modelTmp.exists() || modelTmp.length() != expectedSize) {
            Log.i(TAG, "copying ASR model to private storage ($expectedSize bytes)…")
            try {
                app.contentResolver.openInputStream(modelDoc.uri)?.use { input ->
                    java.io.FileOutputStream(modelTmp).use { out -> input.copyTo(out) }
                } ?: return result(false, error = "无法读取 ASR 模型")
            } catch (e: Exception) {
                return result(false, error = "复制 ASR 模型失败：${e.message}")
            }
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
            val root = ExternalStorage.root(app) ?: throw IllegalStateException("工作目录未授权")
            val recDir = root.findFile(RECORD_DIR)?.takeIf { it.isDirectory }
                ?: root.createDirectory(RECORD_DIR)
                ?: throw IllegalStateException("无法创建 recording 目录")
            val txtDoc = recDir.findFile(txtName) ?: recDir.createFile("application/octet-stream", txtName)
            app.contentResolver.openOutputStream(txtDoc!!.uri, "wt")?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            txtPath = "${ExternalStorage.DISPLAY_PATH}/$RECORD_DIR/$txtName"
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
