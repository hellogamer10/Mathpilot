package com.example.updater

import com.example.BuildConfig

data class UpdateManifest(
    val status: String,
    val commit: String,
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String = "",
    val sha256: String = "",
    val buildTimestamp: String = "",
    val changedFilesSummary: String = "",
    val description: String = "",
    val artifactFormat: String = "apk",
    val apkFilename: String = "",
    val artifactUrl: String = "",
    val zipSha256: String = "",
    val apkSha256: String = "",
    val signingCertificate: String = "",
    val changedFileCount: Int = 0
) {
    val resolvedArtifactUrl: String
        get() = artifactUrl.ifBlank { apkUrl }

    val resolvedApkSha256: String
        get() = apkSha256.ifBlank { sha256 }

    val isZipArtifact: Boolean
        get() = artifactFormat.equals("zip", ignoreCase = true) ||
            resolvedArtifactUrl.substringBefore('?').endsWith(".zip", ignoreCase = true)

    val isLegacyApkArtifact: Boolean
        get() = artifactFormat.equals("apk", ignoreCase = true) && !isZipArtifact

    val hasValidFormat: Boolean
        get() = artifactFormat.equals("zip", ignoreCase = true) ||
            artifactFormat.equals("apk", ignoreCase = true)

    val isReady: Boolean
        get() = status.equals("ready", ignoreCase = true)

    val isBuilding: Boolean
        get() = status.equals("building", ignoreCase = true) ||
            status.equals("in_progress", ignoreCase = true) ||
            status.equals("pending", ignoreCase = true) ||
            status.equals("queued", ignoreCase = true)

    val isFailed: Boolean
        get() = status.equals("failed", ignoreCase = true) ||
            status.equals("error", ignoreCase = true)

    val isIncomplete: Boolean
        get() = status.equals("incomplete", ignoreCase = true)

    val isNotPublished: Boolean
        get() = status.equals("not_published", ignoreCase = true) || status.isBlank()

    val shortCommit: String
        get() = commit.take(12)
}

data class GitHubActionsRunStatus(
    val status: String,
    val conclusion: String,
    val headSha: String,
    val htmlUrl: String = "",
    val runNumber: Int = 0,
    val displayName: String = "",
    val updatedAt: String = "",
    val errorSummary: String = ""
) {
    val isRunning: Boolean
        get() = status.equals("queued", ignoreCase = true) ||
            status.equals("in_progress", ignoreCase = true) ||
            status.equals("waiting", ignoreCase = true) ||
            status.equals("requested", ignoreCase = true) ||
            status.equals("pending", ignoreCase = true)

    val isCompletedSuccess: Boolean
        get() = status.equals("completed", ignoreCase = true) &&
            conclusion.equals("success", ignoreCase = true)

    val isCompletedFailure: Boolean
        get() = status.equals("completed", ignoreCase = true) &&
            (conclusion.equals("failure", ignoreCase = true) ||
                conclusion.equals("timed_out", ignoreCase = true) ||
                conclusion.equals("cancelled", ignoreCase = true) ||
                conclusion.equals("action_required", ignoreCase = true) ||
                conclusion.equals("startup_failure", ignoreCase = true))

    val displayLabel: String
        get() = when {
            isRunning -> "Running ($status)"
            isCompletedSuccess -> "Success"
            isCompletedFailure -> "Failed ($conclusion)"
            status.equals("none", ignoreCase = true) -> "No run found"
            status.isBlank() -> "Unknown"
            else -> "$status${if (conclusion.isNotBlank()) " ($conclusion)" else ""}"
        }
}

data class SourceChangeReport(
    val latestCommitSha: String,
    val latestRelevantCommitSha: String,
    val changedRelevantFiles: List<String>,
    val ignoredOnly: Boolean,
    val summary: String,
    val changedFileCount: Int = changedRelevantFiles.size,
    val detailsComplete: Boolean = true
)

