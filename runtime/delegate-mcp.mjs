// GALIAIS 通用多边委派 MCP 服务器 v2.0（零第三方依赖；支持异步任务手柄防超时、请求取消与进程内复用）。
// 同时导出 createDelegateMcpHandler() 供 claude-host.mjs 以 Claude SDK 进程内模式零子进程挂载。
import net from "node:net";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {validateSocketSecurity} from "./security-policy.mjs";

const MAX_TASK_CHARS = 100_000;
const MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
const ALLOWED_EFFORTS = new Set(["inherit", "none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"]);
// 在 MCP wait 调用中单次等待上限设为 150s，远低于 Antigravity 180s 硬超时，避免客户端误杀正在运行的子代理。
const MAX_MCP_WAIT_SEC = 150;
const DEFAULT_MCP_WAIT_SEC = 90;

const optionalSubagentProperties = {
  description: {
    type: "string",
    description: "简短的任务标题（3-12 个字），用于时间线卡片和子会话命名（可选）",
  },
  model: {
    type: "string",
    description: "可选：模型 ID；省略时继承父会话或用户配置，跨引擎时用目标默认，续跑时保留子会话模型",
  },
  effort: {
    type: "string",
    description: "可选：推理强度（如 none、minimal、low、medium、high、xhigh、max、ultra 或自定义档位）；省略或 inherit 遵循继承配置",
  },
  service_tier: {
    type: "string",
    description: "可选：Codex 速度档位（如 priority、ultrafast、flex 或自定义档位）；省略或 inherit 遵循继承配置",
  },
  resume_session_id: {
    type: "string",
    description: "可选：传入此前由本会话派生的子代理 session_id，以复用其完整上下文继续追问或迭代",
  },
};

