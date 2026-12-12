/**
 * Tool-orchestration (code mode) settings for the three ACP/CLI agents that
 * expose a scripted tool surface:
 * - Pi: `codemode` (enabled through `defaultTools`, presentation through `codemode.mode`)
 * - OMP: `eval` with `mcp.evalNamespaces` in the YAML `config.yml`
 * - OpenCode: the `execute` action in the ordered `permissions` list
 *
 * The functions here are pure where possible so they can be tested without an
 * agent installation. The `read*`/`patch*` wrappers only touch the files the
 * caller points at.
 */
import fs from "node:fs/promises";
import path from "node:path";
import {randomUUID} from "node:crypto";

const PI_DEFAULT_TOOLS = ["read", "bash", "edit", "write"];
const PI_CODEMODE = "codemode";

/** Canonical agent ids: the UI still uses the historical `opencode` alias. */
export function normalizeOrchestrationAgentId(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  return id === "opencode" ? "opencode2" : id;
}

/** Clones inherit the base engine's orchestration surface. */
export function orchestrationBaseEngineId(agentId, explicitBaseEngineId) {
  const explicit = String(explicitBaseEngineId || "").trim().toLowerCase();
  if (explicit) return normalizeOrchestrationAgentId(explicit);
  return normalizeOrchestrationAgentId(agentId);
}

function asObject(value) {
  return value && typeof value === "object" && !Array.isArray(value) ? value : {};
}

function asArray(value) {
  return Array.isArray(value) ? value : [];
}

function normalizePiDefaultTools(value) {
  return asArray(value).map(item => String(item || "").trim()).filter(Boolean);
}

/**
 * Resolve Pi's effective startup tool set. A list made only of `+name`/`-name`
 * entries changes the built-in defaults; a list with plain names replaces them.
 */
export function resolvePiDefaultTools(entries) {
  const list = normalizePiDefaultTools(entries);
  if (list.length === 0) return new Set();
  const incremental = list.every(item => item.startsWith("+") || item.startsWith("-"));
  const tools = new Set(incremental ? PI_DEFAULT_TOOLS : []);
  for (const item of list) {
    if (item.startsWith("+")) tools.add(item.slice(1));
    else if (item.startsWith("-")) tools.delete(item.slice(1));
    else tools.add(item);
  }
  return tools;
}

export function piCodemodeEnabled(settings) {
  const tools = resolvePiDefaultTools(asObject(settings).defaultTools);
  return tools.has(PI_CODEMODE);
}

function removePiToolEntry(list, name) {
  return list.filter(item => item !== name && item !== `+${name}` && item !== `-${name}`);
}

/** Apply the enable/disable switch without destroying a user's custom tool list. */
export function setPiCodemodeEnabled(settings, enabled) {
  const next = {...asObject(settings)};
  const current = normalizePiDefaultTools(next.defaultTools);
  const incremental = current.length > 0 && current.every(item => item.startsWith("+") || item.startsWith("-"));
  if (enabled) {
    if (current.length === 0) {
      // An explicit empty list disables every built-in tool; keep that intent
      // while enabling codemode. A missing list keeps Pi's defaults.
      next.defaultTools = Array.isArray(next.defaultTools)
        ? ["-read", "-bash", "-edit", "-write", `+${PI_CODEMODE}`]
        : [`+${PI_CODEMODE}`];
    } else if (incremental) {
      const without = removePiToolEntry(current, PI_CODEMODE);
      next.defaultTools = [...without, `+${PI_CODEMODE}`];
    } else if (!current.includes(PI_CODEMODE)) {
      next.defaultTools = [...current, PI_CODEMODE];
    }
  } else if (current.length > 0) {
    const without = removePiToolEntry(current, PI_CODEMODE);
    next.defaultTools = without.length > 0 ? without : undefined;
    if (next.defaultTools === undefined) delete next.defaultTools;
  }
  return next;
}

