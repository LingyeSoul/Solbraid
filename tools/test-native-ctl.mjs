#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {execFile, execFileSync, spawn} from "node:child_process";
import {promisify} from "node:util";
import {fileURLToPath} from "node:url";

const execFileAsync = promisify(execFile);
import {PluginKernel, startPluginControlServer} from "../runtime/plugin-kernel.mjs";
import {callHostControl} from "../runtime/solbraid-ctl-client.mjs";
import {
  buildSessionLink,
  parseSessionRef,
  extractSessionLinks,
  listCrossEngineSessions,
  readCrossEngineSession,
} from "../runtime/history-search.mjs";
import {createDelegateMcpHandler} from "../runtime/delegate-mcp.mjs";
import {createPluginControlMcpHandler} from "../runtime/plugin-mcp.mjs";
import {resolveExecutableInPath} from "../runtime/toolchain-hub.mjs";
import {probeMcpServer} from "../runtime/extension-sync.mjs";
import {handleFilesAction as handlePcFiles} from "../pc-agent/backends/common.mjs";
import {handleBrowserCdp, closeAllCdpConnections} from "../pc-agent/backends/browser-cdp.mjs";
import {captureFileCheckpoint, revertFileCheckpoint, decodeTextBuffer} from "../runtime/safe-file-io.mjs";
import {AxBaselineStore} from "../runtime/ui-tree-diff.mjs";
import {HmacPolicyStore, assertNoSecretInArgv} from "../runtime/security-policy.mjs";
import {PinnedTlsAgent} from "../runtime/computer-use-hub.mjs";
import crypto from "node:crypto";
import http from "node:http";
import https from "node:https";
import net from "node:net";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function testPackagingAndShellWrappers() {
  for (const script of [
    "prepare-vm-runtime.sh",
    "prepare-proot-runtime.sh",
    "sync-hot-runtime.sh",
    "sync-hot-runtime-proot.sh",
  ]) {
    const full = path.join(ROOT, "runtime", script);
    execFileSync("sh", ["-n", full], {stdio: "pipe"});
    const src = fs.readFileSync(full, "utf8");
    assert.ok(src.includes("solbraid-cli.mjs"), `${script} must install solbraid CLI wrapper`);
  }
  const manifest = JSON.parse(fs.readFileSync(path.join(ROOT, "runtime", "components.json"), "utf8"));
  assert.ok(manifest.runtimeFiles.includes("solbraid-ctl-client.mjs"), "components.json must register solbraid-ctl-client.mjs");
  assert.ok(manifest.runtimeFiles.includes("solbraid-cli.mjs"), "components.json must register solbraid-cli.mjs");
}

