package com.separatesound.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.separatesound.R
import com.separatesound.update.AvailableUpdate
import com.separatesound.update.UpdateChannel
import com.separatesound.update.UpdateConfig
import com.separatesound.update.UpdateState

@Composable
internal fun UpdateBannerCard(
    updateState: UpdateState,
    dismissedTag: String?,
    onOpenDialog: () -> Unit,
    onOpenGitHub: (String) -> Unit,
    onSkip: (String) -> Unit
) {
    val available = (updateState as? UpdateState.Available)?.update ?: return
    if (available.tagName == dismissedTag) return

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onOpenDialog),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.update_available_title, available.tagName),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.update_available_banner_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onSkip(available.tagName) }) {
                        Text(stringResource(R.string.update_btn_skip))
                    }
                    Button(onClick = { onOpenGitHub(available.htmlUrl) }) {
                        Text(stringResource(R.string.update_btn_github), maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
internal fun UpdateDialog(
    updateState: UpdateState,
    onOpenGitHub: (String) -> Unit,
    onSkip: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val update: AvailableUpdate? = (updateState as? UpdateState.Available)?.update
    val errMsg = (updateState as? UpdateState.Error)?.message
    val releaseUrl = update?.htmlUrl
        ?: (updateState as? UpdateState.Error)?.releasePageUrl
        ?: UpdateConfig.RELEASES_PAGE_URL

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = update?.let { stringResource(R.string.update_available_title, it.tagName) }
                        ?: stringResource(R.string.update_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (update != null) {
                    val badgeLabel = stringResource(
                        if (update.isPrerelease) R.string.update_badge_beta else R.string.update_badge_stable
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (update.isPrerelease) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        }
                    ) {
                        Text(
                            text = badgeLabel,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (update != null) {
                    Text(
                        text = stringResource(R.string.update_dialog_notes_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = update.releaseNotes.ifBlank {
                                stringResource(R.string.update_dialog_no_notes)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (errMsg != null) {
                    Text(
                        text = stringResource(R.string.update_error_prefix, errMsg),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onOpenGitHub(releaseUrl)
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.update_btn_open_github))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (update != null) {
                    TextButton(
                        onClick = {
                            onSkip(update.tagName)
                            onDismiss()
                        }
                    ) {
                        Text(stringResource(R.string.update_btn_skip))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    )
}

@Composable
internal fun UpdatesCard(
    updateChannel: UpdateChannel,
    autoCheckUpdates: Boolean,
    updateState: UpdateState,
    onSelectChannel: (UpdateChannel) -> Unit,
    onToggleAutoCheck: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    onOpenGitHub: (String) -> Unit
) {
    val channels = remember {
        listOf(
            UpdateChannel.STABLE to R.string.update_channel_stable,
            UpdateChannel.BETA to R.string.update_channel_beta
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.update_card_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.update_channel_title),
                style = MaterialTheme.typography.labelLarge
            )
            Spacer(modifier = Modifier.height(8.dp))

            EnumSegmentedRow(
                options = channels,
                selected = updateChannel,
                onSelect = onSelectChannel
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(
                    if (updateChannel == UpdateChannel.STABLE) {
                        R.string.update_channel_stable_desc
                    } else {
                        R.string.update_channel_beta_desc
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.update_auto_check_title),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = stringResource(R.string.update_auto_check_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoCheckUpdates,
                    onCheckedChange = onToggleAutoCheck
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onCheckNow,
                    enabled = updateState !is UpdateState.Checking
                ) {
                    if (updateState is UpdateState.Checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.update_checking))
                    } else {
                        Text(stringResource(R.string.update_btn_check))
                    }
                }

                TextButton(onClick = { onOpenGitHub(UpdateConfig.RELEASES_PAGE_URL) }) {
                    Text(stringResource(R.string.update_btn_github))
                }
            }

            when (updateState) {
                is UpdateState.UpToDate -> {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.update_up_to_date),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                is UpdateState.Available -> {
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenUpdateDialog, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.update_available_title, updateState.update.tagName))
                    }
                }
                is UpdateState.Error -> {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.update_error_prefix, updateState.message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> Unit
            }
        }
    }
}
