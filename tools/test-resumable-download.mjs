import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {
  downloadFileResumable,
  formatDownloadError,
  measureCachedBytes,
  parseLastHttpResponseHeaders,
} from "../runtime/resumable-download.mjs";

const CURL_BIN = "/opt/galiais-codex/usr/lib/chatgpt/resources/curl";

async function startTestServer(payload, {dropOncePerRange = false, ignoreRange = false} = {}) {
  let dropsLeft = dropOncePerRange ? 8 : 0;
  let requestCount = 0;
  const server = http.createServer((req, res) => {
    requestCount++;
    if (req.url === "/fail-mirror") {
      res.writeHead(502);
      res.end("bad gateway");
      return;
    }
    const rangeHdr = !ignoreRange ? req.headers.range : null;
    if (rangeHdr) {
      const m = /^bytes=(\d+)-(\d*)$/.exec(String(rangeHdr));
      if (!m) { res.writeHead(416); res.end(); return; }
      const start = Number(m[1]);
      const end = m[2] ? Math.min(payload.length - 1, Number(m[2])) : payload.length - 1;
      if (start >= payload.length || start > end) { res.writeHead(416); res.end(); return; }
      const slice = payload.subarray(start, end + 1);
      res.writeHead(206, {
        "Content-Type": "application/octet-stream",
        "Accept-Ranges": "bytes",
        "Content-Range": `bytes ${start}-${end}/${payload.length}`,
        "Content-Length": String(slice.length),
      });
      // 模拟弱网传输中途多次断流（最多 8 次，仅写出一半即强制销毁 socket）
      if (dropsLeft > 0 && slice.length > 1024) {
        dropsLeft--;
        const half = Math.floor(slice.length / 2);
        res.write(slice.subarray(0, half), () => {
          setTimeout(() => req.socket.destroy(), 15);
        });
        return;
      }
      res.end(slice);
      return;
    }
    res.writeHead(200, {
      "Content-Type": "application/octet-stream",
      "Content-Length": String(payload.length),
    });
    res.end(payload);
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  const {port} = server.address();
  return {
    url: `http://127.0.0.1:${port}/file.bin`,
    badMirrorUrl: `http://127.0.0.1:${port}/fail-mirror`,
    getRequests: () => requestCount,
    close: () => new Promise(r => server.close(r)),
  };
}

async function runTests() {
  const tmp = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-dl-test-"));
  try {
    // 1. Header parser (proxy CONNECT + 302 redirect + 206)
    const parsed = parseLastHttpResponseHeaders(
      "HTTP/1.1 200 Connection established\r\n\r\n" +
      "HTTP/2 302 \r\nlocation: https://cdn.example/a\r\n\r\n" +
      "HTTP/2 206 \r\naccept-ranges: bytes\r\ncontent-range: bytes 1024-2047/9999\r\ncontent-length: 1024\r\n",
    );
    assert.equal(parsed.status, 206);
    assert.equal(parsed.rangeStart, 1024);
    assert.equal(parsed.totalSize, 9999);

    // 2. Friendly Chinese error formatting
    const errMsg = formatDownloadError(new Error("curl: (28) Operation timed out after 599542 milliseconds"), {
      cachedBytes: 94 * 1024 * 1024,
      totalBytes: 119 * 1024 * 1024,
    });
    assert.ok(errMsg.includes("断点缓存") && errMsg.includes("94.0 MB"));

    // 3. 10 MB 4-stream parallel Range download + simulated mid-stream drop + resume + mirror failover + SHA-256
    const bigPayload = crypto.randomBytes(10 * 1024 * 1024);
    const bigHash = crypto.createHash("sha256").update(bigPayload).digest("hex");
    const srvBig = await startTestServer(bigPayload, {dropOncePerRange: true});
    const cache1 = path.join(tmp, "cache-parallel");
    const file1 = {name: "codex", digest: bigHash, algorithm: "sha256", size: bigPayload.length};
    const details1 = [];
    try {
      const owned = {children: new Set(), cancelled: false};
      const res = await downloadFileResumable({
        file: file1,
        urls: [srvBig.badMirrorUrl, srvBig.url],
        cacheDir: cache1,
        curlBin: CURL_BIN,
        baseCurlArgs: ["--fail", "--silent", "--show-error", "--location", "--connect-timeout", "10"],
        env: process.env,
        owned,
        globalChildren: new Set(),
        checkCancelled: () => { if (owned.cancelled) throw new Error("已取消更新"); },
        onProgress: () => {},
        onDetail: d => details1.push(d),
      });
      assert.equal(res.size, bigPayload.length);
      const gotBuf = await fs.readFile(res.path);
      assert.equal(crypto.createHash("sha256").update(gotBuf).digest("hex"), bigHash);
      assert.ok(details1.some(d => d.includes("线程并行下载")), `expected parallel mode, got: ${details1.join(" | ")}`);

      // Re-running must reuse verified .ready cache with ZERO extra HTTP requests
      const reqsBefore = srvBig.getRequests();
      const resReuse = await downloadFileResumable({
        file: file1,
        urls: [srvBig.url],
        cacheDir: cache1,
        curlBin: CURL_BIN,
        baseCurlArgs: ["--fail", "--silent", "--show-error", "--location"],
        env: process.env,
        owned,
        globalChildren: new Set(),
        checkCancelled: () => {},
        onProgress: () => {},
        onDetail: () => {},
      });
      assert.equal(srvBig.getRequests(), reqsBefore, "cached verified file must skip network download");
      assert.equal(resReuse.size, bigPayload.length);
      assert.equal(await measureCachedBytes(cache1, [file1]), bigPayload.length);
    } finally {
      await srvBig.close();
    }

    // 4. Small file (<8MB) single-stream -C - resume after mid-stream drop
    const smallPayload = crypto.randomBytes(512 * 1024);
    const smallHash = crypto.createHash("sha512").update(smallPayload).digest("base64");
    const srvSmall = await startTestServer(smallPayload, {dropOncePerRange: true});
    const cache2 = path.join(tmp, "cache-single");
    const file2 = {name: "sdk", digest: smallHash, algorithm: "sha512", encoding: "base64", size: smallPayload.length};
    try {
      const owned = {children: new Set(), cancelled: false};
      const res = await downloadFileResumable({
        file: file2,
        urls: [srvSmall.url],
        cacheDir: cache2,
        curlBin: CURL_BIN,
        baseCurlArgs: ["--fail", "--silent", "--show-error", "--location", "--connect-timeout", "10"],
        env: process.env,
        owned,
        globalChildren: new Set(),
        checkCancelled: () => {},
        onProgress: () => {},
        onDetail: () => {},
      });
      assert.equal(res.size, smallPayload.length);
      assert.equal(crypto.createHash("sha512").update(await fs.readFile(res.path)).digest("base64"), smallHash);
    } finally {
      await srvSmall.close();
    }

    // 5. Server ignoring Range (returns 200 OK) gracefully falls back to single stream
    const noRangeSrv = await startTestServer(bigPayload, {ignoreRange: true});
    const cache3 = path.join(tmp, "cache-norange");
    try {
      const owned = {children: new Set(), cancelled: false};
      const res = await downloadFileResumable({
        file: file1,
        urls: [noRangeSrv.url],
        cacheDir: cache3,
        curlBin: CURL_BIN,
        baseCurlArgs: ["--fail", "--silent", "--show-error", "--location", "--connect-timeout", "10"],
        env: process.env,
        owned,
        globalChildren: new Set(),
        checkCancelled: () => {},
        onProgress: () => {},
        onDetail: () => {},
      });
      assert.equal(res.size, bigPayload.length);
      assert.equal(crypto.createHash("sha256").update(await fs.readFile(res.path)).digest("hex"), bigHash);
    } finally {
      await noRangeSrv.close();
    }

    console.log("ALL 5 RESUMABLE DOWNLOAD TESTS PASSED!");
  } finally {
    await fs.rm(tmp, {recursive: true, force: true});
  }
}

await runTests();
