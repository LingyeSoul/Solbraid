import fs from "node:fs/promises";
import fsSync from "node:fs";
import path from "node:path";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {
  computeUnifiedDiff,
  safeReadTextFile,
  atomicWriteTextFile,
  safeEditFile,
  safeCreateFile,
  streamSearchFile,
  captureFileCheckpoint,
  listFileCheckpoints,
  revertFileCheckpoint,
  pruneCheckpointRoot,
  defaultCheckpointRoot,
} from "./safe-file-io.mjs";
import {normalizeSkillCommands, rewriteSkillCommandInvocation} from "./skill-commands.mjs";

export {
  computeUnifiedDiff,
  safeReadTextFile,
  atomicWriteTextFile,
  safeEditFile,
  safeCreateFile,
  streamSearchFile,
  captureFileCheckpoint,
  listFileCheckpoints,
  revertFileCheckpoint,
  pruneCheckpointRoot,
};

/**
 * ACP 元工具归一化与抗断网重试辅助函数（供 agent-hub 与自动化测试共用）。
 */
const ACP_META_TOOLS = new Set([
  "update_steps",
  "update_focus",
  "task_boundary",
  "update_plan",
  "todowrite",
  "todo_write",
  "set_plan",
]);

export function normalizeAcpMetaToolName(title) {
  return String(title || "")
    .trim()
    .toLowerCase()
    .replace(/[-\s]+/g, "_")
    .replace(/^(?:run|call|tool)_+/, "");
}

export function isAcpMetaToolName(title) {
  return ACP_META_TOOLS.has(normalizeAcpMetaToolName(title));
}

export class AcpStreamStallError extends Error {
  constructor(stallTimeoutMs) {
    const sec = Math.max(1, Math.round((Number(stallTimeoutMs) || 300_000) / 1000));
    super(`模型响应超过 ${sec} 秒无输出，连接可能已中断`);
    this.name = "AcpStreamStallError";
    this.code = "ACP_STREAM_STALL";
    this.retryable = true;
  }
}

export function computeStallTimeoutMs(effort = "") {
  const e = String(effort || "").trim().toLowerCase();
  if (e === "high" || e === "xhigh" || e === "max" || e === "ultra") return 360_000;
  return 300_000;
}

export function isHttp2OrStreamEofError(errorOrMessage) {
  if (!errorOrMessage) return false;
  if (typeof errorOrMessage === "object" && errorOrMessage.needsHttp1Fallback === true) return true;
  const msg = String(typeof errorOrMessage === "string" ? errorOrMessage : (errorOrMessage.message || errorOrMessage)).trim();
  if (!msg) return false;
  return /unexpected\s+eof|\beof\b|stream\s+reading\s+error|http2:|RST_STREAM|GOAWAY|PROTOCOL_ERROR|ENHANCE_YOUR_CALM|INTERNAL_ERROR|stream\s+(?:closed|disconnected|aborted|reset|interrupted)|premature\s+close|UND_ERR_SOCKET|socket\s+hang\s+up|connection\s+reset\s+by\s+peer|ECONNRESET|use\s+of\s+closed\s+network\s+connection/i.test(msg);
}

export function isAgyModelCatalogError(text) {
  const clean = String(text || "").trim();
  if (!clean) return false;
  return /failed\s+to\s+construct\s+executor[\s\S]*unknown\s+model\s+key|unknown\s+model\s+key\s+MODEL_[A-Z0-9_]+|failed\s+to\s+get\s+model\s+(?:config|infos)|failed\s+to\s+get\s+load\s+code\s+assist\s+response|ACP_MODEL_CATALOG_UNAVAILABLE|模型目录初始化失败|模型配置未加载/i.test(clean);
}

export function isSocketPermissionOrNetworkBlocked(errorOrMessage) {
  if (!errorOrMessage) return false;
  if (typeof errorOrMessage === "object") {
    if (errorOrMessage.needsNetworkWait === true || errorOrMessage.code === "ACP_MODEL_CATALOG_UNAVAILABLE") return true;
  }
  const msg = String(typeof errorOrMessage === "string" ? errorOrMessage : (errorOrMessage.message || errorOrMessage)).trim();
  if (!msg) return false;
  if (isAgyModelCatalogError(msg)) return true;
  return /operation\s+not\s+permitted|\bEPERM\b|software\s+caused\s+connection\s+abort|\bECONNABORTED\b|\bENETUNREACH\b|\bEHOSTUNREACH\b|network\s+is\s+unreachable|no\s+route\s+to\s+host|\bEAI_AGAIN\b|\bENOTFOUND\b|lookup\s+[^\s]+:\s*no\s+such\s+host/i.test(msg);
}

const NON_RETRYABLE_ACP_ERROR_RE = /not\s+logged\s+in|unauthenticated|unauthorized|permission[_\s-]?denied|failed[_\s-]?precondition|invalid[_\s-]?argument|\bnot_found\b|not\s+found\s*\(\s*code\s*404\s*\)|user\s+location\s+is\s+not\s+supported|location\s+is\s+not\s+(?:supported|eligible)|\b400\b|\b401\b|\b402\b|\b403\b|\b404\b|\b422\b|invalid\s+api\s+key|用户中断|cancelled|canceled|会话已停止|会话已删除|context\s+length|token\s+limit|prompt\s+is\s+too\s+long|insufficient_quota|credit\s+balance/i;
const GRPC_STATUS_PREFIX_RE = /^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED|OUT_OF_RANGE|ALREADY_EXISTS|DATA_LOSS|UNKNOWN|CANCELLED)(?:\s*\(\s*code\s*\d+\s*\))?(?:\s*[:：]|\s|$)/i;
const GRPC_STATUS_WITH_CODE_RE = /^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED)\s*\(\s*code\s*[45]\d{2}\s*\)\s*[:：]/i;
const SOFT_WARNING_ERROR_BODY_RE = /^(?:(?:api|http|rpc|grpc|transport|internal|server|network|request|stream|model|auth(?:entication)?|permission|quota|rate\s*limit|billing|execution|executor|agent|provider|upstream|gateway|proxy|client|system|runtime|unknown)\s+)*error\b|^(?:http|status|code)\s*[45]\d{2}\b|^(?:failed\s+to\b|unable\s+to\b|could\s+not\b|cannot\b|invalid\b|unauthorized\b|forbidden\b|unauthenticated\b|permission\s+denied\b|access\s+denied\b|rate\s*limit|too\s+many\s+requests|quota\b|insufficient\b|overloaded\b|service\s+unavailable|bad\s+gateway|gateway\s+timeout|request\s+(?:failed|timed?\s*out|rejected|cancelled|canceled|blocked|denied|exceeded)|model\s+(?:not\s+found|is\s+not|unavailable|overloaded|capacity|error)|user\s+location|your\s+(?:location|region|account|quota|limit|plan|api\s*key)|you\s+have\s+(?:reached|exceeded)|context\s+(?:length|window|limit)|token\s+limit|prompt\s+(?:is\s+too\s+long|too\s+long)|there\s+was\s+(?:a|an)\s+|an\s+error\s+occurred|something\s+went\s+wrong|high\s+traffic|temporarily\s+unavailable|unexpected\s+eof|connection\s+|stream\s+|network\s+|timed?\s*out\b|timeout\b|safety\s+filter|content\s+blocked|policy\s+violation)/i;
const SOFT_WARNING_ERROR_DETAIL_RE = /\((?:code|status|http)\s*[45]\d{2}\)|not\s+supported\s+for\s+(?:the\s+)?api|not\s+eligible\s+for\s+this\s+service|requested\s+entity\s+was\s+not\s+found|invalid\s+api\s+key|api\s+key\s+(?:is\s+)?(?:invalid|expired|missing|revoked)|quota\s+exceeded|rate\s+limit\s+exceeded|model\s+not\s+found|unknown\s+model\s+key|please\s+try\s+again|try\s+again\s+later/i;
const SOFT_WARNING_BARE_ZH_ERROR_RE = /失败|错误|异常|超时|不可用|受限|不支持|配额|额度|限流|无权限|未授权|已过期|被拒绝/;

