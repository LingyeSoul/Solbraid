import fs from "node:fs/promises";
import fsSync from "node:fs";
import net from "node:net";
import path from "node:path";
import {randomUUID, createHash} from "node:crypto";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {loadMcpServersForClaude} from "./extension-sync.mjs";
import {loadEffectiveUserEnv} from "./env-ssh-hub.mjs";
import {applyClaudeProviderEnv, resolveCliInstallation} from "./cli-components.mjs";
import {readDownloadNetwork, downloadEnvironment} from "./download-network.mjs";
import {captureFileCheckpoint, resolveSafeHomePath} from "./safe-file-io.mjs";
import {historyWindow, historyResponse, readHistoryChunk} from "./session-history.mjs";
import {interruptClaudeTurn} from "./claude-turn-lifecycle.mjs";
import {ClaudeRemoteTransport, NativeRemoteControlDaemonManager, RemoteEndpointStore} from "./native-remote-bridges.mjs";
import {stripLocalOnlyToolsForRemote} from "./security-policy.mjs";
import {createDelegateMcpHandler} from "./delegate-mcp.mjs";
import {createPluginControlMcpHandler} from "./plugin-mcp.mjs";
import {callHostControl} from "./solbraid-ctl-client.mjs";
import {normalizeWebSearchConfig, webSearchConfigured, createWebSearchMcpHandler, WEB_SEARCH_TOOL_NAME} from "./web-search-proxy.mjs";
import {WEB_FETCH_TOOL_NAME} from "./web-fetch-proxy.mjs";
import {listClaudeSubagentsMerged, getClaudeSubagentMessagesMerged} from "./claude-subagents.mjs";
net.setDefaultAutoSelectFamilyAttemptTimeout?.(500);
let installation = null;
let sdkDirectory = null;
let executable = null;
let sdk = null;
let fallbackWarning = null;

async function loadSdkForInstallation(inst) {
  return await import(`${inst.sdkDirectory}/sdk.mjs`);
}

const CLAUDE_SDK_FREE_METHODS = new Set(["initialize", "session/close", "session/active", "session/hasTranscript", "remote/controlStatus", "remote/controlStop"]);

async function ensureSdkLoaded() {
  if (sdk) return;
  installation = await resolveCliInstallation("claude");
  fallbackWarning = installation.warning || null;
  if (!installation.binary || !installation.sdkDirectory) {
    throw new Error("Claude Code 未安装，请在应用内下载安装后再试");
  }
  sdkDirectory = installation.sdkDirectory;
  executable = installation.binary;
  try {
    sdk = await loadSdkForInstallation(installation);
  } catch (error) {
    throw new Error(`Claude Code SDK 加载失败：${error?.message || error}`);
  }
}
const delegateTools = new Set([
  "mcp__galiais__delegate_to_codex",
  "mcp__galiais__delegate_to_agent",
  "mcp__galiais__delegate_start",
  "mcp__galiais__delegate_wait",
  "mcp__galiais__delegate_status",
  "mcp__galiais__delegate_list",
]);

/**
 * 将 JSON-RPC 处理器封装为 Claude Agent SDK 原生进程内 MCP 服务器（type: "sdk"）：
 * 零子进程、零 Unix Socket、零 stdio 管道断流，在 claude-host.mjs 内存内直接响应。
 */
function createInProcessSdkMcpServer(name, handler, {alwaysLoad = false, timeout} = {}) {
  let activeTransport = null;
  return {
    type: "sdk",
    name,
    ...(alwaysLoad ? {alwaysLoad: true} : {}),
    ...(typeof timeout === "number" && timeout >= 1000 ? {timeout} : {}),
    instance: {
      async connect(transport) {
        activeTransport = transport;
        transport.onmessage = message => {
          void Promise.resolve(handler(message)).then(reply => {
            if (reply && !transport.isClosed) return transport.send(reply);
          }).catch(() => {});
        };
        await transport.start?.();
      },
      async close() {
        const t = activeTransport;
        activeTransport = null;
        if (t && !t.isClosed) await t.close?.();
      },
    },
  };
}
const ARTIFACTS_APPEND_PROMPT = [
  "You are running inside Solbraid mobile workspace with an offline Artifact Studio renderer.",
  "When the user asks for an interactive app, UI mockup, dashboard, chart, diagram, SVG illustration, React widget, or formatted LaTeX document, wrap the complete deliverable in an <antArtifact> tag:",
  '<antArtifact identifier="short-kebab-id" type="MIME_TYPE" title="Descriptive Title">...complete self-contained content...</antArtifact>',
  "Supported MIME_TYPE values: text/html (offline single-file HTML/CSS/JS, zero external CDN links), image/svg+xml (clean standalone SVG with viewBox), application/vnd.ant.mermaid (Mermaid flowchart/sequence/state/class/er/pie/gantt/mindmap/xychart-beta), text/latex (complete LaTeX document or formula sheet), application/vnd.ant.react (self-contained JSX component), text/markdown, text/csv.",
  "Reuse the same identifier when revising an existing artifact so Solbraid tracks versions cleanly. For normal code edits in the repository, continue using file tools as usual.",
  "Cross-session reading: when the user shares a Solbraid session link like sb://s/agy/<id> or solbraid://session/<engine>/<sessionId>, read that session's messages across any engine via Bash: `solbraid session read \"<link>\"` (supports `--tail N`, `--offset N --limit N`, `--query <kw>`, `--include-tools`), or list sessions via `solbraid session list`.",
].join("\n");

/**
 * The custom provider's backend can't search by itself, so the CLI gets a
 * plain function tool and the host searches. Claude Code's own WebSearch is
 * disallowed at open, since it would send a server tool the backend rejects.
 */
const PROXIED_WEB_SEARCH_APPEND_PROMPT = [
  ARTIFACTS_APPEND_PROMPT,
  "",
  "Web search is available through the `web_search` tool, which runs in the host and answers with the pages it found, each with its URL. Never claim you searched without calling it, and cite the URLs you use.",
  "A page can be read with the `web_fetch` tool, which runs in the host and returns the page's text (HTML as Markdown). A long page comes in parts: call it again with `offset` to read on.",
].join("\n");

/** The search tool's in-process MCP server; its config is held for the session's life. */
function webSearchToolServer(searchConfig, configError) {
  return createInProcessSdkMcpServer("websearch", createWebSearchMcpHandler(searchConfig, configError), {alwaysLoad: true, timeout: 2 * 60 * 1000});
}

const maximumFrame = 8 * 1024 * 1024 - 1024;
const sessions = new Map(), prompts = new Map(), opening = new Set(), operations = new Set();
const pendingDeleteIds = new Set();
const prewarmedSpares = new Map(); // cwd -> {spare, createdAt, cwd}
const PREWARM_TTL_MS = 5 * 60 * 1000;
const remoteEndpoints = new RemoteEndpointStore();
const remoteControlDaemons = new NativeRemoteControlDaemonManager({
  onEvent: info => event("claude/remoteControlStatus", info),
});
let initialized = false, closing = false;

function disposePrewarmedSpare(key) {
  const entry = prewarmedSpares.get(key);
  if (!entry) return;
  prewarmedSpares.delete(key);
  if (entry.timer) clearTimeout(entry.timer);
  try { entry.spare?.close?.(); } catch {}
}

function disposeAllPrewarmedSpares() {
  for (const key of [...prewarmedSpares.keys()]) disposePrewarmedSpare(key);
}

function notifyPowerGuardHarden(targetPid = process.pid) {
  if (process.platform !== "linux" || !targetPid) return;
  let fd = -1;
  try {
    const muxDir = process.env.GALIAIS_MUX_DIR || path.join(process.env.HOME || "/home/agent", ".galiais", "mux");
    fd = fsSync.openSync(path.join(muxDir, "guard.ctl"), fsSync.constants.O_WRONLY | fsSync.constants.O_NONBLOCK);
    fsSync.writeSync(fd, `HARDEN ${targetPid}\n`);
  } catch {} finally {
    if (fd >= 0) { try { fsSync.closeSync(fd); } catch {} }
  }
}

async function prewarmClaudeSpare({cwd = "/home/agent/workspace"} = {}) {
  if (typeof sdk?.prewarm !== "function" || closing) return {ok: false, supported: false};
  const resolvedCwd = await directory(cwd).catch(() => "/home/agent");
  const existing = prewarmedSpares.get(resolvedCwd);
  if (existing && Date.now() - existing.createdAt < PREWARM_TTL_MS) {
    return {ok: true, supported: true, reused: true, cwd: resolvedCwd};
  }
  disposePrewarmedSpare(resolvedCwd);
  while (prewarmedSpares.size >= 2) {
    const oldest = prewarmedSpares.keys().next().value;
    disposePrewarmedSpare(oldest);
  }
  try {
    const userEnv = await loadEffectiveUserEnv(resolvedCwd, process.env.PATH || "").catch(() => ({}));
    const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
    for (const [k, v] of Object.entries(env)) if (v === undefined) delete env[k];
    const spare = await sdk.prewarm({
      options: {cwd: resolvedCwd, env, pathToClaudeCodeExecutable: executable, sandbox: {enabled: false}},
    });
    if (closing) {
      try { spare?.close?.(); } catch {}
      return {ok: false, supported: true, error: "host closing"};
    }
    const timer = setTimeout(() => disposePrewarmedSpare(resolvedCwd), PREWARM_TTL_MS);
    timer.unref?.();
    prewarmedSpares.set(resolvedCwd, {spare, createdAt: Date.now(), cwd: resolvedCwd, timer});
    notifyPowerGuardHarden(process.pid);
    return {ok: true, supported: true, reused: false, cwd: resolvedCwd};
  } catch (err) {
    return {ok: false, supported: true, error: err?.message || String(err)};
  }
}

function takePrewarmedSpare(cwd) {
  const entry = prewarmedSpares.get(cwd);
  if (!entry) return null;
  prewarmedSpares.delete(cwd);
  if (entry.timer) clearTimeout(entry.timer);
  if (Date.now() - entry.createdAt >= PREWARM_TTL_MS) {
    try { entry.spare?.close?.(); } catch {}
    return null;
  }
  return entry.spare || null;
}
let cachedProbeModels = null, cachedProbeAgents = null;
if (process.getuid() === 0) throw new Error("Claude Code must not run as root");

