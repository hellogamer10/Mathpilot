package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import com.example.scanner.ScannerUiSnapshot
import com.example.ui.components.MathResultCard
import com.example.ui.components.QuickMathKeypadRow
import com.example.ui.components.ScannerStatusBadge
import com.example.ui.theme.MonoFontFamily

@Composable
fun ScannerScreen(
    scannerSnapshot: ScannerUiSnapshot,
    manualInput: String,
    manualError: String?,
    activeSolution: MathSolveResult.Success?,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasAccessibilityPermission: Boolean,
    autoSelectEnabled: Boolean,
    scanIntervalSeconds: Int,
    selectedSubject: SubjectCategory = SubjectCategory.AUTO,
    offlineOnlyMode: Boolean = false,
    isSolving: Boolean = false,
    onSelectSubject: (SubjectCategory) -> Unit = {},
    onStartScanning: () -> Unit,
    onPauseResume: () -> Unit,
    onStopScanning: () -> Unit,
    onScanNow: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestAccessibilityPermission: () -> Unit,
    onManualInputChange: (String) -> Unit,
    onAppendToken: (String) -> Unit,
    onSolveManual: () -> Unit,
    onCopyAnswer: (String) -> Unit,
    onCorrectOcrExpression: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("scanner_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "scanner_controls") {
            // Screen Scanner Controls Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Screen Scanner",
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                val autoSelectSummary = when {
                                    autoSelectEnabled && hasAccessibilityPermission -> "Auto-select ON"
                                    autoSelectEnabled -> "Auto-select needs Accessibility"
                                    else -> "Auto-select OFF"
                                }
                                Text(
                                    text = "Interval: ${scanIntervalSeconds}s • $autoSelectSummary",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            ScannerStatusBadge(
                                status = scannerSnapshot.status,
                                modifier = Modifier.testTag("scanner_status_badge")
                            )
                        }

                        scannerSnapshot.statusDetail?.let { detail ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }

                        // Highlight detected math candidates from full-screen OCR
                        if (scannerSnapshot.detectedHighlights.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Detected math on screen",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    scannerSnapshot.detectedHighlights.forEach { expr ->
                                        SuggestionChip(
                                            onClick = { onCorrectOcrExpression(expr) },
                                            label = {
                                                Text(
                                                    text = expr,
                                                    fontFamily = MonoFontFamily
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        if (!scannerSnapshot.isCaptureActive) {
                            Button(
                                onClick = onStartScanning,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 52.dp)
                                    .testTag("scanner_start_button"),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.scanner_start))
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = onScanNow,
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("scanner_scan_now_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.scanner_scan_now))
                                }

                                OutlinedButton(
                                    onClick = onPauseResume,
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("scanner_pause_button")
                                ) {
                                    if (scannerSnapshot.isPaused) {
                                        Icon(
                                            imageVector = Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    } else {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_pause),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        stringResource(
                                            if (scannerSnapshot.isPaused) R.string.scanner_resume
                                            else R.string.scanner_pause
                                        )
                                    )
                                }

                                OutlinedButton(
                                    onClick = onStopScanning,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("scanner_stop_button"),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_stop),
                                        contentDescription = stringResource(R.string.scanner_stop),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.scanner_stop))
                                }
                            }
                        }
                    }
                }
        }

        item(key = "manual_entry") {
            // Manual Expression Entry Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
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
                                text = "Question & Math Solver",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (offlineOnlyMode) "Offline" else "Offline + Wiki",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SubjectCategory.entries.forEach { subj ->
                                FilterChip(
                                    selected = selectedSubject == subj,
                                    onClick = { onSelectSubject(subj) },
                                    label = { Text(subj.displayName) },
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 40.dp)
                                        .testTag("subject_chip_${subj.name.lowercase()}")
                                )
                            }
                        }

                        OutlinedTextField(
                            value = manualInput,
                            onValueChange = onManualInputChange,
                            placeholder = { Text(stringResource(R.string.scanner_manual_hint)) },
                            maxLines = 4,
                            isError = manualError != null,
                            trailingIcon = {
                                if (manualInput.isNotEmpty()) {
                                    IconButton(
                                        onClick = { onManualInputChange("") },
                                        modifier = Modifier.testTag("scanner_clear_input_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Clear,
                                            contentDescription = "Clear expression"
                                        )
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { onSolveManual() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("scanner_manual_input")
                        )

                        QuickMathKeypadRow(onInsert = onAppendToken)

                        manualError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.testTag("scanner_manual_error")
                            )
                        }

                        Button(
                            onClick = onSolveManual,
                            enabled = !isSolving,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("scanner_solve_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            if (isSolving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                            } else {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_calculate),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isSolving) "Solving..." else stringResource(R.string.scanner_solve_button))
                        }
                    }
                }
        }

        if (activeSolution != null) {
            item(key = "active_result") {
                MathResultCard(
                    result = activeSolution,
                    isScanningActive = scannerSnapshot.isCaptureActive,
                    onCopyAnswer = onCopyAnswer,
                    onCorrectExpression = onCorrectOcrExpression,
                    onRescan = {
                        if (scannerSnapshot.isCaptureActive) onScanNow() else onStartScanning()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                )
            }
        }

        item(key = "permissions_info") {
            // Permission Explanations Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_shield),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.scanner_permission_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Text(
                            text = stringResource(R.string.scanner_permission_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onRequestOverlayPermission,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("scanner_overlay_permission_button")
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_layers),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    if (hasOverlayPermission) "Overlay Ready"
                                    else stringResource(R.string.scanner_overlay_grant)
                                )
                            }

                            if (!hasNotificationPermission) {
                                OutlinedButton(
                                    onClick = onRequestNotificationPermission,
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("scanner_notif_permission_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Notifications,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.scanner_notif_grant))
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = onRequestAccessibilityPermission,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("scanner_accessibility_permission_button")
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_sparkle),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (hasAccessibilityPermission) {
                                    stringResource(R.string.scanner_accessibility_ready)
                                } else {
                                    stringResource(R.string.scanner_accessibility_grant)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
