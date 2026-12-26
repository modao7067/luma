// Adapted from chen08209/prism_ui under GPL-3.0. See apps/gui/third-party/prism-ui/.
package io.github.modao7067.luma.gui.ui

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val MAX_BAND_CONSUMERS = 16
private const val BAND_COVERAGE_FALLBACK_RATIO = 0.85f
private const val BAND_QUANT_DP = 16f
private const val SHRINK_HYSTERESIS_FRAMES = 30
private const val TRANSITION_COOLDOWN_NS = 200_000_000L
private val StaticLayerModifier = Modifier.graphicsLayer {}

internal class GlassConsumerSlot(
    var useHaze: Boolean,
) {
    var offsetX: Float = 0f
    var offsetY: Float = 0f
    var width: Float = 0f
    var height: Float = 0f
    var hasBounds: Boolean = false
    var transitioning: Boolean = false
    var invalidateDraw: (() -> Unit)? = null
}

@Stable
internal class GlassScene(
    val layer: GraphicsLayer,
    val regularLayer: GraphicsLayer,
    val hazeLayer: GraphicsLayer,
    val regularScale: Float = PrismGlassDefaults.regularScale,
    val hazeScale: Float = PrismGlassDefaults.hazeScale,
    internal val band0RegularLayer: GraphicsLayer? = null,
    internal val band0HazeLayer: GraphicsLayer? = null,
    internal val band1RegularLayer: GraphicsLayer? = null,
    internal val band1HazeLayer: GraphicsLayer? = null,
) {
    var rootCoordinates: androidx.compose.ui.layout.LayoutCoordinates? = null
    var regularConsumers by mutableIntStateOf(0)
        internal set
    var hazeConsumers by mutableIntStateOf(0)
        internal set

    internal val consumers = ArrayList<GlassConsumerSlot>(8)
    internal var invalidateBackdropDraw: (() -> Unit)? = null
    internal var bandMode: Boolean = false
    internal var bandCount: Int = 0
    internal var band0TopPx: Float = 0f
    internal var band0BottomPx: Float = 0f
    internal var band0HasHaze: Boolean = false
    internal var band1TopPx: Float = 0f
    internal var band1BottomPx: Float = 0f
    internal var band1HasHaze: Boolean = false

    private var lastViewportWidth: Float = -1f
    private var lastViewportHeight: Float = -1f
    private var lastRegularPadPx: Float = 0f
    private var lastHazePadPx: Float = 0f
    private var lastImeBottomPx: Int = -1
    private var fullScreenUntilNs: Long = 0L
    private var shrinkStableFrames: Int = 0
    private var heldBandCount: Int = 0
    private val heldTop = FloatArray(2)
    private val heldBot = FloatArray(2)
    private val heldHaze = BooleanArray(2)
    private val scratchTop = FloatArray(MAX_BAND_CONSUMERS)
    private val scratchBot = FloatArray(MAX_BAND_CONSUMERS)
    private val scratchHaze = BooleanArray(MAX_BAND_CONSUMERS)
    private val mergedTop = FloatArray(MAX_BAND_CONSUMERS)
    private val mergedBot = FloatArray(MAX_BAND_CONSUMERS)
    private val mergedHaze = BooleanArray(MAX_BAND_CONSUMERS)
    private val candidateTop = FloatArray(2)
    private val candidateBot = FloatArray(2)
    private val candidateHaze = BooleanArray(2)

    fun localOffsetOf(coordinates: androidx.compose.ui.layout.LayoutCoordinates): Offset {
        val root = rootCoordinates
        return if (root != null && root.isAttached && coordinates.isAttached) {
            root.localPositionOf(coordinates, Offset.Zero)
        } else {
            Offset.Zero
        }
    }

    internal fun registerConsumer(slot: GlassConsumerSlot) {
        if (!consumers.contains(slot)) {
            consumers.add(slot)
        }
        invalidateBackdropAndConsumers()
    }

    internal fun unregisterConsumer(slot: GlassConsumerSlot) {
        consumers.remove(slot)
        invalidateBackdropAndConsumers()
    }

    internal fun seedImeBottom(imeBottomPx: Int) {
        if (lastImeBottomPx < 0) {
            lastImeBottomPx = imeBottomPx
        }
    }

    internal fun observeImeBottom(imeBottomPx: Int, nowNs: Long = System.nanoTime()): Boolean {
        if (lastImeBottomPx < 0) {
            lastImeBottomPx = imeBottomPx
            return false
        }
        if (lastImeBottomPx == imeBottomPx) return false
        lastImeBottomPx = imeBottomPx
        fullScreenUntilNs = max(fullScreenUntilNs, nowNs + TRANSITION_COOLDOWN_NS)
        heldBandCount = 0
        shrinkStableFrames = 0
        return true
    }

    internal fun triggerTransitionFallback(nowNs: Long = System.nanoTime()) {
        fullScreenUntilNs = max(fullScreenUntilNs, nowNs + TRANSITION_COOLDOWN_NS)
        shrinkStableFrames = 0
    }

    internal fun invalidateAllConsumers() {
        for (i in 0 until consumers.size) {
            consumers[i].invalidateDraw?.invoke()
        }
    }

    internal fun invalidateBackdropAndConsumers() {
        invalidateBackdropDraw?.invoke()
        invalidateAllConsumers()
    }

    internal fun updateConsumerBounds(
        slot: GlassConsumerSlot,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
    ): Boolean {
        val valid = w > 0f && h > 0f
        if (slot.hasBounds == valid &&
            slot.offsetX == x &&
            slot.offsetY == y &&
            slot.width == w &&
            slot.height == h
        ) {
            return false
        }
        val wasPlaced = slot.hasBounds
        val verticalMoved = wasPlaced && (slot.offsetY != y || slot.height != h)
        val largeVerticalMove = wasPlaced && (abs(slot.offsetY - y) > 0.5f || abs(slot.height - h) > 0.5f)
        slot.offsetX = x
        slot.offsetY = y
        slot.width = w
        slot.height = h
        slot.hasBounds = valid
        if (!wasPlaced || !valid) {
            invalidateBackdropAndConsumers()
        } else if (bandMode && verticalMoved && !isCoveredByActiveBand(slot)) {
            triggerTransitionFallback()
            invalidateBackdropAndConsumers()
        } else if (!bandMode && largeVerticalMove) {
            triggerTransitionFallback()
        }
        return true
    }

    private fun isCoveredByActiveBand(slot: GlassConsumerSlot): Boolean {
        if (!bandMode || bandCount <= 0 || lastViewportHeight <= 0f) return false
        val pad = if (slot.useHaze) lastHazePadPx else lastRegularPadPx
        val reqTop = (slot.offsetY - pad).coerceIn(0f, lastViewportHeight)
        val reqBot = (slot.offsetY + slot.height + pad).coerceIn(0f, lastViewportHeight)
        if (reqTop >= band0TopPx - 0.5f && reqBot <= band0BottomPx + 0.5f && (!slot.useHaze || band0HasHaze)) {
            return true
        }
        if (bandCount >= 2 && reqTop >= band1TopPx - 0.5f && reqBot <= band1BottomPx + 0.5f && (!slot.useHaze || band1HasHaze)) {
            return true
        }
        return false
    }

    internal fun resolveBandIndex(useHaze: Boolean, panelTopPx: Float, panelBottomPx: Float): Int {
        if (!bandMode || bandCount <= 0) return -1
        val limit = lastViewportHeight.coerceAtLeast(1f)
        val clampedTop = panelTopPx.coerceIn(0f, limit)
        val clampedBot = panelBottomPx.coerceIn(0f, limit)
        if (clampedTop >= band0TopPx - 0.5f &&
            clampedBot <= band0BottomPx + 0.5f &&
            (!useHaze || band0HasHaze)
        ) {
            return 0
        }
        if (bandCount >= 2 &&
            clampedTop >= band1TopPx - 0.5f &&
            clampedBot <= band1BottomPx + 0.5f &&
            (!useHaze || band1HasHaze)
        ) {
            return 1
        }
        return -1
    }

    internal fun planBands(
        viewportWidth: Float,
        viewportHeight: Float,
        backdropBlur: PrismBackdropBlur,
        menuActive: Boolean,
        density: Float,
        nowNs: Long,
    ): Boolean {
        val prevMode = bandMode
        val prevCount = bandCount
        val prev0Top = band0TopPx
        val prev0Bot = band0BottomPx
        val prev0Haze = band0HasHaze
        val prev1Top = band1TopPx
        val prev1Bot = band1BottomPx
        val prev1Haze = band1HasHaze

        lastRegularPadPx = backdropBlur.regularPadPx
        lastHazePadPx = backdropBlur.hazePadPx

        val hasBandLayers = band0RegularLayer != null &&
            band0HazeLayer != null &&
            band1RegularLayer != null &&
            band1HazeLayer != null
        val count = consumers.size
        if (!hasBandLayers ||
            viewportWidth <= 0f ||
            viewportHeight <= 0f ||
            menuActive ||
            nowNs < fullScreenUntilNs ||
            count == 0 ||
            count > MAX_BAND_CONSUMERS
        ) {
            bandMode = false
            bandCount = 0
            if (menuActive || viewportWidth != lastViewportWidth || viewportHeight != lastViewportHeight || count == 0) {
                heldBandCount = 0
                shrinkStableFrames = 0
            }
            lastViewportWidth = viewportWidth
            lastViewportHeight = viewportHeight
            return prevMode != bandMode || prevCount != bandCount
        }

        for (i in 0 until count) {
            val slot = consumers[i]
            if (!slot.hasBounds || slot.transitioning || slot.width <= 0f || slot.height <= 0f) {
                bandMode = false
                bandCount = 0
                lastViewportWidth = viewportWidth
                lastViewportHeight = viewportHeight
                return prevMode != bandMode || prevCount != bandCount
            }
            val pad = if (slot.useHaze) backdropBlur.hazePadPx else backdropBlur.regularPadPx
            scratchTop[i] = (slot.offsetY - pad).coerceIn(0f, viewportHeight)
            scratchBot[i] = (slot.offsetY + slot.height + pad).coerceIn(0f, viewportHeight)
            scratchHaze[i] = slot.useHaze
        }

        for (i in 1 until count) {
            val keyTop = scratchTop[i]
            val keyBot = scratchBot[i]
            val keyHaze = scratchHaze[i]
            var j = i - 1
            while (j >= 0 && scratchTop[j] > keyTop) {
                scratchTop[j + 1] = scratchTop[j]
                scratchBot[j + 1] = scratchBot[j]
                scratchHaze[j + 1] = scratchHaze[j]
                j--
            }
            scratchTop[j + 1] = keyTop
            scratchBot[j + 1] = keyBot
            scratchHaze[j + 1] = keyHaze
        }

        val mergeGapPx = max(BAND_QUANT_DP * density, backdropBlur.hazeGridStepPx.toFloat())
        var mergedCount = 0
        for (i in 0 until count) {
            val top = scratchTop[i]
            val bot = scratchBot[i]
            val haze = scratchHaze[i]
            if (mergedCount == 0 || top > mergedBot[mergedCount - 1] + mergeGapPx) {
                mergedTop[mergedCount] = top
                mergedBot[mergedCount] = bot
                mergedHaze[mergedCount] = haze
                mergedCount++
            } else {
                mergedBot[mergedCount - 1] = max(mergedBot[mergedCount - 1], bot)
                mergedHaze[mergedCount - 1] = mergedHaze[mergedCount - 1] || haze
            }
        }

        if (mergedCount == 0 || mergedCount > 2) {
            bandMode = false
            bandCount = 0
            heldBandCount = 0
            shrinkStableFrames = 0
            lastViewportWidth = viewportWidth
            lastViewportHeight = viewportHeight
            return prevMode != bandMode || prevCount != bandCount
        }

        val sameViewport = lastViewportWidth == viewportWidth && lastViewportHeight == viewportHeight
        var anyGrewOrReset = !sameViewport || heldBandCount != mergedCount
        var anyLargeSlack = false
        for (k in 0 until mergedCount) {
            val haze = mergedHaze[k]
            val grid = if (haze) backdropBlur.hazeGridStepPx else backdropBlur.regularGridStepPx
            val quantStep = quantStepFor(grid, density)
            val reqTop = snapDown(mergedTop[k], grid)
            val reqBot = snapUp(mergedBot[k], grid, viewportHeight)
            if (sameViewport && heldBandCount == mergedCount && heldHaze[k] == haze) {
                val hTop = heldTop[k]
                val hBot = heldBot[k]
                if (hTop <= reqTop && hBot >= reqBot) {
                    val slack = (reqTop - hTop) + (hBot - reqBot)
                    if (slack >= quantStep * 2f) {
                        anyLargeSlack = true
                    }
                    candidateTop[k] = hTop
                    candidateBot[k] = hBot
                } else {
                    anyGrewOrReset = true
                    if (hTop <= reqBot && reqTop <= hBot) {
                        candidateTop[k] = snapDown(min(hTop, reqTop), quantStep)
                        candidateBot[k] = snapUp(max(hBot, reqBot), quantStep, viewportHeight)
                    } else {
                        candidateTop[k] = snapDown(reqTop, quantStep)
                        candidateBot[k] = snapUp(reqBot, quantStep, viewportHeight)
                    }
                }
            } else {
                anyGrewOrReset = true
                candidateTop[k] = snapDown(reqTop, quantStep)
                candidateBot[k] = snapUp(reqBot, quantStep, viewportHeight)
            }
            candidateHaze[k] = haze
        }

        if (anyGrewOrReset || !anyLargeSlack) {
            shrinkStableFrames = 0
        } else {
            shrinkStableFrames++
            if (shrinkStableFrames >= SHRINK_HYSTERESIS_FRAMES) {
                for (k in 0 until mergedCount) {
                    val haze = mergedHaze[k]
                    val grid = if (haze) backdropBlur.hazeGridStepPx else backdropBlur.regularGridStepPx
                    val quantStep = quantStepFor(grid, density)
                    candidateTop[k] = snapDown(mergedTop[k], quantStep)
                    candidateBot[k] = snapUp(mergedBot[k], quantStep, viewportHeight)
                }
                shrinkStableFrames = 0
            }
        }

        var finalCount = mergedCount
        if (finalCount == 2 && candidateBot[0] >= candidateTop[1]) {
            val combinedHaze = candidateHaze[0] || candidateHaze[1]
            val combinedGrid = if (combinedHaze) backdropBlur.hazeGridStepPx else backdropBlur.regularGridStepPx
            candidateTop[0] = snapDown(min(candidateTop[0], candidateTop[1]), combinedGrid)
            candidateBot[0] = snapUp(max(candidateBot[0], candidateBot[1]), combinedGrid, viewportHeight)
            candidateHaze[0] = combinedHaze
            finalCount = 1
        }

        val totalHeight = (candidateBot[0] - candidateTop[0]) +
            if (finalCount == 2) candidateBot[1] - candidateTop[1] else 0f
        lastViewportWidth = viewportWidth
        lastViewportHeight = viewportHeight

        if (totalHeight <= 0f || totalHeight >= viewportHeight * BAND_COVERAGE_FALLBACK_RATIO) {
            bandMode = false
            bandCount = 0
            heldBandCount = 0
            shrinkStableFrames = 0
            return prevMode != bandMode || prevCount != bandCount
        }

        bandMode = true
        bandCount = finalCount
        band0TopPx = candidateTop[0]
        band0BottomPx = candidateBot[0]
        band0HasHaze = candidateHaze[0]
        if (finalCount == 2) {
            band1TopPx = candidateTop[1]
            band1BottomPx = candidateBot[1]
            band1HasHaze = candidateHaze[1]
        } else {
            band1TopPx = 0f
            band1BottomPx = 0f
            band1HasHaze = false
        }
        heldBandCount = finalCount
        heldTop[0] = band0TopPx
        heldBot[0] = band0BottomPx
        heldHaze[0] = band0HasHaze
        if (finalCount == 2) {
            heldTop[1] = band1TopPx
            heldBot[1] = band1BottomPx
            heldHaze[1] = band1HasHaze
        }
        return prevMode != bandMode ||
            prevCount != bandCount ||
            prev0Top != band0TopPx ||
            prev0Bot != band0BottomPx ||
            prev0Haze != band0HasHaze ||
            prev1Top != band1TopPx ||
            prev1Bot != band1BottomPx ||
            prev1Haze != band1HasHaze
    }

    private fun quantStepFor(grid: Int, density: Float): Int {
        val safeGrid = grid.coerceAtLeast(1)
        val steps = ceil(BAND_QUANT_DP * density / safeGrid.toFloat()).toInt().coerceAtLeast(1)
        return steps * safeGrid
    }

    private fun snapDown(value: Float, step: Int): Float {
        val s = step.coerceAtLeast(1).toFloat()
        return (floor(value / s) * s).coerceAtLeast(0f)
    }

    private fun snapUp(value: Float, step: Int, limit: Float): Float {
        val s = step.coerceAtLeast(1).toFloat()
        return min(limit, ceil(value / s) * s)
    }
}