export function readPiOrchestration(settings, mcpConfig) {
  const config = asObject(settings);
  const mcp = asObject(mcpConfig);
  return {
    agentId: "pi",
    baseEngineId: "pi",
    supported: true,
    enabled: piCodemodeEnabled(config),
    mode: config?.codemode?.mode === "only" ? "only" : "on",
    inlineBudget: Math.max(0, Math.round(Number(config?.codemode?.inlineBudget) || 0)),
    autoEnable: mcp.autoEnableCodemode !== false,
  };
}

export function patchPiOrchestration({settings, mcpConfig, patch}) {
  const nextSettings = {...asObject(settings)};
  const nextMcp = {...asObject(mcpConfig)};
  const input = asObject(patch);
  if (typeof input.enabled === "boolean") {
    const applied = setPiCodemodeEnabled(nextSettings, input.enabled);
    for (const key of Object.keys(nextSettings)) delete nextSettings[key];
    Object.assign(nextSettings, applied);
    // A disabled codemode must not be re-activated when a codemode-exposure MCP server connects.
    nextMcp.autoEnableCodemode = input.enabled;
  }
  if (input.mode === "on" || input.mode === "only") {
    nextSettings.codemode = {...asObject(nextSettings.codemode), mode: input.mode};
  }
  if (input.inlineBudget !== undefined) {
    const budget = Math.round(Number(input.inlineBudget));
    if (!Number.isFinite(budget) || budget < 0) throw new Error("codemode.inlineBudget 必须是非负整数");
    nextSettings.codemode = {...asObject(nextSettings.codemode), inlineBudget: budget};
  }
  if (typeof input.autoEnable === "boolean") {
    nextMcp.autoEnableCodemode = input.autoEnable;
  }
  return {settings: nextSettings, mcpConfig: nextMcp, snapshot: readPiOrchestration(nextSettings, nextMcp)};
}

/* ------------------------------------------------------------------ */
/* OMP config.yml (YAML subset)                                       */
/* ------------------------------------------------------------------ */

function splitYamlLines(text) {
  const source = String(text || "");
  const eol = source.includes("\r\n") ? "\r\n" : "\n";
  const normalized = source.replace(/\r\n/g, "\n");
  const lines = normalized.length === 0 ? [] : normalized.split("\n");
  if (lines.length > 0 && lines[lines.length - 1] === "") lines.pop();
  return {lines, eol};
}

function joinYamlLines(lines, eol) {
  return lines.length === 0 ? "" : lines.join(eol) + eol;
}

function yamlKeyValue(line) {
  const match = /^(\s*)([A-Za-z0-9_.-]+)\s*:\s*(.*)$/.exec(line);
  if (!match) return null;
  return {indent: match[1].length, key: match[2], rest: match[3]};
}

/** Read `true`/`false` leaves keyed by a dotted path; ignores lists and comments. */
export function parseYamlBooleans(text) {
  const {lines} = splitYamlLines(text);
  const values = new Map();
  const stack = [];
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith("- ")) continue;
    const parsed = yamlKeyValue(line);
    if (!parsed) continue;
    while (stack.length > 0 && stack[stack.length - 1].indent >= parsed.indent) stack.pop();
    const pathParts = [...stack.map(item => item.key), parsed.key];
    const value = parsed.rest.replace(/\s+#.*$/, "").trim();
    if (value === "") {
      stack.push({indent: parsed.indent, key: parsed.key});
      continue;
    }
    const normalized = value.toLowerCase();
    if (normalized === "true" || normalized === "false") {
      values.set(pathParts.join("."), normalized === "true");
    }
  }
  return values;
}

function yamlBooleanText(value) {
  return value ? "true" : "false";
}

/**
 * Set one dotted boolean path while preserving unrelated YAML lines. The
 * config is small and user-edited, so a line-preserving edit beats a full
 * YAML round-trip that would drop comments.
 */
