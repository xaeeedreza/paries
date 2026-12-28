package com.paries.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.sqrt

data class MemoryEntry(
    val id: Long,
    val key: String,
    val value: String,
    val category: String,
    val importance: Int,
    val createdMs: Long,
    val accessCount: Int,
    val hasEmbedding: Boolean
)

/**
 * 3-Tier Technical AI Memory Engine + Proactive Habit Predictor:
 * - Tier 1: Short-Term Working Memory (rolling 24-turn ring buffer in RAM)
 * - Tier 2: Persistent Long-Term Memory (SQLite surviving restarts/updates)
 * - Tier 3: Semantic Vector Recall (gemini-embedding-2 cosine similarity + offline Persian/Unicode TF-IDF fallback)
 * - Bonus: Proactive Habit Predictor (learns recurring tools/topics by hour of day)
 */
class MemoryEngine(context: Context) : SQLiteOpenHelper(context.applicationContext, "paries_memory_v5.db", null, 1) {

    private val shortTerm = ArrayDeque<Triple<String, String, Long>>() // role, text, tsMs
    private val maxShortTerm = 24

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mkey TEXT UNIQUE,
                mval TEXT NOT NULL,
                category TEXT NOT NULL,
                importance INTEGER DEFAULT 5,
                embedding TEXT DEFAULT '',
                created_ms INTEGER NOT NULL,
                access_count INTEGER DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                ts_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS habits (
                hour_of_day INTEGER NOT NULL,
                action_name TEXT NOT NULL,
                hit_count INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY (hour_of_day, action_name)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    // ---------------- Tier 1: Short-Term Working Memory ----------------
    @Synchronized
    fun recordTurn(role: String, text: String) {
        val clean = text.trim().take(1200)
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        if (shortTerm.size >= maxShortTerm) shortTerm.removeFirst()
        shortTerm.addLast(Triple(role, clean, now))
        try {
            val cv = ContentValues().apply {
                put("role", role)
                put("content", clean)
                put("ts_ms", now)
            }
            writableDatabase.insert("conversations", null, cv)
            writableDatabase.execSQL("DELETE FROM conversations WHERE id NOT IN (SELECT id FROM conversations ORDER BY id DESC LIMIT 200)")
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun getShortTermSummary(limit: Int = 6): String {
        return shortTerm.takeLast(limit).joinToString("\n") { (r, t, _) ->
            "${if (r == "user") "U" else "A"}: ${t.take(180)}"
        }
    }

    // ---------------- Tier 2 & 3: Long-Term + Semantic Vector Memory ----------------
    fun saveMemory(
        key: String,
        value: String,
        category: String = "fact",
        importance: Int = 6,
        embeddingJson: String = ""
    ): Boolean {
        val k = key.trim().ifBlank { "mem_${System.currentTimeMillis()}" }
        val v = value.trim()
        if (v.isEmpty()) return false
        return try {
            val cv = ContentValues().apply {
                put("mkey", k)
                put("mval", v)
                put("category", category.ifBlank { "fact" })
                put("importance", importance.coerceIn(1, 10))
                if (embeddingJson.isNotBlank()) put("embedding", embeddingJson)
                put("created_ms", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun updateEmbedding(key: String, vector: FloatArray) {
        try {
            val arr = JSONArray()
            vector.forEach { arr.put(it.toDouble()) }
            val cv = ContentValues().apply { put("embedding", arr.toString()) }
            writableDatabase.update("memories", cv, "mkey = ?", arrayOf(key))
        } catch (_: Throwable) {}
    }

    fun deleteMemory(key: String): Boolean {
        return try {
            writableDatabase.delete("memories", "mkey = ?", arrayOf(key)) > 0
        } catch (_: Throwable) { false }
    }

    fun clearAllMemories() {
        try {
            writableDatabase.delete("memories", null, null)
            writableDatabase.delete("conversations", null, null)
            synchronized(this) { shortTerm.clear() }
        } catch (_: Throwable) {}
    }

    fun listMemories(limit: Int = 50): List<MemoryEntry> {
        val out = mutableListOf<MemoryEntry>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, mkey, mval, category, importance, created_ms, access_count, LENGTH(embedding) FROM memories ORDER BY importance DESC, created_ms DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        MemoryEntry(
                            id = c.getLong(0),
                            key = c.getString(1),
                            value = c.getString(2),
                            category = c.getString(3),
                            importance = c.getInt(4),
                            createdMs = c.getLong(5),
                            accessCount = c.getInt(6),
                            hasEmbedding = c.getInt(7) > 10
                        )
                    )
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    /** Hybrid semantic recall: cosine similarity over Gemini embeddings when available, else Unicode/Persian lexical TF-IDF overlap. */
    fun recall(query: String, queryVec: FloatArray? = null, topK: Int = 8): List<MemoryEntry> {
        val scored = mutableListOf<Pair<Double, MemoryEntry>>()
        val qTokens = tokenize(query)
        try {
            readableDatabase.rawQuery(
                "SELECT id, mkey, mval, category, importance, created_ms, access_count, embedding FROM memories ORDER BY created_ms DESC LIMIT 200",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val entry = MemoryEntry(
                        id = c.getLong(0),
                        key = c.getString(1),
                        value = c.getString(2),
                        category = c.getString(3),
                        importance = c.getInt(4),
                        createdMs = c.getLong(5),
                        accessCount = c.getInt(6),
                        hasEmbedding = c.getString(7).orEmpty().length > 10
                    )
                    val embStr = c.getString(7).orEmpty()
                    val vecScore = if (queryVec != null && embStr.length > 10) {
                        cosine(queryVec, parseVec(embStr))
                    } else 0.0
                    val lexScore = if (qTokens.isEmpty()) 0.0 else {
                        val dTokens = tokenize("${entry.key} ${entry.value} ${entry.category}")
                        if (dTokens.isEmpty()) 0.0
                        else qTokens.intersect(dTokens).size.toDouble() / sqrt(qTokens.size.toDouble() * dTokens.size.toDouble())
                    }
                    val total = vecScore * 2.0 + lexScore + (entry.importance / 20.0)
                    scored.add(total to entry)
                }
            }
        } catch (_: Throwable) {}
        return scored.sortedByDescending { it.first }.take(topK).map { it.second }
    }

    fun buildPromptContext(query: String = ""): String {
        val top = if (query.isBlank()) listMemories(8) else recall(query, null, 8)
        val recent = getShortTermSummary(5)
        val habit = suggestForNow()
        return buildString {
            if (top.isNotEmpty()) {
                append("[3-TIER AI MEMORY — LONG-TERM & SEMANTIC]\n")
                top.forEach { append("- [${it.category}] ${it.key}: ${it.value.take(180)}\n") }
            }
            if (recent.isNotBlank()) {
                append("[RECENT WORKING MEMORY]\n$recent\n")
            }
            if (habit.isNotEmpty()) {
                append("[PROACTIVE HABIT HINTS FOR THIS HOUR]\n${habit.joinToString(", ")}\n")
            }
        }.trim()
    }

    // ---------------- Proactive Habit Predictor ----------------
    fun recordHabit(actionName: String) {
        if (actionName.isBlank()) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        try {
            writableDatabase.execSQL(
                "INSERT INTO habits(hour_of_day, action_name, hit_count) VALUES (?, ?, 1) ON CONFLICT(hour_of_day, action_name) DO UPDATE SET hit_count = hit_count + 1",
                arrayOf(hour, actionName)
            )
        } catch (_: Throwable) {}
    }

    fun suggestForNow(limit: Int = 3): List<String> {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val out = mutableListOf<String>()
        try {
            readableDatabase.rawQuery(
                "SELECT action_name FROM habits WHERE ABS(hour_of_day - ?) <= 1 OR ABS(hour_of_day - ?) >= 23 GROUP BY action_name ORDER BY SUM(hit_count) DESC LIMIT ?",
                arrayOf(hour.toString(), hour.toString(), limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
        } catch (_: Throwable) {}
        return out
    }

    fun statsJson(): JSONObject {
        var memCount = 0
        var embCount = 0
        var turnCount = 0
        try {
            readableDatabase.rawQuery("SELECT COUNT(*), SUM(CASE WHEN LENGTH(embedding) > 10 THEN 1 ELSE 0 END) FROM memories", null).use {
                if (it.moveToFirst()) { memCount = it.getInt(0); embCount = it.getInt(1) }
            }
            readableDatabase.rawQuery("SELECT COUNT(*) FROM conversations", null).use {
                if (it.moveToFirst()) turnCount = it.getInt(0)
            }
        } catch (_: Throwable) {}
        return JSONObject()
            .put("short_term_turns", shortTerm.size)
            .put("long_term_memories", memCount)
            .put("vector_embedded_count", embCount)
            .put("conversation_history_rows", turnCount)
    }

    private fun tokenize(s: String): Set<String> =
        Regex("[\\p{L}\\p{N}]{2,}").findAll(s.lowercase()).map { it.value }.toSet()

    private fun parseVec(raw: String): FloatArray {
        return try {
            val arr = JSONArray(raw)
            FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
        } catch (_: Throwable) { FloatArray(0) }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        if (a.isEmpty() || a.size != b.size) return 0.0
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom == 0.0) 0.0 else dot / denom
    }
}
