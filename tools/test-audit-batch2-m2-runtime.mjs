import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import http from "node:http";
import path from "node:path";
import {spawn} from "node:child_process";
import {once, EventEmitter} from "node:events";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {randomUUID} from "node:crypto";
import {resolveProfilePaths, copySessionAcrossProfiles, extractPortableTranscript} from "../runtime/profile-manager.mjs";
import {profileSessionDirectory, persistSessionImages, promptWithSessionImages, expandSessionImageReferences} from "../runtime/session-images.mjs";

const home = await fs.mkdtemp(path.join(os.tmpdir(), "m2-runtime-"));
const opts = {baseHome: home, profilesRoot: path.join(home, "profiles")};
const directory = id => profileSessionDirectory(resolveProfilePaths(id, opts));
const img = {mimeType: "image/png", base64: Buffer.from("image").toString("base64")};
const sourceSessionId = randomUUID();
const srcId = "ag_fixture";
const dstId = "ag_target";
const copy = overrides => copySessionAcrossProfiles({...opts, sourceBaseEngineId: "antigravity",
  targetBaseEngineId: "antigravity", sourceProfileId: srcId, targetProfileId: dstId, sourceSessionId, ...overrides});
const json = async file => JSON.parse(await fs.readFile(file, "utf8"));

async function imagesAndCopies() {
  const common = resolveProfilePaths("antigravity", opts).sessionsDir;
  const body = refs => ({contents: [{role: "user", parts: [{text: promptWithSessionImages("", refs)}]}]});
  for (const root of [directory("antigravity"), directory(srcId)]) {
    const refs = await persistSessionImages(root, Array(9).fill(img));
    assert.equal((await expandSessionImageReferences(body(refs), root, common)).contents[0].parts.filter(p => p.inlineData).length, 9);
    await assert.rejects(expandSessionImageReferences(body([...refs, refs[0]]), root, common), /数量/);
  }
  const legacy = await persistSessionImages(common, [{...img, base64: "b2xk"}]);
  assert.equal((await expandSessionImageReferences(body(legacy), directory(srcId), common)).contents[0].parts.at(-1).inlineData.data, "b2xk");
  const refs = await persistSessionImages(directory(srcId), [img]);
  await assert.rejects(expandSessionImageReferences(body(refs), directory(dstId), common), /找不到/);
  const file = path.join(directory(srcId), sourceSessionId + ".json");
  const messages = [{role: "user", text: promptWithSessionImages("question", refs), images: refs, imageCount: 1},
    ...["agent", "model", "assistant"].map(role => ({role, text: role + " reply"}))];
  await fs.writeFile(file, JSON.stringify({messages}));
  const bridge = await copy({mode: "bridge"});
  assert.deepEqual((await json(path.join(directory(dstId), bridge.newSessionId + ".json"))).messages.map(m => m.role), ["user","agent","agent","agent"]);
  for (const m of messages) assert.ok(bridge.bridgePrompt.includes(m.text));
  const pending = await copy({targetBaseEngineId: "codex", targetProfileId: "codex"});
  assert.equal(pending.requiresCreation, true);
  assert.equal(pending.newSessionId, undefined);
  const clean = await json((await copy({includeImages: false})).targetFile);
  assert.equal(clean.messages[0].images, undefined);
  assert.equal(clean.messages[0].imageCount, 0);
  assert.equal(clean.messages[0].text.trim(), "question");
  const clone = await json((await copy({})).targetFile);
  const ref = clone.messages[0].images[0];
  assert.equal(path.dirname(ref.path), path.join(directory(dstId), ".images"));
  const oldClone = "ag_oldcopy";
  await fs.mkdir(directory(oldClone), {recursive: true});
  await fs.writeFile(path.join(directory(oldClone), sourceSessionId + ".json"), JSON.stringify({
    copiedFrom: {profileId: srcId, sessionId: sourceSessionId}, messages,
  }));
  const repaired = await json((await copy({sourceProfileId: oldClone})).targetFile);
  assert.equal(repaired.messages[0].images[0].path, ref.path);
  await fs.writeFile(file, "not JSON");
  await assert.rejects(copy({}), SyntaxError);
  await fs.writeFile(file, '{"messages":[]}');
  assert.equal((await extractPortableTranscript({...opts, baseEngineId: "antigravity", profileId: srcId, sessionId: sourceSessionId})).turns.length, 0);
  await assert.rejects(copy({targetBaseEngineId: "claude", targetProfileId: "claude"}), /没有可迁移/);
  await fs.rm(resolveProfilePaths(srcId, opts).root, {force: true, recursive: true});
  assert.equal((await fs.readFile(ref.path)).toString("base64"), img.base64);
  await assert.rejects(copy({}), /ENOENT/);
  const projectDir = path.join(home, ".claude/projects/fixture");
  await fs.mkdir(projectDir, {recursive: true});
  const attachment = path.join(projectDir, "test-image.png");
  await fs.writeFile(attachment, Buffer.from("iVBORw0KGgo=", "base64"));
  const content = [{type: "text", text: "hello [Image #1]"}, {type: "tool_result", content: [{type: "image", source: {type: "base64", data: img.base64}}]}];
  content.push({type: "image", source: {type: "file", path: attachment, media_type: "image/png"}});
  await fs.writeFile(path.join(projectDir, sourceSessionId + ".jsonl"), JSON.stringify({sessionId: sourceSessionId, message: {content}}));
  const claude = {sourceBaseEngineId: "claude", sourceProfileId: "claude", targetBaseEngineId: "claude", targetProfileId: "cl_fixture"};
  const stripped = await json((await copy({...claude, includeImages: false})).targetFile);
  assert.deepEqual(stripped.message.content, [{type: "text", text: "hello "}, {type: "tool_result", content: []}]);
  const copied = (await json((await copy(claude)).targetFile)).message.content;
  assert.deepEqual(copied.slice(0, 2), content.slice(0, 2));
  const ownPath = copied[2].source.path;
  assert.equal(path.dirname(ownPath), path.join(directory("cl_fixture"), ".images"));
  await fs.unlink(attachment);
  assert.equal((await fs.readFile(ownPath)).toString("base64"), "iVBORw0KGgo=");
}

