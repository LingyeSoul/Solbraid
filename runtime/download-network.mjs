import fs from "node:fs/promises";
import path from "node:path";
import {randomUUID} from "node:crypto";
import {execFile} from "node:child_process";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);

const configFile = home => path.join(home || process.env.HOME || "/home/agent", ".galiais", "download-network.json");
const PROXY_KEYS = ["HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy", "NPM_CONFIG_PROXY", "NPM_CONFIG_HTTPS_PROXY", "npm_config_proxy", "npm_config_https_proxy", "PIP_PROXY"];
const SOURCE_KEYS = ["NPM_CONFIG_REGISTRY", "npm_config_registry", "PIP_INDEX_URL", "UV_INDEX_URL", "UV_DEFAULT_INDEX"];

export function normalizeDownloadNetwork(raw = {}) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw new Error("下载网络配置无效");
  function address(value, label, schemes, proxy = false) {
    if (value === undefined || value === null || value === "") return "";
    if (typeof value !== "string") throw new Error(`${label}格式无效`);
    const text = value.trim();
    if (!text) return "";
    let url;
    try { url = new URL(text); } catch { throw new Error(`${label}格式无效`); }
    if (!schemes.includes(url.protocol) || !url.hostname || (url.port && Number(url.port) < 1) || url.search || url.hash || /[\s\x00-\x1f]/.test(text)) {
      throw new Error(`${label}的协议、主机或路径无效`);
    }
    if (proxy && url.pathname && url.pathname !== "/") throw new Error("代理地址不能包含路径");
    return url.toString().replace(/\/+$/, "");
  }
  const proxyMode = raw.proxyMode ?? "system";
  if (!["system", "manual", "none"].includes(proxyMode)) throw new Error("代理方式无效");
  if (raw.preferIpv4 !== undefined && typeof raw.preferIpv4 !== "boolean") throw new Error("IPv4 配置无效");
  const proxyUrl = address(raw.proxyUrl, "代理地址", ["http:", "https:", "socks5:", "socks5h:"], true);
  if (proxyMode === "manual" && !proxyUrl) throw new Error("请填写手动代理地址");
  return {
    npmRegistry: address(raw.npmRegistry, "npm 镜像地址", ["http:", "https:"]),
    pypiIndexUrl: address(raw.pypiIndexUrl, "Python 镜像地址", ["http:", "https:"]),
    githubMirrorPrefix: address(raw.githubMirrorPrefix, "GitHub 仓库镜像地址", ["http:", "https:"]),
    proxyMode,
    proxyUrl: proxyMode === "none" ? "" : proxyUrl,
    preferIpv4: raw.preferIpv4 === true,
  };
}

export async function readDownloadNetwork(home) {
  const CONFIG_FILE = configFile(home);
  let raw;
  try { raw = await fs.readFile(CONFIG_FILE, "utf8"); }
  catch (error) { if (error.code === "ENOENT") return normalizeDownloadNetwork(); throw error; }
  let parsed;
  try { parsed = JSON.parse(raw); } catch { throw new Error("下载网络配置损坏，请重新保存设置"); }
  return normalizeDownloadNetwork(parsed);
}

export async function saveDownloadNetwork(raw, home) {
  const CONFIG_FILE = configFile(home);
  const config = normalizeDownloadNetwork(raw);
  await fs.mkdir(path.dirname(CONFIG_FILE), {recursive: true});
  const tmp = `${CONFIG_FILE}.${randomUUID()}.tmp`;
  try {
    await fs.writeFile(tmp, JSON.stringify(config), {mode: 0o600, flag: "wx"});
    await fs.rename(tmp, CONFIG_FILE);
  } finally { await fs.rm(tmp, {force: true}); }
  return config;
}

/** 只投影网络相关变量；系统未提供代理时保留原环境中的设置。 */
export function downloadEnvironment(config, original = process.env) {
  const env = {};
  for (const key of [...PROXY_KEYS, ...SOURCE_KEYS]) {
    if (original[key] !== undefined) env[key] = PROXY_KEYS.includes(key) && !String(original[key]).trim() ? undefined : original[key];
  }
  const exclusions = new Set([...(original.NO_PROXY || "").split(","), ...(original.no_proxy || "").split(","), "127.0.0.1", "localhost", "::1"].map(s => s.trim()).filter(Boolean));
  env.NO_PROXY = env.no_proxy = [...exclusions].join(",");
  if (config.proxyMode === "manual" || config.proxyMode === "none" || (config.proxyMode === "system" && config.proxyUrl)) {
    for (const key of PROXY_KEYS) env[key] = config.proxyMode === "none" ? undefined : config.proxyUrl;
  }
  if (config.npmRegistry) env.NPM_CONFIG_REGISTRY = env.npm_config_registry = config.npmRegistry;
  if (config.pypiIndexUrl) {
    env.PIP_INDEX_URL = env.UV_INDEX_URL = env.UV_DEFAULT_INDEX = config.pypiIndexUrl;
  }
  if (config.preferIpv4) {
    const options = String(original.NODE_OPTIONS || "").trim();
    env.NODE_OPTIONS = options.includes("--dns-result-order=") ? options : `${options} --dns-result-order=ipv4first`.trim();
  }
  return env;
}

