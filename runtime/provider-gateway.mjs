import fs from "node:fs";
import dns from "node:dns/promises";
import http from "node:http";
import https from "node:https";
import tls from "node:tls";
import net, {isIP} from "node:net";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {Readable} from "node:stream";
import zlib from "node:zlib";
import {randomBytes, timingSafeEqual} from "node:crypto";
import {
  responsesToChatRequest, responsesToAnthropicRequest, responsesToGeminiRequest,
  anthropicToChatRequest, anthropicToResponsesRequest, anthropicToGeminiRequest,
  pipeChatToResponses, pipeAnthropicToResponses, pipeGeminiToResponses,
  pipeChatToAnthropic, pipeResponsesToAnthropic, pipeGeminiToAnthropic,
  chatToResponsesRequest, geminiToResponsesRequest, CompatibleResponseWriter, pipeResponsesToCompatible,
  ResponsesSseWriter, extractResponsesTools, collectAnthropicSeenToolIds, estimateRequestTokens,
  repairNativeAnthropicBody, normalizeNativeGeminiBody,
} from "./provider-translators.mjs";
import {recordUsageEvent as writeUsageEvent, redactUsageError} from "./usage-ledger.mjs";
import {readDownloadNetwork} from "./download-network.mjs";
import {applyGatewayEffort} from "./agent-model-options.mjs";
import {resolveProfilePaths} from "./profile-manager.mjs";
import {expandSessionImageReferences, profileSessionDirectory} from "./session-images.mjs";
import {providerApiRoot, normalizeProviderEndpoint, detectProviderEndpoint, probeModelProtocolMatrix, pickCheapestProbeModel} from "./provider-endpoints.mjs";
import {prepareProviderRequest, validateRequestOptions} from "./provider-request-options.mjs";
import {keepProviderConnectionAlive, canRetryProviderResponse, startProviderStream, createStreamIdleHeartbeat, providerErrorMessage} from "./provider-connection.mjs";
import {matchResponseTransport} from "./provider-response-format.mjs";
import {restoreGeminiRequestSignatures, protectGeminiResponse} from "./gemini-signatures.mjs";
import {callHostControl} from "./solbraid-ctl-client.mjs";
import {
  interpolateHeaders, isBothAuthRefused, unwrapBusinessErrorResponse,
  zhipuCodingFallbackUrl, pairedRegionAlternateUrl, maybeFixUnsupportedParamBody,
  isCustomToolRefusal, isAnthropicBetaRefusal, isHealableUpstreamError,
} from "./provider-quirks.mjs";
import {queryProviderBalance, isSameExactOrigin, keyMatchesProtocol} from "./provider-balance.mjs";
import {normalizeInputTypes} from "./model-input-types.mjs";
import {modelsDevCapability, warmModelsDevCatalog} from "./models-dev-catalog.mjs";

if (typeof process.getuid === "function" && process.getuid() === 0) throw new Error("Provider gateway must not run as root");
net.setDefaultAutoSelectFamilyAttemptTimeout?.(500);

function createUpstreamAgents() {
  const opts = {keepAlive: true, keepAliveMsecs: 15_000, maxSockets: 64, maxFreeSockets: 16, timeout: 0};
  const agents = {http: new http.Agent(opts), https: new https.Agent(opts)};
  for (const agent of Object.values(agents)) {
    const getName = agent.getName;
    agent.getName = function(options) {
      return getName.call(this, options) + "|" + (options.verifiedAddresses || "");
    };
  }
  return agents;
}

let upstreamAgents = createUpstreamAgents();

function resetUpstreamAgents() {
  const prev = upstreamAgents;
  upstreamAgents = createUpstreamAgents();
  cachedNetConfig = null;
  cachedNetConfigAt = 0;
  try { prev.http.destroy(); } catch {}
  try { prev.https.destroy(); } catch {}
}

function tuneUpstreamSocket(sock) {
  if (!sock || sock.destroyed) return;
  try { sock.setKeepAlive(true, 15_000); } catch {}
  try { sock.setNoDelay(true); } catch {}
}

function decodeNodeResponseStream(res, respHeaders) {
  const enc = String(res.headers["content-encoding"] || "").trim().toLowerCase();
  if (enc === "gzip" || enc === "x-gzip") {
    respHeaders.delete("content-encoding");
    respHeaders.delete("content-length");
    return res.pipe(zlib.createGunzip());
  }
  if (enc === "br") {
    respHeaders.delete("content-encoding");
    respHeaders.delete("content-length");
    return res.pipe(zlib.createBrotliDecompress());
  }
  if (enc === "deflate") {
    respHeaders.delete("content-encoding");
    respHeaders.delete("content-length");
    return res.pipe(zlib.createInflate());
  }
  return res;
}

function normalizeUpstreamTransportError(err) {
  if (!err || typeof err !== "object") return err;
  const code = String(err.code || "");
  const msg = String(err.message || "");
  if (code === "ECONNRESET" || code === "ERR_STREAM_PREMATURE_CLOSE" || code === "HPE_INVALID_EOF_STATE" || /socket hang up|premature close/i.test(msg)) {
    const wrapped = new TypeError("fetch failed", {cause: Object.assign(new Error(msg || "other side closed"), {code: "UND_ERR_SOCKET"})});
    wrapped.code = code || "UND_ERR_SOCKET";
    return wrapped;
  }
  return err;
}

function isRetryablePreHeaderError(err) {
  if (!err || clientAborted(null, err)) return false;
  const codes = new Set(["ECONNRESET", "ECONNABORTED", "ETIMEDOUT", "EAI_AGAIN", "ENOTFOUND", "ENETUNREACH", "EHOSTUNREACH", "EPIPE", "UND_ERR_SOCKET", "UND_ERR_CONNECT_TIMEOUT", "ERR_STREAM_PREMATURE_CLOSE"]);
  const cur = [err.code, err.cause?.code, err.cause?.cause?.code].filter(Boolean);
  if (cur.some(c => codes.has(String(c)))) return true;
  return /socket hang up|other side closed|unexpected eof|connection reset|ECONNRESET|ETIMEDOUT|EAI_AGAIN|EPIPE/i.test(String(err.message || ""));
}

