/**
 * Server-side web_fetch: an agent that found a page with the proxied
 * web_search reads it here, because the model's backend can't fetch it
 * itself. The page is downloaded in the host from public addresses only,
 * through every redirect, so the model can't steer the host into reading a
 * service only this computer, or its network, reaches. HTML is given as
 * Markdown-like text, other text as it is, anything else refused. A long
 * page comes in parts of max_chars characters, offset naming where the next
 * starts. This mirrors magpie's web_fetch.
 */

import http from "node:http";
import https from "node:https";
import dns from "node:dns/promises";
import net from "node:net";

/** The name the CLI sees the fetch tool under. */
export const WEB_FETCH_TOOL_NAME = "web_fetch";
/** How long one page may take to be read. */
export const WEB_FETCH_TIMEOUT_MS = 30_000;
/** The most bytes of a page that are read; the rest is ignored. */
export const WEB_FETCH_READ_BYTES = 5 << 20;
/** How many characters a part carries when the tool names no count. */
export const WEB_FETCH_CHARS = 20_000;
/** The most characters one part may name. */
export const WEB_FETCH_MAX_CHARS = 100_000;

const MAX_FETCH_REDIRECTS = 10;
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);
const FETCH_ACCEPT = "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5";
const FETCH_USER_AGENT = "Mozilla/5.0 (compatible; Solbraid-WebFetch/1.0)";
const PRIVATE_ADDRESS = "PRIVATE_ADDRESS";

/** The tool as the CLI lists it: a plain function tool with a JSON schema. */
export const WEB_FETCH_TOOL_SPEC = {
  name: WEB_FETCH_TOOL_NAME,
  description: "Fetch a web page by its http(s) URL and return its text (an HTML page as Markdown, with its links). A long page comes in parts: the answer says the offset to read on from.",
  inputSchema: {
    type: "object",
    properties: {
      url: {type: "string", description: "The page's http:// or https:// URL"},
      max_chars: {type: "integer", description: "At most this many characters (default 20000, at most 100000)"},
      offset: {type: "integer", description: "The character to start from, to read on in a long page (default 0)"},
    },
    required: ["url"],
  },
};

function fetchChars(n) {
  if (n === undefined || n === null || n === 0) return WEB_FETCH_CHARS;
  if (!Number.isInteger(n)) throw new Error("max_chars must be an integer");
  if (n < 0) throw new Error("max_chars can't be negative");
  return Math.min(n, WEB_FETCH_MAX_CHARS);
}

function fetchOffset(n) {
  if (n === undefined || n === null) return 0;
  if (!Number.isInteger(n)) throw new Error("offset must be an integer");
  if (n < 0) throw new Error("offset can't be negative");
  return n;
}

function parseFetchUrl(raw) {
  let url;
  try {
    url = new URL(raw);
  } catch {
    throw new Error(`web_fetch reads only http:// and https:// URLs, not ${raw}`);
  }
  if (!["http:", "https:"].includes(url.protocol) || !url.hostname) {
    throw new Error(`web_fetch reads only http:// and https:// URLs, not ${raw}`);
  }
  return url;
}

/** The URL as it may be shown: a URL's user and password never are. */
function displayUrl(url) {
  const copy = new URL(url.href);
  if (copy.username || copy.password) {
    copy.username = "";
    copy.password = "";
  }
  return copy.toString();
}

function privateAddressError() {
  const error = new Error("it is at a private address (this computer, its network, or a name that resolves to one), which web_fetch doesn't read");
  error.code = PRIVATE_ADDRESS;
  return error;
}

function stripBrackets(host) {
  return String(host ?? "").replace(/^\[|\]$/g, "").split("%")[0];
}

function ipv4ToInt(ip) {
  return ip.split(".").reduce((value, part) => ((value << 8) + Number(part)) >>> 0, 0);
}

