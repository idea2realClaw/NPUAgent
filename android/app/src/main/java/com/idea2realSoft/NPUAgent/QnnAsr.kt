package com.idea2realSoft.NPUAgent

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * NPU ASR via sherpa-onnx QNN context binaries on Qualcomm HTP.
 *
 * A QNN `model.bin` is SoC- and QNN-SDK-specific, so the model directory is selected from the
 * detected SoC by [QnnPlatform] (e.g. `qnn_sensevoice_SM8750/` for a Snapdragon 8 Elite). The
 * legacy shared directory (`qnn_sensevoice/`) remains as a compatibility fallback. All HTP
 * skel/stub variants ship in jniLibs and are resolved by the QNN runtime via ADSP_LIBRARY_PATH.
 * CPU whisper.cpp remains the fallback for any failure.
 */
internal object QnnAsr {
    private const val TAG = "NPUAgent-QnnAsr"
    /** File-based SenseVoice ASR is permanently disabled in this build. */
    private const val FILE_ASR_DISABLED = true
    private fun disabledResult(): String = JSONObject()
        .put("ok", false)
        .put("disabled", true)
        .put("backend", "zipformer_stream")
        .put("error", "SenseVoice 文件 ASR 已禁用：本版本仅使用 ZipFormer 实时识别")
        .toString()
    const val MODEL_DIR_NAME = "qnn"
    const val SENSEVOICE_DIR_NAME = "qnn_sensevoice"
    private const val MODEL_BIN = "model.bin"
    private const val TOKENS = "tokens.txt"

    private data class ResolvedModel(val dir: File, val name: String, val chipSpecific: Boolean)

    private var recognizer: OfflineRecognizer? = null
    private var initError = ""
    private var initKey = ""
    @Volatile
    private var initialized = false
    @Volatile
    private var progressValue = -1

    /** Overall transcription progress 0..100 for the in-flight job, -1 when idle. */
    fun progress(): Int = progressValue

    /** True when the sherpa-onnx QNN classes were packaged (chip/model are checked separately). */
    fun isSupported(): Boolean = try {
        Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")
        true
    } catch (e: Throwable) {
        Log.w(TAG, "sherpa-onnx classes missing: ${e.message}")
        false
    }

    /** True when classes + this SoC's skel/stub + the matching model are all present. */
    fun isReady(context: Context, variant: String = "sensevoice"): Boolean {
        if (!isSupported()) return false
        if (!QnnPlatform.isSupportedSoc()) {
            Log.w(TAG, "SoC ${QnnPlatform.socModel()} has no matching QNN model; will use CPU")
            return false
        }
        if (!QnnPlatform.skelReady(context)) {
            Log.w(TAG, "HTP ${QnnPlatform.htpArch()} skel/stub missing; will use CPU")
            return false
        }
        return hasModel(context, variant)
    }

    /** Lightweight model presence check (no file copying) for status reporting. */
    private fun hasModel(context: Context, variant: String): Boolean {
        val direct = ExternalStorage.directChild(context, "models")
        for (sub in QnnPlatform.modelDirCandidates(variant)) {
            if (direct != null) {
                val d = File(direct, sub)
                if (File(d, MODEL_BIN).exists() && File(d, TOKENS).exists()) return true
            }
            // App-private copy from a previous SAF resolution.
            val local = File(context.filesDir, "qnn_model_$sub")
            if (File(local, MODEL_BIN).exists() && File(local, TOKENS).exists()) return true
            val root = ExternalStorage.root(context) ?: continue
            val dir = root.findFile("models")?.takeIf { it.isDirectory } ?: continue
            val qdir = dir.findFile(sub)?.takeIf { it.isDirectory } ?: continue
            if (qdir.findFile(MODEL_BIN)?.exists() == true && qdir.findFile(TOKENS)?.exists() == true) return true
        }
        return false
    }

