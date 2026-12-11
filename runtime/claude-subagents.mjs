import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";

const SAFE_ID_RE = /^[a-zA-Z0-9._-]{4,160}$/;

function normalizePrompt(text) {
  return String(text || "")
    .replace(/\r\n/g, "\n")
    .replace(/\s+/g, " ")
    .trim()
    .toLowerCase();
}

function promptsMatchLoose(a, b) {
  const na = normalizePrompt(a);
  const nb = normalizePrompt(b);
  if (!na || !nb) return false;
  const minLen = Math.min(na.length, nb.length);
  if (minLen < 20) return na === nb;
  const probe = Math.min(minLen, 120);
  const pa = na.slice(0, probe);
  const pb = nb.slice(0, probe);
  if (pa === pb || na.startsWith(pb) || nb.startsWith(pa)) return true;
  if (probe >= 40 && nb.includes(pa.slice(0, 48))) return true;
  return false;
}

function firstLine(text) {
  const clean = String(text || "").replace(/\r\n/g, "\n").trim();
  if (!clean) return "";
  return (clean.split("\n").map(l => l.trim()).find(Boolean) || "").slice(0, 80);
}

function extractMessageText(content) {
  if (typeof content === "string") return content.trim();
  if (!Array.isArray(content)) return "";
  const parts = [];
  for (const block of content) {
    if (typeof block === "string") {
      if (block.trim()) parts.push(block.trim());
    } else if (block && typeof block === "object") {
      if (block.type === "text" && typeof block.text === "string" && block.text.trim()) {
        parts.push(block.text.trim());
      }
    }
  }
  return parts.join("\n").trim();
}

async function readFirstPromptFromJsonl(filePath) {
  let fh = null;
  try {
    fh = await fs.open(filePath, "r");
    const buf = Buffer.alloc(16384);
    const {bytesRead} = await fh.read(buf, 0, buf.length, 0);
    if (bytesRead <= 0) return "";
    const text = buf.subarray(0, bytesRead).toString("utf8");
    const lines = text.split(/\r?\n/);
    for (let i = 0; i < Math.min(lines.length, 10); i++) {
      const trimmed = lines[i].trim();
      if (!trimmed.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(trimmed); } catch { continue; }
      if (obj.type === "user" || obj.message?.role === "user") {
        const extracted = extractMessageText(obj.message?.content ?? obj.content);
        if (extracted) return extracted;
      }
    }
  } catch {
    return "";
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
  return "";
}

async function readAllMessagesFromJsonl(filePath, maxLines = 400) {
  const raw = await fs.readFile(filePath, "utf8").catch(() => "");
  if (!raw) return [];
  const out = [];
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed.startsWith("{")) continue;
    let obj;
    try { obj = JSON.parse(trimmed); } catch { continue; }
    if (obj.type === "user" || obj.type === "assistant") {
      out.push(obj);
      if (out.length >= maxLines) break;
    }
  }
  return out;
}

