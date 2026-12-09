package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSnapshotCache
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.AccentKind
import com.galiais.agent.ui.AdaptiveStreamSmoother
import com.galiais.agent.ui.AnalyticalShadowShaders
import com.galiais.agent.ui.ChatAnchorSpacerMath
import com.galiais.agent.ui.ChatHistoryPullMath
import com.galiais.agent.ui.CodePalettes
import com.galiais.agent.ui.GaliaisMotion
import com.galiais.agent.ui.MarkdownGuards
import com.galiais.agent.ui.MathNode
import com.galiais.agent.ui.MathTexParser
import com.galiais.agent.ui.NativeSvgSupport
import com.galiais.agent.ui.ProgressiveBlurShaders
import com.galiais.agent.ui.StreamSmoothingConfig
import com.galiais.agent.ui.StreamingMarkdownSplitMemo
import com.galiais.agent.ui.SyntaxHighlight
import com.galiais.agent.ui.computeStreamingRevealDelta
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.safeCharBoundary
import com.galiais.agent.ui.splitMarkdownVirtualChunksIndexed
import com.galiais.agent.ui.splitStreamingMarkdownBlocks
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对标 ChatGPT / Claude 旗舰体验升级（P0 / P1 / P2）全套纯逻辑单元测试：
 * 覆盖提问置顶动态留白计算、Markdown 解析防爆熔断与流式块记忆器、原生 SVG 静态判定、
 * 原生 LaTeX AST 排版解析以及 AGSL 渐进模糊着色器源码契约。
 */
class FlagshipUxBenchmarkTest {

    @Test
    fun anchorSpacerShrinksOneToOneAndClampsAtMinTail() {
        assertEquals(800, ChatAnchorSpacerMath.computeSpacerHeightPx(viewportContentHeightPx = 1000, anchoredTurnHeightPx = 200))
        assertEquals(350, ChatAnchorSpacerMath.computeSpacerHeightPx(viewportContentHeightPx = 1000, anchoredTurnHeightPx = 650))
        assertEquals(
            ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX,
            ChatAnchorSpacerMath.computeSpacerHeightPx(viewportContentHeightPx = 1000, anchoredTurnHeightPx = 1000),
        )
        assertEquals(
            ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX,
            ChatAnchorSpacerMath.computeSpacerHeightPx(viewportContentHeightPx = 1000, anchoredTurnHeightPx = 1480),
        )
        assertEquals(
            ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX,
            ChatAnchorSpacerMath.computeSpacerHeightPx(viewportContentHeightPx = 0, anchoredTurnHeightPx = 200),
        )
    }

    @Test
    fun markdownNestingGuardFlattensExcessiveQuotesWhilePreservingFences() {
        val deepQuote = "> ".repeat(28) + "核心正文内容"
        val fencedDeep = "```md\n" + "> ".repeat(24) + "代码内原样保留\n```"
        val sanitized = MarkdownGuards.sanitizeMarkdownNesting("$deepQuote\n\n$fencedDeep")
        val firstLine = sanitized.lineSequence().first()
        val quoteCount = firstLine.count { it == '>' }
        assertEquals(MarkdownGuards.MAX_NESTING_DEPTH, quoteCount)
        assertTrue(firstLine.endsWith("核心正文内容"))
        assertTrue("围栏代码块内的深度引用必须原样保留", sanitized.contains("> ".repeat(24) + "代码内原样保留"))
    }

    @Test
    fun markdownTableHealthCircuitBreakersTriggerOnPathologicalTables() {
        assertEquals(
            MarkdownGuards.TableHealthVerdict.OK,
            MarkdownGuards.evaluateTableHealth(rowCount = 12, totalCells = 48, emptyCells = 4),
        )
        assertEquals(
            MarkdownGuards.TableHealthVerdict.TOO_MANY_ROWS,
            MarkdownGuards.evaluateTableHealth(rowCount = 140, totalCells = 280, emptyCells = 0),
        )
        assertEquals(
            MarkdownGuards.TableHealthVerdict.TOO_MANY_CELLS,
            MarkdownGuards.evaluateTableHealth(rowCount = 60, totalCells = 600, emptyCells = 0),
        )
        assertEquals(
            MarkdownGuards.TableHealthVerdict.TOO_MANY_EMPTY_CELLS,
            MarkdownGuards.evaluateTableHealth(rowCount = 50, totalCells = 300, emptyCells = 200),
        )
    }

