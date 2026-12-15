package com.example.knowledge

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

data class HttpResponseData(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val errorMessage: String? = null
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

interface HttpTransport {
    fun get(url: String, headers: Map<String, String> = emptyMap(), connectTimeoutMs: Int = 3500, readTimeoutMs: Int = 4500): HttpResponseData
    fun postJson(url: String, jsonBody: String, headers: Map<String, String> = emptyMap(), connectTimeoutMs: Int = 4000, readTimeoutMs: Int = 8000): HttpResponseData
}

/**
 * Lightweight built-in [HttpURLConnection] HTTPS transport with strict HTTPS enforcement,
 * request counting for diagnostics/tests, and clean timeout bounds for 2 GB RAM devices.
 */
object HttpClientGateway {

    private val defaultTransport = UrlConnectionHttpTransport()

    @Volatile
    var testOverrideTransport: HttpTransport? = null

    val networkRequestCounter = AtomicInteger(0)

    fun resetRequestCounter() {
        networkRequestCounter.set(0)
    }

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 3500,
        readTimeoutMs: Int = 4500
    ): HttpResponseData {
        requireHttps(url)
        networkRequestCounter.incrementAndGet()
        val transport = testOverrideTransport ?: defaultTransport
        return transport.get(url, headers, connectTimeoutMs, readTimeoutMs)
    }

    fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 4000,
        readTimeoutMs: Int = 8000
    ): HttpResponseData {
        requireHttps(url)
        networkRequestCounter.incrementAndGet()
        val transport = testOverrideTransport ?: defaultTransport
        return transport.postJson(url, jsonBody, headers, connectTimeoutMs, readTimeoutMs)
    }

    private fun requireHttps(url: String) {
        if (!url.startsWith("https://", ignoreCase = true)) {
            throw SecurityException("QuizPilot allows HTTPS network endpoints only.")
        }
    }

    private class UrlConnectionHttpTransport : HttpTransport {
        override fun get(
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): HttpResponseData {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("User-Agent", "QuizPilot-Android/3.0 (Educational Quiz Solver)")
                    setRequestProperty("Accept", "application/json")
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                readResponse(conn)
            } catch (e: IOException) {
                val msg = e.message ?: "Network I/O failure"
                HttpResponseData(statusCode = 0, body = msg, errorMessage = msg)
            } finally {
                conn?.disconnect()
            }
        }

        override fun postJson(
            url: String,
            jsonBody: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): HttpResponseData {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("User-Agent", "QuizPilot-Android/3.0 (Educational Quiz Solver)")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                conn.outputStream.use { os ->
                    os.write(jsonBody.toByteArray(Charsets.UTF_8))
                }
                readResponse(conn)
            } catch (e: IOException) {
                val msg = e.message ?: "Network I/O failure"
                HttpResponseData(statusCode = 0, body = msg, errorMessage = msg)
            } finally {
                conn?.disconnect()
            }
        }

        private fun readResponse(conn: HttpURLConnection): HttpResponseData {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val flatHeaders = HashMap<String, String>()
            conn.headerFields?.forEach { (k, vals) ->
                if (k != null && !vals.isNullOrEmpty()) {
                    flatHeaders[k.lowercase()] = vals.first()
                }
            }
            return HttpResponseData(code, text, flatHeaders)
        }
    }
}