export async function inspectClaudeSubagentDiskMetadata(sessionId, {
  configDir = process.env.CLAUDE_CONFIG_DIR || path.join(process.env.HOME || os.homedir() || "/home/agent", ".claude"),
} = {}) {
  const sid = String(sessionId || "").trim();
  if (!SAFE_ID_RE.test(sid)) return [];
  const projectsDir = path.join(configDir, "projects");
  const projectEntries = await fs.readdir(projectsDir, {withFileTypes: true}).catch(() => []);
  const byId = new Map();

  for (const proj of projectEntries) {
    if (!proj.isDirectory()) continue;
    const subDir = path.join(projectsDir, proj.name, sid, "subagents");
    const files = await fs.readdir(subDir, {withFileTypes: true}).catch(() => null);
    if (!Array.isArray(files)) continue;

    for (const entry of files) {
      if (!entry.isFile() || !entry.name.startsWith("agent-")) continue;
      let agentId = "";
      let kind = "";
      if (entry.name.endsWith(".meta.json")) {
        agentId = entry.name.slice("agent-".length, -".meta.json".length);
        kind = "meta";
      } else if (entry.name.endsWith(".jsonl")) {
        agentId = entry.name.slice("agent-".length, -".jsonl".length);
        kind = "jsonl";
      } else {
        continue;
      }
      if (!agentId || !SAFE_ID_RE.test(agentId)) continue;
      const cur = byId.get(agentId) || {
        id: agentId,
        title: "",
        role: "",
        agentType: "",
        description: "",
        toolUseId: "",
        parentAgentId: "",
        promptPreview: "",
        updatedAt: 0,
        jsonlPath: "",
      };
      const fullPath = path.join(subDir, entry.name);
      const st = await fs.stat(fullPath).catch(() => null);
      if (st?.mtimeMs && st.mtimeMs > cur.updatedAt) cur.updatedAt = Math.round(st.mtimeMs);
      if (kind === "meta") {
        const rawMeta = await fs.readFile(fullPath, "utf8").catch(() => "");
        try {
          const meta = JSON.parse(rawMeta);
          if (meta && typeof meta === "object") {
            cur.agentType = String(meta.agentType || meta.agent_type || cur.agentType || "").trim();
            cur.description = String(meta.description || meta.title || cur.description || "").trim();
            cur.role = String(meta.role || meta.name || cur.role || "").trim();
            cur.toolUseId = String(meta.toolUseId || meta.tool_use_id || cur.toolUseId || "").trim();
            cur.parentAgentId = String(meta.parentAgentId || meta.parent_agent_id || cur.parentAgentId || "").trim();
          }
        } catch {}
      } else if (kind === "jsonl") {
        cur.jsonlPath = fullPath;
        if (!cur.promptPreview) {
          const fp = await readFirstPromptFromJsonl(fullPath);
          if (fp) cur.promptPreview = fp.slice(0, 320);
        }
      }
      byId.set(agentId, cur);
    }
  }

  const details = [];
  for (const d of byId.values()) {
    const title = d.description || d.role || firstLine(d.promptPreview) || d.agentType || d.id.slice(0, 12);
    details.push({
      id: d.id,
      title: title.slice(0, 120),
      role: d.role || d.description || "",
      agentType: d.agentType || "",
      description: d.description || "",
      toolUseId: d.toolUseId || "",
      parentAgentId: d.parentAgentId || "",
      promptPreview: d.promptPreview || "",
      updatedAt: d.updatedAt || 0,
      jsonlPath: d.jsonlPath || "",
    });
  }
  details.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  return details;
}

export function resolveClaudeSubagentFromDetails(details, {
  agentId = "",
  toolUseId = "",
  role = "",
  prompt = "",
} = {}) {
  const list = Array.isArray(details) ? details : [];
  const cleanAgentId = String(agentId || "").trim();
  const cleanToolUseId = String(toolUseId || "").trim() || (/^(?:toolu_|call_)/i.test(cleanAgentId) ? cleanAgentId : "");
  const cleanRole = String(role || "").trim();
  const cleanPrompt = String(prompt || "").trim();

  if (cleanAgentId && !/^(?:toolu_|call_)/i.test(cleanAgentId)) {
    const exact = list.find(d => d.id.toLowerCase() === cleanAgentId.toLowerCase());
    if (exact) return exact;
    if (cleanAgentId.length >= 6) {
      const pref = list.find(d => d.id.toLowerCase().startsWith(cleanAgentId.toLowerCase()));
      if (pref) return pref;
    }
  }
  if (cleanToolUseId) {
    const byTool = list.find(d => d.toolUseId && d.toolUseId === cleanToolUseId);
    if (byTool) return byTool;
  }
  if (cleanPrompt) {
    const byPrompt = list.find(d =>
      (d.promptPreview && promptsMatchLoose(d.promptPreview, cleanPrompt)) ||
      (d.description && promptsMatchLoose(d.description, cleanPrompt)),
    );
    if (byPrompt) return byPrompt;
  }
  if (cleanRole) {
    const needle = cleanRole.toLowerCase();
    const byRole = list.find(d =>
      String(d.description || "").trim().toLowerCase() === needle ||
      String(d.role || "").trim().toLowerCase() === needle ||
      String(d.title || "").trim().toLowerCase() === needle ||
      String(d.agentType || "").trim().toLowerCase() === needle,
    );
    if (byRole) return byRole;
  }
  return null;
}

