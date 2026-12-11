// 跨平台通用文件操作、Shell 执行与主机系统信息模块（Windows / macOS / Linux 共享，零外部依赖）
import fs from "node:fs/promises";
import os from "node:os";
import {createHash} from "node:crypto";
import path from "node:path";
import {spawn} from "node:child_process";

const MAX_READ_BYTES = 512 * 1024;
const MAX_TRANSFER_BYTES = 15 * 1024 * 1024;
const MAX_SHELL_OUTPUT = 64 * 1024;

const uploads = new Map();
async function discardUpload(upload) {
  clearTimeout(upload.timer);
  try {
    await upload.handle?.close();
    if (upload.handle) await fs.rm(upload.part, {force: true});
  } finally { uploads.delete(upload.id); }
}

async function writeUploadChunk(target, params) {
  const {transferId: id, totalSize, offset} = params;
  if (typeof id !== "string" || !/^[a-zA-Z0-9_-]{1,96}$/.test(id)) throw new Error("分片缺少有效 transferId");
  let upload = uploads.get(id);
  if (upload && (upload.busy || upload.target !== target)) throw new Error("上传标识冲突");
  if (!upload) {
    if (params.cancel) return {ok: true};
    if (offset !== 0 || !params.truncate) throw new Error("上传偏移无效");
    const part = path.join(path.dirname(target), ".solbraid-upload-" + id + ".part");
    if (path.basename(target).toLowerCase().startsWith(".solbraid-upload-")) throw new Error("临时文件名保留");
    upload = {id, target, part, totalSize, offset: 0, hash: createHash("sha256"), sha256: params.sha256};
    uploads.set(id, upload);
  }
  clearTimeout(upload.timer);
  upload.busy = true;
  try {
    if (params.cancel) { await discardUpload(upload); return {ok: true}; }
    const buf = Buffer.from(String(params.base64 || ""), "base64");
    const end = offset + buf.length;
    if (offset !== upload.offset || !Number.isSafeInteger(totalSize) || totalSize !== upload.totalSize ||
        totalSize > 256 * 1024 * 1024 || buf.length > 2 * 1024 * 1024 || end > totalSize ||
        (end === totalSize) !== (params.eof === true) || (!buf.length && !params.eof)) throw new Error("分片偏移或长度无效");
    if (!upload.handle) {
      await fs.mkdir(path.dirname(target), {recursive: true});
      upload.handle = await fs.open(upload.part, "wx", 0o600);
    }
    const {bytesWritten} = await upload.handle.write(buf, 0, buf.length, offset);
    if (bytesWritten !== buf.length) throw new Error("分片写入不完整");
    upload.offset = end;
    upload.hash.update(buf);
    if (params.eof) {
      const digest = upload.hash.digest("hex");
      if ([upload.sha256, params.sha256].some(hash => hash && digest !== hash.toLowerCase())) throw new Error("上传 SHA-256 不匹配");
      if ((await upload.handle.stat()).size !== totalSize) throw new Error("上传长度不匹配");
      await upload.handle.close();
      await fs.rename(upload.part, target);
      uploads.delete(id);
    } else {
      upload.timer = setTimeout(() => {
        upload.busy = true;
        discardUpload(upload).catch(() => {});
      }, 120_000);
      upload.timer.unref();
    }
    return {ok: true, path: target, offset, bytes: bytesWritten, eof: params.eof};
  } catch (error) {
    await discardUpload(upload);
    throw error;
  } finally { upload.busy = false; }
}

export function collectSystemInfo() {
  const cpus = os.cpus() || [];
  const ifaces = os.networkInterfaces() || {};
  const nets = [];
  for (const [name, addrs] of Object.entries(ifaces)) {
    for (const a of addrs || []) {
      if (a.internal || a.family !== "IPv4") continue;
      nets.push({name, address: a.address, mac: a.mac, netmask: a.netmask});
    }
  }
  return {
    hostname: os.hostname(),
    platform: process.platform,
    release: os.release(),
    arch: process.arch,
    user: os.userInfo().username,
    homeDir: os.homedir(),
    cpuModel: cpus[0]?.model || "",
    cpuCores: cpus.length,
    totalMemMB: Math.round(os.totalmem() / (1024 * 1024)),
    freeMemMB: Math.round(os.freemem() / (1024 * 1024)),
    uptimeSec: Math.round(os.uptime()),
    networks: nets,
    nodeVersion: process.version,
  };
}

