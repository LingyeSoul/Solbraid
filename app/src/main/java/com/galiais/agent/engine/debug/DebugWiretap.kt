package com.galiais.agent.engine.debug

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * 零常驻开销的 Agent / Gateway / Hub RPC 有界环形抓包器：
 * - 默认关闭（[enabled] = false），调用点仅做一次 volatile boolean 读取，零内存分配、零功耗；
 * - 开启后以固定上限（200 条、每条严格脱敏截断）记录全部 JSON-RPC 请求与响应耗时，便于定位分支/流式/MCP 故障。
 */
object DebugWiretap {
    const val MAX_ENTRIES = 200
    private const val MAX_PAYLOAD_CHARS = 1200

    private val lock = Any()
    private val seqGen = AtomicLong(0L)
    private val buffer = ArrayDeque<DebugWiretapEntry>(MAX_ENTRIES)

    @Volatile
    var enabled: Boolean = false
        private set

    private val _enabledFlow = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    private val _entriesFlow = MutableStateFlow<List<DebugWiretapEntry>>(emptyList())
    val entriesFlow: StateFlow<List<DebugWiretapEntry>> = _entriesFlow.asStateFlow()

    fun setEnabled(on: Boolean) {
        enabled = on
        _enabledFlow.value = on
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entriesFlow.value = emptyList()
        }
    }

    fun record(
        channel: String,
        method: String,
        durationMs: Long,
        ok: Boolean,
        requestParams: Any? = null,
        responsePayload: Any? = null,
        errorMessage: String? = null,
    ) {
        if (!enabled) return
        val reqText = summarize(requestParams)
        val resText = summarize(responsePayload)
        val errText = errorMessage?.let { DebugRedactor.redact(it, maxLength = 400) }
        val entry = DebugWiretapEntry(
            seq = seqGen.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            channel = channel,
            method = method,
            durationMs = durationMs.coerceAtLeast(0L),
            ok = ok,
            requestSummary = reqText,
            responseSummary = resText,
            errorMessage = errText,
        )
        synchronized(lock) {
            while (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entriesFlow.value = buffer.toList()
        }
    }

    private fun summarize(payload: Any?): String {
        if (payload == null) return ""
        val raw = when (payload) {
            is JSONObject -> payload.toString()
            is String -> payload
            else -> payload.toString()
        }
        return DebugRedactor.redact(raw, maxLength = MAX_PAYLOAD_CHARS)
    }
}
