package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * File tools root. Default is the SAF-granted /sdcard/NPUAgent tree; a user-selected workspace
 * (`workspace_uri`) still wins. Both are DocumentFile trees, so no broad storage permission is needed.
 */
internal class WorkspaceFiles(private val context: Context, private val preferences: SharedPreferences) {
    fun displayRoot(): String {
        if (preferences.getString("workspace_uri", null) != null) {
            return root()?.name ?: "已选工作目录"
        }
        return if (ExternalStorage.hasAccess(context)) ExternalStorage.DISPLAY_PATH else "未设置（需要选择 NPUAgent 文件夹）"
    }

    fun root(): DocumentFile? {
        val workspace = preferences.getString("workspace_uri", null)?.let(Uri::parse)
        if (workspace != null) return DocumentFile.fromTreeUri(context, workspace)
        return ExternalStorage.root(context)
    }

    fun resolveFile(path: String): DocumentFile? {
        val segments = safeSegments(path) ?: return null
        if (segments.isEmpty()) return null
        var current = root() ?: return null
        for (segment in segments) current = current.findFile(segment) ?: return null
        return current.takeIf { it.isFile }
    }

    fun openDocument(document: DocumentFile): InputStream? = context.contentResolver.openInputStream(document.uri)

    fun openText(path: String, maxChars: Int = 200_000): String {
        val file = resolveFile(path) ?: throw IllegalArgumentException("File not found in workspace: $path")
        val stream = context.contentResolver.openInputStream(file.uri) ?: throw IllegalStateException("Cannot open file: $path")
        return stream.use { input ->
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            val result = StringBuilder()
            val buffer = CharArray(8192)
            while (result.length < maxChars) {
                val count = reader.read(buffer, 0, minOf(buffer.size, maxChars - result.length))
                if (count < 0) break
                result.append(buffer, 0, count)
            }
            result.toString()
        }
    }

    /**
     * Read a bounded line window without materializing the whole file. Returns "lastLine" so a
     * caller can page forward. Used by the Python workspace bridge for large files (e.g. GPX tracks)
     * where reading everything into the LLM context is wasteful.
     */
    fun readLines(path: String, startLine: Int, lineCount: Int, maxChars: Int = 200_000): LineWindow {
        val file = resolveFile(path) ?: throw IllegalArgumentException("File not found in workspace: $path")
        val stream = context.contentResolver.openInputStream(file.uri) ?: throw IllegalStateException("Cannot open file: $path")
        val start = startLine.coerceAtLeast(1)
        val count = lineCount.coerceIn(1, 2000)
        val limit = maxChars.coerceIn(1, 500_000)
        return stream.use { input ->
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            val picked = ArrayList<String>()
            val text = StringBuilder()
            var lineNo = 0
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                lineNo++
                if (lineNo < start) continue
                if (picked.size >= count || text.length >= limit) break
                val add = line.orEmpty()
                if (text.length + add.length + 1 > limit) break
                if (text.isNotEmpty()) text.append('\n')
                text.append(add)
                picked.add(add)
            }
            LineWindow(
                startLine = start,
                nextLine = if (picked.size >= count && lineNo >= start) lineNo + 1 else -1,
                lines = picked,
                text = text.toString(),
                truncated = text.length >= limit
            )
        }
    }

    data class LineWindow(
        val startLine: Int,
        val nextLine: Int,          // -1 when EOF reached
        val lines: List<String>,
        val text: String,
        val truncated: Boolean
    )

    fun writeText(path: String, content: String) = writeBytes(path, content.toByteArray(Charsets.UTF_8))

    /**
     * Write raw bytes (e.g. a rendered PNG/GIF) to a file in the SAF tree.
     * Serialised: parallel SAF createDirectory()/createFile() on the same parent produce
     * auto-renamed duplicates ("vec (1)" etc.) which silently split the tile cache.
     */
    fun writeBytes(path: String, bytes: ByteArray) {
        synchronized(WRITE_LOCK) {
            val segments = safeSegments(path) ?: throw IllegalArgumentException("Path must be relative to the workspace")
            require(segments.isNotEmpty()) { "A file name is required" }
            var current = root() ?: throw IllegalStateException("Select a workspace folder first")
            for (segment in segments.dropLast(1)) {
                current = current.findFile(segment) ?: current.createDirectory(segment)
                    ?: throw IllegalStateException("Cannot create directory: $segment")
                require(current.isDirectory) { "Path component is not a directory: $segment" }
            }
            val name = segments.last()
            val existing = current.findFile(name)
            require(existing == null || existing.isFile) { "Path is not a file: $path" }
            // application/octet-stream keeps the exact file name: text/plain makes DocumentsProvider
            // append ".txt" to files named *.md / *.gguf / *.png.
            val created = existing ?: current.createFile("application/octet-stream", name)
                ?: throw IllegalStateException("Cannot create file: $path")
            context.contentResolver.openOutputStream(created.uri, "wt")?.use { output ->
                output.write(bytes)
            } ?: throw IllegalStateException("Cannot write file: $path")
        }
    }

    fun files(path: String = ""): Sequence<Pair<String, DocumentFile>> {
        val prefix = path.replace('\\', '/').trim().removePrefix("./").trim('/')
        val start = if (path.isBlank() || path == ".") root() else resolveAny(path)
            ?: throw IllegalArgumentException("Path not found in workspace: $path")
        if (start == null) throw IllegalStateException("Select a workspace folder first")
        return sequence {
            val pending = ArrayDeque<Pair<String, DocumentFile>>()
            pending.add((if (prefix == ".") "" else prefix) to start)
            var visited = 0
            while (pending.isNotEmpty() && visited < 5000) {
                val (relative, current) = pending.removeFirst()
                if (current.isFile) {
                    yield(relative to current)
                    visited++
                    continue
                }
                if (current.isDirectory) {
                    for (child in current.listFiles()) {
                        if (child.name.orEmpty().startsWith('.')) continue
                        val childPath = if (relative.isBlank()) child.name.orEmpty() else "$relative/${child.name.orEmpty()}"
                        if (child.isDirectory) pending.add(childPath to child) else if (child.isFile) {
                            yield(childPath to child)
                            visited++
                            if (visited >= 5000) break
                        }
                    }
                }
            }
        }
    }

    /** Public directory lookup for batched tile reads (files() needs a directory root). */
    fun resolveDir(path: String): DocumentFile? = resolveAny(path)

    private fun resolveAny(path: String): DocumentFile? {
        val segments = safeSegments(path) ?: return null
        var current = root() ?: return null
        for (segment in segments) current = current.findFile(segment) ?: return null
        return current
    }

    private fun safeSegments(path: String): List<String>? {
        val clean = path.replace('\\', '/').trim().removePrefix("./")
        if (clean.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(clean) || clean.startsWith("content://")) return null
        val segments = clean.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." || it.indexOf('\u0000') >= 0 }) return null
        return segments
    }

    companion object {
        /** Shared across WorkspaceFiles instances: Python bridge and the tile server both write. */
        private val WRITE_LOCK = Any()
    }
}
