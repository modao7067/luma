package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DetailPageHeader(
    title: String,
    onBack: () -> Unit,
    subtitle: String = "",
    backLabel: String = tr("返回", "Back"),
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val backElastic = rememberElasticPress()
    val colors = MaterialTheme.colorScheme
    val hasSubtitle = subtitle.isNotBlank()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        LiquidGlass(
            Modifier.size(FloatingChromeSize)
                .liquidClickable(press = backElastic, onClick = onBack)
                .semantics { contentDescription = backLabel },
            cornerRadius = FloatingChromeRadius,
            press = backElastic,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ComposerGlyph("back") }
        }
        LiquidGlass(Modifier.weight(1f).heightIn(min = FloatingChromeSize), cornerRadius = FloatingChromeRadius) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = FloatingChromeSize)
                    .padding(horizontal = 16.dp, vertical = if (hasSubtitle) 4.dp else 0.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = if (hasSubtitle) 15.sp else 16.sp,
                        lineHeight = if (hasSubtitle) 18.sp else 20.sp,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasSubtitle) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                        ),
                        color = nativeDetailTopBarSubtitleColor(colors),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        trailing()
    }
}
