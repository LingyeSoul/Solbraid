import {spawn} from "node:child_process";
import {randomUUID} from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import {StringDecoder} from "node:string_decoder";

import {AcpStreamStallError} from "./acp-driver.mjs";
import {piModelEntry, unifiedGatewayModelSpecs} from "./unified-gateway-models.mjs";
import {normalizeSkillCommands, rewriteSkillCommandInvocation} from "./skill-commands.mjs";

const PI_COMMAND_TIMEOUT_MS = 30_000;
const PI_PROMPT_ACCEPT_TIMEOUT_MS = 60_000;
const PI_THINKING_LEVELS = new Set(["off", "minimal", "low", "medium", "high", "xhigh", "max"]);
const PI_TOOL_KINDS = new Map([
  ["bash", "execute"],
  ["powershell", "execute"],
  ["read", "read"],
  ["grep", "search"],
  ["find", "search"],
  ["ls", "search"],
  ["webfetch", "fetch"],
  ["write", "write"],
  ["edit", "edit"],
]);

function piToolKind(toolName) {
  return PI_TOOL_KINDS.get(String(toolName || "").toLowerCase()) || "other";
}

/** Launch-system guidance shared by every driver whose shell tool starts in the session cwd. */
export function sessionCwdGuidance(cwd) {
  return `Shell commands already run in the session working directory (${cwd}). Never prepend a redundant "cd ${cwd}" (joined with && or ;) to a command; use paths relative to that directory. Only change directory when you intentionally need another one for the rest of the command.`;
}

/**
 * Models still prepend `cd <session cwd> &&` even though Pi spawns bash in that cwd.
 * Drop only a leading cd to the session directory; any other command stays untouched.
 */
export function stripRedundantCwdCd(command, cwd) {
  const target = path.resolve(String(cwd || "."));
  let rest = String(command || "");
  for (;;) {
    const match = /^\s*cd\s+(?:--\s+)?(?:'([^']*)'|"([^"]*)"|([^\s;&|]+))\s*(?:&&|;)\s*/i.exec(rest);
    if (!match) return rest;
    const raw = String(match[1] ?? match[2] ?? match[3] ?? "").trim();
    const home = process.env.HOME || "";
    const expanded = raw.replace(/^~(?=\/|$)/, home).replace(/\$\{?HOME\}?/g, home);
    if (!expanded || path.resolve(target, expanded) !== target) return rest;
    const next = rest.slice(match[0].length);
    if (!next.trim()) return rest;
    rest = next;
  }
}

/**
 * Pi extensions cannot rewrite the transcript, but `tool_call` mutations run before the
 * shell sees the command. Generate the extension from `stripRedundantCwdCd` so the
 * driver's display sanitizer and the executed command share one implementation.
 */
export const PI_WORKDIR_EXTENSION_SOURCE = `// Managed by Solbraid: bash already starts in the session cwd, so ignore a redundant leading cd.
import path from "node:path";

${stripRedundantCwdCd.toString()}

export default function (pi) {
  pi.on("tool_call", (event, ctx) => {
    if (!event || event.toolName !== "bash") return;
    const input = event.input;
    if (!input || typeof input.command !== "string") return;
    const next = stripRedundantCwdCd(input.command, ctx?.cwd || process.cwd());
    if (next !== input.command) input.command = next;
  });
}
`;

/** Map Solbraid effort names onto Pi's native thinking-level vocabulary. */
function piThinkingLevel(value) {  const clean = String(value || "").trim().toLowerCase();
  if (!clean || clean === "none" || clean === "default" || clean === "auto") return "off";
  if (clean === "ultra") return "max";
  return PI_THINKING_LEVELS.has(clean) ? clean : "";
}

/** Concatenate ACP prompt blocks into Pi's single message plus native image blocks. */
function toPiPrompt(blocks) {
  const text = [];
  const images = [];
  for (const block of Array.isArray(blocks) ? blocks : []) {
    if (!block || typeof block !== "object") continue;
    if (block.type === "text" && typeof block.text === "string" && block.text) {
      text.push(block.text);
    } else if (block.type === "resource" && block.resource && typeof block.resource.text === "string") {
      const uri = typeof block.resource.uri === "string" ? block.resource.uri : "file";
      text.push(`<file uri="${uri.replaceAll('"', "&quot;")}">\n${block.resource.text}\n</file>`);
    } else if (block.type === "image" && typeof block.data === "string" && block.data) {
      images.push({type: "image", data: block.data, mimeType: String(block.mimeType || "image/jpeg")});
    }
  }
  return {message: text.join("\n\n") || (images.length ? "请查看图片" : ""), images};
}

function emptyUsage() {
  return {input: 0, output: 0, cacheRead: 0, cacheWrite: 0, reasoning: 0, totalTokens: 0};
}

/** Normalize one Pi usage payload (turn/message level) into cumulative counters. */
function normalizePiUsage(rawUsage) {
  if (!rawUsage || typeof rawUsage !== "object") return null;
  return {
    input: Number(rawUsage.input ?? rawUsage.inputTokens ?? 0) || 0,
    output: Number(rawUsage.output ?? rawUsage.outputTokens ?? 0) || 0,
    cacheRead: Number(rawUsage.cacheRead ?? rawUsage.cachedReadTokens ?? 0) || 0,
    cacheWrite: Number(rawUsage.cacheWrite ?? rawUsage.cachedWriteTokens ?? 0) || 0,
    reasoning: Number(rawUsage.reasoning ?? rawUsage.reasoningTokens ?? 0) || 0,
    totalTokens: Number(rawUsage.totalTokens ?? rawUsage.total ?? 0) || 0,
  };
}

/** Pi's own footer estimate: the latest assistant response's total context tokens. */
function piContextTokens(rawUsage) {
  const usage = normalizePiUsage(rawUsage);
  if (!usage) return 0;
  const total = usage.totalTokens > 0
    ? usage.totalTokens
    : usage.input + usage.output + usage.cacheRead + usage.cacheWrite;
  return Math.max(0, total);
}

/** Flatten a Pi tool result/partial payload into display text. */
function extractPiToolContentText(payload) {
  if (payload == null) return "";
  if (typeof payload === "string") return payload;
  if (Array.isArray(payload.content)) {
    const parts = [];
    for (const block of payload.content) {
      if (!block || typeof block !== "object") continue;
      if (block.type === "text" && typeof block.text === "string") parts.push(block.text);
      else if (block.type === "image") parts.push("[图片输出]");
    }
    if (parts.length) return parts.join("\n");
  }
  if (typeof payload.text === "string") return payload.text;
  return "";
}

function addUsage(target, usage) {
  if (!usage || typeof usage !== "object") return;
  for (const key of ["input", "output", "cacheRead", "cacheWrite", "reasoning", "totalTokens"]) {
    const value = Number(usage[key]);
    if (Number.isFinite(value) && value > 0) target[key] += value;
  }
}

