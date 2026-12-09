const protocols = ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"];
const generationEndpoint = /\/models\/[^/]+:(?:streamGenerateContent|generateContent|countTokens)$/i;
const completionEndpoint = /\/(?:chat\/completions|responses|messages|models)$/i;

export function providerApiRoot(address) {
  const url = new URL(address);
  url.pathname = url.pathname.replace(/\/+$/, "").replace(generationEndpoint, "").replace(completionEndpoint, "");
  return url.toString().replace(/\/+$/, "");
}

export function normalizeProviderEndpoint(address, protocol) {
  if (!protocols.includes(protocol)) return address;
  const url = new URL(address);
  if (!url.pathname || url.pathname === "/") {
    url.pathname = protocol === "google_gemini" ? "/v1beta" : "/v1";
  }
  return url.toString().replace(/\/+$/, "");
}

function endpoint(base, protocol, models = false) {
  const suffix = models ? "/models" : protocol === "openai_responses" ? "/responses"
    : protocol === "openai_chat" ? "/chat/completions" : "/messages";
  return base + (protocol === "anthropic_messages" && !base.endsWith("/v1") ? "/v1" : "") + suffix;
}

async function readProbeJson(response) {
  if (!/\bjson\b/i.test(response.headers.get("content-type") || "")) {
    await response.body?.cancel();
    return null;
  }
  const reader = response.body?.getReader();
  if (!reader) return null;
  const chunks = [];
  let size = 0;
  try {
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > 1024 * 1024) { await reader.cancel(); return null; }
      chunks.push(value);
    }
    return JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch { return null; }
  finally { reader.releaseLock(); }
}

