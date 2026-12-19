package com.example.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.NetworkConnectivityMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates source-change monitoring, verified build-manifest evaluation, streaming APK download,
 * cryptographic/signing verification, Android PackageInstaller launching, and post-update checks.
 * - Never offers an update for raw/incomplete/building/failed commits.
 * - Never interrupts active question solving.
 * - Never bypasses Android install security or deletes user data.
 */
class AppUpdateManager(
    private val context: Context,
    private val store: UpdateStateStore = UpdateStateStore(context),
    private val inspector: ApkArchiveInspector = AndroidApkArchiveInspector(context),
    private val installedVersionCode: Int = BuildConfig.VERSION_CODE,
    private val installedVersionName: String = BuildConfig.VERSION_NAME,
    private val installedSourceCommit: String = BuildConfig.SOURCE_COMMIT_SHA
) {

    private val _uiState = MutableStateFlow(
        UpdateUiState(
            installedVersionName = installedVersionName,
            installedVersionCode = installedVersionCode,
            installedSourceCommit = installedSourceCommit,
            autoCheckEnabled = store.autoCheckEnabled,
            latestRelevantCommit = store.lastRelevantCommit,
            changedFilesSummary = store.lastChangedFilesSummary,
            lastCheckAtMillis = store.lastCheckAtMillis,
            postUpdateStatus = store.postUpdateStatus,
            postUpdateMessage = store.postUpdateMessage,
            lastCleanupSummary = store.lastCleanupSummary,
            hasInstallPermission = canRequestPackageInstalls()
        )
    )
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private val downloadCancelled = AtomicBoolean(false)
    private var activeDownloadJob: Job? = null
    private var lastManualAttemptMs: Long = 0L
    private var deferredDialogManifest: UpdateManifest? = null

    fun setAutoCheckEnabled(enabled: Boolean) {
        store.autoCheckEnabled = enabled
        _uiState.value = _uiState.value.copy(autoCheckEnabled = enabled)
    }

    fun refreshInstallPermissionState() {
        _uiState.value = _uiState.value.copy(hasInstallPermission = canRequestPackageInstalls())
    }

    fun dismissUpdateDialogForLater() {
        val manifest = _uiState.value.availableManifest ?: deferredDialogManifest
        if (manifest != null && manifest.commit.isNotBlank()) {
            store.dismissedCommit = manifest.commit
        }
        deferredDialogManifest = null
        _uiState.value = _uiState.value.copy(showUpdateDialog = false)
    }

    fun onActiveSolvingStateChanged(isSolving: Boolean) {
        if (!isSolving && deferredDialogManifest != null) {
            val manifest = deferredDialogManifest
            deferredDialogManifest = null
            _uiState.value = _uiState.value.copy(
                availableManifest = manifest,
                showUpdateDialog = true
            )
        }
    }

    fun runPostUpdateVerification(healthChecks: PostUpdateHealthChecks) {
        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedVersionCode = installedVersionCode,
            installedSourceCommit = installedSourceCommit,
            healthChecks = healthChecks
        )
        _uiState.value = _uiState.value.copy(
            postUpdateStatus = outcome.status,
            postUpdateMessage = outcome.message,
            lastCleanupSummary = outcome.cleanupSummary
        )
    }

    /**
     * Checks GitHub repository source changes + verified `update-manifest.json`.
     * Only marks an update available when manifest `status == "ready"`, `versionCode` is newer,
     * commit is newer than installed, SHA-256 is valid, and `apkUrl` is trusted HTTPS.
     */
    suspend fun checkForUpdates(
        manual: Boolean,
        offlineOnlyMode: Boolean,
        isActivelySolving: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): UpdateUiState = withContext(Dispatchers.IO) {
        if (offlineOnlyMode) {
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = UpdateBuildStatus.OFFLINE_SKIPPED,
                statusDetail = "Offline mode active. Switch to Online mode to check for updates."
            )
            _uiState.value = next
            return@withContext next
        }

        if (!manual) {
            if (!store.autoCheckEnabled) return@withContext _uiState.value
            val elapsed = nowMillis - store.lastCheckAtMillis
            if (store.lastCheckAtMillis > 0L && elapsed < UpdateConfig.AUTO_CHECK_COOLDOWN_MS) {
                return@withContext _uiState.value
            }
        } else {
            if (nowMillis - lastManualAttemptMs < UpdateConfig.MANUAL_DEBOUNCE_MS && _uiState.value.isChecking) {
                return@withContext _uiState.value
            }
            lastManualAttemptMs = nowMillis
        }

        if (!NetworkConnectivityMonitor.isConnected(context)) {
            val cached = store.loadCachedManifest()
            val detail = if (cached != null) {
                "Device is offline. Showing cached status from last successful check."
            } else {
                "No internet connection. Cannot check for updates right now."
            }
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = UpdateBuildStatus.OFFLINE_SKIPPED,
                statusDetail = detail,
                lastCheckAtMillis = store.lastCheckAtMillis
            )
            _uiState.value = next
            return@withContext next
        }

        _uiState.value = _uiState.value.copy(
            isChecking = true,
            statusDetail = "Checking GitHub source changes & build manifest..."
        )

        // 1. Monitor relevant source changes via GitHub commits API
        val sourceReport = fetchRelevantSourceChanges()
        if (sourceReport != null) {
            store.lastRelevantCommit = sourceReport.latestRelevantCommitSha
            store.lastChangedFilesSummary = sourceReport.summary
        }

        // 2. Read explicit machine-readable build manifest (`update-manifest.json`)
        val manifestResult = fetchUpdateManifest()
        if (manifestResult == null) {
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = UpdateBuildStatus.ERROR,
                statusDetail = "Could not fetch update-manifest.json from GitHub.",
                latestRelevantCommit = store.lastRelevantCommit,
                changedFilesSummary = store.lastChangedFilesSummary
            )
            _uiState.value = next
            return@withContext next
        }

        store.lastCheckAtMillis = nowMillis
        store.saveCachedManifest(manifestResult)

        val evaluation = evaluateManifestReadiness(
            manifest = manifestResult,
            sourceReport = sourceReport,
            installedVersionCode = installedVersionCode,
            installedSourceCommit = installedSourceCommit
        )

        val shouldShowDialog = evaluation.buildStatus == UpdateBuildStatus.UPDATE_AVAILABLE &&
            (manual || store.dismissedCommit != manifestResult.commit)

        val showNow = shouldShowDialog && !isActivelySolving
        if (shouldShowDialog && isActivelySolving) {
            deferredDialogManifest = manifestResult
        }

        val next = _uiState.value.copy(
            isChecking = false,
            buildStatus = evaluation.buildStatus,
            statusDetail = evaluation.detail,
            latestRelevantCommit = sourceReport?.latestRelevantCommitSha?.ifBlank { manifestResult.commit } ?: manifestResult.commit,
            changedFilesSummary = manifestResult.changedFilesSummary.ifBlank { sourceReport?.summary ?: store.lastChangedFilesSummary },
            lastCheckAtMillis = nowMillis,
            availableManifest = if (evaluation.buildStatus == UpdateBuildStatus.UPDATE_AVAILABLE) manifestResult else null,
            showUpdateDialog = showNow,
            hasInstallPermission = canRequestPackageInstalls()
        )
        _uiState.value = next
        next
    }

    internal data class ManifestEvaluation(
        val buildStatus: UpdateBuildStatus,
        val detail: String
    )

    internal fun evaluateManifestReadiness(
        manifest: UpdateManifest,
        sourceReport: SourceChangeReport?,
        installedVersionCode: Int,
        installedSourceCommit: String
    ): ManifestEvaluation {
        if (manifest.isBuilding) {
            return ManifestEvaluation(
                UpdateBuildStatus.BUILD_IN_PROGRESS,
                "Source changes detected, but the signed APK build is still running."
            )
        }
        if (manifest.isFailed) {
            return ManifestEvaluation(
                UpdateBuildStatus.BUILD_FAILED,
                "The latest build failed. No update will be offered until a verified build passes."
            )
        }
        if (manifest.isIncomplete) {
            return ManifestEvaluation(
                UpdateBuildStatus.INCOMPLETE,
                "Latest build artifacts are incomplete. Waiting for a verified release."
            )
        }
        if (manifest.isNotPublished) {
            return ManifestEvaluation(
                UpdateBuildStatus.NOT_PUBLISHED,
                "No verified update APK has been published yet."
            )
        }
        if (!manifest.isReady) {
            return ManifestEvaluation(
                UpdateBuildStatus.INCOMPLETE,
                "Update manifest status \"${manifest.status}\" is not ready for installation."
            )
        }

        // Manifest says ready — validate every required metadata field strictly
        if (manifest.commit.isBlank() || manifest.buildTimestamp.isBlank()) {
            return ManifestEvaluation(
                UpdateBuildStatus.INCOMPLETE,
                "Update manifest is missing commit SHA or build timestamp."
            )
        }
        if (!SourceChangeFilter.isValidSha256Hex(manifest.sha256)) {
            return ManifestEvaluation(
                UpdateBuildStatus.INCOMPLETE,
                "Update manifest is missing a valid SHA-256 checksum."
            )
        }
        if (!SourceChangeFilter.isTrustedHttpsUrl(manifest.apkUrl)) {
            return ManifestEvaluation(
                UpdateBuildStatus.ERROR,
                "Update blocked: APK URL is not an HTTPS address on a trusted GitHub host."
            )
        }

        // Check if installed version already matches or exceeds manifest
        val sameCommit = installedSourceCommit.isNotBlank() &&
            installedSourceCommit != "local-dev" &&
            manifest.commit.equals(installedSourceCommit, ignoreCase = true)

        if (sameCommit || manifest.versionCode <= installedVersionCode) {
            val newerPending = sourceReport != null &&
                !sourceReport.ignoredOnly &&
                sourceReport.latestRelevantCommitSha.isNotBlank() &&
                !sourceReport.latestRelevantCommitSha.equals(manifest.commit, ignoreCase = true)
            return if (newerPending) {
                ManifestEvaluation(
                    UpdateBuildStatus.BUILD_IN_PROGRESS,
                    "New source changes found (${sourceReport!!.latestRelevantCommitSha.take(7)}), waiting for the matching verified APK build."
                )
            } else {
                val docNote = if (sourceReport?.ignoredOnly == true) " (Documentation-only changes ignored.)" else ""
                ManifestEvaluation(
                    UpdateBuildStatus.UP_TO_DATE,
                    "QuizPilot v$installedVersionName is up to date.$docNote"
                )
            }
        }

        return ManifestEvaluation(
            UpdateBuildStatus.UPDATE_AVAILABLE,
            "Verified update v${manifest.versionName} (${manifest.shortCommit}) is ready to download."
        )
    }

    fun cancelDownload() {
        downloadCancelled.set(true)
        activeDownloadJob?.cancel()
        _uiState.value = _uiState.value.copy(downloadState = UpdateDownloadState.Cancelled)
    }

    suspend fun downloadAndVerifyUpdate(manifest: UpdateManifest): UpdateDownloadState = withContext(Dispatchers.IO) {
        if (!manifest.isReady) {
            val fail = UpdateDownloadState.Failed("Update is not marked ready in the build manifest.")
            _uiState.value = _uiState.value.copy(downloadState = fail)
            return@withContext fail
        }
        downloadCancelled.set(false)
        _uiState.value = _uiState.value.copy(
            showUpdateDialog = false,
            downloadState = UpdateDownloadState.Downloading(0L, -1L, 0f)
        )

        val dlOutcome = UpdateDownloader.downloadApk(
            url = manifest.apkUrl,
            filesDir = context.filesDir,
            cancelled = downloadCancelled,
            onProgress = { done, total ->
                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                _uiState.value = _uiState.value.copy(
                    downloadState = UpdateDownloadState.Downloading(done, total, frac)
                )
            }
        )

        val downloadedFile: File = when (dlOutcome) {
            is DownloadOutcome.Cancelled -> {
                val state = UpdateDownloadState.Cancelled
                _uiState.value = _uiState.value.copy(downloadState = state)
                return@withContext state
            }
            is DownloadOutcome.Failure -> {
                val state = UpdateDownloadState.Failed(dlOutcome.reason, isInterrupted = dlOutcome.isInterrupted)
                _uiState.value = _uiState.value.copy(downloadState = state)
                return@withContext state
            }
            is DownloadOutcome.Success -> dlOutcome.file
        }

        _uiState.value = _uiState.value.copy(downloadState = UpdateDownloadState.Verifying)
        val verification = ApkVerifier.verifyDownloadedApk(
            apkFile = downloadedFile,
            manifest = manifest,
            installedVersionCode = installedVersionCode.toLong(),
            expectedPackageName = context.packageName,
            inspector = inspector
        )

        when (verification) {
            is ApkVerificationResult.Invalid -> {
                // Never install a corrupted, mismatched, or tampered APK
                runCatching { downloadedFile.delete() }
                val fail = UpdateDownloadState.Failed(verification.reason, isInterrupted = false)
                _uiState.value = _uiState.value.copy(downloadState = fail)
                fail
            }
            is ApkVerificationResult.Valid -> {
                store.pendingTargetVersionCode = manifest.versionCode
                store.pendingTargetCommit = manifest.commit
                val state = if (canRequestPackageInstalls()) {
                    UpdateDownloadState.ReadyToInstall(downloadedFile.absolutePath, manifest.versionName)
                } else {
                    UpdateDownloadState.PermissionRequired(
                        apkPath = downloadedFile.absolutePath,
                        reason = "Android requires permission for QuizPilot to open the system installer for this verified update."
                    )
                }
                _uiState.value = _uiState.value.copy(
                    downloadState = state,
                    hasInstallPermission = canRequestPackageInstalls()
                )
                state
            }
        }
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            null
        }
    }

    fun launchSystemInstaller(apkPath: String): Boolean {
        val apkFile = File(apkPath)
        if (!apkFile.exists()) {
            _uiState.value = _uiState.value.copy(
                downloadState = UpdateDownloadState.Failed("Verified APK file is no longer available. Download again.")
            )
            return false
        }
        if (!canRequestPackageInstalls()) {
            _uiState.value = _uiState.value.copy(
                downloadState = UpdateDownloadState.PermissionRequired(
                    apkPath = apkPath,
                    reason = "Allow 'Install unknown apps' for QuizPilot so Android can show the standard update confirmation screen."
                ),
                hasInstallPermission = false
            )
            return false
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.update_fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrElse { ex ->
            _uiState.value = _uiState.value.copy(
                downloadState = UpdateDownloadState.Failed("Could not launch Android installer: ${ex.message ?: "error"}")
            )
            false
        }
    }

    private fun fetchUpdateManifest(): UpdateManifest? {
        val url = BuildConfig.UPDATE_MANIFEST_URL
        if (!SourceChangeFilter.isTrustedHttpsUrl(url)) return null
        val resp = HttpClientGateway.get(url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
        if (resp.statusCode !in 200..299) return null
        return parseManifestJson(resp.body)
    }

    private fun fetchRelevantSourceChanges(): SourceChangeReport? {
        val commitsUrl = "https://api.github.com/repos/${UpdateConfig.REPO_OWNER}/${UpdateConfig.REPO_NAME}/commits?sha=${UpdateConfig.BRANCH}&per_page=8"
        if (!SourceChangeFilter.isTrustedHttpsUrl(commitsUrl)) return null
        val resp = HttpClientGateway.get(
            url = commitsUrl,
            headers = mapOf("Accept" to "application/vnd.github+json"),
            connectTimeoutMs = 4500,
            readTimeoutMs = 6000
        )
        if (resp.statusCode !in 200..299) return null
        val arr = runCatching { JSONArray(resp.body) }.getOrNull() ?: return null
        if (arr.length() == 0) return null

        val latestSha = arr.optJSONObject(0)?.optString("sha")?.trim().orEmpty()
        var latestRelevantSha = ""
        val relevantFiles = mutableListOf<String>()
        var anyCommitInspected = false

        val inspectCount = arr.length().coerceAtMost(4)
        for (i in 0 until inspectCount) {
            val sha = arr.optJSONObject(i)?.optString("sha")?.trim().orEmpty()
            if (sha.isEmpty()) continue
            val detailUrl = "https://api.github.com/repos/${UpdateConfig.REPO_OWNER}/${UpdateConfig.REPO_NAME}/commits/$sha"
            val detailResp = HttpClientGateway.get(
                url = detailUrl,
                headers = mapOf("Accept" to "application/vnd.github+json"),
                connectTimeoutMs = 4000,
                readTimeoutMs = 5000
            )
            if (detailResp.statusCode !in 200..299) continue
            anyCommitInspected = true
            val filesArr = runCatching { JSONObject(detailResp.body).optJSONArray("files") }.getOrNull() ?: continue
            val changedNames = buildList {
                for (f in 0 until filesArr.length()) {
                    val name = filesArr.optJSONObject(f)?.optString("filename")?.trim().orEmpty()
                    if (name.isNotEmpty()) add(name)
                }
            }
            val rel = SourceChangeFilter.filterRelevant(changedNames)
            if (rel.isNotEmpty()) {
                if (latestRelevantSha.isEmpty()) latestRelevantSha = sha
                relevantFiles.addAll(rel)
            }
        }

        val distinctRel = relevantFiles.distinct()
        val ignoredOnly = anyCommitInspected && distinctRel.isEmpty()
        return SourceChangeReport(
            latestCommitSha = latestSha,
            latestRelevantCommitSha = latestRelevantSha,
            changedRelevantFiles = distinctRel,
            ignoredOnly = ignoredOnly,
            summary = if (ignoredOnly) {
                "Documentation or non-app changes only (ignored)"
            } else {
                SourceChangeFilter.summarizeChangedFiles(distinctRel)
            }
        )
    }

    companion object {
        fun parseManifestJson(rawJson: String): UpdateManifest? {
            return runCatching {
                val obj = JSONObject(rawJson)
                UpdateManifest(
                    status = obj.optString("status", "").trim(),
                    commit = obj.optString("commit", "").trim(),
                    versionCode = obj.optInt("versionCode", 0),
                    versionName = obj.optString("versionName", "").trim(),
                    apkUrl = obj.optString("apkUrl", "").trim(),
                    sha256 = obj.optString("sha256", "").trim(),
                    buildTimestamp = obj.optString("buildTimestamp", "").trim(),
                    changedFilesSummary = obj.optString("changedFilesSummary", "").trim(),
                    description = obj.optString("description", "").trim()
                )
            }.getOrNull()
        }
    }
}
