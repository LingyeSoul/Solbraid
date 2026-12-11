// Online marketplace and native agent settings for Pi, OMP and Claude Code.
//
// The module owns three concerns that the rest of the runtime must not
// duplicate:
//   1. market search for portable skills (GitHub SKILL.md), MCP servers
//      (official MCP registry) and agent plugin packages (npm / Claude
//      marketplace catalogs);
//   2. installing and removing native agent plugins through each agent's own
//      CLI, so the agents keep their own registries and trust rules;
//   3. reading and writing the default permission policy of Pi, OMP and
//      OpenCode in their native configuration files.
import fs from "node:fs/promises";
import {statSync} from "node:fs";
import path from "node:path";
import {execFile} from "node:child_process";
import {fileURLToPath} from "node:url";
import {randomUUID} from "node:crypto";
import {redactNetworkText} from "./download-network.mjs";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);
const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const HOME = process.env.HOME || "/home/agent";
const EXT_ROOT = path.join(HOME, ".galiais", "extensions");
const MARKET_DIR = path.join(EXT_ROOT, "market");
const CACHE_DIR = path.join(MARKET_DIR, "cache");
const PERMISSION_STATE_FILE = path.join(MARKET_DIR, "agent-permissions.json");
const BUILTIN_REGISTRY_FILE = path.join(THIS_DIR, "market-registry.json");
const REGISTRY_URL = "https://raw.githubusercontent.com/LingyeSoul/Solbraid/main/runtime/market-registry.json";
const NPM_SEARCH_URL = "https://registry.npmjs.org/-/v1/search";
const GITHUB_API = "https://api.github.com";
const GITHUB_RAW = "https://raw.githubusercontent.com";
const MARKET_CACHE_TTL_MS = 30 * 60 * 1000;
const SKILL_CACHE_TTL_MS = 12 * 60 * 60 * 1000;
const MAX_MARKET_ITEM_DESCRIPTION = 420;
const SAFE_ID = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;
const PLUGIN_NAME = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
const NPM_SPEC = /^npm:(?:@[a-z0-9][a-z0-9._-]*\/)?[a-z0-9][a-z0-9._-]*(?:@[A-Za-z0-9._~^+*-]+)?$/;
const REPO_SLUG = /^[A-Za-z0-9][A-Za-z0-9._-]*\/[A-Za-z0-9][A-Za-z0-9._-]*$/;
const PLUGIN_ID = /^[A-Za-z0-9@][A-Za-z0-9._@:/-]{0,199}$/;

const memoryCache = new Map();
let registryMemory = null;

function sanitizeId(raw) {
  const value = String(raw || "").trim().replace(/[^a-zA-Z0-9._-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 60);
  if (!value || !SAFE_ID.test(value)) throw new Error(`无效的扩展标识：${raw}`);
  return value;
}

function expandHome(raw) {
  const value = String(raw || "").trim();
  if (!value) return "";
  if (value === "~") return HOME;
  if (value.startsWith("~/")) return path.join(HOME, value.slice(2));
  return path.isAbsolute(value) ? value : path.resolve(HOME, value);
}

function cleanText(value, limit = MAX_MARKET_ITEM_DESCRIPTION) {
  return String(value || "").replace(/\s+/g, " ").trim().slice(0, limit);
}

function requireString(value, field) {
  if (typeof value !== "string" || !value.trim()) throw new Error(`缺少字段 ${field}`);
  return value.trim();
}

async function readJsonFile(file, fallback) {
  try {
    const raw = await fs.readFile(file, "utf8");
    if (!raw.trim()) return fallback;
    return JSON.parse(raw);
  } catch (error) {
    if (error?.code === "ENOENT") return fallback;
    throw new Error(`无法读取 ${file}：${error?.message || error}`, {cause: error});
  }
}

async function writeJsonAtomic(file, value, mode = 0o600) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = `${file}.${randomUUID()}.tmp`;
  await fs.writeFile(tmp, `${JSON.stringify(value, null, 2)}\n`, {mode});
  await fs.rename(tmp, file);
}

async function cacheFile(key) {
  return path.join(CACHE_DIR, `${sanitizeId(key)}.json`);
}

async function readTimedCache(key, ttlMs) {
  const cached = memoryCache.get(key);
  if (cached && Date.now() - cached.at < ttlMs) return cached.value;
  const value = await readJsonFile(await cacheFile(key), null).catch(() => null);
  if (value && typeof value === "object" && Number(value.at) > 0 && Date.now() - Number(value.at) < ttlMs) {
    memoryCache.set(key, {at: Number(value.at), value: value.value});
    return value.value;
  }
  return null;
}

async function writeTimedCache(key, value) {
  const at = Date.now();
  memoryCache.set(key, {at, value});
  await writeJsonAtomic(await cacheFile(key), {at, value}, 0o600).catch(() => {});
}

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function requestText(url, options = {}) {
  const timeoutMs = Number(options.timeoutMs) || 15_000;
  const retries = Number.isInteger(options.retries) ? options.retries : 2;
  const headers = {
    accept: "application/json, text/plain;q=0.9, */*;q=0.5",
    "user-agent": "Solbraid-Market/1.0",
    ...(options.headers || {}),
  };
  let lastError = null;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      const response = await fetch(url, {headers, signal: AbortSignal.timeout(timeoutMs)});
      const body = await response.text();
      if (!response.ok) {
        const snippet = cleanText(redactNetworkText(body), 300);
        throw new Error(`HTTP ${response.status} ${response.statusText}${snippet ? `：${snippet}` : ""}`);
      }
      return body;
    } catch (error) {
      lastError = error;
      if (attempt < retries) await sleep(400 * (attempt + 1));
    }
  }
  const reason = lastError?.cause?.code || lastError?.cause?.message || lastError?.message || String(lastError);
  throw new Error(`请求失败 ${url}：${reason}`, {cause: lastError});
}

async function requestJson(url, options = {}) {
  const body = await requestText(url, options);
  try {
    return JSON.parse(body);
  } catch (error) {
    throw new Error(`响应不是有效 JSON：${url}：${cleanText(body, 300)}`, {cause: error});
  }
}

// ── Market registry ───────────────────────────────────────────────────────

