package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedReader
import java.io.InputStreamReader

internal class WorkspaceFiles(private val context: Context, private val preferences: SharedPreferences) {
    fun root(): DocumentFile? {
        val uri = preferences.getString("workspace_uri", null)?.let(Uri::parse) ?: return null
        return DocumentFile.fromTreeUri(context, uri)
    }

    fun resolveFile(path: String): DocumentFile? {
        val segments = safeSegments(path) ?: return null
        var current = root() ?: return null
        for (segment in segments) current = current.findFile(segment) ?: return null
        return current.takeIf { it.isFile }
    }

    fun openText(path: String, maxChars: Int = 200_000): String {
        val file = resolveFile(path) ?: throw IllegalArgumentException("File not found in selected workspace: $path")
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

    fun writeText(path: String, content: String) {
        val segments = safeSegments(path) ?: throw IllegalArgumentException("Path must be relative to the selected workspace")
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
        val created = existing ?: current.createFile("text/plain", name)
            ?: throw IllegalStateException("Cannot create file: $path")
        context.contentResolver.openOutputStream(created.uri, "wt")?.use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("Cannot write file: $path")
    }

    fun files(path: String = ""): Sequence<Pair<String, DocumentFile>> = sequence {
        val prefix = path.replace('\\', '/').trim().removePrefix("./").trim('/')
        val start = if (path.isBlank() || path == ".") root() else resolveAny(path)
            ?: throw IllegalArgumentException("Path not found in selected workspace: $path")
        if (start == null) throw IllegalStateException("Select a workspace folder first")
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
}
