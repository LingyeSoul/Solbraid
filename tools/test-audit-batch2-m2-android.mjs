import assert from "node:assert/strict";
import {randomUUID} from "node:crypto";
import {resolveProfilePaths} from "../runtime/profile-manager.mjs";
import {profileSessionDirectory} from "../runtime/session-images.mjs";
import {spawn} from "node:child_process";
import {once, EventEmitter} from "node:events";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {testClaudeTurnLifecycle} from "./test-claude-turn-lifecycle.mjs";

import {interruptClaudeTurn} from "../runtime/claude-turn-lifecycle.mjs";

await testClaudeTurnLifecycle();
for (const interrupt of [async () => false, async () => true, async () => { throw Error("disconnected"); }]) {
  const session = {busy: true, turnFinished: new Promise(() => {}), remoteTransport: {interrupt}};
  await assert.rejects(interruptClaudeTurn(session, {
    acknowledgementMs: 10, graceMs: 10, closeSession: assert.fail, onClosed: assert.fail,
  }), /中断未确认/);
  assert.equal(session.busy, true);
}
const home = await fs.mkdtemp(path.join(os.tmpdir(), "m2-android-"));
const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url))], {
  env: {...process.env, HOME: home, SOLBRAID_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")},
  stdio: ["pipe", "pipe", "inherit"],
});
const closed = once(child, "close");
const replies = new EventEmitter();
createInterface({input: child.stdout}).on("line", line => {
  const frame = JSON.parse(line);
  replies.emit(String(frame.id ?? frame.method), frame);
});
let seq = 0;
async function rpc(method, params) {
  const id = ++seq;
  const receipt = once(replies, String(id), {signal: AbortSignal.timeout(15000)});
  child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  const [frame] = await receipt;
  if (frame.error) throw Error(frame.error.message);
  return frame.result;
}
try {
  const agentId = "antigravity";
  await rpc("initialize", {});
  await rpc("hub/configure", {manifests: [{id: agentId, name: "Fixture"}]});
  const dir = profileSessionDirectory(resolveProfilePaths(agentId, {baseHome: home}));
  const sessionId = randomUUID();
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(dir, sessionId + ".json"), JSON.stringify({id: sessionId, agentId, cwd: home, updatedAt: 1,
    messages: [{id: "first", role: "user", text: "one"}, {id: "second", role: "agent", text: "two"}]}));
  const args = {agentId, sessionId};
  const before = await rpc("sessions/list", {});
  await assert.rejects(rpc("sessions/fork", {...args, upToMessageId: "expired"}), /历史节点未找到/);
  assert.deepEqual(await rpc("sessions/list", {}), before);
  const branch = await rpc("sessions/fork", {...args, upToMessageId: "first"});
  const stored = JSON.parse(await fs.readFile(path.join(dir, branch.session.id + ".json"), "utf8"));
  assert.deepEqual(stored.messages.map(message => message.id), ["first"]);
  assert.ok((await rpc("sessions/fork", args)).session.id);
  const terminal = once(replies, "sessions/completed", {signal: AbortSignal.timeout(8000)});
  terminal.catch(() => {});
  const prompt = rpc("sessions/prompt", {...args, async: true, text: "cancel during setup"});
  const cancel = rpc("sessions/cancel", args);
  const [result] = await Promise.allSettled([prompt]);
  await cancel;
  if (result.status === "rejected") assert.match(result.reason.message, /已取消发送/);
  else {
    const [event] = await terminal;
    assert.equal(event.params.turnId, result.value.turnId);
    assert.equal(event.params.stopReason, "cancelled");
  }
  console.log("Claude lifecycle, targeted fork rejection and preparing Hub cancellation passed");
} finally {
  child.kill();
  await closed;
  await fs.rm(home, {recursive: true, force: true});
}