export function setYamlBoolean(text, dottedPath, value) {
  const {lines, eol} = splitYamlLines(text);
  const parts = String(dottedPath).split(".").filter(Boolean);
  if (parts.length === 0) throw new Error("YAML 设置路径不能为空");

  // Locate the last line that declares the requested path.
  const stack = [];
  const scalarPaths = new Set();
  let target = -1;
  let targetIndent = 0;
  for (let index = 0; index < lines.length; index += 1) {
    const trimmed = lines[index].trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith("- ")) continue;
    const parsed = yamlKeyValue(lines[index]);
    if (!parsed) continue;
    while (stack.length > 0 && stack[stack.length - 1].indent >= parsed.indent) stack.pop();
    const pathParts = [...stack.map(item => item.key), parsed.key];
    if (pathParts.join(".") === parts.join(".")) {
      target = index;
      targetIndent = parsed.indent;
    } else if (parsed.rest.trim() !== "") {
      scalarPaths.add(pathParts.join("."));
    }
    if (parsed.rest.trim() === "") stack.push({indent: parsed.indent, key: parsed.key});
  }
  for (let depth = 1; depth < parts.length; depth += 1) {
    const prefix = parts.slice(0, depth).join(".");
    if (scalarPaths.has(prefix)) throw new Error(`配置项 ${prefix} 已是标量，无法写入 ${dottedPath}`);
  }
  if (target >= 0) {
    const parsed = yamlKeyValue(lines[target]);
    const comment = /\s+#.*$/.exec(parsed.rest)?.[0] || "";
    lines[target] = `${" ".repeat(targetIndent)}${parsed.key}: ${yamlBooleanText(value)}${comment}`;
    return joinYamlLines(lines, eol);
  }

  // Find the deepest existing ancestor and insert the missing chain after its block.
  const context = [];
  let ancestorIndex = -1;
  let ancestorDepth = 0;
  const ancestorDepths = [];
  for (let index = 0; index < lines.length; index += 1) {
    const trimmed = lines[index].trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith("- ")) continue;
    const parsed = yamlKeyValue(lines[index]);
    if (!parsed) continue;
    while (context.length > 0 && context[context.length - 1].indent >= parsed.indent) context.pop();
    context.push({indent: parsed.indent, key: parsed.key});
    const pathParts = context.map(item => item.key);
    for (let depth = parts.length - 1; depth > 0; depth -= 1) {
      if (pathParts.length === depth && pathParts.every((part, i) => part === parts[i])) {
        if (depth > ancestorDepth) {
          ancestorDepth = depth;
          ancestorIndex = index;
          ancestorDepths[0] = parsed.indent;
        }
      }
    }
  }

  const existingAncestorIndent = ancestorIndex >= 0 ? ancestorDepths[0] : -2;
  const remaining = parts.slice(ancestorDepth);
  if (remaining.length === 0) return joinYamlLines(lines, eol);
  let step = 2;
  if (ancestorIndex >= 0) {
    for (let index = ancestorIndex + 1; index < lines.length; index += 1) {
      const trimmed = lines[index].trim();
      if (!trimmed || trimmed.startsWith("#")) continue;
      const parsed = yamlKeyValue(lines[index]);
      if (!parsed) continue;
      if (parsed.indent <= existingAncestorIndent) break;
      step = Math.max(2, parsed.indent - existingAncestorIndent);
      break;
    }
  }
  const baseIndent = ancestorIndex >= 0 ? existingAncestorIndent + step : 0;
  const additions = remaining.map((key, depth) => {
    const indent = baseIndent + depth * step;
    const leaf = depth === remaining.length - 1;
    return `${" ".repeat(indent)}${key}:${leaf ? ` ${yamlBooleanText(value)}` : ""}`;
  });

  if (ancestorIndex >= 0) {
    // Insert after the ancestor's descendants (the next line with indent <= ancestor indent).
    let insertAt = ancestorIndex + 1;
    while (insertAt < lines.length) {
      const trimmed = lines[insertAt].trim();
      if (trimmed && !trimmed.startsWith("#")) {
        const parsed = yamlKeyValue(lines[insertAt]);
        if (parsed && parsed.indent <= existingAncestorIndent) break;
      }
      insertAt += 1;
    }
    lines.splice(insertAt, 0, ...additions);
  } else {
    lines.push(...additions);
  }
  return joinYamlLines(lines, eol);
}

