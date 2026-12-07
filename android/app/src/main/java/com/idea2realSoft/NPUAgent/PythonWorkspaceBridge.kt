package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONObject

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
        return "Wrote $path (${bytes.size} bytes)"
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
