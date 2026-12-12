package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject

/**
 * Thread-safe progress snapshot for the online HD tile render. Python pushes updates through
 * [PythonWorkspaceBridge.reportHdProgress]; the WebView polls GET /gpsroute-hd-progress.
 * Only counts/phase are stored — no key or path ever goes through here.
 */
object HdProgress {
    @Volatile var active = false
        private set
    @Volatile var done = 0
        private set
    @Volatile var total = 0
        private set
    @Volatile var phase = ""
        private set

    fun start() { done = 0; total = 0; phase = "准备瓦片"; active = true }
    fun update(done: Int, total: Int, phase: String) {
        this.done = done; this.total = total; this.phase = phase; this.active = true
    }
    fun finish() { active = false }
    fun json(): JSONObject = JSONObject()
        .put("active", active)
        .put("done", done)
        .put("total", total)
        .put("percent", if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0)
        .put("phase", phase)
}

/**
 * SAF-backed file access exposed to the embedded Chaquopy Python.
 *
 * Python's own open()/os.* run through the app's Linux uid and can only touch app-private
 * files + media-type files on /sdcard — a .gpx/.md under the workspace is Permission denied.
 * This bridge delegates instead to [WorkspaceFiles], which reads/writes via a DocumentFile
 * tree (SAF), so Python gets the exact same capability as the Kotlin `glob`/`read`/`write`
 * tools without granting broad storage permission or touching the shell channel.
 *
 * All methods are public with simple JVM types because Chaquopy calls them through Java
 * reflection. Keep signatures free of Kotlin default args and internal types.
 */
class PythonWorkspaceBridge internal constructor(private val workspace: WorkspaceFiles) {

    /** Small LRU of tile bytes: repeat zooms over the same area skip SAF entirely. */
    private val tileByteCache = object : LinkedHashMap<String, ByteArray>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 512
    }
    /** One SAF listing per tile directory; invalidated when a tile is written. */
    private val tileDocCache = mutableMapOf<String, Map<String, DocumentFile>>()

    /** Read a UTF-8 text file relative to the workspace root, up to maxChars characters. */
    fun readText(path: String, maxChars: Int): String = workspace.openText(path, maxChars.coerceIn(1, 2_000_000))

    /**
     * Read a bounded line window as JSON: {startLine, nextLine, lines[], text, truncated, totalLinesHint}.
     * Streams only the requested slice — use this for large files instead of readText().
     * nextLine = -1 means EOF reached in this page.
     */
    fun readRange(path: String, startLine: Int, lineCount: Int, maxChars: Int): String {
        val window = workspace.readLines(path, startLine, lineCount, maxChars)
        return JSONObject()
            .put("startLine", window.startLine)
            .put("nextLine", window.nextLine)
            .put("text", window.text)
            .put("lineCount", window.lines.size)
            .put("truncated", window.truncated)
            .toString()
    }

    /** Overwrite/create a UTF-8 text file relative to the workspace root (creates parent dirs). */
    fun writeText(path: String, content: String): String {
        workspace.writeText(path, content)
        return "Wrote $path"
    }

    /**
     * Write binary bytes (given as a base64 string) to a workspace file. Used by the plot tool
     * to persist the rendered PNG/GIF so it can be referenced by filename later.
     */
    fun writeBytes(path: String, base64: String): String {
        val bytes = try {
            Base64.decode(base64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 for $path: ${e.message}")
        }
        workspace.writeBytes(path, bytes)
        if (path.contains("/tiles/")) {
            synchronized(tileDocCache) { tileDocCache.clear() }
        }
        return "Wrote $path (${bytes.size} bytes)"
    }

    /**
     * Read a workspace file as base64. Used by the HD tile cache to reuse previously
     * downloaded Tianditu tiles. Returns "" when the file does not exist.
     */
    fun readBytes(path: String): String {
        synchronized(tileByteCache) {
            tileByteCache[path]?.let { return Base64.encodeToString(it, Base64.NO_WRAP) }
        }
        val doc = workspace.resolveFile(path) ?: return ""
        val input = workspace.openDocument(doc) ?: return ""
        val bytes = input.use { it.readBytes() }
        synchronized(tileByteCache) { tileByteCache[path] = bytes }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /**
     * Read a batch of tile files from ONE SAF directory listing. The previous per-tile
     * readBytes() path did 5 findFile() calls per file (~200ms each); with 270 tiles in
     * a z16 viewport the offline mosaic took nearly a minute. Returns JSON {name: base64}.
     */
    fun readTileBatch(dirPath: String, namesCsv: String): String {
        val wanted = namesCsv.split('\n').filter { it.isNotBlank() }.toHashSet()
        val out = JSONObject()
        val missing = mutableSetOf<String>()
        synchronized(tileByteCache) {
            for (name in wanted) {
                val key = "$dirPath/$name"
                val bytes = tileByteCache[key]
                if (bytes != null) out.put(name, Base64.encodeToString(bytes, Base64.NO_WRAP))
                else missing += name
            }
        }
        if (missing.isEmpty()) return out.toString()
        var docs = synchronized(tileDocCache) { tileDocCache[dirPath] }
        if (docs == null) {
            val dir = workspace.resolveDir(dirPath) ?: return out.toString()
            docs = try {
                dir.listFiles().filter { it.isFile && it.name != null }
                    .associateBy { it.name!! }
            } catch (_: Exception) { return out.toString() }
            synchronized(tileDocCache) { tileDocCache[dirPath] = docs!! }
        }
        try {
            for (name in missing) {
                val doc = docs!![name] ?: continue
                val bytes = workspace.openDocument(doc)?.use { it.readBytes() } ?: continue
                synchronized(tileByteCache) { tileByteCache["$dirPath/$name"] = bytes }
                out.put(name, Base64.encodeToString(bytes, Base64.NO_WRAP))
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    /**
     * Push HD tile-download progress from Python (called by workspace.report_progress).
     * Counts/phase only — the key never travels through this method.
     */
    fun reportHdProgress(done: Int, total: Int, phase: String) {
        HdProgress.update(done, total, phase)
    }

    /** Glob match over the workspace tree; returns newline-joined relative paths ("" if none). */
    fun globFiles(pattern: String, cwd: String): String {
        require(pattern.isNotBlank()) { "pattern is required" }
        val regex = globRegex(pattern.replace('\\', '/'))
        return workspace.files(cwd)
            .filter { (_, file) -> !file.isDirectory }
            .map { it.first }
            .filter { regex.matcher(it).matches() }
            .take(200)
            .joinToString("\n")
    }

    /** List all files under a workspace-relative directory; newline-joined relative paths. */
    fun listFiles(path: String): String = workspace.files(path).map { it.first }.take(500).joinToString("\n")

    /** Whether a file exists at a workspace-relative path. */
    fun exists(path: String): Boolean = workspace.resolveFile(path) != null

    companion object {
        fun create(context: Context, preferences: SharedPreferences): PythonWorkspaceBridge =
            PythonWorkspaceBridge(WorkspaceFiles(context, preferences))
    }
}
