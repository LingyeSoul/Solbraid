import assert from "node:assert/strict";
import {mkdtemp, readFile, readdir, rm, writeFile} from "node:fs/promises";
import {tmpdir} from "node:os";
import path from "node:path";
import test from "node:test";
import {atomicWriteTextFile, encodeTextBuffer} from "../runtime/safe-file-io.mjs";

test("Latin-1 accepts FF and rejects U+0100 at its input offset", () => {
  assert.deepEqual(encodeTextBuffer("ÿ", "latin1"), Buffer.from([0xff]));
  assert.throws(() => encodeTextBuffer("a\nĀ", "latin1", "CRLF"), /iso-8859-1.*U\+100.*偏移 2/);
});

test("GB18030 preserves two-byte and both four-byte ranges", () => {
  assert.equal(encodeTextBuffer("\u0080", "gb18030").toString("hex"), "81308130");
  assert.equal(encodeTextBuffer("𐀀", "gb18030").toString("hex"), "90308130");
  const text = "中文?😀\uFFFD\u{10FFFF}";
  assert.equal(new TextDecoder("gb18030", {fatal: true}).decode(encodeTextBuffer(text, "gb18030")), text);
});

test("invalid edits leave the destination and its directory intact", async () => {
  const dir = await mkdtemp(path.join(tmpdir(), "solbraid-codec-"));
  try {
    const file = path.join(dir, "doc");
    const original = Buffer.from([0x81, 0x30, 0x81, 0x30]);
    await writeFile(file, original);
    for (const [encoding, value, diagnostic] of [
      ["latin1", "a中", /iso-8859-1.*U\+4E2D.*偏移 1/],
      ["gb18030", "𐀀\ud800", /gb18030.*U\+D800.*偏移 2/],
    ]) {
      await assert.rejects(atomicWriteTextFile(file, value, {
        encoding, sessionId: "encoding-test", checkpointRoot: path.join(dir, "checkpoints"),
      }), diagnostic);
      assert.deepEqual(await readFile(file), original);
      assert.deepEqual(await readdir(dir), ["doc"]);
    }
  } finally {
    await rm(dir, {recursive: true, force: true});
  }
});
