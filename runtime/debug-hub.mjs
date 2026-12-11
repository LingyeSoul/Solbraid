import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import net from "node:net";
import tls from "node:tls";
import dns from "node:dns/promises";
import {execFile} from "node:child_process";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);

function redactDebugText(raw, maxLen = 12_000) {
  let out = String(raw || "");
  out = out.replace(/-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----/g, "[REDACTED_PRIVATE_KEY]");
  out = out.replace(/(authorization\s*[:=]\s*bearer\s+|bearer\s+)([A-Za-z0-9._\-~+/=]{10,})/gi, "$1[REDACTED_TOKEN]");
  out = out.replace(/\b(sk-[A-Za-z0-9_\-]{12,}|sk-ant-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|gh[pousr]_[A-Za-z0-9]{16,})\b/g, (m) => `${m.slice(0, 4)}…[REDACTED]`);
  if (maxLen > 0 && out.length > maxLen) {
    out = out.slice(out.length - maxLen);
  }
  return out;
}

async function execQuiet(cmd, args, timeout = 8000) {
  try {
    const {stdout, stderr} = await execFileAsync(cmd, args, {timeout, maxBuffer: 2 * 1024 * 1024});
    return {ok: true, stdout: String(stdout || ""), stderr: String(stderr || "")};
  } catch (err) {
    return {ok: false, stdout: String(err?.stdout || ""), stderr: String(err?.stderr || err?.message || "")};
  }
}

async function readMemInfoMb() {
  try {
    const txt = await fs.readFile("/proc/meminfo", "utf8");
    const pick = (key) => {
      const m = txt.match(new RegExp(`^${key}:\\s+(\\d+)`, "m"));
      return m ? Math.round(Number(m[1]) / 1024) : 0;
    };
    const total = pick("MemTotal");
    const avail = pick("MemAvailable") || pick("MemFree");
    return {memTotalMb: total, memUsedMb: Math.max(0, total - avail)};
  } catch {
    const total = Math.round(os.totalmem() / (1024 * 1024));
    const free = Math.round(os.freemem() / (1024 * 1024));
    return {memTotalMb: total, memUsedMb: Math.max(0, total - free)};
  }
}

async function buildSocketInodeMap() {
  const map = new Map(); // inode -> {pid, name}
  let entries = [];
  try { entries = await fs.readdir("/proc"); } catch { return map; }
  for (const name of entries) {
    if (!/^\d+$/.test(name)) continue;
    const pid = Number(name);
    let comm = "";
    try { comm = (await fs.readFile(`/proc/${pid}/comm`, "utf8")).trim(); } catch { continue; }
    let fds = [];
    try { fds = await fs.readdir(`/proc/${pid}/fd`); } catch { continue; }
    for (const fd of fds) {
      try {
        const link = await fs.readlink(`/proc/${pid}/fd/${fd}`);
        const m = link.match(/^socket:\[(\d+)\]$/);
        if (m) map.set(m[1], {pid, name: comm});
      } catch {}
    }
  }
  return map;
}

function decodeIpv4Hex(hex) {
  if (!/^[0-9A-Fa-f]{8}$/.test(hex)) return "0.0.0.0";
  const b3 = parseInt(hex.slice(0, 2), 16);
  const b2 = parseInt(hex.slice(2, 4), 16);
  const b1 = parseInt(hex.slice(4, 6), 16);
  const b0 = parseInt(hex.slice(6, 8), 16);
  return `${b0}.${b1}.${b2}.${b3}`;
}

export function decodeIpv6Hex(hex) {
  if (!/^[0-9a-f]{32}$/i.test(hex)) return null;
  const bytes = Buffer.from(hex, "hex").swap32();
  const networkHex = bytes.toString("hex");
  if (networkHex.startsWith("00000000000000000000ffff")) {
    return "::ffff:" + bytes.subarray(12).join(".");
  }
  // URL serializes IPv6 using the longest run of zero groups.
  const groups = networkHex.match(/.{4}/g);
  return new URL(`http://[${groups.join(":")}]/`).hostname.slice(1, -1);
}

