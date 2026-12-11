import assert from "node:assert/strict";
import {createHash, createHmac, randomUUID} from "node:crypto";
import {once} from "node:events";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {test} from "node:test";
import {createRelayServer} from "../pc-agent/solbraid-relay.mjs";
import {buildNativeAgent, getBuildStatus} from "../runtime/computer-use-builder.mjs";
import {decodeIpv6Hex} from "../runtime/debug-hub.mjs";
import {runCompile} from "../runtime/project-deps-hub.mjs";
import {downloadFileResumable, PARALLEL_MIN_BYTES} from "../runtime/resumable-download.mjs";

async function tempHome(t) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-m6-"));
  t.after(() => fs.rm(dir, {recursive: true, force: true}));
  return dir;
}

async function serve(t, server) {
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => {
    server.closeAllConnections();
    return new Promise(resolve => server.close(resolve));
  });
  return "http://127.0.0.1:" + server.address().port;
}

test("only authenticated agent traffic starts or refreshes the 35 second window", async t => {
  const server = createRelayServer({secret: "fixture"});
  const base = await serve(t, server);
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  function request(endpoint, body, secret = "fixture") {
    const nonce = randomUUID();
    const sig = createHmac("sha256", secret).update([now, nonce, "pair", endpoint].join(".")).digest("hex");
    return fetch(base + "/relay/pair/" + endpoint, {
      method: body == null ? "GET" : "POST", body,
      headers: {"x-solbraid-relay-ts": String(now), "x-solbraid-relay-nonce": nonce, "x-solbraid-relay-auth": sig},
    });
  }
  const online = async () => (await (await request("health")).json()).agentOnline;
  const received = once(server, "request");
  const rpc = request("rpc", "{}");
  await received;
  assert.equal(await online(), false);
  assert.equal((await request("poll", null, "wrong")).status, 401);
  assert.equal(await online(), false);
  const job = await (await request("poll")).json();
  assert.equal(await online(), true);
  now += 35_000;
  assert.equal(await online(), false);
  assert.equal((await request("reply", JSON.stringify({reqId: job.reqId}))).status, 200);
  assert.equal((await rpc).status, 200);
  assert.equal(await online(), true);
});

test("tcp6 decodes four little-endian words and compresses IPv6 addresses", () => {
  for (const [hex, expected] of [
    ["00000000000000000000000000000000", "::"],
    ["00000000000000000000000001000000", "::1"],
    ["0000000000000000FFFF00000100007F", "::ffff:127.0.0.1"],
    ["B80D01203412000000000000CDAB0000", "2001:db8:0:1234::abcd"],
    ["bad", null],
  ]) assert.equal(decodeIpv6Hex(hex), expected);
});

test("invalid 206 responses fall back without committing segment bytes", async t => {
  const home = await tempHome(t);
  const payload = Buffer.alloc(PARALLEL_MIN_BYTES, 42);
  const file = {name: "fixture", size: payload.length, algorithm: "sha256",
    digest: createHash("sha256").update(payload).digest("hex")};
  for (const variant of ["valid", "missing", "start", "end", "total", "unknown", "malformed", "short", "long"]) {
    const cacheDir = path.join(home, variant);
    let ranges = 0, full = 0;
    const base = await serve(t, http.createServer((req, res) => {
      if (!req.headers.range) {
        full++;
        res.end(payload);
        return;
      }
      const [start, end] = req.headers.range.slice(6).split("-").map(Number);
      if (start === 0 && end === 0) {
        res.writeHead(206, {"Content-Range": "bytes 0-0/" + payload.length});
        res.end(payload.subarray(0, 1));
        return;
      }
      ranges++;
      const total = variant === "unknown" ? "*" : payload.length + Number(variant === "total");
      const range = "bytes " + (start + Number(variant === "start")) + "-" +
        (end - Number(variant === "end")) + "/" + total + (variant === "malformed" ? "x" : "");
      res.writeHead(206, variant === "missing" ? {} : {"Content-Range": range});
      res.end(Buffer.alloc(end - start + 1 + Number(variant === "long") - Number(variant === "short"), variant === "valid" ? 42 : 13));
    }));
    const result = await downloadFileResumable({file, urls: [base], cacheDir, curlBin: "curl",
      baseCurlArgs: ["--noproxy", "*", "--silent"], env: process.env,
      checkCancelled() {}, onProgress() {}});
    assert.ok(ranges > 0, variant);
    assert.equal(full, variant === "valid" ? 0 : 1, variant);
    assert.equal(result.size, file.size);
    assert.deepEqual((await fs.readdir(cacheDir)).filter(f => /\.seg\d/.test(f)), [], variant);
  }
});

