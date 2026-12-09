// Provider runtime quirk self-healing, dynamic variable interpolation, !override ExtraBody,
// HTTP 200 business-error envelope unwrapping, and image-cap protection.

const RESERVED_FIELDS = new Set([
  "model", "messages", "input", "contents", "system", "systemInstruction", "instructions",
  "tools", "stream", "stream_options", "__proto__", "constructor", "prototype",
]);

const isPlainObject = v => v !== null && typeof v === "object" && !Array.isArray(v);

export function interpolateString(str, vars = {}) {
  if (typeof str !== "string" || !str.includes("${")) return str;
  return str.replace(/\$\{(sessionId|threadId|subagentId|model)\}/g, (match, key) => {
    const val = vars[key];
    return val == null ? "" : String(val);
  });
}

export function interpolateDeep(value, vars = {}) {
  if (typeof value === "string") return interpolateString(value, vars);
  if (Array.isArray(value)) return value.map(item => interpolateDeep(item, vars));
  if (isPlainObject(value)) {
    const out = {};
    for (const [k, v] of Object.entries(value)) {
      if (k === "__proto__" || k === "constructor" || k === "prototype") continue;
      out[k] = interpolateDeep(v, vars);
    }
    return out;
  }
  return value;
}

export function interpolateHeaders(headers, vars = {}) {
  const out = {};
  for (const [k, v] of Object.entries(headers || {})) {
    if (typeof k !== "string" || !k.trim()) continue;
    const raw = interpolateString(String(v ?? ""), vars).replace(/[\r\n]+/g, " ").trim();
    if (raw) out[k.trim()] = raw;
  }
  return out;
}

function deepMergeDefaults(target, defaults) {
  const out = {...target};
  for (const [k, v] of Object.entries(defaults)) {
    if (k === "__proto__" || k === "constructor" || k === "prototype") continue;
    if (!(k in out) || out[k] === undefined) {
      out[k] = structuredClone(v);
    } else if (isPlainObject(out[k]) && isPlainObject(v)) {
      out[k] = deepMergeDefaults(out[k], v);
    }
  }
  return out;
}

function deepMergeForce(target, overrides) {
  const out = {...target};
  for (const [k, v] of Object.entries(overrides)) {
    if (k === "__proto__" || k === "constructor" || k === "prototype") continue;
    if (isPlainObject(out[k]) && isPlainObject(v)) {
      out[k] = deepMergeForce(out[k], v);
    } else {
      out[k] = structuredClone(v);
    }
  }
  return out;
}

/**
 * Apply provider.extraBody to payload:
 * - Plain keys fill only when absent in payload.
 * - Keys prefixed with "!" (e.g. "!service_tier") force-overwrite payload (except reserved wire fields).
 * - String values interpolate ${sessionId}, ${threadId}, ${subagentId}, ${model}.
 */
export function applyExtraBody(payload, extraBody, vars = {}) {
  if (!isPlainObject(payload) || !isPlainObject(extraBody)) return payload;
  const defaults = {};
  const forced = {};
  for (const [rawKey, rawVal] of Object.entries(extraBody)) {
    const isForce = rawKey.startsWith("!");
    const key = isForce ? rawKey.slice(1).trim() : rawKey;
    if (!key || RESERVED_FIELDS.has(key)) continue;
    const val = interpolateDeep(rawVal, vars);
    if (isForce) forced[key] = val;
    else defaults[key] = val;
  }
  let out = deepMergeDefaults(payload, defaults);
  if (Object.keys(forced).length > 0) out = deepMergeForce(out, forced);
  return out;
}

