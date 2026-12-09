import {startProviderStream} from "./provider-connection.mjs";
import {createHash, randomUUID} from "node:crypto";

// 协议转换工具：支持 OpenAI Responses、OpenAI Chat Completions、Anthropic Messages、Google Gemini 四种协议双向互通。

export const GEMINI_SKIP_THOUGHT_SIG = "skip_thought_signature_validator";
export const GEMINI_SKIP_THOUGHT_SIG_B64 = Buffer.from(GEMINI_SKIP_THOUGHT_SIG, "utf8").toString("base64");

const MAX_THOUGHT_SIGS = 4096;
const geminiThoughtSignatures = new Map(); // callId -> {sig, providerId}
const anthropicThinkingRecords = new Map(); // key -> {blocks, rawSig, providerId}

function toolCallFingerprint(name, argsRaw) {
  const n = String(name || "").trim();
  if (!n) return "";
  const a = typeof argsRaw === "string" ? argsRaw.trim() : JSON.stringify(argsRaw ?? {});
  return "fp:" + n + ":" + createHash("sha256").update(a).digest("hex").slice(0, 16);
}

function isStrictStandardBase64(s) {
  if (typeof s !== "string" || s.length < 16 || s.length % 4 !== 0) return false;
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(s)) return false;
  try {
    return Buffer.from(s, "base64").toString("base64") === s;
  } catch {
    return false;
  }
}

export function recordGeminiThoughtSignature(callId, sig, providerId = "") {
  if (!callId || typeof sig !== "string" || !sig.trim()) return;
  const key = String(callId);
  geminiThoughtSignatures.delete(key);
  geminiThoughtSignatures.set(key, {sig, providerId: String(providerId || "")});
  if (geminiThoughtSignatures.size > MAX_THOUGHT_SIGS) {
    const oldest = geminiThoughtSignatures.keys().next().value;
    if (oldest !== undefined) geminiThoughtSignatures.delete(oldest);
  }
}

export function lookupGeminiThoughtSignature(callId, providerId = "") {
  if (!callId) return null;
  const entry = geminiThoughtSignatures.get(String(callId));
  if (!entry) return null;
  if (providerId && entry.providerId && entry.providerId !== String(providerId)) return null;
  return entry.sig;
}

export function recordAnthropicThinking(callId, blocks, providerId = "", fallbackKey = "") {
  if (!Array.isArray(blocks) || !blocks.length) return;
  const cleanBlocks = blocks.filter(b =>
    (b?.type === "thinking" && typeof b.signature === "string" && b.signature.trim().length > 0)
    || (b?.type === "redacted_thinking" && typeof b.data === "string" && b.data.trim().length > 0),
  );
  if (!cleanBlocks.length) return;
  const rawSig = cleanBlocks.find(b => b.type === "thinking" && b.signature)?.signature || "";
  const record = {blocks: cleanBlocks, rawSig, providerId: String(providerId || "")};
  const keys = [callId ? String(callId) : "", fallbackKey ? String(fallbackKey) : ""].filter(Boolean);
  for (const key of keys) {
    anthropicThinkingRecords.delete(key);
    anthropicThinkingRecords.set(key, record);
    if (anthropicThinkingRecords.size > MAX_THOUGHT_SIGS) {
      const oldest = anthropicThinkingRecords.keys().next().value;
      if (oldest !== undefined) anthropicThinkingRecords.delete(oldest);
    }
  }
  if (callId && rawSig) recordGeminiThoughtSignature(callId, rawSig, providerId);
}

export function lookupAnthropicThinking(callId, providerId = "", fallbackKey = "") {
  const pid = String(providerId || "");
  for (const key of [callId ? String(callId) : "", fallbackKey ? String(fallbackKey) : ""]) {
    if (!key) continue;
    const entry = anthropicThinkingRecords.get(key);
    if (!entry) continue;
    if (pid && entry.providerId && entry.providerId !== pid) continue;
    return entry;
  }
  return null;
}

export function sanitizeCallId(rawId, fallbackPrefix = "call_", seq = 1, maxLen = 64) {
  const s = typeof rawId === "string" ? rawId.trim() : "";
  if (!s) return `${fallbackPrefix}${seq}`;
  if (/^[a-zA-Z0-9_-]+$/.test(s) && s.length <= maxLen) return s;
  const hash = createHash("sha256").update(s).digest("hex").slice(0, 12);
  const clean = s.replace(/[^a-zA-Z0-9_-]/g, "_").replace(/^_+|_+$/g, "").slice(0, Math.max(8, maxLen - 14));
  return `${clean || fallbackPrefix.replace(/_+$/, "")}_${hash}`.slice(0, maxLen);
}

/** 构造长度 <=64 且字符合法的跨协议工具名映射，确保超长 MCP/namespace 工具名可逆往返。 */
function encodeSafeToolName(rawName, targetMaxLen = 64, allowDot = false) {
  const name = String(rawName || "").trim();
  if (!name) return "tool";
  const re = allowDot ? /^[a-zA-Z_][a-zA-Z0-9_.:-]*$/ : /^[a-zA-Z0-9_-]+$/;
  if (re.test(name) && name.length <= targetMaxLen) return name;
  const hash = createHash("sha256").update(name).digest("hex").slice(0, 10);
  const replaced = name.replace(allowDot ? /[^a-zA-Z0-9_.:-]/g : /[^a-zA-Z0-9_-]/g, "_");
  const prefixed = allowDot && !/^[a-zA-Z_]/.test(replaced) ? `t_${replaced}` : replaced;
  const head = prefixed.slice(0, Math.max(8, targetMaxLen - 11));
  return `${head}_${hash}`.slice(0, targetMaxLen);
}

function createToolNameTable(tools, {maxLen = 64, allowDot = false} = {}) {
  const toWire = new Map();
  const fromWire = new Map();
  const used = new Set();
  for (const t of tools || []) {
    if (!t?.name || toWire.has(t.name)) continue;
    let wire = encodeSafeToolName(t.name, maxLen, allowDot);
    if (used.has(wire)) {
      const hash = createHash("sha256").update(t.name).digest("hex").slice(0, 10);
      wire = `${wire.slice(0, Math.max(8, maxLen - 11))}_${hash}`.slice(0, maxLen);
    }
    used.add(wire);
    toWire.set(t.name, wire);
    fromWire.set(wire, t.name);
  }
  return {
    encode: (name) => {
      if (!name) return name;
      if (toWire.has(name)) return toWire.get(name);
      return encodeSafeToolName(name, maxLen, allowDot);
    },
    decode: (wire) => fromWire.get(wire) || wire,
    fromWire,
  };
}

/** 从 Anthropic 请求体中提取已出现过的所有 tool_use.id，供 AnthropicSseWriter 避免会话内 ID 碰撞。 */
export function collectAnthropicSeenToolIds(body) {
  const seen = new Set();
  for (const msg of body?.messages ?? []) {
    if (!Array.isArray(msg?.content)) continue;
    for (const b of msg.content) {
      if (b?.type === "tool_use" && typeof b.id === "string" && b.id) seen.add(b.id);
    }
  }
  return seen;
}

/** 跨协议或上游缺失 count_tokens / :countTokens 时的本地快速精准估算。 */
export function estimateRequestTokens(body) {
  let chars = 0;
  let cjk = 0;
  let images = 0;
  const countStr = (s) => {
    if (typeof s !== "string" || !s) return;
    chars += s.length;
    for (let i = 0; i < s.length; i++) {
      const code = s.charCodeAt(i);
      if (code >= 0x3000 && code <= 0x9fff) cjk++;
    }
  };
  const walk = (v, depth = 0) => {
    if (v == null || depth > 14) return;
    if (typeof v === "string") { countStr(v); return; }
    if (Array.isArray(v)) { for (const x of v) walk(x, depth + 1); return; }
    if (typeof v !== "object") return;
    if (v.type === "image" || v.type === "input_image" || v.type === "image_url" || v.inlineData || v.inline_data) {
      images++;
      return;
    }
    if (v.type === "document" && v.source?.type === "base64") {
      images += Math.max(2, Math.ceil((String(v.source.data || "").length * 0.75) / 16000));
      return;
    }
    for (const [k, val] of Object.entries(v)) {
      if (k === "data" && typeof val === "string" && val.length > 2048) {
        images++;
        continue;
      }
      if (typeof val === "string") { countStr(k); countStr(val); }
      else walk(val, depth + 1);
    }
  };
  walk(body?.system);
  walk(body?.systemInstruction || body?.system_instruction);
  walk(body?.instructions);
  walk(body?.tools);
  walk(body?.messages);
  walk(body?.input);
  walk(body?.contents);
  const nonCjk = Math.max(0, chars - cjk);
  const textTokens = Math.ceil(cjk * 1.15 + nonCjk / 3.8);
  return Math.max(1, textTokens + images * 1200);
}

export function textOfContent(content) {
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return content == null ? "" : String(content);
  return content.map((part) => {
    if (typeof part === "string") return part;
    if (["text", "input_text", "output_text", "summary_text", "reasoning_text"].includes(part?.type)) return part.text ?? "";
    if (part?.type === "refusal") return part.refusal ?? part.text ?? "";
    if (part?.type === "tool_reference" && part.tool_name) return `[Loaded tool: ${part.tool_name}]`;
    return "";
  }).filter(Boolean).join("\n");
}

function parseDataUrl(url) {
  const m = typeof url === "string" && /^data:([^;,]+);base64,(.+)$/s.exec(url);
  return m ? {mediaType: m[1], data: m[2]} : null;
}

function anthropicInputPart(block) {
  if (block == null) return {type: "input_text", text: ""};
  if (typeof block === "string") return {type: "input_text", text: block};
  if (block?.type === "text") return {type: "input_text", text: block.text ?? ""};
  if (block?.type === "tool_reference") {
    return {type: "input_text", text: block.tool_name ? `[Loaded tool: ${block.tool_name}]` : ""};
  }
  if (block?.type === "search_result") {
    const title = block.title || block.source || "";
    const text = textOfContent(block.content);
    return {type: "input_text", text: title ? `[${title}]\n${text}` : text};
  }
  if (block?.type === "web_search_tool_result" || block?.type === "code_execution_tool_result" || block?.type === "mcp_tool_result") {
    return {type: "input_text", text: typeof block.content === "string" ? block.content : JSON.stringify(block.content ?? {})};
  }
  if (block?.type === "compaction") {
    return {type: "input_text", text: typeof block.content === "string" ? block.content : textOfContent(block.content)};
  }
  const source = block?.source;
  if (block?.type === "document" && source?.type === "text") return {type: "input_text", text: source.data ?? ""};
  if (block?.type === "document" && source?.type === "content") {
    return {type: "input_text", text: textOfContent(source.content)};
  }
  if (block?.type === "image" || block?.type === "document") {
    if (source?.type === "url" && source.url) {
      return block.type === "image" ? {type: "input_image", image_url: source.url} : {type: "input_file", file_url: source.url};
    }
    if (source?.type === "base64" && source.media_type && source.data) {
      const data = `data:${source.media_type};base64,${source.data}`;
      return block.type === "image" ? {type: "input_image", image_url: data}
        : {type: "input_file", filename: block.title || (source.media_type === "application/pdf" ? "document.pdf" : "document"), file_data: data};
    }
    return {type: "input_text", text: `[Omitted ${block.type}: ${block.title || source?.type || "unavailable"}]`};
  }
  if (typeof block?.text === "string") return {type: "input_text", text: block.text};
  return {type: "input_text", text: JSON.stringify(block)};
}

function chatInputPart(part) {
  if (typeof part === "string") return {type: "text", text: part};
  if (part?.type === "input_image" && part.image_url) return {type: "image_url", image_url: {url: part.image_url}};
  if (part?.type === "image_url") {
    const url = typeof part.image_url === "string" ? part.image_url : part.image_url?.url;
    if (url) return {type: "image_url", image_url: {url}};
  }
  if (part?.type === "input_file" && part.file_data) return {type: "file", file: {filename: part.filename || "document", file_data: part.file_data}};
  if (part?.type === "input_file" && part.file_url) return {type: "text", text: `[Attached file URL: ${part.file_url}]`};
  if (part?.type === "input_text" || part?.type === "output_text" || part?.type === "text") return {type: "text", text: part.text ?? ""};
  if (part?.type === "refusal") return {type: "text", text: part.refusal ?? part.text ?? ""};
  return {type: "text", text: typeof part?.text === "string" ? part.text : JSON.stringify(part ?? "")};
}

function anthropicToolOutput(block) {
  const raw = Array.isArray(block.content) ? block.content : (block.content == null ? [] : [block.content]);
  const parts = raw.map(anthropicInputPart).filter(p => p.type !== "input_text" || p.text !== "");
  if (!parts.length) return block.is_error ? "[ERROR]" : "";
  if (parts.every(p => p.type === "input_text")) {
    const text = textOfContent(parts);
    return block.is_error ? `[ERROR] ${text}` : text;
  }
  return block.is_error ? [{type: "input_text", text: "[ERROR]"}, ...parts] : parts;
}

// Chat 的 tool 消息只接受文本；若工具结果附带截图/文档，将文本留在 tool 消息中，并将多媒体拆分到紧随其后的 user 消息中以便视觉模型正常读取。
function chatToolOutputParts(output) {
  if (!Array.isArray(output)) {
    const text = typeof output === "string" ? output : (output == null ? "" : JSON.stringify(output));
    return {text, media: []};
  }
  const texts = [];
  const media = [];
  for (const p of output) {
    if (typeof p === "string") {
      if (p) texts.push(p);
    } else if (["text", "input_text", "output_text", "summary_text"].includes(p?.type)) {
      if (p.text) texts.push(p.text);
    } else if (p?.type === "input_image" || p?.type === "image_url" || p?.type === "input_file") {
      media.push(chatInputPart(p));
    } else if (p != null) {
      texts.push(JSON.stringify(p));
    }
  }
  if (media.length && !texts.length) texts.push("[Attached image/file from tool output follows in the next user message]");
  else if (media.length) texts.push("[Attached media from tool output follows in the next user message]");
  return {text: texts.join("\n"), media};
}

function chatToolOutput(output) {
  return chatToolOutputParts(output).text;
}

function anthropicPartFromInput(p) {
  if (typeof p === "string") return {type: "text", text: p};
  if (p?.type === "input_image" || p?.type === "image_url" || p?.type === "input_file") {
    const isImg = p.type === "input_image" || p.type === "image_url";
    const type = isImg ? "image" : "document";
    const url = typeof p.image_url === "string" ? p.image_url : (p.image_url?.url || p.file_url);
    const parsed = parseDataUrl(p.file_data || url);
    if (parsed) return {type, source: {type: "base64", media_type: parsed.mediaType, data: parsed.data}};
    if (url) return {type, source: {type: "url", url}};
    return {type: "text", text: `[Omitted ${type}: missing content or URL]`};
  }
  if (["input_text", "output_text", "text", "summary_text"].includes(p?.type)) return {type: "text", text: p.text ?? ""};
  if (p?.type === "refusal") return {type: "text", text: p.refusal ?? p.text ?? ""};
  return {type: "text", text: JSON.stringify(p ?? "")};
}

const GEMINI_SUPPORTED_IMAGE_MIMES = new Set(["image/png", "image/jpeg", "image/webp", "image/heic", "image/heif"]);

function geminiPartFromInput(p) {
  if (typeof p === "string" || ["input_text", "output_text", "text", "summary_text"].includes(p?.type)) {
    return {text: typeof p === "string" ? p : (p.text ?? "")};
  }
  if (p?.type === "refusal") return {text: p.refusal ?? p.text ?? ""};
  const url = typeof p?.image_url === "string" ? p.image_url : (p?.image_url?.url || p?.file_url);
  const parsed = parseDataUrl(p?.file_data || url);
  if (parsed) {
    const mime = parsed.mediaType.toLowerCase().trim();
    if (mime.startsWith("image/") && !GEMINI_SUPPORTED_IMAGE_MIMES.has(mime)) {
      return {text: `[Image omitted: Gemini supports PNG/JPEG/WebP/HEIC/HEIF, got ${mime}]`};
    }
    return {inlineData: {mimeType: mime, data: parsed.data}};
  }
  if (url) {
    const inferredMime = /\.png(?:\?|$)/i.test(url) ? "image/png"
      : /\.webp(?:\?|$)/i.test(url) ? "image/webp"
      : /\.pdf(?:\?|$)/i.test(url) ? "application/pdf"
      : "image/jpeg";
    return {fileData: {mimeType: inferredMime, fileUri: url}};
  }
  return {text: JSON.stringify(p ?? "")};
}

function geminiToolResponse(name, output, isError = false, callId = "") {
  const parts = Array.isArray(output) ? output.map(geminiPartFromInput) : [];
  const media = parts.filter(p => !Object.hasOwn(p, "text"));
  const textOut = typeof output === "string" ? output : (Array.isArray(output) ? textOfContent(output) : JSON.stringify(output ?? ""));
  return {
    functionResponse: {
      ...(callId ? {id: callId} : {}),
      name,
      response: {output: textOut, ...(isError ? {isError: true} : {})},
      ...(media.length ? {parts: media} : {}),
    },
  };
}

function inputFromGeminiMedia(part) {
  const inline = part.inlineData || part.inline_data;
  const file = part.fileData || part.file_data;
  const mime = inline?.mimeType || inline?.mime_type || file?.mimeType || file?.mime_type || "";
  const data = inline?.data;
  const url = file?.fileUri || file?.file_uri;
  if (url && !/^https?:\/\//i.test(url)) {
    return {type: "input_text", text: `[Gemini file reference (${mime || "file"}): ${url}]`};
  }
  if (!url && !(data && mime)) {
    return {type: "input_text", text: "[Omitted Gemini media attachment: missing content or mimeType]"};
  }
  const source = url || `data:${mime};base64,${data}`;
  if (mime.startsWith("image/")) return {type: "input_image", image_url: source};
  if (url) return {type: "input_file", file_url: url};
  return {type: "input_file", filename: inline?.displayName || inline?.display_name || (mime === "application/pdf" ? "document.pdf" : "attachment"), file_data: source};
}

const GEMINI_ALLOWED_FORMATS = {
  string: new Set(["enum", "date-time"]),
  integer: new Set(["int32", "int64"]),
  number: new Set(["float", "double"]),
};

const GEMINI_ALLOWED_SCHEMA_KEYS = new Set([
  "type", "format", "description", "nullable", "enum", "items", "properties", "required",
  "minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "minProperties", "maxProperties", "pattern",
]);

function resolveLocalRef(ref, defs) {
  if (typeof ref !== "string" || !defs) return null;
  const m = /^#\/(?:\$defs|definitions)\/(.+)$/.exec(ref);
  if (!m) return null;
  const key = m[1].replace(/~1/g, "/").replace(/~0/g, "~");
  return defs[key] ?? null;
}

