package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.RoutingMode
import com.example.ui.MainUiState

/**
 * In-app Quick Audio Switcher panel for rapid one-handed routing toggles,
 * mode switching, ±10% independent volume sliders, and quick app add/remove.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickSwitcherSheet(
    state: MainUiState,
    onDismiss: () -> Unit,
    onToggleRouting: () -> Unit,
    onModeSelected: (RoutingMode) -> Unit,
    onExternalVolumeChange: (Int) -> Unit,
    onExternalVolumeStep: (Int) -> Unit,
    onPhoneVolumeChange: (Int) -> Unit,
    onPhoneVolumeStep: (Int) -> Unit,
    onToggleApp: (String) -> Unit,
    onOpenFullAppPicker: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isActive = state.routing.isRoutingActive

    // Prioritize currently selected apps and media apps in the quick strip
    val quickApps = state.installedApps
        .sortedWith(
            compareByDescending<com.example.data.InstalledAppInfo> {
                state.prefs.selectedPackages.contains(it.packageName)
            }.thenByDescending { it.isMediaApp }
                .thenBy { it.label.lowercase() },
        )
        .take(14)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Quick Switcher",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = state.routing.targetDevice?.name ?: "No external device connected",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("quick_switcher_close"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close quick switcher",
                    )
                }
            }

            Button(
                onClick = onToggleRouting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("quick_switcher_toggle_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = if (isActive) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isActive) {
                        "Routing Active — Tap to Stop"
                    } else {
                        "Enable SoundFork"
                    },
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            ModeSegmentSelector(
                selectedMode = state.prefs.routingMode,
                onModeSelected = onModeSelected,
            )

            VolumeFaderCard(
                title = state.routing.targetDevice?.name ?: "External Output",
                subtitle = state.routing.externalVolumeStatus.ifBlank { "Routed music apps" },
                percent = state.prefs.externalVolumePercent,
                accentColor = MaterialTheme.colorScheme.primary,
                icon = Icons.Rounded.BluetoothAudio,
                onPercentChange = onExternalVolumeChange,
                onStep = onExternalVolumeStep,
                testTagPrefix = "qs_ext_vol",
            )

            VolumeFaderCard(
                title = "Phone Speaker",
                subtitle = state.routing.phoneVolumeStatus.ifBlank { "Other media & alerts" },
                percent = state.prefs.phoneVolumePercent,
                accentColor = MaterialTheme.colorScheme.secondary,
                icon = Icons.Rounded.PhoneAndroid,
                onPercentChange = onPhoneVolumeChange,
                onStep = onPhoneVolumeStep,
                testTagPrefix = "qs_phone_vol",
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "QUICK APP ROUTE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "See all",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onDismiss()
                            onOpenFullAppPicker()
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("quick_switcher_see_all_apps"),
                )
            }

            if (quickApps.isEmpty()) {
                Text(
                    text = "No apps found yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    items(quickApps, key = { "${it.userId}:${it.packageName}" }) { appInfo ->
                        val selected = state.prefs.selectedPackages.contains(appInfo.packageName)
                        Surface(
                            modifier = Modifier
                                .width(84.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .clickable { onToggleApp(appInfo.packageName) }
                                .testTag("qs_app_${appInfo.packageName}"),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box {
                                    AppIconAvatar(
                                        label = appInfo.label,
                                        icon = appInfo.icon,
                                        size = 38.dp,
                                    )
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .size(16.dp)
                                                .align(Alignment.TopEnd)
                                                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(50)),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = appInfo.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = MaterialTheme.colorScheme.onSurface,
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