/** Detect third-party Anthropic relays rejecting simultaneous x-api-key + Authorization headers. */
export function isBothAuthRefused(status, errorText = "") {
  if (status !== 400 && status !== 401 && status !== 403) return false;
  const s = String(errorText || "");
  return /(?:both|two|multiple|duplicate).*(?:auth|x-api-key|authorization|bearer|api[_ -]?key)/i.test(s) ||
    /(?:cannot|can't|do not|must not).*(?:x-api-key|authorization).*(?:together|same time|simultaneously)/i.test(s) ||
    /不能同时.*(?:认证|鉴权|密钥|x-api-key|authorization)|重复.*(?:认证|鉴权)/i.test(s);
}

function zhipuCodeToHttpStatus(code) {
  if (code >= 1000 && code <= 1005) return 401;
  if (code === 1113 || (code >= 1302 && code <= 1399)) return 429;
  if (code === 1220) return 403;
  if ((code >= 1210 && code <= 1229) || code === 1261 || code === 1301) return 400;
  return 502;
}

function isZhipuHost(hostname) {
  const h = String(hostname || "").toLowerCase();
  return h === "open.bigmodel.cn" || h.endsWith(".bigmodel.cn") || h === "api.z.ai" || h.endsWith(".z.ai");
}

function inferStatusFromMessage(code, msg) {
  const m = String(msg || "").toLowerCase();
  const n = Number(code);
  if (n === 401 || /invalid.*key|unauthoriz|authentication|身份验证失败|密钥无效|令牌无效/.test(m)) return 401;
  if (n === 403 || /permission|forbidden|无权限|禁止访问/.test(m)) return 403;
  if (n === 429 || /rate.?limit|quota|too many|余额不足|频率限制|限流/.test(m)) return 429;
  if (n === 404 || /not found|model.*not.*exist|模型不存在/.test(m)) return 404;
  if (n >= 400 && n < 600) return n;
  return 502;
}

/**
 * Unwrap HTTP 200 JSON business-error envelopes (such as Zhipu/Z.ai {"success":false,"code":1000}
 * or quirky relays returning 200 {"error":{...}} with no completion payload) into real HTTP errors.
 */
export async function unwrapBusinessErrorResponse(urlStr, resp) {
  if (!resp || resp.status < 200 || resp.status >= 300 || !resp.body) return resp;
  const ct = String(resp.headers.get("content-type") || "").toLowerCase();
  if (!ct.includes("json") || ct.includes("event-stream")) return resp;
  const contentLen = Number(resp.headers.get("content-length") || 0);
  if (contentLen > 64 * 1024) return resp;

  let text;
  try {
    const clone = resp.clone();
    const reader = clone.body?.getReader();
    if (!reader) return resp;
    const chunks = [];
    let total = 0;
    while (true) {
      const {done, value} = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > 64 * 1024) {
        reader.cancel().catch(() => {});
        return resp;
      }
      chunks.push(value);
    }
    text = Buffer.concat(chunks).toString("utf8");
  } catch {
    return resp;
  }

  let parsed;
  try { parsed = JSON.parse(text); } catch { return resp; }
  if (!isPlainObject(parsed)) return resp;

  let host = "";
  try { host = new URL(urlStr).hostname; } catch {}

  // 1) Zhipu / Z.ai {"success":false,"code":1000,"msg":"..."} or generic {"success":false,"message":...}
  if (parsed.success === false && (parsed.code !== undefined || parsed.msg || parsed.message || parsed.error)) {
    const code = Number(parsed.code || 0);
    const msg = String(parsed.msg || parsed.message || parsed.error?.message || "Upstream business error").trim();
    const status = isZhipuHost(host) && code ? zhipuCodeToHttpStatus(code) : inferStatusFromMessage(code, msg);
    resp.body?.cancel?.().catch(() => {});
    const body = JSON.stringify({error: {message: msg, code: code ? String(code) : String(status), type: "upstream_envelope_error"}});
    const headers = new Headers(resp.headers);
    headers.set("content-type", "application/json; charset=utf-8");
    headers.set("content-length", String(Buffer.byteLength(body)));
    return new Response(body, {status, statusText: "Upstream Error", headers});
  }

  // 2) Quirky relay returning HTTP 200 with {"error": {"message": ...}} and no valid payload fields
  const hasRealPayload = "choices" in parsed || "content" in parsed || "output" in parsed ||
    "output_text" in parsed || "candidates" in parsed || "data" in parsed || "models" in parsed;
  if (!hasRealPayload && parsed.error && (typeof parsed.error === "string" || typeof parsed.error?.message === "string")) {
    const msg = typeof parsed.error === "string" ? parsed.error : parsed.error.message;
    const code = typeof parsed.error === "object" ? (parsed.error.code || parsed.code) : parsed.code;
    const status = inferStatusFromMessage(code, msg);
    resp.body?.cancel?.().catch(() => {});
    const headers = new Headers(resp.headers);
    headers.set("content-type", "application/json; charset=utf-8");
    headers.set("content-length", String(Buffer.byteLength(text)));
    return new Response(text, {status, statusText: "Upstream Error", headers});
  }

  return resp;
}