async function geminiGateway() {
  const received = [];
  const upstream = http.createServer(async (req, res) => {
    let body = "";
    for await (const chunk of req) body += chunk;
    received.push(JSON.parse(body));
    res.writeHead(200, {"content-type": "application/json"});
    res.end('{"totalTokens":9}');
  });
  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");
  const gateway = spawn(process.execPath, [fileURLToPath(new URL("../runtime/provider-gateway.mjs", import.meta.url))], {
    env: {...process.env, HOME: home}, stdio: ["pipe", "pipe", "inherit"],
  });
  const closed = once(gateway, "close");
  const lines = createInterface({input: gateway.stdout})[Symbol.asyncIterator]();
  let id = 0;
  async function rpc(method, params) {
    gateway.stdin.write(JSON.stringify({id: ++id, method, params}) + "\n");
    const packet = JSON.parse((await lines.next()).value);
    assert.equal(packet.id, id);
    assert.equal(packet.error, undefined);
    return packet.result;
  }
  try {
    const {port, token} = await rpc("initialize", {});
    await rpc("providers/sync", {providers: [{id: "fixture", name: "fixture", protocol: "google_gemini",
      baseUrl: "http://127.0.0.1:" + upstream.address().port}]});
    const request = (scope, refs) => fetch("http://127.0.0.1:" + port + "/gemini/fixture/sid/test" + scope +
      "/v1beta/models/demo:countTokens?key=" + token, {
      method: "POST", headers: {"content-type": "application/json"}, signal: AbortSignal.timeout(5000),
      body: JSON.stringify({contents: [{role: "user", parts: [{text: promptWithSessionImages("", refs)}]}]}),
    });
    const refs = await persistSessionImages(directory("antigravity"), Array(9).fill(img));
    const res = await request("", refs);
    assert.equal(res.status, 200, await res.text());
    assert.equal(received[0].contents[0].parts.filter(p => p.inlineData?.data === img.base64).length, 9);
    const scoped = "/profile/ag_" + randomUUID().slice(0, 8) + "/effort/high";
    assert.ok(!(await request(scoped, refs)).ok, "A clone must not resolve another agent's private blobs");
    const common = resolveProfilePaths("antigravity", opts).sessionsDir;
    const legacy = await persistSessionImages(common, [{...img, base64: "b2xk"}]);
    const migrated = await request(scoped, legacy);
    assert.equal(migrated.status, 200, await migrated.text());
    assert.equal(received.length, 2);
  } finally {
    gateway.kill();
    upstream.closeAllConnections();
    await Promise.all([closed, new Promise(resolve => upstream.close(resolve))]);
  }
}

