import assert from "node:assert/strict";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {DatabaseSync} from "node:sqlite";
import {
  listAntigravitySubagents,
  resolveAntigravitySubagentByHint,
  readAntigravityNativeTranscript,
} from "../runtime/history-search.mjs";
import {
  inspectClaudeSubagentDiskMetadata,
  listClaudeSubagentsMerged,
  getClaudeSubagentMessagesMerged,
} from "../runtime/claude-subagents.mjs";

const tmpRoot = await fsp.mkdtemp(path.join(os.tmpdir(), "solbraid-subagent-test-"));

async function writeTranscript(baseDir, convId, lines) {
  const dir = path.join(baseDir, convId, ".system_generated", "logs");
  await fsp.mkdir(dir, {recursive: true});
  await fsp.writeFile(
    path.join(dir, "transcript.jsonl"),
    lines.map(l => JSON.stringify(l)).join("\n") + "\n",
    "utf8",
  );
}

try {
  // =========================================================================
  // 1. Antigravity: parent transcript + DB + ISO timestamps + parallel roles + rotated session recovery
  // =========================================================================
  const agyHome = path.join(tmpRoot, "agy-home");
  const agyRoot = path.join(agyHome, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  await fsp.mkdir(brainRoot, {recursive: true});

  const parentOld = "60b650e0-6ae1-4f38-be9a-81defb8f12b4";
  const parentRotated = "8c4c8b82-3e50-4d41-b21f-bf6794d9f0b0";
  const childTier = "aac7be70-9abe-412f-b931-6dc17467b3de";
  const childRuntime = "4c3b5f4f-cce0-49f1-b6a6-a4676e6802ac";
  const childKotlin = "691a0d70-3906-44ed-8850-18f38a7748b9";

  const dbPath = path.join(agyRoot, "conversation_summaries.db");
  const db = new DatabaseSync(dbPath);
  db.exec(`
    CREATE TABLE conversation_summaries (
      conversation_id TEXT PRIMARY KEY,
      parent_conversation_id TEXT,
      title TEXT,
      preview TEXT,
      status TEXT,
      step_count INTEGER,
      last_modified_time TEXT,
      agent_name TEXT,
      workspace_uris TEXT
    );
  `);
  const insert = db.prepare(`
    INSERT INTO conversation_summaries
    (conversation_id, parent_conversation_id, title, preview, status, step_count, last_modified_time, agent_name, workspace_uris)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
  `);
  insert.run(childTier, parentOld, "", "", "DONE", 24, "2026-12-10 11:02:39.035766774+00:00", "research", "/workspace");
  insert.run(childRuntime, parentOld, "", "", "DONE", 59, "2026-12-10 11:03:06.890357285+00:00", "research", "/workspace");
  insert.run(childKotlin, parentOld, "", "", "DONE", 41, "2026-12-10 11:01:48.141475283+00:00", "research", "/workspace");
  db.close();

  const promptTier = "Trace TWO areas thoroughly in /workspace/Solbraid/runtime/account-pool.mjs for subscription tier.";
  const promptRuntime = "Perform a deep, high-signal security and correctness audit of ALL uncommitted changes in /workspace/Solbraid/runtime/.";
  const promptKotlin = "Perform a deep, high-signal correctness, stability, and UI audit of ALL uncommitted Android Kotlin files.";

  await writeTranscript(brainRoot, parentOld, [
    {
      step_index: 20,
      source: "MODEL",
      type: "PLANNER_RESPONSE",
      created_at: "2026-12-10T10:45:12Z",
      tool_calls: [
        {name: "invoke_subagent", args: {Role: JSON.stringify("Tier & Account-Switch Tracer"), TypeName: JSON.stringify("research"), Prompt: JSON.stringify(promptTier)}},
        {name: "invoke_subagent", args: {Role: JSON.stringify("Runtime & Shell Auditor"), TypeName: JSON.stringify("research"), Prompt: JSON.stringify(promptRuntime)}},
        {name: "invoke_subagent", args: {Role: JSON.stringify("Android Kotlin Auditor"), TypeName: JSON.stringify("research"), Prompt: JSON.stringify(promptKotlin)}},
      ],
    },
    {step_index: 21, source: "MODEL", type: "GENERIC", created_at: "2026-12-10T10:45:53Z", content: `Created At: 2026-12-10T10:45:53Z\nCompleted At: 2026-12-10T10:46:05Z\nCreated the following subagent:\n{\n  "conversationId": "${childTier}"\n}`},
    {step_index: 22, source: "MODEL", type: "GENERIC", created_at: "2026-12-10T10:45:59Z", content: `Created At: 2026-12-10T10:45:59Z\nCompleted At: 2026-12-10T10:46:05Z\nCreated the following subagent:\n{\n  "conversationId": "${childRuntime}"\n}`},
    {step_index: 23, source: "MODEL", type: "GENERIC", created_at: "2026-12-10T10:46:04Z", content: `Created At: 2026-12-10T10:46:04Z\nCompleted At: 2026-12-10T10:46:05Z\nCreated the following subagent:\n{\n  "conversationId": "${childKotlin}"\n}`},
  ]);

  const longFinalReport = "AUDIT REPORT: " + "Detailed finding about shell quoting and SQLite WAL safety. ".repeat(25);
  await writeTranscript(brainRoot, childTier, [
    {step_index: 0, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: "2026-12-10T10:46:05Z", content: `<SYSTEM_MESSAGE>\n[Message] timestamp=2026-12-10T10:46:05Z sender=${parentOld} content=${promptTier}\n</SYSTEM_MESSAGE>`},
  ]);
  await writeTranscript(brainRoot, childRuntime, [
    {step_index: 0, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: "2026-12-10T10:46:05Z", content: `Prefix text\n\n<SYSTEM_MESSAGE>\n[Message] timestamp=2026-12-10T10:46:05Z sender=${parentOld} priority=HIGH content=${promptRuntime}\n</SYSTEM_MESSAGE>`},
    {step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", created_at: "2026-12-10T10:46:20Z", thinking: "Inspecting runtime/safe-file-io.mjs first.", tool_calls: [{name: "read_file", args: {Path: JSON.stringify("/workspace/Solbraid/runtime/safe-file-io.mjs")}}]},
    {step_index: 2, source: "MODEL", type: "GENERIC", created_at: "2026-12-10T10:46:21Z", content: "Created At: 2026-12-10T10:46:21Z\nCompleted At: 2026-12-10T10:46:21Z\nShowing lines 1-50 of safe-file-io.mjs"},
    {step_index: 3, source: "MODEL", type: "PLANNER_RESPONSE", created_at: "2026-12-10T11:03:06Z", tool_calls: [{name: "send_message", args: {Recipient: JSON.stringify(parentOld), Message: JSON.stringify(longFinalReport)}}]},
  ]);
  await writeTranscript(brainRoot, childKotlin, [
    {step_index: 0, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: "2026-12-10T10:46:05Z", content: `<SYSTEM_MESSAGE>\n[Message] sender=${parentOld} content=${promptKotlin}\n</SYSTEM_MESSAGE>`},
  ]);

  const listed = await listAntigravitySubagents({home: agyHome, parentIds: [parentRotated, parentOld]});
  assert.equal(listed.length, 3, "should list all 3 Antigravity subagents across current + previous parent IDs");
  assert.equal(listed[0].id, childRuntime, "should sort by parsed ISO last_modified_time DESC");
  assert.equal(listed[0].title, "Runtime & Shell Auditor");
  assert.equal(listed[0].role, "Runtime & Shell Auditor");
  assert.ok(listed[0].updatedAt > 1_700_000_000_000, "ISO timestamp must parse to positive epoch ms");
  assert.equal(listed[1].title, "Tier & Account-Switch Tracer");
  assert.equal(listed[2].title, "Android Kotlin Auditor");

  // Resolve across rotated remoteSessionId (only parentRotated known + synthetic call_... ID)
  const recoveredByPrompt = await resolveAntigravitySubagentByHint({
    home: agyHome,
    parentId: parentRotated,
    hintId: "call_94835582943",
    prompt: promptRuntime,
  });
  assert.equal(recoveredByPrompt?.id, childRuntime, "must recover rotated-session subagent by prompt");
  assert.equal(recoveredByPrompt?.role, "Runtime & Shell Auditor");

  const recoveredByRole = await resolveAntigravitySubagentByHint({
    home: agyHome,
    parentId: parentRotated,
    hintId: "call_111111",
    role: "Android Kotlin Auditor",
  });
  assert.equal(recoveredByRole?.id, childKotlin, "must recover rotated-session subagent by role");

  // Transcript parsing
  const tr = await readAntigravityNativeTranscript(agyHome, childRuntime, {includeTools: true, includeThoughts: true, limit: 50});
  assert.ok(tr, "transcript must be readable");
  assert.equal(tr.messages[0].role, "user");
  assert.equal(tr.messages[0].name, "任务指令");
  assert.ok(tr.messages[0].text.includes("uncommitted changes in /workspace/Solbraid/runtime/"));
  assert.ok(tr.messages.some(m => m.role === "thought" && m.text.includes("safe-file-io.mjs")));
  assert.ok(tr.messages.some(m => m.role === "tool" && m.text.startsWith("Showing lines 1-50")), "GENERIC timestamps should be stripped");
  const reportMsg = tr.messages.find(m => m.role === "assistant" && m.name === "向主代理汇报");
  assert.ok(reportMsg, "send_message report should be elevated to assistant report entry");
  assert.ok(reportMsg.text.length > 1000, "send_message report must not be truncated at 600 chars");

  // Honor limit while preserving first prompt
  const limited = await readAntigravityNativeTranscript(agyHome, childRuntime, {includeTools: true, includeThoughts: true, limit: 4});
  assert.equal(limited.messages.length, 4);
  assert.equal(limited.messages[0].name, "任务指令");

  // =========================================================================
  // 2. Claude Code: disk .meta.json + toolUseId resolution + dir retry + JSONL fallback
  // =========================================================================
  const claudeCfg = path.join(tmpRoot, "claude-config");
  const claudeSid = "11111111-2222-3333-4444-555555555555";
  const subDir = path.join(claudeCfg, "projects", "-home-agent-workspace", claudeSid, "subagents");
  await fsp.mkdir(subDir, {recursive: true});

  await fsp.writeFile(
    path.join(subDir, "agent-a9f0c123.meta.json"),
    JSON.stringify({toolUseId: "toolu_01ClaudeSub", agentType: "Explore", description: "Audit Claude subagent linking"}),
    "utf8",
  );
  await fsp.writeFile(
    path.join(subDir, "agent-a9f0c123.jsonl"),
    [
      JSON.stringify({type: "user", message: {role: "user", content: "Inspect ClaudeEngine tool_use_result handling."}}),
      JSON.stringify({type: "assistant", message: {role: "assistant", content: [{type: "text", text: "Found missing tool_use_result.agentId extraction."}]}}),
    ].join("\n") + "\n",
    "utf8",
  );

  const diskMeta = await inspectClaudeSubagentDiskMetadata(claudeSid, {configDir: claudeCfg});
  assert.equal(diskMeta.length, 1);
  assert.equal(diskMeta[0].id, "a9f0c123");
  assert.equal(diskMeta[0].toolUseId, "toolu_01ClaudeSub");
  assert.equal(diskMeta[0].title, "Audit Claude subagent linking");
  assert.ok(diskMeta[0].promptPreview.includes("tool_use_result"));

  // Mock SDK where dir-scoped call returns [] but unfiltered retry returns the subagent ID
  let listCalls = 0;
  const mockSdk = {
    async listSubagents(sid, opts) {
      listCalls++;
      return opts?.dir ? [] : ["a9f0c123"];
    },
    async getSubagentMessages(sid, aid, opts) {
      if (opts?.dir) return [];
      if (aid !== "a9f0c123") return [];
      return []; // force disk JSONL fallback verification
    },
  };
  const listedClaude = await listClaudeSubagentsMerged(mockSdk, claudeSid, {dir: "/wrong/symlink/cwd", configDir: claudeCfg});
  assert.equal(listCalls, 2, "should retry listSubagents without dir when dir-scoped returns empty");
  assert.deepEqual(listedClaude.subagents, ["a9f0c123"]);
  assert.equal(listedClaude.details[0].toolUseId, "toolu_01ClaudeSub");

  const fetchedByToolUse = await getClaudeSubagentMessagesMerged(mockSdk, claudeSid, {
    agentId: "toolu_01ClaudeSub",
    toolUseId: "toolu_01ClaudeSub",
    dir: "/wrong/symlink/cwd",
    configDir: claudeCfg,
  });
  assert.equal(fetchedByToolUse.agentId, "a9f0c123", "must map toolu_* to real Claude agentId");
  assert.equal(fetchedByToolUse.title, "Audit Claude subagent linking");
  assert.equal(fetchedByToolUse.messages.length, 2, "must fall back to reading disk JSONL when SDK returns empty");

  // =========================================================================
  // 3. Packaging guard: runtime/components.json must register claude-subagents.mjs
  // =========================================================================
  const compPath = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../runtime/components.json");
  const comp = JSON.parse(fs.readFileSync(compPath, "utf8"));
  assert.ok(comp.runtimeFiles.includes("claude-subagents.mjs"), "claude-subagents.mjs must be registered in runtime/components.json");

  console.log("PASS: test-subagent-all-agents.mjs (Antigravity + Claude + packaging checks)");
} finally {
  await fsp.rm(tmpRoot, {recursive: true, force: true});
}
