package com.idea2realSoft.NPUAgent

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal class LocalRag(private val context: Context, private val preferences: SharedPreferences) {
    fun searchJson(query: String, requestedK: Int, book: String, corpus: String): String {
        val isBiography = corpus.equals("biography", true) || corpus.equals("biographies", true)
        val prefKey = if (isBiography) "biography_db_path" else "history_db_path"
        val dbPath = preferences.getString(prefKey, null)
        if (dbPath.isNullOrBlank() || !File(dbPath).isFile) {
            return JSONObject()
                .put("ok", false)
                .put("error", if (isBiography) "未导入传记 SQLite 索引；请在应用工具栏导入 Biographies.db。" else "未导入二十四史 SQLite 索引；请在应用工具栏导入 ershisi.db。")
                .put("backend", "android-sqlite-keyword")
                .put("results", JSONArray()).toString()
        }
        if (query.isBlank()) return JSONObject().put("ok", false).put("error", "query is required").put("results", JSONArray()).toString()

        val db = try {
            SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "无法打开 RAG 数据库：${e.message}").put("results", JSONArray()).toString()
        }
        try {
            var terms = query
                .replace(Regex("[，。、；：！？,.!?;:（）()「」“”\\\"'《》]+"), " ")
                .trim().split(Regex("\\s+")).filter { it.length >= 2 }.distinct().take(8)
                .ifEmpty { listOf(query.trim()) }

            // Relation-count questions ("how many children and their names") rarely say
            // the literal word "子女": biographies narrate each birth as "取名/生下/出生/
            // 千金/…". Keyword search on "子女" alone misses nearly every child passage.
            // Generic fix: when the query asks about children/offspring, augment with a
            // fixed set of birth-event words so those passages rank in. Language rule only,
            // no person names or answers are baked in.
            val asksChildren = listOf("子女", "孩子", "儿女", "儿子", "女儿", "几个孩", "几个子", "几个儿", "几个女")
                .any { query.contains(it) }
            if (asksChildren) {
                terms = (terms + listOf("取名", "生下", "出生", "千金", "公子", "男孩", "女孩", "命名", "大名"))
                    .distinct().take(12)
            }

            data class Hit(val id: Long, val book: String, val section: String, val text: String, var matched: Int, var rank: Double)
            val hits = linkedMapOf<Long, Hit>()
            var backend = "android-fts5-keyword"
            try {
                for (term in terms) {
                    val phrase = ftsPhrase(term)
                    val sql = if (book.isBlank()) {
                        "SELECT c.id,c.book,c.section,c.text,bm25(cfts) FROM cfts JOIN chunks c ON c.id=cfts.rowid WHERE cfts MATCH ? ORDER BY bm25(cfts) LIMIT 300"
                    } else {
                        "SELECT c.id,c.book,c.section,c.text,bm25(cfts) FROM cfts JOIN chunks c ON c.id=cfts.rowid WHERE cfts MATCH ? AND c.book=? ORDER BY bm25(cfts) LIMIT 300"
                    }
                    db.rawQuery(sql, if (book.isBlank()) arrayOf(phrase) else arrayOf(phrase, book)).use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(0)
                            val old = hits[id]
                            if (old == null) {
                                hits[id] = Hit(id, cursor.getString(1) ?: "", cursor.getString(2) ?: "", cursor.getString(3) ?: "", 1, cursor.getDouble(4))
                            } else {
                                old.matched++
                                old.rank = minOf(old.rank, cursor.getDouble(4))
                            }
                        }
                    }
                }
            } catch (_: android.database.sqlite.SQLiteException) {
                // Many Android SQLite builds do not include FTS5. Query the ordinary
                // chunks table instead so imported desktop indexes remain usable.
                hits.clear()
                backend = "android-like-keyword"
                for (term in terms) {
                    val escaped = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                    val sql = if (book.isBlank()) {
                        "SELECT id,book,section,text FROM chunks WHERE text LIKE ? ESCAPE char(92) ORDER BY id LIMIT 300"
                    } else {
                        "SELECT id,book,section,text FROM chunks WHERE text LIKE ? ESCAPE char(92) AND book=? ORDER BY id LIMIT 300"
                    }
                    val args = if (book.isBlank()) arrayOf("%$escaped%") else arrayOf("%$escaped%", book)
                    db.rawQuery(sql, args).use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(0)
                            val old = hits[id]
                            if (old == null) {
                                hits[id] = Hit(id, cursor.getString(1) ?: "", cursor.getString(2) ?: "", cursor.getString(3) ?: "", 1, 0.0)
                            } else {
                                old.matched++
                            }
                        }
                    }
                }
            }

            val limit = requestedK.coerceIn(1, 10)
            val result = JSONArray()
            hits.values.sortedWith(compareByDescending<Hit> { it.matched }.thenBy { it.rank }.thenBy { it.id })
                .take(limit).forEach { hit ->
                    result.put(JSONObject()
                        .put("id", hit.id)
                        .put("book", hit.book)
                        .put("section", hit.section)
                        .put("text", hit.text)
                        .put("keyword_hit", true))
                }
            return JSONObject()
                .put("ok", true)
                .put("backend", backend)
                .put("semantic_search", false)
                .put("results", result).toString()
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("backend", "android-sqlite-keyword")
                .put("error", "RAG 全文检索失败：${e.message}").put("results", JSONArray()).toString()
        } finally {
            db.close()
        }
    }

    fun toolResult(query: String, requestedK: Int, book: String, corpus: String): String {
        val response = JSONObject(searchJson(query, requestedK, book, corpus))
        if (!response.optBoolean("ok", false)) return "[tool_error] ${response.optString("error", "RAG unavailable")}"
        val results = response.optJSONArray("results") ?: JSONArray()
        val backend = response.optString("backend", "android-fts5-keyword")
        val retrieval = if (backend == "android-fts5-keyword") "SQLite FTS5 关键词检索" else "SQLite LIKE 关键词兼容检索"
        if (results.length() == 0) return "[${corpus}] 未找到匹配原文。检索为本地 $retrieval，不含向量语义排序。"
        val title = if (corpus.equals("biography", true)) "本地传记关键词检索" else "二十四史关键词检索"
        return buildString {
            append("[$title; backend=$backend; $retrieval; 非向量语义检索]\n")
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                append("${i + 1}. [${item.optString("book")} · ${item.optString("section")}]\n")
                append(item.optString("text").take(4_000))
                append('\n')
            }
        }
    }

    private fun ftsPhrase(term: String): String {
        val clean = term.replace("\"", "")
        val ftsText = if (clean.any { it.code in 0x4e00..0x9fff }) {
            clean.filterNot { it.isWhitespace() || !it.isLetterOrDigit() }
                .map(Char::toString).joinToString(" ")
        } else {
            clean.trim().replace(Regex("\\s+"), " ")
        }
        return "\"$ftsText\""
    }
}
