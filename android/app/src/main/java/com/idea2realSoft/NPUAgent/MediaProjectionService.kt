package com.idea2realSoft.NPUAgent

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Foreground service of type `mediaProjection`, required by Android 14 (API 34)+.
 *
 * Before API 34 an app could call MediaProjectionManager.getMediaProjection() straight from
 * Activity.onActivityResult(). Since API 34 that throws SecurityException unless a foreground
 * service declaring the `mediaProjection` type is running AND the user has already granted the
 * consent intent (createScreenCaptureIntent()). The correct order is:
 *   1. Activity shows the consent dialog (createScreenCaptureIntent) -> result delivered here;
 *   2. This service starts as a foreground service of type mediaProjection;
 *   3. Only then getMediaProjection(resultCode, data) is called and handed to SystemAudioCapture.
 *
 * The service lives in the main process (no android:process) so the attached SystemAudioCapture
 * is the very object AudioRecorder reads from. The JS-facing result is delivered through
 * [onResult], which MainActivity sets before starting the service.
 */
class MediaProjectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private var projection: MediaProjection? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseAll()
            stopSelf()
            return START_NOT_STICKY
        }

        // Honor the Android 14 ordering: become a mediaProjection FGS before obtaining it.
        startAsForeground()

        val rc = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        val detail = try {
            if (rc == Activity.RESULT_OK && data != null) {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val p = mpm.getMediaProjection(rc, data)
                if (p == null) {
                    "{\"ok\":false,\"error\":\"无法获取媒体投影\"}"
                } else {
                    projection = p
                    p.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() {
                            // User/system revoked the projection from the system UI.
                            AudioRecorder.setSystemAudioCapture(null)
                            active = false
                            postResult("{\"ok\":false,\"cancelled\":true,\"error\":\"系统投影已被停止\"}")
                            stopSelf()
                        }
                    }, mainHandler)
                    AudioRecorder.setSystemAudioCapture(SystemAudioCapture(p))
                    active = true
                    Log.i(TAG, "media projection acquired; system audio capture attached")
                    "{\"ok\":true,\"enabled\":true}"
                }
            } else {
                "{\"ok\":false,\"cancelled\":true}"
            }
        } catch (e: Exception) {
            "{\"ok\":false,\"error\":${org.json.JSONObject.quote(e.message ?: "授权失败")}}"
        }

        postResult(detail)
        // Nothing to keep alive when the grant failed or was cancelled.
        if (!detail.contains("\"ok\":true")) {
            releaseAll()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun postResult(json: String) {
        mainHandler.post { onResult?.invoke(json) }
    }

    private fun releaseAll() {
        AudioRecorder.setSystemAudioCapture(null)
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        active = false
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "系统音捕获", NotificationManager.IMPORTANCE_LOW).apply {
                description = "捕获其他应用播放的声音，与麦克风混录（Android 14 媒体投影前台服务）"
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
            .setContentTitle("NPUAgent 系统音已授权")
            .setContentText("正在捕获播放声 · 点此返回应用关闭")
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(FOREGROUND_ID, notification)
        }
    }

    override fun onDestroy() {
        releaseAll()
        super.onDestroy()
        Log.i(TAG, "mediaProjection foreground service destroyed")
    }

    companion object {
        private const val TAG = "NPUAgent-MPFgs"
        private const val CHANNEL_ID = "app_sysaudio_projection"
        private const val FOREGROUND_ID = 1004
        const val ACTION_START = "com.idea2realSoft.NPUAgent.SYSAUDIO_START"
        const val ACTION_STOP = "com.idea2realSoft.NPUAgent.SYSAUDIO_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        /** Set by MainActivity so the service can dispatch the sysaudio event to the WebView. */
        @Volatile var onResult: ((String) -> Unit)? = null
        @Volatile var active = false

        /** Called from the Activity right after the consent dialog returns RESULT_OK. */
        fun start(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            active = false
            onResult = null
            context.stopService(Intent(context, MediaProjectionService::class.java).setAction(ACTION_STOP))
        }
    }
}
