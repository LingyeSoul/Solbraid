import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {
  applyExtraBody, interpolateHeaders, unwrapBusinessErrorResponse,
  zhipuCodingFallbackUrl, pairedRegionAlternateUrl, enforceMaxImages, maybeFixUnsupportedParamBody,
} from "../runtime/provider-quirks.mjs";
import {evaluateBalanceFormula, parseRelayBalancePayload} from "../runtime/provider-balance.mjs";
import {geminiToResponsesRequest} from "../runtime/provider-translators.mjs";

const root = fileURLToPath(new URL("../", import.meta.url));
const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-provider-adv-"));

// 1. Pure unit assertions for quirks & balance math
{
  const out = applyExtraBody(
    {model: "gpt-5", temperature: 0.9, service_tier: "default"},
    {
      temperature: 0.2,
      "!service_tier": "flex",
      "!model": "evil-override",
      metadata: {sid: "${sessionId}", tid: "${threadId}", sub: "${subagentId}", m: "${model}"},
    },
    {sessionId: "s-1", threadId: "t-2", subagentId: "sub-3", model: "gpt-5"},
  );
  assert.equal(out.temperature, 0.9, "plain key must not overwrite existing field");
  assert.equal(out.service_tier, "flex", "!key must force-overwrite field");
  assert.equal(out.model, "gpt-5", "reserved field must never be overwritten");
  assert.deepEqual(out.metadata, {sid: "s-1", tid: "t-2", sub: "sub-3", m: "gpt-5"});

  const hdrs = interpolateHeaders({"x-sid": "${sessionId}", "x-bad": "a\nb"}, {sessionId: "abc"});
  assert.equal(hdrs["x-sid"], "abc");
  assert.equal(hdrs["x-bad"], "a b");

  const fakeZhipu = new Response(JSON.stringify({code: 1000, msg: "身份验证失败。", success: false}), {
    status: 200, headers: {"content-type": "application/json"},
  });
  const unwrapped = await unwrapBusinessErrorResponse("https://open.bigmodel.cn/api/v1/responses", fakeZhipu);
  assert.equal(unwrapped.status, 401);

  assert.equal(
    zhipuCodingFallbackUrl("https://open.bigmodel.cn/api/paas/v4/chat/completions", 429, '{"error":{"code":"1113","message":"余额不足"}}'),
    "https://open.bigmodel.cn/api/coding/paas/v4/chat/completions",
  );
  assert.equal(pairedRegionAlternateUrl("https://api.moonshot.cn/v1")?.url, "https://api.moonshot.ai/v1");

  const imgPayload = {
    messages: [
      {role: "user", content: [{type: "image_url", image_url: {url: "a"}}, {type: "image_url", image_url: {url: "b"}}]},
      {role: "user", content: [{type: "image_url", image_url: {url: "c"}}]},
    ],
  };
  const capped = enforceMaxImages(imgPayload, "openai_chat", 2);
  assert.equal(capped.messages[0].content[0].type, "text");
  assert.equal(capped.messages[0].content[1].type, "image_url");
  assert.equal(capped.messages[1].content[0].type, "image_url");

  const strippedTemp = maybeFixUnsupportedParamBody({model: "o3", temperature: 0.5}, "openai_chat", 400, "Unsupported parameter: 'temperature'");
  assert.equal("temperature" in strippedTemp.body, false);
  const swappedMax = maybeFixUnsupportedParamBody({model: "gpt-5", max_tokens: 100}, "openai_chat", 400, "Unsupported parameter: 'max_tokens'. Use 'max_completion_tokens' instead.");
  assert.equal(swappedMax.body.max_completion_tokens, 100);
  assert.equal("max_tokens" in swappedMax.body, false);

  assert.equal(evaluateBalanceFormula({data: {quota: 2500000}}, "$data.quota / 500000"), 5);
  assert.equal(evaluateBalanceFormula({a: 10, b: 2}, "(a - b) * 3 / 4"), 6);
  assert.equal(evaluateBalanceFormula({a: 10}, "a / 0"), null);
  assert.equal(parseRelayBalancePayload("newapi", {data: {unlimited_quota: true}})?.unlimited, true);
  assert.equal(parseRelayBalancePayload("newapi", {data: {unlimited_quota: false, total_available: 1500000}})?.amount, 3);
  assert.equal(parseRelayBalancePayload("sub2api", {data: {remaining: 12.5, currency: "USD"}})?.display, "$12.50");

  // Gemini cross-protocol tool history with thoughtSignature, thought-only parts, orphan response & native built-in tools
  const gemSigned = geminiToResponsesRequest({
    contents: [
      {role: "user", parts: [{text: "https://lm.ikale.io/"}]},
      {role: "model", parts: [
        {thought: true, thoughtSignature: "opaque-thought-sig"},
        {functionCall: {name: "fetch_url", args: {url: "https://lm.ikale.io/"}}, thoughtSignature: "skip_thought_signature_validator"},
      ]},
      {role: "user", parts: [{functionResponse: {name: "fetch_url", response: {status: 200}}}]},
      {role: "user", parts: [{functionResponse: {name: "orphan_tool", response: {ok: true}}}]},
    ],
    tools: [
      {googleSearch: {}},
      {urlContext: {}},
      {functionDeclarations: [{name: "fetch_url", description: "Fetch URL", parameters: {type: "OBJECT", properties: {url: {type: "STRING"}}}}]},
    ],
  }, "claude-sonnet-4-6", {sessionId: "df39370c"});
  assert.equal(gemSigned.input.filter(x => x.type === "function_call").length, 1);
  assert.equal(gemSigned.input.filter(x => x.type === "function_call_output").length, 1);
  assert.equal(gemSigned.tools.length, 1);
  assert.equal(gemSigned.tools[0].name, "fetch_url");
}

