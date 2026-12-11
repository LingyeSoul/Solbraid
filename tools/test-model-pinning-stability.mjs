#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import vm from "node:vm";

const repoRoot = path.resolve(new URL("..", import.meta.url).pathname);
const hubSource = await fs.readFile(path.join(repoRoot, "runtime/agent-hub.mjs"), "utf8");

function extractFunction(source, signaturePrefix, endMarker) {
  const start = source.indexOf(signaturePrefix);
  assert.ok(start >= 0, `Could not find ${signaturePrefix}`);
  const end = source.indexOf(endMarker, start);
  assert.ok(end > start, `Could not find end marker ${endMarker} after ${signaturePrefix}`);
  return source.slice(start, end);
}

async function testSameAccountTokenRefreshDoesNotSwitchModel() {
  const reconcileCode = extractFunction(
    hubSource,
    "export function reconcileSessionModelForActiveAccount(",
    "\nasync function syncOfficialSessionsAfterAccountChange(",
  ).replace(/^export /, "") + "\nreconcileSessionModelForActiveAccount";

  const reconcile = vm.runInNewContext(reconcileCode, {
    updateConfigOptionValues: (opts, patch) => opts.map(o => patch[o.id] ? {...o, currentValue: patch[o.id]} : o),
    inferModelContextWindow: model => String(model).includes("gemini") ? 1_048_576 : 200_000,
  });

  // 1. Same account (activeKey identical) whose OAuth access_token refreshed (credHash changed):
  // MUST NOT modify pinned model/effort, MUST silently refresh accountCredHash & accountRtHash.
  const pinnedByKey = {
    id: "sess-ultra-pinned",
    agentId: "antigravity",
    providerId: null,
    accountKey: "z60x8v90b@gmail.com",
    accountRtHash: "rt-ultra-1",
    accountCredHash: "cred-hour-1",
    model: "gemini-4-neon",
    defaultModel: "gemini-4-neon",
    effort: "xhigh",
    configOptions: [
      {id: "model", currentValue: "gemini-4-neon"},
      {id: "thought_level", currentValue: "xhigh"},
    ],
  };
  const refreshResult = reconcile(pinnedByKey, {
    identity: {
      activeKey: "Z60X8V90B@gmail.com",
      rtHash: "rt-ultra-1",
      credHash: "cred-hour-2-refreshed",
    },
    catalog: {
      defaultModel: "gemini-pro-orchestrator-neon",
      defaultEffort: "high",
      groupedModels: [{id: "gemini-pro-orchestrator-neon"}, {id: "gemini-4-neon"}],
    },
    forceAdoptDefault: false,
  });
  assert.equal(refreshResult, null, "same-account OAuth token refresh must NOT reconcile/overwrite model");
  assert.equal(pinnedByKey.model, "gemini-4-neon");
  assert.equal(pinnedByKey.effort, "xhigh");
  assert.equal(pinnedByKey.accountCredHash, "cred-hour-2-refreshed");
  assert.equal(pinnedByKey._pendingModelSync, undefined);

  // 2. Legacy session without accountKey but matching rtHash whose access_token refreshed:
  const pinnedByRt = {
    id: "sess-ultra-rt",
    agentId: "antigravity",
    providerId: null,
    accountRtHash: "rt-ultra-1",
    accountCredHash: "cred-old",
    model: "gemini-4-neon",
    effort: "xhigh",
  };
  assert.equal(reconcile(pinnedByRt, {
    identity: {activeKey: null, rtHash: "rt-ultra-1", credHash: "cred-new"},
    catalog: {defaultModel: "gemini-3-flash", defaultEffort: "medium", groupedModels: []},
    forceAdoptDefault: false,
  }), null);
  assert.equal(pinnedByRt.model, "gemini-4-neon");
  assert.equal(pinnedByRt.effort, "xhigh");
  assert.equal(pinnedByRt.accountCredHash, "cred-new");

  // 3. Genuine account switch (activeKey changed z60 -> z66): MUST still reconcile!
  const switched = reconcile(pinnedByKey, {
    identity: {
      activeKey: "z66x8v90b@gmail.com",
      rtHash: "rt-free-2",
      credHash: "cred-free-1",
    },
    catalog: {
      defaultModel: "gemini-3-flash",
      defaultEffort: "medium",
      groupedModels: [{id: "gemini-3-flash", efforts: ["medium"]}],
    },
    forceAdoptDefault: false,
  });
  assert.ok(switched, "genuine account switch must reconcile session model");
  assert.equal(switched.previousModel, "gemini-4-neon");
  assert.equal(pinnedByKey.model, "gemini-3-flash");
  assert.equal(pinnedByKey.effort, "medium");
  assert.equal(pinnedByKey.accountKey, "z66x8v90b@gmail.com");
  assert.equal(pinnedByKey.accountRtHash, "rt-free-2");
  assert.equal(pinnedByKey._pendingModelSync, true);
}

