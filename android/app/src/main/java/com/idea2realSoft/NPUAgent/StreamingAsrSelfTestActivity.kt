package com.idea2realSoft.NPUAgent

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView

/**
 * Diagnostic activity for the streaming QNN ASR self-test.
 * Launched via: adb shell am start -n com.idea2realSoft.NPUAgent/.StreamingAsrSelfTestActivity
 * Displays live progress and writes the full result to /sdcard/qnn_stream_selftest.txt.
 */
class StreamingAsrSelfTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "Streaming QNN ASR self-test running...\nsee /sdcard/qnn_stream_selftest.txt"
            textSize = 14f
            setPadding(24, 24, 24, 24)
        }
        setContentView(tv)
        val wav = intent.getStringExtra("wav") ?: "/sdcard/NPUAgent/models/qnn/test.wav"
        val receiver = StreamingAsrSelfTest()
        val inIntent = android.content.Intent().putExtra("wav", wav)
        Thread({
            receiver.onReceive(applicationContext, inIntent)
            Handler(Looper.getMainLooper()).post {
                tv.text = "DONE — see /sdcard/qnn_stream_selftest.txt"
            }
        }, "stream-asr-test-activity").apply { isDaemon = true }.start()
    }
}