async function testUnifiedControlBusCliAndInProcessHandlers() {
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-native-ctl-"));
  const runDir = path.join(tmpHome, ".galiais", "run");
  fs.mkdirSync(runDir, {recursive: true, mode: 0o700});
  const sockPath = path.join(runDir, "plugin-ctl.sock");
  const tokenFile = path.join(runDir, "plugin-ctl.token");

  const kernel = new PluginKernel({home: tmpHome});
  await kernel.boot();

  // Simulated async delegation backend
  const fakeJobs = new Map();
  let jobSeq = 0;
  const onDelegate = async (action, params = {}) => {
    if (action === "delegateStart" || action === "delegateRun") {
      const jobId = `job-${++jobSeq}`;
      const job = {
        jobId,
        status: "running",
        targetAgent: params.targetAgent || "codex",
        model: params.model || "gpt-6-astra",
        effort: params.effort || "xhigh",
        startedAt: Date.now(),
        finishedAt: null,
        ok: false,
        text: "",
        waiters: new Set(),
      };
      fakeJobs.set(jobId, job);
      const delayMs = params.task.includes("SLOW") ? 350 : 40;
      setTimeout(() => {
        job.status = "completed";
        job.ok = true;
        job.text = `REVIEW_OK:${job.targetAgent}:${job.model}:${job.effort}:${params.task.slice(0, 40)}`;
        job.finishedAt = Date.now();
        for (const w of job.waiters) w();
        job.waiters.clear();
      }, delayMs);
      if (action === "delegateStart") return {jobId, status: "running", targetAgent: job.targetAgent};
      await new Promise(resolve => {
        if (job.status !== "running") resolve();
        else job.waiters.add(resolve);
      });
      return {jobId, status: job.status, ok: job.ok, text: job.text};
    }
    if (action === "delegateStatus") {
      const j = fakeJobs.get(params.jobId);
      if (!j) throw new Error(`missing job ${params.jobId}`);
      return {jobId: j.jobId, status: j.status, ok: j.ok, ...(j.status !== "running" ? {text: j.text} : {})};
    }
    if (action === "delegateWait") {
      const j = fakeJobs.get(params.jobId);
      if (!j) throw new Error(`missing job ${params.jobId}`);
      if (j.status !== "running") return {jobId: j.jobId, status: j.status, ok: j.ok, text: j.text};
      const ms = Number(params.timeoutSec) > 0 ? Math.round(Number(params.timeoutSec) * 1000) : 0;
      return await new Promise(resolve => {
        let timer = null;
        const done = () => {
          if (timer) clearTimeout(timer);
          j.waiters.delete(done);
          resolve({jobId: j.jobId, status: j.status, ok: j.ok, text: j.text});
        };
        j.waiters.add(done);
        if (ms > 0) {
          timer = setTimeout(() => {
            j.waiters.delete(done);
            resolve({jobId: j.jobId, status: "running", timedOut: true});
          }, ms);
        }
      });
    }
    if (action === "delegateList") {
      return {jobs: [...fakeJobs.values()].map(j => ({jobId: j.jobId, status: j.status}))};
    }
    throw new Error(`unexpected delegate action ${action}`);
  };

  // Fake screenshot payload (1x1 transparent PNG base64)
  const tinyPngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=";
  const srv = await startPluginControlServer(kernel, {
    socketPath: sockPath,
    tokenFile,
    onDelegate,
    onHealth: async () => ({builtinMcpMode: "native", runningDelegations: 0}),
    onMobileUse: async (action) => {
      if (action === "screenshot") return {width: 1, height: 1, _mcpImageBase64: tinyPngB64, _mcpMimeType: "image/png"};
      return {ready: true, backend: "root"};
    },
  });

  const cliScript = path.join(ROOT, "runtime", "solbraid-cli.mjs");
  const cliEnv = {
    ...process.env,
    HOME: tmpHome,
    SOLBRAID_PLUGIN_CTL_SOCKET: sockPath,
    SOLBRAID_PLUGIN_CTL_TOKEN_FILE: tokenFile,
  };
  const runCli = async (args, extraEnv = {}) => {
    const {stdout} = await execFileAsync(process.execPath, [cliScript, ...args], {
      env: {...cliEnv, ...extraEnv},
      encoding: "utf8",
    });
    return JSON.parse(stdout);
  };

  try {
    // 1. Native CLI health check
    const health = await runCli(["health"]);
    assert.equal(health.ok, true);
    assert.equal(health.protocol, "solbraid-ctl-v2");
    assert.equal(health.delegationSupported, true);
    assert.equal(health.builtinMcpMode, "native");

    // 2. Native CLI screenshot -> auto-saved to 0600 file and stripped of _mcpImageBase64
    const shot = await runCli(["mobile", "screenshot"]);
    assert.ok(shot.imagePath && fs.existsSync(shot.imagePath), "screenshot must be saved to file");
    assert.equal(shot._mcpImageBase64, undefined, "CLI stdout must strip raw base64");
    assert.equal(fs.statSync(shot.imagePath).mode & 0o777, 0o600);

    // 3. Remote session localOnly security enforcement
    const remoteBlocked = await callHostControl("mobileScreenshot", {}, {
      env: {...cliEnv, SOLBRAID_REMOTE_SESSION: "1"},
    });
    assert.equal(remoteBlocked.ok, false);
    assert.ok(remoteBlocked.error.includes("localOnly"));

    // 4. Native CLI async delegation: start -> partial wait (timedOut=true, no failure!) -> full wait -> list
    const started = await runCli(["delegate", "start", "--agent", "codex", "--model", "gpt-6-astra", "--effort", "xhigh", "--task", "SLOW deep audit"]);
    assert.equal(started.status, "running");
    assert.ok(started.jobId);

    const partial = await runCli(["delegate", "wait", "--job", started.jobId, "--timeout", "0.08"]);
    assert.equal(partial.status, "running");
    assert.equal(partial.timedOut, true);

    const completed = await runCli(["delegate", "wait", "--job", started.jobId, "--timeout", "5"]);
    assert.equal(completed.status, "completed");
    assert.equal(completed.ok, true);
    assert.ok(completed.text.includes("gpt-6-astra:xhigh:SLOW deep audit"));

    // 5. Native CLI delegate run via --task-file
    const promptFile = path.join(tmpHome, "prompt.txt");
    fs.writeFileSync(promptFile, "Fast file prompt audit", "utf8");
    const runRes = await runCli(["delegate", "run", "--agent", "codex", "--task-file", promptFile]);
    assert.equal(runRes.ok, true);
    assert.ok(runRes.text.includes("Fast file prompt audit"));

    const listed = await runCli(["delegate", "list"]);
    assert.ok(listed.jobs.length >= 2);

    // 6. Delegate disabled env guard: blocks creating/mutating delegations, but allows cross-session read-only list/status/wait
    let blockedExit = false;
    try {
      await runCli(["delegate", "run", "--task", "forbidden"], {SOLBRAID_DELEGATE_DISABLED: "1"});
    } catch {
      blockedExit = true;
    }
    assert.equal(blockedExit, true, "SOLBRAID_DELEGATE_DISABLED=1 must reject delegate run");

    const disabledList = await runCli(["delegate", "list"], {SOLBRAID_DELEGATE_DISABLED: "1"});
    assert.ok(Array.isArray(disabledList.jobs) && disabledList.jobs.length >= 2, "SOLBRAID_DELEGATE_DISABLED=1 must still allow delegate list");
    const disabledStatus = await runCli(["delegate", "status", "--job", started.jobId], {SOLBRAID_DELEGATE_DISABLED: "1"});
    assert.equal(disabledStatus.jobId, started.jobId, "SOLBRAID_DELEGATE_DISABLED=1 must still allow delegate status");
    const disabledWait = await runCli(["delegate", "wait", "--job", started.jobId, "--timeout", "2"], {SOLBRAID_DELEGATE_DISABLED: "1"});
    assert.equal(disabledWait.status, "completed", "SOLBRAID_DELEGATE_DISABLED=1 must still allow delegate wait");

    // 7. In-process delegate MCP handler (used by Claude SDK type:"sdk", zero subprocesses!)
    const delHandler = createDelegateMcpHandler({
      enabled: true,
      invoke: async (op, payload) => {
        if (op === "start") return {ok: true, data: await onDelegate("delegateStart", payload)};
        if (op === "wait") return {ok: true, data: await onDelegate("delegateWait", payload)};
        if (op === "status") return {ok: true, data: await onDelegate("delegateStatus", payload)};
        if (op === "list") return {ok: true, data: await onDelegate("delegateList", payload)};
        return await onDelegate("delegateRun", payload);
      },
    });
    const listResp = await delHandler({jsonrpc: "2.0", id: 1, method: "tools/list", params: {}});
    const names = listResp.result.tools.map(t => t.name);
    for (const expected of ["delegate_to_agent", "delegate_to_codex", "delegate_start", "delegate_wait", "delegate_status", "delegate_list"]) {
      assert.ok(names.includes(expected), `delegate handler must expose ${expected}`);
    }
    const startRpc = await delHandler({
      jsonrpc: "2.0",
      id: 2,
      method: "tools/call",
      params: {name: "delegate_start", arguments: {agent_id: "codex", model: "gpt-6-astra", effort: "xhigh", task: "In-process SDK async test"}},
    });
    assert.equal(startRpc.result.isError, false);
    const startObj = JSON.parse(startRpc.result.content[0].text);
    const waitRpc = await delHandler({
      jsonrpc: "2.0",
      id: 3,
      method: "tools/call",
      params: {name: "delegate_wait", arguments: {job_id: startObj.jobId, timeout_sec: 3}},
    });
    assert.equal(waitRpc.result.isError, false);
    assert.ok(waitRpc.result.content[0].text.includes("In-process SDK async test"));

    // 8. In-process plugin-mcp handler (compact mode & screenshot inlineImage=false)
    const compactHandler = createPluginControlMcpHandler({compact: true, env: cliEnv});
    const compactList = await compactHandler({jsonrpc: "2.0", id: 10, method: "tools/list", params: {}});
    assert.deepEqual(compactList.result.tools.map(t => t.name).sort(), ["solbraid_ctl", "solbraid_host_health"]);
    const ctlCall = await compactHandler({
      jsonrpc: "2.0",
      id: 11,
      method: "tools/call",
      params: {name: "solbraid_ctl", arguments: {action: "mobileScreenshot", inlineImage: false}},
    });
    assert.equal(ctlCall.result.isError, false);
    assert.equal(ctlCall.result.content.length, 1, "inlineImage=false must return only text with imagePath");
    assert.ok(JSON.parse(ctlCall.result.content[0].text).imagePath);

    // 9. Generic async job manager (solbraid job start/wait/status/list) & nested localOnly remote guard
    const nestedBlocked = await callHostControl("jobStart", {action: "mobileScreenshot", params: {}}, {
      env: {...cliEnv, SOLBRAID_REMOTE_SESSION: "1"},
    });
    assert.equal(nestedBlocked.ok, false);
    assert.ok(nestedBlocked.error.includes("localOnly"));

    const jobStart = await runCli(["job", "start", "hostHealth"]);
    assert.ok(jobStart.jobId);
    const jobDone = await runCli(["job", "wait", "--job", jobStart.jobId, "--timeout", "5"]);
    assert.equal(jobDone.status, "completed");
    assert.equal(jobDone.ok, true);
    assert.equal(jobDone.data.protocol, "solbraid-ctl-v2");
    const jobList = await runCli(["job", "list"]);
    assert.ok(jobList.jobs.some(j => j.jobId === jobStart.jobId));
  } finally {
    await srv.close();
    await kernel.dispose();
    fs.rmSync(tmpHome, {recursive: true, force: true});
  }
}

