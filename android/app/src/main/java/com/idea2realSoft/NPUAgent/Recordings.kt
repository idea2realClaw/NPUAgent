package com.idea2realSoft.NPUAgent

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Unified read/write access to voice recordings.
 *
 * Recordings live either in the SAF-granted work folder (/sdcard/NPUAgent/recording) or, when
 * that folder has not been authorized, in the app-private fallback (filesDir/recording). Both
 * stores are exposed through [RecFile] so the recorder, the WebView list/player, the ASR step and
 * the CPUASR tool all see the same files regardless of where they were written. This removes the
 * old failure where a recording captured fine but could not be saved (work folder not granted),
 * leaving an empty URI that surfaced as "没有可识别的录音文件".
 *
 * Names are strictly validated: Rec_YYYY_MM_DD_N.(wav|m4a|txt).
 */
internal object Recordings {
    const val DIR = "recording"
    internal val WAV_RE = Regex("^Rec_[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]+\\.wav$")
    private val AUDIO_RE = Regex("^Rec_[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]+\\.(wav|m4a)$")

    /** A recording file backed by either a SAF DocumentFile or an app-private File. */
    internal class RecFile private constructor(
        val name: String,
        val size: Long,
        val mtime: Long,
        private val doc: DocumentFile?,
        private val file: File?,
        private val displayOverride: String? = null
    ) {
        val isSaf: Boolean get() = doc != null

        /** Stable handle passed between recorder -> ASR -> player. */
        val uriString: String
            get() = doc?.uri?.toString() ?: "file://${file!!.absolutePath}"

        /** Human-readable path shown in the UI (SAF/public path or app-private path). */
        val displayPath: String
            get() = displayOverride ?: (if (doc != null) "${ExternalStorage.DISPLAY_PATH}/$DIR/$name" else file!!.absolutePath)

        fun openInput(context: Context): InputStream? = try {
            if (doc != null) context.contentResolver.openInputStream(doc.uri) else file!!.inputStream()
        } catch (_: Exception) { null }

        fun openOutput(context: Context, truncate: Boolean = true): OutputStream? = try {
            if (doc != null) {
                context.contentResolver.openOutputStream(doc.uri, if (truncate) "wt" else "wa")
            } else {
                FileOutputStream(file!!, truncate)
            }
        } catch (_: Exception) { null }

        companion object {
            fun fromDoc(d: DocumentFile) = RecFile(d.name ?: "", d.length(), d.lastModified(), d, null)
            fun fromFile(f: File, display: String? = null) =
                RecFile(f.name, f.length(), f.lastModified(), null, f, display)

            /** /sdcard/NPUAgent/recording file reached via all-files access rather than SAF. */
            fun fromPublic(f: File) =
                fromFile(f, "${ExternalStorage.DISPLAY_PATH}/$DIR/${f.name}")

            /** Resolve a handle produced by [uriString], or a bare absolute path (legacy). */
            fun resolve(context: Context, uriStr: String): RecFile? {
                if (uriStr.isBlank()) return null
                try {
                    if (uriStr.startsWith("content://")) {
                        val d = DocumentFile.fromSingleUri(context, Uri.parse(uriStr))
                        return d?.takeIf { it.exists() }?.let { fromDoc(it) }
                    }
                    if (uriStr.startsWith("file://")) {
                        val path = Uri.parse(uriStr).path ?: return null
                        val f = File(path)
                        return f.takeIf { it.exists() }?.let { fromFile(it) }
                    }
                    val f = File(uriStr)
                    return f.takeIf { it.exists() }?.let { fromFile(it) }
                } catch (_: Exception) { return null }
            }
        }
    }

    private fun privateDir(context: Context): File =
        File(context.filesDir, DIR).apply { mkdirs() }

    /** Literal public directory, available only with "All files access". */
    private fun publicDir(context: Context): File? = ExternalStorage.directChild(context, DIR)

    internal fun safDir(context: Context): DocumentFile? =
        ExternalStorage.root(context)?.findFile(DIR)?.takeIf { it.isDirectory }

    /**
     * All files from private/public/SAF stores, de-duplicated by name.
     * Priority: SAF > public > private, so the user-visible copy wins on conflict.
     */
    fun allFiles(context: Context): List<RecFile> {
        val byName = LinkedHashMap<String, RecFile>()
        privateDir(context).listFiles()?.forEach { f ->
            if (f.isFile) byName[f.name] = RecFile.fromFile(f)
        }
        publicDir(context)?.listFiles()?.forEach { f ->
            if (f.isFile) byName[f.name] = RecFile.fromPublic(f)
        }
        safDir(context)?.listFiles()?.forEach { d ->
            val n = d.name
            if (d.isFile && !n.isNullOrBlank()) byName[n] = RecFile.fromDoc(d)
        }
        return byName.values.sortedByDescending { it.mtime }
    }

    /** Resolve one audio file (WAV or AAC .m4a) by validated base name. */
    fun findAudio(context: Context, name: String): RecFile? {
        if (!AUDIO_RE.matches(name)) return null
        return allFiles(context).firstOrNull { it.name == name }
    }

    fun findAny(context: Context, name: String): RecFile? =
        if (name.isBlank()) null else allFiles(context).firstOrNull { it.name == name }

    fun findByName(context: Context, name: String): RecFile? = findAny(context, name)