function normalizedUsage(usage) {
  if (!usage || usage.totalTokens <= 0 && usage.input <= 0 && usage.output <= 0) return null;
  return {
    input_tokens: usage.input,
    output_tokens: usage.output,
    cache_read_tokens: usage.cacheRead,
    cache_write_tokens: usage.cacheWrite,
    thinking_tokens: usage.reasoning,
    total_tokens: usage.totalTokens || (usage.input + usage.output),
  };
}

function wireModelId(model) {
  if (!model || typeof model !== "object" || !model.id) return null;
  return model.provider ? `${model.provider}/${model.id}` : String(model.id);
}

const PI_THINKING_LABELS = {
  off: "关闭",
  minimal: "极低",
  low: "低",
  medium: "中",
  high: "高",
  xhigh: "超高",
  max: "最大",
};

/** Build the model + behavior config options surfaced to the app for a Pi session. */
function buildPiConfigOptions({currentModel, availableModels, thinkingLevel, availableThinkingLevels, steeringMode, followUpMode, autoCompactionEnabled, autoRetryEnabled}) {
  const options = [{
    id: "model",
    name: "模型",
    category: "model",
    currentValue: currentModel || "",
    options: (Array.isArray(availableModels) ? availableModels : [])
      .map(model => ({value: model.modelId, name: model.name, description: model.description}))
      .filter(option => option.value),
  }];
  const levels = Array.isArray(availableThinkingLevels) ? availableThinkingLevels.map(String).filter(Boolean) : [];
  options.push({
    id: "thought_level",
    name: "推理强度",
    category: "thought_level",
    currentValue: thinkingLevel ? String(thinkingLevel) : "",
    options: levels.map(level => ({value: String(level), name: PI_THINKING_LABELS[level] || String(level)})),
  });
  options.push(
    {
      id: "steering_mode",
      name: "引导投递模式",
      category: "behavior",
      currentValue: steeringMode || "one-at-a-time",
      options: [
        {value: "one-at-a-time", name: "逐条投递"},
        {value: "all", name: "合并投递"},
      ],
    },
    {
      id: "follow_up_mode",
      name: "排队投递模式",
      category: "behavior",
      currentValue: followUpMode || "one-at-a-time",
      options: [
        {value: "one-at-a-time", name: "逐条执行"},
        {value: "all", name: "合并执行"},
      ],
    },
    {
      id: "auto_compaction",
      name: "自动上下文压缩",
      category: "behavior",
      currentValue: autoCompactionEnabled === false ? "off" : "on",
      options: [
        {value: "on", name: "开启"},
        {value: "off", name: "关闭"},
      ],
    },
    {
      id: "auto_retry",
      name: "失败自动重试",
      category: "behavior",
      currentValue: autoRetryEnabled === false ? "off" : "on",
      options: [
        {value: "on", name: "开启"},
        {value: "off", name: "关闭"},
      ],
    },
  );
  return options;
}

/**
 * 为自定义网关服务商生成隔离的 PI_CODING_AGENT_DIR 覆盖层：
 * - 复用用户基础目录的 settings/auth/extensions/skills/prompts/mcp/AGENTS.md（软链）
 * - 生成仅含 $SOLBRAID_GATEWAY_TOKEN 占位引用的 models.json（绝不将密钥写入磁盘）
 */
export async function preparePiGatewayAgentDir({baseAgentDir, overlayDir, providerInfo, gatewayConfig, sessionId, modelId}) {
  fs.mkdirSync(overlayDir, {recursive: true, mode: 0o700});
  const sharedNames = [
    "settings.json",
    "auth.json",
    "keybindings.json",
    "mcp.json",
    "AGENTS.md",
    "AGENTS.override.md",
    "CLAUDE.md",
    "SYSTEM.md",
    "APPEND_SYSTEM.md",
    "extensions",
    "skills",
    "prompts",
    "themes",
  ];
  for (const name of sharedNames) {
    const src = path.join(baseAgentDir, name);
    const dst = path.join(overlayDir, name);
    if (!fs.existsSync(src)) continue;
    try { fs.rmSync(dst, {force: true, recursive: true}); } catch {}
    try { fs.symlinkSync(src, dst); } catch {}
  }
  const wire = String(providerInfo?.wireProtocol || providerInfo?.protocol || "").toLowerCase();
  const sidSeg = sessionId ? `/sid/${encodeURIComponent(String(sessionId).slice(0, 80))}` : "";
  let api = "openai-completions";
  let route = "openai-chat";
  let authHeader = true;
  if (wire.includes("anthropic")) {
    api = "anthropic-messages";
    route = "anthropic";
    authHeader = false;
  } else if (wire.includes("gemini") || wire.includes("google")) {
    api = "google-generative-ai";
    route = "gemini";
    authHeader = false;
  } else if (wire.includes("responses")) {
    api = "openai-responses";
    route = "openai-responses";
    authHeader = true;
  }
  const baseUrl = `http://127.0.0.1:${gatewayConfig.port}/${route}/${encodeURIComponent(providerInfo.id)}${sidSeg}`;
  const specs = unifiedGatewayModelSpecs(providerInfo);
  if (modelId && !specs.some(spec => spec.id === modelId)) {
    specs.unshift({id: modelId, name: modelId, contextWindow: null, maxOutputTokens: null, inputTypes: [], supportsReasoning: false, efforts: []});
  }
  const modelsJson = {
    providers: {
      solbraid: {
        name: providerInfo?.name || "Solbraid Gateway",
        baseUrl,
        apiKey: "$SOLBRAID_GATEWAY_TOKEN",
        api,
        authHeader,
        models: specs.map(spec => {
          const entry = piModelEntry(spec);
          if (!entry.contextWindow) entry.contextWindow = 200000;
          if (!entry.maxTokens) entry.maxTokens = 16384;
          if (!entry.input) entry.input = ["text", "image"];
          entry.cost = {input: 0, output: 0, cacheRead: 0, cacheWrite: 0};
          return entry;
        }),
      },
    },
  };
  fs.writeFileSync(path.join(overlayDir, "models.json"), JSON.stringify(modelsJson, null, 2) + "\n", {mode: 0o600});
  return {overlayDir, providerKey: "solbraid", defaultModelId: specs[0]?.id || modelId || "default"};
}

/**
 * Native Pi RPC driver (`pi --mode rpc`). Talks JSONL over stdio instead of
 * going through the third-party `pi-acp` adapter, normalizes Pi session events
 * into the ACP-shaped updates the hub renders, and still exposes Pi's native
 * steering / queue / compaction / fork commands.
 */
