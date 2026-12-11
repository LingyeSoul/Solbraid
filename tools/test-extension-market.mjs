import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

// The module reads HOME when it is imported, so redirect it to a scratch
// directory before the dynamic import below.
const home = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-market-home-"));
const piAgentDir = path.join(home, "pi-agent");
process.env.HOME = home;
process.env.XDG_CONFIG_HOME = path.join(home, ".config");
process.env.PI_CODING_AGENT_DIR = piAgentDir;
delete process.env.PI_CONFIG_DIR;
delete process.env.OMP_PROFILE;

const market = await import(new URL(`../runtime/extension-market.mjs?market-test=${Date.now()}`, import.meta.url).href);
const {mcpListing, parseSkillFrontmatter, parseSkillsShPage, skillsShListing, marketSkillInstallId} = market.marketInternals;

const readJson = file => JSON.parse(fs.readFileSync(file, "utf8"));
const openCodeFile = path.join(home, ".config", "opencode", "opencode.json");
const piSettingsFile = path.join(piAgentDir, "settings.json");
const stateFile = path.join(home, ".galiais", "extensions", "market", "agent-permissions.json");

function seedOpenCode() {
  fs.mkdirSync(path.dirname(openCodeFile), {recursive: true});
  fs.writeFileSync(openCodeFile, `${JSON.stringify({provider: {demo: {models: {}}}}, null, 2)}\n`, "utf8");
}

function seedPi() {
  fs.mkdirSync(path.dirname(piSettingsFile), {recursive: true});
  fs.writeFileSync(piSettingsFile, `${JSON.stringify({
    lastChangelogVersion: "1.9.0",
    defaultTools: ["read"],
    defaultProjectTrust: "always",
  }, null, 2)}\n`, "utf8");
}

assert.equal(typeof mcpListing, "function", "mcpListing must be exposed to tests");

// ── MCP registry mapping ──────────────────────────────────────────────────

const npmListing = mcpListing({
  name: "com.example/demo",
  title: "Demo MCP",
  description: "A demo server",
  version: "1.2.0",
  packages: [{
    registryType: "npm",
    identifier: "demo-mcp",
    version: "1.2.0",
    runtimeHint: "npx",
    runtimeArguments: [{type: "positional", value: "-y"}],
    packageArguments: [{type: "positional", value: "--stdio"}],
    environmentVariables: [
      {name: "TOKEN", isSecret: true, isRequired: true},
      {name: "MODE", default: "fast"},
    ],
  }],
});
assert.equal(npmListing.serverId, "market-com.example-demo");
assert.equal(npmListing.name, "Demo MCP");
assert.equal(npmListing.transport, "stdio");
assert.equal(npmListing.command, "npx");
assert.deepEqual(npmListing.args, ["-y", "demo-mcp@1.2.0", "--stdio"]);
assert.deepEqual(npmListing.env, {MODE: "fast"});
assert.deepEqual(npmListing.secretEnvKeys, ["TOKEN"]);
assert.deepEqual(npmListing.requiredEnvKeys, ["TOKEN"]);

const remoteListing = mcpListing({
  name: "com.example/remote",
  remotes: [{type: "streamable-http", url: "https://example.com/mcp"}],
});
assert.equal(remoteListing.transport, "http");
assert.equal(remoteListing.url, "https://example.com/mcp");
assert.equal(remoteListing.command, null);

// ── skills.sh catalog parsing ────────────────────────────────────────────

const skillsShPayload = JSON.stringify([
  {source: "anthropics/skills", skillId: "pdf", name: "pdf", installs: 1200, isOfficial: true},
  {source: "openai/skills", skillId: "pdf", name: "pdf", installs: 300},
]);
const skillsShHtml = `<script>self.__next_f.push([1,"{\\"initialSkills\\":${skillsShPayload.replace(/"/g, '\\"')},\\"initialTotal\\":2}"])</script>`;
const skillsShPage = parseSkillsShPage(skillsShHtml);
assert.equal(skillsShPage.length, 2, "the embedded skills.sh list is read whole");
const skillsShItem = skillsShListing(skillsShPage[0]);
assert.equal(skillsShItem.sourceSkillId, "pdf");
assert.equal(skillsShItem.repo, "anthropics/skills");
assert.equal(skillsShItem.skillId, "anthropics-skills-pdf", "the installed id is unique to the repository");
assert.equal(skillsShItem.installUrl, "https://github.com/anthropics/skills");
assert.equal(skillsShListing(skillsShPage[1]).skillId, "openai-skills-pdf", "both repositories' pdf skills are listed");
const longRepo = "syncfusion/react-ui-components-skills";
const firstLongId = marketSkillInstallId(longRepo, "syncfusion-react-dropdown");
const secondLongId = marketSkillInstallId(longRepo, "syncfusion-react-rich-text-editor");
assert.notEqual(firstLongId, secondLongId, "long ids stay unique after the extension-length limit");
assert.ok(firstLongId.length <= 60 && secondLongId.length <= 60);