function in4(ip, base, bits) {
  const mask = bits === 0 ? 0 : (0xffffffff << (32 - bits)) >>> 0;
  return ((ipv4ToInt(ip) & mask) >>> 0) === ((base & mask) >>> 0);
}

// Ranges never fetched from: "this" network, RFC 1918, loopback, link-local
// (169.254.169.254 among them), CGNAT, documentation, benchmarking, multicast
// and reserved. Mirrors magpie's netguard rule.
const V4_BLOCKED = [
  ["0.0.0.0", 8],
  ["10.0.0.0", 8],
  ["100.64.0.0", 10],
  ["127.0.0.0", 8],
  ["169.254.0.0", 16],
  ["172.16.0.0", 12],
  ["192.0.0.0", 24],
  ["192.0.2.0", 24],
  ["192.168.0.0", 16],
  ["198.18.0.0", 15],
  ["198.51.100.0", 24],
  ["203.0.113.0", 24],
  ["224.0.0.0", 4],
  ["240.0.0.0", 4],
].map(([base, bits]) => [ipv4ToInt(base), bits]);

const FAKE_IP_PREFIX = [ipv4ToInt("198.18.0.0"), 15];
const LOON_PREFIX = parseIPv6("fd27:712::");
const NAT64_PREFIX = parseIPv6("64:ff9b::");
const ULA_PREFIX = parseIPv6("fc00::");
const BENCH6_PREFIX = parseIPv6("2001:2::");

/** Parses an IPv6 address into its 16 bytes, or null when it isn't one. */
function parseIPv6(text) {
  let value = String(text ?? "").toLowerCase().split("%")[0];
  const lastColon = value.lastIndexOf(":");
  if (lastColon >= 0 && net.isIPv4(value.slice(lastColon + 1))) {
    const octets = value.slice(lastColon + 1).split(".").map(Number);
    value = `${value.slice(0, lastColon + 1)}${((octets[0] << 8) | octets[1]).toString(16)}:${((octets[2] << 8) | octets[3]).toString(16)}`;
  }
  const halves = value.split("::");
  if (halves.length > 2) return null;
  const left = halves[0] ? halves[0].split(":") : [];
  const right = halves.length === 2 && halves[1] ? halves[1].split(":") : [];
  const zeros = 8 - left.length - right.length;
  if (zeros < 0) return null;
  const groups = [...left, ...Array(zeros).fill("0"), ...right];
  if (groups.length !== 8) return null;
  const bytes = new Uint8Array(16);
  for (let i = 0; i < groups.length; i += 1) {
    if (!/^[0-9a-f]{1,4}$/.test(groups[i])) return null;
    const group = parseInt(groups[i], 16);
    bytes[i * 2] = group >> 8;
    bytes[i * 2 + 1] = group & 0xff;
  }
  return bytes;
}

function in6(bytes, prefix, bits) {
  if (!bytes || !prefix) return false;
  const whole = bits >> 3;
  for (let i = 0; i < whole; i += 1) {
    if (bytes[i] !== prefix[i]) return false;
  }
  const rest = bits & 7;
  if (rest) {
    const mask = (0xff << (8 - rest)) & 0xff;
    if ((bytes[whole] & mask) !== (prefix[whole] & mask)) return false;
  }
  return true;
}

function v4FromBytes(bytes, at) {
  return `${bytes[at]}.${bytes[at + 1]}.${bytes[at + 2]}.${bytes[at + 3]}`;
}

function isIPv4Mapped(bytes) {
  for (let i = 0; i < 10; i += 1) {
    if (bytes[i] !== 0) return false;
  }
  return bytes[10] === 0xff && bytes[11] === 0xff;
}

const V6_BLOCKED = [
  ["::", 96], // IPv4-compatible (deprecated), loopback and unspecified
  ["100::", 64], // discard
  ["2001::", 32], // Teredo
  ["2001:2::", 48], // benchmarking
  ["2001:db8::", 32], // documentation
  ["fc00::", 7], // unique local
  ["fe80::", 10], // link-local
  ["fec0::", 10], // site-local (deprecated)
  ["ff00::", 8], // multicast
  ["64:ff9b:1::", 48], // local-use NAT64
].map(([prefix, bits]) => [parseIPv6(prefix), bits]);

