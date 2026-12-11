import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import dns from "node:dns/promises";
import https from "node:https";
import {EventEmitter} from "node:events";
import {Readable} from "node:stream";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {once} from "node:events";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const home = await fs.mkdtemp(path.join(os.tmpdir(), "audit-m4-"));
process.env.HOME = home;
const runtimeFile = name => fileURLToPath(new URL("../runtime/" + name, import.meta.url));
const {safeFetch, pluginRequestUrl, publicAddresses, isPublicAddress, pinnedLookup} = await import("../runtime/provider-gateway.mjs");
const {queryProviderBalance} = await import("../runtime/provider-balance.mjs");
const {recordAnthropicThinking, lookupAnthropicThinking, pipeAnthropicToResponses, responsesToAnthropicRequest} = await import("../runtime/provider-translators.mjs");
const {EXT_ROOT, syncExtensions} = await import("../runtime/extension-sync.mjs");
const {PluginKernel} = await import("../runtime/plugin-kernel.mjs");

async function gatewayAndKeys() {
  const received = [];
  let upstreamStatus = 200;
  const upstream = http.createServer((req, res) => {
    received.push({url: req.url, headers: req.headers});
    req.resume();
    res.writeHead(upstreamStatus, {"content-type": "application/json"});
    res.end(JSON.stringify({type: "message", model: "demo", content: [{type: "text", text: "ok"}]}));
  });
  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");
  const child = spawn(process.execPath, [runtimeFile("provider-gateway.mjs")], {stdio: ["pipe", "pipe", "inherit"]});
  const exited = once(child, "exit");
  const lines = createInterface({input: child.stdout})[Symbol.asyncIterator]();
  let sequence = 0;
  async function rpc(method, params) {
    child.stdin.write(JSON.stringify({id: ++sequence, method, params}) + "\n");
    const {value} = await lines.next();
    assert.ok(value, "gateway exited during " + method);
    const packet = JSON.parse(value);
    assert.equal(packet.id, sequence);
    assert.equal(packet.error, undefined);
    return packet.result;
  }
  try {
    const {port, token} = await rpc("initialize", {});
    const base = {id: "audit", name: "audit", protocol: "anthropic_messages",
      baseUrl: "http://127.0.0.1:" + upstream.address().port, authMode: "bearer"};
    const sync = config => rpc("providers/sync", {providers: [{...base, ...config}]});
    const request = extra => fetch("http://127.0.0.1:" + port + "/anthropic/audit/v1/messages?key=" + token +
      "&solbraid_sid=s&solbraid_token=private&beta=yes" + (extra || ""), {
      method: "POST", headers: {"Content-Type": "application/json"}, signal: AbortSignal.timeout(4000),
      body: JSON.stringify({model: "demo", messages: [{role: "user", content: "hi"}], max_tokens: 8}),
    });
    await sync({apiKeys: ["off", "wrong", "active"], keyMeta: [{enabled: false}, {models: ["other"]}, {}]});
    assert.equal((await request()).status, 200);
    assert.deepEqual(received.map(r => r.url), ["/v1/messages?beta=yes"]);
    assert.equal(received[0].headers.authorization, "Bearer active");
    assert.ok(!JSON.stringify(received).includes(token));
    const reflected = await request("&alias=" + token);
    assert.ok(reflected.status >= 400);
    assert.ok(!(await reflected.text()).includes(token));
    for (const meta of [{enabled: false}, {protocol: "openai_chat"}, {models: ["other"]}]) {
      await sync({apiKey: "obsolete", apiKeys: ["", "restricted"], keyMeta: [{}, meta]});
      const denied = await request();
      assert.equal(denied.status, 503, await denied.text());
    }
    assert.equal(received.length, 1);
    await sync({});
    assert.equal((await request()).status, 200);
    assert.equal(received[1].headers.authorization, undefined);
    await sync({apiKeys: ["inactive", "a", "b"], keyMeta: [{enabled: false}, {}, {}]});
    upstreamStatus = 429;
    const start = received.length;
    assert.equal((await request()).status, 429);
    const tried = received.slice(start).map(r => r.headers.authorization);
    assert.deepEqual(new Set(tried), new Set(["Bearer a", "Bearer b"]));
    upstreamStatus = 200;
    assert.equal((await request()).status, 200);
    assert.equal(received.at(-1).headers.authorization, tried[0]);
  } finally {
    child.kill();
    upstream.closeAllConnections();
    await Promise.all([exited, new Promise(resolve => upstream.close(resolve))]);
  }
}

