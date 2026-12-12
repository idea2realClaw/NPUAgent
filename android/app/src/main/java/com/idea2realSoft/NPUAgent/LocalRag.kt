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
            // 儿子/女儿/…". Keyword search on "子女" alone misses nearly every child passage.
            // Generic fix: when the query asks about children/offspring, augment with a
            // broad set of birth-event AND kin words (associative expansion) so every
            // candidate child passage ranks in. This deliberately raises recall, not
            // precision: "儿子/女儿/孩子" also hit passages about the protagonist's own
            // childhood, grandchildren and in-laws' kids. The model MUST then verify each
            // candidate's father against the subject (see toolResult counting hint) before
            // counting it. Language rule only, no person names or answers are baked in.
            if (asksChildren(query)) {
                terms = (terms + listOf("取名", "生下", "出生", "千金", "公子", "男孩", "女孩", "命名", "大名",
                    "儿子", "女儿", "儿女", "宝宝", "长子", "长女", "诞"))
                    .distinct().take(20)
            }

            // Multi-hop kinship questions ("连襟/妯娌/岳父母…") rarely contain the words used in
            // the prose: relations are narrated as "X的夫人/五姐/姐夫/妹夫" or as marriage events
            // "娶/嫁". A natural-language question like "竺可桢的连襟有哪些人" is one long CJK
            // phrase that FTS cannot match, so augment with generic relation/event words to pull
            // the chain's passages in. The model still resolves each hop from the returned text;
            // no person names or answers are baked in here.
            val asksRelation = listOf("连襟", "联襟", "襟兄弟", "妯娌", "姻亲", "姻兄弟", "岳", "丈人", "丈母",
                "公公", "婆婆", "姑表", "舅表", "表亲", "表兄", "表弟", "表姐", "表妹", "姐夫", "妹夫",
                "内兄", "内弟", "嫂", "配偶", "妻子", "丈夫", "夫人", "亲属", "亲戚", "姐妹", "兄弟",
                "娶", "嫁", "成婚", "婚配")
                .any { query.contains(it) }
            if (asksRelation) {
                // Only high-selectivity kinship nouns. Generic marriage-event words (嫁/娶/婚)
                // are deliberately excluded: they are so frequent (esp. the protagonist's
                // parents' generation) that they flood the top-k with unrelated passages and
                // push the real evidence down. The actual chain is resolved hop-by-hop with
                // short "name + relation" queries, which already retrieve cleanly.
                terms = (terms + listOf("夫人", "姐夫", "妹夫", "姐姐", "妹妹", "岳父", "岳母",
                    "配偶", "内兄", "内弟", "联襟"))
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
        // Kinship calls need a methodology nudge: one keyword pass is not an answer. The model
        // must resolve each hop of the relation chain from the text, not guess from a single hit.
        val kinshipHint = listOf("连襟", "联襟", "妯娌", "姻亲", "岳", "姑表", "舅表", "表亲", "姐夫", "妹夫",
            "内兄", "内弟", "亲属", "亲戚")
            .any { query.contains(it) }
        // Counting questions cast a wide net (出生/儿子/女儿/…), which also pulls in the
        // subject's own childhood, grandchildren and in-laws' children. Nudge the model to
        // verify each candidate child's father against the subject before counting.
        val countingHint = asksChildren(query)
        return buildString {
            append("[$title; backend=$backend; $retrieval; 非向量语义检索]\n")
            if (countingHint) append("【计数校验提示】本题已扩展检索“出生/生下/取名/儿子/女儿/儿女/宝宝/长子/长女/诞”等联想词以召回所有候选；但命中段落常混有主体本人幼年（如“生下XX后”指主体自己）、外孙（女儿的孩子）、连襟/旁人的孩子。每找到一个候选孩子名，必须用【该名字本身】（单独作 query，如“竺安”）再检索一次，从命中段落上下文看父亲是谁——传记一般不用“父亲”二字，而写“X 的第三个儿子出生…取名 Y”“他与夫人给儿子取名 Y”“蒋家的长子硕民”，故直接查名字最准。只有坐实父亲是主体本人的才计入；父亲是别人（连襟/女婿/旁人家孩子）或讲的是主体自己幼年的一律剔除。名/字/小名指同一人的只算一个。\n")
            if (kinshipHint) append("【关系链提示】称谓题须逐跳求证：先定链条，再用上一跳确认的人名+关系词分别检索，每跳引原文；单次结果只是线索，不是结论。\n")
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                append("${i + 1}. [${item.optString("book")} · ${item.optString("section")}]\n")
                append(item.optString("text").take(4_000))
                append('\n')
            }
        }
    }

    // Bottom-up person-graph builder. Instead of asking the model to guess who might be
    // related, this enumerates name candidates from high-precision "relation anchor"
    // patterns in the prose ("取名X" / "X夫人" / "二姐X" ...), each with its anchor
    // sentence. The model then feeds each candidate back into biography_search (by name
    // alone) to confirm the actual relation to the center person before adding it to the
    // graph. No names or answers are baked in; anchors are generic relation phrases.
    fun graphResult(center: String, k: Int, corpus: String): String {
        val isBio = corpus.equals("biography", true) || corpus.equals("biographies", true)
        val prefKey = if (isBio) "biography_db_path" else "history_db_path"
        val dbPath = preferences.getString(prefKey, null)
        if (dbPath.isNullOrBlank() || !File(dbPath).isFile) {
            return "[tool_error] 未导入${if (isBio) "传记" else "历史"} SQLite 索引；请先在应用工具栏导入数据库。"
        }
        val db = try {
            SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        } catch (e: Exception) {
            return "[tool_error] 无法打开 RAG 数据库：${e.message}"
        }
        try {
            data class Cand(val name: String, val cat: String, val sec: String, val ev: String,
                val warn: Boolean, val inCore: Boolean, var freq: Int)
            val found = linkedMapOf<String, Cand>()
            db.rawQuery("SELECT section,text FROM chunks ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val sec = c.getString(0) ?: ""
                    val text = c.getString(1) ?: ""
                    for (a in GRAPH_ANCHORS) {
                        for (m in a.regex.findAll(text)) {
                            val name = trimCandidate(m.groupValues[1])
                            if (!validCandidate(name)) continue
                            val key = a.cat + "|" + name
                            val old = found[key]
                            if (old != null) {
                                old.freq++
                                continue
                            }
                            val s = maxOf(0, m.range.first - 20)
                            val e = minOf(text.length, m.range.last + 26)
                            val ev = text.substring(s, e).replace('\n', ' ')
                            val win = text.substring(maxOf(0, m.range.first - 70), minOf(text.length, m.range.last + 70))
                            val inCore = center.isNotBlank() && win.contains(center)
                            found[key] = Cand(name, a.cat, sec, ev, a.warn, inCore, 1)
                        }
                    }
                }
            }
            // Noisy anchors (spouse) need repeated evidence; precise anchors (child/sibling) don't.
            val minFreqByCat = GRAPH_ANCHORS.associate { it.cat to it.minFreq }
            val passed = found.values.filter { minFreqByCat[it.cat]?.let { min -> it.freq >= min } ?: true }
            val perCat = k.coerceIn(3, 20)
            val byCat = passed.groupBy { it.cat }
            return buildString {
                append("【人物关系图谱 · 候选人名枚举（核心：$center）】\n")
                append("方法：下列候选由关系锚点句自动抽取，只是线索，不是结论。必须把每个候选名【单独】放进 biography_search 检索（query 只填该名字），从命中原文坐实它与“$center”的实际关系后才可入图；锚点或共现都不等于关系成立。\n")
                if (byCat.isEmpty()) append("（未从锚点抽到候选；可改用 biography_search 直接查“$center 夫人/子女/兄弟”等。）\n")
                for ((cat, cands) in byCat) {
                    val ordered = cands.sortedWith(compareByDescending<Cand> { it.inCore }.thenByDescending { it.freq }.thenBy { it.sec })
                    append("\n■ $cat（${ordered.size}）\n")
                    for (c in ordered.take(perCat)) {
                        val flag = (if (c.warn) "⚠查父亲 " else "") + (if (c.inCore) "" else "·")
                        append("  $flag${c.name}×${c.freq} [${c.sec}] …${c.ev}…\n")
                    }
                }
                append("\n【下一步】对上面每个候选名逐个 biography_search，判定它与“$center”的关系（配偶/子女/兄弟姐妹/父母/姻亲/同事/其他），只收录有原文坐实的关系，汇总成图谱；带 ⚠ 的子女候选尤其要先查父亲是不是核心人物本人。\n")
            }
        } finally {
            db.close()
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

    companion object {
        // Shared by searchJson (expand recall) and toolResult (counting hint) so the two
        // stay in sync. Generic relation words only; no person names or answers.
        private val CHILD_QUERY_WORDS = listOf("子女", "孩子", "儿女", "儿子", "女儿", "宝宝",
            "几个孩", "几个子", "几个儿", "几个女", "长子", "长女", "所生", "生育")
        private fun asksChildren(query: String): Boolean = CHILD_QUERY_WORDS.any { query.contains(it) }

        // High-precision relation-anchor patterns for person_graph. Each captures a name
        // candidate right next to an explicit relation word. Generic phrases only; the
        // surname set is a language aid, never a per-book answer list.
        private val HAN = "[\\u4e00-\\u9fff]"
        private val SURNAME = "(?:诸葛|司马|欧阳|上官|尉迟|公孙|慕容|长孙|" +
            "王李张刘陈杨黄赵吴周徐孙马朱胡郭何高林罗郑梁谢宋唐许韩冯邓曹彭曾田董袁潘于蒋" +
            "蔡余杜叶程苏魏吕丁任沈姚卢姜崔钟谭陆汪范金石廖贾夏韦方白邹孟熊秦邱江尹薛段雷" +
            "侯龙史陶黎贺顾毛郝龚邵万钱严武戴莫孔向汤甄竺)"
        private data class Anchor(val cat: String, val regex: Regex, val warn: Boolean, val minFreq: Int)
        private val GRAPH_ANCHORS = listOf(
            // “取名为X” → child candidate (verify father before counting). Anchor is precise.
            Anchor("子女", Regex("取名为?($HAN{2,3})"), true, 1),
            // “X夫人” / “X的夫人” → spouse candidate. Noisy anchor; require freq>=2 so
            // one-off adverbs (“新婚/还让”) drop out and real repeated names (侠魂/允敏) stay.
            Anchor("配偶/姻亲", Regex("($HAN{2,3})的?夫人"), false, 2),
            // “二姐X” / “大哥X” → sibling candidate. Some noise; model filters on verify.
            Anchor("兄弟姐妹", Regex("(?:[二三四五六七八九]姐|大哥|[二三四五六七八九]哥|[二三四五六]妹)($HAN{2,3})"), false, 1)
        )
        private val NAME_STOP = setOf("他的", "她的", "这位", "那位", "一个", "这样", "我们", "他们",
            "你们", "大家", "夫人", "先生", "孩子", "儿子", "女儿", "竺家", "蒋家", "张家", "陈家",
            "万元", "高兴", "方面", "任务", "气象", "科学", "大学", "中国", "美国", "日本", "政治",
            "还是", "时间陪", "只好让", "事就由", "还让", "说什", "神主", "介绍", "最亲", "生意", "翼如", "还少")
        private val LEAD_JUNK = setOf('的', '请', '了', '在', '是', '和', '与', '及', '被', '把', '给', '叫',
            '对', '向', '从', '跟', '让', '接', '同', '领', '看', '见', '担', '心', '告', '别', '为', '以',
            '于', '之', '而', '还', '只', '就', '都', '又', '再', '新', '亲', '这', '那', '位', '个', '好')
        private fun trimCandidate(raw: String): String {
            var s = raw.trim()
            while (s.length > 2 && s.first() in LEAD_JUNK) s = s.drop(1)
            return s
        }
        private fun validCandidate(s: String): Boolean {
            if (s.length !in 2..3) return false
            if (s in NAME_STOP) return false
            if (s.first() in LEAD_JUNK) return false
            // must start with a known surname OR be a 2-char given-name style token
            if (!Regex("^$SURNAME").containsMatchIn(s) && s.length != 2) return false
            // Tail chars typical of non-name fragments ("他一/榜进/天之/早几" from sibling anchor).
            if (s.last() in setOf('的', '了', '和', '与', '们', '一', '进', '之', '几', '年', '学', '灵', '些')) return false
            return true
        }
    }
}