/**
 * Whether an address is on the open internet: not loopback, RFC 1918,
 * CGNAT, link-local, multicast, documentation, reserved, nor an IPv4-mapped,
 * NAT64 or 6to4 form of one.
 */
export function isPublicAddress(raw) {
  const ip = stripBrackets(raw);
  if (net.isIPv4(ip)) return !V4_BLOCKED.some(([base, bits]) => in4(ip, base, bits));
  if (!net.isIPv6(ip)) return false;
  const bytes = parseIPv6(ip);
  if (!bytes) return false;
  if (isIPv4Mapped(bytes)) return isPublicAddress(v4FromBytes(bytes, 12));
  if (V6_BLOCKED.some(([prefix, bits]) => in6(bytes, prefix, bits))) return false;
  if (in6(bytes, NAT64_PREFIX, 96)) return isPublicAddress(v4FromBytes(bytes, 12));
  if (bytes[0] === 0x20 && bytes[1] === 0x02) return isPublicAddress(v4FromBytes(bytes, 2));
  return true;
}

function isFakeIp(ip) {
  return net.isIPv4(ip) && in4(ip, FAKE_IP_PREFIX[0], FAKE_IP_PREFIX[1]);
}

function isUlaOrBench(ip) {
  const bytes = net.isIPv6(ip) ? parseIPv6(ip) : null;
  return Boolean(bytes) && (in6(bytes, ULA_PREFIX, 7) || in6(bytes, BENCH6_PREFIX, 48));
}

function isLoonPaired(ip, answers) {
  const bytes = net.isIPv6(ip) ? parseIPv6(ip) : null;
  if (!bytes || !in6(bytes, LOON_PREFIX, 96)) return false;
  return answers.includes(v4FromBytes(bytes, 12));
}

/**
 * Leaves out the IPv6 answers a TUN resolver pairs with a fake or Loon IPv4
 * answer: the IPv4 answer is judged in their place, as magpie does.
 */
function usableAnswers(answers) {
  const all = answers
    .map(answer => (typeof answer === "string" ? answer : answer?.address))
    .filter(address => typeof address === "string" && address.trim())
    .map(address => stripBrackets(address));
  const hasFake = all.some(isFakeIp);
  return all.filter(address => !isLoonPaired(address, all) && !(hasFake && isUlaOrBench(address)));
}

async function lookupAddresses(host) {
  return await dns.lookup(host, {all: true});
}

/** A host's addresses, all of which must be public, or a fake-IP resolver's. */
async function publicAddresses(host, lookupImpl) {
  if (net.isIP(host)) {
    if (!isPublicAddress(host)) throw privateAddressError();
    return [host];
  }
  let answers;
  try {
    answers = await lookupImpl(host);
  } catch (error) {
    throw new Error(`${host} couldn't be resolved: ${error?.message || error}`);
  }
  const usable = usableAnswers(Array.isArray(answers) ? answers : []);
  if (usable.length === 0) throw new Error(`${host} resolves to no address`);
  // A fake-IP resolver may answer A with its benchmarking-range address while
  // AAAA still holds a real public one. Public addresses go first; the fake
  // one is the TUN's route to the real host when it has none. Any other
  // private answer is refused.
  const publicOnes = usable.filter(isPublicAddress);
  const fakeOnes = usable.filter(isFakeIp);
  if (publicOnes.length + fakeOnes.length !== usable.length) throw privateAddressError();
  return [...publicOnes, ...fakeOnes];
}

/** Refuses a URL whose host is, or resolves to, anything but public addresses. */
async function assertPublicHost(url, lookupImpl) {
  await publicAddresses(stripBrackets(url.hostname), lookupImpl);
}