/** Detect Zhipu/Z.ai GLM Coding Plan 429/1113 refusal on pay-as-you-go endpoint and return coding endpoint URL. */
export function zhipuCodingFallbackUrl(urlStr, status, errorText = "") {
  if (status !== 429 && status !== 403 && status !== 400) return null;
  let u;
  try { u = new URL(urlStr); } catch { return null; }
  if (!isZhipuHost(u.hostname)) return null;
  if (!u.pathname.includes("/api/paas/v4") || u.pathname.includes("/api/coding/")) return null;
  if (!/\b1113\b|余额不足|无可用资源包|coding/i.test(String(errorText || ""))) return null;
  u.pathname = u.pathname.replace("/api/paas/v4", "/api/coding/paas/v4");
  return u.toString();
}

const REGION_HOST_PAIRS = [
  ["open.bigmodel.cn", "api.z.ai"],
  ["api.moonshot.cn", "api.moonshot.ai"],
  ["api.minimaxi.com", "api.minimax.io"],
  ["dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com"],
  ["api.siliconflow.cn", "api.siliconflow.com"],
  ["tokenhub.tencentmaas.com", "tokenhub-intl.tencentmaas.com"],
  ["api.stepfun.com", "api.stepfun.ai"],
];

/** For dual-region vendors with separate China/Global keys, suggest the opposite host on 401. */
export function pairedRegionAlternateUrl(baseUrl) {
  let u;
  try { u = new URL(baseUrl); } catch { return null; }
  const host = u.hostname.toLowerCase();
  for (const [a, b] of REGION_HOST_PAIRS) {
    if (host === a) {
      u.hostname = b;
      return {url: u.toString().replace(/\/+$/, ""), fromRegion: "国内站", toRegion: "国际站"};
    }
    if (host === b) {
      u.hostname = a;
      return {url: u.toString().replace(/\/+$/, ""), fromRegion: "国际站", toRegion: "国内站"};
    }
  }
  return null;
}

/**
 * Enforce max inline images per request. Always preserves images in the latest user message,
 * dropping oldest images first and replacing them with a concise text notice.
 */
