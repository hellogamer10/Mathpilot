package com.example.ui.components

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.example.knowledge.AiProviderId
import com.example.knowledge.FreeProviderCatalog
import com.example.knowledge.ProviderHealthStatus
import com.example.knowledge.ProviderUiState
import com.example.ui.theme.MonoFontFamily
import java.util.Date

@Composable
fun QuestionCacheCard(
    cachedCount: Int,
    cacheExpiryHours: Int,
    onExpiryChange: (Int) -> Unit,
    onClearCache: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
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
                    text = "Question Cache & Deduplication",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "$cachedCount cached",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
            Text(
                text = "Identical questions reuse cached verified answers with zero extra network calls. Failed screens never auto-retry.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Cache expiry window",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(1, 12, 24, 72).forEach { hrs ->
                    FilterChip(
                        selected = cacheExpiryHours == hrs,
                        onClick = { onExpiryChange(hrs) },
                        label = { Text("${hrs}h") },
                        modifier = Modifier
                            .defaultMinSize(minHeight = 44.dp)
                            .testTag("settings_cache_ttl_${hrs}h")
                    )
                }
            }
            OutlinedButton(
                onClick = onClearCache,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("settings_clear_cache_button")
            ) {
                Text("Clear Question Cache")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AiProvidersSectionCard(
    providerStates: List<ProviderUiState>,
    testingProvider: AiProviderId?,
    onToggleProvider: (AiProviderId, Boolean) -> Unit,
    onSaveKey: (AiProviderId, String) -> Unit,
    onRemoveKey: (AiProviderId) -> Unit,
    onSelectModel: (AiProviderId, String) -> Unit,
    onMovePriority: (AiProviderId, Boolean) -> Unit,
    onTestConnection: (AiProviderId) -> Unit,
    onRefreshOpenRouterCatalog: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Optional Free AI & Wolfram|Alpha Keys",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = "Keys are encrypted in Android Keystore and masked here. Paid & unverified models are blocked cleanly for zero-cost protection.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            providerStates.forEachIndexed { index, state ->
                var keyDraft by remember(state.id) { mutableStateOf("") }
                var editingKey by remember(state.id) { mutableStateOf(false) }

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "#${index + 1} ${state.id.displayName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = state.health.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when (state.health) {
                                        ProviderHealthStatus.HEALTHY, ProviderHealthStatus.READY -> MaterialTheme.colorScheme.tertiary
                                        ProviderHealthStatus.INVALID_KEY,
                                        ProviderHealthStatus.PAID_MODEL_BLOCKED,
                                        ProviderHealthStatus.QUOTA_EXHAUSTED -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.testTag("provider_health_${state.id.name.lowercase()}")
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { onMovePriority(state.id, true) },
                                    enabled = index > 0
                                ) {
                                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up")
                                }
                                IconButton(
                                    onClick = { onMovePriority(state.id, false) },
                                    enabled = index < providerStates.lastIndex
                                ) {
                                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down")
                                }
                                Switch(
                                    checked = state.enabled,
                                    onCheckedChange = { onToggleProvider(state.id, it) },
                                    modifier = Modifier.testTag("provider_switch_${state.id.name.lowercase()}")
                                )
                            }
                        }

                        if (state.hasKey) {
                            Text(
                                text = "Stored Key (Masked): ${state.maskedKey}",
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        state.statusMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        state.quotaSummary?.let { q ->
                            Text(
                                text = "Quota / Rate Limit: $q",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        state.lastCheckedAtMillis?.let { ts ->
                            val formatted = remember(ts) { DateFormat.format("MMM d, HH:mm", Date(ts)).toString() }
                            Text(
                                text = "Last checked: $formatted",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (state.availableModels.size > 1) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                state.availableModels.take(6).forEach { model ->
                                    FilterChip(
                                        selected = state.selectedModel == model.id,
                                        onClick = { onSelectModel(state.id, model.id) },
                                        label = { Text(model.displayName, maxLines = 1) }
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(visible = editingKey || !state.hasKey) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(
                                    value = keyDraft,
                                    onValueChange = { keyDraft = it },
                                    label = { Text("${state.id.displayName} API Key") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("provider_key_input_${state.id.name.lowercase()}")
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            if (keyDraft.isNotBlank()) {
                                                onSaveKey(state.id, keyDraft)
                                                keyDraft = ""
                                                editingKey = false
                                            }
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 44.dp)
                                            .testTag("provider_save_${state.id.name.lowercase()}")
                                    ) {
                                        Text("Save to Keystore")
                                    }
                                    if (editingKey) {
                                        TextButton(onClick = { editingKey = false; keyDraft = "" }) {
                                            Text("Cancel")
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onTestConnection(state.id) },
                                enabled = state.hasKey && testingProvider != state.id,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 44.dp)
                                    .testTag("provider_test_${state.id.name.lowercase()}")
                            ) {
                                if (testingProvider == state.id) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text("Test Connection")
                            }
                            if (state.hasKey && !editingKey) {
                                OutlinedButton(
                                    onClick = { editingKey = true },
                                    modifier = Modifier.defaultMinSize(minHeight = 44.dp)
                                ) {
                                    Text("Replace")
                                }
                                OutlinedButton(
                                    onClick = { onRemoveKey(state.id) },
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                    modifier = Modifier.defaultMinSize(minHeight = 44.dp)
                                ) {
                                    Text("Remove")
                                }
                            }
                        }

                        if (state.id == AiProviderId.OPENROUTER) {
                            TextButton(
                                onClick = onRefreshOpenRouterCatalog,
                                modifier = Modifier.defaultMinSize(minHeight = 40.dp)
                            ) {
                                Text("Refresh Live Free (:free) Model Catalog")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ApiSetupGuideCard(modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    var expandedId by remember { mutableStateOf<String?>("local") }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("settings_api_guide_card"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "API & Engine Setup Guide",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Tap any option below to see what it does, offline compatibility, free-tier caps, billing safety rules, and official setup instructions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            FreeProviderCatalog.setupGuides.forEachIndexed { idx, item ->
                if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                val isOpen = expandedId == item.id
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (item.isBuiltInZeroKey) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
                            )
                        }
                        TextButton(
                            onClick = { expandedId = if (isOpen) null else item.id },
                            modifier = Modifier.testTag("guide_expand_${item.id}")
                        ) {
                            Text(if (isOpen) "Hide" else "Guide")
                        }
                    }

                    AnimatedVisibility(visible = isOpen) {
                        Column(
                            modifier = Modifier.padding(bottom = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            GuideBullet("What it does", item.whatItDoes)
                            GuideBullet("Best for", item.bestFor)
                            GuideBullet("Offline vs Online", item.worksOffline)
                            GuideBullet("Why key needed", item.whyKeyNeeded)
                            GuideBullet("Free limit", item.freeLimitSummary)
                            GuideBullet("Billing safety", item.billingSafetyNote)
                            GuideBullet("If limit reached", item.limitReachedAction)
                            Text(
                                text = "Setup steps:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            item.howToGetSteps.forEach { step ->
                                Text(
                                    text = step,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.officialUrl.isNotBlank()) {
                                TextButton(
                                    onClick = { runCatching { uriHandler.openUri(item.officialUrl) } }
                                ) {
                                    Text(
                                        text = "Open Official Portal: ${item.officialUrl}",
                                        textDecoration = TextDecoration.Underline
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideBullet(label: String, body: String) {
    Text(
        text = "$label: $body",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