/**
 * The connect-time lookup: every address is checked and the one chosen is
 * the one dialled, so a name that resolves differently the second time (DNS
 * rebinding) changes nothing.
 */
function guardedLookup(lookupImpl) {
  return (hostname, options, callback) => {
    publicAddresses(stripBrackets(hostname), lookupImpl).then(
      addresses => {
        // Node asks for all addresses when it wants to try each in turn.
        if (options?.all) callback(null, addresses.map(address => ({address, family: net.isIP(address)})));
        else callback(null, addresses[0], net.isIP(addresses[0]));
      },
      error => callback(error),
    );
  };
}

function requestPage(url, {lookupImpl, signal}) {
  const client = url.protocol === "https:" ? https : http;
  return new Promise((resolve, reject) => {
    const request = client.request({
      protocol: url.protocol,
      hostname: stripBrackets(url.hostname),
      port: url.port || undefined,
      path: `${url.pathname}${url.search}`,
      method: "GET",
      headers: {
        Accept: FETCH_ACCEPT,
        "User-Agent": FETCH_USER_AGENT,
        "Accept-Encoding": "identity",
      },
      lookup: guardedLookup(lookupImpl),
      signal,
    }, response => {
      const chunks = [];
      let size = 0;
      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        resolve({
          status: response.statusCode,
          statusText: response.statusMessage || "",
          headers: response.headers,
          body: Buffer.concat(chunks),
        });
      };
      response.on("data", chunk => {
        if (size >= WEB_FETCH_READ_BYTES) return;
        const room = WEB_FETCH_READ_BYTES - size;
        chunks.push(chunk.subarray(0, room));
        size += Math.min(chunk.length, room);
        if (size >= WEB_FETCH_READ_BYTES) {
          finish();
          response.destroy();
        }
      });
      response.on("end", finish);
      response.on("aborted", () => {
        if (settled) return;
        settled = true;
        reject(new Error("the page was cut off before it ended"));
      });
      response.on("error", error => {
        if (settled) return;
        settled = true;
        reject(error);
      });
    });
    request.on("error", error => {
      const timeout = error?.name === "AbortError" || error?.name === "TimeoutError";
      reject(timeout ? new Error(`it took longer than ${WEB_FETCH_TIMEOUT_MS / 1000} seconds`) : error);
    });
    request.end();
  });
}

