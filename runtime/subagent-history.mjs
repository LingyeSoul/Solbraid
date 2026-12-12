// Native subagent transcript readers for OpenCode and OMP.
// OpenCode persists child sessions in SQLite (`session_v2.parent_id`), while OMP
// writes each spawned agent to `<parent session>/<jobId>.jsonl`.
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";

const MAX_TRANSCRIPT_ENTRIES = 240;
const MAX_TRANSCRIPT_BODY = 6000;
const MAX_METADATA_BYTES = 512 * 1024;
const MAX_TRANSCRIPT_BYTES = 16 * 1024 * 1024;
const MAX_LIST_LIMIT = 100;
const SAFE_SESSION_ID_RE = /^[A-Za-z0-9._-]{4,128}$/;

function requireSafeId(value, label) {
  const clean = String(value || "").trim();
  if (!clean || !SAFE_SESSION_ID_RE.test(clean) || clean === "." || clean === "..") {
    throw new Error(`${label}无效：${clean || "(empty)"}`);
  }
  return clean;
}

function normalizeLimit(value, fallback) {
  const parsed = Number(value);
  if (!Number.isFinite(parsed) || parsed <= 0) return fallback;
  return Math.min(MAX_LIST_LIMIT, Math.max(1, Math.floor(parsed)));
}

function clampBody(text) {
  const clean = String(text ?? "").trim();
  if (!clean) return "";
  return clean.length > MAX_TRANSCRIPT_BODY ? `${clean.slice(0, MAX_TRANSCRIPT_BODY)}\n…` : clean;
}

function makeEntry(role, name, text) {
  const body = clampBody(text);
  if (!body) return null;
  return {role, name, text: body};
}

function trimTranscript(entries, limit) {
  const parsed = Number(limit);
  const max = Number.isFinite(parsed) && parsed > 0
    ? Math.min(MAX_TRANSCRIPT_ENTRIES, Math.max(1, Math.floor(parsed)))
    : MAX_TRANSCRIPT_ENTRIES;
  if (entries.length <= max) return entries;
  if (max === 1) return entries.slice(0, 1);
  const head = entries.slice(0, 1);
  const tail = entries.slice(-(max - 1));
  return head.concat(tail);
}

async function openReadOnlyDatabase(databaseFile) {
  let DatabaseSync;
  try {
    ({DatabaseSync} = await import("node:sqlite"));
  } catch (error) {
    throw new Error(`当前 Node 运行时不支持 node:sqlite，无法读取子代理记录：${error.message}`, {cause: error});
  }
  const db = new DatabaseSync(databaseFile, {readOnly: true});
  db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=1000;");
  return db;
}

function firstPromptForOpenCodeSession(db, sessionId) {
  const row = db.prepare(
    "SELECT data FROM session_message WHERE session_id = ? AND type = 'user' ORDER BY seq ASC LIMIT 1",
  ).get(sessionId);
  if (!row) return "";
  try {
    const parsed = JSON.parse(String(row.data));
    const text = String(parsed?.text || "")
      .replace(/^You are a subagent spawned by another session\.\s*/i, "")
      .replace(/\s+/g, " ")
      .trim();
    return text.slice(0, 320);
  } catch (error) {
    throw new Error(`OpenCode 子代理首条指令解析失败（${sessionId}）：${error.message}`, {cause: error});
  }
}

export async function listOpenCodeSubagents({databaseFile, parentSessionId, limit = 60}) {
  const parentId = requireSafeId(parentSessionId, "OpenCode 父会话标识");
  const stat = await fsp.stat(databaseFile).catch(error => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat?.isFile()) return [];
  const db = await openReadOnlyDatabase(databaseFile);
  try {
    const rows = db.prepare(
      "SELECT id, title, agent, time_created, time_updated FROM session_v2 " +
      "WHERE parent_id = ? ORDER BY time_created DESC LIMIT ?",
    ).all(parentId, normalizeLimit(limit, 60));
    const descriptors = [];
    for (const row of rows) {
      const id = String(row.id || "").trim();
      if (!id) continue;
      const prompt = firstPromptForOpenCodeSession(db, id);
      descriptors.push({
        id,
        title: String(row.title || "").trim() || id,
        role: String(row.agent || "").trim() || null,
        agentType: null,
        status: null,
        preview: prompt || null,
        promptPreview: prompt || null,
        toolCallId: null,
        remoteId: id,
        updatedAt: Number(row.time_updated || row.time_created || 0) || 0,
      });
    }
    return descriptors;
  } catch (error) {
    throw new Error(`读取 OpenCode 子代理列表失败（${databaseFile}）：${error.message}`, {cause: error});
  } finally {
    db.close();
  }
}