    /**
     * Create an empty file for writing: prefer the SAF work folder, fall back to app-private
     * storage when the folder is not granted. Returns null only if neither store is writable.
     */
    fun createForWrite(context: Context, name: String, mime: String): RecFile? {
        safDir(context)?.let { dir ->
            try {
                dir.createFile(mime, name)?.let { return RecFile.fromDoc(it) }
            } catch (_: Exception) { }
        }
        // All-files access lets us write the visible /sdcard/NPUAgent/recording path directly.
        publicDir(context)?.let { dir ->
            try {
                val f = File(dir, name)
                if (f.exists()) f.delete()
                if (f.createNewFile()) return RecFile.fromPublic(f)
            } catch (_: Exception) { }
        }
        return try {
            val f = File(privateDir(context), name)
            if (f.exists()) f.delete()
            if (!f.createNewFile()) return null
            RecFile.fromFile(f)
        } catch (_: Exception) { null }
    }

    /**
     * Delete every copy of [name] across the SAF / public / private stores. Unlike [allFiles],
     * this does not de-duplicate by name, so a short/discarded take leaves no stale copy behind.
     * @return number of files actually deleted.
     */
    fun deleteEverywhere(context: Context, name: String): Int {
        if (name.isBlank()) return 0
        var n = 0
        privateDir(context).listFiles()?.forEach { f ->
            if (f.isFile && f.name == name && f.delete()) n++
        }
        publicDir(context)?.listFiles()?.forEach { f ->
            if (f.isFile && f.name == name && f.delete()) n++
        }
        safDir(context)?.listFiles()?.forEach { d ->
            if (d.isFile && d.name == name && d.delete()) n++
        }
        return n
    }

    /**
     * Delete a whole recording (WAV + M4A + TXT) by its base name, e.g. "Rec_2026_12_17_23".
     * Covers all three stores so no stale copy can reappear in the list.
     * @return number of files actually deleted.
     */
    fun deleteRecording(context: Context, baseName: String): Int {
        if (baseName.isBlank()) return 0
        var n = 0
        n += deleteEverywhere(context, "$baseName.wav")
        n += deleteEverywhere(context, "$baseName.m4a")
        n += deleteEverywhere(context, "$baseName.txt")
        return n
    }

    /**
     * Remove every existing recording shorter than [minMs]. Older builds saved <5s takes, and
     * those stale files still show up in the dialog even after the recorder started discarding
     * new short takes. Call this before building the list so the UI never shows a discarded take.
     * @return number of files deleted.
     */
    fun pruneShortRecordings(context: Context, minMs: Long): Int {
        var n = 0
        for (f in allFiles(context)) {
            if (f.name.endsWith(".wav") && durationMs(f.size) < minMs) {
                n += deleteRecording(context, f.name.removeSuffix(".wav"))
            }
        }
        return n
    }

    /** WAV duration estimate: 16 kHz mono PCM16 => 32000 bytes per second + 44-byte header. */
    private fun durationMs(size: Long): Long = ((size - 44).coerceAtLeast(0)) / 32

    private fun readText(context: Context, file: RecFile, maxChars: Int = 200_000): String = try {
        file.openInput(context)?.use { input ->
            String(input.readBytes(), Charsets.UTF_8).take(maxChars).trim()
        } ?: ""
    } catch (_: Exception) { "" }

    /**
     * Up to [limit] newest recordings with metadata and any matching ASR transcript.
     *
     * New takes save only .m4a (WAV is no longer written; live ASR reads PCM from memory).
     * The list is therefore keyed on .m4a. Legacy .wav files are still shown as a fallback
     * when no .m4a of the same base exists, so old recordings remain visible. Both are
     * de-duplicated by base name so a take never appears twice.
     */
    fun listRecentJson(context: Context, limit: Int = 10): String {
        val all = allFiles(context)
        val txtDocs = HashMap<String, RecFile>()
        val m4aByBase = HashMap<String, RecFile>()
        val wavByBase = HashMap<String, RecFile>()
        for (f in all) {
            val name = f.name
            when {
                name.endsWith(".txt") -> txtDocs[name] = f
                name.endsWith(".m4a") -> m4aByBase.putIfAbsent(name.removeSuffix(".m4a"), f)
                WAV_RE.matches(name) -> wavByBase.putIfAbsent(name.removeSuffix(".wav"), f)
            }
        }
        // Prefer m4a for each base; fall back to legacy wav. Merge, then sort by mtime desc.
        val bases = (m4aByBase.keys + wavByBase.keys).distinct()
        val audio = bases.map { base -> m4aByBase[base] ?: wavByBase[base]!! }
            .sortedByDescending { it.mtime }
        val items = JSONArray()
        for (a in audio.take(limit)) {
            val name = a.name
            val base = if (name.endsWith(".m4a")) name.removeSuffix(".m4a") else name.removeSuffix(".wav")
            val txtDoc = txtDocs[base + ".txt"]
            val text = if (txtDoc != null) readText(context, txtDoc) else ""
            items.put(JSONObject()
                .put("name", name)
                .put("size", a.size)
                .put("mtime", a.mtime)
                // m4a is AAC at 32 kbps (~4000 bytes/s), so estimate duration from size.
                // Legacy wav uses the PCM16 formula. Both are approximate; the player reports
                // the exact duration once the file is loaded.
                .put("duration_ms", if (name.endsWith(".wav"))
                        durationMs(a.size)
                    else
                        (a.size * 1000L / 4000L).coerceAtLeast(0L))
                .put("has_txt", txtDoc != null)
                .put("has_m4a", name.endsWith(".m4a"))
                .put("text", text))
        }
        return JSONObject().put("ok", true).put("items", items).toString()
    }

    /** Open a raw input stream for a recording WAV / M4A (used by /rec-audio). */
    fun openAudio(context: Context, name: String): Pair<Long, InputStream>? {
        val f = findAudio(context, name) ?: return null
        val input = f.openInput(context) ?: return null
        return f.size to input
    }
}
