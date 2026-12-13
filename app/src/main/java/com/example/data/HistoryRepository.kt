package com.example.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SourceReference
import com.example.math.SubjectCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ultra-lightweight SQLite persistence for solved history using the built-in
 * Android [SQLiteOpenHelper] (0 KB extra dependency overhead vs Room/KSP).
 * Preserves DB_NAME across the MathPilot -> QuizPilot upgrade and performs
 * non-destructive schema migration in [HistoryDbHelper.onUpgrade].
 */
class HistoryRepository(context: Context) {

    private val dbHelper = HistoryDbHelper(context.applicationContext)
    private val changeVersion = MutableStateFlow(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeHistory(queryFlow: Flow<String>): Flow<List<HistoryEntry>> {
        return kotlinx.coroutines.flow.combine(changeVersion, queryFlow) { _, query -> query }
            .flatMapLatest { query ->
                flow {
                    emit(queryEntries(query))
                }
            }
            .flowOn(Dispatchers.IO)
    }

    suspend fun saveSolution(result: MathSolveResult.Success): Long = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        val stepsJson = JSONArray(result.steps).toString()
        val sourcesJson = serializeSources(result.sources)
        val values = ContentValues().apply {
            put(COL_QUESTION, result.rawInput)
            put(COL_INTERPRETED, result.interpretedExpression)
            put(COL_ANSWER, result.answer)
            put(COL_EXACT_FRACTION, result.exactFraction)
            put(COL_STEPS_JSON, stepsJson)
            put(COL_CONFIDENCE, result.confidence)
            put(COL_SOURCE, result.source.name)
            put(COL_CREATED_AT, System.currentTimeMillis())
            put(COL_SUBJECT, result.subject.name)
            put(COL_QUESTION_TYPE, result.questionType.name)
            put(COL_EXPLANATION, result.explanation)
            put(COL_SOURCES_JSON, sourcesJson)
            put(COL_IS_UNCERTAIN, if (result.isUncertain) 1 else 0)
        }
        val rowId = db.insert(TABLE_NAME, null, values)
        // Keep storage compact on low-end devices (retain most recent 300 entries)
        db.execSQL(
            "DELETE FROM $TABLE_NAME WHERE $COL_ID NOT IN " +
                "(SELECT $COL_ID FROM $TABLE_NAME ORDER BY $COL_CREATED_AT DESC LIMIT 300)"
        )
        changeVersion.value += 1
        rowId
    }

