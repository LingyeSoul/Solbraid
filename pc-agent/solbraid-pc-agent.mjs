#!/usr/bin/env node
// Solbraid 跨平台电脑端 Computer Use 守护代理（Windows 10/11 + macOS + Linux，零第三方依赖）
// 支持：LAN 直连 / USB adb reverse / SSH 端口转发 / 公网 TLS / 反连中继（--relay）
// 安全：256-bit 配对令牌 + HMAC-SHA256 时间戳/Nonce 防重放 + 三档权限护栏 + 急停文件 STOP + 审计日志
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import https from "node:https";
import {fileURLToPath} from "node:url";
import {createPrivateKey, X509Certificate, createHash, createHmac, randomBytes, timingSafeEqual} from "node:crypto";
import {collectSystemInfo, normalizeFileAction, fileActionPolicy, handleDebugAction, handleFilesAction, runShellCommand} from "./backends/common.mjs";
import {handleBrowserCdp, closeAllCdpConnections} from "./backends/browser-cdp.mjs";
import {createUsbPhoneWatcher} from "./usb-watcher.mjs";
import * as winBackend from "./backends/windows.mjs";
import * as macBackend from "./backends/macos.mjs";
import * as linuxBackend from "./backends/linux.mjs";

const CONFIG_DIR = path.join(os.homedir(), ".solbraid-pc-agent");
const CONFIG_FILE = path.join(CONFIG_DIR, "config.json");
const STOP_FILE = path.join(CONFIG_DIR, "STOP");
const AUDIT_FILE = path.join(CONFIG_DIR, "audit.jsonl");

const VALID_PERMS = new Set(["observe", "operate", "admin"]);
const HIGH_RISK_SHELL_RE = /\b(rm\s+-rf|rmdir\s+\/s|del\s+\/[fq]|format\s+[a-z]:|diskpart|shutdown|reboot|poweroff|halt|mkfs|dd\s+if=|reg\s+delete|bcdedit|Remove-Item\s+.*-Recurse\s+.*-Force|Stop-Computer|Restart-Computer|Clear-Disk)\b/i;

const HARD_DENY_DESKTOP_APP_TOKENS = [
  "1password", "bitwarden", "keepass", "keepassxc", "lastpass", "dashlane", "enpass",
  "keychain access", "com.apple.keychainaccess", "credential manager",
  "securityagent", "coreautha", "localauthentication", "consent.exe", "polkit",
  "solbraid",
];

function checkDesktopAppTier(method, params = {}) {
  if (method === "agent/ping" || method === "agent/capabilities") return;
  if (params?.isPassword === true || params?.secureInput === true) {
    throw Object.assign(new Error("电脑端安全策略拦截：检测到密码框或安全输入环境，禁止自动化操作"), {status: 403});
  }
  const haystack = [params?.appName, params?.app, params?.windowTitle, params?.title]
    .filter(v => typeof v === "string" && v.trim())
    .join(" ")
    .toLowerCase();
  if (!haystack) return;
  for (const tok of HARD_DENY_DESKTOP_APP_TOKENS) {
    if (haystack.includes(tok)) {
      throw Object.assign(new Error(`电脑端安全策略硬拒绝操控敏感系统/凭据应用：${tok}`), {status: 403});
    }
  }
}

function parseCliArgs(argv) {
  const opts = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--host") opts.host = argv[++i];
    else if (a === "--port") opts.port = Number(argv[++i]);
    else if (a === "--token") opts.token = argv[++i];
    else if (a === "--permission") opts.permissionLevel = argv[++i];
    else if (a === "--print-pairing") opts.printPairing = true;
    else if (a === "--rotate-secrets") opts.rotateSecrets = true;
    else if (a === "--tls") opts.tls = true;
    else if (a === "--cert") opts.certFile = argv[++i];
    else if (a === "--key") opts.keyFile = argv[++i];
    else if (a === "--relay") opts.relayUrl = argv[++i];
    else if (a === "--relay-secret") opts.relaySecret = argv[++i];
    else if (a === "--pair-id") opts.pairId = argv[++i];
    else if (a === "--cdp-port") opts.cdpPort = Number(argv[++i]);
    else if (a === "--config-dir") opts.configDir = argv[++i];
    else if (a === "--ephemeral") opts.ephemeralConfig = true;
    else if (a === "--dedicated-desktop") opts.dedicatedDesktop = true;
    else if (a === "--no-usb-watch") opts.noUsbWatch = true;
  }
  return opts;
}

