// Solbraid 零轮询 ADB USB 手机自动识别器（事件驱动 host:track-devices，零第三方依赖）
// 插上运行 Solbraid 的手机后：自动建立 adb reverse tcp:<port> -> tcp:<port>，并广播唤醒手机端立即识别。
import fs from "node:fs";
import os from "node:os";
import net from "node:net";
import path from "node:path";
import {execFile} from "node:child_process";

const SOLBRAID_PKG = "com.galiais.agent";
const SOLBRAID_USB_ACTION = "com.galiais.agent.ACTION_PC_USB_ATTACHED";
const SOLBRAID_USB_RECEIVER = "com.galiais.agent/.engine.UsbPcBridgeReceiver";

export function parseAdbTrackPayload(payload) {
  const map = new Map();
  for (const rawLine of String(payload || "").replace(/\r\n/g, "\n").split("\n")) {
    const line = rawLine.trim();
    if (!line) continue;
    const parts = line.split(/\s+/);
    if (parts.length >= 2 && parts[0] && parts[1]) {
      map.set(parts[0], parts[1]);
    }
  }
  return map;
}

export function findAdbBinary() {
  const exe = process.platform === "win32" ? "adb.exe" : "adb";
  const pathEnv = String(process.env.PATH || "");
  for (const dir of pathEnv.split(path.delimiter)) {
    if (!dir) continue;
    const cand = path.join(dir, exe);
    if (fs.existsSync(cand)) return cand;
  }
  const home = os.homedir();
  const candidates = [];
  for (const envKey of ["ANDROID_HOME", "ANDROID_SDK_ROOT"]) {
    if (process.env[envKey]) candidates.push(path.join(process.env[envKey], "platform-tools", exe));
  }
  if (process.platform === "win32") {
    if (process.env.LOCALAPPDATA) {
      candidates.push(path.join(process.env.LOCALAPPDATA, "Android", "Sdk", "platform-tools", exe));
    }
    candidates.push(
      path.join(home, "AppData", "Local", "Android", "Sdk", "platform-tools", exe),
      path.join(home, "scoop", "shims", exe),
      "C:\\Android\\platform-tools\\adb.exe",
      "C:\\platform-tools\\adb.exe",
      "D:\\Android\\Sdk\\platform-tools\\adb.exe",
      "E:\\Android\\Sdk\\platform-tools\\adb.exe",
      "E:\\WorkSpace\\android_sdk\\platform-tools\\adb.exe",
      "D:\\WorkSpace\\android_sdk\\platform-tools\\adb.exe",
    );
  } else if (process.platform === "darwin") {
    candidates.push(path.join(home, "Library", "Android", "sdk", "platform-tools", exe), "/opt/homebrew/bin/adb", "/usr/local/bin/adb");
  } else {
    candidates.push(path.join(home, "Android", "Sdk", "platform-tools", exe), "/usr/bin/adb", "/usr/local/bin/adb");
  }
  return candidates.find(p => fs.existsSync(p)) || "";
}

function encodeAdbPacket(cmd) {
  const buf = Buffer.from(cmd, "utf8");
  const len = buf.length.toString(16).padStart(4, "0");
  return Buffer.concat([Buffer.from(len, "ascii"), buf]);
}

