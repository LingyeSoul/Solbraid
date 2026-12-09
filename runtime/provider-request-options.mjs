import {applyGatewayEffort} from "./agent-model-options.mjs";
import {applyExtraBody, enforceMaxImages, interpolateDeep} from "./provider-quirks.mjs";

const protocols = ["openai_chat", "openai_responses", "anthropic_messages", "google_gemini"];
const protectedFields = new Set(["model", "messages", "input", "contents", "system", "systemInstruction", "instructions", "tools", "stream", "stream_options", "__proto__", "constructor", "prototype"]);
const object = value => value !== null && typeof value === "object" && !Array.isArray(value);
export function mergeRequestObjects(base, override) {
  const out = {...base};
  for (const [key, value] of Object.entries(override || {})) {
    if (["__proto__", "constructor", "prototype"].includes(key)) throw new Error("Invalid request parameter key");
    out[key] = object(value) ? mergeRequestObjects(object(out[key]) ? out[key] : {}, value) : structuredClone(value);
  }
  return out;
}

export function validateRequestOptions(options = {}) {
  if (!object(options)) throw new Error("请求参数必须为 JSON 对象");
  const streamMode = options.streamMode ?? "auto";
  if (!["auto", "stream", "non_stream"].includes(streamMode)) throw new Error("无效的输出传输模式");
  const parameters = options.parameters ?? {};
  const overrides = options.overrides ?? {};
  if (!object(parameters) || !object(overrides)) throw new Error("请求参数必须为 JSON 对象");
  const ranges = {temperature: [0, 2], topP: [0, 1], topK: [1, 2147483647], minP: [0, 1], maxOutputTokens: [1, 2147483647], frequencyPenalty: [-2, 2], presencePenalty: [-2, 2], seed: [-2147483648, 2147483647], thinkingBudget: [-1, 2147483647]};
  const integer = new Set(["topK", "maxOutputTokens", "seed", "thinkingBudget"]);
  for (const [key, range] of Object.entries(ranges)) {
    const v = parameters[key];
    if (v != null && (typeof v !== "number" || !Number.isFinite(v) || v < range[0] || v > range[1] || (integer.has(key) && !Number.isInteger(v)))) throw new Error(`参数 ${key} 超出允许范围`);
  }
  const enums = {reasoningEffort: ["none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"], verbosity: ["low", "medium", "high"], responseFormat: ["text", "json"], toolChoice: ["auto", "none", "required"], serviceTier: ["auto", "default", "flex", "priority", "ultrafast"]};
  for (const [key, values] of Object.entries(enums)) if (parameters[key] != null && !values.includes(parameters[key])) throw new Error(`无效的 ${key}`);
  for (const key of ["parallelToolCalls", "store", "includeThoughts"]) if (parameters[key] != null && typeof parameters[key] !== "boolean") throw new Error(`参数 ${key} 必须为布尔值`);
  if (parameters.stop != null && (!Array.isArray(parameters.stop) || parameters.stop.some(s => typeof s !== "string" || !s.length))) throw new Error("停止序列必须为非空字符串数组");
  const known = new Set([...Object.keys(ranges), ...Object.keys(enums), "parallelToolCalls", "store", "includeThoughts", "stop"]);
  for (const key of Object.keys(parameters)) if (!known.has(key)) throw new Error(`未知通用参数：${key}，请使用协议参数 JSON`);
  for (const [protocol, values] of Object.entries(overrides)) {
    if (!protocols.includes(protocol) || !object(values)) throw new Error("无效的协议参数 JSON");
    for (const key of Object.keys(values)) if (protectedFields.has(key)) throw new Error(`协议参数不能覆盖 ${key}`);
    mergeRequestObjects({}, values);
  }
  return {streamMode, parameters, overrides};
}

export function requestProtocol(url) {
  const path = new URL(url).pathname;
  if (path.endsWith("/chat/completions")) return "openai_chat";
  if (path.endsWith("/responses")) return "openai_responses";
  if (path.endsWith("/messages")) return "anthropic_messages";
  if (/\/models\/[^/]+:(?:streamGenerateContent|generateContent)$/.test(path)) return "google_gemini";
  return null;
}

