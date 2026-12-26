package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownInlineContentTest {
    private fun parse(source: String) = MarkdownDocumentParser().parse(source, true)

    private fun MarkdownAst.flatten(): List<MarkdownAst> = listOf(this) + children.flatMap { it.flatten() }

    private fun nodes(source: String) = parse(source).blocks.flatMap { it.node.flatten() }

    private fun formulas(source: String) = nodes(source).filter { it.kind == MarkdownKind.INLINE_MATH }.map { it.literal }

    private fun rich(source: String) = buildRichText(
        parse(source).blocks.single().node,
        Color.Blue,
        Color.Red,
        FontFamily.Monospace,
        null,
        emptyMap(),
    ).first

    @Test fun currencyAndShellTextStayLiteral() {
        for (source in listOf(
            "价格从 \$5 到 \$10 不等",
            "先涨 5\$，又跌 3\$",
            "between \$5 and \$10 per month",
            "\$5-\$10",
            "\\\$5 和 \\\$10",
            "变量 `\$HOME` 与 `\$PATH`",
            "US\$20 or US\$30",
            "孤立的 \$ 符号",
            "\$ 5 \$",
        )) {
            assertEquals(source, emptyList<String>(), formulas(source))
        }
        assertEquals("价格从 \$5 到 \$10 不等", rich("价格从 \$5 到 \$10 不等").text)
        assertEquals("\$5 和 \$10", rich("\\\$5 和 \\\$10").text)
    }

    @Test fun inlineMathKeepsItsSourceAcrossMarkdownSyntax() {
        assertEquals(listOf("E=mc^2"), formulas("质能方程 \\(E=mc^2\\) 成立"))
        assertEquals(listOf("a*b*c"), formulas("公式 \$a*b*c\$ 结束"))
        assertEquals(listOf("x_1 + y_1"), formulas("下标 \$x_1 + y_1\$"))
        assertEquals(listOf("x", "y"), formulas("由 \$x\$ 和 \$y\$ 决定"))
        assertEquals(listOf("\\text{速度} = v"), formulas("定义 \$\\text{速度} = v\$。"))
        assertEquals(listOf("a+b"), formulas("合计 \$\$a+b\$\$ 即可"))
        assertEquals(listOf("n^2"), formulas("**复杂度 \$n^2\$**"))
        assertEquals(listOf("a \\& b"), formulas("\\(a \\& b\\)"))
        assertEquals(listOf("k"), formulas("| 列 |\n|---|\n| \$k\$ |"))
        assertEquals(emptyList<String>(), formulas("未闭合 \\(x + 1"))
        assertEquals(emptyList<String>(), formulas("转义 \\\\(x\\\\)"))
        val node = nodes("前 \$x_1\$ 后").single { it.kind == MarkdownKind.INLINE_MATH }
        assertEquals("\$x_1\$", node.destination)
        assertEquals(node.destination.length, node.inlineUnits)
    }

    @Test fun inlineMathStreamsLikeAFreshParse() {
        val source = "开头 \$a*b\$ 与 \\(c_1\\)，价格 \$5。\n\n第二段 **重点 \$n^2\$**。\n\n第三段\n继续写 \$x\$。\n\n结束。"
        var previous: MarkdownDocument? = null
        val parser = MarkdownDocumentParser()
        for (end in 1..source.length) {
            val prefix = source.substring(0, end)
            val document = parser.parse(prefix, end == source.length, previous)
            assertEquals(MarkdownDocumentParser().parse(prefix, end == source.length), document)
            previous = document
        }
    }

    @Test fun softBreaksJoinCjkAndSeparateSpacedScripts() {
        assertEquals("第一行第二行", rich("第一行\n第二行").text)
        assertEquals("第一行，第二行", rich("第一行，\n第二行").text)
        assertEquals("他说“好的”然后离开", rich("他说\n“好的”\n然后离开").text)
        assertEquals("强调后续", rich("**强调**\n后续").text)
        assertEquals("first second", rich("first\nsecond").text)
        assertEquals("中文 English", rich("中文\nEnglish").text)
        assertEquals("“one” “two”", rich("“one”\n“two”").text)
        assertEquals("한국어 문장", rich("한국어\n문장").text)
        assertEquals("保留 手写 空格", rich("保留 手写 空格").text)
        for (source in listOf("第一行\n第二行", "first\nsecond")) {
            assertEquals(rich(source).text.length, parse(source).blocks.single().node.inlineUnits)
        }
    }

    @Test fun emphasisSlantsLatinAndWeightsCjk() {
        val text = rich("*强调 word 内容*")
        assertEquals("强调 word 内容", text.text)
        val italic = text.spanStyles.filter { it.item.fontStyle == FontStyle.Italic }
        assertTrue(italic.any { text.text.substring(it.start, it.end).contains("word") })
        assertTrue(italic.none { range -> (range.start until range.end).any { TypesetEngine.isCjkIdeograph(text.text[it]) } })
        assertTrue(text.spanStyles.any { it.item.fontWeight == FontWeight.Medium && it.start == 0 })
        assertTrue(rich("***强调***").spanStyles.none { it.item.fontWeight == FontWeight.Medium })
        assertTrue(rich("***强调***").spanStyles.any { it.item.fontWeight == FontWeight.Bold })
    }
}