function openCodeContentText(content) {
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return "";
  return content
    .filter(part => part && typeof part === "object" && part.type === "text")
    .map(part => String(part.text || ""))
    .filter(Boolean)
    .join("\n");
}

function formatToolBody(input, output) {
  const sections = [];
  if (input && typeof input === "object" && Object.keys(input).length > 0) {
    sections.push(`输入：\n${JSON.stringify(input, null, 2)}`);
  }
  if (output) sections.push(`输出：\n${output}`);
  return sections.join("\n\n");
}

export async function readOpenCodeSubagentTranscript({databaseFile, sessionId, limit = 240}) {
  const targetId = requireSafeId(sessionId, "OpenCode 子代理标识");
  const stat = await fsp.stat(databaseFile).catch(error => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat?.isFile()) return {sessionId: targetId, title: null, messages: []};
  const db = await openReadOnlyDatabase(databaseFile);
  try {
    const session = db.prepare("SELECT id, title, agent FROM session_v2 WHERE id = ?").get(targetId);
    const messages = db.prepare(
      "SELECT id, type, seq, data FROM session_message WHERE session_id = ? ORDER BY seq ASC",
    ).all(targetId);
    const parts = db.prepare(
      "SELECT p.message_id, p.ordinal, p.type, p.call_id, p.data, m.seq " +
      "FROM session_part p JOIN session_message m ON m.id = p.message_id " +
      "WHERE p.session_id = ? ORDER BY m.seq ASC, p.ordinal ASC",
    ).all(targetId);

    const events = [];
    for (const row of messages) {
      if (row.type !== "user") continue;
      let parsed;
      try {
        parsed = JSON.parse(String(row.data));
      } catch (error) {
        throw new Error(`OpenCode 子代理消息解析失败（${targetId}:${row.id}）：${error.message}`, {cause: error});
      }
      const text = String(parsed?.text || "").trim() || openCodeContentText(parsed?.content);
      const entry = makeEntry("user", "任务指令", text);
      if (entry) events.push({order: Number(row.seq || 0) * 1000, entry});
    }
    for (const row of parts) {
      let parsed;
      try {
        parsed = JSON.parse(String(row.data));
      } catch (error) {
        throw new Error(`OpenCode 子代理部件解析失败（${targetId}:${row.message_id}:${row.ordinal}）：${error.message}`, {cause: error});
      }
      const order = Number(row.seq || 0) * 1000 + Number(row.ordinal || 0);
      if (row.type === "text") {
        const entry = makeEntry("assistant", "子代理回复", parsed?.text);
        if (entry) events.push({order, entry});
      } else if (row.type === "reasoning") {
        const entry = makeEntry("thought", "推理过程", parsed?.text);
        if (entry) events.push({order, entry});
      } else if (row.type === "tool") {
        const state = parsed?.state || {};
        const name = String(parsed?.name || "tool").trim() || "tool";
        const errorText = state?.error?.message ? `错误：${state.error.message}` : "";
        const body = formatToolBody(state.input, [openCodeContentText(state.content), errorText].filter(Boolean).join("\n"));
        const entry = makeEntry("tool", `工具 · ${name}`, body);
        if (entry) events.push({order, entry});
      }
    }
    events.sort((a, b) => a.order - b.order);
    return {
      sessionId: targetId,
      title: String(session?.title || "").trim() || null,
      role: String(session?.agent || "").trim() || null,
      messages: trimTranscript(events.map(event => event.entry), limit),
    };
  } catch (error) {
    throw new Error(`读取 OpenCode 子代理轨迹失败（${databaseFile}）：${error.message}`, {cause: error});
  } finally {
    db.close();
  }
}

