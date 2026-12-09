package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import androidx.documentfile.provider.DocumentFile
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

internal class LocalWebServer(
    private val appContext: Context,
    private val preferences: SharedPreferences,
    private val apiToken: String
) : NanoHTTPD("127.0.0.1", 18690) {
    private val chats = ChatDatabase(appContext)
    private val skillStore = SkillStore(appContext)
    private val memoryStore = MemoryStore(appContext)
    private val tools = LocalTools(appContext, preferences, skillStore, memoryStore)

    override fun serve(session: IHTTPSession): Response {
        return try {
            val path = session.uri ?: "/"
            if (path.startsWith("/api/") && !authorized(session)) {
                return json(JSONObject().put("ok", false).put("error", "Unauthorized local API request"), Response.Status.UNAUTHORIZED)
            }
            when {
                (path == "/" || path == "/index.html") && session.method == Method.GET -> asset("index.html", "text/html; charset=utf-8")
                path == "/config.json" && session.method == Method.GET -> config()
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
                // Headless GPSRoute analysis: no LLM, no model load. Bound to 127.0.0.1 and
                // path is restricted to GPSTrack/*.gpx to prevent directory traversal.
                path == "/gpsroute" && session.method == Method.GET -> gpsRoute(session)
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
