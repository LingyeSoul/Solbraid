import fs from "node:fs/promises";
import {mkdirSync, watch as watchFileSync} from "node:fs";
import net from "node:net";
import path from "node:path";
import {createHash, randomBytes, randomUUID} from "node:crypto";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {createInterface} from "node:readline";
import {resolveSafeHomePath} from "./safe-file-io.mjs";
import {normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus} from "./plan-progress.mjs";
import {agyModelOptions} from "./agent-model-options.mjs";
import {agyFailureMessage, agyToolDetails, derivedToolDiffBlocks, toolInputObject, toolOutputText} from "./tool-details.mjs";
import {
  unifiedGatewayModelSpecs,
  openCodeLegacyModelEntry,
  openCodeNativeModelEntry,
  piModelEntry,
  ompModelLines,
} from "./unified-gateway-models.mjs";
import {createAgentConfigStore, listAgyGrants, revokeAgyGrant} from "./agent-config.mjs";
import {
  AcpDriver,
  AcpStreamStallError,
  computeStallTimeoutMs,
  normalizeAcpMetaToolName,
  isAcpMetaToolName,
  isAgyModelCatalogError,
  isHttp2OrStreamEofError,
  isSocketPermissionOrNetworkBlocked,
  isSoftNetworkReply,
  isSoftAgentErrorReply,
  stripSoftErrorPrefix,
  extractHttpStatusFromSoftError,
  splitTrailingSoftAgentError,
  isRetryableAcpError,
  formatAcpNetworkReason,
  parseAgyInternalRetryLine,
  extractStepUpdateDelta,
  deduplicateTimelineThoughts,
  DEFAULT_NETWORK_MAX_RETRIES,
  computeRetryDelayMs,
  filterDuplicateAcpMcpServers,
  buildAcpEmbeddedContextBlocks,
  computeUnifiedDiff,
  buildPerStepUsageRecords,
  captureFileCheckpoint,
  listFileCheckpoints,
  revertFileCheckpoint,
} from "./acp-driver.mjs";
import {CliBridgeDriver} from "./cli-bridge-driver.mjs";
import {PiRpcDriver} from "./pi-rpc-driver.mjs";
import {rewriteSkillCommandInvocation} from "./skill-commands.mjs";
import {createDevToolsHub} from "./dev-tools-hub.mjs";
import {createDebugHub} from "./debug-hub.mjs";
import * as profileMgr from "./profile-manager.mjs";
import * as distroOps from "./distro-ops.mjs";
import * as ociPull from "./oci-pull.mjs";
import {applyClaudeProviderEnv, createCliUpdater, resolveCliInstallation, cliComponents, cliPathDirectories} from "./cli-components.mjs";
import * as extSync from "./extension-sync.mjs";
import {patchToolOrchestration, readToolOrchestration, piCodemodeEnabled, setPiCodemodeEnabled} from "./tool-orchestration-settings.mjs";
import * as extMarket from "./extension-market.mjs";
import * as worktreeMgr from "./worktree-manager.mjs";
import * as envSsh from "./env-ssh-hub.mjs";
import {createComputerUseHub} from "./computer-use-hub.mjs";
import * as toolchainHub from "./toolchain-hub.mjs";
import * as projectDeps from "./project-deps-hub.mjs";
import * as usageLedger from "./usage-ledger.mjs";
import {historyWindow, historyResponse, readHistoryChunk} from "./session-history.mjs";
import {persistSessionImages, promptWithSessionImages, profileSessionDirectory} from "./session-images.mjs";
import {PluginKernel, startPluginControlServer} from "./plugin-kernel.mjs";
import {LOCAL_ONLY_ACTIONS, saveScreenshotArtifact} from "./solbraid-ctl-client.mjs";
import {registerBuiltinHostPlugins} from "./plugin-builtins.mjs";
import {normalizeDownloadNetwork, saveDownloadNetwork, downloadEnvironment, githubDownloadUrl, redactNetworkText} from "./download-network.mjs";
import {
  readAntigravitySessionTelemetry,
  readCodexSessionTelemetry,
  readClaudeSessionTelemetry,
  readOmpSessionContextUsage,
  readOpenCodeSessionContextUsage,
  reconcileSessionTelemetryToLedger,
} from "./session-telemetry.mjs";
import {
  RemoteEndpointStore,
  assertExecutableRemoteEndpoint,
  NativeRemoteControlDaemonManager,
  testRemoteEndpoint,
  probeAntigravityRemoteSsh,
  buildAntigravityRemoteSpawnSpec,
} from "./native-remote-bridges.mjs";
import {
  discoverDesktopTargets,
  parseRemoteQrPayload,
} from "./remote-desktop-discovery.mjs";
import {
  searchAllEnginesHistory,
  buildSessionLink,
  buildShortSessionLink,
  extractSessionLinks,
  listCrossEngineSessions,
  readCrossEngineSession,
  listAntigravitySubagents,
  resolveAntigravitySubagentByHint,
  readAntigravityNativeTranscript,
} from "./history-search.mjs";
import {
  listOpenCodeSubagents,
  readOpenCodeSubagentTranscript,
  listOmpSubagents,
  readOmpSubagentTranscript,
  resolveNativeSubagentDescriptor,
} from "./subagent-history.mjs";
import {reviewToolAction} from "./ai-reviewer.mjs";
import {stripLocalOnlyToolsForRemote} from "./security-policy.mjs";
import {
  AccountPoolStore,
  inspectLiveAgentCredential,
  isQuotaSnapshotValidForAccount,
  fetchAntigravityLiveQuota,
  fetchAntigravityLiveQuotaAsync,
  fetchAntigravitySubscriptionTier,
  normalizeAccountTier,
  normalizeRateLimitWindow,
} from "./account-pool.mjs";
import {
  AgyHiddenModelRouter,
  AGY_HIDDEN_OFFICIAL_MODELS,
  AGY_HIDDEN_PLUGIN_ID,
} from "./agy-hidden-router.mjs";

const execFileAsync = promisify(execFile);
const HOME = process.env.HOME || "/home/agent";
const agentConfigStore = createAgentConfigStore(HOME);
const debugHub = createDebugHub({home: HOME});
const computerUseHub = createComputerUseHub({
  home: HOME,
  onNotify: (method, params) => notify(method, params),
  onApproveHighRisk: req => askClient("computerUse/approveHighRisk", req),
});
const SESSIONS_ROOT = path.join(HOME, ".galiais", "agent-sessions");
const DOWNLOADABLE_AGENT_IDS = new Set(["opencode2", "pi", "omp"]);
const NPM_PREFIX = path.join(HOME, ".galiais", "npm-global");
const NPM_CACHE = path.join(HOME, ".galiais", "npm-cache");
const EXTRA_BINS = [
  path.dirname(process.execPath),
  path.join(HOME, ".local", "bin"),
  path.join(NPM_PREFIX, "bin"),
  "/opt/galiais-codex/usr/lib/chatgpt/resources",
  "/usr/local/bin",
  "/usr/bin",
  "/bin",
];
// 给 Antigravity 内置 prompt_cache_keep_alive 留足空闲窗口，避免 10 分钟过早休眠强杀导致服务端缓存冷重建
const IDLE_HIBERNATE_MS = 30 * 60 * 1000;
const MAXIMUM_FRAME = 8 * 1024 * 1024 - 1024;
const SESSION_MUTATIONS = new Set(["sessions/prompt", "sessions/revertBefore", "sessions/delete", "sessions/rename", "sessions/setModel", "sessions/setMode", "sessions/setBypass", "sessions/setConfigOption", "sessions/setProvider"]);
const NPM_PACKAGE = /^(?:@[a-z0-9][a-z0-9._-]*\/)?[a-z0-9][a-z0-9._-]*(?:@[a-zA-Z0-9._~^+*-]+)?$/;

// npm uninstall matches a pinned spec against installed versions and silently
// reports "up to date" when it does not match, leaving the package and its
// binaries behind. Uninstall must always target the bare package name.
function npmPackageName(spec) {
  const raw = String(spec || "").trim();
  const at = raw.indexOf("@", raw.startsWith("@") ? 1 : 0);
  return at > 0 ? raw.slice(0, at) : raw;
}

if (typeof process.getuid === "function" && process.getuid() === 0) throw new Error("Agent Hub must not run as root");

let initialized = false;
let closing = false;
let gatewayConfig = {port: 0, token: ""};
let networkConfig = normalizeDownloadNetwork();
async function resolveAntigravityWithFallback() {
  const inst = await resolveCliInstallation("antigravity");
  if (!inst.binary) {
    return {id: "antigravity", version: cliComponents.engines.antigravity, installed: false,
      release: null, binary: "agy", warning: null};
  }
  try {
    await execFileAsync(inst.binary, ["--version"], {timeout: 15_000, maxBuffer: 65_536});
    return inst;
  } catch (err) {
    return {...inst, warning: `Antigravity CLI 自检失败：${err?.message || err}`};
  }
}

let antigravityInstallation = await resolveAntigravityWithFallback();
let CLI_DIRECTORIES = await cliPathDirectories();

async function hotReloadAntigravityCli() {
  antigravityInstallation = await resolveAntigravityWithFallback();
  CLI_DIRECTORIES = await cliPathDirectories();
  for (const [mid, m] of manifests.entries()) {
    if (!isAgyEngine(m)) continue;
    manifests.set(mid, {
      ...m,
      preinstalled: Boolean(antigravityInstallation.installed),
      install: {...m.install, binaryPath: antigravityInstallation.binary},
      launch: {
        ...m.launch,
        command: antigravityInstallation.binary,
        authLoginCommand: "'" + antigravityInstallation.binary.replace(/'/g, "'\\''") + "' acp --login",
      },
    });
  }
  // 回收所有空闲的 Antigravity 驱动进程，使新版本无需重启整个运行环境即刻生效
  for (const [key, drv] of [...drivers.entries()]) {
    if (!isAgyEngine(drv.agentId)) continue;
    const busy = drv.activeProcs ? drv.activeProcs.size > 0 : (drv.pending && drv.pending.size > 0);
    if (!busy && !busySessions.has(key) && !activeTurns.has(key)) stopSessionDriver(key);
  }
  return await cliUpdater.markApplied("antigravity");
}
const cliUpdater = createCliUpdater({notify, getNetwork: () => networkConfig, baseEnv: () => baseEnv(null, null)});
let userGlobalEnv = {};
let userGlobalEnvError = null;
envSsh.setSshNotifier(notify);
const initialUserEnvReady = envSsh.loadEffectiveUserEnv().then(
  env => { userGlobalEnv = env; },
  error => { userGlobalEnvError = error; },
);
const manifests = new Map();       // agentId -> manifest JSON
let nextDriverGeneration = 0;
const drivers = new Map();         // 会话标识 -> 独立驱动，避免切换服务商或目录中断其他会话
const sessions = new Map();        // `${agentId}:${sessionId}` -> session state
const busySessions = new Map();
const preparingPrompts = new Map();
const activeTurns = new Map();
const pluginDriverAborts = new Map(); // `${agentId}:${sessionId}` -> AbortController
let packageOperation = null;
const installationFailures = new Map();
const installationStates = new Map();
const authProcs = new Map();       // agentId -> {child, shimDir}
const sessionApiKeys = new Map();  // `${agentId}:${sessionId}` -> ephemeral API key (memory only)
const pendingClientReqs = new Map(); // reqId -> {resolve, reject}
let reverseSeq = 0;

function output(packet) {
  if (closing) return;
  const frame = JSON.stringify(packet) + "\n";
  if (Buffer.byteLength(frame) > MAXIMUM_FRAME || process.stdout.writableLength + Buffer.byteLength(frame) > 16 * 1024 * 1024) {
    throw new Error("Agent Hub transport output limit exceeded");
  }
  process.stdout.write(frame);
}

function notify(method, params) {
  output({method, params});
}

function defaultClientTimeoutMs(method) {
  const m = String(method || "");
  if (m === "toolchains/aptExec" || m === "selfBuild/installApk") return 10 * 60 * 1000;
  // 跨 Agent 委派子任务不设固定墙钟上限（0），生命周期由子任务完成、父会话取消/删除或连接关闭自然控制。
  if (m === "agent/delegate" || m.includes("delegate")) return 0;
  if (m.includes("permission") || m.includes("approve") || m.includes("elicitation") || m.includes("dialog")) {
    return 15 * 60 * 1000;
  }
  return 90 * 1000;
}

const BROWSER_USE_TIMEOUTS = Object.freeze({
  status: 20_000,
  open: 90_000,
  snapshot: 45_000,
  read: 45_000,
  click: 180_000,
  type: 180_000,
  scroll: 45_000,
  wait: 90_000,
  back: 60_000,
  forward: 60_000,
  reload: 60_000,
  tabs: 90_000,
  dialog: 30_000,
  screenshot: 60_000,
  logs: 20_000,
  askUser: 0,
  close: 30_000,
  clearData: 60_000,
});

function browserUseTimeoutMs(action) {
  const timeoutMs = BROWSER_USE_TIMEOUTS[String(action || "")];
  return typeof timeoutMs === "number" ? timeoutMs : 90_000;
}

function askClient(method, params, timeoutMs = defaultClientTimeoutMs(method)) {
  if (pendingClientReqs.size >= 64) throw new Error("待处理审批过多，请先处理已有请求");
  const id = `hub-${++reverseSeq}`;
  return new Promise((resolve, reject) => {
    const finish = (error, result) => {
      if (!pendingClientReqs.delete(id)) return;
      if (timer) clearTimeout(timer);
      try { notify("galiais/requestResolved", {id}); } catch (transportError) { error ??= transportError; }
      if (error) reject(error); else resolve(result);
    };
    const timer = Number(timeoutMs) > 0
      ? setTimeout(() => finish(new Error(`宿主请求等待超时 (${method})`)), Number(timeoutMs))
      : null;
    pendingClientReqs.set(id, {resolve: result => finish(null, result), reject: error => finish(error), params});
    try { output({id, method, params}); } catch (error) { finish(error); }
  });
}

function expandHome(raw) {
  if (typeof raw !== "string") return "";
  return raw.replaceAll("$HOME", HOME).replace(/^~(?=\/|$)/, HOME);
}

let networkConfigTail = Promise.resolve();

function updateNetworkConfig(raw) {
  const pending = networkConfigTail.then(async () => {
    const next = await saveDownloadNetwork(raw);
    networkConfig = next;
    return next;
  });
  networkConfigTail = pending.catch(() => {});
  return pending;
}

async function prepareInstallCurlHome(config) {
  if (!config.proxyUrl && config.proxyMode !== "none" && !config.preferIpv4) return null;
  await fs.mkdir(path.join(HOME, ".galiais"), {recursive: true});
  const curlHome = await fs.mkdtemp(path.join(HOME, ".galiais", "install-curl-"));
  try {
    const lines = [];
    const originalConfig = path.join(process.env.CURL_HOME || HOME, ".curlrc");
    try {
      if ((await fs.stat(originalConfig)).isFile()) lines.push(`config = ${JSON.stringify(originalConfig)}`);
    } catch (error) { if (error.code !== "ENOENT") throw error; }
    if (config.preferIpv4) lines.push("ipv4");
    if (config.proxyUrl || config.proxyMode === "none") lines.push(`proxy = ${JSON.stringify(config.proxyUrl)}`);
    await fs.writeFile(path.join(curlHome, ".curlrc"), lines.join("\n") + "\n", {mode: 0o600});
    return curlHome;
  } catch (error) {
    await fs.rm(curlHome, {recursive: true, force: true});
    throw error;
  }
}

function isAgyCloneId(id) {
  return typeof id === "string" && id !== "antigravity" && /^ag_[a-z0-9_-]+$/i.test(id);
}

function isPiCloneId(id) {
  return typeof id === "string" && id !== "pi" && /^pi_[a-z0-9_-]+$/i.test(id);
}

function isPiEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "pi"
      || isPiCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "pi"
      || manifests.get(idOrManifest)?.protocol === "pi-rpc";
  }
  return idOrManifest.id === "pi"
    || idOrManifest.baseEngineId === "pi"
    || idOrManifest.protocol === "pi-rpc"
    || isPiCloneId(idOrManifest.id);
}

function isAgyEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "antigravity"
      || isAgyCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "antigravity";
  }
  return idOrManifest.id === "antigravity"
    || idOrManifest.baseEngineId === "antigravity"
    || isAgyCloneId(idOrManifest.id);
}

function sessionsDirForAgent(agentId) {
  if (agentId === "antigravity" || isAgyCloneId(agentId) || isPiCloneId(agentId) || manifests.get(agentId)?.profileId) {
    return profileSessionDirectory(profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}));
  }
  return path.join(SESSIONS_ROOT, agentId);
}

function homeForAgent(agentId) {
  if (agentId && (isAgyCloneId(agentId) || isPiCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).home;
  }
  return HOME;
}

function piAgentDirForAgent(agentId) {
  if (agentId && (isPiCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).piAgentDir;
  }
  return path.join(HOME, ".pi", "agent");
}

function geminiDirForAgent(agentId) {
  if (agentId && (isAgyCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).geminiDir;
  }
  return path.join(HOME, ".gemini");
}

function baseEnv(manifest, providerInfo, config = networkConfig, userEnv = userGlobalEnv, extraApiKey = null, sessionId = null) {
  const safeUserEnv = (userEnv && typeof userEnv === "object") ? userEnv : {};
  const userPathParts = typeof safeUserEnv.PATH === "string" ? safeUserEnv.PATH.split(":") : [];
  const pathList = [...userPathParts, ...CLI_DIRECTORIES, ...EXTRA_BINS, ...(process.env.PATH || "").split(":")].filter(Boolean);
  const env = {
    ...process.env,
    ...safeUserEnv,
    ...downloadEnvironment(config, {...process.env, ...safeUserEnv}),
    HOME,
    PATH: [...new Set(pathList)].join(":"),
    NPM_CONFIG_PREFIX: NPM_PREFIX,
    NO_COLOR: "1",
    TERM: "dumb",
  };
  if (manifest?.launch?.env && typeof manifest.launch.env === "object") {
    for (const [k, v] of Object.entries(manifest.launch.env)) {
      if (typeof k === "string" && typeof v === "string") env[k] = expandHome(v);
    }
  }
  const isClone = Boolean(manifest?.id && (isAgyCloneId(manifest.id) || isPiCloneId(manifest.id) || manifest?.profileId));
  if (isClone) {
    const pEnv = profileMgr.buildProfileEnv(
      manifest.baseEngineId || (isPiCloneId(manifest.id) ? "pi" : "antigravity"),
      manifest.id,
      manifest?.profileExtraEnv || {},
      {baseHome: HOME},
    );
    Object.assign(env, pEnv);
  }
  const agyFamily = isAgyEngine(manifest);
  // 将 GALIAIS 本地多协议回环网关注入到支持环境变量的第三方 CLI（API Key 不落盘）
  const bridge = manifest?.providerBridge;
  if (providerInfo?.id && agyFamily && (!gatewayConfig.port || !gatewayConfig.token || !bridge?.envMapping)) {
    throw new Error("Antigravity 本地服务商网关未就绪");
  }
  if (providerInfo && providerInfo.id && gatewayConfig.port > 0 && gatewayConfig.token && bridge?.envMapping) {
    // 自定义网关服务商隔离宿主机云认证/OAuth 变量，防止抢占本地回环网关令牌
    delete env.GOOGLE_APPLICATION_CREDENTIALS;
    delete env.GOOGLE_CLOUD_PROJECT;
    delete env.GOOGLE_CLOUD_LOCATION;
    delete env.GOOGLE_GENAI_USE_VERTEXAI;
    delete env.CLAUDE_CODE_OAUTH_TOKEN;
    delete env.ANTHROPIC_AUTH_TOKEN;
    const route = bridge.gatewayRoute || "openai-chat";
    const sidSeg = sessionId ? `/sid/${encodeURIComponent(String(sessionId).slice(0, 80))}` : "";
    const imageScope = isClone ? "/profile/" + encodeURIComponent(manifest.id) : "";
    const baseUrl = route === "anthropic"
      ? `http://127.0.0.1:${gatewayConfig.port}/anthropic/${providerInfo.id}${sidSeg}`
      : route === "gemini"
        ? `http://127.0.0.1:${gatewayConfig.port}/gemini/${providerInfo.id}${sidSeg}${imageScope}`
        : `http://127.0.0.1:${gatewayConfig.port}/openai-chat/${providerInfo.id}${sidSeg}`;
    const map = bridge.envMapping;
    if (map.baseUrl) env[map.baseUrl] = baseUrl;
    if (map.apiKey) env[map.apiKey] = gatewayConfig.token;
    if (map.model && providerInfo.model) env[map.model] = providerInfo.model;
    if (agyFamily) {
      const geminiUrl = `http://127.0.0.1:${gatewayConfig.port}/gemini/${providerInfo.id}${sidSeg}${imageScope}`;
      env.AGY_LLM_GATEWAY_URL = baseUrl;
      env.AGY_LLM_GATEWAY_API_KEY = gatewayConfig.token;
      if (providerInfo.model) env.AGY_LLM_GATEWAY_MODELS = providerInfo.model;
      env.GOOGLE_GEMINI_BASE_URL = geminiUrl;
      env.GEMINI_API_BASE_URL = geminiUrl;
      // 经逆向 agy 1.5.16 实证：同时设置 GOOGLE_API_KEY 与 GEMINI_API_KEY 会触发冲突警告并优先取 GOOGLE_API_KEY
      env.GEMINI_API_KEY = gatewayConfig.token;
      delete env.GOOGLE_API_KEY;
    }
  } else if (agyFamily && typeof extraApiKey === "string" && extraApiKey.trim()) {
    env.GEMINI_API_KEY = extraApiKey.trim();
    delete env.GOOGLE_API_KEY;
  }
  const sessionIdText = sessionId ? String(sessionId).trim() : "";
  if (sessionIdText) env.SOLBRAID_SESSION_ID = sessionIdText;
  return env;
}

async function resolveBinary(manifest) {
  const candidates = [];
  if (manifest?.install?.binaryPath) candidates.push(expandHome(manifest.install.binaryPath));
  if (manifest?.launch?.command) candidates.push(expandHome(manifest.launch.command));
  const env = baseEnv(manifest, null);
  for (const cand of candidates) {
    if (!cand) continue;
    if (path.isAbsolute(cand)) {
      try {
        const st = await fs.stat(cand);
        if (st.isFile() && (st.mode & 0o111)) return cand;
      } catch (error) { if (!["ENOENT", "ENOTDIR"].includes(error.code)) throw error; }
    } else {
      for (const dir of env.PATH.split(":")) {
        if (!dir) continue;
        const full = path.join(dir, cand);
        try {
          const st = await fs.stat(full);
          if (st.isFile() && (st.mode & 0o111)) return full;
        } catch (error) { if (!["ENOENT", "ENOTDIR"].includes(error.code)) throw error; }
      }
    }
  }
  return null;
}

async function probeAgent(manifest) {
  const id = manifest.id;
  const bin = await resolveBinary(manifest);
  const running = [...drivers.values()].some(drv => drv.agentId === id && !drv.closed && (drv.child || drv.activeProcs?.size > 0));
  let activeSessions = 0;
  for (const s of sessions.values()) if (s.agentId === id) activeSessions++;
  if (!bin) {
    return {id, installed: false, version: null, binaryPath: null, running, activeSessions, error:null, ...installationStatus(id)};
  }
  let version = null;
  let error = null;
  const verArgs = Array.isArray(manifest?.install?.versionArgs) ? manifest.install.versionArgs.map(String) : ["--version"];
  try {
    const {stdout, stderr} = await execFileAsync(bin, verArgs, {timeout: 15000, maxBuffer:65536, env: baseEnv(manifest, null)});
    const raw = (stdout || stderr || "").trim().split(/\r?\n/)[0] || "";
    if (!raw) throw new Error("版本命令没有返回输出");
    version = cleanInstallOutput(raw).slice(0, 80);
  } catch (failure) {
    error = "启动检查失败：" + cleanInstallOutput(failure.stderr || failure.message).trim().slice(-800);
  }
  return {id, installed: true, version, binaryPath: bin, running, activeSessions, error, ...installationStatus(id)};
}

function installationStatus(id) {
  const active = packageOperation?.agentId === id;
  const installation = active && packageOperation.method === "agents/uninstall" ? null : installationStates.get(id) || null;
  return {installing:active && !["completed", "failed", "cancelled"].includes(installation?.phase),
    installError:installationFailures.get(id) || null, installation};
}

function updateInstallProgress(id, phase, step) {
  const operationId = packageOperation?.operationId;
  if (!operationId || packageOperation.agentId !== id) throw new Error("安装任务已结束");
  const installation = {operationId, phase, step};
  installationStates.set(id, installation);
  notify("agents/installProgress", {agentId:id, installation, error:installationFailures.get(id) || null});
}

const SAFE_AGENT_ID_RE = /^[a-z0-9][a-z0-9._-]{0,47}$/;

function validateAgentId(agentId) {
  if (typeof agentId !== "string" || !SAFE_AGENT_ID_RE.test(agentId) || agentId.includes("..")) {
    throw new Error("Agent 标识无效");
  }
  return agentId;
}

function sessionFile(agentId, sessionId) {
  validateAgentId(agentId);
  if (typeof sessionId !== "string" || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(sessionId)) {
    throw new Error("会话标识无效");
  }
  const baseDir = sessionsDirForAgent(agentId);
  const resolved = path.resolve(baseDir, `${sessionId}.json`);
  const rootPrefix = path.resolve(baseDir) + path.sep;
  if (!resolved.startsWith(rootPrefix)) throw new Error("会话路径越界");
  return resolved;
}

const MAX_CACHED_SESSIONS = 12;

function touchSessionCache(key, record) {
  if (sessions.has(key)) sessions.delete(key);
  sessions.set(key, record);
  if (sessions.size <= MAX_CACHED_SESSIONS) return;
  for (const candidateKey of [...sessions.keys()]) {
    if (sessions.size <= MAX_CACHED_SESSIONS) break;
    if (candidateKey === key || activeTurns.has(candidateKey) || drivers.has(candidateKey)) continue;
    sessions.delete(candidateKey);
  }
}

function compactRecordDiffsInPlace(record) {
  if (!record || !Array.isArray(record.messages)) return;
  for (const msg of record.messages) {
    if (msg?.role !== "tool" || !Array.isArray(msg.diffs) || !msg.diffs.length) continue;
    msg.diffs = msg.diffs.map(d => {
      if (!d || typeof d !== "object") return d;
      if (typeof d.diff === "string" && d.diff.length > 0 && d.oldText === undefined && d.newText === undefined) return d;
      const diffText = typeof d.diff === "string" && d.diff.length > 0
        ? d.diff.slice(0, 48_000)
        : computeUnifiedDiff(d.path || "file", d.oldText || "", d.newText || "");
      return {
        path: String(d.path || ""),
        kind: String(d.kind || "update"),
        diff: diffText,
      };
    });
  }
}

async function pruneAgyLogs(logDir, keepLatest = 20) {
  try {
    const names = await fs.readdir(logDir);
    const candidates = names.filter(n => n.endsWith(".log") && /^(?:solbraid-acp-|acp-server-|acp-login-|cli-)/.test(n));
    if (candidates.length <= keepLatest) return;
    const activeFiles = new Set([...drivers.values()].map(d => d?._agyLogFile).filter(Boolean));
    const stats = await Promise.all(candidates.map(async name => {
      const full = path.join(logDir, name);
      const st = await fs.stat(full).catch(() => null);
      return st ? {full, mtimeMs: st.mtimeMs} : null;
    }));
    const sorted = stats.filter(Boolean).sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (const item of sorted.slice(keepLatest)) {
      if (activeFiles.has(item.full)) continue;
      await fs.rm(item.full, {force: true}).catch(() => {});
    }
  } catch {}
}

const deletedSessions = new Set();

function markSessionDeleted(key) {
  deletedSessions.add(key);
  if (deletedSessions.size > 256) {
    const oldest = deletedSessions.values().next().value;
    if (oldest !== undefined) deletedSessions.delete(oldest);
  }
}

const sessionWrites = new Map();

async function saveSession(record) {
  const key = `${record.agentId}:${record.id}`;
  const previous = sessionWrites.get(key);
  const write = (previous ? previous.catch(() => {}) : Promise.resolve()).then(() => writeSession(record));
  sessionWrites.set(key, write);
  try { await write; }
  finally { if (sessionWrites.get(key) === write) sessionWrites.delete(key); }
}

async function writeSession(record) {
  const key = `${record.agentId}:${record.id}`;
  if (deletedSessions.has(key)) return;
  compactRecordDiffsInPlace(record);
  const dir = sessionsDirForAgent(record.agentId);
  await fs.mkdir(dir, {recursive: true});
  const target = sessionFile(record.agentId, record.id);
  const tmp = target + "." + randomUUID() + ".part";
  try {
    await fs.writeFile(tmp, JSON.stringify(record), {encoding: "utf8", mode: 0o600});
    if (deletedSessions.has(key)) return;
    await fs.rename(tmp, target);
  } finally { await fs.rm(tmp, {force: true}); }
  if (!deletedSessions.has(key)) touchSessionCache(key, record);
}

async function listStoredSessions(agentId, reportUnreadable) {
  const dir = sessionsDirForAgent(agentId);
  let names;
  try { names = await fs.readdir(dir); }
  catch (error) { if (error.code === "ENOENT") return []; throw error; }
  const result = [];
  for (const name of names) {
    if (!name.endsWith(".json")) continue;
    const id = name.slice(0, -5);
    try {
      const file = sessionFile(agentId, id);
      const stat = await fs.stat(file, {bigint: true});
      const stamp = `${stat.ino}:${stat.size}:${stat.mtimeNs}`;
      const indexDir = path.join(dir, ".summaries");
      const indexFile = path.join(indexDir, name);
      let cached;
      try { cached = JSON.parse(await fs.readFile(indexFile, "utf8")); }
      catch (error) {
        if (error.code !== "ENOENT" && !(error instanceof SyntaxError)) console.error("读取会话摘要索引失败", error.code);
      }
      if (cached?.v === 2 && cached?.stamp === stamp && cached.record?.id === id && cached.record.agentId === agentId && typeof cached.record.allowDelegation === "boolean") {
        result.push(cached.record);
        continue;
      }
      const data = JSON.parse(await fs.readFile(file, "utf8"));
      if (data?.id !== id || data.agentId !== agentId || !Array.isArray(data.messages)) throw new Error("会话记录无效");
      const summary = {
        id, agentId, title: sessionTitle(data), preview: data.preview,
        remoteSessionId: data.remoteSessionId, archived: data.archived, cwd: data.cwd,
        updatedAt: data.updatedAt, driverName: data.driverName, model: data.model, mode: data.mode, providerId: data.providerId,
        allowDelegation: data.allowDelegation !== false,
        parentSessionId: data.parentSessionId || null,
        parentKind: data.parentKind || null,
      };
      result.push(summary);
      const tmp = indexFile + "." + randomUUID() + ".part";
      try {
        await fs.mkdir(indexDir, {recursive:true, mode:0o700});
        await fs.writeFile(tmp, JSON.stringify({v: 2, stamp, record:summary}), {mode:0o600});
        await fs.rename(tmp, indexFile);
      } catch (error) { console.error("写入会话摘要索引失败", error.code); }
      finally { await fs.rm(tmp, {force:true}).catch(error => console.error("清理摘要暂存文件失败", error.code)); }
    } catch (error) {
      if (error.code === "ENOENT") continue;
      if (reportUnreadable) { reportUnreadable(); continue; }
      throw new Error(`无法读取会话 ${id}，请检查会话文件`, {cause:error});
    }
  }
  return result.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
}

async function loadStoredSession(agentId, sessionId) {
  const file = sessionFile(agentId, sessionId);
  const key = `${agentId}:${sessionId}`;
  if (sessions.has(key)) {
    const cached = sessions.get(key);
    touchSessionCache(key, cached);
    return cached;
  }
  try {
    const data = JSON.parse(await fs.readFile(file, "utf8"));
    if (data?.agentId !== agentId || data?.id !== sessionId || !Array.isArray(data.messages)) throw new Error("会话记录无效，未覆盖原文件");
    touchSessionCache(key, data);
    return data;
  } catch (error) {
    if (error.code === "ENOENT") return null;
    throw error;
  }
}

function cleanInstallOutput(value) {
  return redactNetworkText(value);
}

const INTERNAL_BRIDGE_TITLE_RE = /^\[以下为此会话此前的对话上下文/;

function sanitizeSessionTitle(raw) {
  if (typeof raw !== "string") return "";
  let clean = raw.trim();
  if (!clean || INTERNAL_BRIDGE_TITLE_RE.test(clean)) return "";
  // 修复原生 agy acp session/list 按 60 字节截断中文产生 UTF-8 替换符 U+FFFD 的乱码尾巴
  clean = clean.replace(/\uFFFD+(\.{3}|…)?$/, (_, dots) => (dots ? "…" : "")).replace(/\uFFFD+/g, "").trim();
  if (!clean || INTERNAL_BRIDGE_TITLE_RE.test(clean)) return "";
  return clean.slice(0, 120);
}

function sessionTitle(record) {
  return sanitizeSessionTitle(record.title)
    || sanitizeSessionTitle(record.nativeTitle)
    || sanitizeSessionTitle(record.firstPromptPreview)
    || "新会话";
}

function nativeTitleOf(item) {
  for (const value of [item?.title, item?.name]) {
    const clean = sanitizeSessionTitle(value);
    if (clean) return clean;
  }
  return null;
}

async function* nativeSessions(driver, cwd) {
  const seen = new Set();
  let cursor = null;
  do {
    const page = await driver.listSessions(cwd, cursor);
    yield* (Array.isArray(page?.sessions) ? page.sessions : Array.isArray(page?.data) ? page.data : []);
    cursor = page?.nextCursor;
    if (cursor && seen.has(cursor)) throw new Error("原生会话列表返回重复分页标识");
    seen.add(cursor);
  } while (cursor);
}

async function adoptNativeTitle(agentId, localId, remoteId, name) {
  const cleanName = sanitizeSessionTitle(name);
  if (!cleanName) return;
  const record = await loadStoredSession(agentId, localId);
  if (!record || record.remoteSessionId !== remoteId || sanitizeSessionTitle(record.title) || record.nativeTitle === cleanName) return;
  record.nativeTitle = cleanName;
  await saveSession(record);
  if (!deletedSessions.has(`${agentId}:${localId}`))
    notify("agent/event", {agentId, sessionId: localId, kind: "session-title", title: sessionTitle(record)});
}

const pendingTitleReads = new Set();

function refreshNativeTitle(record, manifest) {
  const {id, agentId, remoteSessionId, cwd} = record;
  if (!isAgyEngine(agentId) || !manifest || !remoteSessionId || record.title || record.nativeTitle || pendingTitleReads.has(id)) return;
  pendingTitleReads.add(id);
  const lookupId = `__title_${id}`;
  void (async () => {
    const active = drivers.get(`${agentId}:${id}`);
    const driver = active?.listSessions && !active.closed ? active : await getDriver(manifest, cwd, null, lookupId);
    for await (const item of nativeSessions(driver, cwd)) {
      if ((item?.sessionId || item?.id) === remoteSessionId) {
        await adoptNativeTitle(agentId, id, remoteSessionId, nativeTitleOf(item));
        break;
      }
    }
  })().catch(error => console.error("读取 Antigravity 会话标题失败", error.code || error.name))
    .finally(() => { pendingTitleReads.delete(id); stopSessionDriver(`${agentId}:${lookupId}`); });
}

class InstallCancelledError extends Error {
  constructor() { super("已取消安装"); }
}

function checkInstallActive(operation) {
  if (!operation || operation !== packageOperation || closing || operation.cancelled) throw new InstallCancelledError();
}

function signalInstaller(child, signal) {
  if (!child?.pid) return;
  try {
    if (process.platform === "win32") child.kill(signal);
    else process.kill(-child.pid, signal);
  } catch (error) { if (error.code !== "ESRCH") throw error; }
}

async function runInstallCommand(manifest, command, args, extraEnv = {}, config = networkConfig) {
  const operation = packageOperation;
  checkInstallActive(operation);
  const remaining = operation.deadline - Date.now();
  if (remaining <= 0) throw new Error("安装超时，请检查网络后重试");
  const child = spawn(command, args, {cwd:HOME, env:{...baseEnv(manifest, null, config), ...extraEnv},
    detached:process.platform !== "win32", stdio:["ignore", "pipe", "pipe"]});
  operation.child = child;
  let stderr = "", stdout = "", timedOut = false, spawnError = null, forcedStop;
  const readers = [child.stdout, child.stderr].map((stream, index) => {
    const reader = createInterface({input:stream, crlfDelay:Infinity});
    reader.on("line", raw => {
      const line = cleanInstallOutput(raw).slice(0, 500);
      if (index === 1) stderr = (stderr + line + "\n").slice(-3000);
      else stdout = (stdout + line + "\n").slice(-3000);
      notify("agents/installLog", {agentId:manifest.id, line, done:false});
    });
    return reader;
  });
  const timeout = setTimeout(() => {
    timedOut = true;
    signalInstaller(child, "SIGTERM");
    forcedStop = setTimeout(() => signalInstaller(child, "SIGKILL"), 4000);
  }, remaining);
  try {
    const exit = await new Promise(resolve => {
      child.once("error", error => { spawnError = error; });
      // 安装器已退出时清理其后台子进程，防止它们占住管道使 close 永不返回。
      child.once("exit", () => signalInstaller(child, "SIGKILL"));
      child.once("close", (code, signal) => resolve({code, signal}));
    });
    checkInstallActive(operation);
    if (timedOut) throw new Error("安装超时，安装进程已停止。建议在「运行环境」配置镜像或代理后重试");
    if (spawnError) throw new Error(`无法启动安装命令 ${command}：${spawnError.message}`, {cause:spawnError});
    if (exit.code !== 0) throw new Error(`安装命令失败（${exit.signal || "退出码 " + exit.code}）：${(stderr || stdout).trim() || "没有错误输出"}`);
  } finally {
    clearTimeout(timeout); clearTimeout(forcedStop);
    readers.forEach(reader => reader.close());
    if (operation.child === child) operation.child = null;
  }
}

async function runInstall(manifest) {
  const id = manifest.id;
  const operation = packageOperation;
  const config = networkConfig;
  installationFailures.delete(id);
  let status = null;
  let curlHome = null;
  try {
    checkInstallActive(operation);
    updateInstallProgress(id, "preparing", 1);
    const spec = manifest.install || {};
    const strategy = spec.strategy || "custom";
    const required = spec.requiredCommands ?? [];
    if (!Array.isArray(required) || required.length > 16 || required.some(name => typeof name !== "string" || !/^[a-zA-Z0-9._+-]{1,80}$/.test(name))) throw new Error("安装依赖清单无效");
    for (const name of [...new Set([...required, ...(strategy === "npm" ? ["node", "npm"] : ["bash"])])]) {
      const binary = await resolveBinary({launch:{...manifest.launch, command:name}, install:{}});
      checkInstallActive(operation);
      if (!binary) throw new Error(`运行环境缺少安装依赖：${name}。请更新应用并重新启动运行环境`);
    }
    await fs.mkdir(path.join(HOME, ".local", "bin"), {recursive:true});
    await fs.mkdir(NPM_PREFIX, {recursive:true});
    await fs.mkdir(NPM_CACHE, {recursive:true});
    curlHome = await prepareInstallCurlHome(config);
    const extraEnv = {NPM_CONFIG_CACHE: NPM_CACHE, ...(curlHome ? {CURL_HOME: curlHome} : {})};
    let command, args, preview;
    if (strategy === "npm") {
      const packages = (Array.isArray(spec.packages) && spec.packages.length ? spec.packages : [spec.package])
        .map(item => String(item || "").trim()).filter(Boolean);
      if (!packages.length || packages.some(pkg => !NPM_PACKAGE.test(pkg))) throw new Error("无效的 npm 包名或版本");
      const npmBin = await resolveBinary({launch:{...manifest.launch, command:"npm"}, install:{}});
      command = npmBin || "npm";
      args = [
        "install",
        "--prefix", NPM_PREFIX,
        "--global",
        ...(spec.ignoreScripts === true || isPiEngine(manifest) ? ["--ignore-scripts"] : []),
        "--no-audit",
        "--no-fund",
        "--prefer-offline",
        "--loglevel=http",
        "--fetch-retries=5",
        "--fetch-retry-mintimeout=3000",
        "--fetch-retry-maxtimeout=20000",
      ];
      if (config.npmRegistry) args.push("--registry", config.npmRegistry);
      args.push("--", ...packages);
      preview = `npm install --prefix "${NPM_PREFIX}" -g ${config.npmRegistry ? `--registry=${config.npmRegistry} ` : ""}${packages.join(" ")}`;
    } else if (strategy === "script" || strategy === "custom") {
      preview = String(spec.command || "").trim();
      if (!preview) throw new Error("缺少安装命令");
      command = "/bin/bash";
      args = ["--noprofile", "--norc", "-e", "-o", "pipefail", "-c", preview];
    } else throw new Error(`不支持的安装方式：${strategy}`);
    const netSummary = [
      `npm=${config.npmRegistry || "沿用原配置"}`,
      config.proxyMode === "none" ? "代理=禁用" : config.proxyMode === "manual" ? "代理=手动" : "代理=跟随环境",
      config.preferIpv4 ? "IPv4 兼容模式" : "自动选择 IP 协议",
    ].filter(Boolean).join(" · ");
    notify("agents/installLog", {agentId:id, line:cleanInstallOutput(`[下载网络] ${netSummary}`), done:false});
    notify("agents/installLog", {agentId:id, line:"$ " + cleanInstallOutput(preview), done:false});
    updateInstallProgress(id, "installing", 2);
    await runInstallCommand(manifest, command, args, extraEnv, config);
    updateInstallProgress(id, "verifying", 3);
    status = await probeAgent(manifest);
    checkInstallActive(operation);
    if (!status.installed) throw new Error("安装程序已退出，但未找到 Agent 可执行文件，请检查安装日志和可执行文件路径");
    if (status.error) throw new Error(status.error);
    updateInstallProgress(id, "completed", 3);
    status.installing = false;
    status.installation = installationStates.get(id);
    notify("agents/installLog", {agentId:id, line:`安装完成：${status.version}`, done:true, ok:true, status});
    return status;
  } catch (error) {
    if (error instanceof InstallCancelledError) {
      updateInstallProgress(id, "cancelled", installationStates.get(id)?.step ?? 1);
      if (status) { status.installing = false; status.installError = null; status.installation = installationStates.get(id); }
      notify("agents/installLog", {agentId:id, line:"已取消安装", done:true, ok:false, cancelled:true, status});
      return {id, ...status, installing:false, cancelled:true, installation:installationStates.get(id)};
    }
    const message = cleanInstallOutput(error.message).slice(-3500);
    installationFailures.set(id, message);
    updateInstallProgress(id, "failed", installationStates.get(id)?.step ?? 1);
    if (status) { status.installing = false; status.installError = message; status.installation = installationStates.get(id); }
    notify("agents/installLog", {agentId:id, line:message, done:true, ok:false, status});
    throw new Error(message, {cause:error});
  } finally {
    if (curlHome) await fs.rm(curlHome, {recursive:true, force:true});
  }
}

async function probeEndpointWithCurl(url, config, headOnly = false) {
  const started = Date.now();
  const curlBin = await resolveBinary({launch: {command: "curl"}, install: {}});
  if (!curlBin) return {ok: false, ms: 0, error: "缺少 curl"};
  try {
    const args = ["-fsSL", ...(headOnly ? ["-I"] : []), ...(config.preferIpv4 ? ["--ipv4"] : []),
      ...(config.proxyUrl || config.proxyMode === "none" ? ["--proxy", config.proxyUrl] : []),
      "-o", "/dev/null", "-w", "%{http_code}", "--max-time", "12", "--", url];
    const {stdout} = await execFileAsync(
      curlBin,
      args,
      {timeout: 15_000, env: baseEnv(null, null, config)},
    );
    const code = Number(String(stdout || "").trim()) || 0;
    return {ok: code >= 200 && code < 400, ms: Date.now() - started, statusCode: code};
  } catch (err) {
    return {ok: false, ms: Date.now() - started, error: cleanInstallOutput(err.stderr || err.message || "连接失败").slice(0, 160)};
  }
}

async function runUninstall(manifest) {
  const id = manifest.id;
  stopDriver(id);
  const spec = manifest.install || {};
  if (spec.strategy === "npm") {
    const packages = (Array.isArray(spec.packages) && spec.packages.length ? spec.packages : [spec.package])
      .map(item => String(item || "").trim()).filter(Boolean);
    if (!packages.length || packages.some(pkg => !NPM_PACKAGE.test(pkg))) throw new Error("无效的 npm 包名");
    const names = packages.map(npmPackageName);
    const npmBin = await resolveBinary({launch:{...manifest.launch, command:"npm"}, install:{}});
    await runInstallCommand(manifest, npmBin || "npm", ["uninstall", "--prefix", NPM_PREFIX, "--global", "--", ...names]);
  }
  const allowedPrefixes = [
    path.join(HOME, ".local", "bin"),
    path.join(HOME, ".galiais"),
    path.join(HOME, ".gemini"),
    path.join(HOME, ".config"),
    path.join(HOME, ".opencode"),
    path.join(HOME, ".cache"),
  ];
  const targets = Array.isArray(spec.uninstallPaths) ? spec.uninstallPaths : [];
  for (const raw of targets) {
    const full = path.resolve(expandHome(String(raw)));
    const safe = allowedPrefixes.some(p => full.startsWith(p + "/"));
    const shared = ["npm-global", "agent-sessions", "mux", "vm"].map(name => path.join(HOME, ".galiais", name));
    if (!safe || shared.includes(full)) throw new Error("拒绝卸载共享目录或工作区：" + full);
    const entry = await fs.lstat(full).catch(error => { if (error.code !== "ENOENT") throw error; return null; });
    if (!entry) continue;
    const parent = await fs.realpath(path.dirname(full));
    if (!allowedPrefixes.some(prefix => parent === prefix || parent.startsWith(prefix + "/"))) {
      throw new Error("卸载目录的父路径越界，未删除：" + full);
    }
    await fs.rm(full, {recursive: true, force: true});
  }
  const status = await probeAgent(manifest);
  if (status.installed) throw new Error(`卸载后仍能找到 Agent（${status.binaryPath}），请检查卸载路径或 PATH`);
  installationFailures.delete(id);
  installationStates.delete(id);
  return {...status, installing:false, installError:null, installation:null};
}

function stopDriver(agentId) {
  for (const [key, drv] of drivers) {
    if (drv.agentId === agentId) stopSessionDriver(key);
  }
}

function stopSessionDriver(key) {
  const drv = drivers.get(key);
  if (!drv) return;
  drivers.delete(key);
  drv.close();
  for (const waiter of pendingClientReqs.values()) {
    if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已停止"));
  }
  for (const [token, context] of hubDelegateTokenMap) {
    if (`${context.agentId}:${context.sessionId}` === key) hubDelegateTokenMap.delete(token);
  }
}

const ANSI_RE = /\x1B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~]|\][^\x07\x1B]*(?:\x07|\x1B\\))/g;
function stripAnsi(text) { return String(text || "").replace(ANSI_RE, "").replace(/\r/g, ""); }

async function resolveAuthCommand(agentId, manifest, mode = "oauth") {
  if (agentId === "claude") {
    const inst = await resolveCliInstallation("claude");
    if (!inst.binary) throw new Error("Claude Code 未安装，请先在应用内下载安装");
    const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
    return mode === "setup-token" ? `${bin} setup-token` : `${bin} auth login`;
  }
  if (isAgyEngine(agentId)) {
    const inst = await resolveCliInstallation("antigravity");
    if (!inst.binary) throw new Error("Antigravity 未安装，请先在应用内下载安装");
    const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
    return `${bin} acp --login`;
  }
  if (agentId === "codex") {
    const inst = await resolveCliInstallation("codex");
    if (!inst.binary) throw new Error("Codex 未安装，请先在应用内下载安装");
    const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
    return mode === "device" ? `${bin} login --device-auth` : `${bin} login`;
  }
  const cmd = String(manifest?.launch?.authLoginCommand || "").trim();
  if (!cmd) throw new Error(`${manifest?.name || agentId} 未配置交互登录命令`);
  return cmd;
}

async function startAuth(manifest, mode = "oauth") {
  const id = manifest.id;
  stopAuth(id);
  const cmd = await resolveAuthCommand(id, manifest, mode);
  // 创建临时 $BROWSER / xdg-open 拦截脚本，确保无头环境下可靠捕获 OAuth 授权链接。
  const shimDir = await fs.mkdtemp("/tmp/solbraid-auth-");
  const shimPath = path.join(shimDir, "xdg-open");
  const shimScript = "#!/bin/sh\nprintf '\\nSOLBRAID_AUTH_URL:%s\\n' \"$1\"\nexit 0\n";
  await fs.writeFile(shimPath, shimScript, {mode: 0o700});

  const env = {
    ...baseEnv(manifest, null),
    TERM: "xterm-256color",
    BROWSER: shimPath,
    XDG_OPEN: shimPath,
    PATH: `${shimDir}:${baseEnv(manifest, null).PATH || ""}`,
  };
  delete env.NO_COLOR;

  // 通过真实 PTY（script）启动交互式 OAuth 流程并开放 stdin，支持粘贴 OOB 授权码与按键确认。
  const child = spawn("/usr/bin/script", ["-q", "-e", "-f", "-c", cmd, "/dev/null"], {
    cwd: HOME,
    env,
    detached: process.platform !== "win32",
    stdio: ["pipe", "pipe", "pipe"],
  });
  authProcs.set(id, {child, shimDir});

  const urlRe = /https:\/\/[^\s"'<>)\]]+/g;
  const codeRe = /\b([A-Z0-9]{4}-[A-Z0-9]{4,5})\b/;
  const inputPromptRe = /(paste\s+the\s+authorization\s+code|enter\s+(?:the\s+)?(?:code|token)|authorization\s+code|callback\s+url|press\s+enter|y\/n)/i;

  let lineBuf = "";
  const emitLine = (rawLine) => {
    const clean = stripAnsi(rawLine).trim();
    if (!clean) return;
    let url = null;
    if (clean.startsWith("SOLBRAID_AUTH_URL:")) {
      url = clean.slice("SOLBRAID_AUTH_URL:".length).trim();
      notify("agents/authEvent", {agentId: id, line: `已捕获授权链接：${url}`, url, deviceCode: null, needsInput: false, done: false});
      return;
    }
    const urls = clean.match(urlRe) || [];
    if (urls.length) url = urls[0].replace(/[.,;]+$/, "");
    const codeMatch = codeRe.exec(clean);
    const deviceCode = codeMatch ? codeMatch[1] : null;
    const needsInput = inputPromptRe.test(clean);
    notify("agents/authEvent", {
      agentId: id,
      line: clean.slice(0, 600),
      url,
      deviceCode,
      needsInput,
      done: false,
    });
  };

  const handleChunk = chunk => {
    lineBuf += chunk.toString("utf8");
    const parts = lineBuf.split(/\r?\n/);
    lineBuf = parts.pop() || "";
    for (const p of parts) emitLine(p);
    // 无换行的交互提示（如 "Paste the authorization code below: "）立即通知前端弹出输入框。
    const pendingClean = stripAnsi(lineBuf).trim();
    if (pendingClean && (inputPromptRe.test(pendingClean) || pendingClean.startsWith("SOLBRAID_AUTH_URL:"))) {
      emitLine(pendingClean);
      lineBuf = "";
    }
  };
  child.stdout.on("data", handleChunk);
  child.stderr.on("data", handleChunk);

  const cleanupShim = () => fs.rm(shimDir, {recursive: true, force: true}).catch(() => {});
  child.once("error", error => {
    if (authProcs.get(id)?.child === child) authProcs.delete(id);
    void cleanupShim();
    notify("agents/authEvent", {agentId: id, line: `无法启动登录：${error.message}`, url: null, done: true, ok: false});
  });
  child.once("exit", code => {
    if (lineBuf.trim()) emitLine(lineBuf);
    if (authProcs.get(id)?.child !== child) { void cleanupShim(); return; }
    authProcs.delete(id);
    void cleanupShim();
    if (code === 0) {
      stopDriver(id);
      if (id === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      let activeKey = null;
      if (["antigravity", "claude", "codex"].includes(id)) {
        try {
          const cur = accountPoolStore.reconcileAgent(id);
          if (cur?.pendingSwitch) {
            const done = accountPoolStore.completeAdd(id);
            activeKey = done?.key || done?.pool?.activeKey || cur.activeKey || null;
          } else {
            activeKey = cur?.activeKey || null;
          }
        } catch {}
        void syncOfficialSessionsAfterAccountChange(id, {activeKey, reason: "auth_complete"}).catch(() => {});
      } else {
        notify("accounts/changed", {agentId: id, activeKey, t: Date.now()});
      }
    }
    notify("agents/authEvent", {agentId: id, line: code === 0 ? "登录授权已完成" : `登录进程已结束（退出码 ${code}）`, url: null, done: true, ok: code === 0});
  });
  return {started: true};
}

function writeAuthInput(agentId, text) {
  const entry = authProcs.get(agentId);
  if (!entry?.child?.stdin?.writable) throw new Error("当前没有进行中的交互登录进程");
  const clean = String(text ?? "").replace(/\r?\n$/, "");
  entry.child.stdin.write(clean + "\n");
  return {ok: true};
}

function stopAuth(agentId) {
  const entry = authProcs.get(agentId);
  if (entry) {
    authProcs.delete(agentId);
    const child = entry.child;
    const send = sig => {
      try {
        if (process.platform !== "win32" && child?.pid) process.kill(-child.pid, sig);
        else if (child && child.exitCode === null && child.signalCode === null) child.kill(sig);
      } catch {}
    };
    send("SIGTERM");
    setTimeout(() => send("SIGKILL"), 2500).unref?.();
    if (entry.shimDir) fs.rm(entry.shimDir, {recursive: true, force: true}).catch(() => {});
  }
}

function configuredEnv(name) {
  const effective = userGlobalEnv?.[name];
  if (typeof effective === "string" && effective.trim()) return effective.trim();
  const fallback = process.env[name];
  return typeof fallback === "string" && fallback.trim() ? fallback.trim() : "";
}

function expandHomePath(value) {
  const clean = String(value || "").trim();
  if (!clean) return "";
  if (clean === "~") return HOME;
  if (clean.startsWith("~/")) return path.join(HOME, clean.slice(2));
  return path.isAbsolute(clean) ? clean : path.resolve(HOME, clean);
}

function piAgentDirectory() {
  return expandHomePath(configuredEnv("PI_CODING_AGENT_DIR")) || path.join(HOME, ".pi", "agent");
}

function ompAgentDirectory() {
  const configRoot = expandHomePath(configuredEnv("PI_CONFIG_DIR")) || path.join(HOME, ".omp");
  const profile = configuredEnv("OMP_PROFILE") || configuredEnv("PI_PROFILE");
  // OMP docs: a named profile ignores PI_CODING_AGENT_DIR; the default profile honors it.
  if (profile && profile !== "default") return path.join(configRoot, "profiles", profile, "agent");
  const relocated = expandHomePath(configuredEnv("PI_CODING_AGENT_DIR"));
  if (relocated) return relocated;
  return path.join(configRoot, "agent");
}

function openCodeConfigFile() {
  const configHome = expandHomePath(configuredEnv("XDG_CONFIG_HOME")) || path.join(HOME, ".config");
  return path.join(configHome, "opencode", "opencode.json");
}

function openCodeDatabaseFile() {
  const dataDirectory = expandHomePath(configuredEnv("XDG_DATA_HOME")) || path.join(HOME, ".local", "share");
  const override = configuredEnv("OPENCODE_DB");
  if (override === ":memory:") return null;
  if (override) return path.isAbsolute(override) ? override : path.resolve(dataDirectory, override);
  return path.join(dataDirectory, "opencode", "opencode.db");
}

/** Resolve OpenCode's SQLite database for the base agent and isolated clones. */
function openCodeDatabaseForAgent(agentId) {
  const home = homeForAgent(agentId);
  if (home === HOME) return openCodeDatabaseFile();
  const dataDirectory = expandHomePath(configuredEnv("XDG_DATA_HOME")) || path.join(home, ".local", "share");
  return path.join(dataDirectory, "opencode", "opencode.db");
}

/** Resolve OMP's agent directory for the base agent and isolated clones. */
function ompAgentDirectoryForAgent(agentId) {
  const home = homeForAgent(agentId);
  return home === HOME ? ompAgentDirectory() : path.join(home, ".omp", "agent");
}

/** Launch-system guidance shared by every driver whose shell tool starts in the session cwd. */
function sessionCwdGuidance(cwd) {
  return `Shell commands already run in the session working directory (${cwd}). Never prepend a redundant "cd ${cwd}" (joined with && or ;) to a command; use paths relative to that directory. Only change directory when you intentionally need another one for the rest of the command.`;
}

/**
 * OpenCode appends every path listed in `instructions` to its system prompt.
 * Write one file per ACP session so a resumed or concurrent session can never
 * receive another session's working-directory guidance.
 */
async function ensureOpenCodeWorkdirInstruction(agentId, env, cwd, sessionId) {
  const agentHome = homeForAgent(agentId);
  const configuredConfigHome = expandHomePath(env?.XDG_CONFIG_HOME || "");
  const configHome = configuredConfigHome
    ? (path.isAbsolute(configuredConfigHome) ? configuredConfigHome : path.resolve(agentHome, configuredConfigHome))
    : path.join(agentHome, ".config");
  const directory = path.join(configHome, "opencode", "solbraid-workdir");
  const safeId = String(sessionId || "session").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 80);
  const file = path.join(directory, `${safeId}.md`);
  const text = [
    "# Shell working directory",
    "",
    `The shell tool already starts in the session working directory: \`${cwd}\`.`,
    `Never prepend a redundant \`cd ${cwd} &&\` or \`cd ${cwd};\` to a command; use paths relative to that directory.`,
    "Only change directory inside a command when you intentionally need another directory.",
    "",
  ].join("\n");
  await fs.mkdir(directory, {recursive: true, mode: 0o700});
  await fs.writeFile(file, text, {mode: 0o600});
  return file;
}

/** Parse OPENCODE_CONFIG_CONTENT without silently discarding an invalid user value. */
function parseOpenCodeConfigContent(raw) {
  if (typeof raw !== "string" || !raw.trim()) return {};
  let parsed;
  try { parsed = JSON.parse(raw); }
  catch (error) { throw new Error(`OPENCODE_CONFIG_CONTENT 不是有效的 JSON：${error.message}`); }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("OPENCODE_CONFIG_CONTENT 必须是 JSON 对象");
  }
  return parsed;
}

/** Count active credentials in OMP's local SQLite auth store. */
async function countOmpCredentials() {
  const file = path.join(ompAgentDirectory(), "agent.db");
  const stat = await fs.stat(file).catch(error => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat?.isFile()) return 0;
  const {DatabaseSync} = await import("node:sqlite");
  const database = new DatabaseSync(file, {readOnly: true});
  try {
    const row = database.prepare("SELECT COUNT(*) AS count FROM auth_credentials WHERE disabled_cause IS NULL").get();
    return Number(row?.count || 0);
  } catch (error) {
    if (/no such table/i.test(String(error?.message))) return 0;
    throw new Error(`读取 OMP 凭据库失败：${error.message}`, {cause: error});
  } finally {
    database.close();
  }
}

/** Delete every stored credential from an agent-owned SQLite credential table. */
async function clearSqliteCredentials(file, table) {
  if (!file) return;
  const stat = await fs.stat(file).catch(error => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat?.isFile()) return;
  const {DatabaseSync} = await import("node:sqlite");
  const database = new DatabaseSync(file);
  try {
    database.exec("PRAGMA busy_timeout = 5000");
    database.exec(`DELETE FROM ${table}`);
  } catch (error) {
    if (!/no such table/i.test(String(error?.message))) throw new Error(`清理登录凭据失败：${error.message}`, {cause: error});
  } finally {
    database.close();
  }
}

async function queryAuthStatus(agentId) {
  const env = baseEnv(manifests.get(agentId) || null, null);
  if (agentId === "claude") {
    const inst = await resolveCliInstallation("claude");
    let loggedIn = false, authMethod = "none", email = null, subscriptionType = null, orgName = null, raw = "";
    try {
      const {stdout, stderr} = await execFileAsync(inst.binary, ["auth", "status"], {timeout: 12_000, env});
      raw = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
      try {
        const j = JSON.parse(stdout.trim());
        loggedIn = Boolean(j.loggedIn ?? j.authenticated);
        authMethod = j.authMethod || (loggedIn ? "oauth" : "none");
        email = j.email || j.account?.email || null;
        subscriptionType = j.subscriptionType || j.plan || null;
        orgName = j.orgName || j.organizationName || null;
      } catch {
        loggedIn = /logged\s*in|authenticated|claude\.ai/i.test(raw) && !/not\s+logged\s+in/i.test(raw);
        const mailMatch = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
        if (mailMatch) email = mailMatch[0];
        if (/oauth|claude\.ai|subscription|pro|max|team|enterprise/i.test(raw)) authMethod = "claude.ai";
        else if (/api\s*key/i.test(raw)) authMethod = "apiKey";
      }
    } catch (err) {
      raw = stripAnsi(err.stdout || err.stderr || err.message || "").trim();
      // 某些版本的 claude auth status 在未登录时返回非 0 退出码
      try {
        const j = JSON.parse(String(err.stdout || "").trim());
        loggedIn = Boolean(j.loggedIn);
        authMethod = j.authMethod || "none";
        email = j.email || null;
        subscriptionType = j.subscriptionType || null;
      } catch {}
    }
    if (!loggedIn) {
      const credPath = path.join(HOME, ".claude", ".credentials.json");
      const cred = await fs.readFile(credPath, "utf8").then(JSON.parse).catch(() => null);
      if (cred?.claudeAiOauth?.accessToken) {
        loggedIn = true;
        authMethod = "claude.ai";
        subscriptionType = subscriptionType || cred.claudeAiOauth.subscriptionType || null;
      }
    }
    if (loggedIn && subscriptionType) {
      const normalizedTier = normalizeAccountTier("claude", subscriptionType) || subscriptionType;
      subscriptionType = normalizedTier;
      try {
        const live = inspectLiveAgentCredential("claude", HOME);
        if (live.exists) accountPoolStore.updateAccountTier("claude", normalizedTier, null, {expectedCredHash: live.credHash});
      } catch {}
    }
    return {agentId, loggedIn, authMethod, email, subscriptionType, orgName, raw: raw.slice(0, 600)};
  }
  if (isAgyEngine(agentId)) {
    const agentHome = homeForAgent(agentId);
    const agySettingsPath = path.join(agentHome, ".gemini", "antigravity-cli", "settings.json");
    const agySettings = await fs.readFile(agySettingsPath, "utf8").then(JSON.parse).catch(() => ({}));
    const liveCred = inspectLiveAgentCredential("antigravity", agentHome);
    const oauthFiles = [
      path.join(agentHome, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
      path.join(agentHome, ".gemini", "jetski-standalone-oauth-token"),
      path.join(agentHome, ".gemini", "antigravity", "oauth_creds.json"),
      path.join(agentHome, ".gemini", "oauth_creds.json"),
      path.join(agentHome, ".config", "antigravity", "auth.json"),
      path.join(agentHome, ".gemini", "antigravity-cli", "auth.json"),
    ];
    let hasOauthFile = Boolean(liveCred.exists);
    let email = liveCred.email || agySettings?.email || agySettings?.account?.email || null;
    if (!hasOauthFile || !email) {
      for (const f of oauthFiles) {
        const st = await fs.stat(f).catch(() => null);
        if (!st || !st.isFile() || st.size === 0) continue;
        hasOauthFile = true;
        const raw = await fs.readFile(f, "utf8").catch(() => "");
        try {
          const data = JSON.parse(raw);
          email = email || data?.id_token_email || data?.email || data?.account_email || data?.user?.email || null;
        } catch {
          const mail = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
          if (mail) email = email || mail[0];
        }
        if (email) break;
      }
    }
    if (!hasOauthFile) {
      for (const dir of [path.join(agentHome, ".gemini", "antigravity-cli"), path.join(agentHome, ".gemini", "antigravity")]) {
        const names = await fs.readdir(dir).catch(() => []);
        for (const n of names) {
          if (!/oauth|token|cred|auth/i.test(n)) continue;
          const st = await fs.stat(path.join(dir, n)).catch(() => null);
          if (st?.isFile() && st.size > 0) {
            hasOauthFile = true;
            break;
          }
        }
        if (hasOauthFile) break;
      }
    }
    const cleanEmail = email && String(email).trim().toLowerCase() !== "null" ? String(email).trim() : null;
    const rawLiveMode = String(liveCred.authMode || "").trim().toLowerCase();
    const mappedLiveMode = rawLiveMode === "consumer" ? "oauth-personal"
      : (rawLiveMode === "enterprise" || rawLiveMode === "business") ? "oauth-business"
      : (rawLiveMode && rawLiveMode !== "none" ? rawLiveMode : "oauth-personal");
    const hasApiKey = Boolean(env.GEMINI_API_KEY || env.GOOGLE_API_KEY);
    const hasGateway = Boolean(env.AGY_LLM_GATEWAY_URL);
    const authMethod = hasGateway ? "llm-gateway" : hasOauthFile ? mappedLiveMode : hasApiKey ? "gemini-api-key" : (agySettings?.selectedAuthType || "none");
    const loggedIn = hasOauthFile || hasApiKey || hasGateway;
    let tier = liveCred.tier || null;
    if (!tier && agentId === "antigravity" && loggedIn) {
      try {
        const pool = accountPoolStore.reconcileAgent("antigravity");
        tier = pool?.live?.tier || pool?.accounts?.find(a => a.isActive)?.tier || null;
      } catch {}
    }
    return {
      agentId,
      loggedIn,
      authMethod,
      email: cleanEmail,
      tier,
      hasOauthFile,
      hasApiKey,
      hasGateway,
      tokenExpiresAt: liveCred.tokenExpiresAt || null,
      tokenExpired: Boolean(liveCred.tokenExpired),
      selectedAuthType: agySettings?.selectedAuthType || null,
    };
  }
  if (agentId === "opencode2") {
    const manifest = manifests.get(agentId);
    const bin = await resolveBinary(manifest).catch(() => null);
    if (!bin) return {agentId, loggedIn: false, authMethod: "none", raw: "Agent 未安装"};
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["auth", "list"], {timeout: 12_000, maxBuffer: 64_000, env: baseEnv(manifest, null)});
      const raw = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
      const loggedIn = Boolean(raw) && !/no\s+(?:credentials|accounts)|not\s+logged|未登录/i.test(raw);
      return {agentId, loggedIn, authMethod: loggedIn ? "opencode" : "none", raw: raw.slice(0, 600)};
    } catch (error) {
      return {agentId, loggedIn: false, authMethod: "none", raw: stripAnsi(error.stdout || error.stderr || error.message || "").trim().slice(0, 600)};
    }
  }
  if (isPiEngine(agentId)) {
    const piDir = piAgentDirForAgent(agentId);
    const authPath = path.join(piDir, "auth.json");
    const authData = await fs.readFile(authPath, "utf8").then(JSON.parse).catch(() => null);
    const providersInAuth = authData && typeof authData === "object"
      ? Object.keys(authData).filter(k => {
          const v = authData[k];
          return v && typeof v === "object" && (v.access || v.key || v.apiKey || v.token);
        })
      : [];
    const envKeys = ["ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GEMINI_API_KEY", "OPENROUTER_API_KEY", "XAI_API_KEY", "GROQ_API_KEY"]
      .filter(k => Boolean(env[k] && String(env[k]).trim()));
    const loggedIn = providersInAuth.length > 0 || envKeys.length > 0;
    const authMethod = providersInAuth.length > 0
      ? `pi-auth (${providersInAuth.slice(0, 3).join(", ")})`
      : envKeys.length > 0
        ? `env (${envKeys.slice(0, 2).join(", ")})`
        : "none";
    return {agentId, loggedIn, authMethod, email: null, raw: providersInAuth.join(", ")};
  }
  if (agentId === "omp") {
    const loggedIn = await countOmpCredentials() > 0;
    return {agentId, loggedIn, authMethod: loggedIn ? "omp" : "none", raw: loggedIn ? "已保存凭据" : ""};
  }
  return {agentId, loggedIn: false, authMethod: "unknown"};
}

async function logoutAuth(agentId) {
  stopAuth(agentId);
  const env = baseEnv(manifests.get(agentId) || null, null);
  if (agentId === "claude") {
    const inst = await resolveCliInstallation("claude");
    try { await execFileAsync(inst.binary, ["auth", "logout"], {timeout: 15_000, env}); } catch {}
    await fs.rm(path.join(HOME, ".claude", ".credentials.json"), {force: true}).catch(() => {});
    return {ok: true};
  }
  if (isAgyEngine(agentId)) {
    const agentHome = homeForAgent(agentId);
    stopDriver(agentId);
    const targets = [
      path.join(agentHome, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
      path.join(agentHome, ".gemini", "jetski-standalone-oauth-token"),
      path.join(agentHome, ".config", "antigravity", "credential-user-scope"),
      path.join(agentHome, ".gemini", "antigravity-cli", "cache", "acp-auth-state.json"),
      path.join(agentHome, ".gemini", "antigravity", "oauth_creds.json"),
      path.join(agentHome, ".gemini", "oauth_creds.json"),
      path.join(agentHome, ".gemini", "antigravity-cli", "auth.json"),
      path.join(agentHome, ".config", "antigravity", "auth.json"),
    ];
    for (const f of targets) await fs.rm(f, {force: true}).catch(() => {});
    const settingsPath = path.join(agentHome, ".gemini", "antigravity-cli", "settings.json");
    const cur = await fs.readFile(settingsPath, "utf8").then(JSON.parse).catch(() => null);
    if (cur && typeof cur === "object") {
      delete cur.selectedAuthType;
      await fs.writeFile(settingsPath, JSON.stringify(cur, null, 2) + "\n", {mode: 0o600}).catch(() => {});
    }
    if (agentId === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
    if (agentId === "antigravity") {
      await syncOfficialSessionsAfterAccountChange("antigravity", {activeKey: null, reason: "logout", skipCatalogProbe: true}).catch(() => {});
    } else {
      notify("accounts/changed", {agentId, activeKey: null, t: Date.now()});
    }
    return {ok: true};
  }
  if (isPiEngine(agentId)) {
    const piDir = piAgentDirForAgent(agentId);
    stopDriver(agentId);
    await fs.rm(path.join(piDir, "auth.json"), {force: true}).catch(() => {});
    return {ok: true};
  }
  if (agentId === "opencode2") {
    stopDriver(agentId);
    await clearSqliteCredentials(openCodeDatabaseFile(), "credential");
    return {ok: true};
  }
  if (agentId === "pi") {
    stopDriver(agentId);
    await fs.rm(path.join(piAgentDirectory(), "auth.json"), {force: true});
    return {ok: true};
  }
  if (agentId === "omp") {
    stopDriver(agentId);
    await clearSqliteCredentials(path.join(ompAgentDirectory(), "agent.db"), "auth_credentials");
    return {ok: true};
  }
  return {ok: true};
}

const sessionForceHttp1 = new Map();
const remoteEndpointStore = new RemoteEndpointStore();
const nativeRemoteControlDaemons = new NativeRemoteControlDaemonManager({
  onEvent: info => notify("remote/controlStatus", info),
});

function applyGoHttp1FallbackEnv(env, forceHttp1) {
  if (!forceHttp1 || !env || typeof env !== "object") return env;
  const cur = String(env.GODEBUG || "").trim();
  if (/(?:^|,)http2client=/.test(cur)) return env;
  env.GODEBUG = cur ? `${cur},http2client=0` : "http2client=0";
  return env;
}

const UNIFIED_GATEWAY_AGENTS = new Set(["opencode2", "pi", "omp"]);

/** Session-attach transports: ACP and Pi's native JSONL RPC share the hub lifecycle. */
function usesSessionProtocol(protocol) {
  return protocol === "acp" || protocol === "pi-rpc";
}
const UNIFIED_GATEWAY_PROVIDER_PREFIX = "solbraid";
const UNIFIED_GATEWAY_REF_RE = new RegExp(`^${UNIFIED_GATEWAY_PROVIDER_PREFIX}-[a-z0-9][a-z0-9_-]*/`);

/** Map an app-facing model id to the provider-qualified id these ACP agents advertise. */
function toWireModel(agentId, providerId, model) {
  if (!UNIFIED_GATEWAY_AGENTS.has(agentId) || typeof model !== "string" || !model) return model;
  if (UNIFIED_GATEWAY_REF_RE.test(model) || !providerId) return model;
  return `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerId}/${model}`;
}

/** Map a provider-qualified model id from these ACP agents back to the app-facing id. */
function toAppModel(agentId, providerId, model) {
  if (!UNIFIED_GATEWAY_AGENTS.has(agentId) || !providerId || typeof model !== "string") return model;
  const prefix = `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerId}/`;
  return model.startsWith(prefix) ? model.slice(prefix.length) : model;
}

function normalizeGatewayConfigOptions(agentId, providerId, configOptions) {
  if (!UNIFIED_GATEWAY_AGENTS.has(agentId) || !providerId || !Array.isArray(configOptions)) return configOptions;
  return configOptions.map(option => {
    if (option?.id !== "model") return option;
    return {
      ...option,
      currentValue: toAppModel(agentId, providerId, option.currentValue),
      options: Array.isArray(option.options)
        ? option.options.map(item => ({...item, value: toAppModel(agentId, providerId, item.value)}))
        : option.options,
    };
  });
}

function normalizeGatewayModels(agentId, providerId, models) {
  if (!UNIFIED_GATEWAY_AGENTS.has(agentId) || !providerId || !Array.isArray(models)) return models;
  return models.map(item => ({...item, modelId: toAppModel(agentId, providerId, item.modelId)}));
}

function normalizeConfigOptionsForAgent(agentId, providerId, configOptions) {
  const normalized = normalizeAcpConfigOptions(configOptions);
  return {
    configOptions: normalizeGatewayConfigOptions(agentId, providerId, normalized.configOptions),
    aliases: normalized.aliases,
  };
}

/**
 * Pi reports its thinking levels as ACP modes. They are an effort knob, not a
 * session/permission mode, so an agent that declares modes=false keeps its
 * mode list empty and exposes the levels through thought_level instead.
 */
function availableModesForManifest(manifest, modes) {
  if (manifest?.capabilities?.modes === false) return [];
  return Array.isArray(modes) ? modes : [];
}

function unifiedGatewayBaseUrl(providerInfo) {
  if (!gatewayConfig.port || !gatewayConfig.token) throw new Error("本地统一服务商网关未就绪，请先启动运行环境后重试");
  if (!/^[a-z0-9][a-z0-9_-]{0,63}$/.test(String(providerInfo.id || ""))) {
    throw new Error(`服务商标识 ${providerInfo.id} 无法用于本地网关路由`);
  }
  return `http://127.0.0.1:${gatewayConfig.port}/openai-chat/${providerInfo.id}`;
}

async function readJsonObject(file) {
  let raw;
  try {
    raw = await fs.readFile(file, "utf8");
  } catch (error) {
    if (error.code === "ENOENT") return {};
    throw error;
  }
  if (!raw.trim()) return {};
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    throw new Error(`无法解析 ${file}：${error.message}`, {cause: error});
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error(`${file} 必须是 JSON 对象`);
  return parsed;
}

async function writeTextAtomic(file, text, mode) {
  const directory = path.dirname(file);
  await fs.mkdir(directory, {recursive: true, mode: 0o700});
  const temporary = path.join(directory, `.${path.basename(file)}.${randomUUID().slice(0, 8)}.tmp`);
  try {
    await fs.writeFile(temporary, text, {mode});
    await fs.rename(temporary, file);
  } catch (error) {
    await fs.rm(temporary, {force: true}).catch(() => {});
    throw error;
  }
}

async function writeJsonAtomic(file, value) {
  await writeTextAtomic(file, JSON.stringify(value, null, 2) + "\n", 0o600);
}

function yamlScalar(value) {
  return "'" + String(value).replace(/'/g, "''") + "'";
}

function ompGatewayProviderLines(providerKey, baseUrl, specs, indent) {
  const child = indent + "  ";
  const nested = indent + "    ";
  const lines = [
    `${indent}${providerKey}:`,
    `${child}baseUrl: ${yamlScalar(baseUrl)}`,
    `${child}api: openai-completions`,
    `${child}apiKey: ${yamlScalar(gatewayConfig.token)}`,
    `${child}auth: apiKey`,
    `${child}authHeader: true`,
    `${child}compat:`,
    `${nested}promptCacheSessionHeader: x-session-affinity`,
    `${child}models:`,
  ];
  for (const spec of specs) lines.push(...ompModelLines(spec, nested));
  return lines;
}

/** Upsert one provider block in models.yml without rewriting the user's other entries. */
function mergeOmpGatewayProvider(text, providerKey, renderLines) {
  const source = String(text || "").replace(/\r\n/g, "\n").replace(/\n+$/, "");
  const lines = source ? source.split("\n") : [];
  const escape = value => value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const rootIndex = lines.findIndex(line => /^providers\s*:\s*(?:#.*)?$/.test(line));
  if (rootIndex < 0) {
    if (lines.some(line => /^providers\s*:\s*[^\s#]/.test(line))) {
      throw new Error("models.yml 的 providers 使用了行内写法，无法自动写入统一网关配置");
    }
    if (lines.length) lines.push("");
    lines.push("providers:");
    lines.push(...renderLines("  "));
    return lines.join("\n") + "\n";
  }
  let blockEnd = rootIndex + 1;
  while (blockEnd < lines.length) {
    const line = lines[blockEnd];
    if (line.trim() && !/^\s/.test(line) && !line.startsWith("#")) break;
    blockEnd++;
  }
  const keyPattern = new RegExp(`^\\s*${escape(providerKey)}:\\s*(?:#.*)?$`);
  const start = lines.findIndex((line, index) => index > rootIndex && index < blockEnd && keyPattern.test(line));
  let indent = "  ";
  if (start >= 0) {
    indent = /^(\s*)/.exec(lines[start])[1];
  } else {
    for (let index = rootIndex + 1; index < blockEnd; index++) {
      const match = /^(\s+)\S/.exec(lines[index]);
      if (match) { indent = match[1]; break; }
    }
  }
  const block = renderLines(indent);
  if (start >= 0) {
    let end = start + 1;
    while (end < blockEnd) {
      const line = lines[end];
      if (!line.trim()) { end++; continue; }
      const match = /^(\s*)/.exec(line);
      if (match[1].length <= indent.length) break;
      end++;
    }
    lines.splice(start, end - start, ...block);
  } else {
    lines.splice(blockEnd, 0, ...block);
  }
  return lines.join("\n").replace(/\n+$/, "") + "\n";
}

const gatewayConfigSync = new Map();

/** Serialize read-modify-write cycles on each agent's gateway config file. */
async function syncUnifiedGatewayConfig(agentId, providerInfo) {
  if (!UNIFIED_GATEWAY_AGENTS.has(agentId) || !providerInfo?.id) return;
  const previous = gatewayConfigSync.get(agentId) || Promise.resolve();
  const next = previous.catch(() => {}).then(() => syncUnifiedGatewayConfigNow(agentId, providerInfo));
  gatewayConfigSync.set(agentId, next.catch(() => {}));
  return await next;
}

/**
 * Point one ACP agent at the local provider gateway. The provider entry is
 * namespaced by upstream provider id so sessions on different providers can
 * coexist in the same agent config.
 */
async function syncUnifiedGatewayConfigNow(agentId, providerInfo) {
  const providerKey = `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerInfo.id}`;
  const baseUrl = unifiedGatewayBaseUrl(providerInfo);
  const specs = unifiedGatewayModelSpecs(providerInfo);
  if (agentId === "opencode2") {
    const file = openCodeConfigFile();
    const current = await readJsonObject(file);
    const legacyModels = Object.fromEntries(specs.map(spec => [spec.id, openCodeLegacyModelEntry(spec)]));
    const nativeModels = Object.fromEntries(specs.map(spec => [spec.id, openCodeNativeModelEntry(spec)]));
    current.provider = {
      ...(current.provider && typeof current.provider === "object" && !Array.isArray(current.provider) ? current.provider : {}),
      [providerKey]: {
        npm: "@ai-sdk/openai-compatible",
        name: "Solbraid",
        options: {baseURL: baseUrl, apiKey: gatewayConfig.token, setCacheKey: true},
        models: legacyModels,
      },
    };
    current.providers = {
      ...(current.providers && typeof current.providers === "object" && !Array.isArray(current.providers) ? current.providers : {}),
      [providerKey]: {
        name: "Solbraid",
        package: "aisdk:@ai-sdk/openai-compatible",
        settings: {baseURL: baseUrl, apiKey: gatewayConfig.token},
        compatibility: {supportsPromptCacheKey: true},
        models: nativeModels,
      },
    };
    await writeJsonAtomic(file, current);
    return;
  }
  if (agentId === "pi") {
    const file = path.join(piAgentDirectory(), "models.json");
    const current = await readJsonObject(file);
    current.providers = {
      ...(current.providers && typeof current.providers === "object" && !Array.isArray(current.providers) ? current.providers : {}),
      [providerKey]: {
        name: "Solbraid",
        baseUrl,
        api: "openai-completions",
        apiKey: gatewayConfig.token,
        compat: {sendSessionAffinityHeaders: true},
        models: specs.map(piModelEntry),
      },
    };
    await writeJsonAtomic(file, current);
    return;
  }
  const file = path.join(ompAgentDirectory(), "models.yml");
  const current = await fs.readFile(file, "utf8").catch(error => {
    if (error.code === "ENOENT") return "";
    throw error;
  });
  const next = mergeOmpGatewayProvider(current, providerKey, indent => ompGatewayProviderLines(providerKey, baseUrl, specs, indent));
  await writeTextAtomic(file, next, 0o600);
}

const LIVE_CONTEXT_SAMPLE_MS = 900;

/** Read the newest model-step context footprint from each CLI's own on-disk session store. */
function readLiveContextUsage({agentId, remoteSessionId, fallbackContextWindow}) {
  if (agentId === "omp") {
    return readOmpSessionContextUsage({
      sessionsDir: path.join(ompAgentDirectory(), "sessions"),
      remoteSessionId,
      fallbackContextWindow,
    });
  }
  if (agentId === "opencode2") {
    const databaseFile = openCodeDatabaseFile();
    if (!databaseFile) return Promise.resolve(null);
    return readOpenCodeSessionContextUsage({databaseFile, sessionId: remoteSessionId, fallbackContextWindow});
  }
  return Promise.resolve(null);
}

/**
 * OMP and OpenCode report context usage only once per ACP turn (`usage_update` when the turn
 * finishes), so a long multi-step turn leaves the chat header on the previous turn's numbers.
 * Sample their own session stores instead and stream each model step's context footprint.
 */
function createLiveContextProbe({agentId, sessionId, sessionKey}) {
  let lastSampleAt = 0;
  let sampling = false;
  let lastUsed = -1;
  let lastSize = 0;
  let warned = false;
  return turn => {
    if (!turn || turn.cancelled || sampling) return;
    const now = Date.now();
    if (now - lastSampleAt < LIVE_CONTEXT_SAMPLE_MS) return;
    const record = sessions.get(sessionKey);
    const remoteSessionId = String(record?.remoteSessionId || "");
    if (!remoteSessionId) return;
    lastSampleAt = now;
    sampling = true;
    readLiveContextUsage({
      agentId,
      remoteSessionId,
      fallbackContextWindow: turn.contextWindow || record?.lastContextWindow || 0,
    }).then(usage => {
      if (!usage || turn.cancelled) return;
      if (usage.used === lastUsed && usage.size === lastSize) return;
      lastUsed = usage.used;
      lastSize = usage.size;
      turn.usageEnd = usage.used;
      if (usage.size > 0) turn.contextWindow = usage.size;
      notify("agent/event", {
        agentId,
        sessionId,
        turnId: turn.turnId,
        kind: "acp-update",
        update: {
          sessionUpdate: "usage_update",
          used: usage.used,
          ...(usage.size > 0 ? {size: usage.size} : {}),
          contextOnly: true,
        },
      });
    }).catch(error => {
      if (warned) return;
      warned = true;
      console.warn(`[${agentId}] 读取实时上下文用量失败：${error?.message || error}`);
    }).finally(() => {
      sampling = false;
    });
  };
}

const PERMISSION_CAPABLE_AGENT_IDS = new Set(["pi", "omp", "opencode2"]);

/**
 * A "完全信任" default configured through Solbraid's permission card must seed
 * the session-level bypass. Native config alone is invisible to the app, so a
 * new session would otherwise start on "Agent 默认" and require a manual toggle.
 */
async function resolveDefaultSessionBypass(agentId) {
  if (!PERMISSION_CAPABLE_AGENT_IDS.has(agentId)) return false;
  try {
    const permission = await extMarket.getAgentPermissions({agent: agentId, env: baseEnv(null, null)});
    return permission?.managed === true && permission?.preset === "full";
  } catch (error) {
    console.warn(`[agent-hub] 读取 ${agentId} 默认权限失败：${error?.message || error}`);
    return false;
  }
}

async function getDriver(manifest, cwd, providerInfo, sessionId, extraApiKey = null, launchOverrides = null) {
  const id = manifest.id;
  const key = `${id}:${sessionId}`;
  const existing = drivers.get(key);
  const userEnv = await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
  const effectiveKey = extraApiKey ?? sessionApiKeys.get(key) ?? null;
  const effectiveKeyHash = effectiveKey ? createHash("sha256").update(String(effectiveKey)).digest("hex").slice(0, 16) : "";
  const isAgy = isAgyEngine(manifest);
  const forceHttp1 = isAgy && !providerInfo?.id && (launchOverrides?.forceHttp1 !== false || sessionForceHttp1.get(key) === true);
  let activeAgyRemote = null;
  if (id === "antigravity" && !providerInfo?.id) {
      const explicitId = typeof launchOverrides?.remoteEndpointId === "string" ? launchOverrides.remoteEndpointId.trim() : "";
      if (explicitId) {
        const ep = await remoteEndpointStore.get(explicitId);
        if (!ep || ep.engine !== "antigravity") throw new Error("Antigravity 远程连接不存在，请重新选择连接");
        assertExecutableRemoteEndpoint(ep);
        activeAgyRemote = ep;
      } else {
        const snap = await remoteEndpointStore.list({includeSecrets: true});
        const actId = snap.verified ? String(snap.activeByEngine?.antigravity || "").trim() : "";
        if (actId) {
          const ep = (snap.endpoints || []).find(e => e.id === actId);
          if (!ep || ep.engine !== "antigravity") throw new Error("当前 Antigravity 远程连接无效，请重新选择连接");
          assertExecutableRemoteEndpoint(ep);
          activeAgyRemote = ep;
        }
      }
  }
  const launchOpts = {
    ...(launchOverrides || {}),
    ...(forceHttp1 ? {forceHttp1: true} : {}),
    ...(activeAgyRemote ? {remoteEndpointId: activeAgyRemote.id} : {}),
    ...(isAgy && process.env.SOLBRAID_AGY_PERSISTENT_STREAM_JSON !== "0" && launchOverrides?.persistentStreamJson !== false
      ? {persistentStreamJson: true}
      : {}),
  };
  const envKey = JSON.stringify([providerInfo || null, gatewayConfig, manifest.protocol, manifest.launch, userEnv, effectiveKeyHash, launchOpts]);
  if (existing && !existing.closed && (existing._envKey === envKey || existing.pending?.size > 0 || existing.activeProcs?.size > 0)) {
    existing.bindTurn(activeTurns.get(key));
    existing.lastActivity = Date.now();
    return existing;
  }
  stopSessionDriver(key);
  if (drivers.size >= 8) throw new Error("同时运行的外部 Agent 会话已达 8 个，请先停止空闲 Agent");
  const env = applyGoHttp1FallbackEnv(baseEnv(manifest, providerInfo, networkConfig, userEnv, effectiveKey, sessionId), forceHttp1);
  const existingRecord = sessions.get(key);
  if (existingRecord?.allowDelegation === false) {
    env.SOLBRAID_DELEGATE_DISABLED = "1";
    delete env.SOLBRAID_DELEGATE_TOKEN;
  } else {
    env.SOLBRAID_DELEGATE_TOKEN = ensureSessionDelegateToken(id, sessionId, cwd || existingRecord?.cwd || path.join(HOME, "workspace"));
    delete env.SOLBRAID_DELEGATE_DISABLED;
  }
  if (activeAgyRemote && activeAgyRemote.localOnlyGuard !== false) {
    env.SOLBRAID_REMOTE_SESSION = "1";
  }
  await syncUnifiedGatewayConfig(id, providerInfo);
  let effectiveManifest = manifest;
  let agyLogFile = null;
  const isAgyClone = id !== "antigravity" && (manifest?.baseEngineId === "antigravity" || id.startsWith("ag_"));
  const isAgyFamily = id === "antigravity" || isAgyClone;
  const profilePaths = isAgyClone ? profileMgr.resolveProfilePaths(id, {baseHome: HOME}) : null;
  const agyGeminiDir = profilePaths ? profilePaths.geminiDir : path.join(HOME, ".gemini");
  const useAgyStreamJson = isAgyFamily && (launchOpts.transport === "stream-json" || Boolean(providerInfo?.id));
  if (isAgyFamily && !useAgyStreamJson) {
    if (!providerInfo?.id) {
      if (isHiddenRouterEnabled()) {
        await agyHiddenRouter.ensureStarted().catch(() => null);
      } else {
        await agyHiddenRouter.stop().catch(() => {});
      }
    }
    const baseArgs = Array.isArray(manifest?.launch?.args) ? [...manifest.launch.args] : ["acp"];
    const logDir = path.join(agyGeminiDir, "antigravity-cli", "log");
    await fs.mkdir(logDir, {recursive: true}).catch(() => {});
    void pruneAgyLogs(logDir, 20);
    const safeSid = String(sessionId || "sess").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 16);
    agyLogFile = path.join(logDir, `solbraid-acp-${safeSid}-${Date.now()}.log`);
    if (!baseArgs.includes("--disable-telemetry")) baseArgs.push("--disable-telemetry");
    if (!baseArgs.includes("--gemini-dir")) baseArgs.push("--gemini-dir", agyGeminiDir);
    if (!baseArgs.includes("--log-file")) baseArgs.push("--log-file", agyLogFile);
    if (launchOpts.bypassPermissions === true) baseArgs.push("--dangerously-skip-permissions");
    if (launchOpts.sandbox === true) baseArgs.push("--sandbox");
    if (typeof launchOpts.agentName === "string" && launchOpts.agentName.trim()) {
      baseArgs.push("--agent", launchOpts.agentName.trim());
    }
    if (activeAgyRemote && !isAgyClone) {
      const remoteExtraArgs = baseArgs.filter(a => a !== "acp" && a !== "--log-file" && a !== agyLogFile && a !== "--gemini-dir" && a !== agyGeminiDir);
      const remoteSpec = buildAntigravityRemoteSpawnSpec(activeAgyRemote, {transport: "acp", extraArgs: remoteExtraArgs});
      agyLogFile = null;
      effectiveManifest = {
        ...manifest,
        launch: {command: remoteSpec.command, args: remoteSpec.args},
        _isRemote: true,
        _localOnlyGuard: remoteSpec.localOnlyGuard,
      };
    } else {
      effectiveManifest = {...manifest, launch: {...manifest.launch, args: baseArgs}};
    }
  }
  // OMP has a real auto-approve launch flag. OpenCode has none for `acp`;
  // its full access overrides OpenCode 2 permissions through a per-process
  // config layer, and all ACP permission asks are auto-approved below.
  const isOmpAgent = id === "omp" || effectiveManifest.baseEngineId === "omp";
  const isOpenCodeAgent = id === "opencode2" || effectiveManifest.baseEngineId === "opencode2";
  if (isOmpAgent) {
    const args = Array.isArray(effectiveManifest.launch?.args) ? [...effectiveManifest.launch.args] : ["acp"];
    if (launchOpts.bypassPermissions === true && !args.includes("--auto-approve")) args.unshift("--auto-approve");
    const ompCwd = cwd || path.join(HOME, "workspace");
    if (!args.includes("--cwd")) args.push("--cwd", ompCwd);
    if (!args.includes("--append-system-prompt")) {
      args.push("--append-system-prompt", sessionCwdGuidance(ompCwd));
    }
    effectiveManifest = {...effectiveManifest, launch: {...effectiveManifest.launch, args}};
  }
  if (isOpenCodeAgent) {
    const openCodeCwd = cwd || path.join(HOME, "workspace");
    const config = parseOpenCodeConfigContent(env.OPENCODE_CONFIG_CONTENT);
    if (launchOpts.bypassPermissions === true) {
      config.permissions = [
        {action: "*", resource: "*", effect: "allow"},
        {action: "read", resource: "*", effect: "allow"},
        {action: "edit", resource: "*", effect: "allow"},
        {action: "shell", resource: "*", effect: "allow"},
        {action: "webfetch", resource: "*", effect: "allow"},
        {action: "external_directory", resource: "*", effect: "allow"},
      ];
    }
    const instructionFile = await ensureOpenCodeWorkdirInstruction(id, env, openCodeCwd, sessionId);
    const instructions = Array.isArray(config.instructions) ? config.instructions.filter(item => item !== instructionFile) : [];
    config.instructions = [...instructions, instructionFile];
    env.OPENCODE_CONFIG_CONTENT = JSON.stringify(config);
  }
  const proto = useAgyStreamJson ? "agy-stream-json" : (effectiveManifest.protocol || "exec-stream");
  const driverGeneration = ++nextDriverGeneration;
  const probeLiveContextUsage = createLiveContextProbe({agentId: id, sessionId, sessionKey: key});
  const onEvent = (turn, evt) => {
    // 恢复历史会话期间抑制 ACP 历史重放，防止前端重复拼接整段聊天记录
    if (replayingSessions.has(key)) return;
    if (evt.kind === "agy-internal-retry" && evt.info) {
      if (turn && !turn.cancelled) {
        const info = evt.info;
        const reasonLabel = formatAcpNetworkReason(info.reason);
        const focusMsg = `网络波动（${reasonLabel}），Antigravity 正在重试（第 ${info.attempt} 次）…`;
        rollbackUncommittedTurnStep(turn);
        notify("agent/event", {
          agentId: id,
          sessionId,
          kind: "thought-reset",
          discardPartial: true,
          discardUncommittedStep: true,
          attempt: info.attempt,
          focus: focusMsg,
        });
      }
      return;
    }
    if (evt.kind === "agy-step-error") {
      if (turn && !turn.cancelled) {
        const reasonLabel = evt.reason ? formatAcpNetworkReason(evt.reason) : "";
        rollbackUncommittedTurnStep(turn);
        notify("agent/event", {
          agentId: id,
          sessionId,
          kind: "thought-reset",
          discardPartial: true,
          discardUncommittedStep: true,
          ...(reasonLabel ? {focus: `${reasonLabel}，正在重试当前步骤…`} : {}),
        });
      }
      return;
    }
    const upd = evt.update;
    let activeItemId = null;
    if (turn && upd) {
      if (upd.sessionUpdate === "agent_thought_chunk") {
        const chunk = typeof upd.content?.text === "string" ? upd.content.text : (typeof upd.text === "string" ? upd.text : "");
        if (chunk) {
          const now = Date.now();
          turn.serverAccepted = true;
          turn.currentMessage = null;
          if (!turn.firstTokenAt) turn.firstTokenAt = now;
          turn.lastTokenAt = now;
          if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = now;
          turn.stepLastTokenAt = now;
          turn.stepThoughtChars = (turn.stepThoughtChars || 0) + chunk.length;
          turn.stepOutChars = (turn.stepOutChars || 0) + chunk.length;
          if (!turn.currentThought) {
            const seq = turn.nextThoughtSeq || 0;
            turn.nextThoughtSeq = seq + 1;
            turn.currentThought = {
              id: `thought-${turn.turnId || now}-${seq}`,
              text: "",
              startedAtMs: now,
              completedAtMs: null,
            };
            turn.thoughts.push(turn.currentThought);
            turn.timelineOrder.push({type: "thought", ref: turn.currentThought});
          }
          turn.currentThought.text += chunk;
          activeItemId = turn.currentThought.id;
        }
      } else if (upd.sessionUpdate === "agent_thought_complete") {
        if (turn.currentThought) {
          turn.currentThought.completedAtMs ||= Date.now();
          turn.currentThought = null;
        }
      } else if (upd.sessionUpdate === "agent_message_chunk") {
        const now = Date.now();
        turn.serverAccepted = true;
        if (turn.currentThought && !turn.currentThought.completedAtMs) {
          turn.currentThought.completedAtMs = now;
          turn.currentThought = null;
        }
        if (typeof upd.content?.text === "string" && upd.content.text.length > 0) {
          if (isSoftAgentErrorReply(upd.content.text)) {
            turn.currentMessage = null;
            turn.softError = {
              raw: upd.content.text.trim(),
              message: stripSoftErrorPrefix(upd.content.text) || upd.content.text.trim(),
              retryable: isSoftNetworkReply(upd.content.text),
              httpStatus: extractHttpStatusFromSoftError(upd.content.text),
            };
            return;
          }
          if (upd.content.text.trim()) turn.softError = null;
          if (!turn.firstTokenAt) turn.firstTokenAt = now;
          turn.lastTokenAt = now;
          if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = now;
          turn.stepLastTokenAt = now;
          turn.stepOutChars = (turn.stepOutChars || 0) + upd.content.text.length;
          if (!turn.currentMessage) {
            const seq = turn.nextAgentSeq || 0;
            turn.nextAgentSeq = seq + 1;
            turn.currentMessage = {
              id: `agent-${turn.turnId || now}-${seq}`,
              text: "",
              ts: now,
            };
            turn.timelineOrder.push({type: "agent", ref: turn.currentMessage});
          }
          turn.currentMessage.text += upd.content.text;
          turn.text += upd.content.text;
          activeItemId = turn.currentMessage.id;
        }
      } else if (upd.sessionUpdate === "tool_call" || upd.sessionUpdate === "tool_call_update") {
        const now = Date.now();
        turn.serverAccepted = true;
        const isStart = upd.sessionUpdate === "tool_call";
        const tid = String(upd.toolCallId || `anon-${turn.toolMap.size}`);
        if (!turn.metaToolIds) turn.metaToolIds = new Set();
        const isMetaTool = turn.metaToolIds.has(tid) || isAcpMetaToolName(upd.title);
        if (isMetaTool) {
          // 元工具（update_steps / update_focus / task_boundary）闭合当前思考与正文气泡避免跨步粘连，
          // 但绝不调用 commitTurnStep，确保单步断连重试时仍能完整回滚未提交思考。
          if (isStart) {
            if (turn.currentThought) {
              turn.currentThought.completedAtMs ||= now;
              turn.currentThought = null;
            }
            turn.currentMessage = null;
          }
          turn.metaToolIds.add(tid);
          recordTurnToolUpdate(turn, tid, upd, now);
          if (turn.focusText && normalizeAcpMetaToolName(turn.metaToolNames?.get(tid) || upd.title) === "update_focus") {
            notify("agent/event", {agentId: id, sessionId, kind: "acp-update", update: {sessionUpdate: "focus_update", focus: turn.focusText}});
          }
        } else {
          if (isStart) {
            if (turn.currentThought) {
              turn.currentThought.completedAtMs ||= now;
              turn.currentThought = null;
            }
            turn.currentMessage = null;
          }
          const st = String(upd.status || (isStart ? "in_progress" : "")).toLowerCase();
          if (isStart) {
            if (turn.activeTools.size === 0 && !turn.toolActiveSince) turn.toolActiveSince = now;
            turn.activeTools.add(tid);
          } else if (st === "completed" || st === "failed") {
            if (upd.toolCallId) turn.activeTools.delete(String(upd.toolCallId));
            else turn.activeTools.clear();
            if (turn.activeTools.size === 0 && turn.toolActiveSince > 0) {
              const deltaToolMs = Math.max(0, Date.now() - turn.toolActiveSince);
              turn.toolElapsedMs += deltaToolMs;
              turn.stepToolElapsedMs = (turn.stepToolElapsedMs || 0) + deltaToolMs;
              turn.toolActiveSince = 0;
              // 工具执行完毕后下一轮 LLM API 请求即将发出，更新步骤起始时间基准
              if (turn.awaitingNextStepStart) {
                turn.stepStartedAt = Date.now();
                turn.stepToolElapsedMs = 0;
                turn.awaitingNextStepStart = false;
              }
            }
          }
          // 记录工具调用轨迹、实时步骤与焦点状态，确保重开会话后完整还原时间线
          recordTurnToolUpdate(turn, tid, upd, now);
          commitTurnStep(turn);
          if (isStart && typeof turn.syncAgyDbUsageLive === "function") {
            void turn.syncAgyDbUsageLive();
          }
          if (!isStart && (st === "completed" || st === "failed") && typeof turn.scanBrainArtifacts === "function") {
            void turn.scanBrainArtifacts();
          }
        }
      } else if (upd.sessionUpdate === "plan") {
        recordTurnPlanUpdate(turn, upd);
        if (turn.planMap.size > 0) commitTurnStep(turn);
      } else if (upd.sessionUpdate === "usage_update" && typeof upd.used === "number") {
        const now = Date.now();
        turn.usageEnd = upd.used;
        if (typeof upd.size === "number" && upd.size > 0) turn.contextWindow = upd.size;
        // agy acp 每次模型 API 请求完成后都会下发一条 used > 0 的 usage_update，记录单步耗时/TTFT/上下文供逐请求入账
        // contextOnly 用于 pi/omp/opencode2 的轮内实时刷新，只更新上下文占用，不参与逐步骤入账，也不能作为本轮 token 基线
        if (upd.used > 0 && upd.contextOnly !== true) {
          if (turn.usageStart === null) turn.usageStart = upd.used;
          const sStart = turn.stepStartedAt || now;
          const wallMs = Math.max(1, now - sStart);
          const sToolMs = Math.min(wallMs, turn.stepToolElapsedMs || 0);
          const apiMs = Math.max(1, wallMs - sToolMs);
          const sFirst = turn.stepFirstTokenAt || 0;
          const sLast = turn.stepLastTokenAt || 0;
          const sTtft = sFirst > sStart ? Math.min(apiMs, Math.max(1, sFirst - sStart)) : 0;
          const sGenRaw = sFirst > 0 && sLast > sFirst ? (sLast - sFirst) : 0;
          const sGen = Math.max(0, Math.min(apiMs - sTtft, sGenRaw - Math.min(sGenRaw, sToolMs)));
          if (!Array.isArray(turn.llmSteps)) turn.llmSteps = [];
          const stepEntry = {
            endedAt: now,
            used: upd.used,
            contextWindow: typeof upd.size === "number" && upd.size > 0 ? upd.size : (turn.contextWindow || 0),
            apiMs,
            ttftMs: sTtft,
            genMs: sGen,
            streamed: sFirst > 0,
            outChars: turn.stepOutChars || 0,
            thoughtChars: turn.stepThoughtChars || 0,
          };
          const stepIdx = turn.llmSteps.length;
          turn.llmSteps.push(stepEntry);
          if (typeof turn.recordStepLive === "function") {
            void turn.recordStepLive(stepEntry, stepIdx);
          }
          turn.stepStartedAt = now;
          turn.stepFirstTokenAt = 0;
          turn.stepLastTokenAt = 0;
          turn.stepToolElapsedMs = 0;
          turn.stepOutChars = 0;
          turn.stepThoughtChars = 0;
          turn.awaitingNextStepStart = true;
        }
      }
      if (id === "omp" || id === "opencode2") probeLiveContextUsage(turn);
    }
    // Keep the persisted session metadata in sync so reopening a session still
    // exposes skill slash aliases without waiting for a fresh agent notification.
    if (upd?.sessionUpdate === "available_commands_update" && Array.isArray(upd.availableCommands)) {
      const liveRecord = sessions.get(key);
      if (liveRecord) {
        liveRecord.commands = upd.availableCommands;
        void saveSession(liveRecord).catch(() => {});
      }
    }
    // 将 ACP diff 块中庞大的整文件 oldText/newText 预计算为紧凑 unified diff 后再转发给前端，避免 Socket 传输与主线程卡顿；
    // 同时在首次观测到某文件 diff 时捕获写前检查点，使直接修改磁盘的 Agent 同样支持聊天页单文件一键撤回。
    let forwardEvt = activeItemId && upd ? {...evt, update: {...upd, itemId: activeItemId}} : evt;
    if (upd && (upd.sessionUpdate === "tool_call" || upd.sessionUpdate === "tool_call_update") && Array.isArray(upd.content) && upd.content.some(b => String(b?.type || "").toLowerCase() === "diff" && (b.oldText !== undefined || b.newText !== undefined) && !b.diff)) {
      if (turn && !turn.capturedCheckpoints) turn.capturedCheckpoints = new Set();
      const baseCwd = cwd || path.join(HOME, "workspace");
      const compactContent = upd.content.map(b => {
        if (String(b?.type || "").toLowerCase() !== "diff" || !b.path || b.diff) return b;
        const oldStr = String(b.oldText || "");
        const newStr = String(b.newText || "");
        const resolvedFile = path.resolve(baseCwd, String(b.path));
        const cpKey = `${upd.toolCallId || "diff"}:${resolvedFile}`;
        if ((resolvedFile === HOME || resolvedFile.startsWith(HOME + "/")) && (!turn || !turn.capturedCheckpoints.has(cpKey))) {
          if (turn) turn.capturedCheckpoints.add(cpKey);
          const existedBefore = b.oldText !== null && b.oldText !== undefined && !(oldStr === "" && newStr.length > 0 && String(b.kind || "").toLowerCase() === "add");
          captureFileCheckpoint(resolvedFile, {
            sessionId,
            originalContent: existedBefore ? oldStr : null,
          }).catch(() => {});
        }
        return {
          type: "diff",
          path: String(b.path),
          kind: !oldStr && newStr ? "add" : (oldStr && !newStr ? "delete" : "update"),
          diff: computeUnifiedDiff(b.path, oldStr, newStr),
        };
      });
      forwardEvt = {...evt, update: {...upd, content: compactContent}};
    }
    notify("agent/event", {...forwardEvt, agentId: id, sessionId, turnId: turn.turnId});
  };
  const autoAllowPermission = params => {
    if (launchOpts.bypassPermissions !== true) return null;
    const options = Array.isArray(params?.options) ? params.options : [];
    const allow = options.find(option => option.kind === "allow_always")
      || options.find(option => option.kind === "allow_once")
      || options.find(option => /allow|approve|accept|yes/i.test(String(option?.name || "")));
    if (allow?.optionId) return {outcome: {outcome: "selected", optionId: allow.optionId}};
    return {outcome: {outcome: "cancelled"}};
  };
  let drv;
  if (proto === "agy-stream-json") {
    drv = new AgyStreamJsonDriver({
      agentId: id,
      binary: antigravityInstallation.binary,
      env,
      cwd: cwd || path.join(HOME, "workspace"),
      launchOpts,
      providerInfo,
      onEvent,
    });
  } else if (proto === "acp") {
    drv = new AcpDriver({
      agentId: id,
      manifest: effectiveManifest,
      env,
      cwd: cwd || path.join(HOME, "workspace"),
      sessionId,
      onEvent,
      onPermissionRequest: async (turn, isCurrent, agentId, params) => {
        const auto = autoAllowPermission(params);
        if (auto) return auto;
        try {
          const decision = await askClient("agent/requestPermission", {...params, agentId, sessionId, turnId: turn?.turnId});
          return isCurrent() ? decision : {outcome: {outcome: "cancelled"}};
        } catch {
          return {outcome: {outcome: "cancelled"}};
        }
      },
      onUserInputRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestUserInput", {...params, agentId, sessionId, turnId: turn.turnId});
          if (!isCurrent()) return {cancelled: true, answers: {}};
          if (turn && Array.isArray(turn.timelineOrder)) {
            const entries = [];
            const answers = decision?.answers && typeof decision.answers === "object" ? decision.answers : {};
            const qs = Array.isArray(params?.questions) ? params.questions : [];
            for (const [qi, q] of qs.entries()) {
              const qid = String(q?.id || q?.question || `q_${qi}`);
              const label = String(q?.header || q?.question || q?.title || qid).slice(0, 60);
              const val = answers[qid];
              if (val != null) {
                entries.push({label, value: Array.isArray(val) ? val.join("、") : String(val)});
              }
            }
            if (!entries.length) {
              for (const [k, v] of Object.entries(answers)) {
                entries.push({label: k, value: Array.isArray(v) ? v.join("、") : String(v)});
              }
            }
            turn.timelineOrder.push({
              type: "receipt",
              ref: {
                id: `receipt-q-${Date.now()}`,
                kind: "question",
                title: decision?.cancelled ? "已跳过提问" : `已回答 ${entries.length || qs.length || 1} 项问题`,
                entries,
                status: decision?.cancelled ? "declined" : "completed",
                ts: Date.now(),
              },
            });
          }
          return decision;
        } catch {
          return {cancelled: true, answers: {}};
        }
      },
      onElicitationRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestElicitation", {...params, agentId, sessionId, turnId: turn.turnId});
          if (!isCurrent()) return {action: "decline"};
          if (turn && Array.isArray(turn.timelineOrder)) {
            const action = String(decision?.action || "decline");
            const content = decision?.content && typeof decision.content === "object" ? decision.content : {};
            const schemaProps = params?.requestedSchema?.properties || params?.requested_schema?.properties || params?.schema?.properties || {};
            const entries = Object.entries(content).map(([k, v]) => ({
              label: String(schemaProps[k]?.title || k).slice(0, 60),
              value: Array.isArray(v) ? v.join("、") : String(v),
            }));
            turn.timelineOrder.push({
              type: "receipt",
              ref: {
                id: `receipt-e-${Date.now()}`,
                kind: "elicitation",
                title: action === "accept"
                  ? (params?.serverName ? `已提交 ${params.serverName} 表单` : "已提交补充信息")
                  : "已拒绝补充信息",
                entries,
                status: action === "accept" ? "completed" : "declined",
                ts: Date.now(),
              },
            });
          }
          return decision;
        } catch {
          return {action: "decline"};
        }
      },
      onExit: () => {
        if (drivers.get(key) === drv && drv.driverGeneration === driverGeneration) stopSessionDriver(key);
      },
    });
  } else if (proto === "pi-rpc") {
    const piSessionDir = path.join(sessionsDirForAgent(id), ".pi-sessions");
    const resolvedBin = await resolveBinary(effectiveManifest);
    const piManifest = resolvedBin
      ? {...effectiveManifest, launch: {...effectiveManifest.launch, command: resolvedBin}}
      : effectiveManifest;
    drv = new PiRpcDriver({
      agentId: id,
      manifest: piManifest,
      env,
      cwd: cwd || path.join(HOME, "workspace"),
      sessionId,
      sessionDir: piSessionDir,
      providerInfo,
      gatewayConfig,
      onEvent,
      onPermissionRequest: async (turn, isCurrent, agentId, params) => {
        const auto = autoAllowPermission(params);
        if (auto) return auto;
        try {
          const decision = await askClient("agent/requestPermission", {...params, agentId, sessionId, turnId: turn?.turnId});
          return isCurrent() ? decision : {outcome: {outcome: "cancelled"}};
        } catch {
          return {outcome: {outcome: "cancelled"}};
        }
      },
      onUserInputRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestUserInput", {...params, agentId, sessionId, turnId: turn.turnId});
          return isCurrent() ? decision : {cancelled: true, answers: {}};
        } catch {
          return {cancelled: true, answers: {}};
        }
      },
      onExit: () => {
        if (drivers.get(key) === drv && drv.driverGeneration === driverGeneration) stopSessionDriver(key);
      },
    });
  } else {
    drv = new CliBridgeDriver({agentId: id, manifest: effectiveManifest, env, onEvent});
  }
  drv.driverGeneration = driverGeneration;
  const {onPermissionRequest, onUserInputRequest, onElicitationRequest} = drv;
  drv.bindTurn = turn => {
    const turnId = turn?.turnId;
    if (turn) turn.driverGeneration = driverGeneration;
    const isCurrent = () => turn && !turn.cancelled && !drv.closed &&
      drivers.get(key) === drv && drv.driverGeneration === driverGeneration &&
      activeTurns.get(key) === turn && turn.turnId === turnId && turn.driverGeneration === driverGeneration;
    drv.isCurrentTurn = isCurrent;
    drv.onEvent = evt => { if (isCurrent()) onEvent(turn, evt); };
    if (onPermissionRequest) drv.onPermissionRequest = (...args) => isCurrent()
      ? onPermissionRequest(turn, isCurrent, ...args) : {outcome: {outcome: "cancelled"}};
    if (onUserInputRequest) drv.onUserInputRequest = (...args) => isCurrent()
      ? onUserInputRequest(turn, isCurrent, ...args) : {cancelled: true, answers: {}};
    if (onElicitationRequest) drv.onElicitationRequest = (...args) => isCurrent()
      ? onElicitationRequest(turn, isCurrent, ...args) : {action: "decline"};
  };
  drv.bindTurn(activeTurns.get(key));
  drv._envKey = envKey;
  drv._sessionId = sessionId;
  drv._agyLogFile = agyLogFile;
  drv._forceHttp1 = forceHttp1;
  drivers.set(key, drv);
  ensureDriverIdleTimer();
  return drv;
}

// 按需低耗能空闲休眠定时器：仅在存在活跃 ACP 进程时挂载，全部退出后立即注销，实现空闲期 0Hz 零唤醒。
let driverIdleTimer = null;
let clientAttached = true;
let clientScreenOff = false;
let clientAppForeground = true;
function ensureDriverIdleTimer() {
  if (driverIdleTimer || drivers.size === 0) return;
  driverIdleTimer = setInterval(() => {
    if (drivers.size === 0) {
      clearInterval(driverIdleTimer);
      driverIdleTimer = null;
      return;
    }
    const now = Date.now();
    // 熄屏、切后台或离线时更积极释放空闲 ACP 子进程（缩短至 3 分钟），兼顾低耗能与 PRoot 进程数控制
    const effectiveIdleMs = (!clientAttached || clientScreenOff || !clientAppForeground) ? Math.min(IDLE_HIBERNATE_MS, 180_000) : IDLE_HIBERNATE_MS;
    for (const [key, drv] of drivers.entries()) {
      const busy = drv.activeProcs ? drv.activeProcs.size > 0 : (drv.pending && drv.pending.size > 0);
      const resumable = !drv.agentCapabilities || drv.agentCapabilities.loadSession === true;
      if (!busy && resumable && !busySessions.has(key) && !activeTurns.has(key) && now - (drv.lastActivity || 0) > effectiveIdleMs) {
        stopSessionDriver(key);
        notify("agents/hibernated", {agentId: drv.agentId, sessionId: drv._sessionId});
      }
    }
    if (drivers.size === 0 && driverIdleTimer) {
      clearInterval(driverIdleTimer);
      driverIdleTimer = null;
    }
  }, 60_000);
  driverIdleTimer.unref?.();
}

function resolveManifestOrNull(agentId) {
  validateAgentId(agentId);
  const m = manifests.get(agentId);
  if (m) return m;
  const plugDrv = pluginKernel?.drivers?.get(agentId);
  if (plugDrv && plugDrv.executable) {
    return {
      id: plugDrv.id,
      name: plugDrv.name,
      protocol: "plugin-driver",
      driverId: plugDrv.id,
      pluginId: plugDrv.pluginId,
      preinstalled: true,
      description: plugDrv.description || "",
    };
  }
  return null;
}

function requireManifest(agentId, actionLabel = "") {
  const m = resolveManifestOrNull(agentId);
  if (m) return m;
  const suffix = actionLabel ? `，无法${actionLabel}` : "";
  throw new Error(`Agent 或插件驱动「${agentId}」已卸载、停用或处于安全模式${suffix}（历史会话仍可浏览、导出或删除）`);
}

async function prepareNativeCli(cwd, options) {
  const {agentId, sessionId, model} = options;
  sessionFile(agentId, sessionId);
  const userEnv = await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "");
  if (isAgyEngine(agentId)) {
    const record = await loadStoredSession(agentId, sessionId);
    if (!record?.remoteSessionId) throw new Error("请先发送一条消息，待 Antigravity 保存会话后再打开原生 CLI");
    if ((options.provider?.id || null) !== (record.providerId || null)) throw new Error("会话配置已更新，请重新打开");
    const env = baseEnv(requireManifest(agentId), options.provider, networkConfig, userEnv, options.apiKey, sessionId);
    const mergedRecord = Array.isArray(options.additionalDirectories) && options.additionalDirectories.length
      ? {...record, additionalDirectories: [...new Set([...(record.additionalDirectories || []), ...options.additionalDirectories])]}
      : record;
    const {args, effectiveModel} = agyConversationArgs(mergedRecord, options.provider);
    if (options.provider?.id && !effectiveModel) throw new Error("请填写目标服务商的模型 ID");
    // 与 stream-json 驱动写入同一会话的 settings 文件，原生终端按相同的自定义模型键解析 --model。
    const settingsFile = options.provider?.id ? await writeAgyCustomSettings(options.provider, effectiveModel, sessionId, env.HOME || HOME) : null;
    const modelOptions = agyModelOptions(env, record.effort, Boolean(options.provider?.id));
    return {argv: [antigravityInstallation.binary, ...(settingsFile ? ["--settings", settingsFile] : []), ...args, ...modelOptions.args],
      env: modelOptions.env};
  }
  const env = baseEnv(null, null, networkConfig, userEnv);
  if (agentId === "codex") {
    const {binary} = await resolveCliInstallation(agentId);
    if (typeof options.wire !== "string" || !options.wire.trim()) throw new Error("Codex 服务商标识无效");
    env.CODEX_HOME = process.env.CODEX_HOME || path.join(HOME, ".codex");
    const args = [binary, "-c", "thread_unload_delay_secs=0", "-c", "model_provider=" + JSON.stringify(options.wire)];
    if (options.baseUrl) {
      const url = new URL(options.baseUrl);
      if (!/^(?:solbraid|galiais_[a-z0-9_-]+)$/i.test(options.wire) || url.protocol !== "http:" ||
          url.hostname !== "127.0.0.1" || !url.port || url.username || url.password || url.search || url.hash ||
          !/^\/openai-responses\/[a-z0-9_-]+\/sid\/[a-f0-9-]+$/i.test(url.pathname)) throw new Error("Codex 会话网关地址无效");
      args.push("-c", "model_providers." + options.wire + ".base_url=" + JSON.stringify(url.href));
    }
    if (options.approvalPolicy) args.push("--ask-for-approval", options.approvalPolicy);
    if (model) args.push("--model", model);
    args.push("resume", sessionId);
    return {argv: args, env};
  }
  if (agentId === "claude") {
    const {binary} = await resolveCliInstallation(agentId);
    applyClaudeProviderEnv(env, options, sessionId);
    env.DISABLE_AUTOUPDATER = "1";
    const args = [binary, options.resume ? "--resume" : "--session-id", sessionId];
    if (model) args.push("--model", model);
    if (options.permissionMode) args.push("--permission-mode", options.permissionMode);
    if (options.effort) args.push("--effort", options.effort);
    return {argv: args, env};
  }
  if (isPiEngine(agentId)) {
    const m = requireManifest(agentId);
    const bin = await resolveBinary(m);
    if (!bin) throw new Error("Pi CLI 尚未安装，请先在「Agent 管理 → Pi」点击一键安装");
    const piEnv = baseEnv(m, options.provider || null, networkConfig, userEnv, options.apiKey || null, sessionId);
    const record = await loadStoredSession(agentId, sessionId).catch(() => null);
    const args = [bin];
    if (record?.remoteSessionId && record.remoteSessionId.endsWith(".jsonl")) {
      args.push("--session", record.remoteSessionId);
    }
    if (model) args.push("--model", model);
    return {argv: args, env: piEnv};
  }
  const binary = await resolveBinary(requireManifest(agentId));
  if (!binary) throw new Error("此 Agent 没有可用的原生 CLI");
  return {argv: [binary], env};
}

const devTools = createDevToolsHub({
  home: HOME, baseEnv, notify, prepareSshPtyLaunch: envSsh.prepareSshPtyLaunch,
  preparePtyEnv: async cwd => baseEnv(null, null, networkConfig, await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "")),
});

const pluginKernel = new PluginKernel({home: HOME, onNotify: notify});
const accountPoolStore = new AccountPoolStore({home: HOME});
const agyHiddenRouter = new AgyHiddenModelRouter({
  home: HOME,
  onTierDetected: (info) => {
    try {
      const live = inspectLiveAgentCredential("antigravity", HOME);
      if (!live.exists || !info?.tier) return;
      const res = accountPoolStore.updateAccountTier("antigravity", info.tier, null, {expectedCredHash: live.credHash});
      if (res?.changed) {
        notify("accounts/changed", {
          agentId: "antigravity",
          activeKey: res.key || null,
          tier: res.tier || null,
          reason: "tier_detected",
          t: Date.now(),
        });
      }
    } catch {}
  },
});
let pluginControlServer = null;

function isHiddenRouterEnabled() {
  const pluginSnap = pluginKernel.snapshot?.()?.plugins?.find?.(p => p.id === AGY_HIDDEN_PLUGIN_ID);
  if (pluginSnap && pluginSnap.enabled === false) return false;
  return Boolean(agyHiddenRouter.getConfig().enabled);
}

function mergeHiddenModelsIntoRawList(rawList) {
  const base = Array.isArray(rawList) ? [...rawList] : [];
  if (!isHiddenRouterEnabled()) return base;
  const existingIds = new Set(base.map(m => String(m?.modelId || m?.id || "").trim().toLowerCase()));
  for (const hm of AGY_HIDDEN_OFFICIAL_MODELS) {
    if (!existingIds.has(hm.id.toLowerCase())) {
      base.push({modelId: hm.id, name: hm.name, hiddenOfficial: true, badge: hm.badge});
    }
  }
  return base;
}

registerBuiltinHostPlugins(pluginKernel, {
  agentRuntime: {
    listManifests: () => [...manifests.keys()],
    activeSessionCount: () => sessions.size,
  },
  selfEvolution: {
    getControlInfo: () => pluginControlServer ? {socketPath: pluginControlServer.socketPath} : null,
    listSnapshots: id => pluginKernel.listSourceSnapshots(id),
    getSelfBuildConfig: () => pluginKernel.getSelfBuildConfig(),
  },
  usageLedger,
  extSync,
  devTools,
  envSsh,
  worktreeMgr,
  agyHiddenRouter,
});

const DELEGATE_MCP_SCRIPT = "/opt/galiais-codex/android/delegate-mcp.mjs";
const hubDelegateTokenMap = new Map(); // token -> {agentId, sessionId, cwd}
const delegationJobs = new Map(); // jobId -> {jobId, token, parentKey, sourceAgent, sourceSessionId, targetAgent, description, model, effort, resumeSessionId, status, startedAt, finishedAt, ok, text, ownerPid, externalOwner, waiters: Set}
const MAX_STORED_DELEGATION_JOBS = 64;
const MAX_STORED_DELEGATION_TEXT_CHARS = 256_000;
const DELEGATION_JOBS_FILE = path.join(HOME, ".galiais", "run", "delegation-jobs.json");
let delegationJobsLoaded = false;
let delegationPersistTail = Promise.resolve();
let hubDelegateSockPath = null;
let hubDelegateServer = null;
let hubDelegateOpening = null;

function isPidAlive(pid) {
  const n = Number(pid);
  if (!Number.isInteger(n) || n <= 1) return false;
  try {
    process.kill(n, 0);
    return true;
  } catch (err) {
    return err?.code === "EPERM";
  }
}

function parseDelegationParentKey(parentKey, fallbackAgent = "", fallbackSessionId = "") {
  const raw = String(parentKey || "").trim();
  const idx = raw.indexOf(":");
  const parsedAgent = idx > 0 ? raw.slice(0, idx) : "";
  const parsedSession = idx > 0 ? raw.slice(idx + 1) : "";
  return {
    sourceAgent: String(fallbackAgent || parsedAgent || "").trim() || null,
    sourceSessionId: String(fallbackSessionId || parsedSession || "").trim() || null,
  };
}

function schedulePersistDelegationJobs() {
  delegationPersistTail = delegationPersistTail.then(async () => {
    try {
      const dir = path.dirname(DELEGATION_JOBS_FILE);
      await fs.mkdir(dir, {recursive: true, mode: 0o700});
      const snapshot = {
        version: 1,
        updatedAt: Date.now(),
        jobs: [...delegationJobs.values()]
          .sort((a, b) => b.startedAt - a.startedAt)
          .slice(0, MAX_STORED_DELEGATION_JOBS)
          .map(j => ({
            jobId: j.jobId,
            token: j.token || "",
            parentKey: j.parentKey || "",
            sourceAgent: j.sourceAgent || "",
            sourceSessionId: j.sourceSessionId || "",
            targetAgent: j.targetAgent || "",
            description: j.description || "",
            model: j.model || "",
            effort: j.effort || "",
            resumeSessionId: j.resumeSessionId || "",
            status: j.status,
            startedAt: j.startedAt,
            finishedAt: j.finishedAt,
            ok: j.ok === true,
            text: typeof j.text === "string" ? j.text.slice(0, MAX_STORED_DELEGATION_TEXT_CHARS) : "",
            ownerPid: j.ownerPid || process.pid,
            externalOwner: j.externalOwner === true,
          })),
      };
      const tmp = `${DELEGATION_JOBS_FILE}.${process.pid}.${randomBytes(4).toString("hex")}.tmp`;
      await fs.writeFile(tmp, JSON.stringify(snapshot), {encoding: "utf8", mode: 0o600});
      await fs.rename(tmp, DELEGATION_JOBS_FILE);
    } catch {}
  });
}

async function loadPersistedDelegationJobs() {
  if (delegationJobsLoaded) return;
  delegationJobsLoaded = true;
  try {
    const raw = await fs.readFile(DELEGATION_JOBS_FILE, "utf8");
    const parsed = JSON.parse(raw);
    const list = Array.isArray(parsed?.jobs) ? parsed.jobs : [];
    const now = Date.now();
    let dirty = false;
    for (const item of list) {
      if (!item || typeof item !== "object") continue;
      const jobId = String(item.jobId || "").trim();
      if (!jobId || delegationJobs.has(jobId)) continue;
      let status = item.status === "completed" || item.status === "failed" || item.status === "running"
        ? item.status
        : "failed";
      let ok = item.ok === true;
      let text = typeof item.text === "string" ? item.text.slice(0, MAX_STORED_DELEGATION_TEXT_CHARS) : "";
      let finishedAt = Number.isFinite(Number(item.finishedAt)) ? Number(item.finishedAt) : null;
      const ownerPid = Number.isInteger(Number(item.ownerPid)) ? Number(item.ownerPid) : null;
      if (status === "running") {
        const externalAlive = ownerPid && ownerPid !== process.pid && item.externalOwner === true && isPidAlive(ownerPid);
        if (!externalAlive) {
          status = "failed";
          ok = false;
          finishedAt = finishedAt || now;
          if (!text) text = "原 Agent Hub 进程已重启，委派任务未完成";
          dirty = true;
        }
      }
      const {sourceAgent, sourceSessionId} = parseDelegationParentKey(item.parentKey, item.sourceAgent, item.sourceSessionId);
      delegationJobs.set(jobId, {
        jobId,
        token: String(item.token || ""),
        parentKey: String(item.parentKey || (sourceAgent && sourceSessionId ? `${sourceAgent}:${sourceSessionId}` : "")),
        sourceAgent: sourceAgent || "",
        sourceSessionId: sourceSessionId || "",
        targetAgent: String(item.targetAgent || ""),
        description: String(item.description || ""),
        model: String(item.model || ""),
        effort: String(item.effort || ""),
        resumeSessionId: String(item.resumeSessionId || ""),
        status,
        startedAt: Number.isFinite(Number(item.startedAt)) ? Number(item.startedAt) : now,
        finishedAt,
        ok,
        text,
        ownerPid,
        externalOwner: item.externalOwner === true,
        waiters: new Set(),
      });
    }
    pruneDelegationJobs();
    if (dirty) schedulePersistDelegationJobs();
  } catch {}
}

function pruneDelegationJobs() {
  if (delegationJobs.size <= MAX_STORED_DELEGATION_JOBS) return;
  const finished = [...delegationJobs.values()]
    .filter(j => j.status !== "running")
    .sort((a, b) => (a.finishedAt || a.startedAt) - (b.finishedAt || b.startedAt));
  while (delegationJobs.size > MAX_STORED_DELEGATION_JOBS && finished.length > 0) {
    const oldest = finished.shift();
    if (oldest) delegationJobs.delete(oldest.jobId);
  }
}

function summarizeDelegationJob(job, {includeText = true, callerToken = ""} = {}) {
  const now = Date.now();
  const elapsedMs = Math.max(0, (job.finishedAt || now) - job.startedAt);
  const {sourceAgent, sourceSessionId} = parseDelegationParentKey(job.parentKey, job.sourceAgent, job.sourceSessionId);
  return {
    jobId: job.jobId,
    status: job.status,
    sourceAgent,
    sourceSessionId,
    targetAgent: job.targetAgent || "inherit",
    description: job.description || null,
    model: job.model || null,
    effort: job.effort || null,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    elapsedMs,
    ...(callerToken ? {sameSession: Boolean(job.token && job.token === callerToken)} : {}),
    ...(job.status !== "running" ? {ok: job.ok === true} : {}),
    ...(includeText && job.status !== "running" ? {text: job.text || ""} : {}),
  };
}

function recordExternalDelegationJob(params = {}) {
  const jobId = String(params.jobId || params.job_id || "").trim();
  if (!jobId || !/^[a-zA-Z0-9._:-]{1,128}$/.test(jobId)) {
    throw new Error("Invalid delegation jobId");
  }
  const existing = delegationJobs.get(jobId);
  const now = Date.now();
  const rawStatus = String(params.status || existing?.status || "running").trim().toLowerCase();
  const status = rawStatus === "completed" || rawStatus === "failed" || rawStatus === "running" ? rawStatus : "running";
  const sourceAgent = String(params.sourceAgent || existing?.sourceAgent || "").trim().toLowerCase().slice(0, 48);
  const sourceSessionId = String(params.sourceSessionId || existing?.sourceSessionId || "").trim().slice(0, 128);
  const parentKey = String(params.parentKey || existing?.parentKey || (sourceAgent && sourceSessionId ? `${sourceAgent}:${sourceSessionId}` : sourceAgent)).trim();
  const startedAt = Number.isFinite(Number(params.startedAt)) ? Number(params.startedAt) : (existing?.startedAt || now);
  const finishedAt = status === "running"
    ? null
    : (Number.isFinite(Number(params.finishedAt)) ? Number(params.finishedAt) : (existing?.finishedAt || now));
  const text = params.text !== undefined
    ? String(params.text ?? "").slice(0, MAX_STORED_DELEGATION_TEXT_CHARS)
    : (existing?.text || "");
  const ok = status === "running" ? false : (params.ok !== undefined ? params.ok === true : status === "completed");
  const ownerPid = Number.isInteger(Number(params.ownerPid)) ? Number(params.ownerPid) : (existing?.ownerPid || null);
  const job = existing || {
    jobId,
    token: "",
    parentKey,
    sourceAgent,
    sourceSessionId,
    targetAgent: "",
    description: "",
    model: "",
    effort: "",
    resumeSessionId: "",
    status: "running",
    startedAt,
    finishedAt: null,
    ok: false,
    text: "",
    ownerPid,
    externalOwner: true,
    waiters: new Set(),
  };
  job.parentKey = parentKey;
  job.sourceAgent = sourceAgent;
  job.sourceSessionId = sourceSessionId;
  if (params.targetAgent !== undefined) job.targetAgent = String(params.targetAgent || "").trim().toLowerCase().slice(0, 48);
  if (params.description !== undefined) job.description = String(params.description || "").trim().slice(0, 120);
  if (params.model !== undefined) job.model = String(params.model || "").trim().slice(0, 120);
  if (params.effort !== undefined) job.effort = String(params.effort || "").trim().toLowerCase().slice(0, 16);
  if (params.resumeSessionId !== undefined) job.resumeSessionId = String(params.resumeSessionId || "").trim().slice(0, 128);
  job.startedAt = startedAt;
  job.status = status;
  job.finishedAt = finishedAt;
  job.ok = ok;
  job.text = text;
  if (ownerPid) job.ownerPid = ownerPid;
  job.externalOwner = true;
  delegationJobs.set(jobId, job);
  if (status !== "running" && job.waiters.size > 0) {
    for (const resolveWaiter of job.waiters) resolveWaiter();
    job.waiters.clear();
  }
  pruneDelegationJobs();
  schedulePersistDelegationJobs();
  return job;
}

function validateAndResolveDelegateRequest(req, {allowUntokenized = false} = {}) {
  let ctx = null;
  if (typeof req.token === "string" && req.token.trim()) {
    ctx = hubDelegateTokenMap.get(req.token.trim()) || null;
    if (!ctx) throw new Error("委派会话令牌无效或会话已关闭");
  } else if (typeof req.delegateToken === "string" && req.delegateToken.trim()) {
    ctx = hubDelegateTokenMap.get(req.delegateToken.trim()) || null;
    if (!ctx) throw new Error("委派会话令牌无效或会话已关闭");
  } else if (allowUntokenized) {
    const fromAgent = typeof req.fromAgent === "string" && /^[a-z0-9_-]{1,48}$/i.test(req.fromAgent.trim())
      ? req.fromAgent.trim().toLowerCase()
      : "antigravity";
    const sid = typeof req.sessionId === "string" && req.sessionId.trim() ? req.sessionId.trim() : "";
    if (sid) {
      const rec = sessions.get(`${fromAgent}:${sid}`);
      if (rec && rec.allowDelegation === false) throw new Error("当前会话未开启跨 Agent 委派权限");
    }
    const cwd = typeof req.cwd === "string" && path.isAbsolute(req.cwd.trim()) ? req.cwd.trim() : path.join(HOME, "workspace");
    ctx = {agentId: fromAgent, sessionId: sid || `cli-${process.pid}`, cwd};
  } else {
    throw new Error("Invalid delegation request");
  }
  if (typeof req.task !== "string" || !req.task.trim() || req.task.length > 100_000) {
    throw new Error("Invalid delegation request");
  }
  const rawTarget = typeof req.targetAgent === "string" ? req.targetAgent.trim().toLowerCase() : "";
  if ((req.targetAgent != null && typeof req.targetAgent !== "string") || (rawTarget && !/^[a-z0-9_-]{1,48}$/.test(rawTarget))) {
    throw new Error("Invalid agent_id");
  }
  const targetAgent = rawTarget === "inherit" || rawTarget === "self" ? "" : rawTarget;
  const description = typeof req.description === "string" && req.description.trim() ? req.description.trim().slice(0, 120) : undefined;
  const model = typeof req.model === "string" && req.model.trim() ? req.model.trim().slice(0, 120) : undefined;
  const effort = typeof req.effort === "string" && req.effort.trim() ? req.effort.trim().slice(0, 48) : undefined;
  const rawTier = typeof req.serviceTier === "string" ? req.serviceTier : (typeof req.service_tier === "string" ? req.service_tier : "");
  const serviceTier = rawTier.trim() ? rawTier.trim().slice(0, 48) : undefined;
  const resumeSessionId = typeof req.resumeSessionId === "string" && req.resumeSessionId.trim() ? req.resumeSessionId.trim().slice(0, 128) : undefined;
  return {
    ctx,
    token: String(req.token || req.delegateToken || "").trim(),
    delegateParams: {
      agentId: ctx.agentId,
      sessionId: ctx.sessionId,
      ...(targetAgent ? {targetAgent} : {}),
      task: req.task,
      cwd: (typeof req.cwd === "string" && path.isAbsolute(req.cwd.trim())) ? req.cwd.trim() : ctx.cwd,
      ...(description ? {description} : {}),
      ...(model ? {model} : {}),
      ...(effort ? {effort} : {}),
      ...(serviceTier ? {serviceTier} : {}),
      ...(resumeSessionId ? {resumeSessionId} : {}),
    },
  };
}

function startDelegationJob(req, options = {}) {
  const {ctx, token, delegateParams} = validateAndResolveDelegateRequest(req, options);
  const jobId = `del-${randomBytes(6).toString("hex")}`;
  const parentKey = `${ctx.agentId}:${ctx.sessionId}`;
  const job = {
    jobId,
    token,
    parentKey,
    sourceAgent: ctx.agentId || "",
    sourceSessionId: ctx.sessionId || "",
    targetAgent: delegateParams.targetAgent || "",
    description: delegateParams.description || "",
    model: delegateParams.model || "",
    effort: delegateParams.effort || "",
    serviceTier: delegateParams.serviceTier || "",
    resumeSessionId: delegateParams.resumeSessionId || "",
    status: "running",
    startedAt: Date.now(),
    finishedAt: null,
    ok: false,
    text: "",
    ownerPid: process.pid,
    externalOwner: false,
    waiters: new Set(),
  };
  delegationJobs.set(jobId, job);
  pruneDelegationJobs();
  schedulePersistDelegationJobs();

  const activeDrv = drivers.get(parentKey);
  if (activeDrv && typeof activeDrv.activeClientRequests === "number") activeDrv.activeClientRequests++;
  Promise.resolve()
    .then(() => askClient("agent/delegate", delegateParams, 0))
    .then(
      res => {
        job.ok = res?.ok === true;
        job.text = String(res?.text ?? "").slice(0, MAX_STORED_DELEGATION_TEXT_CHARS);
        job.status = job.ok ? "completed" : "failed";
      },
      err => {
        job.ok = false;
        job.text = String(err?.message || err).slice(0, MAX_STORED_DELEGATION_TEXT_CHARS);
        job.status = "failed";
      },
    )
    .finally(() => {
      job.finishedAt = Date.now();
      if (activeDrv && typeof activeDrv.activeClientRequests === "number") {
        activeDrv.activeClientRequests = Math.max(0, activeDrv.activeClientRequests - 1);
        activeDrv.touchPromptWatchers?.("");
      }
      for (const resolveWaiter of job.waiters) resolveWaiter();
      job.waiters.clear();
      pruneDelegationJobs();
      schedulePersistDelegationJobs();
    });
  return job;
}

function waitForDelegationJob(jobId, timeoutMs = 0, callerToken = "") {
  const job = delegationJobs.get(String(jobId || "").trim());
  if (!job) throw new Error(`未找到委派任务：${jobId}`);
  if (job.status !== "running") return Promise.resolve(summarizeDelegationJob(job, {includeText: true, callerToken}));
  return new Promise(resolve => {
    let timer = null;
    const onDone = () => {
      if (timer) clearTimeout(timer);
      job.waiters.delete(onDone);
      resolve(summarizeDelegationJob(job, {includeText: true, callerToken}));
    };
    job.waiters.add(onDone);
    if (typeof timeoutMs === "number" && Number.isFinite(timeoutMs) && timeoutMs > 0) {
      timer = setTimeout(() => {
        job.waiters.delete(onDone);
        resolve({...summarizeDelegationJob(job, {includeText: false, callerToken}), timedOut: true});
      }, timeoutMs);
    }
  });
}

async function handleUnifiedDelegateAction(action, params = {}) {
  await loadPersistedDelegationJobs();
  const callerToken = String(params.delegateToken || params.token || "").trim();
  if (action === "delegateRecord") {
    const job = recordExternalDelegationJob(params);
    return summarizeDelegationJob(job, {includeText: false, callerToken});
  }
  if (action === "delegateStart") {
    const job = startDelegationJob(params, {allowUntokenized: true});
    return summarizeDelegationJob(job, {includeText: false, callerToken});
  }
  if (action === "delegateRun") {
    const job = startDelegationJob(params, {allowUntokenized: true});
    return await waitForDelegationJob(job.jobId, 0, job.token);
  }
  if (action === "delegateWait") {
    const rawSec = Number(params.timeoutSec ?? params.timeout_sec);
    const rawMs = Number(params.timeoutMs);
    const timeoutMs = Number.isFinite(rawMs) && rawMs > 0
      ? rawMs
      : (Number.isFinite(rawSec) && rawSec > 0 ? Math.round(rawSec * 1000) : 0);
    return await waitForDelegationJob(params.jobId || params.job_id, timeoutMs, callerToken);
  }
  if (action === "delegateStatus") {
    const jobId = String(params.jobId || params.job_id || "").trim();
    const job = delegationJobs.get(jobId);
    if (!job) throw new Error(`未找到委派任务：${jobId}`);
    return summarizeDelegationJob(job, {includeText: true, callerToken});
  }
  if (action === "delegateList") {
    const onlyCurrentSession = params.onlyCurrentSession === true || params.mine === true;
    const filterAgent = String(params.agent || params.sourceAgent || "").trim().toLowerCase();
    const filterStatus = String(params.status || "").trim().toLowerCase();
    const jobs = [...delegationJobs.values()]
      .filter(j => {
        if (onlyCurrentSession && callerToken && j.token && j.token !== callerToken) return false;
        if (filterAgent) {
          const {sourceAgent} = parseDelegationParentKey(j.parentKey, j.sourceAgent, j.sourceSessionId);
          const src = String(sourceAgent || "").toLowerCase();
          const tgt = String(j.targetAgent || "").toLowerCase();
          if (src !== filterAgent && tgt !== filterAgent) return false;
        }
        if (filterStatus && String(j.status || "").toLowerCase() !== filterStatus) return false;
        return true;
      })
      .sort((a, b) => b.startedAt - a.startedAt)
      .slice(0, MAX_STORED_DELEGATION_JOBS)
      .map(j => summarizeDelegationJob(j, {includeText: false, callerToken}));
    return {jobs, runningCount: jobs.filter(j => j.status === "running").length};
  }
  if (action === "delegateCancel") {
    const jobId = String(params.jobId || params.job_id || "").trim();
    const job = delegationJobs.get(jobId);
    if (!job) throw new Error(`未找到委派任务：${jobId}`);
    return {
      ...summarizeDelegationJob(job, {includeText: false, callerToken}),
      note: job.status === "running" ? "请在宿主子代理面板或停止父回合以中止运行中的子代理" : "任务已结束",
    };
  }
  throw new Error(`未知委派控制动作：${action}`);
}

async function handleUnifiedSessionControl(action, params = {}) {
  if (action === "sessionList") {
    return await listCrossEngineSessions({
      home: HOME,
      engine: params.engine || params.agent || "",
      query: params.query || "",
      limit: params.limit,
      liveHubSessions: sessions,
    });
  }
  if (action === "sessionRead") {
    return await readCrossEngineSession({
      home: HOME,
      ref: params.ref || params.link || params.sessionLink || "",
      engine: params.engine || params.agent || "",
      sessionId: params.sessionId || params.id || "",
      tail: params.tail,
      offset: params.offset,
      limit: params.limit,
      maxChars: params.maxChars ?? params.max_chars,
      includeTools: params.includeTools === true || params.include_tools === true,
      includeThoughts: params.includeThoughts === true || params.include_thoughts === true,
      query: params.query || "",
      liveHubSessions: sessions,
    });
  }
  throw new Error(`未知会话控制动作：${action}`);
}

function ensureHubDelegateServer() {
  if (hubDelegateServer && hubDelegateSockPath) return Promise.resolve(hubDelegateSockPath);
  if (!hubDelegateOpening) hubDelegateOpening = startHubDelegateServer().finally(() => { hubDelegateOpening = null; });
  return hubDelegateOpening;
}

async function startHubDelegateServer() {
  const runDir = path.join(HOME, ".galiais", "run");
  await fs.mkdir(runDir, {recursive: true, mode: 0o700});
  try { await fs.chmod(runDir, 0o700); } catch {}
  const preferred = path.join(runDir, `delegate-${process.pid}.sock`);
  hubDelegateSockPath = Buffer.byteLength(preferred, "utf8") <= 96
    ? preferred
    : `/tmp/galiais-hub-del-${process.pid}.sock`;
  await fs.rm(hubDelegateSockPath, {force: true}).catch(() => {});
  const srv = net.createServer(conn => {
    let buf = "";
    conn.setEncoding("utf8");
    conn.on("error", () => {});
    conn.on("data", chunk => {
      buf += chunk;
      if (Buffer.byteLength(buf, "utf8") > 256 * 1024) { conn.destroy(); return; }
      const nl = buf.indexOf("\n");
      if (nl < 0) return;
      let req;
      try { req = JSON.parse(buf.slice(0, nl)); } catch { conn.destroy(); return; }
      buf = "";
      const reply = v => { if (!conn.destroyed) conn.end(JSON.stringify(v) + "\n"); };
      const op = typeof req.op === "string" ? req.op : "run";
      if (op === "start" || op === "wait" || op === "status" || op === "list") {
        const tok = String(req.token || "").trim();
        if (op === "start" && (!tok || !hubDelegateTokenMap.has(tok))) {
          reply({ok: false, text: "Invalid delegation request"});
          return;
        }
        const actionMap = {start: "delegateStart", wait: "delegateWait", status: "delegateStatus", list: "delegateList"};
        Promise.resolve()
          .then(() => handleUnifiedDelegateAction(actionMap[op], req))
          .then(data => reply({ok: true, data, text: typeof data?.text === "string" ? data.text : JSON.stringify(data, null, 2)}))
          .catch(err => reply({ok: false, text: err?.message || String(err)}));
        return;
      }
      let job;
      try {
        job = startDelegationJob(req, {allowUntokenized: false});
      } catch (err) {
        reply({ok: false, text: err?.message || "Invalid delegation request"});
        return;
      }
      waitForDelegationJob(job.jobId, 0, job.token)
        .then(res => reply({ok: res.ok === true, text: res.text || "", jobId: res.jobId}))
        .catch(err => reply({ok: false, text: err?.message || String(err)}));
    });
  });
  await new Promise((resolve, reject) => { srv.once("error", reject); srv.listen(hubDelegateSockPath, resolve); });
  try { await fs.chmod(hubDelegateSockPath, 0o600); }
  catch (error) { srv.close(); throw error; }
  hubDelegateServer = srv;
  return hubDelegateSockPath;
}

function ensureSessionDelegateToken(agentId, sessionId, cwd) {
  for (const [existingToken, context] of hubDelegateTokenMap) {
    if (context.agentId === agentId && context.sessionId === sessionId) {
      context.cwd = cwd || context.cwd;
      return existingToken;
    }
  }
  const tok = randomBytes(24).toString("hex");
  hubDelegateTokenMap.set(tok, {agentId, sessionId, cwd: cwd || path.join(HOME, "workspace")});
  return tok;
}

async function mcpServersForSession(agentId, sessionId, cwd, allowDelegation) {
  const list = [];
  if (agentId === "pi") {
    // 每次新建/恢复 Pi 会话前刷新原生 mcp.json；undefined 的网页配置保留上次写入。
    await extSync.syncPiMcpConfig({cwd, agentDir: piAgentDirectory()}).catch(error => {
      console.warn(`[agent-hub] Pi MCP 配置同步失败：${error?.message || error}`);
    });
  }
  const builtinMode = await extSync.readBuiltinMcpMode().catch(() => "native");
  try {
    let managed = await extSync.loadMcpServersForAcp(agentId, cwd);
    // Antigravity 已自动读取 ~/.gemini/config/mcp_config.json，去除全局重复项避免每次会话重复预热同名 stdio MCP 进程
    if (isAgyEngine(agentId) && Array.isArray(managed) && managed.length) {
      const agyMcpPath = path.join(geminiDirForAgent(agentId), "config", "mcp_config.json");
      const rawCfg = await fs.readFile(agyMcpPath, "utf8").then(JSON.parse).catch(() => null);
      const globalNames = rawCfg?.mcpServers && typeof rawCfg.mcpServers === "object" ? Object.keys(rawCfg.mcpServers) : [];
      managed = filterDuplicateAcpMcpServers(managed, globalNames);
    }
    if (Array.isArray(managed) && managed.length) {
      managed = [...managed].sort((a, b) => String(a?.name || "").localeCompare(String(b?.name || "")));
      list.push(...managed);
    }
  } catch {}
  if (!allowDelegation) {
    for (const [token, context] of hubDelegateTokenMap) {
      if (context.agentId === agentId && context.sessionId === sessionId) hubDelegateTokenMap.delete(token);
    }
    return list;
  }
  const tok = ensureSessionDelegateToken(agentId, sessionId, cwd);
  // 原生模式下不向 ACP 注入 stdio `galiais` 子进程（直接由原生 `solbraid delegate` CLI 走统一控制总线，无 3m0s MCP 超时）；
  // 仅 compat 兼容模式按需挂载重构后的 delegate-mcp.mjs（含异步 start/wait/status/list）。
  if (builtinMode !== "compat") return list;
  const sock = await ensureHubDelegateServer();
  list.push({
    name: "galiais",
    command: process.execPath,
    args: [DELEGATE_MCP_SCRIPT],
    env: [
      {name: "GALIAIS_DELEGATE_SOCKET", value: sock},
      {name: "GALIAIS_DELEGATE_TOKEN", value: tok},
    ],
  });
  return list;
}

const replayingSessions = new Set();

function missingNativeConversation(message) {
  if (/\b(?:token|credentials?|authentication|authorization)\b/i.test(message)) return false;
  const detail = message.replace(/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/gi, "")
    .replace(/[\s:"'\x60]+/g, " ");
  return /\b(?:unknown|invalid|no such) (?:session|conversation|trajectory)\b|\b(?:session|conversation|trajectory)(?: (?:with )?id)? (?:was |is )?(?:not found|does not exist|expired)\b/i.test(detail);
}

function setRecordRemoteSessionId(record, nextId) {
  if (!record || typeof record !== "object") return;
  const prev = String(record.remoteSessionId || "").trim();
  const next = nextId == null ? null : (String(nextId).trim() || null);
  if (prev && prev !== next) {
    const hist = Array.isArray(record.previousRemoteSessionIds) ? record.previousRemoteSessionIds.map(x => String(x || "").trim()).filter(Boolean) : [];
    const dedup = [prev, ...hist.filter(x => x !== prev && x !== next)].slice(0, 12);
    record.previousRemoteSessionIds = dedup;
  }
  record.remoteSessionId = next;
}

async function attachAcpSession(driver, record, options = {}) {
  // Pi reads mcp.json once at process start, so refresh it before the RPC child spawns.
  if (record.agentId === "pi") {
    await extSync.syncPiMcpConfig({
      cwd: record.cwd || path.join(HOME, "workspace"),
      agentDir: piAgentDirectory(),
    }).catch(error => console.warn(`[agent-hub] Pi MCP 配置同步失败：${error?.message || error}`));
  }
  await driver.start({resumeSessionId: record.remoteSessionId || null});
  if (driver._attachedSessionId === record.remoteSessionId && record.remoteSessionId) {
    const needAttachReconcile = Boolean(record.accountSyncRequired === true);
    const catalogMissing = isAgyEngine(record.agentId) && driver._modelCatalogLoaded === false;
    if (!needAttachReconcile && !catalogMissing) {
      if (record._pendingModelSync === true && record.model) {
        const concrete = isAgyEngine(record.agentId) && !record.providerId
          ? resolveAgyConcreteModel(record.model, record.effort, null, record.availableModels)
          : record.model;
        const targetModel = concrete || record.model;
        let syncErr = null;
        const setOk = typeof driver.setModel === "function"
          ? await driver.setModel(record.remoteSessionId, targetModel).then(() => true, (err) => { syncErr = err; return false; })
          : false;
        if (syncErr?.code === -32002) {
          driver._attachedSessionId = null;
        } else if (setOk) {
          delete record._pendingModelSync;
          const targetSplit = isAgyEngine(record.agentId) ? splitAgyModelEffort(targetModel) : null;
          if (Array.isArray(record.configOptions) && record.configOptions.length) {
            record.configOptions = updateConfigOptionValues(record.configOptions, {
              model: targetSplit?.baseId || record.model,
              ...(targetSplit?.effort ? {thought_level: targetSplit.effort} : {}),
            });
          }
          await saveSession(record).catch(() => {});
          return;
        } else if (typeof driver.setConfigOption === "function") {
          const fallbackVal = isAgyEngine(record.agentId) ? (splitAgyModelEffort(targetModel).baseId || record.model) : targetModel;
          const cfgRes = await driver.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch((err) => {
            if (err?.code === -32002) driver._attachedSessionId = null;
            return null;
          });
          if (cfgRes) {
            delete record._pendingModelSync;
            if (Array.isArray(cfgRes?.configOptions)) record.configOptions = cfgRes.configOptions;
            else if (Array.isArray(record.configOptions) && record.configOptions.length) {
              record.configOptions = updateConfigOptionValues(record.configOptions, {model: fallbackVal});
            }
            await saveSession(record).catch(() => {});
            return;
          }
        }
        if (driver._attachedSessionId === record.remoteSessionId) return;
      } else {
        return;
      }
    }
  }
  const servers = await mcpServersForSession(record.agentId, record.id, record.cwd, record.allowDelegation === true);
  const extraDirs = Array.isArray(record.additionalDirectories) ? record.additionalDirectories : [];
  let meta = null;
  let createdFresh = false;
  if (record.remoteSessionId) {
    const canResume = Boolean(driver.agentCapabilities?.sessionCapabilities?.resume || driver.agentCapabilities?.loadSession);
    if (!canResume) {
      const created = await driver.newSession(record.cwd, servers, extraDirs);
      if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
      setRecordRemoteSessionId(record, created.sessionId);
      if (Array.isArray(record.messages) && record.messages.length > 0) record.pendingContextBridge = true;
      meta = created;
      createdFresh = true;
    } else {
      const sessKey = `${record.agentId}:${record.id}`;
      replayingSessions.add(sessKey);
      try {
        meta = await driver.resumeSession(record.remoteSessionId, record.cwd, servers, extraDirs);
      } catch (resumeErr) {
        const msg = String(resumeErr?.message || "");
        if (!isAgyModelCatalogError(msg) && (resumeErr?.code === -32002 || missingNativeConversation(msg))) {
          const created = await driver.newSession(record.cwd, servers, extraDirs);
          if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
          setRecordRemoteSessionId(record, created.sessionId);
          if (Array.isArray(record.messages) && record.messages.length > 0) record.pendingContextBridge = true;
          meta = created;
          createdFresh = true;
        } else {
          throw resumeErr;
        }
      } finally {
        replayingSessions.delete(sessKey);
      }
    }
  } else {
    const created = await driver.newSession(record.cwd, servers, extraDirs);
    if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
    setRecordRemoteSessionId(record, created.sessionId);
    meta = created;
    createdFresh = true;
  }
  const normalizedMetaConfig = normalizeConfigOptionsForAgent(record.agentId, record.providerId, meta?.configOptions);
  if (Array.isArray(meta?.configOptions) && meta.configOptions.length > 0) {
    meta.configOptions = normalizedMetaConfig.configOptions;
    if (Object.keys(normalizedMetaConfig.aliases).length) record.acpConfigAliases = normalizedMetaConfig.aliases;
    else delete record.acpConfigAliases;
  }
  const configModels = modelsFromConfigOptions(meta?.configOptions);
  const loadedModelCount = Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels.length : 0;
  const loadedModelCfgCount = configModels.length;
  const hasModelCatalog = loadedModelCount > 0 || loadedModelCfgCount > 0;
  driver._modelCatalogLoaded = hasModelCatalog;
  // Antigravity 在锁屏/后台断网期间冷启动时，session/resume 虽能从本地 SQLite 成功返回，
  // 但后端 loadCodeAssist/fetchAvailableModels 因 EPERM 失败导致内存模型表为空，继续发 prompt 必然触发
  // "failed to construct executor: unknown model key MODEL_PLACEHOLDER_...: model not found"。
  // 此处直接拦截并交由上层等待网络恢复后干净重建。
  if (isAgyEngine(record.agentId) && options.requireModelCatalog !== false && !hasModelCatalog) {
    const err = new Error("Antigravity 模型目录初始化失败（后台网络受限，模型配置未加载）");
    err.code = "ACP_MODEL_CATALOG_UNAVAILABLE";
    err.retryable = true;
    err.needsNetworkWait = true;
    throw err;
  }
  if (loadedModelCount > 0) {
    if (isAgyEngine(record.agentId)) {
      cachedAgyRawModels = meta.models.availableModels;
      record.availableModels = groupAgyModelsList(meta.models.availableModels);
    } else {
      record.availableModels = normalizeGatewayModels(record.agentId, record.providerId, meta.models.availableModels);
    }
  } else if (configModels.length > 0) {
    record.availableModels = configModels;
  }
  const recordManifest = manifests.get(record.agentId) || null;
  const normalizedModes = availableModesForManifest(recordManifest, meta?.modes?.availableModes);
  if (normalizedModes.length > 0) record.availableModes = normalizedModes;
  else if (recordManifest?.capabilities?.modes === false) record.availableModes = [];
  if (Array.isArray(meta?.configOptions) && meta.configOptions.length > 0) record.configOptions = meta.configOptions;
  // 恢复既有远端会话时仅在远端值与本地记录不一致（或离线修改过设置）时才下发 setModel/setMode/setConfigOption，
  // 避免无谓重放设置变更破坏 Antigravity 服务端 Prompt Cache 与注入多余的 USER_SETTINGS_CHANGE。
  const remoteModelWire = meta?.models?.currentModelId || null;
  const remoteConfigModel = Array.isArray(meta?.configOptions)
    ? (meta.configOptions.find(opt => opt?.id === "model")?.currentValue || null)
    : null;
  const remoteModel = toAppModel(record.agentId, record.providerId, remoteModelWire) || remoteConfigModel || null;
  const remoteMode = normalizedModes.length ? (meta?.modes?.currentModeId || null) : null;
  const remoteThought = Array.isArray(meta?.configOptions)
    ? (meta.configOptions.find(opt => opt?.id === "thought_level")?.currentValue || null)
    : null;
  const isOfficialAgy = isAgyEngine(record.agentId) && !record.providerId;
  const currentAgyIdentity = isOfficialAgy ? getOfficialAccountIdentity("antigravity") : null;
  const metaAvailableBaseIds = new Set(
    (Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels : [])
      .map(m => splitAgyModelEffort(m?.modelId || m?.id || "").baseId.toLowerCase())
      .filter(Boolean),
  );
  // 仅当账号身份真正变更（显式 accountSyncRequired、activeKey/email 变更或 rtHash 变更）时才触发账号模型对账；
  // 同账号 OAuth access_token 每小时自动刷新会导致 credHash 变动，绝不能误判为切号并覆盖用户固定的模型！
  const sameOfficialAccountByKey = Boolean(
    currentAgyIdentity?.activeKey && record.accountKey &&
    String(currentAgyIdentity.activeKey).toLowerCase() === String(record.accountKey).toLowerCase(),
  );
  const sameOfficialAccountByRt = Boolean(
    currentAgyIdentity?.rtHash && record.accountRtHash &&
    currentAgyIdentity.rtHash === record.accountRtHash,
  );
  const officialAccountActuallyChanged = Boolean(
    isOfficialAgy && currentAgyIdentity && (
      (currentAgyIdentity.activeKey && record.accountKey && !sameOfficialAccountByKey) ||
      (!sameOfficialAccountByKey && currentAgyIdentity.rtHash && record.accountRtHash && !sameOfficialAccountByRt) ||
      (!sameOfficialAccountByKey && !sameOfficialAccountByRt && !currentAgyIdentity.activeKey && !currentAgyIdentity.rtHash &&
        currentAgyIdentity.credHash && record.accountCredHash && record.accountCredHash !== currentAgyIdentity.credHash)
    ),
  );
  const needsAccountReconcile = Boolean(
    isOfficialAgy && (record.accountSyncRequired === true || officialAccountActuallyChanged),
  );
  const recordModelBase = isOfficialAgy && record.model ? splitAgyModelEffort(record.model).baseId : (record.model || "");
  const recordModelMissingFromMeta = Boolean(
    !record.providerId && recordModelBase && metaAvailableBaseIds.size > 0 && !metaAvailableBaseIds.has(recordModelBase.toLowerCase()),
  );
  let activeRemoteModel = remoteModel;
  let modelSwitchedToTarget = false;
  let sessionModelAutoSynced = false;
  if (needsAccountReconcile || recordModelMissingFromMeta) {
    // 切换官方账号（或原模型已不在新账号可用目录中）时，绝不把旧账号模型强行覆写到新账号会话，改为同步新账号默认模型。
    // 注意：仅跳过显式标记 hiddenOfficial === true 的注入项；绝不把原生返回的 gemini-4-neon/carbon/hydrogen 误过滤掉而落到 orchestrator。
    const rawAvail = Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels : [];
    const pickFirstNativeModel = () => {
      const officialIds = new Set((agyHiddenRouter.lastOfficialModelIds || []).map(x => String(x || "").trim().toLowerCase()).filter(Boolean));
      const candidates = rawAvail.filter(m => {
        const rawId = String(m?.modelId || m?.id || "").trim();
        if (!rawId || m?.hiddenOfficial === true) return false;
        const base = splitAgyModelEffort(rawId).baseId.toLowerCase();
        if (officialIds.size > 0) return officialIds.has(rawId.toLowerCase()) || officialIds.has(base);
        return true;
      });
      const pool = candidates.length > 0 ? candidates : rawAvail;
      const nonOrchestrator = pool.find(m => !/orchestrator/i.test(String(m?.modelId || m?.id || "")));
      const picked = nonOrchestrator || pool[0];
      return picked?.modelId || picked?.id || null;
    };
    const remoteBase = remoteModel ? splitAgyModelEffort(remoteModel).baseId : "";
    const remoteIsSameStaleModel = Boolean(needsAccountReconcile && recordModelBase && remoteBase && remoteBase.toLowerCase() === recordModelBase.toLowerCase());
    const chosenRaw = (!remoteIsSameStaleModel && remoteModel && (!recordModelMissingFromMeta || metaAvailableBaseIds.has(remoteBase.toLowerCase())))
      ? remoteModel
      : (pickFirstNativeModel() || remoteModel);
    if (chosenRaw) {
      const split = isOfficialAgy ? splitAgyModelEffort(chosenRaw) : {baseId: chosenRaw, effort: null};
      const nextBase = split.baseId || chosenRaw;
      const nextEffort = split.effort || remoteThought || null;
      const prevModel = record.model;
      record.model = nextBase;
      record.defaultModel = nextBase;
      if (isOfficialAgy) record.effort = nextEffort;
      if (chosenRaw !== remoteModel) {
        const setOk = await driver.setModel(record.remoteSessionId, chosenRaw).then(() => true, () => false);
        if (setOk) {
          activeRemoteModel = chosenRaw;
          modelSwitchedToTarget = true;
        }
      }
      record.configOptions = updateConfigOptionValues(record.configOptions, {
        model: nextBase,
        ...(nextEffort ? {thought_level: nextEffort} : {}),
      });
      record.lastContextWindow = inferModelContextWindow(nextBase, false) || record.lastContextWindow;
      sessionModelAutoSynced = prevModel !== nextBase || needsAccountReconcile;
    }
    delete record.accountSyncRequired;
  } else if (record.model) {
    const concrete = isAgyEngine(record.agentId)
      ? resolveAgyConcreteModel(record.model, record.effort, null, record.availableModels)
      : record.model;
    const targetModel = concrete || record.model;
    const targetModelWire = toWireModel(record.agentId, record.providerId, targetModel);
    const remoteSplit = isAgyEngine(record.agentId) && remoteModel ? splitAgyModelEffort(remoteModel) : null;
    const targetSplit = isAgyEngine(record.agentId) ? splitAgyModelEffort(targetModel) : null;
    const remoteMatchesPinned = remoteModel !== null && (
      remoteModel === targetModel ||
      (remoteModelWire !== null && remoteModelWire === targetModelWire) ||
      (isAgyEngine(record.agentId) &&
        remoteSplit?.baseId && targetSplit?.baseId &&
        remoteSplit.baseId === targetSplit.baseId &&
        (!record.effort || (remoteSplit.effort || remoteThought) === record.effort))
    );
    // 若远端未回传 currentModelId（null），在 Antigravity 恢复会话时同样主动同步用户固定模型，防止后端回落到默认 Orchestrator
    const needModelSync = remoteModel !== null
      ? !remoteMatchesPinned
      : (isAgyEngine(record.agentId) || createdFresh || record._pendingModelSync === true);
    if (needModelSync) {
      const setOk = await driver.setModel(record.remoteSessionId, targetModelWire).then(() => true, () => false);
      if (setOk) {
        activeRemoteModel = targetModel;
        modelSwitchedToTarget = true;
        if (isAgyEngine(record.agentId)) {
          record.configOptions = updateConfigOptionValues(record.configOptions, {
            model: targetSplit?.baseId || record.model,
            ...(targetSplit?.effort ? {thought_level: targetSplit.effort} : {}),
          });
        } else {
          record.configOptions = updateConfigOptionValues(record.configOptions, {model: targetModel});
        }
      } else if (typeof driver.setConfigOption === "function") {
        const fallbackVal = isAgyEngine(record.agentId)
          ? (targetSplit?.baseId || record.model)
          : targetModelWire;
        const cfgRes = await driver.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch(() => null);
        if (Array.isArray(cfgRes?.configOptions)) {
          const normalized = normalizeConfigOptionsForAgent(record.agentId, record.providerId, cfgRes.configOptions);
          record.configOptions = normalized.configOptions;
          if (Object.keys(normalized.aliases).length) record.acpConfigAliases = normalized.aliases;
        } else if (cfgRes) record.configOptions = updateConfigOptionValues(record.configOptions, {model: targetModel});
      }
    }
  }
  if (currentAgyIdentity) {
    if (currentAgyIdentity.activeKey) record.accountKey = currentAgyIdentity.activeKey;
    if (currentAgyIdentity.rtHash) record.accountRtHash = currentAgyIdentity.rtHash;
    if (currentAgyIdentity.credHash) record.accountCredHash = currentAgyIdentity.credHash;
  }
  if (sessionModelAutoSynced) {
    await saveSession(record).catch(() => {});
    notify("sessions/modelSynced", {
      agentId: record.agentId,
      sessionId: record.id,
      model: record.model,
      defaultModel: record.defaultModel || record.model,
      effort: record.effort || null,
      availableModels: record.availableModels || [],
      configOptions: record.configOptions || [],
      contextWindow: record.lastContextWindow || inferModelContextWindow(record.model, false),
      reason: "account_switch",
    });
  }
  if (record.mode && record.mode !== "bypass") {
    const needModeSync = remoteMode !== null
      ? remoteMode !== record.mode
      : (createdFresh || record._pendingModeSync === true);
    if (needModeSync) {
      const modeOk = await driver.setMode(record.remoteSessionId, record.mode).then(() => true, () => false);
      if (modeOk) {
        record.configOptions = updateConfigOptionValues(record.configOptions, {mode: record.mode});
      }
    }
  }
  if (record.effort) {
    // Antigravity 的 concrete model（如 gemini-4-neon-xhigh）已内嵌推理档位，setModel 成功切换后无需再重复调用 setConfigOption(thought_level)
    const effortCoveredByModel = modelSwitchedToTarget
      && agyConcreteModelCoversEffort(record.agentId, activeRemoteModel, record.effort);
    const currentThought = Array.isArray(record.configOptions)
      ? (record.configOptions.find(opt => opt?.id === "thought_level")?.currentValue || null)
      : remoteThought;
    const needEffortSync = !effortCoveredByModel && (
      currentThought !== null
        ? currentThought !== record.effort
        : (createdFresh || record._pendingEffortSync === true)
    );
    if (needEffortSync) {
      const effortConfigId = record.acpConfigAliases?.thought_level || "thought_level";
      const cfgRes = await driver.setConfigOption(record.remoteSessionId, effortConfigId, record.effort).catch(() => null);
      if (Array.isArray(cfgRes?.configOptions)) {
        record.configOptions = normalizeConfigOptionsForAgent(record.agentId, record.providerId, cfgRes.configOptions).configOptions;
      } else if (cfgRes) {
        record.configOptions = updateConfigOptionValues(record.configOptions, {thought_level: record.effort});
      }
    }
  }
  delete record._pendingModelSync;
  delete record._pendingModeSync;
  delete record._pendingEffortSync;
  driver._attachedSessionId = record.remoteSessionId;
}

const AGY_EFFORT_SUFFIX = /-(low|medium|high|xhigh|max)$/i;
const AGY_EFFORT_ORDER = ["low", "medium", "high", "xhigh", "max"];
let cachedAgyRawModels = [];

function updateConfigOptionValues(configOptions, patch) {
  if (!Array.isArray(configOptions) || !patch || typeof patch !== "object") return configOptions || [];
  return configOptions.map(opt => {
    if (!opt || !Object.hasOwn(patch, opt.id)) return opt;
    const nextVal = patch[opt.id];
    return nextVal ? {...opt, currentValue: nextVal} : opt;
  });
}

function thoughtConfigOption(configOptions) {
  return (Array.isArray(configOptions) ? configOptions : []).find(opt => {
    const probe = `${opt?.category || ""} ${opt?.id || ""} ${opt?.name || ""}`.toLowerCase();
    return probe.includes("thought") || probe.includes("thinking") || probe.includes("effort") || probe.includes("reasoning");
  }) || null;
}

/** Normalize provider-specific thought option ids to thought_level while keeping the wire id as an alias. */
function normalizeAcpConfigOptions(configOptions) {
  const list = Array.isArray(configOptions) ? configOptions.map(opt => ({...opt})) : [];
  const thought = thoughtConfigOption(list);
  const aliases = {};
  if (thought && thought.id !== "thought_level") {
    aliases.thought_level = thought.id;
    thought.id = "thought_level";
  }
  if (thought && !thought.category) thought.category = "thought_level";
  if (thought) {
    // OpenCode reports "default" as an effort value; the app models the unset level as null.
    if (Array.isArray(thought.options)) {
      thought.options = thought.options.filter(option => String(option?.value || "").trim().toLowerCase() !== "default");
    }
    if (String(thought.currentValue || "").trim().toLowerCase() === "default") thought.currentValue = "";
  }
  return {configOptions: list, aliases};
}

function modelsFromConfigOptions(configOptions) {
  const modelOpt = (Array.isArray(configOptions) ? configOptions : []).find(opt => opt?.id === "model" || opt?.category === "model");
  if (!modelOpt || !Array.isArray(modelOpt.options)) return [];
  return modelOpt.options.map(option => ({
    modelId: String(option?.value || ""),
    name: String(option?.name || option?.value || ""),
    description: String(option?.description || ""),
  })).filter(option => option.modelId);
}

function agyConcreteModelCoversEffort(agentId, concreteModel, desiredEffort) {
  if (!isAgyEngine(agentId) || !concreteModel || !desiredEffort) return false;
  const {effort} = splitAgyModelEffort(concreteModel);
  return Boolean(effort) && effort === String(desiredEffort).trim().toLowerCase();
}

function splitAgyModelEffort(rawId) {
  const clean = String(rawId || "").trim();
  if (!clean) return {baseId: "", effort: null};
  const m = AGY_EFFORT_SUFFIX.exec(clean);
  if (!m) return {baseId: clean, effort: null};
  return {baseId: clean.slice(0, -m[0].length), effort: m[1].toLowerCase()};
}

function groupAgyModelsList(rawList) {
  const grouped = new Map();
  for (const item of rawList || []) {
    const id = String(item?.modelId || item?.id || "").trim();
    if (!id) continue;
    const rawName = String(item?.name || id).trim();
    const {baseId, effort} = splitAgyModelEffort(id);
    const cleanName = effort ? rawName.replace(/\s*\((?:low|medium|high|xhigh|extra|max)\)\s*$/i, "").trim() : rawName;
    if (!grouped.has(baseId)) {
      grouped.set(baseId, {
        id: baseId,
        modelId: baseId,
        name: cleanName || baseId,
        efforts: [],
        variants: [],
        variantMap: {},
      });
    }
    const entry = grouped.get(baseId);
    if (effort) {
      if (!entry.efforts.includes(effort)) entry.efforts.push(effort);
      entry.variantMap[effort] = id;
    } else {
      entry.variantMap.default = id;
    }
    if (!entry.variants.includes(id)) entry.variants.push(id);
  }
  return [...grouped.values()].map(entry => ({
    ...entry,
    efforts: entry.efforts.sort((a, b) => AGY_EFFORT_ORDER.indexOf(a) - AGY_EFFORT_ORDER.indexOf(b)),
  }));
}

function resolveAgyConcreteModel(modelId, effort, knownModels = null, fallbackGroupedModels = null) {
  const clean = String(modelId || "").trim();
  if (!clean) return null;
  const source = Array.isArray(knownModels) && knownModels.length ? knownModels : cachedAgyRawModels;
  const rawIds = new Set(source.map(m => String(m?.modelId || m?.id || "").trim()).filter(Boolean));
  // 进程重启后内存 cachedAgyRawModels 为空时，回退读取持久化在会话中的 grouped availableModels 变体表
  if (rawIds.size === 0 && Array.isArray(fallbackGroupedModels)) {
    for (const g of fallbackGroupedModels) {
      if (Array.isArray(g?.variants)) {
        for (const v of g.variants) {
          const s = String(v || "").trim();
          if (s) rawIds.add(s);
        }
      }
      if (g?.variantMap && typeof g.variantMap === "object") {
        for (const v of Object.values(g.variantMap)) {
          const s = String(v || "").trim();
          if (s) rawIds.add(s);
        }
      }
    }
  }
  const {baseId, effort: embeddedEffort} = splitAgyModelEffort(clean);
  const desiredEffort = String(effort || embeddedEffort || "").trim().toLowerCase();
  if (desiredEffort) {
    const candidate = `${baseId}-${desiredEffort}`;
    if (rawIds.has(candidate)) return candidate;
  }
  if (rawIds.has(clean)) return clean;
  // 若传入的是分组基名（如 gemini-4-neon），优先挑选默认 high -> medium -> 任意可用变体
  for (const pref of ["high", "medium", "low", "xhigh", "max"]) {
    const c = `${baseId}-${pref}`;
    if (rawIds.has(c)) return c;
  }
  return clean;
}

/** 为每个自定义服务商会话生成独立隔离 settings 文件，消除多并发会话竞争同一文件，且不污染用户 settings.json。 */
async function writeAgyCustomSettings(providerInfo, model, sessionId = "default", targetHome = HOME) {
  if (!providerInfo?.id) return null;
  const dir = path.join(targetHome || HOME, ".gemini", "antigravity-cli", "solbraid-sessions");
  await fs.mkdir(dir, {recursive: true, mode: 0o700});
  const safeSid = String(sessionId || "default").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64) || "default";
  const settingsPath = path.join(dir, `settings-${safeSid}.json`);
  const tmpPath = `${settingsPath}.${randomBytes(4).toString("hex")}.tmp`;
  const modelName = String(model || providerInfo.model || "gemini-2.5-pro").trim();
  const payload = {
    modelProvider: "gemini",
    model: modelName,
    customModelsConfig: {
      // CLI 的 customModels 是按模型选择键索引的对象（不是数组）；名称须与 --model 一致。
      // gemini 指 CLI 到本地网关的协议，上游模型可以是 GPT/Claude 等任意自定义名称。
      customModels: {[modelName]: {apiProvider: "gemini", modelName}},
    },
  };
  await fs.writeFile(tmpPath, JSON.stringify(payload, null, 2) + "\n", {mode: 0o600});
  await fs.rename(tmpPath, settingsPath);
  return settingsPath;
}

/** Context window the app explicitly configured for this provider/model. */
function providerContextWindow(providerInfo, model) {
  const capabilities = providerInfo?.modelCapabilities;
  if (!capabilities || typeof capabilities !== "object" || Array.isArray(capabilities)) return 0;
  const candidates = [model, providerInfo?.modelMap?.[model]];
  for (const candidate of candidates) {
    const value = Number(capabilities[candidate]?.contextWindow);
    if (Number.isFinite(value) && value > 0) return Math.round(value);
  }
  return 0;
}

function inferModelContextWindow(model, isCustomProvider = false) {
  const m = String(model || "").trim().toLowerCase();
  if (m.includes("[1m]") || m.includes("1m-context")) return 1_000_000;
  if (m.startsWith("gemini") || m.includes("gemini-")) return 1_048_576;
  if (m.startsWith("gpt-4.1")) return 1_047_576;
  if (m.startsWith("gpt-6.2-sol") || m.startsWith("gpt-6.1-sol") || m.startsWith("gpt-6.1-terra")) return 500_000;
  if (m.startsWith("gpt-daybreak-red")) return 372_000;
  if (m.startsWith("gpt-6") || m.startsWith("gpt-5") || m.includes("codex") || m.startsWith("gpt-daybreak")) return 272_000;
  if (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")) return 200_000;
  if (m.startsWith("claude") || m.includes("claude-")) return 200_000;
  if (m.includes("qwen3") || m.includes("qwen-3")) return 262_144;
  if (m.includes("kimi") || m.includes("moonshot") || m.includes("grok-4") || m.includes("grok-3") || m.includes("doubao")) return 256_000;
  if (m.includes("glm-5") || m.includes("minimax")) return 200_000;
  if (m.includes("deepseek") || m.includes("glm-4") || m.includes("gpt-4") || m.includes("gpt-oss") || m.includes("qwen")) return 128_000;
  return isCustomProvider ? 128_000 : 1_048_576;
}

/** 将各驱动返回的 input/cache/output 归一化为统一总输入口径（totalIn = uncached + cacheRead + cacheWrite）。 */
function resolveNormalizedTotalInput(rawIn, outTok, cacheR, cacheW, rawTotal, exclusiveByDefault = false, reasoningTok = 0) {
  const inNum = Math.max(0, Number(rawIn || 0));
  const cSum = Math.max(0, Number(cacheR || 0)) + Math.max(0, Number(cacheW || 0));
  const outNum = Math.max(0, Number(outTok || 0));
  const reasonNum = Math.max(0, Number(reasoningTok || 0));
  const totNum = Math.max(0, Number(rawTotal || 0));
  if (cSum <= 0) return inNum;
  if (inNum > 0 && inNum < cSum) return inNum + cSum;
  if (totNum > 0) {
    const diffExcl = Math.min(
      Math.abs(totNum - (inNum + cSum + outNum)),
      Math.abs(totNum - (inNum + cSum + outNum + reasonNum)),
    );
    const diffIncl = Math.min(
      Math.abs(totNum - (inNum + outNum)),
      Math.abs(totNum - (inNum + outNum + reasonNum)),
    );
    if (diffExcl < diffIncl) return inNum + cSum;
    if (diffIncl < diffExcl) return inNum;
  }
  return exclusiveByDefault ? (inNum + cSum) : inNum;
}

function stepContextTokensOf(u, exclusiveByDefault = false) {
  if (!u || typeof u !== "object") return 0;
  const rawIn = Number(u.input_tokens ?? u.inputTokens ?? u.prompt_tokens ?? u.promptTokenCount ?? 0);
  const outTok = Number(u.output_tokens ?? u.outputTokens ?? u.completion_tokens ?? u.candidatesTokenCount ?? 0);
  const cacheR = Number(u.cache_read_tokens ?? u.cached_read_tokens ?? u.cachedReadTokens ?? u.cacheReadTokens ?? u.cachedContentTokenCount ?? 0);
  const cacheW = Number(u.cache_write_tokens ?? u.cached_write_tokens ?? u.cachedWriteTokens ?? u.cacheWriteTokens ?? 0);
  const reasoning = Number(u.thinking_tokens ?? u.thoughtTokens ?? u.reasoningTokens ?? u.thoughtsTokenCount ?? 0);
  const total = Number(u.total_tokens ?? u.totalTokens ?? u.totalTokenCount ?? 0);
  if (rawIn > 0 || outTok > 0 || cacheR > 0 || cacheW > 0) {
    const totalIn = resolveNormalizedTotalInput(rawIn, outTok, cacheR, cacheW, total, exclusiveByDefault, reasoning);
    return totalIn + Math.max(0, outTok);
  }
  return total;
}

/**
 * stream-json 与原生终端共用的会话参数。推理强度（agyModelOptions）与自定义模型注册
 * （writeAgyCustomSettings 生成 --settings）由调用方处理，两条路径因此保持同一模型、档位与服务商配置。
 */
function agyConversationArgs({model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], launchOpts = {}}, provider) {
  const effectiveModel = provider?.id ? (model || provider.model) : resolveAgyConcreteModel(model, effort, null, availableModels);
  const args = [];
  if (effectiveModel) args.push("--model", effectiveModel);
  if (launchOpts?.bypassPermissions || mode === "bypass") args.push("--dangerously-skip-permissions");
  else if (["accept-edits", "auto", "plan"].includes(mode)) args.push("--mode", mode);
  if (launchOpts?.sandbox) args.push("--sandbox");
  if (launchOpts?.agentName) args.push("--agent", launchOpts.agentName);
  const dirs = Array.isArray(additionalDirectories) && additionalDirectories.length
    ? additionalDirectories
    : (Array.isArray(launchOpts?.additionalDirectories) ? launchOpts.additionalDirectories : []);
  for (const rawDir of dirs.slice(0, 16)) {
    const clean = typeof rawDir === "string" ? rawDir.trim() : "";
    if (clean && path.isAbsolute(clean)) args.push("--add-dir", clean);
  }
  if (remoteSessionId) args.push("--conversation", remoteSessionId);
  return {args, effectiveModel};
}

const AGY_CLI_ONLY_SLASH_RE = /^\/(?:help|model|models|usage|credits|changelog|config|btw|agents|skills|hooks|plugins|permissions|effort)\b/i;

/** Antigravity 自定义服务商通过官方网关环境变量配置，stream-json 支持双向长驻管道（--input-format stream-json）与单轮回退。 */
class AgyStreamJsonDriver {
  constructor({agentId, binary, env, cwd, launchOpts, providerInfo, onEvent}) {
    this.agentId = agentId;
    this.binary = binary;
    this.env = env;
    this.cwd = cwd;
    this.launchOpts = launchOpts || {};
    this.providerInfo = providerInfo || null;
    this.onEvent = onEvent;
    this.activeProcs = new Set();
    this.settingsFiles = new Set();
    this.closed = false;
    this.cancelGeneration = 0;
    this.lastActivity = Date.now();
    this.persistent = null;
    this.persistentDisabled = this.launchOpts?.persistentStreamJson !== true;
  }

  _killPersistent() {
    const p = this.persistent;
    if (!p) return;
    this.persistent = null;
    if (p.idleTimer) clearTimeout(p.idleTimer);
    if (p.delegateToken) hubDelegateTokenMap.delete(p.delegateToken);
    this.activeProcs.delete(p.child);
    try { p.rl?.close(); } catch {}
    try { p.child?.stdin?.end(); } catch {}
    try {
      if (process.platform !== "win32" && p.child?.pid) process.kill(-p.child.pid, "SIGTERM");
      else p.child?.kill("SIGTERM");
    } catch {}
    const killChild = p.child;
    if (killChild && killChild.exitCode === null && killChild.signalCode === null) {
      const t = setTimeout(() => {
        if (killChild.exitCode !== null || killChild.signalCode !== null) return;
        try {
          if (process.platform !== "win32" && killChild.pid) process.kill(-killChild.pid, "SIGKILL");
          else killChild.kill("SIGKILL");
        } catch {}
      }, 2500);
      t.unref?.();
    }
  }

  async _promptPersistent(sessionId, text, {cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], allowDelegation, timeoutMs, generation, sessionArgs, effectiveModel, settingsFile, modelOptions, env}) {
    const targetCwd = cwd || this.cwd || path.join(HOME, "workspace");
    const extraDirs = Array.isArray(additionalDirectories) && additionalDirectories.length
      ? [...additionalDirectories].sort()
      : (Array.isArray(this.launchOpts?.additionalDirectories) ? [...this.launchOpts.additionalDirectories].sort() : []);
    const pKey = JSON.stringify([
      targetCwd,
      effectiveModel || "",
      effort || "",
      mode || "",
      Boolean(allowDelegation),
      settingsFile || "",
      Boolean(this.launchOpts?.sandbox),
      Boolean(this.launchOpts?.bypassPermissions),
      this.launchOpts?.agentName || "",
      extraDirs,
    ]);
    const canReuse = Boolean(this.persistent
      && !this.persistent.busy
      && this.persistent.key === pKey
      && this.persistent.child?.exitCode === null
      && this.persistent.child?.stdin?.writable
      && (!remoteSessionId || !this.persistent.convId || this.persistent.convId === remoteSessionId));

    if (!canReuse) {
      this._killPersistent();
      const pArgs = ["--input-format", "stream-json", "--output-format", "stream-json",
        ...(settingsFile ? ["--settings", settingsFile] : []), ...sessionArgs, ...modelOptions.args];
      const child = spawn(this.binary, pArgs, {
        cwd: targetCwd,
        env,
        detached: process.platform === "linux",
        stdio: ["pipe", "pipe", "pipe"],
      });
      this.activeProcs.add(child);
      const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
      const state = {
        child,
        rl,
        key: pKey,
        convId: remoteSessionId || null,
        busy: false,
        currentTurn: null,
        initReceived: false,
        stderrTail: "",
        stderrLineRemainder: "",
        delegateToken: env.GALIAIS_DELEGATE_TOKEN || null,
        idleTimer: null,
      };
      this.persistent = state;
      const resetIdle = () => {
        if (state.idleTimer) clearTimeout(state.idleTimer);
        state.idleTimer = setTimeout(() => {
          if (this.persistent === state && !state.busy) this._killPersistent();
        }, 15 * 60 * 1000);
        state.idleTimer.unref?.();
      };
      rl.on("line", line => {
        const turn = state.currentTurn;
        const trimmed = line.trim();
        if (!trimmed.startsWith("{")) return;
        let obj;
        try { obj = JSON.parse(trimmed); } catch { return; }
        if (obj.event === "init") {
          state.initReceived = true;
          if (obj.conversation_id) state.convId = String(obj.conversation_id);
          return;
        }
        if (!turn) return;
        turn.onJsonLine(obj);
      });
      child.stderr.setEncoding("utf8");
      child.stderr.on("data", d => {
        const s = String(d || "");
        state.stderrTail = (state.stderrTail + s).slice(-4096);
        const turn = state.currentTurn;
        if (turn && /retrying|attempt|http_helpers|streamGenerateContent/i.test(s)) turn.touch();
        const combined = state.stderrLineRemainder + s;
        const lines = combined.split(/\r?\n/);
        state.stderrLineRemainder = lines.pop() || "";
        for (const errLine of lines) {
          const parsed = parseAgyInternalRetryLine(errLine);
          if (parsed && turn) turn.onInternalRetry(parsed);
        }
      });
      const onDie = (errOrCode, signal) => {
        if (this.persistent === state) {
          this.persistent = null;
          if (state.idleTimer) clearTimeout(state.idleTimer);
          if (state.delegateToken) hubDelegateTokenMap.delete(state.delegateToken);
        }
        this.activeProcs.delete(child);
        const turn = state.currentTurn;
        state.currentTurn = null;
        if (turn) turn.onProcessExit(errOrCode, signal, state.stderrTail, state.initReceived);
      };
      child.once("error", err => onDie(err, null));
      child.once("close", (code, signal) => onDie(code, signal));
      resetIdle();
    }

    const onEvent = this.onEvent;
    const state = this.persistent;
    if (!state || !state.child?.stdin?.writable) {
      throw new Error("PERSISTENT_FALLBACK");
    }
    if (state.idleTimer) { clearTimeout(state.idleTimer); state.idleTimer = null; }
    state.busy = true;
    const ctxWindowSize = inferModelContextWindow(effectiveModel || model, Boolean(this.providerInfo?.id));
    const stallTimeoutMs = typeof computeStallTimeoutMs === "function" ? computeStallTimeoutMs(effort) : 300_000;

    return await new Promise((resolve, reject) => {
      let fullText = "";
      let committedFullTextLen = 0;
      let convId = state.convId || remoteSessionId || null;
      let usage = null;
      let lastStepUsage = null;
      let emittedStepUsage = false;
      let cliError = "";
      let receivedStep = false;
      let settled = false;
      const seenTools = new Set();
      const activeTools = new Set();
      const stepThoughtEmitted = new Map();
      const stepTextEmitted = new Map();
      let lastProgressAt = Date.now();
      let timedOutError = null;
      let stalledError = null;
      let errorGraceTimer = null;

      const finish = (ok, val) => {
        if (settled) return;
        settled = true;
        if (timeoutTimer) clearTimeout(timeoutTimer);
        if (errorGraceTimer) clearTimeout(errorGraceTimer);
        clearInterval(stallTimer);
        state.currentTurn = null;
        state.busy = false;
        if (convId) state.convId = convId;
        if (this.persistent === state) {
          state.idleTimer = setTimeout(() => {
            if (this.persistent === state && !state.busy) this._killPersistent();
          }, 15 * 60 * 1000);
          state.idleTimer.unref?.();
        }
        if (ok) resolve(val); else reject(val);
      };

      const timeoutTimer = Number(timeoutMs) > 0 ? setTimeout(() => {
        timedOutError = new Error("Antigravity 执行超时");
        this._killPersistent();
      }, Number(timeoutMs)) : null;

      const stallTimer = setInterval(() => {
        if (settled) return;
        if (activeTools.size > 0) { lastProgressAt = Date.now(); return; }
        if (Date.now() - lastProgressAt >= stallTimeoutMs) {
          stalledError = new AcpStreamStallError(stallTimeoutMs);
          this._killPersistent();
        }
      }, 5_000);
      stallTimer.unref?.();

      state.currentTurn = {
        touch: () => { lastProgressAt = Date.now(); },
        onInternalRetry: parsed => {
          stepThoughtEmitted.clear();
          stepTextEmitted.clear();
          fullText = fullText.slice(0, committedFullTextLen);
          onEvent({kind: "agy-internal-retry", info: parsed});
        },
        onJsonLine: obj => {
          lastProgressAt = Date.now();
          if (obj.conversation_id) convId = String(obj.conversation_id);
          if (obj.event === "error" || (obj.event !== "result" && (obj.result?.is_error || obj.result?.error))) {
            const detail = obj.error || obj.result?.error || obj.result?.response || obj.message;
            cliError = typeof detail === "string" ? detail : String(detail?.message || "Antigravity 请求失败");
            if (!errorGraceTimer) {
              errorGraceTimer = setTimeout(() => {
                if (!settled) {
                  this._killPersistent();
                  finish(false, new Error(cliError || "Antigravity 请求失败"));
                }
              }, 2500);
              errorGraceTimer.unref?.();
            }
            return;
          }
          if (obj.event === "step_update" && obj.step_update) {
            receivedStep = true;
            const su = obj.step_update;
            if (su.usage) {
              usage = su.usage;
              lastStepUsage = su.usage;
              const stepCtx = stepContextTokensOf(su.usage, true);
              if (stepCtx > 0) {
                emittedStepUsage = true;
                onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: stepCtx, size: ctxWindowSize}});
              }
            }
            const stepKey = String(su.step_index ?? "0");
            const isThinkingStep = su.step_type === "thinking" || su.step_type === "thought";
            const isResponseStep = su.step_type === "agent_response";
            const stepErrText = String(su.error_message || su.error || "").trim();
            if (su.state === "ERROR" && (isThinkingStep || isResponseStep) && stepErrText) {
              stepThoughtEmitted.delete(stepKey);
              stepTextEmitted.delete(stepKey);
              fullText = fullText.slice(0, committedFullTextLen);
              onEvent({kind: "agy-step-error", stepIndex: su.step_index ?? null, stepType: su.step_type || "", reason: stepErrText});
            } else {
              const rawThoughtDelta = su.thinking_delta ?? su.thought_delta ?? su.reasoning_delta ?? (isThinkingStep ? su.text_delta : null);
              const rawThoughtFull = isThinkingStep ? (su.thinking ?? su.thought ?? su.text ?? null) : (su.thinking ?? su.thought ?? null);
              const thoughtChunk = extractStepUpdateDelta(
                stepThoughtEmitted, stepKey,
                rawThoughtDelta != null ? String(rawThoughtDelta) : null,
                rawThoughtFull != null ? String(rawThoughtFull) : null,
              );
              if (thoughtChunk) onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", content: {type: "text", text: thoughtChunk}}});
              if (!isThinkingStep) {
                const textDelta = extractStepUpdateDelta(
                  stepTextEmitted, stepKey,
                  su.text_delta != null ? String(su.text_delta) : null,
                  isResponseStep && su.text != null ? String(su.text) : null,
                );
                if (textDelta) {
                  fullText += textDelta;
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: textDelta}}});
                }
              }
              if (su.state === "DONE" || su.state === "ERROR") {
                stepThoughtEmitted.delete(stepKey);
                stepTextEmitted.delete(stepKey);
                if (isThinkingStep) onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                else if (isResponseStep) {
                  if (su.state === "DONE") committedFullTextLen = fullText.length;
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
                }
              }
            }
            const planEntries = Array.isArray(su.steps) ? su.steps : Array.isArray(su.todos) ? su.todos : Array.isArray(su.plan) ? su.plan : null;
            const planMarkdown = typeof su.plan_markdown === "string" ? su.plan_markdown
              : (su.step_type === "plan" && typeof (su.text || su.content) === "string" ? (su.text || su.content) : null);
            if (planEntries || planMarkdown) {
              onEvent({
                kind: "acp-update",
                update: {
                  sessionUpdate: "plan",
                  ...(planEntries ? {entries: parsePlanSteps(planEntries)} : {}),
                  ...(planMarkdown ? {markdown: planMarkdown} : {}),
                  ...(su.explanation ? {explanation: String(su.explanation)} : {}),
                },
              });
            }
            const toolDetails = su.step_type ? agyToolDetails(su) : null;
            if (toolDetails) {
              committedFullTextLen = fullText.length;
              const tid = `agy-step-${su.step_index ?? 0}`;
              const kind = seenTools.has(tid) ? "tool_call_update" : "tool_call";
              seenTools.add(tid);
              if (toolDetails.status === "in_progress") activeTools.add(tid);
              else activeTools.delete(tid);
              onEvent({kind: "acp-update", update: {sessionUpdate: kind, toolCallId: tid, ...toolDetails}});
            }
          } else if (obj.event === "result" && obj.result) {
            const resultStatus = String(obj.result.status || "").toUpperCase();
            const resultError = obj.result.error?.message || obj.result.error || obj.result.message || null;
            if (obj.result.conversation_id) convId = String(obj.result.conversation_id);
            if (obj.result.usage) usage = obj.result.usage;
            if (resultStatus === "SUCCESS" && !cliError && !fullText && typeof obj.result.response === "string") {
              fullText = obj.result.response;
              if (!isSoftAgentErrorReply(fullText)) {
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: fullText}}});
              }
            }
            onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
            onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
            if (!emittedStepUsage) {
              const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
              if (ctxUsed > 0) onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: ctxUsed, size: ctxWindowSize}});
            }
            const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
            const contextUsage = ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null;
            if (resultStatus === "SUCCESS" && !cliError) {
              finish(true, {text: fullText, stopReason: "end_turn", remoteSessionId: convId, usage, contextUsage, persistentReused: canReuse});
            } else {
              const detail = cliError || (resultError ? String(resultError) : `Antigravity 未返回成功结果（${resultStatus || "ERROR"}）`);
              const err = new Error(detail.length > 2000 ? detail.slice(0, 2000) : detail);
              err.promptStarted = receivedStep;
              if (convId) err.remoteSessionId = convId;
              if (remoteSessionId && !receivedStep && !fullText && missingNativeConversation(detail) && !isAgyModelCatalogError(detail)) {
                err.code = "AGY_CONVERSATION_NOT_FOUND";
              }
              finish(false, err);
            }
          }
        },
        onProcessExit: (codeOrErr, signal, stderrTail, initReceived) => {
          if (this.closed || generation !== this.cancelGeneration || state.child?.solbraidCancelled || signal === "SIGTERM" || signal === "SIGINT") {
            const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
            finish(true, {text: fullText, stopReason: "cancelled", remoteSessionId: convId, usage, contextUsage: ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null});
            return;
          }
          if (timedOutError) { timedOutError.promptStarted = receivedStep; if (convId) timedOutError.remoteSessionId = convId; finish(false, timedOutError); return; }
          if (stalledError) { stalledError.promptStarted = receivedStep; if (convId) stalledError.remoteSessionId = convId; finish(false, stalledError); return; }
          if (!initReceived && !receivedStep && /unknown.*input-format|flag provided but not defined/i.test(stderrTail || "")) {
            this.persistentDisabled = true;
            const fb = new Error("PERSISTENT_FALLBACK");
            fb.code = "PERSISTENT_FALLBACK";
            finish(false, fb);
            return;
          }
          const detail = codeOrErr instanceof Error ? codeOrErr.message : agyFailureMessage(null, stderrTail, codeOrErr ?? signal);
          const err = new Error(detail.slice(-400) || "Antigravity 双向管道意外退出");
          err.promptStarted = receivedStep;
          if (convId) err.remoteSessionId = convId;
          finish(false, err);
        },
      };

      try {
        state.child.stdin.write(JSON.stringify({event: "user", message: {role: "user", content: text}}) + "\n");
      } catch (writeErr) {
        this._killPersistent();
        const fb = new Error("PERSISTENT_FALLBACK");
        fb.code = "PERSISTENT_FALLBACK";
        finish(false, fb);
      }
    });
  }

  async prompt(sessionId, text, {cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], allowDelegation = false, timeoutMs = 0} = {}) {
    const onEvent = this.onEvent;
    const generation = this.cancelGeneration;
    this.lastActivity = Date.now();
    const {args: sessionArgs, effectiveModel} = agyConversationArgs(
      {model, effort, mode, remoteSessionId, availableModels, additionalDirectories, launchOpts: this.launchOpts}, this.providerInfo);
    const settingsFile = this.providerInfo?.id ? await writeAgyCustomSettings(this.providerInfo, effectiveModel, sessionId, this.env?.HOME || HOME) : null;
    if (settingsFile) this.settingsFiles.add(settingsFile);
    const modelOptions = agyModelOptions(this.env, effort, Boolean(this.providerInfo?.id));
    const env = modelOptions.env;
    delete env.GALIAIS_DELEGATE_TOKEN;
    delete env.GALIAIS_DELEGATE_SOCKET;
    delete env.SOLBRAID_DELEGATE_TOKEN;
    delete env.SOLBRAID_DELEGATE_DISABLED;
    if (allowDelegation) {
      const builtinMode = await extSync.readBuiltinMcpMode().catch(() => "native");
      const tok = ensureSessionDelegateToken(this.agentId, sessionId, cwd);
      env.SOLBRAID_DELEGATE_TOKEN = tok;
      if (builtinMode === "compat") {
        await extSync.ensureAgyDelegateServer(process.execPath, DELEGATE_MCP_SCRIPT);
        env.GALIAIS_DELEGATE_SOCKET = await ensureHubDelegateServer();
        env.GALIAIS_DELEGATE_TOKEN = tok;
      }
    } else {
      env.SOLBRAID_DELEGATE_DISABLED = "1";
    }
    if (this.closed || generation !== this.cancelGeneration) {
      return {text: "", stopReason: "cancelled", remoteSessionId: remoteSessionId || null};
    }
    if (!this.persistentDisabled && !AGY_CLI_ONLY_SLASH_RE.test(String(text || "").trim())) {
      try {
        return await this._promptPersistent(sessionId, text, {
          cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories, allowDelegation, timeoutMs,
          generation, sessionArgs, effectiveModel, settingsFile, modelOptions, env,
        });
      } catch (err) {
        if (err?.code !== "PERSISTENT_FALLBACK" && err?.message !== "PERSISTENT_FALLBACK") {
          throw err;
        }
      }
    }
    const args = ["--output-format", "stream-json", ...(settingsFile ? ["--settings", settingsFile] : []),
      ...sessionArgs, ...modelOptions.args, "-p", text];
    return await new Promise((resolve, reject) => {
      const child = spawn(this.binary, args, {
        cwd: cwd || this.cwd || path.join(HOME, "workspace"),
        env,
        detached: process.platform === "linux",
        stdio: ["ignore", "pipe", "pipe"],
      });
      this.activeProcs.add(child);
      let fullText = "";
      let committedFullTextLen = 0;
      let resultStatus = null;
      let resultError = null;
      let convId = remoteSessionId || null;
      let usage = null;
      let lastStepUsage = null;
      let emittedStepUsage = false;
      const ctxWindowSize = inferModelContextWindow(effectiveModel || model, Boolean(this.providerInfo?.id));
      let stderrTail = "";
      let cliError = "";
      let receivedStep = false;
      let settled = false;
      const seenTools = new Set();
      const activeTools = new Set();
      const stepThoughtEmitted = new Map();
      const stepTextEmitted = new Map();
      let stderrLineRemainder = "";
      let lastProgressAt = Date.now();
      let stalledError = null;
      let timedOutError = null;
      const stallTimeoutMs = typeof computeStallTimeoutMs === "function" ? computeStallTimeoutMs(effort) : 300_000;
      const killChild = () => {
        try {
          if (process.platform !== "win32" && child.pid) process.kill(-child.pid, "SIGTERM");
          else child.kill("SIGTERM");
        } catch {}
      };
      const timeoutTimer = Number(timeoutMs) > 0 ? setTimeout(() => {
        timedOutError = new Error("Antigravity 执行超时");
        killChild();
      }, Number(timeoutMs)) : null;
      const stallTimer = setInterval(() => {
        if (settled) return;
        if (activeTools.size > 0) { lastProgressAt = Date.now(); return; }
        if (Date.now() - lastProgressAt >= stallTimeoutMs) {
          stalledError = new AcpStreamStallError(stallTimeoutMs);
          killChild();
        }
      }, 5_000);
      stallTimer.unref?.();
      const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
      rl.on("line", line => {
        lastProgressAt = Date.now();
        const trimmed = line.trim();
        if (!trimmed.startsWith("{")) return;
        let obj;
        try { obj = JSON.parse(trimmed); } catch { return; }
        if (obj.conversation_id) convId = String(obj.conversation_id);
        if (obj.event === "error" || obj.result?.is_error || obj.result?.error) {
          const detail = obj.error || obj.result?.error || obj.result?.response || obj.message;
          cliError = typeof detail === "string" ? detail : String(detail?.message || "Antigravity 请求失败");
          return;
        }
        if (obj.event === "step_update" && obj.step_update) {
          receivedStep = true;
          const su = obj.step_update;
          if (su.usage) {
            usage = su.usage;
            lastStepUsage = su.usage;
            const stepCtx = stepContextTokensOf(su.usage, true);
            if (stepCtx > 0) {
              emittedStepUsage = true;
              onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: stepCtx, size: ctxWindowSize}});
            }
          }
          const stepKey = String(su.step_index ?? "0");
          const isThinkingStep = su.step_type === "thinking" || su.step_type === "thought";
          const isResponseStep = su.step_type === "agent_response";
          const stepErrText = String(su.error_message || su.error || "").trim();
          if (su.state === "ERROR" && (isThinkingStep || isResponseStep) && stepErrText) {
            // 对齐 Antigravity 原生 oneharness / render 语义：思考或回复步骤带错误原因标为 ERROR 时立即回滚未提交步骤，避免重试叠出重复思考。
            stepThoughtEmitted.delete(stepKey);
            stepTextEmitted.delete(stepKey);
            fullText = fullText.slice(0, committedFullTextLen);
            onEvent({
              kind: "agy-step-error",
              stepIndex: su.step_index ?? null,
              stepType: su.step_type || "",
              reason: stepErrText,
            });
          } else {
            const rawThoughtDelta = su.thinking_delta ?? su.thought_delta ?? su.reasoning_delta ?? (isThinkingStep ? su.text_delta : null);
            const rawThoughtFull = isThinkingStep
              ? (su.thinking ?? su.thought ?? su.text ?? null)
              : (su.thinking ?? su.thought ?? null);
            const thoughtChunk = extractStepUpdateDelta(
              stepThoughtEmitted,
              stepKey,
              rawThoughtDelta != null ? String(rawThoughtDelta) : null,
              rawThoughtFull != null ? String(rawThoughtFull) : null,
            );
            if (thoughtChunk) {
              onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", content: {type: "text", text: thoughtChunk}}});
            }
            if (!isThinkingStep) {
              const textDelta = extractStepUpdateDelta(
                stepTextEmitted,
                stepKey,
                su.text_delta != null ? String(su.text_delta) : null,
                isResponseStep && su.text != null ? String(su.text) : null,
              );
              if (textDelta) {
                fullText += textDelta;
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: textDelta}}});
              }
            }
            if (su.state === "DONE" || su.state === "ERROR") {
              stepThoughtEmitted.delete(stepKey);
              stepTextEmitted.delete(stepKey);
              if (isThinkingStep) {
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
              } else if (isResponseStep) {
                if (su.state === "DONE") committedFullTextLen = fullText.length;
                // Some models emit their reasoning inside the response step.
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
              }
            }
          }
          const planEntries = Array.isArray(su.steps) ? su.steps
            : Array.isArray(su.todos) ? su.todos
            : Array.isArray(su.plan) ? su.plan
            : null;
          const planMarkdown = typeof su.plan_markdown === "string" ? su.plan_markdown
            : (su.step_type === "plan" && typeof (su.text || su.content) === "string" ? (su.text || su.content) : null);
          if (planEntries || planMarkdown) {
            onEvent({
              kind: "acp-update",
              update: {
                sessionUpdate: "plan",
                ...(planEntries ? {entries: parsePlanSteps(planEntries)} : {}),
                ...(planMarkdown ? {markdown: planMarkdown} : {}),
                ...(su.explanation ? {explanation: String(su.explanation)} : {}),
              },
            });
          }
          const toolDetails = su.step_type ? agyToolDetails(su) : null;
          if (toolDetails) {
            committedFullTextLen = fullText.length;
            const st = toolDetails.status;
            const tid = `agy-step-${su.step_index ?? 0}`;
            const kind = seenTools.has(tid) ? "tool_call_update" : "tool_call";
            seenTools.add(tid);
            if (st === "in_progress") activeTools.add(tid);
            else activeTools.delete(tid);
            onEvent({
              kind: "acp-update",
              update: {
                sessionUpdate: kind,
                toolCallId: tid,
                ...toolDetails,
              },
            });
          }
        } else if (obj.event === "result" && obj.result) {
          resultStatus = String(obj.result.status || "").toUpperCase();
          resultError = obj.result.error?.message || obj.result.error || obj.result.message || null;
          if (obj.result.conversation_id) convId = String(obj.result.conversation_id);
          if (obj.result.usage) usage = obj.result.usage;
          if (resultStatus === "SUCCESS" && !cliError && !fullText && typeof obj.result.response === "string") {
            fullText = obj.result.response;
            if (!isSoftAgentErrorReply(fullText)) {
              onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: fullText}}});
            }
          }
          onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
          onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
          // 若本轮 step_update 尚未上报过 usage_update，再用 result 兜底上报，避免重复发射一条虚增的 llmSteps 记录
          if (!emittedStepUsage) {
            const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
            if (ctxUsed > 0) {
              onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: ctxUsed, size: ctxWindowSize}});
            }
          }
        }
      });
      child.stderr.setEncoding("utf8");
      child.stderr.on("data", d => {
        const s = String(d || "");
        if (/retrying|attempt|http_helpers|streamGenerateContent/i.test(s)) lastProgressAt = Date.now();
        stderrTail = (stderrTail + s).slice(-4096);
        const combined = stderrLineRemainder + s;
        const lines = combined.split(/\r?\n/);
        stderrLineRemainder = lines.pop() || "";
        for (const errLine of lines) {
          const parsed = parseAgyInternalRetryLine(errLine);
          if (parsed) {
            stepThoughtEmitted.clear();
            stepTextEmitted.clear();
            fullText = fullText.slice(0, committedFullTextLen);
            onEvent({kind: "agy-internal-retry", info: parsed});
          }
        }
      });
      child.once("error", err => {
        if (settled) return;
        settled = true;
        if (timeoutTimer) clearTimeout(timeoutTimer);
        clearInterval(stallTimer);
        this.activeProcs.delete(child);
        reject(err);
      });
      // 等待 stdout/readline 与子进程完全关闭（close 而非 exit），防止尾部 result/usage 行被截断
      let rlClosed = false;
      let procClosed = false;
      let exitCode = null, exitSignal = null;
      const maybeFinish = () => {
        if (settled || !rlClosed || !procClosed) return;
        settled = true;
        if (timeoutTimer) clearTimeout(timeoutTimer);
        clearInterval(stallTimer);
        this.activeProcs.delete(child);
        if (timedOutError) {
          timedOutError.promptStarted = receivedStep;
          if (convId) timedOutError.remoteSessionId = convId;
          reject(timedOutError);
          return;
        }
        if (stalledError) {
          stalledError.promptStarted = receivedStep;
          if (convId) stalledError.remoteSessionId = convId;
          reject(stalledError);
          return;
        }
        const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
        const contextUsage = ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null;
        if (child.solbraidCancelled || exitSignal === "SIGTERM" || exitSignal === "SIGINT") {
          resolve({text: fullText, stopReason: "cancelled", remoteSessionId: convId, usage, contextUsage});
        } else if (exitCode === 0 && !cliError && resultStatus === "SUCCESS") {
          resolve({text: fullText, stopReason: "end_turn", remoteSessionId: convId, usage, contextUsage});
        } else {
          const detail = cliError || (exitCode === 0
            ? (resultError ? String(resultError) : `Antigravity 未返回成功结果（${resultStatus || "输出提前结束"}）`)
            : agyFailureMessage(resultError, stderrTail, exitCode ?? exitSignal));
          const normalizedDetail = detail.length > 2000 ? detail.slice(0, 2000) : detail;
          const error = new Error(normalizedDetail || `Antigravity Stream-JSON 退出（${exitCode ?? exitSignal}）`);
          error.promptStarted = receivedStep;
          if (convId) error.remoteSessionId = convId;
          if (remoteSessionId && !receivedStep && !fullText && missingNativeConversation(detail) && !isAgyModelCatalogError(detail)) {
            error.code = "AGY_CONVERSATION_NOT_FOUND";
          }
          reject(error);
        }
      };
      rl.once("close", () => { rlClosed = true; maybeFinish(); });
      child.once("close", (code, signal) => { exitCode = code; exitSignal = signal; procClosed = true; maybeFinish(); });
    });
  }

  async cancel() {
    this.cancelGeneration++;
    if (this.persistent?.child) this.persistent.child.solbraidCancelled = true;
    this._killPersistent();
    for (const child of this.activeProcs) {
      child.solbraidCancelled = true;
      try {
        if (process.platform !== "win32" && child.pid) process.kill(-child.pid, "SIGTERM");
        else child.kill("SIGTERM");
      } catch {}
    }
  }

  close() {
    this.closed = true;
    void this.cancel();
    for (const f of this.settingsFiles) {
      fs.rm(f, {force: true}).catch(() => {});
    }
    this.settingsFiles.clear();
  }
}

async function queryAgyCatalog(extraApiKey = null) {
  const env = baseEnv(manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv, extraApiKey);
  const bin = antigravityInstallation.binary;
  const models = [];
  let rawModels = "";
  try {
    const {stdout, stderr} = await execFileAsync(bin, ["models"], {timeout: 20_000, maxBuffer: 512 * 1024, env});
    rawModels = stripAnsi((stdout || "") + "\n" + (stderr || ""));
    for (const line of rawModels.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed || /^fetching|^available|^no\s+models/i.test(trimmed)) continue;
      const parts = trimmed.split(/\t+|\s{2,}/);
      const id = (parts[0] || "").trim();
      if (!id || !/^[a-z0-9][a-z0-9._:/-]{1,120}$/i.test(id)) continue;
      const name = (parts[1] || id).trim();
      models.push({modelId: id, name});
    }
    if (models.length) cachedAgyRawModels = models;
  } catch (err) {
    rawModels = stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 600);
  }
  const mergedRawModels = mergeHiddenModelsIntoRawList(models);
  if (mergedRawModels.length) cachedAgyRawModels = mergedRawModels;
  const groupedModels = groupAgyModelsList(mergedRawModels);
  const agents = [];
  try {
    const {stdout} = await execFileAsync(bin, ["agents"], {timeout: 12_000, maxBuffer: 256 * 1024, env});
    for (const line of stripAnsi(stdout || "").split(/\r?\n/)) {
      const t = line.trim();
      if (!t || /^available|^no\s+agents|^name\b/i.test(t) || /^[-=]+$/.test(t)) continue;
      const parts = t.split(/\t+|\s{2,}/);
      const id = (parts[0] || "").replace(/^[*•-]\s*/, "").trim();
      if (id && /^[a-z0-9][a-z0-9._:/-]{0,80}$/i.test(id)) {
        agents.push({id, description: (parts[1] || "").trim()});
      }
    }
  } catch {}
  return {
    models: groupedModels,
    rawModels: models,
    groupedModels,
    agents,
    modes: [
      {id: "default", name: "默认询问", description: "编辑和执行命令前先询问确认"},
      {id: "accept-edits", name: "自动允许编辑", description: "自动放行工作区文件修改，命令仍询问"},
      {id: "auto", name: "智能自动", description: "自动放行编辑与安全命令，高风险操作前询问"},
      {id: "plan", name: "计划模式", description: "先分析制定执行计划再实施"},
      {id: "bypass", name: "完全访问", description: "启动 --dangerously-skip-permissions 跳过全部确认"},
    ],
    efforts: ["low", "medium", "high", "xhigh", "max"],
    raw: rawModels.slice(0, 1000),
  };
}

async function handleAgyPlugins(params = {}) {
  const action = String(params.action || "list");
  const env = baseEnv(manifests.get("antigravity") || null, null);
  const bin = antigravityInstallation.binary;
  if (action === "list") {
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["plugin", "list", "--json"], {timeout: 15_000, env});
      const text = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
      const plugins = [];
      try {
        const parsed = JSON.parse(stdout.trim());
        const arr = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.plugins) ? parsed.plugins : []);
        for (const p of arr) {
          if (p && p.name) plugins.push({name: String(p.name), enabled: p.enabled !== false, description: String(p.description || ""), version: String(p.version || "")});
        }
      } catch {
        for (const line of text.split(/\r?\n/)) {
          const clean = line.trim();
          if (!clean || /^installed|^no\s+plugins|^name\s+/i.test(clean) || /^[-=]+$/.test(clean)) continue;
          const m = /^(?:[✓✗●○*-]\s*)?([a-zA-Z0-9._/@-]+)(?:\s+\(([^)]+)\))?(?:\s*[-–:]\s*(.*))?$/.exec(clean);
          if (m) {
            const disabled = /\bdisabled\b|停用|禁用/i.test(clean);
            plugins.push({name: m[1], enabled: !disabled, version: m[2] || "", description: (m[3] || "").trim()});
          }
        }
      }
      return {plugins, raw: text.slice(0, 2000)};
    } catch (err) {
      return {plugins: [], raw: stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 1000)};
    }
  }
  if (action === "import") {
    const source = String(params.source || "").trim();
    const args = source && ["claude", "gemini"].includes(source) ? ["plugin", "import", source] : ["plugin", "import"];
    const {stdout, stderr} = await execFileAsync(bin, args, {timeout: 30_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:~-]{1,180}$/.test(name)) throw new Error("插件名或目标无效");
  if (["enable", "disable", "install", "uninstall"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["plugin", action, name], {timeout: action === "install" ? 120_000 : 25_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Antigravity 插件操作：" + action);
}

async function resolveClaudeCliBin(env) {
  const candidates = [
    process.env.SOLBRAID_CLAUDE_BIN,
    "/opt/galiais-codex/usr/lib/chatgpt/resources/claude",
    "claude",
  ].filter(Boolean);
  for (const cand of candidates) {
    if (cand.includes("/")) {
      const ok = await fs.access(cand, fsConstants.X_OK).then(() => true, () => false);
      if (ok) return cand;
    } else {
      const found = await which(cand, env).catch(() => null);
      if (found) return found;
    }
  }
  return "claude";
}

async function handleClaudePlugins(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "claude").trim();
  const env = baseEnv(manifests.get(agentId) || manifests.get("claude") || null, null);
  const bin = await resolveClaudeCliBin(env);
  if (action === "list") {
    try {
      const {stdout} = await execFileAsync(bin, ["plugin", "list", "--json", "--available"], {timeout: 25_000, env, maxBuffer: 8 * 1024 * 1024});
      const parsed = JSON.parse(String(stdout || "{}").trim() || "{}");
      const rawInstalled = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.installed) ? parsed.installed : []);
      const rawAvailable = Array.isArray(parsed?.available) ? parsed.available : [];
      const installed = rawInstalled.map(p => ({
        id: String(p.id || p.pluginId || p.name || ""),
        name: String(p.displayName || p.name || p.id || ""),
        description: String(p.summary || p.description || ""),
        version: String(p.version && p.version !== "unknown" ? p.version : ""),
        scope: String(p.scope || "user"),
        category: String(p.category || ""),
        enabled: p.enabled !== false,
        installed: true,
        builtin: String(p.id || "").endsWith("@builtin"),
        marketplace: String(p.id || "").includes("@") ? String(p.id).split("@").slice(1).join("@") : "",
      })).filter(p => p.id);
      const installedIds = new Set(installed.map(p => p.id));
      const available = rawAvailable
        .map(p => ({
          id: String(p.pluginId || p.id || p.name || ""),
          name: String(p.name || p.displayName || p.pluginId || ""),
          description: String(p.description || p.summary || ""),
          version: String(p.version || ""),
          scope: "marketplace",
          category: String(p.category || ""),
          enabled: false,
          installed: false,
          builtin: false,
          marketplace: String(p.marketplaceName || (String(p.pluginId || "").includes("@") ? String(p.pluginId).split("@").slice(1).join("@") : "")),
        }))
        .filter(p => p.id && !installedIds.has(p.id))
        .slice(0, 120);
      return {installed, available};
    } catch (err) {
      return {installed: [], available: [], error: stripAnsi(err.stderr || err.message || "").slice(0, 400)};
    }
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:~-]{1,180}$/.test(name)) throw new Error("Claude 插件标识无效");
  if (["enable", "disable", "install", "uninstall", "update"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["plugin", action, name], {
      timeout: action === "install" || action === "update" ? 120_000 : 30_000,
      env,
      maxBuffer: 4 * 1024 * 1024,
    });
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Claude 插件操作：" + action);
}

async function handlePiPackages(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const manifest = manifests.get(agentId) || manifests.get("pi") || null;
  const env = baseEnv(manifest, null);
  const cwd = params.cwd && path.isAbsolute(String(params.cwd)) ? String(params.cwd) : path.join(HOME, "workspace");
  const bin = (await which(manifest?.launch?.command || "pi", env).catch(() => null)) || manifest?.launch?.command || "pi";
  if (action === "list") {
    const eco = await extSync.inspectAgentEcosystem({agentId, cwd, home: homeForAgent(agentId)});
    return {packages: eco.piPackages || [], extensions: eco.piExtensions || [], prompts: eco.piPrompts || []};
  }
  if (action === "update") {
    const source = String(params.source || "").trim();
    const args = source ? ["update", source] : ["update"];
    const {stdout, stderr} = await execFileAsync(bin, args, {cwd, env, timeout: 180_000, maxBuffer: 4 * 1024 * 1024});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  const source = String(params.source || "").trim();
  if (!source || !/^[a-zA-Z0-9._/@:+~=-]{1,220}$/.test(source)) throw new Error("Pi 扩展包地址无效（支持 npm:pkg、git:url 或本地路径）");
  if (action === "install" || action === "remove") {
    const args = [action, ...(params.local ? ["-l"] : []), source];
    const {stdout, stderr} = await execFileAsync(bin, args, {cwd, env, timeout: action === "install" ? 180_000 : 45_000, maxBuffer: 4 * 1024 * 1024});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Pi 扩展包操作：" + action);
}

async function handleAgyMcp(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = isAgyEngine(params.agentId) ? String(params.agentId) : "antigravity";
  const env = baseEnv(manifests.get(agentId) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
  const bin = antigravityInstallation.binary;
  if (action === "list") {
    const {stdout, stderr} = await execFileAsync(bin, ["mcp", "list"], {timeout: 15_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()};
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:-]{1,128}$/.test(name)) throw new Error("MCP 服务名无效");
  if (["enable", "disable", "remove"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["mcp", action, name], {timeout: 20_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1000)};
  }
  throw new Error("不支持的 Antigravity MCP 操作：" + action);
}

async function handlePiSettings(params = {}) {
  const action = String(params.action || "read").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const piDir = piAgentDirForAgent(agentId);
  const settingsFile = path.join(piDir, "settings.json");
  let current = {};
  try {
    const raw = await fs.readFile(settingsFile, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) current = parsed;
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  const toSnapshot = (cfg) => ({
    steeringMode: cfg.steeringMode === "all" ? "all" : "one-at-a-time",
    followUpMode: cfg.followUpMode === "all" ? "all" : "one-at-a-time",
    autoCompaction: cfg?.compaction?.enabled !== false,
    autoRetry: cfg?.retry?.enabled !== false,
    codemode: piCodemodeEnabled(cfg) ? "on" : "off",
    cacheWarming: ["off", "streaming", "idle"].includes(cfg.cacheWarming) ? cfg.cacheWarming : "idle",
    enableSkillCommands: cfg.enableSkillCommands !== false,
    defaultThinkingLevel: String(cfg.defaultThinkingLevel || "medium"),
  });
  if (action === "read") {
    return {settings: toSnapshot(current)};
  }
  if (action === "patch") {
    const patch = params.patch && typeof params.patch === "object" ? params.patch : {};
    const next = {...current};
    if (patch.steeringMode === "all" || patch.steeringMode === "one-at-a-time") next.steeringMode = patch.steeringMode;
    if (patch.followUpMode === "all" || patch.followUpMode === "one-at-a-time") next.followUpMode = patch.followUpMode;
    if (typeof patch.autoCompaction === "boolean") next.compaction = {...(next.compaction || {}), enabled: patch.autoCompaction};
    if (typeof patch.autoRetry === "boolean") next.retry = {...(next.retry || {}), enabled: patch.autoRetry};
    if (patch.codemode === "on" || patch.codemode === "off") {
      const updated = setPiCodemodeEnabled(next, patch.codemode === "on");
      for (const key of Object.keys(next)) delete next[key];
      Object.assign(next, updated);
      const mcpFile = path.join(piDir, "mcp.json");
      const mcp = await readJsonObject(mcpFile);
      await writeJsonAtomic(mcpFile, {...mcp, autoEnableCodemode: patch.codemode === "on"});
    }
    if (["off", "streaming", "idle"].includes(patch.cacheWarming)) next.cacheWarming = patch.cacheWarming;
    if (typeof patch.enableSkillCommands === "boolean") next.enableSkillCommands = patch.enableSkillCommands;
    if (typeof patch.defaultThinkingLevel === "string" && ["off", "minimal", "low", "medium", "high", "xhigh", "max"].includes(patch.defaultThinkingLevel)) {
      next.defaultThinkingLevel = patch.defaultThinkingLevel;
    }
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${settingsFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, settingsFile);
    return {ok: true, settings: toSnapshot(next)};
  }
  throw new Error("不支持的 Pi 设置操作：" + action);
}

async function handleToolOrchestrationSettings(params = {}) {
  const action = String(params.action || "read").trim().toLowerCase();
  const agentId = String(params.agentId || "").trim();
  if (!agentId) throw new Error("缺少 agentId");
  const manifest = manifests.get(agentId);
  const baseEngineId = String(manifest?.baseEngineId || (agentId.startsWith("pi_") ? "pi" : agentId)).trim();
  const piDir = piAgentDirForAgent(agentId);
  const ompDir = ompAgentDirectory();
  // OMP reads config.yml first, then config.yaml; keep an existing YAML file in place.
  let ompConfigFile = path.join(ompDir, "config.yml");
  const ompConfigYaml = path.join(ompDir, "config.yaml");
  const ymlExists = await fs.stat(ompConfigFile).then(stat => stat.isFile()).catch(() => false);
  const yamlExists = await fs.stat(ompConfigYaml).then(stat => stat.isFile()).catch(() => false);
  if (!ymlExists && yamlExists) ompConfigFile = ompConfigYaml;
  const paths = {
    piSettingsFile: path.join(piDir, "settings.json"),
    piMcpFile: path.join(piDir, "mcp.json"),
    ompConfigFile,
    openCodeConfigFile: openCodeConfigFile(),
  };
  if (action === "read") {
    return {settings: await readToolOrchestration({agentId, baseEngineId, paths})};
  }
  if (action === "patch") {
    const patch = params.patch && typeof params.patch === "object" && !Array.isArray(params.patch) ? params.patch : {};
    return {ok: true, settings: await patchToolOrchestration({agentId, baseEngineId, paths, patch})};
  }
  throw new Error("不支持的工具编排设置操作：" + action);
}

async function handlePiAuth(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const piDir = piAgentDirForAgent(agentId);
  const authFile = path.join(piDir, "auth.json");
  let authData = {};
  try {
    const raw = await fs.readFile(authFile, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) authData = parsed;
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  const summarize = (data) => Object.entries(data)
    .filter(([, v]) => v && typeof v === "object")
    .map(([provider, v]) => ({
      provider,
      type: String(v.type || (v.key ? "api_key" : (v.access || v.refresh ? "oauth" : "configured"))),
      hasExpiry: typeof v.expires === "number" && v.expires > 0,
      expires: typeof v.expires === "number" ? v.expires : 0,
    }));
  if (action === "list") {
    return {providers: summarize(authData)};
  }
  const provider = String(params.provider || "").trim().toLowerCase();
  if (!provider || !/^[a-z0-9][a-z0-9._-]{0,63}$/.test(provider)) throw new Error("Pi 服务商标识无效");
  if (action === "set-key") {
    const apiKey = String(params.apiKey || "").trim();
    if (!apiKey || apiKey.length > 512) throw new Error("API Key 不能为空或过长");
    const next = {...authData, [provider]: {type: "api_key", key: apiKey}};
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${authFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, authFile);
    return {ok: true, providers: summarize(next)};
  }
  if (action === "remove") {
    const next = {...authData};
    delete next[provider];
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${authFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, authFile);
    return {ok: true, providers: summarize(next)};
  }
  throw new Error("不支持的 Pi 认证操作：" + action);
}

async function listAgyArtifacts() {
  const dirs = [
    path.join(HOME, ".gemini", "antigravity-cli", "brain"),
    path.join(HOME, ".gemini", "antigravity", "brain"),
  ];
  const out = [];
  const seen = new Set();
  for (const brainDir of dirs) {
    const convDirs = await fs.readdir(brainDir, {withFileTypes: true}).catch(() => []);
    for (const d of convDirs) {
      if (!d.isDirectory()) continue;
      const fullConv = path.join(brainDir, d.name);
      const files = await fs.readdir(fullConv, {withFileTypes: true}).catch(() => []);
      for (const f of files) {
        if (!f.isFile() || f.name.startsWith(".")) continue;
        if (!/\.(md|html|svg|tex|txt|json|csv|png|jpg|webp|pdf)$/i.test(f.name)) continue;
        const fullPath = path.join(fullConv, f.name);
        if (seen.has(fullPath)) continue;
        seen.add(fullPath);
        const st = await fs.stat(fullPath).catch(() => null);
        if (!st) continue;
        out.push({
          id: `${d.name}/${f.name}`,
          name: f.name,
          path: fullPath,
          size: st.size,
          updatedAt: st.mtimeMs,
          sessionDir: d.name,
        });
      }
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt);
  return {artifacts: out.slice(0, 60)};
}

const BRAIN_MD_EXT_RE = /\.(md|markdown)$/i;
const BRAIN_IGNORE_FILE_RE = /(?:^|\.)metadata\.json$|\.resolved(?:\.\d+)?$/i;


function extractHubPlanTitle(markdown, fallbackPath = "") {
  const lines = String(markdown || "").split(/\r?\n/);
  for (const raw of lines) {
    const t = raw.trim();
    if (t.startsWith("#")) {
      const cleaned = t.replace(/^#+/, "").trim().slice(0, 48);
      if (cleaned) return cleaned;
    }
  }
  const base = path.basename(String(fallbackPath || "")).replace(/\.(md|markdown)$/i, "").toLowerCase();
  if (base === "implementation_plan") return "实施计划";
  if (base === "walkthrough") return "实施总结";
  if (base === "task") return "任务清单";
  return base ? base.slice(0, 40) : "执行计划";
}

function getBrainDirsForSession(remoteSessionId, agentId = "antigravity") {
  const sid = String(remoteSessionId || "").trim();
  if (!sid || !/^[a-zA-Z0-9._-]{4,120}$/.test(sid)) return [];
  const gDir = geminiDirForAgent(agentId);
  return [
    path.join(gDir, "antigravity-cli", "brain", sid),
    path.join(gDir, "antigravity", "brain", sid),
  ];
}

function inferBrainArtifactMeta(fileName, content, companionMeta = null) {
  const lower = String(fileName || "").toLowerCase();
  const metaType = String(companionMeta?.artifactType || companionMeta?.ArtifactType || "").toLowerCase();
  let artifactType = "artifact";
  if (lower === "implementation_plan.md" || lower === "plan.md" || metaType.includes("implementation_plan")) {
    artifactType = "implementation_plan";
  } else if (lower === "walkthrough.md" || metaType.includes("walkthrough")) {
    artifactType = "walkthrough";
  } else if (lower === "task.md" || metaType.includes("task")) {
    artifactType = "task";
  }
  const explicitFeedback = companionMeta?.requestFeedback ?? companionMeta?.RequestFeedback;
  const requestFeedback = typeof explicitFeedback === "boolean"
    ? explicitFeedback
    : artifactType === "implementation_plan";
  const summary = String(companionMeta?.summary || companionMeta?.Summary || "").trim();
  return {
    artifactType,
    requestFeedback,
    summary,
    title: extractHubPlanTitle(content, fileName),
  };
}

async function snapshotBrainArtifacts(remoteSessionId, agentId = "antigravity") {
  const mtimes = new Map();
  for (const dir of getBrainDirsForSession(remoteSessionId, agentId)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      const st = await fs.stat(fullPath).catch(() => null);
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      if (st) mtimes.set(fullPath, Math.max(st.mtimeMs, metaSt?.mtimeMs || 0));
    }
  }
  return mtimes;
}

async function collectSessionBrainPlans(remoteSessionId, baselineMtimes = null, agentId = "antigravity") {
  const results = [];
  const seen = new Set();
  for (const dir of getBrainDirsForSession(remoteSessionId, agentId)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      if (seen.has(fullPath)) continue;
      seen.add(fullPath);
      const st = await fs.stat(fullPath).catch(() => null);
      if (!st || st.size === 0 || st.size > 262_144) continue;
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      const effectiveMtime = Math.max(st.mtimeMs, metaSt?.mtimeMs || 0);
      if (baselineMtimes && effectiveMtime <= (baselineMtimes.get(fullPath) || 0)) continue;
      const content = await fs.readFile(fullPath, "utf8").catch(() => "");
      if (!content.trim()) continue;
      if (baselineMtimes) baselineMtimes.set(fullPath, effectiveMtime);
      let companionMeta = null;
      const metaRaw = await fs.readFile(`${fullPath}.metadata.json`, "utf8").catch(() => "");
      if (metaRaw) {
        try { companionMeta = JSON.parse(metaRaw); } catch {}
      }
      const meta = inferBrainArtifactMeta(ent.name, content, companionMeta);
      results.push({
        id: `brain-${ent.name.replace(/[^a-zA-Z0-9._-]/g, "_")}`,
        path: fullPath,
        title: meta.title,
        markdown: content.slice(0, 160_000),
        requestFeedback: meta.requestFeedback,
        summary: meta.summary,
        artifactType: meta.artifactType,
        updatedAt: effectiveMtime,
      });
    }
  }
  results.sort((a, b) => a.updatedAt - b.updatedAt);
  return results;
}

function commitTurnStep(turn) {
  if (!turn) return;
  if (turn.currentThought && !turn.currentThought.completedAtMs) {
    turn.currentThought.completedAtMs = Date.now();
  }
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.committedTextLength = String(turn.text || "").length;
  turn.committedThoughtCount = Array.isArray(turn.thoughts) ? turn.thoughts.length : 0;
  turn.committedTimelineLength = Array.isArray(turn.timelineOrder) ? turn.timelineOrder.length : 0;
  turn.committedThoughtSeq = turn.nextThoughtSeq || 0;
  turn.committedAgentSeq = turn.nextAgentSeq || 0;
}

function rollbackUncommittedTurnStep(turn) {
  if (!turn) return;
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.softError = null;
  const cText = typeof turn.committedTextLength === "number" ? turn.committedTextLength : 0;
  const cThoughts = typeof turn.committedThoughtCount === "number" ? turn.committedThoughtCount : 0;
  const cTimeline = typeof turn.committedTimelineLength === "number" ? turn.committedTimelineLength : 0;
  turn.text = String(turn.text || "").slice(0, cText);
  if (Array.isArray(turn.thoughts) && turn.thoughts.length > cThoughts) {
    turn.thoughts.splice(cThoughts);
  }
  if (Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > cTimeline) {
    turn.timelineOrder.splice(cTimeline);
  }
  if (typeof turn.committedThoughtSeq === "number") {
    turn.nextThoughtSeq = turn.committedThoughtSeq;
  }
  if (typeof turn.committedAgentSeq === "number") {
    turn.nextAgentSeq = turn.committedAgentSeq;
  }
  turn.stepFirstTokenAt = 0;
  turn.stepLastTokenAt = 0;
  turn.stepOutChars = 0;
  turn.stepThoughtChars = 0;
}

function rebuildTurnAgentText(turn) {
  if (!turn || !Array.isArray(turn.timelineOrder)) return "";
  return turn.timelineOrder
    .filter(e => e && e.type === "agent" && e.ref && typeof e.ref.text === "string")
    .map(e => e.ref.text)
    .join("");
}

/**
 * 从当前轮次（拦截到的单块软错、分片拼成的软错气泡、或末尾拼接的 `\n⚠ ...` 软错）中提取并剥离错误，
 * 确保软错不会作为普通助手正文落盘，同时完整保留其之前的思考/工具/正常进度回复。
 */
function extractTurnSoftError(turn, replyText = "") {
  if (turn?.softError) {
    const found = turn.softError;
    turn.softError = null;
    return found;
  }
  if (turn && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
    for (let i = turn.timelineOrder.length - 1; i >= 0; i--) {
      const entry = turn.timelineOrder[i];
      if (!entry || entry.type !== "agent" || !entry.ref) continue;
      const segText = String(entry.ref.text || "");
      if (isSoftAgentErrorReply(segText)) {
        turn.timelineOrder.splice(i, 1);
        if (turn.currentMessage === entry.ref) turn.currentMessage = null;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: segText.trim(),
          message: stripSoftErrorPrefix(segText) || segText.trim(),
          retryable: isSoftNetworkReply(segText),
          httpStatus: extractHttpStatusFromSoftError(segText),
          trimmedReplyText: turn.text,
        };
      }
      const split = splitTrailingSoftAgentError(segText);
      if (split) {
        entry.ref.text = split.body;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: split.rawError,
          message: split.error,
          retryable: isSoftNetworkReply(split.rawError),
          httpStatus: extractHttpStatusFromSoftError(split.rawError),
          trimmedReplyText: turn.text,
        };
      }
      break;
    }
  }
  const rawReply = String(replyText || "");
  if (isSoftAgentErrorReply(rawReply)) {
    if (turn) turn.text = "";
    return {
      raw: rawReply.trim(),
      message: stripSoftErrorPrefix(rawReply) || rawReply.trim(),
      retryable: isSoftNetworkReply(rawReply),
      httpStatus: extractHttpStatusFromSoftError(rawReply),
      trimmedReplyText: "",
    };
  }
  const splitReply = splitTrailingSoftAgentError(rawReply);
  if (splitReply) {
    if (turn) turn.text = splitReply.body;
    return {
      raw: splitReply.rawError,
      message: splitReply.error,
      retryable: isSoftNetworkReply(splitReply.rawError),
      httpStatus: extractHttpStatusFromSoftError(splitReply.rawError),
      trimmedReplyText: splitReply.body,
    };
  }
  return null;
}

/** 将轮次内已产生的思考/工具/计划/回执/正常正文持久化至会话记录，自动剔除软错误片段。 */
function persistTurnTimelineEntries(record, turn, doneAt, turnStartMs) {
  let thoughtIdx = 0;
  let agentIdx = 0;
  let replySaved = false;
  const cleanedTimeline = deduplicateTimelineThoughts(turn.timelineOrder);
  const committedTurnAgentTexts = [];
  for (const entry of cleanedTimeline) {
    if (entry.type === "thought") {
      const th = entry.ref;
      const cleaned = String(th.text || "").trim();
      if (cleaned) {
        record.messages.push({
          id: th.id || `thought-${doneAt}-${thoughtIdx++}`,
          role: "thought",
          text: cleaned,
          startedAtMs: th.startedAtMs || turnStartMs,
          completedAtMs: th.completedAtMs || doneAt,
          ts: th.startedAtMs || doneAt,
        });
      }
    } else if (entry.type === "agent") {
      const ag = entry.ref;
      const split = splitTrailingSoftAgentError(ag?.text);
      const candidateText = split ? split.body : ag?.text;
      const deduped = deduplicateTurnAgentSegment(candidateText, committedTurnAgentTexts);
      if (deduped && !isSoftAgentErrorReply(deduped)) {
        committedTurnAgentTexts.push(deduped);
        record.messages.push({
          id: ag.id || `agent-${doneAt}-${agentIdx++}`,
          role: "agent",
          text: deduped,
          ts: ag.ts || doneAt,
        });
        replySaved = true;
      }
    } else if (entry.type === "tool") {
      const t = entry.ref;
      record.messages.push({
        id: t.id,
        role: "tool",
        name: t.name,
        kind: t.kind || "",
        command: t.command,
        cwd: t.cwd,
        input: t.input || "",
        result: t.result || "",
        diffs: Array.isArray(t.diffs) && t.diffs.length ? t.diffs : undefined,
        exitCode: typeof t.exitCode === "number" ? t.exitCode : undefined,
        status: t.status === "running" ? "completed" : t.status,
        durationMs: t.durationMs,
        ts: t.ts || doneAt,
      });
    } else if (entry.type === "plan") {
      const p = entry.ref;
      if (p.text && p.text.trim()) {
        record.messages.push({
          id: p.id,
          role: "plan",
          title: p.title,
          text: p.text,
          filePath: p.filePath,
          status: p.status || "completed",
          requestFeedback: Boolean(p.requestFeedback),
          summary: p.summary || undefined,
          artifactType: p.artifactType || "plan",
          ts: p.ts || doneAt,
        });
      }
    } else if (entry.type === "receipt") {
      const r = entry.ref;
      record.messages.push({
        id: r.id,
        role: "receipt",
        kind: r.kind || "question",
        title: r.title || "交互记录",
        entries: Array.isArray(r.entries) ? r.entries : [],
        status: r.status || "completed",
        ts: r.ts || doneAt,
      });
    }
  }
  if (Array.isArray(turn.planSteps)) {
    record.plan = turn.planSteps;
    record.planExplanation = turn.planExplanation || null;
  }
  return {replySaved, committedTurnAgentTexts};
}

/** 读取历史会话时自动升级旧版以 `role: "agent"` 落盘的 `⚠ ...` 软错误为错误 Notice，保持旧会话即开即修。 */
function normalizeStoredHubMessages(list) {
  if (!Array.isArray(list) || list.length === 0) return [];
  const out = [];
  for (const msg of list) {
    if (!msg || typeof msg !== "object") continue;
    if (msg.role === "agent" && typeof msg.text === "string") {
      if (isSoftAgentErrorReply(msg.text)) {
        out.push({
          id: msg.id,
          role: "notice",
          text: stripSoftErrorPrefix(msg.text) || msg.text.trim(),
          error: true,
          ts: msg.ts,
        });
        continue;
      }
      const split = splitTrailingSoftAgentError(msg.text);
      if (split) {
        out.push({...msg, text: split.body});
        out.push({
          id: `${msg.id || "agent"}-err`,
          role: "notice",
          text: split.error,
          error: true,
          ts: msg.ts,
        });
        continue;
      }
    } else if (msg.role === "notice" && msg.error && typeof msg.text === "string") {
      const stripped = stripSoftErrorPrefix(msg.text);
      if (stripped && stripped !== msg.text) {
        out.push({...msg, text: stripped});
        continue;
      }
    }
    out.push(msg);
  }
  return out;
}

function deduplicateTurnAgentSegment(rawText, priorTexts = []) {
  let text = String(rawText || "").trim();
  if (!text) return "";
  for (const prior of priorTexts) {
    const cleanPrior = String(prior || "").trim();
    if (!cleanPrior) continue;
    if (text === cleanPrior) return "";
    if (cleanPrior.length >= 12 && text.startsWith(cleanPrior)) {
      text = text.slice(cleanPrior.length).trim();
      if (!text) return "";
    }
  }
  return text;
}

function upsertTurnPlan(turn, planObj) {
  const key = planObj.filePath || planObj.id;
  const existing = turn.planMap.get(key);
  if (existing) {
    Object.assign(existing, planObj);
  } else {
    const rec = {...planObj, ts: Date.now()};
    turn.planMap.set(key, rec);
    turn.timelineOrder.push({type: "plan", ref: rec});
  }
}

function recordTurnPlanUpdate(turn, upd) {
  turn.serverAccepted = true;
  const planMd = typeof upd.markdown === "string" ? upd.markdown : (typeof upd.text === "string" ? upd.text : (typeof upd.plan === "string" ? upd.plan : ""));
  const artifactType = upd.artifactType || (/^task\.md$/i.test(path.basename(String(upd.path || "").replaceAll("\\", "/"))) ? "task" : "plan");
  const steps = Array.isArray(upd.entries) || upd.clear === true ? parsePlanSteps(upd.entries)
    : artifactType === "task" && planMd.trim() ? parsePlanChecklist(planMd) : null;
  if (steps !== null) {
    turn.planSteps = steps;
    turn.planExplanation = steps.length ? String(upd.explanation || upd.title || turn.planExplanation || "") : null;
  }
  if (planMd.trim()) {
    upsertTurnPlan(turn, {
      id: String(upd.id || `plan-${Date.now()}`),
      title: String(upd.title || extractHubPlanTitle(planMd, upd.path)),
      text: planMd,
      filePath: upd.path ? String(upd.path) : undefined,
      status: upd.requestFeedback ? "running" : "completed",
      requestFeedback: Boolean(upd.requestFeedback),
      summary: upd.summary ? String(upd.summary) : undefined,
      artifactType: String(artifactType),
    });
  }
}

/**
 * ACP clients render file edits from `content` diff blocks. Pi and some OMP edit
 * modes return the patch/diff only inside `rawOutput.details`, so synthesize the
 * block from there when the agent did not send one. Mutates the forwarded update
 * so both the transcript and the live client see the same diff.
 */
function attachDerivedToolDiffs(upd, turn, tid) {
  if (!upd || (upd.sessionUpdate !== "tool_call" && upd.sessionUpdate !== "tool_call_update")) return;
  const content = Array.isArray(upd.content) ? upd.content : [];
  if (content.some(block => String(block?.type || "").toLowerCase() === "diff" && block.path)) return;
  const cachedInput = toolInputObject(turn?.toolMap?.get(tid)?.input);
  const updateInput = toolInputObject(upd.rawInput);
  const fallbackPath = typeof cachedInput?.path === "string" && cachedInput.path
    ? cachedInput.path
    : (typeof updateInput?.path === "string" ? updateInput.path : "");
  const derived = derivedToolDiffBlocks(upd.rawOutput, fallbackPath);
  if (derived.length) upd.content = [...content, ...derived];
}

function recordTurnToolUpdate(turn, tid, upd, now) {
  attachDerivedToolDiffs(upd, turn, tid);
  if (!turn.metaToolNames) turn.metaToolNames = new Map();
  const incomingTitle = String(upd.title || "");
  const title = isAcpMetaToolName(incomingTitle) ? incomingTitle : turn.metaToolNames.get(tid) || incomingTitle;
  const norm = normalizeAcpMetaToolName(title);
  if (!turn.metaToolIds) turn.metaToolIds = new Set();
  let rawInput = toolInputObject(upd.rawInput);
  if (turn.metaToolIds.has(tid) || isAcpMetaToolName(title)) {
    turn.metaToolIds.add(tid);
    turn.metaToolNames.set(tid, title);
    if (!turn.metaToolInputs) turn.metaToolInputs = new Map();
    if (!turn.settledMetaTools) turn.settledMetaTools = new Set();
    if (turn.settledMetaTools.has(tid)) return;
    if (rawInput) turn.metaToolInputs.set(tid, rawInput);
    const status = normalizePlanStepStatus(upd.status);
    if (!["completed", "failed", "skipped"].includes(status)) return;
    turn.settledMetaTools.add(tid);
    rawInput = turn.metaToolInputs.get(tid);
    turn.metaToolInputs.delete(tid);
    if (status !== "completed") return;
    if (rawInput) {
      if (["update_steps", "update_plan", "todowrite", "todo_write", "set_plan"].includes(norm)) {
        const arr = rawInput.steps || rawInput.plan || rawInput.todos || rawInput.entries;
        if (Array.isArray(arr)) {
          turn.planSteps = parsePlanSteps(arr);
          turn.planExplanation = turn.planSteps.length ? String(rawInput.explanation || rawInput.summary || turn.planExplanation || "") : null;
        }
      } else if (norm === "update_focus") {
        const f = typeof rawInput.focus === "string" ? rawInput.focus : (typeof rawInput.status === "string" ? rawInput.status : "");
        if (f.trim()) turn.focusText = f.trim();
      } else if (norm === "task_boundary" && typeof rawInput.TaskName === "string") {
        turn.planSteps = advancePlanFocus(turn.planSteps || [], rawInput.TaskName, rawInput.TaskStatus, rawInput.Mode);
        if (rawInput.TaskStatus || rawInput.Mode) turn.planExplanation = String(rawInput.TaskStatus || rawInput.Mode);
      }
    }
    return;
  }
  const existing = turn.toolMap.get(tid);
  const kindStr = String(upd.kind || existing?.kind || "").toLowerCase();
  const statusValue = String(upd.status || "").toLowerCase();
  const status = statusValue === "failed" ? "failed"
    : statusValue === "completed" ? "completed"
    : ["cancelled", "canceled", "declined"].includes(statusValue) ? "declined"
    : statusValue ? "running" : existing?.status || "running";
  const contentBlocks = Array.isArray(upd.content) ? upd.content : [];
  const meta = upd._meta && typeof upd._meta === "object" ? upd._meta : {};
  const terminalInfo = meta.terminal_info && typeof meta.terminal_info === "object" ? meta.terminal_info : null;
  const terminalOutputMeta = meta.terminal_output && typeof meta.terminal_output === "object" ? meta.terminal_output : null;
  const terminalOutput = typeof terminalOutputMeta?.data === "string" ? terminalOutputMeta.data : "";
  const terminalExit = meta.terminal_exit && typeof meta.terminal_exit === "object" ? meta.terminal_exit : null;
  const terminalEvent = Boolean(terminalInfo || terminalOutputMeta || terminalExit ||
    contentBlocks.some(b => String(b?.type || "").toLowerCase() === "terminal"));
  if (!turn.terminalToolIds) turn.terminalToolIds = new Set();
  if (terminalEvent) turn.terminalToolIds.add(tid);
  const terminalCall = turn.terminalToolIds.has(tid);
  const diffs = [];
  for (const b of contentBlocks) {
    if (String(b?.type || "").toLowerCase() === "diff" && b.path) {
      const oldStr = String(b.oldText || "");
      const newStr = String(b.newText || "");
      const diffText = typeof b.diff === "string" && b.diff.length > 0
        ? b.diff.slice(0, 48_000)
        : computeUnifiedDiff(b.path, oldStr, newStr);
      diffs.push({
        path: String(b.path),
        kind: b.kind ? String(b.kind) : (!oldStr && newStr ? "add" : (oldStr && !newStr ? "delete" : "update")),
        diff: diffText,
      });
    }
  }
  const outputText = toolOutputText(upd.rawOutput, contentBlocks);
  const inputText = upd.rawInput == null ? "" : typeof upd.rawInput === "string" ? upd.rawInput : JSON.stringify(upd.rawInput);
  // Legacy pi-acp sessions carry the shell command in `title` and put bash output/exit code in `_meta`.
  // A later update without rawInput must never overwrite a command the stream already carried.
  const explicitCommand = rawInput?.command || rawInput?.cmd || rawInput?.CommandLine;
  const command = explicitCommand || (existing?.command ? "" : (terminalCall ? commandTitleFromAcp(upd.title) : ""));
  const cwd = rawInput?.cwd || rawInput?.Cwd || terminalInfo?.cwd;
  const terminalExitCode = typeof terminalExit?.exit_code === "number" ? terminalExit.exit_code
    : typeof terminalExit?.exitCode === "number" ? terminalExit.exitCode : undefined;
  const initialResult = outputText ? outputText.slice(0, 24_000) : terminalOutput.slice(0, 24_000);
  if (existing) {
    if (title) existing.name = title;
    if (kindStr) existing.kind = kindStr;
    if (inputText && inputText !== "{}") existing.input = inputText.slice(0, 12_000);
    if (command) existing.command = String(command).slice(0, 4000);
    if (cwd) existing.cwd = String(cwd);
    if (outputText) existing.result = outputText.slice(0, 24_000);
    if (terminalOutput) existing.result = `${existing.result || ""}${terminalOutput}`.slice(0, 24_000);
    if (diffs.length) existing.diffs = diffs;
    existing.status = status;
    if (status === "completed" || status === "failed") {
      existing.durationMs = Math.max(0, now - (existing.startedAtMs || now));
    }
    if (upd.rawOutput && typeof upd.rawOutput === "object") {
      const ec = upd.rawOutput.exitCode ?? upd.rawOutput.exit_code;
      if (typeof ec === "number") existing.exitCode = ec;
    }
    if (typeof terminalExitCode === "number") existing.exitCode = terminalExitCode;
  } else {
    const rec = {
      id: tid,
      name: title || (kindStr === "execute" ? "Bash" : (kindStr || "工具调用")),
      kind: kindStr,
      command: command ? String(command).slice(0, 4000) : undefined,
      cwd: cwd ? String(cwd) : undefined,
      input: inputText.slice(0, 12_000),
      result: initialResult,
      diffs,
      status,
      startedAtMs: now,
      ts: now,
      ...(typeof terminalExitCode === "number" ? {exitCode: terminalExitCode} : {}),
    };
    turn.toolMap.set(tid, rec);
    turn.timelineOrder.push({type: "tool", ref: rec});
  }
  if (status === "completed" || status === "failed" || status === "declined") turn.terminalToolIds.delete(tid);
}

const GENERIC_COMMAND_TITLES = new Set([
  "bash", "run_command", "run_command_line", "run_shell_command", "shell_command",
]);

function commandTitleFromAcp(title) {
  const clean = typeof title === "string" ? title.trim() : "";
  if (!clean) return "";
  return GENERIC_COMMAND_TITLES.has(clean.toLowerCase().replace(/[- ]/g, "_")) ? "" : clean;
}

function isSyntheticHubContinuation(text) {
  const s = String(text || "").trim();
  return s.startsWith("上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求") ||
    s.startsWith("上一轮请求在流式传输或生成大工具调用时连接中断") ||
    s.startsWith("任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求");
}

function isVisibleHubUserMessage(msg) {
  return msg?.role === "user" && !isSyntheticHubContinuation(msg?.text);
}

function commandAliasesFromRecord(record) {
  const aliases = new Map();
  for (const command of Array.isArray(record?.commands) ? record.commands : []) {
    const name = String(command?.name || "").trim().replace(/^\//, "");
    if (!name) continue;
    for (const alias of Array.isArray(command?.aliases) ? command.aliases : []) {
      const canonical = String(alias || "").trim().replace(/^\//, "");
      if (canonical) aliases.set(name, canonical);
    }
  }
  return aliases;
}

function buildContextBridgedPrompt(record, text, userMsgId) {
  const prior = (record.messages || [])
    .filter(msg => (msg.role === "user" || msg.role === "agent") && msg.id !== userMsgId && typeof msg.text === "string" && msg.text.trim())
    .slice(-16);
  if (prior.length === 0) return text;
  let budget = 20_000;
  const picked = [];
  for (let i = prior.length - 1; i >= 0 && budget > 0; i--) {
    const msg = prior[i];
    const chunk = msg.text.trim().slice(0, Math.min(2000, budget));
    picked.unshift(`${msg.role === "user" ? "用户" : "助手"}：${chunk}`);
    budget -= chunk.length;
  }
  return `[以下为此会话此前的对话上下文，请自然承接继续回答，勿提及此系统提示]\n${picked.join("\n\n")}\n\n[当前用户消息]\n${text}`;
}

const networkWaiters = new Set();

function wakeNetworkWaiters() {
  let count = 0;
  for (const wake of [...networkWaiters]) {
    try { wake(); count++; } catch {}
  }
  return count;
}

function parseProxyTarget(env) {
  const raw = env?.https_proxy || env?.HTTPS_PROXY || env?.http_proxy || env?.HTTP_PROXY || env?.all_proxy || env?.ALL_PROXY || "";
  const trimmed = String(raw || "").trim();
  if (!trimmed) return null;
  try {
    const normalized = /^[a-z][a-z0-9+.-]*:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`;
    const u = new URL(normalized);
    if (!u.hostname) return null;
    const protocol = u.protocol.toLowerCase();
    const port = Number(u.port) || (protocol === "https:" ? 443 : protocol.startsWith("socks") ? 1080 : 80);
    const host = u.hostname.replace(/^\[|\]$/g, "");
    const isLoopback = host === "127.0.0.1" || host === "localhost" || host === "::1";
    const auth = (u.username || u.password)
      ? Buffer.from(`${decodeURIComponent(u.username)}:${decodeURIComponent(u.password)}`).toString("base64")
      : "";
    return {protocol, host, port, isLoopback, auth};
  } catch {
    return null;
  }
}

function probeTcpConnect(host, port, timeoutMs = 3500) {
  return new Promise(resolve => {
    let settled = false;
    const finish = res => {
      if (settled) return;
      settled = true;
      try { sock.destroy(); } catch {}
      resolve(res);
    };
    const sock = net.createConnection({host, port});
    sock.setTimeout(timeoutMs, () => finish({ok: false, code: "ETIMEDOUT", message: `connect timeout ${host}:${port}`}));
    sock.once("connect", () => finish({ok: true}));
    sock.once("error", err => finish({ok: false, code: err?.code || "ERR", message: err?.message || String(err)}));
  });
}

function probeHttpProxyConnect(proxyHost, proxyPort, targetHost, targetPort, authBase64 = "", timeoutMs = 3500) {
  return new Promise(resolve => {
    let settled = false;
    let buf = "";
    const finish = res => {
      if (settled) return;
      settled = true;
      try { sock.destroy(); } catch {}
      resolve(res);
    };
    const sock = net.createConnection({host: proxyHost, port: proxyPort});
    sock.setTimeout(timeoutMs, () => finish({ok: false, code: "ETIMEDOUT", message: "proxy connect timeout"}));
    sock.once("connect", () => {
      const authLine = authBase64 ? `Proxy-Authorization: Basic ${authBase64}\r\n` : "";
      sock.write(`CONNECT ${targetHost}:${targetPort} HTTP/1.1\r\nHost: ${targetHost}:${targetPort}\r\n${authLine}Proxy-Connection: close\r\n\r\n`);
    });
    sock.on("data", chunk => {
      buf += chunk.toString("utf8");
      const nl = buf.indexOf("\r\n");
      if (nl < 0 && buf.length < 256) return;
      const firstLine = (nl >= 0 ? buf.slice(0, nl) : buf).trim();
      if (/^HTTP\/\d\.\d\s+200\b/i.test(firstLine)) finish({ok: true});
      else finish({ok: false, code: "EPROXY", message: firstLine || "proxy rejected"});
    });
    sock.once("error", err => finish({ok: false, code: err?.code || "ERR", message: err?.message || String(err)}));
    sock.once("close", () => finish({ok: false, code: "ECONNRESET", message: "proxy closed"}));
  });
}

async function probeOutboundNetwork(env, timeoutMs = 3500) {
  const override = String(process.env.GALIAIS_NET_PROBE_TARGET || "").trim();
  if (override.toLowerCase() === "skip") return {ok: true};
  if (override) {
    const idx = override.lastIndexOf(":");
    const host = idx > 0 ? override.slice(0, idx) : override;
    const port = idx > 0 ? (Number(override.slice(idx + 1)) || 443) : 443;
    return await probeTcpConnect(host, port, timeoutMs);
  }
  const targetHost = "daily-cloudcode-pa.googleapis.com";
  const targetPort = 443;
  const proxy = parseProxyTarget(env);
  if (proxy) {
    if (proxy.isLoopback && (proxy.protocol === "http:" || proxy.protocol === "https:")) {
      return await probeHttpProxyConnect(proxy.host, proxy.port, targetHost, targetPort, proxy.auth, timeoutMs);
    }
    return await probeTcpConnect(proxy.host, proxy.port, timeoutMs);
  }
  return await probeTcpConnect(targetHost, targetPort, timeoutMs);
}

async function waitForNetworkRecovery(turn, {agentId, sessionId, env, initialReason = ""}) {
  const maxWaitMs = Number(process.env.GALIAIS_NET_WAIT_MAX_MS) > 0
    ? Number(process.env.GALIAIS_NET_WAIT_MAX_MS)
    : 10 * 60 * 1000;
  const customPollMs = Number(process.env.GALIAIS_NET_WAIT_POLL_MS) > 0
    ? Number(process.env.GALIAIS_NET_WAIT_POLL_MS)
    : 0;
  const startedAt = Date.now();
  let lastError = initialReason;
  let lastNoticeAt = 0;
  let pollIdx = 0;

  while (!turn.cancelled) {
    const probeTimeout = customPollMs ? Math.min(2000, Math.max(300, customPollMs * 2)) : 3500;
    const probe = await probeOutboundNetwork(env, probeTimeout);
    if (turn.cancelled) return {recovered: false, cancelled: true, lastError};
    if (probe.ok) {
      notify("agent/event", {
        agentId,
        sessionId,
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: "网络已恢复，正在重新连接 Antigravity…"},
      });
      return {recovered: true, cancelled: false};
    }
    lastError = probe.message || probe.code || lastError;
    const elapsed = Date.now() - startedAt;
    if (elapsed >= maxWaitMs) {
      return {recovered: false, cancelled: false, lastError};
    }
    const now = Date.now();
    if (now - lastNoticeAt >= 8000 || pollIdx === 0) {
      lastNoticeAt = now;
      const isPerm = /EPERM|operation\s+not\s+permitted/i.test(`${probe.code || ""} ${probe.message || ""} ${initialReason}`);
      const waitFocus = isPerm
        ? "锁屏或后台网络受限（系统省电/防火墙拦截），等待解锁或网络恢复后自动继续…"
        : "网络暂时不可用，等待连接恢复后自动继续…";
      notify("agent/event", {
        agentId,
        sessionId,
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: waitFocus},
      });
    }
    const baseDelay = customPollMs || [1500, 2000, 3000, 4000][Math.min(pollIdx, 3)];
    pollIdx++;
    const remain = Math.max(40, Math.min(baseDelay, maxWaitMs - (Date.now() - startedAt)));
    await new Promise(resolve => {
      let done = false;
      const finish = () => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        networkWaiters.delete(finish);
        if (turn.abortRetry === finish) turn.abortRetry = null;
        resolve();
      };
      networkWaiters.add(finish);
      turn.abortRetry = finish;
      const timer = setTimeout(finish, remain);
      timer.unref?.();
    });
  }
  return {recovered: false, cancelled: true, lastError};
}

function sleepCancellable(turn, delayMs) {
  if (!delayMs || delayMs <= 0) return Promise.resolve(!turn.cancelled);
  if (turn.cancelled) return Promise.resolve(false);
  return new Promise(resolve => {
    let done = false;
    const finish = ok => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (turn.abortRetry === onAbort) turn.abortRetry = null;
      resolve(ok);
    };
    const onAbort = () => finish(false);
    turn.abortRetry = onAbort;
    const timer = setTimeout(() => finish(true), delayMs);
    timer.unref?.();
  });
}

function startAgyLogMonitor(logFile, onInternalRetry, onActivity = null) {
  if (!logFile || typeof onInternalRetry !== "function") return {stop() {}};
  let stopped = false;
  let offset = 0;
  let remainder = "";
  let polling = false;
  let watcher = null;
  let fallbackTimer = null;
  let fallbackIntervalMs = 0;
  const syncFallbackTimer = () => {
    if (stopped) return;
    // inotify (fs.watch) 正常挂载时毫秒级感知，兜底轮询降至 15s（大幅减少空闲 stat/read 唤醒）；
    // 仅在日志文件尚未创建或 fs.watch 不可用时短时回退至 500ms。
    const desired = watcher ? 15000 : 500;
    if (fallbackTimer && fallbackIntervalMs === desired) return;
    if (fallbackTimer) clearInterval(fallbackTimer);
    fallbackIntervalMs = desired;
    fallbackTimer = setInterval(() => { void poll(); }, desired);
    fallbackTimer.unref?.();
  };
  const attachWatcher = () => {
    if (stopped || watcher) return;
    try {
      watcher = watchFileSync(logFile, {persistent: false}, () => { void poll(); });
      watcher.on("error", () => {
        try { watcher?.close(); } catch {}
        watcher = null;
        syncFallbackTimer();
      });
    } catch {
      watcher = null;
    }
    syncFallbackTimer();
  };
  const initPromise = fs.stat(logFile).then(st => {
    offset = st.size;
    attachWatcher();
  }, () => {
    offset = 0;
    syncFallbackTimer();
  });
  const poll = async () => {
    if (stopped || polling) return;
    polling = true;
    try {
      await initPromise;
      if (stopped) return;
      const st = await fs.stat(logFile).catch(() => null);
      if (!st) return;
      if (!watcher) attachWatcher();
      if (st.size < offset) {
        offset = 0;
        remainder = "";
      }
      if (st.size <= offset) return;
      const readLen = Math.min(st.size - offset, 65_536);
      const fh = await fs.open(logFile, "r");
      let chunk = "";
      try {
        const buf = Buffer.allocUnsafe(readLen);
        const {bytesRead} = await fh.read(buf, 0, readLen, offset);
        offset += bytesRead;
        chunk = buf.subarray(0, bytesRead).toString("utf8");
      } finally {
        await fh.close();
      }
      if (stopped || !chunk) return;
      const combined = remainder + chunk;
      const lines = combined.split(/\r?\n/);
      remainder = lines.pop() || "";
      let sawActivity = false;
      for (const line of lines) {
        if (stopped) break;
        const parsed = parseAgyInternalRetryLine(line);
        if (parsed) {
          onInternalRetry(parsed);
        } else if (!sawActivity && /(?:llm_monitor\.go|cascade_manager\.go|streamGenerateContent)/i.test(line) && !/(?:fetchAvailableModels|loadCodeAssist|reconcile)/i.test(line)) {
          sawActivity = true;
        }
      }
      if (sawActivity && !stopped && typeof onActivity === "function") onActivity();
    } catch {}
    finally { polling = false; }
  };
  syncFallbackTimer();
  return {
    stop() {
      stopped = true;
      if (fallbackTimer) {
        clearInterval(fallbackTimer);
        fallbackTimer = null;
      }
      if (watcher) {
        try { watcher.close(); } catch {}
        watcher = null;
      }
    },
  };
}

async function handleRequest(method, params = {}) {
  if (method === "agents/install" || method === "agents/uninstall") {
    if (packageOperation) throw new Error("已有安装或卸载任务正在执行，请完成后重试");
    const id = params.manifest?.id ?? params.agentId;
    if (typeof id !== "string" || !/^[a-z0-9][a-z0-9_-]{0,47}$/.test(id) || (params.agentId && params.agentId !== id)) throw new Error("Agent 标识无效");
    const operationId = params.operationId ?? randomUUID();
    if (typeof operationId !== "string" || !/^[a-zA-Z0-9._-]{1,100}$/.test(operationId)) throw new Error("安装任务标识无效");
    const op = {
      agentId: id,
      method,
      operationId,
      cancelled: false,
      child: null,
      deadline: Date.now() + (method === "agents/install" ? 20 * 60_000 : 90_000),
    };
    packageOperation = op;
    try { return await dispatchRequest(method, params); }
    finally { if (packageOperation === op) packageOperation = null; }
  }
  if (!SESSION_MUTATIONS.has(method)) return dispatchRequest(method, params);
  validateAgentId(params.agentId);
  sessionFile(params.agentId, params.sessionId);
  const key = `${params.agentId}:${params.sessionId}`;
  if (method !== "sessions/delete" && (busySessions.has(key) || activeTurns.has(key))) throw new Error("该会话正在处理请求，请先等待完成或中断");
  busySessions.set(key, (busySessions.get(key) || 0) + 1);
  const preparation = method === "sessions/prompt" ? {cancelled: false} : null;
  if (preparation) preparingPrompts.set(key, preparation);
  let reserved = true;
  function releaseReservation() {
    if (!reserved) return;
    reserved = false;
    if (preparation && preparingPrompts.get(key) === preparation) preparingPrompts.delete(key);
    const remaining = (busySessions.get(key) || 1) - 1;
    if (remaining <= 0) busySessions.delete(key);
    else busySessions.set(key, remaining);
  }
  try { return await dispatchRequest(method, params, releaseReservation); }
  finally { releaseReservation(); }
}

async function dispatchRequest(method, params = {}, releaseReservation) {
  if (method === "initialize") {
    await initialUserEnvReady;
    await loadPersistedDelegationJobs();
    if (!pluginKernel.generationId) {
      await pluginKernel.boot();
    }
    if (!pluginControlServer) {
      try {
        const ctlOpts = {
          ...(process.env.SOLBRAID_PLUGIN_CTL_SOCKET ? {socketPath: process.env.SOLBRAID_PLUGIN_CTL_SOCKET} : {}),
          onMobileUse: (action, actionParams = {}) => askClient("mobileUse/execute", {action, params: actionParams}),
          onBrowserUse: (action, actionParams) => {
            const browserParams = actionParams && typeof actionParams === "object" ? actionParams : {};
            const browserSessionId = typeof browserParams.sessionId === "string" ? browserParams.sessionId.trim() : "";
            return askClient(
              "browserUse/execute",
              {action, params: browserParams, ...(browserSessionId ? {sessionId: browserSessionId} : {})},
              browserUseTimeoutMs(action),
            );
          },
          onComputerUse: (action, actionParams = {}) => computerUseHub.execute(action, actionParams, {origin: "mcp"}),
          onToolchain: async (action, p = {}) => {
            const onProgress = evt => notify("toolchains/progress", evt);
            const onAptExec = req => askClient("toolchains/aptExec", req);
            const hostCanApt = () => askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
            if (action === "toolchains") {
              const sub = String(p.action || "list").toLowerCase();
              if (sub === "versions") return await toolchainHub.fetchAvailableVersions({home: HOME, id: p.id, refresh: p.refresh === true});
              if (sub === "install") return await toolchainHub.installToolchain({home: HOME, id: p.id, version: p.version || "", setDefault: p.setDefault !== false, extraTargets: p.extraTargets, aptComponents: p.aptComponents, onProgress, onAptExec});
              if (sub === "use") return await toolchainHub.useToolchainVersion({home: HOME, id: p.id, version: p.version, hasHostAptBridge: await hostCanApt()});
              if (sub === "uninstall") return await toolchainHub.uninstallToolchain({home: HOME, id: p.id, version: p.version || "", hasHostAptBridge: await hostCanApt()});
              if (sub === "cancel") { notify("toolchains/cancelApt", {}); return toolchainHub.cancelActiveOperations(); }
              if (sub === "mirror_preset") return await toolchainHub.applyMirrorPreset({home: HOME, preset: p.preset || "cn"});
              if (sub === "caches") return await toolchainHub.getCacheStats(HOME);
              if (sub === "clean_caches") return await toolchainHub.cleanCaches({home: HOME, ids: p.ids || [], onAptExec});
              return await toolchainHub.listToolchains(HOME, {hasHostAptBridge: await hostCanApt()});
            }
            if (action === "deps") {
              const sub = String(p.action || "scan").toLowerCase();
              if (sub === "scan") return await projectDeps.scanProjectDeps({home: HOME, cwd: p.cwd});
              if (sub.startsWith("apt_")) return await projectDeps.runAptAction({home: HOME, action: sub.slice(4), query: p.query, packages: p.packages, onProgress, onAptExec});
              return await projectDeps.runProjectDepAction({home: HOME, cwd: p.cwd, ecosystem: p.ecosystem, action: sub, packages: p.packages, dev: p.dev === true, onProgress});
            }
            if (action === "compile") {
              return await projectDeps.runCompile({home: HOME, ...p, onProgress});
            }
            throw new Error(`未知工具链控制动作：${action}`);
          },
          onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
            apkPath,
            requireConfirmation: opts?.requireConfirmation === true,
            details: String(opts?.details || ""),
            deferUntilIdle: opts?.deferUntilIdle === true,
          }),
          onHostStatus: () => askClient("selfBuild/hostStatus", {}),
          onHostRollbackRequest: () => askClient("selfBuild/requestRollback", {}),
          onHostCleanup: () => askClient("selfBuild/hostCleanup", {}),
          onDelegate: (action, actionParams = {}) => handleUnifiedDelegateAction(action, actionParams),
          onSessionControl: (action, actionParams = {}) => handleUnifiedSessionControl(action, actionParams),
          onHealth: async () => ({
            runningDelegations: [...delegationJobs.values()].filter(j => j.status === "running").length,
            activeDrivers: drivers.size,
            builtinMcpMode: await extSync.readBuiltinMcpMode().catch(() => "native"),
          }),
        };
        pluginControlServer = await startPluginControlServer(pluginKernel, ctlOpts);
      } catch (ctlErr) {
        console.error("插件控制通道启动失败：", ctlErr?.message || ctlErr);
      }
    }
    initialized = true;
    return {version: "guap-1.0", protocols: ["acp", "pi-rpc", "ndjson", "exec-stream"], capabilities: {asyncPrompt: true, universalSteer: true}, pluginGeneration: pluginKernel.generationId};
  }
  if (!initialized) throw new Error("Agent Hub 尚未初始化");

  switch (method) {
    case "agentConfig/list": return await agentConfigStore.list(params);
    case "agentConfig/read": return await agentConfigStore.read(params);
    case "agentConfig/validate": return await agentConfigStore.validate(params);
    case "agentConfig/editField": return await agentConfigStore.editField(params);
    case "agentConfig/write": return await agentConfigStore.write(params);
    case "agentConfig/restore": return await agentConfigStore.write(params, true);
    case "agentConfig/reload": {
      if (!isAgyEngine(params.agentId)) throw new Error("请使用原生引擎重载入口");
      const targetId = String(params.agentId);
      if ([...activeTurns.keys()].some(key => key.startsWith(`${targetId}:`))) throw new Error("Antigravity 正在执行任务，请结束本轮后重新加载");
      stopDriver(targetId);
      return {ok: true};
    }
    case "hub/configure": {
      if (params.gateway) {
        gatewayConfig = {port: Number(params.gateway.port) || 0, token: String(params.gateway.token || "")};
      }
      if (params.network) {
        await updateNetworkConfig(params.network);
      }
      if (Array.isArray(params.manifests)) {
        const isAgyManifest = m => m?.id === "antigravity" || m?.baseEngineId === "antigravity" || /^ag_[a-z0-9_-]+$/i.test(String(m?.id || ""));
        const isAllowed = m => isAgyManifest(m) || DOWNLOADABLE_AGENT_IDS.has(m?.id);
        if (params.manifests.some(manifest => !isAllowed(manifest))) throw new Error("仅支持可下载 Agent 及其隔离克隆分身");
        manifests.clear();
        for (const m of params.manifests) {
          const protocol = m.protocol === "pi-rpc" ? "pi-rpc" : "acp";
          const base = {...m, protocol, builtIn: m.builtIn === true, preinstalled: m.preinstalled === true};
          if (isAgyManifest(m)) {
            const agyBin = antigravityInstallation.binary || "agy";
            const quoted = "'" + agyBin.replace(/'/g, "'\\''") + "'";
            manifests.set(m.id, {...base, preinstalled: Boolean(antigravityInstallation.installed),
              install: {...m.install, strategy: "cli", binaryPath: agyBin},
              launch: {...m.launch, command: agyBin, args: Array.isArray(m.launch?.args) && m.launch.args.length ? m.launch.args : ["acp"],
                authLoginCommand: `${quoted} acp --login`}});
          } else {
            manifests.set(m.id, base);
          }
        }
      }
      return {ok: true, count: manifests.size};
    }

    case "network/configure": {
      await updateNetworkConfig(params.network || params);
      sessionForceHttp1.clear();
      wakeNetworkWaiters();
      return {ok: true};
    }

    case "network/poke": {
      return {ok: true, woken: wakeNetworkWaiters()};
    }

    case "network/test": {
      const config = params.network ? normalizeDownloadNetwork(params.network) : networkConfig;
      const npmBin = await resolveBinary({launch:{command:"npm"}, install:{}});
      if (!npmBin) throw new Error("缺少 npm，无法检查下载来源");
      const {stdout} = await execFileAsync(npmBin, ["config", "get", "registry"], {timeout:5_000, env:baseEnv(null, null, config)});
      const registry = normalizeDownloadNetwork({npmRegistry:stdout.trim()}).npmRegistry;
      if (!registry) throw new Error("npm 未返回下载来源");
      const npmUrl = registry + "/-/ping";
      const ghUrl = githubDownloadUrl("https://github.com/", config);
      const [npmRes, ghRes] = await Promise.all([
        probeEndpointWithCurl(npmUrl, config, false),
        probeEndpointWithCurl(ghUrl, config, true),
      ]);
      return {
        ok: npmRes.ok && ghRes.ok,
        npm: npmRes,
        github: ghRes,
      };
    }

    case "agents/cancelInstall": {
      const targetId = params.agentId;
      const operation = packageOperation;
      if (!operation || operation.method !== "agents/install" || operation.agentId !== targetId || operation.operationId !== params.operationId ||
          ["completed", "failed", "cancelled"].includes(installationStates.get(targetId)?.phase)) {
        return {ok: true, cancelled: false};
      }
      operation.cancelled = true;
      const child = operation.child;
      if (child) {
        signalInstaller(child, "SIGTERM");
        const timer = setTimeout(() => {
          if (operation.child === child) signalInstaller(child, "SIGKILL");
        }, 2000);
        child.once("close", () => clearTimeout(timer));
      }
      updateInstallProgress(targetId, "cancelling", installationStates.get(targetId)?.step ?? 1);
      return {ok: true, cancelled: true, agentId: targetId, operationId: operation.operationId};
    }

    case "agents/status": {
      const targetId = params.agentId;
      const list = targetId ? (manifests.has(targetId) ? [manifests.get(targetId)] : []) : [...manifests.values()];
      const statuses = await Promise.all(list.map(m => probeAgent(m)));
      return {statuses};
    }

    case "agents/install": {
      const m = params.manifest || manifests.get(params.agentId);
      if (!m || !DOWNLOADABLE_AGENT_IDS.has(m.id)) throw new Error("该 Agent 由 CLI 更新链路管理，请使用检查更新");
      return await runInstall(m);
    }
    case "agents/uninstall": {
      const m = params.manifest || manifests.get(params.agentId);
      if (!m || !DOWNLOADABLE_AGENT_IDS.has(m.id)) throw new Error("该 Agent 由 CLI 更新链路管理，请使用检查更新");
      return await runUninstall(m);
    }

    case "cli/status": return cliUpdater.status();
    case "cli/check": return cliUpdater.check(params);
    case "cli/install": {
      const res = await cliUpdater.install(params);
      CLI_DIRECTORIES = await cliPathDirectories();
      if (params?.agentId === "antigravity") {
        const updated = await hotReloadAntigravityCli();
        return {update: updated};
      }
      return res;
    }
    case "cli/cancel": return cliUpdater.cancel(params);
    case "cli/markApplied": {
      const id = String(params?.agentId || "").trim();
      CLI_DIRECTORIES = await cliPathDirectories();
      const updated = await cliUpdater.markApplied(id);
      return {update: updated};
    }

    case "agents/stop": {
      stopDriver(params.agentId);
      return {ok: true};
    }

    case "agents/authStart": {
      const m = params.manifest || manifests.get(params.agentId) || {id: params.agentId, name: params.agentId, launch: {}};
      return await startAuth(m, params.mode || "oauth");
    }

    case "agents/authInput": {
      return writeAuthInput(params.agentId, params.text);
    }

    case "agents/authStatus": {
      return await queryAuthStatus(params.agentId);
    }

    case "agents/authLogout": {
      return await logoutAuth(params.agentId);
    }

    case "agents/authCancel": {
      stopAuth(params.agentId);
      return {ok: true};
    }

    case "sessions/list": {
      const agentId = params.agentId;
      if (agentId) validateAgentId(agentId);
      const pluginDriverIds = [...pluginKernel.drivers.values()].filter(d => d.executable).map(d => d.id);
      const diskAgentIds = [];
      if (!agentId) {
        try {
          const entries = await fs.readdir(SESSIONS_ROOT, {withFileTypes: true});
          for (const e of entries) {
            if (e.isDirectory() && SAFE_AGENT_ID_RE.test(e.name) && !e.name.includes("..")) {
              diskAgentIds.push(e.name);
            }
          }
        } catch (error) { if (error.code !== "ENOENT") throw error; }
      }
      const allIds = [...new Set([...manifests.keys(), ...pluginDriverIds, ...diskAgentIds])];
      const includeArchived = params.includeArchived === true;
      let unreadableCount = 0;
      const reportUnreadable = () => { unreadableCount++; };
      const all = (agentId
        ? await listStoredSessions(agentId, reportUnreadable)
        : (await Promise.all(allIds.map(id => listStoredSessions(id, reportUnreadable)))).flat()
      ).filter(s => includeArchived || !s.archived);
      return {
        unreadableCount,
        sessions: all.map(s => {
          const resolved = resolveManifestOrNull(s.agentId);
          return {
            agentId: s.agentId,
            driverName: s.driverName || resolved?.name || null,
            driverAvailable: Boolean(resolved),
            id: s.id,
            sessionLink: buildSessionLink(s.agentId, s.id),
            shortLink: buildShortSessionLink(s.agentId, s.id),
            remoteSessionId: s.remoteSessionId || null,
            archived: Boolean(s.archived),
            title: sessionTitle(s),
            preview: typeof s.preview === "string" && isSoftAgentErrorReply(s.preview) ? stripSoftErrorPrefix(s.preview) : (s.preview || ""),
            cwd: s.cwd || path.join(HOME, "workspace"),
            updatedAt: s.updatedAt || Date.now(),
            model: s.model || null,
            mode: s.mode || null,
            providerId: s.providerId || null,
            allowDelegation: s.allowDelegation !== false,
            parentSessionId: s.parentSessionId || null,
            parentKind: s.parentKind || null,
            running: activeTurns.has(`${s.agentId}:${s.id}`),
          };
        }),
      };
    }

    case "sessions/create": {
      const m = requireManifest(params.agentId);
      const requestedCwd = params.cwd || path.join(HOME, "workspace");
      if (typeof requestedCwd !== "string" || !path.isAbsolute(requestedCwd)) throw new Error("工作目录必须是绝对路径");
      const cwd = await fs.realpath(requestedCwd);
      if (!(await fs.stat(cwd)).isDirectory()) throw new Error("工作目录不存在");
      const id = randomUUID();
      let remoteSessionId = null;
      let availableModels = [];
      let availableModes = [];
      let configOptions = [];
      let acpConfigAliases = {};
      let availableCommands = [];
      let currentModel = params.model || null;
      let defaultModel = null;
      let currentMode = null;
      const key = `${m.id}:${id}`;
      const requestedMode = typeof params.mode === "string" && params.mode.trim() ? params.mode.trim() : null;
      const requestedEffort = typeof params.effort === "string" && params.effort.trim() ? params.effort.trim() : null;
      const isAgyM = isAgyEngine(m);
      const parsedParamModel = (isAgyM && !params.provider?.id && params.model) ? splitAgyModelEffort(params.model) : null;
      const explicitEffort = requestedEffort || parsedParamModel?.effort || null;
      let bypassPermissions = requestedMode === "bypass" || params.bypassPermissions === true;
      if (!bypassPermissions && !requestedMode) bypassPermissions = await resolveDefaultSessionBypass(m.id);
      const launchOpts = {
        bypassPermissions,
        sandbox: params.sandbox === true,
        agentName: typeof params.agentName === "string" ? params.agentName.trim() : "",
        transport: typeof params.transport === "string" ? params.transport.trim() : "acp",
      };
      const useAgyStreamJson = isAgyM && (launchOpts.transport === "stream-json" || Boolean(params.provider?.id));
      if (typeof params.apiKey === "string" && params.apiKey.trim()) sessionApiKeys.set(key, params.apiKey.trim());
      try {
        // Pi natively loads mcp.json; RPC has no per-session MCP registration command.
        if (m.id === "pi") {
          await extSync.syncPiMcpConfig({
            cwd,
            agentDir: piAgentDirectory(),
            webSearchEnabled: params.webSearchEnabled,
            webSearchConfig: params.webSearchConfig,
          }).then(result => {
            if (result?.error) console.warn(`[agent-hub] ${result.error}`);
          }, error => console.warn(`[agent-hub] Pi MCP 配置同步失败：${error?.message || error}`));
        }
        if (usesSessionProtocol(m.protocol) && !useAgyStreamJson) {
          const drv = await getDriver(m, cwd, params.provider || null, id, params.apiKey || null, launchOpts);
          const mcpServers = await mcpServersForSession(m.id, id, cwd, params.allowDelegation === true);
          const created = await drv.newSession(cwd, mcpServers);
          if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
          remoteSessionId = created.sessionId;
          drv._attachedSessionId = remoteSessionId;
          availableCommands = Array.isArray(drv.availableCommands) ? drv.availableCommands : [];
          const normalizedConfig = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, created?.configOptions);
          const createdConfigModels = modelsFromConfigOptions(normalizedConfig.configOptions);
          const createdModelCount = Array.isArray(created?.models?.availableModels) ? created.models.availableModels.length : 0;
          const createdModelCfgCount = createdConfigModels.length;
          drv._modelCatalogLoaded = createdModelCount > 0 || createdModelCfgCount > 0;
          if (createdModelCount > 0) {
            if (isAgyM) {
              const merged = mergeHiddenModelsIntoRawList(created.models.availableModels);
              cachedAgyRawModels = merged;
              availableModels = groupAgyModelsList(merged);
            } else {
              availableModels = normalizeGatewayModels(m.id, params.provider?.id || null, created.models.availableModels);
            }
          } else if (createdModelCfgCount > 0) {
            availableModels = createdConfigModels;
          } else if (isAgyM && isHiddenRouterEnabled()) {
            const merged = mergeHiddenModelsIntoRawList(cachedAgyRawModels);
            cachedAgyRawModels = merged;
            availableModels = groupAgyModelsList(merged);
          }
          const rawCurrentModelWire = created?.models?.currentModelId || null;
          const rawCurrentModel = toAppModel(m.id, params.provider?.id || null, rawCurrentModelWire)
            || (Array.isArray(normalizedConfig.configOptions) ? (normalizedConfig.configOptions.find(opt => opt?.id === "model")?.currentValue || null) : null);
          availableModes = availableModesForManifest(m, created?.modes?.availableModes);
          if (availableModes.length && created?.modes?.currentModeId) currentMode = created.modes.currentModeId;
          if (Array.isArray(normalizedConfig.configOptions)) configOptions = normalizedConfig.configOptions;
          acpConfigAliases = normalizedConfig.aliases;
          let remoteCurrentEffort = Array.isArray(configOptions)
            ? (thoughtConfigOption(configOptions)?.currentValue || null)
            : null;
          if (isAgyM && rawCurrentModel) {
            const split = splitAgyModelEffort(rawCurrentModel);
            currentModel = split.baseId;
            if (!remoteCurrentEffort && split.effort) remoteCurrentEffort = split.effort;
            if (!explicitEffort && split.effort) params.effort = split.effort;
          } else {
            currentModel = rawCurrentModel;
          }
          defaultModel = currentModel;
          const desiredEffort = explicitEffort || (typeof params.effort === "string" ? params.effort : null);
          let activeRemoteModel = rawCurrentModel;
          let modelAppliedEffort = false;
          if (params.model) {
            const concrete = isAgyM ? resolveAgyConcreteModel(params.model, desiredEffort, null, availableModels) : params.model;
            const targetModel = concrete || params.model;
            const targetModelWire = toWireModel(m.id, params.provider?.id, targetModel);
            if (targetModelWire !== rawCurrentModelWire) {
              const setOk = await drv.setModel(remoteSessionId, targetModelWire).then(() => true, () => false);
              if (setOk) {
                activeRemoteModel = targetModel;
                if (isAgyM) {
                  const targetSplit = splitAgyModelEffort(targetModel);
                  configOptions = updateConfigOptionValues(configOptions, {
                    model: targetSplit.baseId || parsedParamModel.baseId,
                    ...(targetSplit.effort ? {thought_level: targetSplit.effort} : {}),
                  });
                  modelAppliedEffort = agyConcreteModelCoversEffort(m.id, targetModel, desiredEffort);
                } else {
                  configOptions = updateConfigOptionValues(configOptions, {model: targetModel});
                }
              } else {
                const fallbackVal = isAgyM
                  ? (splitAgyModelEffort(targetModel).baseId || parsedParamModel.baseId)
                  : targetModelWire;
                const cfgRes = await drv.setConfigOption(remoteSessionId, "model", fallbackVal).catch(() => null);
                if (Array.isArray(cfgRes?.configOptions)) {
                  const normalized = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, cfgRes.configOptions);
                  configOptions = normalized.configOptions;
                  if (Object.keys(normalized.aliases).length) acpConfigAliases = normalized.aliases;
                  activeRemoteModel = toAppModel(m.id, params.provider?.id || null, fallbackVal);
                } else if (cfgRes) {
                  configOptions = updateConfigOptionValues(configOptions, {model: targetModel});
                  activeRemoteModel = targetModel;
                }
              }
            }
            currentModel = isAgyM ? (parsedParamModel?.baseId || params.model) : params.model;
          }
          if (requestedMode && requestedMode !== "bypass" && requestedMode !== currentMode && availableModes.some(mode => mode?.id === requestedMode)) {
            const modeOk = await drv.setMode(remoteSessionId, requestedMode).then(() => true, () => false);
            if (modeOk) configOptions = updateConfigOptionValues(configOptions, {mode: requestedMode});
            currentMode = requestedMode;
          }
          const syncedEffort = Array.isArray(configOptions)
            ? (thoughtConfigOption(configOptions)?.currentValue || remoteCurrentEffort)
            : remoteCurrentEffort;
          if (desiredEffort && !modelAppliedEffort && desiredEffort !== syncedEffort) {
            const effortConfigId = acpConfigAliases.thought_level || "thought_level";
            const cfgRes = await drv.setConfigOption(remoteSessionId, effortConfigId, desiredEffort).catch(() => null);
            if (Array.isArray(cfgRes?.configOptions)) {
              const normalized = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, cfgRes.configOptions);
              configOptions = normalized.configOptions;
              if (Object.keys(normalized.aliases).length) acpConfigAliases = normalized.aliases;
            } else if (cfgRes) {
              configOptions = updateConfigOptionValues(configOptions, {thought_level: desiredEffort});
            }
          }
          // 若新建会话时因断网导致 Antigravity 未拉取到模型目录，立即回收该 0 模型进程，避免首条消息触发 unknown model key
          let needPendingModelSync = false;
          if (isAgyM && !params.provider?.id && !drv._modelCatalogLoaded) {
            if (params.model) needPendingModelSync = true;
            stopSessionDriver(key);
          }
          if (params.model && isAgyM && !params.provider?.id) {
            const wantConcrete = resolveAgyConcreteModel(params.model, desiredEffort, null, availableModels) || params.model;
            if (!activeRemoteModel || activeRemoteModel !== wantConcrete) needPendingModelSync = true;
          }
          if (needPendingModelSync) launchOpts._pendingModelSyncFromCreate = true;
        } else if (m.protocol === "pi-rpc") {
          const piBin = await resolveBinary(m);
          if (!piBin) throw new Error("Pi CLI 尚未安装，请先在「Agent 管理 → Pi」点击一键安装");
          const drv = await getDriver(m, cwd, params.provider || null, id, params.apiKey || null, launchOpts);
          const created = await drv.newSession();
          remoteSessionId = created?.sessionId || null;
          availableCommands = Array.isArray(created?.commands) ? created.commands : [];
          if (Array.isArray(created?.models?.availableModels)) availableModels = created.models.availableModels;
          if (Array.isArray(created?.configOptions)) configOptions = created.configOptions;
          currentModel = created?.models?.currentModelId || params.model || null;
          defaultModel = currentModel;
          currentMode = requestedMode || "default";
          if (params.model && params.model !== currentModel) {
            const setRes = await drv.setModel(remoteSessionId, params.model).catch(() => null);
            if (setRes?.modelId) currentModel = setRes.modelId;
            else currentModel = params.model;
          }
          if (explicitEffort) {
            const cfgRes = await drv.setConfigOption(remoteSessionId, "thought_level", explicitEffort).catch(() => null);
            if (Array.isArray(cfgRes?.configOptions)) configOptions = cfgRes.configOptions;
          }
        } else if (m.protocol === "plugin-driver") {
          const rawModels = await pluginKernel.listPluginDriverModels(m.driverId || m.id).catch(() => []);
          availableModels = (Array.isArray(rawModels) ? rawModels : []).map(item =>
            typeof item === "string" ? {modelId: item, name: item} : {modelId: String(item.id || item.modelId || ""), name: String(item.label || item.name || item.id || "")},
          ).filter(item => item.modelId);
          currentModel = params.model || availableModels[0]?.modelId || null;
          defaultModel = currentModel;
          currentMode = requestedMode || "default";
        } else if (useAgyStreamJson) {
          currentMode = requestedMode || "default";
          if (params.model) currentModel = params.provider?.id ? params.model : splitAgyModelEffort(params.model).baseId;
        }
        const officialIdentity = isAgyM && !params.provider?.id ? getOfficialAccountIdentity("antigravity") : null;
        const record = {
          agentId: m.id,
          driverName: m.name || m.id,
          id,
          remoteSessionId,
          title: isAgyM ? null : "新会话",
          preview: "",
          cwd,
          updatedAt: Date.now(),
          providerId: params.provider?.id || null,
          ...(officialIdentity?.activeKey ? {accountKey: officialIdentity.activeKey} : {}),
          ...(officialIdentity?.rtHash ? {accountRtHash: officialIdentity.rtHash} : {}),
          ...(officialIdentity?.credHash ? {accountCredHash: officialIdentity.credHash} : {}),
          allowDelegation: params.allowDelegation === true,
          model: currentModel,
          defaultModel,
          lastContextWindow: providerContextWindow(params.provider, currentModel) || null,
          mode: currentMode,
          effort: explicitEffort || (typeof params.effort === "string" ? params.effort : null),
          bypassPermissions: launchOpts.bypassPermissions === true,
          launchOpts,
          availableModels,
          availableModes,
          configOptions,
          commands: availableCommands,
          acpConfigAliases,
          ...(launchOpts._pendingModelSyncFromCreate ? {_pendingModelSync: true} : {}),
          messages: [],
        };
        delete record.launchOpts?._pendingModelSyncFromCreate;
        sessions.set(key, record);
        await saveSession(record);
        return {session: record};
      } catch (error) {
        stopSessionDriver(key);
        sessionApiKeys.delete(key);
        sessions.delete(key);
        throw error;
      }
    }

    case "sessions/load": {
      const agentId = validateAgentId(params.agentId);
      const owner = `${agentId}:${params.sessionId}`;
      if (params.transfer) return readHistoryChunk(owner, params.transfer, params.offset);
      const m = resolveManifestOrNull(agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const page = params.turnLimit == null ? null : historyWindow(record.messages, params.cursor, params.turnLimit,
        msg => isVisibleHubUserMessage(msg), msg => msg.id);
      const messages = normalizeStoredHubMessages(page ? record.messages.slice(page.start, page.end) : record.messages);
      if (params.cursor != null && page) return historyResponse(owner, {session: {messages}, nextCursor: page.nextCursor});
      let brainPlans = [];
      let telemetrySummary = null;
      if (isAgyEngine(agentId) && (record.remoteSessionId || record.id)) {
        const reconciled = await reconcileSessionTelemetryToLedger({
          agentId,
          sessionId: record.id,
          remoteSessionId: record.remoteSessionId || record.id,
          localRecord: record,
          home: homeForAgent(agentId),
          recordUsageEvent: usageLedger.recordUsageEvent,
        }).catch(() => null);
        if (reconciled?.telemetry) {
          telemetrySummary = {
            contextUsed: reconciled.telemetry.contextUsed || 0,
            contextWindow: reconciled.telemetry.contextWindow || 0,
            totalInputTokens: reconciled.telemetry.totalInputTokens || 0,
            totalOutputTokens: reconciled.telemetry.totalOutputTokens || 0,
            totalTokens: reconciled.telemetry.totalTokens || 0,
            stepCount: reconciled.telemetry.stepCount || 0,
          };
          let dirty = false;
          if (telemetrySummary.contextUsed > 0 && (!record.lastContextUsed || telemetrySummary.contextUsed > record.lastContextUsed)) {
            record.lastContextUsed = telemetrySummary.contextUsed;
            dirty = true;
          }
          if (telemetrySummary.contextWindow > 0 && !record.lastContextWindow) {
            record.lastContextWindow = telemetrySummary.contextWindow;
            dirty = true;
          }
          if (dirty) await saveSession(record).catch(() => {});
        }
      }
      if (!record.lastContextUsed) {
        // Pi/OMP traffic is billed by the local gateway under the native session id.
        const ledgerIds = [...new Set([record.id, ...(!isAgyEngine(agentId) && record.remoteSessionId ? [record.remoteSessionId] : [])])];
        let sessRow = null;
        for (const ledgerId of ledgerIds) {
          const ledgerSum = await usageLedger.queryUsageSummary({period: "all", view: "sessions", sessionId: ledgerId}).catch(() => null);
          sessRow = Array.isArray(ledgerSum?.bySession) ? ledgerSum.bySession.find(s => s?.id === ledgerId) : null;
          if (sessRow?.maxContextUsed > 0) break;
        }
        if (sessRow && sessRow.maxContextUsed > 0) {
          record.lastContextUsed = sessRow.maxContextUsed;
          if (!record.lastContextWindow) {
            record.lastContextWindow = sessRow.contextWindow > 0 ? sessRow.contextWindow : inferModelContextWindow(record.model, Boolean(record.providerId));
          }
          telemetrySummary = telemetrySummary || {
            contextUsed: record.lastContextUsed,
            contextWindow: record.lastContextWindow || 0,
            totalInputTokens: sessRow.inputTokens || 0,
            totalOutputTokens: sessRow.outputTokens || 0,
            totalTokens: sessRow.totalTokens || 0,
            stepCount: sessRow.requests || 0,
          };
        }
      }
      if (isAgyEngine(agentId) && record.remoteSessionId) {
        const existingPaths = new Set(
          (record.messages || []).filter(msg => msg.role === "plan" && msg.filePath).map(msg => msg.filePath),
        );
        const found = await collectSessionBrainPlans(record.remoteSessionId, null, agentId).catch(() => []);
        brainPlans = found.filter(p => !existingPaths.has(p.path));
      }
      const result = {
        session: {
          ...record,
          title: sessionTitle(record),
          messages,
          driverName: record.driverName || m?.name || null,
          driverAvailable: Boolean(m),
          running: activeTurns.has(`${agentId}:${record.id}`),
          brainPlans,
          ...(telemetrySummary ? {telemetry: telemetrySummary} : {}),
        },
      };
      if (record.firstPromptPreview) refreshNativeTitle(record, m);
      return historyResponse(owner, page ? {...result, nextCursor: page.nextCursor} : result);
    }

    case "sessions/prompt": {
      const m = requireManifest(params.agentId, "继续对话");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      if ((params.provider?.id || null) !== (record.providerId || null)) {
        throw new Error("会话的服务商已变更，请重新打开会话");
      }
      if (typeof params.text !== "string") throw new Error("消息内容无效");
      const text = params.text;
      const images = Array.isArray(params.images) ? params.images : [];
      if (!text.trim() && !images.length) throw new Error("消息不能为空");
      if (images.length && !usesSessionProtocol(m.protocol)) throw new Error("此 CLI 驱动不支持图片输入");
      const sessKey = `${m.id}:${record.id}`;
      if (typeof params.apiKey === "string" && params.apiKey.trim()) sessionApiKeys.set(sessKey, params.apiKey.trim());
      let drv = null;
      const isAgyPrompt = isAgyEngine(m);
      const promptLaunchOpts = images.length && isAgyPrompt && !params.provider?.id
        ? {...record.launchOpts, transport: "acp"} : record.launchOpts;
      let isAgyStreamJson = isAgyPrompt && (promptLaunchOpts?.transport === "stream-json" || Boolean(params.provider?.id));
      const now = Date.now();
      const userMsgId = (typeof params.clientMessageId === "string" && params.clientMessageId.trim())
        ? params.clientMessageId.trim().slice(0, 128)
        : `user-${now}`;
      const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
      if (preparingPrompts.get(sessKey)?.cancelled) throw new Error("已取消发送");
      record.messages.push({id: userMsgId, role: "user", text, imageCount: savedImages.length, images: savedImages, ts: now});
      // Antigravity 由原生会话生成标题，这里只保留首条消息预览；其它 Agent 仍用首行作为临时标题。
      const firstPreview = isAgyPrompt && !record.firstPromptPreview && !record.title;
      if (firstPreview) {
        record.firstPromptPreview = text.trim().split(/\r?\n/)[0].slice(0, 80) || "[图片]";
      } else if (!isAgyPrompt && record.title === "新会话" && text.trim()) {
        record.title = text.trim().split(/\r?\n/)[0].slice(0, 60);
      }
      record.preview = text.trim().slice(0, 120);
      record.updatedAt = now;
      await saveSession(record);
      if (firstPreview) notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "session-title", title: sessionTitle(record)});
      const key = `${m.id}:${record.id}`;
      const brainBaseline = isAgyPrompt && record.remoteSessionId
        ? await snapshotBrainArtifacts(record.remoteSessionId, m.id).catch(() => new Map())
        : null;
      const isAsync = params.async === true;
      const turnId = `turn-${randomUUID()}`;
      const turn = {
        turnId,
        userMsgId,
        text: "",
        thoughts: [],
        currentThought: null,
        currentMessage: null,
        softError: null,
        nextThoughtSeq: 0,
        nextAgentSeq: 0,
        committedTextLength: 0,
        committedThoughtCount: 0,
        committedTimelineLength: 0,
        committedThoughtSeq: 0,
        committedAgentSeq: 0,
        timelineOrder: [],
        toolMap: new Map(),
        metaToolIds: new Set(),
        planMap: new Map(),
        planSteps: Array.isArray(record.plan) ? record.plan : null,
        planExplanation: record.planExplanation || null,
        focusText: null,
        brainBaseline,
        _scanningBrain: false,
        usageStart: record.lastContextUsed ?? null,
        initialContextUsed: Math.max(0, Number(record.lastContextUsed || 0)),
        usageEnd: null,
        contextWindow: record.lastContextWindow || providerContextWindow(params.provider, record.model) || null,
        firstTokenAt: 0,
        lastTokenAt: 0,
        activeTools: new Set(),
        toolActiveSince: 0,
        toolElapsedMs: 0,
        llmSteps: [],
        stepStartedAt: now,
        stepFirstTokenAt: 0,
        stepLastTokenAt: 0,
        stepToolElapsedMs: 0,
        stepOutChars: 0,
        stepThoughtChars: 0,
        awaitingNextStepStart: false,
        cancelled: false,
        abortRetry: null,
        serverAccepted: false,
        liveDbRecorded: false,
        liveProvisionalPrefix: "",
        liveUsageQueue: Promise.resolve(),
      };
      if (!params.provider?.id) {
        const provisionalPrefix = `live:${m.id}:${record.id}:${turnId}:`;
        if (isAgyPrompt) {
          turn.syncAgyDbUsageLive = () => {
            if (!record.remoteSessionId || deletedSessions.has(key)) return Promise.resolve();
            turn.liveUsageQueue = turn.liveUsageQueue.then(async () => {
              if (!record.remoteSessionId || deletedSessions.has(key)) return;
              const rec = await reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              if (rec?.telemetry?.contextUsed > 0) {
                record.lastContextUsed = Math.max(record.lastContextUsed || 0, rec.telemetry.contextUsed);
              }
              if (rec?.telemetry?.contextWindow > 0 && !record.lastContextWindow) {
                record.lastContextWindow = rec.telemetry.contextWindow;
              }
              if (rec && rec.newlyRecorded > 0) {
                turn.liveDbRecorded = true;
                turn.liveProvisionalPrefix = "";
              }
            }).catch(() => {});
            return turn.liveUsageQueue;
          };
        }
        turn.recordStepLive = (stepObj, stepIdx) => {
          turn.liveUsageQueue = turn.liveUsageQueue.then(async () => {
            if (deletedSessions.has(key)) return;
            if (isAgyPrompt && record.remoteSessionId) {
              const tryDb = async () => reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              let rec = await tryDb();
              if (!rec || rec.newlyRecorded === 0) {
                await new Promise(r => setTimeout(r, 150));
                rec = await tryDb();
              }
              if (rec?.telemetry?.contextUsed > 0) {
                record.lastContextUsed = Math.max(record.lastContextUsed || 0, rec.telemetry.contextUsed);
              }
              if (rec?.telemetry?.contextWindow > 0 && !record.lastContextWindow) {
                record.lastContextWindow = rec.telemetry.contextWindow;
              }
              if (rec && rec.newlyRecorded > 0) {
                turn.liveDbRecorded = true;
                turn.liveProvisionalPrefix = "";
                return;
              }
            }
            // SQLite 尚未落盘或非 Antigravity 外部 ACP Agent：立即写入单步实时请求，回合结束时由精确值无重复替换
            const estOut = Math.max(0, Math.round((stepObj.outChars || 0) / 3.2));
            const estThought = Math.max(0, Math.round((stepObj.thoughtChars || 0) / 3.2));
            const estIn = Math.max(0, (stepObj.used || 0) - estOut);
            if (estIn <= 0 && estOut <= 0) return;
            turn.liveProvisionalPrefix = provisionalPrefix;
            await usageLedger.recordUsageEvent({
              t: stepObj.endedAt || Date.now(),
              agent: m.id,
              providerId: `official_${m.id}`,
              providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
              model: record.model || m.id,
              in: estIn,
              out: estOut,
              reasoning: estThought,
              inNormalized: true,
              ms: Math.max(1, stepObj.apiMs || 1),
              ttftMs: stepObj.ttftMs || 0,
              genMs: stepObj.genMs || 0,
              streamed: Boolean(stepObj.streamed),
              exact: false,
              contextUsed: stepObj.used || (estIn + estOut),
              contextWindow: stepObj.contextWindow || turn.contextWindow || 0,
              status: 200,
              billingKind: "plan",
              sessionId: record.id,
              source: "direct",
              dedupeKey: `${provisionalPrefix}step:${stepIdx}`,
            });
          }).catch(() => {});
          return turn.liveUsageQueue;
        };
      }
      if (isAgyPrompt) {
        turn.scanBrainArtifacts = async () => {
          if (turn._scanningBrain || !record.remoteSessionId) return;
          turn._scanningBrain = true;
          try {
            if (!turn.brainBaseline) turn.brainBaseline = new Map();
            const fresh = await collectSessionBrainPlans(record.remoteSessionId, turn.brainBaseline, m.id);
            for (const plan of fresh) {
              const checklist = plan.artifactType === "task" ? parsePlanChecklist(plan.markdown) : null;
              if (checklist !== null) {
                turn.planSteps = checklist;
                turn.planExplanation = checklist.length ? "执行步骤" : null;
              }
              upsertTurnPlan(turn, {
                id: plan.id,
                title: plan.title,
                text: plan.markdown,
                filePath: plan.path,
                status: plan.requestFeedback ? "running" : "completed",
                requestFeedback: plan.requestFeedback,
                summary: plan.summary,
                artifactType: plan.artifactType,
              });
              notify("agent/event", {
                agentId: m.id,
                sessionId: record.id,
                kind: "acp-update",
                update: {
                  sessionUpdate: "plan",
                  id: plan.id,
                  path: plan.path,
                  title: plan.title,
                  markdown: plan.markdown,
                  ...(checklist !== null ? {entries: checklist, explanation: turn.planExplanation} : {}),
                  requestFeedback: plan.requestFeedback,
                  summary: plan.summary,
                  artifactType: plan.artifactType,
                },
              });
            }
          } catch {}
          finally { turn._scanningBrain = false; }
        };
      }
      if (deletedSessions.has(key)) throw new Error("会话已删除");
      if (preparingPrompts.get(key)?.cancelled) turn.cancelled = true;
      activeTurns.set(key, turn);
      releaseReservation?.();
      notify("sessions/started", {agentId: m.id, sessionId: record.id, turnId, messageId: userMsgId});
      pluginKernel.emitObserve("session.started", {agentId: m.id, sessionId: record.id, cwd: record.cwd});
      async function executeTurnBody() {
        let replyText = "";
        let stopReason = "end_turn";
        let replySaved = false;
        let exactUsage = null;
        let driverContextUsage = null;
        let bridgedDuringTurn = false;
        let terminalEvent;
        const turnStartMs = Date.now();
        try {
          if (turn.cancelled) {
            stopReason = "cancelled";
          } else {
            // Rewrite skill aliases before any context bridge or plugin prefix is added,
            // otherwise the agent receives a normal message instead of a skill command.
            const userPromptText = rewriteSkillCommandInvocation(text, commandAliasesFromRecord(record));
            let promptTextForDriver = userPromptText;
            const consumedContextBridge = Boolean(record.pendingContextBridge);
            bridgedDuringTurn = consumedContextBridge;
            if (consumedContextBridge) {
              promptTextForDriver = buildContextBridgedPrompt(record, userPromptText, userMsgId);
              record.pendingContextBridge = false;
            }
            const linkedSessions = extractSessionLinks(text);
            if (linkedSessions.length) {
              const linkHint = linkedSessions.map(l => `\`solbraid session read "${l.shortLink || l.sessionLink}"\``).join("、");
              promptTextForDriver = `${promptTextForDriver}\n\n[Solbraid 跨会话读取提示：用户引用了其他会话链接，可直接运行 ${linkHint} 读取对应会话上下文（支持 --tail N / --offset N --limit N / --query 关键词 / --include-tools）。]`;
            }
            const beforeHook = await pluginKernel.runBeforePromptHooks({
              agentId: m.id,
              sessionId: record.id,
              cwd: record.cwd,
              text: promptTextForDriver,
            });
            if (turn.cancelled) {
              stopReason = "cancelled";
            } else {
              promptTextForDriver = beforeHook.text;
              for (const notice of beforeHook.notices) {
                notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `[插件:${notice.pluginId}] ${notice.message}`, error: false});
              }
              if (m.protocol === "plugin-driver") {
                const driverId = m.driverId || m.id;
                const driverAbort = new AbortController();
                pluginDriverAborts.set(key, driverAbort);
                let res;
                try {
                  res = await pluginKernel.invokePluginDriver({
                    driverId,
                    sessionId: record.id,
                    prompt: promptTextForDriver,
                    cwd: record.cwd,
                    model: record.model,
                    history: (record.messages || []).slice(-16),
                    signal: driverAbort.signal,
                    onEvent: ev => {
                      if (driverAbort.signal.aborted) return;
                      if (ev?.kind === "chunk" && ev.text) {
                        turn.text += ev.text;
                        if (!turn.firstTokenAt) turn.firstTokenAt = Date.now();
                        turn.lastTokenAt = Date.now();
                        notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: ev.text}}});
                      } else if (ev?.kind === "thought" && ev.text) {
                        if (!turn.currentThought) {
                          const seq = turn.nextThoughtSeq || 0;
                          turn.nextThoughtSeq = seq + 1;
                          turn.currentThought = {id: `thought-${turn.turnId || Date.now()}-${seq}`, text: "", startedAtMs: Date.now(), completedAtMs: 0};
                          turn.thoughts.push(turn.currentThought);
                          turn.timelineOrder.push({type: "thought", ref: turn.currentThought});
                        }
                        turn.currentThought.text += ev.text;
                        notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", itemId: turn.currentThought.id, content: {type: "text", text: ev.text}}});
                      } else if (ev?.kind === "tool" && ev.tool) {
                        const tid = String(ev.tool.toolCallId || ev.tool.id || `tool-${Date.now()}`);
                        const rec = {
                          id: tid,
                          name: String(ev.tool.title || ev.tool.name || "插件工具"),
                          kind: String(ev.tool.kind || "other"),
                          command: ev.tool.command ? String(ev.tool.command) : undefined,
                          cwd: record.cwd,
                          input: typeof ev.tool.rawInput === "string" ? ev.tool.rawInput : JSON.stringify(ev.tool.rawInput ?? ""),
                          result: typeof ev.tool.rawOutput === "string" ? ev.tool.rawOutput : "",
                          status: String(ev.tool.status || "completed"),
                          ts: Date.now(),
                        };
                        turn.toolMap.set(tid, rec);
                        turn.timelineOrder.push({type: "tool", ref: rec});
                        notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "acp-update", update: {sessionUpdate: "tool_call", ...ev.tool}});
                      } else if (ev?.kind === "plan" && ev.plan) {
                        if (typeof ev.plan.markdown === "string" || typeof ev.plan.text === "string") {
                          upsertTurnPlan(turn, {
                            id: String(ev.plan.id || `plan-${Date.now()}`),
                            title: String(ev.plan.title || "执行计划"),
                            text: String(ev.plan.markdown || ev.plan.text || ""),
                            status: String(ev.plan.status || "completed"),
                            requestFeedback: Boolean(ev.plan.requestFeedback),
                          });
                        }
                        notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "acp-update", update: {sessionUpdate: "plan", ...ev.plan}});
                      }
                    },
                  });
                } finally {
                  if (pluginDriverAborts.get(key) === driverAbort) pluginDriverAborts.delete(key);
                }
                replyText = res.text || turn.text || "";
                stopReason = res.stopReason || "end_turn";
                exactUsage = res.usage || null;
                if (stopReason !== "cancelled") {
                  const pluginSoftErr = extractTurnSoftError(turn, replyText);
                  if (pluginSoftErr) {
                    const err = new Error(pluginSoftErr.message);
                    err.retryable = false;
                    err.isSoftError = true;
                    if (pluginSoftErr.httpStatus) err.httpStatus = pluginSoftErr.httpStatus;
                    throw err;
                  }
                }
              } else if (isAgyStreamJson || usesSessionProtocol(m.protocol)) {
                const maxRetries = DEFAULT_NETWORK_MAX_RETRIES;
                let activePromptText = promptTextForDriver;
                let includeImages = true;
                let lastAttemptRemoteId = record.remoteSessionId;
                let lastAttemptHadAccepted = false;
                let lastAttemptWasStreamEof = false;
                for (let attempt = 0; attempt <= maxRetries; attempt++) {
                  let internalCircuitError = null;
                  let rejectInternalCircuit = null;
                  const circuitPromise = new Promise((_, reject) => { rejectInternalCircuit = reject; });
                  circuitPromise.catch(() => {});
                  let logMonitor = {stop() {}};
                  try {
                    if (!drv || drv.closed) {
                      drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                      isAgyStreamJson = drv instanceof AgyStreamJsonDriver;
                    }
                    if (usesSessionProtocol(m.protocol) && !isAgyStreamJson && drv) {
                      const prevRemoteId = record.remoteSessionId;
                      await attachAcpSession(drv, record, {requireModelCatalog: isAgyPrompt && !params.provider?.id});
                      if (isAgyPrompt && record.remoteSessionId && (!turn.brainBaseline || record.remoteSessionId !== prevRemoteId)) {
                        turn.brainBaseline = await snapshotBrainArtifacts(record.remoteSessionId, m.id).catch(() => new Map());
                      }
                      if (record.remoteSessionId && record.remoteSessionId !== prevRemoteId) {
                        await saveSession(record).catch(() => {});
                      }
                    }
                    if (attempt > 0) {
                      notify("agent/event", {
                        agentId: m.id,
                        sessionId: record.id,
                        kind: "acp-update",
                        update: {sessionUpdate: "focus_update", focus: `连接已重建，正在继续生成（第 ${attempt}/${maxRetries} 次重试）…`},
                      });
                      if (record.remoteSessionId && record.remoteSessionId === lastAttemptRemoteId && lastAttemptHadAccepted) {
                        activePromptText = lastAttemptWasStreamEof
                          ? "上一轮请求在流式传输或生成大工具调用时连接中断（unexpected EOF）。请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容；若接下来需要修改或创建较大文件，请拆分为小范围局部 edit_file 或分段写入，避免单次输出过大再次断流。"
                          : "上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。";
                        includeImages = false;
                      } else if (record.pendingContextBridge) {
                        bridgedDuringTurn = true;
                        activePromptText = buildContextBridgedPrompt(record, userPromptText, userMsgId);
                        record.pendingContextBridge = false;
                        includeImages = true;
                      } else {
                        activePromptText = promptTextForDriver;
                        includeImages = true;
                      }
                    } else if (record.pendingContextBridge) {
                      bridgedDuringTurn = true;
                      activePromptText = buildContextBridgedPrompt(record, userPromptText, userMsgId);
                      record.pendingContextBridge = false;
                      includeImages = true;
                    }
                    lastAttemptRemoteId = record.remoteSessionId;
                    if (turn.cancelled) { stopReason = "cancelled"; break; }
                    turn.serverAccepted = false;
                    turn.softError = null;
                    const isCurrentAttempt = drv.isCurrentTurn;
                    logMonitor = (!isAgyStreamJson && isAgyPrompt && drv?._agyLogFile)
                      ? startAgyLogMonitor(drv._agyLogFile, info => {
                        if (!isCurrentAttempt()) return;
                        const reasonLabel = formatAcpNetworkReason(info.reason);
                        const focusMsg = `网络波动（${reasonLabel}），Antigravity 正在重试（第 ${info.attempt} 次）…`;
                        // 对齐 Antigravity 本体（machine_generate.go / cascade_manager.go）单步重试语义：
                        // 当前步因流中断（unexpected EOF 等）触发内部重试时，回滚该未提交步骤产生的全部思考与半截回复，杜绝多次重试叠加成重复推理和重复回复。
                        rollbackUncommittedTurnStep(turn);
                        notify("agent/event", {
                          agentId: m.id,
                          sessionId: record.id,
                          kind: "thought-reset",
                          discardPartial: true,
                          discardUncommittedStep: true,
                          attempt: info.attempt,
                          focus: focusMsg,
                        });
                        const isStreamEof = info.isStreamEof || isHttp2OrStreamEofError(info.reason);
                        const isHttp2Eof = !drv?._forceHttp1 && isStreamEof;
                        // 锁屏/后台网络受限（EPERM/ECONNABORTED）2 次即快速熔断进入网络恢复等待；
                        // 流式 EOF 连续 2 次（或内部重试达 3 次仍无法完成当前步）时立即熔断重建干净连接并附带防大输出断流提示。
                        if (!internalCircuitError && (
                          (info.isSocketPermissionError && info.attempt >= 2) ||
                          (isStreamEof && info.attempt >= 2) ||
                          info.attempt >= 3
                        )) {
                          internalCircuitError = new Error(info.reason || "网络连续重试失败");
                          internalCircuitError.code = "ACP_INTERNAL_RETRY_LOOP";
                          internalCircuitError.retryable = true;
                          internalCircuitError.needsNetworkWait = Boolean(info.isSocketPermissionError);
                          internalCircuitError.needsHttp1Fallback = Boolean(isHttp2Eof || isStreamEof);
                          drv?.cancel?.(record.remoteSessionId).catch(() => {});
                          rejectInternalCircuit?.(internalCircuitError);
                        } else {
                          drv?.touchPromptWatchers?.(record.remoteSessionId);
                        }
                      }, () => {
                        if (isCurrentAttempt()) drv?.touchPromptWatchers?.(record.remoteSessionId);
                      })
                      : {stop() {}};
                    if (isAgyStreamJson) {
                      const args = {cwd: record.cwd, model: record.model, effort: record.effort, mode: record.mode,
                        remoteSessionId: record.remoteSessionId, availableModels: record.availableModels,
                        allowDelegation: record.allowDelegation === true,
                        additionalDirectories: Array.isArray(record.additionalDirectories) ? record.additionalDirectories : []};
                      const sessionImages = includeImages ? savedImages : [];
                      let res;
                      try {
                        res = await drv.prompt(record.id, promptWithSessionImages(activePromptText, sessionImages), args);
                      } catch (error) {
                        if (error.code !== "AGY_CONVERSATION_NOT_FOUND" || turn.cancelled || turn.serverAccepted) throw error;
                        // 原生会话已不可恢复（例如切换了服务商）：改用带上下文的新会话重试本轮。
                        const bridged = buildContextBridgedPrompt(record, activePromptText, userMsgId);
                        res = await drv.prompt(record.id, promptWithSessionImages(bridged, sessionImages), {...args, remoteSessionId: null});
                      }
                      replyText = res.text || turn.text || "";
                      stopReason = res.stopReason || "end_turn";
                      if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
                      exactUsage = res.usage || null;
                      driverContextUsage = res.contextUsage || null;
                    } else {
                      const blocks = [];
                      if (activePromptText) blocks.push({type: "text", text: activePromptText});
                      if (activePromptText && drv.agentCapabilities?.promptCapabilities?.embeddedContext === true) {
                        const embedded = await buildAcpEmbeddedContextBlocks(activePromptText, record.cwd, {allowedRoot: HOME}).catch(() => []);
                        if (embedded.length) blocks.push(...embedded);
                      }
                      if (includeImages) {
                        for (const img of images) {
                          if (img?.base64) blocks.push({type: "image", mimeType: img.mimeType || "image/jpeg", data: img.base64});
                        }
                      }
                      const res = await Promise.race([
                        drv.prompt(record.remoteSessionId, blocks, {stallTimeoutMs: computeStallTimeoutMs(record.effort)}),
                        circuitPromise,
                      ]);
                      stopReason = res?.stopReason || "end_turn";
                      replyText = turn.text;
                      exactUsage = res?.usage || null;
                    }
                    logMonitor.stop();
                    if (turn.cancelled || stopReason === "cancelled") {
                      stopReason = "cancelled";
                      break;
                    }
                    const softErr = extractTurnSoftError(turn, replyText);
                    if (softErr && typeof softErr.trimmedReplyText === "string") {
                      replyText = softErr.trimmedReplyText;
                    }
                    const silentEmpty = !softErr && stopReason === "end_turn" && !replyText.trim() && turn.toolMap.size === 0 && turn.planMap.size === 0 && !(turn.planSteps?.length > 0);
                    if (softErr) {
                      const err = new Error(softErr.message);
                      err.retryable = Boolean(softErr.retryable);
                      err.isSoftNetwork = Boolean(softErr.retryable);
                      err.isSoftError = true;
                      if (softErr.httpStatus) err.httpStatus = softErr.httpStatus;
                      if (isAgyModelCatalogError(err.message)) {
                        err.code = "ACP_MODEL_CATALOG_UNAVAILABLE";
                        err.needsNetworkWait = true;
                        err.retryable = true;
                        err.isSoftNetwork = true;
                      }
                      throw err;
                    }
                    if (silentEmpty) {
                      const err = new Error("服务端未返回任何内容，连接可能已中断");
                      err.retryable = true;
                      err.isSoftNetwork = true;
                      throw err;
                    }
                    break;
                  } catch (attemptErr) {
                    logMonitor.stop();
                    if (turn.cancelled || stopReason === "cancelled") {
                      stopReason = "cancelled";
                      replyText = isSoftAgentErrorReply(turn.text) ? "" : turn.text;
                      break;
                    }
                    if (attemptErr?.remoteSessionId && !record.remoteSessionId) {
                      setRecordRemoteSessionId(record, String(attemptErr.remoteSessionId));
                    }
                    const streamStarted = isAgyStreamJson && (turn.serverAccepted || attemptErr.promptStarted) && (!record.remoteSessionId || (turn.text.trim().length > 0 && !isSoftAgentErrorReply(turn.text)));
                    const canRetry = attempt < maxRetries && !streamStarted && isRetryableAcpError(attemptErr);
                    if (!canRetry) {
                      if (attemptErr?.isSoftNetwork || attemptErr?.code === "ACP_INTERNAL_RETRY_LOOP" || attemptErr?.code === "ACP_MODEL_CATALOG_UNAVAILABLE" || isAgyModelCatalogError(attemptErr?.message)) {
                        const reasonLabel = formatAcpNetworkReason(attemptErr.message);
                        throw new Error(`网络连接异常（${reasonLabel}），已自动重试 ${attempt} 次仍失败，请检查网络或代理后重试`);
                      }
                      throw attemptErr;
                    }
                    // 若官方 Antigravity 遭遇 HTTP/2 / unexpected EOF 流中断，切至 HTTP/1.1 兼容模式（GODEBUG=http2client=0）避开 VPN/NAT 长连接断流
                    const switchToHttp1 = isAgyPrompt && !params.provider?.id && !sessionForceHttp1.get(key) && isHttp2OrStreamEofError(attemptErr);
                    if (switchToHttp1) {
                      sessionForceHttp1.set(key, true);
                      if (sessionForceHttp1.size > 128) sessionForceHttp1.delete(sessionForceHttp1.keys().next().value);
                    }
                    // 记录自动重试前失败的那次直连请求，避免用量中心漏掉重试消耗
                    if (!params.provider?.id) {
                      const retryFailMs = Math.max(1, Date.now() - (turn.stepStartedAt || turnStartMs));
                      void usageLedger.recordUsageEvent({
                        agent: m.id,
                        providerId: `official_${m.id}`,
                        providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                        model: record.model || m.id,
                        ms: retryFailMs,
                        status: 502,
                        err: `自动重试前失败：${attemptErr.message || "网络异常"}`.slice(0, 300),
                        billingKind: "plan",
                        sessionId: record.id,
                        source: "direct",
                      });
                    }
                    turn.stepStartedAt = Date.now();
                    turn.stepFirstTokenAt = 0;
                    turn.stepLastTokenAt = 0;
                    turn.stepToolElapsedMs = 0;
                    turn.stepOutChars = 0;
                    turn.stepThoughtChars = 0;
                    turn.awaitingNextStepStart = false;
                    lastAttemptHadAccepted = Boolean(
                      (turn.serverAccepted || turn.toolMap.size > 0 || (turn.committedTextLength || 0) > 0) &&
                      !isSoftAgentErrorReply(turn.text),
                    );
                    lastAttemptWasStreamEof = isHttp2OrStreamEofError(attemptErr);
                    rollbackUncommittedTurnStep(turn);
                    const needsNetworkWait = isAgyPrompt && !params.provider?.id && isSocketPermissionOrNetworkBlocked(attemptErr);
                    const delayMs = switchToHttp1 ? 1200 : computeRetryDelayMs(attempt);
                    const reasonLabel = formatAcpNetworkReason(attemptErr.message);
                    const delaySec = Math.max(1, Math.round(delayMs / 1000));
                    const retryFocus = needsNetworkWait
                      ? `${reasonLabel}，等待锁屏解除或网络恢复后自动重连（第 ${attempt + 1}/${maxRetries} 次）…`
                      : switchToHttp1
                        ? `${reasonLabel}，切换至 HTTP/1.1 兼容模式重建连接（第 ${attempt + 1}/${maxRetries} 次）…`
                        : `${reasonLabel}，${delaySec}秒后重建连接并重试（第 ${attempt + 1}/${maxRetries} 次）…`;
                    notify("agent/event", {
                      agentId: m.id,
                      sessionId: record.id,
                      kind: "turn-retry",
                      attempt: attempt + 1,
                      maxAttempts: maxRetries,
                      delayMs: needsNetworkWait ? 0 : delayMs,
                      reason: reasonLabel,
                      focus: retryFocus,
                      clearPartialThought: true,
                      discardSoftReply: true,
                      discardUncommittedStep: true,
                    });
                    // 主动停止失效进程以释放旧 Go HTTP/2 连接池与 0 模型缓存，并等待网络真正恢复后再冷启新进程
                    stopSessionDriver(key);
                    drv = null;
                    if (needsNetworkWait) {
                      const probeEnv = baseEnv(m, null, networkConfig, userGlobalEnv, null, record.id);
                      const waitRes = await waitForNetworkRecovery(turn, {
                        agentId: m.id,
                        sessionId: record.id,
                        env: probeEnv,
                        initialReason: attemptErr?.message || reasonLabel,
                      });
                      if (waitRes.cancelled || turn.cancelled) {
                        stopReason = "cancelled";
                        replyText = "";
                        break;
                      }
                      if (!waitRes.recovered) {
                        throw new Error(`锁屏或后台网络受限超过等待上限（${reasonLabel}），请解锁屏幕或检查网络/代理后重试`);
                      }
                      const settleMs = Number(process.env.GALIAIS_NET_WAIT_POLL_MS) > 0 ? 50 : 350;
                      const keepGoing = await sleepCancellable(turn, settleMs);
                      if (!keepGoing || turn.cancelled) {
                        stopReason = "cancelled";
                        replyText = "";
                        break;
                      }
                    } else {
                      const keepGoing = await sleepCancellable(turn, delayMs);
                      if (!keepGoing || turn.cancelled) {
                        stopReason = "cancelled";
                        replyText = "";
                        break;
                      }
                    }
                  }
                }
              } else if (m.protocol === "pi-rpc") {
                if (!drv || drv.closed) {
                  drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                }
                await drv.start();
                if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
                  await drv.switchSession(record.remoteSessionId).catch(() => {});
                }
                if (record.model && drv.currentModelId() !== record.model) {
                  await drv.setModel(record.id, record.model).catch(() => {});
                }
                if (record.effort) {
                  await drv.setConfigOption(record.id, "thought_level", record.effort).catch(() => {});
                }
                const res = await drv.prompt(record.id, promptTextForDriver, {images});
                replyText = res.text || "";
                stopReason = res.stopReason || "end_turn";
                if (res.usage) exactUsage = res.usage;
                if (res.contextUsage) driverContextUsage = res.contextUsage;
                if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
              } else {
                const cliMaxRetries = DEFAULT_NETWORK_MAX_RETRIES;
                for (let cliAttempt = 0; cliAttempt <= cliMaxRetries; cliAttempt++) {
                  try {
                    if (!drv || drv.closed) {
                      drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                    }
                    let effectivePrompt = promptTextForDriver;
                    if (record.messages.length <= 1) {
                      const skillIndex = await extSync.buildSkillsPromptIndex(m.id, record.cwd).catch(() => "");
                      if (skillIndex) effectivePrompt = `${skillIndex}\n\n${promptTextForDriver}`;
                    }
                    const res = await drv.prompt(record.id, effectivePrompt, {
                      cwd: record.cwd,
                      model: record.model,
                      remoteSessionId: record.remoteSessionId,
                    });
                    replyText = res.text || "";
                    stopReason = res.stopReason || "end_turn";
                    if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
                    if (stopReason !== "cancelled") {
                      const cliSoftErr = extractTurnSoftError(turn, replyText);
                      if (cliSoftErr) {
                        const err = new Error(cliSoftErr.message);
                        err.retryable = Boolean(cliSoftErr.retryable);
                        err.isSoftNetwork = Boolean(cliSoftErr.retryable);
                        err.isSoftError = true;
                        if (cliSoftErr.httpStatus) err.httpStatus = cliSoftErr.httpStatus;
                        throw err;
                      }
                    }
                    break;
                  } catch (cliErr) {
                    if (turn.cancelled || cliAttempt >= cliMaxRetries || turn.text.trim().length > 0 || !isRetryableAcpError(cliErr)) {
                      throw cliErr;
                    }
                    const reasonLabel = formatAcpNetworkReason(cliErr.message);
                    const delayMs = computeRetryDelayMs(cliAttempt);
                    rollbackUncommittedTurnStep(turn);
                    notify("agent/event", {
                      agentId: m.id,
                      sessionId: record.id,
                      kind: "turn-retry",
                      attempt: cliAttempt + 1,
                      maxAttempts: cliMaxRetries,
                      delayMs,
                      reason: reasonLabel,
                      focus: `${reasonLabel}，${Math.max(1, Math.round(delayMs / 1000))}秒后自动重试（第 ${cliAttempt + 1}/${cliMaxRetries} 次）…`,
                      clearPartialThought: true,
                      discardSoftReply: true,
                      discardUncommittedStep: true,
                    });
                    stopSessionDriver(key);
                    drv = null;
                    const keepGoing = await sleepCancellable(turn, delayMs);
                    if (!keepGoing || turn.cancelled) {
                      stopReason = "cancelled";
                      replyText = "";
                      break;
                    }
                  }
                }
              }
            }
          }
          if (turn.currentThought && !turn.currentThought.completedAtMs) {
            turn.currentThought.completedAtMs = Date.now();
            turn.currentThought = null;
          }
          if (turn.usageEnd !== null) record.lastContextUsed = turn.usageEnd;
          const effectiveWindow = turn.contextWindow || driverContextUsage?.size || providerContextWindow(params.provider, record.model) || inferModelContextWindow(record.model, Boolean(params.provider?.id));
          if (effectiveWindow > 0) record.lastContextWindow = effectiveWindow;
          const effectiveContextUsed = turn.usageEnd ?? driverContextUsage?.used ?? null;
          const isCompactCommand = text.trim().toLowerCase().startsWith("/compact");
          // Antigravity 1.5.15+ 在 ACP 与 Stream-JSON/自定义服务商下均原生支持前导 /compact，上下文占用达到 85% 自动触发压缩。
          if (
            isAgyPrompt &&
            (isAgyStreamJson || m.protocol === "acp" || Boolean(params.provider?.id)) &&
            stopReason === "end_turn" &&
            !isCompactCommand &&
            effectiveContextUsed !== null &&
            effectiveWindow > 0 &&
            effectiveContextUsed >= Math.floor(effectiveWindow * 0.85)
          ) {
            const pct = Math.min(100, Math.round((effectiveContextUsed / effectiveWindow) * 100));
            notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `上下文占用已达 ${pct}%，正在自动压缩历史上下文…`, error: false});
            try {
              if (isAgyStreamJson) {
                const cmpRes = await drv.prompt(record.id, "/compact", {
                  cwd: record.cwd, model: record.model, effort: record.effort, mode: record.mode, remoteSessionId: record.remoteSessionId, availableModels: record.availableModels,
                });
                if (cmpRes?.remoteSessionId) setRecordRemoteSessionId(record, cmpRes.remoteSessionId);
                if (cmpRes?.contextUsage?.used > 0) {
                  turn.usageEnd = cmpRes.contextUsage.used;
                  record.lastContextUsed = cmpRes.contextUsage.used;
                }
              } else if (usesSessionProtocol(m.protocol) && record.remoteSessionId) {
                await drv.prompt(record.remoteSessionId, [{type: "text", text: "/compact"}]);
                if (turn.usageEnd !== null) record.lastContextUsed = turn.usageEnd;
              }
              notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: "上下文已自动压缩", error: false});
            } catch (cmpErr) {
              notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `自动压缩未完成：${cmpErr.message}`, error: false});
            }
          }
          if (typeof turn.scanBrainArtifacts === "function") {
            await turn.scanBrainArtifacts();
          }
          // Antigravity 子代理完成后补填召回结果文本，确保时间线卡片与持久化记录均可直接展示子代理汇报摘要
          if (isAgyPrompt && turn.toolMap.size > 0) {
            const subagentTools = [...turn.toolMap.values()].filter(r => {
              const nm = String(r?.name || "").trim().replace(/^Run\s+/i, "").toLowerCase();
              const curRes = String(r?.result || "").trim();
              const emptyOrBoilerplate = !curRes || /^Created the following subagent:/i.test(curRes);
              return nm === "invoke_subagent" && emptyOrBoilerplate;
            });
            if (subagentTools.length > 0) {
              const pids = [record.remoteSessionId, ...(Array.isArray(record.previousRemoteSessionIds) ? record.previousRemoteSessionIds : []), record.id].filter(Boolean);
              const subs = await listAntigravitySubagents({home: homeForAgent(m.id), parentIds: pids, limit: 40}).catch(() => []);
              for (const toolRec of subagentTools) {
                let parsedIn = null;
                try { if (typeof toolRec.input === "string" && toolRec.input.trim().startsWith("{")) parsedIn = JSON.parse(toolRec.input); } catch {}
                const roleHint = String(parsedIn?.Role || parsedIn?.role || "").trim().toLowerCase();
                const promptHint = String(parsedIn?.Prompt || parsedIn?.prompt || "").trim().replace(/\s+/g, " ").toLowerCase().slice(0, 64);
                const matched = subs.find(s => {
                  if (!s?.recallText) return false;
                  const sRole = String(s.role || s.title || "").trim().toLowerCase();
                  const sPrompt = String(s.promptPreview || "").trim().replace(/\s+/g, " ").toLowerCase();
                  return (promptHint.length >= 20 && sPrompt.includes(promptHint.slice(0, 40))) || (roleHint && sRole === roleHint);
                });
                if (matched?.recallText) {
                  toolRec.result = matched.recallText.slice(0, 4000);
                  notify("agent/event", {
                    agentId: m.id,
                    sessionId: record.id,
                    turnId: turn.turnId,
                    kind: "acp-update",
                    update: {
                      sessionUpdate: "tool_call_update",
                      toolCallId: toolRec.id,
                      title: toolRec.name,
                      status: toolRec.status || "completed",
                      rawOutput: toolRec.result,
                    },
                  });
                }
              }
            }
          }
          const finalContextUsage = (record.lastContextUsed != null || effectiveWindow > 0)
            ? {used: record.lastContextUsed ?? -1, size: effectiveWindow}
            : null;
          const doneAt = Date.now();
          const persisted = persistTurnTimelineEntries(record, turn, doneAt, turnStartMs);
          replySaved = persisted.replySaved;
          const committedTurnAgentTexts = persisted.committedTurnAgentTexts;
          if (replySaved && committedTurnAgentTexts.length > 0) {
            if (committedTurnAgentTexts.length > 1 || (replyText && replyText.trim() !== committedTurnAgentTexts[0])) {
              const wasStreamed = Boolean(turn.text && turn.text === replyText);
              replyText = committedTurnAgentTexts.join("\n\n");
              if (wasStreamed) turn.text = replyText;
            }
            record.preview = replyText.trim().slice(0, 120);
          } else if (!replySaved && replyText && !isSoftAgentErrorReply(replyText)) {
            record.messages.push({id: `agent-${turnId}-0`, role: "agent", text: replyText, ts: doneAt});
            replySaved = true;
            record.preview = replyText.trim().slice(0, 120);
          }
          record.updatedAt = doneAt;
          const wallDurationMs = Math.max(0, doneAt - turnStartMs);
          if (turn.toolActiveSince > 0) {
            turn.toolElapsedMs += Math.max(0, doneAt - turn.toolActiveSince);
            turn.toolActiveSince = 0;
          }
          const apiDurationMs = Math.max(1, wallDurationMs - Math.min(wallDurationMs, turn.toolElapsedMs));
          const ttftMs = turn.firstTokenAt > turnStartMs ? Math.max(1, turn.firstTokenAt - turnStartMs) : 0;
          const rawGenMs = turn.firstTokenAt > 0 && turn.lastTokenAt > turn.firstTokenAt ? (turn.lastTokenAt - turn.firstTokenAt) : 0;
          const genMs = Math.max(0, rawGenMs - Math.min(rawGenMs, turn.toolElapsedMs));
          const hasExactUsage = Boolean(
            exactUsage && (
              exactUsage.input_tokens !== undefined || exactUsage.inputTokens !== undefined ||
              exactUsage.output_tokens !== undefined || exactUsage.outputTokens !== undefined
            )
          );
          const estIn = Math.max(1, Math.ceil(text.length / 3.2));
          const estOut = Math.max(1, Math.ceil(replyText.length / 3.2));
          const acpDelta = (turn.usageEnd !== null && turn.usageStart !== null)
            ? Math.max(0, turn.usageEnd - turn.usageStart)
            : (turn.usageEnd || 0);
          const rawInTok = exactUsage?.input_tokens ?? exactUsage?.inputTokens ?? (acpDelta > estOut ? acpDelta - estOut : Math.max(acpDelta, estIn));
          const outTok = exactUsage?.output_tokens ?? exactUsage?.outputTokens ?? estOut;
          const cacheRead = exactUsage?.cache_read_tokens ?? exactUsage?.cached_read_tokens ?? exactUsage?.cachedReadTokens ?? exactUsage?.cacheReadTokens ?? exactUsage?.cachedContentTokenCount ?? 0;
          const cacheWrite = exactUsage?.cache_write_tokens ?? exactUsage?.cached_write_tokens ?? exactUsage?.cachedWriteTokens ?? exactUsage?.cacheWriteTokens ?? 0;
          const reasoning = exactUsage?.thinking_tokens ?? exactUsage?.thoughtTokens ?? exactUsage?.reasoningTokens ?? exactUsage?.thoughtsTokenCount ?? 0;
          const rawTotal = exactUsage?.total_tokens ?? exactUsage?.totalTokens ?? exactUsage?.totalTokenCount ?? 0;
          // Antigravity (agy) 返回的 inputTokens 为未命中缓存的增量输入，需合并 cacheRead + cacheWrite 为统一总输入口径。
          const inTok = hasExactUsage
            ? resolveNormalizedTotalInput(rawInTok, outTok, cacheRead, cacheWrite, rawTotal, isAgyPrompt, reasoning)
            : Math.max(rawInTok, cacheRead + cacheWrite);
          const normalizedUsage = {
            inputTokens: inTok,
            outputTokens: outTok,
            cachedReadTokens: cacheRead,
            cachedWriteTokens: cacheWrite,
            thoughtTokens: reasoning,
            totalTokens: rawTotal > 0 ? Math.max(rawTotal, inTok + outTok) : (inTok + outTok),
          };
          // 直连账号（未经过本地 provider-gateway）在此等待进行中的实时记账队列收尾，并做精确守恒对账（替换临时估算行，零重复）
          if (!params.provider?.id) {
            await turn.liveUsageQueue?.catch(() => {});
            const isTurnCancelled = Boolean(turn.cancelled || stopReason === "cancelled");
            let dbReconciledCount = 0;
            if (isAgyPrompt && record.remoteSessionId) {
              const reconciled = await reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              if (reconciled?.telemetry?.stepCount > 0) {
                dbReconciledCount = reconciled.telemetry.stepCount;
                if (reconciled.newlyRecorded > 0) turn.liveProvisionalPrefix = "";
                if (reconciled.telemetry.contextUsed > 0) {
                  record.lastContextUsed = Math.max(record.lastContextUsed || 0, reconciled.telemetry.contextUsed);
                }
                if (reconciled.telemetry.contextWindow > 0 && !record.lastContextWindow) {
                  record.lastContextWindow = reconciled.telemetry.contextWindow;
                }
              }
            }
            if (dbReconciledCount === 0) {
              const stepRows = buildPerStepUsageRecords({
                steps: turn.llmSteps,
                inTok,
                outTok,
                cacheRead,
                cacheWrite,
                reasoning,
                usageStart: turn.initialContextUsed ?? 0,
                turnStartMs,
                doneAt,
                apiDurationMs,
                ttftMs,
                genMs,
                streamed: turn.firstTokenAt > 0,
                hasExactUsage,
                contextUsed: record.lastContextUsed || (inTok + outTok),
                contextWindow: effectiveWindow || 0,
              });
              let pendingReplacePrefix = turn.liveProvisionalPrefix || "";
              for (let si = 0; si < stepRows.length; si++) {
                const row = stepRows[si];
                const isLastCancelled = isTurnCancelled && si === stepRows.length - 1;
                void usageLedger.recordUsageEvent({
                  t: row.t,
                  agent: m.id,
                  providerId: `official_${m.id}`,
                  providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                  model: record.model || m.id,
                  in: row.in,
                  out: row.out,
                  cacheRead: row.cacheRead,
                  cacheWrite: row.cacheWrite,
                  reasoning: row.reasoning,
                  inNormalized: true,
                  ms: row.ms,
                  ttftMs: row.ttftMs,
                  genMs: row.genMs,
                  streamed: row.streamed,
                  exact: row.exact,
                  contextUsed: row.contextUsed,
                  contextWindow: row.contextWindow,
                  status: isLastCancelled ? 499 : 200,
                  err: isLastCancelled ? "用户中断" : "",
                  billingKind: "plan",
                  sessionId: record.id,
                  source: "direct",
                  dedupeKey: `${m.id}:${record.id}:turn:${turnId}:step:${si}`,
                  ...(pendingReplacePrefix ? {replacesPrefix: pendingReplacePrefix} : {}),
                });
                pendingReplacePrefix = "";
              }
            }
          }
          const turnDiff = await devTools.captureGitDiff(record.cwd);
          await saveSession(record);
          refreshNativeTitle(record, m);
          const completedText = Buffer.byteLength(replyText || "", "utf8") <= 2 * 1024 * 1024 ? (replyText || "") : "";
          const textStreamed = Boolean(turn.text && turn.text === replyText);
          pluginKernel.emitObserve("session.completed", {agentId: m.id, sessionId: record.id, stopReason, cwd: record.cwd});
          const afterHook = await pluginKernel.runAfterResponseHooks({
            agentId: m.id,
            sessionId: record.id,
            cwd: record.cwd,
            text: replyText,
            stopReason,
          });
          if (!deletedSessions.has(key)) {
            for (const notice of afterHook.notices) {
              notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `[插件:${notice.pluginId}] ${notice.message}`, error: false});
            }
          }
          terminalEvent = ["sessions/completed", {
            agentId: m.id,
            sessionId: record.id,
            turnId,
            messageId: userMsgId,
            stopReason,
            text: completedText,
            textStreamed,
            turnDiff,
            usage: normalizedUsage,
            contextUsage: finalContextUsage,
            remoteSessionId: record.remoteSessionId,
          }];
          return {stopReason, text: replyText, turnDiff, usage: normalizedUsage, contextUsage: finalContextUsage,
            remoteSessionId: record.remoteSessionId};
        } catch (error) {
          stopSessionDriver(key);
          if (bridgedDuringTurn && !replySaved) {
            setRecordRemoteSessionId(record, null);
            record.pendingContextBridge = true;
          }
          if (!params.provider?.id) {
            await turn.liveUsageQueue?.catch(() => {});
            // 若中途异常前尚未实时写入过步骤，补记已完成的模型步骤，避免重复记账也避免漏记
            if (!turn.liveDbRecorded && !turn.liveProvisionalPrefix) {
              const completedSteps = Array.isArray(turn.llmSteps) ? turn.llmSteps.filter(s => s && s.used > 0) : [];
              for (let si = 0; si < completedSteps.length; si++) {
                const st = completedSteps[si];
                const estOutStep = Math.max(0, Math.round((st.outChars || 0) / 3.2));
                const estInStep = Math.max(0, st.used - estOutStep);
                void usageLedger.recordUsageEvent({
                  t: st.endedAt || Date.now(),
                  agent: m.id,
                  providerId: `official_${m.id}`,
                  providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                  model: record.model || m.id,
                  in: estInStep,
                  out: estOutStep,
                  inNormalized: true,
                  ms: Math.max(1, st.apiMs || 1),
                  ttftMs: st.ttftMs || 0,
                  genMs: st.genMs || 0,
                  streamed: Boolean(st.streamed),
                  exact: false,
                  contextUsed: st.used,
                  contextWindow: st.contextWindow || turn.contextWindow || 0,
                  status: 200,
                  billingKind: "plan",
                  sessionId: record.id,
                  source: "direct",
                  dedupeKey: `err:${m.id}:${record.id}:${turnId}:step:${si}`,
                });
              }
            }
            const isCancelledErr = Boolean(turn.cancelled) || /用户中断|cancelled|canceled/i.test(String(error?.message || ""));
            const cleanErrForLedger = stripSoftErrorPrefix(error?.message || "") || "Execution failed";
            const errHttpStatus = error?.httpStatus || extractHttpStatusFromSoftError(cleanErrForLedger) || 500;
            void usageLedger.recordUsageEvent({
              agent: m.id,
              providerId: `official_${m.id}`,
              providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
              model: record.model || m.id,
              ms: Math.max(1, Date.now() - (turn.stepStartedAt || turnStartMs)),
              status: isCancelledErr ? 499 : errHttpStatus,
              err: isCancelledErr ? "用户中断" : cleanErrForLedger,
              billingKind: "plan",
              sessionId: record.id,
              source: "direct",
            });
          }
          const failAt = Date.now();
          const cleanErrMsg = stripSoftErrorPrefix(error?.message || "") || "执行失败";
          if (!replySaved && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
            const persistedPartial = persistTurnTimelineEntries(record, turn, failAt, turnStartMs);
            replySaved = persistedPartial.replySaved;
          } else if (turn.text && !replySaved && !isSoftAgentErrorReply(turn.text)) {
            const splitPartial = splitTrailingSoftAgentError(turn.text);
            const partialText = splitPartial ? splitPartial.body : turn.text;
            if (partialText.trim()) {
              record.messages.push({id: `agent-${failAt}`, role: "agent", text: partialText, ts: failAt});
            }
          }
          record.messages.push({id: `error-${failAt}`, role: "notice", text: cleanErrMsg, error: true, ts: failAt});
          record.updatedAt = failAt;
          pluginKernel.emitObserve("session.failed", {agentId: m.id, sessionId: record.id, message: cleanErrMsg});
          let failureMessage = cleanErrMsg;
          try { await saveSession(record); }
          catch (saveError) { failureMessage += "（保存会话失败：" + saveError.message + "）"; }
          terminalEvent = ["sessions/failed", {agentId: m.id, sessionId: record.id, turnId, messageId: userMsgId, message: failureMessage}];
          if (!isAsync) throw error;
        } finally {
          if (activeTurns.get(key) === turn) {
            drivers.get(key)?.bindTurn(null);
            activeTurns.delete(key);
            if (terminalEvent && !deletedSessions.has(key)) notify(...terminalEvent);
          }
        }
      }
      if (isAsync) {
        // 先写出受理响应，再开始钩子与驱动；activeTurns 已登记，取消可立即命中。
        setImmediate(() => { void executeTurnBody().catch(() => {}); });
        return {accepted: true, async: true, turnId, messageId: userMsgId};
      }
      return await executeTurnBody();
    }

    case "sessions/cancel": {
      const agentId = validateAgentId(params.agentId);
      const preparing = preparingPrompts.get(agentId + ":" + params.sessionId);
      if (preparing) preparing.cancelled = true;
      const m = resolveManifestOrNull(agentId);
      const record = await loadStoredSession(agentId, params.sessionId).catch(() => null);
      const key = `${agentId}:${params.sessionId}`;
      const activeTurn = activeTurns.get(key);
      if (activeTurn) {
        activeTurn.cancelled = true;
        try { activeTurn.abortRetry?.(); } catch {}
      }
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("用户中断了会话"));
      }
      const pAbort = pluginDriverAborts.get(key);
      if (pAbort) {
        pluginDriverAborts.delete(key);
        try { pAbort.abort(new Error("用户中断了会话")); } catch {}
      }
      pluginKernel.cancelPluginDriver(m?.driverId || agentId, params.sessionId);
      const drv = drivers.get(key);
      if (drv) {
        const sessionId = usesSessionProtocol(m?.protocol) ? (record?.remoteSessionId || params.sessionId) : params.sessionId;
        await drv.cancel(sessionId, {
          recycleOnHang: true,
          onRecycle: () => { if (drivers.get(key) === drv) stopSessionDriver(key); },
        }).catch(() => {});
      }
      return {ok: true};
    }

    case "sessions/steer": {
      const m = requireManifest(params.agentId, "发送引导");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const text = typeof params.text === "string" ? params.text : "";
      const images = Array.isArray(params.images) ? params.images : [];
      if (!text.trim() && !images.length) throw new Error("引导内容不能为空");
      const key = `${m.id}:${record.id}`;
      const activeTurn = activeTurns.get(key);
      const drv = drivers.get(key);
      const now = Date.now();
      const userMsgId = (typeof params.clientMessageId === "string" && params.clientMessageId.trim())
        ? params.clientMessageId.trim().slice(0, 128)
        : `user-${now}`;
      if (activeTurn && drv && !drv.closed && typeof drv.steer === "function") {
        const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
        await drv.steer(text, images);
        record.messages.push({id: userMsgId, role: "user", text, imageCount: savedImages.length, images: savedImages, ts: now});
        record.preview = text.trim().slice(0, 120);
        record.updatedAt = now;
        await saveSession(record);
        return {ok: true, mode: "native", messageId: userMsgId};
      }
      if (activeTurn) {
        await handleRequest("sessions/cancel", {agentId: m.id, sessionId: record.id}).catch(() => {});
        const deadline = Date.now() + 3000;
        while (activeTurns.has(key) && Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 30));
        }
        if (activeTurns.has(key)) {
          stopSessionDriver(key);
          activeTurns.delete(key);
        }
      }
      const promptRes = await handleRequest("sessions/prompt", {
        ...params,
        agentId: m.id,
        sessionId: record.id,
        clientMessageId: userMsgId,
        async: true,
      });
      return {ok: true, mode: "interrupt_continue", messageId: userMsgId, ...promptRes};
    }

    case "sessions/compact": {
      const m = requireManifest(params.agentId, "压缩上下文");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${m.id}:${record.id}`;
      if (m.protocol === "pi-rpc") {
        let drv = drivers.get(key);
        if (!drv || drv.closed) {
          drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, record.launchOpts || null);
        }
        await drv.start();
        if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
          await drv.switchSession(record.remoteSessionId).catch(() => {});
        }
        const res = await drv.compact(params.instructions || null);
        return {ok: true, native: true, result: res ?? {}};
      }
      return await handleRequest("sessions/prompt", {
        agentId: m.id,
        sessionId: record.id,
        text: params.instructions ? `/compact ${params.instructions}` : "/compact",
        provider: params.provider || null,
        apiKey: params.apiKey || null,
        async: true,
      });
    }

    case "sessions/revertBefore": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      let activeTurn = activeTurns.get(key);
      if (activeTurn?.cancelled) {
        const deadline = Date.now() + 1500;
        while (activeTurns.get(key) === activeTurn && Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 25));
        }
        activeTurn = activeTurns.get(key);
      }
      if (activeTurn) throw new Error("当前会话正在运行任务，请先停止后再编辑重发");
      const targetId = typeof params.messageId === "string" && params.messageId.trim() ? params.messageId.trim() : null;
      const userTurnIndex = Number.isInteger(params.userTurnIndex) && params.userTurnIndex >= 0 ? params.userTurnIndex : -1;
      const userTurnIndexFromTail = Number.isInteger(params.userTurnIndexFromTail) && params.userTurnIndexFromTail >= 0
        ? params.userTurnIndexFromTail : -1;
      const beforeText = typeof params.beforeText === "string" ? params.beforeText.trim() : "";
      const allowLocalFallback = params.allowLocalFallback === true;
      const inputCursor = typeof params.cursor === "string" && params.cursor.includes(":") ? params.cursor : null;
      if (!targetId && userTurnIndex < 0 && userTurnIndexFromTail < 0) {
        throw new Error("缺少待回退的用户消息标识");
      }
      const msgs = Array.isArray(record.messages) ? record.messages : [];
      const visibleUserIndices = [];
      for (let i = 0; i < msgs.length; i++) {
        if (isVisibleHubUserMessage(msgs[i])) visibleUserIndices.push(i);
      }
      let idx = targetId ? msgs.findIndex(msg => msg?.role === "user" && msg?.id === targetId) : -1;
      let localOnlyUnpersisted = false;
      if (idx < 0 && userTurnIndex >= 0) {
        if (userTurnIndex >= visibleUserIndices.length) {
          localOnlyUnpersisted = true;
        } else {
          const cand = visibleUserIndices[userTurnIndex];
          const candText = String(msgs[cand]?.text || "").trim();
          if (!beforeText || candText === beforeText) idx = cand;
        }
      }
      if (idx < 0 && !localOnlyUnpersisted && userTurnIndexFromTail >= 0) {
        if (visibleUserIndices.length === 0) {
          if (allowLocalFallback) localOnlyUnpersisted = true;
        } else if (userTurnIndexFromTail < visibleUserIndices.length) {
          const cand = visibleUserIndices[visibleUserIndices.length - 1 - userTurnIndexFromTail];
          const candText = String(msgs[cand]?.text || "").trim();
          if (!beforeText || candText === beforeText) {
            idx = cand;
          } else if (userTurnIndexFromTail === 0 && allowLocalFallback) {
            localOnlyUnpersisted = true;
          }
        } else if (allowLocalFallback) {
          localOnlyUnpersisted = true;
        }
      }
      if (idx < 0 && !localOnlyUnpersisted && msgs.length === 0 && allowLocalFallback) {
        localOnlyUnpersisted = true;
      }
      if (localOnlyUnpersisted) {
        return {
          ok: true,
          mode: "local",
          retainedCount: msgs.length,
          hasContextBridge: Boolean(record.pendingContextBridge),
          remappedCursor: inputCursor,
        };
      }
      if (idx < 0) throw new Error("未找到待回退的消息，请重新打开会话");
      record.messages = msgs.slice(0, idx);
      const manifest = resolveManifestOrNull(agentId);
      const existingDrv = drivers.get(key);
      const prevRemoteId = record.remoteSessionId;
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已回退"));
      }
      if (existingDrv && !existingDrv.closed && usesSessionProtocol(manifest?.protocol) && !(existingDrv instanceof AgyStreamJsonDriver)) {
        // 复用已启动并完成鉴权的热 ACP 进程，仅解除旧远端会话绑定并在后台关闭旧远端会话，避免下次重试/编辑重发重新冷启动 3-6 秒。
        existingDrv._attachedSessionId = null;
        existingDrv.lastActivity = Date.now();
        if (prevRemoteId && typeof existingDrv.closeSession === "function") {
          void existingDrv.closeSession(prevRemoteId).catch(() => {});
        }
      } else if (existingDrv && !existingDrv.closed && existingDrv instanceof AgyStreamJsonDriver) {
        existingDrv._killPersistent();
        existingDrv.lastActivity = Date.now();
      } else {
        stopSessionDriver(key);
      }
      setRecordRemoteSessionId(record, null);
      record.plan = [];
      record.planExplanation = null;
      record.lastContextUsed = null;
      const hasPrior = record.messages.some(msg => (msg?.role === "user" || msg?.role === "agent") && typeof msg.text === "string" && msg.text.trim());
      record.pendingContextBridge = hasPrior;
      const lastTextMsg = [...record.messages].reverse().find(msg => (msg?.role === "user" || msg?.role === "agent") && typeof msg.text === "string" && msg.text.trim());
      record.preview = lastTextMsg ? lastTextMsg.text.trim().slice(0, 120) : "";
      if (record.messages.length === 0) {
        record.firstPromptPreview = null;
        if (!isAgyEngine(agentId)) record.title = "新会话";
      }
      let remappedCursor = null;
      if (inputCursor) {
        const sep = inputCursor.indexOf(":");
        const endIdx = sep > 0 ? Number(inputCursor.slice(0, sep)) : -1;
        const expectedId = sep > 0 ? inputCursor.slice(sep + 1) : "";
        if (Number.isSafeInteger(endIdx) && endIdx >= 1 && endIdx < record.messages.length &&
            String(record.messages[endIdx]?.id ?? "") === expectedId) {
          remappedCursor = inputCursor;
        }
      }
      record.updatedAt = Date.now();
      await saveSession(record);
      return {
        ok: true,
        mode: "reverted",
        retainedCount: (record.messages || []).length,
        hasContextBridge: Boolean(record.pendingContextBridge),
        remappedCursor,
      };
    }

    case "sessions/rename": {
      const record = await loadStoredSession(params.agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      record.title = String(params.title || "").trim().slice(0, 120) || record.title;
      record.updatedAt = Date.now();
      await saveSession(record);
      const renameDrv = drivers.get(`${params.agentId}:${params.sessionId}`);
      if (renameDrv && !renameDrv.closed && typeof renameDrv.setSessionName === "function") {
        void renameDrv.setSessionName(record.title).catch(() => {});
      }
      return {ok: true};
    }

    case "sessions/delete": {
      const agentId = validateAgentId(params.agentId);
      const key = `${agentId}:${params.sessionId}`;
      markSessionDeleted(key);
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已删除"));
      }
      const pAbort = pluginDriverAborts.get(key);
      if (pAbort) {
        pluginDriverAborts.delete(key);
        try { pAbort.abort(new Error("会话已删除")); } catch {}
      }
      pluginKernel.cancelPluginDriver(agentId, params.sessionId);
      const deletingTurn = activeTurns.get(key);
      if (deletingTurn) {
        deletingTurn.cancelled = true;
        try { deletingTurn.abortRetry?.(); } catch {}
      }
      activeTurns.delete(key);
      const existingRec = sessions.get(key) || await loadStoredSession(agentId, params.sessionId).catch(() => null);
      const existingDrv = drivers.get(key);
      if (existingDrv && existingRec?.remoteSessionId && typeof existingDrv.closeSession === "function") {
        await existingDrv.closeSession(existingRec.remoteSessionId).catch(() => {});
      }
      stopSessionDriver(key);
      sessionApiKeys.delete(key);
      await fs.rm(sessionFile(agentId, params.sessionId), {force: true});
      const indexDir = path.join(SESSIONS_ROOT, agentId, ".summaries");
      await fs.rm(path.join(indexDir, params.sessionId + ".json"), {force:true}).catch(error => console.error("清理会话摘要失败", error.code));
      await fs.rmdir(indexDir).catch(error => { if (!["ENOTEMPTY","ENOENT","EEXIST"].includes(error.code)) console.error("清理摘要目录失败", error.code); });
      sessions.delete(key);
      if (isAgyEngine(agentId)) {
        const agentHome = homeForAgent(agentId);
        const safeSid = String(params.sessionId || "").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
        if (safeSid) {
          await fs.rm(path.join(agentHome, ".gemini", "antigravity-cli", "solbraid-sessions", `settings-${safeSid}.json`), {force: true}).catch(() => {});
        }
        const remoteId = String(existingRec?.remoteSessionId || "").trim();
        if (/^[a-zA-Z0-9_-]{8,128}$/.test(remoteId)) {
          execFileAsync(antigravityInstallation.binary, ["conversations", "clean", "--yes", remoteId], {
            env: baseEnv(manifests.get(agentId) || manifests.get("antigravity") || null, null),
            timeout: 10_000,
            maxBuffer: 64 * 1024,
          }).catch(() => {});
        }
      }
      // 若该已卸载插件驱动目录下不再有任何残留会话文件，顺带回收空目录
      await fs.rmdir(path.join(SESSIONS_ROOT, agentId)).catch(() => {});
      return {ok: true};
    }

    case "sessions/archive": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      if (params.archived !== false && activeTurns.has(key)) throw new Error("当前会话正在运行任务，请先停止后再归档");
      record.archived = params.archived !== false;
      record.updatedAt = Date.now();
      if (record.archived) stopSessionDriver(key);
      await saveSession(record);
      return {ok: true, archived: record.archived};
    }

    case "sessions/fork": {
      const agentId = validateAgentId(params.agentId);
      const source = await loadStoredSession(agentId, params.sessionId);
      if (!source) throw new Error("源会话不存在");
      const newId = randomUUID();
      const rawMsgs = Array.isArray(source.messages) ? source.messages : [];
      let clonedMsgs = rawMsgs.map(m => ({...m}));
      const hasTruncation = params.upToMessageId != null;
      if (hasTruncation) {
        const idx = clonedMsgs.findIndex(m => m?.id === params.upToMessageId && typeof params.upToMessageId === "string" && params.upToMessageId.length > 0);
        if (idx < 0) throw new Error("历史节点未找到或已过期，请刷新后重试");
        clonedMsgs = clonedMsgs.slice(0, idx + 1);
      }
      const hasHistory = clonedMsgs.some(m => (m?.role === "user" || m?.role === "agent") && typeof m.text === "string" && m.text.trim());
      const firstUser = clonedMsgs.find(message => message.role === "user");
      const firstPromptPreview = firstUser?.text?.trim().split(/\r?\n/)[0].slice(0, 80) || (firstUser?.imageCount ? "[图片]" : "");
      const baseSourceTitle = sessionTitle(source).replace(/（分支）$/, "").trim();
      const defaultTitle = baseSourceTitle && baseSourceTitle !== "新会话"
        ? `${baseSourceTitle}（分支）`.slice(0, 120)
        : "分支会话";
      let nativeForkRemoteId = null;
      let nativeForkMeta = null;
      const manifest = manifests.get(agentId);
      const isAgyFork = isAgyEngine(manifest || agentId);
      const sourceUsesStreamJson = isAgyFork && source.launchOpts?.transport === "stream-json";
      if (!hasTruncation && manifest?.protocol === "acp" && source.remoteSessionId && !source.providerId) {
        const forkKey = `${agentId}:${newId}`;
        try {
          // 即使是 Antigravity Headless (stream-json) 会话，底层会话存储与 ACP 互通，统一借 ACP 原生 session/fork 完整克隆历史
          const forkLaunchOpts = sourceUsesStreamJson
            ? {...(source.launchOpts || {}), transport: "acp"}
            : (source.launchOpts || null);
          const drv = await getDriver(manifest, source.cwd || path.join(HOME, "workspace"), null, newId, null, forkLaunchOpts);
          const servers = await mcpServersForSession(agentId, newId, source.cwd || path.join(HOME, "workspace"), source.allowDelegation === true);
          const extraDirs = Array.isArray(source.additionalDirectories) ? source.additionalDirectories : [];
          const forked = typeof drv.forkSession === "function"
            ? await drv.forkSession(source.remoteSessionId, source.cwd || path.join(HOME, "workspace"), servers, extraDirs)
            : null;
          if (forked?.sessionId) {
            nativeForkRemoteId = forked.sessionId;
            nativeForkMeta = forked;
            const loadedModels = Array.isArray(forked?.models?.availableModels) ? forked.models.availableModels.length : 0;
            const loadedCfgModels = Array.isArray(forked?.configOptions)
              ? (forked.configOptions.find(opt => opt?.id === "model")?.options?.length || 0)
              : 0;
            const hasModelCatalog = loadedModels > 0 || loadedCfgModels > 0;
            drv._modelCatalogLoaded = hasModelCatalog;
            if (sourceUsesStreamJson || (isAgyFork && !hasModelCatalog)) {
              stopSessionDriver(forkKey);
            } else {
              // 留空 _attachedSessionId，使分支首次发言由 attachAcpSession 统一校验/同步模型、模式与推理强度
              drv._attachedSessionId = null;
            }
          } else {
            stopSessionDriver(forkKey);
          }
        } catch {
          stopSessionDriver(forkKey);
        }
      } else if (!hasTruncation && manifest?.protocol === "pi-rpc" && source.remoteSessionId) {
        const forkKey = `${agentId}:${newId}`;
        try {
          const drv = await getDriver(manifest, source.cwd || path.join(HOME, "workspace"), source.providerId ? {id: source.providerId, model: source.model || null} : null, newId, null, source.launchOpts || null);
          await drv.switchSession(source.remoteSessionId);
          const cloned = await drv.cloneSession();
          if (cloned?.sessionId && !cloned.cancelled) {
            nativeForkRemoteId = cloned.sessionId;
            nativeForkMeta = {
              models: {availableModels: drv.availableModels, currentModelId: drv.currentModelId()},
              configOptions: drv.getConfigOptions(),
            };
          } else {
            stopSessionDriver(forkKey);
          }
        } catch {
          stopSessionDriver(forkKey);
        }
      }
      const forkedAvailableModels = Array.isArray(nativeForkMeta?.models?.availableModels) && nativeForkMeta.models.availableModels.length > 0
        ? (isAgyFork ? groupAgyModelsList(nativeForkMeta.models.availableModels) : nativeForkMeta.models.availableModels)
        : source.availableModels;
      const forkedAvailableModes = availableModesForManifest(
        manifests.get(agentId) || null,
        Array.isArray(nativeForkMeta?.modes?.availableModes) && nativeForkMeta.modes.availableModes.length > 0
          ? nativeForkMeta.modes.availableModes
          : source.availableModes,
      );
      const forkedConfigOptions = Array.isArray(nativeForkMeta?.configOptions) && nativeForkMeta.configOptions.length > 0
        ? nativeForkMeta.configOptions
        : source.configOptions;
      const cloned = {
        ...source,
        id: newId,
        remoteSessionId: nativeForkRemoteId,
        parentSessionId: source.id,
        parentKind: "fork",
        archived: false,
        title: (typeof params.title === "string" && params.title.trim())
          ? params.title.trim().slice(0, 120)
          : defaultTitle,
        nativeTitle: null,
        firstPromptPreview,
        updatedAt: Date.now(),
        messages: clonedMsgs,
        pendingContextBridge: nativeForkRemoteId ? false : hasHistory,
        additionalDirectories: Array.isArray(source.additionalDirectories) ? [...source.additionalDirectories] : [],
        availableModels: forkedAvailableModels,
        availableModes: forkedAvailableModes,
        configOptions: forkedConfigOptions,
      };
      sessions.set(`${agentId}:${newId}`, cloned);
      await saveSession(cloned);
      const {messages: _omittedMessages, ...clonedMeta} = cloned;
      return {
        session: {
          ...clonedMeta,
          title: sessionTitle(cloned),
          messageCount: clonedMsgs.length,
          sessionLink: buildSessionLink(agentId, newId),
          shortLink: buildShortSessionLink(agentId, newId),
        },
        nativeForked: Boolean(nativeForkRemoteId),
      };
    }

    case "sessions/addDir": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      if (activeTurns.has(key)) throw new Error("请先等待本轮结束后再附加工作区目录");
      const rawDir = String(params.dir || "").trim();
      if (!rawDir || !path.isAbsolute(rawDir)) throw new Error("附加目录必须是绝对路径");
      const resolved = await fs.realpath(rawDir);
      if (!(await fs.stat(resolved)).isDirectory()) throw new Error("附加目录不存在");
      const prev = Array.isArray(record.additionalDirectories) ? record.additionalDirectories : [];
      record.additionalDirectories = [...new Set([...prev, resolved])].slice(0, 16);
      record.updatedAt = Date.now();
      stopSessionDriver(key);
      await saveSession(record);
      return {ok: true, additionalDirectories: record.additionalDirectories};
    }

    case "sessions/syncAcp": {
      const agentId = validateAgentId(params.agentId || "antigravity");
      const m = requireManifest(agentId);
      if (m.protocol !== "acp") return {imported: 0, total: 0};
      const cwd = params.cwd || path.join(HOME, "workspace");
      const probeKey = `${agentId}:__sync_acp__`;
      const drv = await getDriver(m, cwd, null, "__sync_acp__", null, null);
      try {
        const existing = await listStoredSessions(agentId);
        const knownRemote = new Map(existing.map(s => [s.remoteSessionId, s.id]));
        let imported = 0;
        let total = 0;
        for await (const item of nativeSessions(drv, params.cwd || null)) {
          total++;
          const rId = String(item?.sessionId || item?.id || "").trim();
          if (!rId) continue;
          if (knownRemote.has(rId)) {
            await adoptNativeTitle(agentId, knownRemote.get(rId), rId, nativeTitleOf(item));
            continue;
          }
          const localId = randomUUID();
          const rec = {
            agentId,
            driverName: m.name || agentId,
            id: localId,
            remoteSessionId: rId,
            title: null,
            nativeTitle: nativeTitleOf(item),
            firstPromptPreview: typeof item?.preview === "string" ? item.preview.trim().split(/\r?\n/)[0].slice(0, 80) : "",
            preview: String(item?.preview || item?.summary || "").slice(0, 140),
            cwd: item?.cwd || cwd,
            updatedAt: Number(item?.updatedAt || item?.lastModified || Date.now()),
            model: item?.model || null,
            mode: item?.mode || null,
            providerId: null,
            messages: [],
            additionalDirectories: [],
          };
          sessions.set(`${agentId}:${localId}`, rec);
          await saveSession(rec);
          knownRemote.set(rId, localId);
          imported++;
        }
        return {imported, total};
      } finally {
        stopSessionDriver(probeKey);
      }
    }

    case "agy/changelog": {
      const bin = antigravityInstallation.binary;
      const env = baseEnv(manifests.get("antigravity") || null, null);
      const {stdout, stderr} = await execFileAsync(bin, ["-p", "/changelog", "--output-format", "text"], {env, timeout: 20_000, maxBuffer: 512 * 1024})
        .catch(e => ({stdout: e.stdout || "", stderr: e.stderr || e.message}));
      return {text: String(stdout || stderr || "").trim().slice(0, 64_000), version: antigravityInstallation.version};
    }

    case "agy/doctor": {
      const bin = antigravityInstallation.binary;
      const env = baseEnv(manifests.get("antigravity") || null, null);
      const runSub = async (args) => {
        try {
          const {stdout, stderr} = await execFileAsync(bin, args, {env, timeout: 15_000, maxBuffer: 256 * 1024});
          return {ok: true, out: String(stdout || stderr || "").trim()};
        } catch (err) {
          return {ok: false, out: String(err?.stdout || err?.stderr || err?.message || err).trim()};
        }
      };
      const [ver, auth, mcp, plugins, agents, convs] = await Promise.all([
        runSub(["--version"]),
        queryAuthStatus("antigravity").catch(e => ({loggedIn: false, authMethod: "error", raw: e.message})),
        runSub(["mcp", "list"]),
        runSub(["plugin", "list", "--json"]),
        runSub(["agents"]),
        runSub(["conversations", "list", "--limit", "10"]),
      ]);
      return {
        ok: ver.ok,
        version: antigravityInstallation.version,
        binary: bin,
        auth,
        mcpOutput: mcp.out,
        pluginsOutput: plugins.out,
        agentsOutput: agents.out,
        conversationsOutput: convs.out,
        versionOutput: ver.out,
      };
    }

    case "agy/authLogout": {
      const m = manifests.get("antigravity");
      if (m) {
        const probeKey = "antigravity:__logout__";
        try {
          const drv = await getDriver(m, path.join(HOME, "workspace"), null, "__logout__", null, null);
          await drv.logout().catch(() => {});
        } catch {} finally {
          stopSessionDriver(probeKey);
        }
      }
      return await logoutAuth("antigravity");
    }

    case "agy/authenticate": {
      const allowed = new Set(["oauth-personal", "oauth-business", "gemini-api-key", "agent-platform"]);
      const methodId = String(params?.methodId || "").trim();
      if (!allowed.has(methodId)) throw new Error(`不支持的 Antigravity 认证方式：${methodId}`);
      const m = requireManifest("antigravity");
      const probeKey = "antigravity:__auth_method__";
      const drv = await getDriver(m, path.join(HOME, "workspace"), null, "__auth_method__", params?.apiKey || null, null);
      try {
        await drv.start();
        const result = await drv.authenticate(methodId);
        const pool = accountPoolStore.reconcileAgent("antigravity");
        invalidateAgyQuotaCache({clearLsEndpoints: true});
        await syncOfficialSessionsAfterAccountChange("antigravity", {
          activeKey: pool?.activeKey || null,
          tier: pool?.live?.tier || null,
          reason: "authenticate",
        }).catch(() => {});
        return {ok: true, methodId, authMethods: drv.authMethods || [], result: result ?? {}};
      } finally {
        stopSessionDriver(probeKey);
      }
    }

    case "sessions/setModel": {
      const m = requireManifest(params.agentId, "切换模型");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const previousModel = record.model;
      const previousConfigOptions = record.configOptions;
      const previousEffort = record.effort;
      const rawSelected = params.model || (usesSessionProtocol(m.protocol) ? record.defaultModel : null);
      if (usesSessionProtocol(m.protocol) && !rawSelected) throw new Error("此会话未记录默认模型，请选择具体模型");
      const isAgyM = isAgyEngine(m);
      const normalizedModel = isAgyM && !record.providerId && rawSelected ? splitAgyModelEffort(rawSelected).baseId : toAppModel(m.id, record.providerId, rawSelected);
      const concreteModel = isAgyM && !record.providerId && normalizedModel
        ? (resolveAgyConcreteModel(normalizedModel, record.effort, null, record.availableModels) || normalizedModel)
        : normalizedModel;
      const wireModel = toWireModel(m.id, record.providerId, concreteModel);
      let appliedLive = false;
      if (m.protocol === "pi-rpc" && concreteModel) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && typeof drv.setModel === "function") {
          const setRes = await drv.setModel(record.id, concreteModel).catch(() => null);
          if (setRes) appliedLive = true;
        }
      } else if (m.protocol === "acp" && record.remoteSessionId && wireModel) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setModel === "function") {
          let setErr = null;
          const setOk = await drv.setModel(record.remoteSessionId, wireModel).then(() => true, (err) => { setErr = err; return false; });
          if (setErr?.code === -32002) {
            drv._attachedSessionId = null;
          } else if (setOk) {
            appliedLive = true;
          } else if (typeof drv.setConfigOption === "function") {
            const fallbackVal = isAgyM ? normalizedModel : wireModel;
            const cfgRes = await drv.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch((err) => {
              if (err?.code === -32002) drv._attachedSessionId = null;
              return null;
            });
            if (cfgRes) {
              if (Array.isArray(cfgRes.configOptions)) {
                record.configOptions = normalizeConfigOptionsForAgent(m.id, record.providerId, cfgRes.configOptions).configOptions;
              }
              appliedLive = true;
            }
          }
        }
      }
      record.model = normalizedModel;
      if (isAgyM && !record.providerId) {
        const curIdentity = getOfficialAccountIdentity("antigravity");
        if (curIdentity?.activeKey) record.accountKey = curIdentity.activeKey;
        if (curIdentity?.rtHash) record.accountRtHash = curIdentity.rtHash;
        if (curIdentity?.credHash) record.accountCredHash = curIdentity.credHash;
        if (params.model && normalizedModel && /orchestrator/i.test(String(record.defaultModel || ""))) {
          record.defaultModel = normalizedModel;
        }
        delete record.accountSyncRequired;
      }
      if (record.providerId && normalizedModel !== previousModel) record.effort = null;
      if (Array.isArray(record.configOptions) && record.configOptions.length && normalizedModel) {
        const concreteSplit = isAgyM && !record.providerId ? splitAgyModelEffort(concreteModel) : {baseId: normalizedModel, effort: null};
        record.configOptions = updateConfigOptionValues(record.configOptions, {
          model: concreteSplit.baseId || normalizedModel,
          ...(concreteSplit.effort ? {thought_level: concreteSplit.effort} : {}),
        });
      }
      if (usesSessionProtocol(m.protocol) && normalizedModel && normalizedModel !== previousModel) {
        if (appliedLive) delete record._pendingModelSync;
        else if (normalizedModel !== previousModel || isAgyM) record._pendingModelSync = true;
      }
      try { await saveSession(record); } catch (error) { record.model = previousModel; record.effort = previousEffort; record.configOptions = previousConfigOptions; stopSessionDriver(`${m.id}:${record.id}`); throw error; }
      return {ok: true, model: record.model, effort: record.effort};
    }

    case "sessions/setMode": {
      const m = requireManifest(params.agentId, "切换会话模式");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const previousMode = record.mode;
      const previousConfigOptions = record.configOptions;
      const nextMode = params.mode || null;
      const wantBypass = nextMode === "bypass";
      const wasBypass = Boolean(record.launchOpts?.bypassPermissions);
      // Agents that report no session modes (Pi reports thinking levels instead)
      // must never receive a session/set_mode for one of those levels.
      // Antigravity owns its own permission-mode list; leave it untouched.
      const modeAdvertised = isAgyEngine(m) || (
        manifests.get(m.id)?.capabilities?.modes !== false
        && (!Array.isArray(record.availableModes) || record.availableModes.some(mode => mode?.id === nextMode))
      );
      if (!wantBypass && nextMode && !modeAdvertised) throw new Error(`此 Agent 不支持会话模式：${nextMode}`);
      let appliedLive = false;
      if (usesSessionProtocol(m.protocol) && wantBypass !== wasBypass) {
        record.launchOpts = {...(record.launchOpts || {}), bypassPermissions: wantBypass};
        record.bypassPermissions = wantBypass;
        stopSessionDriver(`${m.id}:${record.id}`);
      } else if (usesSessionProtocol(m.protocol) && record.remoteSessionId && nextMode && !wantBypass && modeAdvertised) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setMode === "function") {
          try {
            await drv.setMode(record.remoteSessionId, nextMode);
            appliedLive = true;
          } catch (modeErr) {
            if (modeErr?.code === -32002) {
              drv._attachedSessionId = null;
            } else {
              throw modeErr;
            }
          }
        }
      }
      record.mode = wantBypass ? previousMode : nextMode;
      if (nextMode && !wantBypass && Array.isArray(record.configOptions) && record.configOptions.length) {
        record.configOptions = updateConfigOptionValues(record.configOptions, {mode: nextMode});
      }
      if (usesSessionProtocol(m.protocol) && nextMode && !wantBypass && nextMode !== previousMode) {
        if (appliedLive) delete record._pendingModeSync;
        else record._pendingModeSync = true;
      } else if (wantBypass) {
        delete record._pendingModeSync;
      }
      try { await saveSession(record); } catch (error) { record.mode = previousMode; record.configOptions = previousConfigOptions; stopSessionDriver(`${m.id}:${record.id}`); throw error; }
      return {ok: true};
    }

    case "sessions/setBypass": {
      const m = requireManifest(params.agentId, "切换执行权限");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      // The driver restarts to apply launch flags; never abort a working turn.
      if (activeTurns.has(`${m.id}:${record.id}`)) throw new Error("会话正在执行，请等待本轮结束后再切换执行权限");
      const enabled = params.enabled === true;
      const previous = Boolean(record.launchOpts?.bypassPermissions ?? record.bypassPermissions);
      record.launchOpts = {...(record.launchOpts || {}), bypassPermissions: enabled};
      record.bypassPermissions = enabled;
      if (usesSessionProtocol(m.protocol) && enabled !== previous) stopSessionDriver(`${m.id}:${record.id}`);
      await saveSession(record);
      return {ok: true, bypassPermissions: enabled};
    }

    case "sessions/setConfigOption": {
      const m = requireManifest(params.agentId, "更新配置项");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const configId = String(params.configId || "").trim();
      const value = String(params.value || "").trim();
      if (configId === "thought_level" && params.value == null && record.providerId) {
        record.effort = null;
        record.configOptions = updateConfigOptionValues(record.configOptions || [], {[configId]: ""});
        await saveSession(record);
        return {ok: true, configOptions: record.configOptions};
      }
      if (!configId || !value) throw new Error("配置参数不能为空");
      let updatedOptions = record.configOptions || [];
      let appliedLive = false;
      if (m.protocol === "pi-rpc") {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && typeof drv.setConfigOption === "function") {
          const res = await drv.setConfigOption(record.id, configId, value).catch(() => null);
          if (res) {
            if (Array.isArray(res.configOptions)) updatedOptions = res.configOptions;
            appliedLive = true;
          }
        }
      } else if (m.protocol === "acp" && record.remoteSessionId) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setConfigOption === "function") {
          let cfgErr = null;
          const acpConfigId = record.acpConfigAliases?.[configId] || configId;
          const wireValue = configId === "model" ? toWireModel(m.id, record.providerId, value) : value;
          const res = await drv.setConfigOption(record.remoteSessionId, acpConfigId, wireValue).catch((err) => { cfgErr = err; return null; });
          if (cfgErr?.code === -32002) {
            drv._attachedSessionId = null;
          } else {
            if (Array.isArray(res?.configOptions)) {
              const normalized = normalizeConfigOptionsForAgent(m.id, record.providerId, res.configOptions);
              updatedOptions = normalized.configOptions;
              if (Object.keys(normalized.aliases).length) record.acpConfigAliases = normalized.aliases;
            } else {
              updatedOptions = updateConfigOptionValues(updatedOptions, {[configId]: value});
            }
            // 仅当 setConfigOption 失败或返回配置未确认目标 thought_level/model 时才回退补发 setModel，避免 agy 重复切换同一模型两次
            const confirmedThought = Array.isArray(res?.configOptions)
              ? thoughtConfigOption(res.configOptions)?.currentValue
              : null;
            const confirmedModel = Array.isArray(res?.configOptions)
              ? toAppModel(m.id, record.providerId, res.configOptions.find(opt => opt?.id === "model")?.currentValue)
              : null;
            const expectedBaseModel = record.model ? splitAgyModelEffort(record.model).baseId : null;
            const thoughtAlreadyApplied = Boolean(res)
              && confirmedThought === value
              && (!confirmedModel || !expectedBaseModel || confirmedModel === expectedBaseModel);
            const isAgyCfg = isAgyEngine(m);
            if (isAgyCfg && configId === "thought_level" && record.model && typeof drv.setModel === "function" && !thoughtAlreadyApplied) {
              const concrete = resolveAgyConcreteModel(record.model, value, null, record.availableModels);
              const setOk = concrete ? await drv.setModel(record.remoteSessionId, concrete).then(() => true, (err) => {
                if (err?.code === -32002) drv._attachedSessionId = null;
                return false;
              }) : false;
              appliedLive = Boolean(res) || setOk;
            } else {
              appliedLive = Boolean(res);
            }
          }
        }
      }
      if (!appliedLive) {
        updatedOptions = updateConfigOptionValues(updatedOptions, {[configId]: value});
      }
      record.configOptions = updatedOptions;
      if (configId === "thought_level") {
        record.effort = value;
        if (usesSessionProtocol(m.protocol)) {
          if (appliedLive) delete record._pendingEffortSync;
          else {
            record._pendingEffortSync = true;
            if (isAgyEngine(m) && record.model) record._pendingModelSync = true;
          }
        }
      }
      if (configId === "model") {
        record.model = isAgyEngine(m) && !record.providerId ? (splitAgyModelEffort(value).baseId || value) : value;
        if (usesSessionProtocol(m.protocol)) {
          if (appliedLive) delete record._pendingModelSync;
          else record._pendingModelSync = true;
        }
      }
      await saveSession(record);
      return {ok: true, configOptions: updatedOptions};
    }

    case "agy/usage": {
      const agyPool = accountPoolStore.reconcileAgent("antigravity");
      const agyActive = agyPool.accounts.find(a => a.key === agyPool.activeKey) || null;
      const agyKey = agyActive?.key || "";
      const agyHash = agyPool.live?.credHash || "";
      const agyEmail = agyActive?.email || agyPool.live?.email || "";
      const cliQuota = await fetchCachedAgyLiveQuota({
        force: params?.force === true,
        accountKey: agyKey,
        credHash: agyHash,
        email: agyEmail,
      });
      const quota = (cliQuota && Array.isArray(cliQuota.windows) && cliQuota.windows.length > 0)
        ? cliQuota
        : (await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: agyEmail}).catch(() => null)) || cliQuota;
      return {quota: quota || null};
    }
    case "agy/catalog":
      return await queryAgyCatalog(params.apiKey || null);
    case "agy/plugins":
      return await handleAgyPlugins(params);
    case "agy/mcp":
      return await handleAgyMcp(params);
    case "claude/plugins":
      return await handleClaudePlugins(params);
    case "pi/packages":
      return await handlePiPackages(params);
    case "pi/settings":
      return await handlePiSettings(params);
    case "toolOrchestration/settings":
      return await handleToolOrchestrationSettings(params);
    case "pi/auth":
      return await handlePiAuth(params);
    case "sessions/bash": {
      const agentId = validateAgentId(params.agentId);
      const sessionId = String(params.sessionId || "").trim();
      const command = String(params.command || "").trim();
      if (!sessionId || !command) throw new Error("缺少 sessionId 或命令");
      const manifest = manifests.get(agentId);
      if (!manifest || manifest.protocol !== "pi-rpc") {
        throw new Error("当前 Agent 不支持 sessions/bash");
      }
      const record = await loadStoredSession(agentId, sessionId);
      if (!record) throw new Error("会话不存在");
      const drv = await getDriver(
        manifest,
        record.cwd || path.join(HOME, "workspace"),
        record.providerId ? {id: record.providerId, model: record.model || null} : null,
        sessionId,
        null,
        record.launchOpts || null,
      );
      if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
        await drv.switchSession(record.remoteSessionId).catch(() => {});
      }
      const res = await drv.runBash(command, {excludeFromContext: params.excludeFromContext === true});
      return {
        ok: true,
        output: String(res?.output || ""),
        exitCode: typeof res?.exitCode === "number" ? res.exitCode : 0,
        cancelled: Boolean(res?.cancelled),
        truncated: Boolean(res?.truncated),
      };
    }
    case "agents/ecosystem": {
      const targetId = String(params?.agentId || "").trim();
      const targetCwd = String(params?.cwd || "").trim();
      return await extSync.inspectAgentEcosystem({
        agentId: targetId,
        cwd: targetCwd,
        home: homeForAgent(targetId),
      });
    }
    case "agy/artifacts":
      return await listAgyArtifacts();
    case "usage/summary":
      return await usageLedger.queryUsageSummary(params);
    case "usage/exportCsv":
      return await usageLedger.exportUsageCsv(params);
    case "usage/record":
      await usageLedger.recordUsageEvent(params);
      return {ok: true};
    case "usage/clear":
      return await usageLedger.clearUsageLedger(params);
    case "sessions/telemetry": {
      const agentId = String(params.agentId || "").trim().toLowerCase();
      const sessionId = String(params.sessionId || "").trim();
      if (!agentId || !sessionId) throw new Error("缺少 agentId 或 sessionId");
      const isAgyTel = isAgyEngine(agentId);
      const localRecord = isAgyTel
        ? await loadStoredSession(agentId, sessionId).catch(() => null)
        : {id: sessionId, model: params.model || "", providerId: params.providerId || null};
      const reconciled = await reconcileSessionTelemetryToLedger({
        agentId,
        sessionId: localRecord?.id || sessionId,
        remoteSessionId: localRecord?.remoteSessionId || sessionId,
        localRecord,
        home: isAgyTel ? homeForAgent(agentId) : HOME,
        recordUsageEvent: params.reconcile !== false ? usageLedger.recordUsageEvent : null,
      }).catch(() => null);
      let telemetry = reconciled?.telemetry || null;
      if (telemetry?.rateLimits) {
        const normQuota = normalizeRateLimitWindow(telemetry.rateLimits, `${agentId}-telemetry`);
        if (normQuota) accountPoolStore.saveQuotaSnapshot(agentId, normQuota);
      }
      if (!telemetry || !telemetry.contextUsed) {
        const ledgerSum = await usageLedger.queryUsageSummary({period: "all", view: "sessions", sessionId}).catch(() => null);
        const sessRow = Array.isArray(ledgerSum?.bySession) ? ledgerSum.bySession.find(s => s?.id === sessionId) : null;
        if (sessRow && sessRow.maxContextUsed > 0) {
          telemetry = {
            agentId,
            sessionId,
            model: params.model || (Array.isArray(sessRow.models) ? sessRow.models[0] : "") || "",
            contextUsed: sessRow.maxContextUsed,
            contextWindow: sessRow.contextWindow || inferModelContextWindow(params.model || "", Boolean(params.providerId)),
            totalInputTokens: sessRow.inputTokens || 0,
            totalOutputTokens: sessRow.outputTokens || 0,
            cachedInputTokens: sessRow.cacheReadTokens || 0,
            cacheWriteTokens: sessRow.cacheWriteTokens || 0,
            reasoningTokens: sessRow.reasoningTokens || 0,
            totalTokens: sessRow.totalTokens || 0,
            stepCount: sessRow.requests || 0,
          };
        }
      }
      return {telemetry: telemetry || null};
    }
    case "accounts/list": {
      if (params?.agentId) {
        return {pool: accountPoolStore.reconcileAgent(params.agentId)};
      }
      return {pools: accountPoolStore.listAll()};
    }
    case "accounts/prepareAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      stopDriver(targetAgent);
      const pool = accountPoolStore.prepareAdd(targetAgent, params);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, t: Date.now()});
      return {pool};
    }
    case "accounts/completeAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const res = accountPoolStore.completeAdd(targetAgent, params);
      if (res?.ok) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: res.key || res.pool?.activeKey || null,
          tier: res.pool?.live?.tier || null,
          reason: "complete_add",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      }
      return res;
    }
    case "accounts/saveCurrent": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const res = accountPoolStore.saveCurrentSnapshot(targetAgent, params || {});
      if (res?.ok) {
        notify("accounts/changed", {agentId: targetAgent, activeKey: res.key || res.pool?.activeKey || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/rollbackAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      stopDriver(targetAgent);
      const res = accountPoolStore.rollbackAdd(targetAgent);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.pool?.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "rollback_add",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/restoreBackup": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再恢复凭据");
      }
      const res = accountPoolStore.restoreLastBackup(targetAgent);
      stopDriver(targetAgent);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.pool?.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "restore_backup",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/switch": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再切换账号");
      }
      const beforeIdentity = getOfficialAccountIdentity(targetAgent);
      const res = accountPoolStore.switchAccount(targetAgent, params.key);
      const sameActiveSlot = Boolean(
        beforeIdentity?.activeKey && res?.activeKey &&
        String(beforeIdentity.activeKey).toLowerCase() === String(res.activeKey).toLowerCase(),
      );
      if (!sameActiveSlot) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") {
          invalidateAgyQuotaCache({clearLsEndpoints: true});
        }
        const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: res.activeKey || null,
          tier: res.pool?.live?.tier || null,
          reason: "switch",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      } else {
        notify("accounts/changed", {agentId: targetAgent, activeKey: res.activeKey || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/switchNext": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再轮换账号");
      }
      const res = accountPoolStore.switchToNextAvailable(targetAgent, params || {});
      stopDriver(targetAgent);
      if (targetAgent === "antigravity") {
        invalidateAgyQuotaCache({clearLsEndpoints: true});
      }
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "switch_next",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/update": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const pool = accountPoolStore.updateAccount(targetAgent, params.key, params);
      notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, switched: false, t: Date.now()});
      return {pool};
    }
    case "accounts/remove": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const beforeIdentity = getOfficialAccountIdentity(targetAgent);
      const pool = accountPoolStore.removeAccount(targetAgent, params.key);
      const removedWasActive = Boolean(
        !pool.activeKey ||
        !beforeIdentity?.activeKey ||
        String(beforeIdentity.activeKey).toLowerCase() !== String(pool.activeKey).toLowerCase(),
      );
      if (removedWasActive) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: pool.activeKey || null,
          tier: pool.live?.tier || null,
          reason: "remove",
          skipCatalogProbe: !pool.live?.exists,
        }).catch(() => {});
      } else {
        notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, switched: false, t: Date.now()});
      }
      return {pool};
    }
    case "accounts/exportBackup": {
      const backup = accountPoolStore.exportPoolBackup(params?.agentId || null);
      return {ok: true, backup, json: JSON.stringify(backup, null, 2)};
    }
    case "accounts/importBackup": {
      const res = accountPoolStore.importPoolBackup(params?.json ?? params?.backup ?? params?.raw, {
        agentId: params?.agentId || null,
        alias: params?.alias || "",
        note: params?.note || "",
        overwrite: params?.overwrite !== false,
        activate: params?.activate === true,
      });
      const affectedAgent = String(params?.agentId || res?.agentId || "").trim().toLowerCase();
      if (params?.activate === true && affectedAgent) {
        stopDriver(affectedAgent);
        if (affectedAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        const syncSummary = await syncOfficialSessionsAfterAccountChange(affectedAgent, {
          activeKey: res?.activeKey || res?.key || null,
          reason: "import_activate",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      } else {
        notify("accounts/changed", {agentId: affectedAgent || "all", activeKey: res?.activeKey || res?.key || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/quotaRefresh": {
      const targets = params?.agentId ? [String(params.agentId).toLowerCase()] : ["antigravity", "claude", "codex"];
      const fastMode = params?.fast === true;
      const forceLive = params?.force === true;
      const quotas = {};
      const now = Date.now();
      const allRecords = await usageLedger.readAllUsageRecords(now - 7 * 24 * 3600_000).catch(() => []);
      for (const ag of targets) {
        const pool = accountPoolStore.reconcileAgent(ag);
        const activeAcc = pool.accounts.find(a => a.key === pool.activeKey) || null;
        const startActiveKey = activeAcc?.key || "";
        const startCredHash = pool.live?.credHash || "";
        const startEmail = activeAcc?.email || pool.live?.email || "";
        const cachedValid = isQuotaSnapshotValidForAccount(activeAcc?.quota, {
          accountKey: startActiveKey,
          credHash: startCredHash,
          email: startEmail,
          requireCredMatch: ag === "antigravity",
        });
        let liveQuota = cachedValid ? activeAcc.quota : null;
        if (ag === "antigravity") {
          if (!startCredHash) {
            invalidateAgyQuotaCache({clearLsEndpoints: false});
            liveQuota = null;
          } else if (fastMode) {
            const cacheMatchesActive = Boolean(
              agyQuotaCache.quota &&
              Array.isArray(agyQuotaCache.quota.windows) &&
              agyQuotaCache.quota.windows.length > 0 &&
              agyQuotaCache.accountKey === startActiveKey &&
              agyQuotaCache.credHash === startCredHash,
            );
            if (cacheMatchesActive) {
              liveQuota = agyQuotaCache.quota;
            }
          } else {
            const fresh = await fetchCachedAgyLiveQuota({
              force: forceLive,
              accountKey: startActiveKey,
              credHash: startCredHash,
              email: startEmail,
            });
            if (fresh && Array.isArray(fresh.windows) && fresh.windows.length > 0) {
              liveQuota = fresh;
            } else {
              const lsQuota = await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: startEmail}).catch(() => null);
              if (lsQuota && isQuotaSnapshotValidForAccount(lsQuota, {accountKey: startActiveKey, credHash: startCredHash, email: startEmail})) {
                liveQuota = lsQuota;
              } else if (fresh) {
                liveQuota = fresh;
              }
            }
            if (!liveQuota?.tier) {
              const tierInfo = await fetchAntigravitySubscriptionTier({
                home: HOME,
                env: baseEnv(manifests.get("antigravity") || null, null),
                timeoutMs: 8_000,
              }).catch(() => null);
              const lsFallbackTier = !tierInfo?.tier
                ? (await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: startEmail}).catch(() => null))?.tier || agyHiddenRouter.lastDetectedTier || null
                : null;
              const resolvedTier = tierInfo?.tier || lsFallbackTier || null;
              if (resolvedTier) {
                liveQuota = {
                  ...(liveQuota || {source: "agy-tier-probe", updatedAt: new Date().toISOString()}),
                  tier: resolvedTier,
                };
              }
            }
          }
        }
        const fiveHourSince = now - 5 * 3600_000;
        let fiveHourTokens = 0, fiveHourReqs = 0, weeklyTokens = 0, weeklyReqs = 0;
        for (const r of allRecords) {
          if (r.agent !== ag || r.source !== "direct") continue;
          const tok = (r.in || 0) + (r.out || 0);
          weeklyTokens += tok;
          weeklyReqs++;
          if (r.t >= fiveHourSince) {
            fiveHourTokens += tok;
            fiveHourReqs++;
          }
        }
        const mergedQuota = {
          ...(liveQuota || {source: "ledger-window", updatedAt: new Date().toISOString()}),
          tier: normalizeAccountTier(ag, liveQuota?.tier) || activeAcc?.tier || pool.live?.tier || null,
          accountKey: startActiveKey || null,
          email: startEmail || null,
          credHash: startCredHash || null,
          fiveHourTokens,
          fiveHourRequests: fiveHourReqs,
          weeklyTokens,
          weeklyRequests: weeklyReqs,
        };
        if (!fastMode && startActiveKey && startCredHash) {
          // 落盘前再次核对当前活跃凭据未被并发切换，彻底防止账号 A 的在途结果覆盖账号 B 槽位
          const afterLive = inspectLiveAgentCredential(ag, HOME);
          if (afterLive.exists && afterLive.credHash === startCredHash) {
            accountPoolStore.saveQuotaSnapshot(ag, mergedQuota, startActiveKey, {expectedCredHash: startCredHash});
          }
        }
        quotas[ag] = mergedQuota;
      }
      return {quotas, pools: accountPoolStore.listAll(), fast: fastMode};
    }
    case "agyRouter/getConfig": {
      if (isHiddenRouterEnabled()) {
        await agyHiddenRouter.ensureStarted().catch(() => null);
      }
      return {
        config: agyHiddenRouter.getConfig(),
        recentRoutes: agyHiddenRouter.routeLedger.slice(0, 30),
      };
    }
    case "agyRouter/updateConfig": {
      const updated = agyHiddenRouter.updateConfig(params || {});
      if (updated.enabled) {
        await agyHiddenRouter.ensureStarted().catch(() => null);
      } else {
        await agyHiddenRouter.stop().catch(() => {});
      }
      stopDriver("antigravity");
      return {
        config: agyHiddenRouter.getConfig(),
        recentRoutes: agyHiddenRouter.routeLedger.slice(0, 30),
      };
    }
    case "latex/status":
      return await devTools.latexStatus();
    case "latex/compile":
      return await devTools.compileLatex(params);

    case "sessions/setProvider": {
      const record = await loadStoredSession(params.agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${params.agentId}:${record.id}`;
      if (activeTurns.has(key)) throw new Error("请先结束当前任务再切换服务商");
      const nextProvider = params.providerId || null;
      const changed = (record.providerId || null) !== nextProvider;
      const next = {...record, providerId: nextProvider, model: params.model === undefined ? record.model : params.model};
      if (nextProvider && (typeof next.model !== "string" || !next.model.trim())) throw new Error("请填写目标服务商的模型 ID");
      if (changed) {
        next.availableModels = [];
        next.configOptions = [];
        next.defaultModel = null;
        next.effort = null;
      }
      next._pendingModelSync = Boolean(next.model);
      await saveSession(next);
      stopSessionDriver(key);
      if (changed) sessionApiKeys.delete(key);
      return {ok: true, effort: next.effort || null};
    }

    case "pty/open":
      return devTools.openPty(params, prepareNativeCli);
    case "pty/write":
      return devTools.writePty(params);
    case "pty/close":
      return devTools.closePty(params);
    case "pty/resize":
      return devTools.resizePty(params);
    case "pty/attach":
      return devTools.attachPty(params);
    case "pty/list":
      return devTools.listPtys();

    case "git/sshKey":
      return await devTools.ensureSshKey();
    case "git/clone":
      return await devTools.cloneRepo(params);

    case "ports/list":
      return await devTools.listListeningPorts(gatewayConfig.port > 0 ? [gatewayConfig.port] : []);
    case "debug/metrics":
      return await debugHub.getMetrics();
    case "debug/processes":
      return await debugHub.listProcesses(params || {});
    case "debug/ports":
      return await debugHub.listPorts();
    case "debug/logs":
      return await debugHub.readLogs(params || {});
    case "debug/network":
      return await debugHub.networkProbe(params || {});
    case "debug/system":
      return await debugHub.systemInfo();

    case "profiles/clone":
      return await profileMgr.cloneAgentProfile({...params, baseHome: HOME});
    case "profiles/delete":
      return await profileMgr.deleteAgentProfile(params || {});
    case "profiles/readFile":
      return await profileMgr.readProfileConfigFile(params.baseEngineId, params.profileId, params.relFile || params.relPath, {baseHome: HOME});
    case "profiles/writeFile":
      return await profileMgr.writeProfileConfigFile(params.baseEngineId, params.profileId, params.relFile || params.relPath, params.content, {baseHome: HOME});
    case "profiles/copySession":
      return await profileMgr.copySessionAcrossProfiles({...params, includeImages: params.includeImages !== false, baseHome: HOME});
    case "profiles/syncExtensions": {
      const paths = profileMgr.resolveProfilePaths(params.profileId, {baseHome: HOME});
      return await extSync.syncProfileExtensions({
        baseEngineId: params.baseEngineId,
        profilePaths: paths,
        registry: params.registry || params.extensions || {},
        secrets: params.secrets || {},
      });
    }
    case "linux/detectDistro":
      return await distroOps.detectDistro(params?.rootDir || params?.rootPrefix || "/");
    case "linux/applyMirrors": {
      const targetRoot = params?.rootDir || params?.rootPrefix || "/";
      const distro = await distroOps.detectDistro(targetRoot);
      const files = distroOps.buildMirrorFiles(distro, params?.preset || "tuna", params?.customUrl || "");
      for (const f of files) {
        const absFile = targetRoot === "/" ? f.file : path.join(targetRoot, f.file.replace(/^\/+/, ""));
        await fs.mkdir(path.dirname(absFile), {recursive: true});
        await fs.writeFile(absFile, f.content, "utf8");
      }
      return {ok: true, distro, written: files.map(f => f.file)};
    }
    case "linux/buildMirrorFiles": {
      const files = distroOps.buildMirrorFiles(
        {
          id: params?.distroId || "ubuntu",
          versionId: params?.version || "",
          codename: params?.codename || "",
          isMusl: Boolean(params?.isMusl),
        },
        params?.preset || "tuna",
        params?.customUrl || "",
      );
      return {ok: true, files};
    }
    case "linux/extractArchive":
      return await ociPull.extractRootfsArchiveInStage({
        archivePath: params?.archivePath,
        destDir: params?.destDir,
      });
    case "linux/pkgExec": {
      const distro = await distroOps.detectDistro("/");
      const cmd = distroOps.buildPackageCommand(params?.pkgManager || params?.pm || distro.pkgManager, params?.action, params?.packages || []);
      const {stdout, stderr} = await execFileAsync(cmd[0], cmd.slice(1), {
        timeout: Math.min(300_000, Number(params?.timeoutMs || 180_000)),
        maxBuffer: 8 * 1024 * 1024,
        env: {...process.env, DEBIAN_FRONTEND: "noninteractive"},
      });
      return {ok: true, pkgManager: distro.pkgManager, stdout, stderr};
    }
    case "linux/services": {
      if (!globalThis.__solbraidSvcSupervisor) globalThis.__solbraidSvcSupervisor = distroOps.createServiceSupervisor();
      const sup = globalThis.__solbraidSvcSupervisor;
      const act = String(params?.action || "list");
      if (act === "start") return await sup.startService(params.service, process.env);
      if (act === "stop") return await sup.stopService(params.id);
      if (act === "log" || act === "logs") {
        const text = await sup.readServiceLog(params.id);
        return {ok: true, log: text, logs: text};
      }
      return {ok: true, services: sup.listServices()};
    }
    case "linux/resolveLxcUrl":
      return {ok: true, url: await ociPull.resolveLxcRootfsUrl(params?.url || params?.indexUrl)};
    case "linux/listDistroVersions":
      return await ociPull.listLxcDistroVersions(params || {});
    case "linux/pullOci":
      return await ociPull.pullOciImageToRootfs({
        imageRef: params.imageRef || params.ref,
        destDir: params.destDir || params.targetDir,
        arch: params.arch || "arm64",
        tempDir: params.tempDir || path.join(HOME, ".galiais", "tmp", `oci-${Date.now()}`),
      });
    case "tcp/open":
      return await devTools.openTcp(params);
    case "tcp/write":
      return devTools.writeTcp(params);
    case "tcp/end":
      return devTools.endTcp(params);
    case "tcp/close":
      return devTools.closeTcp(params);

    case "extensions/sync":
      return await extSync.syncExtensions(params);
    case "extensions/getBuiltinMcpMode":
      return {mode: await extSync.readBuiltinMcpMode()};
    case "extensions/setBuiltinMcpMode":
      return await extSync.setBuiltinMcpMode(params?.mode);
    case "hostControl/call": {
      if (!pluginControlServer?.dispatch) throw new Error("宿主控制总线未初始化");
      const action = String(params?.action || "").trim();
      if (!action) throw new Error("缺少控制动作名 action");
      const callerEngine = String(params?.engine || "").trim().toLowerCase();
      if (callerEngine === "codex" && LOCAL_ONLY_ACTIONS.has(action)) {
        const snap = await remoteEndpointStore.list({includeSecrets: false}).catch(() => null);
        const activeId = snap?.verified ? String(snap.activeByEngine?.codex || "").trim() : "";
        const ep = activeId ? (snap.endpoints || []).find(e => e.id === activeId) : null;
        if (ep && ep.localOnlyGuard !== false) {
          throw new Error(`远端 Codex 会话已启用 localOnly 隔离，禁止调用仅限本机动作：${action}`);
        }
      }
      const actionParams = params?.params && typeof params.params === "object" ? {...params.params} : {};
      const sessionId = typeof params?.sessionId === "string" ? params.sessionId.trim() : "";
      if (sessionId && action.startsWith("browser") && !actionParams.sessionId) actionParams.sessionId = sessionId;
      let data = await pluginControlServer.dispatch(action, actionParams);
      if (data && typeof data === "object" && typeof data._mcpImageBase64 === "string" && data._mcpImageBase64.length > 0) {
        const saved = saveScreenshotArtifact(data._mcpImageBase64, {
          mimeType: data._mcpMimeType || "image/jpeg",
          prefix: action === "pcScreenshot" ? "pc" : action === "browserScreenshot" ? "browser" : "mobile",
          home: HOME,
        });
        const {_mcpImageBase64, _mcpMimeType, ...rest} = data;
        data = saved ? {...rest, imagePath: saved.imagePath, imageBytes: saved.bytes, imageMimeType: saved.mimeType} : rest;
      }
      return {ok: true, data};
    }
    case "extensions/probeMcp":
      return await extSync.probeMcpServer(params);
    case "extensions/listSkills":
      return await extSync.listDiscoveredSkills(params);
    case "extensions/saveSkill":
      return await extSync.saveLocalSkill(params);
    case "extensions/deleteSkill":
      return await extSync.deleteLocalSkill(params);
    case "extensions/importSkillGitHub":
      return await extSync.importSkillFromGitHub({
        ...params,
        env: baseEnv(null, null),
        githubMirrorPrefix: networkConfig.githubMirrorPrefix,
      });
    case "extensions/importPluginGitHub":
      return await extSync.importPluginFromGitHub({
        ...params,
        env: baseEnv(null, null),
        githubMirrorPrefix: networkConfig.githubMirrorPrefix,
      });
    case "extensions/testHook":
      return await extSync.testHookCommand(params);
    case "extensions/listSkillFiles":
      return await extSync.listSkillCompanionFiles(params);
    case "extensions/installBuiltinPlugin":
      return await extSync.installBuiltinPluginFiles(params);
    case "extensions/uninstallPlugin":
      return await extSync.uninstallPluginFiles(params);

    case "extensions/marketInstallSkill":
      return await extSync.importMarketSkill({
        ...params,
        env: baseEnv(null, null),
        githubMirrorPrefix: networkConfig.githubMirrorPrefix,
      });
    case "extensions/marketSearchSkills":
      return await extMarket.searchSkills({...params, env: baseEnv(null, null)});
    case "extensions/marketSearchMcp":
      return await extMarket.searchMcp({...params, env: baseEnv(null, null)});
    case "extensions/marketSearchPlugins":
      return await extMarket.searchAgentPlugins({
        ...params,
        env: baseEnv(null, null),
        claudeBinary: (await resolveCliInstallation("claude")).binary || "",
      });
    case "extensions/agentPluginsList":
      return {
        ok: true,
        items: await extMarket.listAgentPlugins({
          ...params,
          env: baseEnv(null, null),
          claudeBinary: (await resolveCliInstallation("claude")).binary || "",
        }),
      };
    case "extensions/agentPluginsInstall":
      return await extMarket.installAgentPlugin({
        ...params,
        env: baseEnv(null, null),
        claudeBinary: (await resolveCliInstallation("claude")).binary || "",
      });
    case "extensions/agentPluginsUninstall":
      return await extMarket.uninstallAgentPlugin({
        ...params,
        env: baseEnv(null, null),
        claudeBinary: (await resolveCliInstallation("claude")).binary || "",
      });
    case "extensions/agentPermissionsGet":
      return {ok: true, state: await extMarket.getAgentPermissions({...params, env: baseEnv(null, null)})};
    case "extensions/agentPermissionsSet":
      return {ok: true, state: await extMarket.setAgentPermissions({...params, env: baseEnv(null, null)})};
    case "extensions/agentPermissionsReset":
      return {ok: true, state: await extMarket.resetAgentPermissions({...params, env: baseEnv(null, null)})};

    case "worktree/probe":
      return await worktreeMgr.probeWorkspaceGit(params);
    case "worktree/prepare":
      return await worktreeMgr.prepareWorktree(params);
    case "workspace/diff":
      return await worktreeMgr.diffWorkspace(params);
    case "worktree/diff":
      return await worktreeMgr.diffWorktree(params);
    case "worktree/merge":
      return await worktreeMgr.mergeWorktree(params);
    case "worktree/discard":
      return await worktreeMgr.discardWorktree(params);
    case "tickets/save":
      return await worktreeMgr.saveTicketRecord(params.ticket || params);
    case "tickets/list":
      return {tickets: await worktreeMgr.listTicketRecords()};
    case "tickets/delete":
      return await worktreeMgr.deleteTicketRecord(params.ticketId);

    case "env/validateShell":
      return await envSsh.validateShellSnippet(params);
    case "env/sync": {
      const res = await envSsh.syncEnvironment(params);
      userGlobalEnv = await envSsh.loadEffectiveUserEnv();
      userGlobalEnvError = null;
      await extSync.refreshCodexEnvironment();
      return res;
    }
    case "env/effective":
      return {env: await envSsh.loadEffectiveUserEnv(params.cwd, process.env.PATH || "")};
    case "env/snapshot":
      return await envSsh.getRuntimeEnvSnapshot({cwd: params.cwd, extraEnv: baseEnv(null, null)});
    case "env/readDotEnv":
      return await envSsh.readProjectDotEnv(params);
    case "env/writeDotEnv":
      return await envSsh.writeProjectDotEnv(params);

    case "ssh/sync":
      return await envSsh.syncSshHosts(params);
    case "ssh/listKeys":
      return await envSsh.listSshKeys();
    case "ssh/generateKey":
      return await envSsh.generateSshKey(params);
    case "ssh/importKey":
      return await envSsh.importSshKey(params);
    case "ssh/deleteKey":
      return await envSsh.deleteSshKey(params);
    case "ssh/test":
      return await envSsh.testSshHost({...params, env: baseEnv(null, null)});
    case "ssh/deployKey":
      return await envSsh.deploySshKey({...params, env: baseEnv(null, null)});
    case "ssh/exec":
      return await envSsh.execSshCommand({...params, env: baseEnv(null, null)});
    case "ssh/listTunnels":
      return envSsh.listSshTunnels();
    case "ssh/startTunnel":
      return await envSsh.startSshTunnel({...params, env: baseEnv(null, null)});
    case "ssh/stopTunnel":
      return envSsh.stopSshTunnel(params);
    case "ssh/verifyKeyPassphrase":
      return await envSsh.verifySshKeyPassphrase(params);
    case "ssh/knownHosts":
      return await envSsh.listKnownHosts();
    case "ssh/removeKnownHost":
      return await envSsh.removeKnownHost(params);
    case "ssh/sftpList":
      return await envSsh.sftpList({...params, env: baseEnv(null, null)});
    case "ssh/transfers":
      return envSsh.listSftpTransfers();
    case "ssh/startTransfer":
      return envSsh.startSftpTransfer({...params, env: baseEnv(null, null)});
    case "ssh/cancelTransfer":
      return envSsh.cancelSftpTransfer(params);
    case "ssh/sftpRename":
      return await envSsh.sftpRename({...params, env: baseEnv(null, null)});
    case "ssh/sftpChmod":
      return await envSsh.sftpChmod({...params, env: baseEnv(null, null)});
    case "ssh/sftpReadText":
      return await envSsh.sftpReadText({...params, env: baseEnv(null, null)});
    case "ssh/sftpWriteText":
      return await envSsh.sftpWriteText({...params, env: baseEnv(null, null)});
    case "ssh/sftpUpload":
      return await envSsh.sftpUpload({...params, env: baseEnv(null, null)});
    case "ssh/sftpDownload":
      return await envSsh.sftpDownload({...params, env: baseEnv(null, null)});
    case "ssh/sftpMkdir":
      return await envSsh.sftpMkdir({...params, env: baseEnv(null, null)});
    case "ssh/sftpDelete":
      return await envSsh.sftpDelete({...params, env: baseEnv(null, null)});

    case "plugins/list":
      return pluginKernel.snapshot();
    case "plugins/toggle":
      return await pluginKernel.togglePlugin(params.pluginId, params.enabled);
    case "plugins/updateSettings":
      return await pluginKernel.updateSettings(params.pluginId, params.settings);
    case "plugins/updateGrants":
      return await pluginKernel.updateGrants(params.pluginId, params.grantedCapabilities);
    case "plugins/setSafeMode":
      return await pluginKernel.setSafeMode(params.enabled);
    case "plugins/rollback":
      return await pluginKernel.rollbackLastKnownGood();
    case "plugins/reload":
      return await pluginKernel.boot();
    case "plugins/runCommand":
      return await pluginKernel.runCommand(params);
    case "plugins/renderPanel":
      return await pluginKernel.renderPanel(params);
    case "plugins/createLocal":
      return await pluginKernel.createLocalPlugin(params);
    case "plugins/removeLocal":
      return await pluginKernel.removeLocalPlugin(params.pluginId);
    case "plugins/installBundle":
      return await pluginKernel.installPluginBundle(params);
    case "plugins/exportBundle":
      return await pluginKernel.exportPluginBundle(params.pluginId);
    case "plugins/reloadPlugin":
      return await pluginKernel.reloadPlugin(params.pluginId);
    case "plugins/readSource":
      return await pluginKernel.readPluginSource(params.pluginId);
    case "plugins/validate":
      return await pluginKernel.validatePluginCandidate(params || {});
    case "plugins/applySource":
      return await pluginKernel.applyPluginSourceUpdate(params || {});
    case "plugins/snapshots":
      return {snapshots: await pluginKernel.listSourceSnapshots(params.pluginId)};
    case "plugins/rollbackSnapshot":
      return await pluginKernel.rollbackSourceSnapshot(params.pluginId, params.snapshotId || null);
    case "plugins/restoreBuiltin":
      return await pluginKernel.restoreBuiltinPlugin(params.pluginId);
    case "plugins/test":
      return await pluginKernel.testPlugin(params || {});
    case "plugins/renderSurface":
      return await pluginKernel.renderSurface(params || {});
    case "plugins/renderSlot":
      return await pluginKernel.renderSlot(params || {});
    case "plugins/testSdui":
      return await pluginKernel.testPluginSdui(params || {});
    case "plugins/installDeps":
      return await pluginKernel.installPluginDependencies(params || {});
    case "plugins/studioOverride":
      return await pluginKernel.manageStudioOverride(params || {});
    case "plugins/testDriver":
      return await pluginKernel.testPluginDriverOrTranslator(params || {});
    case "plugins/invokeDriver":
      return await pluginKernel.invokePluginDriver({
        ...(params || {}),
        onEvent: ev => notify("plugins/driverEvent", {driverId: params?.driverId || "", sessionId: params?.sessionId || "", event: ev}),
      });
    case "plugins/driverModels":
      return {models: await pluginKernel.listPluginDriverModels(params.driverId)};

    case "selfBuild/getConfig":
      return await pluginKernel.getSelfBuildConfig();
    case "selfBuild/saveConfig":
      return await pluginKernel.saveSelfBuildConfig(params || {});
    case "selfBuild/status":
      return await pluginKernel.manageSelfBuild({...(params || {}), action: "status", source: "ui",
        onHostStatus: () => askClient("selfBuild/hostStatus", {}),
      });
    case "selfBuild/bootstrap":
      return await pluginKernel.manageSelfBuild({...(params || {}), action: "bootstrap", source: "ui",
        onHostStatus: () => askClient("selfBuild/hostStatus", {}),
      });
    case "selfBuild/build":
      return await pluginKernel.manageSelfBuild({...(params || {}), action: "build", source: "ui"});
    case "selfBuild/buildAndApply":
      return await pluginKernel.manageSelfBuild({
        ...(params || {}),
        action: "build_and_apply",
        source: "ui",
        confirmInstall: true,
        onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
          apkPath,
          requireConfirmation: opts?.requireConfirmation === true,
          details: String(opts?.details || ""),
          deferUntilIdle: opts?.deferUntilIdle === true,
        }),
      });
    case "selfBuild/apply":
      return await pluginKernel.manageSelfBuild({
        ...(params || {}),
        action: "apply",
        source: "ui",
        onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
          apkPath,
          requireConfirmation: opts?.requireConfirmation === true,
          details: String(opts?.details || ""),
          deferUntilIdle: opts?.deferUntilIdle === true,
        }),
      });
    case "selfBuild/rollback":
      return await pluginKernel.manageSelfBuild({...(params || {}), action: "rollback", source: "ui",
        onHostRollbackApk: () => askClient("selfBuild/hostRollback", {}),
      });
    case "selfBuild/cleanup":
      return await pluginKernel.manageSelfBuild({...(params || {}), action: "cleanup", source: "ui",
        onHostCleanup: () => askClient("selfBuild/hostCleanup", {}),
      });
    case "mobileUse/execute":
      return await askClient("mobileUse/execute", {
        action: String(params?.action || "status"),
        params: params?.params && typeof params.params === "object" ? params.params : {},
      });

    case "files/listCheckpoints": {
      const baseCwd = await resolveSafeHomePath(String(params?.cwd || path.join(HOME, "workspace")), {
        cwd: HOME, allowedRoot: HOME, allowMissing: true,
      });
      const rawPath = String(params?.filePath || "").trim();
      const target = rawPath
        ? await resolveSafeHomePath(rawPath, {cwd: baseCwd, allowedRoot: HOME, allowMissing: true})
        : "";
      const checkpoints = await listFileCheckpoints({
        sessionId: String(params?.sessionId || "default"),
        filePath: target,
      });
      return {checkpoints};
    }

    case "files/revertCheckpoint": {
      const baseCwd = await resolveSafeHomePath(String(params?.cwd || path.join(HOME, "workspace")), {
        cwd: HOME, allowedRoot: HOME, allowMissing: false,
      });
      const rawPath = String(params?.filePath || "").trim();
      if (!rawPath) throw new Error("缺少要回滚的文件路径");
      const target = await resolveSafeHomePath(rawPath, {cwd: baseCwd, allowedRoot: HOME, allowMissing: true});
      const sid = String(params?.sessionId || "default");
      try {
        return await revertFileCheckpoint({
          sessionId: sid,
          checkpointId: String(params?.checkpointId || ""),
          filePath: target,
        });
      } catch (cpErr) {
        // 无独立文件检查点时（例如 Codex/Claude 通过 CLI 直接修改），尝试在 Git 工作区回退该单文件（先备份当前版保证可逆）
        const rel = path.relative(baseCwd, target);
        if (!rel || rel === "." || rel.startsWith("..") || path.isAbsolute(rel)) {
          throw new Error(`未找到「${path.basename(target)}」的修改前快照且文件不在当前项目工作目录内：${cpErr.message}`);
        }
        try {
          await execFileAsync("git", ["rev-parse", "--is-inside-work-tree"], {cwd: baseCwd, timeout: 4000});
          const undoCp = await captureFileCheckpoint(target, {sessionId: sid}).catch(() => null);
          await execFileAsync("git", ["checkout", "--", rel], {cwd: baseCwd, timeout: 8000});
          return {
            reverted: true,
            action: "git_restored",
            filePath: target,
            undoCheckpointId: undoCp?.id || null,
          };
        } catch {
          throw new Error(`未找到「${path.basename(target)}」的修改前快照且当前目录非 Git 跟踪文件：${cpErr.message}`);
        }
      }
    }

    case "computerUse/hosts":
      return await computerUseHub.hosts(params || {}, {origin: "ui"});

    case "computerUse/execute":
      return await computerUseHub.execute(String(params?.action || ""), params?.params || {}, {origin: "ui"});

    case "toolchains/list": {
      const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
      return await toolchainHub.listToolchains(HOME, {hasHostAptBridge: hostCanApt});
    }

    case "toolchains/versions":
      return await toolchainHub.fetchAvailableVersions({home: HOME, id: String(params?.id || ""), refresh: params?.refresh === true});

    case "toolchains/install":
      return await toolchainHub.installToolchain({
        home: HOME, id: String(params?.id || ""), version: String(params?.version || ""),
        setDefault: params?.setDefault !== false, extraTargets: params?.extraTargets || [],
        aptComponents: params?.aptComponents || [],
        onProgress: evt => notify("toolchains/progress", evt),
        onAptExec: req => askClient("toolchains/aptExec", req),
      });

    case "toolchains/use": {
      const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
      return await toolchainHub.useToolchainVersion({home: HOME, id: String(params?.id || ""), version: String(params?.version || ""), hasHostAptBridge: hostCanApt});
    }

    case "toolchains/uninstall": {
      const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
      return await toolchainHub.uninstallToolchain({home: HOME, id: String(params?.id || ""), version: String(params?.version || ""), hasHostAptBridge: hostCanApt});
    }

    case "toolchains/cancel":
      notify("toolchains/cancelApt", {});
      return toolchainHub.cancelActiveOperations();

    case "toolchains/mirrorPreset":
      return await toolchainHub.applyMirrorPreset({home: HOME, preset: String(params?.preset || "cn")});

    case "toolchains/caches":
      return await toolchainHub.getCacheStats(HOME);

    case "toolchains/cleanCaches":
      return await toolchainHub.cleanCaches({home: HOME, ids: Array.isArray(params?.ids) ? params.ids : [], onAptExec: req => askClient("toolchains/aptExec", req)});

    case "deps/scan":
      return await projectDeps.scanProjectDeps({home: HOME, cwd: params?.cwd});

    case "deps/run":
      return await projectDeps.runProjectDepAction({
        home: HOME, cwd: params?.cwd, ecosystem: params?.ecosystem,
        action: params?.action || "install", packages: params?.packages || [], dev: params?.dev === true,
        onProgress: evt => notify("toolchains/progress", evt),
      });

    case "deps/apt":
      return await projectDeps.runAptAction({
        home: HOME, action: params?.action || "list", query: params?.query || "", packages: params?.packages || [],
        onProgress: evt => notify("toolchains/progress", evt),
        onAptExec: req => askClient("toolchains/aptExec", req),
      });

    case "compile/run":
      return await projectDeps.runCompile({
        home: HOME, cwd: params?.cwd, ecosystem: params?.ecosystem, command: params?.command,
        args: params?.args, targetOs: params?.targetOs, targetArch: params?.targetArch,
        outputPath: params?.outputPath, file: params?.file,
        onProgress: evt => notify("toolchains/progress", evt),
      });

    case "remote/list":
      return await remoteEndpointStore.list({includeSecrets: false});

    case "remote/discover":
      return await discoverDesktopTargets({home: HOME});

    case "remote/parseQr":
      return parseRemoteQrPayload(String(params?.raw || ""));

    case "remote/upsert":
      return await remoteEndpointStore.upsert(params || {});

    case "remote/remove":
      return await remoteEndpointStore.remove(String(params?.id || ""));

    case "remote/setActive":
      return await remoteEndpointStore.setActive(String(params?.engine || ""), String(params?.endpointId || "").trim() || null);

    case "remote/test": {
      const ep = params?.endpoint && typeof params.endpoint === "object"
        ? params.endpoint
        : await remoteEndpointStore.get(String(params?.id || ""));
      if (!ep) throw new Error("找不到要探测的远端端点");
      return await testRemoteEndpoint(ep);
    }

    case "remote/probeAntigravitySsh": {
      const ep = params?.endpoint && typeof params.endpoint === "object"
        ? params.endpoint
        : await remoteEndpointStore.get(String(params?.id || ""));
      if (!ep) throw new Error("找不到 Antigravity SSH 远端端点");
      return await probeAntigravityRemoteSsh(ep);
    }

    case "remote/controlStart": {
      const eng = String(params?.engine || "antigravity");
      const bin = eng === "antigravity" ? antigravityInstallation.binary : (params?.binary || "claude");
      return await nativeRemoteControlDaemons.start({
        engine: eng,
        binary: bin,
        cwd: params?.cwd || path.join(HOME, "workspace"),
        env: baseEnv(manifests.get(eng) || null, null, networkConfig, userGlobalEnv),
        extraArgs: Array.isArray(params?.extraArgs) ? params.extraArgs : [],
      });
    }

    case "remote/controlStop":
      return nativeRemoteControlDaemons.stop(String(params?.engine || "antigravity"));

    case "remote/controlStatus":
      return nativeRemoteControlDaemons.status(params?.engine ? String(params.engine) : null);

    case "history/search": {
      const result = await searchAllEnginesHistory({
        query: String(params?.query || ""),
        engines: Array.isArray(params?.engines) ? params.engines : ["antigravity", "claude", "codex"],
        limit: Number(params?.limit) || 30,
        home: HOME,
      });
      if (Array.isArray(result?.results) && result.results.some(r => r?.engine === "antigravity")) {
        const agyStored = await listStoredSessions("antigravity").catch(() => []);
        const byRemote = new Map();
        const byLocal = new Map();
        for (const s of agyStored) {
          if (s?.id) byLocal.set(s.id, s);
          if (s?.remoteSessionId) byRemote.set(s.remoteSessionId, s);
        }
        result.results = result.results.map(r => {
          if (r?.engine !== "antigravity") return r;
          const matched = byLocal.get(r.sessionId) || byRemote.get(r.sessionId);
          if (!matched) return {...r, remoteSessionId: r.sessionId, localMatched: false};
          return {
            ...r,
            sessionId: matched.id,
            remoteSessionId: matched.remoteSessionId || r.sessionId,
            title: matched.title && matched.title !== "新会话" ? matched.title : r.title,
            cwd: matched.cwd || r.cwd,
            localMatched: true,
          };
        });
      }
      return result;
    }

    case "agy/compactDb": {
      const args = ["conversations", "compact"];
      if (params?.dryRun === true) args.push("--dry-run");
      else args.push("--yes");
      if (params?.deleteBackups === true) args.push("--delete-backups");
      if (params?.undo === true) args.push("--undo");
      if (Array.isArray(params?.ids)) {
        for (const cid of params.ids.slice(0, 32)) {
          const s = String(cid || "").trim();
          if (/^[a-zA-Z0-9._-]{1,128}$/.test(s)) args.push(s);
        }
      }
      const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
      const env = baseEnv(manifests.get(targetAgent) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
      const {stdout, stderr} = await execFileAsync(antigravityInstallation.binary, args, {timeout: 60_000, maxBuffer: 2 * 1024 * 1024, env});
      return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()};
    }

    case "agy/conversationsClean": {
      const args = ["conversations", "clean"];
      if (params?.dryRun === true) args.push("--dry-run");
      else args.push("--yes");
      const olderThan = String(params?.olderThan || "").trim();
      if (olderThan && /^\d+[dhwm]$/i.test(olderThan)) args.push("--older-than", olderThan);
      const keepRecent = Number(params?.keepRecent);
      if (Number.isInteger(keepRecent) && keepRecent > 0) args.push("--keep-recent", String(keepRecent));
      const minSize = String(params?.minSize || "").trim();
      if (minSize && /^\d+(?:KB|MB|GB|B)$/i.test(minSize)) args.push("--min-size", minSize);
      if (Array.isArray(params?.ids)) {
        for (const cid of params.ids.slice(0, 32)) {
          const s = String(cid || "").trim();
          if (/^[a-zA-Z0-9._-]{1,128}$/.test(s)) args.push(s);
        }
      }
      const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
      const env = baseEnv(manifests.get(targetAgent) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
      const {stdout, stderr} = await execFileAsync(antigravityInstallation.binary, args, {timeout: 60_000, maxBuffer: 2 * 1024 * 1024, env});
      return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()};
    }

    case "subagents/list": {
      const targetAgent = String(params?.agentId || "").trim();
      if (!targetAgent) throw new Error("缺少 Agent 标识，无法枚举子代理");
      const record = params?.sessionId
        ? await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null)
        : null;
      const remoteSessionId = String(params?.remoteSessionId || record?.remoteSessionId || "").trim();
      if (!remoteSessionId) return {subagents: []};
      const baseEngine = manifests.get(targetAgent)?.baseEngineId || targetAgent;
      const limit = Number(params?.limit) || 60;
      if (baseEngine === "opencode2") {
        const databaseFile = openCodeDatabaseForAgent(targetAgent);
        if (!databaseFile) return {subagents: []};
        return {
          subagents: await listOpenCodeSubagents({databaseFile, parentSessionId: remoteSessionId, limit}),
        };
      }
      if (baseEngine === "omp") {
        return {
          subagents: await listOmpSubagents({
            agentDir: ompAgentDirectoryForAgent(targetAgent),
            parentSessionId: remoteSessionId,
            limit,
          }),
        };
      }
      return {subagents: []};
    }

    case "subagents/messages": {
      const targetAgent = String(params?.agentId || "").trim();
      if (!targetAgent) throw new Error("缺少 Agent 标识，无法读取子代理轨迹");
      const record = params?.sessionId
        ? await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null)
        : null;
      const remoteSessionId = String(params?.remoteSessionId || record?.remoteSessionId || "").trim();
      if (!remoteSessionId) return {subagentId: null, title: null, role: null, messages: []};
      const baseEngine = manifests.get(targetAgent)?.baseEngineId || targetAgent;
      const hints = {
        subagentId: params?.subagentId,
        role: params?.role,
        prompt: params?.prompt,
        title: params?.title,
      };
      const limit = Number(params?.limit) || 240;
      if (baseEngine === "opencode2") {
        const databaseFile = openCodeDatabaseForAgent(targetAgent);
        if (!databaseFile) return {subagentId: null, title: null, role: null, messages: []};
        let descriptor = null;
        const rawSessionId = String(hints.subagentId || "").trim();
        const hasOpenCodeSessionId = /^ses_[A-Za-z0-9]+$/.test(rawSessionId);
        if (!hasOpenCodeSessionId && (hints.role || hints.prompt || hints.title)) {
          const listed = await listOpenCodeSubagents({databaseFile, parentSessionId: remoteSessionId, limit: 100});
          descriptor = resolveNativeSubagentDescriptor(listed, hints);
        }
        const targetId = String((hasOpenCodeSessionId ? rawSessionId : descriptor?.id) || "").trim();
        if (!targetId) return {subagentId: null, title: null, role: null, messages: []};
        const res = await readOpenCodeSubagentTranscript({databaseFile, sessionId: targetId, limit});
        return {subagentId: res.sessionId, title: res.title || descriptor?.title || null, role: res.role || null, messages: res.messages};
      }
      if (baseEngine === "omp") {
        const agentDir = ompAgentDirectoryForAgent(targetAgent);
        let descriptor = null;
        if (!hints.subagentId && (hints.role || hints.prompt || hints.title)) {
          const listed = await listOmpSubagents({agentDir, parentSessionId: remoteSessionId, limit: 100});
          descriptor = resolveNativeSubagentDescriptor(listed, hints);
        }
        const targetId = String(hints.subagentId || descriptor?.id || "").trim();
        if (!targetId) return {subagentId: null, title: null, role: null, messages: []};
        const res = await readOmpSubagentTranscript({
          agentDir,
          parentSessionId: remoteSessionId,
          subagentId: targetId,
          limit,
        });
        return {subagentId: res.sessionId, title: res.title || descriptor?.title || null, role: res.role || null, messages: res.messages};
      }
      return {subagentId: null, title: null, role: null, messages: []};
    }

    case "agy/subagents": {
      const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
      const parentIds = [];
      const pushPid = (v) => {
        const s = String(v || "").trim();
        if (s && !parentIds.includes(s)) parentIds.push(s);
      };
      pushPid(params?.remoteSessionId);
      if (params?.sessionId) {
        const rec = await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null);
        pushPid(rec?.remoteSessionId);
        if (Array.isArray(rec?.previousRemoteSessionIds)) {
          for (const prev of rec.previousRemoteSessionIds) pushPid(prev);
        }
        pushPid(params.sessionId);
      }
      const subagents = await listAntigravitySubagents({
        home: homeForAgent(targetAgent),
        parentIds,
        limit: Number(params?.limit) || 60,
      });
      return {subagents};
    }

    case "agy/subagentMessages": {
      const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
      const rawHintId = String(params?.subagentId || "").trim();
      const roleHint = String(params?.role || "").trim();
      const promptHint = String(params?.prompt || "").trim();
      if (rawHintId && !/^[a-zA-Z0-9._-]{4,128}$/.test(rawHintId)) throw new Error("子代理会话标识无效");
      if (!rawHintId && !roleHint && !promptHint) throw new Error("缺少子代理会话标识或匹配线索");
      const home = homeForAgent(targetAgent);
      const parentIds = [];
      const pushPid = (v) => {
        const s = String(v || "").trim();
        if (s && !parentIds.includes(s)) parentIds.push(s);
      };
      pushPid(params?.remoteSessionId);
      if (params?.sessionId) {
        const rec = await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null);
        pushPid(rec?.remoteSessionId);
        if (Array.isArray(rec?.previousRemoteSessionIds)) {
          for (const prev of rec.previousRemoteSessionIds) pushPid(prev);
        }
        pushPid(params.sessionId);
      }
      const resolved = await resolveAntigravitySubagentByHint({
        home,
        parentIds,
        hintId: rawHintId,
        role: roleHint,
        prompt: promptHint,
      });
      const resolvedId = resolved?.id || rawHintId;
      const res = resolvedId
        ? await readAntigravityNativeTranscript(home, resolvedId, {
            includeTools: true,
            includeThoughts: params?.includeThoughts !== false,
            limit: Number(params?.limit) || 200,
          })
        : null;
      return {
        subagentId: res?.sessionId || resolvedId || null,
        title: resolved?.role || resolved?.title || res?.title || roleHint || null,
        role: resolved?.role || roleHint || null,
        messages: Array.isArray(res?.messages) ? res.messages : [],
      };
    }

    case "agy/grantsList": {
      const rawAgent = params?.agentId == null ? "" : String(params.agentId).trim();
      if (rawAgent && !isAgyEngine(rawAgent)) {
        throw new Error(`不支持非 Antigravity Agent 的权限查询：${rawAgent}`);
      }
      const targetAgent = rawAgent || "antigravity";
      const cfgPath = path.join(geminiDirForAgent(targetAgent), "config", "config.json");
      return await listAgyGrants(cfgPath);
    }

    case "agy/grantsRevoke": {
      const rawAgent = params?.agentId == null ? "" : String(params.agentId).trim();
      if (rawAgent && !isAgyEngine(rawAgent)) {
        throw new Error(`不支持非 Antigravity Agent 的权限撤销：${rawAgent}`);
      }
      const targetAgent = rawAgent || "antigravity";
      const cfgPath = path.join(geminiDirForAgent(targetAgent), "config", "config.json");
      return await revokeAgyGrant(cfgPath, params || {});
    }

    case "guardian/reviewAction":
      return await reviewToolAction(
        String(params?.action || ""),
        params?.params && typeof params.params === "object" ? params.params : {},
        {allowLlm: params?.allowLlm === true},
      );

    default: {
      if (method.startsWith("plugin.")) {
        const hit = await pluginKernel.invokeRpc(method, params);
        if (hit.handled) return hit.result;
      }
      throw new Error(`Agent Hub 未知方法：${method}`);
    }
  }
}

// Antigravity 实时配额缓存（按 accountKey + credHash + 代次严格隔离，切换账号/登出立即失效，绝不跨账号串额度）
const agyQuotaCache = {
  generation: 0,
  fetchedAt: 0,
  accountKey: "",
  credHash: "",
  quota: null,
  inFlight: null,
  inFlightGen: 0,
  inFlightKey: "",
  inFlightCredHash: "",
};
function getOfficialAccountIdentity(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  if (!["antigravity", "claude", "codex"].includes(id)) return null;
  try {
    const pool = accountPoolStore.reconcileAgent(id);
    return {
      activeKey: pool?.activeKey || null,
      email: pool?.live?.email || null,
      rtHash: pool?.live?.rtHash || null,
      credHash: pool?.live?.credHash || null,
      tier: pool?.live?.tier || null,
      exists: Boolean(pool?.live?.exists),
    };
  } catch {
    return null;
  }
}

function resolveDefaultAgyModelFromRaw(rawModels) {
  const nativeRaw = Array.isArray(rawModels) ? rawModels.filter(m => m && (m.modelId || m.id) && m.hiddenOfficial !== true) : [];
  if (!nativeRaw.length) return null;
  const preferredEntry = nativeRaw.find(m => !/orchestrator/i.test(String(m.modelId || m.id || ""))) || nativeRaw[0];
  const firstId = String(preferredEntry.modelId || preferredEntry.id || "").trim();
  const split = splitAgyModelEffort(firstId);
  const merged = mergeHiddenModelsIntoRawList(nativeRaw);
  const grouped = groupAgyModelsList(merged);
  const firstGroup = grouped.find(g => g.id === split.baseId) || grouped[0] || null;
  const defaultModel = split.baseId || firstGroup?.id || firstId;
  const defaultEffort = split.effort
    || (firstGroup?.efforts?.includes("high") ? "high" : firstGroup?.efforts?.[0] || null);
  return {
    defaultModel,
    defaultEffort,
    groupedModels: grouped,
    nativeModelIds: [...new Set(nativeRaw.map(m => splitAgyModelEffort(m.modelId || m.id).baseId).filter(Boolean))],
  };
}

export function reconcileSessionModelForActiveAccount(record, {identity, catalog = null, forceAdoptDefault = false} = {}) {
  if (!record || record.providerId) return null;
  const sameKey = Boolean(
    identity?.activeKey && record.accountKey &&
    String(identity.activeKey).toLowerCase() === String(record.accountKey).toLowerCase(),
  );
  const sameRt = Boolean(
    identity?.rtHash && record.accountRtHash &&
    identity.rtHash === record.accountRtHash,
  );
  const accountChanged = Boolean(
    forceAdoptDefault ||
    record.accountSyncRequired === true ||
    (identity?.activeKey && record.accountKey && !sameKey) ||
    (!sameKey && identity?.rtHash && record.accountRtHash && !sameRt) ||
    (!sameKey && !sameRt && !identity?.activeKey && !identity?.rtHash &&
      identity?.credHash && record.accountCredHash && record.accountCredHash !== identity.credHash),
  );
  if (identity?.activeKey) record.accountKey = identity.activeKey;
  else if (forceAdoptDefault) record.accountKey = null;
  if (identity?.rtHash) record.accountRtHash = identity.rtHash;
  else if (forceAdoptDefault) record.accountRtHash = null;
  if (identity?.credHash) record.accountCredHash = identity.credHash;
  else if (forceAdoptDefault) record.accountCredHash = null;
  if (!accountChanged) return null;

  const previousModel = record.model || null;
  if (catalog?.defaultModel) {
    record.availableModels = Array.isArray(catalog.groupedModels) ? catalog.groupedModels : (record.availableModels || []);
    record.defaultModel = catalog.defaultModel;
    record.model = catalog.defaultModel;
    record.effort = catalog.defaultEffort || null;
    if (Array.isArray(record.configOptions) && record.configOptions.length) {
      record.configOptions = updateConfigOptionValues(record.configOptions, {
        model: record.model,
        ...(record.effort ? {thought_level: record.effort} : {}),
      });
    }
    record.lastContextWindow = inferModelContextWindow(record.model, false) || record.lastContextWindow;
    record._pendingModelSync = true;
    delete record.accountSyncRequired;
    return {
      sessionId: record.id,
      agentId: record.agentId,
      previousModel,
      model: record.model,
      defaultModel: record.defaultModel,
      effort: record.effort,
      contextWindow: record.lastContextWindow || null,
      synced: true,
    };
  }
  record.availableModels = [];
  record.accountSyncRequired = true;
  return {
    sessionId: record.id,
    agentId: record.agentId,
    previousModel,
    model: record.model || null,
    defaultModel: null,
    effort: record.effort || null,
    contextWindow: record.lastContextWindow || null,
    pendingSync: true,
  };
}

async function syncOfficialSessionsAfterAccountChange(agentId, {activeKey = null, tier = null, reason = "switch", skipCatalogProbe = false} = {}) {
  const clean = String(agentId || "").trim().toLowerCase();
  const identity = getOfficialAccountIdentity(clean) || {activeKey, credHash: null, tier, exists: false};
  const resolvedKey = activeKey ?? identity.activeKey ?? null;
  const resolvedTier = tier ?? identity.tier ?? null;

  if (clean !== "antigravity") {
    notify("accounts/changed", {
      agentId: clean,
      activeKey: resolvedKey,
      tier: resolvedTier,
      switched: true,
      reason,
      t: Date.now(),
    });
    return {agentId: clean, activeKey: resolvedKey, tier: resolvedTier, updatedSessions: []};
  }

  cachedAgyRawModels = [];
  let catalogChoice = null;
  if (!skipCatalogProbe && identity.exists && antigravityInstallation?.binary) {
    const cat = await queryAgyCatalog().catch(() => null);
    if (cat?.rawModels?.length) {
      catalogChoice = resolveDefaultAgyModelFromRaw(cat.rawModels);
    }
  }

  const updatedSessions = [];
  const candidateIds = new Set();
  for (const [k, rec] of sessions.entries()) {
    if (rec && rec.agentId === "antigravity" && !rec.providerId) candidateIds.add(rec.id);
  }
  const storedSummaries = await listStoredSessions("antigravity").catch(() => []);
  for (const s of storedSummaries) {
    if (s?.id && !s.providerId) candidateIds.add(s.id);
  }

  for (const sid of candidateIds) {
    if (activeTurns.has(`antigravity:${sid}`)) continue;
    const rec = await loadStoredSession("antigravity", sid).catch(() => null);
    if (!rec || rec.providerId) continue;
    const change = reconcileSessionModelForActiveAccount(rec, {
      identity,
      catalog: catalogChoice,
      forceAdoptDefault: true,
    });
    if (change) {
      await saveSession(rec).catch(() => {});
      updatedSessions.push(change);
    }
  }

  const payload = {
    agentId: "antigravity",
    activeKey: resolvedKey,
    tier: resolvedTier,
    switched: true,
    reason,
    defaultModel: catalogChoice?.defaultModel || null,
    defaultEffort: catalogChoice?.defaultEffort || null,
    availableModels: catalogChoice?.groupedModels || [],
    updatedSessions,
    t: Date.now(),
  };
  notify("accounts/changed", payload);
  return payload;
}

function invalidateAgyQuotaCache({clearLsEndpoints = false} = {}) {
  agyQuotaCache.generation += 1;
  agyQuotaCache.fetchedAt = 0;
  agyQuotaCache.accountKey = "";
  agyQuotaCache.credHash = "";
  agyQuotaCache.quota = null;
  agyQuotaCache.inFlight = null;
  agyQuotaCache.inFlightGen = 0;
  agyQuotaCache.inFlightKey = "";
  agyQuotaCache.inFlightCredHash = "";
  cachedAgyRawModels = [];
  if (clearLsEndpoints) {
    try { agyHiddenRouter.clearSavedLsEndpoints(); } catch {}
  }
}
async function fetchCachedAgyLiveQuota({force = false, accountKey = "", credHash = "", email = ""} = {}) {
  let curKey = String(accountKey || "").trim();
  let curCredHash = String(credHash || "").trim();
  let curEmail = String(email || "").trim().toLowerCase();
  if (!curCredHash || !curKey) {
    const pool = accountPoolStore.reconcileAgent("antigravity");
    const active = pool.accounts.find(a => a.key === pool.activeKey) || null;
    curKey = curKey || active?.key || "";
    curCredHash = curCredHash || pool.live?.credHash || "";
    curEmail = curEmail || active?.email || pool.live?.email || "";
  }
  if (!curCredHash) {
    invalidateAgyQuotaCache({clearLsEndpoints: false});
    return null;
  }
  const now = Date.now();
  const sameCachedAccount = agyQuotaCache.accountKey === curKey && agyQuotaCache.credHash === curCredHash;
  if (!force && sameCachedAccount && agyQuotaCache.quota && (now - agyQuotaCache.fetchedAt) < 60_000) {
    return agyQuotaCache.quota;
  }
  if (
    !force &&
    agyQuotaCache.inFlight &&
    agyQuotaCache.inFlightGen === agyQuotaCache.generation &&
    agyQuotaCache.inFlightKey === curKey &&
    agyQuotaCache.inFlightCredHash === curCredHash
  ) {
    return agyQuotaCache.inFlight;
  }
  const reqGen = agyQuotaCache.generation;
  const agyEnv = baseEnv(manifests.get("antigravity") || null, null);
  const p = fetchAntigravityLiveQuotaAsync({
    agyBin: antigravityInstallation.binary,
    env: agyEnv,
    timeoutMs: 20_000,
  }).then(async (q) => {
    // 若查询期间发生了账号切换或凭据变更，丢弃旧账号结果防止污染新账号缓存
    const liveNow = inspectLiveAgentCredential("antigravity", HOME);
    if (reqGen !== agyQuotaCache.generation || !liveNow.exists || liveNow.credHash !== curCredHash) {
      return null;
    }
    let resolvedTier = normalizeAccountTier("antigravity", q?.tier) || null;
    if (!resolvedTier) {
      const tierProbe = await fetchAntigravitySubscriptionTier({
        home: HOME,
        env: agyEnv,
        timeoutMs: 8_000,
      }).catch(() => null);
      const afterProbeLive = inspectLiveAgentCredential("antigravity", HOME);
      if (reqGen !== agyQuotaCache.generation || !afterProbeLive.exists || afterProbeLive.credHash !== curCredHash) {
        return null;
      }
      resolvedTier = tierProbe?.tier || agyHiddenRouter.lastDetectedTier || null;
    }
    if (q && Array.isArray(q.windows) && q.windows.length > 0) {
      const stamped = {
        ...q,
        tier: resolvedTier || q.tier || null,
        accountKey: curKey || null,
        credHash: curCredHash,
        email: curEmail || q.email || null,
      };
      agyQuotaCache.quota = stamped;
      agyQuotaCache.fetchedAt = Date.now();
      agyQuotaCache.accountKey = curKey;
      agyQuotaCache.credHash = curCredHash;
      return stamped;
    }
    return q ? {...q, tier: resolvedTier || q.tier || null} : (resolvedTier ? {source: "agy-tier-probe", updatedAt: new Date().toISOString(), tier: resolvedTier, windows: []} : null);
  }).finally(() => {
    if (agyQuotaCache.inFlight === p) {
      agyQuotaCache.inFlight = null;
      agyQuotaCache.inFlightGen = 0;
      agyQuotaCache.inFlightKey = "";
      agyQuotaCache.inFlightCredHash = "";
    }
  });
  agyQuotaCache.inFlight = p;
  agyQuotaCache.inFlightGen = reqGen;
  agyQuotaCache.inFlightKey = curKey;
  agyQuotaCache.inFlightCredHash = curCredHash;
  return p;
}

// 账本实时推送与低耗能事件驱动监控：
// 1) 优先使用 Linux inotify (fs.watch) 零轮询感知跨进程账本变更；
// 2) 仅在 Android UI 前台附着且亮屏时辅以 15s 兜底校验；杀后台/熄屏离线时彻底暂停轮询与 watcher（0Hz 零唤醒）。
let lastNotifiedLedgerVersion = "";
let usageNotifyTimer = null;
let usagePollTimer = null;
let usageFsWatcher = null;
function scheduleUsageUpdatedNotify(hintVersion = "") {
  if (closing || !clientAttached) return;
  if (hintVersion) lastNotifiedLedgerVersion = hintVersion;
  if (usageNotifyTimer) return;
  usageNotifyTimer = setTimeout(() => {
    usageNotifyTimer = null;
    if (!closing && clientAttached) notify("usage/updated", {t: Date.now(), version: lastNotifiedLedgerVersion});
  }, 180);
  usageNotifyTimer.unref?.();
}
function checkUsageLedgerVersionNow() {
  if (closing || !clientAttached) return;
  void usageLedger.getLedgerFileVersion().then((v) => {
    if (v !== lastNotifiedLedgerVersion) {
      scheduleUsageUpdatedNotify(v);
    }
  }).catch(() => {});
}
function stopUsageWatchers() {
  if (usagePollTimer) { clearInterval(usagePollTimer); usagePollTimer = null; }
  if (usageFsWatcher) { try { usageFsWatcher.close(); } catch {} usageFsWatcher = null; }
}
function syncUsageWatchers() {
  if (closing || !clientAttached || clientScreenOff || !clientAppForeground) {
    stopUsageWatchers();
    return;
  }
  if (!usageFsWatcher) {
    try {
      const ledgerDir = usageLedger.USAGE_DIR;
      mkdirSync(ledgerDir, {recursive: true, mode: 0o700});
      usageFsWatcher = watchFileSync(ledgerDir, {persistent: false}, () => {
        checkUsageLedgerVersionNow();
      });
      usageFsWatcher.on?.("error", () => {
        try { usageFsWatcher?.close(); } catch {}
        usageFsWatcher = null;
      });
    } catch {
      usageFsWatcher = null;
    }
  }
  if (!usagePollTimer) {
    usagePollTimer = setInterval(checkUsageLedgerVersionNow, 15_000);
    usagePollTimer.unref?.();
  }
}
usageLedger.subscribeUsageUpdates(() => {
  if (!clientAttached) return;
  void usageLedger.getLedgerFileVersion().then(v => scheduleUsageUpdatedNotify(v)).catch(() => scheduleUsageUpdatedNotify());
});
void usageLedger.getLedgerFileVersion().then(v => { lastNotifiedLedgerVersion = v; }).catch(() => {});
void usageLedger.queryUsageSummary({view: "overview", period: "7d"}).catch(() => {});
syncUsageWatchers();

const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  if (Buffer.byteLength(line) > MAXIMUM_FRAME) { shutdown(); return; }
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  // 接收来自 Android 对反向请求（如权限审批）的响应
  if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
    const waiter = pendingClientReqs.get(msg.id);
    if (!waiter) return;
    if (msg.error) waiter.reject(new Error(msg.error.message || "Client rejected"));
    else waiter.resolve(msg.result);
    return;
  }
  if (typeof msg.method !== "string") return;
  if (msg.method === "galiais/clientState") {
    const prevActive = clientAttached && !clientScreenOff && clientAppForeground;
    if (typeof msg.params?.attached === "boolean") clientAttached = msg.params.attached;
    if (typeof msg.params?.screenOff === "boolean") clientScreenOff = msg.params.screenOff;
    if (typeof msg.params?.appForeground === "boolean") clientAppForeground = msg.params.appForeground;
    syncUsageWatchers();
    const nowActive = clientAttached && !clientScreenOff && clientAppForeground;
    if (!prevActive && nowActive) {
      checkUsageLedgerVersionNow();
    }
    return;
  }
  if (!Object.hasOwn(msg, "id")) return; // notifications like `initialized`
  handleRequest(msg.method, msg.params || {})
    .then(result => output({id: msg.id, result: result ?? {}}))
    .catch(err => output({id: msg.id, error: {code: -32000, message: cleanInstallOutput(err?.message || String(err))}}));
});

function shutdown() {
  if (closing) return;
  closing = true;
  if (usageNotifyTimer) { clearTimeout(usageNotifyTimer); usageNotifyTimer = null; }
  stopUsageWatchers();
  if (driverIdleTimer) { clearInterval(driverIdleTimer); driverIdleTimer = null; }
  void pluginControlServer?.close?.().catch(() => {});
  void pluginKernel.dispose().catch(error => console.error("插件内核清理失败：", error.message));
  cliUpdater.close();
  void devTools.closeAll().catch(error => console.error("终端清理失败：", error.message));
  void envSsh.closeAllTunnels().catch(error => console.error("SSH 隧道清理失败：", error.message));
  void envSsh.closeSftpTransfers().catch(error => console.error("SFTP 清理失败：", error.message));
  void agyHiddenRouter.stop().catch(() => {});
  try { nativeRemoteControlDaemons.stopAll(); } catch {}
  try { computerUseHub.dispose(); } catch {}
  for (const key of [...drivers.keys()]) stopSessionDriver(key);
  for (const id of [...authProcs.keys()]) stopAuth(id);
  if (packageOperation?.child) {
    const child = packageOperation.child;
    signalInstaller(child, "SIGTERM");
    setTimeout(() => { if (child.exitCode === null && child.signalCode === null) signalInstaller(child, "SIGKILL"); }, 2000).unref?.();
  }
  for (const waiter of pendingClientReqs.values()) waiter.reject(new Error("Agent Hub 已停止"));
  hubDelegateServer?.close();
  if (hubDelegateSockPath) fs.rm(hubDelegateSockPath, {force: true}).catch(() => {});
  setTimeout(() => process.exit(0), 3000).unref?.();
}
rl.once("close", shutdown);
for (const sig of ["SIGTERM", "SIGINT"]) process.once(sig, shutdown);
process.stdin.once("error", shutdown);
process.stdout.once("error", shutdown);
