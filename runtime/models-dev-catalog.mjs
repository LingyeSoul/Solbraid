// models.dev is the capability catalog: the vendor's own /models list says
// which models it serves today, while models.dev says what each one takes
// (context window, reply limit, input kinds, reasoning). The gateway uses
// it to fill the fields a live list leaves out; live values always win.
//
// A snapshot ships beside this module for offline first runs. The fetched
// catalog is cached under $HOME/.galiais/models-dev/api.json and refreshed
// in the background once it is a day old, as magpie does.
//
// The shipped file is a gzipped snapshot without a ".gz" suffix: Android's
// asset step decompresses such a file and drops the suffix, which left the
// runtime with no snapshot at all. The loader reads gzip by its magic.

import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {fileURLToPath} from "node:url";
import {normalizeInputTypes} from "./model-input-types.mjs";

const DEFAULT_URL = "https://models.dev/api.json";
const SNAPSHOT_VERSION = 1;
const CACHE_TTL_MS = 24 * 60 * 60 * 1000;
const RETRY_MS = 15 * 60 * 1000;
const MAX_CATALOG_BYTES = 64 * 1024 * 1024;
const BUNDLED = fileURLToPath(new URL("./models-dev.bin", import.meta.url));

// Hosts whose models.dev provider entry names no API URL of its own.
const HOST_PROVIDERS = new Map([
  ["api.openai.com", "openai"],
  ["api.anthropic.com", "anthropic"],
  ["generativelanguage.googleapis.com", "google"],
  ["aiplatform.googleapis.com", "google-vertex"],
  ["openrouter.ai", "openrouter"],
  ["opencode.ai", "opencode"],
  ["api.deepseek.com", "deepseek"],
  ["ark.cn-beijing.volces.com", "volcengine"],
  ["ark.cn-shanghai.volces.com", "volcengine"],
  ["api.moonshot.ai", "moonshotai"],
  ["api.moonshot.cn", "moonshotai"],
  ["api.z.ai", "zai"],
  ["open.bigmodel.cn", "zhipuai"],
  ["dashscope.aliyuncs.com", "alibaba"],
  ["dashscope-intl.aliyuncs.com", "alibaba"],
  ["api.x.ai", "xai"],
  ["api.mistral.ai", "mistral"],
  ["api.groq.com", "groq"],
  ["api.cerebras.ai", "cerebras"],
  ["api.together.xyz", "togetherai"],
  ["api.fireworks.ai", "fireworks-ai"],
  ["api.minimax.io", "minimax"],
  ["api.minimaxi.com", "minimax"],
  ["api.minimax.chat", "minimax"],
  ["api.siliconflow.cn", "siliconflow"],
  ["api.siliconflow.com", "siliconflow"],
  ["api.githubcopilot.com", "github-copilot"],
  ["ai-gateway.vercel.sh", "vercel"],
]);

// A relay usually lists the maker's own id; prefer the maker's row over a
// reseller's when the same id appears under several providers.
const MAKER_PATTERNS = [
  [/^(?:gpt(?:-|$)|o[1-9](?:-|$)|chatgpt|codex)/, "openai"],
  [/^claude/, "anthropic"],
  [/^(?:gemini|gemma|imagen|veo|learnlm)/, "google"],
  [/^deepseek/, "deepseek"],
  [/^(?:qwen|qwq)/, "alibaba"],
  [/^(?:glm|zhipu)/, "zai"],
  [/^(?:kimi|moonshot)/, "moonshotai"],
  [/^grok/, "xai"],
  [/^minimax/, "minimax"],
  [/^(?:mistral|codestral|devstral|magistral|pixtral)/, "mistral"],
  [/^llama/, "meta"],
  [/^command/, "cohere"],
  [/^phi-/, "microsoft"],
];

let catalog = null;
let refreshPromise = null;
let lastRefreshAt = 0;