    /** Resolve model files into a filesystem path QNN can mmap, trying the SoC dir first. */
    private fun resolveModel(context: Context, variant: String): ResolvedModel? {
        val direct = ExternalStorage.directChild(context, "models")
        for (sub in QnnPlatform.modelDirCandidates(variant)) {
            if (direct != null) {
                val d = File(direct, sub)
                if (File(d, MODEL_BIN).exists() && File(d, TOKENS).exists()) {
                    return ResolvedModel(d, sub, sub != QnnPlatform.legacyName(variant))
                }
            }
            val local = File(context.filesDir, "qnn_model_$sub").apply { mkdirs() }
            val localBin = File(local, MODEL_BIN)
            val localTok = File(local, TOKENS)
            if (localBin.exists() && localTok.exists()) {
                return ResolvedModel(local, sub, sub != QnnPlatform.legacyName(variant))
            }
            val root = ExternalStorage.root(context) ?: continue
            val dir = root.findFile("models")?.takeIf { it.isDirectory } ?: continue
            val qdir = dir.findFile(sub)?.takeIf { it.isDirectory } ?: continue
            val binDoc = qdir.findFile(MODEL_BIN) ?: continue
            val tokDoc = qdir.findFile(TOKENS) ?: continue
            var copied = true
            for ((doc, dst) in listOf(binDoc to localBin, tokDoc to localTok)) {
                if (!dst.exists() || dst.length() != doc.length()) {
                    context.contentResolver.openInputStream(doc.uri)?.use { input ->
                        FileOutputStream(dst).use { out -> input.copyTo(out) }
                    } ?: run { copied = false; break }
                }
            }
            if (copied) return ResolvedModel(local, sub, sub != QnnPlatform.legacyName(variant))
        }
        return null
    }

    @Synchronized
    fun init(context: Context, variant: String = "sensevoice"): String {
        if (FILE_ASR_DISABLED) return disabledResult()
        val soc = QnnPlatform.socModel()
        val key = "$variant|$soc|${QnnPlatform.htpArch(soc)}"
        if (initialized && recognizer != null && initKey == key) {
            return JSONObject().put("ok", true).put("backend", "qnn").put("model", variant)
                .put("soc", soc).put("htp_arch", QnnPlatform.htpArch(soc)).put("cached", true).toString()
        }
        if (!isSupported()) {
            initError = "sherpa-onnx QNN 库未打包"
            return JSONObject().put("ok", false).put("error", initError).toString()
        }
        if (!QnnPlatform.isSupportedSoc(soc)) {
            initError = "芯片 $soc 暂无匹配的 QNN 模型"
            return JSONObject().put("ok", false).put("soc", soc).put("error", initError)
                .put("download", QnnPlatform.downloadUrl(variant, soc)).toString()
        }
        if (!QnnPlatform.skelReady(context, soc)) {
            initError = "芯片 $soc 的 HTP ${QnnPlatform.htpArch(soc)} skel/stub 未打包"
            return JSONObject().put("ok", false).put("soc", soc).put("error", initError).toString()
        }
        val resolved = resolveModel(context, variant)
            ?: return JSONObject().put("ok", false).put("model", variant).put("soc", soc)
                .put("htp_arch", QnnPlatform.htpArch(soc))
                .put("expected_dir", QnnPlatform.modelDirName(variant, soc))
                .put("download", QnnPlatform.downloadUrl(variant, soc))
                .put("error", "QNN 模型未找到：请将 model.bin 与 tokens.txt 放到 /sdcard/NPUAgent/models/" +
                    QnnPlatform.modelDirName(variant, soc) + "（或兼容目录 " +
                    QnnPlatform.legacyName(variant) + "）").toString()

        return try {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            OfflineRecognizer.prependAdspLibraryPath(nativeDir)
            Log.i(TAG, "ADSP_LIBRARY_PATH += $nativeDir (soc=$soc htp=${QnnPlatform.htpArch(soc)})")

            val qnn = QnnConfig(
                backendLib = "libQnnHtp.so",
                systemLib = "libQnnSystem.so",
                contextBinary = File(resolved.dir, MODEL_BIN).absolutePath,
                htpPerfMode = true,
            )
            val modelConfig = if (variant == "sensevoice") {
                OfflineModelConfig(
                    provider = "qnn",
                    senseVoice = OfflineSenseVoiceModelConfig(model = "", qnnConfig = qnn),
                    tokens = File(resolved.dir, TOKENS).absolutePath,
                    debug = true,
                )
            } else {
                OfflineModelConfig(
                    provider = "qnn",
                    zipformerCtc = OfflineZipformerCtcModelConfig(model = "", qnnConfig = qnn),
                    tokens = File(resolved.dir, TOKENS).absolutePath,
                    debug = true,
                )
            }
            val config = OfflineRecognizerConfig(modelConfig = modelConfig)
            val t0 = System.currentTimeMillis()
            val newRec = OfflineRecognizer(null, config)
            try { recognizer?.release() } catch (_: Throwable) { }
            recognizer = newRec
            initialized = true
            initKey = key
            initError = ""
            Log.i(TAG, "QNN recognizer created in ${System.currentTimeMillis() - t0} ms " +
                "(model=$variant soc=$soc htp=${QnnPlatform.htpArch(soc)} dir=${resolved.name}" +
                " chipSpecific=${resolved.chipSpecific})")
            JSONObject().put("ok", true).put("backend", "qnn").put("model", variant)
                .put("soc", soc).put("htp_arch", QnnPlatform.htpArch(soc))
                .put("model_dir", resolved.name).put("chip_specific", resolved.chipSpecific)
                .put("init_ms", System.currentTimeMillis() - t0).toString()
        } catch (e: Throwable) {
            initError = "QNN 初始化失败（${QnnPlatform.htpArch(soc)} / ${resolved.name}）：${e.message}"
            Log.w(TAG, initError, e)
            JSONObject().put("ok", false).put("model", variant).put("soc", soc)
                .put("model_dir", resolved.name).put("error", initError).toString()
        }
    }