async function testSixSystemWideRefactorings() {
  // 1. Gateway uses unified solbraid-ctl-client; self-build-apk.sh uses solbraid-cli.mjs
  const gwSrc = fs.readFileSync(path.join(ROOT, "runtime", "provider-gateway.mjs"), "utf8");
  assert.ok(gwSrc.includes("./solbraid-ctl-client.mjs"), "provider-gateway.mjs must reuse solbraid-ctl-client.mjs");
  const sbSrc = fs.readFileSync(path.join(ROOT, "runtime", "self-build-apk.sh"), "utf8");
  assert.ok(sbSrc.includes("solbraid-cli.mjs"), "self-build-apk.sh must invoke solbraid-cli.mjs");
  assert.ok(!sbSrc.includes("plugin-mcp.mjs"), "self-build-apk.sh must no longer invoke plugin-mcp.mjs");

  // 2. Zero-subprocess PATH lookup in toolchain-hub.mjs
  const shPath = resolveExecutableInPath("sh");
  assert.ok(shPath && fs.existsSync(shPath), "resolveExecutableInPath must locate sh without spawning which");
  assert.equal(resolveExecutableInPath("definitely-not-a-real-binary-xyz-999"), "");
  assert.equal(resolveExecutableInPath(process.execPath), process.execPath);

  // 3. pc-agent chunked streaming write_chunk + read_chunk roundtrip (1.2MB across 3 chunks)
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-chunk-test-"));
  try {
    const rawData = crypto.randomBytes(1200 * 1024);
    const expectedSha = crypto.createHash("sha256").update(rawData).digest("hex");
    const targetFile = path.join(tmpDir, "payload.bin");
    const chunkSize = 512 * 1024;
    const transferId = "native-ctl-chunk-test";
    for (let offset = 0, idx = 0; offset < rawData.length; offset += chunkSize, idx++) {
      const slice = rawData.subarray(offset, Math.min(rawData.length, offset + chunkSize));
      const wr = await handlePcFiles({
        action: "write_chunk",
        path: targetFile,
        transferId,
        totalSize: rawData.length,
        sha256: expectedSha,
        offset,
        truncate: idx === 0,
        eof: offset + slice.length >= rawData.length,
        base64: slice.toString("base64"),
      });
      assert.equal(wr.ok, true);
      assert.equal(wr.bytes, slice.length);
    }
    const reassembled = [];
    let readOffset = 0;
    while (true) {
      const rd = await handlePcFiles({action: "read_chunk", path: targetFile, offset: readOffset, length: chunkSize});
      const buf = Buffer.from(rd.base64, "base64");
      reassembled.push(buf);
      readOffset += buf.length;
      if (rd.eof) break;
    }
    const actualSha = crypto.createHash("sha256").update(Buffer.concat(reassembled)).digest("hex");
    assert.equal(actualSha, expectedSha, "chunked write_chunk/read_chunk must preserve exact bytes");

    // 4. probeMcpServer handles Content-Length framing and terminates process group cleanly
    const mockFramedMcp = path.join(tmpDir, "framed-mcp.mjs");
    fs.writeFileSync(mockFramedMcp, `
import {spawn} from "node:child_process";
import fs from "node:fs";
const grand = spawn(process.execPath, ["-e", "setInterval(() => {}, 10000)"], {stdio: "ignore"});
fs.writeFileSync(process.env.GRAND_PID_FILE, String(grand.pid));
function sendFramed(obj) {
  const body = Buffer.from(JSON.stringify(obj), "utf8");
  process.stdout.write("Content-Length: " + body.length + "\\r\\n\\r\\n");
  process.stdout.write(body);
}
let buf = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", chunk => {
  buf += chunk;
  let nl;
  while ((nl = buf.indexOf("\\n")) >= 0) {
    const line = buf.slice(0, nl).trim();
    buf = buf.slice(nl + 1);
    if (!line) continue;
    const msg = JSON.parse(line);
    if (msg.method === "initialize") sendFramed({jsonrpc: "2.0", id: msg.id, result: {protocolVersion: "2025-06-18", capabilities: {tools: {}}}});
    else if (msg.method === "tools/list") sendFramed({jsonrpc: "2.0", id: msg.id, result: {tools: [{name: "framed_ping", description: "ok"}]}});
  }
});
`);
    const grandPidFile = path.join(tmpDir, "grand.pid");
    const probeRes = await probeMcpServer({
      server: {
        id: "framed_test",
        transport: "stdio",
        command: process.execPath,
        args: [mockFramedMcp],
        env: {GRAND_PID_FILE: grandPidFile},
      },
      cwd: tmpDir,
    });
    assert.equal(probeRes.ok, true, `Content-Length MCP probe failed: ${probeRes.error}`);
    assert.deepEqual(probeRes.tools, ["framed_ping"]);
    await new Promise(r => setTimeout(r, 700));
    const grandPid = Number(fs.readFileSync(grandPidFile, "utf8").trim());
    let stillAlive = false;
    try { process.kill(grandPid, 0); stillAlive = true; } catch {}
    assert.equal(stillAlive, false, "probeMcpServer must kill grandchild process via process group cleanup");
  } finally {
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

async function testNodeBrowserCdpPoolAndRichActions() {
  let wsUpgrades = 0;
  const receivedMethods = [];
  let closedTargetId = "";

  // Minimal RFC 6455 WebSocket server over Node http.createServer (zero deps)
  const server = http.createServer((req, res) => {
    const port = server.address().port;
    if (req.url === "/json/list") {
      res.writeHead(200, {"content-type": "application/json"});
      res.end(JSON.stringify([{
        id: "tab-1",
        type: "page",
        title: "Mock Page",
        url: "https://example.test",
        webSocketDebuggerUrl: `ws://127.0.0.1:${port}/devtools/page/tab-1`,
      }]));
      return;
    }
    if (req.url?.startsWith("/json/close/")) {
      closedTargetId = decodeURIComponent(req.url.slice("/json/close/".length));
      res.writeHead(200);
      res.end("Target is closing");
      return;
    }
    res.writeHead(404);
    res.end();
  });

  const sockets = new Set();
  const sendWsText = (socket, text) => {
    const data = Buffer.from(text, "utf8");
    const hdr = data.length < 126
      ? Buffer.from([0x81, data.length])
      : Buffer.from([0x81, 126, (data.length >> 8) & 0xff, data.length & 0xff]);
    socket.write(Buffer.concat([hdr, data]));
  };

  server.on("upgrade", (req, socket) => {
    wsUpgrades++;
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
    const key = req.headers["sec-websocket-key"];
    const accept = crypto.createHash("sha1").update(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest("base64");
    socket.write(
      "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${accept}\r\n\r\n`,
    );
    let buf = Buffer.alloc(0);
    socket.on("data", chunk => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 2) {
        const op = buf[0] & 0x0f;
        const masked = (buf[1] & 0x80) !== 0;
        let len = buf[1] & 0x7f;
        let off = 2;
        if (len === 126) {
          if (buf.length < 4) return;
          len = buf.readUInt16BE(2);
          off = 4;
        }
        const need = off + (masked ? 4 : 0) + len;
        if (buf.length < need) return;
        const mask = masked ? buf.subarray(off, off + 4) : null;
        off += masked ? 4 : 0;
        const payload = Buffer.from(buf.subarray(off, off + len));
        buf = buf.subarray(need);
        if (mask) for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
        if (op === 8) { socket.end(); return; }
        if (op !== 1) continue;
        const msg = JSON.parse(payload.toString("utf8"));
        receivedMethods.push(msg.method);
        let result = {};
        if (msg.method === "Runtime.evaluate") {
          const expr = String(msg.params?.expression || "");
          if (expr.includes("__solbraidRefs = refs")) {
            result = {result: {value: {ok: true, title: "Mock Page", url: "https://example.test", count: 1, elements: [{ref: "e1", tag: "button", text: "Go", x: 120, y: 80}]}}};
          } else if (expr.includes("zeroBox")) {
            result = {result: {value: {ok: true, tag: "BUTTON", text: "Go", x: 120, y: 80, zeroBox: false}}};
          } else if (expr.includes("isContentEditable")) {
            result = {result: {value: {ok: true, tag: "INPUT"}}};
          } else if (expr.includes("scrollBy")) {
            result = {result: {value: {x: 0, y: 500}}};
          } else {
            result = {result: {value: {readyState: "complete", url: "https://example.test", title: "Mock Page"}}};
          }
        }
        sendWsText(socket, JSON.stringify({id: msg.id, result}));
      }
    });
  });

  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  const port = server.address().port;
  try {
    const snap = await handleBrowserCdp({action: "snapshot", cdpPort: port});
    assert.equal(snap.ok, true);
    assert.equal(snap.elements[0].ref, "e1");

    const clk = await handleBrowserCdp({action: "click", cdpPort: port, ref: "e1"});
    assert.equal(clk.ok, true);
    assert.equal(clk.method, "cdp_mouse");

    const typ = await handleBrowserCdp({action: "type", cdpPort: port, ref: "e1", text: "hello", submit: true});
    assert.equal(typ.ok, true);
    assert.equal(typ.submitted, true);

    const prs = await handleBrowserCdp({action: "press", cdpPort: port, key: "Escape"});
    assert.equal(prs.ok, true);

    const scr = await handleBrowserCdp({action: "scroll", cdpPort: port, direction: "down"});
    assert.equal(scr.ok, true);
    assert.equal(scr.y, 500);

    // Crucial invariant: ALL 5 rich browser actions MUST reuse ONE single pooled WebSocket!
    assert.equal(wsUpgrades, 1, `expected 1 pooled CDP WebSocket handshake, got ${wsUpgrades}`);
    assert.ok(receivedMethods.includes("Input.dispatchMouseEvent"), "click must dispatch real CDP mouse events");
    assert.ok(receivedMethods.includes("Input.insertText"), "type must dispatch real CDP Input.insertText");
    assert.ok(receivedMethods.includes("Input.dispatchKeyEvent"), "press/submit must dispatch real CDP key events");

    const cls = await handleBrowserCdp({action: "close", cdpPort: port, targetId: "tab-1"});
    assert.equal(cls.ok, true);
    assert.equal(closedTargetId, "tab-1");
  } finally {
    closeAllCdpConnections();
    for (const s of sockets) s.destroy();
    await new Promise(resolve => server.close(resolve));
  }
}

async function testFullAuditP0Regressions() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-p0-reg-"));
  try {
    // 1. safe-file-io: >4MB file checkpoint must NOT record existed=false (preventing permanent deletion on revert)
    const bigFile = path.join(tmpDir, "big.bin");
    fs.writeFileSync(bigFile, Buffer.alloc(4 * 1024 * 1024 + 64, 0x41));
    const cpRoot = path.join(tmpDir, "checkpoints");
    const bigCp = await captureFileCheckpoint(bigFile, {checkpointRoot: cpRoot});
    assert.equal(bigCp, null, "captureFileCheckpoint must return null for >4MB files instead of existed=false");
    // Also verify revertFileCheckpoint rejects legacy skippedTooLarge metadata without deleting the target file
    const legacyId = "cp-legacy-big";
    const legacySessionDir = path.join(cpRoot, "default");
    fs.mkdirSync(legacySessionDir, {recursive: true});
    fs.writeFileSync(path.join(legacySessionDir, `${legacyId}.meta.json`), JSON.stringify({
      id: legacyId,
      sessionId: "default",
      filePath: bigFile,
      existed: false,
      skippedTooLarge: true,
      ts: Date.now(),
    }));
    await assert.rejects(
      () => revertFileCheckpoint({checkpointId: legacyId, checkpointRoot: cpRoot, sessionId: "default"}),
      /4\s*MB|阻止破坏性回滚/,
      "revertFileCheckpoint must refuse skippedTooLarge checkpoints",
    );
    assert.equal(fs.existsSync(bigFile), true, "big file must NOT be deleted when checkpoint was skipped");

    // 2. safe-file-io: UTF-16BE odd-byte buffer must not crash with ERR_INVALID_ARG_VALUE
    const oddUtf16Be = Buffer.from([0xfe, 0xff, 0x00, 0x41, 0x00]); // BOM + 'A' + trailing odd byte
    const decoded = decodeTextBuffer(oddUtf16Be, "utf-16be");
    assert.equal(decoded.text, "A", "odd-byte UTF-16BE buffer must decode safely without throwing");

    // 3. ui-tree-diff: nodes without id/text must not silently collide into one map key
    const store = new AxBaselineStore();
    const rawTree = [
      {role: "button", text: "", bounds: [0, 0, 100, 40]},
      {role: "button", text: "", bounds: [0, 0, 100, 40]},
      {role: "button", text: "", bounds: [0, 50, 100, 90]},
    ];
    const first = store.diffOrFull("s1", rawTree, {appContext: "app", forceFull: true});
    assert.equal(first.mode, "full");
    assert.equal(first.nodes.length, 3);
    const updatedTree = [
      {role: "button", text: "", bounds: [0, 0, 100, 40]},
      {role: "button", text: "Clicked", bounds: [0, 0, 100, 40]},
      {role: "button", text: "", bounds: [0, 50, 100, 90]},
    ];
    const second = store.diffOrFull("s1", updatedTree, {appContext: "app"});
    assert.equal(second.mode, "diff", "changing second identical-key node must produce a diff");
    assert.ok(second.added.length + second.changed.length >= 1, "second identical-key node mutation must be detected");

    // 4. security-policy: HmacPolicyStore.read() fails closed without creating a key file
    const policyFile = path.join(tmpDir, "policy.json");
    const keyFile = path.join(tmpDir, "policy.key");
    fs.writeFileSync(policyFile, JSON.stringify({format: "solbraid-hmac-v1", payload: "{\"allow\":true}", hmac: "0".repeat(64)}));
    const policyStore = new HmacPolicyStore(policyFile, {keyPath: keyFile});
    const readRes = await policyStore.read();
    assert.equal(readRes.verified, false, "HmacPolicyStore.read() must fail closed when key is missing");
    assert.equal(readRes.tampered, true, "HmacPolicyStore.read() must flag tampered when key is missing");
    assert.equal(fs.existsSync(keyFile), false, "HmacPolicyStore.read() must NOT create key file as a side effect");

    // 5. security-policy: assertNoSecretInArgv must catch paired ["--token", "secret"] args
    assert.throws(
      () => assertNoSecretInArgv(["node", "script.mjs", "--token", "super-secret-value"]),
      /禁止|密钥|argv/,
      "assertNoSecretInArgv must reject paired --token <value>",
    );
    assert.doesNotThrow(() => assertNoSecretInArgv(["node", "script.mjs", "--port", "8080"]));

    // 6. PinnedTlsAgent: MUST abort handshake BEFORE sending HTTP request body on wrong fingerprint, and allow exact match
    let hasOpenssl = false;
    try { execFileSync("openssl", ["version"], {stdio: "pipe"}); hasOpenssl = true; } catch {}
    if (hasOpenssl) {
      const keyPath = path.join(tmpDir, "srv.key");
      const certPath = path.join(tmpDir, "srv.crt");
      execFileSync("openssl", [
        "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", keyPath, "-out", certPath, "-days", "1", "-subj", "/CN=127.0.0.1",
      ], {stdio: "pipe"});
      const keyPem = fs.readFileSync(keyPath);
      const certPem = fs.readFileSync(certPath);
      const actualFp = new crypto.X509Certificate(certPem).fingerprint256.replace(/:/g, "").toUpperCase();

      let serverSawRequest = 0;
      const tlsServer = https.createServer({key: keyPem, cert: certPem}, (req, res) => {
        serverSawRequest++;
        res.writeHead(200, {"content-type": "application/json"});
        res.end(JSON.stringify({ok: true}));
      });
      await new Promise(resolve => tlsServer.listen(0, "127.0.0.1", resolve));
      const tlsPort = tlsServer.address().port;
      const badAgent = new PinnedTlsAgent("0".repeat(64), {keepAlive: true});
      const goodAgent = new PinnedTlsAgent(actualFp, {keepAlive: true});
      try {
        await assert.rejects(
          () => new Promise((resolve, reject) => {
            const req = https.request({hostname: "127.0.0.1", port: tlsPort, path: "/secret", method: "POST", agent: badAgent}, resolve);
            req.on("error", reject);
            req.end(JSON.stringify({sensitive: true}));
          }),
          /指纹校验失败/,
          "PinnedTlsAgent must reject mismatched fingerprint",
        );
        assert.equal(serverSawRequest, 0, "server MUST NOT receive HTTP request when TLS fingerprint mismatches");

        const requestWithAgent = (agent, extraHeaders = {}) => new Promise((resolve, reject) => {
          const req = https.request({
            hostname: "127.0.0.1",
            port: tlsPort,
            path: "/ping",
            method: "GET",
            agent,
            headers: extraHeaders,
          }, res => {
            const chunks = [];
            res.on("data", c => chunks.push(c));
            res.on("end", () => resolve(JSON.parse(Buffer.concat(chunks).toString("utf8"))));
          });
          req.on("error", reject);
          req.end();
        });
        const okBody1 = await requestWithAgent(goodAgent, {connection: "close"});
        const okBody2 = await requestWithAgent(goodAgent, {connection: "close"});
        const okBody3 = await requestWithAgent(goodAgent);
        assert.equal(okBody1.ok, true);
        assert.equal(okBody2.ok, true);
        assert.equal(okBody3.ok, true);
        assert.equal(serverSawRequest, 3, "PinnedTlsAgent must pass fingerprint pinning across repeated fresh TLS connections");
      } finally {
        badAgent.destroy();
        goodAgent.destroy();
        await new Promise(resolve => tlsServer.close(resolve));
      }
    }

    // 7. solbraid-cli.mjs: delegate run --stdin accepts plain text; self-build --skip-tests forwards skipTests=true; delegate disable blocks job start
    const cliPath = path.join(ROOT, "runtime", "solbraid-cli.mjs");
    const runDir = path.join(tmpDir, "run");
    fs.mkdirSync(runDir, {recursive: true, mode: 0o700});
    const mockSock = path.join(runDir, "plugin-ctl.sock");
    const tokenFile = path.join(runDir, "plugin-ctl.token");
    fs.writeFileSync(tokenFile, "tok-p0-test\n", {mode: 0o600});
    const seenCalls = [];
    const ctlServer = net.createServer(socket => {
      let buf = "";
      socket.setEncoding("utf8");
      socket.on("data", chunk => {
        buf += chunk;
        let nl;
        while ((nl = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, nl).trim();
          buf = buf.slice(nl + 1);
          if (!line) continue;
          const req = JSON.parse(line);
          seenCalls.push(req);
          socket.write(JSON.stringify({id: req.id, ok: true, result: {echoAction: req.action}}) + "\n");
        }
      });
    });
    await new Promise(resolve => ctlServer.listen(mockSock, resolve));
    fs.chmodSync(mockSock, 0o600);
    try {
      const baseCliEnv = {
        ...process.env,
        HOME: tmpDir,
        SOLBRAID_PLUGIN_CTL_SOCKET: mockSock,
        SOLBRAID_PLUGIN_CTL_TOKEN_FILE: tokenFile,
      };
      delete baseCliEnv.SOLBRAID_DELEGATE_DISABLED;
      delete baseCliEnv.SOLBRAID_DELEGATE_TOKEN;
      delete baseCliEnv.SOLBRAID_REMOTE_SESSION;

      const runCliWithInput = (args, stdinText = null, extraEnv = {}) => new Promise((resolve, reject) => {
        const child = execFile(process.execPath, [cliPath, ...args], {
          env: {...baseCliEnv, ...extraEnv},
        }, (err, stdout, stderr) => {
          if (err) reject(Object.assign(err, {stdout, stderr}));
          else resolve({stdout, stderr});
        });
        if (stdinText !== null) {
          child.stdin.write(stdinText);
          child.stdin.end();
        }
      });

      await runCliWithInput(["delegate", "run", "--stdin"], "Plain text task with {braces} not JSON", {
        SOLBRAID_DELEGATE_TOKEN: "dtok-1",
      });
      const delCall = seenCalls.at(-1);
      assert.equal(delCall.action, "delegateRun");
      assert.equal(delCall.params.task, "Plain text task with {braces} not JSON");
      assert.equal(delCall.params.delegateToken, "dtok-1");

      await runCliWithInput(["self-build", "build", "--variant", "debug", "--skip-tests"]);
      const sbCall = seenCalls.at(-1);
      assert.equal(sbCall.action, "selfBuild");
      assert.equal(sbCall.params.skipTests, true, "--skip-tests must map to params.skipTests=true");

      await runCliWithInput(["job", "start", "--json", "{\"action\":\"delegateRun\",\"task\":\"via-job\"}"], null, {
        SOLBRAID_DELEGATE_TOKEN: "dtok-2",
      });
      const jobCall = seenCalls.at(-1);
      assert.equal(jobCall.action, "jobStart");
      assert.equal(jobCall.params.action, "delegateRun");
      assert.equal(jobCall.params.params.delegateToken, "dtok-2");
      assert.equal(jobCall.params.params.action, undefined, "outer action must be stripped from jobStart target params");

      await assert.rejects(
        () => runCliWithInput(["job", "start", "delegateRun", "--json", "{\"task\":\"blocked\"}"], null, {
          SOLBRAID_DELEGATE_DISABLED: "1",
        }),
        err => /禁用|未开启|disabled/i.test(String(err.stderr || err.stdout || err.message)),
        "SOLBRAID_DELEGATE_DISABLED=1 must block delegateRun even via job start",
      );

      // Cross-session read-only commands must work even with SOLBRAID_DELEGATE_DISABLED=1, and --mine maps to onlyCurrentSession
      await runCliWithInput(["delegate", "list"], null, {SOLBRAID_DELEGATE_DISABLED: "1"});
      const listAllCall = seenCalls.at(-1);
      assert.equal(listAllCall.action, "delegateList");
      assert.equal(listAllCall.params.onlyCurrentSession, undefined, "default delegate list must include all sessions");

      await runCliWithInput(["delegate", "list", "--mine", "--agent", "codex"], null, {
        SOLBRAID_DELEGATE_DISABLED: "1",
        SOLBRAID_DELEGATE_TOKEN: "dtok-mine",
      });
      const listMineCall = seenCalls.at(-1);
      assert.equal(listMineCall.action, "delegateList");
      assert.equal(listMineCall.params.onlyCurrentSession, true, "--mine must set onlyCurrentSession=true");
      assert.equal(listMineCall.params.agent, "codex");

      await runCliWithInput(["call", "delegateStatus", "--json", "{\"jobId\":\"del-cross\"}"], null, {
        SOLBRAID_DELEGATE_DISABLED: "1",
      });
      assert.equal(seenCalls.at(-1).action, "delegateStatus");

      // Source contracts: no cross-session read blocking in agent-hub, disk persistence & cross-agent sync in claude-host
      const hubSrc = fs.readFileSync(path.join(ROOT, "runtime", "agent-hub.mjs"), "utf8");
      assert.ok(!hubSrc.includes("无权访问其他会话"), "agent-hub must allow cross-session delegation reads");
      assert.ok(!hubSrc.includes("无权操作其他会话"), "agent-hub must not block cross-session delegation lookups");
      assert.ok(hubSrc.includes('action === "delegateRecord"'), "agent-hub must support delegateRecord for cross-agent sync");
      assert.ok(hubSrc.includes("delegation-jobs.json"), "agent-hub must persist delegation jobs across restarts");

      const claudeSrc = fs.readFileSync(path.join(ROOT, "runtime", "claude-host.mjs"), "utf8");
      assert.ok(claudeSrc.includes("const claudeDelegationJobs = new Map()"), "claude-host must share delegation jobs across Claude sessions");
      assert.ok(claudeSrc.includes('callHostControl("delegateRecord"'), "claude-host must sync jobs to agent-hub");
      assert.ok(claudeSrc.includes('callHostControl("delegateStatus"'), "claude-host must read hub jobs on delegateStatus");
      assert.ok(claudeSrc.includes('callHostControl("delegateWait"'), "claude-host must wait on hub jobs on delegateWait");
      assert.ok(claudeSrc.includes('callHostControl("delegateList"'), "claude-host must merge hub jobs on delegateList");
    } finally {
      await new Promise(resolve => ctlServer.close(resolve));
    }
  } finally {
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

async function testLargeSessionForkAndCrossSessionLinks() {
  // 1. Session link parsing, extraction & traversal defense
  const agyLink = buildSessionLink("antigravity", "683d13a7-04f6-4b05-ae95-921d661e9c46");
  assert.equal(agyLink, "solbraid://session/antigravity/683d13a7-04f6-4b05-ae95-921d661e9c46");
  assert.deepEqual(parseSessionRef(`(${agyLink})。`), {
    engine: "antigravity",
    sessionId: "683d13a7-04f6-4b05-ae95-921d661e9c46",
    sessionLink: agyLink,
    shortLink: "sb://s/agy/683d13a7",
  });
  assert.deepEqual(parseSessionRef("sb://s/agy/683d13a7"), {
    engine: "antigravity",
    sessionId: "683d13a7",
    sessionLink: "solbraid://session/antigravity/683d13a7",
    shortLink: "sb://s/agy/683d13a7",
  });
  assert.equal(parseSessionRef("solbraid://session/antigravity/../secret"), null);
  assert.equal(parseSessionRef("sb://s/agy/../secret"), null);
  const extracted = extractSessionLinks(`参考 ${agyLink} 与 sb://s/cx/codex-abc-123！`);
  assert.equal(extracted.length, 2);
  assert.equal(extracted[1].engine, "codex");
  assert.equal(extracted[1].sessionId, "codex-abc-123");

  // 2. Cross-engine list/read (Antigravity JSON + Codex JSONL + Claude JSONL) + real spawned agent-hub >10MB fork & chunked load
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-fork-link-"));
  try {
    const agyDir = path.join(tmpHome, ".galiais", "agent-sessions", "antigravity");
    const codexDir = path.join(tmpHome, ".codex", "sessions", "2026", "12", "08");
    const claudeDir = path.join(tmpHome, ".claude", "projects", "demo");
    fs.mkdirSync(agyDir, {recursive: true});
    fs.mkdirSync(codexDir, {recursive: true});
    fs.mkdirSync(claudeDir, {recursive: true});

    // Build a >10 MB Antigravity session (exceeds MAXIMUM_FRAME = 8 MiB - 1024)
    const bigSessionId = "11111111-2222-3333-4444-555555555555";
    const bigBlob = "X".repeat(120 * 1024);
    const bigMessages = [
      {id: "u1", role: "user", text: "第一条用户消息：排查构建问题", ts: 1000},
      {id: "a1", role: "agent", text: "第一条助手回复：已完成初步分析", ts: 1001},
    ];
    for (let i = 0; i < 90; i++) {
      bigMessages.push({id: `t-${i}`, role: "tool", kind: "read", name: `read_${i}`, result: bigBlob, status: "completed", ts: 1100 + i});
    }
    bigMessages.push({id: "err-1", role: "notice", text: "Error 400: simulated error notice", error: true, ts: 1999});
    bigMessages.push({id: "u2", role: "user", text: "最终结论是什么？关键词 ALPHA_MARKER", ts: 2000});
    bigMessages.push({id: "a2", role: "agent", text: "最终结论：已定位根因并修复 BETA_MARKER", ts: 2001});
    const bigSessionPath = path.join(agyDir, `${bigSessionId}.json`);
    fs.writeFileSync(bigSessionPath, JSON.stringify({
      agentId: "antigravity",
      driverName: "Antigravity",
      id: bigSessionId,
      remoteSessionId: null,
      title: null,
      preview: "最终结论：已定位根因",
      cwd: tmpHome,
      updatedAt: Date.now(),
      model: "gemini-4-neon",
      mode: "default",
      messages: bigMessages,
      firstPromptPreview: "第一条用户消息：排查构建问题",
      archived: false,
    }));
    assert.ok(fs.statSync(bigSessionPath).size > 10 * 1024 * 1024, "test session must exceed 10MB");

    // Codex JSONL with system wrappers that must be filtered out
    const codexId = "01a253b3-2eef-7d83-83ec-d2139b1e4e0a";
    fs.writeFileSync(path.join(codexDir, `rollout-2026-12-08T03-29-41-${codexId}.jsonl`), [
      JSON.stringify({type: "session_meta", payload: {id: codexId, cwd: tmpHome}}),
      JSON.stringify({type: "response_item", payload: {type: "message", role: "user", content: [{type: "input_text", text: "<environment_context><cwd>/tmp</cwd></environment_context>"}]}}),
      JSON.stringify({type: "response_item", payload: {type: "message", role: "user", content: [{type: "input_text", text: "请审计 Codex 耗电问题"}]}}),
      JSON.stringify({type: "response_item", payload: {type: "reasoning", summary: [{text: "内部思考摘要"}]}}),
      JSON.stringify({type: "response_item", payload: {type: "message", role: "assistant", content: [{type: "output_text", text: "Codex 审计完成：发现 3 个 P0 问题"}]}}),
    ].join("\n") + "\n");

    // Claude JSONL
    const claudeId = "claude-sess-777";
    fs.writeFileSync(path.join(claudeDir, `${claudeId}.jsonl`), [
      JSON.stringify({summary: "Claude 架构评审", cwd: tmpHome}),
      JSON.stringify({type: "user", isMeta: true, message: {role: "user", content: "meta hidden"}}),
      JSON.stringify({type: "user", message: {role: "user", content: [{type: "text", text: "帮我检查架构边界"}]}}),
      JSON.stringify({type: "assistant", message: {role: "assistant", content: [{type: "tool_use", name: "Bash", input: {cmd: "ls"}}, {type: "text", text: "架构边界清晰无泄漏"}]}}),
    ].join("\n") + "\n");

    // Direct cross-engine list & read verification
    const listed = await listCrossEngineSessions({home: tmpHome, limit: 20});
    assert.equal(listed.ok, true);
    assert.equal(listed.sessions.length, 3);
    const agyRow = listed.sessions.find(s => s.sessionId === bigSessionId);
    assert.equal(agyRow.title, "第一条用户消息：排查构建问题", "tail metadata scan must recover firstPromptPreview on >10MB JSON");

    const codexRead = await readCrossEngineSession({home: tmpHome, ref: `solbraid://session/codex/${codexId}`});
    const agyShortRead = await readCrossEngineSession({home: tmpHome, ref: "sb://s/agy/11111111"});
    assert.equal(agyShortRead.ok, true, "short prefix link must resolve full UUID session");
    assert.equal(agyShortRead.sessionId, bigSessionId);
    assert.equal(agyShortRead.shortLink, "sb://s/agy/11111111");
    assert.ok(agyShortRead.messages.some(m => m.role === "error" && m.text.includes("simulated error notice")), "error notice must be preserved in session read");
    assert.equal(codexRead.ok, true);
    assert.equal(codexRead.totalMessages, 2, "Codex system wrappers must be filtered out");
    assert.equal(codexRead.messages[0].text, "请审计 Codex 耗电问题");
    const codexWithThoughts = await readCrossEngineSession({home: tmpHome, ref: `solbraid://session/codex/${codexId}`, includeThoughts: true});
    assert.equal(codexWithThoughts.totalMessages, 3);

    const claudeRead = await readCrossEngineSession({home: tmpHome, ref: `solbraid://session/claude/${claudeId}`, includeTools: true});
    assert.equal(claudeRead.ok, true);
    assert.equal(claudeRead.title, "Claude 架构评审");
    assert.ok(claudeRead.messages.some(m => m.role === "tool"));
    assert.ok(claudeRead.transcript.includes("架构边界清晰无泄漏"));

    // Spawn real agent-hub.mjs and verify >10MB sessions/fork + unpaginated sessions/load + solbraid session CLI under SOLBRAID_DELEGATE_DISABLED=1
    const hubProc = spawn(process.execPath, [path.join(ROOT, "runtime", "agent-hub.mjs")], {
      env: {...process.env, HOME: tmpHome},
      stdio: ["pipe", "pipe", "pipe"],
    });
    const pending = new Map();
    let rpcSeq = 1;
    let outBuf = "";
    let hubStderr = "";
    hubProc.stderr.setEncoding("utf8");
    hubProc.stderr.on("data", d => { hubStderr += d; });
    hubProc.stdout.setEncoding("utf8");
    hubProc.stdout.on("data", chunk => {
      outBuf += chunk;
      let nl;
      while ((nl = outBuf.indexOf("\n")) >= 0) {
        const line = outBuf.slice(0, nl).trim();
        outBuf = outBuf.slice(nl + 1);
        if (!line) continue;
        let msg;
        try { msg = JSON.parse(line); } catch { continue; }
        if (msg.id != null && pending.has(msg.id)) {
          const {resolve, reject} = pending.get(msg.id);
          pending.delete(msg.id);
          if (msg.error) reject(new Error(msg.error.message || JSON.stringify(msg.error)));
          else resolve({result: msg.result, rawBytes: Buffer.byteLength(line, "utf8")});
        }
      }
    });
    const hubCall = (method, params = {}) => new Promise((resolve, reject) => {
      const id = rpcSeq++;
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(new Error(`hubCall ${method} timed out (stderr=${hubStderr.slice(-300)})`));
      }, 25000);
      pending.set(id, {
        resolve: v => { clearTimeout(timer); resolve(v); },
        reject: e => { clearTimeout(timer); reject(e); },
      });
      hubProc.stdin.write(JSON.stringify({jsonrpc: "2.0", id, method, params}) + "\n");
    });

    try {
      await hubCall("initialize", {home: tmpHome});

      // Fork the >10MB session — MUST NOT trigger "Agent Hub transport output limit exceeded"!
      const forkResp = await hubCall("sessions/fork", {agentId: "antigravity", sessionId: bigSessionId});
      assert.ok(forkResp.rawBytes < 64 * 1024, `sessions/fork frame must stay lightweight (<64KB), got ${forkResp.rawBytes}`);
      assert.equal(forkResp.result.session.messages, undefined, "sessions/fork must omit messages array");
      assert.equal(forkResp.result.session.messageCount, bigMessages.length);
      assert.equal(forkResp.result.session.title, "第一条用户消息：排查构建问题（分支）", "forked Antigravity session must preserve clean branch title");
      assert.equal(forkResp.result.session.parentSessionId, bigSessionId, "forked session must persist parentSessionId");
      assert.equal(forkResp.result.session.parentKind, "fork", "forked session must persist parentKind=fork");
      const forkedId = forkResp.result.session.id;
      const forkedLink = forkResp.result.session.sessionLink;
      assert.equal(forkedLink, buildSessionLink("antigravity", forkedId));
      assert.ok(fs.existsSync(path.join(agyDir, `${forkedId}.json`)), "forked session file must be persisted on disk");

      // Corrupt nativeTitle on a disk session must be sanitized in sessions/list (no internal bridge prefix / U+FFFD mojibake)
      const dirtyId = "22222222-3333-4444-5555-666666666666";
      fs.writeFileSync(path.join(agyDir, `${dirtyId}.json`), JSON.stringify({
        agentId: "antigravity",
        id: dirtyId,
        title: null,
        nativeTitle: "[以下为此会话此前的对话上下文，请自然承接继续回答，勿\uFFFD...",
        firstPromptPreview: "干净的原始首条标题",
        preview: "",
        cwd: tmpHome,
        updatedAt: Date.now(),
        messages: [],
        archived: false,
      }));
      const hubList = await hubCall("sessions/list", {agentId: "antigravity"});
      const forkedListed = hubList.result.sessions.find(s => s.id === forkedId);
      assert.equal(forkedListed.title, "第一条用户消息：排查构建问题（分支）");
      assert.equal(forkedListed.parentSessionId, bigSessionId);
      assert.equal(forkedListed.parentKind, "fork");
      const dirtyListed = hubList.result.sessions.find(s => s.id === dirtyId);
      assert.equal(dirtyListed.title, "干净的原始首条标题", "corrupted bridge/U+FFFD nativeTitle must be rejected");

      // Unpaginated sessions/load on >10MB session MUST transparently chunk via historyResponse (no transport limit crash!)
      const loadFirst = await hubCall("sessions/load", {agentId: "antigravity", sessionId: forkedId});
      assert.ok(loadFirst.result.transfer, "unpaginated >10MB sessions/load must return chunked transfer envelope");
      assert.ok(loadFirst.rawBytes < 2 * 1024 * 1024, "chunked load frame must stay well below 8MB MAXIMUM_FRAME");

      // Read the forked >10MB session via real solbraid CLI even when SOLBRAID_DELEGATE_DISABLED=1
      const cliPath = path.join(ROOT, "runtime", "solbraid-cli.mjs");
      const cliEnv = {
        ...process.env,
        HOME: tmpHome,
        SOLBRAID_PLUGIN_CTL_SOCKET: path.join(tmpHome, ".galiais", "run", "plugin-ctl.sock"),
        SOLBRAID_PLUGIN_CTL_TOKEN_FILE: path.join(tmpHome, ".galiais", "run", "plugin-ctl.token"),
        SOLBRAID_DELEGATE_DISABLED: "1",
      };
      const {stdout: listOut} = await execFileAsync(process.execPath, [cliPath, "session", "list", "--raw"], {env: cliEnv});
      const listJson = JSON.parse(listOut);
      assert.equal(listJson.ok, true);
      assert.ok(listJson.sessions.some(s => s.sessionLink === forkedLink), "solbraid session list must expose forked sessionLink");

      const {stdout: readOut} = await execFileAsync(
        process.execPath,
        [cliPath, "session", "read", forkedLink, "--tail", "2", "--query", "MARKER", "--raw"],
        {env: cliEnv},
      );
      const readJson = JSON.parse(readOut);
      assert.equal(readJson.ok, true);
      assert.equal(readJson.sessionLink, forkedLink);
      assert.equal(readJson.returnedCount, 2);
      assert.ok(readJson.transcript.includes("BETA_MARKER"));
    } finally {
      hubProc.kill("SIGTERM");
      await new Promise(r => setTimeout(r, 150));
      if (!hubProc.killed) try { hubProc.kill("SIGKILL"); } catch {}
    }
  } finally {
    fs.rmSync(tmpHome, {recursive: true, force: true});
  }
}

async function main() {
  testPackagingAndShellWrappers();
  await testUnifiedControlBusCliAndInProcessHandlers();
  await testSixSystemWideRefactorings();
  await testNodeBrowserCdpPoolAndRichActions();
  await testFullAuditP0Regressions();
  await testLargeSessionForkAndCrossSessionLinks();
  console.log("NATIVE_CTL_TESTS_PASSED");
}

main().catch(err => {
  console.error("NATIVE_CTL_TESTS_FAILED:", err);
  process.exit(1);
});