export function enforceMaxImages(payload, protocol, maxImages) {
  const limit = Number(maxImages || 0);
  if (!limit || limit <= 0 || !isPlainObject(payload)) return payload;

  const placeholderText = "[历史图片已按服务商图片上限省略]";

  if (protocol === "google_gemini" && Array.isArray(payload.contents)) {
    const refs = [];
    let lastUserIdx = -1;
    payload.contents.forEach((c, ci) => { if (c?.role === "user") lastUserIdx = ci; });
    payload.contents.forEach((c, ci) => {
      if (!Array.isArray(c?.parts)) return;
      c.parts.forEach((p, pi) => {
        if (p && (p.inlineData || p.inline_data)) refs.push({ci, pi, protected: ci === lastUserIdx});
      });
    });
    if (refs.length <= limit) return payload;
    const dropSet = new Set();
    let remaining = refs.length;
    for (const r of refs) {
      if (remaining <= limit) break;
      if (!r.protected) { dropSet.add(`${r.ci}:${r.pi}`); remaining--; }
    }
    if (dropSet.size === 0) return payload;
    return {
      ...payload,
      contents: payload.contents.map((c, ci) => !Array.isArray(c?.parts) ? c : {
        ...c,
        parts: c.parts.map((p, pi) => dropSet.has(`${ci}:${pi}`) ? {text: placeholderText} : p),
      }),
    };
  }

  if (protocol === "openai_responses" && Array.isArray(payload.input)) {
    const refs = [];
    let lastUserIdx = -1;
    payload.input.forEach((item, ii) => { if (item?.role === "user") lastUserIdx = ii; });
    payload.input.forEach((item, ii) => {
      if (!Array.isArray(item?.content)) return;
      item.content.forEach((p, pi) => {
        if (p?.type === "input_image" || p?.type === "image_url") refs.push({ii, pi, protected: ii === lastUserIdx});
      });
    });
    if (refs.length <= limit) return payload;
    const dropSet = new Set();
    let remaining = refs.length;
    for (const r of refs) {
      if (remaining <= limit) break;
      if (!r.protected) { dropSet.add(`${r.ii}:${r.pi}`); remaining--; }
    }
    if (dropSet.size === 0) return payload;
    return {
      ...payload,
      input: payload.input.map((item, ii) => !Array.isArray(item?.content) ? item : {
        ...item,
        content: item.content.map((p, pi) => dropSet.has(`${ii}:${pi}`) ? {type: "input_text", text: placeholderText} : p),
      }),
    };
  }

  // OpenAI Chat & Anthropic Messages both use payload.messages[].content[]
  if (Array.isArray(payload.messages)) {
    const isImageBlock = p => p && (
      p.type === "image_url" || p.type === "image" || p.type === "input_image"
    );
    const refs = [];
    let lastUserIdx = -1;
    payload.messages.forEach((m, mi) => { if (m?.role === "user") lastUserIdx = mi; });
    payload.messages.forEach((m, mi) => {
      if (!Array.isArray(m?.content)) return;
      m.content.forEach((p, pi) => {
        if (isImageBlock(p)) refs.push({mi, pi, protected: mi === lastUserIdx});
      });
    });
    if (refs.length <= limit) return payload;
    const dropSet = new Set();
    let remaining = refs.length;
    for (const r of refs) {
      if (remaining <= limit) break;
      if (!r.protected) { dropSet.add(`${r.mi}:${r.pi}`); remaining--; }
    }
    if (dropSet.size === 0) return payload;
    return {
      ...payload,
      messages: payload.messages.map((m, mi) => !Array.isArray(m?.content) ? m : {
        ...m,
        content: m.content.map((p, pi) => dropSet.has(`${mi}:${pi}`) ? {type: "text", text: placeholderText} : p),
      }),
    };
  }
  return payload;
}

function parseMaxTokensLimit(err) {
  const patterns = [
    /(?:max_tokens|max_completion_tokens|max_output_tokens|maxOutputTokens)[^\n]{0,40}?\d+\s*>\s*(\d{3,6})/i,
    /(?:max_tokens|max_completion_tokens|max_output_tokens|maxOutputTokens)[^\n]{0,80}?(?:<=|<=?\s*|at most|cannot exceed|must be (?:less than or equal to|at most|<=)|maximum(?: allowed| value)?(?: is|:)?|exceeds(?: the)? (?:maximum|limit)(?: of)?)\s*(\d{3,6})/i,
    /valid range of (?:max_tokens|max_completion_tokens|max_output_tokens)[^\n]{0,40}?\[\s*\d+\s*,\s*(\d{3,6})\s*\]/i,
    /maximum (?:output |completion )?tokens?[^\n]{0,40}?(\d{3,6})/i,
  ];
  for (const re of patterns) {
    const m = re.exec(err);
    if (m) {
      const n = Number(m[1]);
      if (Number.isInteger(n) && n >= 256 && n <= 200000) return n;
    }
  }
  return null;
}

function replaceOneOfWithAnyOf(value) {
  if (Array.isArray(value)) return value.map(replaceOneOfWithAnyOf);
  if (!isPlainObject(value)) return value;
  const out = {};
  for (const [k, v] of Object.entries(value)) {
    const nk = k === "oneOf" ? "anyOf" : k;
    out[nk] = replaceOneOfWithAnyOf(v);
  }
  return out;
}

