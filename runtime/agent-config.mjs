import fs from "node:fs/promises";
import path from "node:path";
import {createHash, randomBytes} from "node:crypto";
import toml from "./vendor-smol-toml.cjs";
import {resolveSafeHomePath} from "./safe-file-io.mjs";

// smol-toml 1.4.2, vendored from npm; license shipped alongside the parser.
const SPECS = {
  codex: {
    global: [".codex/config.toml", ".codex/AGENTS.md", ".codex/AGENTS.override.md", ".codex/rules/default.rules", ".codex/hooks.json"],
    project: [".codex/config.toml", ".codex/hooks.json", "AGENTS.md", "AGENTS.override.md"],
    dirs: [".codex/agents", ".codex/rules", ".codex/prompts", ".codex/skills", ".codex/plugins", ".agents/skills"],
  },
  claude: {
    global: [".claude/settings.json", ".claude/CLAUDE.md", ".claude/keybindings.json", ".claude.json"],
    project: [".claude/settings.json", ".claude/settings.local.json", ".mcp.json", "CLAUDE.md", "CLAUDE.local.md", ".claude/CLAUDE.md"],
    dirs: [".claude/agents", ".claude/rules", ".claude/commands", ".claude/hooks", ".claude/skills", ".claude/output-styles", ".claude/plugins"],
  },
  antigravity: {
    global: [
      ".gemini/antigravity-cli/settings.json",
      ".gemini/config/config.json",
      ".gemini/config/mcp_config.json",
      ".gemini/config/hooks.json",
      ".gemini/config/GEMINI.md",
      ".gemini/config/skills.json",
      ".gemini/config/plugins.json",
      ".gemini/config/rules.json",
      ".gemini/settings.json",
    ],
    project: [".gemini/settings.json", ".agents/hooks.json", "GEMINI.md", "AGENTS.md", ".agents/rules/GEMINI.md"],
    dirs: [
      ".gemini/config/skills",
      ".gemini/config/plugins",
      ".gemini/antigravity-cli/agents",
      ".gemini/agents",
      ".gemini/commands",
      ".agents/rules",
      ".agents/workflows",
      ".agents/plugins",
      ".gemini/skills",
      ".agents/skills",
    ],
  },
  pi: {
    global: [
      ".pi/agent/settings.json",
      ".pi/agent/models.json",
      ".pi/agent/mcp.json",
      ".pi/agent/keybindings.json",
      ".pi/agent/AGENTS.md",
      ".pi/agent/AGENTS.override.md",
      ".pi/agent/SYSTEM.md",
    ],
    project: [".pi/settings.json", ".pi/mcp.json", "AGENTS.md", "AGENTS.override.md"],
    dirs: [
      ".pi/agent/extensions",
      ".pi/agent/skills",
      ".pi/agent/prompts",
      ".pi/agent/themes",
      ".pi/extensions",
      ".pi/skills",
      ".pi/prompts",
      ".agents/skills",
    ],
  },
};

