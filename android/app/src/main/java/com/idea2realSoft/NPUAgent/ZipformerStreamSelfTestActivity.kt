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
 * adb-triggered end-to-end check of the integrated streaming manager:
 *   adb shell am start -n com.idea2realSoft.NPUAgent/.ZipformerStreamSelfTestActivity \
 *       --es wav /data/user/0/com.idea2realSoft.NPUAgent/files/zipformer_mixed/test.wav
 * Result: /sdcard/zipformer_stream_selftest.txt and app-private copy.
 */
class ZipformerStreamSelfTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "Zipformer streaming ASR self-test running..."
            textSize = 13f
            setPadding(20, 20, 20, 20)
        }
        setContentView(tv)
        val wav = intent.getStringExtra("wav")
            ?: File(filesDir, "zipformer/test.wav").absolutePath
        Thread({
            val sb = StringBuilder("=== ZIPFORMER STREAM SELFTEST ===\n")
            try {
                sb.append("wav=$wav exists=${File(wav).exists()}\n")
                sb.append("start=${ZipformerNpuStreamAsr.start(applicationContext)}\n")
                val pcm = readWavMono16k(wav)
                sb.append("samples=${pcm.size} sec=${"%.2f".format(pcm.size / 16000.0)}\n")
                val start = System.currentTimeMillis()
                ZipformerNpuStreamAsr.feedPcm16(pcm, pcm.size)
                val text = ZipformerNpuStreamAsr.finish()
                sb.append("elapsed_ms=${System.currentTimeMillis() - start}\n")
                sb.append("TEXT:\n$text\n")
            } catch (t: Throwable) {
                sb.append("EXCEPTION ${t.javaClass.name}: ${t.message}\n")
                sb.append(t.stackTraceToString().take(1500))
            }
            try {
                File(filesDir, "zipformer_stream_selftest.txt").writeText(sb.toString())
                File("/sdcard/zipformer_stream_selftest.txt").writeText(sb.toString())
            } catch (_: Exception) { }
            android.util.Log.i("NPUAgent-ZipStreamTest", sb.toString())
            Handler(Looper.getMainLooper()).post { tv.text = sb.toString() }
        }, "zipformer-stream-selftest").apply { isDaemon = true }.start()
    }

    private fun readWavMono16k(path: String): ShortArray {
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
                    dataLen = sz; break
                } else f.seek(f.filePointer + sz)
            }
            val raw = ByteArray(dataLen); f.read(raw)
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val n = dataLen / (bits / 8) / channels
            val out = ShortArray(n)
            for (i in 0 until n) {
                var v = if (bits == 16) bb.short.toInt() else bb.int / 65536
                if (channels > 1) {
                    val v2 = if (bits == 16) bb.short.toInt() else bb.int / 65536
                    v = (v + v2) / 2
                }
                out[i] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            if (rate != 16000) {
                val ratio = rate / 16000.0
                return ShortArray((n / ratio).toInt()) { k -> out[(k * ratio).toInt().coerceAtMost(n - 1)] }
            }
            return out
        }
    }
}
