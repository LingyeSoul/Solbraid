// 三大桌面端原生远连传输桥接层（Codex / Claude / Antigravity）：
// 严格遵循三家各自公开/官方的本地、SSH、WebSocket 与 CCR 协议，不做任何签名/认证伪造。
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {
  HmacPolicyStore,
  assertNoSecretInArgv,
  stripLocalOnlyToolsForRemote,
  validateSocketSecurity,
} from "./security-policy.mjs";
import {
  buildClaudeCcrHeaders,
  readClaudeAccountCredential,
} from "./remote-desktop-discovery.mjs";

const HOME = process.env.HOME || os.homedir() || "/home/agent";
const DEFAULT_ENDPOINTS_FILE = path.join(HOME, ".solbraid", "remote-endpoints.json");

function resolveClaudeCcrAuth(endpoint) {
  const url = new URL(String(endpoint.url || "https://api.anthropic.com"));
  if (url.protocol !== "https:" || url.username || url.password || url.search || url.hash) {
    throw new Error("Claude CCR 地址必须是无账号信息、查询参数和片段的 HTTPS 地址");
  }
  const baseUrl = url.href.replace(/\/+$/, "");
  const explicitToken = String(endpoint.bearerToken || "").trim();
  if (explicitToken) return {baseUrl, token: explicitToken, orgUuid: ""};
  if (endpoint.accountAuth !== true) throw new Error("请填写此连接的 Token，或启用 Claude 账号认证");
  // 本机账号凭据只能交给官方源，不能随导入的端点或重定向外发。
  if (url.origin !== "https://api.anthropic.com" || url.pathname !== "/") {
    throw new Error("Claude 账号认证仅支持 https://api.anthropic.com；自定义地址请使用独立 Token");
  }
  const cred = readClaudeAccountCredential();
  if (!cred.accessToken) throw new Error("请先登录 Claude 账号，或填写此连接的 Token");
  return {baseUrl, token: cred.accessToken, orgUuid: cred.orgUuid || ""};
}

export const REMOTE_ENDPOINT_KINDS = Object.freeze([
  "codex_ws",                   // Codex Desktop WebsocketTransport: 直连 ws(s):// codex app-server --listen
  "codex_daemon",               // Codex Desktop Local Daemon: 直连 app-server-control.sock
  "codex_ssh",                  // Codex Desktop SSH: 硬化 OpenSSH 拉起/桥接远端 codex app-server
  "claude_ssh",                 // Claude Desktop SSH: 硬化 OpenSSH 直连远端 claude stream-json
  "claude_ccr",                 // Claude Desktop/CLI CCR: 官方 /v1/code/sessions (cse_*) SSE/Browser SDK 桥
  "antigravity_ssh",            // Antigravity Desktop Remote SSH: 12B 防伪造引导 + 远端 agy acp / stream-json + localOnly 降权
  "antigravity_remote_control", // Antigravity CLI remote-control (Boq Mesh) 守护模式
  "antigravity_desktop_host",   // Antigravity DesktopHost ECDSA P-256 配对端点描述
]);

export function assertExecutableRemoteEndpoint(endpoint) {
  if (["antigravity_desktop_host", "antigravity_remote_control"].includes(endpoint.kind)) {
    throw new Error("此端点仅包含发现或配对信息，不能用于会话执行；请配置 Antigravity SSH 连接");
  }
}

/** 构造硬化 OpenSSH 参数（对齐 Claude OpenSSHConnection 与 Antigravity dist/remote/sshArgs.js）。 */
export function buildHardenedSshArgs({
  host,
  user = "",
  port = 22,
  identityFile = "",
  socksPort = 0,
  localForwards = [],
  extraOptions = [],
  remoteCommand = "",
  connectTimeoutSec = 15,
} = {}) {
  const h = String(host || "").trim();
  if (!h || /[\s\r\n]/.test(h) || h.startsWith("-")) {
    throw new Error("无效 SSH 主机名");
  }
  const args = [
    "-T",
    "-o", "BatchMode=yes",
    "-o", "ForwardAgent=no",
    "-o", "PermitLocalCommand=no",
    "-o", "ProxyCommand=none",
    "-o", "ControlMaster=no",
    "-o", "ClearAllForwardings=yes",
    "-o", "StrictHostKeyChecking=accept-new",
    "-o", `ConnectTimeout=${Math.max(3, Math.min(60, Number(connectTimeoutSec) || 15))}`,
    "-o", "ServerAliveInterval=15",
    "-o", "ServerAliveCountMax=3",
  ];
  const p = Number(port) || 22;
  if (p !== 22) {
    if (p < 1 || p > 65535) throw new Error("无效 SSH 端口");
    args.push("-p", String(p));
  }
  if (identityFile) {
    const idPath = String(identityFile).trim();
    if (idPath.startsWith("-")) throw new Error("无效 SSH 密钥路径");
    args.push("-i", idPath, "-o", "IdentitiesOnly=yes");
  }
  if (Number(socksPort) >= 1024 && Number(socksPort) <= 65535) {
    args.push("-o", "ClearAllForwardings=no", "-D", `127.0.0.1:${Number(socksPort)}`);
  }
  for (const fwd of (Array.isArray(localForwards) ? localForwards : [])) {
    const spec = String(fwd || "").trim();
    if (/^(?:127\.0\.0\.1:)?\d+:[a-zA-Z0-9._-]+:\d+$/.test(spec)) {
      args.push("-o", "ClearAllForwardings=no", "-L", spec);
    }
  }
  const allowedExtraSshOptionKeys = new Set([
    "compression",
    "ipqos",
    "addressfamily",
    "ciphers",
    "macs",
    "kexalgorithms",
    "hostkeyalgorithms",
    "pubkeyacceptedalgorithms",
    "serveraliveinterval",
    "serveralivecountmax",
    "connecttimeout",
    "tcpkeepalive",
    "stricthostkeychecking",
    "userknownhostsfile",
    "preferredauthentications",
  ]);
  for (const opt of (Array.isArray(extraOptions) ? extraOptions : [])) {
    const s = String(opt || "").trim();
    const eq = s.indexOf("=");
    if (eq <= 0) continue;
    const key = s.slice(0, eq).toLowerCase();
    const val = s.slice(eq + 1);
    if (!allowedExtraSshOptionKeys.has(key)) continue;
    if (/^[A-Za-z0-9._/@:,-]+$/.test(val)) args.push("-o", s);
  }
  const dest = user && !/[\s\r\n@]/.test(String(user)) ? `${String(user).trim()}@${h}` : h;
  args.push("--", dest);
  if (remoteCommand) args.push(String(remoteCommand));
  assertNoSecretInArgv(args);
  return args;
}

