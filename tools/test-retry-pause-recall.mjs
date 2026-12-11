import assert from "node:assert/strict";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {DatabaseSync} from "node:sqlite";
import {
  DEFAULT_NETWORK_MAX_RETRIES,
  DEFAULT_NETWORK_RETRY_DELAYS_MS,
  computeRetryDelayMs,
} from "../runtime/acp-driver.mjs";
import {listAntigravitySubagents} from "../runtime/history-search.mjs";

const rootDir = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");

// 1. Verify 10-attempt strictly increasing network retry schedule across runtime
assert.equal(DEFAULT_NETWORK_MAX_RETRIES, 10, "DEFAULT_NETWORK_MAX_RETRIES must be 10");
assert.equal(DEFAULT_NETWORK_RETRY_DELAYS_MS.length, 10, "DEFAULT_NETWORK_RETRY_DELAYS_MS must have 10 steps");
for (let i = 1; i < DEFAULT_NETWORK_RETRY_DELAYS_MS.length; i++) {
  assert.ok(
    DEFAULT_NETWORK_RETRY_DELAYS_MS[i] > DEFAULT_NETWORK_RETRY_DELAYS_MS[i - 1],
    `Step ${i} (${DEFAULT_NETWORK_RETRY_DELAYS_MS[i]}) must exceed step ${i - 1} (${DEFAULT_NETWORK_RETRY_DELAYS_MS[i - 1]})`,
  );
}
for (let i = 0; i < 10; i++) {
  const noJitter = computeRetryDelayMs(i, DEFAULT_NETWORK_RETRY_DELAYS_MS, 0);
  assert.equal(noJitter, DEFAULT_NETWORK_RETRY_DELAYS_MS[i]);
  const withJitter = computeRetryDelayMs(i);
  assert.ok(withJitter >= DEFAULT_NETWORK_RETRY_DELAYS_MS[i] && withJitter <= DEFAULT_NETWORK_RETRY_DELAYS_MS[i] + 600);
}

const agentHubSrc = fs.readFileSync(path.join(rootDir, "runtime/agent-hub.mjs"), "utf8");
assert.ok(agentHubSrc.includes("const maxRetries = DEFAULT_NETWORK_MAX_RETRIES;"), "ACP maxRetries must use 10");
assert.ok(agentHubSrc.includes("const cliMaxRetries = DEFAULT_NETWORK_MAX_RETRIES;"), "CLI maxRetries must use 10");
assert.ok(
  agentHubSrc.includes("任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求"),
  "agent-hub.mjs must filter synthetic pause-resume continuation prompt from visible history",
);

const claudeHostSrc = fs.readFileSync(path.join(rootDir, "runtime/claude-host.mjs"), "utf8");
assert.ok(claudeHostSrc.includes('env.CLAUDE_CODE_MAX_RETRIES = "10"'), "claude-host.mjs must default CLAUDE_CODE_MAX_RETRIES to 10");

// 2. Verify Antigravity subagent recallText extraction from send_message report
const tmpRoot = await fsp.mkdtemp(path.join(os.tmpdir(), "solbraid-recall-test-"));
try {
  const agyRoot = path.join(tmpRoot, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  const parentId = "parent-recall-001";
  const childId = "child-recall-001";
  await fsp.mkdir(path.join(brainRoot, childId, ".system_generated", "logs"), {recursive: true});
  const db = new DatabaseSync(path.join(agyRoot, "conversation_summaries.db"));
  db.exec(`CREATE TABLE conversation_summaries (conversation_id TEXT PRIMARY KEY, parent_conversation_id TEXT, title TEXT, preview TEXT, status TEXT, step_count INTEGER, last_modified_time TEXT, agent_name TEXT);`);
  db.prepare(`INSERT INTO conversation_summaries VALUES (?, ?, '', '', 'DONE', 8, '2026-12-10 12:00:00.000+00:00', 'research')`).run(childId, parentId);
  db.close();

  const recallBody = "已完成安全审查：共发现 2 处路径校验边界问题，均已给出修复方案。";
  await fsp.writeFile(
    path.join(brainRoot, childId, ".system_generated", "logs", "transcript.jsonl"),
    [
      JSON.stringify({step_index: 0, source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `<SYSTEM_MESSAGE>sender=${parentId} content=Audit security</SYSTEM_MESSAGE>`}),
      JSON.stringify({step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", tool_calls: [{name: "send_message", args: {Recipient: JSON.stringify(parentId), Message: JSON.stringify(recallBody)}}]}),
    ].join("\n") + "\n",
    "utf8",
  );

  const subs = await listAntigravitySubagents({home: tmpRoot, parentId});
  assert.equal(subs.length, 1);
  assert.equal(subs[0].recallText, recallBody, "listAntigravitySubagents must extract recallText from send_message");
  console.log("PASS: test-retry-pause-recall.mjs");
} finally {
  await fsp.rm(tmpRoot, {recursive: true, force: true});
}
