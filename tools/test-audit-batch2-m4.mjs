import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {once} from "node:events";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {test, after} from "node:test";

const home = fs.mkdtempSync(path.join(os.tmpdir(), "audit-batch2-m4-"));
process.env.HOME = home;
after(() => fs.rmSync(home, {recursive: true, force: true}));
const {pipeResponsesToAnthropic, pipeResponsesToCompatible, CompatibleResponseWriter} = await import("../runtime/provider-translators.mjs");
const {writeSynthesizedResponsesSse} = await import("../runtime/provider-gateway.mjs");
const {PluginKernel} = await import("../runtime/plugin-kernel.mjs");
const {AccountPoolStore, getAgentCredentialFiles} = await import("../runtime/account-pool.mjs");

function sink() {
  return {raw: "", writeHead() { this.headersSent = true; },
    write(data) { this.raw += data; }, end(data = "") { this.raw += data; }};
}
const frame = data => "data: " + JSON.stringify(data) + "\n\n";

test("P1-1 mixed Responses deltas, done-only parts and terminal-only items", async () => {
  const reasoning = {id: "r", type: "reasoning", summary: [{type: "summary_text", text: "think"}]};
  const tool = {id: "t", type: "function_call", call_id: "call1", name: "read", arguments: '{"n":1}'};
  const message = {id: "m", type: "message", content: [{type: "output_text", text: "abc"}, {type: "refusal", refusal: "def"}]};
  const final = {id: "f", type: "message", content: [{type: "output_text", text: "ghi"}]};
  const custom = {id: "c", type: "custom_tool_call", call_id: "call2", name: "edit", input: "xyz"};
  const lateHeader = {id: "late", type: "function_call", call_id: "call3", name: "find", arguments: "{}"};
  const output = [reasoning, tool, message, final, custom, lateHeader];
  const events = [
    {type: "response.reasoning_summary_text.delta", item_id: "r", summary_index: 0, delta: "think"},
    {type: "response.output_item.added", output_index: 1, item: {...tool, arguments: ""}},
    {type: "response.function_call_arguments.delta", call_id: "call1", delta: '{"n":'},
    {type: "response.output_item.done", item: tool},
    {type: "response.output_text.delta", output_index: 2, content_index: 0, delta: "ab"},
    {type: "response.output_item.done", output_index: 2, item: message},
    {type: "response.output_item.done", output_index: 4, item: custom},
    {type: "response.function_call_arguments.delta", item_id: "late", delta: "{"},
    {type: "response.output_item.done", output_index: 6,
      item: {id: "done-only", type: "message", content: [{type: "output_text", text: "!"}]}},
  ];
  for (const status of ["completed", "incomplete"]) {
    const terminal = {type: "response." + status, response: {status, output}};
    const upstream = () => new Response([...events, terminal].map(frame).join(""), {headers: {"Content-Type": "text/event-stream"}});
    const res = sink();
    await pipeResponsesToAnthropic(upstream(), res, "model", false);
    const blocks = JSON.parse(res.raw).content;
    assert.equal(blocks.filter(b => b.type === "thinking").map(b => b.thinking).join(""), "think");
    assert.equal(blocks.filter(b => b.type === "text").map(b => b.text).join(""), "abcdef!ghi");
    assert.deepEqual(blocks.filter(b => b.type === "tool_use").map(b => b.input), [{n: 1}, {input: "xyz"}, {}]);

    const chat = sink();
    await pipeResponsesToCompatible(upstream(), new CompatibleResponseWriter(chat, "model", "openai-chat", false));
    const choice = JSON.parse(chat.raw).choices[0];
    assert.equal(choice.message.content, "abcdef!ghi");
    assert.equal(choice.message.reasoning_content, "think");
    assert.deepEqual(choice.message.tool_calls.map(t => [t.id, JSON.parse(t.function.arguments)]),
      [["call1", {n: 1}], ["call2", {input: "xyz"}], ["call3", {}]]);
  }

  const partial = [
    {type: "response.output_item.done", output_index: 0, item: message},
    {type: "response.completed", response: {output: [{...message, id: "another-message"}]}},
  ];
  const chat = sink();
  await pipeResponsesToCompatible(new Response(partial.map(frame).join(""), {headers: {"Content-Type": "text/event-stream"}}),
    new CompatibleResponseWriter(chat, "model", "openai-chat", false));
  assert.equal(JSON.parse(chat.raw).choices[0].message.content, "abcdefabcdef");
});