export class PiRpcDriver {
  constructor({
    agentId,
    manifest,
    env,
    cwd,
    sessionId = "",
    sessionDir = null,
    providerInfo = null,
    gatewayConfig = null,
    onEvent,
    onPermissionRequest,
    onUserInputRequest,
    onExit,
  }) {
    this.agentId = agentId;
    this.manifest = manifest;
    this.env = env;
    this.cwd = cwd || path.join(process.env.HOME || "/home/agent", "workspace");
    this._sessionId = sessionId;
    this.sessionDir = sessionDir;
    this.providerInfo = providerInfo;
    this.gatewayConfig = gatewayConfig;
    this.onEvent = onEvent;
    this.onPermissionRequest = onPermissionRequest;
    this.onUserInputRequest = onUserInputRequest;
    this.onExit = onExit;
    this.child = null;
    this.closed = false;
    this.seq = 0;
    this.pending = new Map();
    this.activeProcs = new Set();
    // Pi's tool_execution_end omits args; keep the start payload so edit results can be attributed to a file.
    this.toolArgs = new Map();
    this.activePrompt = null;
    this.lastActivity = Date.now();
    this.stderrTail = "";
    this.stdoutBuffer = "";
    this.decoder = new StringDecoder("utf8");
    this._attachedSessionId = null;
    this._state = null;
    this.stateSnapshot = null;
    this.sessionFile = null;
    this.piSessionId = null;
    this.gatewayOverlayDir = null;
    this.gatewayProviderKey = null;
    this._availableModels = [];
    this.availableModels = [];
    this._thinkingLevels = [];
    this.availableThinkingLevels = [];
    this.availableCommands = [];
    this.commandAliases = new Map();
    this._commandsEmittedFor = "";
    this.agentCapabilities = {
      loadSession: true,
      steer: true,
      compact: true,
      sessionCapabilities: {resume: true},
      promptCapabilities: {embeddedContext: true},
    };
    this.agentInfo = {name: "pi", title: manifest?.name || "Pi"};
    this.authMethods = [];
    this.initialized = true;
  }

  expandHome(raw) {
    if (typeof raw !== "string") return "";
    const home = process.env.HOME || "/home/agent";
    return raw.replaceAll("$HOME", home).replace(/^~(?=\/|$)/, home);
  }

  piAgentDirectory() {
    const configured = String(this.env?.PI_CODING_AGENT_DIR || process.env.PI_CODING_AGENT_DIR || "").trim();
    if (configured) {
      const resolved = this.expandHome(configured);
      return path.isAbsolute(resolved) ? resolved : path.resolve(process.env.HOME || "/home/agent", resolved);
    }
    return path.join(process.env.HOME || "/home/agent", ".pi", "agent");
  }

