package com.idea2realSoft.NPUAgent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class ChatDatabase(context: Context) : SQLiteOpenHelper(context, "chats.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE conversations (
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL DEFAULT '',
            model TEXT,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )""".trimIndent())
        db.execSQL("""CREATE TABLE messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
            role TEXT NOT NULL,
            content TEXT NOT NULL DEFAULT '',
            thinking TEXT,
            image TEXT,
            tool_calls TEXT,
            stats TEXT,
            created_at TEXT NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX idx_messages_conv ON messages(conversation_id, id)")
        db.execSQL("CREATE INDEX idx_conversations_updated ON conversations(updated_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun save(payload: JSONObject): JSONObject {
        val conversationId = payload.optString("conversation_id").trim()
        require(conversationId.isNotEmpty()) { "chat/save: conversation_id is required" }
        val messages = payload.optJSONArray("messages") ?: JSONArray()
        require(messages.length() > 0) { "chat/save: messages must not be empty" }
        val now = isoNow()
        val title = payload.optString("title", "")
        val model = payload.optString("model", "")
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.query("conversations", arrayOf("id"), "id=?", arrayOf(conversationId), null, null, null).use { it.moveToFirst() }
            if (!exists) {
                db.insertOrThrow("conversations", null, ContentValues().apply {
                    put("id", conversationId); put("title", title); put("model", model)
                    put("created_at", now); put("updated_at", now)
                })
            } else {
                db.update("conversations", ContentValues().apply {
                    put("title", title); put("model", model); put("updated_at", now)
                }, "id=?", arrayOf(conversationId))
            }
            for (i in 0 until messages.length()) {
                val item = messages.optJSONObject(i) ?: continue
                val content = jsonValueAsString(item.opt("content"))
                db.insertOrThrow("messages", null, ContentValues().apply {
                    put("conversation_id", conversationId)
                    put("role", item.optString("role", "user"))
                    put("content", content)
                    putNullable("thinking", item.opt("thinking"))
                    putNullable("image", item.opt("image"))
                    putNullable("tool_calls", item.opt("tool_calls"))
                    putNullable("stats", item.opt("stats"))
                    put("created_at", now)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return JSONObject().put("saved", messages.length())
    }

    fun list(): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(
            """SELECT c.id,c.title,c.model,c.created_at,c.updated_at,
               (SELECT COUNT(*) FROM messages m WHERE m.conversation_id=c.id) AS message_count
               FROM conversations c ORDER BY c.updated_at DESC LIMIT 200""".trimIndent(), null
        ).use { cursor ->
            while (cursor.moveToNext()) result.put(JSONObject()
                .put("id", cursor.getString(0))
                .put("title", cursor.getString(1))
                .put("model", cursor.getString(2))
                .put("created_at", cursor.getString(3))
                .put("updated_at", cursor.getString(4))
                .put("message_count", cursor.getInt(5)))
        }
        return result
    }

    fun get(id: String): JSONObject {
        require(id.isNotBlank()) { "chat/get: id is required" }
        val db = readableDatabase
        val conversation = db.query(
            "conversations", arrayOf("id", "title", "model", "created_at", "updated_at"),
            "id=?", arrayOf(id), null, null, null
        ).use { cursor ->
            require(cursor.moveToFirst()) { "chat/get: conversation not found" }
            JSONObject()
                .put("id", cursor.getString(0))
                .put("title", cursor.getString(1))
                .put("model", cursor.getString(2))
                .put("created_at", cursor.getString(3))
                .put("updated_at", cursor.getString(4))
        }
        val messages = JSONArray()
        db.query(
            "messages", arrayOf("id", "role", "content", "thinking", "image", "tool_calls", "stats", "created_at"),
            "conversation_id=?", arrayOf(id), null, null, "id ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val item = JSONObject()
                    .put("id", cursor.getLong(0))
                    .put("role", cursor.getString(1))
                    .put("content", cursor.getString(2))
                for (i in 3..7) {
                    if (!cursor.isNull(i)) item.put(arrayOf("thinking", "image", "tool_calls", "stats", "created_at")[i - 3], cursor.getString(i))
                }
                messages.put(item)
            }
        }
        return JSONObject().put("conversation", conversation).put("messages", messages)
    }

    private fun ContentValues.putNullable(key: String, value: Any?) {
        if (value == null || value == JSONObject.NULL) putNull(key) else put(key, jsonValueAsString(value))
    }

    private fun jsonValueAsString(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        else -> value.toString()
    }

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
}
