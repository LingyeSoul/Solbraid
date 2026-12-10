/**
 * Server-side web tools for models reached through a custom provider whose
 * backend can't search or fetch by itself (magpie's old "web_search 代搜",
 * #419).
 *
 * The Claude CLI is given plain `web_search` and `web_fetch` function tools
 * instead of Anthropic's server tools (`web_search_20250305`,
 * `web_fetch_20250910`), whose calls a third-party Anthropic-compatible
 * endpoint would reject. This module runs the searches in the host and hands
 * the pages back to the model as the tool's ordinary output. Each page's
 * title, address and what it says go to the model as the search API returned
 * them; no model is asked to read a page first.
 *
 * `web_fetch` reads the page the agent names with the host's own fetch
 * (web-fetch-proxy.mjs), from public addresses only. Only the tool *result*
 * reaches the model, never the query or URL on the provider's side: both are
 * the tool's JSON arguments, so a provider that can't see them can't search
 * or fetch for them.
 */

import {webFetch, WEB_FETCH_TOOL_NAME, WEB_FETCH_TOOL_SPEC} from "./web-fetch-proxy.mjs";

/** How many pages a search is asked for when the tool names no count. */
export const DEFAULT_SEARCH_COUNT = 6;
/** The most pages one search may name (Brave and Tavily cap at 20). */
export const MAX_SEARCH_COUNT = 20;
/** The most of a page's text a hit carries, in characters. */
export const PAGE_TEXT_CHARS = 1500;
/** The most pages a single text result hands the model, in characters. */
export const RESULTS_TEXT_CHARS = 20_000;
/** A search API's refusal code: it won't search with this key right now. */
const REFUSAL_STATUSES = new Set([401, 402, 403, 429, 432, 433]);
const QUERY_MAX_CHARS = {deepseek: 128, volcengine: 100, contextdev: 500};
/** How long one search API may take; the MCP tool's own timeout is longer. */
const SEARCH_TIMEOUT_MS = 20_000;
/** How many same-host redirects one search request may follow. */
const MAX_SEARCH_REDIRECTS = 3;
/** The statuses a search API's redirect may carry. */
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);

/**
 * Validates a saved search configuration. Keys must be plain, non-empty
 * strings; `url` must be an absolute http(s) address without query or hash.
 * The result always has every field, so callers never branch on missing ones.
 */
export function normalizeWebSearchConfig(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw new Error("网页搜索配置必须为 JSON 对象");
  const api = raw.api ?? "none";
  if (typeof api !== "string" || !api.trim()) throw new Error("网页搜索 API 无效");
  const text = (value, label) => {
    if (value === undefined || value === null) return "";
    if (typeof value !== "string") throw new Error(`${label}必须为字符串`);
    if (/[\s\x00-\x1f]/.test(value.trim())) throw new Error(`${label}不能包含空白字符`);
    return value.trim();
  };
  const key = text(raw.key, "网页搜索 API Key");
  const urlText = text(raw.url, "网页搜索 API 地址");
  let url = "";
  if (urlText) {
    let parsed;
    try { parsed = new URL(urlText); } catch { throw new Error("网页搜索 API 地址格式无效"); }
    if (!["http:", "https:"].includes(parsed.protocol) || !parsed.hostname || parsed.search || parsed.hash) {
      throw new Error("网页搜索 API 地址必须是 http(s) 绝对地址，且不能带查询参数或片段");
    }
    url = parsed.toString().replace(/\/+$/, "");
  }
  return {api: api.trim(), key, url};
}

/** Whether `config` names an API that can search (an API with no key is allowed only when the API is keyless). */
export function webSearchConfigured(config) {
  if (!config || config.api === "none") return false;
  return KEYLESS_APIS.has(config.api) || Boolean(config.key);
}

// playwright-free local SearXNG is the one channel that needs no key.
const KEYLESS_APIS = new Set(["searxng"]);

/**
 * One page a search found. `age` is how old the search said it is, "" when
 * it didn't say.
 */
function foundPage(title, url, text, age) {
  return {title, url, text, age};
}