async function fakeGo(t) {
  const home = await tempHome(t);
  const bin = path.join(home, ".galiais/toolchains/go/current/bin");
  await fs.mkdir(bin, {recursive: true});
  const version = path.join(bin, "version");
  await fs.writeFile(version, "go version go1.test linux/amd64");
  await fs.writeFile(path.join(bin, "go"), `#!/usr/bin/env node
const fs = require("node:fs");
const args = process.argv.slice(2);
if (args[0] === "version") console.log(fs.readFileSync(__dirname + "/version", "utf8"));
else {
  console.log(JSON.stringify(args));
  const i = args.indexOf("-o");
  if (i >= 0) fs.writeFileSync(args[i+1], "test binary");
}
`, {mode: 0o755});
  return {home, version};
}

test("native builds verify compiler, flags, target and on-disk artifact before reuse", async t => {
  const {home, version} = await fakeGo(t);
  const build = async () => (await buildNativeAgent({home, os: "linux", arch: "amd64"})).results[0];
  const fresh = await build();
  assert.equal(fresh.cached, false);
  assert.equal((await build()).cached, true);
  const status = async () => (await getBuildStatus(home)).targets.find(t => t.path === fresh.path).upToDate;
  assert.equal(await status(), true);
  const metaPath = fresh.path + ".meta.json";
  for (const invalidate of [
    () => fs.writeFile(version, "go version go2.test linux/amd64"),
    () => fs.writeFile(fresh.path, Buffer.alloc(fresh.size)),
    () => fs.truncate(fresh.path, 1),
    () => fs.unlink(fresh.path),
    async () => {
      const meta = JSON.parse(await fs.readFile(metaPath));
      meta.arch = "arm64";
      await fs.writeFile(metaPath, JSON.stringify(meta));
    },
    async () => {
      const meta = JSON.parse(await fs.readFile(metaPath));
      meta.inputs.flags = [];
      await fs.writeFile(metaPath, JSON.stringify(meta));
    },
  ]) {
    await invalidate();
    assert.equal(await status(), false);
    assert.equal((await build()).cached, false);
    assert.equal(await status(), true);
  }
});

test("cross compile inserts the default output and preserves package and flag arguments", async t => {
  const {home} = await fakeGo(t);
  const flags = ["-tags", "cli,debug", "-ldflags=-X main.message=hello world", "./cmd/desktop"];
  const compile = args => runCompile({home, cwd: home, command: "go", args, targetOs: "windows", targetArch: "arm64"});
  const result = await compile(["build", ...flags]);
  assert.ok(result.ok, result.stderr);
  assert.equal(result.artifactPath, path.join(home, "dist", path.basename(home) + "-windows-arm64.exe"));
  assert.deepEqual(JSON.parse(result.stdout), ["build", "-o", result.artifactPath, ...flags]);
  for (const output of [["-o", "custom"], ["-o=custom"]]) {
    const args = ["build", ...output, ...flags];
    const explicit = await compile(args);
    assert.ok(explicit.ok, explicit.stderr);
    assert.deepEqual(JSON.parse(explicit.stdout), args);
  }
});
