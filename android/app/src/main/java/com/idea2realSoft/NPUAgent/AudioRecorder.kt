package com.idea2realSoft.NPUAgent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice recorder for on-device ASR. Captures 16 kHz mono PCM16 into an app-private temp file
 * (seekable), then on stop writes a standard WAV file to /sdcard/NPUAgent/recording/Rec_YYYY_MM_DD_N.wav
 * via the SAF tree grant. The N suffix is the sequence number of that day's recording (same rule
 * as GPSTrack). whisper.cpp reads the WAV and writes the transcript to Rec_YYYY_MM_DD_N.txt.
 */
internal object AudioRecorder {
    private const val TAG = "NPUAgent-Rec"
    private const val SAMPLE_RATE = 16_000
    private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private const val RECORD_DIR = "recording"
    private val dateFormat = SimpleDateFormat("yyyy_MM_dd", Locale.ROOT)
    private val filePattern = Regex("^Rec_\\d{4}_\\d{2}_\\d{2}_(\\d+)\\.wav$")

    private val lock = Any()
    private val recording = AtomicBoolean(false)
    private var thread: Thread? = null
    private var currentStamp = ""
    private var currentWavPath = ""       // display path, e.g. /sdcard/NPUAgent/recording/Rec_...wav
    private var currentWavUri = ""        // SAF Uri string of the written WAV
    private var currentTemp = ""          // app-private temp PCM path
    private var lastError = ""
    private var sampledFrames = 0

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun isRecording(): Boolean = recording.get()

    /** Latest WAV's metadata for the ASR step; empty fields when none. */
    fun latestWav(): JSONObject = synchronized(lock) {
        JSONObject().put("uri", currentWavUri).put("path", currentWavPath)
    }

