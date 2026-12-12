import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {syncPiMcpConfig} from "../runtime/extension-sync.mjs";

process.env.SOLBRAID_BUILTIN_MCP_MODE = "native";
const agentDir = fs.mkdtempSync(path.join(os.tmpdir(), "pi-mcp-agent-"));
const projectDir = fs.mkdtempSync(path.join(os.tmpdir(), "pi-mcp-project-"));
const otherDir = fs.mkdtempSync(path.join(os.tmpdir(), "pi-mcp-other-"));

const userMcp = {
  autoEnableCodemode: false,
  mcpServers: {
    user_server: {command: "node", args: ["user.mjs"]},
    solbraid_stale: {command: "node", args: ["stale.mjs"]},
  },
};
fs.writeFileSync(path.join(agentDir, "mcp.json"), JSON.stringify(userMcp, null, 2) + "\n");

const registry = {
  mcpServers: [
    {id: "stdio_demo", name: "Stdio Demo", transport: "stdio", command: "node", args: ["-e", "process.exit(0)"], env: {A: "1"}, secretEnvKeys: ["TOKEN"], targets: ["all"], enabled: true, scope: "global"},
    {id: "http_demo", name: "HTTP Demo", transport: "http", url: "https://example.com/mcp", headers: {X: "y"}, targets: ["pi"], enabled: true, scope: "global"},
    {id: "disabled_demo", name: "Disabled", transport: "stdio", command: "node", targets: ["all"], enabled: false, scope: "global"},
    {id: "other_agent", name: "Codex Only", transport: "stdio", command: "node", targets: ["codex"], enabled: true, scope: "global"},
    {id: "project_demo", name: "Project Demo", transport: "stdio", command: "node", args: [], targets: ["all"], enabled: true, scope: `project:${projectDir}`},
    {id: "elsewhere_demo", name: "Elsewhere", transport: "stdio", command: "node", targets: ["all"], enabled: true, scope: `project:${otherDir}`},
  ],
  skills: [],
  plugins: [],
  instructions: [],
  subagents: [],
  hooks: [],
};
const secrets = {stdio_demo: {TOKEN: "s3cr3t"}};

