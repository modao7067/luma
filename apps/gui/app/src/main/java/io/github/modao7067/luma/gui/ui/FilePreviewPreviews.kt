package io.github.modao7067.luma.gui.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.modao7067.luma.gui.LumaTheme
import io.github.modao7067.luma.gui.session.FilePreview
import io.github.modao7067.luma.gui.session.FilePreviewKind
import io.github.modao7067.luma.gui.session.MediaResource

private val sampleCodeSource = MediaResource(
    source = "apps/gui/src/Engine.kt",
    name = "Engine.kt",
    mimeType = "text/x-kotlin",
    sessionId = "preview",
    cwd = "/workspace/project",
)

private val sampleCodeBody = (1..28).joinToString("\n") { line ->
    when (line) {
        1 -> "package io.example.engine"
        3 -> "class PipelineExecutor(private val maxConcurrency: Int = 4) {"
        14 -> "    fun dispatch(taskId: String, payload: String, retryBudget: Int = 3): Boolean {"
        15 -> "        val normalized = payload.trim().replace(\"\\r\\n\", \"\\n\")"
        16 -> "        if (normalized.isEmpty()) return false"
        17 -> "        return enqueueWithBackoff(taskId = taskId, body = normalized, retries = retryBudget)"
        18 -> "    }"
        28 -> "}"
        else -> "    private val slot$line = \"item_$line\""
    }
}

private val sampleMarkdownBody = """
# 发布说明

本次重构聚焦于全屏阅读与差异检视体验，确保窄屏与大字号下都保持清晰层次。

## 核心改动

- 顶部保留悬浮玻璃顶栏与路径副标题，长正文顺滑滚穿毛玻璃底。
- 右上角统一收拢为「更多」菜单，支持自动换行、源码切换与独立全宽整数字号条。
- 支持从工具链按 `path:line` 聚焦并柔和强调目标行范围。

```kotlin
fun formatBadge(deltaSp: Int, markdown: Boolean): String =
    "${'$'}{(if (markdown) 16 else 14) + deltaSp}sp"
```
""".trimIndent()

private val sampleSingleFileDiffOverlay = """
--- a/apps/gui/src/Engine.kt
+++ b/apps/gui/src/Engine.kt
@@ -14,5 +14,5 @@
     fun dispatch(taskId: String, payload: String, retryBudget: Int = 3): Boolean {
-        if (payload.isBlank()) return false
+        val normalized = payload.trim().replace("\r\n", "\n")
+        if (normalized.isEmpty()) return false
         return enqueueWithBackoff(taskId = taskId, body = normalized, retries = retryBudget)
     }
""".trimIndent()

private val sampleMultiFileDiff = """
diff --git a/apps/gui/src/Engine.kt b/apps/gui/src/Engine.kt
index 1a2b3c4..5d6e7f8 100644
--- a/apps/gui/src/Engine.kt
+++ b/apps/gui/src/Engine.kt
@@ -12,6 +12,8 @@ class PipelineExecutor {
     fun dispatch(taskId: String, payload: String): Boolean {
-        if (payload.isBlank()) return false
+        val normalized = payload.trim()
+        if (normalized.isEmpty()) return false
+        metrics.recordDispatch(taskId)
         return enqueue(taskId, normalized)
     }
 }
diff --git a/apps/gui/src/Metrics.kt b/apps/gui/src/Metrics.kt
index 2b3c4d5..6e7f8a9 100644
--- a/apps/gui/src/Metrics.kt
+++ b/apps/gui/src/Metrics.kt
@@ -4,4 +4,5 @@ class Metrics {
     private var dispatches = 0
     fun recordDispatch(taskId: String) {
         dispatches++
+        lastTaskId = taskId
     }
 }
""".trimIndent()

@Composable
private fun PreviewViewerHost(
    dark: Boolean,
    preview: FilePreview,
    showSource: Boolean = false,
    fontBarOpen: Boolean = false,
    wrapLines: Boolean? = null,
    fontDeltaSp: Int? = null,
) {
    LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = dark) {
        SessionTypography {
            FilePreviewScreen(
                preview = preview,
                actions = previewActions,
                initialShowSource = showSource,
                initialFontBarOpen = fontBarOpen,
                initialWrapLines = wrapLines,
                initialFontDeltaSp = fontDeltaSp,
            )
        }
    }
}