function sanitizeGeminiSchemaNode(schema, defs, isRoot = false, visited = new Set()) {
  if (schema === true) return isRoot ? {type: "object", properties: {}} : {type: "string"};
  if (schema === false) return null;
  if (!schema || typeof schema !== "object") return isRoot ? {type: "object", properties: {}} : {type: "string"};
  if (Array.isArray(schema)) return schema.map(s => sanitizeGeminiSchemaNode(s, defs, false, visited)).filter(Boolean);

  if (typeof schema.$ref === "string") {
    if (visited.has(schema.$ref)) return {type: "object", properties: {}};
    const target = resolveLocalRef(schema.$ref, defs);
    if (target) {
      const nextVisited = new Set(visited);
      nextVisited.add(schema.$ref);
      const merged = {...target};
      if (schema.description && !merged.description) merged.description = schema.description;
      return sanitizeGeminiSchemaNode(merged, defs, isRoot, nextVisited);
    }
    return isRoot ? {type: "object", properties: {}} : {type: "string", ...(schema.description ? {description: schema.description} : {})};
  }

  // Merge allOf into a single flat object before sanitizing
  if (Array.isArray(schema.allOf) && schema.allOf.length) {
    const merged = {...schema};
    delete merged.allOf;
    const mergedProps = {...(merged.properties && typeof merged.properties === "object" ? merged.properties : {})};
    const mergedReq = new Set(Array.isArray(merged.required) ? merged.required : []);
    for (const sub of schema.allOf) {
      const resolved = typeof sub?.$ref === "string" ? (resolveLocalRef(sub.$ref, defs) || sub) : sub;
      if (!resolved || typeof resolved !== "object") continue;
      if (!merged.type && resolved.type) merged.type = resolved.type;
      if (!merged.description && resolved.description) merged.description = resolved.description;
      if (resolved.properties && typeof resolved.properties === "object") Object.assign(mergedProps, resolved.properties);
      if (Array.isArray(resolved.required)) for (const r of resolved.required) mergedReq.add(r);
    }
    if (Object.keys(mergedProps).length) {
      merged.type = merged.type || "object";
      merged.properties = mergedProps;
    }
    if (mergedReq.size) merged.required = [...mergedReq];
    return sanitizeGeminiSchemaNode(merged, defs, isRoot, visited);
  }

  const out = {};
  if (schema.description != null) out.description = String(schema.description);

  if (schema.const !== undefined && schema.const !== null) {
    out.type = "string";
    out.enum = [String(schema.const)];
  }

  if (Array.isArray(schema.type)) {
    const nonNull = schema.type.filter(t => t !== "null").map(t => String(t).toLowerCase());
    out.type = nonNull[0] ?? "string";
    if (schema.type.includes("null")) out.nullable = true;
  } else if (typeof schema.type === "string") {
    const lower = schema.type.toLowerCase();
    if (lower === "null") { out.type = "string"; out.nullable = true; }
    else out.type = lower;
  }

  const union = Array.isArray(schema.anyOf) ? schema.anyOf : (Array.isArray(schema.oneOf) ? schema.oneOf : null);
  if (union) {
    const nonNull = union.filter(v => v && v !== false && !(typeof v === "object" && String(v.type || "").toLowerCase() === "null"));
    const hasNull = union.some(v => v && typeof v === "object" && String(v.type || "").toLowerCase() === "null");
    if (hasNull) out.nullable = true;
    if (nonNull.length === 1) {
      const sub = sanitizeGeminiSchemaNode(nonNull[0], defs, isRoot, visited);
      if (sub) {
        const desc = out.description || sub.description;
        Object.assign(out, sub);
        if (desc) out.description = desc;
        if (hasNull) out.nullable = true;
      }
    } else if (nonNull.length > 1) {
      const sanitizedBranches = nonNull.map(b => sanitizeGeminiSchemaNode(b, defs, false, visited)).filter(Boolean);
      const types = new Set(sanitizedBranches.map(b => b.type).filter(Boolean));
      if (types.size === 1) {
        const onlyType = [...types][0];
        out.type = onlyType;
        if (onlyType === "string" && sanitizedBranches.every(b => Array.isArray(b.enum))) {
          out.enum = [...new Set(sanitizedBranches.flatMap(b => b.enum))];
        } else if (onlyType === "object") {
          const props = {};
          for (const b of sanitizedBranches) Object.assign(props, b.properties || {});
          out.properties = props;
        } else if (onlyType === "array") {
          out.items = sanitizedBranches.find(b => b.items)?.items || {type: "string"};
        }
      } else {
        // Mixed union (e.g. string | array | object): Gemini Schema allows one type per node; pick object if structured or string fallback
        const objBranch = sanitizedBranches.find(b => b.type === "object" && Object.keys(b.properties || {}).length > 0);
        if (objBranch && isRoot) Object.assign(out, objBranch);
        else out.type = out.type || "string";
      }
    }
  }

  for (const [key, val] of Object.entries(schema)) {
    if (key.startsWith("x-") || !GEMINI_ALLOWED_SCHEMA_KEYS.has(key)) continue;
    if (key === "type" || key === "description" || key === "nullable") continue;
    if (key === "properties" && val && typeof val === "object" && !Array.isArray(val)) {
      const props = {};
      for (const [pk, pv] of Object.entries(val)) {
        const cleaned = sanitizeGeminiSchemaNode(pv, defs, false, visited);
        if (cleaned) props[pk] = cleaned;
      }
      out.properties = props;
    } else if (key === "items") {
      const itemSchema = Array.isArray(val) ? val[0] : val;
      out.items = sanitizeGeminiSchemaNode(itemSchema, defs, false, visited) || {type: "string"};
    } else if (key === "enum" && Array.isArray(val)) {
      const nonNullVals = val.filter(v => v !== null && v !== undefined);
      if (val.some(v => v === null)) out.nullable = true;
      if (nonNullVals.length) {
        out.enum = [...new Set(nonNullVals.map(v => String(v)))];
        out.type = "string";
      }
    } else if (key === "required" && Array.isArray(val)) {
      out.required = val.filter(r => typeof r === "string");
    } else if (key === "format" && typeof val === "string") {
      out.format = val;
    } else if (["minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "minProperties", "maxProperties"].includes(key)) {
      const num = typeof val === "number" ? val : Number(val);
      if (Number.isFinite(num)) out[key] = num;
    } else if (key === "pattern" && typeof val === "string") {
      out.pattern = val;
    }
  }

  if (schema.nullable === true) out.nullable = true;

  // Infer missing type for Vertex / strict Gemini Schema validation
  if (!out.type) {
    if (out.properties) out.type = "object";
    else if (out.items) out.type = "array";
    else if (out.enum || out.pattern || out.minLength != null || out.maxLength != null) out.type = "string";
    else if (out.minimum != null || out.maximum != null) out.type = "number";
    else out.type = isRoot ? "object" : "string";
  }

  // Enforce type-specific Gemini Schema invariants
  if (out.type === "object") {
    if (!out.properties) out.properties = {};
    delete out.items;
    if (Array.isArray(out.required)) {
      const propKeys = new Set(Object.keys(out.properties));
      out.required = out.required.filter(r => propKeys.has(r));
      if (!out.required.length) delete out.required;
    }
  } else {
    delete out.properties;
    delete out.required;
    delete out.minProperties;
    delete out.maxProperties;
  }

  if (out.type === "array") {
    if (!out.items) out.items = {type: "string"};
  } else {
    delete out.items;
    delete out.minItems;
    delete out.maxItems;
  }

  if (out.enum && out.type !== "string") out.type = "string";
  if (out.format) {
    const allowed = GEMINI_ALLOWED_FORMATS[out.type];
    if (!allowed || !allowed.has(out.format)) delete out.format;
  }

  return out;
}

export function sanitizeGeminiSchema(schema) {
  if (!schema || typeof schema !== "object") return {type: "object", properties: {}};
  if (Array.isArray(schema)) return schema.map(s => sanitizeGeminiSchema(s));
  const defs = {
    ...(schema.definitions && typeof schema.definitions === "object" ? schema.definitions : {}),
    ...(schema.$defs && typeof schema.$defs === "object" ? schema.$defs : {}),
  };
  return sanitizeGeminiSchemaNode(schema, defs, true, new Set()) || {type: "object", properties: {}};
}

function buildCustomToolDescription(t) {
  let desc = String(t.description ?? "").trim();
  const fmt = t.format;
  if (fmt && typeof fmt === "object") {
    const syntax = fmt.syntax || fmt.type || "";
    const def = typeof fmt.definition === "string" ? fmt.definition.trim() : "";
    if (def && !desc.includes(def.slice(0, 40))) {
      desc = [desc, `Pass the raw ${syntax || "formatted"} payload in the "input" string field conforming to:\n${def.slice(0, 1500)}`].filter(Boolean).join("\n\n");
    }
  }
  return desc;
}

// 规范化 Responses 请求里的工具列表（展开 namespace、包装 custom 工具、忽略 OpenAI 内置非函数工具）
export function extractResponsesTools(rawTools) {
  const tools = [];
  const namespaceMap = new Map();
  const customSet = new Set();
  for (const t of rawTools ?? []) {
    if (!t || typeof t !== "object") continue;
    if (t.type === "function" && t.name) {
      tools.push({name: t.name, description: t.description ?? "", parameters: t.parameters ?? {type: "object", properties: {}}});
    } else if (t.type === "namespace" && t.name && Array.isArray(t.tools)) {
      for (const sub of t.tools) {
        if (!sub || typeof sub !== "object" || !sub.name) continue;
        const flat = `${t.name}__${sub.name}`;
        if (sub.type === "function") {
          namespaceMap.set(flat, {namespace: t.name, name: sub.name});
          tools.push({name: flat, description: sub.description ?? "", parameters: sub.parameters ?? {type: "object", properties: {}}});
        } else if (sub.type === "custom") {
          namespaceMap.set(flat, {namespace: t.name, name: sub.name});
          customSet.add(flat);
          tools.push({
            name: flat,
            description: buildCustomToolDescription(sub),
            parameters: {type: "object", properties: {input: {type: "string", description: "Tool input"}}, required: ["input"]},
          });
        }
      }
    } else if (t.type === "custom" && t.name) {
      customSet.add(t.name);
      tools.push({
        name: t.name,
        description: buildCustomToolDescription(t),
        parameters: {type: "object", properties: {input: {type: "string", description: "Tool input"}}, required: ["input"]},
      });
    }
  }
  return {tools, namespaceMap, customSet};
}

function encodeToolName(namespace, name) {
  return namespace ? `${namespace}__${name}` : name;
}

const VALID_EFFORTS = new Set(["none", "minimal", "low", "medium", "high", "xhigh", "max"]);

function effortFromBudget(budget) {
  const n = Number(budget);
  if (!Number.isFinite(n) || n <= 0) return "";
  if (n >= 24000) return "xhigh";
  if (n >= 16000) return "high";
  if (n >= 6000) return "medium";
  return "low";
}

function budgetFromEffort(effort) {
  switch (String(effort || "").toLowerCase()) {
    case "minimal": return 1024;
    case "low": return 2048;
    case "medium": return 8192;
    case "high": return 16384;
    case "xhigh": return 24576;
    case "max": case "ultra": return 32768;
    default: return 8192;
  }
}

function effortFromAnthropicBody(body) {
  if (body?.thinking?.type === "disabled") return "none";
  const cfgEffort = typeof body?.output_config?.effort === "string" ? body.output_config.effort.trim().toLowerCase() : "";
  if (cfgEffort && VALID_EFFORTS.has(cfgEffort)) return cfgEffort;
  if (body?.thinking?.type === "enabled" && body.thinking.budget_tokens) {
    return effortFromBudget(body.thinking.budget_tokens);
  }
  if (body?.thinking?.type === "adaptive") return "medium";
  return "";
}

function effortToGeminiThinkingConfig(effort, model = "", explicitBudget = null) {
  const e = String(effort || "").trim().toLowerCase();
  if (e === "none") return {thinkingBudget: 0, includeThoughts: false};
  if (explicitBudget != null && Number.isFinite(Number(explicitBudget))) {
    const b = Number(explicitBudget);
    return b === 0 ? {thinkingBudget: 0, includeThoughts: false} : {thinkingBudget: b, includeThoughts: true};
  }
  if (!e) return null;
  if (/gemini-2[.]5/i.test(String(model || ""))) {
    const map = {minimal: 512, low: 1024, medium: 8192, high: 24576, xhigh: 32768, max: -1, ultra: -1};
    if (Object.prototype.hasOwnProperty.call(map, e)) {
      return {thinkingBudget: map[e], includeThoughts: true};
    }
  }
  const lvl = e === "ultra" ? "max" : e;
  return {thinkingLevel: lvl, includeThoughts: true};
}

/** 修复 OpenAI Chat 消息列表：补齐缺失 tool_call_id、处理孤立/遗漏/重复 tool 结果，并把夹在 tool_calls 与 tool 之间的系统消息后置。 */
export function repairChatMessages(messages) {
  const out = [];
  let pendingIds = [];
  let answered = new Set();
  let heldSystem = [];
  let synthSeq = 0;

  const flushPending = () => {
    for (const id of pendingIds) {
      if (!answered.has(id)) {
        out.push({role: "tool", tool_call_id: id, content: "[Tool execution interrupted or omitted]"});
      }
    }
    pendingIds = [];
    answered = new Set();
    if (heldSystem.length) {
      out.push(...heldSystem);
      heldSystem = [];
    }
  };

  for (const msg of messages || []) {
    if (!msg || typeof msg !== "object") continue;
    if ((msg.role === "system" || msg.role === "developer") && pendingIds.length > 0) {
      heldSystem.push(msg);
      continue;
    }
    if (msg.role === "tool") {
      const id = typeof msg.tool_call_id === "string" && msg.tool_call_id.trim()
        ? msg.tool_call_id.trim()
        : (pendingIds.find(pid => !answered.has(pid)) || "");
      if (!id || !pendingIds.includes(id)) {
        const text = typeof msg.content === "string" ? msg.content : textOfContent(msg.content);
        if (text) out.push({role: "user", content: `[Previous tool result]: ${text}`});
        continue;
      }
      if (answered.has(id)) continue;
      answered.add(id);
      out.push({...msg, tool_call_id: id, content: typeof msg.content === "string" ? msg.content : textOfContent(msg.content)});
      if (answered.size === pendingIds.length) {
        pendingIds = [];
        answered = new Set();
        if (heldSystem.length) { out.push(...heldSystem); heldSystem = []; }
      }
      continue;
    }
    flushPending();
    if (msg.role === "assistant" && Array.isArray(msg.tool_calls) && msg.tool_calls.length > 0) {
      const normalizedCalls = msg.tool_calls.map(tc => {
        const cid = (typeof tc.id === "string" && tc.id.trim()) ? tc.id.trim() : `call_chat_${++synthSeq}`;
        return {...tc, id: cid};
      });
      pendingIds = normalizedCalls.map(tc => tc.id);
      answered = new Set();
      out.push({...msg, tool_calls: normalizedCalls});
    } else {
      out.push(msg);
    }
  }
  flushPending();
  return out;
}

/** 严格修复 Anthropic Messages 历史：首条为 user、交替角色、无空文本块、assistant 文本在 tool_use 之前、tool_use 与 tool_result 严密配对且 ID 合法。 */
export function repairAnthropicMessages(rawMessages, {stripUnsignedThinking = false} = {}) {
  const idMap = new Map();
  let seq = 0;
  const mapId = (rawId) => {
    const key = typeof rawId === "string" ? rawId.trim() : "";
    if (!key) return `toolu_norm_${++seq}`;
    if (!idMap.has(key)) idMap.set(key, sanitizeCallId(key, "toolu_", ++seq, 64));
    return idMap.get(key);
  };

  // 1. 归一化每个消息为块数组并合并连续同角色消息（暂存系统角色跳过）
  const merged = [];
  for (const m of rawMessages || []) {
    if (!m || typeof m !== "object") continue;
    const role = m.role === "assistant" ? "assistant" : "user";
    let blocks = typeof m.content === "string"
      ? (m.content ? [{type: "text", text: m.content}] : [])
      : (Array.isArray(m.content) ? m.content.filter(b => b && typeof b === "object") : []);
    blocks = blocks.filter(b => {
      if (b.type === "text" && (!b.text || typeof b.text !== "string")) return false;
      if (stripUnsignedThinking && b.type === "thinking" && (!b.signature || typeof b.signature !== "string" || !b.signature.trim())) return false;
      return true;
    }).map(b => {
      if (b.type === "tool_use") return {...b, id: mapId(b.id), input: (b.input && typeof b.input === "object" && !Array.isArray(b.input)) ? b.input : {}};
      if (b.type === "tool_result") return {...b, tool_use_id: mapId(b.tool_use_id)};
      return b;
    });
    if (!blocks.length) continue;
    const prev = merged[merged.length - 1];
    if (prev && prev.role === role) prev.content.push(...blocks);
    else merged.push({role, content: blocks});
  }

  // 2. 严格配对 tool_use <-> tool_result，并保证 assistant 的 text 在 tool_use 之前、user 的 tool_result 在其他内容之前
  const paired = [];
  let pending = [];
  let answered = new Set();

  const makeSyntheticResults = () => pending
    .filter(id => !answered.has(id))
    .map(id => ({type: "tool_result", tool_use_id: id, is_error: true, content: "[Tool execution interrupted or omitted]"}));

  for (const msg of merged) {
    if (msg.role === "assistant") {
      const missing = makeSyntheticResults();
      if (missing.length) paired.push({role: "user", content: missing});
      pending = [];
      answered = new Set();
      // DeepSeek/Anthropic 要求 assistant 内普通文本位于 tool_use 之前
      const head = [];
      const calls = [];
      let sawCall = false;
      for (const b of msg.content) {
        if (b.type === "tool_use") {
          sawCall = true;
          if (!pending.includes(b.id)) pending.push(b.id);
          calls.push(b);
        } else if (!sawCall) {
          head.push(b);
        } else if (b.type === "thinking" || b.type === "redacted_thinking") {
          calls.push(b);
        } else {
          head.push(b);
        }
      }
      const ordered = [...head, ...calls];
      if (ordered.length) paired.push({role: "assistant", content: ordered});
      continue;
    }

    // user message
    const keptResults = [];
    const restBlocks = [];
    for (const b of msg.content) {
      if (b.type !== "tool_result") {
        restBlocks.push(b);
        continue;
      }
      if (!pending.includes(b.tool_use_id)) {
        const fallbackText = typeof b.content === "string" ? b.content : textOfContent(b.content);
        if (fallbackText) restBlocks.push({type: "text", text: `[Previous tool result]: ${fallbackText}`});
        continue;
      }
      if (answered.has(b.tool_use_id)) continue;
      answered.add(b.tool_use_id);
      keptResults.push(b);
    }
    const missing = makeSyntheticResults();
    pending = [];
    answered = new Set();
    const finalBlocks = [...keptResults, ...missing, ...restBlocks];
    if (finalBlocks.length) paired.push({role: "user", content: finalBlocks});
  }
  const trailingMissing = makeSyntheticResults();
  if (trailingMissing.length) paired.push({role: "user", content: trailingMissing});

  // 3. 再次合并同角色（以防插入合成 user 消息后出现连续 user）并确保首条是 user
  const out = [];
  for (const m of paired) {
    const prev = out[out.length - 1];
    if (prev && prev.role === m.role) prev.content.push(...m.content);
    else out.push({role: m.role, content: [...m.content]});
  }
  if (!out.length) out.push({role: "user", content: [{type: "text", text: "Continue"}]});
  else if (out[0].role !== "user") out.unshift({role: "user", content: [{type: "text", text: "Continue"}]});
  return out;
}

/** 原生 Anthropic 直通前防护：仅在检测到未签名 thinking 块或工具调用配对异常时进行最小化修复，健康请求原样返回不破坏 Prompt Cache。 */
export function repairNativeAnthropicBody(body, {stripUnsignedThinking = false} = {}) {
  if (!body || typeof body !== "object" || !Array.isArray(body.messages) || !body.messages.length) return body;
  let needsRepair = false;
  let pending = [];
  let answered = new Set();
  for (const m of body.messages) {
    if (!m || typeof m !== "object") { needsRepair = true; break; }
    if (m.role === "system" || m.role === "developer") {
      if (pending.length > 0) { needsRepair = true; break; }
      continue;
    }
    const blocks = Array.isArray(m.content) ? m.content : null;
    if (m.role === "assistant") {
      if (answered.size !== pending.length) { needsRepair = true; break; }
      pending = [];
      answered = new Set();
      if (blocks) {
        let sawCall = false;
        for (const b of blocks) {
          if (stripUnsignedThinking && b?.type === "thinking" && (!b.signature || typeof b.signature !== "string" || !b.signature.trim())) {
            needsRepair = true;
            break;
          }
          if (b?.type === "tool_use") {
            sawCall = true;
            if (b.id && !pending.includes(b.id)) pending.push(b.id);
          } else if (sawCall && b?.type !== "thinking" && b?.type !== "redacted_thinking") {
            needsRepair = true;
            break;
          }
        }
      }
      if (needsRepair) break;
    } else {
      if (blocks) {
        let sawOther = false;
        for (const b of blocks) {
          if (b?.type === "tool_result") {
            if (sawOther || !pending.includes(b.tool_use_id) || answered.has(b.tool_use_id)) {
              needsRepair = true;
              break;
            }
            answered.add(b.tool_use_id);
          } else {
            sawOther = true;
          }
        }
      }
      if (needsRepair || answered.size !== pending.length) { needsRepair = true; break; }
      pending = [];
      answered = new Set();
    }
  }
  if (!needsRepair && answered.size !== pending.length) needsRepair = true;
  if (!needsRepair) return body;
  return {...body, messages: repairAnthropicMessages(body.messages, {stripUnsignedThinking})};
}

/** 修复 Gemini contents：确保 role/parts 合法、拆分 model 内的 functionResponse（修复 agy 原生 quirk）、补全 Gemini 3/4 thoughtSignature 并避免以无调用 model 轮次结尾。 */
export function repairGeminiContents(rawContents, {providerId = "", skipThoughtSignatures = false, ensureSignatures = true} = {}) {
  const out = [];
  const push = (role, parts) => {
    const clean = parts.filter(p => p && typeof p === "object" && Object.keys(p).length > 0);
    if (!clean.length) return;
    const prev = out[out.length - 1];
    const hasResp = clean.some(p => p.functionResponse || p.function_response);
    const prevHasResp = prev?.parts?.some(p => p.functionResponse || p.function_response);
    // Vertex AI 要求 functionResponse 与普通用户文本分成独立轮次
    if (prev && prev.role === role && hasResp === prevHasResp) prev.parts.push(...clean);
    else out.push({role, parts: [...clean]});
  };

  for (const content of rawContents || []) {
    if (!content || !Array.isArray(content.parts) || !content.parts.length) continue;
    const role = content.role === "model" ? "model" : "user";
    if (role === "model") {
      const before = [];
      const responses = [];
      const after = [];
      for (const p of content.parts) {
        if (p?.functionResponse || p?.function_response) responses.push(p);
        else if (responses.length === 0) before.push(p);
        else after.push(p);
      }
      if (responses.length) {
        push("model", before);
        push("user", responses);
        push("user", after);
        continue;
      }
      push("model", content.parts);
    } else {
      const responses = [];
      const others = [];
      for (const p of content.parts) {
        if (p?.functionResponse || p?.function_response) responses.push(p);
        else others.push(p);
      }
      if (responses.length && others.length) {
        push("user", responses);
        push("user", others);
      } else {
        push("user", content.parts);
      }
    }
  }

  if (ensureSignatures) {
    // 保证每轮 model 的 functionCall 与紧随其后的 user functionResponse 一一配对，消除 Gemini 400
    const paired = [];
    let pendingCalls = [];
    for (const c of out) {
      if (c.role === "model") {
        if (pendingCalls.length) {
          paired.push({
            role: "user",
            parts: pendingCalls.map(fc => ({
              functionResponse: {
                ...(fc.id ? {id: fc.id} : {}),
                name: fc.name || "tool",
                response: {error: "Tool execution was interrupted"},
              },
            })),
          });
          pendingCalls = [];
        }
        const fcs = c.parts.map(p => p?.functionCall || p?.function_call).filter(Boolean);
        pendingCalls = fcs;
        paired.push(c);
      } else {
        const resps = c.parts.filter(p => p?.functionResponse || p?.function_response);
        const others = c.parts.filter(p => !(p?.functionResponse || p?.function_response));
        if (pendingCalls.length) {
          const matchedResps = [];
          const remaining = [...pendingCalls];
          const orphanResps = [];
          for (const rp of resps) {
            const fr = rp.functionResponse || rp.function_response;
            let idx = fr.id ? remaining.findIndex(fc => fc.id === fr.id) : -1;
            if (idx < 0 && fr.name) idx = remaining.findIndex(fc => fc.name === fr.name);
            if (idx < 0 && remaining.length > 0 && resps.length === pendingCalls.length) idx = 0;
            if (idx >= 0) {
              remaining.splice(idx, 1);
              matchedResps.push(rp);
            } else {
              orphanResps.push(rp);
            }
          }
          for (const missing of remaining) {
            matchedResps.push({
              functionResponse: {
                ...(missing.id ? {id: missing.id} : {}),
                name: missing.name || "tool",
                response: {error: "Tool execution was interrupted"},
              },
            });
          }
          if (matchedResps.length) paired.push({role: "user", parts: matchedResps});
          pendingCalls = [];
          const extraParts = [
            ...orphanResps.map(rp => {
              const fr = rp.functionResponse || rp.function_response;
              return {text: `[Tool result (${fr.name || "tool"})]: ${JSON.stringify(fr.response ?? {})}`};
            }),
            ...others,
          ];
          if (extraParts.length) paired.push({role: "user", parts: extraParts});
        } else if (resps.length) {
          const converted = [
            ...resps.map(rp => {
              const fr = rp.functionResponse || rp.function_response;
              return {text: `[Tool result (${fr.name || "tool"})]: ${JSON.stringify(fr.response ?? {})}`};
            }),
            ...others,
          ];
          if (converted.length) paired.push({role: "user", parts: converted});
        } else {
          paired.push(c);
        }
      }
    }
    if (pendingCalls.length) {
      paired.push({
        role: "user",
        parts: pendingCalls.map(fc => ({
          functionResponse: {
            ...(fc.id ? {id: fc.id} : {}),
            name: fc.name || "tool",
            response: {error: "Tool execution was interrupted"},
          },
        })),
      });
    }
    out.length = 0;
    out.push(...paired);

    for (const c of out) {
      if (c.role !== "model") continue;
      let signedFirst = false;
      for (let i = 0; i < c.parts.length; i++) {
        const p = c.parts[i];
        const fc = p?.functionCall || p?.function_call;
        if (!fc) continue;
        if (p.thoughtSignature) { signedFirst = true; continue; }
        const stored = !skipThoughtSignatures && fc.id ? lookupGeminiThoughtSignature(fc.id, providerId) : null;
        if (stored) {
          c.parts[i] = {...p, thoughtSignature: stored};
          signedFirst = true;
        } else if (!signedFirst) {
          c.parts[i] = {...p, thoughtSignature: GEMINI_SKIP_THOUGHT_SIG};
          signedFirst = true;
        }
      }
    }
  }

  if (!out.length) {
    out.push({role: "user", parts: [{text: "Continue"}]});
  } else {
    const last = out[out.length - 1];
    const lastHasCall = last.role === "model" && last.parts.some(p => p.functionCall || p.function_call);
    if (last.role === "model" && !lastHasCall) {
      out.push({role: "user", parts: [{text: "Continue."}]});
    }
  }
  return out;
}

/** 原生 Gemini 直通前防护：仅在检测到 agy 把 functionResponse 放进 role:"model" 时拆为标准 user 轮次，避免 Vertex/中转 400。 */
export function normalizeNativeGeminiBody(body) {
  if (!body || typeof body !== "object" || !Array.isArray(body.contents)) return body;
  const hasModelFnResp = body.contents.some(c =>
    c?.role === "model" && Array.isArray(c.parts) && c.parts.some(p => p?.functionResponse || p?.function_response),
  );
  if (!hasModelFnResp) return body;
  return {...body, contents: repairGeminiContents(body.contents, {ensureSignatures: false})};
}

/** 修复跨协议转入 OpenAI Responses 的 input：统一 call_id 格式、补齐缺失的 function_call_output、降级孤立 output，防止 400。 */
export function repairResponsesInput(rawInput) {
  const items = Array.isArray(rawInput) ? rawInput : [];
  const idMap = new Map();
  let seq = 0;
  const normId = (raw) => {
    const key = String(raw || "");
    if (key && idMap.has(key)) return idMap.get(key);
    const clean = sanitizeCallId(key, "call_", ++seq, 64);
    if (key) idMap.set(key, clean);
    return clean;
  };
  const out = [];
  const pendingCalls = new Set();
  const seenOutputs = new Set();
  const flushMissing = () => {
    for (const cid of pendingCalls) {
      if (!seenOutputs.has(cid)) {
        out.push({type: "function_call_output", call_id: cid, output: "(Tool execution was interrupted)"});
        seenOutputs.add(cid);
      }
    }
    pendingCalls.clear();
  };
  for (const item of items) {
    if (!item || typeof item !== "object") continue;
    if (item.type === "function_call") {
      const cid = normId(item.call_id);
      pendingCalls.add(cid);
      out.push({...item, call_id: cid});
    } else if (item.type === "function_call_output") {
      const cid = normId(item.call_id);
      if (pendingCalls.has(cid) && !seenOutputs.has(cid)) {
        seenOutputs.add(cid);
        pendingCalls.delete(cid);
        out.push({...item, call_id: cid});
      } else {
        const text = typeof item.output === "string" ? item.output : textOfContent(item.output);
        out.push({type: "message", role: "user", content: [{type: "input_text", text: `[Tool result]: ${text || "(empty)"}`}]});
      }
    } else {
      if (item.type === "message" && item.role !== "assistant" && pendingCalls.size) flushMissing();
      out.push(item);
    }
  }
  if (pendingCalls.size) flushMissing();
  if (!out.length) out.push({type: "message", role: "user", content: [{type: "input_text", text: "Continue"}]});
  return out;
}

function registerWireAliases(tools, nameTable, namespaceMap, customSet) {
  for (const t of tools) {
    const wire = nameTable.encode(t.name);
    if (wire !== t.name) {
      const origNs = namespaceMap.get(t.name);
      namespaceMap.set(wire, origNs || {namespace: null, name: t.name});
      if (customSet.has(t.name)) customSet.add(wire);
    }
  }
}

export function responsesToChatRequest(body, opts = {}) {
  const {tools, namespaceMap, customSet} = extractResponsesTools(body.tools);
  const nameTable = createToolNameTable(tools, {maxLen: 64, allowDot: false});
  registerWireAliases(tools, nameTable, namespaceMap, customSet);
  const providerId = opts?.providerId || "";
  const messages = [];
  if (typeof body.instructions === "string" && body.instructions.trim()) {
    messages.push({role: "system", content: body.instructions});
  }
  let pendingAssistant = null;
  let pendingToolMedia = [];
  let syntheticCallSeq = 0;
  const flushToolMedia = () => {
    if (!pendingToolMedia.length) return;
    messages.push({role: "user", content: [{type: "text", text: "Attached media from the preceding tool result(s):"}, ...pendingToolMedia]});
    pendingToolMedia = [];
  };
  const flushAssistant = () => { if (pendingAssistant) { messages.push(pendingAssistant); pendingAssistant = null; } };
  const input = typeof body.input === "string"
    ? [{type: "message", role: "user", content: [{type: "input_text", text: body.input}]}]
    : (Array.isArray(body.input) ? body.input : []);
  for (const item of input) {
    if (!item || typeof item !== "object") continue;
    if (item.type === "message" || (!item.type && item.role)) {
      const role = item.role === "developer" ? "system" : (item.role ?? "user");
      if (role !== "assistant") { flushAssistant(); flushToolMedia(); }
      else flushToolMedia();
      const parts = Array.isArray(item.content) ? item.content : [{type: "input_text", text: String(item.content ?? "")}];
      const hasMedia = parts.some(p => p?.type === "input_image" || p?.type === "image_url" || p?.type === "input_file");
      const content = hasMedia
        ? parts.map(chatInputPart)
        : parts.map((p) => (p?.type === "refusal" ? (p.refusal ?? p.text ?? "") : (p?.text ?? ""))).join("\n");
      if (role === "assistant") {
        if (pendingAssistant) {
          if (typeof pendingAssistant.content === "string" && typeof content === "string") {
            pendingAssistant.content = [pendingAssistant.content, content].filter(Boolean).join("\n");
          } else if (content) {
            pendingAssistant.content = content;
          }
        } else {
          pendingAssistant = {role: "assistant", content};
        }
      } else {
        messages.push({role, content});
      }
    } else if (item.type === "reasoning") {
      flushToolMedia();
      const thought = textOfContent(item.summary) || textOfContent(item.content);
      if (thought) {
        if (!pendingAssistant) pendingAssistant = {role: "assistant", content: null};
        pendingAssistant.reasoning_content = [pendingAssistant.reasoning_content, thought].filter(Boolean).join("\n");
      }
    } else if (item.type === "compaction" || item.type === "compaction_summary") {
      flushAssistant();
      flushToolMedia();
      const summary = typeof item.summary === "string" ? item.summary : (typeof item.content === "string" ? item.content : textOfContent(item.summary || item.content));
      if (summary) messages.push({role: "assistant", content: summary});
    } else if (item.type === "function_call" || item.type === "custom_tool_call" || item.type === "local_shell_call") {
      flushToolMedia();
      if (!pendingAssistant) pendingAssistant = {role: "assistant", content: null};
      if (!pendingAssistant.tool_calls) pendingAssistant.tool_calls = [];
      const rawName = item.type === "local_shell_call" ? "local_shell" : encodeToolName(item.namespace, item.name);
      const args = item.type === "custom_tool_call"
        ? JSON.stringify({input: item.input ?? ""})
        : item.type === "local_shell_call"
          ? JSON.stringify(item.action ?? {})
          : (item.arguments ?? "{}");
      const cid = item.call_id ?? item.id ?? ("call_rc_" + (++syntheticCallSeq));
      const storedSig = providerId ? lookupGeminiThoughtSignature(cid, providerId) : null;
      const tcEntry = {
        id: cid,
        type: "function",
        function: {name: nameTable.encode(rawName), arguments: args},
      };
      if (storedSig && storedSig !== GEMINI_SKIP_THOUGHT_SIG && storedSig !== GEMINI_SKIP_THOUGHT_SIG_B64) {
        tcEntry.extra_content = {google: {thought_signature: storedSig}};
      }
      pendingAssistant.tool_calls.push(tcEntry);
    } else if (item.type === "function_call_output" || item.type === "custom_tool_call_output" || item.type === "local_shell_call_output") {
      flushAssistant();
      const {text, media} = chatToolOutputParts(item.output);
      messages.push({role: "tool", tool_call_id: item.call_id, content: text});
      if (media.length) pendingToolMedia.push(...media);
    }
  }
  flushAssistant();
  flushToolMedia();
  const repaired = repairChatMessages(messages);
  const isReasoningModel = /^(?:o[1-9]|gpt-5)/i.test(String(body.model || ""));
  const req = {model: body.model, messages: repaired, stream: true, stream_options: {include_usage: true}};
  if (tools.length) {
    req.tools = tools.map((t) => ({type: "function", function: {name: nameTable.encode(t.name), description: t.description, parameters: t.parameters}}));
    if (typeof body.tool_choice === "string") req.tool_choice = body.tool_choice;
    else if (body.tool_choice?.type === "function" && body.tool_choice.name) {
      req.tool_choice = {type: "function", function: {name: nameTable.encode(encodeToolName(body.tool_choice.namespace, body.tool_choice.name))}};
    }
    if (body.parallel_tool_calls != null) req.parallel_tool_calls = body.parallel_tool_calls;
  }
  if (body.max_output_tokens) {
    if (isReasoningModel) req.max_completion_tokens = body.max_output_tokens;
    else req.max_tokens = body.max_output_tokens;
  }
  if (body.temperature != null && !isReasoningModel) req.temperature = body.temperature;
  if (body.top_p != null && !isReasoningModel) req.top_p = body.top_p;
  if (body.stop != null) req.stop = body.stop;
  if (typeof body.reasoning?.effort === "string" && body.reasoning.effort.trim()) req.reasoning_effort = body.reasoning.effort.trim();
  if (typeof body.service_tier === "string" && body.service_tier.trim()) req.service_tier = body.service_tier.trim();
  if (body.text?.format) req.response_format = body.text.format.type === "json_schema"
    ? {type: "json_schema", json_schema: {name: body.text.format.name || "response", schema: body.text.format.schema, strict: body.text.format.strict}}
    : body.text.format;
  return {req, namespaceMap, customSet};
}

export function responsesToAnthropicRequest(body, opts = {}) {
  const {tools, namespaceMap, customSet} = extractResponsesTools(body.tools);
  const nameTable = createToolNameTable(tools, {maxLen: 128, allowDot: false});
  registerWireAliases(tools, nameTable, namespaceMap, customSet);
  const providerId = opts?.providerId || "";
  const isGeminiBridgeModel = /gemini/i.test(String(body.model || ""));
  const systemParts = [];
  if (typeof body.instructions === "string" && body.instructions.trim()) systemParts.push(body.instructions);
  const messages = [];
  let syntheticCallSeq = 0;
  const pushMsg = (role, blocks) => {
    if (!blocks.length) return;
    const prev = messages[messages.length - 1];
    if (prev && prev.role === role) prev.content.push(...blocks);
    else messages.push({role, content: [...blocks]});
  };
  const prependThinkingBlocksToLastAssistant = (newBlocks) => {
    if (!newBlocks?.length) return;
    const prev = messages[messages.length - 1];
    if (!prev || prev.role !== "assistant") {
      messages.push({role: "assistant", content: [...newBlocks]});
      return;
    }
    const existingSigs = new Set(prev.content.map(b => b?.type === "thinking" ? `t:${b.signature || ""}` : b?.type === "redacted_thinking" ? `r:${b.data || ""}` : "").filter(Boolean));
    const toAdd = newBlocks.filter(b => {
      const k = b?.type === "thinking" ? `t:${b.signature || ""}` : b?.type === "redacted_thinking" ? `r:${b.data || ""}` : "";
      if (!k || existingSigs.has(k)) return false;
      existingSigs.add(k);
      return true;
    });
    if (toAdd.length) {
      let insertAt = 0;
      while (insertAt < prev.content.length && (prev.content[insertAt]?.type === "thinking" || prev.content[insertAt]?.type === "redacted_thinking")) insertAt++;
      prev.content.splice(insertAt, 0, ...toAdd);
    }
  };
  const input = typeof body.input === "string"
    ? [{type: "message", role: "user", content: [{type: "input_text", text: body.input}]}]
    : (Array.isArray(body.input) ? body.input : []);
  for (const item of input) {
    if (!item || typeof item !== "object") continue;
    if (item.type === "message" || (!item.type && item.role)) {
      if (item.role === "system" || item.role === "developer") {
        const text = textOfContent(item.content);
        if (text) systemParts.push(text);
        continue;
      }
      const role = item.role === "assistant" ? "assistant" : "user";
      const parts = Array.isArray(item.content) ? item.content : [{type: "input_text", text: String(item.content ?? "")}];
      const blocks = parts.map(anthropicPartFromInput).filter(p => p.type !== "text" || p.text);
      pushMsg(role, blocks);
    } else if (item.type === "compaction" || item.type === "compaction_summary") {
      const summary = typeof item.summary === "string" ? item.summary : (typeof item.content === "string" ? item.content : textOfContent(item.summary || item.content));
      if (summary) pushMsg("assistant", [{type: "text", text: summary}]);
    } else if (item.type === "function_call" || item.type === "custom_tool_call" || item.type === "local_shell_call") {
      let parsedInput = {};
      if (item.type === "custom_tool_call") parsedInput = {input: item.input ?? ""};
      else if (item.type === "local_shell_call") parsedInput = (item.action && typeof item.action === "object") ? item.action : {};
      else {
        try {
          const p = JSON.parse(item.arguments || "{}");
          parsedInput = (p && typeof p === "object" && !Array.isArray(p)) ? p : {value: p};
        } catch { parsedInput = {}; }
      }
      const rawName = item.type === "local_shell_call" ? "local_shell" : encodeToolName(item.namespace, item.name);
      const wireName = nameTable.encode(rawName);
      const cid = item.call_id ?? item.id ?? ("toolu_ra_" + (++syntheticCallSeq));
      const fp = toolCallFingerprint(wireName, parsedInput);
      const storedThinking = lookupAnthropicThinking(cid, providerId, fp);
      if (storedThinking?.blocks?.length) {
        prependThinkingBlocksToLastAssistant(storedThinking.blocks);
      } else if (isGeminiBridgeModel) {
        // 兼容 Gemini-in-Anthropic 桥接中转（如 gemini-4-neon-cc-format / anthropic-genai-bridge）：
        // 历史轮次若因重启无缓存签名，优先复用 agy 携带的真实签名，否则回退官方跳过校验标记
        const existingPrev = messages[messages.length - 1];
        const hasSignedThinking = existingPrev?.role === "assistant" && existingPrev.content.some(b => (b?.type === "thinking" && b.signature) || b?.type === "redacted_thinking");
        if (!hasSignedThinking) {
          const gemSig = lookupGeminiThoughtSignature(cid, providerId);
          const sigToUse = (gemSig && gemSig !== GEMINI_SKIP_THOUGHT_SIG_B64) ? gemSig : GEMINI_SKIP_THOUGHT_SIG;
          prependThinkingBlocksToLastAssistant([{type: "thinking", thinking: ".", signature: sigToUse}]);
        }
      }
      pushMsg("assistant", [{
        type: "tool_use",
        id: cid,
        name: wireName,
        input: parsedInput,
      }]);
    } else if (item.type === "function_call_output" || item.type === "custom_tool_call_output" || item.type === "local_shell_call_output") {
      const content = Array.isArray(item.output)
        ? item.output.map(anthropicPartFromInput).filter(b => b.type !== "text" || b.text)
        : textOfContent(item.output);
      pushMsg("user", [{type: "tool_result", tool_use_id: item.call_id, content: content || ""}]);
    }
  }
  const repaired = repairAnthropicMessages(messages);
  // 为跨协议转入 Anthropic Messages 的请求注入 Prompt Caching 断点（最多 3 个 <= Anthropic 上限 4 个），
  // 使 Codex / Antigravity 通过 Claude 上游时能命中 90% 前缀缓存。
  if (repaired.length >= 2) {
    const prevBlocks = repaired[repaired.length - 2]?.content;
    if (Array.isArray(prevBlocks)) {
      for (let i = prevBlocks.length - 1; i >= 0; i--) {
        const b = prevBlocks[i];
        if (b && ["text", "tool_use", "tool_result", "image", "document"].includes(b.type) && (b.type !== "text" || Boolean(b.text))) {
          prevBlocks[i] = {...b, cache_control: {type: "ephemeral"}};
          break;
        }
      }
    }
  }
  if (body.text?.format?.type === "json_object") {
    systemParts.push("Respond with valid JSON only.");
  }
  const req = {model: body.model, max_tokens: body.max_output_tokens ?? 8192, messages: repaired, stream: true};
  if (systemParts.length) req.system = [{type: "text", text: systemParts.join("\n\n"), cache_control: {type: "ephemeral"}}];
  if (tools.length) {
    req.tools = tools.map((t, idx) => ({
      name: nameTable.encode(t.name),
      description: t.description,
      input_schema: t.parameters,
      ...(idx === tools.length - 1 ? {cache_control: {type: "ephemeral"}} : {}),
    }));
  }
  if (body.tool_choice === "required") req.tool_choice = {type: "any"};
  else if (body.tool_choice === "none" || body.tool_choice === "auto") req.tool_choice = {type: body.tool_choice};
  else if (body.tool_choice?.type === "function") req.tool_choice = {type: "tool", name: nameTable.encode(encodeToolName(body.tool_choice.namespace, body.tool_choice.name))};
  if (body.parallel_tool_calls === false && tools.length && req.tool_choice?.type !== "none") {
    req.tool_choice = {...(req.tool_choice || {type: "auto"}), disable_parallel_tool_use: true};
  }
  if (body.stop != null) req.stop_sequences = Array.isArray(body.stop) ? body.stop : [body.stop];
  if (body.text?.format?.type === "json_schema") req.output_config = {format: {type: "json_schema", schema: body.text.format.schema}};

  let thinkingEnabled = false;
  if (body.reasoning?.effort) {
    const rawEff = String(body.reasoning.effort).trim();
    const eff = rawEff.toLowerCase();
    if (eff === "none") {
      req.thinking = {type: "disabled"};
    } else if (VALID_EFFORTS.has(eff)) {
      const budget = budgetFromEffort(eff);
      if (req.max_tokens <= budget) req.max_tokens = Math.min(64000, budget + 4096);
      req.thinking = {type: "enabled", budget_tokens: Math.min(budget, Math.max(1024, req.max_tokens - 1024))};
      thinkingEnabled = true;
    } else if (rawEff) {
      req.thinking = {type: "adaptive"};
      req.output_config = {...(req.output_config || {}), effort: rawEff};
      thinkingEnabled = true;
    }
  }
  if (!thinkingEnabled) {
    if (body.temperature != null) req.temperature = Math.max(0, Math.min(1, Number(body.temperature)));
    if (body.top_p != null && req.temperature == null) req.top_p = body.top_p;
  }
  return {req, namespaceMap, customSet};
}

export function responsesToGeminiRequest(body, opts = {}) {
  const {tools, namespaceMap, customSet} = extractResponsesTools(body.tools);
  const nameTable = createToolNameTable(tools, {maxLen: 64, allowDot: true});
  registerWireAliases(tools, nameTable, namespaceMap, customSet);
  const systemParts = [];
  if (typeof body.instructions === "string" && body.instructions.trim()) systemParts.push(body.instructions);
  const contents = [];
  const callNames = new Map();
  let syntheticCallSeq = 0;
  const pushContent = (role, parts) => {
    if (!parts.length) return;
    const prev = contents[contents.length - 1];
    if (prev && prev.role === role) prev.parts.push(...parts);
    else contents.push({role, parts: [...parts]});
  };
  const input = typeof body.input === "string"
    ? [{type: "message", role: "user", content: [{type: "input_text", text: body.input}]}]
    : (Array.isArray(body.input) ? body.input : []);
  for (const item of input) {
    if (!item || typeof item !== "object") continue;
    if (item.type === "message" || (!item.type && item.role)) {
      if (item.role === "system" || item.role === "developer") {
        const text = textOfContent(item.content);
        if (text) systemParts.push(text);
        continue;
      }
      const role = item.role === "assistant" ? "model" : "user";
      const raw = Array.isArray(item.content) ? item.content : [{type: "input_text", text: String(item.content ?? "")}];
      const parts = raw.map(geminiPartFromInput).filter(p => !Object.hasOwn(p, "text") || p.text !== "");
      pushContent(role, parts);
    } else if (item.type === "compaction" || item.type === "compaction_summary") {
      const summary = typeof item.summary === "string" ? item.summary : (typeof item.content === "string" ? item.content : textOfContent(item.summary || item.content));
      if (summary) pushContent("model", [{text: summary}]);
    } else if (item.type === "function_call" || item.type === "custom_tool_call" || item.type === "local_shell_call") {
      const rawName = item.type === "local_shell_call" ? "local_shell" : encodeToolName(item.namespace, item.name);
      const wireName = nameTable.encode(rawName);
      const cid = item.call_id || item.id || ("call_rg_" + (++syntheticCallSeq));
      callNames.set(cid, wireName);
      let args = {};
      if (item.type === "custom_tool_call") args = {input: item.input ?? ""};
      else if (item.type === "local_shell_call") args = (item.action && typeof item.action === "object") ? item.action : {};
      else {
        try {
          const p = JSON.parse(item.arguments || "{}");
          args = (p && typeof p === "object" && !Array.isArray(p)) ? p : {value: p};
        } catch { args = {}; }
      }
      pushContent("model", [{functionCall: {id: cid, name: wireName, args}}]);
    } else if (item.type === "function_call_output" || item.type === "custom_tool_call_output" || item.type === "local_shell_call_output") {
      const name = callNames.get(item.call_id) ?? "tool";
      pushContent("user", [geminiToolResponse(name, item.output, false, item.call_id || "")]);
    }
  }
  const repairedContents = repairGeminiContents(contents, {
    providerId: opts?.providerId || "",
    skipThoughtSignatures: Boolean(opts?.skipThoughtSignatures),
    ensureSignatures: true,
  });
  const req = {contents: repairedContents};
  if (systemParts.length) req.systemInstruction = {parts: [{text: systemParts.join("\n\n")}]};
  if (tools.length) {
    req.tools = [{functionDeclarations: tools.map((t) => ({name: nameTable.encode(t.name), description: t.description, parameters: sanitizeGeminiSchema(t.parameters)}))}];
  }
  const gen = {};
  if (body.max_output_tokens) gen.maxOutputTokens = body.max_output_tokens;
  if (body.temperature != null) gen.temperature = body.temperature;
  if (body.top_p != null) gen.topP = body.top_p;
  if (body.stop != null) gen.stopSequences = Array.isArray(body.stop) ? body.stop : [body.stop];
  if (body.text?.format && body.text.format.type !== "text") {
    gen.responseMimeType = "application/json";
    if (body.text.format.schema) gen.responseSchema = sanitizeGeminiSchema(body.text.format.schema);
  }
  if (body.reasoning?.effort) {
    const tc = effortToGeminiThinkingConfig(body.reasoning.effort, body.model);
    if (tc) gen.thinkingConfig = tc;
  }
  if (body.tool_choice === "required" || body.tool_choice === "none" || body.tool_choice === "auto") {
    req.toolConfig = {functionCallingConfig: {mode: body.tool_choice === "required" ? "ANY" : body.tool_choice.toUpperCase()}};
  } else if (body.tool_choice?.type === "function") {
    req.toolConfig = {functionCallingConfig: {mode: "ANY", allowedFunctionNames: [nameTable.encode(encodeToolName(body.tool_choice.namespace, body.tool_choice.name))]}};
  }
  if (Object.keys(gen).length) req.generationConfig = gen;
  return {req, namespaceMap, customSet};
}

export function anthropicToChatRequest(body, opts = {}) {
  const tools = (body.tools ?? []).filter((t) => t && t.name && t.input_schema);
  const nameTable = createToolNameTable(tools, {maxLen: 64, allowDot: false});
  if (opts?.toolNameMap instanceof Map) {
    for (const [wire, orig] of nameTable.fromWire.entries()) opts.toolNameMap.set(wire, orig);
  }
  const messages = [];
  const systemText = textOfContent(body.system);
  if (systemText) messages.push({role: "system", content: systemText});
  let synthSeq = 0;
  for (const msg of body.messages ?? []) {
    if (!msg) continue;
    if (msg.role === "system" || msg.role === "developer") {
      const t = textOfContent(msg.content);
      if (t) messages.push({role: "system", content: t});
      continue;
    }
    if (typeof msg.content === "string") {
      messages.push({role: msg.role, content: msg.content});
      continue;
    }
    const blocks = Array.isArray(msg.content) ? msg.content : [];
    if (msg.role === "user") {
      const userParts = [];
      const pendingToolMedia = [];
      for (const b of blocks) {
        if (b?.type === "tool_result") {
          const {text, media} = chatToolOutputParts(anthropicToolOutput(b));
          messages.push({role: "tool", tool_call_id: b.tool_use_id, content: text});
          if (media.length) pendingToolMedia.push(...media);
        } else if (b && typeof b === "object") {
          const part = chatInputPart(anthropicInputPart(b));
          if (part.type !== "text" || part.text) userParts.push(part);
        }
      }
      if (pendingToolMedia.length) {
        userParts.unshift({type: "text", text: "Attached media from the preceding tool result(s):"}, ...pendingToolMedia);
      }
      if (userParts.length) {
        messages.push({role: "user", content: userParts.some(p => p.type !== "text") ? userParts : textOfContent(userParts)});
      }
    } else if (msg.role === "assistant") {
      const texts = [];
      const thoughts = [];
      const toolCalls = [];
      for (const b of blocks) {
        if (b?.type === "text" && b.text) texts.push(b.text);
        else if (b?.type === "thinking" && b.thinking) thoughts.push(b.thinking);
        else if (b?.type === "redacted_thinking") continue;
        else if (b?.type === "tool_use") {
          const cid = b.id || ("call_ac_" + (++synthSeq));
          const tcEntry = {
            id: cid,
            type: "function",
            function: {name: nameTable.encode(b.name), arguments: JSON.stringify(b.input ?? {})},
          };
          const storedSig = opts?.providerId ? lookupGeminiThoughtSignature(cid, opts.providerId) : null;
          if (storedSig && storedSig !== GEMINI_SKIP_THOUGHT_SIG && storedSig !== GEMINI_SKIP_THOUGHT_SIG_B64) {
            tcEntry.extra_content = {google: {thought_signature: storedSig}};
          }
          toolCalls.push(tcEntry);
        } else if (b?.type === "compaction" && b.content) {
          texts.push(typeof b.content === "string" ? b.content : textOfContent(b.content));
        } else if (b?.type === "server_tool_use" || b?.type === "mcp_tool_use") {
          texts.push(`[Server tool ${b.name || b.type}: ${JSON.stringify(b.input ?? {})}]`);
        }
      }
      const entry = {role: "assistant", content: texts.length ? texts.join("\n") : null};
      if (thoughts.length) entry.reasoning_content = thoughts.join("\n");
      if (toolCalls.length) entry.tool_calls = toolCalls;
      if (entry.content !== null || entry.tool_calls || entry.reasoning_content) messages.push(entry);
    }
  }
  const repaired = repairChatMessages(messages);
  const isReasoningModel = /^(?:o[1-9]|gpt-5)/i.test(String(body.model || ""));
  const req = {model: body.model, messages: repaired, stream: true, stream_options: {include_usage: true}};
  if (body.max_tokens) {
    if (isReasoningModel) req.max_completion_tokens = body.max_tokens;
    else req.max_tokens = body.max_tokens;
  }
  if (body.temperature != null && !isReasoningModel) req.temperature = body.temperature;
  if (body.top_p != null && !isReasoningModel) req.top_p = body.top_p;
  if (Array.isArray(body.stop_sequences) && body.stop_sequences.length) req.stop = body.stop_sequences;
  const effort = effortFromAnthropicBody(body);
  if (effort && effort !== "none" && (isReasoningModel || body.output_config?.effort)) {
    req.reasoning_effort = effort;
  }
  if (body.output_config?.format?.type === "json_schema" && body.output_config.format.schema) {
    req.response_format = {type: "json_schema", json_schema: {name: "response", schema: body.output_config.format.schema}};
  }
  if (tools.length) {
    req.tools = tools.map((t) => ({type: "function", function: {name: nameTable.encode(t.name), description: t.description ?? "", parameters: t.input_schema}}));
    const tc = body.tool_choice;
    if (tc?.type === "auto") req.tool_choice = "auto";
    else if (tc?.type === "any") req.tool_choice = "required";
    else if (tc?.type === "none") req.tool_choice = "none";
    else if (tc?.type === "tool" && tc.name) req.tool_choice = {type: "function", function: {name: nameTable.encode(tc.name)}};
    if (tc?.disable_parallel_tool_use === true) req.parallel_tool_calls = false;
  }
  return req;
}

export function anthropicToResponsesRequest(body, opts = {}) {
  const tools = (body.tools ?? []).filter((t) => t && t.name && t.input_schema);
  const nameTable = createToolNameTable(tools, {maxLen: 64, allowDot: false});
  if (opts?.toolNameMap instanceof Map) {
    for (const [wire, orig] of nameTable.fromWire.entries()) opts.toolNameMap.set(wire, orig);
  }
  const input = [];
  let synthSeq = 0;
  for (const msg of body.messages ?? []) {
    if (!msg) continue;
    if (msg.role === "system" || msg.role === "developer") {
      const t = textOfContent(msg.content);
      if (t) input.push({type: "message", role: "developer", content: [{type: "input_text", text: t}]});
      continue;
    }
    if (typeof msg.content === "string") {
      input.push({type: "message", role: msg.role, content: [{type: msg.role === "assistant" ? "output_text" : "input_text", text: msg.content}]});
      continue;
    }
    const blocks = Array.isArray(msg.content) ? msg.content : [];
    if (msg.role === "user") {
      const parts = [];
      for (const b of blocks) {
        if (b?.type === "tool_result") {
          input.push({type: "function_call_output", call_id: b.tool_use_id, output: anthropicToolOutput(b)});
        } else if (b && typeof b === "object") {
          const p = anthropicInputPart(b);
          if (p.type !== "input_text" || p.text) parts.push(p);
        }
      }
      if (parts.length) input.push({type: "message", role: "user", content: parts});
    } else if (msg.role === "assistant") {
      const parts = [];
      for (const b of blocks) {
        if (b?.type === "thinking" && b.thinking) {
          if (parts.length) { input.push({type: "message", role: "assistant", content: parts.splice(0)}); }
          input.push({type: "reasoning", summary: [{type: "summary_text", text: b.thinking}]});
        } else if (b?.type === "redacted_thinking") {
          continue;
        } else if (b?.type === "text" && b.text) {
          parts.push({type: "output_text", text: b.text});
        } else if (b?.type === "tool_use") {
          if (parts.length) { input.push({type: "message", role: "assistant", content: parts.splice(0)}); }
          input.push({
            type: "function_call",
            call_id: b.id || ("call_ar_" + (++synthSeq)),
            name: nameTable.encode(b.name),
            arguments: JSON.stringify(b.input ?? {}),
          });
        } else if (b?.type === "compaction" && b.content) {
          parts.push({type: "output_text", text: typeof b.content === "string" ? b.content : textOfContent(b.content)});
        }
      }
      if (parts.length) input.push({type: "message", role: "assistant", content: parts});
    }
  }
  const req = {model: body.model, input: repairResponsesInput(input), stream: true};
  const cacheKey = opts?.sessionId || body.metadata?.user_id;
  if (cacheKey) req.prompt_cache_key = String(cacheKey).slice(0, 64);
  const systemText = textOfContent(body.system);
  if (systemText) req.instructions = systemText;
  if (body.max_tokens) req.max_output_tokens = body.max_tokens;
  if (body.temperature != null) req.temperature = body.temperature;
  if (body.top_p != null) req.top_p = body.top_p;
  const effort = effortFromAnthropicBody(body);
  if (effort && effort !== "none") {
    req.reasoning = {effort, summary: "auto"};
  }
  if (body.output_config?.format?.type === "json_schema" && body.output_config.format.schema) {
    req.text = {format: {type: "json_schema", name: "response", schema: body.output_config.format.schema}};
  }
  if (tools.length) {
    req.tools = tools.map((t) => ({type: "function", name: nameTable.encode(t.name), description: t.description ?? "", parameters: t.input_schema}));
    const tc = body.tool_choice;
    if (tc?.type === "auto") req.tool_choice = "auto";
    else if (tc?.type === "any") req.tool_choice = "required";
    else if (tc?.type === "none") req.tool_choice = "none";
    else if (tc?.type === "tool" && tc.name) req.tool_choice = {type: "function", name: nameTable.encode(tc.name)};
    if (tc?.disable_parallel_tool_use === true) req.parallel_tool_calls = false;
  }
  return req;
}

export function anthropicToGeminiRequest(body, opts = {}) {
  const tools = (body.tools ?? []).filter((t) => t && t.name && t.input_schema);
  const nameTable = createToolNameTable(tools, {maxLen: 64, allowDot: true});
  if (opts?.toolNameMap instanceof Map) {
    for (const [wire, orig] of nameTable.fromWire.entries()) opts.toolNameMap.set(wire, orig);
  }
  const contents = [];
  const toolNames = new Map();
  let synthSeq = 0;
  const push = (role, parts) => {
    const clean = parts.filter(p => p && typeof p === "object" && (!Object.hasOwn(p, "text") || p.text !== ""));
    if (!clean.length) return;
    const prev = contents[contents.length - 1];
    if (prev && prev.role === role) prev.parts.push(...clean);
    else contents.push({role, parts: [...clean]});
  };
  for (const msg of body.messages ?? []) {
    if (!msg) continue;
    if (msg.role === "system" || msg.role === "developer") continue;
    const role = msg.role === "assistant" ? "model" : "user";
    if (typeof msg.content === "string") { push(role, [{text: msg.content}]); continue; }
    const parts = [];
    for (const b of Array.isArray(msg.content) ? msg.content : []) {
      if (b?.type === "thinking" && b.thinking) parts.push({text: b.thinking, thought: true});
      else if (b?.type === "redacted_thinking") continue;
      else if (b?.type === "text" && b.text) parts.push({text: b.text});
      else if (b?.type === "document" && b.source) {
        if (b.source.type === "base64" && b.source.media_type) parts.push({inlineData: {mimeType: b.source.media_type, data: b.source.data}});
        else if (b.source.type === "text") parts.push({text: b.source.data || ""});
        else if (b.source.type === "content") parts.push({text: textOfContent(b.source.content)});
        else if (b.source.type === "url" && b.source.url) parts.push({fileData: {mimeType: b.source.media_type || "application/pdf", fileUri: b.source.url}});
      } else if (b?.type === "image" && b.source?.type === "base64") {
        const mime = String(b.source.media_type || "image/png").toLowerCase();
        if (GEMINI_SUPPORTED_IMAGE_MIMES.has(mime)) parts.push({inlineData: {mimeType: mime, data: b.source.data}});
        else parts.push({text: `[Image omitted: Gemini does not support ${mime}]`});
      } else if (b?.type === "image" && b.source?.url) {
        parts.push({fileData: {mimeType: b.source.media_type || "image/png", fileUri: b.source.url}});
      } else if (b?.type === "tool_use") {
        const wireName = nameTable.encode(b.name);
        const cid = b.id || ("call_ag_" + (++synthSeq));
        toolNames.set(cid, wireName);
        parts.push({functionCall: {id: cid, name: wireName, args: (b.input && typeof b.input === "object" && !Array.isArray(b.input)) ? b.input : {}}});
      } else if (b?.type === "tool_result") {
        parts.push(geminiToolResponse(toolNames.get(b.tool_use_id) ?? "tool", anthropicToolOutput(b), b.is_error, b.tool_use_id || ""));
      } else if (b && typeof b === "object") {
        parts.push(geminiPartFromInput(anthropicInputPart(b)));
      }
    }
    push(role, parts);
  }
  const repairedContents = repairGeminiContents(contents, {
    providerId: opts?.providerId || "",
    skipThoughtSignatures: Boolean(opts?.skipThoughtSignatures),
    ensureSignatures: true,
  });
  const req = {contents: repairedContents};
  const systemText = textOfContent(body.system);
  if (systemText) req.systemInstruction = {parts: [{text: systemText}]};
  if (tools.length) {
    req.tools = [{functionDeclarations: tools.map((t) => ({name: nameTable.encode(t.name), description: t.description ?? "", parameters: sanitizeGeminiSchema(t.input_schema)}))}];
    const tc = body.tool_choice;
    if (tc?.type === "auto") req.toolConfig = {functionCallingConfig: {mode: "AUTO"}};
    else if (tc?.type === "any") req.toolConfig = {functionCallingConfig: {mode: "ANY"}};
    else if (tc?.type === "none") req.toolConfig = {functionCallingConfig: {mode: "NONE"}};
    else if (tc?.type === "tool" && tc.name) req.toolConfig = {functionCallingConfig: {mode: "ANY", allowedFunctionNames: [nameTable.encode(tc.name)]}};
  }
  const gen = {};
  if (body.max_tokens) gen.maxOutputTokens = body.max_tokens;
  if (body.temperature != null) gen.temperature = body.temperature;
  if (body.top_p != null) gen.topP = body.top_p;
  if (Array.isArray(body.stop_sequences) && body.stop_sequences.length) gen.stopSequences = body.stop_sequences;
  if (body.output_config?.format?.type === "json_schema" && body.output_config.format.schema) {
    gen.responseMimeType = "application/json";
    gen.responseSchema = sanitizeGeminiSchema(body.output_config.format.schema);
  }
  if (body.thinking?.type === "enabled" && body.thinking.budget_tokens) {
    gen.thinkingConfig = {thinkingBudget: Number(body.thinking.budget_tokens), includeThoughts: true};
  } else {
    const effort = effortFromAnthropicBody(body);
    if (effort) {
      const tc = effortToGeminiThinkingConfig(effort, body.model);
      if (tc) gen.thinkingConfig = tc;
    }
  }
  if (Object.keys(gen).length) req.generationConfig = gen;
  return req;
}

function isStructuredErrorValue(v) {
  if (!v) return false;
  if (typeof v === "string") return v.trim().length > 0;
  if (typeof v === "object") return Boolean(v.message || v.code || v.type || v.error);
  return false;
}

export async function* parseSse(stream) {
  const decoder = new TextDecoder("utf-8", {fatal: false});
  let buf = "";
  let eventName = "";
  let dataLines = [];
  let frameSize = 0;
  const frame = () => {
    const data = dataLines.join("\n").trim();
    if (!data) return null;
    if (data !== "[DONE]") {
      let value = null;
      try { value = JSON.parse(data); } catch { return {event: eventName, data}; }
      if (value && typeof value === "object") {
        if (isStructuredErrorValue(value.error) || value.type === "error" || value.type === "response.failed" || value.response?.status === "failed") {
          const msg = (typeof value.error === "string" ? value.error : value.error?.message)
            || value.response?.error?.message || value.message || "Upstream model stream failed";
          throw new Error(msg);
        }
      }
    }
    return {event: eventName, data};
  };
  for await (const chunk of stream) {
    buf += decoder.decode(chunk, {stream: true});
    if (buf.length + frameSize > 8 * 1024 * 1024) throw new Error("Upstream SSE frame exceeded 8 MB");
    let idx;
    while ((idx = buf.indexOf("\n")) >= 0) {
      const line = buf.slice(0, idx).replace(/\r$/, "");
      buf = buf.slice(idx + 1);
      if (line === "") {
        if (dataLines.length) {
          const f = frame();
          eventName = "";
          dataLines = [];
          frameSize = 0;
          if (f) yield f;
        }
      } else if (line.startsWith(":")) {
        continue;
      } else if (line.startsWith("event:")) {
        eventName = line.slice(6).trim();
      } else if (line.startsWith("data:")) {
        dataLines.push(line.slice(5).trimStart());
        frameSize += line.length;
      }
    }
  }
  buf += decoder.decode();
  const rem = buf.replace(/\r$/, "");
  if (rem.startsWith("data:")) dataLines.push(rem.slice(5).trimStart());
  else if (rem.trim() && !/^(?::|event:|id:|retry:)/.test(rem.trim())) {
    throw new Error("Upstream SSE stream was truncated");
  }
  if (dataLines.length) {
    const f = frame();
    if (f) yield f;
  }
}

function writeSse(res, event, payload) {
  res.write(`event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`);
}

export function safeParseToolJson(raw) {
  const s = String(raw || "").trim();
  if (!s) return {json: "{}", obj: {}};
  try {
    const parsed = JSON.parse(s);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return {json: s, obj: parsed};
    }
    return {json: JSON.stringify({value: parsed}), obj: {value: parsed}};
  } catch {
    return {json: "{}", obj: {}};
  }
}

