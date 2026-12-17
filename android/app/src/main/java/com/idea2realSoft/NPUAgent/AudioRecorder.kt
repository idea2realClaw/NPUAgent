package com.idea2realSoft.NPUAgent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice recorder for on-device ASR. Captures 16 kHz mono PCM16 into an app-private temp file
 * (seekable), then on stop writes a standard WAV file to /sdcard/NPUAgent/recording/Rec_YYYY_MM_DD_N.wav
 * via the SAF tree grant. While recording, the same PCM chunks are also fed to a MediaCodec
 * AAC-LC encoder on a separate thread and muxed to a compact .m4a (Rec_YYYY_MM_DD_N.m4a) that is
 * copied to the same recording/ folder on stop. The N suffix is the sequence number of that day's
 * recording (same rule as GPSTrack). whisper.cpp reads the WAV and writes the transcript to
 * Rec_YYYY_MM_DD_N.txt; the WAV path is untouched by the optional AAC track.
 */
internal object AudioRecorder {
    private const val TAG = "NPUAgent-Rec"
    private const val SAMPLE_RATE = 16_000
    private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private const val RECORD_DIR = "recording"
    private const val AAC_MIME = "audio/mp4a-latm"
    private const val AAC_BITRATE = 32_000
    private val dateFormat = SimpleDateFormat("yyyy_MM_dd", Locale.ROOT)
    private val filePattern = Regex("^Rec_\\d{4}_\\d{2}_\\d{2}_(\\d+)\\.wav$")

    private val lock = Any()
    private val recording = AtomicBoolean(false)
    private var thread: Thread? = null
    private var currentStamp = ""
    private var currentWavPath = ""       // display path, e.g. /sdcard/NPUAgent/recording/Rec_...wav
    private var currentWavUri = ""        // SAF Uri string of the written WAV
    private var currentTemp = ""          // app-private temp PCM path
    private var currentM4aPath = ""       // display path of the AAC copy, e.g. .../Rec_...m4a
    private var currentM4aUri = ""        // SAF Uri string of the written M4A
    private var currentM4aTemp = ""       // app-private temp M4A path
    @Volatile private var m4aError = ""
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
            m4aError = ""
            currentM4aPath = ""
            currentM4aUri = ""