// 2. End-to-end gateway integration tests
const seenRequests = [];
const upstream = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const raw = Buffer.concat(chunks).toString("utf8");
  let body = {};
  try { body = JSON.parse(raw || "{}"); } catch {}
  const url = new URL(req.url, "http://127.0.0.1");
  seenRequests.push({path: url.pathname, method: req.method, headers: req.headers, body});
  const json = (status, obj, extraHeaders = {}) => {
    res.writeHead(status, {"content-type": "application/json", ...extraHeaders});
    res.end(JSON.stringify(obj));
  };

  // Multi-protocol relay endpoints
  if (url.pathname === "/api/usage/token") return json(200, {data: {unlimited_quota: false, total_available: 5000000}});
  if (url.pathname === "/custom-bal") return json(200, {account: {credits: 7500000}});
  if (url.pathname === "/v1/models" || url.pathname === "/models") {
    const auth = req.headers.authorization || "";
    if (auth.includes("key-claude")) return json(200, {data: [{id: "claude-sonnet-4-6"}]});
    if (auth.includes("key-gpt")) return json(200, {data: [{id: "gpt-5-mini"}]});
    return json(200, {data: [{id: "gpt-5-mini"}, {id: "claude-sonnet-4-6"}]});
  }
  if (url.pathname === "/bare/models") return json(404, {error: {message: "Not found"}});
  if (url.pathname === "/bare/v1/models") return json(200, {data: [{id: "bare-v1-model"}]});

  if (url.pathname === "/v1/messages") {
    if (!body.model) return json(400, {error: {message: "model is required"}});
    if (body.model === "gpt-5-mini") return json(400, {error: {message: "model not served on anthropic"}});
    return json(200, {
      id: "m1", type: "message", role: "assistant", model: body.model,
      content: [{type: "text", text: "OK-ANTH"}], usage: {input_tokens: 1, output_tokens: 1},
    }, {"x-oneapi-request-id": "req-anth-42"});
  }
  if (url.pathname === "/v1/responses") {
    if (!body.model) return json(400, {error: {message: "model is required"}});
    if (body.model === "claude-sonnet-4-6") return json(400, {error: {message: "model not served on responses"}});
    return json(200, {
      id: "r1", object: "response", status: "completed", model: body.model,
      output: [{type: "message", role: "assistant", content: [{type: "output_text", text: "OK-RESP"}]}],
      usage: {input_tokens: 1, output_tokens: 1},
    }, {"x-oneapi-request-id": "req-resp-99"});
  }
  if (url.pathname === "/v1/chat/completions") {
    if (!body.model) return json(400, {error: {message: "model is required"}});
    if (body.temperature !== undefined && body.model === "no-temp-model") {
      return json(400, {error: {message: "Unsupported parameter: 'temperature' is not supported for this model"}});
    }
    return json(200, {
      id: "c1", object: "chat.completion", model: body.model,
      choices: [{index: 0, message: {role: "assistant", content: "OK-CHAT"}, finish_reason: "stop"}],
      usage: {prompt_tokens: 1, completion_tokens: 1},
    }, {"x-oneapi-request-id": "req-chat-77"});
  }
  return json(404, {error: {message: "Not found"}});
});

