import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import childProcess from "node:child_process";
import {syncBuiltinESMExports} from "node:module";
import {fileURLToPath} from "node:url";

if (!process.argv.includes("--fixture")) {
  const fixture = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-m5-ssh-"));
  try {
    childProcess.execFileSync(process.execPath, [fileURLToPath(import.meta.url), "--fixture"], {
      env: {...process.env, HOME: fixture}, stdio: "inherit",
    });
  } finally {
    await fs.rm(fixture, {recursive: true, force: true});
  }
} else {
  // Inspect exactly what the tunnel sends to OpenSSH, without opening a network connection.
  let argv;
  childProcess.spawn = (program, args) => {
    assert.equal(program, "/usr/bin/ssh");
    argv = args;
    throw Error("captured tunnel invocation");
  };
  syncBuiltinESMExports();
  const {syncSshHosts, startSshTunnel} = await import("../runtime/env-ssh-hub.mjs");
  const host = {id: "target", alias: "test-target", host: "127.0.0.1", port: 2222};
  const spec = {hostId: host.id, id: "dynamic", localPort: 12080, mode: "dynamic"};
  async function tunnelConfig() {
    argv = null;
    await assert.rejects(startSshTunnel(spec), /captured tunnel invocation/);
    return childProcess.execFileSync("/usr/bin/ssh", ["-G", ...argv], {encoding: "utf8"});
  }

  const keys = [];
  for (const name of ["old", "new"]) {
    const file = path.join(os.homedir(), name);
    childProcess.execFileSync("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-f", file]);
    keys.push((await fs.readFile(file + ".pub", "utf8")).split(" ").slice(0, 2).join(" "));
  }
  for (const key of keys) {
    await syncSshHosts({hosts: [{...host, nativeKeys: [key]}]});
    const config = await tunnelConfig();
    assert.match(config, /^stricthostkeychecking (?:yes|true)$/m);
    assert.match(config, /^globalknownhostsfile \/dev\/null$/m);
    assert.match(config, /^updatehostkeys (?:no|false)$/m);
    const file = config.match(/^userknownhostsfile (.+)$/m)[1];
    const lookup = config.match(/^hostkeyalias (.+)$/m)[1];
    assert.equal((await fs.stat(file)).mode & 0o777, 0o600);
    assert.equal((await fs.readFile(file, "utf8")).trim(), lookup + " " + key);
    assert.match(childProcess.execFileSync("ssh-keygen", ["-F", lookup, "-f", file], {encoding: "utf8"}), /ssh-ed25519/);
  }
  await assert.rejects(syncSshHosts({hosts: [{...host, nativeKeys: ["bad\nrecord"]}]}));
  const pinnedFile = (await tunnelConfig()).match(/^userknownhostsfile (.+)$/m)[1];
  await syncSshHosts({hosts: [{...host, nativeKeys: []}]});
  assert.equal(await fs.readFile(pinnedFile, "utf8"), "");
  assert.match(await tunnelConfig(), /^stricthostkeychecking accept-new$/m);
  console.log("PASS dynamic tunnel native pin, rotation and revocation");
}