export function stripSoftErrorPrefix(text) {
  return String(text || "").trim().replace(/^⚠\uFE0F?[ \t]*/, "").trim();
}

export function extractHttpStatusFromSoftError(text) {
  const clean = stripSoftErrorPrefix(text);
  if (!clean) return 0;
  const m = /\b(?:code|http|status(?:\s*code)?|api\s+error\s*:)\s*[:=]?\s*([45]\d{2})\b/i.exec(clean);
  return m ? Number(m[1]) : 0;
}

export function isSoftNetworkReply(text) {
  const clean = String(text || "").trim();
  if (!clean || clean.length > 420) return false;
  // Antigravity 在锁屏/后台断网期间冷启动会丢失内存模型表，并将以下单行错误以软回复形式输出；
  // 必须用行首锚定，避免误拦截正常解释该报错的对话回复。
  if (/^(?:⚠\uFE0F?\s*)?(?:(?:error|rpc\s+error|internal\s+error)\s*[:：]\s*)?(?:failed\s+to\s+construct\s+executor\b[\s\S]*unknown\s+model\s+key|unknown\s+model\s+key\s+MODEL_[A-Z0-9_]+|failed\s+to\s+get\s+model\s+(?:config|infos)|failed\s+to\s+get\s+load\s+code\s+assist\s+response)/i.test(clean)) {
    return true;
  }
  if (NON_RETRYABLE_ACP_ERROR_RE.test(clean)) return false;
  if (/there\s+was\s+a\s+network\s+issue\s+connecting\s+to\s+the\s+server/i.test(clean)) return true;
  if (/(?:⚠|network|connection|server|unavailable|timeout|stream|eof|overloaded|rate\s*limit|temporarily)/i.test(clean) &&
      /please\s+try\s+again|try\s+again\s+later/i.test(clean)) {
    return true;
  }
  if (/^(?:⚠\uFE0F?\s*)?(?:network\s+(?:error|issue)|connection\s+(?:reset|aborted|refused|closed|lost|error)|stream\s+(?:reading\s+error|disconnected|closed)|unexpected\s+eof|service\s+unavailable|bad\s+gateway|gateway\s+timeout|(?:UNAVAILABLE|DEADLINE_EXCEEDED)\s*\(\s*code\s*5\d{2}\s*\)\s*[:：])/i.test(clean)) {
    return true;
  }
  return false;
}

/**
 * 识别 Antigravity / ACP / CLI 等驱动通过普通助手消息通道输出的软错误（含不可重试的 400/403/404 gRPC/API 错误与瞬态网络错误），
 * 以便统一升级为错误 Notice 卡片渲染，而非以普通黑色助手正文展示。
 */
export function isSoftAgentErrorReply(text) {
  const clean = String(text || "").trim();
  if (!clean || clean.length > 4000) return false;
  if (isSoftNetworkReply(clean)) return true;
  const startsWithWarning = /^⚠\uFE0F?(?:[ \t]|$|[A-Z0-9_])/i.test(clean);
  if (startsWithWarning) {
    const isBareWarning = clean.startsWith("⚠") && !clean.startsWith("⚠\uFE0F");
    const body = stripSoftErrorPrefix(clean);
    if (!body) return false;
    if (GRPC_STATUS_PREFIX_RE.test(body)) return true;
    const hasMarkdownStructure = /^#{1,6}\s/m.test(body) || body.includes("```");
    if (hasMarkdownStructure) return false;
    if (SOFT_WARNING_ERROR_BODY_RE.test(body) || SOFT_WARNING_ERROR_DETAIL_RE.test(body)) return true;
    if (isBareWarning && !body.includes("\n") && body.length <= 300 && SOFT_WARNING_BARE_ZH_ERROR_RE.test(body)) return true;
    return false;
  }
  const hasMarkdownStructure = /^#{1,6}\s/m.test(clean) || clean.includes("```");
  if (hasMarkdownStructure) return false;
  if (GRPC_STATUS_WITH_CODE_RE.test(clean)) return true;
  if (clean.length <= 2000 && /^API\s+Error:\s*[45]\d{2}\b/i.test(clean)) return true;
  return false;
}

/**
 * 若单条助手正文末尾拼接了 `\n⚠ <API/gRPC 错误>`（且不在围栏代码块内），拆分为正常正文与错误文本。
 */