@Preview(name = "Code NoWrap Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewCodeNoWrapLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 14,
            focusEndLine = 17,
        ),
        wrapLines = false,
    )
}

@Preview(name = "Code Wrap Dark Focus", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewCodeWrapDarkFocusPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 14,
            focusEndLine = 17,
        ),
        wrapLines = true,
    )
}

@Preview(name = "Font Bar Open Narrow 1.3x", widthDp = 320, heightDp = 720, fontScale = 1.3f)
@Composable
internal fun FilePreviewFontBarNarrowLargeFontPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 14,
            focusEndLine = 16,
        ),
        fontBarOpen = true,
        wrapLines = true,
        fontDeltaSp = -2,
    )
}

@Preview(name = "Font Bar Open Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewFontBarLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 14,
            focusEndLine = 16,
        ),
        fontBarOpen = true,
        wrapLines = false,
        fontDeltaSp = 0,
    )
}

@Preview(name = "Font Bar Open Dark", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewFontBarDarkPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "GUIDE.md",
            text = sampleMarkdownBody,
            sourceResource = MediaResource("docs/GUIDE.md", "GUIDE.md", "text/markdown"),
            displayPath = "docs/GUIDE.md",
            kind = FilePreviewKind.MARKDOWN,
        ),
        fontBarOpen = true,
        fontDeltaSp = 0,
    )
}

@Preview(name = "Markdown Preview Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewMarkdownLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "GUIDE.md",
            text = sampleMarkdownBody,
            sourceResource = MediaResource("docs/GUIDE.md", "GUIDE.md", "text/markdown"),
            displayPath = "docs/GUIDE.md",
            kind = FilePreviewKind.MARKDOWN,
        ),
    )
}

@Preview(name = "Markdown Source Dark", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewMarkdownSourceDarkPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "GUIDE.md",
            text = sampleMarkdownBody,
            sourceResource = MediaResource("docs/GUIDE.md", "GUIDE.md", "text/markdown"),
            displayPath = "docs/GUIDE.md",
            kind = FilePreviewKind.MARKDOWN,
        ),
        showSource = true,
        wrapLines = true,
    )
}

@Preview(name = "Multi-File Diff Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewMultiDiffLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "工作区 Diff",
            text = sampleMultiFileDiff,
            displayPath = "/workspace/project",
            kind = FilePreviewKind.DIFF,
        ),
        wrapLines = false,
    )
}

@Preview(name = "Multi-File Diff Dark Narrow", widthDp = 320, heightDp = 720, fontScale = 1.3f)
@Composable
internal fun FilePreviewMultiDiffDarkNarrowPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "工作区 Diff",
            text = sampleMultiFileDiff,
            displayPath = "/workspace/project",
            kind = FilePreviewKind.DIFF,
        ),
        wrapLines = true,
    )
}

@Preview(name = "Error State Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewErrorLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "Engine.kt",
            text = "",
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            error = "无法读取：权限不足或文件已被移动",
        ),
    )
}

@Preview(name = "Truncated State Dark", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewTruncatedDarkPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "build-output.log",
            text = sampleCodeBody,
            sourceResource = MediaResource("logs/build-output.log", "build-output.log", "text/plain"),
            displayPath = "logs/build-output.log",
            kind = FilePreviewKind.TEXT,
            truncated = true,
            totalBytes = 1_420_000L,
        ),
        wrapLines = false,
    )
}

@Preview(name = "Full File Inline Diff Light", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewFullFileInlineDiffLightPreview() {
    PreviewViewerHost(
        dark = false,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 15,
            focusEndLine = 16,
            diffOverlay = sampleSingleFileDiffOverlay,
        ),
        wrapLines = false,
    )
}

@Preview(name = "Full File Inline Diff Dark Wrap", widthDp = 393, heightDp = 852)
@Composable
internal fun FilePreviewFullFileInlineDiffDarkWrapPreview() {
    PreviewViewerHost(
        dark = true,
        preview = FilePreview(
            path = "Engine.kt",
            text = sampleCodeBody,
            sourceResource = sampleCodeSource,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
            focusLine = 15,
            focusEndLine = 16,
            diffOverlay = sampleSingleFileDiffOverlay,
        ),
        wrapLines = true,
    )
}
