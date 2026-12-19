package com.idea2realSoft.NPUAgent

import android.content.Context
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地诊断日志 —— 不依赖 USB / logcat，直接落盘到：
 *     /sdcard/NPUAgent/log/log_YYYY_MM_DD_N.txt
 *
 * N 为当天第 N 个日志文件（App 进程启动时确定；跨天或进程重启会换新文件，
 * 同一个进程内所有条目追加写入同一个文件）。这样师父复现问题后，直接从
 * 文件管理器进 NPUAgent/log/ 就能找到当天的日志，发给我即可分析。
 *
 * 写入通道优先级：SAF 工作目录（用户授权的 NPUAgent 文件夹）→ all-files access 直写
 * → app-private filesDir/log 兜底。全程 synchronized + append 模式，任何异常都被吞掉，
 * 日志绝不能影响主流程（ASR / GPS 下载）。
 */
internal object DiagnosticLog {
    private const val DIR = "log"
    private val LOCK = Any()
    private val dayFmt = SimpleDateFormat("yyyy_MM_dd", Locale.US)
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val nameRe = Regex("^log_(\\d{4}_\\d{2}_\\d{2})_(\\d+)\\.txt$")

    private var appCtx: Context? = null
    @Volatile private var prepared = false
    @Volatile private var currentDay = ""
    @Volatile private var currentName = ""
    @Volatile private var safDoc: DocumentFile? = null
    @Volatile private var directOrPrivateFile: File? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    /** 追加一行带时间戳的日志。线程安全、异常全吞。 */
    fun log(tag: String, msg: String) {
        val ctx = appCtx ?: return
        val line = "[${timeFmt.format(Date())}] [$tag] $msg\n"
        try {
            synchronized(LOCK) {
                if (!prepare(ctx)) return
                rawWrite(ctx, line)
            }
        } catch (_: Throwable) { }
    }

    /** 多行一次写入（诊断报告用），减少多次 open 的开销。 */
    fun logLines(tag: String, lines: Collection<String>) {
        val ctx = appCtx ?: return
        val stamp = timeFmt.format(Date())
        val block = StringBuilder()
        for (l in lines) block.append("[$stamp] [$tag] ").append(l).append('\n')
        try {
            synchronized(LOCK) {
                if (!prepare(ctx)) return
                rawWrite(ctx, block.toString())
            }
        } catch (_: Throwable) { }
    }

    /** 当前日志文件路径（仅用于 UI 提示 / logcat，不保证可直读）。 */
    fun currentPath(): String = synchronized(LOCK) {
        if (currentName.isBlank()) "$DIR/log_${dayFmt.format(Date())}_N.txt"
        else "$DIR/$currentName"
    }

    private fun prepare(ctx: Context): Boolean {
        val day = dayFmt.format(Date())
        if (prepared && currentDay == day) return true
        prepared = false
        safDoc = null
        directOrPrivateFile = null
        currentDay = day

        // 1) SAF 工作目录（师父已授权 NPUAgent 文件夹时走这里，最可靠）
        val root = try { ExternalStorage.root(ctx) } catch (_: Throwable) { null }
        if (root != null) {
            val dir = try {
                root.findFile(DIR)?.takeIf { it.isDirectory } ?: root.createDirectory(DIR)
            } catch (_: Throwable) { null }
            if (dir != null) {
                val names = try { dir.listFiles().mapNotNull { it.name } } catch (_: Throwable) { emptyList() }
                val n = nextSeq(names, day)
                val fname = "log_${day}_${n}.txt"
                val doc = try { dir.createFile("application/octet-stream", fname) } catch (_: Throwable) { null }
                if (doc != null) {
                    safDoc = doc
                    currentName = fname
                    prepared = true
                    writeHeader(ctx)
                    return true
                }
            }
        }

        // 2) all-files access 直写 /sdcard/NPUAgent/log
        val pub = ExternalStorage.directChild(ctx, DIR)
        if (pub != null) {
            val names = pub.listFiles()?.map { it.name } ?: emptyList()
            val n = nextSeq(names, day)
            val f = File(pub, "log_${day}_${n}.txt")
            if (f.exists()) f.delete()
            directOrPrivateFile = f
            currentName = f.name
            prepared = true
            writeHeader(ctx)
            return true
        }

        // 3) app-private 兜底（未授权文件夹时仍能记，路径 filesDir/log/）
        val priv = File(ctx.filesDir, DIR).apply { mkdirs() }
        val names = priv.listFiles()?.map { it.name } ?: emptyList()
        val n = nextSeq(names, day)
        val f = File(priv, "log_${day}_${n}.txt")
        directOrPrivateFile = f
        currentName = f.name
        prepared = true
        writeHeader(ctx)
        return true
    }

    private fun nextSeq(names: List<String>, day: String): Int {
        var max = 0
        for (nm in names) {
            val m = nameRe.matchEntire(nm) ?: continue
            if (m.groupValues[1] == day) {
                val v = m.groupValues[2].toIntOrNull() ?: continue
                if (v > max) max = v
            }
        }
        return max + 1
    }

    private fun rawWrite(ctx: Context, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val doc = safDoc
        if (doc != null) {
            ctx.contentResolver.openOutputStream(doc.uri, "wa")?.use { it.write(bytes); it.flush() }
            return
        }
        val f = directOrPrivateFile ?: return
        FileOutputStream(f, true).use { it.write(bytes); it.flush() }
    }

    private fun writeHeader(ctx: Context) {
        val pkg = try {
            val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "${p.versionName}(${p.versionCode})"
        } catch (_: Throwable) { "?" }
        val sb = StringBuilder()
        sb.append("========== NPUAgent 诊断日志 ==========\n")
        sb.append("文件: ").append(currentName).append("\n")
        sb.append("开始: ").append(timeFmt.format(Date())).append("\n")
        sb.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" | SoC: ").append(Build.HARDWARE).append("\n")
        sb.append("Android: API ").append(Build.VERSION.SDK_INT).append(' ').append(Build.VERSION.RELEASE).append("\n")
        sb.append("版本: ").append(pkg).append("\n")
        sb.append("用途: GPS/天地图下载诊断 + NPU ASR 耗时诊断\n")
        sb.append("========================================\n")
        try { rawWrite(ctx, sb.toString()) } catch (_: Throwable) { }
    }
}
