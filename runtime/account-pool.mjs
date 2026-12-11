import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import {createHash, randomUUID} from "node:crypto";
import {execFile, execFileSync, spawn} from "node:child_process";
import {promisify} from "node:util";
import {readCodexSessionTelemetry} from "./session-telemetry.mjs";

const execFileAsync = promisify(execFile);

export const SUPPORTED_POOL_AGENTS = Object.freeze(["antigravity", "claude", "codex"]);
const PENDING_SWITCH_TTL_MS = 10 * 60 * 1000;
const EXPIRING_SOON_MS = 10 * 60 * 1000;

/** 清洗字符串字段，彻底过滤 null / undefined / "null" / "undefined" 字面量。 */
export function cleanAccountText(value) {
  if (value === null || value === undefined) return "";
  const s = String(value).trim();
  if (!s) return "";
  const lower = s.toLowerCase();
  if (lower === "null" || lower === "undefined" || lower === "nan") return "";
  return s;
}

function cleanNullableText(value) {
  const s = cleanAccountText(value);
  return s || null;
}

export function normalizeAccountTier(agentId, rawTier, extra = {}) {
  const id = String(agentId || "").trim().toLowerCase();
  const raw = cleanAccountText(rawTier);
  const rateLimit = cleanAccountText(extra?.rateLimitTier);
  const combined = `${raw} ${rateLimit}`.trim().toLowerCase();
  if (!combined) return null;

  if (id === "antigravity") {
    if (/(?:^|[\s_-])g1[-_]?ultra|\bultra\b/i.test(combined)) return "Ultra";
    if (/(?:^|[\s_-])g1[-_]?pro|google\s*ai\s*pro|\bpro\b/i.test(combined)) return "Pro";
    if (/\benterprise\b/i.test(combined)) return "Enterprise";
    if (/\bstandard\b/i.test(combined)) return "Standard";
    if (/\bfree(?:[-_\s]?tier)?\b|\blegacy[-_\s]?tier\b/i.test(combined)) return "Free";
    if (/^(?:antigravity|gemini|none|unknown|default)$/i.test(raw)) return null;
    return raw || null;
  }
  if (id === "claude") {
    if (/\bmax\b|_max_/i.test(combined)) {
      if (/\b20x\b|_20x\b/i.test(combined)) return "Max 20x";
      if (/\b5x\b|_5x\b/i.test(combined)) return "Max 5x";
      return "Max";
    }
    if (/\bpro\b|_pro\b/i.test(combined)) return "Pro";
    if (/\bteam\b|_team\b/i.test(combined)) return "Team";
    if (/\benterprise\b/i.test(combined)) return "Enterprise";
    if (/\bfree\b/i.test(combined)) return "Free";
    if (/^(?:default_claude_ai|default|none|unknown)$/i.test(raw)) return null;
    return raw || null;
  }
  if (id === "codex") {
    if (/\bpro\b/i.test(combined)) return "Pro";
    if (/\bplus\b/i.test(combined)) return "Plus";
    if (/\bteam\b/i.test(combined)) return "Team";
    if (/\benterprise\b/i.test(combined)) return "Enterprise";
    if (/\bedu\b/i.test(combined)) return "Edu";
    if (/\bfree\b/i.test(combined)) return "Free";
    if (/^(?:none|unknown|default)$/i.test(raw)) return null;
    return raw || null;
  }
  return raw || null;
}

export function extractAntigravityTier(payload) {
  if (!payload || typeof payload !== "object") return null;
  const cmdData = payload?.command?.data && typeof payload.command.data === "object" ? payload.command.data : null;
  const userStatus = payload?.userStatus && typeof payload.userStatus === "object" ? payload.userStatus : null;
  const roots = [payload, cmdData, userStatus].filter(Boolean);
  const candidates = [];
  for (const r of roots) {
    // Google Cloud Code consumer accounts report currentTier="free-tier" while storing Google AI Ultra/Pro in paidTier.
    const paid = r.paidTier || r.paid_tier;
    if (paid && typeof paid === "object") {
      candidates.push(paid.id, paid.name, paid.description);
    } else if (typeof paid === "string") {
      candidates.push(paid);
    }
    const userTier = r.userTier || r.user_tier;
    if (userTier && typeof userTier === "object") {
      candidates.push(userTier.id, userTier.name);
    } else if (typeof userTier === "string") {
      candidates.push(userTier);
    }
    const planInfo = r.planStatus?.planInfo || r.plan_status?.plan_info || r.planInfo || r.plan_info;
    if (planInfo && typeof planInfo === "object") {
      candidates.push(planInfo.teamsTier, planInfo.teams_tier, planInfo.planName, planInfo.plan_name, planInfo.tier);
    }
    candidates.push(r.subscriptionTier, r.subscription_tier, r.tier, r.planName, r.plan_name, r.plan);
    const cur = r.currentTier || r.current_tier;
    if (cur && typeof cur === "object") {
      candidates.push(cur.id, cur.name);
    } else if (typeof cur === "string") {
      candidates.push(cur);
    }
  }
  for (const raw of candidates) {
    const normalized = normalizeAccountTier("antigravity", raw);
    if (normalized) return normalized;
  }
  return null;
}

function readAntigravityAccessToken(home = process.env.HOME || os.homedir()) {
  const specs = getAgentCredentialFiles("antigravity", home).filter(s => s.primary);
  for (const spec of specs) {
    if (!fs.existsSync(spec.path)) continue;
    try {
      const parsed = JSON.parse(fs.readFileSync(spec.path, "utf8"));
      let tokObj = parsed;
      if (parsed?.token && typeof parsed.token === "object" && !Array.isArray(parsed.token)) {
        tokObj = parsed.token;
      } else if (typeof parsed?.token === "string" && parsed.token.trim().startsWith("{")) {
        try { tokObj = JSON.parse(parsed.token); } catch {}
      }
      const accessToken = cleanAccountText(tokObj?.access_token || tokObj?.accessToken || parsed?.access_token || parsed?.accessToken);
      if (accessToken) return accessToken;
    } catch {}
  }
  return "";
}

function curlPostJsonWithStdinHeaders({url, headers, body, env, timeoutMs = 10_000}) {
  return new Promise((resolve, reject) => {
    const maxSec = Math.max(2, Math.ceil(timeoutMs / 1000));
    const child = spawn("curl", ["-fsS", "--max-time", String(maxSec), "-K", "-"], {
      env,
      stdio: ["pipe", "pipe", "pipe"],
    });
    let stdout = "";
    let stderr = "";
    const timer = setTimeout(() => {
      try { child.kill("SIGTERM"); } catch {}
    }, timeoutMs + 1500);
    timer.unref?.();
    child.stdout.on("data", chunk => { if (stdout.length < 512 * 1024) stdout += chunk.toString("utf8"); });
    child.stderr.on("data", chunk => { if (stderr.length < 4096) stderr += chunk.toString("utf8"); });
    child.once("error", err => { clearTimeout(timer); reject(err); });
    child.once("close", code => {
      clearTimeout(timer);
      if (code === 0) resolve(stdout);
      else reject(new Error(stderr.trim() || `curl exit ${code}`));
    });
    const escapeCfg = (s) => String(s).replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/[\r\n]/g, "");
    const lines = [
      `url = "${escapeCfg(url)}"`,
      'request = "POST"',
      ...Object.entries(headers || {}).map(([k, v]) => `header = "${escapeCfg(`${k}: ${v}`)}"`),
      `data = "${escapeCfg(body)}"`,
    ];
    child.stdin.end(lines.join("\n") + "\n");
  });
}

export async function fetchAntigravitySubscriptionTier({
  home = process.env.HOME || os.homedir(),
  env = process.env,
  timeoutMs = 10_000,
  accessToken = "",
  endpoints = [
    "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
    "https://cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
  ],
  fetcher = null,
} = {}) {
  const token = cleanAccountText(accessToken) || readAntigravityAccessToken(home);
  if (!token) return null;
  const headers = {
    Authorization: `Bearer ${token}`,
    "Content-Type": "application/json",
    "User-Agent": "antigravity/1.5.27",
  };
  const body = JSON.stringify({metadata: {ideType: "ANTIGRAVITY"}});
  const hasProxy = Boolean(
    env?.HTTPS_PROXY || env?.https_proxy || env?.ALL_PROXY || env?.all_proxy || env?.HTTP_PROXY || env?.http_proxy,
  );
  for (const url of endpoints) {
    let parsed = null;
    try {
      if (typeof fetcher === "function") {
        const res = await fetcher(url, {method: "POST", headers, body, signal: AbortSignal.timeout(timeoutMs)});
        if (!res?.ok) continue;
        parsed = await res.json();
      } else if (hasProxy) {
        try {
          const text = await curlPostJsonWithStdinHeaders({url, headers, body, env, timeoutMs});
          parsed = JSON.parse(text);
        } catch {
          const res = await fetch(url, {method: "POST", headers, body, signal: AbortSignal.timeout(timeoutMs)});
          if (!res.ok) continue;
          parsed = await res.json();
        }
      } else {
        try {
          const res = await fetch(url, {method: "POST", headers, body, signal: AbortSignal.timeout(timeoutMs)});
          if (!res.ok) continue;
          parsed = await res.json();
        } catch {
          const text = await curlPostJsonWithStdinHeaders({url, headers, body, env, timeoutMs});
          parsed = JSON.parse(text);
        }
      }
    } catch {
      continue;
    }
    if (!parsed || typeof parsed !== "object") continue;
    const tier = extractAntigravityTier(parsed);
    if (tier) {
      return {
        tier,
        rawTierId: cleanNullableText(parsed?.paidTier?.id || parsed?.currentTier?.id),
        rawTierName: cleanNullableText(parsed?.paidTier?.name || parsed?.currentTier?.name),
        isWorkspaceUser: Boolean(parsed?.isWorkspaceUser),
      };
    }
  }
  return null;
}