    @Synchronized
    fun start(context: Context): String {
        synchronized(lock) {
            if (recording.get()) return statusJson()
            if (!hasPermission(context)) return errorJson("录音权限未授予；请在系统对话框中允许录音")
            val app = context.applicationContext
            lockHolderContext = app
            val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
            if (bufferSize <= 0) return errorJson("设备不支持 16kHz 单声道录音")

            val stamp = nextStampLocked(app)
            currentStamp = stamp
            sampledFrames = 0
            lastError = ""

            // Record raw PCM into app-private storage (seekable, no SAF overhead per sample).
            val pcmDir = File(app.filesDir, "recording_tmp").apply { mkdirs() }
            val pcmFile = File(pcmDir, "Rec_$stamp.pcm")
            currentTemp = pcmFile.absolutePath
            val pcmOut = try {
                BufferedOutputStream(FileOutputStream(pcmFile), bufferSize * 2)
            } catch (e: Exception) {
                return errorJson("无法创建录音临时文件：${e.message}")
            }

            val recorder = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING, bufferSize * 2)
            } catch (e: Exception) {
                try { pcmOut.close() } catch (_: Exception) { }
                return errorJson("无法启动录音：${e.message}")
            }
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                try { recorder.release(); pcmOut.close() } catch (_: Exception) { }
                return errorJson("录音设备初始化失败（可能被其他应用占用）")
            }

            recording.set(true)
            val t = Thread({
                val buffer = ShortArray(bufferSize / 2)
                try {
                    recorder.startRecording()
                    while (recording.get()) {
                        val n = recorder.read(buffer, 0, buffer.size)
                        if (n > 0) {
                            val bytes = ByteArray(n * 2)
                            for (i in 0 until n) {
                                val s = buffer[i].toInt()
                                bytes[i * 2] = (s and 0xFF).toByte()
                                bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                            }
                            pcmOut.write(bytes)
                            sampledFrames += n
                        } else if (n < 0) {
                            lastError = "录音读取失败 (AudioRecord.read=$n)"
                            break
                        }
                    }
                    pcmOut.flush()
                } catch (e: Exception) {
                    lastError = "录音异常：${e.message}"
                } finally {
                    try { if (recorder.state == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() } catch (_: Exception) { }
                    try { recorder.release() } catch (_: Exception) { }
                    try { pcmOut.close() } catch (_: Exception) { }
                    Log.i(TAG, "capture loop ended: frames=$sampledFrames")
                }
            }, "audio-recorder").apply { isDaemon = true }
            thread = t
            t.start()
            Log.i(TAG, "recording started: stamp=$stamp")
            return statusJson()
        }
    }

    @Synchronized
    fun stop(): String {
        synchronized(lock) {
            if (!recording.get()) return statusJson()
            recording.set(false)
            val t = thread
            thread = null
            try { t?.join(4000) } catch (_: InterruptedException) { }

            // Build WAV (header + PCM) and write to SAF recording dir.
            val name = "Rec_${currentStamp}.wav"
            try {
                val app = lockHolderContext ?: throw IllegalStateException("录音上下文丢失")
                val root = ExternalStorage.root(app)
                    ?: throw IllegalStateException("工作目录 /sdcard/NPUAgent 未授权")
                val recDir = root.findFile(RECORD_DIR)?.takeIf { it.isDirectory }
                    ?: root.createDirectory(RECORD_DIR)
                    ?: throw IllegalStateException("无法创建 recording 目录")
                val doc = recDir.createFile("application/octet-stream", name)
                    ?: throw IllegalStateException("无法创建录音文件 $name")
                val dataBytes = sampledFrames * 2
                app.contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                    out.write(buildWavHeader(dataBytes))
                    File(currentTemp).inputStream().use { it.copyTo(out) }
                    out.flush()
                } ?: throw IllegalStateException("无法打开录音输出流")
                currentWavUri = doc.uri.toString()
                currentWavPath = "${ExternalStorage.DISPLAY_PATH}/$RECORD_DIR/$name"
                Log.i(TAG, "WAV written: $currentWavPath bytes=$dataBytes")
            } catch (e: Exception) {
                lastError = "保存 WAV 失败：${e.message}"
                Log.w(TAG, "save WAV failed: ${e.message}")
            }
            // Clean up temp.
            try { File(currentTemp).delete() } catch (_: Exception) { }
            return statusJson()
        }
    }

    // Context captured at start() for use in stop(); avoids threading Context through the UI.
    @Volatile private var lockHolderContext: Context? = null

    private fun buildWavHeader(dataBytes: Int): ByteArray {
        val header = ByteArray(44)
        fun ascii(offset: Int, s: String) = s.forEachIndexed { i, c -> header[offset + i] = c.code.toByte() }
        fun le32(offset: Int, v: Int) {
            header[offset] = (v and 0xFF).toByte()
            header[offset + 1] = ((v shr 8) and 0xFF).toByte()
            header[offset + 2] = ((v shr 16) and 0xFF).toByte()
            header[offset + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun le16(offset: Int, v: Int) {
            header[offset] = (v and 0xFF).toByte()
            header[offset + 1] = ((v shr 8) and 0xFF).toByte()
        }
        ascii(0, "RIFF"); le32(4, 36 + dataBytes); ascii(8, "WAVE")
        ascii(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, SAMPLE_RATE); le32(28, SAMPLE_RATE * 2); le16(32, 2); le16(34, 16)
        ascii(36, "data"); le32(40, dataBytes)
        return header
    }

    fun statusJson(): String = synchronized(lock) {
        JSONObject()
            .put("ok", true)
            .put("recording", recording.get())
            .put("frames", sampledFrames)
            .put("path", currentWavPath)
            .put("error", lastError)
            .toString()
    }

    private fun errorJson(message: String): String {
        lastError = message
        return JSONObject()
            .put("ok", false)
            .put("recording", false)
            .put("frames", sampledFrames)
            .put("path", currentWavPath)
            .put("error", message)
            .toString()
    }

    private fun nextStampLocked(app: Context): String {
        val date = dateFormat.format(Date())
        val prefix = "Rec_${date}_"
        var maxSeq = 0
        val recDir = ExternalStorage.root(app)?.let { it.findFile(RECORD_DIR)?.takeIf { d -> d.isDirectory } }
        if (recDir != null) {
            for (doc in recDir.listFiles()) {
                val seq = filePattern.matchEntire(doc.name ?: continue)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (seq > maxSeq) maxSeq = seq
            }
        } else {
            File(app.filesDir, "recording").listFiles()?.forEach { f ->
                val seq = filePattern.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                if (seq > maxSeq) maxSeq = seq
            }
        }
        return "${date}_${maxSeq + 1}"
    }
}
