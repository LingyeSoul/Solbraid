// Solbraid 编译器历史版本实时索引解析器（支持 Go / Zig / Node / Java Temurin / Rust / Python / pnpm / Bun / APT）。
// 自动拉取官方/镜像发布清单并做 15 分钟本地缓存，提供精确版本、渠道标签、包大小与 SHA-256 校验值。
import fs from "node:fs/promises";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {githubDownloadUrl, downloadText, readDownloadNetwork} from "./download-network.mjs";
import {AsyncLocalStorage} from "node:async_hooks";
import {createHash, randomUUID} from "node:crypto";

const requests = new AsyncLocalStorage();
const descending = (a, b) => b.localeCompare(a, undefined, {numeric: true});
function cacheContext() {
  return createHash("sha256").update(JSON.stringify({schema: 7, arch: process.arch, platform: process.platform, network: requests.getStore()?.config || {}})).digest("hex");
}

function preferCnMirror(dlNet = {}) {
  return Boolean(
    (dlNet?.npmRegistry || "").includes("npmmirror") ||
    (dlNet?.pypiIndexUrl || "").includes("tuna.tsinghua") ||
    (dlNet?.pypiIndexUrl || "").includes("aliyun") ||
    (dlNet?.pypiIndexUrl || "").includes("ustc"),
  );
}

const execFileAsync = promisify(execFile);
const CACHE_TTL_MS = 15 * 60_000;
export const VALID_VERSION_RE = /^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$/;

export function assertSafeVersion(ver) {
  const v = String(ver || "").trim();
  if (!v || !VALID_VERSION_RE.test(v)) throw new Error(`版本号格式无效：${ver}`);
  return v;
}

async function readVersionCache(home, id, maxAge = CACHE_TTL_MS) {
  const file = path.join(home, ".galiais", "toolchains", "version-cache", `${id}.json`);
  try {
    const data = JSON.parse(await fs.readFile(file, "utf8"));
    if (data?.context === cacheContext() && Date.now() - Number(data.fetchedAt || 0) < maxAge && Array.isArray(data.versions)) {
      return data.versions;
    }
  } catch {}
  return null;
}

async function writeVersionCache(home, id, versions) {
  const dir = path.join(home, ".galiais", "toolchains", "version-cache");
  await fs.mkdir(dir, {recursive: true, mode: 0o700});
  const dest = path.join(dir, `${id}.json`), tmp = `${dest}.${randomUUID()}.tmp`;
  try {
    await fs.writeFile(tmp, JSON.stringify({context: cacheContext(), fetchedAt: Date.now(), versions}), {mode: 0o600});
    await fs.rename(tmp, dest);
  } finally { await fs.rm(tmp, {force: true}); }
}

async function fetchJson(url, timeoutMs = 20_000) {
  return JSON.parse(await fetchText(url, timeoutMs));
}

async function fetchText(url, timeoutMs = 20_000) {
  return downloadText(url, {...requests.getStore(), timeoutMs});
}

async function fetchGoVersions(dlNet = {}) {
  const goArch = process.arch === "arm64" ? "arm64" : "amd64";
  const cn = preferCnMirror(dlNet);
  const mirrors = cn
    ? ["https://golang.google.cn/dl", "https://go.dev/dl"]
    : ["https://go.dev/dl", "https://golang.google.cn/dl"];
  for (const base of mirrors) {
    try {
      const releases = await fetchJson(`${base}/?mode=json&include=all`, 18_000);
      const out = [];
      const seenMinor = new Map();
      for (const rel of releases) {
        if (!rel?.version || !Array.isArray(rel.files)) continue;
        const ver = String(rel.version).replace(/^go/, "");
        // 默认列表仅展示正式稳定版与历史正式归档版，过滤 beta/rc 预发布版（高级用户仍可手动输入）
        if (!rel.stable || !/^\d+\.\d+(?:\.\d+)?$/.test(ver)) continue;
        const file = rel.files.find(x => x.os === "linux" && x.arch === goArch && x.kind === "archive" && x.filename.endsWith(".tar.gz"));
        if (!file) continue;
        const minor = ver.split(".").slice(0, 2).join(".");
        const cnt = seenMinor.get(minor) || 0;
        if (cnt >= 3) continue; // 每个次版本保留最新 3 个修订版，兼顾新旧历史覆盖
        seenMinor.set(minor, cnt + 1);
        const altBases = [...mirrors.filter(m => m !== base), "https://mirrors.aliyun.com/golang"];
        out.push({
          version: ver,
          channel: out.length < 2 ? "stable" : "archive",
          url: `${base}/${file.filename}`,
          fallbackUrls: altBases.map(b => `${b}/${file.filename}`),
          filename: file.filename,
          sha256: file.sha256 || "",
          sizeBytes: Number(file.size) || 0,
        });
        if (out.length >= 24) break;
      }
      if (out.length) return out;
    } catch {}
  }
  throw new Error("无法获取 Go 官方历史版本列表，请检查网络连接或切换镜像源");
}

