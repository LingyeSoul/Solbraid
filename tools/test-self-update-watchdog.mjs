import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {createHash} from "node:crypto";
import {spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";

const repoRoot = fileURLToPath(new URL("../", import.meta.url));
const watchdogPath = path.join(repoRoot, "runtime/self-update-watchdog.sh");
const buildScriptPath = path.join(repoRoot, "runtime/self-build-apk.sh");
const wdSrc = fs.readFileSync(watchdogPath, "utf8");
const buildSrc = fs.readFileSync(buildScriptPath, "utf8");
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-watchdog-test-"));

function section(source, begin, end) {
  const i = source.indexOf(begin);
  const j = end ? source.indexOf(end, i) : source.length;
  assert.ok(i >= 0 && j > i, `section not found: ${begin} .. ${end}`);
  return source.slice(i, j);
}

function runShell(script, args = [], expectSuccess = true) {
  const res = spawnSync("bash", ["-eu", "-c", script, "watchdog-test", ...args], {
    cwd: tmp,
    encoding: "utf8",
    timeout: 15000,
  });
  if (res.error) throw res.error;
  if (expectSuccess) {
    assert.equal(res.status, 0, `expected exit 0, got ${res.status}\nstdout:\n${res.stdout}\nstderr:\n${res.stderr}`);
  } else {
    assert.notEqual(res.status, 0, `expected non-zero exit\nstdout:\n${res.stdout}`);
  }
  return res;
}

function testSyntaxAndStaticContracts() {
  for (const [shellBin, file] of [["sh", watchdogPath], ["bash", buildScriptPath]]) {
    const r = spawnSync(shellBin, ["-n", file], {encoding: "utf8"});
    assert.equal(r.status, 0, `${shellBin} -n ${file} failed: ${r.stderr}`);
  }
  // Ensure no direct Binder command writes to $LOG_FILE or reads directly from $WORK_DIR file
  assert.doesNotMatch(wdSrc, /pm path "\$PKG" > /);
  assert.doesNotMatch(wdSrc, /pm install[^|\n]*< "\$/);
  assert.doesNotMatch(wdSrc, /am start[^\n]*>>"\$LOG_FILE"/);
  assert.doesNotMatch(wdSrc, /cmd package compile[^\n]*>>"\$LOG_FILE"/);
  assert.match(buildSrc, /WATCHDOG_WORK_DIR="\/data\/adb\/solbraid-self-update"/);
}

function testBinderFdIsolationAtRuntime() {
  const copyFn = section(wdSrc, "copy_regular() {", "process_start() (");
  const backupFns = section(wdSrc, "backup_current_apk() {", "pm_install_stream() {");
  const installFns = section(wdSrc, "pm_install_stream() {", "heartbeat_instance() {");
  const verifyFns = section(wdSrc, "heartbeat_instance() {", "cleanup_staged_src()");

  // Verify at runtime that pm & am NEVER see any FD pointing inside WORK_DIR and FD 9 is closed!
  runShell(`
    ${copyFn}
    ${backupFns}
    ${installFns}
    ${verifyFns}
    WORK_DIR="$PWD/wd-fd"
    TX_DIR="$WORK_DIR/tx-1"
    BACKUP_STAGE="$TX_DIR/backup"
    GENERATION="$WORK_DIR/backup-1"
    BACKUP_APK="$WORK_DIR/last-known-good.apk"
    LOG_FILE="$WORK_DIR/watchdog.log"
    HEARTBEAT_FILE="$PWD/hb-fd.json"
    PKG=com.galiais.agent
    ACTIVITY=com.galiais.agent/.MainActivity
    TX_ID=tx-fd-1
    TARGET_VERSION=14
    TIMEOUT_SEC=5
    mkdir -p "$TX_DIR" "$PWD/installed"
    printf 'PK\\003\\004base-apk-payload' > "$PWD/installed/base.apk"
    printf 'PK\\003\\004cand-apk-payload' > "$TX_DIR/cand.apk"
    printf 'dm-payload' > "$TX_DIR/cand.dm"
    touch "$LOG_FILE"
    regular_or_absent() { [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; }; }
    trusted_directory() { [ -d "$1" ] && [ ! -L "$1" ]; }
    trusted_file_or_absent() { regular_or_absent "$1"; }
    log_line() { printf '%s\\n' "$1" >> "$LOG_FILE"; }
    pidof() { echo $$; }
    expected_start=$(cut -d ' ' -f22 /proc/$$/stat)

    assert_no_workdir_fds() {
      for fd in 0 1 2; do
        target=$(readlink "/proc/self/fd/$fd" 2>/dev/null || true)
        case "$target" in
          "$WORK_DIR"*)
            echo "LEAKED WORK_DIR FD $fd -> $target" >&2
            return 99
            ;;
        esac
      done
      if [ -e /proc/self/fd/9 ]; then
        echo "LEAKED LOCK FD 9 -> $(readlink /proc/self/fd/9 2>/dev/null || true)" >&2
        return 98
      fi
    }

    pm() {
      assert_no_workdir_fds || return $?
      case "$1" in
        path) printf 'package:%s\\r\\n\\n' "$PWD/installed/base.apk" ;;
        install-create) echo "Success: created install session [77]" ;;
        install-write) cat >/dev/null; echo "Success: streamed" ;;
        install-commit) echo "Success" ;;
        install) cat >/dev/null; echo "Success" ;;
        *) return 1 ;;
      esac
    }
    am() {
      assert_no_workdir_fds || return $?
      printf '{"txId":"%s","ok":1,"versionCode":14,"pid":%s,"processStartTime":%s}\\n' "$TX_ID" "$$" "$expected_start" > "$HEARTBEAT_FILE"
      echo "Starting: Intent { cmp=com.galiais.agent/.MainActivity }"
    }
    sleep() { :; }

    # Hold lock FD 9 AND redirect worker stdout/stderr to $LOG_FILE (just like real detached worker!)
    exec 9<"$WORK_DIR"
    exec 3>&1 4>&2
    exec >>"$LOG_FILE" 2>&1
    backup_current_apk
    publish_backup
    out=$(pm_install_with_optional_dm "$TX_DIR/cand.apk" "$TX_DIR/cand.dm" -r -t)
    case "$out" in *"dmSubmitted=true"*) ;; *) echo "missing dmSubmitted" >&4; exit 1 ;; esac
    restore_backup "$(current_backup)"
    launch_and_verify
    exec 1>&3 2>&4 3>&- 4>&- 9<&-
    test -f "$GENERATION/meta.env"
    grep -q "^BACKUP_FILE_COUNT=1$" "$GENERATION/meta.env"
  `);
}

function testPmExitZeroFailureRejected() {
  const installFns = section(wdSrc, "pm_install_stream() {", "heartbeat_instance() {");
  runShell(`
    ${installFns}
    regular_or_absent() { [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; }; }
    log_line() { :; }
    printf 'PK\\003\\004payload' > "$PWD/f.apk"
    printf 'dmdata' > "$PWD/f.dm"
    # Simulate Android pm quirk: prints Failure [...] but returns exit code 0!
    pm() {
      case "$1" in
        install-create) echo "Success [9]" ;;
        install-write) cat >/dev/null; echo "Success" ;;
        install-commit) echo "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"; return 0 ;;
        install) cat >/dev/null; echo "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"; return 0 ;;
        install-abandon) return 0 ;;
      esac
    }
    if pm_install_stream "$PWD/f.apk" -r -t >/dev/null; then
      echo "pm_install_stream accepted exit-0 Failure!" >&2
      exit 1
    fi
    if pm_install_with_optional_dm "$PWD/f.apk" "$PWD/f.dm" -r -t >/dev/null; then
      echo "pm_install_with_optional_dm accepted exit-0 Failure!" >&2
      exit 1
    fi
  `);
}

function testBackupFallbackAndStalePublish() {
  const copyFn = section(wdSrc, "copy_regular() {", "process_start() (");
  const backupFns = section(wdSrc, "backup_current_apk() {", "pm_install_stream() {");
  runShell(`
    ${copyFn}
    ${backupFns}
    WORK_DIR="$PWD/wd-fb"
    TX_DIR="$WORK_DIR/tx-fb"
    BACKUP_STAGE="$TX_DIR/backup"
    GENERATION="$WORK_DIR/backup-new"
    BACKUP_APK="$WORK_DIR/last-known-good.apk"
    PKG=com.galiais.agent
    mkdir -p "$TX_DIR" "$PWD/appdir"
    printf 'PK\\003\\004old-base' > "$PWD/appdir/base.apk"
    # Pre-seed a broken current pointer + legacy last-known-good.apk
    echo "backup-ghost" > "$WORK_DIR/current"
    printf 'legacy' > "$WORK_DIR/last-known-good.apk"
    regular_or_absent() { [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; }; }
    trusted_directory() { [ -d "$1" ] && [ ! -L "$1" ]; }
    trusted_file_or_absent() { regular_or_absent "$1"; }
    # pm path returns empty -> cmd package path supplies valid path
    pm() { return 1; }
    cmd() {
      if [ "$1" = "package" ] && [ "$2" = "path" ]; then
        printf 'package:%s\\n' "$PWD/appdir/base.apk"
        return 0
      fi
      return 1
    }
    SOLBRAID_CURRENT_VERSION=14
    backup_current_apk
    publish_backup
    test "$(cat "$WORK_DIR/current")" = "backup-new"
    test ! -e "$WORK_DIR/last-known-good.apk"
    grep -q "^BACKUP_VERSION_CODE=14$" "$GENERATION/meta.env"
  `);
}

function testCandidateVerificationDiskSpaceAndCleanup() {
  const helpers = section(wdSrc, "free_disk_mb() {", "do_rollback() {");
  const candPath = path.join(tmp, "valid-cand.apk");
  const content = Buffer.concat([Buffer.from("PK\x03\x04"), Buffer.alloc(2048, 0x41)]);
  fs.writeFileSync(candPath, content);
  const sha = createHash("sha256").update(content).digest("hex");

  runShell(`
    ${helpers}
    WORK_DIR="$PWD/wd-clean"
    TX_DIR="$WORK_DIR/tx-active"
    GENERATION="$WORK_DIR/backup-active"
    LOCK_DIR="$WORK_DIR/update.lock"
    LOCK_TX="active"
    LOG_FILE="$WORK_DIR/watchdog.log"
    mkdir -p "$TX_DIR" "$WORK_DIR/tx-orphan" "$WORK_DIR/backup-keep" "$WORK_DIR/backup-orphan" "$LOCK_DIR"
    echo "backup-keep" > "$WORK_DIR/current"
    touch "$WORK_DIR/.ready-dead" "$WORK_DIR/.status.dead" "$LOCK_DIR/.owner.dead" "$WORK_DIR/.ready-active"
    # Create >512KB log file to trigger log rotation
    head -c 600000 /dev/zero | tr '\\000' 'A' > "$LOG_FILE"
    cleanup_stale_artifacts
    test -d "$TX_DIR"
    test ! -e "$WORK_DIR/tx-orphan"
    test -d "$WORK_DIR/backup-keep"
    test ! -e "$WORK_DIR/backup-orphan"
    test ! -e "$WORK_DIR/.ready-dead"
    test -f "$WORK_DIR/.ready-active"
    test "$(stat -c %s "$LOG_FILE")" -le 300000

    # Candidate APK checks
    SOLBRAID_CANDIDATE_SHA256="${sha.toUpperCase()}"
    verify_candidate_apk "${candPath}"
    SOLBRAID_CANDIDATE_SHA256="0000000000000000000000000000000000000000000000000000000000000000"
    if verify_candidate_apk "${candPath}"; then exit 1; fi
    case "$LAST_ERR" in *"SHA-256"*) ;; *) exit 1 ;; esac
    unset SOLBRAID_CANDIDATE_SHA256
    printf 'NOTZIP' > "$PWD/bad.apk"
    head -c 2048 /dev/zero | tr '\\000' 'B' >> "$PWD/bad.apk"
    if verify_candidate_apk "$PWD/bad.apk"; then exit 1; fi

    # Low disk space preflight
    df() {
      printf 'Filesystem 1K-blocks Used Available Use%% Mounted on\\n'
      printf '/dev/block/dm-0 100000 90000 10240 90%% /data\\n'
    }
    if check_free_space_for_update "${candPath}"; then exit 1; fi
    case "$LAST_ERR" in *"存储空间不足"*) ;; *) exit 1 ;; esac
  `);
}

function testLaunchRetryAndJsonEscaping() {
  const statusFn = section(wdSrc, "now_sec() {", "LAST_ERR=");
  const verifyFns = section(wdSrc, "heartbeat_instance() {", "cleanup_staged_src()");
  const logHelper = section(wdSrc, "read_log_tail_escaped() {", "relaunch_app_safe()");

  const res = runShell(`
    ${statusFn}
    ${verifyFns}
    ${logHelper}
    WORK_DIR="$PWD/wd-json"
    STATUS_FILE="$WORK_DIR/status.json"
    LOG_FILE="$WORK_DIR/watchdog.log"
    HEARTBEAT_FILE="$WORK_DIR/hb.json"
    PKG=mock
    ACTIVITY=mock/.Main
    TX_ID=tx-retry-1
    TARGET_VERSION=14
    TIMEOUT_SEC=5
    dmSubmitted=false
    mkdir -p "$WORK_DIR"
    regular_or_absent() { [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; }; }
    pidof() { echo $$; }
    expected_start=$(cut -d ' ' -f22 /proc/$$/stat)
    sleep() { :; }
    printf '0' > "$WORK_DIR/am_calls"
    am() {
      n=$(cat "$WORK_DIR/am_calls")
      n=$((n + 1))
      printf '%s' "$n" > "$WORK_DIR/am_calls"
      if [ "$n" -eq 1 ]; then
        echo "Error type 3: Activity class does not exist."
        return 1
      fi
      printf '{"txId":"%s","ok":1,"versionCode":14,"pid":%s,"processStartTime":%s}\\n' "$TX_ID" "$$" "$expected_start" > "$HEARTBEAT_FILE"
      echo "Starting: ok"
    }
    launch_and_verify
    test "$(cat "$WORK_DIR/am_calls")" -eq 2

    # Stress JSON escaping with quotes, backslashes, tabs, CR, LF, and UTF-8
    printf 'line1 "quoted" \\\\path\\tcol\\r\\n第二行测试\\n' > "$LOG_FILE"
    write_status "backup_failed" "false" "false" "$(printf '错误 "明细" \\\\dir\\tA\\r\\nB')"
    tail_esc=$(read_log_tail_escaped)
    printf '{"status":%s,"logTail":"%s"}\\n' "$(cat "$STATUS_FILE")" "$tail_esc"
  `);
  const parsed = JSON.parse(res.stdout.trim());
  assert.equal(parsed.status.phase, "backup_failed");
  assert.match(parsed.status.detail, /错误 "明细"/);
  assert.match(parsed.logTail, /line1 "quoted"/);
  assert.match(parsed.logTail, /第二行测试/);
}

try {
  testSyntaxAndStaticContracts();
  testBinderFdIsolationAtRuntime();
  testPmExitZeroFailureRejected();
  testBackupFallbackAndStalePublish();
  testCandidateVerificationDiskSpaceAndCleanup();
  testLaunchRetryAndJsonEscaping();
  console.log("SELF_UPDATE_WATCHDOG_HARDENING_TESTS_PASSED");
} finally {
  fs.rmSync(tmp, {recursive: true, force: true});
}