function object(value, label) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) throw new Error(label + " must be an object");
  return value;
}
function string(value, label, maximum = 4096) {
  if (typeof value !== "string" || !value.length || value.length > maximum || value.includes("\0")) throw new Error("Invalid " + label);
  return value;
}
function uuid(value) {
  if (typeof value !== "string" || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(value)) throw new Error("Invalid session identity");
  return value;
}
async function directory(value) {
  const requested = string(value, "working directory");
  if (!path.isAbsolute(requested)) throw new Error("Working directory must be absolute");
  const actual = await fs.realpath(requested);
  if (!(await fs.stat(actual)).isDirectory()) throw new Error("Working directory is not a directory");
  return actual;
}
function output(packet) {
  if (closing) return;
  const frame = JSON.stringify(packet) + "\n";
  if (Buffer.byteLength(frame) > maximumFrame || process.stdout.writableLength + Buffer.byteLength(frame) > 16 * 1024 * 1024)
    throw new Error("Claude Code transport output limit exceeded; the operation was not replayed");
  process.stdout.write(frame);
}
function event(method, params) { output({method, params}); }
function inputQueue() {
  const values = [];
  let wake, ended = false;
  return {
    push(value) {
      if (ended) throw new Error("Claude Code input has closed");
      if (values.length >= 16) throw new Error("Claude Code input queue is full");
      if (wake) { const resolve = wake; wake = undefined; resolve({value,done:false}); } else values.push(value);
    },
    close() { ended = true; values.length = 0; wake?.({done:true}); wake = undefined; },
    [Symbol.asyncIterator]() {return this;},
    next() {return values.length ? Promise.resolve({value:values.shift(),done:false}) : ended ? Promise.resolve({done:true}) : new Promise(resolve=>{wake=resolve;});}
  };
}
function ask(session, kind, details, signal) {
  if (signal.aborted || session.closed) return Promise.reject(new Error("Claude Code request was cancelled"));
  if (prompts.size >= 64) return Promise.reject(new Error("Too many unanswered Claude Code requests"));
  const id = "claude-" + randomUUID();
  return new Promise((resolve,reject)=>{
    const abort = ()=>finish(undefined,new Error("Claude Code request was cancelled"));
    function finish(result, error) {
      if (!prompts.delete(id)) return;
      signal.removeEventListener("abort",abort);
      event("galiais/requestResolved",{id,sessionId:session.id});
      error ? reject(error) : resolve(result);
    }
    prompts.set(id,{session,kind,finish});
    signal.addEventListener("abort",abort,{once:true});
    try { output({id,method:"galiais/userRequest",params:{sessionId:session.id,kind,...details}}); }
    catch(error) {finish(undefined,error);}
  });
}
function answer(packet) {
  const pending = prompts.get(packet.id);
  if (!pending) throw new Error("Claude Code request is no longer pending; no answer was sent");
  if (packet.error) {pending.finish(undefined,new Error("The user cancelled the request"));return;}
  const result = object(packet.result,"User response");
  if (pending.kind === "permission") {
    if (result.behavior === "allow") {
      if (result.updatedInput !== undefined) object(result.updatedInput,"Tool input");
      let updatedPermissions;
      if (result.updatedPermissions !== undefined) {
        if (!Array.isArray(result.updatedPermissions)) throw new Error("updatedPermissions must be an array");
        const allowedTypes = new Set(["addRules","replaceRules","removeRules","setMode","addDirectories","removeDirectories"]);
        for (const u of result.updatedPermissions) {
          object(u,"Permission update");
          if (!allowedTypes.has(u.type)) throw new Error("Unsupported permission update type: " + u.type);
        }
        updatedPermissions = result.updatedPermissions;
      }
      const classification = ["user_temporary","user_permanent","config"].includes(result.decisionClassification)
        ? result.decisionClassification : undefined;
      pending.finish({
        behavior:"allow",
        ...(result.updatedInput === undefined ? {} : {updatedInput:result.updatedInput}),
        ...(updatedPermissions === undefined ? {} : {updatedPermissions}),
        ...(classification === undefined ? {} : {decisionClassification:classification}),
      });
    } else if (result.behavior === "deny") {
      pending.finish({
        behavior:"deny",
        message:string(result.message,"denial reason"),
        interrupt:result.interrupt === true,
        decisionClassification:"user_reject",
      });
    } else throw new Error("Invalid permission decision");
  } else if (pending.kind === "delegate") {
    if (result.behavior !== "completed" && result.behavior !== "failed") throw new Error("Invalid delegation result");
    pending.finish({ok:result.behavior === "completed",text:typeof result.text === "string" ? result.text.slice(0,maximumFrame / 2) : ""});
  } else if (pending.kind === "elicitation") {
    if (!["accept","decline","cancel"].includes(result.action)) throw new Error("Invalid input decision");
    if (result.content !== undefined) object(result.content,"Input response");
    pending.finish({action:result.action,...(result.content === undefined ? {} : {content:result.content})});
  } else {
    if (result.behavior !== "completed" && result.behavior !== "cancelled") throw new Error("Invalid dialog result");
    pending.finish(result.behavior === "cancelled" ? {behavior:"cancelled"} : {behavior:"completed",result:result.result});
  }
}
function closeSession(session) {
  if (session.closed) return;
  session.closed = true;
  session.busy = false;
  session.finishTurn?.();
  session.input.close();
  for (const prompt of [...prompts.values()]) if (prompt.session === session) prompt.finish(undefined,new Error("Claude Code session was closed"));
  try {
    if (session.remoteTransport) session.remoteTransport.close();
    else if (session.query) session.query.close(); else session.warm?.close();
  } finally {
    session.controller.abort();sessions.delete(session.id);
    if (Array.isArray(session.inProcessSdkServers)) {
      for (const srv of session.inProcessSdkServers) {
        try { void srv?.instance?.close?.().catch?.(() => {}); } catch {}
      }
      session.inProcessSdkServers = [];
    }
    if (session.delegation) {
      session.delegation.close?.();
      if (session.delegation.server) session.delegation.server.close();
      if (session.delegation.path) fs.rm(session.delegation.path, {force: true}).catch(() => {});
    }
  }
}
function getSession(params) {
  const session = sessions.get(uuid(params.sessionId));
  if (!session || session.closed || (!session.query && !session.remoteTransport)) throw new Error("Claude Code session is not connected");
  return session;
}
// 跨会话共享的 Claude 委派任务注册表（并同步到 agent-hub 统一控制总线，供 Antigravity/Codex/其他 Claude 会话跨会话只读查询与等待）。
const claudeDelegationJobs = new Map();
const MAX_CLAUDE_DELEGATION_JOBS = 64;

function pruneClaudeDelegationJobs() {
  if (claudeDelegationJobs.size <= MAX_CLAUDE_DELEGATION_JOBS) return;
  const done = [...claudeDelegationJobs.values()]
    .filter(j => j.status !== "running")
    .sort((a, b) => (a.finishedAt || a.startedAt) - (b.finishedAt || b.startedAt));
  while (claudeDelegationJobs.size > MAX_CLAUDE_DELEGATION_JOBS && done.length > 0) {
    claudeDelegationJobs.delete(done.shift().jobId);
  }
}

function summarizeClaudeDelegationJob(job, includeText = true, currentSessionId = "") {
  return {
    jobId: job.jobId,
    status: job.status,
    sourceAgent: job.sourceAgent || "claude",
    sourceSessionId: job.sourceSessionId || null,
    targetAgent: job.targetAgent || "inherit",
    description: job.description || null,
    model: job.model || null,
    effort: job.effort || null,
    serviceTier: job.serviceTier || null,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    elapsedMs: Math.max(0, (job.finishedAt || Date.now()) - job.startedAt),
    ...(currentSessionId ? {sameSession: job.sourceSessionId === currentSessionId} : {}),
    ...(job.status !== "running" ? {ok: job.ok === true} : {}),
    ...(includeText && job.status !== "running" ? {text: job.text || ""} : {}),
  };
}

function syncClaudeDelegationJobToHub(job) {
  void callHostControl("delegateRecord", {
    jobId: job.jobId,
    sourceAgent: job.sourceAgent || "claude",
    sourceSessionId: job.sourceSessionId || "",
    parentKey: job.sourceSessionId ? `claude:${job.sourceSessionId}` : "claude",
    targetAgent: job.targetAgent || "",
    description: job.description || "",
    model: job.model || "",
    effort: job.effort || "",
    serviceTier: job.serviceTier || "",
    status: job.status,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    ok: job.ok === true,
    text: job.status !== "running" ? (job.text || "") : "",
    ownerPid: process.pid,
  }).catch(() => {});
}

// 进程内零子进程委派控制器：直接通过 ask(session, "delegate", ...) 驱动宿主子代理，同时支持跨会话/跨 Agent 读取与等待。
function createSessionDelegationController(session) {
  const sessionWaiters = new Set();
  const startJob = payload => {
    const jobId = `cdel-${randomUUID().slice(0, 12)}`;
    const details = {
      ...(payload.targetAgent ? {targetAgent: payload.targetAgent} : {}),
      task: payload.task,
      cwd: session.cwd,
      ...(payload.description ? {description: payload.description} : {}),
      ...(payload.model ? {model: payload.model} : {}),
      ...(payload.effort ? {effort: payload.effort} : {}),
      ...(payload.serviceTier ? {serviceTier: payload.serviceTier} : {}),
      ...(payload.resumeSessionId ? {resumeSessionId: payload.resumeSessionId} : {}),
    };
    const job = {
      jobId,
      sourceAgent: "claude",
      sourceSessionId: session.id || "",
      targetAgent: payload.targetAgent || "",
      description: payload.description || "",
      model: payload.model || "",
      effort: payload.effort || "",
      serviceTier: payload.serviceTier || "",
      status: "running",
      startedAt: Date.now(),
      finishedAt: null,
      ok: false,
      text: "",
      waiters: new Set(),
    };
    claudeDelegationJobs.set(jobId, job);
    pruneClaudeDelegationJobs();
    syncClaudeDelegationJobToHub(job);
    ask(session, "delegate", details, session.controller.signal)
      .then(
        res => { job.ok = res?.ok === true; job.text = String(res?.text ?? ""); job.status = job.ok ? "completed" : "failed"; },
        err => { job.ok = false; job.text = err?.message || String(err); job.status = "failed"; },
      )
      .finally(() => {
        job.finishedAt = Date.now();
        for (const w of job.waiters) w();
        job.waiters.clear();
        pruneClaudeDelegationJobs();
        syncClaudeDelegationJobToHub(job);
      });
    return job;
  };
  const waitJob = async (jobId, timeoutMs, signal) => {
    const cleanId = String(jobId || "").trim();
    const job = claudeDelegationJobs.get(cleanId);
    if (!job) {
      const reply = await callHostControl("delegateWait", {jobId: cleanId, timeoutMs}, {timeoutMs: 0, signal});
      if (!reply?.ok) return {ok: false, text: reply?.error || `未找到委派任务：${cleanId}`};
      const data = reply.data || {};
      return {ok: data.status === "running" || data.ok === true, text: typeof data.text === "string" ? data.text : "", data};
    }
    if (job.status !== "running") return {ok: job.ok, text: job.text, data: summarizeClaudeDelegationJob(job, true, session.id)};
    return await new Promise(resolve => {
      let timer = null;
      const cleanup = () => {
        if (timer) clearTimeout(timer);
        if (signal) signal.removeEventListener("abort", onAbort);
        job.waiters.delete(onDone);
        sessionWaiters.delete(waiterEntry);
      };
      const onDone = () => {
        cleanup();
        resolve({ok: job.ok, text: job.text, data: summarizeClaudeDelegationJob(job, true, session.id)});
      };
      const onAbort = () => {
        cleanup();
        resolve({ok: false, text: "委派等待已取消", data: {...summarizeClaudeDelegationJob(job, false, session.id), cancelled: true}});
      };
      const waiterEntry = {onAbort};
      job.waiters.add(onDone);
      sessionWaiters.add(waiterEntry);
      if (signal) {
        if (signal.aborted) { onAbort(); return; }
        signal.addEventListener("abort", onAbort, {once: true});
      }
      if (timeoutMs > 0) {
        timer = setTimeout(() => {
          cleanup();
          resolve({ok: true, text: "", data: {...summarizeClaudeDelegationJob(job, false, session.id), timedOut: true}});
        }, timeoutMs);
      }
    });
  };
  const invoke = async (op, payload, signal) => {
    if (op === "run") {
      const job = startJob(payload);
      return await waitJob(job.jobId, 0, signal);
    }
    if (op === "start") {
      const job = startJob(payload);
      return {ok: true, data: summarizeClaudeDelegationJob(job, false, session.id)};
    }
    if (op === "wait") {
      const ms = Number(payload.timeoutSec) > 0 ? Math.round(Number(payload.timeoutSec) * 1000) : 90_000;
      return await waitJob(payload.jobId, ms, signal);
    }
    if (op === "status") {
      const cleanId = String(payload.jobId || "").trim();
      const job = claudeDelegationJobs.get(cleanId);
      if (job) return {ok: true, data: summarizeClaudeDelegationJob(job, true, session.id)};
      const reply = await callHostControl("delegateStatus", {jobId: cleanId}, {signal});
      if (!reply?.ok) return {ok: false, text: reply?.error || `未找到委派任务：${cleanId}`};
      return {ok: true, data: reply.data};
    }
    if (op === "list") {
      const merged = new Map();
      const hubReply = await callHostControl("delegateList", {}, {signal}).catch(() => null);
      if (hubReply?.ok && Array.isArray(hubReply.data?.jobs)) {
        for (const item of hubReply.data.jobs) {
          if (item?.jobId) merged.set(item.jobId, item);
        }
      }
      for (const job of claudeDelegationJobs.values()) {
        merged.set(job.jobId, summarizeClaudeDelegationJob(job, false, session.id));
      }
      const list = [...merged.values()]
        .sort((a, b) => (Number(b.startedAt) || 0) - (Number(a.startedAt) || 0))
        .slice(0, MAX_CLAUDE_DELEGATION_JOBS);
      return {ok: true, data: {jobs: list, runningCount: list.filter(j => j.status === "running").length}};
    }
    return {ok: false, text: `未知委派操作：${op}`};
  };
  const handler = createDelegateMcpHandler({enabled: true, invoke, serverName: "galiais", serverVersion: "2.0.0"});
  const sdkServer = createInProcessSdkMcpServer("galiais", handler, {alwaysLoad: true, timeout: 2 * 60 * 60 * 1000});
  return {
    sdkServer,
    close() {
      for (const waiter of [...sessionWaiters]) waiter.onAbort();
      sessionWaiters.clear();
      void sdkServer.instance.close().catch(() => {});
    },
  };
}
function inferCustomContextWindow(model) {
  const m = String(model || "").trim().toLowerCase();
  if (!m) return 200_000;
  if (m.includes("[1m]") || m.includes("1m-context") || m.startsWith("gemini") || m.includes("gemini-") || m.startsWith("gpt-4.1")) return 1_000_000;
  if (m.startsWith("gpt-5") || m.includes("codex")) return 272_000;
  if (m.includes("qwen3") || m.includes("qwen-3")) return 262_144;
  if (m.includes("kimi") || m.includes("moonshot") || m.includes("grok-4") || m.includes("grok-3") || m.includes("doubao")) return 256_000;
  if (m.includes("deepseek") || m.includes("glm-4") || m.includes("gpt-4") || m.includes("gpt-oss") || m.includes("qwen")) return 128_000;
  return 200_000;
}