function extractCustomToolInput(rawArgs) {
  const s = String(rawArgs || "");
  if (!s.trim()) return "";
  try {
    const parsed = JSON.parse(s);
    if (typeof parsed === "string") return parsed;
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      if (typeof parsed.input === "string") return parsed.input;
      const keys = Object.keys(parsed);
      if (keys.length === 1 && typeof parsed[keys[0]] === "string") return parsed[keys[0]];
    }
  } catch {}
  return s;
}

/** 根据 content-type 或首字节自动分辨 SSE 与非流式 JSON（容错中转标错 Content-Type）。 */
async function readUpstreamMode(upstream) {
  const ct = String(upstream?.headers?.get?.("content-type") || "").toLowerCase();
  if (ct.includes("text/event-stream")) {
    if (!upstream.body) return {isSse: true, body: upstream.body};
    return {isSse: true, body: upstream.body};
  }
  if (ct.includes("json")) {
    return {isSse: false, data: await upstream.json()};
  }
  const text = await upstream.text();
  const trimmed = text.trimStart();
  if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
    return {isSse: false, data: JSON.parse(trimmed)};
  }
  const bytes = Buffer.from(text, "utf8");
  return {isSse: true, body: (async function* () { yield bytes; })()};
}

// 统一生成 Codex 所需的 OpenAI Responses SSE 事件流（stream=false 时聚合返回单条 JSON）。
export class ResponsesSseWriter {
  constructor(res, model, namespaceMap = new Map(), customSet = new Set(), stream = true) {
    this.res = res;
    this.model = model;
    this.namespaceMap = namespaceMap;
    this.customSet = customSet;
    this.stream = stream !== false;
    this.responseId = "resp_" + randomUUID().replaceAll("-", "").slice(0, 20);
    this.createdAt = Math.floor(Date.now() / 1000);
    this.seq = 0;
    this.nextIndex = 0;
    this.reasoning = null;
    this.message = null;
    this.calls = new Map();
    this.completedOutput = [];
    this.usage = {input_tokens: 0, output_tokens: 0, total_tokens: 0};
    this.started = false;
  }
  send(event, payload) {
    if (!this.stream) return;
    writeSse(this.res, event, {type: event, ...payload, sequence_number: this.seq++});
  }
  start() {
    if (this.started) return;
    this.started = true;
    if (!this.stream) return;
    startProviderStream(this.res);
    const resp = {id: this.responseId, object: "response", created_at: this.createdAt, status: "in_progress", model: this.model, output: []};
    this.send("response.created", {response: resp});
    this.send("response.in_progress", {response: resp});
  }
  reasoningDelta(delta) {
    if (!delta) return;
    this.start();
    if (!this.reasoning) {
      const id = "rs_" + randomUUID().slice(0, 12);
      const index = this.nextIndex++;
      this.reasoning = {id, index, text: ""};
      this.send("response.output_item.added", {output_index: index, item: {id, type: "reasoning", status: "in_progress", summary: []}});
      this.send("response.reasoning_summary_part.added", {item_id: id, output_index: index, summary_index: 0, part: {type: "summary_text", text: ""}});
    }
    this.reasoning.text += delta;
    this.send("response.reasoning_summary_text.delta", {item_id: this.reasoning.id, output_index: this.reasoning.index, summary_index: 0, delta});
  }
  closeReasoning() {
    if (!this.reasoning) return;
    const r = this.reasoning;
    this.reasoning = null;
    const part = {type: "summary_text", text: r.text};
    const item = {id: r.id, type: "reasoning", status: "completed", summary: [part]};
    this.completedOutput.push(item);
    this.send("response.reasoning_summary_text.done", {item_id: r.id, output_index: r.index, summary_index: 0, text: r.text});
    this.send("response.reasoning_summary_part.done", {item_id: r.id, output_index: r.index, summary_index: 0, part});
    this.send("response.output_item.done", {output_index: r.index, item});
  }
  textDelta(delta) {
    if (!delta) return;
    this.start();
    this.closeReasoning();
    if (!this.message) {
      const id = "msg_" + randomUUID().slice(0, 12);
      const index = this.nextIndex++;
      this.message = {id, index, text: ""};
      this.send("response.output_item.added", {output_index: index, item: {id, type: "message", role: "assistant", status: "in_progress", content: []}});
      this.send("response.content_part.added", {item_id: id, output_index: index, content_index: 0, part: {type: "output_text", text: "", annotations: []}});
    }
    this.message.text += delta;
    this.send("response.output_text.delta", {item_id: this.message.id, output_index: this.message.index, content_index: 0, delta});
  }
  closeMessage() {
    if (!this.message) return;
    const m = this.message;
    this.message = null;
    const part = {type: "output_text", text: m.text, annotations: []};
    const item = {id: m.id, type: "message", role: "assistant", status: "completed", content: [part]};
    this.completedOutput.push(item);
    this.send("response.output_text.done", {item_id: m.id, output_index: m.index, content_index: 0, text: m.text});
    this.send("response.content_part.done", {item_id: m.id, output_index: m.index, content_index: 0, part});
    this.send("response.output_item.done", {output_index: m.index, item});
  }
  _emitCallAdded(call) {
    if (call.added || !this.stream) return;
    call.added = true;
    const added = call.isCustom
      ? {id: call.id, type: "custom_tool_call", call_id: call.callId, name: call.name, ...(call.namespace ? {namespace: call.namespace} : {}), input: "", status: "in_progress"}
      : {id: call.id, type: "function_call", call_id: call.callId, name: call.name, ...(call.namespace ? {namespace: call.namespace} : {}), arguments: "", status: "in_progress"};
    this.send("response.output_item.added", {output_index: call.index, item: added});
    if (call.bufferedArgs && !call.isCustom) {
      this.send("response.function_call_arguments.delta", {item_id: call.id, output_index: call.index, delta: call.bufferedArgs});
      call.bufferedArgs = "";
    }
  }
  toolDelta(slot, callId, rawName, argsDelta) {
    this.start();
    this.closeReasoning();
    this.closeMessage();
    let call = this.calls.get(slot);
    if (!call) {
      const id = "fc_" + randomUUID().slice(0, 12);
      const index = this.nextIndex++;
      call = {id, index, callId: callId || ("call_" + randomUUID().slice(0, 12)), name: "", namespace: null, isCustom: false, arguments: "", bufferedArgs: "", added: false};
      this.calls.set(slot, call);
    } else if (callId && !call.callId) {
      call.callId = callId;
    }
    if (rawName && !call.name) {
      const ns = this.namespaceMap.get(rawName);
      call.name = ns ? ns.name : rawName;
      call.namespace = ns ? ns.namespace : null;
      call.isCustom = this.customSet.has(rawName) || (ns ? this.customSet.has(encodeToolName(ns.namespace, ns.name)) : false);
    }
    if (call.name && !call.added) this._emitCallAdded(call);
    if (argsDelta) {
      call.arguments += argsDelta;
      if (this.stream && !call.isCustom) {
        if (call.added) {
          this.send("response.function_call_arguments.delta", {item_id: call.id, output_index: call.index, delta: argsDelta});
        } else {
          call.bufferedArgs += argsDelta;
        }
      }
    }
  }
  setUsage(input, output, {cachedTokens = null, cacheWriteTokens = null, reasoningTokens = null} = {}) {
    if (input != null) this.usage.input_tokens = input;
    if (output != null) this.usage.output_tokens = output;
    if (cachedTokens != null && cachedTokens > 0) {
      this.usage.input_tokens_details = {...(this.usage.input_tokens_details || {}), cached_tokens: cachedTokens};
    }
    if (cacheWriteTokens != null && cacheWriteTokens > 0) {
      this.usage.input_tokens_details = {...(this.usage.input_tokens_details || {}), cache_write_tokens: cacheWriteTokens};
    }
    if (reasoningTokens != null && reasoningTokens > 0) {
      this.usage.output_tokens_details = {...(this.usage.output_tokens_details || {}), reasoning_tokens: reasoningTokens};
    }
    this.usage.total_tokens = (this.usage.input_tokens || 0) + (this.usage.output_tokens || 0);
  }
  finish(stopReason = "stop") {
    this.start();
    this.closeReasoning();
    this.closeMessage();
    for (const call of this.calls.values()) {
      if (!call.name) continue;
      if (!call.added) this._emitCallAdded(call);
      let item;
      if (call.isCustom) {
        const inputText = extractCustomToolInput(call.arguments);
        if (inputText) this.send("response.custom_tool_call_input.delta", {item_id: call.id, output_index: call.index, delta: inputText});
        this.send("response.custom_tool_call_input.done", {item_id: call.id, output_index: call.index, input: inputText});
        item = {id: call.id, type: "custom_tool_call", call_id: call.callId, name: call.name, ...(call.namespace ? {namespace: call.namespace} : {}), input: inputText, status: "completed"};
      } else {
        const finalArgs = call.arguments || "{}";
        this.send("response.function_call_arguments.done", {item_id: call.id, output_index: call.index, call_id: call.callId, name: call.name, arguments: finalArgs});
        item = {id: call.id, type: "function_call", call_id: call.callId, name: call.name, ...(call.namespace ? {namespace: call.namespace} : {}), arguments: finalArgs, status: "completed"};
      }
      this.completedOutput.push(item);
      this.send("response.output_item.done", {output_index: call.index, item});
    }
    this.calls.clear();
    const limited = ["length", "max_tokens", "MAX_TOKENS"].includes(stopReason);
    const filtered = ["content_filter", "refusal", "SAFETY", "RECITATION", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII"].includes(stopReason);
    const incomplete = limited || filtered;
    const responseObj = {
      id: this.responseId,
      object: "response",
      created_at: this.createdAt,
      status: incomplete ? "incomplete" : "completed",
      model: this.model,
      ...(incomplete ? {incomplete_details: {reason: filtered ? "content_filter" : "max_output_tokens"}} : {}),
      output: this.completedOutput,
      usage: this.usage,
    };
    if (!this.stream) {
      responseObj.output_text = this.completedOutput
        .filter(it => it.type === "message")
        .flatMap(it => Array.isArray(it.content) ? it.content.map(c => c.text || "") : [])
        .join("");
      this.res.writeHead(200, {"Content-Type": "application/json; charset=utf-8"});
      this.res.end(JSON.stringify(responseObj));
      return;
    }
    const type = incomplete ? "response.incomplete" : "response.completed";
    this.send(type, {response: responseObj});
    this.res.end();
  }
}

// 统一生成 Claude Code 所需的 Anthropic Messages SSE 事件流（stream=false 时聚合返回单条 JSON）。
export class AnthropicSseWriter {
  constructor(res, model, stream = true, opts = {}) {
    this.res = res;
    this.model = model;
    this.stream = stream !== false;
    this.seenToolIds = new Set(opts?.seenToolIds || []);
    this.toolNameMap = opts?.toolNameMap instanceof Map ? opts.toolNameMap : new Map();
    this.messageId = "msg_" + randomUUID().replaceAll("-", "").slice(0, 20);
    this.nextIndex = 0;
    this.openBlock = null;
    this.completedBlocks = [];
    this.toolBlocks = new Map();
    this.sawTool = false;
    this.totalInputTokens = 0;
    this.cacheReadTokens = 0;
    this.cacheWriteTokens = 0;
    this.outputTokens = 0;
    this.started = false;
  }
  get inputTokens() { return this.totalInputTokens; }
  set inputTokens(v) { this.totalInputTokens = Math.max(0, Number(v) || 0); }
  setUsage(totalInput, output, {cacheRead = null, cacheWrite = null} = {}) {
    if (totalInput != null) this.totalInputTokens = Math.max(0, Number(totalInput) || 0);
    if (output != null) this.outputTokens = Math.max(0, Number(output) || 0);
    if (cacheRead != null) this.cacheReadTokens = Math.max(0, Number(cacheRead) || 0);
    if (cacheWrite != null) this.cacheWriteTokens = Math.max(0, Number(cacheWrite) || 0);
  }
  buildUsage(initial = false) {
    // Anthropic Messages 协议要求 input_tokens 仅为未命中缓存部分，否则 Claude Code 会把 input_tokens + cache_read 重复叠加
    const uncachedIn = Math.max(0, this.totalInputTokens - this.cacheReadTokens - this.cacheWriteTokens);
    return {
      input_tokens: uncachedIn,
      output_tokens: initial ? 1 : this.outputTokens,
      ...(this.cacheReadTokens > 0 ? {cache_read_input_tokens: this.cacheReadTokens} : {}),
      ...(this.cacheWriteTokens > 0 ? {cache_creation_input_tokens: this.cacheWriteTokens} : {}),
    };
  }
  allocateToolId(rawId) {
    let base = sanitizeCallId(rawId, "toolu_", 1, 56);
    if (!rawId) base = "toolu_" + randomUUID().replaceAll("-", "").slice(0, 14);
    let candidate = base;
    while (this.seenToolIds.has(candidate)) {
      const salt = randomUUID().replaceAll("-", "").slice(0, 8);
      candidate = `${base.slice(0, 55)}_${salt}`;
    }
    this.seenToolIds.add(candidate);
    return candidate;
  }
  start(inputTokens = 0, details = {}) {
    if (this.started) return;
    this.started = true;
    if (inputTokens > 0 || details?.cacheRead || details?.cacheWrite) {
      this.setUsage(inputTokens > 0 ? inputTokens : null, null, details);
    }
    if (!this.stream) return;
    startProviderStream(this.res);
    writeSse(this.res, "message_start", {type: "message_start", message: {id: this.messageId, type: "message", role: "assistant", content: [], model: this.model, stop_reason: null, stop_sequence: null, usage: this.buildUsage(true)}});
  }
  closeCurrent() {
    if (!this.openBlock) return;
    if (this.openBlock.type === "thinking") {
      this.completedBlocks.push({type: "thinking", thinking: this.openBlock.buf, signature: this.openBlock.signature || ""});
    } else if (this.openBlock.type === "text") {
      this.completedBlocks.push({type: "text", text: this.openBlock.buf});
    }
    if (this.stream) writeSse(this.res, "content_block_stop", {type: "content_block_stop", index: this.openBlock.index});
    this.openBlock = null;
  }
  thinkingDelta(delta) {
    if (!delta) return;
    this.start();
    if (this.openBlock?.type !== "thinking") {
      this.closeCurrent();
      const index = this.nextIndex++;
      this.openBlock = {type: "thinking", index, buf: "", signature: ""};
      if (this.stream) writeSse(this.res, "content_block_start", {type: "content_block_start", index, content_block: {type: "thinking", thinking: "", signature: ""}});
    }
    this.openBlock.buf += delta;
    if (this.stream) writeSse(this.res, "content_block_delta", {type: "content_block_delta", index: this.openBlock.index, delta: {type: "thinking_delta", thinking: delta}});
  }
  signatureDelta(sig) {
    if (!sig || this.openBlock?.type !== "thinking") return;
    this.openBlock.signature += sig;
    if (this.stream) writeSse(this.res, "content_block_delta", {type: "content_block_delta", index: this.openBlock.index, delta: {type: "signature_delta", signature: sig}});
  }
  textDelta(delta) {
    if (!delta) return;
    this.start();
    if (this.openBlock?.type !== "text") {
      this.closeCurrent();
      const index = this.nextIndex++;
      this.openBlock = {type: "text", index, buf: ""};
      if (this.stream) writeSse(this.res, "content_block_start", {type: "content_block_start", index, content_block: {type: "text", text: ""}});
    }
    this.openBlock.buf += delta;
    if (this.stream) writeSse(this.res, "content_block_delta", {type: "content_block_delta", index: this.openBlock.index, delta: {type: "text_delta", text: delta}});
  }
  toolDelta(slot, callId, name, partialJson) {
    this.start();
    this.sawTool = true;
    const decodedName = name ? (this.toolNameMap.get(name) || name) : "";
    let block = this.toolBlocks.get(slot);
    if (!block) {
      block = {id: this.allocateToolId(callId), rawId: callId || "", name: decodedName, json: "", emitted: false};
      this.toolBlocks.set(slot, block);
    } else if (callId && !block.rawId) {
      block.rawId = callId;
      block.id = this.allocateToolId(callId);
    }
    if (decodedName) block.name = decodedName;
    if (partialJson) block.json += partialJson;
    return block.id;
  }
  closeTool(slot) {
    const block = this.toolBlocks.get(slot);
    if (!block || block.emitted) return;
    if (!block.name) throw new Error("Upstream tool call is missing its name");
    const safeArgs = safeParseToolJson(block.json);
    this.closeCurrent();
    this.completedBlocks.push({type: "tool_use", id: block.id, name: block.name, input: safeArgs.obj});
    if (this.stream) {
      const index = this.nextIndex++;
      writeSse(this.res, "content_block_start", {type: "content_block_start", index, content_block: {type: "tool_use", id: block.id, name: block.name, input: {}}});
      writeSse(this.res, "content_block_delta", {type: "content_block_delta", index, delta: {type: "input_json_delta", partial_json: safeArgs.json}});
      writeSse(this.res, "content_block_stop", {type: "content_block_stop", index});
    }
    block.emitted = true;
  }
  finish(stopReason = null) {
    this.start();
    this.closeCurrent();
    for (const slot of this.toolBlocks.keys()) this.closeTool(slot);
    let reason;
    if (["max_tokens", "length", "MAX_TOKENS"].includes(stopReason)) reason = "max_tokens";
    else if (["refusal", "content_filter", "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION"].includes(stopReason)) reason = "refusal";
    else if (this.sawTool || stopReason === "tool_use" || stopReason === "tool_calls") reason = "tool_use";
    else if (stopReason === "stop_sequence") reason = "stop_sequence";
    else reason = "end_turn";
    if (!this.stream) {
      this.res.writeHead(200, {"Content-Type": "application/json; charset=utf-8"});
      this.res.end(JSON.stringify({
        id: this.messageId,
        type: "message",
        role: "assistant",
        model: this.model,
        content: this.completedBlocks,
        stop_reason: reason,
        stop_sequence: null,
        usage: this.buildUsage(false),
      }));
      return;
    }
    writeSse(this.res, "message_delta", {type: "message_delta", delta: {stop_reason: reason, stop_sequence: null}, usage: this.buildUsage(false)});
    writeSse(this.res, "message_stop", {type: "message_stop"});
    this.res.end();
  }
}

function extractChatReasoning(obj) {
  if (!obj || typeof obj !== "object") return "";
  if (typeof obj.reasoning_content === "string" && obj.reasoning_content) return obj.reasoning_content;
  if (typeof obj.reasoning === "string" && obj.reasoning) return obj.reasoning;
  if (typeof obj.reasoning_text === "string" && obj.reasoning_text) return obj.reasoning_text;
  if (typeof obj.thinking === "string" && obj.thinking) return obj.thinking;
  if (Array.isArray(obj.reasoning_details)) {
    return obj.reasoning_details
      .map(d => (d?.type === "reasoning.text" ? d.text : d?.type === "reasoning.summary" ? d.summary : ""))
      .filter(Boolean)
      .join("");
  }
  return "";
}

export async function pipeChatToResponses(upstream, res, model, namespaceMap, customSet, writer = null, stream = true, opts = {}) {
  writer = writer || new ResponsesSseWriter(res, model, namespaceMap, customSet, stream);
  const providerId = opts?.providerId || "";
  const applyChatUsage = (u) => {
    if (!u) return;
    writer.setUsage(u.prompt_tokens, u.completion_tokens, {
      cachedTokens: u.prompt_tokens_details?.cached_tokens ?? u.prompt_cache_hit_tokens ?? null,
      reasoningTokens: u.completion_tokens_details?.reasoning_tokens ?? null,
    });
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const data = mode.data;
    const choice = data.choices?.[0]?.message;
    if (isStructuredErrorValue(data.error) || !choice) throw new Error(data.error?.message || "Upstream returned no completion");
    const reason = extractChatReasoning(choice);
    if (reason) writer.reasoningDelta(reason);
    if (choice?.content) writer.textDelta(typeof choice.content === "string" ? choice.content : textOfContent(choice.content));
    else if (choice?.refusal) writer.textDelta(choice.refusal);
    for (const [i, tc] of (choice?.tool_calls ?? []).entries()) {
      const cid = tc.id || ("call_" + randomUUID().slice(0, 12));
      const gSig = tc.extra_content?.google?.thought_signature;
      if (gSig) {
        recordGeminiThoughtSignature(cid, gSig, providerId);
        writer.setToolSignature?.(i, gSig);
      }
      writer.toolDelta(i, cid, tc.function?.name, tc.function?.arguments ?? "{}");
    }
    if (data.usage) applyChatUsage(data.usage);
    writer.finish(data.choices?.[0]?.finish_reason || "stop");
    return;
  }
  let completed = false;
  let stopReason = "stop";
  for await (const ev of parseSse(mode.body)) {
    if (ev.data === "[DONE]") { completed = true; break; }
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    if (chunk.usage) applyChatUsage(chunk.usage);
    const ch = chunk.choices?.[0];
    if (ch?.finish_reason) { completed = true; stopReason = ch.finish_reason; }
    const delta = ch?.delta || ch?.message;
    if (!delta) continue;
    const reason = extractChatReasoning(delta);
    if (reason) writer.reasoningDelta(reason);
    if (delta.content) writer.textDelta(typeof delta.content === "string" ? delta.content : textOfContent(delta.content));
    else if (delta.refusal) writer.textDelta(delta.refusal);
    if (Array.isArray(delta.tool_calls)) {
      for (const tc of delta.tool_calls) {
        const gSig = tc.extra_content?.google?.thought_signature;
        const slot = tc.index ?? 0;
        writer.toolDelta(slot, tc.id, tc.function?.name, tc.function?.arguments ?? "");
        if (gSig) {
          const cid = tc.id || writer.calls?.get?.(slot)?.id;
          if (cid) recordGeminiThoughtSignature(cid, gSig, providerId);
          writer.setToolSignature?.(slot, gSig);
        }
      }
    }
  }
  if (!completed) throw new Error("Chat stream ended before completion");
  writer.finish(stopReason);
}

export async function pipeAnthropicToResponses(upstream, res, model, namespaceMap, customSet, writer = null, stream = true, opts = {}) {
  writer = writer || new ResponsesSseWriter(res, model, namespaceMap, customSet, stream);
  const providerId = opts?.providerId || "";
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const data = mode.data;
    if (isStructuredErrorValue(data.error) || !Array.isArray(data.content)) throw new Error(data.error?.message || "Invalid Anthropic response");
    const turnThinkingBlocks = [];
    for (const [index, block] of data.content.entries()) {
      if (block.type === "text") writer.textDelta(block.text);
      else if (block.type === "thinking") {
        if (block.thinking) writer.reasoningDelta(block.thinking);
        if (typeof block.signature === "string" && block.signature.trim()) {
          turnThinkingBlocks.push({type: "thinking", thinking: block.thinking || "", signature: block.signature});
        }
      } else if (block.type === "redacted_thinking" && typeof block.data === "string" && block.data.trim()) {
        turnThinkingBlocks.push({type: "redacted_thinking", data: block.data});
      } else if (block.type === "tool_use") {
        const argsJson = JSON.stringify(block.input ?? {});
        const directSig = block.signature || block.thought_signature || "";
        const blocksToStore = directSig
          ? [...turnThinkingBlocks, {type: "thinking", thinking: ".", signature: directSig}]
          : turnThinkingBlocks;
        const firstSig = directSig || blocksToStore.find(b => b.type === "thinking" && b.signature)?.signature || "";
        writer.toolDelta(index, block.id, block.name, argsJson);
        if (blocksToStore.length) {
          recordAnthropicThinking(block.id, blocksToStore, providerId, toolCallFingerprint(block.name, block.input ?? {}));
        }
        if (firstSig) writer.setToolSignature?.(index, firstSig);
      }
    }
    if (data.usage) {
      const cacheRead = data.usage.cache_read_input_tokens ?? 0;
      const cacheWrite = data.usage.cache_creation_input_tokens ?? 0;
      const totalIn = (data.usage.input_tokens ?? 0) + cacheRead + cacheWrite;
      writer.setUsage(totalIn, data.usage.output_tokens, {cachedTokens: cacheRead || null, cacheWriteTokens: cacheWrite || null});
    }
    writer.finish(data.stop_reason || "end_turn");
    return;
  }
  let completed = false;
  let stopReason = "end_turn";
  let anthIn = 0, anthCacheRead = 0, anthCacheWrite = 0, anthOut = 0;
  const startedToolInputs = new Map();
  const activeThinking = new Map();
  const activeToolMeta = new Map();
  const turnThinkingBlocks = [];
  const finalizeToolRecord = (idx) => {
    const meta = activeToolMeta.get(idx);
    if (!meta) return;
    activeToolMeta.delete(idx);
    const blocksToStore = meta.directSig
      ? [...turnThinkingBlocks, {type: "thinking", thinking: ".", signature: meta.directSig}]
      : turnThinkingBlocks;
    const firstSig = meta.directSig || blocksToStore.find(b => b.type === "thinking" && b.signature)?.signature || "";
    let parsedObj = {};
    try { parsedObj = JSON.parse(meta.argsJson || "{}"); } catch {}
    if (blocksToStore.length) {
      recordAnthropicThinking(meta.id, blocksToStore, providerId, toolCallFingerprint(meta.name, parsedObj));
    }
    if (firstSig) writer.setToolSignature?.(idx, firstSig);
  };
  const applyAnthUsage = (u) => {
    if (!u || typeof u !== "object") return;
    if (typeof u.input_tokens === "number") anthIn = Math.max(anthIn, u.input_tokens);
    if (typeof u.cache_read_input_tokens === "number") anthCacheRead = Math.max(anthCacheRead, u.cache_read_input_tokens);
    if (typeof u.cache_creation_input_tokens === "number") anthCacheWrite = Math.max(anthCacheWrite, u.cache_creation_input_tokens);
    if (typeof u.output_tokens === "number") anthOut = Math.max(anthOut, u.output_tokens);
    writer.setUsage(anthIn + anthCacheRead + anthCacheWrite, anthOut, {cachedTokens: anthCacheRead || null, cacheWriteTokens: anthCacheWrite || null});
  };
  for await (const ev of parseSse(mode.body)) {
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    const type = chunk.type || ev.event;
    if (type === "message_start" && chunk.message?.usage) applyAnthUsage(chunk.message.usage);
    else if (type === "content_block_start") {
      const cb = chunk.content_block;
      if (cb?.type === "tool_use") {
        writer.toolDelta(chunk.index, cb.id, cb.name, "");
        const pre = (cb.input && typeof cb.input === "object" && Object.keys(cb.input).length > 0) ? JSON.stringify(cb.input) : "";
        if (pre) startedToolInputs.set(chunk.index, pre);
        activeToolMeta.set(chunk.index, {id: cb.id || "", name: cb.name || "", argsJson: pre, directSig: cb.signature || cb.thought_signature || ""});
      } else if (cb?.type === "text" && cb.text) {
        writer.textDelta(cb.text);
      } else if (cb?.type === "thinking") {
        activeThinking.set(chunk.index, {type: "thinking", thinking: cb.thinking || "", signature: cb.signature || ""});
        if (cb.thinking) writer.reasoningDelta(cb.thinking);
      } else if (cb?.type === "redacted_thinking" && typeof cb.data === "string" && cb.data.trim()) {
        turnThinkingBlocks.push({type: "redacted_thinking", data: cb.data});
      }
    } else if (type === "content_block_delta") {
      if (chunk.delta?.type === "thinking_delta") {
        const tb = activeThinking.get(chunk.index);
        if (tb && chunk.delta.thinking) tb.thinking += chunk.delta.thinking;
        writer.reasoningDelta(chunk.delta.thinking);
      } else if (chunk.delta?.type === "signature_delta") {
        const tb = activeThinking.get(chunk.index);
        const sigPart = chunk.delta.signature || "";
        if (tb && sigPart) tb.signature += sigPart;
        else if (sigPart) activeThinking.set(chunk.index, {type: "thinking", thinking: "", signature: sigPart});
      } else if (chunk.delta?.type === "text_delta") writer.textDelta(chunk.delta.text);
      else if (chunk.delta?.type === "input_json_delta") {
        startedToolInputs.delete(chunk.index);
        const meta = activeToolMeta.get(chunk.index);
        if (meta && chunk.delta.partial_json) {
          if (meta.argsJson && !meta._streamed) { meta.argsJson = ""; }
          meta._streamed = true;
          meta.argsJson += chunk.delta.partial_json;
        }
        writer.toolDelta(chunk.index, null, null, chunk.delta.partial_json);
      }
    } else if (type === "content_block_stop") {
      const tb = activeThinking.get(chunk.index);
      if (tb) {
        activeThinking.delete(chunk.index);
        if (typeof tb.signature === "string" && tb.signature.trim()) {
          turnThinkingBlocks.push({type: "thinking", thinking: tb.thinking || "", signature: tb.signature});
        }
      }
      const prefilled = startedToolInputs.get(chunk.index);
      if (prefilled) {
        startedToolInputs.delete(chunk.index);
        writer.toolDelta(chunk.index, null, null, prefilled);
      }
      finalizeToolRecord(chunk.index);
    } else if (type === "message_delta") {
      if (chunk.usage) applyAnthUsage(chunk.usage);
      stopReason = chunk.delta?.stop_reason || stopReason;
    } else if (type === "message_stop") completed = true;
  }
  for (const tb of activeThinking.values()) {
    if (typeof tb.signature === "string" && tb.signature.trim()) {
      turnThinkingBlocks.push({type: "thinking", thinking: tb.thinking || "", signature: tb.signature});
    }
  }
  for (const idx of [...activeToolMeta.keys()]) finalizeToolRecord(idx);
  if (!completed) throw new Error("Anthropic stream ended before completion");
  writer.finish(stopReason);
}