function homeDir() {
  return process.env.HOME || process.env.USERPROFILE || "/home/agent";
}

function currentCachePath() {
  return process.env.SOLBRAID_MODELS_DEV_CACHE || path.join(homeDir(), ".galiais", "models-dev", "api.json");
}

function fetchedUrl() {
  return process.env.SOLBRAID_MODELS_DEV_URL || DEFAULT_URL;
}

function readSnapshot(file) {
  const bytes = fs.readFileSync(file);
  const json = bytes[0] === 0x1f && bytes[1] === 0x8b ? zlib.gunzipSync(bytes) : bytes;
  return JSON.parse(json.toString("utf8"));
}

function validSnapshot(snapshot) {
  return snapshot && snapshot.formatVersion === SNAPSHOT_VERSION &&
    snapshot.providers && typeof snapshot.providers === "object" && !Array.isArray(snapshot.providers);
}

function positiveNumber(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : undefined;
}

// A relay puts its channel in brackets around the model id: "[CM]deepseek-
// v4.1-flash-1017", "[WB] deepseek-v4.1-flash", "deepseek-v4.1-flash (WB)".
// The channel is not the model's, so look through it as magpie's untagged
// does. A bracket written onto the id with no space ("[fast]") may be a
// variant, and a window mark ("[1M]") names a window, not a channel.
const MODEL_TAG_PAIRS = [["(", ")"], ["[", "]"], ["（", "）"], ["【", "】"], ["「", "」"]];
const WINDOW_MARK_RE = /^\[\d+(?:\.\d+)?[km]\]$/i;

function withoutModelTag(value) {
  const text = String(value || "").trim();
  for (const [open, close] of MODEL_TAG_PAIRS) {
    if (text.endsWith(close)) {
      const at = text.lastIndexOf(open);
      // "[wb]" attached to the id may be a variant's; set apart it is a tag.
      if (at > 0 && (open !== "[" || /\s/.test(text[at - 1])) && !WINDOW_MARK_RE.test(text.slice(at))) {
        const rest = text.slice(0, at).trim().replace(/^[\s\-_·.]+|[\s\-_·.]+$/g, "");
        if (rest && /\p{L}/u.test(rest)) return rest;
      }
    }
    if (text.startsWith(open)) {
      const at = text.indexOf(close);
      if (at > 0 && at + close.length < text.length) {
        const rest = text.slice(at + close.length).trim().replace(/^[\s\-_·.]+|[\s\-_·.]+$/g, "");
        if (rest && /\p{L}/u.test(rest)) return rest;
      }
    }
  }
  return text;
}

function untaggedModelId(value) {
  let key = String(value || "").trim();
  for (let i = 0; i < 4; i++) {
    const next = withoutModelTag(key);
    if (next === key) break;
    key = next;
  }
  return key;
}

export function sameModelId(id) {
  let key = String(id || "").trim();
  if (!key) return "";
  const slash = key.lastIndexOf("/");
  if (slash >= 0) key = key.slice(slash + 1);
  key = untaggedModelId(key).toLowerCase();
  key = key.replace(/[\s_]+/g, "-").replace(/-+/g, "-").replace(/^-+|-+$/g, "");
  key = key.replace(/(\d)[.p](\d)/g, "$1-$2");
  key = key.replace(/[-@](?:20\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])|2[3-9]\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01]))$/, "");
  return key;
}

function providerNameKey(name) {
  return String(name || "").toLowerCase().replace(/[^a-z0-9]+/g, "");
}

function hostOf(url) {
  try {
    const host = new URL(String(url || "").trim()).hostname.toLowerCase();
    return host || "";
  } catch {
    return "";
  }
}

