package com.idea2realSoft.NPUAgent

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Diagnostic: run the direct QNN C API streaming ASR on a local 16k mono PCM16 WAV.
 * adb shell am start -n com.idea2realSoft.NPUAgent/.QnnAsrSelfTestActivity \
 *   --es wav /sdcard/NPUAgent/models/qnn/test.wav
 */
class QnnAsrSelfTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "QNN streaming ASR self-test running..."
            textSize = 12f
            setPadding(16, 16, 16, 16)
        }
        setContentView(tv)

        val wavPath = intent.getStringExtra("wav") ?: File(filesDir, "zipformer/test.wav").absolutePath
        val libDir = applicationInfo.nativeLibraryDir
        val modelSub = intent.getStringExtra("model") ?: "zipformer"
        val modelDir = File(filesDir, modelSub).absolutePath

        Thread({
            val sb = StringBuilder("=== QNN STREAMING ASR SELFTEST ===\n")
            try {
                sb.append("libDir=$libDir\nmodelDir=$modelDir\nwav=$wavPath\n")
                var t0 = System.currentTimeMillis()
                sb.append(QnnStreamJni.init(libDir, modelDir)).append('\n')
                sb.append("init_ms=${System.currentTimeMillis() - t0}\n")

                val pcm = readWavMono16k(wavPath)
                sb.append("wav_samples=${pcm.size} dur=${"%.2f".format(pcm.size / 16000.0)}s\n")

                // dump first chunk fbank for A/B comparison
                val firstChunk = FloatArray(71 * 160)
                for (j in firstChunk.indices) if (j < pcm.size) firstChunk[j] = pcm[j]
                val fbankDump = QnnStreamJni.getFbank(firstChunk, 71)
                try {
                    File(filesDir, "qnn_fbank_dump.txt").writeText(fbankDump)
                } catch (_: Exception) {}
                sb.append("fbank_dump saved (${fbankDump.length} chars)\n")

                QnnStreamJni.setExtFbank(null) // use built-in fbank

                t0 = System.currentTimeMillis()
                val chunk = 71 * 160
                var i = 0
                var chunks = 0
                while (i < pcm.size) {
                    val n = Math.min(chunk, pcm.size - i)
                    val buf = FloatArray(chunk)
                    for (j in 0 until n) buf[j] = pcm[i + j]
                    val r = QnnStreamJni.feed(buf)
                    i += n
                    chunks++
                    sb.append("chunk$chunks $r\n")
                }
                sb.append("decode_ms=${System.currentTimeMillis() - t0} chunks=$chunks\n")
                try {
                    val encDump = QnnStreamJni.dumpEncOut()
                    File(filesDir, "npu_enc_out.csv").writeText(
                        encDump.joinToString(",") { "%.6f".format(it) })
                    sb.append("npu_enc_out dump=${encDump.size} floats\n")
                } catch (e: Exception) { sb.append("dumpEncOut ERR ${e.message}\n") }
                // Feed CPU-reference encoder_out/dec_out into device joiner to isolate joiner correctness
                sb.append("--- testJoinerExt (CPU reference) ---\n")
                try {
                    val parseVec = { path: String ->
                        File(filesDir, path).readText().trim().split(Regex("[,\\s]+")).filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
                    }
                    val decArr = parseVec("cpu_dec.csv")
                    val all = parseVec("cpu_enc_chunk4.csv")
                    sb.append("decArr=${decArr.size} encArr=${all.size}\n")
                    for (ri in 0 until minOf(8, all.size / 512)) {
                        val encArr = FloatArray(512) { all[ri * 512 + it] }
                        sb.append("cpuFrame$ri ${QnnStreamJni.testJoinerExt(encArr, decArr)}\n")
                    }
                } catch (e: Exception) { sb.append("testJoinerExt ERR ${e.message}\n") }
                // Same joiner, but fed the NPU encoder_out frames captured from feed().
                sb.append("--- testJoinerExt (NPU encoder frames) ---\n")
                try {
                    val parseVec = { path: String ->
                        File(filesDir, path).readText().trim().split(Regex("[,\\s]+")).filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
                    }
                    val decArr = parseVec("cpu_dec.csv")
                    val all = parseVec("npu_enc_out.csv")
                    sb.append("npuEncArr=${all.size}\n")
                    for (ri in 0 until minOf(16, all.size / 512)) {
                        val encArr = FloatArray(512) { all[ri * 512 + it] }
                        sb.append("npuFrame$ri ${QnnStreamJni.testJoinerExt(encArr, decArr)}\n")
                        val s = FloatArray(512) { encArr[it] * 0.25f }
                        sb.append("npuFrameS$ri(0.25) ${QnnStreamJni.testJoinerExt(s, decArr)}\n")
                    }
                } catch (e: Exception) { sb.append("testJoinerExt NPU ERR ${e.message}\n") }
                sb.append("flush=${QnnStreamJni.flush()}\n")
                sb.append(QnnStreamJni.close()).append('\n')
            } catch (t: Throwable) {
                sb.append("EXCEPTION: ${t.javaClass.name}: ${t.message}\n")
                sb.append(t.stackTrace.joinToString("\n"))
            }
            android.util.Log.i("NPUAgent-QnnAsrTest", sb.toString())
            try {
                File(filesDir, "qnn_asr_selftest.txt").writeText(sb.toString())
            } catch (_: Exception) {}
            Handler(Looper.getMainLooper()).post { tv.text = sb.toString() }
        }, "qnn-asr-selftest").apply { isDaemon = true }.start()
    }

    /** Minimal WAV reader: supports PCM16 (fmt code 1), mono or stereo, resamples to 16k mono. */
    private fun readWavMono16k(path: String): FloatArray {
        RandomAccessFile(path, "r").use { f ->
            val riff = ByteArray(12); f.read(riff)
            var rate = 16000; var channels = 1; var bits = 16; var dataLen = 0
            while (f.filePointer < f.length()) {
                val id = ByteArray(4)
                if (f.read(id) < 4) break
                val sz = Integer.reverseBytes(f.readInt())
                if (String(id) == "fmt ") {
                    val fmt = ByteArray(sz); f.read(fmt)
                    channels = ByteBuffer.wrap(fmt, 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                    rate = ByteBuffer.wrap(fmt, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    bits = ByteBuffer.wrap(fmt, 14, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                } else if (String(id) == "data") {
                    dataLen = sz
                    break
                } else {
                    f.seek(f.filePointer + sz)
                }
            }
            val bytesPerSample = bits / 8
            val totalSamples = dataLen / bytesPerSample
            val raw = ByteArray(dataLen); f.read(raw)
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val out = ArrayList<Float>(totalSamples / channels)
            for (i in 0 until totalSamples) {
                val v = if (bits == 16) bb.short.toInt() / 32768f
                        else if (bits == 32) bb.int / 2147483648f
                        else (bb.get().toInt() and 0xff) / 128f - 1f
                if (channels == 1) out.add(v)
                else if (i % channels == 0) out.add(v) // naive: take first channel
            }
            // assume 16k already; simple decimate/interpolate if not
            if (rate == 16000) return out.map { it }.toFloatArray()
            val ratio = rate / 16000.0
            val nOut = (out.size / ratio).toInt()
            return FloatArray(nOut) { k -> out[(k * ratio).toInt().coerceAtMost(out.size - 1)] }
        }
    }
}
