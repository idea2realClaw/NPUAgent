package com.idea2realSoft.NPUAgent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * adb-triggerable QNN ASR self-test (diagnostic only).
 *   adb shell am broadcast -a com.idea2realSoft.NPUAgent.QNN_SELFTEST
 * Result written to /sdcard/qnn_selftest.txt and logcat tag NPUAgent-QnnAsr.
 */
class QnnSelfTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val out = File("/sdcard/qnn_selftest.txt")
        val sb = StringBuilder("=== QNN SELFTEST ===\n")
        fun log(s: String) {
            sb.append(s).append('\n')
            Log.i("NPUAgent-QnnAsr", s)
        }
        try {
            log("supported=" + QnnAsr.isSupported())
            log("init=" + QnnAsr.init(context.applicationContext))
            val testWav = intent.getStringExtra("wav") ?: "/sdcard/NPUAgent/models/qnn/test.wav"
            log("wav=$testWav exists=" + File(testWav).exists())
            if (File(testWav).exists()) {
                log("transcribe=" + QnnAsr.transcribe(testWav))
            }
        } catch (e: Throwable) {
            log("FATAL " + e.stackTraceToString())
        } finally {
            try {
                FileOutputStream(out, false).use { it.write(sb.toString().toByteArray()) }
            } catch (e: Exception) {
                Log.w("NPUAgent-QnnAsr", "write result failed: ${e.message}")
            }
        }
    }
}