  async start(options = {}) {
    if (this.child && !this.closed) return this._state;
    const launch = this.manifest.launch || {};
    const cmd = this.expandHome(launch.command || "");
    if (!cmd) throw new Error(`Agent ${this.agentId} 缺少启动命令`);
    const args = Array.isArray(launch.args) ? launch.args.map(a => this.expandHome(String(a))) : [];
    if (!args.includes("--mode")) args.push("--mode", "rpc");
    if (!args.includes("--append-system-prompt")) {
      args.push("--append-system-prompt", sessionCwdGuidance(this.cwd));
    }
    if (this.sessionDir && !args.includes("--session-dir")) {
      fs.mkdirSync(this.sessionDir, {recursive: true, mode: 0o700});
      args.push("--session-dir", this.sessionDir);
    }
    const extensionRoot = this.sessionDir ? path.join(this.sessionDir, "extensions") : "";
    if (extensionRoot) {
      const workdirExtension = path.join(extensionRoot, "solbraid-workdir.js");
      fs.mkdirSync(extensionRoot, {recursive: true, mode: 0o700});
      fs.writeFileSync(workdirExtension, PI_WORKDIR_EXTENSION_SOURCE, {mode: 0o600});
      if (!args.includes(workdirExtension)) args.push("--extension", workdirExtension);
    }
    const resumeId = typeof options.resumeSessionId === "string" ? options.resumeSessionId.trim() : "";
    const resumePath = resumeId ? this.findSessionFile(resumeId) : null;
    this._resumeMissing = Boolean(resumeId) && !resumePath;
    if (resumePath && !args.includes("--session")) args.push("--session", resumePath);

    const spawnEnv = {...this.env};
    if (this.providerInfo?.id && this.gatewayConfig?.port > 0 && this.gatewayConfig?.token) {
      const baseAgentDir = spawnEnv.PI_CODING_AGENT_DIR || path.join(spawnEnv.HOME || process.env.HOME || "/home/agent", ".pi", "agent");
      const safeSid = String(this._sessionId || randomUUID()).replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
      const overlayDir = path.join(baseAgentDir, ".solbraid-sessions", safeSid);
      const prepared = await preparePiGatewayAgentDir({
        baseAgentDir,
        overlayDir,
        providerInfo: this.providerInfo,
        gatewayConfig: this.gatewayConfig,
        sessionId: this._sessionId,
        modelId: this.providerInfo.model || null,
      });
      this.gatewayOverlayDir = prepared.overlayDir;
      this.gatewayProviderKey = prepared.providerKey;
      spawnEnv.PI_CODING_AGENT_DIR = prepared.overlayDir;
      spawnEnv.SOLBRAID_GATEWAY_TOKEN = this.gatewayConfig.token;
      if (!args.includes("--provider")) args.push("--provider", prepared.providerKey);
      if (prepared.defaultModelId && !args.includes("--model")) args.push("--model", prepared.defaultModelId);
    }

    this.decoder = new StringDecoder("utf8");
    this.stdoutBuffer = "";
    const child = spawn(cmd, args, {
      cwd: this.cwd,
      env: spawnEnv,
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
        fd = fs.openSync(path.join(muxDir, "guard.ctl"), fs.constants.O_WRONLY | fs.constants.O_NONBLOCK);
        fs.writeSync(fd, `HARDEN ${child.pid}\n`);
      } catch {} finally {
        if (fd >= 0) { try { fs.closeSync(fd); } catch {} }
      }
    }

    child.stdout.on("data", chunk => {
      this.lastActivity = Date.now();
      this.consumeStdout(this.decoder.write(chunk));
    });
    child.stdout.on("end", () => {
      const tail = this.decoder.end();
      if (tail) this.consumeStdout(tail);
    });
    child.stderr.setEncoding("utf8");
    child.stderr.on("data", chunk => {
      this.lastActivity = Date.now();
      this.stderrTail = (this.stderrTail + chunk).slice(-8192);
    });
    child.stdin.once("error", error => {
      this.failAll(error);
      this.close();
    });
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
      this.failAll(new Error(tail
        ? `${this.manifest.name || this.agentId} 已退出（${code ?? signal}）：${tail.slice(-400)}`
        : `${this.manifest.name || this.agentId} 已退出（${code ?? signal}）`));
      this.onExit?.(code, signal);
    });

    this._state = await this.request("get_state", {}, 60_000);
    this.stateSnapshot = this._state;
    this.sessionFile = this._state?.sessionFile || this.sessionFile;
    this.piSessionId = this._state?.sessionId || this.piSessionId;
    const [modelsData, levelsData, commandsData] = await Promise.all([
      this.request("get_available_models", {}, 15_000).catch(() => null),
      this.request("get_available_thinking_levels", {}, 10_000).catch(() => null),
      this.request("get_commands", {}, 10_000).catch(() => null),
    ]);
    this._applyModels(modelsData);
    this._applyThinkingLevels(levelsData);
    if (Array.isArray(commandsData?.commands)) this._applyCommands(commandsData.commands);
    return this._state;
  }

  _applyModels(modelsData) {
    const raw = Array.isArray(modelsData?.models) ? modelsData.models : [];
    this._availableModels = raw;
    this.availableModels = raw.map(model => ({
      modelId: wireModelId(model) || String(model.id || ""),
      rawId: String(model.id || ""),
      provider: String(model.provider || ""),
      name: String(model.name || model.id || ""),
      description: model.provider
        ? `${model.provider}${model.contextWindow ? ` · ${Math.round(Number(model.contextWindow) / 1000)}k` : ""}`
        : "",
      reasoning: Boolean(model.reasoning),
      contextWindow: Number(model.contextWindow || 0) || null,
    })).filter(model => model.modelId);
  }

  /** Context window of the active model, used to size live context usage updates. */
  liveContextWindow() {
    const model = this.stateSnapshot?.model || this._state?.model || null;
    const direct = Number(model?.contextWindow || 0);
    if (direct > 0) return direct;
    const provider = String(model?.provider || "");
    const rawId = String(model?.id || "");
    const match = (this.availableModels || []).find(entry => entry.rawId === rawId && (!provider || entry.provider === provider));
    return Number(match?.contextWindow || 0) || 0;
  }

  _applyThinkingLevels(levelsData) {
    const levels = Array.isArray(levelsData?.levels) ? levelsData.levels.map(String).filter(Boolean) : [];
    this._thinkingLevels = levels;
    this.availableThinkingLevels = levels;
  }

  _applyCommands(rawCommands) {
    const normalized = normalizeSkillCommands(rawCommands);
    this.availableCommands = normalized.commands;
    this.commandAliases = normalized.aliases;
  }

  /** Pi's framing is LF-only: Unicode line separators inside JSON are not record boundaries. */
  consumeStdout(text) {
    this.stdoutBuffer += text;
    let newline = this.stdoutBuffer.indexOf("\n");
    while (newline !== -1) {
      let line = this.stdoutBuffer.slice(0, newline);
      this.stdoutBuffer = this.stdoutBuffer.slice(newline + 1);
      if (line.endsWith("\r")) line = line.slice(0, -1);
      const trimmed = line.trim();
      if (trimmed) {
        try {
          this.handleRecord(JSON.parse(trimmed));
        } catch (error) {
          console.warn(`[pi-rpc] ${this.agentId} 无法解析 RPC 记录：${error?.message || error}`);
        }
      }
      newline = this.stdoutBuffer.indexOf("\n");
    }
  }

  write(obj) {
    if (!this.child || this.closed || !this.child.stdin.writable) {
      throw new Error(`${this.manifest.name || this.agentId} 进程未运行`);
    }
    this.lastActivity = Date.now();
    this.child.stdin.write(JSON.stringify(obj) + "\n");
  }

  request(type, fields = {}, timeoutMs = PI_COMMAND_TIMEOUT_MS) {
    const id = `rpc_${++this.seq}`;
    return new Promise((resolve, reject) => {
      const timer = timeoutMs > 0 ? setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Pi RPC 请求超时：${type}${this.stderrTail.trim() ? `（${this.stderrTail.trim().slice(-300)}）` : ""}`));
      }, timeoutMs) : null;
      this.pending.set(id, {resolve, reject, timer});
      try {
        this.write({id, type, ...fields});
      } catch (error) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(error);
      }
    });
  }

  handleRecord(record) {
    if (!record || typeof record !== "object") return;
    if (record.type === "response") {
      const id = record.id;
      if (!id || !this.pending.has(id)) return;
      const entry = this.pending.get(id);
      this.pending.delete(id);
      clearTimeout(entry.timer);
      if (record.success === false) entry.reject(new Error(String(record.error || `Pi RPC ${record.command || ""} 失败`)));
      else entry.resolve(record.data ?? null);
      return;
    }
    if (record.type === "extension_ui_request") {
      void this.handleExtensionUiRequest(record);
      return;
    }
    this.handleEvent(record);
  }

  async handleExtensionUiRequest(request) {
    const id = request?.id;
    if (!id) return;
    const method = String(request.method || "");
    if (method === "notify") {
      if (request.message) {
        this.onEvent?.({kind: "notice", text: String(request.message), error: request.notifyType === "error"});
      }
      return;
    }
    if (method === "setStatus" || method === "setWorkingMessage") {
      const focus = String(request.statusText || request.message || "").trim();
      if (focus) this.emit({sessionUpdate: "focus_update", focus});
      return;
    }
    if (method === "setTitle" && request.title) {
      this.emit({sessionUpdate: "session_title_update", title: String(request.title)});
      return;
    }
    if (method === "setWidget") {
      const lines = Array.isArray(request.widgetLines) ? request.widgetLines.map(String).filter(Boolean) : [];
      if (lines.length) this.emit({sessionUpdate: "focus_update", focus: lines[0].slice(0, 140)});
      return;
    }
    if (method === "set_editor_text") return;
    try {
      if (method === "confirm") {
        if (typeof this.onPermissionRequest !== "function") {
          this.write({type: "extension_ui_response", id, cancelled: true});
          return;
        }
        const decision = await this.onPermissionRequest(this.agentId, {
          toolCall: {title: request.title || "Pi 确认请求", kind: "other", rawInput: {message: String(request.message || "")}, content: []},
          options: [
            {optionId: "allow", name: "确认", kind: "allow_once"},
            {optionId: "reject", name: "取消", kind: "reject_once"},
          ],
        });
        const confirmed = decision?.outcome?.outcome === "selected" && decision?.outcome?.optionId === "allow";
        this.write({type: "extension_ui_response", id, confirmed});
        return;
      }
      if (method === "select" || method === "input" || method === "editor") {
        if (typeof this.onUserInputRequest !== "function") {
          this.write({type: "extension_ui_response", id, cancelled: true});
          return;
        }
        const opts = Array.isArray(request.options)
          ? request.options.map(option => ({label: String(option), value: String(option)}))
          : [];
        const decision = await this.onUserInputRequest(this.agentId, {
          questions: [{
            id: "value",
            header: request.title || "Pi 扩展输入",
            question: request.placeholder || request.prefill || request.title || "请输入内容",
            options: opts,
          }],
        });
        const ans = decision?.answers?.value;
        const value = Array.isArray(ans) ? String(ans[0] ?? "") : String(ans ?? "");
        if (decision?.cancelled || !value) this.write({type: "extension_ui_response", id, cancelled: true});
        else this.write({type: "extension_ui_response", id, value});
        return;
      }
      this.write({type: "extension_ui_response", id, cancelled: true});
    } catch {
      try { this.write({type: "extension_ui_response", id, cancelled: true}); } catch {}
    }
  }

  emit(update) {
    this.onEvent?.({kind: "acp-update", update});
  }

  noteProgress() {
    this.lastActivity = Date.now();
    const run = this.activePrompt;
    if (!run) return;
    run.lastProgressAt = Date.now();
  }

  scheduleStall(run) {
    if (!(run.stallTimeoutMs > 0) || run.finished) return;
    const delay = Math.max(40, run.stallTimeoutMs);
    run.stallTimer = setTimeout(() => {
      run.stallTimer = null;
      if (run.finished) return;
      if (run.activeTools.size > 0) {
        run.lastProgressAt = Date.now();
        this.scheduleStall(run);
        return;
      }
      const elapsed = Date.now() - run.lastProgressAt;
      if (elapsed < run.stallTimeoutMs) {
        this.scheduleStall(run);
        return;
      }
      const error = new AcpStreamStallError(run.stallTimeoutMs);
      try { this.write({type: "abort"}); } catch {}
      this.failPrompt(run, error);
    }, delay);
    run.stallTimer.unref?.();
  }

  handleEvent(event) {
    this.noteProgress();
    const run = this.activePrompt;
    switch (event.type) {
      case "message_update":
        this.handleMessageUpdate(event, run);
        break;
      case "message_end":
        this.handleMessageEnd(event, run);
        break;
      case "tool_execution_start":
        this.handleToolStart(event, run);
        break;
      case "tool_execution_update":
        this.handleToolUpdate(event, run);
        break;
      case "tool_execution_end":
        this.handleToolEnd(event, run);
        break;
      case "turn_end": {
        const usage = normalizePiUsage(event.message?.usage);
        if (usage && run) run.lastTurnUsage = usage;
        break;
      }
      case "thinking_level_changed":
        if (this.stateSnapshot) this.stateSnapshot.thinkingLevel = event.thinkingLevel;
        this.emit({sessionUpdate: "config_option_update", configOptions: this.getConfigOptions()});
        break;
      case "session_info_changed":
        if (event.sessionFile) this.sessionFile = event.sessionFile;
        if (event.sessionId) this.piSessionId = event.sessionId;
        break;
      case "queue_update":
        this.onEvent?.({
          kind: "pi-queue-update",
          steering: Array.isArray(event.steering) ? event.steering : [],
          followUp: Array.isArray(event.followUp) ? event.followUp : [],
        });
        break;
      case "compaction_start":
        this.emit({sessionUpdate: "focus_update", focus: "Pi 正在压缩会话上下文…"});
        break;
      case "compaction_end":
        this.emit({sessionUpdate: "focus_update", focus: ""});
        this.onEvent?.({
          kind: "notice",
          text: event.aborted ? "上下文压缩已取消" : (event.errorMessage ? `上下文压缩失败：${event.errorMessage}` : "Pi 已完成上下文压缩"),
          error: Boolean(event.errorMessage),
        });
        break;
      case "agent_settled":
        if (run) this.finalizePrompt(run, event.aborted === true);
        break;
      case "auto_retry_start":
        if (run) {
          run.lastError = null;
          this.emit({sessionUpdate: "focus_update", focus: `网络波动，Pi 自动重试（第 ${Number(event.attempt) || 1}/${Number(event.maxAttempts) || 3} 次）…`});
        }
        break;
      case "auto_retry_end":
        if (run) {
          if (event.success === false) run.lastError = String(event.finalError || "模型调用失败");
          else run.lastError = null;
        }
        break;
      case "extension_error":
        console.warn(`[pi-rpc] ${this.agentId} 扩展错误（${event.extensionPath || ""}/${event.event || ""}）：${event.error || ""}`);
        break;
      default:
        break;
    }
  }

  handleMessageUpdate(event, run) {
    const update = event.assistantMessageEvent && typeof event.assistantMessageEvent === "object"
      ? event.assistantMessageEvent
      : null;
    if (!update) return;
    if (update.type === "text_delta" && typeof update.delta === "string" && update.delta) {
      if (run) run.text += update.delta;
      this.emit({sessionUpdate: "agent_message_chunk", content: {type: "text", text: update.delta}});
    } else if (update.type === "thinking_delta" && typeof update.delta === "string" && update.delta) {
      this.emit({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: update.delta}});
    } else if (update.type === "error" && update.error?.errorMessage) {
      if (run) run.lastError = String(update.error.errorMessage);
    }
    if (run && update.message?.usage) {
      run.providerUsage = update.message.usage;
    } else if (run && event.usage) {
      // The top-level usage is cumulative for the current assistant response.
      run.providerUsage = event.usage;
    }
  }

  handleMessageEnd(event, run) {
    const message = event.message && typeof event.message === "object" ? event.message : null;
    if (!message || message.role !== "assistant" || !run) return;
    addUsage(run.usage, normalizePiUsage(message.usage) || run.providerUsage);
    run.providerUsage = null;
    // Every model response inside the turn already knows the context footprint, so report it
    // immediately; the authoritative value still comes from get_session_stats at turn end.
    const liveUsed = piContextTokens(message.usage);
    if (liveUsed > 0 && message.stopReason !== "error" && message.stopReason !== "aborted") {
      this.emit({sessionUpdate: "usage_update", used: liveUsed, size: this.liveContextWindow() || undefined, contextOnly: true});
    }
    if (message.stopReason === "error") {
      run.lastError = String(message.errorMessage || "模型调用失败");
    } else if (message.stopReason === "aborted") {
      run.lastError = null;
      run.aborted = true;
    } else if (message.stopReason === "stop" || message.stopReason === "toolUse" || message.stopReason === "length") {
      run.lastError = null;
    }
  }

  handleToolStart(event, run) {
    const tid = String(event.toolCallId || `pi-tool-${Date.now()}`);
    const toolName = String(event.toolName || "tool");
    const args = event.args && typeof event.args === "object" ? event.args : {};
    const kind = piToolKind(toolName);
    const rawCommand = kind === "execute" ? String(args.command || args.cmd || "") : "";
    const command = rawCommand ? stripRedundantCwdCd(rawCommand, this.cwd) : "";
    const displayArgs = command === rawCommand
      ? args
      : {...args, ...(typeof args.command === "string" ? {command} : {cmd: command})};
    const targetPath = typeof args.path === "string" ? args.path : (typeof args.file_path === "string" ? args.file_path : null);
    if (run) run.activeTools.add(tid);
    this.toolArgs.set(tid, {toolName, kind, args: displayArgs, targetPath, command});
    if (this.toolArgs.size > 64) this.toolArgs.delete(this.toolArgs.keys().next().value);
    this.emit({
      sessionUpdate: "tool_call",
      toolCallId: tid,
      title: command ? `$ ${command.slice(0, 80)}` : (targetPath ? `${toolName} ${targetPath}` : toolName),
      kind,
      status: "in_progress",
      rawInput: displayArgs,
    });
  }

  handleToolUpdate(event, run) {
    const tid = String(event.toolCallId || "");
    if (!tid) return;
    if (event.args && typeof event.args === "object") {
      const cached = this.toolArgs.get(tid) || {};
      this.toolArgs.set(tid, {...cached, args: event.args});
    }
    const partialText = extractPiToolContentText(event.partialResult);
    this.emit({
      sessionUpdate: "tool_call_update",
      toolCallId: tid,
      title: String(event.toolName || this.toolArgs.get(tid)?.toolName || "tool"),
      status: "in_progress",
      ...(partialText ? {rawOutput: partialText} : {}),
    });
  }

  /** Build ACP diff content from a Pi edit result. Pi exposes a unified `patch` and a display `diff`. */
  piEditDiffContent(toolName, result, args) {
    if (toolName !== "edit" && toolName !== "write") return [];
    const details = result && typeof result === "object" ? result.details : null;
    const entries = details && Array.isArray(details.perFileResults) && details.perFileResults.length
      ? details.perFileResults
      : (details ? [details] : []);
    const content = [];
    for (const entry of entries) {
      if (!entry || typeof entry !== "object" || entry.isError === true) continue;
      const filePath = typeof entry.path === "string" && entry.path
        ? entry.path
        : (args && typeof args.path === "string" ? args.path : "");
      if (!filePath) continue;
      const patch = typeof entry.patch === "string" && entry.patch ? entry.patch : "";
      const diff = typeof entry.diff === "string" && entry.diff ? entry.diff : "";
      const kind = entry.op === "create" ? "add" : entry.op === "delete" ? "delete" : entry.op === "update" ? "update" : "";
      if (patch) {
        content.push({type: "diff", path: filePath, diff: patch, ...(kind ? {kind} : {})});
      } else if (entry.oldText != null || entry.newText != null) {
        content.push({type: "diff", path: filePath, oldText: entry.oldText ?? null, newText: entry.newText ?? ""});
      } else if (diff) {
        content.push({type: "diff", path: filePath, diff, ...(kind ? {kind} : {})});
      }
    }
    if (content.length === 0 && args && typeof args.path === "string" && args.path && toolName === "write" && typeof args.content === "string") {
      content.push({type: "diff", path: args.path, oldText: null, newText: args.content});
    }
    return content;
  }

  handleToolEnd(event, run) {
    const tid = String(event.toolCallId || "");
    if (!tid) return;
    if (run) run.activeTools.delete(tid);
    const meta = this.toolArgs.get(tid) || null;
    this.toolArgs.delete(tid);
    const toolName = String(event.toolName || meta?.toolName || "tool").toLowerCase();
    const args = event.args ?? meta?.args ?? null;
    const content = this.piEditDiffContent(toolName, event.result, args);
    const structured = event.result && typeof event.result === "object" ? event.result.structuredContent : null;
    const exitCode = structured && typeof structured.exit_code === "number"
      ? structured.exit_code
      : (event.result?.details && typeof event.result.details.exitCode === "number" ? event.result.details.exitCode : null);
    const terminalMeta = (toolName === "bash" || toolName === "powershell" || meta?.kind === "execute") && typeof exitCode === "number"
      ? {terminal_exit: {terminal_id: tid, exit_code: exitCode}}
      : null;
    this.emit({
      sessionUpdate: "tool_call_update",
      toolCallId: tid,
      title: meta?.command ? `$ ${meta.command.slice(0, 80)}` : String(event.toolName || meta?.toolName || "tool"),
      kind: meta?.kind || piToolKind(event.toolName),
      status: event.isError === true ? "failed" : "completed",
      ...(event.result !== undefined ? {rawOutput: event.result} : {}),
      ...(content.length ? {content} : {}),
      ...(terminalMeta ? {_meta: terminalMeta} : {}),
    });
  }

  async prompt(sessionId, promptPayload, options = {}) {
    await this.start();
    if (this.activePrompt) throw new Error("Pi 正在处理上一轮请求");
    const converted = Array.isArray(promptPayload)
      ? toPiPrompt(promptPayload)
      : {
          message: String(promptPayload ?? ""),
          images: (Array.isArray(options.images) ? options.images : [])
            .filter(image => image && (image.base64 || image.data))
            .map(image => ({
              type: "image",
              data: String(image.base64 || image.data),
              mimeType: String(image.mimeType || "image/png"),
            })),
        };
    const stallTimeoutMs = options.stallTimeoutMs === 0
      ? 0
      : (Number(options.stallTimeoutMs) > 0 ? Number(options.stallTimeoutMs) : 300_000);
    const run = {
      sessionId: String(sessionId || ""),
      finished: false,
      cancelled: false,
      aborted: false,
      text: "",
      lastError: null,
      lastTurnUsage: null,
      usage: emptyUsage(),
      providerUsage: null,
      activeTools: new Set(),
      lastProgressAt: Date.now(),
      stallTimeoutMs,
      stallTimer: null,
      resolve: null,
      reject: null,
      done: null,
    };
    run.done = new Promise((resolve, reject) => {
      run.resolve = resolve;
      run.reject = reject;
    });
    this.activePrompt = run;
    this.activeProcs.add(run);
    this.scheduleStall(run);
    void this.emitCommandsFor(sessionId);
    const command = {
      type: "prompt",
      message: rewriteSkillCommandInvocation(converted.message, this.commandAliases),
      ...(converted.images.length ? {images: converted.images} : {}),
      ...(options.streamingBehavior ? {streamingBehavior: options.streamingBehavior} : {}),
    };
    this.request("prompt", command, PI_PROMPT_ACCEPT_TIMEOUT_MS).then(data => {
      if (data?.disposition === "handled" && !run.finished) {
        void this.finishPrompt(run, null, false);
      }
    }, error => {
      this.failPrompt(run, error);
    });
    return await run.done;
  }

  async emitCommandsFor(sessionId) {
    const key = String(sessionId || "");
    if (!key || this._commandsEmittedFor === key) return;
    try {
      const data = await this.request("get_commands", {}, 10_000);
      if (!Array.isArray(data?.commands)) return;
      this._commandsEmittedFor = key;
      this._applyCommands(data.commands);
      if (!this.availableCommands.length) return;
      this.emit({sessionUpdate: "available_commands_update", availableCommands: this.availableCommands});
    } catch {}
  }

  async finalizePrompt(run, aborted) {
    if (run.finished) return;
    if (aborted || run.aborted) run.cancelled = true;
    if (run.lastError && !run.cancelled) {
      this.failPrompt(run, new Error(run.lastError));
      return;
    }
    await this.finishPrompt(run, null, true);
  }

  async finishPrompt(run, _ignored, emitStats) {
    if (run.finished) return;
    run.finished = true;
    clearTimeout(run.stallTimer);
    if (this.activePrompt === run) this.activePrompt = null;
    this.activeProcs.delete(run);
    this.toolArgs.clear();
    let contextUsage = null;
    if (emitStats) {
      const stats = await this.request("get_session_stats", {}, 5000).catch(() => null);
      const context = stats && typeof stats === "object" ? stats.contextUsage : null;
      if (context && typeof context.tokens === "number" && context.tokens > 0) {
        contextUsage = {
          used: context.tokens,
          size: typeof context.contextWindow === "number" ? context.contextWindow : undefined,
        };
        this.emit({sessionUpdate: "usage_update", used: contextUsage.used, size: contextUsage.size});
      }
      if (run.lastError) {
        run.reject(new Error(run.lastError));
        return;
      }
    }
    if (run.lastTurnUsage && run.usage.totalTokens <= 0) addUsage(run.usage, run.lastTurnUsage);
    run.resolve({
      text: run.text,
      stopReason: run.cancelled ? "cancelled" : "end_turn",
      usage: normalizedUsage(run.usage),
      remoteSessionId: this.sessionFile || this.piSessionId || null,
      contextUsage,
    });
  }

  failPrompt(run, error) {
    if (!run || run.finished) return;
    run.finished = true;
    clearTimeout(run.stallTimer);
    if (this.activePrompt === run) this.activePrompt = null;
    this.activeProcs.delete(run);
    run.reject(error);
  }

  async steer(text, images = []) {
    await this.start();
    const piImages = (Array.isArray(images) ? images : [])
      .filter(image => image && (image.base64 || image.data))
      .map(image => ({
        type: "image",
        data: String(image.base64 || image.data),
        mimeType: String(image.mimeType || "image/png"),
      }));
    await this.request("steer", {
      message: rewriteSkillCommandInvocation(String(text ?? ""), this.commandAliases),
      ...(piImages.length ? {images: piImages} : {}),
    }, 15_000);
    return {ok: true, native: true};
  }

  async followUp(text, images = []) {
    await this.start();
    const piImages = (Array.isArray(images) ? images : [])
      .filter(image => image && (image.base64 || image.data))
      .map(image => ({
        type: "image",
        data: String(image.base64 || image.data),
        mimeType: String(image.mimeType || "image/png"),
      }));
    await this.request("follow_up", {
      message: rewriteSkillCommandInvocation(String(text ?? ""), this.commandAliases),
      ...(piImages.length ? {images: piImages} : {}),
    }, 15_000);
    return {ok: true};
  }

  async clearQueue() {
    await this.start();
    return await this.request("clear_queue", {}, 10_000);
  }

  async cancel(sessionId, {graceMs = 2500, recycleOnHang = false, onRecycle = null} = {}) {
    if (!this.child || this.closed) return;
    const run = this.activePrompt;
    if (!run) return;
    if (sessionId && run.sessionId && sessionId !== run.sessionId) return;
    run.cancelled = true;
    try { this.write({type: "abort"}); } catch {}
    if (graceMs <= 0) {
      if (recycleOnHang) {
        this.close();
        try { onRecycle?.(); } catch {}
      }
      return;
    }
    const timer = setTimeout(() => {
      if (run.finished) return;
      // Abort did not settle in time; recycle the child so the next turn
      // resumes a clean session instead of queueing behind a stuck run.
      void this.finishPrompt(run, null, false);
      this.close();
      try { onRecycle?.(); } catch {}
    }, graceMs);
    timer.unref?.();
  }

  getConfigOptions() {
    return buildPiConfigOptions({
      currentModel: this.currentModelId(),
      availableModels: this.availableModels,
      thinkingLevel: this.stateSnapshot?.thinkingLevel,
      availableThinkingLevels: this.availableThinkingLevels,
      steeringMode: this.stateSnapshot?.steeringMode,
      followUpMode: this.stateSnapshot?.followUpMode,
      autoCompactionEnabled: this.stateSnapshot?.autoCompactionEnabled,
      autoRetryEnabled: this.stateSnapshot?.autoRetryEnabled,
    });
  }

  currentModelId() {
    const model = this.stateSnapshot?.model || this._state?.model;
    if (!model) return null;
    return wireModelId(model);
  }

  async sessionMeta(stateOverride = null) {
    const state = stateOverride || await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS);
    this._state = state;
    this.stateSnapshot = state;
    this.sessionFile = state?.sessionFile || this.sessionFile;
    this.piSessionId = state?.sessionId || this.piSessionId;
    const [modelsData, levelsData, commandsData] = await Promise.all([
      this.request("get_available_models", {}, 15_000).catch(() => null),
      this.request("get_available_thinking_levels", {}, 15_000).catch(() => null),
      this.request("get_commands", {}, 15_000).catch(() => null),
    ]);
    this._applyModels(modelsData);
    this._applyThinkingLevels(levelsData);
    if (Array.isArray(commandsData?.commands)) this._applyCommands(commandsData.commands);
    this._commandsEmittedFor = "";
    return {
      sessionId: String(state?.sessionId || ""),
      models: {
        currentModelId: this.currentModelId(),
        availableModels: this.availableModels.map(model => ({
          modelId: model.modelId,
          name: model.name,
          description: model.description,
        })),
      },
      configOptions: this.getConfigOptions(),
      modes: {availableModes: [], currentModeId: null},
      commands: this.availableCommands,
    };
  }

  async newSession(_cwd, _mcpServers = [], _additionalDirectories = []) {
    await this.start();
    const result = await this.request("new_session", {}, 60_000);
    if (result?.cancelled) throw new Error("Pi 拒绝了新建会话");
    const state = await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS);
    return await this.sessionMeta(state);
  }

  async resumeSession(sessionId, _cwd, _mcpServers = [], _additionalDirectories = []) {
    await this.start({resumeSessionId: sessionId});
    if (this._resumeMissing) {
      const error = new Error(`unknown session: ${sessionId}`);
      error.code = -32002;
      throw error;
    }
    let state = await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS);
    if (state.sessionId !== sessionId) {
      const sessionFile = this.findSessionFile(sessionId);
      if (!sessionFile) throw new Error(`Pi 会话不存在：${sessionId}`);
      const switched = await this.request("switch_session", {sessionPath: sessionFile}, 60_000);
      if (switched?.cancelled) throw new Error("Pi 拒绝了恢复会话");
      state = await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS);
    }
    if (state.sessionId !== sessionId) throw new Error(`Pi 会话标识不匹配：${state.sessionId || "空"}`);
    return await this.sessionMeta(state);
  }

  async loadSession(sessionId, cwd, mcpServers = [], additionalDirectories = []) {
    return await this.resumeSession(sessionId, cwd, mcpServers, additionalDirectories);
  }

  async switchSession(sessionPath) {
    await this.start();
    const raw = String(sessionPath || "").trim();
    if (!raw) return {ok: true, cancelled: false};
    const resolved = raw === this.sessionFile ? raw : (this.findSessionFile(raw) || raw);
    if (resolved === this.sessionFile) return {ok: true, cancelled: false};
    const result = await this.request("switch_session", {sessionPath: resolved}, 60_000);
    const state = await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS).catch(() => null);
    if (state) {
      this.stateSnapshot = state;
      this._state = state;
      this.sessionFile = state.sessionFile || resolved;
      this.piSessionId = state.sessionId || this.piSessionId;
    }
    return {ok: !result?.cancelled, cancelled: Boolean(result?.cancelled)};
  }

  findSessionFile(sessionId) {
    const clean = String(sessionId || "").trim();
    if (!clean) return null;
    const override = String(this.env?.PI_CODING_AGENT_SESSION_DIR || process.env.PI_CODING_AGENT_SESSION_DIR || "").trim();
    const overridePath = override ? this.expandHome(override) : "";
    const roots = [...new Set([
      overridePath ? (path.isAbsolute(overridePath) ? overridePath : path.resolve(this.cwd, overridePath)) : "",
      this.sessionDir || "",
      path.join(this.piAgentDirectory(), "sessions"),
    ].filter(Boolean))];
    const suffix = `_${clean}.jsonl`;
    for (const root of roots) {
      const queue = [root];
      for (let depth = 0; depth <= 2 && queue.length; depth++) {
        const levelSize = queue.length;
        for (let index = 0; index < levelSize; index++) {
          const dir = queue.shift();
          let entries = [];
          try { entries = fs.readdirSync(dir, {withFileTypes: true}); } catch { continue; }
          for (const entry of entries) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) queue.push(full);
            else if (entry.isFile() && entry.name.endsWith(suffix)) return full;
          }
        }
      }
    }
    return null;
  }

  async setModel(_sessionId, modelSpec) {
    await this.start();
    const raw = String(modelSpec || "").trim();
    if (!raw) throw new Error("模型标识不能为空");
    let provider = "";
    let modelId = raw;
    if (this.gatewayProviderKey) {
      provider = this.gatewayProviderKey;
      modelId = raw.startsWith(`${this.gatewayProviderKey}/`) ? raw.slice(this.gatewayProviderKey.length + 1) : raw;
    } else if (raw.includes("/")) {
      const index = raw.indexOf("/");
      provider = raw.slice(0, index);
      modelId = raw.slice(index + 1);
    } else {
      const found = this.availableModels.find(model => model.rawId === raw || model.modelId === raw);
      provider = found?.provider || this.stateSnapshot?.model?.provider || "";
      modelId = found?.rawId || raw;
    }
    if (!provider || !modelId) throw new Error(`无效的 Pi 模型标识：${raw}`);
    const updated = await this.request("set_model", {provider, modelId}, PI_COMMAND_TIMEOUT_MS);
    const model = updated?.id ? updated : (updated?.model?.id ? updated.model : {provider, id: modelId});
    if (this.stateSnapshot) this.stateSnapshot.model = model;
    this._state = {...(this._state || {}), model};
    return {model, modelId: wireModelId(model)};
  }

  async setMode(_sessionId, _modeId) {
    await this.start();
    return {};
  }

  async setConfigOption(sessionId, configId, value) {
    await this.start();
    if (configId === "model") {
      const result = await this.setModel(sessionId, value);
      return {configOptions: this.getConfigOptions(), modelId: result.modelId};
    }
    if (configId === "thought_level" || configId === "thought" || configId === "effort" || configId === "thinking") {
      const level = piThinkingLevel(value);
      if (!level) throw new Error(`Pi 不支持推理强度：${value}`);
      await this.request("set_thinking_level", {level}, PI_COMMAND_TIMEOUT_MS);
      if (this.stateSnapshot) this.stateSnapshot.thinkingLevel = level;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "steering_mode") {
      const mode = value === "all" ? "all" : "one-at-a-time";
      await this.request("set_steering_mode", {mode}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.steeringMode = mode;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "follow_up_mode") {
      const mode = value === "all" ? "all" : "one-at-a-time";
      await this.request("set_follow_up_mode", {mode}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.followUpMode = mode;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "auto_compaction") {
      const enabled = String(value) !== "off" && value !== false;
      await this.request("set_auto_compaction", {enabled}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.autoCompactionEnabled = enabled;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "auto_retry") {
      const enabled = String(value) !== "off" && value !== false;
      await this.request("set_auto_retry", {enabled}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.autoRetryEnabled = enabled;
      return {configOptions: this.getConfigOptions()};
    }
    throw new Error(`Pi 不支持配置项：${configId}`);
  }

  async forkSession(entryId) {
    await this.start();
    const result = await this.request("fork", {entryId: String(entryId)}, 20_000);
    const state = await this.request("get_state", {}, 15_000).catch(() => null);
    if (state) {
      this.stateSnapshot = state;
      this._state = state;
      this.sessionFile = state.sessionFile || this.sessionFile;
      this.piSessionId = state.sessionId || this.piSessionId;
    }
    return {
      sessionId: this.sessionFile || this.piSessionId,
      text: result?.text || "",
      cancelled: Boolean(result?.cancelled),
    };
  }

  async getForkMessages() {
    await this.start();
    const result = await this.request("get_fork_messages", {}, 10_000);
    return Array.isArray(result?.messages) ? result.messages : [];
  }

  async getTree() {
    await this.start();
    return await this.request("get_tree", {}, 15_000);
  }

  async getMessages() {
    await this.start();
    const result = await this.request("get_messages", {}, 15_000);
    return Array.isArray(result?.messages) ? result.messages : [];
  }

  async cloneSession() {
    await this.start();
    const result = await this.request("clone", {}, 20_000);
    const state = await this.request("get_state", {}, 15_000).catch(() => null);
    if (state) {
      this.stateSnapshot = state;
      this._state = state;
      this.sessionFile = state.sessionFile || this.sessionFile;
      this.piSessionId = state.sessionId || this.piSessionId;
    }
    return {sessionId: this.sessionFile || this.piSessionId, cancelled: Boolean(result?.cancelled)};
  }

  async setSessionName(name) {
    await this.start();
    await this.request("set_session_name", {name: String(name || "")}, 10_000);
    return {ok: true};
  }

  async runBash(command, {excludeFromContext = false} = {}) {
    await this.start();
    return await this.request("bash", {command: String(command || ""), excludeFromContext: Boolean(excludeFromContext)}, 120_000);
  }

  async abortBash() {
    if (!this.child || this.closed) return;
    await this.request("abort_bash", {}, 6_000).catch(() => {});
  }

  async exportHtml(outputPath = null) {
    await this.start();
    return await this.request("export_html", outputPath ? {outputPath: String(outputPath)} : {}, 20_000);
  }

  async compact(customInstructions = null) {
    await this.start();
    return await this.request("compact", customInstructions ? {customInstructions: String(customInstructions)} : {}, 120_000);
  }

  async closeSession(_sessionId) {
    // Pi keeps one active session per process; the next newSession call replaces it.
    return {ok: true};
  }

  async listSessions() {
    return {sessions: [], nextCursor: null};
  }

  failAll(error) {
    for (const entry of this.pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(error);
    }
    this.pending.clear();
    this.toolArgs.clear();
    if (this.activePrompt) {
      const run = this.activePrompt;
      if (run.cancelled) {
        void this.finishPrompt(run, null, false);
      } else {
        this.failPrompt(run, error);
      }
    }
  }

  close() {
    if (this.closed && !this.child) return;
    this.closed = true;
    const child = this.child;
    this.child = null;
    this.failAll(new Error("Agent 已停止"));
    if (!child) return;
    try { child.stdin.end(); } catch {}
    const signal = value => {
      try {
        if (process.platform === "linux" && child.pid) {
          process.kill(-child.pid, value);
          return;
        }
        if (child.exitCode === null && child.signalCode === null) child.kill(value);
      } catch (error) { if (error.code !== "ESRCH") this.failAll(error); }
    };
    setTimeout(() => signal("SIGTERM"), 800).unref?.();
    setTimeout(() => signal("SIGKILL"), 3500).unref?.();
  }
}
