import assert from "node:assert/strict";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {agyModelOptions, applyGatewayEffort} from "../runtime/agent-model-options.mjs";

// A real Solbraid gateway with a local OpenAI Chat upstream. No external API is used.
export async function startEffortGateway(home) {
  const requests = [];
  const upstream = http.createServer(async (req, res) => {
    let body = "";
    for await (const chunk of req) body += chunk;
    requests.push({url: req.url, headers: req.headers, body: JSON.parse(body)});
    res.writeHead(200, {"Content-Type": "text/event-stream"});
    res.end([
      {id: "test", choices: [{index: 0, delta: {role: "assistant", content: "LOCAL_GATEWAY_OK"}}]},
      {id: "test", choices: [{index: 0, delta: {}, finish_reason: "stop"}], usage: {prompt_tokens: 10, completion_tokens: 4, total_tokens: 14}},
    ].map(x => `data: ${JSON.stringify(x)}\n\n`).join("") + "data: [DONE]\n\n");
  });
  await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
  const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/provider-gateway.mjs", import.meta.url))], {
    env: {PATH: process.env.PATH, HOME: home, USERPROFILE: home}, stdio: ["pipe", "pipe", "pipe"],
  });
  const pending = new Map();
  let seq = 0;
  let stderr = "";
  child.stderr.on("data", d => { stderr = (stderr + d).slice(-4000); });
  const lines = createInterface({input: child.stdout});
  lines.on("line", line => {
    const msg = JSON.parse(line);
    pending.get(msg.id)?.(msg);
  });
  const call = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    const timeout = setTimeout(() => { pending.delete(id); reject(new Error(`${method} timeout: ${stderr}`)); }, 15_000);
    pending.set(id, msg => { clearTimeout(timeout); pending.delete(id); msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result); });
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
  const close = async () => {
    const closed = child.exitCode != null ? Promise.resolve() : new Promise(resolve => child.once("close", resolve));
    child.kill("SIGTERM"); lines.close();
    upstream.closeAllConnections();
    await new Promise(resolve => upstream.close(resolve));
    await closed;
  };
  try {
    const init = await call("initialize");
    await call("providers/sync", {providers: [{id: "test-provider", name: "Local test", protocol: "openai_chat",
      baseUrl: `http://127.0.0.1:${upstream.address().port}/v1`, models: ["gpt-6.1-sol"], authMode: "none", enabled: true}], routingGroups: []});
    return {baseUrl: `http://127.0.0.1:${init.port}/gemini/test-provider/sid/first-session`, token: init.token, requests, close};
  } catch (error) { await close(); throw error; }
}

export async function testAgentModelOptions() {
  const sourceEnv = {GOOGLE_GEMINI_BASE_URL: "http://127.0.0.1:1234/gemini/p/sid/s", GEMINI_API_BASE_URL: "http://127.0.0.1:1234/gemini/p/sid/s"};
  assert.deepEqual(agyModelOptions(sourceEnv, "xhigh", false).args, ["--effort", "xhigh"]);
  assert.deepEqual(agyModelOptions(sourceEnv, "xhigh", true).args, []);
  assert.ok(agyModelOptions(sourceEnv, "xhigh", true).env.GOOGLE_GEMINI_BASE_URL.endsWith("/effort/xhigh"));
  assert.ok(agyModelOptions(sourceEnv, "low", true).env.GOOGLE_GEMINI_BASE_URL.endsWith("/effort/low"));
  assert.equal(agyModelOptions(sourceEnv, null, true).env.GOOGLE_GEMINI_BASE_URL, sourceEnv.GOOGLE_GEMINI_BASE_URL);
  assert.ok(!sourceEnv.GOOGLE_GEMINI_BASE_URL.includes("effort"));
  assert.throws(() => agyModelOptions(sourceEnv, "typo", false));
  assert.ok(agyModelOptions(sourceEnv, "deep_think", true).env.GOOGLE_GEMINI_BASE_URL.endsWith("/effort/deep_think"));
  assert.throws(() => agyModelOptions(sourceEnv, "bad/path", true));
  assert.throws(() => agyModelOptions(sourceEnv, "has space", true));
  assert.throws(() => agyModelOptions(sourceEnv, "a".repeat(49), true));
  const body = {model: "gpt-6.1-sol", reasoning: {summary: "auto"}, output_config: {format: {type: "json_schema"}}};
  assert.deepEqual(applyGatewayEffort(body, "openai_responses", "xhigh").reasoning, {summary: "auto", effort: "xhigh"});
  assert.deepEqual(applyGatewayEffort(body, "openai_responses", "deep_think").reasoning, {summary: "auto", effort: "deep_think"});
  assert.equal(applyGatewayEffort(body, "openai_chat", "xhigh").reasoning_effort, "xhigh");
  assert.equal(applyGatewayEffort(body, "openai_chat", "deep_think").reasoning_effort, "deep_think");
  assert.equal(applyGatewayEffort(body, "anthropic_messages", "max").output_config.effort, "max");
  assert.equal(applyGatewayEffort(body, "anthropic_messages", "minimal").output_config.effort, "low");
  assert.equal(applyGatewayEffort(body, "anthropic_messages", "ultra").output_config.effort, "max");
  assert.equal(applyGatewayEffort(body, "anthropic_messages", "deep_think").output_config.effort, "deep_think");
  assert.equal(applyGatewayEffort(body, "google_gemini", "high", "gemini-3-pro").generationConfig.thinkingConfig.thinkingLevel, "high");
  assert.equal(applyGatewayEffort(body, "google_gemini", "deep_think", "gemini-3-pro").generationConfig.thinkingConfig.thinkingLevel, "deep_think");
  assert.equal(applyGatewayEffort(body, "google_gemini", "high", "gemini-2.5-pro").generationConfig.thinkingConfig.thinkingBudget, 24576);
  assert.equal(applyGatewayEffort(body, "google_gemini", "minimal", "gemini-2.5-pro").generationConfig.thinkingConfig.thinkingBudget, 512);
  assert.equal(applyGatewayEffort(body, "google_gemini", "ultra", "gemini-2.5-pro").generationConfig.thinkingConfig.thinkingBudget, -1);
  assert.equal(applyGatewayEffort(body, "openai_chat", null), body);
}