function cleanText(value) {
  return String(value ?? "").replace(/<[^>]*>/g, "").replace(/\s+/g, " ").trim();
}

function clipText(text, max) {
  const chars = [...text];
  return chars.length <= max ? text : `${chars.slice(0, max).join("")}…`;
}

function firstChars(text, max) {
  return [...text].slice(0, max).join("");
}

function toPages(results) {
  const pages = [];
  for (const r of results) {
    if (!r || typeof r.url !== "string" || !r.url.trim()) continue;
    const text = cleanText(r.text);
    pages.push(foundPage(cleanText(r.title) || r.url.trim(), r.url.trim(), clipText(text, PAGE_TEXT_CHARS), String(r.age ?? "").trim()));
  }
  return pages;
}

/** The pages as the model is given them: numbered, each with its address and text. */
function pagesText(pages) {
  const said = pages
    .map((page, i) => {
      const heading = page.title === page.url ? page.url : `${page.title} — ${page.url}`;
      return [`${i + 1}. ${heading}`, page.text].filter(Boolean).join("\n");
    })
    .join("\n\n");
  return clipText(said, RESULTS_TEXT_CHARS);
}

/** The most n pages a request may name, held to 1..MAX_SEARCH_COUNT. */
function searchCount(n) {
  if (n === undefined || n === null) return DEFAULT_SEARCH_COUNT;
  if (!Number.isInteger(n)) throw new Error("网页搜索数量必须为整数");
  return Math.min(Math.max(n, 1), MAX_SEARCH_COUNT);
}

const BASE_VENDORS = {
  tavily: {
    request: (query, n) => ({method: "POST", path: "/search", body: {query, max_results: n, search_depth: "basic"}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.content, r.published_date ?? "")),
  },
  brave: {
    request: (query, n) => ({method: "GET", path: "/res/v1/web/search", query: {q: query, count: String(n)}}),
    read: b => ((b.web && b.web.results) || []).map(r => foundPage(r.title, r.url, r.description, r.age ?? "")),
  },
  exa: {
    request: (query, n) => ({method: "POST", path: "/search", body: {query, numResults: n, contents: {text: {maxCharacters: PAGE_TEXT_CHARS}}}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.text, r.publishedDate ?? "")),
    keyHeader: "x-api-key",
  },
  firecrawl: {
    request: (query, n) => ({method: "POST", path: "/v2/search", body: {query, limit: n}}),
    read: b => {
      const data = b.data ?? {};
      const list = Array.isArray(data) ? data : (data.web || []);
      return list.map(r => foundPage(r.title, r.url, r.markdown ?? r.description ?? r.content, ""));
    },
  },
  deepseek: {
    request: (query, n) => ({method: "POST", path: "/v1/tools/search", body: {query: firstChars(query, QUERY_MAX_CHARS.deepseek), count: n}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.summary ?? r.content ?? r.snippet, r.date ?? "")),
  },
  ollama: {
    request: (query, n) => ({method: "POST", path: "/api/web_search", body: {query, max_results: Math.min(n, 10)}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.content, "")),
  },
  volcengine: {
    request: (query, n) => ({
      method: "POST",
      path: "/search_api/web_search",
      body: {Query: firstChars(query, QUERY_MAX_CHARS.volcengine), SearchType: "web", Count: n, Filter: {NeedUrl: true}},
    }),
    // Volcengine reports errors inside a 200 reply; readVolcSearchError checks them first.
    read: b => (((b.Result || {}).WebResults) || []).map(r => foundPage(r.Title, r.Url, r.Summary || r.Snippet, edgeAge(r.PublishTime))),
    error: readVolcSearchError,
  },
  tinyfish: {
    request: (query, n) => ({method: "GET", path: "/", query: {query}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.snippet ?? r.text ?? r.content, r.date ?? "")),
  },
  jina: {
    request: (query, n) => ({method: "POST", path: "/", body: {q: query, num: n}, headers: {"X-Respond-With": "no-content"}}),
    read: b => {
      const list = Array.isArray(b.data) ? b.data : (Array.isArray(b.results) ? b.results : []);
      return list.map(r => foundPage(r.title, r.url, r.content ?? r.description, edgeAge(r.date || r.publishedTime)));
    },
  },
  contextdev: {
    request: (query, n) => ({method: "POST", path: "/v1/web/search", body: {query: firstChars(query, QUERY_MAX_CHARS.contextdev), numResults: n}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.description, "")),
  },
  searxng: {
    request: (query, n) => ({method: "GET", path: "/search", query: {q: query, format: "json"}}),
    read: b => (b.results || []).slice(0, MAX_SEARCH_COUNT).map(r => foundPage(r.title, r.url, r.content, r.publishedDate ?? "")),
  },
  you: {
    request: (query, n) => ({method: "POST", path: "/v1/search", body: {query, count: n}}),
    read: b => {
      const r = b.results || {};
      return [...(r.web || []), ...(r.news || [])].map(h => foundPage(h.title, h.url, (h.snippets || []).join(" ") || h.description, h.page_age ?? ""));
    },
  },
};

