package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences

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

    /** Overwrite/create a UTF-8 text file relative to the workspace root (creates parent dirs). */
    fun writeText(path: String, content: String): String {
        workspace.writeText(path, content)
        return "Wrote $path"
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
