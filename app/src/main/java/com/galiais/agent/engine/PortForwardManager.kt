package com.galiais.agent.engine

import android.util.Base64
import android.util.Log
import com.galiais.agent.newId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

data class PortTunnel(val vmPort: Int, val localPort: Int)

/**
 * 通过 Agent Hub 将 Android 回环端口转发到本地 Linux 开发服务。
 * 每个连接独立排队，保证数据顺序与 EOF 顺序一致。
 */
internal data class ForwardFrame(val offset: Long, val data: ByteArray? = null)

internal suspend fun drainForwardFrames(
    frames: Channel<ForwardFrame>,
    output: java.io.OutputStream,
    onWrite: () -> Unit = {},
) {
    val progress = ForwardProgress()
    for (frame in frames) {
        val bytes = frame.data
        if (bytes == null) {
            progress.finish(frame.offset)
        } else {
            progress.checkFrame(frame.offset, bytes.size)
            output.write(bytes)
            output.flush()
            progress.advanced(bytes.size)
            onWrite()
        }
        if (progress.complete) return
    }
}

internal class ForwardProgress {
    var written = 0L
        private set
    private var finalOffset: Long? = null
    fun finish(offset: Long) {
        require(offset == -1L || offset >= written)
        finalOffset = if (offset < 0) written else offset
    }
    fun checkFrame(offset: Long, size: Int) {
        require(offset == -1L || offset == written)
        require(finalOffset?.let { written + size <= it } ?: true)
    }
    fun advanced(size: Int) { written += size }
    val complete get() = written == finalOffset
}

