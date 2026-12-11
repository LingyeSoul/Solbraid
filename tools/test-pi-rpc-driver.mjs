import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {execFileSync} from "node:child_process";
import {PiRpcDriver} from "../runtime/pi-rpc-driver.mjs";

const PI_BIN = process.env.SOLBRAID_PI_BIN || "pi";
try {
  execFileSync(PI_BIN, ["--version"], {stdio: "ignore"});
} catch {
  console.log("pi-rpc-driver: skipped (pi is not installed)");
  process.exit(0);
}

const root = fs.mkdtempSync(path.join(os.tmpdir(), "pi-rpc-driver-"));
const agentDir = path.join(root, "agent");
const project = path.join(root, "project");
fs.mkdirSync(agentDir, {recursive: true});
fs.mkdirSync(project, {recursive: true});

let turn = 0;
const requests = [];
const server = http.createServer((req, res) => {
  const chunks = [];
  req.on("data", chunk => chunks.push(chunk));
  req.on("end", () => {
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    requests.push(body);
    turn++;
    res.writeHead(200, {"content-type": "text/event-stream; charset=utf-8"});
    const frame = data => `data: ${JSON.stringify(data)}\n\n`;
    const messages = Array.isArray(body.messages) ? body.messages : [];
    const lastUser = [...messages].reverse().find(message => message.role === "user");
    const lastUserText = JSON.stringify(lastUser?.content ?? "");
    const wantsEditSmoke = lastUserText.includes("edit smoke");
    const editRan = messages.some(message => message.role === "tool" && message.tool_call_id === "call_smoke_edit");
    const wantsCancel = lastUserText.includes("cancel-smoke");
    if (wantsEditSmoke) {
      if (!editRan) {
        res.write(frame({
          id: "ce",
          object: "chat.completion.chunk",
          choices: [{
            index: 0,
            delta: {tool_calls: [{index: 0, id: "call_smoke_edit", type: "function", function: {name: "edit", arguments: JSON.stringify({path: "target.txt", edits: [{oldText: "old line", newText: "new line"}]})}}]},
            finish_reason: "tool_calls",
          }],
          usage: {prompt_tokens: 10, completion_tokens: 3, total_tokens: 13},
        }));
      } else {
        res.write(frame({id: "c3", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: "EDIT_OK"}, finish_reason: "stop"}], usage: {prompt_tokens: 20, completion_tokens: 4, total_tokens: 24}}));
      }
      res.end("data: [DONE]\n\n");
      return;
    }
    if (wantsCancel) {
      res.write(frame({id: "cc", object: "chat.completion.chunk", choices: [{index: 0, delta: {content: "PARTIAL"}, finish_reason: null}]}));
      setTimeout(() => { try { res.end(); } catch {} }, 8000).unref?.();
      return;
    }
    if (turn === 1) {
      res.write(frame({id: "c1", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant", reasoning_content: "需要先执行命令"}, finish_reason: null}]}));
      res.write(frame({
        id: "c1",
        object: "chat.completion.chunk",
        choices: [{
          index: 0,
          delta: {tool_calls: [{index: 0, id: "call_smoke_1", type: "function", function: {name: "bash", arguments: JSON.stringify({command: "printf SMOKE"})}}]},
          finish_reason: "tool_calls",
        }],
        usage: {prompt_tokens: 10, completion_tokens: 3, total_tokens: 13},
      }));
    } else {
      res.write(frame({id: "c2", object: "chat.completion.chunk", choices: [{index: 0, delta: {role: "assistant"}, finish_reason: null}]}));
      res.write(frame({
        id: "c2",
        object: "chat.completion.chunk",
        choices: [{index: 0, delta: {content: "SMOKE_OK"}, finish_reason: "stop"}],
        usage: {prompt_tokens: 20, completion_tokens: 4, total_tokens: 24},
      }));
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
fs.writeFileSync(path.join(agentDir, "settings.json"), JSON.stringify({
  defaultProvider: "fixture",
  defaultModel: "fixture-model",
}, null, 2));

const events = [];
const driver = new PiRpcDriver({
  agentId: "pi",
  manifest: {
    id: "pi",
    name: "Pi",
    launch: {
      command: PI_BIN,
      args: ["--mode", "rpc", "--approve", "--no-extensions", "--no-mcp", "--no-skills", "--no-prompt-templates"],
    },
  },
  env: {...process.env, PI_CODING_AGENT_DIR: agentDir, HOME: root},
  cwd: project,
  sessionId: "drv",
  onEvent: event => events.push(event),
});
try {
  await driver.start();
  const meta = await driver.newSession(project);
  assert.ok(meta.sessionId, "newSession returns a Pi session id");
  assert.ok(meta.configOptions.some(option => option.id === "model"), "session meta exposes the model catalog");
  await driver.setModel(meta.sessionId, "fixture/fixture-model");
  const result = await driver.prompt(meta.sessionId, [{type: "text", text: "run smoke"}], {stallTimeoutMs: 20_000});
  assert.equal(result.stopReason, "end_turn");
  const text = events
    .filter(event => event.update?.sessionUpdate === "agent_message_chunk")
    .map(event => event.update.content.text)
    .join("");
  assert.equal(text, "SMOKE_OK");
  const toolEvents = events.filter(event => ["tool_call", "tool_call_update"].includes(event.update?.sessionUpdate));
  assert.ok(toolEvents.some(event => event.update.rawInput?.command === "printf SMOKE"), "tool start carries bash args");
  assert.ok(toolEvents.some(event => event.update.status === "completed"), "tool completion is emitted");
  assert.ok(toolEvents.some(event => event.update._meta?.terminal_exit?.exit_code === 0), "bash exit code is forwarded");
  assert.ok(events.some(event => event.update?.sessionUpdate === "agent_thought_chunk" && event.update.content.text.includes("需要先执行命令")), "thinking deltas stream");
  assert.ok(result.usage && result.usage.total_tokens > 0, "usage is accumulated");
  fs.writeFileSync(path.join(project, "target.txt"), "alpha\nold line\nomega\n");
  const editResult = await driver.prompt(meta.sessionId, [{type: "text", text: "edit smoke"}], {stallTimeoutMs: 20_000});
  assert.equal(editResult.stopReason, "end_turn");
  const editEnd = events.find(event => event.update?.sessionUpdate === "tool_call_update" && event.update.toolCallId === "call_smoke_edit");
  const editDiff = editEnd?.update?.content?.find(block => block.type === "diff");
  assert.ok(editDiff, "pi edit completion carries a diff block");
  assert.equal(editDiff.path, "target.txt");
  assert.ok(editDiff.diff.includes("-old line") && editDiff.diff.includes("+new line"), "pi edit diff uses the unified patch");
  assert.equal(fs.readFileSync(path.join(project, "target.txt"), "utf8"), "alpha\nnew line\nomega\n");
  const state = await driver.request("get_state");
  assert.equal(state.sessionId, meta.sessionId, "the RPC session id is stable");
  driver.close();
  await new Promise(resolve => setTimeout(resolve, 1200));

  const resumedEvents = [];
  const resumedDriver = new PiRpcDriver({
    agentId: "pi",
    manifest: {
      id: "pi",
      name: "Pi",
      launch: {
        command: PI_BIN,
        args: ["--mode", "rpc", "--approve", "--no-extensions", "--no-mcp", "--no-skills", "--no-prompt-templates"],
      },
    },
    env: {...process.env, PI_CODING_AGENT_DIR: agentDir, HOME: root},
    cwd: project,
    sessionId: "drv",
    onEvent: event => resumedEvents.push(event),
  });
  try {
    await resumedDriver.start({resumeSessionId: meta.sessionId});
    const resumed = await resumedDriver.resumeSession(meta.sessionId, project);
    assert.equal(resumed.sessionId, meta.sessionId, "resumeSession keeps the native session");
    const messages = await resumedDriver.request("get_messages");
    assert.ok(
      Array.isArray(messages?.messages) && messages.messages.some(message => message.role === "user" && JSON.stringify(message.content).includes("run smoke")),
      "resuming the Pi session restores persisted messages",
    );

    const cancelRun = resumedDriver.prompt(meta.sessionId, [{type: "text", text: "cancel-smoke"}], {stallTimeoutMs: 20_000});
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline && !resumedEvents.some(event => event.update?.sessionUpdate === "agent_message_chunk" && event.update.content.text === "PARTIAL")) {
      await new Promise(resolve => setTimeout(resolve, 50));
    }
    assert.ok(resumedEvents.some(event => event.update?.sessionUpdate === "agent_message_chunk" && event.update.content.text === "PARTIAL"), "cancel test streamed a partial reply");
    await resumedDriver.cancel(meta.sessionId, {graceMs: 3000});
    const cancelled = await cancelRun;
    assert.equal(cancelled.stopReason, "cancelled", "cancel resolves the active turn");
  } finally {
    resumedDriver.close();
  }
  console.log("pi-rpc-driver: ok");
} finally {
  driver.close();
  await new Promise(resolve => server.close(resolve));
  fs.rmSync(root, {recursive: true, force: true});
}