export async function runShellCommand(params = {}) {
  const command = String(params.command || "").trim();
  if (!command) throw new Error("command 不能为空");
  const cwd = params.cwd ? path.resolve(String(params.cwd)) : os.homedir();
  const timeoutSec = Math.max(1, Math.min(180, Number(params.timeoutSec) || 30));
  const shellPref = String(params.shell || "auto").toLowerCase();

  let bin;
  let args;
  if (process.platform === "win32") {
    if (shellPref === "cmd") {
      bin = process.env.COMSPEC || "cmd.exe";
      args = ["/d", "/s", "/c", command];
    } else {
      bin = "powershell.exe";
      const wrapped = `[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; $OutputEncoding = [System.Text.Encoding]::UTF8; ${command}`;
      args = ["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", wrapped];
    }
  } else {
    if (shellPref === "zsh") { bin = "/bin/zsh"; args = ["-lc", command]; }
    else if (shellPref === "sh") { bin = "/bin/sh"; args = ["-lc", command]; }
    else { bin = "/bin/bash"; args = ["-lc", command]; }
  }

  const started = Date.now();
  return await new Promise(resolve => {
    let stdout = "";
    let stderr = "";
    let settled = false;
    const child = spawn(bin, args, {cwd, env: {...process.env, PYTHONUTF8: "1"}, stdio: ["ignore", "pipe", "pipe"], windowsHide: true});
    const finish = (exitCode, extraErr = "") => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      const errOut = extraErr ? `${stderr}${stderr ? "\n" : ""}${extraErr}` : stderr;
      resolve({
        ok: exitCode === 0,
        exitCode,
        shell: path.basename(bin),
        cwd,
        latencyMs: Date.now() - started,
        stdout,
        stderr: errOut,
      });
    };
    const timer = setTimeout(() => {
      try { child.kill("SIGKILL"); } catch {}
      finish(124, `命令执行超时 (${timeoutSec}s)`);
    }, timeoutSec * 1000);
    child.on("error", err => finish(-1, err.message));
    child.stdout.on("data", d => {
      if (stdout.length < MAX_SHELL_OUTPUT) stdout += d.toString("utf8");
    });
    child.stderr.on("data", d => {
      if (stderr.length < MAX_SHELL_OUTPUT) stderr += d.toString("utf8");
    });
    child.on("close", code => finish(typeof code === "number" ? code : -1));
  });
}

function isProtectedAgentConfigPath(targetPath) {
  const home = path.resolve(os.homedir());
  const cfgDir = path.resolve(home, ".solbraid-pc-agent");
  const abs = path.resolve(targetPath);
  const norm = p => (process.platform === "win32" ? p.toLowerCase() : p);
  const nAbs = norm(abs);
  const nCfg = norm(cfgDir);
  if (nAbs === nCfg || nAbs.startsWith(nCfg + path.sep)) return true;
  return false;
}

function isDangerousDeleteRoot(targetPath) {
  const abs = path.resolve(targetPath);
  const home = path.resolve(os.homedir());
  const root = path.parse(abs).root;
  const norm = p => (process.platform === "win32" ? p.toLowerCase() : p);
  return norm(abs) === norm(root) || norm(abs) === norm(home);
}

const filePolicies = new Map([
  ...["stat", "list", "read", "read_base64", "read_chunk", "search"].map(action => [action, {tier: "observe", highRisk: false}]),
  ...["write", "write_base64", "write_chunk"].map(action => [action, {tier: "operate", highRisk: false}]),
  ["delete", {tier: "admin", highRisk: true}],
]);

export function normalizeFileAction(value = "list") {
  const name = typeof value === "string" ? value.trim().toLowerCase() : "";
  const action = name === "rm" || name === "remove" ? "delete" : name === "write_chunk_atomic" ? "write_chunk" : name;
  if (!filePolicies.has(action)) throw Object.assign(new Error("未知文件操作"), {status: 400});
  return action;
}

export function fileActionPolicy(action) {
  return filePolicies.get(action);
}

