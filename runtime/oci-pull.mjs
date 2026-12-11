import fs from "node:fs/promises";
import {createWriteStream} from "node:fs";
import path from "node:path";
import {pipeline} from "node:stream/promises";
import {createHash} from "node:crypto";
import {Readable} from "node:stream";
import {execFile} from "node:child_process";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);

/**
 * 纯 Node.js OCI Registry v2 镜像拉取与 LXC/官方 Rootfs 解析器。
 * 支持 Docker Hub、ghcr.io、quay.io 与自定义镜像站，自动按架构（arm64/amd64）选择清单、
 * 处理 OCI whiteout (.wh.*) 删除标记并合层解压为可直接启动的 Linux rootfs。
 */
export function parseOciImageRef(rawRef) {
  const clean = String(rawRef || "").trim();
  if (!clean) throw new Error("镜像名称不能为空");
  let withoutDigest = clean;
  let digest = "";
  const atIdx = clean.indexOf("@");
  if (atIdx > 0) {
    if (!/^sha256:[a-f0-9]{64}$/.test(clean.slice(atIdx + 1))) throw new Error("无效的 manifest digest");
    withoutDigest = clean.slice(0, atIdx);
    digest = clean.slice(atIdx + 1).trim();
  }
  const slashIdx = withoutDigest.indexOf("/");
  let registry = "registry-1.docker.io";
  let remainder = withoutDigest;
  if (slashIdx > 0) {
    const first = withoutDigest.slice(0, slashIdx);
    if (first.includes(".") || first.includes(":") || first === "localhost") {
      registry = first === "docker.io" ? "registry-1.docker.io" : first;
      remainder = withoutDigest.slice(slashIdx + 1);
    }
  }
  let tag = digest ? "" : "latest";
  const lastColon = remainder.lastIndexOf(":");
  const lastSlash = remainder.lastIndexOf("/");
  if (lastColon > lastSlash) {
    tag = remainder.slice(lastColon + 1) || "latest";
    remainder = remainder.slice(0, lastColon);
  }
  const repo = registry === "registry-1.docker.io" && !remainder.includes("/")
    ? `library/${remainder}`
    : remainder;
  if (!/^[a-z0-9._/-]+$/i.test(repo)) throw new Error(`无效的 OCI 镜像路径: ${repo}`);
  return {registry, repo, reference: digest || tag, tag: tag || digest};
}

export function parseWwwAuthenticate(header) {
  const s = String(header || "").trim();
  if (!/^Bearer\s+/i.test(s)) return null;
  const out = {};
  const re = /([a-zA-Z0-9_]+)="([^"]*)"/g;
  let m;
  while ((m = re.exec(s)) !== null) out[m[1]] = m[2];
  return out.realm ? out : null;
}

async function fetchRegistry(url, headers = {}, tokenRef = {token: ""}) {
  const makeHeaders = () => ({
    ...headers,
    ...(tokenRef.token ? {Authorization: `Bearer ${tokenRef.token}`} : {}),
  });
  let res = await fetch(url, {headers: makeHeaders(), redirect: "follow"});
  if (res.status === 401) {
    const challenge = parseWwwAuthenticate(res.headers.get("www-authenticate"));
    if (challenge) {
      const tokenUrl = new URL(challenge.realm);
      if (challenge.service) tokenUrl.searchParams.set("service", challenge.service);
      if (challenge.scope) tokenUrl.searchParams.set("scope", challenge.scope);
      const tRes = await fetch(tokenUrl, {redirect: "follow"});
      if (tRes.ok) {
        const tJson = await tRes.json();
        tokenRef.token = tJson.token || tJson.access_token || "";
        res = await fetch(url, {headers: makeHeaders(), redirect: "follow"});
      }
    }
  }
  return res;
}

export function selectPlatformManifest(indexJson, targetArch = "arm64") {
  const manifests = Array.isArray(indexJson?.manifests) ? indexJson.manifests : [];
  const [arch, variant] = targetArch.split("/");
  const architecture = ({aarch64: "arm64", x86_64: "amd64", armhf: "arm", armv7l: "arm", x86: "386"})[arch] || arch;
  const expected = variant || (architecture === "arm64" ? "v8" : ["armv7l", "armhf"].includes(arch) ? "v7" : undefined);
  const match = manifests.find(({platform: p}) => p?.os === "linux" && p.architecture === architecture &&
    (p.variant || (architecture === "arm64" ? "v8" : undefined)) === expected);
  if (match) return match;
  const supported = manifests.map(({platform: p}) => [p?.os, p?.architecture, p?.variant].filter(Boolean).join("/"));
  throw new Error(`镜像缺少 linux/${targetArch}，支持的平台：${supported.join(", ")}`);
}

