package com.idea2realSoft.NPUAgent

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only access to voice recordings under /sdcard/NPUAgent/recording/ (SAF tree).
 * Shared by the WebView recordings dialog (recent 10 WAVs + their ASR .txt) and the local
 * /rec-audio playback endpoint. Names are strictly validated: Rec_YYYY_MM_DD_N.(wav|m4a|txt).
 */
internal object Recordings {
    private const val DIR = "recording"
    private val WAV_RE = Regex("^Rec_[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]+\\.wav$")
    private val AUDIO_RE = Regex("^Rec_[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]+\\.(wav|m4a)$")

    private fun recDir(context: Context): DocumentFile? =
        ExternalStorage.root(context)?.findFile(DIR)?.takeIf { it.isDirectory }

    /** Resolve one audio file (WAV or the AAC .m4a copy) by validated base name. */
    fun resolveAudio(context: Context, name: String): DocumentFile? {
        if (!AUDIO_RE.matches(name)) return null
        return recDir(context)?.findFile(name)?.takeIf { it.isFile }
    }

    /** WAV duration estimate: 16 kHz mono PCM16 => 32000 bytes per second + 44-byte header. */
    private fun durationMs(size: Long): Long {
        val data = (size - 44).coerceAtLeast(0)
        return data / 32
    }

    private fun readText(context: Context, doc: DocumentFile, maxChars: Int = 200_000): String = try {
        context.contentResolver.openInputStream(doc.uri)?.use { input ->
            String(input.readBytes(), Charsets.UTF_8).take(maxChars).trim()
        } ?: ""
    } catch (_: Exception) { "" }

    /**
     * Up to [limit] newest recording WAVs with metadata and any matching ASR transcript.
     * Sorted by lastModified descending (newest recording first).
     */
    fun listRecentJson(context: Context, limit: Int = 10): String {
        val dir = recDir(context)
        if (dir == null) return JSONObject().put("ok", true).put("items", JSONArray()).toString()
        val all = try { dir.listFiles() } catch (_: Exception) { emptyArray<DocumentFile>() }
        val txtDocs = HashMap<String, DocumentFile>()
        val m4aNames = HashSet<String>()
        val wavs = ArrayList<DocumentFile>()
        for (d in all) {
            val name = d.name ?: continue
            if (!d.isFile) continue
            if (name.endsWith(".txt")) txtDocs[name] = d
            else if (name.endsWith(".m4a")) m4aNames.add(name)
            else if (WAV_RE.matches(name)) wavs.add(d)
        }
        val recent = wavs.sortedWith(
            compareByDescending<DocumentFile> { it.lastModified() }.thenByDescending { it.name ?: "" }
        ).take(limit)
        val items = JSONArray()
        for (w in recent) {
            val name = w.name ?: continue
            val txtDoc = txtDocs[name.removeSuffix(".wav") + ".txt"]
            val text = if (txtDoc != null) readText(context, txtDoc) else ""
            items.put(JSONObject()
                .put("name", name)
                .put("size", w.length())
                .put("mtime", w.lastModified())
                .put("duration_ms", durationMs(w.length()))
                .put("has_txt", txtDoc != null)
                .put("has_m4a", m4aNames.contains(name.removeSuffix(".wav") + ".m4a"))
                .put("text", text))
        }
        return JSONObject().put("ok", true).put("items", items).toString()
    }

    /** Open a raw input stream for a recording WAV / M4A (used by /rec-audio). */
    fun openAudio(context: Context, name: String): Pair<DocumentFile, java.io.InputStream>? {
        val doc = resolveAudio(context, name) ?: return null
        val input = try { context.contentResolver.openInputStream(Uri.parse(doc.uri.toString())) } catch (_: Exception) { null }
            ?: return null
        return doc to input
    }
}
