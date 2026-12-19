package com.example.ui.components

import android.text.format.DateFormat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.MonoFontFamily
import com.example.updater.PostUpdateVerificationStatus
import com.example.updater.UpdateBuildStatus
import com.example.updater.UpdateDownloadState
import com.example.updater.UpdateManifest
import com.example.updater.UpdateUiState
import java.util.Date

@Composable
fun AppUpdatesSectionCard(
    updateState: UpdateUiState,
    offlineOnlyMode: Boolean,
    onCheckForUpdates: () -> Unit,
    onAutoCheckChange: (Boolean) -> Unit,
    onDownloadUpdate: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallVerifiedApk: (String) -> Unit,
    onRequestInstallPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showPermissionRationale by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(true) }

    val statusColor = when (updateState.buildStatus) {
        UpdateBuildStatus.UPDATE_AVAILABLE,
        UpdateBuildStatus.BUILD_READY,
        UpdateBuildStatus.INSTALL_READY -> MaterialTheme.colorScheme.tertiary
        UpdateBuildStatus.BUILD_FAILED,
        UpdateBuildStatus.ERROR -> MaterialTheme.colorScheme.error
        UpdateBuildStatus.SOURCE_CHANGES_DETECTED,
        UpdateBuildStatus.BUILDING,
        UpdateBuildStatus.DOWNLOADING,
        UpdateBuildStatus.EXTRACTING,
        UpdateBuildStatus.INSTALLING,
        UpdateBuildStatus.VERIFYING,
        UpdateBuildStatus.INCOMPLETE -> MaterialTheme.colorScheme.primary
        UpdateBuildStatus.UP_TO_DATE -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("settings_updates_card"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "App Updates",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = updateState.buildStatus.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("update_build_status_badge")
                    )
                }
            }

            UpdateInfoRow("Installed version", "v${updateState.installedVersionName} (${updateState.installedVersionCode})")
            UpdateInfoRow("Installed commit", updateState.installedSourceCommit.take(12).ifBlank { "unknown" }, mono = true)
            if (updateState.latestSourceCommit.isNotBlank()) {
                UpdateInfoRow("Latest source commit", updateState.latestSourceCommit.take(12), mono = true)
            } else if (updateState.latestRelevantCommit.isNotBlank()) {
                UpdateInfoRow("Latest source commit", updateState.latestRelevantCommit.take(12), mono = true)
            }
            if (updateState.latestBuiltCommit.isNotBlank()) {
                UpdateInfoRow("Latest built commit", updateState.latestBuiltCommit.take(12), mono = true)
            }
            if (updateState.changedFileCount > 0 || updateState.changedFilesSummary.isNotBlank()) {
                val summary = if (updateState.changedFilesSummary.isNotBlank()) {
                    updateState.changedFilesSummary
                } else {
                    "${updateState.changedFileCount} files"
                }
                UpdateInfoRow("Changed files", summary)
            }
            val lastCheckLabel = if (updateState.lastCheckAtMillis > 0L) {
                remember(updateState.lastCheckAtMillis) {
                    DateFormat.format("MMM d, HH:mm", Date(updateState.lastCheckAtMillis)).toString()
                }
            } else {
                "Never"
            }
            UpdateInfoRow("Last update check", lastCheckLabel)

            Text(
                text = updateState.statusDetail,
                style = MaterialTheme.typography.bodySmall,
                color = if (updateState.buildStatus == UpdateBuildStatus.BUILD_FAILED || updateState.buildStatus == UpdateBuildStatus.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.testTag("update_status_detail")
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Automatic Update Checking",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Checks verified builds after launch without interrupting solving.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = updateState.autoCheckEnabled,
                    onCheckedChange = onAutoCheckChange,
                    modifier = Modifier.testTag("update_auto_check_switch")
                )
            }

            Button(
                onClick = onCheckForUpdates,
                enabled = !offlineOnlyMode && !updateState.isChecking,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("update_check_button")
            ) {
                if (updateState.isChecking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Checking GitHub...")
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Check for Updates")
                }
            }

            // Download / Extraction / Verification / Install State Panel
            when (val dl = updateState.downloadState) {
                UpdateDownloadState.Idle -> {
                    val manifest = updateState.availableManifest
                    if (manifest != null && updateState.buildStatus == UpdateBuildStatus.UPDATE_AVAILABLE) {
                        OutlinedButton(
                            onClick = onDownloadUpdate,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("update_download_button")
                        ) {
                            Text("Download Update v${manifest.versionName}")
                        }
                    }
                }
                is UpdateDownloadState.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val mbDone = dl.downloadedBytes / (1024f * 1024f)
                        val label = if (dl.totalBytes > 0L) {
                            val mbTotal = dl.totalBytes / (1024f * 1024f)
                            "Downloading %.1f / %.1f MB (%d%%)".format(mbDone, mbTotal, (dl.progress * 100).toInt())
                        } else {
                            "Downloading %.1f MB...".format(mbDone)
                        }
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                        if (dl.totalBytes > 0L) {
                            LinearProgressIndicator(
                                progress = { dl.progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("update_download_progress")
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        OutlinedButton(
                            onClick = onCancelDownload,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("update_cancel_download_button")
                        ) {
                            Text("Cancel Download")
                        }
                    }
                }
                is UpdateDownloadState.Extracting -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            "Safely extracting APK from ${dl.archiveName}...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                UpdateDownloadState.Verifying -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            "Verifying SHA-256 checksum, package name & signing certificate...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                is UpdateDownloadState.ReadyToInstall -> {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                "Verified APK ready for v${dl.versionName}. Your API keys, settings, and history will be preserved.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Button(
                                onClick = { onInstallVerifiedApk(dl.apkPath) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("update_install_button")
                            ) {
                                Text("Install Update")
                            }
                        }
                    }
                }
                is UpdateDownloadState.Installing -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            "Opening Android Package Installer for v${dl.versionName}...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                is UpdateDownloadState.PermissionRequired -> {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                dl.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Button(
                                onClick = { showPermissionRationale = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("update_grant_install_perm_button")
                            ) {
                                Text("Allow Install Permission")
                            }
                        }
                    }
                }
                UpdateDownloadState.Cancelled -> {
                    Text(
                        "Download cancelled. Tap Check for Updates or Download to try again.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    updateState.availableManifest?.let {
                        OutlinedButton(
                            onClick = onDownloadUpdate,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text("Retry Download")
                        }
                    }
                }
                is UpdateDownloadState.Failed -> {
                    Text(
                        text = dl.reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    updateState.availableManifest?.let {
                        OutlinedButton(
                            onClick = onDownloadUpdate,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text(if (dl.isInterrupted) "Retry Download" else "Try Again")
                        }
                    }
                }
            }

            // Update Diagnostics section (Section 10)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            TextButton(
                onClick = { diagnosticsExpanded = !diagnosticsExpanded },
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("update_diagnostics_toggle")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Update Diagnostics",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Icon(
                        imageVector = if (diagnosticsExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (diagnosticsExpanded) "Collapse diagnostics" else "Expand diagnostics",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (diagnosticsExpanded) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("update_diagnostics_panel")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        UpdateInfoRow("Installed commit SHA", updateState.installedSourceCommit.ifBlank { "unknown" }, mono = true)
                        UpdateInfoRow("Latest source commit SHA", updateState.latestSourceCommit.ifBlank { "unknown" }, mono = true)
                        UpdateInfoRow("Latest built commit SHA", updateState.latestBuiltCommit.ifBlank { "unknown" }, mono = true)
                        UpdateInfoRow("GitHub Actions build", updateState.githubBuildStatus)
                        UpdateInfoRow("Manifest status", updateState.manifestStatus)
                        UpdateInfoRow("Artifact format", updateState.artifactFormat)
                        UpdateInfoRow("APK available", if (updateState.apkAvailable) "Yes" else "No")
                        UpdateInfoRow(
                            "APK versionCode",
                            updateState.availableVersionCode?.toString() ?: "None"
                        )
                        UpdateInfoRow("Checksum verification", updateState.checksumVerificationStatus)
                        UpdateInfoRow("Signing verification", updateState.signingVerificationStatus)
                        UpdateInfoRow(
                            "Installed cert SHA-256",
                            updateState.installedCertSha256.ifBlank { "unavailable" },
                            mono = true
                        )
                        UpdateInfoRow(
                            "Update APK cert SHA-256",
                            updateState.updateCertSha256.ifBlank { "pending" },
                            mono = true
                        )
                        UpdateInfoRow(
                            "Expected cert SHA-256",
                            updateState.expectedCertSha256.ifBlank { "unavailable" },
                            mono = true
                        )
                        UpdateInfoRow(
                            "APK extracted",
                            when (updateState.apkExtracted) {
                                true -> "Yes"
                                false -> "No"
                                null -> "Not attempted"
                            }
                        )
                        UpdateInfoRow(
                            "Package ID match",
                            when (updateState.packageIdsMatch) {
                                true -> "Match"
                                false -> "Mismatch"
                                null -> "Pending"
                            }
                        )
                        UpdateInfoRow(
                            "Certificate match",
                            when (updateState.certificateMatches) {
                                true -> "Match"
                                false -> "Mismatch"
                                null -> "Pending"
                            }
                        )
                        if (updateState.signatureSchemesDetected.isNotBlank()) {
                            UpdateInfoRow("Signature schemes", updateState.signatureSchemesDetected)
                        }
                        UpdateInfoRow("Prompt decision", updateState.promptDecisionReason)
                        if (updateState.verificationFailureReason.isNotBlank()) {
                            Text(
                                text = "Verification failure: ${updateState.verificationFailureReason}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.testTag("update_verification_failure_detail")
                            )
                        }
                        if (updateState.buildErrorDetail.isNotBlank()) {
                            Text(
                                text = "Build error: ${updateState.buildErrorDetail}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // Post-update verification & cleanup status
            if (updateState.postUpdateStatus != PostUpdateVerificationStatus.NONE || updateState.lastCleanupSummary.isNotBlank()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                UpdateInfoRow("Post-update check", updateState.postUpdateStatus.label)
                if (updateState.postUpdateMessage.isNotBlank()) {
                    Text(
                        text = updateState.postUpdateMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (updateState.postUpdateStatus == PostUpdateVerificationStatus.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                if (updateState.lastCleanupSummary.isNotBlank()) {
                    UpdateInfoRow("Temp cleanup", updateState.lastCleanupSummary)
                }
            }
        }
    }

    if (showPermissionRationale) {
        AlertDialog(
            onDismissRequest = { showPermissionRationale = false },
            title = { Text("Allow Update Installation") },
            text = {
                Text(
                    "Android requires the 'Install unknown apps' permission so QuizPilot can hand its verified, signed update APK to the official Android Package Installer. Your existing data, API keys, settings, and history remain intact."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPermissionRationale = false
                        onRequestInstallPermission()
                    },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("Open Settings")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showPermissionRationale = false },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun UpdateAvailableDialog(
    installedVersionName: String,
    installedVersionCode: Int,
    installedSourceCommit: String = "",
    changedFileCount: Int = 0,
    manifest: UpdateManifest,
    onDownloadUpdate: () -> Unit,
    onLater: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text("Update Available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                UpdateInfoRow("Current version", "v$installedVersionName ($installedVersionCode)")
                UpdateInfoRow("New version", "v${manifest.versionName} (${manifest.versionCode})")
                if (installedSourceCommit.isNotBlank()) {
                    UpdateInfoRow("Installed commit", installedSourceCommit.take(12), mono = true)
                }
                UpdateInfoRow("Available commit", manifest.commit.take(12), mono = true)
                val countValue = if (changedFileCount > 0) changedFileCount else manifest.changedFileCount
                if (countValue > 0) {
                    UpdateInfoRow("Changed files", "$countValue file${if (countValue == 1) "" else "s"}")
                }
                if (manifest.changedFilesSummary.isNotBlank()) {
                    UpdateInfoRow("Changes summary", manifest.changedFilesSummary)
                }
                if (manifest.buildTimestamp.isNotBlank()) {
                    UpdateInfoRow("Build completed", manifest.buildTimestamp)
                }
                if (manifest.description.isNotBlank()) {
                    Text(
                        text = manifest.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (manifest.isZipArtifact) {
                        "Verified ZIP release (single APK inside). QuizPilot will verify ZIP checksum, extract safely, check signature, and preserve your API keys, settings, and history."
                    } else {
                        "This build has passed automated tests and checksum/signing verification. Your settings, API keys, and history will be preserved."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDownloadUpdate,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("dialog_download_update_button")
            ) {
                Text("Download Update")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onLater,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("dialog_update_later_button")
            ) {
                Text("Later")
            }
        }
    )
}

@Composable
private fun UpdateInfoRow(label: String, value: String, mono: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$label: ",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            fontFamily = if (mono) MonoFontFamily else null,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