function sleepAbortable(ms, signal) {
  if (!ms || ms <= 0) return Promise.resolve();
  return new Promise((resolve, reject) => {
    if (signal?.aborted) { reject(signal.reason || Object.assign(new Error("Aborted"), {name: "AbortError"})); return; }
    const onAbort = () => { clearTimeout(t); reject(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"})); };
    const t = setTimeout(() => { signal?.removeEventListener?.("abort", onAbort); resolve(); }, ms);
    t.unref?.();
    signal?.addEventListener?.("abort", onAbort, {once: true});
  });
}

const MAX_RPC = 8 * 1024 * 1024;
const MAX_HTTP = 32 * 1024 * 1024;
const PROTOCOLS = new Set(["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"]);
const PLUGIN_PROTOCOL_RE = /^plugin:([a-z0-9][a-z0-9._-]{1,47})$/i;

async function callPluginCtlBridge(action, params = {}, signal = null) {
  const reply = await callHostControl(action, params, {
    timeoutMs: 15_000,
    signal,
    saveScreenshotsToFile: false,
  });
  if (reply?.ok) return reply.data;
  throw new Error(reply?.error || "插件协议转换失败");
}

async function runPluginProtocolUpstream(provider, target, ingressBody, route, signal, model = ingressBody?.model || "") {
  const m = PLUGIN_PROTOCOL_RE.exec(String(target.protocol || ""));
  if (!m) throw new Error(`无效插件协议：${target.protocol}`);
  const translatorId = m[1].toLowerCase();
  let translated;
  try {
    translated = await callPluginCtlBridge("translateRequest", {
      translatorId,
      request: ingressBody,
      context: {baseUrl: target.baseUrl, route, model},
    }, signal);
  } catch (err) {
    const raw = err?.message || String(err);
    const wrapped = new Error(`插件协议「plugin:${translatorId}」不可用（所属插件可能已卸载、停用或处于安全模式）：${raw}`);
    wrapped.isFailover = true;
    wrapped.status = 503;
    throw wrapped;
  }
  const url = pluginRequestUrl(provider, target, translated);
  const reqBody = translated?.body !== undefined ? translated.body : translated;
  const extraHeaders = translated?.headers && typeof translated.headers === "object" ? translated.headers : {};
  for (const [name, value] of Object.entries(extraHeaders)) {
    if ((name.toLowerCase() === "host" || name === ":authority") && String(value).toLowerCase() !== new URL(url).host) {
      throw new Error("插件请求头与服务商地址不一致");
    }
  }
  const upstream = await fetchWithKeyPool(provider, url, reqBody, extraHeaders, signal, {model, protocol: target.protocol});
  return {translatorId, upstream};
}

export function pluginRequestUrl(provider, target, translated) {
  const address = String(translated?.url || translated?.path || "/chat/completions");
  const absolute = /^[a-z][a-z0-9+.-]*:/i.test(address);
  if (address !== address.trim() || address.includes("\\") || address.startsWith("//") ||
      (absolute && !isSameExactOrigin(address, provider.baseUrl))) {
    throw new Error("插件请求地址必须与服务商主地址同源");
  }
  const url = !translated?.url && !absolute
    ? new URL(joinUrl(target.baseUrl, address, provider.queryParams, false))
    : new URL(address, target.baseUrl.replace(/\/+$/, "") + "/");
  if (!isSameExactOrigin(url.href, provider.baseUrl) || url.hash) {
    throw new Error("插件请求地址必须与服务商主地址同源且不含凭据或片段");
  }
  return url.href;
}

function extractTranslatedPayload(out) {
  if (typeof out === "string") return {text: out, toolCalls: [], stopReason: "end_turn", usage: {inputTokens: 0, outputTokens: 0}};
  if (!out || typeof out !== "object") return {text: "", toolCalls: [], stopReason: "end_turn", usage: {inputTokens: 0, outputTokens: 0}};

  let text = "";
  const toolCalls = [];
  const pushTool = (id, name, rawArgs) => {
    const cleanName = String(name || "").trim();
    if (!cleanName) return;
    const callId = String(id || `call_${randomBytes(6).toString("hex")}`);
    let argsStr = "{}";
    let argsObj = {};
    if (typeof rawArgs === "string") {
      argsStr = rawArgs.trim() || "{}";
      try { const p = JSON.parse(argsStr); if (p && typeof p === "object") argsObj = p; } catch {}
    } else if (rawArgs && typeof rawArgs === "object") {
      argsObj = rawArgs;
      argsStr = JSON.stringify(rawArgs);
    }
    toolCalls.push({id: callId, name: cleanName, arguments: argsStr, input: argsObj});
  };

  if (typeof out.text === "string") text = out.text;
  else if (typeof out.output_text === "string") text = out.output_text;

  // OpenAI Chat Completions 风格
  const chatMsg = out.choices?.[0]?.message;
  if (chatMsg) {
    if (!text && typeof chatMsg.content === "string") text = chatMsg.content;
    if (Array.isArray(chatMsg.tool_calls)) {
      for (const tc of chatMsg.tool_calls) {
        pushTool(tc?.id, tc?.function?.name || tc?.name, tc?.function?.arguments ?? tc?.arguments ?? tc?.input);
      }
    }
  }
  // OpenAI Responses 风格（output 数组含 message / function_call）
  if (Array.isArray(out.output)) {
    for (const item of out.output) {
      if (item?.type === "function_call") {
        pushTool(item.call_id || item.id, item.name, item.arguments);
      } else if (item?.type === "message" && Array.isArray(item.content)) {
        const joined = item.content.filter(c => (c?.type === "output_text" || c?.type === "text") && typeof c.text === "string").map(c => c.text).join("");
        if (!text && joined) text = joined;
      }
    }
  }
  // Anthropic Messages 风格（content 数组含 text / tool_use）
  if (Array.isArray(out.content)) {
    const joined = out.content.filter(b => b?.type === "text" && typeof b.text === "string").map(b => b.text).join("");
    if (!text && joined) text = joined;
    for (const b of out.content) {
      if (b?.type === "tool_use") pushTool(b.id, b.name, b.input);
    }
  }
  // 顶层直接携带 tool_calls / toolCalls
  const directCalls = Array.isArray(out.tool_calls) ? out.tool_calls : (Array.isArray(out.toolCalls) ? out.toolCalls : []);
  if (toolCalls.length === 0 && directCalls.length > 0) {
    for (const tc of directCalls) {
      pushTool(tc?.id || tc?.call_id, tc?.function?.name || tc?.name, tc?.function?.arguments ?? tc?.arguments ?? tc?.input);
    }
  }

  const rawStop = String(out.stop_reason || out.finish_reason || out.choices?.[0]?.finish_reason || "").toLowerCase();
  const stopReason = rawStop === "max_tokens" || rawStop === "length" || out.status === "incomplete"
    ? "max_tokens"
    : toolCalls.length > 0 ? "tool_use"
      : (rawStop === "stop_sequence") ? "stop_sequence"
        : "end_turn";

  const u = out.usage && typeof out.usage === "object" ? out.usage : {};
  const inputTokens = Math.max(0, Number(u.input_tokens ?? u.prompt_tokens ?? u.inputTokens ?? 0) || 0);
  const outputTokens = Math.max(0, Number(u.output_tokens ?? u.completion_tokens ?? u.outputTokens ?? 0) || 0);
  return {text, toolCalls, stopReason, usage: {inputTokens, outputTokens}};
}

function extractTranslatedText(out) {
  return extractTranslatedPayload(out).text;
}

export function writeSynthesizedResponsesSse(res, model, translated) {
  const parsed = extractTranslatedPayload(translated);
  const respId = `resp_plug_${randomBytes(6).toString("hex")}`;
  const sendEv = (event, data) => res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
  startProviderStream(res);
  sendEv("response.created", {type: "response.created", response: {id: respId, status: "in_progress", model, output: []}});
  const finalOutput = [];
  let outIdx = 0;

  if (parsed.text || parsed.toolCalls.length === 0) {
    const msgId = `msg_plug_${randomBytes(6).toString("hex")}`;
    sendEv("response.output_item.added", {type: "response.output_item.added", output_index: outIdx, item: {id: msgId, type: "message", status: "in_progress", role: "assistant", content: []}});
    sendEv("response.content_part.added", {type: "response.content_part.added", item_id: msgId, output_index: outIdx, content_index: 0, part: {type: "output_text", text: "", annotations: []}});
    if (parsed.text) sendEv("response.output_text.delta", {type: "response.output_text.delta", item_id: msgId, output_index: outIdx, content_index: 0, delta: parsed.text});
    sendEv("response.output_text.done", {type: "response.output_text.done", item_id: msgId, output_index: outIdx, content_index: 0, text: parsed.text});
    const finalMsg = {id: msgId, type: "message", status: "completed", role: "assistant", content: [{type: "output_text", text: parsed.text, annotations: []}]};
    sendEv("response.output_item.done", {type: "response.output_item.done", output_index: outIdx, item: finalMsg});
    finalOutput.push(finalMsg);
    outIdx += 1;
  }

  for (const tc of parsed.toolCalls) {
    const itemId = `fc_plug_${randomBytes(6).toString("hex")}`;
    const fcInit = {id: itemId, type: "function_call", status: "in_progress", call_id: tc.id, name: tc.name, arguments: ""};
    sendEv("response.output_item.added", {type: "response.output_item.added", output_index: outIdx, item: fcInit});
    if (tc.arguments) {
      sendEv("response.function_call_arguments.delta", {type: "response.function_call_arguments.delta", item_id: itemId, output_index: outIdx, delta: tc.arguments});
    }
    sendEv("response.function_call_arguments.done", {type: "response.function_call_arguments.done", item_id: itemId, output_index: outIdx, arguments: tc.arguments});
    const fcDone = {id: itemId, type: "function_call", status: "completed", call_id: tc.id, name: tc.name, arguments: tc.arguments};
    sendEv("response.output_item.done", {type: "response.output_item.done", output_index: outIdx, item: fcDone});
    finalOutput.push(fcDone);
    outIdx += 1;
  }

  const outTok = parsed.usage.outputTokens || Math.max(1, Math.ceil((parsed.text.length + parsed.toolCalls.reduce((n, t) => n + t.arguments.length, 0)) / 3));
  const status = parsed.stopReason === "max_tokens" ? "incomplete" : "completed";
  const usageObj = {input_tokens: parsed.usage.inputTokens, output_tokens: outTok, total_tokens: parsed.usage.inputTokens + outTok};
  const type = status === "incomplete" ? "response.incomplete" : "response.completed";
  sendEv(type, {
    type,
    response: {id: respId, status, model, output: finalOutput, usage: usageObj,
      ...(status === "incomplete" ? {incomplete_details: {reason: translated?.incomplete_details?.reason || "max_output_tokens"}} : {})},
  });
  res.end();
  return parsed;
}

function writeSynthesizedAnthropicSse(res, model, translated) {
  const parsed = extractTranslatedPayload(translated);
  const msgId = `msg_plug_${randomBytes(6).toString("hex")}`;
  const sendEv = (event, data) => res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
  startProviderStream(res);
  sendEv("message_start", {
    type: "message_start",
    message: {id: msgId, type: "message", role: "assistant", model, content: [], stop_reason: null, usage: {input_tokens: parsed.usage.inputTokens, output_tokens: 0}},
  });
  let blockIdx = 0;

  if (parsed.text || parsed.toolCalls.length === 0) {
    sendEv("content_block_start", {type: "content_block_start", index: blockIdx, content_block: {type: "text", text: ""}});
    if (parsed.text) sendEv("content_block_delta", {type: "content_block_delta", index: blockIdx, delta: {type: "text_delta", text: parsed.text}});
    sendEv("content_block_stop", {type: "content_block_stop", index: blockIdx});
    blockIdx += 1;
  }

  for (const tc of parsed.toolCalls) {
    sendEv("content_block_start", {type: "content_block_start", index: blockIdx, content_block: {type: "tool_use", id: tc.id, name: tc.name, input: {}}});
    if (tc.arguments) {
      sendEv("content_block_delta", {type: "content_block_delta", index: blockIdx, delta: {type: "input_json_delta", partial_json: tc.arguments}});
    }
    sendEv("content_block_stop", {type: "content_block_stop", index: blockIdx});
    blockIdx += 1;
  }

  const outTok = parsed.usage.outputTokens || Math.max(1, Math.ceil((parsed.text.length + parsed.toolCalls.reduce((n, t) => n + t.arguments.length, 0)) / 3));
  sendEv("message_delta", {type: "message_delta", delta: {stop_reason: parsed.stopReason, stop_sequence: null}, usage: {output_tokens: outTok}});
  sendEv("message_stop", {type: "message_stop"});
  res.end();
  return parsed;
}
const AUTH_MODES = new Set(["bearer", "x-api-key", "x-goog-api-key", "api-key", "none"]);
const AUTH_HEADER_KEYS = new Set(["authorization", "x-api-key", "x-goog-api-key", "api-key", "x-solbraid-client"]);

let cachedNetConfig = null;
let cachedNetConfigAt = 0;

async function syncGatewayProxyEnv() {
  const now = Date.now();
  if (cachedNetConfig && now - cachedNetConfigAt < 10_000) return cachedNetConfig;
  try {
    const cfg = await readDownloadNetwork();
    cachedNetConfig = cfg;
    cachedNetConfigAt = now;
    if (cfg.proxyMode === "none") {
      delete process.env.HTTP_PROXY;
      delete process.env.HTTPS_PROXY;
      delete process.env.http_proxy;
      delete process.env.https_proxy;
    } else if (cfg.proxyUrl) {
      process.env.HTTP_PROXY = cfg.proxyUrl;
      process.env.HTTPS_PROXY = cfg.proxyUrl;
      process.env.http_proxy = cfg.proxyUrl;
      process.env.https_proxy = cfg.proxyUrl;
    }
    return cfg;
  } catch {
    return null;
  }
}

function resolveEffectiveProxyUrl(targetUrl, cfg, providerProxyOverride = "") {
  const override = String(providerProxyOverride || "").trim();
  if (override.toLowerCase() === "direct" || override.toLowerCase() === "none") return "";
  if (override) return override;
  if (cfg?.proxyMode === "none") return "";
  if (isPrivateHost(targetUrl.hostname)) return "";
  const raw = String(
    cfg?.proxyUrl ||
    (targetUrl.protocol === "https:" ? (process.env.HTTPS_PROXY || process.env.https_proxy) : (process.env.HTTP_PROXY || process.env.http_proxy)) ||
    process.env.ALL_PROXY || process.env.all_proxy || "",
  ).trim();
  if (!raw) return "";
  const noProxy = String(process.env.NO_PROXY || process.env.no_proxy || "").trim();
  if (noProxy) {
    const host = targetUrl.hostname.toLowerCase();
    for (const rule of noProxy.split(",").map(s => s.trim().toLowerCase()).filter(Boolean)) {
      if (rule === "*" || host === rule || (rule.startsWith(".") && host.endsWith(rule)) || host.endsWith("." + rule)) {
        return "";
      }
    }
  }
  return raw;
}

function readSocketBytes(sock, count, signal) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let got = 0;
    const onAbort = () => { cleanup(); sock.destroy(); reject(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"})); };
    const onData = chunk => {
      chunks.push(chunk);
      got += chunk.length;
      if (got >= count) {
        const buf = Buffer.concat(chunks);
        cleanup();
        if (buf.length > count) sock.unshift(buf.subarray(count));
        resolve(buf.subarray(0, count));
      }
    };
    const onErr = err => { cleanup(); reject(err); };
    const onClose = () => { cleanup(); reject(new Error("Proxy connection closed unexpectedly")); };
    const cleanup = () => {
      sock.off("data", onData);
      sock.off("error", onErr);
      sock.off("close", onClose);
      signal?.removeEventListener?.("abort", onAbort);
    };
    if (signal?.aborted) { onAbort(); return; }
    signal?.addEventListener?.("abort", onAbort, {once: true});
    sock.on("data", onData);
    sock.once("error", onErr);
    sock.once("close", onClose);
  });
}

async function openSocks5Tunnel(proxyUrl, targetHost, targetPort, signal) {
  const pHost = proxyUrl.hostname;
  const pPort = Number(proxyUrl.port) || 1080;
  const sock = await new Promise((resolve, reject) => {
    const s = net.connect({host: pHost, port: pPort});
    const onAbort = () => { s.destroy(); reject(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"})); };
    const cleanup = () => { s.off("error", onErr); signal?.removeEventListener?.("abort", onAbort); };
    const onErr = err => { cleanup(); reject(err); };
    if (signal?.aborted) { onAbort(); return; }
    signal?.addEventListener?.("abort", onAbort, {once: true});
    s.once("error", onErr);
    s.once("connect", () => { tuneUpstreamSocket(s); cleanup(); resolve(s); });
  });
  try {
    const user = proxyUrl.username ? decodeURIComponent(proxyUrl.username) : "";
    const pass = proxyUrl.password ? decodeURIComponent(proxyUrl.password) : "";
    const hasAuth = Boolean(user || pass);
    sock.write(Buffer.from(hasAuth ? [0x05, 0x02, 0x00, 0x02] : [0x05, 0x01, 0x00]));
    const greet = await readSocketBytes(sock, 2, signal);
    if (greet[0] !== 0x05) throw new Error("SOCKS5 代理协议响应无效");
    if (greet[1] === 0x02) {
      const uBuf = Buffer.from(user, "utf8").subarray(0, 255);
      const pBuf = Buffer.from(pass, "utf8").subarray(0, 255);
      sock.write(Buffer.concat([Buffer.from([0x01, uBuf.length]), uBuf, Buffer.from([pBuf.length]), pBuf]));
      const authRep = await readSocketBytes(sock, 2, signal);
      if (authRep[1] !== 0x00) throw new Error("SOCKS5 代理鉴权失败");
    } else if (greet[1] !== 0x00) {
      throw new Error(`SOCKS5 代理拒绝认证方式 (0x${greet[1].toString(16)})`);
    }
    const hostBuf = Buffer.from(targetHost, "utf8");
    if (hostBuf.length > 255) throw new Error("目标域名过长");
    const reqBuf = Buffer.alloc(7 + hostBuf.length);
    reqBuf[0] = 0x05; reqBuf[1] = 0x01; reqBuf[2] = 0x00; reqBuf[3] = 0x03;
    reqBuf[4] = hostBuf.length;
    hostBuf.copy(reqBuf, 5);
    reqBuf.writeUInt16BE(targetPort, 5 + hostBuf.length);
    sock.write(reqBuf);
    const repHead = await readSocketBytes(sock, 4, signal);
    if (repHead[0] !== 0x05 || repHead[1] !== 0x00) {
      throw new Error(`SOCKS5 代理建连失败 (code=${repHead[1]})`);
    }
    if (repHead[3] === 0x01) await readSocketBytes(sock, 6, signal);
    else if (repHead[3] === 0x04) await readSocketBytes(sock, 18, signal);
    else if (repHead[3] === 0x03) {
      const lenB = await readSocketBytes(sock, 1, signal);
      await readSocketBytes(sock, lenB[0] + 2, signal);
    }
    return sock;
  } catch (err) {
    sock.destroy();
    throw err;
  }
}

async function openHttpConnectTunnel(proxyUrl, targetHost, targetPort, signal) {
  const isHttpsProxy = proxyUrl.protocol === "https:";
  const pHost = proxyUrl.hostname;
  const pPort = Number(proxyUrl.port) || (isHttpsProxy ? 443 : 8080);
  const proxyAuth = (proxyUrl.username || proxyUrl.password)
    ? "Basic " + Buffer.from(`${decodeURIComponent(proxyUrl.username)}:${decodeURIComponent(proxyUrl.password)}`, "utf8").toString("base64")
    : "";
  return await new Promise((resolve, reject) => {
    let settled = false;
    const finish = (err, sock) => {
      if (settled) return;
      settled = true;
      signal?.removeEventListener?.("abort", onAbort);
      if (err) reject(err); else resolve(sock);
    };
    const mod = isHttpsProxy ? https : http;
    const headers = {Host: `${targetHost}:${targetPort}`};
    if (proxyAuth) headers["Proxy-Authorization"] = proxyAuth;
    const req = mod.request({host: pHost, port: pPort, method: "CONNECT", path: `${targetHost}:${targetPort}`, headers, agent: false});
    const onAbort = () => { req.destroy(); finish(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"})); };
    if (signal?.aborted) { onAbort(); return; }
    signal?.addEventListener?.("abort", onAbort, {once: true});
    req.on("connect", (res, socket, head) => {
      if (res.statusCode !== 200) {
        socket.destroy();
        finish(new Error(`HTTP 代理 CONNECT 失败 (HTTP ${res.statusCode})`));
        return;
      }
      if (head && head.length > 0) socket.unshift(head);
      tuneUpstreamSocket(socket);
      finish(null, socket);
    });
    req.on("error", err => finish(err));
    req.end();
  });
}

async function proxiedFetch(urlStr, init, proxyRaw) {
  const target = new URL(urlStr);
  const proxy = new URL(proxyRaw);
  const proto = proxy.protocol.toLowerCase();
  const isTargetHttps = target.protocol === "https:";
  const connectHost = init.records?.[0].address || target.hostname.replace(/^\[|\]$/g, "");
  const targetPort = Number(target.port) || (isTargetHttps ? 443 : 80);
  const method = String(init.method || "GET").toUpperCase();
  const headers = {...(init.headers || {})};
  const bodyBuf = init.body == null ? null : (Buffer.isBuffer(init.body) ? init.body : Buffer.from(String(init.body), "utf8"));
  if (bodyBuf && !Object.keys(headers).some(k => k.toLowerCase() === "content-length")) {
    headers["Content-Length"] = String(bodyBuf.length);
  }
  const signal = init.signal;
  if (signal?.aborted) throw (signal.reason || Object.assign(new Error("Aborted"), {name: "AbortError"}));

  const insecureTls = Boolean(init.transportOpts?.insecureTls);
  if (init.transportOpts?.forceHttp1 && !Object.keys(headers).some(k => k.toLowerCase() === "connection")) {
    headers["Connection"] = "close";
  }

  let reqMod;
  let reqOpts;
  if (proto === "socks5:" || proto === "socks5h:" || proto === "socks:") {
    const rawSock = await openSocks5Tunnel(proxy, connectHost, targetPort, signal);
    const transportSock = isTargetHttps
      ? tls.connect({socket: rawSock, host: target.hostname, servername: isIP(target.hostname) ? undefined : target.hostname, ...(insecureTls ? {rejectUnauthorized: false} : {})})
      : rawSock;
    reqMod = isTargetHttps ? https : http;
    reqOpts = {
      method,
      hostname: target.hostname,
      port: targetPort,
      path: `${target.pathname}${target.search}`,
      headers,
      createConnection: () => transportSock,
    };
  } else if (proto === "http:" || proto === "https:") {
    if (isTargetHttps) {
      const rawSock = await openHttpConnectTunnel(proxy, isIP(connectHost) === 6 ? `[${connectHost}]` : connectHost, targetPort, signal);
      const tlsSock = tls.connect({socket: rawSock, host: target.hostname, servername: isIP(target.hostname) ? undefined : target.hostname, ...(insecureTls ? {rejectUnauthorized: false} : {})});
      reqMod = https;
      reqOpts = {
        method,
        hostname: target.hostname,
        port: targetPort,
        path: `${target.pathname}${target.search}`,
        headers,
        createConnection: () => tlsSock,
      };
    } else {
      const isHttpsProxy = proto === "https:";
      reqMod = isHttpsProxy ? https : http;
      const pHeaders = {...headers, Host: target.host};
      if (proxy.username || proxy.password) {
        pHeaders["Proxy-Authorization"] = "Basic " + Buffer.from(`${decodeURIComponent(proxy.username)}:${decodeURIComponent(proxy.password)}`, "utf8").toString("base64");
      }
      reqOpts = {
        method,
        hostname: proxy.hostname,
        port: Number(proxy.port) || (isHttpsProxy ? 443 : 8080),
        path: (() => {
          const proxyTarget = new URL(target);
          if (init.records) proxyTarget.hostname = isIP(connectHost) === 6 ? `[${connectHost}]` : connectHost;
          return proxyTarget.href;
        })(),
        headers: pHeaders,
        agent: false,
      };
    }
  } else {
    throw new Error(`不支持的代理协议：${proxy.protocol}`);
  }

  return await new Promise((resolve, reject) => {
    let settled = false;
    const req = reqMod.request(reqOpts, res => {
      signal?.removeEventListener?.("abort", onAbortReq);
      req.setTimeout(0);
      if (settled) return;
      settled = true;
      const status = res.statusCode || 502;
      const respHeaders = new Headers();
      for (const [k, v] of Object.entries(res.headers)) {
        if (Array.isArray(v)) {
          for (const item of v) respHeaders.append(k, item);
        } else if (v !== undefined) {
          respHeaders.set(k, String(v));
        }
      }
      const noBody = status === 204 || status === 205 || status === 304 || method === "HEAD";
      if (noBody) res.resume();
      const bodyStream = noBody ? null : decodeNodeResponseStream(res, respHeaders);
      const onAbortStream = () => {
        const reason = signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"});
        res.destroy(reason);
        if (bodyStream && bodyStream !== res) bodyStream.destroy(reason);
      };
      signal?.addEventListener?.("abort", onAbortStream, {once: true});
      res.once("close", () => signal?.removeEventListener?.("abort", onAbortStream));
      resolve(new Response(bodyStream ? Readable.toWeb(bodyStream) : null, {status, statusText: res.statusMessage || "", headers: respHeaders}));
    });
    req.once("socket", tuneUpstreamSocket);
    req.setTimeout(30_000, () => {
      if (settled) return;
      req.destroy(Object.assign(new Error("Upstream proxy request timeout"), {code: "ETIMEDOUT"}));
    });
    const onAbortReq = () => {
      if (settled) return;
      settled = true;
      req.destroy();
      reject(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"}));
    };
    signal?.addEventListener?.("abort", onAbortReq, {once: true});
    req.once("error", err => {
      signal?.removeEventListener?.("abort", onAbortReq);
      if (settled) return;
      settled = true;
      reject(normalizeUpstreamTransportError(err));
    });
    if (bodyBuf && bodyBuf.length > 0) req.write(bodyBuf);
    req.end();
  });
}

async function directHttpFetch(urlStr, init, netCfg, freshSocket = false) {
  const target = new URL(urlStr);
  const isHttps = target.protocol === "https:";
  const method = String(init.method || "GET").toUpperCase();
  const headers = {...(init.headers || {})};
  const bodyBuf = init.body == null ? null : (Buffer.isBuffer(init.body) ? init.body : Buffer.from(String(init.body), "utf8"));
  if (bodyBuf && !Object.keys(headers).some(k => k.toLowerCase() === "content-length")) {
    headers["Content-Length"] = String(bodyBuf.length);
  }
  const signal = init.signal;
  if (signal?.aborted) throw (signal.reason || Object.assign(new Error("Aborted"), {name: "AbortError"}));
  const insecureTls = Boolean(init.transportOpts?.insecureTls);
  const forceHttp1 = Boolean(init.transportOpts?.forceHttp1);
  if (forceHttp1 && !Object.keys(headers).some(k => k.toLowerCase() === "connection")) {
    headers["Connection"] = "close";
  }
  const reqMod = isHttps ? https : http;
  const reqOpts = {
    method,
    hostname: target.hostname.replace(/^\[|\]$/g, ""),
    ...(init.records ? {lookup: pinnedLookup(init.records), verifiedAddresses: init.records.map(r => r.address).sort().join(",")} : {}),
    ...(isHttps && !isIP(target.hostname.replace(/^\[|\]$/g, "")) ? {servername: target.hostname} : {}),
    port: Number(target.port) || (isHttps ? 443 : 80),
    path: `${target.pathname}${target.search}`,
    headers,
    agent: (freshSocket || insecureTls || forceHttp1) ? false : (isHttps ? upstreamAgents.https : upstreamAgents.http),
    ...(isHttps && insecureTls ? {rejectUnauthorized: false} : {}),
    ...(netCfg?.preferIpv4 ? {family: 4} : {}),
  };
  try {
    return await new Promise((resolve, reject) => {
      let settled = false;
      const req = reqMod.request(reqOpts, res => {
        signal?.removeEventListener?.("abort", onAbortReq);
        if (settled) return;
        settled = true;
        const status = res.statusCode || 502;
        const respHeaders = new Headers();
        for (const [k, v] of Object.entries(res.headers)) {
          if (Array.isArray(v)) {
            for (const item of v) respHeaders.append(k, item);
          } else if (v !== undefined) {
            respHeaders.set(k, String(v));
          }
        }
        const noBody = status === 204 || status === 205 || status === 304 || method === "HEAD";
        if (noBody) res.resume();
        const bodyStream = noBody ? null : decodeNodeResponseStream(res, respHeaders);
        const onAbortStream = () => {
          const reason = signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"});
          res.destroy(reason);
          if (bodyStream && bodyStream !== res) bodyStream.destroy(reason);
        };
        signal?.addEventListener?.("abort", onAbortStream, {once: true});
        res.once("close", () => signal?.removeEventListener?.("abort", onAbortStream));
        resolve(new Response(bodyStream ? Readable.toWeb(bodyStream) : null, {status, statusText: res.statusMessage || "", headers: respHeaders}));
      });
      req.once("socket", tuneUpstreamSocket);
      const onAbortReq = () => {
        if (settled) return;
        settled = true;
        req.destroy();
        reject(signal?.reason || Object.assign(new Error("Aborted"), {name: "AbortError"}));
      };
      signal?.addEventListener?.("abort", onAbortReq, {once: true});
      req.once("error", err => {
        signal?.removeEventListener?.("abort", onAbortReq);
        if (settled) return;
        settled = true;
        const normalized = normalizeUpstreamTransportError(err);
        if (req.reusedSocket) normalized._reusedSocket = true;
        reject(normalized);
      });
      if (bodyBuf && bodyBuf.length > 0) req.write(bodyBuf);
      req.end();
    });
  } catch (err) {
    // RFC 9110: 复用长连接在服务端刚关闭时出现 reset/EOF，立即透明新建连接重发一次
    if (err?._reusedSocket && !freshSocket && !signal?.aborted) {
      return await directHttpFetch(urlStr, init, netCfg, true);
    }
    throw err;
  }
}

function safeDecodeUri(value) {
  try {
    return decodeURI(String(value || ""));
  } catch {
    return String(value || "");
  }
}

/** 安全上游请求：支持 HTTP/HTTPS/SOCKS5 代理隧道、TCP Keep-Alive、陈旧连接自愈与远端瞬时断连重试，禁止跨源/降级/内网重定向。 */
export async function safeFetch(url, init = {}, maxRedirects = 3) {
  const netCfg = await syncGatewayProxyEnv();
  let currentUrl = String(url);
  const initialParsed = new URL(currentUrl);
  const initialWasPrivate = isPrivateHost(initialParsed.hostname);
  let headers = {...(init.headers || {})};
  const transportOpts = init.transportOpts || null;
  let effectiveSignal = init.signal;
  if (transportOpts?.timeoutSec > 0) {
    const tSig = AbortSignal.timeout(transportOpts.timeoutSec * 1000);
    effectiveSignal = effectiveSignal ? AbortSignal.any([effectiveSignal, tSig]) : tSig;
  }
  const initWithSignal = effectiveSignal === init.signal ? init : {...init, signal: effectiveSignal};
  for (let hop = 0; hop <= maxRedirects; hop++) {
    const parsedNow = new URL(currentUrl);
    if (safeDecodeUri(parsedNow.pathname).includes(localToken) || currentUrl.includes(localToken) || [...parsedNow.searchParams].flat().some(v => v.includes(localToken)) ||
        Object.entries(headers).flat().some(v => String(v).includes(localToken))) {
      throw new Error("Local gateway credential in outbound request");
    }
    const proxyUrl = resolveEffectiveProxyUrl(parsedNow, netCfg, transportOpts?.proxyUrl || "");
    let records = null;
    if (proxyUrl) {
      if (!initialWasPrivate) {
        const bareHost = parsedNow.hostname.replace(/^\[|\]$/g, "");
        if (isPrivateHost(bareHost) || (isIP(bareHost) && !isPublicAddress(bareHost))) {
          throw new Error("Public provider resolved to a non-public address");
        }
      }
    } else {
      records = initialWasPrivate && isPrivateHost(parsedNow.hostname)
        ? null : await publicAddresses(parsedNow.hostname);
    }
    const remoteMaxRetries = isPrivateHost(parsedNow.hostname) ? 0 : 2;
    let resp;
    for (let netAttempt = 0; netAttempt <= remoteMaxRetries; netAttempt++) {
      try {
        resp = proxyUrl
          ? await proxiedFetch(currentUrl, {...initWithSignal, headers, records}, proxyUrl)
          : await directHttpFetch(currentUrl, {...initWithSignal, headers, records}, netCfg, netAttempt > 0);
        break;
      } catch (err) {
        if (netAttempt >= remoteMaxRetries || effectiveSignal?.aborted || !isRetryablePreHeaderError(err)) throw err;
        await sleepAbortable(netAttempt === 0 ? 1200 : 3000, effectiveSignal);
      }
    }
    if (resp.status >= 300 && resp.status < 400) {
      const loc = resp.headers.get("location");
      resp.body?.cancel?.().catch(() => {});
      if (init.redirect === "error") throw new Error("Upstream redirect blocked");
      if (!loc || hop === maxRedirects) return resp;
      const prev = new URL(currentUrl);
      const next = new URL(loc, prev);
      if (next.username || next.password) {
        throw new Error("Upstream redirect must not contain credentials");
      }
      if (prev.protocol === "https:" && next.protocol !== "https:") {
        throw new Error("Upstream redirect must not downgrade HTTPS to HTTP");
      }
      if (!initialWasPrivate && isPrivateHost(next.hostname)) {
        throw new Error("Upstream redirect to private/loopback host is blocked");
      }
      validateUrl(next.origin + next.pathname, true);
      if (next.origin !== prev.origin) {
        const stripped = {};
        for (const [k, v] of Object.entries(headers)) {
          if (!AUTH_HEADER_KEYS.has(k.toLowerCase())) stripped[k] = v;
        }
        headers = stripped;
      }
      currentUrl = next.toString();
      continue;
    }
    return resp;
  }
  throw new Error("Upstream redirect limit exceeded");
}

const providers = new Map();
const routingGroups = new Map();
const keyCooldowns = new Map();       // `${providerId}:${keyIdx}` -> untilMs
const keyCursors = new Map();         // providerId -> next index
const groupCursors = new Map();       // groupId -> next index
const sessionRouteAffinity = new Map(); // `${groupId}:${sessionId}` -> pinned target index (LRU <= 512)
const learnedAnthropicAuth = new Map(); // providerId -> "bearer" | "x-api-key"
const learnedZhipuCoding = new Set();   // providerId using /api/coding/paas/v4
const learnedStateFile = path.join(process.env.HOME || "/home/agent", ".galiais", "provider-learned.json");

function loadLearnedState() {
  try {
    const raw = JSON.parse(fs.readFileSync(learnedStateFile, "utf8"));
    if (raw?.anthropicAuth && typeof raw.anthropicAuth === "object") {
      for (const [k, v] of Object.entries(raw.anthropicAuth)) {
        if (v === "bearer" || v === "x-api-key") learnedAnthropicAuth.set(k, v);
      }
    }
    if (Array.isArray(raw?.zhipuCoding)) {
      for (const id of raw.zhipuCoding) if (typeof id === "string" && id) learnedZhipuCoding.add(id);
    }
  } catch {}
}

function saveLearnedState() {
  try {
    fs.mkdirSync(path.dirname(learnedStateFile), {recursive: true, mode: 0o700});
    const payload = {
      anthropicAuth: Object.fromEntries(learnedAnthropicAuth.entries()),
      zhipuCoding: [...learnedZhipuCoding],
    };
    fs.writeFileSync(learnedStateFile, JSON.stringify(payload), {mode: 0o600});
  } catch {}
}

function setLearnedAnthropicAuth(providerId, mode) {
  if (!providerId || (mode !== "bearer" && mode !== "x-api-key")) return;
  if (learnedAnthropicAuth.get(providerId) === mode) return;
  learnedAnthropicAuth.set(providerId, mode);
  saveLearnedState();
}

function setLearnedZhipuCoding(providerId) {
  if (!providerId || learnedZhipuCoding.has(providerId)) return;
  learnedZhipuCoding.add(providerId);
  saveLearnedState();
}

loadLearnedState();

let localToken = randomBytes(32).toString("hex");
const codexRouteFile = path.join(process.env.HOME || "/home/agent", ".galiais", "codex-routes.json");
const threadIdPattern = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
const isThreadId = value => typeof value === "string" && threadIdPattern.test(value);
let storedCodexRoutes;
let codexRouteWrite = Promise.resolve();

function indexCodexRoutes(records) {
  const scopes = new Map();
  for (const [id, record] of Object.entries(records)) {
    if (!isThreadId(id) || !isThreadId(record?.scope) || typeof record.providerId !== "string" ||
        !/^[a-z0-9_-]{1,64}$/i.test(record.providerId) || typeof record.model !== "string" || !record.model.trim()) {
      throw new Error("Codex 会话服务商配置无效");
    }
    if (scopes.has(record.scope)) throw new Error("Codex 会话的路由标识重复");
    scopes.set(record.scope, record);
  }
  return {records, scopes};
}

function readCodexRoutes() {
  if (!storedCodexRoutes) {
    storedCodexRoutes = fs.promises.readFile(codexRouteFile, "utf8")
      .then(raw => {
        const records = JSON.parse(raw);
        if (!records || typeof records !== "object" || Array.isArray(records)) throw new Error("Codex 会话服务商配置无效");
        return indexCodexRoutes(records);
      }, error => {
        if (error.code !== "ENOENT") throw error;
        return indexCodexRoutes({});
      }).catch(error => { storedCodexRoutes = undefined; throw error; });
  }
  return storedCodexRoutes;
}

function changeCodexRoute({threadId, scope, providerId, model, parentId, serviceTier, effort, patchOptionsOnly = false, expectedProviderId = null}, remove = false) {
  if (!isThreadId(threadId) || (scope !== undefined && !isThreadId(scope)) || (parentId !== undefined && !isThreadId(parentId))) {
    throw new Error("Codex 线程标识无效");
  }
  const write = codexRouteWrite.then(async () => {
    const {records} = await readCodexRoutes();
    const previous = records[threadId];
    if (parentId !== undefined) {
      if (previous) return previous;
      const parent = records[parentId];
      if (!parent) return {};
      providerId = parent.providerId;
      model = parent.model;
      serviceTier = parent.serviceTier;
      effort = parent.effort;
    }
    if (patchOptionsOnly && !remove) {
      if (!previous) return {skipped: true, reason: "no_route"};
      if (expectedProviderId && previous.providerId !== expectedProviderId) {
        return {skipped: true, stale: true, providerId: previous.providerId};
      }
      providerId = previous.providerId;
      model = previous.model;
      scope = previous.scope;
    }
    if (remove && !previous) return {};
    const next = {...records};
    if (remove) delete next[threadId];
    else {
      const cleanTier = serviceTier === undefined ? (previous?.serviceTier ?? null) : (typeof serviceTier === "string" && serviceTier.trim() ? serviceTier.trim() : null);
      const cleanEffort = effort === undefined ? (previous?.effort ?? null) : (typeof effort === "string" && effort.trim() ? effort.trim() : null);
      const record = {
        scope: previous?.scope || scope || threadId,
        providerId: providerId ?? previous?.providerId,
        model: model ?? previous?.model,
        ...(cleanTier ? {serviceTier: cleanTier} : {}),
        ...(cleanEffort ? {effort: cleanEffort} : {}),
      };
      if (
        previous?.providerId === record.providerId &&
        previous?.model === record.model &&
        (previous?.serviceTier || null) === (record.serviceTier || null) &&
        (previous?.effort || null) === (record.effort || null)
      ) return previous;
      next[threadId] = record;
    }
    const indexed = indexCodexRoutes(next);
    await fs.promises.mkdir(path.dirname(codexRouteFile), {recursive: true, mode: 0o700});
    const tmp = codexRouteFile + "." + randomBytes(8).toString("hex");
    try {
      await fs.promises.writeFile(tmp, JSON.stringify(next), {flag: "wx", mode: 0o600});
      await fs.promises.rename(tmp, codexRouteFile);
    } finally {
      await fs.promises.rm(tmp, {force: true});
    }
    storedCodexRoutes = Promise.resolve(indexed);
    return next[threadId] || {};
  });
  codexRouteWrite = write.catch(() => {});
  return write;
}
let server = null;
let port = 0;
let closing = false;
let initialized = false;

function isPrivateHost(host) {
  const lower = String(host || "").toLowerCase().replace(/^\[|\]$/g, "");
  if (isIP(lower) === 6) return /^(?:f[cd]|fe[89ab])/i.test(lower) || lower === "::1";
  if (lower === "localhost" || lower === "::1" || lower === "[::1]" || lower.endsWith(".local")) return true;
  if (isIP(lower) !== 4) return false;
  const [first, second] = lower.split(".").map(Number);
  return first === 127 || first === 10 || (first === 192 && second === 168) || (first === 172 && second >= 16 && second <= 31) || (first === 100 && second >= 64 && second <= 127);
}

const reservedV4 = new net.BlockList();
for (const [address, prefix] of [
  ["0.0.0.0", 8], ["10.0.0.0", 8], ["100.64.0.0", 10], ["127.0.0.0", 8],
  ["169.254.0.0", 16], ["172.16.0.0", 12], ["192.0.0.0", 24], ["192.0.2.0", 24],
  ["192.88.99.0", 24], ["192.168.0.0", 16], ["198.18.0.0", 15], ["198.51.100.0", 24],
  ["203.0.113.0", 24], ["224.0.0.0", 4], ["240.0.0.0", 4],
]) reservedV4.addSubnet(address, prefix);

const globalV6 = new net.BlockList();
globalV6.addSubnet("2000::", 3, "ipv6");
const reservedV6 = new net.BlockList();
for (const [address, prefix] of [
  ["2001::", 23], ["2001:db8::", 32], ["2002::", 16], ["3fff::", 20],
]) reservedV6.addSubnet(address, prefix, "ipv6");

const fakeIpV4 = new net.BlockList();
fakeIpV4.addSubnet("198.18.0.0", 15);

export function isPublicAddress(address) {
  if (isIP(address) === 4) return !reservedV4.check(address);
  return isIP(address) === 6 && globalV6.check(address, "ipv6") && !reservedV6.check(address, "ipv6");
}

export async function publicAddresses(hostname, resolve = dns.lookup) {
  const host = hostname.replace(/^\[|\]$/g, "");
  const family = isIP(host);
  const records = family ? [{address: host, family}] : await resolve(host, {all: true});
  if (!records.length || records.some(r => r.family !== isIP(r.address))) {
    throw new Error("Public provider resolved to a non-public address");
  }
  if (records.every(r => isPublicAddress(r.address))) {
    return records;
  }
  // 兼容 Android TUN VPN（Clash/Mihomo/sing-box Fake-IP 模式）对公网域名返回 RFC 2544 198.18.0.0/15，
  // 仅当目标不是字面 IP、不是私网主机名且全部解析结果均为 Fake-IP 时放行，避免误伤直连 SSRF 边界。
  if (!family && !isPrivateHost(host) && records.every(r => r.family === 4 && fakeIpV4.check(r.address))) {
    return records;
  }
  throw new Error("Public provider resolved to a non-public address");
}

export function pinnedLookup(records) {
  return (_host, options, done) => {
    const matches = records.filter(r => !options.family || r.family === options.family);
    if (!matches.length) return done(new Error("No verified address for requested family"));
    if (options.all) return done(null, matches);
    done(null, matches[0].address, matches[0].family);
  };
}

function validateUrl(raw, required = false) {
  const s = String(raw ?? "").trim();
  if (!s) {
    if (required) throw new Error("Provider URL is required");
    return "";
  }
  const url = new URL(s);
  if (url.protocol !== "https:" && !(url.protocol === "http:" && isPrivateHost(url.hostname))) {
    throw new Error("Remote provider URL must use HTTPS");
  }
  if (url.username || url.password || url.hash || url.search) throw new Error("Provider URL must not contain credentials, query or fragment");
  return url.toString().replace(/\/+$/, "");
}

/** Keep the per-model context caps the app edits so gateway usage rows can report a real window. */
function sanitizeModelCapabilities(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
  const capabilities = {};
  for (const [name, value] of Object.entries(raw)) {
    const model = String(name || "").trim();
    if (!model || model.length > 200 || !value || typeof value !== "object" || Array.isArray(value)) continue;
    const contextWindow = positiveModelNumber(value.contextWindow);
    if (contextWindow) capabilities[model] = {contextWindow};
  }
  return capabilities;
}

/** Resolve a model's configured context window, following the provider's model alias map. */
function modelContextWindow(provider, ...models) {
  const capabilities = provider?.modelCapabilities || {};
  for (const candidate of models) {
    const model = String(candidate || "").trim();
    if (!model) continue;
    const direct = positiveModelNumber(capabilities[model]?.contextWindow);
    if (direct) return direct;
    const mapped = provider?.modelMap?.[model];
    const aliased = mapped ? positiveModelNumber(capabilities[mapped]?.contextWindow) : undefined;
    if (aliased) return aliased;
  }
  return 0;
}

function normalizeProvider(raw) {
  if (!raw || typeof raw !== "object") throw new Error("Invalid provider");
  const id = String(raw.id ?? "");
  if (!/^[a-z0-9_-]{1,64}$/i.test(id)) throw new Error("Invalid provider id");
  if (!PROTOCOLS.has(raw.protocol) && !PLUGIN_PROTOCOL_RE.test(String(raw.protocol || ""))) {
    throw new Error("Unsupported protocol: " + raw.protocol);
  }
  const authMode = AUTH_MODES.has(raw.authMode) ? raw.authMode : "bearer";
  const endpoint = (address, protocol, required = false) => {
    const validated = validateUrl(address, required);
    return validated && raw.autoDetectProtocol ? normalizeProviderEndpoint(validated, protocol) : validated;
  };
  const baseUrl = endpoint(raw.baseUrl, raw.protocol, true);
  const headers = {};
  if (raw.headers && typeof raw.headers === "object") {
    for (const [k, v] of Object.entries(raw.headers)) {
      if (typeof k === "string" && typeof v === "string" && k.trim() && !/[\r\n]/.test(k + v)) headers[k.trim()] = v.trim();
    }
  }
  const queryParams = {};
  if (raw.queryParams && typeof raw.queryParams === "object") {
    for (const [k, v] of Object.entries(raw.queryParams)) {
      if (typeof k === "string" && typeof v === "string" && k.trim()) queryParams[k.trim()] = v;
    }
  }
  const configuredPool = Array.isArray(raw.apiKeys) && raw.apiKeys.some(k => typeof k === "string" && k.trim())
    ? raw.apiKeys : [raw.apiKey];
  const apiKeys = [];
  const metadata = [];
  for (const [i, value] of configuredPool.entries()) {
    if (typeof value !== "string" || !value.trim()) continue;
    if (/[\r\n]/.test(value)) throw new Error("API key contains invalid newline");
    const key = value.trim();
    if (apiKeys.includes(key)) throw new Error("Duplicate API key in key pool");
    apiKeys.push(key);
    metadata.push(raw.keyMeta?.[i]);
  }
  let extraBody = null;
  if (typeof raw.extraBodyJson === "string" && raw.extraBodyJson.trim()) {
    try {
      const parsed = JSON.parse(raw.extraBodyJson);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) extraBody = parsed;
    } catch {}
  }
  const modelMap = {};
  if (raw.modelMap && typeof raw.modelMap === "object") {
    for (const [k, v] of Object.entries(raw.modelMap)) {
      if (typeof k === "string" && typeof v === "string" && k.trim() && v.trim()) modelMap[k.trim()] = v.trim();
    }
  }
  const models = Array.isArray(raw.models) ? raw.models.map(m => String(m || "").trim()).filter(Boolean) : [];
  const modelProtocols = {};
  if (raw.modelProtocols && typeof raw.modelProtocols === "object") {
    for (const [k, v] of Object.entries(raw.modelProtocols)) {
      if (typeof k === "string" && k.trim() && PROTOCOLS.has(String(v || "").trim())) {
        modelProtocols[k.trim()] = String(v).trim();
      }
    }
  }
  const keyMeta = metadata.map(m => ({
    label: typeof m?.label === "string" ? m.label.trim().slice(0, 48) : "",
    enabled: m?.enabled !== false,
    protocol: String(m?.protocol || "").trim(),
    models: Array.isArray(m?.models) ? m.models.map(x => String(x || "").trim()).filter(Boolean) : [],
    weight: Math.max(1, Math.min(100, Math.round(Number(m?.weight || 1)) || 1)),
    proxyUrl: typeof m?.proxyUrl === "string" ? m.proxyUrl.trim() : "",
  }));
  const passReplyHeaders = Array.isArray(raw.passReplyHeaders)
    ? raw.passReplyHeaders.map(h => String(h || "").trim().toLowerCase()).filter(h => /^[a-z0-9-]+$/.test(h))
    : [];
  const rawBal = raw.balanceConfig && typeof raw.balanceConfig === "object" ? raw.balanceConfig : {};
  const balanceConfig = {
    mode: ["auto", "custom", "off"].includes(String(rawBal.mode || "")) ? String(rawBal.mode) : "auto",
    url: typeof rawBal.url === "string" ? rawBal.url.trim() : "",
    method: String(rawBal.method || "GET").toUpperCase() === "POST" ? "POST" : "GET",
    jsonPath: typeof rawBal.jsonPath === "string" ? rawBal.jsonPath.trim() : "",
    currency: typeof rawBal.currency === "string" && rawBal.currency.trim() ? rawBal.currency.trim() : "USD",
  };
  const persistedAuth = raw.learnedAnthropicAuth === "bearer" || raw.learnedAnthropicAuth === "x-api-key" ? raw.learnedAnthropicAuth : "";
  if (persistedAuth && !learnedAnthropicAuth.has(id)) learnedAnthropicAuth.set(id, persistedAuth);
  return {
    id,
    name: String(raw.name ?? id),
    protocol: raw.protocol,
    baseUrl,
    chatUrl: endpoint(raw.chatUrl, "openai_chat"),
    responsesUrl: endpoint(raw.responsesUrl, "openai_responses"),
    anthropicUrl: endpoint(raw.anthropicUrl, "anthropic_messages"),
    geminiUrl: endpoint(raw.geminiUrl, "google_gemini"),
    authMode,
    apiKey: apiKeys[0] || "",
    apiKeys,
    keyMeta,
    models,
    modelMap,
    modelProtocols,
    modelCapabilities: sanitizeModelCapabilities(raw.modelCapabilities),
    headers,
    queryParams,
    extraBody,
    requestOptions: validateRequestOptions(raw.requestOptions),
    billingKind: String(raw.billingKind || ""),
    priceRate: Number.isFinite(Number(raw.priceRate)) && Number(raw.priceRate) >= 0 ? Number(raw.priceRate) : 1.0,
    anthropicAuthFallback: raw.anthropicAuthFallback !== false,
    learnedAnthropicAuth: persistedAuth,
    proxyUrl: typeof raw.proxyUrl === "string" ? raw.proxyUrl.trim() : "",
    forceHttp1: Boolean(raw.forceHttp1),
    insecureTls: Boolean(raw.insecureTls),
    timeoutSec: Math.max(0, Math.min(600, Math.round(Number(raw.timeoutSec || 0)) || 0)),
    maxImages: Math.max(0, Math.min(200, Math.round(Number(raw.maxImages || 0)) || 0)),
    customUserAgent: typeof raw.customUserAgent === "string" ? raw.customUserAgent.trim().replace(/[\r\n]+/g, " ") : "",
    passReplyHeaders,
    balanceConfig,
    enabled: raw.enabled !== false,
  };
}

const CONTEXT_WINDOW_SUFFIX_RE = /\[\d+(?:\.\d+)?[km]\]$/i;

function stripModelContextSuffix(model) {
  return String(model || "").trim().replace(CONTEXT_WINDOW_SUFFIX_RE, "").trim();
}

function matchModelMap(modelMap, candidate) {
  if (!candidate || !modelMap) return null;
  if (modelMap[candidate]) return modelMap[candidate];
  const lower = candidate.toLowerCase();
  for (const [pattern, target] of Object.entries(modelMap)) {
    const p = pattern.toLowerCase();
    if (p === lower) return target;
    if (p === "*") continue;
    if (p.includes("*")) {
      const re = new RegExp("^" + p.replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*") + "$");
      if (re.test(lower)) return target;
    }
  }
  return null;
}

function resolveMappedModel(provider, requestedModel, targetProtocol = null) {
  const req = String(requestedModel || "").trim();
  if (!req) return req;
  const stripped = stripModelContextSuffix(req);
  if (provider?.modelMap) {
    const direct = matchModelMap(provider.modelMap, req);
    if (direct) return direct;
    if (stripped && stripped !== req) {
      const mappedStripped = matchModelMap(provider.modelMap, stripped);
      if (mappedStripped) return mappedStripped;
    }
    if (provider.modelMap["*"]) return provider.modelMap["*"];
  }
  // Claude CLI 2.1+ 会为默认模型附加 [1m]/[200k] 上下文后缀；转发给非 Anthropic 协议或服务商显式列出裸名时自动剥离，避免上游 400 Invalid model
  if (stripped && stripped !== req) {
    const proto = String(targetProtocol || provider?.protocol || "");
    const listedExact = Array.isArray(provider?.models) && provider.models.includes(req);
    const listedStripped = Array.isArray(provider?.models) && provider.models.includes(stripped);
    if (!listedExact && ((proto && proto !== "anthropic_messages") || listedStripped)) {
      return stripped;
    }
  }
  return req;
}

function resolveNativeTarget(provider, desiredProtocol, model = "") {
  const pinnedProto = model && provider?.modelProtocols ? matchModelMap(provider.modelProtocols, model) : null;
  const effectiveDesired = pinnedProto && PROTOCOLS.has(pinnedProto) ? pinnedProto : desiredProtocol;
  const pickUrl = (proto) => {
    if (proto === "openai_responses" && provider.responsesUrl) return provider.responsesUrl;
    if (proto === "anthropic_messages" && provider.anthropicUrl) return provider.anthropicUrl;
    if (proto === "openai_chat" && provider.chatUrl) return provider.chatUrl;
    if (proto === "google_gemini" && provider.geminiUrl) return provider.geminiUrl;
    return "";
  };
  const explicit = pickUrl(effectiveDesired);
  if (explicit) return {protocol: effectiveDesired, baseUrl: explicit};
  if (pinnedProto && PROTOCOLS.has(pinnedProto)) {
    return {protocol: pinnedProto, baseUrl: provider.baseUrl};
  }
  return {protocol: provider.protocol, baseUrl: provider.baseUrl};
}

function keyMatchesModel(modelsList, model) {
  if (!Array.isArray(modelsList) || modelsList.length === 0 || !model) return true;
  const lower = String(model).trim().toLowerCase();
  return modelsList.some(pat => {
    const p = String(pat || "").trim().toLowerCase();
    if (!p || p === "*") return true;
    if (p === lower) return true;
    if (p.includes("*")) {
      const re = new RegExp("^" + p.replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*") + "$");
      return re.test(lower);
    }
    return false;
  });
}

function orderedKeyEntries(provider, protocol = "", model = "") {
  if (!provider.apiKeys.length) return [{idx: 0, key: "", meta: null}];
  const keys = provider.apiKeys;
  const metaList = Array.isArray(provider.keyMeta) ? provider.keyMeta : [];
  const now = Date.now();
  const eligible = [];
  for (let i = 0; i < keys.length; i++) {
    const meta = metaList[i] || null;
    if (!keyMatchesProtocol(meta, protocol)) continue;
    if (meta && meta.models?.length > 0 && model && !keyMatchesModel(meta.models, model)) continue;
    eligible.push({idx: i, key: keys[i], meta});
  }
  if (!eligible.length) throw new FailoverError(503, "没有已启用且匹配当前协议和模型的 API Key", provider.name);
  const pool = eligible;
  const nextIndex = keyCursors.get(provider.id) || 0;
  const start = Math.max(0, pool.findIndex(entry => entry.idx >= nextIndex));
  const healthy = [], cooling = [];
  for (let i = 0; i < pool.length; i++) {
    const item = pool[(start + i) % pool.length];
    const until = keyCooldowns.get(`${provider.id}:${item.idx}`) || 0;
    if (until > now) cooling.push(item); else healthy.push(item);
  }
  // Respect higher explicit weight first among healthy keys while preserving cursor rotation across equal weights
  if (healthy.some(x => (x.meta?.weight || 1) > 1)) {
    healthy.sort((a, b) => (b.meta?.weight || 1) - (a.meta?.weight || 1));
  }
  cooling.sort((a, b) => keyCooldowns.get(`${provider.id}:${a.idx}`) - keyCooldowns.get(`${provider.id}:${b.idx}`));
  return [...healthy, ...cooling];
}

function advanceKeyCursor(provider, idx) {
  if (provider.apiKeys.length > 1 && idx >= 0) keyCursors.set(provider.id, (idx + 1) % provider.apiKeys.length);
}

function clientAborted(signal, err) {
  return signal?.reason?.name === "AbortError" || err?.name === "AbortError" || err?.clientAborted === true;
}

function markKeyCooldown(provider, idx, status) {
  const ms = status === 429 ? 45_000 : (status === 401 || status === 403) ? 180_000 : 20_000;
  keyCooldowns.set(`${provider.id}:${idx}`, Date.now() + ms);
}

function joinUrl(base, subPath, extraQuery = {}, resolveEndpoint = true) {
  let cleanBase = resolveEndpoint ? providerApiRoot(base) : base.replace(/\/+$/, "");
  let cleanSub = subPath.startsWith("/") ? subPath : "/" + subPath;
  if (resolveEndpoint && /\/messages\/?$/.test(base) && cleanSub.startsWith("/v1/")) cleanSub = cleanSub.slice(3);
  if (cleanBase.endsWith("/v1") && cleanSub.startsWith("/v1/")) cleanSub = cleanSub.slice(3);
  const u = new URL(cleanBase + cleanSub);
  for (const [k, v] of Object.entries(extraQuery)) {
    if (v != null && !u.searchParams.has(k)) u.searchParams.set(k, String(v));
  }
  return u.toString();
}

function buildHeaders(provider, extra = {}, keyOverride = null, authModeOverride = null, vars = {}) {
  const interpolated = interpolateHeaders(provider.headers, vars);
  const headers = {"Content-Type": "application/json", ...interpolated, ...extra};
  if (provider.customUserAgent && !Object.keys(headers).some(k => k.toLowerCase() === "user-agent")) {
    headers["User-Agent"] = provider.customUserAgent;
  }
  const key = keyOverride ?? orderedKeyEntries(provider, provider.protocol, vars.model)[0].key;
  const mode = authModeOverride || provider.authMode;
  if (key && mode !== "none") {
    if (mode === "bearer") headers["Authorization"] = "Bearer " + key;
    else if (mode === "x-api-key") headers["x-api-key"] = key;
    else if (mode === "x-goog-api-key") headers["x-goog-api-key"] = key;
    else if (mode === "api-key") headers["api-key"] = key;
  }
  return headers;
}

function transportOptsFor(provider, keyMeta = null) {
  return {
    proxyUrl: keyMeta?.proxyUrl || provider?.proxyUrl || "",
    insecureTls: Boolean(provider?.insecureTls),
    forceHttp1: Boolean(provider?.forceHttp1),
    timeoutSec: Number(provider?.timeoutSec || 0),
  };
}

export function upstreamSearchParams(params) {
  const clean = new URLSearchParams();
  for (const [key, value] of params) {
    if (key.toLowerCase() !== "key" && !key.toLowerCase().startsWith("solbraid_")) clean.append(key, value);
  }
  return clean;
}

function tokenValid(req) {
  const candidate = req.headers["x-galiais-token"] || req.headers["x-api-key"] || req.headers["x-goog-api-key"] ||
    (typeof req.headers["authorization"] === "string" && req.headers["authorization"].startsWith("Bearer ")
      ? req.headers["authorization"].slice(7) : new URL(req.url || "/", "http://127.0.0.1").searchParams.get("key") || "");
  if (typeof candidate !== "string") return false;
  const buf = Buffer.from(candidate, "utf8");
  const localTokenBuf = Buffer.from(localToken, "utf8");
  return buf.length === localTokenBuf.length && timingSafeEqual(buf, localTokenBuf);
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", (c) => {
      total += c.length;
      if (total > MAX_HTTP) { req.destroy(); reject(new Error("Request body too large")); return; }
      chunks.push(c);
    });
    req.on("end", () => {
      try { resolve(JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}")); }
      catch { reject(new Error("Invalid JSON request body")); }
    });
    req.on("error", reject);
  });
}

function anthropicErrorType(status) {
  if (status === 400) return "invalid_request_error";
  if (status === 401) return "authentication_error";
  if (status === 403) return "permission_error";
  if (status === 404) return "not_found_error";
  if (status === 429) return "rate_limit_error";
  if (status === 529) return "overloaded_error";
  return "api_error";
}

function redactProviderError(message, provider) {
  let text = String(message);
  const secrets = [localToken, ...(provider?.apiKeys || [])].filter(Boolean).sort((a, b) => b.length - a.length);
  for (const secret of secrets) text = text.replaceAll(secret, "[redacted]");
  return redactUsageError(text);
}

function recordUsageEvent({attempt, ...event}) {
  event.keyIdx = attempt?.usedKeyIndex ?? -1;
  if (event.err) event.err = redactProviderError(event.err, attempt?.provider);
  const safe = Object.fromEntries(Object.entries(event).map(([key, value]) =>
    [key, typeof value === "string" ? value.replaceAll(localToken, "[redacted]") : value]));
  return writeUsageEvent(safe);
}

function sendError(res, ingress, status, message) {
  message = String(message).replaceAll(localToken, "[redacted]");
  const payload = ingress === "anthropic"
    ? {type: "error", error: {type: anthropicErrorType(status), message}}
    : ingress === "gemini"
      ? {error: {code: status, message, status: ({400: "INVALID_ARGUMENT", 401: "UNAUTHENTICATED", 403: "PERMISSION_DENIED", 404: "NOT_FOUND", 429: "RESOURCE_EXHAUSTED", 504: "DEADLINE_EXCEEDED"})[status] || "UNAVAILABLE"}}
      : {type: "error", code: String(status), message, error: {message, type: "upstream_error", code: String(status)}};
  if (res.headersSent) {
    startProviderStream(res);
    res.write((ingress === "gemini" ? "" : "event: error\n") + "data: " + JSON.stringify(payload) + "\n\n");
    res.end();
    return;
  }
  const headers = {"Content-Type": "application/json; charset=utf-8"};
  if (status >= 400 && status < 500 && status !== 429) headers["x-should-retry"] = "false";
  res.writeHead(status, headers);
  res.end(JSON.stringify(payload));
}

async function readErrorText(upstream, provider) {
  try {
    let text = "";
    if (upstream?.body && typeof upstream.body.getReader === "function") {
      const reader = upstream.body.getReader();
      const dec = new TextDecoder();
      let total = 0;
      const maxBytes = 64 * 1024;
      try {
        while (total < maxBytes) {
          const {done, value} = await reader.read();
          if (done) break;
          total += value.byteLength;
          text += dec.decode(value, {stream: true});
        }
        text += dec.decode();
      } finally {
        reader.cancel().catch(() => {});
      }
    } else {
      text = await upstream.text();
    }
    try {
      const parsed = JSON.parse(text);
      text = parsed?.error?.message || parsed?.msg || parsed?.message || text;
    } catch {}
    return redactProviderError(text || `HTTP ${upstream.status}`, provider).slice(0, 1500);
  } catch { return `HTTP ${upstream.status}`; }
}

function stripCacheControlFields(payload) {
  if (!payload || typeof payload !== "object") return payload;
  const out = {...payload};
  if (Array.isArray(out.system)) {
    out.system = out.system.map(b => (b && typeof b === "object" && "cache_control" in b ? (({cache_control, ...rest}) => rest)(b) : b));
  }
  if (Array.isArray(out.tools)) {
    out.tools = out.tools.map(t => (t && typeof t === "object" && "cache_control" in t ? (({cache_control, ...rest}) => rest)(t) : t));
  }
  if (Array.isArray(out.messages)) {
    out.messages = out.messages.map(m => {
      if (!m || !Array.isArray(m.content)) return m;
      return {
        ...m,
        content: m.content.map(b => (b && typeof b === "object" && "cache_control" in b ? (({cache_control, ...rest}) => rest)(b) : b)),
      };
    });
  }
  return out;
}

/** 带多密钥池自动故障转移、厂商坑点自愈与 Anthropic 双认证头自适应重放的上游请求。 */
async function fetchWithKeyPool(provider, url, payloadObj, extraHeaders, signal, options = {}) {
  const vars = {
    sessionId: options.sessionId || "",
    threadId: options.threadId || options.sessionId || "",
    subagentId: options.subagentId || "",
    model: options.model || payloadObj?.model || "",
  };
  if (payloadObj == null || options.method === "GET" || options.method === "DELETE") {
    return fetchWithKeyPoolRaw(provider, url, payloadObj, extraHeaders, signal, {...options, vars});
  }
  const prepared = prepareProviderRequest(provider, url, payloadObj, extraHeaders, vars);
  const upstream = await fetchWithKeyPoolRaw(provider, prepared.url, prepared.body, prepared.headers, signal, {
    ...options,
    protocol: options.protocol || prepared.protocol,
    vars,
  });
  const response = await matchResponseTransport(upstream, prepared.protocol, prepared.requestedStream);
  response.usedKeyIndex = upstream.usedKeyIndex;
  return response;
}

async function fetchWithKeyPoolRaw(provider, url, payloadObj, extraHeaders, signal, {
  isAnthropic = false, stripStreamOptions = false, stripCacheControl = false, method = "POST", protocol = "", vars = {},
} = {}) {
  const entries = orderedKeyEntries(provider, protocol || provider.protocol, payloadObj?.model || vars.model || "");
  let lastResp = null;
  let lastErr = null;
  let activeUrl = url;
  if (learnedZhipuCoding.has(provider.id) && activeUrl.includes("/api/paas/v4") && !activeUrl.includes("/api/coding/")) {
    activeUrl = activeUrl.replace("/api/paas/v4", "/api/coding/paas/v4");
  }
  const hasBody = payloadObj != null && method !== "GET" && method !== "DELETE";
  let activePayload = payloadObj;
  let activeExtraHeaders = {...(extraHeaders || {})};
  const makeHeaders = (key, authMode) => {
    const h = buildHeaders(provider, activeExtraHeaders, key, authMode, vars);
    if (!hasBody) delete h["Content-Type"];
    return h;
  };
  const doFetch = async (targetUrl, key, authMode, bodyObj, keyMeta) => {
    const bodyStr = hasBody && bodyObj != null ? JSON.stringify(bodyObj) : undefined;
    const rawResp = await safeFetch(targetUrl, {
      method,
      headers: makeHeaders(key, authMode),
      ...(PLUGIN_PROTOCOL_RE.test(provider.protocol) ? {redirect: "error"} : {}),
      ...(bodyStr !== undefined ? {body: bodyStr} : {}),
      signal,
      transportOpts: transportOptsFor(provider, keyMeta),
    });
    return await unwrapBusinessErrorResponse(targetUrl, rawResp);
  };
  for (let attempt = 0; attempt < entries.length; attempt++) {
    const {idx, key, meta: keyMeta} = entries[attempt];
    signal?.throwIfAborted();
    if (provider.attempt) provider.attempt.usedKeyIndex = -1;
    const complete = response => {
      signal?.throwIfAborted();
      response.usedKeyIndex = key && provider.authMode !== "none" ? idx : -1;
      if (provider.attempt) provider.attempt.usedKeyIndex = response.usedKeyIndex;
      else advanceKeyCursor(provider, response.usedKeyIndex);
      return response;
    };
    const preferredAuth = isAnthropic ? (learnedAnthropicAuth.get(provider.id) || provider.authMode) : provider.authMode;
    let activeAuth = preferredAuth;
    try {
      let resp = await doFetch(activeUrl, key, activeAuth, activePayload, keyMeta);
      // 鉴权兜底重试：第三方 Anthropic 兼容端点常只认 Bearer 或只认 x-api-key，401/403 或双头冲突自动切换并持久化学习
      if (isAnthropic && provider.anthropicAuthFallback && key && activeAuth !== "none") {
        let shouldFlip = resp.status === 401 || resp.status === 403;
        if (!shouldFlip && resp.status === 400) {
          const preview400 = await resp.clone().text().catch(() => "");
          shouldFlip = isBothAuthRefused(resp.status, preview400);
        }
        if (shouldFlip) {
          resp.body?.cancel?.().catch(() => {});
          const alt = activeAuth === "x-api-key" ? "bearer" : "x-api-key";
          const retry = await doFetch(activeUrl, key, alt, activePayload, keyMeta);
          if (retry.ok) { setLearnedAnthropicAuth(provider.id, alt); return complete(retry); }
          if (retry.status !== 401 && retry.status !== 403) {
            activeAuth = alt;
            setLearnedAnthropicAuth(provider.id, alt);
          }
          resp = retry;
        }
      }
      // 智谱 / Z.ai Coding Plan 429/1113 自动切 /api/coding/paas/v4 并持久化学习
      if (!resp.ok && (resp.status === 429 || resp.status === 403 || resp.status === 400)) {
        const preview = await resp.clone().text().catch(() => "");
        const codingUrl = zhipuCodingFallbackUrl(activeUrl, resp.status, preview);
        if (codingUrl) {
          resp.body?.cancel?.().catch(() => {});
          const retryCoding = await doFetch(codingUrl, key, activeAuth, activePayload, keyMeta);
          if (retryCoding.ok) {
            activeUrl = codingUrl;
            setLearnedZhipuCoding(provider.id);
            return complete(retryCoding);
          }
          resp = retryCoding;
        }
      }
      if (hasBody && stripStreamOptions && resp.status === 400 && activePayload?.stream_options) {
        resp.body?.cancel?.().catch(() => {});
        const clone = {...activePayload};
        delete clone.stream_options;
        activePayload = clone;
        resp = await doFetch(activeUrl, key, activeAuth, activePayload, keyMeta);
      }
      if (hasBody && stripCacheControl && resp.status === 400) {
        const errPreview = await resp.clone().text().catch(() => "");
        if (/cache_control|ephemeral/i.test(errPreview)) {
          resp.body?.cancel?.().catch(() => {});
          activePayload = stripCacheControlFields(activePayload);
          resp = await doFetch(activeUrl, key, activeAuth, activePayload, keyMeta);
        }
      }
      // 第三方 Anthropic 中转拒绝新版 anthropic-beta 请求头时自动剥离并重试
      if (isAnthropic && resp.status === 400 && activeExtraHeaders["anthropic-beta"]) {
        const errPreview = await resp.clone().text().catch(() => "");
        if (isAnthropicBetaRefusal(resp.status, errPreview)) {
          resp.body?.cancel?.().catch(() => {});
          delete activeExtraHeaders["anthropic-beta"];
          resp = await doFetch(activeUrl, key, activeAuth, activePayload, keyMeta);
        }
      }
      // 自动级联自愈常见 400/422 及中转包裹的 502(Upstream HTTP 400) 参数与签名不兼容（最多 4 轮且不重复同一修复动作）
      if (hasBody && (resp.status === 400 || resp.status === 422 || resp.status === 502)) {
        const healedReasons = new Set();
        for (let healStep = 0; healStep < 4 && !resp.ok && (resp.status === 400 || resp.status === 422 || resp.status === 502); healStep++) {
          const errPreview = await resp.clone().text().catch(() => "");
          if (!isHealableUpstreamError(resp.status, errPreview)) break;
          const fixed = maybeFixUnsupportedParamBody(activePayload, protocol || provider.protocol, resp.status, errPreview);
          if (!fixed || healedReasons.has(fixed.reason)) break;
          healedReasons.add(fixed.reason);
          resp.body?.cancel?.().catch(() => {});
          activePayload = fixed.body;
          resp = await doFetch(activeUrl, key, activeAuth, activePayload, keyMeta);
        }
      }
      if (resp.ok) return complete(resp);
      signal?.throwIfAborted();
      lastResp = resp;
      if (FAILOVER_STATUSES.has(resp.status)) {
        markKeyCooldown(provider, idx, resp.status);
        if (attempt + 1 < entries.length) {
          resp.body?.cancel?.().catch(() => {});
          continue;
        }
      }
      return complete(resp);
    } catch (err) {
      if (clientAborted(signal, err)) throw err;
      lastErr = err;
      markKeyCooldown(provider, idx, 503);
      if (attempt + 1 < entries.length && !signal?.aborted) continue;
      throw err;
    }
  }
  if (lastResp) return lastResp;
  throw lastErr || new Error("No available API key");
}

function createUsageAccumulator() {
  return {in: 0, out: 0, cacheRead: 0, cacheWrite: 0, reasoning: 0, ttftMs: 0, genMs: 0, streamed: false, _anthIn: 0, _firstTokAt: 0, _lastTokAt: 0, _firstChunkAt: 0};
}

function finalizeUsageAccumulator(acc, startedAt) {
  const streamed = Boolean(acc.streamed);
  const firstAt = acc._firstTokAt || (streamed && acc.out > 0 ? acc._firstChunkAt : 0);
  const lastAt = acc._lastTokAt || (streamed && acc.out > 0 ? Date.now() : 0);
  const ttftMs = streamed && firstAt > startedAt ? Math.max(1, firstAt - startedAt) : 0;
  const genMs = streamed && firstAt > 0 && lastAt > firstAt ? (lastAt - firstAt) : 0;
  return {
    in: acc.in,
    out: acc.out,
    cacheRead: acc.cacheRead,
    cacheWrite: acc.cacheWrite,
    reasoning: acc.reasoning,
    ttftMs,
    genMs,
    streamed,
    exact: true,
    contextUsed: acc.in + acc.out,
  };
}

function isContentDeltaObject(obj) {
  if (!obj || typeof obj !== "object") return false;
  if (obj.type === "content_block_delta") return true;
  if (typeof obj.type === "string" && (obj.type.endsWith(".delta") || obj.type === "response.output_text.delta")) return true;
  if (Array.isArray(obj.choices)) {
    for (const c of obj.choices) {
      const d = c?.delta;
      if (d && (d.content || d.reasoning_content || d.reasoning || (Array.isArray(d.tool_calls) && d.tool_calls.length > 0))) return true;
    }
  }
  if (Array.isArray(obj.candidates)) {
    for (const c of obj.candidates) {
      if (Array.isArray(c?.content?.parts) && c.content.parts.some(p => p?.text || p?.functionCall || p?.thought)) return true;
    }
  }
  return false;
}

function extractUsageFromObject(obj, acc) {
  if (!obj || typeof obj !== "object") return;
  const u = obj.usage || obj.response?.usage || obj.message?.usage || obj.usageMetadata;
  if (!u || typeof u !== "object") return;
  // Anthropic Messages API 的 input_tokens 仅包含未缓存输入，需加上 cache_read 与 cache_creation 才等于总输入
  const isAnthropic = u.cache_read_input_tokens !== undefined || u.cache_creation_input_tokens !== undefined ||
    obj.type === "message_start" || obj.type === "message_delta" || obj.type === "message";
  const isGemini = obj.usageMetadata !== undefined || u.promptTokenCount !== undefined ||
    u.candidatesTokenCount !== undefined || u.thoughtsTokenCount !== undefined;
  if (isAnthropic) {
    if (typeof u.input_tokens === "number" && u.input_tokens > acc._anthIn) acc._anthIn = u.input_tokens;
    if (typeof u.cache_read_input_tokens === "number" && u.cache_read_input_tokens > acc.cacheRead) acc.cacheRead = u.cache_read_input_tokens;
    if (typeof u.cache_creation_input_tokens === "number" && u.cache_creation_input_tokens > acc.cacheWrite) acc.cacheWrite = u.cache_creation_input_tokens;
    const totalIn = acc._anthIn + acc.cacheRead + acc.cacheWrite;
    if (totalIn > acc.in) acc.in = totalIn;
    if (typeof u.output_tokens === "number" && u.output_tokens > acc.out) acc.out = u.output_tokens;
    return;
  }
  if (isGemini) {
    const inTok = Number(u.promptTokenCount || 0);
    const candTok = Number(u.candidatesTokenCount || 0);
    const thoughtTok = Number(u.thoughtsTokenCount || 0);
    const cacheRead = Number(u.cachedContentTokenCount || 0);
    if (inTok > acc.in) acc.in = inTok;
    if (cacheRead > acc.cacheRead) acc.cacheRead = cacheRead;
    if (thoughtTok > acc.reasoning) acc.reasoning = thoughtTok;
    // Gemini candidatesTokenCount 不含 thoughtsTokenCount，合并为总生成输出以对齐 OpenAI 口径
    const totalOut = candTok + thoughtTok;
    if (totalOut > acc.out) acc.out = totalOut;
    return;
  }
  const inTok = u.input_tokens ?? u.prompt_tokens;
  const outTok = u.output_tokens ?? u.completion_tokens;
  const cacheRead = u.input_tokens_details?.cached_tokens ?? u.prompt_tokens_details?.cached_tokens ?? u.prompt_cache_hit_tokens;
  const cacheWrite = u.input_tokens_details?.cache_write_tokens ?? u.prompt_tokens_details?.cache_write_tokens;
  const reasoning = u.output_tokens_details?.reasoning_tokens ?? u.completion_tokens_details?.reasoning_tokens;
  if (typeof inTok === "number" && inTok > acc.in) acc.in = inTok;
  if (typeof outTok === "number" && outTok > acc.out) acc.out = outTok;
  if (typeof cacheRead === "number" && cacheRead > acc.cacheRead) acc.cacheRead = cacheRead;
  if (typeof cacheWrite === "number" && cacheWrite > acc.cacheWrite) acc.cacheWrite = cacheWrite;
  if (typeof reasoning === "number" && reasoning > acc.reasoning) acc.reasoning = reasoning;
}

const FORWARDED_RESPONSE_HEADERS = [
  "x-codex-turn-state",
  "x-reasoning-included",
  "openai-model",
  "x-request-id",
  "request-id",
  "x-codex-safety-buffering-faster-model",
  "anthropic-ratelimit-requests-remaining",
  "anthropic-ratelimit-tokens-remaining",
  "retry-after",
];

const BLOCKED_REPLY_HEADERS = new Set([
  "set-cookie", "transfer-encoding", "content-length", "content-encoding", "connection", "keep-alive", "content-type",
]);

function buildPassthroughResponseHeaders(upstream, contentType, extraNames = []) {
  const headers = {"Content-Type": contentType, "Cache-Control": "no-cache"};
  if (upstream?.headers?.get) {
    const names = extraNames?.length ? [...new Set([...FORWARDED_RESPONSE_HEADERS, ...extraNames])] : FORWARDED_RESPONSE_HEADERS;
    for (const h of names) {
      const lower = String(h || "").toLowerCase();
      if (!lower || BLOCKED_REPLY_HEADERS.has(lower)) continue;
      const val = upstream.headers.get(lower);
      if (val) headers[lower] = val;
    }
  }
  return headers;
}

/** 透明直通并实时嗅探 SSE / JSON 中的 Token 用量、真实首字延迟（TTFT）与纯生成窗口，写入用量账本。 */
async function passthroughWithUsage(upstream, res, meta, allowFailover = false) {
  const extraReplyHeaders = providers.get(meta?.providerId)?.passReplyHeaders || [];
  const ct = upstream.headers.get("content-type") || "text/event-stream";
  const usage = createUsageAccumulator();
  if (ct.includes("application/json")) {
    const raw = await upstream.text();
    let status = upstream.status;
    let errText = "";
    try {
      const parsed = JSON.parse(raw);
      extractUsageFromObject(parsed, usage);
      if (parsed?.error?.message || (typeof parsed?.code === "number" && parsed.code >= 400 && parsed.msg)) {
        errText = String(parsed?.error?.message || parsed?.msg || "Upstream error");
        if (status === 200) status = 502;
      }
    } catch {}
    const finalized = finalizeUsageAccumulator(usage, meta.startedAt);
    if (errText && allowFailover && canRetryProviderResponse(res)) {
      void recordUsageEvent({...meta, ...finalized, ms: Date.now() - meta.startedAt, status, err: errText});
      throw new FailoverError(status, errText, meta.providerName);
    }
    res.writeHead(status, buildPassthroughResponseHeaders(upstream, ct, extraReplyHeaders));
    res.end(raw);
    void recordUsageEvent({...meta, ...finalized, ms: Date.now() - meta.startedAt, status, err: errText});
    return;
  }
  usage.streamed = upstream.providerStreamed !== false;
  startProviderStream(res, upstream.status, buildPassthroughResponseHeaders(upstream, ct, extraReplyHeaders));
  if (!upstream.body) {
    res.end();
    void recordUsageEvent({...meta, ...finalizeUsageAccumulator(usage, meta.startedAt), ms: Date.now() - meta.startedAt, status: upstream.status});
    return;
  }
  let tail = "";
  const dec = new TextDecoder("utf-8");
  const sniffLine = (line) => {
    const trimmed = line.startsWith("data:") ? line.slice(5).trim() : line.trim();
    if (!trimmed || trimmed === "[DONE]" || !trimmed.startsWith("{")) return;
    try {
      const parsed = JSON.parse(trimmed);
      if (usage.streamed && isContentDeltaObject(parsed)) {
        const now = Date.now();
        if (!usage._firstTokAt) usage._firstTokAt = now;
        usage._lastTokAt = now;
      }
      if (trimmed.includes("usage") || trimmed.includes("tokens") || trimmed.includes("TokenCount")) {
        extractUsageFromObject(parsed, usage);
      }
    } catch {}
  };
  let streamErr = null;
  const idleHeartbeat = ct.includes("text/event-stream") ? createStreamIdleHeartbeat(res, {payload: "\n\n"}) : null;
  try {
    for await (const chunk of upstream.body) {
      if (!usage._firstChunkAt) usage._firstChunkAt = Date.now();
      res.write(chunk);
      const decoded = dec.decode(chunk, {stream: true});
      idleHeartbeat?.touch(decoded);
      const text = tail + decoded;
      const lines = text.split("\n");
      tail = lines.pop() || "";
      for (const line of lines) sniffLine(line);
    }
    const rest = tail + dec.decode();
    if (rest.trim()) sniffLine(rest);
    res.end();
  } catch (err) {
    streamErr = err;
    throw err;
  } finally {
    idleHeartbeat?.stop();
    const aborted = Boolean(res.destroyed || clientAborted(null, streamErr));
    const status = streamErr ? (aborted ? 499 : 502) : (res.destroyed && !res.writableEnded ? 499 : upstream.status);
    const errText = streamErr ? (aborted ? "用户中断或连接取消" : providerErrorMessage(streamErr)) : (status === 499 ? "客户端断开连接" : "");
    void recordUsageEvent({...meta, ...finalizeUsageAccumulator(usage, meta.startedAt), ms: Date.now() - meta.startedAt, status, err: errText});
    if (streamErr && typeof streamErr === "object") streamErr._usageRecorded = true;
  }
}

/** 统一保护所有协议转换流：无论成功、客户端中止(499)还是上游断流(502)，都精确记且仅记一条账本记录，并在深度思考静默期维持 SSE 心跳。 */
async function runPipeWithUsage(meta, usage, startedAt, res, signal, pipeFn) {
  let pipeErr = null;
  const idleHeartbeat = usage?.streamed ? createStreamIdleHeartbeat(res, {payload: "\n\n"}) : null;
  const origWrite = idleHeartbeat ? res.write.bind(res) : null;
  if (idleHeartbeat && origWrite) {
    res.write = (chunk, ...rest) => {
      idleHeartbeat.touch(typeof chunk === "string" ? chunk : Buffer.isBuffer(chunk) ? chunk.toString("utf8") : "\n\n");
      return origWrite(chunk, ...rest);
    };
  }
  try {
    await pipeFn();
  } catch (err) {
    pipeErr = err;
    throw err;
  } finally {
    idleHeartbeat?.stop();
    if (origWrite) res.write = origWrite;
    const aborted = Boolean(clientAborted(signal, pipeErr) || res.destroyed);
    const status = pipeErr ? (aborted ? 499 : 502) : (aborted && !res.writableEnded ? 499 : 200);
    const errText = pipeErr ? (aborted ? "用户中断或连接取消" : providerErrorMessage(pipeErr)) : (status === 499 ? "客户端断开连接" : "");
    void recordUsageEvent({...meta, ...finalizeUsageAccumulator(usage, startedAt), ms: Date.now() - startedAt, status, err: errText});
    if (pipeErr && typeof pipeErr === "object") pipeErr._usageRecorded = true;
  }
}

/** 为跨协议转换流套一层零拷贝用法与真实 TTFT/生成耗时嗅探器，安全支持流式与非 SSE JSON 回退。 */
function wrapUpstreamForUsage(upstream, startedAt) {
  const usage = createUsageAccumulator();
  const ct = upstream?.headers?.get?.("content-type") || "";
  usage.streamed = upstream.providerStreamed !== false && !ct.includes("application/json");
  if (!upstream?.body) return {wrapped: upstream, usage};
  let tail = "";
  const dec = new TextDecoder("utf-8");
  let reader = null;
  const sniffLine = (line) => {
    const trimmed = line.startsWith("data:") ? line.slice(5).trim() : line.trim();
    if (!trimmed || trimmed === "[DONE]" || !trimmed.startsWith("{")) return;
    try {
      const parsed = JSON.parse(trimmed);
      if (usage.streamed && isContentDeltaObject(parsed)) {
        const now = Date.now();
        if (!usage._firstTokAt) usage._firstTokAt = now;
        usage._lastTokAt = now;
      }
      if (trimmed.includes("usage") || trimmed.includes("tokens") || trimmed.includes("TokenCount")) {
        extractUsageFromObject(parsed, usage);
      }
    } catch {}
  };
  const spyBody = new ReadableStream({
    async pull(controller) {
      try {
        if (!reader) reader = upstream.body.getReader();
        const {done, value} = await reader.read();
        if (done) {
          const rest = tail + dec.decode();
          if (rest.trim()) sniffLine(rest);
          controller.close();
          return;
        }
        if (!usage._firstChunkAt) usage._firstChunkAt = Date.now();
        controller.enqueue(value);
        const text = tail + dec.decode(value, {stream: true});
        const lines = text.split("\n");
        tail = lines.pop() || "";
        for (const line of lines) sniffLine(line);
      } catch (err) {
        controller.error(err);
      }
    },
    cancel(reason) {
      return reader ? reader.cancel(reason) : upstream.body.cancel(reason);
    },
  });
  const readAllText = async () => {
    const chunks = [];
    for await (const chunk of spyBody) chunks.push(Buffer.from(chunk));
    return Buffer.concat(chunks).toString("utf8");
  };
  const wrapped = {
    ok: upstream.ok,
    status: upstream.status,
    headers: upstream.headers,
    body: spyBody,
    text: readAllText,
    json: async () => JSON.parse(await readAllText()),
  };
  return {wrapped, usage};
}

function setSessionRouteAffinity(gid, sessionId, providerId) {
  if (!gid || !sessionId || !providerId) return;
  const key = `${gid}:${sessionId}`;
  sessionRouteAffinity.delete(key);
  sessionRouteAffinity.set(key, providerId);
  if (sessionRouteAffinity.size > 512) {
    const oldest = sessionRouteAffinity.keys().next().value;
    if (oldest !== undefined) sessionRouteAffinity.delete(oldest);
  }
}

function resolveRouteCandidates(targetId, requestedModel, sessionId = "") {
  if (targetId.startsWith("group_")) {
    const gid = targetId.slice("group_".length);
    const group = routingGroups.get(gid);
    if (!group || !group.targets.length) return [];
    let ordered = group.targets
      .map(t => ({provider: providers.get(t.providerId), model: t.model, weight: Math.max(1, Math.min(100, Number(t.weight) || 1))}))
      .filter(x => x.provider && x.provider.enabled);
    if (!ordered.length) return [];
    if (group.strategy === "round_robin" && ordered.length > 1) {
      // 同会话优先粘滞到已命中的上游节点，避免 round_robin 逐轮切换服务商导致服务端 Prompt Cache 归零；新会话仍按权重轮询。
      const stickyKey = sessionId ? `${gid}:${sessionId}` : "";
      const stickyPid = stickyKey ? sessionRouteAffinity.get(stickyKey) : null;
      const stickyIdx = stickyPid ? ordered.findIndex(x => x.provider.id === stickyPid) : -1;
      if (stickyIdx >= 0) {
        setSessionRouteAffinity(gid, sessionId, ordered[stickyIdx].provider.id);
        ordered = [...ordered.slice(stickyIdx), ...ordered.slice(0, stickyIdx)];
      } else {
        // 按权重展开轮询池，避免忽略 RoutingGroupTarget.weight
        const expanded = [];
        ordered.forEach((item, idx) => { for (let w = 0; w < item.weight; w++) expanded.push(idx); });
        const cursor = groupCursors.get(gid) || 0;
        groupCursors.set(gid, cursor + 1);
        const startIdx = expanded[cursor % expanded.length];
        ordered = [...ordered.slice(startIdx), ...ordered.slice(0, startIdx)];
        if (sessionId) setSessionRouteAffinity(gid, sessionId, ordered[0].provider.id);
      }
    } else if (group.strategy === "cheapest") {
      const rank = (p) => p.billingKind === "free" ? -2 : (p.billingKind === "plan" ? -1 : p.priceRate);
      ordered.sort((a, b) => rank(a.provider) - rank(b.provider));
    }
    return ordered.map((x, idx) => {
      const reqMatchesTarget = requestedModel && requestedModel !== "auto" &&
        (idx === 0 && (!x.model || x.provider.models.includes(requestedModel)));
      return {
        provider: x.provider,
        model: reqMatchesTarget ? requestedModel : (x.model || requestedModel),
        fromGroup: true,
        groupId: gid,
      };
    });
  }
  const p = providers.get(targetId);
  return (p && p.enabled) ? [{provider: p, model: requestedModel, fromGroup: false, groupId: ""}] : [];
}

class FailoverError extends Error {
  constructor(status, message, providerName) {
    super(message);
    this.status = status;
    this.providerName = providerName;
    this.isFailover = true;
  }
}

const FAILOVER_STATUSES = new Set([401, 403, 408, 429, 500, 502, 503, 504, 529]);

function failOrSend(res, protocol, status, errText, meta, startedAt, allowFailover) {
  void recordUsageEvent({...meta, ms: Date.now() - startedAt, status, err: errText});
  if (allowFailover && canRetryProviderResponse(res) && FAILOVER_STATUSES.has(status)) {
    throw new FailoverError(status, errText, meta.providerName);
  }
  sendError(res, protocol, status, errText);
}

async function handleCompatibleIngress(provider, route, subPath, body, req, res, signal, agentLabel, reqMetaExtra = {}) {
  if (route === "gemini") {
    const base = resolveProfilePaths("antigravity");
    const profile = resolveProfilePaths(reqMetaExtra.imageProfile || "antigravity");
    body = await expandSessionImageReferences(body, profileSessionDirectory(profile), base.sessionsDir);
  }
  const allowFailover = Boolean(reqMetaExtra.allowFailover);
  const cleanPath = subPath.replace(/^\/(v1|v1beta|v1alpha)(?=\/)/, "");
  if (route === "gemini" && /^\/cachedContents(?:\/[^/]+)?$/.test(cleanPath)) {
    const target = resolveNativeTarget(provider, "google_gemini");
    if (target.protocol !== "google_gemini") {
      sendError(res, route, 501, "Gemini Context Caching requires a native Google Gemini upstream provider");
      return;
    }
    const query = {...provider.queryParams};
    if (reqMetaExtra.searchParams) {
      for (const [k, v] of reqMetaExtra.searchParams.entries()) {
        if (!(k in query)) query[k] = v;
      }
    }
    const extraHeaders = {};
    if (req.headers["x-goog-api-client"]) extraHeaders["x-goog-api-client"] = String(req.headers["x-goog-api-client"]);
    let cachePayload = (req.method === "POST" || req.method === "PATCH") ? restoreGeminiRequestSignatures({...body}) : null;
    if (cachePayload && typeof cachePayload.model === "string" && cachePayload.model.trim()) {
      const rawM = cachePayload.model.replace(/^models\//, "");
      const mappedM = resolveMappedModel(provider, rawM, "google_gemini");
      cachePayload.model = mappedM.startsWith("models/") ? mappedM : `models/${mappedM}`;
    }
    const upstream = await fetchWithKeyPool(
      provider,
      joinUrl(target.baseUrl, cleanPath, query),
      cachePayload,
      extraHeaders,
      signal,
      {method: req.method, protocol: target.protocol},
    );
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); sendError(res, route, upstream.status, err); return; }
    const raw = await upstream.text();
    res.writeHead(upstream.status, {"Content-Type": upstream.headers.get("content-type") || "application/json"});
    res.end(raw);
    return;
  }
  let model = body.model;
  let stream = body.stream === true;
  let action = null;
  if (route === "gemini") {
    const endpoint = /^\/models\/(.+):(generateContent|streamGenerateContent|countTokens)$/.exec(cleanPath);
    if (!endpoint) { sendError(res, route, 404, "Unknown Gemini endpoint"); return; }
    model = reqMetaExtra.targetModel || decodeURIComponent(endpoint[1]);
    action = endpoint[2];
    stream = action === "streamGenerateContent";
  } else if (cleanPath !== "/chat/completions") {
    sendError(res, route, 404, "Unknown Chat endpoint"); return;
  }
  if (typeof model !== "string" || !model.trim()) { sendError(res, route, 400, "A model is required"); return; }
  const mappedGemini = (route === "gemini" && !reqMetaExtra.modelAlreadyMapped) ? resolveMappedModel(provider, model, "google_gemini") : model;
  const effectiveRequested = reqMetaExtra.requestedModel || (mappedGemini !== model ? model : "");
  model = mappedGemini;
  const startedAt = Date.now();
  const meta = {startedAt, attempt: provider.attempt, agent: agentLabel, providerId: provider.id, providerName: provider.name, model, requestedModel: effectiveRequested, contextWindow: modelContextWindow(provider, model, effectiveRequested), sessionId: reqMetaExtra.sessionId || "", source: "gateway", billingKind: provider.billingKind, priceRate: provider.priceRate};
  const desired = route === "gemini" ? "google_gemini" : "openai_chat";
  provider = {...provider, defaultStream: stream};
  const target = resolveNativeTarget(provider, desired, model);
  const sessionVars = {protocol: target.protocol, sessionId: reqMetaExtra.sessionId || "", threadId: reqMetaExtra.sessionId || "", model};

  if (PLUGIN_PROTOCOL_RE.test(String(target.protocol || ""))) {
    const {translatorId, upstream: plugUp} = await runPluginProtocolUpstream(provider, target, body, route, signal, model);
    if (!plugUp.ok) { const err = await readErrorText(plugUp, provider); failOrSend(res, route, plugUp.status, err, meta, startedAt, allowFailover); return; }
    const rawText = await plugUp.text();
    let parsedUp = rawText;
    try { parsedUp = JSON.parse(rawText); } catch {}
    const out = await callPluginCtlBridge("translateResponse", {
      translatorId,
      response: parsedUp,
      context: {route, model, stream},
    });
    const parsedOut = extractTranslatedPayload(out);
    void recordUsageEvent({...meta, in: parsedOut.usage.inputTokens, out: parsedOut.usage.outputTokens, ms: Date.now() - startedAt, status: 200});
    if (stream) {
      const writer = new CompatibleResponseWriter(res, model, route, true);
      if (parsedOut.text) writer.textDelta(parsedOut.text);
      parsedOut.toolCalls.forEach((tc, idx) => writer.toolDelta(idx, tc.id, tc.name, tc.arguments));
      writer.setUsage(parsedOut.usage.inputTokens, parsedOut.usage.outputTokens);
      writer.finish(parsedOut.stopReason === "max_tokens" ? "length" : "stop");
    } else {
      res.writeHead(200, {"Content-Type": "application/json"});
      res.end(typeof out === "string" ? out : JSON.stringify(out));
    }
    return;
  }

  let upstream;
  if (route === "openai-chat" && target.protocol === "openai_chat") {
    const rawChat = stream && !body.stream_options ? {...body, stream_options: {include_usage: true}} : body;
    const chatBody = applyGatewayEffort(rawChat, target.protocol, reqMetaExtra.reasoningEffort, model);
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/chat/completions", provider.queryParams), chatBody, {}, signal, {...sessionVars, stripStreamOptions: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, route, upstream.status, err, meta, startedAt, allowFailover); return; }
    await passthroughWithUsage(upstream, res, meta, allowFailover);
    return;
  }
  if (route === "gemini" && target.protocol === "google_gemini") {
    const query = {...provider.queryParams, ...(stream ? {alt: "sse"} : {})};
    if (reqMetaExtra.searchParams) {
      for (const [k, v] of reqMetaExtra.searchParams.entries()) {
        if (!(k in query)) query[k] = v;
      }
    }
    const extraHeaders = {};
    if (req.headers["x-goog-api-client"]) extraHeaders["x-goog-api-client"] = String(req.headers["x-goog-api-client"]);
    const restoredGemini = normalizeNativeGeminiBody(restoreGeminiRequestSignatures({...body}));
    const geminiPayload = applyGatewayEffort(restoredGemini, target.protocol, action === "countTokens" ? null : reqMetaExtra.reasoningEffort, model);
    delete geminiPayload.model;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, `/models/${encodeURIComponent(model)}:${action}`, query), geminiPayload, extraHeaders, signal, sessionVars);
    if (!upstream.ok && action === "countTokens" && [404, 405, 501].includes(upstream.status)) {
      upstream.body?.cancel?.().catch(() => {});
      res.writeHead(200, {"Content-Type": "application/json; charset=utf-8"});
      res.end(JSON.stringify({totalTokens: estimateRequestTokens(body)}));
      return;
    }
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, route, upstream.status, err, meta, startedAt, allowFailover); return; }
    // Native only: preserve relay routing suffixes in a bytes-compatible envelope.
    upstream = await protectGeminiResponse(upstream);
    await passthroughWithUsage(upstream, res, meta, allowFailover);
    return;
  }
  if (action === "countTokens") {
    res.writeHead(200, {"Content-Type": "application/json; charset=utf-8"});
    res.end(JSON.stringify({totalTokens: estimateRequestTokens(body)}));
    return;
  }

  let normalized;
  const targetToolNameMap = new Map();
  try {
    const normOpts = {
      sessionId: reqMetaExtra.sessionId,
      providerId: provider.id,
      ...(target.protocol === "openai_responses" ? {toolNameMap: targetToolNameMap} : {}),
    };
    normalized = route === "gemini"
      ? geminiToResponsesRequest(body, model, normOpts)
      : chatToResponsesRequest(body, normOpts);
  }
  catch (error) { sendError(res, route, 400, error.message); return; }
  const withEffort = payload => applyGatewayEffort(payload, target.protocol, reqMetaExtra.reasoningEffort, model);
  let targetNsMap = new Map();
  if (target.protocol === "openai_responses") {
    const respPayload = {...normalized};
    delete respPayload.stop;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses", provider.queryParams), withEffort(respPayload), {Accept: "text/event-stream"}, signal, sessionVars);
  } else if (target.protocol === "openai_chat") {
    const built = responsesToChatRequest(normalized, {providerId: provider.id});
    targetNsMap = built.namespaceMap;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/chat/completions", provider.queryParams), withEffort(built.req), {Accept: "text/event-stream"}, signal, {...sessionVars, stripStreamOptions: true});
  } else if (target.protocol === "anthropic_messages") {
    const built = responsesToAnthropicRequest(normalized, {providerId: provider.id, sessionId: reqMetaExtra.trustedSessionId});
    targetNsMap = built.namespaceMap;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/v1/messages", provider.queryParams), withEffort(built.req), {"anthropic-version": "2023-06-01", Accept: "text/event-stream"}, signal, {...sessionVars, isAnthropic: true, stripCacheControl: true});
  } else {
    const built = responsesToGeminiRequest(normalized, {providerId: provider.id});
    targetNsMap = built.namespaceMap;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, `/models/${encodeURIComponent(model.replace(/^models\//, ""))}:streamGenerateContent`, {...provider.queryParams, alt: "sse"}), withEffort(built.req), {Accept: "text/event-stream"}, signal, sessionVars);
  }
  const writer = new CompatibleResponseWriter(res, model, route, stream, {namespaceMap: targetNsMap, toolNameMap: targetToolNameMap});
  if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, route, upstream.status, err, meta, startedAt, allowFailover); return; }
  const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
  await runPipeWithUsage(meta, usage, startedAt, res, signal, async () => {
    if (target.protocol === "openai_responses") await pipeResponsesToCompatible(wrapped, writer);
    else if (target.protocol === "openai_chat") await pipeChatToResponses(wrapped, res, model, targetNsMap, new Set(), writer, stream, {providerId: provider.id});
    else if (target.protocol === "anthropic_messages") await pipeAnthropicToResponses(wrapped, res, model, targetNsMap, new Set(), writer, stream, {providerId: provider.id, sessionId: reqMetaExtra.trustedSessionId});
    else await pipeGeminiToResponses(wrapped, res, model, targetNsMap, new Set(), writer, stream, {providerId: provider.id});
  });
}