function parseExpiryMs(raw) {
  if (raw === null || raw === undefined || raw === "") return null;
  if (typeof raw === "number" && Number.isFinite(raw)) {
    if (raw <= 0) return null;
    return raw < 1e12 ? Math.round(raw * 1000) : Math.round(raw);
  }
  const s = cleanAccountText(raw);
  if (!s) return null;
  const num = Number(s);
  if (Number.isFinite(num) && num > 0) return num < 1e12 ? Math.round(num * 1000) : Math.round(num);
  const parsed = Date.parse(s);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
}

function sha256Hex(input) {
  return createHash("sha256").update(String(input || "")).digest("hex");
}

function decodeJwtPayload(jwtStr) {
  if (typeof jwtStr !== "string" || !jwtStr.includes(".")) return null;
  const parts = jwtStr.split(".");
  if (parts.length < 2) return null;
  try {
    const json = Buffer.from(parts[1], "base64url").toString("utf8");
    return JSON.parse(json);
  } catch {
    return null;
  }
}

export function getAgentCredentialFiles(agentId, home = process.env.HOME || os.homedir(), overrides = {}) {
  const id = String(agentId || "").trim().toLowerCase();
  if (id === "antigravity") {
    const gemDir = overrides?.geminiDir || path.join(home, ".gemini");
    const xdgCfg = overrides?.xdgConfigHome || path.join(home, ".config");
    return [
      {key: "agy_cli_oauth", path: path.join(gemDir, "antigravity-cli", "antigravity-oauth-token"), primary: true},
      {key: "jetski_oauth", path: path.join(gemDir, "jetski-standalone-oauth-token"), primary: true},
      {key: "user_scope", path: path.join(xdgCfg, "antigravity", "credential-user-scope"), primary: false},
      {key: "acp_auth_state", path: path.join(gemDir, "antigravity-cli", "cache", "acp-auth-state.json"), primary: false},
      {key: "agy_oauth_creds", path: path.join(gemDir, "antigravity", "oauth_creds.json"), primary: true},
      {key: "root_oauth_creds", path: path.join(gemDir, "oauth_creds.json"), primary: true},
    ];
  }
  if (id === "claude") {
    const claudeDir = overrides?.claudeConfigDir || process.env.CLAUDE_CONFIG_DIR || path.join(home, ".claude");
    const claudeJson = overrides?.claudeConfigDir
      ? path.join(claudeDir, ".claude.json")
      : (process.env.CLAUDE_CONFIG_DIR ? path.join(claudeDir, ".claude.json") : path.join(home, ".claude.json"));
    return [
      {key: "claude_credentials", path: path.join(claudeDir, ".credentials.json"), primary: true},
      {key: "claude_state", path: claudeJson, primary: false, oauthAccountOnly: true},
    ];
  }
  if (id === "codex") {
    const codexHome = overrides?.codexHome || process.env.CODEX_HOME || path.join(home, ".codex");
    return [
      {key: "codex_auth", path: path.join(codexHome, "auth.json"), primary: true},
    ];
  }
  throw new Error(`不支持的账号池 Agent：${agentId}`);
}

export function inspectLiveAgentCredential(agentId, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  const specs = getAgentCredentialFiles(id, home);
  const files = {};
  let hasPrimary = false;
  let email = "";
  let planType = "";
  let rateLimitTier = "";
  let authMethod = "none";
  let rtSeed = "";
  let tokenExpiresAt = null;
  let latestMtimeMs = 0;

  for (const spec of specs) {
    if (!fs.existsSync(spec.path)) continue;
    let st;
    try { st = fs.statSync(spec.path); } catch { continue; }
    if (!st.isFile() || st.size <= 0) continue;
    let raw = "";
    try { raw = fs.readFileSync(spec.path, "utf8"); } catch { continue; }
    if (!raw.trim()) continue;
    if (st.mtimeMs > latestMtimeMs) latestMtimeMs = st.mtimeMs;

    if (spec.oauthAccountOnly) {
      try {
        const parsed = JSON.parse(raw);
        if (parsed?.oauthAccount && typeof parsed.oauthAccount === "object") {
          files[spec.key] = JSON.stringify({oauthAccount: parsed.oauthAccount});
          email = email || cleanAccountText(parsed.oauthAccount.emailAddress || parsed.oauthAccount.email);
          planType = planType || cleanAccountText(parsed.oauthAccount.subscriptionType || parsed.oauthAccount.organizationName);
        }
      } catch {}
      continue;
    }

    files[spec.key] = raw;
    if (spec.primary) hasPrimary = true;

    try {
      const parsed = JSON.parse(raw);
      if (id === "antigravity") {
        if (spec.key === "acp_auth_state") {
          const m = cleanAccountText(parsed.methodId);
          if (m && authMethod === "none") authMethod = m;
          continue;
        }
        const rawMethod = cleanAccountText(parsed.auth_method || parsed.authMethod);
        if (rawMethod) authMethod = rawMethod;
        else if (authMethod === "none") authMethod = "oauth-personal";
        email = email || cleanAccountText(parsed.id_token_email || parsed.email || parsed.account_email || parsed.user?.email);
        let tokObj = parsed;
        if (parsed.token && typeof parsed.token === "object" && !Array.isArray(parsed.token)) {
          tokObj = parsed.token;
        } else if (typeof parsed.token === "string" && parsed.token.trim().startsWith("{")) {
          try { tokObj = JSON.parse(parsed.token); } catch {}
        }
        const rt = cleanAccountText(tokObj?.refresh_token || parsed?.refresh_token || tokObj?.refreshToken || parsed?.refreshToken);
        if (rt && !rtSeed) rtSeed = rt;
        const exp = parseExpiryMs(tokObj?.expiry ?? tokObj?.expiry_date ?? tokObj?.expires_at ?? parsed?.expiry ?? parsed?.expiry_date);
        if (exp && (!tokenExpiresAt || exp > tokenExpiresAt)) tokenExpiresAt = exp;
        const idJwt = decodeJwtPayload(tokObj?.id_token || parsed?.id_token || "");
        if (!email && idJwt?.email) email = cleanAccountText(idJwt.email);
        if (!planType) planType = cleanAccountText(extractAntigravityTier(parsed) || parsed.tier || parsed.plan || parsed.planName);
      } else if (id === "claude") {
        const oauth = parsed?.claudeAiOauth || parsed;
        if (oauth?.accessToken || oauth?.refreshToken) {
          hasPrimary = true;
          authMethod = "claude.ai";
          planType = planType || cleanAccountText(oauth.subscriptionType || oauth.rateLimitTier);
          rateLimitTier = rateLimitTier || cleanAccountText(oauth.rateLimitTier);
          const rt = cleanAccountText(oauth.refreshToken || oauth.accessToken);
          if (rt && !rtSeed) rtSeed = rt;
          const exp = parseExpiryMs(oauth.expiresAt ?? oauth.expires_at ?? oauth.expiry);
          if (exp && (!tokenExpiresAt || exp > tokenExpiresAt)) tokenExpiresAt = exp;
          if (!email) email = cleanAccountText(oauth.email || oauth.accountEmail);
        } else if (cleanAccountText(parsed?.apiKey || parsed?.ANTHROPIC_API_KEY)) {
          hasPrimary = true;
          authMethod = "apiKey";
          rtSeed = cleanAccountText(parsed.apiKey || parsed.ANTHROPIC_API_KEY);
        }
      } else if (id === "codex") {
        const tokens = parsed?.tokens || {};
        if (tokens.refresh_token || tokens.access_token || tokens.id_token) {
          hasPrimary = true;
          authMethod = "chatgpt";
          const rt = cleanAccountText(tokens.refresh_token || tokens.account_id || tokens.access_token);
          if (rt && !rtSeed) rtSeed = rt;
          const jwt = decodeJwtPayload(tokens.id_token || tokens.access_token || "");
          if (jwt) {
            email = email || cleanAccountText(jwt.email || jwt["https://api.openai.com/profile"]?.email);
            const authClaim = jwt["https://api.openai.com/auth"] || {};
            planType = planType || cleanAccountText(authClaim.chatgpt_plan_type);
            const exp = parseExpiryMs(jwt.exp);
            if (exp && (!tokenExpiresAt || exp > tokenExpiresAt)) tokenExpiresAt = exp;
          }
        } else if (cleanAccountText(parsed?.OPENAI_API_KEY)) {
          hasPrimary = true;
          authMethod = "apiKey";
          rtSeed = cleanAccountText(parsed.OPENAI_API_KEY);
        }
      }
    } catch {
      const m = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
      if (m && !email) email = cleanAccountText(m[0]);
    }
  }

  if (!hasPrimary || Object.keys(files).length === 0) {
    return {
      exists: false,
      agentId: id,
      credHash: "",
      rtHash: "",
      email: "",
      accountName: "",
      tier: null,
      planType: "",
      authMode: "none",
      authMethod: "none",
      tokenExpiresAt: null,
      tokenExpired: false,
      mtimeMs: 0,
      files: {},
    };
  }

  const canonical = Object.keys(files).sort().map(k => `${k}:${files[k].trim()}`).join("\n---\n");
  const credHash = sha256Hex(canonical);
  const rtHash = rtSeed ? sha256Hex(`${id}:rt:${rtSeed}`) : credHash;
  const cleanEmail = email.toLowerCase();
  const cleanPlan = normalizeAccountTier(id, planType, {rateLimitTier}) || cleanAccountText(planType);
  const tokenExpired = Boolean(tokenExpiresAt && tokenExpiresAt <= Date.now());

  return {
    exists: true,
    agentId: id,
    credHash,
    rtHash,
    email: cleanEmail,
    accountName: cleanEmail,
    tier: cleanPlan || null,
    planType: cleanPlan,
    authMode: cleanAccountText(authMethod) || "oauth",
    authMethod: cleanAccountText(authMethod) || "oauth",
    tokenExpiresAt,
    tokenExpired,
    mtimeMs: latestMtimeMs || Date.now(),
    files,
    bundle: {files},
  };
}