export async function listClaudeSubagentsMerged(sdk, sessionId, {dir, configDir} = {}) {
  let sdkIds = [];
  if (typeof sdk?.listSubagents === "function") {
    try {
      const first = await sdk.listSubagents(sessionId, dir ? {dir} : {});
      if (Array.isArray(first)) sdkIds = first.map(x => String(x || "").trim()).filter(Boolean);
    } catch {}
    if (sdkIds.length === 0 && dir) {
      try {
        const retry = await sdk.listSubagents(sessionId, {});
        if (Array.isArray(retry)) sdkIds = retry.map(x => String(x || "").trim()).filter(Boolean);
      } catch {}
    }
  }

  const diskDetails = await inspectClaudeSubagentDiskMetadata(sessionId, configDir ? {configDir} : {});
  const byId = new Map();
  for (const d of diskDetails) byId.set(d.id, d);
  for (const id of sdkIds) {
    if (!byId.has(id)) {
      byId.set(id, {
        id,
        title: id.slice(0, 12),
        role: "",
        agentType: "",
        description: "",
        toolUseId: "",
        parentAgentId: "",
        promptPreview: "",
        updatedAt: 0,
        jsonlPath: "",
      });
    }
  }

  const merged = [...byId.values()].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  return {
    subagents: merged.map(d => d.id),
    details: merged.map(({jsonlPath: _omit, ...rest}) => rest),
    _internalDetails: merged,
  };
}

export async function getClaudeSubagentMessagesMerged(sdk, sessionId, {
  agentId = "",
  toolUseId = "",
  role = "",
  prompt = "",
  dir,
  configDir,
} = {}) {
  const cleanAgentId = String(agentId || "").trim();
  const looksSynthetic = !cleanAgentId || /^(?:toolu_|call_)/i.test(cleanAgentId);
  let resolvedId = looksSynthetic ? "" : cleanAgentId;
  let matchedDetail = null;

  const trySdkFetch = async (id) => {
    if (!id || typeof sdk?.getSubagentMessages !== "function") return [];
    let msgs = [];
    try {
      const first = await sdk.getSubagentMessages(sessionId, id, dir ? {dir} : {});
      if (Array.isArray(first)) msgs = first;
    } catch {}
    if (msgs.length === 0 && dir) {
      try {
        const retry = await sdk.getSubagentMessages(sessionId, id, {});
        if (Array.isArray(retry)) msgs = retry;
      } catch {}
    }
    return msgs;
  };

  let messages = resolvedId ? await trySdkFetch(resolvedId) : [];

  if (messages.length === 0 || looksSynthetic) {
    const { _internalDetails } = await listClaudeSubagentsMerged(sdk, sessionId, {dir, configDir});
    matchedDetail = resolveClaudeSubagentFromDetails(_internalDetails, {
      agentId: cleanAgentId,
      toolUseId,
      role,
      prompt,
    });
    if (matchedDetail && matchedDetail.id !== resolvedId) {
      resolvedId = matchedDetail.id;
      messages = await trySdkFetch(resolvedId);
    }
    if (messages.length === 0 && matchedDetail?.jsonlPath) {
      messages = await readAllMessagesFromJsonl(matchedDetail.jsonlPath);
    }
  }

  return {
    agentId: resolvedId || cleanAgentId || null,
    title: matchedDetail?.title || null,
    messages: Array.isArray(messages) ? messages : [],
  };
}
