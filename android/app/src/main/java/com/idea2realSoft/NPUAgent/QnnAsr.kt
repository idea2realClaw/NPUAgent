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
 * NPU ASR via sherpa-onnx QNN context binaries on Qualcomm HTP (Snapdragon 8 Elite / SM8850).
 *
 * This is the practical Android equivalent of the Windows MeetingRecording qai_appbuilder
 * approach: qai_appbuilder ships Windows ARM64 .dll/.pyd and cannot run on Android, but
 * sherpa-onnx publishes prebuilt QNN context binary models (`model.bin`) for SM8850 plus a
 * QNN-enabled JNI library. CPU whisper.cpp remains the fallback.
 *
 * Two model families are supported (each 30s / fixed window):
 *  - "sensevoice": zh+en+ja+ko+yue, simplified-Chinese output (preferred)
 *  - "zipformer" : zh-only, smaller/faster fallback
 * Model files live in /sdcard/NPUAgent/models/qnn[_sensevoice]/ so they don't bloat the APK.
 * QNN runtime .so libs (libQnnHtp*.so / libQnnSystem.so) ship in jniLibs/arm64-v8a.
 */
internal object QnnAsr {
    private const val TAG = "NPUAgent-QnnAsr"
    const val MODEL_DIR_NAME = "qnn"
    const val SENSEVOICE_DIR_NAME = "qnn_sensevoice"
    private const val MODEL_BIN = "model.bin"
    private const val TOKENS = "tokens.txt"

    private var recognizer: OfflineRecognizer? = null
    private var initError = ""
    private var initKey = ""
    @Volatile
    private var initialized = false
    @Volatile
    private var progressValue = -1

    /** Overall transcription progress 0..100 for the in-flight job, -1 when idle. */
    fun progress(): Int = progressValue

    fun isSupported(): Boolean = try {
        Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")
        true
    } catch (e: Throwable) {
        Log.w(TAG, "sherpa-onnx classes missing: ${e.message}")
        false
    }

    /** Resolve model files for a variant into an app-private filesystem dir (QNN needs a real path). */
    private fun modelDirFor(context: Context, variant: String): File? {
        val sub = if (variant == "sensevoice") SENSEVOICE_DIR_NAME else MODEL_DIR_NAME
        val local = File(context.filesDir, "qnn_model_$sub").apply { mkdirs() }
        val localBin = File(local, MODEL_BIN)
        val localTok = File(local, TOKENS)
        // Prefer literal path (all-files access / adb push); else copy from SAF tree.
        val direct = ExternalStorage.directChild(context, "models")
        if (direct != null) {
            val d = File(direct, sub)
            if (File(d, MODEL_BIN).exists() && File(d, TOKENS).exists()) return d
        }
        val root = ExternalStorage.root(context) ?: return null
        val dir = root.findFile("models")?.takeIf { it.isDirectory } ?: return null
        val qdir = dir.findFile(sub)?.takeIf { it.isDirectory } ?: return null
        for ((name, dst) in listOf(MODEL_BIN to localBin, TOKENS to localTok)) {
            val doc = qdir.findFile(name) ?: return null
            if (!dst.exists() || dst.length() != doc.length()) {
                context.contentResolver.openInputStream(doc.uri)?.use { input ->
                    FileOutputStream(dst).use { out -> input.copyTo(out) }
                } ?: return null
            }
        }
        return local
    }

    @Synchronized
    fun init(context: Context, variant: String = "sensevoice"): String {
        if (initialized && recognizer != null && initKey == variant) {
            return JSONObject().put("ok", true).put("backend", "qnn").put("model", variant)
                .put("cached", true).toString()
        }
        if (!isSupported()) {
            initError = "sherpa-onnx QNN 库未打包"
            return JSONObject().put("ok", false).put("error", initError).toString()
        }
        val modelDir = modelDirFor(context, variant)
            ?: return JSONObject().put("ok", false).put("model", variant)
                .put("error", "QNN 模型未找到：请将 model.bin 与 tokens.txt 放到 /sdcard/NPUAgent/models/" +
                    if (variant == "sensevoice") SENSEVOICE_DIR_NAME else MODEL_DIR_NAME).toString()

        return try {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            OfflineRecognizer.prependAdspLibraryPath(nativeDir)
            Log.i(TAG, "ADSP_LIBRARY_PATH += $nativeDir")

            val qnn = QnnConfig(
                backendLib = "libQnnHtp.so",
                systemLib = "libQnnSystem.so",
                contextBinary = File(modelDir, MODEL_BIN).absolutePath,
                htpPerfMode = true,
            )
            val modelConfig = if (variant == "sensevoice") {
                OfflineModelConfig(
                    provider = "qnn",
                    senseVoice = OfflineSenseVoiceModelConfig(model = "", qnnConfig = qnn),
                    tokens = File(modelDir, TOKENS).absolutePath,
                    debug = true,
                )
            } else {
                OfflineModelConfig(
                    provider = "qnn",
                    zipformerCtc = OfflineZipformerCtcModelConfig(model = "", qnnConfig = qnn),
                    tokens = File(modelDir, TOKENS).absolutePath,
                    debug = true,
                )
            }
            val config = OfflineRecognizerConfig(modelConfig = modelConfig)
            val t0 = System.currentTimeMillis()
            val newRec = OfflineRecognizer(null, config)
            // Release the previous recognizer when switching variants.
            try { recognizer?.release() } catch (_: Throwable) { }
            recognizer = newRec
            initialized = true
            initKey = variant
            initError = ""
            Log.i(TAG, "QNN recognizer created in ${System.currentTimeMillis() - t0} ms (model=$variant)")
            JSONObject().put("ok", true).put("backend", "qnn").put("model", variant)
                .put("init_ms", System.currentTimeMillis() - t0).toString()
        } catch (e: Throwable) {
            initError = "QNN 初始化失败：${e.message}"
            Log.w(TAG, initError, e)
            JSONObject().put("ok", false).put("model", variant).put("error", initError).toString()
        }
    }

    /** Decode a 16k mono WAV file to text. Call init() first. */
    @Synchronized
    fun transcribe(wavPath: String): String {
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
                .put("elapsed_ms", System.currentTimeMillis() - t0).toString()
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
        val rec = recognizer
        if (rec == null) {
            return JSONObject().put("ok", false).put("error", initError.ifBlank { "QNN 未初始化" }).toString()
        }
        val windowSec = if (initKey == "sensevoice") 30 else 5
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
            val sb = StringBuilder()
            val t0 = System.currentTimeMillis()
            var i = 0
            var pos = 0
            while (pos < total) {
                val end = minOf(pos + windowSamples, total)
                val chunk = samples.copyOfRange(pos, end)
                val stream = rec.createStream()
                stream.acceptWaveform(chunk, 16000)
                rec.decode(stream)
                val t = rec.getResult(stream).text.trim()
                stream.release()
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty() && !sb.endsWith('。') && !sb.endsWith('.') &&
                        !sb.endsWith('！') && !sb.endsWith('?') && !sb.endsWith('？') && !sb.endsWith('!')) sb.append(' ')
                    sb.append(t)
                }
                i++
                progressValue = minOf(99, i * 100 / chunks)
                if (end >= total) break
                pos += step
            }
            progressValue = 100
            val text = sb.toString()
            Log.i(TAG, "QNN transcribeLong done: ${total} samples, $chunks chunks, ${System.currentTimeMillis() - t0} ms")
            JSONObject().put("ok", true).put("text", text).put("backend", "qnn").put("model", initKey)
                .put("chunks", chunks).put("elapsed_ms", System.currentTimeMillis() - t0).toString()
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
