package com.example.updater

import com.example.BuildConfig

data class UpdateManifest(
    val status: String,
    val commit: String,
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val buildTimestamp: String,
    val changedFilesSummary: String = "",
    val description: String = ""
) {
    val isReady: Boolean
        get() = status.equals("ready", ignoreCase = true)

    val isBuilding: Boolean
        get() = status.equals("building", ignoreCase = true) ||
            status.equals("in_progress", ignoreCase = true) ||
            status.equals("pending", ignoreCase = true)

    val isFailed: Boolean
        get() = status.equals("failed", ignoreCase = true) ||
            status.equals("error", ignoreCase = true)

    val isIncomplete: Boolean
        get() = status.equals("incomplete", ignoreCase = true)

    val isNotPublished: Boolean
        get() = status.equals("not_published", ignoreCase = true) || status.isBlank()

    val shortCommit: String
        get() = commit.take(7)
}

data class SourceChangeReport(
    val latestCommitSha: String,
    val latestRelevantCommitSha: String,
    val changedRelevantFiles: List<String>,
    val ignoredOnly: Boolean,
    val summary: String
)

enum class UpdateBuildStatus(val label: String) {
    UNKNOWN("Not checked yet"),
    UP_TO_DATE("Up to date"),
    UPDATE_AVAILABLE("Verified update ready"),
    BUILD_IN_PROGRESS("Build in progress"),
    BUILD_FAILED("Latest build failed"),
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

    data object Verifying : UpdateDownloadState
    data class ReadyToInstall(val apkPath: String, val versionName: String) : UpdateDownloadState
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
    val latestRelevantCommit: String = "",
    val changedFilesSummary: String = "",
    val lastCheckAtMillis: Long = 0L,
    val availableManifest: UpdateManifest? = null,
    val showUpdateDialog: Boolean = false,
    val downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    val postUpdateStatus: PostUpdateVerificationStatus = PostUpdateVerificationStatus.NONE,
    val postUpdateMessage: String = "",
    val lastCleanupSummary: String = "",
    val hasInstallPermission: Boolean = false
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