internal val LocalGlassScene = staticCompositionLocalOf<GlassScene?> { null }

internal val FloatingChromeSize = 44.dp
internal val FloatingChromeRadius = 22.dp
internal val FloatingChromeHorizontalPadding = 12.dp
internal val FloatingChromeVerticalPadding = 6.dp
private val FloatingChromeTopReadingInset = 10.dp
internal val FloatingChromeTopContentGap = FloatingChromeVerticalPadding + FloatingChromeTopReadingInset
internal val FloatingOverlayBottomGap = 8.dp

@Composable
internal fun Modifier.liquidClickable(
    enabled: Boolean = true,
    stretch: Boolean = true,
    blockDrawerSwipe: Boolean = true,
    press: ElasticPressState = rememberElasticPress(),
    onClick: () -> Unit,
): Modifier {
    val haptic = LocalHapticFeedback.current
    return this
        .elasticPress(enabled = enabled, stretch = stretch, state = press)
        .blockHorizontalPageSwipe(enabled = enabled && blockDrawerSwipe)
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = enabled,
        ) {
            haptic.tick()
            onClick()
        }
}

@Immutable
internal class PrismBackdropBlur(
    val regularScale: Float,
    val hazeScale: Float,
    val regularEffect: androidx.compose.ui.graphics.RenderEffect,
    val hazeEffect: androidx.compose.ui.graphics.RenderEffect,
    val regularGridStepPx: Int = 1,
    val hazeGridStepPx: Int = 1,
    val regularPadPx: Float = 0f,
    val hazePadPx: Float = 0f,
)

