package io.github.modao7067.luma.gui.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.PostProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MarkdownIncrementalDifferentialTest {

    private fun assertDocumentMatchesFresh(
        label: String,
        stepLen: Int,
        fresh: MarkdownDocument,
        incremental: MarkdownDocument,
    ) {
        val ctx = "$label len=$stepLen"
        assertEquals("$ctx source", fresh.source, incremental.source)
        assertEquals("$ctx complete", fresh.complete, incremental.complete)
        assertEquals("$ctx revealUnits", fresh.revealUnits, incremental.revealUnits)
        assertEquals("$ctx nodeCount", fresh.nodeCount, incremental.nodeCount)
        assertEquals("$ctx blockCount", fresh.blocks.size, incremental.blocks.size)
        for (i in fresh.blocks.indices) {
            val expected = fresh.blocks[i]
            val actual = incremental.blocks[i]
            assertEquals("$ctx block[$i].offset", expected.offset, actual.offset)
            assertEquals("$ctx block[$i].revealUnits", expected.node.revealUnits, actual.node.revealUnits)
            assertEquals("$ctx block[$i].mediaCount", expected.node.mediaCount, actual.node.mediaCount)
            assertEquals("$ctx block[$i].inlineUnits", expected.node.inlineUnits, actual.node.inlineUnits)
            assertEquals("$ctx block[$i].nodeCount", expected.node.nodeCount, actual.node.nodeCount)
            assertEquals("$ctx block[$i].node", expected.node, actual.node)
            assertEquals("$ctx block[$i].images", markdownImages(expected.node), markdownImages(actual.node))
        }
        assertEquals("$ctx documentEquals", fresh, incremental)
        assertEquals("$ctx documentHashCode", fresh.hashCode(), incremental.hashCode())
    }

    private fun assertPrefixDifferential(
        label: String,
        source: String,
        step: Int,
        completeFinal: Boolean = true,
    ): MarkdownDocumentParser {
        val lengths = LinkedHashSet<Int>()
        var pos = step.coerceAtLeast(1)
        while (pos < source.length) {
            lengths.add(pos)
            pos += step.coerceAtLeast(1)
        }
        for (i in source.indices) {
            if (source[i] == '\n') {
                lengths.add(i + 1)
                if (i + 2 <= source.length) lengths.add(i + 2)
            }
        }
        lengths.add(source.length)
        val sortedLengths = lengths.sorted()

        val incrementalParser = MarkdownDocumentParser()
        var previous: MarkdownDocument? = null
        for (idx in sortedLengths.indices) {
            val len = sortedLengths[idx]
            val prefix = source.substring(0, len)
            val isComplete = completeFinal && idx == sortedLengths.lastIndex
            val inc = incrementalParser.parse(prefix, isComplete, previous)
            val fresh = MarkdownDocumentParser().parse(prefix, isComplete, null)
            assertDocumentMatchesFresh(label, len, fresh, inc)
            previous = inc
        }
        if (completeFinal && previous != null) {
            val recompleted = incrementalParser.parse(source, true, previous.copy(complete = false))
            val freshFinal = MarkdownDocumentParser().parse(source, true, null)
            assertDocumentMatchesFresh("$label-recomplete", source.length, freshFinal, recompleted)
        }
        return incrementalParser
    }

    private fun parserWithPostProcessor(postProcessor: PostProcessor): MarkdownDocumentParser {
        val docParser = MarkdownDocumentParser()
        val custom = Parser.builder()
            .extensions(listOf(TablesExtension.create(), StrikethroughExtension.builder().requireTwoTildes(true).build()))
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
            .postProcessor(postProcessor)
            .build()
        val field = MarkdownDocumentParser::class.java.getDeclaredField("parser")
        field.isAccessible = true
        field.set(docParser, custom)
        return docParser
    }

    @Test fun ordinaryMultiBlockParagraphsCodeTablesAndMediaMatchFullParseAtEveryPrefix() {
        val source = buildString {
            appendLine("# 第一章：流式差分校验")
            appendLine()
            appendLine("普通正文包含 **加粗**、*斜体*、~~删除线~~、`inlineCode`、表情 🦋 与 [外链](https://example.invalid/doc)。")
            appendLine()
            appendLine("带资源媒体 ![架构图](diagram.png) 和 [文档说明](guide.md) 的段落。")
            appendLine()
            appendLine("## 代码块与表格")
            appendLine()
            appendLine("```kotlin")
            appendLine("fun sum(items: List<Int>): Int {")
            appendLine("    val map: Map<String, Int> = emptyMap()")
            appendLine("    return items.fold(map.size) { acc, v -> acc + v }")
            appendLine("}")
            appendLine("```")
            appendLine()
            appendLine("| 指标 | 基线 | 目标 | 状态 |")
            appendLine("| :--- | ---: | :---: | --- |")
            appendLine("| 解析 | 2061 | 80 | OK |")
            appendLine("| 揭幕 | 472 | 120 | OK |")
            appendLine()
            appendLine("---")
            appendLine()
            appendLine("收尾段落验证中英文混排、标点挤压，以及末尾完整收敛。")
        }
        assertPrefixDifferential("ordinary-rich", source, step = 11)
    }

    @Test fun mathBlocksAcrossBlankLinesAndUnclosedDelimitersMatchFullParse() {
        val source = buildString {
            appendLine("前置普通段落。")
            appendLine()
            appendLine("$$")
            appendLine("a^2 + b^2 = c^2")
            appendLine()
            appendLine("\\int_0^1 x^2 \\, dx = \\frac{1}{3}")
            appendLine("$$")
            appendLine()
            appendLine("中间段落与单行公式：")
            appendLine()
            appendLine("\$\$E = mc^2\$\$")
            appendLine()
            appendLine("\\[")
            appendLine("\\sum_{i=1}^{n} i")
            appendLine()
            appendLine("= \\frac{n(n+1)}{2}")
            appendLine("\\]")
            appendLine()
            appendLine("```tex")
            appendLine("$$")
            appendLine("fenced_not_math")
            appendLine("$$")
            appendLine("```")
            appendLine()
            append("后置段落结束。")
        }
        assertPrefixDifferential("math-blank-lines", source, step = 2)
    }

    @Test fun listTightToLooseRetroactiveAndLeadingMarkerEdgeCasesMatchFullParse() {
        val bulletRetroactive = buildString {
            appendLine("引导段落")
            appendLine()
            appendLine("- 列表项一")
            appendLine("- 列表项二")
            appendLine()
            appendLine("- 跨空行追加项三使列表变松")
            appendLine()
            appendLine("\t制表符缩进续行段落")
            appendLine()
            appendLine("+ 加号新列表一")
            appendLine()
            appendLine("+ 加号新列表二")
            appendLine()
            appendLine("* 星号列表一")
            appendLine()
            appendLine("* 星号列表二")
            appendLine()
            append("顶格普通段落收尾。")
        }
        assertPrefixDifferential("bullet-tight-loose", bulletRetroactive, step = 1)

        val orderedAndSetext = buildString {
            appendLine("1. 第一项")
            appendLine()
            appendLine("2. 第二项跨空行合并")
            appendLine()
            appendLine("1) 括号编号一")
            appendLine()
            appendLine("2) 括号编号二跨空行合并")
            appendLine()
            appendLine("即将变成下划线二级标题的段落")
            appendLine("---")
            appendLine()
            appendLine("即将变成一级标题的段落")
            appendLine("===")
            appendLine()
            appendLine("> 引用第一行")
            appendLine("> 引用第二行")
            appendLine()
            appendLine("| 列一 | 列二 |")
            appendLine("| --- | --- |")
            appendLine("| 值一 | 值二 |")
            appendLine()
            appendLine("<div>")
            appendLine("inline html block")
            append("</div>")
        }
        assertPrefixDifferential("ordered-setext-quote-table-html", orderedAndSetext, step = 1)
    }

    @Test fun indentedCodeBlocksHtmlBlocksNestedFencesAndCarouselMatchFullParse() {
        val source = buildString {
            appendLine("前置段落。")
            appendLine()
            appendLine("    val firstIndented = 1")
            appendLine()
            appendLine("    val mergedIndented = 2")
            appendLine()
            appendLine("\tval tabIndented = 3")
            appendLine()
            appendLine("<!--")
            appendLine("html comment line 1")
            appendLine()
            appendLine("html comment line 2")
            appendLine("-->")
            appendLine()
            appendLine("```markdown")
            appendLine("# 嵌套文档")
            appendLine("- 示例：")
            appendLine("  ```")
            appendLine("  indented bare fence")
            appendLine("  ```")
            appendLine("- 第二段")
            appendLine("  ```kotlin")
            appendLine("  val k = 7")
            appendLine("  ```")
            appendLine("```")
            appendLine()
            appendLine("````carousel")
            appendLine("![第一页](slide-1.png)")
            appendLine("<!-- slide -->")
            appendLine("```bash")
            appendLine("echo ok")
            appendLine("```")
            appendLine("````")
            appendLine()
            appendLine("空围栏过渡：")
            appendLine()
            appendLine("```")
            appendLine("non empty later")
            appendLine("```")
            appendLine()
            append("结束段。")
        }
        assertPrefixDifferential("indented-html-nested-carousel", source, step = 3)
    }

    @Test fun trailingAndEarlyReferenceLinkDefinitionsMatchFullParse() {
        val source = buildString {
            appendLine("[early]: https://example.invalid/early")
            appendLine()
            appendLine("稳定第一段。")
            appendLine()
            appendLine("前向引用 [目标文档][late] 与多行引用 [补充][multi")
            appendLine("label]。")
            appendLine()
            appendLine("```kotlin")
            appendLine("[late]: https://example.invalid/ignored-in-fence")
            appendLine("```")
            appendLine()
            appendLine("普通中间段落，验证前缀缓存与回退。")
            appendLine()
            appendLine("引用前置定义 [早先链接][early]。")
            appendLine()
            appendLine("[late]: https://example.invalid/final")
            appendLine("[multi")
            appendLine("label]:")
            append("https://example.invalid/multiline")
        }
        assertPrefixDifferential("reference-links", source, step = 3)

        val parser = MarkdownDocumentParser()
        val first = parser.parse("稳定段\n\n[链接][id]\n", complete = false)
        val second = parser.parse("稳定段\n\n[链接][id]\n\n[id]: https://example.invalid/a\n", complete = true, previous = first)
        val third = parser.parse("稳定段\n\n[链接][id]\n\n[id]: https://example.invalid/b\n", complete = true, previous = second)
        assertSame(first.blocks.first(), second.blocks.first())
        assertNotSame(first.blocks[1], second.blocks[1])
        assertSame(second.blocks.first(), third.blocks.first())
        assertNotSame(second.blocks[1], third.blocks[1])
    }

    @Test fun streamingWithoutFootnotesAndWithFootnotesMatchFullParseSeparately() {
        val withoutFootnotes = buildString {
            appendLine("# 无脚注文档")
            appendLine()
            appendLine("正文包含未定义标记 [^missing] 应保持普通文本。")
            appendLine()
            appendLine("```markdown")
            appendLine("[^inside]: 代码块中的脚注定义不可生效。")
            appendLine("```")
            appendLine()
            appendLine("第二段继续输出，保持与全量解析完全一致。")
            appendLine()
            append("末段收尾。")
        }
        assertPrefixDifferential("without-footnotes", withoutFootnotes, step = 4)

        val withFootnotes = buildString {
            appendLine("首段先引用[^beta]，再引用[^alpha]，转义\\[^alpha]与行内代码`[^beta]`保持原样。")
            appendLine()
            appendLine("```markdown")
            appendLine("[^ignored]: 围栏内不提取。")
            appendLine("```")
            appendLine()
            appendLine("[^alpha]: 嵌套脚注最终内容。")
            appendLine()
            appendLine("中间继续追加普通段落，验证脚注定义出现在文档中段时的流式行为。")
            appendLine()
            appendLine("[^beta]: 首段含嵌套[^alpha]。")
            appendLine()
            appendLine("    第二段含 `code`。")
            appendLine()
            appendLine("    ```kotlin")
            appendLine("    val v = 1")
            appendLine("    ```")
            appendLine()
            append("[^extra]: 未直接引用脚注。")
        }
        assertPrefixDifferential("with-footnotes", withFootnotes, step = 4)
    }

    @Test fun crlfAndTrailingCarriageReturnStreamingMatchFullParse() {
        val source = "# 标题\r\n\r\n第一段文字\r\n\r\n- 项一\r\n- 项二\r\n\r\n```kotlin\r\nval x = 1\r\n```\r\n\r\n末尾段落\r\n"
        assertPrefixDifferential("crlf-stream", source, step = 1)
    }

    @Test fun coordinatorHighFrequencyMultiThreadedSubmitConvergesWithinTimeout() = runBlocking {
        val coordinator = MarkdownParseCoordinator(
            capacity = 8,
            dispatcher = Dispatchers.Default.limitedParallelism(2),
            workerCount = 2,
        )
        val sessions = (0 until 6).map { idx -> coordinator.session("concurrent-$idx", "") }
        try {
            withTimeout(5_000) {
                val finals = sessions.mapIndexed { sIdx, session ->
                    async(Dispatchers.Default) {
                        val builder = StringBuilder("# Session $sIdx\n\n")
                        for (step in 1..60) {
                            builder.append("段落 $step 包含 **加粗**、`code$step` 与说明。\n\n")
                            if (step == 30) {
                                builder.append("| A | B |\n| --- | --- |\n| $sIdx | $step |\n\n")
                            }
                            session.submit(MarkdownParseTarget(builder.toString(), complete = false))
                        }
                        builder.append("[ref][id$sIdx]\n\n[id$sIdx]: https://example.invalid/$sIdx\n")
                        val finalText = builder.toString()
                        session.submit(MarkdownParseTarget(finalText, complete = true))
                        val settled = session.snapshot.first { it != null && it.source == finalText && it.complete }!!
                        assertNull(session.failure.value)
                        val fresh = MarkdownDocumentParser().parse(finalText, complete = true)
                        assertEquals(fresh.blocks, settled.blocks)
                        finalText
                    }
                }.awaitAll()
                assertEquals(6, finals.size)
                while (coordinator.usage().active > 0 || coordinator.usage().pending > 0) {
                    delay(5)
                }
            }
            val usage = coordinator.usage()
            assertEquals(0, usage.pending)
            assertEquals(0, usage.active)
        } finally {
            sessions.forEach { it.close() }
            coordinator.close()
        }
    }

    @Test fun coordinatorFullQueueBackpressureAndCallerCancellationDoNotLeakOrDeadlock() = runBlocking {
        val enteredFirstParse = CountDownLatch(1)
        val releaseFirstParse = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val docParser = parserWithPostProcessor(PostProcessor { node ->
            if (calls.incrementAndGet() == 1) {
                enteredFirstParse.countDown()
                releaseFirstParse.await(5, TimeUnit.SECONDS)
            }
            node
        })
        val coordinator = MarkdownParseCoordinator(
            parser = docParser,
            capacity = 1,
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            workerCount = 1,
        )
        val sessionA = coordinator.session("bp-a", "")
        val sessionB = coordinator.session("bp-b", "")
        val sessionC = coordinator.session("bp-c", "")
        val sessionD = coordinator.session("bp-d", "")
        try {
            withTimeout(5_000) {
                sessionA.submit(MarkdownParseTarget("first-in-flight", true))
                assertTrue(enteredFirstParse.await(3, TimeUnit.SECONDS))
                sessionB.submit(MarkdownParseTarget("occupies-single-pending-slot", true))
                val blockedC = launch(Dispatchers.Default) {
                    sessionC.submit(MarkdownParseTarget("cancelled-while-backpressured", true))
                }
                delay(40)
                assertTrue(blockedC.isActive)
                blockedC.cancelAndJoin()
                releaseFirstParse.countDown()

                val docA = sessionA.snapshot.first { it?.source == "first-in-flight" && it.complete }
                val docB = sessionB.snapshot.first { it?.source == "occupies-single-pending-slot" && it.complete }
                assertNotNull(docA)
                assertNotNull(docB)

                sessionD.submit(MarkdownParseTarget("fresh-after-backpressure", true))
                val docD = sessionD.snapshot.first { it?.source == "fresh-after-backpressure" && it.complete }
                assertNotNull(docD)
                while (coordinator.usage().active > 0 || coordinator.usage().pending > 0) {
                    delay(5)
                }
            }
            val usage = coordinator.usage()
            assertEquals(0, usage.pending)
            assertEquals(0, usage.active)
        } finally {
            releaseFirstParse.countDown()
            sessionA.close()
            sessionB.close()
            sessionC.close()
            sessionD.close()
            coordinator.close()
        }
    }

    @Test fun coordinatorRecoversCleanlyAfterInjectedParseFailure() = runBlocking {
        val shouldFail = AtomicBoolean(true)
        val docParser = parserWithPostProcessor(PostProcessor { node ->
            if (shouldFail.get()) {
                throw IllegalStateException("injected-parse-failure")
            }
            node
        })
        val coordinator = MarkdownParseCoordinator(
            parser = docParser,
            capacity = 4,
            dispatcher = Dispatchers.Default.limitedParallelism(2),
            workerCount = 2,
        )
        val session = coordinator.session("recover-session", "")
        val peer = coordinator.session("recover-peer", "")
        try {
            withTimeout(5_000) {
                session.submit(MarkdownParseTarget("will-fail", false))
                val failure = session.failure.first { it != null }
                assertTrue(failure is IllegalStateException)
                assertEquals("injected-parse-failure", failure?.message)
                while (coordinator.usage().active > 0 || coordinator.usage().pending > 0) {
                    delay(5)
                }

                shouldFail.set(false)
                val recovered = "# 恢复成功\n\n注入异常后重新提交可正常收敛。"
                session.submit(MarkdownParseTarget(recovered, true))
                peer.submit(MarkdownParseTarget("peer-ok", true))
                val doc = session.snapshot.first { it?.source == recovered && it.complete }
                val peerDoc = peer.snapshot.first { it?.source == "peer-ok" && it.complete }
                assertNotNull(doc)
                assertNotNull(peerDoc)
                assertNull(session.failure.value)
                while (coordinator.usage().active > 0 || coordinator.usage().pending > 0) {
                    delay(5)
                }
            }
            val usage = coordinator.usage()
            assertEquals(0, usage.pending)
            assertEquals(0, usage.active)
        } finally {
            session.close()
            peer.close()
            coordinator.close()
        }
    }

    @Test fun closedSessionIgnoresSubsequentSubmissionsWithoutLeaking() = runBlocking {
        val coordinator = MarkdownParseCoordinator(
            capacity = 2,
            dispatcher = Dispatchers.Default.limitedParallelism(2),
            workerCount = 2,
        )
        val closedSession = coordinator.session("closed-session", "")
        val liveSession = coordinator.session("live-session", "")
        try {
            withTimeout(5_000) {
                closedSession.close()
                repeat(10) { idx ->
                    closedSession.submit(MarkdownParseTarget("ignored-$idx", true))
                }
                liveSession.submit(MarkdownParseTarget("live-converges", true))
                val settled = liveSession.snapshot.first { it?.source == "live-converges" && it.complete }
                assertNotNull(settled)
                assertNull(closedSession.snapshot.value)
                while (coordinator.usage().active > 0 || coordinator.usage().pending > 0) {
                    delay(5)
                }
            }
            val usage = coordinator.usage()
            assertEquals(0, usage.pending)
            assertEquals(0, usage.active)
        } finally {
            liveSession.close()
            coordinator.close()
        }
    }

    @Test fun coordinatorCloseRejectsSubsequentSubmissionsWithoutHangingOrLeaking() = runBlocking {
        val coordinator = MarkdownParseCoordinator(
            capacity = 1,
            dispatcher = Dispatchers.Default.limitedParallelism(1),
            workerCount = 1,
        )
        val s1 = coordinator.session("after-close-1", "")
        val s2 = coordinator.session("after-close-2", "")
        val s3 = coordinator.session("after-close-3", "")
        try {
            coordinator.close()
            withTimeout(2_000) {
                s1.submit(MarkdownParseTarget("post-close-a", true))
                s2.submit(MarkdownParseTarget("post-close-b", true))
                s3.submit(MarkdownParseTarget("post-close-c", true))
            }
            val usage = coordinator.usage()
            assertEquals(0, usage.pending)
            assertEquals(0, usage.active)
        } finally {
            s1.close()
            s2.close()
            s3.close()
            coordinator.close()
        }
    }

    @Test fun streamingPlainDocumentHitsIncrementalFastPath() {
        val source = buildString {
            for (i in 1..12) {
                append("## Section $i\n\nParagraph $i with **bold** and `inline_$i`.\n\n")
            }
        }
        val parser = assertPrefixDifferential("incremental-fast-path", source, step = 17)
        assertTrue(parser.incrementalHits > 0L)
        assertTrue(parser.reusedBlocks > 0L)
    }

    @Test fun carouselAndNestedWidenedFenceFallbackMatchesFullParse() {
        val carouselPrev = "````carousel\nx\n````\n\n\nHello world 12\n\nHello world 12\n\nTail"
        val carouselFull = carouselPrev + " more"
        val p1 = MarkdownDocumentParser()
        val d1 = p1.parse(carouselPrev, false, null)
        val d2 = p1.parse(carouselFull, true, d1)
        val fresh1 = MarkdownDocumentParser().parse(carouselFull, true, null)
        assertDocumentMatchesFresh("carousel-delta", carouselFull.length, fresh1, d2)
        assertEquals(0L, p1.incrementalHits)

        val nestedSource = "```markdown\n```kotlin\nval x = 1\n```\n```\n\nAlpha para\n\nBeta para\n\nGamma tail"
        val p2 = assertPrefixDifferential("nested-widened-fence", nestedSource, step = 7)
        assertEquals(0L, p2.incrementalHits)
    }

    @Test fun fourSpaceIndentedFenceDoesNotMaskTailLinkRefDef() {
        val prev = "See [foo] here.\n\nAnchor paragraph\n\nTail"
        val full = prev + "\n\n    ```\n[foo]: https://example.com\n    ```\n"
        val p = MarkdownDocumentParser()
        val d1 = p.parse(prev, false, null)
        val d2 = p.parse(full, true, d1)
        val fresh = MarkdownDocumentParser().parse(full, true, null)
        assertDocumentMatchesFresh("four-space-fence-refdef", full.length, fresh, d2)
        val firstParaLinks = d2.blocks[0].node.children.filter { it.kind == MarkdownKind.LINK }
        assertEquals(1, firstParaLinks.size)
        assertEquals("https://example.com", firstParaLinks[0].destination)
        assertEquals(0L, p.incrementalHits)
    }

    @Test fun pureTailRefDefAndLfThenCrAppendFallbackMatchesFullParse() {
        val pRef = MarkdownDocumentParser()
        val s1 = "Intro [target] text.\n\nMiddle stable paragraph.\n\nEnding line"
        val s2 = "$s1 grows."
        val s3 = "$s2\n\n[target]: https://example.org/ref"
        val r1 = pRef.parse(s1, false, null)
        val r2 = pRef.parse(s2, false, r1)
        assertTrue(pRef.incrementalHits >= 1L)
        val hitsBeforeRef = pRef.incrementalHits
        val r3 = pRef.parse(s3, true, r2)
        assertEquals(hitsBeforeRef, pRef.incrementalHits)
        assertDocumentMatchesFresh("pure-tail-refdef", s3.length, MarkdownDocumentParser().parse(s3, true, null), r3)

        val pCr = MarkdownDocumentParser()
        val c1 = "Para one.\n\nPara two.\n\nPara three"
        val c2 = "$c1 more"
        val c3 = "$c2\r\n\r\nPara four\r\n"
        val cr1 = pCr.parse(c1, false, null)
        val cr2 = pCr.parse(c2, false, cr1)
        assertTrue(pCr.incrementalHits >= 1L)
        val hitsBeforeCr = pCr.incrementalHits
        val cr3 = pCr.parse(c3, true, cr2)
        assertEquals(hitsBeforeCr, pCr.incrementalHits)
        assertDocumentMatchesFresh("lf-then-cr", c3.length, MarkdownDocumentParser().parse(c3, true, null), cr3)
    }

    @Test fun edgeSyntaxAndSeededRandomChunksMatchFullParse() {
        val edgeDoc = """
            > outer quote
            >> nested quote
            lazy continuation line

            Col A | Col B
            --- | ---:
            1 | 2
            3 | 4

            <script>
            var a = 1;
            </script>

            <!-- html comment block -->

            <div>
            inline html block
            </div>

            Emoji pair 😀🚀 and CJK 中文段落。

            Closing paragraph for anchor.
        """.trimIndent()
        assertPrefixDifferential("edge-syntax", edgeDoc, step = 1)

        val rng = java.util.Random(20261213L)
        repeat(20) { seed ->
            val p = MarkdownDocumentParser()
            var prev: MarkdownDocument? = null
            var pos = 0
            while (pos < edgeDoc.length) {
                pos = (pos + 1 + rng.nextInt(19)).coerceAtMost(edgeDoc.length)
                val prefix = edgeDoc.substring(0, pos)
                val complete = pos == edgeDoc.length
                val inc = p.parse(prefix, complete, prev)
                val fresh = MarkdownDocumentParser().parse(prefix, complete, null)
                assertDocumentMatchesFresh("seeded-$seed", pos, fresh, inc)
                prev = inc
            }
        }
    }
}
