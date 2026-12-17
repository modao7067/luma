package io.github.modao7067.luma.gui.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.session.CockpitActions
import io.github.modao7067.luma.gui.session.CockpitState
import io.github.modao7067.luma.gui.session.SessionSummary
import io.github.modao7067.luma.gui.session.SessionView

@Composable
internal fun BlankConversation(
    state: CockpitState, actions: CockpitActions,
    currentSessionId: () -> String?, currentBlankKey: () -> String,
    onPickImages: () -> Unit, onDrawer: () -> Unit, onNew: () -> Unit, onSettings: () -> Unit,
    onUsage: () -> Unit = {},
    onTakePhoto: (() -> Unit)? = null, takePhotoEnabled: Boolean = true,
) {
    val blank = state.blank
    val sessionProvider = rememberUpdatedState(currentSessionId)
    val blankProvider = rememberUpdatedState(currentBlankKey)
    fun ownsContext() = sessionProvider.value() == null && blankProvider.value() == blank.key
    val ownsCurrentContext = ownsContext()
    val interactive = LocalSessionInteractive.current && ownsCurrentContext
    val guarded = remember(blank.key, actions) { CurrentSessionActions(actions) { ownsContext() } }
    val view = SessionView(SessionSummary("blank-composer:${blank.key}", "", actions.environment, blank.cwd, cli = blank.cli),
        draft = blank.draft, attachments = blank.attachments, skills = blank.skills, workspaceMutable = true)
    val wide = WindowInsets.ime.getBottom(LocalDensity.current) > 0 || blank.draft.isNotEmpty() || blank.attachments.isNotEmpty() || blank.skills.isNotEmpty()
    val width by animateFloatAsState(if (wide) 1f else 0.88f, spatialSpring(), label = "blank-composer-width")
    CompositionLocalProvider(LocalSessionInteractive provides interactive) {
        Box(Modifier.fillMaxSize().then(if (ownsCurrentContext) Modifier else Modifier.clearAndSetSemantics {}
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } } })) {
            LiquidScaffold(
                wrapTop = false,
                wrapBottom = false,
                topBar = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ConversationHeader(
                            null,
                            guarded,
                            onDrawer = { if (ownsContext()) onDrawer() },
                            onNew = { if (ownsContext()) onNew() },
                            onTerminal = { if (ownsContext()) guarded.openShell(actions.environment, blank.cwd) },
                            onSettings = { if (ownsContext()) onSettings() },
                            onUsage = { if (ownsContext()) onUsage() },
                            blankCli = blank.cli,
                            hasError = !state.error.isNullOrBlank(),
                            errorText = state.error,
                            onDismissError = guarded::dismissError,
                        )
                    }
                },
                overlay = { overlayPadding ->
                    EmptySessionWorkspacePicker(
                        cwd = blank.cwd,
                        recentWorkspaces = state.recentWorkspaces,
                        overlayPadding = overlayPadding,
                        onSelectWorkspace = guarded::selectWorkspace,
                        onPickMore = { guarded.pickWorkspace(blank.cwd) },
                        composerHasContent = blank.draft.isNotEmpty() || blank.attachments.isNotEmpty() || blank.skills.isNotEmpty(),
                    )
                },
                bottomBar = {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ComposerGlass(Modifier.fillMaxWidth(width)) {
                            key(blank.key) {
                                CompactComposer(
                                    state, view, guarded,
                                    onPickImages = { if (ownsContext()) onPickImages() }, onModels = {}, canStartSession = true,
                                    onTakePhoto = onTakePhoto?.let { action -> { if (ownsContext()) action() } }, takePhotoEnabled = takePhotoEnabled,
                                )
                            }
                        }
                    }
                },
            ) {
                Box(Modifier.fillMaxSize())
            }
        }
    }
}
