package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.STREAM_ANIM_INSTANT
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import com.galiais.agent.engine.STREAM_SPEED_BALANCED
import com.galiais.agent.engine.STREAM_SPEED_FAST
import com.galiais.agent.engine.STREAM_SPEED_GENTLE
import com.galiais.agent.engine.USER_RENDER_ALWAYS_PLAIN
import com.galiais.agent.engine.USER_RENDER_ALWAYS_RICH
import com.galiais.agent.engine.USER_RENDER_FOLLOW_EDITOR

/** 常规设置子页面：集中管理用户编辑器（纯文本 / 自动渲染）、消息渲染、工作区编辑与通用交互偏好。 */
@Composable
fun GeneralSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    var confirmReset by remember { mutableStateOf(false) }

    SubPageScaffold(title = "常规", onBack = onBack, snackbar = snackbar) {
        // 1. 用户编辑器与输入渲染
        SectionLabel("用户编辑器")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsToggleRow(
                    title = "启用纯文本编辑器",
                    subtitle = "关闭高亮、预览、工具栏与补全",
                    checked = settings.plainTextEditor,
                    onCheckedChange = app.settings::setPlainTextEditor,
                )

                Column(Modifier.fillMaxWidth()) {
                    AnimatedExpandable(expanded = !settings.plainTextEditor) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Hairline()
                            SettingsToggleRow(
                                title = "输入语法高亮",
                                subtitle = "高亮 Markdown、代码、公式与命令",
                                checked = settings.editorSyntaxHighlight,
                                onCheckedChange = app.settings::setEditorSyntaxHighlight,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "自动预览",
                                subtitle = "输入公式、图表或 Markdown 时预览",
                                checked = settings.editorAutoPreview,
                                onCheckedChange = app.settings::setEditorAutoPreview,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "显示快捷格式工具栏",
                                subtitle = "在输入框上方显示格式与全屏按钮",
                                checked = settings.editorFormatToolbar,
                                onCheckedChange = app.settings::setEditorFormatToolbar,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "括号与引号自动配对",
                                subtitle = "自动补全成对括号与引号",
                                checked = settings.editorAutoPair,
                                onCheckedChange = app.settings::setEditorAutoPair,
                            )
                            Hairline()
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("长文本切换为纯文本", style = MaterialTheme.typography.titleSmall, color = G.ink)
                                Text(
                                    "超过所选字数时暂关格式渲染",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                )
                                SegmentedPillBar(
                                    options = listOf(4000 to "4K 字", 8000 to "8K 字", 20000 to "20K 字", 0 to "不限制"),
                                    selected = settings.editorPlainFallbackThreshold,
                                    onSelect = app.settings::setEditorPlainFallbackThreshold,
                                )
                            }
                        }
                    }
                }

                Hairline()
                SettingsToggleRow(
                    title = "输入框使用等宽字体",
                    subtitle = "对齐代码缩进、JSON 与表格",
                    checked = settings.editorMonospace,
                    onCheckedChange = app.settings::setEditorMonospace,
                )
                Hairline()
                SettingsToggleRow(
                    title = "显示字数与 Token 估算",
                    subtitle = "在输入框右上角显示字符数与估算 Token",
                    checked = settings.showComposerWordCount,
                    onCheckedChange = app.settings::setShowComposerWordCount,
                )
                Hairline()
                SettingsToggleRow(
                    title = "Enter 直接发送",
                    subtitle = "Enter 发送，Shift+Enter 换行",
                    checked = settings.enterToSend,
                    onCheckedChange = app.settings::setEnterToSend,
                )
                Hairline()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("多环境与克隆切换方式", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    Text(
                        if (settings.workspaceUiMode == com.galiais.agent.engine.WORKSPACE_UI_MODE_SWITCHER) {
                            "顶部下拉切换当前环境，列表仅显示所选环境的会话"
                        } else {
                            "列表顶部以胶囊快速筛选克隆与发行版，支持随时切换查看全部"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    SegmentedPillBar(
                        options = listOf(
                            com.galiais.agent.engine.WORKSPACE_UI_MODE_PILLS to "筛选胶囊",
                            com.galiais.agent.engine.WORKSPACE_UI_MODE_SWITCHER to "全局切换器",
                        ),
                        selected = settings.workspaceUiMode,
                        onSelect = app.settings::setWorkspaceUiMode,
                    )
                }
                Hairline()
                SettingsToggleRow(
                    title = "保留未发送草稿",
                    subtitle = "切换会话或重启后恢复未发送内容",
                    checked = settings.keepUnsentDrafts,
                    onCheckedChange = app.settings::setKeepUnsentDrafts,
                )
            }
        }

        // 2. 消息与内容渲染
        SectionLabel("消息与内容渲染")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("用户消息渲染", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    Text(
                        when (settings.userMessageRenderMode) {
                            USER_RENDER_ALWAYS_RICH -> "始终渲染 Markdown、代码块与公式"
                            USER_RENDER_ALWAYS_PLAIN -> "始终以纯文本显示"
                            else -> if (settings.plainTextEditor) {
                                "跟随编辑器（当前：纯文本）"
                            } else {
                                "跟随编辑器（当前：自动渲染）"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    SegmentedPillBar(
                        options = listOf(
                            USER_RENDER_FOLLOW_EDITOR to "跟随编辑器",
                            USER_RENDER_ALWAYS_RICH to "始终渲染",
                            USER_RENDER_ALWAYS_PLAIN to "始终纯文本",
                        ),
                        selected = settings.userMessageRenderMode,
                        onSelect = app.settings::setUserMessageRenderMode,
                    )
                }
                Hairline()
                Column(Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = "助手回复富文本渲染",
                        subtitle = "渲染 Markdown、表格与代码块",
                        checked = settings.assistantRichRender,
                        onCheckedChange = app.settings::setAssistantRichRender,
                    )
                    AnimatedExpandable(expanded = settings.assistantRichRender) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Hairline()
                            SettingsToggleRow(
                                title = "对话内联可视化组件",
                                subtitle = "在对话中直接显示图表、网页与公式",
                                checked = settings.inlineVisualArtifacts,
                                onCheckedChange = app.settings::setInlineVisualArtifacts,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "自动渲染数学公式",
                                subtitle = "渲染 LaTeX 公式，讨论 Shell 变量时可关闭",
                                checked = settings.renderMathFormulas,
                                onCheckedChange = app.settings::setRenderMathFormulas,
                            )
                        }
                    }
                }
            }
        }

        // 3. 流式输出动效与流速
        SectionLabel("流式输出动效")
        CrispCard {
            val activeStreamOpt = remember(settings.streamAnimationStyle) {
                STREAM_ANIMATION_OPTIONS.firstOrNull { it.id == settings.streamAnimationStyle } ?: STREAM_ANIMATION_OPTIONS.first()
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("输出动画效果", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    Text(
                        activeStreamOpt.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }

                StreamingAnimationPreviewCard(
                    style = settings.streamAnimationStyle,
                    speed = settings.streamSpeed,
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    STREAM_ANIMATION_OPTIONS.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEach { opt ->
                                val selected = opt.id == settings.streamAnimationStyle
                                val cardShape = D.shape(11.dp)
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(cardShape)
                                        .clickable { app.settings.setStreamAnimationStyle(opt.id) },
                                    shape = cardShape,
                                    color = if (selected) {
                                        G.accentContainer.copy(alpha = if (G.dark) 0.42f else 0.72f)
                                    } else {
                                        G.surfaceSubtle.copy(alpha = if (G.dark) 0.45f else 0.62f)
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.25.dp else 0.75.dp,
                                        color = if (selected) G.accent else G.border,
                                    ),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                opt.title,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (selected) G.accent else G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (selected) {
                                                Icon(
                                                    GaliaisIcons.Check,
                                                    contentDescription = "已选中",
                                                    tint = G.accent,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            } else if (opt.id == STREAM_ANIM_SMOOTH_FADE) {
                                                Text(
                                                    "默认",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = G.inkSubtle,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                        Text(
                                            opt.subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selected) G.ink.copy(alpha = 0.78f) else G.inkMuted,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Column(Modifier.fillMaxWidth()) {
                    AnimatedExpandable(expanded = settings.streamAnimationStyle != STREAM_ANIM_INSTANT) {
                        Column(
                            modifier = Modifier.padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Hairline()
                            Spacer(Modifier.height(2.dp))
                            Text("文字显示速度", style = MaterialTheme.typography.titleSmall, color = G.ink)
                            Text(
                                when (settings.streamSpeed) {
                                    STREAM_SPEED_GENTLE -> "逐步显示，方便跟读。"
                                    STREAM_SPEED_FAST -> "加快显示新收到的文字。"
                                    else -> "随输出量调整显示速度。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                            SegmentedPillBar(
                                options = listOf(
                                    STREAM_SPEED_GENTLE to "舒缓",
                                    STREAM_SPEED_BALANCED to "均衡",
                                    STREAM_SPEED_FAST to "迅捷",
                                ),
                                selected = settings.streamSpeed,
                                onSelect = app.settings::setStreamSpeed,
                            )
                        }
                    }
                }
                Hairline()
                SettingsToggleRow(
                    title = "流式输出微触觉",
                    subtitle = "流式逐字揭示时叠加极轻线性马达刻度反馈（默认关闭）",
                    checked = settings.streamingHaptics,
                    onCheckedChange = app.settings::setStreamingHaptics,
                )
            }
        }

        // 4. 文件编辑器与对话显示
        SectionLabel("文件编辑器与对话体验")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsToggleRow(
                    title = "工作区文件自动换行",
                    subtitle = "预览与编辑代码时自动折行",
                    checked = settings.fileEditorWordWrap,
                    onCheckedChange = app.settings::setFileEditorWordWrap,
                )
                Hairline()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("编辑器缩进宽度", style = MaterialTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf(2 to "2 空格", 4 to "4 空格", 0 to "Tab"),
                        selected = settings.editorTabSize,
                        onSelect = app.settings::setEditorTabSize,
                    )
                }
                Hairline()
                SettingsToggleRow(
                    title = "提问置顶流式阅读",
                    subtitle = "发消息后将问题置顶、下方留白随回复自然收缩，避免流式追字疲劳",
                    checked = settings.anchorTopStreaming,
                    onCheckedChange = app.settings::setAnchorTopStreaming,
                )
                Hairline()
                SettingsToggleRow(
                    title = "自动跟随新消息",
                    subtitle = "接近底部时自动滚动到最新内容",
                    checked = settings.autoScroll,
                    onCheckedChange = app.settings::setAutoScroll,
                )
                Hairline()
                SettingsToggleRow(
                    title = "顶/底栏渐进磨砂边缘",
                    subtitle = "Android 13+ 启用 GPU 毛玻璃边缘溶出，低版本自动使用柔光渐变",
                    checked = settings.progressiveGlassChrome,
                    onCheckedChange = app.settings::setProgressiveGlassChrome,
                )
                Hairline()
                SettingsToggleRow(
                    title = "审批与提问轻提示音",
                    subtitle = "等待确认操作或回答提问时播放轻柔提示音（遵循系统静音模式）",
                    checked = settings.approvalSoundEnabled,
                    onCheckedChange = app.settings::setApprovalSoundEnabled,
                )
                Hairline()
                SettingsToggleRow(
                    title = "默认展开执行过程",
                    subtitle = "完成后默认展开过程与思维链",
                    checked = settings.expandThinking,
                    onCheckedChange = app.settings::setExpandThinking,
                )
                Hairline()
                SettingsToggleRow(
                    title = "显示上下文用量环",
                    subtitle = "底栏显示上下文占用进度环",
                    checked = settings.showTokenUsage,
                    onCheckedChange = app.settings::setShowTokenUsage,
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            SecondaryPillButton("恢复默认设置", onClick = { confirmReset = true })
        }
        Spacer(Modifier.height(16.dp))
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "恢复默认设置？",
            message = "将重置编辑、渲染与交互偏好，不影响服务商与工作区数据。",
            confirmText = "确认恢复",
            danger = true,
            onConfirm = {
                confirmReset = false
                app.settings.resetGeneralSettings()
                app.conversations.notify("已恢复常规默认设置")
            },
            onDismiss = { confirmReset = false },
        )
    }
}
