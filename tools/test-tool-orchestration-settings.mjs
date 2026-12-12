import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  openCodeCodeModeEnabled,
  parseYamlBooleans,
  patchOmpOrchestration,
  patchOpenCodeOrchestration,
  patchPiOrchestration,
  patchToolOrchestration,
  piCodemodeEnabled,
  readOmpOrchestration,
  readToolOrchestration,
  resolvePiDefaultTools,
  setPiCodemodeEnabled,
  setYamlBoolean,
} from "../runtime/tool-orchestration-settings.mjs";

// Pi: enabling codemode must touch defaultTools, not only codemode.mode.
assert.deepEqual([...resolvePiDefaultTools(undefined)], []);
assert.equal(piCodemodeEnabled({}), false, "codemode is not a Pi default tool");
assert.equal(piCodemodeEnabled({defaultTools: ["+codemode"]}), true);
assert.equal(piCodemodeEnabled({defaultTools: ["read", "-codemode"]}), false);
assert.equal(piCodemodeEnabled({defaultTools: ["read", "codemode"]}), true);

let pi = setPiCodemodeEnabled({defaultTools: ["+bash", "-write"]}, true);
assert.deepEqual(pi.defaultTools, ["+bash", "-write", "+codemode"]);
pi = setPiCodemodeEnabled(pi, false);
assert.deepEqual(pi.defaultTools, ["+bash", "-write"]);
pi = setPiCodemodeEnabled({defaultTools: ["read", "codemode"]}, false);
assert.deepEqual(pi.defaultTools, ["read"]);
pi = setPiCodemodeEnabled({defaultTools: ["codemode"]}, false);
assert.equal(pi.defaultTools, undefined, "removing the only tool must restore Pi defaults");
pi = setPiCodemodeEnabled({}, true);
assert.deepEqual(pi.defaultTools, ["+codemode"]);
pi = setPiCodemodeEnabled({defaultTools: []}, true);
assert.deepEqual(pi.defaultTools, ["-read", "-bash", "-edit", "-write", "+codemode"], "an explicit empty list keeps built-ins off");
assert.equal(piCodemodeEnabled(pi), true);

const enabledPi = patchPiOrchestration({settings: {codemode: {inlineBudget: 400}}, mcpConfig: {}, patch: {enabled: true, mode: "only"}});
assert.equal(enabledPi.snapshot.enabled, true);
assert.equal(enabledPi.snapshot.mode, "only");
assert.equal(enabledPi.snapshot.inlineBudget, 400);
assert.equal(enabledPi.mcpConfig.autoEnableCodemode, true);
const disabledPi = patchPiOrchestration({settings: enabledPi.settings, mcpConfig: enabledPi.mcpConfig, patch: {enabled: false}});
assert.equal(disabledPi.snapshot.enabled, false);
assert.equal(disabledPi.mcpConfig.autoEnableCodemode, false, "disabled codemode must not auto-enable from MCP exposure");

// OMP: config.yml line edits preserve unrelated settings.
const ompStart = "tools:\n  approvalMode: yolo\n";
assert.equal(readOmpOrchestration(ompStart).enabled, false);
const ompOn = patchOmpOrchestration({configText: ompStart, patch: {enabled: true, evalPy: false, evalToolsEnabled: true}});
assert.match(ompOn.configText, /approvalMode: yolo/);
assert.equal(ompOn.snapshot.enabled, true);
assert.equal(ompOn.snapshot.mcpEvalNamespaces, true);
assert.equal(ompOn.snapshot.evalJs, true);
assert.equal(ompOn.snapshot.evalPy, false);
assert.equal(ompOn.snapshot.evalToolsEnabled, true);
const ompOff = patchOmpOrchestration({configText: ompOn.configText, patch: {mcpEvalNamespaces: false}});
assert.equal(ompOff.snapshot.enabled, false);
assert.match(ompOff.configText, /evalNamespaces: false/);
assert.equal(parseYamlBooleans("mcp:\n  # comment\n  shared: true\n  evalNamespaces: false\n").get("mcp.evalNamespaces"), false);
assert.equal(setYamlBoolean("mcp:\n  shared: true\n", "mcp.evalNamespaces", true), "mcp:\n  shared: true\n  evalNamespaces: true\n");
assert.equal(setYamlBoolean("mcp:\n    shared: true\n", "mcp.evalNamespaces", true), "mcp:\n    shared: true\n    evalNamespaces: true\n");
assert.throws(() => setYamlBoolean("mcp: true\n", "mcp.evalNamespaces", true), /已是标量/);