function parseRegistry(raw, origin) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw new Error(`${origin} 的目录格式无效`);
  const skills = [];
  for (const entry of Array.isArray(raw.skills) ? raw.skills : []) {
    if (!entry || typeof entry !== "object") continue;
    const repo = typeof entry.repo === "string" ? entry.repo.trim() : "";
    if (!REPO_SLUG.test(repo)) continue;
    const ref = cleanText(entry.ref || "main", 80) || "main";
    if (!/^[A-Za-z0-9._-]{1,80}$/.test(ref)) continue;
    const pathPrefix = String(entry.pathPrefix || "").replace(/^\/+|\/+$/g, "");
    const prefixSegments = pathPrefix ? pathPrefix.split("/") : [];
    if (prefixSegments.some(segment => !segment || segment === ".." || !/^[A-Za-z0-9._-]+$/.test(segment))) continue;
    skills.push({
      id: sanitizeId(entry.id || repo.replace("/", "-")),
      name: cleanText(entry.name || repo, 80),
      repo,
      ref,
      pathPrefix,
      summary: cleanText(entry.summary || ""),
    });
  }
  const pluginMarketplaces = [];
  for (const entry of Array.isArray(raw.pluginMarketplaces) ? raw.pluginMarketplaces : []) {
    if (!entry || typeof entry !== "object") continue;
    const repo = typeof entry.repo === "string" ? entry.repo.trim() : "";
    if (!REPO_SLUG.test(repo)) continue;
    const ref = cleanText(entry.ref || "main", 80) || "main";
    if (!/^[A-Za-z0-9._-]{1,80}$/.test(ref)) continue;
    const manifestPath = String(entry.manifestPath || ".claude-plugin/marketplace.json").replace(/^\/+/, "");
    if (manifestPath.split("/").some(segment => !segment || segment === ".." || !/^[A-Za-z0-9._-]+$/.test(segment))) continue;
    const agents = (Array.isArray(entry.agents) ? entry.agents : ["claude", "omp"])
      .map(value => String(value || "").trim().toLowerCase())
      .filter(value => value === "claude" || value === "omp");
    if (agents.length === 0) continue;
    pluginMarketplaces.push({
      id: sanitizeId(entry.id || repo.replace("/", "-")),
      name: cleanText(entry.name || repo, 80),
      repo,
      ref,
      manifestPath,
      agents: [...new Set(agents)],
    });
  }
  const featuredMcpQueries = (Array.isArray(raw.featuredMcpQueries) ? raw.featuredMcpQueries : [])
    .map(value => cleanText(value, 60))
    .filter(Boolean)
    .slice(0, 6);
  return {
    skills,
    pluginMarketplaces,
    npmPluginKeyword: cleanText(raw.npmPluginKeyword || "pi-package", 80),
    mcpRegistry: String(raw.mcpRegistry || "https://registry.modelcontextprotocol.io").replace(/\/+$/, ""),
    featuredMcpQueries,
  };
}

async function readMarketRegistry() {
  if (registryMemory && Date.now() - registryMemory.at < MARKET_CACHE_TTL_MS) return registryMemory.value;
  let warning = "";
  try {
    const remote = await requestJson(REGISTRY_URL, {timeoutMs: 10_000, retries: 1});
    const parsed = parseRegistry(remote, REGISTRY_URL);
    if (parsed.skills.length + parsed.pluginMarketplaces.length === 0) throw new Error("远程目录为空");
    const result = {registry: parsed, warning};
    registryMemory = {at: Date.now(), value: result};
    return result;
  } catch (error) {
    warning = `在线目录不可用，正在使用内置目录：${cleanText(error?.message || error, 200)}`;
  }
  const bundled = parseRegistry(await readJsonFile(BUILTIN_REGISTRY_FILE, null), BUILTIN_REGISTRY_FILE);
  return {registry: bundled, warning};
}

// ── Skills ────────────────────────────────────────────────────────────────

