#!/usr/bin/env node
// Solbraid PC Agent 跨平台开机自启服务安装器（Windows 静默后台+托盘 / macOS LaunchAgent / Linux systemd+XDG）
// 用法：node pc-agent/install-service.mjs {install|uninstall|status} [--host 127.0.0.1] [--port 29840] [--permission operate] [--relay <url>]
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {spawnSync, spawn} from "node:child_process";
import {fileURLToPath} from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const agentPath = path.join(__dirname, "solbraid-pc-agent.mjs");
const action = process.argv[2] || "status";
const rest = process.argv.slice(3);

if (rest.includes("--print-pairing") || rest.includes("--rotate-secrets")) throw new Error("后台服务不接受配对或密钥轮换参数");

let host = "127.0.0.1", port = 29840, permission = "operate", relay = "", relaySecret = "";
for (let i = 0; i < rest.length; i++) {
  if (rest[i] === "--host") host = rest[++i] || host;
  else if (rest[i] === "--port") port = Number(rest[++i]) || port;
  else if (rest[i] === "--permission") permission = rest[++i] || permission;
  else if (rest[i] === "--relay") relay = rest[++i] || "";
  else if (rest[i] === "--relay-secret") relaySecret = rest[++i] || "";
}

const cfgDir = path.join(os.homedir(), ".solbraid-pc-agent");
const logFile = path.join(cfgDir, "agent.log");

// 优先检测是否已安装 Go 原生单文件代理（自带零窗口 Win32 托盘与 USB 识别）
function findNativeBinary() {
  const name = process.platform === "win32" ? "solbraid-desktop.exe" : "solbraid-desktop";
  const cands = [
    path.join(cfgDir, "bin", name),
    path.join(__dirname, name),
  ];
  return cands.find(p => fs.existsSync(p)) || "";
}

