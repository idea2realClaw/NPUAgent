package com.idea2realSoft.NPUAgent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Real-time Zipformer NPU ASR following the MeetingRecording model:
 * the capture loop feeds one continuous 16 kHz mono PCM stream into this
 * manager; no WAV file is needed for recognition. Audio is consumed in
 * 71*160-sample (0.71 s) encoder chunks, with a small VAD used only to
 * segment completed utterances.
 *
 * The native side uses the Qualcomm QNN C API directly (qnn_stream_jni.cpp)
 * with the official Zipformer QNN context binaries, bypassing sherpa-onnx's
 * [1,80,T] layout assumption.
 */
internal object ZipformerNpuStreamAsr {
    private const val TAG = "NPUAgent-ZipStreamAsr"
    private const val CHUNK_SAMPLES = 71 * 160
    private const val SILENCE_FRAMES = 20  // 20 consecutive blank joiner frames (~0.8 s) close a segment
    private const val MAX_SEG_TOKENS = 60   // hard cap per segment, same as the reference implementation

    @Volatile private var active = false
    @Volatile private var partial = ""
    @Volatile private var chunks = 0
    @Volatile private var lastError = ""
    @Volatile private var lastResult: JSONObject? = null
    @Volatile private var modelDirName = ""
    // Live transcript sink: created once at start(), each finalized segment is
    // appended immediately so a killed/crashed app never loses what was said.
    @Volatile private var liveFile: Recordings.RecFile? = null
    @Volatile private var liveApp: Context? = null

    private val chunk = FloatArray(CHUNK_SAMPLES)
    private var chunkPos = 0
    private val finalLines = StringBuilder()

    private var onPartial: ((String) -> Unit)? = null
    private var onFinal: ((String, Float) -> Unit)? = null

    fun isActive(): Boolean = active

    /**
     * Lightweight availability check for the UI: true when the bundled ZipFormer model is
     * present (staged in filesDir or still in assets). Does not bootstrap the model here.
     */
    fun isAvailable(context: Context): Boolean {
        if (isModelDir(File(context.filesDir, "zipformer"))) return true
        val assets = context.assets.list("zipformer")?.toSet().orEmpty()
        return modelFiles.all { it in assets }
    }

    /** True when a live txt sink is active (segments are appended as they finalize). */
    fun hasLiveTranscript(): Boolean = liveFile != null && liveApp != null

    private val modelFiles = listOf("encoder.bin", "decoder.bin", "joiner.bin", "tokens.txt")
    // v0.2.10: the bundled model is the AI Hub *float* SM8750 context binary. The earlier
    // "mixed" (quantized) build clamped joiner logits to [0, ~157]; blank is id 0, so every
    // token whose true logit is negative (most of them in this model) was decoded as blank.
    // A new marker name makes an upgraded install drop the staged mixed files and re-stage.
    private const val BUNDLED_MARKER = "sm8750-float.marker"

    private fun isModelDir(dir: File): Boolean =
        modelFiles.all { File(dir, it).exists() && File(dir, it).length() > 0 }

