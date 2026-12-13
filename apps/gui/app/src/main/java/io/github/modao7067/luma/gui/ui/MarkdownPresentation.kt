package io.github.modao7067.luma.gui.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalInspectionMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

@Stable
internal class MarkdownPresentation(
    val document: MarkdownDocument,
    private val fixedVisibleUnits: Int = Int.MAX_VALUE,
    private val visibleUnitsState: IntState? = null,
) {
    val visibleUnits: Int
        get() = visibleUnitsState?.intValue?.coerceAtMost(document.revealUnits) ?: fixedVisibleUnits

    internal val isAnimated: Boolean
        get() = visibleUnitsState != null

    internal fun readVisibleUnits(): Int = visibleUnits

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MarkdownPresentation) return false
        return document == other.document &&
            fixedVisibleUnits == other.fixedVisibleUnits &&
            visibleUnitsState === other.visibleUnitsState
    }

    override fun hashCode(): Int {
        var result = document.hashCode()
        result = 31 * result + fixedVisibleUnits
        result = 31 * result + System.identityHashCode(visibleUnitsState)
        return result
    }
}

private const val REVEAL_IDLE_RESET_NANOS = 100_000_000L

@Composable
internal fun rememberMarkdownPresentation(
    identity: Any,
    source: String,
    complete: Boolean = true,
    animate: Boolean = false,
    animateArrival: Boolean = false,
): MarkdownPresentation {
    val inspection = LocalInspectionMode.current
    if (inspection) {
        return MarkdownPresentation(remember(source) { MarkdownDocumentParser().parse(source, complete) }, Int.MAX_VALUE)
    }
    val session = remember(identity) { markdownParseCoordinator.session(identity, source) }
    DisposableEffect(session) { onDispose { session.close() } }
    val snapshot by session.snapshot.collectAsState()
    val failure by session.failure.collectAsState()
    val target = remember(source, complete) { MarkdownParseTarget(source, complete) }
    val submittedRef = remember(session) { arrayOfNulls<MarkdownParseTarget>(1) }
    var retryTarget by remember(session) { mutableStateOf<MarkdownParseTarget?>(null) }
    SideEffect {
        if (submittedRef[0] !== target) {
            submittedRef[0] = target
            retryTarget = if (markdownParseCoordinator.offer(session, target)) null else target
        }
    }
    if (retryTarget != null) {
        LaunchedEffect(session, retryTarget) {
            val pending = retryTarget ?: return@LaunchedEffect
            session.submit(pending)
            if (retryTarget === pending) retryTarget = null
        }
    }
    val document = snapshot?.takeIf { failure == null && source.startsWith(it.source) }
        ?: remember(source) {
            val text = MarkdownAst(MarkdownKind.TEXT, literal = source, inlineUnits = source.length, revealUnits = source.length)
            val paragraph = MarkdownAst(MarkdownKind.PARAGRAPH, children = listOf(text), inlineUnits = source.length, revealUnits = source.length, nodeCount = 2)
            MarkdownDocument(source, listOf(MarkdownDocumentBlock(0, paragraph)), complete = false)
        }
    val targetUnits = document.revealUnits
    val initiallyComplete = remember(identity) { complete && !animateArrival }
    val cursorState = remember(identity) { mutableIntStateOf(if (animate && animateArrival && source.length <= 240) 0 else targetUnits) }
    val shouldAnimate = animate && !initiallyComplete
    val revealTarget = remember(session) { mutableIntStateOf(targetUnits) }
    SideEffect {
        if (revealTarget.intValue != targetUnits) {
            revealTarget.intValue = targetUnits
        }
    }
    if (shouldAnimate) {
        LaunchedEffect(session) {
            var lastFrameNanos = 0L
            var carry = 0f
            snapshotFlow { revealTarget.intValue }.collect { goal ->
                if (cursorState.intValue > goal) {
                    cursorState.intValue = goal
                    carry = 0f
                }
                if (cursorState.intValue >= goal) {
                    carry = 0f
                    return@collect
                }
                while (cursorState.intValue < revealTarget.intValue) {
                    val dtSeconds = withFrameNanos { frameNanos ->
                        val rawDt = if (lastFrameNanos == 0L) Long.MAX_VALUE else frameNanos - lastFrameNanos
                        val dt = if (rawDt > REVEAL_IDLE_RESET_NANOS || rawDt <= 0L) {
                            12_000_000L
                        } else {
                            rawDt.coerceIn(1_000_000L, 50_000_000L)
                        }
                        lastFrameNanos = frameNanos
                        dt / 1_000_000_000f
                    }
                    val currentGoal = revealTarget.intValue
                    if (cursorState.intValue > currentGoal) {
                        cursorState.intValue = currentGoal
                        carry = 0f
                        break
                    }
                    val remaining = currentGoal - cursorState.intValue
                    if (remaining <= 0) break
                    carry += (45f + remaining / 0.28f) * dtSeconds
                    val step = carry.toInt()
                    if (step > 0) {
                        carry -= step
                        cursorState.intValue = (cursorState.intValue + step).coerceAtMost(currentGoal)
                    }
                }
                carry = 0f
            }
        }
    }
    return remember(document, shouldAnimate, cursorState) {
        if (!shouldAnimate) {
            MarkdownPresentation(document, Int.MAX_VALUE)
        } else {
            MarkdownPresentation(document, Int.MAX_VALUE, cursorState)
        }
    }
}
