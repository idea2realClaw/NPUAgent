package com.qualcomm.localllmtest

import android.content.Context
import android.content.Intent
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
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
    private val enginePort: Int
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
            killEngine()
            startEngine()
            runLoad(args, onProgress)
            lastLoad = args
            loaded = true
            if (!isAlive) start(SOCKET_READ_TIMEOUT, false)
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

    private fun killEngine() {
        if (engineAlive()) {
            runCatching { engineCall("POST", "/internal/exit", "{}") }
            val deadline = System.currentTimeMillis() + 8000
            while (engineAlive() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        }
        context.stopService(Intent(context, InferenceService::class.java))
        Thread.sleep(300)
    }

    private fun startEngine() {
        context.startService(
            Intent(context, InferenceService::class.java)
                .putExtra(InferenceService.EXTRA_TOKEN, token)
                .putExtra(InferenceService.EXTRA_PORT, enginePort)
        )
        val deadline = System.currentTimeMillis() + 20000
        while (!engineAlive()) {
            check(System.currentTimeMillis() < deadline) { "推理进程启动超时" }
            Thread.sleep(150)
        }
    }

    private fun runLoad(args: LoadArgs, onProgress: (Int, String) -> Unit) {
        val body = JSONObject().put("modelPath", args.modelPath).put("mmprojPath", args.mmprojPath)
            .put("contextSize", args.contextSize).put("modelId", args.modelId).toString()
        val started = engineCall("POST", "/internal/load", body)
        check(started.first == 200) { "推理进程拒绝加载：${started.second}" }
        while (true) {
            Thread.sleep(300)
            val status = JSONObject(engineCall("GET", "/internal/status").second)
            onProgress(status.optInt("pct"), status.optString("stage"))
            when (status.optString("state")) {
                "ready" -> return
                "error" -> error(status.optString("error", "加载失败"))
            }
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
    }
}
