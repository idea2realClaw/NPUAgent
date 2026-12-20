package com.idea2realSoft.NPUAgent

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import java.io.File

/**
 * Diagnostic activity: probe a single QNN context binary with the raw QNN C API
 * and dump its graph/tensor metadata to logcat + the UI.
 *
 * adb shell am start -n com.idea2realSoft.NPUAgent/.QnnProbeActivity \
 *   --es bin /data/user/0/com.idea2realSoft.NPUAgent/files/zipformer_streaming/encoder.bin
 */
class QnnProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "QNN probe running..."
            textSize = 12f
            setPadding(16, 16, 16, 16)
        }
        setContentView(tv)

        val libDir = applicationInfo.nativeLibraryDir
        val bin = intent.getStringExtra("bin")
            ?: File(filesDir, "zipformer_streaming/encoder.bin").absolutePath

        Thread({
            val result = try {
                QnnStreamJni.probe(libDir, bin)
            } catch (t: Throwable) {
                "EXCEPTION: ${t.javaClass.name}: ${t.message}\n${t.stackTrace.joinToString("\n")}"
            }
            android.util.Log.i("NPUAgent-QnnProbe", result)
            Handler(Looper.getMainLooper()).post { tv.text = result }
        }, "qnn-probe").apply { isDaemon = true }.start()
    }
}
