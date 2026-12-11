import {spawn} from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import {StringDecoder} from "node:string_decoder";

import {AcpStreamStallError} from "./acp-driver.mjs";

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

/** Map Solbraid effort names onto Pi's native thinking-level vocabulary. */
function piThinkingLevel(value) {
  const clean = String(value || "").trim().toLowerCase();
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

function splitWireModel(raw, fallbackProvider) {
  const clean = String(raw || "").trim();
  const slash = clean.indexOf("/");
  if (slash > 0) return {provider: clean.slice(0, slash), modelId: clean.slice(slash + 1)};
  if (!clean || !fallbackProvider) return null;
  return {provider: fallbackProvider, modelId: clean};
}

/**
 * Native Pi RPC driver (`pi --mode rpc`). Talks JSONL over stdio instead of
 * going through the third-party `pi-acp` adapter, and normalizes Pi session
 * events into the ACP-shaped updates the hub already renders.
 */
export class PiRpcDriver {
  constructor({agentId, manifest, env, cwd, sessionId = "", onEvent, onPermissionRequest, onExit}) {
    this.agentId = agentId;
    this.manifest = manifest;
    this.env = env;
    this.cwd = cwd || path.join(process.env.HOME || "/home/agent", "workspace");
    this._sessionId = sessionId;
    this.onEvent = onEvent;
    this.onPermissionRequest = onPermissionRequest;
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
    this._availableModels = [];
    this._thinkingLevels = [];
    this._commandsEmittedFor = "";
    this.agentCapabilities = {
      loadSession: true,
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
    const resumeId = typeof options.resumeSessionId === "string" ? options.resumeSessionId.trim() : "";
    const resumePath = resumeId ? this.findSessionFile(resumeId) : null;
    this._resumeMissing = Boolean(resumeId) && !resumePath;
    if (resumePath && !args.includes("--session")) args.push("--session", resumePath);
    this.decoder = new StringDecoder("utf8");
    this.stdoutBuffer = "";
    const child = spawn(cmd, args, {
      cwd: this.cwd,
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
    return this._state;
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
      this.handleExtensionUiRequest(record);
      return;
    }
    this.handleEvent(record);
  }

  handleExtensionUiRequest(request) {
    if (!request?.id) return;
    const method = String(request.method || "");
    if (["notify", "setStatus", "setWidget", "setTitle", "set_editor_text"].includes(method)) return;
    void this.answerExtensionDialog(request, method).catch(() => {
      try {
        this.write({type: "extension_ui_response", id: request.id, cancelled: true});
      } catch {}
    });
  }

  async answerExtensionDialog(request, method) {
    const title = String(request.title || "Pi 扩展请求");
    if (method === "confirm") {
      const decision = await this.requestPermission(title, String(request.message || ""));
      const selected = decision?.outcome?.outcome === "selected" ? String(decision.outcome.optionId || "") : "";
      this.write({type: "extension_ui_response", id: request.id, confirmed: selected.startsWith("allow")});
      return;
    }
    if (method === "select") {
      const options = Array.isArray(request.options) ? request.options.map(option => String(option)) : [];
      if (!options.length) {
        this.write({type: "extension_ui_response", id: request.id, cancelled: true});
        return;
      }
      const permissionOptions = options.map((name, index) => ({
        optionId: `option_${index}`,
        name,
        kind: "allow_once",
      }));
      const decision = await this.requestPermission(title, "", permissionOptions);
      const selected = decision?.outcome?.outcome === "selected" ? String(decision.outcome.optionId || "") : "";
      const index = selected.startsWith("option_") ? Number(selected.slice(7)) : -1;
      if (Number.isInteger(index) && index >= 0 && index < options.length) {
        this.write({type: "extension_ui_response", id: request.id, value: options[index]});
      } else {
        this.write({type: "extension_ui_response", id: request.id, cancelled: true});
      }
      return;
    }
    // input/editor dialogs remain unsupported, matching the old pi-acp adapter.
    this.write({type: "extension_ui_response", id: request.id, cancelled: true});
  }

  async requestPermission(title, message, options = null) {
    if (typeof this.onPermissionRequest !== "function") return null;
    const params = {
      toolCall: {
        title,
        kind: "other",
        rawInput: message ? {message} : {},
        content: [],
      },
      options: options || [
        {optionId: "allow_once", name: "允许", kind: "allow_once"},
        {optionId: "reject_once", name: "拒绝", kind: "reject_once"},
      ],
    };
    return await this.onPermissionRequest(this.agentId, params).catch(() => null);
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
      case "agent_settled":
        if (run) this.finalizePrompt(run, event.aborted === true);
        break;
      case "auto_retry_start":
        if (run) {
          run.lastError = null;
          this.emit({sessionUpdate: "focus_update", focus: `模型返回错误，Pi 正在重试（第 ${Number(event.attempt) || 1}/${Number(event.maxAttempts) || 3} 次）…`});
        }
        break;
      case "auto_retry_end":
        if (run) {
          if (event.success === false) run.lastError = String(event.finalError || "模型调用失败");
          else run.lastError = null;
        }
        break;
      case "compaction_start":
        this.emit({sessionUpdate: "focus_update", focus: "上下文压缩中…"});
        break;
      case "compaction_end":
        this.emit({sessionUpdate: "focus_update", focus: ""});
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
      this.emit({sessionUpdate: "agent_message_chunk", content: {type: "text", text: update.delta}});
    } else if (update.type === "thinking_delta" && typeof update.delta === "string" && update.delta) {
      this.emit({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: update.delta}});
    }
    if (run && event.usage) {
      // The top-level usage is cumulative for the current assistant response.
      run.providerUsage = event.usage;
    }
  }

  handleMessageEnd(event, run) {
    const message = event.message && typeof event.message === "object" ? event.message : null;
    if (!message || message.role !== "assistant" || !run) return;
    addUsage(run.usage, message.usage || run.providerUsage);
    run.providerUsage = null;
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
    if (!event.toolCallId) return;
    const tid = String(event.toolCallId);
    if (run) run.activeTools.add(tid);
    this.toolArgs.set(tid, event.args ?? {});
    if (this.toolArgs.size > 64) this.toolArgs.delete(this.toolArgs.keys().next().value);
    this.emit({
      sessionUpdate: "tool_call",
      toolCallId: tid,
      title: String(event.toolName || "tool"),
      kind: piToolKind(event.toolName),
      status: "in_progress",
      rawInput: event.args ?? {},
    });
  }

  handleToolUpdate(event, run) {
    if (!event.toolCallId) return;
    const tid = String(event.toolCallId);
    if (event.args !== undefined) this.toolArgs.set(tid, event.args ?? {});
    this.emit({
      sessionUpdate: "tool_call_update",
      toolCallId: tid,
      title: String(event.toolName || "tool"),
      status: "in_progress",
      ...(event.partialResult !== undefined ? {rawOutput: event.partialResult} : {}),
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
    if (!event.toolCallId) return;
    const tid = String(event.toolCallId);
    if (run) run.activeTools.delete(tid);
    const toolName = String(event.toolName || "").toLowerCase();
    const cachedArgs = this.toolArgs.get(tid);
    this.toolArgs.delete(tid);
    const args = event.args ?? cachedArgs ?? null;
    const content = this.piEditDiffContent(toolName, event.result, args);
    const structured = event.result && typeof event.result === "object" ? event.result.structuredContent : null;
    const exitCode = structured && typeof structured.exit_code === "number"
      ? structured.exit_code
      : (event.result?.details && typeof event.result.details.exitCode === "number" ? event.result.details.exitCode : null);
    const terminalMeta = (toolName === "bash" || toolName === "powershell") && typeof exitCode === "number"
      ? {terminal_exit: {terminal_id: tid, exit_code: exitCode}}
      : null;
    this.emit({
      sessionUpdate: "tool_call_update",
      toolCallId: tid,
      title: String(event.toolName || "tool"),
      status: event.isError === true ? "failed" : "completed",
      ...(event.result !== undefined ? {rawOutput: event.result} : {}),
      ...(content.length ? {content} : {}),
      ...(terminalMeta ? {_meta: terminalMeta} : {}),
    });
  }

  async prompt(sessionId, promptBlocks, options = {}) {
    await this.start();
    if (this.activePrompt) throw new Error("Pi 正在处理上一轮请求");
    const {message, images} = toPiPrompt(promptBlocks);
    const stallTimeoutMs = options.stallTimeoutMs === 0
      ? 0
      : (Number(options.stallTimeoutMs) > 0 ? Number(options.stallTimeoutMs) : 300_000);
    const run = {
      sessionId: String(sessionId || ""),
      finished: false,
      cancelled: false,
      aborted: false,
      lastError: null,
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
    this.request("prompt", {message, ...(images.length ? {images} : {})}, PI_PROMPT_ACCEPT_TIMEOUT_MS).then(data => {
      if (data?.disposition === "handled" && !run.finished) {
        this.finishPrompt(run, null, false);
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
      const commands = Array.isArray(data?.commands) ? data.commands : [];
      this._commandsEmittedFor = key;
      if (!commands.length) return;
      this.emit({
        sessionUpdate: "available_commands_update",
        availableCommands: commands.map(command => ({
          name: String(command.name || ""),
          description: String(command.description || ""),
        })).filter(command => command.name),
      });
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
    if (emitStats) {
      const stats = await this.request("get_session_stats", {}, 5000).catch(() => null);
      const context = stats && typeof stats === "object" ? stats.contextUsage : null;
      if (context && typeof context.tokens === "number" && context.tokens > 0) {
        this.emit({
          sessionUpdate: "usage_update",
          used: context.tokens,
          size: typeof context.contextWindow === "number" ? context.contextWindow : undefined,
        });
      }
      if (run.lastError) {
        run.reject(new Error(run.lastError));
        return;
      }
    }
    run.resolve({stopReason: run.cancelled ? "cancelled" : "end_turn", usage: normalizedUsage(run.usage)});
  }

  failPrompt(run, error) {
    if (!run || run.finished) return;
    run.finished = true;
    clearTimeout(run.stallTimer);
    if (this.activePrompt === run) this.activePrompt = null;
    this.activeProcs.delete(run);
    run.reject(error);
  }

  async cancel(sessionId, {graceMs = 2500} = {}) {
    if (!this.child || this.closed) return;
    const run = this.activePrompt;
    if (!run) return;
    if (sessionId && run.sessionId && sessionId !== run.sessionId) return;
    run.cancelled = true;
    try { this.write({type: "abort"}); } catch {}
    if (graceMs <= 0) return;
    const timer = setTimeout(() => {
      if (run.finished) return;
      // Abort did not settle in time; recycle the child so the next turn
      // resumes a clean session instead of queueing behind a stuck run.
      this.finishPrompt(run, null, false);
      this.close();
    }, graceMs);
    timer.unref?.();
  }

  async sessionMeta(stateOverride = null) {
    const state = stateOverride || await this.request("get_state", {}, PI_COMMAND_TIMEOUT_MS);
    this._state = state;
    const [modelsData, levelsData] = await Promise.all([
      this.request("get_available_models", {}, 15_000).catch(() => null),
      this.request("get_available_thinking_levels", {}, 15_000).catch(() => null),
    ]);
    this._availableModels = Array.isArray(modelsData?.models) ? modelsData.models : [];
    this._thinkingLevels = Array.isArray(levelsData?.levels) ? levelsData.levels : [];
    const currentModel = wireModelId(state.model);
    const modelOptions = this._availableModels.map(model => ({
      value: wireModelId(model) || String(model.id || ""),
      name: String(model.name || model.id || ""),
      description: String(model.provider || ""),
    })).filter(option => option.value);
    const configOptions = [{
      id: "model",
      name: "模型",
      category: "model",
      currentValue: currentModel || "",
      options: modelOptions,
    }];
    if (this._thinkingLevels.length) {
      configOptions.push({
        id: "thought_level",
        name: "推理强度",
        category: "thought_level",
        currentValue: String(state.thinkingLevel || "off"),
        options: this._thinkingLevels.map(level => ({value: level, name: level})),
      });
    }
    this._commandsEmittedFor = "";
    return {
      sessionId: String(state.sessionId || ""),
      models: {
        currentModelId: currentModel,
        availableModels: modelOptions.map(option => ({
          modelId: option.value,
          name: option.name,
          description: option.description,
        })),
      },
      configOptions,
      modes: {availableModes: [], currentModeId: null},
    };
  }

  async newSession(cwd, _mcpServers = [], _additionalDirectories = []) {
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

  findSessionFile(sessionId) {
    const clean = String(sessionId || "").trim();
    if (!clean) return null;
    const override = String(this.env?.PI_CODING_AGENT_SESSION_DIR || process.env.PI_CODING_AGENT_SESSION_DIR || "").trim();
    const overridePath = override ? this.expandHome(override) : "";
    const roots = [...new Set([
      overridePath ? (path.isAbsolute(overridePath) ? overridePath : path.resolve(this.cwd, overridePath)) : "",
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

  async setModel(_sessionId, modelId) {
    await this.start();
    const fallbackProvider = this._state?.model?.provider || "";
    const parsed = splitWireModel(modelId, fallbackProvider);
    if (!parsed) throw new Error(`无效的 Pi 模型标识：${modelId}`);
    const model = await this.request("set_model", {provider: parsed.provider, modelId: parsed.modelId}, PI_COMMAND_TIMEOUT_MS);
    this._state = {...(this._state || {}), model};
    return model;
  }

  async setMode(_sessionId, _modeId) {
    await this.start();
    return {};
  }

  async setConfigOption(sessionId, configId, value) {
    await this.start();
    if (configId === "model") {
      await this.setModel(sessionId, value);
      return {configOptions: (await this.sessionMeta()).configOptions};
    }
    if (configId === "thought_level" || configId === "thought" || configId === "effort" || configId === "thinking") {
      const level = piThinkingLevel(value);
      if (!level) throw new Error(`Pi 不支持推理强度：${value}`);
      await this.request("set_thinking_level", {level}, PI_COMMAND_TIMEOUT_MS);
      return {configOptions: (await this.sessionMeta()).configOptions};
    }
    throw new Error(`Pi 不支持配置项：${configId}`);
  }

  async closeSession(_sessionId) {
    // Pi keeps one active session per process; the next newSession call replaces it.
    return {ok: true};
  }

  async listSessions() {
    return {sessions: [], nextCursor: null};
  }

  async forkSession() {
    return null;
  }

  failAll(error) {
    for (const entry of this.pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(error);
    }
    this.pending.clear();
    this.toolArgs.clear();
    if (this.activePrompt) this.failPrompt(this.activePrompt, error);
  }

  close() {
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