function modelIds(data, protocol) {
  const list = protocol === "google_gemini" ? data?.models : data?.data;
  if (!Array.isArray(list)) return null;
  if (protocol === "google_gemini" && !list.some(m => typeof m?.name === "string" && m.name.startsWith("models/"))) return null;
  return [...new Set(list.filter(m => protocol !== "google_gemini" || !Array.isArray(m.supportedGenerationMethods)
      || m.supportedGenerationMethods.includes("generateContent"))
    .map(m => typeof m === "string" ? m : (m?.id || m?.name || ""))
    .filter(m => typeof m === "string" && m).map(m => m.replace(/^models\//, "")))].sort();
}

/** Probe API validation responses without sending a prompt or selecting a billable model. */
export async function detectProviderEndpoint(provider, request, {timeoutMs = 18000, attemptTimeoutMs = 4000} = {}) {
  const started = Date.now();
  const totalSignal = AbortSignal.timeout(timeoutMs);
  const rawRoot = providerApiRoot(provider.baseUrl);
  const hasVersion = /\/v\d+(?:beta\d*|alpha\d*)?$/.test(new URL(rawRoot).pathname);
  const roots = [...new Set([rawRoot, ...(!hasVersion ? [rawRoot + "/v1", rawRoot + "/v1beta"] : [])])];
  const ordered = [...new Set([provider.protocol, ...protocols])].filter(p => protocols.includes(p));
  const observed = new Set();
  const outcomes = [];
  const get = async (candidate, url, method) => {
    const parsed = new URL(url);
    for (const [key, value] of Object.entries(provider.queryParams || {})) parsed.searchParams.set(key, String(value));
    const signal = AbortSignal.any([totalSignal, AbortSignal.timeout(attemptTimeoutMs)]);
    const response = await request(candidate, parsed.toString(), {method, signal, ...(method === "POST" ? {body: "{}"} : {})});
    observed.add(response.status);
    const data = await readProbeJson(response);
    return {response, data};
  };
  const discovered = new Map(); // protocol -> {protocol, baseUrl, authMode, models, rawRoot}
  for (const root of roots) {
    if (totalSignal.aborted) break;
    const remaining = ordered.filter(p => !discovered.has(p));
    if (remaining.length === 0) break;
    // At most four protocol checks at once; no key-pool cooldown or usage state is changed.
    const results = await Promise.all(remaining.map(async protocol => {
      const defaults = protocol === "anthropic_messages" ? ["x-api-key", "bearer"]
        : protocol === "google_gemini" ? ["x-goog-api-key"] : ["bearer"];
      const authModes = provider.apiKey ? [...new Set([provider.authMode, ...defaults])].filter(mode => mode !== "none") : ["none"];
      for (const authMode of authModes) {
        if (totalSignal.aborted) return null;
        const candidate = {...provider, protocol, baseUrl: root, authMode};
        const isGemini = protocol === "google_gemini";
        try {
          const {response, data} = await get(candidate, endpoint(root, protocol, isGemini), isGemini ? "GET" : "POST");
          if ([401, 403].includes(response.status)) continue;
          if (isGemini && response.ok) {
            const models = modelIds(data, protocol);
            if (models !== null) return {...candidate, models};
          }
          const message = String(data?.error?.message || "");
          if (!isGemini && [400, 422].includes(response.status) && data?.error &&
              /\b(model|messages|input|contents|max_tokens)\b/i.test(message) &&
              /required|missing|must|provide|specify|empty|必填|缺少|不能为空/i.test(message)) {
            return {...candidate, models: []};
          }
          return null;
        } catch (error) { outcomes.push(error?.name || "Error"); return null; }
      }
      return null;
    }));
    for (const item of results) {
      if (item && !discovered.has(item.protocol)) discovered.set(item.protocol, item);
    }
    // If primary root already matched (e.g. exact user path), don't duplicate on added /v1 if all non-gemini matched
    if (discovered.size > 0 && hasVersion) break;
  }
  if (discovered.size > 0) {
    const primary = ordered.map(p => discovered.get(p)).find(Boolean);
    let models = primary.models;
    if (!models.length && !totalSignal.aborted) {
      for (const cand of [primary, ...discovered.values()]) {
        if (models.length || totalSignal.aborted) break;
        if (cand.models?.length) { models = cand.models; break; }
        try {
          const {response, data} = await get(cand, endpoint(cand.baseUrl, cand.protocol, true), "GET");
          if (response.ok) models = modelIds(data, cand.protocol) || [];
        } catch { /* Some services do not expose a model list. */ }
      }
    }
    const formatBase = cand => new URL(cand.baseUrl).pathname.replace(/\/+$/, "") ? cand.baseUrl
      : endpoint(cand.baseUrl, cand.protocol, cand.protocol === "google_gemini");
    const discoveredEndpoints = {};
    const authByProtocol = {};
    for (const [proto, cand] of discovered.entries()) {
      discoveredEndpoints[proto] = formatBase(cand);
      authByProtocol[proto] = cand.authMode;
    }
    return {
      protocol: primary.protocol,
      baseUrl: formatBase(primary),
      authMode: primary.authMode,
      models,
      latencyMs: Date.now() - started,
      supportedProtocols: [...discovered.keys()],
      discoveredEndpoints,
      authByProtocol,
    };
  }
  if (observed.has(401) || observed.has(403)) throw new Error("自动识别未通过认证，请检查 API Key 或认证方式");
  if (observed.has(429)) throw new Error("服务商限制了检测请求，请稍后重试");
  if (totalSignal.aborted || outcomes.includes("TimeoutError")) throw new Error("服务商自动识别超时，请检查地址和网络连接");
  throw new Error("未识别到可用的模型接口，请检查 API 地址，或手动选择协议并填写服务商提供的接口路径");
}

export function pickCheapestProbeModel(models = [], protocol = "openai_chat") {
  const list = Array.isArray(models) ? models.filter(Boolean) : [];
  if (list.length === 0) return "";
  const cheapRe = /nano|mini|haiku|flash|lite|small|fast|turbo|air|8b|7b|4b|3b/i;
  const protoMatch = id => {
    const s = id.toLowerCase();
    if (protocol === "anthropic_messages") return s.includes("claude");
    if (protocol === "google_gemini") return s.includes("gemini");
    if (protocol === "openai_responses") return /^(?:gpt|o[134]|codex)/.test(s);
    return true;
  };
  return list.find(m => protoMatch(m) && cheapRe.test(m))
    || list.find(m => protoMatch(m))
    || list.find(m => cheapRe.test(m))
    || list[0];
}

function protocolBaseForMatrix(provider, proto) {
  if (proto === "openai_responses" && provider.responsesUrl) return providerApiRoot(provider.responsesUrl);
  if (proto === "openai_chat" && provider.chatUrl) return providerApiRoot(provider.chatUrl);
  if (proto === "anthropic_messages" && provider.anthropicUrl) return providerApiRoot(provider.anthropicUrl);
  if (proto === "google_gemini" && provider.geminiUrl) return providerApiRoot(provider.geminiUrl);
  const root = providerApiRoot(provider.baseUrl);
  if (proto === "google_gemini") {
    const u = new URL(root);
    if (!u.pathname || u.pathname === "/" || u.pathname === "/v1") u.pathname = "/v1beta";
    return u.toString().replace(/\/+$/, "");
  }
  if (proto === "anthropic_messages") {
    return root.replace(/\/v1$/i, "");
  }
  const u = new URL(root);
  if (!u.pathname || u.pathname === "/") u.pathname = "/v1";
  return u.toString().replace(/\/+$/, "");
}

/**
 * Concurrently probe up to 16 models across all 4 protocols using minimal max_tokens: 1 requests.
 * Returns per-model supported protocols, latencies, errors, and recommended modelProtocols overrides.
 */
export async function probeModelProtocolMatrix(provider, request, {
  models = [],
  targetProtocols = protocols,
  concurrency = 4,
  attemptTimeoutMs = 9000,
} = {}) {
  const uniqueModels = [...new Set((models || []).map(m => String(m || "").trim()).filter(Boolean))].slice(0, 16);
  const activeProtos = targetProtocols.filter(p => protocols.includes(p));
  const jobs = [];
  for (const model of uniqueModels) {
    for (const proto of activeProtos) jobs.push({model, proto});
  }
  const matrix = new Map();
  for (const m of uniqueModels) matrix.set(m, {model: m, results: {}, supported: [], recommended: ""});

  let cursor = 0;
  const runWorker = async () => {
    while (cursor < jobs.length) {
      const {model, proto} = jobs[cursor++];
      const base = protocolBaseForMatrix(provider, proto);
      const started = Date.now();
      let url, body;
      if (proto === "anthropic_messages") {
        url = endpoint(base, proto, false);
        body = {model, max_tokens: 1, messages: [{role: "user", content: "hi"}]};
      } else if (proto === "openai_responses") {
        url = endpoint(base, proto, false);
        body = {model, input: "hi", max_output_tokens: 16};
      } else if (proto === "google_gemini") {
        url = `${base}/models/${encodeURIComponent(model.replace(/^models\//, ""))}:generateContent`;
        body = {contents: [{role: "user", parts: [{text: "hi"}]}], generationConfig: {maxOutputTokens: 1}};
      } else {
        url = endpoint(base, proto, false);
        body = {model, max_tokens: 1, messages: [{role: "user", content: "hi"}]};
      }
      const parsed = new URL(url);
      for (const [k, v] of Object.entries(provider.queryParams || {})) parsed.searchParams.set(k, String(v));
      const candidate = {...provider, protocol: proto, baseUrl: base};
      try {
        const resp = await request(candidate, parsed.toString(), {
          method: "POST",
          body: JSON.stringify(body),
          signal: AbortSignal.timeout(attemptTimeoutMs),
        });
        const ms = Date.now() - started;
        const ok = resp.ok;
        let err = "";
        if (!ok) {
          const data = await readProbeJson(resp);
          err = String(data?.error?.message || data?.msg || `HTTP ${resp.status}`).slice(0, 120);
        } else {
          resp.body?.cancel?.().catch(() => {});
        }
        const entry = matrix.get(model);
        entry.results[proto] = {ok, status: resp.status, ms, ...(err ? {error: err} : {})};
        if (ok) entry.supported.push(proto);
      } catch (e) {
        const entry = matrix.get(model);
        entry.results[proto] = {ok: false, status: 0, ms: Date.now() - started, error: String(e?.message || e).slice(0, 120)};
      }
    }
  };
  await Promise.all(Array.from({length: Math.min(concurrency, Math.max(1, jobs.length))}, runWorker));

  const recommendedMap = {};
  const rows = [];
  for (const entry of matrix.values()) {
    const preferredOrder = /claude/i.test(entry.model)
      ? ["anthropic_messages", "openai_chat", "openai_responses", "google_gemini"]
      : /gemini/i.test(entry.model)
        ? ["google_gemini", "openai_chat", "openai_responses", "anthropic_messages"]
        : ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"];
    entry.recommended = preferredOrder.find(p => entry.supported.includes(p)) || entry.supported[0] || "";
    if (entry.recommended && entry.recommended !== provider.protocol) {
      recommendedMap[entry.model] = entry.recommended;
    }
    rows.push(entry);
  }
  return {rows, recommendedMap};
}