function mediaType(value) {
  const matches = /^([a-z0-9!#$&^_.+-]+\/[a-z0-9!#$&^_.+-]+)/.exec(String(value ?? "").trim().toLowerCase());
  return matches ? matches[1] : "";
}

/** "html" for a page, "text" for other text, "" for neither. */
function fetchKind(contentType) {
  const type = mediaType(contentType);
  if (!type) return "text";
  if (type === "text/html" || type === "application/xhtml+xml") return "html";
  if (type.startsWith("text/") || type === "application/json" || type === "application/xml"
    || type.endsWith("+json") || type.endsWith("+xml")
    || type === "application/javascript" || type === "application/x-ndjson") return "text";
  return "";
}

function charsetLabel(contentType, body, kind) {
  const header = /charset\s*=\s*"?([^";\s]+)/i.exec(String(contentType ?? ""));
  if (header) return header[1];
  if (kind === "html") {
    const head = Buffer.from(body.subarray(0, 4096)).toString("latin1");
    const meta = /<meta[^>]+charset\s*=\s*["']?\s*([^"'\s/>;]+)/i.exec(head);
    if (meta) return meta[1];
  }
  return "utf-8";
}

function decodeBody(body, contentType, kind) {
  const label = charsetLabel(contentType, body, kind);
  try {
    return new TextDecoder(label, {fatal: false}).decode(body);
  } catch {
    return new TextDecoder("utf-8", {fatal: false}).decode(body);
  }
}

const NAMED_ENTITIES = {
  amp: "&", lt: "<", gt: ">", quot: "\"", apos: "'", nbsp: " ",
  copy: "©", reg: "®", trade: "™", hellip: "…",
  mdash: "—", ndash: "–", laquo: "«", raquo: "»",
  lsquo: "‘", rsquo: "’", ldquo: "“", rdquo: "”",
  times: "×", divide: "÷", middot: "·", bull: "•",
  deg: "°", plusmn: "±", euro: "€", pound: "£",
  yen: "¥", sect: "§", para: "¶", permil: "‰",
  larr: "←", rarr: "→", uarr: "↑", darr: "↓",
  harr: "↔", hearts: "♥", spades: "♠", clubs: "♣",
  diams: "♦", star: "☆", starf: "★",
};

function decodeEntities(text) {
  return String(text ?? "").replace(/&(#x?[0-9a-f]+|[a-z][a-z0-9]+);/gi, (whole, name) => {
    if (name[0] === "#") {
      const hex = name[1] === "x" || name[1] === "X";
      const point = parseInt(name.slice(hex ? 2 : 1), hex ? 16 : 10);
      if (!Number.isInteger(point) || point < 0 || point > 0x10ffff) return whole;
      try {
        return String.fromCodePoint(point);
      } catch {
        return whole;
      }
    }
    return NAMED_ENTITIES[name.toLowerCase()] ?? whole;
  });
}

const VOID_TAGS = new Set(["area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"]);
const RAW_TEXT_TAGS = new Set(["script", "style", "title", "textarea", "noscript"]);
// A page nested deeper than this is pathological; flattening it keeps the
// recursive writer from exhausting the stack on a hostile page.
const MAX_HTML_DEPTH = 512;

function parseAttrs(text) {
  const attrs = {};
  const pattern = /([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g;
  for (const match of text.matchAll(pattern)) {
    attrs[match[1].toLowerCase()] = decodeEntities(match[2] ?? match[3] ?? match[4] ?? "");
  }
  return attrs;
}

function pushText(stack, data) {
  if (!data) return;
  const parent = stack[stack.length - 1];
  const last = parent.children[parent.children.length - 1];
  if (last?.type === "text") last.data += data;
  else parent.children.push({type: "text", data});
}

function closeTag(stack, tag) {
  for (let i = stack.length - 1; i > 0; i -= 1) {
    if (stack[i].tag === tag) {
      stack.length = i;
      return;
    }
  }
}

/** The index just past a tag's closing ">", not counting one inside quotes; -1 at the end. */
function tagEnd(source, from) {
  let quote = "";
  for (let i = from; i < source.length; i += 1) {
    const ch = source[i];
    if (quote) {
      if (ch === quote) quote = "";
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
      continue;
    }
    if (ch === ">") return i + 1;
  }
  return -1;
}

/**
 * A tolerant HTML tree: enough of one to read a page as Markdown. Tags are
 * scanned quote-aware in one pass, so a hostile page of unclosed tags can't
 * make the parse quadratic.
 */
function parseHtml(source) {
  const root = {type: "root", children: []};
  const stack = [root];
  let index = 0;
  while (index < source.length) {
    const start = source.indexOf("<", index);
    if (start < 0) {
      pushText(stack, source.slice(index));
      break;
    }
    if (start > index) pushText(stack, source.slice(index, start));
    const next = source[start + 1] ?? "";
    if (!(next === "/" || next === "!" || next === "?" || /[a-zA-Z]/.test(next))) {
      pushText(stack, "<");
      index = start + 1;
      continue;
    }
    if (source.startsWith("<!--", start)) {
      const end = source.indexOf("-->", start + 4);
      index = end < 0 ? source.length : end + 3;
      continue;
    }
    const end = tagEnd(source, start + 1);
    if (end < 0) {
      // No closing ">" at all: the rest is text, not a tag.
      pushText(stack, source.slice(start));
      break;
    }
    const inner = source.slice(start + 1, end - 1);
    const trimmed = inner.trim();
    if (trimmed.startsWith("!") || trimmed.startsWith("?")) {
      index = end;
      continue;
    }
    if (trimmed.startsWith("/")) {
      const closing = /^\/\s*([a-zA-Z][^\s>]*)/.exec(trimmed);
      if (closing) closeTag(stack, closing[1].toLowerCase());
      index = end;
      continue;
    }
    const name = /^([a-zA-Z][^\s/>]*)/.exec(trimmed)?.[1];
    if (!name) {
      pushText(stack, "<");
      index = start + 1;
      continue;
    }
    const tag = name.toLowerCase();
    const selfClosing = /\/\s*$/.test(trimmed);
    const attrsText = trimmed.slice(name.length).replace(/\/\s*$/, "");
    const node = {type: "element", tag, attrs: parseAttrs(attrsText), children: []};
    stack[stack.length - 1].children.push(node);
    index = end;
    if (VOID_TAGS.has(tag) || selfClosing) continue;
    if (RAW_TEXT_TAGS.has(tag)) {
      const escaped = tag.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      const endPattern = new RegExp(`</\\s*${escaped}\\s*>`, "ig");
      endPattern.lastIndex = index;
      const rawEnd = endPattern.exec(source);
      const raw = source.slice(index, rawEnd ? rawEnd.index : source.length);
      if (raw) node.children.push({type: "text", data: raw});
      index = rawEnd ? rawEnd.index + rawEnd[0].length : source.length;
      continue;
    }
    if (stack.length < MAX_HTML_DEPTH) stack.push(node);
  }
  return root;
}

const MD_SKIP = new Set(["script", "style", "noscript", "template", "svg", "iframe", "object", "canvas", "select", "button", "input", "textarea"]);
const MD_BLOCK = new Set(["p", "div", "section", "article", "header", "footer", "main", "aside", "nav", "table", "tr", "blockquote", "form", "figure", "figcaption", "dl", "dt", "dd", "address", "details", "summary", "body", "ul", "ol"]);

function newMdWriter(base) {
  return {out: [], base, title: "", pre: 0, space: false, tight: false, lists: []};
}

function write(m, text) {
  if (text) m.out.push(text);
}

function lastChar(m) {
  const chunk = m.out[m.out.length - 1];
  return chunk ? chunk[chunk.length - 1] : "";
}

function atLineStart(m) {
  return m.out.length === 0 || lastChar(m) === "\n";
}

/** Ends the current line, at most n newlines in a row. */
function newline(m, n) {
  m.tight = false;
  let have = 0;
  if (m.out.length === 0) have = n;
  else {
    for (let i = m.out.length - 1; i >= 0; i -= 1) {
      let j = m.out[i].length - 1;
      while (j >= 0 && m.out[i][j] === "\n") {
        have += 1;
        j -= 1;
      }
      if (j >= 0) break;
    }
  }
  for (; have < n; have += 1) m.out.push("\n");
  m.space = false;
}

function words(m, text) {
  if (m.pre > 0) {
    write(m, text);
    return;
  }
  if (!text) return;
  const lead = /[ \t\r\n\f]/.test(text[0]);
  const trail = /[ \t\r\n\f]/.test(text[text.length - 1]);
  const fields = text.split(/\s+/).filter(Boolean);
  if (fields.length === 0) {
    if (lead) m.space = true;
    return;
  }
  if ((lead || m.space) && !atLineStart(m) && !m.tight) write(m, " ");
  m.tight = false;
  write(m, fields.join(" "));
  m.space = trail;
}

function attr(node, name) {
  return Object.prototype.hasOwnProperty.call(node.attrs, name) ? node.attrs[name] : null;
}

function nodeText(node) {
  if (node.type === "text") return decodeEntities(node.data);
  return (node.children || []).map(nodeText).join("");
}

function kids(m, node) {
  for (const child of node.children || []) walk(m, child);
}

function walk(m, node) {
  if (!node) return;
  if (node.type === "root") {
    kids(m, node);
    return;
  }
  if (node.type === "text") {
    words(m, decodeEntities(node.data));
    return;
  }
  if (node.type !== "element") return;
  const tag = node.tag;
  if (tag === "title") {
    if (!m.title) m.title += nodeText(node);
    return;
  }
  if (tag === "head") {
    for (const child of node.children) {
      if (child.type === "element" && child.tag === "title") walk(m, child);
    }
    return;
  }
  if (MD_SKIP.has(tag) || attr(node, "hidden") !== null || attr(node, "aria-hidden") === "true") return;
  switch (tag) {
    case "br":
      write(m, "\n");
      m.space = false;
      return;
    case "hr":
      newline(m, 2);
      write(m, "---");
      newline(m, 2);
      return;
    case "h1":
    case "h2":
    case "h3":
    case "h4":
    case "h5":
    case "h6":
      newline(m, 2);
      write(m, `${"#".repeat(Number(tag[1]))} `);
      m.tight = true;
      kids(m, node);
      newline(m, 2);
      return;
    case "li": {
      newline(m, 1);
      const depth = Math.max(m.lists.length - 1, 0);
      write(m, "  ".repeat(depth));
      const last = m.lists[m.lists.length - 1];
      if (last > 0) {
        write(m, `${last}. `);
        m.lists[m.lists.length - 1] += 1;
      } else {
        write(m, "- ");
      }
      m.tight = true;
      kids(m, node);
      newline(m, 1);
      return;
    }
    case "ul":
    case "ol":
      m.lists.push(tag === "ol" ? 1 : 0);
      newline(m, 1);
      kids(m, node);
      m.lists.pop();
      newline(m, 1);
      return;
    case "pre":
      newline(m, 2);
      write(m, "```\n");
      m.pre += 1;
      kids(m, node);
      m.pre -= 1;
      newline(m, 1);
      write(m, "```");
      newline(m, 2);
      return;
    case "code":
      if (m.pre > 0) {
        kids(m, node);
        return;
      }
      if (m.space && !atLineStart(m)) write(m, " ");
      m.space = false;
      write(m, "`");
      kids(m, node);
      write(m, "`");
      return;
    case "td":
    case "th":
      if (!atLineStart(m)) write(m, " | ");
      m.space = false;
      kids(m, node);
      return;
    case "a": {
      const href = String(attr(node, "href") ?? "").trim();
      let link = "";
      if (href && !href.startsWith("#")) {
        try {
          const next = new URL(href, m.base);
          if (["http:", "https:"].includes(next.protocol)) link = next.toString();
        } catch {
          // A href that isn't a URL adds no link, only its text.
        }
      }
      if (!link || m.pre > 0) {
        kids(m, node);
        return;
      }
      if (m.space && !atLineStart(m)) write(m, " ");
      m.space = false;
      const at = m.out.length;
      write(m, "[");
      m.tight = true;
      kids(m, node);
      m.tight = false;
      if (m.out.length === at + 1) {
        // A link with no text (an icon's): its URL alone says nothing.
        m.out.pop();
        return;
      }
      write(m, `](${link})`);
      return;
    }
    case "img": {
      const alt = String(attr(node, "alt") ?? "").trim();
      if (alt) words(m, ` ${alt} `);
      return;
    }
    default:
      if (MD_BLOCK.has(tag)) {
        newline(m, 2);
        if (tag === "blockquote") write(m, "> ");
        kids(m, node);
        newline(m, 2);
        return;
      }
      kids(m, node);
  }
}

function done(m) {
  const lines = m.out.join("").split("\n");
  const kept = [];
  let blank = 0;
  for (let line of lines) {
    line = line.replace(/[ \t]+$/g, "");
    const trimmed = line.trim();
    if (trimmed === "-" || trimmed === ">") line = "";
    if (line === "") {
      blank += 1;
      if (blank > 1) continue;
    } else {
      blank = 0;
    }
    kept.push(line);
  }
  return kept.join("\n").trim();
}

/** A page's title and its text as Markdown. */
function htmlText(source, base) {
  const writer = newMdWriter(base);
  walk(writer, parseHtml(source));
  return [writer.title.split(/\s+/).filter(Boolean).join(" "), done(writer)];
}

function fetchText(body, contentType, kind, base) {
  const decoded = decodeBody(body, contentType, kind);
  if (kind === "text") return ["", decoded];
  return htmlText(decoded, base);
}

function clip(text, max) {
  const chars = [...text];
  return chars.length <= max ? text : `${chars.slice(0, max).join("")}…`;
}

function clipWords(text, max) {
  return clip(text.trim().split(/\s+/).filter(Boolean).join(" "), max);
}

/** What web_fetch answers: where the page was read from, its title, and the part from offset. */
function fetchPart(final, title, text, offset, limit) {
  const lines = [`URL: ${final}`];
  if (title) lines.push(`Title: ${title}`);
  lines.push("");
  const chars = [...text];
  if (offset >= chars.length) {
    lines.push(chars.length === 0 ? "(the page has no text)" : `(the page has ${chars.length} characters, none from offset ${offset})`);
    return lines.join("\n");
  }
  const end = Math.min(offset + limit, chars.length);
  lines.push(chars.slice(offset, end).join(""));
  if (end < chars.length) lines.push("", `[${chars.length - end} more characters: call web_fetch with offset=${end} to read on]`);
  return lines.join("\n");
}

/**
 * Reads a page the agent named and returns its text for the model, or throws
 * an actionable error. The implementation is injected so a test can answer
 * without a network.
 */
export async function webFetch(rawUrl, {maxChars, offset, lookupImpl, requestImpl}) {
  const raw = String(rawUrl ?? "").trim();
  if (!raw) throw new Error("web_fetch needs a url");
  const start = fetchOffset(offset);
  const limit = fetchChars(maxChars);
  const lookup = lookupImpl ?? lookupAddresses;
  const request = requestImpl ?? requestPage;
  let target = parseFetchUrl(raw);
  const signal = AbortSignal.timeout(WEB_FETCH_TIMEOUT_MS);
  try {
    let response;
    for (let hop = 0; ; hop += 1) {
      await assertPublicHost(target, lookup);
      response = await request(target, {lookupImpl: lookup, signal});
      if (!REDIRECT_STATUSES.has(response.status)) break;
      const rawLocation = response.headers?.location;
      if (!rawLocation) break;
      if (hop >= MAX_FETCH_REDIRECTS) throw new Error(`it redirects more than ${MAX_FETCH_REDIRECTS} times`);
      const location = Array.isArray(rawLocation) ? rawLocation[0] : rawLocation;
      const next = new URL(location, target);
      if (!["http:", "https:"].includes(next.protocol) || !next.hostname) {
        throw new Error(`it redirects to ${next.protocol}//${next.host}, which web_fetch doesn't read`);
      }
      target = next;
    }
    const contentType = String(response.headers?.["content-type"] ?? "");
    const kind = fetchKind(contentType);
    const body = Buffer.isBuffer(response.body) ? response.body : Buffer.from(response.body ?? "");
    if (response.status >= 400) {
      let said = "";
      if (kind) said = fetchText(body, contentType, kind, target)[1].trim();
      throw new Error(`the site answered ${response.status}${response.statusText ? ` ${response.statusText}` : ""}${said ? `: ${clipWords(said, 300)}` : ""}`);
    }
    if (kind === "") throw new Error(`it is ${mediaType(contentType)}, not a page of text`);
    const [title, text] = fetchText(body, contentType, kind, target);
    return fetchPart(displayUrl(target), title, text, start, limit);
  } catch (error) {
    throw new Error(`couldn't fetch ${displayUrl(target)}: ${error?.message || error}`);
  }
}