function isLoopbackAddr(addr) {
  const ip = String(addr || "").replace(/^::ffff:/i, "").trim();
  return ip === "127.0.0.1" || ip === "::1" || ip === "localhost";
}

function selectPlatformBackend() {
  if (process.platform === "win32") return winBackend;
  if (process.platform === "darwin") return macBackend;
  return linuxBackend;
}

function tierRank(t) {
  return t === "admin" ? 3 : t === "operate" ? 2 : 1;
}

function requiredTierFor(method, params = {}) {
  const act = String(params?.action || "").toLowerCase();
  if (method === "agent/ping") return {tier: "observe", highRisk: false};
  if (method === "pc/screenshot") return {tier: "observe", highRisk: false};
  if (method === "pc/ui_tree") return {tier: params?.clickName || params?.clickNodeId ? "operate" : "observe", highRisk: false};
  if (method === "pc/window") return {tier: (!act || act === "list" || act === "active") ? "observe" : "operate", highRisk: false};
  if (method === "pc/mouse" || method === "pc/keyboard") return {tier: "operate", highRisk: false};
  if (method === "pc/clipboard") return {tier: act === "set" ? "operate" : "observe", highRisk: false};
  if (method === "pc/process") {
    if (!act || act === "list") return {tier: "observe", highRisk: false};
    if (act === "kill") return {tier: "admin", highRisk: true};
    return {tier: "operate", highRisk: false};
  }
  if (method === "pc/system") {
    if (!act || act === "info" || act === "monitors") return {tier: "observe", highRisk: false};
    if (["lock", "sleep", "restart", "shutdown"].includes(act)) return {tier: "admin", highRisk: true};
    return {tier: "operate", highRisk: false};
  }
  if (method === "pc/debug") {
    if (!act || ["os_info", "logs", "ports", "services", "containers"].includes(act)) return {tier: "observe", highRisk: false};
    return {tier: "admin", highRisk: true};
  }
  if (method === "pc/files") return fileActionPolicy(params.action);
  if (method === "pc/shell") {
    if (params?.elevated === true || HIGH_RISK_SHELL_RE.test(String(params?.command || ""))) {
      return {tier: "admin", highRisk: true};
    }
    return {tier: "operate", highRisk: false};
  }
  if (method === "pc/browser" || method === "pc/background_browser") {
    return {tier: (!act || ["tabs", "read", "snapshot", "wait_for", "screenshot", "webmcp_list"].includes(act)) ? "observe" : "operate", highRisk: false};
  }
  return {tier: "operate", highRisk: false};
}

