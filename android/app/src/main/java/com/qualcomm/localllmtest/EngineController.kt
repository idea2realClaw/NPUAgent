package com.qualcomm.localllmtest

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.UUID

/**
 * Main-process facade on the public loopback port. The GenieX engine lives in the ":llm" process; this class
 * starts/kills it, loads models into it and proxies the OpenAI-compatible API. When the engine reports that a
 * request needs a clean context (HTTP 409) or the engine process died, the engine is restarted, the last model is
 * reloaded and the request is replayed transparently.
 */
internal class EngineController(
    private val context: Context,
    publicPort: Int,
    private val enginePort: Int,
    private val controlToken: String
) : NanoHTTPD("127.0.0.1", publicPort), AutoCloseable {
    private data class LoadArgs(val modelPath: String, val mmprojPath: String, val contextSize: Int, val modelId: String)

    private val token = UUID.randomUUID().toString()
    private val lifecycle = Any()
    @Volatile private var lastLoad: LoadArgs? = null
    @Volatile private var loaded = false
    @Volatile var progressListener: ((Int, String) -> Unit)? = null

    fun isModelLoaded(): Boolean = loaded

    fun loadModel(modelPath: String, mmprojPath: String, contextSize: Int, modelId: String, onProgress: (Int, String) -> Unit) {
        synchronized(lifecycle) {
            val args = LoadArgs(modelPath, mmprojPath, contextSize, modelId)
            loaded = false
            lastLoad = null
            killEngine()
            try {
                startEngine()
                runLoad(args, onProgress)
                lastLoad = args
                loaded = true
                if (!isAlive) start(SOCKET_READ_TIMEOUT, false)
            } catch (e: Exception) {
                loaded = false
                lastLoad = null
                runCatching { killEngine() }
                    .onFailure { Log.w(TAG, "Failed to clean up after model-load failure", it) }
                throw e
            }
        }
    }

    fun stopModel() {
        synchronized(lifecycle) {
            loaded = false
            lastLoad = null
            killEngine()
        }
    }

    override fun close() = stopModel()

    // --- engine process management -------------------------------------------------------------------------------

    private fun engineCall(method: String, path: String, body: String? = null, timeoutMs: Int = 5000): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$enginePort$path").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 1500
            c.readTimeout = timeoutMs
            c.requestMethod = method
            c.setRequestProperty("X-Engine-Token", token)
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to text
        } finally {
            c.disconnect()
        }
    }

    private fun engineAlive(): Boolean = try { engineCall("GET", "/health", timeoutMs = 800).first == 200 } catch (_: Exception) { false }

    /** Health alone can belong to a stale listener; the private endpoint also verifies this process token. */
    private fun engineReady(): Boolean = try {
        engineCall("GET", "/internal/status", timeoutMs = 800).first == 200
    } catch (_: Exception) { false }

    private fun killEngine() {
        if (engineAlive()) {
            runCatching { engineCall("POST", "/internal/exit", "{}") }
            val gracefulDeadline = System.currentTimeMillis() + 2000
            while (!enginePortAvailable() && System.currentTimeMillis() < gracefulDeadline) Thread.sleep(100)
        }
        // Also discard a service process whose HTTP listener already failed to bind; otherwise
        // startService may reuse its stale in-memory engine instance on the next load.
        forceStopEngineProcess()
        context.stopService(Intent(context, InferenceService::class.java))
        val releaseDeadline = System.currentTimeMillis() + 8000
        while (!enginePortAvailable() && System.currentTimeMillis() < releaseDeadline) Thread.sleep(100)
        check(enginePortAvailable()) {
            "推理端口 $enginePort 仍被占用；旧推理进程已停止请求，请关闭占用端口的进程后重试。"
        }
    }

    /** Attempts a real loopback bind; GET /health is insufficient when an old process owns the port. */
    private fun enginePortAvailable(): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", enginePort))
        }
        true
    } catch (_: Exception) { false }

    /** The HTTP listener may itself be wedged inside native initialization; stop its isolated process as fallback. */
    private fun forceStopEngineProcess() {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val expectedName = "${context.packageName}:llm"
        val pid = activityManager.runningAppProcesses
            ?.firstOrNull { it.processName == expectedName }
            ?.pid ?: return
        Log.i(TAG, "Stopping isolated inference process pid=$pid before model load")
        android.os.Process.killProcess(pid)
    }

    private fun startEngine() {
        context.startService(
            Intent(context, InferenceService::class.java)
                .putExtra(InferenceService.EXTRA_TOKEN, token)
                .putExtra(InferenceService.EXTRA_PORT, enginePort)
        )
        val deadline = System.currentTimeMillis() + 20000
        while (!engineReady()) {
            check(System.currentTimeMillis() < deadline) { "推理进程启动超时" }
            Thread.sleep(150)
        }
    }

    private fun runLoad(args: LoadArgs, onProgress: (Int, String) -> Unit) {
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + MODEL_LOAD_TIMEOUT_MS
        var lastStatus: JSONObject? = null
        try {
            val body = JSONObject().put("modelPath", args.modelPath).put("mmprojPath", args.mmprojPath)
                .put("contextSize", args.contextSize).put("modelId", args.modelId).toString()
            val started = engineCall("POST", "/internal/load", body)
            check(started.first == 200) { "推理进程拒绝加载：${started.second}" }
            var lastStage = ""
            var lastReportedSecond = -1L
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) {
                    val stage = lastStatus?.optString("stage")?.takeIf { it.isNotBlank() } ?: "等待 GenieX 初始化"
                    error("模型加载超过 15 分钟；最后阶段：$stage。已停止无响应的推理进程，请检查内存余量及 GGUF/mmproj 配对后重试。")
                }
                Thread.sleep(minOf(300L, remaining))
                val status = JSONObject(engineCall("GET", "/internal/status").second)
                lastStatus = status
                val stage = status.optString("stage").ifBlank { "加载模型" }
                val elapsedSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1000L
                if (stage != lastStage || elapsedSeconds != lastReportedSecond) {
                    onProgress(status.optInt("pct"), "$stage · 已用 ${elapsedSeconds / 60}分${elapsedSeconds % 60}秒")
                    lastStage = stage
                    lastReportedSecond = elapsedSeconds
                }
                when (status.optString("state")) {
                    "ready" -> return
                    "error" -> error(status.optString("error", "加载失败"))
                }
            }
        } catch (e: Exception) {
            runCatching { killEngine() }
                .onFailure { Log.w(TAG, "Failed to stop inference process after model-load failure", it) }
            throw e
        }
    }

    /** Fresh engine process + same model; used when a request needs a clean context or the engine died. */
    private fun recoverEngine() {
        synchronized(lifecycle) {
            val args = lastLoad ?: error("No model loaded")
            Log.i(TAG, "[RESET] restarting engine process and reloading the model")
            loaded = false
            killEngine()
            startEngine()
            runLoad(args) { pct, stage -> progressListener?.invoke(minOf(pct, 99), stage) }
            loaded = true
            progressListener?.invoke(100, "")
        }
    }

    // --- proxy ---------------------------------------------------------------------------------------------------

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        if (session.method == Method.OPTIONS) {
            return newFixedLengthResponse(Response.Status.OK, "text/plain", "").apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Local-LLM-Token")
                addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
            }
        }
        if (uri == "/recover") {
            if (session.method != Method.POST) return plain(Response.Status.BAD_REQUEST, "POST required")
            if (session.headers["x-local-llm-token"] != controlToken) {
                return plain(Response.Status.FORBIDDEN, "forbidden")
            }
            runCatching { readUtf8Body(session) }.getOrElse {
                return plain(Response.Status.BAD_REQUEST, "读取恢复请求失败：${it.message}")
            }
            return try {
                recoverEngine()
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", "{\"ok\":true}").apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Automatic inference-process recovery failed", e)
                plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程自动重启失败：${e.message}")
            }
        }
        if (uri.startsWith("/internal/")) return plain(Response.Status.NOT_FOUND, "Not found")
        val body = if (session.method == Method.POST || session.method == Method.PUT) {
            readUtf8Body(session)
        } else null
        val query = session.queryParameterString?.let { "?$it" } ?: ""
        var attempt = 0
        while (true) {
            val connection = URL("http://127.0.0.1:$enginePort$uri$query").openConnection() as HttpURLConnection
            connection.connectTimeout = 2000
            connection.readTimeout = 0
            connection.requestMethod = session.method.name
            // NanoHTTPD gzips text/* when the client accepts it, which buffers the whole SSE stream.
            connection.setRequestProperty("Accept-Encoding", "identity")
            val contentType = session.headers["content-type"]
            if (body != null) connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            else if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
            val status: Int
            try {
                if (body != null) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                status = connection.responseCode
            } catch (e: IOException) {
                connection.disconnect()
                if (attempt++ == 0 && lastLoad != null && uri.startsWith("/v1/chat")) {
                    runCatching { recoverEngine() }.onFailure { return plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程重启失败：${it.message}") }
                    continue
                }
                return plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程不可用：${e.message}")
            }
            if (status == 409 && attempt++ == 0 && lastLoad != null) {
                val text = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                connection.disconnect()
                if (text.contains("context_reset_required")) {
                    runCatching { recoverEngine() }.onFailure { return plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程重启失败：${it.message}") }
                    continue
                }
                return plain(Response.Status.CONFLICT, text)
            }
            val stream: InputStream = (if (status >= 400) connection.errorStream else connection.inputStream) ?: "".byteInputStream()
            val mime = connection.contentType ?: "application/json; charset=utf-8"
            val response = FlushingResponse(Response.Status.lookup(status) ?: Response.Status.INTERNAL_ERROR, mime, stream)
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            response.addHeader("Cache-Control", "no-cache, no-transform")
            response.addHeader("X-Accel-Buffering", "no")
            return response
        }
    }

    private fun plain(status: Response.Status, message: String): Response {
        val json = JSONObject().put("error", JSONObject().put("message", message).put("type", "server_error")).toString()
        return newFixedLengthResponse(status, "application/json; charset=utf-8", json).apply {
            addHeader("Access-Control-Allow-Origin", "*")
        }
    }

    private class FlushingResponse(status: Status, mime: String, data: InputStream) : Response(status, mime, data, -1L) {
        override fun send(outputStream: OutputStream) {
            val target = outputStream
            super.send(object : FilterOutputStream(target) {
                override fun write(value: Int) { target.write(value); target.flush() }
                override fun write(buffer: ByteArray, offset: Int, length: Int) { target.write(buffer, offset, length); target.flush() }
            })
        }
    }

    private companion object {
        const val TAG = "EngineController"
        const val MODEL_LOAD_TIMEOUT_MS = 15 * 60 * 1000L
    }
}