test("P1-2 malformed Chat and Gemini frames fail before and after downstream output", async () => {
  let payload;
  const server = http.createServer((req, res) => {
    req.resume();
    res.writeHead(200, {"content-type": "text/event-stream"});
    res.end(payload);
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const gateway = spawn(process.execPath, [fileURLToPath(new URL("../runtime/provider-gateway.mjs", import.meta.url))],
    {stdio: ["pipe", "pipe", "inherit"]});
  const exited = once(gateway, "exit");
  const lines = createInterface({input: gateway.stdout})[Symbol.asyncIterator]();
  let id = 0;
  async function rpc(method, params) {
    gateway.stdin.write(JSON.stringify({id: ++id, method, params}) + "\n");
    const packet = JSON.parse((await lines.next()).value);
    assert.equal(packet.error, undefined);
    return packet.result;
  }
  try {
    const {port, token} = await rpc("initialize", {});
    for (const protocol of ["openai_chat", "google_gemini"]) {
      await rpc("providers/sync", {providers: [{id: "audit", name: "test", protocol,
        baseUrl: "http://127.0.0.1:" + server.address().port}]});
      for (const partial of [false, true]) {
        const chat = protocol === "openai_chat";
        const delta = chat ? {choices: [{delta: {content: "prefix"}}]} : {candidates: [{content: {parts: [{text: "prefix"}]}}]};
        const done = chat ? "data: [DONE]\n\n" : frame({candidates: [{finishReason: "STOP"}]});
        payload = ": heartbeat\n\n" + (partial ? frame(delta) : "") + 'data: {"broken":\n\n' + done;
        const res = await fetch("http://127.0.0.1:" + port + "/openai-responses/audit/v1/responses?key=" + token,
          {method: "POST", headers: {"content-type": "application/json"}, signal: AbortSignal.timeout(5000),
            body: JSON.stringify({model: "demo", stream: true, input: "hi"})});
        const raw = await res.text();
        assert.equal(res.status, partial ? 200 : 502, raw);
        assert.match(raw, /invalid JSON data frame/);
        assert.doesNotMatch(raw, /response.completed|\[DONE\]/);
        if (partial) assert.match(raw, /prefix[\s\S]*event: error/);
      }
    }
  } finally {
    gateway.kill();
    server.closeAllConnections();
    await Promise.all([exited, new Promise(resolve => server.close(resolve))]);
  }
});

test("P1-3 synthesized plugin event agrees with payload status", () => {
  for (const length of [true, false]) {
    const res = sink();
    writeSynthesizedResponsesSse(res, "model", {text: "prefix", finish_reason: length ? "length" : "stop"});
    const lines = res.raw.trim().split("\n\n").at(-1).split("\n");
    const event = JSON.parse(lines[1].slice(6));
    const type = length ? "response.incomplete" : "response.completed";
    assert.equal(lines[0], "event: " + type);
    assert.equal(event.type, type);
    assert.equal(event.response.status, length ? "incomplete" : "completed");
    assert.deepEqual(event.response.incomplete_details, length ? {reason: "max_output_tokens"} : undefined);
  }
});

async function withPlugin(body) {
  const kernel = new PluginKernel({home: fs.mkdtempSync(path.join(home, "plugin-"))});
  const id = "local.audit.transaction";
  const manifest = {id, name: "Audit", version: "1.0.0", manifestVersion: "1.0.0", apiVersion: ">=1.0.0 <2.0.0",
    kind: "local", executionTier: "trusted-in-process", entrypoint: "index.mjs", capabilities: {required: ["rpc"]}};
  const install = version => kernel.applyPluginSourceUpdate({pluginId: id, manifest: {...manifest, version},
    files: {"index.mjs": 'export function activate(ctx) { ctx.rpc.register("version", () => "' + version + '"); }'}});
  try {
    await kernel.boot();
    const first = await install("1.0.0");
    assert.equal(first.ok, true, first.error);
    await body(kernel, id, install);
  } finally { await kernel.dispose(); }
}

test("P1-4 failed snapshot activation restores current source and running instance", () => withPlugin(async (kernel, id, install) => {
  const upgraded = await install("2.0.0");
  assert.equal(upgraded.ok, true, upgraded.error);
  const snapshot = path.join(kernel.snapshotsRoot, id, upgraded.snapshotId, "files", "index.mjs");
  fs.writeFileSync(snapshot, 'export function activate() {throw new Error("snapshot failure")}');
  const current = path.join(kernel.pluginsRoot, id, "index.mjs");
  const before = fs.readFileSync(current);
  const result = await kernel.rollbackSourceSnapshot(id, upgraded.snapshotId);
  assert.equal(result.ok, false);
  assert.match(result.error, /snapshot failure/);
  assert.equal(result.rolledBack, true, result.rollbackError);
  assert.deepEqual(fs.readFileSync(current), before);
  assert.equal((await kernel.invokeRpc("plugin." + id + ".version", {})).result, "2.0.0");
  await kernel.togglePlugin(id, false);
  assert.equal((await kernel.rollbackSourceSnapshot(id, upgraded.snapshotId)).plugin.status, "disabled");
  await kernel.setSafeMode(true);
  assert.equal((await kernel.rollbackSourceSnapshot(id, upgraded.snapshotId)).plugin.status, "safe_mode_skipped");
}));

test("P1-5 saveState and reload exceptions restore old files, enablement and runtime", () => withPlugin(async (kernel, id, install) => {
  const source = path.join(kernel.pluginsRoot, id, "index.mjs");
  const original = fs.readFileSync(source);
  for (const method of ["saveState", "reloadPlugin"]) {
    const prior = kernel[method];
    kernel[method] = async function (...args) {
      this[method] = prior;
      await prior.apply(this, args);
      throw new Error("injected " + method);
    };
    const result = await install("2.0.0");
    assert.equal(result.ok, false);
    assert.match(result.error, new RegExp(method));
    assert.equal(result.rolledBack, true, result.rollbackError);
    assert.deepEqual(fs.readFileSync(source), original);
    assert.equal((await kernel.invokeRpc("plugin." + id + ".version", {})).result, "1.0.0");
    await kernel.togglePlugin(id, false);
    kernel[method] = async function () { this[method] = prior; throw new Error(method); };
    const disabled = await install("3.0.0");
    assert.equal(disabled.ok, false);
    assert.equal(disabled.rolledBack, true, disabled.rollbackError);
    assert.equal(JSON.parse(fs.readFileSync(kernel.stateFile)).enabled[id], false);
    assert.equal(kernel.snapshot().plugins.find(p => p.id === id).status, "disabled");
    await kernel.togglePlugin(id, true);
  }
  const reload = kernel.reloadPlugin;
  let attempts = 0;
  kernel.reloadPlugin = async () => { throw new Error(++attempts === 1 ? "upgrade failure" : "recovery failure"); };
  try {
    const result = await install("4.0.0");
    assert.equal(result.ok, false);
    assert.equal(result.rolledBack, false);
    assert.match(result.error, /upgrade failure/);
    assert.match(result.rollbackError, /recovery failure/);
    assert.deepEqual(fs.readFileSync(source), original);
  } finally { kernel.reloadPlugin = reload; }
}));

test("P1-8 multi-file account switch restores exact contents, modes, absent paths and slot", () => {
  const store = new AccountPoolStore({home});
  const specs = getAgentCredentialFiles("antigravity", home);
  const files = specs.map(s => s.path);
  function write(i, data, mode) {
    fs.mkdirSync(path.dirname(files[i]), {recursive: true});
    fs.writeFileSync(files[i], data);
    fs.chmodSync(files[i], mode);
  }
  const target = "target@example.test", old = "old@example.test";
  const token = email => JSON.stringify({email, refresh_token: email});
  write(0, token(target), 0o600);
  write(1, token(target), 0o600);
  write(4, token(target), 0o600);
  store.reconcileAgent("antigravity");
  fs.unlinkSync(files[0]);
  fs.unlinkSync(files[4]);
  write(1, token(old), 0o640);
  write(2, Buffer.from([255, 0, 2, 13]), 0o640);
  store.reconcileAgent("antigravity");
  const snapshots = () => files.map(f => fs.existsSync(f) ? [fs.readFileSync(f), fs.statSync(f).mode] : null);
  const before = snapshots();
  const saved = store._readBundle("antigravity", target);
  for (const fault of ["rename", "identity", "state"]) {
    const rename = fs.renameSync, save = store._saveState;
    try {
      if (fault === "rename") {
        fs.renameSync = (from, to) => {
          if (to === files[4]) throw new Error("injected rename");
          return rename(from, to);
        };
      } else if (fault === "identity") {
        store._saveBundle("antigravity", target, {files: {...saved.files, agy_cli_oauth: token(old)}});
      } else {
        store._saveState = function (state) {
          save.call(this, state);
          if (state.agents.antigravity.activeKey === target) throw new Error("injected state");
        };
      }
      assert.throws(() => store.switchAccount("antigravity", target), /injected|防串号/);
    } finally {
      fs.renameSync = rename;
      store._saveState = save;
      store._saveBundle("antigravity", target, saved);
    }
    assert.deepEqual(snapshots(), before, fault);
    assert.equal(store._loadState().agents.antigravity.activeKey, old);
  }
  assert.equal(store.switchAccount("antigravity", target).pool.live.email, target);
  assert.equal(fs.existsSync(files[2]), false);
});