export async function pipeGeminiToResponses(upstream, res, model, namespaceMap, customSet, writer = null, stream = true, opts = {}) {
  writer = writer || new ResponsesSseWriter(res, model, namespaceMap, customSet, stream);
  const providerId = opts?.providerId || "";
  let callIndex = 0;
  let stopReason = null;
  let lastThoughtSig = "";
  const handle = (rawChunk) => {
    const chunk = rawChunk?.response && typeof rawChunk.response === "object" ? rawChunk.response : rawChunk;
    if (!chunk || typeof chunk !== "object") return;
    if (isStructuredErrorValue(chunk.error) || chunk.promptFeedback?.blockReason) {
      throw new Error(chunk.error?.message || "Gemini blocked the prompt: " + chunk.promptFeedback.blockReason);
    }
    if (chunk.candidates?.[0]?.finishReason) stopReason = chunk.candidates[0].finishReason;
    if (chunk.usageMetadata) {
      const um = chunk.usageMetadata;
      const thoughts = um.thoughtsTokenCount ?? 0;
      const cand = um.candidatesTokenCount ?? 0;
      writer.setUsage(um.promptTokenCount, cand + thoughts, {
        cachedTokens: um.cachedContentTokenCount ?? null,
        reasoningTokens: thoughts || null,
      });
    }
    for (const part of chunk.candidates?.[0]?.content?.parts ?? []) {
      const sig = part.thoughtSignature || part.thought_signature || "";
      if (part.thought && part.text) {
        if (sig) lastThoughtSig = sig;
        writer.reasoningDelta(part.text);
      } else if (part.text) {
        writer.textDelta(part.text);
      } else if (part.functionCall || part.function_call) {
        const fc = part.functionCall || part.function_call;
        const cid = fc.id || ("call_" + randomUUID().slice(0, 12));
        if (sig || lastThoughtSig) {
          recordGeminiThoughtSignature(cid, sig || lastThoughtSig, providerId);
          lastThoughtSig = "";
        }
        writer.toolDelta(callIndex++, cid, fc.name, JSON.stringify(fc.args ?? {}));
      } else if (part.executableCode && typeof part.executableCode === "object") {
        const lang = String(part.executableCode.language || "").toLowerCase();
        const code = String(part.executableCode.code || "");
        if (code) writer.textDelta("```" + lang + "\n" + code + "\n```\n");
      } else if (part.codeExecutionResult && typeof part.codeExecutionResult === "object") {
        const outText = String(part.codeExecutionResult.output || "");
        if (outText) writer.textDelta(`\n[Code execution (${part.codeExecutionResult.outcome || "OK"})]:\n${outText}\n`);
      } else if (sig) {
        lastThoughtSig = sig;
      }
    }
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const data = mode.data;
    for (const item of Array.isArray(data) ? data : [data]) handle(item);
    if (!stopReason) throw new Error("Gemini response ended before completion");
    writer.finish(stopReason);
    return;
  }
  for await (const ev of parseSse(mode.body)) {
    if (ev.data === "[DONE]") continue;
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    handle(chunk);
  }
  if (!stopReason) throw new Error("Gemini stream ended before completion");
  writer.finish(stopReason);
}

