import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {agyFailureMessage, agyToolDetails} from "../runtime/tool-details.mjs";
import {agyModelOptions} from "../runtime/agent-model-options.mjs";
import {AcpStreamStallError, computeStallTimeoutMs, extractStepUpdateDelta, isSoftAgentErrorReply, parseAgyInternalRetryLine} from "../runtime/acp-driver.mjs";
import {parsePlanSteps} from "../runtime/plan-progress.mjs";

export async function testStreamCompletion() {
  if (process.platform === "win32") return;
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-stream-completion-"));
  let driver;
  try {
    const source = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
    const start = source.indexOf("function inferModelContextWindow(");
    const end = source.indexOf("\nasync function queryAgyCatalog(", start);
    assert.ok(start >= 0 && end > start);
    // Execute the actual Stream-JSON parser and subprocess lifecycle with a local CLI fixture.
    let releaseSettings;
    const settingsGate = new Promise(resolve => { releaseSettings = resolve; });
    const Driver = vm.runInNewContext(source.slice(start, end) + "\nAgyStreamJsonDriver", {
      fs, path, process, HOME: home, spawn, createInterface,
      setTimeout, clearTimeout, setInterval, clearInterval, AcpStreamStallError, computeStallTimeoutMs,
      extractStepUpdateDelta, isSoftAgentErrorReply, parseAgyInternalRetryLine,
      agyFailureMessage, agyToolDetails, agyModelOptions, parsePlanSteps, resolveAgyConcreteModel: model => model, hubDelegateTokenMap: new Map(),
      writeAgyCustomSettings: () => settingsGate,
    });
    const binary = path.join(home, "agy-fixture");
    const events = [
      {step_type: "thinking", state: "RUNNING", thinking_delta: "Consider "},
      {step_type: "thinking", state: "DONE", thinking_delta: "done"},
      {step_type: "agent_response", state: "RUNNING", text_delta: "Before tool"},
      {step_type: "agent_response", state: "DONE"},
      {step_type: "tool", state: "DONE", step_index: 1, tool_name: "update_focus"},
      {step_type: "thought", state: "ERROR", thought_delta: "Interrupted"},
      {step_type: "agent_response", state: "DONE", thinking_delta: "Reasoning inside a response"},
      {step_type: "agent_response", state: "DONE", text_delta: "After tool"},
      {step_type: "plan", steps: [{id: "a", title: "Inspect", status: "finished"}, {id: "b", content: "Implement", state: "in-progress"}]},
      {step_type: "plan", steps: []},
    ];
    await fs.writeFile(binary, `#!/usr/bin/env node
const emit = value => process.stdout.write(JSON.stringify(value) + "\\n");
if (process.argv.includes("failed")) {
  emit({event: "result", result: {status: "ERROR", error: "fixture failure"}});
  process.exit(0);
}
if (process.argv.includes("native-failed")) {
  emit({event: "step_update", step_update: {step_type: "error_message", step_index: 1, state: "DONE"}});
  emit({event: "result", result: {status: "ERROR", error: "Upstream nonstream response failed: ECONNRESET"}});
  process.stderr.write("AGY_ERROR: " + JSON.stringify({short_error: "fallback error", error_id: "id"}) + "\\n");
  process.exit(3);
}
if (process.argv.includes("retry-rollback")) {
  emit({event: "step_update", step_update: {step_index: 1, step_type: "thinking", state: "RUNNING", thinking: "Partial thought"}});
  emit({event: "step_update", step_update: {step_index: 1, step_type: "thinking", state: "DONE", thinking: "Partial thought"}});
  emit({event: "step_update", step_update: {step_index: 2, step_type: "agent_response", state: "RUNNING", text_delta: "Aborted half reply"}});
  emit({event: "step_update", step_update: {step_index: 2, step_type: "agent_response", state: "ERROR", error_message: "stream reading error: unexpected EOF"}});
  process.stderr.write("I1204 07:40:36.370797 294 machine_generate.go:596] Run: attempt 1 failed (stream reading error: unexpected EOF), retrying in 4s\\n");
  emit({event: "step_update", step_update: {step_index: 3, step_type: "thinking", state: "RUNNING", thinking_delta: "Clean "}});
  emit({event: "step_update", step_update: {step_index: 3, step_type: "thinking", state: "DONE", thinking: "Clean retry thought"}});
  emit({event: "step_update", step_update: {step_index: 4, step_type: "agent_response", state: "DONE", text_delta: "Clean final reply"}});
  emit({event: "result", result: {response: "Clean final reply", status: "SUCCESS"}});
  process.exit(0);
}
if (process.argv.includes("truncated")) process.exit(0);
if (process.argv.includes("cancel")) {
  process.on("SIGTERM", () => process.exit(0));
  emit({event: "step_update", step_update: {step_type: "agent_response", state: "RUNNING", text_delta: "started"}});
  setInterval(() => {}, 1000);
} else {
if (!process.argv.includes("fallback")) {
  for (const step_update of ${JSON.stringify(events)}) emit({event: "step_update", step_update});
}
emit({event: "result", result: {response: "Fallback response", status: "SUCCESS"}});
}
`, {mode: 0o755});
    const updates = [];
    driver = new Driver({agentId: "antigravity", binary, cwd: home,
      env: {PATH: process.env.PATH, HOME: home}, onEvent: event => updates.push(event.update)});
    const result = await driver.prompt("fixture", "stream");
    assert.equal(result.text, "Before toolAfter tool");
    assert.deepEqual(updates.map(update => update.sessionUpdate), [
      "agent_thought_chunk", "agent_thought_chunk", "agent_thought_complete",
      "agent_message_chunk", "agent_thought_complete", "agent_message_complete", "tool_call",
      "agent_thought_chunk", "agent_thought_complete",
      "agent_thought_chunk", "agent_thought_complete", "agent_message_complete",
      "agent_message_chunk", "agent_thought_complete", "agent_message_complete",
      "plan", "plan",
      "agent_thought_complete", "agent_message_complete",
    ]);
    assert.equal(updates[1].content.text, "done");
    assert.equal(updates[6].title, "update_focus");
    assert.deepEqual(JSON.parse(JSON.stringify(updates.filter(update => update.sessionUpdate === "plan").map(update => update.entries))), [
      [{id: "a", step: "Inspect", status: "completed"}, {id: "b", step: "Implement", status: "in_progress"}], [],
    ]);
    updates.length = 0;
    const fallback = await driver.prompt("fallback", "fallback");
    assert.equal(fallback.text, "Fallback response");
    assert.deepEqual(updates.map(update => update.sessionUpdate), [
      "agent_message_chunk", "agent_thought_complete", "agent_message_complete",
    ]);
    const retryRawEvents = [];
    driver.onEvent = ev => retryRawEvents.push(ev);
    const retryRes = await driver.prompt("retry-rollback", "retry-rollback");
    assert.equal(retryRes.text, "Clean final reply", "Aborted half reply must be rolled back from fullText");
    assert.ok(retryRawEvents.some(e => e.kind === "agy-step-error"), "ERROR step_update must emit agy-step-error");
    assert.ok(retryRawEvents.some(e => e.kind === "agy-internal-retry" && e.info?.attempt === 1), "stderr retry line must emit agy-internal-retry");
    const retryThoughts = retryRawEvents
      .filter(e => e.kind === "acp-update" && e.update?.sessionUpdate === "agent_thought_chunk")
      .map(e => e.update.content.text);
    assert.deepEqual(retryThoughts, ["Partial thought", "Clean ", "retry thought"], "Cumulative DONE thinking snapshot must emit only unsent suffix");
    driver.onEvent = event => updates.push(event.update);
    await assert.rejects(driver.prompt("failed", "failed"), /fixture failure/);
    updates.length = 0;
    await assert.rejects(driver.prompt("native-failed", "native-failed"), /Upstream nonstream response failed: ECONNRESET/);
    assert(!updates.some(update => update.sessionUpdate === "tool_call"), "Native error markers must not become empty tools");
    await assert.rejects(driver.prompt("truncated", "truncated"), /输出提前结束/);
    const started = new Promise(resolve => { driver.onEvent = () => resolve(); });
    const cancelled = driver.prompt("cancel", "cancel");
    await started;
    await driver.cancel();
    assert.equal((await cancelled).stopReason, "cancelled", "SIGTERM handled with exit 0 must remain cancelled");
    driver.providerInfo = {id: "fixture"};
    const preparing = driver.prompt("prepare", "fixture");
    await driver.cancel(); releaseSettings(null);
    assert.equal((await preparing).stopReason, "cancelled", "Cancellation before spawn must not start a CLI");
    assert.equal(driver.activeProcs.size, 0);
  } finally {
    driver?.close();
    await fs.rm(home, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testStreamCompletion();
  console.log("STREAM_COMPLETION_TESTS_PASSED");
}
