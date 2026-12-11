import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createHash} from "node:crypto";
import {execFileSync, spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";
import {pullOciImageToRootfs, selectPlatformManifest} from "../runtime/oci-pull.mjs";
import {createServiceSupervisor} from "../runtime/distro-ops.mjs";
import {acquireStartupLock} from "../runtime/guest-mux.mjs";

const runtime = fileURLToPath(new URL("../runtime/", import.meta.url));
const tmp = await fs.mkdtemp(path.join(os.tmpdir(), "audit-m1-"));
const digest = bytes => "sha256:" + createHash("sha256").update(bytes).digest("hex");
const script = name => fs.readFile(path.join(runtime, name), "utf8");
function section(source, begin, end) {
  const i = source.indexOf(begin), j = source.indexOf(end, i);
  assert.ok(i >= 0 && j > i, begin);
  return source.slice(i, j);
}

async function testOci() {
  const target = path.join(tmp, "image");
  const blobs = path.join(tmp, "blobs");
  async function layer(dir, name) {
    const root = path.join(tmp, dir);
    await fs.mkdir(path.join(root, "files"), {recursive: true});
    await fs.writeFile(path.join(root, "files", name), name);
    return execFileSync("tar", ["-cf", "-", "-C", root, "."]);
  }
  const lower = await layer("lower", "old");
  const upper = await layer("upper", ".wh..wh..opq");
  const store = new Map([lower, upper].map(bytes => [digest(bytes), bytes]));
  const layers = [lower, upper].map(bytes => ({digest: digest(bytes), size: bytes.length}));
  const manifest = Buffer.from(JSON.stringify({layers}, null, 2) + "\n");
  const orig = globalThis.fetch;
  async function pull(reference, response = manifest) {
    globalThis.fetch = async url => new Response(url.includes("/manifests/") ? response : store.get(url.split("/").pop()));
    return pullOciImageToRootfs({imageRef: "ubuntu" + reference, destDir: target, tempDir: blobs});
  }
  try {
    await assert.rejects(pull("@" + digest(manifest), Buffer.from(manifest.toString().trim())), /manifest digest/);
    for (const bad of [{size: upper.length + 1}, {digest: digest("different")}]) {
      store.set(digest("different"), upper);
      await assert.rejects(pull(":latest", JSON.stringify({layers: [layers[0], {...layers[1], ...bad}]})), /layer.*(digest|size)/);
      assert.deepEqual(await fs.readdir(target), []);
      assert.deepEqual(await fs.readdir(blobs), []);
    }
    await pull("@" + digest(manifest));
    assert.deepEqual(await fs.readdir(path.join(target, "files")), []);
  } finally { globalThis.fetch = orig; }
  const manifests = [{platform: {os: "linux", architecture: "arm", variant: "v7"}}];
  assert.equal(selectPlatformManifest({manifests}, "arm/v7"), manifests[0]);
  for (const arch of ["amd64", "arm/v6"]) assert.throws(() => selectPlatformManifest({manifests}, arch), /linux\/arm\/v7/);
}

async function testLocksAndLogs() {
  const lock = path.join(tmp, "channel.start.lock");
  const release = await acquireStartupLock(lock);
  // Advance the wall clock beyond both historical stale-lock thresholds.
  const now = Date.now;
  try {
    Date.now = () => now() + 60_000;
    assert.equal(await acquireStartupLock(lock, 0), null);
  } finally { Date.now = now; release(); }
  const next = await acquireStartupLock(lock);
  release();
  assert.equal(await acquireStartupLock(lock, 0), null);
  next();

  const logs = path.join(tmp, "logs");
  await fs.mkdir(logs);
  const sup = createServiceSupervisor(logs);
  for (const id of ["../outside", "a/b", "x;y", "a".repeat(65)]) {
    await assert.rejects(sup.readServiceLog(id), /ID/);
    await assert.rejects(sup.startService({id, command: "true"}), /ID/);
  }
  await fs.writeFile(path.join(logs, "ok_1.log"), "content");
  assert.equal(await sup.readServiceLog("ok_1"), "content");
  await fs.symlink("ok_1.log", path.join(logs, "linked.log"));
  await assert.rejects(sup.readServiceLog("linked"), {code: "ELOOP"});
  await assert.rejects(sup.startService({id: "linked", command: "true"}), {code: "ELOOP"});
}

function shell(source, args = [], success = true) {
  const proc = spawnSync("bash", ["-eu", "-c", source, "self-update-watchdog.sh", ...args], {cwd: tmp, encoding: "utf8", timeout: 8000});
  if (proc.error) throw proc.error;
  if (success) assert.equal(proc.status, 0, proc.stderr);
  else assert.ok(proc.status > 0, proc.stdout);
  return proc.stdout.trim();
}

async function testAbiAndMounts() {
  const build = section(await script("self-build-apk.sh"), "host_abi() {", "cmd_build() {");
  const abis = ["x86", "armeabi-v7a", "arm64-v8a", "x86_64"];
  await fs.writeFile(path.join(tmp, "output-metadata.json"), JSON.stringify({elements: abis.map(value => ({
    outputFile: value + ".apk", filters: [{filterType: "ABI", value}]
  }))}));
  for (const [i, machine] of ["i686", "armv7l", "aarch64", "x86_64"].entries()) {
    assert.equal(shell(build + 'select_apk "$PWD" "$(host_abi "$1")"', [machine]), path.join(tmp, abis[i] + ".apk"));
  }
  shell(build + 'select_apk "$PWD" missing', [], false);
  const root = section(await script("run-linux.sh"), "mount_options() (", "write_musl_aware_wrapper()");
  assert.match(shell(root + 'mount_options /proc'), /(?:^|,)(ro|rw)(,|$)/);
  for (const [existing, remount, actual, ok] of [["", "false", "rw", false], ["rw", "true", "rw", false], ["rw", "true", "ro", true]]) {
    const fragment = root + `
root=$PWD
mkdir -p dst
rm -f remounted undo
mount_options() { if [ -f remounted ]; then echo "$actual"; else echo "$existing"; fi; }
mount() { if [ "$2" = bind ]; then return 0; fi; touch remounted; "$remount"; }
umount() { touch undo; }
existing=$1 remount=$2 actual=$3
bind_custom_mount "$root/dst" /dst ro
`;
    shell(fragment, [existing, remount, actual], ok);
    assert.equal(await fs.stat(path.join(tmp, "undo")).then(() => true, () => false), !existing && !ok);
  }
  const proot = section(await script("run-proot.sh"), 'if test -n "${GALIAIS_EXTRA_MOUNTS_FILE:-}"', 'proot_kernel=');
  const list = path.join(tmp, "mounts");
  await fs.writeFile(list, tmp + "|/example|ro\n");
  shell('GALIAIS_EXTRA_MOUNTS_FILE=$1\n' + proot, [list], false);
  await fs.writeFile(list, tmp + "|/example|rw\n");
  assert.equal(shell('GALIAIS_EXTRA_MOUNTS_FILE=$1\n' + proot + 'echo "$2"', [list]), tmp + ":/example");
}

async function testWatchdog() {
  const src = await script("self-update-watchdog.sh");
  const locks = section(src, "process_start() (", "now_sec() {");
  const worker = path.join(tmp, "self-update-watchdog.sh");
  await fs.writeFile(worker, locks + `
WORK_DIR=$1
LOCK_DIR=$WORK_DIR/update.lock
worker_lock
while [ ! -f "$WORK_DIR/allow-exit" ]; do sleep 0.05; done
release_update_lock
`);
  const backups = section(src, "backup_current_apk() {", "pm_install_stream() {");
  const copy = section(src, "copy_regular() {", "process_start() (");
  shell(locks + `
WORK_DIR=$PWD/lock-test
LOCK_DIR=$WORK_DIR/update.lock
mkdir "$WORK_DIR"
trusted_directory() { test -d "$1"; }
trusted_file_or_absent() { test ! -L "$1"; }
acquire_update_lock
read -r b p s t < "$LOCK_DIR/owner"
owner_is_live "$b" "$p" "$s"
if owner_is_live old-boot "$p" "$s" || owner_is_live "$b" "$p" 1; then exit 1; fi
test "$t" = "$LOCK_TX"
(LOCK_TX=other; release_update_lock)
test -s "$LOCK_DIR/owner"
release_update_lock
test ! -f "$LOCK_DIR/owner"
acquire_update_lock
SOLBRAID_HANDOFF="$LOCK_TX" bash "$1" "$WORK_DIR" &
worker=$!
await_worker "$worker"
read -r b p s t < "$LOCK_DIR/owner"
test "$t" = "$LOCK_TX" && test "$p" = "$worker"
owner_is_live "$b" "$p" "$s"
if (acquire_update_lock); then exit 1; fi
touch "$WORK_DIR/allow-exit"
wait "$worker"
test ! -f "$LOCK_DIR/owner"
`, [worker]);
  shell(copy + backups + `
WORK_DIR=$PWD/updates
TX_DIR=$WORK_DIR/transaction
BACKUP_STAGE=$TX_DIR/backup
BACKUP_APK=$WORK_DIR/last-known-good.apk
GENERATION=$WORK_DIR/backup-new
PKG=mock
mkdir -p "$TX_DIR" "$WORK_DIR/backup-old" installed
echo backup-old > "$WORK_DIR/current"
echo base > installed/base.apk
echo split > installed/split.en.apk
regular_or_absent() { test ! -L "$1"; }
trusted_directory() { test -d "$1"; }
trusted_file_or_absent() { test ! -L "$1"; }
pm() {
    case "$1" in
        path) printf 'package:%s\\n' "$PWD/installed/base.apk" "$PWD/installed/split.en.apk" ;;
        install-create) echo 'Success [42]' ;;
        install-write) test "$4" = 42; cmp - "$WORK_DIR/../installed/$5"; echo "$5" >> "$WORK_DIR/written" ;;
        install-commit) test "$2" = 42; touch "$WORK_DIR/committed" ;;
        *) return 1 ;;
    esac
}
backup_current_apk
test "$(cat "$WORK_DIR/current")" = backup-old
publish_backup
test "$(cat "$WORK_DIR/current")" = backup-new
restore_backup "$(current_backup)"
test "$(wc -l < "$WORK_DIR/written")" = 2
test -f "$WORK_DIR/committed"
rm "$WORK_DIR/committed"
echo corrupt >> "$GENERATION/split.en.apk"
if restore_backup "$(current_backup)"; then exit 1; fi
test ! -f "$WORK_DIR/committed"
`);
}

try {
  await testOci();
  await testLocksAndLogs();
  await testAbiAndMounts();
  await testWatchdog();
  console.log("AUDIT_BATCH3_M1_PASSED");
} finally {
  await fs.rm(tmp, {recursive: true, force: true});
}
