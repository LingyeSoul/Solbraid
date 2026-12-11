import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import os from "node:os";

// ============================================================================
// 1. Minimal Protobuf Wire Decoder (ported from agy-nexus protobuf.mjs)
//    Decodes Antigravity ~/.gemini/antigravity-cli/conversations/<id>.db
// ============================================================================

export function readVarint(buf, offset) {
  let result = 0n;
  let shift = 0n;
  let pos = offset;
  while (pos < buf.length) {
    const byte = buf[pos++];
    result |= BigInt(byte & 0x7f) << shift;
    if ((byte & 0x80) === 0) return {value: result, offset: pos};
    shift += 7n;
    if (shift > 63n) throw new Error("Varint overflow");
  }
  throw new Error("Unexpected EOF reading varint");
}

export function decodeProtoFields(buf, start = 0, end = buf.length) {
  const fields = [];
  let offset = start;
  while (offset < end) {
    let tag;
    try {
      const r = readVarint(buf, offset);
      tag = r.value;
      offset = r.offset;
    } catch {
      break;
    }
    const fieldNo = Number(tag >> 3n);
    const wireType = Number(tag & 7n);
    if (fieldNo <= 0) break;
    if (wireType === 0) {
      try {
        const r = readVarint(buf, offset);
        offset = r.offset;
        fields.push({fieldNo, wireType, value: r.value});
      } catch {
        break;
      }
    } else if (wireType === 1) {
      if (offset + 8 > end) break;
      fields.push({fieldNo, wireType, value: buf.subarray(offset, offset + 8)});
      offset += 8;
    } else if (wireType === 2) {
      let len;
      try {
        const r = readVarint(buf, offset);
        len = Number(r.value);
        offset = r.offset;
      } catch {
        break;
      }
      if (len < 0 || offset + len > end) break;
      fields.push({fieldNo, wireType, value: buf.subarray(offset, offset + len)});
      offset += len;
    } else if (wireType === 5) {
      if (offset + 4 > end) break;
      fields.push({fieldNo, wireType, value: buf.subarray(offset, offset + 4)});
      offset += 4;
    } else {
      break;
    }
  }
  return fields;
}

export function tryUtf8(buf) {
  try {
    const str = buf.toString("utf8");
    for (let i = 0; i < str.length; i++) {
      const c = str.charCodeAt(i);
      if ((c < 0x20 && c !== 0x09 && c !== 0x0a && c !== 0x0d) || c === 0xfffd) return null;
    }
    return str;
  } catch {
    return null;
  }
}

export function decodeTimestampMs(buf) {
  const fields = decodeProtoFields(buf);
  let seconds = 0n;
  let nanos = 0n;
  for (const f of fields) {
    if (f.fieldNo === 1 && f.wireType === 0) seconds = BigInt.asIntN(64, f.value);
    if (f.fieldNo === 2 && f.wireType === 0) nanos = BigInt.asIntN(32, f.value);
  }
  if (seconds <= 1577836800n || seconds >= 4102444800n) return null;
  return Number(seconds) * 1000 + Math.floor(Number(nanos) / 1e6);
}

export function decodeTokenUsageProto(buf) {
  const fields = decodeProtoFields(buf);
  let model = "";
  let inputTokens = 0;
  let outputTokens = 0;
  let totalTokens = 0;
  let cacheReadTokens = 0;
  let thinkingTokens = 0;
  let apiProvider = "";
  for (const f of fields) {
    if (f.fieldNo === 1 && f.wireType === 2) model = tryUtf8(f.value) || "";
    else if (f.fieldNo === 2 && f.wireType === 0) inputTokens = Number(f.value);
    else if (f.fieldNo === 3 && f.wireType === 0) outputTokens = Number(f.value);
    else if (f.fieldNo === 4 && f.wireType === 0) totalTokens = Number(f.value);
    else if (f.fieldNo === 5 && f.wireType === 0) cacheReadTokens = Number(f.value);
    else if (f.fieldNo === 6 && f.wireType === 2) apiProvider = tryUtf8(f.value) || "";
    else if (f.fieldNo === 11 && f.wireType === 0) thinkingTokens = Number(f.value);
  }
  return {model, inputTokens, outputTokens, totalTokens, cacheReadTokens, thinkingTokens, apiProvider};
}

export function decodeCallRecordProto(buf) {
  const fields = decodeProtoFields(buf);
  let startTimeMs = null;
  let endTimeMs = null;
  let ttftMs = null;
  let usage = null;
  let stopReason = "";
  for (const f of fields) {
    if (f.fieldNo === 1 && f.wireType === 2) {
      for (const sf of decodeProtoFields(f.value)) {
        if (sf.fieldNo === 2 && sf.wireType === 2) startTimeMs = decodeTimestampMs(sf.value);
        if (sf.fieldNo === 3 && sf.wireType === 2) endTimeMs = decodeTimestampMs(sf.value);
      }
    } else if (f.fieldNo === 2 && f.wireType === 2) {
      for (const sf of decodeProtoFields(f.value)) {
        if (sf.fieldNo === 2 && sf.wireType === 2) usage = decodeTokenUsageProto(sf.value);
        else if (sf.fieldNo === 6 && sf.wireType === 2) stopReason = tryUtf8(sf.value) || "";
        else if (sf.fieldNo === 10 && sf.wireType === 2) {
          const tf = decodeProtoFields(sf.value);
          let s = 0n, n = 0n;
          for (const x of tf) {
            if (x.fieldNo === 1 && x.wireType === 0) s = BigInt.asIntN(64, x.value);
            if (x.fieldNo === 2 && x.wireType === 0) n = BigInt.asIntN(32, x.value);
          }
          ttftMs = Number(s) * 1000 + Math.round(Number(n) / 1e6);
        }
      }
    }
  }
  if (!usage) return null;
  const durationMs = startTimeMs && endTimeMs && endTimeMs >= startTimeMs ? endTimeMs - startTimeMs : null;
  return {startTimeMs, endTimeMs, durationMs, ttftMs, stopReason, ...usage};
}

