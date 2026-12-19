package com.idea2realSoft.NPUAgent

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Unified ASR entry point: try Qualcomm NPU (QNN) first, fall back to CPU whisper.cpp.
 *
 * QNN path uses a prebuilt SM8850 context binary (SenseVoice zh+en) and is ~100x faster.
 * It is only available on Snapdragon 8 Elite / SM8850-class devices with the model installed
 * under /sdcard/NPUAgent/models/qnn_sensevoice/. Any failure (no model, wrong chip, init or
 * decode error) transparently falls back to the existing CPU whisper.cpp ASR so recording
 * and transcription never break.
 */
internal object AsrEngine {
    private const val TAG = "NPUAgent-AsrEngine"

    // mode: 0 = CPU only, 1 = Vulkan (GPU), 2 = NPU-first with CPU fallback (default)
    @Volatile
    private var mode = 2

    /**
     * Backend that will actually be used. In NPU mode we only report "qnn" when the SoC has a
     * matching model + skel; otherwise be honest that the CPU fallback will run (no false "qnn").
     */
    fun backend(context: android.content.Context? = null): String = when (mode) {
        2 -> if (context != null && QnnAsr.isReady(context)) "qnn" else if (context == null && QnnAsr.isSupported()) "qnn" else "cpu"
        1 -> "vulkan"
        else -> "cpu"
    }

    fun setMode(m: Int) { mode = m.coerceIn(0, 2) }

    fun progress(): Int {
        // While a QNN job is running, report its progress; otherwise whisper's.
        val q = QnnAsr.progress()
        return if (q >= 0) q else WhisperAsr.progress()
    }

    /**
     * Transcribe a recording WAV and write the .txt beside it. Returns JSON with ok/text/
     * backend/txt_path/elapsed_ms. Caller runs this off the main thread.
     */
    @Synchronized
    fun transcribeToTxt(context: Context, wavUri: String): String {
        val tStart = System.currentTimeMillis()
        val qnnReady = mode == 2 && QnnAsr.isReady(context)
        DiagnosticLog.log("ASR", "start wav=$wavUri mode=$mode qnnReady=$qnnReady "
            + "soc=${QnnPlatform.socModel()} htp=${QnnPlatform.htpArch()}")
        if (qnnReady) {
            QnnAsr.resetProgress()
            val tInit = System.currentTimeMillis()
            val init = JSONObject(QnnAsr.init(context, "sensevoice"))
            DiagnosticLog.log("ASR", "qnn init ok=${init.optBoolean("ok")} "
                + "init_ms=${init.optLong("init_ms", System.currentTimeMillis() - tInit)} "
                + "model_dir=${init.optString("model_dir")} cached=${init.optBoolean("cached")} "
                + "error=${init.optString("error")}")
            if (init.optBoolean("ok", false)) {
                // Resolve the WAV to a filesystem path the native code can read.
                val wavPath = resolveWavPath(context, wavUri)
                if (wavPath != null) {
                    val q = JSONObject(QnnAsr.transcribeLong(wavPath))
                    if (q.optBoolean("ok", false)) {
                        val text = q.optString("text", "")
                        val txtPath = writeTxt(context, wavUri, text)
                        DiagnosticLog.log("ASR", "DONE backend=qnn total_ms=${System.currentTimeMillis() - tStart} "
                            + "decode_ms=${q.optLong("elapsed_ms", 0)} chunks=${q.optInt("chunks", 0)} "
                            + "text_len=${text.length}")
                        return JSONObject()
                            .put("ok", true)
                            .put("text", text)
                            .put("backend", "qnn")
                            .put("model", q.optString("model", "sensevoice"))
                            .put("chunks", q.optInt("chunks", 0))
                            .put("txt_path", txtPath)
                            .put("elapsed_ms", q.optLong("elapsed_ms", 0))
                            .toString()
                    }
                    Log.w(TAG, "QNN decode failed, falling back to CPU: ${q.optString("error")}")
                    DiagnosticLog.log("ASR", "qnn decode FAILED -> CPU fallback: ${q.optString("error")}")
                } else {
                    Log.w(TAG, "QNN: cannot resolve WAV path, falling back to CPU")
                    DiagnosticLog.log("ASR", "qnn WAV path unresolved -> CPU fallback")
                }
            } else {
                Log.w(TAG, "QNN init failed, falling back to CPU: ${init.optString("error")}")
                DiagnosticLog.log("ASR", "qnn init FAILED -> CPU fallback: ${init.optString("error")}")
            }
        } else {
            DiagnosticLog.log("ASR", "qnn NOT ready (mode=$mode) -> CPU fallback; "
                + "model_ready=${QnnAsr.isReady(context)}")
        }
        // CPU / Vulkan whisper.cpp fallback
        QnnAsr.resetProgress()
        val r = JSONObject(WhisperAsr.transcribeToTxt(context, wavUri))
        DiagnosticLog.log("ASR", "DONE backend=${r.optString("backend", "cpu")} "
            + "total_ms=${System.currentTimeMillis() - tStart} ok=${r.optBoolean("ok")} "
            + "elapsed_ms=${r.optLong("elapsed_ms", 0)} error=${r.optString("error")}")
        return r.toString()
    }

    /** Copy a SAF/file WAV into app-private files and return a native filesystem path. */
    private fun resolveWavPath(context: Context, wavUri: String): String? {
        val rec = Recordings.RecFile.resolve(context, wavUri) ?: return null
        val tmp = File(context.filesDir, "asr_tmp").apply { mkdirs() }
        val out = File(tmp, "qnn_input.wav")
        return try {
            rec.openInput(context)?.use { input ->
                java.io.FileOutputStream(out).use { input.copyTo(it) }
            } ?: return null
            out.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "copy WAV failed: ${e.message}")
            null
        }
    }

    /** Write transcript to a .txt beside the WAV via the unified store; return display path. */
    private fun writeTxt(context: Context, wavUri: String, text: String): String {
        val wavName = Recordings.RecFile.resolve(context, wavUri)?.name
            ?.ifBlank { "Rec_unknown.wav" } ?: "Rec_unknown.wav"
        val txtName = wavName.removeSuffix(".wav") + ".txt"
        return try {
            val target = Recordings.createForWrite(context, txtName, "text/plain")
                ?: throw IllegalStateException("无法创建结果文件")
            target.openOutput(context)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            target.displayPath
        } catch (e: Exception) {
            Log.w(TAG, "write txt failed: ${e.message}")
            ""
        }
    }
}
