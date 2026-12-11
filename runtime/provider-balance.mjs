// Zero-config vendor & custom relay (Sub2API / New-API / One-API / OpenAI credit_grants)
// balance prober + safe custom JSONPath/math formula evaluator.

import fs from "node:fs";
import path from "node:path";

const PROBE_CACHE_FILE = path.join(process.env.HOME || "/home/agent", ".galiais", "balance-probes.json");
const PROBE_TTL_MS = 24 * 60 * 60 * 1000;
const RESULT_CACHE_MS = 60 * 1000;

let probeCache = null;
const resultCache = new Map(); // providerId -> {at, data}

function loadProbeCache() {
  if (probeCache) return probeCache;
  try {
    const raw = JSON.parse(fs.readFileSync(PROBE_CACHE_FILE, "utf8"));
    probeCache = raw && typeof raw === "object" ? raw : {};
  } catch {
    probeCache = {};
  }
  return probeCache;
}

function saveProbeCache() {
  if (!probeCache) return;
  try {
    fs.mkdirSync(path.dirname(PROBE_CACHE_FILE), {recursive: true, mode: 0o700});
    fs.writeFileSync(PROBE_CACHE_FILE, JSON.stringify(probeCache), {mode: 0o600});
  } catch {}
}

/** Extract a dot/bracket JSON path (e.g. "data.quota", "balance_infos[0].total_balance") safely. */
export function extractJsonPath(obj, rawPath) {
  const pathStr = String(rawPath || "").trim().replace(/^\$\.?/, "");
  if (!pathStr) return undefined;
  const tokens = [];
  const re = /([^.[\]]+)|\[(\d+)\]/g;
  let m;
  while ((m = re.exec(pathStr)) !== null) {
    tokens.push(m[1] !== undefined ? m[1] : Number(m[2]));
  }
  let cur = obj;
  for (const t of tokens) {
    if (cur == null || typeof cur !== "object") return undefined;
    if (t === "__proto__" || t === "constructor" || t === "prototype") return undefined;
    cur = cur[t];
  }
  return cur;
}

/**
 * Safe expression evaluator for custom balance formulas (NO eval/Function).
 * Supports JSON paths ($data.quota, balance_infos[0].total_balance), numbers, +, -, *, /, parentheses.
 */
export function evaluateBalanceFormula(obj, expr) {
  const src = String(expr || "").trim();
  if (!src) return null;
  // Fast path: plain JSONPath without arithmetic operators
  if (!/[+\-*/()]/.test(src)) {
    const direct = extractJsonPath(obj, src);
    const n = Number(direct);
    return Number.isFinite(n) ? n : null;
  }
  // Tokenize numbers, paths, operators, parens
  const tokens = [];
  let i = 0;
  while (i < src.length) {
    const ch = src[i];
    if (/\s/.test(ch)) { i++; continue; }
    if ("+-*/()".includes(ch)) { tokens.push({t: "op", v: ch}); i++; continue; }
    if (/[0-9.]/.test(ch)) {
      let j = i;
      while (j < src.length && /[0-9.]/.test(src[j])) j++;
      const num = Number(src.slice(i, j));
      if (!Number.isFinite(num)) return null;
      tokens.push({t: "num", v: num});
      i = j;
      continue;
    }
    if (/[$a-zA-Z_]/.test(ch)) {
      let j = i;
      while (j < src.length && /[$a-zA-Z0-9_.\[\]]/.test(src[j])) j++;
      const rawVal = extractJsonPath(obj, src.slice(i, j));
      const num = Number(rawVal);
      if (!Number.isFinite(num)) return null;
      tokens.push({t: "num", v: num});
      i = j;
      continue;
    }
    return null;
  }
  let pos = 0;
  const peek = () => tokens[pos];
  const take = () => tokens[pos++];
  function parseExpr() {
    let left = parseTerm();
    if (left === null) return null;
    while (peek()?.t === "op" && (peek().v === "+" || peek().v === "-")) {
      const op = take().v;
      const right = parseTerm();
      if (right === null) return null;
      left = op === "+" ? left + right : left - right;
    }
    return left;
  }
  function parseTerm() {
    let left = parseFactor();
    if (left === null) return null;
    while (peek()?.t === "op" && (peek().v === "*" || peek().v === "/")) {
      const op = take().v;
      const right = parseFactor();
      if (right === null) return null;
      if (op === "/") {
        if (right === 0) return null;
        left = left / right;
      } else {
        left = left * right;
      }
    }
    return left;
  }
  function parseFactor() {
    const tk = peek();
    if (!tk) return null;
    if (tk.t === "op" && (tk.v === "+" || tk.v === "-")) {
      take();
      const v = parseFactor();
      return v === null ? null : (tk.v === "-" ? -v : v);
    }
    if (tk.t === "op" && tk.v === "(") {
      take();
      const v = parseExpr();
      if (v === null || peek()?.t !== "op" || peek()?.v !== ")") return null;
      take();
      return v;
    }
    if (tk.t === "num") { take(); return tk.v; }
    return null;
  }
  const result = parseExpr();
  if (result === null || pos !== tokens.length || !Number.isFinite(result)) return null;
  return result;
}

