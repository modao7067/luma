package io.github.modao7067.luma.gui.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

internal data class ContentBlockColors(
    val surface: Color,
    val header: Color,
    val selected: Color,
    val tab: Color,
)

internal data class ProcessCardColors(
    val bandSurface: Color,
    val bandBorder: Color,
    val border: Color,
    val divider: Color,
    val inputSurface: Color,
    val outputSurface: Color,
    val codeSurface: Color,
    val footerSurface: Color,
    val errorOutputSurface: Color,
    val gutterSurface: Color,
    val tabBarSurface: Color,
    val tabSurface: Color,
    val tabSelectedSurface: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val mutedText: Color,
    val errorText: Color,
    val linkText: Color,
)

internal fun contentBlockColors(colors: ColorScheme): ContentBlockColors =
    if (codePaletteDark(colors)) {
        ContentBlockColors(
            surface = colors.surfaceContainerHigh,
            header = colors.surfaceContainerHighest,
            selected = colors.surfaceBright,
            tab = colors.surfaceContainer,
        )
    } else {
        ContentBlockColors(
            surface = colors.surfaceContainer,
            header = colors.surfaceContainerHigh,
            selected = colors.surfaceContainerLowest,
            tab = colors.surfaceContainerHighest,
        )
    }

internal fun processCardColors(colors: ColorScheme): ProcessCardColors =
    if (codePaletteDark(colors)) {
        ProcessCardColors(
            bandSurface = colors.surfaceContainerLow,
            bandBorder = colors.outlineVariant.copy(alpha = 0.52f),
            border = colors.outlineVariant.copy(alpha = 0.65f),
            divider = colors.outlineVariant.copy(alpha = 0.45f),
            inputSurface = colors.surfaceContainerLowest,
            outputSurface = colors.surfaceContainerHigh,
            codeSurface = colors.surfaceContainerHigh,
            footerSurface = colors.surfaceContainerLowest,
            errorOutputSurface = colors.errorContainer.copy(alpha = 0.28f).compositeOver(colors.surfaceContainerHigh),
            gutterSurface = colors.surfaceContainer,
            tabBarSurface = colors.surfaceContainerLowest,
            tabSurface = colors.surfaceContainerLow,
            tabSelectedSurface = colors.surfaceContainerHigh,
            primaryText = colors.onSurface,
            secondaryText = colors.onSurfaceVariant,
            mutedText = colors.onSurfaceVariant.copy(alpha = 0.74f),
            errorText = colors.error,
            linkText = colors.primary,
        )
    } else {
        ProcessCardColors(
            bandSurface = colors.surfaceContainerLow,
            bandBorder = colors.outlineVariant.copy(alpha = 0.72f),
            border = colors.outlineVariant.copy(alpha = 0.80f),
            divider = colors.outlineVariant.copy(alpha = 0.56f),
            inputSurface = colors.surfaceContainerLowest,
            outputSurface = colors.surfaceContainer,
            codeSurface = colors.surfaceContainer,
            footerSurface = colors.surfaceContainerLowest,
            errorOutputSurface = colors.errorContainer.copy(alpha = 0.34f).compositeOver(colors.surfaceContainer),
            gutterSurface = colors.surfaceContainerHigh,
            tabBarSurface = colors.surfaceContainerLowest,
            tabSurface = colors.surfaceContainerLow,
            tabSelectedSurface = colors.surfaceContainer,
            primaryText = colors.onSurface,
            secondaryText = colors.onSurfaceVariant,
            mutedText = colors.onSurfaceVariant.copy(alpha = 0.78f),
            errorText = colors.error,
            linkText = colors.primary,
        )
    }
