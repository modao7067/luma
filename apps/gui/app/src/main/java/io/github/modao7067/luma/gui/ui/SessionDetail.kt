package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.platform.LocalHapticFeedback

import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.i18n.tr

import androidx.activity.compose.PredictiveBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import io.github.modao7067.luma.gui.session.*
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.LocalOverScrollState
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.overScrollVertical

@Composable
internal fun rememberProcessViewerActions(actions: CockpitActions): ProcessViewerActions = remember(actions) {
    object : ProcessViewerActions {
        override fun previewFile(path: String, focusLine: Int?, focusEndLine: Int?, diffOverlay: String?) =
            actions.previewFile(path, focusLine, focusEndLine, diffOverlay)

        override fun previewDiffContent(title: String, displayPath: String, rawDiff: String, sourceResource: MediaResource?) =
            actions.previewDiffContent(title, displayPath, rawDiff, sourceResource)

        override fun previewTextContent(title: String, subtitle: String, text: String, languageHint: String) =
            actions.previewTextContent(title, subtitle, text, languageHint)
    }
}

private class TailSpaceInvalidator {
    var invalidate: (() -> Unit)? = null

    fun trigger() {
        invalidate?.invoke()
    }
}

private data class TailSpaceInvalidatorElement(
    val holder: TailSpaceInvalidator,
) : ModifierNodeElement<TailSpaceInvalidatorNode>() {
    override fun create(): TailSpaceInvalidatorNode = TailSpaceInvalidatorNode(holder)

    override fun update(node: TailSpaceInvalidatorNode) {
        node.updateHolder(holder)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tailSpaceInvalidator"
    }
}

private class TailSpaceInvalidatorNode(
    var holder: TailSpaceInvalidator,
) : Modifier.Node(), LayoutModifierNode {
    private val invalidator: () -> Unit = {
        if (isAttached) invalidateMeasurement()
    }

    override fun onAttach() {
        holder.invalidate = invalidator
    }

    override fun onDetach() {
        if (holder.invalidate === invalidator) {
            holder.invalidate = null
        }
    }

    fun updateHolder(next: TailSpaceInvalidator) {
        if (holder !== next) {
            if (holder.invalidate === invalidator) {
                holder.invalidate = null
            }
            holder = next
            if (isAttached) {
                holder.invalidate = invalidator
            }
        }
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeRelative(0, 0)
        }
    }
}

private class MeasuredHeightTracker(
    private val map: HashMap<String, Int>,
) {
    var totalPx: Int = 0
        private set
    var activeTurnPx: Int = 0
        private set
    var measuredActiveTurnCount: Int = 0
        private set

    private var activeTurnKeys: Set<String> = emptySet()

    fun sync(currentRowKeys: Set<String>, nextActiveTurnKeys: Set<String>): Boolean {
        var changed = false
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in currentRowKeys) {
                iter.remove()
                changed = true
            }
        }
        if (activeTurnKeys != nextActiveTurnKeys) {
            activeTurnKeys = nextActiveTurnKeys
            changed = true
        }
        var sum = 0
        var activeSum = 0
        var activeCount = 0
        for ((k, h) in map) {
            sum += h
            if (k in activeTurnKeys) {
                activeSum += h
                activeCount++
            }
        }
        if (sum != totalPx || activeSum != activeTurnPx || activeCount != measuredActiveTurnCount) {
            totalPx = sum
            activeTurnPx = activeSum
            measuredActiveTurnCount = activeCount
            changed = true
        }
        return changed
    }

    fun record(rowKey: String, heightPx: Int): Int? {
        val prev = map.put(rowKey, heightPx)
        val delta = heightPx - (prev ?: 0)
        if (prev == null || delta != 0) {
            totalPx += delta
            if (rowKey in activeTurnKeys) {
                activeTurnPx += delta
                if (prev == null) {
                    measuredActiveTurnCount++
                }
            }
        }
        return prev
    }
}

private class OverlayCoordsHolder {
    var root: LayoutCoordinates? = null
    var lastOrigin: TransformOrigin? = null
}

@Composable
internal fun SessionDetail(
    state: CockpitState,
    view: SessionView,
    actions: CockpitActions,
    onPickImages: () -> Unit,
    onDrawer: () -> Unit = actions::showSessions,
    onNew: () -> Unit = {},
    onSettings: () -> Unit = {},
    onUsage: () -> Unit = {},
    currentSessionId: (() -> String?)? = null,
    onTakePhoto: (() -> Unit)? = null, takePhotoEnabled: Boolean = true,
) {
    val selection = rememberUpdatedState(state.selected?.summary?.id)
    val selectionProvider = rememberUpdatedState(currentSessionId)
    val sessionId = view.summary.id
    val ownsSessionCheck: () -> Boolean = remember(sessionId, selection, selectionProvider) {
        {
            val live = selectionProvider.value
            (if (live != null) live() else selection.value) == sessionId
        }
    }
    val ownsCurrentSession = ownsSessionCheck()
    val interactive = LocalSessionInteractive.current && ownsCurrentSession
    val guardedActions = remember(sessionId, actions, ownsSessionCheck) {
        CurrentSessionActions(actions, ownsSessionCheck)
    }
    val processViewerActions = rememberProcessViewerActions(guardedActions)
    val latestPickImages by rememberUpdatedState(onPickImages)
    val latestDrawer by rememberUpdatedState(onDrawer)
    val latestNew by rememberUpdatedState(onNew)
    val latestSettings by rememberUpdatedState(onSettings)
    val latestUsage by rememberUpdatedState(onUsage)
    val latestTakePhoto by rememberUpdatedState(onTakePhoto)
    val stablePickImages = remember(sessionId, ownsSessionCheck) { { if (ownsSessionCheck()) latestPickImages() } }
    val stableDrawer = remember(sessionId, ownsSessionCheck) { { if (ownsSessionCheck()) latestDrawer() } }
    val stableNew = remember(sessionId, ownsSessionCheck) { { if (ownsSessionCheck()) latestNew() } }
    val stableSettings = remember(sessionId, ownsSessionCheck) { { if (ownsSessionCheck()) latestSettings() } }
    val stableUsage = remember(sessionId, ownsSessionCheck) { { if (ownsSessionCheck()) latestUsage() } }
    val hasTakePhoto = onTakePhoto != null
    val stableTakePhoto = remember(sessionId, ownsSessionCheck, hasTakePhoto) {
        if (hasTakePhoto) ({ if (ownsSessionCheck()) latestTakePhoto?.invoke() }) else null
    }
    val mediaContext = remember(view.summary.id, view.summary.cwd) { MediaContext(view.summary.id, view.summary.cwd) }
    val awaitingRestoreFrame = ownsCurrentSession && state.awaitingStartupRestoreSessionId == sessionId
    val restoreScope = rememberCoroutineScope()
    var restoreFramePosted by remember(sessionId, awaitingRestoreFrame) { mutableStateOf(false) }
    val inspectionTurnActive = view.activeTurnId != null
    val inspectionTurnHolder = rememberInspectionTurnActiveHolder(inspectionTurnActive)
    CompositionLocalProvider(
        LocalSessionInteractive provides interactive,
        LocalMediaContext provides mediaContext,
        LocalInspectionTurnActive provides inspectionTurnActive,
        LocalInspectionTurnActiveHolder provides inspectionTurnHolder,
        LocalProcessViewerActions provides processViewerActions,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (!awaitingRestoreFrame) Modifier else Modifier.onPlaced {
                        if (!restoreFramePosted) {
                            restoreFramePosted = true
                            restoreScope.launch {
                                withFrameNanos { }
                                if (ownsSessionCheck()) guardedActions.markSessionRestoreRendered(sessionId)
                            }
                        }
                    },
                )
                .then(if (ownsCurrentSession) Modifier else Modifier
            .clearAndSetSemantics {}
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            })) {
            SessionDetailContent(
                state = state,
                view = view,
                actions = guardedActions,
                ownsSession = ownsCurrentSession,
                onPickImages = stablePickImages,
                onDrawer = stableDrawer,
                onNew = stableNew,
                onSettings = stableSettings,
                onUsage = stableUsage,
                onTakePhoto = stableTakePhoto,
                takePhotoEnabled = takePhotoEnabled,
            )
        }
    }
}

