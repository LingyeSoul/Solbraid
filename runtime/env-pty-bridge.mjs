#!/usr/bin/env node
/**
 * 轻量跨 Linux 环境 PTY 桥接器：
 * 运行在目标 Linux 发行版（Alpine / Debian / Arch / Fedora / Kali 等）内部，
 * 在 127.0.0.1 监听一次性随机端口并输出 `READY <port>`，验证一次性 Token 后
 * 将真实交互式 Shell I/O 透明桥接回主界面的统一多标签终端。
 */
import net from "node:net";
import fs from "node:fs";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {tmpdir} from "node:os";
import path from "node:path";
import {setTimeout as delay} from "node:timers/promises";
import {PYTHON_PTY_HELPER} from "./terminal-hub.mjs";

const exec = promisify(execFile);

const token = String(process.argv[2] || "").trim();
const preferredShell = String(process.argv[3] || "").trim();
const cwdArg = String(process.argv[4] || "").trim() || process.env.HOME || "/";
const cols = Math.max(20, Math.min(500, Number(process.argv[5]) || 80));
const rows = Math.max(6, Math.min(300, Number(process.argv[6]) || 24));

if (!token || token.length < 16) {
  console.error("missing bridge token");
  process.exit(2);
}

function pickShell() {
  const candidates = [preferredShell, "/bin/bash", "/usr/bin/bash", "/bin/zsh", "/bin/ash", "/bin/sh"].filter(Boolean);
  for (const s of candidates) {
    try {
      fs.accessSync(s, fs.constants.X_OK);
      return s;
    } catch {}
  }
  return "/bin/sh";
}

function resolveCwd() {
  for (const dir of [cwdArg, process.env.HOME || "/home/agent", "/root", "/"]) {
    try {
      if (fs.statSync(dir).isDirectory()) return dir;
    } catch {}
  }
  return "/";
}

const shell = pickShell();
const cwd = resolveCwd();