async function fetchZigVersions() {
  const gnuArch = process.arch === "arm64" ? "aarch64" : "x86_64";
  const key = `${gnuArch}-linux`;
  const idx = await fetchJson("https://ziglang.org/download/index.json");
  const stableList = [];
  let masterItem = null;
  for (const [ver, entry] of Object.entries(idx || {})) {
    const asset = entry?.[key];
    if (!asset?.tarball) continue;
    const item = {
      version: ver === "master" ? (entry.version || "master") : ver,
      channel: ver === "master" ? "nightly" : (stableList.length === 0 ? "stable" : "archive"),
      url: asset.tarball,
      filename: path.basename(asset.tarball),
      sha256: asset.shasum || "",
      sizeBytes: Number(asset.size) || 0,
    };
    if (ver === "master") masterItem = item;
    else stableList.push(item);
  }
  // 正式版本优先排列，master/dev 开发版置于末尾，避免误选每日构建
  return masterItem ? [...stableList, masterItem] : stableList;
}

async function fetchNodeVersions(dlNet = {}) {
  const nodeArch = process.arch === "arm64" ? "arm64" : "x64";
  const preferCn = (dlNet.npmRegistry || "").includes("npmmirror");
  const bases = preferCn
    ? ["https://npmmirror.com/mirrors/node", "https://nodejs.org/dist"]
    : ["https://nodejs.org/dist", "https://npmmirror.com/mirrors/node"];
  for (const base of bases) {
    try {
      const list = await fetchJson(`${base}/index.json`);
      const out = [];
      const seenMajor = new Map();
      for (const item of list) {
        const ver = String(item?.version || "").replace(/^v/, "");
        // 严格过滤 alpha/beta/rc/nightly 预发布构建，仅列正式发布版本
        if (!/^\d+\.\d+\.\d+$/.test(ver)) continue;
        const major = Number(ver.split(".")[0]) || 0;
        if (major < 16 || (Array.isArray(item.files) && !item.files.includes(`linux-${nodeArch}`))) continue;
        const cnt = seenMajor.get(major) || 0;
        if (cnt >= 3) continue;
        seenMajor.set(major, cnt + 1);
        const filename = `node-v${ver}-linux-${nodeArch}.tar.gz`;
        const altBase = bases.find(b => b !== base);
        out.push({
          version: ver,
          channel: item.lts ? `LTS (${item.lts})` : (out.length === 0 ? "current" : "archive"),
          url: `${base}/v${ver}/${filename}`,
          fallbackUrls: altBase ? [`${altBase}/v${ver}/${filename}`] : [],
          shasumsUrl: `https://nodejs.org/dist/v${ver}/SHASUMS256.txt`,

          filename,
          sha256: "",
          sizeBytes: 42 * 1024 * 1024,
        });
        if (out.length >= 24) break;
      }
      if (out.length) return out;
    } catch {}
  }
  throw new Error("无法获取 Node.js 版本索引");
}

async function fetchJavaVersions(features = [25, 21, 17, 11, 8]) {
  const jdkArch = process.arch === "arm64" ? "aarch64" : "x64";
  const ltsSet = new Set([25, 21, 17, 11, 8]);
  const results = await Promise.all(features.map(async feat => {
    try {
      const arr = await fetchJson(`https://api.adoptium.net/v3/assets/latest/${feat}/hotspot?architecture=${jdkArch}&image_type=jdk&os=linux&vendor=eclipse`, 12_000);
      const pkg = arr?.[0]?.binary?.package;
      const relName = arr?.[0]?.release_name || `${feat}`;
      if (!pkg?.link) return null;
      return {
        version: relName.replace(/^jdk-?/, ""),
        channel: ltsSet.has(feat) ? `LTS (JDK ${feat})` : `JDK ${feat}`,
        url: pkg.link,
        filename: pkg.name || `temurin-jdk-${feat}.tar.gz`,
        sha256: pkg.checksum || "",
        sizeBytes: Number(pkg.size) || 0,
      };
    } catch { return null; }
  }));
  const valid = results.filter(Boolean);
  if (valid.length) return valid;
  throw new Error("无法获取 Temurin JDK 发布清单，请检查下载网络配置");
}

async function fetchPnpmVersions(dlNet = {}) {
  const bases = [dlNet.npmRegistry || "https://registry.npmjs.org"].filter(Boolean);
  for (const base of bases) {
    try {
      const meta = await fetchJson(`${base.replace(/\/+$/, "")}/pnpm`, 12_000);
      const vers = Object.keys(meta.versions || {}).filter(v => /^\d+\.\d+\.\d+$/.test(v)).sort(descending);
      const out = [];
      const seenMinor = new Map();
      const latest = meta["dist-tags"]?.latest;
      const ordered = vers.includes(latest) ? [latest, ...vers.filter(v => v !== latest)] : vers;
      for (const v of ordered) {
        const major = Number(v.split(".")[0]);
        if (major < 8) break;
        const minor = v.split(".").slice(0, 2).join(".");
        if ((seenMinor.get(minor) || 0) >= 2) continue;
        seenMinor.set(minor, (seenMinor.get(minor) || 0) + 1);
        out.push({version: v, channel: v === meta["dist-tags"]?.latest ? "stable" : "archive", sizeBytes: 14 * 1024 * 1024});
        if (out.length >= 18) break;
      }
      if (out.length) return out;
    } catch {}
  }
  throw new Error("无法获取 pnpm 版本列表，请检查 npm 源和代理设置");
}

