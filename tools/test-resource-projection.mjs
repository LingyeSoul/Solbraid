import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";

const ENV_KEYS = [
  "HOME",
  "SOLBRAID_BUILTIN_MCP_MODE",
  "PI_CODING_AGENT_DIR",
  "PI_CONFIG_DIR",
  "OMP_PROFILE",
  "PI_PROFILE",
  "XDG_CONFIG_HOME",
];
const previousEnv = Object.fromEntries(ENV_KEYS.map(key => [key, process.env[key]]));

const home = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-resource-home-"));
const project = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-resource-project-"));
const skillDir = path.join(home, "skills-src", "review");
fs.mkdirSync(skillDir, {recursive: true});
fs.writeFileSync(path.join(skillDir, "SKILL.md"), "---\nname: review\ndescription: 资源投影测试\n---\n\n# Review\n", "utf8");

process.env.HOME = home;
process.env.SOLBRAID_BUILTIN_MCP_MODE = "native";
delete process.env.PI_CODING_AGENT_DIR;
delete process.env.PI_CONFIG_DIR;
delete process.env.OMP_PROFILE;
delete process.env.PI_PROFILE;
delete process.env.XDG_CONFIG_HOME;

const ext = await import(new URL(`../runtime/extension-sync.mjs?resource-projection=${Date.now()}`, import.meta.url).href);
const read = file => fs.readFileSync(file, "utf8");
const includes = (file, marker) => assert.ok(read(file).includes(marker), `${file} must include ${marker}`);
const excludes = (file, marker) => assert.ok(!read(file).includes(marker), `${file} must not include ${marker}`);

const registry = {
  mcpServers: [],
  skills: [{
    id: "review",
    name: "review",
    description: "资源投影测试",
    dirPath: skillDir,
    enabled: true,
    targets: ["pi", "omp", "opencode"],
    scope: "global",
  }],
  plugins: [],
  instructions: [
    {id: "i-all", title: "全局", content: "GLOBAL_ALL_RULE", enabled: true, targets: ["all"], scope: "global", priority: 0},
    {id: "i-pi", title: "Pi 专属", content: "PI_ONLY_RULE", enabled: true, targets: ["pi"], scope: "global", priority: 1},
    {id: "i-omp", title: "OMP 专属", content: "OMP_ONLY_RULE", enabled: true, targets: ["omp"], scope: "global", priority: 2},
    {id: "i-oc", title: "OpenCode 别名", content: "OPENCODE_ALIAS_RULE", enabled: true, targets: ["opencode"], scope: "global", priority: 3},
    {id: "i-proj", title: "项目共享", content: "PROJECT_SHARED_RULE", enabled: true, targets: ["all"], scope: `project:${project}`, priority: 0},
    {id: "i-proj-pi", title: "项目 Pi", content: "PROJECT_PI_RULE", enabled: true, targets: ["pi"], scope: `project:${project}`, priority: 1},
  ],
  subagents: [
    {
      id: "reviewer-global",
      name: "reviewer-global",
      description: "全局只读审查",
      model: "anthropic/claude-sonnet-5-5#high",
      prompt: "只读审查并输出发现。",
      tools: ["Read", "Grep"],
      disallowedTools: ["Edit", "Bash"],
      maxTurns: 12,
      enabled: true,
      targets: ["omp", "opencode"],
      scope: "global",
    },
    {
      id: "reviewer-project",
      name: "reviewer-project",
      description: "项目审查",
      prompt: "审查当前项目。",
      enabled: true,
      targets: ["omp", "opencode"],
      scope: `project:${project}`,
    },
  ],
  hooks: [{
    id: "hk-all",
    name: "托管钩子",
    event: "PreToolUse",
    matcher: "Bash",
    command: "echo managed",
    timeoutSec: 15,
    enabled: true,
    targets: ["all"],
    scope: "global",
  }],
};

const stats = await ext.syncExtensions({registry, secrets: {}});
assert.equal(stats.ok, true);

const claudeMd = path.join(home, ".claude", "CLAUDE.md");
const codexMd = path.join(home, ".codex", "AGENTS.md");
const agyMd = path.join(home, ".gemini", "config", "GEMINI.md");
const openCodeMd = path.join(home, ".config", "opencode", "AGENTS.md");
const piMd = path.join(home, ".pi", "agent", "AGENTS.md");
const ompMd = path.join(home, ".omp", "agent", "AGENTS.md");

for (const file of [claudeMd, codexMd, agyMd, openCodeMd, piMd, ompMd]) includes(file, "GLOBAL_ALL_RULE");
excludes(claudeMd, "PI_ONLY_RULE");
excludes(codexMd, "OPENCODE_ALIAS_RULE");
excludes(agyMd, "OMP_ONLY_RULE");
includes(openCodeMd, "OPENCODE_ALIAS_RULE");
excludes(openCodeMd, "PI_ONLY_RULE");
includes(piMd, "PI_ONLY_RULE");
excludes(piMd, "OMP_ONLY_RULE");
includes(ompMd, "OMP_ONLY_RULE");
excludes(ompMd, "PI_ONLY_RULE");