function adbExchange(host, port, commands, {readBody = false, timeoutMs = 4000, active = () => true} = {}) {
  return new Promise((resolve, reject) => {
    const sock = net.createConnection({host, port});
    let settled = false;
    let buf = Buffer.alloc(0);
    let step = 0;
    let readingBody = false;
    const bodyChunks = [];

    const finish = (err, val) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { sock.destroy(); } catch {}
      if (err) reject(err);
      else resolve(val);
    };
    const timer = setTimeout(() => {
      if (readingBody) finish(null, Buffer.concat(bodyChunks).toString("utf8"));
      else finish(new Error("adb exchange timeout"));
    }, timeoutMs);

    sock.on("error", err => finish(err));
    sock.on("connect", () => {
      if (!active()) return finish(new Error("USB watcher stopped"));
      sock.write(encodeAdbPacket(commands[0]));
    });
    sock.on("data", chunk => {
      if (readingBody) {
        bodyChunks.push(chunk);
        return;
      }
      buf = Buffer.concat([buf, chunk]);
      while (!readingBody && buf.length >= 4) {
        const status = buf.subarray(0, 4).toString("ascii");
        if (status === "FAIL") {
          if (buf.length < 8) return;
          const n = parseInt(buf.subarray(4, 8).toString("ascii"), 16) || 0;
          if (buf.length < 8 + n) return;
          const msg = buf.subarray(8, 8 + n).toString("utf8");
          finish(new Error(`adb FAIL: ${msg}`));
          return;
        }
        if (status !== "OKAY") {
          finish(new Error(`unexpected adb status: ${status}`));
          return;
        }
        buf = buf.subarray(4);
        step += 1;
        if (step < commands.length) {
          if (!active()) return finish(new Error("USB watcher stopped"));
          sock.write(encodeAdbPacket(commands[step]));
        } else if (readBody) {
          readingBody = true;
          if (buf.length > 0) bodyChunks.push(buf);
          buf = Buffer.alloc(0);
        } else {
          finish(null, "");
          return;
        }
      }
    });
    sock.on("end", () => {
      if (readingBody) finish(null, Buffer.concat(bodyChunks).toString("utf8"));
      else if (step >= commands.length) finish(null, "");
      else finish(new Error("adb EOF"));
    });
  });
}

function execFileQuiet(bin, args, timeoutMs = 6000) {
  return new Promise((resolve, reject) => {
    execFile(bin, args, {timeout: timeoutMs, windowsHide: true}, (err, stdout) => {
      if (err) reject(err);
      else resolve(String(stdout || ""));
    });
  });
}

