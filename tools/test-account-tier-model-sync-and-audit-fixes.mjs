import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {once} from "node:events";
import {spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";

const repoRoot = fileURLToPath(new URL("../", import.meta.url));
const tmp = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-tier-sync-audit-"));
process.env.HOME = tmp;

const {
  AccountPoolStore,
  normalizeAccountTier,
  extractAntigravityTier,
  fetchAntigravitySubscriptionTier,
  inspectLiveAgentCredential,
  parseAntigravityUsageJson,
} = await import("../runtime/account-pool.mjs");
const {AgyHiddenModelRouter} = await import("../runtime/agy-hidden-router.mjs");
const {syncExtensions} = await import("../runtime/extension-sync.mjs");
const {isPublicAddress, publicAddresses, safeFetch} = await import("../runtime/provider-gateway.mjs");

async function testTierNormalizationAndExtraction() {
  // Real Google Cloud Code :loadCodeAssist response shape:
  // consumer accounts report currentTier="free-tier" even for Google AI Ultra subscribers,
  // while paidTier carries the actual paid subscription.
  const ultraLoadCodeAssist = {
    currentTier: {id: "free-tier", name: "Antigravity"},
    paidTier: {id: "g1-ultra-tier", name: "Google AI Ultra"},
  };
  assert.equal(extractAntigravityTier(ultraLoadCodeAssist), "Ultra");

  const proLoadCodeAssist = {
    currentTier: {id: "free-tier", name: "Antigravity"},
    paidTier: {id: "g1-pro-tier", name: "Google AI Pro"},
  };
  assert.equal(extractAntigravityTier(proLoadCodeAssist), "Pro");

  const freeLoadCodeAssist = {
    currentTier: {id: "free-tier", name: "Antigravity"},
  };
  assert.equal(extractAntigravityTier(freeLoadCodeAssist), "Free");

  // Generic product name alone must not be mislabeled as a tier
  assert.equal(normalizeAccountTier("antigravity", "Antigravity"), null);
  assert.equal(normalizeAccountTier("antigravity", "legacy-tier"), "Free");
  assert.equal(normalizeAccountTier("antigravity", "standard-tier"), "Standard");

  // Claude subscriptionType + rateLimitTier combinations
  assert.equal(normalizeAccountTier("claude", "max", {rateLimitTier: "default_claude_max_20x"}), "Max 20x");
  assert.equal(normalizeAccountTier("claude", "max", {rateLimitTier: "default_claude_max_5x"}), "Max 5x");
  assert.equal(normalizeAccountTier("claude", "max"), "Max");
  assert.equal(normalizeAccountTier("claude", "pro"), "Pro");

  // Codex plan normalization
  assert.equal(normalizeAccountTier("codex", "plus"), "Plus");
  assert.equal(normalizeAccountTier("codex", "pro"), "Pro");
  assert.equal(normalizeAccountTier("codex", "free"), "Free");

  // parseAntigravityUsageJson extracts tier when present
  const parsed = parseAntigravityUsageJson(JSON.stringify({
    command: {
      data: {
        paidTier: {id: "g1-ultra-tier", name: "Google AI Ultra"},
        groups: [{label: "Gemini 3", buckets: [{remainingFraction: 0.98, resetTime: "2026-12-15T00:00:00Z"}]}],
      },
    },
  }));
  assert.equal(parsed?.tier, "Ultra");

  // fetchAntigravitySubscriptionTier with mocked fetcher (no network)
  const ultraRes = await fetchAntigravitySubscriptionTier({
    accessToken: "mock-access-token",
    endpoints: ["https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist"],
    fetcher: async (url, init) => {
      assert.equal(init.method, "POST");
      assert.equal(init.headers.Authorization, "Bearer mock-access-token");
      return {ok: true, status: 200, json: async () => ultraLoadCodeAssist};
    },
  });
  assert.ok(ultraRes);
  assert.equal(ultraRes.tier, "Ultra");
  assert.equal(ultraRes.rawTierId, "g1-ultra-tier");

  const freeRes = await fetchAntigravitySubscriptionTier({
    accessToken: "mock-free-token",
    endpoints: ["https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist"],
    fetcher: async () => ({ok: true, status: 200, json: async () => freeLoadCodeAssist}),
  });
  assert.ok(freeRes);
  assert.equal(freeRes.tier, "Free");
  assert.equal(freeRes.rawTierId, "free-tier");
}

async function testAccountPoolTierPersistenceAndBackupImport() {
  const userHome = path.join(tmp, "pool-home");
  const agyDir = path.join(userHome, ".gemini", "antigravity-cli");
  await fs.mkdir(agyDir, {recursive: true});
  const tokenFile = path.join(agyDir, "antigravity-oauth-token");
  const expiryIso = new Date(Date.now() + 3600_000).toISOString();
  await fs.writeFile(tokenFile, JSON.stringify({
    token: {access_token: "tok-ultra-1", refresh_token: "rt-ultra-1", expiry: expiryIso},
    auth_method: "consumer",
    id_token_email: "ultra@example.com",
  }));

  const store = new AccountPoolStore({home: userHome, dataDir: path.join(userHome, ".solbraid-pool")});
  const saved = store.saveCurrentSnapshot("antigravity", {alias: "Ultra Slot"});
  assert.equal(saved.ok, true);
  const slotKey = saved.key;
  assert.ok(slotKey);
  const liveBefore = inspectLiveAgentCredential("antigravity", userHome);
  assert.equal(liveBefore.exists, true);

  // updateAccountTier persists normalized tier and respects expectedCredHash
  const mismatch = store.updateAccountTier("antigravity", "g1-ultra-tier", slotKey, {expectedCredHash: "wrong-hash"});
  assert.equal(mismatch.changed, false);
  const updated = store.updateAccountTier("antigravity", "g1-ultra-tier", slotKey, {expectedCredHash: liveBefore.credHash});
  assert.equal(updated.changed, true);
  assert.equal(updated.tier, "Ultra");

  // describePool surfaces slot tier into live.tier when token file itself lacks tier
  const pool = store.reconcileAgent("antigravity");
  assert.equal(pool.accounts[0].tier, "Ultra");
  assert.equal(pool.live.tier, "Ultra");

  // saveQuotaSnapshot also persists tier to acc.tier
  store.saveQuotaSnapshot("antigravity", {source: "agy-ls", tier: "g1-pro-tier", windows: []}, slotKey);
  assert.equal(store.reconcileAgent("antigravity").accounts[0].tier, "Pro");

  // importPoolBackup derives rtHash, tokenExpiresAt, and normalized tier from bundle files
  const exported = store.exportPoolBackup("antigravity");
  const importHome = path.join(tmp, "import-home");
  await fs.mkdir(importHome, {recursive: true});
  const importStore = new AccountPoolStore({home: importHome, dataDir: path.join(importHome, ".solbraid-pool")});
  const payload = JSON.parse(JSON.stringify(exported));
  payload.agents.antigravity.slots[0].tier = "g1-ultra-tier";
  const imported = importStore.importPoolBackup(payload, {activate: false});
  assert.equal(imported.ok, true);
  const impPool = importStore.reconcileAgent("antigravity");
  assert.equal(impPool.accounts.length, 1);
  assert.equal(impPool.accounts[0].tier, "Ultra");
  assert.ok(impPool.accounts[0].rtHash && impPool.accounts[0].rtHash.length >= 16);
  assert.ok(Number(impPool.accounts[0].tokenExpiresAt) > Date.now());
}

async function testHiddenRouterPassiveTierAndHttpUpstream() {
  const upstream = http.createServer((req, res) => {
    req.resume();
    if (req.url.includes(":loadCodeAssist")) {
      res.writeHead(200, {"content-type": "application/json"});
      res.end(JSON.stringify({
        currentTier: {id: "free-tier", name: "Antigravity"},
        paidTier: {id: "g1-ultra-tier", name: "Google AI Ultra"},
      }));
      return;
    }
    res.writeHead(200, {"content-type": "application/json"});
    res.end(JSON.stringify({ok: true}));
  });
  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");

  const detected = [];
  const dataDir = path.join(tmp, "router-data");
  const router = new AgyHiddenModelRouter({
    dataDir,
    home: tmp,
    onTierDetected: tier => detected.push(tier),
  });
  router.updateConfig({enabled: true, port: 39127, upstream: `http://127.0.0.1:${upstream.address().port}`});
  try {
    const endpoint = await router.ensureStarted();
    assert.ok(endpoint);
    const res = await fetch(`${endpoint}/v1internal:loadCodeAssist`, {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({metadata: {ideType: "ANTIGRAVITY"}}),
    });
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.paidTier.id, "g1-ultra-tier");
    assert.equal(router.lastDetectedTier, "Ultra");
    assert.deepEqual(detected.map(d => d.tier), ["Ultra"]);
    assert.equal(detected[0].rawTierId, "g1-ultra-tier");
  } finally {
    await router.stop();
    upstream.closeAllConnections();
    await new Promise(resolve => upstream.close(resolve));
  }
}

