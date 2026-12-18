package com.idea2realSoft.NPUAgent

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Auto-provisions the chip-specific QNN ASR model on first launch.
 *
 * Flow: check `/sdcard/NPUAgent/models/<dir>/model.bin` (and the app-private mirror); if a valid
 * model is absent, download the matching `*.tar.bz2` from the upstream sherpa-onnx QNN release
 * in the background, extract `model.bin` + `tokens.txt`, install them where [QnnAsr.resolveModel]
 * looks, then notify the UI so it can switch to NPU ASR. All failures are non-fatal: the app
 * keeps working on CPU whisper.cpp.
 *
 * The download URL / target directory are derived from the detected SoC via [QnnPlatform], so on
 * an SM8750 this resolves exactly to `qnn_sensevoice_SM8750/` + the SM8750 sense-voice archive.
 */
internal object QnnModelDownloader {
    private const val TAG = "NPUAgent-QnnModelDl"
    private const val MODEL_BIN = "model.bin"
    private const val TOKENS = "tokens.txt"
    // A real sense-voice QNN context binary is ~244 MB; anything smaller is a partial/corrupt file.
    private const val MIN_MODEL_BYTES = 200L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var running = false
    @Volatile
    private var lastStatus = JSONObject().put("status", "idle").toString()
    @Volatile
    private var onEvent: ((JSONObject) -> Unit)? = null

    fun status(): String = lastStatus
    fun isRunning(): Boolean = running

    /** Register the UI callback (called from a background thread; the caller must hop to main). */
    fun setListener(cb: ((JSONObject) -> Unit)?) { onEvent = cb }

    private fun emit(obj: JSONObject) {
        lastStatus = obj.toString()
        try { onEvent?.invoke(obj) } catch (e: Exception) { Log.w(TAG, "listener failed: ${e.message}") }
        Log.i(TAG, lastStatus)
    }

    private fun stage(status: String, pct: Int, extra: JSONObject.() -> Unit = {}) {
        emit(JSONObject().apply {
            put("status", status)
            put("pct", pct)
            extra()
        })
    }

    /** Called once on cold start. No-op if a valid model already exists or a download is running. */
    fun startIfNeeded(context: Context) {
        if (running) return
        val app = context.applicationContext
        val soc = QnnPlatform.socModel()
        if (!QnnPlatform.isSupportedSoc(soc)) {
            stage("unsupported", 0) { put("soc", soc); put("error", "芯片 $soc 暂无 QNN 模型") }
            return
        }
        if (hasValidModel(app, soc)) {
            stage("ready", 100) { put("soc", soc); put("dir", QnnPlatform.modelDirName("sensevoice", soc)) }
            return
        }
        running = true
        scope.launch { runDownload(app, soc) }
    }

    /** True if any candidate location already holds a complete model.bin + tokens.txt. */
    private fun hasValidModel(context: Context, soc: String): Boolean {
        for (sub in QnnPlatform.modelDirCandidates("sensevoice", soc)) {
            // App-private copy (always readable by QNN).
            if (validDir(File(context.filesDir, "qnn_model_$sub"))) return true
            // Literal /sdcard/NPUAgent/models/<sub> via all-files access.
            ExternalStorage.directChild(context, "models")?.let { base ->
                if (validDir(File(base, sub))) return true
            }
            // SAF tree grant (the primary least-privilege route).
            val qdir = ExternalStorage.root(context)
                ?.findFile("models")?.findFile(sub)
            if (qdir != null) {
                val bin = qdir.findFile(MODEL_BIN)
                val tok = qdir.findFile(TOKENS)
                if (bin != null && tok != null && bin.length() > MIN_MODEL_BYTES) return true
            }
        }
        return false
    }

    private fun validDir(dir: File): Boolean {
        val bin = File(dir, MODEL_BIN)
        return bin.exists() && bin.length() > MIN_MODEL_BYTES && File(dir, TOKENS).exists()
    }