async function readJsonLines(filePath, {maxBytes, maxLines}) {
  let handle;
  try {
    const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
    handle = await fsp.open(filePath, flags);
    const stat = await handle.stat();
    if (!stat.isFile()) return {lines: [], mtimeMs: 0, size: 0};
    const toRead = Math.min(stat.size, maxBytes);
    const buffer = Buffer.allocUnsafe(toRead);
    const {bytesRead} = toRead > 0 ? await handle.read(buffer, 0, toRead, 0) : {bytesRead: 0};
    const text = buffer.subarray(0, bytesRead).toString("utf8");
    const lines = [];
    for (const raw of text.split(/\r?\n/)) {
      if (lines.length >= maxLines) break;
      const line = raw.trim();
      if (!line) continue;
      try {
        lines.push(JSON.parse(line));
      } catch {
        // A partially written trailing line is expected while the agent is live.
      }
    }
    return {lines, mtimeMs: stat.mtimeMs, size: stat.size};
  } catch (error) {
    if (error.code === "ENOENT") return null;
    throw error;
  } finally {
    if (handle) await handle.close();
  }
}

async function findOmpParentSession(agentDir, parentSessionId) {
  const sessionsRoot = path.join(agentDir, "sessions");
  const projectDirs = await fsp.readdir(sessionsRoot, {withFileTypes: true}).catch(error => {
    if (error.code === "ENOENT") return [];
    throw error;
  });
  const matches = [];
  for (const project of projectDirs) {
    if (!project.isDirectory()) continue;
    const projectDir = path.join(sessionsRoot, project.name);
    const files = await fsp.readdir(projectDir, {withFileTypes: true}).catch(() => []);
    for (const file of files) {
      if (!file.isFile() || !file.name.endsWith(".jsonl")) continue;
      const base = file.name.slice(0, -".jsonl".length);
      if (base === "changes" || base.endsWith(".lock")) continue;
      if (base === parentSessionId || base.endsWith(`_${parentSessionId}`)) {
        matches.push({
          projectDir,
          sessionBase: base,
          childDir: path.join(projectDir, base),
        });
      }
    }
  }
  return matches.sort((a, b) => b.sessionBase.localeCompare(a.sessionBase));
}

function readOmpSessionMeta(lines) {
  const meta = {sessionId: null, title: null, cwd: null, agent: null, task: null, parentToolCallId: null, timestamp: null};
  for (const row of lines) {
    if (!row || typeof row !== "object") continue;
    if (row.type === "session") {
      meta.sessionId = String(row.id || "").trim() || null;
      meta.cwd = String(row.cwd || "").trim() || null;
      meta.timestamp = String(row.timestamp || "").trim() || null;
    } else if (row.type === "title" && row.title) {
      meta.title = String(row.title).trim() || null;
    } else if (row.type === "session_init") {
      meta.agent = String(row.agent || "").trim() || null;
      meta.task = String(row.task || "").trim() || null;
      meta.parentToolCallId = String(row.parentToolCallId || "").trim() || null;
      if (!meta.timestamp) meta.timestamp = String(row.timestamp || "").trim() || null;
    }
  }
  return meta;
}

function readOmpUserText(lines) {
  for (const row of lines) {
    if (row?.type !== "message" || row?.message?.role !== "user") continue;
    const text = openCodeContentText(row.message.content);
    if (text.trim()) return text.replace(/\s+/g, " ").trim().slice(0, 320);
  }
  return "";
}

export async function listOmpSubagents({agentDir, parentSessionId, limit = 60}) {
  const parentId = requireSafeId(parentSessionId, "OMP 父会话标识");
  const matches = await findOmpParentSession(agentDir, parentId);
  if (matches.length === 0) return [];
  const max = normalizeLimit(limit, 60);
  const descriptors = [];
  for (const match of matches) {
    const children = await fsp.readdir(match.childDir, {withFileTypes: true}).catch(error => {
      if (error.code === "ENOENT") return [];
      throw error;
    });
    for (const child of children) {
      if (!child.isFile() || !child.name.endsWith(".jsonl")) continue;
      const jobId = child.name.slice(0, -".jsonl".length);
      if (jobId === match.sessionBase || jobId === "changes") continue;
      if (!SAFE_SESSION_ID_RE.test(jobId) || jobId === "." || jobId === "..") continue;
      const childFile = path.join(match.childDir, child.name);
      const read = await readJsonLines(childFile, {maxBytes: MAX_METADATA_BYTES, maxLines: 80});
      if (!read) continue;
      const meta = readOmpSessionMeta(read.lines);
      const preview = readOmpUserText(read.lines);
      descriptors.push({
        id: jobId,
        title: meta.title || jobId,
        role: meta.agent,
        agentType: meta.agent,
        status: null,
        preview: preview || meta.task?.slice(0, 220) || null,
        promptPreview: meta.task || preview || null,
        toolCallId: meta.parentToolCallId,
        remoteId: jobId,
        updatedAt: Math.round(read.mtimeMs) || 0,
      });
    }
  }
  return descriptors
    .sort((a, b) => b.updatedAt - a.updatedAt)
    .slice(0, max);
}