async function hubTurns() {
  const cli = path.join(home, ".galiais/cli/antigravity");
  const release = {id: "antigravity", release: "99.0.0-00000000", version: "99.0.0"};
  const dir = path.join(cli, "versions", release.release);
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(cli, "active.json"), JSON.stringify(release));
  await fs.writeFile(path.join(dir, "release.json"), JSON.stringify(release));
  await fs.writeFile(path.join(dir, "agy"), "#!" + process.execPath + "\n" + String.raw`
if (process.argv.includes("--version")) process.exit(0);
const send = frame => console.log(JSON.stringify(frame));
require("node:readline").createInterface({input: process.stdin}).on("line", line => {
  const {id, method, params} = JSON.parse(line);
  const chunk = text => send({method: "session/update", params: {sessionId: "remote", update: {
    sessionUpdate: "agent_message_chunk", content: {type: "text", text}}}});
  if (method === "session/cancel") return;
  if (method === "session/prompt") {
    if (params.prompt[0].text === "hang") {
      process.on("SIGTERM", () => {
        chunk("late-frame");
        send({id: 99, method: "session/request_permission", params: {sessionId: "remote", options: [], toolCall: {title: "late-frame"}}});
        // Remain alive until the driver escalates to SIGKILL.
      });
      chunk("ready:" + process.pid);
      return;
    }
    if (params.prompt[0].text === "fail") return send({id, error: {code: -1, message: "fixture failure"}});
    chunk("clean:" + process.pid);
  }
  const meta = {sessionId: "remote", models: {currentModelId: "demo", availableModels: [{modelId: "demo", name: "demo"}]}};
  const result = method === "initialize" ? {protocolVersion: 1, agentCapabilities: {loadSession: true}} :
    method === "session/prompt" ? {stopReason: "end_turn"} : meta;
  send({id, result});
});`, {mode: 0o700});
  const pluginDir = path.join(home, ".galiais/plugins/local.m2-hook");
  await fs.mkdir(pluginDir, {recursive: true});
  await fs.writeFile(path.join(pluginDir, "solbraid-plugin.json"), JSON.stringify({
    manifestVersion: "1.0.0", apiVersion: ">=1.0.0 <2.0.0", id: "local.m2-hook", name: "Fixture",
    version: "1.0.0", kind: "local", executionTier: "trusted-in-process", entrypoint: "index.mjs",
    capabilities: {required: ["hooks.prompt"], optional: []},
  }));
  await fs.writeFile(path.join(pluginDir, "index.mjs"), `export function activate(ctx) {
    ctx.hooks.onAfterResponse(async () => {
      await new Promise(resolve => setTimeout(resolve, 150));
      return {notice: "hook finished"};
    });
  }`);
  const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url))], {
    env: {...process.env, HOME: home, SOLBRAID_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")}, stdio: ["pipe", "pipe", "inherit"]});
  const closed = once(child, "close");
  const bus = new EventEmitter();
  let seq = 0;
  const frames = [];
  createInterface({input: child.stdout}).on("line", line => {
    const frame = JSON.parse(line);
    frames.push(frame);
    bus.emit(String(frame.id ?? frame.method), frame);
  });
  const wait = async key => (await once(bus, key, {signal: AbortSignal.timeout(20000)}))[0];
  const rpc = async (method, params) => {
    const id = ++seq;
    const reply = wait(String(id));
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
    const frame = await reply;
    if (frame.error) throw new Error(frame.error.message);
    return frame.result;
  };
  try {
    const agentId = "antigravity";
    await rpc("initialize", {});
    await rpc("hub/configure", {manifests: [{id: agentId, name: "Fixture"}]});
    const {session} = await rpc("sessions/create", {agentId, cwd: home});
    const args = {agentId, sessionId: session.id};
    const prompt = text => rpc("sessions/prompt", {...args, async: true, text});
    const ready = new Promise(resolve => {
      const listener = frame => {
        const text = frame.params?.update?.content?.text;
        if (text?.startsWith("ready:")) { bus.off("agent/event", listener); resolve(Number(text.slice(6))); }
      };
      bus.on("agent/event", listener);
    });
    await prompt("hang");
    const oldPid = await Promise.race([ready, wait("sessions/failed").then(f => { throw Error(f.params.message); })]);
    const cancelled = wait("sessions/completed");
    await rpc("sessions/cancel", args);
    assert.equal((await cancelled).params.stopReason, "cancelled");
    assert.ok(frames.some(frame => frame.params?.text?.includes("hook finished")));
    assert.throws(() => process.kill(oldPid, 0), {code: "ESRCH"});
    const completed = wait("sessions/completed");
    const syncReply = rpc("sessions/prompt", {...args, text: "next"});
    const next = (await completed).params;
    assert.match(next.text, /^clean:[0-9]+$/);
    assert.notEqual(next.text, "clean:" + oldPid);
    const failed = wait("sessions/failed");
    await prompt("fail");
    assert.equal((await syncReply).text, next.text);
    assert.match((await failed).params.message, /fixture failure/);
    const final = wait("sessions/completed");
    await prompt("after failure");
    await final;
    const record = await json(path.join(directory(agentId), session.id + ".json"));
    assert.ok(!JSON.stringify(record).includes("late-frame"));
    assert.ok(!JSON.stringify(frames).includes("late-frame"));
  } finally { child.stdin.end(); child.kill(); await closed; }
}

try {
  await imagesAndCopies();
  await geminiGateway();
  await hubTurns();
  console.log("M2 Runtime: driver isolation, terminal handoff, image routing, transcript and native copy checks passed");
} finally { await fs.rm(home, {recursive: true, force: true}); }