/** 为不支持原生 /responses/compact 的自定义服务商/协议合成兼容的 OpenAI Responses 上下文压缩响应。 */
async function handleCompatibleResponsesCompact(provider, target, body, res, signal, meta, startedAt, allowFailover, trustedSessionId) {
  const compactInstruction = [
    "You are compacting a coding agent's conversation history so work can continue smoothly in a fresh context window.",
    "Write a concise, information-dense handoff summary preserving:",
    "1. User goal, requirements, and constraints",
    "2. Key files inspected/modified (exact paths) and technical decisions made",
    "3. Current state, test/build results, errors encountered, and remaining next steps.",
    "Do not call any tools. Reply with the structured summary directly.",
  ].join("\n");
  const rawInput = Array.isArray(body.input) ? body.input : (typeof body.input === "string" ? [{type: "message", role: "user", content: [{type: "input_text", text: body.input}]}] : []);
  const compactReqBody = {
    model: body.model,
    instructions: body.instructions ? `${body.instructions}\n\n${compactInstruction}` : compactInstruction,
    input: [
      ...rawInput,
      {type: "message", role: "user", content: [{type: "input_text", text: "Please summarize the conversation above into a compact handoff state so we can continue seamlessly."}]},
    ],
    stream: false,
    max_output_tokens: Math.min(4096, Number(body.max_output_tokens) || 4096),
  };

  let upstream;
  let summaryText = "";
  let inTok = 0, outTok = 0;
  const modelName = String(body.model || "").replace(/^models\//, "");

  if (target.protocol === "openai_responses") {
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses", provider.queryParams), compactReqBody, {}, signal);
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const data = await upstream.json();
    summaryText = data.output_text || (Array.isArray(data.output) ? data.output.flatMap(o => Array.isArray(o?.content) ? o.content.map(c => c?.text || "") : []).join("\n") : "");
    inTok = data.usage?.input_tokens || 0;
    outTok = data.usage?.output_tokens || 0;
  } else if (target.protocol === "openai_chat") {
    const {req: chatReq} = responsesToChatRequest(compactReqBody);
    chatReq.stream = false;
    delete chatReq.stream_options;
    delete chatReq.tools;
    delete chatReq.tool_choice;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/chat/completions", provider.queryParams), chatReq, {}, signal);
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const data = await upstream.json();
    summaryText = data.choices?.[0]?.message?.content || "";
    inTok = data.usage?.prompt_tokens || 0;
    outTok = data.usage?.completion_tokens || 0;
  } else if (target.protocol === "anthropic_messages") {
    const {req: antReq} = responsesToAnthropicRequest(compactReqBody, {providerId: provider.id, sessionId: trustedSessionId});
    antReq.stream = false;
    delete antReq.tools;
    delete antReq.tool_choice;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/v1/messages", provider.queryParams), antReq, {"anthropic-version": "2023-06-01"}, signal, {isAnthropic: true, stripCacheControl: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const data = await upstream.json();
    summaryText = Array.isArray(data.content) ? data.content.filter(b => b?.type === "text").map(b => b.text).join("\n") : "";
    inTok = (data.usage?.input_tokens || 0) + (data.usage?.cache_read_input_tokens || 0) + (data.usage?.cache_creation_input_tokens || 0);
    outTok = data.usage?.output_tokens || 0;
  } else if (PLUGIN_PROTOCOL_RE.test(String(target.protocol || ""))) {
    const {translatorId, upstream: plugUp} = await runPluginProtocolUpstream(provider, target, compactReqBody, "openai-responses-compact", signal);
    if (!plugUp.ok) { const err = await readErrorText(plugUp, provider); failOrSend(res, "openai", plugUp.status, err, meta, startedAt, allowFailover); return; }
    const rawText = await plugUp.text();
    let parsedUp = rawText;
    try { parsedUp = JSON.parse(rawText); } catch {}
    const out = await callPluginCtlBridge("translateResponse", {
      translatorId,
      response: parsedUp,
      context: {route: "openai-responses-compact", model: modelName, stream: false},
    });
    summaryText = extractTranslatedText(out);
  } else {
    const {req: gemReq} = responsesToGeminiRequest(compactReqBody);
    delete gemReq.tools;
    delete gemReq.toolConfig;
    upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, `/models/${encodeURIComponent(modelName)}:generateContent`, provider.queryParams), gemReq, {}, signal, {model: modelName});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const data = await upstream.json();
    summaryText = (data.candidates?.[0]?.content?.parts || []).filter(p => typeof p?.text === "string").map(p => p.text).join("\n");
    inTok = data.usageMetadata?.promptTokenCount || 0;
    outTok = data.usageMetadata?.candidatesTokenCount || 0;
  }

  const finalSummary = String(summaryText || "").trim() || "Conversation history compacted.";
  const nowSec = Math.floor(Date.now() / 1000);
  const compactPayload = {
    id: `resp_compact_${randomBytes(8).toString("hex")}`,
    object: "response.compaction",
    created_at: nowSec,
    output: [
      {
        type: "message",
        id: `msg_compact_${randomBytes(6).toString("hex")}`,
        role: "assistant",
        status: "completed",
        content: [{type: "output_text", text: finalSummary, annotations: []}],
      },
    ],
    usage: {
      input_tokens: inTok,
      output_tokens: outTok,
      total_tokens: inTok + outTok,
    },
  };
  void recordUsageEvent({...meta, in: inTok, out: outTok, ms: Date.now() - startedAt, status: 200});
  res.writeHead(200, {"Content-Type": "application/json"});
  res.end(JSON.stringify(compactPayload));
}

