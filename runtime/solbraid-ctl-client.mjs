// Solbraid 统一宿主控制总线客户端（零第三方依赖）。
// 供原生 `solbraid` CLI、Claude 进程内 SDK 工具、Codex 原生工具以及兼容层 MCP 共享：
// - 统一解析 `~/.galiais/run/plugin-ctl.sock` 与 0600 令牌文件，执行四重 Socket 安全校验；
// - 按动作精细化超时（长委派 / 异步等待支持无上限 0），仅对幂等只读操作在瞬态断开时做单次退避重试；
// - 自动将大体积截图 Base64 落盘为 0600 本地图片文件，避免 JSON-RPC / stdio 管道断流。
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import {randomBytes} from "node:crypto";
import {validateSocketSecurity} from "./security-policy.mjs";

export const MAX_CONTROL_FRAME_BYTES = 10 * 1024 * 1024;

export const ACTION_TIMEOUT_MS = Object.freeze({
  hostHealth: 10_000,
  translateRequest: 15_000,
  translateResponse: 15_000,
  listTranslators: 10_000,
  list: 20_000,
  read: 20_000,
  logs: 20_000,
  snapshots: 20_000,
  validate: 45_000,
  scaffold: 45_000,
  apply: 90_000,
  reload: 45_000,
  test: 45_000,
  testSdui: 45_000,
  testDriver: 130_000,
  rollback: 60_000,
  studioOverride: 45_000,
  installDeps: 240_000,
  selfBuild: 920_000,
  selfBuildRequestRollback: 180_000,
  fileRead: 30_000,
  fileEdit: 45_000,
  fileCreate: 30_000,
  fileSearch: 45_000,
  fileRevert: 30_000,
  mobileStatus: 20_000,
  mobileScreenshot: 60_000,
  mobileUiTree: 45_000,
  mobileTap: 180_000,
  mobileSwipe: 180_000,
  mobileType: 180_000,
  mobileKey: 180_000,
  mobileApp: 180_000,
  mobileClipboard: 180_000,
  mobileDevice: 180_000,
  mobileIntent: 180_000,
  mobileNotification: 180_000,
  mobileFiles: 90_000,
  mobileHost: 120_000,
  pcHosts: 360_000,
  pcScreenshot: 60_000,
  pcUiTree: 45_000,
  pcWindow: 30_000,
  pcMouse: 30_000,
  pcKeyboard: 30_000,
  pcShell: 260_000,
  pcProcess: 35_000,
  pcSystem: 35_000,
  pcFiles: 120_000,
  pcClipboard: 30_000,
  pcBrowser: 60_000,
  pcWake: 20_000,
  browserStatus: 20_000,
  browserOpen: 90_000,
  browserSnapshot: 45_000,
  browserRead: 45_000,
  browserClick: 180_000,
  browserType: 180_000,
  browserScroll: 45_000,
  browserWait: 90_000,
  browserBack: 60_000,
  browserForward: 60_000,
  browserReload: 60_000,
  browserTabs: 90_000,
  browserDialog: 30_000,
  browserScreenshot: 60_000,
  browserLogs: 20_000,
  browserAskUser: 0,
  browserClose: 30_000,
  browserClearData: 60_000,
  toolchains: 600_000,
  deps: 300_000,
  compile: 600_000,
  // 跨 Agent 委派：start/status/list 为毫秒级控制帧；run/wait 默认不设硬截断上限（0）
  delegateStart: 30_000,
  delegateStatus: 15_000,
  delegateList: 15_000,
  delegateWait: 0,
  delegateRun: 0,
  delegateCancel: 15_000,
  delegateRecord: 10_000,
  sessionList: 20_000,
  sessionRead: 30_000,
  jobStart: 20_000,
  jobStatus: 15_000,
  jobList: 15_000,
  jobWait: 0,
});

/** 仅允许对严格幂等的只读动作在瞬态连接重置（如热重启）时执行单次短重试，严禁重试任何写/执行操作。 */
export const IDEMPOTENT_READ_ACTIONS = new Set([
  "hostHealth",
  "translateRequest",
  "translateResponse",
  "listTranslators",
  "list",
  "read",
  "logs",
  "snapshots",
  "validate",
  "fileRead",
  "fileSearch",
  "mobileStatus",
  "pcHosts",
  "browserStatus",
  "browserLogs",
  "browserTabs",
  "delegateStatus",
  "delegateList",
  "sessionList",
  "sessionRead",
  "jobStatus",
  "jobList",
]);

