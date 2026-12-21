package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.LumaTheme

private val pipelineFixture = """
    # 快照解析，文字逐帧显现

    已经显示的 **文字** 可以选择，`code` 与 [链接](https://example.invalid) 保持原样。

    1. 第一项
    2. 第二项与中文 🦋

    | 类型 | 状态 |
    |---|---|
    | 静态缓存 | 有界 |
    | 流式解析 | 串行合并 |

    ```kotlin
    val message = "快照，而不是逐帧子串"
    println(message)
    ```

    $$
    E = mc^2
    $$
""".trimIndent()

private val nestedDocumentFixture = buildString {
    appendLine("下面是一份包含嵌套代码块的示例文档：")
    appendLine()
    appendLine("---")
    appendLine()
    appendLine("```markdown")
    appendLine("# 示例文档：配置模型菜单")
    appendLine()
    appendLine("## 1. 背景与现状")
    appendLine("工作目录：`/workspace/project`")
    appendLine()
    appendLine("当前视图组件 `SampleView` 无条件固定渲染三行：`模型`、`思考强度`、`速度`：")
    appendLine("- UI 入口：`src/ui/SampleView.kt`（第 12–48 行）")
    appendLine("  ```kotlin")
    appendLine("  listOf(\"模型\" to (model?.label ?: view.summary.model),")
    appendLine("      \"思考强度\" to view.effort, \"速度\" to view.speed)")
    appendLine("  ```")
    appendLine("- 数据契约：`SampleState.kt`")
    appendLine("  - 第 9 行：`ModelOption(..., val speeds: List<RequestChoice> = emptyList())`")
    appendLine("  - 第 80 行：`SessionView(..., val speed: String = \"\")`")
    appendLine("- 构建与测试流程：")
    appendLine("  ```bash")
    appendLine("  cd /workspace/project && ./tool check")
    appendLine("  ./tool test SampleSuite")
    appendLine("  ```")
    appendLine("```")
    appendLine()
    appendLine("示例文档到此结束。")
}.trimEnd()

@Preview(name = "Markdown snapshot · full", widthDp = 393, heightDp = 900)
@Composable
internal fun MarkdownPipelineFullPreview() = PipelineFrame(pipelineFixture, Int.MAX_VALUE)

private val typesetEditorialFixture = """
    ### 三、窄屏排版需要验证的 4 个设计要点

    相比桌面宽栏静态文章，移动端是**窄屏 + 流式生成 + 代码密集**场景，有几个值得注意的布局细节：

    1. **窄屏下的两端对齐与坏度熔断**
       - 手机每行 20~24 字，进入嵌套列表后只有 17~19 字。强行每段两端对齐，遇到代码密集段会拉出明显间距；高代码密度段落通常需要自动退回左对齐。
       - 结合全局换行平衡与自适应对齐：普通文字段保持齐边；一旦段落计算出的 `badness` 超过阈值（长代码/URL/窄列表），自动降级为左对齐，减少孤词和过大字距。
    2. **行内代码与公式混排**
       - 示例入口在 `src/render/MarkdownView.kt`，行内公式如 ${'$'}x_i + \frac{a}{b}$ 与正文基线对齐，同时 ~~删除线~~ 仍需双波浪号才生效。
""".trimIndent()

@Preview(name = "Markdown Typeset · Dark", widthDp = 393, heightDp = 820)
@Composable
internal fun MarkdownTypesetDarkPreview() = PipelineFrame(typesetEditorialFixture, Int.MAX_VALUE)

@Preview(name = "Markdown actual text prefix", widthDp = 320, heightDp = 220)
@Composable
internal fun MarkdownPipelinePrefixPreview() = PipelineFrame("已显示文字 SECRET_FUTURE", 6)

@Preview(name = "Markdown Card · Collapsed (Scheme 2) Light", widthDp = 393, heightDp = 420)
@Composable
internal fun MarkdownCardCollapsedLightPreview() = MarkdownCardSample(darkTheme = false, initiallyExpanded = false)

@Preview(name = "Markdown Card · Expanded (Scheme 1) Light", widthDp = 393, heightDp = 920)
@Composable
internal fun MarkdownCardExpandedLightPreview() = MarkdownCardSample(darkTheme = false, initiallyExpanded = true)

@Preview(name = "Markdown Card · Expanded (Scheme 1) Dark", widthDp = 393, heightDp = 920)
@Composable
internal fun MarkdownCardExpandedDarkPreview() = MarkdownCardSample(darkTheme = true, initiallyExpanded = true)

@Composable
private fun MarkdownCardSample(darkTheme: Boolean, initiallyExpanded: Boolean) = LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = darkTheme) {
    SessionTypography { ConversationTypography {
        CompositionLocalProvider(LocalMarkdownCardInitiallyExpanded provides initiallyExpanded) {
            Surface(color = MaterialTheme.colorScheme.background) {
                val document = remember { MarkdownDocumentParser().parse(nestedDocumentFixture, true) }
                Column(Modifier.fillMaxSize().padding(18.dp)) {
                    NativeMarkdown(nestedDocumentFixture, presentation = MarkdownPresentation(document, Int.MAX_VALUE))
                }
            }
        }
    } }
}

@Composable
private fun PipelineFrame(source: String, budget: Int) = LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = true) {
    SessionTypography { ConversationTypography {
        Surface(color = MaterialTheme.colorScheme.background) {
            val document = remember(source) { MarkdownDocumentParser().parse(source, true) }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp)) {
                NativeMarkdown(source, presentation = MarkdownPresentation(document, budget))
            }
        }
    } }
}