export function decodeGenMetadataBlob(rawValue) {
  const buf = Buffer.isBuffer(rawValue) ? rawValue : Buffer.from(String(rawValue || ""), "base64");
  const records = [];
  for (const f of decodeProtoFields(buf)) {
    if (f.fieldNo === 1 && f.wireType === 2) {
      for (const ef of decodeProtoFields(f.value)) {
        if (ef.fieldNo === 2 && ef.wireType === 2) {
          const rec = decodeCallRecordProto(ef.value);
          if (rec) records.push(rec);
        }
      }
    }
  }
  return records;
}

// ============================================================================
// 2. 3-Agent On-Disk Session Context & Usage Readers
// ============================================================================

export function inferContextWindowForModel(model = "", agent = "") {
  const m = String(model || "").trim().toLowerCase();
  if (m.includes("[1m]") || m.includes("1m-context")) return 1_000_000;
  if (m.startsWith("gemini") || m.includes("gemini-")) return 1_048_576;
  if (m.startsWith("gpt-4.1")) return 1_047_576;
  if (m.startsWith("gpt-6.2-sol") || m.startsWith("gpt-6.1-sol") || m.startsWith("gpt-6.1-terra")) return 500_000;
  if (m.startsWith("gpt-daybreak-red")) return 372_000;
  if (m.startsWith("gpt-6") || m.startsWith("gpt-5") || m.includes("codex") || m.startsWith("gpt-daybreak")) return 272_000;
  if (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")) return 200_000;
  if (m.startsWith("claude") || m.includes("claude-") || m === "sonnet" || m === "opus" || m === "haiku" || m === "fable") return 200_000;
  if (m.includes("qwen3") || m.includes("qwen-3")) return 262_144;
  if (m.includes("kimi") || m.includes("moonshot") || m.includes("grok-4") || m.includes("grok-3") || m.includes("doubao")) return 256_000;
  if (m.includes("glm-5") || m.includes("minimax")) return 200_000;
  if (m.includes("deepseek") || m.includes("glm-4") || m.includes("gpt-4") || m.includes("gpt-oss") || m.includes("qwen")) return 128_000;
  if (agent === "antigravity") return 1_048_576;
  if (agent === "codex") return 272_000;
  return 200_000;
}

let cachedDatabaseSync = undefined;
async function getNodeSqliteDatabaseSync() {
  if (cachedDatabaseSync !== undefined) return cachedDatabaseSync;
  try {
    const mod = await import("node:sqlite");
    cachedDatabaseSync = mod?.DatabaseSync || null;
  } catch {
    cachedDatabaseSync = null;
  }
  return cachedDatabaseSync;
}

export function decodeDurationMs(buf) {
  if (!buf || !buf.length) return null;
  const fields = decodeProtoFields(buf);
  let seconds = 0n;
  let nanos = 0n;
  for (const f of fields) {
    if (f.fieldNo === 1 && f.wireType === 0) seconds = BigInt.asIntN(64, f.value);
    if (f.fieldNo === 2 && f.wireType === 0) nanos = BigInt.asIntN(32, f.value);
  }
  const ms = Number(seconds) * 1000 + Number(nanos) / 1e6;
  return Number.isFinite(ms) && ms >= 0 ? ms : null;
}

export function decodeAgyGenerationProto(rawBuf) {
  const buf = Buffer.isBuffer(rawBuf) ? rawBuf : Buffer.from(rawBuf || []);
  if (!buf.length) return null;
  let chatBuf = null;
  let executionId = "";
  let errorText = "";
  const stepIndices = [];
  for (const f of decodeProtoFields(buf)) {
    if (f.fieldNo === 1 && f.wireType === 2) chatBuf = f.value;
    else if (f.fieldNo === 2 && f.wireType === 0) stepIndices.push(Number(f.value));
    else if (f.fieldNo === 2 && f.wireType === 2) {
      let off = 0;
      while (off < f.value.length) {
        try {
          const r = readVarint(f.value, off);
          stepIndices.push(Number(r.value));
          off = r.offset;
        } catch { break; }
      }
    } else if (f.fieldNo === 4 && f.wireType === 2) executionId = tryUtf8(f.value) || "";
    else if (f.fieldNo === 5 && f.wireType === 2) errorText = tryUtf8(f.value) || "";
  }
  if (!chatBuf) return null;

  let usageBuf = null;
  let startBuf = null;
  let ttftMs = null;
  let streamingMs = null;
  let modelId = "";
  let modelDisplay = "";
  let requestId = "";
  for (const cf of decodeProtoFields(chatBuf)) {
    if (cf.fieldNo === 4 && cf.wireType === 2) usageBuf = cf.value;
    else if (cf.fieldNo === 9 && cf.wireType === 2) startBuf = cf.value;
    else if (cf.fieldNo === 11 && cf.wireType === 2) ttftMs = decodeDurationMs(cf.value);
    else if (cf.fieldNo === 12 && cf.wireType === 2) streamingMs = decodeDurationMs(cf.value);
    else if (cf.fieldNo === 19 && cf.wireType === 2) modelId = tryUtf8(cf.value) || "";
    else if (cf.fieldNo === 21 && cf.wireType === 2) modelDisplay = tryUtf8(cf.value) || "";
    else if (cf.fieldNo === 20 && cf.wireType === 2) {
      let k = "", v = "";
      for (const kv of decodeProtoFields(cf.value)) {
        if (kv.fieldNo === 1 && kv.wireType === 2) k = tryUtf8(kv.value) || "";
        else if (kv.fieldNo === 2 && kv.wireType === 2) v = tryUtf8(kv.value) || "";
      }
      if (k === "request_id" && v) requestId = v;
    }
  }
  if (!usageBuf) return null;

  let inputTokens = 0;
  let outputTokens = 0;
  let cacheReadTokens = 0;
  let thinkingTokens = 0;
  let responseTokens = 0;
  for (const uf of decodeProtoFields(usageBuf)) {
    if (uf.fieldNo === 2 && uf.wireType === 0) inputTokens = Number(uf.value);
    else if (uf.fieldNo === 3 && uf.wireType === 0) outputTokens = Number(uf.value);
    else if (uf.fieldNo === 5 && uf.wireType === 0) cacheReadTokens = Number(uf.value);
    else if (uf.fieldNo === 9 && uf.wireType === 0) thinkingTokens = Number(uf.value);
    else if (uf.fieldNo === 10 && uf.wireType === 0) responseTokens = Number(uf.value);
  }

  let contextUsed = 0;
  let contextWindow = 0;
  if (startBuf) {
    for (const sf of decodeProtoFields(startBuf)) {
      if (sf.fieldNo === 10 && sf.wireType === 2) {
        for (const cx of decodeProtoFields(sf.value)) {
          if (cx.fieldNo === 1 && cx.wireType === 0) contextUsed = Number(cx.value);
          else if (cx.fieldNo === 4 && cx.wireType === 0) contextWindow = Number(cx.value);
        }
      }
    }
  }

  return {
    executionId,
    errorText,
    stepIndices,
    requestId,
    model: modelId || modelDisplay || "",
    modelDisplay: modelDisplay || modelId || "",
    inputTokens: Math.max(0, inputTokens),
    cacheReadTokens: Math.max(0, cacheReadTokens),
    outputTokens: Math.max(0, outputTokens),
    thinkingTokens: Math.max(0, thinkingTokens),
    responseTokens: Math.max(0, responseTokens),
    ttftMs: ttftMs != null ? Math.max(0, Math.round(ttftMs)) : 0,
    streamingMs: streamingMs != null ? Math.max(0, Math.round(streamingMs)) : 0,
    contextUsed: Math.max(0, contextUsed),
    contextWindow: Math.max(0, contextWindow),
  };
}

function decodeStepTimestampMs(rawBuf) {
  if (!rawBuf || !rawBuf.length) return null;
  let best = null;
  for (const f of decodeProtoFields(Buffer.from(rawBuf))) {
    // 8=completed, 7=finished, 6=viewable, 1=created, 32=started
    if ((f.fieldNo === 8 || f.fieldNo === 7 || f.fieldNo === 6 || f.fieldNo === 1 || f.fieldNo === 32) && f.wireType === 2) {
      const ts = decodeTimestampMs(f.value);
      if (ts && (!best || f.fieldNo === 8 || f.fieldNo === 7)) best = ts;
    }
  }
  return best;
}

const agyDbTelemetryCache = new Map();

function readSqliteChangeStamp(filePath) {
  let fd = -1;
  try {
    const s = fs.statSync(filePath);
    fd = fs.openSync(filePath, "r");
    const buf = Buffer.allocUnsafe(100);
    const n = fs.readSync(fd, buf, 0, 100, 0);
    const chg = n >= 28 ? buf.readUInt32BE(24) : 0;
    const pages = n >= 32 ? buf.readUInt32BE(28) : 0;
    return `${s.mtimeMs}:${s.size}:${chg}:${pages}`;
  } catch {
    return "";
  } finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch {}
    }
  }
}

