package com.galiais.agent.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_AGENT_NETWORK_RETRIES = 10

internal val AGENT_NETWORK_RETRY_DELAYS_MS: LongArray = longArrayOf(
    2_000L, 4_000L, 7_000L, 10_000L, 15_000L,
    22_000L, 30_000L, 40_000L, 50_000L, 60_000L,
)

internal const val NETWORK_CONTINUATION_PROMPT =
    "上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。"

internal const val PAUSE_RESUME_CONTINUATION_PROMPT =
    "任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的内容。"

private val WHITESPACE_COLLAPSE_RE = Regex("\\s+")

/** 判断某条用户消息是否属于断连自动续跑或暂停恢复下发的内部合成提示词（不应在聊天时间线中渲染为真实用户气泡）。 */
internal fun isSyntheticNetworkContinuationPrompt(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.startsWith("上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求") ||
        s.startsWith("上一轮请求在流式传输或生成大工具调用时连接中断") ||
        s.startsWith("任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求")
}

private fun isCommittedTurnBoundaryItem(item: TimelineItem): Boolean =
    item is TimelineItem.CommandRun ||
        item is TimelineItem.FileEdit ||
        item is TimelineItem.ToolCall ||
        item is TimelineItem.Delegation ||
        item is TimelineItem.Plan ||
        item is TimelineItem.InteractionReceipt

/**
 * 当单步流式请求因断连/EOF 触发内部重试或外层重连时，回滚当前未提交步骤（即最后一个已落地工具/计划卡之后）
 * 产生的全部思考块与半截回复文本，保留前序已落地工具步骤的思考与输出，杜绝多次重试叠加成重复推理墙和重复回复。
 *
 * [uncommittedItemIds] 用于显式标出尚未真正提交/执行的流式条目（如 Claude 流式 `tool_use` 占位卡或
 * Codex 尚未收到 `item/completed` 的流式条目）：这些条目既不会充当已提交边界，也会随回滚一并移除。
 */