    private fun runDownload(context: Context, soc: String) {
        val url = QnnPlatform.downloadUrl("sensevoice", soc)
        val dirName = QnnPlatform.modelDirName("sensevoice", soc)
        val tmp = File(context.cacheDir, "qnn_model_${soc}.tar.bz2")
        val staging = File(context.filesDir, "qnn_model_${dirName}_stage")
        try {
            stage("downloading", 0) {
                put("soc", soc); put("dir", dirName); put("url", url)
                put("message", "正在下载 NPU 模型（约 155MB）…")
            }
            val client = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build()
            val response = client.newCall(Request.Builder().url(url).build()).execute()
            response.use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("下载失败 HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("下载响应为空")
                val total = body.contentLength()
                var lastPct = -1
                FileOutputStream(tmp).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                // Download occupies 0..85%.
                                val pct = (done * 85 / total).toInt().coerceIn(0, 85)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    stage("downloading", pct) { put("message", "下载 NPU 模型 $pct%") }
                                }
                            }
                        }
                    }
                }
            }
            if (!tmp.exists() || tmp.length() < 50L * 1024 * 1024) {
                throw IllegalStateException("下载文件不完整（${tmp.length()} 字节）")
            }

            stage("extracting", 86) { put("message", "正在解压模型文件…") }
            staging.deleteRecursively()
            staging.mkdirs()
            var foundBin = false
            var foundTok = false
            BZip2CompressorInputStream(BufferedInputStream(tmp.inputStream())).use { bz2 ->
                TarArchiveInputStream(bz2).use { tar ->
                    var entry = tar.nextTarEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val name = entry.name.substringAfterLast('/')
                            if (name == MODEL_BIN || name == TOKENS) {
                                val out = File(staging, name)
                                FileOutputStream(out).use { os -> tar.copyTo(os, 64 * 1024) }
                                if (name == MODEL_BIN) foundBin = true else foundTok = true
                                Log.i(TAG, "extracted $name (${out.length()} bytes)")
                            }
                        }
                        entry = tar.nextTarEntry
                    }
                }
            }
            if (!foundBin || !foundTok || !validDir(staging)) {
                throw IllegalStateException("解压结果缺少有效的 model.bin / tokens.txt")
            }

            stage("installing", 96) { put("message", "正在安装模型并切换到 NPU…") }
            // 1) App-private install — this is what QnnAsr.resolveModel reads first in practice.
            val finalDir = File(context.filesDir, "qnn_model_$dirName")
            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!staging.renameTo(finalDir)) {
                finalDir.mkdirs()
                File(staging, MODEL_BIN).renameTo(File(finalDir, MODEL_BIN))
                File(staging, TOKENS).renameTo(File(finalDir, TOKENS))
            }
            staging.deleteRecursively()

            // 2) Mirror to /sdcard/NPUAgent/models/<dir> when storage permission allows, so the
            //    files are visible/manageable there and survive an app-private wipe.
            val mirrored = mirrorToShared(context, dirName, finalDir)

            tmp.delete()
            stage("done", 100) {
                put("soc", soc); put("dir", dirName); put("shared_mirror", mirrored)
                put("message", "NPU 模型已就绪，已切换到 NPU ASR")
            }
        } catch (e: Exception) {
            Log.w(TAG, "QNN model auto-download failed", e)
            tmp.delete()
            staging.deleteRecursively()
            stage("error", 0) {
                put("soc", soc); put("error", e.message ?: "未知错误")
                put("message", "NPU 模型下载失败，继续使用 CPU 识别")
            }
        } finally {
            running = false
        }
    }

    /** Copy model files into shared storage via all-files access or the SAF tree grant. */
    private fun mirrorToShared(context: Context, sub: String, src: File): Boolean {
        val files = listOf(MODEL_BIN, TOKENS)
        if (ExternalStorage.hasAllFilesAccess(context)) {
            return try {
                val base = File(Environment.getExternalStorageDirectory(), ExternalStorage.ROOT_NAME)
                val dir = File(File(base, "models"), sub).apply { mkdirs() }
                files.all { name -> File(src, name).copyTo(File(dir, name), overwrite = true).length() > 0 }
            } catch (e: Exception) {
                Log.w(TAG, "mirror (direct) failed: ${e.message}"); false
            }
        }
        val tree = ExternalStorage.root(context) ?: return false
        return try {
            val models = tree.findFile("models")?.takeIf { it.isDirectory }
                ?: tree.createDirectory("models") ?: return false
            val dir = models.findFile(sub)?.takeIf { it.isDirectory }
                ?: models.createDirectory(sub) ?: return false
            files.all { name ->
                val doc = dir.findFile(name) ?: dir.createFile("application/octet-stream", name)
                    ?: return false
                context.contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                    File(src, name).inputStream().use { it.copyTo(out, 64 * 1024) }
                } ?: return false
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "mirror (SAF) failed: ${e.message}"); false
        }
    }
}
