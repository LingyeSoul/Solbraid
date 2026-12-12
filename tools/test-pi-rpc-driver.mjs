import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {pathToFileURL} from "node:url";
import {PiRpcDriver, preparePiGatewayAgentDir, PI_WORKDIR_EXTENSION_SOURCE, stripRedundantCwdCd} from "../runtime/pi-rpc-driver.mjs";
import {createAgentConfigStore} from "../runtime/agent-config.mjs";
import {inspectAgentEcosystem, normalizeManagedSkillFrontmatter, parseSkillFrontmatter} from "../runtime/extension-sync.mjs";

const MOCK_CHILD_SOURCE = `
let buf = Buffer.alloc(0);
let state = {
  sessionId: "pi-sess-1",
  sessionFile: "/tmp/pi-sess-1.jsonl",
  model: {provider: "openai", id: "gpt-5", name: "GPT-5", contextWindow: 200000},
  thinkingLevel: "medium",
  steeringMode: "one-at-a-time",
  followUpMode: "one-at-a-time",
};
const seen = {steers: [], followUps: [], uiReplies: [], cleared: 0, compacted: 0, aborted: 0};

function send(obj) {
  process.stdout.write(JSON.stringify(obj) + "\\n");
}

function handle(cmd) {
  const id = cmd.id;
  switch (cmd.type) {
    case "get_state":
      return send({type: "response", id, command: cmd.type, success: true, data: state});
    case "get_available_models":
      return send({type: "response", id, command: cmd.type, success: true, data: {models: [
        {provider: "openai", id: "gpt-5", name: "GPT-5", reasoning: true, contextWindow: 200000},
        {provider: "anthropic", id: "claude-sonnet-4-6", name: "Claude Sonnet 4.6", reasoning: true, contextWindow: 200000},
      ]}});
    case "get_available_thinking_levels":
      return send({type: "response", id, command: cmd.type, success: true, data: {levels: ["off", "low", "medium", "high", "xhigh"]}});
    case "get_commands":
      return send({type: "response", id, command: cmd.type, success: true, data: {commands: [
        {name: "tree", description: "浏览会话树"},
        {name: "compact", description: "压缩上下文"},
        {name: "skill:pua", description: "高绩效文化技能", source: "skill"},
        {name: "skill:compact", description: "与原生命令重名的技能", source: "skill"},
      ]}});
    case "get_session_stats":
      return send({type: "response", id, command: cmd.type, success: true, data: {contextUsage: {tokens: 1234, contextWindow: 200000}}});
    case "set_model":
      state.model = {provider: cmd.provider, id: cmd.modelId, name: cmd.modelId, contextWindow: 200000};
      return send({type: "response", id, command: cmd.type, success: true, data: {model: state.model}});
    case "set_thinking_level":
      state.thinkingLevel = cmd.level;
      return send({type: "response", id, command: cmd.type, success: true, data: {level: cmd.level}});
    case "set_steering_mode":
      state.steeringMode = cmd.mode;
      return send({type: "response", id, command: cmd.type, success: true, data: {mode: cmd.mode}});
    case "set_follow_up_mode":
      state.followUpMode = cmd.mode;
      return send({type: "response", id, command: cmd.type, success: true, data: {mode: cmd.mode}});
    case "set_auto_compaction":
      state.autoCompactionEnabled = Boolean(cmd.enabled);
      return send({type: "response", id, command: cmd.type, success: true, data: {}});
    case "set_auto_retry":
      state.autoRetryEnabled = Boolean(cmd.enabled);
      return send({type: "response", id, command: cmd.type, success: true, data: {}});
    case "fork":
      state.sessionFile = "/tmp/pi-fork-" + cmd.entryId + ".jsonl";
      return send({type: "response", id, command: cmd.type, success: true, data: {text: "forked", cancelled: false}});
    case "get_fork_messages":
      return send({type: "response", id, command: cmd.type, success: true, data: {messages: [{entryId: "e-1", text: "first"}]}});
    case "get_tree":
      return send({type: "response", id, command: cmd.type, success: true, data: {tree: [{id: "e-1"}], leafId: "e-1"}});
    case "get_messages":
      return send({type: "response", id, command: cmd.type, success: true, data: {messages: [{role: "user", content: "hi"}]}});
    case "bash":
      return send({type: "response", id, command: cmd.type, success: true, data: {output: "ran:" + cmd.command + (cmd.excludeFromContext ? ":silent" : ""), exitCode: 0, cancelled: false, truncated: false}});
    case "compact":
      seen.compacted += 1;
      return send({type: "response", id, command: cmd.type, success: true, data: {summary: "已压缩 5 条早期消息"}});
    case "steer":
      seen.steers.push(cmd.message);
      send({type: "response", id, command: cmd.type, success: true, data: {}});
      send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: " [steered:" + cmd.message + "]"}});
      send({type: "agent_end"});
      send({type: "agent_settled"});
      return;
    case "follow_up":
      seen.followUps.push(cmd.message);
      return send({type: "response", id, command: cmd.type, success: true, data: {}});
    case "clear_queue":
      seen.cleared += 1;
      return send({type: "response", id, command: cmd.type, success: true, data: {}});
    case "abort":
      seen.aborted += 1;
      send({type: "response", id, command: cmd.type, success: true, data: {}});
      send({type: "agent_end"});
      send({type: "agent_settled"});
      return;
    case "extension_ui_response":
      seen.uiReplies.push(cmd);
      if (cmd.id === "ui-confirm-1") {
        send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: cmd.confirmed ? "confirmed-ok" : "confirmed-no"}});
        send({type: "agent_end"});
        send({type: "agent_settled"});
      }
      return;
    case "prompt": {
      send({type: "response", id, command: cmd.type, success: true, data: {}});
      if (cmd.message === "wait-for-steer") {
        send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: "working"}});
        return;
      }
      if (cmd.message === "bash-tool") {
        send({type: "tool_execution_start", toolCallId: "tc-bash", toolName: "bash", args: {command: "echo hi"}});
        send({type: "tool_execution_end", toolCallId: "tc-bash", toolName: "bash", isError: false, result: {content: [{type: "text", text: "hi"}], structuredContent: {exit_code: 0}}});
        send({type: "agent_end"});
        send({type: "agent_settled"});
        return;
      }
      if (cmd.message === "ask-confirm") {
        send({type: "extension_ui_request", id: "ui-confirm-1", method: "confirm", title: "确认操作", message: "是否继续？"});
        return;
      }
      if (cmd.message.startsWith("/skill:")) {
        send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: "native:" + cmd.message}});
        send({type: "agent_end"});
        send({type: "agent_settled"});
        return;
      }
      // 显式注入 U+2028 与 U+2029，验证 LF-only Buffer 分帧不会误切 JSON
      const sepDelta = "alpha\\u2028beta\\u2029gamma";
      send({type: "message_update", assistantMessageEvent: {type: "thinking_delta", delta: "plan-step"}});
      send({type: "message_end", message: {role: "assistant", stopReason: "toolUse", usage: {input: 100, output: 50, cacheRead: 20, cacheWrite: 0, totalTokens: 170}}});
      send({type: "tool_execution_start", toolCallId: "tc-1", toolName: "edit", args: {path: "src/app.js"}});
      send({type: "tool_execution_update", toolCallId: "tc-1", partialResult: {content: [{type: "text", text: "patching..."}]}});
      send({type: "tool_execution_end", toolCallId: "tc-1", toolName: "edit", isError: false, result: {content: [{type: "text", text: "done"}], details: {diff: "@@ -1 +1 @@\\n-old\\n+new"}}});
      send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: sepDelta}});
      send({type: "turn_end", message: {usage: {input: 100, output: 50, cacheRead: 20, totalTokens: 170}}});
      send({type: "agent_end"});
      send({type: "agent_settled"});
      return;
    }
    default:
      return send({type: "response", id, command: cmd.type, success: true, data: {}});
  }
}

process.stdin.on("data", chunk => {
  buf = Buffer.concat([buf, chunk]);
  let start = 0;
  while (true) {
    const nl = buf.indexOf(0x0a, start);
    if (nl < 0) break;
    const line = buf.subarray(start, nl).toString("utf8").replace(/\\r$/, "");
    start = nl + 1;
    if (line) handle(JSON.parse(line));
  }
  buf = start < buf.length ? Buffer.from(buf.subarray(start)) : Buffer.alloc(0);
});
`;