/** 计算 Antigravity DesktopHost 公钥的 8 字节 SHA-256 短指纹（对齐 desktopHost/pairing.js）。 */
export function computeDesktopHostShortFingerprint(publicKeyPemOrSpki) {
  const buf = Buffer.isBuffer(publicKeyPemOrSpki)
    ? publicKeyPemOrSpki
    : Buffer.from(String(publicKeyPemOrSpki || "").trim(), "utf8");
  if (buf.length === 0) throw new Error("公钥内容为空");
  const digest = crypto.createHash("sha256").update(buf).digest("hex");
  return digest.slice(0, 16).match(/.{1,4}/g).join("-");
}

/** 远端端点 HMAC 防篡改存储。 */
export class RemoteEndpointStore {
  constructor(filePath = DEFAULT_ENDPOINTS_FILE, opts = {}) {
    this.store = new HmacPolicyStore(filePath, opts);
    this._writeQueue = Promise.resolve();
  }

  _serializeWrite(fn) {
    const run = this._writeQueue.then(fn, fn);
    this._writeQueue = run.then(() => {}, () => {});
    return run;
  }

  _redact(ep) {
    if (!ep || typeof ep !== "object") return ep;
    const {bearerToken, authToken, ...rest} = ep;
    return {
      ...rest,
      hasToken: Boolean(bearerToken || authToken),
    };
  }

  async list({includeSecrets = false} = {}) {
    const res = await this.store.read({endpoints: [], activeByEngine: {}});
    const endpoints = Array.isArray(res.data?.endpoints) ? res.data.endpoints : [];
    return {
      ok: true,
      verified: res.verified,
      tampered: res.tampered,
      activeByEngine: res.data?.activeByEngine || {},
      endpoints: includeSecrets ? endpoints : endpoints.map(ep => this._redact(ep)),
    };
  }

  async get(id) {
    const res = await this.store.read({endpoints: [], activeByEngine: {}});
    return (res.data?.endpoints || []).find(e => e.id === id) || null;
  }

  async upsert(raw) {
    return await this._serializeWrite(async () => {
      if (!raw || typeof raw !== "object") throw new Error("远端端点配置必须是对象");
      const kind = String(raw.kind || "").trim();
      if (!REMOTE_ENDPOINT_KINDS.includes(kind)) {
        throw new Error(`不支持的远端连接类型：${kind}`);
      }
      const engine = kind.startsWith("codex_") ? "codex"
        : kind.startsWith("claude_") ? "claude"
        : "antigravity";
      const id = String(raw.id || `${kind}-${crypto.randomBytes(4).toString("hex")}`).replace(/[^a-zA-Z0-9._-]/g, "");
      const cur = await this.store.read({endpoints: [], activeByEngine: {}});
      const endpoints = Array.isArray(cur.data?.endpoints) ? [...cur.data.endpoints] : [];
      const existing = endpoints.find(e => e.id === id) || {};
      const entry = {
        id,
        engine,
        kind,
        name: String(raw.name || existing.name || id).trim().slice(0, 80),
        url: String(raw.url ?? existing.url ?? "").trim(),
        socketPath: String(raw.socketPath ?? existing.socketPath ?? "").trim(),
        sshHost: String(raw.sshHost ?? existing.sshHost ?? "").trim(),
        sshUser: String(raw.sshUser ?? existing.sshUser ?? "").trim(),
        sshPort: Number(raw.sshPort ?? existing.sshPort ?? 22) || 22,
        sshIdentityFile: String(raw.sshIdentityFile ?? existing.sshIdentityFile ?? "").trim(),
        remoteCwd: String(raw.remoteCwd ?? existing.remoteCwd ?? "").trim(),
        remoteBinary: String(raw.remoteBinary ?? existing.remoteBinary ?? "").trim(),
        sessionId: String(raw.sessionId ?? existing.sessionId ?? "").trim(),
        transport: String(raw.transport ?? existing.transport ?? "").trim(),
        socksPort: Number(raw.socksPort ?? existing.socksPort ?? 0) || 0,
        zstdCompression: Boolean(raw.zstdCompression ?? existing.zstdCompression ?? false),
        localOnlyGuard: raw.localOnlyGuard !== false,
        bearerToken: raw.bearerToken !== undefined ? String(raw.bearerToken || "") : String(existing.bearerToken || ""),
        accountAuth: Boolean(raw.accountAuth ?? existing.accountAuth ?? false),
        machineName: String(raw.machineName ?? existing.machineName ?? "").trim(),
        webUrl: String(raw.webUrl ?? existing.webUrl ?? "").trim(),
        environmentId: String(raw.environmentId ?? existing.environmentId ?? "").trim(),
        desktopHostPubKey: String(raw.desktopHostPubKey ?? existing.desktopHostPubKey ?? "").trim(),
        desktopHostFingerprint: raw.desktopHostPubKey
          ? computeDesktopHostShortFingerprint(raw.desktopHostPubKey)
          : String(existing.desktopHostFingerprint || ""),
        updatedAt: Date.now(),
      };
      const idx = endpoints.findIndex(e => e.id === id);
      if (idx >= 0) endpoints[idx] = entry; else endpoints.push(entry);
      const activeByEngine = {...(cur.data?.activeByEngine || {})};
      if (raw.setActive === true) {
        assertExecutableRemoteEndpoint(entry);
        activeByEngine[engine] = id;
      }
      await this.store.write({endpoints, activeByEngine});
      return {ok: true, endpoint: this._redact(entry), activeByEngine};
    });
  }