class PortForwardManager(private val hub: AgentHubController) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val servers = ConcurrentHashMap<Int, Pair<ServerSocket, Job>>() // vmPort -> (ServerSocket, acceptJob)
    private val activeSockets = ConcurrentHashMap<String, Socket>()         // connId -> client Socket
    private class Incoming {
        val frames = Channel<ForwardFrame>(256)
        @Volatile var lastWrite = System.nanoTime()
    }
    private val remoteData = ConcurrentHashMap<String, Incoming>()
    private val connectionPorts = ConcurrentHashMap<String, Int>()

    private val tunnelsFlow = MutableStateFlow<Map<Int, Int>>(emptyMap())   // vmPort -> localPort
    val tunnels: StateFlow<Map<Int, Int>> = tunnelsFlow.asStateFlow()

    /** 确保虚拟机内 [vmPort] 已映射到手机本地 `127.0.0.1:<localPort>`，返回 `localPort`。 */
    suspend fun ensureTunnel(vmPort: Int): Int = withContext(Dispatchers.IO) {
        require(vmPort in 1024..65535) { "端口号需在 1024..65535 之间" }
        synchronized(servers) {
            servers[vmPort]?.first?.takeIf { !it.isClosed }?.let { return@withContext it.localPort }
            check(servers.size < 16) { "预览端口已达 16 个，请先关闭不用的预览页面" }
            // Bind IPv4 explicitly: the rewritten preview URLs use 127.0.0.1, while
            // InetAddress.getLoopbackAddress() resolves to ::1 on Android.
            val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val localPort = server.localPort
            val job = ioScope.launch {
                try {
                    while (isActive && !server.isClosed) {
                        val client = try { server.accept() } catch (_: Exception) { break }
                        launch { bridgeClient(vmPort, client, server) }
                    }
                } finally {
                    runCatching { server.close() }
                }
            }
            servers[vmPort] = server to job
            syncState()
            localPort
        }
    }

    fun closeTunnel(vmPort: Int) {
        synchronized(servers) {
            servers.remove(vmPort)?.let { (srv, job) ->
                job.cancel()
                runCatching { srv.close() }
            }
            connectionPorts.filterValues { it == vmPort }.keys.forEach { closeConn(it, notifyRemote = true) }
            syncState()
        }
    }

    fun closeAll() {
        synchronized(servers) {
            for ((_, pair) in servers) {
                pair.second.cancel()
                runCatching { pair.first.close() }
            }
            servers.clear()
            activeSockets.keys.toList().forEach { closeConn(it, notifyRemote = true) }
            tunnelsFlow.value = emptyMap()
        }
    }

    internal fun onRemoteData(connId: String, dataBase64: String, offset: Long) {
        val channel = remoteData[connId] ?: return
        val bytes = try { Base64.decode(dataBase64, Base64.DEFAULT) } catch (_: IllegalArgumentException) {
            closeConn(connId, notifyRemote = true)
            return
        }
        if (channel.frames.trySend(ForwardFrame(offset, bytes)).isFailure) {
            Log.w("GALIAIS", "预览连接接收队列已满，关闭连接以免数据损坏")
            abortOverloadedConnection(connId)
        }
    }

    internal fun onRemoteClosed(connId: String, finalOffset: Long) {
        val channel = remoteData[connId] ?: return
        val eof = ForwardFrame(finalOffset)
        if (channel.frames.trySend(eof).isFailure) {
            ioScope.launch {
                try { channel.frames.send(eof) } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {}
            }
        }
        ioScope.launch {
            var observed = channel.lastWrite
            while (remoteData[connId] === channel) {
                kotlinx.coroutines.delay(15_000)
                val latest = channel.lastWrite
                if (latest == observed) {
                    if (remoteData[connId] === channel) abortOverloadedConnection(connId)
                    break
                }
                observed = latest
            }
        }
    }

    private suspend fun bridgeClient(vmPort: Int, client: Socket, server: ServerSocket) {
        val connId = "tcp-" + newId()
        client.tcpNoDelay = true
        val incoming = Incoming()
        synchronized(servers) {
            if (servers[vmPort]?.first !== server || server.isClosed) { client.close(); return }
            activeSockets[connId] = client
            connectionPorts[connId] = vmPort
            remoteData[connId] = incoming
        }
        val receiver = ioScope.launch {
            try {
                drainForwardFrames(incoming.frames, client.getOutputStream()) { incoming.lastWrite = System.nanoTime() }
            } catch (error: IllegalArgumentException) {
                Log.w("GALIAIS", "预览数据偏移不连续，关闭连接")
                abortOverloadedConnection(connId)
            } catch (error: java.io.IOException) {
                Log.d("GALIAIS", "预览连接写入结束：${error.message}")
            } finally { closeConn(connId, notifyRemote = true) }
        }
        try {
            hub.repo.runtime.hubRequest("tcp/open", jsonOf("connId" to connId, "port" to vmPort), 10_000)
            val input = client.getInputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                val res = hub.repo.runtime.hubRequest("tcp/write", jsonOf("connId" to connId, "dataBase64" to b64), 15_000)
                if (!res.optBoolean("ok", false)) break
            }
            hub.repo.runtime.hubRequest("tcp/end", jsonOf("connId" to connId), 10_000)
            receiver.join()
        } catch (e: Exception) {
            Log.d("GALIAIS", "本地端口转发连接结束 ($vmPort): ${e.message}")
        } finally {
            closeConn(connId, notifyRemote = true)
            receiver.cancel()
        }
    }

    internal fun abortOverloadedConnection(connId: String) {
        // Make an incomplete response visible to the browser as a reset instead of a clean EOF.
        runCatching { activeSockets[connId]?.setSoLinger(true, 0) }
        closeConn(connId, notifyRemote = true)
    }

    private fun closeConn(connId: String, notifyRemote: Boolean) {
        val sock = activeSockets.remove(connId) ?: return
        connectionPorts.remove(connId)
        remoteData.remove(connId)?.frames?.cancel()
        runCatching { sock.close() }
        if (notifyRemote && hub.repo.runtime.hubAvailable) {
            ioScope.launch {
                runCatching { hub.repo.runtime.hubRequest("tcp/close", jsonOf("connId" to connId), 5_000) }
            }
        }
    }

    private fun syncState() {
        tunnelsFlow.value = servers.mapValues { it.value.first.localPort }
    }
}
