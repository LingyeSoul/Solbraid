import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";

const home = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-models-dev-"));
process.env.HOME = home;
process.env.USERPROFILE = home;
process.env.SOLBRAID_MODELS_DEV_CACHE = path.join(home, "cache.json");
process.env.SOLBRAID_MODELS_DEV_REFRESH = "0";

const {modelsDevCapability, normalizeModelsDevCatalog, refreshModelsDevCatalog, sameModelId, warmModelsDevCatalog} =
  await import("../runtime/models-dev-catalog.mjs");

try {
  warmModelsDevCatalog();
  const bundled = modelsDevCapability({id: "openai"}, "gpt-6.2-sol");
  assert.ok(bundled.contextWindow >= 100_000);
  assert.ok(bundled.maxOutputTokens > 0);
  assert.ok(bundled.inputTypes.includes("image"));
  assert.equal(bundled.supportsReasoning, true);

  assert.equal(sameModelId("anthropic/claude-sonnet-4-6-20260101"), "claude-sonnet-4-6");
  assert.equal(sameModelId("claude-opus-5.5"), "claude-opus-5-5");
  assert.equal(sameModelId("deepseek-v4p1"), "deepseek-v4-1");
  assert.equal(sameModelId("GPT-6 Sol"), "gpt-6-sol");
  assert.equal(sameModelId("qwen3-2507"), "qwen3-2507");
  // A relay's channel tag is not the model's id (magpie's untagged).
  assert.equal(sameModelId("[CM]DeepSeek-V4.1-Flash-1017"), "deepseek-v4-1-flash-1017");
  assert.equal(sameModelId("[OC]DeepSeek-V4.1-Flash-1017"), "deepseek-v4-1-flash-1017");
  assert.equal(sameModelId("[WB] deepseek-v4.1-flash"), "deepseek-v4-1-flash");
  assert.equal(sameModelId("deepseek-v4.1-flash (WB)"), "deepseek-v4-1-flash");
  assert.equal(sameModelId("DeepSeek-V4.1-Flash（WB）"), "deepseek-v4-1-flash");
  assert.equal(sameModelId("deepseek-v4.1-flash [relay] (2)"), "deepseek-v4-1-flash");
  // A bracket written onto the id may be a variant, and a window mark is
  // not a channel tag.
  assert.equal(sameModelId("deepseek-v4.1-flash[fast]"), "deepseek-v4-1-flash[fast]");
  assert.ok(sameModelId("deepseek-v4.1-flash [1M]").endsWith("[1m]"));

  for (const id of ["DeepSeek-V4.1-Flash-1017", "[CM]DeepSeek-V4.1-Flash-1017", "[OC]DeepSeek-V4.1-Flash-1017"]) {
    const capability = modelsDevCapability({id: "relay", name: "混池"}, id);
    assert.ok(capability, `${id} must match its model in models.dev`);
    assert.ok(capability.contextWindow >= 500_000, `${id}: window ${capability.contextWindow}`);
    assert.ok(capability.maxOutputTokens >= 64_000, `${id}: output ${capability.maxOutputTokens}`);
    assert.ok(capability.inputTypes.includes("image"), `${id}: ${capability.inputTypes}`);
    assert.equal(capability.supportsReasoning, true, id);
  }
  for (const id of ["[WB] deepseek-v4.1-flash", "deepseek-v4.1-flash (WB)", "deepseek-v4.1-flash [relay] (2)"]) {
    const capability = modelsDevCapability({id: "relay"}, id);
    assert.ok(capability?.contextWindow >= 500_000, `${id} must match its model`);
    assert.ok(capability?.maxOutputTokens >= 64_000, `${id}: output`);
  }

  const normalized = normalizeModelsDevCatalog({
    fixture: {
      name: "Fixture",
      api: "https://fixture.example/v1",
      models: {
        "vision-one": {
          limit: {context: 1000, input: 900, output: 100},
          modalities: {input: ["text", "image/png", "application/pdf"]},
          reasoning: true,
        },
        "input-only": {limit: {input: 777}, reasoning: false},
        empty: {name: "Empty"},
      },
    },
  }, {source: "https://models.dev/api.json", fetchedAt: "2026-12-10T00:00:00.000Z"});
  assert.equal(normalized.formatVersion, 1);
  assert.equal(normalized.providers.fixture.models["vision-one"].contextWindow, 1000);
  assert.equal(normalized.providers.fixture.models["vision-one"].maxOutputTokens, 100);
  assert.deepEqual(normalized.providers.fixture.models["vision-one"].inputTypes, ["text", "image", "pdf"]);
  assert.equal(normalized.providers.fixture.models["vision-one"].supportsReasoning, true);
  assert.equal(normalized.providers.fixture.models["input-only"].contextWindow, 777);
  assert.equal(normalized.providers.fixture.models["input-only"].supportsReasoning, false);
  assert.equal(normalized.providers.fixture.models.empty, undefined);

  const server = http.createServer((req, res) => {
    res.setHeader("content-type", "application/json");
    res.end(JSON.stringify({
      fixture: {
        name: "Fixture",
        api: "https://fixture.example/v1",
        models: {"live-model": {limit: {context: 555, output: 66}, modalities: {input: ["text", "image"]}, reasoning: false}},
      },
    }));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const url = `http://127.0.0.1:${server.address().port}/api.json`;
    const refreshed = await refreshModelsDevCatalog({url, cachePath: process.env.SOLBRAID_MODELS_DEV_CACHE});
    assert.equal(refreshed.providers.fixture.models["live-model"].contextWindow, 555);
    assert.ok(fs.existsSync(process.env.SOLBRAID_MODELS_DEV_CACHE));
    const cached = JSON.parse(fs.readFileSync(process.env.SOLBRAID_MODELS_DEV_CACHE, "utf8"));
    assert.equal(cached.providers.fixture.models["live-model"].maxOutputTokens, 66);
    const live = modelsDevCapability({id: "fixture", baseUrl: "https://fixture.example/v1"}, "live-model");
    assert.equal(live.contextWindow, 555);
    assert.equal(live.maxOutputTokens, 66);
    assert.deepEqual(live.inputTypes, ["text", "image"]);
    assert.equal(live.supportsReasoning, false);
  } finally {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
  console.log("MODELS_DEV_CATALOG_TESTS_PASSED");
} finally {
  fs.rmSync(home, {recursive: true, force: true});
}
