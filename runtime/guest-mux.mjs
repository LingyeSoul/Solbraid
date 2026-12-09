import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {resolveCliInstallation, bundledCliInstallation, cliPathDirectories} from "./cli-components.mjs";
import {readDownloadNetwork, downloadEnvironment} from "./download-network.mjs";
import {RemoteEndpointStore} from "./native-remote-bridges.mjs";

/**
 * 虚拟机内常驻多路复用守护器（galiais-mux）：
 * 使 codex / claude / gateway / agent-hub 脱离单次 SSH 会话常驻运行；
 * 当 Android UI 或前台服务重连时，不断任务、不丢网关端口令牌，并自动重放断线期间的流式事件与待处理审批。
 */
const HOME = process.env.HOME || "/home/agent";
const MUX_DIR = process.env.GALIAIS_MUX_DIR || path.join(HOME, ".galiais", "mux");
const GUARD_FIFO = path.join(MUX_DIR, "guard.ctl");
const RUNTIME_GENERATION = process.env.GALIAIS_RUNTIME_GENERATION || "";
const MAX_RING_ITEMS = 2048;
const MAX_RING_BYTES = 8 * 1024 * 1024;
const MAX_CLIENT_WRITE_BYTES = 16 * 1024 * 1024;
const MAX_CHILD_STDIN_BYTES = 8 * 1024 * 1024;
const AUTO_HEAL_WINDOW_MS = 10 * 60_000;
const AUTO_HEAL_MAX_RESTARTS = 5;
const AUTO_HEAL_BACKOFFS_MS = [1000, 2000, 5000, 10_000, 15_000];
const GUARD_TURN_TTL_SEC = 1800;
const GUARD_RENEW_INTERVAL_MS = 10 * 60_000;

/** 非阻塞原子写 Root 守卫控制管道（单行 < 128B，保证 POSIX PIPE_BUF 原子性；PRoot/未启动守卫时静默跳过）。 */
function notifyPowerGuard(line) {
  if (process.platform === "win32" || !line) return false;
  let fd = -1;
  try {
    fd = fs.openSync(GUARD_FIFO, fs.constants.O_WRONLY | fs.constants.O_NONBLOCK);
    fs.writeSync(fd, `${line}\n`);
    return true;
  } catch {
    return false;
  } finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch {}
    }
  }
}

function classifyTurnSignal(msgOrMethod, direction) {
  const msg = typeof msgOrMethod === "string" ? {method: msgOrMethod} : (msgOrMethod && typeof msgOrMethod === "object" ? msgOrMethod : null);
  const method = typeof msg?.method === "string" ? msg.method : "";
  if (!method) return null;
  if (direction === "in") {
    if (
      method === "turn/start" ||
      method === "claude/send" ||
      method === "agents/send" ||
      method === "sessions/prompt" ||
      method === "selfBuild/build" ||
      method === "selfBuild/buildAndApply" ||
      method === "toolchain/install"
    ) return "start";
    return null;
  }
  if (
    method === "turn/started" ||
    method === "turn/running" ||
    method === "agents/turnStarted" ||
    method === "sessions/started"
  ) return "start";
  if (
    method === "turn/completed" ||
    method === "turn/failed" ||
    method === "turn/cancelled" ||
    method === "turn/interrupted" ||
    method === "agents/turnDone" ||
    method === "claude/turnComplete" ||
    method === "claude/sessionClosed" ||
    method === "claude/sessionError" ||
    method === "sessions/completed" ||
    method === "sessions/failed" ||
    method === "sessions/cancelled"
  ) return "end";
  if (method === "claude/message") {
    const mType = msg?.params?.message?.type || msg?.params?.type;
    if (mType === "result") return "end";
  }
  if (method === "agent/event") {
    const eType = String(msg?.params?.type || "");
    if (eType === "turn_started" || eType === "started") return "start";
    if (eType === "turn_completed" || eType === "turn_failed" || eType === "turn_cancelled" || eType === "completed" || eType === "failed") return "end";
  }
  return null;
}

const CHANNELS = {
  "codex": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/codex",
    // Android 使用原生执行，初始化时也必须覆盖沙箱默认值，避免检查 bubblewrap；同步开启 ultrafast_mode 特性门控。
    args: ["-c", "sandbox_mode=\"danger-full-access\"", "-c", "thread_unload_delay_secs=0", "-c", "features.ultrafast_mode=true", "app-server", "--listen", "stdio://"],
  },
  "claude": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/claude-host.mjs"],
  },
  "gateway": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/provider-gateway.mjs"],
  },
  "agent-hub": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/agent-hub.mjs"],
  },
  ...(process.env.GALIAIS_MUX_TEST_SCRIPT ? {
    "test": {cmd: process.execPath, args: [process.env.GALIAIS_MUX_TEST_SCRIPT]},
  } : {}),
};

const PROFILE_CHANNEL_RE = /^(codex|claude):([a-z0-9][a-z0-9_-]{1,31})$/;

function isValidChannel(channel) {
  return Object.hasOwn(CHANNELS, channel) || PROFILE_CHANNEL_RE.test(String(channel || ""));
}

function safeChannelFileKey(channel) {
  return String(channel || "").replace(/[^a-zA-Z0-9._-]/g, "-");
}

