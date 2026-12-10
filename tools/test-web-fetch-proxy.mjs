import assert from "node:assert/strict";
import {webFetch, isPublicAddress, WEB_FETCH_TOOL_SPEC} from "../runtime/web-fetch-proxy.mjs";

const publicLookup = async () => [{address: "93.184.216.34", family: 4}];
const privateLookup = async host => [{address: host === "intranet.test" ? "10.1.2.3" : "127.0.0.1", family: 4}];

function page(contentType, body, status = 200, statusText = "OK", headers = {}) {
  return {status, statusText, headers: {"content-type": contentType, ...headers}, body: Buffer.isBuffer(body) ? body : Buffer.from(body)};
}

const pages = new Map([
  ["https://example.test/page", page("text/html; charset=utf-8", `<!doctype html><html><head><title> Go  1.27 notes </title><style>body{color:red}</style><script>alert("no")</script></head>
<body><nav><a href="/"><svg></svg></a></nav><h1> Release   notes</h1>
<p>Go 1.27 is <b>out</b>. See <a href="/dl/?v=1.27">the downloads</a> &amp; <a href="#top">top</a>.</p>
<ul><li> faster <code>go test</code></li><li>new <a href="https://pkg.go.dev/iter"> iter </a></li></ul>
<pre>go install golang.org/dl/go1.27@latest
go1.27 download</pre><div hidden>secret</div><noscript>enable js</noscript></body></html>`)],
  ["https://example.test/old", page("text/html", "{}", 302, "Found", {location: "/page"})],
  ["https://example.test/to-private", page("text/html", "{}", 302, "Found", {location: "http://intranet.test/"})],
  ["https://example.test/long", page("text/plain", "abcdefghij".repeat(50))],
  ["https://example.test/png", page("image/png", "\x89PNG\r\n\x1a\n")],
  ["https://example.test/gone", page("text/html", "<h1>Not here</h1>", 404, "Not Found")],
  ["https://example.test/deep", page("text/html", `${"<div>".repeat(2000)}deep${"</div>".repeat(2000)}`)],
  ["https://example.test/hostile", page("text/html", "<x \"".repeat(1000000))],
  ["https://fake.test/", page("text/plain", "fake ok")],
  ["https://mixed.test/", page("text/plain", "mixed ok")],
]);

const requests = [];
const requestPage = async (url, {lookupImpl, signal}) => {
  requests.push(url.toString());
  const found = pages.get(url.toString());
  return found ?? page("text/plain", "missing", 404, "Not Found");
};

const gbk = Buffer.concat([
  Buffer.from('<html><head><meta charset="gbk"><title>', "latin1"),
  Buffer.from([0xd6, 0xd0, 0xce, 0xc4]),
  Buffer.from("</title></head><body><p>", "latin1"),
  Buffer.from([0xc4, 0xe3, 0xba, 0xc3]),
  Buffer.from("</p></body></html>", "latin1"),
]);
pages.set("https://example.test/gbk", page("text/html", gbk));