    /** Full platform + model + init status for the UI / CPUASR status action. */
    fun statusJson(context: Context, variant: String = "sensevoice"): JSONObject {
        val st = QnnPlatform.statusJson(context)
        return st.put("classes_ready", isSupported())
            .put("model_ready", hasModel(context, variant))
            .put("ready", isReady(context, variant))
            .put("initialized", initialized && recognizer != null)
            .put("last_error", initError)
    }

    /** Decode a 16k mono WAV file to text. Call init() first. */
    @Synchronized
    fun transcribe(wavPath: String): String {
        if (FILE_ASR_DISABLED) return disabledResult()
        val rec = recognizer
        if (rec == null) {
            return JSONObject().put("ok", false).put("error", initError.ifBlank { "QNN 未初始化" }).toString()
        }
        return try {
            val samples = readWavMono16k(File(wavPath))
            if (samples.isEmpty()) return JSONObject().put("ok", false).put("error", "WAV 无有效采样").toString()
            var maxAbs = 0f
            for (s in samples) if (kotlin.math.abs(s) > maxAbs) maxAbs = kotlin.math.abs(s)
            Log.i(TAG, "wav samples=${samples.size} maxAbs=$maxAbs model=$initKey")
            val stream = rec.createStream()
            // Second arg is SAMPLE RATE (16000), not sample count.
            stream.acceptWaveform(samples, 16000)
            val t0 = System.currentTimeMillis()
            rec.decode(stream)
            val text = rec.getResult(stream).text
            stream.release()
            JSONObject().put("ok", true).put("text", text).put("backend", "qnn").put("model", initKey)
                .put("soc", QnnPlatform.socModel()).put("elapsed_ms", System.currentTimeMillis() - t0).toString()
        } catch (e: Throwable) {
            Log.w(TAG, "QNN transcribe failed: ${e.message}", e)
            JSONObject().put("ok", false).put("error", "QNN 识别失败：${e.message}").toString()
        }
    }