@Composable
internal fun rememberPrismBackdropBlur(density: Float): PrismBackdropBlur = remember(density) {
    val regScale = PrismGlassDefaults.regularScaleFor(density)
    val hzScale = PrismGlassDefaults.hazeScaleFor(density)
    val regSigma = PrismGlassDefaults.effectiveCaptureSigma(PrismGlassDefaults.regularBlurDp, density, regScale)
    val regRadius = PrismGlassDefaults.blurSigmaToAndroidRadius(regSigma)
    val step = hzScale / regScale
    val targetHazeSigma = PrismGlassDefaults.effectiveCaptureSigma(PrismGlassDefaults.hazeBlurDp, density, hzScale)
    val existingHazeSigma = PrismGlassDefaults.regularBlurDp * density * regScale * step
    val extraHazeSigma = PrismGlassDefaults.cascadeExtraSigma(targetHazeSigma, existingHazeSigma)
    val hazeRadius = PrismGlassDefaults.blurSigmaToAndroidRadius(extraHazeSigma)
    PrismBackdropBlur(
        regularScale = regScale,
        hazeScale = hzScale,
        regularEffect = RenderEffect.createBlurEffect(regRadius, regRadius, Shader.TileMode.CLAMP).asComposeRenderEffect(),
        hazeEffect = RenderEffect.createBlurEffect(hazeRadius, hazeRadius, Shader.TileMode.CLAMP).asComposeRenderEffect(),
        regularGridStepPx = PrismGlassDefaults.bandGridStepPx(density, includeHaze = false),
        hazeGridStepPx = PrismGlassDefaults.bandGridStepPx(density, includeHaze = true),
        regularPadPx = PrismGlassDefaults.regularBlurPaddingPx(density),
        hazePadPx = PrismGlassDefaults.hazeBlurPaddingPx(density),
    )
}