  async setActive(engine, endpointId) {
    return await this._serializeWrite(async () => {
      const cur = await this.store.read({endpoints: [], activeByEngine: {}});
      const endpoints = Array.isArray(cur.data?.endpoints) ? cur.data.endpoints : [];
      const activeByEngine = {...(cur.data?.activeByEngine || {})};
      if (!endpointId) {
        delete activeByEngine[engine];
      } else {
        const ep = endpoints.find(e => e.id === endpointId && e.engine === engine);
        if (!ep) throw new Error(`找不到 ${engine} 远端端点：${endpointId}`);
        assertExecutableRemoteEndpoint(ep);
        activeByEngine[engine] = endpointId;
      }
      await this.store.write({endpoints, activeByEngine});
      return {ok: true, activeByEngine};
    });
  }

  async remove(id) {
    return await this._serializeWrite(async () => {
      const cur = await this.store.read({endpoints: [], activeByEngine: {}});
      const endpoints = (cur.data?.endpoints || []).filter(e => e.id !== id);
      const activeByEngine = {...(cur.data?.activeByEngine || {})};
      for (const [eng, activeId] of Object.entries(activeByEngine)) {
        if (activeId === id) delete activeByEngine[eng];
      }
      await this.store.write({endpoints, activeByEngine});
      return {ok: true, activeByEngine};
    });
  }
}

/**
 * Codex Desktop 原生远连传输实现：
 * 支持 ws(s):// (WebsocketTransport)、本地 Daemon Socket (app-server-control.sock) 与 SSH 远端 codex app-server。
 */
export class CodexRemoteTransport {
  constructor(endpoint, {onMessage, onClose, onStatus} = {}) {
    this.endpoint = endpoint;
    this.onMessage = onMessage || (() => {});
    this.onClose = onClose || (() => {});
    this.onStatus = onStatus || (() => {});
    this.ws = null;
    this.socket = null;
    this.proc = null;
    this.closed = false;
    this.pendingQueue = [];
  }

  async connect() {
    this.closed = false;
    switch (this.endpoint.kind) {
      case "codex_ws": return this._connectWebSocket();
      case "codex_daemon": return this._connectDaemonSocket();
      case "codex_ssh": return this._connectSsh();
      default: throw new Error(`CodexRemoteTransport 不支持类型：${this.endpoint.kind}`);
    }
  }

