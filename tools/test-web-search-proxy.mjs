import assert from "node:assert/strict";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {normalizeWebSearchConfig, webSearch, webSearchConfigured, createWebSearchMcpHandler, MAX_SEARCH_COUNT} from "../runtime/web-search-proxy.mjs";

const received = [];
const server = http.createServer((req, res) => {
  let body = "";
  req.on("data", chunk => { body += chunk; });
  req.on("end", () => {
    received.push({method: req.method, url: req.url, headers: req.headers, body});
    const url = new URL(req.url, "http://127.0.0.1");
    res.setHeader("content-type", "application/json");
    if (url.pathname === "/search" && req.headers.authorization === "Bearer good-key") {
      res.end(JSON.stringify({results: [
        {title: "Release <strong>notes</strong>", url: "https://example.com/a", content: "Version 1.2 shipped.", published_date: "2026-01-02"},
        {title: "", url: "https://example.com/b", content: "Unnamed page."},
      ]}));
      return;
    }
    if (url.pathname === "/res/v1/web/search") {
      res.end(JSON.stringify({web: {results: [{title: "Brave hit", url: "https://brave.example/x", description: "Brave says"}]}}));
      return;
    }
    if (url.pathname === "/jina") {
      res.end(JSON.stringify({data: [{title: "Jina hit", url: "https://jina.example/y", content: "Jina text", date: "2026-02-03"}]}));
      return;
    }
    if (url.pathname === "/volc") {
      res.end(JSON.stringify({ResponseMetadata: {Error: {CodeN: 10406, Message: "free searches spent"}}, Result: {WebResults: []}}));
      return;
    }
    if (url.pathname === "/empty") {
      res.end(JSON.stringify({results: []}));
      return;
    }
    if (url.pathname === "/redirect") {
      res.statusCode = 302;
      res.setHeader("location", "https://elsewhere.example/search");
      res.end("{}");
      return;
    }
    if (url.pathname === "/same-host-redirect") {
      res.statusCode = 308;
      res.setHeader("location", `/search${url.search}`);
      res.end("{}");
      return;
    }
    if (url.pathname === "/badkey") {
      res.statusCode = 401;
      res.end(JSON.stringify({error: {message: "the key sk-secret-123 is not valid"}}));
      return;
    }
    res.statusCode = 404;
    res.end("{}");
  });
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const base = `http://127.0.0.1:${server.address().port}`;

try {
  const config = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/search`});
  assert.deepEqual(config, {api: "tavily", key: "good-key", url: `${base}/search`});
  assert(webSearchConfigured(config));

  const tavily = await webSearch("  latest release  ", {n: 2, config, fetchImpl: fetch});
  assert(tavily.includes("1. Release notes — https://example.com/a"));
  assert(tavily.includes("Version 1.2 shipped."));
  assert(tavily.includes("2. https://example.com/b\nUnnamed page."), "a page with no title is named by its address, once");
  const tavilyCall = received.at(-1);
  assert.equal(tavilyCall.method, "POST");
  assert.equal(JSON.parse(tavilyCall.body).query, "latest release", "the query is trimmed before it is sent");
  assert.equal(JSON.parse(tavilyCall.body).max_results, 2);
  assert.equal(tavilyCall.headers.authorization, "Bearer good-key");

  const braveConfig = normalizeWebSearchConfig({api: "brave", key: "brave-key", url: `${base}/res/v1/web/search`});
  const brave = await webSearch("brave query", {n: MAX_SEARCH_COUNT + 5, config: braveConfig, fetchImpl: fetch});
  assert(brave.includes("Brave hit"));
  const braveCall = received.at(-1);
  assert.equal(braveCall.method, "GET");
  assert.equal(new URL(braveCall.url, base).searchParams.get("q"), "brave query");
  assert.equal(new URL(braveCall.url, base).searchParams.get("count"), String(MAX_SEARCH_COUNT), "a count above the cap is held to it");
  assert.equal(braveCall.headers["x-subscription-token"], "brave-key");

  const jinaConfig = normalizeWebSearchConfig({api: "jina", key: "jina-key", url: `${base}/jina`});
  const jina = await webSearch("jina query", {n: null, config: jinaConfig, fetchImpl: fetch});
  assert(jina.includes("Jina hit — https://jina.example/y"));
  assert.equal(received.at(-1).headers["x-respond-with"], "no-content");

  const volcConfig = normalizeWebSearchConfig({api: "volcengine", key: "volc-key", url: `${base}/volc`});
  await assert.rejects(
    webSearch("volc query", {n: 3, config: volcConfig, fetchImpl: fetch}),
    error => error.message.includes("10406 free searches spent") && error.message.includes("额度"),
    "an error reported inside a 200 reply is surfaced, not read as an empty search",
  );

  const emptyConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/empty`});
  await assert.rejects(
    webSearch("nothing", {n: 3, config: emptyConfig, fetchImpl: fetch}),
    error => error.message.includes("没有找到任何页面"),
  );

  const badKey = normalizeWebSearchConfig({api: "tavily", key: "sk-secret-123", url: `${base}/badkey`});
  await assert.rejects(
    webSearch("bad key", {n: 3, config: badKey, fetchImpl: fetch}),
    error => error.message.includes("API Key") && !error.message.includes("sk-secret-123"),
    "a refused key is masked and explained",
  );

  await assert.rejects(
    webSearch("no config", {n: 3, config: normalizeWebSearchConfig({}), fetchImpl: fetch}),
    error => error.message.includes("尚未配置网页搜索"),
  );
  await assert.rejects(
    webSearch("bad count", {n: 1.5, config, fetchImpl: fetch}),
    error => error.message.includes("整数"),
  );
  assert.throws(
    () => normalizeWebSearchConfig({api: "tavily", key: "k", url: "ftp://example.com"}),
    /http\(s\)/,
  );
  assert.throws(() => normalizeWebSearchConfig({api: "tavily", key: "a b"}), /不能包含空白字符/);

  const redirectConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/redirect`});
  await assert.rejects(
    webSearch("redirected", {n: 3, config: redirectConfig, fetchImpl: fetch}),
    error => error.message.includes("重定向") && error.message.includes("https://elsewhere.example") && error.message.includes("API 地址"),
    "a redirect is refused so the key is never sent to a host the user didn't name",
  );

  const sameHostConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/same-host-redirect`});
  const followed = await webSearch("followed", {n: 3, config: sameHostConfig, fetchImpl: fetch});
  assert(followed.includes("https://example.com/a"), "a same-host redirect is followed so the key keeps working");
  const followedCall = received.at(-1);
  assert.equal(followedCall.method, "POST", "a 308 keeps the request method");
  assert.equal(followedCall.headers.authorization, "Bearer good-key", "the key is re-sent to the configured host");

  const broken = createWebSearchMcpHandler(null, "网页搜索配置无效：API 地址格式无效");
  const brokenCall = await broken({jsonrpc: "2.0", id: 9, method: "tools/call", params: {name: "web_search", arguments: {query: "x"}}});
  assert.equal(brokenCall.result.isError, true);
  assert(brokenCall.result.content[0].text.includes("API 地址格式无效"), "a damaged config answers with what to fix instead of blocking the session");

  const handle = createWebSearchMcpHandler(config);
  const init = await handle({jsonrpc: "2.0", id: 1, method: "initialize", params: {protocolVersion: "2025-03-26"}});
  assert.equal(init.result.serverInfo.name, "solbraid-websearch");
  assert.equal(init.result.protocolVersion, "2025-03-26");
  const listed = await handle({jsonrpc: "2.0", id: 2, method: "tools/list"});
  assert.equal(listed.result.tools.length, 2);
  assert.equal(listed.result.tools[0].name, "web_search");
  assert.equal(listed.result.tools[0].inputSchema.required[0], "query");
  assert.equal(listed.result.tools[1].name, "web_fetch");
  assert.equal(listed.result.tools[1].inputSchema.required[0], "url");
  const fetched = await handle({jsonrpc: "2.0", id: 6, method: "tools/call", params: {name: "web_fetch", arguments: {url: "file:///etc/passwd"}}});
  assert.equal(fetched.result.isError, true);
  assert(fetched.result.content[0].text.includes("web fetch failed") && fetched.result.content[0].text.includes("only http"), "the fetch tool answers its own errors");
  const called = await handle({jsonrpc: "2.0", id: 3, method: "tools/call", params: {name: "web_search", arguments: {query: "mcp search", count: 2}}});
  assert.equal(called.result.isError, undefined);
  assert(called.result.content[0].text.includes("Release notes"));
  const unknown = await handle({jsonrpc: "2.0", id: 4, method: "tools/call", params: {name: "other", arguments: {}}});
  assert.equal(unknown.error.code, -32602);
  const noMethod = await handle({jsonrpc: "2.0", id: 5, method: "resources/list"});
  assert.equal(noMethod.error.code, -32601);
  assert.equal(await handle({jsonrpc: "2.0", method: "notifications/initialized"}), null, "notifications are not answered");

  // stdio MCP 包装层：Pi 等外部 Agent 通过换行分隔的 JSON-RPC 调用同一组宿主工具。
  const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/web-tools-mcp.mjs", import.meta.url))], {
    env: {...process.env, SOLBRAID_WEB_SEARCH_CONFIG: JSON.stringify({api: "tavily", key: "good-key", url: `${base}/search`})},
    stdio: ["pipe", "pipe", "pipe"],
  });
  const pending = new Map();
  let rpcId = 0;
  const lines = createInterface({input: child.stdout});
  lines.on("line", line => {
    let message;
    try { message = JSON.parse(line); } catch { return; }
    const resolve = pending.get(message.id);
    if (resolve) {
      pending.delete(message.id);
      resolve(message);
    }
  });
  let stderr = "";
  child.stderr.on("data", chunk => { stderr += chunk; });
  const rpc = (method, params) => new Promise((resolve, reject) => {
    const id = ++rpcId;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`MCP 超时：${method} ${stderr}`)); }, 5000);
    pending.set(id, message => { clearTimeout(timer); resolve(message); });
    child.stdin.write(JSON.stringify({jsonrpc: "2.0", id, method, params}) + "\n");
  });
  try {
    const initStdio = await rpc("initialize", {protocolVersion: "2025-06-18"});
    assert.equal(initStdio.result.serverInfo.name, "solbraid-websearch");
    const listedStdio = await rpc("tools/list");
    assert.deepEqual(listedStdio.result.tools.map(tool => tool.name), ["web_search", "web_fetch"]);
    const calledStdio = await rpc("tools/call", {name: "web_search", arguments: {query: "stdio mcp", count: 2}});
    assert(calledStdio.result.content[0].text.includes("Release notes"), "the stdio server must run the host search");
    const resourcesStdio = await rpc("resources/list");
    assert.deepEqual(resourcesStdio.result.resources, [], "Pi probes resources/list; answer with an empty list");
  } finally {
    child.stdin.end();
    child.kill("SIGTERM");
  }

  console.log("web-search-proxy: ok");
} finally {
  server.close();
}
