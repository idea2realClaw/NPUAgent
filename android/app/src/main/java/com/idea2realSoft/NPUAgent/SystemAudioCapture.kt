package com.idea2realSoft.NPUAgent

import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log

/**
 * Optional second audio source: captures audio that OTHER apps play through the speaker
 * (music, video, meeting apps, TTS, ...), via MediaProjection + AudioPlaybackCapture (API 29+).
 *
 * It is deliberately "best effort": if the projection is unavailable, revoked, or the device
 * refuses playback capture, [read] simply returns 0 and the recorder falls back to mic-only.
 * Traditional cellular / VOIP call audio cannot be captured by a normal app on Android — this
 * class only covers media playback that the source app has not opted out of capturing.
 *
 * Both this source and the microphone run at 16 kHz mono PCM16, so samples can be mixed
 * sample-by-sample with a saturating add.
 */
@TargetApi(29)
internal class SystemAudioCapture(private val projection: MediaProjection) {
    private var record: AudioRecord? = null
    @Volatile private var active = false

    fun isActive(): Boolean = active && record?.state == AudioRecord.STATE_INITIALIZED

    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf, SAMPLE_RATE * 2) // 2 s buffer absorbs playback gaps
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build())
                .setBufferSizeInBytes(bufSize)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                Log.w(TAG, "playback capture AudioRecord not initialized")
                return false
            }
            record = rec
            rec.startRecording()
            active = true
            Log.i(TAG, "system audio capture started (16k mono, buffer=$bufSize)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "system audio capture start failed: ${e.message}")
            false
        }
    }

    /**
     * Non-blocking read of up to [size] samples. Returns the number of samples actually read
     * (0 when nothing is playing), or 0 on failure. Never throws into the capture loop.
     */
    fun read(buf: ShortArray, offset: Int, size: Int): Int = try {
        val r = record ?: return 0
        if (!active) return 0
        val n = r.read(buf, offset, size, AudioRecord.READ_NON_BLOCKING)
        if (n > 0) n else 0
    } catch (_: Exception) {
        0
    }

    fun stop() {
        active = false
        try { record?.run { if (state == AudioRecord.STATE_INITIALIZED) stop() } } catch (_: Exception) { }
        try { record?.release() } catch (_: Exception) { }
        record = null
        Log.i(TAG, "system audio capture stopped")
    }

    companion object {
        private const val TAG = "NPUAgent-SysAudio"
        const val SAMPLE_RATE = 16_000
    }
}
