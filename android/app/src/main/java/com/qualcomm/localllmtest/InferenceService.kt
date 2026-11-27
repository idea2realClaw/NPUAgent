package com.qualcomm.localllmtest

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Hosts the GenieX engine in its own process (":llm"). A used GenieX/ggml-hexagon context cannot be reset or
 * re-created in-process, so "reset" means killing this process and starting a fresh one (see [EngineController]).
 */
class InferenceService : Service() {
    private var engine: GenieXInferenceServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (engine == null && token.isNotEmpty() && port > 0) {
            engine = GenieXInferenceServer(applicationContext, port).also {
                it.engineToken = token
                try { it.startHttp() } catch (e: Exception) { Log.e("InferenceService", "engine HTTP start failed", e) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        engine?.let { runCatching { it.stopModel() } }
        engine = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TOKEN = "token"
        const val EXTRA_PORT = "port"
    }
}