enum class UpdateBuildStatus(val label: String) {
    UNKNOWN("Not checked yet"),
    UP_TO_DATE("Up to date"),
    SOURCE_CHANGES_DETECTED("Source changes detected — waiting for build."),
    BUILDING("Building..."),
    BUILD_FAILED("Build failed"),
    BUILD_READY("Build ready"),
    UPDATE_AVAILABLE("Update available"),
    DOWNLOADING("Downloading..."),
    EXTRACTING("Extracting APK..."),
    INSTALL_READY("Ready to install"),
    INSTALLING("Installing..."),
    VERIFYING("Verifying..."),
    INCOMPLETE("Build incomplete"),
    NOT_PUBLISHED("No published build yet"),
    OFFLINE_SKIPPED("Skipped (offline)"),
    ERROR("Check failed")
}

enum class PostUpdateVerificationStatus(val label: String) {
    NONE("No recent update verification"),
    PASSED("Verification passed"),
    FAILED("Verification failed")
}

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val progress: Float
    ) : UpdateDownloadState

    data class Extracting(val archiveName: String) : UpdateDownloadState
    data object Verifying : UpdateDownloadState
    data class ReadyToInstall(val apkPath: String, val versionName: String) : UpdateDownloadState
    data class Installing(val apkPath: String, val versionName: String) : UpdateDownloadState
    data class PermissionRequired(val apkPath: String, val reason: String) : UpdateDownloadState
    data object Cancelled : UpdateDownloadState
    data class Failed(val reason: String, val isInterrupted: Boolean = false) : UpdateDownloadState
}

data class UpdateUiState(
    val installedVersionName: String = BuildConfig.VERSION_NAME,
    val installedVersionCode: Int = BuildConfig.VERSION_CODE,
    val installedSourceCommit: String = BuildConfig.SOURCE_COMMIT_SHA,
    val autoCheckEnabled: Boolean = true,
    val isChecking: Boolean = false,
    val buildStatus: UpdateBuildStatus = UpdateBuildStatus.UNKNOWN,
    val statusDetail: String = "Tap Check for Updates to verify source changes and build readiness.",
    val latestSourceCommit: String = "",
    val latestRelevantCommit: String = "",
    val latestBuiltCommit: String = "",
    val changedFileCount: Int = 0,
    val changedFilesSummary: String = "",
    val lastCheckAtMillis: Long = 0L,
    val availableManifest: UpdateManifest? = null,
    val showUpdateDialog: Boolean = false,
    val downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    val postUpdateStatus: PostUpdateVerificationStatus = PostUpdateVerificationStatus.NONE,
    val postUpdateMessage: String = "",
    val lastCleanupSummary: String = "",
    val hasInstallPermission: Boolean = false,
    val githubBuildStatus: String = "Unknown",
    val manifestStatus: String = "Unknown",
    val artifactFormat: String = "Unknown",
    val apkAvailable: Boolean = false,
    val availableVersionCode: Int? = null,
    val checksumVerificationStatus: String = "Not verified",
    val signingVerificationStatus: String = "Not verified",
    val promptDecisionReason: String = "Not evaluated yet.",
    val buildErrorDetail: String = "",
    val buildRunUrl: String = "",
    val installedCertSha256: String = "",
    val updateCertSha256: String = "",
    val expectedCertSha256: String = "",
    val apkExtracted: Boolean? = null,
    val packageIdsMatch: Boolean? = null,
    val certificateMatches: Boolean? = null,
    val signatureSchemesDetected: String = "",
    val verificationFailureReason: String = ""
)

object UpdateConfig {
    const val REPO_OWNER = "hellogamer10"
    const val REPO_NAME = "QuizPilot"
    const val BRANCH = "main"
    const val STARTUP_CHECK_DELAY_MS = 4_500L
    const val AUTO_CHECK_COOLDOWN_MS = 15 * 60_000L
    const val MANUAL_DEBOUNCE_MS = 2_500L
    const val DIAGNOSTIC_RETENTION_MS = 7 * 24 * 60 * 60_000L

    val TRUSTED_HOSTS: Set<String> = setOf(
        "github.com",
        "api.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )
}