try {
  const got = await webFetch("https://example.test/old", {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: requestPage});
  const want = "URL: https://example.test/page\nTitle: Go 1.27 notes\n\n"
    + "# Release notes\n\n"
    + "Go 1.27 is out. See [the downloads](https://example.test/dl/?v=1.27) & top.\n\n"
    + "- faster `go test`\n- new [iter](https://pkg.go.dev/iter)\n\n"
    + "```\ngo install golang.org/dl/go1.27@latest\ngo1.27 download\n```";
  assert.equal(got, want, "an HTML page is read as Markdown, a redirect is followed, and the scripts, styles and hidden text are dropped");

  const chinese = await webFetch("https://example.test/gbk", {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(chinese.includes("Title: 中文") && chinese.endsWith("你好"), "a page is decoded from the charset its meta names");

  const first = await webFetch("https://example.test/long", {maxChars: 200, offset: null, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(first.includes(`\n\n${"abcdefghij".repeat(20)}\n\n[300 more characters: call web_fetch with offset=200 to read on]`), "a long page comes in parts");
  const last = await webFetch("https://example.test/long", {maxChars: 200, offset: 400, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(last.endsWith(`\n\n${"abcdefghij".repeat(10)}`), "offset reads on from where the last part stopped");
  const past = await webFetch("https://example.test/long", {maxChars: null, offset: 900, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(past.includes("none from offset 900"), "an offset past the end says how long the page is");

  await assert.rejects(
    webFetch("https://example.test/png", {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: requestPage}),
    error => error.message.includes("image/png, not a page of text"),
  );
  await assert.rejects(
    webFetch("https://example.test/gone", {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: requestPage}),
    error => error.message.includes("the site answered 404 Not Found: # Not here"),
  );
  const deep = await webFetch("https://example.test/deep", {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(deep.endsWith("deep"), "a pathologically nested page is flattened instead of exhausting the stack");
  const hostile = await webFetch("https://example.test/hostile", {maxChars: 100, offset: null, lookupImpl: publicLookup, requestImpl: requestPage});
  assert(hostile.startsWith("URL: "), "a page of unclosed tags is parsed in one pass, not quadratically");

  const neverRequest = async () => { throw new Error("an unexpected request was made"); };
  for (const url of ["http://127.0.0.1/", "http://localhost/", "http://intranet.test/", "http://169.254.169.254/latest/meta-data/", "http://[::1]/", "http://192.168.1.1/"]) {
    await assert.rejects(
      webFetch(url, {maxChars: null, offset: null, lookupImpl: privateLookup, requestImpl: neverRequest}),
      error => error.message.includes("private address"),
      `${url} is not fetched`,
    );
  }
  for (const url of ["file:///etc/passwd", "ftp://example.com/", "gopher://x/", "example.com", ""]) {
    await assert.rejects(
      webFetch(url, {maxChars: null, offset: null, lookupImpl: publicLookup, requestImpl: neverRequest}),
      error => error.message.includes("only http:// and https://") || error.message.includes("needs a url"),
      `${url} is refused before any fetch`,
    );
  }

  const fake = await webFetch("https://fake.test/", {maxChars: null, offset: null, lookupImpl: async () => [{address: "198.18.0.42", family: 4}], requestImpl: requestPage});
  assert(fake.endsWith("fake ok"), "a TUN fake-IP answer is carried, as magpie's fetch does");
  const mixed = await webFetch("https://mixed.test/", {maxChars: null, offset: null, lookupImpl: async () => [{address: "198.19.62.61", family: 4}, {address: "93.184.216.34", family: 4}], requestImpl: requestPage});
  assert(mixed.endsWith("mixed ok"), "a fake-IP answer beside a public one is carried when the public one can be tried first");
  await assert.rejects(
    webFetch("https://mixed.test/", {maxChars: null, offset: null, lookupImpl: async () => [{address: "198.19.62.61", family: 4}, {address: "10.0.0.1", family: 4}], requestImpl: neverRequest}),
    error => error.message.includes("private address") && !error.message.includes("unexpected request"),
    "a fake-IP answer never excuses a real private answer beside it",
  );

  const redirectLookup = async host => [{address: host === "intranet.test" ? "10.1.2.3" : "93.184.216.34", family: 4}];
  requests.length = 0;
  await assert.rejects(
    webFetch("https://example.test/to-private", {maxChars: null, offset: null, lookupImpl: redirectLookup, requestImpl: requestPage}),
    error => error.message.includes("private address"),
    "a redirect to a private address is refused too",
  );
  assert(requests.some(url => url.endsWith("/to-private")), "the public hop is requested before the redirect is judged");
  assert(!requests.some(url => url.includes("intranet.test")), "the private redirect target is never requested");

  for (const address of ["127.0.0.1", "127.9.9.9", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "100.100.100.100", "0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "::", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::ffff:169.254.169.254", "::ffff:100.64.0.1", "fe80::1", "fc00::1", "fd12::1", "ff02::1", "64:ff9b::7f00:1", "2002:7f00:1::", "::7f00:1"]) {
    assert.equal(isPublicAddress(address), false, `${address} is private`);
  }
  for (const address of ["8.8.8.8", "93.184.216.34", "::ffff:8.8.8.8", "2606:4700::1111", "64:ff9b::808:808"]) {
    assert.equal(isPublicAddress(address), true, `${address} is public`);
  }

  assert.equal(WEB_FETCH_TOOL_SPEC.name, "web_fetch");
  assert.equal(WEB_FETCH_TOOL_SPEC.inputSchema.required[0], "url");
  await assert.rejects(
    webFetch("https://example.test/page", {maxChars: 1.5, offset: null, lookupImpl: publicLookup, requestImpl: requestPage}),
    error => error.message.includes("integer"),
  );
  await assert.rejects(
    webFetch("https://example.test/page", {maxChars: null, offset: -1, lookupImpl: publicLookup, requestImpl: requestPage}),
    error => error.message.includes("negative"),
  );

  console.log("web-fetch-proxy: ok");
} finally {
  pages.clear();
}
