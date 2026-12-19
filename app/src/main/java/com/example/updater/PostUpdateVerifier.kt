package com.example.updater

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class PostUpdateHealthChecks(
    val databaseAccessible: Boolean,
    val apiSettingsAccessible: Boolean,
    val coreUiAndOverlayInitialized: Boolean
) {
    val allPassed: Boolean
        get() = databaseAccessible && apiSettingsAccessible && coreUiAndOverlayInitialized
}

data class PostUpdateOutcome(
    val status: PostUpdateVerificationStatus,
    val message: String,
    val cleanupSummary: String,
    val ranCleanup: Boolean
)

/**
 * Verifies post-update app integrity on next launch and conditionally cleans up ONLY
 * updater-owned temporary files (downloaded ZIP archives, extracted APKs, `.part`/`.tmp` files,
 * and expired diagnostic reports) inside `filesDir/updates/` after verification passes.
 * If verification fails, diagnostic reports and temp updater files are preserved and cleanup is skipped.
 */
object PostUpdateVerifier {

    fun verifyAndCleanupIfHealthy(
        filesDir: File,
        store: UpdateStateStore,
        installedVersionCode: Int,
        installedSourceCommit: String,
        healthChecks: PostUpdateHealthChecks,
        nowMillis: Long = System.currentTimeMillis()
    ): PostUpdateOutcome {
        val pendingVersion = store.pendingTargetVersionCode
        val pendingCommit = store.pendingTargetCommit
        val previousVerifiedVersion = store.lastVerifiedVersionCode

        val isPendingInstall = pendingVersion > 0
        val isVersionChanged = previousVerifiedVersion > 0 && installedVersionCode != previousVerifiedVersion

        // Baseline initial launch before any update was tracked
        if (!isPendingInstall && previousVerifiedVersion <= 0) {
            store.lastVerifiedVersionCode = installedVersionCode
            store.lastVerifiedCommit = installedSourceCommit
            return PostUpdateOutcome(
                status = PostUpdateVerificationStatus.NONE,
                message = "Baseline recorded for vCode $installedVersionCode",
                cleanupSummary = "",
                ranCleanup = false
            )
        }

        // No new update pending and version unchanged: keep existing status
        if (!isPendingInstall && !isVersionChanged) {
            return PostUpdateOutcome(
                status = store.postUpdateStatus,
                message = store.postUpdateMessage,
                cleanupSummary = store.lastCleanupSummary,
                ranCleanup = false
            )
        }

        val failures = mutableListOf<String>()
        if (isPendingInstall && installedVersionCode < pendingVersion) {
            failures.add("Installed versionCode ($installedVersionCode) is older than expected ($pendingVersion).")
        }
        if (isPendingInstall &&
            pendingCommit.isNotBlank() &&
            installedSourceCommit.isNotBlank() &&
            installedSourceCommit != "local-dev" &&
            !AppUpdateManager.commitsMatch(installedSourceCommit, pendingCommit)
        ) {
            failures.add("Installed source commit (${installedSourceCommit.take(12)}) does not match expected (${pendingCommit.take(12)}).")
        }
        if (!healthChecks.databaseAccessible) {
            failures.add("Database accessibility check failed.")
        }
        if (!healthChecks.apiSettingsAccessible) {
            failures.add("API settings / Keystore accessibility check failed.")
        }
        if (!healthChecks.coreUiAndOverlayInitialized) {
            failures.add("Core UI / overlay initialization check failed.")
        }

        if (failures.isNotEmpty()) {
            val detail = failures.joinToString(" ")
            writeFailureDiagnostic(filesDir, installedVersionCode, installedSourceCommit, detail, nowMillis)
            store.postUpdateStatus = PostUpdateVerificationStatus.FAILED
            store.postUpdateMessage = detail
            store.lastCleanupSummary = "Cleanup skipped — diagnostic files preserved."
            store.clearPendingInstallTarget()
            return PostUpdateOutcome(
                status = PostUpdateVerificationStatus.FAILED,
                message = detail,
                cleanupSummary = store.lastCleanupSummary,
                ranCleanup = false
            )
        }

        // All checks passed -> safe to clean updater-owned temporary files ONLY
        val cleanupResult = cleanUpdaterTempFiles(filesDir, nowMillis)
        val okMsg = "Verified vCode $installedVersionCode (${installedSourceCommit.take(12)}): DB, API settings, and overlay OK."
        store.lastVerifiedVersionCode = installedVersionCode
        store.lastVerifiedCommit = installedSourceCommit
        store.postUpdateStatus = PostUpdateVerificationStatus.PASSED
        store.postUpdateMessage = okMsg
        store.lastCleanupSummary = cleanupResult
        store.clearPendingInstallTarget()

        return PostUpdateOutcome(
            status = PostUpdateVerificationStatus.PASSED,
            message = okMsg,
            cleanupSummary = cleanupResult,
            ranCleanup = true
        )
    }

    /**
     * Deletes strictly updater-owned temp files under `filesDir/updates/` (including ZIPs,
     * `.apk`, `.part`, `.tmp`, the `extracted/` subdirectory, and expired diagnostics).
     * NEVER touches databases, SharedPreferences, DataStore, API keys, or user files.
     */
    fun cleanUpdaterTempFiles(filesDir: File, nowMillis: Long = System.currentTimeMillis()): String {
        val dir = File(filesDir, UpdateDownloader.UPDATES_DIR_NAME)
        if (!dir.exists()) return "No temporary updater files found."
        var deletedCount = 0

        dir.listFiles()?.forEach { child ->
            if (child.isFile) {
                val name = child.name.lowercase()
                if (name.endsWith(".zip") ||
                    name.endsWith(".apk") ||
                    name.endsWith(".part") ||
                    name.endsWith(".tmp")
                ) {
                    if (child.delete()) deletedCount++
                }
            } else if (child.isDirectory && child.name == UpdateDownloader.EXTRACTED_DIR_NAME) {
                child.walkBottomUp().forEach { entry ->
                    if (entry != child && entry.isFile) {
                        if (entry.delete()) deletedCount++
                    }
                }
                runCatching { child.deleteRecursively() }
            }
        }

        val diagDir = File(dir, UpdateDownloader.DIAGNOSTICS_DIR_NAME)
        if (diagDir.exists()) {
            diagDir.listFiles()?.forEach { f ->
                if (f.isFile && (nowMillis - f.lastModified()) > UpdateConfig.DIAGNOSTIC_RETENTION_MS) {
                    if (f.delete()) deletedCount++
                }
            }
        }

        return if (deletedCount > 0) {
            "Removed $deletedCount temporary updater file${if (deletedCount == 1) "" else "s"}."
        } else {
            "Temporary updater directory already clean."
        }
    }

    private fun writeFailureDiagnostic(
        filesDir: File,
        versionCode: Int,
        commit: String,
        detail: String,
        nowMillis: Long
    ) {
        runCatching {
            val diagDir = UpdateDownloader.diagnosticsDir(filesDir)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(nowMillis))
            val report = File(diagDir, "post_update_failure_$stamp.txt")
            report.writeText(
                buildString {
                    appendLine("QuizPilot Post-Update Verification Failure")
                    appendLine("TimestampMillis: $nowMillis")
                    appendLine("InstalledVersionCode: $versionCode")
                    appendLine("InstalledCommit: $commit")
                    appendLine("Details: $detail")
                },
                Charsets.UTF_8
            )
        }
    }
}