export async function readAntigravitySessionTelemetry(sidOrOpts = {}, maybeOpts = {}) {
  const opts = typeof sidOrOpts === "string" ? {...maybeOpts, remoteSessionId: sidOrOpts} : (sidOrOpts || {});
  const home = opts.home || process.env.HOME || os.homedir();
  const localRecord = opts.localRecord || null;
  const sid = String(opts.remoteSessionId || opts.sessionId || localRecord?.remoteSessionId || "").trim();
  const fallbackModel = String(opts.model || localRecord?.model || "gemini-4-neon");
  const fallbackWindow = Number(localRecord?.lastContextWindow) > 0
    ? Number(localRecord.lastContextWindow)
    : inferContextWindowForModel(fallbackModel, "antigravity");
  const fallbackUsed = Number(localRecord?.lastContextUsed) > 0 ? Number(localRecord.lastContextUsed) : 0;

  const dbCandidates = [];
  if (sid && /^[a-zA-Z0-9._-]{4,128}$/.test(sid)) {
    dbCandidates.push(
      path.join(home, ".gemini", "antigravity-cli", "conversations", `${sid}.db`),
      path.join(home, ".gemini", "antigravity", "conversations", `${sid}.db`),
    );
  }
  const dbPath = dbCandidates.find(p => fs.existsSync(p));
  let steps = [];
  if (dbPath) {
    // 同时检查主库（含 SQLite Header 事务变更计数器 offset 24）与 WAL 文件时间戳/大小，同毫秒同页写入也能精准感知
    const stamp = `${readSqliteChangeStamp(dbPath)}|${readSqliteChangeStamp(`${dbPath}-wal`)}`;
    const cached = agyDbTelemetryCache.get(dbPath);
    if (cached && cached.stamp === stamp) {
      steps = cached.steps;
    } else {
      const DatabaseSync = await getNodeSqliteDatabaseSync();
      if (DatabaseSync) {
        let db = null;
        try {
          db = new DatabaseSync(dbPath, {readOnly: true});
          try { db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=1000;"); } catch {}
          const tableSet = new Set(
            db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all().map(r => r.name),
          );
          if (tableSet.has("gen_metadata")) {
            const stepTimes = new Map();
            if (tableSet.has("steps")) {
              for (const sRow of db.prepare("SELECT idx, metadata FROM steps ORDER BY idx").all()) {
                if (!sRow?.metadata) continue;
                const ts = decodeStepTimestampMs(sRow.metadata);
                if (ts) stepTimes.set(Number(sRow.idx), ts);
              }
            }
            const genRows = db.prepare("SELECT idx, data FROM gen_metadata ORDER BY idx").all();
            for (const gRow of genRows) {
              if (!gRow?.data) continue;
              const g = decodeAgyGenerationProto(gRow.data);
              if (!g) continue;
              const totalIn = g.inputTokens + g.cacheReadTokens;
              const outTok = g.outputTokens;
              if (totalIn <= 0 && outTok <= 0) continue;
              let stepTs = null;
              for (const sIdx of g.stepIndices) {
                const candidate = stepTimes.get(sIdx);
                if (candidate && (!stepTs || candidate > stepTs)) stepTs = candidate;
              }
              const modelName = g.model || fallbackModel;
              const ctxUsed = g.contextUsed > 0 ? g.contextUsed : (totalIn + outTok);
              const ctxWin = g.contextWindow > 0 ? g.contextWindow : inferContextWindowForModel(modelName, "antigravity");
              const durationMs = Math.max(1, g.ttftMs + g.streamingMs);
              const dedupeKey = g.requestId
                ? `agy:${sid}:req:${g.requestId}`
                : `agy:${sid}:gen:${gRow.idx}:${totalIn}:${outTok}`;
              steps.push({
                stepIndex: Number(gRow.idx),
                dedupeKey,
                t: stepTs || Date.now(),
                model: modelName,
                in: totalIn,
                uncachedIn: g.inputTokens,
                cacheRead: g.cacheReadTokens,
                cacheWrite: 0,
                out: outTok,
                reasoning: g.thinkingTokens,
                ms: durationMs,
                ttftMs: g.ttftMs,
                genMs: g.streamingMs,
                streamed: g.ttftMs > 0 || g.streamingMs > 0,
                contextUsed: ctxUsed,
                contextWindow: ctxWin,
              });
            }
          } else if (tableSet.has("state")) {
            const row = db.prepare("SELECT value FROM state WHERE key = 'gen_metadata'").get();
            if (row?.value) {
              const decoded = decodeGenMetadataBlob(row.value);
              for (let i = 0; i < decoded.length; i++) {
                const r = decoded[i];
                const uncachedIn = Math.max(0, Number(r.inputTokens || 0));
                const cacheRead = Math.max(0, Number(r.cacheReadTokens || 0));
                const outTok = Math.max(0, Number(r.outputTokens || 0));
                const thinkingTok = Math.max(0, Number(r.thinkingTokens || 0));
                const totalIn = uncachedIn + cacheRead;
                const ctxUsed = totalIn + outTok;
                steps.push({
                  stepIndex: i,
                  dedupeKey: `agy:${sid}:step:${i}:${r.startTimeMs || 0}:${totalIn}:${outTok}`,
                  t: r.endTimeMs || r.startTimeMs || Date.now(),
                  model: r.model || fallbackModel,
                  in: totalIn,
                  uncachedIn,
                  cacheRead,
                  cacheWrite: 0,
                  out: outTok,
                  reasoning: thinkingTok,
                  ms: Math.max(1, Number(r.durationMs || 1)),
                  ttftMs: Math.max(0, Number(r.ttftMs || 0)),
                  genMs: 0,
                  streamed: Number(r.ttftMs || 0) > 0,
                  contextUsed: ctxUsed,
                  contextWindow: inferContextWindowForModel(r.model || fallbackModel, "antigravity"),
                });
              }
            }
          }
          agyDbTelemetryCache.set(dbPath, {stamp, steps});
          if (agyDbTelemetryCache.size > 12) agyDbTelemetryCache.delete(agyDbTelemetryCache.keys().next().value);
        } catch {} finally {
          try { db?.close(); } catch {}
        }
      }
    }
  }

  if (steps.length > 0) {
    const last = steps[steps.length - 1];
    const sessionTotalTokens = steps.reduce((acc, s) => acc + s.in + s.out, 0);
    return {
      agent: "antigravity",
      remoteSessionId: sid,
      model: last.model || fallbackModel,
      contextUsed: last.contextUsed,
      contextWindow: last.contextWindow || fallbackWindow,
      inputTokens: last.in,
      totalInputTokens: last.in,
      cachedInputTokens: last.cacheRead,
      cacheWriteTokens: 0,
      outputTokens: last.out,
      totalOutputTokens: last.out,
      reasoningTokens: last.reasoning,
      sessionTotalTokens,
      totalTokens: sessionTotalTokens,
      stepCount: steps.length,
      steps,
    };
  }

  return {
    agent: "antigravity",
    remoteSessionId: sid,
    model: fallbackModel,
    contextUsed: fallbackUsed,
    contextWindow: fallbackWindow,
    inputTokens: fallbackUsed,
    totalInputTokens: fallbackUsed,
    cachedInputTokens: 0,
    cacheWriteTokens: 0,
    outputTokens: 0,
    totalOutputTokens: 0,
    reasoningTokens: 0,
    sessionTotalTokens: fallbackUsed,
    totalTokens: fallbackUsed,
    stepCount: 0,
    steps: [],
  };
}

async function findFileContainingName(rootDir, targetSubstr, maxDepth = 5) {
  const matches = [];
  async function walk(dir, depth) {
    if (depth > maxDepth) return;
    const entries = await fsp.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) {
        await walk(full, depth + 1);
      } else if (ent.isFile() && ent.name.endsWith(".jsonl") && ent.name.includes(targetSubstr)) {
        const st = await fsp.stat(full).catch(() => null);
        matches.push({path: full, mtimeMs: st?.mtimeMs || 0});
      }
    }
  }
  await walk(rootDir, 0);
  matches.sort((a, b) => b.mtimeMs - a.mtimeMs);
  return matches[0]?.path || null;
}