    suspend fun deleteEntry(id: Long) = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete(TABLE_NAME, "$COL_ID = ?", arrayOf(id.toString()))
        changeVersion.value += 1
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete(TABLE_NAME, null, null)
        changeVersion.value += 1
    }

    private fun queryEntries(query: String): List<HistoryEntry> {
        val db = dbHelper.readableDatabase
        val trimmed = query.trim()
        val selection: String?
        val args: Array<String>?
        if (trimmed.isEmpty()) {
            selection = null
            args = null
        } else {
            selection = "$COL_QUESTION LIKE ? OR $COL_INTERPRETED LIKE ? OR $COL_ANSWER LIKE ? OR $COL_SUBJECT LIKE ?"
            val like = "%$trimmed%"
            args = arrayOf(like, like, like, like)
        }

        val list = mutableListOf<HistoryEntry>()
        db.query(
            TABLE_NAME,
            null,
            selection,
            args,
            null,
            null,
            "$COL_CREATED_AT DESC"
        ).use { cursor ->
            val idxId = cursor.getColumnIndexOrThrow(COL_ID)
            val idxQ = cursor.getColumnIndexOrThrow(COL_QUESTION)
            val idxInt = cursor.getColumnIndexOrThrow(COL_INTERPRETED)
            val idxAns = cursor.getColumnIndexOrThrow(COL_ANSWER)
            val idxFrac = cursor.getColumnIndexOrThrow(COL_EXACT_FRACTION)
            val idxSteps = cursor.getColumnIndexOrThrow(COL_STEPS_JSON)
            val idxConf = cursor.getColumnIndexOrThrow(COL_CONFIDENCE)
            val idxSrc = cursor.getColumnIndexOrThrow(COL_SOURCE)
            val idxCreated = cursor.getColumnIndexOrThrow(COL_CREATED_AT)
            val idxSubject = cursor.getColumnIndex(COL_SUBJECT)
            val idxType = cursor.getColumnIndex(COL_QUESTION_TYPE)
            val idxExp = cursor.getColumnIndex(COL_EXPLANATION)
            val idxSources = cursor.getColumnIndex(COL_SOURCES_JSON)
            val idxUncertain = cursor.getColumnIndex(COL_IS_UNCERTAIN)

            while (cursor.moveToNext()) {
                val stepsRaw = cursor.getString(idxSteps) ?: "[]"
                val steps = parseStepsJson(stepsRaw)
                val conf = if (cursor.isNull(idxConf)) null else cursor.getFloat(idxConf)
                val srcStr = cursor.getString(idxSrc) ?: ProblemSource.MANUAL.name
                val source = runCatching { ProblemSource.valueOf(srcStr) }.getOrDefault(ProblemSource.MANUAL)

                val subjStr = if (idxSubject >= 0) cursor.getString(idxSubject) else null
                val subject = subjStr?.let { runCatching { SubjectCategory.valueOf(it) }.getOrNull() }
                    ?: SubjectCategory.MATHEMATICS

                val typeStr = if (idxType >= 0) cursor.getString(idxType) else null
                val questionType = typeStr?.let { runCatching { QuestionType.valueOf(it) }.getOrNull() }
                    ?: QuestionType.NUMERICAL

                val explanation = if (idxExp >= 0) cursor.getString(idxExp) else null
                val sourcesJson = if (idxSources >= 0) cursor.getString(idxSources) else null
                val sources = parseSourcesJson(sourcesJson)
                val isUncertain = idxUncertain >= 0 && cursor.getInt(idxUncertain) == 1

                list.add(
                    HistoryEntry(
                        id = cursor.getLong(idxId),
                        question = cursor.getString(idxQ) ?: "",
                        interpretedExpression = cursor.getString(idxInt) ?: "",
                        answer = cursor.getString(idxAns) ?: "",
                        exactFraction = cursor.getString(idxFrac),
                        steps = steps,
                        confidence = conf,
                        source = source,
                        createdAtMillis = cursor.getLong(idxCreated),
                        subject = subject,
                        questionType = questionType,
                        explanation = explanation,
                        sources = sources,
                        isUncertain = isUncertain
                    )
                )
            }
        }
        return list
    }

    private fun parseStepsJson(raw: String): List<String> {
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { idx -> arr.optString(idx) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun serializeSources(sources: List<SourceReference>): String {
        val arr = JSONArray()
        for (src in sources) {
            arr.put(
                JSONObject().apply {
                    put("title", src.title)
                    put("url", src.url)
                    put("publisher", src.publisher)
                    put("licenseNote", src.licenseNote)
                }
            )
        }
        return arr.toString()
    }

    private fun parseSourcesJson(raw: String?): List<SourceReference> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { idx ->
                val o = arr.getJSONObject(idx)
                SourceReference(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    publisher = o.optString("publisher"),
                    licenseNote = o.optString("licenseNote")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private class HistoryDbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_NAME (
                    $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                    $COL_QUESTION TEXT NOT NULL,
                    $COL_INTERPRETED TEXT NOT NULL,
                    $COL_ANSWER TEXT NOT NULL,
                    $COL_EXACT_FRACTION TEXT,
                    $COL_STEPS_JSON TEXT NOT NULL,
                    $COL_CONFIDENCE REAL,
                    $COL_SOURCE TEXT NOT NULL,
                    $COL_CREATED_AT INTEGER NOT NULL,
                    $COL_SUBJECT TEXT NOT NULL DEFAULT 'MATHEMATICS',
                    $COL_QUESTION_TYPE TEXT NOT NULL DEFAULT 'NUMERICAL',
                    $COL_EXPLANATION TEXT,
                    $COL_SOURCES_JSON TEXT,
                    $COL_IS_UNCERTAIN INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_history_created ON $TABLE_NAME($COL_CREATED_AT DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Non-destructive upgrade: preserve all existing MathPilot calculations
            if (oldVersion < 2) {
                runCatching { db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COL_SUBJECT TEXT NOT NULL DEFAULT 'MATHEMATICS'") }
                runCatching { db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COL_QUESTION_TYPE TEXT NOT NULL DEFAULT 'NUMERICAL'") }
                runCatching { db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COL_EXPLANATION TEXT") }
                runCatching { db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COL_SOURCES_JSON TEXT") }
                runCatching { db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COL_IS_UNCERTAIN INTEGER NOT NULL DEFAULT 0") }
            }
        }
    }

    companion object {
        private const val DB_NAME = "mathpilot_history.db"
        private const val DB_VERSION = 2
        private const val TABLE_NAME = "calculations"
        private const val COL_ID = "_id"
        private const val COL_QUESTION = "question"
        private const val COL_INTERPRETED = "interpreted_expression"
        private const val COL_ANSWER = "answer"
        private const val COL_EXACT_FRACTION = "exact_fraction"
        private const val COL_STEPS_JSON = "steps_json"
        private const val COL_CONFIDENCE = "confidence"
        private const val COL_SOURCE = "source"
        private const val COL_CREATED_AT = "created_at"
        private const val COL_SUBJECT = "subject"
        private const val COL_QUESTION_TYPE = "question_type"
        private const val COL_EXPLANATION = "explanation"
        private const val COL_SOURCES_JSON = "sources_json"
        private const val COL_IS_UNCERTAIN = "is_uncertain"
    }
}