internal fun discardUncommittedTurnStepItems(
    items: List<TimelineItem>,
    discardThought: Boolean = true,
    discardMessage: Boolean = true,
    uncommittedItemIds: Set<String> = emptySet(),
): List<TimelineItem> {
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
    if (lastUserIdx < 0 || lastUserIdx >= items.lastIndex) return items
    val lastCommittedIdx = items.withIndex().indexOfLast { (idx, item) ->
        idx > lastUserIdx &&
            isCommittedTurnBoundaryItem(item) &&
            item.id !in uncommittedItemIds
    }.coerceAtLeast(lastUserIdx)
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx <= lastUserIdx) {
            out += item
            continue
        }
        if (item.id in uncommittedItemIds) {
            changed = true
            continue
        }
        if (idx <= lastCommittedIdx) {
            out += item
            continue
        }
        val drop = when (item) {
            is TimelineItem.Reasoning -> discardThought
            is TimelineItem.AgentMessage -> discardMessage
            else -> false
        }
        if (drop) {
            changed = true
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/**
 * 对回合内已完结的推理块与助手回复执行幂等去重：
 * 1) 过滤文本完全相同的重复 Reasoning 块；
 * 2) 同一步骤（中间无已落地工具/计划卡）内，若截断前缀思考被更完整的重试思考包含（前缀长度 >= 24），保留完整版本并移除残缺前缀；
 * 3) 助手回复仅按消息 ID 合并重放，不裁剪不同消息中的重复文本。
 *
 * [allTurns]=false 时仅处理最后一个真实用户回合（适合流式热路径）；[allTurns]=true 时逐轮清洗整页历史。
 */
internal fun deduplicateTurnReasoningAndReplies(
    items: List<TimelineItem>,
    allTurns: Boolean = false,
): List<TimelineItem> {
    if (items.size <= 1) return items
    if (!allTurns) {
        val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
        if (lastUserIdx < 0 || lastUserIdx >= items.lastIndex) return items
        val tail = items.subList(lastUserIdx + 1, items.size)
        val dedupedTail = deduplicateTurnSlice(tail)
        if (dedupedTail === tail) return items
        val out = ArrayList<TimelineItem>(lastUserIdx + 1 + dedupedTail.size)
        for (i in 0..lastUserIdx) out += items[i]
        out.addAll(dedupedTail)
        return out
    }
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    var segmentStart = 0
    for (i in items.indices) {
        if (items[i] is TimelineItem.UserMessage) {
            if (i > segmentStart) {
                val seg = items.subList(segmentStart, i)
                val deduped = deduplicateTurnSlice(seg)
                if (deduped !== seg) changed = true
                out.addAll(deduped)
            }
            out += items[i]
            segmentStart = i + 1
        }
    }
    if (segmentStart < items.size) {
        val seg = items.subList(segmentStart, items.size)
        val deduped = deduplicateTurnSlice(seg)
        if (deduped !== seg) changed = true
        out.addAll(deduped)
    }
    return if (changed) out else items
}

private fun deduplicateTurnSlice(slice: List<TimelineItem>): List<TimelineItem> {
    if (slice.size <= 1) return slice
    val seenReasoning = HashSet<String>()
    val stepReasoningEntries = ArrayList<Pair<Int, String>>()
    val agentMessageIndices = HashMap<String, Int>()
    var changed = false
    val out = ArrayList<TimelineItem?>(slice.size)
    for (item in slice) {
        when (item) {
            is TimelineItem.Reasoning -> {
                if (item.streaming) {
                    out += item
                } else {
                    val norm = item.summaryText.trim().replace(WHITESPACE_COLLAPSE_RE, " ")
                    if (norm.isEmpty()) {
                        out += item
                    } else if (norm in seenReasoning) {
                        changed = true
                    } else if (norm.length >= 24 && stepReasoningEntries.any { (_, priorNorm) -> priorNorm.startsWith(norm) }) {
                        // 当前块是同一步骤已有更完整思考的截断前缀，直接丢弃。
                        changed = true
                    } else {
                        // 若同一步骤此前残留了被本块完整覆盖的截断前缀，移除旧残缺前缀并保留更完整的重试版本。
                        val superseded = stepReasoningEntries.filter { (_, priorNorm) ->
                            priorNorm.length >= 24 && norm.startsWith(priorNorm)
                        }
                        if (superseded.isNotEmpty()) {
                            for ((priorIdx, _) in superseded) {
                                out[priorIdx] = null
                            }
                            stepReasoningEntries.removeAll(superseded.toSet())
                            changed = true
                        }
                        seenReasoning.add(norm)
                        stepReasoningEntries.add(out.size to norm)
                        out += item
                    }
                }
            }
            is TimelineItem.AgentMessage -> {
                val priorIndex = item.id.takeIf { it.isNotBlank() }?.let(agentMessageIndices::get)
                if (priorIndex == null) {
                    if (item.id.isNotBlank()) agentMessageIndices[item.id] = out.size
                    out += item
                } else {
                    val prior = out[priorIndex] as? TimelineItem.AgentMessage
                    if (prior?.streaming != false || !item.streaming) out[priorIndex] = item
                    changed = true
                }
            }
            else -> {
                if (isCommittedTurnBoundaryItem(item)) {
                    stepReasoningEntries.clear()
                }
                out += item
            }
        }
    }
    return if (changed) out.filterNotNull() else slice
}

private val NON_RETRYABLE_ERROR_RE = Regex(
    """\b(400|401|402|403|404|422)\b|invalid[_\s-]?api[_\s-]?key|unauthorized|forbidden|authentication\s*(error|failed)|permission[_\s-]?denied|insufficient[_\s-]?quota|credit\s*balance|billing|payment\s*required|context[_\s-]?length|maximum\s*context|prompt\s*is\s*too\s*long|invalid[_\s-]?request|model[_\s-]?not[_\s-]?found|not[_\s-]?found[_\s-]?error|user[_\s-]?(cancel|interrupt|abort)|aborted\s*by\s*user|turn\s*interrupted|session\s*interrupted|interrupted\s*by\s*user|cancelled\s*by\s*user|canceled\s*by\s*user""",
    RegexOption.IGNORE_CASE,
)

private val RETRYABLE_NETWORK_ERROR_RE = Regex(
    """unexpected\s*eof|\beof\b|econnreset|econnrefused|econnaborted|etimedout|epipe|ehostunreach|enetunreach|enetdown|enonet|enotfound|eai_again|eperm|und_err_socket|und_err_connect_timeout|und_err_headers_timeout|und_err_body_timeout|und_err_closed|hpe_invalid_eof_state|err_stream_premature_close|premature\s*close|socket\s*hang\s*up|connection\s*(reset|closed|refused|aborted|dropped|lost|terminated|timed?\s*out)|stream\s*(disconnected|closed|reset|error|interrupted|reading\s*error|ended\s*unexpectedly|idle\s*timeout)|reconnecting|failed\s*to\s*reconnect|disconnected\s*before|http2:|goaway|rst_stream|protocol_error|enhance_your_calm|tls\s*handshake|ssl\s*(error|handshake|eof|unexpected)|fetch\s*failed|error\s*sending\s*request|network\s*(error|timeout|unreachable|changed|disconnected|is\s*unreachable)|no\s*route\s*to\s*host|broken\s*pipe|timed?\s*out|timeout|overloaded|\b(408|429|500|502|503|504|520|521|522|523|524|529)\b|bad\s*gateway|service\s*unavailable|gateway\s*timeout|rate\s*limit|too\s*many\s*requests|网络|连接已断开|连接被重置|连接超时|流式连接|超时|代理|断网""",
    RegexOption.IGNORE_CASE,
)

private val NETWORK_WAIT_REQUIRED_RE = Regex(
    """\b(eperm|econnaborted|enetunreach|ehostunreach|enetdown|enonet|enotfound|eai_again)\b|operation\s*not\s*permitted|network\s*is\s*unreachable|no\s*route\s*to\s*host|no\s*internet|offline|temporary\s*failure\s*in\s*name\s*resolution|getaddrinfo|dns\s*(lookup|resolution|error|failed)|域名解析|网络不可达|无网络|网络被系统限制""",
    RegexOption.IGNORE_CASE,
)

private val TRANSIENT_NETWORK_FOCUS_RE = Regex(
    """网络波动|正在重试|自动重试|自动重连|正在重连|等待网络|等待锁屏解除|切换至\s*HTTP/1\.1|重建连接|后台网络受限|HTTP/2\s*流|流式连接|连接超时|连接被|域名解析|网络不可达|上游服务|上游网关|服务端限流""",
    RegexOption.IGNORE_CASE,
)

private val SOFT_WARNING_PREFIX_RE = Regex("""^⚠\uFE0F?[ \t]*""")
private val SOFT_WARNING_START_RE = Regex("""^⚠\uFE0F?(?:[ \t]|$|[A-Z0-9_])""", RegexOption.IGNORE_CASE)
private val MARKDOWN_HEADING_RE = Regex("""^#{1,6}\s""", RegexOption.MULTILINE)
private val GRPC_STATUS_PREFIX_RE = Regex(
    """^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED|OUT_OF_RANGE|ALREADY_EXISTS|DATA_LOSS|UNKNOWN|CANCELLED)(?:\s*\(\s*code\s*\d+\s*\))?(?:\s*[:：]|\s|$)""",
    RegexOption.IGNORE_CASE,
)
private val GRPC_STATUS_WITH_CODE_RE = Regex(
    """^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED)\s*\(\s*code\s*[45]\d{2}\s*\)\s*[:：]""",
    RegexOption.IGNORE_CASE,
)
private val API_ERROR_STATUS_PREFIX_RE = Regex("""^API\s+Error:\s*[45]\d{2}\b""", RegexOption.IGNORE_CASE)
private val SOFT_UNPREFIXED_NETWORK_RE = Regex(
    """(?:^there\s+was\s+a\s+network\s+issue\s+connecting\s+to\s+the\s+server)|^(?:(?:error|rpc\s+error|internal\s+error)\s*[:：]\s*)?(?:failed\s+to\s+construct\s+executor\b[\s\S]*unknown\s+model\s+key|unknown\s+model\s+key\s+MODEL_[A-Z0-9_]+|failed\s+to\s+get\s+model\s+(?:config|infos)|failed\s+to\s+get\s+load\s+code\s+assist\s+response)|^(?:network\s+(?:error|issue)|connection\s+(?:reset|aborted|refused|closed|lost|error)|stream\s+(?:reading\s+error|disconnected|closed)|unexpected\s+eof|service\s+unavailable|bad\s+gateway|gateway\s+timeout)\b""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_ERROR_BODY_RE = Regex(
    """^(?:(?:api|http|rpc|grpc|transport|internal|server|network|request|stream|model|auth(?:entication)?|permission|quota|rate\s*limit|billing|execution|executor|agent|provider|upstream|gateway|proxy|client|system|runtime|unknown)\s+)*error\b|^(?:http|status|code)\s*[45]\d{2}\b|^(?:failed\s+to\b|unable\s+to\b|could\s+not\b|cannot\b|invalid\b|unauthorized\b|forbidden\b|unauthenticated\b|permission\s+denied\b|access\s+denied\b|rate\s*limit|too\s+many\s+requests|quota\b|insufficient\b|overloaded\b|service\s+unavailable|bad\s+gateway|gateway\s+timeout|request\s+(?:failed|timed?\s*out|rejected|cancelled|canceled|blocked|denied|exceeded)|model\s+(?:not\s+found|is\s+not|unavailable|overloaded|capacity|error)|user\s+location|your\s+(?:location|region|account|quota|limit|plan|api\s*key)|you\s+have\s+(?:reached|exceeded)|context\s+(?:length|window|limit)|token\s+limit|prompt\s+(?:is\s+too\s+long|too\s+long)|there\s+was\s+(?:a|an)\s+|an\s+error\s+occurred|something\s+went\s+wrong|high\s+traffic|temporarily\s+unavailable|unexpected\s+eof|connection\s+|stream\s+|network\s+|timed?\s*out\b|timeout\b|safety\s+filter|content\s+blocked|policy\s+violation)""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_ERROR_DETAIL_RE = Regex(
    """\((?:code|status|http)\s*[45]\d{2}\)|not\s+supported\s+for\s+(?:the\s+)?api|not\s+eligible\s+for\s+this\s+service|requested\s+entity\s+was\s+not\s+found|invalid\s+api\s+key|api\s+key\s+(?:is\s+)?(?:invalid|expired|missing|revoked)|quota\s+exceeded|rate\s+limit\s+exceeded|model\s+not\s+found|unknown\s+model\s+key|please\s+try\s+again|try\s+again\s+later""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_BARE_ZH_ERROR_RE = Regex("""失败|错误|异常|超时|不可用|受限|不支持|配额|额度|限流|无权限|未授权|已过期|被拒绝""")

/** 去除 Antigravity / ACP 错误消息前导的 `⚠` 符号，避免与红色错误卡片自带的告警图标重复。 */
internal fun stripSoftErrorPrefix(text: String): String =
    text.trim().replace(SOFT_WARNING_PREFIX_RE, "").trim()

/** 识别 Antigravity / ACP / CLI 等驱动以普通助手消息形式发出的软错误文本（含 400/403/404 gRPC/API 错误与瞬态网络错误）。 */
internal fun isSoftAgentErrorMessage(text: String?): Boolean {
    val clean = text?.trim().orEmpty()
    if (clean.isEmpty() || clean.length > 4000) return false
    if (SOFT_WARNING_START_RE.containsMatchIn(clean)) {
        val isBareWarning = clean.startsWith("⚠") && !clean.startsWith("⚠\uFE0F")
        val body = stripSoftErrorPrefix(clean)
        if (body.isEmpty()) return false
        if (GRPC_STATUS_PREFIX_RE.containsMatchIn(body)) return true
        if (MARKDOWN_HEADING_RE.containsMatchIn(body) || body.contains("```")) return false
        if (SOFT_WARNING_ERROR_BODY_RE.containsMatchIn(body) || SOFT_WARNING_ERROR_DETAIL_RE.containsMatchIn(body)) return true
        if (isBareWarning && !body.contains('\n') && body.length <= 300 && SOFT_WARNING_BARE_ZH_ERROR_RE.containsMatchIn(body)) return true
        return false
    }
    if (MARKDOWN_HEADING_RE.containsMatchIn(clean) || clean.contains("```")) return false
    if (GRPC_STATUS_WITH_CODE_RE.containsMatchIn(clean)) return true
    if (clean.length <= 2000 && API_ERROR_STATUS_PREFIX_RE.containsMatchIn(clean)) return true
    if (clean.length <= 420 && SOFT_UNPREFIXED_NETWORK_RE.containsMatchIn(clean)) return true
    return false
}

/** 若助手正文末尾拼接了未包裹在代码块中的 `\n⚠ <错误>`，拆分为 `(正文, 错误文本)`。 */
internal fun splitTrailingSoftAgentError(text: String): Pair<String, String>? {
    if (!text.contains('⚠')) return null
    val trimmed = text.trim()
    if (trimmed.isEmpty() || isSoftAgentErrorMessage(trimmed)) return null
    val lines = text.split('\n')
    var inFence = false
    var candidateStart = -1
    for (i in lines.indices) {
        val lineTrim = lines[i].trim()
        if (lineTrim.startsWith("```")) {
            inFence = !inFence
            candidateStart = -1
            continue
        }
        if (!inFence && SOFT_WARNING_START_RE.containsMatchIn(lineTrim)) {
            candidateStart = i
        }
    }
    if (candidateStart <= 0) return null
    val body = lines.subList(0, candidateStart).joinToString("\n").trimEnd()
    val tail = lines.subList(candidateStart, lines.size).joinToString("\n").trim()
    if (body.isBlank() || !isSoftAgentErrorMessage(tail)) return null
    return body to stripSoftErrorPrefix(tail).ifBlank { tail }
}

/** 将一条静态 `AgentMessage` 规范化为正常回复或错误 `Notice`（含末尾拼接错误拆分为两条）。 */
internal fun normalizeSoftErrorAgentMessage(
    id: String,
    text: String,
    phase: String? = null,
    delivery: String? = null,
    aborted: Boolean = false,
    questions: List<Question> = emptyList(),
): List<TimelineItem> {
    if (questions.isNotEmpty()) {
        return listOf(TimelineItem.AgentMessage(id, text, streaming = false, phase = phase, questions = questions, aborted = aborted, delivery = delivery))
    }
    if (isSoftAgentErrorMessage(text)) {
        return listOf(TimelineItem.Notice(id, stripSoftErrorPrefix(text).ifBlank { text.trim() }, error = true))
    }
    splitTrailingSoftAgentError(text)?.let { (body, err) ->
        return listOf(
            TimelineItem.AgentMessage(id, body, streaming = false, phase = phase, aborted = aborted, delivery = delivery),
            TimelineItem.Notice("$id-err", err, error = true),
        )
    }
    return listOf(TimelineItem.AgentMessage(id, text, streaming = false, phase = phase, aborted = aborted, delivery = delivery))
}

private val MID_TURN_TRACE_NOTICE_PREFIXES = listOf(
    "task-",
    "denied-",
    "claude-hook-",
    "compact-",
    "claude-rl-",
    "mcp-galiais-",
    "claude-plugin-errs-",
    "writes-lost-",
    "guardian-",
    "mcp-startup-",
    "codex-hook-",
    "hook-",
)

/**
 * 判断一条 Notice 是否属于轮次执行过程中的局部事件（后台任务完成/失败、单次工具权限/Hook 拦截、压缩与限流告警等）：
 * 这类通知应留在执行轨迹原始时间位并以紧凑折叠行展示，绝不提到轮次最底部拼成红墙，也不应把整轮误判为失败。
 */
fun isMidTurnTraceNotice(notice: TimelineItem.Notice): Boolean {
    if (!notice.error) return true
    val id = notice.id
    if (MID_TURN_TRACE_NOTICE_PREFIXES.any { id.startsWith(it) }) return true
    val trimmed = stripSoftErrorPrefix(notice.text).trimStart()
    return trimmed.startsWith("后台任务")
}

/** 扫描最后一个回合或全部回合，将已定稿的软错误 `AgentMessage` 升级为错误 `Notice`，并去除重复告警前缀。 */
internal fun normalizeSoftErrorTimelineItems(
    items: List<TimelineItem>,
    allTurns: Boolean = false,
): List<TimelineItem> {
    if (items.isEmpty()) return items
    val startIdx = if (allTurns) 0 else (items.indexOfLast { it is TimelineItem.UserMessage } + 1)
    if (startIdx >= items.size) return items
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    val seenTurnErrorTexts = HashSet<String>()
    for (idx in items.indices) {
        val item = items[idx]
        if (item is TimelineItem.UserMessage) {
            seenTurnErrorTexts.clear()
            out += item
            continue
        }
        if (idx < startIdx) {
            if (item is TimelineItem.Notice && item.error) seenTurnErrorTexts.add(stripSoftErrorPrefix(item.text))
            out += item
            continue
        }
        when {
            item is TimelineItem.AgentMessage && !item.streaming && item.questions.isEmpty() -> {
                if (isSoftAgentErrorMessage(item.text)) {
                    changed = true
                    val errText = stripSoftErrorPrefix(item.text).ifBlank { item.text.trim() }
                    if (seenTurnErrorTexts.add(errText)) {
                        out += TimelineItem.Notice(item.id, errText, error = true)
                    }
                } else {
                    val split = splitTrailingSoftAgentError(item.text)
                    if (split != null) {
                        changed = true
                        out += item.copy(text = split.first)
                        if (seenTurnErrorTexts.add(split.second)) {
                            out += TimelineItem.Notice("${item.id}-err", split.second, error = true)
                        }
                    } else {
                        out += item
                    }
                }
            }
            item is TimelineItem.Notice && item.error -> {
                val clean = stripSoftErrorPrefix(item.text).ifBlank { item.text }
                if (clean != item.text) changed = true
                if (seenTurnErrorTexts.add(clean)) {
                    out += if (clean != item.text) item.copy(text = clean) else item
                } else {
                    changed = true
                }
            }
            else -> out += item
        }
    }
    return if (changed) out else items
}

/** 轮次失败（`sessions/failed`）时移除当前回合中残留的软错误/重复报错普通助手气泡，杜绝上下重复两块。 */
internal fun stripCurrentTurnSoftErrorAgentMessages(
    items: List<TimelineItem>,
    errorDetail: String,
): List<TimelineItem> {
    if (items.isEmpty()) return items
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
    val startIdx = lastUserIdx + 1
    if (startIdx >= items.size) return items
    val cleanDetail = stripSoftErrorPrefix(errorDetail)
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx < startIdx || item !is TimelineItem.AgentMessage) {
            out += item
            continue
        }
        val cleanText = stripSoftErrorPrefix(item.text)
        val isDupOrSoftErr = isSoftAgentErrorMessage(item.text) ||
            (cleanDetail.isNotEmpty() && cleanText.isNotEmpty() && (cleanText == cleanDetail || cleanDetail.contains(cleanText) && cleanText.length >= 16))
        if (isDupOrSoftErr) {
            changed = true
            continue
        }
        val split = splitTrailingSoftAgentError(item.text)
        if (split != null) {
            changed = true
            out += item.copy(text = split.first)
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/** 判断 [text] 是否属于瞬态网络波动/重连提示（恢复正常输出后必须立即清除，不得残留到后续步骤）。 */
internal fun isTransientNetworkStatusFocus(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.isNotEmpty() && TRANSIENT_NETWORK_FOCUS_RE.containsMatchIn(s)
}

/** 当会话重新收到模型输出、思考、工具调用或步骤更新时，立即清除此前残留的网络波动/重试状态文字。 */
internal fun clearTransientNetworkFocusIfPresent(repo: ConversationRepository, key: ConversationKey) {
    val current = repo.state(key)?.focusText ?: return
    if (isTransientNetworkStatusFocus(current)) {
        repo.update(key) { st ->
            if (isTransientNetworkStatusFocus(st.focusText)) st.copy(focusText = null) else st
        }
    }
}

internal fun isRetryableAgentNetworkError(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    // 明确属于鉴权/计费/上下文超限/参数错误/用户主动取消的错误绝不自动重试。
    if (NON_RETRYABLE_ERROR_RE.containsMatchIn(text)) return false
    return RETRYABLE_NETWORK_ERROR_RE.containsMatchIn(text)
}

internal fun needsNetworkRecoveryWait(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    return NETWORK_WAIT_REQUIRED_RE.containsMatchIn(text)
}

internal fun computeAgentRetryDelayMs(attemptIndex: Int): Long =
    AGENT_NETWORK_RETRY_DELAYS_MS[attemptIndex.coerceIn(0, AGENT_NETWORK_RETRY_DELAYS_MS.lastIndex)]

internal fun formatAgentNetworkReason(raw: String?): String {
    val s = raw?.trim().orEmpty()
    val lower = s.lowercase()
    return when {
        lower.contains("eperm") || lower.contains("operation not permitted") ->
            "网络访问被系统限制（可能处于锁屏省电或网络切换）"
        lower.contains("enetunreach") || lower.contains("ehostunreach") || lower.contains("network is unreachable") || lower.contains("no route to host") ->
            "当前网络不可达"
        lower.contains("enotfound") || lower.contains("eai_again") || lower.contains("getaddrinfo") || lower.contains("name resolution") ->
            "域名解析失败"
        lower.contains("http2") || lower.contains("goaway") || lower.contains("rst_stream") ->
            "HTTP/2 流式连接中断"
        lower.contains("unexpected eof") || lower.contains("premature close") || lower.contains("und_err_socket") || lower.contains("stream disconnected") || lower.contains("stream closed") ->
            "流式连接意外断开"
        lower.contains("econnreset") || lower.contains("connection reset") || lower.contains("socket hang up") || lower.contains("broken pipe") ->
            "网络连接被对端重置"
        lower.contains("econnrefused") || lower.contains("connection refused") ->
            "连接被拒绝（请检查代理或目标服务）"
        lower.contains("tls") || lower.contains("ssl") ->
            "TLS 握手或加密连接异常"
        lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests") ->
            "上游服务触发限流"
        lower.contains("529") || lower.contains("overloaded") ->
            "上游模型服务暂时过载"
        lower.contains("502") || lower.contains("503") || lower.contains("504") || lower.contains("bad gateway") || lower.contains("service unavailable") || lower.contains("gateway timeout") ->
            "上游网关暂时不可用"
        lower.contains("timeout") || lower.contains("timed out") || lower.contains("etimedout") ->
            "网络请求超时"
        else -> "网络连接波动"
    }
}

/**
 * 统一跨引擎网络恢复门控：系统网络回调、代理变化或前台恢复时调用 [notifyRecovered]，
 * 立即唤醒正在等待断网恢复的 Codex / Claude Code 等原生引擎重试协程。
 */
object NetworkRecoveryGate {
    private val recoveryFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    fun notifyRecovered() {
        recoveryFlow.tryEmit(Unit)
    }

    fun hasUsableNetwork(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            // 不强制要求 NET_CAPABILITY_VALIDATED，避免国内网络或代理/VPN 下误判为离线。
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    /**
     * 等待网络恢复或退避延时结束。
     * @return true 表示可以继续重试；false 表示用户已取消或等待超时。
     */
    suspend fun awaitRecovery(
        context: Context? = null,
        minDelayMs: Long = 2_500L,
        maxWaitMs: Long = 10 * 60_000L,
        pollIntervalMs: Long = 3_000L,
        settleDelayMs: Long = 600L,
        isCancelled: () -> Boolean = { false },
        hasNetwork: () -> Boolean = { context == null || hasUsableNetwork(context) },
        clockMs: () -> Long = System::currentTimeMillis,
    ): Boolean {
        if (isCancelled()) return false
        val deadline = clockMs() + maxWaitMs.coerceAtLeast(minDelayMs)
        val initiallyOnline = hasNetwork()
        // 网络表面可用但刚发生 socket 异常：执行退避等待，若期间收到系统网络恢复事件则提前唤醒。
        if (initiallyOnline && minDelayMs > 0L) {
            val wokeEarly = withTimeoutOrNull(minDelayMs) {
                recoveryFlow.first()
                true
            } == true
            if (isCancelled()) return false
            if (wokeEarly && settleDelayMs > 0L) delay(settleDelayMs)
        }
        if (initiallyOnline && !isCancelled() && hasNetwork()) return true
        while (!isCancelled()) {
            val remaining = deadline - clockMs()
            if (remaining <= 0L) return false
            if (!hasNetwork()) {
                withTimeoutOrNull(minOf(pollIntervalMs, remaining)) { recoveryFlow.first() }
                continue
            }
            if (settleDelayMs > remaining) return false
            if (settleDelayMs > 0L) delay(settleDelayMs)
            if (!isCancelled() && hasNetwork()) return true
        }
        return false
    }
}