    @Test
    fun streamingMarkdownSplitMemoPreservesFrozenBlocksOnMonotonicAppend() {
        val memo = StreamingMarkdownSplitMemo()
        val p1 = "# 第一章\n\n" + "这是第一段足够长的流式说明文字，用于验证块级冻结与增量跳过扫描逻辑。".repeat(14)
        val p2 = "这是第二段足够长的流式正文内容，完成后应当冻结并追加到前缀块列表。".repeat(14)
        val s1 = "$p1\n\n第二段起头"
        val r1 = memo.split(s1)
        assertEquals(1, r1.frozenBlocks.size)
        assertEquals(p1, r1.frozenBlocks[0])
        assertEquals("第二段起头", r1.liveTail)

        val s2 = "$p1\n\n$p2\n\n第三段仍在流式输出"
        val r2 = memo.split(s2)
        assertEquals(2, r2.frozenBlocks.size)
        assertEquals(p1, r2.frozenBlocks[0])
        assertEquals(p2, r2.frozenBlocks[1])
        assertEquals("第三段仍在流式输出", r2.liveTail)

        // 幂等重入
        val r2Again = memo.split(s2)
        assertEquals(r2, r2Again)
    }

    @Test
    fun nativeSvgSupportAcceptsStaticAndRejectsDynamicScripts() {
        val cleanSvg = """<svg viewBox="0 0 120 60" xmlns="http://www.w3.org/2000/svg"><rect width="120" height="60" rx="8" fill="#4f46e5"/></svg>"""
        assertTrue(NativeSvgSupport.canRenderNatively(cleanSvg))

        val scriptSvg = """<svg viewBox="0 0 100 100"><script>alert(1)</script><circle cx="50" cy="50" r="40"/></svg>"""
        assertFalse(NativeSvgSupport.canRenderNatively(scriptSvg))

        val foreignObjSvg = """<svg viewBox="0 0 100 100"><foreignObject width="100" height="100"><div>hi</div></foreignObject></svg>"""
        assertFalse(NativeSvgSupport.canRenderNatively(foreignObjSvg))

        val onclickSvg = """<svg viewBox="0 0 100 100"><rect onclick="go()" width="10" height="10"/></svg>"""
        assertFalse(NativeSvgSupport.canRenderNatively(onclickSvg))
    }

    @Test
    fun mathTexParserParsesFractionsSqrtBigOpsMatricesAndAccents() {
        val quadratic = MathTexParser.parse("""x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}""")
        assertTrue(quadratic is MathNode.Row)
        val row = quadratic as MathNode.Row
        val frac = row.items.filterIsInstance<MathNode.Fraction>().firstOrNull()
        assertNotNull("应解析出堆叠分式节点", frac)
        val numRow = frac!!.numerator as MathNode.Row
        assertTrue("分子中应包含根号节点", numRow.items.any { it is MathNode.Sqrt })

        val sumExpr = MathTexParser.parse("""\sum_{i=1}^{n} \hat{x}_i^2""")
        val sumRow = sumExpr as MathNode.Row
        val bigOp = sumRow.items.first() as MathNode.BigOp
        assertEquals("∑", bigOp.symbol)
        assertNotNull(bigOp.lower)
        assertNotNull(bigOp.upper)
        val scriptedHat = sumRow.items[1] as MathNode.Script
        assertTrue(scriptedHat.base is MathNode.Accent)
        assertEquals(AccentKind.HAT, (scriptedHat.base as MathNode.Accent).kind)

        val mat = MathTexParser.parse("""\begin{pmatrix} 1 & 0 \\ 0 & 1 \end{pmatrix}""")
        assertTrue(mat is MathNode.Matrix)
        val m = mat as MathNode.Matrix
        assertEquals("(", m.leftDelim)
        assertEquals(")", m.rightDelim)
        assertEquals(2, m.rows.size)
        assertEquals(2, m.rows[0].size)
    }