function edgeAge(value) {
  const text = String(value ?? "").trim();
  return text.startsWith("1970-01-01") ? "" : text;
}

/** An error Volcengine reports inside a 200 reply: [status, message], or null when it reports none. */
function readVolcSearchError(body) {
  const error = body?.ResponseMetadata?.Error;
  if (!error) return null;
  const code = Number(error.CodeN ?? error.Code) || 0;
  const message = `${code} ${String(error.Message ?? "").trim()}`;
  if ([10401, 10403, 10409].includes(code)) return [403, message];
  if ([10406, 10408, 10410, 10412].includes(code)) return [402, message];
  if (code === 700429) return [429, message];
  return [502, message];
}

function searchRequest(api) {
  const vendor = BASE_VENDORS[api];
  if (!vendor) throw new Error(`未知的网页搜索 API：${api}`);
  return vendor;
}

function authHeader(api, key) {
  if (!key) return {};
  const vendor = BASE_VENDORS[api];
  const name = vendor?.keyHeader ?? (api === "brave" ? "x-subscription-token" : "authorization");
  const value = name === "authorization" ? `Bearer ${key}` : key;
  return {[name]: value};
}

/** Reads an API's error body for a sentence to show; a key echoed back is masked. */
function apiErrorText(api, status, bodyText, key) {
  let message = String(bodyText ?? "").trim().slice(0, 600);
  try {
    const parsed = JSON.parse(bodyText);
    const candidate = parsed?.error?.message ?? parsed?.message ?? parsed?.error ?? parsed?.error_description;
    if (typeof candidate === "string" && candidate.trim()) message = candidate.trim();
    if (api === "jina" && typeof parsed?.readableMessage === "string" && parsed.readableMessage.trim()) message = parsed.readableMessage.trim();
  } catch {
    // The body isn't JSON; the raw text stays the message.
  }
  if (key) message = message.split(key).join(`${key.slice(0, 3)}…${key.slice(-3)}`);
  return `HTTP ${status}：${message || "无响应正文"}`;
}

/**
 * Sends one search request and follows same-host redirects by hand. Fetch
 * would drop the Authorization header when it follows a redirect, and the key
 * must never reach a host the user didn't name: cross-host redirects and
 * HTTPS-to-HTTP downgrades are refused, while the configured host's own
 * canonical redirects (for example `/` to `/search`) keep the request and key.
 */