function downgradeResponsesCustomTools(body) {
  const {tools, namespaceMap, customSet} = extractResponsesTools(body.tools);
  if (customSet.size === 0 && namespaceMap.size === 0) return null;
  const flatTools = tools.map(t => ({type: "function", name: t.name, description: t.description, parameters: t.parameters}));
  const input = Array.isArray(body.input) ? body.input.map(item => {
    if (!item || typeof item !== "object") return item;
    if (item.type === "custom_tool_call") {
      return {
        type: "function_call",
        call_id: item.call_id,
        name: item.namespace ? `${item.namespace}__${item.name}` : item.name,
        arguments: JSON.stringify({input: item.input ?? ""}),
      };
    }
    if (item.type === "custom_tool_call_output") {
      return {type: "function_call_output", call_id: item.call_id, output: item.output};
    }
    if (item.type === "function_call" && item.namespace) {
      return {...item, namespace: undefined, name: `${item.namespace}__${item.name}`};
    }
    return item;
  }) : body.input;
  return {req: {...body, tools: flatTools, input}, namespaceMap, customSet};
}

async function handleCodexIngress(provider, subPath, body, req, res, signal, reqMetaExtra = {}) {
  const cleanSubPath = subPath.replace(/^\/v1(?=\/)/, "");
  const allowFailover = Boolean(reqMetaExtra.allowFailover);
  const startedAt = Date.now();
  const meta = {startedAt, attempt: provider.attempt, agent: "codex", providerId: provider.id, providerName: provider.name, model: body.model || "", requestedModel: reqMetaExtra.requestedModel || "", contextWindow: modelContextWindow(provider, body.model || "", reqMetaExtra.requestedModel || ""), sessionId: reqMetaExtra.sessionId || "", source: "gateway", billingKind: provider.billingKind, priceRate: provider.priceRate};
  provider = {...provider, defaultStream: cleanSubPath === "/responses/compact" ? false : body.stream !== false};
  const target = resolveNativeTarget(provider, "openai_responses", body.model || "");
  const sessionVars = {protocol: target.protocol, sessionId: reqMetaExtra.sessionId || "", threadId: reqMetaExtra.sessionId || "", subagentId: String(req.headers["x-openai-subagent"] || ""), model: body.model || ""};
  if (cleanSubPath === "/responses/compact") {
    if (target.protocol === "openai_responses") {
      const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses/compact", provider.queryParams), body, {}, signal, sessionVars);
      if (upstream.ok) {
        await passthroughWithUsage(upstream, res, meta, allowFailover);
        return;
      }
      // 许多第三方 Responses 中转不支持 /responses/compact（返回 404/405/501），自动降级为网关兼容摘要压缩。
      if (![404, 405, 501].includes(upstream.status)) {
        const err = await readErrorText(upstream, provider);
        failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover);
        return;
      }
      upstream.body?.cancel?.().catch(() => {});
    }
    await handleCompatibleResponsesCompact(provider, target, body, res, signal, meta, startedAt, allowFailover, reqMetaExtra.trustedSessionId);
    return;
  }
  if (cleanSubPath !== "/responses") { sendError(res, "openai", 404, "Unknown Codex endpoint"); return; }

  if (PLUGIN_PROTOCOL_RE.test(String(target.protocol || ""))) {
    const {translatorId, upstream: plugUp} = await runPluginProtocolUpstream(provider, target, body, "openai-responses", signal);
    if (!plugUp.ok) { const err = await readErrorText(plugUp, provider); failOrSend(res, "openai", plugUp.status, err, meta, startedAt, allowFailover); return; }
    const rawText = await plugUp.text();
    let parsedUp = rawText;
    try { parsedUp = JSON.parse(rawText); } catch {}
    const out = await callPluginCtlBridge("translateResponse", {
      translatorId,
      response: parsedUp,
      context: {route: "openai-responses", model: body.model || "", stream: body.stream !== false},
    });
    const parsedOut = extractTranslatedPayload(out);
    void recordUsageEvent({...meta, in: parsedOut.usage.inputTokens, out: parsedOut.usage.outputTokens, ms: Date.now() - startedAt, status: 200});
    if (body.stream !== false) {
      writeSynthesizedResponsesSse(res, body.model || "", out);
    } else {
      res.writeHead(200, {"Content-Type": "application/json"});
      res.end(typeof out === "string" ? out : JSON.stringify(out));
    }
    return;
  }

  const wantStream = body.stream !== false;
  if (target.protocol === "openai_responses") {
    const extra = {Accept: wantStream ? "text/event-stream" : "application/json"};
    // 透传 Codex 0.174 粘滞路由与会话亲和请求头
    for (const h of [
      "session_id",
      "session-id",
      "thread-id",
      "openai-beta",
      "x-client-request-id",
      "x-codex-turn-state",
      "x-codex-window-id",
      "x-codex-turn-metadata",
      "x-codex-installation-id",
      "x-codex-parent-thread-id",
      "x-codex-root-turn-id",
      "x-codex-beta-features",
      "x-codex-exclude",
      "x-codex-exclude-stream-fields",
      "x-codex-routing-hint",
      "x-openai-subagent",
      "x-openai-internal-codex-responses-lite",
    ]) {
      if (req.headers[h]) extra[h] = String(req.headers[h]);
    }
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses", provider.queryParams), {...body, stream: wantStream}, extra, signal, sessionVars);
    if (!upstream.ok) {
      const err = await readErrorText(upstream, provider);
      if (isCustomToolRefusal(upstream.status, err)) {
        const downgraded = downgradeResponsesCustomTools({...body, stream: wantStream});
        if (downgraded) {
          const retryUp = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses", provider.queryParams), downgraded.req, extra, signal, sessionVars);
          if (!retryUp.ok) { const err2 = await readErrorText(retryUp, provider); failOrSend(res, "openai", retryUp.status, err2, meta, startedAt, allowFailover); return; }
          const {wrapped, usage} = wrapUpstreamForUsage(retryUp, startedAt);
          const writer = new ResponsesSseWriter(res, body.model, downgraded.namespaceMap, downgraded.customSet, wantStream);
          await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeResponsesToCompatible(wrapped, writer));
          return;
        }
      }
      failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover);
      return;
    }
    await passthroughWithUsage(upstream, res, meta, allowFailover);
    return;
  }
  if (target.protocol === "openai_chat") {
    const {req: chatReq, namespaceMap, customSet} = responsesToChatRequest(body, {providerId: provider.id});
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/chat/completions", provider.queryParams), chatReq, {Accept: "text/event-stream"}, signal, {...sessionVars, stripStreamOptions: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
    await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeChatToResponses(wrapped, res, body.model, namespaceMap, customSet, undefined, wantStream, {providerId: provider.id}));
    return;
  }
  if (target.protocol === "anthropic_messages") {
    const {req: antReq, namespaceMap, customSet} = responsesToAnthropicRequest(body, {providerId: provider.id, sessionId: reqMetaExtra.trustedSessionId});
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/v1/messages", provider.queryParams), antReq, {"anthropic-version": "2023-06-01", Accept: "text/event-stream"}, signal, {...sessionVars, isAnthropic: true, stripCacheControl: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
    const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
    await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeAnthropicToResponses(wrapped, res, body.model, namespaceMap, customSet, undefined, wantStream, {providerId: provider.id, sessionId: reqMetaExtra.trustedSessionId}));
    return;
  }
  const {req: gemReq, namespaceMap, customSet} = responsesToGeminiRequest(body, {providerId: provider.id});
  const modelName = String(body.model || "").replace(/^models\//, "");
  const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, `/models/${encodeURIComponent(modelName)}:streamGenerateContent`, {alt: "sse", ...provider.queryParams}), gemReq, {Accept: "text/event-stream"}, signal, sessionVars);
  if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "openai", upstream.status, err, meta, startedAt, allowFailover); return; }
  const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
  await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeGeminiToResponses(wrapped, res, body.model, namespaceMap, customSet, undefined, wantStream, {providerId: provider.id}));
}