/** 处理 OCI layer 解压前后的 whiteout 标记（.wh..wh..opq 清空目录，.wh.<name> 删除单文件）。 */
export async function applyOciWhiteouts(targetRoot, layerEntries) {
  for (const rawEntry of layerEntries) {
    const norm = String(rawEntry);
    if (path.isAbsolute(norm) || norm.split("/").some(s => s === "..")) throw new Error("非法 whiteout 路径");
    const base = path.basename(norm);
    if (!base.startsWith(".wh.")) continue;
    let dir = path.resolve(targetRoot);
    for (const part of path.dirname(norm).split("/").filter(s => s && s !== ".")) {
      dir = path.join(dir, part);
      try { await fs.mkdir(dir); } catch (e) { if (e.code !== "EEXIST") throw e; }
      if (!(await fs.lstat(dir)).isDirectory()) throw new Error("非法 whiteout 父目录");
    }
    if (base === ".wh..wh..opq") {
      for (const name of await fs.readdir(dir)) await fs.rm(path.join(dir, name), {recursive: true});
    } else {
      const victim = base.slice(4);
      if (!victim || victim === "." || victim === "..") throw new Error("非法 whiteout 目标");
      await fs.rm(path.join(dir, victim), {recursive: true, force: true});
    }
  }
}

/** 查询镜像站 LXC 目录中指定发行版的全部在线可用版本号/代号列表（按最新版本降序返回）。 */
export async function listLxcDistroVersions({lxcDistroKey, mirrorPreset = "tuna"} = {}) {
  const key = String(lxcDistroKey || "").trim().toLowerCase().replace(/[^a-z0-9_-]/g, "");
  if (!key) throw new Error("缺少发行版标识");
  const bases = mirrorPreset === "ustc"
    ? ["https://mirrors.ustc.edu.cn/lxc-images/images", "https://images.linuxcontainers.org/images"]
    : mirrorPreset === "official" || mirrorPreset === "aliyun"
      ? ["https://images.linuxcontainers.org/images", "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images"]
      : ["https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images", "https://images.linuxcontainers.org/images"];
  let lastErr = null;
  for (const base of bases) {
    try {
      const url = `${base}/${key}/`;
      const res = await fetch(url, {redirect: "follow"});
      if (!res.ok) {
        lastErr = new Error(`HTTP ${res.status}`);
        continue;
      }
      const html = await res.text();
      const versions = parseLxcVersionIndexHtml(html);
      if (versions.length) return {ok: true, source: url, versions};
    } catch (err) {
      lastErr = err;
    }
  }
  throw new Error(`未能获取 ${key} 在线版本列表：${lastErr?.message || "目录为空"}`);
}

export function parseLxcVersionIndexHtml(html) {
  const raw = [...String(html || "").matchAll(/href="([a-zA-Z0-9._-]+)\/"/g)]
    .map(m => m[1])
    .filter(name => name && name !== ".." && !name.startsWith(".") && !name.startsWith("?"));
  const uniq = [...new Set(raw)];
  uniq.sort((a, b) => b.localeCompare(a, undefined, {numeric: true, sensitivity: "base"}));
  return uniq;
}

export function parseLxcBuildDirsHtml(html) {
  const raw = [...String(html || "").matchAll(/href="([0-9]{8}_[0-9]{2}(?::|%3[aA])[0-9]{2})\/?"/g)]
    .map(m => m[1]);
  const uniq = [...new Set(raw)];
  uniq.sort((a, b) => decodeURIComponent(a).localeCompare(decodeURIComponent(b)));
  return uniq;
}

