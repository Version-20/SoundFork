package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HeadsetOff
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AudioOutputDevice
import com.example.data.ExternalDeviceKind
import com.example.data.RoutingMode
import com.example.data.ShizukuStatus
import com.example.ui.MainUiState
import com.example.ui.components.AppIconAvatar
import com.example.ui.components.DualChannelFlowDiagram
import com.example.ui.components.ModeSegmentSelector
import com.example.ui.components.StatusDot
import com.example.ui.components.deviceKindIcon
import com.example.ui.theme.StatusActiveGreen
import com.example.ui.theme.StatusErrorRed
import com.example.ui.theme.StatusWarningAmber

@Composable
fun HomeScreen(
    state: MainUiState,
    onToggleRouting: () -> Unit,
    onSelectDevice: (AudioOutputDevice) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizukuApp: () -> Unit,
    onRefreshEnvironment: () -> Unit,
    onOpenAppsTab: () -> Unit,
    onOpenQuickSwitcher: () -> Unit,
    onModeSelected: (RoutingMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val routing = state.routing
    val selectedApps = state.installedApps.filter {
        state.prefs.selectedPackages.contains(it.packageName)
    }
    val isActive = routing.isRoutingActive
    val targetDevice = routing.targetDevice

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Hero Routing Console Card with bespoke dual-wave studio banner
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 2.dp,
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Image(
                        painter = painterResource(id = R.drawable.img_audio_banner),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .matchParentSize(),
                        alpha = 0.72f,
                    )
                    // Scrim guarantees high contrast text legibility in both light and dark modes
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        Color(0xE60B0F14),
                                        Color(0xBF0B0F14),
                                        Color(0x880B0F14),
                                    ),
                                ),
                            ),
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x33FFFFFF))
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                StatusDot(
                                    color = when {
                                        isActive -> StatusActiveGreen
                                        routing.isPausedForDisconnect -> StatusWarningAmber
                                        else -> Color(0xFFB4C3D0)
                                    },
                                    active = isActive,
                                )
                                Text(
                                    text = when {
                                        isActive -> "ROUTING ACTIVE"
                                        routing.isPausedForDisconnect -> "PAUSED"
                                        else -> "STANDBY"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                )
                            }

                            FilledTonalButton(
                                onClick = onOpenQuickSwitcher,
                                modifier = Modifier.testTag("home_quick_switcher_button"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0x2EFFFFFF),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Quick Mix",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))

                        Text(
                            text = when {
                                isActive -> "${routing.routedPackages.size} app${if (routing.routedPackages.size == 1) "" else "s"} split"
                                targetDevice != null -> "Ready to split"
                                else -> "Connect audio"
                            },
                            style = MaterialTheme.typography.displaySmall,
                            color = Color.White,
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = when {
                                isActive && targetDevice != null ->
                                    "Streaming to ${targetDevice.name} while other apps use the phone speaker."
                                targetDevice != null ->
                                    "${state.prefs.selectedPackages.size} selected app${if (state.prefs.selectedPackages.size == 1) "" else "s"} queued for ${targetDevice.name}."
                                else ->
                                    "Pair a Bluetooth speaker, plug in 3.5mm AUX, or attach USB-C audio."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFD0DBE5),
                        )

                        if (routing.resolvedEngineLabel.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = Color(0x2B00D1B2),
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    Color(0x6600D1B2),
                                ),
                            ) {
                                Text(
                                    text = "ENGINE · ${routing.resolvedEngineLabel.uppercase()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF75F5DE),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = onToggleRouting,
                                enabled = !routing.isApplying,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(54.dp)
                                    .testTag("home_toggle_routing_button"),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isActive) Color(0xFFFF6B6B) else Color(0xFF00D1B2),
                                    contentColor = if (isActive) Color(0xFF280505) else Color(0xFF002D25),
                                ),
                            ) {
                                if (routing.isApplying) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF002D25),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.PowerSettingsNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (isActive) "Stop Routing" else "Start SoundFork",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Shizuku / Backend Status Banner
        item {
            ShizukuStatusCard(
                status = routing.shizukuStatus,
                rootAvailable = state.rootAvailable,
                apiSupported = routing.apiLevelSupported,
                onRequestPermission = onRequestShizukuPermission,
                onOpenShizuku = onOpenShizukuApp,
                onRefresh = onRefreshEnvironment,
            )
        }

        // 3. Inline error banner when policy apply fails
        item {
            AnimatedVisibility(visible = !routing.lastError.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = StatusErrorRed.copy(alpha = 0.14f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        StatusErrorRed.copy(alpha = 0.35f),
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = StatusErrorRed,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = routing.lastError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        // 4. Live Dual-Stream Signal Pathway Diagram
        item {
            DualChannelFlowDiagram(
                isActive = isActive,
                selectedAppCount = state.prefs.selectedPackages.size,
                externalDeviceName = targetDevice?.name ?: "External",
                externalKind = targetDevice?.kind ?: ExternalDeviceKind.BLUETOOTH_A2DP,
                forceAlertsToPhone = state.prefs.forceAlertsToPhone,
            )
        }

        // 5. Output Device Selector
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "EXTERNAL OUTPUT",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${routing.connectedExternalDevices.size} connected",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (routing.connectedExternalDevices.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.HeadsetOff,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "No external audio detected",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Supports Bluetooth A2DP, 3.5mm AUX & USB-C DACs.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = onRefreshEnvironment,
                                modifier = Modifier.testTag("home_refresh_devices"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh audio devices",
                                )
                            }
                        }
                    }
                } else {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(routing.connectedExternalDevices, key = { it.id }) { device ->
                            val isSelected = device.id == targetDevice?.id
                            val savedCount = state.prefs.perDeviceSelections[device.id]?.size ?: 0
                            Surface(
                                modifier = Modifier
                                    .width(196.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .border(
                                        width = if (isSelected) 1.5.dp else 1.dp,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                        shape = RoundedCornerShape(18.dp),
                                    )
                                    .clickable { onSelectDevice(device) }
                                    .testTag("device_card_${device.systemDeviceId}"),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.11f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                },
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(
                                                if (isSelected) {
                                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                                                } else {
                                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                                },
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = deviceKindIcon(device.kind),
                                            contentDescription = device.kind.label,
                                            tint = if (isSelected) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = device.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (savedCount > 0) {
                                                "${device.kind.label} • $savedCount saved"
                                            } else {
                                                device.kind.label
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 6. Selected Apps Preview Row
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "ROUTED APPS (${state.prefs.selectedPackages.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Manage",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onOpenAppsTab)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                            .testTag("home_manage_apps_button"),
                    )
                }

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item {
                        Surface(
                            modifier = Modifier
                                .height(78.dp)
                                .width(78.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(16.dp),
                                )
                                .clickable(onClick = onOpenAppsTab)
                                .testTag("home_add_app_chip"),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = "Add apps",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Add App",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    items(selectedApps, key = { "${it.userId}:${it.packageName}" }) { app ->
                        Surface(
                            modifier = Modifier
                                .height(78.dp)
                                .width(84.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .clickable(onClick = onOpenAppsTab),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                AppIconAvatar(label = app.label, icon = app.icon, size = 34.dp)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    if (selectedApps.isEmpty() && state.prefs.selectedPackages.isEmpty()) {
                        item {
                            Surface(
                                modifier = Modifier.height(78.dp),
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Text(
                                        text = "Pick music apps to isolate",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "e.g. Spotify or YouTube Music → Bluetooth",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 7. Volume Button Priority Mode
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "HARDWARE VOLUME MODE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModeSegmentSelector(
                    selectedMode = state.prefs.routingMode,
                    onModeSelected = onModeSelected,
                )
                Text(
                    text = state.prefs.routingMode.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}

@Composable
private fun ShizukuStatusCard(
    status: ShizukuStatus,
    rootAvailable: Boolean,
    apiSupported: Boolean,
    onRequestPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRefresh: () -> Unit,
) {
    val isReady = status == ShizukuStatus.READY || status == ShizukuStatus.ROOT_FALLBACK
    val accent = when {
        isReady -> StatusActiveGreen
        status == ShizukuStatus.PERMISSION_REQUIRED -> StatusWarningAmber
        else -> StatusErrorRed
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = if (isReady) {
            accent.copy(alpha = 0.11f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        border = androidx.compose.foundation.BorderStroke(
            width = 1.dp,
            color = accent.copy(alpha = if (isReady) 0.3f else 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isReady) Icons.Rounded.CheckCircle else Icons.Rounded.Security,
                    contentDescription = status.label,
                    tint = accent,
                    modifier = Modifier.size(20.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = status.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val desc = when {
                    !apiSupported -> "Android 12+ (API 31+) is required for UID affinity routing."
                    status == ShizukuStatus.READY -> "No-root AudioPolicy binder active."
                    status == ShizukuStatus.ROOT_FALLBACK -> "Using root (su) media.audio_policy fallback."
                    status == ShizukuStatus.PERMISSION_REQUIRED -> "Tap Grant to allow per-UID audio routing."
                    status == ShizukuStatus.NOT_RUNNING -> "Start Shizuku via Wireless Debugging or ADB."
                    rootAvailable -> "Shizuku not installed • Root fallback available in Settings."
                    else -> "Install & start Shizuku for no-root routing."
                }
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }

            when (status) {
                ShizukuStatus.PERMISSION_REQUIRED -> {
                    Button(
                        onClick = onRequestPermission,
                        modifier = Modifier.testTag("shizuku_grant_button"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Grant", style = MaterialTheme.typography.labelLarge)
                    }
                }
                ShizukuStatus.NOT_RUNNING,
                ShizukuStatus.NOT_INSTALLED,
                -> {
                    FilledTonalButton(
                        onClick = onOpenShizuku,
                        modifier = Modifier.testTag("shizuku_open_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = if (status == ShizukuStatus.NOT_INSTALLED) "Get" else "Open",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                else -> {
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("shizuku_refresh_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh Shizuku status",
                            tint = accent,
                        )
                    }
                }
            }
        }
    }
}