private data class GlassBackdropElement(
    val scene: GlassScene,
    val menuHost: MorphMenuHost,
    val backdropBlur: PrismBackdropBlur,
    val background: Color,
    val topHeight: Int,
    val bottomHeight: Int,
    val contentTopInsetPx: Float,
    val contentBottomInsetPx: Float,
    val imeBottomPx: Int,
    val menuActive: Boolean,
) : ModifierNodeElement<GlassBackdropNode>() {
    override fun create(): GlassBackdropNode = GlassBackdropNode(
        scene = scene,
        menuHost = menuHost,
        backdropBlur = backdropBlur,
        background = background,
        topHeight = topHeight,
        bottomHeight = bottomHeight,
        contentTopInsetPx = contentTopInsetPx,
        contentBottomInsetPx = contentBottomInsetPx,
        imeBottomPx = imeBottomPx,
        menuActive = menuActive,
    )

    override fun update(node: GlassBackdropNode) {
        node.updateParams(
            scene = scene,
            menuHost = menuHost,
            backdropBlur = backdropBlur,
            background = background,
            topHeight = topHeight,
            bottomHeight = bottomHeight,
            contentTopInsetPx = contentTopInsetPx,
            contentBottomInsetPx = contentBottomInsetPx,
            imeBottomPx = imeBottomPx,
            menuActive = menuActive,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "glassBackdrop"
    }
}

private class GlassBackdropNode(
    var scene: GlassScene,
    var menuHost: MorphMenuHost,
    var backdropBlur: PrismBackdropBlur,
    var background: Color,
    var topHeight: Int,
    var bottomHeight: Int,
    var contentTopInsetPx: Float,
    var contentBottomInsetPx: Float,
    var imeBottomPx: Int,
    var menuActive: Boolean,
) : Modifier.Node(), DrawModifierNode {
    private val invalidator: () -> Unit = {
        if (isAttached) invalidateDraw()
    }
    private var cachedWidth: Float = -1f
    private var cachedHeight: Float = -1f
    private var cachedTopHeight: Int = -1
    private var cachedBottomHeight: Int = -1
    private var cachedTopInsetPx: Float = -1f
    private var cachedBottomInsetPx: Float = -1f
    private var cachedBackground: Color = Color.Unspecified
    private var cachedUpper: Float = 1f
    private var cachedLowerStart: Float = 0f
    private var cachedUpperBrush: Brush? = null
    private var cachedLowerBrush: Brush? = null

    init {
        scene.seedImeBottom(imeBottomPx)
    }

    override fun onAttach() {
        scene.invalidateBackdropDraw = invalidator
    }

    override fun onDetach() {
        if (scene.invalidateBackdropDraw === invalidator) {
            scene.invalidateBackdropDraw = null
        }
    }

    fun updateParams(
        scene: GlassScene,
        menuHost: MorphMenuHost,
        backdropBlur: PrismBackdropBlur,
        background: Color,
        topHeight: Int,
        bottomHeight: Int,
        contentTopInsetPx: Float,
        contentBottomInsetPx: Float,
        imeBottomPx: Int,
        menuActive: Boolean,
    ) {
        val sceneChanged = this.scene !== scene
        if (sceneChanged) {
            if (this.scene.invalidateBackdropDraw === invalidator) {
                this.scene.invalidateBackdropDraw = null
            }
            this.scene = scene
            if (isAttached) {
                scene.invalidateBackdropDraw = invalidator
            }
            scene.seedImeBottom(imeBottomPx)
        }
        val imeMoved = if (this.imeBottomPx != imeBottomPx) {
            this.imeBottomPx = imeBottomPx
            scene.observeImeBottom(imeBottomPx)
        } else {
            false
        }
        val menuToggled = this.menuActive != menuActive
        val visualChanged = sceneChanged ||
            this.menuHost !== menuHost ||
            this.backdropBlur !== backdropBlur ||
            this.background != background ||
            this.topHeight != topHeight ||
            this.bottomHeight != bottomHeight ||
            this.contentTopInsetPx != contentTopInsetPx ||
            this.contentBottomInsetPx != contentBottomInsetPx ||
            menuToggled ||
            imeMoved
        this.menuHost = menuHost
        this.backdropBlur = backdropBlur
        this.background = background
        this.topHeight = topHeight
        this.bottomHeight = bottomHeight
        this.contentTopInsetPx = contentTopInsetPx
        this.contentBottomInsetPx = contentBottomInsetPx
        this.menuActive = menuActive
        if (imeMoved || menuToggled || sceneChanged) {
            scene.invalidateAllConsumers()
        }
        if (visualChanged && isAttached) {
            invalidateDraw()
        }
    }

    private fun ensureGradients(width: Float, height: Float) {
        if (cachedUpperBrush != null &&
            cachedLowerBrush != null &&
            cachedWidth == width &&
            cachedHeight == height &&
            cachedTopHeight == topHeight &&
            cachedBottomHeight == bottomHeight &&
            cachedTopInsetPx == contentTopInsetPx &&
            cachedBottomInsetPx == contentBottomInsetPx &&
            cachedBackground == background
        ) {
            return
        }
        val safeHeight = height.coerceAtLeast(1f)
        val upper = ((topHeight.toFloat() + contentTopInsetPx) * 1.18f).coerceIn(1f, safeHeight)
        val lower = ((bottomHeight.toFloat() + contentBottomInsetPx) * 1.12f).coerceIn(1f, safeHeight)
        val lowerStart = (height - lower).coerceAtLeast(0f)
        val statusFrac = (contentTopInsetPx / upper).coerceIn(0f, 0.5f)
        cachedUpperBrush = if (statusFrac > 0.01f) Brush.verticalGradient(
            0f to background.copy(alpha = 0.97f),
            statusFrac to background.copy(alpha = 0.92f),
            maxOf(0.62f, statusFrac + 0.01f) to background.copy(alpha = 0.62f),
            1f to background.copy(alpha = 0f),
            startY = 0f,
            endY = upper,
        ) else Brush.verticalGradient(
            0f to background.copy(alpha = 0.95f),
            0.62f to background.copy(alpha = 0.62f),
            1f to background.copy(alpha = 0f),
            startY = 0f,
            endY = upper,
        )
        cachedLowerBrush = Brush.verticalGradient(
            0f to background.copy(alpha = 0f),
            0.38f to background.copy(alpha = 0.62f),
            1f to background.copy(alpha = 0.96f),
            startY = lowerStart,
            endY = height,
        )
        cachedUpper = upper
        cachedLowerStart = lowerStart
        cachedWidth = width
        cachedHeight = height
        cachedTopHeight = topHeight
        cachedBottomHeight = bottomHeight
        cachedTopInsetPx = contentTopInsetPx
        cachedBottomInsetPx = contentBottomInsetPx
        cachedBackground = background
    }

    private fun ensureLayerEffect(layer: GraphicsLayer, effect: androidx.compose.ui.graphics.RenderEffect, clipBounds: Boolean) {
        if (layer.renderEffect !== effect) {
            layer.renderEffect = effect
        }
        if (clipBounds && !layer.clip) {
            layer.clip = true
        }
    }

    private fun ContentDrawScope.recordBand(
        regularBand: GraphicsLayer,
        hazeBand: GraphicsLayer,
        topPx: Float,
        bottomPx: Float,
        hasHaze: Boolean,
        regWidth: Int,
        hazeWidth: Int,
        hazeStepScale: Float,
    ) {
        val bandHeight = (bottomPx - topPx).coerceAtLeast(1f)
        val regHeight = ceil(bandHeight * backdropBlur.regularScale).toInt().coerceAtLeast(1)
        ensureLayerEffect(regularBand, backdropBlur.regularEffect, clipBounds = true)
        regularBand.record(size = IntSize(regWidth, regHeight)) {
            scale(backdropBlur.regularScale, backdropBlur.regularScale, pivot = Offset.Zero) {
                translate(0f, -topPx) {
                    drawLayer(scene.layer)
                }
            }
        }
        if (hasHaze) {
            val hazeHeight = ceil(bandHeight * backdropBlur.hazeScale).toInt().coerceAtLeast(1)
            ensureLayerEffect(hazeBand, backdropBlur.hazeEffect, clipBounds = true)
            hazeBand.record(size = IntSize(hazeWidth, hazeHeight)) {
                scale(hazeStepScale, hazeStepScale, pivot = Offset.Zero) {
                    drawLayer(regularBand)
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        ensureGradients(size.width, size.height)
        val liveMenuActive = menuActive || menuHost.entries.isNotEmpty()
        val needHaze = scene.hazeConsumers > 0 || liveMenuActive
        val needRegular = needHaze || scene.regularConsumers > 0
        if (needRegular) {
            scene.layer.record {
                drawRect(background)
                this@draw.drawContent()
            }
            drawLayer(scene.layer)
            val regWidth = ceil(size.width * backdropBlur.regularScale).toInt().coerceAtLeast(1)
            val hazeWidth = ceil(size.width * backdropBlur.hazeScale).toInt().coerceAtLeast(1)
            val hazeStepScale = backdropBlur.hazeScale / backdropBlur.regularScale
            val planChanged = scene.planBands(
                viewportWidth = size.width,
                viewportHeight = size.height,
                backdropBlur = backdropBlur,
                menuActive = liveMenuActive,
                density = density,
                nowNs = System.nanoTime(),
            )
            if (planChanged) {
                scene.invalidateAllConsumers()
            }
            val band0Reg = scene.band0RegularLayer
            val band0Haze = scene.band0HazeLayer
            val band1Reg = scene.band1RegularLayer
            val band1Haze = scene.band1HazeLayer
            if (scene.bandMode && band0Reg != null && band0Haze != null && band1Reg != null && band1Haze != null) {
                recordBand(
                    regularBand = band0Reg,
                    hazeBand = band0Haze,
                    topPx = scene.band0TopPx,
                    bottomPx = scene.band0BottomPx,
                    hasHaze = scene.band0HasHaze,
                    regWidth = regWidth,
                    hazeWidth = hazeWidth,
                    hazeStepScale = hazeStepScale,
                )
                if (scene.bandCount >= 2) {
                    recordBand(
                        regularBand = band1Reg,
                        hazeBand = band1Haze,
                        topPx = scene.band1TopPx,
                        bottomPx = scene.band1BottomPx,
                        hasHaze = scene.band1HasHaze,
                        regWidth = regWidth,
                        hazeWidth = hazeWidth,
                        hazeStepScale = hazeStepScale,
                    )
                }
            } else {
                val regularSize = IntSize(
                    regWidth,
                    ceil(size.height * backdropBlur.regularScale).toInt().coerceAtLeast(1),
                )
                ensureLayerEffect(scene.regularLayer, backdropBlur.regularEffect, clipBounds = false)
                scene.regularLayer.record(size = regularSize) {
                    scale(backdropBlur.regularScale, backdropBlur.regularScale, pivot = Offset.Zero) {
                        drawLayer(scene.layer)
                    }
                }
                if (needHaze) {
                    val hazeSize = IntSize(
                        hazeWidth,
                        ceil(size.height * backdropBlur.hazeScale).toInt().coerceAtLeast(1),
                    )
                    ensureLayerEffect(scene.hazeLayer, backdropBlur.hazeEffect, clipBounds = false)
                    scene.hazeLayer.record(size = hazeSize) {
                        scale(hazeStepScale, hazeStepScale, pivot = Offset.Zero) {
                            drawLayer(scene.regularLayer)
                        }
                    }
                }
            }
        } else {
            scene.bandMode = false
            scene.bandCount = 0
            this@draw.drawContent()
        }
        cachedUpperBrush?.let { upperBrush ->
            drawRect(
                brush = upperBrush,
                topLeft = Offset.Zero,
                size = Size(size.width, cachedUpper),
            )
        }
        cachedLowerBrush?.let { lowerBrush ->
            drawRect(
                brush = lowerBrush,
                topLeft = Offset(0f, cachedLowerStart),
                size = Size(size.width, (size.height - cachedLowerStart).coerceAtLeast(0f)),
            )
        }
    }
}

private data class GlassPanelInvalidatorElement(
    val slot: GlassConsumerSlot,
) : ModifierNodeElement<GlassPanelInvalidatorNode>() {
    override fun create(): GlassPanelInvalidatorNode = GlassPanelInvalidatorNode(slot)

    override fun update(node: GlassPanelInvalidatorNode) {
        node.updateSlot(slot)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "glassPanelInvalidator"
    }
}

private class GlassPanelInvalidatorNode(
    var slot: GlassConsumerSlot,
) : Modifier.Node(), DrawModifierNode {
    private val invalidator: () -> Unit = {
        if (isAttached) invalidateDraw()
    }

    override fun onAttach() {
        slot.invalidateDraw = invalidator
    }

    override fun onDetach() {
        if (slot.invalidateDraw === invalidator) {
            slot.invalidateDraw = null
        }
    }

    fun updateSlot(next: GlassConsumerSlot) {
        if (slot !== next) {
            if (slot.invalidateDraw === invalidator) {
                slot.invalidateDraw = null
            }
            slot = next
            if (isAttached) {
                slot.invalidateDraw = invalidator
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
    }
}

@Composable
internal fun LiquidScaffold(
    topBar: @Composable () -> Unit,
    bottomBar: @Composable () -> Unit,
    wrapTop: Boolean = true,
    wrapBottom: Boolean = true,
    floatingBottomClearance: Dp = 0.dp,
    edgeToEdgeContent: Boolean = true,
    overlay: @Composable BoxScope.(PaddingValues) -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val density = LocalDensity.current
    val backdropBlur = rememberPrismBackdropBlur(density.density)
    val backdrop = rememberGraphicsLayer()
    val regularBackdrop = rememberGraphicsLayer()
    val hazeBackdrop = rememberGraphicsLayer()
    val band0Regular = rememberGraphicsLayer()
    val band0Haze = rememberGraphicsLayer()
    val band1Regular = rememberGraphicsLayer()
    val band1Haze = rememberGraphicsLayer()
    val rootCoordsHolder = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    val glassScene = remember(
        backdrop,
        regularBackdrop,
        hazeBackdrop,
        band0Regular,
        band0Haze,
        band1Regular,
        band1Haze,
        backdropBlur,
    ) {
        GlassScene(
            layer = backdrop,
            regularLayer = regularBackdrop,
            hazeLayer = hazeBackdrop,
            regularScale = backdropBlur.regularScale,
            hazeScale = backdropBlur.hazeScale,
            band0RegularLayer = band0Regular,
            band0HazeLayer = band0Haze,
            band1RegularLayer = band1Regular,
            band1HazeLayer = band1Haze,
        ).also {
            it.rootCoordinates = rootCoordsHolder[0]
        }
    }
    val menuHost = remember { MorphMenuHost() }
    val menuActive by remember(menuHost) { derivedStateOf { menuHost.entries.isNotEmpty() } }
    var topInnerHeight by remember { mutableIntStateOf(0) }
    var bottomInnerHeight by remember { mutableIntStateOf(0) }
    val scheme = MaterialTheme.colorScheme
    val background = scheme.background
    val dockStyle = remember(scheme) { PrismGlassStyle.dock(scheme) }
    val fullInsets = WindowInsets.safeDrawing.asPaddingValues()
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val contentTopInset = if (edgeToEdgeContent) fullInsets.calculateTopPadding() else 0.dp
    val contentBottomInset = if (edgeToEdgeContent) maxOf(fullInsets.calculateBottomPadding(), with(density) { imeBottomPx.toDp() }) else 0.dp
    val contentLeftInset = if (edgeToEdgeContent) fullInsets.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) else 0.dp
    val contentRightInset = if (edgeToEdgeContent) fullInsets.calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) else 0.dp
    val imeVisible = imeBottomPx > 0
    val lineHeight = bodyLineHeight()
    val targetGap = conversationReadingGap(imeVisible, lineHeight)
    val readingGap by animateDpAsState(targetGap, spatialDpSpring(), label = "scaffold-reading-gap")
    val vPadPx = with(density) { FloatingChromeVerticalPadding.roundToPx() }
    val topHeight = if (topInnerHeight > 0) topInnerHeight + vPadPx * 2 else 0
    val bottomHeight = if (bottomInnerHeight > 0) bottomInnerHeight + vPadPx * 2 else 0
    val topDp = with(density) { topHeight.toDp() }
    val bottomDp = with(density) { bottomHeight.toDp() }
    val bottomChromeDp = if (bottomInnerHeight > 0) {
        with(density) { bottomInnerHeight.toDp() } + FloatingChromeVerticalPadding
    } else {
        FloatingChromeVerticalPadding
    }
    val contentTopInsetPx = with(density) { contentTopInset.toPx() }
    val contentBottomInsetPx = with(density) { contentBottomInset.toPx() }
    CompositionLocalProvider(
        LocalContentColor provides scheme.onSurface,
        LocalGlassScene provides glassScene,
        LocalMorphMenuHost provides menuHost,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .then(if (edgeToEdgeContent) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding())
                .onPlaced {
                    rootCoordsHolder[0] = it
                    glassScene.rootCoordinates = it
                    menuHost.root = it
                }
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .then(
                        GlassBackdropElement(
                            scene = glassScene,
                            menuHost = menuHost,
                            backdropBlur = backdropBlur,
                            background = background,
                            topHeight = topHeight,
                            bottomHeight = bottomHeight,
                            contentTopInsetPx = contentTopInsetPx,
                            contentBottomInsetPx = contentBottomInsetPx,
                            imeBottomPx = imeBottomPx,
                            menuActive = menuActive,
                        ),
                    )
                    .background(background),
            ) {
                CompositionLocalProvider(LocalGlassScene provides null) {
                    content(
                        PaddingValues(
                            top = topDp + FloatingChromeTopReadingInset + contentTopInset,
                            bottom = maxOf(bottomDp + readingGap, bottomChromeDp + floatingBottomClearance) + contentBottomInset,
                            start = contentLeftInset, end = contentRightInset,
                        ),
                    )
                }
            }
            Box(Modifier.fillMaxSize()) {
                overlay(PaddingValues(top = topDp + FloatingChromeTopReadingInset + contentTopInset, bottom = bottomChromeDp + contentBottomInset))
            }
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .then(if (edgeToEdgeContent) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) else Modifier)
                    .padding(horizontal = FloatingChromeHorizontalPadding, vertical = FloatingChromeVerticalPadding)
                    .onSizeChanged { topInnerHeight = it.height },
            ) {
                if (wrapTop) LiquidGlass(Modifier.fillMaxWidth(), content = topBar) else topBar()
            }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .then(if (edgeToEdgeContent) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).imePadding() else Modifier)
                    .padding(horizontal = FloatingChromeHorizontalPadding, vertical = FloatingChromeVerticalPadding)
                    .onSizeChanged { bottomInnerHeight = it.height },
            ) {
                if (wrapBottom) LiquidGlass(Modifier.fillMaxWidth(), style = dockStyle, shadow = GlassShadow.Dock, content = bottomBar) else bottomBar()
            }
            MorphMenuLayer(
                menuHost,
                glassScene,
                if (edgeToEdgeContent) WindowInsets.safeDrawing.union(WindowInsets.ime) else WindowInsets(0, 0, 0, 0),
            )
        }
    }
}