async function handleClaudeIngress(provider, subPath, query, body, req, res, signal, reqMetaExtra = {}) {
  const allowFailover = Boolean(reqMetaExtra.allowFailover);
  const startedAt = Date.now();
  const meta = {startedAt, attempt: provider.attempt, agent: "claude", providerId: provider.id, providerName: provider.name, model: body.model || "", requestedModel: reqMetaExtra.requestedModel || "", contextWindow: modelContextWindow(provider, body.model || "", reqMetaExtra.requestedModel || ""), sessionId: reqMetaExtra.sessionId || "", source: "gateway", billingKind: provider.billingKind, priceRate: provider.priceRate};
  provider = {...provider, defaultStream: body.stream === true};
  const target = resolveNativeTarget(provider, "anthropic_messages", body.model || "");
  const sessionVars = {protocol: target.protocol, sessionId: reqMetaExtra.sessionId || "", threadId: reqMetaExtra.sessionId || "", model: body.model || ""};
  if (subPath === "/v1/messages/count_tokens" || subPath === "/messages/count_tokens") {
    if (target.protocol === "anthropic_messages") {
      const extra = {"anthropic-version": req.headers["anthropic-version"] || "2023-06-01"};
      if (req.headers["anthropic-beta"]) extra["anthropic-beta"] = req.headers["anthropic-beta"];
      const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/v1/messages/count_tokens", provider.queryParams), body, extra, signal, {...sessionVars, isAnthropic: true});
      if (upstream.ok) {
        const raw = await upstream.text();
        res.writeHead(upstream.status, {"Content-Type": upstream.headers.get("content-type") || "application/json"});
        res.end(raw);
        return;
      }
      if (![404, 405, 501].includes(upstream.status)) {
        sendError(res, "anthropic", upstream.status, await readErrorText(upstream, provider));
        return;
      }
      upstream.body?.cancel?.().catch(() => {});
    }
    res.writeHead(200, {"Content-Type": "application/json; charset=utf-8"});
    res.end(JSON.stringify({input_tokens: estimateRequestTokens(body)}));
    return;
  }
  if (subPath !== "/v1/messages" && subPath !== "/messages") { sendError(res, "anthropic", 404, "Unknown Anthropic endpoint"); return; }

  if (PLUGIN_PROTOCOL_RE.test(String(target.protocol || ""))) {
    const {translatorId, upstream: plugUp} = await runPluginProtocolUpstream(provider, target, body, "anthropic", signal);
    if (!plugUp.ok) { const err = await readErrorText(plugUp, provider); failOrSend(res, "anthropic", plugUp.status, err, meta, startedAt, allowFailover); return; }
    const rawText = await plugUp.text();
    let parsedUp = rawText;
    try { parsedUp = JSON.parse(rawText); } catch {}
    const out = await callPluginCtlBridge("translateResponse", {
      translatorId,
      response: parsedUp,
      context: {route: "anthropic", model: body.model || "", stream: body.stream === true},
    });
    const parsedOut = extractTranslatedPayload(out);
    void recordUsageEvent({...meta, in: parsedOut.usage.inputTokens, out: parsedOut.usage.outputTokens, ms: Date.now() - startedAt, status: 200});
    if (body.stream === true) {
      writeSynthesizedAnthropicSse(res, body.model || "", out);
    } else {
      const contentBlocks = [];
      if (parsedOut.text || parsedOut.toolCalls.length === 0) contentBlocks.push({type: "text", text: parsedOut.text});
      for (const tc of parsedOut.toolCalls) {
        contentBlocks.push({type: "tool_use", id: tc.id, name: tc.name, input: tc.input});
      }
      const outTok = parsedOut.usage.outputTokens || Math.max(1, Math.ceil(parsedOut.text.length / 3));
      const payload = (out && typeof out === "object" && Array.isArray(out.content))
        ? out
        : {
          id: `msg_plug_${randomBytes(6).toString("hex")}`,
          type: "message",
          role: "assistant",
          model: body.model || "",
          content: contentBlocks,
          stop_reason: parsedOut.stopReason,
          usage: {input_tokens: parsedOut.usage.inputTokens, output_tokens: outTok},
        };
      res.writeHead(200, {"Content-Type": "application/json"});
      res.end(JSON.stringify(payload));
    }
    return;
  }

  const wantStream = body.stream === true;
  const withEffort = payload => applyGatewayEffort(payload, target.protocol, reqMetaExtra.reasoningEffort, body.model || "");
  if (target.protocol === "anthropic_messages") {
    const extra = {"anthropic-version": req.headers["anthropic-version"] || "2023-06-01", Accept: wantStream ? "text/event-stream" : "application/json"};
    if (req.headers["anthropic-beta"]) extra["anthropic-beta"] = req.headers["anthropic-beta"];
    const mergedQuery = {...provider.queryParams};
    for (const [k, v] of query.entries()) if (!(k in mergedQuery)) mergedQuery[k] = v;
    const safeBody = withEffort(repairNativeAnthropicBody(body, {stripUnsignedThinking: true}));
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/v1/messages", mergedQuery), safeBody, extra, signal, {...sessionVars, isAnthropic: true, stripCacheControl: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "anthropic", upstream.status, err, meta, startedAt, allowFailover); return; }
    await passthroughWithUsage(upstream, res, meta, allowFailover);
    return;
  }
  const seenToolIds = collectAnthropicSeenToolIds(body);
  const toolNameMap = new Map();
  if (target.protocol === "openai_chat") {
    const chatReq = withEffort(anthropicToChatRequest(body, {toolNameMap, providerId: provider.id}));
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/chat/completions", provider.queryParams), chatReq, {Accept: "text/event-stream"}, signal, {...sessionVars, stripStreamOptions: true});
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "anthropic", upstream.status, err, meta, startedAt, allowFailover); return; }
    const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
    await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeChatToAnthropic(wrapped, res, body.model, wantStream, {seenToolIds, toolNameMap, providerId: provider.id}));
    return;
  }
  if (target.protocol === "openai_responses") {
    const respReq = withEffort(anthropicToResponsesRequest(body, {sessionId: reqMetaExtra.sessionId, toolNameMap}));
    const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, "/responses", provider.queryParams), respReq, {Accept: "text/event-stream"}, signal, sessionVars);
    if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "anthropic", upstream.status, err, meta, startedAt, allowFailover); return; }
    const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
    await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeResponsesToAnthropic(wrapped, res, body.model, wantStream, {seenToolIds, toolNameMap}));
    return;
  }
  const gemReq = withEffort(anthropicToGeminiRequest(body, {providerId: provider.id, toolNameMap}));
  const modelName = String(body.model || "").replace(/^models\//, "");
  const upstream = await fetchWithKeyPool(provider, joinUrl(target.baseUrl, `/models/${encodeURIComponent(modelName)}:streamGenerateContent`, {alt: "sse", ...provider.queryParams}), gemReq, {Accept: "text/event-stream"}, signal, sessionVars);
  if (!upstream.ok) { const err = await readErrorText(upstream, provider); failOrSend(res, "anthropic", upstream.status, err, meta, startedAt, allowFailover); return; }
  const {wrapped, usage} = wrapUpstreamForUsage(upstream, startedAt);
  await runPipeWithUsage(meta, usage, startedAt, res, signal, () => pipeGeminiToAnthropic(wrapped, res, body.model, wantStream, {seenToolIds, toolNameMap, providerId: provider.id}));
}

