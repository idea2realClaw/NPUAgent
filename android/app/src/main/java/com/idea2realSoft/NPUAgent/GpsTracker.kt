package com.idea2realSoft.NPUAgent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Continuous GPS track recorder for the "打开GPS跟踪" setting.
 *
 * Samples are appended to /sdcard/NPUAgent/GPSTrack/GPSTrack_YYYY_MM_DD_N.gpx via the SAF tree
 * grant (app-private files/Memory/ is only a fallback). YYYY_MM_DD is the recording start date
 * and N is the sequence number of that recording on the same date (1, 2, 3, ...). One
 * enable/disable cycle writes to exactly one file: disabling and re-enabling starts a new file;
 * keeping it on keeps appending to the same file. Listener callbacks run on a dedicated
 * HandlerThread: location updates never block the UI thread or the local HTTP threads.
 */
internal object GpsTracker {
    private const val TAG = "NPUAgent-Gps"
    // A time-based cadence (rather than a distance threshold) keeps a stationary device from
    // producing an empty track file, while leaving the phone free to sleep between fixes.
    private const val MIN_TIME_MS = 4_000L
    private const val MIN_DISTANCE_M = 0f
    private const val GPX_CLOSE = "    </trkseg>\n  </trk>\n</gpx>\n"

    private val lock = Any()
    private val dateFormat = SimpleDateFormat("yyyy_MM_dd", Locale.ROOT)
    private val isoTimeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)
    private val filePattern = Regex("^GPSTrack_\\d{4}_\\d{2}_\\d{2}_(\\d+)\\.gpx$")

    @Volatile private var enabled = false
    private var appContext: Context? = null
    private var handlerThread: HandlerThread? = null
    private var writer: java.io.Writer? = null
    private var currentStamp = ""
    private var currentPath = ""
    private var currentDisplayPath = ""
    private var pointCount = 0
    private var lastFixMs = 0L
    private var lastError = ""

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            synchronized(lock) { appendLocked(location) }
        }

        @Suppress("DEPRECATION")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun isEnabled(): Boolean = enabled

    @SuppressLint("MissingPermission")
    @Synchronized
    fun enable(context: Context): String {
        appContext = context.applicationContext
        if (enabled) return statusJson()

        val app = appContext ?: return errorJson("应用上下文不可用")
        if (!hasLocationPermission(app)) {
            return errorJson("定位权限未授予；请在 App 启动时允许位置权限")
        }
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return errorJson("LocationManager 不可用")

        val fine = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val providers = ArrayList<String>()
        if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            providers.add(LocationManager.GPS_PROVIDER)
        }
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            providers.add(LocationManager.NETWORK_PROVIDER)
        }
        if (providers.isEmpty()) return errorJson("设备定位服务已关闭；请开启 GPS 或网络定位")

        val thread = HandlerThread("NPUAgent-GpsTrack").apply { start() }
        handlerThread = thread
        var registered = 0
        for (provider in providers) {
            try {
                lm.requestLocationUpdates(provider, MIN_TIME_MS, MIN_DISTANCE_M, listener, thread.looper)
                registered++
            } catch (e: SecurityException) {
                Log.w(TAG, "location updates denied for $provider: ${e.message}")
            }
        }
        if (registered == 0) {
            thread.quit()
            handlerThread = null
            return errorJson("系统拒绝定位订阅，请检查位置权限")
        }

        enabled = true
        lastError = ""
        lastFixMs = 0L
        // Fix the file name for this session: start date + next sequence number for that date.
        // It stays the same until disable(), even across minute/day boundaries.
        synchronized(lock) {
            currentStamp = nextStampLocked(app)
            // Pre-create a valid, closed GPX document even before the first fix arrives.
            openForStampLocked(app, currentStamp)
            closeWriterLocked()
        }
        // Seed with a cached fix (forced, bypassing the 4s gap); listener points follow.
        for (provider in providers) {
            try {
                lm.getLastKnownLocation(provider)?.let { synchronized(lock) { appendLocked(it, force = true) } }
            } catch (_: SecurityException) { }
        }
        Log.i(TAG, "GPS tracking enabled via ${providers.joinToString("/")}; file=$currentPath")
        return statusJson()
    }

    @Synchronized
    fun disable(): String {
        if (!enabled) return statusJson()
        val lm = appContext?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        try {
            lm?.removeUpdates(listener)
        } catch (_: SecurityException) { }
        synchronized(lock) { closeWriterLocked() }
        handlerThread?.quitSafely()
        handlerThread = null
        enabled = false
        Log.i(TAG, "GPS tracking disabled; file=$currentPath points=$pointCount")
        return statusJson()
    }

    fun statusJson(): String = synchronized(lock) {
        JSONObject()
            .put("ok", true)
            .put("enabled", enabled)
            .put("active", enabled)
            .put("points", pointCount)
            .put("path", currentDisplayPath)
            .put("error", lastError)
            .toString()
    }

    private fun errorJson(message: String): String {
        lastError = message
        return JSONObject()
            .put("ok", false)
            .put("enabled", false)
            .put("active", false)
            .put("points", pointCount)
            .put("path", currentDisplayPath)
            .put("error", message)
            .toString()
    }

    private fun hasLocationPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * Returns "<startDate>_<N>" where startDate is today's yyyy_MM_dd and N is one higher than
     * the largest existing sequence for that date. Old minute-stamped names do not match the
     * numeric-suffix pattern, so they are ignored. Must be called while holding [lock].
     */
    private fun nextStampLocked(app: Context): String {
        val date = dateFormat.format(Date())
        val prefix = "GPSTrack_${date}_"
        var maxSeq = 0
        val gpsDir = ExternalStorage.gpsDir(app)
        if (gpsDir != null) {
            for (doc in gpsDir.listFiles()) {
                val name = doc.name ?: continue
                if (!name.startsWith(prefix) || !name.endsWith(".gpx")) continue
                val seq = filePattern.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (seq > maxSeq) maxSeq = seq
            }
        } else {
            val dir = File(app.filesDir, "Memory")
            dir.listFiles()?.forEach { file ->
                val name = file.name
                if (!name.startsWith(prefix) || !name.endsWith(".gpx")) return@forEach
                val seq = filePattern.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                if (seq > maxSeq) maxSeq = seq
            }
        }
        return "${date}_${maxSeq + 1}"
    }

    /** Must be called while holding [lock]. */
    private fun appendLocked(location: Location, force: Boolean = false) {
        val app = appContext ?: return
        // Global 4s cadence across all providers; force=true lets the first cached fix through.
        val now = System.currentTimeMillis()
        if (!force && lastFixMs > 0L && now - lastFixMs < MIN_TIME_MS) return
        lastFixMs = now
        // One enable/disable cycle = one file. Reopen only if a previous close left no writer.
        if (writer == null) {
            openForStampLocked(app, currentStamp)
        }
        val writer = writer ?: return
        val lat = String.format(Locale.ROOT, "%.7f", location.latitude)
        val lon = String.format(Locale.ROOT, "%.7f", location.longitude)
        val time = isoTimeFormat.format(Date(location.time))
        writer.write("    <trkpt lat=\"$lat\" lon=\"$lon\">\n")
        if (location.hasAltitude()) {
            writer.write("      <ele>${String.format(Locale.ROOT, "%.2f", location.altitude)}</ele>\n")
        }
        writer.write("      <time>$time</time>\n")
        writer.write("    </trkpt>\n")
        writer.flush()
        pointCount++
        // Close the document after every fix. Reopening for the next point strips the closing
        // tags and writes them back, so the GPX file stays valid even if the process is killed.
        closeWriterLocked()
    }

    /** Must be called while holding [lock]. */
    private fun openForStampLocked(app: Context, stamp: String) {
        closeWriterLocked()
        val name = "GPSTrack_$stamp.gpx"
        currentStamp = stamp
        val gpsDir = ExternalStorage.gpsDir(app)
        if (gpsDir != null) {
            val doc = gpsDir.findFile(name) ?: gpsDir.createFile("application/octet-stream", name)
            if (doc == null) {
                lastError = "无法在 /sdcard/NPUAgent/GPSTrack 创建 GPX 文件"
                return
            }
            currentPath = doc.uri.toString()
            currentDisplayPath = "${ExternalStorage.DISPLAY_PATH}/GPSTrack/$name"
            val existing = app.contentResolver.openInputStream(doc.uri)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val trimmed = existing.trimEnd()
            val stripped = if (trimmed.endsWith(GPX_CLOSE.trimEnd())) {
                trimmed.removeSuffix(GPX_CLOSE.trimEnd()) + "\n"
            } else ""
            app.contentResolver.openOutputStream(doc.uri, "wt")?.use {
                it.write(stripped.toByteArray(Charsets.UTF_8))
            }
            writer = app.contentResolver.openOutputStream(doc.uri, "wa")?.bufferedWriter(Charsets.UTF_8)
            if (stripped.isEmpty()) writeHeaderLocked(stamp)
            return
        }

        val dir = File(app.filesDir, "Memory").apply { mkdirs() }
        val file = File(dir, name)
        currentPath = file.absolutePath
        currentDisplayPath = "Memory/$name"
        if (file.exists()) {
            val text = file.readText(Charsets.UTF_8)
            val trimmed = text.trimEnd()
            file.writeText(
                if (trimmed.endsWith(GPX_CLOSE.trimEnd())) trimmed.removeSuffix(GPX_CLOSE.trimEnd()) + "\n" else "",
                Charsets.UTF_8
            )
        }
        val append = file.exists() && file.length() > 0
        writer = java.io.FileOutputStream(file, append).bufferedWriter(Charsets.UTF_8)
        if (!append) writeHeaderLocked(stamp)
    }

    /** Must be called while holding [lock]. */
    private fun writeHeaderLocked(stamp: String) {
        writer?.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        writer?.write("<gpx version=\"1.1\" creator=\"NPUAgent\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        writer?.write("  <trk><name>GPSTrack_$stamp</name>\n    <trkseg>\n")
        writer?.flush()
    }

    /** Must be called while holding [lock]. */
    private fun closeWriterLocked() {
        val active = writer ?: return
        try {
            active.write(GPX_CLOSE)
            active.flush()
        } catch (e: Exception) {
            Log.w(TAG, "failed to close GPX file: ${e.message}")
        } finally {
            try { active.close() } catch (_: Exception) { }
            writer = null
        }
    }
}