export function splitTrailingSoftAgentError(text) {
  const raw = String(text || "");
  if (!raw.includes("⚠")) return null;
  const trimmed = raw.trim();
  if (!trimmed || isSoftAgentErrorReply(trimmed)) return null;
  const lines = raw.split(/\r?\n/);
  let inFence = false;
  let candidateStartLine = -1;
  for (let i = 0; i < lines.length; i++) {
    const lineTrim = lines[i].trim();
    if (/^```/.test(lineTrim)) {
      inFence = !inFence;
      candidateStartLine = -1;
      continue;
    }
    if (!inFence && /^⚠\uFE0F?(?:[ \t]|$|[A-Z0-9_])/i.test(lineTrim)) {
      candidateStartLine = i;
    }
  }
  if (candidateStartLine <= 0) return null;
  const body = lines.slice(0, candidateStartLine).join("\n").trimEnd();
  const tail = lines.slice(candidateStartLine).join("\n").trim();
  if (!body.trim() || !isSoftAgentErrorReply(tail)) return null;
  return {body, error: stripSoftErrorPrefix(tail), rawError: tail};
}

export function isRetryableAcpError(errorOrMessage) {
  if (!errorOrMessage) return false;
  if (typeof errorOrMessage === "object") {
    if (errorOrMessage.code === "ACP_STREAM_STALL" || errorOrMessage.code === "ACP_INTERNAL_RETRY_LOOP" || errorOrMessage.code === "ACP_MODEL_CATALOG_UNAVAILABLE") return true;
    if (errorOrMessage.retryable === true) return true;
    if (errorOrMessage.retryable === false) return false;
  }
  const msg = String(typeof errorOrMessage === "string" ? errorOrMessage : (errorOrMessage.message || errorOrMessage)).trim();
  if (!msg) return false;
  if (/用户中断|cancelled|canceled|会话已停止|会话已删除/i.test(msg)) return false;
  if (isAgyModelCatalogError(msg)) return true;
  if (NON_RETRYABLE_ACP_ERROR_RE.test(msg)) {
    return false;
  }
  return /ACP_STREAM_STALL|ECONNRESET|ECONNABORTED|ECONNREFUSED|ETIMEDOUT|EPIPE|EAI_AGAIN|ENOTFOUND|ENETUNREACH|EHOSTUNREACH|network\s+is\s+unreachable|no\s+route\s+to\s+host|unexpected\s+eof|\beof\b|socket\s+hang\s+up|software\s+caused\s+connection\s+abort|write:\s*operation\s+not\s+permitted|operation\s+not\s+permitted|i\/o\s+timeout|tls\s+handshake\s+timeout|context\s+deadline\s+exceeded|deadline\s+exceeded|broken\s+pipe|use\s+of\s+closed\s+network\s+connection|connection\s+reset\s+by\s+peer|http2:|RST_STREAM|GOAWAY|PROTOCOL_ERROR|ENHANCE_YOUR_CALM|UND_ERR_(?:SOCKET|BODY_TIMEOUT|HEADERS_TIMEOUT|CONNECT_TIMEOUT)|premature\s+close|fetch\s+failed|error\s+sending\s+request|empty\s+reply\s+from\s+server|ACP\s*请求超时|已退出|进程未运行|stream\s+(?:reading\s+error|disconnected|closed|aborted|reset|interrupted)|network\s+(?:issue|error)|temporarily\s+unavailable|overloaded|resource\s+exhausted|\b429\b|\b500\b|\b502\b|\b503\b|\b504\b|\b529\b|bad\s+gateway|service\s+unavailable|gateway\s+timeout|响应超过\s*\d+\s*秒无输出|连接可能已中断/i.test(msg);
}

export function formatAcpNetworkReason(raw) {
  const s = String(raw || "").trim();
  if (!s) return "网络波动";
  if (isAgyModelCatalogError(s)) return "后台断网导致模型配置未加载";
  if (/operation\s+not\s+permitted/i.test(s)) return "后台网络受限";
  if (/software\s+caused\s+connection\s+abort|ECONNABORTED/i.test(s)) return "网络连接被系统中断";
  if (/http2:|RST_STREAM|GOAWAY|PROTOCOL_ERROR|ENHANCE_YOUR_CALM/i.test(s)) return "HTTP/2 流连接中断";
  if (/unexpected\s+eof|\beof\b|stream\s+(?:reading\s+error|disconnected|closed)|UND_ERR_SOCKET|premature\s+close/i.test(s)) return "流式连接意外断开";
  if (/ECONNRESET|socket\s+hang\s+up|broken\s+pipe|connection\s+reset/i.test(s)) return "远端重置连接";
  if (/tls\s+handshake\s+timeout/i.test(s)) return "TLS 握手超时";
  if (/i\/o\s+timeout|deadline\s+exceeded|ETIMEDOUT|UND_ERR_(?:CONNECT|HEADERS|BODY)_TIMEOUT|超时/i.test(s)) return "连接超时";
  if (/ENOTFOUND|EAI_AGAIN|lookup\s+/i.test(s)) return "DNS 解析失败";
  if (/ENETUNREACH|EHOSTUNREACH|network\s+is\s+unreachable|no\s+route\s+to\s+host/i.test(s)) return "网络不可达";
  if (/ACP_STREAM_STALL|无输出/i.test(s)) return "响应长时间无输出";
  if (/\b429\b|\b529\b|rate\s*limit|resource\s+exhausted|overloaded/i.test(s)) return "服务端限流或繁忙";
  if (/\b50[0234]\b|unavailable|bad\s+gateway/i.test(s)) return "服务端暂时不可用";
  return "网络波动";
}

const AGY_INTERNAL_RETRY_RE = /(?:[a-zA-Z0-9_.-]+\.go:\d+\]\s*)?Run:\s*attempt\s+(\d+)\s+failed\s*\((.+?)\),\s*retrying\s+in\s+([0-9.]+(?:ms|µs|us|ns|s|m|h)+)/i;

export function parseAgyInternalRetryLine(line) {
  const m = AGY_INTERNAL_RETRY_RE.exec(String(line || ""));
  if (!m) return null;
  const attempt = Number(m[1]) || 1;
  const reason = m[2].trim();
  const retryIn = m[3].trim();
  const isSocketPermissionError = /operation\s+not\s+permitted|software\s+caused\s+connection\s+abort|network\s+is\s+unreachable|no\s+route\s+to\s+host|no\s+such\s+host|\bEPERM\b|\bECONNABORTED\b|\bENETUNREACH\b|\bEHOSTUNREACH\b/i.test(reason);
  const isStreamEof = isHttp2OrStreamEofError(reason);
  return {attempt, reason, retryIn, isSocketPermissionError, isStreamEof};
}

export const DEFAULT_NETWORK_MAX_RETRIES = 10;

export const DEFAULT_NETWORK_RETRY_DELAYS_MS = [
  2000, 4000, 7000, 10000, 15000, 22000, 30000, 40000, 50000, 60000,
];

export function computeRetryDelayMs(attemptIndex, baseDelays = DEFAULT_NETWORK_RETRY_DELAYS_MS, jitterMs = 600) {
  const idx = Math.max(0, Math.min(attemptIndex, baseDelays.length - 1));
  const base = Number(baseDelays[idx]) || 2000;
  const jitter = jitterMs > 0 ? Math.floor(Math.random() * jitterMs) : 0;
  return base + jitter;
}

export function filterDuplicateAcpMcpServers(managedServers, globalConfigNames) {
  if (!Array.isArray(managedServers) || managedServers.length === 0) return [];
  const skip = globalConfigNames instanceof Set
    ? globalConfigNames
    : new Set(Array.isArray(globalConfigNames) ? globalConfigNames : []);
  if (skip.size === 0) return managedServers;
  return managedServers.filter(srv => {
    const name = String(srv?.name || "").trim();
    return !name || !skip.has(name);
  });
}

const ACP_MENTION_RE = /(?:^|\s)@([^\s@,;:!?()[\]{}"'`]+)/g;
const ACP_MIME_BY_EXT = {
  ".ts": "text/typescript",
  ".tsx": "text/typescript",
  ".js": "text/javascript",
  ".mjs": "text/javascript",
  ".cjs": "text/javascript",
  ".kt": "text/x-kotlin",
  ".kts": "text/x-kotlin",
  ".java": "text/x-java-source",
  ".py": "text/x-python",
  ".go": "text/x-go",
  ".rs": "text/x-rust",
  ".c": "text/x-c",
  ".h": "text/x-c",
  ".cpp": "text/x-c++",
  ".json": "application/json",
  ".yaml": "text/yaml",
  ".yml": "text/yaml",
  ".toml": "text/plain",
  ".md": "text/markdown",
  ".xml": "application/xml",
  ".html": "text/html",
  ".css": "text/css",
  ".sh": "text/x-shellscript",
};

/**
 * 将用户提示词中的 `@relative/path` 文件引用解析为标准 ACP `resource`（embeddedContext）内容块，
 * 仅限用户 home 目录内的可读文本文件，自动去重并限制体积，减少纯文本拼接污染。
 */
export async function buildAcpEmbeddedContextBlocks(text, cwd, {
  allowedRoot = "/home/agent",
  maxFiles = 6,
  maxBytesPerFile = 64 * 1024,
} = {}) {
  if (typeof text !== "string" || !text.includes("@") || !cwd) return [];
  const candidates = [];
  const seen = new Set();
  for (const m of text.matchAll(ACP_MENTION_RE)) {
    const raw = String(m[1] || "").trim().replace(/[.,;:!?]+$/, "");
    if (!raw || raw.endsWith("/") || raw.includes("..") || raw.includes("\0")) continue;
    if (seen.has(raw)) continue;
    seen.add(raw);
    candidates.push(raw);
    if (candidates.length >= maxFiles * 2) break;
  }
  if (!candidates.length) return [];
  const blocks = [];
  const rootReal = await fs.realpath(allowedRoot).catch(() => path.resolve(allowedRoot));
  const baseCwd = await fs.realpath(cwd).catch(() => path.resolve(cwd));
  for (const rel of candidates) {
    if (blocks.length >= maxFiles) break;
    const joined = path.isAbsolute(rel) ? path.resolve(rel) : path.resolve(baseCwd, rel);
    const real = await fs.realpath(joined).catch(() => null);
    if (!real) continue;
    if (real !== rootReal && !real.startsWith(rootReal + path.sep)) continue;
    const st = await fs.stat(real).catch(() => null);
    if (!st || !st.isFile() || st.size === 0 || st.size > maxBytesPerFile) continue;
    try {
      const readRes = await safeReadTextFile(real, {maxBytes: maxBytesPerFile});
      const content = String(readRes?.content ?? "");
      if (!content || content.includes("\u0000")) continue;
      const ext = path.extname(real).toLowerCase();
      blocks.push({
        type: "resource",
        resource: {
          uri: `file://${real.replaceAll("\\", "/")}`,
          mimeType: ACP_MIME_BY_EXT[ext] || "text/plain",
          text: content,
        },
      });
    } catch {}
  }
  return blocks;
}

function distributeIntegerProportionally(total, weights, caps = null) {
  const n = weights.length;
  const result = new Array(n).fill(0);
  let remaining = Math.max(0, Math.round(Number(total || 0)));
  if (remaining <= 0 || n === 0) return result;
  const maxCap = caps ? caps.map(c => Math.max(0, Math.round(Number(c || 0)))) : null;
  // 多轮按权重与最大余数法分配，确保受容量上限约束时仍 100% 精确守恒（Σresult == min(total, Σcaps)）
  for (let pass = 0; pass < 4 && remaining > 0; pass++) {
    let wSum = 0;
    const effWeights = new Array(n).fill(0);
    for (let i = 0; i < n; i++) {
      const avail = maxCap ? Math.max(0, maxCap[i] - result[i]) : Infinity;
      if (avail <= 0) continue;
      const w = pass === 0 ? Math.max(0, Number(weights[i] || 0)) : (avail === Infinity ? 1 : avail);
      effWeights[i] = w;
      wSum += w;
    }
    if (wSum <= 0) {
      for (let i = 0; i < n; i++) {
        const avail = maxCap ? Math.max(0, maxCap[i] - result[i]) : Infinity;
        if (avail > 0) { effWeights[i] = 1; wSum += 1; }
      }
    }
    if (wSum <= 0) break;
    const fracs = [];
    let allocated = 0;
    for (let i = 0; i < n; i++) {
      if (effWeights[i] <= 0) continue;
      const avail = maxCap ? Math.max(0, maxCap[i] - result[i]) : Infinity;
      const exact = (remaining * effWeights[i]) / wSum;
      const floorVal = Math.min(avail, Math.floor(exact));
      result[i] += floorVal;
      allocated += floorVal;
      if (floorVal < avail) fracs.push({i, frac: exact - floorVal, avail: avail - floorVal});
    }
    remaining -= allocated;
    if (remaining > 0 && fracs.length > 0) {
      fracs.sort((a, b) => b.frac - a.frac);
      for (const item of fracs) {
        if (remaining <= 0) break;
        if (item.avail > 0) {
          result[item.i] += 1;
          remaining -= 1;
        }
      }
    }
  }
  return result;
}

/**
 * 将单轮内观测到的多次 LLM 步骤（来自逐次 usage_update）按官方精确汇总 exactUsage 守恒拆分为逐条请求账本项，
 * 保证每条记录都有真实耗时/TTFT/上下文峰值，且所有步骤的 in/out/cacheRead/cacheWrite/reasoning 总和精确守恒。
 */
export function buildPerStepUsageRecords({
  steps = [],
  inTok = 0,
  outTok = 0,
  cacheRead = 0,
  cacheWrite = 0,
  reasoning = 0,
  usageStart = 0,
  turnStartMs = 0,
  doneAt = Date.now(),
  apiDurationMs = 0,
  ttftMs = 0,
  genMs = 0,
  streamed = false,
  hasExactUsage = false,
  contextUsed = 0,
  contextWindow = 0,
} = {}) {
  const validSteps = Array.isArray(steps) ? steps.filter(s => s && Number(s.used || 0) > 0) : [];
  if (validSteps.length <= 1) {
    const single = validSteps[0] || null;
    return [{
      t: single?.endedAt || doneAt,
      in: Math.max(0, Math.round(Number(inTok || 0))),
      out: Math.max(0, Math.round(Number(outTok || 0))),
      cacheRead: Math.max(0, Math.round(Number(cacheRead || 0))),
      cacheWrite: Math.max(0, Math.round(Number(cacheWrite || 0))),
      reasoning: Math.max(0, Math.round(Number(reasoning || 0))),
      ms: Math.max(1, Math.round(Number(single?.apiMs || apiDurationMs || 1))),
      ttftMs: Math.max(0, Math.round(Number(single ? single.ttftMs : ttftMs || 0))),
      genMs: Math.max(0, Math.round(Number(single ? single.genMs : genMs || 0))),
      streamed: single ? Boolean(single.streamed) : Boolean(streamed),
      exact: Boolean(hasExactUsage),
      contextUsed: Math.max(0, Math.round(Number(single?.used || contextUsed || (inTok + outTok)))),
      contextWindow: Math.max(0, Math.round(Number(contextWindow || 0))),
    }];
  }
  const n = validSteps.length;
  const totalIn = Math.max(0, Math.round(Number(inTok || 0)));
  const totalOut = Math.max(0, Math.round(Number(outTok || 0)));
  const totalCr = Math.min(totalIn, Math.max(0, Math.round(Number(cacheRead || 0))));
  const totalCw = Math.min(Math.max(0, totalIn - totalCr), Math.max(0, Math.round(Number(cacheWrite || 0))));
  const totalReason = Math.min(totalOut, Math.max(0, Math.round(Number(reasoning || 0))));

  const outWeights = validSteps.map(s => Math.max(1, Number(s.outChars || 0) || Math.round(Number(s.used || 0) * 0.02) || 1));
  const outs = distributeIntegerProportionally(totalOut, outWeights);

  const reasonWeights = validSteps.map(s => Math.max(0, Number(s.thoughtChars || 0)));
  const reasons = distributeIntegerProportionally(totalReason, reasonWeights.some(w => w > 0) ? reasonWeights : outWeights, outs);

  const rawInWeights = validSteps.map((s, idx) => Math.max(1, Math.round(Number(s.used || 0)) - outs[idx]));
  const ins = distributeIntegerProportionally(totalIn, rawInWeights);

  // 缓存读优先按“上一请求上下文”容量分配（新会话首轮通常为 0，续会话首轮参考 usageStart）
  const crPriorityWeights = validSteps.map((s, idx) => {
    const prevCtx = idx === 0 ? Math.max(0, Number(usageStart || 0)) : Math.max(0, Number(validSteps[idx - 1].used || 0));
    return Math.min(ins[idx], prevCtx);
  });
  const cacheReads = distributeIntegerProportionally(totalCr, crPriorityWeights, ins);
  const uncachedCaps = ins.map((v, idx) => Math.max(0, v - cacheReads[idx]));
  const cacheWrites = distributeIntegerProportionally(totalCw, uncachedCaps, uncachedCaps);

  return validSteps.map((s, idx) => {
    const stepMs = Math.max(1, Math.round(Number(s.apiMs || Math.max(1, Math.round(apiDurationMs / n)))));
    const stepTtft = s.streamed ? Math.min(stepMs, Math.max(0, Math.round(Number(s.ttftMs || 0)))) : 0;
    const stepGen = s.streamed ? Math.min(Math.max(0, stepMs - stepTtft), Math.max(0, Math.round(Number(s.genMs || 0)))) : 0;
    return {
      t: Number(s.endedAt) || (turnStartMs + Math.round(((idx + 1) / n) * Math.max(1, doneAt - turnStartMs))),
      in: ins[idx],
      out: outs[idx],
      cacheRead: cacheReads[idx],
      cacheWrite: cacheWrites[idx],
      reasoning: reasons[idx],
      ms: stepMs,
      ttftMs: stepTtft,
      genMs: stepGen,
      streamed: Boolean(s.streamed),
      exact: Boolean(hasExactUsage),
      contextUsed: Math.max(0, Math.round(Number(s.used || (ins[idx] + outs[idx])))),
      contextWindow: Math.max(0, Math.round(Number(s.contextWindow || contextWindow || 0))),
    };
  });
}

/**
 * 标准 ACP（Agent Client Protocol，JSON-RPC 2.0 over stdio）客户端驱动。
 * 兼容 Antigravity CLI (`agy acp`)、Gemini CLI (`gemini --acp`)、OpenCode (`opencode acp`)、Goose 及所有 ACP Agent。
 */
export class AcpDriver {
  constructor({agentId, manifest, env, cwd, sessionId = "", checkpointRoot = "", onEvent, onPermissionRequest, onUserInputRequest, onElicitationRequest, onExit}) {
    this.agentId = agentId;
    this.manifest = manifest;
    this.env = env;
    this.cwd = cwd;
    this._sessionId = sessionId;
    this.checkpointRoot = checkpointRoot || defaultCheckpointRoot();
    this.onEvent = onEvent;
    this.onPermissionRequest = onPermissionRequest;
    this.onUserInputRequest = onUserInputRequest;
    this.onElicitationRequest = onElicitationRequest;
    this.onExit = onExit;
    this.child = null;
    this.seq = 0;
    this.pending = new Map();
    this.promptWatchers = new Map();
    this.activeClientRequests = 0;
    this.initialized = false;
    this.agentCapabilities = {};
    this.agentInfo = {};
    this.authMethods = [];
    this.availableCommands = [];
    this.commandAliases = new Map();
    this.terminals = new Map();
    this.termSeq = 0;
    this.closed = false;
    this.stderrTail = "";
    this.lastActivity = Date.now();
  }

  expandHome(raw) {
    if (typeof raw !== "string") return "";
    const home = process.env.HOME || "/home/agent";
    return raw.replaceAll("$HOME", home).replace(/^~(?=\/|$)/, home);
  }

  async start() {
    if (this.closed) throw new Error("Agent 已停止");
    if (this.child) return;
    const launch = this.manifest.launch || {};
    const cmd = this.expandHome(launch.command || "");
    if (!cmd) throw new Error(`Agent ${this.agentId} 缺少启动命令`);
    const args = Array.isArray(launch.args) ? launch.args.map(a => this.expandHome(String(a))) : [];
    const child = spawn(cmd, args, {
      cwd: this.cwd || "/home/agent/workspace",
      env: this.env,
      detached: process.platform === "linux",
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.child = child;
    this.closed = false;
    this.lastActivity = Date.now();
    if (process.platform === "linux" && child.pid) {
      let fd = -1;
      try {
        const muxDir = process.env.GALIAIS_MUX_DIR || path.join(process.env.HOME || "/home/agent", ".galiais", "mux");
        fd = fsSync.openSync(path.join(muxDir, "guard.ctl"), fsSync.constants.O_WRONLY | fsSync.constants.O_NONBLOCK);
        fsSync.writeSync(fd, `HARDEN ${child.pid}\n`);
      } catch {} finally {
        if (fd >= 0) { try { fsSync.closeSync(fd); } catch {} }
      }
    }

    const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
    rl.on("line", line => {
      if (this.closed || this.child !== child) return;
      const trimmed = line.trim();
      if (!trimmed || !trimmed.startsWith("{")) return;
      let msg;
      try { msg = JSON.parse(trimmed); } catch { return; }
      this.handleMessage(msg);
    });

    child.stderr.setEncoding("utf8");
    child.stderr.on("data", chunk => {
      this.lastActivity = Date.now();
      this.stderrTail = (this.stderrTail + chunk).slice(-8192);
    });
    child.stdin.once("error", error => { this.failAll(error); this.close(); });

    child.once("error", err => {
      this.closed = true;
      this.child = null;
      this.failAll(new Error(`无法启动 ${this.manifest.name || this.agentId}：${err.message}`));
      this.onExit?.(null, null);
    });
    child.once("exit", (code, signal) => {
      this.closed = true;
      this.child = null;
      const tail = this.stderrTail.trim();
      this.failAll(new Error(tail ? `${this.manifest.name} 已退出（${code ?? signal}）：${tail.slice(-400)}` : `${this.manifest.name} 已退出（${code ?? signal}）`));
      if (this.onExit) this.onExit(code, signal);
    });

    const init = await this.request("initialize", {
      protocolVersion: 1,
      clientCapabilities: {
        fs: {readTextFile: true, writeTextFile: true},
        terminal: true,
        elicitation: {form: {}, url: {}},
      },
      clientInfo: {name: "galiais_android", title: "Solbraid Agent Harness", version: "1.0.0"},
    }, 30_000);

    this.initialized = true;
    this.agentCapabilities = init?.agentCapabilities || {};
    this.agentInfo = init?.agentInfo || {};
    this.authMethods = Array.isArray(init?.authMethods) ? init.authMethods : [];
    return init;
  }

  write(obj) {
    if (!this.child || this.closed || !this.child.stdin.writable) {
      throw new Error(`${this.manifest.name || this.agentId} 进程未运行`);
    }
    this.lastActivity = Date.now();
    this.child.stdin.write(JSON.stringify(obj) + "\n");
  }

  request(method, params, timeoutMs = 120_000) {
    const id = ++this.seq;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`ACP 请求超时：${method}`));
      }, timeoutMs);
      this.pending.set(id, {resolve, reject, timer});
      try {
        this.write({jsonrpc: "2.0", id, method, ...(params !== undefined ? {params} : {})});
      } catch (err) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(err);
      }
    });
  }

  notify(method, params) {
    this.write({jsonrpc: "2.0", method, ...(params !== undefined ? {params} : {})});
  }

  respond(id, result) {
    this.write({jsonrpc: "2.0", id, result: result ?? {}});
  }

  respondError(id, code, message) {
    this.write({jsonrpc: "2.0", id, error: {code, message}});
  }

  clearPromptWatcher(id) {
    const watcher = this.promptWatchers.get(id);
    if (!watcher) return;
    if (watcher.stallTimer) clearTimeout(watcher.stallTimer);
    this.promptWatchers.delete(id);
  }

  touchPromptWatchers(sessionId = "", update = null) {
    const now = Date.now();
    for (const watcher of this.promptWatchers.values()) {
      if (sessionId && watcher.sessionId && watcher.sessionId !== sessionId) continue;
      watcher.lastProgressAt = now;
      if (update && typeof update === "object") {
        const su = update.sessionUpdate;
        if (su === "tool_call" && update.toolCallId && !isAcpMetaToolName(update.title)) {
          const st = String(update.status || "").toLowerCase();
          if (["completed", "failed", "cancelled", "canceled", "declined"].includes(st)) {
            watcher.activeTools.delete(String(update.toolCallId));
          } else {
            watcher.activeTools.add(String(update.toolCallId));
          }
        } else if (su === "tool_call_update") {
          const st = String(update.status || "").toLowerCase();
          if (["completed", "failed", "cancelled", "canceled", "declined"].includes(st)) {
            if (update.toolCallId) watcher.activeTools.delete(String(update.toolCallId));
            else watcher.activeTools.clear();
          }
        }
      }
    }
  }

  hasRunningTerminal() {
    return [...this.terminals.values()].some(t => !t.exited);
  }

  failAll(err) {
    for (const id of [...this.promptWatchers.keys()]) this.clearPromptWatcher(id);
    for (const entry of this.pending.values()) {
      if (entry.timer) clearTimeout(entry.timer);
      entry.reject(err);
    }
    this.pending.clear();
  }

  handleMessage(msg) {
    this.lastActivity = Date.now();
    if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
      const entry = this.pending.get(msg.id);
      if (!entry) return;
      this.pending.delete(msg.id);
      if (entry.timer) clearTimeout(entry.timer);
      this.clearPromptWatcher(msg.id);
      if (msg.error) {
        const rpcErr = new Error(msg.error.message || `ACP error ${msg.error.code}`);
        if (msg.error.code !== undefined) rpcErr.code = msg.error.code;
        if (msg.error.data !== undefined) rpcErr.data = msg.error.data;
        entry.reject(rpcErr);
      } else entry.resolve(msg.result);
      return;
    }
    if (Object.hasOwn(msg, "id") && typeof msg.method === "string") {
      this.handleAgentRequest(msg).catch(err => {
        try { this.respondError(msg.id, -32000, err.message || "Client request failed"); } catch {}
      });
      return;
    }
    if (typeof msg.method === "string") {
      this.handleNotification(msg.method, msg.params || {});
    }
  }

  async handleAgentRequest(msg) {
    const {id, method, params = {}} = msg;
    this.touchPromptWatchers(params.sessionId || "");
    if (method === "session/request_permission") {
      this.activeClientRequests++;
      try {
        const decision = await this.onPermissionRequest(this.agentId, params);
        if (decision?.outcome?.outcome === "selected" && !params.options?.some(option => option.optionId === decision.outcome.optionId)) {
          throw new Error("Selected permission option is not offered by the agent");
        }
        this.respond(id, decision);
      } finally {
        this.activeClientRequests = Math.max(0, this.activeClientRequests - 1);
        this.touchPromptWatchers(params.sessionId || "");
      }
      return;
    }
    if (["session/request_user_input", "session/ask_question", "ask_question", "user/ask_question", "tools/ask_question"].includes(method)) {
      if (!this.onUserInputRequest) {
        this.respondError(id, -32601, `User input handler unavailable for ${method}`);
        return;
      }
      this.activeClientRequests++;
      try {
        const decision = await this.onUserInputRequest(this.agentId, params);
        this.respond(id, decision ?? {cancelled: true, answers: {}});
      } finally {
        this.activeClientRequests = Math.max(0, this.activeClientRequests - 1);
        this.touchPromptWatchers(params.sessionId || "");
      }
      return;
    }
    if (["elicitation/create", "elicitation/request", "session/elicitation", "session/request_elicitation", "mcp/elicitation", "mcpServer/elicitation/request"].includes(method)) {
      if (!this.onElicitationRequest) {
        this.respondError(id, -32601, `Elicitation handler unavailable for ${method}`);
        return;
      }
      this.activeClientRequests++;
      try {
        const decision = await this.onElicitationRequest(this.agentId, params);
        this.respond(id, decision ?? {action: "decline"});
      } finally {
        this.activeClientRequests = Math.max(0, this.activeClientRequests - 1);
        this.touchPromptWatchers(params.sessionId || "");
      }
      return;
    }
    if (method === "fs/read_text_file") {
      const target = await this.safePath(params.path);
      const res = await safeReadTextFile(target, {
        line: params.line,
        limit: params.limit,
      });
      this.touchPromptWatchers(params.sessionId || "");
      this.respond(id, {content: res.content});
      return;
    }
    if (method === "fs/write_text_file") {
      const target = await this.safePath(params.path, true);
      if (typeof params.content !== "string" || Buffer.byteLength(params.content, "utf8") > 4 * 1024 * 1024) {
        throw new Error("File content must be text within 4 MB");
      }
      await fs.mkdir(path.dirname(target), {recursive: true});
      const checkedTarget = await this.safePath(target, true);
      await atomicWriteTextFile(checkedTarget, params.content, {
        sessionId: params.sessionId || this._sessionId || "default",
        checkpointRoot: this.checkpointRoot,
      });
      this.touchPromptWatchers(params.sessionId || "");
      this.respond(id, {});
      return;
    }
    if (method === "terminal/create") {
      const term = await this.createTerminal(params);
      this.touchPromptWatchers(params.sessionId || "");
      this.respond(id, {terminalId: term.id});
      return;
    }
    if (method === "terminal/output") {
      const term = this.terminals.get(String(params.terminalId || ""));
      if (!term) throw new Error("Terminal not found");
      this.respond(id, {
        output: term.output,
        truncated: term.truncated,
        ...(term.exited ? {exitStatus: {exitCode: term.exitCode, signal: term.signal}} : {}),
      });
      return;
    }
    if (method === "terminal/wait_for_exit") {
      const term = this.terminals.get(String(params.terminalId || ""));
      if (!term) throw new Error("Terminal not found");
      await term.exitPromise;
      this.touchPromptWatchers(params.sessionId || "");
      this.respond(id, {exitCode: term.exitCode, signal: term.signal});
      return;
    }
    if (method === "terminal/kill") {
      const term = this.terminals.get(String(params.terminalId || ""));
      if (term) this.terminateTerminal(term);
      this.respond(id, {});
      return;
    }
    if (method === "terminal/release") {
      const tid = String(params.terminalId || "");
      const term = this.terminals.get(tid);
      if (term) {
        this.terminals.delete(tid);
        this.terminateTerminal(term);
      }
      this.respond(id, {});
      return;
    }
    this.respondError(id, -32601, `Unsupported ACP client method: ${method}`);
  }

  terminateTerminal(term) {
    if (!term?.child) return;
    const child = term.child;
    const pid = child.pid;
    const send = sig => {
      try {
        if (process.platform === "linux" && pid) {
          process.kill(-pid, sig);
          return;
        }
        if (child.exitCode === null && child.signalCode === null) child.kill(sig);
      } catch (err) {
        if (err?.code === "ESRCH") return;
        if (child.exitCode === null && child.signalCode === null) {
          try { child.kill(sig); } catch {}
        }
      }
    };
    send("SIGTERM");
    if (!term.killTimer) {
      term.killTimer = setTimeout(() => {
        term.killTimer = null;
        send("SIGKILL");
      }, 2500);
      term.killTimer.unref?.();
    }
  }

  async createTerminal(params = {}) {
    if (this.terminals.size >= 8) throw new Error("Too many active ACP terminals (max 8)");
    const command = typeof params.command === "string" ? params.command.trim() : "";
    if (!command) throw new Error("Invalid terminal command");
    const args = Array.isArray(params.args) ? params.args.map(String) : [];
    const cwd = params.cwd ? await this.safePath(params.cwd) : (this.cwd || "/home/agent/workspace");
    const limit = Math.min(Math.max(Number(params.outputByteLimit) || 262_144, 4096), 1024 * 1024);
    const extraEnv = {};
    if (Array.isArray(params.env)) {
      for (const e of params.env) {
        if (e && typeof e.name === "string" && typeof e.value === "string") extraEnv[e.name] = e.value;
      }
    }
    const id = `term-${++this.termSeq}-${Date.now()}`;
    const child = spawn(command, args, {
      cwd,
      env: {...this.env, ...extraEnv},
      detached: process.platform === "linux",
      stdio: ["ignore", "pipe", "pipe"],
    });
    const entry = {id, child, killTimer: null, output: "", outputBytes: 0, truncated: false, exited: false, exitCode: null, signal: null, exitPromise: null};
    const append = chunk => {
      const str = chunk.toString("utf8");
      entry.output += str;
      entry.outputBytes += Buffer.byteLength(str, "utf8");
      if (entry.outputBytes > limit) {
        entry.output = entry.output.slice(-Math.floor(limit * 0.85));
        entry.outputBytes = Buffer.byteLength(entry.output, "utf8");
        entry.truncated = true;
      }
    };
    child.stdout.on("data", append);
    child.stderr.on("data", append);
    entry.exitPromise = new Promise(resolve => {
      child.once("error", err => {
        entry.output += `\n${err.message}`;
        entry.exited = true;
        entry.exitCode = 1;
        resolve();
      });
      child.once("exit", (code, sig) => {
        entry.exited = true;
        entry.exitCode = typeof code === "number" ? code : null;
        entry.signal = sig || null;
        resolve();
      });
    });
    this.terminals.set(id, entry);
    return entry;
  }

  async safePath(rawPath, allowMissing = false) {
    if (typeof rawPath !== "string" || !rawPath.length) throw new Error("Invalid path");
    const home = "/home/agent";
    const resolved = path.resolve(this.cwd || "/home/agent/workspace", rawPath);
    if (!resolved.startsWith(home + "/") && resolved !== home) {
      throw new Error("Path outside guest agent home is denied");
    }
    let ancestor = resolved;
    while (true) {
      try {
        const real = await fs.realpath(ancestor);
        if (!real.startsWith(home + "/") && real !== home) throw new Error("Symlink outside guest agent home is denied");
        return path.join(real, path.relative(ancestor, resolved));
      } catch (error) {
        if (!allowMissing || error.code !== "ENOENT") throw error;
        // 悬空符号链接不能按“尚未创建的普通路径”处理。
        const entry = await fs.lstat(ancestor).catch(cause => {
          if (cause.code !== "ENOENT") throw cause;
          return null;
        });
        if (entry?.isSymbolicLink()) throw new Error("Dangling symlink is denied");
        if (ancestor === home) throw error;
        ancestor = path.dirname(ancestor);
      }
    }
  }

  handleNotification(method, params) {
    if (method === "session/update") {
      const sessionId = params.sessionId || "";
      let update = params.update || params;
      if (update?.sessionUpdate === "available_commands_update") {
        const normalized = normalizeSkillCommands(update.availableCommands);
        this.availableCommands = normalized.commands;
        this.commandAliases = normalized.aliases;
        update = {...update, availableCommands: normalized.commands};
      }
      this.touchPromptWatchers(sessionId, update);
      this.onEvent({agentId: this.agentId, sessionId, kind: "acp-update", update});
    } else {
      this.touchPromptWatchers(params.sessionId || "");
      this.onEvent({agentId: this.agentId, sessionId: params.sessionId || "", kind: "raw", method, params});
    }
  }

  async authenticate(methodId) {
    await this.start();
    return await this.request("authenticate", {methodId}, 30_000);
  }

  async logout() {
    await this.start();
    if (this.agentCapabilities?.auth?.logout) {
      return await this.request("auth/logout", {}, 30_000);
    }
    return {ok: false, unsupported: true};
  }

  async listSessions(cwd = null, cursor = null) {
    await this.start();
    if (this.agentCapabilities?.sessionCapabilities?.list) {
      return await this.request("session/list", {...(cwd ? {cwd} : {}), ...(cursor ? {cursor} : {})}, 30_000);
    }
    return {sessions: []};
  }

  async closeSession(sessionId) {
    if (!this.child || this.closed || !sessionId) return;
    if (this.agentCapabilities?.sessionCapabilities?.close) {
      try { await this.request("session/close", {sessionId}, 10_000); } catch {}
    }
  }

  async newSession(cwd, mcpServers = [], additionalDirectories = []) {
    await this.start();
    const extraDirs = Array.isArray(additionalDirectories) ? additionalDirectories.filter(Boolean) : [];
    const params = {
      cwd: cwd || this.cwd,
      mcpServers,
      ...(extraDirs.length && this.agentCapabilities?.sessionCapabilities?.additionalDirectories ? {additionalDirectories: extraDirs} : {}),
    };
    return await this.request("session/new", params, 60_000);
  }

  async resumeSession(sessionId, cwd, mcpServers = [], additionalDirectories = []) {
    await this.start();
    const extraDirs = Array.isArray(additionalDirectories) ? additionalDirectories.filter(Boolean) : [];
    const params = {
      sessionId,
      cwd: cwd || this.cwd,
      mcpServers,
      ...(extraDirs.length && this.agentCapabilities?.sessionCapabilities?.additionalDirectories ? {additionalDirectories: extraDirs} : {}),
    };
    if (this.agentCapabilities?.sessionCapabilities?.resume) {
      try {
        return await this.request("session/resume", params, 60_000);
      } catch (resumeErr) {
        // 仅当 Agent 声明支持 session/load 时才回退，避免静默吞错留下未挂载的无效会话
        if (!this.agentCapabilities?.loadSession) throw resumeErr;
      }
    }
    return await this.loadSession(sessionId, cwd, mcpServers, extraDirs);
  }

  async loadSession(sessionId, cwd, mcpServers = [], additionalDirectories = []) {
    await this.start();
    if (this.agentCapabilities?.loadSession) {
      const extraDirs = Array.isArray(additionalDirectories) ? additionalDirectories.filter(Boolean) : [];
      const params = {
        sessionId,
        cwd: cwd || this.cwd,
        mcpServers,
        ...(extraDirs.length && this.agentCapabilities?.sessionCapabilities?.additionalDirectories ? {additionalDirectories: extraDirs} : {}),
      };
      return await this.request("session/load", params, 60_000);
    }
    return null;
  }

  async forkSession(sessionId, cwd, mcpServers = [], additionalDirectories = []) {
    await this.start();
    if (!this.agentCapabilities?.sessionCapabilities?.fork) return null;
    const extraDirs = Array.isArray(additionalDirectories) ? additionalDirectories.filter(Boolean) : [];
    const params = {
      sessionId,
      cwd: cwd || this.cwd,
      mcpServers,
      ...(extraDirs.length && this.agentCapabilities?.sessionCapabilities?.additionalDirectories ? {additionalDirectories: extraDirs} : {}),
    };
    return await this.request("session/fork", params, 60_000);
  }

  rewritePromptSkillCommands(promptBlocks) {
    if (typeof promptBlocks === "string") {
      return rewriteSkillCommandInvocation(promptBlocks, this.commandAliases);
    }
    if (!Array.isArray(promptBlocks) || this.commandAliases.size === 0) return promptBlocks;
    let rewritten = false;
    return promptBlocks.map(block => {
      if (rewritten || !block || block.type !== "text" || typeof block.text !== "string") return block;
      const text = rewriteSkillCommandInvocation(block.text, this.commandAliases);
      if (text === block.text) return block;
      rewritten = true;
      return {...block, text};
    });
  }

  async prompt(sessionId, promptBlocks, options = {}) {
    await this.start();
    const timeoutMs = Number(options.timeoutMs) > 0 ? Number(options.timeoutMs) : 0;
    const stallTimeoutMs = options.stallTimeoutMs === 0
      ? 0
      : (Number(options.stallTimeoutMs) > 0 ? Number(options.stallTimeoutMs) : 300_000);
    const id = ++this.seq;
    return await new Promise((resolve, reject) => {
      const timer = timeoutMs > 0 ? setTimeout(() => {
        this.clearPromptWatcher(id);
        this.pending.delete(id);
        reject(new Error("ACP 请求超时：session/prompt"));
      }, timeoutMs) : null;
      this.pending.set(id, {resolve, reject, timer});
      const watcher = {
        sessionId: String(sessionId || ""),
        lastProgressAt: Date.now(),
        activeTools: new Set(),
        stallTimer: null,
      };
      this.promptWatchers.set(id, watcher);
      if (stallTimeoutMs > 0) {
        const scheduleStallCheck = (delayMs) => {
          watcher.stallTimer = setTimeout(() => {
            watcher.stallTimer = null;
            if (!this.pending.has(id)) {
              this.clearPromptWatcher(id);
              return;
            }
            // 等待用户审批/提问或正在执行工具（如编译/命令）时不判定为模型流卡死
            if (this.activeClientRequests > 0 || watcher.activeTools.size > 0 || this.hasRunningTerminal()) {
              watcher.lastProgressAt = Date.now();
              scheduleStallCheck(Math.min(stallTimeoutMs, 30_000));
              return;
            }
            const elapsed = Date.now() - watcher.lastProgressAt;
            if (elapsed >= stallTimeoutMs) {
              this.clearPromptWatcher(id);
              const entry = this.pending.get(id);
              if (!entry) return;
              this.pending.delete(id);
              if (entry.timer) clearTimeout(entry.timer);
              try { this.notify("session/cancel", {sessionId}); } catch {}
              entry.reject(new AcpStreamStallError(stallTimeoutMs));
              return;
            }
            scheduleStallCheck(Math.max(40, stallTimeoutMs - elapsed));
          }, Math.max(40, delayMs));
          watcher.stallTimer.unref?.();
        };
        scheduleStallCheck(stallTimeoutMs);
      }
      try {
        this.write({jsonrpc: "2.0", id, method: "session/prompt", params: {sessionId, prompt: this.rewritePromptSkillCommands(promptBlocks)}});
      } catch (err) {
        if (timer) clearTimeout(timer);
        this.clearPromptWatcher(id);
        this.pending.delete(id);
        reject(err);
      }
    });
  }

  async cancel(sessionId, {graceMs = 2500, recycleOnHang = true, onRecycle} = {}) {
    if (!this.child || this.closed) return;
    try { this.notify("session/cancel", {sessionId}); } catch {}
    // 对齐原生生命周期（如 interruptClaudeTurn）：若 agy acp 在收到 session/cancel 后陷入内部退避睡眠未回传 session/prompt 响应，
    // 在 graceMs 后后台兜底结束仍挂起的 prompt 请求，杜绝无限卡在推理状态。
    const targetSession = String(sessionId || "");
    const matchingPromptIds = [];
    for (const [id, watcher] of this.promptWatchers.entries()) {
      if (!targetSession || !watcher.sessionId || watcher.sessionId === targetSession) {
        matchingPromptIds.push(id);
      }
    }
    if (!matchingPromptIds.length || graceMs <= 0) return;
    const child = this.child;
    const timer = setTimeout(async () => {
      const forced = [];
      for (const id of matchingPromptIds) {
        const entry = this.pending.get(id);
        if (!entry) continue;
        this.pending.delete(id);
        if (entry.timer) clearTimeout(entry.timer);
        this.clearPromptWatcher(id);
        forced.push(entry);
      }
      if (forced.length && recycleOnHang && !this.closed && this.child === child) {
        const exited = new Promise(resolve => child.once("exit", resolve));
        onRecycle?.();
        if (!this.closed) this.close();
        await exited;
      }
      for (const entry of forced) entry.resolve({stopReason: "cancelled"});
    }, graceMs);
    timer.unref?.();
  }

  async setMode(sessionId, modeId) {
    await this.start();
    return await this.request("session/set_mode", {sessionId, modeId}, 30_000);
  }

  async setModel(sessionId, modelId) {
    await this.start();
    return await this.request("session/set_model", {sessionId, modelId}, 30_000);
  }

  async setConfigOption(sessionId, configId, value) {
    await this.start();
    return await this.request("session/set_config_option", {sessionId, configId, value}, 30_000);
  }

  close() {
    this.closed = true;
    for (const term of this.terminals.values()) {
      this.terminateTerminal(term);
    }
    this.terminals.clear();
    const c = this.child;
    this.child = null;
    if (c) {
      const signal = value => {
        try {
          // 无论组长是否已退出，均向独立进程组发送信号，确保抗 TERM 后代被 SIGKILL 回收（无成员时 ESRCH 自动忽略）
          if (process.platform === "linux" && c.pid) {
            process.kill(-c.pid, value);
            return;
          }
          if (c.exitCode === null && c.signalCode === null) c.kill(value);
        } catch (error) { if (error.code !== "ESRCH") this.failAll(error); }
      };
      signal("SIGTERM");
      setTimeout(() => signal("SIGKILL"), 2500).unref();
    }
    this.failAll(new Error("Agent 已停止"));
  }
}

