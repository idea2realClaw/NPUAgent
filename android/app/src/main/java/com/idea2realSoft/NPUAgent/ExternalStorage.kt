package com.idea2realSoft.NPUAgent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * NPUAgent's shared-storage root: /sdcard/NPUAgent.
 *
 * Instead of requesting MANAGE_EXTERNAL_STORAGE (all files), the app asks for a single SAF tree
 * grant to this folder. The grant is persisted, so it survives app restarts and reboots. Only
 * /sdcard/NPUAgent is readable/writable this way; public media permissions stay unchanged.
 */
internal object ExternalStorage {
    const val ROOT_NAME = "NPUAgent"
    const val DISPLAY_PATH = "/sdcard/$ROOT_NAME"
    const val PREF_TREE_URI = "npuagent_tree_uri"
    private const val AUTHORITY = "com.android.externalstorage.documents"

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("local_llm", Context.MODE_PRIVATE)

    fun treeUri(context: Context): Uri? =
        preferences(context).getString(PREF_TREE_URI, null)?.let(Uri::parse)

    fun hasAccess(context: Context): Boolean {
        val uri = treeUri(context) ?: return false
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        return context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }

    /**
     * Optional fallback for users who pushed files with adb or a file manager: when the user
     * grants "All files access" in Android settings, the app can use the literal path directly
     * instead of requiring a SAF tree grant. SAF remains the primary, least-privilege route.
     */
    fun hasAllFilesAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /** Literal /sdcard/NPUAgent when all-files access is granted, else null. */
    fun directRoot(context: Context): File? {
        if (!hasAllFilesAccess(context)) return null
        val dir = File(Environment.getExternalStorageDirectory(), ROOT_NAME)
        return try { if (dir.exists() || dir.mkdirs()) dir else null } catch (_: Exception) { null }
    }

    fun directChild(context: Context, name: String): File? =
        directRoot(context)?.let { File(it, name).apply { mkdirs() } }

    /** Returns the granted /sdcard/NPUAgent tree, creating its subfolders on first use. */
    fun root(context: Context): DocumentFile? {
        if (!hasAccess(context)) return null
        val tree = DocumentFile.fromTreeUri(context, treeUri(context) ?: return null) ?: return null
        ensureChild(tree, "GPSTrack")
        ensureChild(tree, "Memory")
        // Thousands of cached map tiles are PNGs; without this the gallery/media scanner
        // indexes them continuously and slows every SAF file operation.
        if (tree.findFile(".nomedia") == null) {
            tree.createFile("application/octet-stream", ".nomedia")
        }
        return tree
    }

    fun gpsDir(context: Context): DocumentFile? = root(context)?.let { ensureChild(it, "GPSTrack") }

    fun memoryDir(context: Context): DocumentFile? = root(context)?.let { ensureChild(it, "Memory") }

    /** Opens the folder picker, initially pointing at /sdcard/NPUAgent when it already exists. */
    fun requestAccess(activity: Activity, requestCode: Int) {
        val initial = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:$ROOT_NAME")
        activity.startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            },
            requestCode
        )
    }

    /** Called from MainActivity.onActivityResult after the user picks the folder. */
    fun onTreeResult(context: Context, uri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        return try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
            preferences(context).edit().putString(PREF_TREE_URI, uri.toString()).apply()
            true
        } catch (e: SecurityException) {
            false
        }
    }

    private fun ensureChild(parent: DocumentFile, name: String): DocumentFile =
        parent.findFile(name)?.takeIf { it.isDirectory } ?: parent.createDirectory(name) ?: parent
}