function stripAnthropicThinkingBlocks(messages) {
  if (!Array.isArray(messages)) return null;
  let changed = false;
  const out = [];
  for (const m of messages) {
    if (!m || !Array.isArray(m.content)) { out.push(m); continue; }
    const kept = m.content.filter(b => b?.type !== "thinking" && b?.type !== "redacted_thinking");
    if (kept.length !== m.content.length) changed = true;
    if (kept.length > 0) out.push({...m, content: kept});
  }
  return changed ? out : null;
}

function stripGeminiSignaturesToSkip(contents) {
  if (!Array.isArray(contents)) return null;
  let changed = false;
  const out = contents.map(c => {
    if (!c || !Array.isArray(c.parts)) return c;
    let partChanged = false;
    const parts = c.parts.map(p => {
      if (!p || typeof p !== "object") return p;
      if (p.functionCall || p.function_call) {
        if (p.thoughtSignature !== "skip_thought_signature_validator") {
          partChanged = true;
          const next = {...p, thoughtSignature: "skip_thought_signature_validator"};
          delete next.thought_signature;
          return next;
        }
        return p;
      }
      if ("thoughtSignature" in p || "thought_signature" in p) {
        partChanged = true;
        const next = {...p};
        delete next.thoughtSignature;
        delete next.thought_signature;
        return next;
      }
      return p;
    });
    if (partChanged) { changed = true; return {...c, parts}; }
    return c;
  });
  return changed ? out : null;
}

const SKIP_SIG_RAW = "skip_thought_signature_validator";
const SKIP_SIG_B64 = "c2tpcF90aG91Z2h0X3NpZ25hdHVyZV92YWxpZGF0b3I=";

function injectAnthropicThoughtSignatures(messages, sigValue) {
  if (!Array.isArray(messages)) return null;
  let changed = false;
  const out = messages.map(m => {
    if (!m || m.role !== "assistant" || !Array.isArray(m.content)) return m;
    const hasToolUse = m.content.some(b => b?.type === "tool_use");
    if (!hasToolUse) return m;
    const thinkingIdx = m.content.findIndex(b => b?.type === "thinking");
    if (thinkingIdx >= 0) {
      const tb = m.content[thinkingIdx];
      if (tb.signature === sigValue) return m;
      if (!tb.signature || tb.signature === SKIP_SIG_RAW || tb.signature === SKIP_SIG_B64) {
        changed = true;
        const copy = [...m.content];
        copy[thinkingIdx] = {...tb, thinking: tb.thinking || ".", signature: sigValue};
        return {...m, content: copy};
      }
      return m;
    }
    if (m.content.some(b => b?.type === "redacted_thinking")) return m;
    changed = true;
    return {...m, content: [{type: "thinking", thinking: ".", signature: sigValue}, ...m.content]};
  });
  return changed ? out : null;
}

function injectChatThoughtSignatures(messages, sigValue) {
  if (!Array.isArray(messages)) return null;
  let changed = false;
  const out = messages.map(m => {
    if (!m || m.role !== "assistant" || !Array.isArray(m.tool_calls) || !m.tool_calls.length) return m;
    const first = m.tool_calls[0];
    const curSig = first?.extra_content?.google?.thought_signature;
    if (curSig === sigValue) return m;
    if (curSig && curSig !== SKIP_SIG_RAW && curSig !== SKIP_SIG_B64) return m;
    changed = true;
    const nextCalls = [...m.tool_calls];
    nextCalls[0] = {
      ...first,
      extra_content: {...(first.extra_content || {}), google: {...(first.extra_content?.google || {}), thought_signature: sigValue}},
    };
    return {...m, tool_calls: nextCalls};
  });
  return changed ? out : null;
}

export function isHealableUpstreamError(status, errorText = "") {
  if (status === 400 || status === 422) return true;
  if (status === 502) {
    return /upstream http 400|missing a thought_signature|(?:invalid|corrupted) thought[ _]signature|"code"\s*:\s*400/i.test(String(errorText || ""));
  }
  return false;
}