/**
 * 从 Antigravity `stream-json` `step_update` 中无重复地提取单步增量文本：
 * - 优先消费真正的增量字段（`*_delta`），并同步累积进 `emittedMap`；
 * - 若只提供累计全量字段（如 `su.thinking` / `su.text` 在 RUNNING 与 DONE 各推一次），
 *   则只返回超出已发前缀的新增后缀，杜绝同一思考步骤被整段翻倍叠加。
 */
export function extractStepUpdateDelta(emittedMap, stepKey, deltaValue, cumulativeValue) {
  const key = String(stepKey ?? "0");
  const prev = emittedMap.get(key) || "";
  if (typeof deltaValue === "string" && deltaValue.length > 0) {
    emittedMap.set(key, prev + deltaValue);
    return deltaValue;
  }
  if (typeof cumulativeValue === "string" && cumulativeValue.length > 0) {
    if (cumulativeValue === prev) return "";
    if (prev && cumulativeValue.startsWith(prev)) {
      emittedMap.set(key, cumulativeValue);
      return cumulativeValue.slice(prev.length);
    }
    if (prev && prev.startsWith(cumulativeValue)) return "";
    emittedMap.set(key, cumulativeValue);
    return cumulativeValue;
  }
  return "";
}

/**
 * 对回合落盘前的 `timelineOrder` 执行幂等思考块清洗：
 * 1) 过滤文本完全一致的重复思考；
 * 2) 同一步骤（中间无 tool/plan/receipt）内，若更完整的重试思考以此前残缺思考（长度 >= 24）为前缀，保留更完整版本并移除残缺前缀。
 */
export function deduplicateTimelineThoughts(entries) {
  if (!Array.isArray(entries) || entries.length <= 1) return entries || [];
  const seen = new Set();
  const stepThoughts = [];
  const out = [];
  for (const entry of entries) {
    if (!entry) continue;
    if (entry.type === "thought") {
      const cleaned = String(entry.ref?.text || "").trim();
      if (!cleaned) continue;
      const norm = cleaned.replace(/\s+/g, " ");
      if (seen.has(norm)) continue;
      if (norm.length >= 24 && stepThoughts.some(st => st.norm.startsWith(norm))) {
        continue;
      }
      for (let i = stepThoughts.length - 1; i >= 0; i--) {
        if (stepThoughts[i].norm.length >= 24 && norm.startsWith(stepThoughts[i].norm)) {
          out[stepThoughts[i].outIdx] = null;
          stepThoughts.splice(i, 1);
        }
      }
      seen.add(norm);
      stepThoughts.push({outIdx: out.length, norm});
      out.push(entry);
    } else {
      if (entry.type === "tool" || entry.type === "plan" || entry.type === "receipt") {
        stepThoughts.length = 0;
      }
      out.push(entry);
    }
  }
  return out.filter(Boolean);
}
