package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.RootShell
import com.galiais.agent.RuntimeCheckpoint
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.TimelineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** 仅通过显式 instrumentation 参数运行，使用真机上的实际引擎与账号。 */
class LiveRuntimeAcceptanceTest {
    @Test fun restartAndRecover() = runBlocking(Dispatchers.Main) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("liveRuntime") == "true")
        val mode = requireNotNull(args.getString("runtimeMode"))
        require(mode in setOf("root", "proot"))
        val phase = args.getString("phase") ?: "restart"
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GaliaisApplication
        val runtime = app.runtime
        val repo = app.conversations
        val evidence = JSONObject().put("mode", mode).put("phase", phase)
        fun record(name: String) {
            evidence.put(name, true)
            DeviceEvidence.write("live-$mode-$phase.json", evidence.toString(2).toByteArray(), "application/json")
        }
        suspend fun until(label: String, predicate: () -> Boolean) {
            val started = android.os.SystemClock.elapsedRealtime()
            withTimeout(240_000) {
                while (!predicate()) {
                    check(runtime.snapshot.value.state != "error" || android.os.SystemClock.elapsedRealtime() - started < 3000) { "$label: ${runtime.snapshot.value.message}" }
                    delay(300)
                }
            }
        }
        suspend fun shell(command: String): String = withContext(Dispatchers.IO) {
            val child = RootShell.process(command).redirectErrorStream(true).start()
            try {
                check(child.waitFor(20, TimeUnit.SECONDS)) { "设备操作超时" }
                val output = child.inputStream.bufferedReader().readText()
                check(child.exitValue() == 0) { "设备操作失败：$output" }
                output.trim()
            } finally { child.destroy(); child.inputStream.close(); child.outputStream.close() }
        }
        until("绑定运行服务", { runtime.snapshot.value.bound })
        runtime.switchMode(mode)
        if (runtime.snapshot.value.idle) runtime.start()
        until("启动", { runtime.snapshot.value.ready && runtime.snapshot.value.mode == mode })
        record("ready")
        val prefs = app.getSharedPreferences("live-runtime-acceptance", 0)
        val checkpointPrefs = app.getSharedPreferences("runtime-checkpoint-$mode", 0)
        if (phase == "fallback") {
            until("安全模式记录", { checkpointPrefs.getString("rejected", null) != null })
            check(RuntimeCheckpoint.activeNativeDirectory(app, mode).name.startsWith("native-"))
            val native = RuntimeCheckpoint.activeNativeDirectory(app, mode)
            check(File(native, "libbin_node.so").length() > 0 && File(native, "libbin_rg.so").length() > 0)
            record("nativeBaselineRestored")
        } else if (phase == "resume") {
            until("恢复正常版本", { !RuntimeCheckpoint(app, mode).useBaseline })
            check(RuntimeCheckpoint.activeNativeDirectory(app, mode).canonicalPath == File(app.applicationInfo.nativeLibraryDir).canonicalPath)
            record("installedRuntimeRestored")
        } else {
            until("健康版本记录", { checkpointPrefs.getString("healthy", null) != null && checkpointPrefs.getString("rejected", null) == null })
            app.settings.trust("/home/agent/workspace")
            val key = repo.create(EngineKind.CODEX, "/home/agent/workspace")
            prefs.edit().putString("thread-$mode", key.id).commit()
            val answer = withTimeout(240_000) { repo.codex.runTask(key, "这是设备恢复验收。不要使用工具，只回复 GALIAIS_RECOVERY_OK。") }
            check(answer.contains("GALIAIS_RECOVERY_OK")) { "未收到实际模型回复" }
            record("realCodexTurn")
            val gateway = runtime.gatewayEndpoint
            for (channel in listOf("gateway", "codex", "claude", "agent-hub")) {
                val infoKey = if (channel == "agent-hub") "agentHub" else channel
                val generation = runtime.snapshot.value.engineInfo?.getJSONObject(infoKey)?.getString("galiaisGeneration")
                val root = if (mode == "proot") "linux-proot" else "linux"
                val pid = File(app.filesDir, "$root/home/agent/.galiais/mux/$channel.pid").readText().trim()
                require(pid.matches(Regex("[0-9]+")))
                val children = shell("ps -A -o PID,PPID").lineSequence().map { it.trim().split(Regex("\\s+")) }
                    .filter { it.size == 2 && it[1] == pid }.map { it[0] }.toList()
                check(children.size == 1 && children.all { it.matches(Regex("[0-9]+")) }) { "无法确认目标后端进程" }
                shell("kill -KILL ${children.single()}")
                until("$channel 恢复", {
                    runtime.snapshot.value.engineInfo?.optJSONObject(infoKey)?.optString("galiaisGeneration")?.let { it.isNotBlank() && it != generation } == true
                })
                if (channel == "gateway") {
                    check(runtime.gatewayEndpoint == gateway) { "网关连接信息发生漂移" }
                    runtime.gatewayRequest("providers/health")
                }
                if (channel == "codex") repo.codex.load(key)
                if (channel == "claude") repo.claude.list()
                if (channel == "agent-hub") runtime.hubRequest("agents/status")
                record("$channel-recovered")
            }
        }
        val key = ConversationKey(EngineKind.CODEX, requireNotNull(prefs.getString("thread-$mode", null)))
        repo.codex.load(key)
        check(repo.state(key)?.items?.any { it is TimelineItem.AgentMessage && it.text.contains("GALIAIS_RECOVERY_OK") } == true) { "历史回复未恢复" }
        record("conversationHistoryRestored")
        val answer = withTimeout(240_000) { repo.codex.runTask(key, "继续恢复验收。不要使用工具，只回复 GALIAIS_RESUMED_OK。") }
        check(answer.contains("GALIAIS_RESUMED_OK")) { "恢复后无法继续会话" }
        record("conversationContinued")
    }
}