function releaseChecksum(repo, url) {
  if (repo === "oven-sh/bun") return {shasumsUrl: new URL("SHASUMS256.txt", url).href};
  if (repo === "WebAssembly/wasi-sdk") {
    const tag = new URL(url).pathname.split("/").at(-2);
    return {digestApiUrl: "https://api.github.com/repos/WebAssembly/wasi-sdk/releases/tags/" + tag};
  }
  return {};
}

async function githubVersion(repo, tag, filename, version) {
  const release = await fetchJson(`https://api.github.com/repos/${repo}/releases/tags/${encodeURIComponent(tag)}`);
  const asset = release.assets?.find(a => a.name === filename);
  if (!asset?.browser_download_url) throw new Error(`上游未发布适用于本机的 ${filename}`);
  return {version, channel: "custom", url: asset.browser_download_url, filename, ...releaseChecksum(repo, asset.browser_download_url), sizeBytes: asset.size || 0,
    sha256: /^sha256:([a-f0-9]{64})$/i.exec(asset.digest || "")?.[1] || "",
    checksumUrl: release.assets.find(a => a.name === filename + ".sha256")?.browser_download_url || ""};
}

async function githubVersions(repo, assetName, versionFromTag, limit = 18) {
  let releases;
  try { releases = await fetchJson(`https://api.github.com/repos/${repo}/releases?per_page=${limit}`); }
  catch (error) {
    requests.getStore()?.signal?.throwIfAborted();
    const network = requests.getStore();
    const feed = await downloadText(`https://github.com/${repo}/releases.atom`, {...network, config: {...network.config, githubMirrorPrefix: ""}});
    const tags = [...new Set([...feed.matchAll(/\/releases\/tag\/([^"<]+)/g)].map(m => decodeURIComponent(m[1])))];
    const versions = tags.map(tag => ({tag, version: versionFromTag(tag)})).filter(v => v.version && VALID_VERSION_RE.test(v.version));
    if (!versions.length) throw error;
    return versions.slice(0, limit).map(({tag, version}, i) => {
      const filename = assetName(version);
      const url = `https://github.com/${repo}/releases/download/${encodeURIComponent(tag)}/${filename}`;
      return {version, channel: i ? "archive" : "stable", url, filename, sha256: "",
        ...releaseChecksum(repo, url),
        checksumUrl: repo === "JetBrains/kotlin" ? url + ".sha256" : "", sizeBytes: 0};
    });
  }
  const out = [];
  for (const release of releases) {
    if (release.draft || release.prerelease) continue;
    const version = versionFromTag(release.tag_name || "");
    if (!version || !VALID_VERSION_RE.test(version)) continue;
    const asset = release.assets?.find(a => a.name === assetName(version));
    if (!asset?.browser_download_url) continue;
    const sha = /^sha256:([a-f0-9]{64})$/i.exec(asset.digest || "")?.[1] || "";
    const checksum = release.assets?.find(a => a.name === asset.name + ".sha256");
    out.push({version, channel: out.length ? "archive" : "stable", url: asset.browser_download_url,
      ...releaseChecksum(repo, asset.browser_download_url), filename: asset.name, sha256: sha, checksumUrl: checksum?.browser_download_url || "", sizeBytes: asset.size || 0});
  }
  if (!out.length) throw new Error(`上游没有发布适用于 ${process.arch} 的 ${repo} 安装包`);
  return out;
}

async function fetchBunVersions() {
  const arch = process.arch === "arm64" ? "aarch64" : "x64-baseline";
  return githubVersions("oven-sh/bun", () => `bun-linux-${arch}.zip`, tag => /^bun-v(\d+\.\d+\.\d+)$/.exec(tag)?.[1]);
}

function xmlValue(xml, tag) { return new RegExp(`<${tag}[^>]*>([\\s\\S]*?)</${tag}>`).exec(xml)?.[1]?.trim() || ""; }

export function parseAndroidRepository(xml) {
  const packages = new Map();
  for (const match of xml.matchAll(/<remotePackage\s+path="([^"]+)"[^>]*>([\s\S]*?)<\/remotePackage>/g)) {
    const [, id, body] = match;
    if (/obsolete="true"/.test(match[0].split(">")[0]) || /<channelRef ref="channel-[1-9]/.test(body)) continue;
    const archives = [...body.matchAll(/<archive>([\s\S]*?)<\/archive>/g)].map(m => m[1]);
    const archive = archives.find(a => !xmlValue(a, "host-os") || xmlValue(a, "host-os") === "linux");
    if (!archive) continue;
    const filename = xmlValue(archive, "url");
    if (!filename || !/^[A-Za-z0-9._-]+$/.test(filename)) continue;
    const checksum = /<checksum type="(sha1|sha256)">([a-f0-9]+)<\/checksum>/i.exec(archive);
    const licenseId = /<uses-license ref="([^"]+)"/.exec(body)?.[1] || "";
    const license = [...xml.matchAll(/<license\s+id="([^"]+)"[^>]*>([\s\S]*?)<\/license>/g)].find(m => m[1] === licenseId)?.[2];
    // Match Android's TrimStringAdapter before hashing; hashing the raw XML text
    // produces licenses that Gradle and sdkmanager do not recognize as accepted.
    const licenseText = license?.replace(/&#x([a-f0-9]+);/gi, (_, n) => String.fromCodePoint(parseInt(n, 16)))
      .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
      .replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&amp;/g, "&")
      .replace(/\r\n?/g, "\n").replace(/(?<=\s)[ \t]*/g, "").replace(/(?<!\n)\n(?!\n)/g, " ").replace(/ +/g, " ").trim();
    packages.set(id, {id, url: `https://dl.google.com/android/repository/${filename}`, filename,
      ...(checksum ? {[checksum[1]]: checksum[2]} : {}), sizeBytes: Number(xmlValue(archive, "size")),
      licenseId, licenseHash: licenseText ? createHash("sha1").update(licenseText).digest("hex") : ""});
  }
  return packages;
}

async function androidRepository() {
  return parseAndroidRepository(await fetchText("https://dl.google.com/android/repository/repository2-3.xml"));
}

async function fetchAndroidSdkVersions() {
  const packages = await androidRepository();
  // Google CLI 23 replaced sdkmanager with a native x86_64 launcher.
  // Revision 19 is a Java launcher compatible with Linux ARM64.
  const cmd = packages.get(process.arch === "arm64" ? "cmdline-tools;19.0" : "cmdline-tools;latest");
  if (!cmd) throw new Error("Android 仓库缺少 Linux command-line tools");
  const bts = [...packages.keys()].filter(k => /^build-tools;\d+\.\d+\.\d+$/.test(k)).map(k => k.split(";")[1]).sort(descending);
  const apis = [...packages.keys()].filter(k => /^platforms;android-\d+$/.test(k)).map(k => k.split(";")[1]).sort(descending);
  return apis.slice(0, 12).map((version, i) => ({...cmd, version, channel: i ? "archive" : "stable",
    cmdlineToolsUrl: cmd.url, buildToolsVersion: bts.find(v => v === version.replace("android-", "") + ".0.0") || bts.find(v => v.startsWith(version.replace("android-", "") + ".")) || bts[0] || ""}));
}

export async function resolveAndroidPackages({home, ids, dlNet, env = process.env, signal}) {
  return requests.run({config: dlNet ?? await readDownloadNetwork(home), env, signal}, async () => {
    const packages = await androidRepository();
    return ids.map(id => {
      const key = process.arch === "arm64" && id === "cmdline-tools;latest" ? "cmdline-tools;19.0" : id;
      const pkg = packages.get(key);
      if (!pkg) throw new Error(`Android 上游未发布组件：${id}`);
      if (process.arch === "arm64" && /^(platform-tools|ndk;|cmake;|emulator)/.test(id))
        throw new Error(`Android 官方 ${id} 仅提供 x86_64 Linux 主机工具，无法在 ARM64 本机执行`);
      return {...pkg, id};
    });
  });
}

async function fetchGradleVersions(dlNet = {}) {
  const arr = await fetchJson("https://services.gradle.org/versions/all", 15_000);
  const cn = preferCnMirror(dlNet);
  const out = [];
  const seenMinor = new Map();
  for (const x of arr || []) {
    if (x.snapshot || x.nightly || x.releaseNightly || x.rcFor || x.milestoneFor || x.broken || !x.downloadUrl) continue;
    const ver = String(x.version || "").trim();
    if (!/^\d+\.\d+(?:\.\d+)?$/.test(ver)) continue;
    const major = Number(ver.split(".")[0]) || 0;
    if (major < 7) break;
    const minor = ver.split(".").slice(0, 2).join(".");
    const cnt = seenMinor.get(minor) || 0;
    if (cnt >= 2) continue;
    seenMinor.set(minor, cnt + 1);
    const ghUrl = `https://github.com/gradle/gradle-distributions/releases/download/v${ver}/gradle-${ver}-bin.zip`;
    const tencentUrl = `https://mirrors.cloud.tencent.com/gradle/gradle-${ver}-bin.zip`;
    const primaryUrl = cn
      ? tencentUrl
      : ((requests.getStore()?.config.githubMirrorPrefix && x.downloadUrl.startsWith("https://services.gradle.org/")) ? ghUrl : x.downloadUrl);
    const fallbacks = cn ? [x.downloadUrl, ghUrl] : [ghUrl, tencentUrl].filter(u => u !== primaryUrl);
    out.push({
      version: ver,
      channel: out.length === 0 ? "stable" : "archive",
      url: primaryUrl,
      fallbackUrls: fallbacks,
      checksumUrl: x.checksumUrl || `${x.downloadUrl}.sha256`,
      filename: `gradle-${ver}-bin.zip`,
      sha256: "",
      sizeBytes: 135 * 1024 * 1024,
    });
    if (out.length >= 24) break;
  }
  if (out.length) return out;
  throw new Error("无法获取 Gradle 官方历史版本列表");
}

async function fetchKotlinVersions() {
  return githubVersions("JetBrains/kotlin", ver => `kotlin-compiler-${ver}.zip`, tag => /^v(\d+\.\d+\.\d+)$/.exec(tag)?.[1]);
}

async function fetchMavenVersions(dlNet = {}) {
  const preferCn = (dlNet.npmRegistry || "").includes("npmmirror");
  const bases = preferCn
    ? ["https://maven.aliyun.com/repository/public", "https://repo.maven.apache.org/maven2"]
    : ["https://repo.maven.apache.org/maven2", "https://maven.aliyun.com/repository/public"];
  for (const base of bases) {
    try {
      const xml = await fetchText(`${base}/org/apache/maven/apache-maven/maven-metadata.xml`, 12_000);
      const vers = [...xml.matchAll(/<version>(\d+\.\d+\.\d+)<\/version>/g)].map(m => m[1]).sort(descending);
      const out = [];
      const seenMinor = new Map();
      for (const ver of vers) {
        const major = Number(ver.split(".")[0]) || 0;
        if (major < 3) break;
        const minor = ver.split(".").slice(0, 2).join(".");
        if ((seenMinor.get(minor) || 0) >= 3) continue;
        seenMinor.set(minor, (seenMinor.get(minor) || 0) + 1);
        const dlUrl = `${base}/org/apache/maven/apache-maven/${ver}/apache-maven-${ver}-bin.tar.gz`;
        const altBase = bases.find(b => b !== base);
        const altUrl = altBase ? `${altBase}/org/apache/maven/apache-maven/${ver}/apache-maven-${ver}-bin.tar.gz` : "";
        out.push({
          version: ver,
          channel: out.length === 0 ? "stable" : "archive",
          url: dlUrl,
          fallbackUrls: altUrl ? [altUrl] : [],
          checksumUrl: `${dlUrl.replace(base, "https://repo.maven.apache.org/maven2")}.sha512`,

          filename: `apache-maven-${ver}-bin.tar.gz`,
          sha256: "",
          sizeBytes: 9 * 1024 * 1024,
        });
        if (out.length >= 18) break;
      }
      if (out.length) return out;
    } catch {}
  }
  throw new Error("无法获取 Apache Maven 版本索引");
}

async function fetchDotnetVersions() {
  const rid = process.arch === "arm64" ? "linux-arm64" : "linux-x64";
  const idx = await fetchJson("https://builds.dotnet.microsoft.com/dotnet/release-metadata/releases-index.json", 15_000);
  const channels = (idx["releases-index"] || [])
    .filter(c => Number(String(c["channel-version"] || "0").split(".")[0]) >= 8)
    .slice(0, 4);
  const perCh = await Promise.all(channels.map(async ch => {
    try {
      const meta = await fetchJson(ch["releases.json"], 12_000);
      const isLts = String(ch["release-type"] || "").toLowerCase() === "lts";
      const out = [];
      for (const rel of (meta.releases || []).slice(0, 6)) {
        const sdk = rel?.sdk;
        const file = sdk?.files?.find(f => f.rid === rid && String(f.name || "").endsWith(".tar.gz"));
        if (!file?.url || !sdk?.version) continue;
        if (!/^\d+\.\d+\.\d+$/.test(sdk.version)) continue;
        out.push({
          version: sdk.version,
          channel: isLts ? `LTS (.NET ${ch["channel-version"]})` : `.NET ${ch["channel-version"]}`,
          url: file.url,
          filename: `dotnet-sdk-${sdk.version}-${rid}.tar.gz`,
          sha256: "",
          sha512: String(file.hash || "").toLowerCase(),
          sizeBytes: 215 * 1024 * 1024,
        });
        if (out.length >= 3) break;
      }
      return out;
    } catch { return []; }
  }));
  const merged = perCh.flat();
  if (merged.length) return merged;
  throw new Error("无法获取 .NET SDK 官方发布清单");
}

async function fetchDartVersions(dlNet = {}) {
  const dartArch = process.arch === "arm64" ? "arm64" : "x64";
  const preferCn = preferCnMirror(dlNet);
  const bases = preferCn
    ? ["https://storage.flutter-io.cn/dart-archive", "https://storage.googleapis.com/dart-archive"]
    : ["https://storage.googleapis.com/dart-archive", "https://storage.flutter-io.cn/dart-archive"];
  let dlBase = bases[0];
  let latest = null;
  for (const cand of bases) {
    try {
      latest = await fetchJson(`${cand}/channels/stable/release/latest/VERSION`, 15_000);
      if (latest?.version) { dlBase = cand; break; }
    } catch {}
  }
  if (!latest?.version) throw new Error("无法获取 Dart SDK 版本索引，请检查网络连接");
  const altBase = bases.find(b => b !== dlBase);
  const buildEntry = (ver, idx) => {
    const dlUrl = `${dlBase}/channels/stable/release/${ver}/sdk/dartsdk-linux-${dartArch}-release.zip`;
    const altUrl = altBase ? `${altBase}/channels/stable/release/${ver}/sdk/dartsdk-linux-${dartArch}-release.zip` : "";
    return {
      version: ver,
      channel: idx === 0 ? "stable" : "archive",
      url: dlUrl,
      fallbackUrls: altUrl ? [altUrl] : [],
      checksumUrl: `${dlUrl.replace(dlBase, "https://storage.googleapis.com/dart-archive")}.sha256sum`,

      filename: `dartsdk-linux-${dartArch}-${ver}.zip`,
      sha256: "",
      sizeBytes: 250 * 1024 * 1024,
    };
  };
  const current = assertSafeVersion(latest.version);
  const versions = new Set([current]);
  // Listing is lexicographic and paginated; always seed the actual latest release.
  if (!preferCn) {
    try {
      let token = "";
      do {
        const list = await fetchJson("https://storage.googleapis.com/storage/v1/b/dart-archive/o?prefix=channels/stable/release/&delimiter=/&maxResults=1000" + (token ? "&pageToken=" + encodeURIComponent(token) : ""));
        for (const p of list.prefixes || []) {
          const v = p.split("/").filter(Boolean).pop();
          if (/^3\.\d+\.\d+$/.test(v)) versions.add(v);
        }
        token = list.nextPageToken || "";
      } while (token);
    } catch {}
  }
  const seen = new Map();
  return [...versions].sort(descending).filter(v => {
    const minor = v.split(".").slice(0, 2).join(".");
    const count = seen.get(minor) || 0; seen.set(minor, count + 1); return count < 2;
  }).slice(0, 20).map(buildEntry);
}

async function fetchWasiSdkVersions() {
  const arch = process.arch === "arm64" ? "arm64" : "x86_64";
  return githubVersions("WebAssembly/wasi-sdk", ver => `wasi-sdk-${ver}-${arch}-linux.tar.gz`,
    tag => { const n = /^wasi-sdk-(\d+)$/.exec(tag)?.[1]; return Number(n) >= 24 ? n + ".0" : ""; });
}

function defaultRustVersions() {
  return [
    {version: "stable", channel: "channel", sizeBytes: 260 * 1024 * 1024},
    {version: "beta", channel: "channel", sizeBytes: 260 * 1024 * 1024},
    {version: "nightly", channel: "channel", sizeBytes: 280 * 1024 * 1024},
    {version: "1.90.0", channel: "archive", sizeBytes: 265 * 1024 * 1024},
    {version: "1.88.0", channel: "archive", sizeBytes: 262 * 1024 * 1024},
    {version: "1.86.0", channel: "archive", sizeBytes: 260 * 1024 * 1024},
    {version: "1.85.0", channel: "archive", sizeBytes: 260 * 1024 * 1024},
    {version: "1.84.1", channel: "archive", sizeBytes: 260 * 1024 * 1024},
    {version: "1.82.0", channel: "archive", sizeBytes: 255 * 1024 * 1024},
    {version: "1.80.1", channel: "archive", sizeBytes: 250 * 1024 * 1024},
  ];
}

function defaultPythonVersions() {
  return [
    {version: "3.14", channel: "stable", sizeBytes: 45 * 1024 * 1024},
    {version: "3.13", channel: "stable", sizeBytes: 42 * 1024 * 1024},
    {version: "3.12", channel: "stable", sizeBytes: 42 * 1024 * 1024},
    {version: "3.11", channel: "archive", sizeBytes: 40 * 1024 * 1024},
    {version: "3.10", channel: "archive", sizeBytes: 38 * 1024 * 1024},
    {version: "3.9", channel: "archive", sizeBytes: 36 * 1024 * 1024},
    {version: "3.8", channel: "archive", sizeBytes: 35 * 1024 * 1024},
  ];
}

async function fetchCppAptVersions() {
  try {
    const {stdout} = await execFileAsync("apt-cache", ["policy", "gcc", "clang", "cmake"], {timeout: 8000});
    const cand = /Candidate:\s*(\S+)/.exec(stdout)?.[1] || "ubuntu-24.04";
    return [{version: cand, channel: "apt-repo", sizeBytes: 320 * 1024 * 1024}];
  } catch {
    return [{version: "ubuntu-24.04", channel: "apt-repo", sizeBytes: 320 * 1024 * 1024}];
  }
}

/** 获取指定编译器的可用版本清单（含最新稳定版与历史归档版本），支持自定义版本。 */
export async function fetchAvailableVersions({home, id, dlNet, refresh = false, env = process.env, signal} = {}) {
  if (process.platform !== "linux" || !["arm64", "x64"].includes(process.arch)) throw new Error(`不支持的工具链平台：${process.platform}/${process.arch}`);
  if (!/^[a-z][a-z0-9-]*$/.test(id || "")) throw new Error("未知工具链");
  const config = dlNet ?? await readDownloadNetwork(home);
  return requests.run({config, env: {...env, HOME: home}, signal}, () => fetchVersionIndex({home, id, dlNet: config, refresh}));
}

async function fetchVersionIndex({home, id, dlNet, refresh}) {
  if (!refresh && id !== "cpp-apt") {
    const cached = await readVersionCache(home, id);
    if (cached) return {ok: true, id, cached: true, versions: cached};
  }
  let versions;
  switch (id) {
    case "go": versions = await fetchGoVersions(dlNet); break;
    case "zig": versions = await fetchZigVersions(); break;
    case "node": versions = await fetchNodeVersions(dlNet); break;
    case "java": versions = await fetchJavaVersions(); break;
    case "pnpm": versions = await fetchPnpmVersions(dlNet); break;
    case "bun": versions = await fetchBunVersions(dlNet); break;
    case "rust": versions = defaultRustVersions(); break;
    case "python": versions = defaultPythonVersions(); break;
    case "cpp-apt": versions = await fetchCppAptVersions(); break;
    case "android-sdk": versions = await fetchAndroidSdkVersions(); break;
    case "gradle": versions = await fetchGradleVersions(dlNet); break;
    case "kotlin": versions = await fetchKotlinVersions(dlNet); break;
    case "maven": versions = await fetchMavenVersions(dlNet); break;
    case "dotnet": versions = await fetchDotnetVersions(); break;
    case "dart": versions = await fetchDartVersions(dlNet); break;
    case "wasi-sdk": versions = await fetchWasiSdkVersions(dlNet); break;
    default: throw new Error(`未知工具链：${id}`);
  }
  requests.getStore()?.signal?.throwIfAborted();
  if (!versions.length) throw new Error(`未找到 ${id} 可用版本`);
  if (id === "bun" || id === "wasi-sdk") {
    const past = await readVersionCache(home, id, 30 * 86400_000) || [];
    for (const release of versions) {
      if (release.sha256) release.verifiedAt = Date.now();
      else {
        const official = past.find(p => p.url === release.url && p.filename === release.filename &&
          p.sha256 && Date.now() - p.verifiedAt < 30 * 86400_000);
        if (official) Object.assign(release, {sha256: official.sha256, verifiedAt: official.verifiedAt});
      }
    }
  }
  if (id !== "cpp-apt") await writeVersionCache(home, id, versions);
  return {ok: true, id, cached: false, versions};
}

/** 根据用户选择的版本（或自定义版本号）解析精确下载地址与 SHA-256/SHA-512。 */
export async function resolveVersionDownload({home, id, version, dlNet, env = process.env, signal} = {}) {
  const config = dlNet ?? await readDownloadNetwork(home);
  return requests.run({config, env: {...env, HOME: home}, signal}, () => resolveDownload({home, id, version, dlNet: config, env, signal}));
}

async function resolveDownload({home, id, version, dlNet, env, signal}) {
  const requested = version ? assertSafeVersion(version) : "";
  const {versions} = requested
    ? await fetchAvailableVersions({home, id, dlNet, env, signal}).catch(() => ({versions: []}))
    : await fetchAvailableVersions({home, id, dlNet, env, signal});
  if (!requested) {
    const picked = versions.find(v => /stable|lts|current|channel/i.test(v.channel)) || versions[0];
    if (!picked) throw new Error(`未找到 ${id} 可用版本`);
    return picked;
  }
  const normalizedReq = id === "android-sdk" && /^\d+$/.test(requested) ? `android-${requested}` : requested;
  const exact = versions.find(v => v.version === normalizedReq || v.version === normalizedReq.replace(/^v|^go/, ""));
  if (exact) return exact;
  signal?.throwIfAborted();
  // 支持用户输入不在缓存列表中的精确历史版本号
  const clean = normalizedReq.replace(/^v|^go/, "");
  const goArch = process.arch === "arm64" ? "arm64" : "amd64";
  const nodeArch = process.arch === "arm64" ? "arm64" : "x64";
  const gnuArch = process.arch === "arm64" ? "aarch64" : "x86_64";
  if (id === "java") {
    if (/^\d+$/.test(clean)) return (await fetchJavaVersions([Number(clean)]))[0];
    const arch = process.arch === "arm64" ? "aarch64" : "x64";
    const entries = await fetchJson(`https://api.adoptium.net/v3/assets/version/${encodeURIComponent("[" + clean + "," + clean + "]")}?architecture=${arch}&image_type=jdk&os=linux&vendor=eclipse`);
    const pkg = entries[0]?.binaries?.[0]?.package;
    if (!pkg?.link) throw new Error(`没有适用于本机架构的 JDK ${clean}`);
    return {version: clean, url: pkg.link, filename: pkg.name, sha256: pkg.checksum};
  }
  if (id === "go") {
    const cn = preferCnMirror(dlNet);
    const bases = cn ? ["https://golang.google.cn/dl", "https://go.dev/dl"] : ["https://go.dev/dl", "https://golang.google.cn/dl"];
    let releases = null;
    let usedBase = bases[0];
    for (const b of bases) {
      try { releases = await fetchJson(b + "/?mode=json&include=all"); usedBase = b; break; } catch {}
    }
    if (!releases) throw new Error("无法获取 Go 官方版本列表，请检查网络或镜像配置");
    const file = releases.find(r => r.version === "go" + clean)?.files?.find(f => f.os === "linux" && f.arch === goArch && f.kind === "archive");
    if (!file?.filename) throw new Error(`Go 官方未发布本机架构的 ${clean} 版本`);
    const altBases = [...bases.filter(b => b !== usedBase), "https://mirrors.aliyun.com/golang"];
    return {version: clean, channel: "custom", url: usedBase + "/" + file.filename, fallbackUrls: altBases.map(b => `${b}/${file.filename}`), filename: file.filename, sha256: file.sha256, sizeBytes: file.size};
  }
  if (id === "node") {
    const cn = preferCnMirror(dlNet);
    const base = cn ? "https://npmmirror.com/mirrors/node" : "https://nodejs.org/dist";
    const altBase = cn ? "https://nodejs.org/dist" : "https://npmmirror.com/mirrors/node";
    const filename = `node-v${clean}-linux-${nodeArch}.tar.gz`;
    return {version: clean, channel: "custom", url: `${base}/v${clean}/${filename}`, fallbackUrls: [`${altBase}/v${clean}/${filename}`], shasumsUrl: `https://nodejs.org/dist/v${clean}/SHASUMS256.txt`, filename, sha256: "", sizeBytes: 0};
  }
  if (id === "zig") {
    const index = await fetchJson("https://ziglang.org/download/index.json");
    const file = (index[clean] || Object.values(index).find(v => v.version === clean))?.[`${gnuArch}-linux`];
    if (!file?.tarball) throw new Error(`Zig 官方未发布本机架构的 ${clean} 版本`);
    return {version: clean, channel: "custom", url: file.tarball, filename: path.basename(file.tarball), sha256: file.shasum, sizeBytes: Number(file.size)};
  }
  if (id === "bun") {
    const arch = process.arch === "arm64" ? "aarch64" : "x64-baseline";
    return githubVersion("oven-sh/bun", "bun-v" + clean, `bun-linux-${arch}.zip`, clean);
  }
  if (id === "gradle") {
    const official = `https://services.gradle.org/distributions/gradle-${clean}-bin.zip`;
    const tencent = `https://mirrors.cloud.tencent.com/gradle/gradle-${clean}-bin.zip`;
    const primary = preferCnMirror(dlNet) ? tencent : official;
    return {version: clean, channel: "custom", url: primary, fallbackUrls: [primary === tencent ? official : tencent], checksumUrl: `${official}.sha256`, filename: `gradle-${clean}-bin.zip`, sha256: "", sizeBytes: 0};
  }
  if (id === "kotlin") {
    return githubVersion("JetBrains/kotlin", "v" + clean, `kotlin-compiler-${clean}.zip`, clean);
  }
  if (id === "maven") {
    const base = (dlNet.npmRegistry || "").includes("npmmirror") ? "https://maven.aliyun.com/repository/public" : "https://repo.maven.apache.org/maven2";
    const u = `${base}/org/apache/maven/apache-maven/${clean}/apache-maven-${clean}-bin.tar.gz`;
    return {version: clean, channel: "custom", url: u, checksumUrl: `${u.replace(base, "https://repo.maven.apache.org/maven2")}.sha512`, filename: `apache-maven-${clean}-bin.tar.gz`, sha256: "", sizeBytes: 0};
  }
  if (id === "dotnet") {
    const rid = process.arch === "arm64" ? "linux-arm64" : "linux-x64";
    const channel = clean.split(".").slice(0, 2).join(".");
    const meta = await fetchJson(`https://builds.dotnet.microsoft.com/dotnet/release-metadata/${channel}/releases.json`);
    const sdk = meta.releases?.flatMap(r => [r.sdk, ...(r.sdks || [])]).find(s => s?.version === clean);
    const file = sdk?.files?.find(f => f.rid === rid && f.name.endsWith(".tar.gz"));
    if (!file) throw new Error(`.NET 官方未发布本机架构的 SDK ${clean}`);
    return {version: clean, channel: "custom", url: file.url, filename: path.basename(file.url), sha512: file.hash};
  }
  if (id === "dart") {
    const dartArch = process.arch === "arm64" ? "arm64" : "x64";
    const dlBase = (dlNet.npmRegistry || "").includes("npmmirror") ? "https://storage.flutter-io.cn/dart-archive" : "https://storage.googleapis.com/dart-archive";
    const u = `${dlBase}/channels/stable/release/${clean}/sdk/dartsdk-linux-${dartArch}-release.zip`;
    return {version: clean, channel: "custom", url: u, checksumUrl: `${u.replace(dlBase, "https://storage.googleapis.com/dart-archive")}.sha256sum`, filename: `dartsdk-linux-${dartArch}-${clean}.zip`, sha256: "", sizeBytes: 0};
  }
  if (id === "wasi-sdk") {
    const arch = process.arch === "arm64" ? "arm64" : "x86_64";
    const ver = clean.includes(".") ? clean : clean + ".0";
    return githubVersion("WebAssembly/wasi-sdk", "wasi-sdk-" + clean.split(".")[0], `wasi-sdk-${ver}-${arch}-linux.tar.gz`, ver);
  }
  if (id === "android-sdk") {
    const version = `android-${clean.replace(/^android-/, "")}`;
    const pkg = (await androidRepository()).get(`platforms;${version}`);
    if (!pkg || !versions[0]?.buildToolsVersion) throw new Error(`无法解析 Android ${version} 的官方组件版本`);
    return {...versions[0], version};
  }
  return {version: requested, channel: "custom", url: "", filename: "", sha256: "", sizeBytes: 0};
}
