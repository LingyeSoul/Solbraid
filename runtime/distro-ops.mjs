import fs from "node:fs/promises";
import {constants} from "node:fs";
import path from "node:path";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);

/**
 * 全发行版运维引擎：自动识别 /etc/os-release + musl/glibc，统一六大系包管理器、
 * 国内/官方一键换源、受保护核心包防误删、网络配置生成及轻量常驻后台服务管理。
 */

export const PROTECTED_PACKAGES_BY_PM = {
  apt: new Set(["base-files", "bash", "libc6", "libc-bin", "coreutils", "dpkg", "apt", "dash", "util-linux", "ca-certificates", "openssl", "curl", "git"]),
  apk: new Set(["alpine-baselayout", "alpine-keys", "apk-tools", "busybox", "musl", "musl-utils", "ca-certificates", "ssl_client"]),
  pacman: new Set(["base", "bash", "glibc", "filesystem", "coreutils", "pacman", "util-linux", "ca-certificates", "openssl"]),
  dnf: new Set(["basesystem", "bash", "glibc", "coreutils", "dnf", "dnf5", "rpm", "util-linux", "ca-certificates", "openssl"]),
  zypper: new Set(["filesystem", "bash", "glibc", "coreutils", "zypper", "rpm", "ca-certificates"]),
  xbps: new Set(["base-files", "glibc", "xbps", "coreutils", "dash", "ca-certificates"]),
  emerge: new Set(["sys-apps/baselayout", "sys-libs/glibc", "app-shells/bash", "sys-apps/portage"]),
};

