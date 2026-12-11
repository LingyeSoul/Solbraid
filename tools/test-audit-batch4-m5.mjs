import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {once} from "node:events";
import {mkdtemp, readFile, rm, writeFile} from "node:fs/promises";
import net from "node:net";
import {tmpdir} from "node:os";
import path from "node:path";
import {setTimeout as delay} from "node:timers/promises";
import test from "node:test";
import {safeEditFile} from "../runtime/safe-file-io.mjs";
import {createTerminalHub} from "../runtime/terminal-hub.mjs";

test("large line patches preserve BOM, split CRLF, mixed separators and unterminated EOF", async () => {
  const dir = await mkdtemp(path.join(tmpdir(), "m5-patch-"));
  try {
    const file = path.join(dir, "mixed");
    const prefix = "\uFEFF" + "x".repeat(65535) + "\r\n";
    const giant = "z".repeat(4 * 1024 * 1024);
    const original = prefix + "replace\rold\n" + giant + "\r\ntail";
    await writeFile(file, original);
    assert.equal((await safeEditFile(file, {startLine: 2, endLine: 3, newText: "中文"})).streamingPatch, true);
    const expected = prefix + "中文\n" + giant + "\r\ntail";
    assert.deepEqual(await readFile(file), Buffer.from(expected));
    await safeEditFile(file, {startLine: 4, endLine: 4, newText: "END"});
    const final = Buffer.from(expected.slice(0, -4) + "END");
    assert.deepEqual(await readFile(file), final);
    await assert.rejects(safeEditFile(file, {startLine: 2, endLine: 20, newText: ""}), /越界/);
    assert.deepEqual(await readFile(file), final);
  } finally {
    await rm(dir, {recursive: true, force: true});
  }
});

async function waitFor(check, diagnostic) {
  for (let i = 0; i < 150; i++) {
    if (check()) return;
    await delay(40);
  }
  assert.fail(diagnostic());
}

test("hub resize reaches the target foreground process group and changes stty size", async () => {
  const token = "batch4-m5-test-token";
  const bridge = spawn(process.execPath, ["runtime/env-pty-bridge.mjs", token, "/bin/sh", "/tmp"]);
  const hub = createTerminalHub({home: tmpdir(), baseEnv: () => process.env, notify() {}});
  let socket, output = "", ready = "", errors = "";
  bridge.stderr.on("data", c => { errors += c; });
  bridge.stdout.on("data", c => { ready += c; });
  try {
    await waitFor(() => /^READY \d+\n/.test(ready), () => "bridge startup: " + errors);
    const {ptyId, streamPort, streamToken} = await hub.openPty({
      cwd: tmpdir(), streamOnly: true, linuxBridgePort: Number(ready.split(" ")[1]), linuxBridgeToken: token,
    });
    socket = net.connect(streamPort, "127.0.0.1");
    await once(socket, "connect");
    socket.write(JSON.stringify({ptyId, token: streamToken}) + "\n");
    let buf = Buffer.alloc(0), auth = false;
    socket.on("data", c => {
      buf = Buffer.concat([buf, c]);
      if (!auth) {
        if (buf.length < 3) return;
        assert.equal(buf.subarray(0, 3).toString(), "OK\n");
        buf = buf.subarray(3);
        auth = true;
      }
      while (buf.length >= 5 && buf.length >= 5 + buf.readUInt32BE(1)) {
        const end = 5 + buf.readUInt32BE(1);
        if (buf[0] === 1) output += buf.subarray(5, end).toString();
        buf = buf.subarray(end);
      }
    });
    await hub.writePty({ptyId, data: "sh -c 'trap \"stty size; exit 0\" WINCH; printf \"%s%s\\n\" M5 READY; while :; do sleep 0.1; done'\n"});
    await waitFor(() => output.includes("M5READY"), () => output + errors);
    const resize = Buffer.from([2, 0, 0, 0, 4, 0, 97, 0, 31]);
    socket.write(resize.subarray(0, 3));
    socket.write(resize.subarray(3));
    await waitFor(() => output.includes("31 97"), () => output + errors);
  } finally {
    socket?.destroy();
    await hub.closeAll();
    bridge.kill();
  }
});

test("new hub falls back to raw data when an older bridge replies OK", async () => {
  const token = "batch4-m5-legacy-token";
  let input = Buffer.alloc(0), auth = "", peer;
  const server = net.createServer(socket => {
    peer = socket;
    socket.on("data", chunk => {
      input = Buffer.concat([input, chunk]);
      if (!auth && input.includes(10)) {
        const end = input.indexOf(10);
        auth = input.subarray(0, end).toString().trim();
        input = input.subarray(end + 1);
        socket.write("OK\n");
      }
    });
  });
  const hub = createTerminalHub({home: tmpdir(), baseEnv: () => process.env, notify() {}});
  try {
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    const {ptyId} = await hub.openPty({
      cwd: tmpdir(), streamOnly: true, linuxBridgePort: server.address().port, linuxBridgeToken: token,
    });
    await hub.resizePty({ptyId, cols: 105, rows: 44});
    const bytes = Buffer.from([2, 0, 0, 0, 4, 27, 255]);
    await hub.writePty({ptyId, dataBase64: bytes.toString("base64")});
    await waitFor(() => input.length >= bytes.length, () => "legacy bridge received " + input.toString("hex"));
    assert.equal(auth, "AUTH " + token);
    assert.deepEqual(input, bytes);
  } finally {
    peer?.destroy();
    await hub.closeAll();
    server.close();
  }
});
