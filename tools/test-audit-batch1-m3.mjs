import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";
import test from "node:test";

const asset = name => readFileSync(new URL("../runtime/" + name, import.meta.url), "utf8");

class Element {
  constructor(tagName) {
    this.tagName = tagName;
    this.childNodes = [];
    this.attrs = new Map();
    this.style = {};
    this.className = "";
    this.classList = {toggle() {}, remove() {}, add() {}, contains() { return false; }};
    this.nodeType = 1;
    this.namespaceURI = "http://www.w3.org/2000/svg";
    this.contentWindow = {messages: [], postMessage(message) { this.messages.push(message); }};
    this.events = {};
  }
  get attributes() { return [...this.attrs].map(([name, value]) => ({name, value})); }
  setAttribute(name, value) { this.attrs.set(name, value); }
  removeAttribute(name) { this.attrs.delete(name); }
  addEventListener(type, fn) { this.events[type] = fn; }
  appendChild(node) { this.childNodes.push(node); node.parent = this; }
  append(...nodes) { nodes.forEach(node => this.appendChild(node)); }
  remove() { this.parent.childNodes = this.parent.childNodes.filter(node => node !== this); }
  set innerHTML(value) { this.childNodes = []; this.markup = value; }
  get innerHTML() { return this.markup; }
  querySelector() { return this.childNodes.find(node => node.tagName === "iframe"); }
  querySelectorAll() { return []; }
}

function viewer() {
  const stage = new Element("div"), events = {}, actions = [], requests = [];
  const window = {
    addEventListener(type, fn) { events[type] = fn; }, scrollTo() {},
    SolbraidStudioBridge: {onWidgetAction(...args) { actions.push(args); }},
    SolbraidPluginRpcBridge: {onPluginRpc(...args) { requests.push(args); }},
  };
  const document = {
    getElementById: () => stage, createElement: tag => new Element(tag),
    createTextNode: text => ({text}), documentElement: new Element("html"), body: new Element("body"),
  };
  const ctx = vm.createContext({window, document});
  for (const script of ["artifact-mermaid.js", "artifact-renderer.js"]) vm.runInContext(asset(script), ctx);
  return {stage, window, ctx, actions, requests,
    render: payload => window.SolbraidStudio.render(payload),
    message: (source, data) => events.message({source, data}),
  };
}

test("chart series, dataset and gauge reject unsafe colors, legend labels are text nodes", () => {
  const v = viewer();
  for (const value of ['red"', "<b>", "url(#a)", "expression(1)", "red;stroke:red", "javascript:", "rgb(256,0,0)"]) {
    for (const data of [
      {series: [{color: value, name: "<label>", values: [1]}], labels: ["x"]},
      {data: {datasets: [{backgroundColor: [value], label: "<label>", data: [1]}], labels: ["x"]}},
      {value: 1, color: value, label: "<label>"},
    ]) {
      v.render({kind: "chart", content: JSON.stringify(data)});
      const chip = v.stage.childNodes[0].childNodes[0].childNodes[1].childNodes[0];
      assert.equal(chip.childNodes[0].style.backgroundColor, "#3b82f6");
      assert.equal(chip.childNodes[1].text, "<label>");
    }
  }
  const m = v.window.SolbraidMermaid;
  for (const color of ["#1234", "red", "rgb(0, 4, 255)", "rgba(2, 3, 4, 0.5)", "hsla(30, 20%, 40%, 1)"]) {
    assert.equal(m.sanitizeCssColor(color), color);
  }
  const chart = m.render("flowchart TD\nA --> B\nstyle A fill:url(#a),stroke:blue,stroke-width:2px", false);
  assert.ok(chart.includes('stroke="blue"'));
  assert.ok(!chart.includes("url(#a)"));
});

test("generated SVG shares a fail-closed element and attribute filter", () => {
  const v = viewer(), root = new Element("div"), svg = new Element("svg"), rect = new Element("rect");
  root.appendChild(svg);
  svg.append(rect, new Element("script"), new Element("foreignObject"));
  for (const [key, val] of Object.entries({fill: "url(#a)", href: "data:", "xlink:href": "javascript:", onload: "bad", "data-tip": "42", stroke: "red"})) rect.setAttribute(key, val);
  const clean = v.window.SolbraidMermaid.sanitizeGeneratedSvg;
  assert.equal(clean("<svg/>"), "");
  v.ctx.DOMParser = class { parseFromString() { return {body: {firstElementChild: root}}; } };
  clean("<svg/>");
  assert.deepEqual(svg.childNodes, [rect]);
  assert.deepEqual(Object.fromEntries(rect.attrs), {"data-tip": "42", stroke: "red"});
});