/** Apply provider overrides after agent translation, to the actual upstream protocol. */
export function prepareProviderRequest(provider, address, payload, headers = {}, vars = {}) {
  const protocol = provider.protocol?.startsWith("plugin:") ? null : requestProtocol(address);
  const effectiveVars = {model: payload?.model || "", ...vars};
  let body = payload && typeof payload === "object" && provider.extraBody
    ? applyExtraBody(payload, provider.extraBody, effectiveVars)
    : payload;
  if (protocol && !object(body)) throw new Error("模型请求体必须为 JSON 对象");
  if (protocol) body = {...body}; // Preserve legacy defaults and leave plugin payloads unchanged.
  if (!protocol) return {url: address, body, headers, protocol, requestedStream: false};
  if (provider.maxImages > 0) body = enforceMaxImages(body, protocol, provider.maxImages);
  const options = validateRequestOptions(provider.requestOptions);
  const p = options.parameters;
  const gemini = protocol === "google_gemini", chat = protocol === "openai_chat", responses = protocol === "openai_responses", anthropic = protocol === "anthropic_messages";
  const url = new URL(address);
  const requestedStream = gemini ? url.pathname.endsWith(":streamGenerateContent") : payload.stream === true;
  const stream = options.streamMode === "auto" ? (provider.defaultStream ?? requestedStream) : options.streamMode === "stream";
  if (gemini) body.generationConfig = {...body.generationConfig};
  const gen = gemini ? body.generationConfig : body;
  const set = (key, value) => { if (value != null) gen[key] = value; };
  set("temperature", p.temperature);
  set(gemini ? "topP" : "top_p", p.topP);
  if (chat || anthropic || gemini) set(gemini ? "topK" : "top_k", p.topK);
  if (chat) set("min_p", p.minP);
  if (chat || gemini) {
    set(gemini ? "frequencyPenalty" : "frequency_penalty", p.frequencyPenalty);
    set(gemini ? "presencePenalty" : "presence_penalty", p.presencePenalty);
    set("seed", p.seed);
  }
  if (p.maxOutputTokens != null) {
    const limitKey = gemini ? "maxOutputTokens" : responses ? "max_output_tokens" : chat && (body.max_completion_tokens != null || /^(?:o[134](?:-|$)|gpt-5)/i.test(body.model || "")) ? "max_completion_tokens" : "max_tokens";
    if (chat) { delete body.max_tokens; delete body.max_completion_tokens; }
    set(limitKey, p.maxOutputTokens);
  }
  if (p.stop != null && !responses) set(gemini ? "stopSequences" : anthropic ? "stop_sequences" : "stop", p.stop);
  if (p.reasoningEffort != null) {
    body = applyGatewayEffort(body, protocol, p.reasoningEffort, body.model || decodeURIComponent(url.pathname));
  }
  if (p.thinkingBudget != null) {
    if (anthropic) {
      if (p.thinkingBudget !== 0 && p.thinkingBudget < 1024) throw new Error("Anthropic 思考预算必须为 0 或至少 1024 Token");
      body.thinking = p.thinkingBudget === 0 ? {type: "disabled"} : {type: "enabled", budget_tokens: p.thinkingBudget};
      if (body.output_config) { body.output_config = {...body.output_config}; delete body.output_config.effort; }
    } else if (gemini) {
      body.generationConfig.thinkingConfig = {...body.generationConfig.thinkingConfig, thinkingBudget: p.thinkingBudget};
      delete body.generationConfig.thinkingConfig.thinkingLevel;
    }
  }
  if (gemini && p.includeThoughts != null) body.generationConfig.thinkingConfig = {...body.generationConfig.thinkingConfig, includeThoughts: p.includeThoughts};
  if (responses && p.verbosity != null) body.text = {...body.text, verbosity: p.verbosity};
  if (p.responseFormat != null) {
    if (chat) body.response_format = {type: p.responseFormat === "json" ? "json_object" : "text"};
    if (responses) body.text = {...body.text, format: {type: p.responseFormat === "json" ? "json_object" : "text"}};
    if (gemini) { body.generationConfig.responseMimeType = p.responseFormat === "json" ? "application/json" : "text/plain"; delete body.generationConfig.responseSchema; delete body.generationConfig.responseJsonSchema; }
  }
  if (p.toolChoice != null) {
    if (anthropic) body.tool_choice = {type: p.toolChoice === "required" ? "any" : p.toolChoice};
    else if (gemini) body.toolConfig = {...body.toolConfig, functionCallingConfig: {...body.toolConfig?.functionCallingConfig, mode: {auto: "AUTO", none: "NONE", required: "ANY"}[p.toolChoice]}};
    else body.tool_choice = p.toolChoice;
  }
  if (p.parallelToolCalls != null) {
    if (chat || responses) body.parallel_tool_calls = p.parallelToolCalls;
    if (anthropic && body.tool_choice?.type !== "none") body.tool_choice = {...(body.tool_choice || {type: "auto"}), disable_parallel_tool_use: !p.parallelToolCalls};
  }
  if (chat || responses) { if (p.store != null) body.store = p.store; if (p.serviceTier != null) body.service_tier = p.serviceTier; }
  body = mergeRequestObjects(body, interpolateDeep(options.overrides[protocol], effectiveVars));
  if (chat) {
    const custom = options.overrides[protocol] || {};
    if (custom.max_tokens != null && custom.max_completion_tokens != null) throw new Error("不能同时设置 max_tokens 和 max_completion_tokens");
    if (custom.max_tokens != null) delete body.max_completion_tokens;
    if (custom.max_completion_tokens != null) delete body.max_tokens;
  }
  if (anthropic) {
    if (body.temperature > 1) throw new Error("Anthropic temperature 必须在 0–1 之间");
    if (body.thinking?.type === "enabled" && body.thinking.budget_tokens >= body.max_tokens) throw new Error("思考预算必须小于最大输出 Token 数");
  }
  if (gemini) {
    url.pathname = url.pathname.replace(/:(?:streamGenerateContent|generateContent)$/, stream ? ":streamGenerateContent" : ":generateContent");
    if (stream) url.searchParams.set("alt", "sse"); else if (url.searchParams.get("alt") === "sse") url.searchParams.delete("alt");
    delete body.stream; delete body.stream_options;
  } else {
    body.stream = stream;
    if (!stream) delete body.stream_options;
    else if (chat) body.stream_options = {...body.stream_options, include_usage: true};
  }
  return {url: url.toString(), body, headers: {...headers, Accept: stream ? "text/event-stream" : "application/json"}, protocol, requestedStream};
}
