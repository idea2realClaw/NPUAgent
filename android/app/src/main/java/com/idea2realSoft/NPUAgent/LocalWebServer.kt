package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import androidx.documentfile.provider.DocumentFile
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File

internal class LocalWebServer(
    private val appContext: Context,
    private val preferences: SharedPreferences,
    private val apiToken: String
) : NanoHTTPD("127.0.0.1", 18690) {
    private val chats = ChatDatabase(appContext)
    private val skillStore = SkillStore(appContext)
    private val memoryStore = MemoryStore(appContext)
    private val tools = LocalTools(appContext, preferences, skillStore, memoryStore)
    /** Lazy Tianditu tile service for the WebView slippy-map basemap (see /gpsroute-tile). */
    private val tileCache = TiandituTileCache(appContext, preferences) { ensureTiandituKey() }
    @Volatile private var fullDownloadRunning = false

    companion object {
        // Private, app-scoped storage of the decrypted Tianditu API key (never leaves the app).
        private const val PREF_TIANDITU_KEY = "tianditu_api_key"
    }

    override fun serve(session: IHTTPSession): Response {
        return try {
            val path = session.uri ?: "/"
            if (path.startsWith("/api/") && !authorized(session)) {
                return json(JSONObject().put("ok", false).put("error", "Unauthorized local API request"), Response.Status.UNAUTHORIZED)
            }
            when {
                (path == "/" || path == "/index.html") && session.method == Method.GET -> asset("index.html", "text/html; charset=utf-8")
                path == "/config.json" && session.method == Method.GET -> config()
                // Loopback diagnostic, no token (like /rec-audio): which storage route is live.
                path == "/storage-status" && session.method == Method.GET -> storageStatus()
                path == "/memory/soul" && session.method == Method.GET ->
                    text(memoryStore.soul(), "text/plain; charset=utf-8")
                path == "/memory/memory" && session.method == Method.GET ->
                    text(memoryStore.memory(), "text/plain; charset=utf-8")
                path == "/skills" && session.method == Method.GET -> skills()
                path == "/api/chat/save" && session.method == Method.POST -> {
                    val body = readBody(session)
                    json(JSONObject().put("ok", true).put("result", chats.save(JSONObject(body))))
                }
                path == "/api/chat/list" && session.method == Method.GET ->
                    json(JSONObject().put("ok", true).put("result", chats.list()))
                path == "/api/chat/get" && session.method == Method.GET ->
                    json(JSONObject().put("ok", true).put("result", chats.get(session.parameters["id"]?.firstOrNull().orEmpty())))
                path == "/api/memory/worklog" && session.method == Method.POST -> {
                    val payload = JSONObject(readBody(session))
                    memoryStore.appendWorklog(payload.optString("role"), payload.optString("content"))
                    json(JSONObject().put("ok", true))
                }
                path == "/api/tool" && session.method == Method.POST -> {
                    val payload = JSONObject(readBody(session))
                    val result = tools.execute(payload.optString("name"), payload.optJSONObject("arguments") ?: JSONObject())
                    json(JSONObject().put("ok", true).put("result", result))
                }
                path == "/api/rag/warmup" && session.method == Method.GET -> ragWarmup()
                path == "/api/rag/search" && session.method == Method.GET -> {
                    val query = session.parameters["q"]?.firstOrNull().orEmpty()
                    val count = session.parameters["k"]?.firstOrNull()?.toIntOrNull() ?: 5
                    val book = session.parameters["book"]?.firstOrNull().orEmpty()
                    val corpus = session.parameters["corpus"]?.firstOrNull() ?: "history"
                    json(JSONObject(tools.searchCorpusJson(query, count, book, corpus)))
                }
                path == "/api/image" && session.method == Method.GET -> image(session.parameters["name"]?.firstOrNull().orEmpty())
                // Serves persisted plot images from Python/plot/ over HTTP. No token needed (an <img>
                // cannot send headers), so the name is strictly validated to that one folder.
                path == "/plot-file" && session.method == Method.GET ->
                    plotFile(session.parameters["name"]?.firstOrNull().orEmpty())
                // Voice recording playback for the WebView recordings dialog (<audio src>).
                // No token (an audio tag cannot send headers); the name is strictly validated
                // to Rec_YYYY_MM_DD_N.wav under recording/. Supports Range for seeking.
                path == "/rec-audio" && session.method == Method.GET ->
                    recAudio(
                        session.parameters["name"]?.firstOrNull().orEmpty(),
                        session.headers.entries.firstOrNull { it.key.equals("range", ignoreCase = true) }?.value
                    )
                // Headless GPSRoute analysis: no LLM, no model load. Bound to 127.0.0.1 and
                // path is restricted to GPSTrack/*.gpx to prevent directory traversal.
                path == "/gpsroute" && session.method == Method.GET -> gpsRoute(session)
                // Lists up to 10 newest GPX files under GPSTrack/ for the track picker.
                // No token, loopback only; names are workspace-relative GPSTrack/*.gpx.
                path == "/gpsroute-list" && session.method == Method.GET -> gpsRouteList()
                // Streams the plain track image generated by GPSRoute into Python/GPSRoute/.
                // No token (an <img> cannot send headers); optional ?path= is whitelisted.
                path == "/gpsroute-image" && session.method == Method.GET -> gpsRouteImage(session)
                // Cleaned GPS points (WGS-84) for drawing the track on a map. No token,
                // loopback only; same strict path validation as /gpsroute.
                path == "/gpsroute-points" && session.method == Method.GET -> gpsRoutePoints(session)
                // Offline basemap track image (Tianditu GS(2024)0650 province outlines + GPS
                // track), rendered on demand. No token (an <img> cannot send headers), no key,
                // loopback only. Regenerates the PNG then streams it.
                path == "/gpsroute-map-image" && session.method == Method.GET -> gpsRouteMapImage(session)
                // Tianditu HD basemap: key unlock (decrypt with user passphrase, store in private prefs)
                // and status probe. Both under /api/ so they require the local token.
                path == "/api/tianditu/status" && session.method == Method.GET -> tiandituStatus()
                path == "/api/tianditu/unlock" && session.method == Method.POST -> tiandituUnlock(session)
                // Live Zipformer NPU ASR (MeetingRecording-style in-memory PCM stream).
                path == "/api/asr-stream/status" && session.method == Method.GET ->
                    json(ZipformerNpuStreamAsr.statusJson().put("ok", true))
                path == "/api/asr-stream/text" && session.method == Method.GET ->
                    json(ZipformerNpuStreamAsr.textJson())
                // High-resolution track image backed by Tianditu online tiles (uses the unlocked key).
                path == "/gpsroute-hd-image" && session.method == Method.GET -> gpsRouteHdImage(session)
                // Slippy-map basemap tile for the WebView tile layer (lazy fetch + SAF cache).
                path == "/gpsroute-tile" && session.method == Method.GET -> gpsRouteTile(session)
                // Live tile-download progress for the HD render, polled by the viewer. No token needed.
                path == "/gpsroute-hd-progress" && session.method == Method.GET -> json(HdProgress.json())
                // One-time near-track z16 offline cache (z8-z15 whole track); status probe.
                path == "/gpsroute-hd-full" && session.method == Method.GET -> gpsRouteHdFull(session)
                path == "/gpsroute-hd-full-status" && session.method == Method.GET -> gpsRouteHdFullStatus(session)
                else -> text("Not found", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
            }
        } catch (e: Exception) {
            android.util.Log.e("LocalLLM-Web", "${session.method} ${session.uri} failed", e)
            json(JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName), Response.Status.INTERNAL_ERROR)
        }
    }

    private fun config(): Response {
        val modelPath = preferences.getString("model_path", null)
        val modelId = preferences.getString("model_id", "") ?: ""
        val modelName = modelPath?.substringAfterLast('/')?.substringAfterLast('\\') ?: ""
        val contextSize = preferences.getInt("context_size", 16_384)
        return json(JSONObject()
            .put("model", modelId)
            .put("api", "http://127.0.0.1:18181")
            .put("nctx", contextSize)
            .put("vit_compute", "")
            .put("model_file", modelName)
            .put("runtime", "llama.cpp-android"))
    }

    /** Loopback diagnostic for SAF vs all-files access and the ASR model/recording paths. */
    private fun storageStatus(): Response {
        val saf = ExternalStorage.hasAccess(appContext)
        val allFiles = ExternalStorage.hasAllFilesAccess(appContext)
        val model = ExternalStorage.directChild(appContext, "models")
            ?.let { File(it, "ggml-medium-q5_0.bin") }
        val recDir = ExternalStorage.directChild(appContext, "recording")
        return json(JSONObject()
            .put("ok", true)
            .put("saf", saf)
            .put("all_files", allFiles)
            .put("model_path", "/sdcard/NPUAgent/models/ggml-medium-q5_0.bin")
            .put("model_visible", model?.exists() ?: false)
            .put("model_size", model?.length() ?: -1L)
            .put("recording_dir", recDir?.absolutePath.orEmpty())
            .put("recording_count", recDir?.listFiles()?.size ?: 0))
    }

    private fun authorized(session: IHTTPSession): Boolean {
        val supplied = session.headers.entries
            .firstOrNull { (name, _) -> name.equals("x-local-llm-token", ignoreCase = true) }
            ?.value
        val matches = supplied != null && java.security.MessageDigest.isEqual(
            supplied.toByteArray(Charsets.UTF_8), apiToken.toByteArray(Charsets.UTF_8)
        )
        if (!matches) {
            android.util.Log.w(
                "LocalLLM-Web",
                "Local API auth rejected ${session.method} ${session.uri}; " +
                    "tokenHeaderPresent=${supplied != null}, tokenLength=${supplied?.length ?: 0}"
            )
        }
        return matches
    }

    private fun ragWarmup(): Response {
        val historyReady = preferences.getString("history_db_path", null)?.let { java.io.File(it).isFile } ?: false
        val biographyReady = preferences.getString("biography_db_path", null)?.let { java.io.File(it).isFile } ?: false
        return json(JSONObject()
            .put("ok", true)
            .put("rag", if (historyReady || biographyReady) "ready" else "disabled")
            .put("backend", "android-sqlite-keyword"))
    }

    private fun skills(): Response {
        val mobileNote = """
            # Android tool environment
            This app runs fully on-device. The default workspace is /sdcard/NPUAgent (created at startup); a
            user-selected Android Storage Access Framework folder overrides it. File paths must be relative to
            the workspace root. Shell commands run in the app's isolated Android sandbox,
            not Windows PowerShell; do not claim Windows paths or host services are available.
            history_search and biography_search query imported LocalLLMTest SQLite indexes locally. Android uses
            FTS5 when available and falls back to LIKE matching on the chunks table when the system SQLite lacks FTS5.
            web_search is also available on Android and searches public web results through the device network;
            use it for online research and do not claim that Android has no search tool. Use webfetch for a URL
            supplied by the user. Search results require an active network connection.
            When the device is online, history_search and biography_search automatically append a
            web_search supplement/correction section at the end of their result; use it to fill gaps and
            correct the local hits (never cite web text as the local 正史/传记原文), and treat offline
            calls as local-only.
            Android retrieval is keyword-based (not the desktop HTP/vector semantic reranker).
            User-created skills live in the app-private files/skills directory and are appended after built-in skills.
            Use create_skill to create or update them; a skill's `match` frontmatter decides when it is injected later.
            Long-term memory lives in /sdcard/NPUAgent/Memory (app-private files/Memory is only a fallback): Soul.md
            and memory.md are injected every turn, and work logs are appended to Memory/worklog/YYYY-MM-DD.md.
            read/write/edit tools expose these as
            Memory/... relative paths. Do not look for desktop skills/*/SKILL.md or Memory/Soul.md absolute paths.
        """.trimIndent()
        val body = listOf(mobileNote, skillStore.allText()).filter { it.isNotBlank() }.joinToString("\n\n")
        return text(body, "text/plain; charset=utf-8")
    }

    /** Stream a persisted plot image from the workspace Python/plot/ folder to an <img> tag. */
    private fun plotFile(name: String): Response {
        // Only allow a bare file name inside Python/plot/, matching what plot_bridge saves.
        val safe = Regex("Plot_[0-9]{8}_[0-9]{6}_[0-9a-f]{6}\\.(png|gif)")
        if (!safe.matches(name)) return text("Invalid plot file name", "text/plain; charset=utf-8", Response.Status.BAD_REQUEST)
        val rel = "Python/plot/$name"
        val doc = tools.resolveWorkspaceFile(rel)
            ?: return text("Plot file not found", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val input = tools.openWorkspaceDocument(doc)
            ?: return text("Cannot read plot file", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val mime = if (name.endsWith(".gif")) "image/gif" else "image/png"
        return newChunkedResponse(Response.Status.OK, mime, input).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Content-Disposition", "inline")
        }
    }

    /**
     * GET /rec-audio?name=Rec_YYYY_MM_DD_N.(wav|m4a) — streams a recording from the SAF
     * recording/ folder to the WebView audio player. Loopback only, no token; the base
     * name is whitelisted so no traversal is possible. Honors a single "bytes=" Range
     * header (206 Partial Content) so HTMLAudioElement can seek.
     */
    private fun recAudio(name: String, rangeHeader: String?): Response {
        if (!Regex("^Rec_[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]+\\.(wav|m4a)$").matches(name)) {
            return text("Invalid recording name", "text/plain; charset=utf-8", Response.Status.BAD_REQUEST)
        }
        val mime = if (name.endsWith(".m4a")) "audio/mp4" else "audio/wav"
        val pair = Recordings.openAudio(appContext, name)
            ?: return text("Recording not found", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val (total, input) = pair
        if (total <= 0L) {
            try { input.close() } catch (_: Exception) { }
            return text("Recording is empty", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        }
        return try {
            val m = rangeHeader?.trim()?.let { Regex("^bytes=(\\d*)-(\\d*)$").find(it) }
            if (m != null) {
                val sStr = m.groupValues[1]
                val eStr = m.groupValues[2]
                var start = if (sStr.isEmpty()) -1L else (sStr.toLongOrNull() ?: -1L)
                var end = if (eStr.isEmpty()) -1L else (eStr.toLongOrNull() ?: -1L)
                if (start < 0 && end > 0) {
                    start = (total - end).coerceAtLeast(0)
                    end = total - 1
                } else {
                    if (start < 0) start = 0
                    if (end < 0 || end >= total) end = total - 1
                }
                if (start > end || start >= total) {
                    try { input.close() } catch (_: Exception) { }
                    return text("Range not satisfiable", "text/plain; charset=utf-8", Response.Status.RANGE_NOT_SATISFIABLE)
                }
                skipFully(input, start)
                val len = end - start + 1
                newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, input, len).apply {
                    addHeader("Content-Range", "bytes $start-$end/$total")
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Cache-Control", "no-store")
                }
            } else {
                newFixedLengthResponse(Response.Status.OK, mime, input, total).apply {
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Cache-Control", "no-store")
                }
            }
        } catch (e: Exception) {
            try { input.close() } catch (_: Exception) { }
            text("Audio read failed", "text/plain; charset=utf-8", Response.Status.INTERNAL_ERROR)
        }
    }

    private fun skipFully(input: java.io.InputStream, n: Long) {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) { left -= skipped; continue }
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) break
            left -= r
        }
    }

    private fun image(name: String): Response {
        val doc = tools.resolveWorkspaceFile(name) ?: return text("Image not found in the selected workspace", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val input = tools.openWorkspaceDocument(doc)
            ?: return text("Cannot read image", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val mime = doc.type?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        return newChunkedResponse(Response.Status.OK, mime, input).apply { addHeader("Cache-Control", "no-store") }
    }

    private fun asset(path: String, mime: String): Response = try {
        val stream = appContext.assets.open(path)
        newChunkedResponse(Response.Status.OK, mime, stream).apply { addHeader("Cache-Control", "no-store") }
    } catch (_: Exception) {
        text("Asset not found", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
    }

    /**
     * GET /gpsroute[?path=GPSTrack/xxx.gpx] — headless GPSRoute, no model load.
     * Not under /api/ so it needs no token (convenient for a one-line curl). The server is
     * already bound to 127.0.0.1 only. The optional path is strictly validated: either empty
     * (auto-select newest) or GPSTrack/<safe-name>.gpx — no slashes/dots beyond the basename.
     */
    /** GET /gpsroute-list — up to 20 newest GPX paths for the track picker. No token, loopback only. */
    private fun gpsRouteList(): Response {
        // listGpxFiles also deletes tracks with <10 points and returns per-file metadata.
        val infos = tools.listGpxFiles(20)
        val arr = org.json.JSONArray()
        infos.forEach { f ->
            arr.put(JSONObject()
                .put("path", f.path)
                .put("points", f.points)
                .put("size", f.sizeBytes))
        }
        return json(JSONObject()
            .put("ok", true)
            .put("files", arr)
            .put("latest", infos.firstOrNull()?.path ?: tools.latestGpxPath()))
    }

    private fun gpsRoute(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty()) {
            val ok = Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)
            if (!ok) {
                return json(JSONObject()
                    .put("ok", false)
                    .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                    Response.Status.BAD_REQUEST)
            }
        }
        val result = tools.gpsRoute(requested)
        return try {
            json(JSONObject(result))
        } catch (_: Exception) {
            json(JSONObject().put("ok", false).put("error", "bad GPSRoute result").put("raw", result.take(600)),
                Response.Status.INTERNAL_ERROR)
        }
    }

    /**
     * GET /gpsroute-points[?path=GPSTrack/xxx.gpx] — cleaned WGS-84 points as JSON.
     * Headless (no model load, no PNG redraw), no token, loopback only. Intended for
     * overlaying the track on a map in the WebView; the map layer itself is loaded by
     * the page from its own provider, so no map key ever lives in this APK.
     */
    private fun gpsRoutePoints(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty()) {
            val ok = Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)
            if (!ok) {
                return json(JSONObject()
                    .put("ok", false)
                    .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                    Response.Status.BAD_REQUEST)
            }
        }
        val result = tools.gpsRoutePoints(requested)
        return try {
            json(JSONObject(result))
        } catch (_: Exception) {
            json(JSONObject().put("ok", false).put("error", "bad GPSRoute points result").put("raw", result.take(600)),
                Response.Status.INTERNAL_ERROR)
        }
    }

    private fun streamMapPng(rel: String, source: String, bounds: String): Response? {
        val doc = tools.resolveWorkspaceFile(rel) ?: return null
        val input = tools.openWorkspaceDocument(doc) ?: return null
        return newChunkedResponse(Response.Status.OK, "image/png", input).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Content-Disposition", "inline")
            addHeader("X-Map-Source", source)
            if (bounds.isNotEmpty()) addHeader("X-Map-Bounds", bounds)
        }
    }

    /**
     * Zero-Python lookup of an already-rendered z13 whole-track HD composite.
     * Prefers the sidecar written by gps_route_hd_image(); for older caches it falls
     * back to the newest z13_* tile window filename and derives its geographic bounds.
     */
    private fun fastHdBase(expectPath: String): Pair<String, String>? {
        try {
            val markerRel = "Python/GPSRoute/hdtiles/z13_base.json"
            if (tools.resolveWorkspaceFile(markerRel) != null) {
                val o = JSONObject(tools.readWorkspaceText(markerRel, 4000))
                val image = o.optString("image", "")
                val markerPath = o.optString("path", "")
                // The composite embeds the track line, so it must belong to the track we
                // are about to show. An empty request resolves to the newest GPX upstream;
                // here expectPath is that resolved path and must match the marker exactly.
                val pathOk = expectPath.isBlank() || markerPath == expectPath
                if (o.optBoolean("ok", false) && image.startsWith("Python/GPSRoute/hdtiles/z") &&
                    image.endsWith(".png") && pathOk) {
                    val ba = o.optJSONArray("bounds")
                    val bounds = if (ba != null && ba.length() == 4)
                        (0 until 4).joinToString(",") { ba.getDouble(it).toString() } else ""
                    return image to bounds
                }
            }
        } catch (_: Exception) { }
        // Legacy fallback: no usable marker → derive bounds from the newest z13_* filename.
        // That filename carries no GPX identity, so it is only safe when no specific track
        // was requested. Never serve an unidentifiable stale composite for "newest track".
        if (expectPath.isNotBlank()) return null
        try {
            val best = tools.listWorkspace("Python/GPSRoute/hdtiles")
                .filter { (rel, _) ->
                    val name = rel.substringAfterLast('/')
                    name.startsWith("z13_") && name.endsWith(".png")
                }
                .maxByOrNull { it.second } ?: return null
            val name = best.first.substringAfterLast('/')
            val m = Regex("z(\\d+)_x(\\d+)_y(\\d+)_n(\\d+)_(\\d+)\\.png").find(name) ?: return null
            val z = m.groupValues[1].toInt()
            val tx0 = m.groupValues[2].toInt()
            val ty0 = m.groupValues[3].toInt()
            val nx = m.groupValues[4].toInt()
            val ny = m.groupValues[5].toInt()
            val n = Math.pow(2.0, z.toDouble())
            val west = tx0 / n * 360.0 - 180.0
            val east = (tx0 + nx) / n * 360.0 - 180.0
            val north = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * ty0 / n))))
            val south = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * (ty0 + ny) / n))))
            val bounds = listOf(west, south, east, north).joinToString(",")
            return best.first to bounds
        } catch (_: Exception) { }
        return null
    }

    /**
     * GET /gpsroute-map-image[?path=GPSTrack/xxx.gpx] — render (on demand) and stream the
     * offline-basemap track image (Python/GPSRoute/track_map.png). Uses bundled Tianditu
     * province outlines, zero API key. No token needed (an <img> sends no headers);
     * loopback only and same strict path validation as /gpsroute.
     */
    private fun gpsRouteMapImage(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty()) {
            val ok = Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)
            if (!ok) {
                return json(JSONObject()
                    .put("ok", false)
                    .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                    Response.Status.BAD_REQUEST)
            }
        }
        // Resolve which track the viewer must show. The analysis card always reads the
        // newest GPX; an empty `path` (the normal "open track viewer" case) must mean the
        // same newest GPX — not "whatever stale image happens to be cached".
        val target = requested.ifBlank { tools.latestGpxPath() }

        // Fast path 1: z13 whole-track HD composite — only when it belongs to `target`.
        // A composite drawn for an older track shows the wrong line; reject it so we fall
        // through and regenerate for the current track.
        fastHdBase(target)?.let { (rel, bounds) ->
            streamMapPng(rel, "hd13", bounds)?.let { return it }
        }

        // Fast path 2: already-rendered offline basemap. Stream the PNG directly; read
        // only the tiny sidecar for bounds. Cache is valid only if it was generated from
        // `target`; otherwise regenerate below so a new GPX never shows the old track.
        val mapRel = "Python/GPSRoute/track_map.png"
        val metaRel = "Python/GPSRoute/track_map.meta.json"
        var mapBounds = ""
        var cacheValid = false
        try {
            val meta = JSONObject(tools.readWorkspaceText(metaRel, 4000))
            val metaPath = meta.optString("path", "")
            if (target.isNotBlank() && metaPath == target) {
                val ba = meta.optJSONArray("bounds")
                if (ba != null && ba.length() == 4) {
                    mapBounds = (0 until 4).joinToString(",") { ba.getDouble(it).toString() }
                }
                cacheValid = true
            }
        } catch (_: Exception) { }
        if (cacheValid && tools.resolveWorkspaceFile(mapRel) != null) {
            streamMapPng(mapRel, "offline", mapBounds)?.let { return it }
        }

        // Slow path: generate the basemap from `target` with Python, then stream it.
        // Pass the explicit path so the drawing and its sidecar are pinned to this GPX.
        val gen = tools.gpsRouteMap(target)
        var genOk = false
        try {
            val obj = JSONObject(gen)
            genOk = obj.optBoolean("ok", false)
            if (!genOk) {
                android.util.Log.w("LocalLLM-Web", "gpsRouteMap failed: ${gen.take(300)}")
            }
            val ba = obj.optJSONArray("bounds")
            if (ba != null && ba.length() == 4) {
                mapBounds = (0 until 4).joinToString(",") { ba.getDouble(it).toString() }
            }
        } catch (_: Exception) { }
        // Only stream after a successful render — otherwise a leftover PNG from an older
        // track would be served as if it were the current one (the exact bug we are fixing).
        if (!genOk) {
            return json(JSONObject().put("ok", false)
                .put("error", "轨迹底图生成失败：" + gen.take(240)),
                Response.Status.INTERNAL_ERROR)
        }
        return streamMapPng(mapRel, "offline", mapBounds)
            ?: text("Basemap image not found (map render failed)", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
    }

    /**
     * Stream the plain track image (Python/GPSRoute/track_clean.png) to an <img>. The PNG
     * must belong to the requested (or newest) GPX; otherwise regenerate it for that track
     * so "看纯轨迹" always matches the current analysis. No token (an <img> sends no headers);
     * ?path= is whitelisted to GPSTrack/<name>.gpx.
     */
    private fun gpsRouteImage(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty() &&
            !Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)) {
            return json(JSONObject().put("ok", false)
                .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                Response.Status.BAD_REQUEST)
        }
        val target = requested.ifBlank { tools.latestGpxPath() }
        val rel = "Python/GPSRoute/track_clean.png"
        val metaRel = "Python/GPSRoute/track_clean.meta.json"
        // Cache hit only when the sidecar pins this PNG to the target track.
        var cacheOk = false
        try {
            val meta = JSONObject(tools.readWorkspaceText(metaRel, 2000))
            if (target.isNotBlank() && meta.optString("path", "") == target) cacheOk = true
        } catch (_: Exception) { }
        if (!cacheOk || tools.resolveWorkspaceFile(rel) == null) {
            // Regenerate for this exact track (plot=True writes PNG + sidecar).
            val gen = tools.gpsRouteCleanImage(target)
            var genOk = false
            try { genOk = JSONObject(gen).optBoolean("ok", false) } catch (_: Exception) { }
            if (!genOk) {
                android.util.Log.w("LocalLLM-Web", "gpsRouteCleanImage failed: ${gen.take(300)}")
                return json(JSONObject().put("ok", false)
                    .put("error", "纯轨迹图生成失败：" + gen.take(240)),
                    Response.Status.INTERNAL_ERROR)
            }
        }
        val doc = tools.resolveWorkspaceFile(rel)
            ?: return text("Track image not found", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val input = tools.openWorkspaceDocument(doc)
            ?: return text("Cannot read track image", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        return newChunkedResponse(Response.Status.OK, "image/png", input).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Content-Disposition", "inline")
        }
    }

    // ---- Tianditu online HD basemap: encrypted key unlock + high-res track image -------------
    // The bundled cipher text is a CryptoJS/OpenSSL "Salted__" AES passphrase ciphertext. The
    // user supplies the passphrase once in the UI; CryptoBridge (byte-compatible with the
    // desktop shared-secret-crypto skill) decrypts it. Only the *plaintext* key is kept, in
    // this app's private SharedPreferences — never returned to the page, never logged.

    private fun tiandituApiKey(): String =
        preferences.getString(PREF_TIANDITU_KEY, "")?.trim().orEmpty()

    /**
     * Auto-unlock: the shared 163-mail passphrase was already used offline to decrypt the
     * bundled cipher, leaving only the Tianditu-specific key in a local (gitignored) asset.
     * The shared passphrase itself is NEVER bundled on the device. On first use we copy that
     * key into private prefs; it is never logged or returned to the page.
     */
    private fun ensureTiandituKey(): String {
        val saved = tiandituApiKey()
        if (saved.isNotEmpty()) return saved
        val plain = try {
            appContext.assets.open("config/tianditu_key.txt")
                .bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        } catch (e: Exception) { "" }
        if (plain.length < 16 || plain.any { it.isWhitespace() }) return ""
        preferences.edit().putString(PREF_TIANDITU_KEY, plain).apply()
        return plain
    }

    private fun tiandituStatus(): Response {
        ensureTiandituKey()
        return json(JSONObject()
            .put("ok", true)
            .put("configured", tiandituApiKey().isNotEmpty()))
    }

    private fun tiandituUnlock(session: IHTTPSession): Response {
        val body = JSONObject(readBody(session))
        val passphrase = body.optString("passphrase", "")
        if (passphrase.isEmpty()) {
            return json(JSONObject().put("ok", false).put("error", "passphrase 不能为空"), Response.Status.BAD_REQUEST)
        }
        val cipher = try {
            appContext.assets.open("config/tianditu_cipher.txt")
                .bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        } catch (e: Exception) {
            return json(JSONObject().put("ok", false).put("error", "内置密文读取失败：${e.message}"),
                Response.Status.INTERNAL_ERROR)
        }
        val plain = try {
            CryptoBridge.decrypt(cipher, passphrase).trim()
        } catch (e: Exception) {
            return json(JSONObject().put("ok", false).put("error", "解密失败：${e.message ?: e.javaClass.simpleName}"),
                Response.Status.BAD_REQUEST)
        }
        // Basic sanity: a Tianditu browser-side tk is a non-trivial token with no whitespace.
        if (plain.length < 16 || plain.any { it.isWhitespace() }) {
            return json(JSONObject().put("ok", false).put("error", "解密结果不像有效的天地图 Key，请检查 passphrase"),
                Response.Status.BAD_REQUEST)
        }
        preferences.edit().putString(PREF_TIANDITU_KEY, plain).apply()
        // Do NOT echo the plaintext key back to the page or into logs.
        return json(JSONObject().put("ok", true).put("configured", true))
    }

    /**
     * GET /gpsroute-hd-image[?path=GPSTrack/xxx.gpx] — online high-resolution track image.
     * Downloads Tianditu tiles around the track bbox (key from private prefs), mosaics them,
     * overlays the cleaned track, and streams the resulting PNG. No token needed (an <img>
     * cannot send headers), loopback only; strict path validation as with other gpsroute endpoints.
     */
    private fun gpsRouteHdImage(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty() &&
            !Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)) {
            return json(JSONObject().put("ok", false)
                .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                Response.Status.BAD_REQUEST)
        }
        val key = ensureTiandituKey()
        if (key.isEmpty()) {
            return json(JSONObject().put("ok", false)
                .put("error", "天地图 Key 未解锁"),
                Response.Status.PRECONDITION_FAILED)
        }
        val zoom = (session.parameters["zoom"]?.firstOrNull()?.toIntOrNull() ?: 15).coerceIn(8, 16) // z16 hard ceiling
        // Optional WGS84 window "west,south,east,north" for zoom-aware re-render of a viewport.
        val bbox = session.parameters["bbox"]?.firstOrNull().orEmpty()
        val safeBbox = if (bbox.isNotBlank()) {
            val nums = bbox.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (nums.size == 4 && nums[0] >= -180 && nums[2] <= 180 && nums[0] < nums[2] &&
                nums[1] >= -85 && nums[3] <= 85 && nums[1] < nums[3]) {
                nums.joinToString(",")
            } else ""
        } else ""
        // Once the near-track offline cache is ready, never hit the network again.
        val offlineOnly = session.parameters["offline"]?.firstOrNull() == "1" || fullRegionReady()
        HdProgress.start()
        val gen = try {
            tools.gpsRouteHdImage(requested, key, zoom, safeBbox, offlineOnly)
        } finally {
            HdProgress.finish()
        }
        var bounds = ""
        var actualZoom = zoom
        var cached = false
        var rel = "Python/GPSRoute/track_map_hd.png"
        try {
            val obj = JSONObject(gen)
            if (!obj.optBoolean("ok", false)) {
                android.util.Log.w("LocalLLM-Web", "gpsRouteHdImage failed: ${gen.take(300)}")
                return json(obj, Response.Status.INTERNAL_ERROR)
            }
            actualZoom = obj.optInt("zoom", zoom)
            cached = obj.optBoolean("cached", false)
            val reported = obj.optString("image", "")
            // Serve only renderer-owned files under the known HD cache directory.
            if (reported.startsWith("Python/GPSRoute/hdtiles/z") && reported.endsWith(".png")) {
                rel = reported
            }
            val ba = obj.optJSONArray("bounds")
            if (ba != null && ba.length() == 4) {
                bounds = (0 until 4).joinToString(",") { ba.getDouble(it).toString() }
            }
        } catch (_: Exception) { }
        val doc = tools.resolveWorkspaceFile(rel)
            ?: return text("HD image not found (render failed)", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        val input = tools.openWorkspaceDocument(doc)
            ?: return text("Cannot read HD image", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        return newChunkedResponse(Response.Status.OK, "image/png", input).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Content-Disposition", "inline")
            // Let the viewer keep pan/zoom anchored when the tile level changes.
            addHeader("X-HD-Zoom", actualZoom.toString())
            addHeader("X-HD-Cached", cached.toString())
            if (bounds.isNotEmpty()) addHeader("X-HD-Bounds", bounds)
        }
    }

    /**
     * GET /gpsroute-tile?z=&x=&y= — one Web-Mercator tile (Tianditu vec+cva composited) for
     * the WebView slippy-map layer. Missing tiles are fetched lazily and written to the SAF
     * tile cache, so panning/zooming to any edge loads the surrounding map automatically.
     * Loopback only; no token (an <img> cannot send headers). z is capped at 16 (offline ceiling).
     */
    private fun gpsRouteTile(session: IHTTPSession): Response {
        val p = session.parameters
        val z = p["z"]?.firstOrNull()?.toIntOrNull() ?: -1
        val x = p["x"]?.firstOrNull()?.toIntOrNull() ?: -1
        val y = p["y"]?.firstOrNull()?.toIntOrNull() ?: -1
        val n = if (z in 8..16) (1 shl z) else 0
        if (n == 0 || x < 0 || y < 0 || x >= n || y >= n) {
            return text("bad tile coordinates", "text/plain; charset=utf-8", Response.Status.BAD_REQUEST)
        }
        val png = tileCache.png(z, x, y)
            ?: return text("tile unavailable", "text/plain; charset=utf-8", Response.Status.NOT_FOUND)
        return newFixedLengthResponse(
            Response.Status.OK, "image/png", java.io.ByteArrayInputStream(png), png.size.toLong()
        ).apply {
            addHeader("Cache-Control", "public, max-age=86400")
        }
    }

    private fun fullRegionReady(): Boolean =
        tools.resolveWorkspaceFile("Python/GPSRoute/hdtiles/z16_near.ready") != null ||
        tools.resolveWorkspaceFile("Python/GPSRoute/hdtiles/z16_full.ready") != null

    /** True only if a ready z16 corridor marker exists AND belongs to `path`.
     *  An empty/legacy marker path is accepted for backward compatibility. Used by
     *  /gpsroute-hd-full so selecting a different GPX re-downloads its own corridor. */
    private fun fullRegionReadyForPath(path: String): Boolean {
        for (marker in listOf("Python/GPSRoute/hdtiles/z16_near.ready",
                              "Python/GPSRoute/hdtiles/z16_full.ready")) {
            if (tools.resolveWorkspaceFile(marker) == null) continue
            if (path.isBlank()) return true
            try {
                val meta = JSONObject(tools.readWorkspaceText(marker, 2000))
                val markerPath = meta.optString("path", "")
                if (markerPath.isBlank() || markerPath == path) return true
            } catch (_: Exception) {
                return true // unreadable marker: let the Python side arbitrate
            }
        }
        return false
    }

    /** GET /gpsroute-hd-full-status?path= — whether the near-track z16 cache is done for
     *  the selected GPX. A marker built for a different track is reported as not ready. */
    private fun gpsRouteHdFullStatus(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        val p = HdProgress.json()
        var fullError = ""
        for (marker in listOf("Python/GPSRoute/hdtiles/z16_near.ready",
                              "Python/GPSRoute/hdtiles/z16_full.ready")) {
            try {
                val text = tools.readWorkspaceText(marker, 2000)
                if (text.isBlank()) continue
                val meta = JSONObject(text)
                // Only consider an error from a marker that belongs to this track.
                val markerPath = meta.optString("path", "")
                val belongs = requested.isBlank() || markerPath.isBlank() || markerPath == requested
                if (belongs && !meta.optBoolean("ok", false)) {
                    fullError = meta.optString("error", "")
                    if (fullError.isNotBlank()) break
                }
            } catch (_: Exception) { }
        }
        return json(JSONObject()
            .put("ok", true)
            .put("ready", fullRegionReadyForPath(requested))
            .put("running", fullDownloadRunning)
            .put("active", p.optBoolean("active", false))
            .put("done", p.optInt("done", 0))
            .put("total", p.optInt("total", 0))
            .put("percent", p.optInt("percent", 0))
            .put("phase", p.optString("phase", ""))
            .put("error", fullError))
    }

    /**
     * GET /gpsroute-hd-full — one-time bulk download of z8-z15 for the whole track bbox
     * plus z16 tiles within 1km of the track polyline. Idempotent: a ready marker
     * short-circuits subsequent calls. Token-free, loopback only.
     */
    private fun gpsRouteHdFull(session: IHTTPSession): Response {
        val requested = session.parameters["path"]?.firstOrNull().orEmpty()
        if (requested.isNotEmpty() &&
            !Regex("^GPSTrack/[A-Za-z0-9_\\-]+\\.gpx$").matches(requested)) {
            return json(JSONObject().put("ok", false)
                .put("error", "path must be empty (newest) or GPSTrack/<name>.gpx"),
                Response.Status.BAD_REQUEST)
        }
        if (fullRegionReadyForPath(requested)) {
            return json(JSONObject().put("ok", true).put("cached", true).put("ready", true))
        }
        val key = ensureTiandituKey()
        if (key.isEmpty()) {
            return json(JSONObject().put("ok", false).put("error", "天地图 Key 未解锁"),
                Response.Status.PRECONDITION_FAILED)
        }
        if (fullDownloadRunning) {
            return json(JSONObject().put("ok", true).put("started", false).put("running", true))
        }
        // Run the long bulk download on a background thread so the HTTP request returns
        // immediately; the viewer polls /gpsroute-hd-full-status for completion + progress.
        fullDownloadRunning = true
        Thread {
            HdProgress.start()
            try {
                tools.gpsRouteHdFull(requested, key, 16)
            } catch (e: Exception) {
                android.util.Log.w("LocalLLM-Web", "full HD download failed: ${e.message}")
            } finally {
                HdProgress.finish()
                fullDownloadRunning = false
            }
        }.apply { isDaemon = true; name = "gpsroute-hd-full" }.start()
        return json(JSONObject().put("ok", true).put("started", true).put("running", true))
    }

    private fun readBody(session: IHTTPSession): String {
        return readUtf8Body(session).ifEmpty { "{}" }
    }

    private fun json(value: JSONObject, status: Response.Status = Response.Status.OK): Response =
        text(value.toString(), "application/json; charset=utf-8", status)

    private fun text(value: String, mime: String, status: Response.Status = Response.Status.OK): Response =
        newFixedLengthResponse(status, mime, value)

    override fun stop() {
        super.stop()
        chats.close()
    }
}
