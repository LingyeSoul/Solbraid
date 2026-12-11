import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {execFileSync, spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";

const repo = fileURLToPath(new URL("../", import.meta.url));
const read = name => fs.readFileSync(path.join(repo, name), "utf8");
const runtime = name => read("runtime/" + name);
const source = name => read("app/src/main/java/com/galiais/agent/" + name + ".kt");
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "batch4-m1-"));
function shell(program, args = []) {
    return execFileSync("bash", ["-c", "set -eu\n" + program, "test", ...args], {cwd: tmp, encoding: "utf8"});
}

function testAndroidWiring() {
    const app = source("GaliaisApplication");
    assert.match(app, /isUserUnlocked == true.*getOrDefault\(false\)/);
    assert.match(app, /registerReceiver\(unlockReceiver, filter\)\s*}\s*if \(isUnlocked\(\)\) unlockReceiver.finish\(\)/);
    assert.match(app, /if \(!ceInitialized.compareAndSet\(false, true\)\) return/);
    const mobile = source("engine/mobile/MobileUseEngine");
    const metadata = mobile.slice(mobile.indexOf("internal fun buildBaselineDexMetadata"), mobile.indexOf("internal enum class SensitiveReadDecision"));
    assert.doesNotMatch(metadata, /readBytes\(/);
    assert.match(metadata, /copied <= source.size/);
    assert.match(mobile, /onCleanupStaged = \{ stagedLeases.discard/);
}

function testNpm() {
    const script = path.join(repo, "runtime/prepare-vm-runtime.sh");
    const archive = path.join(tmp, "npm.tar.gz");
    const root = path.join(tmp, "root");
    const modules = path.join(root, "opt/galiais-codex/usr/lib/chatgpt/resources/lib/node_modules");
    const live = path.join(modules, "npm");
    const payload = path.join(tmp, "src/lib/node_modules/npm");
    fs.mkdirSync(path.join(payload, "bin"), {recursive: true});
    fs.writeFileSync(path.join(payload, "bin/npm-cli.js"), "cli");
    fs.writeFileSync(path.join(payload, "package.json"), "{}");
    const pack = () => execFileSync("tar", ["-czf", archive, "-C", path.join(tmp, "src"), "lib"]);
    function run(action, expected, ...args) {
        const result = spawnSync("sh", [script, action, root, archive, ...args], {encoding: "utf8"});
        assert.equal(result.status, expected, result.stderr);
    }
    fs.mkdirSync(live, {recursive: true});
    fs.writeFileSync(path.join(live, "legacy"), "old");
    pack();
    run("--check-npm", 3);
    run("--prepare-npm", 0);
    run("--check-npm", 0);
    assert.ok(!fs.existsSync(path.join(live, "legacy")));
    const first = fs.readlinkSync(live);
    run("--prepare-npm", 0);
    assert.equal(fs.readlinkSync(live), first);
    fs.writeFileSync(path.join(live, "package.json"), "broken");
    run("--check-npm", 3);
    run("--prepare-npm", 0);
    assert.equal(fs.readFileSync(path.join(live, "package.json"), "utf8"), "{}");
    const manifest = path.join(live, ".npm-files.sha256");
    fs.writeFileSync(manifest, fs.readFileSync(manifest, "utf8").split("\n")[0] + "\n");
    run("--check-npm", 3);
    run("--prepare-npm", 0);
    run("--check-npm", 0);
    fs.writeFileSync(path.join(payload, "version"), "2");
    pack();
    run("--check-npm", 3);
    run("--prepare-npm", 0, payload); // Kotlin-prepared tree
    assert.equal(fs.readFileSync(path.join(live, "version"), "utf8"), "2");
    const current = fs.readlinkSync(live);
    fs.writeFileSync(archive, "truncated");
    assert.notEqual(spawnSync("sh", [script, "--prepare-npm", root, archive]).status, 0);
    assert.equal(fs.readlinkSync(live), current);
    assert.equal(fs.readdirSync(modules).filter(n => n.startsWith(".npm-generation.")).length, 1);
    assert.match(runtime("prepare-proot-runtime.sh"), /prepare-vm-runtime.sh" --prepare-npm/);
    assert.match(source("LinuxRuntime"), /--check-npm[\s\S]+unpackLocalTar\(npmArchive[\s\S]+--prepare-npm/);
}

function testProperties() {
    const script = runtime("self-build-apk.sh");
    const fn = script.slice(script.indexOf("update_sdk_dir() ("), script.indexOf("detect_arch()"));
    assert.equal(script.split('update_sdk_dir "$repo_dir" "$android_home"').length - 1, 2);
    const props = path.join(tmp, "local.properties");
    const update = () => shell(fn + 'update_sdk_dir "$PWD" "/sdk path/new"', []);
    update();
    assert.equal(fs.readFileSync(props, "utf8"), "sdk.dir=/sdk path/new\n");
    const keep = "# sdk.dir=ignored\r\nextra = a=b\r\nmulti=one\\\r\n sdk.dir=part of value\r\n";
    fs.writeFileSync(props, keep + "  sdk.dir : old\\\r\n path\r\nsdk.dir=duplicate\nother=yes\n");
    update();
    assert.equal(fs.readFileSync(props, "utf8"), keep + "sdk.dir=/sdk path/new\r\nother=yes\n");
    fs.writeFileSync(props, "sdk.dir=old\nlast=value");
    update();
    assert.equal(fs.readFileSync(props, "utf8"), "sdk.dir=/sdk path/new\nlast=value");
    fs.writeFileSync(props, "last=value");
    update();
    assert.equal(fs.readFileSync(props, "utf8").trimEnd(), "last=value\nsdk.dir=/sdk path/new");
}

function testWatchdog() {
    const src = runtime("self-update-watchdog.sh");
    const install = src.slice(src.indexOf("pm_install_stream()"), src.indexOf("heartbeat_instance()"));
    const status = src.slice(src.indexOf("write_status()"), src.indexOf("\n}", src.indexOf("write_status()")) + 2);
    const decode = src.match(/case "\$install_out" in[\s\S]*?esac/g);
    assert.equal(decode.length, 2);
    assert.equal(decode[0], decode[1]);
    const harness = [
        install, status, "WORK_DIR=$PWD STATUS_FILE=$PWD/status TX_ID=t TARGET_VERSION=1",
        "now_ms() { echo 1; }", "regular_or_absent() { :; }", "log_line() { :; }",
        "pm() { case $1 in install-create) echo '[123]' ;; install-commit) \"$commit\" ;; *) cat >/dev/null ;; esac; }",
        "echo apk > file.apk", "echo dm > file.dm", "commit=$1",
        'install_out=$(pm_install_with_optional_dm file.apk file.dm -r -t)', decode[0],
        "write_status healthy true false ok", "cat status"
    ].join("\n");
    for (const success of [true, false]) {
        assert.equal(JSON.parse(shell(harness, [String(success)])).dmSubmitted, success);
    }
    assert.doesNotMatch(install, /AOT/);
}

try {
    testAndroidWiring();
    testNpm();
    testProperties();
    testWatchdog();
    console.log("Batch 4 M1 tests passed");
} finally {
    fs.rmSync(tmp, {recursive: true, force: true});
}