export function githubDownloadUrl(url, config) {
  return config?.githubMirrorPrefix && url.startsWith("https://github.com/")
    ? `${config.githubMirrorPrefix}/${url}` : url;
}

/** 生成去重后的候选下载 URL 列表：若配置了 GitHub 镜像则优先走镜像，失败自动回退直连与备用镜像。 */
export function downloadCandidateUrls(url, config = {}, fallbackUrls = []) {
  const out = [];
  const push = u => {
    const clean = String(u || "").trim();
    if (clean && !out.includes(clean)) out.push(clean);
  };
  const primary = String(url || "").trim();
  if (primary) {
    const mirrored = githubDownloadUrl(primary, config);
    push(mirrored);
    if (mirrored !== primary) push(primary);
  }
  for (const fb of Array.isArray(fallbackUrls) ? fallbackUrls : []) {
    const raw = String(fb || "").trim();
    if (!raw) continue;
    const mirrored = githubDownloadUrl(raw, config);
    push(mirrored);
    if (mirrored !== raw) push(raw);
  }
  return out;
}

export function redactNetworkText(value) {
  return String(value || "")
    .replace(/\x1b\[[0-9;]*[A-Za-z]/g, "")
    .replace(/(Bearer\s+)[^\s]+/gi, "$1[redacted]")
    .replace(/((?:api[_-]?key|token|password|authorization)\s*[=:]\s*)[^\s,;]+/gi, "$1[redacted]")
    .replace(/((?:https?|socks5h?):\/\/)[^\s/@]*@/gi, "$1[redacted]@");
}

/** Use the same transport for indexes, checksums and archives, including SOCKS and IPv4.
 * -q prevents a developer's ~/.curlrc from changing another user's install behavior.
 */
export function downloadCurlArgs(config = {}, {timeoutMs = 600_000, silent = true, resume = false, headerFile = ""} = {}) {
  return ["-q", "--fail", "--location", ...(silent ? ["--silent"] : []), "--show-error",
    "--proto", "=http,https", "--proto-redir", "=http,https",
    "--connect-timeout", "15", "--max-time", String(Math.ceil(timeoutMs / 1000)),
    "--speed-limit", "1024", "--speed-time", "45",
    "--retry", "2", "--retry-delay", "1", "--retry-max-time", String(Math.ceil(timeoutMs / 1000)),
    ...(resume ? ["--continue-at", "-"] : []),
    ...(headerFile ? ["--dump-header", headerFile] : []),
    ...(config.preferIpv4 ? ["--ipv4"] : [])];
}

export function aptDownloadArgs(config = {}) {
  const proxy = config.proxyMode === "none" ? "DIRECT" : (config.proxyUrl || "").replace(/^socks5:/, "socks5h:");
  return [...(config.preferIpv4 ? ["-o", "Acquire::ForceIPv4=true"] : []),
    ...(proxy ? ["-o", `Acquire::http::Proxy=${proxy}`, "-o", `Acquire::https::Proxy=${proxy}`] : [])];
}

export async function downloadText(url, {config = {}, env = process.env, signal, timeoutMs = 20_000, fallbackUrls = []} = {}) {
  signal?.throwIfAborted();
  const candidates = downloadCandidateUrls(url, config, fallbackUrls);
  let lastError = null;
  for (const candidate of candidates) {
    signal?.throwIfAborted();
    try {
      const {stdout} = await execFileAsync("curl", [
        ...downloadCurlArgs(config, {timeoutMs}), "--max-filesize", "33554432",
        "--user-agent", "Solbraid-Toolchain-Studio/3.0", "--url", candidate,
      ], {env: {...env, ...downloadEnvironment(config, env)}, signal, timeout: timeoutMs + 1500, maxBuffer: 32 * 1024 * 1024});
      return stdout;
    } catch (error) {
      signal?.throwIfAborted();
      lastError = error;
      if (error.code === "ENOENT") break;
    }
  }
  throw new Error(redactNetworkText(lastError?.code === "ENOENT" ? "缺少下载工具 curl，请修复本地运行环境" : lastError?.stderr || lastError?.message || "下载失败"));
}