export async function pipeChatToAnthropic(upstream, res, model, stream = true, opts = {}) {
  const writer = new AnthropicSseWriter(res, model, stream, opts);
  const providerId = opts?.providerId || "";
  let stopReason = "end_turn";
  const applyChatUsage = (u) => {
    if (!u) return;
    const cacheRead = u.prompt_tokens_details?.cached_tokens ?? u.prompt_cache_hit_tokens ?? 0;
    writer.setUsage(u.prompt_tokens ?? writer.totalInputTokens, u.completion_tokens ?? writer.outputTokens, {cacheRead});
    writer.start();
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const data = mode.data;
    if (isStructuredErrorValue(data.error) || !data.choices?.[0]?.message) throw new Error(data.error?.message || "Upstream returned no completion");
    if (data.usage) applyChatUsage(data.usage);
    else { writer.start(0); writer.outputTokens = 1; }
    const msg = data.choices?.[0]?.message;
    const reason = extractChatReasoning(msg);
    if (reason) writer.thinkingDelta(reason);
    if (msg?.content) writer.textDelta(typeof msg.content === "string" ? msg.content : textOfContent(msg.content));
    else if (msg?.refusal) writer.textDelta(msg.refusal);
    for (const [i, tc] of (msg?.tool_calls ?? []).entries()) {
      const emittedId = writer.toolDelta(i, tc.id, tc.function?.name, tc.function?.arguments ?? "{}");
      const gSig = tc.extra_content?.google?.thought_signature;
      if (gSig) recordGeminiThoughtSignature(emittedId, gSig, providerId);
      writer.closeTool(i);
    }
    const fr = data.choices?.[0]?.finish_reason;
    writer.finish(fr === "length" ? "max_tokens" : fr === "content_filter" ? "refusal" : fr === "tool_calls" ? "tool_use" : "end_turn");
    return;
  }
  let completed = false;
  for await (const ev of parseSse(mode.body)) {
    if (ev.data === "[DONE]") { completed = true; break; }
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    if (chunk.usage) applyChatUsage(chunk.usage);
    const choice = chunk.choices?.[0];
    if (!choice) continue;
    if (choice.finish_reason) completed = true;
    if (choice.finish_reason === "length") stopReason = "max_tokens";
    else if (choice.finish_reason === "tool_calls") stopReason = "tool_use";
    else if (choice.finish_reason === "content_filter") stopReason = "refusal";
    const delta = choice.delta || choice.message;
    if (!delta) continue;
    const reason = extractChatReasoning(delta);
    if (reason) writer.thinkingDelta(reason);
    if (delta.content) writer.textDelta(typeof delta.content === "string" ? delta.content : textOfContent(delta.content));
    else if (delta.refusal) writer.textDelta(delta.refusal);
    if (Array.isArray(delta.tool_calls)) {
      for (const tc of delta.tool_calls) {
        const emittedId = writer.toolDelta(tc.index ?? 0, tc.id, tc.function?.name, tc.function?.arguments ?? "");
        const gSig = tc.extra_content?.google?.thought_signature;
        if (gSig && emittedId) recordGeminiThoughtSignature(emittedId, gSig, providerId);
      }
    }
  }
  if (!completed) throw new Error("Chat stream ended before completion");
  writer.finish(stopReason);
}

