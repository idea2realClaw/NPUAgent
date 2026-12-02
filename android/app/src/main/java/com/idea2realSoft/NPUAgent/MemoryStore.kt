package com.idea2realSoft.NPUAgent

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android-side long-term memory.
 *
 * Physical location: app-private files/Memory/
 *   Soul.md                 stable identity / rules
 *   memory.md               cross-session task context
 *   worklog/YYYY-MM-DD.md   automatic user/assistant work log
 *
 * The read/write/edit tools expose these as Memory/... relative paths, so the model does not need
 * to know the sandbox absolute path.
 */
internal class MemoryStore(private val appContext: Context) {
    private val base = File(appContext.filesDir, "Memory").apply { mkdirs() }
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    init { seed() }

    fun soul(): String = textOrEmpty("Soul.md")

    fun memory(): String = textOrEmpty("memory.md")

    fun read(relative: String): String {
        val file = resolve(relative, createDirs = false)
        require(file.isFile) { "Memory file not found: Memory/$relative" }
        return file.readText(Charsets.UTF_8)
    }

    fun write(relative: String, content: String): String {
        val file = resolve(relative, createDirs = true)
        require(!file.isDirectory) { "Memory path is a directory: Memory/$relative" }
        file.writeText(content, Charsets.UTF_8)
        return "Wrote Memory/$relative (${content.length} chars)"
    }

    fun appendWorklog(role: String, content: String) {
        val now = Date()
        val file = File(base, "worklog/${dateFormat.format(now)}.md")
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText("# 工作日志 ${dateFormat.format(now)}\n\n", Charsets.UTF_8)
        }
        val cleanRole = role.trim().ifBlank { "记录" }.replace('\r', ' ').replace('\n', ' ').take(20)
        val cleanContent = content.replace('\r', ' ').replace('\n', ' ').trim().take(4000)
        if (cleanContent.isEmpty()) return
        file.appendText("- [${timeFormat.format(now)}] $cleanRole: $cleanContent\n\n", Charsets.UTF_8)
    }

    private fun textOrEmpty(relative: String): String = try {
        read(relative)
    } catch (_: Exception) {
        ""
    }

    private fun seed() {
        val soul = File(base, "Soul.md")
        if (!soul.exists()) soul.writeText(assetText("memory/Soul.md") ?: DEFAULT_SOUL, Charsets.UTF_8)
        val memory = File(base, "memory.md")
        if (!memory.exists()) memory.writeText(assetText("memory/memory.md") ?: DEFAULT_MEMORY, Charsets.UTF_8)
    }

    private fun assetText(path: String): String? = try {
        appContext.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }

    private fun resolve(relative: String, createDirs: Boolean): File {
        val clean = relative.replace('\\', '/').trim().removePrefix("./").trim('/')
        require(clean.isNotBlank()) { "A memory file name is required" }
        val parts = clean.split('/').filter { it.isNotEmpty() }
        require(parts.none { it == ".." || it.indexOf('\u0000') >= 0 || it.contains(':') }) {
            "Invalid memory path: $relative"
        }
        var current = base
        for (part in parts.dropLast(1)) {
            current = File(current, part)
            if (createDirs) {
                current.mkdirs()
            } else {
                require(current.isDirectory) { "Memory directory not found: $part" }
            }
        }
        return File(current, parts.last())
    }

    private companion object {
        const val DEFAULT_SOUL = "# 长期记忆 (Memory\\Soul.md)\n\n- 输出尽量简短。\n"
        const val DEFAULT_MEMORY = "# 工作记忆 (Memory\\memory.md)\n\n- 记录跨会话的任务上下文与已确认决策。\n"
    }
}