const telemetryFileCache = new Map(); // cacheKey -> {path, sig, fallbackModel, result}
const TELEMETRY_CACHE_MAX = 64;

function putTelemetryCache(key, entry) {
  telemetryFileCache.delete(key);
  telemetryFileCache.set(key, entry);
  while (telemetryFileCache.size > TELEMETRY_CACHE_MAX) {
    telemetryFileCache.delete(telemetryFileCache.keys().next().value);
  }
}

async function resolveCachedSessionFile(cacheKey, rootDir, targetSubstr, maxDepth, fallbackModel) {
  const cached = telemetryFileCache.get(cacheKey);
  if (cached?.path) {
    const st = await fsp.stat(cached.path).catch(() => null);
    if (st && st.isFile()) {
      const sig = `${st.ino}:${st.size}:${Math.trunc(st.mtimeMs)}`;
      if (cached.sig === sig && cached.fallbackModel === fallbackModel) {
        return {hit: true, result: cached.result, filePath: cached.path, sig};
      }
      return {hit: false, filePath: cached.path, sig};
    }
    telemetryFileCache.delete(cacheKey);
  }
  const found = await findFileContainingName(rootDir, targetSubstr, maxDepth);
  if (!found) return {hit: false, filePath: null, sig: ""};
  const st = await fsp.stat(found).catch(() => null);
  const sig = st ? `${st.ino}:${st.size}:${Math.trunc(st.mtimeMs)}` : "";
  return {hit: false, filePath: found, sig};
}