async function testResolveDefaultAgyModelNeverHijacksToOrchestrator() {
  const fnCode = extractFunction(
    hubSource,
    "function resolveDefaultAgyModelFromRaw(",
    "\nexport function reconcileSessionModelForActiveAccount(",
  ) + "\nresolveDefaultAgyModelFromRaw";

  const resolveDefault = vm.runInNewContext(fnCode, {
    splitAgyModelEffort: id => {
      const m = String(id).match(/^(.*?)[-:](minimal|low|medium|high|xhigh)$/i);
      return m ? {baseId: m[1], effort: m[2].toLowerCase()} : {baseId: String(id), effort: null};
    },
    mergeHiddenModelsIntoRawList: list => list,
    groupAgyModelsList: list => {
      const map = new Map();
      for (const item of list) {
        const raw = String(item.modelId || item.id);
        const m = raw.match(/^(.*?)[-:](minimal|low|medium|high|xhigh)$/i);
        const base = m ? m[1] : raw;
        const eff = m ? m[2].toLowerCase() : null;
        if (!map.has(base)) map.set(base, {id: base, efforts: []});
        if (eff && !map.get(base).efforts.includes(eff)) map.get(base).efforts.push(eff);
      }
      return [...map.values()];
    },
  });

  // Case A: Orchestrator listed first, native gemini-4-neon listed second -> must pick gemini-4-neon!
  const resA = resolveDefault([
    {modelId: "gemini-pro-orchestrator-neon", name: "Orchestrator (Neon)"},
    {modelId: "gemini-4-neon-xhigh", name: "Gemini 4 Neon (XHigh)"},
    {modelId: "gemini-4-carbon-high", name: "Gemini 4 Carbon (High)"},
  ]);
  assert.ok(resA);
  assert.equal(resA.defaultModel, "gemini-4-neon");
  assert.equal(resA.defaultEffort, "xhigh");

  // Case B: Hidden-router synthetic entry is skipped, native gemini-3-flash is picked
  const resB = resolveDefault([
    {modelId: "gemini-4-neon", name: "Gemini 4 Neon", hiddenOfficial: true},
    {modelId: "gemini-pro-orchestrator-neon", name: "Orchestrator (Neon)"},
    {modelId: "gemini-3-flash-medium", name: "Gemini 3 Flash (Medium)"},
  ]);
  assert.ok(resB);
  assert.equal(resB.defaultModel, "gemini-3-flash");
  assert.equal(resB.defaultEffort, "medium");
}

async function testHubStaticPinningAndAccountGuards() {
  // 1. attachAcpSession must not early-return without flushing _pendingModelSync / accountSyncRequired
  const attachSection = extractFunction(
    hubSource,
    "async function attachAcpSession(",
    "\nconst AGY_EFFORT_SUFFIX =",
  );
  assert.ok(
    attachSection.includes("const needAttachReconcile = Boolean(record.accountSyncRequired === true)"),
    "attachAcpSession must guard early return against accountSyncRequired",
  );
  assert.ok(
    attachSection.includes("if (record._pendingModelSync === true && record.model)"),
    "attachAcpSession must flush _pendingModelSync on already-attached drivers",
  );
  assert.ok(
    attachSection.includes("sameOfficialAccountByKey") && attachSection.includes("sameOfficialAccountByRt"),
    "attachAcpSession must distinguish same-account token refresh from genuine account switch",
  );
  assert.ok(
    attachSection.includes("m?.hiddenOfficial === true") && attachSection.includes("!/orchestrator/i.test("),
    "attachAcpSession pickFirstNativeModel must not drop native gemini-4-* or prefer orchestrator",
  );
  assert.ok(
    attachSection.includes("const remoteConfigModel =") && attachSection.includes("|| remoteConfigModel || null"),
    "attachAcpSession must fall back to configOptions model value",
  );

  // 2. accounts/switch must not reset session models when switching to the already-active key
  const switchStart = hubSource.indexOf('case "accounts/switch":');
  const switchEnd = hubSource.indexOf('case "accounts/switchNext":', switchStart);
  const switchBlock = hubSource.slice(switchStart, switchEnd);
  assert.ok(
    switchBlock.includes("sameActiveSlot"),
    "accounts/switch must detect no-op switch to already active account",
  );

  // 3. accounts/remove must not reset session models when deleting an inactive backup slot
  const removeStart = hubSource.indexOf('case "accounts/remove":', switchEnd);
  const removeEnd = hubSource.indexOf('case "accounts/exportBackup":', removeStart);
  const removeBlock = hubSource.slice(removeStart, removeEnd);
  assert.ok(
    removeBlock.includes("removedWasActive"),
    "accounts/remove must skip session model reset when removing a non-active backup slot",
  );

  // 4. sessions/setModel clears poisoned orchestrator defaultModel when user pins a model
  const setModelStart = hubSource.indexOf('case "sessions/setModel":');
  const setModelEnd = hubSource.indexOf('case "sessions/setMode":', setModelStart);
  const setModelBlock = hubSource.slice(setModelStart, setModelEnd);
  assert.ok(
    setModelBlock.includes('/orchestrator/i.test(String(record.defaultModel || ""))'),
    "sessions/setModel must replace poisoned orchestrator defaultModel on explicit pin",
  );
}

await testSameAccountTokenRefreshDoesNotSwitchModel();
await testResolveDefaultAgyModelNeverHijacksToOrchestrator();
await testHubStaticPinningAndAccountGuards();
console.log("MODEL_PINNING_STABILITY_PASSED");
