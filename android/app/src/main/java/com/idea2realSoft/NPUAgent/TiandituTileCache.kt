package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * On-demand Tianditu tile server for the WebView slippy-map basemap.
 *
 * GET /gpsroute-tile?z&x&y returns ONE composited 256px PNG (vec_w base + cva_w labels)
 * at Web-Mercator tile (z,x,y). Tiles live in the same SAF cache the legacy Python HD
 * renderer used (`Python/GPSRoute/tiles/<layer>/<z>/<x>_<y>.png`), so previously
 * downloaded corridor tiles are reused as-is; any tile the user pans/zooms to that is
 * not cached yet is fetched lazily and written back. That makes loading behave like a
 * normal slippy map (Google Maps style): move to an edge -> surrounding tiles appear.
 *
 * Threading: NanoHTTPD handles requests on worker threads; a per-tile lock avoids
 * fetching the same tile twice, an LRU keeps recent composited bytes in memory, and a
 * per-(layer, zoom) SAF directory listing avoids re-resolving every file.
 */
internal class TiandituTileCache(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val keyProvider: () -> String
) {
    private val workspace = WorkspaceFiles(context, preferences)

    /** Composited tiles (PNG bytes) in a small access-order LRU: re-panning is instant. */
    private val composite = object : LinkedHashMap<String, ByteArray>(192, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 256
    }

    /** One SAF directory listing per (layer, zoom) dir; invalidated when a tile is written. */
    private val dirCache = HashMap<String, Map<String, DocumentFile>>()

    /** Per-tile lock so concurrent requests for the same tile fetch it once. */
    private val tileLocks = HashMap<String, Any>()

    /**
     * Return the composited PNG for tile (z, x, y), fetching from Tianditu on a cache miss.
     * Returns null when neither the disk cache nor the network can supply the base tile.
     */
    fun png(z: Int, x: Int, y: Int): ByteArray? {
        val key = "$z/$x/$y"
        synchronized(composite) { composite[key]?.let { return it } }
        val lock = synchronized(tileLocks) {
            if (tileLocks.size > 2048) tileLocks.clear()
            tileLocks.getOrPut(key) { Any() }
        }
        synchronized(lock) {
            synchronized(composite) { composite[key]?.let { return it } }
            val base = layerBytes("vec", z, x, y)
            val label = layerBytes("cva", z, x, y)
            val out = compose(base, label) ?: return null
            synchronized(composite) { composite[key] = out }
            return out
        }
    }

    private fun tileRel(layer: String, z: Int, x: Int, y: Int): String =
        "Python/GPSRoute/tiles/$layer/$z/${x}_${y}.png"

    /** Disk-cached tile bytes for one layer, or a lazy network fetch + write on a miss. */
    private fun layerBytes(layer: String, z: Int, x: Int, y: Int): ByteArray? {
        val rel = tileRel(layer, z, x, y)
        val dirRel = rel.substringBeforeLast('/')
        val name = rel.substringAfterLast('/')
        docsFor(dirRel)[name]?.let { doc ->
            try {
                workspace.openDocument(doc)?.use { input ->
                    val b = input.readBytes()
                    if (isPng(b)) return b
                }
            } catch (_: Exception) { }
        }
        val apiKey = keyProvider()
        if (apiKey.isEmpty()) return null
        val data = fetchNetwork(layer, z, x, y, apiKey) ?: return null
        try {
            workspace.writeBytes(rel, data)
            synchronized(dirCache) { dirCache.remove(dirRel) }
        } catch (_: Exception) { }
        return data
    }

    private fun docsFor(dirRel: String): Map<String, DocumentFile> {
        synchronized(dirCache) { dirCache[dirRel]?.let { return it } }
        val dir = try { workspace.resolveDir(dirRel) } catch (_: Exception) { null } ?: return emptyMap()
        val map = try {
            dir.listFiles().filter { it.isFile && it.name != null }.associateBy { it.name!! }
        } catch (_: Exception) { emptyMap() }
        synchronized(dirCache) { dirCache[dirRel] = map }
        return map
    }

    private fun isPng(b: ByteArray): Boolean =
        b.size > 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()

    private fun fetchNetwork(layer: String, z: Int, x: Int, y: Int, apiKey: String): ByteArray? {
        val sub = (x + y) % 8
        // HTTP first (reliable from Chaquopy/Android), HTTPS as fallback — same order as Python.
        for (scheme in arrayOf("http", "https")) {
            val url = "$scheme://t$sub.tianditu.gov.cn/${layer}_w/wmts?SERVICE=WMTS&REQUEST=GetTile" +
                "&VERSION=1.0.0&LAYER=$layer&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles" +
                "&TILEMATRIX=$z&TILEROW=$y&TILECOL=$x&tk=$apiKey"
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 NPUAgent-GPSRoute")
                if (conn.responseCode == 200) {
                    val data = conn.inputStream.use { it.readBytes() }
                    if (isPng(data)) return data
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) { }
            }
        }
        return null
    }

    /** Composite the transparent label tile over the base tile; fall back to base on errors. */
    private fun compose(base: ByteArray?, label: ByteArray?): ByteArray? {
        if (base == null && label == null) return null
        if (base == null) return label
        if (label == null) return base
        return try {
            val bmpBase = BitmapFactory.decodeByteArray(base, 0, base.size) ?: return base
            val bmpLabel = BitmapFactory.decodeByteArray(label, 0, label.size) ?: return base
            val out = Bitmap.createBitmap(bmpBase.width, bmpBase.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawBitmap(bmpBase, 0f, 0f, null)
            canvas.drawBitmap(bmpLabel, 0f, 0f, null)
            val bos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bmpBase.recycle()
            bmpLabel.recycle()
            out.recycle()
            bos.toByteArray()
        } catch (_: Throwable) {
            base
        }
    }
}
