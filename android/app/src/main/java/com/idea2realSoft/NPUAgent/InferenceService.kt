package com.idea2realSoft.NPUAgent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import java.io.File

/**
 * Hosts llama.cpp's llama-server in its own process (":llm"). A loaded HTP (Hexagon NPU) session cannot be reset
 * in-process, so "reset" means killing this process and starting a fresh one (see [EngineController]).
 * Progress is reported to the main process through [STATUS_FILE]; the server itself is polled on /health.
 *
 * Runs as a foreground service so Android keeps the process at the highest possible priority: the loaded model
 * and its HTP session survive screen-off / Doze and are not reclaimed under memory pressure. No wake lock is
 * held while idle — the device is free to enter deep sleep on screen-off. The liveness check below runs slowly
 * (once a minute) purely to detect a crashed server; a tight loop here would keep the CPU awake and heat the
 * phone all night.
 */
class InferenceService : Service() {
    @Volatile private var started = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startAsForeground()
        // Wake lock is acquired on demand by EngineController while a request is in flight, not held forever:
        // a permanent PARTIAL_WAKE_LOCK would keep the CPU awake and drain the battery while the phone is idle.
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Volatile private var currentGeneration = ""
    @Volatile private var currentPowerMode = "burst"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = intent?.getStringExtra(EXTRA_MODEL).orEmpty()
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        val generation = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        val prefs = getSharedPreferences("local_llm", MODE_PRIVATE)
        if (model.isEmpty() || port <= 0) {
            // No extras means Android re-launched us after EngineController force-killed this
            // process. During an intentional stop that resurrection is unwanted: an empty :llm
            // process comes back and keeps re-occupying the inference port, so killEngine() can
            // never observe a free port and the next load reports "端口仍被占用". We distinguish
            // intentional stops (flag set by killEngine) from genuine system reclaim (flag clear):
            // intentional -> tear down for good; reclaim -> stay sticky so the model can be reloaded.
            if (prefs.getBoolean(PREF_INTENTIONAL_STOP, false)) {
                Log.i(TAG, "Intentional stop in progress; declining sticky restart")
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        // A real load intent: clear the stop flag so later system reclaims are sticky again.
        prefs.edit().putBoolean(PREF_INTENTIONAL_STOP, false).apply()
        // A real load intent must ALWAYS start the server, even if this service process survived a failed
        // stop with started=true. The old `if (started) return` silently swallowed such loads and left
        // startAndWait waiting for a /health that never came.
        if (generation == currentGeneration && started && NativeBridge.isRunning()) return START_STICKY
        val mmproj = intent?.getStringExtra(EXTRA_MMPROJ).orEmpty()
        val modelId = intent?.getStringExtra(EXTRA_MODEL_ID).orEmpty()
        val context = intent?.getIntExtra(EXTRA_CONTEXT, 16_384) ?: 16_384
        val powerMode = intent?.getStringExtra(EXTRA_POWER_MODE) ?: "burst"
        currentGeneration = generation
        currentPowerMode = powerMode
        Thread({
            // Stop any old native server in this process before binding the new one; without this a
            // surviving thread can keep the port and cause "couldn't bind HTTP server socket".
            if (started) runCatching { NativeBridge.stopServer() }
            started = true
            writeStatus(generation, "starting", 0)
            try {
                val ok = NativeBridge.startServer(
                    model, mmproj, context, modelId, port, applicationInfo.nativeLibraryDir, powerMode
                )
                if (!ok) {
                    val detail = runCatching { NativeBridge.lastStartError() }.getOrNull().orEmpty()
                    writeStatus(
                        generation, "exited", -1,
                        detail.ifBlank { "llama-server 启动失败：端口 $port 被占用或启动参数无效" }
                    )
                    return@Thread
                }
                // Slow liveness poll: a 300ms loop kept the CPU awake all night and heated the phone.
                // Once a minute is enough to notice a crashed llama-server and write the exited status.
                while (NativeBridge.isRunning()) Thread.sleep(LIVENESS_POLL_INTERVAL_MS)
                writeStatus(generation, "exited", NativeBridge.exitCode())
            } catch (e: Throwable) {
                Log.e(TAG, "llama-server failed", e)
                writeStatus(generation, "exited", -2, e.message ?: e.javaClass.simpleName)
            }
        }, "llama-server-launcher").start()
        // If the OS ever reclaims the process, restart it so the model can be reloaded automatically.
        return START_STICKY
    }

    override fun onDestroy() {
        if (started) runCatching { NativeBridge.stopServer() }
        super.onDestroy()
    }

    // --- foreground notification -------------------------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, "本地推理服务", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "保持端侧模型常驻，锁屏后继续提供推理" }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(this, 0, intent, flags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("LocalLLMTest 推理服务")
            .setContentText("模型常驻中 · 锁屏后继续工作")
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, FOREGROUND_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(FOREGROUND_ID, notification)
        }
    }

    private fun writeStatus(generation: String, state: String, code: Int, error: String = "") {
        runCatching {
            File(filesDir, STATUS_FILE).writeText(
                JSONObject().put("token", generation).put("state", state).put("code", code)
                    .put("error", error).put("power_mode", currentPowerMode).toString()
            )
        }
    }

    companion object {
        private const val TAG = "InferenceService"
        private const val CHANNEL_ID = "llm_inference"
        private const val FOREGROUND_ID = 1001
        private const val LIVENESS_POLL_INTERVAL_MS = 60_000L
        const val STATUS_FILE = "engine_status.json"
        /** Set by EngineController.killEngine() while an intentional stop is in flight. */
        const val PREF_INTENTIONAL_STOP = "engine_intentional_stop"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_PORT = "port"
        const val EXTRA_MODEL = "model"
        const val EXTRA_MMPROJ = "mmproj"
        const val EXTRA_MODEL_ID = "model_id"
        const val EXTRA_CONTEXT = "context"
        const val EXTRA_POWER_MODE = "power_mode"
    }
}
