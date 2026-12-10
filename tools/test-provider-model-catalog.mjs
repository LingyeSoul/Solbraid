import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const gateway = fileURLToPath(new URL("../runtime/provider-gateway.mjs", import.meta.url));
const home = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-catalog-"));

const upstream = http.createServer((req, res) => {
  const url = new URL(req.url, "http://localhost");
  res.setHeader("content-type", "application/json");
  if (url.pathname.endsWith("/models") || url.pathname.endsWith("/v1/models")) {
    if (url.pathname.startsWith("/gemini")) {
      res.end(JSON.stringify({models: [{
        name: "models/gemini-3-pro",
        displayName: "Gemini 3 Pro",
        inputTokenLimit: 1_048_576,
        outputTokenLimit: 65_536,
        supportedGenerationMethods: ["generateContent", "streamGenerateContent"],
      }]}));
      return;
    }
    res.end(JSON.stringify({data: [{
      id: "gpt-6.2-sol",
      context_length: 1_050_000,
      top_provider: {max_completion_tokens: 128_000},
      architecture: {input_modalities: ["text", "image"], output_modalities: ["text"]},
      supported_parameters: ["reasoning_effort", "tools"],
    }, {
      id: "text-only",
      context_window: 131_072,
      input_modalities: ["text"],
      reasoning: false,
    }]}));
    return;
  }
  res.statusCode = 404;
  res.end(JSON.stringify({error: {message: "not found"}}));
});
await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
const base = `http://127.0.0.1:${upstream.address().port}`;

const child = spawn(process.execPath, [gateway], {
  env: {...process.env, HOME: home, USERPROFILE: home},
  stdio: ["pipe", "pipe", "pipe"],
});
let stderr = "";
child.stderr.on("data", chunk => { stderr = (stderr + chunk).slice(-4000); });
const lines = createInterface({input: child.stdout});
const pending = new Map();
let next = 0;
lines.on("line", line => {
  const message = JSON.parse(line);
  const request = pending.get(message.id);
  if (!request) return;
  clearTimeout(request.timer);
  pending.delete(message.id);
  if (message.error) request.reject(new Error(message.error.message));
  else request.resolve(message.result);
});
function rpc(method, params = {}, timeoutMs = 15_000) {
  const id = ++next;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`${method} timeout: ${stderr}`)); }, timeoutMs);
    pending.set(id, {resolve, reject, timer});
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
}

try {
  await rpc("initialize", {});
  const openAi = await rpc("providers/listModels", {
    provider: {id: "catalog", name: "Catalog", protocol: "openai_chat", baseUrl: `${base}/v1`, authMode: "none"},
  });
  assert.deepEqual(openAi.models, ["gpt-6.2-sol", "text-only"]);
  const gpt = openAi.catalog.find(entry => entry.id === "gpt-6.2-sol");
  assert.equal(gpt.contextWindow, 1_050_000);
  assert.equal(gpt.maxOutputTokens, 128_000);
  assert.deepEqual(gpt.inputTypes, ["text", "image"]);
  assert.equal(gpt.supportsReasoning, true);
  const text = openAi.catalog.find(entry => entry.id === "text-only");
  assert.equal(text.contextWindow, 131_072);
  assert.deepEqual(text.inputTypes, ["text"]);
  assert.equal(text.supportsReasoning, undefined);

  const gemini = await rpc("providers/listModels", {
    provider: {id: "gemini", name: "Gemini", protocol: "google_gemini", baseUrl: `${base}/gemini`, authMode: "none"},
  });
  assert.deepEqual(gemini.models, ["gemini-3-pro"]);
  assert.equal(gemini.catalog[0].name, "Gemini 3 Pro");
  assert.equal(gemini.catalog[0].contextWindow, 1_048_576);
  assert.equal(gemini.catalog[0].maxOutputTokens, 65_536);
  console.log("PROVIDER_MODEL_CATALOG_TESTS_PASSED");
} finally {
  child.kill("SIGTERM");
  lines.close();
  upstream.closeAllConnections();
  await new Promise(resolve => upstream.close(resolve));
  await new Promise(resolve => child.once("close", resolve));
}