export function readOmpOrchestration(configText) {
  const values = parseYamlBooleans(configText);
  return {
    agentId: "omp",
    baseEngineId: "omp",
    supported: true,
    enabled: values.get("mcp.evalNamespaces") === true,
    evalJs: values.get("eval.js") !== false,
    evalPy: values.get("eval.py") !== false,
    evalToolsEnabled: values.get("eval.tools.enabled") === true,
    mcpEvalNamespaces: values.get("mcp.evalNamespaces") === true,
  };
}

export function patchOmpOrchestration({configText, patch}) {
  const input = asObject(patch);
  let next = String(configText || "");
  const writes = [];
  if (typeof input.enabled === "boolean") writes.push(["mcp.evalNamespaces", input.enabled]);
  if (typeof input.mcpEvalNamespaces === "boolean") writes.push(["mcp.evalNamespaces", input.mcpEvalNamespaces]);
  if (typeof input.evalJs === "boolean") writes.push(["eval.js", input.evalJs]);
  if (typeof input.evalPy === "boolean") writes.push(["eval.py", input.evalPy]);
  if (typeof input.evalToolsEnabled === "boolean") writes.push(["eval.tools.enabled", input.evalToolsEnabled]);
  for (const [key, value] of writes) next = setYamlBoolean(next, key, value);
  return {configText: next, snapshot: readOmpOrchestration(next)};
}

/* ------------------------------------------------------------------ */
/* OpenCode opencode.json                                             */
/* ------------------------------------------------------------------ */

function openCodeExecuteRule(rule) {
  const action = String(rule?.action || "").trim().toLowerCase();
  return action === "execute";
}

/** A wildcard action (`*`) also covers `execute`; resource `*` is the execute resource. */
function openCodeRuleMatchesExecute(rule) {
  const action = String(rule?.action || "").trim().toLowerCase();
  if (action !== "execute" && action !== "*") return false;
  const resource = String(rule?.resource ?? "*");
  return resource === "*" || resource === "";
}

export function openCodeCodeModeEnabled(config) {
  const rules = asArray(asObject(config).permissions);
  let enabled = true;
  for (const rule of rules) {
    if (!openCodeRuleMatchesExecute(rule)) continue;
    const effect = String(rule?.effect || "allow").trim().toLowerCase();
    if (effect === "deny") enabled = false;
    else if (effect === "allow" || effect === "ask") enabled = true;
  }
  return enabled;
}

export function readOpenCodeOrchestration(config) {
  return {
    agentId: "opencode2",
    baseEngineId: "opencode2",
    supported: true,
    enabled: openCodeCodeModeEnabled(config),
  };
}

export function patchOpenCodeOrchestration({config, patch}) {
  const input = asObject(patch);
  const next = {...asObject(config)};
  if (typeof input.enabled === "boolean") {
    const rules = asArray(next.permissions).filter(rule => !openCodeExecuteRule(rule));
    rules.push({action: "execute", resource: "*", effect: input.enabled ? "allow" : "deny"});
    next.permissions = rules;
  }
  return {config: next, snapshot: readOpenCodeOrchestration(next)};
}

/* ------------------------------------------------------------------ */
/* File wrappers                                                      */
/* ------------------------------------------------------------------ */

async function readText(file) {
  try {
    return await fs.readFile(file, "utf8");
  } catch (error) {
    if (error?.code === "ENOENT") return "";
    throw error;
  }
}

