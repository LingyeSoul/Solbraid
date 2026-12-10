import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";

export async function testRuntimeDeployment() {
  if (process.platform === "win32") return;
  const runtime = fileURLToPath(new URL("../runtime/", import.meta.url));
  const manifest = JSON.parse(fs.readFileSync(path.join(runtime, "components.json"), "utf8"));
  // AGP decompresses a ".gz" asset and drops the suffix; a runtime file
  // shipped under such a name is missing from the guest runtime.
  assert.ok(!manifest.runtimeFiles.some(name => name.endsWith(".gz")),
    "runtime files must not end in .gz: Android's asset step renames them");
  assert.ok(manifest.runtimeFiles.includes("models-dev.bin"), "models.dev snapshot must ship with the runtime");
  assert.ok(fs.existsSync(path.join(runtime, "models-dev.bin")), "models-dev.bin must exist");
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-deploy-test-"));
  try {
    const source = path.join(home, "source");
    fs.mkdirSync(source);
    // Include an unlisted future module to catch regressions to hard-coded copy lists.
    const names = [...new Set([...manifest.runtimeFiles, "components.json", "pc-agent-native.tgz", "future-module.mjs"])];
    for (const name of names) fs.writeFileSync(path.join(source, name), `fixture:${name}\n`);
    const scripts = ["prepare-vm-runtime.sh", "prepare-proot-runtime.sh", "sync-hot-runtime.sh", "sync-hot-runtime-proot.sh"];
    for (const script of scripts) {
      const text = fs.readFileSync(path.join(runtime, script), "utf8");
      const loop = text.match(/while IFS= read -r name; do[\s\S]*?done < "\$source\/guest-runtime\.list"/);
      assert.ok(loop, `${script} must consume the generated guest file list`);
      const root = path.join(home, script);
      const output = path.join(root, "opt/galiais-codex/android");
      fs.mkdirSync(output, {recursive: true});
      fs.writeFileSync(path.join(source, "guest-runtime.list"), names.join("\n") + "\n");
      const run = () => spawnSync("sh", ["-c", 'set -eu\nsource="$1"\nroot="$2"\n' + loop[0], "deployment-test", source, root], {encoding: "utf8"});
      const result = run();
      assert.equal(result.status, 0, `${script}: ${result.stderr}`);
      for (const name of names) {
        assert.equal(fs.readFileSync(path.join(output, name), "utf8"), `fixture:${name}\n`, `${script}: ${name}`);
        assert.equal(fs.statSync(path.join(output, name)).mode & 0o777, name.endsWith(".sh") ? 0o755 : 0o644);
      }
      assert.equal(fs.readdirSync(output).some(name => name.endsWith(".next")), false);
      fs.writeFileSync(path.join(source, "guest-runtime.list"), "../escape\n");
      assert.notEqual(run().status, 0, `${script} must reject traversal entries`);
    }
  } finally { fs.rmSync(home, {recursive: true, force: true}); }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testRuntimeDeployment();
  console.log("RUNTIME_DEPLOYMENT_TESTS_PASSED");
}
