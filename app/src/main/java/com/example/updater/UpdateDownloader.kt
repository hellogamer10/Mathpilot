package com.example.updater

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class DownloadStreamResponse(
    val statusCode: Int,
    val contentLength: Long,
    val inputStream: InputStream?,
    val closeable: (() -> Unit)? = null,
    val errorMessage: String? = null
)

interface ApkStreamTransport {
    fun openStream(url: String, connectTimeoutMs: Int = 8000, readTimeoutMs: Int = 20000): DownloadStreamResponse

    fun openStreamWithRange(
        url: String,
        rangeStartBytes: Long,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 20000
    ): DownloadStreamResponse = openStream(url, connectTimeoutMs, readTimeoutMs)
}

sealed interface DownloadOutcome {
    data class Success(val file: File, val totalBytes: Long) : DownloadOutcome
    data object Cancelled : DownloadOutcome
    data class Failure(val reason: String, val isInterrupted: Boolean) : DownloadOutcome
}

/**
 * Streaming HTTPS artifact downloader supporting both ZIP-packaged releases and legacy APKs.
 * Features trusted-host redirect validation, atomic `.part` -> final promotion, HTTP Range
 * recovery when resuming interrupted transfers, cancellation, and cleanup on failure.
 */
object UpdateDownloader {

    const val UPDATES_DIR_NAME = "updates"
    const val EXTRACTED_DIR_NAME = "extracted"
    const val PENDING_APK_NAME = "pending_update.apk"
    const val PARTIAL_APK_NAME = "pending_update.apk.part"
    const val PENDING_ZIP_NAME = "pending_update.zip"
    const val PARTIAL_ZIP_NAME = "pending_update.zip.part"
    const val DIAGNOSTICS_DIR_NAME = "diagnostics"

    private const val MAX_REDIRECTS = 5

    private val defaultTransport = UrlConnectionStreamTransport()

    @Volatile
    var testOverrideTransport: ApkStreamTransport? = null

    fun updatesDir(filesDir: File): File = File(filesDir, UPDATES_DIR_NAME).apply { mkdirs() }

    fun extractedDir(filesDir: File): File = File(updatesDir(filesDir), EXTRACTED_DIR_NAME).apply { mkdirs() }

    fun diagnosticsDir(filesDir: File): File = File(updatesDir(filesDir), DIAGNOSTICS_DIR_NAME).apply { mkdirs() }

