import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {once} from "node:events";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {setTimeout as delay} from "node:timers/promises";
import {fileURLToPath} from "node:url";
import {after, test} from "node:test";

const home = await fs.mkdtemp(path.join(os.tmpdir(), "audit-batch4-m4-"));
process.env.HOME = home;
after(() => fs.rm(home, {recursive: true, force: true}));
const {recordUsageEvent, LEDGER_FILE} = await import("../runtime/usage-ledger.mjs");

test("ledger redacts credentials before truncation and preserves unknown indices", async () => {
  const secrets = ["bearerPrivate", "sk-private123", "headerPrivate", "queryPrivate", "jsonPrivate"];
  const err = 'Bearer bearerPrivate sk-private123 x-api-key: headerPrivate ?key=queryPrivate {"x-api-key":"jsonPrivate"}';
  const result = await recordUsageEvent({err: err + "\nAuthorization: Token authPrivate", status: 502});
  assert.ok(!result.record.err.includes("authPrivate"));
  for (const secret of secrets) assert.ok(!result.record.err.includes(secret));
  assert.equal(result.record.keyIdx, -1);
  const boundary = await recordUsageEvent({err: "x".repeat(464) + " key=boundaryPrivate", status: 502, keyIdx: 0});
  assert.equal(boundary.record.keyIdx, 0);
  assert.ok(!boundary.record.err.includes("boundary"));
});

async function ledgerRow(sessionId) {
  for (let i = 0; i < 150; i++) {
    const rows = (await fs.readFile(LEDGER_FILE, "utf8").catch(() => "")).trim().split("\n").filter(Boolean);
    const row = rows.map(line => JSON.parse(line)).find(row => row.sessionId === sessionId);
    if (row) return row;
    await delay(20);
  }
  assert.fail("Missing ledger row for " + sessionId);
}

test("client cancellation leaves rotation and health intact, 504 retries the pool and records the winning key", async () => {
  const keys = ["opaque-first", "opaque-second"];
  const seen = [];
  let mode = "stall";
  let upstreamStarted;
  let gatewayToken;
  const upstream = http.createServer((req, res) => {
    req.resume();
    seen.push(req.headers.authorization);
    if (mode === "stall") { upstreamStarted(); return; }
    if (mode === "stream") {
      res.writeHead(200, {"content-type": "text/event-stream"});
      res.write('data: {"choices":[{"delta":{"content":"partial"}}]}\n\n');
      return;
    }
    const status = mode === "error" ? 400 : mode === "retry" && seen.at(-1) === "Bearer " + keys[0] ? 504 : 200;
    res.writeHead(status, {"content-type": "application/json"});
    res.end(JSON.stringify(status === 200 ? {choices: [{message: {content: "ok"}}]} :
      {error: {message: ["diagnostic", ...keys, gatewayToken, "Bearer relayPrivate"].join(" ")}}));
  });
  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");
  const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/provider-gateway.mjs", import.meta.url))],
    {stdio: ["pipe", "pipe", "inherit"]});
  const exited = once(child, "exit");
  const lines = createInterface({input: child.stdout})[Symbol.asyncIterator]();
  let id = 0;
  async function rpc(method, params = {}) {
    child.stdin.write(JSON.stringify({id: ++id, method, params}) + "\n");
    const packet = JSON.parse((await lines.next()).value);
    assert.equal(packet.error, undefined);
    return packet.result;
  }
  try {
    const {port, token} = await rpc("initialize");
    gatewayToken = token;
    await rpc("providers/sync", {providers: [{id: "audit", protocol: "openai_chat", apiKeys: keys,
      authMode: "bearer", baseUrl: "http://127.0.0.1:" + upstream.address().port}]});
    const request = (sid, signal = AbortSignal.timeout(5000)) => fetch("http://127.0.0.1:" + port +
      "/openai-chat/audit/sid/" + sid + "/v1/chat/completions", {method: "POST", signal,
      headers: {"x-galiais-token": token}, body: JSON.stringify({model: "demo", stream: mode === "stream", messages: []})});
    const controller = new AbortController();
    const started = new Promise(resolve => { upstreamStarted = resolve; });
    const pending = request("cancel", controller.signal);
    await Promise.race([started, pending.then(() => assert.fail("expected a pending request")),
      delay(5000, null, {ref: false}).then(() => assert.fail("upstream not reached"))]);
    controller.abort();
    await assert.rejects(pending, {name: "AbortError"});
    assert.equal((await ledgerRow("cancel")).status, 499);
    assert.equal((await rpc("providers/health")).providers.audit.coolingCount, 0);
    mode = "stream";
    const streaming = new AbortController();
    const response = await request("stream-cancel", streaming.signal);
    const reader = response.body.getReader();
    assert.equal((await reader.read()).done, false);
    streaming.abort();
    const interrupted = await ledgerRow("stream-cancel");
    assert.equal(interrupted.status, 499);
    assert.equal(interrupted.keyIdx, 0);
    assert.equal((await rpc("providers/health")).providers.audit.coolingCount, 0);
    mode = "retry";
    assert.equal((await request("retry")).status, 200);
    assert.deepEqual(seen, [keys[0], keys[0], keys[0], keys[1]].map(k => "Bearer " + k));
    assert.equal((await ledgerRow("retry")).keyIdx, 1);
    assert.equal((await rpc("providers/health")).providers.audit.coolingCount, 1);
    mode = "error";
    assert.equal((await request("error")).status, 400);
    const row = await ledgerRow("error");
    assert.equal(row.keyIdx, 1);
    assert.match(row.err, /diagnostic/);
    for (const secret of [...keys, token, "relayPrivate"]) assert.ok(!row.err.includes(secret));
  } finally {
    child.kill();
    upstream.closeAllConnections();
    await Promise.all([exited, new Promise(resolve => upstream.close(resolve))]);
  }
});