export async function pipeResponsesToAnthropic(upstream, res, model, stream = true, opts = {}) {
  const writer = new AnthropicSseWriter(res, model, stream, opts);
  const emitResponseOutput = (items) => {
    for (const [index, item] of (items ?? []).entries()) {
      if (item.type === "reasoning") writer.thinkingDelta(textOfContent(item.summary) || textOfContent(item.content));
      else if (item.type === "message") writer.textDelta(textOfContent(item.content));
      else if (item.type === "function_call") {
        writer.toolDelta(index, item.call_id, item.name, item.arguments || "{}");
        writer.closeTool(index);
      } else if (item.type === "custom_tool_call") {
        writer.toolDelta(index, item.call_id, item.name, JSON.stringify({input: item.input ?? ""}));
        writer.closeTool(index);
      }
    }
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const response = mode.data;
    if (isStructuredErrorValue(response.error) || response.status === "failed") throw new Error(response.error?.message || "Responses upstream failed");
    const u = response.usage;
    if (u) {
      writer.setUsage(u.input_tokens ?? 0, u.output_tokens ?? 0, {cacheRead: u.input_tokens_details?.cached_tokens ?? 0});
    }
    writer.start();
    emitResponseOutput(response.output);
    const incReason = response.incomplete_details?.reason === "content_filter" ? "refusal" : "max_tokens";
    writer.finish(response.status === "incomplete" ? incReason : "end_turn");
    return;
  }
  let completed = false;
  let stopReason = "end_turn";
  let sawAnyContent = false;
  const customInputs = new Map();
  for await (const ev of parseSse(mode.body)) {
    if (ev.data === "[DONE]") continue;
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    const type = chunk.type || ev.event;
    if (type === "response.created") writer.start();
    else if (type === "response.reasoning_summary_text.delta" || type === "response.reasoning_text.delta") {
      if (chunk.delta) { sawAnyContent = true; writer.thinkingDelta(chunk.delta); }
    } else if (type === "response.output_text.delta" || type === "response.refusal.delta") {
      if (chunk.delta) { sawAnyContent = true; writer.textDelta(chunk.delta); }
    } else if (type === "response.output_item.added" && chunk.item?.type === "function_call") {
      sawAnyContent = true;
      writer.toolDelta(chunk.output_index, chunk.item.call_id, chunk.item.name, "");
    } else if (type === "response.output_item.added" && chunk.item?.type === "custom_tool_call") {
      sawAnyContent = true;
      customInputs.set(chunk.output_index, {callId: chunk.item.call_id, name: chunk.item.name, text: ""});
    } else if (type === "response.function_call_arguments.delta") {
      sawAnyContent = true;
      writer.toolDelta(chunk.output_index, null, null, chunk.delta);
    } else if (type === "response.custom_tool_call_input.delta") {
      const ci = customInputs.get(chunk.output_index);
      if (ci && chunk.delta) ci.text += chunk.delta;
    } else if (type === "response.output_item.done" && chunk.item?.type === "function_call") {
      sawAnyContent = true;
      const existing = writer.toolBlocks.get(chunk.output_index);
      if (!existing || !existing.json) {
        writer.toolDelta(chunk.output_index, chunk.item.call_id, chunk.item.name, chunk.item.arguments || "{}");
      }
      writer.closeTool(chunk.output_index);
    } else if (type === "response.output_item.done" && chunk.item?.type === "custom_tool_call") {
      sawAnyContent = true;
      const ci = customInputs.get(chunk.output_index);
      const rawInput = chunk.item.input ?? ci?.text ?? "";
      writer.toolDelta(chunk.output_index, chunk.item.call_id || ci?.callId, chunk.item.name || ci?.name, JSON.stringify({input: rawInput}));
      writer.closeTool(chunk.output_index);
      customInputs.delete(chunk.output_index);
    } else if (type === "response.output_item.done" && chunk.item?.type === "message" && !sawAnyContent) {
      const t = textOfContent(chunk.item.content);
      if (t) { sawAnyContent = true; writer.textDelta(t); }
    } else if (type === "response.completed" || type === "response.incomplete") {
      completed = true;
      if (!sawAnyContent && Array.isArray(chunk.response?.output)) {
        emitResponseOutput(chunk.response.output);
      }
      stopReason = type === "response.incomplete"
        ? (chunk.response?.incomplete_details?.reason === "content_filter" ? "refusal" : "max_tokens")
        : "end_turn";
      const u = chunk.response?.usage;
      if (u) {
        writer.setUsage(u.input_tokens ?? writer.totalInputTokens, u.output_tokens ?? writer.outputTokens, {
          cacheRead: u.input_tokens_details?.cached_tokens ?? 0,
        });
      }
    }
  }
  if (!completed) throw new Error("Responses stream ended before completion");
  writer.finish(stopReason);
}