export function parseOsRelease(raw) {
  const out = {};
  for (const line of String(raw || "").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eq = trimmed.indexOf("=");
    if (eq <= 0) continue;
    const k = trimmed.slice(0, eq).trim();
    const v = trimmed.slice(eq + 1).trim().replace(/^["']|["']$/g, "");
    out[k] = v;
  }
  return out;
}

export async function detectDistro(rootPrefix = "/") {
  const osRelPath = path.join(rootPrefix, "etc", "os-release");
  let parsed = {};
  try { parsed = parseOsRelease(await fs.readFile(osRelPath, "utf8")); } catch {}
  const id = String(parsed.ID || "ubuntu").toLowerCase();
  const idLike = String(parsed.ID_LIKE || "").toLowerCase();
  const versionId = String(parsed.VERSION_ID || "");
  const codename = String(parsed.VERSION_CODENAME || "");
  const prettyName = String(parsed.PRETTY_NAME || `${id} ${versionId}`.trim());

  let isMusl = id === "alpine" || id === "openwrt";
  if (!isMusl) {
    for (const libSub of ["lib", "usr/lib"]) {
      try {
        const libs = await fs.readdir(path.join(rootPrefix, libSub));
        if (libs.some(f => f.startsWith("ld-musl-"))) {
          isMusl = true;
          break;
        }
      } catch {}
    }
  }

  let pkgManager = "apt";
  if (id === "alpine" || id === "openwrt") pkgManager = "apk";
  else if (id === "arch" || id === "archarm" || idLike.includes("arch")) pkgManager = "pacman";
  else if (["fedora", "rhel", "centos", "rocky", "rockylinux", "almalinux", "ol", "oracle", "openeuler", "amzn", "amazonlinux"].includes(id) || idLike.includes("fedora") || idLike.includes("rhel")) pkgManager = "dnf";
  else if (id.includes("suse") || idLike.includes("suse")) pkgManager = "zypper";
  else if (id === "void" || id === "voidlinux") pkgManager = "xbps";
  else if (id === "gentoo") pkgManager = "emerge";

  const shellCandidates = ["/bin/bash", "/usr/bin/bash", "/usr/bin/zsh", "/bin/zsh", "/usr/bin/fish", "/bin/ash", "/bin/sh"];
  const availableShells = [];
  for (const sh of shellCandidates) {
    try {
      await fs.access(path.join(rootPrefix, sh.replace(/^\//, "")));
      availableShells.push(sh);
    } catch {}
  }
  const defaultShell = availableShells[0] || "/bin/sh";
  const caCertPath = pkgManager === "dnf" ? "/etc/pki/tls/certs/ca-bundle.crt" : "/etc/ssl/certs/ca-certificates.crt";

  return {id, idLike, versionId, codename, prettyName, isMusl, pkgManager, defaultShell, availableShells, caCertPath};
}

/** 生成主流发行版的一键换源配置内容（支持 official / tuna / ustc / aliyun / custom）。 */
export function buildMirrorFiles(distro, preset = "tuna", customUrl = "") {
  const id = String(distro?.id || "ubuntu").toLowerCase();
  const rawVer = String(distro?.versionId || distro?.version || "").trim().toLowerCase().replace(/^v/, "");
  const ubuntuMap = {
    "26.10": "stonking", "26.04": "resolute", "25.10": "questing", "25.04": "plucky",
    "24.10": "oracular", "24.04": "noble", "23.10": "mantic", "22.04": "jammy", "20.04": "focal", "18.04": "bionic",
  };
  const debianMap = {
    "14": "forky", "13": "trixie", "12": "bookworm", "11": "bullseye", "10": "buster", "sid": "sid",
  };
  const inferredCodename = id === "ubuntu"
    ? (ubuntuMap[rawVer.split(".").slice(0, 2).join(".")] || rawVer || "noble")
    : id === "debian"
      ? (debianMap[rawVer.split(".")[0]] || rawVer || "bookworm")
      : id === "devuan"
        ? (rawVer || "daedalus")
        : "";
  const codename = String(distro?.codename || "").trim() || inferredCodename;
  const alpineBranch = rawVer === "edge"
    ? "edge"
    : `v${(rawVer.split(".").slice(0, 2).join(".") || "3.21")}`;
  const hostMap = {
    official: {
      ubuntu: "https://ports.ubuntu.com/ubuntu-ports",
      debian: "https://deb.debian.org/debian",
      devuan: "https://deb.devuan.org/merged",
      alpine: "https://dl-cdn.alpinelinux.org/alpine",
      arch: "http://mirror.archlinuxarm.org",
      kali: "https://http.kali.org/kali",
      fedora: "https://dl.fedoraproject.org/pub/fedora/linux",
      opensuse: "https://download.opensuse.org",
      void: "https://repo-default.voidlinux.org/current",
    },
    tuna: {
      ubuntu: "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports",
      debian: "https://mirrors.tuna.tsinghua.edu.cn/debian",
      devuan: "https://mirrors.tuna.tsinghua.edu.cn/devuan/merged",
      alpine: "https://mirrors.tuna.tsinghua.edu.cn/alpine",
      arch: "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm",
      kali: "https://mirrors.tuna.tsinghua.edu.cn/kali",
      fedora: "https://mirrors.tuna.tsinghua.edu.cn/fedora",
      opensuse: "https://mirrors.tuna.tsinghua.edu.cn/opensuse",
      void: "https://mirrors.tuna.tsinghua.edu.cn/voidlinux/current",
    },
    ustc: {
      ubuntu: "https://mirrors.ustc.edu.cn/ubuntu-ports",
      debian: "https://mirrors.ustc.edu.cn/debian",
      devuan: "https://mirrors.ustc.edu.cn/devuan/merged",
      alpine: "https://mirrors.ustc.edu.cn/alpine",
      arch: "https://mirrors.ustc.edu.cn/archlinuxarm",
      kali: "https://mirrors.ustc.edu.cn/kali",
      fedora: "https://mirrors.ustc.edu.cn/fedora",
      opensuse: "https://mirrors.ustc.edu.cn/opensuse",
      void: "https://mirrors.ustc.edu.cn/voidlinux/current",
    },
    aliyun: {
      ubuntu: "https://mirrors.aliyun.com/ubuntu-ports",
      debian: "https://mirrors.aliyun.com/debian",
      devuan: "https://deb.devuan.org/merged",
      alpine: "https://mirrors.aliyun.com/alpine",
      arch: "https://mirrors.aliyun.com/archlinuxarm",
      kali: "https://mirrors.aliyun.com/kali",
      fedora: "https://mirrors.aliyun.com/fedora",
      opensuse: "https://mirrors.aliyun.com/opensuse",
      void: "https://mirrors.tuna.tsinghua.edu.cn/voidlinux/current",
    },
  };
  const key = id === "voidlinux" ? "void" : id === "archarm" || id === "archlinux" ? "arch" : id;
  const baseUrl = preset === "custom" && customUrl.trim()
    ? customUrl.trim().replace(/\/+$/, "")
    : (hostMap[preset]?.[key] || hostMap.tuna[key] || hostMap.official.ubuntu);

  if (id === "alpine") {
    return [{
      file: "/etc/apk/repositories",
      content: `${baseUrl}/${alpineBranch}/main\n${baseUrl}/${alpineBranch}/community\n`,
    }];
  }
  if (id === "ubuntu") {
    const suite = codename || "noble";
    return [{
      file: "/etc/apt/sources.list",
      content: [
        `deb ${baseUrl} ${suite} main restricted universe multiverse`,
        `deb ${baseUrl} ${suite}-updates main restricted universe multiverse`,
        `deb ${baseUrl} ${suite}-backports main restricted universe multiverse`,
        `deb ${baseUrl} ${suite}-security main restricted universe multiverse`,
      ].join("\n") + "\n",
    }];
  }
  if (id === "debian") {
    const suite = codename || "bookworm";
    const lines = suite === "sid"
      ? [`deb ${baseUrl} sid main contrib non-free non-free-firmware`]
      : [
          `deb ${baseUrl} ${suite} main contrib non-free non-free-firmware`,
          `deb ${baseUrl} ${suite}-updates main contrib non-free non-free-firmware`,
          `deb ${baseUrl}-security ${suite}-security main contrib non-free non-free-firmware`,
        ];
    return [{file: "/etc/apt/sources.list", content: lines.join("\n") + "\n"}];
  }
  if (id === "devuan") {
    const suite = codename || "daedalus";
    return [{
      file: "/etc/apt/sources.list",
      content: [
        `deb ${baseUrl} ${suite} main contrib non-free non-free-firmware`,
        `deb ${baseUrl} ${suite}-updates main contrib non-free non-free-firmware`,
        `deb ${baseUrl} ${suite}-security main contrib non-free non-free-firmware`,
      ].join("\n") + "\n",
    }];
  }
  if (id === "kali") {
    return [{
      file: "/etc/apt/sources.list",
      content: `deb ${baseUrl} kali-rolling main contrib non-free non-free-firmware\n`,
    }];
  }
  if (id === "arch" || id === "archarm" || id === "archlinux") {
    return [{
      file: "/etc/pacman.d/mirrorlist",
      content: `Server = ${baseUrl}/$arch/$repo\n`,
    }];
  }
  if (id === "void" || id === "voidlinux") {
    const sub = distro?.isMusl ? "/aarch64-musl" : "/aarch64";
    return [{
      file: "/etc/xbps.d/00-repository-main.conf",
      content: `repository=${baseUrl}${sub}\n`,
    }];
  }
  return [];
}

/** 构造统一包管理执行命令（带包名合法性校验与受保护核心包拦截）。 */
export function buildPackageCommand(pkgManager, action, packages = []) {
  const pm = String(pkgManager || "apt").toLowerCase();
  const safePkgs = (Array.isArray(packages) ? packages : []).map(p => String(p || "").trim()).filter(Boolean);
  for (const pkg of safePkgs) {
    if (!/^[a-zA-Z0-9.+:@_-]{1,128}$/.test(pkg)) throw new Error(`非法软件包名: ${pkg}`);
  }
  if (action === "remove") {
    const protectedSet = PROTECTED_PACKAGES_BY_PM[pm] || PROTECTED_PACKAGES_BY_PM.apt;
    const hit = safePkgs.find(p => protectedSet.has(p));
    if (hit) throw new Error(`禁止卸载系统核心保护包: ${hit}`);
  }
  const cmds = {
    apt: {
      update: ["apt-get", "update"],
      upgrade: ["apt-get", "upgrade", "-y"],
      install: ["apt-get", "install", "-y", "--no-install-recommends", ...safePkgs],
      remove: ["apt-get", "remove", "-y", ...safePkgs],
      search: ["apt-cache", "search", safePkgs[0] || ""],
      clean: ["sh", "-c", "apt-get autoremove -y && apt-get clean && rm -rf /var/lib/apt/lists/*"],
    },
    apk: {
      update: ["apk", "update"],
      upgrade: ["apk", "upgrade"],
      install: ["apk", "add", "--no-cache", ...safePkgs],
      remove: ["apk", "del", ...safePkgs],
      search: ["apk", "search", safePkgs[0] || ""],
      clean: ["sh", "-c", "rm -rf /var/cache/apk/*"],
    },
    pacman: {
      update: ["pacman", "-Sy", "--noconfirm"],
      upgrade: ["pacman", "-Syu", "--noconfirm"],
      install: ["pacman", "-S", "--noconfirm", "--needed", ...safePkgs],
      remove: ["pacman", "-Rs", "--noconfirm", ...safePkgs],
      search: ["pacman", "-Ss", safePkgs[0] || ""],
      clean: ["sh", "-c", "pacman -Scc --noconfirm"],
    },
    dnf: {
      update: ["dnf", "makecache"],
      upgrade: ["dnf", "upgrade", "-y"],
      install: ["dnf", "install", "-y", ...safePkgs],
      remove: ["dnf", "remove", "-y", ...safePkgs],
      search: ["dnf", "search", safePkgs[0] || ""],
      clean: ["dnf", "clean", "all"],
    },
    zypper: {
      update: ["zypper", "--non-interactive", "refresh"],
      upgrade: ["zypper", "--non-interactive", "dup"],
      install: ["zypper", "--non-interactive", "install", ...safePkgs],
      remove: ["zypper", "--non-interactive", "remove", ...safePkgs],
      search: ["zypper", "search", safePkgs[0] || ""],
      clean: ["zypper", "clean", "--all"],
    },
    xbps: {
      update: ["xbps-install", "-S"],
      upgrade: ["xbps-install", "-Suy"],
      install: ["xbps-install", "-Sy", ...safePkgs],
      remove: ["xbps-remove", "-Ry", ...safePkgs],
      search: ["xbps-query", "-Rs", safePkgs[0] || ""],
      clean: ["xbps-remove", "-O"],
    },
    emerge: {
      update: ["emerge", "--sync"],
      upgrade: ["emerge", "-uDN", "@world"],
      install: ["emerge", "--quiet-build=y", ...safePkgs],
      remove: ["emerge", "--depclean", ...safePkgs],
      search: ["emerge", "--search", safePkgs[0] || ""],
      clean: ["eclean-dist", "-d"],
    },
  };
  const cmd = cmds[pm]?.[action];
  if (!cmd) throw new Error(`不支持的包管理动作: ${pm}/${action}`);
  return cmd;
}

/** 根据 LinuxNetworkConfig 写入容器内 resolv.conf、hosts 与 hostname。 */
export async function applyNetworkConfigFiles(rootPrefix, net = {}) {
  const etcDir = path.join(rootPrefix, "etc");
  await fs.mkdir(etcDir, {recursive: true});
  if (net.dnsMode === "custom" && Array.isArray(net.dnsServers) && net.dnsServers.length) {
    const lines = net.dnsServers.filter(s => /^[0-9a-fA-F.:]+$/.test(String(s).trim())).map(s => `nameserver ${s.trim()}`);
    if (lines.length) await fs.writeFile(path.join(etcDir, "resolv.conf"), lines.join("\n") + "\n", "utf8");
  }
  const hostname = String(net.hostname || "").trim().replace(/[^a-zA-Z0-9.-]/g, "") || "solbraid";
  await fs.writeFile(path.join(etcDir, "hostname"), hostname + "\n", "utf8");
  const baseHosts = [
    "127.0.0.1 localhost",
    `127.0.1.1 ${hostname}`,
    "::1 localhost ip6-localhost ip6-loopback",
  ];
  const customHosts = (Array.isArray(net.hostsEntries) ? net.hostsEntries : [])
    .map(l => String(l || "").trim())
    .filter(l => l && !l.startsWith("#") && !/[\r\n]/.test(l));
  await fs.writeFile(path.join(etcDir, "hosts"), [...baseHosts, ...customHosts].join("\n") + "\n", "utf8");
}

/** 容器内轻量后台服务管理器（启停/重启/日志查询，不依赖 systemd）。 */
export function createServiceSupervisor(stateDir = "/tmp/solbraid-svcs") {
  const running = new Map(); // id -> {id, name, command, cwd, pid, startedAt, logFile, child}

  function validateId(id) {
    if (typeof id !== "string" || !/^[a-zA-Z0-9_-]{1,64}$/.test(id)) throw new Error("非法服务 ID");
  }

  async function openLog(id, flags) {
    validateId(id);
    const dir = await fs.open(stateDir, constants.O_DIRECTORY | constants.O_NOFOLLOW);
    try {
      const file = await fs.open(`/proc/self/fd/${dir.fd}/${id}.log`, flags | constants.O_NOFOLLOW | constants.O_NONBLOCK, 0o600);
      if ((await file.stat()).isFile()) return file;
      await file.close();
      throw new Error("服务日志不是普通文件");
    } finally { await dir.close(); }
  }

  async function startService(svc, env = process.env) {
    if (!svc?.id || !svc?.command) throw new Error("服务配置无效");
    validateId(svc.id);
    const existing = running.get(svc.id);
    if (existing && existing.child && existing.child.exitCode === null) {
      return {ok: true, id: svc.id, pid: existing.pid, running: true};
    }
    await fs.mkdir(stateDir, {recursive: true});
    const logFile = path.join(stateDir, `${svc.id}.log`);
    const fh = await openLog(svc.id, constants.O_WRONLY | constants.O_CREAT | constants.O_APPEND);
    const child = spawn("/bin/sh", ["-lc", svc.command], {
      cwd: svc.cwd || "/home/agent",
      env,
      stdio: ["ignore", fh.fd, fh.fd],
      detached: true,
    });
    child.unref();
    await fh.close();
    const rec = {id: svc.id, name: svc.name || svc.id, command: svc.command, cwd: svc.cwd || "/home/agent", pid: child.pid, startedAt: Date.now(), logFile, child};
    running.set(svc.id, rec);
    child.once("exit", () => {
      if (running.get(svc.id)?.child === child) running.delete(svc.id);
    });
    return {ok: true, id: svc.id, pid: child.pid, running: true, logFile};
  }

  async function stopService(id) {
    validateId(id);
    const rec = running.get(id);
    if (!rec) return {ok: true, id, stopped: true};
    running.delete(id);
    try { process.kill(-rec.pid, "SIGTERM"); } catch { try { process.kill(rec.pid, "SIGTERM"); } catch {} }
    return {ok: true, id, stopped: true};
  }

  async function readServiceLog(id, maxBytes = 32768) {
    try {
      const fh = await openLog(id, constants.O_RDONLY);
      try {
        const st = await fh.stat();
        const start = Math.max(0, st.size - maxBytes);
        const buf = Buffer.alloc(st.size - start);
        await fh.read(buf, 0, buf.length, start);
        return buf.toString("utf8");
      } finally { await fh.close(); }
    } catch (err) { if (err.code === "ENOENT") return ""; throw err; }
  }

  function listServices() {
    return [...running.values()].map(r => ({
      id: r.id, name: r.name, pid: r.pid, startedAt: r.startedAt, running: r.child?.exitCode === null, logFile: r.logFile,
    }));
  }

  return {startService, stopService, readServiceLog, listServices};
}