async function sendSearchRequest(apiConfig, requestUrl, init, fetchImpl) {
  let target = requestUrl;
  for (let hop = 0; ; hop += 1) {
    let response;
    try {
      response = await fetchImpl(target.toString(), init);
    } catch (error) {
      const why = error?.name === "TimeoutError" ? `超过 ${SEARCH_TIMEOUT_MS / 1000} 秒未响应` : (error?.message || error);
      throw new Error(`${apiConfig.api} 搜索请求失败（${init.method} ${target.origin}${target.pathname}）：${why}`);
    }
    if (!REDIRECT_STATUSES.has(response.status)) return response;
    const location = response.headers.get("location");
    if (!location) return response;
    // Drain the redirect's body so its connection can be reused.
    await response.text();
    if (hop >= MAX_SEARCH_REDIRECTS) {
      throw new Error(`${apiConfig.api} 连续重定向超过 ${MAX_SEARCH_REDIRECTS} 次，停在 ${target.origin}${target.pathname}；请把“API 地址”改为最终地址`);
    }
    const next = new URL(location, target);
    if (!["http:", "https:"].includes(next.protocol)) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）到非 HTTP 地址；请把“API 地址”改为最终地址`);
    }
    if (next.hostname !== requestUrl.hostname) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）到 ${next.origin}；为避免把 API Key 发往填写地址以外的主机，拒绝跨主机跳转，请把“API 地址”改为最终地址`);
    }
    if (requestUrl.protocol === "https:" && next.protocol === "http:") {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）从 HTTPS 降级到 ${next.origin}；请把“API 地址”改为最终地址`);
    }
    if (init.method !== "GET" && init.method !== "HEAD" && response.status !== 307 && response.status !== 308) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}），非 GET 请求只跟随 307/308；请把“API 地址”改为最终地址`);
    }
    target = next;
  }
}

/**
 * Asks one search API. Returns its pages (possibly none) or throws an error
 * naming the API, the query parameters that were sent and the status —
 * never the type of failure the caller can't act on.
 */