let accepted = false;
const server = net.createServer(socket => {
  if (accepted) {
    socket.destroy();
    return;
  }
  accepted = true;
  socket.setNoDelay(true);
  let authed = false;
  let buf = Buffer.alloc(0);
  let child = null;
  let framed = false;
  let control = null, ttyDir = null, ttyPath = null;
  const cleanup = () => {
    if (ttyDir) fs.rmSync(ttyDir, {recursive: true, force: true});
  };
  process.once("exit", cleanup);

  const authTimer = setTimeout(() => {
    if (!authed) {
      socket.destroy();
      process.exit(1);
    }
  }, 15_000);

  const launchShell = () => {
    const env = {
      ...process.env,
      TERM: "xterm-256color",
      COLORTERM: "truecolor",
      COLUMNS: String(cols),
      LINES: String(rows),
      SHELL: shell,
    };
    delete env.NO_COLOR;
    const hasScript = (() => {
      for (const p of ["/usr/bin/script", "/bin/script"]) {
        try { fs.accessSync(p, fs.constants.X_OK); return p; } catch {}
      }
      return null;
    })();
    if (fs.existsSync("/usr/bin/python3")) {
      child = spawn("/usr/bin/python3", ["-c", PYTHON_PTY_HELPER, String(cols), String(rows), shell, "-li"], {
        cwd, env, stdio: ["pipe", "pipe", "pipe", "pipe"],
      });
      control = child.stdio[3];
      control.on("error", () => socket.destroy());
    } else if (hasScript) {
      ttyDir = fs.mkdtempSync(path.join(tmpdir(), "solbraid-env-tty-"));
      env.SOLBRAID_TTY_FILE = path.join(ttyDir, "tty");
      const launch = 'stty cols "$COLUMNS" rows "$LINES"; tty > "$SOLBRAID_TTY_FILE"; exec "$SHELL" -li';
      child = spawn(hasScript, ["-q", "-e", "-f", "-c", launch, "/dev/null"], {
        cwd, env, stdio: ["pipe", "pipe", "pipe"],
      });
    } else {
      const args = shell.endsWith("/sh") || shell.endsWith("/ash") ? ["-i"] : ["-l", "-i"];
      child = spawn(shell, args, {cwd, env, stdio: ["pipe", "pipe", "pipe"]});
    }
    child.stdin.on("error", () => socket.destroy());
    child.stdout.on("data", chunk => { if (!socket.destroyed) socket.write(chunk); });
    child.stderr.on("data", chunk => { if (!socket.destroyed) socket.write(chunk); });
    child.on("close", code => {
      if (!socket.destroyed) socket.end();
      server.close();
      process.exit(code ?? 0);
    });
    child.on("error", err => {
      if (!socket.destroyed) {
        socket.write(`\r\n[Solbraid Env Shell Error] ${err.message}\r\n`);
        socket.end();
      }
      server.close();
      process.exit(1);
    });
  };

  async function resize(c, r) {
    if (c < 2 || c > 500 || r < 1 || r > 300) throw new Error("invalid PTY dimensions");
    if (control) {
      control.write(`R ${c} ${r}\n`);
    } else if (ttyDir) {
      for (let attempt = 0; !ttyPath && attempt < 250 && !socket.destroyed; attempt++) {
        try {
          const value = (await fs.promises.readFile(path.join(ttyDir, "tty"), "utf8")).trim();
          if (/^\/dev\/pts\/\d+$/.test(value)) ttyPath = value;
        } catch (err) { if (err.code !== "ENOENT") throw err; }
        if (!ttyPath) await delay(10);
      }
      if (!ttyPath) throw new Error("target PTY unavailable");
      // TIOCSWINSZ on the slave delivers SIGWINCH to its current foreground process group.
      await exec("stty", ["-F", ttyPath, "cols", String(c), "rows", String(r)], {timeout: 3000});
    }
  }

  async function receive() {
    for await (const chunk of socket) {
      buf = buf.length ? Buffer.concat([buf, chunk]) : chunk;
      if (!authed) {
        const nl = buf.indexOf(10);
        if (nl < 0 && buf.length <= 2048) continue;
        if (nl < 0 || nl > 2048) throw new Error("invalid handshake");
        const auth = buf.subarray(0, nl).toString("utf8");
        if (auth.trim() !== `AUTH ${token}`) throw new Error("invalid token");
        launchShell();
        framed = auth.endsWith("\t") && Boolean(control || ttyDir);
        socket.write(framed ? "OK FRAME1\n" : "OK\n");
        authed = true;
        clearTimeout(authTimer);
        buf = buf.subarray(nl + 1);
      }
      if (!framed) {
        if (buf.length) child.stdin.write(buf);
        buf = Buffer.alloc(0);
        continue;
      }
      while (buf.length >= 5) {
        const type = buf[0], length = buf.readUInt32BE(1);
        if (length > 512 * 1024 || (type !== 1 && type !== 2) || (type === 2 && length !== 4)) {
          throw new Error("invalid bridge frame");
        }
        if (buf.length < 5 + length) break;
        const payload = buf.subarray(5, 5 + length);
        buf = buf.subarray(5 + length);
        if (type === 2) await resize(payload.readUInt16BE(0), payload.readUInt16BE(2));
        else await new Promise((resolve, reject) => child.stdin.write(payload, err => err ? reject(err) : resolve()));
      }
    }
  }
  receive().catch(() => socket.destroy());

  socket.on("close", () => {
    try { child?.kill("SIGTERM"); } catch {}
    setTimeout(() => process.exit(0), 200);
  });
  socket.on("error", () => {
    try { child?.kill("SIGTERM"); } catch {}
    process.exit(0);
  });
});

server.listen(0, "127.0.0.1", () => {
  const addr = server.address();
  const port = addr && typeof addr === "object" ? addr.port : 0;
  process.stdout.write(`READY ${port}\n`);
});

// 超过 30 秒无人连入则自动回收，防止残留僵尸桥接进程
setTimeout(() => {
  if (!accepted) {
    server.close();
    process.exit(0);
  }
}, 30_000).unref();