            // Record raw PCM into app-private storage (seekable, no SAF overhead per sample).
            val pcmDir = File(app.filesDir, "recording_tmp").apply { mkdirs() }
            val pcmFile = File(pcmDir, "Rec_$stamp.pcm")
            currentTemp = pcmFile.absolutePath
            val m4aFile = File(pcmDir, "Rec_$stamp.m4a")
            currentM4aTemp = m4aFile.absolutePath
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
            val encoder = AacEncoder(m4aFile, SAMPLE_RATE, AAC_BITRATE)
            val t = Thread({
                val buffer = ShortArray(bufferSize / 2)
                try {
                    recorder.startRecording()
                    encoder.start()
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
                            encoder.enqueue(buffer, n)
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
                    encoder.finish()
                    val encErr = encoder.error
                    if (encErr.isNotEmpty()) m4aError = encErr
                    Log.i(TAG, "capture loop ended: frames=$sampledFrames m4aError=$m4aError")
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
            try { t?.join(6000) } catch (_: InterruptedException) { }

            // Write WAV + M4A (if encoded) to the SAF recording dir.
            run {
                val app = lockHolderContext
                val root = app?.let { ExternalStorage.root(it) }
                val recDir = root?.let { r ->
                    r.findFile(RECORD_DIR)?.takeIf { it.isDirectory } ?: r.createDirectory(RECORD_DIR)
                }
                if (app == null || recDir == null) {
                    lastError = "保存 WAV 失败：工作目录 /sdcard/NPUAgent 未授权"
                } else {
                    val name = "Rec_${currentStamp}.wav"
                    try {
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

                    // Compact AAC copy (audio/mp4). Failure here never affects the WAV / ASR.
                    val m4aTemp = File(currentM4aTemp)
                    if (m4aError.isEmpty() && m4aTemp.exists() && m4aTemp.length() > 0) {
                        val m4aName = "Rec_${currentStamp}.m4a"
                        try {
                            val doc = recDir.createFile("audio/mp4", m4aName)
                                ?: throw IllegalStateException("无法创建录音文件 $m4aName")
                            app.contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                                m4aTemp.inputStream().use { it.copyTo(out) }
                                out.flush()
                            } ?: throw IllegalStateException("无法打开 M4A 输出流")
                            currentM4aUri = doc.uri.toString()
                            currentM4aPath = "${ExternalStorage.DISPLAY_PATH}/$RECORD_DIR/$m4aName"
                            Log.i(TAG, "M4A written: $currentM4aPath bytes=${m4aTemp.length()}")
                        } catch (e: Exception) {
                            m4aError = "保存 M4A 失败：${e.message}"
                            Log.w(TAG, "save M4A failed: $m4aError")
                        }
                    } else if (m4aError.isNotEmpty()) {
                        Log.w(TAG, "M4A skipped: $m4aError")
                    }
                }
                // Clean up temp files.
                try { File(currentTemp).delete() } catch (_: Exception) { }
                try { File(currentM4aTemp).delete() } catch (_: Exception) { }
            }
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
            .put("m4a_path", currentM4aPath)
            .put("m4a_uri", currentM4aUri)
            .put("m4a_error", m4aError)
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
            .put("m4a_path", currentM4aPath)
            .put("m4a_uri", currentM4aUri)
            .put("m4a_error", m4aError)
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

    /**
     * Streaming AAC-LC encoder (16 kHz mono) muxed into an MPEG-4 (.m4a) container through
     * [MediaMuxer]. The capture thread enqueues PCM16 chunks (already copied); a worker thread
     * drains [MediaCodec] and writes samples, so WAV capture never blocks on encoding.
     * Any failure sets [error] and discards the partial .m4a; the WAV recording is unaffected.
     */
    private class AacEncoder(
        private val outFile: File,
        private val sampleRate: Int,
        private val bitRate: Int
    ) {
        @Volatile var error: String = ""
            private set
        @Volatile private var aborted = false
        private val queue = LinkedBlockingQueue<ShortArray>(256)
        private val eosMarker = ShortArray(0)
        private var worker: Thread? = null

        fun start() {
            val t = Thread({ encodeLoop() }, "audio-aac-encoder").apply { isDaemon = true }
            worker = t
            t.start()
        }

        /** Non-blocking: copy [length] samples from the reused capture buffer and queue them. */
        fun enqueue(samples: ShortArray, length: Int) {
            if (aborted || length <= 0) return
            val copy = samples.copyOf(length)
            if (!queue.offer(copy)) {
                // Encoder stalled: drop the oldest chunk instead of blocking capture.
                queue.poll()
                queue.offer(copy)
            }
        }

        /** Signal end-of-stream and wait for the muxer to finalize (bounded wait). */
        fun finish() {
            if (!aborted) {
                try { queue.put(eosMarker) } catch (_: InterruptedException) { }
            }
            try { worker?.join(5000) } catch (_: InterruptedException) { }
        }

        private fun encodeLoop() {
            var codec: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            var trackIndex = -1
            try {
                val fmt = MediaFormat.createAudioFormat(AAC_MIME, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val enc = MediaCodec.createEncoderByType(AAC_MIME)
                codec = enc
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
                val mux = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = mux

                val info = MediaCodec.BufferInfo()
                var pending: ShortArray? = null
                var inputDone = false
                var outputDone = false
                var ptsUs = 0L
                while (!outputDone) {
                    // 1) Drain all encoder output currently available.
                    while (true) {
                        val outIdx = enc.dequeueOutputBuffer(info, 0)
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxerStarted) {
                                trackIndex = mux.addTrack(enc.outputFormat)
                                mux.start()
                                muxerStarted = true
                            }
                            continue
                        }
                        if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                        if (outIdx < 0) break
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                            if (info.size > 0 && muxerStarted && trackIndex >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                mux.writeSampleData(trackIndex, outBuf, info)
                            }
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        enc.releaseOutputBuffer(outIdx, false)
                        if (eos) { outputDone = true; break }
                    }
                    if (outputDone) break

                    // 2) Feed one PCM chunk (or EOS) once an input buffer is free.
                    if (!inputDone) {
                        if (pending == null) {
                            // Short block avoids a 100% CPU spin while waiting for capture data.
                            pending = queue.poll(5, TimeUnit.MILLISECONDS)
                        }
                        val chunk = pending
                        if (chunk != null) {
                            val inIdx = enc.dequeueInputBuffer(10_000)
                            if (inIdx >= 0) {
                                if (chunk.isEmpty()) {
                                    enc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val inBuf = enc.getInputBuffer(inIdx)
                                    if (inBuf == null) {
                                        enc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                                    } else {
                                        inBuf.clear()
                                        inBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(chunk)
                                        enc.queueInputBuffer(inIdx, 0, chunk.size * 2, ptsUs, 0)
                                        ptsUs += chunk.size * 1_000_000L / sampleRate
                                    }
                                }
                                pending = null
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                aborted = true
                error = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "AAC encode failed: $error")
            } finally {
                try { codec?.stop() } catch (_: Exception) { }
                try { codec?.release() } catch (_: Exception) { }
                val m = muxer
                if (m != null) {
                    if (muxerStarted) {
                        try {
                            m.stop()
                        } catch (e: Exception) {
                            if (error.isEmpty()) { aborted = true; error = e.message ?: "muxer stop failed" }
                            Log.w(TAG, "muxer stop failed: ${e.message}")
                        }
                    }
                    try { m.release() } catch (_: Exception) { }
                }
                if (aborted) {
                    try { outFile.delete() } catch (_: Exception) { }
                }
            }
        }
    }
}