    fun downloadApk(
        url: String,
        filesDir: File,
        cancelled: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadOutcome = downloadArtifact(
        url = url,
        filesDir = filesDir,
        isZipArchive = false,
        cancelled = cancelled,
        onProgress = onProgress
    )

    fun downloadArtifact(
        url: String,
        filesDir: File,
        isZipArchive: Boolean,
        cancelled: AtomicBoolean,
        allowResumeFromPartial: Boolean = false,
        preservePartialOnInterrupt: Boolean = false,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadOutcome {
        if (!SourceChangeFilter.isTrustedHttpsUrl(url)) {
            return DownloadOutcome.Failure("Download blocked: untrusted or non-HTTPS URL.", isInterrupted = false)
        }
        val dir = updatesDir(filesDir)
        val partName = if (isZipArchive) PARTIAL_ZIP_NAME else PARTIAL_APK_NAME
        val finalName = if (isZipArchive) PENDING_ZIP_NAME else PENDING_APK_NAME
        val partFile = File(dir, partName)
        val finalFile = File(dir, finalName)

        runCatching { finalFile.delete() }
        val existingBytes = if (allowResumeFromPartial && partFile.exists() && partFile.length() > 0L) {
            partFile.length()
        } else {
            runCatching { partFile.delete() }
            0L
        }

        val transport = testOverrideTransport ?: defaultTransport
        val response = runCatching {
            if (existingBytes > 0L) {
                transport.openStreamWithRange(url, existingBytes)
            } else {
                transport.openStream(url)
            }
        }.getOrElse { ex ->
            if (!preservePartialOnInterrupt) runCatching { partFile.delete() }
            return DownloadOutcome.Failure(ex.message ?: "Network error while starting download.", isInterrupted = true)
        }

        try {
            if (response.statusCode !in 200..299 || response.inputStream == null) {
                if (!preservePartialOnInterrupt && response.statusCode != 416) {
                    runCatching { partFile.delete() }
                }
                return DownloadOutcome.Failure(
                    response.errorMessage ?: "Download server returned HTTP ${response.statusCode}.",
                    isInterrupted = false
                )
            }

            val isResumedAppend = existingBytes > 0L && response.statusCode == HttpURLConnection.HTTP_PARTIAL
            val baseOffset = if (isResumedAppend) existingBytes else 0L
            if (!isResumedAppend && partFile.exists()) {
                runCatching { partFile.delete() }
            }
            val total = if (response.contentLength > 0L) baseOffset + response.contentLength else -1L
            var downloaded = baseOffset
            val buffer = ByteArray(16 * 1024)

            try {
                response.inputStream.use { input ->
                    FileOutputStream(partFile, isResumedAppend).use { output ->
                        while (true) {
                            if (cancelled.get()) {
                                output.flush()
                                runCatching { partFile.delete() }
                                return DownloadOutcome.Cancelled
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                        output.flush()
                    }
                }
            } catch (io: IOException) {
                if (!preservePartialOnInterrupt) runCatching { partFile.delete() }
                return DownloadOutcome.Failure(
                    "Download interrupted: ${io.message ?: "connection lost"}.",
                    isInterrupted = true
                )
            }

            if (cancelled.get()) {
                runCatching { partFile.delete() }
                return DownloadOutcome.Cancelled
            }
            if (downloaded <= 0L || (total > 0L && downloaded < total)) {
                if (!preservePartialOnInterrupt) runCatching { partFile.delete() }
                return DownloadOutcome.Failure(
                    "Download incomplete ($downloaded of $total bytes received).",
                    isInterrupted = true
                )
            }
            if (!partFile.renameTo(finalFile)) {
                runCatching {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }.onFailure {
                    return DownloadOutcome.Failure("Could not finalize downloaded update file.", isInterrupted = false)
                }
            }
            return DownloadOutcome.Success(finalFile, downloaded)
        } finally {
            runCatching { response.closeable?.invoke() }
        }
    }

    private class UrlConnectionStreamTransport : ApkStreamTransport {
        override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
            openInternal(url, rangeStartBytes = 0L, connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs)

        override fun openStreamWithRange(
            url: String,
            rangeStartBytes: Long,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): DownloadStreamResponse =
            openInternal(url, rangeStartBytes = rangeStartBytes, connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs)

        private fun openInternal(
            url: String,
            rangeStartBytes: Long,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): DownloadStreamResponse {
            var currentUrl = url
            var redirects = 0
            while (redirects <= MAX_REDIRECTS) {
                if (!SourceChangeFilter.isTrustedHttpsUrl(currentUrl)) {
                    return DownloadStreamResponse(
                        statusCode = 0,
                        contentLength = -1L,
                        inputStream = null,
                        errorMessage = "Redirect blocked to untrusted host."
                    )
                }
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("User-Agent", "QuizPilot-Updater/3.1")
                    if (rangeStartBytes > 0L) {
                        setRequestProperty("Range", "bytes=$rangeStartBytes-")
                    }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    if (location.isBlank()) {
                        return DownloadStreamResponse(code, -1L, null, errorMessage = "Empty redirect location.")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                return if (code in 200..299) {
                    val len = conn.contentLengthLong
                    DownloadStreamResponse(
                        statusCode = code,
                        contentLength = len,
                        inputStream = conn.inputStream,
                        closeable = { conn.disconnect() }
                    )
                } else {
                    conn.disconnect()
                    DownloadStreamResponse(code, -1L, null, errorMessage = "HTTP $code")
                }
            }
            return DownloadStreamResponse(0, -1L, null, errorMessage = "Too many redirects.")
        }
    }
}
