package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.chaquo.python.Python

internal class LocalTools(
    context: Context,
    private val preferences: SharedPreferences,
    private val skills: SkillStore = SkillStore(context.applicationContext),
    private val memory: MemoryStore = MemoryStore(context.applicationContext)
) {
    private val appContext = context.applicationContext
    private val workspace = WorkspaceFiles(appContext, preferences)
    private val rag = LocalRag(appContext, preferences)
    private val python by lazy { Python.getInstance() }
    // Chaquopy shares ONE interpreter and matplotlib.pyplot keeps process-global figure state.
    // Concurrent draw()/run_code calls (front-end Promise.all) would otherwise clobber each
    // other's figures: one export's plt.close("all") closes another's figure before it renders.
    // Serialize every Python invocation so figure creation -> export -> close is atomic.
    private val pythonLock = Any()
    private val pythonHome: String by lazy { appContext.filesDir.absolutePath }
    // SAF bridge: lets embedded Python read/write workspace files via DocumentFile,
    // bypassing the raw-path media-type gate that blocks .gpx/.md/.txt in open().
    private val pythonWorkspace by lazy { PythonWorkspaceBridge.create(appContext, preferences) }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun resolveWorkspaceFile(path: String): DocumentFile? = workspace.resolveFile(path)

    fun openWorkspaceDocument(document: DocumentFile): java.io.InputStream? = workspace.openDocument(document)

    /** Fast metadata read (no Python interpreter, no GPX re-parse) for cached sidecar files. */
    fun readWorkspaceText(path: String, maxChars: Int = 8000): String = workspace.openText(path, maxChars)

    /** One-shot directory listing for cache heuristics; returns path -> lastModified. */
    fun listWorkspace(path: String): List<Pair<String, Long>> =
        workspace.files(path).map { it.first to it.second.lastModified() }.toList()

    /**
     * Newest GPX path under GPSTrack/, same lexicographic rule as Python latest_gpx().
     * Used by /gpsroute-map-image to reject a cached basemap that belongs to an older
     * track: the analysis endpoint always reads the newest GPX, so the viewer must too.
     * Lists only the GPSTrack directory (no tile cache recursion).
     */
    fun latestGpxPath(): String = try {
        workspace.files("GPSTrack")
            .map { it.first }
            .filter { it.startsWith("GPSTrack/") && it.endsWith(".gpx") }
            .maxOrNull() ?: ""
    } catch (_: Exception) { "" }

    /**
     * Up to 20 newest GPX paths under GPSTrack/, lexicographic descending (same rule as
     * latestGpxPath()). Powers the track picker in the viewer so the user can analyse and
     * draw any recent recording, not just the newest one.
     */
    fun listGpxPaths(limit: Int = 20): List<String> = try {
        workspace.files("GPSTrack")
            .map { it.first }
            .filter { it.startsWith("GPSTrack/") && it.endsWith(".gpx") }
            .toList()
            .sortedDescending()
            .take(limit)
    } catch (_: Exception) { emptyList() }

    data class GpxFileInfo(val path: String, val points: Int, val sizeBytes: Long)

    /**
     * Newest GPX paths plus metadata (trkpt count, byte size) for the track picker. While
     * enumerating, tracks with fewer than MIN_GPX_POINTS points are deleted (they are GPS
     * noise from a fix that never really started). The currently recording file is spared.
     */
    fun listGpxFiles(limit: Int = 20): List<GpxFileInfo> = try {
        val activeName = runCatching {
            JSONObject(GpsTracker.statusJson()).optString("path").substringAfterLast('/')
        }.getOrDefault("")
        workspace.files("GPSTrack")
            .toList()
            .filter { (p, _) -> p.startsWith("GPSTrack/") && p.endsWith(".gpx") }
            .sortedByDescending { it.first }
            .mapNotNull { (p, doc) ->
                val name = p.substringAfterLast('/')
                val points = countTrkpt(doc)
                if (points < MIN_GPX_POINTS && name != activeName) {
                    runCatching { doc.delete() }
                    null
                } else {
                    GpxFileInfo(p, points, doc.length())
                }
            }
            .take(limit)
    } catch (_: Exception) { emptyList() }

    /** Count <trkpt> markers in a GPX document by streaming it line by line. */
    private fun countTrkpt(doc: DocumentFile): Int = try {
        var count = 0
        openWorkspaceDocument(doc)?.use { input ->
            input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    var from = 0
                    while (true) {
                        val at = line.indexOf("<trkpt", from)
                        if (at < 0) break
                        count++
                        from = at + 6
                    }
                }
            }
        }
        count
    } catch (_: Exception) { 0 }

    companion object {
        const val MIN_GPX_POINTS = 10
    }

    private fun memoryRelative(path: String): String? {
        val clean = path.replace('\\', '/').trim().removePrefix("./")
        return when {
            clean.equals("Memory", ignoreCase = true) -> null
            clean.startsWith("Memory/", ignoreCase = true) -> clean.substring(7)
            else -> null
        }
    }

    private fun readTextFile(path: String, maxChars: Int = 200_000): String {
        val relative = memoryRelative(path)
        return if (relative != null) memory.read(relative).take(maxChars) else workspace.openText(path, maxChars)
    }

    private fun writeTextFile(path: String, content: String): String {
        val relative = memoryRelative(path)
        return if (relative != null) {
            memory.write(relative, content)
        } else {
            workspace.writeText(path, content)
            "Wrote $path"
        }
    }

    fun searchCorpusJson(query: String, count: Int, book: String, corpus: String): String =
        rag.searchJson(query, count, book, corpus)

    /**
     * history_search / biography_search: local SQLite keyword retrieval, then (only when the
     * device has an active network) one automatic web_search pass appended to the result to
     * supplement missing facts and correct OCR/transcription errors. Offline calls return the
     * local result unchanged, with no network attempt and no extra latency.
     */
    private fun ragSearch(args: JSONObject, corpus: String): String {
        val query = args.optString("query").trim()
        val book = args.optString("book").trim()
        val local = rag.toolResult(query, args.optInt("k", 5), book, corpus)
        if (query.isEmpty() || !deviceOnline()) return local
        val webQuery = if (book.isNotEmpty() && !query.contains(book)) "$query $book" else query
        val web = try {
            webSearch(webQuery, 5)
        } catch (e: Exception) {
            "web_search 调用失败：${e.message ?: e.javaClass.simpleName}"
        }
        val label = if (corpus.equals("biography", true)) "传记" else "历史"
        return buildString {
            append(local)
            append("\n\n【联网补充与纠正 · web_search（设备在线，自动检索）】\n")
            append("以下为公开网页检索结果，仅用于补充本地${label}检索的遗漏、纠正 OCR/转写或事实错误；与本地原文冲突时请并列说明分歧与各自来源，不得把网页内容当作正史/传记原文引用，也不要编造网页未提及的内容。\n")
            append(web.ifBlank { "（联网检索未返回结果；仅依据本地检索作答，不得编造。）" })
        }
    }

    /**
     * CPUASR: on-device transcription as an LLM-callable tool. Goes through [AsrEngine], which
     * prefers Qualcomm NPU (QNN) and falls back to CPU whisper.cpp — the exact same path the
     * microphone button uses. (Previously this tool hard-coded WhisperAsr/CPU, so NPU devices
     * always reported and ran CPU even with a valid model installed.)
     * action=status  -> backend + full QNN platform/model diagnostics + recording state
     * action=list    -> recent WAV files under /sdcard/NPUAgent/recording/
     * action=transcribe (default) -> file=<name>, or omit file to use the latest take;
     *                                writes Rec_*.txt beside the WAV and returns the text.
     */
    private fun cpuAsr(args: JSONObject): String {
        val action = args.optString("action", "transcribe").trim().lowercase(Locale.ROOT)
        if (action == "status") {
            // Report the ACTUAL engine backend with platform detail so an NPU device can be
            // diagnosed from chat alone (no adb/PC needed).
            val qnn = QnnAsr.statusJson(appContext)
            return JSONObject()
                .put("ok", true)
                .put("supported", WhisperAsr.isAvailable() || QnnAsr.isSupported())
                .put("backend", AsrEngine.backend(appContext))
                .put("cpu_supported", WhisperAsr.isAvailable())
                .put("npu_supported", QnnAsr.isSupported())
                .put("qnn", qnn)
                .put("recording", AudioRecorder.isRecording())
                .toString()
        }
        if (!WhisperAsr.isAvailable() && !QnnAsr.isSupported())
            return "[tool_error] CPUASR 不可用：识别引擎未加载"

        // Read from the unified store: SAF work folder when granted, app-private fallback otherwise.
        val allWavs = Recordings.allFiles(appContext)
            .filter { it.name.endsWith(".wav", ignoreCase = true) }
            .sortedByDescending { it.mtime }

        if (action == "list") {
            val files = JSONArray()
            allWavs.take(20).forEach { files.put(JSONObject().put("file", it.name).put("size", it.size)) }
            return JSONObject().put("ok", true).put("files", files).toString()
        }
        if (action != "transcribe") return "[tool_error] CPUASR action 必须是 status / list / transcribe"

        val fileName = args.optString("file").trim()
        val wavUri = if (fileName.isNotEmpty()) {
            (allWavs.firstOrNull { it.name == fileName }
                ?: return "[tool_error] 录音文件不存在：$fileName").uriString
        } else {
            val latest = AudioRecorder.latestWav().optString("uri", "")
            if (latest.isNotBlank()) latest
            else (allWavs.firstOrNull()?.uriString
                ?: return "[tool_error] 没有可识别的录音文件；先调用 CPUASR(action=list) 查看文件，或用麦克风按钮录一段")
        }

        // NPU-first with automatic CPU fallback — same engine as the microphone button.
        val raw = AsrEngine.transcribeToTxt(appContext, wavUri)
        val json = try { JSONObject(raw) } catch (_: Exception) {
            return "[tool_error] CPUASR 返回格式错误：${raw.take(300)}"
        }
        if (!json.optBoolean("ok", false)) {
            return "[tool_error] CPUASR 识别失败：${json.optString("error", "未知错误")}"
        }
        return buildString {
            append("CPUASR 识别结果（").append(json.optString("backend", AsrEngine.backend(appContext))).append(" · ")
                .append(json.optString("file", fileName.ifEmpty { "最近一次录音" })).append("）：\n")
            append(json.optString("text", ""))
            append("\n\n[txt_path=").append(json.optString("txt_path", ""))
                .append("; elapsed_ms=").append(json.optLong("elapsed_ms", 0))
                .append("; segments=").append(json.optInt("segments", 0)).append("]")
        }
    }

    /** True when the device currently has an Internet-capable active network. */
    private fun deviceOnline(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) true else {
            val network = cm.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    } catch (_: Exception) { true }

    fun execute(name: String, args: JSONObject): String = try {
        when (name.trim().lowercase(Locale.ROOT).replace(Regex("[\\s-]+"), "_")) {
            "read" -> {
                val path = args.optString("path")
                val content = readTextFile(path, 200_000)
                val offset = (args.optInt("offset", 1) - 1).coerceAtLeast(0)
                val limit = args.optInt("limit", 2000).coerceIn(1, 2000)
                val lines = content.lines()
                lines.drop(offset).take(limit).mapIndexed { i, line -> "${offset + i + 1}: $line" }.joinToString("\n")
            }
            "write" -> writeTextFile(args.optString("path"), args.optString("content"))
            "edit" -> editFile(args)
            "exec" -> {
                check(preferences.getBoolean("shell_enabled", false)) { "沙盒 Shell 工具默认关闭；请先在 Android 工具栏手动启用。" }
                executeShell(args)
            }
            "web_search", "websearch" -> webSearch(args.optString("query"), args.optInt("count", 5))
            "webfetch" -> webFetch(args.optString("url"), args.optInt("maxChars", 12_000))
            "glob" -> glob(args.optString("pattern"), args.optString("cwd", ""))
            "grep" -> grep(args)
            "get_current_time" -> SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date())
            "cpuasr", "cpu_asr" -> cpuAsr(args)
            "get_location" -> getLocation(args)
            "list_media" -> listMedia(args)
            "read_media" -> readMedia(args)
            "calculator" -> Expression(args.optString("expression")).evaluate()
            "history_search" -> ragSearch(args, "history")
            "biography_search" -> ragSearch(args, "biography")
            "person_graph" -> rag.graphResult(args.optString("center"), args.optInt("k", 8), args.optString("corpus", "biography"))
            "create_skill" -> skills.create(
                name = args.optString("name"),
                description = args.optString("description"),
                body = args.optString("body"),
                tags = args.optString("tags"),
                match = args.optString("match"),
                overwrite = args.optBoolean("overwrite", false)
            )
            // OpenSSL/CryptoJS compatible AES(passphrase) via Android javax.crypto.
            // No pip dependency and no opt-in switch: uses only platform APIs.
            "crypto" -> when (args.optString("action").trim().lowercase(Locale.ROOT)) {
                "probe" -> CryptoBridge.probe()
                "python_probe" -> python.getModule("crypto_bridge").callAttr("probe").toString()
                "encrypt" -> {
                    val key = args.optString("key")
                    require(key.isNotEmpty()) { "key（共享密钥）不能为空" }
                    val text = args.optString("text")
                    require(text.isNotEmpty()) { "text 不能为空" }
                    CryptoBridge.encrypt(text, key)
                }
                "decrypt" -> {
                    val key = args.optString("key")
                    require(key.isNotEmpty()) { "key（共享密钥）不能为空" }
                    val cipher = args.optString("cipher")
                    require(cipher.isNotEmpty()) { "cipher 不能为空" }
                    CryptoBridge.decrypt(cipher, key)
                }
                else -> "[tool_error] crypto action must be probe / encrypt / decrypt / python_probe"
            }
            // python_probe is read-only environment diagnostics — safe without the opt-in switch.
            "python_probe" -> callPython("probe")
            "run_python" -> {
                check(preferences.getBoolean("python_enabled", false)) { "Python 执行工具默认关闭；请先在 Android 工具栏手动启用。" }
                val code = args.optString("code")
                require(code.isNotBlank()) { "code is required" }
                runPythonWithTimeout(60, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
            }
            "plot" -> {
                check(preferences.getBoolean("python_enabled", false)) { "Python 绘图工具默认关闭；请先在 Android 工具栏手动启用。" }
                val code = args.optString("code")
                require(code.isNotBlank()) { "code is required" }
                val title = args.optString("title", "")
                val animate = args.optBoolean("animate", false)
                val fps = args.optInt("fps", 10).coerceIn(1, 30)
                runPythonWithTimeout(60, "plot_bridge", "draw", code, pythonHome, title, animate, fps, pythonWorkspace)
            }
            "mail" -> {
                check(preferences.getBoolean("python_enabled", false)) { "邮件工具依赖 Python，默认关闭；请先在 Android 工具栏手动启用。" }
                val provider = args.optString("provider").trim().lowercase(Locale.ROOT)
                require(provider == "gmail" || provider == "163" || provider == "mail163") { "provider must be gmail or 163" }
                val argvArray = args.optJSONArray("argv")
                require(argvArray != null && argvArray.length() > 0) { "argv is required (CLI-style arguments)" }
                // Chaquopy converts a Kotlin Array<String> to a native Python list;
                // a Kotlin List becomes a non-iterable Java ArrayList proxy.
                val argv = (0 until argvArray.length()).map { argvArray.optString(it) }.toTypedArray()
                // Credentials: prefer explicit args, fall back to private conf written earlier.
                val email = args.optString("email", "")
                val secret = args.optString("password", args.optString("auth_code", ""))
                val timeout = args.optInt("timeout", 30).coerceIn(1, 60)
                val callArgs: Array<Any> = arrayOf(provider, argv, pythonHome, email, secret)
                runPythonWithTimeout(timeout, "mail_bridge", "run", *callArgs)
            }
            else -> "[tool_error] Unsupported Android tool: $name"
        }
    } catch (e: Exception) {
        "[tool_error] ${e.message ?: e.javaClass.simpleName}"
    }

    /**
     * Headless GPSRoute analysis for the /gpsroute HTTP endpoint — no LLM and no model load.
     * The script is read from the APK's bundled assets (authoritative version), so this works
     * even if the user has not pushed gps_route.py into the SAF working directory. Runs on the
     * same serialized Python executor as run_python, with the SAF workspace bridge injected,
     * and returns the gps_route_report() dict as a JSON string (a marker line is stripped out
     * of the captured stdout). `path` may be empty to auto-select the newest GPX.
     */
    fun gpsRoute(path: String): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        // exec with a non-"__main__" name so the script's bottom guard does not auto-run twice.
        // Inject the report call ourselves and print a uniquely-marked JSON line to parse back.
        // Embed both script and path as base64: JSONObject.quote() escapes '/' to '\/', which
        // is legal JSON but an invalid Python string escape (breaks `dp / 2` or a GPX path).
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("r = g['gps_route_report']($pathExpr, None, False)\n")  // analysis card needs numbers only, skip matplotlib
            append("print('__NL_GPSROUTE_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(60, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(600)).toString()
        return line.removePrefix("__NL_GPSROUTE_JSON__")
    }

    /**
     * Regenerate the plain track PNG (Python/GPSRoute/track_clean.png) for a specific GPX.
     * Used by /gpsroute-image when the cached PNG belongs to a different track. plot=True
     * makes gps_route_report() call plot_track(), which writes the PNG plus an ownership
     * sidecar. `path` may be empty to auto-select the newest GPX.
     */
    fun gpsRouteCleanImage(path: String): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute_clean__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("r = g['gps_route_report']($pathExpr, None, True)\n")  // plot=True -> writes track_clean.png + sidecar
            append("print('__NL_GPSROUTE_CLEAN_JSON__' + json.dumps({'ok': True, 'path': r.get('path','')}, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(60, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_CLEAN_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(600)).toString()
        return line.removePrefix("__NL_GPSROUTE_CLEAN_JSON__")
    }

    /**
     * Cleaned GPS points for the /gpsroute-points HTTP endpoint — no LLM, no plotting.
     * Uses the same bundled script and SAF bridge as gpsRoute(), but calls
     * gps_route_points() so the map overlay can draw the track without regenerating
     * the matplotlib PNG. Coordinates stay WGS-84 (no GCJ-02 offset).
     */
    fun gpsRoutePoints(path: String): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute_points__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("r = g['gps_route_points']($pathExpr)\n")
            append("print('__NL_GPSROUTE_POINTS_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(60, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_POINTS_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(600)).toString()
        return line.removePrefix("__NL_GPSROUTE_POINTS_JSON__")
    }

    /**
     * Offline basemap track image for /gpsroute-map-image — no map key, no network.
     * Injects both the bundled gps_route.py and the simplified Tianditu GS(2024)0650
     * province GeoJSON (base64, since JSON string literals via JSONObject.quote would
     * break Python escapes), then calls gps_route_map() to draw province outlines plus
     * the cleaned GPS track. Coordinates stay WGS-84/CGCS2000 (no offset needed).
     */
    fun gpsRouteMap(path: String): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        fun readAsset(name: String) = appContext.assets.open("python/$name")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val geo = readAsset("china_province_lite.json")
        val cityGeo = readAsset("china_city_lite.json")
        val riverGeo = readAsset("china_river_lite.json")
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val geoB64 = b64(geo)
        val cityB64 = b64(cityGeo)
        val riverB64 = b64(riverGeo)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("CHINA_GEOJSON_B64 = '$geoB64'\n")
            append("CHINA_CITY_GEOJSON_B64 = '$cityB64'\n")
            append("CHINA_RIVER_GEOJSON_B64 = '$riverB64'\n")
            append("g = {'__name__':'__gpsroute_map__', 'workspace':workspace, 'CHINA_GEOJSON_B64':CHINA_GEOJSON_B64, 'CHINA_CITY_GEOJSON_B64':CHINA_CITY_GEOJSON_B64, 'CHINA_RIVER_GEOJSON_B64':CHINA_RIVER_GEOJSON_B64}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("r = g['gps_route_map']($pathExpr)\n")
            append("print('__NL_GPSROUTE_MAP_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(90, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_MAP_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(600)).toString()
        return line.removePrefix("__NL_GPSROUTE_MAP_JSON__")
    }

    /**
     * HD basemap track image: injects gps_route.py + the decrypted Tianditu Tk (base64) and calls
     * gps_route_hd_image() to mosaic vec_w/cva_w tiles over the track bbox with the cleaned track.
     * The plaintext key is passed only in-process to Python and is never logged or persisted here.
     */
    fun gpsRouteHdImage(path: String, apiKey: String, zoom: Int, bbox: String = "", offlineOnly: Boolean = false): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val keyB64 = b64(apiKey)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        // bbox is "west,south,east,north" (numbers only, server-validated) -> a Python list literal.
        val bboxExpr = if (bbox.isBlank()) "None"
            else "[" + bbox.split(",").joinToString(",") { it.trim().toDoubleOrNull()?.toString() ?: "0.0" } + "]"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute_hd__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("_key = base64.b64decode('$keyB64').decode('utf-8')\n")
            val offlineLiteral = if (offlineOnly) "True" else "False"  // Python bool literals, not Kotlin true/false
            append("r = g['gps_route_hd_image']($pathExpr, _key, $zoom, $bboxExpr, None, $offlineLiteral)\n")
            append("print('__NL_GPSROUTE_HD_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(300, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_HD_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(4000)).toString()
        val result = line.removePrefix("__NL_GPSROUTE_HD_JSON__")
        logGpsDiagnosis(path, "hd_image zoom=$zoom bbox=$bbox offline=$offlineOnly", result)
        return result
    }

    /** Whether a whole-track z13 HD composite is already cached (for use as the base map). No key needed. */
    fun gpsRouteHdBase(path: String): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute_hdbase__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("r = g['gps_route_hd_base']($pathExpr)\n")
            append("print('__NL_GPSROUTE_HDBASE_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        val raw = runPythonWithTimeout(90, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_HDBASE_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(600)).toString()
        return line.removePrefix("__NL_GPSROUTE_HDBASE_JSON__")
    }

    /** One-time bulk download: whole-track z8-z15 + z16 tiles near the track polyline. */
    fun gpsRouteHdFull(path: String, apiKey: String, zmax: Int = 16): String {
        val script = appContext.assets.open("python/gps_route.py")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
        val scriptB64 = b64(script)
        val keyB64 = b64(apiKey)
        val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
        val code = buildString {
            append("import json, base64\n")
            append("g = {'__name__':'__gpsroute_hdfull__', 'workspace':workspace}\n")
            append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
            append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
            append("_key = base64.b64decode('$keyB64').decode('utf-8')\n")
            append("r = g['gps_route_hd_full']($pathExpr, _key, $zmax)\n")
            append("print('__NL_GPSROUTE_HDFULL_JSON__' + json.dumps(r, ensure_ascii=False))\n")
        }
        // Bulk download can take several minutes; generous timeout. It must not hold
        // pythonLock or the viewer's GPX/map calls would block until the download ends.
        val raw = runPythonNoLock(1800, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
        val line = raw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_HDFULL_JSON__") }
            ?: return JSONObject().put("ok", false).put("error", raw.take(4000)).toString()
        val result = line.removePrefix("__NL_GPSROUTE_HDFULL_JSON__")
        // 诊断：把 GPX 清洗情况 + 实际下载的瓦片范围写入本地日志，用于定位"bbox 被拉到全中国"。
        logGpsDiagnosis(path, "hd_full", result)
        return result
    }

    /**
     * 把一次 GPS/天地图操作的诊断结果写入本地日志（NPUAgent/log/log_YYYY_MM_DD_N.txt）。
     * 同时调用 Python 的 gps_route_diagnose() 拿到 GPX 原始/清洗点数与坐标范围，
     * 再附上本次操作的瓦片网格/下载范围。全程 best-effort，绝不抛异常影响主流程。
     */
    private fun logGpsDiagnosis(path: String, op: String, resultJson: String) {
        try {
            val script = appContext.assets.open("python/gps_route.py")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val b64 = { s: String -> android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }
            val scriptB64 = b64(script)
            val pathExpr = if (path.isEmpty()) "None" else "base64.b64decode('${b64(path)}').decode('utf-8')"
            val code = buildString {
                append("import json, base64\n")
                append("g = {'__name__':'__gpsroute_diag__', 'workspace':workspace}\n")
                append("_src = base64.b64decode('$scriptB64').decode('utf-8')\n")
                append("exec(compile(_src, '<gpsroute>', 'exec'), g)\n")
                append("r = g['gps_route_diagnose']($pathExpr)\n")
                append("print('__NL_GPSROUTE_DIAG_JSON__' + json.dumps(r, ensure_ascii=False))\n")
            }
            val diagRaw = runPythonWithTimeout(60, "mail_bridge", "run_code", code, pythonHome, pythonWorkspace)
            val dline = diagRaw.lineSequence().firstOrNull { it.startsWith("__NL_GPSROUTE_DIAG_JSON__") }
            val lines = ArrayList<String>()
            lines.add("op=$op path=$path")
            if (dline != null) {
                val d = JSONObject(dline.removePrefix("__NL_GPSROUTE_DIAG_JSON__"))
                lines.add("GPX: raw_points=${d.opt("raw_points")} clean_points=${d.opt("clean_points")} dropped=${d.opt("dropped")}")
                lines.add("auto_speed=${d.opt("auto_speed_limit_mps")} m/s (${d.opt("speed_reason")})")
                lines.add("clean_center=${d.opt("clean_center")}")
                lines.add("raw_bounds=${d.opt("raw_bounds")}")
                lines.add("clean_bounds=${d.opt("clean_bounds")}")
                lines.add("track_bbox=${d.opt("track_bbox")} span_deg=${d.opt("bbox_span_deg")}")
                lines.add("bbox_center_km_from_Kowloon=${d.opt("bbox_center_km_from_Kowloon")}")
                lines.add("tile_grids=${d.opt("tile_grids")}")
                lines.add("suspect_outliers=${d.opt("suspect_outliers")}")
            } else {
                lines.add("GPX diagnose FAILED: ${diagRaw.take(300)}")
            }
            try {
                val r = JSONObject(resultJson)
                lines.add("download_result: ok=${r.opt("ok")} zoom=${r.opt("zoom")} mode=${r.opt("mode")} "
                    + "bounds=${r.opt("bounds")} tiles_total=${r.opt("tiles_total")} "
                    + "selected_per_layer=${r.opt("selected_tiles_per_layer")} downloaded=${r.opt("tiles_downloaded")} "
                    + "already=${r.opt("tiles_already")} failed=${r.opt("tiles_failed")}")
            } catch (_: Throwable) { }
            DiagnosticLog.logLines("GPS", lines)
        } catch (e: Throwable) {
            DiagnosticLog.log("GPS", "diagnosis write failed: ${e.message}")
        }
    }

    // ---------- Location & public media ----------
    // These tools read runtime-granted permissions requested once at Activity startup, so they
    // work from the local HTTP thread without an Activity to host a permission dialog.

    private fun permissionGranted(permission: String): Boolean =
        appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun mediaPermission(kind: String): String = when (kind.lowercase(Locale.ROOT)) {
        "image", "images", "photo", "photos" ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
        "video", "videos" ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                android.Manifest.permission.READ_MEDIA_VIDEO else android.Manifest.permission.READ_EXTERNAL_STORAGE
        "audio", "music" ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
    }

    /**
     * get_location: prefer a fresh single fix for up to `maxWaitMs`, fall back to the cached
     * last-known location. Returns JSON so the LLM gets machine-readable coordinates.
     */
    private fun getLocation(args: JSONObject): String {
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
        if (!permissionGranted(fine) && !permissionGranted(coarse)) {
            return "[tool_error] 定位权限未授予；请在 App 启动时允许位置权限。"
        }
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return "[tool_error] LocationManager 不可用"
        val provider = when {
            permissionGranted(fine) && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return "[tool_error] 设备未开启定位服务（GPS 和网络定位均关闭）。"
        }
        val maxWaitMs = args.optInt("maxWaitMs", 4_000).coerceIn(0, 15_000)
        var fresh: Location? = null
        if (maxWaitMs > 0) {
            val latch = CountDownLatch(1)
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) { fresh = location; latch.countDown() }
                override fun onProviderDisabled(provider: String) { latch.countDown() }
                override fun onProviderEnabled(provider: String) {}
            }
            try {
                @Suppress("MissingPermission")
                lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                latch.await(maxWaitMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (e: SecurityException) {
                return "[tool_error] 定位权限被拒绝: ${e.message}"
            } finally {
                lm.removeUpdates(listener)
            }
        }
        val loc = fresh ?: try {
            @Suppress("MissingPermission")
            lm.getLastKnownLocation(provider)
        } catch (e: SecurityException) {
            return "[tool_error] 定位权限被拒绝: ${e.message}"
        } ?: return "[tool_error] 暂时无法获取定位（可能室内无 GPS 信号且无缓存）；稍后重试。"
        val out = JSONObject().apply {
            put("latitude", loc.latitude)
            put("longitude", loc.longitude)
            put("accuracyMeters", loc.accuracy.toDouble())
            put("provider", loc.provider)
            put("altitudeMeters", if (loc.hasAltitude()) loc.altitude else JSONObject.NULL)
            put("speedMps", if (loc.hasSpeed()) loc.speed.toDouble() else JSONObject.NULL)
            put("timestamp", SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(loc.time)))
            put("fresh", fresh != null)
        }
        return out.toString()
    }

    private fun mediaCollection(kind: String): Uri = when (kind.lowercase(Locale.ROOT)) {
        "image", "images", "photo", "photos" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        "video", "videos" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        "audio", "music" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        "download", "downloads", "file", "files", "document", "documents" -> MediaStore.Files.getContentUri("external")
        else -> MediaStore.Files.getContentUri("external")
    }

    /** list_media: enumerate public media through MediaStore (no raw filesystem paths). */
    private fun listMedia(args: JSONObject): String {
        val kind = args.optString("kind", "image").ifBlank { "image" }
        val permission = mediaPermission(kind)
        if (!permissionGranted(permission)) {
            return "[tool_error] 媒体读取权限未授予（$permission）；请在 App 启动时允许照片/视频/音乐权限。"
        }
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val nameFilter = args.optString("nameContains", "")
        val collection = mediaCollection(kind)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        val selection: String?
        val selectionArgs: Array<String>?
        if (nameFilter.isNotBlank()) {
            selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            selectionArgs = arrayOf("%$nameFilter%")
        } else {
            selection = null
            selectionArgs = null
        }
        val rows = ArrayList<JSONObject>()
        try {
            // MediaStore/SQLite on Android rejects a raw "LIMIT" in sortOrder ("Invalid token LIMIT");
            // sort descending and stop after `limit` rows in the cursor loop instead.
            appContext.contentResolver.query(
                collection, projection, selection, selectionArgs,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idI = c.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameI = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeI = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeI = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateI = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val relI = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                while (c.moveToNext() && rows.size < limit) {
                    val id = if (idI >= 0) c.getLong(idI) else -1L
                    rows.add(JSONObject().apply {
                        put("id", id)
                        put("name", if (nameI >= 0) c.getString(nameI) else "")
                        put("mime", if (mimeI >= 0) c.getString(mimeI) else "")
                        put("sizeBytes", if (sizeI >= 0) c.getLong(sizeI) else 0L)
                        put("modified", if (dateI >= 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(c.getLong(dateI) * 1000)) else "")
                        put("relativePath", if (relI >= 0) c.getString(relI) else "")
                        put("uri", if (id >= 0) "$collection/$id" else "")
                    })
                }
            }
        } catch (e: Exception) {
            return "[tool_error] MediaStore 查询失败: ${e.message ?: e.javaClass.simpleName}"
        }
        val arr = org.json.JSONArray()
        rows.forEach { arr.put(it) }
        return if (rows.isEmpty()) "没有找到匹配的公共媒体文件（kind=$kind）。"
        else "共 ${rows.size} 项（public media）：\n" + arr.toString(2)
    }

    /**
     * read_media: read a public media document by content:// uri or by kind+id.
     * Text-like files are returned as text (truncated); images may be downsampled to a
     * data: URI for direct display in a chat bubble.
     */
    private fun readMedia(args: JSONObject): String {
        val kind = args.optString("kind", "image").ifBlank { "image" }
        val permission = mediaPermission(kind)
        if (!permissionGranted(permission)) {
            return "[tool_error] 媒体读取权限未授予（$permission）；请在 App 启动时允许照片/视频/音乐权限。"
        }
        val uri: Uri = args.optString("uri", "").takeIf { it.startsWith("content://") }?.let(Uri::parse)
            ?: args.optLong("id", -1L).takeIf { it > 0 }?.let { android.content.ContentUris.withAppendedId(mediaCollection(kind), it) }
            ?: return "[tool_error] 需要提供 content:// uri 或 id（先用 list_media 获取）。"
        val asImageDataUri = args.optBoolean("asDataUri", false)
        val maxChars = args.optInt("maxChars", 20_000).coerceIn(500, 200_000)
        try {
            if (asImageDataUri) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val boundsStream = appContext.contentResolver.openInputStream(uri)
                    ?: return "[tool_error] 无法打开媒体文件（uri=$uri）"
                boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
                // decodeStream returns null with inJustDecodeBounds=true by design — only the
                // Options dimensions matter. A missing dimension here is the real failure signal.
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return "[tool_error] 媒体不是可解码图片或尺寸无效（uri=$uri）"
                }
                val maxEdge = args.optInt("maxEdge", 1024).coerceIn(256, 2048)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) > maxEdge) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                var bitmap = appContext.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: return "[tool_error] 媒体解码失败"
                val scale = minOf(1f, maxEdge.toFloat() / maxOf(bitmap.width, bitmap.height))
                if (scale < 1f) {
                    val resized = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true)
                    if (resized !== bitmap) { bitmap.recycle(); bitmap = resized }
                }
                val bytes = ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) { "无法编码图片" }
                    out.toByteArray()
                }
                bitmap.recycle()
                return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
            val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
                val capped = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (total < 500_000) {
                    val read = input.read(buffer, 0, minOf(buffer.size, 500_000 - total))
                    if (read < 0) break
                    capped.write(buffer, 0, read)
                    total += read
                }
                capped.toByteArray()
            } ?: return "[tool_error] 无法打开媒体文件（uri=$uri）"
            if (bytes.isEmpty()) return "(空文件)"
            val hasBinary = bytes.take(4096).any { b -> b == 0.toByte() }
            if (hasBinary) {
                return "[tool_error] 该媒体是二进制文件（图片/视频/音频）；如需在对话里显示图片，请用 asDataUri=true 读取并渲染。"
            }
            val text = String(bytes, Charsets.UTF_8)
            return if (text.length > maxChars) text.take(maxChars) + "\n…[已截断 ${text.length - maxChars} 字符]" else text
        } catch (e: Exception) {
            return "[tool_error] 读取媒体失败: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun editFile(args: JSONObject): String {
        val path = args.optString("path")
        var content = readTextFile(path)
        val edits = args.optJSONArray("edits") ?: throw IllegalArgumentException("edits array is required")
        for (i in 0 until edits.length()) {
            val edit = edits.optJSONObject(i) ?: continue
            val oldText = edit.optString("oldText")
            val newText = edit.optString("newText")
            require(oldText.isNotEmpty()) { "oldText must not be empty" }
            val first = content.indexOf(oldText)
            require(first >= 0) { "oldText not found in $path" }
            require(content.indexOf(oldText, first + oldText.length) < 0) { "oldText is not unique in $path" }
            content = content.replaceRange(first, first + oldText.length, newText)
        }
        writeTextFile(path, content)
        return "Edited $path (${edits.length()} replacement(s))"
    }

    private fun executeShell(args: JSONObject): String {
        val command = args.optString("command").trim()
        require(command.isNotEmpty()) { "command is required" }
        val timeoutSeconds = args.optInt("timeout", 15).let { if (it == 0) 30 else it.coerceIn(1, 30) }
        val process = ProcessBuilder("/system/bin/sh", "-c", command).directory(appContext.filesDir).start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val readers = Executors.newFixedThreadPool(2)
        val stdout = readers.submit { process.inputStream.use { it.copyTo(out) } }
        val stderr = readers.submit { process.errorStream.use { it.copyTo(err) } }
        try {
            if (!process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "[tool_error] Android sandbox command timed out after ${timeoutSeconds}s"
            }
            stdout.get(2, TimeUnit.SECONDS); stderr.get(2, TimeUnit.SECONDS)
            return buildString {
                append("exit=${process.exitValue()}\n")
                append(out.toString(Charsets.UTF_8.name()).take(20_000))
                val error = err.toString(Charsets.UTF_8.name())
                if (error.isNotBlank()) append("\nstderr:\n").append(error.take(8_000))
            }
        } finally {
            readers.shutdownNow()
            process.destroy()
        }
    }

    /** Call a mail_bridge function on the current thread. Used for quick probes. */
    private fun callPython(function: String, vararg arguments: Any): String =
        python.getModule("mail_bridge").callAttr(function, *arguments).toString()

    /**
     * Run a mail_bridge function on a background thread with a hard timeout.
     * Chaquopy calls hold the GIL, so Future.cancel cannot interrupt Python code;
     * on timeout we return an error and discard this executor (a fresh one is created
     * next call) to avoid reusing a potentially stuck thread.
     */
    private fun runPythonImpl(
        timeoutSeconds: Int, module: String, function: String,
        useLock: Boolean, arguments: Array<out Any>
    ): String {
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit(Callable {
            if (useLock) {
                // Serialize plotting calls: create-figure -> export -> close("all") must be atomic.
                synchronized(pythonLock) { python.getModule(module).callAttr(function, *arguments).toString() }
            } else {
                // Tile-only bulk work never touches matplotlib; must not block the viewer's
                // quick Python calls for the duration of a multi-minute download.
                python.getModule(module).callAttr(function, *arguments).toString()
            }
        })
        return try {
            future.get(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            "[tool_error] Python call timed out after ${timeoutSeconds}s (mail server may be unreachable)"
        } catch (e: Exception) {
            "[tool_error] Python call failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            executor.shutdownNow()
        }
    }

    private fun runPythonWithTimeout(timeoutSeconds: Int, module: String, function: String, vararg arguments: Any): String =
        runPythonImpl(timeoutSeconds, module, function, true, arguments)

    /** For long tile-download jobs that don't use matplotlib; skips the figure lock. */
    private fun runPythonNoLock(timeoutSeconds: Int, module: String, function: String, vararg arguments: Any): String =
        runPythonImpl(timeoutSeconds, module, function, false, arguments)

    private fun glob(pattern: String, cwd: String): String {
        require(pattern.isNotBlank()) { "pattern is required" }
        val regex = globRegex(pattern.replace('\\', '/'))
        val matches = workspace.files(cwd).filter { (_, file) -> !file.isDirectory }
            .map { it.first }
            .filter { regex.matcher(it).matches() }
            .take(200).toList()
        return if (matches.isEmpty()) "No workspace files matched: $pattern" else matches.joinToString("\n")
    }

    private fun grep(args: JSONObject): String {
        val source = args.optString("pattern")
        require(source.isNotBlank()) { "pattern is required" }
        val options = if (args.optBoolean("ignoreCase", false)) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        val pattern = Pattern.compile(source, options)
        val include = args.optString("include", "*").ifBlank { "*" }
        val glob = globRegex(include.replace('\\', '/'))
        val root = args.optString("path", "")
        val context = args.optInt("contextLines", 0).coerceIn(0, 3)
        val results = ArrayList<String>()
        for ((relative, file) in workspace.files(root)) {
            if (file.isDirectory || !glob.matcher(relative.substringAfterLast('/')).matches()) continue
            if (file.length() > 2_000_000L) continue
            val lines = try { workspace.openText(relative, 2_000_000).lines() } catch (_: Exception) { continue }
            for (i in lines.indices) {
                if (!pattern.matcher(lines[i]).find()) continue
                val first = (i - context).coerceAtLeast(0)
                val last = (i + context).coerceAtMost(lines.lastIndex)
                for (lineIndex in first..last) {
                    results.add("$relative:${lineIndex + 1}${if (lineIndex == i) ":" else "-"} ${lines[lineIndex]}")
                }
                if (results.size >= 200) return results.joinToString("\n")
            }
        }
        return if (results.isEmpty()) "No matches" else results.joinToString("\n")
    }

    private fun webSearch(query: String, requestedCount: Int): String {
        require(query.isNotBlank()) { "query is required" }
        val engines = listOf<Callable<List<SearchHit>>>(
            Callable { searchBing(query) },
            Callable { searchDuckDuckGo(query) },
            Callable { searchBaidu(query) }
        )
        val pool = Executors.newFixedThreadPool(3)
        try {
            val failures = mutableListOf<String>()
            val results = pool.invokeAll(engines, 15, TimeUnit.SECONDS)
                .flatMap { future ->
                    try { future.get() } catch (e: Exception) {
                        failures += (e.cause?.message ?: e.message ?: e.javaClass.simpleName)
                        emptyList()
                    }
                }
            val distinct = linkedMapOf<String, SearchHit>()
            results.forEach { hit ->
                val key = canonical(hit.url)
                if (key.isNotBlank()) {
                    val existing = distinct[key]
                    if (existing == null) distinct[key] = hit else {
                        existing.score += hit.score
                        if (existing.snippet.length < hit.snippet.length) existing.snippet = hit.snippet
                    }
                }
            }
            val top = distinct.values.sortedByDescending { it.score }.take(requestedCount.coerceIn(1, 10))
            if (top.isEmpty()) {
                val detail = failures.distinct().take(3).joinToString("; ").take(400)
                return "Android web_search 工具已启用，但搜索引擎没有返回结果；请检查手机网络或搜索引擎连通性。" +
                    if (detail.isBlank()) "" else " 诊断：$detail"
            }
            return top.mapIndexed { i, hit -> "${i + 1}. ${hit.title}\n   ${hit.url}\n   ${hit.snippet}" }.joinToString("\n\n")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun searchBing(query: String): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = fetchDocument("https://www.bing.com/search?q=$encoded", 800_000)
        return document.select("li.b_algo").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst("h2 a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href")
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.selectFirst(".b_caption p")?.text().orEmpty(), 1.0 / (i + 1))
        }
    }

    private fun searchDuckDuckGo(query: String): List<SearchHit> {
        val body = "q=" + URLEncoder.encode(query, "UTF-8")
        val document = Jsoup.parse(requestText("https://html.duckduckgo.com/html/", "POST", body, 800_000))
        return document.select(".result").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst(".result__a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.selectFirst(".result__snippet")?.text().orEmpty(), 0.85 / (i + 1))
        }
    }

    private fun searchBaidu(query: String): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = fetchDocument("https://www.baidu.com/s?wd=$encoded", 800_000)
        return document.select(".result").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst("h3 a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href")
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.select(".c-abstract, .content-right_8Zs40").text(), 0.75 / (i + 1))
        }
    }

    private fun webFetch(address: String, maxChars: Int): String {
        val uri = Uri.parse(address)
        require(uri.scheme == "http" || uri.scheme == "https") { "Only http/https URLs are supported" }
        val document = fetchDocument(address, 2_000_000)
        val title = document.title().trim()
        val text = document.body().text().take(maxChars.coerceIn(1_000, 40_000))
        return buildString {
            if (title.isNotBlank()) append("# ").append(title).append("\n")
            append("URL: ").append(address).append("\n\n").append(text)
        }
    }

    private data class SearchHit(val title: String, val url: String, var snippet: String, var score: Double)

    private fun canonical(address: String): String = try {
        Uri.parse(address).buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
    } catch (_: Exception) { "" }

    private fun fetchDocument(address: String, maxBytes: Int): org.jsoup.nodes.Document =
        Jsoup.parse(requestText(address, "GET", null, maxBytes), address)

    private fun requestText(address: String, method: String, body: String?, maxBytes: Int): String {
        var current = URL(address)
        var currentMethod = method
        var currentBody = body
        repeat(4) { redirectCount ->
            val approvedAddresses = resolvePublicHost(current)
            val pinnedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname.equals(current.host, ignoreCase = true)) { "Cross-host DNS lookup blocked" }
                    return approvedAddresses
                }
            }
            val pinnedClient = httpClient.newBuilder().dns(pinnedDns).build()
            val requestBody = currentBody?.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())
            val request = Request.Builder().url(current)
                .header("User-Agent", "Mozilla/5.0 (Android) LocalLLMTest/1.0")
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                .apply {
                    when (currentMethod.uppercase(Locale.ROOT)) {
                        "POST" -> post(requestBody ?: ByteArray(0).toRequestBody())
                        "GET" -> get()
                        else -> throw IllegalArgumentException("Unsupported HTTP method")
                    }
                }.build()
            pinnedClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code in 300..399) {
                    val location = response.header("Location") ?: throw IllegalStateException("Redirect without Location")
                    if (redirectCount == 3) throw IllegalStateException("Too many redirects")
                    current = URL(current, location)
                    if (code == 303 || ((code == 301 || code == 302) && currentMethod.equals("POST", true))) {
                        currentMethod = "GET"; currentBody = null
                    }
                    return@repeat
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code from ${current.host}")
                val bytes = (response.body?.byteStream() ?: throw IllegalStateException("Empty response body")).use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0 || total >= maxBytes) break
                        val write = minOf(read, maxBytes - total)
                        output.write(buffer, 0, write); total += write
                    }
                    output.toByteArray()
                }
                return bytes.toString(Charsets.UTF_8)
            }
        }
        throw IllegalStateException("Could not fetch URL")
    }

    private fun resolvePublicHost(url: URL): List<InetAddress> {
        require(url.protocol == "http" || url.protocol == "https") { "Only http/https URLs are supported" }
        require(url.port == -1 || url.port == if (url.protocol == "https") 443 else 80) { "Only standard HTTP/HTTPS ports are allowed" }
        require(url.userInfo.isNullOrBlank()) { "URL user information is not allowed" }
        val host = url.host.lowercase(Locale.ROOT)
        require(host != "localhost" && !host.endsWith(".localhost") && !host.endsWith(".local")) { "Local network addresses are blocked for web tools" }
        val addresses = InetAddress.getAllByName(host).toList()
        require(addresses.isNotEmpty() && addresses.all(::isPublicAddress)) {
            "Private, local, or reserved network addresses are blocked for web tools"
        }
        return addresses
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        if (address is Inet4Address) {
            val b = address.address.map { it.toInt() and 0xff }
            val a = b[0]; val second = b[1]
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false
            if (a == 100 && second in 64..127) return false // shared address space
            if (a == 169 && second == 254) return false
            if (a == 172 && second in 16..31) return false
            if (a == 192 && (second == 168 || (second == 0 && b[2] == 0) || (second == 0 && b[2] == 2))) return false
            if (a == 198 && (second == 18 || second == 19 || (second == 51 && b[2] == 100))) return false
            if (a == 203 && second == 0 && b[2] == 113) return false
            if (a == 255) return false
        } else {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            if (first == 0xfc || first == 0xfd || (first == 0xfe && (bytes[1].toInt() and 0xc0) == 0x80)) return false
        }
        return true
    }

    private class Expression(source: String) {
        private val input = source
        private var pos = 0

        fun evaluate(): String {
            require(input.isNotBlank()) { "expression is required" }
            val value = parseExpression()
            skipSpaces()
            require(pos == input.length) { "Unexpected character at position $pos" }
            require(value.isFinite()) { "Result is not finite" }
            return if (value % 1.0 == 0.0 && kotlin.math.abs(value) < Long.MAX_VALUE.toDouble()) value.toLong().toString() else value.toString()
        }

        private fun parseExpression(): Double {
            var value = parseTerm()
            while (true) {
                skipSpaces()
                value = when (peek()) {
                    '+' -> { pos++; value + parseTerm() }
                    '-' -> { pos++; value - parseTerm() }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double {
            var value = parseFactor()
            while (true) {
                skipSpaces()
                value = when (peek()) {
                    '*' -> { pos++; value * parseFactor() }
                    '/' -> { pos++; val divisor = parseFactor(); require(divisor != 0.0) { "Division by zero" }; value / divisor }
                    '%' -> { pos++; val divisor = parseFactor(); require(divisor != 0.0) { "Division by zero" }; value % divisor }
                    else -> return value
                }
            }
        }

        private fun parseFactor(): Double {
            skipSpaces()
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '-') { pos++; return -parseFactor() }
            if (peek() == '(') {
                pos++
                val value = parseExpression()
                skipSpaces()
                require(peek() == ')') { "Missing closing parenthesis" }
                pos++
                return value
            }
            val start = pos
            while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
            require(pos > start) { "Expected a number at position $pos" }
            return input.substring(start, pos).toDoubleOrNull() ?: throw IllegalArgumentException("Invalid number")
        }

        private fun skipSpaces() { while (peek()?.isWhitespace() == true) pos++ }
        private fun peek(): Char? = input.getOrNull(pos)
    }
}