/** 自动解析 LXC 目录索引 URL（如清华镜像站 default/）到最新构建的 rootfs.tar.xz 下载链接。 */
export async function resolveLxcRootfsUrl(indexUrl) {
  const clean = String(indexUrl || "").trim();
  if (!clean.endsWith("/")) return clean;
  const res = await fetch(clean, {redirect: "follow"});
  if (!res.ok) throw new Error(`拉取发行版镜像目录失败 (HTTP ${res.status})`);
  const html = await res.text();
  const dirs = parseLxcBuildDirsHtml(html);
  if (!dirs.length) throw new Error("未在镜像目录中找到可用发行版构建版本");
  const latest = dirs[dirs.length - 1];
  const base = `${clean}${latest}/`;
  const subRes = await fetch(base, {redirect: "follow"});
  if (!subRes.ok) throw new Error(`拉取版本目录失败 (HTTP ${subRes.status})`);
  const subHtml = await subRes.text();
  for (const name of ["rootfs.tar.xz", "rootfs.tar.gz", "rootfs.tar.zst"]) {
    if (subHtml.includes(name)) return `${base}${name}`;
  }
  throw new Error("未在版本目录中找到 rootfs 压缩包");
}

/** 按文件魔数识别归档压缩格式，避免依赖后缀名。 */
export async function detectArchiveCompression(filePath) {
  const fh = await fs.open(filePath, "r");
  try {
    const buf = Buffer.alloc(6);
    const {bytesRead} = await fh.read(buf, 0, 6, 0);
    if (bytesRead >= 6 && buf[0] === 0xfd && buf[1] === 0x37 && buf[2] === 0x7a && buf[3] === 0x58 && buf[4] === 0x5a && buf[5] === 0x00) {
      return "xz";
    }
    if (bytesRead >= 2 && buf[0] === 0x1f && buf[1] === 0x8b) return "gz";
    if (bytesRead >= 3 && buf[0] === 0x42 && buf[1] === 0x5a && buf[2] === 0x68) return "bz2";
    if (bytesRead >= 4 && buf[0] === 0x28 && buf[1] === 0xb5 && buf[2] === 0x2f && buf[3] === 0xfd) return "zst";
    return "tar";
  } finally {
    await fh.close();
  }
}

/** 在受限暂存目录内解压 RootFS 归档（支持 .tar.xz / .tar.gz / .tar.bz2 / .tar.zst / .tar）。 */
export async function extractRootfsArchiveInStage({archivePath, destDir, allowedRoot = "/opt/solbraid-oci-stage"} = {}) {
  const cleanRoot = path.resolve(allowedRoot);
  const absArchive = path.resolve(String(archivePath || ""));
  const absDest = path.resolve(String(destDir || ""));
  if (!absArchive.startsWith(cleanRoot + path.sep) || !absDest.startsWith(cleanRoot + path.sep)) {
    throw new Error("解压路径超出允许的暂存目录范围");
  }
  const kind = await detectArchiveCompression(absArchive);
  await fs.mkdir(absDest, {recursive: true});
  const tarArgs = kind === "xz"
    ? ["-xJf", absArchive, "-C", absDest, "--no-same-owner"]
    : kind === "gz"
      ? ["-xzf", absArchive, "-C", absDest, "--no-same-owner"]
      : kind === "bz2"
        ? ["-xjf", absArchive, "-C", absDest, "--no-same-owner"]
        : kind === "zst"
          ? ["--zstd", "-xf", absArchive, "-C", absDest, "--no-same-owner"]
          : ["-xf", absArchive, "-C", absDest, "--no-same-owner"];
  const env = {
    ...process.env,
    PATH: `/opt/galiais-codex/usr/lib/chatgpt/resources:${process.env.PATH || "/usr/local/bin:/usr/bin:/bin"}`,
  };
  await execFileAsync("tar", tarArgs, {env, maxBuffer: 32 * 1024 * 1024, timeout: 600_000});
  return {ok: true, compression: kind, destDir: absDest};
}