function formatMoney(amount, currency = "USD") {
  const c = String(currency || "USD").toUpperCase();
  const num = Number(amount);
  if (!Number.isFinite(num)) return "";
  const formatted = Math.abs(num) >= 100 ? num.toFixed(1) : num.toFixed(2);
  if (c === "CNY" || c === "RMB" || c === "¥") return `¥${formatted}`;
  if (c === "USD" || c === "$") return `$${formatted}`;
  return `${formatted} ${currency}`;
}

/** Compute exact origin (scheme + lowercase hostname + explicit/default port); null if invalid or contains userinfo. */
export function exactOriginOf(rawUrl) {
  try {
    const input = String(rawUrl || "").trim();
    const authority = /^https?:\/\/([^/?#]+)/i.exec(input)?.[1];
    if (!authority || authority.includes("@") || /[\s\\]/.test(input)) return null;
    const u = new URL(input);
    if (u.protocol !== "http:" && u.protocol !== "https:") return null;
    if (u.username || u.password) return null;
    const host = u.hostname.toLowerCase();
    if (!host || u.port === "0") return null;
    const port = u.port || (u.protocol === "https:" ? "443" : "80");
    return `${u.protocol}//${host}:${port}`;
  } catch {
    return null;
  }
}

/** Strictly verify two HTTP(S) URLs share the exact same origin (protocol + lowercase host + effective port). */
export function isSameExactOrigin(urlA, urlB) {
  const originA = exactOriginOf(urlA);
  const originB = exactOriginOf(urlB);
  return Boolean(originA && originB && originA === originB);
}

/** Select the first enabled API key respecting keyMeta.enabled !== false. */
export function keyMatchesProtocol(meta, protocol) {
  return meta?.enabled !== false && (!meta?.protocol || meta.protocol === protocol);
}

export function selectBalanceApiKey(provider) {
  const rawKeys = Array.isArray(provider?.apiKeys) && provider.apiKeys.length > 0
    ? provider.apiKeys.map(k => String(k || "").trim())
    : (typeof provider?.apiKey === "string" && provider.apiKey.trim() ? [provider.apiKey.trim()] : []);
  if (!rawKeys.some(Boolean)) return {key: "", hasConfiguredKeys: false, allDisabled: false};
  const metaList = Array.isArray(provider?.keyMeta) ? provider.keyMeta : [];
  for (let i = 0; i < rawKeys.length; i++) {
    const meta = metaList[i];
    if (!rawKeys[i] || !keyMatchesProtocol(meta, provider.protocol)) continue;
    return {key: rawKeys[i], hasConfiguredKeys: true, allDisabled: false};
  }
  return {key: "", hasConfiguredKeys: true, allDisabled: true};
}

async function fetchBalanceJson(fetcher, url, headers, method = "GET", timeoutMs = 8000, expectedBaseUrl = "") {
  if (expectedBaseUrl && !isSameExactOrigin(url, expectedBaseUrl)) {
    throw new Error("余额查询目标地址与服务商主地址不同源，已拒绝附带主 API Key");
  }
  const signal = AbortSignal.timeout(timeoutMs);
  const resp = await fetcher(url, {method, headers, signal, redirect: "error"});
  if (!resp || !resp.ok) {
    resp?.body?.cancel?.().catch(() => {});
    return null;
  }
  const ct = String(resp.headers.get("content-type") || "").toLowerCase();
  if (!ct.includes("json")) {
    resp.body?.cancel?.().catch(() => {});
    return null;
  }
  try { return await resp.json(); } catch { return null; }
}

function originOf(baseUrl) {
  const u = new URL(baseUrl);
  return u.origin;
}

function authHeaderFor(provider, key) {
  const h = {...(provider.headers || {})};
  if (key && provider?.authMode !== "none") h["Authorization"] = `Bearer ${key}`;
  return h;
}

/** Built-in vendor balance readers keyed by host (no preset required). */
async function probeBuiltInVendorBalance(provider, key, fetcher) {
  const u = new URL(provider.baseUrl);
  const host = u.hostname.toLowerCase();
  const headers = authHeaderFor(provider, key);

  if (host === "api.deepseek.com") {
    const data = await fetchBalanceJson(fetcher, `${u.origin}/user/balance`, headers, "GET", 8000, provider.baseUrl);
    const infos = Array.isArray(data?.balance_infos) ? data.balance_infos : [];
    const pick = infos.find(b => b.currency === "CNY") || infos[0];
    if (pick && pick.total_balance !== undefined) {
      const amount = Number(pick.total_balance);
      return {ok: true, source: "deepseek", amount, currency: pick.currency || "CNY", display: formatMoney(amount, pick.currency || "CNY")};
    }
  }

  if (host === "api.moonshot.cn" || host === "api.moonshot.ai") {
    const data = await fetchBalanceJson(fetcher, `${u.origin}/v1/users/me/balance`, headers, "GET", 8000, provider.baseUrl);
    const avail = data?.data?.available_balance;
    if (avail !== undefined && Number.isFinite(Number(avail))) {
      const currency = host.endsWith(".cn") ? "CNY" : "USD";
      const amount = Number(avail);
      return {ok: true, source: "moonshot", amount, currency, display: formatMoney(amount, currency)};
    }
  }

  if (host === "openrouter.ai") {
    const data = await fetchBalanceJson(fetcher, `${u.origin}/api/v1/credits`, headers, "GET", 8000, provider.baseUrl);
    const total = Number(data?.data?.total_credits);
    const used = Number(data?.data?.total_usage);
    if (Number.isFinite(total) && Number.isFinite(used)) {
      const amount = Math.max(0, total - used);
      return {ok: true, source: "openrouter", amount, used, total, currency: "USD", display: formatMoney(amount, "USD")};
    }
  }

  if (host === "api.siliconflow.cn" || host === "api.siliconflow.com") {
    const data = await fetchBalanceJson(fetcher, `${u.origin}/v1/user/info`, headers, "GET", 8000, provider.baseUrl);
    const bal = data?.data?.totalBalance ?? data?.data?.balance;
    if (bal !== undefined && Number.isFinite(Number(bal))) {
      const currency = host.endsWith(".cn") ? "CNY" : "USD";
      const amount = Number(bal);
      return {ok: true, source: "siliconflow", amount, currency, display: formatMoney(amount, currency)};
    }
  }

  if (host === "api.stepfun.com" || host === "api.stepfun.ai") {
    const data = await fetchBalanceJson(fetcher, `${u.origin}/v1/users/balance`, headers, "GET", 8000, provider.baseUrl);
    const bal = data?.balance ?? data?.data?.balance;
    if (bal !== undefined && Number.isFinite(Number(bal))) {
      const currency = host.endsWith(".com") ? "CNY" : "USD";
      const amount = Number(bal);
      return {ok: true, source: "stepfun", amount, currency, display: formatMoney(amount, currency)};
    }
  }

  return null;
}

/** Parse New-API / One-API / Sub2API / OpenAI credit_grants payloads cleanly. */
export function parseRelayBalancePayload(kind, data) {
  if (!data || typeof data !== "object") return null;

  if (kind === "sub2api") {
    const d = data.data && typeof data.data === "object" ? data.data : data;
    if (d.unlimited === true || d.is_unlimited === true) {
      return {ok: true, source: "sub2api", unlimited: true, currency: "USD", display: "无限额度"};
    }
    const rem = d.remaining ?? d.balance ?? d.available ?? d.quota_remaining;
    if (rem !== undefined && Number.isFinite(Number(rem))) {
      const amount = Number(rem);
      return {ok: true, source: "sub2api", amount, used: Number(d.used || 0) || undefined, currency: d.currency || "USD", display: formatMoney(amount, d.currency || "USD")};
    }
    if (d.limit !== undefined && d.used !== undefined && Number.isFinite(Number(d.limit))) {
      const amount = Math.max(0, Number(d.limit) - Number(d.used || 0));
      return {ok: true, source: "sub2api", amount, used: Number(d.used || 0), total: Number(d.limit), currency: d.currency || "USD", display: formatMoney(amount, d.currency || "USD")};
    }
    return null;
  }

  if (kind === "newapi") {
    // New-API / One-API /api/usage/token returns {code:true, data:{unlimited_quota, total_available, total_used, ...}}
    const d = data.data && typeof data.data === "object" ? data.data : data;
    if (d.unlimited_quota === true) {
      // If user_quota exists on an unlimited token, show account remaining; otherwise "无限令牌"
      if (d.user_quota !== undefined && Number.isFinite(Number(d.user_quota))) {
        const amount = Number(d.user_quota) / 500000;
        return {ok: true, source: "new-api", amount, unlimited: false, currency: "USD", display: formatMoney(amount, "USD")};
      }
      return {ok: true, source: "new-api", unlimited: true, currency: "USD", display: "无限令牌"};
    }
    if (d.total_available !== undefined && Number.isFinite(Number(d.total_available))) {
      const raw = Number(d.total_available);
      // Standard New-API uses 500,000 quota units = $1; some forks return dollars directly if < 10000 with decimals
      const amount = (raw > 1000 && Number.isInteger(raw)) ? raw / 500000 : raw;
      const usedRaw = Number(d.total_used || 0);
      const used = (usedRaw > 1000 && Number.isInteger(usedRaw)) ? usedRaw / 500000 : usedRaw;
      return {ok: true, source: "new-api", amount, used: Number.isFinite(used) ? used : undefined, currency: "USD", display: formatMoney(amount, "USD")};
    }
    return null;
  }

  if (kind === "openai_billing") {
    if (data.total_available !== undefined && Number.isFinite(Number(data.total_available))) {
      const amount = Number(data.total_available);
      return {ok: true, source: "credit_grants", amount, used: Number(data.total_used || 0) || undefined, currency: "USD", display: formatMoney(amount, "USD")};
    }
    return null;
  }

  return null;
}

const RELAY_PROBES = [
  {kind: "sub2api", path: "/v1/usage"},
  {kind: "newapi", path: "/api/usage/token"},
  {kind: "openai_billing", path: "/v1/dashboard/billing/credit_grants"},
];

async function probeCustomRelayBalance(provider, key, fetcher, force = false) {
  const origin = originOf(provider.baseUrl);
  const cache = loadProbeCache();
  const cached = cache[origin];
  const headers = authHeaderFor(provider, key);

  if (!force && cached && Date.now() - cached.at < PROBE_TTL_MS) {
    if (cached.kind === "none") return null;
    const probe = RELAY_PROBES.find(p => p.kind === cached.kind);
    if (probe) {
      const data = await fetchBalanceJson(fetcher, origin + probe.path, headers, "GET", 8000, provider.baseUrl);
      const parsed = parseRelayBalancePayload(probe.kind, data);
      if (parsed) return parsed;
    }
  }

  for (const probe of RELAY_PROBES) {
    const data = await fetchBalanceJson(fetcher, origin + probe.path, headers, "GET", 6000, provider.baseUrl);
    const parsed = parseRelayBalancePayload(probe.kind, data);
    if (parsed) {
      cache[origin] = {kind: probe.kind, at: Date.now()};
      saveProbeCache();
      return parsed;
    }
  }
  cache[origin] = {kind: "none", at: Date.now()};
  saveProbeCache();
  return null;
}

/** Query balance for a provider (auto vendor/relay detection or custom URL + JSONPath formula). */
export async function queryProviderBalance(provider, fetcher, {force = false} = {}) {
  const cfg = provider.balanceConfig || {};
  const mode = String(cfg.mode || "auto");
  if (mode === "off") return {ok: false, mode: "off", error: "已关闭余额查询"};

  const keyInfo = selectBalanceApiKey(provider);
  const key = keyInfo.key;
  const cacheKey = `${provider.id}:${provider.baseUrl || ""}:${mode}:${cfg.url || ""}:${cfg.jsonPath || ""}:${keyInfo.allDisabled ? "disabled" : (key ? "has" : "none")}`;
  if (!force) {
    const hit = resultCache.get(cacheKey);
    if (hit && Date.now() - hit.at < RESULT_CACHE_MS) return hit.data;
  }

  if (keyInfo.allDisabled) {
    return {ok: false, mode, error: "没有已启用且匹配当前协议的 API Key，无法查询余额"};
  }

  let out = null;

  if (mode === "custom") {
    const customUrl = String(cfg.url || "").trim();
    const formula = String(cfg.jsonPath || "").trim();
    if (!customUrl) return {ok: false, mode: "custom", error: "请填写自定义余额查询地址"};
    if (!exactOriginOf(customUrl)) return {ok: false, mode: "custom", error: "自定义余额查询地址格式无效"};
    if (!isSameExactOrigin(customUrl, provider.baseUrl)) {
      return {ok: false, mode: "custom", error: "自定义余额地址与服务商主地址不同源（协议/主机/端口必须一致），已拒绝发送主 API Key"};
    }
    const method = String(cfg.method || "GET").toUpperCase() === "POST" ? "POST" : "GET";
    const headers = authHeaderFor(provider, key);
    const data = await fetchBalanceJson(fetcher, customUrl, headers, method, 10_000, provider.baseUrl);
    if (!data) return {ok: false, mode: "custom", error: "余额接口未返回有效 JSON"};
    const val = formula ? evaluateBalanceFormula(data, formula) : null;
    if (val === null) return {ok: false, mode: "custom", error: `无法按表达式「${formula || "(空)"}」解析数值`, sample: JSON.stringify(data).slice(0, 240)};
    const currency = cfg.currency || "USD";
    out = {ok: true, mode: "custom", source: "custom", amount: val, currency, display: formatMoney(val, currency), updatedAt: Date.now()};
  } else {
    if (!key) return {ok: false, mode: "auto", error: "未配置 API Key"};
    out = await probeBuiltInVendorBalance(provider, key, fetcher);
    if (!out) out = await probeCustomRelayBalance(provider, key, fetcher, force);
    if (out) {
      out = {...out, mode: "auto", updatedAt: Date.now()};
    } else {
      out = {ok: false, mode: "auto", unsupported: true, error: "未自动识别到余额接口，可在配置中自定义余额 URL 与 JSONPath 表达式"};
    }
  }

  resultCache.set(cacheKey, {at: Date.now(), data: out});
  return out;
}