/** A raw models.dev api.json cut to the fields the gateway edits. */
export function normalizeModelsDevCatalog(raw, options = {}) {
  const providers = {};
  let count = 0;
  for (const [providerId, provider] of Object.entries(raw || {})) {
    if (!provider || typeof provider !== "object" || !provider.models || typeof provider.models !== "object") continue;
    const models = {};
    for (const [modelId, model] of Object.entries(provider.models)) {
      if (!model || typeof model !== "object") continue;
      const contextWindow = positiveNumber(model.limit?.context) ?? positiveNumber(model.limit?.input);
      const maxOutputTokens = positiveNumber(model.limit?.output);
      const inputTypes = normalizeInputTypes(model.modalities?.input);
      const supportsReasoning = typeof model.reasoning === "boolean" ? model.reasoning : undefined;
      if (contextWindow === undefined && maxOutputTokens === undefined && !inputTypes.length && supportsReasoning === undefined) continue;
      const entry = {};
      if (contextWindow !== undefined) entry.contextWindow = contextWindow;
      if (maxOutputTokens !== undefined) entry.maxOutputTokens = maxOutputTokens;
      if (inputTypes.length) entry.inputTypes = inputTypes;
      if (supportsReasoning !== undefined) entry.supportsReasoning = supportsReasoning;
      models[modelId] = entry;
      count++;
    }
    if (!Object.keys(models).length) continue;
    providers[providerId] = {
      name: typeof provider.name === "string" ? provider.name : "",
      api: typeof provider.api === "string" ? provider.api : "",
      models,
    };
  }
  return {
    formatVersion: SNAPSHOT_VERSION,
    source: String(options.source || fetchedUrl()),
    fetchedAt: String(options.fetchedAt || new Date().toISOString()),
    providers,
    modelCount: count,
  };
}

