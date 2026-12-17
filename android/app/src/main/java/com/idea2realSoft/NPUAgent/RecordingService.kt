package com.idea2realSoft.NPUAgent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Foreground service dedicated to long recordings.
 *
 * Why this exists: starting with Android 10/14, the microphone is a while-in-use resource. An
 * AudioRecord running on a plain background thread is throttled or suspended as soon as the
 * screen turns off / the app leaves the foreground (typically ~10 s on aggressive OEM skins,
 * even when "background activity" is allowed in settings). Declaring a foreground service with
 * the `microphone` type is the supported way to keep capturing audio in that state.
 *
 * Power: a PARTIAL_WAKE_LOCK is held ONLY while this service is alive (i.e. while an actual
 * recording is in progress). It is released in onDestroy(), so screen-off / Doze cannot pause
 * the capture loop, but the phone can still sleep normally the moment recording stops.
 */
class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        acquireWakeLock()
        startAsForeground()
        Log.i(TAG, "recording foreground service started (mic + partial wake lock)")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        // Not STICKY: a recording that survives process death would be unusable anyway;
        // AudioRecorder explicitly restarts this service for every new take.
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "录音常驻", NotificationManager.IMPORTANCE_LOW).apply {
                description = "长时间录音时保持麦克风采集不中断；停止录音后立即结束"
            }
        )
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("NPUAgent 正在录音")
            .setContentText("麦克风采集中 · 点此返回应用停止")
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(FOREGROUND_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NPUAgent:Recording").apply {
            setReferenceCounted(false)
            // Unbounded while the service lives; released in onDestroy(). Do not add a timeout:
            // long meetings must not silently stop capturing after the timeout expires.
            acquire()
        }
    }

    override fun onDestroy() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) { }
        wakeLock = null
        super.onDestroy()
        Log.i(TAG, "recording foreground service stopped")
    }

    companion object {
        private const val TAG = "NPUAgent-RecFgs"
        private const val CHANNEL_ID = "app_recording"
        private const val FOREGROUND_ID = 1003
        const val ACTION_STOP = "com.idea2realSoft.NPUAgent.RECORDING_STOP"

        /** Must be called from the UI tap that starts AudioRecord (while-in-use permission). */
        fun start(context: Context) {
            if (checkSelfPermission(context) != PackageManager.PERMISSION_GRANTED) {
                throw IllegalStateException("RECORD_AUDIO 权限未授予，无法启动录音前台服务")
            }
            val intent = Intent(context, RecordingService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecordingService::class.java).setAction(ACTION_STOP))
        }

        private fun checkSelfPermission(context: Context): Int =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
    }
}