const first = await syncPiMcpConfig({
  registry,
  secrets,
  cwd: projectDir,
  agentDir,
  webSearchEnabled: true,
  webSearchConfig: {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"},
});
assert.equal(first.error, undefined);
assert.equal(first.changed, true);
const file = path.join(agentDir, "mcp.json");
let saved = JSON.parse(fs.readFileSync(file, "utf8"));
assert.equal(saved.autoEnableCodemode, false, "unrelated top-level Pi settings must survive");
assert.deepEqual(saved.mcpServers.user_server, {command: "node", args: ["user.mjs"]}, "user MCP servers must survive");
assert.equal(saved.mcpServers.solbraid_stale, undefined, "stale Solbraid entries must be pruned");
assert.equal(saved.mcpServers.solbraid_stdio_demo.command, "node");
assert.deepEqual(saved.mcpServers.solbraid_stdio_demo.args, ["-e", "process.exit(0)"]);
assert.equal(saved.mcpServers.solbraid_stdio_demo.env.A, "1");
assert.equal(saved.mcpServers.solbraid_stdio_demo.env.TOKEN, "s3cr3t", "secret env values must reach Pi's MCP process");
assert.equal(saved.mcpServers.solbraid_http_demo.url, "https://example.com/mcp");
assert.equal(saved.mcpServers.solbraid_http_demo.headers.X, "y");
assert.ok(saved.mcpServers.solbraid_project_demo, "MCP scoped to the session cwd must be projected");
assert.equal(saved.mcpServers.solbraid_elsewhere_demo, undefined, "MCP scoped to another project must not leak");
assert.equal(saved.mcpServers.solbraid_disabled_demo, undefined);
assert.equal(saved.mcpServers.solbraid_other_agent, undefined, "servers not targeting Pi must not be projected");

const web = saved.mcpServers.solbraid_web;
assert.ok(web, "web tools must be exposed to Pi when search is configured");
assert.equal(web.exposure, "direct", "Pi defaults MCP tools to codemode; web tools must be declared directly");
assert.equal(web.solbraidManaged, "web-tools", "the web entry needs a marker so it can be removed without touching user MCP");
assert.deepEqual(web.args, [fileURLToPath(new URL("../runtime/web-tools-mcp.mjs", import.meta.url))]);
assert.deepEqual(JSON.parse(web.env.SOLBRAID_WEB_SEARCH_CONFIG), {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"});

const second = await syncPiMcpConfig({
  registry,
  secrets,
  cwd: projectDir,
  agentDir,
  webSearchEnabled: true,
  webSearchConfig: {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"},
});
assert.equal(second.changed, false, "an unchanged registry must not rewrite Pi's mcp.json");

// Codemode on: managed MCP tools go through codemode exposure; web tools stay direct.
fs.writeFileSync(path.join(agentDir, "settings.json"), JSON.stringify({defaultTools: ["+codemode"]}, null, 2) + "\n");
const codemodeOn = await syncPiMcpConfig({registry, secrets, cwd: projectDir, agentDir, webSearchEnabled: true, webSearchConfig: {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"}});
assert.equal(codemodeOn.changed, true);
saved = JSON.parse(fs.readFileSync(file, "utf8"));
assert.equal(saved.mcpServers.solbraid_stdio_demo.exposure, "codemode", "codemode exposure must reach managed MCP servers");
assert.equal(saved.mcpServers.solbraid_web.exposure, "direct", "web tools must stay directly visible");
fs.writeFileSync(path.join(agentDir, "settings.json"), JSON.stringify({defaultTools: ["+bash"]}, null, 2) + "\n");
const codemodeOff = await syncPiMcpConfig({registry, secrets, cwd: projectDir, agentDir, webSearchEnabled: true, webSearchConfig: {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"}});
assert.equal(codemodeOff.changed, true);
saved = JSON.parse(fs.readFileSync(file, "utf8"));
assert.equal(saved.mcpServers.solbraid_stdio_demo.exposure, "direct", "disabling codemode restores direct exposure");

const disabled = await syncPiMcpConfig({registry, secrets, cwd: projectDir, agentDir, webSearchEnabled: false});
assert.equal(disabled.changed, true);
saved = JSON.parse(fs.readFileSync(file, "utf8"));
assert.equal(saved.mcpServers.solbraid_web, undefined, "turning web search off must remove the web tools");
assert.ok(saved.mcpServers.solbraid_stdio_demo, "registry servers stay while web tools are off");

const apiOff = await syncPiMcpConfig({registry, secrets, cwd: projectDir, agentDir, webSearchEnabled: true, webSearchConfig: null});
assert.equal(apiOff.changed, false, "already absent web tools stay absent");
assert.equal(JSON.parse(fs.readFileSync(file, "utf8")).mcpServers.solbraid_web, undefined);

// 用户自己注册了一个 id 为 web 的 MCP 时，托管网页工具让位到 solbraid_web_2，不能覆盖用户配置。
const collisionDir = fs.mkdtempSync(path.join(os.tmpdir(), "pi-mcp-collision-"));
const collisionRegistry = {
  mcpServers: [{id: "web", name: "User Web", transport: "stdio", command: "node", args: ["user-web.mjs"], scope: "global", targets: ["all"], enabled: true}],
  skills: [], plugins: [], instructions: [], subagents: [], hooks: [],
};
await syncPiMcpConfig({
  registry: collisionRegistry,
  secrets: {},
  agentDir: collisionDir,
  webSearchEnabled: true,
  webSearchConfig: {api: "tavily", url: "https://api.tavily.com/search", key: "search-key"},
});
const collisionFile = path.join(collisionDir, "mcp.json");
let collision = JSON.parse(fs.readFileSync(collisionFile, "utf8"));
assert.equal(collision.mcpServers.solbraid_web.command, "node", "a user MCP named web must not be overwritten");
assert.deepEqual(collision.mcpServers.solbraid_web.args, ["user-web.mjs"]);
assert.equal(collision.mcpServers.solbraid_web_2.solbraidManaged, "web-tools", "the web tools move to the next free name");
await syncPiMcpConfig({registry: collisionRegistry, secrets: {}, agentDir: collisionDir, webSearchEnabled: false});
collision = JSON.parse(fs.readFileSync(collisionFile, "utf8"));
assert.equal(collision.mcpServers.solbraid_web.command, "node", "disabling web tools must leave the user MCP alone");
assert.equal(collision.mcpServers.solbraid_web_2, undefined, "disabling web tools must remove the managed entry");

fs.rmSync(agentDir, {recursive: true, force: true});
fs.rmSync(projectDir, {recursive: true, force: true});
fs.rmSync(otherDir, {recursive: true, force: true});
fs.rmSync(collisionDir, {recursive: true, force: true});
console.log("pi-mcp-sync: ok");