export function isCustomToolRefusal(status, errorText = "") {
  if (status !== 400 && status !== 422) return false;
  const err = String(errorText || "");
  return /unsupported custom tool|custom tools? (?:with a grammar format )?(?:is |are )?not (?:supported|allowed)|(?:unsupported|unknown|invalid) (?:tool )?(?:type|value)[^\n{}]{0,30}['"`]?(?:custom|namespace)['"`]?|tool type ['"`]?(?:custom|namespace)['"`]? (?:is )?(?:not supported|unsupported)|unknown variant[^\n{}]{0,25}['"`]?(?:custom|namespace)['"`]?/i.test(err);
}

export function isAnthropicBetaRefusal(status, errorText = "") {
  if (status !== 400) return false;
  return /anthropic-beta|unexpected value.*beta|beta.*not supported|invalid beta/i.test(String(errorText || ""));
}

/**
 * Self-heal common 400/422 parameter & compatibility errors across all 4 protocols and 3 agents.
 */
export function maybeFixUnsupportedParamBody(payload, protocol, status, errorText = "") {
  if (!isHealableUpstreamError(status, errorText) || !isPlainObject(payload)) return null;
  const err = String(errorText || "");

  // 1. Anthropic & Gemini temperature + top_p conflict or unsupported temperature/top_p
  if ("top_p" in payload && /temperature.*top_p|top_p.*temperature/i.test(err)) {
    const clone = {...payload};
    delete clone.top_p;
    return {body: clone, reason: "strip_top_p_conflict"};
  }
  if ("temperature" in payload && (
    /temperature.*(?:not supported|unsupported|cannot be|must be|only.*1|not allowed|不支持)/i.test(err) ||
    /(?:unsupported|invalid|unknown|unrecognized).*(?:parameter|param|field).*temperature/i.test(err)
  )) {
    const clone = {...payload};
    delete clone.temperature;
    return {body: clone, reason: "strip_temperature"};
  }
  if ("top_p" in payload && (
    /top_p.*(?:not supported|unsupported|cannot be|not allowed|不支持)/i.test(err) ||
    /(?:unsupported|invalid|unknown|unrecognized).*(?:parameter|param|field).*top_p/i.test(err)
  )) {
    const clone = {...payload};
    delete clone.top_p;
    return {body: clone, reason: "strip_top_p"};
  }

  // 2. OpenAI Chat max_tokens <-> max_completion_tokens swap
  if (protocol === "openai_chat" && "max_tokens" in payload && (
    /max_tokens.*(?:unsupported|not supported|use.*max_completion_tokens)/i.test(err) ||
    /(?:unsupported|invalid).*max_tokens.*max_completion_tokens/i.test(err)
  )) {
    const clone = {...payload, max_completion_tokens: payload.max_tokens};
    delete clone.max_tokens;
    return {body: clone, reason: "swap_max_completion_tokens"};
  }
  if (protocol === "openai_chat" && "max_completion_tokens" in payload && (
    /max_completion_tokens.*(?:unsupported|not supported|unknown|unrecognized)/i.test(err) ||
    /(?:unsupported|invalid|unknown|unrecognized).*max_completion_tokens/i.test(err)
  )) {
    const clone = {...payload, max_tokens: payload.max_completion_tokens};
    delete clone.max_completion_tokens;
    return {body: clone, reason: "swap_max_tokens"};
  }

  // 3. max_tokens / maxOutputTokens exceeds model limit -> auto-clamp to stated cap
  const limit = parseMaxTokensLimit(err);
  if (limit) {
    if (protocol === "google_gemini" && payload.generationConfig?.maxOutputTokens > limit) {
      return {body: {...payload, generationConfig: {...payload.generationConfig, maxOutputTokens: limit}}, reason: "clamp_max_output_tokens"};
    }
    for (const field of ["max_tokens", "max_completion_tokens", "max_output_tokens"]) {
      if (typeof payload[field] === "number" && payload[field] > limit) {
        const clone = {...payload, [field]: limit};
        if (protocol === "anthropic_messages" && clone.thinking?.type === "enabled" && clone.thinking.budget_tokens >= limit) {
          if (limit <= 1024) delete clone.thinking;
          else clone.thinking = {...clone.thinking, budget_tokens: Math.max(1024, limit - 512)};
        }
        return {body: clone, reason: "clamp_" + field};
      }
    }
  }

  // 4. Anthropic 2.1.336 newer fields rejected by third-party Anthropic-compatible relays
  if (protocol === "anthropic_messages") {
    if ("context_management" in payload && /context_management|clear_thinking/i.test(err)) {
      const clone = {...payload};
      delete clone.context_management;
      return {body: clone, reason: "strip_context_management"};
    }
    if ("output_config" in payload && /output_config|effort.*(?:not supported|unsupported|invalid|unknown)/i.test(err)) {
      const clone = {...payload};
      delete clone.output_config;
      return {body: clone, reason: "strip_output_config"};
    }
    if (payload.thinking && /thinking.*(?:adaptive|display|not supported|unsupported|invalid|unknown|extra inputs)|budget_tokens/i.test(err)) {
      const clone = {...payload};
      if (clone.thinking?.display) {
        const nextT = {...clone.thinking};
        delete nextT.display;
        clone.thinking = nextT;
        return {body: clone, reason: "strip_thinking_display"};
      }
      if (clone.thinking?.type === "adaptive") {
        const maxT = Number(clone.max_tokens || 8192);
        if (maxT > 2048) {
          clone.thinking = {type: "enabled", budget_tokens: Math.min(8192, maxT - 1024)};
          return {body: clone, reason: "downgrade_adaptive_thinking"};
        }
      }
      delete clone.thinking;
      return {body: clone, reason: "strip_thinking"};
    }
    if (/invalid `?signature`? in `?thinking`? block|unsigned `?thinking`? block|bound to a different conversation|not created in this conversation|invalid data in `?redacted_thinking`? block/i.test(err)) {
      const stripped = stripAnthropicThinkingBlocks(payload.messages);
      if (stripped) return {body: {...payload, messages: stripped}, reason: "strip_refused_thinking"};
    }
  }

  // 5. Gemini thoughtSignature (native Gemini, Gemini-in-Anthropic bridges like anthropic-genai-bridge, & OpenAI Chat bridges)
  if (/(?:invalid|corrupted) thought[ _]signature|missing a thought_signature/i.test(err)) {
    if (protocol === "google_gemini") {
      const fixed = stripGeminiSignaturesToSkip(payload.contents);
      if (fixed) return {body: {...payload, contents: fixed}, reason: "fix_gemini_thought_signature"};
    } else if (protocol === "anthropic_messages") {
      const fixedRaw = injectAnthropicThoughtSignatures(payload.messages, SKIP_SIG_RAW);
      if (fixedRaw) return {body: {...payload, messages: fixedRaw}, reason: "inject_anthropic_thought_signature"};
      const fixedB64 = injectAnthropicThoughtSignatures(payload.messages, SKIP_SIG_B64);
      if (fixedB64) return {body: {...payload, messages: fixedB64}, reason: "inject_anthropic_thought_signature_b64"};
    } else if (protocol === "openai_chat") {
      const fixedChat = injectChatThoughtSignatures(payload.messages, SKIP_SIG_RAW);
      if (fixedChat) return {body: {...payload, messages: fixedChat}, reason: "inject_chat_thought_signature"};
      const fixedChatB64 = injectChatThoughtSignatures(payload.messages, SKIP_SIG_B64);
      if (fixedChatB64) return {body: {...payload, messages: fixedChatB64}, reason: "inject_chat_thought_signature_b64"};
    }
  }
  if (protocol === "google_gemini") {
    const tc = payload.generationConfig?.thinkingConfig;
    if (tc && /thinkingLevel|thinking_level|thinkingConfig|thinkingBudget|thinking_budget/i.test(err)) {
      const gen = {...payload.generationConfig};
      const lvl = String(tc.thinkingLevel || "").toLowerCase();
      if (lvl === "xhigh" || lvl === "max" || lvl === "ultra") {
        gen.thinkingConfig = {...tc, thinkingLevel: "high"};
        return {body: {...payload, generationConfig: gen}, reason: "clamp_gemini_thinking_level"};
      }
      delete gen.thinkingConfig;
      return {body: {...payload, generationConfig: gen}, reason: "strip_gemini_thinking_config"};
    }
  }

  // 6. OpenAI Chat & Responses reasoning_effort / reasoning.effort clamping or stripping
  if ("reasoning_effort" in payload && /reasoning_effort|effort/i.test(err)) {
    const eff = String(payload.reasoning_effort || "").toLowerCase();
    const clone = {...payload};
    if (eff === "xhigh" || eff === "max" || eff === "ultra") {
      clone.reasoning_effort = "high";
      return {body: clone, reason: "clamp_reasoning_effort"};
    }
    if (eff === "minimal" || eff === "none") {
      clone.reasoning_effort = "low";
      return {body: clone, reason: "clamp_reasoning_effort"};
    }
    delete clone.reasoning_effort;
    return {body: clone, reason: "strip_reasoning_effort"};
  }
  if (isPlainObject(payload.reasoning) && /reasoning|effort|summary/i.test(err)) {
    const clone = {...payload};
    const eff = String(clone.reasoning.effort || "").toLowerCase();
    if (eff === "xhigh" || eff === "max" || eff === "ultra") {
      clone.reasoning = {...clone.reasoning, effort: "high"};
      return {body: clone, reason: "clamp_responses_reasoning_effort"};
    }
    delete clone.reasoning;
    return {body: clone, reason: "strip_responses_reasoning"};
  }

  // 7. Prefill refusal -> append user Continue turn
  if (/does not support (?:assistant message )?prefill|requests ending with a model turn are not supported|last message cannot be from the assistant/i.test(err)) {
    if (protocol === "google_gemini" && Array.isArray(payload.contents) && payload.contents.at(-1)?.role === "model") {
      return {body: {...payload, contents: [...payload.contents, {role: "user", parts: [{text: "Continue."}]}]}, reason: "append_user_after_model"};
    }
    if (protocol === "openai_responses" && Array.isArray(payload.input) && payload.input.at(-1)?.role === "assistant") {
      return {body: {...payload, input: [...payload.input, {type: "message", role: "user", content: [{type: "input_text", text: "Continue."}]}]}, reason: "append_user_after_assistant"};
    }
    if (Array.isArray(payload.messages) && payload.messages.at(-1)?.role === "assistant") {
      const userTurn = protocol === "anthropic_messages"
        ? {role: "user", content: [{type: "text", text: "Continue."}]}
        : {role: "user", content: "Continue."};
      return {body: {...payload, messages: [...payload.messages, userTurn]}, reason: "append_user_after_assistant"};
    }
  }

  // 8. Optional auxiliary fields refused by strict relays (prompt_cache_key, store, service_tier, parallel_tool_calls, stop, oneOf)
  for (const optField of ["prompt_cache_key", "store", "service_tier", "parallel_tool_calls", "stop"]) {
    if (optField in payload && new RegExp(`\\b${optField}\\b`, "i").test(err)) {
      const clone = {...payload};
      delete clone[optField];
      return {body: clone, reason: "strip_" + optField};
    }
  }
  if (Array.isArray(payload.tools) && /oneOf/i.test(err)) {
    return {body: {...payload, tools: replaceOneOfWithAnyOf(payload.tools)}, reason: "rewrite_oneof_to_anyof"};
  }
  if (Array.isArray(payload.tools) && /\bstrict\b/i.test(err)) {
    const nextTools = payload.tools.map(t => {
      if (!isPlainObject(t)) return t;
      const copy = {...t};
      delete copy.strict;
      if (isPlainObject(copy.function)) {
        copy.function = {...copy.function};
        delete copy.function.strict;
      }
      return copy;
    });
    return {body: {...payload, tools: nextTools}, reason: "strip_tool_strict"};
  }

  return null;
}
