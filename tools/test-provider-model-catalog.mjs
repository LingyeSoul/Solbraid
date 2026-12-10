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
const modelsDevDir = path.join(home, ".galiais", "models-dev");
fs.mkdirSync(modelsDevDir, {recursive: true});
fs.writeFileSync(path.join(modelsDevDir, "api.json"), JSON.stringify({
  formatVersion: 1,
  source: "https://models.dev/api.json",
  fetchedAt: new Date().toISOString(),
  providers: {
    catalog: {
      name: "Catalog",
      api: "",
      models: {
        "catalog-only": {contextWindow: 300_000, maxOutputTokens: 32_000, inputTypes: ["text", "image"], supportsReasoning: true},
        "gpt-6.2-sol": {contextWindow: 999, maxOutputTokens: 999, inputTypes: ["text"], supportsReasoning: false},
        "shared-model": {contextWindow: 111},
        "deepseek-v4.1-flash-1017": {contextWindow: 1_048_576, maxOutputTokens: 393_216, inputTypes: ["text", "image"], supportsReasoning: true},
      },
    },
    openai: {
      name: "OpenAI",
      api: "https://api.openai.com/v1",
      models: {"shared-model": {contextWindow: 222}},
    },
    anthropic: {
      name: "Anthropic",
      api: "https://api.anthropic.com",
      models: {"claude-sonnet-4-6": {contextWindow: 200_000, maxOutputTokens: 64_000, inputTypes: ["text", "image"], supportsReasoning: true}},
    },
  },
}));

const upstream = http.createServer((req, res) => {
  const url = new URL(req.url, "http://localhost");
  res.setHeader("content-type", "application/json");
  if (url.pathname.endsWith("/models") || url.pathname.endsWith("/v1/models")) {
    if (url.pathname.startsWith("/tagged/")) {
      res.end(JSON.stringify({data: [
        {id: "[CM]DeepSeek-V4.1-Flash-1017"},
        {id: "[OC]DeepSeek-V4.1-Flash-1017"},
        {id: "DeepSeek-V4.1-Flash-1017"},
      ]}));
      return;
    }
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
    }, {
      id: "mime-modalities",
      modalities: {input: ["text", "image/png", "application/pdf"], output: ["text"]},
    }, {
      id: "flat-modalities",
      modalities: ["text", "image"],
    }, {
      id: "ark-modalities",
      modalities: {input_modalities: ["text", "image"]},
    }, {
      id: "supports-images",
      supports_images: true,
    }, {
      id: "explicit-text-wins",
      modalities: {input: ["text"]},
      supports_images: true,
    }, {
      id: "limit-shape",
      limit: {context: 200_000, output: 64_000},
      capabilities: {reasoning: {supported: true}},
    }, {
      id: "text-only-flag",
      supports_images: false,
    }, {
      id: "catalog-only",
    }, {
      id: "shared-model",
    }, {
      id: "anthropic/claude-sonnet-4-6-20260101",
    }]}));
    return;
  }
  res.statusCode = 404;
  res.end(JSON.stringify({error: {message: "not found"}}));
});
await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
const base = `http://127.0.0.1:${upstream.address().port}`;

const child = spawn(process.execPath, [gateway], {
  env: {...process.env, HOME: home, USERPROFILE: home, SOLBRAID_MODELS_DEV_REFRESH: "0"},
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
  assert.deepEqual(openAi.models, [
    "anthropic/claude-sonnet-4-6-20260101", "ark-modalities", "catalog-only", "explicit-text-wins",
    "flat-modalities", "gpt-6.2-sol", "limit-shape", "mime-modalities", "shared-model",
    "supports-images", "text-only", "text-only-flag",
  ]);
  const gpt = openAi.catalog.find(entry => entry.id === "gpt-6.2-sol");
  assert.equal(gpt.contextWindow, 1_050_000);
  assert.equal(gpt.maxOutputTokens, 128_000);
  assert.deepEqual(gpt.inputTypes, ["text", "image"]);
  assert.equal(gpt.supportsReasoning, true);
  const text = openAi.catalog.find(entry => entry.id === "text-only");
  assert.equal(text.contextWindow, 131_072);
  assert.deepEqual(text.inputTypes, ["text"]);
  assert.equal(text.supportsReasoning, undefined);
  const mime = openAi.catalog.find(entry => entry.id === "mime-modalities");
  assert.deepEqual(mime.inputTypes, ["text", "image", "pdf"]);
  const flat = openAi.catalog.find(entry => entry.id === "flat-modalities");
  assert.deepEqual(flat.inputTypes, ["text", "image"]);
  const ark = openAi.catalog.find(entry => entry.id === "ark-modalities");
  assert.deepEqual(ark.inputTypes, ["text", "image"]);
  const flagged = openAi.catalog.find(entry => entry.id === "supports-images");
  assert.deepEqual(flagged.inputTypes, ["text", "image"]);
  const explicit = openAi.catalog.find(entry => entry.id === "explicit-text-wins");
  assert.deepEqual(explicit.inputTypes, ["text"]);
  const textFlag = openAi.catalog.find(entry => entry.id === "text-only-flag");
  assert.deepEqual(textFlag.inputTypes, ["text"]);
  const limited = openAi.catalog.find(entry => entry.id === "limit-shape");
  assert.equal(limited.contextWindow, 200_000);
  assert.equal(limited.maxOutputTokens, 64_000);
  assert.equal(limited.supportsReasoning, true);
  const catalogOnly = openAi.catalog.find(entry => entry.id === "catalog-only");
  assert.equal(catalogOnly.contextWindow, 300_000);
  assert.equal(catalogOnly.maxOutputTokens, 32_000);
  assert.deepEqual(catalogOnly.inputTypes, ["text", "image"]);
  assert.equal(catalogOnly.supportsReasoning, true);
  const shared = openAi.catalog.find(entry => entry.id === "shared-model");
  assert.equal(shared.contextWindow, 111);
  const normalized = openAi.catalog.find(entry => entry.id === "anthropic/claude-sonnet-4-6-20260101");
  assert.equal(normalized.contextWindow, 200_000);
  assert.equal(normalized.maxOutputTokens, 64_000);
  assert.deepEqual(normalized.inputTypes, ["text", "image"]);
  assert.equal(normalized.supportsReasoning, true);

  const tagged = await rpc("providers/listModels", {
    provider: {id: "relay", name: "混池", protocol: "openai_chat", baseUrl: `${base}/tagged/v1`, authMode: "none"},
  });
  assert.deepEqual([...tagged.models].sort(), [
    "[CM]DeepSeek-V4.1-Flash-1017", "[OC]DeepSeek-V4.1-Flash-1017", "DeepSeek-V4.1-Flash-1017",
  ].sort());
  for (const id of tagged.models) {
    const entry = tagged.catalog.find(item => item.id === id);
    assert.equal(entry.contextWindow, 1_048_576, `${id}: window`);
    assert.equal(entry.maxOutputTokens, 393_216, `${id}: output`);
    assert.deepEqual(entry.inputTypes, ["text", "image"], id);
    assert.equal(entry.supportsReasoning, true, id);
  }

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