export async function handleFilesAction(params = {}, act = normalizeFileAction(params.action)) {
  const rawPath = String(params.path || "~");
  const target = rawPath === "~" ? os.homedir()
    : rawPath.startsWith("~/") || rawPath.startsWith("~\\") ? path.resolve(os.homedir(), rawPath.slice(2))
    : path.resolve(rawPath);

  if (isProtectedAgentConfigPath(target)) {
    throw new Error("安全策略禁止通过文件接口读写或删除 PC Agent 受保护配置目录（~/.solbraid-pc-agent）");
  }
  if (act === "delete" && isDangerousDeleteRoot(target)) {
    throw new Error("安全策略禁止删除磁盘根目录或用户主目录");
  }

  if (act === "stat") {
    const st = await fs.stat(target);
    return {
      path: target,
      isDirectory: st.isDirectory(),
      isFile: st.isFile(),
      size: st.size,
      mtimeMs: Math.round(st.mtimeMs),
    };
  }

  if (act === "list") {
    const entries = await fs.readdir(target, {withFileTypes: true});
    const items = [];
    for (const e of entries.slice(0, 200)) {
      const full = path.join(target, e.name);
      const st = await fs.stat(full).catch(() => null);
      items.push({
        name: e.name,
        path: full,
        type: e.isDirectory() ? "dir" : e.isFile() ? "file" : "other",
        size: st?.size || 0,
        mtimeMs: st ? Math.round(st.mtimeMs) : 0,
      });
    }
    items.sort((a, b) => (a.type === b.type ? a.name.localeCompare(b.name) : a.type === "dir" ? -1 : 1));
    return {path: target, total: entries.length, truncated: entries.length > 200, items};
  }

  if (act === "read") {
    const maxBytes = Math.max(1024, Math.min(MAX_READ_BYTES, Number(params.maxBytes) || 131072));
    const st = await fs.stat(target);
    if (!st.isFile()) throw new Error(`目标不是普通文件：${target}`);
    const fh = await fs.open(target, "r");
    try {
      const len = Math.min(st.size, maxBytes);
      const buf = Buffer.alloc(len);
      await fh.read(buf, 0, len, 0);
      return {path: target, size: st.size, truncated: st.size > maxBytes, content: buf.toString("utf8")};
    } finally {
      await fh.close();
    }
  }

  if (act === "read_base64") {
    const st = await fs.stat(target);
    if (!st.isFile()) throw new Error(`目标不是普通文件：${target}`);
    if (st.size > MAX_TRANSFER_BYTES) throw new Error(`文件过大 (${st.size}B)，单次传输上限 15MB`);
    const buf = await fs.readFile(target);
    return {path: target, size: st.size, base64: buf.toString("base64")};
  }

  if (act === "read_chunk") {
    const st = await fs.stat(target);
    if (!st.isFile()) throw new Error(`目标不是普通文件：${target}`);
    const offset = Math.max(0, Math.floor(Number(params.offset) || 0));
    const reqLen = Math.max(1, Math.min(2 * 1024 * 1024, Math.floor(Number(params.length) || 512 * 1024)));
    if (offset >= st.size) return {path: target, offset, bytes: 0, totalSize: st.size, eof: true, base64: ""};
    const toRead = Math.min(reqLen, st.size - offset);
    const fh = await fs.open(target, "r");
    try {
      const buf = Buffer.allocUnsafe(toRead);
      const {bytesRead} = await fh.read(buf, 0, toRead, offset);
      return {
        path: target,
        offset,
        bytes: bytesRead,
        totalSize: st.size,
        eof: offset + bytesRead >= st.size,
        base64: buf.subarray(0, bytesRead).toString("base64"),
      };
    } finally {
      await fh.close();
    }
  }

  if (act === "write") {
    const content = String(params.content ?? "");
    await fs.mkdir(path.dirname(target), {recursive: true});
    await fs.writeFile(target, content, "utf8");
    return {ok: true, path: target, bytes: Buffer.byteLength(content, "utf8")};
  }

  if (act === "write_base64") {
    const buf = Buffer.from(String(params.base64 || ""), "base64");
    if (buf.length > MAX_TRANSFER_BYTES) throw new Error("单次写入文件上限 15MB");
    await fs.mkdir(path.dirname(target), {recursive: true});
    await fs.writeFile(target, buf);
    return {ok: true, path: target, bytes: buf.length};
  }

  if (act === "write_chunk") return writeUploadChunk(target, params);

  if (act === "delete") {
    await fs.rm(target, {recursive: true, force: false});
    return {ok: true, deleted: target};
  }

  if (act === "search") {
    const q = String(params.query || "").trim().toLowerCase();
    if (!q) throw new Error("search 需要提供 query 关键词");
    const hits = [];
    async function walk(dir, depth) {
      if (depth > 4 || hits.length >= 60) return;
      const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
      for (const e of entries) {
        if (hits.length >= 60) return;
        if (e.name === "node_modules" || e.name === ".git" || e.name === "$RECYCLE.BIN") continue;
        const full = path.join(dir, e.name);
        if (e.name.toLowerCase().includes(q)) {
          hits.push({path: full, type: e.isDirectory() ? "dir" : "file"});
        }
        if (e.isDirectory()) await walk(full, depth + 1);
      }
    }
    await walk(target, 0);
    return {root: target, query: params.query, hits};
  }

  throw new Error(`未知文件动作：${act}`);
}