function sockPathFor(channel) {
  if (!isValidChannel(channel)) throw new Error(`Unsupported mux channel: ${channel}`);
  const key = safeChannelFileKey(channel);
  if (process.platform === "win32") return `\\\\.\\pipe\\galiais-mux-${process.pid === Number(process.env.GALIAIS_MUX_OWNER_PID) ? process.pid : (process.env.GALIAIS_MUX_PIPE_TAG || "default")}-${key}`;
  return path.join(MUX_DIR, `${key}.sock`);
}

function metaPathFor(channel, ext) {
  return path.join(MUX_DIR, `${safeChannelFileKey(channel)}.${ext}`);
}

function canConnect(sockPath) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection(sockPath);
    const done = (ok, error) => {
      s.removeAllListeners();
      s.destroy();
      if (error) reject(error); else resolve(ok);
    };
    s.once("connect", () => done(true));
    s.once("error", error => done(false, ["ENOENT", "ECONNREFUSED"].includes(error.code) ? null : error));
    s.setTimeout(1200, () => done(false, new Error("连接后台引擎超时，未替换现有进程")));
  });
}

async function resolveCodexBinaryWithFallback() {
  const inst = await resolveCliInstallation("codex");
  try {
    fs.accessSync(inst.binary, fs.constants.X_OK);
    return inst.binary;
  } catch {
    if (!inst.bundled) {
      const fallback = bundledCliInstallation("codex");
      return fallback.binary;
    }
    return inst.binary;
  }
}

async function resolveCodexChannelSpec() {
  try {
    const envEndpointId = String(process.env.GALIAIS_CODEX_REMOTE_ENDPOINT || "").trim();
    const store = new RemoteEndpointStore();
    const snap = await store.list({includeSecrets: false});
    const activeId = envEndpointId || (snap.verified ? String(snap.activeByEngine?.codex || "").trim() : "");
    if (activeId) {
      const ep = (snap.endpoints || []).find(e => e.id === activeId && e.engine === "codex");
      if (ep) {
        const bridgeScript = path.join(path.dirname(fileURLToPath(import.meta.url)), "native-remote-bridges.mjs");
        if (fs.existsSync(bridgeScript)) {
          return {
            cmd: process.execPath,
            args: [bridgeScript, "--stdio-codex-endpoint", activeId],
          };
        }
      }
    }
  } catch {}
  return {...CHANNELS.codex, cmd: await resolveCodexBinaryWithFallback()};
}

async function acquireStartupLock(lockPath) {
  const deadline = Date.now() + 8000;
  while (true) {
    try {
      const fd = fs.openSync(lockPath, fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY, 0o600);
      try { fs.writeSync(fd, `${process.pid}\n`); } finally { fs.closeSync(fd); }
      let released = false;
      return () => {
        if (released) return;
        released = true;
        try {
          const cur = fs.readFileSync(lockPath, "utf8").trim();
          if (cur === String(process.pid)) fs.unlinkSync(lockPath);
        } catch {}
      };
    } catch (error) {
      if (error?.code !== "EEXIST") throw error;
      let stale = false;
      try {
        const raw = fs.readFileSync(lockPath, "utf8").trim();
        const ownerPid = Number(raw);
        const st = fs.statSync(lockPath);
        if (Date.now() - st.mtimeMs > 15_000) {
          stale = true;
        } else if (Number.isInteger(ownerPid) && ownerPid > 1) {
          try { process.kill(ownerPid, 0); } catch (e) { if (e?.code === "ESRCH") stale = true; }
        }
      } catch (e) {
        if (e?.code === "ENOENT") continue;
        stale = true;
      }
      if (stale) {
        try { fs.unlinkSync(lockPath); } catch {}
        continue;
      }
      if (Date.now() >= deadline) return null;
      await new Promise(r => setTimeout(r, 80));
    }
  }
}

async function resolveChannelSpec(channel) {
  if (channel === "codex") return await resolveCodexChannelSpec();
  if (Object.hasOwn(CHANNELS, channel)) return CHANNELS[channel];
  const m = PROFILE_CHANNEL_RE.exec(String(channel || ""));
  if (!m) throw new Error(`Unsupported mux channel: ${channel}`);
  const [, baseEngine, profileId] = m;
  const profilesRoot = process.env.SOLBRAID_PROFILES_ROOT || "/opt/solbraid-profiles";
  const profileRoot = path.join(profilesRoot, profileId);
  if (baseEngine === "codex") {
    const baseSpec = await resolveCodexChannelSpec();
    const codexHome = path.join(profileRoot, "codex");
    const virtualHome = path.join(profileRoot, "home");
    fs.mkdirSync(codexHome, {recursive: true, mode: 0o700});
    fs.mkdirSync(virtualHome, {recursive: true, mode: 0o700});
    return {...baseSpec, extraEnv: {CODEX_HOME: codexHome, HOME: virtualHome, SOLBRAID_PROFILE_ID: profileId, SOLBRAID_PROFILE_ROOT: profileRoot}};
  }
  const claudeConfigDir = path.join(profileRoot, "claude");
  fs.mkdirSync(claudeConfigDir, {recursive: true, mode: 0o700});
  return {...CHANNELS.claude, extraEnv: {CLAUDE_CONFIG_DIR: claudeConfigDir, SOLBRAID_PROFILE_ID: profileId, SOLBRAID_PROFILE_ROOT: profileRoot}};
}

