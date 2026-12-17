package io.github.modao7067.luma.gui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.buildWorkspacePickerList
import io.github.modao7067.luma.gui.session.workspaceDisplayName
import io.github.modao7067.luma.gui.session.workspaceParentHint
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val WORKSPACE_ROW_HEIGHT_DP = 48
private const val WORKSPACE_PILL_HEIGHT_DP = 36
private const val WORKSPACE_ROW_GAP_DP = 4
private const val WORKSPACE_LIST_BOTTOM_GAP_DP = 14
private const val WORKSPACE_DOCK_GAP_DP = 10

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmptySessionWorkspacePicker(
    cwd: String,
    recentWorkspaces: List<String>,
    overlayPadding: PaddingValues,
    onSelectWorkspace: (String) -> Unit,
    onPickMore: () -> Unit,
    modifier: Modifier = Modifier,
    composerHasContent: Boolean = false,
    previewImeBottomPx: Int? = null,
    previewImeTargetPx: Int? = null,
) {
    val density = LocalDensity.current
    val inspection = LocalInspectionMode.current
    val interactive = LocalSessionInteractive.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme

    val model = remember(cwd, recentWorkspaces) {
        buildWorkspacePickerList(selectedCwd = cwd, recentWorkspaces = recentWorkspaces)
    }
    var retainedManualPath by remember { mutableStateOf(model.manualSlot) }
    if (model.manualSlot != null) retainedManualPath = model.manualSlot
    val manualVisible = model.manualSlot != null

    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    val latestPreviewImeBottom = rememberUpdatedState(previewImeBottomPx)
    val latestPreviewImeTarget = rememberUpdatedState(previewImeTargetPx)
    val latestOverlayPadding = rememberUpdatedState(overlayPadding)
    val latestComposerHasContent = rememberUpdatedState(composerHasContent)

    val hasPositiveTarget by remember(density, imeTargetInsets) {
        derivedStateOf {
            (latestPreviewImeTarget.value ?: imeTargetInsets.getBottom(density)) > 0
        }
    }
    var sawTargetInset by remember { mutableStateOf(false) }
    if (hasPositiveTarget && !sawTargetInset) {
        sawTargetInset = true
    }
    val peakImeBottomHolder = remember { mutableIntStateOf(0) }

    val imeOpeningOrHeldOpen by remember(density, imeInsets, imeTargetInsets) {
        derivedStateOf {
            val bottom = latestPreviewImeBottom.value ?: imeInsets.getBottom(density)
            val target = latestPreviewImeTarget.value ?: imeTargetInsets.getBottom(density)
            if (bottom <= 0 && target <= 0) {
                false
            } else if (target > 0) {
                true
            } else {
                !sawTargetInset && bottom >= peakImeBottomHolder.intValue && bottom > 0
            }
        }
    }
    val imeSettledOpen by remember(density, imeInsets, imeTargetInsets) {
        derivedStateOf {
            val bottom = latestPreviewImeBottom.value ?: imeInsets.getBottom(density)
            val target = latestPreviewImeTarget.value ?: imeTargetInsets.getBottom(density)
            if (target > 0) {
                bottom >= target
            } else {
                !sawTargetInset && bottom > 0 && bottom >= peakImeBottomHolder.intValue
            }
        }
    }
    val imeClosing by remember(density, imeInsets, imeTargetInsets) {
        derivedStateOf {
            val bottom = latestPreviewImeBottom.value ?: imeInsets.getBottom(density)
            val target = latestPreviewImeTarget.value ?: imeTargetInsets.getBottom(density)
            bottom > 0 && target <= 0 && (sawTargetInset || bottom < peakImeBottomHolder.intValue)
        }
    }
    val imeSettledClosed by remember(density, imeInsets, imeTargetInsets) {
        derivedStateOf {
            val bottom = latestPreviewImeBottom.value ?: imeInsets.getBottom(density)
            val target = latestPreviewImeTarget.value ?: imeTargetInsets.getBottom(density)
            bottom <= 0 && target <= 0
        }
    }

    val initialBottomPx = with(density) { overlayPadding.calculateBottomPadding().roundToPx() }
    val restingBottomHolder = remember { mutableIntStateOf(initialBottomPx) }
    val collapsingFromImeHolder = remember { mutableStateOf(false) }

    val othersAlpha = remember { Animatable(if (imeOpeningOrHeldOpen || imeClosing) 0f else 1f) }
    val pillProgress = remember { Animatable(if (imeSettledOpen) 1f else 0f) }
    val fallbackDropProgress = remember { Animatable(0f) }
    var needsFallbackDrop by remember { mutableStateOf(false) }

    LaunchedEffect(imeOpeningOrHeldOpen, imeSettledOpen, imeClosing, imeSettledClosed, needsFallbackDrop, inspection) {
        if (imeOpeningOrHeldOpen || imeClosing) {
            collapsingFromImeHolder.value = true
        }
        if (imeSettledClosed) {
            peakImeBottomHolder.intValue = 0
        }
        if (inspection) {
            othersAlpha.snapTo(if (imeOpeningOrHeldOpen || imeClosing) 0f else 1f)
            pillProgress.snapTo(if (imeSettledOpen || imeClosing) 1f else 0f)
            fallbackDropProgress.snapTo(if (imeSettledOpen && needsFallbackDrop) 1f else 0f)
            return@LaunchedEffect
        }
        when {
            imeSettledOpen -> coroutineScope {
                launch { othersAlpha.animateTo(0f, MaterialStandardMotion.fastEffectsSpec()) }
                launch { pillProgress.animateTo(1f, MaterialStandardMotion.defaultSpatialSpec()) }
                launch {
                    fallbackDropProgress.animateTo(
                        if (needsFallbackDrop) 1f else 0f,
                        MaterialStandardMotion.defaultSpatialSpec(),
                    )
                }
            }
            imeOpeningOrHeldOpen -> {
                othersAlpha.animateTo(0f, MaterialStandardMotion.fastEffectsSpec())
            }
            imeClosing -> coroutineScope {
                launch { othersAlpha.animateTo(0f, MaterialStandardMotion.fastEffectsSpec()) }
                launch { fallbackDropProgress.animateTo(0f, MaterialStandardMotion.defaultSpatialSpec()) }
            }
            imeSettledClosed -> coroutineScope {
                launch { fallbackDropProgress.animateTo(0f, MaterialStandardMotion.defaultSpatialSpec()) }
                launch { pillProgress.animateTo(0f, MaterialStandardMotion.defaultSpatialSpec()) }
                launch { othersAlpha.animateTo(1f, MaterialStandardMotion.defaultEffectsSpec()) }
            }
        }
    }

    val othersInteractive by remember(interactive) {
        derivedStateOf { interactive && !imeOpeningOrHeldOpen && !imeClosing && othersAlpha.value >= 0.5f }
    }
    val pillCompactMode by remember {
        derivedStateOf { imeOpeningOrHeldOpen || imeClosing || pillProgress.value >= 0.35f }
    }

    val horizontalInsetPx = with(density) { 16.dp.roundToPx() }
    val fullRowHeightPx = with(density) { WORKSPACE_ROW_HEIGHT_DP.dp.roundToPx() }
    val pillHeightPx = with(density) { WORKSPACE_PILL_HEIGHT_DP.dp.roundToPx() }
    val rowGapPx = with(density) { WORKSPACE_ROW_GAP_DP.dp.roundToPx() }
    val listBottomGapPx = with(density) { WORKSPACE_LIST_BOTTOM_GAP_DP.dp.roundToPx() }
    val dockGapPx = with(density) { WORKSPACE_DOCK_GAP_DP.dp.roundToPx() }
    val minPillWidthPx = with(density) { 72.dp.roundToPx() }

    val selectedBaseIndex = model.baseItems.indexOf(model.selectedCwd)
    val selectedIsManual = selectedBaseIndex < 0 && model.manualSlot != null

    Layout(
        modifier = modifier
            .fillMaxSize()
            .testTag("workspace-picker"),
        content = {
            model.baseItems.forEachIndexed { index, path ->
                val isSelected = index == selectedBaseIndex
                val name = workspaceDisplayName(path)
                val parentHint = if (name in model.duplicateNames) workspaceParentHint(path) else ""
                if (isSelected) {
                    SelectedWorkspaceCapsule(
                        path = path,
                        name = name,
                        parentHint = parentHint,
                        compact = pillCompactMode,
                        clickable = interactive && imeOpeningOrHeldOpen,
                        onClick = {
                            haptic.tick()
                            focusManager.clearFocus()
                            keyboard?.hide()
                        },
                        modifier = Modifier.layoutId("base:$index"),
                    )
                } else {
                    UnselectedWorkspaceRow(
                        path = path,
                        name = name,
                        parentHint = parentHint,
                        alphaProvider = { othersAlpha.value },
                        enabled = othersInteractive,
                        onClick = {
                            haptic.tick()
                            onSelectWorkspace(path)
                        },
                        modifier = Modifier.layoutId("base:$index"),
                    )
                }
            }
            Box(Modifier.layoutId("manual").testTag("workspace-manual-slot")) {
                AnimatedVisibility(
                    visible = manualVisible,
                    enter = expandVertically(
                        animationSpec = MaterialStandardMotion.defaultSpatialSpec(IntSize(1, 1)),
                        expandFrom = Alignment.Bottom,
                    ) + fadeIn(MaterialStandardMotion.fastEffectsSpec()),
                    exit = shrinkVertically(
                        animationSpec = MaterialStandardMotion.defaultSpatialSpec(IntSize(1, 1)),
                        shrinkTowards = Alignment.Bottom,
                    ) + fadeOut(MaterialStandardMotion.fastEffectsSpec()),
                ) {
                    val manualPath = model.manualSlot ?: retainedManualPath
                    if (manualPath != null) {
                        val name = workspaceDisplayName(manualPath)
                        val parentHint = if (name in model.duplicateNames) workspaceParentHint(manualPath) else ""
                        if (selectedIsManual && manualPath == model.selectedCwd) {
                            SelectedWorkspaceCapsule(
                                path = manualPath,
                                name = name,
                                parentHint = parentHint,
                                compact = pillCompactMode,
                                clickable = interactive && imeOpeningOrHeldOpen,
                                onClick = {
                                    haptic.tick()
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                },
                            )
                        } else {
                            UnselectedWorkspaceRow(
                                path = manualPath,
                                name = name,
                                parentHint = parentHint,
                                alphaProvider = { othersAlpha.value },
                                enabled = othersInteractive,
                                onClick = {
                                    haptic.tick()
                                    onSelectWorkspace(manualPath)
                                },
                            )
                        }
                    }
                }
            }
            Row(
                Modifier
                    .layoutId("more")
                    .fillMaxWidth()
                    .height(WORKSPACE_ROW_HEIGHT_DP.dp)
                    .graphicsLayer { alpha = othersAlpha.value }
                    .clip(CircleShape)
                    .then(if (!othersInteractive) Modifier.clearAndSetSemantics {} else Modifier)
                    .clickable(enabled = othersInteractive) {
                        haptic.tick()
                        onPickMore()
                    }
                    .testTag("workspace-more")
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                    MenuIcon(MenuSymbol.MORE, size = 20.dp, rotationDegrees = 90f)
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    tr("更多", "More"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(Modifier.layoutId("selected-measure").clearAndSetSemantics {}) {
                SelectedWorkspacePillMeasureProbe(
                    name = workspaceDisplayName(model.selectedCwd),
                )
            }
        },
    ) { measurables, constraints ->
        val containerW = constraints.maxWidth
        val containerH = constraints.maxHeight
        val currentOverlayPadding = latestOverlayPadding.value
        val liveImeBottomNow = latestPreviewImeBottom.value ?: imeInsets.getBottom(density)
        if (liveImeBottomNow > peakImeBottomHolder.intValue) {
            peakImeBottomHolder.intValue = liveImeBottomNow
        } else if (liveImeBottomNow <= 0 && imeSettledClosed) {
            peakImeBottomHolder.intValue = 0
        }
        val liveComposerTopFromBottomPx = currentOverlayPadding.calculateBottomPadding().roundToPx()
        val topClearancePx = currentOverlayPadding.calculateTopPadding().roundToPx()
        if (imeSettledClosed) {
            val currentResting = restingBottomHolder.intValue
            if (!collapsingFromImeHolder.value || latestComposerHasContent.value || currentResting <= 0) {
                restingBottomHolder.intValue = liveComposerTopFromBottomPx
                collapsingFromImeHolder.value = false
            } else if (liveComposerTopFromBottomPx <= currentResting) {
                restingBottomHolder.intValue = liveComposerTopFromBottomPx
                collapsingFromImeHolder.value = false
            }
        }
        val restingComposerTopFromBottomPx = restingBottomHolder.intValue

        val fullWidth = (containerW - horizontalInsetPx * 2).coerceAtLeast(1)
        val maxPillWidth = (fullWidth * 0.76f).roundToInt().coerceIn(minPillWidthPx.coerceAtMost(fullWidth), fullWidth)

        val probe = measurables.first { it.layoutId == "selected-measure" }
            .measure(Constraints(minWidth = 0, maxWidth = maxPillWidth, minHeight = 0, maxHeight = pillHeightPx))
        val targetPillWidth = probe.width.coerceIn(minPillWidthPx.coerceAtMost(fullWidth), maxPillWidth)

        val p = pillProgress.value.coerceIn(0f, 1f)
        val selectedWidth = (fullWidth + (targetPillWidth - fullWidth) * p).roundToInt().coerceIn(1, fullWidth)
        val selectedHeight = (fullRowHeightPx + (pillHeightPx - fullRowHeightPx) * p).roundToInt().coerceAtLeast(1)

        val basePlaceables = model.baseItems.indices.map { index ->
            val measurable = measurables.first { it.layoutId == "base:$index" }
            if (index == selectedBaseIndex) {
                measurable.measure(Constraints.fixed(selectedWidth, selectedHeight))
            } else {
                measurable.measure(Constraints.fixedWidth(fullWidth).copy(minHeight = 0, maxHeight = fullRowHeightPx))
            }
        }
        val manualMeasurable = measurables.first { it.layoutId == "manual" }
        val manualPlaceable = if (selectedIsManual) {
            manualMeasurable.measure(Constraints(minWidth = selectedWidth, maxWidth = selectedWidth, minHeight = 0, maxHeight = selectedHeight))
        } else {
            manualMeasurable.measure(Constraints(minWidth = fullWidth, maxWidth = fullWidth, minHeight = 0, maxHeight = fullRowHeightPx))
        }
        val morePlaceable = measurables.first { it.layoutId == "more" }
            .measure(Constraints.fixed(fullWidth, fullRowHeightPx))

        var cursorBottom = restingComposerTopFromBottomPx + listBottomGapPx
        val moreBottom = cursorBottom
        cursorBottom += morePlaceable.height + rowGapPx

        val manualHasHeight = manualPlaceable.height > 0
        val manualBottom = cursorBottom
        if (manualHasHeight) {
            val manualSlotHeight = if (selectedIsManual && p > 0f) {
                maxOf(manualPlaceable.height, fullRowHeightPx)
            } else {
                manualPlaceable.height
            }
            cursorBottom += manualSlotHeight + rowGapPx
        }

        val baseBottoms = IntArray(basePlaceables.size)
        for (i in basePlaceables.lastIndex downTo 0) {
            baseBottoms[i] = cursorBottom
            val slotHeight = if (i == selectedBaseIndex) fullRowHeightPx else basePlaceables[i].height
            cursorBottom += slotHeight + rowGapPx
        }

        val liveDockBottom = liveComposerTopFromBottomPx + dockGapPx
        val selectedRestingSlotBottom = when {
            selectedIsManual -> manualBottom
            selectedBaseIndex in baseBottoms.indices -> baseBottoms[selectedBaseIndex]
            else -> moreBottom
        }
        val selectedRestingBottom = selectedRestingSlotBottom + (fullRowHeightPx - selectedHeight) / 2
        val shouldDrop = imeSettledOpen && liveDockBottom < selectedRestingBottom
        if (needsFallbackDrop != shouldDrop) {
            needsFallbackDrop = shouldDrop
        }
        val pushedBottom = maxOf(selectedRestingBottom, liveDockBottom)
        val dropFraction = fallbackDropProgress.value.coerceIn(0f, 1f)
        val activeSelectedBottom = (pushedBottom + (liveDockBottom - pushedBottom) * dropFraction).roundToInt()

        layout(containerW, containerH) {
            val moreY = (containerH - moreBottom - morePlaceable.height).coerceAtLeast(topClearancePx)
            morePlaceable.placeRelative(horizontalInsetPx, moreY)

            if (manualHasHeight) {
                val bottom = if (selectedIsManual) activeSelectedBottom else manualBottom
                val manualY = (containerH - bottom - manualPlaceable.height).coerceAtLeast(topClearancePx)
                manualPlaceable.placeRelative(horizontalInsetPx, manualY)
            }

            for (i in basePlaceables.indices) {
                val placeable = basePlaceables[i]
                val bottom = if (i == selectedBaseIndex) activeSelectedBottom else baseBottoms[i]
                val y = (containerH - bottom - placeable.height).coerceAtLeast(topClearancePx)
                placeable.placeRelative(horizontalInsetPx, y)
            }
        }
    }
}

@Composable
private fun SelectedWorkspaceCapsule(
    path: String,
    name: String,
    parentHint: String,
    compact: Boolean,
    clickable: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = clickable,
        shape = CircleShape,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier
            .testTag("workspace-selected")
            .semantics {
                selected = true
                role = Role.Button
                contentDescription = if (compact) {
                    tr("当前工作区：$name，点击切换", "Current workspace: $name, tap to change")
                } else {
                    tr("已选工作区：$path", "Selected workspace: $path")
                }
            },
    ) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Start,
        ) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                MenuIcon(MenuSymbol.FOLDER_FILLED, size = 19.dp)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (parentHint.isNotEmpty() && !compact) {
                Spacer(Modifier.width(8.dp))
                Text(
                    parentHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
    }
}

@Composable
private fun SelectedWorkspacePillMeasureProbe(name: String) {
    Row(
        Modifier.padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MenuIcon(MenuSymbol.FOLDER_FILLED, size = 19.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun UnselectedWorkspaceRow(
    path: String,
    name: String,
    parentHint: String,
    alphaProvider: () -> Float,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .height(WORKSPACE_ROW_HEIGHT_DP.dp)
            .graphicsLayer { alpha = alphaProvider() }
            .clip(CircleShape)
            .then(if (!enabled) Modifier.clearAndSetSemantics {} else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
            .testTag("workspace-item:$path")
            .semantics {
                selected = false
                role = Role.Button
                contentDescription = tr("选择工作区：$path", "Select workspace: $path")
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
            MenuIcon(MenuSymbol.FOLDER, size = 20.dp)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (parentHint.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            Text(
                parentHint,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
    }
}
