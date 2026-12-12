#!/usr/bin/env node
// Solbraid 原生宿主控制 CLI（零常驻子进程、毫秒级冷启、无 MCP 3m/60s 超时截断）。
// 通过受保护 Unix Socket (~/.galiais/run/plugin-ctl.sock) 直连 agent-hub 统一控制总线。
import fs from "node:fs";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {callHostControl} from "./solbraid-ctl-client.mjs";
import {assertNoSecretInArgv} from "./security-policy.mjs";

const DELEGATE_READ_ACTIONS = new Set(["delegateList", "delegateStatus", "delegateWait"]);
const DELEGATE_READ_SUBS = new Set(["list", "status", "wait"]);

const USAGE = `Solbraid 原生宿主控制 CLI（零常驻进程 · 替代内置 stdio MCP）

用法：
  solbraid health
  solbraid delegate <run|start|wait|status|list|cancel> [选项]
      --agent <codex|claude|antigravity|inherit>  目标/筛选子代理
      --task <text> | --task-file <path> | --stdin  任务内容
      --model <id> --effort <low|medium|high|xhigh|max|ultra> --service-tier <priority|ultrafast|flex>
      --desc <标题> --resume <sessionId> --cwd <目录>
      --job <jobId> --timeout <秒，0=无上限> --mine --raw
  solbraid session <list|read> [<solbraid://session/engine/id>] [选项]
      --agent <antigravity|codex|claude|...>  筛选/指定引擎
      --tail <N> | --offset <N> --limit <N>   消息窗口（默认 tail 24）
      --max-chars <N> --query <关键词> --include-tools --include-thoughts --raw
  solbraid self-build <status|build|apply|build-and-apply|rollback|cleanup> [--variant debug|release] [--apk <path>] [--skip-tests]
  solbraid plugin <list|read|scaffold|validate|apply|reload|test|logs|snapshots|rollback|install-deps|test-sdui|test-driver|studio-override> [--json '{...}'|--json-file <path>|--stdin]
  solbraid mobile <status|screenshot|ui-tree|tap|swipe|type|key|app|clipboard|device|intent|notification|files|host> [--json '{...}']
  solbraid pc <hosts|screenshot|ui-tree|window|mouse|keyboard|shell|process|system|files|clipboard|browser|wake> [--json '{...}']
  solbraid browser <status|open|snapshot|read|click|type|scroll|wait|back|forward|reload|tabs|dialog|screenshot|logs|ask-user|close|clear-data> [--json '{...}']
  solbraid toolchain|deps|compile [--json '{...}']
  solbraid file <read|edit|create|search|revert> [--json '{...}']
  solbraid job <start|wait|status|list> [<action>] [--job <jobId>] [--json '{...}'] [--timeout <秒，0=无上限>]
  solbraid call <action> [--json '{...}' | --json-file <path> | --stdin] [--timeout <秒>] [--raw]
`;

async function readAllStdin() {
  if (process.stdin.isTTY) return "";
  const chunks = [];
  for await (const chunk of process.stdin) chunks.push(chunk);
  return Buffer.concat(chunks).toString("utf8");
}

function parseFlags(argv) {
  const flags = {};
  const positional = [];
  for (let i = 0; i < argv.length; i++) {
    const cur = argv[i];
    if (cur === "--") {
      positional.push(...argv.slice(i + 1));
      break;
    }
    if (!cur.startsWith("--")) {
      positional.push(cur);
      continue;
    }
    const eq = cur.indexOf("=");
    if (eq > 2) {
      flags[cur.slice(2, eq)] = cur.slice(eq + 1);
      continue;
    }
    const key = cur.slice(2);
    const boolKeys = new Set(["stdin", "raw", "skip-tests", "confirm", "dry-run", "restore-builtin", "dev", "refresh", "help", "mine", "include-tools", "include-thoughts"]);
    if (boolKeys.has(key)) {
      flags[key] = true;
      continue;
    }
    if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
      flags[key] = argv[++i];
    } else {
      flags[key] = true;
    }
  }
  return {flags, positional};
}