export const LOCAL_ONLY_ACTIONS = new Set([
  "selfBuild",
  "selfBuildRequestRollback",
  "apply",
  "rollback",
  "studioOverride",
  "mobileStatus",
  "mobileScreenshot",
  "mobileUiTree",
  "mobileTap",
  "mobileSwipe",
  "mobileType",
  "mobileKey",
  "mobileApp",
  "mobileClipboard",
  "mobileDevice",
  "mobileIntent",
  "mobileNotification",
  "mobileFiles",
  "mobileHost",
  "pcHosts",
  "pcScreenshot",
  "pcUiTree",
  "pcWindow",
  "pcMouse",
  "pcKeyboard",
  "pcShell",
  "pcProcess",
  "pcSystem",
  "pcFiles",
  "pcClipboard",
  "pcBrowser",
  "pcWake",
  "browserStatus",
  "browserOpen",
  "browserSnapshot",
  "browserRead",
  "browserClick",
  "browserType",
  "browserScroll",
  "browserWait",
  "browserBack",
  "browserForward",
  "browserReload",
  "browserTabs",
  "browserDialog",
  "browserScreenshot",
  "browserLogs",
  "browserAskUser",
  "browserClose",
  "browserClearData",
]);

export function resolveHostControlConfig(env = process.env) {
  const home = env.HOME || "/home/agent";
  const defaultSock = path.join(home, ".galiais", "run", "plugin-ctl.sock");
  const defaultTokenFile = path.join(home, ".galiais", "run", "plugin-ctl.token");
  const socketPath = env.SOLBRAID_PLUGIN_CTL_SOCKET || defaultSock;
  let token = env.SOLBRAID_PLUGIN_CTL_TOKEN || "";
  if (!token) {
    const tokenFile = env.SOLBRAID_PLUGIN_CTL_TOKEN_FILE || defaultTokenFile;
    try {
      token = fs.readFileSync(tokenFile, "utf8").trim();
    } catch {}
  }
  return {home, socketPath, token};
}

/**
 * 将截图返回的 Base64 数据安全落盘为 0600 本地图片文件，并按需清理最旧文件防止临时目录膨胀。
 */
export function saveScreenshotArtifact(base64Data, {mimeType = "image/jpeg", prefix = "shot", home = process.env.HOME || "/home/agent"} = {}) {
  if (typeof base64Data !== "string" || !base64Data) return null;
  const dir = path.join(home, ".galiais", "tmp", "screenshots");
  fs.mkdirSync(dir, {recursive: true, mode: 0o700});
  const ext = String(mimeType || "").includes("png") ? "png" : String(mimeType || "").includes("webp") ? "webp" : "jpg";
  const fileName = `${prefix}-${Date.now()}-${randomBytes(4).toString("hex")}.${ext}`;
  const fullPath = path.join(dir, fileName);
  const bytes = Buffer.from(base64Data, "base64");
  fs.writeFileSync(fullPath, bytes, {mode: 0o600});
  // 异步尽力清理超出 40 张的历史截图
  try {
    const entries = fs.readdirSync(dir)
      .filter(f => /\.(?:jpg|jpeg|png|webp)$/i.test(f))
      .map(name => ({name, mtime: fs.statSync(path.join(dir, name)).mtimeMs}))
      .sort((a, b) => b.mtime - a.mtime);
    for (const stale of entries.slice(40)) {
      try { fs.unlinkSync(path.join(dir, stale.name)); } catch {}
    }
  } catch {}
  return {imagePath: fullPath, bytes: bytes.length, mimeType: mimeType || "image/jpeg"};
}

function sendControlFrameOnce({socketPath, token, action, params, sessionId, timeoutMs, signal}) {
  return new Promise(resolve => {
    if (signal?.aborted) {
      resolve({ok: false, error: "请求已取消", aborted: true});
      return;
    }
    const isWinPipe = process.platform === "win32" && socketPath.startsWith("\\\\.\\pipe\\");
    if (!isWinPipe && process.platform !== "win32") {
      // 仅对默认 ~/.galiais/run 下的生产 Socket 强制目录 0700，测试临时目录仍校验非符号链接+0600+同 UID
      const strictDir = path.basename(path.dirname(socketPath)) === "run";
      const sec = validateSocketSecurity(socketPath, {requireExists: true, requireDir0700: strictDir});
      if (!sec.ok) {
        resolve({ok: false, error: `控制通道安全校验未通过：${sec.reason}`, retryable: false});
        return;
      }
    }
    const conn = net.createConnection(socketPath);
    const chunks = [];
    let totalBytes = 0;
    let settled = false;
    const onAbort = () => finish({ok: false, error: "请求已取消", aborted: true});
    const finish = val => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      if (signal) signal.removeEventListener("abort", onAbort);
      conn.destroy();
      resolve(val);
    };
    const timer = timeoutMs > 0
      ? setTimeout(() => finish({ok: false, error: `控制通道请求超时（>${Math.round(timeoutMs / 1000)}s）`, timedOut: true}), timeoutMs)
      : null;
    if (signal) signal.addEventListener("abort", onAbort, {once: true});
    conn.once("connect", () => {
      try {
        conn.write(JSON.stringify({token, action, params, ...(sessionId ? {sessionId} : {})}) + "\n");
      } catch (err) {
        finish({ok: false, error: `写入控制通道失败：${err?.message || err}`, retryable: true});
      }
    });
    conn.on("data", chunk => {
      if (settled) return;
      const bufChunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      totalBytes += bufChunk.length;
      if (totalBytes > MAX_CONTROL_FRAME_BYTES) {
        finish({ok: false, error: "控制通道响应超过 10MB 大小限制"});
        return;
      }
      const nl = bufChunk.indexOf(10);
      if (nl < 0) {
        chunks.push(bufChunk);
        return;
      }
      chunks.push(bufChunk.subarray(0, nl));
      try {
        const line = Buffer.concat(chunks).toString("utf8");
        const reply = JSON.parse(line);
        finish(reply && typeof reply === "object" ? reply : {ok: false, error: "控制通道返回格式无效"});
      } catch {
        finish({ok: false, error: "控制通道返回格式无效"});
      }
    });
    conn.once("error", err => {
      const retryable = ["ECONNRESET", "EAGAIN", "EPIPE", "ENOENT", "ECONNREFUSED"].includes(err?.code);
      finish({ok: false, error: `无法连接控制通道 (${socketPath})：${err.message}`, retryable});
    });
    conn.once("close", () => finish({ok: false, error: "控制通道已关闭", retryable: true}));
  });
}