    /**
     * Decode a long WAV by splitting into the model's fixed window with a small overlap.
     * QNN context binaries have a fixed input length (30s sensevoice / 5s zipformer); audio
     * longer than that is truncated by sherpa-onnx, so we chunk and concatenate to cover
     * full meeting-length recordings. Progress is reported 0..100 via [progress].
     */
    @Synchronized
    fun transcribeLong(wavPath: String): String {
        if (FILE_ASR_DISABLED) return disabledResult()
        val rec = recognizer
        if (rec == null) {
            return JSONObject().put("ok", false).put("error", initError.ifBlank { "QNN 未初始化" }).toString()
        }
        val windowSec = if (initKey.startsWith("sensevoice")) 30 else 5
        val windowSamples = windowSec * 16000
        // 0.4s overlap avoids cutting words at boundaries; ignore a tiny tail.
        val overlap = (0.4 * 16000).toInt()
        val step = windowSamples - overlap
        return try {
            val samples = readWavMono16k(File(wavPath))
            if (samples.isEmpty()) return JSONObject().put("ok", false).put("error", "WAV 无有效采样").toString()
            progressValue = 0
            val total = samples.size
            val chunks = maxOf(1, ((total - overlap + step - 1) / step))
            DiagnosticLog.log("ASR-QNN", "transcribeLong: audio_sec=${(total / 16000.0).toInt()} "
                + "window=${windowSec}s overlap=0.4s step=${step / 16000.0}s chunks=$chunks "
                + "model=$initKey")
            val sb = StringBuilder()
            val t0 = System.currentTimeMillis()
            var i = 0
            var pos = 0
            var prevDecodeMs = 0L
            while (pos < total) {
                val end = minOf(pos + windowSamples, total)
                val chunk = samples.copyOfRange(pos, end)
                val stream = rec.createStream()
                stream.acceptWaveform(chunk, 16000)
                val tc = System.currentTimeMillis()
                rec.decode(stream)
                val decodeMs = System.currentTimeMillis() - tc
                val t = rec.getResult(stream).text.trim()
                stream.release()
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty() && !sb.endsWith('。') && !sb.endsWith('.') &&
                        !sb.endsWith('！') && !sb.endsWith('?') && !sb.endsWith('？') && !sb.endsWith('!')) sb.append(' ')
                    sb.append(t)
                }
                i++
                DiagnosticLog.log("ASR-QNN", "  chunk#$i/${chunks} pos=${pos / 16000.0}s..${end / 16000.0}s "
                    + "decode_ms=$decodeMs delta_ms=${decodeMs - prevDecodeMs} text_len=${t.length}")
                prevDecodeMs = decodeMs
                progressValue = minOf(99, i * 100 / chunks)
                if (end >= total) break
                pos += step
            }
            progressValue = 100
            val text = sb.toString()
            Log.i(TAG, "QNN transcribeLong done: ${total} samples, $chunks chunks, ${System.currentTimeMillis() - t0} ms")
            DiagnosticLog.log("ASR-QNN", "transcribeLong DONE: chunks=$chunks total_decode_ms=${System.currentTimeMillis() - t0}")
            JSONObject().put("ok", true).put("text", text).put("backend", "qnn").put("model", initKey)
                .put("soc", QnnPlatform.socModel()).put("chunks", chunks)
                .put("elapsed_ms", System.currentTimeMillis() - t0).toString()
        } catch (e: Throwable) {
            progressValue = -1
            Log.w(TAG, "QNN transcribeLong failed: ${e.message}", e)
            JSONObject().put("ok", false).put("error", "QNN 长音频识别失败：${e.message}").toString()
        }
    }

    fun resetProgress() { progressValue = -1 }

    /** Minimal 16k mono WAV reader (PCM16 / PCM32). */
    private fun readWavMono16k(file: File): FloatArray {
        val bytes = file.readBytes()
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF") return FloatArray(0)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var off = 12
        var channels = 1
        var bits = 16
        var dataOff = 44
        var dataLen = bytes.size - 44
        while (off + 8 <= bytes.size) {
            val id = String(bytes, off, 4)
            val len = bb.getInt(off + 4)
            if (id == "fmt ") {
                channels = bb.getShort(off + 10).toInt()
                bits = bb.getShort(off + 22).toInt()
            } else if (id == "data") {
                dataOff = off + 8
                dataLen = len
                break
            }
            off += 8 + len + (len and 1)
        }
        val n = (dataLen / (bits / 8)).coerceAtLeast(0)
        val out = FloatArray(n)
        when (bits) {
            16 -> for (i in 0 until n) {
                var v = bb.getShort(dataOff + i * 2).toInt()
                if (channels > 1) v = (v + bb.getShort(dataOff + i * channels * 2 + 2)) / 2
                out[i] = v / 32768f
            }
            32 -> for (i in 0 until n) {
                var v = bb.getFloat(dataOff + i * 4)
                if (channels > 1) v = (v + bb.getFloat(dataOff + i * 4 + 4)) / 2f
                out[i] = v
            }
            else -> return FloatArray(0)
        }
        return out
    }
}
