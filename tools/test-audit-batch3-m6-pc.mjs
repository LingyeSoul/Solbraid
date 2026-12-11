import assert from "node:assert/strict";
import {createHmac, randomUUID} from "node:crypto";
import {once} from "node:events";
import fs from "node:fs/promises";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import {WriteStream} from "node:fs";
import {createPcAgentApp} from "../pc-agent/solbraid-pc-agent.mjs";
import {createUsbPhoneWatcher} from "../pc-agent/usb-watcher.mjs";
import {handleFilesAction} from "../pc-agent/backends/common.mjs";
import {processAction} from "../pc-agent/backends/linux.mjs";
import {createComputerUseHub, signPcRequest} from "../runtime/computer-use-hub.mjs";
import {mergeSegments, downloadFileResumable} from "../runtime/resumable-download.mjs";
import {installToolchain, useToolchainVersion} from "../runtime/toolchain-hub.mjs";
import {fetchAvailableVersions} from "../runtime/toolchain-versions.mjs";

async function temp(t) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "m6-audit-"));
  t.after(() => fs.rm(home, {recursive: true, force: true}));
  return home;
}

async function listen(t, server) {
  const sockets = new Set();
  server.on("connection", socket => {
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => new Promise(resolve => {
    server.close(resolve);
    for (const socket of sockets) socket.destroy();
  }));
  return server.address().port;
}

const token = "local-test-pairing-token";
const pairId = "m6-test-pc";
async function agent(t, processAction) {
  const configDir = await temp(t);
  const instance = createPcAgentApp({configDir, token, pairId, backend: {processAction}, ephemeralConfig: true, port: 0});
  const {port} = await instance.start();
  t.after(() => instance.stop());
  return "http://127.0.0.1:" + port;
}

async function rpc(url, method, params = {}, extra = {}) {
  const body = JSON.stringify({method, params, ...extra});
  return (await fetch(url + "/rpc", {method: "POST", headers: signPcRequest(token, body), body})).json();
}

test("release without a trusted digest stops before extraction", async t => {
  const home = await temp(t);
  const env = {...process.env, HOME: home};
  const port = await listen(t, http.createServer((_req, res) => res.end("fixture archive")));
  await fetchAvailableVersions({home, id: "rust", refresh: true, env});
  const cache = path.join(home, ".galiais/toolchains/version-cache");
  const template = JSON.parse(await fs.readFile(path.join(cache, "rust.json")));
  for (const id of ["bun", "wasi-sdk"]) {
    const filename = id === "bun" ? "bun.zip" : "wasi.tar.gz";
    const versions = [{version: "1.2.3", channel: "stable", filename, url: "http://127.0.0.1:" + port + "/" + filename}];
    await fs.writeFile(path.join(cache, id + ".json"), JSON.stringify({...template, versions}));
    const phases = [];
    await assert.rejects(installToolchain({home, id, version: "1.2.3", baseEnv: env, onProgress: e => phases.push(e.phase)}), /缺少官方 SHA-256/);
    assert.ok(phases.includes("verify"));
    assert.ok(!phases.includes("extract"));
  }
});

test("signed USB write with a lost response is never executed twice", async t => {
  let count = 0;
  const url = await agent(t, async () => ({count: ++count}));
  const home = await temp(t);
  let legacy = false;
  let sent;
  const proxy = http.createServer(async (req, res) => {
    if (req.url === "/usb-hello") {
      res.end(JSON.stringify({magic: "SOLBRAID_USB_V1", ok: true, pairId, port: proxy.address().port}));
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = Buffer.concat(chunks).toString();
    const request = JSON.parse(body);
    const response = await fetch(url + "/rpc", {method: "POST", headers: signProxyHeaders(req.headers), body});
    const envelope = await response.json();
    if (request.method === "pc/process") {
      sent = request;
      res.destroy();
      return;
    }
    if (legacy) {
      const result = JSON.parse(envelope.payload);
      delete result.data.opIdInstance;
      envelope.payload = JSON.stringify(result);
      envelope.signature = createHmac("sha256", token).update("response." + req.headers["x-solbraid-nonce"] + ".200." + envelope.payload).digest("hex");
    }
    res.end(JSON.stringify(envelope));
  });
  function signProxyHeaders(headers) {
    return Object.fromEntries(Object.entries(headers).filter(([key]) => key.startsWith("x-solbraid-")));
  }
  const usb = await listen(t, proxy);
  const hub = createComputerUseHub({home});
  await hub.execute("hosts", {action: "add", id: "pc", transport: "lan", address: "127.0.0.1", port: Number(new URL(url).port), token, pairId});
  const discover = async () => assert.deepEqual((await hub.execute("hosts", {action: "discover_usb", ports: [usb]})).matchedHostIds, ["pc"]);
  const launch = () => hub.execute("process", {hostId: "pc", action: "launch", target: "fixture"});
  await discover();
  assert.equal((await launch()).count, 1);
  assert.ok(sent.opId);
  const {opId, instanceId} = sent;
  assert.equal((await rpc(url, sent.method, sent.params, {opId, instanceId})).data.count, 1);
  assert.equal((await rpc(url, "agent/operationResult", {}, {opId: randomUUID(), instanceId})).ok, false);
  assert.equal(count, 1);
  legacy = true;
  await discover();
  await assert.rejects(launch(), /执行结果未知/);
  assert.equal(count, 2);
});

test("failed, cancelled and successful chunk uploads preserve atomic replacement", async t => {
  const dir = await temp(t);
  const target = path.join(dir, "target");
  await fs.writeFile(target, "old");
  const chunk = p => handleFilesAction({path: target, action: "write_chunk_atomic", transferId: "transfer", totalSize: 2, ...p});
  const first = () => chunk({truncate: true, offset: 0, base64: "YQ=="});
  for (const failure of [{offset: 4}, {offset: 1, eof: true, base64: "Yg==", sha256: "00"}]) {
    await first();
    assert.equal(await fs.readFile(target, "utf8"), "old");
    await assert.rejects(chunk(failure));
    assert.deepEqual(await fs.readdir(dir), ["target"]);
    assert.equal(await fs.readFile(target, "utf8"), "old");
  }
  await first();
  await chunk({cancel: true});
  assert.deepEqual(await fs.readdir(dir), ["target"]);
  await first();
  assert.equal((await chunk({offset: 1, eof: true, base64: "Yg=="})).bytes, 1);
  assert.equal(await fs.readFile(target, "utf8"), "ab");
});

test("Linux launch ENOENT returns an RPC error and the agent stays available", async t => {
  const url = await agent(t, processAction);
  assert.match((await rpc(url, "pc/process", {action: "launch", target: "/missing/" + randomUUID()})).error, /ENOENT/);
  assert.equal((await rpc(url, "agent/ping")).ok, true);
});

test("failed activation restores previous link and profile", async t => {
  const home = await temp(t);
  const root = path.join(home, ".galiais/toolchains/go");
  const profile = path.join(home, ".galiais/env/toolchain-profile.sh");
  for (const version of ["1.2.3", "1.2.4"]) {
    const bin = path.join(root, "versions", version, "bin");
    await fs.mkdir(bin, {recursive: true});
    await fs.writeFile(path.join(bin, "go"), "#!/bin/sh\necho 'go version go" + version + " linux/amd64'\n", {mode: 0o755});
  }
  await fs.symlink("versions/1.2.3", path.join(root, "current"));
  await fs.mkdir(path.dirname(profile));
  await fs.writeFile(profile, "previous profile\n");
  const rename = fs.rename;
  let injected = false;
  t.mock.method(fs, "rename", async (from, to) => {
    await rename(from, to);
    if (to === profile && !injected) {
      injected = true;
      assert.equal(await fs.readlink(path.join(root, "current")), "versions/1.2.4");
      throw new Error("post-activation fault");
    }
  });
  await assert.rejects(useToolchainVersion({home, id: "go", version: "1.2.4"}), /post-activation fault/);
  assert.equal(await fs.readlink(path.join(root, "current")), "versions/1.2.3");
  assert.equal(await fs.readFile(profile, "utf8"), "previous profile\n");
});

test("segment merge rejects write errors", async t => {
  const dir = await temp(t);
  const segFile = path.join(dir, "segment");
  await fs.writeFile(segFile, Buffer.alloc(65536));
  const dest = path.join(dir, "merged.tmp");
  let output;
  t.mock.method(WriteStream.prototype, "_write", function (_chunk, _encoding, callback) {
    output = this;
    process.nextTick(callback, Object.assign(new Error("disk full"), {code: "ENOSPC"}));
  });
  await assert.rejects(mergeSegments([{segFile}], dest), {code: "ENOSPC"});
  assert.equal(output.closed, true);
});

test("abort interrupts a stalled fetch body without curl", {timeout: 6000}, async t => {
  const cacheDir = await temp(t);
  const controller = new AbortController();
  const port = await listen(t, http.createServer((_req, res) => res.write("partial")));
  const file = {name: "cli", algorithm: "sha256", digest: "0".repeat(64)};
  await assert.rejects(downloadFileResumable({file, cacheDir, urls: ["http://127.0.0.1:" + port], signal: controller.signal,
    checkCancelled() {}, onProgress(bytes) { if (bytes) controller.abort(); }}), {name: "AbortError"});
  assert.ok(!(await fs.readdir(cacheDir)).some(name => name.endsWith(".ready")));
});

test("BOM configuration survives startup, malformed files are preserved, installer supports PS 5.1", async t => {
  const configDir = await temp(t);
  const file = path.join(configDir, "config.json");
  await fs.writeFile(file, "\ufeff" + JSON.stringify({token, pairId}));
  const app = createPcAgentApp({configDir});
  assert.equal(app.config.token, token);
  assert.equal(app.config.pairId, pairId);
  for (const invalid of ["{", "null", "[]"]) {
    await fs.writeFile(file, invalid);
    assert.throws(() => createPcAgentApp({configDir}), /配置/);
    assert.equal(await fs.readFile(file, "utf8"), invalid);
  }
  const script = await fs.readFile(new URL("../pc-agent/install-windows.ps1", import.meta.url), "utf8");
  assert.doesNotMatch(script, /-AsHashtable/i);
  assert.match(script, /ConvertFrom-Json .*?-ErrorAction Stop/);
  assert.match(script, /PSObject\.Properties/);
  assert.match(script, /UTF8Encoding\(\$false\)/);
  assert.match(script, /\[IO\.File\]::Replace\(\$tmp, \$cfgPath/i);
});

for (const scenario of ["owned", "preexisting", "stop during probe", "stop during mapping"]) {
  test("USB watcher " + scenario, {timeout: 8000}, async t => {
    const spec = "tcp:45678";
    const frame = value => Buffer.byteLength(value).toString(16).padStart(4, "0") + value;
    let mapped = scenario === "preexisting";
    const requests = [];
    let resume;
    let reached;
    const pending = new Promise(resolve => { reached = resolve; });
    const detected = [];
    const adb = net.createServer(socket => {
      let buffer = "";
      socket.on("data", data => {
        buffer += data;
        while (buffer.length >= 4) {
          const size = parseInt(buffer.slice(0, 4), 16);
          if (buffer.length < 4 + size) break;
          const cmd = buffer.slice(4, 4 + size);
          buffer = buffer.slice(4 + size);
          requests.push(cmd);
          if (cmd === "host:track-devices") socket.write("OKAY" + frame("fixture\tdevice\n"));
          else if (cmd === "host:transport:fixture") socket.write("OKAY");
          else if (cmd.includes("getprop") && scenario === "stop during probe") {
            resume = () => socket.end("OKAYfixture");
            reached();
          } else if (cmd.startsWith("shell:")) socket.end("OKAY" + (cmd.includes("pm path") ? "package:fixture" : "1"));
          else if (cmd === "reverse:list-forward") socket.end("OKAY" + frame(mapped ? "usb " + spec + " " + spec + "\n" : ""));
          else if (cmd === "reverse:forward:norebind:" + spec + ";" + spec) {
            mapped = true;
            if (scenario === "stop during mapping") {
              resume = () => socket.end("OKAYOKAY");
              reached();
            } else socket.end("OKAYOKAY");
          } else if (cmd === "reverse:killforward:" + spec) {
            mapped = false;
            socket.end("OKAYOKAY");
          } else assert.fail("Unexpected ADB command " + cmd);
        }
      });
    });
    const adbPort = await listen(t, adb);
    const watcher = createUsbPhoneWatcher({port: 45678, adbPort, onDetected(device) { detected.push(device); reached(); }});
    watcher.start();
    await pending;
    const stopping = watcher.stop();
    resume?.();
    await stopping;
    assert.deepEqual(watcher.snapshot(), []);
    assert.equal(mapped, scenario === "preexisting");
    assert.equal(requests.filter(cmd => cmd.startsWith("reverse:killforward")).length, Number(["owned", "stop during mapping"].includes(scenario)));
    if (scenario.startsWith("stop during")) {
      assert.equal(detected.length, 0);
      assert.ok(!requests.some(cmd => cmd.includes("am broadcast")));
      if (scenario === "stop during probe") assert.ok(!requests.some(cmd => cmd.startsWith("reverse:")));
    }
  });
}

test("Atom fallback resolves official checksums even with an archive mirror configured", async t => {
  const home = await temp(t);
  const curl = path.join(home, "curl");
  const requests = path.join(home, "requests");
  await fs.writeFile(curl, [
    "#!" + process.execPath,
    "const fs = require('node:fs');",
    "const url = process.argv.at(-1);",
    "fs.appendFileSync(process.env.TEST_REQUESTS, url + '\\n');",
    "if (url.startsWith('https://api.github.com/')) process.exit(22);",
    "if (url === 'https://github.com/oven-sh/bun/releases.atom') console.log('<link href=\"https://github.com/oven-sh/bun/releases/tag/bun-v1.2.3\"/>');",
    "else if (url === 'https://github.com/WebAssembly/wasi-sdk/releases.atom') console.log('<link href=\"https://github.com/WebAssembly/wasi-sdk/releases/tag/wasi-sdk-30\"/>');",
    "else process.exit(22);",
  ].join("\n"), {mode: 0o755});
  const options = {home, refresh: true, env: {...process.env, PATH: home + ":" + process.env.PATH, TEST_REQUESTS: requests},
    dlNet: {githubMirrorPrefix: "https://mirror.invalid"}};
  const [bun] = (await fetchAvailableVersions({...options, id: "bun"})).versions;
  assert.equal(bun.shasumsUrl, "https://github.com/oven-sh/bun/releases/download/bun-v1.2.3/SHASUMS256.txt");
  const [wasi] = (await fetchAvailableVersions({...options, id: "wasi-sdk"})).versions;
  assert.equal(wasi.digestApiUrl, "https://api.github.com/repos/WebAssembly/wasi-sdk/releases/tags/wasi-sdk-30");
  assert.doesNotMatch(await fs.readFile(requests, "utf8"), /mirror\.invalid/);
});