    @Test
    fun progressiveBlurAgslShadersUseFloatPrecisionAndRequiredUniforms() {
        assertTrue(ProgressiveBlurShaders.HORIZONTAL_AGSL.contains("uniform shader content;"))
        assertTrue(ProgressiveBlurShaders.HORIZONTAL_AGSL.contains("float4 acc"))
        assertTrue(ProgressiveBlurShaders.HORIZONTAL_AGSL.contains("float wL = gaussian"))
        assertTrue(ProgressiveBlurShaders.VERTICAL_TINT_AGSL.contains("uniform float4 tintColor;"))
        assertTrue(ProgressiveBlurShaders.VERTICAL_TINT_AGSL.contains("uniform float grainStrength;"))
        assertTrue(ProgressiveBlurShaders.VERTICAL_TINT_AGSL.contains("1.0 - clamp(blurred.a, 0.0, 1.0)"))
        assertTrue(AnalyticalShadowShaders.OUTER_SHADOW_AGSL.contains("fastErf"))
        assertTrue(AnalyticalShadowShaders.OUTER_SHADOW_AGSL.contains("sdRoundBox"))
        assertTrue(AnalyticalShadowShaders.OUTER_SHADOW_AGSL.contains("hardMask"))
    }

    @Test
    fun anchorHeadroomCapsTallPromptAtTwentyPercentViewport() {
        assertEquals(120, ChatAnchorSpacerMath.computeMaxAnchorHeadroomPx(anchorItemHeightPx = 120, viewportContentHeightPx = 1000))
        assertEquals(0, ChatAnchorSpacerMath.computeAnchorScrollOffsetPx(anchorItemHeightPx = 120, viewportContentHeightPx = 1000))
        assertEquals(200, ChatAnchorSpacerMath.computeMaxAnchorHeadroomPx(anchorItemHeightPx = 640, viewportContentHeightPx = 1000))
        assertEquals(440, ChatAnchorSpacerMath.computeAnchorScrollOffsetPx(anchorItemHeightPx = 640, viewportContentHeightPx = 1000))
    }

    @Test
    fun adaptiveStreamSmootherPrevents120HzDoubleSpeedAndEasesBurstVelocity() {
        val smoother = AdaptiveStreamSmoother(StreamSmoothingConfig.BALANCED)
        // 120Hz 下 dt=8.33ms，80 chars/s 应累积小数而非每帧强制输出 1 字符（120 chars/s）
        var emittedIn12Frames = 0
        repeat(12) {
            emittedIn12Frames += smoother.nextStep(
                backlog = 10,
                dtMs = 8.33f,
                config = StreamSmoothingConfig.BALANCED,
                style = STREAM_ANIM_SMOOTH_FADE,
                nextChar = 'a',
            )
        }
        assertTrue("100ms 内 80cps 释放字符数应在 7..10 之间，实际=$emittedIn12Frames", emittedIn12Frames in 7..10)

        val rateBeforeBurst = smoother.currentRate
        smoother.nextStep(backlog = 400, dtMs = 16f, config = StreamSmoothingConfig.BALANCED, style = STREAM_ANIM_SMOOTH_FADE, nextChar = 'a')
        val rateAfter1Tick = smoother.currentRate
        assertTrue("突发大积压应平滑加速而非瞬时跳至上限", rateAfter1Tick > rateBeforeBurst && rateAfter1Tick < StreamSmoothingConfig.BALANCED.maxCharsPerSecond)
    }

    @Test
    fun safeCharBoundaryNeverSplitsZwjEmojiOrCombiningMarks() {
        val family = "Hi👨‍👩‍👧‍👦!"
        val familyStart = 2
        val familyEnd = family.length - 1
        assertEquals(familyEnd, safeCharBoundary(family, familyStart + 1))
        assertEquals(familyEnd, safeCharBoundary(family, familyStart + 4))

        val combining = "cafe\u0301."
        assertEquals(5, safeCharBoundary(combining, 4))
    }

    @Test
    fun popupMenuStackScaleMatchesChatGptDepthFormula() {
        assertEquals(1.0f, GaliaisMotion.popupMenuStackScale(0), 1e-4f)
        assertEquals(0.97f, GaliaisMotion.popupMenuStackScale(1), 1e-4f)
        assertEquals(0.91f, GaliaisMotion.popupMenuStackScale(3), 1e-4f)
        assertEquals(0.80f, GaliaisMotion.popupMenuStackScale(12), 1e-4f)
    }

