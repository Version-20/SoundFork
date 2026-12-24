package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.data.ExternalDeviceKind
import com.example.data.RoutingMode
import kotlin.math.PI
import kotlin.math.sin

fun deviceKindIcon(kind: ExternalDeviceKind): ImageVector {
    return when (kind) {
        ExternalDeviceKind.BLUETOOTH_A2DP -> Icons.Rounded.BluetoothAudio
        ExternalDeviceKind.WIRED_AUX -> Icons.Rounded.Headphones
        ExternalDeviceKind.USB_AUDIO -> Icons.Rounded.Usb
        ExternalDeviceKind.OTHER_EXTERNAL -> Icons.Rounded.VolumeUp
    }
}

/**
 * Safely renders a PackageManager [Drawable] app icon inside Compose with an initial fallback.
 */
@Composable
fun AppIconAvatar(
    label: String,
    icon: Drawable?,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    tintAccent: Color = MaterialTheme.colorScheme.primary,
) {
    val bitmap = remember(icon) {
        if (icon == null) return@remember null
        try {
            if (icon is BitmapDrawable && icon.bitmap != null) {
                icon.bitmap.asImageBitmap()
            } else {
                val w = icon.intrinsicWidth.coerceIn(48, 128)
                val h = icon.intrinsicHeight.coerceIn(48, 128)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                icon.setBounds(0, 0, w, h)
                icon.draw(canvas)
                bmp.asImageBitmap()
            }
        } catch (_: Throwable) {
            null
        }
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = "$label icon",
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(12.dp)),
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(12.dp))
                .background(tintAccent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.firstOrNull()?.uppercase() ?: "?",
                style = MaterialTheme.typography.titleMedium,
                color = tintAccent,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * Animated dual-stream signal patchbay diagram visually illustrating simultaneous
 * separation of selected apps (teal) vs. phone speaker media & alerts (amber).
 */
@Composable
fun DualChannelFlowDiagram(
    isActive: Boolean,
    selectedAppCount: Int,
    externalDeviceName: String,
    externalKind: ExternalDeviceKind,
    forceAlertsToPhone: Boolean,
    modifier: Modifier = Modifier,
) {
    val teal = MaterialTheme.colorScheme.primary
    val amber = MaterialTheme.colorScheme.secondary
    val muted = MaterialTheme.colorScheme.outline

    val transition = rememberInfiniteTransition(label = "signal_flow")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "wave_phase",
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "SIGNAL PATHWAY",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (isActive) "DUAL ACTIVE" else "STANDBY",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isActive) teal else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Channel A: Selected Apps -> External Output (Teal)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$selectedAppCount Selected App${if (selectedAppCount == 1) "" else "s"}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "UID affinity stream",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Canvas(
                    modifier = Modifier
                        .width(84.dp)
                        .height(26.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    val path = Path()
                    val midY = size.height / 2f
                    val amp = if (isActive) 5.dp.toPx() else 1.5.dp.toPx()
                    path.moveTo(0f, midY)
                    val steps = 24
                    for (i in 1..steps) {
                        val t = i.toFloat() / steps.toFloat()
                        val x = size.width * t
                        val y = midY + sin(t * 2.5 * PI + if (isActive) phase else 0f).toFloat() * amp
                        path.lineTo(x, y)
                    }
                    drawPath(
                        path = path,
                        color = if (isActive) teal else muted.copy(alpha = 0.5f),
                        style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawCircle(
                        color = if (isActive) teal else muted,
                        radius = 3.5.dp.toPx(),
                        center = Offset(size.width, midY),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isActive) teal.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = deviceKindIcon(externalKind),
                            contentDescription = null,
                            tint = if (isActive) teal else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = externalDeviceName,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isActive) teal else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = 2.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Channel B: All other apps & alerts -> Phone Speaker (Amber)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Other Media",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (forceAlertsToPhone) "TikTok, alerts & calls" else "Unselected apps only",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Canvas(
                    modifier = Modifier
                        .width(84.dp)
                        .height(26.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    val path = Path()
                    val midY = size.height / 2f
                    val amp = if (isActive) 4.dp.toPx() else 1.5.dp.toPx()
                    path.moveTo(0f, midY)
                    val steps = 24
                    for (i in 1..steps) {
                        val t = i.toFloat() / steps.toFloat()
                        val x = size.width * t
                        val y = midY + sin(t * 2.0 * PI - if (isActive) phase else 0f).toFloat() * amp
                        path.lineTo(x, y)
                    }
                    drawPath(
                        path = path,
                        color = if (isActive) amber else muted.copy(alpha = 0.5f),
                        style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawCircle(
                        color = if (isActive) amber else muted,
                        radius = 3.5.dp.toPx(),
                        center = Offset(size.width, midY),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isActive) amber.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PhoneAndroid,
                            contentDescription = null,
                            tint = if (isActive) amber else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Phone Speaker",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isActive) amber else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Tactile studio volume fader card with continuous slider and ±10% step buttons.
 */
@Composable
fun VolumeFaderCard(
    title: String,
    subtitle: String,
    percent: Int,
    accentColor: Color,
    icon: ImageVector,
    onPercentChange: (Int) -> Unit,
    onStep: (Int) -> Unit,
    testTagPrefix: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "$percent%",
                    style = MaterialTheme.typography.titleLarge,
                    color = accentColor,
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalIconButton(
                    onClick = { onStep(-10) },
                    modifier = Modifier.testTag("${testTagPrefix}_minus_10"),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Remove,
                        contentDescription = "Decrease $title volume by 10%",
                        modifier = Modifier.size(20.dp),
                    )
                }

                Slider(
                    value = percent.toFloat(),
                    onValueChange = { onPercentChange(it.toInt()) },
                    valueRange = 0f..100f,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${testTagPrefix}_slider"),
                    colors = SliderDefaults.colors(
                        thumbColor = accentColor,
                        activeTrackColor = accentColor,
                        inactiveTrackColor = accentColor.copy(alpha = 0.22f),
                    ),
                )

                FilledTonalIconButton(
                    onClick = { onStep(+10) },
                    modifier = Modifier.testTag("${testTagPrefix}_plus_10"),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Increase $title volume by 10%",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/**
 * Segmented toggle between Standard and Phone First hardware volume button modes.
 */
@Composable
fun ModeSegmentSelector(
    selectedMode: RoutingMode,
    onModeSelected: (RoutingMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            RoutingMode.entries.forEach { mode ->
                val isSelected = mode == selectedMode
                val bgColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        if (mode == RoutingMode.PHONE_FIRST) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    } else {
                        Color.Transparent
                    },
                    label = "mode_bg",
                )
                val contentColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        if (mode == RoutingMode.PHONE_FIRST) {
                            MaterialTheme.colorScheme.onSecondary
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        }
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "mode_content",
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(bgColor)
                        .clickable { onModeSelected(mode) }
                        .testTag("mode_${mode.name.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (mode == RoutingMode.PHONE_FIRST) {
                                Icons.Rounded.PhoneAndroid
                            } else {
                                Icons.Rounded.GraphicEq
                            },
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = contentColor,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun StatusDot(color: Color, active: Boolean) {
    val modifier = if (active) {
        Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color)
            .border(
                width = 2.dp,
                brush = Brush.linearGradient(listOf(color.copy(alpha = 0.5f), color)),
                shape = CircleShape,
            )
    } else {
        Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = 0.45f))
    }
    Box(modifier = modifier)
}
