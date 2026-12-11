import fs from "node:fs/promises";
import {createReadStream, createWriteStream} from "node:fs";
import path from "node:path";
import {createHash} from "node:crypto";
import {spawn} from "node:child_process";
import {pipeline} from "node:stream/promises";
import {Readable, Transform} from "node:stream";
import {redactNetworkText} from "./download-network.mjs";

export const PARALLEL_MIN_BYTES = 8 * 1024 * 1024;
export const PARALLEL_STREAMS = 4;

export async function hashFile(file, algorithm, encoding = "hex") {
  const digest = createHash(algorithm);
  for await (const chunk of createReadStream(file)) digest.update(chunk);
  return digest.digest(encoding);
}

export function formatBytesCompact(bytes) {
  const n = Math.max(0, Number(bytes) || 0);
  if (n >= 1024 * 1024 * 1024) return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)} MB`;
  if (n >= 1024) return `${(n / 1024).toFixed(0)} KB`;
  return `${n} B`;
}

/** 解析 curl `--dump-header` 中最后一个真实上游 HTTP 响应块的状态码与 Content-Range。 */
export function parseLastHttpResponseHeaders(rawText) {
  const text = String(rawText || "");
  const blocks = text.split(/\r?\n\r?\n/).map(b => b.trim()).filter(Boolean);
  let lastStatus = 0;
  let lastBlock = "";
  for (const block of blocks) {
    const firstLine = block.split(/\r?\n/, 1)[0] || "";
    if (/^HTTP\/[0-9.]+\s+200\s+Connection\s+established/i.test(firstLine)) continue;
    const m = firstLine.match(/^HTTP\/[0-9.]+\s+(\d{3})\b/);
    if (m) {
      lastStatus = Number(m[1]);
      lastBlock = block;
    }
  }
  const rangeLines = lastBlock.split(/\r?\n/).filter(line => /^content-range:/i.test(line));
  const rangeMatch = rangeLines.length === 1 &&
    /^content-range:[ \t]*bytes[ \t]+(\d+)-(\d+)\/(\d+|\*)[ \t]*$/i.exec(rangeLines[0]);
  const lenMatch = lastBlock.match(/^content-length:\s*(\d+)/im);
  const acceptRanges = /^accept-ranges:\s*bytes\b/im.test(lastBlock);
  return {
    status: lastStatus,
    acceptRanges,
    contentLength: lenMatch ? Number(lenMatch[1]) : null,
    rangeStart: rangeMatch ? Number(rangeMatch[1]) : null,
    rangeEnd: rangeMatch ? Number(rangeMatch[2]) : null,
    totalSize: rangeMatch && rangeMatch[3] !== "*" ? Number(rangeMatch[3]) : null,
  };
}

export function formatDownloadError(error, {cachedBytes = 0, totalBytes = null} = {}) {
  const raw = redactNetworkText(error?.message || String(error || "下载失败")).trim();
  const cacheHint = cachedBytes > 0
    ? `，已保留断点缓存（${formatBytesCompact(cachedBytes)}${totalBytes ? ` / ${formatBytesCompact(totalBytes)}` : ""}），点击「继续下载」可继续`
    : "，请检查网络或代理设置后重试";
  if (/已取消更新|已取消下载/.test(raw)) return "已取消更新";
  if (/curl:\s*\(28\)|timed out|timeout|operation too slow|speed limit/i.test(raw)) {
    return `下载超时或连接停滞${cacheHint}`;
  }
  if (/curl:\s*\((?:18|56|52|35|55|92)\)|partial|reset by peer|unexpected eof|tls|ssl|http2/i.test(raw)) {
    return `网络连接中途断开${cacheHint}`;
  }
  if (/curl:\s*\((?:6|7)\)|could not resolve|failed to connect|connection refused/i.test(raw)) {
    return `无法连接下载服务器${cacheHint}`;
  }
  if (/curl:\s*\(22\)|http 4\d\d|http 5\d\d/i.test(raw)) {
    return `服务器响应异常（${raw.slice(0, 100)}）${cacheHint}`;
  }
  if (/校验失败/.test(raw)) return "下载文件校验失败，已清理损坏缓存，请重新下载";
  return cachedBytes > 0 ? `${raw.slice(0, 140)}${cacheHint}` : raw;
}

function cachePrefix(file) {
  const safeName = String(file.name || "file").replace(/[^a-zA-Z0-9._-]/g, "_");
  const digestTag = String(file.digest || "").replace(/[^a-zA-Z0-9]/g, "").slice(0, 16) || "nodigest";
  return `${safeName}.${digestTag}`;
}

export function readyCachePath(cacheDir, file) {
  return path.join(cacheDir, `${cachePrefix(file)}.ready`);
}

export async function measureCachedBytes(cacheDir, files) {
  if (!cacheDir || !Array.isArray(files) || !files.length) return 0;
  let total = 0;
  for (const file of files) {
    const prefix = cachePrefix(file);
    const ready = await fs.stat(path.join(cacheDir, `${prefix}.ready`)).catch(() => null);
    if (ready?.isFile()) {
      total += ready.size;
      continue;
    }
    const part = await fs.stat(path.join(cacheDir, `${prefix}.part`)).catch(() => null);
    if (part?.isFile()) total += part.size;
    for (let i = 0; i < PARALLEL_STREAMS; i++) {
      const seg = await fs.stat(path.join(cacheDir, `${prefix}.seg${i}`)).catch(() => null);
      if (seg?.isFile()) total += seg.size;
    }
  }
  return total;
}

async function appendFileContents(srcPath, destPath) {
  await pipeline(createReadStream(srcPath), createWriteStream(destPath, {flags: "a", mode: 0o600}));
}

function spawnTracked(cmd, args, options, owned, globalChildren, rangeChildren) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, {stdio: ["ignore", "pipe", "pipe"], ...options});
    globalChildren?.add(child);
    rangeChildren?.add(child);
    owned?.children?.add(child);
    if (owned && !owned.child) owned.child = child;
    let stdout = "", stderr = "";
    child.stdout?.on("data", d => { stdout = (stdout + d.toString("utf8")).slice(-2048); });
    child.stderr?.on("data", d => { stderr = (stderr + d.toString("utf8")).slice(-2048); });
    const killHard = () => { try { if (child.exitCode === null && child.signalCode === null) child.kill("SIGTERM"); } catch {} };
    if (owned?.cancelled) killHard();
    let timer = null;
    if (options.timeout > 0) {
      timer = setTimeout(() => { killHard(); }, options.timeout);
      timer.unref?.();
    }
    child.once("error", err => {
      if (timer) clearTimeout(timer);
      globalChildren?.delete(child);
      rangeChildren?.delete(child);
      owned?.children?.delete(child);
      if (owned?.child === child) owned.child = null;
      reject(err);
    });
    child.once("close", (code, signalName) => {
      if (timer) clearTimeout(timer);
      globalChildren?.delete(child);
      rangeChildren?.delete(child);
      owned?.children?.delete(child);
      if (owned?.child === child) owned.child = null;
      resolve({code, signal: signalName, stdout, stderr});
    });
  });
}

function isCurlRetryable(code, stderr, httpStatus = 0) {
  if ([6, 7, 18, 28, 35, 52, 55, 56, 92].includes(code)) return true;
  if ([429, 500, 502, 503, 504].includes(httpStatus)) return true;
  return /timed out|operation too slow|reset by peer|partial|http2|unexpected eof|tls|ssl|error:\s*(?:429|50[0234])/i.test(stderr || "");
}

async function sleepCancellable(ms, checkCancelled) {
  const deadline = Date.now() + ms;
  while (Date.now() < deadline) {
    checkCancelled();
    await new Promise(r => setTimeout(r, Math.min(250, deadline - Date.now())));
  }
  checkCancelled();
}

async function probeRangeSupport({curlBin, url, baseCurlArgs, env, owned, globalChildren, tmpDir}) {
  const hdrFile = path.join(tmpDir, `.probe-${Date.now()}-${Math.random().toString(16).slice(2, 8)}.hdr`);
  try {
    const res = await spawnTracked(curlBin, [
      ...baseCurlArgs,
      "--proto", "=http,https", "--proto-redir", "=http,https",
      "--max-time", "20", "--range", "0-0",
      "--dump-header", hdrFile, "--output", "/dev/null", url,
    ], {env, timeout: 25_000}, owned, globalChildren);
    if (res.code !== 0) return {supported: false, totalSize: null};
    const hdr = parseLastHttpResponseHeaders(await fs.readFile(hdrFile, "utf8").catch(() => ""));
    if (hdr.status === 206 && hdr.rangeStart === 0 && hdr.rangeEnd === 0 && Number.isSafeInteger(hdr.totalSize) && hdr.totalSize > 0) {
      return {supported: true, totalSize: hdr.totalSize};
    }
    return {supported: false, totalSize: hdr.contentLength || null};
  } finally {
    await fs.rm(hdrFile, {force: true}).catch(() => {});
  }
}

export async function mergeSegments(segments, destination, signal) {
  async function* contents() {
    for (const {segFile} of segments) yield* createReadStream(segFile);
  }
  await pipeline(contents(), createWriteStream(destination, {mode: 0o600}), {signal});
}

async function downloadParallelRanges({
  curlBin, urls, file, totalSize, cacheDir, baseCurlArgs, env,
  owned, globalChildren, checkCancelled, onProgress, onDetail, signal,
}) {
  const prefix = cachePrefix(file);
  const segCount = Math.min(PARALLEL_STREAMS, Math.max(2, Math.floor(totalSize / (2 * 1024 * 1024))));
  const chunkLen = Math.ceil(totalSize / segCount);
  const segments = [];
  for (let i = 0; i < segCount; i++) {
    const start = i * chunkLen;
    const end = Math.min(totalSize - 1, (i + 1) * chunkLen - 1);
    if (start > end) break;
    segments.push({
      index: i,
      start,
      end,
      length: end - start + 1,
      segFile: path.join(cacheDir, `${prefix}.seg${i}`),
      have: 0,
      activeChunk: null,
    });
  }
  // 校验已有分片缓存，越界则清空该分片，合法则直接续传
  const metaPath = path.join(cacheDir, `${prefix}.meta.json`);
  const prevMeta = await fs.readFile(metaPath, "utf8").then(JSON.parse).catch(() => null);
  const metaMatches = prevMeta?.rangeVersion === 2 && prevMeta.totalSize === totalSize && prevMeta?.segCount === segments.length && prevMeta?.digest === file.digest;
  if (!metaMatches) {
    for (const seg of segments) await fs.rm(seg.segFile, {force: true}).catch(() => {});
    await fs.writeFile(metaPath, JSON.stringify({rangeVersion: 2, totalSize, segCount: segments.length, digest: file.digest}), {mode: 0o600});
  }
  for (const seg of segments) {
    const st = await fs.stat(seg.segFile).catch(() => null);
    if (st?.isFile() && st.size > 0 && st.size <= seg.length) seg.have = st.size;
    else if (st) await fs.rm(seg.segFile, {force: true}).catch(() => {});
  }

  let urlIndex = 0;
  let mirrorFailures = 0;
  const rangeChildren = new Set();
  const rangeStop = new AbortController();
  let tracking = false;
  const reportBytes = async () => {
    if (tracking) return;
    tracking = true;
    try {
      let done = 0;
      for (const seg of segments) {
        done += seg.have;
        if (seg.activeChunk) {
          const cst = await fs.stat(seg.activeChunk).catch(() => null);
          if (cst?.isFile()) done += Math.min(cst.size, seg.length - seg.have);
        }
      }
      onProgress(done, totalSize);
    } finally {
      tracking = false;
    }
  };
  const timer = setInterval(() => { void reportBytes(); }, 350);
  timer.unref?.();

  const runSegment = async seg => {
    const maxConsecutiveFailures = 6;
    const maxTotalAttempts = 32;
    let consecutiveFailures = 0;
    for (let attempt = 0; attempt < maxTotalAttempts; attempt++) {
      checkCancelled();
      if (rangeStop.signal.aborted) return;
      if (seg.have >= seg.length) return;
      const rangeStart = seg.start + seg.have;
      const remaining = seg.length - seg.have;
      const chunkFile = path.join(cacheDir, `${prefix}.seg${seg.index}.chunk`);
      const hdrFile = path.join(cacheDir, `${prefix}.seg${seg.index}.hdr`);
      await fs.rm(chunkFile, {force: true}).catch(() => {});
      await fs.rm(hdrFile, {force: true}).catch(() => {});
      seg.activeChunk = chunkFile;
      const currentUrl = urls[Math.min(urlIndex, urls.length - 1)];
      const args = [
        ...baseCurlArgs,
        "--proto", "=http,https", "--proto-redir", "=http,https",
        "--speed-limit", "2048", "--speed-time", "35",
        "--max-time", "1800",
        "--range", `${rangeStart}-${seg.end}`,
        "--dump-header", hdrFile,
        "--output", chunkFile,
        ...(consecutiveFailures >= 2 || attempt >= 3 ? ["--http1.1"] : []),
        currentUrl,
      ];
      let res;
      try {
        if (rangeStop.signal.aborted) return;
        res = await spawnTracked(curlBin, args, {env, timeout: 1_830_000}, owned, globalChildren, rangeChildren);
      } finally {
        seg.activeChunk = null;
      }
      const hdr = parseLastHttpResponseHeaders(await fs.readFile(hdrFile, "utf8").catch(() => ""));
      await fs.rm(hdrFile, {force: true}).catch(() => {});
      const chunkStat = await fs.stat(chunkFile).catch(() => null);
      const gotBytes = chunkStat?.isFile() ? chunkStat.size : 0;

      const verifiedRange = hdr.status === 206 && hdr.rangeStart === rangeStart &&
        hdr.rangeEnd === seg.end && hdr.totalSize === totalSize && gotBytes === remaining;
      if (verifiedRange) {
        if (seg.have) await appendFileContents(chunkFile, seg.segFile);
        else await fs.rename(chunkFile, seg.segFile);
        seg.have += gotBytes;
      } else if (hdr.status === 206 || hdr.status === 200) {
        rangeStop.abort();
        for (const child of rangeChildren) child.kill("SIGTERM");
      }
      await fs.rm(chunkFile, {force: true});
      await reportBytes();
      checkCancelled();
      if (verifiedRange || rangeStop.signal.aborted) return;
      consecutiveFailures++;
      let switchedUrl = false;
      if (urls.length > 1 && urlIndex === 0) {
        mirrorFailures++;
        if (mirrorFailures >= 2 || [403, 404, 500, 502, 503, 504].includes(hdr.status)) {
          urlIndex = 1;
          switchedUrl = true;
          consecutiveFailures = 0;
          onDetail?.("镜像连接受阻，自动切换官方直连继续断点续传");
        }
      }
      if (consecutiveFailures >= maxConsecutiveFailures || attempt + 1 >= maxTotalAttempts || (!switchedUrl && !isCurlRetryable(res.code, res.stderr, hdr.status) && gotBytes === 0)) {
        throw new Error(res.stderr.trim() || `分段下载失败（退出码 ${res.code}）`);
      }
      const backoffMs = gotBytes > 0 ? 400 : Math.min(8000, 1200 * consecutiveFailures);
      onDetail?.(`网络波动，正在断点续传（第 ${attempt + 1} 次续传）`);
      await sleepCancellable(backoffMs, () => {
        checkCancelled();
        rangeStop.signal.throwIfAborted();
      });
    }
  };

  try {
    onDetail?.(`${segments.length} 线程并行下载`);
    await reportBytes();
    const outcomes = await Promise.allSettled(segments.map(runSegment));
    const failure = outcomes.find(result => result.status === "rejected");
    checkCancelled();
    if (rangeStop.signal.aborted) return false;
    if (failure) throw failure.reason;
    const mergedPart = path.join(cacheDir, `${prefix}.merged.tmp`);
    await fs.rm(mergedPart, {force: true}).catch(() => {});
    try {
      await mergeSegments(segments, mergedPart, signal);
      const actualDigest = await hashFile(mergedPart, file.algorithm, file.encoding || "hex");
      if (actualDigest !== file.digest) {
        for (const seg of segments) await fs.rm(seg.segFile, {force: true}).catch(() => {});
        await fs.rm(metaPath, {force: true}).catch(() => {});
        throw new Error("下载校验失败，未修改现有版本");
      }
      checkCancelled();
      await fs.rename(mergedPart, readyCachePath(cacheDir, file));
    } finally {
      await fs.rm(mergedPart, {force: true});
    }
    for (const seg of segments) await fs.rm(seg.segFile, {force: true}).catch(() => {});
    await fs.rm(metaPath, {force: true}).catch(() => {});
    onProgress(totalSize, totalSize);
    return true;
  } finally {
    clearInterval(timer);
  }
}

async function downloadSingleStreamResumable({
  curlBin, urls, file, maxSize, cacheDir, baseCurlArgs, env,
  owned, globalChildren, checkCancelled, onProgress, onDetail, signal,
}) {
  const prefix = cachePrefix(file);
  const partFile = path.join(cacheDir, `${prefix}.part`);
  const hdrFile = path.join(cacheDir, `${prefix}.hdr`);
  let urlIndex = 0;
  let tracking = false;
  const pollPart = async () => {
    if (tracking) return;
    tracking = true;
    try {
      const st = await fs.stat(partFile).catch(() => null);
      if (st?.isFile()) onProgress(st.size, file.size || null);
    } finally {
      tracking = false;
    }
  };
  const timer = setInterval(() => { void pollPart(); }, 350);
  timer.unref?.();

  try {
    const maxConsecutiveFailures = 6;
    const maxTotalAttempts = 32;
    let consecutiveFailures = 0;
    for (let attempt = 0; attempt < maxTotalAttempts; attempt++) {
      checkCancelled();
      const existing = await fs.stat(partFile).catch(() => null);
      if (existing?.isFile() && file.size && existing.size > file.size) {
        await fs.rm(partFile, {force: true}).catch(() => {});
      }
      const haveBefore = (await fs.stat(partFile).catch(() => null))?.size || 0;
      const currentUrl = urls[Math.min(urlIndex, urls.length - 1)];

      if (curlBin) {
        await fs.rm(hdrFile, {force: true}).catch(() => {});
        const args = [
          ...baseCurlArgs,
          "--proto", "=http,https", "--proto-redir", "=http,https",
          "--speed-limit", "1024", "--speed-time", "45",
          "--max-filesize", String(maxSize),
          "--max-time", "3600",
          ...(haveBefore > 0 ? ["-C", "-"] : []),
          "--dump-header", hdrFile,
          "--output", partFile,
          ...(consecutiveFailures >= 2 || attempt >= 3 ? ["--http1.1"] : []),
          currentUrl,
        ];
        const res = await spawnTracked(curlBin, args, {env, timeout: 3_630_000}, owned, globalChildren);
        const hdr = parseLastHttpResponseHeaders(await fs.readFile(hdrFile, "utf8").catch(() => ""));
        await fs.rm(hdrFile, {force: true}).catch(() => {});
        await pollPart();
        checkCancelled();
        if (res.code === 0) break;
        if (hdr.status === 416 || res.code === 33) {
          await fs.rm(partFile, {force: true}).catch(() => {});
        }
        const haveAfter = (await fs.stat(partFile).catch(() => null))?.size || 0;
        const madeProgress = haveAfter > haveBefore;
        if (madeProgress) consecutiveFailures = 0;
        else consecutiveFailures++;
        let switchedUrl = false;
        if (urls.length > 1 && urlIndex === 0 && (attempt >= 1 || [403, 404, 500, 502, 503, 504].includes(hdr.status))) {
          urlIndex = 1;
          switchedUrl = true;
          consecutiveFailures = 0;
          onDetail?.("镜像连接受阻，自动切换官方直连继续断点续传");
        }
        if (consecutiveFailures >= maxConsecutiveFailures || attempt + 1 >= maxTotalAttempts || (!switchedUrl && !isCurlRetryable(res.code, res.stderr, hdr.status) && hdr.status !== 416 && res.code !== 33 && !madeProgress)) {
          throw new Error(res.stderr.trim() || `下载失败（退出码 ${res.code}）`);
        }
        onDetail?.(`网络波动，正在断点续传（第 ${attempt + 1} 次续传）`);
        await sleepCancellable(madeProgress ? 400 : Math.min(8000, 1200 * consecutiveFailures), checkCancelled);
      } else {
        const headers = {"User-Agent": "Solbraid-CLI-Updater/1.0"};
        if (haveBefore > 0) headers.Range = `bytes=${haveBefore}-`;
        const timeout = AbortSignal.timeout(1_800_000);
        const fetchSignal = signal ? AbortSignal.any([signal, timeout]) : timeout;
        const resp = await fetch(currentUrl, {headers, signal: fetchSignal});
        if (resp.status === 416) {
          await fs.rm(partFile, {force: true}).catch(() => {});
          continue;
        }
        if (!resp.ok || !resp.body) throw new Error(`下载失败 HTTP ${resp.status}`);
        const append = resp.status === 206 && haveBefore > 0;
        let received = append ? haveBefore : 0;
        const guard = new Transform({transform(chunk, _enc, done) {
          if (fetchSignal.aborted) return done(fetchSignal.reason);
          received += chunk.length;
          if (received > maxSize) done(new Error("下载文件超过大小上限"));
          else { onProgress(received, file.size || null); done(null, chunk); }
        }});
        await pipeline(Readable.fromWeb(resp.body), guard, createWriteStream(partFile, {flags: append ? "a" : "w", mode: 0o600}), {signal: fetchSignal});
        break;
      }
    }
    checkCancelled();
    const actualDigest = await hashFile(partFile, file.algorithm, file.encoding || "hex");
    if (actualDigest !== file.digest) {
      await fs.rm(partFile, {force: true}).catch(() => {});
      throw new Error("下载校验失败，未修改现有版本");
    }
    const readyPath = readyCachePath(cacheDir, file);
    await fs.rename(partFile, readyPath);
    const finalStat = await fs.stat(readyPath);
    onProgress(finalStat.size, file.size || finalStat.size);
  } finally {
    clearInterval(timer);
    await fs.rm(hdrFile, {force: true}).catch(() => {});
  }
}

/**
 * 强韧断点续传 + 多线程分片下载器：
 * 1. 已校验的 `.ready` 文件直接复用跳过下载；
 * 2. >= 8 MB 且上游支持 HTTP 206 Range 时启用 4 线程并行分片下载，每片独立断点落盘；
 * 3. 任意超时/断流/取消均保留本地缓存，自动重试并切 HTTP/1.1 或直连，重下时从断点续传；
 * 4. 最终强制 SHA-256/SHA-512 校验，校验不通过自动清理损坏缓存。
 */
export async function downloadFileResumable({
  file, urls, cacheDir, curlBin, baseCurlArgs, env,
  owned, globalChildren, checkCancelled, onProgress, onDetail, signal,
}) {
  await fs.mkdir(cacheDir, {recursive: true, mode: 0o700});
  const readyPath = readyCachePath(cacheDir, file);
  const existingReady = await fs.stat(readyPath).catch(() => null);
  if (existingReady?.isFile()) {
    const actual = await hashFile(readyPath, file.algorithm, file.encoding || "hex").catch(() => "");
    if (actual === file.digest) {
      onDetail?.("复用已校验缓存");
      onProgress(existingReady.size, file.size || existingReady.size);
      return {path: readyPath, size: existingReady.size};
    }
    await fs.rm(readyPath, {force: true}).catch(() => {});
  }

  const maxSize = file.size ? Math.max(file.size + 4096, 700 * 1024 * 1024) : 700 * 1024 * 1024;
  let usedParallel = false;
  if (curlBin && (!file.size || file.size >= PARALLEL_MIN_BYTES)) {
    const primaryUrl = urls[0];
    let probe = await probeRangeSupport({curlBin, url: primaryUrl, baseCurlArgs, env, owned, globalChildren, tmpDir: cacheDir});
    let orderedUrls = urls;
    if (!probe.supported && urls.length > 1) {
      const directProbe = await probeRangeSupport({curlBin, url: urls[1], baseCurlArgs, env, owned, globalChildren, tmpDir: cacheDir});
      if (directProbe.supported) {
        probe = directProbe;
        orderedUrls = [urls[1]];
      }
    }
    const effectiveTotal = file.size || probe.totalSize;
    if (probe.supported && effectiveTotal && effectiveTotal >= PARALLEL_MIN_BYTES && (!file.size || probe.totalSize === file.size)) {
      usedParallel = await downloadParallelRanges({
        curlBin, urls: orderedUrls, file, totalSize: effectiveTotal, cacheDir, baseCurlArgs, env,
        owned, globalChildren, checkCancelled, onProgress, onDetail, signal,
      });
    }
  }
  if (!usedParallel) {
    onDetail?.("单连接断点续传下载");
    await downloadSingleStreamResumable({
      curlBin, urls, file, maxSize, cacheDir, baseCurlArgs, env,
      owned, globalChildren, checkCancelled, onProgress, onDetail, signal,
    });
  }
  const finalStat = await fs.stat(readyPath);
  return {path: readyPath, size: finalStat.size};
}