export async function readCodexSessionTelemetry(tidOrOpts = {}, maybeOpts = {}) {
  const opts = typeof tidOrOpts === "string" ? {...maybeOpts, threadId: tidOrOpts} : (tidOrOpts || {});
  const home = opts.home || process.env.HOME || os.homedir();
  const fallbackModel = opts.fallbackModel || opts.model || "codex";
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  const codexHome = opts.home ? path.join(home, ".codex") : (process.env.CODEX_HOME || path.join(home, ".codex"));
  const sessionsDir = path.join(codexHome, "sessions");
  const cacheKey = tid ? `codex:${sessionsDir}:${tid}` : "";
  let rolloutPath = null;
  let fileSig = "";
  if (tid && /^[a-zA-Z0-9._-]{4,128}$/.test(tid) && fs.existsSync(sessionsDir)) {
    const resolved = await resolveCachedSessionFile(cacheKey, sessionsDir, tid, 5, fallbackModel);
    if (resolved.hit) return resolved.result;
    rolloutPath = resolved.filePath;
    fileSig = resolved.sig;
  }
  if (!rolloutPath) {
    return {
      agent: "codex",
      threadId: tid,
      model: fallbackModel,
      contextUsed: 0,
      contextWindow: inferContextWindowForModel(fallbackModel, "codex"),
      inputTokens: 0,
      cachedInputTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      reasoningTokens: 0,
      sessionTotalTokens: 0,
      rateLimits: null,
      steps: [],
    };
  }

  const raw = await fsp.readFile(rolloutPath, "utf8").catch(() => "");
  let detectedModel = fallbackModel;
  let lastUsage = null;
  let totalUsage = null;
  let modelContextWindow = 0;
  let latestRateLimits = null;
  const steps = [];
  let prevTotalIn = 0;
  let prevTotalOut = 0;
  let prevTotalCache = 0;
  let prevTotalCacheWrite = 0;
  let prevTotalReason = 0;

  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed.startsWith("{")) continue;
    let obj;
    try { obj = JSON.parse(trimmed); } catch { continue; }
    const payload = obj.payload || obj;
    if (obj.type === "turn_context" && payload?.model) {
      detectedModel = String(payload.model);
    } else if (payload?.type === "token_count" || obj.type === "token_count") {
      const info = payload.info || payload.tokenUsage || payload;
      if (payload.rate_limits || payload.rateLimits) {
        latestRateLimits = payload.rate_limits || payload.rateLimits;
      }
      const last = info?.last_token_usage || info?.last;
      const total = info?.total_token_usage || info?.total;
      const win = Number(info?.model_context_window ?? info?.modelContextWindow ?? 0);
      if (win > 0) modelContextWindow = win;
      if (last && typeof last === "object") lastUsage = last;
      if (total && typeof total === "object") {
        totalUsage = total;
        const totIn = Math.max(0, Number(total.input_tokens ?? total.inputTokens ?? 0));
        const totOut = Math.max(0, Number(total.output_tokens ?? total.outputTokens ?? 0));
        const totCache = Math.max(0, Number(total.cached_input_tokens ?? total.cachedInputTokens ?? 0));
        const totCacheWrite = Math.max(0, Number(total.cache_write_input_tokens ?? total.cacheWriteInputTokens ?? 0));
        const totReason = Math.max(0, Number(total.reasoning_output_tokens ?? total.reasoningOutputTokens ?? 0));
        if (totIn > prevTotalIn || totOut > prevTotalOut) {
          const dIn = Math.max(0, totIn - prevTotalIn);
          const dOut = Math.max(0, totOut - prevTotalOut);
          const dCache = Math.min(dIn, Math.max(0, totCache - prevTotalCache));
          const dCacheWrite = Math.min(dIn, Math.max(0, totCacheWrite - prevTotalCacheWrite));
          const dReason = Math.min(dOut, Math.max(0, totReason - prevTotalReason));
          prevTotalIn = totIn;
          prevTotalOut = totOut;
          prevTotalCache = totCache;
          prevTotalCacheWrite = totCacheWrite;
          prevTotalReason = totReason;
          const ctxSnapshot = last || total;
          const ctxIn = Math.max(0, Number(ctxSnapshot.input_tokens ?? ctxSnapshot.inputTokens ?? dIn));
          const ctxOut = Math.max(0, Number(ctxSnapshot.output_tokens ?? ctxSnapshot.outputTokens ?? dOut));
          const tsMs = obj.timestamp ? (Date.parse(obj.timestamp) || Date.now()) : Date.now();
          steps.push({
            stepIndex: steps.length,
            dedupeKey: `codex:${tid}:tot:${Number(total.total_tokens ?? total.totalTokens ?? (totIn + totOut))}`,
            t: tsMs,
            model: detectedModel,
            in: dIn,
            cacheRead: dCache,
            cacheWrite: dCacheWrite,
            out: dOut,
            reasoning: dReason,
            contextUsed: Math.max(0, Number(ctxSnapshot.total_tokens ?? ctxSnapshot.totalTokens ?? (ctxIn + ctxOut))),
            contextWindow: modelContextWindow || inferContextWindowForModel(detectedModel, "codex"),
          });
        }
      }
    }
  }

  const ctx = lastUsage || totalUsage || {};
  const ctxIn = Math.max(0, Number(ctx.input_tokens ?? ctx.inputTokens ?? 0));
  const ctxOut = Math.max(0, Number(ctx.output_tokens ?? ctx.outputTokens ?? 0));
  const ctxCache = Math.max(0, Number(ctx.cached_input_tokens ?? ctx.cachedInputTokens ?? 0));
  const ctxCacheWrite = Math.max(0, Number(ctx.cache_write_input_tokens ?? ctx.cacheWriteInputTokens ?? 0));
  const ctxReason = Math.max(0, Number(ctx.reasoning_output_tokens ?? ctx.reasoningOutputTokens ?? 0));
  const ctxTotal = Math.max(0, Number(ctx.total_tokens ?? ctx.totalTokens ?? (ctxIn + ctxOut)));
  const sessionTotal = totalUsage
    ? Math.max(0, Number(totalUsage.total_tokens ?? totalUsage.totalTokens ?? (prevTotalIn + prevTotalOut)))
    : ctxTotal;

  const codexResult = {
    agent: "codex",
    threadId: tid,
    model: detectedModel,
    contextUsed: ctxTotal,
    contextWindow: modelContextWindow || inferContextWindowForModel(detectedModel, "codex"),
    inputTokens: ctxIn,
    totalInputTokens: prevTotalIn || ctxIn,
    cachedInputTokens: ctxCache,
    cacheWriteTokens: ctxCacheWrite,
    outputTokens: ctxOut,
    totalOutputTokens: prevTotalOut || ctxOut,
    reasoningTokens: ctxReason,
    sessionTotalTokens: sessionTotal,
    totalTokens: sessionTotal,
    stepCount: steps.length,
    rateLimits: latestRateLimits,
    steps,
  };
  if (cacheKey && rolloutPath && fileSig) {
    putTelemetryCache(cacheKey, {path: rolloutPath, sig: fileSig, fallbackModel, result: codexResult});
  }
  return codexResult;
}