internal enum class GlassShadow { None, Dock }

@Composable
internal fun LiquidGlass(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    tonalTint: Color? = null,
    @Suppress("UNUSED_PARAMETER") elevated: Boolean = false,
    style: PrismGlassStyle? = null,
    alphaProvider: (() -> Float)? = null,
    shadow: GlassShadow = GlassShadow.None,
    press: ElasticPressState? = null,
    content: @Composable () -> Unit,
) {
    val scene = LocalGlassScene.current
    if (scene != null) {
        val scheme = MaterialTheme.colorScheme
        val resolvedStyle = style ?: remember(scheme, tonalTint) { PrismGlassStyle.regular(scheme, tonalTint) }
        LiquidPanel(scene, modifier, cornerRadius, resolvedStyle, alphaProvider, shadow, press, content)
    } else {
        LiquidSurface(
            modifier = if (alphaProvider != null) modifier.graphicsLayer { alpha = alphaProvider().coerceIn(0f, 1f) } else modifier,
            cornerRadius = cornerRadius,
            tonalTint = tonalTint,
            shape = RoundedCornerShape(cornerRadius),
            content = content,
        )
    }
}

internal object ComposerGlassDefaults {
    const val blurRadiusDp = PrismGlassDefaults.hazeBlurDp
    const val containerAlpha = PrismGlassDefaults.dockLightAlpha
}