test("HTML and React load inside an opaque child with a separate script policy", () => {
  const html = asset("artifact-viewer.html");
  assert.match(html, /script-src 'self';/);
  assert.doesNotMatch(html, /<script(?! src=)/);
  const v = viewer();
  for (const kind of ["html", "react"]) {
    v.render({kind, content: kind === "html" ? "<p>preview</p>" : "function App(){return <p>preview</p>}", documentToken: "host-secret"});
    const frame = v.stage.querySelector();
    assert.equal(frame.src, "artifact-sandbox.html");
    assert.ok(!frame.attrs.get("sandbox").includes("allow-same-origin"));
    frame.events.load();
    const init = frame.contentWindow.messages[0];
    assert.equal(init.type, "solbraid:init");
    assert.ok(init.html.includes("preview") && init.html.includes("SolbraidWidget"));
    assert.ok(!init.html.includes("host-secret") && !init.html.includes("window.SolbraidPlugin="));
  }
});

test("only the current frame can suggest a draft or request RPC, stale replies are dropped", () => {
  const v = viewer();
  const prompt = {type: "solbraid:widget_action", action: "prompt", payload: "draft"};
  const rpc = {type: "solbraid:plugin_rpc", reqId: "r", method: "read"};
  v.render({kind: "html", documentToken: "one", pluginId: "plugin"});
  const first = v.stage.querySelector().contentWindow;
  v.message(first, rpc);
  assert.deepEqual(v.requests, [["one", "r", "read", "{}"]]);
  v.render({kind: "html", documentToken: "two"});
  const second = v.stage.querySelector().contentWindow;
  v.message(first, prompt);
  v.message(first, rpc);
  v.message(second, {...prompt, payload: 123});
  v.message(second, {...prompt, payload: "x".repeat(8001)});
  v.message(second, {...prompt, action: "send"});
  v.message(second, prompt);
  v.message(second, rpc);
  assert.deepEqual(v.actions, [["two", "prompt", "draft"]]);
  assert.equal(v.requests.length, 1);
  assert.equal(second.messages[0].ok, false);
  v.window.SolbraidStudio.resolvePluginRpc("one", "r", true, "old result");
  assert.equal(second.messages.length, 1);
});

test("both native preview entry points load the sandbox and route prompts into chat drafts", () => {
  const kotlin = name => readFileSync(new URL("../app/src/main/java/com/galiais/agent/ui/" + name + ".kt", import.meta.url), "utf8");
  const inline = kotlin("RichInlineRenderer");
  for (const source of [inline, kotlin("ArtifactStudioSheet")]) {
    assert.match(source, /!request\.isForMainFrame && uri\.path == "\/artifact-sandbox\.html"\) return artifactSandboxResponse\(\)/);
    assert.match(source, /LocalArtifactDraft\.current/);
    assert.doesNotMatch(source, /LocalChatPromptSender\.current|conversations\.send\(/);
  }
  assert.match(kotlin("ChatScreen"), /LocalArtifactDraft provides \{ text -> restoreDraft\(text\) \}/);
  const bootstrap = inline.match(/<!doctype html><meta charset="utf-8"><script>([\s\S]*?)<\/script>/)[1];
  const writes = [], parent = {};
  let listener;
  const context = {parent, addEventListener: (_, fn) => { listener = fn; },
    removeEventListener: () => { listener = null; },
    document: {open() {}, write(html) { writes.push(html); }, close() {}}};
  vm.runInNewContext(bootstrap, context);
  const data = {type: "solbraid:init", html: "<p>preview</p>"};
  listener({source: {}, data});
  listener({source: parent, data: {type: "unexpected"}});
  assert.deepEqual(writes, []);
  listener({source: parent, data});
  assert.deepEqual(writes, [data.html]);
  assert.equal(listener, null);
});

test("island notifications install private content, redacted public copy and authenticated decisions", () => {
  const src = file => readFileSync(new URL("../app/src/main/java/com/galiais/agent/" + file + ".kt", import.meta.url), "utf8");
  const notification = src("island/DynamicIslandNotificationAdapter");
  assert.match(notification, /setVisibility\(Notification\.VISIBILITY_PRIVATE\)/);
  const publicCopy = notification.match(/\.setPublicVersion\(([\s\S]+?)\.build\(\)/)[1];
  assert.match(publicCopy, /publicStatus\(state\.phase\)/);
  assert.doesNotMatch(publicCopy, /copy\.|state\.(?!phase)|addAction|addExtras/);
  assert.match(notification, /Build\.VERSION\.SDK_INT >= Build\.VERSION_CODES\.S\) setAuthenticationRequired\(true\)/);
  for (const label of ["允许本次", "拒绝"]) assert.ok(notification.includes('addAction(approvalAction("' + label + '"'));
  const service = src("VmRuntimeService");
  assert.match(service, /KeyguardManager::class\.java\)\?\.isKeyguardLocked != false/);
  assert.match(service, /pendingNotificationDecision\(locked, engine, conversation,[\s\S]*?requests\.value\) \?: return/);
});
