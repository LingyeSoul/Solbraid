import assert from "node:assert/strict";
import {createHash, createHmac, randomUUID} from "node:crypto";
import {execFileSync, spawn, spawnSync} from "node:child_process";
import {once} from "node:events";
import fs from "node:fs/promises";
import https from "node:https";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {test} from "node:test";
import {createPcAgentApp} from "../pc-agent/solbraid-pc-agent.mjs";
import {fileActionPolicy, normalizeFileAction} from "../pc-agent/backends/common.mjs";
import {installGoToolchain} from "../runtime/computer-use-builder.mjs";
import {officialWebService, parseRemoteQrPayload} from "../runtime/remote-desktop-discovery.mjs";

const cli = fileURLToPath(new URL("../pc-agent/solbraid-pc-agent.mjs", import.meta.url));

async function tempDir(t) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-m6-"));
  t.after(() => fs.rm(dir, {recursive: true, force: true}));
  return dir;
}

async function filesRpc(port, token, params) {
  const body = JSON.stringify({method: "pc/files", params});
  const hash = createHash("sha256").update(body).digest("hex");
  const nonce = randomUUID();
  const ts = Date.now().toString();
  const signature = createHmac("sha256", token).update([ts, nonce, hash].join(".")).digest("hex");
  const response = await fetch("http://127.0.0.1:" + port + "/rpc", {
    method: "POST", body, headers: {
      "x-solbraid-timestamp": ts, "x-solbraid-nonce": nonce, "x-solbraid-signature": signature,
    },
  });
  await response.text();
  return response.status;
}

test("P0-5 file authorization and execution share a closed action set", async t => {
  const dir = await tempDir(t);
  for (const [tier, actions] of Object.entries({
    observe: ["list", "stat", "read", "read_base64", "read_chunk", "search"],
    operate: ["write", "write_base64", "write_chunk"], admin: ["delete", " RM ", "Remove"],
  })) {
    for (const action of actions) {
      assert.deepEqual(fileActionPolicy(normalizeFileAction(action)), {tier, highRisk: tier === "admin"});
    }
  }
  const target = path.join(dir, "document");
  await fs.writeFile(target, "fixture");
  for (const permissionLevel of ["observe", "operate", "admin"]) {
    const app = createPcAgentApp({configDir: dir, ephemeralConfig: true, permissionLevel, port: 0});
    const {port, config} = await app.start();
    try {
      const request = params => filesRpc(port, config.token, {path: target, ...params});
      assert.equal(await request({action: "unknown"}), 400);
      assert.equal(await request({action: " RM "}), 403);
      assert.equal(await fs.readFile(target, "utf8"), "fixture");
      assert.equal(await request({action: " Remove ", confirmHighRisk: true}), permissionLevel === "admin" ? 200 : 403);
    } finally { await app.stop(); }
  }
  await assert.rejects(fs.stat(target), {code: "ENOENT"});
});

test("P0-6 reuse a non-active managed Go without replacing existing versions", async t => {
  const home = await tempDir(t);
  const family = path.join(home, ".galiais/toolchains/go");
  for (const version of ["1.21.0", "1.22.0"]) {
    const bin = path.join(family, "versions", version, "bin");
    await fs.mkdir(bin, {recursive: true});
    await fs.writeFile(path.join(bin, "go"), "#!/bin/sh\necho 'go version go" + version + " linux/arm64'\n", {mode: 0o755});
  }
  const oldPath = process.env.PATH;
  process.env.PATH = home;
  try {
    const result = await installGoToolchain({home});
    assert.equal(result.alreadyInstalled, true);
    assert.equal(result.goBin, path.join(family, "versions/1.22.0/bin/go"));
  } finally { process.env.PATH = oldPath; }
  assert.deepEqual((await fs.readdir(path.join(family, "versions"))).sort(), ["1.21.0", "1.22.0"]);
  await assert.rejects(fs.stat(path.join(family, "current")), {code: "ENOENT"});
});