@Composable
internal fun ComposerGlass(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val dockStyle = remember(scheme) { PrismGlassStyle.dock(scheme) }
    LiquidGlass(
        modifier = modifier.blockHorizontalPageSwipe(allowVerticalScroll = true, allowChildScroll = true),
        cornerRadius = 24.dp,
        style = dockStyle,
        shadow = GlassShadow.Dock,
        content = content,
    )
}

@Composable
internal fun LiquidSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    tonalTint: Color? = null,
    shape: androidx.compose.ui.graphics.Shape = LumaCardShape(cornerRadius),
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .clip(shape)
            .background(tonalTint ?: MaterialTheme.colorScheme.surfaceContainerHigh),
    ) { content() }
}

@Composable
private fun LiquidPanel(
    scene: GlassScene,
    modifier: Modifier,
    cornerRadius: Dp,
    style: PrismGlassStyle,
    alphaProvider: (() -> Float)? = null,
    shadow: GlassShadow = GlassShadow.None,
    press: ElasticPressState? = null,
    content: @Composable () -> Unit,
) {
    val slot = remember { GlassConsumerSlot(style.useHaze) }
    SideEffect {
        if (slot.useHaze != style.useHaze) {
            slot.useHaze = style.useHaze
            scene.invalidateBackdropAndConsumers()
        }
    }
    DisposableEffect(scene, slot) {
        slot.hasBounds = false
        scene.registerConsumer(slot)
        onDispose {
            scene.unregisterConsumer(slot)
        }
    }
    DisposableEffect(scene, style.useHaze) {
        if (style.useHaze) scene.hazeConsumers++ else scene.regularConsumers++
        onDispose {
            if (style.useHaze) {
                scene.hazeConsumers = (scene.hazeConsumers - 1).coerceAtLeast(0)
            } else {
                scene.regularConsumers = (scene.regularConsumers - 1).coerceAtLeast(0)
            }
        }
    }
    val layer = rememberGraphicsLayer()
    val hasDockShadow = shadow == GlassShadow.Dock
    val dropShadowLayer = if (hasDockShadow) rememberGraphicsLayer() else null
    val contactShadowLayer = if (hasDockShadow) rememberGraphicsLayer() else null
    val latestAlphaProvider = rememberUpdatedState(alphaProvider)
    val density = LocalDensity.current
    val radius = with(density) { cornerRadius.toPx() }
    val scheme = MaterialTheme.colorScheme
    val darkSurface = remember(scheme) { scheme.surface.luminance() <= 0.5f }
    val shadowStrength = if (darkSurface) 3f else 1f
    val dropBlurPx = if (hasDockShadow) with(density) { 24.dp.toPx() } else 0f
    val dropOffsetY = if (hasDockShadow) with(density) { 8.dp.toPx() } else 0f
    val contactBlurPx = if (hasDockShadow) with(density) { 3.dp.toPx() } else 0f
    val contactOffsetY = if (hasDockShadow) with(density) { 1.dp.toPx() } else 0f
    val dropShadowScale = 0.25f
    val dropBlur = remember(hasDockShadow, dropBlurPx) {
        if (hasDockShadow) {
            val scaled = dropBlurPx * dropShadowScale
            RenderEffect.createBlurEffect(scaled, scaled, Shader.TileMode.DECAL).asComposeRenderEffect()
        } else null
    }
    val contactBlur = remember(hasDockShadow, contactBlurPx) {
        if (hasDockShadow) RenderEffect.createBlurEffect(contactBlurPx, contactBlurPx, Shader.TileMode.DECAL).asComposeRenderEffect() else null
    }
    val shader = remember { if (Build.VERSION.SDK_INT >= 33) PrismGlassShader.createOrNull() else null }
    val fallbackFilter = remember(shader, style.saturation, style.brightness) {
        if (shader == null) prismOpticsColorFilter(style.saturation, style.brightness).asComposeRenderEffect() else null
    }
    val sourceLayer = if (style.useHaze) scene.hazeLayer else scene.regularLayer
    val sourceScale = if (style.useHaze) scene.hazeScale else scene.regularScale
    val invScale = 1f / sourceScale
    Box(
        Modifier
            .then(modifier)
            .then(GlassPanelInvalidatorElement(slot))
            .onGloballyPositioned {
                val next = scene.localOffsetOf(it)
                val nextW = it.size.width.toFloat()
                val nextH = it.size.height.toFloat()
                if (scene.updateConsumerBounds(slot, next.x, next.y, nextW, nextH)) {
                    slot.invalidateDraw?.invoke()
                }
            }
            .drawWithCache {
                val hasArea = size.width > 0f && size.height > 0f
                val r = if (hasArea) radius.coerceAtMost(size.minDimension / 2f).coerceAtLeast(0f) else 0f
                val panelSize = size
                val platterRect = Rect(0f, 0f, size.width, size.height)
                val silhouette = if (hasArea) {
                    Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r))) }
                } else null
                val dropApron = dropBlurPx * 2f + 2f
                val contactApron = contactBlurPx * 2f + 2f
                if (hasArea && hasDockShadow && dropShadowLayer != null && contactShadowLayer != null) {
                    val dropSize = IntSize(
                        ceil((size.width + dropApron * 2) * dropShadowScale).toInt().coerceAtLeast(1),
                        ceil((size.height + dropApron * 2) * dropShadowScale).toInt().coerceAtLeast(1),
                    )
                    dropShadowLayer.record(size = dropSize) {
                        scale(dropShadowScale, dropShadowScale, pivot = Offset.Zero) {
                            drawRoundRect(
                                Color.Black.copy(alpha = 0.08f * shadowStrength),
                                topLeft = Offset(dropApron, dropApron),
                                size = panelSize,
                                cornerRadius = CornerRadius(r),
                            )
                        }
                    }
                    dropShadowLayer.renderEffect = dropBlur
                    val contactSize = IntSize(
                        ceil(size.width + contactApron * 2).toInt().coerceAtLeast(1),
                        ceil(size.height + contactApron * 2).toInt().coerceAtLeast(1),
                    )
                    contactShadowLayer.record(size = contactSize) {
                        drawRoundRect(
                            Color.Black.copy(alpha = 0.04f * shadowStrength),
                            topLeft = Offset(contactApron, contactApron),
                            size = panelSize,
                            cornerRadius = CornerRadius(r),
                        )
                    }
                    contactShadowLayer.renderEffect = contactBlur
                }
                val captureSize = IntSize(ceil(size.width).toInt().coerceAtLeast(1), ceil(size.height).toInt().coerceAtLeast(1))
                onDrawWithContent {
                    if (size.width <= 0f || size.height <= 0f) return@onDrawWithContent
                    val provider = latestAlphaProvider.value
                    val a = (provider?.invoke() ?: 1f).coerceIn(0f, 1f)
                    val transitioning = provider != null && a > 0.001f && a < 0.999f
                    if (slot.transitioning != transitioning) {
                        slot.transitioning = transitioning
                        if (transitioning) {
                            scene.triggerTransitionFallback()
                            scene.invalidateBackdropAndConsumers()
                        }
                    }
                    if (a > 0f) {
                        if (hasDockShadow && dropShadowLayer != null && contactShadowLayer != null && silhouette != null) {
                            clipPath(silhouette, clipOp = ClipOp.Difference) {
                                if (dropShadowLayer.alpha != a) dropShadowLayer.alpha = a
                                translate(-dropApron, -dropApron + dropOffsetY) {
                                    scale(1f / dropShadowScale, 1f / dropShadowScale, pivot = Offset.Zero) {
                                        drawLayer(dropShadowLayer)
                                    }
                                }
                                if (contactShadowLayer.alpha != a) contactShadowLayer.alpha = a
                                translate(-contactApron, -contactApron + contactOffsetY) { drawLayer(contactShadowLayer) }
                            }
                        }
                        val ox = slot.offsetX
                        val oy = slot.offsetY
                        val bandIdx = scene.resolveBandIndex(style.useHaze, oy, oy + size.height)
                        if (scene.bandMode && bandIdx < 0) {
                            scene.triggerTransitionFallback()
                            scene.invalidateBackdropAndConsumers()
                        }
                        val activeSourceLayer = when (bandIdx) {
                            0 -> (if (style.useHaze) scene.band0HazeLayer else scene.band0RegularLayer) ?: sourceLayer
                            1 -> (if (style.useHaze) scene.band1HazeLayer else scene.band1RegularLayer) ?: sourceLayer
                            else -> sourceLayer
                        }
                        val originY = when (bandIdx) {
                            0 -> scene.band0TopPx
                            1 -> scene.band1TopPx
                            else -> 0f
                        }
                        layer.record(size = captureSize) {
                            scale(invScale, invScale, pivot = Offset.Zero) {
                                translate(-ox * sourceScale, -(oy - originY) * sourceScale) {
                                    drawLayer(activeSourceLayer)
                                }
                            }
                        }
                        val hwAccelerated = drawContext.canvas.nativeCanvas.isHardwareAccelerated
                        if (Build.VERSION.SDK_INT >= 33 && shader != null && hwAccelerated) {
                            val glowStrength = press?.glowStrength ?: 0f
                            val glowCenter = if (glowStrength > 0.0005f && press != null) press.glowCenter(size) else Offset.Zero
                            val glowReach = if (glowStrength > 0.0005f && press != null) press.glowReach(size) else 1f
                            val nextEffect = shader.effect(
                                boundsPx = size,
                                density = density.density,
                                platterPx = platterRect,
                                radiusPx = r,
                                style = style,
                                alpha = a,
                                glowCenterPx = glowCenter,
                                glowStrength = glowStrength,
                                glowReachPx = glowReach,
                            )
                            if (layer.renderEffect !== nextEffect) {
                                layer.renderEffect = nextEffect
                            }
                            if (layer.alpha != 1f) {
                                layer.alpha = 1f
                            }
                            drawLayer(layer)
                        } else if (silhouette != null) {
                            val targetEffect = if (hwAccelerated) fallbackFilter else null
                            if (layer.renderEffect !== targetEffect) {
                                layer.renderEffect = targetEffect
                            }
                            if (layer.alpha != a) {
                                layer.alpha = a
                            }
                            clipPath(silhouette) {
                                drawLayer(layer)
                                drawPrismFallbackOverlay(silhouette, platterRect, style, a)
                            }
                        }
                        this@onDrawWithContent.drawContent()
                    }
                }
            },
    ) {
        val contentLayerModifier = if (alphaProvider != null) {
            Modifier.graphicsLayer { alpha = (latestAlphaProvider.value?.invoke() ?: 1f).coerceIn(0f, 1f) }
        } else {
            StaticLayerModifier
        }
        Box(contentLayerModifier, propagateMinConstraints = true) {
            content()
        }
    }
}

internal fun conversationReadingGap(imeVisible: Boolean, lineHeight: Dp): Dp =
    if (imeVisible) lineHeight * 3 else 12.dp

internal fun floatingConversationClearance(visible: Boolean): Dp =
    if (visible) FloatingChromeSize + FloatingOverlayBottomGap * 2 else 0.dp

internal fun steadyConversationBottomPaddingDp(
    floatingClearance: Dp,
    safeBottomInset: Dp,
): Dp {
    val steadyBottomDp = 48.dp + FloatingChromeVerticalPadding * 2
    val steadyChromeDp = 48.dp + FloatingChromeVerticalPadding
    val steadyGapDp = conversationReadingGap(false, 0.dp)
    return maxOf(steadyBottomDp + steadyGapDp, steadyChromeDp + floatingClearance) + safeBottomInset
}