async function handleHttp(req, res) {
  const url = new URL(req.url || "/", "http://127.0.0.1");
  const sharedCodex = /^\/codex(\/.*)?$/.exec(url.pathname);
  const match = sharedCodex ? [url.pathname, "openai-responses", "", "", sharedCodex[1]]
    : /^\/(openai-responses|anthropic|openai-chat|gemini)\/([a-z0-9_-]+)(?:\/sid\/([^/]+))?(\/.*)?$/i.exec(url.pathname);
  const ingress = match?.[1] === "anthropic" ? "anthropic" : match?.[1] === "gemini" ? "gemini" : "openai";
  if (!tokenValid(req)) { sendError(res, ingress, 401, "Unauthorized local gateway request"); return; }
  if (!match || (req.method !== "POST" && req.method !== "GET" && match[1] !== "gemini")) { sendError(res, ingress, 404, "Not found"); return; }
  const route = match[1];
  let targetId = match[2];
  const urlSessionId = match[3] ? decodeURIComponent(match[3]) : (url.searchParams.get("solbraid_sid") || "");
  const upstreamQuery = upstreamSearchParams(url.searchParams);
  const profilePath = route === "gemini" && /^\/profile\/([a-z0-9][a-z0-9_-]{1,31})(\/.*)$/.exec(match[4] || "");
  const routePath = profilePath ? profilePath[2] : (match[4] || "");
  const effortPath = /^\/effort\/([a-zA-Z0-9][a-zA-Z0-9._-]{0,47})(\/.*)$/.exec(routePath);
  const reasoningEffort = (route === "gemini" || route === "anthropic") ? effortPath?.[1] : null;
  const subPath = reasoningEffort ? effortPath[2] : routePath;
  const headerThread = req.headers["thread-id"] || req.headers.thread_id;
  const nativeThread = isThreadId(headerThread) ? headerThread : null;
  let switchedModel;
  let codexRouteServiceTier = null;
  let codexRouteEffort = null;
  if (route === "openai-responses") {
    const {records, scopes} = await readCodexRoutes();
    const parent = req.headers["x-codex-parent-thread-id"];
    const own = nativeThread && records[nativeThread];
    const binding = own || scopes.get(urlSessionId) || (isThreadId(parent) && records[parent]);
    if (binding) {
      // 已打开的 CLI 可能仍使用旧地址和模型；只纠正这个线程发往旧服务商的请求。
      if (own && targetId && targetId !== own.providerId) switchedModel = own.model;
      targetId = binding.providerId;
      if (typeof binding.serviceTier === "string" && binding.serviceTier.trim()) codexRouteServiceTier = binding.serviceTier.trim();
      if (typeof binding.effort === "string" && binding.effort.trim()) codexRouteEffort = binding.effort.trim();
    }
    if (!targetId) { sendError(res, ingress, 409, "请为此 Codex 会话选择服务商"); return; }
  }

  if (req.method === "GET") {
    const cleanPath = subPath.replace(/^\/(v1|v1beta|v1alpha)(?=\/)/, "");
    if (cleanPath === "/models") {
      const cands = resolveRouteCandidates(targetId, null, urlSessionId);
      if (!cands.length) { sendError(res, route, 404, "该服务商或路由组已删除或未同步"); return; }
      const models = targetId.startsWith("group_")
        ? ["auto", ...new Set(cands.map(c => c.model).filter(Boolean))]
        : await fetchModels(cands[0].provider);
      res.writeHead(200, {"Content-Type": "application/json"});
      res.end(JSON.stringify(route === "gemini"
        ? {models: models.map(id => ({name: "models/" + id, displayName: id, supportedGenerationMethods: ["generateContent", "streamGenerateContent"]}))}
        : {object: "list", data: models.map(id => ({id, object: "model", owned_by: cands[0].provider.name}))}));
      return;
    }
    if (!(route === "gemini" && /^\/cachedContents(?:\/[^/]+)?$/.test(cleanPath))) {
      sendError(res, route, 404, "Not found");
      return;
    }
  } else if (req.method !== "POST") {
    const cleanPath = subPath.replace(/^\/(v1|v1beta|v1alpha)(?=\/)/, "");
    if (!(route === "gemini" && ["PATCH", "DELETE"].includes(req.method) && /^\/cachedContents\/[^/]+$/.test(cleanPath))) {
      sendError(res, ingress, 405, "Method not allowed");
      return;
    }
  }

  let body = {};
  if (req.method === "POST" || req.method === "PATCH") {
    try { body = await readJsonBody(req); } catch (e) { sendError(res, ingress, 400, e.message); return; }
  }
  const geminiPathModel = route === "gemini" && /^\/(?:(?:v1|v1beta|v1alpha)\/)?models\/(.+):(?:generateContent|streamGenerateContent|countTokens)$/.exec(subPath)?.[1];
  const initialRequestedModel = switchedModel || body.model || (geminiPathModel ? decodeURIComponent(geminiPathModel) : "");
  const trustedSessionId = (route === "openai-responses" && nativeThread) || urlSessionId
    || String(req.headers["x-solbraid-session-id"] || req.headers["session_id"] || req.headers["session-id"] || "");
  const inferredSessionId = trustedSessionId || (typeof body?.prompt_cache_key === "string" ? body.prompt_cache_key : "");
  const candidates = resolveRouteCandidates(targetId, initialRequestedModel, inferredSessionId);
  if (!candidates.length) { sendError(res, ingress, 404, "该服务商或路由组已删除、已停用或未同步，请在服务商设置中检查"); return; }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("Provider request timed out")), 30 * 60 * 1000);
  res.once("close", () => { if (!res.writableEnded) controller.abort(); });
  if (res.destroyed) controller.abort();
  try {
    for (let ci = 0; ci < candidates.length; ci++) {
      const picked = candidates[ci];
      const allowFailover = ci + 1 < candidates.length;
      const requestedModel = picked.model || initialRequestedModel || "";
      const desiredProto = route === "openai-responses" ? "openai_responses" : route === "anthropic" ? "anthropic_messages" : route === "gemini" ? "google_gemini" : "openai_chat";
      const targetProto = resolveNativeTarget(picked.provider, desiredProto, requestedModel).protocol;
      const mappedModel = resolveMappedModel(picked.provider, requestedModel, targetProto);
      let effectiveBody = (route !== "gemini" && mappedModel) ? {...body, model: mappedModel} : body;
      if (route === "openai-responses" && (codexRouteServiceTier || codexRouteEffort)) {
        effectiveBody = {...effectiveBody};
        // Codex CLI 会剥离其内置枚举之外的速度档位（如 ultrafast 或用户自定义档位），在本地协议网关层强制回填以确保直达 OpenAI 上游。
        if (codexRouteServiceTier && (targetProto === "openai_responses" || targetProto === "openai_chat" || PLUGIN_PROTOCOL_RE.test(String(targetProto || "")))) {
          effectiveBody.service_tier = codexRouteServiceTier;
        }
        // 自定义服务商下，网关路由上的推理强度为权威值（允许绕过 Codex CLI 对非内置自定义强度档位的限制）。
        if (codexRouteEffort) {
          effectiveBody.reasoning = {...(effectiveBody.reasoning || {}), effort: codexRouteEffort};
        }
      }
      const reqMetaExtra = {
        allowFailover,
        reasoningEffort,
        trustedSessionId,
        imageProfile: profilePath?.[1],
        sessionId: inferredSessionId,
        searchParams: upstreamQuery,
        modelAlreadyMapped: Boolean(mappedModel),
        ...((picked.fromGroup || route === "gemini") && mappedModel ? {targetModel: mappedModel} : {}),
        ...(initialRequestedModel && mappedModel && initialRequestedModel !== mappedModel ? {requestedModel: initialRequestedModel} : {}),
      };
      // The provider setting controls upstream transport; the CLI still consumes SSE.
      const wantsStream = route === "gemini"
        ? /:streamGenerateContent$/.test(subPath)
        : (route === "openai-responses" ? body.stream !== false : body.stream === true) && !/\/(?:compact|count_tokens)$/.test(subPath);
      if (wantsStream && picked.provider.requestOptions?.streamMode === "non_stream") keepProviderConnectionAlive(res);
      const attemptStarted = Date.now();
      const attempt = {provider: picked.provider, usedKeyIndex: -1};
      const provider = {...picked.provider, attempt};
      try {
        if (route === "openai-responses") await handleCodexIngress(provider, subPath, effectiveBody, req, res, controller.signal, reqMetaExtra);
        else if (route === "anthropic") await handleClaudeIngress(provider, subPath, upstreamQuery, effectiveBody, req, res, controller.signal, reqMetaExtra);
        else await handleCompatibleIngress(provider, route, subPath, effectiveBody, req, res, controller.signal, route === "gemini" ? "antigravity" : "chat", reqMetaExtra);
        if (!controller.signal.aborted && (!res.destroyed || res.writableEnded)) advanceKeyCursor(provider, attempt.usedKeyIndex);
        if (picked.fromGroup && picked.groupId && inferredSessionId) {
          setSessionRouteAffinity(picked.groupId, inferredSessionId, picked.provider.id);
        }
        return;
      } catch (err) {
        // 无论是否配置故障转移，非 FailoverError 且尚未记账的异常/取消都必须落盘，彻底杜绝单服务商失败请求在用量中心凭空消失
        if (!err?.isFailover && !err?._usageRecorded) {
          const aborted = Boolean(clientAborted(controller.signal, err) || (res.destroyed && !res.writableEnded));
          void recordUsageEvent({
            attempt, startedAt: attemptStarted,
            agent: route === "anthropic" ? "claude" : (route === "openai-responses" ? "codex" : (route === "gemini" ? "antigravity" : "chat")),
            providerId: picked.provider.id,
            providerName: picked.provider.name,
            model: mappedModel || requestedModel,
            requestedModel: requestedModel && mappedModel && requestedModel !== mappedModel ? requestedModel : "",
            contextWindow: modelContextWindow(picked.provider, requestedModel, mappedModel),
            sessionId: inferredSessionId,
            source: "gateway",
            billingKind: picked.provider.billingKind,
            priceRate: picked.provider.priceRate,
            ms: Date.now() - attemptStarted,
            status: aborted ? 499 : 502,
            err: aborted ? "客户端断开连接或请求已取消" : providerErrorMessage(err),
          });
          if (err && typeof err === "object") err._usageRecorded = true;
        }
        if (allowFailover && canRetryProviderResponse(res) && !controller.signal.aborted && !clientAborted(controller.signal, err)) {
          continue;
        }
        throw err;
      }
    }
  } catch (error) {
    if (!res.destroyed && !res.writableEnded) {
      const status = error?.isFailover && error.status ? error.status : 502;
      const msg = error?.isFailover ? error.message : `服务商 ${candidates[candidates.length - 1].provider.name} 请求失败：${providerErrorMessage(error)}`;
      sendError(res, route, status, msg);
    }
  } finally {
    clearTimeout(timer);
    controller.abort();
    if (!res.destroyed && !res.writableEnded) {
      try { res.end(); } catch {}
    }
  }
}