export function createUsbPhoneWatcher({port, adbHost = "127.0.0.1", adbPort = 5037, onDetected = () => {}} = {}) {
  const devices = new Map();
  let stopped = false;
  let generation = 0;
  let stopping;
  const pending = new Map();
  const owned = new Map();
  const spec = "tcp:" + port;
  let activeSock = null;
  let retryTimer = null;
  let backoffMs = 4000;
  let adbPathCache = null;

  function resolveAdb() {
    if (adbPathCache === null) adbPathCache = findAdbBinary();
    return adbPathCache;
  }

  function snapshot() {
    return [...devices.values()]
      .sort((a, b) => a.serial.localeCompare(b.serial))
      .map(d => ({...d}));
  }

  async function runShell(serial, shellCmd, active) {
    try {
      return (await adbExchange(adbHost, adbPort, [`host:transport:${serial}`, `shell:${shellCmd}`], {readBody: true, timeoutMs: 4000, active})).trim();
    } catch {
      return "";
    }
  }

  async function reverse(serial, command, active = () => true) {
    const body = await adbExchange(adbHost, adbPort, ["host:transport:" + serial, "reverse:" + command],
      {readBody: true, active});
    if (command === "list-forward") {
      if (!/^[0-9a-f]{4}/i.test(body) || parseInt(body.slice(0, 4), 16) !== Buffer.byteLength(body.slice(4))) {
        throw new Error("invalid adb mapping list");
      }
      return body.slice(4).trim().split(/\r?\n/).map(line => line.trim().split(/\s+/));
    }
    if (!body.startsWith("OKAY")) throw new Error("adb reverse failed: " + body);
  }

  async function provisionDevice(serial, gen, dev) {
    const active = () => !stopped && generation === gen && devices.get(serial) === dev && dev.state === "device";
    if (!active() || !port) return;
    const model = await runShell(serial, "getprop ro.product.model", active);
    if (!active()) return;
    const pmOut = await runShell(serial, "pm path " + SOLBRAID_PKG, active);
    if (!active()) return;
    const installed = pmOut.includes("package:");
    let running = false;
    if (installed) {
      const pid = await runShell(serial, "pidof " + SOLBRAID_PKG, active);
      if (!active()) return;
      running = Boolean(pid);
    }
    const list = await reverse(serial, "list-forward", active);
    if (!active()) return;
    const existing = list.find(row => row.at(-2) === spec);
    if (existing && existing.at(-1) !== spec) return;
    if (!existing) {
      await reverse(serial, "forward:norebind:" + spec + ";" + spec, active);
      owned.set(serial, {serial, remoteSpec: spec, localSpec: spec, generation: gen});
      if (!active()) return;
    }
    if (running) {
      await runShell(serial, "am broadcast -a " + SOLBRAID_USB_ACTION + " -n " + SOLBRAID_USB_RECEIVER + " >/dev/null 2>&1", active);
      if (!active()) return;
    }
    const notify = !dev.reversed && (installed || running);
    Object.assign(dev, {model, solbraidInstalled: installed, solbraidRunning: running, reversed: true, lastSyncedAt: Date.now()});
    if (notify) onDetected({...dev});
  }

  function scheduleProbe(serial) {
    if (stopped || pending.has(serial)) return;
    const task = provisionDevice(serial, generation, devices.get(serial)).catch(() => {}).finally(() => pending.delete(serial));
    pending.set(serial, task);
  }

  function applyTrackPayload(payload) {
    if (stopped) return;
    const current = parseAdbTrackPayload(payload);
    for (const serial of [...devices.keys()]) {
      if (!current.has(serial)) { devices.delete(serial); owned.delete(serial); }
    }
    const now = Date.now();
    for (const [serial, state] of current.entries()) {
      const existing = devices.get(serial);
      if (!existing) {
        devices.set(serial, {
          serial,
          state,
          model: "",
          solbraidInstalled: false,
          solbraidRunning: false,
          reversed: false,
          connectedAt: now,
          lastSyncedAt: 0,
        });
        if (state === "device") scheduleProbe(serial);
      } else if (existing.state !== state || (state === "device" && !existing.reversed)) {
        existing.state = state;
        if (state !== "device") existing.reversed = false;
        else scheduleProbe(serial);
      }
    }
  }

  function scheduleReconnect(tryStartServer = false) {
    if (stopped) return;
    if (retryTimer) clearTimeout(retryTimer);
    const delay = backoffMs;
    backoffMs = Math.min(30_000, backoffMs * 2);
    retryTimer = setTimeout(async () => {
      if (stopped) return;
      if (tryStartServer) {
        const adbBin = resolveAdb();
        if (adbBin) {
          await execFileQuiet(adbBin, ["start-server"], 6000).catch(() => {});
        }
      }
      connect();
    }, delay);
    retryTimer.unref?.();
  }

  function connect() {
    if (stopped) return;
    const sock = net.createConnection({host: adbHost, port: adbPort});
    activeSock = sock;
    let handshakeDone = false;
    let buf = Buffer.alloc(0);

    sock.on("connect", () => {
      sock.write(encodeAdbPacket("host:track-devices"));
    });
    sock.on("data", chunk => {
      buf = Buffer.concat([buf, chunk]);
      if (!handshakeDone) {
        if (buf.length < 4) return;
        const st = buf.subarray(0, 4).toString("ascii");
        if (st !== "OKAY") {
          sock.destroy();
          return;
        }
        handshakeDone = true;
        backoffMs = 4000;
        buf = buf.subarray(4);
      }
      while (buf.length >= 4) {
        const n = parseInt(buf.subarray(0, 4).toString("ascii"), 16);
        if (!Number.isFinite(n) || n < 0 || n > 1024 * 1024) {
          sock.destroy();
          return;
        }
        if (buf.length < 4 + n) break;
        const payload = buf.subarray(4, 4 + n).toString("utf8");
        buf = buf.subarray(4 + n);
        applyTrackPayload(payload);
      }
    });
    sock.on("error", () => {
      if (activeSock === sock) activeSock = null;
      scheduleReconnect(!handshakeDone);
    });
    sock.on("close", () => {
      if (activeSock === sock) {
        activeSock = null;
        scheduleReconnect(!handshakeDone);
      }
    });
  }

  return {
    start() {
      if (stopped) return;
      connect();
    },
    stop() {
      if (stopping) return stopping;
      stopped = true;
      generation++;
      if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
      if (activeSock) { try { activeSock.destroy(); } catch {} activeSock = null; }
      stopping = (async () => {
        await Promise.all(pending.values());
        const removals = await Promise.allSettled([...owned.values()].map(async mapping => {
          const {serial, remoteSpec, localSpec} = mapping;
          const list = await reverse(serial, "list-forward");
          if (list.some(row => row.at(-2) === remoteSpec && row.at(-1) === localSpec)) {
            await reverse(serial, "killforward:" + remoteSpec);
          }
        }));
        owned.clear();
        devices.clear();
        const failures = removals.filter(r => r.status === "rejected");
        if (failures.length) throw new AggregateError(failures.map(r => r.reason), "USB 映射清理失败");
      })();
      return stopping;
    },
    snapshot,
  };
}