function snapshotFile(file) {
  let stat;
  try { stat = fs.lstatSync(file); }
  catch (err) { if (err.code === "ENOENT") return null; throw err; }
  if (!stat.isFile()) throw new Error("凭据或索引路径不是普通文件：" + file);
  return {bytes: fs.readFileSync(file), mode: stat.mode & 0o7777};
}

function sameFile(a, b) {
  return a === null || b === null ? a === b : a.mode === b.mode && a.bytes.equals(b.bytes);
}

function replaceFile(file, image) {
  if (!image) {
    fs.rmSync(file, {force: true});
    return;
  }
  fs.mkdirSync(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = file + "." + randomUUID() + ".tmp";
  try {
    fs.writeFileSync(tmp, image.bytes, {flag: "wx", mode: 0o600});
    fs.chmodSync(tmp, image.mode);
    fs.renameSync(tmp, file);
  } finally { fs.rmSync(tmp, {force: true}); }
}

function restoreCredentials(agentId, bundle, home, indexPaths, commit) {
  const files = bundle?.files ?? bundle ?? {};
  const specs = getAgentCredentialFiles(agentId, home);
  const before = new Map();
  const desired = new Map();
  let hasPrimary = false;
  for (const spec of specs) {
    const original = snapshotFile(spec.path);
    before.set(spec.path, original);
    let raw = files[spec.key];
    if (Object.hasOwn(files, spec.key) && (typeof raw !== "string" || !raw.trim())) {
      throw new Error("无效凭据文件：" + spec.key);
    }
    if (raw && spec.primary) hasPrimary = true;
    if (spec.oauthAccountOnly) {
      if (!raw && !original) continue;
      const existing = original ? JSON.parse(original.bytes.toString("utf8")) : {};
      if (!existing || typeof existing !== "object" || Array.isArray(existing)) throw new Error("无效的 Claude 状态文件");
      if (raw) {
        const account = JSON.parse(raw)?.oauthAccount;
        if (!account || typeof account !== "object" || Array.isArray(account)) throw new Error("无效的 Claude 账号字段");
        existing.oauthAccount = account;
      } else {
        if (!Object.hasOwn(existing, "oauthAccount")) continue;
        delete existing.oauthAccount;
      }
      raw = JSON.stringify(existing, null, 2) + "\n";
    } else if (raw && spec.path.endsWith(".json")) {
      try { JSON.parse(raw); } catch { throw new Error("无效的凭据 JSON：" + spec.key); }
    }
    desired.set(spec.path, raw ? {bytes: Buffer.from(raw), mode: 0o600} : null);
  }
  if (!hasPrimary) return false;
  for (const file of indexPaths) before.set(file, snapshotFile(file));
  try {
    for (const [file, image] of desired) {
      if (!sameFile(before.get(file), image)) replaceFile(file, image);
      if (!sameFile(snapshotFile(file), image)) throw new Error("凭据写入校验失败：" + file);
    }
    return commit();
  } catch (err) {
    const errors = [];
    for (const [file, image] of before) {
      try {
        if (!sameFile(snapshotFile(file), image)) replaceFile(file, image);
        if (!sameFile(snapshotFile(file), image)) throw new Error("还原校验失败");
      } catch (restoreError) { errors.push(file + "：" + restoreError.message); }
    }
    if (errors.length) throw new Error(err.message + "；恢复失败：" + errors.join("；"), {cause: err});
    throw err;
  }
}

export function restoreAgentCredentialBundle(agentId, bundle, home = process.env.HOME || os.homedir()) {
  return restoreCredentials(agentId, bundle, home, [], () => true);
}

export function clearLiveAgentCredential(agentId, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  const specs = getAgentCredentialFiles(id, home);
  for (const spec of specs) {
    if (spec.oauthAccountOnly) {
      if (fs.existsSync(spec.path)) {
        try {
          const cur = JSON.parse(fs.readFileSync(spec.path, "utf8"));
          if (cur && typeof cur === "object" && "oauthAccount" in cur) {
            delete cur.oauthAccount;
            replaceFile(spec.path, {bytes: Buffer.from(JSON.stringify(cur, null, 2) + "\n"), mode: 0o600});
          }
        } catch {}
      }
      continue;
    }
    if (fs.existsSync(spec.path)) {
      try { fs.unlinkSync(spec.path); } catch {}
    }
  }
}

export class AccountPoolStore {
  constructor({dataDir, home} = {}) {
    this.home = home || process.env.HOME || os.homedir();
    this.dataDir = dataDir || path.join(this.home, ".solbraid", "accounts");
    this.poolPath = path.join(this.dataDir, "pool.json");
    this.poolBackupPath = path.join(this.dataDir, "pool.json.bak");
    this.vaultDir = path.join(this.dataDir, "vault");
  }

  _ensureDirs() {
    fs.mkdirSync(this.vaultDir, {recursive: true, mode: 0o700});
  }

  _sanitizeSlot(agentId, key, raw) {
    const src = raw && typeof raw === "object" ? raw : {};
    const email = cleanNullableText(src.email)?.toLowerCase() || null;
    const alias = cleanAccountText(src.alias) || email || key;
    const quotaTier = src.quota && typeof src.quota === "object" ? src.quota.tier : null;
    const tier = normalizeAccountTier(agentId, src.tier) || normalizeAccountTier(agentId, quotaTier) || cleanNullableText(src.tier);
    const authMode = cleanAccountText(src.authMode) || "oauth";
    const note = cleanAccountText(src.note);
    const priority = Number.isFinite(Number(src.priority)) ? Math.trunc(Number(src.priority)) : 0;
    const tokenExpiresAt = parseExpiryMs(src.tokenExpiresAt);
    return {
      ...src,
      key,
      agentId,
      email,
      alias,
      tier,
      authMode,
      note,
      priority,
      credHash: cleanNullableText(src.credHash),
      rtHash: cleanNullableText(src.rtHash),
      disabled: Boolean(src.disabled),
      needsReauth: Boolean(src.needsReauth),
      tokenExpiresAt,
      addedAt: cleanAccountText(src.addedAt) || new Date().toISOString(),
      lastActiveAt: cleanAccountText(src.lastActiveAt) || cleanAccountText(src.addedAt) || new Date().toISOString(),
      quota: src.quota && typeof src.quota === "object" ? src.quota : null,
    };
  }

  _parseAndNormalizePool(rawText) {
    const emptyAgent = () => ({activeKey: null, pendingSwitch: null, accounts: {}});
    const parsed = JSON.parse(rawText);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed) ||
        !parsed.agents || typeof parsed.agents !== "object" || Array.isArray(parsed.agents)) {
      throw new Error("账号索引结构无效");
    }
    for (const id of SUPPORTED_POOL_AGENTS) {
      if (!Object.hasOwn(parsed.agents, id)) {
        parsed.agents[id] = emptyAgent();
      }
      const pool = parsed.agents[id];
      if (!pool || typeof pool !== "object" || Array.isArray(pool) ||
          !pool.accounts || typeof pool.accounts !== "object" || Array.isArray(pool.accounts)) {
        throw new Error(`账号索引结构无效：${id}`);
      }
      pool.activeKey = cleanNullableText(pool.activeKey);
      const cleanedAccounts = {};
      for (const [k, meta] of Object.entries(pool.accounts)) {
        const cleanKey = cleanAccountText(k);
        if (!cleanKey || !meta || typeof meta !== "object") continue;
        cleanedAccounts[cleanKey] = this._sanitizeSlot(id, cleanKey, meta);
      }
      pool.accounts = cleanedAccounts;
      if (pool.activeKey && !pool.accounts[pool.activeKey]) {
        pool.activeKey = null;
      }
    }
    parsed.version = 3;
    return parsed;
  }

  _loadState() {
    this._ensureDirs();
    const emptyAgent = () => ({activeKey: null, pendingSwitch: null, accounts: {}});
    const defaultState = {
      version: 3,
      agents: {
        antigravity: emptyAgent(),
        claude: emptyAgent(),
        codex: emptyAgent(),
      },
    };
    try {
      return this._parseAndNormalizePool(fs.readFileSync(this.poolPath, "utf8"));
    } catch (error) {
      if (error.code === "ENOENT") {
        if (fs.existsSync(this.poolBackupPath)) {
          try {
            const recovered = this._parseAndNormalizePool(fs.readFileSync(this.poolBackupPath, "utf8"));
            this._saveState(recovered);
            return recovered;
          } catch {}
        }
        return defaultState;
      }
      // 主索引损坏时尝试从自动备份恢复，避免丢失已保存的多账号索引
      if (fs.existsSync(this.poolBackupPath)) {
        try {
          const recovered = this._parseAndNormalizePool(fs.readFileSync(this.poolBackupPath, "utf8"));
          try { fs.copyFileSync(this.poolPath, `${this.poolPath}.corrupt.${Date.now()}`); } catch {}
          this._saveState(recovered);
          return recovered;
        } catch {}
      }
      throw new Error("无法读取账号索引，已保留原文件；请检查文件权限或从备份恢复 pool.json", {cause: error});
    }
  }

  _saveState(state) {
    this._ensureDirs();
    if (fs.existsSync(this.poolPath)) {
      try { fs.copyFileSync(this.poolPath, this.poolBackupPath); } catch {}
    }
    replaceFile(this.poolPath, {bytes: Buffer.from(JSON.stringify(state, null, 2) + "\n"), mode: 0o600});
  }

  _bundlePath(agentId, slotKey) {
    const safeKey = String(slotKey).replace(/[^a-zA-Z0-9._@-]/g, "_");
    return path.join(this.vaultDir, `${agentId}__${safeKey}.json`);
  }

  _saveBundle(agentId, slotKey, bundle) {
    this._ensureDirs();
    const p = this._bundlePath(agentId, slotKey);
    replaceFile(p, {bytes: Buffer.from(JSON.stringify(bundle, null, 2) + "\n"), mode: 0o600});
    return p;
  }

  _readBundle(agentId, slotKey) {
    const p = this._bundlePath(agentId, slotKey);
    if (!fs.existsSync(p)) return null;
    try {
      return JSON.parse(fs.readFileSync(p, "utf8"));
    } catch {
      return null;
    }
  }

  _invalidateDuplicateSlots(agentPool, keepKey, {rtHash, credHash, email}) {
    let invalidated = 0;
    for (const [k, meta] of Object.entries(agentPool.accounts)) {
      if (k === keepKey || !meta) continue;
      const sameRt = rtHash && meta.rtHash && meta.rtHash === rtHash;
      const sameCred = credHash && meta.credHash && meta.credHash === credHash;
      const sameEmail = email && meta.email && meta.email.toLowerCase() === email.toLowerCase();
      if (sameRt || sameCred || sameEmail) {
        meta.credHash = null;
        meta.rtHash = null;
        meta.needsReauth = true;
        meta.invalidatedBy = keepKey;
        meta.invalidatedAt = new Date().toISOString();
        invalidated++;
      }
    }
    return invalidated;
  }

  reconcileAgent(agentId) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    if (!pool) return {activeKey: null, live: {exists: false}, accounts: []};

    let pendingRemainingSec = 0;
    if (pool.pendingSwitch?.startedAt) {
      const age = Date.now() - new Date(pool.pendingSwitch.startedAt).getTime();
      if (!Number.isFinite(age) || age > PENDING_SWITCH_TTL_MS) {
        pool.pendingSwitch = null;
        this._saveState(state);
      } else {
        pendingRemainingSec = Math.max(0, Math.ceil((PENDING_SWITCH_TTL_MS - age) / 1000));
      }
    }

    const live = inspectLiveAgentCredential(id, this.home);
    const crossAccountPending = Boolean(
      pool.pendingSwitch?.expectedEmail &&
      live.email &&
      pool.pendingSwitch.expectedEmail !== live.email.toLowerCase(),
    );
    if (live.exists && live.credHash && !crossAccountPending) {
      let matchedKey = null;
      for (const [k, meta] of Object.entries(pool.accounts)) {
        if (!meta) continue;
        if ((live.rtHash && meta.rtHash === live.rtHash) || meta.credHash === live.credHash) {
          matchedKey = k;
          break;
        }
        if (live.email && meta.email && live.email.toLowerCase() === meta.email.toLowerCase()) {
          matchedKey = k;
          break;
        }
      }
      if (!matchedKey && pool.pendingSwitch?.targetKey && pool.accounts[pool.pendingSwitch.targetKey]) {
        const targetMeta = pool.accounts[pool.pendingSwitch.targetKey];
        if (!targetMeta.email || !live.email || targetMeta.email.toLowerCase() === live.email.toLowerCase()) {
          matchedKey = pool.pendingSwitch.targetKey;
        }
      }
      if (!matchedKey) {
        matchedKey = live.email
          ? live.email.toLowerCase()
          : `${id}-${(live.rtHash || live.credHash).slice(0, 8)}`;
      }
      const existing = pool.accounts[matchedKey] || {};
      const resolvedTier = cleanNullableText(live.tier) || cleanNullableText(existing.tier);
      const resolvedEmail = cleanNullableText(live.email)?.toLowerCase() || cleanNullableText(existing.email)?.toLowerCase() || null;
      const resolvedAlias = cleanAccountText(existing.alias) || cleanAccountText(pool.pendingSwitch?.alias) || resolvedEmail || matchedKey;
      pool.accounts[matchedKey] = this._sanitizeSlot(id, matchedKey, {
        ...existing,
        key: matchedKey,
        agentId: id,
        email: resolvedEmail,
        alias: resolvedAlias,
        tier: resolvedTier,
        authMode: cleanAccountText(live.authMode) || cleanAccountText(existing.authMode) || "oauth",
        credHash: live.credHash,
        rtHash: live.rtHash || existing.rtHash || null,
        tokenExpiresAt: live.tokenExpiresAt ?? existing.tokenExpiresAt ?? null,
        disabled: Boolean(existing.disabled),
        needsReauth: false,
        addedAt: existing.addedAt || new Date().toISOString(),
        lastActiveAt: new Date().toISOString(),
        quota: existing.quota || null,
      });
      // 自动将 CLI 在后台刷新的最新 Token 同步回保险库，避免切回旧号时恢复到过期 Token
      this._saveBundle(id, matchedKey, live.bundle);
      this._invalidateDuplicateSlots(pool, matchedKey, {
        rtHash: live.rtHash,
        credHash: live.credHash,
        email: live.email,
      });
      pool.activeKey = matchedKey;
      if (pool.pendingSwitch?.targetKey === matchedKey) {
        pool.pendingSwitch = null;
        pendingRemainingSec = 0;
      }
      this._saveState(state);
    }

    return this._describePool(id, pool, live, pendingRemainingSec);
  }

  _describePool(id, pool, live, pendingRemainingSec) {
    const nowMs = Date.now();
    const accounts = Object.values(pool.accounts)
      .map((rawAcc) => {
        const acc = this._sanitizeSlot(id, rawAcc.key, rawAcc);
        const isActive = acc.key === pool.activeKey && live.exists;
        const hasSavedBundle = fs.existsSync(this._bundlePath(id, acc.key));
        const expMs = isActive && live.tokenExpiresAt ? live.tokenExpiresAt : acc.tokenExpiresAt;
        const tokenExpired = Boolean(expMs && expMs <= nowMs);
        const tokenExpiringSoon = Boolean(expMs && !tokenExpired && (expMs - nowMs) <= EXPIRING_SOON_MS);
        return {
          ...acc,
          isActive,
          hasSavedBundle,
          tokenExpiresAt: expMs || null,
          tokenExpired,
          tokenExpiringSoon,
        };
      })
      .sort((a, b) => {
        if (a.isActive !== b.isActive) return a.isActive ? -1 : 1;
        if (a.disabled !== b.disabled) return a.disabled ? 1 : -1;
        if ((b.priority || 0) !== (a.priority || 0)) return (b.priority || 0) - (a.priority || 0);
        return String(b.lastActiveAt || "").localeCompare(String(a.lastActiveAt || ""));
      });

    const activeSlot = accounts.find(a => a.isActive) || null;
    const liveTier = cleanNullableText(live.tier)
      || (activeSlot && (!live.credHash || activeSlot.credHash === live.credHash) ? cleanNullableText(activeSlot.tier) : null);
    const hasLastBackup = fs.existsSync(this._bundlePath(id, "__last_backup__"));
    return {
      agentId: id,
      activeKey: pool.activeKey,
      pendingSwitch: pool.pendingSwitch
        ? {...pool.pendingSwitch, remainingSec: pendingRemainingSec}
        : null,
      hasLastBackup,
      live: {
        exists: live.exists,
        email: cleanAccountText(live.email),
        accountName: cleanAccountText(live.accountName),
        tier: liveTier,
        authMode: cleanAccountText(live.authMode) || "none",
        credHash: cleanAccountText(live.credHash),
        tokenExpiresAt: live.tokenExpiresAt || null,
        tokenExpired: Boolean(live.tokenExpired),
      },
      accounts,
    };
  }

  listAll() {
    return {
      antigravity: this.reconcileAgent("antigravity"),
      claude: this.reconcileAgent("claude"),
      codex: this.reconcileAgent("codex"),
    };
  }

  prepareAdd(agentId, {alias, expectedEmail, clearLive = true} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    this.reconcileAgent(id);
    const state = this._loadState();
    const pool = state.agents[id];
    const liveBefore = inspectLiveAgentCredential(id, this.home);
    if (liveBefore.exists && liveBefore.bundle) {
      this._saveBundle(id, "__last_backup__", liveBefore.bundle);
    }
    const targetKey = expectedEmail
      ? String(expectedEmail).trim().toLowerCase()
      : `pending-${Date.now().toString(36)}`;
    pool.pendingSwitch = {
      action: "add",
      targetKey,
      alias: cleanNullableText(alias),
      expectedEmail: cleanNullableText(expectedEmail)?.toLowerCase() || null,
      previousActiveKey: pool.activeKey || null,
      previousCredHash: liveBefore.credHash || null,
      startedAt: new Date().toISOString(),
    };
    this._saveState(state);
    if (clearLive) {
      clearLiveAgentCredential(id, this.home);
    }
    return this.reconcileAgent(id);
  }

  completeAdd(agentId, {alias, note} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const live = inspectLiveAgentCredential(id, this.home);
    if (!live.exists || !live.credHash) {
      return {
        ok: false,
        error: "未检测到新的有效登录凭据，请先完成 OAuth 或 CLI 登录。",
        pool: this.reconcileAgent(id),
      };
    }
    const pending = pool.pendingSwitch;
    if (pending?.expectedEmail && live.email && pending.expectedEmail !== live.email.toLowerCase()) {
      return {
        ok: false,
        crossAccountBlocked: true,
        error: `防串号拦截：预期登录账号 ${pending.expectedEmail}，实际登录为 ${live.email}`,
        pool: this.reconcileAgent(id),
      };
    }
    const slotKey = (cleanAccountText(live.email) || cleanAccountText(pending?.expectedEmail) || `${id}-${(live.rtHash || live.credHash).slice(0, 8)}`).toLowerCase();
    const existing = pool.accounts[slotKey] || {};
    const resolvedEmail = cleanNullableText(live.email)?.toLowerCase() || cleanNullableText(existing.email)?.toLowerCase() || cleanNullableText(pending?.expectedEmail)?.toLowerCase() || null;
    pool.accounts[slotKey] = this._sanitizeSlot(id, slotKey, {
      ...existing,
      key: slotKey,
      agentId: id,
      email: resolvedEmail,
      alias: cleanAccountText(alias) || cleanAccountText(pending?.alias) || cleanAccountText(existing.alias) || resolvedEmail || slotKey,
      note: note !== undefined ? cleanAccountText(note) : cleanAccountText(existing.note),
      tier: cleanNullableText(live.tier) || cleanNullableText(existing.tier),
      authMode: cleanAccountText(live.authMode) || cleanAccountText(existing.authMode) || "oauth",
      credHash: live.credHash,
      rtHash: live.rtHash || existing.rtHash || null,
      tokenExpiresAt: live.tokenExpiresAt ?? existing.tokenExpiresAt ?? null,
      disabled: false,
      needsReauth: false,
      addedAt: existing.addedAt || new Date().toISOString(),
      lastActiveAt: new Date().toISOString(),
      quota: existing.quota || null,
    });
    this._saveBundle(id, slotKey, live.bundle);
    this._invalidateDuplicateSlots(pool, slotKey, {
      rtHash: live.rtHash,
      credHash: live.credHash,
      email: live.email,
    });
    pool.activeKey = slotKey;
    pool.pendingSwitch = null;
    this._saveState(state);
    return {ok: true, key: slotKey, pool: this.reconcileAgent(id)};
  }

  /** 显式保存/快照当前实时登录凭据（支持更新别名与备注，同时强制落盘保险库与备份）。 */
  saveCurrentSnapshot(agentId, {alias, note} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const res = this.completeAdd(id, {alias, note});
    if (!res.ok) return res;
    const live = inspectLiveAgentCredential(id, this.home);
    if (live.exists && live.bundle) {
      this._saveBundle(id, "__last_backup__", live.bundle);
    }
    return {...res, saved: true};
  }

  rollbackAdd(agentId) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const prevKey = pool.pendingSwitch?.previousActiveKey || pool.activeKey;
    let restored = false;
    if (prevKey) {
      const bundle = this._readBundle(id, prevKey);
      if (bundle) restored = restoreAgentCredentialBundle(id, bundle, this.home);
    }
    if (!restored) {
      const backup = this._readBundle(id, "__last_backup__");
      if (backup) restored = restoreAgentCredentialBundle(id, backup, this.home);
    }
    pool.pendingSwitch = null;
    this._saveState(state);
    return {ok: restored, pool: this.reconcileAgent(id)};
  }

  /** 从最近一次自动备份（__last_backup__）恢复凭据，即使 pendingSwitch 已过期也可一键救回。 */
  restoreLastBackup(agentId) {
    const id = String(agentId || "").trim().toLowerCase();
    const backup = this._readBundle(id, "__last_backup__");
    if (!backup) {
      throw new Error("未找到可恢复的凭据备份");
    }
    const ok = restoreAgentCredentialBundle(id, backup, this.home);
    if (!ok) throw new Error("恢复备份凭据失败");
    const state = this._loadState();
    if (state.agents[id]) {
      state.agents[id].pendingSwitch = null;
      this._saveState(state);
    }
    return {ok: true, pool: this.reconcileAgent(id)};
  }

  switchAccount(agentId, targetKey) {
    const id = String(agentId || "").trim().toLowerCase();
    this.reconcileAgent(id);
    const state = this._loadState();
    const pool = state.agents[id];
    const key = String(targetKey || "").trim();
    const target = pool.accounts[key];
    if (!target) {
      throw new Error(`账号槽位不存在: ${key}`);
    }
    if (target.disabled) {
      throw new Error(`账号 ${target.alias || key} 已禁用，请先启用后再切换`);
    }
    const bundle = this._readBundle(id, key);
    if (!bundle || target.needsReauth) {
      throw new Error(`账号 ${target.alias || key} 凭据已失效或需重新登录`);
    }
    const liveBefore = inspectLiveAgentCredential(id, this.home);
    if (liveBefore.exists && liveBefore.bundle) {
      this._saveBundle(id, "__last_backup__", liveBefore.bundle);
    }
    const restored = restoreCredentials(id, bundle, this.home, [this.poolPath, this.poolBackupPath], () => {
      const liveAfter = inspectLiveAgentCredential(id, this.home);
      const identityMatches = target.email && liveAfter.email
        ? target.email.toLowerCase() === liveAfter.email.toLowerCase()
        : target.credHash === liveAfter.credHash || target.rtHash === liveAfter.rtHash;
      if (!liveAfter.exists || !identityMatches) {
        throw new Error("防串号校验失败：恢复的凭据与目标账号不一致");
      }
      const nowIso = new Date().toISOString();
      pool.activeKey = key;
      pool.pendingSwitch = null;
      target.lastActiveAt = nowIso;
      target.lastSwitchAt = nowIso;
      target.credHash = liveAfter.credHash;
      target.rtHash = liveAfter.rtHash;
      target.tokenExpiresAt = liveAfter.tokenExpiresAt ?? target.tokenExpiresAt ?? null;
      this._saveState(state);
      return {ok: true, activeKey: key, pool: this._describePool(id, pool, liveAfter, 0)};
    });
    if (!restored) throw new Error("目标账号缺少主凭据文件");
    return restored;
  }

  /** 智能轮换至池内下一个启用、有效且拥有保险库凭据的账号槽位。 */
  switchToNextAvailable(agentId, {excludeKey = null} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const reconciled = this.reconcileAgent(id);
    const skip = cleanAccountText(excludeKey) || cleanAccountText(reconciled.activeKey);
    const candidates = reconciled.accounts.filter(acc =>
      acc.key !== skip && !acc.disabled && !acc.needsReauth && acc.hasSavedBundle,
    );
    if (!candidates.length) {
      throw new Error("没有可轮换的其他可用账号，请先新增或启用其他账号");
    }
    // 优先选择 5 小时配额消耗更低的账号，其次按优先级与最近未使用排序
    candidates.sort((a, b) => {
      const aPct = typeof a.quota?.fiveHourUsedPercent === "number" ? a.quota.fiveHourUsedPercent : -1;
      const bPct = typeof b.quota?.fiveHourUsedPercent === "number" ? b.quota.fiveHourUsedPercent : -1;
      if (aPct >= 0 && bPct >= 0 && aPct !== bPct) return aPct - bPct;
      if ((b.priority || 0) !== (a.priority || 0)) return (b.priority || 0) - (a.priority || 0);
      return String(a.lastActiveAt || "").localeCompare(String(b.lastActiveAt || ""));
    });
    return this.switchAccount(id, candidates[0].key);
  }

  updateAccount(agentId, key, {alias, note, disabled, priority} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const acc = pool?.accounts?.[key];
    if (!acc) throw new Error(`账号不存在: ${key}`);
    if (alias !== undefined) acc.alias = cleanAccountText(alias) || cleanAccountText(acc.email) || key;
    if (note !== undefined) acc.note = cleanAccountText(note);
    if (disabled !== undefined) acc.disabled = Boolean(disabled);
    if (priority !== undefined && Number.isFinite(Number(priority))) acc.priority = Math.trunc(Number(priority));
    pool.accounts[key] = this._sanitizeSlot(id, key, acc);
    this._saveState(state);
    return this.reconcileAgent(id);
  }

  /** 导出完整账号池备份（含全部元数据与保险库凭据包），便于跨设备迁移或重装恢复。 */
  exportPoolBackup(agentId = null) {
    const targets = agentId ? [String(agentId).trim().toLowerCase()] : [...SUPPORTED_POOL_AGENTS];
    for (const ag of targets) {
      if (!SUPPORTED_POOL_AGENTS.includes(ag)) throw new Error(`不支持的账号池 Agent：${ag}`);
      this.reconcileAgent(ag);
    }
    const state = this._loadState();
    const agentsOut = {};
    let totalSlots = 0;
    for (const ag of targets) {
      const pool = state.agents[ag] || {activeKey: null, accounts: {}};
      const slots = [];
      for (const [k, rawAcc] of Object.entries(pool.accounts || {})) {
        const bundle = this._readBundle(ag, k);
        if (!bundle) continue;
        const acc = this._sanitizeSlot(ag, k, rawAcc);
        slots.push({
          key: acc.key,
          email: acc.email,
          alias: acc.alias,
          note: acc.note,
          tier: acc.tier,
          authMode: acc.authMode,
          priority: acc.priority,
          disabled: acc.disabled,
          addedAt: acc.addedAt,
          lastActiveAt: acc.lastActiveAt,
          bundle,
        });
        totalSlots++;
      }
      agentsOut[ag] = {activeKey: pool.activeKey || null, slots};
    }
    return {
      schema: "solbraid.accounts.backup.v1",
      exportedAt: new Date().toISOString(),
      totalSlots,
      agents: agentsOut,
    };
  }

  /**
   * 导入账号凭据：
   * 1. 支持完整 `solbraid.accounts.backup.v1` 多账号池备份恢复；
   * 2. 支持直接粘贴单个 Agent 原始凭据 JSON（Antigravity oauth token / Claude .credentials.json / Codex auth.json）或 OpenAI/Anthropic API Key 一键入池！
   */
  importPoolBackup(rawInput, {agentId = null, alias = "", note = "", overwrite = true, activate = false} = {}) {
    const rawStr = typeof rawInput === "string" ? rawInput.trim() : "";
    let parsed = rawInput && typeof rawInput === "object" ? rawInput : null;
    if (!parsed && rawStr) {
      try {
        parsed = JSON.parse(rawStr);
      } catch {
        // 允许 Codex 直接导入纯文本 OpenAI API Key
        const targetAg = cleanAccountText(agentId).toLowerCase();
        if (targetAg === "codex" && /^sk-[A-Za-z0-9._-]{12,}$/.test(rawStr)) {
          parsed = {OPENAI_API_KEY: rawStr};
        } else {
          throw new Error("凭据内容不是有效的 JSON 格式");
        }
      }
    }
    if (!parsed || typeof parsed !== "object") throw new Error("无效的凭据备份内容");

    const state = this._loadState();
    let imported = 0;
    let lastImportedAgent = null;
    let lastImportedKey = null;

    if (parsed.schema === "solbraid.accounts.backup.v1" && parsed.agents && typeof parsed.agents === "object") {
      const targetFilter = cleanAccountText(agentId).toLowerCase();
      for (const [ag, agData] of Object.entries(parsed.agents)) {
        if (!SUPPORTED_POOL_AGENTS.includes(ag)) continue;
        if (targetFilter && ag !== targetFilter) continue;
        const pool = state.agents[ag];
        const slots = Array.isArray(agData?.slots) ? agData.slots : [];
        for (const item of slots) {
          const slotKey = cleanAccountText(item?.key || item?.email).toLowerCase();
          const bundleFiles = item?.bundle?.files && typeof item.bundle.files === "object" ? item.bundle.files : null;
          if (!slotKey || !bundleFiles || Object.keys(bundleFiles).length === 0) continue;
          if (!overwrite && pool.accounts[slotKey]) continue;
          const existing = pool.accounts[slotKey] || {};
          const canonical = Object.keys(bundleFiles).sort().map(k => `${k}:${String(bundleFiles[k]).trim()}`).join("\n---\n");
          const credHash = sha256Hex(canonical);
          let derivedRtSeed = "";
          let derivedExpiry = null;
          let derivedTier = null;
          for (const rawFile of Object.values(bundleFiles)) {
            if (typeof rawFile !== "string" || !rawFile.trim()) continue;
            try {
              const pf = JSON.parse(rawFile);
              if (ag === "antigravity") {
                const tok = pf?.token && typeof pf.token === "object" ? pf.token : pf;
                derivedRtSeed = derivedRtSeed || cleanAccountText(tok?.refresh_token || pf?.refresh_token || tok?.refreshToken || pf?.refreshToken);
                const exp = parseExpiryMs(tok?.expiry ?? tok?.expiry_date ?? tok?.expires_at ?? pf?.expiry);
                if (exp && (!derivedExpiry || exp > derivedExpiry)) derivedExpiry = exp;
                derivedTier = derivedTier || extractAntigravityTier(pf);
              } else if (ag === "claude") {
                const oauth = pf?.claudeAiOauth || pf;
                derivedRtSeed = derivedRtSeed || cleanAccountText(oauth?.refreshToken || oauth?.accessToken || pf?.apiKey);
                const exp = parseExpiryMs(oauth?.expiresAt ?? oauth?.expires_at ?? oauth?.expiry);
                if (exp && (!derivedExpiry || exp > derivedExpiry)) derivedExpiry = exp;
                derivedTier = derivedTier || normalizeAccountTier("claude", oauth?.subscriptionType || oauth?.rateLimitTier, {rateLimitTier: oauth?.rateLimitTier});
              } else if (ag === "codex") {
                const tokens = pf?.tokens || {};
                derivedRtSeed = derivedRtSeed || cleanAccountText(tokens.refresh_token || tokens.account_id || tokens.access_token || pf?.OPENAI_API_KEY);
                const jwt = decodeJwtPayload(tokens.id_token || tokens.access_token || "");
                if (jwt) {
                  derivedTier = derivedTier || normalizeAccountTier("codex", jwt["https://api.openai.com/auth"]?.chatgpt_plan_type);
                  const exp = parseExpiryMs(jwt.exp);
                  if (exp && (!derivedExpiry || exp > derivedExpiry)) derivedExpiry = exp;
                }
              }
            } catch {}
          }
          const rtHash = cleanNullableText(item.rtHash) || (derivedRtSeed ? sha256Hex(`${ag}:rt:${derivedRtSeed}`) : (existing.rtHash || credHash));
          pool.accounts[slotKey] = this._sanitizeSlot(ag, slotKey, {
            ...existing,
            key: slotKey,
            agentId: ag,
            email: cleanNullableText(item.email)?.toLowerCase() || cleanNullableText(existing.email)?.toLowerCase() || null,
            alias: cleanAccountText(item.alias) || cleanAccountText(existing.alias) || slotKey,
            note: cleanAccountText(item.note) || cleanAccountText(existing.note),
            tier: normalizeAccountTier(ag, item.tier) || derivedTier || cleanNullableText(existing.tier),
            authMode: cleanAccountText(item.authMode) || "oauth",
            priority: Number.isFinite(Number(item.priority)) ? Math.trunc(Number(item.priority)) : (existing.priority || 0),
            disabled: Boolean(item.disabled),
            needsReauth: false,
            credHash,
            rtHash,
            tokenExpiresAt: parseExpiryMs(item.tokenExpiresAt) ?? derivedExpiry ?? existing.tokenExpiresAt ?? null,
            addedAt: cleanAccountText(item.addedAt) || existing.addedAt || new Date().toISOString(),
            lastActiveAt: cleanAccountText(item.lastActiveAt) || new Date().toISOString(),
          });
          this._saveBundle(ag, slotKey, {files: bundleFiles});
          imported++;
          lastImportedAgent = ag;
          lastImportedKey = slotKey;
        }
      }
      if (imported === 0) throw new Error("备份中未包含可导入的有效凭据槽位");
      this._saveState(state);
      const pools = {};
      for (const ag of SUPPORTED_POOL_AGENTS) pools[ag] = this.reconcileAgent(ag);
      return {ok: true, imported, pools};
    }

    // 单个原始凭据 JSON 直接导入为独立账号槽位
    const targetAg = cleanAccountText(agentId).toLowerCase();
    if (!SUPPORTED_POOL_AGENTS.includes(targetAg)) {
      throw new Error("导入单个原始凭据时请指定目标 Agent（antigravity / claude / codex）");
    }
    let fileKey = "";
    let email = "";
    let tier = null;
    let authMode = "oauth";
    let rtSeed = "";
    let tokenExpiresAt = null;
    const rawJson = JSON.stringify(parsed, null, 2) + "\n";

    if (targetAg === "antigravity") {
      const tokObj = parsed.token && typeof parsed.token === "object"
        ? parsed.token
        : (typeof parsed.token === "string" && parsed.token.trim().startsWith("{") ? (() => { try { return JSON.parse(parsed.token); } catch { return parsed; } })() : parsed);
      const rt = cleanAccountText(tokObj?.refresh_token || parsed?.refresh_token || tokObj?.access_token || parsed?.access_token);
      if (!rt) throw new Error("未在 Antigravity 凭据 JSON 中找到有效的 refresh_token 或 access_token");
      fileKey = parsed.auth_method || parsed.token ? "agy_cli_oauth" : "agy_oauth_creds";
      authMode = cleanAccountText(parsed.auth_method || parsed.authMethod) || "oauth-personal";
      const idJwt = decodeJwtPayload(tokObj?.id_token || parsed?.id_token || "");
      email = cleanAccountText(parsed.id_token_email || parsed.email || parsed.account_email || idJwt?.email).toLowerCase();
      tier = cleanNullableText(parsed.tier || parsed.planName);
      rtSeed = rt;
      tokenExpiresAt = parseExpiryMs(tokObj?.expiry ?? tokObj?.expiry_date ?? parsed?.expiry);
    } else if (targetAg === "claude") {
      const oauth = parsed.claudeAiOauth || parsed;
      const tok = cleanAccountText(oauth?.refreshToken || oauth?.accessToken);
      if (!tok) throw new Error("未在 Claude 凭据 JSON 中找到有效的 accessToken 或 refreshToken");
      fileKey = "claude_credentials";
      authMode = "claude.ai";
      email = cleanAccountText(oauth.email || parsed.email).toLowerCase();
      tier = cleanNullableText(oauth.subscriptionType || oauth.rateLimitTier);
      rtSeed = tok;
      tokenExpiresAt = parseExpiryMs(oauth.expiresAt ?? oauth.expires_at);
    } else if (targetAg === "codex") {
      const tokens = parsed.tokens || {};
      if (tokens.refresh_token || tokens.access_token || tokens.id_token) {
        fileKey = "codex_auth";
        authMode = "chatgpt";
        rtSeed = cleanAccountText(tokens.refresh_token || tokens.account_id || tokens.access_token);
        const jwt = decodeJwtPayload(tokens.id_token || tokens.access_token || "");
        if (jwt) {
          email = cleanAccountText(jwt.email || jwt["https://api.openai.com/profile"]?.email).toLowerCase();
          tier = cleanNullableText(jwt["https://api.openai.com/auth"]?.chatgpt_plan_type);
          tokenExpiresAt = parseExpiryMs(jwt.exp);
        }
      } else if (cleanAccountText(parsed.OPENAI_API_KEY)) {
        fileKey = "codex_auth";
        authMode = "apiKey";
        rtSeed = cleanAccountText(parsed.OPENAI_API_KEY);
      } else {
        throw new Error("未在 Codex 凭据中找到有效的 tokens 或 OPENAI_API_KEY");
      }
    }

    const bundle = {files: {[fileKey]: rawJson}};
    const credHash = sha256Hex(`${fileKey}:${rawJson.trim()}`);
    const rtHash = rtSeed ? sha256Hex(`${targetAg}:rt:${rtSeed}`) : credHash;
    const slotKey = (email || `${targetAg}-${rtHash.slice(0, 8)}`).toLowerCase();
    const pool = state.agents[targetAg];
    const existing = pool.accounts[slotKey] || {};
    pool.accounts[slotKey] = this._sanitizeSlot(targetAg, slotKey, {
      ...existing,
      key: slotKey,
      agentId: targetAg,
      email: email || cleanNullableText(existing.email),
      alias: cleanAccountText(alias) || cleanAccountText(existing.alias) || email || slotKey,
      note: cleanAccountText(note) || cleanAccountText(existing.note),
      tier: tier || cleanNullableText(existing.tier),
      authMode,
      credHash,
      rtHash,
      tokenExpiresAt,
      disabled: false,
      needsReauth: false,
      addedAt: existing.addedAt || new Date().toISOString(),
      lastActiveAt: new Date().toISOString(),
    });
    this._saveBundle(targetAg, slotKey, bundle);
    this._saveState(state);
    imported = 1;
    lastImportedAgent = targetAg;
    lastImportedKey = slotKey;
    if (activate) {
      return {...this.switchAccount(targetAg, slotKey), imported: 1};
    }
    return {ok: true, imported, key: lastImportedKey, agentId: lastImportedAgent, pool: this.reconcileAgent(targetAg)};
  }

  removeAccount(agentId, key) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    let shouldClearLive = false;
    if (pool?.accounts?.[key]) {
      const removed = pool.accounts[key];
      const wasActive = pool.activeKey === key;
      delete pool.accounts[key];
      const p = this._bundlePath(id, key);
      if (fs.existsSync(p)) {
        try { fs.unlinkSync(p); } catch {}
      }
      if (wasActive) {
        pool.activeKey = null;
        shouldClearLive = true;
      } else {
        const live = inspectLiveAgentCredential(id, this.home);
        if (live.exists && (
          (removed.rtHash && live.rtHash && removed.rtHash === live.rtHash) ||
          (removed.credHash && live.credHash && removed.credHash === live.credHash) ||
          (removed.email && live.email && removed.email.toLowerCase() === live.email.toLowerCase())
        )) {
          shouldClearLive = true;
        }
      }
      this._saveState(state);
    }
    if (shouldClearLive) {
      clearLiveAgentCredential(id, this.home);
    }
    return this.reconcileAgent(id);
  }

  saveQuotaSnapshot(agentId, quotaSnapshot, accountKey = null, {expectedCredHash = null} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    if (!pool) return null;
    const key = accountKey || pool.activeKey;
    if (key && pool.accounts[key]) {
      const acc = pool.accounts[key];
      // 若并发切换导致该槽位或当前活跃凭据已变更，拒绝将旧账号配额写入新账号槽位
      if (expectedCredHash && acc.credHash && acc.credHash !== expectedCredHash) {
        return null;
      }
      const normalizedTier = normalizeAccountTier(id, quotaSnapshot?.tier)
        || (id === "antigravity" ? extractAntigravityTier(quotaSnapshot) : null);
      const stamped = quotaSnapshot && typeof quotaSnapshot === "object"
        ? {
            ...quotaSnapshot,
            tier: normalizedTier || cleanNullableText(acc.tier) || null,
            accountKey: key,
            email: acc.email || quotaSnapshot.email || null,
            credHash: acc.credHash || expectedCredHash || quotaSnapshot.credHash || null,
          }
        : quotaSnapshot;
      acc.quota = stamped;
      if (normalizedTier) {
        acc.tier = normalizedTier;
      }
      this._saveState(state);
      return stamped;
    }
    return quotaSnapshot;
  }

  updateAccountTier(agentId, rawTier, accountKey = null, {expectedCredHash = null} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const normalizedTier = normalizeAccountTier(id, rawTier);
    if (!normalizedTier) return {changed: false, tier: null};
    const state = this._loadState();
    const pool = state.agents[id];
    if (!pool) return {changed: false, tier: null};
    const key = accountKey || pool.activeKey;
    if (!key || !pool.accounts[key]) return {changed: false, tier: null};
    const acc = pool.accounts[key];
    if (expectedCredHash && acc.credHash && acc.credHash !== expectedCredHash) {
      return {changed: false, tier: null};
    }
    const changed = acc.tier !== normalizedTier;
    acc.tier = normalizedTier;
    if (acc.quota && typeof acc.quota === "object" && acc.quota.tier !== normalizedTier) {
      acc.quota = {...acc.quota, tier: normalizedTier};
    }
    if (changed) this._saveState(state);
    return {changed, key, tier: normalizedTier};
  }
}

