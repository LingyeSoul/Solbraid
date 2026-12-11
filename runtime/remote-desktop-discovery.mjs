// 三大桌面端同账号自动发现与二维码/链接智能解析（手机 -> 电脑桌面端）
// 严格复用本机三大官方 CLI 已登录的 OAuth 凭据与官方远控 API，绝不伪造签名或绕过鉴权。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {computeDesktopHostShortFingerprint} from "./native-remote-bridges.mjs";

const DEFAULT_HOME = process.env.HOME || os.homedir() || "/home/agent";
const DEFAULT_TIMEOUT_MS = 12_000;

function readJsonSafe(filePath) {
  try {
    if (!filePath || !fs.existsSync(filePath)) return null;
    const raw = fs.readFileSync(filePath, "utf8").trim();
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

function decodeJwtPayload(jwt) {
  if (typeof jwt !== "string" || !jwt.includes(".")) return null;
  const parts = jwt.split(".");
  if (parts.length < 2) return null;
  try {
    return JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  } catch {
    return null;
  }
}

/** 读取本机已登录的 Claude Code OAuth 凭据（~/.claude/.credentials.json + ~/.claude.json + 环境变量）。 */
export function readClaudeAccountCredential(home = DEFAULT_HOME) {
  const envToken = String(process.env.CLAUDE_CODE_OAUTH_TOKEN || "").trim();
  const creds = readJsonSafe(path.join(home, ".claude", ".credentials.json"));
  const state = readJsonSafe(path.join(home, ".claude.json"));
  const oauth = creds?.claudeAiOauth || (creds?.accessToken ? creds : null);
  const accessToken = String(oauth?.accessToken || envToken || "").trim();
  const expiresAt = Number(oauth?.expiresAt || 0) || 0;
  const orgUuid = String(
    creds?.organizationUuid ||
    oauth?.organizationUuid ||
    state?.oauthAccount?.organizationUuid ||
    "",
  ).trim();
  const email = String(
    state?.oauthAccount?.emailAddress ||
    state?.oauthAccount?.email ||
    oauth?.email ||
    "",
  ).trim().toLowerCase();
  const plan = String(
    oauth?.subscriptionType ||
    state?.oauthAccount?.subscriptionType ||
    state?.oauthAccount?.organizationName ||
    "",
  ).trim();
  const expired = expiresAt > 0 && Date.now() >= expiresAt - 30_000;
  return {
    loggedIn: Boolean(accessToken),
    accessToken,
    orgUuid,
    email,
    plan,
    expired,
    source: oauth?.accessToken ? "credentials_file" : (envToken ? "env" : "none"),
  };
}

/** 读取本机已登录的 Codex ChatGPT 凭据（$CODEX_HOME/auth.json 或 ~/.codex/auth.json）。 */
export function readCodexAccountCredential(home = DEFAULT_HOME) {
  const codexHome = process.env.CODEX_HOME || path.join(home, ".codex");
  const auth = readJsonSafe(path.join(codexHome, "auth.json"));
  const tokens = auth?.tokens || {};
  const accessToken = String(tokens.access_token || "").trim();
  const accountId = String(tokens.account_id || "").trim();
  const jwt = decodeJwtPayload(tokens.id_token || accessToken);
  const email = String(
    jwt?.email ||
    jwt?.["https://api.openai.com/profile"]?.email ||
    "",
  ).trim().toLowerCase();
  const authClaim = jwt?.["https://api.openai.com/auth"] || {};
  const plan = String(authClaim.chatgpt_plan_type || "").trim();
  const resolvedAccountId = accountId || String(authClaim.chatgpt_account_id || "").trim();
  const exp = Number(jwt?.exp || 0) * 1000;
  const expired = exp > 0 && Date.now() >= exp - 30_000;
  return {
    loggedIn: Boolean(accessToken),
    hasApiKeyOnly: !accessToken && Boolean(auth?.OPENAI_API_KEY),
    accessToken,
    accountId: resolvedAccountId,
    email,
    plan,
    expired,
  };
}

/** 读取本机已登录的 Antigravity Google OAuth 凭据。 */
export function readAntigravityAccountCredential(home = DEFAULT_HOME) {
  const candidates = [
    path.join(home, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
    path.join(home, ".gemini", "jetski-standalone-oauth-token"),
    path.join(home, ".gemini", "antigravity", "oauth_creds.json"),
    path.join(home, ".gemini", "oauth_creds.json"),
  ];
  for (const filePath of candidates) {
    const parsed = readJsonSafe(filePath);
    if (!parsed) continue;
    let tokObj = parsed.token && typeof parsed.token === "object" ? parsed.token : parsed;
    if (typeof parsed.token === "string" && parsed.token.trim().startsWith("{")) {
      try { tokObj = JSON.parse(parsed.token); } catch {}
    }
    const accessToken = String(tokObj?.access_token || parsed?.access_token || "").trim();
    if (!accessToken) continue;
    const idJwt = decodeJwtPayload(tokObj?.id_token || parsed?.id_token || "");
    const email = String(
      parsed.id_token_email ||
      parsed.email ||
      parsed.account_email ||
      parsed.user?.email ||
      idJwt?.email ||
      "",
    ).trim().toLowerCase();
    const expiryRaw = tokObj?.expiry || tokObj?.expiry_date || parsed?.expiry || "";
    const expiryMs = typeof expiryRaw === "number" ? expiryRaw : (expiryRaw ? Date.parse(String(expiryRaw)) : 0);
    const expired = Number.isFinite(expiryMs) && expiryMs > 0 && Date.now() >= expiryMs - 30_000;
    return {
      loggedIn: true,
      accessToken,
      email,
      expired,
      authMethod: String(parsed.auth_method || parsed.authMethod || "oauth-personal"),
    };
  }
  return {loggedIn: false, accessToken: "", email: "", expired: false, authMethod: "none"};
}

async function fetchJsonWithTimeout(url, options = {}, {timeoutMs = DEFAULT_TIMEOUT_MS, fetchImpl = globalThis.fetch} = {}) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const res = await fetchImpl(url, {...options, redirect: "error", signal: ctl.signal});
    const text = await res.text().catch(() => "");
    let json = null;
    try { json = text ? JSON.parse(text) : null; } catch {}
    return {ok: res.ok, status: res.status, json, text};
  } finally {
    clearTimeout(timer);
  }
}

function accountServiceBase(value, allowedOrigins) {
  const url = new URL(value);
  if (!allowedOrigins.includes(url.origin) || url.username || url.password ||
      url.pathname !== "/" || url.search || url.hash) {
    throw new Error("账号发现仅支持官方 HTTPS 服务地址");
  }
  return url.origin;
}

/** 构造官方 Claude Code CCR 请求头（对齐 claude 2.1.336）。 */
export function buildClaudeCcrHeaders(token, {orgUuid = "", includeBeta = true} = {}) {
  const headers = {
    "Authorization": `Bearer ${token}`,
    "Content-Type": "application/json",
    "anthropic-version": "2023-06-01",
    "anthropic-client-platform": "cli",
    "User-Agent": "claude-code/2.1.336",
  };
  if (includeBeta) headers["anthropic-beta"] = "ccr-byoc-2025-07-29";
  if (orgUuid) headers["x-organization-uuid"] = orgUuid;
  return headers;
}

function extractClaudeSessionMeta(raw) {
  const id = String(raw?.id || "").trim();
  if (!id) return null;
  const tags = Array.isArray(raw?.tags) ? raw.tags.map(t => String(t || "").trim()).filter(Boolean) : [];
  const nameTag = tags.find(t => t.startsWith("name:"))?.slice(5).trim() || "";
  const machineTag = tags.find(t => t.startsWith("machine-id:"))?.slice(11).trim() || "";
  const isRemoteControl = raw?.source === "remote-control" ||
    tags.some(t => t.startsWith("remote-control") || t === "rc-child") ||
    Boolean(raw?.self_hosted || raw?.environment_id);
  const sources = Array.isArray(raw?.config?.sources) ? raw.config.sources
    : (Array.isArray(raw?.session_context?.sources) ? raw.session_context.sources : []);
  const gitSrc = sources.find(s => s?.type === "git_repository") || null;
  const repo = String(gitSrc?.url || gitSrc?.repo || raw?.repo || "").trim();
  const status = raw?.status === "archived"
    ? "archived"
    : String(raw?.worker_status || raw?.status || raw?.connection_status || "idle").trim();
  const updatedAt = raw?.updated_at || raw?.created_at || "";
  const updatedAtMs = typeof updatedAt === "number" ? updatedAt : (Date.parse(String(updatedAt)) || 0);
  const title = String(raw?.title || nameTag || id).replace(/\s+/g, " ").trim();
  return {
    id,
    engine: "claude",
    kind: "claude_ccr",
    title,
    machineName: nameTag || machineTag || "",
    status,
    isRemoteControl,
    connectable: status !== "archived",
    repo,
    webUrl: `https://claude.ai/code/${encodeURIComponent(id)}`,
    updatedAtMs,
  };
}

/** 复用已登录 Claude 账号自动发现同账号下电脑端活跃的 CCR 远控会话。 */
export async function discoverClaudeDesktopSessions({
  home = DEFAULT_HOME,
  baseUrl = "https://api.anthropic.com",
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readClaudeAccountCredential(home);
  const account = {
    engine: "claude",
    loggedIn: cred.loggedIn,
    email: cred.email,
    plan: cred.plan,
    expired: cred.expired,
    setupCommand: "claude remote-control",
    setupHint: "在电脑终端项目目录运行 claude remote-control（或在 Claude 中输入 /remote-control），然后点刷新或扫终端二维码",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const cleanBase = accountServiceBase(baseUrl || "https://api.anthropic.com", ["https://api.anthropic.com"]);
  const urls = [
    `${cleanBase}/v1/code/sessions?limit=30&include_pinned_beyond_page=true`,
    `${cleanBase}/v1/sessions`,
  ];
  let lastErr = "";
  for (let i = 0; i < urls.length; i++) {
    try {
      const headers = buildClaudeCcrHeaders(cred.accessToken, {
        orgUuid: cred.orgUuid,
        includeBeta: i > 0 || Boolean(cred.orgUuid),
      });
      const res = await fetchJsonWithTimeout(urls[i], {method: "GET", headers}, {timeoutMs, fetchImpl});
      if (res.ok && res.json) {
        const list = Array.isArray(res.json.data) ? res.json.data : (Array.isArray(res.json.sessions) ? res.json.sessions : []);
        const items = list
          .map(extractClaudeSessionMeta)
          .filter(Boolean)
          .filter(item => item.status !== "archived")
          .sort((a, b) => Number(b.isRemoteControl) - Number(a.isRemoteControl) || (b.updatedAtMs - a.updatedAtMs));
        return {...account, ok: true, items, error: ""};
      }
      if (res.status === 401 || res.status === 403) {
        return {...account, ok: false, items: [], error: `Claude 账号授权已失效（HTTP ${res.status}），请在 Claude 设置重新登录`};
      }
      lastErr = `HTTP ${res.status}${res.json?.error?.message ? `：${res.json.error.message}` : ""}`;
    } catch (err) {
      lastErr = err?.name === "AbortError" ? "请求超时" : (err?.message || String(err));
    }
  }
  return {...account, ok: false, items: [], error: lastErr || "获取 Claude 远控会话失败"};
}

/** 复用已登录 ChatGPT 账号自动发现同账号下注册的 Codex 桌面远控环境。 */
export async function discoverCodexDesktopEnvironments({
  home = DEFAULT_HOME,
  baseUrl = "https://chatgpt.com",
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readCodexAccountCredential(home);
  const account = {
    engine: "codex",
    loggedIn: cred.loggedIn,
    hasApiKeyOnly: cred.hasApiKeyOnly,
    email: cred.email,
    plan: cred.plan,
    expired: cred.expired,
    setupCommand: "codex app-server --listen ws://0.0.0.0:4500",
    setupHint: "在电脑运行 codex app-server --listen ws://0.0.0.0:4500（推荐配合 --ws-auth capability-token）或在局域网/SSH 隧道下直连；也可运行 codex remote-control start 注册到同账号",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const cleanBase = accountServiceBase(baseUrl || "https://chatgpt.com", ["https://chatgpt.com"]);
  const headers = {
    "Authorization": `Bearer ${cred.accessToken}`,
    "Accept": "application/json",
    "User-Agent": "codex-cli/0.174.0",
    ...(cred.accountId ? {"ChatGPT-Account-Id": cred.accountId} : {}),
  };
  const urls = [
    `${cleanBase}/backend-api/wham/remote/control/environments`,
    `${cleanBase}/backend-api/wham/environments`,
  ];
  let lastErr = "";
  for (const url of urls) {
    try {
      const res = await fetchJsonWithTimeout(url, {method: "GET", headers}, {timeoutMs, fetchImpl});
      if (res.ok && res.json) {
        const rawList = Array.isArray(res.json)
          ? res.json
          : (Array.isArray(res.json.environments) ? res.json.environments
            : (Array.isArray(res.json.items) ? res.json.items
              : (Array.isArray(res.json.data) ? res.json.data : [])));
        const items = rawList.map((e, idx) => {
          const id = String(e?.environment_id || e?.server_id || e?.id || `codex-env-${idx}`).trim();
          const wsUrl = String(e?.websocket_url || e?.ws_url || "").trim();
          const title = String(e?.server_name || e?.label || e?.name || e?.hostname || id).trim();
          const status = String(e?.status || e?.connection_status || (e?.online ? "online" : "enrolled")).trim();
          const updatedAtMs = Date.parse(String(e?.updated_at || e?.last_seen_at || "")) || 0;
          return {
            id,
            engine: "codex",
            kind: /^wss?:\/\//i.test(wsUrl) ? "codex_ws" : "codex_remote_control",
            title,
            machineName: String(e?.hostname || e?.server_name || "").trim(),
            status,
            isRemoteControl: true,
            connectable: /^wss?:\/\//i.test(wsUrl),
            wsUrl,
            webUrl: "https://chatgpt.com/codex",
            updatedAtMs,
          };
        });
        return {...account, ok: true, items, error: ""};
      }
      if (res.status === 401 || res.status === 403) {
        return {...account, ok: false, items: [], error: `ChatGPT 账号授权已失效（HTTP ${res.status}），请在 Codex 设置重新登录`};
      }
      lastErr = `HTTP ${res.status}`;
    } catch (err) {
      lastErr = err?.name === "AbortError" ? "请求超时" : (err?.message || String(err));
    }
  }
  return {...account, ok: false, items: [], error: lastErr || "获取 Codex 远控环境失败"};
}

/** 复用已登录 Google 账号自动发现同账号下注册的 Antigravity 桌面远控实例（Boq ApiService/ListInstances）。 */
export async function discoverAntigravityDesktopInstances({
  home = DEFAULT_HOME,
  baseUrls = [
    ...(process.env.ANTIGRAVITY_REMOTE_CONTROL_PROXY_URL ? [process.env.ANTIGRAVITY_REMOTE_CONTROL_PROXY_URL] : []),
    "https://daily-cloudcode-pa.googleapis.com",
    "https://cloudcode-pa.googleapis.com",
  ],
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readAntigravityAccountCredential(home);
  const account = {
    engine: "antigravity",
    loggedIn: cred.loggedIn,
    email: cred.email,
    plan: "",
    expired: cred.expired,
    setupCommand: "agy remote-control start --name MyPC",
    setupHint: "在电脑运行 agy remote-control start 注册同 Google 账号远控实例，然后点「打开远控页」进入 antigravity.google.com 即可连接；或用 SSH 主机快连桌面 agy",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const headers = {
    "Authorization": `Bearer ${cred.accessToken}`,
    "Content-Type": "application/json",
    "Accept": "application/json",
  };
  let lastErr = "";
  let sawNotFoundOnly = false;
  for (const rawBase of (Array.isArray(baseUrls) ? baseUrls : [baseUrls])) {
    if (!rawBase) continue;
    try {
      const cleanBase = accountServiceBase(rawBase, ["https://daily-cloudcode-pa.googleapis.com", "https://cloudcode-pa.googleapis.com"]);
      const res = await fetchJsonWithTimeout(
        `${cleanBase}/v1internal:listInstances`,
        {method: "POST", headers, body: "{}"},
        {timeoutMs, fetchImpl},
      );
      if (res.ok && res.json) {
        const rawList = Array.isArray(res.json.instances)
          ? res.json.instances
          : (Array.isArray(res.json.instanceDetails) ? res.json.instanceDetails : []);
        const items = rawList.map((inst, idx) => {
          const uuid = String(inst?.uuid || inst?.instanceId || inst?.id || `agy-inst-${idx}`).trim();
          const meta = inst?.metadata || {};
          const title = String(meta.instanceName || meta.hostname || meta.displayName || inst?.name || uuid).trim();
          const status = String(inst?.status || "ONLINE").trim();
          const updatedAtMs = Date.parse(String(inst?.statusLastUpdatedAt || inst?.updatedAt || "")) || 0;
          return {
            id: uuid,
            engine: "antigravity",
            kind: "antigravity_remote_control",
            title,
            machineName: String(meta.hostname || meta.instanceName || "").trim(),
            status,
            isRemoteControl: true,
            connectable: false,
            webUrl: "https://antigravity.google.com",
            updatedAtMs,
          };
        });
        return {...account, ok: true, items, error: ""};
      }
      if (res.status === 401 || res.status === 403) {
        return {...account, ok: false, items: [], error: `Google 账号授权已失效（HTTP ${res.status}），请在 Antigravity 设置重新登录`};
      }
      if (res.status === 404) {
        sawNotFoundOnly = true;
        continue;
      }
      sawNotFoundOnly = false;
      lastErr = `HTTP ${res.status}`;
    } catch (err) {
      sawNotFoundOnly = false;
      lastErr = err?.name === "AbortError" ? "请求超时" : (err?.message || String(err));
    }
  }
  // Google Boq 远控代理地址由服务端动态下发，公共 cloudcode-pa 端点返回 404 属正常，静默退回官方 Web 远控入口
  if (sawNotFoundOnly && !lastErr) {
    return {...account, ok: true, items: [], error: ""};
  }
  return {...account, ok: false, items: [], error: lastErr || "获取 Antigravity 远控实例失败"};
}

/** 并行发现三大桌面端同账号在线会话/实例。 */
export async function discoverDesktopTargets(opts = {}) {
  const [claude, codex, antigravity] = await Promise.all([
    discoverClaudeDesktopSessions({
      home: opts.home,
      baseUrl: opts.claudeBaseUrl,
      timeoutMs: opts.timeoutMs,
      fetchImpl: opts.fetchImpl,
    }),
    discoverCodexDesktopEnvironments({
      home: opts.home,
      baseUrl: opts.codexBaseUrl,
      timeoutMs: opts.timeoutMs,
      fetchImpl: opts.fetchImpl,
    }),
    discoverAntigravityDesktopInstances({
      home: opts.home,
      baseUrls: opts.antigravityBaseUrls,
      timeoutMs: opts.timeoutMs,
      fetchImpl: opts.fetchImpl,
    }),
  ]);
  return {
    ok: true,
    refreshedAt: Date.now(),
    engines: {claude, codex, antigravity},
  };
}

/**
 * 统一解析桌面端二维码、链接或配对文本（手机扫码 -> 电脑桌面端）：
 * 1) Claude Code Remote QR: https://claude.ai/code/cse_* | session_* | ?session=...
 * 2) Codex WebSocket QR: ws://host:port | wss://host:port（支持 ?token= / #token= 自动提取 Bearer Token）
 * 3) Codex ChatGPT / 配对码: https://chatgpt.com/codex... 或手动配对码
 * 4) Antigravity Remote / DesktopHost: https://antigravity.google.com/... 或 ECDSA P-256 PEM 公钥 / antigravity://pair
 * 5) SSH URI: ssh://user@host:port/remoteCwd?engine=codex|claude|antigravity
 * 6) Solbraid JSON 远端端点或 PC Agent 识别
 */
export function officialWebService(raw) {
  if (!/^https:\/\//i.test(raw) || /[\s\\]/.test(raw)) return null;
  let url;
  try { url = new URL(raw); } catch { return null; }
  const [, authority, pathname] = /^https:\/\/([^/?#]+)([^?#]*)/i.exec(raw) || [];
  if (!authority || ![url.hostname, url.hostname + ":443"].includes(authority.toLowerCase())) return null;
  if (url.protocol !== "https:" || url.username || url.password || url.port) return null;
  if (!/^(?:\/[A-Za-z0-9._~-]*)*$/.test(pathname) || pathname.split("/").some(p => p === "." || p === "..")) return null;
  if (url.hostname === "claude.ai" && /^\/code(?:\/|$)/.test(pathname)) return "claude";
  if (["chatgpt.com", "www.chatgpt.com"].includes(url.hostname) && /^\/codex(?:\/|$)/.test(pathname)) return "codex";
  return url.hostname === "antigravity.google.com" && ["", "/", "/pair", "/pair/"].includes(pathname) ? "antigravity" : null;
}

export function parseRemoteQrPayload(rawInput) {
  const raw = String(rawInput || "").trim();
  if (!raw) throw new Error("二维码内容为空");

  // 1. JSON 格式（Solbraid 远端端点 / DesktopHost / PC Agent）
  if (raw.startsWith("{") && raw.endsWith("}")) {
    let obj;
    try { obj = JSON.parse(raw); } catch { obj = null; }
    if (obj && typeof obj === "object") {
      if (obj.transport && ["usb", "lan", "ssh", "relay"].includes(String(obj.transport)) && obj.token && !obj.kind) {
        return {
          ok: true,
          action: "pc_agent_hint",
          engine: "pc",
          label: "Solbraid 电脑操控配对码",
          detail: "识别到 Solbraid 电脑操控（PC Agent）配对信息，请前往「设置 → 电脑操控」导入。",
          raw,
        };
      }
      const kind = String(obj.kind || "").trim() || inferKindFromJson(obj);
      if (kind) {
        const engine = kind.startsWith("codex_") ? "codex"
          : kind.startsWith("claude_") ? "claude"
          : "antigravity";
        const pubKey = String(obj.desktopHostPubKey || obj.pubKey || obj.publicKey || "").trim();
        return {
          ok: true,
          action: "upsert_endpoint",
          engine,
          label: String(obj.name || obj.title || kind),
          endpoint: {
            engine,
            kind,
            name: String(obj.name || obj.title || obj.sshHost || obj.url || kind).trim().slice(0, 80),
            url: String(obj.url || "").trim(),
            socketPath: String(obj.socketPath || "").trim(),
            sshHost: String(obj.sshHost || obj.host || "").trim(),
            sshUser: String(obj.sshUser || obj.user || "").trim(),
            sshPort: Number(obj.sshPort || obj.port || 22) || 22,
            remoteCwd: String(obj.remoteCwd || obj.cwd || "").trim(),
            remoteBinary: String(obj.remoteBinary || "").trim(),
            sessionId: String(obj.sessionId || "").trim(),
            bearerToken: String(obj.bearerToken || obj.token || "").trim(),
            accountAuth: obj.accountAuth === true || (!obj.bearerToken && !obj.token && kind === "claude_ccr"),
            desktopHostPubKey: pubKey,
            ...(pubKey ? {desktopHostFingerprint: computeDesktopHostShortFingerprint(pubKey)} : {}),
            localOnlyGuard: obj.localOnlyGuard !== false,
          },
        };
      }
    }
  }

  // 2. PEM 公钥（Antigravity DesktopHost ECDSA P-256）
  if (raw.includes("BEGIN PUBLIC KEY")) {
    const fp = computeDesktopHostShortFingerprint(raw);
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "antigravity",
      label: `Antigravity DesktopHost (${fp})`,
      endpoint: {
        engine: "antigravity",
        kind: "antigravity_desktop_host",
        name: `DesktopHost ${fp.slice(0, 9)}`,
        desktopHostPubKey: raw,
        desktopHostFingerprint: fp,
        localOnlyGuard: true,
      },
    };
  }

  // 3. Claude Code Remote Control URL (https://claude.ai/code/cse_... | session_...)
  const service = officialWebService(raw);
  let sessionId = raw.match(/^(?:cse|session)_[A-Za-z0-9_-]{8,}$/)?.[0];
  if (service === "claude") {
    const url = new URL(raw);
    const candidate = url.pathname.match(/^\/code\/((?:cse|session)_[A-Za-z0-9_-]+)\/?$/)?.[1]
      || url.searchParams.get("session") || url.searchParams.get("session_id");
    sessionId = candidate && /^(?:cse|session)_[A-Za-z0-9_-]+$/.test(candidate) ? candidate : null;
  }
  if (sessionId) {
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "claude",
      label: `Claude 桌面会话 (${sessionId.slice(0, 14)})`,
      endpoint: {
        engine: "claude",
        kind: "claude_ccr",
        name: `Claude 桌面 · ${sessionId.slice(-6)}`,
        url: "https://api.anthropic.com",
        sessionId,
        accountAuth: true,
        webUrl: `https://claude.ai/code/${encodeURIComponent(sessionId)}`,
        localOnlyGuard: true,
      },
    };
  }

  // 4. Codex WebSocket直连 URL (ws:// 或 wss://，自动剥离并保存 ?token= / #token=)
  if (/^wss?:\/\//i.test(raw)) {
    const parsed = new URL(raw);
    const qToken = parsed.searchParams.get("token") || parsed.searchParams.get("auth") || "";
    let fragToken = "";
    if (parsed.hash && parsed.hash.includes("token=")) {
      const m = parsed.hash.match(/token=([^&]+)/);
      if (m) fragToken = decodeURIComponent(m[1]);
    }
    const bearerToken = (qToken || fragToken).trim();
    parsed.searchParams.delete("token");
    parsed.searchParams.delete("auth");
    if (fragToken) parsed.hash = "";
    const cleanUrl = parsed.toString().replace(/\/$/, "");
    const hostLabel = parsed.host || cleanUrl;
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "codex",
      label: `Codex 桌面 (${hostLabel})`,
      endpoint: {
        engine: "codex",
        kind: "codex_ws",
        name: `Codex 桌面 · ${hostLabel}`,
        url: cleanUrl,
        bearerToken,
        localOnlyGuard: true,
      },
    };
  }

  // 5. SSH URI (ssh://user@host:port/path?engine=codex|claude|antigravity)
  if (/^ssh:\/\//i.test(raw)) {
    const parsed = new URL(raw);
    const engParam = String(parsed.searchParams.get("engine") || "codex").trim().toLowerCase();
    const engine = ["codex", "claude", "antigravity"].includes(engParam) ? engParam : "codex";
    const kind = `${engine}_ssh`;
    const sshHost = parsed.hostname;
    const sshUser = decodeURIComponent(parsed.username || "");
    const sshPort = Number(parsed.port || 22) || 22;
    const remoteCwd = decodeURIComponent(parsed.pathname || "").replace(/^\/+/, "/");
    return {
      ok: true,
      action: "upsert_endpoint",
      engine,
      label: `${engine} SSH (${sshHost})`,
      endpoint: {
        engine,
        kind,
        name: `${engine === "codex" ? "Codex" : engine === "claude" ? "Claude" : "Antigravity"} · ${sshHost}`,
        sshHost,
        sshUser,
        sshPort,
        remoteCwd: remoteCwd === "/" ? "" : remoteCwd,
        localOnlyGuard: true,
      },
    };
  }

  // 6. Antigravity Remote Control URL / antigravity://pair
  if (service === "antigravity" || raw.split("?")[0].toLowerCase() === "antigravity://pair") {
    let pubKey = "";
    let name = "Antigravity 桌面端";
    try {
      const u = new URL(raw);
      pubKey = String(u.searchParams.get("pubkey") || u.searchParams.get("public_key") || "").trim();
      const inst = String(u.searchParams.get("instance") || u.searchParams.get("name") || "").trim();
      if (inst) name = `Antigravity · ${inst}`;
    } catch {}
    if (pubKey) {
      const fp = computeDesktopHostShortFingerprint(pubKey);
      return {
        ok: true,
        action: "upsert_endpoint",
        engine: "antigravity",
        label: `${name} (${fp})`,
        endpoint: {
          engine: "antigravity",
          kind: "antigravity_desktop_host",
          name,
          desktopHostPubKey: pubKey,
          desktopHostFingerprint: fp,
          webUrl: service === "antigravity" ? raw : "https://antigravity.google.com",
          localOnlyGuard: true,
        },
      };
    }
    return {
      ok: true,
      action: "open_web",
      engine: "antigravity",
      label: name,
      webUrl: service === "antigravity" ? raw : "https://antigravity.google.com",
      detail: "已识别 Antigravity 远控链接，将在浏览器中打开官方远控界面（支持同 Google 账号直连）。",
    };
  }

  // 7. Codex ChatGPT 远控链接或手动配对码
  if (service === "codex") {
    return {
      ok: true,
      action: "open_web",
      engine: "codex",
      label: "ChatGPT Codex 远控",
      webUrl: raw,
      detail: "已识别 ChatGPT Codex 远控链接，可直接在浏览器打开；若需在 Solbraid 对话内直连桌面，请在电脑端启动 codex app-server --listen ws://0.0.0.0:4500 或使用 SSH 连接。",
    };
  }

  // 8. 通用 claude.ai/code 链接
  if (service === "claude") {
    return {
      ok: true,
      action: "open_web",
      engine: "claude",
      label: "Claude Code 远控页",
      webUrl: raw,
      detail: "已识别 claude.ai/code 链接（未含具体 session ID），可直接打开或点「刷新同账号桌面」自动拉取会话列表。",
    };
  }

  throw new Error("未能识别该二维码格式（支持 Claude 远控链接、Codex ws(s)://、SSH URI、Antigravity 链接/公钥及 JSON 配置）");
}

function inferKindFromJson(obj) {
  const eng = String(obj.engine || "").trim().toLowerCase();
  if (obj.desktopHostPubKey || obj.pubKey || obj.publicKey) return "antigravity_desktop_host";
  if (obj.sessionId && /^((?:cse|session)_)/i.test(String(obj.sessionId))) return "claude_ccr";
  if (obj.url && /^wss?:\/\//i.test(String(obj.url))) return "codex_ws";
  if (obj.socketPath) return "codex_daemon";
  if (obj.sshHost || obj.host) {
    if (eng === "claude") return "claude_ssh";
    if (eng === "antigravity") return "antigravity_ssh";
    return "codex_ssh";
  }
  return "";
}