async function parseJsonPayload(flags, {allowStdin = true} = {}) {
  let raw = "";
  if (typeof flags.json === "string" && flags.json.trim()) {
    raw = flags.json;
  } else if (typeof flags["json-file"] === "string" && flags["json-file"].trim()) {
    raw = fs.readFileSync(flags["json-file"].trim(), "utf8");
  } else if (allowStdin && flags.stdin) {
    raw = await readAllStdin();
  }
  if (!raw.trim()) return {};
  const parsed = JSON.parse(raw);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("JSON 参数必须为对象");
  }
  return parsed;
}

const PLUGIN_SUB_MAP = Object.freeze({
  list: "list",
  read: "read",
  scaffold: "scaffold",
  validate: "validate",
  apply: "apply",
  reload: "reload",
  test: "test",
  logs: "logs",
  snapshots: "snapshots",
  rollback: "rollback",
  "install-deps": "installDeps",
  "test-sdui": "testSdui",
  "test-driver": "testDriver",
  "studio-override": "studioOverride",
});

const MOBILE_SUB_MAP = Object.freeze({
  status: "mobileStatus",
  screenshot: "mobileScreenshot",
  "ui-tree": "mobileUiTree",
  tap: "mobileTap",
  swipe: "mobileSwipe",
  type: "mobileType",
  key: "mobileKey",
  app: "mobileApp",
  clipboard: "mobileClipboard",
  device: "mobileDevice",
  intent: "mobileIntent",
  notification: "mobileNotification",
  files: "mobileFiles",
  host: "mobileHost",
});

const PC_SUB_MAP = Object.freeze({
  hosts: "pcHosts",
  screenshot: "pcScreenshot",
  "ui-tree": "pcUiTree",
  window: "pcWindow",
  mouse: "pcMouse",
  keyboard: "pcKeyboard",
  shell: "pcShell",
  process: "pcProcess",
  system: "pcSystem",
  files: "pcFiles",
  clipboard: "pcClipboard",
  browser: "pcBrowser",
  wake: "pcWake",
});

const FILE_SUB_MAP = Object.freeze({
  read: "fileRead",
  edit: "fileEdit",
  create: "fileCreate",
  search: "fileSearch",
  revert: "fileRevert",
});

const BROWSER_SUB_MAP = Object.freeze({
  status: "browserStatus",
  open: "browserOpen",
  snapshot: "browserSnapshot",
  read: "browserRead",
  click: "browserClick",
  type: "browserType",
  scroll: "browserScroll",
  wait: "browserWait",
  back: "browserBack",
  forward: "browserForward",
  reload: "browserReload",
  tabs: "browserTabs",
  dialog: "browserDialog",
  screenshot: "browserScreenshot",
  logs: "browserLogs",
  "ask-user": "browserAskUser",
  close: "browserClose",
  "clear-data": "browserClearData",
});

function emitOutput(reply, rawMode) {
  if (reply?.ok) {
    if (rawMode && typeof reply.data?.text === "string") {
      process.stdout.write(reply.data.text + (reply.data.text.endsWith("\n") ? "" : "\n"));
    } else if (rawMode && typeof reply.data?.content === "string") {
      process.stdout.write(reply.data.content + (reply.data.content.endsWith("\n") ? "" : "\n"));
    } else {
      process.stdout.write(JSON.stringify(reply.data ?? {ok: true}, null, 2) + "\n");
    }
    return 0;
  }
  const errObj = {ok: false, error: reply?.error || "执行失败", ...(reply?.data !== undefined ? {details: reply.data} : {})};
  process.stdout.write(JSON.stringify(errObj, null, 2) + "\n");
  return 1;
}

