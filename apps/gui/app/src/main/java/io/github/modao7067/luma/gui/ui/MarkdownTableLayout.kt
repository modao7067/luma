package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class TableColumnDemand(val contentWidth: Int, val preferredWidth: Int, val floorWidth: Int) {
    private val weight = sqrt(max(1f, contentWidth.toFloat() / preferredWidth.coerceAtLeast(1)))

    fun widthAt(level: Float): Int =
        max(min(floorWidth, preferredWidth), min(preferredWidth, (level * weight).toInt()))
}

internal fun fitTableColumns(columns: List<TableColumnDemand>, availableWidth: Int): IntArray {
    val preferred = IntArray(columns.size) { columns[it].preferredWidth }
    if (preferred.sum() <= availableWidth) return preferred
    if (columns.sumOf { it.widthAt(0f) } > availableWidth) return preferred
    var low = 0f
    var high = preferred.max().toFloat()
    repeat(24) {
        val level = (low + high) / 2f
        if (columns.sumOf { it.widthAt(level) } <= availableWidth) low = level else high = level
    }
    val widths = IntArray(columns.size) { columns[it].widthAt(low) }
    var remaining = availableWidth - widths.sum()
    for (index in columns.indices) {
        if (remaining <= 0) break
        val added = min(remaining, preferred[index] - widths[index])
        widths[index] += added
        remaining -= added
    }
    return widths
}

internal fun Modifier.horizontalScrollEdgeFade(state: ScrollState, width: Dp): Modifier = this
    .graphicsLayer {
        compositingStrategy = if (state.maxValue in 1 until Int.MAX_VALUE) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    }
    .drawWithContent {
        drawContent()
        if (state.maxValue !in 1 until Int.MAX_VALUE) return@drawWithContent
        val fade = width.toPx()
        val before = min(fade, state.value.toFloat())
        val after = min(fade, (state.maxValue - state.value).toFloat())
        val start = if (layoutDirection == LayoutDirection.Ltr) before else after
        val end = if (layoutDirection == LayoutDirection.Ltr) after else before
        if (start > 0.5f) {
            drawRect(
                brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = start),
                size = Size(start, size.height),
                blendMode = BlendMode.DstIn,
            )
        }
        if (end > 0.5f) {
            drawRect(
                brush = Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - end, endX = size.width),
                topLeft = Offset(size.width - end, 0f),
                size = Size(end, size.height),
                blendMode = BlendMode.DstIn,
            )
        }
    }