// ── Install argument validation ──────────────────────────────────────────

await assert.rejects(
  () => market.installAgentPlugin({agent: "pi", listing: {name: "--evil", package: "npm:x"}, env: process.env}),
  /插件名称无效/,
);
await assert.rejects(
  () => market.installAgentPlugin({agent: "pi", listing: {name: "ok", package: "git:evil"}, env: process.env}),
  /只支持 npm 包/,
);
await assert.rejects(
  () => market.installAgentPlugin({
    agent: "omp",
    listing: {name: "ok", marketplace: "mkt", marketplaceRepo: "../evil"},
    env: process.env,
  }),
  /插件市场仓库无效/,
);

// ── Skill frontmatter ────────────────────────────────────────────────────

const parsed = parseSkillFrontmatter("---\nname: demo\ndescription: hello world\n---\n\n# Body\n", "fallback");
assert.equal(parsed.name, "demo");
assert.equal(parsed.description, "hello world");
const parsedQuoted = parseSkillFrontmatter('---\nname: "demo"\ndescription: "Triggers include: retry"\n---\n\n# Body\n', "fallback");
assert.equal(parsedQuoted.name, "demo");
assert.equal(parsedQuoted.description, "Triggers include: retry");

// ── OpenCode default permissions ─────────────────────────────────────────

seedOpenCode();
let state = await market.getAgentPermissions({agent: "opencode2", env: process.env});
assert.equal(state.preset, "custom", "fresh OpenCode config has no policy");
state = await market.setAgentPermissions({agent: "opencode2", preset: "strict", env: process.env});
assert.equal(state.preset, "strict");
let config = readJson(openCodeFile);
assert.deepEqual(config.provider, {demo: {models: {}}}, "provider settings must survive");
assert.ok(config.permissions.some(rule => rule.action === "edit" && rule.effect === "deny"));
assert.ok(fs.existsSync(stateFile), "the prior policy must be remembered");

state = await market.resetAgentPermissions({agent: "opencode2", env: process.env});
assert.equal(state.preset, "custom");
config = readJson(openCodeFile);
assert.equal(Object.hasOwn(config, "permissions"), false, "reset must remove the managed field");
assert.deepEqual(config.provider, {demo: {models: {}}});

// ── Pi default permissions ───────────────────────────────────────────────

seedPi();
state = await market.getAgentPermissions({agent: "pi", env: process.env});
assert.equal(state.preset, "custom", "a hand-written tool list is a custom policy");
state = await market.setAgentPermissions({agent: "pi", preset: "standard", env: process.env});
assert.equal(state.preset, "standard");
let settings = readJson(piSettingsFile);
assert.deepEqual(settings.defaultTools, ["read", "grep", "find", "ls", "edit", "write", "bash"]);
assert.equal(settings.defaultProjectTrust, "always", "project trust is not part of the tool policy");
assert.equal(settings.lastChangelogVersion, "1.9.0");

state = await market.resetAgentPermissions({agent: "pi", env: process.env});
assert.equal(state.preset, "custom");
settings = readJson(piSettingsFile);
assert.deepEqual(settings.defaultTools, ["read"], "the original tool list must come back");
assert.equal(settings.defaultProjectTrust, "always");
assert.equal(settings.lastChangelogVersion, "1.9.0");

// ── Bundled market registry ──────────────────────────────────────────────

const registry = readJson(new URL("../runtime/market-registry.json", import.meta.url));
assert.ok(registry.skills.length >= 2, "the bundled registry needs skill sources");
assert.ok(registry.pluginMarketplaces.length >= 1, "the bundled registry needs plugin marketplaces");
assert.ok(registry.featuredMcpQueries.length >= 1, "the bundled registry needs featured MCP searches");
for (const source of registry.skills) {
  assert.match(source.repo, /^[\w.-]+\/[\w.-]+$/, "skill source repositories must be owner/name");
}
for (const marketplace of registry.pluginMarketplaces) {
  assert.match(marketplace.repo, /^[\w.-]+\/[\w.-]+$/, "marketplace repositories must be owner/name");
  assert.ok(marketplace.agents.every(agent => agent === "claude" || agent === "omp"));
}

fs.rmSync(home, {recursive: true, force: true});
console.log("extension market: ok");