    /** Resolve a locally installed Zipformer QNN context-binary model directory. */
    private fun resolveModelDir(context: Context): File? {
        // First-run bootstrap: the SM8750 (V79) ZipFormer model is bundled in assets.
        // Native QNN cannot fopen a path inside the APK, so stage it into app-private
        // storage once. The marker forces a refresh when the bundled model changes
        // (X-Elite / SM8850 -> SM8750 mixed -> SM8750 float) — otherwise stale files would
        // keep being loaded.
        val bundledDir = File(context.filesDir, "zipformer")
        val assetNames = context.assets.list("zipformer")?.toSet().orEmpty()
        if (BUNDLED_MARKER in assetNames) {
            val expected = try {
                context.assets.open("zipformer/$BUNDLED_MARKER").bufferedReader().use { it.readText().trim() }
            } catch (_: Throwable) { "" }
            val staged = try { File(bundledDir, BUNDLED_MARKER).readText().trim() } catch (_: Throwable) { "" }
            if (staged != expected) {
                DiagnosticLog.log(TAG, "bundled model changed; removing stale staged model")
                modelFiles.forEach { File(bundledDir, it).delete() }
            }
        }
        if (!isModelDir(bundledDir)) {
            try {
                if (modelFiles.all { it in assetNames }) {
                    bundledDir.mkdirs()
                    // test.wav is optional but bundled so the self-test activity
                    // works on a fresh install without pushing a file via adb.
                    for (name in modelFiles + listOf("test.wav", BUNDLED_MARKER)) {
                        if (name !in assetNames) continue
                        val dst = File(bundledDir, name)
                        if (!dst.exists() || dst.length() == 0L) {
                            context.assets.open("zipformer/$name").use { input ->
                                dst.outputStream().use { out -> input.copyTo(out) }
                            }
                        }
                    }
                    if (isModelDir(bundledDir)) {
                        DiagnosticLog.log(TAG, "staged bundled SM8750 float model to ${bundledDir.absolutePath}")
                    }
                }
            } catch (t: Throwable) {
                DiagnosticLog.log(TAG, "stage bundled model failed: ${t.message}")
            }
        }

        // The bundled SM8750 (V79) float context binaries are the only supported
        // ZipFormer models in this build. Keep the bundled dir first.
        val privateDirs = listOf(
            File(context.filesDir, "zipformer"),
            File(context.filesDir, "zipformer_xelite"),
            File(context.filesDir, "zipformer_mixed"),
            File(context.filesDir, "zipformer_streaming")
        )
        for (dir in privateDirs) if (isModelDir(dir)) return dir

        // Native QNN mmap cannot reliably read /sdcard FUSE paths, so mirror a
        // shared-storage model into app-private files once.
        val shared = listOf(
            File("/sdcard/NPUAgent/models/zipformer"),
            File("/sdcard/NPUAgent/models/zipformer_mixed"),
            File("/sdcard/NPUAgent/models/zipformer_streaming")
        ).firstOrNull { isModelDir(it) } ?: return null
        val target = File(context.filesDir, shared.name).apply { mkdirs() }
        return try {
            for (name in modelFiles) {
                val dst = File(target, name)
                val src = File(shared, name)
                if (!dst.exists() || dst.length() != src.length()) {
                    src.inputStream().use { input -> dst.outputStream().use { input.copyTo(it) } }
                }
            }
            if (isModelDir(target)) target else null
        } catch (t: Throwable) {
            DiagnosticLog.log("ASR-QNN", "mirror model failed: ${t.message}")
            null
        }
    }

    @Synchronized
    fun start(context: Context, partialCb: ((String) -> Unit)? = null,
              finalCb: ((String, Float) -> Unit)? = null,
              transcriptName: String? = null): String {
        if (active) return JSONObject().put("ok", true).put("already", true).toString()
        lastError = ""
        lastResult = null
        liveFile = null
        liveApp = null
        val dir = resolveModelDir(context)
            ?: return JSONObject().put("ok", false)
                .put("error", "未找到 Zipformer NPU 模型（APK 内置 assets/zipformer 或 /sdcard/NPUAgent/models/zipformer）").toString()
        return try {
            val init = QnnStreamJni.init(context.applicationInfo.nativeLibraryDir, dir.absolutePath)
            if (init.contains("ERROR") || init.startsWith("not initialized")) {
                lastError = init
                return JSONObject().put("ok", false).put("error", init).toString()
            }
            QnnStreamJni.reset()
            chunkPos = 0
            chunks = 0
            partial = ""
            finalLines.setLength(0)
            modelDirName = dir.name
            onPartial = partialCb
            onFinal = finalCb
            // Create the live transcript once (truncate). Each finalized segment
            // is appended below, so text survives an app kill mid-recording.
            if (!transcriptName.isNullOrBlank()) {
                try {
                    liveFile = Recordings.createForWrite(context.applicationContext, transcriptName, "text/plain")
                    liveApp = context.applicationContext
                    DiagnosticLog.log("ASR-QNN", "live transcript created: $transcriptName")
                } catch (t: Throwable) {
                    DiagnosticLog.log("ASR-QNN", "live transcript create failed: ${t.message}")
                    liveFile = null
                    liveApp = null
                }
            }
            active = true
            DiagnosticLog.log("ASR-QNN", "stream start dir=${dir.absolutePath} init=${init.take(200)}")
            JSONObject().put("ok", true).put("backend", "qnn_zipformer")
                .put("model_dir", modelDirName).put("init", init.take(400)).toString()
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            DiagnosticLog.log("ASR-QNN", "stream start FAILED: $lastError")
            JSONObject().put("ok", false).put("error", lastError).toString()
        }
    }

    /** Feed PCM16 samples from the recorder loop. Never blocks on disk I/O. */
    fun feedPcm16(samples: ShortArray, length: Int) {
        if (!active) return
        var i = 0
        while (i < length) {
            chunk[chunkPos++] = samples[i].toFloat() / 32768f
            i++
            if (chunkPos == CHUNK_SAMPLES) {
                feedChunk()
                chunkPos = 0
            }
        }
    }

