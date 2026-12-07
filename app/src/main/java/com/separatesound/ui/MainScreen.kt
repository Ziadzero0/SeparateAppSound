package com.separatesound.ui

import android.graphics.drawable.Drawable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.separatesound.R
import com.separatesound.data.AppEntry
import com.separatesound.data.ExternalOutputMode
import com.separatesound.data.MicScope
import com.separatesound.data.NotificationDisplayMode
import com.separatesound.data.PrivilegeMode
import com.separatesound.data.RoutingDirection
import com.separatesound.data.ServiceStatus
import com.separatesound.data.ThemeMode
import com.separatesound.data.VolumeControlTarget
import com.separatesound.update.UpdateChannel
import com.separatesound.update.UpdateState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    status: ServiceStatus,
    apps: List<AppEntry>,
    iconLoader: (String) -> Drawable?,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleApp: (AppEntry) -> Unit,
    onRemoveApp: (AppEntry) -> Unit,
    onSelectRoutingDirection: (RoutingDirection) -> Unit,
    onToggleRouteAlertsToPhone: (Boolean) -> Unit,
    onSelectMicKey: (String?) -> Unit,
    onSelectMicScope: (MicScope) -> Unit,
    onSelectOutputMode: (ExternalOutputMode) -> Unit,
    onSelectNotificationMode: (NotificationDisplayMode) -> Unit,
    onSelectNotificationVolumeTarget: (VolumeControlTarget) -> Unit,
    onToggleUseOwnAppNotificationIcon: (Boolean) -> Unit,
    onOpenNotificationPermission: () -> Unit,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onToggleDynamicColor: (Boolean) -> Unit,
    onSelectPrivilegeMode: (PrivilegeMode) -> Unit,
    onToggleSeparateVolume: (Boolean) -> Unit,
    onChangeSpeakerVolume: (Int) -> Unit,
    onChangeExternalVolume: (Int) -> Unit,
    onPrivilegePillClick: () -> Unit,
    updateState: UpdateState,
    updateChannel: UpdateChannel,
    autoCheckUpdates: Boolean,
    dismissedUpdateTag: String?,
    onSelectUpdateChannel: (UpdateChannel) -> Unit,
    onToggleAutoCheckUpdates: (Boolean) -> Unit,
    onCheckForUpdates: () -> Unit,
    onSkipUpdate: (String) -> Unit,
    onOpenReleasePage: (String) -> Unit
) {
    var showAppPicker by remember { mutableStateOf(false) }
    var showHelpAbout by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        fontWeight = FontWeight.Bold
                    )
                },
                actions = {
                    IconButton(onClick = { showHelpAbout = true }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_help_outline),
                            contentDescription = stringResource(R.string.help_about_title)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                status = status,
                onToggleEnabled = onToggleEnabled,
                onPrivilegePillClick = onPrivilegePillClick
            )

            UpdateBannerCard(
                updateState = updateState,
                dismissedTag = dismissedUpdateTag,
                onOpenDialog = { showUpdateDialog = true },
                onOpenGitHub = onOpenReleasePage,
                onSkip = onSkipUpdate
            )

            if (!status.lastError.isNullOrBlank()) {
                ErrorBanner(message = status.lastError)
            }

            SelectedAppCard(
                selectedApps = status.selectedApps,
                iconLoader = iconLoader,
                onOpenPicker = { showAppPicker = true },
                onRemoveApp = onRemoveApp
            )

            AudioRoutingCard(
                status = status,
                onSelectRoutingDirection = onSelectRoutingDirection,
                onToggleRouteAlertsToPhone = onToggleRouteAlertsToPhone,
                onSelectMicKey = onSelectMicKey,
                onSelectMicScope = onSelectMicScope,
                onSelectOutputMode = onSelectOutputMode,
                onSelectNotificationMode = onSelectNotificationMode,
                onSelectNotificationVolumeTarget = onSelectNotificationVolumeTarget,
                onToggleUseOwnAppNotificationIcon = onToggleUseOwnAppNotificationIcon,
                onOpenNotificationPermission = onOpenNotificationPermission,
                onSelectPrivilegeMode = onSelectPrivilegeMode,
                onToggleSeparateVolume = onToggleSeparateVolume,
                onChangeSpeakerVolume = onChangeSpeakerVolume,
                onChangeExternalVolume = onChangeExternalVolume
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    if (showAppPicker) {
        val selectedPkgs = remember(status.selectedApps) {
            status.selectedApps.map { it.packageName }.toSet()
        }
        AppPickerFullDialog(
            apps = apps,
            selectedPackages = selectedPkgs,
            iconLoader = iconLoader,
            onToggleApp = onToggleApp,
            onDismiss = { showAppPicker = false }
        )
    }

    if (showHelpAbout) {
        HelpAboutDialog(
            status = status,
            updateChannel = updateChannel,
            autoCheckUpdates = autoCheckUpdates,
            updateState = updateState,
            onSelectThemeMode = onSelectThemeMode,
            onToggleDynamicColor = onToggleDynamicColor,
            onSelectUpdateChannel = onSelectUpdateChannel,
            onToggleAutoCheckUpdates = onToggleAutoCheckUpdates,
            onCheckForUpdates = onCheckForUpdates,
            onOpenUpdateDialog = { showUpdateDialog = true },
            onOpenReleasePage = onOpenReleasePage,
            onDismiss = { showHelpAbout = false }
        )
    }

    if (showUpdateDialog) {
        UpdateDialog(
            updateState = updateState,
            onOpenGitHub = onOpenReleasePage,
            onSkip = onSkipUpdate,
            onDismiss = { showUpdateDialog = false }
        )
    }
}