export function isQuotaSnapshotValidForAccount(quota, {accountKey = "", credHash = "", email = "", requireCredMatch = false} = {}) {
  if (!quota || typeof quota !== "object") return false;
  const qKey = String(quota.accountKey || "").trim().toLowerCase();
  const wantKey = String(accountKey || "").trim().toLowerCase();
  if (qKey && wantKey && qKey !== wantKey) return false;
  const qHash = String(quota.credHash || "").trim();
  const wantHash = String(credHash || "").trim();
  if (requireCredMatch && wantHash && qHash !== wantHash) return false;
  if (qHash && wantHash && qHash !== wantHash) return false;
  const qEmail = String(quota.email || "").trim().toLowerCase();
  const wantEmail = String(email || "").trim().toLowerCase();
  if (qEmail && wantEmail && qEmail !== wantEmail) return false;
  return true;
}

function normalizeAgyResetTime(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.startsWith("1970-01-01")) return null;
  const ms = Date.parse(trimmed);
  if (Number.isFinite(ms) && ms <= 0) return null;
  return trimmed;
}

export function parseAntigravityUsageJson(raw) {
  const parsed = typeof raw === "string" ? JSON.parse(raw.trim() || "{}") : raw;
  if (!parsed || typeof parsed !== "object") return null;
  const windows = [];

  // 1) 官方 agy 1.5.22+ 结构：command.data.groups[].buckets[]
  const groups = Array.isArray(parsed?.command?.data?.groups) ? parsed.command.data.groups : [];
  for (const grp of groups) {
    const grpName = typeof grp?.name === "string" ? grp.name.trim() : "";
    const buckets = Array.isArray(grp?.buckets) ? grp.buckets : [];
    for (const b of buckets) {
      const remRaw = typeof b?.remaining_fraction === "number"
        ? b.remaining_fraction
        : typeof b?.remainingFraction === "number"
          ? b.remainingFraction
          : null;
      if (remRaw === null || !Number.isFinite(remRaw)) continue;
      const rem = Math.max(0, Math.min(1, remRaw));
      const usedPrecise = Number(((1 - rem) * 100).toFixed(1));
      const usedPercent = Math.round(usedPrecise);
      const winRaw = String(b?.window || "").trim().toLowerCase();
      const winType = winRaw === "5h" ? "5h" : (winRaw === "weekly" || winRaw === "7d" ? "weekly" : winRaw);
      const winShort = winType === "5h" ? "5h" : winType === "weekly" ? "7d" : (b?.name || b?.id || "");
      const label = grpName ? `${grpName} · ${winShort}` : (b?.name || b?.id || "Quota");
      windows.push({
        id: String(b?.id || label),
        group: grpName || null,
        window: winType || null,
        label,
        description: typeof b?.description === "string" && b.description.trim() ? b.description.trim() : null,
        remainingFraction: rem,
        usedPercent,
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(b?.reset_time || b?.resetTime),
      });
    }
  }

  // 2) 兼容旧版 / LS 形态：parsed.models[]
  if (!windows.length && Array.isArray(parsed.models)) {
    for (const m of parsed.models) {
      const rem = typeof m?.remainingFraction === "number"
        ? m.remainingFraction
        : typeof m?.remainingPercent === "number"
          ? m.remainingPercent / 100
          : 1;
      const clamped = Math.max(0, Math.min(1, rem));
      const usedPrecise = Number(((1 - clamped) * 100).toFixed(1));
      windows.push({
        id: m?.model || m?.id || "default",
        group: null,
        window: "5h",
        label: m?.label || m?.displayName || m?.model || "Model",
        description: null,
        remainingFraction: clamped,
        usedPercent: Math.round(usedPrecise),
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(m?.resetTime || m?.reset_time),
      });
    }
  }

  // 3) 兜底解析 TSV 文本（parsed.response）
  if (!windows.length && typeof parsed.response === "string" && parsed.response.includes("\t")) {
    for (const line of parsed.response.split(/\r?\n/)) {
      const cols = line.split("\t").map((c) => c.trim());
      if (cols.length < 3) continue;
      const pctMatch = cols[2].match(/^(\d+(?:\.\d+)?)%$/);
      if (!pctMatch) continue;
      const rem = Math.max(0, Math.min(1, Number(pctMatch[1]) / 100));
      const usedPrecise = Number(((1 - rem) * 100).toFixed(1));
      const isWeekly = /weekly|7d/i.test(cols[1]);
      const is5h = /five\s*hour|5h/i.test(cols[1]);
      const winType = is5h ? "5h" : isWeekly ? "weekly" : "";
      const winShort = is5h ? "5h" : isWeekly ? "7d" : cols[1];
      windows.push({
        id: `${cols[0]}:${winShort}`,
        group: cols[0] || null,
        window: winType || null,
        label: cols[0] ? `${cols[0]} · ${winShort}` : cols[1],
        description: null,
        remainingFraction: rem,
        usedPercent: Math.round(usedPrecise),
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(cols[3] || null),
      });
    }
  }

  if (!windows.length) return null;

  const summarize = (subset) => {
    if (!subset.length) return {usedPercent: null, resetAt: null};
    let worstRem = 1;
    let earliestReset = null;
    let earliestMs = Infinity;
    for (const w of subset) {
      if (w.remainingFraction < worstRem) worstRem = w.remainingFraction;
      if (w.resetTime) {
        const ms = Date.parse(w.resetTime);
        if (Number.isFinite(ms) && ms > 0 && ms < earliestMs) {
          earliestMs = ms;
          earliestReset = w.resetTime;
        }
      }
    }
    return {usedPercent: Math.round((1 - worstRem) * 100), resetAt: earliestReset};
  };

  const fiveHourBuckets = windows.filter((w) => w.window === "5h");
  const weeklyBuckets = windows.filter((w) => w.window === "weekly");
  const fiveSum = summarize(fiveHourBuckets.length ? fiveHourBuckets : windows);
  const weekSum = summarize(weeklyBuckets);

  const rawPlan = parsed?.command?.data?.plan_status || parsed?.command?.data?.planStatus || parsed?.planStatus || parsed?.plan_status || parsed?.credits || parsed?.command?.data?.credits || null;
  const pickCredit = (obj, ...keys) => {
    if (!obj || typeof obj !== "object") return null;
    for (const k of keys) {
      const v = obj[k];
      if (typeof v === "number" && Number.isFinite(v)) return v;
      if (typeof v === "string" && v.trim() && Number.isFinite(Number(v))) return Number(v);
    }
    return null;
  };
  const promptCredits = pickCredit(rawPlan, "available_prompt_credits", "availablePromptCredits", "prompt_credits", "promptCredits");
  const flowCredits = pickCredit(rawPlan, "available_flow_credits", "availableFlowCredits", "flow_credits", "flowCredits");
  const flexCredits = pickCredit(rawPlan, "available_flex_credits", "availableFlexCredits", "flex_credits", "flexCredits");
  const usedPromptCredits = pickCredit(rawPlan, "used_prompt_credits", "usedPromptCredits");
  const usedFlowCredits = pickCredit(rawPlan, "used_flow_credits", "usedFlowCredits");
  const usedFlexCredits = pickCredit(rawPlan, "used_flex_credits", "usedFlexCredits");
  const topUpStatus = typeof (rawPlan?.top_up_status ?? rawPlan?.topUpStatus) === "string"
    ? String(rawPlan.top_up_status ?? rawPlan.topUpStatus).trim() || null
    : null;
  const hasG1Credits = promptCredits !== null || flowCredits !== null || flexCredits !== null;

  return {
    source: "agy-cli-live",
    updatedAt: new Date().toISOString(),
    tier: extractAntigravityTier(parsed),
    description: typeof parsed?.command?.data?.description === "string" ? parsed.command.data.description : null,
    fiveHourUsedPercent: fiveSum.usedPercent,
    fiveHourResetAt: fiveSum.resetAt,
    weeklyUsedPercent: weekSum.usedPercent,
    weeklyResetAt: weekSum.resetAt,
    windows,
    g1Credits: hasG1Credits ? {
      availablePromptCredits: promptCredits,
      availableFlowCredits: flowCredits,
      availableFlexCredits: flexCredits,
      usedPromptCredits,
      usedFlowCredits,
      usedFlexCredits,
      topUpStatus,
    } : null,
  };
}

