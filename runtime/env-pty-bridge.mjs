#!/usr/bin/env node
/**
 * 轻量跨 Linux 环境 PTY 桥接器：
 * 运行在目标 Linux 发行版（Alpine / Debian / Arch / Fedora / Kali 等）内部，
 * 在 127.0.0.1 监听一次性随机端口并输出 `READY <port>`，验证一次性 Token 后
 * 将真实交互式 Shell I/O 透明桥接回主界面的统一多标签终端。
 */
import net from "node:net";
import fs from "node:fs";
import {spawn} from "node:child_process";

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
    if (hasScript) {
      child = spawn(hasScript, ["-q", "-e", "-f", "-c", `${shell} -l`, "/dev/null"], {
        cwd, env, stdio: ["pipe", "pipe", "pipe"],
      });
    } else {
      const args = shell.endsWith("/sh") || shell.endsWith("/ash") ? ["-i"] : ["-l", "-i"];
      child = spawn(shell, args, {cwd, env, stdio: ["pipe", "pipe", "pipe"]});
    }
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

  socket.on("data", chunk => {
    if (!authed) {
      buf = buf.length === 0 ? chunk : Buffer.concat([buf, chunk]);
      const nl = buf.indexOf(10);
      if (nl < 0) {
        if (buf.length > 2048) { socket.destroy(); process.exit(1); }
        return;
      }
      const line = buf.subarray(0, nl).toString("utf8").trim();
      const rest = buf.subarray(nl + 1);
      buf = Buffer.alloc(0);
      if (line !== `AUTH ${token}`) {
        socket.write("ERR\n");
        socket.destroy();
        process.exit(1);
      }
      authed = true;
      clearTimeout(authTimer);
      socket.write("OK\n");
      launchShell();
      if (rest.length > 0 && child?.stdin?.writable) child.stdin.write(rest);
      return;
    }
    if (child?.stdin?.writable) child.stdin.write(chunk);
  });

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