async function runDaemon(channel) {
  const spec = await resolveChannelSpec(channel);
  const sockPath = sockPathFor(channel);
  const stderrFile = metaPathFor(channel, "stderr");
  const lockPath = metaPathFor(channel, "start.lock");
  fs.mkdirSync(MUX_DIR, {recursive: true, mode: 0o700});
  const releaseStartupLock = await acquireStartupLock(lockPath);
  if (!releaseStartupLock) {
    if (await canConnect(sockPath).catch(() => false)) process.exit(0);
    process.stderr.write(`等待 ${channel} 启动锁超时\n`);
    process.exit(1);
  }
  if (await canConnect(sockPath)) {
    releaseStartupLock();
    process.exit(0);
  }
  try { fs.unlinkSync(sockPath); } catch {}
  try { fs.unlinkSync(stderrFile); } catch {}

  const cwd = fs.existsSync(path.join(HOME, "workspace")) ? path.join(HOME, "workspace") : process.cwd();
  const cliPath = [...await cliPathDirectories(), process.env.PATH || ""].join(":");
  const netCfg = await readDownloadNetwork(HOME).catch(() => null);
  const netEnv = netCfg ? downloadEnvironment(netCfg, process.env) : {};
  const childEnv = {...process.env, ...netEnv, ...(spec.extraEnv || {}), PATH: cliPath, DISABLE_AUTOUPDATER: "1"};
  for (const [k, v] of Object.entries(childEnv)) {
    if (v === undefined) delete childEnv[k];
  }

  const supportsClientState = channel === "agent-hub" || channel === "claude" || channel.startsWith("claude:") || channel === "gateway" ||
    (channel === "test" && process.env.GALIAIS_MUX_TEST_CLIENT_STATE === "1");
  let child = null;
  let childRl = null;
  let terminating = false;
  let respawnTimer = null;
  let crashTimes = [];
  let activeClient = null;
  let initReqId = null;
  let cachedInitRequest = null;
  let silentReinitId = null;
  let reinitTimer = null;
  let recovering = false;
  let lastCrashCode = null;
  let lastCrashSignal = null;
  const queuedInitWaiters = [];
  let cachedInitResult = null;
  let gatewayEndpoint = null;
  let gatewayProviders = null;
  const gatewaySyncRequests = new Map();
  let keepAlive = true;
  let screenOff = false;
  let appForeground = true;
  let activeTurn = false;
  let stdoutPausedForClient = false;
  let clientPausedForStdin = false;
  const activeSessions = new Map();
  const workRequests = new Map();
  let guardLockActive = false;
  let lastGuardRenewAt = 0;
  let orphanTimer = null;
  let ringBytes = 0;
  const ring = []; // JSON strings buffered while client is detached
  const pendingServerReqs = new Map(); // String(id) -> raw JSON line

  function taskScope(msg, signal) {
    const method = typeof msg?.method === "string" ? msg.method : "";
    if (method === "selfBuild/build" || method === "selfBuild/buildAndApply" || method === "toolchain/install") {
      return null;
    }
    const p = msg.params || {};
    const session = p.threadId || p.sessionId || p.session_id;
    if (session) return `${p.agentId || channel}:${session}`;
    return signal ? `${p.agentId || channel}:default` : null;
  }

  function trackWork(msg, direction) {
    const signal = classifyTurnSignal(msg, direction);
    const scope = taskScope(msg, signal);
    const turnId = String(msg.params?.turnId || msg.params?.turn?.id || "");
    if (signal === "start") {
      if (scope) activeSessions.set(scope, turnId || activeSessions.get(scope) || "");
      if (direction === "in" && Object.hasOwn(msg, "id")) workRequests.set(String(msg.id), scope);
    } else if (signal === "end") {
      if (scope) {
        if (!turnId || !activeSessions.get(scope) || activeSessions.get(scope) === turnId) {
          activeSessions.delete(scope);
        }
        const defaultScope = `${msg.params?.agentId || channel}:default`;
        if (scope.endsWith(":default") && activeSessions.size === 1) {
          activeSessions.clear();
        } else if (activeSessions.has(defaultScope) && activeSessions.size === 1) {
          activeSessions.delete(defaultScope);
        }
      }
    }
    if (direction === "out" && !msg.method && Object.hasOwn(msg, "id")) {
      const requestId = String(msg.id);
      const requestScope = workRequests.get(requestId);
      if (msg.error && requestScope && activeSessions.get(requestScope) === "") activeSessions.delete(requestScope);
      workRequests.delete(requestId);
    }
    activeTurn = activeSessions.size > 0 || workRequests.size > 0;
    syncGuardWakeLock();
  }

  function clearWork() {
    activeSessions.clear();
    workRequests.clear();
    activeTurn = false;
    syncGuardWakeLock();
  }

  function publishNotice(method, params) {
    const line = JSON.stringify({method, params: {channel, ...params}});
    if (!sendClient(activeClient, line)) pushRing(line);
  }

  function signalChild(signal) {
    const cur = child;
    if (!cur?.pid) return;
    try {
      if (process.platform === "win32") cur.kill(signal);
      else process.kill(-cur.pid, signal);
    } catch (error) { if (error.code !== "ESRCH") process.stderr.write(`停止 ${channel} 子进程失败：${error.message}\n`); }
  }

  function resumeChildStdout() {
    if (!stdoutPausedForClient) return;
    stdoutPausedForClient = false;
    try { childRl?.resume?.(); } catch {}
    try { child?.stdout?.resume?.(); } catch {}
  }

  function sendToChild(rawLine) {
    if (child?.stdin?.writable) {
      if (child.stdin.writableLength > MAX_CHILD_STDIN_BYTES) {
        process.stderr.write(`${channel} 子进程 stdin 写缓冲超过上限(${MAX_CHILD_STDIN_BYTES}B)，已拒绝过载帧\n`);
        return false;
      }
      try {
        const ok = child.stdin.write(rawLine + "\n");
        if (!ok && !clientPausedForStdin && activeClient && !activeClient.destroyed) {
          clientPausedForStdin = true;
          const sock = activeClient;
          try { sock.pause(); } catch {}
          child.stdin.once("drain", () => {
            clientPausedForStdin = false;
            if (!sock.destroyed) {
              try { sock.resume(); } catch {}
            }
          });
        }
        return true;
      } catch {}
    }
    return false;
  }

  function pushClientStateToBackend() {
    if (!supportsClientState || cachedInitResult === null) return;
    sendToChild(JSON.stringify({
      method: "galiais/clientState",
      params: {attached: Boolean(activeClient), screenOff: Boolean(screenOff), appForeground: Boolean(appForeground)},
    }));
  }

  /**
   * 低耗能按需内核 WakeLock 协同：
   * - 客户端已附着时由 Android 前台服务管理 WakeLock，此处不重复加锁；
   * - 客户端断开（杀后台/划卡）且存在活跃任务时，向 Root guard.ctl 申请有限租约内核 WakeLock；
   * - 任务结束、客户端重连或进程退出时立即释放，空闲期 0 WakeLock 真深睡。
   */
  function syncGuardWakeLock(forceRenew = false) {
    const needKernelLock = Boolean(activeTurn && !activeClient && !terminating);
    if (needKernelLock) {
      const now = Date.now();
      if (!guardLockActive || forceRenew || now - lastGuardRenewAt >= GUARD_RENEW_INTERVAL_MS) {
        if (notifyPowerGuard(`TURN_START ${channel} ${GUARD_TURN_TTL_SEC}`)) {
          guardLockActive = true;
          lastGuardRenewAt = now;
        }
      }
    } else if (guardLockActive) {
      notifyPowerGuard(`TURN_END ${channel}`);
      guardLockActive = false;
      lastGuardRenewAt = 0;
    }
  }

  function scheduleOrphanStop() {
    clearTimeout(orphanTimer);
    if (keepAlive || activeClient) return;
    orphanTimer = setTimeout(() => process.kill(process.pid, "SIGTERM"), 10_000);
  }

  function pushRing(line) {
    const bytes = Buffer.byteLength(line);
    if (bytes > MAX_RING_BYTES) return;
    while (ring.length >= MAX_RING_ITEMS || ringBytes + bytes > MAX_RING_BYTES) {
      const dropped = ring.shift();
      if (dropped) ringBytes -= Buffer.byteLength(dropped);
    }
    ring.push(line);
    ringBytes += bytes;
  }

  function sendClient(socket, line) {
    if (!socket || socket.destroyed || !socket.writable) return false;
    if (socket.writableLength > MAX_CLIENT_WRITE_BYTES) {
      process.stderr.write(`${channel} 客户端 socket 写缓冲超过上限(${MAX_CLIENT_WRITE_BYTES}B)，已断开慢连接保护内存\n`);
      try { socket.destroy(); } catch {}
      resumeChildStdout();
      return false;
    }
    try {
      const ok = socket.write(line + "\n");
      // write(false) 表示数据已进入写队列（严禁重复写入 ring），此时暂停子进程 stdout 施加背压直至 drain。
      if (!ok && socket === activeClient && !stdoutPausedForClient && child?.stdout) {
        stdoutPausedForClient = true;
        try { childRl?.pause?.(); } catch {}
        try { child.stdout.pause(); } catch {}
        socket.once("drain", resumeChildStdout);
      }
      return true;
    } catch {
      return false;
    }
  }

  let stderrTail = "";
  let stderrDirty = false;
  let stderrFlushTimer = null;
  function flushStderrTail() {
    if (stderrFlushTimer) {
      clearTimeout(stderrFlushTimer);
      stderrFlushTimer = null;
    }
    if (!stderrDirty) return;
    stderrDirty = false;
    const trimmed = stderrTail.trim();
    if (!trimmed) return;
    try { fs.writeFileSync(stderrFile, trimmed, {mode: 0o600}); } catch {}
  }
  function persistStderrTail(extra = "", immediate = false) {
    if (extra) {
      stderrTail = (stderrTail + extra).slice(-4096);
      stderrDirty = true;
    }
    if (immediate) {
      flushStderrTail();
      return;
    }
    if (stderrDirty && !stderrFlushTimer) {
      stderrFlushTimer = setTimeout(flushStderrTail, 250);
      stderrFlushTimer.unref?.();
    }
  }

  function spawnBackendChild(isAutoHeal = false) {
    const proc = spawn(spec.cmd, spec.args, {
      cwd,
      env: childEnv,
      stdio: ["pipe", "pipe", "pipe"],
      detached: process.platform !== "win32",
    });
    child = proc;
    if (proc.pid) notifyPowerGuard(`HARDEN ${proc.pid}`);

    const rl = createInterface({input: proc.stdout, crlfDelay: Infinity});
    childRl = rl;
    rl.on("line", line => {
      if (child !== proc || !line.trim()) return;
      let msg;
      try { msg = JSON.parse(line); } catch { return; }

      // 新进程握手完成后再发布恢复状态，初始化信息必须同步给客户端。
      if (silentReinitId !== null && msg.id === silentReinitId) {
        silentReinitId = null;
        clearTimeout(reinitTimer);
        if (msg.result) {
          cachedInitResult = {...msg.result, galiaisGeneration: `${proc.pid}-${Date.now()}`};
          if (channel === "gateway") gatewayEndpoint = {port: msg.result.port, token: msg.result.token};
          sendToChild(JSON.stringify({method: "initialized", params: {}}));
          pushClientStateToBackend();
          recovering = false;
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({id: waiter.id, result: cachedInitResult}));
          }
          if (activeClient && !activeClient.destroyed) {
            while (ring.length > 0) {
              const buffered = ring.shift();
              ringBytes -= Buffer.byteLength(buffered);
              sendClient(activeClient, buffered);
            }
          }
          publishNotice("galiais/daemonRecovered", {code: lastCrashCode, signal: lastCrashSignal, info: cachedInitResult});
        } else {
          persistStderrTail("后端恢复握手失败\n", true);
          signalChild("SIGKILL");
        }
        return;
      }

      // 缓存首次 initialize 握手响应，并唤醒并发等待的初始化请求（含失败响应清理，防 initReqId 永久卡死）
      if (initReqId !== null && msg.id === initReqId) {
        initReqId = null;
        if (msg.result !== undefined) {
          cachedInitResult = {...msg.result, galiaisGeneration: `${proc.pid}-${Date.now()}`};
          if (channel === "gateway") gatewayEndpoint = {port: msg.result.port, token: msg.result.token};
          line = JSON.stringify({...msg, result: cachedInitResult});
          sendToChild(JSON.stringify({method: "initialized", params: {}}));
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({jsonrpc: "2.0", id: waiter.id, result: cachedInitResult}));
          }
          pushClientStateToBackend();
        } else if (msg.error !== undefined) {
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({jsonrpc: "2.0", id: waiter.id, error: msg.error}));
          }
        }
      }

      if (!msg.method && Object.hasOwn(msg, "id")) {
        const config = gatewaySyncRequests.get(String(msg.id));
        if (config && !msg.error) gatewayProviders = config;
        gatewaySyncRequests.delete(String(msg.id));
      }
      trackWork(msg, "out");

      // 跟踪未决反向审批请求，以便重连客户端仍能收到并处理
      if (Object.hasOwn(msg, "id") && typeof msg.method === "string") {
        pendingServerReqs.set(String(msg.id), line);
      } else if (msg.method === "serverRequest/resolved" && msg.params?.requestId !== undefined) {
        pendingServerReqs.delete(String(msg.params.requestId));
      } else if (msg.method === "galiais/requestResolved" && msg.params?.id !== undefined) {
        pendingServerReqs.delete(String(msg.params.id));
      }

      if (!sendClient(activeClient, line)) {
        // 无活跃客户端时仅缓存通知流（反向审批已独立保存在 pendingServerReqs）
        if (!Object.hasOwn(msg, "id") && typeof msg.method === "string") {
          pushRing(line);
        }
      }
    });

    proc.stderr.on("data", chunk => {
      if (child !== proc) return;
      const text = chunk.toString("utf8");
      persistStderrTail(text);
      if (text.includes("No usable sandbox")) {
        const warn = JSON.stringify({method: "galiais/platformWarning", params: {channel, message: "引擎仍要求当前设备不支持的沙箱，请检查引擎配置"}});
        if (!sendClient(activeClient, warn)) pushRing(warn);
      }
    });

    proc.once("exit", (code, signal) => {
      if (child !== proc) return;
      persistStderrTail("", true);
      try { rl.close(); } catch {}
      signalChild("SIGKILL");
      child = null;
      const wasActiveTurn = activeTurn;
      clearWork();
      clearTimeout(reinitTimer);
      silentReinitId = null;

      // 仅在已完成首启握手、keepAlive 开启且非测试通道时执行有界退避自愈，避免首启崩溃吞错或死循环耗电
      const canAutoHeal = !terminating && keepAlive &&
        (channel !== "test" || process.env.GALIAIS_MUX_TEST_AUTO_HEAL === "1") &&
        (cachedInitResult !== null || recovering);
      if (canAutoHeal) {
        const now = Date.now();
        crashTimes = crashTimes.filter(t => now - t < AUTO_HEAL_WINDOW_MS);
        if (crashTimes.length < AUTO_HEAL_MAX_RESTARTS) {
          const delayMs = AUTO_HEAL_BACKOFFS_MS[Math.min(crashTimes.length, AUTO_HEAL_BACKOFFS_MS.length - 1)];
          crashTimes.push(now);
          pendingServerReqs.clear();
          gatewaySyncRequests.clear();
          recovering = true;
          cachedInitResult = null;
          lastCrashCode = code ?? null;
          lastCrashSignal = signal ?? null;
          publishNotice("galiais/daemonRestarting", {code: code ?? null, signal: signal ?? null, hadActiveTurn: wasActiveTurn, backoffMs: delayMs});
          clearTimeout(respawnTimer);
          respawnTimer = setTimeout(() => {
            respawnTimer = null;
            if (terminating) return;
            spawnBackendChild(true);
          }, delayMs);
          return;
        }
      }

      cleanup();
      process.exit(code ?? 1);
    });

    proc.once("error", error => {
      if (child !== proc) return;
      persistStderrTail(`无法启动 ${channel}：${error.message}\n`, true);
      clearWork();
      cleanup();
      process.stderr.write(`无法启动 ${channel}：${error.message}\n`);
      process.exit(1);
    });

    if (isAutoHeal && cachedInitRequest) {
      silentReinitId = `galiais-reinit-${Date.now()}`;
      const reinitPacket = {...cachedInitRequest, id: silentReinitId};
      if (channel === "gateway" && gatewayEndpoint) {
        reinitPacket.params = {...reinitPacket.params, galiaisRestoreGateway: {...gatewayEndpoint, config: gatewayProviders}};
      }
      sendToChild(JSON.stringify(reinitPacket));
      reinitTimer = setTimeout(() => {
        if (child === proc && silentReinitId !== null) signalChild("SIGKILL");
      }, 30_000);
    }
  }

  spawnBackendChild(false);

  const server = net.createServer(socket => {
    const clientRl = createInterface({input: socket, crlfDelay: Infinity});

    clientRl.on("line", line => {
      if (!line.trim()) return;
      let msg;
      try { msg = JSON.parse(line); } catch { return; }

      // 连通性探测不接管会话；只有正式握手才能替换当前客户端。
      if (msg.method === "initialize" && Object.hasOwn(msg, "id")) {
        if (activeClient && activeClient !== socket && !activeClient.destroyed) activeClient.destroy();
        activeClient = socket;
        clearTimeout(orphanTimer);
        if (typeof msg.params?.galiaisKeepAlive === "boolean") {
          keepAlive = msg.params.galiaisKeepAlive;
          delete msg.params.galiaisKeepAlive;
          line = JSON.stringify(msg);
        }
        cachedInitRequest = msg;
        syncGuardWakeLock();
        pushClientStateToBackend();
      } else if (activeClient !== socket) {
        return;
      }

      if (msg.method === "galiais/keepAlive" && Object.hasOwn(msg, "id")) {
        if (typeof msg.params?.keep !== "boolean") {
          sendClient(socket, JSON.stringify({id: msg.id, error: {code: -32602, message: "Invalid keep-alive setting"}}));
          return;
        }
        keepAlive = msg.params.keep;
        scheduleOrphanStop();
        sendClient(socket, JSON.stringify({id: msg.id, result: {keepAlive}}));
        return;
      }

      if (msg.method === "galiais/powerState") {
        // App 汇总的是所有通道状态，不能用它覆盖本通道的任务集合。
        activeTurn = activeSessions.size > 0 || workRequests.size > 0;
        let stateChanged = false;
        if (typeof msg.params?.screenOff === "boolean" && screenOff !== msg.params.screenOff) {
          screenOff = msg.params.screenOff;
          stateChanged = true;
        }
        if (typeof msg.params?.appForeground === "boolean" && appForeground !== msg.params.appForeground) {
          appForeground = msg.params.appForeground;
          stateChanged = true;
        }
        if (stateChanged) {
          pushClientStateToBackend();
        }
        syncGuardWakeLock();
        if (Object.hasOwn(msg, "id")) {
          sendClient(socket, JSON.stringify({id: msg.id, result: {activeTurn, screenOff, appForeground, guardLockActive}}));
        }
        return;
      }

      // 二次重连时直接复用已初始化引擎，避免重复 initialize 报错并冲刷断线期间积压通知
      if (msg.method === "initialize" && Object.hasOwn(msg, "id")) {
        if (recovering) {
          queuedInitWaiters.push({socket, id: msg.id});
          return;
        }
        if (cachedInitResult !== null) {
          sendClient(socket, JSON.stringify({jsonrpc: "2.0", id: msg.id, result: cachedInitResult}));
          while (ring.length > 0) {
            const buffered = ring.shift();
            ringBytes -= Buffer.byteLength(buffered);
            sendClient(socket, buffered);
          }
          for (const pendingLine of pendingServerReqs.values()) {
            sendClient(socket, pendingLine);
          }
          return;
        }
        if (initReqId !== null) {
          queuedInitWaiters.push({socket, id: msg.id});
          return;
        }
        initReqId = msg.id;
      } else if (msg.method === "initialized" && cachedInitResult !== null) {
        return;
      }

      if (recovering) {
        if (Object.hasOwn(msg, "id") && msg.method) {
          sendClient(socket, JSON.stringify({id: msg.id, error: {code: -32001, message: "引擎正在恢复，请稍后重试；之前任务的执行结果需要核对"}}));
        }
        return;
      }
      trackWork(msg, "in");

      // 客户端回复了反向审批请求 -> 从未决表移除
      if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
        pendingServerReqs.delete(String(msg.id));
      }

      if (channel === "gateway" && msg.method === "providers/sync" && Object.hasOwn(msg, "id")) {
        gatewaySyncRequests.set(String(msg.id), msg.params);
      }
      sendToChild(line);
    });

    const detach = () => {
      if (activeClient === socket) {
        activeClient = null;
        resumeChildStdout();
        clientPausedForStdin = false;
        scheduleOrphanStop();
        pushClientStateToBackend();
        syncGuardWakeLock(true);
        if (keepAlive && !terminating && !activeTurn) {
          notifyPowerGuard(`CLIENT_DETACHED ${channel}`);
        }
      }
    };
    socket.once("close", detach);
    socket.once("error", detach);
  });

  const cleanup = () => {
    releaseStartupLock();
    clearTimeout(orphanTimer);
    clearTimeout(respawnTimer);
    clearTimeout(reinitTimer);
    flushStderrTail();
    clearWork();
    try { childRl?.close(); } catch {}
    try { server.close(); } catch {}
    // 旧进程退出时不能删除后来启动的同名通道。
    let ownsChannel = false;
    try { ownsChannel = fs.readFileSync(metaPathFor(channel, "pid"), "utf8").trim() === String(process.pid); } catch {}
    if (ownsChannel) {
      for (const file of [sockPath, ...["pid", "generation", "sha256"].map(ext => metaPathFor(channel, ext)), metaPathFor(channel, `generation.${process.pid}.next`)]) {
        try { fs.unlinkSync(file); } catch (error) { if (error.code !== "ENOENT") process.stderr.write(`清理 ${channel} 失败：${error.message}\n`); }
      }
    }
  };

  server.once("error", error => {
    releaseStartupLock();
    signalChild("SIGTERM");
    process.stderr.write(`无法监听 ${channel}：${error.message}\n`);
    process.exit(1);
  });

  server.listen(sockPath, () => {
    try {
      if (process.platform !== "win32") fs.chmodSync(sockPath, 0o600);
      fs.writeFileSync(metaPathFor(channel, "pid"), String(process.pid), {mode: 0o600});
      const generationFile = metaPathFor(channel, "generation");
      const pending = generationFile + `.${process.pid}.next`;
      fs.writeFileSync(pending, RUNTIME_GENERATION, {mode: 0o600});
      fs.renameSync(pending, generationFile);
      releaseStartupLock();
      notifyPowerGuard(`HARDEN ${process.pid}`);
    } catch (error) {
      cleanup();
      signalChild("SIGTERM");
      process.stderr.write(`无法记录 ${channel} 运行组件版本：${error.message}\n`);
      process.exit(1);
    }
  });

  for (const sig of ["SIGTERM", "SIGINT"]) {
    process.once(sig, () => {
      if (terminating) return;
      terminating = true;
      clearTimeout(orphanTimer);
      clearTimeout(respawnTimer);
      clearTimeout(reinitTimer);
      clearWork();
      try { server.close(); } catch {}
      signalChild("SIGTERM");
      if (!child) {
        cleanup();
        process.exit(0);
        return;
      }
      // 等子进程完全退出（或超时强杀）后再清理 sock/pid，避免并发重启产生双实例
      setTimeout(() => signalChild("SIGKILL"), 3500).unref();
      setTimeout(() => { cleanup(); process.exit(0); }, 4800).unref();
    });
  }
}

