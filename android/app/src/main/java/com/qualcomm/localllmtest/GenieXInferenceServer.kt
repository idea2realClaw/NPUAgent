package com.qualcomm.localllmtest

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.ModelManagerWrapper.PullEvent
import com.geniex.sdk.bean.ModelPullInput
import com.geniex.sdk.bean.ModelType
import com.geniex.sdk.bean.SamplerConfig
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import com.geniex.sdk.bean.VlmCreateInput
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GenieX-backed local inference runtime with the OpenAI-compatible loopback
 * surface expected by the existing WebView. No llama.cpp libraries are built
 * by this app; the native runtime comes from the GenieX Android AAR.
 */
internal class GenieXInferenceServer(
    private val context: Context,
    private val port: Int
) : NanoHTTPD("127.0.0.1", port), AutoCloseable {
    private val generationMutex = Mutex()
    private val serverStarted = AtomicBoolean(false)
    @Volatile private var wrapper: VlmWrapper? = null
    private var vlmCreateInput: VlmCreateInput? = null
    private var activeComputeUnit = "npu"
    private var contextHasRun = false
    private var previousMessageCount = 0
    private var lastAssistantText: String? = null
    private var lastPrompt: String? = null
    private var previousImageCount = 0
    @Volatile private var modelId = "local/model"
    @Volatile var engineToken: String = ""
    @Volatile private var loadState = "idle"
    @Volatile private var loadPct = 0
    @Volatile private var loadStage = ""
    @Volatile private var loadError: String? = null

    fun loadModel(
        modelPath: String,
        mmprojPath: String?,
        contextSize: Int,
        requestedModelId: String,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ) {
        val modelFile = File(modelPath).canonicalFile
        require(modelFile.isFile) { "GGUF 模型文件不存在" }
        val mmprojFile = mmprojPath?.takeIf { it.isNotBlank() }?.let(::File)?.canonicalFile
        require(mmprojFile == null || mmprojFile.isFile) { "mmproj 文件不存在" }

        onProgress(0, "准备加载")
        runBlocking(Dispatchers.IO) {
            initializeSdk()
            onProgress(5, "初始化 GenieX SDK")
            val safeModelId = requestedModelId.ifBlank { "local/${modelFile.nameWithoutExtension}" }
            val cacheModelName = "$safeModelId-${contentFingerprint(modelFile, mmprojFile)}"
            onProgress(10, "校验模型文件")
            val localSource = prepareLocalSource(modelFile, mmprojFile)
            val managerDir = File(context.filesDir, "geniex")
            ModelManagerWrapper.init(managerDir.absolutePath).getOrThrow()

            val cached = ModelManagerWrapper.getPaths(cacheModelName)
            val cacheMatches = cached?.let { paths ->
                File(paths.model_path).isFile && File(paths.model_path).length() == modelFile.length() &&
                    (mmprojFile == null || paths.mmproj_path?.let(::File)?.let { it.isFile && it.length() == mmprojFile.length() } == true)
            } == true
            val paths = if (cacheMatches) {
                cached
            } else {
                if (cached != null) ModelManagerWrapper.remove(cacheModelName)
                var completed = false
                ModelManagerWrapper.pullFlow(
                    ModelPullInput(
                        model_name = cacheModelName,
                        hub = HubSource.LOCALFS,
                        local_path = localSource.absolutePath,
                        model_type = ModelType.VLM
                    )
                ).collect { event ->
                    when (event) {
                        is PullEvent.Progress -> onProgress(10, "正在导入 GGUF 与 mmproj 到 GenieX 缓存")
                        PullEvent.Completed -> completed = true
                        is PullEvent.Error -> error("GenieX LOCALFS 导入失败 (${event.code}): ${event.message}")
                    }
                }
                check(completed) { "GenieX LOCALFS 导入未完成" }
                ModelManagerWrapper.getPaths(cacheModelName)
                    ?: error("GenieX 已导入模型，但未能解析模型路径")
            }

            require(File(paths.model_path).isFile) { "GenieX 返回的模型路径无效" }
            val resolvedMmproj = paths.mmproj_path?.takeIf { it.isNotBlank() }
            if (mmprojFile != null) require(resolvedMmproj?.let(::File)?.isFile == true) {
                "GenieX LOCALFS 未解析到 mmproj 文件"
            }

            val createInput = VlmCreateInput(
                model_path = paths.model_path,
                mmproj_path = resolvedMmproj,
                config = ModelConfig(nCtx = contextSize),
                runtime_id = "llama_cpp",
                compute_unit = "npu"
            )
            onProgress(15, "初始化 VLM NPU 运行时（GGUF + mmproj）")
            val expectedBytes = (File(paths.model_path).length() + (resolvedMmproj?.let { File(it).length() } ?: 0L)).coerceAtLeast(1L)
            val startRss = residentBytes()
            val monitor = Thread {
                try {
                    var shown = 15
                    while (!Thread.currentThread().isInterrupted) {
                        val loaded = (residentBytes() - startRss).coerceAtLeast(0L)
                        shown = maxOf(shown, (15 + loaded * 84 / expectedBytes).toInt().coerceIn(15, 99))
                        onProgress(shown, "加载模型到 NPU 运行时")
                        Thread.sleep(250)
                    }
                } catch (_: InterruptedException) { }
            }.apply { isDaemon = true; start() }
            val newWrapper = try {
                VlmWrapper.builder()
                    .vlmCreateInput(createInput)
                    .dispatcher(Dispatchers.IO)
                    .build()
                    .getOrThrow()
            } finally {
                monitor.interrupt()
            }
            onProgress(100, "模型加载完成")
            generationMutex.withLock {
                wrapper?.close()
                wrapper = newWrapper
                vlmCreateInput = createInput
                activeComputeUnit = createInput.compute_unit ?: "npu"
                contextHasRun = false
                previousMessageCount = 0
                lastAssistantText = null
                lastPrompt = null
                previousImageCount = 0
                modelId = safeModelId
            }
        }
    }

    /** Starts the loopback HTTP listener of this engine process (the model is loaded separately). */
    fun startHttp() {
        if (serverStarted.compareAndSet(false, true)) {
            try {
                start(SOCKET_READ_TIMEOUT, false)
            } catch (e: IOException) {
                serverStarted.set(false)
                throw e
            }
        }
    }

    private fun residentBytes(): Long = runCatching {
        File("/proc/self/statm").readText().trim().split(Regex("\\s+"))[1].toLong() * 4096L
    }.getOrDefault(0L)

    fun isModelLoaded(): Boolean = wrapper != null

    fun stopModel() {
        runBlocking(Dispatchers.IO) {
            generationMutex.withLock {
                wrapper?.close()
                wrapper = null
                vlmCreateInput = null
                activeComputeUnit = "npu"
                contextHasRun = false
                previousMessageCount = 0
                lastAssistantText = null
                lastPrompt = null
                previousImageCount = 0
            }
        }
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
        return try {
            when {
                session.uri.startsWith("/internal/") -> internalApi(session)
                session.uri == "/health" && session.method == Method.GET -> json(Response.Status.OK, JSONObject().put("status", "ok"))
                session.uri == "/v1/models" && session.method == Method.GET -> modelsResponse()
                session.uri == "/v1/chat/completions" && session.method == Method.POST -> chatCompletion(session)
                else -> json(Response.Status.NOT_FOUND, errorBody("Not found"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Inference request failed", e)
            json(Response.Status.INTERNAL_ERROR, errorBody(e.message ?: "Inference request failed"))
        }
    }

    private fun internalApi(session: IHTTPSession): Response {
        if (engineToken.isEmpty() || session.headers["x-engine-token"] != engineToken) {
            return json(Response.Status.FORBIDDEN, errorBody("forbidden"))
        }
        return when (session.uri) {
            "/internal/status" -> json(
                Response.Status.OK,
                JSONObject().put("state", loadState).put("pct", loadPct).put("stage", loadStage)
                    .put("error", loadError ?: JSONObject.NULL)
            )
            "/internal/load" -> {
                if (loadState == "loading") return json(Response.Status.CONFLICT, errorBody("already loading"))
                val args = JSONObject(readUtf8Body(session).ifEmpty { error("Missing body") })
                loadState = "loading"; loadPct = 0; loadStage = "准备加载"; loadError = null
                Thread({
                    try {
                        loadModel(
                            args.getString("modelPath"), args.optString("mmprojPath", ""),
                            args.getInt("contextSize"), args.optString("modelId", "")
                        ) { pct, stage -> loadPct = pct; loadStage = stage }
                        loadState = "ready"
                    } catch (e: Throwable) {
                        Log.e(TAG, "Model load failed", e)
                        loadError = e.message ?: e.javaClass.simpleName
                        loadState = "error"
                    }
                }, "geniex-model-load").start()
                json(Response.Status.OK, JSONObject().put("state", "loading"))
            }
            "/internal/exit" -> {
                // A fresh process is the only reliable way to get a clean Hexagon session + KV cache.
                Thread({ Thread.sleep(150); android.os.Process.killProcess(android.os.Process.myPid()) }, "geniex-exit").start()
                json(Response.Status.OK, JSONObject().put("state", "exiting"))
            }
            else -> json(Response.Status.NOT_FOUND, errorBody("Not found"))
        }
    }

    private fun modelsResponse(): Response {
        if (wrapper == null) return json(Response.Status.SERVICE_UNAVAILABLE, errorBody("No model loaded"))
        val data = JSONArray().put(
            JSONObject()
                .put("id", modelId)
                .put("object", "model")
                .put("owned_by", "local")
        )
        return json(Response.Status.OK, JSONObject().put("object", "list").put("data", data))
    }

    private fun chatCompletion(session: IHTTPSession): Response {
        val loaded = wrapper ?: return json(Response.Status.SERVICE_UNAVAILABLE, errorBody("No model loaded"))
        val rawBody = readUtf8Body(session).ifEmpty { error("Missing JSON request body") }
        val body = JSONObject(rawBody)
        val request = prepareRequest(body)
        val stream = body.optBoolean("stream", false)
        return if (stream) streamCompletion(loaded, request) else complete(loaded, request)
    }

    private fun complete(loaded: VlmWrapper, request: PreparedRequest): Response {
        try {
            val text = StringBuilder()
            val profile = runBlocking(Dispatchers.IO) {
                generate(loaded, request) { token -> text.append(token) }
            }
            val usage = usage(profile)
            val choice = JSONObject()
                .put("index", 0)
                .put("message", JSONObject().put("role", "assistant").put("content", text.toString()))
                .put("finish_reason", "stop")
            val response = JSONObject()
                .put("id", request.requestId)
                .put("object", "chat.completion")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", modelId)
                .put("choices", JSONArray().put(choice))
            if (usage != null) response.put("usage", usage)
            return json(Response.Status.OK, response)
        } finally {
            request.imageFiles.forEach { it.delete() }
        }
    }

    private fun streamCompletion(loaded: VlmWrapper, request: PreparedRequest): Response {
        val input = PipedInputStream(8 * 1024)
        val output = PipedOutputStream(input)
        val response = FlushingChunkedResponse(input)
        withCors(response)
        response.addHeader("Cache-Control", "no-cache, no-transform")
        response.addHeader("X-Accel-Buffering", "no")

        Thread({
            OutputStreamWriter(output, Charsets.UTF_8).use { writer ->
                fun emit(value: JSONObject) {
                    writer.write("data: ${value}\n\n")
                    writer.flush()
                }
                try {
                    emit(streamChunk(request.requestId, JSONObject().put("role", "assistant"), null))
                    val profile = runBlocking(Dispatchers.IO) {
                        generate(loaded, request) { token ->
                            emit(streamChunk(request.requestId, JSONObject().put("content", token), null))
                        }
                    }
                    emit(streamChunk(request.requestId, JSONObject(), "stop"))
                    usage(profile)?.let { usage ->
                        emit(
                            JSONObject()
                                .put("id", request.requestId)
                                .put("object", "chat.completion.chunk")
                                .put("created", System.currentTimeMillis() / 1000)
                                .put("model", modelId)
                                .put("choices", JSONArray())
                                .put("usage", usage)
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Streaming inference failed", e)
                    runCatching {
                        emit(
                            JSONObject().put(
                                "error",
                                JSONObject()
                                    .put("message", e.message ?: "Inference request failed")
                                    .put("type", "server_error")
                            )
                        )
                    }
                } finally {
                    request.imageFiles.forEach { it.delete() }
                    runCatching { writer.write("data: [DONE]\n\n"); writer.flush() }
                }
            }
        }, "geniex-openai-stream").apply { isDaemon = true }.start()
        return response
    }

    private class Plan(
        val inferenceMessages: Array<VlmChatMessage>,
        val imageCount: Int,
        val promptText: String,
        val continues: Boolean
    )

    /** Builds the prompt for [request]. Caller must hold [generationMutex]. */
    private suspend fun plan(active: VlmWrapper, request: PreparedRequest): Plan {
        val latestUserIndex = request.messages.indexOfLast { it.role == "user" }
        val hasImageInLatestUser = latestUserIndex >= 0 &&
            request.messages[latestUserIndex].contents.any { it.type == "image" }
        val inferenceMessages = request.messages.mapIndexed { index, message ->
            val hadImage = message.contents.any { it.type == "image" }
            val keepCurrentImage = hasImageInLatestUser && index == latestUserIndex
            val contents = if (keepCurrentImage) message.contents
                else message.contents.filterNot { it.type == "image" }
            when {
                keepCurrentImage && contents.none { it.type == "text" && !it.text.isNullOrBlank() } ->
                    message.copy(contents = contents + VlmContent("text", "请简要描述这张图片。"))
                hadImage && contents.isEmpty() -> message.copy(
                    contents = listOf(VlmContent("text", "[Earlier image omitted; use the assistant's previous description.]"))
                )
                contents.size == message.contents.size -> message
                else -> message.copy(contents = contents)
            }
        }.toTypedArray()
        val imageCount = inferenceMessages.sumOf { message -> message.contents.count { it.type == "image" } }
        val formatted = active.applyChatTemplate(inferenceMessages, null, request.enableThinking)
            .getOrElse { throw it }
        require(imageCount == 0 || vlmCreateInput?.mmproj_path?.isNotBlank() == true) {
            "Image input requires an imported mmproj file; import the matching mmproj and reload the model."
        }
        // GenieX tracks the processed prompt by character offset (prompt + generated text). Qwen's template drops the
        // <think> block from earlier assistant turns, so the re-templated history never matches that text. Build the
        // continuation ourselves: processed prompt + generated text + <|im_end|> + the new user turn only.
        val previousPrompt = lastPrompt
        val previousGenerated = lastAssistantText
        val newUserStart = formatted.formattedText.lastIndexOf("<|im_start|>user")
        val appendsOneTurn = previousPrompt != null && previousGenerated != null &&
            request.messages.size == previousMessageCount + 2 &&
            request.messages[previousMessageCount].role == "assistant" &&
            request.messages.last().role == "user" && newUserStart >= 0
        // Vision embeddings are not represented by the reconstructed text prefix. Start a fresh context
        // for image turns and the immediately following turn instead of reusing a potentially stale VLM cache.
        val continues = contextHasRun && appendsOneTurn && imageCount == 0 && previousImageCount == 0
        val promptText = if (continues) {
            previousPrompt + previousGenerated + "<|im_end|>\n" + formatted.formattedText.substring(newUserStart)
        } else formatted.formattedText
        return Plan(inferenceMessages, imageCount, promptText, continues)
    }

    private suspend fun generate(
        loaded: VlmWrapper,
        request: PreparedRequest,
        onToken: (String) -> Unit
    ) = generationMutex.withLock {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val active = wrapper ?: error("No model loaded")
        check(active === loaded) { "GenieX model changed while the request was queued" }
        var plan = plan(active, request)
        if (contextHasRun && !plan.continues) {
            resetContext(active)
            plan = plan(active, request)
        }
        val generatedText = StringBuilder()
        var profile: com.geniex.sdk.bean.ProfilingData? = null
        contextHasRun = true
        lastPrompt = null
        lastAssistantText = null

        suspend fun runGeneration(currentPlan: Plan) {
            val config = active.injectMediaPathsToConfig(currentPlan.inferenceMessages, request.generationConfig)
            active.generateStreamFlow(currentPlan.promptText, config).collect { result ->
                when (result) {
                    is LlmStreamResult.Token -> {
                        generatedText.append(result.text)
                        onToken(result.text)
                    }
                    is LlmStreamResult.Completed -> profile = result.profile
                    is LlmStreamResult.Error -> throw result.throwable
                }
            }
        }

        try {
            runGeneration(plan)
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            if (!isPrefixReuseFailure(e) || generatedText.isNotEmpty()) {
                throw generationFailure(request, plan, startedAt, e)
            }

            // Prefix mismatch is recoverable only before any visible token; reset and replay once from full history.
            Log.w(TAG, "VLM prefix reuse failed before first token; resetting context and retrying once", e)
            resetContext(active)
            plan = plan(active, request)
            profile = null
            contextHasRun = true
            try {
                runGeneration(plan)
            } catch (retryError: Exception) {
                if (retryError is java.util.concurrent.CancellationException) throw retryError
                throw generationFailure(request, plan, startedAt, retryError)
            }
        }
        lastPrompt = plan.promptText
        lastAssistantText = generatedText.toString()
        previousMessageCount = request.messages.size
        previousImageCount = plan.imageCount
        if (request.resetContextAfter) resetContext(active)
        profile
    }

    private suspend fun resetContext(active: VlmWrapper) {
        val resetResult = active.reset()
        check(resetResult == 0) { "GenieX VLM context reset failed: $resetResult" }
        contextHasRun = false
        previousMessageCount = 0
        previousImageCount = 0
        lastAssistantText = null
        lastPrompt = null
    }

    private fun isPrefixReuseFailure(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message.orEmpty()
            if (message.contains("prefix reuse failed", ignoreCase = true) ||
                message.contains("VLM prefix reuse", ignoreCase = true)
            ) return true
            cause = cause.cause
        }
        return false
    }

    private fun generationFailure(
        request: PreparedRequest,
        plan: Plan,
        startedAt: Long,
        cause: Throwable
    ) = IllegalStateException(
        "VLM generate fail [request=${request.requestId}, model=$modelId, image=${plan.imageCount > 0}, " +
            "promptChars=${plan.promptText.length}, elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}]: " +
            (cause.message ?: cause.javaClass.simpleName),
        cause
    )

    private fun prepareRequest(body: JSONObject): PreparedRequest {
        val requestId = "chatcmpl-${UUID.randomUUID()}"
        val imageFiles = mutableListOf<File>()
        try {
            val rawMessages = body.optJSONArray("messages") ?: JSONArray()
            val messages = Array(rawMessages.length()) { index ->
                val raw = rawMessages.optJSONObject(index) ?: JSONObject()
                val role = raw.optString("role", "user")
                val contents = mutableListOf<VlmContent>()
                val content = raw.opt("content")
                if (content is JSONArray) {
                    for (i in 0 until content.length()) {
                        val part = content.optJSONObject(i) ?: continue
                        when (part.optString("type")) {
                            "text", "input_text" -> contents += VlmContent("text", part.optString("text"))
                            "image_url", "input_image" -> {
                                val imageUrl = if (part.opt("image_url") is JSONObject) {
                                    part.getJSONObject("image_url").optString("url")
                                } else part.optString("image_url", part.optString("url"))
                                val image = materializeImage(imageUrl)
                                if (imageUrl.startsWith("data:image/")) imageFiles += image
                                contents += VlmContent("image", image.absolutePath)
                            }
                        }
                    }
                } else if (content != null && content != JSONObject.NULL) {
                    contents += VlmContent("text", content.toString())
                }
                if (role == "tool") {
                    val toolName = raw.optString("name", "tool")
                    val toolText = contents.joinToString("\n") { it.text.orEmpty() }
                    contents.clear()
                    contents += VlmContent("text", "[$toolName result]\n$toolText")
                }
                val calls = raw.optJSONArray("tool_calls")
                if (calls != null && calls.length() > 0) {
                    val serialized = (0 until calls.length()).mapNotNull { calls.optJSONObject(it) }
                        .joinToString("\n") { call -> "<tool_call>${call.optJSONObject("function") ?: call}</tool_call>" }
                    contents += VlmContent("text", serialized)
                }
                if (contents.isEmpty()) contents += VlmContent("text", "")
                VlmChatMessage(role, contents)
            }
            val toolDefinitions = body.optJSONArray("tools")?.takeIf { it.length() > 0 }
            val toolDirective = toolDefinitions?.let {
                "\n\n工具调用协议：需要调用工具时，只输出 <tool_call>{\"name\":\"工具名\",\"arguments\":{...}}</tool_call>；不要输出原生 OpenAI tool_calls 或其他格式。工具定义 JSON：$it"
            }
            val normalizedMessages = if (toolDirective == null) messages else {
                val adjusted = messages.toMutableList()
                if (adjusted.firstOrNull()?.role == "system") {
                    val first = adjusted[0]
                    adjusted[0] = first.copy(contents = first.contents + VlmContent("text", toolDirective))
                } else {
                    adjusted.add(0, VlmChatMessage("system", listOf(VlmContent("text", toolDirective))))
                }
                adjusted.toTypedArray()
            }
            val sampler = SamplerConfig(
                temperature = body.optDouble("temperature", 0.7).toFloat().coerceIn(0f, 2f),
                topP = body.optDouble("top_p", 0.9).toFloat().coerceIn(0f, 1f),
                topK = body.optInt("top_k", 40).coerceIn(0, 200),
                presencePenalty = body.optDouble("presence_penalty", 0.0).toFloat().coerceIn(-2f, 2f),
                frequencyPenalty = body.optDouble("frequency_penalty", 0.0).toFloat().coerceIn(-2f, 2f)
            )
            val generationConfig = GenerationConfig(
                maxTokens = body.optInt("max_tokens", 1024).let { if (it <= 0) 1024 else it }.coerceIn(1, 8192),
                samplerConfig = sampler
            )
            return PreparedRequest(
                requestId = requestId,
                messages = normalizedMessages,
                enableThinking = body.optBoolean("enable_thinking", true),
                generationConfig = generationConfig,
                imageFiles = imageFiles,
                resetContextAfter = body.optBoolean("reset_context_after", false)
            )
        } catch (e: Exception) {
            imageFiles.forEach { it.delete() }
            throw e
        }
    }

    private fun materializeImage(imageUrl: String): File {
        require(imageUrl.isNotBlank()) { "图片 URL 为空" }
        if (imageUrl.startsWith("file://")) {
            val file = Uri.parse(imageUrl).path?.let(::File)
            require(file?.isFile == true) { "无法读取本地图片" }
            return file
        }
        if (!imageUrl.startsWith("data:image/")) {
            val localFile = File(imageUrl)
            require(localFile.isFile) { "GenieX 本地推理只接受 data:image 或本地图片路径" }
            return localFile
        }
        val comma = imageUrl.indexOf(',')
        require(comma > 0 && imageUrl.substring(0, comma).contains(";base64", ignoreCase = true)) {
            "图片必须是 base64 data URI"
        }
        val mime = imageUrl.substring(5, imageUrl.indexOf(';')).lowercase()
        val extension = when (mime) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> error("不支持的图片格式：$mime")
        }
        val bytes = Base64.decode(imageUrl.substring(comma + 1), Base64.DEFAULT)
        require(bytes.size <= 20 * 1024 * 1024) { "单张图片超过 20MB 限制" }
        val dir = File(context.cacheDir, "geniex-images").apply { mkdirs() }
        return File(dir, "${UUID.randomUUID()}.$extension").apply { writeBytes(bytes) }
    }

    private fun prepareLocalSource(model: File, mmproj: File?): File {
        check(model.isFile) { "模型文件不存在：${model.name}" }
        val sourceDir = model.canonicalFile.parentFile
            ?: error("无法解析模型文件目录")
        val expectedFiles = listOfNotNull(model, mmproj).map { it.canonicalFile }.toSet()
        check(mmproj == null || (mmproj.isFile && mmproj.canonicalFile.parentFile == sourceDir)) {
            "主模型与 mmproj 必须位于同一目录"
        }
        val actualGgufFiles = sourceDir.listFiles { file ->
            file.isFile && file.extension.equals("gguf", ignoreCase = true)
        }?.map { it.canonicalFile }?.toSet()
            ?: error("无法读取模型目录")
        check(actualGgufFiles == expectedFiles) {
            "GenieX LOCALFS 要求模型目录仅包含当前选择的 GGUF 与 mmproj；请将这组文件单独导入后重试。"
        }
        // LOCALFS requires a directory. The app already imported these large files
        // into private storage, so pass their containing directory rather than
        // attempting a hard link (which Android may deny) or duplicating gigabytes.
        return sourceDir
    }

    private fun contentFingerprint(model: File, mmproj: File?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        listOfNotNull(model, mmproj).forEach { file ->
            digest.update(file.name.toByteArray(Charsets.UTF_8))
            val length = file.length()
            digest.update("$length:${file.lastModified()}".toByteArray(Charsets.UTF_8))
            if (length > 0L) {
                RandomAccessFile(file, "r").use { input ->
                    val sampleSize = minOf(64L * 1024, length).toInt()
                    val lastOffset = (length - sampleSize).coerceAtLeast(0L)
                    val offsets = listOf(
                        0L,
                        (length / 3 - sampleSize / 2).coerceIn(0L, lastOffset),
                        (2 * length / 3 - sampleSize / 2).coerceIn(0L, lastOffset),
                        lastOffset
                    ).distinct()
                    val sample = ByteArray(sampleSize)
                    offsets.forEach { offset ->
                        input.seek(offset)
                        input.readFully(sample)
                        digest.update(sample)
                    }
                }
            }
        }
        return digest.digest().take(12).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun initializeSdk() {
        var failure: String? = null
        GenieXSdk.getInstance().init(context, object : GenieXSdk.InitCallback {
            override fun onSuccess() = Unit
            override fun onFailure(reason: String) { failure = reason }
        })
        check(failure == null) { "GenieX SDK 初始化失败：$failure" }
    }

    private fun usage(profile: com.geniex.sdk.bean.ProfilingData?): JSONObject? = profile?.let {
        val metrics = JSONObject()
            .put("ttft_ms", it.ttftMs)
            .put("prompt_time_ms", it.promptTimeMs)
            .put("decode_time_ms", it.decodeTimeMs)
            .put("prefill_tokens_per_second", it.prefillSpeed)
            .put("decode_tokens_per_second", it.decodingSpeed)
        JSONObject()
            .put("prompt_tokens", it.promptTokens)
            .put("completion_tokens", it.generatedTokens)
            .put("total_tokens", it.promptTokens + it.generatedTokens)
            .put("geniex_metrics", metrics)
    }

    private fun streamChunk(id: String, delta: JSONObject, finishReason: String?): JSONObject =
        JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", modelId)
            .put("choices", JSONArray().put(
                JSONObject()
                    .put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", finishReason ?: JSONObject.NULL)
            ))

    private fun json(status: Response.Status, body: JSONObject): Response =
        withCors(newFixedLengthResponse(status, "application/json; charset=utf-8", body.toString()))

    private fun errorBody(message: String) = JSONObject().put(
        "error", JSONObject().put("message", message).put("type", "server_error")
    )

    private fun withCors(response: Response): Response = response.apply {
        addHeader("Access-Control-Allow-Origin", "*")
        addHeader("Access-Control-Allow-Headers", "Content-Type")
        addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
    }

    override fun close() {
        try {
            if (serverStarted.compareAndSet(true, false)) stop()
        } finally {
            stopModel()
        }
    }

    private data class PreparedRequest(
        val requestId: String,
        val messages: Array<VlmChatMessage>,
        val enableThinking: Boolean,
        val generationConfig: GenerationConfig,
        val imageFiles: List<File>,
        val resetContextAfter: Boolean
    )

    /**
     * NanoHTTPD's chunked response writer otherwise relies on socket buffering.
     * Flushing each write keeps SSE events visible as soon as the producer emits them.
     */
    private class FlushingChunkedResponse(data: InputStream) : NanoHTTPD.Response(
        NanoHTTPD.Response.Status.OK,
        "text/event-stream; charset=utf-8",
        data,
        -1L
    ) {
        override fun send(outputStream: OutputStream) {
            val target = outputStream
            val flushingOutput = object : FilterOutputStream(target) {
                override fun write(value: Int) {
                    target.write(value)
                    target.flush()
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    target.write(buffer, offset, length)
                    target.flush()
                }
            }
            super.send(flushingOutput)
        }
    }

    private companion object {
        const val TAG = "GenieXInference"
        const val HTP_TEARDOWN_DELAY_MS = 4000L
    }
}
