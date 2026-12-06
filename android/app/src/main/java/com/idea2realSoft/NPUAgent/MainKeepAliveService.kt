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
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Foreground service that runs in the MAIN process (no android:process attribute). It keeps the
 * WebView UI, the public API proxy (EngineController on :18181) and the local UI server (:18690)
 * resident. InferenceService is a separate foreground service in :llm that keeps the loaded HTP
 * model alive; without this one, Android can reclaim the main process on screen-off / long
 * background, killing the proxy port while the model survives — which the user sees as
 * "connection failed, please reload the model" even though the model never left memory.
 *
 * It also hosts the optional GPS track recorder. When tracking is on, the foreground service
 * declares the `location` type so background fixes are allowed without a permanent wake lock.
 */
class MainKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val tracking = getSharedPreferences("local_llm", MODE_PRIVATE)
            .getBoolean(PREF_GPS_TRACKING, false)
        if (tracking) applyGpsState(true)
        startAsForeground(trackingAllowed(tracking))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_GPS_STATE) {
            val enabled = intent.getBooleanExtra(EXTRA_GPS_ENABLED, false)
            getSharedPreferences("local_llm", MODE_PRIVATE).edit()
                .putBoolean(PREF_GPS_TRACKING, enabled).apply()
            applyGpsState(enabled)
            startAsForeground(trackingAllowed(enabled))
        }
        return START_STICKY
    }

    private fun applyGpsState(enabled: Boolean) {
        if (enabled) {
            val result = org.json.JSONObject(GpsTracker.enable(applicationContext))
            if (!result.optBoolean("ok")) {
                Log.w(TAG, "GPS tracking could not start: ${result.optString("error")}")
            }
        } else {
            GpsTracker.disable()
        }
    }

    private fun trackingAllowed(prefEnabled: Boolean): Boolean {
        if (!prefEnabled) return false
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "界面常驻", NotificationManager.IMPORTANCE_MIN).apply {
                description = "保持界面与本地 API 常驻，避免锁屏后重新加载模型"
            }
        )
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(gpsTracking: Boolean): Notification {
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
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("NPUAgent")
            .setContentText(if (gpsTracking) "界面与本地服务常驻 · GPS 跟踪中" else "界面与本地服务常驻")
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(Notification.PRIORITY_MIN)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun startAsForeground(gpsTracking: Boolean) {
        val notification = buildNotification(gpsTracking)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                (if (gpsTracking) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            ServiceCompat.startForeground(this, FOREGROUND_ID, notification, types)
        } else {
            startForeground(FOREGROUND_ID, notification)
        }
    }

    override fun onDestroy() {
        // Close the current GPX document cleanly. The persisted setting re-enables tracking when
        // Android recreates this service (or when the app is relaunched).
        GpsTracker.disable()
        super.onDestroy()
    }

    companion object {
        const val TAG = "MainKeepAliveService"
        const val CHANNEL_ID = "app_keepalive"
        const val FOREGROUND_ID = 1002
        const val PREF_GPS_TRACKING = "gps_tracking_enabled"
        const val ACTION_GPS_STATE = "com.idea2realSoft.NPUAgent.GPS_STATE"
        const val EXTRA_GPS_ENABLED = "gps_enabled"
    }
}
