package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.chaquo.python.Python

internal class LocalTools(
    context: Context,
    private val preferences: SharedPreferences,
    private val skills: SkillStore = SkillStore(context.applicationContext),
    private val memory: MemoryStore = MemoryStore(context.applicationContext)
) {
    private val appContext = context.applicationContext
    private val workspace = WorkspaceFiles(appContext, preferences)
    private val rag = LocalRag(appContext, preferences)
    private val python by lazy { Python.getInstance() }
    private val pythonHome: String by lazy { appContext.filesDir.absolutePath }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun resolveWorkspaceFile(path: String): DocumentFile? = workspace.resolveFile(path)

    private fun memoryRelative(path: String): String? {
        val clean = path.replace('\\', '/').trim().removePrefix("./")
        return when {
            clean.equals("Memory", ignoreCase = true) -> null
            clean.startsWith("Memory/", ignoreCase = true) -> clean.substring(7)
            else -> null
        }
    }

    private fun readTextFile(path: String, maxChars: Int = 200_000): String {
        val relative = memoryRelative(path)
        return if (relative != null) memory.read(relative).take(maxChars) else workspace.openText(path, maxChars)
    }

    private fun writeTextFile(path: String, content: String): String {
        val relative = memoryRelative(path)
        return if (relative != null) {
            memory.write(relative, content)
        } else {
            workspace.writeText(path, content)
            "Wrote $path"
        }
    }

    fun searchCorpusJson(query: String, count: Int, book: String, corpus: String): String =
        rag.searchJson(query, count, book, corpus)

    fun execute(name: String, args: JSONObject): String = try {
        when (name.trim().lowercase(Locale.ROOT).replace(Regex("[\\s-]+"), "_")) {
            "read" -> {
                val path = args.optString("path")
                val content = readTextFile(path, 200_000)
                val offset = (args.optInt("offset", 1) - 1).coerceAtLeast(0)
                val limit = args.optInt("limit", 2000).coerceIn(1, 2000)
                val lines = content.lines()
                lines.drop(offset).take(limit).mapIndexed { i, line -> "${offset + i + 1}: $line" }.joinToString("\n")
            }
            "write" -> writeTextFile(args.optString("path"), args.optString("content"))
            "edit" -> editFile(args)
            "exec" -> {
                check(preferences.getBoolean("shell_enabled", false)) { "沙盒 Shell 工具默认关闭；请先在 Android 工具栏手动启用。" }
                executeShell(args)
            }
            "web_search", "websearch" -> webSearch(args.optString("query"), args.optInt("count", 5))
            "webfetch" -> webFetch(args.optString("url"), args.optInt("maxChars", 12_000))
            "glob" -> glob(args.optString("pattern"), args.optString("cwd", ""))
            "grep" -> grep(args)
            "get_current_time" -> SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date())
            "calculator" -> Expression(args.optString("expression")).evaluate()
            "history_search" -> rag.toolResult(args.optString("query"), args.optInt("k", 5), args.optString("book"), "history")
            "biography_search" -> rag.toolResult(args.optString("query"), args.optInt("k", 5), args.optString("book"), "biography")
            "create_skill" -> skills.create(
                name = args.optString("name"),
                description = args.optString("description"),
                body = args.optString("body"),
                tags = args.optString("tags"),
                match = args.optString("match"),
                overwrite = args.optBoolean("overwrite", false)
            )
            // OpenSSL/CryptoJS compatible AES(passphrase) via Android javax.crypto.
            // No pip dependency and no opt-in switch: uses only platform APIs.
            "crypto" -> when (args.optString("action").trim().lowercase(Locale.ROOT)) {
                "probe" -> CryptoBridge.probe()
                "python_probe" -> python.getModule("crypto_bridge").callAttr("probe").toString()
                "encrypt" -> {
                    val key = args.optString("key")
                    require(key.isNotEmpty()) { "key（共享密钥）不能为空" }
                    val text = args.optString("text")
                    require(text.isNotEmpty()) { "text 不能为空" }
                    CryptoBridge.encrypt(text, key)
                }
                "decrypt" -> {
                    val key = args.optString("key")
                    require(key.isNotEmpty()) { "key（共享密钥）不能为空" }
                    val cipher = args.optString("cipher")
                    require(cipher.isNotEmpty()) { "cipher 不能为空" }
                    CryptoBridge.decrypt(cipher, key)
                }
                else -> "[tool_error] crypto action must be probe / encrypt / decrypt / python_probe"
            }
            // python_probe is read-only environment diagnostics — safe without the opt-in switch.
            "python_probe" -> callPython("probe")
            "run_python" -> {
                check(preferences.getBoolean("python_enabled", false)) { "Python 执行工具默认关闭；请先在 Android 工具栏手动启用。" }
                val code = args.optString("code")
                require(code.isNotBlank()) { "code is required" }
                callPython("run_code", code, pythonHome)
            }
            "mail" -> {
                check(preferences.getBoolean("python_enabled", false)) { "邮件工具依赖 Python，默认关闭；请先在 Android 工具栏手动启用。" }
                val provider = args.optString("provider").trim().lowercase(Locale.ROOT)
                require(provider == "gmail" || provider == "163" || provider == "mail163") { "provider must be gmail or 163" }
                val argvArray = args.optJSONArray("argv")
                require(argvArray != null && argvArray.length() > 0) { "argv is required (CLI-style arguments)" }
                // Chaquopy converts a Kotlin Array<String> to a native Python list;
                // a Kotlin List becomes a non-iterable Java ArrayList proxy.
                val argv = (0 until argvArray.length()).map { argvArray.optString(it) }.toTypedArray()
                // Credentials: prefer explicit args, fall back to private conf written earlier.
                val email = args.optString("email", "")
                val secret = args.optString("password", args.optString("auth_code", ""))
                val timeout = args.optInt("timeout", 30).coerceIn(1, 60)
                val callArgs: Array<Any> = arrayOf(provider, argv, pythonHome, email, secret)
                runPythonWithTimeout(timeout, "mail_bridge", "run", *callArgs)
            }
            else -> "[tool_error] Unsupported Android tool: $name"
        }
    } catch (e: Exception) {
        "[tool_error] ${e.message ?: e.javaClass.simpleName}"
    }

    private fun editFile(args: JSONObject): String {
        val path = args.optString("path")
        var content = readTextFile(path)
        val edits = args.optJSONArray("edits") ?: throw IllegalArgumentException("edits array is required")
        for (i in 0 until edits.length()) {
            val edit = edits.optJSONObject(i) ?: continue
            val oldText = edit.optString("oldText")
            val newText = edit.optString("newText")
            require(oldText.isNotEmpty()) { "oldText must not be empty" }
            val first = content.indexOf(oldText)
            require(first >= 0) { "oldText not found in $path" }
            require(content.indexOf(oldText, first + oldText.length) < 0) { "oldText is not unique in $path" }
            content = content.replaceRange(first, first + oldText.length, newText)
        }
        writeTextFile(path, content)
        return "Edited $path (${edits.length()} replacement(s))"
    }

    private fun executeShell(args: JSONObject): String {
        val command = args.optString("command").trim()
        require(command.isNotEmpty()) { "command is required" }
        val timeoutSeconds = args.optInt("timeout", 15).let { if (it == 0) 30 else it.coerceIn(1, 30) }
        val process = ProcessBuilder("/system/bin/sh", "-c", command).directory(appContext.filesDir).start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val readers = Executors.newFixedThreadPool(2)
        val stdout = readers.submit { process.inputStream.use { it.copyTo(out) } }
        val stderr = readers.submit { process.errorStream.use { it.copyTo(err) } }
        try {
            if (!process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "[tool_error] Android sandbox command timed out after ${timeoutSeconds}s"
            }
            stdout.get(2, TimeUnit.SECONDS); stderr.get(2, TimeUnit.SECONDS)
            return buildString {
                append("exit=${process.exitValue()}\n")
                append(out.toString(Charsets.UTF_8.name()).take(20_000))
                val error = err.toString(Charsets.UTF_8.name())
                if (error.isNotBlank()) append("\nstderr:\n").append(error.take(8_000))
            }
        } finally {
            readers.shutdownNow()
            process.destroy()
        }
    }

    /** Call a mail_bridge function on the current thread. Used for quick probes. */
    private fun callPython(function: String, vararg arguments: Any): String =
        python.getModule("mail_bridge").callAttr(function, *arguments).toString()

    /**
     * Run a mail_bridge function on a background thread with a hard timeout.
     * Chaquopy calls hold the GIL, so Future.cancel cannot interrupt Python code;
     * on timeout we return an error and discard this executor (a fresh one is created
     * next call) to avoid reusing a potentially stuck thread.
     */
    private fun runPythonWithTimeout(timeoutSeconds: Int, module: String, function: String, vararg arguments: Any): String {
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit(Callable { python.getModule(module).callAttr(function, *arguments).toString() })
        return try {
            val result = future.get(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            result
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            "[tool_error] Python call timed out after ${timeoutSeconds}s (mail server may be unreachable)"
        } catch (e: Exception) {
            "[tool_error] Python call failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            executor.shutdownNow()
        }
    }

    private fun glob(pattern: String, cwd: String): String {
        require(pattern.isNotBlank()) { "pattern is required" }
        val regex = globRegex(pattern.replace('\\', '/'))
        val matches = workspace.files(cwd).filter { (_, file) -> !file.isDirectory }
            .map { it.first }
            .filter { regex.matcher(it).matches() }
            .take(200).toList()
        return if (matches.isEmpty()) "No workspace files matched: $pattern" else matches.joinToString("\n")
    }

    private fun grep(args: JSONObject): String {
        val source = args.optString("pattern")
        require(source.isNotBlank()) { "pattern is required" }
        val options = if (args.optBoolean("ignoreCase", false)) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        val pattern = Pattern.compile(source, options)
        val include = args.optString("include", "*").ifBlank { "*" }
        val glob = globRegex(include.replace('\\', '/'))
        val root = args.optString("path", "")
        val context = args.optInt("contextLines", 0).coerceIn(0, 3)
        val results = ArrayList<String>()
        for ((relative, file) in workspace.files(root)) {
            if (file.isDirectory || !glob.matcher(relative.substringAfterLast('/')).matches()) continue
            if (file.length() > 2_000_000L) continue
            val lines = try { workspace.openText(relative, 2_000_000).lines() } catch (_: Exception) { continue }
            for (i in lines.indices) {
                if (!pattern.matcher(lines[i]).find()) continue
                val first = (i - context).coerceAtLeast(0)
                val last = (i + context).coerceAtMost(lines.lastIndex)
                for (lineIndex in first..last) {
                    results.add("$relative:${lineIndex + 1}${if (lineIndex == i) ":" else "-"} ${lines[lineIndex]}")
                }
                if (results.size >= 200) return results.joinToString("\n")
            }
        }
        return if (results.isEmpty()) "No matches" else results.joinToString("\n")
    }

    private fun webSearch(query: String, requestedCount: Int): String {
        require(query.isNotBlank()) { "query is required" }
        val engines = listOf<Callable<List<SearchHit>>>(
            Callable { searchBing(query) },
            Callable { searchDuckDuckGo(query) },
            Callable { searchBaidu(query) }
        )
        val pool = Executors.newFixedThreadPool(3)
        try {
            val failures = mutableListOf<String>()
            val results = pool.invokeAll(engines, 15, TimeUnit.SECONDS)
                .flatMap { future ->
                    try { future.get() } catch (e: Exception) {
                        failures += (e.cause?.message ?: e.message ?: e.javaClass.simpleName)
                        emptyList()
                    }
                }
            val distinct = linkedMapOf<String, SearchHit>()
            results.forEach { hit ->
                val key = canonical(hit.url)
                if (key.isNotBlank()) {
                    val existing = distinct[key]
                    if (existing == null) distinct[key] = hit else {
                        existing.score += hit.score
                        if (existing.snippet.length < hit.snippet.length) existing.snippet = hit.snippet
                    }
                }
            }
            val top = distinct.values.sortedByDescending { it.score }.take(requestedCount.coerceIn(1, 10))
            if (top.isEmpty()) {
                val detail = failures.distinct().take(3).joinToString("; ").take(400)
                return "Android web_search 工具已启用，但搜索引擎没有返回结果；请检查手机网络或搜索引擎连通性。" +
                    if (detail.isBlank()) "" else " 诊断：$detail"
            }
            return top.mapIndexed { i, hit -> "${i + 1}. ${hit.title}\n   ${hit.url}\n   ${hit.snippet}" }.joinToString("\n\n")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun searchBing(query: String): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = fetchDocument("https://www.bing.com/search?q=$encoded", 800_000)
        return document.select("li.b_algo").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst("h2 a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href")
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.selectFirst(".b_caption p")?.text().orEmpty(), 1.0 / (i + 1))
        }
    }

    private fun searchDuckDuckGo(query: String): List<SearchHit> {
        val body = "q=" + URLEncoder.encode(query, "UTF-8")
        val document = Jsoup.parse(requestText("https://html.duckduckgo.com/html/", "POST", body, 800_000))
        return document.select(".result").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst(".result__a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.selectFirst(".result__snippet")?.text().orEmpty(), 0.85 / (i + 1))
        }
    }

    private fun searchBaidu(query: String): List<SearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = fetchDocument("https://www.baidu.com/s?wd=$encoded", 800_000)
        return document.select(".result").take(10).mapIndexedNotNull { i, item ->
            val anchor = item.selectFirst("h3 a") ?: return@mapIndexedNotNull null
            val url = anchor.absUrl("href")
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchHit(anchor.text(), url, item.select(".c-abstract, .content-right_8Zs40").text(), 0.75 / (i + 1))
        }
    }

    private fun webFetch(address: String, maxChars: Int): String {
        val uri = Uri.parse(address)
        require(uri.scheme == "http" || uri.scheme == "https") { "Only http/https URLs are supported" }
        val document = fetchDocument(address, 2_000_000)
        val title = document.title().trim()
        val text = document.body().text().take(maxChars.coerceIn(1_000, 40_000))
        return buildString {
            if (title.isNotBlank()) append("# ").append(title).append("\n")
            append("URL: ").append(address).append("\n\n").append(text)
        }
    }

    private data class SearchHit(val title: String, val url: String, var snippet: String, var score: Double)

    private fun canonical(address: String): String = try {
        Uri.parse(address).buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
    } catch (_: Exception) { "" }

    private fun fetchDocument(address: String, maxBytes: Int): org.jsoup.nodes.Document =
        Jsoup.parse(requestText(address, "GET", null, maxBytes), address)

    private fun requestText(address: String, method: String, body: String?, maxBytes: Int): String {
        var current = URL(address)
        var currentMethod = method
        var currentBody = body
        repeat(4) { redirectCount ->
            val approvedAddresses = resolvePublicHost(current)
            val pinnedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname.equals(current.host, ignoreCase = true)) { "Cross-host DNS lookup blocked" }
                    return approvedAddresses
                }
            }
            val pinnedClient = httpClient.newBuilder().dns(pinnedDns).build()
            val requestBody = currentBody?.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())
            val request = Request.Builder().url(current)
                .header("User-Agent", "Mozilla/5.0 (Android) LocalLLMTest/1.0")
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                .apply {
                    when (currentMethod.uppercase(Locale.ROOT)) {
                        "POST" -> post(requestBody ?: ByteArray(0).toRequestBody())
                        "GET" -> get()
                        else -> throw IllegalArgumentException("Unsupported HTTP method")
                    }
                }.build()
            pinnedClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code in 300..399) {
                    val location = response.header("Location") ?: throw IllegalStateException("Redirect without Location")
                    if (redirectCount == 3) throw IllegalStateException("Too many redirects")
                    current = URL(current, location)
                    if (code == 303 || ((code == 301 || code == 302) && currentMethod.equals("POST", true))) {
                        currentMethod = "GET"; currentBody = null
                    }
                    return@repeat
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code from ${current.host}")
                val bytes = (response.body?.byteStream() ?: throw IllegalStateException("Empty response body")).use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0 || total >= maxBytes) break
                        val write = minOf(read, maxBytes - total)
                        output.write(buffer, 0, write); total += write
                    }
                    output.toByteArray()
                }
                return bytes.toString(Charsets.UTF_8)
            }
        }
        throw IllegalStateException("Could not fetch URL")
    }

    private fun resolvePublicHost(url: URL): List<InetAddress> {
        require(url.protocol == "http" || url.protocol == "https") { "Only http/https URLs are supported" }
        require(url.port == -1 || url.port == if (url.protocol == "https") 443 else 80) { "Only standard HTTP/HTTPS ports are allowed" }
        require(url.userInfo.isNullOrBlank()) { "URL user information is not allowed" }
        val host = url.host.lowercase(Locale.ROOT)
        require(host != "localhost" && !host.endsWith(".localhost") && !host.endsWith(".local")) { "Local network addresses are blocked for web tools" }
        val addresses = InetAddress.getAllByName(host).toList()
        require(addresses.isNotEmpty() && addresses.all(::isPublicAddress)) {
            "Private, local, or reserved network addresses are blocked for web tools"
        }
        return addresses
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        if (address is Inet4Address) {
            val b = address.address.map { it.toInt() and 0xff }
            val a = b[0]; val second = b[1]
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false
            if (a == 100 && second in 64..127) return false // shared address space
            if (a == 169 && second == 254) return false
            if (a == 172 && second in 16..31) return false
            if (a == 192 && (second == 168 || (second == 0 && b[2] == 0) || (second == 0 && b[2] == 2))) return false
            if (a == 198 && (second == 18 || second == 19 || (second == 51 && b[2] == 100))) return false
            if (a == 203 && second == 0 && b[2] == 113) return false
            if (a == 255) return false
        } else {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            if (first == 0xfc || first == 0xfd || (first == 0xfe && (bytes[1].toInt() and 0xc0) == 0x80)) return false
        }
        return true
    }

    private fun globRegex(glob: String): Pattern {
        val out = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (glob[i]) {
                '*' -> if (i + 1 < glob.length && glob[i + 1] == '*') {
                    out.append(".*"); i++
                } else out.append("[^/]*")
                '?' -> out.append("[^/]")
                else -> {
                    val c = glob[i]
                    if (c in ".\\+(){}[]^$|") out.append('\\')
                    out.append(c)
                }
            }
            i++
        }
        out.append('$')
        return Pattern.compile(out.toString())
    }

    private class Expression(source: String) {
        private val input = source
        private var pos = 0

        fun evaluate(): String {
            require(input.isNotBlank()) { "expression is required" }
            val value = parseExpression()
            skipSpaces()
            require(pos == input.length) { "Unexpected character at position $pos" }
            require(value.isFinite()) { "Result is not finite" }
            return if (value % 1.0 == 0.0 && kotlin.math.abs(value) < Long.MAX_VALUE.toDouble()) value.toLong().toString() else value.toString()
        }

        private fun parseExpression(): Double {
            var value = parseTerm()
            while (true) {
                skipSpaces()
                value = when (peek()) {
                    '+' -> { pos++; value + parseTerm() }
                    '-' -> { pos++; value - parseTerm() }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double {
            var value = parseFactor()
            while (true) {
                skipSpaces()
                value = when (peek()) {
                    '*' -> { pos++; value * parseFactor() }
                    '/' -> { pos++; val divisor = parseFactor(); require(divisor != 0.0) { "Division by zero" }; value / divisor }
                    '%' -> { pos++; val divisor = parseFactor(); require(divisor != 0.0) { "Division by zero" }; value % divisor }
                    else -> return value
                }
            }
        }

        private fun parseFactor(): Double {
            skipSpaces()
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '-') { pos++; return -parseFactor() }
            if (peek() == '(') {
                pos++
                val value = parseExpression()
                skipSpaces()
                require(peek() == ')') { "Missing closing parenthesis" }
                pos++
                return value
            }
            val start = pos
            while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
            require(pos > start) { "Expected a number at position $pos" }
            return input.substring(start, pos).toDoubleOrNull() ?: throw IllegalArgumentException("Invalid number")
        }

        private fun skipSpaces() { while (peek()?.isWhitespace() == true) pos++ }
        private fun peek(): Char? = input.getOrNull(pos)
    }
}
