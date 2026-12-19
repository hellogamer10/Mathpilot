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
 * Coordinates source-change monitoring (GitHub Compare + Commits API), GitHub Actions build status
 * tracking, verified `update-manifest.json` evaluation, streaming ZIP/APK downloads, safe single-APK
 * extraction, cryptographic/signing verification, Android PackageInstaller launching, and
 * post-update health verification.
 *
 * Guarantees:
 * - Tracks installed commit, latest repo source commit, latest built commit, installed versionCode,
 *   and available APK versionCode independently (never compares commit SHA against versionCode).
 * - Never displays "Up to date" when relevant source commits differ from the installed build.
 * - Never offers an update for raw, pending, building, failed, or unverified artifacts.
 * - Never passes a ZIP archive directly to Android's package installer.
 * - Never interrupts active question solving.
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
            latestSourceCommit = store.latestSourceCommit,
            latestRelevantCommit = store.lastRelevantCommit,
            latestBuiltCommit = store.latestBuiltCommit,
            changedFileCount = store.lastChangedFileCount,
            changedFilesSummary = store.lastChangedFilesSummary,
            lastCheckAtMillis = store.lastCheckAtMillis,
            postUpdateStatus = store.postUpdateStatus,
            postUpdateMessage = store.postUpdateMessage,
            lastCleanupSummary = store.lastCleanupSummary,
            hasInstallPermission = canRequestPackageInstalls(),
            githubBuildStatus = store.lastGithubBuildStatus,
            promptDecisionReason = store.lastPromptDecisionReason,
            installedCertSha256 = ApkVerifier.formatCertsForDisplay(
                runCatching { inspector.getInstalledSigningCertSha256Set() }.getOrDefault(emptySet())
            )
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
     * Checks GitHub repository source changes, GitHub Actions run state, and `update-manifest.json`.
     */
    suspend fun checkForUpdates(
        manual: Boolean,
        offlineOnlyMode: Boolean,
        isActivelySolving: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): UpdateUiState = withContext(Dispatchers.IO) {
        if (offlineOnlyMode) {
            val reason = "Offline mode is enabled; no network update check was performed."
            store.lastPromptDecisionReason = reason
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = UpdateBuildStatus.OFFLINE_SKIPPED,
                statusDetail = "Offline mode active. Switch to Online mode to check for updates.",
                promptDecisionReason = reason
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
            val reason = "Device is offline; update prompt skipped."
            store.lastPromptDecisionReason = reason
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = UpdateBuildStatus.OFFLINE_SKIPPED,
                statusDetail = detail,
                lastCheckAtMillis = store.lastCheckAtMillis,
                promptDecisionReason = reason
            )
            _uiState.value = next
            return@withContext next
        }

        _uiState.value = _uiState.value.copy(
            isChecking = true,
            statusDetail = "Checking GitHub source changes, Actions build status & manifest..."
        )

        // 1. Monitor relevant source changes (Compare API preferred, Commits API fallback)
        val sourceReport = fetchRelevantSourceChanges()
        if (sourceReport != null) {
            store.latestSourceCommit = sourceReport.latestCommitSha
            if (sourceReport.latestRelevantCommitSha.isNotBlank()) {
                store.lastRelevantCommit = sourceReport.latestRelevantCommitSha
            }
            store.lastChangedFileCount = sourceReport.changedFileCount
            store.lastChangedFilesSummary = sourceReport.summary
        }

        // 2. Inspect GitHub Actions workflow run status (real running/failed/success state)
        val targetCommitForActions = sourceReport?.latestRelevantCommitSha?.ifBlank { sourceReport.latestCommitSha }
            ?: sourceReport?.latestCommitSha.orEmpty()
        val actionsRun = fetchLatestActionsRun(targetCommitForActions)
        val ghStatusLabel = actionsRun?.displayLabel ?: "Unavailable"
        store.lastGithubBuildStatus = ghStatusLabel

        // 3. Fetch explicit machine-readable build manifest (`update-manifest.json`)
        val manifestResult = fetchUpdateManifest()
        if (manifestResult == null) {
            // Even when manifest is unavailable, report real source changes or build state accurately
            val hasSourceChange = sourceReport != null &&
                !sourceReport.ignoredOnly &&
                (sourceReport.latestRelevantCommitSha.isNotBlank() &&
                    !commitsMatch(sourceReport.latestRelevantCommitSha, installedSourceCommit))
            val status = when {
                actionsRun?.isRunning == true -> UpdateBuildStatus.BUILDING
                actionsRun?.isCompletedFailure == true -> UpdateBuildStatus.BUILD_FAILED
                hasSourceChange -> UpdateBuildStatus.SOURCE_CHANGES_DETECTED
                else -> UpdateBuildStatus.ERROR
            }
            val detail = when (status) {
                UpdateBuildStatus.BUILDING -> "Source changes detected and GitHub Actions build is running (manifest not published yet)."
                UpdateBuildStatus.BUILD_FAILED -> "GitHub Actions build failed${if (actionsRun?.errorSummary?.isNotBlank() == true) ": ${actionsRun.errorSummary}" else "."} Update manifest could not be fetched."
                UpdateBuildStatus.SOURCE_CHANGES_DETECTED -> "Source changes detected — waiting for build. (update-manifest.json unavailable.)"
                else -> "Could not fetch update-manifest.json from GitHub."
            }
            val reason = "Manifest unavailable; update prompt suppressed until a verified manifest is published."
            store.lastPromptDecisionReason = reason
            val next = _uiState.value.copy(
                isChecking = false,
                buildStatus = status,
                statusDetail = detail,
                latestSourceCommit = sourceReport?.latestCommitSha.orEmpty().ifBlank { store.latestSourceCommit },
                latestRelevantCommit = sourceReport?.latestRelevantCommitSha.orEmpty().ifBlank { store.lastRelevantCommit },
                changedFileCount = sourceReport?.changedFileCount ?: store.lastChangedFileCount,
                changedFilesSummary = sourceReport?.summary.orEmpty().ifBlank { store.lastChangedFilesSummary },
                githubBuildStatus = ghStatusLabel,
                manifestStatus = "Unavailable",
                apkAvailable = false,
                promptDecisionReason = reason,
                buildErrorDetail = actionsRun?.errorSummary.orEmpty(),
                buildRunUrl = actionsRun?.htmlUrl.orEmpty()
            )
            _uiState.value = next
            return@withContext next
        }

        store.lastCheckAtMillis = nowMillis
        store.latestBuiltCommit = manifestResult.commit
        store.saveCachedManifest(manifestResult)

        val evaluation = evaluateManifestReadiness(
            manifest = manifestResult,
            sourceReport = sourceReport,
            actionsRun = actionsRun,
            installedVersionCode = installedVersionCode,
            installedSourceCommit = installedSourceCommit
        )

        val isUpdateAvailable = evaluation.buildStatus == UpdateBuildStatus.UPDATE_AVAILABLE
        val dismissedForCommit = !manual && commitsMatch(store.dismissedCommit, manifestResult.commit)
        val shouldShowDialog = isUpdateAvailable && !dismissedForCommit
        val showNow = shouldShowDialog && !isActivelySolving
        if (shouldShowDialog && isActivelySolving) {
            deferredDialogManifest = manifestResult
        }

        val finalPromptReason = when {
            showNow -> evaluation.promptReason
            shouldShowDialog && isActivelySolving -> "${evaluation.promptReason} Dialog deferred until active question solving finishes."
            isUpdateAvailable && dismissedForCommit -> "${evaluation.promptReason} Prompt hidden because you tapped Later for this commit."
            else -> evaluation.promptReason
        }
        store.lastPromptDecisionReason = finalPromptReason

        // Preserve live source commit & changed files without letting a stale manifest overwrite them
        val resolvedLatestSourceCommit = sourceReport?.latestCommitSha?.ifBlank {
            sourceReport.latestRelevantCommitSha
        } ?: store.latestSourceCommit
        val resolvedLatestRelevantCommit = when {
            sourceReport?.latestRelevantCommitSha?.isNotBlank() == true -> sourceReport.latestRelevantCommitSha
            sourceReport?.ignoredOnly == true -> manifestResult.commit
            sourceReport?.latestCommitSha?.isNotBlank() == true -> sourceReport.latestCommitSha
            else -> manifestResult.commit
        }
        val sourceDiffersFromManifest = resolvedLatestRelevantCommit.isNotBlank() &&
            manifestResult.commit.isNotBlank() &&
            !commitsMatch(resolvedLatestRelevantCommit, manifestResult.commit)
        val resolvedChangedFileCount = when {
            sourceDiffersFromManifest && sourceReport != null -> sourceReport.changedFileCount
            sourceReport != null && sourceReport.changedFileCount > 0 -> sourceReport.changedFileCount
            manifestResult.changedFileCount > 0 -> manifestResult.changedFileCount
            else -> 0
        }
        val resolvedChangedSummary = when {
            sourceDiffersFromManifest && sourceReport != null && sourceReport.summary.isNotBlank() -> sourceReport.summary
            sourceReport?.ignoredOnly == true -> sourceReport.summary
            sourceReport?.summary?.isNotBlank() == true && !sourceReport.summary.startsWith("No relevant") -> sourceReport.summary
            manifestResult.changedFilesSummary.isNotBlank() -> manifestResult.changedFilesSummary
            else -> store.lastChangedFilesSummary
        }

        val apkDeclaredAvailable = isUpdateAvailable || (manifestResult.isReady && manifestResult.resolvedArtifactUrl.isNotBlank())
        val artifactFormatLabel = when {
            manifestResult.isZipArtifact -> "ZIP (single APK)"
            manifestResult.isLegacyApkArtifact -> "APK (direct)"
            manifestResult.artifactFormat.isBlank() -> "Unknown"
            else -> manifestResult.artifactFormat.uppercase()
        }

        val installedCertSet = runCatching {
            ApkVerifier.normalizeSet(
                inspector.getInstalledSigningCertSha256Set() + inspector.getInstalledSigningHistorySha256Set()
            )
        }.getOrDefault(emptySet())
        val installedCertDisplay = ApkVerifier.formatCertsForDisplay(
            runCatching { inspector.getInstalledSigningCertSha256Set() }.getOrDefault(emptySet())
        )
        val manifestCertNorm = ApkVerifier.normalizeHex(manifestResult.signingCertificate)
        val expectedCertDisplay = manifestCertNorm.ifBlank { installedCertDisplay }
        val preCheckCertMatch: Boolean? = if (manifestCertNorm.isNotBlank() && installedCertSet.isNotEmpty() && SourceChangeFilter.isValidSha256Hex(manifestCertNorm)) {
            ApkVerifier.matchesAnyConstantTime(manifestCertNorm, installedCertSet)
        } else {
            null
        }
        val signingStatusText = when {
            preCheckCertMatch == false -> "WARNING: Manifest cert mismatches installed app"
            preCheckCertMatch == true -> "Manifest cert matches installed app (APK pending)"
            manifestCertNorm.isNotBlank() -> "Manifest cert pinned (APK pending)"
            else -> "Verified against installed app on download"
        }
        val preCheckFailureText = if (preCheckCertMatch == false) {
            "Published update cert (${ApkVerifier.shortFingerprint(manifestCertNorm)}) differs from installed app (${ApkVerifier.shortFingerprint(installedCertSet.first())}). Android requires matching signing keys to update without uninstalling."
        } else {
            ""
        }

        val next = _uiState.value.copy(
            isChecking = false,
            buildStatus = evaluation.buildStatus,
            statusDetail = evaluation.detail,
            latestSourceCommit = resolvedLatestSourceCommit,
            latestRelevantCommit = resolvedLatestRelevantCommit,
            latestBuiltCommit = manifestResult.commit,
            changedFileCount = resolvedChangedFileCount,
            changedFilesSummary = resolvedChangedSummary,
            lastCheckAtMillis = nowMillis,
            availableManifest = if (isUpdateAvailable) manifestResult else null,
            showUpdateDialog = showNow,
            hasInstallPermission = canRequestPackageInstalls(),
            githubBuildStatus = ghStatusLabel,
            manifestStatus = manifestResult.status.ifBlank { "empty" },
            artifactFormat = artifactFormatLabel,
            apkAvailable = apkDeclaredAvailable,
            availableVersionCode = if (manifestResult.versionCode > 0) manifestResult.versionCode else null,
            checksumVerificationStatus = if (evaluation.manifestChecksumValid) "Manifest checksum valid (download pending)" else "Invalid / missing",
            signingVerificationStatus = signingStatusText,
            promptDecisionReason = finalPromptReason,
            buildErrorDetail = actionsRun?.errorSummary.orEmpty(),
            buildRunUrl = actionsRun?.htmlUrl.orEmpty(),
            installedCertSha256 = installedCertDisplay,
            expectedCertSha256 = expectedCertDisplay,
            certificateMatches = preCheckCertMatch,
            verificationFailureReason = preCheckFailureText
        )
        _uiState.value = next
        next
    }

    internal data class ManifestEvaluation(
        val buildStatus: UpdateBuildStatus,
        val detail: String,
        val promptReason: String,
        val manifestChecksumValid: Boolean = false
    )

    internal fun evaluateManifestReadiness(
        manifest: UpdateManifest,
        sourceReport: SourceChangeReport?,
        actionsRun: GitHubActionsRunStatus? = null,
        installedVersionCode: Int,
        installedSourceCommit: String
    ): ManifestEvaluation {
        val latestRepoSha = sourceReport?.latestCommitSha.orEmpty()
        val latestRelevantSha = sourceReport?.latestRelevantCommitSha.orEmpty()
        val hasTrackedInstalledCommit = installedSourceCommit.isNotBlank() &&
            !installedSourceCommit.equals("local-dev", ignoreCase = true)

        val relevantCommitDiffersFromInstalled = sourceReport != null &&
            !sourceReport.ignoredOnly &&
            latestRelevantSha.isNotBlank() &&
            (!hasTrackedInstalledCommit || !commitsMatch(latestRelevantSha, installedSourceCommit))

        val relevantCommitDiffersFromManifest = sourceReport != null &&
            !sourceReport.ignoredOnly &&
            latestRelevantSha.isNotBlank() &&
            manifest.commit.isNotBlank() &&
            !commitsMatch(latestRelevantSha, manifest.commit)

        val headCommitUninspectedDiffersFromInstalled = sourceReport != null &&
            !sourceReport.detailsComplete &&
            !sourceReport.ignoredOnly &&
            latestRepoSha.isNotBlank() &&
            hasTrackedInstalledCommit &&
            !commitsMatch(latestRepoSha, installedSourceCommit)

        val targetCommit = latestRelevantSha.ifBlank { latestRepoSha }
        val runMatchesTarget = actionsRun != null &&
            targetCommit.isNotBlank() &&
            commitsMatch(actionsRun.headSha, targetCommit)
        val runMatchesManifest = actionsRun != null &&
            manifest.commit.isNotBlank() &&
            commitsMatch(actionsRun.headSha, manifest.commit)

        val sameManifestCommit = hasTrackedInstalledCommit &&
            commitsMatch(manifest.commit, installedSourceCommit)
        val manifestIsStrictlyNewer = !sameManifestCommit && manifest.versionCode > installedVersionCode

        // 1. Live GitHub Actions build state for the target commit takes priority over stale manifests
        if (actionsRun != null && actionsRun.isRunning && (runMatchesTarget || !manifestIsStrictlyNewer)) {
            val shaLabel = actionsRun.headSha.take(12).ifBlank { targetCommit.take(12) }
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.BUILDING,
                detail = "Build in progress for commit $shaLabel. No update will be offered until verification completes.",
                promptReason = "No prompt: GitHub Actions build is currently ${actionsRun.status} for $shaLabel."
            )
        }
        if (actionsRun != null && actionsRun.isCompletedFailure && (runMatchesTarget || runMatchesManifest) && !manifestIsStrictlyNewer) {
            val errSuffix = if (actionsRun.errorSummary.isNotBlank()) " — ${actionsRun.errorSummary}" else ""
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.BUILD_FAILED,
                detail = "Latest build failed (${actionsRun.conclusion})$errSuffix. Update blocked until a verified build succeeds.",
                promptReason = "No prompt: GitHub Actions build failed (${actionsRun.conclusion}) for ${actionsRun.headSha.take(12)}."
            )
        }

        // 2. Explicit manifest non-ready states
        if (manifest.isBuilding) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.BUILDING,
                detail = "Source changes detected, and the signed APK build is still running.",
                promptReason = "No prompt: manifest status is \"${manifest.status}\"."
            )
        }
        if (manifest.isFailed) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.BUILD_FAILED,
                detail = "The latest build failed. No update will be offered until a verified build passes.",
                promptReason = "No prompt: manifest reports failed build status."
            )
        }
        if (manifest.isIncomplete) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.INCOMPLETE,
                detail = "Latest build artifacts are incomplete. Waiting for a verified release.",
                promptReason = "No prompt: manifest reports incomplete build artifacts."
            )
        }
        if (manifest.isNotPublished) {
            return if (relevantCommitDiffersFromInstalled || headCommitUninspectedDiffersFromInstalled) {
                val sha = targetCommit.take(12)
                ManifestEvaluation(
                    buildStatus = UpdateBuildStatus.SOURCE_CHANGES_DETECTED,
                    detail = "Source changes detected — waiting for build. (Commit $sha has no published APK yet.)",
                    promptReason = "No prompt: source commit $sha differs from installed ${installedSourceCommit.take(12)}, but no build has been published."
                )
            } else {
                ManifestEvaluation(
                    buildStatus = UpdateBuildStatus.NOT_PUBLISHED,
                    detail = "No verified update APK has been published yet.",
                    promptReason = "No prompt: no published update manifest exists."
                )
            }
        }
        if (!manifest.isReady) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.INCOMPLETE,
                detail = "Update manifest status \"${manifest.status}\" is not ready for installation.",
                promptReason = "No prompt: manifest status \"${manifest.status}\" is not \"ready\"."
            )
        }

        // 3. Manifest says ready — validate required fields strictly
        if (manifest.commit.isBlank() || manifest.buildTimestamp.isBlank()) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.INCOMPLETE,
                detail = "Update manifest is missing commit SHA or build timestamp.",
                promptReason = "No prompt: manifest is missing commit SHA or buildTimestamp."
            )
        }
        if (!manifest.hasValidFormat) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.INCOMPLETE,
                detail = "Update manifest declares unsupported artifactFormat \"${manifest.artifactFormat}\".",
                promptReason = "No prompt: unsupported artifactFormat \"${manifest.artifactFormat}\"."
            )
        }
        val artifactUrl = manifest.resolvedArtifactUrl
        if (!SourceChangeFilter.isTrustedHttpsUrl(artifactUrl)) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.ERROR,
                detail = "Update blocked: artifact URL is not an HTTPS address on a trusted GitHub host.",
                promptReason = "No prompt: artifact URL failed trusted HTTPS allowlist."
            )
        }
        if (manifest.isZipArtifact) {
            if (!SourceChangeFilter.isValidSha256Hex(manifest.zipSha256)) {
                return ManifestEvaluation(
                    buildStatus = UpdateBuildStatus.INCOMPLETE,
                    detail = "ZIP update manifest is missing a valid zipSha256 checksum.",
                    promptReason = "No prompt: missing or invalid zipSha256 for ZIP artifact."
                )
            }
            if (!SourceChangeFilter.isValidSha256Hex(manifest.resolvedApkSha256)) {
                return ManifestEvaluation(
                    buildStatus = UpdateBuildStatus.INCOMPLETE,
                    detail = "ZIP update manifest is missing a valid apkSha256 checksum.",
                    promptReason = "No prompt: missing or invalid apkSha256 for extracted APK."
                )
            }
        } else if (!SourceChangeFilter.isValidSha256Hex(manifest.resolvedApkSha256)) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.INCOMPLETE,
                detail = "Update manifest is missing a valid SHA-256 checksum.",
                promptReason = "No prompt: missing or invalid APK SHA-256 checksum."
            )
        }

        // 4. Verified newer APK exists?
        if (manifestIsStrictlyNewer) {
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.UPDATE_AVAILABLE,
                detail = "Update available: v${manifest.versionName} (${manifest.shortCommit}) is ready to download.",
                promptReason = "Update prompt shown: verified build v${manifest.versionName} (versionCode ${manifest.versionCode}, commit ${manifest.shortCommit}) is newer than installed v$installedVersionName (versionCode $installedVersionCode, commit ${installedSourceCommit.take(12)}).",
                manifestChecksumValid = true
            )
        }

        // 5. Installed matches or exceeds manifest — NEVER show "Up to date" if newer relevant source commits exist!
        if (relevantCommitDiffersFromManifest || relevantCommitDiffersFromInstalled || headCommitUninspectedDiffersFromInstalled) {
            val pendingSha = latestRelevantSha.ifBlank { latestRepoSha }.take(12)
            val fileCount = sourceReport.changedFileCount
            val countSuffix = if (fileCount > 0) " ($fileCount changed files)" else ""
            val buildNote = if (!sourceReport.detailsComplete) {
                " Commit diff details could not be inspected; waiting for build confirmation."
            } else {
                ""
            }
            return ManifestEvaluation(
                buildStatus = UpdateBuildStatus.SOURCE_CHANGES_DETECTED,
                detail = "Source changes detected — waiting for build. Latest commit $pendingSha$countSuffix has no newer verified APK yet.$buildNote",
                promptReason = "No prompt: source commit $pendingSha differs from installed commit ${installedSourceCommit.take(12)} and built manifest commit ${manifest.shortCommit}, but no newer completed APK (versionCode > $installedVersionCode) is published yet.",
                manifestChecksumValid = true
            )
        }

        val docNote = if (sourceReport?.ignoredOnly == true) " (Documentation-only changes ignored.)" else ""
        return ManifestEvaluation(
            buildStatus = UpdateBuildStatus.UP_TO_DATE,
            detail = "QuizPilot v$installedVersionName is up to date.$docNote",
            promptReason = "No prompt: installed v$installedVersionName ($installedVersionCode, ${installedSourceCommit.take(12)}) matches the latest relevant source and verified build.$docNote",
            manifestChecksumValid = true
        )
    }

    fun cancelDownload() {
        downloadCancelled.set(true)
        activeDownloadJob?.cancel()
        _uiState.value = _uiState.value.copy(
            buildStatus = if (_uiState.value.availableManifest != null) UpdateBuildStatus.UPDATE_AVAILABLE else _uiState.value.buildStatus,
            downloadState = UpdateDownloadState.Cancelled
        )
    }

    /**
     * Full end-to-end download, ZIP checksum verification, safe single-APK extraction,
     * APK integrity/signature verification, and installer readiness pipeline.
     */
    suspend fun downloadAndVerifyUpdate(manifest: UpdateManifest): UpdateDownloadState = withContext(Dispatchers.IO) {
        if (!manifest.isReady) {
            val fail = UpdateDownloadState.Failed("Update is not marked ready in the build manifest.")
            _uiState.value = _uiState.value.copy(buildStatus = UpdateBuildStatus.INCOMPLETE, downloadState = fail)
            return@withContext fail
        }
        downloadCancelled.set(false)
        val isZip = manifest.isZipArtifact
        _uiState.value = _uiState.value.copy(
            showUpdateDialog = false,
            buildStatus = UpdateBuildStatus.DOWNLOADING,
            downloadState = UpdateDownloadState.Downloading(0L, -1L, 0f)
        )

        val dlOutcome = UpdateDownloader.downloadArtifact(
            url = manifest.resolvedArtifactUrl,
            filesDir = context.filesDir,
            isZipArchive = isZip,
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
                _uiState.value = _uiState.value.copy(
                    buildStatus = UpdateBuildStatus.UPDATE_AVAILABLE,
                    downloadState = state
                )
                return@withContext state
            }
            is DownloadOutcome.Failure -> {
                val state = UpdateDownloadState.Failed(dlOutcome.reason, isInterrupted = dlOutcome.isInterrupted)
                _uiState.value = _uiState.value.copy(
                    buildStatus = UpdateBuildStatus.ERROR,
                    downloadState = state,
                    promptDecisionReason = dlOutcome.reason
                )
                return@withContext state
            }
            is DownloadOutcome.Success -> dlOutcome.file
        }

        var apkWasExtracted = !isZip
        val apkToVerify: File = if (isZip) {
            // Verify ZIP SHA-256 before extracting anything
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.VERIFYING,
                downloadState = UpdateDownloadState.Verifying,
                apkExtracted = false,
                verificationFailureReason = ""
            )
            val zipChecksumFailure = ApkVerifier.verifyZipChecksum(downloadedFile, manifest.zipSha256)
            if (zipChecksumFailure != null) {
                runCatching { downloadedFile.delete() }
                val fail = UpdateDownloadState.Failed(zipChecksumFailure.reason, isInterrupted = false)
                _uiState.value = _uiState.value.copy(
                    buildStatus = UpdateBuildStatus.ERROR,
                    downloadState = fail,
                    checksumVerificationStatus = "FAILED (${zipChecksumFailure.errorCode})",
                    promptDecisionReason = zipChecksumFailure.reason,
                    apkExtracted = false,
                    verificationFailureReason = zipChecksumFailure.reason
                )
                return@withContext fail
            }

            // Safely extract exactly one APK into updater temp directory
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.EXTRACTING,
                downloadState = UpdateDownloadState.Extracting(downloadedFile.name)
            )
            val extractDir = UpdateDownloader.extractedDir(context.filesDir)
            when (val extractResult = SafeZipExtractor.extractSingleApk(
                zipFile = downloadedFile,
                targetDir = extractDir,
                expectedApkFilename = manifest.apkFilename
            )) {
                is SafeExtractResult.Failure -> {
                    runCatching { downloadedFile.delete() }
                    SafeZipExtractor.clearDirectory(extractDir)
                    val fail = UpdateDownloadState.Failed(extractResult.reason, isInterrupted = false)
                    _uiState.value = _uiState.value.copy(
                        buildStatus = UpdateBuildStatus.ERROR,
                        downloadState = fail,
                        checksumVerificationStatus = "ZIP verified; extraction FAILED (${extractResult.errorCode})",
                        promptDecisionReason = extractResult.reason,
                        apkExtracted = false,
                        verificationFailureReason = extractResult.reason
                    )
                    return@withContext fail
                }
                is SafeExtractResult.Success -> {
                    apkWasExtracted = true
                    extractResult.apkFile
                }
            }
        } else {
            downloadedFile
        }

        // Verify extracted (or legacy direct) APK checksum, manifest validity, package ID, versionCode, signing cert
        _uiState.value = _uiState.value.copy(
            buildStatus = UpdateBuildStatus.VERIFYING,
            downloadState = UpdateDownloadState.Verifying,
            apkExtracted = apkWasExtracted,
            verificationFailureReason = ""
        )
        val verification = ApkVerifier.verifyDownloadedApk(
            apkFile = apkToVerify,
            manifest = manifest,
            installedVersionCode = installedVersionCode.toLong(),
            expectedPackageName = context.packageName,
            inspector = inspector,
            apkExtracted = apkWasExtracted
        )

        when (verification) {
            is ApkVerificationResult.Invalid -> {
                // Never install a corrupted, mismatched, or tampered APK
                runCatching { apkToVerify.delete() }
                if (isZip) {
                    runCatching { downloadedFile.delete() }
                    SafeZipExtractor.clearDirectory(UpdateDownloader.extractedDir(context.filesDir))
                }
                val isSigFailure = verification.errorCode.contains("SIGNATURE") || verification.errorCode.contains("CERT")
                val diag = verification.diagnostics
                val fail = UpdateDownloadState.Failed(verification.reason, isInterrupted = false)
                _uiState.value = _uiState.value.copy(
                    buildStatus = UpdateBuildStatus.ERROR,
                    downloadState = fail,
                    checksumVerificationStatus = if (isSigFailure) "Passed" else "FAILED (${verification.errorCode})",
                    signingVerificationStatus = if (isSigFailure) "FAILED (${verification.errorCode})" else _uiState.value.signingVerificationStatus,
                    promptDecisionReason = verification.reason,
                    installedCertSha256 = diag.installedCertSha256.ifBlank { _uiState.value.installedCertSha256 },
                    updateCertSha256 = diag.updateCertSha256,
                    expectedCertSha256 = diag.expectedCertSha256.ifBlank { _uiState.value.expectedCertSha256 },
                    apkExtracted = diag.apkExtracted,
                    packageIdsMatch = diag.packageIdsMatch,
                    certificateMatches = diag.certificateMatches,
                    signatureSchemesDetected = diag.signatureSchemesDetected,
                    verificationFailureReason = diag.failureReason.ifBlank { verification.reason }
                )
                fail
            }
            is ApkVerificationResult.Valid -> {
                store.pendingTargetVersionCode = manifest.versionCode
                store.pendingTargetCommit = manifest.commit
                val diag = verification.diagnostics
                val state = if (canRequestPackageInstalls()) {
                    UpdateDownloadState.ReadyToInstall(apkToVerify.absolutePath, manifest.versionName)
                } else {
                    UpdateDownloadState.PermissionRequired(
                        apkPath = apkToVerify.absolutePath,
                        reason = "Android requires permission for QuizPilot to open the system installer for this verified update."
                    )
                }
                _uiState.value = _uiState.value.copy(
                    buildStatus = UpdateBuildStatus.INSTALL_READY,
                    downloadState = state,
                    hasInstallPermission = canRequestPackageInstalls(),
                    checksumVerificationStatus = if (isZip) "Verified (ZIP + APK SHA-256)" else "Verified (APK SHA-256)",
                    signingVerificationStatus = "Verified (matches installed app)",
                    apkAvailable = true,
                    installedCertSha256 = diag.installedCertSha256.ifBlank { _uiState.value.installedCertSha256 },
                    updateCertSha256 = diag.updateCertSha256,
                    expectedCertSha256 = diag.expectedCertSha256.ifBlank { _uiState.value.expectedCertSha256 },
                    apkExtracted = diag.apkExtracted,
                    packageIdsMatch = diag.packageIdsMatch,
                    certificateMatches = diag.certificateMatches,
                    signatureSchemesDetected = diag.signatureSchemesDetected,
                    verificationFailureReason = ""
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

    /**
     * Hands a verified extracted `.apk` file to the official Android Package Installer via
     * `FileProvider`. Strictly refuses `.zip` or non-APK paths.
     */
    fun launchSystemInstaller(apkPath: String): Boolean {
        val apkFile = File(apkPath)
        if (!apkFile.name.lowercase().endsWith(".apk")) {
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.ERROR,
                downloadState = UpdateDownloadState.Failed(
                    "Refused to pass non-APK archive (${apkFile.name}) to Android Package Installer."
                )
            )
            return false
        }
        if (!apkFile.exists()) {
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.ERROR,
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
        val versionLabel = (_uiState.value.downloadState as? UpdateDownloadState.ReadyToInstall)?.versionName
            ?: _uiState.value.availableManifest?.versionName.orEmpty()
        _uiState.value = _uiState.value.copy(
            buildStatus = UpdateBuildStatus.INSTALLING,
            downloadState = UpdateDownloadState.Installing(apkPath, versionLabel)
        )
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
                buildStatus = UpdateBuildStatus.INSTALL_READY,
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

    private fun fetchLatestActionsRun(targetCommitSha: String): GitHubActionsRunStatus? {
        val url = "https://api.github.com/repos/${UpdateConfig.REPO_OWNER}/${UpdateConfig.REPO_NAME}/actions/runs?branch=${UpdateConfig.BRANCH}&per_page=5"
        if (!SourceChangeFilter.isTrustedHttpsUrl(url)) return null
        val resp = HttpClientGateway.get(
            url = url,
            headers = mapOf("Accept" to "application/vnd.github+json"),
            connectTimeoutMs = 4500,
            readTimeoutMs = 6000
        )
        if (resp.statusCode !in 200..299) return null
        return parseActionsRunsJson(resp.body, targetCommitSha)
    }

    private fun fetchRelevantSourceChanges(): SourceChangeReport? {
        val commitsUrl = "https://api.github.com/repos/${UpdateConfig.REPO_OWNER}/${UpdateConfig.REPO_NAME}/commits?sha=${UpdateConfig.BRANCH}&per_page=20"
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
        if (latestSha.isEmpty()) return null

        // Preferred: single Compare API call when installed commit is known (accurately lists all 19+ files)
        if (installedSourceCommit.isNotBlank() &&
            !installedSourceCommit.equals("local-dev", ignoreCase = true) &&
            !commitsMatch(installedSourceCommit, latestSha)
        ) {
            val compareUrl = "https://api.github.com/repos/${UpdateConfig.REPO_OWNER}/${UpdateConfig.REPO_NAME}/compare/$installedSourceCommit...$latestSha"
            if (SourceChangeFilter.isTrustedHttpsUrl(compareUrl)) {
                val compareResp = HttpClientGateway.get(
                    url = compareUrl,
                    headers = mapOf("Accept" to "application/vnd.github+json"),
                    connectTimeoutMs = 4500,
                    readTimeoutMs = 6000
                )
                if (compareResp.statusCode in 200..299) {
                    val compareReport = parseCompareJson(compareResp.body, latestSha)
                    if (compareReport != null) return compareReport
                }
            }
        }

        // Fallback: inspect up to 8 individual commits
        var latestRelevantSha = ""
        val relevantFiles = mutableListOf<String>()
        var anyCommitInspected = false

        val inspectCount = arr.length().coerceAtMost(8)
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
            } else if (!anyCommitInspected) {
                "Commit diff unavailable (API limit or network error)"
            } else {
                SourceChangeFilter.summarizeChangedFiles(distinctRel)
            },
            changedFileCount = distinctRel.size,
            detailsComplete = anyCommitInspected
        )
    }

    companion object {
        /**
         * Compares two commit SHAs supporting exact full 40-char matches as well as abbreviated
         * prefixes (>= 7 hex characters, e.g. `c24484e9998e` vs full SHA).
         */
        fun commitsMatch(a: String, b: String): Boolean {
            val na = a.trim().lowercase()
            val nb = b.trim().lowercase()
            if (na.isEmpty() || nb.isEmpty()) return false
            if (na == nb) return true
            val minLen = minOf(na.length, nb.length)
            return minLen >= 7 && (na.startsWith(nb) || nb.startsWith(na))
        }

        fun parseCompareJson(rawJson: String, latestSha: String): SourceChangeReport? {
            return runCatching {
                val obj = JSONObject(rawJson)
                val filesArr = obj.optJSONArray("files") ?: JSONArray()
                val allNames = buildList {
                    for (i in 0 until filesArr.length()) {
                        val name = filesArr.optJSONObject(i)?.optString("filename")?.trim().orEmpty()
                        if (name.isNotEmpty()) add(name)
                    }
                }
                val relevant = SourceChangeFilter.filterRelevant(allNames)
                val ignoredOnly = allNames.isNotEmpty() && relevant.isEmpty()
                val effectiveRelevantSha = if (relevant.isNotEmpty()) latestSha else ""
                val summary = if (ignoredOnly) {
                    "Documentation or non-app changes only (ignored)"
                } else {
                    SourceChangeFilter.summarizeChangedFiles(relevant)
                }
                SourceChangeReport(
                    latestCommitSha = latestSha,
                    latestRelevantCommitSha = effectiveRelevantSha,
                    changedRelevantFiles = relevant,
                    ignoredOnly = ignoredOnly,
                    summary = summary,
                    changedFileCount = relevant.size,
                    detailsComplete = true
                )
            }.getOrNull()
        }

        fun parseActionsRunsJson(rawJson: String, targetCommitSha: String): GitHubActionsRunStatus? {
            return runCatching {
                val obj = JSONObject(rawJson)
                val runs = obj.optJSONArray("workflow_runs") ?: return null
                if (runs.length() == 0) {
                    return GitHubActionsRunStatus(status = "none", conclusion = "", headSha = "")
                }
                var chosen: JSONObject? = null
                if (targetCommitSha.isNotBlank()) {
                    for (i in 0 until runs.length()) {
                        val run = runs.optJSONObject(i) ?: continue
                        val sha = run.optString("head_sha", "").trim()
                        if (commitsMatch(sha, targetCommitSha)) {
                            chosen = run
                            break
                        }
                    }
                }
                val runObj = chosen ?: runs.optJSONObject(0) ?: return null
                val status = runObj.optString("status", "").trim()
                val conclusion = if (runObj.isNull("conclusion")) "" else runObj.optString("conclusion", "").trim()
                val headSha = runObj.optString("head_sha", "").trim()
                val htmlUrl = runObj.optString("html_url", "").trim()
                val runNumber = runObj.optInt("run_number", 0)
                val name = runObj.optString("display_title", runObj.optString("name", "")).trim()
                val updatedAt = runObj.optString("updated_at", "").trim()
                val errSummary = if (status.equals("completed", true) && !conclusion.equals("success", true)) {
                    "Run #$runNumber $conclusion${if (name.isNotBlank()) " ($name)" else ""}"
                } else {
                    ""
                }
                GitHubActionsRunStatus(
                    status = status,
                    conclusion = conclusion,
                    headSha = headSha,
                    htmlUrl = htmlUrl,
                    runNumber = runNumber,
                    displayName = name,
                    updatedAt = updatedAt,
                    errorSummary = errSummary
                )
            }.getOrNull()
        }

        fun parseManifestJson(rawJson: String): UpdateManifest? {
            return runCatching {
                val obj = JSONObject(rawJson)
                val legacyApkUrl = obj.optString("apkUrl", "").trim()
                val artifactUrl = obj.optString("artifactUrl", "").trim().ifBlank { legacyApkUrl }
                val legacySha256 = obj.optString("sha256", "").trim()
                val apkSha256 = obj.optString("apkSha256", "").trim().ifBlank { legacySha256 }
                val zipSha256 = obj.optString("zipSha256", "").trim()
                val rawFormat = obj.optString("artifactFormat", "").trim()
                val inferredFormat = when {
                    rawFormat.isNotBlank() -> rawFormat.lowercase()
                    artifactUrl.substringBefore('?').endsWith(".zip", ignoreCase = true) || zipSha256.isNotBlank() -> "zip"
                    else -> "apk"
                }
                UpdateManifest(
                    status = obj.optString("status", "").trim(),
                    commit = obj.optString("commit", "").trim(),
                    versionCode = obj.optInt("versionCode", 0),
                    versionName = obj.optString("versionName", "").trim(),
                    apkUrl = legacyApkUrl.ifBlank { if (inferredFormat == "apk") artifactUrl else "" },
                    sha256 = legacySha256.ifBlank { apkSha256 },
                    buildTimestamp = obj.optString("buildTimestamp", "").trim(),
                    changedFilesSummary = obj.optString("changedFilesSummary", "").trim(),
                    description = obj.optString("description", "").trim(),
                    artifactFormat = inferredFormat,
                    apkFilename = obj.optString("apkFilename", "").trim(),
                    artifactUrl = artifactUrl,
                    zipSha256 = zipSha256,
                    apkSha256 = apkSha256,
                    signingCertificate = obj.optString("signingCertificate", "").trim(),
                    changedFileCount = obj.optInt("changedFileCount", 0)
                )
            }.getOrNull()
        }
    }
}