async function balances() {
  const provider = {id: "b", protocol: "openai_chat", baseUrl: "https://service.co.uk/v1", apiKeys: ["off", "wrong", "valid"],
    keyMeta: [{enabled: false}, {protocol: "anthropic_messages"}, {}]};
  const calls = [];
  async function balance(url, overrides = {}) {
    return queryProviderBalance({...provider, balanceConfig: {mode: "custom", url, jsonPath: "amount"}, ...overrides}, async (target, init) => {
      calls.push({target, init});
      return Response.json({amount: 7});
    }, {force: true});
  }
  for (const url of ["https://other.co.uk/b", "https://u@service.co.uk/b", "http://service.co.uk/b",
    "https://service.co.uk:444/b", "https://api.service.co.uk/b"]) assert.equal((await balance(url)).ok, false);
  const url = "https://SERVICE.co.uk:443/b";
  assert.equal((await balance(url, {keyMeta: [{enabled: false}, {enabled: false}, {enabled: false}]})).ok, false);
  assert.equal(calls.length, 0);
  assert.equal((await balance(url)).amount, 7);
  assert.equal(new Headers(calls[0].init.headers).get("authorization"), "Bearer valid");
  assert.equal(calls[0].init.redirect, "error");
}

async function projectSecrets() {
  const project = path.join(home, "project");
  const config = path.join(project, ".codex/config.toml");
  await fs.mkdir(path.dirname(config), {recursive: true});
  const before = "# hand written\r\n\r\n", after = "[user]\r\nx = 2  \r\n";
  const old = "# >>> solbraid-managed-mcp-start >>>\r\nold = 'obsolete-secret'\r\n# <<< solbraid-managed-mcp-end <<<\r\n";
  await fs.writeFile(config, before + old + after);
  const seen = [];
  const server = http.createServer((req, res) => {
    seen.push(req.headers.authorization);
    req.resume();
    res.writeHead(200, {"content-type": "application/json"});
    res.end(JSON.stringify({jsonrpc: "2.0", id: 1, result: {protocolVersion: "2025-06-18"}}));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const scope = "project:" + project;
  const mcpServers = [
    {id: "stdio", scope, command: process.execPath, args: ["-e", "process.stdout.write(process.env.PRIVATE)"], secretEnvKeys: ["PRIVATE"]},
    {id: "remote", scope, transport: "http", url: "http://127.0.0.1:" + server.address().port, secretHeaderKeys: ["Authorization"]},
  ];
  const registry = {mcpServers};
  async function run(id, input) {
    const p = spawn(process.execPath, [runtimeFile("extension-sync.mjs"), "--project-mcp", id], {cwd: project, stdio: ["pipe", "pipe", "inherit"]});
    let output = "";
    p.stdout.on("data", chunk => { output += chunk; });
    const done = once(p, "close");
    p.stdin.end(input);
    assert.equal((await done)[0], 0);
    return output;
  }
  try {
    await syncExtensions({registry, secrets: {stdio: {PRIVATE: "env-marker"}, remote: {Authorization: "header-marker"}}});
    const toml = await fs.readFile(config, "utf8");
    assert.doesNotMatch(toml, /obsolete-secret|env-marker|header-marker/);
    assert.match(toml, /--project-mcp/);
    assert.equal(await run("stdio", ""), "env-marker");
    assert.equal(JSON.parse(await run("remote", '{"jsonrpc":"2.0","method":"initialize","id":1}\n')).id, 1);
    assert.deepEqual(seen, ["header-marker"]);
    const journal = path.join(EXT_ROOT, "managed-codex-projects.json");
    assert.equal((await fs.stat(journal)).mode & 0o777, 0o600);
    await syncExtensions({registry: {}, secrets: {}});
    assert.equal(await fs.readFile(config, "utf8"), before + after);
    // Simulate an upgrade from a version that only persisted the registry.
    await fs.unlink(journal);
    await fs.writeFile(path.join(EXT_ROOT, "registry.json"), JSON.stringify(registry));
    await fs.writeFile(config, before + old + after);
    await syncExtensions({registry: {}, secrets: {}});
    assert.equal(await fs.readFile(config, "utf8"), before + after);
  } finally {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
}

async function dnsPolicy() {
  for (const ip of ["0.0.0.1", "127.1.2.3", "10.0.0.4", "172.31.0.1", "192.168.0.1", "169.254.2.1",
    "100.127.0.1", "224.0.0.1", "255.255.255.255", "::1", "::", "fd00::1", "fe80::1", "::ffff:192.168.1.2",
    "ff02::1", "2001:db8::2", "2::1"]) assert.equal(isPublicAddress(ip), false, ip);
  const good = [{address: "8.8.8.8", family: 4}, {address: "2606:4700:4700::1111", family: 6}];
  await assert.rejects(publicAddresses("example.test", async () => [...good, {address: "::1", family: 6}]), /non-public/);
  let count = 0;
  const records = await publicAddresses("example.test", async (host, options) => {
    assert.equal(host, "example.test");
    assert.deepEqual(options, {all: true});
    count++;
    return good;
  });
  const lookup = pinnedLookup(records);
  lookup("example.test", {family: 6}, (err, ip, family) => {
    assert.ifError(err);
    assert.equal(ip, good[1].address);
    assert.equal(family, 6);
  });
  lookup("example.test", {all: true}, (err, result) => { assert.ifError(err); assert.deepEqual(result, good); });
  assert.equal(count, 1);

  // Exercise redirect handling through the transport with deterministic DNS and no external traffic.
  const originalLookup = dns.lookup, originalRequest = https.request;
  const lookups = [], connections = [];
  try {
    dns.lookup = async (host, options) => {
      lookups.push(host);
      assert.deepEqual(options, {all: true});
      return host === "first.example" ? good : [...good, {family: 4, address: "127.0.0.1"}];
    };
    https.request = (options, onResponse) => {
      connections.push(options.hostname);
      assert.equal(options.servername, "first.example");
      options.lookup(options.hostname, {all: true}, (err, vetted) => { assert.ifError(err); assert.deepEqual(vetted, good); });
      const req = new EventEmitter();
      req.end = () => {
        const response = Readable.from([]);
        response.statusCode = 302;
        response.headers = {location: "https://second.example/usage"};
        onResponse(response);
      };
      return req;
    };
    await assert.rejects(safeFetch("https://first.example/usage", {transportOpts: {proxyUrl: "direct"}}), /non-public/);
    assert.deepEqual(lookups, ["first.example", "second.example"]);
    assert.deepEqual(connections, ["first.example"]);
  } finally {
    dns.lookup = originalLookup;
    https.request = originalRequest;
  }
}

async function thinkingScope() {
  const blocks = [{type: "thinking", thinking: "demo", signature: "signature"}, {type: "redacted_thinking", data: "opaque"}];
  const opts = {providerId: "roundtrip", sessionId: "owner"};
  const writer = {reasoningDelta() {}, toolDelta() {}, setToolSignature() {}, setUsage() {}, finish() {}};
  const upstream = Response.json({content: [...blocks, {type: "tool_use", id: "original", name: "clock", input: {}}]});
  await pipeAnthropicToResponses(upstream, null, "demo", {}, new Set(), writer, false, opts);
  const replay = {model: "demo", input: [
    {type: "function_call", call_id: "renamed", name: "clock", arguments: "{}"},
    {type: "function_call_output", call_id: "renamed", output: "done"},
  ]};
  const restored = scope => responsesToAnthropicRequest(replay, scope).req.messages.flatMap(m => m.content)
    .filter(b => b.type === "thinking" || b.type === "redacted_thinking");
  assert.deepEqual(restored(opts), blocks);
  assert.deepEqual(restored({...opts, sessionId: "other"}), []);
  assert.deepEqual(restored({providerId: opts.providerId}), []);
  recordAnthropicThinking("call", blocks, "provider", "fingerprint", "session");
  assert.deepEqual(lookupAnthropicThinking("other", "provider", "fingerprint", "session").blocks, blocks);
  for (const [p, sid] of [["provider", "another"], ["another", "session"], ["provider", ""]]) {
    assert.equal(lookupAnthropicThinking("call", p, "fingerprint", sid), null);
  }
  recordAnthropicThinking("call", blocks, "provider", "fingerprint");
  assert.equal(lookupAnthropicThinking("other", "provider", "fingerprint"), null);
}

async function plugins() {
  const provider = {baseUrl: "https://api.example/v1", queryParams: {}};
  for (const field of ["url", "path"]) {
    for (const address of ["https://other.example/x", "//other.example/x", "https://u@api.example/x",
      "https://api.example:444/x", "http://api.example/x"]) {
      assert.throws(() => pluginRequestUrl(provider, provider, {[field]: address}));
    }
    assert.equal(pluginRequestUrl(provider, provider, {[field]: "https://API.example:443/x"}), "https://api.example/x");
  }
  assert.equal(pluginRequestUrl(provider, provider, {path: "/custom"}), provider.baseUrl + "/custom");
  const kernel = new PluginKernel({home});
  let conflict;
  for (const id of ["audit.first", "audit.second"]) {
    kernel.registerBuiltin({id, name: id, manifestVersion: "1.0.0", version: "1.0.0", apiVersion: ">=1.0.0 <2.0.0",
      kind: "builtin", capabilities: {required: ["provider.translator"]}}, ctx => {
      const register = value => ctx.providers.registerTranslator({id: "audit", toUpstream: () => value});
      if (id === "audit.first") { register("first"); register("reloaded"); }
      else { try { register("second"); } catch (e) { conflict = e; } }
    });
  }
  try {
    await kernel.boot();
    assert.match(conflict?.message || "", /audit.first/);
    assert.equal(await kernel.translateProviderRequest({translatorId: "audit"}), "reloaded");
  } finally { await kernel.dispose(); }
}

try {
  for (const test of [gatewayAndKeys, balances, projectSecrets, dnsPolicy, thinkingScope, plugins]) {
    await test();
    console.log("PASS", test.name);
  }
} finally { await fs.rm(home, {recursive: true, force: true}); }
