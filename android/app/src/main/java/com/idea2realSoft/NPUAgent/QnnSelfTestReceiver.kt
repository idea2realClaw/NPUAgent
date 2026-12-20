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
            log("SenseVoice 文件 ASR 已禁用：本版本仅使用 ZipFormer 实时识别。")
            log("ZipFormer 模型可用=" + ZipformerNpuStreamAsr.isAvailable(context.applicationContext))
            log("请使用 ZipformerStreamSelfTestActivity 或麦克风录音键验证实时识别。")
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