function appendStderrTail(session, chunk) {
  const text = String(chunk ?? "");
  if (!text) return;
  const next = (session.stderrTail || "") + text;
  session.stderrTail = next.length > 4096 ? next.slice(-4096) : next;
}

function summarizeStderr(raw) {
  const cleaned = String(raw || "")
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(l => l && !l.includes("CLAUDE_SDK_MCP_SERVERS_ARGV_DEPRECATED"))
    .slice(-6)
    .join(" | ");
  return cleaned.slice(-600);
}

function withStderrContext(message, stderrTail) {
  const tail = summarizeStderr(stderrTail);
  if (!tail || String(message || "").includes(tail)) return String(message || "Claude Code 执行失败");
  return `${message}（stderr: ${tail}）`;
}

// null means "follow the CLI defaults"; only an explicit "disabled" is normalized.
const CLAUDE_WEB_SEARCH_MODES = new Set(["disabled", "live"]);
const WEB_SEARCH_TOOLS = new Set(["WebSearch", "WebFetch"]);

function webSearchMode(raw) {
  if (raw === undefined || raw === null) return null;
  if (!CLAUDE_WEB_SEARCH_MODES.has(raw)) throw new Error(`Invalid web search mode: ${JSON.stringify(raw)}`);
  return raw;
}

/**
 * Apply a live web-search switch to a connected session without reopening it.
 * A proxied session's search is the host's own tool, whose calls are refused
 * by canUseTool while search is off; the CLI's tool set stays as it opened.
 */
async function applyWebSearchMode(session, mode) {
  if (!session.hostWebSearch) {
    const options = mode === "disabled"
      ? {disallowedTools: [...WEB_SEARCH_TOOLS]}
      : {disallowedTools: [], allowedTools: ["WebSearch"]};
    await session.query.applyFlagSettings(options);
  }
  session.webSearch = mode;
}

/**
 * The web-search config the app sent with the session, and why it is unusable.
 * A damaged config doesn't block the conversation: the search tool answers
 * with the error, which names what to fix.
 */
function resolveWebSearchConfig(params) {
  try {
    return {config: normalizeWebSearchConfig(params.webSearchConfig ?? {}), error: ""};
  } catch (error) {
    return {config: null, error: `网页搜索配置无效：${error?.message || error}`};
  }
}

/** Whether the host searches in place of the CLI: a custom provider, a search API set up, and search not turned off. */
function proxiedWebSearchFor(params) {
  if (params.customProvider !== true || webSearchMode(params.webSearch) === "disabled") return false;
  return params.webSearchError !== "" || webSearchConfigured(params.webSearchConfig);
}

/** Short digest of a config's key for the session fingerprint; the key itself is never put there. */
function webSearchKeyDigest(config) {
  return config.key ? createHash("sha256").update(config.key).digest("hex").slice(0, 16) : "";
}

function buildSessionFingerprint(params, cwd, env, permissionMode, thinkingDisplay) {
  return JSON.stringify({
    cwd,
    customProvider: params.customProvider === true,
    baseUrl: env.ANTHROPIC_BASE_URL || "",
    model: params.model ?? "",
    permissionMode,
    effort: params.effort ?? null,
    thinkingDisplay,
    fastMode: params.fastMode ?? null,
    webSearch: webSearchMode(params.webSearch),
    proxiedWebSearch: proxiedWebSearchFor(params),
    webSearchApi: params.webSearchConfig?.api ?? "",
    webSearchUrl: params.webSearchConfig?.url ?? "",
    webSearchKey: webSearchKeyDigest(params.webSearchConfig ?? {}),
    webSearchConfigError: params.webSearchError !== "",
    ultracode: params.ultracode === true,
    fallbackModel: typeof params.fallbackModel === "string" ? params.fallbackModel.trim() : "",
    maxBudgetUsd: typeof params.maxBudgetUsd === "number" && Number.isFinite(params.maxBudgetUsd) ? params.maxBudgetUsd : null,
    additionalDirectories: Array.isArray(params.additionalDirectories) ? [...params.additionalDirectories].map(String).sort() : [],
    promptSuggestions: params.promptSuggestions === true,
    precomputeCompactionEnabled: params.precomputeCompactionEnabled === true,
    allowDelegation: params.allowDelegation === true,
    promptCacheTtl: params.promptCacheTtl ?? "",
    commitAttribution: params.commitAttribution !== false,
    artifactsEnabled: params.artifactsEnabled !== false,
  });
}

async function openRemoteClaudeSession(id, params, endpoint) {
  const session = {
    id,
    cwd: endpoint.remoteCwd || params.cwd || "/home/agent/workspace",
    controller: new AbortController(),
    input: inputQueue(),
    closed: false,
    busy: false,
    isRemote: true,
    remoteEndpointId: endpoint.id,
    remoteKind: endpoint.kind,
    stderrTail: "",
    lastActivity: Date.now(),
    configFingerprint: `remote:${endpoint.id}:${endpoint.kind}:${params.model || ""}:${params.permissionMode || ""}`,
  };
  sessions.set(id, session);
  const tr = new ClaudeRemoteTransport(endpoint, {
    onMessage: msg => {
      session.lastActivity = Date.now();
      if (msg?.type === "result") {
        session.busy = false;
        session.finishTurn?.();
      }
      event("claude/message", {sessionId: id, message: msg, remote: true});
    },
    onClose: info => {
      if (!session.closed) {
        event("claude/sessionClosed", {sessionId: id, reason: info?.stderr || `远端 Claude 连接已关闭（${info?.reason || "closed"}）`, remote: true});
      }
      closeSession(session);
    },
    onStatus: st => event("claude/remoteStatus", {sessionId: id, ...st}),
  });
  session.remoteTransport = tr;
  let conn;
  try {
    conn = await tr.connect({
      resumeSessionId: params.resume || "",
      model: params.model || "",
      permissionMode: params.permissionMode || "",
    });
  } catch (err) {
    closeSession(session);
    throw err;
  }
  return {
    sessionId: id,
    cwd: session.cwd,
    remote: true,
    transport: conn.transport,
    endpointId: endpoint.id,
    localOnlyGuarded: endpoint.localOnlyGuard !== false,
  };
}