export async function pipeGeminiToAnthropic(upstream, res, model, stream = true, opts = {}) {
  const writer = new AnthropicSseWriter(res, model, stream, opts);
  const providerId = opts?.providerId || "";
  let callIndex = 0;
  let stopReason = "end_turn";
  let completed = false;
  let lastThoughtSig = "";
  const handle = (rawChunk) => {
    const chunk = rawChunk?.response && typeof rawChunk.response === "object" ? rawChunk.response : rawChunk;
    if (!chunk || typeof chunk !== "object") return;
    if (isStructuredErrorValue(chunk.error) || chunk.promptFeedback?.blockReason) {
      throw new Error(chunk.error?.message || "Gemini blocked the prompt: " + chunk.promptFeedback.blockReason);
    }
    if (chunk.usageMetadata) {
      const um = chunk.usageMetadata;
      const outTok = (um.candidatesTokenCount ?? 0) + (um.thoughtsTokenCount ?? 0);
      writer.setUsage(um.promptTokenCount ?? writer.totalInputTokens, outTok || writer.outputTokens, {
        cacheRead: um.cachedContentTokenCount ?? 0,
      });
      writer.start();
    }
    const cand = chunk.candidates?.[0];
    if (cand?.finishReason) completed = true;
    if (cand?.finishReason === "MAX_TOKENS") stopReason = "max_tokens";
    else if (["SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION"].includes(cand?.finishReason)) stopReason = "refusal";
    for (const part of cand?.content?.parts ?? []) {
      const sig = part.thoughtSignature || part.thought_signature || "";
      if (part.thought && part.text) {
        if (sig) lastThoughtSig = sig;
        writer.thinkingDelta(part.text);
      } else if (part.text) {
        writer.textDelta(part.text);
      } else if (part.functionCall || part.function_call) {
        const fc = part.functionCall || part.function_call;
        const slot = callIndex++;
        const emittedId = writer.toolDelta(slot, fc.id || ("toolu_" + randomUUID().slice(0, 12)), fc.name, JSON.stringify(fc.args ?? {}));
        if (sig || lastThoughtSig) {
          recordGeminiThoughtSignature(emittedId, sig || lastThoughtSig, providerId);
          lastThoughtSig = "";
        }
        writer.closeTool(slot);
      } else if (part.executableCode && typeof part.executableCode === "object") {
        const lang = String(part.executableCode.language || "").toLowerCase();
        const code = String(part.executableCode.code || "");
        if (code) writer.textDelta("```" + lang + "\n" + code + "\n```\n");
      } else if (part.codeExecutionResult && typeof part.codeExecutionResult === "object") {
        const outText = String(part.codeExecutionResult.output || "");
        if (outText) writer.textDelta(`\n[Code execution (${part.codeExecutionResult.outcome || "OK"})]:\n${outText}\n`);
      } else if (sig) {
        lastThoughtSig = sig;
      }
    }
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const data = mode.data;
    for (const item of Array.isArray(data) ? data : [data]) handle(item);
    if (!completed) throw new Error("Gemini response ended before completion");
    writer.finish(stopReason);
    return;
  }
  for await (const ev of parseSse(mode.body)) {
    if (ev.data === "[DONE]") continue;
    let chunk;
    try { chunk = JSON.parse(ev.data); } catch { continue; }
    handle(chunk);
  }
  if (!completed) throw new Error("Gemini stream ended before completion");
  writer.finish(stopReason);
}

function normalizeChatTool(tool) {
  if (!tool || typeof tool !== "object") return null;
  if (tool.type === "function" && tool.function?.name) {
    return {type: "function", name: tool.function.name, description: tool.function.description ?? "", parameters: tool.function.parameters ?? {type: "object", properties: {}}};
  }
  if ((!tool.type || tool.type === "function") && typeof tool.name === "string" && tool.name.trim()) {
    return {
      type: "function",
      name: tool.name.trim(),
      description: tool.description ?? "",
      parameters: tool.parameters ?? tool.input_schema ?? tool.inputSchema ?? {type: "object", properties: {}},
    };
  }
  return null;
}

export function chatToResponsesRequest(body, opts = {}) {
  if (!Array.isArray(body.messages)) throw new Error("Chat messages must be an array");
  if (body.n != null && body.n !== 1) throw new Error("Cross-protocol requests support one completion at a time");
  const input = [];
  let synthSeq = 0;
  for (const message of body.messages) {
    if (!message || typeof message !== "object") continue;
    if (message.role === "tool" || message.role === "function") {
      const cid = message.tool_call_id || ("call_fn_" + (++synthSeq));
      const out = typeof message.content === "string"
        ? message.content
        : Array.isArray(message.content)
          ? message.content.map(part => {
            if (typeof part === "string") return {type: "input_text", text: part};
            if (part?.type === "image_url") {
              const url = typeof part.image_url === "string" ? part.image_url : part.image_url?.url;
              return url ? {type: "input_image", image_url: url} : {type: "input_text", text: ""};
            }
            if (part?.type === "file" && (part.file?.file_data || part.file?.file_url)) {
              return part.file.file_data
                ? {type: "input_file", filename: part.file.filename || "document", file_data: part.file.file_data}
                : {type: "input_file", file_url: part.file.file_url};
            }
            return {type: "input_text", text: part?.text ?? JSON.stringify(part ?? "")};
          })
          : textOfContent(message.content);
      input.push({type: "function_call_output", call_id: cid, output: out});
      continue;
    }
    if (!["system", "developer", "user", "assistant"].includes(message.role)) throw new Error("Unsupported chat role");
    const reasonText = extractChatReasoning(message);
    if (message.role === "assistant" && reasonText) {
      input.push({type: "reasoning", summary: [{type: "summary_text", text: reasonText}]});
    }
    const parts = typeof message.content === "string"
      ? (message.content ? [{type: "text", text: message.content}] : [])
      : (Array.isArray(message.content) ? message.content : []);
    const content = parts.map(part => {
      if (typeof part === "string") return {type: message.role === "assistant" ? "output_text" : "input_text", text: part};
      if (part?.type === "image_url") {
        const url = typeof part.image_url === "string" ? part.image_url : part.image_url?.url;
        if (url) return {type: "input_image", image_url: url};
        return {type: "input_text", text: ""};
      }
      if (part?.type === "file" && (part.file?.file_data || part.file?.file_url)) {
        return part.file.file_data
          ? {type: "input_file", filename: part.file.filename || "document", file_data: part.file.file_data}
          : {type: "input_file", file_url: part.file.file_url};
      }
      if (part?.type === "refusal") return {type: "output_text", text: part.refusal ?? part.text ?? ""};
      if (part?.type === "text" || part?.type === "input_text" || part?.type === "output_text") {
        return {type: message.role === "assistant" ? "output_text" : "input_text", text: part.text ?? ""};
      }
      return {type: message.role === "assistant" ? "output_text" : "input_text", text: JSON.stringify(part ?? "")};
    }).filter(p => (p.type !== "input_text" && p.type !== "output_text") || p.text !== "");
    if (content.length) input.push({type: "message", role: message.role, content});
    if (message.function_call?.name) {
      input.push({type: "function_call", call_id: "call_fn_" + (++synthSeq), name: message.function_call.name, arguments: message.function_call.arguments || "{}"});
    }
    for (const call of message.tool_calls ?? []) {
      if (!call?.function?.name) continue;
      const cid = call.id || ("call_ct_" + (++synthSeq));
      const gSig = call.extra_content?.google?.thought_signature;
      if (gSig) recordGeminiThoughtSignature(cid, gSig, opts?.providerId || "");
      input.push({type: "function_call", call_id: cid, name: call.function.name, arguments: call.function.arguments || "{}"});
    }
  }
  const rawTools = Array.isArray(body.tools) ? body.tools.map(normalizeChatTool).filter(Boolean) : [];
  const nameTable = opts?.toolNameMap instanceof Map ? createToolNameTable(rawTools, {maxLen: 64, allowDot: false}) : null;
  if (nameTable) {
    for (const [wire, orig] of nameTable.fromWire.entries()) opts.toolNameMap.set(wire, orig);
  }
  const encName = (n) => (nameTable ? nameTable.encode(n) : n);
  const result = {model: body.model, input: repairResponsesInput(input.map(it => it.type === "function_call" ? {...it, name: encName(it.name)} : it)), stream: true};
  const cacheKey = body.prompt_cache_key || opts?.sessionId;
  if (cacheKey) result.prompt_cache_key = String(cacheKey).slice(0, 64);
  if (rawTools.length) {
    result.tools = rawTools.map(t => ({...t, name: encName(t.name)}));
  }
  if (typeof body.tool_choice === "string") result.tool_choice = body.tool_choice;
  else if (body.tool_choice?.function?.name) result.tool_choice = {type: "function", name: encName(body.tool_choice.function.name)};
  else if (body.tool_choice?.type === "function" && body.tool_choice?.name) result.tool_choice = {type: "function", name: encName(body.tool_choice.name)};
  if (body.parallel_tool_calls != null) result.parallel_tool_calls = body.parallel_tool_calls;
  if (body.max_completion_tokens != null || body.max_tokens != null) result.max_output_tokens = body.max_completion_tokens ?? body.max_tokens;
  if (body.temperature != null) result.temperature = body.temperature;
  if (body.top_p != null) result.top_p = body.top_p;
  if (body.stop != null) result.stop = body.stop;
  if (body.reasoning_effort) result.reasoning = {effort: body.reasoning_effort, summary: "auto"};
  if (typeof body.service_tier === "string" && body.service_tier.trim()) result.service_tier = body.service_tier.trim();
  if (body.response_format) result.text = {format: body.response_format.type === "json_schema"
    ? {type: "json_schema", ...body.response_format.json_schema} : body.response_format};
  return result;
}

const geminiSchemaCounts = ["minItems", "maxItems", "minLength", "maxLength", "minProperties", "maxProperties"];

function normalizeGeminiSchema(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return value;
  const schema = {...value};
  if (typeof schema.type === "string") schema.type = schema.type.toLowerCase();
  // Gemini 的 protobuf JSON 将 int64 编成字符串，JSON Schema 要求这些约束是非负整数。
  for (const key of geminiSchemaCounts) {
    if (typeof schema[key] !== "string") continue;
    const count = Number(schema[key]);
    if (!/^\d+$/.test(schema[key]) || !Number.isSafeInteger(count)) throw new Error("Invalid Gemini schema " + key);
    schema[key] = count;
  }
  for (const key of ["properties", "$defs", "definitions", "patternProperties"]) {
    const children = schema[key];
    if (children && typeof children === "object") {
      schema[key] = Object.fromEntries(Object.entries(children).map(([name, child]) => [name, normalizeGeminiSchema(child)]));
    }
  }
  for (const key of ["items", "additionalProperties", "not", "anyOf", "oneOf", "allOf", "prefixItems"]) {
    if (key in schema) schema[key] = Array.isArray(schema[key]) ? schema[key].map(normalizeGeminiSchema) : normalizeGeminiSchema(schema[key]);
  }
  return schema;
}