test("P0-8 QR trust checks origin, authority and service route", () => {
  for (const [service, url] of [
    ["claude", "https://claude.ai/code/cse_fixture123"], ["codex", "HTTPS://CHATGPT.COM:443/codex/tasks"],
    ["antigravity", "https://antigravity.google.com/?instance=desktop"],
  ]) {
    assert.equal(officialWebService(url), service);
    assert.equal(parseRemoteQrPayload(url).engine, service);
  }
  assert.equal(parseRemoteQrPayload("https://CLAUDE.AI:443/code/cse_fixture123").endpoint.sessionId, "cse_fixture123");
  for (const url of [
    "https://antigravity.google.com.other.example/", "https://else.example/?x=chatgpt.com/codex",
    "https://else.example/?session=cse_fixture123", "https://claude.ai@else.example/code",
    "https://@chatgpt.com/codex", "https://someone@claude.ai/code", "http://claude.ai/code",
    "https://antigravity.google.com/unlisted", "https://chatgpt.com:8080/codex", "https://chatgpt.com/codextra", "https://claude.ai/code/../login",
  ]) {
    assert.equal(officialWebService(url), null);
    assert.throws(() => parseRemoteQrPayload(url));
  }
});

test("P0-9 reject partial or invalid TLS and report the bound protocol", async t => {
  const configDir = await tempDir(t);
  const certFile = path.join(configDir, "cert.pem"), keyFile = path.join(configDir, "key.pem");
  const options = {configDir, ephemeralConfig: true, tls: true, port: 0};
  for (const partial of [{}, {certFile}, {keyFile}, {certFile, keyFile}]) {
    assert.throws(() => createPcAgentApp({...options, ...partial}));
  }
  await fs.writeFile(certFile, "invalid");
  await fs.writeFile(keyFile, "invalid");
  assert.throws(() => createPcAgentApp({...options, certFile, keyFile}));
  execFileSync("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=localhost",
    "-keyout", keyFile, "-out", certFile], {stdio: "ignore"});
  const emptyKey = path.join(configDir, "empty.key");
  await fs.writeFile(emptyKey, "");
  assert.throws(() => createPcAgentApp({...options, certFile, keyFile: emptyKey}));
  const app = createPcAgentApp({...options, certFile, keyFile});
  const {port} = await app.start();
  try {
    const health = await new Promise((resolve, reject) => {
      https.get({host: "127.0.0.1", port, path: "/health", rejectUnauthorized: false}, res => {
        res.setEncoding("utf8");
        let data = "";
        res.on("data", chunk => { data += chunk; });
        res.on("end", () => resolve(JSON.parse(data)));
      }).on("error", reject);
    });
    assert.equal(health.tls, true);
    assert.match(health.tlsFingerprint, /^[A-F0-9]{64}$/);
  } finally { await app.stop(); }
});

test("P0-10 routine service output, TTY gate and persistent rotation", async t => {
  const dir = await tempDir(t);
  const file = path.join(dir, "config.json");
  const initial = {token: randomUUID(), relaySecret: randomUUID(), relayUrl: "http://127.0.0.1:1", port: 0};
  await fs.writeFile(file, JSON.stringify(initial), {mode: 0o600});
  const args = [cli, "--config-dir", dir, "--no-usb-watch"];
  const child = spawn(process.execPath, args, {stdio: ["ignore", "pipe", "pipe"]});
  const closed = once(child, "close");
  let output = "";
  const ready = new Promise((resolve, reject) => {
    child.once("error", reject);
    child.once("exit", () => reject(new Error("agent exited before ready")));
    child.stdout.on("data", chunk => {
      output += chunk;
      if (output.includes("--print-pairing")) resolve();
    });
    child.stderr.on("data", chunk => { output += chunk; });
  });
  let timer;
  try {
    await Promise.race([ready, new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error("agent startup timeout")), 10000);
    })]);
  } finally {
    clearTimeout(timer);
    child.kill();
    await closed;
  }
  assert.ok(!output.includes(initial.token) && !output.includes(initial.relaySecret));
  assert.doesNotMatch(output, /"token"|"relaySecret"/);
  const refused = spawnSync(process.execPath, [...args, "--print-pairing"], {encoding: "utf8"});
  assert.notEqual(refused.status, 0);
  assert.ok(!refused.stdout.includes(initial.token));
  const rotated = execFileSync(process.execPath, [...args, "--rotate-secrets"], {encoding: "utf8"});
  const config = JSON.parse(await fs.readFile(file, "utf8"));
  for (const field of ["token", "relaySecret"]) {
    assert.notEqual(config[field], initial[field]);
    assert.match(config[field], /^[0-9a-f]{64}$/);
    assert.ok(!rotated.includes(config[field]));
  }
});