export const DELEGATE_TOOLS = [
  {
    name: "delegate_to_agent",
    description: "把一个独立、边界清晰的子任务委派给子代理在当前工作区完成并返回结果（支持多子代理并行、无总时长限制）。省略 agent_id 或传 \"inherit\" 时默认继承当前父会话的 Agent、模型与推理强度（或沿用用户设置的默认子代理）；也可显式指定 codex、claude、antigravity 与 model/effort，或用 resume_session_id 续跑已有子代理。若任务预计超过 2 分钟，推荐改用异步 delegate_start + delegate_wait 以防客户端超时。",
    inputSchema: {
      type: "object",
      properties: {
        agent_id: {
          type: "string",
          description: "可选：目标 Agent 标识（如 codex、claude、antigravity；留空或传 inherit 则默认继承父会话 Agent 与模型）",
        },
        task: {
          type: "string",
          description: "完整、可独立执行的任务描述，包括目标、约束和验收方式",
        },
        ...optionalSubagentProperties,
      },
      required: ["task"],
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
  {
    name: "delegate_to_codex",
    description: "把一个独立、边界清晰的子任务交给 OpenAI Codex 在同一工作区完成，并返回它的最终回答（支持多子代理并行、无总时长限制，可指定模型/推理强度或续跑已有子代理）。若为深度审查或 xhigh 长推理任务，推荐使用 delegate_start + delegate_wait。不要用于简单问题。",
    inputSchema: {
      type: "object",
      properties: {
        task: {type: "string", description: "完整、可独立执行的任务描述，包括目标、约束和验收方式"},
        ...optionalSubagentProperties,
      },
      required: ["task"],
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
  {
    name: "delegate_start",
    description: "异步启动子代理任务并立即返回 jobId（毫秒级返回，彻底规避 MCP 超时限制；支持多子代理并行后分别 delegate_wait 汇总）。",
    inputSchema: {
      type: "object",
      properties: {
        agent_id: {
          type: "string",
          description: "可选：目标 Agent 标识（如 codex、claude、antigravity；留空或 inherit 继承父会话）",
        },
        task: {
          type: "string",
          description: "完整、可独立执行的任务描述，包括目标、约束和验收方式",
        },
        ...optionalSubagentProperties,
      },
      required: ["task"],
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
  {
    name: "delegate_wait",
    description: "等待异步委派任务完成并返回结果；若在 timeout_sec（默认 90 秒，上限 150 秒）内尚未完成，会无损返回 running 状态，可继续再次等待而不丢失子代理。",
    inputSchema: {
      type: "object",
      properties: {
        job_id: {type: "string", description: "由 delegate_start 返回的 jobId"},
        timeout_sec: {type: "number", description: "本次等待秒数（默认 90，范围 1~150）"},
      },
      required: ["job_id"],
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
  {
    name: "delegate_status",
    description: "非阻塞查询异步委派任务的当前状态、已耗时及完成后结果。",
    inputSchema: {
      type: "object",
      properties: {
        job_id: {type: "string", description: "由 delegate_start 返回的 jobId"},
      },
      required: ["job_id"],
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
  {
    name: "delegate_list",
    description: "列出所有会话与 Agent 正在运行及最近完成的异步委派任务（支持跨会话/跨 Agent 读取）。",
    inputSchema: {
      type: "object",
      properties: {},
      additionalProperties: false,
    },
    _meta: {"anthropic/alwaysLoad": true},
  },
];

function optionalCleanString(raw, maxLen, field) {
  if (raw === undefined) return undefined;
  if (typeof raw !== "string" || raw.trim().length > maxLen) {
    throw Object.assign(new Error(`Invalid ${field}`), {code: -32602});
  }
  return raw.trim() || undefined;
}

export function validateDelegateTaskArgs(name, args) {
  const safeArgs = args && typeof args === "object" ? args : {};
  if (name !== "delegate_to_codex" && safeArgs.agent_id != null &&
      (typeof safeArgs.agent_id !== "string" || safeArgs.agent_id.trim().length > 48)) {
    throw Object.assign(new Error("Invalid agent_id"), {code: -32602});
  }
  const rawAgentId = name === "delegate_to_codex"
    ? "codex"
    : optionalCleanString(safeArgs.agent_id, 48, "agent_id")?.toLowerCase();
  const targetAgent = (!rawAgentId || rawAgentId === "inherit" || rawAgentId === "self") ? "" : rawAgentId;
  const task = safeArgs.task;
  if (targetAgent && !/^[a-z0-9_-]{1,48}$/.test(targetAgent)) throw Object.assign(new Error("Invalid agent_id"), {code: -32602});
  if (typeof task !== "string" || !task.trim() || task.length > MAX_TASK_CHARS) throw Object.assign(new Error("Invalid task"), {code: -32602});
  const description = optionalCleanString(safeArgs.description, 120, "description");
  const model = optionalCleanString(safeArgs.model, 120, "model");
  const rawEffort = optionalCleanString(safeArgs.effort, 48, "effort");
  const safeTokenRe = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;
  if (rawEffort !== undefined && rawEffort.toLowerCase() !== "inherit" && !safeTokenRe.test(rawEffort)) {
    throw Object.assign(new Error("Invalid effort: expected safe option token"), {code: -32602});
  }
  const rawServiceTier = optionalCleanString(safeArgs.service_tier ?? safeArgs.serviceTier, 48, "service_tier");
  if (rawServiceTier !== undefined && rawServiceTier.toLowerCase() !== "inherit" && !safeTokenRe.test(rawServiceTier)) {
    throw Object.assign(new Error("Invalid service_tier: expected safe option token"), {code: -32602});
  }
  const resumeSessionId = optionalCleanString(safeArgs.resume_session_id, 128, "resume_session_id");
  if (resumeSessionId !== undefined && !/^[a-zA-Z0-9._-]{1,128}$/.test(resumeSessionId)) {
    throw Object.assign(new Error("Invalid resume_session_id"), {code: -32602});
  }
  return {
    targetAgent,
    task,
    ...(description ? {description} : {}),
    ...(model ? {model} : {}),
    ...(rawEffort ? {effort: rawEffort} : {}),
    ...(rawServiceTier ? {serviceTier: rawServiceTier} : {}),
    ...(resumeSessionId ? {resumeSessionId} : {}),
  };
}

/**
 * 构建可复用的委派 JSON-RPC 处理器（既可用于 stdio MCP，也可直接挂载到 Claude SDK 进程内传输层）。
 * @param {object} opts { enabled: boolean, invoke: (op, payload, signal) => Promise<{ok, text?, data?}>, serverName?, serverVersion?, includeAsyncTools? }
 */
export function createDelegateMcpHandler(opts) {
  const enabled = opts?.enabled !== false;
  const invoke = opts.invoke;
  const serverName = opts.serverName || "galiais";
  const serverVersion = opts.serverVersion || "2.0.0";
  const includeAsyncTools = opts.includeAsyncTools !== false;
  const exposedTools = includeAsyncTools ? DELEGATE_TOOLS : DELEGATE_TOOLS.slice(0, 2);
  const inFlightControllers = new Map();

  return async function handleMessage(message) {
    if (!message || typeof message !== "object") return null;
    const {id, method, params} = message;
    if (method === "notifications/cancelled") {
      const reqId = params?.requestId;
      const ctrl = reqId !== undefined ? inFlightControllers.get(String(reqId)) : null;
      if (ctrl) ctrl.abort();
      return null;
    }
    if (id === undefined) return null;
    const ctrl = new AbortController();
    inFlightControllers.set(String(id), ctrl);
    try {
      if (method === "initialize") {
        return {
          jsonrpc: "2.0",
          id,
          result: {
            protocolVersion: params?.protocolVersion ?? "2025-06-18",
            capabilities: {tools: {}},
            serverInfo: {name: serverName, version: serverVersion},
          },
        };
      }
      if (method === "ping") return {jsonrpc: "2.0", id, result: {}};
      if (method === "tools/list") return {jsonrpc: "2.0", id, result: {tools: enabled ? exposedTools : []}};
      if (method === "tools/call") {
        if (!enabled) throw Object.assign(new Error("此会话未启用委派"), {code: -32602});
        const name = String(params?.name || "");
        const args = params?.arguments && typeof params.arguments === "object" ? params.arguments : {};
        if (name === "delegate_to_codex" || name === "delegate_to_agent") {
          const payload = validateDelegateTaskArgs(name, args);
          const result = await invoke("run", payload, ctrl.signal);
          return {
            jsonrpc: "2.0",
            id,
            result: {content: [{type: "text", text: result?.text || "（没有返回文字结果）"}], isError: result?.ok !== true},
          };
        }
        if (name === "delegate_start") {
          const payload = validateDelegateTaskArgs(name, args);
          const result = await invoke("start", payload, ctrl.signal);
          const text = result?.data ? JSON.stringify(result.data, null, 2) : String(result?.text || "");
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}], isError: result?.ok !== true}};
        }
        if (name === "delegate_wait") {
          const jobId = optionalCleanString(args.job_id, 96, "job_id");
          if (!jobId) throw Object.assign(new Error("Invalid job_id"), {code: -32602});
          const rawSec = Number(args.timeout_sec);
          const timeoutSec = Number.isFinite(rawSec) && rawSec > 0
            ? Math.min(MAX_MCP_WAIT_SEC, Math.max(1, Math.round(rawSec)))
            : DEFAULT_MCP_WAIT_SEC;
          const result = await invoke("wait", {jobId, timeoutSec}, ctrl.signal);
          const text = result?.data ? JSON.stringify(result.data, null, 2) : String(result?.text || "");
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}], isError: result?.ok !== true}};
        }
        if (name === "delegate_status") {
          const jobId = optionalCleanString(args.job_id, 96, "job_id");
          if (!jobId) throw Object.assign(new Error("Invalid job_id"), {code: -32602});
          const result = await invoke("status", {jobId}, ctrl.signal);
          const text = result?.data ? JSON.stringify(result.data, null, 2) : String(result?.text || "");
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}], isError: result?.ok !== true}};
        }
        if (name === "delegate_list") {
          const result = await invoke("list", {}, ctrl.signal);
          const text = result?.data ? JSON.stringify(result.data, null, 2) : String(result?.text || "");
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}], isError: result?.ok !== true}};
        }
        throw Object.assign(new Error("Unknown tool"), {code: -32602});
      }
      throw Object.assign(new Error("Method not found"), {code: -32601});
    } catch (error) {
      return {jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}};
    } finally {
      inFlightControllers.delete(String(id));
    }
  };
}