    @Test
    fun conversationSnapshotCacheChunksRoundTripsAndDeduplicatesByFingerprint() {
        val tempDir = Files.createTempDirectory("solbraid-snap-test").toFile()
        try {
            val cache = ConversationSnapshotCache(rootDir = tempDir, chunkSizeBytes = 256)
            val key = ConversationKey(EngineKind.CLAUDE, "conv-snap-1")
            val longBody = "这是一段用于触发多分块 BLOB 落库校验的长文本内容。".repeat(30)
            val items = listOf(
                TimelineItem.UserMessage(id = "u1", text = "分析架构", imageCount = 1, turnId = "t1"),
                TimelineItem.Reasoning(id = "r1", text = "先检查模块依赖", streaming = true),
                TimelineItem.CommandRun(id = "c1", command = "ls -la", cwd = "/tmp", output = "ok", exitCode = 0, status = ItemStatus.COMPLETED),
                TimelineItem.FileEdit(id = "e1", changes = listOf(FileDiff("a.kt", "modify", "+val x = 1")), status = ItemStatus.COMPLETED),
                TimelineItem.AgentMessage(id = "a1", text = longBody, streaming = false, phase = "final_answer"),
            )
            val state = ConversationState(
                summary = ConversationSummary(key, "测试快照", "", "/tmp", 1000L),
                items = items,
                running = false,
                loaded = true,
                model = "claude-sonnet-4-6",
            )
            assertTrue("首次写入应落盘成功", cache.save(key, state))
            assertFalse("指纹未变时二次写入应跳过磁盘 IO", cache.save(key, state))

            // 验证确实按 256B 切出了多个 chunk-*.bin 文件
            val chunkFiles = tempDir.walkTopDown().filter { it.isFile && it.name.startsWith("chunk-") && it.name.endsWith(".bin") }.toList()
            assertTrue("应切分为多个定长分块文件，实际=${chunkFiles.size}", chunkFiles.size >= 3)

            val loaded = cache.load(key)
            assertNotNull(loaded)
            assertEquals("claude-sonnet-4-6", loaded!!.model)
            assertEquals(items.size, loaded.items.size)
            assertEquals(longBody, (loaded.items.last() as TimelineItem.AgentMessage).text)
            assertFalse("恢复的快照绝不保留未结束 streaming 态", (loaded.items[1] as TimelineItem.Reasoning).streaming)

            cache.delete(key)
            assertEquals(null, cache.load(key))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syntaxHighlightStateMachineHandlesNestedCommentsTemplatesMarkupYamlSqlAndDiff() {
        val pal = CodePalettes.githubDark
        // Kotlin 嵌套块注释 + 字符串模板插值
        val ktCode = "/* outer /* inner */ still comment */\nval msg = \"hi \${user.name}!\""
        val ktStyled = SyntaxHighlight.highlight(ktCode, "kotlin", pal)
        assertTrue(
            "嵌套块注释应当完整覆盖到最外层闭合符",
            ktStyled.spanStyles.any { it.item.color == pal.comment && it.start == 0 && it.end == "/* outer /* inner */ still comment */".length },
        )
        assertTrue(
            "模板字符串插值分隔符应当高亮",
            ktStyled.spanStyles.any { it.item.color == pal.keyword && ktCode.substring(it.start, it.end) == "\${" },
        )

        // Python 三引号多行字符串
        val pyCode = "doc = \"\"\"line1\nline2\"\"\"\ndef run(): pass"
        val pyStyled = SyntaxHighlight.highlight(pyCode, "python", pal)
        assertTrue(
            "三引号多行字符串应完整着色为 string",
            pyStyled.spanStyles.any { it.item.color == pal.string && pyCode.substring(it.start, it.end) == "\"\"\"line1\nline2\"\"\"" },
        )

        // XML 注释与标签/属性
        val xmlCode = "<!-- header --><div class=\"card\">ok</div>"
        val xmlStyled = SyntaxHighlight.highlight(xmlCode, "html", pal)
        assertTrue(xmlStyled.spanStyles.any { it.item.color == pal.comment && it.start == 0 && it.end == "<!-- header -->".length })
        assertTrue(xmlStyled.spanStyles.any { it.item.color == pal.key && xmlCode.substring(it.start, it.end) == "class" })

        // YAML 行首键名
        val yamlCode = "server:\n  - host: localhost\n"
        val yamlStyled = SyntaxHighlight.highlight(yamlCode, "yaml", pal)
        assertTrue(yamlStyled.spanStyles.any { it.item.color == pal.key && yamlCode.substring(it.start, it.end) == "server" })
        assertTrue(yamlStyled.spanStyles.any { it.item.color == pal.key && yamlCode.substring(it.start, it.end) == "host" })

        // SQL 小写关键字
        val sqlCode = "select id from users where id = 1 -- note"
        val sqlStyled = SyntaxHighlight.highlight(sqlCode, "sql", pal)
        assertTrue(sqlStyled.spanStyles.any { it.item.color == pal.keyword && sqlCode.substring(it.start, it.end) == "select" })
        assertTrue(sqlStyled.spanStyles.any { it.item.color == pal.comment && sqlCode.substring(it.start, it.end) == "-- note" })

        // Diff 模式
        val diffCode = "@@ -1,2 +1,2 @@\n-old\n+new"
        val diffStyled = SyntaxHighlight.highlight(diffCode, "diff", pal)
        assertTrue(diffStyled.spanStyles.any { it.item.color == pal.function && diffCode.substring(it.start, it.end).startsWith("@@") })
        assertTrue(diffStyled.spanStyles.any { it.item.color == pal.keyword && diffCode.substring(it.start, it.end) == "-old" })
        assertTrue(diffStyled.spanStyles.any { it.item.color == pal.string && diffCode.substring(it.start, it.end) == "+new" })

        // 畸形未闭合输入（防回溯退化）
        val malformed = "/* /* unclosed \"\"\" ${'$'}{unclosed <!--"
        val safeStyled = SyntaxHighlight.highlight(malformed, "kotlin", pal)
        assertEquals(malformed.length, safeStyled.length)
    }

    @Test
    fun mathTexParserSupportsBoxedCancelOversetUndersetSubstackAndNegation() {
        val boxed = MathTexParser.parse("""\boxed{E = mc^2}""")
        assertTrue(boxed is MathNode.Boxed)

        val canceled = MathTexParser.parse("""\cancel{x}""")
        assertTrue(canceled is MathNode.Accent && canceled.kind == AccentKind.CANCEL)

        val stacked = MathTexParser.parse("""\overset{\text{def}}{=} + \underset{x \to 0}{\lim}""")
        val row = stacked as MathNode.Row
        assertTrue(row.items.any { it is MathNode.Stacked && it.over != null })
        assertTrue(row.items.any { it is MathNode.Stacked && it.under != null })

        val sub = MathTexParser.parse("""\sum_{\substack{i=1 \\ i \not= j}}^{n} a_i""")
        val subRow = sub as MathNode.Row
        val bigOp = subRow.items.first() as MathNode.BigOp
        assertTrue(bigOp.lower is MathNode.Matrix)
        assertEquals(2, (bigOp.lower as MathNode.Matrix).rows.size)

        val notIn = MathTexParser.parse("""x \not\in \mathbb{R}""")
        val notInRow = notIn as MathNode.Row
        assertTrue(notInRow.items.any { it is MathNode.TextAtom && it.text == "∉" })
    }

    @Test
    fun editorialSerifTypographyAndStreamingHapticsDefaultsAreValid() {
        val cfg = ThemeConfig(typographyStyle = "serif_editorial").sanitized()
        assertEquals("serif_editorial", cfg.typographyStyle)
        assertEquals("serif_editorial", designOf(cfg, dark = false).typographyStyle)
        assertFalse("流式输出微触觉默认应关闭，由用户按需开启", SettingsState().streamingHaptics)
    }

    @Test
    fun streamingRevealDeltaOnlyFadesNewTailAndNeverReplaysWholeBlock() {
        // 常规单调追加：仅淡入新增尾字
        assertEquals(5 until 9, computeStreamingRevealDelta("Hello", "Hello wor", streaming = true))
        // 新段起头短字：允许首字淡入
        assertEquals(0 until 4, computeStreamingRevealDelta("", "你好世界", streaming = true))
        // 切块冻结/回收导致长段落整体挂载：绝不整段重淡入
        val longTail = "这是一段在切块冻结前就已经显示出来的较长正文段落，不能整段闪白重播。"
        assertEquals(null, computeStreamingRevealDelta("", longTail, streaming = true))
        assertEquals(null, computeStreamingRevealDelta("旧前缀完全不同的另一段文字内容", longTail, streaming = true))
        // 非流式或文本未变：不产生淡入区间
        assertEquals(null, computeStreamingRevealDelta("Hello", "Hello world", streaming = false))
        assertEquals(null, computeStreamingRevealDelta("Hello", "Hello", streaming = true))
    }

    @Test
    fun mathMatrixPreservesSingleColumnCompoundLastRow() {
        val singleFrac = MathTexParser.parse("""\begin{pmatrix}\frac{1}{2}\end{pmatrix}""")
        val mat1 = (singleFrac as? MathNode.Row)?.items?.firstOrNull() as? MathNode.Matrix
            ?: singleFrac as MathNode.Matrix
        assertEquals("单列分式矩阵唯一行不能被误删", 1, mat1.rows.size)
        assertTrue(mat1.rows[0][0] is MathNode.Fraction || (mat1.rows[0][0] as? MathNode.Row)?.items?.any { it is MathNode.Fraction } == true)

        val colVec = MathTexParser.parse("""\begin{pmatrix} a \\ x^2 \end{pmatrix}""")
        val mat2 = (colVec as? MathNode.Row)?.items?.firstOrNull() as? MathNode.Matrix
            ?: colVec as MathNode.Matrix
        assertEquals("单列矩阵复合末行 x^2 不能丢失", 2, mat2.rows.size)
    }

    @Test
    fun snapshotCacheDetectsSameLengthDiffAndMiddleTextMutations() {
        val tempDir = Files.createTempDirectory("solbraid-snap-fp-test").toFile()
        try {
            val cache = ConversationSnapshotCache(rootDir = tempDir, chunkSizeBytes = 512)
            val key = ConversationKey(EngineKind.CODEX, "fp-conv-1")
            val middleTextA = "A".repeat(120) + "OLD_CONTENT_IN_MIDDLE" + "B".repeat(120)
            val middleTextB = "A".repeat(120) + "NEW_CONTENT_IN_MIDDLE" + "B".repeat(120)
            val state1 = ConversationState(
                summary = ConversationSummary(key, "测试", "", "/tmp", 1L),
                loaded = true,
                running = false,
                model = "gpt-6-astra",
                items = listOf(
                    TimelineItem.AgentMessage("m1", middleTextA, streaming = false),
                    TimelineItem.FileEdit("f1", listOf(FileDiff("a.kt", "modify", "+val x = 1\n")), ItemStatus.COMPLETED),
                ),
            )
            assertTrue(cache.save(key, state1))
            assertFalse("完全未变更应跳过写盘", cache.save(key, state1))

            // 同长度 FileEdit diff 替换必须命中更新
            val stateDiffChanged = state1.copy(
                items = listOf(
                    TimelineItem.AgentMessage("m1", middleTextA, streaming = false),
                    TimelineItem.FileEdit("f1", listOf(FileDiff("a.kt", "modify", "+val y = 2\n")), ItemStatus.COMPLETED),
                ),
            )
            assertTrue("同长度 FileEdit diff 变更必须重新落盘", cache.save(key, stateDiffChanged))

            // 长文本中段（头 32 / 中 32 / 尾 32 之外）变更也必须命中更新
            val stateMidChanged = stateDiffChanged.copy(
                items = listOf(
                    TimelineItem.AgentMessage("m1", middleTextB, streaming = false),
                    TimelineItem.FileEdit("f1", listOf(FileDiff("a.kt", "modify", "+val y = 2\n")), ItemStatus.COMPLETED),
                ),
            )
            assertTrue("长文本任意位置变更必须重新落盘", cache.save(key, stateMidChanged))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun unifiedMarkdownSplitterProtectsFourBacktickFencesIndentedListsAndRevealBoundary() {
        // 1. 四反引号围栏内部嵌套三反引号示例，绝不提前退出围栏切块
        val nestedFenceDoc = buildString {
            append("````markdown\n")
            append("示例开始：\n\n")
            append("```kotlin\n")
            append("fun demo() = println(\"hello\")\n")
            append("```\n\n")
            append("内层说明段落：".repeat(60)).append("\n\n")
            append("仍在外层四反引号围栏内部的正文段落。\n")
            append("````\n")
        }
        val streamSplit = splitStreamingMarkdownBlocks(nestedFenceDoc, targetFrozenBlockChars = 120)
        assertTrue("四反引号围栏内部不能被误切分", streamSplit.frozenBlocks.isEmpty())
        val virtualNested = splitMarkdownVirtualChunksIndexed(nestedFenceDoc, targetChunkChars = 120)
        assertEquals("虚拟分块同样不能切坏四反引号围栏", 1, virtualNested.size)

        // 2. 列表项后空行接 4 空格缩进续段绝不能切开（否则续段会被单独解析成代码块）
        val listWithContinuation = buildString {
            append("1. 第一项列表正文：").append("详细说明内容。".repeat(35)).append("\n\n")
            append("    这是属于第一项的缩进续段，不能被切分到独立块中。\n\n")
            append("2. 第二项列表正文：").append("更多详细说明。".repeat(35)).append("\n")
        }
        val listSplit = splitStreamingMarkdownBlocks(listWithContinuation, targetFrozenBlockChars = 120)
        assertTrue("缩进续行与连续有序列表不能被拆断", listSplit.frozenBlocks.isEmpty())

        // 3. maxFreezeOffset 门控：未揭示区域绝不提前静态分块
        val para1 = "第一段已完成正文内容。".repeat(40)
        val para2 = "第二段流式尚未揭示完全的正文内容。".repeat(40)
        val para3 = "第三段后续正文内容。".repeat(40)
        val full = "$para1\n\n$para2\n\n$para3"
        val unrevealedChunks = splitMarkdownVirtualChunksIndexed(full, targetChunkChars = 300, maxFreezeOffset = 100)
        assertEquals("已揭示偏移未越过首个块边界时只能保留单一活跃块", 1, unrevealedChunks.size)
        val revealedChunks = splitMarkdownVirtualChunksIndexed(full, targetChunkChars = 300, maxFreezeOffset = full.length)
        assertTrue("揭示越过边界后可正常虚拟化分块", revealedChunks.size >= 2)

        // 4. 流式代码高亮关闭缓存时不污染静态 LRU
        val uniqueStreamSnippet = "val streamOnlyUniqueMarker_${System.nanoTime()} = 42"
        SyntaxHighlight.highlight(uniqueStreamSnippet, "kotlin", CodePalettes.githubDark, cacheResult = false)
        assertNull("流式中间版本不应写入静态 LRU 缓存", SyntaxHighlight.peekCached(uniqueStreamSnippet, "kotlin", CodePalettes.githubDark))
    }

    @Test
    fun historyPullMathMaintainsMonotonicDampingInverseAndPrefetchBounds() {
        val maxPx = 264f
        assertEquals(0f, ChatHistoryPullMath.dampedPullPx(0f, maxPx), 1e-4f)
        assertEquals(0f, ChatHistoryPullMath.dampedPullPx(-10f, maxPx), 1e-4f)
        val p1 = ChatHistoryPullMath.dampedPullPx(60f, maxPx)
        val p2 = ChatHistoryPullMath.dampedPullPx(180f, maxPx)
        val p3 = ChatHistoryPullMath.dampedPullPx(1000f, maxPx)
        assertTrue("阻尼曲线应严格单调递增且受限于 maxPx", p1 > 0f && p2 > p1 && p3 > p2 && p3 < maxPx)

        // 中途反算初值可无跳变还原原始拉动距离
        val recovered = ChatHistoryPullMath.inverseDampedPullPx(p2, maxPx)
        assertEquals(180f, recovered, 0.25f)
        assertEquals(p2, ChatHistoryPullMath.dampedPullPx(recovered, maxPx), 0.1f)

        // 预加载阈值动态放宽且上下界可控
        assertEquals(-1, ChatHistoryPullMath.prefetchTriggerIndex(0))
        assertEquals(6, ChatHistoryPullMath.prefetchTriggerIndex(12))
        assertEquals(9, ChatHistoryPullMath.prefetchTriggerIndex(36))
        assertEquals(14, ChatHistoryPullMath.prefetchTriggerIndex(120))

        // 同步露头滚距满足最小露头与单调叠加
        assertEquals(64f, ChatHistoryPullMath.computePeekScrollPx(0f, 42f, 64f), 1e-4f)
        assertEquals(90f, ChatHistoryPullMath.computePeekScrollPx(48f, 42f, 64f), 1e-4f)
    }
}
