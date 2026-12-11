import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import vm from "node:vm";
import {fileURLToPath} from "node:url";
import {agyFailureMessage, agyToolDetails, derivedToolDiffBlocks, toolInputObject, toolOutputText} from "../runtime/tool-details.mjs";
import {normalizeAcpMetaToolName, isAcpMetaToolName, computeUnifiedDiff} from "../runtime/acp-driver.mjs";
import {normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus} from "../runtime/plan-progress.mjs";

export async function testToolDetails() {
  const source = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
  const start = source.indexOf("function upsertTurnPlan(");
  const end = source.indexOf("\nfunction buildContextBridgedPrompt(", start);
  const record = vm.runInNewContext(source.slice(start, end) + "\nrecordTurnToolUpdate", {
    path, toolInputObject, toolOutputText, derivedToolDiffBlocks, normalizeAcpMetaToolName, isAcpMetaToolName, computeUnifiedDiff,
    normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus, extractHubPlanTitle: () => "Plan",
  });
  const turn = {toolMap: new Map(), timelineOrder: []};
  // Native agy 1.5.18 event shapes, captured against an isolated local model.
  const steps = [
    {step_type: "tool", state: "ACTIVE", tool_name: "read_file", tool_info: {name: "read_file", parameters: {Path: "/workspace/sample.txt", StartLine: 1, EndLine: 2}}},
    {step_type: "tool", state: "DONE", tool_name: "read_file", tool_info: {name: "read_file", parameters: {Path: "/workspace/sample.txt", StartLine: 1, EndLine: 2}, output: "2 lines, 37 bytes"}},
  ];
  for (const [i, step] of steps.entries()) record(turn, "read", agyToolDetails(step), i + 1);
  record(turn, "read", {status: "completed"}, 3);
  const read = JSON.parse(JSON.stringify(turn.toolMap.get("read")));
  assert.equal(read.name, "read_file");
  assert.equal(JSON.parse(read.input).Path, "/workspace/sample.txt");
  assert.equal(read.result, "2 lines, 37 bytes");
  assert.equal(read.status, "completed");

  record(turn, "command", {title: "run_command", status: "in_progress"}, 4);
  record(turn, "command", agyToolDetails({step_type: "tool", state: "DONE", tool_info: {
    name: "run_command", parameters: {CommandLine: "printf TOOL_STDOUT"}, output: "Command output:\nTOOL_STDOUT\n",
  }}), 5);
  record(turn, "command", {status: "completed"}, 6);
  const command = JSON.parse(JSON.stringify(turn.toolMap.get("command")));
  assert.equal(command.command, "printf TOOL_STDOUT");
  assert.match(command.result, /TOOL_STDOUT/);

  record(turn, "string-input", {title: "Read", status: "in_progress", rawInput: '{"path":"sample.txt"}'}, 7);
  record(turn, "string-input", {rawOutput: {stdout: "OUT", stderr: "ERR"}, status: "completed"}, 8);
  record(turn, "string-input", {rawInput: {}}, 9);
  assert.equal(turn.toolMap.get("string-input").input, '{"path":"sample.txt"}');
  assert.equal(turn.toolMap.get("string-input").status, "completed");
  assert.match(turn.toolMap.get("string-input").result, /OUT[\s\S]*ERR/);
  assert.match(toolOutputText({stdout: "", stderr: "", error: "Access denied"}), /Access denied/);

  const failure = agyToolDetails({step_type: "tool", state: "ERROR", tool_info: {name: "read_file", error: {type: "TOOL_ERROR", message: "Missing Path"}}});
  record(turn, "error", failure, 10);
  assert.equal(turn.toolMap.get("error").status, "failed");
  assert.match(turn.toolMap.get("error").result, /Missing Path/);
  assert.equal(agyToolDetails({step_type: "system_message", state: "DONE"}), null);
  assert.equal(agyToolDetails({step_type: "send_message", state: "DONE"}), null);
  assert.equal(agyToolDetails({step_type: "error_message", state: "DONE"}), null);
  assert.equal(agyFailureMessage("Actual error", 'AGY_ERROR: {"short_error":"Fallback"}', 3), "Actual error");
  assert.equal(agyFailureMessage(null, 'AGY_ERROR: {"short_error":"Fallback"}', 3), "Fallback");
  assert.deepEqual(agyToolDetails({step_type: "tool", tool_name: "legacy", state: "DONE", tool_input: {path: "old"}, tool_output: "old result"}), {
    title: "legacy", status: "completed", rawInput: {path: "old"}, rawOutput: "old result",
  });
  assert.equal(toolOutputText(null, [{type: "content", content: {type: "resource", resource: {uri: "file:///sample", text: "EMBEDDED_CONTENT"}}}]), "EMBEDDED_CONTENT");
  assert.equal(toolOutputText("same", [{type: "text", text: "same"}]), "same");
  // OpenCode ACP sends only transport bookkeeping in rawOutput; the real
  // output is in content blocks and must be the only text shown.
  const openCodeContent = [{type: "content", content: {type: "text", text: "TOOL_STDOUT_OK\n"}}];
  assert.equal(toolOutputText({metadata: {status: "completed", truncated: false, exit: 0}}, openCodeContent), "TOOL_STDOUT_OK\n");
  assert.equal(toolOutputText({metadata: {matches: 2, truncated: false}}, [{type: "content", content: {type: "text", text: "Found 2 matches"}}]), "Found 2 matches");
  assert.equal(toolOutputText({metadata: {truncated: true}}, [{type: "content", content: {type: "text", text: "Read file"}}]), "Read file");
  assert.equal(toolOutputText('{"metadata":{"status":"completed"}}', openCodeContent), "TOOL_STDOUT_OK\n");
  // A command that prints real JSON with a metadata field is content, not transport.
  assert.equal(toolOutputText('{"metadata":{"owner":"app"},"value":42}'), '{"metadata":{"owner":"app"},"value":42}');
  assert.equal(toolOutputText({metadata: {status: "completed"}, output: "real output"}), "real output");
  assert.equal(toolOutputText({metadata: {status: "completed"}, stdout: "OUT", stderr: "ERR", exitCode: 0}), "OUT\nstderr:\nERR");

  // Pi and OMP wrap the real output as {content, details}. Details are client
  // bookkeeping; they must not turn every tool result into raw JSON.
  const ompEnvelope = {
    content: [{type: "text", text: "authheader.go\nbundled.go"}],
    details: {wallTimeNoticeEmitted: false, timeoutSeconds: 300, wallTimeMs: 210, cwd: "/home/agent/workspace"},
  };
  const ompBlocks = [{type: "content", content: {type: "text", text: "authheader.go\nbundled.go"}}];
  assert.equal(toolOutputText(ompEnvelope, ompBlocks), "authheader.go\nbundled.go");
  assert.equal(toolOutputText(ompEnvelope), "authheader.go\nbundled.go");
  assert.equal(toolOutputText(JSON.stringify(ompEnvelope)), "authheader.go\nbundled.go");
  assert.equal(toolOutputText({content: [{type: "text", text: "Noted"}], details: {}, isError: true}), "Noted");
  // Real JSON that merely shares these keys is output, not an envelope.
  assert.equal(toolOutputText('{"content":"literal","details":{},"extra":1}'), '{"content":"literal","details":{},"extra":1}');
  record(turn, "omp", {sessionUpdate: "tool_call", title: "grep", kind: "search", status: "in_progress", rawInput: {pattern: "auth"}}, 15);
  record(turn, "omp", {sessionUpdate: "tool_call_update", status: "completed", rawOutput: ompEnvelope, content: ompBlocks}, 16);
  assert.equal(turn.toolMap.get("omp").result, "authheader.go\nbundled.go");

  // Pi native tools attach structuredContent next to content. The envelope must
  // collapse to the model-visible text instead of the raw JSON payload.
  const piBashEnvelope = {
    content: [{type: "text", text: "---BRANCH---\n* main"}],
    details: {truncated: false},
    structuredContent: {output: "---BRANCH---\n* main", truncated: false, exit_code: 0, wall_time_seconds: 1.9},
  };
  assert.equal(toolOutputText(piBashEnvelope), "---BRANCH---\n* main");
  assert.equal(toolOutputText(JSON.stringify(piBashEnvelope)), "---BRANCH---\n* main");
  assert.equal(toolOutputText({content: [], structuredContent: {output: "FALLBACK_OUTPUT", exit_code: 0}}), "FALLBACK_OUTPUT");
  assert.equal(toolOutputText({content: [], details: {}, structuredContent: "READ_TEXT"}), "READ_TEXT");
  assert.equal(toolOutputText({content: [{type: "text", text: "OUT"}], details: {}, structuredContent: {output: "OUT"}, isError: true}), "OUT");
  record(turn, "pi-structured", {sessionUpdate: "tool_call", title: "bash", kind: "execute", status: "in_progress", rawInput: {command: "git branch -vv"}}, 17);
  record(turn, "pi-structured", {sessionUpdate: "tool_call_update", status: "completed", rawOutput: piBashEnvelope}, 18);
  assert.equal(turn.toolMap.get("pi-structured").result, "---BRANCH---\n* main");

  // Pi's tool_execution_end omits args: the file path must come from the cached
  // start input while the unified patch comes from result.details.
  record(turn, "pi-edit", {sessionUpdate: "tool_call", title: "edit", kind: "edit", status: "in_progress",
    rawInput: {path: "target.txt", edits: [{oldText: "old line", newText: "new line"}]}}, 19);
  record(turn, "pi-edit", {sessionUpdate: "tool_call_update", status: "completed", rawOutput: {
    content: [{type: "text", text: "Successfully replaced 1 block(s) in target.txt."}],
    details: {
      diff: " 1 alpha\n-2 old line\n+2 new line\n 3 omega",
      patch: "--- target.txt\n+++ target.txt\n@@ -1,3 +1,3 @@\n alpha\n-old line\n+new line\n omega\n",
      firstChangedLine: 2,
    },
  }}, 20);
  const piEdit = JSON.parse(JSON.stringify(turn.toolMap.get("pi-edit")));
  assert.equal(piEdit.diffs.length, 1);
  assert.equal(piEdit.diffs[0].path, "target.txt");
  assert.ok(piEdit.diffs[0].diff.includes("-old line") && piEdit.diffs[0].diff.includes("+new line"));

  // OMP edit details expose whole-file oldText/newText even when no content diff
  // block is forwarded; the hub must still synthesize a compact diff.
  record(turn, "omp-edit", {sessionUpdate: "tool_call", title: "edit: sample.kt", kind: "edit", status: "pending",
    rawInput: {path: "sample.kt", old_string: "old", new_string: "new"}}, 21);
  record(turn, "omp-edit", {sessionUpdate: "tool_call_update", status: "completed", rawOutput: {details: {
    path: "/workspace/sample.kt", op: "update", diff: " 1|old\n-1|old\n+1|new",
    oldText: "old\n", newText: "new\n",
  }}}, 22);
  const ompEdit = JSON.parse(JSON.stringify(turn.toolMap.get("omp-edit")));
  assert.equal(ompEdit.diffs.length, 1);
  assert.equal(ompEdit.diffs[0].path, "/workspace/sample.kt");
  assert.equal(ompEdit.diffs[0].kind, "update");
  assert.ok(ompEdit.diffs[0].diff.includes("@@ -1,1 +1,1 @@"));
  assert.ok(ompEdit.diffs[0].diff.includes("-old") && ompEdit.diffs[0].diff.includes("+new"));

  // Legacy pi-acp 0.0.36 streams bash through ACP terminal metadata: the actual command
  // arrives in `title`, output deltas in `_meta.terminal_output.data`, and the
  // exit code in `_meta.terminal_exit`.
  record(turn, "pi-bash", {sessionUpdate: "tool_call", title: "bash", kind: "execute", status: "in_progress",
    content: [{type: "terminal", terminalId: "pi-bash"}],
    _meta: {terminal_info: {terminal_id: "pi-bash", cwd: "/workspace"}}}, 11);
  record(turn, "pi-bash", {sessionUpdate: "tool_call_update", title: "printf HELLO", kind: "execute", status: "pending"}, 12);
  record(turn, "pi-bash", {sessionUpdate: "tool_call_update", status: "in_progress",
    _meta: {terminal_output: {terminal_id: "pi-bash", data: "HEL"}}}, 13);
  record(turn, "pi-bash", {sessionUpdate: "tool_call_update", status: "in_progress",
    _meta: {terminal_output: {terminal_id: "pi-bash", data: "LO\n"}}}, 14);
  record(turn, "pi-bash", {sessionUpdate: "tool_call_update", status: "completed",
    _meta: {terminal_exit: {terminal_id: "pi-bash", exit_code: 0, signal: null}}}, 15);
  const piBash = JSON.parse(JSON.stringify(turn.toolMap.get("pi-bash")));
  assert.equal(piBash.command, "printf HELLO");
  assert.equal(piBash.cwd, "/workspace");
  assert.equal(piBash.result, "HELLO\n");
  assert.equal(piBash.exitCode, 0);
  assert.equal(piBash.status, "completed");
  assert.equal(toolOutputText(null, [{type: "terminal", terminalId: "pi-bash"}]), "");
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testToolDetails();
  console.log("TOOL_DETAILS_TESTS_PASSED");
}