export function createPcAgentApp(options = {}) {
  const cfgDir = options.configDir || CONFIG_DIR;
  const cfgFile = path.join(cfgDir, "config.json");
  const stopFile = path.join(cfgDir, "STOP");
  const auditFile = path.join(cfgDir, "audit.jsonl");

  fs.mkdirSync(cfgDir, {recursive: true, mode: 0o700});
  let saved = {};
  try {
    saved = JSON.parse(fs.readFileSync(cfgFile, "utf8").replace(/^\uFEFF/, ""));
    if (!saved || typeof saved !== "object" || Array.isArray(saved)) throw new Error("invalid configuration");
  } catch (err) {
    if (err.code !== "ENOENT") throw new Error("无法读取 PC Agent 配置，请检查文件内容和权限");
  }

  const config = {
    host: options.host || saved.host || "127.0.0.1",
    port: Number(options.port ?? saved.port ?? 29840),
    token: options.token || saved.token || randomBytes(32).toString("hex"),
    permissionLevel: VALID_PERMS.has(options.permissionLevel)
      ? options.permissionLevel
      : (VALID_PERMS.has(saved.permissionLevel) ? saved.permissionLevel : "operate"),
    pairId: options.pairId || saved.pairId || `${os.hostname().toLowerCase().replace(/[^a-z0-9-]+/g, "-")}-${randomBytes(3).toString("hex")}`,
    cdpPort: Number(options.cdpPort || saved.cdpPort || 9222),
    relayUrl: options.relayUrl ?? saved.relayUrl ?? "",
    relaySecret: options.relaySecret ?? saved.relaySecret ?? "",
    tls: Boolean(options.tls ?? saved.tls),
    certFile: options.certFile || saved.certFile || "",
    keyFile: options.keyFile || saved.keyFile || "",
  };
  if (options.rotateSecrets) {
    config.token = randomBytes(32).toString("hex");
    config.relaySecret = randomBytes(32).toString("hex");
  }
  if (config.relayUrl && !config.relaySecret.trim()) throw new Error("公网中继需要 --relay-secret，请填写中继服务器使用的密钥");
  const backend = options.backend || selectPlatformBackend();
  const seenNonces = new Map(); // nonce -> ts
  const pruneNonces = now => {
    for (const [k, ts] of seenNonces) {
      if (now - ts > 180_000) seenNonces.delete(k);
    }
  };

  const instanceId = randomBytes(16).toString("hex");
  const operations = new Map();
  function executeOperation(req, method, params) {
    if (!req.opId) return dispatchRpc(method, params);
    if (typeof req.opId !== "string" || req.opId.length > 128 || (req.instanceId && req.instanceId !== instanceId)) {
      throw new Error("执行结果未知（电脑代理实例已变化或操作标识无效）");
    }
    const now = Date.now();
    for (const [key, entry] of operations) if (entry.expires <= now) operations.delete(key);
    const fingerprint = createHash("sha256").update(JSON.stringify([method, params])).digest("hex");
    const cached = operations.get(req.opId);
    if (method === "agent/operationResult") {
      if (!cached || req.instanceId !== instanceId) throw new Error("执行结果未知（操作记录不可用）");
      return cached.result.catch(cause => { throw Object.assign(new Error(cause.message, {cause}), {status: cause.status, cachedOperationError: true}); });
    }
    if (cached) {
      if (cached.fingerprint !== fingerprint) throw new Error("操作标识冲突");
      return cached.result;
    }
    if (operations.size >= 2048) throw new Error("电脑操作缓存已满，请稍后再试");
    const entry = {fingerprint, expires: Infinity};
    entry.result = dispatchRpc(method, params).finally(() => { entry.expires = Date.now() + 300_000; });
    operations.set(req.opId, entry);
    return entry.result;
  }

  function verifyAuth(headers, rawBody) {
    const tsRaw = String(headers["x-solbraid-timestamp"] || "").trim();
    const nonce = String(headers["x-solbraid-nonce"] || "").trim();
    const sig = String(headers["x-solbraid-signature"] || "").trim().toLowerCase();
    if (!tsRaw || !nonce || !sig) return {ok: false, status: 401, error: "缺少 Solbraid HMAC 认证头"};
    const ts = Number(tsRaw);
    const now = Date.now();
    if (!Number.isFinite(ts) || Math.abs(now - ts) > 120_000) {
      return {ok: false, status: 401, error: "请求时间戳超出允许窗口（±120s）"};
    }
    pruneNonces(now);
    if (seenNonces.has(nonce)) {
      return {ok: false, status: 401, error: "检测到重放请求（重复 nonce）"};
    }
    const bodyHash = createHash("sha256").update(rawBody, "utf8").digest("hex");
    const expected = createHmac("sha256", config.token).update(`${tsRaw}.${nonce}.${bodyHash}`).digest("hex");
    const a = Buffer.from(sig, "utf8");
    const b = Buffer.from(expected, "utf8");
    if (a.length !== b.length || !timingSafeEqual(a, b)) {
      return {ok: false, status: 401, error: "HMAC 签名校验失败"};
    }
    if (seenNonces.size >= 4096) {
      for (const [k, seenAt] of seenNonces) {
        if (now - seenAt > 180_000) seenNonces.delete(k);
      }
      if (seenNonces.size >= 16384) {
        let drop = seenNonces.size - 8192;
        for (const k of seenNonces.keys()) {
          seenNonces.delete(k);
          if (--drop <= 0) break;
        }
      }
    }
    seenNonces.set(nonce, now);
    return {ok: true};
  }

  async function logAudit(entry) {
    if (options.ephemeralConfig) return;
    try {
      await fsp.appendFile(auditFile, JSON.stringify({ts: Date.now(), ...entry}) + "\n", {mode: 0o600});
    } catch {}
  }

  async function dispatchRpc(method, params = {}) {
    if (fs.existsSync(stopFile) && method !== "agent/ping") {
      throw Object.assign(new Error(`电脑端急停文件生效中（${stopFile}），删除该文件后恢复操控`), {status: 403});
    }
    checkDesktopAppTier(method, params);
    if (method.startsWith("workspace/")) {
      if (!options.dedicatedDesktop) throw Object.assign(new Error("请在专用电脑或虚拟机内以 --dedicated-desktop 启动 PC Agent"), {status: 403});
      const action = method.slice("workspace/".length);
      if (!["screenshot", "ui_tree", "window", "mouse", "keyboard"].includes(action)) throw new Error("未知独立桌面操作");
      method = "pc/" + action;
    }
    if (method === "pc/files") params = {...params, action: normalizeFileAction(params?.action)};
    const reqPolicy = requiredTierFor(method, params);
    if (tierRank(config.permissionLevel) < tierRank(reqPolicy.tier)) {
      throw Object.assign(
        new Error(`电脑端当前权限档位为 ${config.permissionLevel}，拒绝执行需要 ${reqPolicy.tier} 权限的 ${method}`),
        {status: 403},
      );
    }
    if (reqPolicy.highRisk && params?.confirmHighRisk !== true) {
      throw Object.assign(new Error(`电脑端拒绝未确认的高危操作：${method}`), {status: 403});
    }

    if (["pc/screenshot", "pc/ui_tree", "pc/window", "pc/mouse", "pc/keyboard", "pc/clipboard"].includes(method)) {
      let observed;
      try { observed = await backend.desktopSecurity(); }
      catch (cause) { throw Object.assign(new Error("无法核实桌面安全状态，请检查辅助功能权限", {cause}), {status: 403}); }
      if (typeof observed?.secureInput !== "boolean") throw Object.assign(new Error("桌面后端未返回有效的安全输入状态"), {status: 403});
      checkDesktopAppTier(method, observed);
    }
    switch (method) {
      case "agent/ping":
        return {
          opIdInstance: instanceId,
          ok: true,
          version: "1.1.0",
          engine: "node",
          platform: process.platform,
          arch: process.arch,
          hostname: os.hostname(),
          user: os.userInfo().username,
          permissionLevel: config.permissionLevel,
          emergencyStopActive: fs.existsSync(stopFile),
          dedicatedDesktop: options.dedicatedDesktop === true,
          pairId: config.pairId,
          usbAutoDetect: !options.ephemeralConfig && options.noUsbWatch !== true,
          usbDevices: usbWatcher ? usbWatcher.snapshot() : [],
        };
      case "pc/screenshot":
        return await backend.screenshot(params);
      case "pc/ui_tree":
        return await backend.uiTree(params);
      case "pc/window":
        return await backend.windowAction(params);
      case "pc/mouse":
        return await backend.mouseAction(params);
      case "pc/keyboard":
        return await backend.keyboardAction(params);
      case "pc/shell":
        return await runShellCommand(params);
      case "pc/process":
        return await backend.processAction(params);
      case "pc/system":
        return await backend.systemAction(params);
      case "pc/files":
        return await handleFilesAction(params, params.action);
      case "pc/clipboard":
        return await backend.clipboardAction(params);
      case "pc/browser":
      case "pc/background_browser":
        return await handleBrowserCdp(params, config.cdpPort, method === "pc/background_browser");
      case "pc/debug":
        return await handleDebugAction(params);
      default:
        throw Object.assign(new Error(`未知电脑代理方法：${method}`), {status: 404});
    }
  }

  async function handleSignedRpcPayload(headers, rawBody) {
    const auth = verifyAuth(headers, rawBody);
    if (!auth.ok) return {status: auth.status, body: JSON.stringify({ok: false, error: auth.error})};
    let req;
    try { req = JSON.parse(rawBody || "{}"); }
    catch { return {status: 400, body: JSON.stringify({ok: false, error: "无效 JSON 请求体"})}; }
    const method = String(req.method || "");
    const params = req.params && typeof req.params === "object" ? req.params : {};
    const reply = (status, result) => {
      const payload = JSON.stringify(result);
      if (req.responseAuth !== 1) return {status, body: payload};
      const signature = createHmac("sha256", config.token)
        .update(`response.${String(headers["x-solbraid-nonce"] || "").trim()}.${status}.${payload}`, "utf8").digest("hex");
      return {status, body: JSON.stringify({payload, signature})};
    };
    const started = Date.now();
    try {
      const data = await executeOperation(req, method, params);
      await logAudit({method, ok: true, ms: Date.now() - started});
      return reply(200, {ok: true, id: req.id, data});
    } catch (err) {
      const status = Number(err?.status) || 500;
      await logAudit({method, ok: false, status, ms: Date.now() - started, error: err?.message || String(err)});
      return reply(status, {ok: false, id: req.id, cachedOperationError: err?.cachedOperationError === true, error: err?.message || String(err)});
    }
  }

  let usbWatcher = null;
  const handler = async (req, res) => {
    const url = new URL(req.url || "/", "http://127.0.0.1");
    if (req.method === "GET" && url.pathname === "/health") {
      res.writeHead(200, {"content-type": "application/json"});
      res.end(JSON.stringify({
        ok: true,
        engine: "node",
        version: "1.1.0",
        platform: process.platform,
        arch: process.arch,
        hostname: os.hostname(),
        permissionLevel: config.permissionLevel,
        tls: tlsEnabled,
        tlsFingerprint,
        usbAutoDetect: Boolean(usbWatcher),
        usbDevices: usbWatcher ? usbWatcher.snapshot() : [],
      }));
      return;
    }
    if (req.method === "GET" && url.pathname === "/usb-hello") {
      if (!isLoopbackAddr(req.socket?.remoteAddress)) {
        res.writeHead(403, {"content-type": "application/json"});
        res.end(JSON.stringify({ok: false, error: "loopback only"}));
        return;
      }
      const sys = collectSystemInfo();
      const host = os.hostname();
      res.writeHead(200, {"content-type": "application/json; charset=utf-8", "cache-control": "no-store"});
      res.end(JSON.stringify({
        ok: true,
        magic: "SOLBRAID_USB_V1",
        id: host.toLowerCase().replace(/[^a-z0-9-]+/g, "-").replace(/^-+|-+$/g, "") || "desktop",
        name: host,
        hostname: host,
        os: process.platform === "win32" ? "windows" : process.platform,
        arch: process.arch === "x64" ? "amd64" : process.arch,
        port: config.port,
        lanAddress: sys.networks[0]?.address || "",
        mac: sys.networks[0]?.mac || "",
        tls: tlsEnabled,
        tlsFingerprint,
        pairId: config.pairId,
        permissionLevel: config.permissionLevel,
        emergencyStopActive: fs.existsSync(stopFile),
        engine: "node",
        version: "1.1.0",
        usbDevices: usbWatcher ? usbWatcher.snapshot() : [],
      }));
      return;
    }
    if (req.method !== "POST" || url.pathname !== "/rpc") {
      res.writeHead(404, {"content-type": "application/json"});
      res.end(JSON.stringify({ok: false, error: "Not Found"}));
      return;
    }
    const chunks = [];
    let total = 0;
    req.on("data", c => {
      total += c.length;
      if (total > 24 * 1024 * 1024) { req.destroy(); return; }
      chunks.push(c);
    });
    req.on("end", async () => {
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const result = await handleSignedRpcPayload(req.headers, rawBody);
      res.writeHead(result.status, {"content-type": "application/json; charset=utf-8"});
      res.end(result.body);
    });
  };

  let server;
  let tlsFingerprint = "";
  if (config.tls) {
    if (!config.certFile || !config.keyFile) throw new Error("TLS 需要同时配置证书与私钥文件");
    const cert = fs.readFileSync(config.certFile);
    const key = fs.readFileSync(config.keyFile);
    const leaf = new X509Certificate(cert);
    if (!leaf.checkPrivateKey(createPrivateKey(key))) throw new Error("TLS 证书与私钥不匹配");
    if (Date.now() < Date.parse(leaf.validFrom) || Date.now() > Date.parse(leaf.validTo)) throw new Error("TLS 证书不在有效期内");
    server = https.createServer({cert, key}, handler);
    tlsFingerprint = leaf.fingerprint256.replaceAll(":", "");
  } else {
    server = http.createServer(handler);
  }

  if (!options.ephemeralConfig) {
    const tmp = cfgFile + "." + randomBytes(12).toString("hex") + ".tmp";
    try {
      fs.writeFileSync(tmp, JSON.stringify(config, null, 2) + "\n", {mode: 0o600, flag: "wx"});
      fs.renameSync(tmp, cfgFile);
    } finally { fs.rmSync(tmp, {force: true}); }
  }

  const tlsEnabled = server instanceof https.Server;
  let relayStopped = false;
  function relayAuthHeaders(endpoint) {
    if (!config.relaySecret) return {};
    const ts = String(Date.now());
    const nonce = randomBytes(12).toString("hex");
    const sig = createHmac("sha256", config.relaySecret).update(`${ts}.${nonce}.${config.pairId}.${endpoint}`).digest("hex");
    return {"x-solbraid-relay-ts": ts, "x-solbraid-relay-nonce": nonce, "x-solbraid-relay-auth": sig};
  }
  async function startRelayLoop() {
    if (!config.relayUrl) return;
    const base = config.relayUrl.replace(/\/+$/, "");
    const pairEnc = encodeURIComponent(config.pairId);
    const MAX_CONCURRENT_RELAY = 6;
    let inflight = 0;
    const inflightWaiters = [];
    const acquireSlot = () => inflight < MAX_CONCURRENT_RELAY
      ? (inflight++, Promise.resolve())
      : new Promise(resolve => inflightWaiters.push(() => { inflight++; resolve(); }));
    const releaseSlot = () => {
      inflight = Math.max(0, inflight - 1);
      if (inflightWaiters.length > 0 && inflight < MAX_CONCURRENT_RELAY) inflightWaiters.shift()();
    };
    while (!relayStopped) {
      try {
        await acquireSlot();
        if (relayStopped) { releaseSlot(); break; }
        let job = null;
        try {
          const res = await fetch(`${base}/relay/${pairEnc}/poll`, {
            headers: relayAuthHeaders("poll"),
            signal: AbortSignal.timeout(30_000),
          });
          if (res.status === 204) { releaseSlot(); continue; }
          if (!res.ok) { releaseSlot(); await new Promise(r => setTimeout(r, 2000)); continue; }
          job = await res.json();
        } catch (err) {
          releaseSlot();
          throw err;
        }
        if (!job?.reqId) { releaseSlot(); continue; }
        // 并发处理中继任务并立即继续长轮询，防止长命令导致中继 35s 误报离线
        void (async () => {
          try {
            const result = await handleSignedRpcPayload(job.headers || {}, String(job.body || ""));
            await fetch(`${base}/relay/${pairEnc}/reply`, {
              method: "POST",
              headers: {"content-type": "application/json", ...relayAuthHeaders("reply")},
              body: JSON.stringify({reqId: job.reqId, status: result.status, body: result.body}),
              signal: AbortSignal.timeout(15_000),
            }).catch(() => {});
          } finally {
            releaseSlot();
          }
        })();
      } catch {
        if (!relayStopped) await new Promise(r => setTimeout(r, 2000));
      }
    }
  }

  return {
    config,
    stopFile,
    tlsFingerprint,
    server,
    start: () => new Promise((resolve, reject) => {
      server.once("error", reject);
      server.listen(config.port, config.host, () => {
        const addr = server.address();
        const actualPort = typeof addr === "object" && addr ? addr.port : config.port;
        config.port = actualPort;
        if (config.relayUrl) void startRelayLoop();
        if (!options.ephemeralConfig && options.noUsbWatch !== true && actualPort > 0) {
          usbWatcher = createUsbPhoneWatcher({
            port: actualPort,
            onDetected: dev => {
              const label = dev.model || dev.serial;
              const desc = dev.solbraidRunning ? "检测到运行中的 Solbraid，已自动唤醒识别" : "已建立 USB 直连通道";
              console.log(`[USB] 已识别手机 ${label} (${dev.serial})：${desc} (127.0.0.1:${actualPort})`);
            },
          });
          usbWatcher.start();
        }
        resolve({host: config.host, port: actualPort, tlsFingerprint, tlsEnabled, config});
      });
    }),
    stop: async () => {
      relayStopped = true;
      let cleanupError;
      try { await usbWatcher?.stop(); } catch (error) { cleanupError = error; }
      usbWatcher = null;
      closeAllCdpConnections();
      if (typeof backend.close === "function") { try { backend.close(); } catch {} }
      await new Promise(resolve => server.close(resolve));
      if (cleanupError) throw cleanupError;
    },
  };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const cli = parseCliArgs(process.argv.slice(2));
  if (cli.rotateSecrets && cli.ephemeralConfig) throw new Error("密钥轮换需要持久配置");
  if (cli.printPairing && !(process.stdin.isTTY && process.stdout.isTTY)) throw new Error("配对信息仅可在交互终端显示");
  const app = createPcAgentApp(cli);
  if (cli.rotateSecrets) {
    console.log("密钥已轮换，请重启现有服务并同步中继密钥。");
    process.exit(0);
  }
  app.start().then(({host, port, tlsFingerprint, tlsEnabled, config}) => {
    const sys = collectSystemInfo();
    const lanIp = sys.networks[0]?.address || "127.0.0.1";
    console.log("========================================");
    console.log("Solbraid PC Agent 已启动");
    console.log(`平台: ${process.platform} (${process.arch}) | 主机: ${os.hostname()}`);
    console.log(`监听: ${tlsEnabled ? "https" : "http"}://${host}:${port} | 权限档位: ${config.permissionLevel}`);
    if (tlsFingerprint) console.log(`TLS SHA-256 指纹: ${tlsFingerprint}`);
    if (sys.networks[0]?.mac) console.log(`局域网 IP / MAC (WoL): ${lanIp} / ${sys.networks[0].mac}`);
    console.log("配置文件:", path.join(cli.configDir || CONFIG_DIR, "config.json"));
    console.log(`急停方式: 创建 ${app.stopFile} 或按 Ctrl+C`);
    console.log("----------------------------------------");
    console.log("如需配对参数，请在交互终端使用 --print-pairing 启动。");
    if (!cli.printPairing) return;
    const pairPayload = {
      action: "add",
      id: os.hostname().toLowerCase().replace(/[^a-z0-9-]+/g, "-"),
      name: os.hostname(),
      port,
      mac: sys.networks[0]?.mac || "",
      permissionLevel: config.permissionLevel,
      token: config.token,
    };
    if (config.relayUrl) {
      pairPayload.transport = "relay";
      pairPayload.relayUrl = config.relayUrl;
      pairPayload.pairId = config.pairId;
      if (config.relaySecret) pairPayload.relaySecret = config.relaySecret;
    } else if (host === "127.0.0.1" || host === "localhost") {
      pairPayload.transport = "usb";
      pairPayload.address = "127.0.0.1";
    } else {
      pairPayload.transport = "lan";
      pairPayload.address = lanIp;
    }
    if (tlsEnabled && !config.relayUrl) {
      pairPayload.tls = true;
      if (tlsFingerprint) pairPayload.tlsFingerprint = tlsFingerprint;
    }
    console.log("手机端一键配对参数:");
    console.log(JSON.stringify(pairPayload));
    console.log("========================================");
  }).catch(err => {
    console.error("Solbraid PC Agent 启动失败:", err.message);
    process.exit(1);
  });
}