export function fetchAntigravityLiveQuota({agyBin = "agy", env = process.env, timeoutMs = 10000} = {}) {
  try {
    const raw = execFileSync(agyBin, ["usage", "--json"], {
      env: {...env, GODEBUG: "http2client=0"},
      timeout: timeoutMs,
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
    });
    return parseAntigravityUsageJson(raw);
  } catch {
    return null;
  }
}

export async function fetchAntigravityLiveQuotaAsync({agyBin = "agy", env = process.env, timeoutMs = 20000} = {}) {
  try {
    const {stdout} = await execFileAsync(agyBin, ["usage", "--json"], {
      env: {...env, GODEBUG: "http2client=0"},
      timeout: timeoutMs,
      maxBuffer: 256 * 1024,
      encoding: "utf8",
    });
    return parseAntigravityUsageJson(stdout);
  } catch {
    return null;
  }
}

export function normalizeRateLimitWindow(raw, source = "live") {
  if (!raw || typeof raw !== "object") return null;
  const primary = raw.primary || raw.five_hour || raw.fiveHour || raw;
  const secondary = raw.secondary || raw.weekly || raw.seven_day || null;
  const toPct = (w) => {
    if (!w || typeof w !== "object") return null;
    if (typeof w.used_percent === "number") return Math.round(w.used_percent);
    if (typeof w.usedPercent === "number") return Math.round(w.usedPercent);
    if (typeof w.remaining_fraction === "number") return Math.round((1 - w.remaining_fraction) * 100);
    if (typeof w.remainingFraction === "number") return Math.round((1 - w.remainingFraction) * 100);
    return null;
  };
  return {
    source,
    updatedAt: new Date().toISOString(),
    fiveHourUsedPercent: toPct(primary),
    fiveHourResetAt: primary?.resetsAt ?? primary?.resets_at ?? primary?.resetAt ?? primary?.reset_time ?? null,
    weeklyUsedPercent: toPct(secondary),
    weeklyResetAt: secondary?.resetsAt ?? secondary?.resets_at ?? secondary?.resetAt ?? secondary?.reset_time ?? null,
  };
}