  _connectWebSocket() {
    const rawUrl = String(this.endpoint.url || "").trim();
    if (!/^wss?:\/\//i.test(rawUrl)) throw new Error("Codex WebSocket 端点必须以 ws:// 或 wss:// 开头");
    if (typeof globalThis.WebSocket !== "function") {
      throw new Error("当前 Node 运行时不支持原生 WebSocket");
    }
    return new Promise((resolve, reject) => {
      const token = String(this.endpoint.bearerToken || "").trim();
      const ws = token
        ? new globalThis.WebSocket(rawUrl, {headers: {Authorization: `Bearer ${token}`}})
        : new globalThis.WebSocket(rawUrl);
      try { ws.binaryType = "arraybuffer"; } catch {}
      this.ws = ws;
      let opened = false;
      const timer = setTimeout(() => {
        reject(new Error("Codex WebSocket 握手超时"));
        ws.close();
      }, 15_000);
      const onOpen = () => {
        clearTimeout(timer);
        opened = true;
        this.onStatus({state: "connected", kind: "codex_ws", url: rawUrl});
        while (this.pendingQueue.length > 0 && ws.readyState === 1) {
          ws.send(this.pendingQueue.shift());
        }
        resolve({ok: true, transport: "codex_ws", url: rawUrl});
      };
      ws.addEventListener("open", onOpen, {once: true});
      ws.addEventListener("message", ev => {
        const text = typeof ev.data === "string" ? ev.data : Buffer.from(ev.data).toString("utf8");
        for (const line of text.split(/\r?\n/)) {
          const trimmed = line.trim();
          if (trimmed) this.onMessage(trimmed);
        }
      });
      ws.addEventListener("error", err => {
        if (!opened) {
          clearTimeout(timer);
          reject(new Error(`连接 Codex WebSocket 失败：${err?.message || "握手失败"}`));
          ws.close();
        }
      });
      ws.addEventListener("close", ev => {
        clearTimeout(timer);
        this.ws = null;
        if (!opened) reject(new Error(`Codex WebSocket 握手未完成（${ev.code}）`));
        const reason = this.closed ? "closed" : "connection_lost";
        this.closed = true;
        this.pendingQueue.length = 0;
        // 交由通道所有者重建初始化与线程状态，不能只重连套接字后重发业务请求。
        this.onClose({reason, code: ev.code});
      });
    });
  }

  _connectDaemonSocket() {
    const sockPath = this.endpoint.socketPath
      || path.join(process.env.CODEX_HOME || path.join(HOME, ".codex"), "app-server-control", "app-server-control.sock");
    const check = validateSocketSecurity(sockPath, {requireExists: true, requireDir0700: false});
    if (!check.ok) throw new Error(`Codex Daemon Socket 安全校验失败：${check.reason}`);
    return new Promise((resolve, reject) => {
      const sock = net.createConnection(check.path);
      this.socket = sock;
      let opened = false;
      sock.once("connect", () => {
        opened = true;
        this.onStatus({state: "connected", kind: "codex_daemon", socketPath: check.path});
        const rl = createInterface({input: sock, crlfDelay: Infinity});
        rl.on("line", line => { const t = line.trim(); if (t) this.onMessage(t); });
        while (this.pendingQueue.length > 0) sock.write(`${this.pendingQueue.shift()}\n`);
        resolve({ok: true, transport: "codex_daemon", socketPath: check.path});
      });
      sock.once("error", err => {
        if (!opened) reject(new Error(`连接 Codex Daemon 失败：${err?.message || err}`));
      });
      sock.once("close", () => {
        this.socket = null;
        if (opened) this.onClose({reason: "daemon_closed"});
      });
    });
  }

  _connectSsh() {
    const bin = this.endpoint.remoteBinary || "codex";
    const remoteCmd = this.endpoint.remoteCwd
      ? `cd ${shellSingleQuote(this.endpoint.remoteCwd)} && exec ${shellSingleQuote(bin)} app-server --listen stdio://`
      : `exec ${shellSingleQuote(bin)} app-server --listen stdio://`;
    const sshArgs = buildHardenedSshArgs({
      host: this.endpoint.sshHost,
      user: this.endpoint.sshUser,
      port: this.endpoint.sshPort,
      identityFile: this.endpoint.sshIdentityFile,
      remoteCommand: remoteCmd,
    });
    const proc = spawn("ssh", sshArgs, {stdio: ["pipe", "pipe", "pipe"]});
    this.proc = proc;
    const rl = createInterface({input: proc.stdout, crlfDelay: Infinity});
    rl.on("line", line => { const t = line.trim(); if (t) this.onMessage(t); });
    let stderrTail = "";
    let closeSent = false;
    const emitClose = info => {
      if (closeSent) return;
      closeSent = true;
      this.proc = null;
      this.onClose(info);
    };
    proc.stderr.setEncoding("utf8");
    proc.stderr.on("data", chunk => { stderrTail = (stderrTail + chunk).slice(-2048); });
    proc.once("error", err => emitClose({reason: "ssh_error", error: err?.message || String(err), stderr: stderrTail.trim()}));
    proc.once("exit", (code, signal) => emitClose({reason: "ssh_exit", code, signal, stderr: stderrTail.trim()}));
    this.onStatus({state: "connected", kind: "codex_ssh", host: this.endpoint.sshHost});
    while (this.pendingQueue.length > 0 && proc.stdin.writable) {
      proc.stdin.write(`${this.pendingQueue.shift()}\n`);
    }
    return Promise.resolve({ok: true, transport: "codex_ssh", host: this.endpoint.sshHost});
  }

  sendLine(line) {
    if (this.closed) throw new Error("Codex 远端连接已关闭，请重新初始化连接");
    const text = String(line || "").trim();
    if (!text) return;
    if (this.ws && this.ws.readyState === 1) {
      this.ws.send(text);
    } else if (this.socket && this.socket.writable) {
      this.socket.write(`${text}\n`);
    } else if (this.proc?.stdin?.writable) {
      this.proc.stdin.write(`${text}\n`);
    } else {
      if (this.pendingQueue.length < 256) this.pendingQueue.push(text);
    }
  }

  close() {
    this.closed = true;
    try { this.ws?.close(); } catch {}
    try { this.socket?.destroy(); } catch {}
    try { this.proc?.kill("SIGTERM"); } catch {}
    this.ws = null; this.socket = null; this.proc = null;
  }
}

export function shellSingleQuote(value) {
  return `'${String(value ?? "").replace(/'/g, `'\\''`)}'`;
}

/**
 * Claude Desktop / Claude Code 原生远连传输：
 * 1) claude_ssh: 硬化 OpenSSH 隧道直连远端 claude --input-format stream-json --output-format stream-json --verbose
 * 2) claude_ccr: 官方 Anthropic CCR (/v1/code/sessions/{id}/events/stream SSE + POST /events) 直连远端桌面/CLI 会话
 */
export class ClaudeRemoteTransport {
  constructor(endpoint, {onMessage, onClose, onStatus} = {}) {
    this.endpoint = endpoint;
    this.onMessage = onMessage || (() => {});
    this.onClose = onClose || (() => {});
    this.onStatus = onStatus || (() => {});
    this.proc = null;
    this.abortCtl = null;
    this.lastSeq = 0;
    this.closed = false;
  }

  async connect({resumeSessionId = "", model = "", permissionMode = ""} = {}) {
    this.closed = false;
    if (this.endpoint.kind === "claude_ssh") {
      return this._connectSsh({resumeSessionId, model, permissionMode});
    }
    if (this.endpoint.kind === "claude_ccr") {
      return this._connectCcr();
    }
    throw new Error(`ClaudeRemoteTransport 不支持类型：${this.endpoint.kind}`);
  }

  _connectSsh({resumeSessionId, model, permissionMode}) {
    const bin = this.endpoint.remoteBinary || "claude";
    const cliParts = [shellSingleQuote(bin), "-p", "--output-format", "stream-json", "--input-format", "stream-json", "--include-partial-messages", "--verbose"];
    if (resumeSessionId) cliParts.push("--resume", shellSingleQuote(resumeSessionId));
    if (model) cliParts.push("--model", shellSingleQuote(model));
    if (permissionMode) cliParts.push("--permission-mode", shellSingleQuote(permissionMode));
    const remoteCmd = this.endpoint.remoteCwd
      ? `cd ${shellSingleQuote(this.endpoint.remoteCwd)} && exec ${cliParts.join(" ")}`
      : `exec ${cliParts.join(" ")}`;
    const sshArgs = buildHardenedSshArgs({
      host: this.endpoint.sshHost,
      user: this.endpoint.sshUser,
      port: this.endpoint.sshPort,
      identityFile: this.endpoint.sshIdentityFile,
      remoteCommand: remoteCmd,
    });
    const proc = spawn("ssh", sshArgs, {stdio: ["pipe", "pipe", "pipe"]});
    this.proc = proc;
    const rl = createInterface({input: proc.stdout, crlfDelay: Infinity});
    rl.on("line", line => {
      const t = line.trim();
      if (!t.startsWith("{")) return;
      try { this.onMessage(JSON.parse(t)); } catch {}
    });
    let stderrTail = "";
    let closeSent = false;
    const emitClose = info => {
      if (closeSent) return;
      closeSent = true;
      this.proc = null;
      this.onClose(info);
    };
    proc.stderr.setEncoding("utf8");
    proc.stderr.on("data", d => { stderrTail = (stderrTail + d).slice(-2048); });
    proc.once("error", err => emitClose({reason: "ssh_error", error: err?.message || String(err), stderr: stderrTail.trim()}));
    proc.once("exit", (code, signal) => emitClose({reason: "ssh_exit", code, signal, stderr: stderrTail.trim()}));
    this.onStatus({state: "connected", kind: "claude_ssh", host: this.endpoint.sshHost});
    return Promise.resolve({ok: true, transport: "claude_ssh", host: this.endpoint.sshHost});
  }

  _resolveCcrAuth() {
    return resolveClaudeCcrAuth(this.endpoint);
  }

  async _connectCcr() {
    const sessionId = String(this.endpoint.sessionId || "").trim();
    if (!sessionId) throw new Error("Claude CCR 连接缺少远端 sessionId（cse_* / session_*）");
    const {baseUrl, token, orgUuid} = this._resolveCcrAuth();
    this.abortCtl = new AbortController();
    const streamUrl = `${baseUrl}/v1/code/sessions/${encodeURIComponent(sessionId)}/events/stream?from_sequence_num=${this.lastSeq}`;
    const res = await fetch(streamUrl, {
      method: "GET",
      redirect: "error",
      headers: {
        ...buildClaudeCcrHeaders(token, {orgUuid, includeBeta: true}),
        "Accept": "text/event-stream",
      },
      signal: this.abortCtl.signal,
    });
    if (!res.ok || !res.body) {
      throw new Error(`Claude CCR SSE 连接失败（HTTP ${res.status}）`);
    }
    this.onStatus({state: "connected", kind: "claude_ccr", sessionId});
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    (async () => {
      let buf = "";
      let closeEmitted = false;
      const emitCcrClose = info => {
        if (closeEmitted || this.closed) return;
        closeEmitted = true;
        this.onClose(info);
      };
      try {
        while (!this.closed) {
          const {done, value} = await reader.read();
          if (done) break;
          buf += decoder.decode(value, {stream: true});
          if (buf.length > 4 * 1024 * 1024) {
            throw new Error("Claude CCR SSE 单帧缓冲超过 4MB 上限");
          }
          let sepMatch;
          while ((sepMatch = /\r?\n\r?\n/.exec(buf)) !== null) {
            const frame = buf.slice(0, sepMatch.index);
            buf = buf.slice(sepMatch.index + sepMatch[0].length);
            const lines = frame.split(/\r?\n/);
            const idLine = lines.find(l => l.startsWith("id:"));
            if (idLine) {
              const seqFromId = Number(idLine.slice(3).trim());
              if (Number.isFinite(seqFromId) && seqFromId > this.lastSeq) this.lastSeq = seqFromId;
            }
            const dataLines = lines.filter(l => l.startsWith("data:")).map(l => l.slice(5).trim());
            if (dataLines.length === 0) continue;
            const raw = dataLines.join("\n");
            if (raw === "[DONE]") continue;
            try {
              const ev = JSON.parse(raw);
              if (Number.isFinite(Number(ev.sequence_num))) this.lastSeq = Math.max(this.lastSeq, Number(ev.sequence_num));
              // CCR SSE 帧通常包裹为 { event_id, sequence_num, payload: { type: "assistant" | "result" | ... } }
              const unwrapped = ev?.payload && typeof ev.payload === "object" && typeof ev.payload.type === "string"
                ? ev.payload
                : ev;
              this.onMessage(unwrapped);
            } catch {}
          }
        }
      } catch (err) {
        emitCcrClose({reason: "ccr_error", error: err?.message || String(err)});
      } finally {
        emitCcrClose({reason: "ccr_eof"});
      }
    })();
    return {ok: true, transport: "claude_ccr", sessionId, lastSeq: this.lastSeq};
  }

  async sendMessage(payload) {
    if (this.endpoint.kind === "claude_ssh") {
      if (!this.proc?.stdin?.writable) throw new Error("Claude SSH 管道未就绪");
      const line = typeof payload === "string" ? payload : JSON.stringify(payload);
      this.proc.stdin.write(`${line}\n`);
      return {ok: true};
    }
    if (this.endpoint.kind === "claude_ccr") {
      const sessionId = String(this.endpoint.sessionId || "").trim();
      const {baseUrl, token, orgUuid} = this._resolveCcrAuth();
      const bodyObj = payload && Array.isArray(payload.events)
        ? payload
        : {events: [{payload: typeof payload === "string" ? JSON.parse(payload) : payload}]};
      const res = await fetch(`${baseUrl}/v1/code/sessions/${encodeURIComponent(sessionId)}/events`, {
        method: "POST",
        redirect: "error",
        signal: AbortSignal.timeout(30_000),
        headers: buildClaudeCcrHeaders(token, {orgUuid, includeBeta: true}),
        body: JSON.stringify(bodyObj),
      });
      if (!res.ok) throw new Error(`发送 Claude CCR 事件失败（HTTP ${res.status}）`);
      return {ok: true};
    }
    throw new Error(`不支持的发送通道：${this.endpoint.kind}`);
  }

  async interrupt() {
    if (this.endpoint.kind === "claude_ccr") {
      await this.sendMessage({
        type: "control_request",
        request_id: `int-${crypto.randomUUID()}`,
        request: {subtype: "interrupt"},
      }).catch(() => {});
      return true;
    }
    if (this.endpoint.kind === "claude_ssh" && this.proc) {
      try { this.proc.kill("SIGINT"); return true; } catch { return false; }
    }
    return false;
  }

  close() {
    this.closed = true;
    try { this.abortCtl?.abort(); } catch {}
    try { this.proc?.kill("SIGTERM"); } catch {}
    this.abortCtl = null; this.proc = null;
  }
}

/**
 * Antigravity Desktop 原生远连引导与传输（对齐 dist/remote/bootstrapProtocol.js）：
 * 1) 生成 12 字节随机防伪造 Marker 探测远端 agy / antigravity 二进制与版本；
 * 2) 通过硬化 OpenSSH 启动远端 agy acp 或双向 stream-json，并强制剥离 localOnly 本机高危工具。
 */
export async function probeAntigravityRemoteSsh(endpoint, {timeoutMs = 15_000} = {}) {
  const marker = crypto.randomBytes(12).toString("hex");
  const candidateBin = endpoint.remoteBinary || "";
  const probeScript = [
    `M=${shellSingleQuote(marker)}`,
    candidateBin
      ? `BIN=${shellSingleQuote(candidateBin)}`
      : `BIN=$(command -v agy || command -v antigravity || echo "")`,
    `if [ -z "$BIN" ]; then echo "__AGY_BOOT_ERR__:$M:NOT_FOUND"; exit 2; fi`,
    `VER=$("$BIN" --version 2>/dev/null | head -n 1 | tr -d '\\r')`,
    `echo "__AGY_BOOT_OK__:$M:$BIN:$VER"`,
  ].join("; ");
  const sshArgs = buildHardenedSshArgs({
    host: endpoint.sshHost,
    user: endpoint.sshUser,
    port: endpoint.sshPort,
    identityFile: endpoint.sshIdentityFile,
    remoteCommand: `sh -lc ${shellSingleQuote(probeScript)}`,
    connectTimeoutSec: Math.ceil(timeoutMs / 1000),
  });
  return await new Promise((resolve, reject) => {
    const proc = spawn("ssh", sshArgs, {stdio: ["ignore", "pipe", "pipe"]});
    let out = "", err = "", done = false;
    const timer = setTimeout(() => {
      if (done) return;
      done = true;
      try { proc.kill("SIGTERM"); } catch {}
      reject(new Error("Antigravity 远端 SSH 引导探测超时"));
    }, timeoutMs);
    proc.stdout.setEncoding("utf8");
    proc.stderr.setEncoding("utf8");
    proc.stdout.on("data", d => { out += d; });
    proc.stderr.on("data", d => { err += d; });
    proc.once("error", e => { if (!done) { done = true; clearTimeout(timer); reject(e); } });
    proc.once("close", code => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      const okPrefix = `__AGY_BOOT_OK__:${marker}:`;
      const errPrefix = `__AGY_BOOT_ERR__:${marker}:`;
      for (const line of out.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed.startsWith(okPrefix)) {
          const rest = trimmed.slice(okPrefix.length);
          const sep = rest.indexOf(":");
          const remoteBinary = sep >= 0 ? rest.slice(0, sep) : rest;
          const version = sep >= 0 ? rest.slice(sep + 1) : "";
          resolve({ok: true, markerVerified: true, remoteBinary, version, localOnlyGuarded: true});
          return;
        }
        if (trimmed.startsWith(errPrefix)) {
          reject(new Error(`远端主机未安装 agy / antigravity CLI（${trimmed.slice(errPrefix.length)}）`));
          return;
        }
      }
      reject(new Error(`Antigravity 远端引导校验失败（防伪造 Marker 不匹配，exit=${code}）：${err.trim() || out.trim()}`));
    });
  });
}

/** 构造 Antigravity Remote SSH 进程参数（供 AcpDriver 或双向 Stream-JSON 直接 spawn）。 */
export function buildAntigravityRemoteSpawnSpec(endpoint, {transport = "acp", extraArgs = []} = {}) {
  const bin = endpoint.remoteBinary || "agy";
  const subArgs = transport === "stream-json"
    ? ["--input-format", "stream-json", "--output-format", "stream-json", ...extraArgs]
    : ["acp", ...extraArgs];
  const escaped = [shellSingleQuote(bin), ...subArgs.map(shellSingleQuote)].join(" ");
  const remoteCmd = endpoint.remoteCwd
    ? `cd ${shellSingleQuote(endpoint.remoteCwd)} && exec ${escaped}`
    : `exec ${escaped}`;
  const sshArgs = buildHardenedSshArgs({
    host: endpoint.sshHost,
    user: endpoint.sshUser,
    port: endpoint.sshPort,
    identityFile: endpoint.sshIdentityFile,
    socksPort: endpoint.socksPort,
    remoteCommand: remoteCmd,
  });
  return {
    command: "ssh",
    args: sshArgs,
    isRemote: true,
    localOnlyGuard: endpoint.localOnlyGuard !== false,
    filterMcpServers: servers => (endpoint.localOnlyGuard !== false ? stripLocalOnlyToolsForRemote(servers) : servers),
  };
}

/** 托管本机官方 remote-control 守护（支持 Claude `claude remote-control` 与 Antigravity `agy remote-control`）。 */
export class NativeRemoteControlDaemonManager {
  constructor({onEvent} = {}) {
    this.onEvent = onEvent || (() => {});
    this.daemons = new Map(); // engine -> {proc, startedAt, status, bridgeUrl, sessionId, logTail}
  }

  status(engine = null) {
    const snap = (eng, d) => ({
      engine: eng,
      running: Boolean(d?.proc && !d.proc.killed && d.proc.exitCode === null),
      pid: d?.proc?.pid || null,
      startedAt: d?.startedAt || 0,
      status: d?.status || "stopped",
      bridgeUrl: d?.bridgeUrl || "",
      sessionId: d?.sessionId || "",
      logTail: (d?.logTail || []).slice(-12),
    });
    if (engine) return snap(engine, this.daemons.get(engine));
    return {
      claude: snap("claude", this.daemons.get("claude")),
      antigravity: snap("antigravity", this.daemons.get("antigravity")),
    };
  }

  async start({engine, binary, cwd = path.join(HOME, "workspace"), env = process.env, extraArgs = []} = {}) {
    if (!["claude", "antigravity"].includes(engine)) {
      throw new Error(`仅支持 claude / antigravity 原生 remote-control 守护（收到 ${engine}）`);
    }
    const existing = this.daemons.get(engine);
    if (existing?.proc && !existing.proc.killed && existing.proc.exitCode === null) {
      return this.status(engine);
    }
    const bin = String(binary || (engine === "claude" ? "claude" : "agy"));
    const args = engine === "antigravity"
      ? ["remote-control", "start", ...(Array.isArray(extraArgs) ? extraArgs : [])]
      : ["remote-control", ...(Array.isArray(extraArgs) ? extraArgs : [])];
    assertNoSecretInArgv(args);
    const proc = spawn(bin, args, {cwd, env, stdio: ["ignore", "pipe", "pipe"]});
    const state = {proc, binary: bin, cwd, env, startedAt: Date.now(), status: "starting", bridgeUrl: "", sessionId: "", logTail: []};
    this.daemons.set(engine, state);
    const handleLine = line => {
      const t = String(line || "").trim();
      if (!t) return;
      state.logTail.push(t);
      if (state.logTail.length > 40) state.logTail.shift();
      const urlMatch = t.match(/https?:\/\/[^\s"'<>]+/);
      if (urlMatch) state.bridgeUrl = urlMatch[0];
      const cseMatch = t.match(/\bcse_[a-zA-Z0-9_-]+\b/);
      if (cseMatch) state.sessionId = cseMatch[0];
      if (/ready|connected|listening|session/i.test(t) && state.status === "starting") {
        state.status = "running";
      }
      this.onEvent({engine, ...this.status(engine)});
    };
    createInterface({input: proc.stdout, crlfDelay: Infinity}).on("line", handleLine);
    createInterface({input: proc.stderr, crlfDelay: Infinity}).on("line", handleLine);
    proc.once("error", err => {
      state.status = "error";
      state.logTail.push(`启动失败：${err?.message || err}`);
      if (state.logTail.length > 40) state.logTail.shift();
      this.onEvent({engine, ...this.status(engine)});
    });
    proc.once("exit", (code, signal) => {
      state.status = code === 0 ? "stopped" : `exited(${code ?? signal})`;
      this.onEvent({engine, ...this.status(engine)});
    });
    return this.status(engine);
  }

  stop(engine) {
    const d = this.daemons.get(engine);
    if (d?.proc) {
      try { d.proc.kill("SIGTERM"); } catch {}
      d.status = "stopped";
    }
    return this.status(engine);
  }

  stopAll() {
    for (const eng of this.daemons.keys()) this.stop(eng);
  }
}

/** 通用远端端点连通性探测。 */
export async function testRemoteEndpoint(endpoint) {
  if (!endpoint || typeof endpoint !== "object") throw new Error("缺少远端端点配置");
  switch (endpoint.kind) {
    case "codex_ws": {
      const tr = new CodexRemoteTransport(endpoint);
      try {
        const res = await tr.connect();
        return {...res, detail: `已成功建立 Codex WebSocket 原生通道（${endpoint.url}）`};
      } finally { tr.close(); }
    }
    case "codex_daemon": {
      const tr = new CodexRemoteTransport(endpoint);
      try {
        const res = await tr.connect();
        return {...res, detail: `已通过四重安全校验并连接 Codex Daemon（${res.socketPath}）`};
      } finally { tr.close(); }
    }
    case "codex_ssh": {
      const sshArgs = buildHardenedSshArgs({
        host: endpoint.sshHost, user: endpoint.sshUser, port: endpoint.sshPort, identityFile: endpoint.sshIdentityFile,
        remoteCommand: `${shellSingleQuote(endpoint.remoteBinary || "codex")} --version`,
      });
      return await runQuickProbe("ssh", sshArgs, "Codex SSH");
    }
    case "claude_ssh": {
      const sshArgs = buildHardenedSshArgs({
        host: endpoint.sshHost, user: endpoint.sshUser, port: endpoint.sshPort, identityFile: endpoint.sshIdentityFile,
        remoteCommand: `${shellSingleQuote(endpoint.remoteBinary || "claude")} --version`,
      });
      return await runQuickProbe("ssh", sshArgs, "Claude SSH");
    }
    case "claude_ccr": {
      if (!endpoint.sessionId) throw new Error("缺少 CCR 会话 ID（cse_* / session_*）");
      const {baseUrl, token, orgUuid} = resolveClaudeCcrAuth(endpoint);
      const res = await fetch(`${baseUrl}/v1/code/sessions/${encodeURIComponent(endpoint.sessionId)}`, {
        headers: buildClaudeCcrHeaders(token, {orgUuid, includeBeta: true}),
        redirect: "error",
        signal: AbortSignal.timeout(15_000),
      });
      if (!res.ok) throw new Error(`Claude CCR 探测失败（HTTP ${res.status}）`);
      const info = await res.json().catch(() => null);
      const title = info?.title ? `「${info.title}」` : "";
      const st = info?.worker_status || info?.status || "";
      return {ok: true, transport: "claude_ccr", detail: `CCR 会话 ${endpoint.sessionId}${title}${st ? ` (${st})` : ""} 可达`};
    }
    case "antigravity_ssh":
      return await probeAntigravityRemoteSsh(endpoint);
    case "antigravity_desktop_host":
    case "antigravity_remote_control":
      assertExecutableRemoteEndpoint(endpoint);
      throw new Error("此端点不支持会话连接");
    default:
      throw new Error(`不支持探测类型：${endpoint.kind}`);
  }
}

function runQuickProbe(cmd, args, label) {
  return new Promise((resolve, reject) => {
    const proc = spawn(cmd, args, {stdio: ["ignore", "pipe", "pipe"]});
    let out = "", err = "", done = false;
    const timer = setTimeout(() => {
      if (done) return;
      done = true;
      try { proc.kill("SIGTERM"); } catch {}
      reject(new Error(`${label} 探测超时`));
    }, 15_000);
    proc.stdout.setEncoding("utf8");
    proc.stderr.setEncoding("utf8");
    proc.stdout.on("data", d => { out += d; });
    proc.stderr.on("data", d => { err += d; });
    proc.once("error", e => { if (!done) { done = true; clearTimeout(timer); reject(e); } });
    proc.once("close", code => {
      if (done) return;
      done = true; clearTimeout(timer);
      if (code === 0) resolve({ok: true, version: out.trim().split(/\r?\n/)[0] || "", detail: `${label} 可达：${out.trim()}`});
      else reject(new Error(`${label} 探测失败（exit=${code}）：${err.trim() || out.trim()}`));
    });
  });
}

// 作为独立 stdio JSON-RPC 桥接进程运行（供 guest-mux.mjs 无缝将 codex 通道切换到远端 Codex WS/Daemon/SSH 端点）
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const idx = process.argv.indexOf("--stdio-codex-endpoint");
  if (idx >= 0 && process.argv[idx + 1]) {
    const endpointId = process.argv[idx + 1];
    const store = new RemoteEndpointStore();
    const ep = await store.get(endpointId);
    if (!ep) {
      process.stderr.write(`Codex 远端端点不存在：${endpointId}\n`);
      process.exit(2);
    }
    const tr = new CodexRemoteTransport(ep, {
      onMessage: line => process.stdout.write(`${line}\n`),
      onClose: info => {
        process.stderr.write(`Codex 远端传输已关闭：${JSON.stringify(info)}\n`);
        process.exit(info?.reason === "closed" ? 0 : 1);
      },
    });
    await tr.connect();
    const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
    rl.on("line", line => tr.sendLine(line));
    rl.on("close", () => { tr.close(); process.exit(0); });
    process.on("SIGTERM", () => { tr.close(); process.exit(0); });
    process.on("SIGINT", () => { tr.close(); process.exit(0); });
  }
}