// OpenCode: the ordered permission list decides whether `execute` (code mode) exists.
const openCodeDenied = patchOpenCodeOrchestration({
  config: {permissions: [{action: "read", resource: "*", effect: "allow"}]},
  patch: {enabled: false},
});
assert.equal(openCodeDenied.snapshot.enabled, false);
assert.equal(openCodeCodeModeEnabled(openCodeDenied.config), false);
assert.deepEqual(openCodeDenied.config.permissions.at(-1), {action: "execute", resource: "*", effect: "deny"});
const openCodeAllowed = patchOpenCodeOrchestration({config: openCodeDenied.config, patch: {enabled: true}});
assert.equal(openCodeAllowed.snapshot.enabled, true);
assert.deepEqual(openCodeAllowed.config.permissions.at(-1), {action: "execute", resource: "*", effect: "allow"});
assert.equal(openCodeAllowed.config.permissions.filter(rule => rule.action === "execute").length, 1, "toggling must not stack duplicate execute rules");
assert.equal(openCodeCodeModeEnabled({permissions: [{action: "execute", resource: "*", effect: "deny"}, {action: "*", resource: "*", effect: "allow"}]}), true, "later allow rules win");

// File wrappers use caller-provided paths only.
const root = await fs.mkdtemp(path.join(os.tmpdir(), "tool-orchestration-"));
const piDir = path.join(root, "pi");
const ompFile = path.join(root, "omp", "config.yml");
const openCodeFile = path.join(root, "opencode", "opencode.json");
await fs.mkdir(piDir, {recursive: true});
await fs.mkdir(path.dirname(ompFile), {recursive: true});
await fs.mkdir(path.dirname(openCodeFile), {recursive: true});
await fs.writeFile(path.join(piDir, "settings.json"), JSON.stringify({lastChangelogVersion: "1.9.0"}) + "\n");
await fs.writeFile(path.join(piDir, "mcp.json"), JSON.stringify({autoEnableCodemode: false, mcpServers: {user: {command: "node"}}}) + "\n");
await fs.writeFile(ompFile, ompStart);
await fs.writeFile(openCodeFile, JSON.stringify({permissions: [{action: "read", resource: "*", effect: "allow"}], provider: {keep: {}}}));

const paths = {piSettingsFile: path.join(piDir, "settings.json"), piMcpFile: path.join(piDir, "mcp.json"), ompConfigFile: ompFile, openCodeConfigFile: openCodeFile};
const piSnapshot = await patchToolOrchestration({agentId: "pi", paths, patch: {enabled: true}});
assert.equal(piSnapshot.enabled, true);
assert.equal(piSnapshot.baseEngineId, "pi");
const piSaved = JSON.parse(await fs.readFile(paths.piSettingsFile, "utf8"));
assert.deepEqual(piSaved.defaultTools, ["+codemode"]);
assert.equal(piSaved.lastChangelogVersion, "1.9.0", "unrelated Pi settings survive");
const piMcp = JSON.parse(await fs.readFile(paths.piMcpFile, "utf8"));
assert.equal(piMcp.autoEnableCodemode, true);
assert.deepEqual(piMcp.mcpServers.user, {command: "node"}, "user MCP servers survive");

const ompSnapshot = await patchToolOrchestration({agentId: "omp", paths, patch: {enabled: true}});
assert.equal(ompSnapshot.enabled, true);
assert.match(await fs.readFile(ompFile, "utf8"), /evalNamespaces: true/);

const openCodeSnapshot = await patchToolOrchestration({agentId: "opencode", paths, patch: {enabled: false}});
assert.equal(openCodeSnapshot.agentId, "opencode2");
assert.equal(openCodeSnapshot.enabled, false);
const openCodeSaved = JSON.parse(await fs.readFile(openCodeFile, "utf8"));
assert.deepEqual(openCodeSaved.provider, {keep: {}}, "unrelated OpenCode config survives");

const readBack = await readToolOrchestration({agentId: "pi", paths});
assert.equal(readBack.enabled, true);
const unsupported = await readToolOrchestration({agentId: "claude", paths});
assert.equal(unsupported.supported, false);

await fs.rm(root, {recursive: true, force: true});
console.log("tool-orchestration-settings: ok");
