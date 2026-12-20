package com.idea2realSoft.NPUAgent

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("local_llm", MODE_PRIVATE) }
    private val inference by lazy { EngineController(applicationContext, API_PORT, ENGINE_PORT, apiToken) }
    private val workspace by lazy { WorkspaceFiles(this, prefs) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val memoryStatusUpdater = object : Runnable {
        override fun run() {
            updateMemoryStatus()
            mainHandler.postDelayed(this, MEMORY_REFRESH_INTERVAL_MS)
        }
    }

    private lateinit var status: TextView
    private lateinit var memoryStatus: TextView
    private lateinit var modelInfo: TextView
    private lateinit var progress: ProgressBar
    private lateinit var loadButton: Button
    private lateinit var nativeHeader: LinearLayout
    private lateinit var webView: WebView
    private var helperServer: LocalWebServer? = null
    private var imageCallback: android.webkit.ValueCallback<Array<Uri>>? = null
    private var serverReady = false
    private var webRetryCount = 0
    private val uiUrl = "http://127.0.0.1:$UI_PORT/"
    private var contextSize = 16_384
    private var workspaceUri: Uri? = null

    private companion object {
        // Keep it process-scoped so a recreated Activity cannot disagree with the local server.
        private val apiToken = java.util.UUID.randomUUID().toString()
        const val REQ_MODEL = 100
        const val REQ_MMPROJ = 101
        const val REQ_IMAGE = 102
        const val REQ_HISTORY_DB = 103
        const val REQ_BIOGRAPHY_DB = 104
        const val REQ_WORKSPACE = 105
        const val REQ_NOTIFICATION = 106
        const val REQ_LOCATION_MEDIA = 107
        const val REQ_STORAGE = 109
        const val REQ_RECORD_AUDIO = 110
        const val REQ_MEDIA_PROJECTION = 111
        const val UI_PORT = 18690
        const val API_PORT = 18181
        const val GPS_TRACKING_PREF = "gps_tracking_enabled"
        const val ENGINE_PORT = 18182
        const val MEMORY_REFRESH_INTERVAL_MS = 2_000L
        const val MEMORY_GREEN_THRESHOLD_BYTES = 6L * 1024L * 1024L * 1024L
        const val WEB_LOAD_MAX_RETRIES = 5
        const val WEB_LOAD_RETRY_DELAY_MS = 800L
        const val WEB_SERVER_MAX_RETRIES = 4
        const val WEB_SERVER_RETRY_DELAY_MS = 600L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Chaquopy requires explicit start in a plain Activity (not PyApplication).
        // This App is not a PyApplication, so init the embedded CPython here.
        try {
            com.chaquo.python.Python.start(com.chaquo.python.android.AndroidPlatform(applicationContext))
        } catch (_: Exception) {
            // Already started (e.g. process recreation) — safe to ignore.
        }
        // NOTE: vendor OpenCL cannot be dlopen'd from a normal app's classloader namespace
        // (verified on device 2026-12-15); ASR uses whisper.cpp's Vulkan backend instead.
        // libwhisper_asr.so is loaded lazily by WhisperAsr.init() on first use.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        contextSize = prefs.getInt("context_size", 16_384).coerceIn(12_288, 32_768)
        workspaceUri = prefs.getString("workspace_uri", null)?.let(Uri::parse)
        ensureNpuAgentStorage()
        // 本地诊断日志：GPS/天地图 + NPU ASR 问题定位，落盘到 NPUAgent/log/log_YYYY_MM_DD_N.txt
        DiagnosticLog.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff101318.toInt())
        }
        nativeHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val statusTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val navigationBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val keyboardBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val extraSpace = dp(20)
            view.setPadding(0, statusTop + extraSpace, 0, maxOf(navigationBottom, keyboardBottom) + extraSpace)
            insets
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        status = TextView(this).apply {
            text = "准备本机推理服务…"
            setTextColor(0xffe7eaf0.toInt())
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedStatusBackground(0xff1b2230.toInt(), 0xff3a4658.toInt())
        }
        statusRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        memoryStatus = TextView(this).apply {
            text = "可用内存 --.- GB"
            textSize = 12f
            maxLines = 1
            gravity = Gravity.CENTER
            minWidth = dp(132)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedStatusBackground(0xff332b1b.toInt(), 0xff8b682d.toInt())
            setTextColor(0xffffcc80.toInt())
            contentDescription = "系统可用内存"
        }
        statusRow.addView(memoryStatus, LinearLayout.LayoutParams(-2, -2))
        nativeHeader.addView(statusRow, LinearLayout.LayoutParams(-1, -2))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(2), dp(6), dp(4))
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(controls)
        }
        nativeHeader.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        addButton(controls, "导入 GGUF") { chooseDocument(REQ_MODEL) }
        addButton(controls, "导入 mmproj") { chooseDocument(REQ_MMPROJ) }
        // The button doubles as load/stop: when a model is resident the label becomes "停止模型",
        // so the click must stop it, not re-enter the reload confirm dialog (which made "stop" seem stuck).
        loadButton = addButton(controls, "加载模型") { if (serverReady) stopModel() else loadModel() }
        val contextButton = addButton(controls, "上下文 ${contextSize / 1024}K ▾") { }
        contextButton.minimumWidth = dp(136)
        contextButton.contentDescription = "设置上下文长度，当前 ${contextSize / 1024}K"
        fun updateContextButton() {
            contextButton.text = "上下文 ${contextSize / 1024}K ▾"
            contextButton.contentDescription = "设置上下文长度，当前 ${contextSize / 1024}K"
        }
        fun applyContextSize(requested: Int, reload: Boolean) {
            contextSize = requested
            prefs.edit().putInt("context_size", contextSize).apply()
            updateContextButton()
            if (reload) startModelLoad() else updateConfigStatus()
        }
        contextButton.setOnClickListener {
            val values = intArrayOf(12_288, 16_384, 32_768)
            val labels = arrayOf("12K tokens", "16K tokens", "32K tokens")
            AlertDialog.Builder(this)
                .setTitle("选择上下文长度")
                .setSingleChoiceItems(labels, values.indexOf(contextSize).coerceAtLeast(0)) { dialog, which ->
                    dialog.dismiss()
                    val requested = values[which]
                    if (requested == contextSize) return@setSingleChoiceItems
                    if (serverReady) {
                        AlertDialog.Builder(this)
                            .setTitle("更改上下文长度")
                            .setMessage("更改上下文需要重新加载模型，8GB 设备使用 32K 可能内存不足。继续吗？")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("重新加载") { _, _ -> applyContextSize(requested, reload = true) }
                            .show()
                    } else {
                        applyContextSize(requested, reload = false)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        val toolsForwardButton = addButton(controls, "→") { }
        toolsForwardButton.contentDescription = "向右显示工作目录和数据库导入工具"

        val workspaceButton = addButton(controls, "工作目录") { chooseWorkspace() }
        toolsForwardButton.setOnClickListener {
            scroll.smoothScrollTo((workspaceButton.left - dp(8)).coerceAtLeast(0), 0)
        }
        addButton(controls, "导入二十四史库") { chooseDocument(REQ_HISTORY_DB) }
        addButton(controls, "导入传记库") { chooseDocument(REQ_BIOGRAPHY_DB) }
        addButton(controls, "授权工作目录") { ExternalStorage.requestAccess(this, REQ_STORAGE) }
        addButton(controls, "所有文件访问") { requestAllFilesAccess() }
        val shellToggle = CheckBox(this).apply {
            text = "允许沙盒 Shell 工具"
            textSize = 12f
            setTextColor(0xffe7eaf0.toInt())
            isChecked = prefs.getBoolean("shell_enabled", false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("shell_enabled", checked).apply() }
        }
        controls.addView(shellToggle, LinearLayout.LayoutParams(-2, dp(44)))
        val pythonToggle = CheckBox(this).apply {
            text = "允许 Python / 邮件工具"
            textSize = 12f
            setTextColor(0xffe7eaf0.toInt())
            isChecked = prefs.getBoolean("python_enabled", false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("python_enabled", checked).apply() }
        }
        controls.addView(pythonToggle, LinearLayout.LayoutParams(-2, dp(44)))

        modelInfo = TextView(this).apply {
            setTextColor(0xffadb6c5.toInt())
            textSize = 12f
            setPadding(dp(12), dp(3), dp(12), dp(7))
        }
        nativeHeader.addView(modelInfo, LinearLayout.LayoutParams(-1, -2))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            max = 100
        }
        nativeHeader.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
        root.addView(nativeHeader, LinearLayout.LayoutParams(-1, -2))

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            addJavascriptInterface(object {
                @JavascriptInterface
                fun getApiToken(): String = apiToken

                /** HTP power mode the running engine actually started with (from its status file). */
                @JavascriptInterface
                fun getNpuPowerMode(): String = runCatching {
                    val f = java.io.File(filesDir, InferenceService.STATUS_FILE)
                    if (!f.exists()) return@runCatching ""
                    org.json.JSONObject(f.readText()).optString("power_mode", "")
                }.getOrDefault("")

                @JavascriptInterface
                fun setFocusMode(collapsed: Boolean) {
                    runOnUiThread {
                        nativeHeader.visibility = if (collapsed) View.GONE else View.VISIBLE
                    }
                }

                @JavascriptInterface
                fun showSoftKeyboard() {
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        val target = webView
                        if (!target.hasFocus()) target.requestFocus(View.FOCUS_DOWN)
                        val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                            ?: return@post
                        target.postDelayed({
                            if (!isFinishing && !isDestroyed) {
                                inputMethodManager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }, 80L)
                    }
                }

                /**
                 * Open the plain-HTTP site neverssl.com in the system browser so a Wi-Fi
                 * captive portal (guest/hotel/hotspot login) can intercept the request and
                 * present its login page. HTTPS sites bypass the portal, HTTP is required.
                 * Must be launched from the UI thread and in a NEW_TASK (called off the
                 * WebView's JS thread).
                 */
                @JavascriptInterface
                fun openWifiLogin(): String {
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://neverssl.com")).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            // Do NOT pre-check with resolveActivity(): since Android 11 (targetSdk 30+)
                            // package visibility hides other apps unless <queries> declares them, so a
                            // browser that IS installed reports null here. Just start the intent and let
                            // the system pick the default browser (or show a chooser); a genuinely missing
                            // browser throws ActivityNotFoundException, caught below.
                            startActivity(intent)
                        } catch (e: android.content.ActivityNotFoundException) {
                            Toast.makeText(
                                this@MainActivity, "没有可打开网页的浏览器", Toast.LENGTH_LONG
                            ).show()
                        } catch (e: Exception) {
                            Toast.makeText(
                                this@MainActivity, "打开 Wi-Fi 登录页失败：${e.message}", Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return org.json.JSONObject().put("ok", true).toString()
                }

                /** State of the GPS track recorder; called when the settings page loads. */
                @JavascriptInterface
                fun getGpsTracking(): String {
                    val state = org.json.JSONObject(GpsTracker.statusJson())
                    state.put("enabled", prefs.getBoolean(GPS_TRACKING_PREF, false))
                    return state.toString()
                }

                /** Toggle the "打开GPS跟踪" checkbox. Returns a JSON result for the UI to inspect. */
                @JavascriptInterface
                fun setGpsTracking(enabled: Boolean): String {
                    val fine = this@MainActivity.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    val coarse = this@MainActivity.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (enabled && !fine && !coarse) {
                        mainHandler.post { requestLocationAndMediaPermissions() }
                        return org.json.JSONObject()
                            .put("ok", false)
                            .put("error", "定位权限未授予，请在弹出的系统对话框中允许位置权限")
                            .toString()
                    }
                    prefs.edit().putBoolean(GPS_TRACKING_PREF, enabled).apply()
                    syncGpsTrackingService(enabled)
                    val result = if (enabled) {
                        GpsTracker.enable(applicationContext)
                    } else {
                        GpsTracker.disable()
                    }
                    val ok = org.json.JSONObject(result).optBoolean("ok")
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "GPS 跟踪已${if (enabled) "打开，数据写入 GPSTrack/GPS_*.gpx" else "关闭"}"
                                else "GPS 跟踪打开失败：${org.json.JSONObject(result).optString("error")}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return result
                }

                // ---- Voice recording -> on-device whisper.cpp ASR ----------------------------
                /** Diagnostic: which route can see /sdcard/NPUAgent right now. */
                @JavascriptInterface
                fun storageAccessStatus(): String = org.json.JSONObject()
                    .put("ok", true)
                    .put("saf", ExternalStorage.hasAccess(this@MainActivity))
                    .put("all_files", ExternalStorage.hasAllFilesAccess(this@MainActivity))
                    .toString()

                /** Whether the ASR native library (libwhisper_asr.so) loaded successfully. */
                @JavascriptInterface
                fun isAsrAvailable(): String = org.json.JSONObject()
                    .put("ok", true)
                    .put("supported", WhisperAsr.isAvailable())
                    .toString()

                @JavascriptInterface
                fun recordingStatus(): String = AudioRecorder.statusJson()

                /** Real-time Zipformer NPU ASR status (partial text + chunk count). */
                @JavascriptInterface
                fun zipformerStreamStatus(): String = ZipformerNpuStreamAsr.statusJson()
                    .put("enabled", AudioRecorder.isNpuAsrEnabled()).toString()

                @JavascriptInterface
                fun zipformerStreamText(): String = ZipformerNpuStreamAsr.textJson().toString()

                /** Enable/disable MeetingRecording-style live NPU ASR (default on). */
                @JavascriptInterface
                fun setNpuStreamAsr(enabled: Boolean): String {
                    AudioRecorder.setNpuAsrEnabled(enabled)
                    return org.json.JSONObject().put("ok", true).put("enabled", enabled).toString()
                }

                /** Current ASR backend: "qnn" (NPU-first, default) / "cpu" / "vulkan". */
                @JavascriptInterface
                fun asrBackend(): String = org.json.JSONObject()
                    .put("ok", true)
                    .put("backend", AsrEngine.backend(applicationContext))
                    .put("npu_supported", QnnAsr.isSupported())
                    .put("cpu_supported", WhisperAsr.isAvailable())
                    .put("platform", QnnPlatform.statusJson(applicationContext))
                    .put("model_ready", QnnAsr.statusJson(applicationContext).optBoolean("model_ready", false))
                    .toString()

                /** Switch ASR backend: 0=CPU, 1=Vulkan, 2=NPU-first (default, CPU auto-fallback). */
                @JavascriptInterface
                fun setAsrBackend(mode: Int): String {
                    AsrEngine.setMode(mode)
                    // whisper only knows CPU(0)/Vulkan(1). Mode 2 means "QNN NPU first", and its
                    // CPU fallback must stay on whisper's CPU path — never its broken hexagon mode.
                    WhisperAsr.setBackendMode(if (mode == 1) 1 else 0)
                    return org.json.JSONObject().put("ok", true)
                        .put("backend", AsrEngine.backend(applicationContext)).toString()
                }

                /** Diagnostic: platform mapping for any SoC id (no inference). */
                @JavascriptInterface
                fun qnnPlatformProbe(soc: String): String =
                    QnnPlatform.probe(soc).put("ok", true).toString()

                /** Diagnostic: run QNN (NPU) ASR self-test on a WAV path; returns init+transcribe JSON. */
                @JavascriptInterface
                fun qnnAsrSelfTest(wavPath: String): String = qnnAsrSelfTest(wavPath, "sensevoice")

                @JavascriptInterface
                fun qnnAsrSelfTest(wavPath: String, variant: String): String {
                    val sb = StringBuilder()
                    sb.append("supported=").append(QnnAsr.isSupported()).append(';')
                    sb.append("init=").append(QnnAsr.init(applicationContext, variant)).append(';')
                    sb.append("wav=").append(wavPath).append(" exists=").append(java.io.File(wavPath).exists()).append(';')
                    if (java.io.File(wavPath).exists()) sb.append("transcribe=").append(QnnAsr.transcribe(wavPath))
                    return sb.toString()
                }

                /** QNN availability + platform/model/init state without triggering inference. */
                @JavascriptInterface
                fun qnnAsrStatus(): String = QnnAsr.statusJson(applicationContext).put("ok", true).toString()

                /** Last QNN model auto-download status (idle/downloading/extracting/installing/done/error/ready). */
                @JavascriptInterface
                fun qnnModelDownloadStatus(): String = QnnModelDownloader.status()

                /** ASR transcription progress 0..100 (-1 = idle), polled by the UI. */
                @JavascriptInterface
                fun asrProgress(): String = org.json.JSONObject()
                    .put("ok", true)
                    .put("progress", AsrEngine.progress())
                    .toString()

                /** Up to 10 newest recording WAVs (+ matching ASR text) for the recordings dialog. */
                @JavascriptInterface
                fun recordingsList(): String {
                    val app = applicationContext
                    // Discard any pre-existing <5s takes before the UI builds the list, so a
                    // short recording that was "discarded" can never still show up in the dialog.
                    val pruned = Recordings.pruneShortRecordings(app, 5_000L)
                    if (pruned > 0) android.util.Log.i("NPUAgent-Rec", "pruned $pruned stale short files before listing")
                    return Recordings.listRecentJson(app, 10)
                }

                /** Switch ASR backend at runtime. useGpu=true re-enables Vulkan (may be buggy on Adreno). */
                @JavascriptInterface
                fun setAsrBackend(useGpu: Boolean): String {
                    AsrEngine.setMode(if (useGpu) 1 else 0)
                    WhisperAsr.setUseGpu(useGpu)
                    return asrBackend()
                }

                /**
                 * Re-transcribe an existing recording in /sdcard/NPUAgent/recording/ by file name
                 * (e.g. "Rec_2026_12_15_4.wav"). Useful for diagnosing backend quality without
                 * recording new audio. Runs on a background thread; result via window.onAsrResult(json).
                 */
                @JavascriptInterface
                fun transcribeRecFile(fileName: String): String {
                    val app = this@MainActivity.applicationContext
                    val rec = Recordings.findByName(app, fileName)
                    if (rec == null) {
                        return org.json.JSONObject().put("ok", false)
                            .put("error", "录音文件不存在：$fileName").toString()
                    }
                    val ctx = app
                    val uri = rec.uriString
                    Thread({
                        try {
                            val asrJson = org.json.JSONObject(AsrEngine.transcribeToTxt(ctx, uri))
                            asrJson.put("file", fileName)
                            asrJson.put("source", "retranscribe")
                            val payload = asrJson.toString()
                            mainHandler.post {
                                if (!isFinishing && !isDestroyed) {
                                    webView.evaluateJavascript("window.onAsrResult($payload)", null)
                                }
                            }
                        } catch (e: Throwable) {
                            val err = org.json.JSONObject().put("ok", false)
                                .put("file", fileName).put("source", "retranscribe")
                                .put("error", "识别异常：${e.message}").toString()
                            mainHandler.post {
                                if (!isFinishing && !isDestroyed) {
                                    webView.evaluateJavascript("window.onAsrResult($err)", null)
                                }
                            }
                        }
                    }, "asr-retranscribe").apply { isDaemon = true }.start()
                    return org.json.JSONObject().put("ok", true).put("file", fileName).toString()
                }

                /** Whether system-audio playback capture is available on this device/API. */
                @JavascriptInterface
                fun systemAudioStatus(): String {
                    val supported = android.os.Build.VERSION.SDK_INT >= 29
                    return org.json.JSONObject()
                        .put("supported", supported)
                        .put("enabled", AudioRecorder.hasSystemAudio())
                        .put("minSdk", 29)
                        .toString()
                }

                /**
                 * Ask the user to grant MediaProjection so the recorder can also capture audio
                 * that other apps play through the speaker (meetings, video, music, TTS...).
                 * The grant is delivered to the system-audio capture via onActivityResult.
                 */
                @JavascriptInterface
                fun requestSystemAudio(): String {
                    if (android.os.Build.VERSION.SDK_INT < 29) {
                        return org.json.JSONObject().put("ok", false)
                            .put("error", "系统音捕获需要 Android 10 及以上").toString()
                    }
                    // Android 14+: the actual projection is created inside a mediaProjection
                    // foreground service AFTER consent; it reports back through this callback.
                    MediaProjectionService.onResult = { json ->
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                webView.evaluateJavascript(
                                    "window.dispatchEvent(new CustomEvent('sysaudio',{detail:$json}))",
                                    null
                                )
                            }
                        }
                    }
                    mainHandler.post {
                        try {
                            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
                            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
                        } catch (e: Exception) {
                            webView.evaluateJavascript(
                                "window.dispatchEvent(new CustomEvent('sysaudio',{detail:{\"ok\":false,\"error\":${org.json.JSONObject.quote(e.message ?: "授权失败")}}}))",
                                null
                            )
                        }
                    }
                    return org.json.JSONObject().put("ok", true).put("pending", true).toString()
                }

                /** Disable system-audio capture and go back to microphone-only recording. */
                @JavascriptInterface
                fun disableSystemAudio(): String {
                    // Stops the mediaProjection foreground service too, which releases the
                    // MediaProjection and the playback-capture AudioRecord cleanly.
                    MediaProjectionService.stop(this@MainActivity)
                    AudioRecorder.setSystemAudioCapture(null)
                    return org.json.JSONObject().put("ok", true).put("enabled", false).toString()
                }

                /**
                 * Start recording. Requests RECORD_AUDIO on the UI thread if not yet granted;
                 * the actual capture begins on the next tap after the grant.
                 */
                @JavascriptInterface
                fun startRecording(): String {
                    if (!AudioRecorder.hasPermission(this@MainActivity)) {
                        mainHandler.post {
                            requestPermissions(
                                arrayOf(android.Manifest.permission.RECORD_AUDIO),
                                REQ_RECORD_AUDIO
                            )
                        }
                        return org.json.JSONObject()
                            .put("ok", false)
                            .put("error", "已弹出录音权限请求，请允许后再按一次录音")
                            .toString()
                    }
                    return AudioRecorder.start(this@MainActivity)
                }

                /**
                 * Stop recording and transcribe on a background thread. The WAV is written to
                 * /sdcard/NPUAgent/recording/ synchronously; the slow ASR step runs off the
                 * WebView thread and reports back via window.onAsrResult(json).
                 */
                @JavascriptInterface
                fun stopRecordingAndTranscribe(): String {
                    val res = org.json.JSONObject(AudioRecorder.stop())
                    if (!res.optBoolean("ok", false)) return res.toString()
                    // Sub-5s take: already discarded by the recorder; do not launch ASR.
                    if (res.optBoolean("too_short", false)) return res.toString()
                    val wavUri = AudioRecorder.latestWav().optString("uri", "")
                    val wavName = res.optString("path", "").substringAfterLast('/')
                    // MeetingRecording-style live NPU ASR already wrote the .txt
                    // while audio was captured. Do not overwrite it with the
                    // file-based CPU/QNN fallback.
                    val streamed = ZipformerNpuStreamAsr.takeLastResult()
                    if (streamed != null) {
                        streamed.put("file", wavName).put("source", "recording")
                        val payload = streamed.toString()
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                webView.evaluateJavascript("window.onAsrResult($payload)", null)
                            }
                        }
                        return res.toString()
                    }
                    val ctx = this@MainActivity.applicationContext
                    Thread({
                        try {
                            val asrJson = org.json.JSONObject(AsrEngine.transcribeToTxt(ctx, wavUri))
                            if (asrJson.optString("file").isEmpty() && wavName.isNotEmpty()) {
                                asrJson.put("file", wavName)
                            }
                            asrJson.put("source", "recording")
                            val payload = asrJson.toString()
                            mainHandler.post {
                                if (!isFinishing && !isDestroyed) {
                                    webView.evaluateJavascript("window.onAsrResult($payload)", null)
                                }
                            }
                        } catch (e: Throwable) {
                            android.util.Log.w("MainActivity", "ASR background failed: ${e.message}")
                            val err = org.json.JSONObject().put("ok", false).put("error", "识别异常：${e.message}")
                                .put("file", wavName).put("source", "recording").toString()
                            mainHandler.post {
                                if (!isFinishing && !isDestroyed) {
                                    webView.evaluateJavascript("window.onAsrResult($err)", null)
                                }
                            }
                        }
                    }, "asr-transcribe").apply { isDaemon = true }.start()
                    return res.toString()
                }
            }, "LocalLLMNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url ?: return false
                    return url.host != "127.0.0.1" && url.host != "localhost"
                }

                /**
                 * First launch after install (or after the process was reclaimed) can race the local
                 * web server: WebView requests :18690 before NanoHTTPD finished binding, showing
                 * "webpage not available" with no way back. Retry the main document a few times.
                 */
                override fun onReceivedError(
                    view: WebView?, request: WebResourceRequest?, error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    val isMainDoc = request?.isForMainFrame == true && request.url?.toString() == uiUrl
                    if (!isMainDoc || view == null || webRetryCount >= WEB_LOAD_MAX_RETRIES) return
                    if (isFinishing || isDestroyed) return
                    val delay = WEB_LOAD_RETRY_DELAY_MS * (webRetryCount + 1)
                    webRetryCount++
                    android.util.Log.w("LocalLLM-Web", "UI load failed (${error?.description}); retry #$webRetryCount in ${delay}ms")
                    mainHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) view.loadUrl(uiUrl)
                    }, delay)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (view == null || url?.startsWith("http://127.0.0.1:$UI_PORT/") != true) return
                    webRetryCount = 0
                    // The bridge should already expose this; inject the same process token as a fallback.
                    view.evaluateJavascript("window.__LOCAL_LLM_API_TOKEN = '$apiToken'; true;", null)
                    view.evaluateJavascript("(function(){var e=document.getElementById('appVersion');if(e)e.textContent='v${BuildConfig.APP_VERSION}';return true;})()", null)
                    val probe = "JSON.stringify({bridge:!!window.LocalLLMNative,getter:typeof window.LocalLLMNative?.getApiToken,directLength:(window.LocalLLMNative?.getApiToken?.()||'').length,injectedLength:(window.__LOCAL_LLM_API_TOKEN||'').length})"
                    view.evaluateJavascript(probe) { result ->
                        android.util.Log.d("LocalLLM-Web", "API token bridge probe=$result")
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    android.util.Log.d("LocalLLM-Web", "${consoleMessage.message()} (${consoleMessage.lineNumber()})")
                    return true
                }

                override fun onShowFileChooser(
                    view: WebView?,
                    filePathCallback: android.webkit.ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    imageCallback?.onReceiveValue(null)
                    imageCallback = filePathCallback
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                        },
                        REQ_IMAGE
                    )
                    return true
                }
            }
        }
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ViewCompat.requestApplyInsets(root)

        startLocalWebServer(0)
        webView.loadUrl(uiUrl)
        updateModelInfo()
        updateConfigStatus()
        requestKeepAlivePermissions()
        requestLocationAndMediaPermissions()
        startKeepAliveService()
        autoAttachEngine()
        // Auto-provision the chip-specific QNN ASR model on first launch (background + UI events).
        setupQnnModelAutoDownload()
    }

    /**
     * Make /sdcard/NPUAgent the default workspace. Only this folder is granted (via SAF tree
     * URI), not the whole shared storage. The grant is persisted; ask once if it is missing.
     */
    /**
     * Auto-provision QNN ASR: listen for downloader progress, forward a `qnnmodel` event to the
     * WebView, and flip AsrEngine to NPU-first when the model is installed. The initial trigger
     * is slightly delayed so the WebView has loaded and can receive the first event.
     */
    private fun setupQnnModelAutoDownload() {
        QnnModelDownloader.setListener { ev ->
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val status = ev.optString("status", "")
                if (status == "done") {
                    // Model is in place: default mode is already 2 (NPU-first), but set it
                    // explicitly so a previous CPU-only choice cannot mask the new NPU path.
                    AsrEngine.setMode(2)
                }
                val json = ev.toString()
                try {
                    webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('qnnmodel',{detail:$json}))", null
                    )
                } catch (_: Exception) { }
            }
        }
        mainHandler.postDelayed({ QnnModelDownloader.startIfNeeded(applicationContext) }, 1_200L)
    }

    private fun ensureNpuAgentStorage() {
        if (ExternalStorage.hasAccess(this) || ExternalStorage.hasAllFilesAccess(this)) return
        android.util.Log.w("MainActivity", "NPUAgent folder not granted; using app-private fallback")
        // Re-ask on every cold start until granted: a one-time flag previously left users with
        // adb-pushed models/recording files invisible forever after canceling the picker once.
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                try {
                    ExternalStorage.requestAccess(this, REQ_STORAGE)
                } catch (e: Exception) {
                    android.util.Log.w("MainActivity", "folder picker failed: ${e.message}")
                }
            }
        }, 800)
    }

    /** Optional alternative to SAF: lets adb/file-manager-pushed /sdcard/NPUAgent paths work. */
    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Toast.makeText(this, "Android 10 及以下无需此授权", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开所有文件访问设置：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Runtime permissions for the get_location / list_media / read_media tools.
     * Location is a dangerous permission on every supported API; media read is split into
     * READ_MEDIA_* on Android 13+ and READ_EXTERNAL_STORAGE on older devices. Requesting them
     * at startup (once) keeps tool calls synchronous — a tool may be invoked from the local
     * HTTP thread where no Activity is available to show a permission dialog.
     */
    private fun requestLocationAndMediaPermissions() {
        val needed = ArrayList<String>()
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (p in arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO
            )) {
                if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) needed.add(p)
            }
        } else if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) {
            android.util.Log.i("MainActivity", "requesting ${needed.size} location/media permissions")
            requestPermissions(needed.toTypedArray(), REQ_LOCATION_MEDIA)
        }
    }

    /**
     * Bind the local UI server, retrying briefly. On first launch after install (or right after the old app
     * version was replaced) :18690 can still be in TIME_WAIT / held by the previous process, so a single
     * start() failure used to leave the WebView stuck on "webpage not available" forever.
     */
    private fun startLocalWebServer(attempt: Int) {
        try {
            helperServer = LocalWebServer(applicationContext, prefs, apiToken).also { it.start() }
            android.util.Log.i("LocalLLM-Web", "local web server started on :$UI_PORT (attempt $attempt)")
        } catch (e: Exception) {
            android.util.Log.w("LocalLLM-Web", "local web server bind failed (attempt $attempt): ${e.message}")
            if (attempt < WEB_SERVER_MAX_RETRIES) {
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) startLocalWebServer(attempt + 1)
                }, WEB_SERVER_RETRY_DELAY_MS * (attempt + 1))
            } else {
                setStatus("本机 Web 服务启动失败：${e.message}")
            }
        }
    }

    /** Keep the main process (UI + API proxy + local web server) resident alongside the :llm engine process. */
    private fun startKeepAliveService() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(Intent(this, MainKeepAliveService::class.java))
            } else {
                startService(Intent(this, MainKeepAliveService::class.java))
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "keep-alive service start failed: ${e.message}")
        }
    }

    /** Tell the main-process foreground service to add/remove the location FGS type and start/stop recording. */
    private fun syncGpsTrackingService(enabled: Boolean) {
        val intent = Intent(this, MainKeepAliveService::class.java).apply {
            action = MainKeepAliveService.ACTION_GPS_STATE
            putExtra(MainKeepAliveService.EXTRA_GPS_ENABLED, enabled)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "GPS state service sync failed: ${e.message}")
        }
    }

    /**
     * On (re)launch, adopt an engine that is still running in :llm instead of asking the user to reload.
     * Android may have reclaimed the main process (which owns the :18181 proxy) while the :llm foreground
     * service kept the model on the NPU. Reattaching only reopens the proxy and restores state — it never
     * kills the engine or reloads the 2.5 GB model.
     */
    private fun autoAttachEngine() {
        Thread {
            val attached = runCatching { inference.reattachToRunningEngine() }.getOrDefault(false)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (attached) {
                    serverReady = true
                    loadButton.text = "停止模型"
                    loadButton.isEnabled = true
                    setStatus("模型已在本机就绪 · 上下文 ${contextSize / 1024}K")
                    updateModelInfo()
                    webView.evaluateJavascript("window.dispatchEvent(new Event('focus'))", null)
                } else {
                    updateConfigStatus()
                }
            }
        }.start()
    }

    /**
     * Foreground service notification (Android 13+) and battery-optimization exemption are both required for the
     * inference process to survive screen-off / Doze without unloading the model. Ask once, silently skip if
     * already granted. Xiaomi/HyperOS users additionally need to enable autostart in system settings (manual).
     */
    private fun requestKeepAlivePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATION
            )
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName) &&
            prefs.getBoolean("battery_opt_asked", false).not()
        ) {
            prefs.edit().putBoolean("battery_opt_asked", true).apply()
            AlertDialog.Builder(this)
                .setTitle("保持模型常驻")
                .setMessage("为让锁屏后推理不中断、模型不被系统回收，需要将本应用加入电池优化白名单。\n\n小米用户还需在「设置 → 应用设置 → 授权管理 → 自启动管理」中允许本应用自启动，并在最近任务中锁定本应用。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("去设置") { _, _ ->
                    runCatching {
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        })
                    }.onFailure {
                        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                }
                .show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATION) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            Toast.makeText(this, if (granted) "通知已允许，推理服务将常驻" else "未允许通知，锁屏后模型可能被系统回收", Toast.LENGTH_LONG).show()
        }
        if (requestCode == REQ_RECORD_AUDIO) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                // Auto-start recording right after the user grants, so one tap suffices.
                val res = AudioRecorder.start(this)
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('asrperm',{detail:$res}))", null
                )
                Toast.makeText(this, "录音权限已允许，开始录音", Toast.LENGTH_SHORT).show()
            } else {
                // Let the page resolve its disabled mic button when permission is denied.
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('asrperm',{detail:{\"ok\":false,\"recording\":false,\"error\":\"未允许录音权限\"}}))", null
                )
                Toast.makeText(this, "未允许录音权限，无法录音转文字", Toast.LENGTH_LONG).show()
            }
        }
        if (requestCode == REQ_LOCATION_MEDIA) {
            val all = grantResults.isNotEmpty() && grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
            val count = grantResults.count { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
            android.util.Log.i("MainActivity", "location/media permissions: $count/${grantResults.size} granted")
            Toast.makeText(
                this,
                if (all) "定位与媒体读取已授权，Agent 可用 get_location / list_media" else "部分权限未授予（$count/${grantResults.size}），相关工具会返回权限提示",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun addButton(parent: LinearLayout, title: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = title
            textSize = 12f
            isAllCaps = false
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { action() }
            parent.addView(this, LinearLayout.LayoutParams(-2, dp(44)))
        }
    }

    private fun chooseDocument(requestCode: Int) {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            },
            requestCode
        )
    }

    private fun chooseWorkspace() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            },
            REQ_WORKSPACE
        )
    }

    @SuppressLint("WrongConstant")
    @Deprecated("Activity result API kept dependency-free for the lightweight shell")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_IMAGE) {
            imageCallback?.onReceiveValue(null)
            imageCallback = null
            if (resultCode == RESULT_OK && uri != null) processPickedImage(uri)
            return
        }
        if (requestCode == REQ_STORAGE) {
            if (resultCode == RESULT_OK && uri != null) {
                val ok = ExternalStorage.onTreeResult(this, uri)
                setStatus(if (ok) "工作目录已授权：/sdcard/NPUAgent" else "文件夹授权失败，请重试")
                if (ok) {
                    ensureNpuAgentStorage()
                    updateModelInfo()
                }
            }
            return
        }
        if (requestCode == REQ_MEDIA_PROJECTION) {
            // MediaProjection result carries no data Uri; handle it before the generic return.
            // Android 14+ forbids getMediaProjection() from an Activity: hand the consent result
            // to a mediaProjection foreground service which obtains it and attaches the capture.
            if (resultCode == RESULT_OK && data != null) {
                try {
                    MediaProjectionService.start(this, resultCode, data)
                } catch (e: Exception) {
                    webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('sysaudio',{detail:{\"ok\":false,\"error\":${org.json.JSONObject.quote(e.message ?: "授权失败")}}}))",
                        null
                    )
                }
            } else {
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('sysaudio',{detail:{\"ok\":false,\"cancelled\":true}}))",
                    null
                )
            }
            return
        }
        if (resultCode != RESULT_OK || uri == null) return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            )
        } catch (_: Exception) { }

        when (requestCode) {
            REQ_MODEL -> importSelectedFile(uri, "model")
            REQ_MMPROJ -> importSelectedFile(uri, "mmproj")
            REQ_HISTORY_DB -> importSelectedFile(uri, "history_db")
            REQ_BIOGRAPHY_DB -> importSelectedFile(uri, "biography_db")
            REQ_WORKSPACE -> {
                workspaceUri = uri
                prefs.edit().putString("workspace_uri", uri.toString()).apply()
                setStatus("工作目录已授权：${DocumentFile.fromTreeUri(this, uri)?.name ?: "已选择"}")
            }
        }
    }

    private fun importSelectedFile(uri: Uri, kind: String) {
        val displayName = queryDisplayName(uri) ?: "import.gguf"
        val allowed = when (kind) {
            "model", "mmproj" -> displayName.endsWith(".gguf", true)
            else -> displayName.endsWith(".db", true) || displayName.endsWith(".sqlite", true)
        }
        if (!allowed) {
            Toast.makeText(this, "请选择 ${if (kind.endsWith("db")) "SQLite 数据库" else "GGUF 文件"}", Toast.LENGTH_LONG).show()
            return
        }
        if (kind == "mmproj" && prefs.getString("model_path", null).isNullOrBlank()) {
            setStatus("请先导入 GGUF 主模型，再导入与其匹配的 mmproj")
            Toast.makeText(this, "请先导入主模型，再导入匹配的视觉投影文件", Toast.LENGTH_LONG).show()
            return
        }
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        setStatus("正在导入 $displayName …")
        Thread {
            try {
                val modelsDir = File(filesDir, "models").apply { mkdirs() }
                val destinationDir = when (kind) {
                    "history_db", "biography_db" -> File(filesDir, "data").apply { mkdirs() }
                    "model" -> createModelStorageDirectory(displayName, modelsDir)
                    "mmproj" -> ensureModelPairDirectory(modelsDir)
                    else -> modelsDir
                }
                val destinationName = when (kind) {
                    "history_db" -> "ershisi.db"
                    "biography_db" -> "Biographies.db"
                    else -> displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                }
                val destination = File(destinationDir, destinationName)
                val temp = File(destinationDir, "$destinationName.importing")
                val total = querySize(uri)
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        var copied = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (total > 0) {
                                val pct = (copied * 100 / total).toInt().coerceIn(0, 100)
                                mainHandler.post { progress.isIndeterminate = false; progress.progress = pct }
                            }
                        }
                        output.fd.sync()
                    }
                } ?: error("无法打开所选文件")

                if (kind.endsWith("_db")) validateRagDatabase(temp)
                if (destination.exists()) destination.delete()
                if (!temp.renameTo(destination)) error("无法保存导入文件")

                val key = when (kind) {
                    "model" -> "model_path"
                    "mmproj" -> "mmproj_path"
                    "history_db" -> "history_db_path"
                    else -> "biography_db_path"
                }
                val editor = prefs.edit().putString(key, destination.absolutePath)
                if (kind == "model") editor.putString("model_id", makeModelId(destination.name)).remove("mmproj_path")
                editor.apply()
                if ((kind == "model" || kind == "mmproj") && inference.isModelLoaded()) stopModel()
                mainHandler.post {
                    progress.visibility = View.GONE
                    progress.isIndeterminate = false
                    updateModelInfo()
                    updateConfigStatus()
                    setStatus(if (kind == "model") "已导入主模型；请导入与该模型匹配的 mmproj（如需视觉输入）" else "已导入 $displayName")
                }
            } catch (e: Exception) {
                mainHandler.post {
                    progress.visibility = View.GONE
                    progress.isIndeterminate = false
                    updateModelInfo()
                    setStatus("导入失败：${e.message}")
                }
            }
        }.start()
    }

    /** Decode camera-sized photos at a bounded resolution before they enter the WebView. */
    private fun processPickedImage(uri: Uri) {
        Thread({
            val result = runCatching { downsampleImageDataUri(uri) }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                result.onSuccess { dataUri ->
                    val quoted = org.json.JSONObject.quote(dataUri)
                    webView.evaluateJavascript("window.acceptNativeImageDataUri($quoted);", null)
                }.onFailure { error ->
                    Toast.makeText(this, "图片处理失败：${error.message ?: "无法读取图片"}", Toast.LENGTH_LONG).show()
                }
            }
        }, "image-downsample").apply { isDaemon = true }.start()
    }

    private fun downsampleImageDataUri(uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = contentResolver.openInputStream(uri) ?: error("无法读取图片")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(width > 0 && height > 0) { "图片尺寸无效" }
        require(width.toLong() * height <= 100_000_000L) { "图片分辨率过高" }

        val maxEdge = maxOf(width, height)
        var sampleSize = 1
        while (maxEdge / (sampleSize * 2) > 1_536) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        var bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("图片解码失败")

        try {
            val orientation = runCatching {
                contentResolver.openInputStream(uri)?.use {
                    android.media.ExifInterface(it).getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: android.media.ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
            val transform = Matrix()
            when (orientation) {
                android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
                android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
                android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                    transform.setRotate(90f); transform.postScale(-1f, 1f)
                }
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
                android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                    transform.setRotate(270f); transform.postScale(-1f, 1f)
                }
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f)
            }
            if (!transform.isIdentity) {
                val oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
                if (oriented !== bitmap) {
                    bitmap.recycle()
                    bitmap = oriented
                }
            }

            val scale = minOf(1f, 768f / maxOf(bitmap.width, bitmap.height))
            if (scale < 1f) {
                val resized = Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (resized !== bitmap) {
                    bitmap.recycle()
                    bitmap = resized
                }
            }

            val bytes = java.io.ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "无法压缩图片" }
                output.toByteArray()
            }
            return "data:image/jpeg;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }

    private fun createModelStorageDirectory(modelName: String, modelsDir: File): File {
        val stem = File(modelName).nameWithoutExtension.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "-").trim('-').take(64).ifBlank { "model" }
        val directory = File(modelsDir, "$stem-${System.currentTimeMillis()}")
        check(directory.mkdirs() || directory.isDirectory) { "无法创建模型独立目录" }
        return directory
    }

    /** Moves legacy flat-directory imports into a clean pair directory before adding a projector. */
    private fun ensureModelPairDirectory(modelsDir: File): File {
        val model = prefs.getString("model_path", null)?.let(::File)?.canonicalFile
            ?.takeIf { it.isFile } ?: error("请先导入有效的 GGUF 主模型")
        val selectedMmproj = prefs.getString("mmproj_path", null)?.let(::File)?.canonicalFile
            ?.takeIf { it.isFile && it.parentFile == model.parentFile }
        val parent = model.parentFile ?: error("无法解析主模型目录")
        val actualGgufFiles = parent.listFiles { file -> file.isFile && file.extension.equals("gguf", true) }
            ?.map { it.canonicalFile }?.toSet() ?: error("无法读取主模型目录")
        val expectedFiles = setOfNotNull(model, selectedMmproj)
        if (actualGgufFiles == expectedFiles) return parent

        if (inference.isModelLoaded()) {
            inference.stopModel()
            serverReady = false
            mainHandler.post {
                if (::loadButton.isInitialized) {
                    loadButton.text = "加载模型"
                    loadButton.isEnabled = true
                }
            }
        }
        val dedicatedDir = createModelStorageDirectory(model.name, modelsDir)
        val relocatedModel = File(dedicatedDir, model.name)
        check(model.renameTo(relocatedModel)) {
            "旧模型目录包含其他 GGUF，无法安全整理；请重新导入所选主模型后再导入 mmproj"
        }
        prefs.edit().putString("model_path", relocatedModel.absolutePath).remove("mmproj_path").apply()
        val relocatedMmproj = selectedMmproj?.let { projector ->
            File(dedicatedDir, projector.name).takeIf { projector.renameTo(it) }
        }
        if (relocatedMmproj != null) {
            prefs.edit().putString("mmproj_path", relocatedMmproj.absolutePath).apply()
        }
        mainHandler.post {
            updateModelInfo()
            setStatus(if (selectedMmproj != null && relocatedMmproj == null) {
                "主模型目录已整理；请重新导入与该模型匹配的 mmproj"
            } else {
                "已为所选主模型及 mmproj 创建独立目录"
            })
        }
        return dedicatedDir
    }

    private fun validateRagDatabase(file: File) {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY
        )
        try {
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('chunks','cfts')", null).use { c ->
                val names = mutableSetOf<String>()
                while (c.moveToNext()) names.add(c.getString(0))
                require(names.containsAll(setOf("chunks", "cfts"))) { "数据库不是 LocalLLMTest 的 RAG 索引" }
            }
        } finally { db.close() }
    }

    private fun startModelLoad() {
        val modelPath = prefs.getString("model_path", null)
        if (modelPath.isNullOrBlank() || !File(modelPath).isFile) {
            chooseDocument(REQ_MODEL)
            return
        }
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.progress = 0
        loadButton.isEnabled = false
        setStatus("加载模型 0%")
        inference.progressListener = { pct, stage ->
            mainHandler.post {
                if (pct >= 100) {
                    progress.visibility = View.GONE
                    setStatus("模型已在本机就绪 · 上下文 ${contextSize / 1024}K")
                } else {
                    progress.visibility = View.VISIBLE
                    progress.isIndeterminate = false
                    progress.progress = pct
                    setStatus("重建对话上下文 $pct% · $stage")
                }
            }
        }
        Thread {
            try {
                if (inference.isModelLoaded()) inference.stopModel()
                serverReady = false
                ensureModelPairDirectory(File(filesDir, "models").apply { mkdirs() })
                val modelPathForLoad = prefs.getString("model_path", null)?.takeIf { File(it).isFile }
                    ?: error("模型文件已不存在，请重新导入 GGUF")
                val mmproj = prefs.getString("mmproj_path", "") ?: ""
                val modelId = prefs.getString("model_id", "local/qwen3.5-4b") ?: "local/qwen3.5-4b"
                inference.loadModel(modelPathForLoad, mmproj, contextSize, modelId) { pct, stage ->
                    mainHandler.post {
                        progress.isIndeterminate = false
                        progress.progress = pct
                        setStatus("加载模型 $pct% · $stage")
                    }
                }
                var ready = false
                var attempt = 0
                while (attempt++ < 30) {
                    if (probeModels()) { ready = true; break }
                    Thread.sleep(250)
                }
                check(ready) { "模型服务在约 30 秒内未就绪" }
                serverReady = true
                mainHandler.post {
                    progress.progress = 100
                    progress.visibility = View.GONE
                    loadButton.isEnabled = true
                    loadButton.text = "停止模型"
                    setStatus("模型已在本机就绪 · 上下文 ${contextSize / 1024}K")
                    webView.evaluateJavascript("window.dispatchEvent(new Event('focus'))", null)
                }
            } catch (e: Exception) {
                serverReady = false
                mainHandler.post {
                    progress.visibility = View.GONE
                    loadButton.isEnabled = true
                    loadButton.text = "加载模型"
                    setStatus("加载失败：${e.message}")
                }
            }
        }.start()
    }

    private fun loadModel() {
        if (serverReady) {
            AlertDialog.Builder(this)
                .setTitle("重新加载本机模型")
                .setMessage("这会释放当前模型并按所选上下文重新载入。")
                .setNegativeButton("取消", null)
                .setPositiveButton("继续") { _, _ -> startModelLoad() }
                .show()
        } else startModelLoad()
    }

    private fun stopModel() {
        loadButton.isEnabled = false
        setStatus("正在停止模型…")
        Thread {
            val failure = try {
                inference.stopModel()
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            // Only claim "stopped" when killEngine actually released the engine + port. Swallowing
            // the exception and flipping serverReady made a failed stop look successful, so the next
            // load collided with a still-running engine and reported "端口仍被占用".
            if (failure == null) serverReady = false
            mainHandler.post {
                loadButton.isEnabled = true
                if (failure == null) {
                    loadButton.text = "加载模型"
                    setStatus("本机模型已停止")
                } else {
                    loadButton.text = "停止模型" // still resident: allow retry
                    setStatus("停止失败：$failure")
                }
            }
        }.start()
    }

    private fun probeModels(): Boolean = try {
        val connection = (URL("http://127.0.0.1:$API_PORT/v1/models").openConnection() as HttpURLConnection).apply {
            connectTimeout = 700
            readTimeout = 700
            requestMethod = "GET"
        }
        try {
            connection.responseCode == 200
        } finally {
            connection.disconnect()
        }
    } catch (_: Exception) { false }

    private fun updateModelInfo() {
        val model = prefs.getString("model_path", null)?.let(::File)
        val mmproj = prefs.getString("mmproj_path", null)?.let(::File)
        val modelLabel = model?.takeIf { it.isFile }?.let { "GGUF：${it.name}" } ?: "尚未导入 GGUF 模型"
        val visionLabel = mmproj?.takeIf { it.isFile }?.let { " · mmproj：${it.name}" } ?: " · 未导入视觉投影文件"
        modelInfo.text = "$modelLabel$visionLabel\n工作目录：${workspace.displayRoot()}"
    }

    private fun updateConfigStatus() {
        if (!::status.isInitialized) return
        if (!serverReady) setStatus("本机推理未加载 · 默认 ${contextSize / 1024}K；8GB 设备优先使用 16K")
    }

    private fun setStatus(value: String) {
        if (::status.isInitialized) status.text = value
    }

    private fun queryDisplayName(uri: Uri): String? = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
    }

    private fun querySize(uri: Uri): Long = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (cursor.moveToFirst() && index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1L
    } ?: -1L

    private fun makeModelId(name: String): String {
        val stem = File(name).nameWithoutExtension.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "-").trim('-').take(48)
        return "local/${stem.ifBlank { "gguf-model" }}"
    }

    private fun updateMemoryStatus() {
        if (!::memoryStatus.isInitialized) return
        val memoryInfo = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memoryInfo)
            ?: run {
                memoryStatus.text = "可用内存不可用"
                memoryStatus.contentDescription = "无法读取系统可用内存"
                memoryStatus.setTextColor(0xffffcc80.toInt())
                memoryStatus.background = roundedStatusBackground(0xff332b1b.toInt(), 0xff8b682d.toInt())
                return
            }
        val availableGiB = memoryInfo.availMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val formatted = String.format(Locale.ROOT, "%.1f", availableGiB)
        val healthy = memoryInfo.availMem > MEMORY_GREEN_THRESHOLD_BYTES
        memoryStatus.text = "可用内存 $formatted GB"
        memoryStatus.contentDescription = "系统可用内存 $formatted GB"
        memoryStatus.setTextColor(if (healthy) 0xff81c784.toInt() else 0xffffcc80.toInt())
        memoryStatus.background = if (healthy) {
            roundedStatusBackground(0xff1b3022.toInt(), 0xff3f8c55.toInt())
        } else {
            roundedStatusBackground(0xff332b1b.toInt(), 0xff8b682d.toInt())
        }
    }

    private fun roundedStatusBackground(fillColor: Int, strokeColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(9).toFloat()
        setColor(fillColor)
        setStroke(dp(1), strokeColor)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        ensureNpuAgentStorage()
        updateModelInfo()
        mainHandler.removeCallbacks(memoryStatusUpdater)
        updateMemoryStatus()
        mainHandler.postDelayed(memoryStatusUpdater, MEMORY_REFRESH_INTERVAL_MS)
        // Screen-off / background suspends the WebView's long-lived fetch/SSE streams. Nudge the front-end
        // to re-fetch models and reconnect as soon as we return to the foreground. The background flag
        // also restarts the health/model polling timer that onPause() stopped.
        webView.evaluateJavascript("window.__NL_BACKGROUND=false;window.dispatchEvent(new Event('nlvisibility'));window.dispatchEvent(new Event('focus'));", null)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(memoryStatusUpdater)
        // Stop WebView polling while the Activity is not visible: a 3s /health timer used to keep
        // NanoHTTPD + the CPU waking up all night even though no one was looking at the UI.
        webView.evaluateJavascript("window.__NL_BACKGROUND=true;window.dispatchEvent(new Event('nlvisibility'));", null)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(memoryStatusUpdater)
        imageCallback?.onReceiveValue(null)
        webView.stopLoading()
        webView.destroy()
        // Do NOT stop the inference service here: it runs as a foreground service in the :llm process so the
        // loaded model and HTP session survive Activity recreation / screen-off. Re-attaching to the existing
        // proxy port on the next launch is enough; stopping here forced a full model reload every time.
        helperServer?.stop()
        super.onDestroy()
    }
}
