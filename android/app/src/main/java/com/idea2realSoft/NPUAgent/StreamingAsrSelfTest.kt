package com.idea2realSoft.NPUAgent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal streaming ASR self-test via adb broadcast (diagnostic only).
 *
 *   adb shell am broadcast -a com.idea2realSoft.NPUAgent.STREAM_SELFTEST \
 *       --es wav /sdcard/NPUAgent/models/qnn/test.wav
 *
 * Result written to /sdcard/qnn_stream_selftest.txt and logcat tag NPUAgent-StreamASR.
 * Uses the official Qualcomm Zipformer QNN context binaries (3 .bin separated by commas)
 * with sherpa-onnx OnlineRecognizer (provider=qnn). No changes to the normal recording/ASR flow.
 */
class StreamingAsrSelfTest : BroadcastReceiver() {
    companion object {
        private const val TAG = "NPUAgent-StreamASR"
        private const val MODEL_DIR = "/sdcard/NPUAgent/models/zipformer_streaming"
        private const val OUT = "/sdcard/qnn_stream_selftest.txt"
    private const val OUT_PRIVATE = "qnn_stream_selftest.txt"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK = 11360 // 71 * 160 = 0.71 s, one encoder call
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Run synchronously: BroadcastReceiver background threads can be killed as soon as
        // onReceive returns on OEM ROMs. This is a diagnostic path only, so a blocking call is fine.
        run(context.applicationContext, intent)
    }

    private fun run(app: Context, intent: Intent) {
        appContext = app
        val sb = StringBuilder("=== STREAMING QNN ASR SELFTEST ===\n")
        fun log(s: String) {
            sb.append(s).append('\n')
            Log.i(TAG, s)
            flush(sb)
        }
        var recognizer: OnlineRecognizer? = null
        var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
        try {
            var wav = intent.getStringExtra("wav") ?: ""
            // adb --es paths can be rewritten by the host shell (e.g. Git Bash turns
            // /sdcard/... into C:/...). Fall back to a known on-device WAV if invalid.
            if (wav.isEmpty() || !File(wav).exists()) {
                wav = "/sdcard/NPUAgent/models/qnn/test.wav"
                if (!File(wav).exists()) wav = "/sdcard/NPUAgent/recording/Rec_2026_12_17_25.wav"
            }
            log("wav=$wav exists=${File(wav).exists()}")
            for (f in listOf("encoder.bin", "decoder.bin", "joiner.bin", "tokens.txt")) {
                val p = "$MODEL_DIR/$f"
                log("asset $f exists=${File(p).exists()} size=${if (File(p).exists()) File(p).length() else 0}")
            }
            val nativeDir = app.applicationInfo.nativeLibraryDir
            OnlineRecognizer.prependAdspLibraryPath(nativeDir)
            log("ADSP_LIBRARY_PATH += $nativeDir")
            log("soc=${QnnPlatform.socModel()} htp=${QnnPlatform.htpArch()}")

            // Prefer app-private filesDir (faster, avoids /sdcard FUSE mmap issues).
            val privateDir = File(app.filesDir, "zipformer_streaming")
            val modelDir = if (File(privateDir, "encoder.bin").exists()) privateDir.absolutePath else MODEL_DIR
            log("modelDir=$modelDir")
            val qnn = QnnConfig(
                backendLib = "libQnnHtp.so",
                systemLib = "libQnnSystem.so",
                contextBinary = "$modelDir/encoder.bin,$modelDir/decoder.bin,$modelDir/joiner.bin",
                htpPerfMode = true,
            )
            val modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "", decoder = "", joiner = "", qnnConfig = qnn,
                ),
                tokens = "$modelDir/tokens.txt",
                numThreads = 1,
                debug = true,
                provider = "qnn",
            )
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = modelConfig,
                enableEndpoint = true,
                decodingMethod = "greedy_search",
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(
                        mustContainNonSilence = true,
                        minTrailingSilence = 1.2f,
                        minUtteranceLength = 0f,
                    ),
                    rule2 = EndpointRule(
                        mustContainNonSilence = false,
                        minTrailingSilence = 2.4f,
                        minUtteranceLength = 0f,
                    ),
                    rule3 = EndpointRule(
                        mustContainNonSilence = false,
                        minTrailingSilence = 0f,
                        minUtteranceLength = 20f,
                    ),
                ),
            )
            val tInit = System.currentTimeMillis()
            recognizer = OnlineRecognizer(null, config)
            log("OnlineRecognizer init OK init_ms=${System.currentTimeMillis() - tInit}")

            val samples = readWavMono16k(File(wav))
            log("wav samples=${samples.size} sec=${"%.2f".format(samples.size / SAMPLE_RATE.toFloat())}")
            stream = recognizer!!.createStream("")
            var pos = 0
            var idx = 0
            var lastText = ""
            var firstTokenMs = -1L
            val tStart = System.currentTimeMillis()
            while (pos < samples.size) {
                val end = minOf(pos + CHUNK, samples.size)
                val chunk = samples.copyOfRange(pos, end)
                val tc = System.currentTimeMillis()
                stream!!.acceptWaveform(chunk, SAMPLE_RATE)
                while (recognizer!!.isReady(stream)) {
                    recognizer!!.decode(stream)
                }
                val decodeMs = System.currentTimeMillis() - tc
                val result = recognizer!!.getResult(stream)
                val text = result.text.trim()
                if (text.isNotEmpty() && text != lastText) {
                    if (firstTokenMs < 0) firstTokenMs = System.currentTimeMillis() - tStart
                    lastText = text
                }
                idx++
                if (idx <= 3 || idx % 5 == 0 || end >= samples.size) {
                    log("chunk#$idx ${"%.2f".format(pos / SAMPLE_RATE.toFloat())}s..${"%.2f".format(end / SAMPLE_RATE.toFloat())}s decode_ms=$decodeMs text_len=${text.length} text=${text.take(80)}")
                }
                if (recognizer!!.isEndpoint(stream)) {
                    log("endpoint at ${"%.2f".format(end / SAMPLE_RATE.toFloat())}s text=${text.take(120)}")
                    recognizer!!.reset(stream)
                }
                pos = end
            }
            stream!!.inputFinished()
            while (recognizer!!.isReady(stream)) {
                recognizer!!.decode(stream)
            }
            val finalText = recognizer!!.getResult(stream).text.trim()
            log("DONE total_ms=${System.currentTimeMillis() - tStart} first_token_ms=$firstTokenMs chunks=$idx")
            log("FINAL_TEXT=$finalText")
        } catch (e: Throwable) {
            log("FATAL ${e.javaClass.name}: ${e.message}")
            log(e.stackTraceToString().take(2000))
        } finally {
            try { stream?.release() } catch (_: Throwable) { }
            try { recognizer?.release() } catch (_: Throwable) { }
            log("=== END ===")
        }
    }

    private var appContext: Context? = null

    private fun flush(sb: StringBuilder) {
        // Write to app-private filesDir first (always works), then best-effort to /sdcard.
        try {
            appContext?.let { ctx ->
                FileOutputStream(File(ctx.filesDir, OUT_PRIVATE), false).use {
                    it.write(sb.toString().toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Exception) { }
        try {
            FileOutputStream(OUT, false).use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
        } catch (_: Exception) { }
    }

    /** Minimal 16k mono WAV reader (PCM16 / PCM32), same as QnnAsr. */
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
