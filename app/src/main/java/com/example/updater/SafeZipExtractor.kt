package com.example.updater

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

sealed interface SafeExtractResult {
    data class Success(val apkFile: File, val entryName: String, val sizeBytes: Long) : SafeExtractResult
    data class Failure(val errorCode: String, val reason: String) : SafeExtractResult
}

/**
 * Safely extracts an APK from a downloaded GitHub Actions/Release ZIP artifact into an isolated
 * updater-owned directory (`filesDir/updates/extracted/`).
 *
 * Security & integrity guarantees:
 * - Prevents Zip Slip / path traversal (rejects `..`, absolute paths, backslashes, canonical escapes).
 * - Bounds maximum entries and extracted bytes (protects low-RAM / low-storage devices against zip bombs).
 * - Discovers `.apk` dynamically without assuming a hardcoded filename.
 * - Requires EXACTLY ONE `.apk` inside the archive; rejects 0 APKs or multiple APKs.
 * - Validates the extracted APK is itself a valid ZIP archive containing `AndroidManifest.xml`.
 * - Cleans up extracted temporary files immediately on any failure.
 */
object SafeZipExtractor {

    private const val MAX_ENTRIES = 64
    private const val MAX_UNCOMPRESSED_APK_BYTES = 200L * 1024L * 1024L
    private const val BUFFER_SIZE = 16 * 1024

    fun extractSingleApk(
        zipFile: File,
        targetDir: File,
        expectedApkFilename: String = ""
    ): SafeExtractResult {
        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() == 0L) {
            return SafeExtractResult.Failure("MISSING_ZIP", "Downloaded update ZIP archive is missing or empty.")
        }

        // Always start from a clean extracted temp directory
        clearDirectory(targetDir)
        if (!targetDir.mkdirs() && !targetDir.isDirectory) {
            return SafeExtractResult.Failure("DIR_ERROR", "Could not prepare updater extraction directory.")
        }

        val canonicalTarget = runCatching { targetDir.canonicalPath }.getOrNull()
            ?: return SafeExtractResult.Failure("DIR_ERROR", "Could not resolve updater extraction directory.")

        val discoveredApkEntries = mutableListOf<ZipEntry>()

        val zipReadError: SafeExtractResult.Failure? = try {
            ZipFile(zipFile).use { zip ->
                val entries = zip.entries()
                var entryCount = 0
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    entryCount++
                    if (entryCount > MAX_ENTRIES) {
                        return@use SafeExtractResult.Failure(
                            "ZIP_LIMIT_EXCEEDED",
                            "Update archive contains too many entries ($entryCount > $MAX_ENTRIES)."
                        )
                    }

                    val rawName = entry.name ?: continue
                    if (!isSafeEntryName(rawName, canonicalTarget, targetDir)) {
                        return@use SafeExtractResult.Failure(
                            "UNSAFE_ZIP_ENTRY",
                            "Update archive blocked: unsafe entry path \"$rawName\"."
                        )
                    }

                    if (entry.isDirectory) continue
                    val normalized = rawName.replace('\\', '/')
                    if (normalized.startsWith("__MACOSX/", ignoreCase = true)) continue

                    if (normalized.lowercase().endsWith(".apk")) {
                        discoveredApkEntries.add(entry)
                    }
                }

                when (discoveredApkEntries.size) {
                    0 -> return@use SafeExtractResult.Failure(
                        "NO_APK_IN_ZIP",
                        "Downloaded ZIP archive does not contain an APK file."
                    )
                    1 -> {
                        val apkEntry = discoveredApkEntries.first()
                        val entryBaseName = apkEntry.name.replace('\\', '/').substringAfterLast('/').trim()
                        if (entryBaseName.isEmpty() || !entryBaseName.lowercase().endsWith(".apk")) {
                            return@use SafeExtractResult.Failure(
                                "UNSAFE_ZIP_ENTRY",
                                "Discovered APK entry has an invalid filename."
                            )
                        }
                        if (expectedApkFilename.isNotBlank() &&
                            !entryBaseName.equals(expectedApkFilename.trim(), ignoreCase = true)
                        ) {
                            // Still allow if manifest specified a friendly name? No — enforce exact match when declared.
                            return@use SafeExtractResult.Failure(
                                "APK_FILENAME_MISMATCH",
                                "ZIP contains \"$entryBaseName\" but manifest expected \"$expectedApkFilename\"."
                            )
                        }

                        val sanitizedFileName = sanitizeFileName(entryBaseName)
                        val outFile = File(targetDir, sanitizedFileName)
                        val outCanonical = outFile.canonicalPath
                        if (!outCanonical.startsWith(canonicalTarget + File.separator)) {
                            return@use SafeExtractResult.Failure(
                                "UNSAFE_ZIP_ENTRY",
                                "Extracted APK target escaped updater directory."
                            )
                        }

                        var totalWritten = 0L
                        zip.getInputStream(apkEntry).use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buf = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read == -1) break
                                    totalWritten += read
                                    if (totalWritten > MAX_UNCOMPRESSED_APK_BYTES) {
                                        return@use SafeExtractResult.Failure(
                                            "ZIP_LIMIT_EXCEEDED",
                                            "Extracted APK exceeds maximum allowed size."
                                        )
                                    }
                                    output.write(buf, 0, read)
                                }
                                output.flush()
                            }
                        }

                        if (totalWritten <= 0L || !ApkVerifier.isValidZipApk(outFile)) {
                            runCatching { outFile.delete() }
                            return@use SafeExtractResult.Failure(
                                "CORRUPTED_APK",
                                "Extracted APK file is corrupted or missing AndroidManifest.xml."
                            )
                        }

                        return SafeExtractResult.Success(
                            apkFile = outFile,
                            entryName = entryBaseName,
                            sizeBytes = totalWritten
                        )
                    }
                    else -> {
                        val names = discoveredApkEntries.joinToString(", ") {
                            it.name.substringAfterLast('/')
                        }
                        return@use SafeExtractResult.Failure(
                            "MULTIPLE_APKS_IN_ZIP",
                            "Downloaded ZIP contains ${discoveredApkEntries.size} APKs ($names); expected exactly one."
                        )
                    }
                }
            }
        } catch (ex: Exception) {
            SafeExtractResult.Failure(
                "CORRUPTED_ZIP",
                "Downloaded file is not a valid ZIP archive: ${ex.message ?: "corrupted data"}."
            )
        }

        clearDirectory(targetDir)
        return zipReadError ?: SafeExtractResult.Failure(
            "CORRUPTED_ZIP",
            "Could not extract APK from update archive."
        )
    }

    fun isSafeEntryName(rawName: String, canonicalTargetDir: String, targetDir: File): Boolean {
        if (rawName.isBlank()) return false
        if (rawName.contains('\u0000')) return false
        if (rawName.contains('\\')) return false
        if (rawName.startsWith("/") || rawName.matches(Regex("^[a-zA-Z]:.*"))) return false
        val segments = rawName.split('/')
        if (segments.any { it == ".." }) return false
        val candidate = File(targetDir, rawName)
        val canonicalCandidate = runCatching { candidate.canonicalPath }.getOrNull() ?: return false
        return canonicalCandidate == canonicalTargetDir ||
            canonicalCandidate.startsWith(canonicalTargetDir + File.separator)
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return if (cleaned.lowercase().endsWith(".apk")) cleaned else "extracted_update.apk"
    }

    fun clearDirectory(dir: File) {
        if (!dir.exists()) return
        runCatching { dir.deleteRecursively() }
    }
}