function indexSnapshot(snapshot) {
  const providers = new Map();
  const byId = new Map();
  const bySameId = new Map();
  const byName = new Map();
  const byApiHost = new Map();
  const push = (map, key, item) => {
    const list = map.get(key);
    if (list) list.push(item);
    else map.set(key, [item]);
  };
  for (const [providerId, provider] of Object.entries(snapshot.providers)) {
    const models = new Map(Object.entries(provider.models || {}));
    providers.set(providerId, {name: provider.name || "", api: provider.api || "", models});
    for (const key of new Set([providerNameKey(provider.name), providerNameKey(String(provider.name || "").split(/[（(]/)[0])])) {
      if (key && !byName.has(key)) byName.set(key, providerId);
    }
    const host = hostOf(provider.api);
    if (host && !byApiHost.has(host)) byApiHost.set(host, providerId);
    for (const [modelId, meta] of models) {
      const item = {provider: providerId, meta};
      push(byId, modelId, item);
      const same = sameModelId(modelId);
      if (same) push(bySameId, same, item);
    }
  }
  return {snapshot, providers, byId, bySameId, byName, byApiHost};
}

function loadCatalog() {
  if (catalog) return catalog;
  let snapshot = null;
  try {
    snapshot = readSnapshot(currentCachePath());
  } catch {
    snapshot = null;
  }
  if (!validSnapshot(snapshot)) {
    try {
      snapshot = readSnapshot(BUNDLED);
    } catch {
      snapshot = null;
    }
  }
  if (!validSnapshot(snapshot)) return null;
  catalog = indexSnapshot(snapshot);
  maybeRefresh();
  return catalog;
}

function providerHints(provider, index) {
  const hints = [];
  const id = String(provider?.id || "").trim();
  if (id && index.providers.has(id)) hints.push(id);
  const byName = index.byName.get(providerNameKey(provider?.name));
  if (byName) hints.push(byName);
  const host = hostOf(provider?.baseUrl) || hostOf(provider?.chatUrl);
  if (host) {
    const mapped = HOST_PROVIDERS.get(host) || index.byApiHost.get(host);
    if (mapped) hints.push(mapped);
  }
  return [...new Set(hints)];
}

function makerProviderFor(modelId) {
  const key = sameModelId(modelId);
  for (const [pattern, providerId] of MAKER_PATTERNS) if (pattern.test(key)) return providerId;
  return "";
}

function completeness(meta) {
  return (meta.contextWindow ? 1 : 0) + (meta.maxOutputTokens ? 1 : 0) +
    (meta.inputTypes?.length ? 1 : 0) + (meta.supportsReasoning !== undefined ? 1 : 0);
}

function pickCandidate(items, hints, modelId) {
  if (!items?.length) return null;
  const maker = makerProviderFor(modelId);
  let best = null;
  let bestScore = -1;
  for (const item of items) {
    let score = completeness(item.meta);
    if (hints.includes(item.provider)) score += 100;
    if (maker && item.provider === maker) score += 50;
    if (score > bestScore) {
      best = item;
      bestScore = score;
    }
  }
  return best?.meta || null;
}

/** Context window, reply limit, input kinds and reasoning for one model. */
export function modelsDevCapability(provider, modelId) {
  const index = loadCatalog();
  if (!index) return null;
  const id = String(modelId || "").trim();
  if (!id) return null;
  const hints = providerHints(provider, index);
  // A tagged spelling ("[CM]DeepSeek-V4.1-Flash-1017") is the model inside
  // it: look for the id as written and without the channel tag.
  const stripped = untaggedModelId(id);
  const ids = [...new Set([id, stripped, stripped.toLowerCase()])].filter(Boolean);
  for (const hint of hints) {
    const models = index.providers.get(hint)?.models;
    if (!models) continue;
    for (const candidate of ids) {
      const meta = models.get(candidate);
      if (meta) return meta;
    }
  }
  for (const candidate of ids) {
    const meta = pickCandidate(index.byId.get(candidate), hints, id);
    if (meta) return meta;
  }
  return pickCandidate(index.bySameId.get(sameModelId(id)), hints, id);
}

/** Load the cache or bundled snapshot and refresh it when stale. */
export function warmModelsDevCatalog() {
  loadCatalog();
}

function writeSnapshot(file, snapshot) {
  const directory = path.dirname(file);
  fs.mkdirSync(directory, {recursive: true, mode: 0o700});
  const temporary = `${file}.${process.pid}.tmp`;
  try {
    fs.writeFileSync(temporary, JSON.stringify(snapshot), {mode: 0o600});
    fs.renameSync(temporary, file);
  } catch (error) {
    try { fs.unlinkSync(temporary); } catch {}
    throw error;
  }
}

export async function refreshModelsDevCatalog(options = {}) {
  const url = String(options.url || fetchedUrl());
  const cachePath = String(options.cachePath || currentCachePath());
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("models.dev timeout")), 20_000);
  try {
    const response = await fetch(url, {headers: {accept: "application/json"}, signal: controller.signal});
    if (!response.ok) throw new Error(`models.dev HTTP ${response.status}`);
    const text = await response.text();
    if (text.length > MAX_CATALOG_BYTES) throw new Error("models.dev catalog is too large");
    const snapshot = normalizeModelsDevCatalog(JSON.parse(text), {source: url});
    if (!Object.keys(snapshot.providers).length) throw new Error("models.dev catalog is empty");
    writeSnapshot(cachePath, snapshot);
    catalog = indexSnapshot(snapshot);
    return snapshot;
  } finally {
    clearTimeout(timer);
  }
}

function maybeRefresh() {
  if (process.env.SOLBRAID_MODELS_DEV_REFRESH === "0") return;
  const fetched = Date.parse(String(catalog?.snapshot?.fetchedAt || ""));
  if (Number.isFinite(fetched) && Date.now() - fetched < CACHE_TTL_MS) return;
  if (refreshPromise || Date.now() - lastRefreshAt < RETRY_MS) return;
  lastRefreshAt = Date.now();
  refreshPromise = refreshModelsDevCatalog()
    .catch(() => null)
    .finally(() => { refreshPromise = null; });
}