@Composable
private fun SessionDetailContent(
    state: CockpitState, view: SessionView, actions: CockpitActions,
    ownsSession: Boolean,
    onPickImages: () -> Unit, onDrawer: () -> Unit, onNew: () -> Unit,
    onSettings: () -> Unit = {},
    onUsage: () -> Unit = {},
    onTakePhoto: (() -> Unit)? = null, takePhotoEnabled: Boolean = true,
) = ConversationTypography {
    var requestId by remember(view.summary.id) { mutableStateOf<String?>(null) }
    var openedAgentKey by rememberSaveable(view.summary.id) { mutableStateOf<String?>(null) }
    var lastSyncedBackendKey by remember(view.summary.id) { mutableStateOf<String?>(null) }
    var requestedAgentKey by remember(view.summary.id) { mutableStateOf<String?>(null) }
    val externalDetail = state.subAgentDetail?.takeIf { it.parentSessionId == view.summary.id }
    val externalKey = externalDetail?.let { subAgentIdentityKey(view.summary.id, it.agent.id) }
    if (externalKey != lastSyncedBackendKey) {
        lastSyncedBackendKey = externalKey
        openedAgentKey = externalKey
        if (externalKey != null) requestedAgentKey = externalKey
    }
    val isCurrentSession = LocalSessionInteractive.current
    SideEffect {
        if (!ownsSession) {
            requestId = null
            openedAgentKey = null
            requestedAgentKey = null
        }
    }
    val activeAgentId = openedAgentKey?.let { parseSubAgentIdentityKey(it, view.summary.id) }
    val currentSubAgentDetail = remember(view.summary.id, activeAgentId, view.subAgents, externalDetail) {
        if (activeAgentId == null) {
            null
        } else {
            val live = view.subAgents.find { it.id == activeAgentId }
            val matchedExternal = externalDetail?.takeIf { it.agent.id == activeAgentId }
            when {
                matchedExternal != null -> matchedExternal.copy(agent = live ?: matchedExternal.agent)
                live != null -> SubAgentDetailView(parentSessionId = view.summary.id, agent = live)
                else -> null
            }
        }
    }
    if (openedAgentKey != null && currentSubAgentDetail == null && !view.loading && view.connected) {
        SideEffect {
            openedAgentKey = null
            requestedAgentKey = null
        }
    }
    LaunchedEffect(ownsSession, view.summary.id, openedAgentKey, activeAgentId, externalKey, view.loading, view.connected) {
        val key = openedAgentKey
        if (ownsSession && key != null && activeAgentId != null && externalKey == null && !view.loading && view.connected && requestedAgentKey != key) {
            requestedAgentKey = key
            actions.openSubAgent(view.summary.id, activeAgentId)
        }
    }
    var retainedSubAgentDetail by remember(view.summary.id) { mutableStateOf(currentSubAgentDetail) }
    if (currentSubAgentDetail != null) retainedSubAgentDetail = currentSubAgentDetail
    var capsuleOrigin by remember(view.summary.id) { mutableStateOf(TransformOrigin(0.10f, 0.88f)) }
    var detailBackProgress by remember(view.summary.id) { mutableFloatStateOf(0f) }
    val detailOpen = currentSubAgentDetail != null
    val rawDetailFractionState = animateFloatAsState(
        targetValue = if (detailOpen) 1f else 0f,
        animationSpec = spatialSpring(),
        label = "subagent-detail-motion",
    )
    val detailVisible by remember(view.summary.id, detailOpen) {
        derivedStateOf { spatialContentVisible(detailOpen, rawDetailFractionState.value) }
    }
    fun openSubAgentDetail(agentId: String) {
        val key = subAgentIdentityKey(view.summary.id, agentId)
        openedAgentKey = key
        requestedAgentKey = key
        actions.openSubAgent(view.summary.id, agentId)
    }
    fun closeSubAgentDetail() {
        openedAgentKey = null
        requestedAgentKey = null
        actions.closeSubAgent()
    }
    PredictiveBackHandler(enabled = isCurrentSession && detailOpen) { progress ->
        try {
            progress.collect { event ->
                detailBackProgress = event.progress.coerceIn(0f, 1f)
            }
            detailBackProgress = 0f
            closeSubAgentDetail()
        } catch (cancelled: CancellationException) {
            detailBackProgress = 0f
            throw cancelled
        }
    }
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val rawImeBottomPx = WindowInsets.ime.getBottom(density)
    val imeBottomPx = if (requestId != null) 0 else rawImeBottomPx
    val imeVisible = imeBottomPx > 0
    val handledRequestIds = remember(view.summary.id) { view.requests.mapTo(HashSet()) { it.id } }
    val liveLeadRequestId = view.requests.firstOrNull()?.id
    LaunchedEffect(isCurrentSession, detailOpen, state.browserOpen, liveLeadRequestId, requestId) {
        if (isCurrentSession && !detailOpen && !state.browserOpen && requestId == null && liveLeadRequestId != null) {
            if (handledRequestIds.add(liveLeadRequestId) && rawImeBottomPx <= 0 && view.draft.isEmpty()) {
                focusManager.clearFocus()
                requestId = liveLeadRequestId
            }
        }
    }
    val initialExpanded = imeVisible || view.draft.isNotEmpty() || view.attachments.isNotEmpty() || view.skills.isNotEmpty()
    var composerSettled by remember(view.summary.id) { mutableStateOf(!initialExpanded) }
    var queueCollapsing by remember(view.summary.id) { mutableStateOf(false) }
    var sendCollapseArmed by remember(view.summary.id) { mutableStateOf(false) }
    var lockedBottomPadPx by remember(view.summary.id) { mutableIntStateOf(0) }
    var lastLiveBottomPadPx by remember(view.summary.id) { mutableIntStateOf(0) }
    val bottomChromeSettled = imeBottomPx <= 0 && composerSettled
    val releasedQueueIds = remember(view.summary.id) { HashSet<String>().apply { addAll(view.queue.map { it.id }) } }
    val currentQueueIds = remember(view.queue) { view.queue.mapTo(HashSet()) { it.id } }
    releasedQueueIds.retainAll(currentQueueIds)
    if (view.loading || bottomChromeSettled) {
        releasedQueueIds.addAll(currentQueueIds)
    }
    val gatedQueueView = remember(view, bottomChromeSettled, currentQueueIds) {
        if (view.loading || bottomChromeSettled) {
            view
        } else {
            val visibleQueue = view.queue.filter { it.id in releasedQueueIds }
            if (visibleQueue.size == view.queue.size) view else view.copy(queue = visibleQueue)
        }
    }
    val hasVisibleQueueItems = gatedQueueView.queue.isNotEmpty() || gatedQueueView.queueRecovery != null
    var hadVisibleQueueItems by remember(view.summary.id) { mutableStateOf(hasVisibleQueueItems) }
    SideEffect {
        hadVisibleQueueItems = hasVisibleQueueItems
    }
    val queueCollapseStarting = hadVisibleQueueItems && !hasVisibleQueueItems
    val effectiveQueueCollapsing = queueCollapsing || queueCollapseStarting
    val activeWide = imeVisible || view.draft.isNotEmpty() || view.attachments.isNotEmpty() || view.skills.isNotEmpty() || gatedQueueView.queue.isNotEmpty()
    val composerWidthState = animateFloatAsState(if (activeWide) 1f else 0.88f, spatialSpring(), label = "composer-width")
    val rowProjectionCache = remember(view.summary.id) { SessionRowsIncrementalCache() }
    val rowProjection = rowProjectionCache.update(
        messages = view.messages,
        agents = view.subAgents,
        loading = view.loading,
        activeTurnId = view.activeTurnId,
        taskPlan = view.taskPlan,
    )
    val allRows = rowProjection.rows
    val openProcessRowId = rowProjection.openProcessRowId
    val processSlotKeys = rowProjection.slotKeys
    val nativeProcessDurations = rowProjection.nativeProcessDurations
    val rowTopologyVersion = rowProjection.topologyVersion
    val activeAssistantId = remember(view.summary.id, view.activeTurnId, rowTopologyVersion) {
        if (view.activeTurnId == null) {
            null
        } else {
            allRows.lastOrNull { !it.process && it.entries.firstOrNull()?.role == "assistant" }?.entries?.firstOrNull()?.id
        }
    }
    val allUserRowIds = remember(view.summary.id, rowTopologyVersion) {
        allRows.filter { !it.process && it.entries.firstOrNull()?.role == "user" }.mapTo(HashSet()) { it.id }
    }
    val releasedUserRowIds = remember(view.summary.id) {
        HashSet<String>(allUserRowIds)
    }
    val allLastUserPendingDelivery = remember(view.summary.id, rowTopologyVersion) {
        allRows.lastOrNull { !it.process && it.entries.firstOrNull()?.role == "user" }
            ?.entries?.firstOrNull()?.delivery?.isNotEmpty() == true
    }
    val allHistoryLoading = view.loading && !allLastUserPendingDelivery
    val readyToRevealTurn = allHistoryLoading || (bottomChromeSettled && !effectiveQueueCollapsing)
    remember(view.summary.id, rowTopologyVersion, readyToRevealTurn) {
        releasedUserRowIds.retainAll(allUserRowIds)
        if (readyToRevealTurn) {
            releasedUserRowIds.addAll(allUserRowIds)
        }
        true
    }
    val gatedRowIndex = remember(view.summary.id, rowTopologyVersion, readyToRevealTurn) {
        if (readyToRevealTurn) -1 else allRows.indexOfFirst { row ->
            !row.process && row.entries.firstOrNull()?.role == "user" && row.id !in releasedUserRowIds
        }
    }
    val rows = if (gatedRowIndex >= 0) allRows.subList(0, gatedRowIndex) else allRows
    if (!allHistoryLoading && (gatedRowIndex >= 0 || gatedQueueView.queue.size < view.queue.size) && !sendCollapseArmed) {
        sendCollapseArmed = true
        lockedBottomPadPx = maxOf(lockedBottomPadPx, lastLiveBottomPadPx)
    }
    val lastUserRowIndex = remember(view.summary.id, rowTopologyVersion, gatedRowIndex) {
        rows.indexOfLast { !it.process && it.entries.firstOrNull()?.role == "user" }
    }
    val lastUserRowPendingDelivery = lastUserRowIndex >= 0 &&
        rows[lastUserRowIndex].entries.firstOrNull()?.delivery?.isNotEmpty() == true
    val historyLoading = view.loading && !lastUserRowPendingDelivery
    val anchoring = rememberConversationRowAnchoring(view.summary.id, rows, historyLoading, openProcessRowId = openProcessRowId, cli = view.summary.cli)
    val list = anchoring.list
    val tailFollow = anchoring.tailFollow
    val arrivingRowIds = anchoring.arrivingRowIds
    val rowHeights = anchoring.rowHeights
    val measuredRowHeights = anchoring.measuredRowHeights
    val scope = rememberCoroutineScope()
    val rowTopSpacingPx = with(density) { 20.dp.roundToPx() }
    val lastUserRowKey = if (lastUserRowIndex >= 0) anchoring.key(rows[lastUserRowIndex].id) else null
    var savedAnchoredUserRowKey by rememberSaveable(view.summary.id) {
        mutableStateOf(if (rows.size == 1 && isLivePendingUserRow(rows.first())) null else lastUserRowKey)
    }
    var readingAnchorRowKey by rememberSaveable(view.summary.id) { mutableStateOf<String?>(null) }
    val anchoredUserRowKeys = remember(view.summary.id) {
        HashSet<String>().apply {
            savedAnchoredUserRowKey?.let(::add)
            rows.forEach { r ->
                if (!r.process && r.entries.firstOrNull()?.role == "user" && !(rows.size == 1 && isLivePendingUserRow(r))) {
                    add(anchoring.key(r.id))
                }
            }
        }
    }
    val currentUserKeys = remember(view.summary.id, rowTopologyVersion, anchoring) {
        allRows.filter { !it.process && it.entries.firstOrNull()?.role == "user" }.mapTo(HashSet()) { anchoring.key(it.id) }
    }
    remember(view.summary.id, currentUserKeys) {
        anchoredUserRowKeys.retainAll(currentUserKeys)
        true
    }
    if (historyLoading && lastUserRowKey != null) {
        anchoredUserRowKeys.add(lastUserRowKey)
        savedAnchoredUserRowKey = lastUserRowKey
    }
    val willAnchorNewUserRow = !historyLoading && lastUserRowKey != null && lastUserRowKey !in anchoredUserRowKeys
    if (willAnchorNewUserRow) {
        tailFollow.anchoringInProgress = true
    }
    if (sendCollapseArmed && readyToRevealTurn) {
        val residualDrop = (lockedBottomPadPx - lastLiveBottomPadPx).coerceAtLeast(0)
        sendCollapseArmed = false
        lockedBottomPadPx = 0
        if (!willAnchorNewUserRow && residualDrop > 0 && rows.isNotEmpty()) {
            tailFollow.collapseHoldPx = maxOf(tailFollow.collapseHoldPx, residualDrop)
        }
    }
    LaunchedEffect(lastUserRowKey) {
        if (!historyLoading && lastUserRowKey != null && lastUserRowKey !in anchoredUserRowKeys) {
            anchoredUserRowKeys.add(lastUserRowKey)
            savedAnchoredUserRowKey = lastUserRowKey
            readingAnchorRowKey = lastUserRowKey
            tailFollow.resetReadingSpace()
            val anchorOffsetPx = if (lastUserRowIndex > 0) rowTopSpacingPx else 0
            try {
                tailFollow.anchorRowToTop(lastUserRowIndex, anchorOffsetPx, list)
            } finally {
                anchoring.markRowComposed(lastUserRowKey)
            }
        }
    }
    var retainedSheetRequest by remember(view.summary.id) { mutableStateOf<UserRequest?>(null) }
    if (!ownsSession || detailOpen) {
        if (retainedSheetRequest != null) {
            SideEffect { retainedSheetRequest = null }
        }
    }
    val liveSheetRequest = if (ownsSession && !detailOpen) {
        requestId?.let { id -> view.requests.find { it.id == id } }
    } else {
        null
    }
    if (liveSheetRequest != null) {
        retainedSheetRequest = liveSheetRequest
    }
    val displaySheetRequest = if (ownsSession && !detailOpen) {
        requestId?.let { id -> liveSheetRequest ?: retainedSheetRequest?.takeIf { it.id == id } }
    } else {
        null
    }
    if (ownsSession && !detailOpen && requestId != null && displaySheetRequest == null) {
        LaunchedEffect(requestId) { requestId = null }
    }
    val hasSubAgentCapsule = view.subAgents.isNotEmpty()
    val sheetBlocking = displaySheetRequest != null && liveSheetRequest != null
    val parentInteractive = isCurrentSession && !detailOpen && !state.browserOpen && !sheetBlocking
    val headerError = view.error ?: state.error
    val hasStartedChat = !view.workspaceMutable && (
        view.messages.isNotEmpty() ||
            view.activeTurnId != null ||
            view.queue.isNotEmpty() ||
            view.subAgents.isNotEmpty() ||
            view.preparingFirstSend ||
            view.sending ||
            !view.summary.threadId.isNullOrBlank()
        )
    val headerState = remember(
        view.summary,
        view.connection,
        view.connected,
        view.activeTurnId,
        view.effort,
        view.error,
        view.canOpenTui,
        view.metrics,
        view.cliServiceUpdateRequired,
        view.cliServiceUpdateAvailable,
        view.cliServiceUpdateImpact,
        hasStartedChat,
        headerError,
    ) {
        conversationHeaderState(
            view = view,
            hasError = !headerError.isNullOrBlank(),
            errorText = headerError,
            hasDismissError = true,
        )
    }
    val hasTakePhoto = onTakePhoto != null
    val suppressComposerIme = requestId != null
    val hasQueueItems = view.queue.isNotEmpty()
    val composerState = remember(
        state.models,
        view.summary,
        view.connected,
        view.activeTurnId,
        view.stopping,
        hasQueueItems,
        view.draft,
        view.attachments,
        view.effort,
        view.sending,
        view.uncertainSubmission,
        view.permissions,
        view.permission,
        view.speed,
        view.presets,
        view.preset,
        view.presetChangeable,
        view.planModeSupported,
        view.planMode,
        view.skipPermissionsActive,
        view.configuring,
        view.skills,
        view.capabilityNotice,
        view.capabilities,
        view.preparingFirstSend,
        view.awaitingHandshake,
        hasTakePhoto,
        takePhotoEnabled,
        suppressComposerIme,
    ) {
        compactComposerState(
            state = state,
            view = view,
            hasTakePhoto = hasTakePhoto,
            takePhotoEnabled = takePhotoEnabled,
            suppressIme = suppressComposerIme,
        )
    }
    val queueView = remember(
        gatedQueueView.summary.id,
        gatedQueueView.queue,
        gatedQueueView.queueRecovery,
        gatedQueueView.queueBusy,
        gatedQueueView.connected,
        gatedQueueView.loading,
        gatedQueueView.activeTurnId,
    ) {
        gatedQueueView.copy(
            messages = emptyList(),
            subAgents = emptyList(),
            requests = emptyList(),
            metrics = emptyList(),
            processDurations = emptyMap(),
            taskPlan = null,
            error = null,
        )
    }
    val onTerminal = remember(actions, view.summary.cwd) { { actions.openShell(actions.environment, view.summary.cwd) } }
    val onDismissError = remember(actions) { actions::dismissError }
    val onOpenBrowser = remember(actions) { actions::openBrowser }
    val onQueueCollapsingChanged = remember(view.summary.id) { { collapsing: Boolean -> queueCollapsing = collapsing } }
    val onComposerSettledChanged = remember(view.summary.id) { { settled: Boolean -> composerSettled = settled } }
    val onComposerCollapseRequested = remember(view.summary.id) {
        {
            composerSettled = false
            sendCollapseArmed = true
            lockedBottomPadPx = maxOf(lockedBottomPadPx, lastLiveBottomPadPx)
        }
    }
    val onComposerModels = remember { {} }
    val onSelectSubAgent = remember(view.summary.id, actions) { { agent: SubAgentState -> openSubAgentDetail(agent.id) } }
    val onCapsuleOriginChanged = remember(view.summary.id) { { origin: TransformOrigin -> capsuleOrigin = origin } }
    val onJumpToTail = remember(scope, tailFollow, list) {
        {
            scope.launch { tailFollow.jumpToTail(list) }
            Unit
        }
    }
    val currentRequest = view.requests.firstOrNull()
    val requestCount = view.requests.size
    val tailAssistantSigState = rememberUpdatedState(
        view.messages.lastOrNull()
            ?.takeIf { it.role == "assistant" && it.text.isNotBlank() }
            ?.let { "${it.id}:${it.text.length}" },
    )
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSessionInteractive provides parentInteractive) {
            Box(
                Modifier
                    .fillMaxSize()
                    .then(
                        if (!detailOpen && !state.browserOpen && !sheetBlocking) Modifier
                        else Modifier
                            .clearAndSetSemantics {}
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                }
                            },
                    ),
            ) {
                LiquidScaffold(
                    floatingBottomClearance = floatingConversationClearance(hasSubAgentCapsule),
                    topBar = {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ConversationHeader(
                                header = headerState,
                                actions = actions,
                                onDrawer = onDrawer,
                                onNew = onNew,
                                onTerminal = onTerminal,
                                onSettings = onSettings,
                                onUsage = onUsage,
                                onDismissError = onDismissError,
                            )
                            var retainedRequest by remember(view.summary.id) { mutableStateOf(currentRequest) }
                            SideEffect { if (currentRequest != null) retainedRequest = currentRequest }
                            AnimatedVisibility(
                                visible = currentRequest != null,
                                enter = collapsibleEnter(),
                                exit = collapsibleExit(),
                            ) {
                                val request = currentRequest ?: retainedRequest
                                if (request != null) {
                                    val bannerPalette = rememberRequestSheetPalette()
                                    val langCode = LumaI18n.langCode()
                                    val bannerTitle = remember(request.title, request.body, request.questions, langCode) {
                                        requestBannerTitle(request)
                                    }
                                    Surface(
                                        shape = LumaCardShape(18.dp),
                                        color = bannerPalette.cardBg,
                                        contentColor = bannerPalette.textPrimary,
                                        border = BorderStroke(0.5.dp, bannerPalette.cardBorder),
                                        tonalElevation = 0.dp,
                                        shadowElevation = if (bannerPalette.dark) 6.dp else 3.dp,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 4.dp),
                                    ) {
                                        Row(
                                            Modifier.padding(start = 13.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Box(
                                                Modifier
                                                    .size(7.dp)
                                                    .clip(CircleShape)
                                                    .background(bannerPalette.primaryBg),
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    bannerTitle,
                                                    style = MaterialTheme.typography.titleSmall.copy(
                                                        fontSize = 13.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                    ),
                                                    color = bannerPalette.textPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (requestCount > 1) {
                                                    Text(
                                                        tr("$requestCount 项待处理", "$requestCount pending"),
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                                        color = bannerPalette.textMuted,
                                                    )
                                                }
                                            }
                                            val requestHaptic = LocalHapticFeedback.current
                                            Surface(
                                                onClick = {
                                                    requestHaptic.tick()
                                                    focusManager.clearFocus()
                                                    requestId = request.id
                                                },
                                                enabled = currentRequest != null,
                                                shape = CircleShape,
                                                color = bannerPalette.primaryBg,
                                                contentColor = bannerPalette.primaryText,
                                                modifier = Modifier
                                                    .height(31.dp)
                                                    .blockHorizontalPageSwipe(enabled = currentRequest != null),
                                            ) {
                                                Box(
                                                    Modifier.padding(horizontal = 13.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text(
                                                        if (request.answering) tr("提交中", "Sending") else tr("处理", "Review"),
                                                        style = MaterialTheme.typography.labelMedium.copy(
                                                            fontSize = 12.5.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                        ),
                                                        color = bannerPalette.primaryText,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    wrapTop = false,
                    wrapBottom = false,
                    overlay = { padding ->
                        AnimatedVisibility(
                            visible = view.workspaceMutable,
                            enter = fadeIn(MaterialStandardMotion.fastEffectsSpec()),
                            exit = fadeOut(MaterialStandardMotion.fastEffectsSpec()),
                        ) {
                            EmptySessionWorkspacePicker(
                                cwd = view.summary.cwd,
                                recentWorkspaces = state.recentWorkspaces,
                                overlayPadding = padding,
                                onSelectWorkspace = actions::selectWorkspace,
                                onPickMore = { actions.pickWorkspace(view.summary.cwd) },
                                composerHasContent = view.draft.isNotEmpty() || view.attachments.isNotEmpty() || view.skills.isNotEmpty(),
                            )
                        }
                        ConversationScrollOverlay(
                            visible = !tailFollow.atTail,
                            padding = padding,
                            subAgents = view.subAgents,
                            selectedAgentId = currentSubAgentDetail?.agent?.id,
                            onSelectSubAgent = onSelectSubAgent,
                            onOriginChanged = onCapsuleOriginChanged,
                            onJump = onJumpToTail,
                        )
                        SessionBrowserPreviewOverlay(
                            sessionId = view.summary.id,
                            browserOpen = state.browserOpen,
                            padding = padding,
                            activeTurnId = view.activeTurnId,
                            tailAssistantSignatureState = tailAssistantSigState,
                            onOpenBrowser = onOpenBrowser,
                        )
                    },
                    bottomBar = {
                        val dynamicWidthModifier = remember(composerWidthState) {
                            Modifier.layout { measurable, constraints ->
                                val fraction = composerWidthState.value.coerceIn(0.88f, 1f)
                                val w = (constraints.maxWidth * fraction).roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
                                val placeable = measurable.measure(Constraints.fixedWidth(w).copy(minHeight = 0, maxHeight = constraints.maxHeight))
                                layout(w, placeable.height) { placeable.placeRelative(0, 0) }
                            }
                        }
                        Column(
                            Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            QueuedMessages(
                                view = queueView,
                                actions = actions,
                                modifier = dynamicWidthModifier,
                                onCollapsingChanged = onQueueCollapsingChanged,
                            )
                            ComposerGlass(
                                dynamicWidthModifier,
                            ) {
                                CompactComposer(
                                    composer = composerState,
                                    actions = actions,
                                    onPickImages = onPickImages,
                                    onModels = onComposerModels,
                                    onTakePhoto = onTakePhoto,
                                    onComposerSettledChanged = onComposerSettledChanged,
                                    onCollapseRequested = onComposerCollapseRequested,
                                )
                            }
                        }
                    },
                ) { padding ->
                    val isListScrolling = list.isScrollInProgress
                    var lazyViewportHeightPx by rememberSaveable(view.summary.id) { mutableIntStateOf(0) }
                    val turnLayoutReaders = remember(view.summary.id) { ObservableReaderSet<() -> Any?>() }
                    val rowAnimRegistry = remember(view.summary.id) { HashMap<String, ObservableReaderSet<() -> Boolean>>() }
                    val rowAnimRegistryVersion = remember(view.summary.id) { mutableIntStateOf(0) }
                    val listWindowBoundsY = remember(view.summary.id) { FloatArray(2) }
                    val topPadPx = with(density) { padding.calculateTopPadding().roundToPx() }
                    val baseBottomPadPx = with(density) { padding.calculateBottomPadding().roundToPx() }
                    val latestTopPadPx by rememberUpdatedState(topPadPx)
                    val latestBottomPadPx by rememberUpdatedState(baseBottomPadPx)
                    val viewportAnchorHost = remember(list, tailFollow, scope, view.summary.id, density) {
                        ConversationViewportAnchorHost(
                            list = list,
                            tailFollow = tailFollow,
                            scope = scope,
                            viewportTopWindowY = { listWindowBoundsY[0] + latestTopPadPx },
                            viewportBottomWindowY = { listWindowBoundsY[1] - latestBottomPadPx },
                            topChromeGapPx = with(density) { FloatingChromeTopContentGap.roundToPx() },
                        )
                    }
                    fun isAnyVisibleRowAnimating(observeLayoutInfo: Boolean): Boolean {
                        val visible = if (observeLayoutInfo) {
                            list.layoutInfo.visibleItemsInfo
                        } else {
                            Snapshot.withoutReadObservation { list.layoutInfo.visibleItemsInfo }
                        }
                        if (visible.isEmpty()) {
                            for (readers in rowAnimRegistry.values) {
                                readers.revision
                                if (readers.any { it.invoke() }) return true
                            }
                            return false
                        }
                        for (i in visible.indices) {
                            val key = visible[i].key as? String ?: continue
                            val readers = rowAnimRegistry[key] ?: continue
                            readers.revision
                            if (readers.any { it.invoke() }) return true
                        }
                        return false
                    }
                    LaunchedEffect(tailFollow, list, rowAnimRegistry) {
                        snapshotFlow {
                            rowAnimRegistryVersion.intValue
                            val animating = isAnyVisibleRowAnimating(observeLayoutInfo = true)
                            animating to tailFollow.anyRevealAnimating
                        }.collect { (animating, current) ->
                            if (current != animating) {
                                tailFollow.anyRevealAnimating = animating
                            }
                        }
                    }
                    val lastRowsRef = remember(view.summary.id) { arrayOfNulls<Any>(1) }
                    if (lastRowsRef[0] !== rows) {
                        SideEffect {
                            lastRowsRef[0] = rows
                            turnLayoutReaders.invalidate()
                        }
                    }
                    val safeBottomDp = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
                    val steadyBottomPadPx = with(density) {
                        steadyConversationBottomPaddingDp(floatingConversationClearance(hasSubAgentCapsule), safeBottomDp).roundToPx()
                    }
                    SideEffect {
                        lastLiveBottomPadPx = baseBottomPadPx
                        if (sendCollapseArmed && baseBottomPadPx > lockedBottomPadPx) {
                            lockedBottomPadPx = baseBottomPadPx
                        }
                    }
                    val sendCollapsePadDropPx = if (sendCollapseArmed && !readyToRevealTurn) {
                        (maxOf(lockedBottomPadPx, baseBottomPadPx) - baseBottomPadPx).coerceAtLeast(0)
                    } else 0
                    val effectiveBottomPadPx = if (imeBottomPx <= 0 && !sendCollapseArmed && bottomChromeSettled) {
                        baseBottomPadPx
                    } else {
                        steadyBottomPadPx
                    }
                    val usableViewportPx = (lazyViewportHeightPx - topPadPx - effectiveBottomPadPx).coerceAtLeast(0)
                    val heightTracker = remember(view.summary.id, measuredRowHeights) { MeasuredHeightTracker(measuredRowHeights) }
                    val activeTurnSplitIndex = if (((readingAnchorRowKey != null && readingAnchorRowKey == lastUserRowKey) || willAnchorNewUserRow) && lastUserRowIndex in 0 until rows.size) {
                        lastUserRowIndex
                    } else {
                        -1
                    }
                    val userTopAnchorOffsetPx = if (activeTurnSplitIndex > 0) rowTopSpacingPx else 0
                    val tailSpaceInvalidator = remember(view.summary.id) { TailSpaceInvalidator() }
                    val lastHeightSyncKey = remember(view.summary.id, measuredRowHeights) { arrayOfNulls<Any>(5) }
                    val needsHeightSync = lastHeightSyncKey[0] != view.summary.id ||
                        lastHeightSyncKey[1] != rowTopologyVersion ||
                        lastHeightSyncKey[2] != gatedRowIndex ||
                        lastHeightSyncKey[3] != activeTurnSplitIndex ||
                        lastHeightSyncKey[4] !== anchoring
                    if (needsHeightSync) {
                        val currentRowKeys = rows.mapTo(HashSet(rows.size * 2)) { anchoring.key(it.id) }
                        val activeTurnKeys = if (activeTurnSplitIndex >= 0) {
                            HashSet<String>((rows.size - activeTurnSplitIndex) * 2).apply {
                                for (i in activeTurnSplitIndex until rows.size) {
                                    add(anchoring.key(rows[i].id))
                                }
                            }
                        } else {
                            emptySet()
                        }
                        SideEffect {
                            lastHeightSyncKey[0] = view.summary.id
                            lastHeightSyncKey[1] = rowTopologyVersion
                            lastHeightSyncKey[2] = gatedRowIndex
                            lastHeightSyncKey[3] = activeTurnSplitIndex
                            lastHeightSyncKey[4] = anchoring
                            if (heightTracker.sync(currentRowKeys, activeTurnKeys)) {
                                tailSpaceInvalidator.trigger()
                            }
                        }
                    }
                    fun currentBaseReadingSpacePx(observeScroll: Boolean): Int {
                        if (activeTurnSplitIndex < 0 || usableViewportPx <= 0) return 0
                        val activeTurnRowCount = rows.size - activeTurnSplitIndex
                        val activeTurnComplete = heightTracker.measuredActiveTurnCount >= activeTurnRowCount
                        val firstVisible = if (observeScroll) {
                            list.firstVisibleItemIndex
                        } else {
                            Snapshot.withoutReadObservation { list.firstVisibleItemIndex }
                        }
                        if (!activeTurnComplete && firstVisible > activeTurnSplitIndex) return 0
                        val visibleTurnHeightPx = (heightTracker.activeTurnPx - userTopAnchorOffsetPx).coerceAtLeast(0)
                        return (usableViewportPx - visibleTurnHeightPx).coerceAtLeast(0)
                    }
                    if (rows.isEmpty()) {
                        tailFollow.readingSpaceBottomPx = 0
                        tailFollow.resetReadingSpace()
                    }
                    CompositionLocalProvider(
                        LocalConversationScrolling provides isListScrolling,
                        LocalOverScrollState provides tailFollow.overscrollState,
                        LocalManualLayoutToggle provides tailFollow::notifyManualLayoutToggle,
                        LocalTurnLayoutReaders provides turnLayoutReaders,
                        LocalConversationViewportAnchor provides viewportAnchorHost,
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .onGloballyPositioned { coords ->
                                    if (coords.isAttached) {
                                        val topY = coords.positionInWindow().y
                                        listWindowBoundsY[0] = topY
                                        listWindowBoundsY[1] = topY + coords.size.height
                                    }
                                }
                                .onSizeChanged { lazyViewportHeightPx = it.height },
                        ) {
                            LazyColumn(
                                state = list,
                                overscrollEffect = null,
                                modifier = Modifier.fillMaxSize().testTag("conversation-list").nestedScroll(tailFollow.nestedScrollConnection).overScrollVertical(),
                                contentPadding = PaddingValues(
                                    start = 18.dp,
                                    end = 18.dp,
                                    top = padding.calculateTopPadding(),
                                    bottom = padding.calculateBottomPadding(),
                                ),
                                verticalArrangement = Arrangement.Top,
                            ) {
                                itemsIndexed(
                                    rows,
                                    key = { _, it -> anchoring.key(it.id) },
                                    contentType = { _, it -> if (it.process) "process" else it.entries.firstOrNull()?.role ?: "message" },
                                ) { index, row ->
                                    val rowKey = anchoring.key(row.id)
                                    val isLastRow = index == rows.lastIndex
                                    val topSpacing = if (index > 0) 20.dp else 0.dp
                                    val animateRowArrival = remember(rowKey) { rowKey in arrivingRowIds }
                                    if (rowKey in arrivingRowIds) {
                                        SideEffect { anchoring.markRowComposed(rowKey) }
                                    }
                                    val rowAnimReaders = remember(rowKey) { ObservableReaderSet<() -> Boolean>() }
                                    DisposableEffect(rowAnimRegistry, rowKey, rowAnimReaders) {
                                        rowAnimRegistry[rowKey] = rowAnimReaders
                                        rowAnimRegistryVersion.intValue++
                                        onDispose {
                                            rowAnimRegistry.remove(rowKey)
                                            rowAnimRegistryVersion.intValue++
                                        }
                                    }
                                    CompositionLocalProvider(LocalTurnAnimatingReaders provides rowAnimReaders) {
                                        Box(
                                            Modifier
                                                .then(if (isLastRow) TailSpaceInvalidatorElement(tailSpaceInvalidator) else Modifier)
                                                .layout { measurable, constraints ->
                                                    val placeable = measurable.measure(constraints.copy(minHeight = 0))
                                                    val prevTotalPx = heightTracker.totalPx
                                                    val prevBaseSpace = currentBaseReadingSpacePx(observeScroll = false)
                                                    val prevMeasured = heightTracker.record(rowKey, placeable.height)
                                                    val nextBaseSpace = currentBaseReadingSpacePx(observeScroll = false)
                                                    val heightChanged = prevMeasured == null || prevMeasured != placeable.height
                                                    if (!isLastRow) {
                                                        if (nextBaseSpace == 0 && tailFollow.readingSpaceActive) {
                                                            tailFollow.readingSpaceActive = false
                                                            if (tailFollow.collapseHoldPx == 0 && sendCollapsePadDropPx == 0) {
                                                                tailFollow.readingSpaceBottomPx = 0
                                                            }
                                                        }
                                                        val animatingNow = tailFollow.anyRevealAnimating || isAnyVisibleRowAnimating(observeLayoutInfo = false)
                                                        if (animatingNow && tailFollow.heldTotalPx == 0 && prevMeasured != null) {
                                                            tailFollow.heldTotalPx = prevTotalPx + prevBaseSpace
                                                        }
                                                        if (prevMeasured == null && (animatingNow || tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0)) {
                                                            val naturalDelta = (placeable.height + (nextBaseSpace - prevBaseSpace)).coerceAtLeast(0)
                                                            tailFollow.heldTotalPx += naturalDelta
                                                        } else if (!animatingNow && !tailFollow.collapseSettling && tailFollow.collapseHoldPx == 0) {
                                                            tailFollow.heldTotalPx = heightTracker.totalPx + nextBaseSpace
                                                        }
                                                        if (heightChanged && (prevBaseSpace > 0 || nextBaseSpace > 0 || animatingNow || tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0)) {
                                                            tailSpaceInvalidator.trigger()
                                                        }
                                                        layout(placeable.width, placeable.height) {
                                                            placeable.placeRelative(0, 0)
                                                        }
                                                    } else {
                                                        val extraBottomPx = if (usableViewportPx > 0) {
                                                            tailFollow.manualLayoutPulse.intValue
                                                            turnLayoutReaders.revision
                                                            rowAnimRegistryVersion.intValue
                                                            turnLayoutReaders.forEach { it.invoke() }
                                                            val currentlyAnimating = isAnyVisibleRowAnimating(observeLayoutInfo = false)
                                                            val wasAnimating = tailFollow.anyRevealAnimating
                                                            val baseReadingSpacePx = currentBaseReadingSpacePx(observeScroll = true)
                                                            tailFollow.readingSpaceActive = baseReadingSpacePx > 0
                                                            val naturalTotalPx = heightTracker.totalPx + baseReadingSpacePx
                                                            if (prevMeasured == null && (currentlyAnimating || wasAnimating || tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0)) {
                                                                val naturalDelta = (placeable.height + (nextBaseSpace - prevBaseSpace)).coerceAtLeast(0)
                                                                tailFollow.heldTotalPx += naturalDelta
                                                            } else if ((currentlyAnimating || wasAnimating) && tailFollow.heldTotalPx == 0 && prevMeasured != null) {
                                                                tailFollow.heldTotalPx = prevTotalPx + prevBaseSpace
                                                            }
                                                            val scrolledPastTurnAnchor = activeTurnSplitIndex >= 0 && (
                                                                list.firstVisibleItemIndex > activeTurnSplitIndex ||
                                                                    (list.firstVisibleItemIndex == activeTurnSplitIndex &&
                                                                        list.firstVisibleItemScrollOffset > userTopAnchorOffsetPx + 1)
                                                            )
                                                            val holdPx = when {
                                                                activeTurnSplitIndex >= 0 && baseReadingSpacePx > 0 && !scrolledPastTurnAnchor -> {
                                                                    tailFollow.heldTotalPx = naturalTotalPx
                                                                    if (tailFollow.collapseHoldPx != 0) {
                                                                        tailFollow.collapseHoldPx = 0
                                                                    }
                                                                    0
                                                                }
                                                                currentlyAnimating -> {
                                                                    if (tailFollow.heldTotalPx < naturalTotalPx) {
                                                                        tailFollow.heldTotalPx = naturalTotalPx
                                                                    }
                                                                    val computedHold = (tailFollow.heldTotalPx - naturalTotalPx).coerceAtLeast(0)
                                                                    if (tailFollow.collapseHoldPx != computedHold) {
                                                                        tailFollow.collapseHoldPx = computedHold
                                                                    }
                                                                    computedHold
                                                                }
                                                                wasAnimating && tailFollow.heldTotalPx > naturalTotalPx -> {
                                                                    val computedHold = (tailFollow.heldTotalPx - naturalTotalPx).coerceAtLeast(0)
                                                                    if (tailFollow.collapseHoldPx != computedHold) {
                                                                        tailFollow.collapseHoldPx = computedHold
                                                                    }
                                                                    computedHold
                                                                }
                                                                tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0 -> {
                                                                    val prevNatural = (tailFollow.heldTotalPx - tailFollow.collapseHoldPx).coerceAtLeast(0)
                                                                    val growth = (naturalTotalPx - prevNatural).coerceAtLeast(0)
                                                                    val adjustedHold = (tailFollow.collapseHoldPx - growth).coerceAtLeast(0)
                                                                    if (tailFollow.collapseHoldPx != adjustedHold) {
                                                                        tailFollow.collapseHoldPx = adjustedHold
                                                                    }
                                                                    tailFollow.heldTotalPx = naturalTotalPx + adjustedHold
                                                                    adjustedHold
                                                                }
                                                                else -> {
                                                                    tailFollow.heldTotalPx = naturalTotalPx
                                                                    0
                                                                }
                                                            }
                                                            if (tailFollow.anyRevealAnimating != currentlyAnimating) {
                                                                tailFollow.anyRevealAnimating = currentlyAnimating
                                                            }
                                                            baseReadingSpacePx + maxOf(holdPx, sendCollapsePadDropPx)
                                                        } else {
                                                            tailFollow.readingSpaceActive = false
                                                            sendCollapsePadDropPx
                                                        }
                                                        tailFollow.readingSpaceBottomPx = extraBottomPx
                                                        val totalHeight = (placeable.height + extraBottomPx).coerceIn(constraints.minHeight, constraints.maxHeight)
                                                        layout(placeable.width, totalHeight) {
                                                            placeable.placeRelative(0, 0)
                                                        }
                                                    }
                                                },
                                        ) {
                                            if (row.process) {
                                                val entries = remember(row.entries, row.agents, view.summary.cli) { processGroupDisplayEntries(row, view.summary.cli) }
                                                ConversationProcessRowItem(
                                                    identity = view.summary.id,
                                                    rowKey = rowKey,
                                                    animateArrival = animateRowArrival,
                                                    topSpacing = topSpacing,
                                                    entries = entries,
                                                    cli = view.summary.cli,
                                                    durationMsOverride = processSlotKeys[row.id]?.let { view.processDurations[it] },
                                                    fallbackDurationMs = nativeProcessDurations[row.id],
                                                    turnOpen = row.id == openProcessRowId,
                                                    expansionState = anchoring.processExpansionState(rowKey),
                                                    taskPlan = row.taskPlan,
                                                    taskPlanRunning = row.taskPlanRunning,
                                                )
                                            } else {
                                                val entry = row.entries.first()
                                                val animateMessagePop = animateRowArrival && entry.role == "user"
                                                val isAssistantComplete = activeAssistantId != entry.id
                                                SmoothTailGrowth(
                                                    rowId = rowKey,
                                                    knownHeights = rowHeights,
                                                    animateArrival = animateRowArrival && entry.role != "user",
                                                    animatePop = animateMessagePop,
                                                    topSpacing = topSpacing,
                                                ) {
                                                    StreamingConversationRowMessage(
                                                        identity = "${view.summary.id}:$rowKey",
                                                        entry = entry,
                                                        complete = isAssistantComplete,
                                                        actions = actions,
                                                        cli = view.summary.cli,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val displayedDetail = currentSubAgentDetail ?: retainedSubAgentDetail
        if (detailVisible && displayedDetail != null) {
            val detailInteractive by remember(view.summary.id, isCurrentSession, detailOpen) {
                derivedStateOf {
                    isCurrentSession && detailOpen &&
                        (rawDetailFractionState.value * (1f - detailBackProgress * 0.35f)).coerceIn(0f, 1f) >= 0.5f
                }
            }
            CompositionLocalProvider(LocalSessionInteractive provides detailInteractive) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val f = (rawDetailFractionState.value * (1f - detailBackProgress * 0.35f)).coerceIn(0f, 1f)
                            val scale = 0.86f + 0.14f * f
                            scaleX = scale
                            scaleY = scale
                            alpha = f
                            transformOrigin = capsuleOrigin
                            val corner = (1f - f) * 28f
                            clip = corner > 0.01f
                            shape = if (corner > 0.01f) LumaCardShape(corner.dp) else RectangleShape
                        }
                        .then(
                            if (detailInteractive) Modifier
                            else Modifier
                                .clearAndSetSemantics {}
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                    }
                                },
                        ),
                ) {
                    SubAgentDetailScreen(
                        detail = displayedDetail,
                        cli = view.summary.cli,
                        actions = actions,
                        onBack = ::closeSubAgentDetail,
                    )
                }
            }
        }
        if (displaySheetRequest != null) {
            val activeId = displaySheetRequest.id
            val sheetClosing = liveSheetRequest == null
            RequestDialog(
                request = displaySheetRequest,
                actions = actions,
                canRespond = !sheetClosing && requestConnectionReady(view, activeId),
                reconnecting = view.loading,
                closing = sheetClosing,
                onDismiss = {
                    if (requestId == activeId) requestId = null
                    if (retainedSheetRequest?.id == activeId) retainedSheetRequest = null
                },
            )
        }
    }
}

@Composable
internal fun StreamingConversationRowMessage(
    identity: String,
    entry: ConversationItem,
    complete: Boolean,
    actions: CockpitActions,
    cli: String,
) {
    val markdown = if (entry.role == "assistant") rememberMarkdownPresentation(
        identity = identity,
        source = entry.text,
        complete = complete,
        animate = true,
        animateArrival = false,
    ) else null
    val turnReaders = LocalTurnLayoutReaders.current
    val docRef = markdown?.document
    val lastDocRef = remember(identity) { arrayOfNulls<Any>(1) }
    if (turnReaders != null && lastDocRef[0] !== docRef) {
        SideEffect {
            lastDocRef[0] = docRef
            (turnReaders as? ObservableReaderSet<*>)?.invalidate()
        }
    }
    ConversationMessage(entry, actions, cli, markdown)
}

@Composable
internal fun ConversationMessage(item: ConversationItem, actions: CockpitActions, cli: String, markdown: MarkdownPresentation? = null) {
    val colors = MaterialTheme.colorScheme
    when (item.role) {
        "user" -> UserMessageBubble(item, actions)
        "tool" -> ProcessGroup(listOf(item), cli = cli)
        else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (item.role != "assistant" && item.status.isNotBlank()) {
                Text(
                    item.status,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primary,
                    fontFamily = terminalFont(),
                )
            }
            if (item.media.isNotEmpty() || item.images.isNotEmpty()) {
                MessageMedia(remember(item.media, item.images) { messageMedia(item) })
            }
            NativeMarkdown(item.text, actions::previewFile, markdown)
            if (item.detail.isNotBlank()) {
                val detailHaptic = LocalHapticFeedback.current
                val onManualLayoutToggle = LocalManualLayoutToggle.current
                var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
                TextButton(
                    onClick = {
                        detailHaptic.tick()
                        onManualLayoutToggle?.invoke()
                        expanded = !expanded
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp).blockHorizontalPageSwipe(allowVerticalScroll = true),
                ) {
                    Text(if (expanded) tr("收起详情", "Less") else tr("展开详情", "Details"), style = MaterialTheme.typography.labelMedium)
                }
                TopReveal(expanded = expanded) {
                    Box(Modifier.padding(top = 4.dp)) {
                        NativeMarkdown(item.detail, actions::previewFile)
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.SessionBrowserPreviewOverlay(
    sessionId: String,
    browserOpen: Boolean,
    padding: PaddingValues,
    activeTurnId: String?,
    tailAssistantSignatureState: State<String?>,
    onOpenBrowser: () -> Unit,
) {
    BrowserFloatingPreview(
        sessionId = sessionId,
        browserOpen = browserOpen,
        padding = padding,
        activeTurnId = activeTurnId,
        tailAssistantSignature = tailAssistantSignatureState.value,
        onOpenBrowser = onOpenBrowser,
    )
}

@Composable
internal fun BoxScope.ConversationScrollOverlay(
    visible: Boolean,
    padding: PaddingValues,
    subAgents: List<SubAgentState> = emptyList(),
    selectedAgentId: String? = null,
    previewSubAgentsMenu: Boolean = false,
    previewRunningFraction: Float? = null,
    onSelectSubAgent: (SubAgentState) -> Unit = {},
    onOriginChanged: (TransformOrigin) -> Unit = {},
    onJump: () -> Unit,
) {
    val sessionInteractive = LocalSessionInteractive.current
    val hasAgents = subAgents.isNotEmpty()
    var retainedAgents by remember { mutableStateOf(subAgents) }
    if (hasAgents) retainedAgents = subAgents
    val displayedAgents = if (hasAgents) subAgents else retainedAgents
    val runningCount = displayedAgents.count { it.status == "running" }
    var retainedCount by remember { mutableIntStateOf(runningCount.coerceAtLeast(1)) }
    if (runningCount > 0) retainedCount = runningCount
    val density = LocalDensity.current
    var historyExpanded by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(previewSubAgentsMenu) }
    val menuActive = menuOpen && hasAgents && sessionInteractive
    SideEffect {
        if ((!hasAgents || !sessionInteractive) && menuOpen) {
            menuOpen = false
        }
    }
    val overlayHolder = remember { OverlayCoordsHolder() }
    val subAgentsProgressState = animateFloatAsState(
        targetValue = if (hasAgents) 1f else 0f,
        animationSpec = spatialSpring(),
        label = "subagent-capsule-visibility",
    )
    val showSubAgents by remember(hasAgents) {
        derivedStateOf { spatialContentVisible(hasAgents, subAgentsProgressState.value.coerceIn(0f, 1f)) }
    }
    val jumpProgressState = animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = spatialSpring(),
        label = "jump-to-tail-visibility",
    )
    val showJump by remember(visible) {
        derivedStateOf { spatialContentVisible(visible, jumpProgressState.value.coerceIn(0f, 1f)) }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onPlaced { coordinates ->
                overlayHolder.root = coordinates
            },
    ) {
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    start = FloatingChromeHorizontalPadding,
                    end = FloatingChromeHorizontalPadding,
                    bottom = padding.calculateBottomPadding() + FloatingOverlayBottomGap,
                ),
        ) {
            if (showSubAgents) {
                val numberStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                val numberMeasurer = rememberTextMeasurer(cacheSize = 4)
                val numberWidth = remember(retainedCount, numberStyle, density) {
                    with(density) { numberMeasurer.measure(retainedCount.toString(), numberStyle).size.width.toDp() }
                }
                val animatedExtraWidth by androidx.compose.animation.core.animateDpAsState(
                    if (runningCount > 0) numberWidth + 10.dp else 0.dp,
                    spatialDpSpring(),
                    label = "subagent-running-width",
                )
                val extraWidth = previewRunningFraction?.let { (numberWidth + 10.dp) * it.coerceIn(0f, 1f) } ?: animatedExtraWidth
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .graphicsLayer {
                            val s = 0.82f + 0.18f * subAgentsProgressState.value.coerceIn(0f, 1f)
                            scaleX = s
                            scaleY = s
                            clip = false
                        }
                        .onGloballyPositioned { coordinates ->
                            val root = overlayHolder.root
                            if (root != null && root.isAttached && coordinates.isAttached) {
                                val overlaySize = root.size
                                val sz = coordinates.size
                                if (overlaySize.width > 0 && overlaySize.height > 0) {
                                    val localPos = root.localPositionOf(coordinates, Offset.Zero)
                                    val localCenter = localPos + Offset(with(density) { FloatingChromeSize.toPx() } / 2f, sz.height / 2f)
                                    val nextOrigin = TransformOrigin(
                                        (localCenter.x / overlaySize.width.toFloat()).coerceIn(0f, 1f),
                                        (localCenter.y / overlaySize.height.toFloat()).coerceIn(0f, 1f),
                                    )
                                    if (overlayHolder.lastOrigin != nextOrigin) {
                                        overlayHolder.lastOrigin = nextOrigin
                                        onOriginChanged(nextOrigin)
                                    }
                                }
                            }
                        },
                ) {
                    val subAgentAnchor = rememberMorphAnchor()
                    val subAgentElastic = rememberElasticPress()
                    Box(
                        Modifier
                            .height(FloatingChromeSize)
                            .width(FloatingChromeSize + extraWidth)
                            .testTag("subagent-capsule")
                            .morphAnchor(
                                anchor = subAgentAnchor,
                                enabled = hasAgents && sessionInteractive,
                                elastic = subAgentElastic,
                                onOpen = { menuOpen = !menuOpen },
                            )
                            .semantics(mergeDescendants = true) {
                                contentDescription = tr("子代理 ${displayedAgents.size} 个", "${displayedAgents.size} sub-agents")
                                stateDescription = if (menuActive) tr("已展开", "Expanded") else tr("已收起", "Collapsed")
                            },
                    ) {
                        LiquidGlass(
                            Modifier.fillMaxSize(),
                            cornerRadius = FloatingChromeRadius,
                            alphaProvider = { subAgentsProgressState.value.coerceIn(0f, 1f) },
                            press = subAgentElastic,
                        ) {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.size(FloatingChromeSize).align(Alignment.CenterStart), contentAlignment = Alignment.Center) {
                                    Box(Modifier.glyphPulse(runningCount)) {
                                        MenuIcon(MenuSymbol.MODEL, size = 20.dp)
                                    }
                                }
                                Text(retainedCount.toString(), style = numberStyle, maxLines = 1,
                                    modifier = Modifier.align(Alignment.CenterStart).offset(x = 40.dp)
                                        .graphicsLayer { alpha = (extraWidth.value / (numberWidth.value + 10f)).coerceIn(0f, 1f) }
                                        .then(if (runningCount > 0) Modifier else Modifier.clearAndSetSemantics {}))
                            }
                        }
                    }
                    MorphMenu(
                        expanded = menuActive,
                        onDismiss = { menuOpen = false },
                        anchor = subAgentAnchor,
                        width = 280.dp,
                        placement = MorphPlacement.Start,
                        preferAbove = true,
                    ) {
                        SubAgentPopupItems(
                            agents = displayedAgents,
                            selectedAgentId = selectedAgentId,
                            historyExpanded = historyExpanded,
                            onToggleHistory = { historyExpanded = !historyExpanded },
                            enabled = hasAgents && sessionInteractive,
                            onSelect = { agent -> menuOpen = false; onSelectSubAgent(agent) },
                        )
                    }
                }
            }
            if (showJump) {
                val jumpElastic = rememberElasticPress()
                LiquidGlass(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .graphicsLayer {
                            val s = 0.82f + 0.18f * jumpProgressState.value.coerceIn(0f, 1f)
                            scaleX = s
                            scaleY = s
                            clip = false
                        }
                        .size(FloatingChromeSize)
                        .liquidClickable(
                            enabled = visible && sessionInteractive,
                            press = jumpElastic,
                            onClick = onJump,
                        )
                        .semantics { contentDescription = tr("↓ 回到底部", "↓ Scroll to bottom") },
                    cornerRadius = FloatingChromeRadius,
                    alphaProvider = { jumpProgressState.value.coerceIn(0f, 1f) },
                    press = jumpElastic,
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ComposerGlyph("down")
                    }
                }
            }
        }
    }
}
