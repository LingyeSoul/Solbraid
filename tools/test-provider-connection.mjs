import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {providerErrorMessage} from "../runtime/provider-connection.mjs";

const protocols = ["openai_chat", "openai_responses", "anthropic_messages", "google_gemini"];
const ingresses = ["openai-chat", "openai-responses", "anthropic", "gemini"];
const fixtures = {
  openai_chat: {id: "chat1", model: "fixture-model", choices: [{index: 0, message: {role: "assistant", content: "WAIT_COMPLETE"}, finish_reason: "stop"}], usage: {prompt_tokens: 10, completion_tokens: 5}},
  openai_responses: {id: "resp1", object: "response", model: "fixture-model", status: "completed", output: [{id: "msg1", type: "message", role: "assistant", status: "completed", content: [{type: "output_text", text: "WAIT_COMPLETE", annotations: []}]}], usage: {input_tokens: 10, output_tokens: 5}},
  anthropic_messages: {id: "msg1", type: "message", role: "assistant", model: "fixture-model", content: [{type: "text", text: "WAIT_COMPLETE"}], stop_reason: "end_turn", usage: {input_tokens: 10, output_tokens: 5}},
  google_gemini: {candidates: [{index: 0, content: {role: "model", parts: [{text: "WAIT_COMPLETE"}]}, finishReason: "STOP"}], usageMetadata: {promptTokenCount: 10, candidatesTokenCount: 5, totalTokenCount: 15}},
};
const requests = [], timers = new Set();
const server = http.createServer(async (req, res) => {
  let raw = ""; for await (const chunk of req) raw += chunk;
  const body = JSON.parse(raw || "{}");
  const [protocol, scenario] = req.url.split("/").slice(1);
  const request = {protocol, scenario, body, url: req.url, closed: false};
  requests.push(request);
  const respond = () => {
    if (scenario === "disconnect") { res.destroy(); return; }
    const status = scenario === "fail" ? 429 : scenario === "native-error" ? 400 : 200;
    if (!res.headersSent) res.writeHead(status, {"content-type": "application/json"});
    const data = protocol === "google_gemini" && scenario.startsWith("native")
      ? {...fixtures.google_gemini, candidates: [{...fixtures.google_gemini.candidates[0], content: {role: "model", parts: [{text: "Reasoning 测试\n".repeat(800), thought: true}, {text: "WAIT_COMPLETE", thoughtSignature: "c2lnbmVk"}]}}]}
      : fixtures[protocol];
    res.end(JSON.stringify(status >= 400 || scenario === "json-error"
      ? {error: {code: status >= 400 ? status : 502, message: "LOCAL_PROVIDER_ERROR", status: status === 400 ? "INVALID_ARGUMENT" : "RESOURCE_EXHAUSTED"}}
      : data));
  };
  if (scenario === "body") { res.writeHead(200, {"content-type": "application/json"}); res.flushHeaders(); }
  const timer = setTimeout(respond, scenario === "immediate" ? 0 : scenario === "native" ? 65_000 : scenario === "native-three" ? 46_500 : 16_500);
  timers.add(timer);
  res.once("close", () => { request.closed = true; timers.delete(timer); clearTimeout(timer); });
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const directory = fs.mkdtempSync(path.join(os.tmpdir(), "provider-connection-"));
const child = spawn(process.execPath, [new URL("../runtime/provider-gateway.mjs", import.meta.url).pathname], {
  env: {...process.env, HOME: directory, USERPROFILE: directory}, stdio: ["pipe", "pipe", "pipe"],
});
const lines = createInterface({input: child.stdout});
const pending = new Map(); let next = 0, stderr = "";
child.stderr.on("data", chunk => { stderr += chunk; });
lines.on("line", line => {
  const packet = JSON.parse(line), item = pending.get(packet.id);
  if (!item) return;
  clearTimeout(item.timer); pending.delete(packet.id);
  if (packet.error) item.reject(new Error(packet.error.message)); else item.resolve(packet.result);
});
const rpc = (method, params) => new Promise((resolve, reject) => {
  const id = ++next, timer = setTimeout(() => reject(new Error(`${method}: ${stderr}`)), 10_000);
  pending.set(id, {resolve, reject, timer}); child.stdin.write(JSON.stringify({id, method, params}) + "\n");
});
const provider = (id, protocol, scenario) => ({id, name: id, protocol, authMode: "none",
  baseUrl: `http://127.0.0.1:${server.address().port}/${protocol}/${scenario}/v1`, requestOptions: {streamMode: "non_stream"},
  modelCapabilities: {"fixture-model": {contextWindow: 1_000_000}}});
const nativeChildren = new Set();
try {
  const init = await rpc("initialize", {});
  const providers = protocols.flatMap(protocol => ["delayed", "body", "fail", "disconnect", "json-error", "immediate", "native", "native-one", "native-three", "native-error"].map(scenario => provider(`${protocol}_${scenario}`, protocol, scenario)));
  const routingGroups = ingresses.map(ingress => ({id: ingress, strategy: "failover", targets: ["fail", "immediate"].map(scenario => ({providerId: `google_gemini_${scenario}`, model: "fixture-model"}))}));
  await rpc("providers/sync", {providers, routingGroups});
  const request = async (ingress, id, signal, stream = true) => {
    const suffix = ingress === "gemini" ? `/v1beta/models/fixture-model:${stream ? "streamGenerateContent" : "generateContent"}` : ingress === "anthropic" ? "/v1/messages" : ingress === "openai-responses" ? "/responses" : "/chat/completions";
    const body = ingress === "gemini" ? {contents: [{role: "user", parts: [{text: "Hello"}]}]} : ingress === "openai-responses" ? {model: "fixture-model", input: "Hello", stream} : {model: "fixture-model", messages: [{role: "user", content: "Hello"}], max_tokens: 100, stream};
    return fetch(`http://127.0.0.1:${init.port}/${ingress}/${id}${suffix}`, {method: "POST", headers: {authorization: `Bearer ${init.token}`, "content-type": "application/json"}, body: JSON.stringify(body), signal});
  };
  const jobs = [];
  // Delayed headers and delayed bodies both require the local SSE connection to stay open.
  for (const protocol of protocols) for (const ingress of ingresses) for (const scenario of ["delayed", "body"]) jobs.push((async () => {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 16_000);
    let response;
    try { response = await request(ingress, `${protocol}_${scenario}`, controller.signal); } finally { clearTimeout(timeout); }
    const reader = response.body.getReader();
    const first = new TextDecoder().decode((await reader.read()).value);
    assert.equal(first, "\n\n", `${ingress}/${protocol}/${scenario}: heartbeat must be a complete empty event`);
    let raw = first;
    while (true) { const {done, value} = await reader.read(); if (done) break; raw += new TextDecoder().decode(value); }
    assert.match(raw, /WAIT_COMPLETE/);
    assert.doesNotMatch(raw, /LOCAL_PROVIDER_ERROR|event: error/);
  })());
  for (const ingress of ingresses) for (const scenario of ["fail", "disconnect", "json-error"]) jobs.push((async () => {
    const response = await request(ingress, `google_gemini_${scenario}`);
    const raw = await response.text();
    assert.match(raw, /^\n/);
    assert.match(raw, /"error":/);
    if (ingress === "gemini") assert.doesNotMatch(raw, /event:/);
    else assert.match(raw, /event: error/);
    assert.match(raw, scenario === "disconnect" ? /UND_ERR_SOCKET/ : /LOCAL_PROVIDER_ERROR/);
    assert.doesNotMatch(raw, /WAIT_COMPLETE|response.completed|message_stop|\[DONE\]/);
    if (ingress === "gemini") assert.match(raw, /"code":(?:429|502)/);
  })());
  for (const ingress of ingresses) jobs.push((async () => {
    const raw = await (await request(ingress, `group_${ingress}`)).text();
    assert.match(raw, /^\n/);
    assert.match(raw, /WAIT_COMPLETE/);
    assert.doesNotMatch(raw, /LOCAL_PROVIDER_ERROR/);
  })());
  jobs.push((async () => {
    const response = await request("gemini", "google_gemini_delayed", undefined, false);
    assert.match(response.headers.get("content-type"), /application\/json/);
    assert.deepEqual(await response.json(), fixtures.google_gemini);
  })());
  jobs.push((async () => {
    const controller = new AbortController();
    const response = await request("gemini", "google_gemini_native", controller.signal);
    await response.body.getReader().read();
    controller.abort();
  })());
  // Optional real CLI acceptance, using only the isolated local provider and fixture credentials.
  for (const binary of process.argv.slice(2)) for (const scenario of ["native-one", "native-three", "native", "native-error"]) jobs.push((async () => {
    const cliHome = fs.mkdtempSync(path.join(directory, "native-")), settings = path.join(cliHome, "settings.json");
    fs.writeFileSync(settings, JSON.stringify({modelProvider: "gemini", model: "fixture-model", customModelsConfig: {customModels: {"fixture-model": {apiProvider: "gemini", modelName: "fixture-model"}}}}));
    const base = `http://127.0.0.1:${init.port}/gemini/google_gemini_${scenario}`;
    const cli = spawn(binary, ["--settings", settings, "--model", "fixture-model", "--output-format", "stream-json", "--print-timeout", "90s", "-p", "Say hello without tools."], {
      cwd: cliHome, env: {PATH: process.env.PATH, HOME: cliHome, USERPROFILE: cliHome, TMPDIR: cliHome, GEMINI_API_KEY: init.token, GOOGLE_GEMINI_BASE_URL: base, GEMINI_API_BASE_URL: base, HTTP_PROXY: "http://127.0.0.1:1", HTTPS_PROXY: "http://127.0.0.1:1", ALL_PROXY: "http://127.0.0.1:1", NO_PROXY: "127.0.0.1,localhost"}, stdio: ["ignore", "pipe", "pipe"],
    });
    nativeChildren.add(cli);
    let stdout = "", errors = "";
    cli.stdout.on("data", chunk => { stdout += chunk; }); cli.stderr.on("data", chunk => { errors += chunk; });
    const timeout = setTimeout(() => cli.kill("SIGKILL"), 95_000);
    const code = await new Promise((resolve, reject) => { cli.once("close", resolve); cli.once("error", reject); }).finally(() => { clearTimeout(timeout); nativeChildren.delete(cli); });
    assert.doesNotMatch(stdout + errors, /invalid stream chunk/, `${scenario}: native parser rejected an SSE event`);
    const result = stdout.split("\n").filter(Boolean).map(line => JSON.parse(line)).find(packet => packet.event === "result")?.result;
    if (scenario !== "native-error") { assert.equal(code, 0, errors); assert.equal(result?.status, "SUCCESS"); assert.equal(result.response.trim(), "WAIT_COMPLETE"); }
    else {
      assert.notEqual(code, 0); assert.equal(result?.status, "ERROR");
      assert.match(result.error, /Error 400.*LOCAL_PROVIDER_ERROR.*INVALID_ARGUMENT/);
    }
    console.log(`Native ${path.basename(binary)}: ${scenario} passed`);
  })());
  const results = await Promise.allSettled(jobs);
  for (const result of results) if (result.status === "rejected") throw result.reason;
  for (const item of requests) {
    assert.notEqual(item.body.stream, true, "All upstream requests must remain nonstreaming");
    assert(!item.url.includes("streamGenerateContent"));
    assert(item.closed, "Completed/cancelled requests must release their upstream connections");
  }
  const nativeCount = process.argv.slice(2).length;
  assert.equal(requests.filter(r => r.scenario === "native").length, nativeCount + 1, "Native CLI must not retry after 60 seconds");
  let ledger = [];
  for (let i = 0; i < 150; i++) {
    try { ledger = fs.readFileSync(path.join(directory, ".galiais/usage/ledger.jsonl"), "utf8").trim().split("\n").map(JSON.parse); } catch {}
    if (ledger.length >= requests.length) break;
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  assert.equal(ledger.length, requests.length, "Every provider attempt must be recorded exactly once");
  assert(ledger.some(row => row.status === 499));
  assert(ledger.some(row => row.status === 429));
  assert(ledger.every(row => !row.streamed), "Heartbeat traffic must not count as streamed model tokens");
  assert(ledger.every(row => row.contextWindow === 1_000_000), "Gateway usage rows must carry the provider's configured context window");
  const error = new TypeError("fetch failed", {cause: Object.assign(new Error("https://secret.invalid?key=DO_NOT_EXPOSE"), {code: "UND_ERR_SOCKET"})});
  assert.match(providerErrorMessage(error), /UND_ERR_SOCKET/);
  assert.doesNotMatch(providerErrorMessage(error), /DO_NOT_EXPOSE/);
  console.log(`Provider connection: ${jobs.length} slow response, error, failover, cancellation and native checks passed.`);
} finally {
  for (const item of pending.values()) clearTimeout(item.timer);
  for (const timer of timers) clearTimeout(timer);
  await Promise.allSettled([...nativeChildren, child].map(proc => new Promise(resolve => {
    if (proc.exitCode != null || proc.signalCode != null) { resolve(); return; }
    proc.once("close", resolve); proc.kill("SIGKILL");
  })));
  lines.close(); server.closeAllConnections();
  await new Promise(resolve => server.close(resolve)); fs.rmSync(directory, {recursive: true, force: true});
}