async function askSearchApi(apiConfig, query, n, fetchImpl) {
  const vendor = searchRequest(apiConfig.api);
  // A custom address is the complete endpoint; the official base gets the vendor's path.
  const req = vendor.request(query, n);
  const url = new URL(apiConfig.url || defaultBase(apiConfig.api) + req.path);
  for (const [k, v] of Object.entries(req.query || {})) url.searchParams.set(k, v);
  const init = {
    method: req.method,
    headers: {Accept: "application/json", "User-Agent": "Solbraid-WebSearch/1.0", ...(req.headers || {}), ...authHeader(apiConfig.api, apiConfig.key)},
    // Redirects are followed by hand in sendSearchRequest: fetch drops the
    // Authorization header, and only the configured host may receive the key.
    redirect: "manual",
    signal: AbortSignal.timeout(SEARCH_TIMEOUT_MS),
  };
  if (req.body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(req.body);
  }
  const response = await sendSearchRequest(apiConfig, url, init, fetchImpl);
  if (response.status >= 300 && response.status < 400) {
    const location = response.headers.get("location");
    throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）${location ? `到 ${new URL(location, url).origin}` : ""}；请把“API 地址”改为最终地址`);
  }
  const bodyText = await response.text();
  let body;
  try { body = bodyText ? JSON.parse(bodyText) : {}; }
  catch { throw new Error(`${apiConfig.api} 返回了非 JSON 响应（HTTP ${response.status}）：${bodyText.slice(0, 300)}`); }
  let status = response.status;
  let message = "";
  const embedded = vendor.error ? vendor.error(body) : null;
  if (embedded) [status, message] = embedded;
  if (status >= 300) {
    throw new SearchRefusedError(status, `${apiConfig.api} 拒绝搜索：${message || apiErrorText(apiConfig.api, status, bodyText, apiConfig.key)}`);
  }
  const pages = toPages(vendor.read(body)).slice(0, n);
  return pages;
}

function defaultBase(api) {
  switch (api) {
    case "tavily": return "https://api.tavily.com";
    case "brave": return "https://api.search.brave.com";
    case "exa": return "https://api.exa.ai";
    case "firecrawl": return "https://api.firecrawl.dev";
    case "deepseek": return "https://api.deepseek.com";
    case "ollama": return "https://ollama.com";
    case "volcengine": return "https://open.feedcoopapi.com";
    case "tinyfish": return "https://api.search.tinyfish.ai";
    case "jina": return "https://s.jina.ai";
    case "contextdev": return "https://api.context.dev";
    case "you": return "https://ydc-index.io";
    default: throw new Error(`网页搜索 API ${api} 没有默认地址，请填写“API 地址”`);
  }
}

/** A search API's refusal: bad key, no credit, rate limit. */
class SearchRefusedError extends Error {
  constructor(status, message) {
    super(message);
    this.name = "SearchRefusedError";
    this.status = status;
  }
}

/**
 * Searches the web with the configured API and returns what it found as text
 * for the model, or throws an actionable error. The implementation is
 * injected so a test can answer without a network.
 */
export async function webSearch(query, {n, config, fetchImpl}) {
  const text = String(query ?? "").trim();
  if (!text) throw new Error("网页搜索的 query 不能为空");
  if (!webSearchConfigured(config)) {
    throw new Error("尚未配置网页搜索：在 设置 › 模型 › 网页搜索 中填写搜索 API（Tavily / Brave / Exa / Firecrawl / DeepSeek / 火山豆包 等）");
  }
  const count = searchCount(n);
  try {
    const pages = await askSearchApi(config, text, count, fetchImpl ?? globalThis.fetch);
    if (pages.length === 0) throw new Error(`网页搜索（${config.api}）没有找到任何页面，请换一个更具体的关键词`);
    return pagesText(pages);
  } catch (error) {
    if (REFUSAL_STATUSES.has(error?.status)) {
      throw new Error(`${error.message}。请检查 API Key、额度或稍后再试（设置 › 模型 › 网页搜索）`);
    }
    throw error;
  }
}

/** The name the CLI sees the search tool under. */
export const WEB_SEARCH_TOOL_NAME = "web_search";

/** The tool as the CLI lists it: a plain function tool with a JSON schema. */
export const WEB_SEARCH_TOOL_SPEC = {
  name: WEB_SEARCH_TOOL_NAME,
  description: "Search the web for current information: news, releases, documentation, prices, anything after your training or that you are unsure of. Returns what the pages found say, with their URLs. Cite the URLs you use.",
  inputSchema: {
    type: "object",
    properties: {
      query: {type: "string", description: "What to search for"},
      count: {type: "integer", minimum: 1, maximum: MAX_SEARCH_COUNT, description: "How many pages to return, 1-20; defaults to 6"},
    },
    required: ["query"],
  },
};

/**
 * The web tools' MCP server, spoken directly over the SDK transport: the CLI
 * wants a raw JSON schema, and the SDK's own tool helper wants a zod shape
 * the host doesn't carry. `searchConfig` is held for the session's life.
 */
export function createWebSearchMcpHandler(searchConfig, configError) {
  return async function handleMessage(message) {
    if (!message || typeof message !== "object") return null;
    const {id, method, params} = message;
    if (id === undefined) return null;
    try {
      if (method === "initialize") {
        return {jsonrpc: "2.0", id, result: {
          protocolVersion: params?.protocolVersion ?? "2025-06-18",
          capabilities: {tools: {}},
          serverInfo: {name: "solbraid-websearch", version: "1.0.0"},
        }};
      }
      if (method === "ping") return {jsonrpc: "2.0", id, result: {}};
      if (method === "tools/list") return {jsonrpc: "2.0", id, result: {tools: [WEB_SEARCH_TOOL_SPEC, WEB_FETCH_TOOL_SPEC]}};
      if (method === "tools/call") {
        const name = String(params?.name || "");
        const args = params?.arguments && typeof params.arguments === "object" ? params.arguments : {};
        if (name === WEB_FETCH_TOOL_NAME) {
          try {
            const text = await webFetch(args.url, {maxChars: args.max_chars ?? null, offset: args.offset ?? null});
            return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}]}};
          } catch (error) {
            return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web fetch failed: ${error?.message || error}`}], isError: true}};
          }
        }
        if (name !== WEB_SEARCH_TOOL_NAME) throw Object.assign(new Error(`未知工具：${name}`), {code: -32602});
        if (configError) {
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web search failed: ${configError}`}], isError: true}};
        }
        try {
          const text = await webSearch(args.query, {n: args.count ?? null, config: searchConfig, fetchImpl: globalThis.fetch});
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}]}};
        } catch (error) {
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web search failed: ${error?.message || error}`}], isError: true}};
        }
      }
      throw Object.assign(new Error(`Method not found: ${method}`), {code: -32601});
    } catch (error) {
      return {jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}};
    }
  };
}