export async function readClaudeSessionTelemetry(sidOrOpts = {}, maybeOpts = {}) {
  const opts = typeof sidOrOpts === "string" ? {...maybeOpts, sessionId: sidOrOpts} : (sidOrOpts || {});
  const home = opts.home || process.env.HOME || os.homedir();
  const fallbackModel = opts.fallbackModel || opts.model || "claude";
  const sid = String(opts.sessionId || "").trim();
  const projectsDir = path.join(home, ".claude", "projects");
  const cacheKey = sid ? `claude:${projectsDir}:${sid}` : "";
  let transcriptPath = null;
  let fileSig = "";
  if (sid && /^[a-zA-Z0-9._-]{4,128}$/.test(sid) && fs.existsSync(projectsDir)) {
    const resolved = await resolveCachedSessionFile(cacheKey, projectsDir, sid, 4, fallbackModel);
    if (resolved.hit) return resolved.result;
    transcriptPath = resolved.filePath;
    fileSig = resolved.sig;
  }
  if (!transcriptPath) {
    return {
      agent: "claude",
      sessionId: sid,
      model: fallbackModel,
      contextUsed: 0,
      contextWindow: inferContextWindowForModel(fallbackModel, "claude"),
      inputTokens: 0,
      cachedInputTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      reasoningTokens: 0,
      sessionTotalTokens: 0,
      steps: [],
    };
  }

  const raw = await fsp.readFile(transcriptPath, "utf8").catch(() => "");
  let detectedModel = fallbackModel;
  let reportedWindow = 0;
  const byMsgId = new Map();
  let latestMainCtx = null;

  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed.startsWith("{")) continue;
    let obj;
    try { obj = JSON.parse(trimmed); } catch { continue; }
    if (obj.type === "system" && obj.subtype === "init" && obj.model) {
      detectedModel = String(obj.model);
    } else if (obj.type === "system" && obj.subtype === "compact_boundary") {
      const post = Number(obj.compact_metadata?.post_tokens || 0);
      if (post > 0) {
        latestMainCtx = {
          contextUsed: post,
          inputTokens: post,
          cachedInputTokens: 0,
          cacheWriteTokens: 0,
          outputTokens: 0,
        };
      }
    } else if (obj.type === "result" && obj.modelUsage && typeof obj.modelUsage === "object") {
      for (const entry of Object.values(obj.modelUsage)) {
        const cw = Number(entry?.contextWindow || 0);
        if (cw > reportedWindow) reportedWindow = cw;
      }
    } else if ((obj.type === "assistant" || obj.message?.role === "assistant") && obj.message && typeof obj.message === "object") {
      const m = obj.message;
      const u = m.usage;
      if (!u || typeof u !== "object") continue;
      if (m.model) detectedModel = String(m.model);
      const rawIn = Math.max(0, Number(u.input_tokens || 0));
      const cacheRead = Math.max(0, Number(u.cache_read_input_tokens || 0));
      const cacheWrite = Math.max(0, Number(u.cache_creation_input_tokens || 0));
      const outTok = Math.max(0, Number(u.output_tokens || 0));
      const totalIn = rawIn + cacheRead + cacheWrite;
      if (totalIn + outTok <= 0) continue;
      const msgId = String(m.id || obj.uuid || `msg-${byMsgId.size}`);
      const isSubagent = Boolean(obj.parent_tool_use_id);
      const tsMs = obj.timestamp ? (Date.parse(obj.timestamp) || Date.now()) : Date.now();
      byMsgId.set(msgId, {
        msgId,
        isSubagent,
        dedupeKey: `claude:${sid}:msg:${msgId}`,
        t: tsMs,
        model: m.model || detectedModel,
        in: totalIn,
        cacheRead,
        cacheWrite,
        out: outTok,
        reasoning: 0,
        contextUsed: totalIn + outTok,
      });
      if (!isSubagent) {
        latestMainCtx = {
          contextUsed: totalIn + outTok,
          inputTokens: totalIn,
          cachedInputTokens: cacheRead,
          cacheWriteTokens: cacheWrite,
          outputTokens: outTok,
        };
      }
    }
  }

  const contextWindow = reportedWindow || inferContextWindowForModel(detectedModel, "claude");
  const steps = [...byMsgId.values()].map((s, idx) => ({
    ...s,
    stepIndex: idx,
    contextWindow,
  }));
  const sessionTotalTokens = steps.reduce((acc, s) => acc + s.in + s.out, 0);
  const ctx = latestMainCtx || (steps.length > 0 ? {
    contextUsed: steps[steps.length - 1].contextUsed,
    inputTokens: steps[steps.length - 1].in,
    cachedInputTokens: steps[steps.length - 1].cacheRead,
    cacheWriteTokens: steps[steps.length - 1].cacheWrite,
    outputTokens: steps[steps.length - 1].out,
  } : {
    contextUsed: 0,
    inputTokens: 0,
    cachedInputTokens: 0,
    cacheWriteTokens: 0,
    outputTokens: 0,
  });

  const totalInSum = steps.reduce((acc, s) => acc + s.in, 0);
  const totalOutSum = steps.reduce((acc, s) => acc + s.out, 0);
  const claudeResult = {
    agent: "claude",
    sessionId: sid,
    model: detectedModel,
    contextUsed: ctx.contextUsed,
    contextWindow,
    inputTokens: ctx.inputTokens,
    totalInputTokens: totalInSum || ctx.inputTokens,
    cachedInputTokens: ctx.cachedInputTokens,
    cacheWriteTokens: ctx.cacheWriteTokens,
    outputTokens: ctx.outputTokens,
    totalOutputTokens: totalOutSum || ctx.outputTokens,
    reasoningTokens: 0,
    sessionTotalTokens,
    totalTokens: sessionTotalTokens,
    stepCount: steps.length,
    steps,
  };
  if (cacheKey && transcriptPath && fileSig) {
    putTelemetryCache(cacheKey, {path: transcriptPath, sig: fileSig, fallbackModel, result: claudeResult});
  }
  return claudeResult;
}