export function geminiToResponsesRequest(body, model, opts = {}) {
  if (!Array.isArray(body.contents)) throw new Error("Gemini contents must be an array");
  const input = [];
  const calls = new Map();
  let syntheticCallSeq = 0;
  for (const content of body.contents) {
    if (!content || typeof content !== "object") continue;
    const role = content.role === "model" ? "assistant" : "user";
    for (const part of content.parts ?? []) {
      if (!part || typeof part !== "object") continue;
      const fnCall = part.functionCall || part.function_call;
      const fnResp = part.functionResponse || part.function_response;
      const execCode = part.executableCode || part.executable_code;
      const codeRes = part.codeExecutionResult || part.code_execution_result;
      if (fnCall) {
        // 确定性生成缺失的历史工具调用 ID，避免每轮随机 UUID 破坏上游 Prompt Cache 前缀匹配
        const id = fnCall.id || ("call_gem_" + (++syntheticCallSeq));
        const inSig = part.thoughtSignature || part.thought_signature || "";
        if (inSig && inSig !== GEMINI_SKIP_THOUGHT_SIG && inSig !== GEMINI_SKIP_THOUGHT_SIG_B64 && !lookupGeminiThoughtSignature(id, opts?.providerId || "")) {
          recordGeminiThoughtSignature(id, inSig, opts?.providerId || "");
        }
        const pending = calls.get(fnCall.name) || [];
        pending.push(id); calls.set(fnCall.name, pending);
        input.push({type: "function_call", call_id: id, name: fnCall.name, arguments: JSON.stringify(fnCall.args ?? {})});
      } else if (fnResp) {
        const pending = calls.get(fnResp.name) || [];
        const id = fnResp.id || pending[0];
        const text = JSON.stringify(fnResp.response ?? {});
        if (!id) {
          // Graceful fallback for compacted/truncated histories where the original functionCall was pruned.
          input.push({type: "message", role: "user", content: [{type: "input_text", text: `[Tool result (${fnResp.name || "tool"})]: ${text}`}]});
          continue;
        }
        const index = pending.indexOf(id);
        if (index >= 0) pending.splice(index, 1);
        const extraParts = Array.isArray(fnResp.parts) ? fnResp.parts.map(p => (typeof p?.text === "string" ? {type: "input_text", text: p.text} : inputFromGeminiMedia(p))) : [];
        const output = extraParts.length ? [{type: "input_text", text}, ...extraParts] : text;
        input.push({type: "function_call_output", call_id: id, output});
      } else if (part.inlineData || part.inline_data || part.fileData || part.file_data) {
        input.push({type: "message", role, content: [inputFromGeminiMedia(part)]});
      } else if (typeof part.text === "string") {
        if (!part.thought && part.text.length > 0) {
          input.push({type: "message", role, content: [{type: role === "assistant" ? "output_text" : "input_text", text: part.text}]});
        }
      } else if (execCode && typeof execCode === "object") {
        const lang = String(execCode.language || "").toLowerCase();
        const code = String(execCode.code || "");
        if (code) input.push({type: "message", role, content: [{type: role === "assistant" ? "output_text" : "input_text", text: "```" + lang + "\n" + code + "\n```"}]});
      } else if (codeRes && typeof codeRes === "object") {
        const outcome = String(codeRes.outcome || "OUTCOME_OK");
        const outText = String(codeRes.output || "");
        input.push({type: "message", role, content: [{type: role === "assistant" ? "output_text" : "input_text", text: `[Code execution (${outcome})]: ${outText}`}]});
      } else if (part.thought || part.thoughtSignature || part.thought_signature || Object.keys(part).length === 0) {
        // Ignore Gemini-only thought/signature-only metadata parts on cross-protocol upstreams.
        continue;
      } else {
        input.push({type: "message", role, content: [{type: role === "assistant" ? "output_text" : "input_text", text: JSON.stringify(part)}]});
      }
    }
  }
  const config = body.generationConfig || body.generation_config || {};
  const candCount = config.candidateCount ?? config.candidate_count;
  if (candCount != null && candCount !== 1) throw new Error("Cross-protocol requests support one candidate at a time");
  const result = {model, input, stream: true};
  if (opts?.sessionId) result.prompt_cache_key = String(opts.sessionId).slice(0, 64);
  const sysInstr = body.systemInstruction || body.system_instruction;
  const system = (sysInstr?.parts ?? []).map(part => part.text || "").join("\n");
  if (system) result.instructions = system;
  let mappedTools = (body.tools ?? []).flatMap(tool => {
    // Gracefully skip Gemini-native non-function tool declarations (e.g. googleSearch, urlContext, codeExecution)
    const decls = tool?.functionDeclarations || tool?.function_declarations;
    if (!tool || !Array.isArray(decls)) return [];
    return decls.map(fn => ({
      type: "function",
      name: fn.name,
      description: fn.description || "",
      parameters: normalizeGeminiSchema(fn.parametersJsonSchema ?? fn.parameters_json_schema ?? fn.parameters ?? {type: "object", properties: {}}),
    }));
  });
  const calling = (body.toolConfig || body.tool_config)?.functionCallingConfig || (body.toolConfig || body.tool_config)?.function_calling_config;
  const allowedFns = calling?.allowedFunctionNames || calling?.allowed_function_names;
  if (allowedFns?.length) mappedTools = mappedTools.filter(tool => allowedFns.includes(tool.name));
  const nameTable = opts?.toolNameMap instanceof Map ? createToolNameTable(mappedTools, {maxLen: 64, allowDot: false}) : null;
  if (nameTable) {
    for (const [wire, orig] of nameTable.fromWire.entries()) opts.toolNameMap.set(wire, orig);
  }
  const encName = (n) => (nameTable ? nameTable.encode(n) : n);
  result.input = repairResponsesInput(result.input.map(it => it.type === "function_call" ? {...it, name: encName(it.name)} : it));
  if (mappedTools.length) {
    result.tools = mappedTools.map(t => ({...t, name: encName(t.name)}));
    if (calling?.mode === "NONE") result.tool_choice = "none";
    else if (calling?.mode === "ANY") result.tool_choice = "required";
    else if (calling?.mode === "AUTO") result.tool_choice = "auto";
  }
  const maxOut = config.maxOutputTokens ?? config.max_output_tokens;
  const topP = config.topP ?? config.top_p;
  const stopSeqs = config.stopSequences ?? config.stop_sequences;
  const respMime = config.responseMimeType ?? config.response_mime_type;
  const respSchema = config.responseSchema ?? config.response_schema ?? config.responseJsonSchema ?? config.response_json_schema;
  const thinkCfg = config.thinkingConfig ?? config.thinking_config;
  if (maxOut != null) result.max_output_tokens = maxOut;
  if (config.temperature != null) result.temperature = config.temperature;
  if (topP != null) result.top_p = topP;
  if (stopSeqs) result.stop = stopSeqs;
  if (thinkCfg && typeof thinkCfg === "object") {
    const level = thinkCfg.thinkingLevel ?? thinkCfg.thinking_level;
    const budget = thinkCfg.thinkingBudget ?? thinkCfg.thinking_budget;
    if (typeof level === "string" && level.trim()) {
      result.reasoning = {effort: level.trim().toLowerCase(), summary: "auto"};
    } else if (budget != null && Number.isFinite(Number(budget))) {
      const b = Number(budget);
      if (b === 0) result.reasoning = {effort: "none"};
      else result.reasoning = {effort: b < 0 ? "medium" : effortFromBudget(b), summary: "auto"};
    }
  }
  if (respMime === "application/json") result.text = {format: respSchema
    ? {type: "json_schema", name: "response", schema: normalizeGeminiSchema(respSchema)} : {type: "json_object"}};
  return result;
}

/** 复用上游流解析，向第三方 CLI 返回其实际使用的 Chat 或 Gemini 协议。 */
export class CompatibleResponseWriter {
  constructor(res, model, protocol, stream, opts = {}) {
    this.res = res; this.model = model; this.protocol = protocol; this.stream = stream;
    this.namespaceMap = opts?.namespaceMap instanceof Map ? opts.namespaceMap : new Map();
    this.toolNameMap = opts?.toolNameMap instanceof Map ? opts.toolNameMap : new Map();
    this.id = (protocol === "openai-chat" ? "chatcmpl-" : "resp_") + randomUUID().replaceAll("-", "").slice(0, 20);
    this.created = Math.floor(Date.now() / 1000);
    this.text = ""; this.thought = ""; this.calls = new Map(); this.started = false; this.sentRole = false;
    this.inputTokens = 0; this.outputTokens = 0; this.cachedTokens = 0; this.reasoningTokens = 0; this.bytes = 0;
  }
  decodeName(rawName) {
    if (!rawName) return "";
    if (this.toolNameMap.has(rawName)) return this.toolNameMap.get(rawName);
    const mapped = this.namespaceMap.get(rawName);
    if (!mapped) return rawName;
    return mapped.namespace ? `${mapped.namespace}__${mapped.name}` : mapped.name;
  }
  account(text) {
    this.bytes += Buffer.byteLength(text || "");
    if (this.bytes > 16 * 1024 * 1024 || this.res.writableLength > 16 * 1024 * 1024) throw new Error("Model response exceeded the transport limit");
  }
  emit(data) {
    if (!this.stream) return;
    if (!this.started) {
      startProviderStream(this.res);
      this.started = true;
    }
    this.res.write("data: " + JSON.stringify(data) + "\n\n");
  }
  chat(delta, finishReason = null) {
    const d = (!this.sentRole && finishReason === null) ? {role: "assistant", ...delta} : delta;
    if (!this.sentRole && finishReason === null) this.sentRole = true;
    this.emit({id: this.id, object: "chat.completion.chunk", created: this.created, model: this.model,
      choices: [{index: 0, delta: d, finish_reason: finishReason}]});
  }
  geminiChunk(parts, finishReason = null, usageMetadata = null) {
    const cand = {index: 0, content: {role: "model", parts}};
    if (finishReason) cand.finishReason = finishReason;
    const payload = {candidates: [cand], modelVersion: this.model, responseId: this.id};
    if (usageMetadata) payload.usageMetadata = usageMetadata;
    this.emit(payload);
  }
  textDelta(delta) {
    if (!delta) return;
    this.account(delta); this.text += delta;
    if (this.protocol === "openai-chat") this.chat({content: delta});
    else this.geminiChunk([{text: delta}]);
  }
  reasoningDelta(delta) {
    if (!delta) return;
    this.account(delta); this.thought += delta;
    if (this.protocol === "openai-chat") this.chat({reasoning_content: delta});
    else this.geminiChunk([{text: delta, thought: true}]);
  }
  toolDelta(slot, id, name, delta) {
    this.account(delta);
    const decoded = this.decodeName(name);
    let call = this.calls.get(slot);
    if (!call) {
      call = {index: this.calls.size, id: id || "call_" + randomUUID().replaceAll("-", "").slice(0, 14), name: decoded, arguments: "", bufferedArgs: "", headerSent: false};
      this.calls.set(slot, call);
    } else {
      if (id && !call.id) call.id = id;
      if (decoded && !call.name) call.name = decoded;
    }
    if (this.protocol === "openai-chat" && call.name && !call.headerSent) {
      call.headerSent = true;
      this.chat({tool_calls: [{index: call.index, id: call.id, type: "function", function: {name: call.name, arguments: ""}}]});
      if (call.bufferedArgs) {
        this.chat({tool_calls: [{index: call.index, function: {arguments: call.bufferedArgs}}]});
        call.bufferedArgs = "";
      }
    }
    if (delta) {
      call.arguments += delta;
      if (this.protocol === "openai-chat") {
        if (call.headerSent) this.chat({tool_calls: [{index: call.index, function: {arguments: delta}}]});
        else call.bufferedArgs += delta;
      }
    }
  }
  setToolSignature(slot, sig) {
    if (!sig || typeof sig !== "string") return;
    const call = this.calls.get(slot);
    if (call && !call.signature && isStrictStandardBase64(sig)) call.signature = sig;
  }
  setUsage(input, output, {cachedTokens = null, reasoningTokens = null} = {}) {
    if (input != null) this.inputTokens = input;
    if (output != null) this.outputTokens = output;
    if (cachedTokens != null && cachedTokens > 0) this.cachedTokens = cachedTokens;
    if (reasoningTokens != null && reasoningTokens > 0) this.reasoningTokens = reasoningTokens;
  }
  finish(stopReason = "stop") {
    const limited = ["length", "max_tokens", "MAX_TOKENS"].includes(stopReason);
    const filtered = ["content_filter", "refusal", "SAFETY", "RECITATION", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII"].includes(stopReason);
    if (this.protocol === "openai-chat") {
      const validCalls = [...this.calls.values()].filter(c => c.name);
      if (this.stream) {
        for (const call of validCalls) {
          if (!call.headerSent) {
            call.headerSent = true;
            this.chat({tool_calls: [{index: call.index, id: call.id, type: "function", function: {name: call.name, arguments: call.bufferedArgs || ""}}]});
            call.bufferedArgs = "";
          }
        }
      }
      const reason = limited ? "length" : filtered ? "content_filter" : validCalls.length ? "tool_calls" : "stop";
      const usage = {
        prompt_tokens: this.inputTokens,
        completion_tokens: this.outputTokens,
        total_tokens: this.inputTokens + this.outputTokens,
        ...(this.cachedTokens > 0 ? {prompt_tokens_details: {cached_tokens: this.cachedTokens}} : {}),
        ...(this.reasoningTokens > 0 ? {completion_tokens_details: {reasoning_tokens: this.reasoningTokens}} : {}),
      };
      if (this.stream) {
        if (!this.sentRole) this.chat({content: ""});
        this.chat({}, reason);
        this.emit({id: this.id, object: "chat.completion.chunk", created: this.created, model: this.model, choices: [], usage});
        this.res.end("data: [DONE]\n\n");
        return;
      }
      const message = {role: "assistant", content: this.text || null};
      if (this.thought) message.reasoning_content = this.thought;
      if (validCalls.length) message.tool_calls = validCalls.map(call => ({id: call.id, type: "function", function: {name: call.name, arguments: safeParseToolJson(call.arguments).json}}));
      this.res.writeHead(200, {"Content-Type": "application/json"});
      this.res.end(JSON.stringify({id: this.id, object: "chat.completion", created: this.created, model: this.model, choices: [{index: 0, message, finish_reason: reason}], usage}));
    } else {
      const parts = [];
      if (!this.stream && this.thought) parts.push({text: this.thought, thought: true});
      if (!this.stream && this.text) parts.push({text: this.text});
      for (const call of this.calls.values()) {
        if (!call.name) continue;
        parts.push({
          functionCall: {id: call.id, name: call.name, args: safeParseToolJson(call.arguments).obj},
          ...(call.signature ? {thoughtSignature: call.signature} : {}),
        });
      }
      const candOut = this.reasoningTokens > 0 && this.outputTokens >= this.reasoningTokens
        ? (this.outputTokens - this.reasoningTokens)
        : this.outputTokens;
      const usageMetadata = {
        promptTokenCount: this.inputTokens,
        candidatesTokenCount: candOut,
        ...(this.cachedTokens > 0 ? {cachedContentTokenCount: this.cachedTokens} : {}),
        ...(this.reasoningTokens > 0 ? {thoughtsTokenCount: this.reasoningTokens} : {}),
        totalTokenCount: this.inputTokens + this.outputTokens,
      };
      const finishReason = limited ? "MAX_TOKENS" : filtered ? "SAFETY" : "STOP";
      const data = {candidates: [{index: 0, content: {role: "model", parts}, finishReason}], usageMetadata, modelVersion: this.model, responseId: this.id};
      if (this.stream) { this.emit(data); this.res.end(); }
      else { this.res.writeHead(200, {"Content-Type": "application/json"}); this.res.end(JSON.stringify(data)); }
    }
  }
}

export async function pipeResponsesToCompatible(upstream, writer) {
  const applyRespUsage = (u) => {
    if (!u) return;
    writer.setUsage(u.input_tokens, u.output_tokens, {
      cachedTokens: u.input_tokens_details?.cached_tokens ?? null,
      reasoningTokens: u.output_tokens_details?.reasoning_tokens ?? null,
    });
  };
  const emitOutputItems = (items) => {
    for (const [index, item] of (items ?? []).entries()) {
      if (item.type === "message") writer.textDelta(textOfContent(item.content));
      else if (item.type === "reasoning") writer.reasoningDelta(textOfContent(item.summary) || textOfContent(item.content));
      else if (item.type === "function_call") writer.toolDelta(index, item.call_id, item.name, item.arguments || "{}");
      else if (item.type === "custom_tool_call") writer.toolDelta(index, item.call_id, item.name, JSON.stringify({input: item.input ?? ""}));
    }
  };
  const mode = await readUpstreamMode(upstream);
  if (!mode.isSse) {
    const response = mode.data;
    if (isStructuredErrorValue(response.error) || response.status === "failed") throw new Error(response.error?.message || "Model response failed");
    emitOutputItems(response.output);
    applyRespUsage(response.usage);
    const incReason = response.incomplete_details?.reason === "content_filter" ? "content_filter" : "length";
    writer.finish(response.status === "incomplete" ? incReason : "stop");
    return;
  }
  let completed = false;
  let sawAnyContent = false;
  const customInputs = new Map();
  for await (const event of parseSse(mode.body)) {
    if (event.data === "[DONE]") continue;
    let chunk;
    try { chunk = JSON.parse(event.data); } catch { continue; }
    const type = chunk.type || event.event;
    if (type === "response.output_text.delta" || type === "response.refusal.delta") {
      if (chunk.delta) { sawAnyContent = true; writer.textDelta(chunk.delta); }
    } else if (type === "response.reasoning_summary_text.delta" || type === "response.reasoning_text.delta") {
      if (chunk.delta) { sawAnyContent = true; writer.reasoningDelta(chunk.delta); }
    } else if (type === "response.output_item.added" && chunk.item?.type === "function_call") {
      sawAnyContent = true;
      writer.toolDelta(chunk.output_index, chunk.item.call_id, chunk.item.name, "");
    } else if (type === "response.output_item.added" && chunk.item?.type === "custom_tool_call") {
      sawAnyContent = true;
      customInputs.set(chunk.output_index, {callId: chunk.item.call_id, name: chunk.item.name, text: ""});
    } else if (type === "response.function_call_arguments.delta") {
      sawAnyContent = true;
      writer.toolDelta(chunk.output_index, null, null, chunk.delta);
    } else if (type === "response.custom_tool_call_input.delta") {
      const ci = customInputs.get(chunk.output_index);
      if (ci && chunk.delta) ci.text += chunk.delta;
    } else if (type === "response.output_item.done" && chunk.item?.type === "function_call") {
      sawAnyContent = true;
      const existing = writer.calls.get(chunk.output_index);
      if (!existing?.arguments) writer.toolDelta(chunk.output_index, chunk.item.call_id, chunk.item.name, chunk.item.arguments || "{}");
    } else if (type === "response.output_item.done" && chunk.item?.type === "custom_tool_call") {
      sawAnyContent = true;
      const ci = customInputs.get(chunk.output_index);
      const rawInput = chunk.item.input ?? ci?.text ?? "";
      writer.toolDelta(chunk.output_index, chunk.item.call_id || ci?.callId, chunk.item.name || ci?.name, JSON.stringify({input: rawInput}));
      customInputs.delete(chunk.output_index);
    } else if (type === "response.output_item.done" && chunk.item?.type === "message" && !sawAnyContent) {
      const t = textOfContent(chunk.item.content);
      if (t) { sawAnyContent = true; writer.textDelta(t); }
    } else if (type === "response.completed" || type === "response.incomplete") {
      if (!sawAnyContent && Array.isArray(chunk.response?.output)) {
        emitOutputItems(chunk.response.output);
      }
      applyRespUsage(chunk.response?.usage);
      const incReason = chunk.response?.incomplete_details?.reason === "content_filter" ? "content_filter" : "length";
      writer.finish(type === "response.incomplete" ? incReason : "stop");
      completed = true;
      break;
    }
  }
  if (!completed) throw new Error("Model response stream ended before completion");
}