async function openSession(params) {
  if (params.trustProject !== true) throw new Error("Confirm that you trust this project before loading its Claude Code configuration");
  const requestedId = params.resume ?? params.sessionId;
  const id = requestedId === undefined ? randomUUID() : uuid(requestedId);
  if (opening.has(id)) throw new Error("Claude Code 会话正在连接中，请稍候");
  // 若显式指定或激活了 Claude 远端连接（SSH / CCR），直接走官方原生远连通道
  const explicitRemote = params.remoteEndpoint && typeof params.remoteEndpoint === "object" ? params.remoteEndpoint : null;
  let remoteId = typeof params.remoteEndpointId === "string" ? params.remoteEndpointId.trim() : "";
  let resolvedRemoteEp = explicitRemote;
  if (!resolvedRemoteEp && !remoteId && params.customProvider !== true && params.forceLocal !== true) {
    try {
      const snap = await remoteEndpoints.list({includeSecrets: true});
      const actId = snap.verified ? String(snap.activeByEngine?.claude || "").trim() : "";
      if (actId) {
        const ep = (snap.endpoints || []).find(e => e.id === actId && e.engine === "claude");
        if (ep) resolvedRemoteEp = ep;
      }
    } catch {}
  }
  if (resolvedRemoteEp || remoteId) {
    const ep = resolvedRemoteEp || await remoteEndpoints.get(remoteId);
    if (!ep || ep.engine !== "claude") throw new Error(`找不到 Claude 远端端点：${remoteId || "inline"}`);
    if (sessions.has(id)) {
      const existing = sessions.get(id);
      if (existing && !existing.closed && existing.isRemote && existing.remoteEndpointId === ep.id && params.reopen !== true) {
        existing.lastActivity = Date.now();
        return {sessionId: id, cwd: existing.cwd, remote: true, reattached: true, endpointId: ep.id, busy: Boolean(existing.busy)};
      }
      if (existing) closeSession(existing);
    }
    opening.add(id);
    try { return await openRemoteClaudeSession(id, params, ep); }
    finally { opening.delete(id); }
  }
  const cwd = await directory(params.cwd);
  const userEnv = await loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
  const netCfg = await readDownloadNetwork(process.env.HOME || "/home/agent").catch(() => null);
  const netEnv = netCfg ? downloadEnvironment(netCfg, {...process.env, ...userEnv}) : {};
  const env = {...process.env, ...userEnv, ...netEnv, DISABLE_AUTOUPDATER: "1"};
  for (const [k, v] of Object.entries(env)) {
    if (v === undefined) delete env[k];
  }
  if (!env.API_TIMEOUT_MS) env.API_TIMEOUT_MS = "600000";
  if (!env.CLAUDE_CODE_MAX_RETRIES) env.CLAUDE_CODE_MAX_RETRIES = "10";
  // 移动端本地构建（Gradle / Cargo / npm）常超过 Claude 默认 2 分钟命令超时，并在内存波动时易触发后台 Shell 压力回收；
  // 仅在用户未显式配置时提升默认与后台超时上限，并禁用后台 Shell 内存压力误杀（Root chroot / 免 Root PRoot 双模式共用）。
  if (!env.BASH_DEFAULT_TIMEOUT_MS) env.BASH_DEFAULT_TIMEOUT_MS = "600000";
  if (!env.BASH_MAX_TIMEOUT_MS) env.BASH_MAX_TIMEOUT_MS = "3600000";
  if (!env.BASH_DEFAULT_BACKGROUND_TIMEOUT_MS) env.BASH_DEFAULT_BACKGROUND_TIMEOUT_MS = "3600000";
  if (!env.CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP) env.CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP = "1";
  applyClaudeProviderEnv(env, params, id);
  if (params.customProvider === true && params.model !== undefined) {
    const customModel = env.ANTHROPIC_MODEL;
    // 非 Anthropic 128k 等小窗口模型在自定义服务商下按比例下调自动压缩触发线，确保在真正触顶前自动压缩。
    if (!env.CLAUDE_AUTOCOMPACT_PCT_OVERRIDE) {
      const inferredWin = inferCustomContextWindow(customModel);
      if (inferredWin < 200_000) {
        const pct = Math.max(40, Math.min(82, Math.floor((inferredWin / 200_000) * 85)));
        env.CLAUDE_AUTOCOMPACT_PCT_OVERRIDE = String(pct);
      }
    }
  }
  if (!Object.prototype.hasOwnProperty.call(userEnv, "DISABLE_AUTO_COMPACT")) {
    delete env.DISABLE_AUTO_COMPACT;
  }
  const claudeNativeEfforts = new Set(["low", "medium", "high", "xhigh", "max"]);
  const safeEffortRe = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;
  let sdkEffort = null;
  let gatewayCustomEffort = null;
  if (params.effort !== undefined && params.effort !== null) {
    if (typeof params.effort !== "string" || !safeEffortRe.test(params.effort.trim())) {
      throw new Error("Invalid Claude Code effort level");
    }
    const cleanEffort = params.effort.trim();
    if (params.customProvider === true) {
      if (claudeNativeEfforts.has(cleanEffort)) sdkEffort = cleanEffort;
      else gatewayCustomEffort = cleanEffort;
    } else {
      if (!claudeNativeEfforts.has(cleanEffort)) throw new Error(`官方 Claude Code 暂不支持推理强度：${cleanEffort}`);
      sdkEffort = cleanEffort;
    }
  }
  if (gatewayCustomEffort && typeof env.ANTHROPIC_BASE_URL === "string" && env.ANTHROPIC_BASE_URL.trim()) {
    try {
      const baseUrl = new URL(env.ANTHROPIC_BASE_URL);
      if (baseUrl.hostname === "127.0.0.1") {
        baseUrl.pathname = baseUrl.pathname.replace(/\/$/, "").replace(/\/effort\/[a-zA-Z0-9._-]+$/, "") + `/effort/${encodeURIComponent(gatewayCustomEffort)}`;
        env.ANTHROPIC_BASE_URL = baseUrl.toString().replace(/\/$/, "");
      }
    } catch {}
  }
  const allowedPermissionModes = ["default","acceptEdits","plan","auto","dontAsk","bypassPermissions"];
  const permissionMode = params.permissionMode ?? "default";
  if (!allowedPermissionModes.includes(permissionMode)) throw new Error("Invalid Claude Code permission mode");
  const rawThinkingDisplay = params.thinkingDisplay ?? null;
  const thinkingDisplay = rawThinkingDisplay === "auto" || rawThinkingDisplay === "" ? null : rawThinkingDisplay;
  if (thinkingDisplay !== null && !["summarized","omitted","highlights"].includes(thinkingDisplay)) throw new Error("Invalid thinking display mode");
  if (params.fastMode !== undefined && params.fastMode !== null && typeof params.fastMode !== "boolean") throw new Error("Invalid fast mode setting");

  // Reattach paths that omit webSearch (e.g. rehydration) reuse the live session's mode, so the fingerprint cannot silently re-enable search.
  const liveExisting = sessions.get(id);
  if (params.webSearch === undefined && liveExisting && !liveExisting.closed && liveExisting.query && liveExisting.webSearch !== undefined) {
    params.webSearch = liveExisting.webSearch;
  }
  const webSearchConfig = resolveWebSearchConfig(params);
  params.webSearchConfig = webSearchConfig.config;
  params.webSearchError = webSearchConfig.error;
  const configFingerprint = buildSessionFingerprint(params, cwd, env, permissionMode, thinkingDisplay);

  // 幂等重连：Android UI 重启或从后台恢复连接时，若常驻守护进程仍持有同一会话且配置未变，直接平滑复接而不报错。
  if (sessions.has(id)) {
    const existing = sessions.get(id);
    if (existing && !existing.closed && existing.query) {
      if (params.reopen !== true && existing.configFingerprint === configFingerprint) {
        existing.lastActivity = Date.now();
        return {sessionId: id, cwd: existing.cwd, reattached: true, busy: Boolean(existing.busy)};
      }
      if (existing.busy) {
        throw new Error("当前会话仍在执行任务，请先停止任务再变更配置");
      }
      closeSession(existing);
    } else if (existing) {
      closeSession(existing);
    }
  }

  if (sessions.size + opening.size >= 4) {
    // 超过 4 会话上限时优先按 LRU 回收最久未活跃的空闲会话，避免永久报错卡死。
    const idleVictim = [...sessions.values()]
      .filter(s => !s.busy && !s.closed)
      .sort((a, b) => (a.lastActivity || 0) - (b.lastActivity || 0))[0];
    if (idleVictim) {
      closeSession(idleVictim);
    } else {
      throw new Error("同时运行中的 Claude Code 会话已达上限（4 个），请先停止其中一个任务");
    }
  }

  opening.add(id);
  let session;
  try {
    session = {id,cwd,input:inputQueue(),controller:new AbortController(),closed:false,busy:false,lastActivity:Date.now(),stderrTail:"",configFingerprint,webSearch:webSearchMode(params.webSearch),customProvider:params.customProvider === true};
    if (closing) throw new Error("Claude Code startup was cancelled");
    sessions.set(id,session);
    const mcpServers = {};
    session.inProcessSdkServers = [];
    // 统一放宽 MCP 工具超时，避免用户配置的长耗时外部 MCP 在默认短超时下中断
    if (!env.MCP_TOOL_TIMEOUT) env.MCP_TOOL_TIMEOUT = String(2 * 60 * 60 * 1000);
    try {
      const loadedMcps = await loadMcpServersForClaude(cwd);
      // 按名称字典序注入 MCP，避免不同启动次序造成 Claude toolSchemas 哈希漂移触发 tools_changed 缓存失效；
      // 若兼容模式下包含内置 solbraid_plugin_ctl，则自动升级为进程内 SDK 服务器（零额外 Node 子进程）
      for (const name of Object.keys(loadedMcps || {}).sort()) {
        if (name === "solbraid_plugin_ctl") {
          const pluginHandler = createPluginControlMcpHandler({env});
          const sdkSrv = createInProcessSdkMcpServer(name, pluginHandler, {timeout: 15 * 60 * 1000});
          session.inProcessSdkServers.push(sdkSrv);
          mcpServers[name] = sdkSrv;
        } else {
          mcpServers[name] = loadedMcps[name];
        }
      }
    } catch (mcpErr) {
      appendStderrTail(session, `loadMcpServersForClaude warning: ${mcpErr?.message || mcpErr}\n`);
    }
    if (params.allowDelegation === true) {
      session.delegation = createSessionDelegationController(session);
      mcpServers.galiais = session.delegation.sdkServer;
    } else {
      env.SOLBRAID_DELEGATE_DISABLED = "1";
    }
    const proxiedSearch = proxiedWebSearchFor(params);
    const systemPrompt = proxiedSearch
      ? {type:"preset",preset:"claude_code",append:PROXIED_WEB_SEARCH_APPEND_PROMPT}
      : params.artifactsEnabled === false
        ? {type:"preset",preset:"claude_code"}
        : {type:"preset",preset:"claude_code",append:ARTIFACTS_APPEND_PROMPT};
    if (proxiedSearch) {
      // The CLI calls this tool as mcp__<server>__<tool>; canUseTool sees that name.
      const searchServer = webSearchToolServer(params.webSearchConfig, params.webSearchError);
      session.inProcessSdkServers.push(searchServer);
      mcpServers.websearch = searchServer;
      session.hostWebSearch = `mcp__websearch__${WEB_SEARCH_TOOL_NAME}`;
      session.hostWebFetch = `mcp__websearch__${WEB_FETCH_TOOL_NAME}`;
    }
    if (!env.CLAUDE_CODE_STARTUP_FAILURE_RESULTS) {
      env.CLAUDE_CODE_STARTUP_FAILURE_RESULTS = "1";
    }
    const extraSettings = {};
    // 经逆向 Claude Code 2.1.331 实证：官方 TTL 解析读取 CLAUDE_CODE_PROMPT_CACHE_TTL / settings.promptCacheTtl / ENABLE_PROMPT_CACHING_1H，
    // 而非此前误写的 ANTHROPIC_PROMPT_CACHE_TTL（二进制中无此环境变量）。
    if (params.promptCacheTtl && ["5m", "1h"].includes(params.promptCacheTtl)) {
      env.CLAUDE_CODE_PROMPT_CACHE_TTL = params.promptCacheTtl;
      extraSettings.promptCacheTtl = params.promptCacheTtl;
      if (params.promptCacheTtl === "1h") {
        env.ENABLE_PROMPT_CACHING_1H = "1";
      } else {
        delete env.ENABLE_PROMPT_CACHING_1H;
      }
    }
    if (params.fastMode !== undefined && params.fastMode !== null) extraSettings.fastMode = params.fastMode;
    if (params.ultracode === true) extraSettings.ultracode = true;
    if (params.precomputeCompactionEnabled === true) extraSettings.precomputeCompactionEnabled = true;
    if (params.commitAttribution === false) extraSettings.attribution = {commit: ""};
    const additionalDirs = [];
    if (Array.isArray(params.additionalDirectories)) {
      for (const rawDir of params.additionalDirectories.slice(0, 16)) {
        if (typeof rawDir === "string" && rawDir.trim()) {
          try { additionalDirs.push(await directory(rawDir.trim())); } catch {}
        }
      }
    }
    const options = {
      cwd,env,pathToClaudeCodeExecutable:executable,abortController:session.controller,
      permissionMode,allowDangerouslySkipPermissions:true,
      settingSources:["user","project","local"],systemPrompt,
      sandbox:{enabled:false},
      includePartialMessages:true,enableFileCheckpointing:true,mcpServers,
      mcpServersDelivery:"initialize",
      promptSuggestions:params.promptSuggestions === true,
      agentProgressSummaries:params.agentProgressSummaries !== false,
      ...(additionalDirs.length ? {additionalDirectories:additionalDirs} : {}),
      ...(proxiedSearch ? {disallowedTools: [...WEB_SEARCH_TOOLS]} : {}),
      ...(typeof params.fallbackModel === "string" && params.fallbackModel.trim() ? {fallbackModel:string(params.fallbackModel,"fallback model",256)} : {}),
      ...(typeof params.maxBudgetUsd === "number" && Number.isFinite(params.maxBudgetUsd) && params.maxBudgetUsd > 0 ? {maxBudgetUsd:params.maxBudgetUsd} : {}),
      stderr:chunk=>appendStderrTail(session, chunk),
      ...(params.resume === undefined ? {sessionId:id} : {resume:id}),
      ...(params.model === undefined ? {} : {model:string(params.model,"model",256)}),
      ...(sdkEffort === null ? {} : {effort:sdkEffort}),
      ...(Object.keys(extraSettings).length ? {settings:extraSettings} : {}),
      canUseTool:async (toolName,input,request)=>{
        const {signal,...details}=request;
        // 为 Claude Code 原生 Edit/Write 写前同步等待统一文件检查点（限 2s 防阻塞，彻底避免先写后快照竞态）
        if (toolName === "Edit" || toolName === "MultiEdit" || toolName === "Write" || toolName === "NotebookEdit") {
          const rawPath = input?.file_path || input?.path || input?.notebook_path;
          if (typeof rawPath === "string" && rawPath.trim()) {
            await Promise.race([
              resolveSafeHomePath(rawPath, {cwd, allowMissing: true})
                .then(resolved => captureFileCheckpoint(resolved, {sessionId: id}))
                .catch(() => {}),
              new Promise(r => setTimeout(r, 2000)),
            ]);
          }
        }
        // 委派工具本身会再向用户发起确认，这里不重复询问。
        if (delegateTools.has(toolName) && session.delegation) return {behavior:"allow"};
        // Web search is gated before any permission prompt so "disabled" needs no user interaction.
        if (WEB_SEARCH_TOOLS.has(toolName) && session.webSearch === "disabled") {
          return {behavior:"deny", message:"Web search is disabled for this session. Enable it in the session options to use WebSearch or WebFetch."};
        }
        // The host-side web tools are always available unless the session turned search off.
        if (toolName === session.hostWebSearch || toolName === session.hostWebFetch) {
          if (session.webSearch === "disabled") return {behavior:"deny", message:"Web access is disabled for this session. Enable web search in the session options to search or fetch pages."};
          return {behavior:"allow"};
        }
        return ask(session,"permission",{toolName,input,...details},signal);
      },
      onElicitation:(request,{signal})=>ask(session,"elicitation",{request},signal),
      onUserDialog:(request,{signal})=>{
        const kind = request?.dialogKind || request?.dialog_kind;
        if (kind !== "refusal_fallback_prompt") return null;
        return ask(session,"dialog",{request},signal);
      },
      supportedDialogKinds:["refusal_fallback_prompt"],
    };
    // Only claim a prewarmed spare when its options are compatible (claim() accepts ClaimOptions only, not host callbacks/MCP).
    // Because Solbraid sessions require host callbacks (canUseTool/onElicitation/onUserDialog/mcpServers) bound at startup,
    // use sdk.startup() directly unless the spare was prewarmed with matching host callbacks.
    const spare = (!params.resume && !params.customProvider) ? takePrewarmedSpare(cwd) : null;
    if (spare && typeof spare.claim === "function" && spare._solbraidHasCallbacks === true) {
      try {
        const claimOptions = {
          cwd,
          permissionMode,
          ...(additionalDirs.length ? {additionalDirectories: additionalDirs} : {}),
          ...(params.model ? {model: string(params.model, "model", 256)} : {}),
          ...(Object.keys(extraSettings).length ? {settings: extraSettings} : {}),
        };
        const claimedQuery = spare.claim({prompt: session.input, options: claimOptions});
        if (spare.claimed) await spare.claimed;
        session.query = claimedQuery;
      } catch {
        try { spare.close?.(); } catch {}
        session.warm = await sdk.startup({options,initializeTimeoutMs:120000});
      }
    } else {
      if (spare) { try { spare.close?.(); } catch {} }
      session.warm = await sdk.startup({options,initializeTimeoutMs:120000});
    }
    if (closing || session.closed) throw new Error("Claude Code startup was cancelled");
    if (!session.query) {
      session.query = session.warm.query(session.input);
      session.warm = undefined;
    }
    notifyPowerGuardHarden(process.pid);
    session.reading = (async()=>{
      try {
        for await (const message of session.query) {
          session.lastActivity = Date.now();
          if (message.type === "system" && message.subtype === "init" && Array.isArray(message.terminal_slash_commands)) {
            session.terminalSlashCommands = new Set(
              message.terminal_slash_commands.map(n => String(n || "").replace(/^\//, "").trim().toLowerCase()).filter(Boolean),
            );
          }
          if (message.type === "result") {
            session.busy = false;
            session.finishTurn?.();
          }
          event("claude/message",{sessionId:id,message: message.type === "result" && session.interruptedTurn
            ? {...message, solbraidInterrupted: true} : message});
        }
        if (!session.closed) event("claude/sessionClosed",{sessionId:id,reason:withStderrContext("Claude Code exited; no task was replayed", session.stderrTail)});
      } catch(error) {if (!session.closed) event("claude/sessionError",{sessionId:id,message:withStderrContext(error?.message || String(error), session.stderrTail)});}
      finally {closeSession(session);}
    })();
    const initialization = await session.query.initializationResult();
    if (initialization && initialization.mcp_servers_applied === false && Object.keys(mcpServers).length > 0) {
      appendStderrTail(session, "warning: initialization.mcp_servers_applied=false (managed policy or older CLI)\n");
    }
    // 仅在显式指定 thinkingDisplay 时才覆盖，避免默认恢复会话时无谓触发 Claude thinking_display_changed 缓存失配
    if (thinkingDisplay !== null) {
      try { await session.query.setMaxThinkingTokens(null, thinkingDisplay); } catch {}
    }
    return {sessionId:id,cwd,initialization};
  } catch(error) {
    const enriched = session ? new Error(withStderrContext(error?.message || String(error), session.stderrTail)) : error;
    if (session) closeSession(session);
    throw enriched;
  }
  finally {opening.delete(id);}
}
function listActiveSessionsSnapshot() {
  return [...sessions.values()]
    .filter(s => !s.closed && s.query)
    .map(s => ({sessionId: s.id, cwd: s.cwd, busy: Boolean(s.busy)}));
}

async function verifyInstallationOrFallback() {
  await ensureSdkLoaded();
  const packageInfo = JSON.parse(await fs.readFile(`${sdkDirectory}/package.json`, "utf8"));
  if (packageInfo.version !== installation.sdkVersion || packageInfo.claudeCodeVersion !== installation.version) {
    throw new Error(`Claude Code SDK version mismatch (${packageInfo.version}/${packageInfo.claudeCodeVersion} vs ${installation.sdkVersion}/${installation.version})`);
  }
  const {stdout} = await promisify(execFile)(executable, ["--version"], {timeout: 30000, maxBuffer: 8192});
  const cliVer = stdout.trim();
  if (cliVer !== `${installation.version} (Claude Code)`) {
    throw new Error(`Claude Code executable version mismatch (${cliVer} vs ${installation.version})`);
  }
  return {sdkVersion: packageInfo.version, cliVersion: cliVer};
}

function extractClaudeUserPromptText(m) {
  const content = m?.message?.content;
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return "";
  const text = content.filter(b => b?.type === "text" && typeof b.text === "string").map(b => b.text).join("\n");
  if (text.trim()) return text;
  return content.filter(b => b?.type === "document").map(b => b.title || "[文档]").join("\n");
}

function isSyntheticClaudeContinuation(m) {
  const s = extractClaudeUserPromptText(m).trim();
  return s.startsWith("上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求") ||
    s.startsWith("上一轮请求在流式传输或生成大工具调用时连接中断");
}

function isRealUserPrompt(m) {
  if (m?.type !== "user" || m.isSynthetic || m.is_meta || m.parent_tool_use_id) return false;
  if (isSyntheticClaudeContinuation(m)) return false;
  const content = m.message?.content;
  if (typeof content === "string") return Boolean(content.trim());
  return Array.isArray(content) && content.some(b => b?.type === "image" || b?.type === "document" ||
    (b?.type === "text" && Boolean(b.text?.trim())));
}

function scheduleAsyncDeleteSession(id, opts) {
  pendingDeleteIds.add(id);
  if (historySnapshot?.id === id) {
    clearTimeout(historyExpiry);
    historySnapshot = null;
  }
  void sdk.deleteSession(id, opts).catch(() => {}).finally(() => {
    pendingDeleteIds.delete(id);
  });
}

function historyBlock(block) {
  if ((block?.type === "image" || block?.type === "document") && block.source) {
    return {type: block.type, title: block.title, mimeType: block.source.media_type};
  }
  if (block?.type === "tool_result" && Array.isArray(block.content)) {
    return {...block, content: block.content.map(historyBlock)};
  }
  return block;
}

// 首屏只重放前序的会话状态变更，避免把早期对话、命令输出和附件送到手机。
function priorHistoryState(messages, end) {
  const state = [], taskTools = new Set();
  const latest = new Map();
  for (let i = 0; i < end; i++) {
    const m = messages[i];
    if (m.parent_tool_use_id) continue;
    if (m.type === "system" && ["init", "status", "compact_boundary"].includes(m.subtype)) {
      state.push({
        type: m.type,
        subtype: m.subtype,
        model: m.model,
        permissionMode: m.permissionMode,
        compact_metadata: m.compact_metadata,
        ...(m.apiKeySource ? {apiKeySource: m.apiKeySource} : {}),
        ...(m.claude_code_version ? {claude_code_version: m.claude_code_version} : {}),
        ...(m.fast_mode_state ? {fast_mode_state: m.fast_mode_state} : {}),
        ...(m.fast_mode_disabled_reason ? {fast_mode_disabled_reason: m.fast_mode_disabled_reason} : {}),
        ...(m.output_style ? {output_style: m.output_style} : {}),
        ...(m.effort ? {effort: m.effort} : {}),
        ...(Array.isArray(m.capabilities) ? {capabilities: m.capabilities} : {}),
        ...(Array.isArray(m.terminal_slash_commands) ? {terminal_slash_commands: m.terminal_slash_commands} : {}),
        ...(Array.isArray(m.plugin_errors) ? {plugin_errors: m.plugin_errors} : {}),
      });
    } else if (m.type === "result" || (m.type === "assistant" && m.message?.usage)) {
      latest.set(m.type, {index: i, position: state.length, message: m});
    }
    if (!Array.isArray(m.message?.content)) continue;
    const blocks = m.message.content.filter(b => {
      if (b?.type === "tool_result") return taskTools.delete(b.tool_use_id);
      if (b?.type !== "tool_use") return false;
      if (["TodoWrite", "TaskCreate", "TaskUpdate", "TaskList"].includes(b.name)) taskTools.add(b.id);
      if (["TodoWrite", "TaskCreate", "TaskUpdate", "TaskList", "EnterPlanMode", "ExitPlanMode"].includes(b.name)) return true;
      const path = String(b.input?.file_path || b.input?.path || "").toLowerCase().replaceAll("\\", "/");
      return ["Write", "Edit"].includes(b.name) &&
        (path.includes("/.claude/plans/") || /(?:^|\/)(?:plan|implementation_plan)\.md$/.test(path));
    });
    if (blocks.length) state.push({type: m.type, uuid: m.uuid, message: {id: m.message.id, content: blocks}});
  }
  for (const {position, message: m} of [...latest.values()].sort((a, b) => b.index - a.index)) {
    state.splice(position, 0, m.type === "result" ? {type: "result", usage: m.usage, modelUsage: m.modelUsage, total_cost_usd: m.total_cost_usd} :
      {type: "assistant", message: {usage: m.message.usage}});
  }
  return state;
}

function filterRetractedClaudeMessages(messages) {
  if (!Array.isArray(messages) || messages.length === 0) return messages;
  const retracted = new Set();
  for (const m of messages) {
    if (!m || typeof m !== "object") continue;
    if (m.type === "tombstone") {
      const target = m.message?.uuid || m.uuid;
      if (typeof target === "string" && target) retracted.add(target);
    } else if (m.type === "assistant" && Array.isArray(m.supersedes)) {
      for (const u of m.supersedes) {
        if (typeof u === "string" && u) retracted.add(u);
      }
    } else if (m.type === "system" && m.subtype === "model_refusal_fallback" && Array.isArray(m.retracted_message_uuids)) {
      for (const u of m.retracted_message_uuids) {
        if (typeof u === "string" && u) retracted.add(u);
      }
    }
  }
  if (retracted.size === 0) return messages;
  return messages.filter(m => !(m && typeof m.uuid === "string" && retracted.has(m.uuid)));
}

let historySnapshot, historyExpiry;
async function readHistory(params) {
  const id = uuid(params.sessionId);
  if (params.transfer) return readHistoryChunk(id, params.transfer, params.offset);
  const opts = params.cwd == null ? {} : {dir: await directory(params.cwd)};
  let messages = historySnapshot?.id === id && historySnapshot.dir === opts.dir && params.cursor ? historySnapshot.messages : null;
  if (!messages) {
    messages = filterRetractedClaudeMessages(await sdk.getSessionMessages(id, {...opts, includeSystemMessages: true}));
    for (const m of messages) {
      if (Array.isArray(m.message?.content)) m.message.content = m.message.content.map(historyBlock);
    }
  }
  const page = historyWindow(messages, params.cursor, params.turnLimit, isRealUserPrompt, m => m.uuid);
  clearTimeout(historyExpiry);
  historySnapshot = page.start > 0 ? {id, dir: opts.dir, messages} : null;
  if (historySnapshot) {
    historyExpiry = setTimeout(() => { historySnapshot = null; }, 60_000);
    historyExpiry.unref();
  }
  return historyResponse(id, {messages: messages.slice(page.start, page.end), nextCursor: page.nextCursor,
    priorState: params.cursor == null && page.start ? priorHistoryState(messages, page.start) : []});
}

async function dispatch(method, params) {
  if (method === "initialize") {
    if (initialized) throw new Error("Claude Code bridge has already initialized");
    try {
      const info = await verifyInstallationOrFallback();
      initialized = true;
      return {...info, installed: true, ...(fallbackWarning ? {warning: fallbackWarning} : {})};
    } catch (error) {
      // Keep the bridge alive for the rest of the runtime; Claude requests report the missing install.
      if (installation && (!installation.binary || !installation.sdkDirectory)) {
        initialized = true;
        return {installed: false, cliVersion: "", sdkVersion: "", warning: "Claude Code 未安装，请在应用内下载安装后再试"};
      }
      throw error;
    }
  }
  if (!initialized) throw new Error("Claude Code bridge has not initialized");
  switch(method) {
    case "session/open": return openSession(params);
    case "session/prewarm": return await prewarmClaudeSpare(params || {});
    case "remote/controlStart": return await remoteControlDaemons.start({
      engine: "claude",
      binary: executable,
      cwd: params?.cwd || "/home/agent/workspace",
      extraArgs: Array.isArray(params?.extraArgs) ? params.extraArgs : [],
    });
    case "remote/controlStop": return remoteControlDaemons.stop("claude");
    case "remote/controlStatus": return remoteControlDaemons.status("claude");
    case "session/hasTranscript": {
      const id = uuid(params.sessionId);
      const dir = await directory(params.cwd);
      const info = await sdk.getSessionInfo(id, {dir});
      if (info) return {exists: true};
      const messages = await sdk.getSessionMessages(id, {dir, limit: 1, includeSystemMessages: true});
      return {exists: messages.length > 0};
    }
    case "session/close": {
      const id = uuid(params.sessionId);
      const existing = sessions.get(id);
      if (!existing || existing.closed) return {closed: false};
      if (params.onlyIfIdle && existing.busy) return {closed: false, busy: true};
      closeSession(existing);
      return {closed: true};
    }
    case "session/active":
      return {sessions: listActiveSessionsSnapshot()};
    case "session/list": {
      const limit=params.limit ?? 50;
      if (!Number.isInteger(limit) || limit < 1 || limit > 100) throw new Error("Invalid session list limit");
      const offset=params.offset ?? 0;
      if (!Number.isSafeInteger(offset) || offset < 0) throw new Error("Invalid session list offset");
      const listed = await sdk.listSessions({...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)}),limit,offset});
      return {
        sessions: pendingDeleteIds.size ? listed.filter(s => !pendingDeleteIds.has(s?.sessionId)) : listed,
        activeSessions: listActiveSessionsSnapshot(),
      };
    }
    case "session/history": return readHistory(params);
    case "session/info": {
      const options = params.cwd == null ? {} : {dir: await directory(params.cwd)};
      return {info: await sdk.getSessionInfo(uuid(params.sessionId), options)};
    }
    case "session/read": {
      const id=uuid(params.sessionId), limit=params.limit ?? 50, offset=params.offset ?? 0;
      if (!Number.isInteger(limit) || limit<1 || limit>100 || !Number.isInteger(offset) || offset<0) throw new Error("Invalid session history range");
      const options={...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)})};
      return {info:await sdk.getSessionInfo(id,options),messages:await sdk.getSessionMessages(id,{...options,limit,offset})};
    }
    case "session/delete": {
      const id=uuid(params.sessionId);
      if (opening.has(id)) throw new Error("Claude Code 会话正在打开中，请稍后再删除");
      const existing = sessions.get(id);
      if (existing) {
        if (existing.busy) throw new Error("当前会话正在运行任务，请先停止后再删除");
        closeSession(existing);
      }
      try {
        await sdk.deleteSession(id,{...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)})});
      } catch (delErr) {
        const msg = String(delErr?.message || delErr || "");
        // 新建但尚未发过消息的空会话尚未在磁盘生成 transcript 文件，关闭进程即视为已删除
        if (delErr?.code === "ENOENT" || /not found/i.test(msg)) {
          return {deleted: true, alreadyGone: true};
        }
        throw delErr;
      }
      return {deleted: true};
    }
    case "session/rename": await sdk.renameSession(uuid(params.sessionId),string(params.title,"session title",200),{...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)})});return {};
    case "session/fork": {
      const id = uuid(params.sessionId);
      const opts = {
        ...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)}),
        ...(params.upToMessageId === undefined || params.upToMessageId === null ? {} : {upToMessageId:string(params.upToMessageId,"message id",200)}),
        ...(params.title === undefined || params.title === null ? {} : {title:string(params.title,"session title",200)}),
      };
      if (opts.upToMessageId) {
        const history = await sdk.getSessionMessages(id, {dir: opts.dir, includeSystemMessages: true});
        if (!filterRetractedClaudeMessages(history).some(message => message.uuid === opts.upToMessageId))
          throw new Error("历史节点未找到或已过期，请刷新后重试");
      }
      const forked = await sdk.forkSession(id, opts);
      return {sessionId: forked.sessionId};
    }
    case "session/revertBefore": {
      const id = uuid(params.sessionId);
      if (opening.has(id)) throw new Error("Claude Code 会话正在连接中，请稍候");
      const beforeMessageId = params.beforeMessageId ? string(params.beforeMessageId, "message id", 200) : null;
      const userTurnIndex = Number.isInteger(params.userTurnIndex) && params.userTurnIndex >= 0 ? params.userTurnIndex : -1;
      const userTurnIndexFromTail = Number.isInteger(params.userTurnIndexFromTail) && params.userTurnIndexFromTail >= 0
        ? params.userTurnIndexFromTail : -1;
      const beforeText = typeof params.beforeText === "string" ? params.beforeText.trim() : "";
      const allowLocalFallback = params.allowLocalFallback === true;
      const inputCursor = typeof params.cursor === "string" && params.cursor.includes(":") ? params.cursor : null;
      if (!beforeMessageId && userTurnIndex < 0 && userTurnIndexFromTail < 0) {
        throw new Error("缺少待回退的用户消息标识");
      }
      let existing = sessions.get(id);
      if (existing && !existing.closed && existing.busy && existing.interruptedTurn && existing.turnFinished) {
        await Promise.race([existing.turnFinished, new Promise(r => setTimeout(r, 1500))]).catch(() => {});
        existing = sessions.get(id);
      }
      if (existing && !existing.closed && existing.busy) {
        throw new Error("当前会话正在运行任务，请先停止后再编辑重发");
      }
      const opts = {...(params.cwd === undefined ? {} : {dir: await directory(params.cwd)})};
      const rawMessages = await sdk.getSessionMessages(id, {...opts, includeSystemMessages: true}).catch(err => {
        if (err?.code === "ENOENT" || /not found/i.test(String(err?.message || err || ""))) return [];
        throw err;
      });
      const allMessages = filterRetractedClaudeMessages(rawMessages);
      const realPromptIndices = [];
      for (let i = 0; i < allMessages.length; i++) {
        if (isRealUserPrompt(allMessages[i])) realPromptIndices.push(i);
      }

      let targetIdx = beforeMessageId ? allMessages.findIndex(m => m?.uuid === beforeMessageId && isRealUserPrompt(m)) : -1;
      let localOnlyUnpersisted = false;
      if (targetIdx < 0 && userTurnIndex >= 0) {
        if (userTurnIndex >= realPromptIndices.length) {
          localOnlyUnpersisted = true;
        } else {
          const cand = realPromptIndices[userTurnIndex];
          const candText = extractClaudeUserPromptText(allMessages[cand]).trim();
          if (!beforeText || candText === beforeText) targetIdx = cand;
        }
      }
      if (targetIdx < 0 && !localOnlyUnpersisted && userTurnIndexFromTail >= 0) {
        if (realPromptIndices.length === 0) {
          if (allowLocalFallback) localOnlyUnpersisted = true;
        } else if (userTurnIndexFromTail < realPromptIndices.length) {
          const cand = realPromptIndices[realPromptIndices.length - 1 - userTurnIndexFromTail];
          const candText = extractClaudeUserPromptText(allMessages[cand]).trim();
          if (!beforeText || candText === beforeText) {
            targetIdx = cand;
          } else if (userTurnIndexFromTail === 0 && allowLocalFallback) {
            localOnlyUnpersisted = true;
          }
        } else if (allowLocalFallback) {
          localOnlyUnpersisted = true;
        }
      }
      if (targetIdx < 0 && !localOnlyUnpersisted && allMessages.length === 0 && allowLocalFallback) {
        localOnlyUnpersisted = true;
      }
      if (localOnlyUnpersisted) {
        // 目标消息尚未落盘（例如上次发送在落盘前即失败）：保留当前热会话进程，仅通知前端清理本地未落盘轮次。
        return {
          sessionId: id,
          mode: "local",
          retainedCount: allMessages.length,
          userMessageUuids: [],
          uuidMap: {},
          remappedCursor: inputCursor,
        };
      }
      if (targetIdx < 0) {
        throw new Error("未找到待回退的消息，请重新加载会话后重试");
      }
      const targetUuid = allMessages[targetIdx]?.uuid || beforeMessageId;
      if (params.rewindFiles === true && targetUuid && existing && !existing.closed && existing.query) {
        await existing.query.rewindFiles(targetUuid, {dryRun: false});
      }
      if (existing && !existing.closed) closeSession(existing);
      const priorRealPrompts = allMessages.slice(0, targetIdx).filter(isRealUserPrompt);
      if (priorRealPrompts.length === 0) {
        scheduleAsyncDeleteSession(id, opts);
        return {sessionId: null, mode: "reset", retainedCount: 0, userMessageUuids: [], uuidMap: {}, remappedCursor: null};
      }
      let prevUuid = null;
      for (let i = targetIdx - 1; i >= 0; i--) {
        const candidateUuid = allMessages[i]?.uuid;
        if (typeof candidateUuid === "string" && candidateUuid.trim()) {
          prevUuid = candidateUuid.trim();
          break;
        }
      }
      if (!prevUuid) throw new Error("无法定位前一轮消息检查点");
      let title = (typeof params.title === "string" && params.title.trim())
        ? params.title.trim().slice(0, 200)
        : undefined;
      if (!title) {
        const info = await sdk.getSessionInfo(id, opts).catch(() => null);
        title = info?.customTitle || info?.summary || undefined;
      }
      const forked = await sdk.forkSession(id, {...opts, upToMessageId: prevUuid, ...(title ? {title} : {})});
      const forkedRaw = await sdk.getSessionMessages(forked.sessionId, {...opts, includeSystemMessages: true}).catch(() => []);
      const remappedMsgs = filterRetractedClaudeMessages(forkedRaw);
      const forkedRealPrompts = remappedMsgs.filter(isRealUserPrompt);
      const userMessageUuids = forkedRealPrompts.map(m => m.uuid).filter(Boolean);
      const uuidMap = {};
      if (priorRealPrompts.length === forkedRealPrompts.length) {
        for (let i = 0; i < priorRealPrompts.length; i++) {
          if (priorRealPrompts[i]?.uuid && forkedRealPrompts[i]?.uuid) {
            uuidMap[priorRealPrompts[i].uuid] = forkedRealPrompts[i].uuid;
          }
        }
      } else {
        const shared = Math.min(priorRealPrompts.length, forkedRealPrompts.length);
        for (let offset = 1; offset <= shared; offset++) {
          const oldU = priorRealPrompts[priorRealPrompts.length - offset]?.uuid;
          const newU = forkedRealPrompts[forkedRealPrompts.length - offset]?.uuid;
          if (oldU && newU) uuidMap[oldU] = newU;
        }
      }
      let remappedCursor = null;
      if (inputCursor) {
        const sep = inputCursor.indexOf(":");
        const oldCursorUuid = sep > 0 ? inputCursor.slice(sep + 1) : "";
        const mappedCursorUuid = oldCursorUuid ? (uuidMap[oldCursorUuid] || null) : null;
        if (mappedCursorUuid) {
          const newIdx = remappedMsgs.findIndex(m => m?.uuid === mappedCursorUuid);
          if (newIdx > 0) remappedCursor = `${newIdx}:${mappedCursorUuid}`;
        }
      }
      // 同步预填分页快照，若用户稍后向上拉取更早历史可直接零磁盘读取命中。
      if (remappedMsgs.length > 0) {
        const cachedMsgs = remappedMsgs.map(m => (Array.isArray(m?.message?.content)
          ? {...m, message: {...m.message, content: m.message.content.map(historyBlock)}}
          : m));
        clearTimeout(historyExpiry);
        historySnapshot = {id: forked.sessionId, dir: opts.dir, messages: cachedMsgs};
        historyExpiry = setTimeout(() => { historySnapshot = null; }, 60_000);
        historyExpiry.unref();
      }
      scheduleAsyncDeleteSession(id, opts);
      return {
        sessionId: forked.sessionId,
        mode: "forked",
        retainedCount: targetIdx,
        userMessageUuids,
        uuidMap,
        remappedCursor,
      };
    }
    case "session/setPermissionMode": {
      const mode = string(params.mode,"permission mode",32);
      if (!["default","acceptEdits","plan","auto","dontAsk","bypassPermissions"].includes(mode)) throw new Error("Unsupported Claude Code permission mode: " + mode);
      const sess = getSession(params);
      if (!sess.query) return {mode};
      const res = await sess.query.setPermissionMode(mode);
      const effectiveMode = (typeof res?.mode === "string" && res.mode) ? res.mode : mode;
      return {mode: effectiveMode};
    }
    case "session/listPermissionRules": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) return {rules: []};
      const fn = target.query.listPermissionRules ?? target.query.getPermissionRules;
      if (typeof fn !== "function") return {rules: []};
      const res = await fn.call(target.query);
      return Array.isArray(res) ? {rules: res} : (res && typeof res === "object" ? res : {rules: []});
    }
    case "session/cancelQueuedMessage": {
      const target = getSession(params);
      const messageUuid = uuid(params.messageUuid);
      if (target.query && typeof target.query.cancelAsyncMessage === "function") {
        await target.query.cancelAsyncMessage(messageUuid);
        return {cancelled: true, messageUuid};
      }
      return {cancelled: false, messageUuid};
    }
    case "session/contextUsage": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持查询上下文用量");
      const detail = params.detail === "full" ? "full" : "summary";
      return await target.query.getContextUsage({detail});
    }
    case "session/accountInfo": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("请先打开或发送一条本地 Claude Code 会话消息后再查询账号信息");
      if (typeof target.query.accountInfo !== "function") throw new Error("当前 Claude Code SDK 版本不支持 accountInfo");
      return {account: await target.query.accountInfo()};
    }
    case "session/usage": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("请先打开或发送一条本地 Claude Code 会话消息后再查询实时配额");
      const usageFn = target.query.usage ?? target.query.getUsage ?? target.query.usage_EXPERIMENTAL_MAY_CHANGE_DO_NOT_RELY_ON_THIS_API_YET;
      if (typeof usageFn !== "function") throw new Error("当前 Claude Code SDK 版本未暴露结构化配额接口");
      const usage = await usageFn.call(target.query, {skipBehaviors: params.skipBehaviors !== false});
      const account = typeof target.query.accountInfo === "function"
        ? await target.query.accountInfo().catch(() => null)
        : null;
      return {usage, account};
    }
    case "session/backgroundTasks": {
      const target = getSession(params);
      if (!target.query || typeof target.query.backgroundTasks !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持转入后台任务");
      const toolUseId = typeof params.toolUseId === "string" && params.toolUseId.trim() ? params.toolUseId.trim() : undefined;
      const moved = await target.query.backgroundTasks(toolUseId);
      return {backgrounded: Boolean(moved)};
    }
    case "session/stopTask": {
      const target = getSession(params);
      if (!target.query || typeof target.query.stopTask !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持停止后台任务");
      const taskId = string(params.taskId, "task id", 200);
      await target.query.stopTask(taskId);
      return {stopped: true, taskId};
    }
    case "session/listSubagents": {
      const id = uuid(params.sessionId);
      const dir = params.cwd === undefined ? undefined : await directory(params.cwd).catch(() => undefined);
      const {subagents, details} = await listClaudeSubagentsMerged(sdk, id, {dir});
      return {subagents, details};
    }
    case "session/subagentMessages": {
      const id = uuid(params.sessionId);
      const rawAgentId = typeof params.agentId === "string" ? params.agentId.trim().slice(0, 200) : "";
      const toolUseId = typeof params.toolUseId === "string" ? params.toolUseId.trim().slice(0, 200) : "";
      const role = typeof params.role === "string" ? params.role.trim().slice(0, 200) : "";
      const prompt = typeof params.prompt === "string" ? params.prompt.trim().slice(0, 2000) : "";
      if (!rawAgentId && !toolUseId && !role && !prompt) throw new Error("Missing subagent id or hint");
      const dir = params.cwd === undefined ? undefined : await directory(params.cwd).catch(() => undefined);
      const res = await getClaudeSubagentMessagesMerged(sdk, id, {
        agentId: rawAgentId,
        toolUseId,
        role,
        prompt,
        dir,
      });
      return {agentId: res.agentId, title: res.title, messages: res.messages};
    }
    case "session/archive": {
      const id = uuid(params.sessionId);
      if (typeof sdk.archiveSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持归档会话");
      const existing = sessions.get(id);
      if (existing && !existing.closed) {
        if (existing.busy) throw new Error("当前会话正在运行任务，请先停止后再归档");
        closeSession(existing);
      }
      await sdk.archiveSession(id, {...(params.cwd === undefined ? {} : {dir: await directory(params.cwd)})});
      return {archived: true};
    }
    case "session/unarchive": {
      const id = uuid(params.sessionId);
      if (typeof sdk.unarchiveSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持取消归档");
      await sdk.unarchiveSession(id, {...(params.cwd === undefined ? {} : {dir: await directory(params.cwd)})});
      return {archived: false};
    }
    case "session/tag": {
      const id = uuid(params.sessionId);
      if (typeof sdk.tagSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持会话标签");
      const tag = params.tag === null || params.tag === undefined || String(params.tag).trim() === ""
        ? null : string(String(params.tag).trim(), "session tag", 64);
      await sdk.tagSession(id, tag, {...(params.cwd === undefined ? {} : {dir: await directory(params.cwd)})});
      return {tag};
    }
    case "mcp/setPermissionOverride": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      if (typeof target.query.setMcpPermissionModeOverride !== "function") throw new Error("当前 Claude Code SDK 版本不支持单 MCP 权限覆写");
      const serverName = string(params.serverName, "MCP server name", 200);
      const mode = params.mode === null || params.mode === undefined ? null : string(params.mode, "MCP permission mode", 16);
      if (mode !== null && !["default", "auto"].includes(mode)) throw new Error("Invalid MCP permission mode override");
      return await target.query.setMcpPermissionModeOverride(serverName, mode);
    }
    case "session/updateSettings": {
      const target = getSession(params);
      if (!target.query || typeof target.query.updateSettings !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持持久化设置更新");
      const source = string(params.source, "settings source", 32);
      if (!["localSettings", "userSettings"].includes(source)) throw new Error("Invalid settings source");
      const settingsObj = object(params.settings ?? {}, "settings");
      await target.query.updateSettings(source, settingsObj);
      return {ok: true};
    }
    case "session/setUltracode": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持切换 Ultracode");
      await target.query.applyFlagSettings({ultracode: params.enabled === true});
      return {ultracode: params.enabled === true};
    }
    case "system/doctor": {
      const cwd = params.cwd ? await directory(params.cwd).catch(() => "/home/agent/workspace") : "/home/agent/workspace";
      const userEnv = await loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
      const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
      try {
        const {stdout, stderr} = await promisify(execFile)(executable, ["doctor"], {cwd, env, timeout: 30_000, maxBuffer: 512 * 1024});
        return {ok: true, version: installation.version, sdkVersion: installation.sdkVersion, stdout: String(stdout || "").trim(), stderr: String(stderr || "").trim()};
      } catch (err) {
        return {
          ok: false,
          version: installation.version,
          sdkVersion: installation.sdkVersion,
          stdout: String(err?.stdout || "").trim(),
          stderr: String(err?.stderr || err?.message || err).trim(),
        };
      }
    }
    case "session/rewindFiles": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持文件回滚");
      const msgId = string(params.userMessageId,"user message id",200);
      const dryRun = params.dryRun === true;
      return await target.query.rewindFiles(msgId, {dryRun});
    }
    case "mcp/list": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) return {servers:[]};
      return {servers: await target.query.mcpServerStatus()};
    }
    case "mcp/toggle": {
      const name = string(params.serverName,"MCP server name",200);
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      await target.query.toggleMcpServer(name, params.enabled === true);
      return {};
    }
    case "mcp/reconnect": {
      const name = string(params.serverName,"MCP server name",200);
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      await target.query.reconnectMcpServer(name);
      return {};
    }
    case "mcp/setServers": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      const servers = object(params.servers ?? {}, "MCP servers");
      return await target.query.setMcpServers(servers);
    }
    case "session/reloadPlugins": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      if (typeof target.query.reloadPlugins !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载插件");
      const opts = {};
      if (typeof params.holdOnCacheImpact === "boolean") opts.holdOnCacheImpact = params.holdOnCacheImpact;
      if (typeof params.refuseIfBusy === "boolean") opts.refuseIfBusy = params.refuseIfBusy;
      if (Array.isArray(params.addPlugins)) opts.addPlugins = params.addPlugins;
      return await target.query.reloadPlugins(opts);
    }
    case "session/reloadSkills": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      if (typeof target.query.reloadSkills !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载技能");
      return await target.query.reloadSkills();
    }
    case "session/reloadOutputStyles": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) throw new Error("No active local Claude Code session");
      if (typeof target.query.reloadOutputStyles !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载输出风格");
      return await target.query.reloadOutputStyles();
    }
    case "session/reinitialize": {
      const target = getSession(params);
      if (!target.query || typeof target.query.reinitialize !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持重新初始化");
      return {initialization: await target.query.reinitialize()};
    }
    case "agent/list": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (!target?.query) return {agents:[]};
      return {agents: await target.query.supportedAgents()};
    }
    case "turn/start": {
      const session=getSession(params);
      if (session.busy) throw new Error("A Claude Code turn is already running; interrupt it before sending another prompt");
      const content=params.content;
      if (typeof content === "string") string(content,"prompt",maximumFrame);
      else if (!Array.isArray(content) || !content.length || content.some(block=>!block || !["text","image","document"].includes(block.type))) throw new Error("Invalid Claude Code prompt content");
      const messageId = typeof params.clientMessageId === "string" && /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(params.clientMessageId)
        ? params.clientMessageId : randomUUID();
      session.busy=true;
      session.interruptedTurn=false;
      session.turnFinished=new Promise(resolve => { session.finishTurn=resolve; });
      try {
        const message = {type:"user",session_id:session.id,uuid:messageId,parent_tool_use_id:null,origin:{kind:"human"},message:{role:"user",content}};
        if (session.remoteTransport) await session.remoteTransport.sendMessage(message);
        else session.input.push(message);
      } catch (error) {
        session.busy = false;
        session.finishTurn?.();
        throw error;
      }
      session.lastActivity=Date.now();
      return {messageId};
    }
    case "turn/steer": {
      const session=getSession(params);
      const content=params.content;
      if (typeof content === "string") string(content,"prompt",maximumFrame);
      else if (!Array.isArray(content) || !content.length || content.some(block=>!block || !["text","image","document"].includes(block.type))) throw new Error("Invalid Claude Code steer content");
      const messageId = typeof params.clientMessageId === "string" && /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(params.clientMessageId)
        ? params.clientMessageId : randomUUID();
      const wasBusy = Boolean(session.busy);
      if (!wasBusy) {
        session.busy = true;
        session.interruptedTurn = false;
        session.turnFinished = new Promise(resolve => { session.finishTurn = resolve; });
      }
      try {
        const message = {type:"user",session_id:session.id,uuid:messageId,parent_tool_use_id:null,origin:{kind:"human"},message:{role:"user",content}};
        if (session.remoteTransport) await session.remoteTransport.sendMessage(message);
        else session.input.push(message);
      } catch (error) {
        if (!wasBusy) {
          session.busy = false;
          session.finishTurn?.();
        }
        throw error;
      }
      session.lastActivity = Date.now();
      return {messageId, mode: wasBusy ? "native" : "started"};
    }
    case "turn/interrupt": {
      return interruptClaudeTurn(getSession(params), {
        closeSession,
        onClosed: session => event("claude/sessionClosed", {sessionId: session.id, reason: "已中断 Claude Code；下次发送时将恢复此会话", interrupted: true}),
      });
    }
    case "session/setModel": {
      const model = params.model === undefined || params.model === null ? undefined : string(params.model,"model",256);
      const sess = getSession(params);
      if (sess.query) await sess.query.setModel(model);
      return {};
    }
    case "session/setEffort": {
      const effort = params.effort === undefined || params.effort === null ? null : string(params.effort,"effort",48).trim();
      const nativeEfforts = new Set(["low", "medium", "high", "xhigh", "max"]);
      if (effort !== null && !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/.test(effort)) throw new Error("Invalid Claude Code effort level");
      const sess = getSession(params);
      if (effort !== null && !sess.customProvider && !nativeEfforts.has(effort)) {
        throw new Error(`官方 Claude Code 暂不支持推理强度：${effort}`);
      }
      if (sess.query) {
        if (effort === null || nativeEfforts.has(effort)) {
          await sess.query.applyFlagSettings({effortLevel: effort});
        } else {
          // 非内置自定义强度由网关 URL 注入，需客户端重建空闲会话或在下一轮生效
          return {reopenRequired: true};
        }
      }
      return {};
    }
    case "session/setThinkingDisplay": {
      const raw = params.display;
      const display = (raw === undefined || raw === null || raw === "" || raw === "auto") ? null : string(raw,"thinking display",32);
      if (display !== null && !["summarized","omitted","highlights"].includes(display)) throw new Error("Invalid thinking display mode");
      const sess = getSession(params);
      if (sess.query) await sess.query.setMaxThinkingTokens(null,display);
      return {};
    }
    case "session/setFastMode": {
      if (params.enabled !== null && typeof params.enabled !== "boolean") throw new Error("Invalid fast mode setting");
      const sess = getSession(params);
      if (sess.query) await sess.query.applyFlagSettings({fastMode:params.enabled});
      return {};
    }
    case "session/setWebSearch": {
      const sess = getSession(params);
      if (!sess.query) throw new Error("会话尚未就绪，无法切换网页搜索");
      if (sess.isRemote) throw new Error("远端 Claude 会话不支持在线切换网页搜索，请新建会话后设置");
      const mode = webSearchMode(params.mode);
      await applyWebSearchMode(sess, mode);
      return {webSearch: mode};
    }
    case "model/list": {
      const target = params.sessionId ? getSession(params) : [...sessions.values()].find(s => !s.closed && s.query);
      if (target?.query) {
        const models = await target.query.supportedModels();
        cachedProbeModels = models;
        return {models};
      }
      if (Array.isArray(cachedProbeModels) && cachedProbeModels.length && params.refresh !== true) {
        return {models: cachedProbeModels};
      }
      // 无活跃会话时使用轻量级预热查询拉取当前账号/API Key 真实可用模型列表，随后立即关闭临时进程
      const cwd = await directory(params.cwd || "/home/agent/workspace").catch(() => "/home/agent");
      const userEnv = await loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
      const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
      if (params.apiKey) env.ANTHROPIC_API_KEY = string(params.apiKey, "API key");
      if (params.oauthToken) env.CLAUDE_CODE_OAUTH_TOKEN = string(params.oauthToken, "OAuth token");
      if (params.baseUrl) env.ANTHROPIC_BASE_URL = string(params.baseUrl, "provider URL").replace(/\/$/, "");
      const probeCtrl = new AbortController();
      const probeInput = inputQueue();
      let warm = null, q = null;
      try {
        warm = await sdk.startup({
          options: {
            cwd, env, pathToClaudeCodeExecutable: executable, abortController: probeCtrl,
            permissionMode: "plan", settingSources: ["user"], sandbox: {enabled: false},
          },
          initializeTimeoutMs: 45_000,
        });
        q = warm.query(probeInput);
        await q.initializationResult();
        const models = await q.supportedModels();
        cachedProbeModels = models;
        cachedProbeAgents = await q.supportedAgents().catch(() => cachedProbeAgents);
        return {models};
      } finally {
        probeInput.close();
        try { q?.close(); } catch {}
        try { warm?.close(); } catch {}
        probeCtrl.abort();
      }
    }
    case "command/list": {
      const target = getSession(params);
      if (!target.query) return {commands: []};
      const rawCommands = await target.query.supportedCommands();
      const termOnly = target.terminalSlashCommands;
      const commands = Array.isArray(rawCommands)
        ? rawCommands.filter(c => {
            const cname = String(c?.name || "").replace(/^\//, "").trim().toLowerCase();
            if (termOnly && termOnly.size > 0 && termOnly.has(cname)) return false;
            return !(c?.terminal_only || c?.terminalOnly || c?.source === "terminal_slash_commands");
          })
        : [];
      return {commands};
    }
    default: throw new Error("Unsupported Claude Code bridge method: " + method);
  }
}
async function handle(packet) {
  object(packet,"RPC packet");
  if (typeof packet.id !== "string" && !Number.isSafeInteger(packet.id)) throw new Error("Invalid RPC identity");
  if (!Object.hasOwn(packet,"method")) {
    try { answer(packet); } catch {}
    return;
  }
  if (operations.has(packet.id)) throw new Error("Duplicate Claude Code request identity");
  if (operations.size>=64) throw new Error("Too many pending Claude Code operations");
  operations.add(packet.id);
  try {
    const method = string(packet.method,"method",200);
    if (!CLAUDE_SDK_FREE_METHODS.has(method)) await ensureSdkLoaded();
    output({id:packet.id,result:await dispatch(method,object(packet.params ?? {},"RPC parameters"))});
  }
  catch(error) {output({id:packet.id,error:{code:-32000,message:error.message}});}
  finally {operations.delete(packet.id);}
}
function shutdown() {
  if (closing) return;
  closing=true;
  disposeAllPrewarmedSpares();
  remoteControlDaemons.stopAll();
  for (const session of [...sessions.values()]) closeSession(session);
  process.stdin.pause();
  process.stdin.unref?.();
}
let buffered=Buffer.alloc(0);
process.stdin.on("data",chunk=>{
  try {
    buffered=Buffer.concat([buffered,chunk]);
    let end;
    while ((end=buffered.indexOf(10))>=0) {
      if (end>maximumFrame) throw new Error("Claude Code transport input limit exceeded");
      const line=buffered.subarray(0,end);buffered=buffered.subarray(end+1);
      const packet=JSON.parse(new TextDecoder("utf-8",{fatal:true}).decode(line));
      if (packet.method === "galiais/clientState" && packet.id === undefined) {
        if (packet.params?.attached === false || packet.params?.screenOff === true) {
          disposeAllPrewarmedSpares();
        }
        continue;
      }
      if (packet.id === undefined) continue;
      handle(packet).catch(()=>{process.exitCode=1;shutdown();});
    }
    if (buffered.length>maximumFrame) throw new Error("Claude Code transport input limit exceeded");
  } catch {process.exitCode=1;shutdown();}
});
process.stdin.once("end",shutdown);
process.stdin.once("error",shutdown);
process.stdout.once("error",shutdown);
for (const signal of ["SIGTERM","SIGINT"]) process.once(signal,shutdown);
