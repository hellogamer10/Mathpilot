package com.example.knowledge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ApiUsageSnapshot(
    val requestsMade: Int = 0,
    val cachedReused: Int = 0,
    val preventedByDedup: Int = 0,
    val errorsAndRetries: Int = 0,
    val lastRequestTimestampMillis: Long = 0L,
    val requestsByProvider: Map<String, Int> = emptyMap()
)

/**
 * Lightweight persistent tracker for QuizPilot API efficiency & deduplication metrics.
 * Backed by SharedPreferences so stats survive app restarts with negligible RAM on 2 GB devices.
 */
object ApiUsageTracker {

    private const val PREFS_NAME = "quizpilot_api_usage"
    private const val KEY_REQUESTS = "requests_made"
    private const val KEY_CACHED = "cached_reused"
    private const val KEY_DEDUP = "dedup_prevented"
    private const val KEY_ERRORS = "errors_retries"
    private const val KEY_LAST_TS = "last_request_ts"
    private const val KEY_BY_PROVIDER = "by_provider_json"

    @Volatile
    private var appContext: Context? = null

    private val requestsMade = AtomicInteger(0)
    private val cachedReused = AtomicInteger(0)
    private val preventedByDedup = AtomicInteger(0)
    private val errorsAndRetries = AtomicInteger(0)
    private val lastRequestTs = AtomicLong(0L)
    private val byProvider = ConcurrentHashMap<String, Int>()

    private val _snapshot = MutableStateFlow(ApiUsageSnapshot())
    val snapshot: StateFlow<ApiUsageSnapshot> = _snapshot.asStateFlow()

    fun attach(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        requestsMade.set(prefs.getInt(KEY_REQUESTS, 0))
        cachedReused.set(prefs.getInt(KEY_CACHED, 0))
        preventedByDedup.set(prefs.getInt(KEY_DEDUP, 0))
        errorsAndRetries.set(prefs.getInt(KEY_ERRORS, 0))
        lastRequestTs.set(prefs.getLong(KEY_LAST_TS, 0L))
        byProvider.clear()
        val rawJson = prefs.getString(KEY_BY_PROVIDER, null)
        if (!rawJson.isNullOrBlank()) {
            runCatching {
                val obj = JSONObject(rawJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    byProvider[k] = obj.optInt(k, 0)
                }
            }
        }
        publish()
    }

    fun recordRequest(providerName: String) {
        val cleanProvider = providerName.trim().ifEmpty { "Unknown" }
        requestsMade.incrementAndGet()
        lastRequestTs.set(System.currentTimeMillis())
        byProvider.compute(cleanProvider) { _, prev -> (prev ?: 0) + 1 }
        publishAndPersist()
    }

    fun recordCachedReuse() {
        cachedReused.incrementAndGet()
        publishAndPersist()
    }

    fun recordDedupPrevented() {
        preventedByDedup.incrementAndGet()
        publishAndPersist()
    }

    fun recordErrorOrRetry() {
        errorsAndRetries.incrementAndGet()
        publishAndPersist()
    }

    fun reset() {
        requestsMade.set(0)
        cachedReused.set(0)
        preventedByDedup.set(0)
        errorsAndRetries.set(0)
        lastRequestTs.set(0L)
        byProvider.clear()
        publishAndPersist()
    }

    fun current(): ApiUsageSnapshot = _snapshot.value

    private fun publish() {
        _snapshot.value = ApiUsageSnapshot(
            requestsMade = requestsMade.get(),
            cachedReused = cachedReused.get(),
            preventedByDedup = preventedByDedup.get(),
            errorsAndRetries = errorsAndRetries.get(),
            lastRequestTimestampMillis = lastRequestTs.get(),
            requestsByProvider = byProvider.toSortedMap()
        )
    }

    private fun publishAndPersist() {
        publish()
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        val json = JSONObject()
        byProvider.forEach { (k, v) -> json.put(k, v) }
        prefs.edit()
            .putInt(KEY_REQUESTS, requestsMade.get())
            .putInt(KEY_CACHED, cachedReused.get())
            .putInt(KEY_DEDUP, preventedByDedup.get())
            .putInt(KEY_ERRORS, errorsAndRetries.get())
            .putLong(KEY_LAST_TS, lastRequestTs.get())
            .putString(KEY_BY_PROVIDER, json.toString())
            .apply()
    }
}
