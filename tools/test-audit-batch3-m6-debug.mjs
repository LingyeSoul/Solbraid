import assert from "node:assert/strict";
import fs from "node:fs/promises";
import {once} from "node:events";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import {createDebugHub} from "../runtime/debug-hub.mjs";
import {createDevToolsHub} from "../runtime/dev-tools-hub.mjs";
import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";

async function temp(t) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-debug-"));
  t.after(() => fs.rm(home, {recursive: true, force: true}));
  return home;
}

test("large log tail reads only the required end blocks", async t => {
  const home = await temp(t);
  const dir = path.join(home, ".galiais/logs");
  await fs.mkdir(dir, {recursive: true});
  const file = path.join(dir, "agent-hub.log");
  const size = 32 * 1024 * 1024;
  const handle = await fs.open(file, "w");
  await handle.truncate(size);
  await handle.close();
  const lines = Array.from({length: 32}, (_, i) => "末行 " + i);
  await fs.appendFile(file, lines.join("\n"));
  const open = fs.open.bind(fs);
  let scanned = 0;
  t.mock.method(fs, "readFile", () => { throw Error("unexpected whole-file read"); });
  t.mock.method(fs, "open", async (...args) => {
    const h = await open(...args);
    const read = h.read.bind(h);
    h.read = async (buf, off, length, position) => {
      assert.ok(position >= size - 512 * 1024);
      scanned += length;
      return read(buf, off, length, position);
    };
    return h;
  });
  const hub = createDebugHub({home});
  assert.equal((await hub.readLogs({lines: 20})).text, lines.slice(-20).join("\n"));
  assert.equal(scanned, 16384);
  scanned = 0;
  assert.ok((await hub.readLogs({lines: 500})).text.endsWith(lines.at(-1)));
  assert.equal(scanned, 512 * 1024);
  await fs.appendFile(file, "\n");
  assert.equal((await hub.readLogs({lines: 20})).text, lines.slice(-20).join("\n") + "\n");
});

async function tcpLab(t, onConnection, notify = () => {}) {
  const home = await temp(t);
  const server = net.createServer(onConnection);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const hub = createDevToolsHub({home, baseEnv: () => ({}), notify});
  t.after(async () => {
    await hub.closeAll();
    await new Promise(resolve => server.close(resolve));
  });
  return {hub, port: server.address().port};
}

test("connecting entries reserve ID and capacity; old close cannot delete replacement", async t => {
  const {hub, port} = await tcpLab(t, sock => sock.resume());
  const open = connId => hub.openTcp({connId, port});
  const old = open("reuse");
  const rejected = assert.rejects(old);
  hub.closeTcp({connId: "reuse"});
  const replacement = open("reuse");
  const pending = Array.from({length: 63}, (_, i) => open("c-" + i));
  await Promise.all([assert.rejects(open("reuse"), /占用/), assert.rejects(open("extra"), /过多/),
    rejected, replacement, ...pending]);
  assert.equal((await hub.writeTcp({connId: "reuse", dataBase64: "QQ=="})).ok, true);
});

test("finalOffset follows every byte of a multi-frame response", {timeout: 5000}, async t => {
  const body = Buffer.alloc(380001, 97);
  const frames = [];
  let ended;
  const closed = new Promise(resolve => { ended = resolve; });
  const {hub, port} = await tcpLab(t, s => s.end(body), (method, params) => {
    frames.push({method, ...params});
    if (method === "tcp/closed") ended();
  });
  await hub.openTcp({connId: "large", port});
  await closed;
  const eof = frames.pop();
  let bytes = 0;
  const chunks = frames.map(frame => {
    assert.equal(frame.method, "tcp/data");
    assert.equal(frame.offset, bytes);
    const chunk = Buffer.from(frame.dataBase64, "base64");
    bytes += chunk.length;
    return chunk;
  });
  assert.deepEqual(Buffer.concat(chunks), body);
  assert.equal(eof.finalOffset, bytes);
});

test("keyboard and clipboard audit rows on disk only contain input lengths", async t => {
  const home = await temp(t);
  const hub = createComputerUseHub({home});
  const text = "剪贴板-secret-input";
  await hub.execute("hosts", {action: "add", id: "pc", address: "127.0.0.1", token: "test-token",
    transport: "lan", permissionLevel: "observe"});
  for (const action of ["keyboard", "clipboard"]) {
    await assert.rejects(hub.execute(action, {hostId: "pc", action: action === "keyboard" ? "type" : "set", text}));
  }
  const log = await fs.readFile(path.join(home, ".galiais/computer-use/audit.jsonl"), "utf8");
  assert.ok(!log.includes(text));
  const rows = log.trim().split("\n").map(line => JSON.parse(line)).filter(row => row.params?.text);
  assert.equal(rows.length, 2);
  for (const row of rows) assert.deepEqual(row.params.text, {type: "string", chars: text.length, bytes: Buffer.byteLength(text)});
});