const projectSharedMd = path.join(project, "AGENTS.md");
includes(projectSharedMd, "PROJECT_SHARED_RULE");
includes(projectSharedMd, "PROJECT_PI_RULE");
excludes(projectSharedMd, "GLOBAL_ALL_RULE");
includes(path.join(project, "CLAUDE.md"), "PROJECT_SHARED_RULE");
includes(path.join(project, "GEMINI.md"), "PROJECT_SHARED_RULE");
includes(path.join(project, ".omp", "AGENTS.md"), "PROJECT_SHARED_RULE");
excludes(path.join(project, ".omp", "AGENTS.md"), "PROJECT_PI_RULE");

const openCodeAgent = path.join(home, ".config", "opencode", "agents", "solbraid-reviewer-global.md");
const openCodeAgentMd = read(openCodeAgent);
assert.match(openCodeAgentMd, /mode: subagent/);
assert.match(openCodeAgentMd, /steps: 12/);
assert.match(openCodeAgentMd, /model: anthropic\/claude-sonnet-5-5#high/);
assert.match(openCodeAgentMd, /action: read/);
assert.match(openCodeAgentMd, /action: edit/);
assert.match(openCodeAgentMd, /action: shell/);
assert.match(openCodeAgentMd, /effect: deny/);

const ompAgent = path.join(home, ".omp", "agent", "agents", "solbraid-reviewer-global.md");
const ompAgentMd = read(ompAgent);
assert.match(ompAgentMd, /name: reviewer-global/);
assert.match(ompAgentMd, /tools: Read, Grep/);
assert.ok(!ompAgentMd.includes("disallowedTools"), "OMP has no disallowedTools frontmatter");

assert.ok(fs.existsSync(path.join(project, ".opencode", "agents", "solbraid-reviewer-project.md")), "project OpenCode subagent must be projected");
assert.ok(fs.existsSync(path.join(project, ".omp", "agents", "solbraid-reviewer-project.md")), "project OMP subagent must be projected");

const claudeHooks = JSON.parse(read(path.join(home, ".claude", "settings.json")));
assert.equal(claudeHooks.hooks.PreToolUse[0].hooks[0].command, "echo managed");
assert.equal(claudeHooks.hooks.PreToolUse[0].hooks[0].timeout, 15);
assert.ok(fs.existsSync(path.join(home, ".codex", "hooks.json")));
assert.ok(fs.existsSync(path.join(home, ".gemini", "config", "hooks.json")));
assert.ok(!fs.existsSync(path.join(home, ".pi", "agent", "hooks")), "Pi must not receive Claude-style shell hooks");
assert.ok(!fs.existsSync(path.join(home, ".omp", "agent", "hooks")), "OMP must not receive Claude-style shell hooks");

const sharedSkill = path.join(home, ".agents", "skills", "solbraid-review");
assert.equal(fs.lstatSync(sharedSkill).isSymbolicLink(), true, "shared skill must be a symlink");
assert.equal(fs.realpathSync(sharedSkill), fs.realpathSync(skillDir));
assert.ok(!fs.existsSync(path.join(home, ".claude", "skills", "solbraid-review")), "Pi/OMP/OpenCode-targeted skill must not leak into Claude");
assert.ok(!fs.existsSync(path.join(home, ".gemini", "config", "skills", "solbraid-review")), "Pi/OMP/OpenCode-targeted skill must not leak into Antigravity");

// Relocated directories must follow the native environment contracts.
const customPi = path.join(home, "custom-pi");
const customOmp = path.join(home, "custom-omp");
const xdg = path.join(home, "xdg");
process.env.PI_CODING_AGENT_DIR = customPi;
process.env.PI_CONFIG_DIR = customOmp;
process.env.OMP_PROFILE = "work";
process.env.XDG_CONFIG_HOME = xdg;
const relocated = structuredClone(registry);
relocated.instructions = [
  {id: "i-all", title: "全局", content: "RELOCATED_RULE", enabled: true, targets: ["pi", "omp", "opencode"], scope: "global", priority: 0},
];
relocated.subagents = [];
await ext.syncExtensions({registry: relocated, secrets: {}});
includes(path.join(customPi, "AGENTS.md"), "RELOCATED_RULE");
includes(path.join(customOmp, "profiles", "work", "agent", "AGENTS.md"), "RELOCATED_RULE");
includes(path.join(xdg, "opencode", "AGENTS.md"), "RELOCATED_RULE");

for (const key of ENV_KEYS) {
  if (previousEnv[key] === undefined) delete process.env[key];
  else process.env[key] = previousEnv[key];
}
fs.rmSync(home, {recursive: true, force: true});
fs.rmSync(project, {recursive: true, force: true});
console.log("resource-projection: ok");
