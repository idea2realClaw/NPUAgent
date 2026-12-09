package com.idea2realSoft.NPUAgent

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File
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
 * Main-process facade on the public loopback port. llama.cpp's llama-server lives in the ":llm" process
 * ([InferenceService]); this class starts/kills it, waits for /health and proxies the OpenAI-compatible API.
 * The model is loaded only on the Hexagon NPU (HTP0); failures are reported without a CPU fallback.
 * When the engine process died the engine is restarted, the last model is reloaded and the request is replayed.
 */
internal class EngineController(
    private val context: Context,
    publicPort: Int,
    private val enginePort: Int,
    private val controlToken: String
) : NanoHTTPD("127.0.0.1", publicPort), AutoCloseable {
    private data class LoadArgs(val modelPath: String, val mmprojPath: String, val contextSize: Int, val modelId: String, val powerMode: String = "burst")

    // Shared with MainActivity (and readable by the :llm process, same package). Persisting the loaded
    // state lets a recreated main process reattach to a still-running engine instead of reloading the model.
    private val prefs = context.getSharedPreferences("local_llm", Context.MODE_PRIVATE)

    private val lifecycle = Any()
    @Volatile private var lastLoad: LoadArgs? = null
    @Volatile private var loaded = false
    @Volatile var progressListener: ((Int, String) -> Unit)? = null

    // Held only while a POST inference request is in flight, so the CPU does not sleep mid-generation but the
    // phone can still doze between requests. Health/model polls are deliberately lock-free. The timeout is a
    // safety net in case a response stream is never consumed.
    private val wakeLock: PowerManager.WakeLock? = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG::inference")
        ?.apply { setReferenceCounted(false) }
    private fun acquireWakeLock() {
        runCatching { wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS) }
    }
    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
    }

    /** Reports the selected backend after a successful load; empty otherwise. */
    @Volatile var backendLabel: String = ""
        private set

    fun isModelLoaded(): Boolean = loaded

    /**
     * Never gzip responses. NanoHTTPD's default enables gzip for text/* and */json when the browser
     * sends "Accept-Encoding: gzip"; GZIPOutputStream buffers the entire body before flushing, which
     * turns the SSE chat stream into a single all-at-once blob. Every response here is streamed, so
     * gzip must be off regardless of what the client asks for.
     */
    override fun useGzipWhenAccepted(response: Response?): Boolean = false

    fun loadModel(modelPath: String, mmprojPath: String, contextSize: Int, modelId: String, onProgress: (Int, String) -> Unit) {
        synchronized(lifecycle) {
            // Python/email tools enabled -> use the cooler HTP corner; otherwise keep full burst.
            val powerMode = if (prefs.getBoolean(PREF_PYTHON_ENABLED, false)) "balanced" else "burst"
            val args = LoadArgs(modelPath, mmprojPath, contextSize, modelId, powerMode)
            loaded = false
            lastLoad = null
            backendLabel = ""
            killEngine()
            try {
                startAndWait(args, onProgress)
                backendLabel = "NPU (HTP0)"
                lastLoad = args
                loaded = true
                persistLoaded(args)
                if (!isAlive) start(SOCKET_READ_TIMEOUT, false)
            } catch (e: Exception) {
                // Full rollback on every failure path: in-memory state, persisted "loaded" flag and process.
                // A stale engine_loaded=true with a dead/no-listen process made later loads reattach to
                // nothing and is one of the causes of intermittent bind errors.
                loaded = false
                lastLoad = null
                backendLabel = ""
                clearPersisted()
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
            backendLabel = ""
            clearPersisted()
            killEngine()
        }
    }

    /**
     * Reattach this (possibly freshly created) proxy to an engine process that is STILL running.
     * Used when Android reclaimed the main process while the :llm foreground service kept the model
     * resident: the proxy port dies with the main process, but llama-server and the HTP session live on.
     * Returns true only if /health answers and we adopted it — crucially WITHOUT killing/reloading the model.
     */
    fun reattachToRunningEngine(): Boolean {
        if (healthCode() != 200) return false
        val stored = readPersisted() ?: return false
        synchronized(lifecycle) {
            lastLoad = stored
            loaded = true
            backendLabel = "NPU (HTP0)"
            if (!isAlive) start(SOCKET_READ_TIMEOUT, false)
        }
        return true
    }

    private fun persistLoaded(args: LoadArgs) {
        prefs.edit()
            .putBoolean(PREF_ENGINE_LOADED, true)
            .putString(PREF_ENGINE_MODEL, args.modelPath)
            .putString(PREF_ENGINE_MMPROJ, args.mmprojPath)
            .putInt(PREF_ENGINE_CONTEXT, args.contextSize)
            .putString(PREF_ENGINE_MODEL_ID, args.modelId)
            .putString(PREF_ENGINE_POWER_MODE, args.powerMode)
            .apply()
    }

    private fun readPersisted(): LoadArgs? {
        if (!prefs.getBoolean(PREF_ENGINE_LOADED, false)) return null
        val model = prefs.getString(PREF_ENGINE_MODEL, null) ?: return null
        if (model.isEmpty()) return null
        return LoadArgs(
            model,
            prefs.getString(PREF_ENGINE_MMPROJ, "").orEmpty(),
            prefs.getInt(PREF_ENGINE_CONTEXT, 16_384),
            prefs.getString(PREF_ENGINE_MODEL_ID, "local/qwen3.5-4b").orEmpty(),
            prefs.getString(PREF_ENGINE_POWER_MODE, "burst").orEmpty().ifEmpty { "burst" }
        )
    }

    private fun clearPersisted() {
        prefs.edit().putBoolean(PREF_ENGINE_LOADED, false).apply()
    }

    override fun close() = stopModel()

    // --- engine process management -------------------------------------------------------------------------------

    private fun healthCode(timeoutMs: Int = 800): Int {
        val c = URL("http://127.0.0.1:$enginePort/health").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 800
            c.readTimeout = timeoutMs
            c.requestMethod = "GET"
            c.responseCode
        } catch (_: Exception) {
            -1
        } finally {
            c.disconnect()
        }
    }

    /**
     * Stops the engine and guarantees the inference port is free before returning.
     *
     * Order matters: ask the service to shut down first (its onDestroy runs NativeBridge.stopServer and
     * the in-process llama-server thread), THEN kill the isolated process as a backstop, THEN wait for the
     * process to actually disappear and only after that probe the port. killProcess/stopService are async;
     * probing in between used to report "available" while the old llama-server still held the port, which
     * made the next start fail with "couldn't bind HTTP server socket" (bind error).
     */
    private fun killEngine() {
        // 0. Mark this as an intentional teardown so the no-extras START_STICKY restart (Android
        //    resurrecting a force-killed foreground service) calls stopSelf()+START_NOT_STICKY instead
        //    of spawning an empty :llm stub that re-claims the inference port. v0.1.21 added the READ
        //    side in InferenceService but omitted this WRITE side, so the flag was never set and the
        //    stub kept coming back -> "Bind failed, address already in use" on reload.
        // commit() (not apply()): the service lives in :llm and restarts in a different process
        // moments after killProcess — an async apply() may not have hit disk yet, so the resurrected
        // process would read the stale flag and re-claim the port.
        prefs.edit().putBoolean(InferenceService.PREF_INTENTIONAL_STOP, true).commit()
        // 1. Graceful shutdown so native resources (HTP session, listen socket) are released in-process.
        runCatching { context.stopService(Intent(context, InferenceService::class.java)) }
            .onFailure { Log.w(TAG, "stopService failed", it) }
        // 2. Force-stop every :llm process (there may be a wedged one and a restarting stub).
        forceStopEngineProcess()
        // 3. Wait until no :llm process is alive — a bind probe before this point gives false positives.
        val deadline = System.currentTimeMillis() + ENGINE_EXIT_TIMEOUT_MS
        while (engineProcessAlive() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        if (engineProcessAlive()) {
            Log.w(TAG, ":llm process still alive after ${ENGINE_EXIT_TIMEOUT_MS}ms; sending SIGKILL again")
            forceStopEngineProcess()
            val secondDeadline = System.currentTimeMillis() + ENGINE_EXIT_TIMEOUT_MS
            while (engineProcessAlive() && System.currentTimeMillis() < secondDeadline) Thread.sleep(100)
        }
        // 4. Now probe the port with a STRICT bind (no SO_REUSEADDR): TIME_WAIT / a lingering socket
        //    must count as occupied, otherwise llama-server's own bind will fail moments later.
        val releaseDeadline = System.currentTimeMillis() + ENGINE_PORT_TIMEOUT_MS
        while (!enginePortAvailable() && System.currentTimeMillis() < releaseDeadline) Thread.sleep(100)
        check(enginePortAvailable()) {
            "推理端口 $enginePort 仍被占用（旧进程未释放）；请在设置里停止模型后重试，必要时重启应用"
        }
    }

    /**
     * Loopback bind probe with SO_REUSEADDR, matching what llama-server itself uses.
     *
     * A strict (no-reuse) bind reports the port as busy while dozens of TIME_WAIT sockets from the
     * WebView's health polling are winding down; those take ~60s to expire and make stop/reload fail
     * with a bogus "端口仍被占用" for minutes. SO_REUSEADDR ignores TIME_WAIT but still FAILS while a
     * real listener holds the port (two sockets cannot both LISTEN the same addr even with reuse),
     * so a stale engine is still detected. The definitive "old engine is gone" check is the process
     * wait in killEngine(), not the socket state.
     */
    private fun enginePortAvailable(): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", enginePort))
        }
        true
    } catch (_: Exception) { false }

    /**
     * PIDs of the isolated inference process. runningAppProcesses is unreliable on modern Android
     * (often omits other processes of the same app), so use getRunningServices(): InferenceService is a
     * foreground service and is always listed with its owning pid. Fall back to /proc scanning.
     */
    private fun engineProcessPids(): List<Int> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
        val expected = "${context.packageName}:llm"
        val fromServices = runCatching {
            am.getRunningServices(Int.MAX_VALUE)
                // Do NOT filter on process: on some OEM builds RunningServiceInfo.process reports the
                // package's main process even though the service lives in :llm. The pid is authoritative.
                .filter { it.service.className == InferenceService::class.java.name }
                .map { it.pid }
                .filter { it > 0 }
                .distinct()
        }.getOrDefault(emptyList())
        // /proc scan is the authoritative source: cmdline of the :llm process equals the full
        // process name. Never kill a pid reported by services without verifying it is really :llm —
        // some OEM builds report the main-process pid there, which would kill our own proxy.
        val fromProc = runCatching {
            File("/proc").listFiles()
                ?.filter { it.name.all(Char::isDigit) }
                ?.mapNotNull { dir ->
                    val cmd = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
                    val text = String(cmd, Charsets.UTF_8).trim('\u0000').trim()
                    if (text == expected) dir.name.toIntOrNull() else null
                }
                .orEmpty()
        }.getOrDefault(emptyList())
        // Merge both sources but keep only verified :llm pids (fromProc plus any service pid whose
        // /proc cmdline also matches). The union handles races where one source is momentarily stale.
        val verified = fromServices.filter { pid -> isEngineProcess(pid, expected) } + fromProc
        return verified.distinct()
    }

    /** Verifies a pid really belongs to <package>:llm before we ever call killProcess on it. */
    private fun isEngineProcess(pid: Int, expected: String): Boolean {
        if (pid <= 0 || pid == android.os.Process.myPid()) return false
        return runCatching {
            String(File("/proc/$pid/cmdline").readBytes(), Charsets.UTF_8).trim('\u0000').trim() == expected
        }.getOrDefault(false)
    }

    /** True while any :llm process is still running. */
    private fun engineProcessAlive(): Boolean = engineProcessPids().isNotEmpty()

    /**
     * Kill every isolated inference process. Do not rely on runningAppProcesses alone — it can be null
     * or omit the :llm process, which used to leave a stale listener holding the port (bind error).
     */
    private fun forceStopEngineProcess() {
        engineProcessPids().forEach { pid ->
            Log.i(TAG, "Stopping isolated inference process pid=$pid")
            runCatching { android.os.Process.killProcess(pid) }
                .onFailure { Log.w(TAG, "killProcess($pid) failed", it) }
        }
    }

    private fun statusFile() = File(context.filesDir, InferenceService.STATUS_FILE)

    private fun readExitedStatus(generation: String): JSONObject? = try {
        JSONObject(statusFile().readText()).takeIf {
            it.optString("token") == generation && it.optString("state") == "exited"
        }
    } catch (_: Exception) { null }

    private fun startAndWait(args: LoadArgs, onProgress: (Int, String) -> Unit) {
        // Last line of defence: refuse to hand a port to llama-server that is not strictly free.
        // Without this, a stale listener slipping past killEngine() becomes a native bind error.
        if (!enginePortAvailable()) {
            val deadline = System.currentTimeMillis() + ENGINE_PORT_TIMEOUT_MS
            while (!enginePortAvailable() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        }
        check(enginePortAvailable()) {
            "推理端口 $enginePort 被占用，无法启动 llama-server（bind error）"
        }

        val generation = UUID.randomUUID().toString()
        runCatching { statusFile().delete() }
        val serviceIntent = Intent(context, InferenceService::class.java)
            .putExtra(InferenceService.EXTRA_TOKEN, generation)
            .putExtra(InferenceService.EXTRA_PORT, enginePort)
            .putExtra(InferenceService.EXTRA_MODEL, args.modelPath)
            .putExtra(InferenceService.EXTRA_MMPROJ, args.mmprojPath)
            .putExtra(InferenceService.EXTRA_MODEL_ID, args.modelId)
            .putExtra(InferenceService.EXTRA_CONTEXT, args.contextSize)
            .putExtra(InferenceService.EXTRA_POWER_MODE, args.powerMode)
        // O+ requires startForegroundService() for a foreground service; the service calls
        // startForeground() in onCreate() so the 5-second window is met synchronously.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
        val target = "NPU (HTP0)"
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + MODEL_LOAD_TIMEOUT_MS
        var lastReportedSecond = -1L
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) error("模型加载超过 15 分钟（$target），已放弃；请检查 GGUF/mmproj 文件是否完整")
            Thread.sleep(minOf(300L, remaining))
            if (healthCode() == 200) return
            readExitedStatus(generation)?.let { exited ->
                val detail = exited.optString("error").ifBlank { "退出码 ${exited.optInt("code")}" }
                error("llama-server 在 $target 上启动失败：$detail")
            }
            val elapsedSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1000L
            if (elapsedSeconds != lastReportedSecond) {
                lastReportedSecond = elapsedSeconds
                onProgress(minOf(95, (elapsedSeconds * 2).toInt()), "加载模型到 $target · 已用 ${elapsedSeconds / 60}分${elapsedSeconds % 60}秒")
            }
        }
    }

    /** Fresh engine process + same model; used when the engine died. */
    private fun recoverEngine() {
        synchronized(lifecycle) {
            val args = lastLoad ?: error("No model loaded")
            Log.i(TAG, "[RESET] restarting engine process and reloading the model")
            loaded = false
            try {
                killEngine()
                startAndWait(args) { pct, stage -> progressListener?.invoke(minOf(pct, 99), stage) }
                loaded = true
                progressListener?.invoke(100, "")
            } catch (e: Exception) {
                // Keep state consistent: a failed recovery must not leave "loaded" pointing at a dead engine.
                loaded = false
                lastLoad = null
                backendLabel = ""
                clearPersisted()
                runCatching { killEngine() }
                    .onFailure { Log.w(TAG, "cleanup after failed recovery failed", it) }
                throw e
            }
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
                plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程恢复失败：${e.message}")
            }
        }
        if (uri.startsWith("/internal/")) return plain(Response.Status.NOT_FOUND, "Not found")
        val body = if (session.method == Method.POST || session.method == Method.PUT) {
            readUtf8Body(session)
        } else null
        val query = session.queryParameterString?.let { "?$it" } ?: ""
        // Only a real generation request justifies a CPU wake lock. The WebView polls
        // /health and /v1/models every few seconds; grabbing a 15-minute PARTIAL_WAKE_LOCK
        // for each of those probes kept the CPU awake after screen-off. Fast GETs have no
        // reason to block deep sleep, so leave them lock-free.
        val holdWakeLock = session.method == Method.POST && uri.startsWith("/v1/")
        if (holdWakeLock) acquireWakeLock()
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
                    runCatching { recoverEngine() }.onFailure {
                        if (holdWakeLock) releaseWakeLock()
                        return plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程恢复失败：${it.message}")
                    }
                    continue
                }
                if (holdWakeLock) releaseWakeLock()
                return plain(Response.Status.SERVICE_UNAVAILABLE, "推理进程不可用：${e.message}")
            }
            val stream: InputStream = (if (status >= 400) connection.errorStream else connection.inputStream) ?: "".byteInputStream()
            val mime = connection.contentType ?: "application/json; charset=utf-8"
            val onSent: () -> Unit = { if (holdWakeLock) releaseWakeLock() }
            val response = FlushingResponse(
                Response.Status.lookup(status) ?: Response.Status.INTERNAL_ERROR,
                mime, stream, onSent
            )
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

    private class FlushingResponse(
        status: Status, mime: String, data: InputStream, private val onSent: () -> Unit
    ) : Response(status, mime, data, -1L) {
        override fun send(outputStream: OutputStream) {
            val target = outputStream
            try {
                super.send(object : FilterOutputStream(target) {
                    override fun write(value: Int) { target.write(value); target.flush() }
                    override fun write(buffer: ByteArray, offset: Int, length: Int) { target.write(buffer, offset, length); target.flush() }
                })
            } finally {
                // Release the CPU wake lock only after the whole streamed body has been written to the socket.
                onSent()
            }
        }
    }

    private companion object {
        const val TAG = "EngineController"
        const val MODEL_LOAD_TIMEOUT_MS = 15 * 60 * 1000L
        const val WAKE_LOCK_TIMEOUT_MS = 5 * 60 * 1000L
        const val ENGINE_EXIT_TIMEOUT_MS = 6_000L
        const val ENGINE_PORT_TIMEOUT_MS = 8_000L
        const val PREF_ENGINE_LOADED = "engine_loaded"
        const val PREF_ENGINE_MODEL = "engine_model_path"
        const val PREF_ENGINE_MMPROJ = "engine_mmproj_path"
        const val PREF_ENGINE_CONTEXT = "engine_context"
        const val PREF_ENGINE_MODEL_ID = "engine_model_id"
        const val PREF_ENGINE_POWER_MODE = "engine_power_mode"
        const val PREF_PYTHON_ENABLED = "python_enabled"
    }
}
