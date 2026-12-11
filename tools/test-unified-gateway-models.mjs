import assert from "node:assert/strict";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {
  unifiedGatewayModelSpecs,
  openCodeLegacyModelEntry,
  openCodeNativeModelEntry,
  piModelEntry,
  ompModelLines,
} from "../runtime/unified-gateway-models.mjs";

const provider = {
  id: "relay",
  name: "Relay",
  models: ["deepseek-v4", "gemini-3-pro"],
  modelMap: {"deepseek-v4": "deepseek-v4-upstream"},
  modelCapabilities: {
    "deepseek-v4-upstream": {
      contextWindow: 128000,
      maxOutputTokens: 16000,
      inputTypes: ["text", "image"],
      supportsReasoning: true,
    },
    "gemini-3-pro": {contextWindow: 1048576, inputTypes: ["text", "image", "audio"]},
  },
  modelEfforts: {"deepseek-v4": ["low", "high", "max"], "gemini-3-pro": ["minimal", "high"]},
};

const specs = unifiedGatewayModelSpecs(provider);
assert.deepEqual(specs.map(spec => spec.id), ["deepseek-v4", "gemini-3-pro"]);
assert.equal(specs[0].contextWindow, 128000);
assert.equal(specs[0].maxOutputTokens, 16000);
assert.deepEqual(specs[0].inputTypes, ["text", "image"]);
assert.equal(specs[0].supportsReasoning, true);
assert.deepEqual(specs[0].efforts, ["low", "high", "max"]);

const legacy = openCodeLegacyModelEntry(specs[0]);
assert.deepEqual(legacy, {
  name: "deepseek-v4",
  limit: {context: 128000, output: 16000},
  modalities: {input: ["text", "image"], output: ["text"]},
  reasoning: true,
  variants: {
    low: {reasoningEffort: "low"},
    high: {reasoningEffort: "high"},
    max: {reasoningEffort: "max"},
  },
});
const native = openCodeNativeModelEntry(specs[0]);
assert.deepEqual(native, {
  name: "deepseek-v4",
  capabilities: {tools: true, input: ["text", "image"], output: ["text"]},
  limit: {context: 128000, output: 16000},
  variants: [
    {id: "low", settings: {reasoningEffort: "low"}},
    {id: "high", settings: {reasoningEffort: "high"}},
    {id: "max", settings: {reasoningEffort: "max"}},
  ],
});

const pi = piModelEntry(specs[0]);
assert.deepEqual(pi, {
  id: "deepseek-v4",
  name: "deepseek-v4",
  reasoning: true,
  contextWindow: 128000,
  maxTokens: 16000,
  input: ["text", "image"],
  thinkingLevelMap: {minimal: null, low: "low", medium: null, high: "high", xhigh: null, max: "max"},
});

const omp = ompModelLines(specs[0], "    ");
assert.deepEqual(omp, [
  "    - id: 'deepseek-v4'",
  "      name: 'deepseek-v4'",
  "      contextWindow: 128000",
  "      maxTokens: 16000",
  "      reasoning: true",
  "      thinking:",
  "        mode: 'effort'",
  "        efforts: [low, high, max]",
  "      input: [text, image]",
]);

// Unknown capabilities still produce stable entries and an explicit empty
// variant list, so OpenCode 2 does not invent low/medium/high.
assert.deepEqual(unifiedGatewayModelSpecs({id: "p", models: ["plain-model"]}), [{
  id: "plain-model",
  name: "plain-model",
  contextWindow: null,
  maxOutputTokens: null,
  inputTypes: [],
  supportsReasoning: false,
  efforts: [],
}]);
assert.deepEqual(openCodeLegacyModelEntry({name: "plain-model", efforts: []}), {name: "plain-model", variants: {}});
assert.deepEqual(openCodeNativeModelEntry({name: "plain-model", efforts: []}), {name: "plain-model", variants: []});

// Sentinels and junk never become agent config.
const filtered = unifiedGatewayModelSpecs({
  id: "p",
  models: ["m"],
  modelEfforts: {m: ["default", "HIGH", "bad/value", "max", "high"]},
});
assert.deepEqual(filtered[0].efforts, ["high", "max"]);

assert.throws(() => unifiedGatewayModelSpecs({id: "p", models: []}), /没有可用模型/);

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  console.log("UNIFIED_GATEWAY_MODELS_TESTS_PASSED");
}