function positiveModelNumber(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : undefined;
}

const CATALOG_MERGE_KEYS = ["contextWindow", "maxOutputTokens", "inputTypes", "supportsReasoning"];

/** The input kinds a /models row names, in the shapes vendors list them. */
function catalogInputs(raw) {
  const modalities = raw.modalities;
  const candidates = [
    raw.architecture?.input_modalities,
    modalities?.input,
    modalities?.input_modalities,
    Array.isArray(modalities) ? modalities : undefined,
    raw.input_modalities,
    raw.input,
  ];
  for (const value of candidates) {
    const inputs = normalizeInputTypes(value);
    if (inputs.length) return inputs;
  }
  if (raw.supports_images === true) return ["text", "image"];
  if (raw.supports_images === false) return ["text"];
  return undefined;
}

/** Fill what the live list left out from models.dev; live fields always win. */
function mergeModelsDevCapability(entry, provider) {
  const known = modelsDevCapability(provider, entry.id);
  if (!known) return;
  for (const key of CATALOG_MERGE_KEYS) {
    if (entry[key] === undefined && known[key] !== undefined) entry[key] = known[key];
  }
}

/** Normalize the vendor-specific /models payload into the capability fields Solbraid edits. */
function catalogEntry(raw, proto, provider) {
  if (typeof raw === "string") return {id: raw};
  if (!raw || typeof raw !== "object") return null;
  const id = String(raw.id || raw.name || "").replace(/^models\//, "").trim();
  if (!id) return null;
  const entry = {id};
  const displayName = String(raw.display_name || raw.displayName || raw.name || "").trim();
  if (displayName && displayName !== id) entry.name = displayName;
  if (proto === "google_gemini") {
    entry.contextWindow = positiveModelNumber(raw.inputTokenLimit);
    entry.maxOutputTokens = positiveModelNumber(raw.outputTokenLimit);
    if (raw.supportedGenerationMethods?.includes("embedContent")) entry.supportsReasoning = false;
  } else {
    const contextWindow = raw.context_length ?? raw.context_window ?? raw.limit?.context ?? raw.inputTokenLimit ?? raw.max_input_tokens;
    const maxOutputTokens = raw.top_provider?.max_completion_tokens ?? raw.max_completion_tokens ?? raw.max_output_tokens ?? raw.outputTokenLimit
      ?? raw.limit?.output ?? raw.max_output_length;
    const inputs = catalogInputs(raw);
    const supported = Array.isArray(raw.supported_parameters) ? raw.supported_parameters.map(item => String(item).toLowerCase()) : [];
    entry.contextWindow = positiveModelNumber(contextWindow);
    entry.maxOutputTokens = positiveModelNumber(maxOutputTokens);
    if (inputs) entry.inputTypes = inputs;
    const nestedReasoning = raw.capabilities?.reasoning?.supported;
    if (nestedReasoning === true || raw.reasoning === true || supported.includes("reasoning_effort") || supported.includes("reasoning") || supported.includes("thinking")) {
      entry.supportsReasoning = true;
    } else if (nestedReasoning === false) {
      entry.supportsReasoning = false;
    }
  }
  mergeModelsDevCapability(entry, provider);
  return Object.fromEntries(Object.entries(entry).filter(([, value]) => value !== undefined));
}

async function fetchModelCatalog(provider) {
  warmModelsDevCatalog();
  const plugMatch = PLUGIN_PROTOCOL_RE.exec(String(provider.protocol || ""));
  if (plugMatch) {
    const translatorId = plugMatch[1].toLowerCase();
    let activeList;
    try {
      activeList = await callPluginCtlBridge("list", {});
    } catch (err) {
      throw new Error(`无法检查插件协议「plugin:${translatorId}」状态：${err?.message || err}`);
    }
    const found = Array.isArray(activeList?.translators) && activeList.translators.some(t => String(t?.id || "").toLowerCase() === translatorId);
    if (!found) {
      throw new Error(`插件协议「plugin:${translatorId}」未加载或所属插件已卸载/停用，请先启用对应插件或切换协议`);
    }
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 20000);
  try {
    let url, extra = {};
    const proto = provider.chatUrl ? "openai_chat" : provider.protocol;
    const base = provider.chatUrl || provider.baseUrl;
    if (proto === "anthropic_messages") {
      url = joinUrl(base, "/v1/models", provider.queryParams);
      extra = {"anthropic-version": "2023-06-01"};
    } else if (proto === "google_gemini") {
      url = joinUrl(base, "/models", {pageSize: "200", ...provider.queryParams});
    } else {
      url = joinUrl(base, "/models", provider.queryParams, !PLUGIN_PROTOCOL_RE.test(String(proto)));
    }
    const entries = orderedKeyEntries(provider, proto);
    let resp = null;
    for (let i = 0; i < entries.length; i++) {
      const {key, meta: keyMeta} = entries[i];
      const preferredAuth = proto === "anthropic_messages" ? (learnedAnthropicAuth.get(provider.id) || provider.authMode) : provider.authMode;
      const headers = buildHeaders(provider, extra, key, preferredAuth);
      delete headers["Content-Type"];
      const tOpts = transportOptsFor(provider, keyMeta);
      resp = await unwrapBusinessErrorResponse(url, await safeFetch(url, {method: "GET", headers, signal: controller.signal, transportOpts: tOpts}));
      if (resp.ok) break;
      if (proto === "anthropic_messages" && provider.anthropicAuthFallback && (resp.status === 401 || resp.status === 403) && key && preferredAuth !== "none") {
        resp.body?.cancel?.().catch(() => {});
        const alt = preferredAuth === "x-api-key" ? "bearer" : "x-api-key";
        const h2 = buildHeaders(provider, extra, key, alt);
        delete h2["Content-Type"];
        resp = await unwrapBusinessErrorResponse(url, await safeFetch(url, {method: "GET", headers: h2, signal: controller.signal, transportOpts: tOpts}));
        if (resp.ok) {
          setLearnedAnthropicAuth(provider.id, alt);
          break;
        }
      }
      if (i + 1 < entries.length) {
        resp.body?.cancel?.().catch(() => {});
      }
    }
    if (!resp || !resp.ok) {
      const err = new Error(`HTTP ${resp?.status || 0}: ${resp ? await readErrorText(resp, provider) : "无响应"}`);
      err.httpStatus = resp?.status || 0;
      throw err;
    }
    const data = await resp.json();
    const rawList = proto === "google_gemini"
      ? (data.models ?? []).filter((m) => !Array.isArray(m.supportedGenerationMethods) || m.supportedGenerationMethods.includes("generateContent"))
      : (Array.isArray(data.data) ? data.data : (Array.isArray(data.models) ? data.models : []));
    const catalog = [];
    const seen = new Set();
    for (const raw of rawList) {
      const entry = catalogEntry(raw, proto, provider);
      if (!entry || seen.has(entry.id)) continue;
      seen.add(entry.id);
      catalog.push(entry);
    }
    catalog.sort((a, b) => a.id.localeCompare(b.id));
    return {models: catalog.map(entry => entry.id), catalog};
  } finally { clearTimeout(timer); }
}

async function fetchModels(provider) {
  return (await fetchModelCatalog(provider)).models;
}

async function pingProviderCompletion(provider, modelHint) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("推理实测超时（25s）")), 25_000);
  const started = Date.now();
  try {
    let model = String(modelHint || provider.models?.[0] || "").trim();
    if (!model) {
      const list = await fetchModels(provider).catch(() => []);
      model = list[0] || "";
    }
    if (!model) throw new Error("请先填写或获取至少 1 个模型 ID 再进行推理实测");
    const mapped = resolveMappedModel(provider, model);
    const target = resolveNativeTarget(provider, provider.protocol, mapped);
    if (PLUGIN_PROTOCOL_RE.test(String(target.protocol || ""))) {
      const {translatorId, upstream: plugUp} = await runPluginProtocolUpstream(
        provider,
        target,
        {model: mapped, max_tokens: 16, stream: false, messages: [{role: "user", content: "Reply OK"}]},
        "ping",
        controller.signal,
      );
      const ttftMs = Date.now() - started;
      if (!plugUp.ok) throw new Error(`HTTP ${plugUp.status}: ${await readErrorText(plugUp, provider)}`);
      const raw = await plugUp.text();
      let parsedUp = raw;
      try { parsedUp = JSON.parse(raw); } catch {}
      const translated = await callPluginCtlBridge("translateResponse", {
        translatorId,
        response: parsedUp,
        context: {route: "ping", model: mapped, stream: false},
      });
      const latencyMs = Date.now() - started;
      const preview = extractTranslatedText(translated) || "OK";
      return {
        ok: true,
        status: plugUp.status,
        model,
        mappedModel: mapped,
        protocol: target.protocol,
        ttftMs,
        latencyMs,
        preview: String(preview).trim().replace(/\s+/g, " ").slice(0, 60),
      };
    }
    let resp;
    if (target.protocol === "anthropic_messages") {
      resp = await fetchWithKeyPool(
        provider,
        joinUrl(target.baseUrl, "/v1/messages", provider.queryParams),
        {model: mapped, max_tokens: 16, messages: [{role: "user", content: "Reply OK"}]},
        {"anthropic-version": "2023-06-01"},
        controller.signal,
        {isAnthropic: true},
      );
    } else if (target.protocol === "google_gemini") {
      resp = await fetchWithKeyPool(
        provider,
        joinUrl(target.baseUrl, `/models/${encodeURIComponent(mapped.replace(/^models\//, ""))}:generateContent`, provider.queryParams),
        {contents: [{role: "user", parts: [{text: "Reply OK"}]}], generationConfig: {maxOutputTokens: 16}},
        {},
        controller.signal,
        {model: mapped},
      );
    } else if (target.protocol === "openai_responses") {
      resp = await fetchWithKeyPool(
        provider,
        joinUrl(target.baseUrl, "/responses", provider.queryParams),
        {model: mapped, input: "Reply OK", max_output_tokens: 16},
        {},
        controller.signal,
      );
    } else {
      resp = await fetchWithKeyPool(
        provider,
        joinUrl(target.baseUrl, "/chat/completions", provider.queryParams),
        {model: mapped, max_tokens: 16, messages: [{role: "user", content: "Reply OK"}]},
        {},
        controller.signal,
      );
    }
    const ttftMs = Date.now() - started;
    if (!resp.ok) throw new Error(`HTTP ${resp.status}: ${await readErrorText(resp, provider)}`);
    const raw = await resp.text();
    const latencyMs = Date.now() - started;
    let preview = "";
    try {
      const j = JSON.parse(raw);
      if (j?.error?.message || (typeof j?.code === "number" && j.code >= 400 && j.msg)) {
        throw new Error(j?.error?.message || j.msg);
      }
      preview = j?.choices?.[0]?.message?.content
        || j?.content?.[0]?.text
        || j?.output_text
        || j?.output?.[0]?.content?.[0]?.text
        || j?.candidates?.[0]?.content?.parts?.[0]?.text
        || "OK";
    } catch (e) {
      if (e instanceof SyntaxError) preview = raw.slice(0, 60);
      else throw e;
    }
    return {
      ok: true,
      status: resp.status,
      model,
      mappedModel: mapped,
      protocol: target.protocol,
      ttftMs,
      latencyMs,
      preview: String(preview).trim().replace(/\s+/g, " ").slice(0, 60),
    };
  } finally { clearTimeout(timer); }
}

