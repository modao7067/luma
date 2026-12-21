package io.github.modao7067.luma.gui.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.i18n.tr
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
                        val fallback = state.startupRestoreFallback
                        if (fallback != null) {
                            StartupRestoreFallbackBanner(
                                fallback = fallback,
                                onReopen = { if (ownsContext()) guarded.reopenStartupFallback() },
                                onDismiss = { if (ownsContext()) guarded.dismissStartupFallback() },
                            )
                        }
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

@Composable
private fun StartupRestoreFallbackBanner(
    fallback: SessionSummary,
    onReopen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val blockColors = contentBlockColors(colors)
    val displayTitle = fallback.title.let {
        if (it == "未命名会话" || it == "Untitled session") tr("未命名会话", "Untitled session") else it
    }
    Surface(
        shape = LumaCardShape(12.dp),
        color = blockColors.surface,
        border = contentBlockBorder(colors),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("startup-restore-fallback"),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("已跳过自动恢复「$displayTitle」", "Skipped auto-restoring \"$displayTitle\""),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(4.dp))
            TextButton(
                onClick = onReopen,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                modifier = Modifier
                    .height(30.dp)
                    .testTag("startup-restore-reopen"),
                colors = ButtonDefaults.textButtonColors(contentColor = colors.primary),
            ) {
                Text(
                    tr("重新打开", "Reopen"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                )
            }
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier
                    .height(30.dp)
                    .testTag("startup-restore-dismiss"),
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
            ) {
                Text(
                    tr("忽略", "Dismiss"),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}
