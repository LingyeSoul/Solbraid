export function toolInputObject(value) {
  if (typeof value === "string") {
    try { value = JSON.parse(value); } catch { return null; }
  }
  return value && typeof value === "object" && !Array.isArray(value) ? value : null;
}

// ACP tool adapters (OpenCode among them) put transport bookkeeping in a
// `metadata` wrapper and the real output in content blocks. The wrapper is
// not model output, so it must never reach the timeline.
const TOOL_TRANSPORT_KEYS = new Set(["metadata", "status", "truncated", "exit", "exitCode", "exit_code"]);

function meaningfulToolKeys(value) {
  return Object.keys(value).filter(key => !TOOL_TRANSPORT_KEYS.has(key));
}

// Pi and OMP return tool results as `{content, details, structuredContent}`
// envelopes: content is the model-visible output, details is client
// bookkeeping (timings, cwd, traces) and structuredContent is the programmatic
// payload (bash `{output, exit_code, ...}`, read text). Rendering the envelope
// verbatim hides the real output behind JSON.
const TOOL_RESULT_ENVELOPE_KEYS = new Set(["content", "details", "structuredContent", "isError"]);
// Stringified envelopes only need a marker to attempt a parse; the shape decides.
const ENVELOPE_MARKERS = ['"details"', '"structuredContent"'];

function isToolResultEnvelope(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  const keys = Object.keys(value);
  return keys.includes("content") && (keys.includes("details") || keys.includes("structuredContent")) &&
    keys.every(key => TOOL_RESULT_ENVELOPE_KEYS.has(key));
}

/** structuredContent is a fallback only: content is what the model already saw. */
function structuredToolText(value) {
  if (value == null) return "";
  if (typeof value === "string") return value;
  if (typeof value !== "object" || Array.isArray(value)) return toolValueText(value);
  if (typeof value.output === "string") return value.output;
  if (typeof value.text === "string") return value.text;
  return toolValueText(value);
}

function toolResultEnvelopeText(value) {
  const contentText = toolValueText(value.content);
  return contentText.trim() ? contentText : structuredToolText(value.structuredContent);
}

export function toolValueText(value) {
  if (value == null) return "";
  if (typeof value === "string") {
    if (value.trimStart().startsWith("{") && ENVELOPE_MARKERS.some(marker => value.includes(marker))) {
      const parsed = toolInputObject(value);
      if (isToolResultEnvelope(parsed)) return toolResultEnvelopeText(parsed);
    }
    if (!value.includes('"metadata"')) return value;
    const parsed = toolInputObject(value);
    // Only a pure transport envelope is dropped; real JSON content that happens
    // to carry a metadata field must survive untouched.
    return parsed && Object.hasOwn(parsed, "metadata") && meaningfulToolKeys(parsed).length === 0
      ? toolValueText(parsed)
      : value;
  }
  if (Array.isArray(value)) return value.map(toolValueText).filter(Boolean).join("\n");
  if (typeof value !== "object") return String(value);
  if (isToolResultEnvelope(value)) return toolResultEnvelopeText(value);
  const keys = meaningfulToolKeys(value);
  if (keys.length === 0) return "";
  if (keys.length !== Object.keys(value).length) {
    const payload = Object.fromEntries(keys.map(key => [key, value[key]]));
    return toolValueText(payload);
  }
  const type = String(value.type || "").toLowerCase();
  if (type === "diff") return "";
  if (type === "terminal") return "";
  if (type === "image" || type === "audio") return `[${type}]${value.mimeType ? ` ${value.mimeType}` : ""}`;
  if (type === "content") return toolValueText(value.content ?? value.text);
  if (type === "resource") return toolValueText(value.resource?.text ?? value.resource?.uri);
  if (type === "text" && typeof value.text === "string") return value.text;
  if ((typeof value.stdout === "string" || typeof value.stderr === "string") &&
      Object.keys(value).every(key => ["stdout", "stderr", "exitCode", "exit_code"].includes(key))) {
    return [value.stdout, value.stderr ? `stderr:\n${value.stderr}` : ""].filter(Boolean).join("\n");
  }
  if (Object.keys(value).length === 1 && ["text", "output", "content", "message"].some(k => Object.hasOwn(value, k))) {
    return toolValueText(Object.values(value)[0]);
  }
  return JSON.stringify(value, null, 2);
}

export function toolOutputText(rawOutput, content = []) {
  const parts = [toolValueText(rawOutput), toolValueText(content)].filter(s => s.trim());
  return parts.filter((s, i) => !parts.some((other, j) => j !== i && other.includes(s) && (other !== s || j < i))).join("\n");
}

/**
 * ACP clients render file edits from `content` diff blocks. Pi and some OMP
 * edit modes expose the patch only in `rawOutput.details`; synthesize the
 * blocks from there when the agent did not already send one.
 */
export function derivedToolDiffBlocks(rawOutput, fallbackPath = "") {
  const details = rawOutput && typeof rawOutput === "object" ? rawOutput.details : null;
  if (!details || typeof details !== "object") return [];
  const entries = Array.isArray(details.perFileResults) && details.perFileResults.length
    ? details.perFileResults
    : [details];
  const blocks = [];
  for (const entry of entries) {
    if (!entry || typeof entry !== "object" || entry.isError === true) continue;
    const filePath = typeof entry.path === "string" && entry.path ? entry.path : fallbackPath;
    if (!filePath) continue;
    const patch = typeof entry.patch === "string" ? entry.patch : "";
    const diff = typeof entry.diff === "string" ? entry.diff : "";
    const kind = entry.op === "create" ? "add" : entry.op === "delete" ? "delete" : entry.op === "update" ? "update" : "";
    if (patch) {
      blocks.push({type: "diff", path: filePath, diff: patch, ...(kind ? {kind} : {})});
    } else if (entry.oldText != null || entry.newText != null) {
      blocks.push({type: "diff", path: filePath, oldText: entry.oldText ?? null, newText: entry.newText ?? ""});
    } else if (diff) {
      blocks.push({type: "diff", path: filePath, diff, ...(kind ? {kind} : {})});
    }
  }
  return blocks;
}

/** The native error step has no body; result.error carries the actual failure. */
export function agyFailureMessage(resultError, stderr, exitCode) {
  let detail = resultError;
  if (!detail) {
    for (const line of String(stderr || "").split(/\r?\n/).reverse()) {
      if (!line.startsWith("AGY_ERROR: ")) continue;
      try { detail = JSON.parse(line.slice(11)).short_error; } catch {}
      if (detail) break;
    }
  }
  return (toolValueText(detail) || String(stderr || "").trim() || `Antigravity Stream-JSON 退出（${exitCode}）`).slice(0, 1500);
}

/** Native stream-json uses tool_info; older bridges used top-level tool fields. */
export function agyToolDetails(step) {
  const info = step.tool_info && typeof step.tool_info === "object" ? step.tool_info : {};
  const name = step.tool_name || info.name;
  if (!name && ["user_input", "agent_response", "thinking", "thought", "plan", "send_message", "system_message", "error_message"].includes(step.step_type)) return null;
  const rawInput = step.tool_input ?? info.parameters ?? info.input;
  let rawOutput = step.tool_output ?? info.output;
  const error = info.error ?? step.error;
  if (error != null) rawOutput = rawOutput == null ? error : {output: rawOutput, error};
  return {
    title: String(name || step.step_type || "Tool"),
    status: step.state === "ERROR" || error != null ? "failed" : step.state === "DONE" ? "completed" : "in_progress",
    ...(rawInput != null ? {rawInput} : {}),
    ...(rawOutput != null ? {rawOutput} : {}),
  };
}
