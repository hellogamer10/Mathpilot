package com.example.knowledge

import android.util.LruCache
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SourceReference
import com.example.math.SubjectCategory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Zero-API-key, optional Wikimedia/Wikipedia lookup client using Android built-in
 * [HttpURLConnection] + [org.json.JSONObject] (0 KB extra HTTP/serialization dependency overhead).
 *
 * Privacy guarantees:
 * - Strictly skipped whenever Offline-Only Mode is enabled.
 * - Never uploads screenshots, images, or device identifiers.
 * - Sends only sanitized text question keywords to public Wikipedia/Wikidata endpoints.
 */
internal object OnlineKnowledgeClient {

    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 3000
    private const val USER_AGENT = "QuizPilot-Android/2.0 (Educational Quiz Solver)"

    private data class WikiSummary(
        val title: String,
        val extract: String,
        val pageUrl: String,
        val description: String
    )

    private val cache = LruCache<String, WikiSummary>(25)

    fun lookupQuestion(
        rawInput: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?,
        offlineOnlyMode: Boolean
    ): MathSolveResult.Success? {
        if (offlineOnlyMode) return null
        val query = buildSearchQuery(classified.cleanedQuestion)
        if (query.length < 3) return null

        val summary = fetchWikipediaSummary(query) ?: return null
        if (summary.extract.isBlank()) return null

        // If MCQ options exist, score each option against Wikipedia extract + title + description
        val haystack = "${summary.title} ${summary.description} ${summary.extract}".lowercase()
        val matchedOption = if (classified.options.isNotEmpty()) {
            classified.options.maxByOrNull { opt ->
                scoreOptionMatch(opt.text.lowercase(), haystack)
            }?.takeIf { scoreOptionMatch(it.text.lowercase(), haystack) >= 10 }
        } else null

        val firstSentence = extractConciseAnswer(summary.extract, classified)
        val answer = matchedOption?.let { "${it.label}) ${it.text}" } ?: firstSentence
        val uncertain = matchedOption == null && classified.options.isNotEmpty() || classified.isTimeSensitive
        val note = buildString {
            if (classified.isTimeSensitive) {
                append("Time-sensitive topic: check the cited Wikipedia page for the latest update.")
            } else if (uncertain) {
                append("Could not conclusively match one multiple-choice option; showing encyclopedia summary.")
            }
        }.ifEmpty { null }

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            answer = answer,
            steps = listOf(
                "Subject: ${classified.subject.displayName} • Type: ${classified.questionType.displayName}",
                "Searched Wikipedia for \"$query\"",
                "Matched article: ${summary.title}"
            ),
            confidence = confidence,
            source = source,
            subject = classified.subject,
            questionType = classified.questionType,
            explanation = summary.extract.take(360).trim(),
            sources = listOf(
                SourceReference(
                    title = summary.title,
                    url = summary.pageUrl,
                    publisher = "Wikipedia",
                    licenseNote = "CC BY-SA 4.0 • Public Wikimedia API (no API key)"
                )
            ),
            isUncertain = uncertain,
            verificationNote = note,
            isOnlineResult = true
        )
    }

    internal fun buildSearchQuery(question: String): String {
        var q = question.trim()
            .replace(Regex("""^(?:what is(?: the)?|who is(?: the)?|who was(?: the)?|where is|when did|define|explain|meaning of|which|name the)\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[?_]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (q.length > 90) {
            q = q.take(90).substringBeforeLast(' ').ifEmpty { q.take(90) }
        }
        return q
    }

    private fun fetchWikipediaSummary(query: String): WikiSummary? {
        cache.get(query)?.let { return it }
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&srlimit=1&format=json&utf8=1"
            val searchJson = httpGetJson(searchUrl) ?: return null
            val arr = searchJson.optJSONObject("query")?.optJSONArray("search") ?: return null
            if (arr.length() == 0) return null
            val pageTitle = arr.getJSONObject(0).optString("title").takeIf { it.isNotBlank() } ?: return null

            val titleSlug = URLEncoder.encode(pageTitle.replace(' ', '_'), "UTF-8")
            val summaryUrl = "https://en.wikipedia.org/api/rest_v1/page/summary/$titleSlug"
            val summaryJson = httpGetJson(summaryUrl) ?: return null
            val extract = summaryJson.optString("extract").trim()
            val desc = summaryJson.optString("description").trim()
            val pageUrl = summaryJson.optJSONObject("content_urls")
                ?.optJSONObject("desktop")
                ?.optString("page")
                ?.ifBlank { null }
                ?: "https://en.wikipedia.org/wiki/$titleSlug"

            WikiSummary(pageTitle, extract, pageUrl, desc).also {
                cache.put(query, it)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetJson(urlStr: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(body)
        } finally {
            conn?.disconnect()
        }
    }

    private fun scoreOptionMatch(optLower: String, haystack: String): Int {
        if (optLower.length < 2) return 0
        if (haystack.contains(optLower)) return 25 + optLower.length
        val words = optLower.split(Regex("""[^a-z0-9]+""")).filter { it.length >= 3 }
        if (words.isEmpty()) return 0
        val matched = words.count { haystack.contains(it) }
        return (matched * 10) / words.size
    }

    private fun extractConciseAnswer(extract: String, classified: ClassifiedQuestion): String {
        val firstSentence = extract.substringBefore(". ").trim().let {
            if (it.endsWith(".")) it else "$it."
        }
        return if (firstSentence.length <= 140) firstSentence else firstSentence.take(137) + "..."
    }
}