async function testSessionModelReconciliationOnAccountSwitch() {
  const hubSource = await fs.readFile(path.join(repoRoot, "runtime/agent-hub.mjs"), "utf8");
  const start = hubSource.indexOf("export function reconcileSessionModelForActiveAccount(");
  const end = hubSource.indexOf("\nasync function syncOfficialSessionsAfterAccountChange(", start);
  assert.ok(start >= 0 && end > start, "reconcileSessionModelForActiveAccount block not found");

  const fnCode = hubSource.slice(start, end).replace(/^export /, "") + "\nreconcileSessionModelForActiveAccount";
  const reconcile = vm.runInNewContext(fnCode, {
    updateConfigOptionValues: (opts, patch) => opts.map(o => patch[o.id] ? {...o, currentValue: patch[o.id]} : o),
    inferModelContextWindow: model => String(model).includes("gemini") ? 1_048_576 : 200_000,
  });

  // 1. Official session switched from Ultra model to Free default model
  const officialRec = {
    id: "sess-1",
    agentId: "antigravity",
    providerId: null,
    accountKey: "ultra-slot",
    accountCredHash: "hash-ultra",
    model: "claude-opus-4-6-thinking",
    effort: "high",
    configOptions: [{id: "model", currentValue: "claude-opus-4-6-thinking"}, {id: "thought_level", currentValue: "high"}],
    lastContextWindow: 200_000,
  };
  const change = reconcile(officialRec, {
    identity: {activeKey: "free-slot", credHash: "hash-free"},
    catalog: {
      defaultModel: "gemini-3-flash",
      defaultEffort: "medium",
      groupedModels: [{id: "gemini-3-flash", label: "Gemini 3 Flash", isDefault: true}],
    },
    forceAdoptDefault: true,
  });
  assert.ok(change);
  assert.equal(change.previousModel, "claude-opus-4-6-thinking");
  assert.equal(change.model, "gemini-3-flash");
  assert.equal(officialRec.model, "gemini-3-flash");
  assert.equal(officialRec.effort, "medium");
  assert.equal(officialRec._pendingModelSync, true);
  assert.equal(officialRec.accountSyncRequired, undefined);
  assert.equal(officialRec.lastContextWindow, 1_048_576);
  assert.equal(officialRec.configOptions[0].currentValue, "gemini-3-flash");

  // 2. Custom-provider session must NEVER be modified when official account switches
  const customRec = {
    id: "sess-custom",
    agentId: "antigravity",
    providerId: "custom-relay-1",
    model: "claude-opus-4-6-thinking",
  };
  assert.equal(reconcile(customRec, {
    identity: {activeKey: "free-slot", credHash: "hash-free"},
    catalog: {defaultModel: "gemini-3-flash", defaultEffort: null, groupedModels: []},
    forceAdoptDefault: true,
  }), null);
  assert.equal(customRec.model, "claude-opus-4-6-thinking");

  // 3. Offline switch (no catalog yet) marks accountSyncRequired for lazy reconcile on next attach
  const offlineRec = {
    id: "sess-offline",
    agentId: "antigravity",
    providerId: null,
    accountKey: "ultra-slot",
    accountCredHash: "hash-ultra",
    model: "claude-opus-4-6-thinking",
  };
  const pending = reconcile(offlineRec, {
    identity: {activeKey: "free-slot", credHash: "hash-free"},
    catalog: null,
    forceAdoptDefault: true,
  });
  assert.equal(pending?.pendingSync, true);
  assert.equal(offlineRec.accountSyncRequired, true);
}