const OMP_TRANSCRIPT_TAIL_BYTES = 512 * 1024;
const ompTranscriptPathCache = new Map(); // remoteSessionId -> transcript path

/** OMP's own context estimate: latest response total minus orchestrated subagent tokens. */
function ompContextTokens(usage) {
  if (!usage || typeof usage !== "object") return 0;
  if (usage.contextTokens !== undefined && usage.contextTokens !== null) {
    return Math.max(0, Number(usage.contextTokens) || 0);
  }
  const orchestration = usage.orchestration && typeof usage.orchestration === "object" ? usage.orchestration : null;
  const orchestrated = orchestration
    ? (Number(orchestration.input) || 0) + (Number(orchestration.output) || 0) + (Number(orchestration.cacheRead) || 0)
    : 0;
  const total = Number(usage.totalTokens)
    || (Number(usage.input) || 0) + (Number(usage.output) || 0) + (Number(usage.cacheRead) || 0) + (Number(usage.cacheWrite) || 0);
  return Math.max(0, total - orchestrated);
}

/** Scan a transcript tail backwards for the newest assistant context footprint. */
function latestOmpTranscriptUsage(text) {
  const assistantRoleRe = /"role"\s*:\s*"assistant"/;
  const lines = text.split("\n");
  for (let index = lines.length - 1; index >= 0; index -= 1) {
    const line = lines[index].trim();
    if (!assistantRoleRe.test(line)) continue;
    let entry;
    try { entry = JSON.parse(line); } catch { continue; }
    if (entry?.type !== "message" || entry.message?.role !== "assistant") continue;
    const used = ompContextTokens(entry.message.usage);
    if (used > 0) return used;
  }
  return 0;
}

async function resolveOmpTranscriptPath(sessionsDir, remoteSessionId) {
  const cached = ompTranscriptPathCache.get(remoteSessionId);
  if (cached && fs.existsSync(cached)) return cached;
  const found = await findFileContainingName(sessionsDir, remoteSessionId, 3);
  if (!found) return null;
  ompTranscriptPathCache.set(remoteSessionId, found);
  return found;
}

/**
 * Live context usage from an OMP session transcript (`<agentDir>/sessions/<cwd>/<ts>_<id>.jsonl`).
 * OMP emits `usage_update` only once per ACP turn, so long multi-step turns need this per-step
 * sample to keep the chat header in sync while the turn is still running.
 */
export async function readOmpSessionContextUsage(opts) {
  const sessionsDir = String(opts.sessionsDir || "");
  const remoteSessionId = String(opts.remoteSessionId || "").trim();
  const fallbackContextWindow = Math.max(0, Number(opts.fallbackContextWindow) || 0);
  if (!sessionsDir || !/^[a-zA-Z0-9._-]{4,128}$/.test(remoteSessionId)) return null;
  const filePath = await resolveOmpTranscriptPath(sessionsDir, remoteSessionId);
  if (!filePath) return null;
  const stat = await fsp.stat(filePath).catch(() => null);
  if (!stat?.isFile() || stat.size <= 0) return null;
  const start = Math.max(0, stat.size - OMP_TRANSCRIPT_TAIL_BYTES);
  const buffer = Buffer.allocUnsafe(stat.size - start);
  const handle = await fsp.open(filePath, "r");
  try {
    await handle.read(buffer, 0, buffer.length, start);
  } finally {
    await handle.close();
  }
  const used = latestOmpTranscriptUsage(buffer.toString("utf8"));
  if (used <= 0) return null;
  return {used, size: fallbackContextWindow};
}

