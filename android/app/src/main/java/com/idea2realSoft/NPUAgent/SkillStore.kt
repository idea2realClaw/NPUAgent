package com.idea2realSoft.NPUAgent

import android.content.Context
import java.io.File

/**
 * On-device user skills.
 *
 * Built-in skills live in assets/skills and are compiled into the APK. Skills created at runtime
 * are stored in the app-private files/skills directory so they survive restarts and are appended
 * to /skills without touching the workspace (SAF) folder.
 */
internal class SkillStore(private val appContext: Context) {
    private val directory = File(appContext.filesDir, "skills").apply { mkdirs() }
    private val validName = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

    fun create(
        name: String,
        description: String,
        body: String,
        tags: String = "",
        match: String = "",
        overwrite: Boolean = false
    ): String {
        val cleanName = name.trim().lowercase()
        require(validName.matches(cleanName)) {
            "Skill name must be 1-64 lowercase letters, digits, '-' or '_' and start with a letter/digit"
        }
        val cleanDescription = oneLine(description, 300)
        require(cleanDescription.isNotEmpty()) { "description is required" }
        require(body.isNotBlank()) { "body is required" }
        require(body.length <= 20_000) { "Skill body is too long (max 20000 chars)" }

        require(cleanName !in builtinNames()) {
            "Skill name '$cleanName' is reserved by a built-in skill. Choose another name."
        }
        val file = File(directory, "$cleanName.md")
        require(overwrite || !file.exists()) {
            "Skill '$cleanName' already exists. Set overwrite:true to replace it."
        }

        val frontmatter = buildString {
            append("---\n")
            append("name: ").append(cleanName).append('\n')
            append("description: ").append(cleanDescription).append('\n')
            append("mode: both\n")
            if (tags.isNotBlank()) append("tags: ").append(oneLine(tags, 300)).append('\n')
            if (match.isNotBlank()) append("match: ").append(oneLine(match, 300)).append('\n')
            append("---\n")
        }
        val content = frontmatter + "\n" + body.trim() + "\n"
        file.writeText(content, Charsets.UTF_8)
        return "Created user skill '$cleanName' in files/skills/$cleanName.md (${content.length} chars). " +
            "It will be injected into future prompts when its match terms apply."
    }

    fun allText(): String {
        val builtins = (appContext.assets.list("skills").orEmpty())
            .filter { it.endsWith(".md", ignoreCase = true) }
            .sorted()
            .mapNotNull { name ->
                try {
                    appContext.assets.open("skills/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Exception) {
                    null
                }
            }
        val users = directory.listFiles { file -> file.isFile && file.name.endsWith(".md", ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.name }
            .mapNotNull { file ->
                val raw = try { file.readText(Charsets.UTF_8) } catch (_: Exception) { null } ?: return@mapNotNull null
                if (raw.trimStart().startsWith("---")) parse(raw, file.name.removeSuffix(".md"))?.raw ?: raw else null
            }
        return (builtins + users).joinToString("\n\n")
    }

    private fun builtinNames(): Set<String> =
        (appContext.assets.list("skills").orEmpty())
            .filter { it.endsWith(".md", ignoreCase = true) }
            .mapNotNull { asset ->
                val raw = try {
                    appContext.assets.open("skills/$asset").bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Exception) { null } ?: return@mapNotNull null
                parse(raw, asset.removeSuffix(".md"))?.name
            }
            .map { it.lowercase() }
            .toSet()

    private fun parse(raw: String, fallbackName: String): ParsedSkill? {
        val lines = raw.lines()
        if (lines.firstOrNull()?.trim() != "---") return null
        var end = -1
        for (index in 1 until lines.size) {
            if (lines[index].trim() == "---") { end = index; break }
        }
        if (end < 0) return null
        val fields = HashMap<String, String>()
        for (index in 1 until end) {
            val line = lines[index]
            val separator = line.indexOf(':')
            if (separator > 0) {
                fields[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
            }
        }
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: fallbackName
        return ParsedSkill(name, fields["match"].orEmpty(), raw)
    }

    private fun oneLine(value: String, max: Int): String =
        value.replace('\r', ' ').replace('\n', ' ').trim().take(max)

    private data class ParsedSkill(val name: String, val match: String, val raw: String)
}