function invokeOverDelegateSocket(socketPath, token, timeoutMs, op, payload, signal) {
  return new Promise((resolve) => {
    if (signal?.aborted) {
      resolve({ok: false, text: "委派请求已取消"});
      return;
    }
    if (process.platform !== "win32") {
      const sec = validateSocketSecurity(socketPath, {requireExists: true, requireDir0700: false});
      if (!sec.ok) {
        resolve({ok: false, text: `委派通道安全校验失败：${sec.reason}`});
        return;
      }
    }
    const connection = net.createConnection(socketPath);
    const chunks = [];
    let totalBytes = 0;
    let settled = false;
    const onAbort = () => finish({ok: false, text: "委派请求已取消"});
    const finish = (value) => {
      if (!settled) {
        settled = true;
        if (timer) clearTimeout(timer);
        if (signal) signal.removeEventListener("abort", onAbort);
        connection.destroy();
        resolve(value);
      }
    };
    const effectiveTimeout = op === "run" ? timeoutMs : (op === "wait" ? 0 : 20_000);
    const timer = effectiveTimeout > 0
      ? setTimeout(() => finish({ok: false, text: "委派等待超时，已中止本次等待"}), effectiveTimeout)
      : null;
    if (signal) signal.addEventListener("abort", onAbort, {once: true});
    connection.once("connect", () => {
      const frame = op === "run" ? {token, ...payload} : {token, op, ...payload};
      connection.write(JSON.stringify(frame) + "\n");
    });
    connection.on("data", (chunk) => {
      if (settled) return;
      const bufChunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      totalBytes += bufChunk.length;
      if (totalBytes > MAX_RESPONSE_BYTES) { finish({ok: false, text: "委派结果超过限制"}); return; }
      const end = bufChunk.indexOf(10);
      if (end < 0) {
        chunks.push(bufChunk);
        return;
      }
      chunks.push(bufChunk.subarray(0, end));
      try {
        const reply = JSON.parse(Buffer.concat(chunks).toString("utf8"));
        finish({
          ok: reply.ok === true,
          text: String(reply.text ?? ""),
          ...(reply.data !== undefined ? {data: reply.data} : {}),
        });
      } catch {
        finish({ok: false, text: "委派结果格式无效"});
      }
    });
    connection.once("error", (error) => finish({ok: false, text: "无法连接委派通道：" + error.message}));
    connection.once("close", () => finish({ok: false, text: "委派通道已关闭"}));
  });
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  const socketPath = process.env.GALIAIS_DELEGATE_SOCKET;
  const token = process.env.GALIAIS_DELEGATE_TOKEN;
  const enabled = Boolean(socketPath && token);
  const rawTimeoutEnv = Number(process.env.GALIAIS_DELEGATE_TIMEOUT_MS);
  const DELEGATE_TIMEOUT_MS = Number.isFinite(rawTimeoutEnv) && rawTimeoutEnv > 0 ? Math.max(1_000, rawTimeoutEnv) : 0;

  const handler = createDelegateMcpHandler({
    enabled,
    invoke: (op, payload, signal) => invokeOverDelegateSocket(socketPath, token, DELEGATE_TIMEOUT_MS, op, payload, signal),
  });

  process.stdout.on("error", err => { if (err?.code === "EPIPE" || err?.code === "ERR_STREAM_DESTROYED") process.exit(0); });
  const send = packet => { if (packet && !process.stdout.destroyed) process.stdout.write(JSON.stringify(packet) + "\n"); };
  let input = "";
  let inFlight = 0;
  let stdinEnded = false;
  const maybeExit = () => { if (stdinEnded && inFlight === 0) process.exit(0); };

  process.stdin.setEncoding("utf8");
  process.stdin.on("data", (chunk) => {
    input += chunk;
    if (input.length > 8 * 1024 * 1024) process.exit(1);
    let end;
    while ((end = input.indexOf("\n")) >= 0) {
      const line = input.slice(0, end).trim();
      input = input.slice(end + 1);
      if (!line) continue;
      let message;
      try { message = JSON.parse(line); } catch { continue; }
      inFlight += 1;
      void handler(message).then(send).finally(() => {
        inFlight -= 1;
        maybeExit();
      });
    }
  });
  process.stdin.once("end", () => {
    stdinEnded = true;
    maybeExit();
  });
  for (const sig of ["SIGTERM", "SIGINT"]) {
    process.once(sig, () => process.exit(0));
  }
}