/**
 * 调用 Solbraid 统一宿主控制总线。
 * @param {string} action 动作名
 * @param {object} [params] 参数对象
 * @param {object} [options] { socketPath?, token?, timeoutMs?, signal?, env?, sessionId?, saveScreenshotsToFile?, stripInlineImage? }
 */
export async function callHostControl(action, params = {}, options = {}) {
  const env = options.env || process.env;
  const sessionId = typeof options.sessionId === "string" && options.sessionId.trim()
    ? options.sessionId.trim()
    : String(env.SOLBRAID_SESSION_ID || "").trim();
  const nestedAction = action === "jobStart" ? String(params?.action || "").trim() : "";
  if (env.SOLBRAID_REMOTE_SESSION === "1" && (LOCAL_ONLY_ACTIONS.has(action) || (nestedAction && LOCAL_ONLY_ACTIONS.has(nestedAction)))) {
    return {ok: false, error: `远端会话已启用 localOnly 隔离，禁止调用仅限本机动作：${nestedAction || action}`};
  }
  const resolved = resolveHostControlConfig(env);
  const socketPath = options.socketPath || resolved.socketPath;
  const token = options.token || resolved.token;
  if (!token) {
    return {ok: false, error: "Solbraid 宿主控制通道令牌未就绪，请确认 agent-hub 正在运行"};
  }
  const hasExplicitTimeout = typeof options.timeoutMs === "number" && Number.isFinite(options.timeoutMs) && options.timeoutMs >= 0;
  const timeoutMs = hasExplicitTimeout
    ? options.timeoutMs
    : (Object.hasOwn(ACTION_TIMEOUT_MS, action) ? ACTION_TIMEOUT_MS[action] : 60_000);
  const tabAction = action === "browserTabs" ? String(params?.action || "list").trim().toLowerCase() : "";
  // Only the "list" tab subaction is idempotent; new/select/close must never be retried.
  const canRetryRead = IDEMPOTENT_READ_ACTIONS.has(action) && (action !== "browserTabs" || tabAction === "list");

  let reply = await sendControlFrameOnce({socketPath, token, action, params, sessionId, timeoutMs, signal: options.signal});
  if (!reply?.ok && reply?.retryable && !reply?.aborted && canRetryRead) {
    await new Promise(r => setTimeout(r, 150));
    reply = await sendControlFrameOnce({socketPath, token, action, params, sessionId, timeoutMs, signal: options.signal});
  }
  if (reply?.ok && reply.data && typeof reply.data === "object" && typeof reply.data._mcpImageBase64 === "string" && reply.data._mcpImageBase64.length > 0) {
    const shouldSave = options.saveScreenshotsToFile !== false;
    if (shouldSave) {
      try {
        const saved = saveScreenshotArtifact(reply.data._mcpImageBase64, {
          mimeType: reply.data._mcpMimeType || "image/jpeg",
          prefix: action === "pcScreenshot" ? "pc" : action === "browserScreenshot" ? "browser" : "mobile",
          home: resolved.home,
        });
        if (saved) {
          reply = {
            ...reply,
            data: {
              ...reply.data,
              imagePath: saved.imagePath,
              imageBytes: saved.bytes,
              imageMimeType: saved.mimeType,
            },
          };
        }
      } catch {}
    }
    if (options.stripInlineImage === true) {
      const {_mcpImageBase64, _mcpMimeType, ...rest} = reply.data;
      reply = {...reply, data: rest};
    }
  }
  return reply;
}