export function createDebugHub({home}) {
  async function getMetrics() {
    const {memTotalMb, memUsedMb} = await readMemInfoMb();
    const loads = os.loadavg();
    let diskFreeGb = 0;
    let diskTotalGb = 0;
    const df = await execQuiet("df", ["-k", home || "/"]);
    if (df.ok) {
      const cols = df.stdout.trim().split("\n").pop()?.trim().split(/\s+/) || [];
      if (cols.length >= 4) {
        diskTotalGb = Number(cols[1]) / (1024 * 1024);
        diskFreeGb = Number(cols[3]) / (1024 * 1024);
      }
    }
    let procCount = 0;
    try {
      const dirs = await fs.readdir("/proc");
      procCount = dirs.filter((d) => /^\d+$/.test(d)).length;
    } catch {}
    let osRelease = `${os.type()} ${os.release()}`;
    try {
      const rel = await fs.readFile("/etc/os-release", "utf8");
      const m = rel.match(/^PRETTY_NAME="([^"]+)"/m);
      if (m) osRelease = m[1];
    } catch {}
    return {
      ok: true,
      load1: Number((loads[0] || 0).toFixed(2)),
      load5: Number((loads[1] || 0).toFixed(2)),
      memTotalMb,
      memUsedMb,
      diskFreeGb: Number(diskFreeGb.toFixed(2)),
      diskTotalGb: Number(diskTotalGb.toFixed(2)),
      hubHeapMb: Math.round(process.memoryUsage().rss / (1024 * 1024)),
      processCount: procCount,
      uptimeSec: Math.round(os.uptime()),
      kernel: `${os.release()} (${os.arch()})`,
      mode: process.env.PROOT_TMP_DIR ? "proot" : "root",
      osRelease,
    };
  }

  async function listProcesses({query = "", limit = 80} = {}) {
    const res = await execQuiet("ps", ["-eo", "pid,ppid,user,%cpu,rss,comm,args", "--sort=-rss"]);
    const raw = res.stdout || (await execQuiet("ps", ["-eo", "pid,ppid,user,%cpu,rss,comm,args"])).stdout;
    const q = String(query || "").trim().toLowerCase();
    const out = [];
    for (const line of raw.split("\n").slice(1)) {
      const t = line.trim();
      if (!t) continue;
      const m = t.match(/^(\d+)\s+(\d+)\s+(\S+)\s+([\d.]+)\s+(\d+)\s+(\S+)\s*(.*)$/);
      if (!m) continue;
      const item = {
        pid: Number(m[1]),
        ppid: Number(m[2]),
        user: m[3],
        cpu: Number(m[4]) || 0,
        memMb: Number((Number(m[5]) / 1024).toFixed(1)),
        name: m[6],
        command: redactDebugText(m[7] || m[6], 240),
      };
      if (q && !item.name.toLowerCase().includes(q) && !item.command.toLowerCase().includes(q) && String(item.pid) !== q) {
        continue;
      }
      out.push(item);
      if (out.length >= Math.min(Math.max(Number(limit) || 80, 10), 200)) break;
    }
    return {ok: true, processes: out};
  }

  async function listPorts() {
    const inodeMap = await buildSocketInodeMap();
    const ports = [];
    const seen = new Set();
    for (const [file, proto, isV6] of [
      ["/proc/net/tcp", "tcp", false],
      ["/proc/net/tcp6", "tcp6", true],
    ]) {
      let text = "";
      try { text = await fs.readFile(file, "utf8"); } catch { continue; }
      for (const line of text.trim().split("\n").slice(1)) {
        const cols = line.trim().split(/\s+/);
        if (cols.length < 10 || cols[3] !== "0A") continue;
        const [addrHex, portHex] = cols[1].split(":");
        const port = parseInt(portHex, 16);
        if (!Number.isFinite(port) || port <= 0) continue;
        const addr = isV6 ? decodeIpv6Hex(addrHex) : decodeIpv4Hex(addrHex);
        if (!addr) continue;
        const owner = inodeMap.get(cols[9]) || null;
        const key = `${proto}:${addr}:${port}:${owner?.pid || 0}`;
        if (seen.has(key)) continue;
        seen.add(key);
        ports.push({
          protocol: proto,
          address: addr,
          port,
          state: "LISTEN",
          pid: owner?.pid || 0,
          processName: owner?.name || "",
        });
      }
    }
    ports.sort((a, b) => a.port - b.port);
    return {ok: true, ports};
  }

  async function readLogs({source = "agent-hub", lines = 200} = {}) {
    const n = Math.trunc(Math.min(Math.max(Number(lines) || 200, 20), 500));
    const logDirs = [path.join(home, ".galiais", "logs"), "/tmp"];
    const nameMap = {
      "agent-hub": ["agent-hub.log", "solbraid-hub.log"],
      "gateway": ["provider-gateway.log", "gateway.log"],
      "self-build": ["self-build.log", "self-update-watchdog.log"],
      "plugin": ["plugin-kernel.log", "plugin-worker.log"],
    };
    const candidates = nameMap[source] || [`${source}.log`];
    for (const dir of logDirs) {
      for (const file of candidates) {
        const full = path.join(dir, file);
        try {
          const handle = await fs.open(full, "r");
          try {
            let end = (await handle.stat()).size;
            const floor = Math.max(0, end - 512 * 1024);
            const chunks = [];
            let breaks = 0;
            while (end > floor && breaks < n) {
              const start = Math.max(floor, end - 16 * 1024);
              const chunk = Buffer.alloc(end - start);
              const {bytesRead} = await handle.read(chunk, 0, chunk.length, start);
              const data = chunk.subarray(0, bytesRead);
              if (chunks.length === 0 && data.at(-1) === 10) breaks--;
              for (const byte of data) if (byte === 10) breaks++;
              chunks.push(data);
              end = start;
            }
            const content = Buffer.concat(chunks.reverse()).toString("utf8");
            const terminated = content.endsWith("\n");
            const lines = (terminated ? content.slice(0, -1) : content).split("\n");
            const tail = lines.slice(-n).join("\n") + (terminated ? "\n" : "");
            return {ok: true, path: full, text: redactDebugText(tail, 16_000)};
          } finally {
            await handle.close();
          }
        } catch {}
      }
    }
    // 列出目录下实际存在的日志文件便于排查
    const found = [];
    for (const dir of logDirs) {
      try {
        const items = await fs.readdir(dir);
        for (const f of items) {
          if (f.endsWith(".log")) found.push(path.join(dir, f));
        }
      } catch {}
    }
    return {
      ok: true,
      path: "",
      text: found.length > 0
        ? `未找到 ${source} 对应日志文件，当前可用日志：\n${found.join("\n")}`
        : `当前未检测到 ${source} 落盘日志（Node 进程运行正常，PID=${process.pid}）`,
    };
  }

  async function networkProbe(params) {
    const started = Date.now();
    const executedOn = `机内 Linux · ${os.hostname()}`;
    try {
      return {...await runNetworkProbe(params), executedOn};
    } catch (error) {
      return {ok: false, executedOn, totalMs: Date.now() - started, summary: error.message};
    }
  }

  async function runNetworkProbe({mode = "http", target = "", method = "GET"} = {}) {
    const t0 = Date.now();
    const raw = String(target || "").trim();
    if (!raw) throw new Error("缺少目标地址");
    if (mode === "dns") {
      const host = raw.replace(/^https?:\/\//i, "").split("/")[0].split(":")[0];
      const addrs = await dns.lookup(host, {all: true});
      const totalMs = Date.now() - t0;
      return {
        ok: addrs.length > 0,
        totalMs,
        dnsMs: totalMs,
        summary: `解析 ${addrs.length} 条 · ${totalMs}ms`,
        details: addrs.map((a) => `${a.address} (IPv${a.family})`).join("\n"),
      };
    }
    if (mode === "tcp" || mode === "tls") {
      const clean = raw.replace(/^https?:\/\//i, "").split("/")[0];
      const idx = clean.lastIndexOf(":");
      const host = idx > 0 ? clean.slice(0, idx) : clean;
      const port = idx > 0 ? Number(clean.slice(idx + 1)) || 443 : 443;
      const d0 = Date.now();
      const resolved = await dns.lookup(host);
      const dnsMs = Date.now() - d0;
      if (mode === "tcp") {
        const c0 = Date.now();
        await new Promise((resolve, reject) => {
          const sock = net.createConnection({host: resolved.address, port, timeout: 5000}, () => {
            sock.destroy();
            resolve();
          });
          sock.once("timeout", () => { sock.destroy(); reject(new Error("TCP 连接超时")); });
          sock.once("error", reject);
        });
        const tcpMs = Date.now() - c0;
        const totalMs = Date.now() - t0;
        return {
          ok: true,
          totalMs,
          dnsMs,
          tcpMs,
          summary: `连通 ${resolved.address}:${port} · TCP ${tcpMs}ms`,
          details: `IP: ${resolved.address}\nDNS: ${dnsMs}ms\nTCP: ${tcpMs}ms`,
        };
      }
      const c0 = Date.now();
      const info = await new Promise((resolve, reject) => {
        const sock = tls.connect({host: resolved.address, port, servername: host, timeout: 5000}, () => {
          const cert = sock.getPeerCertificate();
          const proto = sock.getProtocol();
          const cipher = sock.getCipher()?.name || "";
          sock.destroy();
          resolve({cert, proto, cipher});
        });
        sock.once("timeout", () => { sock.destroy(); reject(new Error("TLS 握手超时")); });
        sock.once("error", reject);
      });
      const tlsMs = Date.now() - c0;
      const totalMs = Date.now() - t0;
      const certSummary = `Subject: ${info.cert?.subject?.CN || "-"}\nIssuer: ${info.cert?.issuer?.CN || "-"}\nValid: ${info.cert?.valid_from || "-"} ~ ${info.cert?.valid_to || "-"}\nProtocol: ${info.proto} (${info.cipher})`;
      return {
        ok: true,
        totalMs,
        dnsMs,
        tlsMs,
        summary: `${info.proto} · TLS ${tlsMs}ms`,
        details: certSummary,
        certSummary,
      };
    }
    const url = /^https?:\/\//i.test(raw) ? raw : `https://${raw}`;
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 8000);
    try {
      const res = await fetch(url, {method: String(method || "GET").toUpperCase(), signal: ctrl.signal});
      const ttfbMs = Date.now() - t0;
      const body = method.toUpperCase() === "HEAD" ? "" : (await res.text()).slice(0, 1000);
      const totalMs = Date.now() - t0;
      return {
        ok: res.status >= 200 && res.status < 400,
        totalMs,
        ttfbMs,
        httpStatus: res.status,
        summary: `HTTP ${res.status} · TTFB ${ttfbMs}ms`,
        details: redactDebugText(`URL: ${url}\nHTTP ${res.status} ${res.statusText}\nTTFB: ${ttfbMs}ms\n\n${body}`, 2000),
      };
    } finally {
      clearTimeout(timer);
    }
  }

  async function systemInfo() {
    const m = await getMetrics();
    const nodeVer = process.version;
    const gitVer = (await execQuiet("git", ["--version"])).stdout.trim();
    const pyVer = (await execQuiet("python3", ["--version"])).stdout.trim();
    const javaVer = (await execQuiet("java", ["-version"])).stderr.split("\n")[0]?.trim() || "";
    const summary = [
      `OS: ${m.osRelease}`,
      `Kernel: ${m.kernel} (${m.mode})`,
      `Node.js: ${nodeVer}`,
      gitVer ? `Git: ${gitVer}` : null,
      pyVer ? `Python: ${pyVer}` : null,
      javaVer ? `Java: ${javaVer}` : null,
      `Home: ${home}`,
      `PID: ${process.pid} · RSS ${m.hubHeapMb} MB`,
      `HTTP_PROXY: ${process.env.HTTP_PROXY || process.env.http_proxy || "(未设置)"}`,
      `HTTPS_PROXY: ${process.env.HTTPS_PROXY || process.env.https_proxy || "(未设置)"}`,
    ].filter(Boolean).join("\n");
    return {ok: true, summary, metrics: m};
  }

  return {getMetrics, listProcesses, listPorts, readLogs, networkProbe, systemInfo};
}