const escapeXml = s => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&apos;");
const quoteWin = s => (/[\s"]/.test(s) ? `"${String(s).replace(/"/g, '\\"')}"` : String(s));

// 安全约束：relaySecret / token 绝不写入自启命令行，仅写入 0600 config.json
function persistNonSecretPreConfig() {
  fs.mkdirSync(cfgDir, {recursive: true, mode: 0o700});
  const cfgFile = path.join(cfgDir, "config.json");
  let saved = {};
  try { saved = JSON.parse(fs.readFileSync(cfgFile, "utf8")); } catch {}
  const next = {
    ...saved,
    host,
    port,
    permissionLevel: permission,
    ...(relay ? {relayUrl: relay} : {}),
    ...(relaySecret ? {relaySecret} : {}),
  };
  fs.writeFileSync(cfgFile, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
}

const nativeBin = findNativeBinary();
if (nativeBin && action !== "status") {
  if (action === "install") persistNonSecretPreConfig();
  const flag = action === "install" ? "--install" : "--uninstall-service";
  const r = spawnSync(nativeBin, ["--host", host, "--port", String(port), "--permission", permission, ...(relay ? ["--relay", relay] : []), flag], {stdio: "inherit"});
  process.exit(r.status ?? 0);
}

const agentArgs = [
  agentPath, "--host", host, "--port", String(port), "--permission", permission,
  ...(relay ? ["--relay", relay] : []),
];

if (process.platform === "win32") {
  const taskName = "SolbraidPcAgent";
  const runRegKey = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
  const trayScript = path.join(__dirname, "install-windows.ps1");
  if (action === "install") {
    persistNonSecretPreConfig();
    if (fs.existsSync(trayScript)) {
      const r = spawnSync("powershell.exe", [
        "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", trayScript,
        "-BindHost", host, "-Port", String(port), "-Permission", permission,
        ...(relay ? ["-Relay", relay] : []),
      ], {stdio: "inherit"});
      process.exit(r.status ?? 0);
    }
    const xml = `<?xml version="1.0" encoding="UTF-8"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Triggers><LogonTrigger><Enabled>true</Enabled></LogonTrigger></Triggers>
  <Principals><Principal id="Author"><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <StartWhenAvailable>true</StartWhenAvailable>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>${escapeXml(process.execPath)}</Command>
      <Arguments>${escapeXml(agentArgs.map(quoteWin).join(" "))}</Arguments>
      <WorkingDirectory>${escapeXml(__dirname)}</WorkingDirectory>
    </Exec>
  </Actions>
</Task>`;
    const tmpXml = path.join(os.tmpdir(), "solbraid-node-agent-task.xml");
    fs.writeFileSync(tmpXml, xml, "utf8");
    const r = spawnSync("schtasks.exe", ["/Create", "/TN", taskName, "/XML", tmpXml, "/F"], {encoding: "utf8", windowsHide: true});
    try { fs.rmSync(tmpXml, {force: true}); } catch {}
    if (r.status !== 0) {
      const regVal = [process.execPath, ...agentArgs].map(quoteWin).join(" ");
      const r2 = spawnSync("reg.exe", ["add", runRegKey, "/v", taskName, "/t", "REG_SZ", "/d", regVal, "/f"], {encoding: "utf8", windowsHide: true});
      if (r2.status !== 0) { console.error(r.stderr || r2.stderr); process.exit(1); }
    }
    const child = spawn(process.execPath, agentArgs, {detached: true, stdio: "ignore", windowsHide: true});
    child.unref();
    console.log(`已安装 Windows 登录自启任务并在后台启动：${taskName} (PID ${child.pid})`);
  } else if (action === "uninstall") {
    spawnSync("schtasks.exe", ["/End", "/TN", taskName], {stdio: "ignore", windowsHide: true});
    spawnSync("schtasks.exe", ["/Delete", "/TN", taskName, "/F"], {stdio: "ignore", windowsHide: true});
    spawnSync("reg.exe", ["delete", runRegKey, "/v", taskName, "/f"], {stdio: "ignore", windowsHide: true});
    console.log("已卸载 Windows 开机自启任务");
  } else {
    const q = spawnSync("schtasks.exe", ["/Query", "/TN", taskName], {stdio: "inherit", windowsHide: true});
    if (q.status !== 0) {
      spawnSync("reg.exe", ["query", runRegKey, "/v", taskName], {stdio: "inherit", windowsHide: true});
    }
  }
} else if (process.platform === "darwin") {
  const plistDir = path.join(os.homedir(), "Library", "LaunchAgents");
  const plist = path.join(plistDir, "com.galiais.solbraid.pc-agent.plist");
  if (action === "install") {
    persistNonSecretPreConfig();
    fs.mkdirSync(plistDir, {recursive: true});
    const xmlArgs = [process.execPath, ...agentArgs].map(a => `    <string>${escapeXml(a)}</string>`).join("\n");
    fs.writeFileSync(plist, `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>com.galiais.solbraid.pc-agent</string>
  <key>ProgramArguments</key><array>
${xmlArgs}
  </array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ProcessType</key><string>Background</string>
  <key>StandardOutPath</key><string>${escapeXml(logFile)}</string>
  <key>StandardErrorPath</key><string>${escapeXml(logFile)}</string>
</dict></plist>\n`, "utf8");
    spawnSync("launchctl", ["unload", plist], {stdio: "ignore"});
    spawnSync("launchctl", ["load", "-w", plist], {stdio: "inherit"});
    console.log(`已安装并启动 macOS LaunchAgent：${plist}`);
  } else if (action === "uninstall") {
    spawnSync("launchctl", ["unload", "-w", plist], {stdio: "ignore"});
    fs.rmSync(plist, {force: true});
    console.log("已卸载 macOS LaunchAgent");
  } else {
    console.log(fs.existsSync(plist) ? `已安装：${plist}` : "未安装");
  }
} else {
  const unitDir = path.join(os.homedir(), ".config", "systemd", "user");
  const unit = path.join(unitDir, "solbraid-pc-agent.service");
  const autostartDir = path.join(os.homedir(), ".config", "autostart");
  const desktop = path.join(autostartDir, "solbraid-pc-agent.desktop");
  if (action === "install") {
    persistNonSecretPreConfig();
    fs.mkdirSync(unitDir, {recursive: true});
    const execStart = [process.execPath, ...agentArgs].map(a => `"${a}"`).join(" ");
    fs.writeFileSync(unit, `[Unit]\nDescription=Solbraid PC Computer Use Agent\nAfter=graphical-session.target\n\n[Service]\nExecStart=${execStart}\nRestart=always\nRestartSec=3\n\n[Install]\nWantedBy=default.target\n`, "utf8");
    spawnSync("systemctl", ["--user", "daemon-reload"], {stdio: "ignore"});
    const en = spawnSync("systemctl", ["--user", "enable", "--now", "solbraid-pc-agent.service"], {stdio: "inherit"});
    if (en.status === 0) {
      console.log(`已安装并启动 Linux systemd 用户服务：${unit}`);
    } else {
      fs.mkdirSync(autostartDir, {recursive: true});
      fs.writeFileSync(desktop, `[Desktop Entry]\nType=Application\nName=Solbraid PC Agent\nExec=${execStart}\nTerminal=false\nHidden=false\nNoDisplay=true\nX-GNOME-Autostart-enabled=true\n`, "utf8");
      const child = spawn(process.execPath, agentArgs, {detached: true, stdio: "ignore"});
      child.unref();
      console.log(`已写入 XDG 开机自启并在后台启动：${desktop} (PID ${child.pid})`);
    }
  } else if (action === "uninstall") {
    spawnSync("systemctl", ["--user", "disable", "--now", "solbraid-pc-agent.service"], {stdio: "ignore"});
    fs.rmSync(unit, {force: true});
    fs.rmSync(desktop, {force: true});
    spawnSync("systemctl", ["--user", "daemon-reload"], {stdio: "ignore"});
    console.log("已卸载 Linux 开机自启服务");
  } else {
    const s = spawnSync("systemctl", ["--user", "status", "solbraid-pc-agent.service"], {stdio: "inherit"});
    if (s.status !== 0) {
      console.log(fs.existsSync(desktop) ? `已安装 XDG 自启：${desktop}` : "未安装");
    }
  }
}