await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
const addr = `http://127.0.0.1:${upstream.address().port}`;
const gw = spawn(process.execPath, [path.join(root, "runtime/provider-gateway.mjs")], {
  env: {...process.env, HOME: temporary, USERPROFILE: temporary}, stdio: ["pipe", "pipe", "pipe"],
});
let stderr = "";
gw.stderr.on("data", d => { stderr += d; });
const rl = createInterface({input: gw.stdout});
const pending = new Map();
let seq = 0;
rl.on("line", line => {
  const pkt = JSON.parse(line);
  const item = pending.get(pkt.id);
  if (!item) return;
  clearTimeout(item.timer);
  pending.delete(pkt.id);
  if (pkt.error) item.reject(new Error(pkt.error.message)); else item.resolve(pkt.result);
});
const rpc = (method, params) => new Promise((resolve, reject) => {
  const id = ++seq;
  const timer = setTimeout(() => reject(new Error(`${method} timeout: ${stderr}`)), 15_000);
  pending.set(id, {resolve, reject, timer});
  gw.stdin.write(JSON.stringify({id, method, params}) + "\n");
});

try {
  const init = await rpc("initialize", {});
  const baseProvider = {
    id: "adv",
    name: "Advanced Relay",
    protocol: "openai_chat",
    baseUrl: addr,
    authMode: "bearer",
    apiKey: "key-all",
    apiKeys: ["key-claude", "key-gpt"],
    keyMeta: [
      {label: "Claude Key", enabled: true, protocol: "anthropic_messages", models: ["claude-*"], weight: 1},
      {label: "GPT Key", enabled: true, protocol: "", models: ["gpt-*", "no-temp-model"], weight: 1},
    ],
    models: ["gpt-5-mini", "claude-sonnet-4-6"],
    modelProtocols: {"claude-*": "anthropic_messages", "gpt-5*": "openai_responses"},
    headers: {"x-session-pin": "${sessionId}"},
    extraBodyJson: JSON.stringify({"!service_tier": "flex", trace_sid: "${sessionId}"}),
    passReplyHeaders: ["x-oneapi-request-id"],
    customUserAgent: "SolbraidTest/1.0",
    maxImages: 1,
    balanceConfig: {mode: "auto"},
  };

  // A. Multi-protocol concurrent detect returns all discovered endpoints
  const det = await rpc("providers/detect", {provider: {...baseProvider, apiKeys: ["key-all"], keyMeta: []}});
  assert(det.supportedProtocols.includes("openai_chat"));
  assert(det.supportedProtocols.includes("openai_responses"));
  assert(det.supportedProtocols.includes("anthropic_messages"));
  assert(det.discoveredEndpoints.anthropic_messages);
  assert(det.discoveredEndpoints.openai_responses);

  // B. providers/test auto-suggests /v1 on 404 bare URL
  const bareTest = await rpc("providers/test", {provider: {...baseProvider, baseUrl: addr + "/bare", apiKeys: ["key-all"], keyMeta: []}});
  assert.equal(bareTest.ok, true);
  assert.equal(bareTest.suggestedBaseUrl, addr + "/bare/v1");
  assert.deepEqual(bareTest.models, ["bare-v1-model"]);

  // C. providers/probeMatrix detects per-model protocol recommendations
  const matrix = await rpc("providers/probeMatrix", {provider: {...baseProvider, baseUrl: addr + "/v1", apiKeys: ["key-all"], keyMeta: []}, models: ["claude-sonnet-4-6", "gpt-5-mini"]});
  assert.equal(matrix.recommendedMap["claude-sonnet-4-6"], "anthropic_messages");
  assert.equal(matrix.recommendedMap["gpt-5-mini"], "openai_responses");

  // D. providers/probeKeyModels discovers per-key model subsets
  const keyProbe = await rpc("providers/probeKeyModels", {provider: {...baseProvider, apiKey: "key-claude", apiKeys: ["key-claude", "key-gpt"], baseUrl: addr + "/v1", keyMeta: []}});
  assert.equal(keyProbe.totalUnion, 2);
  assert.equal(keyProbe.keys[0].isSubset, true);
  assert.deepEqual(keyProbe.keys[0].recommendedModels, ["claude-sonnet-4-6"]);
  assert.deepEqual(keyProbe.keys[1].recommendedModels, ["gpt-5-mini"]);

  // E. providers/balance auto-probes New-API & supports custom JSONPath formula
  const autoBal = await rpc("providers/balance", {provider: {...baseProvider, baseUrl: addr + "/v1"}, force: true});
  assert.equal(autoBal.ok, true);
  assert.equal(autoBal.source, "new-api");
  assert.equal(autoBal.display, "$10.00");

  const customBal = await rpc("providers/balance", {
    provider: {...baseProvider, baseUrl: addr + "/v1", balanceConfig: {mode: "custom", url: addr + "/custom-bal", jsonPath: "$account.credits / 500000", currency: "CNY"}},
    force: true,
  });
  assert.equal(customBal.ok, true);
  assert.equal(customBal.display, "¥15.00");

  // F. providers/diagnose runs full multi-step doctor
  const diag = await rpc("providers/diagnose", {provider: {...baseProvider, baseUrl: addr, apiKeys: ["key-all"], keyMeta: []}});
  assert.equal(diag.ok, true);
  assert(diag.checks.length >= 3);

  // G. Live runtime forwarding: !override ExtraBody + ${sessionId} + User-Agent + passReplyHeaders + temperature self-heal + per-model protocol routing
  await rpc("providers/sync", {providers: [{...baseProvider, apiKey: "key-claude", apiKeys: ["key-claude", "key-gpt"], baseUrl: addr + "/v1"}], routingGroups: []});
  const chatResp = await fetch(`http://127.0.0.1:${init.port}/openai-chat/adv/sid/sess-xyz/v1/chat/completions`, {
    method: "POST",
    headers: {Authorization: `Bearer ${init.token}`, "Content-Type": "application/json"},
    body: JSON.stringify({model: "no-temp-model", stream: false, temperature: 0.7, service_tier: "default", messages: [{role: "user", content: "Hi"}]}),
  });
  assert.equal(chatResp.status, 200);
  assert.equal(chatResp.headers.get("x-oneapi-request-id"), "req-chat-77");
  const lastChatReq = seenRequests.at(-1);
  assert.equal(lastChatReq.headers["x-session-pin"], "sess-xyz");
  assert.equal(lastChatReq.headers["user-agent"], "SolbraidTest/1.0");
  assert.equal(lastChatReq.body.service_tier, "flex");
  assert.equal(lastChatReq.body.trace_sid, "sess-xyz");
  assert.equal("temperature" in lastChatReq.body, false, "unsupported temperature should auto-strip and retry");
  assert.equal(lastChatReq.headers.authorization, "Bearer key-gpt", "keyMeta model subset should pick GPT key");

  console.log("Provider advanced: quirks, balance, matrix, per-key subset, diagnose, dynamic vars and self-healing passed.");
} finally {
  for (const item of pending.values()) clearTimeout(item.timer);
  gw.kill();
  rl.close();
  upstream.closeAllConnections();
  await new Promise(resolve => upstream.close(resolve));
  fs.rmSync(temporary, {recursive: true, force: true});
}