/** 拉取 OCI 镜像并合层解包到 destDir（要求 destDir 已存在为空目录）。 */
export async function pullOciImageToRootfs({imageRef, destDir, arch = "arm64", tempDir, onProgress = () => {}}) {
  const ref = parseOciImageRef(imageRef);
  const tokenRef = {token: ""};
  const acceptIndex = [
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
  ].join(", ");

  onProgress(`正在查询镜像清单 ${ref.registry}/${ref.repo}:${ref.reference} ...`);
  const manifestUrl = `https://${ref.registry}/v2/${ref.repo}/manifests/${encodeURIComponent(ref.reference)}`;
  let mRes = await fetchRegistry(manifestUrl, {Accept: acceptIndex}, tokenRef);
  if (!mRes.ok) throw new Error(`获取 OCI 清单失败 (HTTP ${mRes.status}): ${await mRes.text().catch(() => "")}`);
  async function readManifest(response, digest) {
    const bytes = Buffer.from(await response.arrayBuffer());
    if (digest && "sha256:" + createHash("sha256").update(bytes).digest("hex") !== digest) throw new Error("manifest digest 不匹配");
    return JSON.parse(bytes.toString("utf8"));
  }
  let manifest = await readManifest(mRes, ref.reference.includes(":") ? ref.reference : null);

  if (Array.isArray(manifest.manifests)) {
    const picked = selectPlatformManifest(manifest, arch);
    if (!/^sha256:[0-9a-f]{64}$/.test(picked.digest)) throw new Error("平台清单的 digest 无效");
    onProgress(`已匹配 ${picked.platform?.architecture || arch} 清单，正在拉取层信息...`);
    mRes = await fetchRegistry(`https://${ref.registry}/v2/${ref.repo}/manifests/${picked.digest}`, {Accept: acceptIndex}, tokenRef);
    if (!mRes.ok) throw new Error(`获取架构清单失败 (HTTP ${mRes.status})`);
    manifest = await readManifest(mRes, picked.digest);
  }

  const layers = Array.isArray(manifest.layers) ? manifest.layers : [];
  if (!layers.length) throw new Error("OCI 镜像未包含任何文件系统层");
  await fs.mkdir(destDir, {recursive: true});
  await fs.mkdir(tempDir, {recursive: true});

  if ((await fs.readdir(destDir)).length) throw new Error("需要空的 OCI 暂存目录");
  const blobs = await fs.mkdtemp(path.join(tempDir, "layers-"));
  try {
    for (let i = 0; i < layers.length; i++) {
      const layer = layers[i];
      const digest = layer.digest;
      if (!/^sha256:[0-9a-f]{64}$/.test(digest) || !Number.isSafeInteger(layer.size) || layer.size < 0) {
        throw new Error("OCI layer digest / size 描述无效");
      }
      const blobFile = path.join(blobs, `layer-${i}.tar`);
      onProgress(`正在下载并解压层 ${i + 1}/${layers.length} (${Math.round((layer.size || 0) / 1024)} KB)...`);
      const bRes = await fetchRegistry(`https://${ref.registry}/v2/${ref.repo}/blobs/${digest}`, {}, tokenRef);
      if (!bRes.ok || !bRes.body) throw new Error(`下载镜像层 ${i + 1} 失败 (HTTP ${bRes.status})`);
      const hash = createHash("sha256");
      let size = 0;
      await pipeline(Readable.fromWeb(bRes.body), async function* (source) {
        for await (const chunk of source) {
          size += chunk.length;
          if (size > layer.size) throw new Error("OCI layer size 不匹配");
          hash.update(chunk);
          yield chunk;
        }
      }, createWriteStream(blobFile));
      if (size !== layer.size || "sha256:" + hash.digest("hex") !== digest) throw new Error("OCI layer digest / size 不匹配");

      const tarEnv = {
        ...process.env,
        PATH: `/opt/galiais-codex/usr/lib/chatgpt/resources:${process.env.PATH || "/usr/local/bin:/usr/bin:/bin"}`,
      };
      const {stdout: listOut} = await execFileAsync("tar", ["-tf", blobFile], {env: tarEnv, maxBuffer: 32 * 1024 * 1024});
      const entries = listOut.split("\n").filter(Boolean);
      const whiteouts = entries.filter(e => path.posix.basename(e.replace(/\/$/, "")).startsWith(".wh."));
      if (whiteouts.length) await applyOciWhiteouts(destDir, whiteouts);

      await execFileAsync("tar", [
        "-xf", blobFile,
        "-C", destDir,
        "--exclude=.wh.*",
        "--exclude=*/.wh.*",
        "--no-same-owner",
      ], {env: tarEnv, maxBuffer: 16 * 1024 * 1024});
      await fs.rm(blobFile, {force: true}).catch(() => {});
    }
  } catch (error) {
    for (const name of await fs.readdir(destDir)) await fs.rm(path.join(destDir, name), {recursive: true});
    throw error;
  } finally {
    await fs.rm(blobs, {recursive: true, force: true});
  }
  return {ok: true, layers: layers.length, registry: ref.registry, repo: ref.repo, reference: ref.reference};
}