async function stopChannelDaemon(channel) {
  const sockPath = sockPathFor(channel);
  const pidFile = metaPathFor(channel, "pid");
  const metaFiles = [sockPath, pidFile, metaPathFor(channel, "generation"), metaPathFor(channel, "sha256")];
  const unlinkAll = () => {
    for (const file of metaFiles) {
      try { fs.unlinkSync(file); } catch (error) { if (error.code !== "ENOENT") throw error; }
    }
  };
  const socketAlive = await canConnect(sockPath).catch(() => false);
  if (!fs.existsSync(pidFile)) {
    if (socketAlive) throw new Error(`${channel} 缺少进程身份，未关闭`);
    unlinkAll();
    return;
  }
  const pid = Number(fs.readFileSync(pidFile, "utf8").trim());
  if (!Number.isInteger(pid) || pid <= 1) {
    if (!socketAlive) { unlinkAll(); return; }
    throw new Error(`${channel} 进程身份无效`);
  }
  let present = true;
  let isOurDaemon = true;
  try { process.kill(pid, 0); } catch (error) {
    if (error.code === "ESRCH") present = false;
    else if (error.code === "EPERM") isOurDaemon = false;
    else throw error;
  }
  if (present && isOurDaemon && process.platform === "linux") {
    try {
      const argv = fs.readFileSync(`/proc/${pid}/cmdline`, "utf8").split("\0");
      const entry = argv.indexOf("--daemon");
      if (!argv.some(arg => arg.endsWith("/guest-mux.mjs")) || entry < 0 || argv[entry + 1] !== channel) {
        isOurDaemon = false;
      }
    } catch {
      isOurDaemon = false;
    }
  }
  if (!isOurDaemon) {
    if (!socketAlive) { unlinkAll(); return; }
    throw new Error(`${channel} 进程身份已变化，未发送信号`);
  }
  if (present) {
    try { process.kill(pid, "SIGTERM"); } catch (e) { if (e.code !== "ESRCH") throw e; }
    for (let i = 0; i < 50 && present; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      try { process.kill(pid, 0); } catch (error) {
        if (error.code === "ESRCH") present = false;
        else throw error;
      }
    }
    if (present) {
      try { process.kill(pid, "SIGKILL"); } catch (e) { if (e.code !== "ESRCH") throw e; }
      for (let i = 0; i < 15 && present; i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
        try { process.kill(pid, 0); } catch (error) {
          if (error.code === "ESRCH") present = false;
          else throw error;
        }
      }
    }
    if (present) throw new Error(`${channel} 进程尚未退出，未确认停止`);
  }
  if (await canConnect(sockPath).catch(() => false)) throw new Error(`${channel} 仍在运行，未确认停止`);
  unlinkAll();
}

