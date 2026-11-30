package com.qualcomm.localllmtest

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Hosts llama.cpp's llama-server in its own process (":llm"). A loaded HTP (Hexagon NPU) session cannot be reset
 * in-process, so "reset" means killing this process and starting a fresh one (see [EngineController]).
 * Progress is reported to the main process through [STATUS_FILE]; the server itself is polled on /health.
 */
class InferenceService : Service() {
    @Volatile private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = intent?.getStringExtra(EXTRA_MODEL).orEmpty()
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        val generation = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        if (started || model.isEmpty() || port <= 0) return START_NOT_STICKY
        started = true
        val mmproj = intent?.getStringExtra(EXTRA_MMPROJ).orEmpty()
        val modelId = intent?.getStringExtra(EXTRA_MODEL_ID).orEmpty()
        val context = intent?.getIntExtra(EXTRA_CONTEXT, 16_384) ?: 16_384
        Thread({
            writeStatus(generation, "starting", 0)
            try {
                val ok = NativeBridge.startServer(
                    model, mmproj, context, modelId, port, applicationInfo.nativeLibraryDir
                )
                if (!ok) {
                    writeStatus(generation, "exited", -1, "llama-server 启动参数无效")
                    return@Thread
                }
                while (NativeBridge.isRunning()) Thread.sleep(300)
                writeStatus(generation, "exited", NativeBridge.exitCode())
            } catch (e: Throwable) {
                Log.e(TAG, "llama-server failed", e)
                writeStatus(generation, "exited", -2, e.message ?: e.javaClass.simpleName)
            }
        }, "llama-server-launcher").start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (started) runCatching { NativeBridge.stopServer() }
        super.onDestroy()
    }

    private fun writeStatus(generation: String, state: String, code: Int, error: String = "") {
        runCatching {
            File(filesDir, STATUS_FILE).writeText(
                JSONObject().put("token", generation).put("state", state).put("code", code).put("error", error).toString()
            )
        }
    }

    companion object {
        private const val TAG = "InferenceService"
        const val STATUS_FILE = "engine_status.json"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_PORT = "port"
        const val EXTRA_MODEL = "model"
        const val EXTRA_MMPROJ = "mmproj"
        const val EXTRA_MODEL_ID = "model_id"
        const val EXTRA_CONTEXT = "context"
    }
}
