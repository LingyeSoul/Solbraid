import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {spawn, execFileSync} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const PI_BIN = process.env.SOLBRAID_PI_BIN || "pi";
try {
  execFileSync(PI_BIN, ["--version"], {stdio: "ignore"});
} catch {
  console.log("pi-rpc-hub: skipped (pi is not installed)");
  process.exit(0);
}
const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const root = fs.mkdtempSync(path.join(os.tmpdir(), "pi-rpc-hub-"));
const agentDir = path.join(root, "agent");
const project = path.join(root, "project");
fs.mkdirSync(agentDir, {recursive: true});
fs.mkdirSync(project, {recursive: true});

let turn = 0;
const server = http.createServer((req, res) => {
  const chunks = [];
  req.on("data", chunk => chunks.push(chunk));
  req.on("end", () => {
    turn++;
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    const messages = Array.isArray(body.messages) ? body.messages : [];
    const lastUser = [...messages].reverse().find(message => message.role === "user");
    const wantsEdit = JSON.stringify(lastUser?.content ?? "").includes("edit hub file");
    res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
    const frame = data => `data: ${JSON.stringify(data)}\n\n`;
    if (wantsEdit) {
      const editRan = messages.some(message => message.role === "tool" && message.tool_call_id === "call_hub_edit");
      if (!editRan) {
        res.write(frame({
          id: "ce",
          object: "chat.completion.chunk",
          choices: [{
            index: 0,
            delta: {tool_calls: [{index: 0, id: "call_hub_edit", type: "function", function: {name: "edit", arguments: JSON.stringify({path: "target.txt", edits: [{oldText: "old line", newText: "new line"}]})}}]},
            finish_reason: "tool_calls",
          }],
          usage: {prompt_tokens: 10, completion_tokens: 3, total_tokens: 13},
        }));
      } else {
        res.write(frame({id: "c3", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: "EDIT_HUB_OK"}, finish_reason: "stop"}], usage: {prompt_tokens: 20, completion_tokens: 4, total_tokens: 24}}));
      }
      res.end("data: [DONE]\n\n");
      return;
    }
    if (turn === 1) {
      res.write(frame({id: "c1", object: "chat.completion.chunk", choices: [{index: 0, delta: {tool_calls: [{index: 0, id: "call_hub_1", type: "function", function: {name: "bash", arguments: JSON.stringify({command: "printf HUB_SMOKE"})}}]}, finish_reason: "tool_calls"}], usage: {prompt_tokens: 10, completion_tokens: 3, total_tokens: 13}}));
    } else {
      res.write(frame({id: "c2", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: "HUB_SMOKE_OK"}, finish_reason: "stop"}], usage: {prompt_tokens: 20, completion_tokens: 4, total_tokens: 24}}));
    }
    res.end("data: [DONE]\n\n");
  });
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const port = server.address().port;
fs.writeFileSync(path.join(agentDir, "models.json"), JSON.stringify({
  providers: {
    fixture: {
      name: "Fixture",
      baseUrl: `http://127.0.0.1:${port}/v1`,
      api: "openai-completions",
      apiKey: "test-key",
      models: [{id: "fixture-model", name: "Fixture Model", contextWindow: 128000, maxTokens: 4096}],
    },
  },
}, null, 2));
fs.writeFileSync(path.join(agentDir, "settings.json"), JSON.stringify({defaultProvider: "fixture", defaultModel: "fixture-model"}, null, 2));

const hub = spawn(process.execPath, [path.join(rootDir, "runtime", "agent-hub.mjs")], {
  env: {...process.env, HOME: root, PI_CODING_AGENT_DIR: agentDir},
  stdio: ["pipe", "pipe", "pipe"],
});
let stderr = "";
hub.stderr.on("data", chunk => { stderr += chunk; });
const pending = new Map();
const liveEvents = [];
let seq = 1;
const rl = createInterface({input: hub.stdout, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  const message = JSON.parse(line);
  if (message.id !== undefined && pending.has(message.id)) {
    const entry = pending.get(message.id);
    pending.delete(message.id);
    if (message.error) entry.reject(new Error(message.error.message || JSON.stringify(message.error)));
    else entry.resolve(message.result);
  } else if (message.method === "agent/event" && message.params) {
    liveEvents.push(message.params);
  }
});
const rpc = (method, params = {}) => new Promise((resolve, reject) => {
  const id = seq++;
  const timer = setTimeout(() => { pending.delete(id); reject(new Error(`hub rpc timeout: ${method}`)); }, 90_000);
  pending.set(id, {
    resolve: value => { clearTimeout(timer); resolve(value); },
    reject: error => { clearTimeout(timer); reject(error); },
  });
  hub.stdin.write(JSON.stringify({id, method, params}) + "\n");
});