async function readJson(file) {
  const text = await readText(file);
  if (!text.trim()) return {};
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (error) {
    throw new Error(`无法解析配置文件 ${file}：${error.message}`, {cause: error});
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error(`配置文件 ${file} 必须是 JSON 对象`);
  }
  return parsed;
}

async function writeTextAtomic(file, text, mode) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = `${file}.${randomUUID()}.tmp`;
  await fs.writeFile(tmp, text, {mode});
  await fs.rename(tmp, file);
}

async function writeJsonAtomic(file, value) {
  await writeTextAtomic(file, JSON.stringify(value, null, 2) + "\n", 0o600);
}

function resolvePaths(paths) {
  return {
    piSettingsFile: String(paths?.piSettingsFile || "").trim(),
    piMcpFile: String(paths?.piMcpFile || "").trim(),
    ompConfigFile: String(paths?.ompConfigFile || "").trim(),
    openCodeConfigFile: String(paths?.openCodeConfigFile || "").trim(),
  };
}

export async function readToolOrchestration({agentId, baseEngineId, paths}) {
  const id = normalizeOrchestrationAgentId(agentId);
  const base = orchestrationBaseEngineId(id, baseEngineId);
  const resolved = resolvePaths(paths);
  if (base === "pi") {
    if (!resolved.piSettingsFile) throw new Error("缺少 Pi settings.json 路径");
    const settings = await readJson(resolved.piSettingsFile);
    const mcp = resolved.piMcpFile ? await readJson(resolved.piMcpFile) : {};
    return {...readPiOrchestration(settings, mcp), agentId: id};
  }
  if (base === "omp") {
    if (!resolved.ompConfigFile) throw new Error("缺少 OMP config.yml 路径");
    const text = await readText(resolved.ompConfigFile);
    return {...readOmpOrchestration(text), agentId: id};
  }
  if (base === "opencode2") {
    if (!resolved.openCodeConfigFile) throw new Error("缺少 OpenCode opencode.json 路径");
    const config = await readJson(resolved.openCodeConfigFile);
    return {...readOpenCodeOrchestration(config), agentId: id};
  }
  return {agentId: id, baseEngineId: base, supported: false, enabled: false};
}

export async function patchToolOrchestration({agentId, baseEngineId, paths, patch}) {
  const id = normalizeOrchestrationAgentId(agentId);
  const base = orchestrationBaseEngineId(id, baseEngineId);
  const resolved = resolvePaths(paths);
  if (base === "pi") {
    if (!resolved.piSettingsFile) throw new Error("缺少 Pi settings.json 路径");
    const settings = await readJson(resolved.piSettingsFile);
    const mcp = resolved.piMcpFile ? await readJson(resolved.piMcpFile) : {};
    const result = patchPiOrchestration({settings, mcpConfig: mcp, patch});
    await writeJsonAtomic(resolved.piSettingsFile, result.settings);
    if (resolved.piMcpFile) await writeJsonAtomic(resolved.piMcpFile, result.mcpConfig);
    return {...result.snapshot, agentId: id};
  }
  if (base === "omp") {
    if (!resolved.ompConfigFile) throw new Error("缺少 OMP config.yml 路径");
    const text = await readText(resolved.ompConfigFile);
    const result = patchOmpOrchestration({configText: text, patch});
    await writeTextAtomic(resolved.ompConfigFile, result.configText, 0o600);
    return {...result.snapshot, agentId: id};
  }
  if (base === "opencode2") {
    if (!resolved.openCodeConfigFile) throw new Error("缺少 OpenCode opencode.json 路径");
    const config = await readJson(resolved.openCodeConfigFile);
    const result = patchOpenCodeOrchestration({config, patch});
    await writeJsonAtomic(resolved.openCodeConfigFile, result.config);
    return {...result.snapshot, agentId: id};
  }
  throw new Error(`Agent ${id} 不支持工具编排设置`);
}