async function testExtensionSyncMissingProjectDirs() {
  const missingProject = path.join(tmp, "does-not-exist-project");
  const scope = `project:${missingProject}`;
  // Must not throw ReferenceError: nextManagedProjects is not defined
  const result = await syncExtensions({
    registry: {
      instructions: [{id: "i1", scope, targets: ["claude", "codex", "antigravity"], enabled: true, content: "Be concise"}],
      subagents: [{id: "a1", name: "helper", scope, targets: ["claude", "codex", "antigravity"], enabled: true, prompt: "Help"}],
      hooks: [{id: "h1", scope, targets: ["claude", "codex", "antigravity"], enabled: true, event: "PreToolUse", command: "true"}],
    },
    secrets: {},
  });
  assert.ok(result && typeof result === "object");
}

async function testProviderGatewayFakeIpAndSafeDecode() {
  // Literal 198.18.x.x remains non-public (blocks direct SSRF to literal RFC2544 IPs)
  assert.equal(isPublicAddress("198.18.0.1"), false);
  await assert.rejects(publicAddresses("198.18.0.1"), /non-public/);

  // Public domain resolved solely to Android TUN Fake-IP (198.18.0.0/15) is permitted
  const fakeRecords = await publicAddresses("api.openai.com", async () => [{address: "198.18.0.42", family: 4}]);
  assert.deepEqual(fakeRecords, [{address: "198.18.0.42", family: 4}]);

  // Private hostname or mixed records with Fake-IP must still be rejected
  await assert.rejects(publicAddresses("localhost", async () => [{address: "198.18.0.42", family: 4}]), /non-public/);
  await assert.rejects(publicAddresses("api.openai.com", async () => [
    {address: "198.18.0.42", family: 4},
    {address: "127.0.0.1", family: 4},
  ]), /non-public/);

  // Malformed percent-encoding in pathname must not throw URIError in safeFetch
  const srv = http.createServer((req, res) => {
    res.writeHead(200, {"content-type": "text/plain"});
    res.end("ok:" + req.url);
  });
  srv.listen(0, "127.0.0.1");
  await once(srv, "listening");
  try {
    const resp = await safeFetch(`http://127.0.0.1:${srv.address().port}/bad%ZZpath`, {transportOpts: {proxyUrl: "direct"}});
    assert.equal(resp.status, 200);
    assert.equal(await resp.text(), "ok:/bad%ZZpath");
  } finally {
    srv.closeAllConnections();
    await new Promise(resolve => srv.close(resolve));
  }
}