/** 跨平台只读调试诊断动作（支持 Windows / macOS / Linux，受 observe 权限档位保护）。 */
export async function handleDebugAction(params = {}) {
  const act = String(params.action || "os_info").trim().toLowerCase();
  const plat = process.platform;
  if (act === "os_info") {
    const info = collectSystemInfo();
    const cmd = plat === "win32"
      ? "Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture,LastBootUpTime | Format-List; wsl -l -v 2>$null; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>$null"
      : plat === "darwin"
        ? "sw_vers && uname -m && pmset -g batt 2>/dev/null; xcode-select -p 2>/dev/null; brew --version 2>/dev/null | head -n 2"
        : "cat /etc/os-release 2>/dev/null | head -n 8; uname -a; df -h /; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>/dev/null || true";
    const r = await runShellCommand({command: cmd, timeoutMs: 10_000}).catch(() => ({stdout: ""}));
    return {
      ok: true,
      hostname: info.hostname,
      platform: plat,
      arch: process.arch,
      memTotalMb: Math.round(os.totalmem() / (1024 * 1024)),
      memUsedMb: Math.round((os.totalmem() - os.freemem()) / (1024 * 1024)),
      uptimeSec: Math.round(os.uptime()),
      summary: String(r.stdout || "").trim(),
    };
  }
  if (act === "logs") {
    const n = Math.min(Math.max(Number(params.lines) || 120, 20), 300);
    const src = String(params.source || "system").trim().toLowerCase();
    const cmd = plat === "win32"
      ? `Get-WinEvent -LogName ${src === "application" ? "Application" : "System"} -MaxEvents ${n} | ForEach-Object { $_.TimeCreated.ToString('MM-dd HH:mm:ss') + ' [' + $_.LevelDisplayName + '/' + $_.ProviderName + '] ' + ($_.Message -replace '\\r?\\n',' ') }`
      : plat === "darwin"
        ? `log show --last 10m --style compact 2>/dev/null | tail -n ${n}`
        : src === "dmesg"
          ? `dmesg 2>/dev/null | tail -n ${n}`
          : `journalctl -n ${n} --no-pager 2>/dev/null || tail -n ${n} /var/log/syslog 2>/dev/null`;
    const r = await runShellCommand({command: cmd, timeoutMs: 15_000});
    return {ok: true, source: src, text: String(r.stdout || "")};
  }
  if (act === "ports") {
    const cmd = plat === "win32" ? "netstat -ano" : plat === "darwin" ? "lsof -nP -iTCP -sTCP:LISTEN" : "ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null";
    const r = await runShellCommand({command: cmd, shell: plat === "win32" ? "cmd" : "sh", timeoutMs: 10_000});
    return {ok: true, platform: plat, raw: String(r.stdout || "")};
  }
  if (act === "services") {
    const cmd = plat === "win32"
      ? "Get-Service | Select-Object -First 80 | ForEach-Object { $_.Name + \"`t\" + $_.Status + \"`t\" + $_.StartType + \"`t\" + $_.DisplayName }"
      : plat === "darwin"
        ? "launchctl list | head -n 80"
        : "systemctl list-units --type=service --no-pager --no-legend 2>/dev/null | head -n 80";
    const r = await runShellCommand({command: cmd, timeoutMs: 10_000});
    return {ok: true, platform: plat, raw: String(r.stdout || "")};
  }
  if (act === "containers") {
    const cmd = plat === "win32"
      ? "docker ps -a --format \"{{.ID}}`t{{.Names}}`t{{.Image}}`t{{.Status}}`t{{.Ports}}\" 2>$null"
      : "docker ps -a --format '{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}' 2>/dev/null || podman ps -a --format '{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}' 2>/dev/null";
    const r = await runShellCommand({command: cmd, timeoutMs: 10_000}).catch(() => ({stdout: ""}));
    const containers = String(r.stdout || "").split("\n").map(line => line.replace(/\r$/, "").split("\t")).filter(p => p.length >= 4).map(p => ({
      id: p[0].trim(), name: p[1].trim(), image: p[2].trim(), status: p[3].trim(), ports: (p[4] || "").trim(),
    }));
    return {ok: true, containers};
  }
  throw new Error(`未知调试动作：${act}`);
}
