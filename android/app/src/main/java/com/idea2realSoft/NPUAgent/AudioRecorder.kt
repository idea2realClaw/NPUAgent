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
 * recording (same rule as GPSTrack). The transcript is produced by the live ZipFormer NPU
 * stream while recording and appended to Rec_YYYY_MM_DD_N.txt per finalized segment; no
 * post-hoc file ASR is performed. The WAV path is untouched by the optional AAC track.
 */
internal object AudioRecorder {
    private const val TAG = "NPUAgent-Rec"
    private const val SAMPLE_RATE = 16_000
    private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private const val RECORD_DIR = "recording"
    private const val AAC_MIME = "audio/mp4a-latm"
    private const val AAC_BITRATE = 32_000
    // Takes shorter than this are discarded entirely (no WAV / M4A, no ASR).
    private const val MIN_RECORDING_SEC = 5
    private const val MIN_RECORDING_FRAMES = SAMPLE_RATE * MIN_RECORDING_SEC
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
    @Volatile private var zeroReads = 0
    // Optional system-audio source (MediaProjection playback capture). Null = mic-only.
    @Volatile private var sysAudio: SystemAudioCapture? = null
    @Volatile private var sysAudioFrames = 0
    // MeetingRecording-style live ASR: feed the same PCM stream to the NPU
    // while recording; no WAV file is involved in the recognition path.
    @Volatile private var npuAsrEnabled = true
    @Volatile private var npuAsrStarted = false

    /** Attach/detach the optional system-audio capture source (set from the MediaProjection grant). */
    fun setSystemAudioCapture(cap: SystemAudioCapture?) {
        sysAudio = cap
    }
    fun hasSystemAudio(): Boolean = sysAudio != null

    /** Enable/disable real-time Zipformer NPU ASR for subsequent recordings. */
    fun setNpuAsrEnabled(enabled: Boolean) { npuAsrEnabled = enabled }
    fun isNpuAsrEnabled(): Boolean = npuAsrEnabled

    private fun saveNpuAsrTranscript(app: Context) {
        val liveSinkUsed = ZipformerNpuStreamAsr.hasLiveTranscript()
        val text = ZipformerNpuStreamAsr.finish()
        if (text.isBlank()) return
        // Segments were appended to the txt as they finalized. Rewriting it here
        // would truncate and, under SAF, could create a duplicate file. The live
        // file already contains every segment including the final flush.
        if (liveSinkUsed) {
            Log.i(TAG, "NPU streaming transcript saved live (appended per segment): ${text.lines().size} lines")
            return
        }
        try {
            val target = Recordings.createForWrite(app, "Rec_${currentStamp}.txt", "text/plain")
                ?: throw IllegalStateException("无法创建实时识别结果文件")
            target.openOutput(app)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            Log.i(TAG, "NPU streaming transcript saved: ${target.displayPath}")
        } catch (e: Exception) {
            Log.w(TAG, "save NPU streaming transcript failed: ${e.message}")
        }
    }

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
            zeroReads = 0
            lastError = ""
            m4aError = ""
            // Clear any WAV state from a previous take so a failed save can never leave a stale
            // URI behind (which previously caused "没有可识别的录音文件" after a new recording).
            currentWavUri = ""
            currentWavPath = ""
            currentM4aPath = ""
            currentM4aUri = ""

            // Larger capture buffer (80 ms instead of 40 ms) halves the number of wakeups
            // during long recordings without losing samples — important for battery life.
            val captureBufferSize = bufferSize * 4
            // Record raw PCM into app-private storage (seekable, no SAF overhead per sample).
            val pcmDir = File(app.filesDir, "recording_tmp").apply { mkdirs() }
            val pcmFile = File(pcmDir, "Rec_$stamp.pcm")
            currentTemp = pcmFile.absolutePath
            val m4aFile = File(pcmDir, "Rec_$stamp.m4a")
            currentM4aTemp = m4aFile.absolutePath
            val pcmOut = try {
                BufferedOutputStream(FileOutputStream(pcmFile), captureBufferSize * 2)
            } catch (e: Exception) {
                return errorJson("无法创建录音临时文件：${e.message}")
            }