export async function runSolbraidCli(argv = process.argv.slice(2), env = process.env) {
  assertNoSecretInArgv(argv);
  const {flags, positional} = parseFlags(argv);
  const group = String(positional[0] || "").trim().toLowerCase();
  if (!group || group === "help" || flags.help) {
    process.stdout.write(USAGE);
    return 0;
  }

  const rawMode = Boolean(flags.raw);
  const timeoutSec = flags.timeout !== undefined ? Number(flags.timeout) : undefined;
  const timeoutMs = Number.isFinite(timeoutSec) && timeoutSec >= 0 ? Math.round(timeoutSec * 1000) : undefined;
  const callOpts = {
    env,
    ...(timeoutMs !== undefined ? {timeoutMs} : {}),
    saveScreenshotsToFile: true,
    stripInlineImage: true,
  };

  if (group === "health") {
    const reply = await callHostControl("hostHealth", {}, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "job") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "list") {
      return emitOutput(await callHostControl("jobList", payload, callOpts), rawMode);
    }
    if (sub === "status" || sub === "wait") {
      const jobId = String(flags.job || positional[2] || payload.jobId || "").trim();
      if (!jobId) throw new Error(`用法：solbraid job ${sub} --job <jobId>`);
      const params = {...payload, jobId};
      if (sub === "wait" && timeoutSec !== undefined && Number.isFinite(timeoutSec) && timeoutSec >= 0) {
        params.timeoutSec = timeoutSec;
      }
      const action = sub === "wait" ? "jobWait" : "jobStatus";
      return emitOutput(await callHostControl(action, params, {...callOpts, ...(sub === "wait" ? {timeoutMs: 0} : {})}), rawMode);
    }
    if (sub === "start") {
      const targetAction = String(positional[2] || flags.action || payload.action || "").trim();
      if (!targetAction) throw new Error("用法：solbraid job start <action> [--json '{...}']");
      if (targetAction.startsWith("delegate") && !DELEGATE_READ_ACTIONS.has(targetAction) && env.SOLBRAID_DELEGATE_DISABLED === "1") {
        return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
      }
      let targetParams;
      if (payload.params && typeof payload.params === "object" && !Array.isArray(payload.params)) {
        targetParams = {...payload.params};
      } else {
        targetParams = {...payload};
        delete targetParams.action;
      }
      if (targetAction.startsWith("delegate") && !targetParams.delegateToken && env.SOLBRAID_DELEGATE_TOKEN) {
        targetParams.delegateToken = env.SOLBRAID_DELEGATE_TOKEN;
      }
      return emitOutput(await callHostControl("jobStart", {action: targetAction, params: targetParams}, callOpts), rawMode);
    }
    throw new Error(`未知 job 子命令：${sub}（支持 start | wait | status | list）`);
  }

  if (group === "call") {
    const action = String(positional[1] || "").trim();
    if (!action) throw new Error("用法：solbraid call <action> [--json '{...}']");
    if (action.startsWith("delegate") && !DELEGATE_READ_ACTIONS.has(action) && env.SOLBRAID_DELEGATE_DISABLED === "1") {
      return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
    }
    const payload = await parseJsonPayload(flags);
    if (action.startsWith("delegate") && !payload.delegateToken && env.SOLBRAID_DELEGATE_TOKEN) {
      payload.delegateToken = env.SOLBRAID_DELEGATE_TOKEN;
    }
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "delegate") {
    const sub = String(positional[1] || "run").trim().toLowerCase();
    // 仅拦截发起/变更委派；允许任意会话与子代理跨会话只读查询（list / status / wait）
    if (!DELEGATE_READ_SUBS.has(sub) && env.SOLBRAID_DELEGATE_DISABLED === "1") {
      return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
    }
    const isTaskSub = sub === "start" || sub === "run";
    const basePayload = await parseJsonPayload(flags, {allowStdin: !isTaskSub});
    if (!basePayload.delegateToken && env.SOLBRAID_DELEGATE_TOKEN) {
      basePayload.delegateToken = env.SOLBRAID_DELEGATE_TOKEN;
    }
    if (sub === "list") {
      const listParams = {
        ...basePayload,
        ...(flags.mine === true ? {onlyCurrentSession: true} : {}),
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {agent: flags.agent.trim()} : {}),
        ...(typeof flags.status === "string" && flags.status.trim() ? {status: flags.status.trim()} : {}),
      };
      const reply = await callHostControl("delegateList", listParams, callOpts);
      return emitOutput(reply, rawMode);
    }
    if (sub === "status" || sub === "wait" || sub === "cancel") {
      const jobId = String(flags.job || positional[2] || basePayload.jobId || "").trim();
      if (!jobId) throw new Error(`用法：solbraid delegate ${sub} --job <jobId>`);
      const params = {...basePayload, jobId};
      if (sub === "wait" && timeoutSec !== undefined && Number.isFinite(timeoutSec) && timeoutSec >= 0) {
        params.timeoutSec = timeoutSec;
      }
      const action = sub === "status" ? "delegateStatus" : sub === "wait" ? "delegateWait" : "delegateCancel";
      // wait 由服务端按 timeoutSec 控制等待时长，客户端 socket 超时不提前截断
      const reply = await callHostControl(action, params, {...callOpts, ...(sub === "wait" ? {timeoutMs: 0} : {})});
      return emitOutput(reply, rawMode);
    }
    if (sub === "start" || sub === "run") {
      let task = typeof flags.task === "string" ? flags.task : (typeof basePayload.task === "string" ? basePayload.task : "");
      if (!task && typeof flags["task-file"] === "string") {
        task = fs.readFileSync(flags["task-file"], "utf8");
      }
      if (!task && flags.stdin) {
        task = await readAllStdin();
      }
      if (!task.trim()) throw new Error(`用法：solbraid delegate ${sub} --task <任务描述> [--agent codex|claude|antigravity]`);
      const params = {
        ...basePayload,
        task,
        ...(flags.agent ? {targetAgent: String(flags.agent)} : {}),
        ...(flags.profile ? {targetProfileId: String(flags.profile)} : {}),
        ...(flags.linux ? {targetLinuxEnvId: String(flags.linux)} : {}),
        ...(flags.desc ? {description: String(flags.desc)} : {}),
        ...(flags.model ? {model: String(flags.model)} : {}),
        ...(flags.effort ? {effort: String(flags.effort)} : {}),
        ...((flags["service-tier"] || flags.serviceTier || flags.speed) ? {serviceTier: String(flags["service-tier"] || flags.serviceTier || flags.speed)} : {}),
        ...(flags.resume ? {resumeSessionId: String(flags.resume)} : {}),
        cwd: typeof flags.cwd === "string" ? path.resolve(flags.cwd) : (basePayload.cwd || process.cwd()),
      };
      const action = sub === "start" ? "delegateStart" : "delegateRun";
      const reply = await callHostControl(action, params, {...callOpts, ...(sub === "run" && timeoutMs === undefined ? {timeoutMs: 0} : {})});
      return emitOutput(reply, rawMode);
    }
    throw new Error(`未知 delegate 子命令：${sub}（支持 run | start | wait | status | list | cancel）`);
  }

  if (group === "session") {
    const rawSub = String(positional[1] || "list").trim();
    const isDirectLink = /^solbraid:\/\/session\//i.test(rawSub);
    const sub = isDirectLink ? "read" : rawSub.toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "list") {
      const listParams = {
        ...payload,
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {engine: flags.agent.trim()} : {}),
        ...(typeof flags.engine === "string" && flags.engine.trim() ? {engine: flags.engine.trim()} : {}),
        ...(typeof flags.query === "string" && flags.query.trim() ? {query: flags.query.trim()} : {}),
        ...(flags.limit !== undefined ? {limit: Number(flags.limit)} : {}),
      };
      return emitOutput(await callHostControl("sessionList", listParams, callOpts), rawMode);
    }
    if (sub === "read") {
      const ref = String(isDirectLink ? rawSub : (flags.ref || flags.link || flags.id || positional[2] || payload.ref || payload.sessionId || "")).trim();
      if (!ref) throw new Error("用法：solbraid session read <sb://s/agy/id | solbraid://session/engine/id | engine:id | id> [--tail N] [--offset N --limit N] [--query 关键词]");
      const readParams = {
        ...payload,
        ref,
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {engine: flags.agent.trim()} : {}),
        ...(typeof flags.engine === "string" && flags.engine.trim() ? {engine: flags.engine.trim()} : {}),
        ...(flags.tail !== undefined ? {tail: Number(flags.tail)} : {}),
        ...(flags.offset !== undefined ? {offset: Number(flags.offset)} : {}),
        ...(flags.limit !== undefined ? {limit: Number(flags.limit)} : {}),
        ...(flags["max-chars"] !== undefined ? {maxChars: Number(flags["max-chars"])} : {}),
        ...(flags["include-tools"] === true ? {includeTools: true} : {}),
        ...(flags["include-thoughts"] === true ? {includeThoughts: true} : {}),
        ...(typeof flags.query === "string" && flags.query.trim() ? {query: flags.query.trim()} : {}),
      };
      return emitOutput(await callHostControl("sessionRead", readParams, callOpts), rawMode);
    }
    throw new Error(`未知 session 子命令：${rawSub}（支持 list | read）`);
  }

  if (group === "self-build") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "rollback") {
      const reply = await callHostControl("selfBuildRequestRollback", payload, callOpts);
      return emitOutput(reply, rawMode);
    }
    const actionMap = {
      status: "status",
      build: "build",
      apply: "apply",
      cleanup: "cleanup",
      "build-and-apply": "build_and_apply",
      build_and_apply: "build_and_apply",
    };
    const sbAction = actionMap[sub];
    if (!sbAction) throw new Error(`未知 self-build 子命令：${sub}`);
    const params = {
      ...payload,
      action: sbAction,
      ...(flags.repo ? {repoDir: String(flags.repo)} : {}),
      ...(flags.abis ? {abis: String(flags.abis)} : {}),
      ...(flags.variant ? {variant: String(flags.variant)} : {}),
      ...(flags.apk ? {apkPath: String(flags.apk)} : {}),
      ...(flags["skip-tests"] ? {skipTests: true} : {}),
      ...(flags.confirm ? {confirmInstall: true} : {}),
    };
    const reply = await callHostControl("selfBuild", params, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "plugin") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const action = PLUGIN_SUB_MAP[sub];
    if (!action) throw new Error(`未知 plugin 子命令：${sub}`);
    const payload = await parseJsonPayload(flags);
    if (flags.id && !payload.pluginId) payload.pluginId = String(flags.id);
    if (positional[2] && !payload.pluginId) payload.pluginId = String(positional[2]);
    if (flags["dry-run"]) payload.dryRun = true;
    if (flags["restore-builtin"]) payload.restoreBuiltin = true;
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "mobile") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const action = MOBILE_SUB_MAP[sub];
    if (!action) throw new Error(`未知 mobile 子命令：${sub}`);
    const payload = await parseJsonPayload(flags);
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "pc") {
    const sub = String(positional[1] || "hosts").trim().toLowerCase();
    const action = PC_SUB_MAP[sub];
    if (!action) throw new Error(`未知 pc 子命令：${sub}`);
    const payload = await parseJsonPayload(flags);
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "browser") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const action = BROWSER_SUB_MAP[sub];
    if (!action) throw new Error(`未知 browser 子命令：${sub}（支持 status | open | snapshot | read | click | type | scroll | wait | back | forward | reload | tabs | dialog | screenshot | logs | ask-user | close | clear-data）`);
    const payload = await parseJsonPayload(flags);
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "file") {
    const sub = String(positional[1] || "").trim().toLowerCase();
    const action = FILE_SUB_MAP[sub];
    if (!action) throw new Error(`未知 file 子命令：${sub}（支持 read | edit | create | search | revert）`);
    const payload = await parseJsonPayload(flags);
    if (positional[2] && !payload.path) payload.path = String(positional[2]);
    if (flags.path && !payload.path) payload.path = String(flags.path);
    if (!payload.cwd) payload.cwd = process.cwd();
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "toolchain" || group === "toolchains" || group === "deps" || group === "compile") {
    const action = (group === "toolchain" || group === "toolchains") ? "toolchains" : group;
    const payload = await parseJsonPayload(flags);
    if (positional[1] && !payload.action) payload.action = String(positional[1]);
    if (flags.id && !payload.id) payload.id = String(flags.id);
    if (flags.version && !payload.version) payload.version = String(flags.version);
    if (flags.cwd && !payload.cwd) payload.cwd = String(flags.cwd);
    if (flags.dev) payload.dev = true;
    if (flags.refresh) payload.refresh = true;
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode);
  }

  throw new Error(`未知命令：${group}（运行 solbraid --help 查看用法）`);
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  runSolbraidCli().then(code => process.exit(code)).catch(err => {
    process.stdout.write(JSON.stringify({ok: false, error: err?.message || String(err)}, null, 2) + "\n");
    process.exit(1);
  });
}
