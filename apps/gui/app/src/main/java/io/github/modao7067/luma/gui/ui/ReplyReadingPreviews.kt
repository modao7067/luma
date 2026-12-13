package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.LumaTheme

internal val replyReadingFixture = """
    # 正文排版检查

    这次一共看了 **3 份样例**：表格、`NativeMarkdown.kt` 的当前实现，以及窄屏下的长句排版。结论是，在保持字号和行高（16sp / 24.5）不变的前提下，降低卡片对比并避免过度拉伸能显著减轻阅读负担。

    ## 调整要点

    1. **表格与卡片统一底色。** 表格、代码块与文件卡片共享同一低对比卡底与细描边。
    2. **宽松行保持自然字距。** 如果系统字体在长词前无法凑齐行宽，就保持自然间距，不再强行拉伸。

    ### 预估效果

    | 元素 | 当前 | 建议 | 高度变化 |
    |---|---:|---:|---:|
    | 表格行内边距 | 7dp | 6dp | -2dp/行 |
    | 代码块标题栏 | 32dp | 30dp | -2dp |
    | 正文段落 | 11dp | 11dp | 0 |

    > 注意：表里是单个元素的变化，累计下来才会明显。

    在项目根目录运行：

    ```bash
    ./gradlew :apps:gui:testDebugUnitTest --tests '*ContentBlockColorsTest'
    ```

    ### 相关文件

    报告归档：[reading-report.zip](/project/docs/reading-report.zip)

    素材目录：[assets](/project/assets/)

    预览对照：

    ![高亮预览](/project/docs/syntax-preview.png)
""".trimIndent()

@Composable
private fun ReplyReadingFixture(dark: Boolean) = LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = dark) {
    SessionTypography { ConversationTypography {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp)) {
                NativeMarkdown(replyReadingFixture)
            }
        }
    } }
}

@Preview(widthDp = 393, heightDp = 1500, fontScale = 1.15f)
@Composable
internal fun ReplyReadingLightPreview() = ReplyReadingFixture(false)

@Preview(widthDp = 393, heightDp = 1500, fontScale = 1.15f)
@Composable
internal fun ReplyReadingDarkPreview() = ReplyReadingFixture(true)
