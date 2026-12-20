package com.idea2realSoft.NPUAgent

import android.content.Context
import org.json.JSONObject

/**
 * File-based post-hoc ASR is DISABLED in this build.
 *
 * The only recognition path is [ZipformerNpuStreamAsr], which consumes the live 16 kHz mono
 * PCM stream while recording and appends every finalized segment to Rec_*.txt immediately.
 * SenseVoice (QNN) and whisper.cpp (CPU) must NEVER run on a recorded file again:
 *   - they were slow (minutes on CPU) and required SoC-specific context binaries;
 *   - they could overwrite the live transcript produced by the streaming ZipFormer path.
 *
 * The methods below are kept only so existing JS bridges keep compiling. Every entry point
 * returns an explicit "disabled" result and never touches QnnAsr or WhisperAsr.
 */
internal object AsrEngine {
    private const val DISABLED_MSG =
        "文件 ASR 已禁用：本版本仅使用 ZipFormer 实时识别（录音过程中完成），不再对录音文件做二次识别"

    /** Reported backend is always the live ZipFormer stream, never QNN SenseVoice / whisper. */
    fun backend(context: android.content.Context? = null): String = "zipformer_stream"

    /** No-op: there is no backend to switch while file ASR is disabled. */
    fun setMode(m: Int) { }

    /** No progress job exists because no file ASR job is ever started. */
    fun progress(): Int = -1

    /**
     * Hard-disabled entry point. Callers must use [ZipformerNpuStreamAsr] instead.
     * Returns a well-formed JSON failure so the UI can show a clear message.
     */
    @Synchronized
    fun transcribeToTxt(context: Context, wavUri: String): String = JSONObject()
        .put("ok", false)
        .put("disabled", true)
        .put("backend", "zipformer_stream")
        .put("error", DISABLED_MSG)
        .toString()
}