function output(packet) {
  if (closing) return;
  process.stdout.write(JSON.stringify(packet) + "\n");
}

async function dispatch(method, params) {
  if (method === "initialize") {
    if (initialized) throw new Error("Provider gateway already initialized");
    const restored = params?.galiaisRestoreGateway;
    if (restored) {
      if (!Number.isInteger(restored.port) || restored.port < 1024 || restored.port > 65535 ||
          typeof restored.token !== "string" || !/^[a-f0-9]{64}$/.test(restored.token)) {
        throw new Error("Invalid provider gateway recovery state");
      }
      localToken = restored.token;
      initialized = true;
      if (restored.config) await dispatch("providers/sync", restored.config);
    }
    server = http.createServer((req, res) => { handleHttp(req, res).catch(error => {
      if (res.headersSent) res.destroy();
      else sendError(res, req.url?.startsWith("/anthropic/") ? "anthropic" : req.url?.startsWith("/gemini/") ? "gemini" : "openai", 502, error.message);
    }); });
    // 禁用 Node 默认 5 分钟 requestTimeout 与 5 秒短 keepAliveTimeout，防止长流式思考被强断或回环复连竞态 EOF
    server.requestTimeout = 0;
    server.headersTimeout = 0;
    server.timeout = 0;
    server.keepAliveTimeout = 65_000;
    await new Promise((resolve, reject) => {
      server.once("error", reject);
      server.listen(restored?.port || 0, "127.0.0.1", resolve);
    });
    port = server.address().port;
    initialized = true;
    return {port, token: localToken, protocols: [...PROTOCOLS]};
  }
  if (!initialized) throw new Error("Provider gateway not initialized");
  if (method === "network/reset") {
    resetUpstreamAgents();
    return {ok: true};
  }
  if (method === "providers/codexRoute") {
    if (!isThreadId(params.threadId)) throw new Error("Codex 线程标识无效");
    const route = (await readCodexRoutes()).records[params.threadId];
    if (route || !params.parentId) return route || {};
    return await changeCodexRoute({threadId: params.threadId, parentId: params.parentId});
  }
  if (method === "providers/setCodexRoute") return await changeCodexRoute(params);
  if (method === "providers/removeCodexRoute") return await changeCodexRoute(params, true);
  if (method === "providers/sync") {
    const list = Array.isArray(params.providers) ? params.providers : [];
    const next = new Map();
    for (const item of list) {
      const normalized = normalizeProvider(item);
      next.set(normalized.id, normalized);
    }
    providers.clear();
    for (const [k, v] of next) providers.set(k, v);
    for (const k of [...keyCooldowns.keys()]) {
      const pid = k.split(":")[0];
      if (!providers.has(pid)) keyCooldowns.delete(k);
    }
    for (const pid of [...keyCursors.keys()]) if (!providers.has(pid)) keyCursors.delete(pid);
    for (const pid of [...learnedAnthropicAuth.keys()]) if (!providers.has(pid)) learnedAnthropicAuth.delete(pid);
    routingGroups.clear();
    for (const g of (Array.isArray(params.routingGroups) ? params.routingGroups : [])) {
      if (g && typeof g.id === "string" && g.id.trim() && Array.isArray(g.targets)) {
        routingGroups.set(g.id.trim(), {
          id: g.id.trim(),
          name: String(g.name || g.id),
          strategy: String(g.strategy || "failover"),
          targets: g.targets.filter(t => t && typeof t.providerId === "string" && typeof t.model === "string"),
        });
      }
    }
    for (const gid of [...groupCursors.keys()]) if (!routingGroups.has(gid)) groupCursors.delete(gid);
    for (const [k, pid] of [...sessionRouteAffinity.entries()]) {
      const gid = k.split(":")[0];
      if (!routingGroups.has(gid) || !providers.has(pid)) sessionRouteAffinity.delete(k);
    }
    return {count: providers.size, groupCount: routingGroups.size};
  }
  if (method === "providers/health") {
    const now = Date.now();
    const statuses = {};
    for (const [pid, p] of providers) {
      const keyCount = p.apiKeys.length;
      let coolingCount = 0;
      let maxCooldownSec = 0;
      for (let i = 0; i < Math.max(1, keyCount); i++) {
        const until = keyCooldowns.get(`${pid}:${i}`) || 0;
        if (until > now) {
          coolingCount++;
          maxCooldownSec = Math.max(maxCooldownSec, Math.ceil((until - now) / 1000));
        } else if (until > 0) {
          keyCooldowns.delete(`${pid}:${i}`);
        }
      }
      statuses[pid] = {
        enabled: p.enabled,
        keyCount,
        coolingCount,
        maxCooldownSec,
        learnedAnthropicAuth: learnedAnthropicAuth.get(pid) || null,
        learnedZhipuCoding: learnedZhipuCoding.has(pid),
      };
    }
    return {
      ok: true,
      port,
      providerCount: providers.size,
      groupCount: routingGroups.size,
      providers: statuses,
    };
  }
  if (method === "providers/detect") {
    const p = normalizeProvider(params.provider);
    p.baseUrl = validateUrl(params.provider.baseUrl, true);
    const tOpts = transportOptsFor(p);
    return await detectProviderEndpoint(p, (candidate, url, init) => safeFetch(url, {
      ...init,
      headers: buildHeaders(candidate, candidate.protocol === "anthropic_messages" ? {"anthropic-version": "2023-06-01"} : {}),
      transportOpts: tOpts,
    }));
  }
  if (method === "providers/listModels") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    return await fetchModelCatalog(p);
  }
  if (method === "providers/test") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    const started = Date.now();
    try {
      const {models, catalog} = await fetchModelCatalog(p);
      return {
        ok: true,
        latencyMs: Date.now() - started,
        modelCount: models.length,
        models,
        catalog,
        sampleModels: models.slice(0, 5),
        learnedAnthropicAuth: learnedAnthropicAuth.get(p.id) || null,
      };
    } catch (err) {
      // Auto-suggest /v1 if bare URL returned 404
      if (err?.httpStatus === 404) {
        try {
          const u = new URL(p.baseUrl);
          if (!/\/v\d+(?:beta\d*)?\/?$/i.test(u.pathname)) {
            const withV1 = p.baseUrl.replace(/\/+$/, "") + (p.protocol === "google_gemini" ? "/v1beta" : "/v1");
            const {models: altModels, catalog: altCatalog} = await fetchModelCatalog({...p, baseUrl: withV1, chatUrl: ""});
            return {
              ok: true,
              latencyMs: Date.now() - started,
              modelCount: altModels.length,
              models: altModels,
              catalog: altCatalog,
              sampleModels: altModels.slice(0, 5),
              suggestedBaseUrl: withV1,
              autoFixNote: `原地址缺少版本路径，已自动探测到可用地址：${withV1}`,
            };
          }
        } catch {}
      }
      // Auto-suggest paired China/Global region if 401
      if (err?.httpStatus === 401 || err?.httpStatus === 403) {
        const pair = pairedRegionAlternateUrl(p.baseUrl);
        if (pair) {
          try {
            const {models: altModels, catalog: altCatalog} = await fetchModelCatalog({...p, baseUrl: pair.url, chatUrl: ""});
            return {
              ok: true,
              latencyMs: Date.now() - started,
              modelCount: altModels.length,
              models: altModels,
              catalog: altCatalog,
              sampleModels: altModels.slice(0, 5),
              suggestedBaseUrl: pair.url,
              autoFixNote: `当前密钥在${pair.fromRegion}返回 ${err.httpStatus}，在${pair.toRegion}（${pair.url}）验证通过！`,
            };
          } catch {}
        }
      }
      throw err;
    }
  }
  if (method === "providers/ping") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    return await pingProviderCompletion(p, params.model || null);
  }
  if (method === "providers/balance") {
    const force = Boolean(params.force);
    const makeFetcher = (prov) => {
      const tOpts = transportOptsFor(prov);
      return (u, init) => safeFetch(u, {...init, transportOpts: tOpts});
    };
    if (params.provider || params.providerId) {
      const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
      if (!p) throw new Error("Provider not found");
      return await queryProviderBalance(p, makeFetcher(p), {force});
    }
    const results = {};
    await Promise.all([...providers.values()].filter(p => p.enabled && p.balanceConfig?.mode !== "off").map(async p => {
      try {
        results[p.id] = await queryProviderBalance(p, makeFetcher(p), {force});
      } catch (e) {
        results[p.id] = {ok: false, error: e?.message || String(e)};
      }
    }));
    return {ok: true, balances: results};
  }
  if (method === "providers/probeMatrix") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    let targetModels = Array.isArray(params.models) && params.models.length > 0 ? params.models : p.models;
    if (!targetModels || targetModels.length === 0) {
      targetModels = await fetchModels(p).catch(() => []);
    }
    if (!targetModels.length) throw new Error("请先拉取或添加至少 1 个模型再执行协议矩阵探测");
    const tOpts = transportOptsFor(p);
    return await probeModelProtocolMatrix(p, async (cand, url, init) => {
      const auth = cand.protocol === "anthropic_messages" ? (learnedAnthropicAuth.get(p.id) || cand.authMode) : cand.authMode;
      const extra = cand.protocol === "anthropic_messages" ? {"anthropic-version": "2023-06-01"} : {};
      const raw = await safeFetch(url, {...init, headers: buildHeaders(cand, extra, null, auth, {model: JSON.parse(init.body).model || decodeURIComponent(new URL(url).pathname.split("/models/").pop().split(":")[0])}), transportOpts: tOpts});
      return await unwrapBusinessErrorResponse(url, raw);
    }, {models: targetModels});
  }
  if (method === "providers/probeKeyModels") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    const keys = p.apiKeys || [];
    if (keys.length < 2) throw new Error("需要至少 2 个 API Key 才能执行多 Key 模型子集探测");
    const lists = await Promise.all(keys.map(async (k, idx) => {
      const single = {...p, apiKey: k, apiKeys: [k], keyMeta: p.keyMeta?.[idx] ? [p.keyMeta[idx]] : []};
      try {
        const ms = await fetchModels(single);
        return {index: idx, ok: true, models: ms};
      } catch (e) {
        return {index: idx, ok: false, models: [], error: e?.message || String(e)};
      }
    }));
    const union = new Set();
    for (const item of lists) for (const m of item.models) union.add(m);
    // Only bind subset models when a key's list is strictly smaller than the union
    const results = lists.map(item => ({
      ...item,
      isSubset: item.ok && item.models.length > 0 && item.models.length < union.size,
      recommendedModels: (item.ok && item.models.length > 0 && item.models.length < union.size) ? item.models : [],
    }));
    return {ok: true, totalUnion: union.size, keys: results};
  }
  if (method === "providers/diagnose") {
    const p = params.provider ? normalizeProvider(params.provider) : providers.get(String(params.providerId ?? ""));
    if (!p) throw new Error("Provider not found");
    const checks = [];
    const fixes = {};
    const tOpts = transportOptsFor(p);
    const t0 = Date.now();
    // 1. Multi-protocol zero-cost detection
    let detected = null;
    try {
      const rawDetectP = {...p, baseUrl: validateUrl(params.provider?.baseUrl || p.baseUrl, true)};
      detected = await detectProviderEndpoint(rawDetectP, (cand, url, init) => safeFetch(url, {
        ...init,
        headers: buildHeaders(cand, cand.protocol === "anthropic_messages" ? {"anthropic-version": "2023-06-01"} : {}),
        transportOpts: tOpts,
      }), {timeoutMs: 12000, attemptTimeoutMs: 4000});
      checks.push({
        step: "protocols",
        ok: true,
        ms: detected.latencyMs,
        title: `协议探测通过（${detected.supportedProtocols?.length || 1} 种协议）`,
        detail: `可用协议：${(detected.supportedProtocols || [detected.protocol]).join(", ")}；主地址：${detected.baseUrl}`,
      });
      if (detected.discoveredEndpoints && Object.keys(detected.discoveredEndpoints).length > 1) {
        fixes.discoveredEndpoints = detected.discoveredEndpoints;
      }
      if (detected.baseUrl && detected.baseUrl !== p.baseUrl) fixes.suggestedBaseUrl = detected.baseUrl;
      if (detected.authMode && detected.authMode !== p.authMode) fixes.suggestedAuthMode = detected.authMode;
    } catch (e) {
      const msg = providerErrorMessage(e);
      const isCertErr = /CERT_|UNABLE_TO_VERIFY|SELF_SIGNED|DEPTH_ZERO/i.test(msg);
      checks.push({
        step: "protocols",
        ok: false,
        ms: Date.now() - t0,
        title: isCertErr ? "TLS 证书校验失败" : "自动协议探测未通过",
        detail: isCertErr ? `${msg} — 若为内网/自签证书中转，可开启「允许自签证书 TLS」` : msg,
      });
      if (isCertErr) fixes.insecureTls = true;
    }
    // 2. Models list + /v1 or China<->Global region auto-check
    let models = detected?.models || [];
    const tModels = Date.now();
    try {
      const probeP = fixes.suggestedBaseUrl ? {...p, baseUrl: fixes.suggestedBaseUrl} : p;
      models = await fetchModels(probeP);
      checks.push({
        step: "models",
        ok: true,
        ms: Date.now() - tModels,
        title: `模型列表拉取成功（${models.length} 个）`,
        detail: models.slice(0, 5).join(", ") || "服务商返回空模型列表，可手动填写模型 ID",
      });
      const learnedAuth = learnedAnthropicAuth.get(p.id);
      if (learnedAuth && learnedAuth !== p.authMode && p.protocol === "anthropic_messages") {
        fixes.learnedAnthropicAuth = learnedAuth;
      }
    } catch (e) {
      let detail = providerErrorMessage(e);
      if (e?.httpStatus === 401 || e?.httpStatus === 403) {
        const pair = pairedRegionAlternateUrl(p.baseUrl);
        if (pair) {
          try {
            const altModels = await fetchModels({...p, baseUrl: pair.url, chatUrl: ""});
            models = altModels;
            fixes.suggestedBaseUrl = pair.url;
            detail = `当前${pair.fromRegion}鉴权失败，已自动验证${pair.toRegion}（${pair.url}）可用（${altModels.length} 个模型）`;
          } catch {}
        }
      }
      checks.push({
        step: "models",
        ok: Boolean(fixes.suggestedBaseUrl && models.length > 0),
        ms: Date.now() - tModels,
        title: fixes.suggestedBaseUrl && models.length > 0 ? "已自动发现可用区域地址" : "模型列表拉取失败",
        detail,
      });
    }
    // 3. Minimal inference Ping with cheapest model
    const probeModel = params.model || pickCheapestProbeModel(models.length ? models : p.models, p.protocol);
    if (probeModel) {
      const tPing = Date.now();
      try {
        const pingTarget = fixes.suggestedBaseUrl ? {...p, baseUrl: fixes.suggestedBaseUrl} : p;
        const res = await pingProviderCompletion(pingTarget, probeModel);
        checks.push({
          step: "ping",
          ok: true,
          ms: res.latencyMs,
          title: `推理实测通过（${res.mappedModel}）`,
          detail: `TTFT ${res.ttftMs}ms / 总 ${res.latencyMs}ms · 回复「${res.preview}」`,
        });
      } catch (e) {
        const msg = providerErrorMessage(e);
        checks.push({
          step: "ping",
          ok: false,
          ms: Date.now() - tPing,
          title: `推理实测失败（${probeModel}）`,
          detail: msg,
        });
        if (/stream|sse|premature|eof|socket/i.test(msg)) fixes.suggestNonStream = true;
      }
    }
    // 4. Auto balance check
    let balance = null;
    if (p.balanceConfig?.mode !== "off") {
      try {
        const balTarget = fixes.suggestedBaseUrl ? {...p, baseUrl: fixes.suggestedBaseUrl} : p;
        balance = await queryProviderBalance(balTarget, (u, init) => safeFetch(u, {...init, transportOpts: tOpts}), {force: true});
        if (balance?.ok) {
          checks.push({
            step: "balance",
            ok: true,
            ms: 0,
            title: `余额读取成功（${balance.display}）`,
            detail: `来源：${balance.source}`,
          });
        }
      } catch {}
    }
    return {
      ok: checks.some(c => c.ok),
      checks,
      fixes,
      models,
      balance,
      totalMs: Date.now() - t0,
    };
  }
  if (method === "providers/resetCooldowns") {
    const pid = params.providerId ? String(params.providerId) : "";
    let cleared = 0;
    for (const k of [...keyCooldowns.keys()]) {
      if (!pid || k.startsWith(pid + ":")) { keyCooldowns.delete(k); cleared++; }
    }
    if (pid) {
      learnedAnthropicAuth.delete(pid);
      learnedZhipuCoding.delete(pid);
    } else {
      learnedAnthropicAuth.clear();
      learnedZhipuCoding.clear();
    }
    saveLearnedState();
    return {ok: true, cleared};
  }
  throw new Error("Unsupported gateway method: " + method);
}

function shutdown() {
  if (closing) return;
  closing = true;
  try { upstreamAgents.http.destroy(); } catch {}
  try { upstreamAgents.https.destroy(); } catch {}
  providers.clear();
  routingGroups.clear();
  server?.close();
  process.stdin.pause();
  process.stdin.unref?.();
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  let buffered = Buffer.alloc(0);
  process.stdin.on("data", (chunk) => {
    try {
      buffered = Buffer.concat([buffered, chunk]);
      let end;
      while ((end = buffered.indexOf(10)) >= 0) {
        if (end > MAX_RPC) throw new Error("Gateway RPC input exceeded");
        const line = buffered.subarray(0, end);
        buffered = buffered.subarray(end + 1);
        const packet = JSON.parse(new TextDecoder("utf-8", {fatal: true}).decode(line));
        if (packet.method === "initialized" && packet.id === undefined) continue;
        if (packet.id === undefined) continue;
        dispatch(String(packet.method ?? ""), packet.params ?? {})
          .then((result) => output({id: packet.id, result}), (error) => output({id: packet.id, error: {code: -32000, message: error.message}}));
      }
      if (buffered.length > MAX_RPC) throw new Error("Gateway RPC input exceeded");
    } catch { process.exitCode = 1; shutdown(); }
  });
  process.stdin.once("end", shutdown);
  process.stdin.once("error", shutdown);
  process.stdout.once("error", shutdown);
  for (const sig of ["SIGTERM", "SIGINT"]) process.once(sig, shutdown);
}