function resolveAgentSpecId(agentId) {
  const id = String(agentId || "").trim();
  if (SPECS[id]) return id;
  if (id.startsWith("cx_")) return "codex";
  if (id.startsWith("cc_")) return "claude";
  if (id.startsWith("ag_")) return "antigravity";
  if (id.startsWith("pi_")) return "pi";
  return id;
}
const MAX_BYTES = 1024 * 1024;
const locks = new Map();
const digest = value => createHash("sha256").update(value).digest("hex");
const formatOf = file => file.endsWith(".toml") ? "toml" : file.endsWith(".json") ? "json" : "text";
const pointer = keys => "/" + keys.map(k => k.replace(/~/g, "~0").replace(/\//g, "~1")).join("/");
function parse(content, format) {
  const data = format === "toml" ? toml.parse(content) : JSON.parse(content);
  if (!data || typeof data !== "object" || Array.isArray(data)) throw new Error("配置根节点必须为对象");
  return data;
}
function literal(value, format) {
  if (format !== "toml") return JSON.stringify(value);
  if (value instanceof Date) return value.toISOString();
  if (typeof value === "number") return Number.isNaN(value) ? "nan" : value === Infinity ? "inf" : value === -Infinity ? "-inf" : String(value);
  if (typeof value === "bigint") return String(value);
  if (Array.isArray(value)) return `[${value.map(v => literal(v, format)).join(", ")}]`;
  if (value && typeof value === "object") return `{${Object.entries(value).map(([k, v]) => `${JSON.stringify(k)} = ${literal(v, format)}`).join(", ")}}`;
  return JSON.stringify(value);
}
function fieldsOf(value, keys = [], out = [], format = "json") {
  for (const [key, val] of Object.entries(value)) {
    const next = [...keys, key];
    if (val && typeof val === "object" && !Array.isArray(val) && !(val instanceof Date) && Object.keys(val).length) fieldsOf(val, next, out, format);
    else out.push({pointer: pointer(next), kind: typeof val === "string" ? "string" : typeof val === "boolean" ? "boolean" : "literal",
      value: typeof val === "string" ? val : literal(val, format)});
  }
  return out;
}

export function createAgentConfigStore(home) {
  async function target(params) {
    const specId = resolveAgentSpecId(params.agentId);
    const spec = SPECS[specId];
    if (!spec) throw new Error("仅支持 Codex、Claude Code、Antigravity 和 Pi 配置");
    const scope = params.scope === "project" ? "project" : "global";
    const base = scope === "global" ? home : await resolveSafeHomePath(params.cwd, {allowedRoot: home});
    if (!(await fs.stat(base)).isDirectory()) throw new Error("项目目录不存在");
    const relative = String(params.file || "").replace(/\\/g, "/");
    if (path.isAbsolute(relative) || relative.split("/").some(p => !p || p === "." || p === "..")) throw new Error("配置路径无效");
    if (!spec[scope].includes(relative) && !spec.dirs.some(dir => relative.startsWith(dir + "/"))) throw new Error("请选择此 Agent 的配置文件、规则、命令、扩展或子代理目录");
    const isHookScript = (relative.startsWith(".claude/hooks/") || relative.startsWith(".codex/hooks/") || relative.startsWith(".agents/hooks/")) && /\.(sh|mjs|js|cjs|py)$/i.test(relative);
    const isPiExtension = (relative.startsWith(".pi/agent/extensions/") || relative.startsWith(".pi/extensions/")) && /\.(ts|tsx|mjs|js|cjs)$/i.test(relative);
    if (!isHookScript && !isPiExtension && !/\.(json|toml|md|rules|yaml|yml)$/i.test(relative)) throw new Error("不支持的配置文件类型");
    const file = await resolveSafeHomePath(path.join(base, relative), {allowedRoot: base, allowMissing: true});
    // Do not let a symlink change which configuration the user is editing.
    if (file !== path.join(await fs.realpath(base), relative)) throw new Error("配置文件是符号链接，请直接编辑其实际路径");
    return {file, format: formatOf(relative), relative, scope};
  }
  async function snapshot(file) {
    try {
      const stat = await fs.stat(file);
      if (!stat.isFile() || stat.size > MAX_BYTES) throw new Error("仅支持 1 MB 以内的文本配置文件");
      const content = await fs.readFile(file, "utf8");
      if (content.includes("\0")) throw new Error("配置文件不是文本");
      return {content, revision: digest(content), exists: true};
    } catch (error) {
      if (error.code !== "ENOENT") throw error;
      return {content: "", revision: "missing", exists: false};
    }
  }
  function describe(content, format, agentId = "", relative = "") {
    if (format === "text") return {fields: [], validation: "文本文件"};
    try {
      const parsed = parse(content, format);
      const warnings = [];
      if (agentId === "codex" && relative.endsWith("config.toml")) {
        const providers = parsed?.model_providers;
        if (providers && typeof providers === "object") {
          for (const [name, cfg] of Object.entries(providers)) {
            if (cfg && typeof cfg === "object" && String(cfg.wire_api || "").toLowerCase() === "chat") {
              warnings.push(`model_providers.${name}.wire_api = "chat" 在 Codex 0.174+ 已移除，请改为 "responses"`);
            }
          }
        }
        if (typeof parsed?.wire_api === "string" && parsed.wire_api.toLowerCase() === "chat") {
          warnings.push(`wire_api = "chat" 在 Codex 0.174+ 已移除，请改为 "responses"`);
        }
        if (Object.hasOwn(parsed, "personality")) {
          warnings.push("personality 已在 Codex 0.174+ 废弃");
        }
        if (Object.hasOwn(parsed, "multi_agent_mode")) {
          warnings.push("multi_agent_mode 已废弃，请改用推理强度 ultra");
        }
      }
      return {
        fields: fieldsOf(parsed, [], [], format),
        validation: warnings.length ? `格式有效（警告：${warnings.join("；")}）` : "格式有效",
        ...(warnings.length ? {warnings} : {}),
      };
    } catch (error) { return {fields: [], validationError: error.message}; }
  }
  function check(content, format) {
    if (typeof content !== "string" || Buffer.byteLength(content) > MAX_BYTES || content.includes("\0")) throw new Error("配置内容必须为 1 MB 以内的文本");
    if (format !== "text") parse(content, format);
  }
  const backupPath = file => path.join(home, ".galiais", "agent-config-backups", digest(file) + ".json");
  async function atomic(file, content) {
    await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
    const tmp = `${file}.${randomBytes(8).toString("hex")}.tmp`;
    try {
      await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
      await fs.rename(tmp, file);
    } finally { await fs.rm(tmp, {force: true}); }
  }
  async function read(params) {
    const t = await target(params);
    const state = await snapshot(t.file);
    if (!state.exists && t.format === "json") state.content = "{}\n";
    const hasBackup = await fs.access(backupPath(t.file)).then(() => true, () => false);
    return {...t, ...state, ...describe(state.content, t.format, params.agentId, t.relative), hasBackup};
  }
  return {
    async list(params) {
      const specId = resolveAgentSpecId(params.agentId);
      const spec = SPECS[specId];
      if (!spec) throw new Error("未知 Agent");
      const scope = params.scope === "project" ? "project" : "global";
      const base = scope === "global" ? home : await resolveSafeHomePath(params.cwd, {allowedRoot: home});
      const names = new Set(spec[scope]);
      async function walk(dir, depth = 0) {
        if (depth > 5 || names.size >= 300) return;
        const safe = await resolveSafeHomePath(path.join(base, dir), {allowedRoot: base, allowMissing: true});
        for (const entry of await fs.readdir(safe, {withFileTypes: true}).catch(e => { if (e.code === "ENOENT") return []; throw e; })) {
          if (entry.isSymbolicLink()) continue;
          const relative = `${dir}/${entry.name}`;
          if (entry.isDirectory()) await walk(relative, depth + 1);
          else if (
            /\.(json|toml|md|rules|yaml|yml)$/i.test(entry.name) ||
            (dir.endsWith("/hooks") && /\.(sh|mjs|js|cjs|py)$/i.test(entry.name)) ||
            (dir.endsWith("/extensions") && /\.(ts|tsx|mjs|js|cjs)$/i.test(entry.name))
          ) names.add(relative);
          if (names.size >= 300) break;
        }
      }
      for (const dir of spec.dirs) await walk(dir);
      const files = await Promise.all([...names].map(async file => {
        const exists = await fs.stat(path.join(base, file)).then(s => s.isFile(), () => false);
        return {file, exists, format: formatOf(file)};
      }));
      return {files, directories: spec.dirs, scope, base};
    },
    read,
    async validate(params) {
      const t = await target(params);
      check(params.content, t.format);
      return {ok: true, ...describe(params.content, t.format, params.agentId, t.relative)};
    },
    async editField(params) {
      const t = await target(params);
      if (t.format === "text") throw new Error("此文件请使用文本编辑");
      check(params.content, t.format);
      const obj = parse(params.content, t.format);
      if (!String(params.pointer || "").startsWith("/")) throw new Error("字段路径以 / 开头，例如 /permissions/allow");
      const keys = params.pointer.slice(1).split("/").map(k => k.replace(/~1/g, "/").replace(/~0/g, "~"));
      if (keys.some(k => ["__proto__", "constructor", "prototype"].includes(k))) throw new Error("无效字段名");
      let parent = obj;
      for (const key of keys.slice(0, -1)) {
        if (!Object.hasOwn(parent, key)) parent[key] = {};
        if (!parent[key] || typeof parent[key] !== "object" || Array.isArray(parent[key])) throw new Error("父字段不是对象");
        parent = parent[key];
      }
      const key = keys.at(-1);
      if (params.remove) delete parent[key];
      else parent[key] = params.kind === "string" ? String(params.value ?? "")
        : t.format === "toml" ? toml.parse(`value = ${params.value}`).value : JSON.parse(params.value);
      const content = t.format === "toml" ? toml.stringify(obj) : JSON.stringify(obj, null, 2) + "\n";
      check(content, t.format);
      return {content, ...describe(content, t.format, params.agentId, t.relative)};
    },
    async write(params, restore = false) {
      const t = await target(params);
      const previous = locks.get(t.file) || Promise.resolve();
      const work = previous.catch(() => {}).then(async () => {
        const before = await snapshot(t.file);
        if (params.revision !== before.revision) throw new Error("文件已被其他操作修改，请重新读取后再保存");
        const backup = backupPath(t.file);
        const saved = restore ? JSON.parse(await fs.readFile(backup, "utf8")) : null;
        const content = restore ? saved.content : params.content;
        if (!restore || saved.exists) check(content, t.format);
        await atomic(backup, JSON.stringify(before));
        if (restore && !saved.exists) await fs.rm(t.file, {force: true});
        else await atomic(t.file, content);
        return {...await read(params), saved: true};
      });
      locks.set(t.file, work);
      try { return await work; } finally { if (locks.get(t.file) === work) locks.delete(t.file); }
    },
  };
}

function canonicalizeJson(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalizeJson).join(",")}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map(k => `${JSON.stringify(k)}:${canonicalizeJson(value[k])}`).join(",")}}`;
}

export function agyGrantFingerprint(item) {
  return createHash("sha256").update(canonicalizeJson(item)).digest("hex").slice(0, 24);
}

async function readAgyConfigStrict(cfgPath) {
  let raw;
  try {
    raw = await fs.readFile(cfgPath, "utf8");
  } catch (err) {
    if (err?.code === "ENOENT") {
      return {exists: false, raw: "", revision: "missing", cfg: {}};
    }
    throw new Error(`读取 Antigravity 配置文件失败：${err?.message || String(err)}`);
  }
  if (!raw.trim()) {
    throw new Error("Antigravity 配置文件为空或已损坏，已中止操作以防止覆盖配置");
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (err) {
    throw new Error(`Antigravity 配置文件 JSON 解析失败，已中止操作以防止覆盖配置：${err?.message || String(err)}`);
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("Antigravity 配置文件根节点不是有效 JSON 对象，已中止操作");
  }
  return {exists: true, raw, revision: digest(raw), cfg: parsed};
}

function formatAgyGrantsPayload(cfgPath, cfg, revision) {
  const permissions = (cfg?.permissions && typeof cfg.permissions === "object" && !Array.isArray(cfg.permissions))
    ? cfg.permissions
    : {};
  const grantsV2 = Array.isArray(cfg?.grants_v2)
    ? cfg.grants_v2
    : (Array.isArray(cfg?.grantsV2) ? cfg.grantsV2 : []);
  const grantFingerprints = grantsV2.map(item => agyGrantFingerprint(item));
  return {
    path: cfgPath,
    revision,
    permissions,
    grantsV2,
    grantFingerprints,
  };
}

async function writeAgyConfigAtomic(cfgPath, content) {
  await fs.mkdir(path.dirname(cfgPath), {recursive: true, mode: 0o700});
  const tmp = `${cfgPath}.${randomBytes(8).toString("hex")}.tmp`;
  try {
    await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
    await fs.rename(tmp, cfgPath);
  } finally {
    await fs.rm(tmp, {force: true}).catch(() => {});
  }
}

export async function listAgyGrants(cfgPath) {
  const state = await readAgyConfigStrict(cfgPath);
  return formatAgyGrantsPayload(cfgPath, state.cfg, state.revision);
}

export async function revokeAgyGrant(cfgPath, params = {}) {
  const previous = locks.get(cfgPath) || Promise.resolve();
  const work = previous.catch(() => {}).then(async () => {
    const state = await readAgyConfigStrict(cfgPath);
    const expectedRevision = typeof params.expectedRevision === "string" ? params.expectedRevision.trim() : "";
    if (expectedRevision && expectedRevision !== state.revision) {
      throw new Error("权限配置已被其他操作修改，请刷新后重试");
    }
    if (!state.exists) {
      if (params.clearAll === true) {
        return {ok: true, changed: false, ...formatAgyGrantsPayload(cfgPath, {}, "missing")};
      }
      throw new Error("未找到可撤销的持久化权限配置");
    }
    const cfg = state.cfg;
    let changed = false;
    if (params.clearAll === true) {
      if (Object.hasOwn(cfg, "permissions") || Object.hasOwn(cfg, "grants_v2") || Object.hasOwn(cfg, "grantsV2")) {
        delete cfg.permissions;
        delete cfg.grants_v2;
        delete cfg.grantsV2;
        changed = true;
      }
    } else if (typeof params.bucket === "string" && typeof params.rule === "string") {
      const bucket = params.bucket.trim();
      const rule = params.rule.trim();
      if (!bucket || !rule) throw new Error("缺少权限分类或规则内容");
      if (!cfg.permissions || typeof cfg.permissions !== "object" || !Array.isArray(cfg.permissions[bucket])) {
        throw new Error("未找到指定的持久化权限分类");
      }
      const before = cfg.permissions[bucket].length;
      cfg.permissions[bucket] = cfg.permissions[bucket].filter(item => String(item) !== rule);
      if (cfg.permissions[bucket].length === before) {
        throw new Error("未找到指定的持久化权限规则，可能已被撤销");
      }
      changed = true;
    } else if (typeof params.fingerprint === "string" && params.fingerprint.trim()) {
      const targetFp = params.fingerprint.trim();
      const key = Array.isArray(cfg.grants_v2) ? "grants_v2" : (Array.isArray(cfg.grantsV2) ? "grantsV2" : null);
      if (!key) throw new Error("当前不存在可撤销的 V2 授权规则");
      const idx = cfg[key].findIndex(item => agyGrantFingerprint(item) === targetFp);
      if (idx < 0) throw new Error("未找到指定的持久化授权规则，可能已被撤销");
      cfg[key].splice(idx, 1);
      changed = true;
    } else if (typeof params.index === "number" && Number.isInteger(params.index)) {
      const key = Array.isArray(cfg.grants_v2) ? "grants_v2" : (Array.isArray(cfg.grantsV2) ? "grantsV2" : null);
      if (!key) throw new Error("当前不存在可撤销的 V2 授权规则");
      if (params.index < 0 || params.index >= cfg[key].length) {
        throw new Error("持久化授权规则索引越界，请刷新后重试");
      }
      cfg[key].splice(params.index, 1);
      changed = true;
    } else {
      throw new Error("缺少有效的权限撤销目标");
    }
    if (!changed) {
      return {ok: true, changed: false, ...formatAgyGrantsPayload(cfgPath, cfg, state.revision)};
    }
    const nextContent = JSON.stringify(cfg, null, 2) + "\n";
    await writeAgyConfigAtomic(cfgPath, nextContent);
    const nextRevision = digest(nextContent);
    return {ok: true, changed: true, ...formatAgyGrantsPayload(cfgPath, cfg, nextRevision)};
  });
  locks.set(cfgPath, work);
  try {
    return await work;
  } finally {
    if (locks.get(cfgPath) === work) locks.delete(cfgPath);
  }
}