try {
  await rpc("initialize");
  await rpc("hub/configure", {
    manifests: [{
      id: "pi",
      name: "Pi",
      protocol: "pi-rpc",
      builtIn: true,
      install: {strategy: "npm", packages: ["@earendil-works/pi-coding-agent@1.9.0"], binaryPath: "pi", versionArgs: ["--version"]},
      launch: {
        command: PI_BIN,
        args: ["--mode", "rpc", "--approve", "--no-extensions", "--no-mcp", "--no-skills", "--no-prompt-templates"],
        authLoginCommand: "pi",
      },
    }],
  });
  const created = await rpc("sessions/create", {agentId: "pi", cwd: project, model: "fixture/fixture-model"});
  assert.ok(created.session.remoteSessionId, "hub session stores the Pi session id");
  const result = await rpc("sessions/prompt", {agentId: "pi", sessionId: created.session.id, text: "run hub smoke"});
  assert.equal(result.stopReason, "end_turn");
  assert.equal(result.text, "HUB_SMOKE_OK");
  assert.ok(result.usage && typeof result.usage === "object", "hub returns usage");
  fs.writeFileSync(path.join(project, "target.txt"), "alpha\nold line\nomega\n");
  const editResult = await rpc("sessions/prompt", {agentId: "pi", sessionId: created.session.id, text: "edit hub file"});
  assert.equal(editResult.stopReason, "end_turn");
  assert.equal(editResult.text, "EDIT_HUB_OK");
  const usageUpdates = liveEvents.filter(event => event.kind === "acp-update" && event.update?.sessionUpdate === "usage_update");
  const lastUsage = usageUpdates.at(-1)?.update;
  assert.ok(lastUsage && lastUsage.used > 0, "hub forwards Pi context usage");
  assert.ok(
    usageUpdates.some(event => event.update?.contextOnly === true && event.update?.used > 0),
    "hub streams live Pi context usage per model step before the turn settles",
  );
  assert.equal(lastUsage.size, 128000, "Pi context usage carries the model context window");
  const liveEdit = liveEvents.find(event => event.kind === "acp-update" &&
    event.update?.sessionUpdate === "tool_call_update" && event.update?.toolCallId === "call_hub_edit");
  assert.ok(liveEdit, "hub forwards the pi edit completion to the client");
  assert.ok(liveEdit.update.content?.some(block => block.type === "diff" && block.path === "target.txt" && block.diff.includes("+new line")),
    "live pi edit update carries the unified diff block");
  const history = await rpc("sessions/load", {agentId: "pi", sessionId: created.session.id});
  assert.equal(history.session.lastContextUsed, lastUsage.used, "Pi context usage is persisted on the session");
  assert.equal(history.session.lastContextWindow, lastUsage.size, "Pi context window is persisted on the session");
  const toolMessage = history.session.messages.find(message => message.role === "tool" && message.command === "printf HUB_SMOKE");
  assert.ok(toolMessage && toolMessage.exitCode === 0, "tool call is persisted with its command and exit code");
  assert.equal(toolMessage.result.trim(), "HUB_SMOKE", "tool output is rendered from Pi's result envelope");
  assert.ok(!toolMessage.result.includes("structuredContent"), "the raw tool result envelope must never reach the transcript");
  const editMessage = history.session.messages.find(message => message.role === "tool" && message.kind === "edit");
  assert.ok(editMessage && Array.isArray(editMessage.diffs) && editMessage.diffs.length === 1, "pi edit is persisted as a file diff");
  assert.equal(editMessage.diffs[0].path, "target.txt");
  assert.ok(editMessage.diffs[0].diff.includes("-old line") && editMessage.diffs[0].diff.includes("+new line"), "pi edit history keeps the unified patch");
  await rpc("agents/stop", {agentId: "pi"});
  const resumed = await rpc("sessions/prompt", {agentId: "pi", sessionId: created.session.id, text: "run hub smoke again"});
  assert.equal(resumed.stopReason, "end_turn");
  assert.equal(resumed.text, "HUB_SMOKE_OK");
  assert.equal(resumed.remoteSessionId, created.session.remoteSessionId, "hub resumes the same native Pi session after restart");
  console.log("pi-rpc-hub: ok");
} finally {
  const exited = new Promise(resolve => hub.once("exit", resolve));
  hub.kill("SIGTERM");
  await Promise.race([exited, new Promise(resolve => setTimeout(resolve, 5000))]);
  await new Promise(resolve => server.close(resolve));
  if (stderr.trim()) console.error(stderr.slice(-4000));
  fs.rmSync(root, {recursive: true, force: true});
}