            val recorder = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING, captureBufferSize)
            } catch (e: Exception) {
                try { pcmOut.close() } catch (_: Exception) { }
                return errorJson("无法启动录音：${e.message}")
            }
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                try { recorder.release(); pcmOut.close() } catch (_: Exception) { }
                return errorJson("录音设备初始化失败（可能被其他应用占用）")
            }

            // Keep the mic alive after screen-off / app background. Starting from the UI tap
            // (this call) keeps it within Android's while-in-use permission rules.
            try {
                RecordingService.start(app)
            } catch (e: Exception) {
                try { recorder.release(); pcmOut.close() } catch (_: Exception) { }
                return errorJson("无法启动录音前台服务（后台持续录音必需）：${e.message}")
            }

            // Start the optional system-audio source if one was attached. Failure here never
            // blocks the mic take — capture simply continues microphone-only.
            val sys = sysAudio
            val sysStarted = sys?.start() == true
            sysAudioFrames = 0

            // Start the real-time ZipFormer NPU ASR before the capture loop begins.
            // This is the ONLY recognition path — file-based SenseVoice / whisper.cpp
            // post-hoc ASR has been disabled. A failure is surfaced in status, but
            // recording still writes WAV/M4A for playback.
            npuAsrStarted = false
            if (npuAsrEnabled) {
                // Pass the target txt name so each finalized segment is appended
                // live; the file survives even if the app is killed mid-recording.
                val r = JSONObject(ZipformerNpuStreamAsr.start(app, transcriptName = "Rec_${currentStamp}.txt"))
                npuAsrStarted = r.optBoolean("ok", false)
                Log.i(TAG, "NPU streaming ASR start ok=$npuAsrStarted ${r.optString("error", "")}")
                DiagnosticLog.log("ASR-QNN", "recording start stream=$npuAsrStarted")
            }

            recording.set(true)
            val encoder = AacEncoder(m4aFile, SAMPLE_RATE, AAC_BITRATE)
            val t = Thread({
                val buffer = ShortArray(captureBufferSize / 2)
                val sysBuf = if (sysStarted) ShortArray(captureBufferSize / 2) else null
                try {
                    recorder.startRecording()
                    encoder.start()
                    while (recording.get()) {
                        val n = recorder.read(buffer, 0, buffer.size)
                        if (n > 0) {
                            zeroReads = 0
                            // Mix in system audio (16k mono) sample-by-sample with saturation.
                            // Align to the mic buffer size; playback capture may be sparse.
                            if (sysStarted && sysBuf != null) {
                                val m = sys!!.read(sysBuf, 0, n)
                                if (m > 0) {
                                    for (i in 0 until n) {
                                        val a = buffer[i].toInt()
                                        val b = if (i < m) sysBuf[i].toInt() else 0
                                        val mixed = (a + b).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                        buffer[i] = mixed.toShort()
                                    }
                                    sysAudioFrames += m
                                }
                            }
                            // MeetingRecording-style: consume the same mixed PCM
                            // stream for live ASR; no WAV round-trip is involved.
                            if (npuAsrStarted) ZipformerNpuStreamAsr.feedPcm16(buffer, n)
                            val bytes = ByteArray(n * 2)
                            for (i in 0 until n) {
                                val s = buffer[i].toInt()
                                bytes[i * 2] = (s and 0xFF).toByte()
                                bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                            }
                            pcmOut.write(bytes)
                            encoder.enqueue(buffer, n)
                            sampledFrames += n
                        } else if (n == 0) {
                            // AudioRecord returning 0 for a long stretch means the mic was
                            // suspended (Doze / OEM restriction). Usually the FGS prevents it;
                            // expose a counter so the UI can diagnose it if a skin still does.
                            zeroReads++
                            // read()==0 means the mic was suspended; do not spin at full CPU.
                            // 200 x 20ms = 4s before surfacing the diagnostic.
                            if (zeroReads == 200) {
                                lastError = "连续 4 秒没有录音数据（可能被系统挂起），请检查是否授予「无限制后台/自启动」权限"
                            }
                            try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                        } else {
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
                    if (sysStarted) sys?.stop()
                    try { pcmOut.close() } catch (_: Exception) { }
                    encoder.finish()
                    if (npuAsrStarted) {
                        lockHolderContext?.let { saveNpuAsrTranscript(it) }
                        npuAsrStarted = false
                    }
                    val encErr = encoder.error
                    if (encErr.isNotEmpty()) m4aError = encErr
                    // If the loop ended on its own (e.g. read error), reflect that in status;
                    // stop() has already set this to false on the normal path.
                    recording.set(false)
                    lockHolderContext?.let { RecordingService.stop(it) }
                    Log.i(TAG, "capture loop ended: frames=$sampledFrames sysAudioFrames=$sysAudioFrames m4aError=$m4aError lastError=$lastError")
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

            // Short takes (<5s) are thrown away: no WAV / M4A saved and no ASR started. Delete any
            // same-named leftovers first so a previous failed save can't masquerade as this take.
            val tooShort = sampledFrames < MIN_RECORDING_FRAMES
            if (tooShort) {
                lockHolderContext?.let { app ->
                    Recordings.deleteEverywhere(app, "Rec_${currentStamp}.wav")
                    Recordings.deleteEverywhere(app, "Rec_${currentStamp}.m4a")
                    Recordings.deleteEverywhere(app, "Rec_${currentStamp}.txt")
                }
                currentWavUri = ""
                currentWavPath = ""
                currentM4aUri = ""
                currentM4aPath = ""
                Log.i(TAG, "recording too short (frames=$sampledFrames < $MIN_RECORDING_FRAMES), discarded")
            }

            // Write WAV + M4A (if encoded) through the unified store: SAF work folder when the
            // user granted /sdcard/NPUAgent, otherwise the app-private fallback. This keeps the
            // whole record -> save -> ASR chain working even without the folder permission.
            if (!tooShort) run {
                val app = lockHolderContext
                if (app == null) {
                    lastError = "保存 WAV 失败：录音上下文丢失"
                } else {
                    val wavName = "Rec_${currentStamp}.wav"
                    try {
                        val target = Recordings.createForWrite(app, wavName, "audio/wav")
                            ?: throw IllegalStateException("无法创建录音文件 $wavName")
                        val dataBytes = sampledFrames * 2
                        target.openOutput(app)?.use { out ->
                            out.write(buildWavHeader(dataBytes))
                            File(currentTemp).inputStream().use { it.copyTo(out) }
                            out.flush()
                        } ?: throw IllegalStateException("无法打开录音输出流")
                        currentWavUri = target.uriString
                        currentWavPath = target.displayPath
                        Log.i(TAG, "WAV written: $currentWavPath bytes=$dataBytes uri=$currentWavUri")
                    } catch (e: Exception) {
                        lastError = "保存 WAV 失败：${e.message}"
                        Log.w(TAG, "save WAV failed: ${e.message}")
                    }

                    // Compact AAC copy (audio/mp4). Failure here never affects the WAV / ASR.
                    val m4aTemp = File(currentM4aTemp)
                    if (m4aError.isEmpty() && m4aTemp.exists() && m4aTemp.length() > 0) {
                        val m4aName = "Rec_${currentStamp}.m4a"
                        try {
                            val target = Recordings.createForWrite(app, m4aName, "audio/mp4")
                                ?: throw IllegalStateException("无法创建录音文件 $m4aName")
                            target.openOutput(app)?.use { out ->
                                m4aTemp.inputStream().use { it.copyTo(out) }
                                out.flush()
                            } ?: throw IllegalStateException("无法打开 M4A 输出流")
                            currentM4aUri = target.uriString
                            currentM4aPath = target.displayPath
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
            lockHolderContext?.let { RecordingService.stop(it) }
            // A short take is reported separately so the caller skips ASR and the UI can show
            // a specific hint instead of a failure alert.
            if (tooShort) {
                return JSONObject()
                    .put("ok", true)
                    .put("too_short", true)
                    .put("recording", false)
                    .put("frames", sampledFrames)
                    .put("error", "录音时间不足 $MIN_RECORDING_SEC 秒，已丢弃（未保存、未识别）")
                    .toString()
            }
            // If the WAV could not be written, report failure explicitly. The caller must NOT
            // proceed to ASR with an empty URI (that produced "没有可识别的录音文件").
            return if (currentWavUri.isBlank()) {
                errorJson(lastError.ifBlank { "录音文件保存失败" })
            } else statusJson()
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
            .put("zero_reads", zeroReads)
            .put("path", currentWavPath)
            .put("m4a_path", currentM4aPath)
            .put("m4a_uri", currentM4aUri)
            .put("m4a_error", m4aError)
            .put("sys_audio", sysAudio != null)
            .put("sys_audio_frames", sysAudioFrames)
            .put("sys_stats", sysAudio?.statsJson() ?: JSONObject())
            .put("npu_asr_enabled", npuAsrEnabled)
            .put("npu_asr_active", ZipformerNpuStreamAsr.isActive())
            .put("error", lastError)
            .toString()
    }

    private fun errorJson(message: String): String {
        lastError = message
        return JSONObject()
            .put("ok", false)
            .put("recording", false)
            .put("frames", sampledFrames)
            .put("zero_reads", zeroReads)
            .put("path", currentWavPath)
            .put("m4a_path", currentM4aPath)
            .put("m4a_uri", currentM4aUri)
            .put("m4a_error", m4aError)
            .put("error", message)
            .toString()
    }

    private fun nextStampLocked(app: Context): String {
        val date = dateFormat.format(Date())
        var maxSeq = 0
        for (f in Recordings.allFiles(app)) {
            val seq = filePattern.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (seq > maxSeq) maxSeq = seq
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