async function runTests() {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-pi-test-"));
  const mockScript = path.join(tmpDir, "mock-pi.mjs");
  await fs.writeFile(mockScript, MOCK_CHILD_SOURCE, "utf8");

  // 1. 验证 preparePiGatewayAgentDir 零密钥落盘与软链复用
  const baseAgentDir = path.join(tmpDir, "base-pi-agent");
  const overlayDir = path.join(tmpDir, "overlay-pi-agent");
  await fs.mkdir(baseAgentDir, {recursive: true});
  await fs.writeFile(path.join(baseAgentDir, "settings.json"), '{"theme":"dark"}', "utf8");
  const secretToken = "sk-live-secret-should-never-touch-disk";
  const prepared = await preparePiGatewayAgentDir({
    baseAgentDir,
    overlayDir,
    providerInfo: {id: "prov-1", name: "My Gateway", apiType: "openai-responses", models: ["gpt-5"]},
    gatewayConfig: {port: 49999, token: secretToken},
    sessionId: "s-1",
    modelId: "gpt-5",
  });
  const modelsJsonRaw = await fs.readFile(path.join(prepared.overlayDir, "models.json"), "utf8");
  assert.ok(!modelsJsonRaw.includes(secretToken), "models.json must never contain raw gateway token");
  assert.ok(modelsJsonRaw.includes("SOLBRAID_GATEWAY_TOKEN"), "models.json must reference SOLBRAID_GATEWAY_TOKEN env");
  const linkedSettings = await fs.readFile(path.join(prepared.overlayDir, "settings.json"), "utf8");
  assert.equal(linkedSettings, '{"theme":"dark"}');

  // 2. 冗余 cd 剥离 + 受管 Pi 扩展在 tool_call 阶段改写命令
  const workdir = path.join(tmpDir, "workspace");
  await fs.mkdir(workdir, {recursive: true});
  assert.equal(stripRedundantCwdCd(`cd ${workdir} && git status`, workdir), "git status");
  assert.equal(stripRedundantCwdCd(`cd "${workdir}/" ; pwd`, workdir), "pwd");
  assert.equal(stripRedundantCwdCd(`cd ${workdir} && cd app && pwd`, workdir), "cd app && pwd");
  assert.equal(stripRedundantCwdCd(`cd ${workdir}`, workdir), `cd ${workdir}`, "a lone cd must survive");
  assert.equal(stripRedundantCwdCd("cd /tmp && pwd", workdir), "cd /tmp && pwd", "other directories must survive");

  const extensionFile = path.join(tmpDir, "workdir-extension.mjs");
  await fs.writeFile(extensionFile, PI_WORKDIR_EXTENSION_SOURCE, "utf8");
  const extensionModule = await import(pathToFileURL(extensionFile).href);
  let toolCallHandler = null;
  extensionModule.default({on: (name, handler) => { if (name === "tool_call") toolCallHandler = handler; }});
  assert.ok(toolCallHandler, "the generated Pi extension must register a tool_call handler");
  const toolEvent = {toolName: "bash", input: {command: `cd ${workdir} && git status`}};
  toolCallHandler(toolEvent, {cwd: workdir});
  assert.equal(toolEvent.input.command, "git status", "Pi must execute the command without the redundant cd");
  const untouchedEvent = {toolName: "bash", input: {command: "git status"}};
  toolCallHandler(untouchedEvent, {cwd: workdir});
  assert.equal(untouchedEvent.input.command, "git status");

  // 3. 启动 PiRpcDriver 对接 mock Pi RPC 子进程
  const events = [];
  const driver = new PiRpcDriver({
    agentId: "pi",
    manifest: {launch: {command: process.execPath, args: [mockScript]}},
    env: {...process.env},
    cwd: tmpDir,
    sessionId: "sol-pi-1",
    sessionDir: path.join(tmpDir, "sessions"),
    onEvent: e => events.push(e),
    onPermissionRequest: async () => ({outcome: {outcome: "selected", optionId: "allow"}}),
  });

  await driver.start();
  assert.equal(
    await fs.readFile(path.join(tmpDir, "sessions", "extensions", "solbraid-workdir.js"), "utf8"),
    PI_WORKDIR_EXTENSION_SOURCE,
    "each Pi session must own the managed workdir extension it launches with",
  );
  assert.equal(driver.availableModels.length, 2);
  assert.equal(driver.availableModels[0].modelId, "openai/gpt-5");
  assert.equal(driver.availableCommands.length, 4);
  assert.ok(
    driver.availableCommands.some(command => command.name === "pua" && command.aliases?.[0] === "skill:pua"),
    "skill commands must expose a friendly slash alias",
  );
  assert.ok(
    driver.availableCommands.some(command => command.name === "skill:compact"),
    "skill commands must keep the canonical name when a native command already owns the friendly alias",
  );
  assert.equal(driver.commandAliases.get("pua"), "skill:pua");
  assert.equal(driver.commandAliases.has("compact"), false, "protocol control commands must never be shadowed by a skill alias");
  const skillPrompt = await driver.prompt("sol-pi-1", "/pua do it");
  assert.equal(skillPrompt.text, "native:/skill:pua do it");
  const multilineSkillPrompt = await driver.prompt("sol-pi-1", "/pua\nsecond line");
  assert.equal(multilineSkillPrompt.text, "native:/skill:pua\nsecond line", "skill rewrite must preserve the delimiter after the command");
  const cfgOpts = driver.getConfigOptions();
  assert.ok(cfgOpts.some(o => o.id === "thought_level" && o.currentValue === "medium"));
  assert.ok(cfgOpts.some(o => o.id === "steering_mode" && o.currentValue === "one-at-a-time"));

  // 4. 验证 LF-only 分帧（含 U+2028/U+2029）、思考块、工具 diff 与 usage
  const res1 = await driver.prompt("sol-pi-1", "hello");
  assert.equal(res1.text, "alpha\u2028beta\u2029gamma");
  assert.equal(res1.contextUsage?.used, 1234);
  assert.ok(events.some(e => e.update?.sessionUpdate === "agent_thought_chunk" && e.update.content?.text === "plan-step"));
  assert.ok(events.some(e => e.update?.sessionUpdate === "tool_call_update" && e.update.content?.[0]?.type === "diff" && e.update.content?.[0]?.path === "src/app.js"));
  // 轮内每条模型响应结束都要实时上报上下文占用（整轮结束时再以 get_session_stats 的权威值收敛）
  assert.ok(
    events.some(e => e.update?.sessionUpdate === "usage_update" && e.update.used === 170 && e.update.contextOnly === true && e.update.size === 200000),
    "message_end reports live context usage before the turn settles",
  );

  // 5. 验证运行时原生 steer（中途引导）
  const p2 = driver.prompt("sol-pi-1", "wait-for-steer");
  await new Promise(r => setTimeout(r, 80));
  await driver.steer("/pua switch to plan B");
  const res2 = await p2;
  assert.equal(res2.text, "working [steered:/skill:pua switch to plan B]");

  // 6. 验证 extension_ui_request confirm 双向回调
  const res3 = await driver.prompt("sol-pi-1", "ask-confirm");
  assert.equal(res3.text, "confirmed-ok");

  // 7. 验证 setModel / setConfigOption / compact / followUp / clearQueue / auto_compaction / auto_retry / fork / tree
  await driver.setModel("sol-pi-1", "anthropic/claude-sonnet-4-6");
  assert.equal(driver.currentModelId(), "anthropic/claude-sonnet-4-6");
  await driver.setConfigOption("sol-pi-1", "thought_level", "xhigh");
  assert.equal(driver.getConfigOptions().find(o => o.id === "thought_level")?.currentValue, "xhigh");
  await driver.setConfigOption("sol-pi-1", "auto_compaction", "off");
  assert.equal(driver.getConfigOptions().find(o => o.id === "auto_compaction")?.currentValue, "off");
  await driver.setConfigOption("sol-pi-1", "auto_retry", "off");
  assert.equal(driver.getConfigOptions().find(o => o.id === "auto_retry")?.currentValue, "off");
  await driver.followUp("next step");
  await driver.clearQueue();
  const compactRes = await driver.compact();
  assert.ok(String(compactRes.summary || "").includes("已压缩"));
  const forkMsgs = await driver.getForkMessages();
  assert.equal(forkMsgs.length, 1);
  const forkRes = await driver.forkSession("e-1");
  assert.equal(forkRes.sessionId, "/tmp/pi-fork-e-1.jsonl");
  const tree = await driver.getTree();
  assert.equal(tree.leafId, "e-1");
  const msgs = await driver.getMessages();
  assert.equal(msgs.length, 1);
  const bash1 = await driver.runBash("git status");
  assert.equal(bash1.output, "ran:git status");
  const bash2 = await driver.runBash("pwd", {excludeFromContext: true});
  assert.equal(bash2.output, "ran:pwd:silent");

  await driver.close();

  // 8. 验证 ACP 形状兼容层（agent-hub 以会话方式驱动 Pi）
  const acpEvents = [];
  const acpDriver = new PiRpcDriver({
    agentId: "pi",
    manifest: {launch: {command: process.execPath, args: [mockScript]}},
    env: {...process.env},
    cwd: tmpDir,
    sessionId: "sol-pi-2",
    onEvent: event => acpEvents.push(event),
    onPermissionRequest: async () => ({outcome: {outcome: "selected", optionId: "allow"}}),
  });
  const acpMeta = await acpDriver.newSession(tmpDir, [], []);
  assert.equal(acpMeta.sessionId, "pi-sess-1");
  assert.ok(acpMeta.configOptions.some(option => option.id === "model" && option.options.length === 2), "ACP meta exposes model options");
  assert.ok(
    acpMeta.commands.some(command => command.name === "pua" && command.aliases?.[0] === "skill:pua"),
    "ACP session meta exposes normalized skill commands",
  );
  assert.deepEqual(acpMeta.modes, {availableModes: [], currentModeId: null});
  const blockResult = await acpDriver.prompt("pi-sess-1", [{type: "text", text: "hello"}], {stallTimeoutMs: 20_000});
  assert.equal(blockResult.text, "alpha\u2028beta\u2029gamma");
  assert.equal(blockResult.contextUsage?.used, 1234);
  assert.equal(blockResult.usage.total_tokens, 170);
  const acpSkillResult = await acpDriver.prompt("pi-sess-1", [{type: "text", text: "/pua acp"}], {stallTimeoutMs: 20_000});
  assert.equal(acpSkillResult.text, "native:/skill:pua acp");
  await acpDriver.prompt("pi-sess-1", [{type: "text", text: "bash-tool"}], {stallTimeoutMs: 20_000});
  assert.ok(
    acpEvents.some(event => event.update?.toolCallId === "tc-bash" && event.update?._meta?.terminal_exit?.exit_code === 0),
    "bash completion forwards the terminal exit code",
  );
  const pendingPrompt = acpDriver.prompt("pi-sess-1", [{type: "text", text: "wait-for-steer"}], {stallTimeoutMs: 20_000});
  await new Promise(resolve => setTimeout(resolve, 80));
  await acpDriver.cancel("pi-sess-1", {graceMs: 5000});
  const cancelledResult = await pendingPrompt;
  assert.equal(cancelledResult.stopReason, "cancelled", "ACP cancel resolves the active turn as cancelled");
  acpDriver.close();

  // 9. 验证 agent-config.mjs 支持 Pi（及克隆 ID）且 Codex 包含 .codex/plugins
  const fakeHome = path.join(tmpDir, "fake-home");
  await fs.mkdir(path.join(fakeHome, ".pi", "agent", "extensions"), {recursive: true});
  await fs.mkdir(path.join(fakeHome, ".pi", "agent", "skills", "demo-skill"), {recursive: true});
  await fs.mkdir(path.join(fakeHome, ".pi", "agent", "prompts"), {recursive: true});
  await fs.writeFile(path.join(fakeHome, ".pi", "agent", "settings.json"), JSON.stringify({packages: ["npm:@earendil-works/pi-demo"]}), "utf8");
  await fs.writeFile(path.join(fakeHome, ".pi", "agent", "mcp.json"), JSON.stringify({mcpServers: {demoMcp: {command: "node", args: ["srv.js"], exposure: "direct"}}}), "utf8");
  await fs.writeFile(path.join(fakeHome, ".pi", "agent", "extensions", "my-ext.ts"), "export default function(){}\n", "utf8");
  await fs.writeFile(path.join(fakeHome, ".pi", "agent", "skills", "demo-skill", "SKILL.md"), "---\nname: demo-skill\ndescription: Pi demo skill\n---\nHello\n", "utf8");
  await fs.writeFile(path.join(fakeHome, ".pi", "agent", "prompts", "review.md"), "---\ndescription: Review changes\n---\nReview\n", "utf8");

  const cfgStore = createAgentConfigStore(fakeHome);
  const piCfgList = await cfgStore.list({agentId: "pi", scope: "global"});
  assert.ok(piCfgList.files.some(f => f.file === ".pi/agent/settings.json" && f.exists));
  assert.ok(piCfgList.files.some(f => f.file === ".pi/agent/extensions/my-ext.ts" && f.exists));
  const piCloneCfgList = await cfgStore.list({agentId: "pi_work", scope: "global"});
  assert.ok(piCloneCfgList.files.some(f => f.file === ".pi/agent/mcp.json" && f.exists));
  const codexCfgList = await cfgStore.list({agentId: "codex", scope: "global"});
  assert.ok(codexCfgList.directories.includes(".codex/plugins"));

  // 10. 验证 inspectAgentEcosystem 完整发现 Pi 技能、MCP、扩展包、本地扩展与提示词模板
  const piEco = await inspectAgentEcosystem({agentId: "pi", cwd: tmpDir, home: fakeHome});
  assert.ok(piEco.skills.some(s => s.name === "demo-skill"));
  assert.ok(piEco.mcpServers.some(m => m.name === "demoMcp" && m.exposure === "direct"));
  assert.ok(piEco.piPackages.some(p => p.source === "npm:@earendil-works/pi-demo"));
  assert.ok(piEco.piExtensions.some(e => e.name === "my-ext.ts"));
  assert.ok(piEco.piPrompts.some(p => p.name === "review"));

  // 10. Managed skill descriptions containing ": " must be repaired to valid YAML so Pi can register /skill:<name>
  const managedRoot = path.join(fakeHome, ".galiais", "extensions");
  const brokenSkillDir = path.join(managedRoot, "skills", "pua");
  const brokenDescription = "Use for coaching. Triggers include: try harder, retry, evidence";
  await fs.mkdir(brokenSkillDir, {recursive: true});
  await fs.writeFile(
    path.join(brokenSkillDir, "SKILL.md"),
    `---\nname: pua\ndescription: ${brokenDescription}\n---\n\n# Body\n`,
    "utf8",
  );
  assert.equal(await normalizeManagedSkillFrontmatter(brokenSkillDir, managedRoot), true);
  const repairedRaw = await fs.readFile(path.join(brokenSkillDir, "SKILL.md"), "utf8");
  assert.ok(repairedRaw.includes(`description: ${JSON.stringify(brokenDescription)}`), "managed skill descriptions must be YAML-quoted");
  const repaired = parseSkillFrontmatter(repairedRaw, "fallback");
  assert.equal(repaired.name, "pua");
  assert.equal(repaired.description, brokenDescription);
  assert.equal(await normalizeManagedSkillFrontmatter(brokenSkillDir, managedRoot), false, "frontmatter repair must be idempotent");

  // Inline YAML comments must survive repair without becoming part of the scalar value.
  const commentedSkillDir = path.join(managedRoot, "skills", "commented");
  const commentedDescription = "Needs quoting: yes";
  await fs.mkdir(commentedSkillDir, {recursive: true});
  await fs.writeFile(
    path.join(commentedSkillDir, "SKILL.md"),
    `---\nname: commented\ndescription: ${commentedDescription} # keep this note\n---\n\n# Body\n`,
    "utf8",
  );
  assert.equal(await normalizeManagedSkillFrontmatter(commentedSkillDir, managedRoot), true);
  const commentedRaw = await fs.readFile(path.join(commentedSkillDir, "SKILL.md"), "utf8");
  assert.ok(
    commentedRaw.includes(`description: ${JSON.stringify(commentedDescription)} # keep this note`),
    "inline YAML comments must stay outside the quoted scalar",
  );
  const commented = parseSkillFrontmatter(commentedRaw, "fallback");
  assert.equal(commented.description, commentedDescription);
  assert.equal(await normalizeManagedSkillFrontmatter(commentedSkillDir, managedRoot), false, "comment repair must be idempotent");
  assert.equal(parseSkillFrontmatter("---\nname: demo # note\ndescription: hello\n---\n\n# Body\n", "fallback").name, "demo");

  // 11. 回归校验：agent-hub.mjs 中 agents/install 与 agents/uninstall 不得与外层 handleRequest 重复抢锁自死锁
  const hubSrc = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
  const installCaseIdx = hubSrc.indexOf('case "agents/install":');
  const uninstallCaseIdx = hubSrc.indexOf('case "agents/uninstall":');
  const cliStatusIdx = hubSrc.indexOf('case "cli/status":');
  assert.ok(installCaseIdx > 0 && uninstallCaseIdx > installCaseIdx && cliStatusIdx > uninstallCaseIdx);
  const installCaseBody = hubSrc.slice(installCaseIdx, uninstallCaseIdx);
  const uninstallCaseBody = hubSrc.slice(uninstallCaseIdx, cliStatusIdx);
  assert.ok(!installCaseBody.includes("if (packageOperation) throw"), "agents/install must not self-deadlock on outer packageOperation");
  assert.ok(!uninstallCaseBody.includes("if (packageOperation) throw"), "agents/uninstall must not self-deadlock on outer packageOperation");
  assert.ok(installCaseBody.includes("DOWNLOADABLE_AGENT_IDS"), "agents/install must stay scoped to downloadable agents");
  assert.ok(hubSrc.includes("path.dirname(process.execPath)"), "EXTRA_BINS must include node/npm execPath directory");

  await fs.rm(tmpDir, {recursive: true, force: true});
  console.log("test-pi-rpc-driver: ALL PASSED");
}

runTests().catch(err => {
  console.error("test-pi-rpc-driver FAILED:", err);
  process.exit(1);
});