const openCodeUsageCache = new Map(); // sessionId -> {stamp, usage}
const OPENCODE_USAGE_CACHE_MAX = 32;

/** OpenCode's own context estimate: newest response usage incl. reasoning and cache tokens. */
function openCodeContextTokens(tokens) {
  if (!tokens || typeof tokens !== "object") return 0;
  const cache = tokens.cache && typeof tokens.cache === "object" ? tokens.cache : null;
  const total = (Number(tokens.input) || 0) + (Number(tokens.output) || 0) + (Number(tokens.reasoning) || 0)
    + (cache ? (Number(cache.read) || 0) + (Number(cache.write) || 0) : 0);
  return Math.max(0, total);
}

/**
 * Live context usage from OpenCode's SQLite store (`session_message` rows): every assistant
 * message carries the token usage of that model request, but OpenCode itself only emits an
 * ACP `usage_update` when the whole turn finishes.
 */
export async function readOpenCodeSessionContextUsage(opts) {
  const databaseFile = String(opts.databaseFile || "");
  const sessionId = String(opts.sessionId || "").trim();
  const fallbackContextWindow = Math.max(0, Number(opts.fallbackContextWindow) || 0);
  if (!databaseFile || !sessionId) return null;
  const stamp = `${readSqliteChangeStamp(databaseFile)}|${readSqliteChangeStamp(`${databaseFile}-wal`)}`;
  const cached = openCodeUsageCache.get(sessionId);
  if (cached && cached.stamp === stamp) return cached.usage;
  const DatabaseSync = await getNodeSqliteDatabaseSync();
  if (!DatabaseSync) return null;
  const remember = usage => {
    openCodeUsageCache.delete(sessionId);
    openCodeUsageCache.set(sessionId, {stamp, usage});
    while (openCodeUsageCache.size > OPENCODE_USAGE_CACHE_MAX) {
      openCodeUsageCache.delete(openCodeUsageCache.keys().next().value);
    }
    return usage;
  };
  const db = new DatabaseSync(databaseFile, {readOnly: true});
  try {
    db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=1000;");
    // A streaming response is persisted before its token usage exists, so skip rows without usage.
    const rows = db.prepare("SELECT data FROM session_message WHERE session_id = ? AND type = 'assistant' AND data LIKE '%\"tokens\"%' ORDER BY seq DESC LIMIT 3").all(sessionId);
    for (const row of rows) {
      let message;
      try {
        message = JSON.parse(String(row.data));
      } catch (error) {
        throw new Error(`OpenCode 会话消息解析失败（${databaseFile}）：${error.message}`);
      }
      const used = openCodeContextTokens(message.tokens);
      if (used > 0) return remember({used, size: fallbackContextWindow});
    }
    return remember(null);
  } finally {
    db.close();
  }
}

export async function reconcileSessionTelemetryToLedger({
  home = process.env.HOME || os.homedir(),
  agent = "",
  agentId = "",
  sessionId = "",
  remoteSessionId = "",
  localRecord = null,
  accountEmail = "",
  replacesPrefix = "",
  recordUsageEvent = null,
} = {}) {
  const cleanAgent = String(agentId || agent || "").trim().toLowerCase();
  let telemetry = null;
  if (cleanAgent === "antigravity") {
    telemetry = await readAntigravitySessionTelemetry({home, remoteSessionId: remoteSessionId || sessionId, localRecord});
  } else if (cleanAgent === "codex") {
    telemetry = await readCodexSessionTelemetry({home, threadId: remoteSessionId || sessionId, fallbackModel: localRecord?.model || "codex"});
  } else if (cleanAgent === "claude") {
    telemetry = await readClaudeSessionTelemetry({home, sessionId: remoteSessionId || sessionId, fallbackModel: localRecord?.model || "claude"});
  }
  if (!telemetry) return null;

  let newlyRecorded = 0;
  if (typeof recordUsageEvent === "function" && Array.isArray(telemetry.steps) && telemetry.steps.length > 0 && !localRecord?.providerId) {
    const providerName = cleanAgent === "antigravity"
      ? "Google 官方"
      : cleanAgent === "codex"
        ? "OpenAI 官方"
        : "Anthropic 官方";
    let pendingReplacePrefix = replacesPrefix ? String(replacesPrefix) : "";
    for (const st of telemetry.steps) {
      if ((st.in || 0) <= 0 && (st.out || 0) <= 0) continue;
      const res = await recordUsageEvent({
        t: st.t || Date.now(),
        dedupeKey: st.dedupeKey,
        ...(pendingReplacePrefix ? {replacesPrefix: pendingReplacePrefix} : {}),
        agent: cleanAgent,
        providerId: `official_${cleanAgent}`,
        providerName,
        model: st.model || telemetry.model || cleanAgent,
        in: st.in,
        inNormalized: true,
        out: st.out,
        cacheRead: st.cacheRead || 0,
        cacheWrite: st.cacheWrite || 0,
        reasoning: st.reasoning || 0,
        ms: st.ms || 1,
        ttftMs: st.ttftMs || 0,
        genMs: st.genMs || 0,
        streamed: st.streamed !== undefined ? Boolean(st.streamed) : Boolean(st.ttftMs > 0 || st.genMs > 0),
        exact: true,
        contextUsed: st.contextUsed || (st.in + st.out),
        contextWindow: st.contextWindow || telemetry.contextWindow || 0,
        status: 200,
        billingKind: "plan",
        sessionId: sessionId || remoteSessionId,
        source: "direct",
        accountEmail: accountEmail || "",
      });
      if (res !== false && res?.skipped !== true) {
        newlyRecorded++;
        pendingReplacePrefix = "";
      }
    }
  }
  return {
    ...telemetry,
    telemetry,
    reconciledSteps: Array.isArray(telemetry.steps) ? telemetry.steps.length : 0,
    newlyRecorded,
  };
}