function ompToolCallBody(block) {
  const args = block?.arguments ?? block?.input ?? null;
  if (args == null) return "";
  if (typeof args === "string") return args;
  return JSON.stringify(args, null, 2);
}

export async function readOmpSubagentTranscript({agentDir, parentSessionId, subagentId, limit = 240}) {
  const parentId = requireSafeId(parentSessionId, "OMP 父会话标识");
  const jobId = requireSafeId(subagentId, "OMP 子代理标识");
  const matches = await findOmpParentSession(agentDir, parentId);
  for (const match of matches) {
    const childFile = path.join(match.childDir, `${jobId}.jsonl`);
    const read = await readJsonLines(childFile, {maxBytes: MAX_TRANSCRIPT_BYTES, maxLines: 4000});
    if (!read) continue;
    const entries = [];
    let prompted = false;
    for (const row of read.lines) {
      if (row?.type !== "message" || !row.message) continue;
      const message = row.message;
      const role = message.role;
      if (role === "user") {
        const text = openCodeContentText(message.content);
        const entry = makeEntry("user", prompted ? "用户消息" : "任务指令", text);
        if (entry) {
          entries.push(entry);
          prompted = true;
        }
      } else if (role === "assistant") {
        if (typeof message.content === "string") {
          const entry = makeEntry("assistant", "子代理回复", message.content);
          if (entry) entries.push(entry);
          continue;
        }
        for (const part of Array.isArray(message.content) ? message.content : []) {
          if (!part || typeof part !== "object") continue;
          if (part.type === "text") {
            const entry = makeEntry("assistant", "子代理回复", part.text);
            if (entry) entries.push(entry);
          } else if (part.type === "thinking") {
            const entry = makeEntry("thought", "推理过程", part.thinking || part.text);
            if (entry) entries.push(entry);
          } else if (part.type === "toolCall") {
            const name = String(part.name || "tool").trim() || "tool";
            const entry = makeEntry("tool", `工具调用 · ${name}`, ompToolCallBody(part));
            if (entry) entries.push(entry);
          }
        }
      } else if (role === "toolResult") {
        const name = String(message.toolName || "tool").trim() || "tool";
        const output = openCodeContentText(message.content);
        const errorText = message.isError ? `错误${output ? `：${output}` : ""}` : output;
        const entry = makeEntry("tool", `工具结果 · ${name}`, errorText);
        if (entry) entries.push(entry);
      }
    }
    const meta = readOmpSessionMeta(read.lines);
    return {
      sessionId: meta.sessionId || jobId,
      title: meta.title || jobId,
      role: meta.agent,
      messages: trimTranscript(entries, limit),
    };
  }
  return {sessionId: jobId, title: null, role: null, messages: []};
}

function normalizeMatchText(value) {
  return String(value || "").replace(/\s+/g, " ").trim().toLowerCase();
}

/** Pick the native child that best matches a tool-call hint, role or prompt preview. */
export function resolveNativeSubagentDescriptor(descriptors, {subagentId = "", role = "", prompt = "", title = ""} = {}) {
  const id = String(subagentId || "").trim();
  if (id) {
    const hit = descriptors.find(item => item.id === id || item.remoteId === id);
    if (hit) return hit;
  }
  const promptText = normalizeMatchText(prompt);
  const titleText = normalizeMatchText(title);
  const roleText = normalizeMatchText(role);
  if (titleText) {
    const hit = descriptors.find(item => normalizeMatchText(item.title) === titleText);
    if (hit) return hit;
  }
  if (roleText) {
    const hit = descriptors.find(item => normalizeMatchText(item.role) === roleText);
    if (hit) return hit;
  }
  if (promptText.length >= 12) {
    const probe = promptText.slice(0, 96);
    const hit = descriptors.find(item => {
      const candidate = normalizeMatchText(item.promptPreview || item.preview);
      if (!candidate) return false;
      const head = candidate.slice(0, 96);
      return candidate.startsWith(probe) || promptText.startsWith(head);
    });
    if (hit) return hit;
  }
  if (descriptors.length === 1 && !id && promptText.length < 12 && !titleText && !roleText) {
    return descriptors[0];
  }
  return null;
}

