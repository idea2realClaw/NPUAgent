package com.idea2realSoft.NPUAgent

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android-side long-term memory.
 *
 * Physical location: /sdcard/NPUAgent/Memory/ via a single SAF tree grant.
 *   Soul.md                 stable identity / rules
 *   memory.md               cross-session task context
 *   worklog/YYYY-MM-DD.md   automatic user/assistant work log
 * App-private files/Memory/ is used only until the SAF grant exists; its content is migrated
 * into the new root on first launch after the grant.
 *
 * The read/write/edit tools expose these as Memory/... relative paths.
 */
internal class MemoryStore(private val appContext: Context) {
    private val legacyBase = File(appContext.filesDir, "Memory").apply { mkdirs() }
    private val resolver = appContext.contentResolver
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    init {
        migrateLegacy()
        seed()
    }

    fun soul(): String = textOrEmpty("Soul.md")

    fun memory(): String = textOrEmpty("memory.md")

    fun read(relative: String): String {
        val parts = safeParts(relative)
        val doc = resolveDoc(parts, create = false)
        val text = if (doc != null) {
            resolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } else {
            val file = File(legacyBase, parts.joinToString(File.separator))
            if (file.isFile) file.readText(Charsets.UTF_8) else null
        }
        require(text != null) { "Memory file not found: Memory/$relative" }
        return text
    }

    fun write(relative: String, content: String): String {
        val parts = safeParts(relative)
        val doc = resolveDoc(parts, create = true)
        if (doc != null) {
            resolver.openOutputStream(doc.uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("Cannot write Memory/$relative")
        } else {
            val file = File(legacyBase, parts.joinToString(File.separator))
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
        }
        return "Wrote Memory/$relative (${content.length} chars)"
    }

    fun appendWorklog(role: String, content: String) {
        val now = Date()
        val relative = "worklog/${dateFormat.format(now)}.md"
        val cleanRole = role.trim().ifBlank { "记录" }.replace('\r', ' ').replace('\n', ' ').take(20)
        val cleanContent = content.replace('\r', ' ').replace('\n', ' ').trim().take(4000)
        if (cleanContent.isEmpty()) return
        val line = "- [${timeFormat.format(now)}] $cleanRole: $cleanContent\n\n"

        val doc = resolveDoc(safeParts(relative), create = true)
        if (doc != null) {
            val append = doc.length() > 0
            resolver.openOutputStream(doc.uri, if (append) "wa" else "wt")?.use { out ->
                if (!append) out.write("# 工作日志 ${dateFormat.format(now)}\n\n".toByteArray(Charsets.UTF_8))
                out.write(line.toByteArray(Charsets.UTF_8))
            }
            return
        }
        val file = File(legacyBase, relative)
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText("# 工作日志 ${dateFormat.format(now)}\n\n", Charsets.UTF_8)
        }
        file.appendText(line, Charsets.UTF_8)
    }

    private fun textOrEmpty(relative: String): String = try {
        read(relative)
    } catch (_: Exception) {
        ""
    }

    private fun seed() {
        if (textOrEmpty("Soul.md").isEmpty()) write("Soul.md", assetText("memory/Soul.md") ?: DEFAULT_SOUL)
        if (textOrEmpty("memory.md").isEmpty()) write("memory.md", assetText("memory/memory.md") ?: DEFAULT_MEMORY)
    }

    private fun assetText(path: String): String? = try {
        appContext.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }

    /** Copies pre-existing app-private Memory files into the SAF tree exactly once. */
    private fun migrateLegacy() {
        val target = ExternalStorage.memoryDir(appContext) ?: return
        if (target.findFile(".migrated_from_app_private") != null) return
        if (!legacyBase.isDirectory) return
        var copied = 0
        try {
            for (file in legacyBase.walkTopDown().filter { it.isFile }) {
                val parts = file.relativeTo(legacyBase).path.replace('\\', '/')
                    .split('/').filter { it.isNotEmpty() }
                val doc = resolveDoc(parts, create = true) ?: continue
                if (doc.length() > 0) continue
                resolver.openOutputStream(doc.uri, "wt")?.use { it.write(file.readBytes()) }
                copied++
            }
            write(".migrated_from_app_private", "migrated\n")
            Log.i("MemoryStore", "migrated $copied Memory files to /sdcard/NPUAgent/Memory")
        } catch (e: Exception) {
            Log.w("MemoryStore", "legacy Memory migration incomplete: ${e.message}")
        }
    }

    private fun resolveDoc(parts: List<String>, create: Boolean): DocumentFile? {
        val memory = ExternalStorage.memoryDir(appContext) ?: return null
        var current: DocumentFile = memory
        for (part in parts.dropLast(1)) {
            val found = current.findFile(part)
            current = when {
                found != null -> found
                create -> current.createDirectory(part) ?: return null
                else -> return null
            }
            if (!current.isDirectory) return null
        }
        val name = parts.last()
        val existing = current.findFile(name)
        if (existing != null) return existing.takeIf { it.isFile }
        if (!create) return null
        // octet-stream preserves the exact name (text/plain would append .txt to *.md).
        return current.createFile("application/octet-stream", name)
    }

    private fun safeParts(relative: String): List<String> {
        val clean = relative.replace('\\', '/').trim().removePrefix("./").trim('/')
        require(clean.isNotBlank()) { "A memory file name is required" }
        val parts = clean.split('/').filter { it.isNotEmpty() }
        require(parts.none { it == ".." || it.indexOf('\u0000') >= 0 || it.contains(':') }) {
            "Invalid memory path: $relative"
        }
        return parts
    }

    private companion object {
        const val DEFAULT_SOUL = "# 长期记忆 (Memory\\Soul.md)\n\n- 输出尽量简短。\n"
        const val DEFAULT_MEMORY = "# 工作记忆 (Memory\\memory.md)\n\n- 记录跨会话的任务上下文与已确认决策。\n"
    }
}
