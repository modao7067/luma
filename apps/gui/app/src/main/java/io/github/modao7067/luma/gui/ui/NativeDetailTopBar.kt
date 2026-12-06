package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.modao7067.luma.gui.i18n.tr

internal val NativeDetailTopBarHeight = 52.dp
internal val NativeDetailTopBarButtonSize = 44.dp
internal val NativeDetailTopBarMuted = Color(0xFF898781)

@Composable
internal fun nativeDetailTopBarSurfaceColor(
    colors: ColorScheme = MaterialTheme.colorScheme,
): Color = colors.surface

@Composable
internal fun nativeDetailTopBarBorderColor(
    colors: ColorScheme = MaterialTheme.colorScheme,
): Color = if (colors.surface.luminance() < 0.5f) {
    Color.White.copy(alpha = 0.10f)
} else {
    Color(0xFF0B0B0B).copy(alpha = 0.10f)
}

@Composable
internal fun nativeDetailTopBarSubtitleColor(
    colors: ColorScheme = MaterialTheme.colorScheme,
): Color = if (colors.surface.luminance() < 0.5f) {
    Color(0xFFC3C2B7)
} else {
    Color(0xFF52514E)
}

@Composable
internal fun NativeTopBarIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Box(
        modifier = modifier
            .size(NativeDetailTopBarButtonSize)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptic.tick()
                    onClick()
                },
            )
            .semantics {
                this.contentDescription = contentDescription
            },
        contentAlignment = Alignment.Center,
        content = content,
    )
}

@Composable
internal fun NativeDetailTopBar(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "",
    subtitle: String = "",
    backContentDescription: String = tr("返回", "Back"),
    backTestTag: String? = null,
    showDivider: Boolean = true,
    containerColor: Color = nativeDetailTopBarSurfaceColor(),
    centerContent: (@Composable BoxScope.() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = containerColor,
        contentColor = colors.onSurface,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .heightIn(min = NativeDetailTopBarHeight)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                NativeTopBarIconButton(
                    onClick = onBack,
                    contentDescription = backContentDescription,
                    modifier = if (backTestTag != null) Modifier.testTag(backTestTag) else Modifier,
                ) {
                    ComposerGlyph("back")
                }
                if (centerContent != null) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center,
                        content = centerContent,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp, end = if (trailing == null) 10.dp else 4.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (title.isNotEmpty()) {
                            val hasSubtitle = subtitle.isNotBlank()
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = if (hasSubtitle) 16.sp else 17.sp,
                                    lineHeight = if (hasSubtitle) 20.sp else 22.sp,
                                ),
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (subtitle.isNotBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                ),
                                color = nativeDetailTopBarSubtitleColor(colors),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (trailing != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        content = trailing,
                    )
                }
            }
            if (showDivider) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = nativeDetailTopBarBorderColor(colors),
                )
            }
        }
    }
}
