package com.idea2realSoft.NPUAgent

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import org.json.JSONObject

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
 *
 * ── Why a dedicated blocking reader + ring buffer ──────────────────────────────
 * The previous implementation called AudioRecord.read(..., READ_NON_BLOCKING) directly from
 * the recorder loop, with a 2-second buffer. AudioPlaybackCapture delivers samples in bursts;
 * a non-blocking read therefore alternates between "got a burst" and "got 0" on the loop's
 * ~80 ms cadence. With AEC removing the mic's copy of the speaker audio, only this bursty
 * source remained, producing a textbook 80 ms on / 80 ms off square wave that broke ASR.
 *
 * Now a dedicated thread does BLOCKING reads (which wait until a block is actually filled)
 * and pushes the continuous stream into a ring buffer. The recorder loop's [read] only drains
 * that ring non-blockingly and never blocks the mic. The buffer absorbs burst timing jitter,
 * so with playback active the loop always sees a continuous stream — no square wave, and no
 * dependence on the mic picking up speaker bleed to fill the gaps.
 */
@TargetApi(29)
internal class SystemAudioCapture(private val projection: MediaProjection) {
    private var record: AudioRecord? = null
    @Volatile private var active = false
    private var readerThread: Thread? = null

    // Ring buffer: producer = blocking reader thread, consumer = recorder loop.
    // Guarded by ringLock (SPSC, short critical sections).
    private val ringLock = Any()
    private val ring = ShortArray(RING_FRAMES)
    private var ringHead = 0   // consume position
    private var ringTail = 0   // produce position
    private var ringCount = 0  // buffered frames

    // Diagnostics (for status/verification): underrun = loop wanted n samples but ring had < n.
    @Volatile private var underruns = 0L
    @Volatile private var ringPeak = 0
    @Volatile private var pumpedFrames = 0L
    @Volatile private var drainedFrames = 0L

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
            // Small buffer (0.25 s) — a huge 2 s buffer was the source of bursty arrivals.
            // The blocking reader + ring now handle continuity instead of buffer size.
            val bufSize = maxOf(minBuf, SAMPLE_RATE / 4)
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
            synchronized(ringLock) { ringHead = 0; ringTail = 0; ringCount = 0 }
            underruns = 0; ringPeak = 0; pumpedFrames = 0; drainedFrames = 0
            active = true

            // Dedicated thread: blocking reads until a block is filled, then push to ring.
            // A blocking read parks this thread when nothing is playing — that is fine; the
            // recorder loop never waits on it.
            readerThread = Thread({
                val block = ShortArray(BLOCK_FRAMES)
                val r = record
                if (r == null) { active = false; return@Thread }
                Log.i(TAG, "sysaudio reader thread started (block=$BLOCK_FRAMES frames)")
                while (active) {
                    try {
                        if (r.state != AudioRecord.STATE_INITIALIZED) break
                        // Default mode is READ_BLOCKING: returns only when block is full, or
                        // a negative error code after stop()/release().
                        val n = r.read(block, 0, block.size)
                        if (n > 0) {
                            var off = 0
                            while (off < n && active) {
                                val w = pushRing(block, off, n - off)
                                if (w <= 0) break // ring full: consumer stalled, drop excess
                                off += w
                                pumpedFrames += w
                            }
                        } else if (n < 0) {
                            Log.w(TAG, "sysaudio blocking read ended with code $n")
                            break
                        }
                        // n == 0 is not expected in blocking mode; just loop again.
                    } catch (e: Exception) {
                        Log.w(TAG, "sysaudio reader exception: ${e.message}")
                        break
                    }
                }
                Log.i(TAG, "sysaudio reader thread ended: pumped=$pumpedFrames underruns=$underruns peak=$ringPeak")
            }, "sysaudio-reader").apply { isDaemon = true }
            readerThread?.start()

            Log.i(TAG, "system audio capture started (blocking reader + ring, buf=$bufSize)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "system audio capture start failed: ${e.message}")
            false
        }
    }

    /** Push up to [count] frames from [src] at [off] into the ring. Returns frames written. */
    private fun pushRing(src: ShortArray, off: Int, count: Int): Int = synchronized(ringLock) {
        val free = RING_FRAMES - ringCount
        if (free <= 0) return@synchronized 0
        val n = if (count < free) count else free
        val first = if (n < RING_FRAMES - ringTail) n else RING_FRAMES - ringTail
        System.arraycopy(src, off, ring, ringTail, first)
        if (n > first) System.arraycopy(src, off + first, ring, 0, n - first)
        ringTail = (ringTail + n) % RING_FRAMES
        ringCount += n
        if (ringCount > ringPeak) ringPeak = ringCount
        n
    }

    /**
     * Non-blocking drain of up to [size] frames from the ring into [buf].
     * Returns frames actually available (0 when empty); the caller silences any shortfall.
     * Never blocks the recorder loop.
     */
    fun read(buf: ShortArray, offset: Int, size: Int): Int = synchronized(ringLock) {
        val n = if (size < ringCount) size else ringCount
        if (n <= 0) {
            underruns++
            return@synchronized 0
        }
        if (n < size) underruns++
        val first = if (n < RING_FRAMES - ringHead) n else RING_FRAMES - ringHead
        System.arraycopy(ring, ringHead, buf, offset, first)
        if (n > first) System.arraycopy(ring, 0, buf, offset + first, n - first)
        ringHead = (ringHead + n) % RING_FRAMES
        ringCount -= n
        drainedFrames += n
        n
    }

    /** Diagnostics snapshot for statusJson during verification. */
    fun statsJson(): JSONObject = synchronized(ringLock) {
        JSONObject()
            .put("underruns", underruns)
            .put("ring_peak", ringPeak)
            .put("ring_now", ringCount)
            .put("pumped", pumpedFrames)
            .put("drained", drainedFrames)
    }

    fun stop() {
        active = false
        try { record?.run { if (state == AudioRecord.STATE_INITIALIZED) stop() } } catch (_: Exception) { }
        try { record?.release() } catch (_: Exception) { }
        record = null
        // Nudge the blocking reader out of read(); release() above normally does this too.
        try { readerThread?.join(300) } catch (_: Exception) { }
        readerThread = null
        synchronized(ringLock) { ringHead = 0; ringTail = 0; ringCount = 0 }
        Log.i(TAG, "system audio capture stopped: pumped=$pumpedFrames drained=$drainedFrames underruns=$underruns")
    }

    companion object {
        private const val TAG = "NPUAgent-SysAudio"
        const val SAMPLE_RATE = 16_000
        private const val BLOCK_FRAMES = 640   // 40 ms per blocking read
        private const val RING_FRAMES = 16_000 // 1 s ring absorbs burst jitter
    }
}