async function testShellScriptFixes() {
  // 1. self-update-watchdog.sh launch_and_verify retries past stale/mismatched heartbeat
  const wdSrc = await fs.readFile(path.join(repoRoot, "runtime/self-update-watchdog.sh"), "utf8");
  const fnStart = wdSrc.indexOf("heartbeat_instance() {");
  const fnEnd = wdSrc.indexOf("cleanup_staged_src()");
  assert.ok(fnStart >= 0 && fnEnd > fnStart);
  const wdRun = spawnSync("bash", ["-eu", "-c", wdSrc.slice(fnStart, fnEnd) + `
    PKG=mock
    TX_ID=tx-1
    TARGET_VERSION=14
    HEARTBEAT_FILE="$PWD/hb.json"
    TIMEOUT_SEC=5
    LOG_FILE="$PWD/wd.log"
    ACTIVITY=mock
    pidof() { echo $$; }
    expected_start=$(cut -d ' ' -f22 /proc/$$/stat)
    tick=0
    am() {
      printf '{"txId":"stale-tx","ok":1,"versionCode":14,"pid":%s,"processStartTime":%s}' "$$" "$expected_start" > "$HEARTBEAT_FILE"
    }
    sleep() {
      tick=$((tick + 1))
      if [ "$tick" -eq 1 ]; then
        printf '{"txId":"tx-1","ok":1,"versionCode":14,"pid":%s,"processStartTime":%s}' "$$" "$expected_start" > "$HEARTBEAT_FILE"
      fi
    }
    launch_and_verify
  `], {cwd: tmp, encoding: "utf8", timeout: 8000});
  assert.equal(wdRun.status, 0, wdRun.stderr);

  // 2. self-update-watchdog.sh passes 9<&9 for mksh FD_CLOEXEC compatibility
  assert.match(wdSrc, /flock -nx 9 9<&9/);
  assert.match(wdSrc, /setsid \/system\/bin\/sh "\$0" "\$sub_flag" "\$apk" <\/dev\/null >>"\$LOG_FILE" 2>&1 9<&9 &/);

  // 3. prepare-vm-runtime.sh avoids bare exec 9<. (uses compound redirect 9<.)
  const prepSrc = await fs.readFile(path.join(repoRoot, "runtime/prepare-vm-runtime.sh"), "utf8");
  assert.doesNotMatch(prepSrc, /^\s*exec 9<\./m);
  assert.match(prepSrc, /\} 9<\./);

  // 4. run-linux.sh handles /data/user/0 -> /data/data alias and does not put daemons in top-app
  const runLinuxSrc = await fs.readFile(path.join(repoRoot, "runtime/run-linux.sh"), "utf8");
  assert.match(runLinuxSrc, /\/data\/user\/0\/\*\)/);
  assert.doesNotMatch(runLinuxSrc, /\/dev\/cpuctl\/top-app\/cgroup\.procs/);
  assert.match(runLinuxSrc, /flock -x 9 9<&9/);
}

try {
  await testTierNormalizationAndExtraction();
  await testAccountPoolTierPersistenceAndBackupImport();
  await testHiddenRouterPassiveTierAndHttpUpstream();
  await testSessionModelReconciliationOnAccountSwitch();
  await testExtensionSyncMissingProjectDirs();
  await testProviderGatewayFakeIpAndSafeDecode();
  await testShellScriptFixes();
  console.log("ACCOUNT_TIER_MODEL_SYNC_AND_AUDIT_FIXES_PASSED");
} finally {
  await fs.rm(tmp, {recursive: true, force: true});
}