async function runProxy(channel) {
  const sockPath = sockPathFor(channel);
  fs.mkdirSync(MUX_DIR, {recursive: true, mode: 0o700});

  // 若检测到旧版 APK 遗留的跨代守护进程，自动平稳替换而不再阻塞要求用户手动重启。
  if (RUNTIME_GENERATION && await canConnect(sockPath).catch(() => false)) {
    const generationFile = metaPathFor(channel, "generation");
    const generation = fs.existsSync(generationFile) ? fs.readFileSync(generationFile, "utf8") : "";
    if (generation !== RUNTIME_GENERATION) {
      await stopChannelDaemon(channel);
    }
  }

  if (!(await canConnect(sockPath))) {
    const selfPath = fileURLToPath(import.meta.url);
    const cwd = fs.existsSync(path.join(HOME, "workspace")) ? path.join(HOME, "workspace") : process.cwd();
    // 部分旧版 Android 的 PRoot 环境无法通过 /proc/self/exe 读取 Node 路径。
    const daemon = spawn(process.execPath || CHANNELS.gateway.cmd, [selfPath, "--daemon", channel], {
      cwd,
      env: process.env,
      detached: true,
      stdio: "ignore",
    });
    let spawnError = null;
    let daemonExited = false;
    daemon.once("error", error => { spawnError = error; });
    daemon.once("exit", () => { daemonExited = true; });
    daemon.unref();

    let connected = false;
    const genFile = metaPathFor(channel, "generation");
    for (let i = 0; i < 60; i++) {
      await new Promise(r => setTimeout(r, 120));
      if (spawnError) throw spawnError;
      if (await canConnect(sockPath) && (!RUNTIME_GENERATION || fs.existsSync(genFile))) { connected = true; break; }
      if (daemonExited) break;
    }
    if (!connected) {
      let detail = "";
      try { detail = fs.readFileSync(metaPathFor(channel, "stderr"), "utf8").trim().slice(-500); } catch {}
      throw new Error(`无法启动常驻守护通道：${channel}${detail ? `（${detail.replace(/\s+/g, " ")}）` : ""}`);
    }
  }

  if (RUNTIME_GENERATION) {
    const generationFile = metaPathFor(channel, "generation");
    const generation = fs.existsSync(generationFile) ? fs.readFileSync(generationFile, "utf8") : "";
    if (generation !== RUNTIME_GENERATION) throw new Error("运行组件版本未能自动切换，请重试启动");
  }

  const sock = net.createConnection(sockPath);
  let receivedFromDaemon = false;
  sock.on("data", () => { receivedFromDaemon = true; });
  process.stdin.pipe(sock);
  sock.pipe(process.stdout);

  let reportedCrash = false;
  const reportCrashTail = () => {
    if (receivedFromDaemon || reportedCrash) return reportedCrash;
    try {
      const detail = fs.readFileSync(metaPathFor(channel, "stderr"), "utf8").trim().slice(-600);
      if (detail) {
        reportedCrash = true;
        process.stderr.write(`Mux daemon (${channel}) stderr: ${detail}\n`);
        return true;
      }
    } catch {}
    return false;
  };
  const done = (code = 0) => {
    try { sock.destroy(); } catch {}
    process.exit(code);
  };
  sock.once("end", () => done(reportCrashTail() ? 1 : 0));
  sock.once("close", () => done(reportCrashTail() ? 1 : 0));
  sock.once("error", err => {
    reportCrashTail();
    process.stderr.write(`Mux connection error (${channel}): ${err.message}\n`);
    done(1);
  });
  process.stdin.once("end", () => sock.end());
  for (const sig of ["SIGTERM", "SIGINT"]) process.once(sig, () => done(0));
}

async function stopAllDaemons() {
  const failures = [];
  for (const channel of ["agent-hub", "claude", "codex", "gateway"]) {
    try {
      await stopChannelDaemon(channel);
    } catch (error) { failures.push(error.message); }
  }
  if (failures.length) throw new Error(failures.join("；"));
}

const args = process.argv.slice(2);
if (args[0] === "--stop-all") {
  stopAllDaemons().catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
} else if (args[0] === "--stop" && args[1]) {
  const ch = args[1];
  if (!Object.hasOwn(CHANNELS, ch)) {
    process.stderr.write(`Unsupported mux channel: ${ch}\n`);
    process.exitCode = 1;
  } else {
    stopChannelDaemon(ch).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  }
} else if (args[0] === "--daemon") {
  runDaemon(args[1]).catch(err => {
    process.stderr.write((err?.message || String(err)) + "\n");
    process.exit(1);
  });
} else {
  runProxy(args[0]).catch(err => {
    process.stderr.write((err?.message || String(err)) + "\n");
    process.exit(1);
  });
}