function parseSkillFrontmatter(rawText, fallbackName) {
  const text = String(rawText || "").replace(/\r\n/g, "\n");
  const match = /^---\n([\s\S]*?)\n---\n?([\s\S]*)$/.exec(text);
  let name = fallbackName;
  let description = "";
  if (match) {
    for (const line of match[1].split("\n")) {
      const index = line.indexOf(":");
      if (index <= 0) continue;
      const key = line.slice(0, index).trim().toLowerCase();
      const value = line.slice(index + 1).trim().replace(/^["']|["']$/g, "");
      if (key === "name" && value) name = value;
      if (key === "description" && value) description = value;
    }
  }
  return {name, description};
}

function githubTreeUrl(repo, ref) {
  return `${GITHUB_API}/repos/${repo}/git/trees/${encodeURIComponent(ref)}?recursive=1`;
}

function githubRawUrl(repo, ref, filePath) {
  const encoded = String(filePath).split("/").map(encodeURIComponent).join("/");
  return `${GITHUB_RAW}/${repo}/${encodeURIComponent(ref)}/${encoded}`;
}

async function loadRepoSkillIndex(source) {
  const cacheKey = `skills-${source.repo.replace("/", "-")}-${source.ref}`;
  const cached = await readTimedCache(cacheKey, SKILL_CACHE_TTL_MS);
  if (cached) return {skills: cached, warning: ""};

  const tree = await requestJson(githubTreeUrl(source.repo, source.ref), {timeoutMs: 20_000, retries: 1});
  if (!Array.isArray(tree?.tree)) throw new Error(`${source.repo} 的 GitHub 目录响应无效`);
  const prefix = source.pathPrefix ? `${source.pathPrefix.replace(/\/+$/, "")}/` : "";
  const paths = tree.tree
    .filter(entry => entry?.type === "blob" && typeof entry.path === "string")
    .map(entry => entry.path)
    .filter(file => (file === "SKILL.md" || file.endsWith("/SKILL.md")) && file.startsWith(prefix))
    .slice(0, 80);

  const skills = [];
  const failures = [];
  let cursor = 0;
  async function worker() {
    while (cursor < paths.length) {
      const filePath = paths[cursor++];
      const dir = filePath === "SKILL.md" ? "" : filePath.slice(0, -"/SKILL.md".length);
      const fallbackName = path.posix.basename(dir) || source.name;
      try {
        const raw = await requestText(githubRawUrl(source.repo, source.ref, filePath), {timeoutMs: 15_000, retries: 1});
        const parsed = parseSkillFrontmatter(raw, fallbackName);
        const name = cleanText(parsed.name || fallbackName, 80) || fallbackName;
        const skillId = sanitizeId(`${source.repo.split("/")[1] || "skill"}-${name}`);
        skills.push({
          id: `skill:${source.id}:${skillId}`,
          skillId,
          source: source.name,
          name,
          description: cleanText(parsed.description),
          repo: source.repo,
          ref: source.ref,
          path: dir,
          installUrl: dir
            ? `https://github.com/${source.repo}/tree/${source.ref}/${dir}`
            : `https://github.com/${source.repo}`,
          homepage: `https://github.com/${source.repo}`,
        });
      } catch (error) {
        failures.push(`${fallbackName}: ${cleanText(error?.message || error, 120)}`);
      }
    }
  }
  await Promise.all(Array.from({length: Math.min(10, paths.length)}, worker));
  if (skills.length === 0) throw new Error(`未能读取 ${source.repo} 的技能：${failures.slice(0, 2).join("；") || "仓库中没有 SKILL.md"}`);
  await writeTimedCache(cacheKey, skills);
  return {skills, warning: failures.length ? `${source.repo} 有 ${failures.length} 个技能读取失败` : ""};
}

async function searchSkills({query, limit}) {
  const {registry, warning} = await readMarketRegistry();
  const q = cleanText(query, 120).toLowerCase();
  const cap = Math.max(1, Math.min(80, Number(limit) || 40));
  const warnings = warning ? [warning] : [];
  const items = [];
  const sources = await Promise.allSettled(registry.skills.map(source => loadRepoSkillIndex(source)));
  sources.forEach((result, index) => {
    const source = registry.skills[index];
    if (result.status === "rejected") {
      warnings.push(`${source.name}：${cleanText(result.reason?.message || result.reason, 160)}`);
      return;
    }
    if (result.value.warning) warnings.push(result.value.warning);
    for (const skill of result.value.skills) {
      if (q && !`${skill.name} ${skill.description} ${skill.path} ${skill.source}`.toLowerCase().includes(q)) continue;
      items.push(skill);
    }
  });
  if (items.length === 0 && sources.length > 0 && sources.every(result => result.status === "rejected")) {
    throw new Error(`技能市场加载失败：${warnings.join("；")}`);
  }
  items.sort((left, right) => left.name.localeCompare(right.name));
  return {items: items.slice(0, cap), warning: warnings.join("；")};
}

// ── MCP registry ──────────────────────────────────────────────────────────

function remoteMcp(server) {
  const remotes = Array.isArray(server.remotes) ? server.remotes : [];
  const remote = remotes.find(entry => entry?.type === "streamable-http") || remotes.find(entry => entry?.type === "sse") || remotes[0];
  if (!remote || typeof remote.url !== "string" || !remote.url) return null;
  const headers = {};
  for (const entry of Array.isArray(remote.headers) ? remote.headers : []) {
    if (entry && typeof entry.name === "string" && typeof entry.value === "string") headers[entry.name] = entry.value;
  }
  return {transport: "http", url: remote.url, command: null, args: [], env: {}, secretEnvKeys: [], headers};
}

function packageMcp(server) {
  const packages = Array.isArray(server.packages) ? server.packages : [];
  const order = {npm: 0, pypi: 1, oci: 2};
  const pkg = packages
    .filter(entry => entry && typeof entry === "object" && typeof entry.identifier === "string")
    .sort((left, right) => (order[left.registryType] ?? 9) - (order[right.registryType] ?? 9))[0];
  if (!pkg) return null;
  const registryType = String(pkg.registryType || "").toLowerCase();
  const identifier = pkg.identifier;
  const version = typeof pkg.version === "string" ? pkg.version : "";
  const runtimeArgs = (Array.isArray(pkg.runtimeArguments) ? pkg.runtimeArguments : [])
    .filter(entry => entry?.type === "positional" && typeof entry.value === "string")
    .map(entry => entry.value);
  const packageArgs = (Array.isArray(pkg.packageArguments) ? pkg.packageArguments : [])
    .filter(entry => entry?.type === "positional" && typeof entry.value === "string")
    .map(entry => entry.value);
  let command = typeof pkg.runtimeHint === "string" && pkg.runtimeHint ? pkg.runtimeHint : "";
  let args = [];
  if (registryType === "npm") {
    command = command || "npx";
    const spec = version ? `${identifier}@${version}` : identifier;
    const runtime = runtimeArgs.length ? runtimeArgs : (command === "npx" ? ["-y"] : []);
    args = [...runtime.filter(value => value !== spec), spec, ...packageArgs];
  } else if (registryType === "pypi") {
    command = command || "uvx";
    const spec = version ? `${identifier}==${version}` : identifier;
    args = [...runtimeArgs, spec, ...packageArgs];
  } else if (registryType === "oci") {
    command = command || "docker";
    const image = version ? `${identifier}:${version}` : identifier;
    args = [...runtimeArgs, "run", "-i", "--rm", image, ...packageArgs];
  } else {
    return null;
  }
  const env = {};
  const secretEnvKeys = [];
  const requiredEnvKeys = [];
  for (const entry of Array.isArray(pkg.environmentVariables) ? pkg.environmentVariables : []) {
    if (!entry || typeof entry.name !== "string" || !entry.name) continue;
    if (typeof entry.default === "string") env[entry.name] = entry.default;
    if (entry.isSecret === true) secretEnvKeys.push(entry.name);
    if (entry.isRequired === true) requiredEnvKeys.push(entry.name);
  }
  return {transport: "stdio", url: null, command, args, env, secretEnvKeys, requiredEnvKeys, headers: {}};
}

function mcpListing(server) {
  const name = requireString(server.name, "server.name");
  const resolved = remoteMcp(server) || packageMcp(server);
  if (!resolved) return null;
  const serverId = `market-${sanitizeId(name.replace(/[^a-zA-Z0-9._-]+/g, "-"))}`;
  return {
    id: `mcp:${name}`,
    serverId,
    name: cleanText(server.title || name, 120) || name,
    packageName: name,
    description: cleanText(server.description),
    version: cleanText(server.version || "", 40),
    author: cleanText(name.split("/")[0] || "", 80),
    homepage: cleanText(server.websiteUrl || server.repository?.url || "", 300),
    transport: resolved.transport,
    command: resolved.command,
    args: resolved.args,
    url: resolved.url,
    env: resolved.env,
    secretEnvKeys: resolved.secretEnvKeys,
    requiredEnvKeys: resolved.requiredEnvKeys || [],
    headers: resolved.headers,
  };
}

async function fetchMcpServers({registry, query, limit, cursor}) {
  const params = new URLSearchParams({limit: String(limit)});
  if (query) params.set("search", query);
  if (cursor) params.set("cursor", String(cursor));
  const data = await requestJson(`${registry.mcpRegistry}/v0/servers?${params.toString()}`, {timeoutMs: 20_000, retries: 1});
  if (!Array.isArray(data?.servers)) throw new Error("MCP 注册表响应缺少 servers 数组");
  const items = [];
  for (const entry of data.servers) {
    const server = entry?.server;
    if (!server || typeof server !== "object") continue;
    const latest = entry?._meta?.["io.modelcontextprotocol.registry/official"]?.isLatest;
    if (latest === false) continue;
    if (typeof server.name !== "string") continue;
    const listing = mcpListing(server);
    if (listing) items.push(listing);
  }
  return {items, nextCursor: String(data?.metadata?.nextCursor || "")};
}

async function searchMcp({query, limit, cursor}) {
  const {registry, warning} = await readMarketRegistry();
  const cap = Math.max(1, Math.min(50, Number(limit) || 30));
  const q = cleanText(query, 120);
  const warnings = [];
  if (warning) warnings.push(warning);

  if (q || cursor || registry.featuredMcpQueries.length === 0) {
    const page = await fetchMcpServers({registry, query: q, limit: cap, cursor});
    return {items: page.items, nextCursor: page.nextCursor, warning: warnings.join("；")};
  }

  // An empty query would list the registry alphabetically; aggregate a few
  // curated searches instead so the market opens on useful servers.
  const seen = new Set();
  const items = [];
  const pages = await Promise.allSettled(
    registry.featuredMcpQueries.map(term => fetchMcpServers({registry, query: term, limit: 10, cursor: ""})),
  );
  pages.forEach((result, index) => {
    if (result.status === "rejected") {
      warnings.push(`${registry.featuredMcpQueries[index]}：${cleanText(result.reason?.message || result.reason, 160)}`);
      return;
    }
    for (const listing of result.value.items) {
      if (seen.has(listing.packageName)) continue;
      seen.add(listing.packageName);
      items.push(listing);
    }
  });
  if (items.length === 0 && pages.every(page => page.status === "rejected")) {
    throw new Error(`MCP 市场加载失败：${warnings.join("；")}`);
  }
  items.sort((left, right) => left.name.localeCompare(right.name));
  return {items: items.slice(0, cap), nextCursor: "", warning: warnings.join("；")};
}

// ── Agent plugins ─────────────────────────────────────────────────────────

function findOnPath(command, env) {
  const pathValue = String(env?.PATH || process.env.PATH || "");
  const dirs = [
    ...pathValue.split(":"),
    path.join(HOME, ".galiais", "npm-global", "bin"),
    path.join(HOME, ".local", "bin"),
    "/usr/local/bin",
    "/usr/bin",
    "/bin",
  ].filter(Boolean);
  for (const dir of dirs) {
    const candidate = path.join(dir, command);
    if (!candidate.startsWith("/")) continue;
    try {
      // Access is synchronous here because every call happens on a CLI
      // resolution path that immediately spawns the binary.
      const stat = statSync(candidate);
      if (stat.isFile() && (stat.mode & 0o111)) return candidate;
    } catch {
      // Ignore non-executable candidates.
    }
  }
  return "";
}

function agentBinary(agent, context) {
  if (agent === "claude" && context?.claudeBinary) return context.claudeBinary;
  const binary = findOnPath(agent === "opencode" ? "opencode" : agent, context?.env);
  if (!binary) throw new Error(`未找到 ${agent} 命令，请先在 Agent 管理中安装 ${agent}`);
  return binary;
}

function piAgentDir(env) {
  return expandHome(env?.PI_CODING_AGENT_DIR || process.env.PI_CODING_AGENT_DIR || "") || path.join(HOME, ".pi", "agent");
}

function ompRootDirs(env) {
  const configRoot = expandHome(env?.PI_CONFIG_DIR || process.env.PI_CONFIG_DIR || "") || path.join(HOME, ".omp");
  const dataHome = expandHome(env?.XDG_DATA_HOME || process.env.XDG_DATA_HOME || "");
  return {
    configRoot,
    marketplaceRegistries: [
      path.join(configRoot, "marketplaces.json"),
      path.join(dataHome || path.join(HOME, ".local", "share"), "omp", "marketplaces.json"),
    ],
  };
}

function openCodeConfigPath(env) {
  const configHome = expandHome(env?.XDG_CONFIG_HOME || process.env.XDG_CONFIG_HOME || "") || path.join(HOME, ".config");
  return path.join(configHome, "opencode", "opencode.json");
}

function piSettingsPath(env) {
  return path.join(piAgentDir(env), "settings.json");
}

async function runCommand(binary, args, options) {
  const env = options?.env || process.env;
  const timeout = Number(options?.timeoutMs) || 120_000;
  try {
    const {stdout, stderr} = await execFileAsync(binary, args, {
      timeout,
      maxBuffer: 16 * 1024 * 1024,
      env,
    });
    return {stdout: String(stdout || ""), stderr: String(stderr || "")};
  } catch (error) {
    const detail = [error?.stdout, error?.stderr].map(value => cleanText(redactNetworkText(value), 1200)).filter(Boolean).join("\n");
    throw new Error(`命令执行失败：${path.basename(binary)} ${args.join(" ")}${detail ? `\n${detail}` : `\n${error?.message || error}`}`, {cause: error});
  }
}

function piPackageSources(settings) {
  const raw = Array.isArray(settings?.packages) ? settings.packages : [];
  const sources = [];
  for (const entry of raw) {
    if (typeof entry === "string" && entry.trim()) sources.push(entry.trim());
    else if (entry && typeof entry === "object" && typeof entry.source === "string" && entry.source.trim()) sources.push(entry.source.trim());
  }
  return [...new Set(sources)];
}

function piPackageLabel(source) {
  return String(source || "").replace(/^npm:/, "").replace(/^git:/, "");
}

async function listAgentPlugins({agent, env, claudeBinary}) {
  const context = {env, claudeBinary};
  if (agent === "pi") {
    const settings = await readJsonFile(piSettingsPath(env), {});
    return piPackageSources(settings).map(source => ({
      id: source,
      name: piPackageLabel(source),
      version: "",
      enabled: true,
      source: "npm",
      description: "",
    }));
  }
  if (agent === "omp") {
    const binary = agentBinary("omp", context);
    const {stdout} = await runCommand(binary, ["plugin", "list", "--json"], {env, timeoutMs: 45_000});
    const parsed = JSON.parse(stdout.trim() || "{}");
    const entries = [];
    for (const plugin of Array.isArray(parsed.npm) ? parsed.npm : []) {
      if (!plugin || typeof plugin.name !== "string") continue;
      entries.push({
        id: plugin.name,
        name: plugin.name,
        version: cleanText(plugin.version || "", 40),
        enabled: plugin.enabled !== false,
        source: "npm",
        description: cleanText(plugin.manifest?.description || ""),
      });
    }
    for (const plugin of Array.isArray(parsed.marketplace) ? parsed.marketplace : []) {
      if (!plugin || typeof plugin.id !== "string") continue;
      entries.push({
        id: plugin.id,
        name: plugin.id,
        version: cleanText(plugin.entries?.[0]?.version || "", 40),
        enabled: plugin.shadowedBy ? false : true,
        source: "marketplace",
        description: "",
      });
    }
    return entries;
  }
  if (agent === "claude") {
    const binary = agentBinary("claude", context);
    const {stdout} = await runCommand(binary, ["plugin", "list", "--json"], {env, timeoutMs: 45_000});
    const parsed = JSON.parse(stdout.trim() || "[]");
    const entries = [];
    for (const plugin of Array.isArray(parsed) ? parsed : []) {
      if (!plugin || typeof plugin.id !== "string") continue;
      if (plugin.id.endsWith("@builtin")) continue;
      entries.push({
        id: plugin.id,
        name: cleanText(plugin.displayName || plugin.id, 120),
        version: cleanText(plugin.version || "", 40),
        enabled: plugin.enabled !== false,
        source: String(plugin.id).includes("@") ? "marketplace" : "npm",
        description: cleanText(plugin.summary || ""),
      });
    }
    return entries;
  }
  throw new Error(`不支持的插件目标：${agent}`);
}

function npmSearchText(keyword, query) {
  const q = cleanText(query, 80);
  return `${q ? `${q} ` : ""}keywords:${keyword}`;
}

async function searchPiPlugins({query, limit}) {
  const {registry, warning} = await readMarketRegistry();
  const cap = Math.max(1, Math.min(50, Number(limit) || 30));
  const params = new URLSearchParams({text: npmSearchText(registry.npmPluginKeyword, query), size: String(cap)});
  const data = await requestJson(`${NPM_SEARCH_URL}?${params.toString()}`, {timeoutMs: 20_000, retries: 1});
  const items = [];
  for (const entry of Array.isArray(data?.objects) ? data.objects : []) {
    const pkg = entry?.package;
    if (!pkg || typeof pkg.name !== "string") continue;
    items.push({
      id: `npm:${pkg.name}`,
      agent: "pi",
      name: pkg.name,
      description: cleanText(pkg.description),
      version: cleanText(pkg.version || "", 40),
      author: cleanText(pkg.publisher?.username || pkg.maintainers?.[0]?.username || "", 80),
      category: "",
      homepage: cleanText(pkg.links?.homepage || pkg.links?.repository || "", 300),
      package: `npm:${pkg.name}`,
      marketplace: "",
      marketplaceRepo: "",
      downloads: Number(entry?.downloads?.weekly) || 0,
    });
  }
  return {items, warning};
}

function marketplaceCacheKey(source) {
  return `marketplace-${source.id}-${source.ref}`;
}

async function loadMarketplaceCatalog(source) {
  const cacheKey = marketplaceCacheKey(source);
  const cached = await readTimedCache(cacheKey, MARKET_CACHE_TTL_MS);
  if (cached && Array.isArray(cached.plugins)) return cached;
  const url = githubRawUrl(source.repo, source.ref, source.manifestPath);
  const catalog = await requestJson(url, {timeoutMs: 20_000, retries: 1});
  if (!catalog || typeof catalog !== "object" || Array.isArray(catalog)) throw new Error(`${source.name} 的插件目录格式无效`);
  const catalogName = requireString(catalog.name, "marketplace.name");
  const plugins = [];
  for (const entry of Array.isArray(catalog.plugins) ? catalog.plugins : []) {
    if (!entry || typeof entry.name !== "string" || !entry.name.trim()) continue;
    plugins.push({
      name: entry.name.trim(),
      description: cleanText(entry.description),
      version: cleanText(entry.version || entry.source?.version || "", 40),
      author: cleanText(entry.author?.name || entry.owner?.name || "", 80),
      category: cleanText(entry.category || "", 60),
      homepage: cleanText(entry.homepage || entry.repository || "", 300),
      sourceUrl: cleanText(entry.source?.url || (typeof entry.source === "string" ? entry.source : ""), 300),
    });
  }
  const value = {
    name: catalogName,
    description: cleanText(catalog.description || catalog.metadata?.description || ""),
    repo: source.repo,
    ref: source.ref,
    plugins,
  };
  await writeTimedCache(cacheKey, value);
  return value;
}

async function searchMarketplacePlugins({agent, query, limit, env, claudeBinary}) {
  const {registry, warning} = await readMarketRegistry();
  const q = cleanText(query, 120).toLowerCase();
  const cap = Math.max(1, Math.min(120, Number(limit) || 60));
  const warnings = warning ? [warning] : [];
  let installed = new Set();
  try {
    installed = new Set((await listAgentPlugins({agent, env, claudeBinary})).map(entry => entry.id));
  } catch (error) {
    warnings.push(`已安装插件读取失败：${cleanText(error?.message || error, 160)}`);
  }
  const items = [];
  for (const source of registry.pluginMarketplaces) {
    if (!source.agents.includes(agent)) continue;
    try {
      const catalog = await loadMarketplaceCatalog(source);
      for (const plugin of catalog.plugins) {
        if (q && !`${plugin.name} ${plugin.description} ${plugin.category} ${catalog.name}`.toLowerCase().includes(q)) continue;
        const id = `${plugin.name}@${catalog.name}`;
        items.push({
          id,
          agent,
          name: plugin.name,
          description: plugin.description,
          version: plugin.version,
          author: plugin.author,
          category: plugin.category,
          homepage: plugin.homepage || plugin.sourceUrl,
          package: "",
          marketplace: catalog.name,
          marketplaceRepo: source.repo,
          sourceName: source.name,
          installed: installed.has(id),
        });
      }
    } catch (error) {
      warnings.push(`${source.name}：${cleanText(error?.message || error, 160)}`);
    }
  }
  items.sort((left, right) => left.name.localeCompare(right.name));
  return {items: items.slice(0, cap), warning: warnings.join("；")};
}

async function searchAgentPlugins({agent, query, limit, env, claudeBinary}) {
  const target = String(agent || "").trim().toLowerCase();
  if (target === "pi") return searchPiPlugins({query, limit});
  if (target === "omp" || target === "claude") return searchMarketplacePlugins({agent: target, query, limit, env, claudeBinary});
  throw new Error(`不支持的插件市场目标：${agent}`);
}

async function readOmpMarketplaceNames(env) {
  const {configRoot, marketplaceRegistries} = ompRootDirs(env);
  const names = new Set();
  for (const file of marketplaceRegistries) {
    const parsed = await readJsonFile(file, null);
    for (const entry of Array.isArray(parsed?.marketplaces) ? parsed.marketplaces : []) {
      if (entry && typeof entry.name === "string" && entry.name) names.add(entry.name);
    }
  }
  return names;
}

async function readClaudeMarketplaceNames(env, claudeBinary) {
  const binary = agentBinary("claude", {env, claudeBinary});
  const {stdout} = await runCommand(binary, ["plugin", "marketplace", "list", "--json"], {env, timeoutMs: 45_000});
  const parsed = JSON.parse(stdout.trim() || "[]");
  const names = new Set();
  for (const entry of Array.isArray(parsed) ? parsed : []) {
    if (entry && typeof entry.name === "string" && entry.name) names.add(entry.name);
  }
  return names;
}

async function installAgentPlugin({agent, listing, env, claudeBinary}) {
  const target = String(agent || "").trim().toLowerCase();
  if (!listing || typeof listing !== "object") throw new Error("缺少插件安装信息");
  const name = requireString(listing.name, "plugin.name");
  if (!PLUGIN_NAME.test(name)) throw new Error(`插件名称无效：${name}`);
  if (target === "pi") {
    const source = requireString(listing.package, "plugin.package");
    if (!NPM_SPEC.test(source)) throw new Error(`Pi 插件只支持 npm 包：${source}`);
    const binary = agentBinary("pi", {env});
    await runCommand(binary, ["install", source], {env, timeoutMs: 240_000});
  } else if (target === "omp") {
    const binary = agentBinary("omp", {env});
    const marketplace = typeof listing.marketplace === "string" ? listing.marketplace.trim() : "";
    const repo = typeof listing.marketplaceRepo === "string" ? listing.marketplaceRepo.trim() : "";
    if (marketplace && repo) {
      if (!PLUGIN_NAME.test(marketplace)) throw new Error(`插件市场名称无效：${marketplace}`);
      if (!REPO_SLUG.test(repo)) throw new Error(`插件市场仓库无效：${repo}`);
      const known = await readOmpMarketplaceNames(env);
      if (!known.has(marketplace)) {
        await runCommand(binary, ["plugin", "marketplace", "add", `https://github.com/${repo}.git`], {env, timeoutMs: 240_000});
      }
      await runCommand(binary, ["plugin", "install", `${name}@${marketplace}`], {env, timeoutMs: 240_000});
    } else {
      const source = requireString(listing.package, "plugin.package");
      if (!NPM_SPEC.test(source)) throw new Error(`OMP 插件只支持 npm 包或插件市场条目：${source}`);
      await runCommand(binary, ["plugin", "install", source], {env, timeoutMs: 240_000});
    }
  } else if (target === "claude") {
    const binary = agentBinary("claude", {env, claudeBinary});
    const marketplace = requireString(listing.marketplace, "plugin.marketplace");
    if (!PLUGIN_NAME.test(marketplace)) throw new Error(`插件市场名称无效：${marketplace}`);
    const repo = typeof listing.marketplaceRepo === "string" ? listing.marketplaceRepo.trim() : "";
    if (repo) {
      if (!REPO_SLUG.test(repo)) throw new Error(`插件市场仓库无效：${repo}`);
      const known = await readClaudeMarketplaceNames(env, claudeBinary);
      if (!known.has(marketplace)) {
        await runCommand(binary, ["plugin", "marketplace", "add", `https://github.com/${repo}.git`, "--json"], {env, timeoutMs: 300_000});
      }
    }
    await runCommand(binary, ["plugin", "install", "--json", "-y", `${name}@${marketplace}`], {env, timeoutMs: 240_000});
  } else {
    throw new Error(`不支持的插件目标：${agent}`);
  }
  return {ok: true, agent: target, installed: await listAgentPlugins({agent: target, env, claudeBinary})};
}

async function uninstallAgentPlugin({agent, id, env, claudeBinary}) {
  const target = String(agent || "").trim().toLowerCase();
  const pluginId = requireString(id, "plugin.id");
  if (!PLUGIN_ID.test(pluginId)) throw new Error(`插件标识无效：${pluginId}`);
  if (target === "pi") {
    const binary = agentBinary("pi", {env});
    await runCommand(binary, ["remove", pluginId], {env, timeoutMs: 120_000});
  } else if (target === "omp") {
    const binary = agentBinary("omp", {env});
    await runCommand(binary, ["plugin", "uninstall", "--json", pluginId], {env, timeoutMs: 120_000});
  } else if (target === "claude") {
    const binary = agentBinary("claude", {env, claudeBinary});
    await runCommand(binary, ["plugin", "uninstall", "--json", pluginId], {env, timeoutMs: 120_000});
  } else {
    throw new Error(`不支持的插件目标：${agent}`);
  }
  return {ok: true, agent: target, installed: await listAgentPlugins({agent: target, env, claudeBinary})};
}

// ── Default permissions ───────────────────────────────────────────────────

const OPENCODE_PRESETS = [
  {
    id: "strict",
    label: "只读",
    description: "只允许读取与搜索，禁止编辑文件和运行命令。",
    rules: [
      {action: "read", resource: "*", effect: "allow"},
      {action: "grep", resource: "*", effect: "allow"},
      {action: "glob", resource: "*", effect: "allow"},
      {action: "edit", resource: "*", effect: "deny"},
      {action: "shell", resource: "*", effect: "deny"},
      {action: "webfetch", resource: "*", effect: "ask"},
      {action: "websearch", resource: "*", effect: "allow"},
      {action: "skill", resource: "*", effect: "allow"},
      {action: "subagent", resource: "*", effect: "ask"},
    ],
  },
  {
    id: "standard",
    label: "标准",
    description: "允许编辑文件，运行命令与联网请求前询问。",
    rules: [
      {action: "read", resource: "*", effect: "allow"},
      {action: "grep", resource: "*", effect: "allow"},
      {action: "glob", resource: "*", effect: "allow"},
      {action: "edit", resource: "*", effect: "allow"},
      {action: "shell", resource: "*", effect: "ask"},
      {action: "webfetch", resource: "*", effect: "ask"},
      {action: "websearch", resource: "*", effect: "allow"},
      {action: "skill", resource: "*", effect: "allow"},
      {action: "subagent", resource: "*", effect: "ask"},
    ],
  },
  {
    id: "full",
    label: "完全信任",
    description: "自动放行编辑、命令与联网请求，仅保留危险规则由你维护。",
    rules: [
      {action: "read", resource: "*", effect: "allow"},
      {action: "grep", resource: "*", effect: "allow"},
      {action: "glob", resource: "*", effect: "allow"},
      {action: "edit", resource: "*", effect: "allow"},
      {action: "shell", resource: "*", effect: "allow"},
      {action: "webfetch", resource: "*", effect: "allow"},
      {action: "websearch", resource: "*", effect: "allow"},
      {action: "skill", resource: "*", effect: "allow"},
      {action: "subagent", resource: "*", effect: "allow"},
      {action: "external_directory", resource: "*", effect: "allow"},
    ],
  },
];

const PI_PRESETS = [
  {
    id: "strict",
    label: "只读",
    description: "只启用 read、grep、find、ls，禁止写入与执行命令。",
    tools: ["read", "grep", "find", "ls"],
  },
  {
    id: "standard",
    label: "标准",
    description: "启用读取、编辑、写入与 bash。",
    tools: ["read", "grep", "find", "ls", "edit", "write", "bash"],
  },
  {
    id: "full",
    label: "完全信任",
    description: "恢复 Pi 默认工具集。",
    tools: null,
  },
];

const OMP_PRESETS = [
  {id: "strict", label: "每次询问", description: "Always ask：只读工具外每次调用都等待确认。", mode: "always-ask"},
  {id: "standard", label: "记住授权", description: "Ask and remember：可记住单个文件或目录的授权。", mode: "always-ask-cached"},
  {id: "relaxed", label: "允许写入", description: "Write：自动放行读取与工作区写入，执行命令仍询问。", mode: "write"},
  {id: "full", label: "完全信任", description: "Yolo：自动放行全部工具层级，策略规则仍可拦截。", mode: "yolo"},
];

const OMP_MODE_TO_PRESET = {
  "always-ask": "strict",
  "always-ask-cached": "standard",
  write: "relaxed",
  yolo: "full",
};

function readPermissionState() {
  return readJsonFile(PERMISSION_STATE_FILE, {version: 1, agents: {}});
}

function writePermissionState(state) {
  return writeJsonAtomic(PERMISSION_STATE_FILE, state);
}

function normalizeRules(rules) {
  return (Array.isArray(rules) ? rules : []).map(rule => ({
    action: String(rule?.action || ""),
    resource: String(rule?.resource || ""),
    effect: String(rule?.effect || ""),
  }));
}

function sameRules(left, right) {
  return JSON.stringify(normalizeRules(left)) === JSON.stringify(normalizeRules(right));
}

function presetOptions(presets) {
  return presets.map(preset => ({id: preset.id, label: preset.label, description: preset.description}));
}

async function getOpenCodePermissions(env, state) {
  const file = openCodeConfigPath(env);
  const config = await readJsonFile(file, {});
  const rules = Array.isArray(config.permissions) ? config.permissions : null;
  let preset = "custom";
  let detail = rules ? "当前为自定义规则" : "未配置，OpenCode 默认逐项询问";
  if (rules) {
    const matched = OPENCODE_PRESETS.find(candidate => sameRules(rules, candidate.rules));
    if (matched) {
      preset = matched.id;
      detail = matched.description;
    }
  }
  return {
    agent: "opencode2",
    preset,
    effective: rules ? `${rules.length} 条规则` : "默认",
    detail,
    managed: Boolean(state.agents?.opencode2),
    options: presetOptions(OPENCODE_PRESETS),
  };
}

async function getPiPermissions(env, state) {
  const settings = await readJsonFile(piSettingsPath(env), {});
  const tools = Array.isArray(settings.defaultTools) ? settings.defaultTools.map(String) : null;
  let preset = "custom";
  let detail = "当前为自定义工具集";
  if (!tools) {
    preset = "full";
    detail = PI_PRESETS.find(item => item.id === "full")?.description || "";
  } else {
    const sorted = [...new Set(tools)].sort();
    const matched = PI_PRESETS.find(candidate => {
      if (!candidate.tools) return false;
      return JSON.stringify([...new Set(candidate.tools)].sort()) === JSON.stringify(sorted);
    });
    if (matched) {
      preset = matched.id;
      detail = matched.description;
    }
  }
  return {
    agent: "pi",
    preset,
    effective: tools ? tools.join(", ") : "Pi 默认工具集",
    detail,
    managed: Boolean(state.agents?.pi),
    options: presetOptions(PI_PRESETS),
  };
}

async function getOmpPermissions(env, state) {
  const binary = agentBinary("omp", {env});
  const {stdout} = await runCommand(binary, ["config", "get", "tools.approvalMode", "--json"], {env, timeoutMs: 30_000});
  let value = "yolo";
  try {
    const parsed = JSON.parse(stdout.trim() || "{}");
    if (typeof parsed.value === "string" && parsed.value) value = parsed.value;
  } catch (error) {
    throw new Error(`无法解析 OMP 权限配置：${cleanText(stdout, 300)}`, {cause: error});
  }
  const preset = OMP_MODE_TO_PRESET[value] || "custom";
  const matched = OMP_PRESETS.find(item => item.mode === value);
  return {
    agent: "omp",
    preset,
    effective: value,
    detail: matched?.description || "当前为 OMP 自定义审批模式",
    managed: Boolean(state.agents?.omp),
    options: presetOptions(OMP_PRESETS),
  };
}

async function getAgentPermissions({agent, env}) {
  const target = String(agent || "").trim().toLowerCase();
  const state = await readPermissionState();
  if (target === "opencode2" || target === "opencode") return {...await getOpenCodePermissions(env, state), agent: "opencode2"};
  if (target === "pi") return getPiPermissions(env, state);
  if (target === "omp") return getOmpPermissions(env, state);
  throw new Error(`该 Agent 不支持默认权限设置：${agent}`);
}

function findPreset(presets, preset) {
  const target = String(preset || "").trim().toLowerCase();
  const matched = presets.find(item => item.id === target);
  if (!matched) throw new Error(`未知的权限预设：${preset}`);
  return matched;
}

async function setOpenCodePermissions(env, preset) {
  const matched = findPreset(OPENCODE_PRESETS, preset);
  const file = openCodeConfigPath(env);
  const config = await readJsonFile(file, {});
  const state = await readPermissionState();
  if (!state.agents?.opencode2) {
    state.agents = {...state.agents, opencode2: {prior: Object.hasOwn(config, "permissions") ? config.permissions : null, appliedAt: Date.now()}};
    await writePermissionState(state);
  }
  config.permissions = matched.rules.map(rule => ({...rule}));
  await writeJsonAtomic(file, config, 0o600);
  return getOpenCodePermissions(env, await readPermissionState());
}

async function setPiPermissions(env, preset) {
  const matched = findPreset(PI_PRESETS, preset);
  const file = piSettingsPath(env);
  const settings = await readJsonFile(file, {});
  const state = await readPermissionState();
  if (!state.agents?.pi) {
    state.agents = {
      ...state.agents,
      pi: {
        prior: {
          defaultTools: Object.hasOwn(settings, "defaultTools") ? settings.defaultTools : null,
        },
        appliedAt: Date.now(),
      },
    };
    await writePermissionState(state);
  }
  if (matched.tools) settings.defaultTools = [...matched.tools];
  else delete settings.defaultTools;
  await writeJsonAtomic(file, settings, 0o600);
  return getPiPermissions(env, await readPermissionState());
}

async function setOmpPermissions(env, preset) {
  const matched = findPreset(OMP_PRESETS, preset);
  const binary = agentBinary("omp", {env});
  const current = await getOmpPermissions(env, await readPermissionState());
  const state = await readPermissionState();
  if (!state.agents?.omp) {
    state.agents = {...state.agents, omp: {prior: {approvalMode: current.effective}, appliedAt: Date.now()}};
    await writePermissionState(state);
  }
  await runCommand(binary, ["config", "set", "tools.approvalMode", matched.mode], {env, timeoutMs: 30_000});
  return getOmpPermissions(env, await readPermissionState());
}

async function setAgentPermissions({agent, preset, env}) {
  const target = String(agent || "").trim().toLowerCase();
  if (target === "opencode" || target === "opencode2") {
    const result = await setOpenCodePermissions(env, preset);
    return {...result, agent: "opencode2"};
  }
  if (target === "pi") return setPiPermissions(env, preset);
  if (target === "omp") return setOmpPermissions(env, preset);
  throw new Error(`该 Agent 不支持默认权限设置：${agent}`);
}

async function resetAgentPermissions({agent, env}) {
  const target = String(agent || "").trim().toLowerCase();
  const state = await readPermissionState();
  if (target === "opencode" || target === "opencode2") {
    const file = openCodeConfigPath(env);
    const config = await readJsonFile(file, {});
    const prior = state.agents?.opencode2?.prior;
    if (prior === undefined || prior === null) delete config.permissions;
    else config.permissions = prior;
    await writeJsonAtomic(file, config, 0o600);
    delete state.agents?.opencode2;
    await writePermissionState(state);
    return getOpenCodePermissions(env, state);
  }
  if (target === "pi") {
    const file = piSettingsPath(env);
    const settings = await readJsonFile(file, {});
    const prior = state.agents?.pi?.prior;
    if (prior && typeof prior === "object") {
      if (prior.defaultTools === null || prior.defaultTools === undefined) delete settings.defaultTools;
      else settings.defaultTools = prior.defaultTools;
    }
    await writeJsonAtomic(file, settings, 0o600);
    delete state.agents?.pi;
    await writePermissionState(state);
    return getPiPermissions(env, state);
  }
  if (target === "omp") {
    const binary = agentBinary("omp", {env});
    const prior = state.agents?.omp?.prior?.approvalMode;
    if (typeof prior === "string" && prior) {
      await runCommand(binary, ["config", "set", "tools.approvalMode", prior], {env, timeoutMs: 30_000});
    } else {
      await runCommand(binary, ["config", "reset", "tools.approvalMode"], {env, timeoutMs: 30_000});
    }
    delete state.agents?.omp;
    await writePermissionState(state);
    return getOmpPermissions(env, state);
  }
  throw new Error(`该 Agent 不支持默认权限设置：${agent}`);
}

// Exposed for tools/test-extension-market.mjs; the hub never calls this object.
export const marketInternals = {
  parseSkillFrontmatter,
  normalizeRules,
  mcpListing,
  OPENCODE_PRESETS,
  PI_PRESETS,
  OMP_PRESETS,
};

export {
  searchSkills,
  searchMcp,
  searchAgentPlugins,
  listAgentPlugins,
  installAgentPlugin,
  uninstallAgentPlugin,
  getAgentPermissions,
  setAgentPermissions,
  resetAgentPermissions,
};