    private fun feedChunk() {
        try {
            val raw = QnnStreamJni.feed(chunk)
            val obj = JSONObject(raw)
            chunks++
            val text = obj.optString("partial", "").trim()
            if (text != partial) {
                partial = text
                onPartial?.invoke(partial)
            }
            val rms = chunk.fold(0f) { acc, v -> acc + v * v }
            val chunkRms = kotlin.math.sqrt(rms / chunk.size)
            // Per-chunk diagnostic: token count + the compact joiner probe for the first
            // chunks and every 10th chunk. Healthy sign: tokens keep growing on speech.
            if (chunks <= 3 || chunks % 10 == 0) {
                val diag = obj.optString("logits", "")
                val rmsTxt = String.format("%.4f", chunkRms)
                DiagnosticLog.log("ASR-QNN", "chunk#$chunks tokens=${obj.optInt("tokens")} " +
                    "blank=${obj.optInt("blank")} rms=$rmsTxt diag=$diag")
            }
            // Endpointing follows the reference implementation (MeetingRecording/npu_worker.py):
            // close a segment when the MODEL emits SILENCE_FRAMES consecutive blank frames
            // (~0.8 s), or when a segment reaches MAX_SEG_TOKENS. The old RMS rule (< 0.0005)
            // never fired on a phone whose mic noise floor sits at ~0.0014 (v0.2.8 log), so a
            // long take produced no segment until stop().
            val blankRun = obj.optInt("blank")   // consecutive blank frames since the last token
            if (partial.isNotEmpty() && (blankRun >= SILENCE_FRAMES || obj.optInt("tokens") >= MAX_SEG_TOKENS)) {
                emitSegment()
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            DiagnosticLog.log("ASR-QNN", "stream feed ERROR: $lastError")
        }
    }

    private fun emitSegment() {
        try {
            val raw = QnnStreamJni.flush()
            val obj = JSONObject(raw)
            val text = obj.optString("text", "").trim()
            val times = obj.optString("times", "").split(',').mapNotNull { it.toFloatOrNull() }
            val start = times.firstOrNull() ?: 0f
            if (text.isNotEmpty()) {
                val line = "[" + String.format("%.2f", start) + "s] " + text + "\n"
                finalLines.append(line)
                appendLiveLine(line)
                onFinal?.invoke(text, start)
                DiagnosticLog.log("ASR-QNN", "segment ${String.format("%.2f", start)}s $text")
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
        } finally {
            partial = ""
            onPartial?.invoke("")
        }
    }

    /** Append one finalized segment to the live txt immediately (no truncation). */
    private fun appendLiveLine(line: String) {
        val f = liveFile ?: return
        val app = liveApp ?: return
        try {
            // openOutput(truncate=false): "wa" for SAF, append mode for private File.
            f.openOutput(app, truncate = false)?.use { out ->
                out.write(line.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (t: Throwable) {
            DiagnosticLog.log("ASR-QNN", "live append failed: ${t.message}")
        }
    }

    @Synchronized
    fun finish(): String {
        if (!active) return finalLines.toString()
        try {
            if (chunkPos > 0) {
                val tail = chunk.copyOf()
                for (i in chunkPos until tail.size) tail[i] = 0f
                QnnStreamJni.feed(tail)
                chunks++
            }
            if (partial.isNotEmpty()) emitSegment()
            else emitSegment()
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
        } finally {
            try { QnnStreamJni.close() } catch (_: Throwable) { }
            active = false
            val text = finalLines.toString()
            lastResult = JSONObject()
                .put("ok", text.isNotBlank())
                .put("text", text.trim())
                .put("backend", "qnn_zipformer")
                .put("model", modelDirName)
                .put("chunks", chunks)
                .put("error", lastError)
            onPartial = null
            onFinal = null
            return text
        }
    }

    /** Consume the result once so the file-based ASR path does not overwrite the .txt. */
    @Synchronized
    fun takeLastResult(): JSONObject? {
        val r = lastResult ?: return null
        lastResult = null
        return r
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("active", active)
        .put("backend", "qnn_zipformer")
        .put("model_dir", modelDirName)
        .put("partial", partial)
        .put("chunks", chunks)
        .put("error", lastError)

    fun textJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("partial", partial)
        .put("final", finalLines.toString())
        .put("chunks", chunks)
}
