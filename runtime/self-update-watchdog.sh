#!/system/bin/sh
# Solbraid 独立 Root 启动看门狗与原子自更新回滚脚本
# 脱离 com.galiais.agent 进程树运行：清理孤儿事务 → 空间/完整性预检 → 备份当前已安装的完整 APK 集合 →
# 通过匿名管道流式安装候选包（避免 /data/adb SELinux adb_data_file 跨 Binder 拒写）→ 启动 MainActivity →
# 检测首帧健康心跳（self-update-healthy.json）与存活稳定性；若崩溃或未就绪则自动回滚旧版 APK 并拉起。
set -eu

case ":${PATH:-}:" in
    *:/system/bin:*) ;;
    *) PATH="/system/bin:/system/xbin${PATH:+:$PATH}" ;;
esac
export PATH

PKG="com.galiais.agent"
ACTIVITY="com.galiais.agent/.MainActivity"
WORK_DIR="/data/adb/solbraid-self-update"
BACKUP_APK="$WORK_DIR/last-known-good.apk"
STATUS_FILE="$WORK_DIR/status.json"
LOG_FILE="$WORK_DIR/watchdog.log"
HEARTBEAT_FILE="${SOLBRAID_APP_FILES:-/data/user/0/$PKG/files}/self-update-healthy.json"
LOCK_DIR="$WORK_DIR/update.lock"
TIMEOUT_SEC="${SOLBRAID_WATCHDOG_TIMEOUT:-20}"
case "$TIMEOUT_SEC" in
    ''|*[!0-9]*) TIMEOUT_SEC=20 ;;
esac
[ "$TIMEOUT_SEC" -lt 10 ] && TIMEOUT_SEC=10
[ "$TIMEOUT_SEC" -gt 120 ] && TIMEOUT_SEC=120

umask 077

trusted_directory() {
    [ -d "$1" ] && [ ! -L "$1" ] && [ "$(stat -c %u "$1")" = 0 ] || return 1
    mode=$(stat -c %a "$1") || return 1
    case "$mode" in ''|*[!0-7]*|*[2367]?|*[2367]) return 1 ;; esac
}

regular_or_absent() {
    [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; }
}

trusted_file_or_absent() {
    regular_or_absent "$1" || return 1
    [ -e "$1" ] || return 0
    [ "$(stat -c %u "$1")" = 0 ] || return 1
    mode=$(stat -c %a "$1") || return 1
    case "$mode" in ''|*[!0-7]*|*[2367]?|*[2367]) return 1 ;; esac
}

[ "$(id -u)" = 0 ] && trusted_directory /data/adb || { echo 'ERROR: 需要 Root 权限且 /data/adb 必须可信' >&2; exit 1; }
if [ "${1:-}" = --status ] && [ ! -e "$WORK_DIR" ] && [ ! -L "$WORK_DIR" ]; then
    free_kb=$(df -k /data/adb 2>/dev/null | awk 'NF>=4{a=$(NF-2)} END{print a}' || true)
    case "$free_kb" in ''|*[!0-9]*) free_mb=0 ;; *) free_mb=$((free_kb / 1024)) ;; esac
    printf '{"status":{},"heartbeat":{},"hasBackup":false,"backupApk":"","backupGeneration":"","backupVersionCode":0,"backupSizeBytes":0,"backupCreatedTs":0,"active":false,"activePid":0,"activeTxId":"","diskFreeMb":%s,"logFile":"%s","logTail":""}\n' "$free_mb" "$LOG_FILE"
    exit 0
fi
if [ ! -e "$WORK_DIR" ] && [ ! -L "$WORK_DIR" ]; then
    mkdir -m 700 "$WORK_DIR" || trusted_directory "$WORK_DIR" || exit 1
fi
trusted_directory "$WORK_DIR" || { echo 'ERROR: 不可信的自更新目录' >&2; exit 1; }
export TMPDIR="$WORK_DIR"
for file in "$BACKUP_APK" "$STATUS_FILE" "$LOG_FILE"; do trusted_file_or_absent "$file" || exit 1; done
if [ -e "$LOCK_DIR" ] || [ -L "$LOCK_DIR" ]; then
    trusted_directory "$LOCK_DIR" && trusted_file_or_absent "$LOCK_DIR/pid" && trusted_file_or_absent "$LOCK_DIR/owner" || exit 1
fi

begin_transaction() {
    trap release_update_lock EXIT
    TX_ID=$LOCK_TX
    TX_DIR="$WORK_DIR/tx-$TX_ID"
    mkdir "$TX_DIR" || exit 1
    CANDIDATE_APK="$TX_DIR/candidate.apk"
    CANDIDATE_DM="$TX_DIR/candidate.dm"
    TARGET_VERSION=${SOLBRAID_TARGET_VERSION:-0}
    BACKUP_STAGE="$TX_DIR/backup"
    GENERATION="$WORK_DIR/backup-$LOCK_TX"
    case "$TARGET_VERSION" in ''|*[!0-9]*) exit 1 ;; esac
    trap 'rm -rf -- "$TX_DIR"; release_update_lock' EXIT
    cleanup_stale_artifacts || true
}

copy_regular() {
    [ -f "$1" ] && [ ! -L "$1" ] && regular_or_absent "$2" || return 1
    tmp=$(mktemp "${2}.XXXXXXXX") || return 1
    if cp "$1" "$tmp" && mv -f "$tmp" "$2"; then return 0; fi
    rm -f "$tmp"
    return 1
}

process_start() (
    stat_line=$(cat "/proc/$1/stat") || exit 1
    set -- ${stat_line##*) }
    case "$1" in Z|X|x) exit 1 ;; esac
    printf '%s' "${20:?}"
)

watchdog_command() {
    dd if="/proc/$1/cmdline" bs=65536 count=1 2>/dev/null |
        tr '\000' '\n' | grep -Eq '(^|/)self-update-watchdog\.sh$'
}

owner_is_live() {
    [ "$1" = "$BOOT_ID" ] && [ "$(process_start "$2" 2>/dev/null)" = "$3" ] && watchdog_command "$2"
}

record_owner() {
    owner_tmp=$(mktemp "$LOCK_DIR/.owner.XXXXXXXX") || return 1
    start=$(process_start "$$") || return 1
    printf '%s %s %s %s\n' "$BOOT_ID" "$$" "$start" "$LOCK_TX" > "$owner_tmp" &&
        mv -f "$owner_tmp" "$LOCK_DIR/owner"
}

acquire_update_lock() {
    exec 9<"$WORK_DIR"
    flock -nx 9 9<&9 || { echo '已有安装或回滚正在进行' >&2; return 1; }
    mkdir -p "$LOCK_DIR" || return 1
    trusted_directory "$LOCK_DIR" && trusted_file_or_absent "$LOCK_DIR/owner" || return 1
    if [ -s "$LOCK_DIR/owner" ]; then
        read -r boot pid start tx < "$LOCK_DIR/owner"
        if owner_is_live "$boot" "$pid" "$start"; then return 1; fi
    elif [ -f "$LOCK_DIR/pid" ]; then
        pid=$(cat "$LOCK_DIR/pid")
        case "$pid" in ''|*[!0-9]*) ;; *)
            if watchdog_command "$pid"; then return 1; fi ;;
        esac
        rm -f "$LOCK_DIR/pid"
    fi
    LOCK_TX=$(cat /proc/sys/kernel/random/uuid)
    record_owner
}

release_update_lock() {
    if [ -r "$LOCK_DIR/owner" ] && read -r boot pid start tx < "$LOCK_DIR/owner" && [ "$tx" = "$LOCK_TX" ] && [ "$pid" = "$$" ]; then
        rm -f "$LOCK_DIR/owner"
    fi
    exec 9<&- 2>/dev/null || true
}

worker_lock() {
    if [ -z "${SOLBRAID_HANDOFF:-}" ]; then acquire_update_lock; return; fi
    LOCK_TX=$SOLBRAID_HANDOFF
    # The worker inherits the parent's locked open file description.
    [ "$WORK_DIR" -ef /proc/self/fd/9 ] && flock -nx 9 9<&9 &&
        read -r boot pid start tx < "$LOCK_DIR/owner" && [ "$tx" = "$LOCK_TX" ] || return 1
    record_owner && touch "$WORK_DIR/.ready-$LOCK_TX"
}

await_worker() {
    _aw_ticks=0
    _aw_max=100
    while [ ! -f "$WORK_DIR/.ready-$LOCK_TX" ]; do
        if ! kill -0 "$1" 2>/dev/null; then
            echo "ERROR: 后台看门狗进程在握手前意外退出 (pid=$1)" >&2
            return 1
        fi
        _aw_ticks=$((_aw_ticks + 1))
        if [ "$_aw_ticks" -gt "$_aw_max" ]; then
            kill -TERM "$1" 2>/dev/null || true
            echo "ERROR: 等待后台看门狗握手超时 (pid=$1)" >&2
            return 1
        fi
        if ! sleep 0.1 2>/dev/null; then
            _aw_max=10
            sleep 1
        fi
    done
    rm -f "$WORK_DIR/.ready-$LOCK_TX"
    trap - EXIT
    exec 9<&- 2>/dev/null || true
}

BOOT_ID=$(cat /proc/sys/kernel/random/boot_id)

now_sec() {
    date +%s
}

now_ms() {
    s=$(now_sec)
    printf '%s000' "$s"
}

json_escape() {
    printf '%s' "$1" | tr '\r\n\t' '   ' | tr -d '\000-\037' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

write_status() {
    phase="$1"
    ok="$2"
    rolled_back="$3"
    detail="$4"
    ts=$(now_ms)
    escaped=$(printf '%s' "$detail" | tr '\r\n\t' '   ' | tr -d '\000-\037' | sed 's/\\/\\\\/g; s/"/\\"/g')
    regular_or_absent "$STATUS_FILE" || exit 1
    status_tmp=$(mktemp "$WORK_DIR/.status.XXXXXXXX") || exit 1
    cat > "$status_tmp" <<EOF
{"txId":"$TX_ID","targetVersionCode":$TARGET_VERSION,"phase":"$phase","ok":$ok,"rolledBack":$rolled_back,"dmSubmitted":$dmSubmitted,"detail":"$escaped","ts":$ts,"pid":$$}
EOF
    mv -f "$status_tmp" "$STATUS_FILE"
}

log_line() {
    printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$1"
}

LAST_ERR=""

backup_current_apk() {
    LAST_ERR=""
    mkdir "$BACKUP_STAGE" || { LAST_ERR="无法创建备份暂存目录"; return 1; }
    # 通过匿名管道捕获 pm/cmd 输出并关闭锁 fd 9，避免将 /data/adb (adb_data_file) FD
    # 跨 Binder 传入 system_server 触发 SELinux avc denied。
    paths_out=$({ pm path "$PKG" </dev/null 2>&1; } 9<&-) || paths_out=""
    case "$paths_out" in
        *package:/*) ;;
        *)
            paths_alt=$({ cmd package path "$PKG" </dev/null 2>&1; } 9<&-) || paths_alt=""
            case "$paths_alt" in
                *package:/*) paths_out="$paths_alt" ;;
                *)
                    if [ -z "$paths_out" ] && [ -n "$paths_alt" ]; then paths_out="$paths_alt"; fi
                    ;;
            esac
            ;;
    esac
    if [ -z "$paths_out" ] && [ -n "${SOLBRAID_CURRENT_APK:-}" ]; then
        case "$SOLBRAID_CURRENT_APK" in
            /data/app/*.apk|/system/*.apk|/product/*.apk|/vendor/*.apk)
                if [ -f "$SOLBRAID_CURRENT_APK" ] && [ ! -L "$SOLBRAID_CURRENT_APK" ]; then
                    paths_out="package:$SOLBRAID_CURRENT_APK"
                    if [ -n "${SOLBRAID_CURRENT_SPLIT_APKS:-}" ]; then
                        paths_out=$(printf '%s\n%s\n' "$paths_out" "$SOLBRAID_CURRENT_SPLIT_APKS")
                    fi
                fi
                ;;
        esac
    fi
    if [ -z "$paths_out" ]; then
        LAST_ERR="无法通过 pm path 获取已安装 APK 路径"
        return 1
    fi
    printf '%s\n' "$paths_out" | tr -d '\r' > "$TX_DIR/paths" || { LAST_ERR="写入 APK 路径清单失败"; return 1; }
    count=0
    total_bytes=0
    while IFS= read -r line; do
        [ -n "$line" ] || continue
        case "$line" in package:/*) ;; *) LAST_ERR="pm path 输出异常：$line"; return 1 ;; esac
        apk=${line#package:}
        name=${apk##*/}
        case "$name" in *[!A-Za-z0-9_.-]*|.*) LAST_ERR="非法 APK 文件名：$name"; return 1 ;; *.apk) ;; *) LAST_ERR="非法 APK 扩展名：$name"; return 1 ;; esac
        count=$((count + 1))
        # PackageManager lists sourceDir before splitSourceDirs, including system apps
        # whose base APK on disk is named after the application.
        [ "$count" != 1 ] || name=base.apk
        if [ -e "$BACKUP_STAGE/$name" ]; then
            LAST_ERR="备份文件名冲突：$name"
            return 1
        fi
        if ! copy_regular "$apk" "$BACKUP_STAGE/$name"; then
            LAST_ERR="复制已安装 APK 失败：$apk"
            return 1
        fi
        sz=$(stat -c %s "$BACKUP_STAGE/$name" 2>/dev/null || wc -c < "$BACKUP_STAGE/$name" 2>/dev/null || echo 0)
        case "$sz" in ''|*[!0-9]*) sz=0 ;; esac
        total_bytes=$((total_bytes + sz))
    done < "$TX_DIR/paths"
    if [ "$count" -lt 1 ] || [ ! -f "$BACKUP_STAGE/base.apk" ]; then
        LAST_ERR="未检测到有效的已安装 base.apk"
        return 1
    fi
    if ! (cd "$BACKUP_STAGE" && test -f base.apk && sha256sum ./*.apk > manifest.sha256); then
        LAST_ERR="计算旧版本备份 SHA-256 清单失败"
        return 1
    fi
    cur_ver="${SOLBRAID_CURRENT_VERSION:-0}"
    case "$cur_ver" in ''|*[!0-9]*) cur_ver=0 ;; esac
    if [ "$cur_ver" = "0" ] && command -v dumpsys >/dev/null 2>&1; then
        det_ver=$({ dumpsys package "$PKG" </dev/null 2>&1; } 9<&- | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | head -n 1 || true)
        case "$det_ver" in ''|*[!0-9]*) ;; *) cur_ver="$det_ver" ;; esac
    fi
    bak_ts=$(date +%s 2>/dev/null || echo 0)
    case "$bak_ts" in ''|*[!0-9]*) bak_ts=0 ;; *) bak_ts="${bak_ts}000" ;; esac
    printf 'BACKUP_VERSION_CODE=%s\nBACKUP_CREATED_TS=%s\nBACKUP_FILE_COUNT=%s\nBACKUP_TOTAL_BYTES=%s\n' \
        "$cur_ver" "$bak_ts" "$count" "$total_bytes" > "$BACKUP_STAGE/meta.env" 2>/dev/null || true
    return 0
}

publish_backup() {
    trusted_file_or_absent "$WORK_DIR/current" || return 1
    previous=$(current_backup 2>/dev/null || true)
    mv "$BACKUP_STAGE" "$GENERATION" &&
        printf '%s\n' "${GENERATION##*/}" > "$TX_DIR/current" &&
        mv -f "$TX_DIR/current" "$WORK_DIR/current" || return 1
    case "$previous" in "$WORK_DIR"/backup-*/base.apk)
        [ "${previous%/base.apk}" = "$GENERATION" ] || rm -rf -- "${previous%/base.apk}" || true
        ;;
    esac
    if [ -f "$WORK_DIR/last-known-good.apk" ] && [ ! -L "$WORK_DIR/last-known-good.apk" ]; then
        rm -f -- "$WORK_DIR/last-known-good.apk" || true
    fi
}

current_backup() {
    trusted_file_or_absent "$WORK_DIR/current" || return 1
    if [ -f "$WORK_DIR/current" ]; then
        read -r name < "$WORK_DIR/current" || return 1
        case "$name" in *[!a-z0-9-]*|backup-) return 1 ;; backup-*) ;; *) return 1 ;; esac
        trusted_directory "$WORK_DIR/$name" || return 1
        printf '%s' "$WORK_DIR/$name/base.apk"
    else
        printf '%s' "$BACKUP_APK"
    fi
}

restore_backup() (
    dir=$(dirname "$1")
    if [ "$dir" = "$WORK_DIR" ]; then pm_install_stream "$1" -r -d -t; exit; fi
    cd "$dir" && sha256sum -c manifest.sha256 || exit 1
    out=$({ pm install-create -r -d -t </dev/null 2>&1; } 9<&-) || { printf '%s\n' "$out"; exit 1; }
    sid=$(printf '%s' "$out" | sed -n 's/.*\[\([0-9][0-9]*\)\].*/\1/p' | head -n 1)
    [ -n "$sid" ] || { printf '%s\n' "$out"; exit 1; }
    trap '({ pm install-abandon "$sid" </dev/null >/dev/null 2>&1; } 9<&-) || true' EXIT
    file_count=0
    while read -r digest file; do
        [ -n "${file:-}" ] || continue
        file=${file#\*}
        file=${file#./}
        [ -f "$file" ] && [ ! -L "$file" ] || exit 1
        file_count=$((file_count + 1))
        sz=$(stat -c %s "$file" 2>/dev/null || wc -c < "$file")
        w_out=$({ cat "$file" | pm install-write -S "$sz" "$sid" "$file" - 2>&1; } 9<&-) || { printf '%s\n' "$w_out"; exit 1; }
        case "$w_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*Exception*|*Error:*) printf '%s\n' "$w_out"; exit 1 ;; esac
    done < manifest.sha256
    [ "$file_count" -ge 1 ] || exit 1
    c_out=$({ pm install-commit "$sid" </dev/null 2>&1; } 9<&-) || {
        printf '%s\n' "$c_out"
        if [ "$file_count" -eq 1 ] && [ -f "$dir/base.apk" ]; then
            ({ pm install-abandon "$sid" </dev/null >/dev/null 2>&1; } 9<&-) || true
            trap - EXIT
            sz=$(stat -c %s "$dir/base.apk" 2>/dev/null || wc -c < "$dir/base.apk")
            fb_out=$({ cat "$dir/base.apk" | pm install -r -d -t -S "$sz" 2>&1; } 9<&-) || { printf '%s\n' "$fb_out"; exit 1; }
            printf '%s\n' "$fb_out"
            case "$fb_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*Exception*|*Error:*) exit 1 ;; esac
            exit 0
        fi
        exit 1
    }
    printf '%s\n' "$c_out"
    case "$c_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*Exception*|*Error:*) exit 1 ;; esac
    trap - EXIT
)

pm_install_stream() {
    apk_file="$1"
    shift
    [ ! -L "$apk_file" ] && [ -f "$apk_file" ] || return 1
    apk_size=$(stat -c %s "$apk_file" 2>/dev/null || wc -c < "$apk_file")
    [ -n "$apk_size" ] && [ "$apk_size" -gt 0 ] || return 1
    # 通过匿名管道流式喂给 pm install，防止将 /data/adb (adb_data_file) FD 传给 system_server。
    stream_out=$({ cat "$apk_file" | pm install "$@" -S "$apk_size" 2>&1; } 9<&-) || {
        printf '%s\n' "$stream_out"
        return 1
    }
    printf '%s\n' "$stream_out"
    case "$stream_out" in
        *Failure*|*FAILURE*|*INSTALL_FAILED*|*INSTALL_PARSE_FAILED*|*Exception*|*Error:*)
            return 1
            ;;
    esac
    return 0
}

dmSubmitted=false

pm_install_with_optional_dm() {
    apk_file="$1"
    dm_file="$2"
    shift 2
    [ -f "$apk_file" ] && [ ! -L "$apk_file" ] && regular_or_absent "$dm_file" || return 1
    if [ -n "$dm_file" ] && [ -s "$dm_file" ]; then
        apk_size=$(stat -c %s "$apk_file" 2>/dev/null || wc -c < "$apk_file")
        dm_size=$(stat -c %s "$dm_file" 2>/dev/null || wc -c < "$dm_file")
        create_out=$({ pm install-create "$@" </dev/null 2>&1; } 9<&- || true)
        sid=$(printf '%s' "$create_out" | sed -n 's/.*\[\([0-9][0-9]*\)\].*/\1/p' | head -n 1)
        if [ -n "$sid" ]; then
            write_ok=1
            apk_w_out=$({ cat "$apk_file" | pm install-write -S "$apk_size" "$sid" base.apk - 2>&1; } 9<&-) || write_ok=0
            case "$apk_w_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*Exception*|*Error:*) write_ok=0 ;; esac
            dm_w_out=""
            if [ "$write_ok" -eq 1 ]; then
                dm_w_out=$({ cat "$dm_file" | pm install-write -S "$dm_size" "$sid" base.dm - 2>&1; } 9<&-) || write_ok=0
                case "$dm_w_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*Exception*|*Error:*) write_ok=0 ;; esac
            fi
            if [ "$write_ok" -eq 1 ]; then
                commit_ok=1
                commit_out=$({ pm install-commit "$sid" </dev/null 2>&1; } 9<&-) || commit_ok=0
                case "$commit_out" in *Failure*|*FAILURE*|*INSTALL_FAILED*|*INSTALL_PARSE_FAILED*|*Exception*|*Error:*) commit_ok=0 ;; esac
                if [ "$commit_ok" -eq 1 ]; then
                    printf '%s (dmSubmitted=true)\n' "$commit_out"
                    return 0
                fi
                log_line "pm install-commit with base.dm failed ($commit_out), falling back to single-APK stream"
            else
                log_line "pm install-write with base.dm failed (${apk_w_out:-$dm_w_out}), falling back to single-APK stream"
            fi
            ({ pm install-abandon "$sid" </dev/null >/dev/null 2>&1; } 9<&-) || true
        else
            log_line "pm install-create did not return session id ($create_out), falling back to single-APK stream"
        fi
    fi
    pm_install_stream "$apk_file" "$@"
}

heartbeat_instance() {
    [ ! -L "$HEARTBEAT_FILE" ] && [ -f "$HEARTBEAT_FILE" ] || return 1
    hb=$(head -c 4096 "$HEARTBEAT_FILE") || return 1
    case "$hb" in *"\"txId\":\"$TX_ID\""*) ;; *) return 1 ;; esac
    for pair in "\"ok\":1" "\"versionCode\":$TARGET_VERSION"; do
        case "$hb" in *"$pair,"*|*"$pair}"*) ;; *) return 1 ;; esac
    done
    pid=$(printf '%s' "$hb" | sed -n 's/.*"pid":\([0-9][0-9]*\)[,}].*/\1/p')
    start=$(printf '%s' "$hb" | sed -n 's/.*"processStartTime":\([0-9][0-9]*\)[,}].*/\1/p')
    [ -n "$pid" ] && [ -n "$start" ] || return 1
    live_pids=$(pidof "$PKG" 2>/dev/null || true)
    if [ -n "$live_pids" ]; then
        case " $live_pids " in *" $pid "*) ;; *) return 1 ;; esac
    else
        # 仅当 pidof 不可用或返回空时回退校验 /proc/$pid/cmdline
        cmd_name=$(tr '\000' '\n' < "/proc/$pid/cmdline" 2>/dev/null | head -n 1 || true)
        [ "$cmd_name" = "$PKG" ] || return 1
    fi
    stat_line=$(cat "/proc/$pid/stat" 2>/dev/null) || return 1
    set -- ${stat_line##*) }
    case "$1" in Z|X|x) return 1 ;; esac
    [ "${20:-}" = "$start" ] || return 1
    printf '%s:%s' "$pid" "$start"
}

launch_and_verify() {
    VERIFY_FAIL_REASON=""
    rm -f "$HEARTBEAT_FILE" || { VERIFY_FAIL_REASON="无法清理旧心跳文件"; return 1; }
    am_attempt=0
    am_launched=0
    am_out=""
    while [ "$am_attempt" -lt 3 ]; do
        am_attempt=$((am_attempt + 1))
        am_ok=1
        am_out=$({ am start -S -n "$ACTIVITY" --es solbraidUpdateTx "$TX_ID" </dev/null 2>&1; } 9<&-) || am_ok=0
        case "$am_out" in *Error*|*Exception*|*SecurityException*|*Failure*) am_ok=0 ;; esac
        if [ -n "$am_out" ] && [ -n "${LOG_FILE:-}" ]; then
            printf '%s\n' "$am_out" >>"$LOG_FILE" 2>/dev/null || true
        fi
        if [ "$am_ok" -eq 1 ]; then
            am_launched=1
            break
        fi
        [ "$am_attempt" -lt 3 ] && sleep 1
    done
    if [ "$am_launched" -ne 1 ]; then
        VERIFY_FAIL_REASON="am start 拉起失败：${am_out:-exit non-zero}"
        return 1
    fi
    elapsed=0
    saw_heartbeat=0
    while [ "$elapsed" -lt "$TIMEOUT_SEC" ]; do
        if [ -f "$HEARTBEAT_FILE" ]; then
            if instance=$(heartbeat_instance); then
                saw_heartbeat=1
                sleep 2
                if post_pid=$(heartbeat_instance) && [ "$instance" = "$post_pid" ]; then
                    return 0
                fi
                VERIFY_FAIL_REASON="收到首帧心跳后进程异常退出或重启（原实例 $instance）"
            fi
        fi
        sleep 1
        elapsed=$((elapsed + 1))
    done
    if [ -z "$VERIFY_FAIL_REASON" ]; then
        if [ "$saw_heartbeat" -eq 1 ]; then
            VERIFY_FAIL_REASON="首帧后进程稳定性检查未通过"
        else
            VERIFY_FAIL_REASON="超过 ${TIMEOUT_SEC}s 未检测到新版本首帧健康心跳"
        fi
    fi
    return 1
}

cleanup_staged_src() {
    case "${1:-}" in
        */cache/self-build-apks/*.apk)
            rm -f "$1" "${1%.apk}.dm" 2>/dev/null || true
            ;;
    esac
}

read_json_file_or_empty() {
    if [ ! -L "$1" ] && [ -f "$1" ]; then
        raw=$(head -c 16384 "$1" 2>/dev/null || true)
        case "$raw" in
            '{'*'}'*) printf '%s' "$raw"; return ;;
        esac
    fi
    printf '{}'
}

free_disk_mb() {
    _fkb=$(df -k "${1:-$WORK_DIR}" 2>/dev/null | awk 'NF>=4{a=$(NF-2)} END{print a}' || true)
    case "$_fkb" in
        ''|*[!0-9]*) printf '0' ;;
        *) printf '%s' "$((_fkb / 1024))" ;;
    esac
}

cleanup_stale_artifacts() {
    _cur_gen=""
    if [ -f "$WORK_DIR/current" ] && [ ! -L "$WORK_DIR/current" ]; then
        read -r _cur_gen < "$WORK_DIR/current" 2>/dev/null || _cur_gen=""
    fi
    for _d in "$WORK_DIR"/tx-*; do
        [ -e "$_d" ] || [ -L "$_d" ] || continue
        [ "$_d" = "${TX_DIR:-}" ] && continue
        rm -rf -- "$_d" 2>/dev/null || true
    done
    for _d in "$WORK_DIR"/backup-*; do
        [ -e "$_d" ] || [ -L "$_d" ] || continue
        [ -n "$_cur_gen" ] && [ "$_d" = "$WORK_DIR/$_cur_gen" ] && continue
        [ "$_d" = "${GENERATION:-}" ] && continue
        rm -rf -- "$_d" 2>/dev/null || true
    done
    for _f in "$WORK_DIR"/.ready-* "$WORK_DIR"/.status.* "$LOCK_DIR"/.owner.*; do
        [ -e "$_f" ] || [ -L "$_f" ] || continue
        [ "$_f" = "$WORK_DIR/.ready-${LOCK_TX:-}" ] && continue
        rm -f -- "$_f" 2>/dev/null || true
    done
    # 日志超 512KB 时原子截断保留尾部 256KB，防止 /data/adb 无限增长
    if [ -f "$LOG_FILE" ] && [ ! -L "$LOG_FILE" ]; then
        _log_sz=$(stat -c %s "$LOG_FILE" 2>/dev/null || wc -c < "$LOG_FILE" 2>/dev/null || echo 0)
        case "$_log_sz" in
            ''|*[!0-9]*) ;;
            *)
                if [ "$_log_sz" -gt 524288 ]; then
                    _log_tmp=$(mktemp "$WORK_DIR/.log.XXXXXXXX" 2>/dev/null || true)
                    if [ -n "$_log_tmp" ] && tail -c 262144 "$LOG_FILE" > "$_log_tmp" 2>/dev/null && mv -f "$_log_tmp" "$LOG_FILE" 2>/dev/null; then
                        :
                    else
                        rm -f -- "${_log_tmp:-}" 2>/dev/null || true
                    fi
                fi
                ;;
        esac
    fi
}

check_free_space_for_update() {
    _cand_path="$1"
    _cand_sz=$(stat -c %s "$_cand_path" 2>/dev/null || wc -c < "$_cand_path" 2>/dev/null || echo 0)
    case "$_cand_sz" in ''|*[!0-9]*) _cand_sz=0 ;; esac
    _avail_mb=$(free_disk_mb "$WORK_DIR")
    [ "$_avail_mb" -gt 0 ] || return 0
    # 备份旧包 + 暂存候选包 + 64MB 安全余量
    _req_mb=$(( (_cand_sz * 2) / 1048576 + 64 ))
    if [ "$_avail_mb" -lt "$_req_mb" ]; then
        LAST_ERR="存储空间不足（可用 ${_avail_mb}MB，至少需 ${_req_mb}MB）"
        return 1
    fi
    return 0
}

verify_candidate_apk() {
    _apk="$1"
    [ -f "$_apk" ] && [ ! -L "$_apk" ] || { LAST_ERR="候选 APK 不是有效常规文件"; return 1; }
    _sz=$(stat -c %s "$_apk" 2>/dev/null || wc -c < "$_apk" 2>/dev/null || echo 0)
    case "$_sz" in ''|*[!0-9]*) _sz=0 ;; esac
    if [ "$_sz" -le 1024 ]; then
        LAST_ERR="候选 APK 体积异常（${_sz} B）"
        return 1
    fi
    _magic=$(head -c 2 "$_apk" 2>/dev/null || true)
    if [ "$_magic" != "PK" ]; then
        LAST_ERR="候选 APK 文件头非 ZIP/APK 格式"
        return 1
    fi
    if [ -n "${SOLBRAID_CANDIDATE_SHA256:-}" ]; then
        case "$SOLBRAID_CANDIDATE_SHA256" in
            *[!0-9a-fA-F]*) LAST_ERR="预期 SHA-256 参数格式无效"; return 1 ;;
        esac
        _exp=$(printf '%s' "$SOLBRAID_CANDIDATE_SHA256" | tr 'A-F' 'a-f')
        _act=$(sha256sum "$_apk" 2>/dev/null | awk '{print $1}' | tr 'A-F' 'a-f' || true)
        if [ -z "$_act" ] || [ "$_act" != "$_exp" ]; then
            LAST_ERR="候选 APK SHA-256 校验不一致"
            return 1
        fi
    fi
    return 0
}

detect_installed_version_code() {
    _fallback="${1:-0}"
    _ver=$({ dumpsys package "$PKG" </dev/null 2>&1; } 9<&- | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | head -n 1 || true)
    case "$_ver" in
        ''|*[!0-9]*)
            case "$_fallback" in ''|*[!0-9]*) printf '0' ;; *) printf '%s' "$_fallback" ;; esac
            ;;
        *) printf '%s' "$_ver" ;;
    esac
}

read_meta_num() {
    _mfile="$1"
    _mkey="$2"
    if [ ! -L "$_mfile" ] && [ -f "$_mfile" ]; then
        _mv=$(sed -n "s/^${_mkey}=\([0-9][0-9]*\)$/\1/p" "$_mfile" 2>/dev/null | head -n 1 || true)
        case "$_mv" in ''|*[!0-9]*) ;; *) printf '%s' "$_mv"; return ;; esac
    fi
    printf '0'
}

read_log_tail_escaped() {
    if [ ! -L "$LOG_FILE" ] && [ -f "$LOG_FILE" ]; then
        _tail=$(tail -n 25 "$LOG_FILE" 2>/dev/null || true)
        if [ "${#_tail}" -gt 3600 ]; then
            _tail=$(tail -n 12 "$LOG_FILE" 2>/dev/null || true)
        fi
        printf '%s' "$_tail" | tr '\t' ' ' | tr -d '\000-\011\013-\037' | sed 's/\\/\\\\/g; s/"/\\"/g' | awk 'NR>1{printf "\\n"} {printf "%s", $0}'
        return
    fi
    printf ''
}

relaunch_app_safe() {
    _r_out=$({ am start -n "$ACTIVITY" </dev/null 2>&1; } 9<&- || true)
    [ -n "$_r_out" ] && log_line "relaunch: $_r_out"
}

do_rollback() {
    reason="$1"
    log_line "WATCHDOG TRIGGERED ROLLBACK: $reason"
    write_status "rolling_back" "false" "false" "$reason"
    if [ -f "$BACKUP_APK" ]; then
        rb_out=$(restore_backup "$BACKUP_APK" 2>&1) && rb_ok=1 || rb_ok=0
        [ -n "$rb_out" ] && log_line "restore_backup output: $rb_out"
        if [ "$rb_ok" -eq 1 ]; then
            TX_ID=$(cat /proc/sys/kernel/random/uuid)
            bak_meta="$(dirname "$BACKUP_APK")/meta.env"
            bak_ver=$(read_meta_num "$bak_meta" BACKUP_VERSION_CODE)
            TARGET_VERSION=$(detect_installed_version_code "$bak_ver")
            write_status "verifying_rollback" "false" "true" "旧版包已恢复（v${TARGET_VERSION}），等待首帧健康验证"
            if ! launch_and_verify; then
                log_line "Rollback verification failed: ${VERIFY_FAIL_REASON:-unknown}"
                write_status "rollback_launch_failed" "false" "true" "旧版包已恢复，未能确认首帧健康（${VERIFY_FAIL_REASON:-超时}）"
                exit 3
            fi
            if [ "$reason" = "用户手动触发回滚" ]; then
                write_status "rolled_back" "true" "true" "已手动回滚至上一稳定版本（$post_pid）"
            else
                write_status "rolled_back" "false" "true" "新版本启动异常（$reason），已自动回滚至上一稳定版本（$post_pid）"
            fi
            log_line "Rollback succeeded and previous APK relaunched ($post_pid)"
            exit 2
        else
            write_status "rollback_failed" "false" "false" "自动回滚安装失败：${rb_out:-pm install 失败}（原原因：$reason）"
            log_line "CRITICAL: Rollback pm install failed: $rb_out"
            relaunch_app_safe
            exit 3
        fi
    else
        write_status "rollback_unavailable" "false" "false" "无可用旧版备份，无法回滚（$reason）"
        relaunch_app_safe
        exit 3
    fi
}

do_apply() {
    src_apk="$1"
    if [ "$(id -u)" != "0" ]; then
        write_status "error" "false" "false" "需要 Root 权限执行自更新看门狗"
        echo "ERROR: root required" >&2
        exit 1
    fi
    if [ ! -f "$src_apk" ]; then
        write_status "error" "false" "false" "候选 APK 不存在：$src_apk"
        echo "ERROR: APK not found: $src_apk" >&2
        exit 1
    fi

    log_line "=== Self-update apply start: tx=$TX_ID target=$TARGET_VERSION timeout=${TIMEOUT_SEC}s src=$src_apk ==="
    write_status "preparing" "false" "false" "正在检查磁盘空间、备份当前稳定版本并校验候选 APK"
    if ! check_free_space_for_update "$src_apk"; then
        log_line "Disk space preflight failed: $LAST_ERR"
        write_status "insufficient_space" "false" "false" "${LAST_ERR}，已取消安装"
        exit 1
    fi
    if ! backup_current_apk; then
        log_line "backup_current_apk failed: ${LAST_ERR:-unknown}"
        write_status "backup_failed" "false" "false" "旧版本备份失败（${LAST_ERR:-未知原因}），已取消安装"
        exit 1
    fi
    log_line "Current APK backed up to $BACKUP_STAGE"

    if ! copy_regular "$src_apk" "$CANDIDATE_APK"; then
        log_line "Stage candidate APK copy failed: $src_apk"
        write_status "stage_failed" "false" "false" "复制候选 APK 到事务目录失败，已取消安装"
        exit 1
    fi
    if ! verify_candidate_apk "$CANDIDATE_APK"; then
        log_line "Candidate APK verification failed: ${LAST_ERR:-unknown}"
        write_status "stage_failed" "false" "false" "候选 APK 完整性校验失败（${LAST_ERR:-未知原因}），已取消安装"
        exit 1
    fi
    src_dm="${src_apk%.apk}.dm"
    if ! regular_or_absent "$src_dm"; then
        log_line "Candidate DM path invalid: $src_dm"
        write_status "stage_failed" "false" "false" "候选优化配置路径异常，已取消安装"
        exit 1
    fi
    if [ -s "$src_dm" ]; then
        if ! copy_regular "$src_dm" "$CANDIDATE_DM"; then
            log_line "Stage candidate DM copy failed: $src_dm"
            write_status "stage_failed" "false" "false" "复制候选 .dm 失败，已取消安装"
            exit 1
        fi
    fi
    cleanup_staged_src "$src_apk"

    write_status "installing" "false" "false" "正在安装新版本 APK"

    install_out=$(pm_install_with_optional_dm "$CANDIDATE_APK" "$CANDIDATE_DM" -r -t 2>&1) || {
        rm -f "$CANDIDATE_APK" "$CANDIDATE_DM" 2>/dev/null || true
        log_line "pm install failed: $install_out"
        write_status "install_failed" "false" "false" "pm install 失败：$install_out"
        relaunch_app_safe
        exit 1
    }
    case "$install_out" in
        *"dmSubmitted=true"*) dmSubmitted=true ;;
        *) dmSubmitted=false ;;
    esac
    publish_backup || { BACKUP_APK="$BACKUP_STAGE/base.apk"; [ -f "$BACKUP_APK" ] || BACKUP_APK="$GENERATION/base.apk"; do_rollback "发布回滚点失败"; }
    BACKUP_APK="$GENERATION/base.apk"
    rm -f "$CANDIDATE_APK" "$CANDIDATE_DM" 2>/dev/null || true
    log_line "pm install output: $install_out"
    if [ "$TARGET_VERSION" = "0" ]; then
        TARGET_VERSION=$(detect_installed_version_code 0)
    fi

    write_status "verifying" "false" "false" "已安装，等待新版本首帧健康心跳（超时 ${TIMEOUT_SEC}s）"
    if launch_and_verify; then
        log_line "Health verification passed: instance=$post_pid dmSubmitted=$dmSubmitted"
        write_status "healthy" "true" "false" "新版本首帧与进程稳定性检查通过（$post_pid）"
        (
            exec 9<&-
            sleep 25
            _co=$({ nice -n 19 cmd package compile -m speed-profile "$PKG" </dev/null 2>&1; } 9<&- || true)
            [ -n "$_co" ] && printf '[%s] dexopt: %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$_co" >>"$LOG_FILE" 2>/dev/null || true
        ) </dev/null >/dev/null 2>&1 &
        exit 0
    fi

    do_rollback "${VERIFY_FAIL_REASON:-超过 ${TIMEOUT_SEC}s 未检测到新版本首帧健康心跳}"
}

do_install_direct() {
    src_apk="$1"
    if [ "$(id -u)" != "0" ]; then
        write_status "error" "false" "false" "需要 Root 权限执行直接安装"
        echo "ERROR: root required" >&2
        exit 1
    fi
    if [ ! -f "$src_apk" ]; then
        write_status "error" "false" "false" "候选 APK 不存在：$src_apk"
        echo "ERROR: APK not found: $src_apk" >&2
        exit 1
    fi
    log_line "=== Self-update direct install (watchdog disabled): tx=$TX_ID src=$src_apk ==="
    write_status "preparing" "false" "false" "正在备份当前稳定版本并准备直接安装（看门狗已关闭）"
    if ! check_free_space_for_update "$src_apk"; then
        log_line "Disk space preflight failed: $LAST_ERR"
        write_status "insufficient_space" "false" "false" "${LAST_ERR}，已取消安装"
        exit 1
    fi
    if ! backup_current_apk; then
        log_line "backup_current_apk failed: ${LAST_ERR:-unknown}"
        write_status "backup_failed" "false" "false" "旧版本备份失败（${LAST_ERR:-未知原因}），已取消安装"
        exit 1
    fi
    if ! copy_regular "$src_apk" "$CANDIDATE_APK"; then
        log_line "Stage candidate APK copy failed: $src_apk"
        write_status "stage_failed" "false" "false" "复制候选 APK 到事务目录失败，已取消安装"
        exit 1
    fi
    if ! verify_candidate_apk "$CANDIDATE_APK"; then
        log_line "Candidate APK verification failed: ${LAST_ERR:-unknown}"
        write_status "stage_failed" "false" "false" "候选 APK 完整性校验失败（${LAST_ERR:-未知原因}），已取消安装"
        exit 1
    fi
    src_dm="${src_apk%.apk}.dm"
    if ! regular_or_absent "$src_dm"; then
        log_line "Candidate DM path invalid: $src_dm"
        write_status "stage_failed" "false" "false" "候选优化配置路径异常，已取消安装"
        exit 1
    fi
    if [ -s "$src_dm" ]; then
        if ! copy_regular "$src_dm" "$CANDIDATE_DM"; then
            log_line "Stage candidate DM copy failed: $src_dm"
            write_status "stage_failed" "false" "false" "复制候选 .dm 失败，已取消安装"
            exit 1
        fi
    fi
    cleanup_staged_src "$src_apk"
    write_status "installing" "false" "false" "正在直接安装新版本 APK（看门狗已关闭）"
    install_out=$(pm_install_with_optional_dm "$CANDIDATE_APK" "$CANDIDATE_DM" -r -t 2>&1) || {
        rm -f "$CANDIDATE_APK" "$CANDIDATE_DM" 2>/dev/null || true
        log_line "pm install failed: $install_out"
        write_status "install_failed" "false" "false" "pm install 失败：$install_out"
        relaunch_app_safe
        exit 1
    }
    case "$install_out" in
        *"dmSubmitted=true"*) dmSubmitted=true ;;
        *) dmSubmitted=false ;;
    esac
    publish_backup || { BACKUP_APK="$BACKUP_STAGE/base.apk"; [ -f "$BACKUP_APK" ] || BACKUP_APK="$GENERATION/base.apk"; do_rollback "发布回滚点失败"; }
    BACKUP_APK="$GENERATION/base.apk"
    rm -f "$CANDIDATE_APK" "$CANDIDATE_DM" 2>/dev/null || true
    log_line "pm install direct output: $install_out"
    relaunch_app_safe
    write_status "installed_no_watchdog" "true" "false" "已完成直接安装并拉起应用（看门狗心跳检测已关闭）"
    exit 0
}

BACKUP_APK=$(current_backup 2>/dev/null || printf '%s' "$BACKUP_APK")
cmd="${1:-}"
case "$cmd" in
    --spawn)
        apk="${2:-}"
        if [ -z "$apk" ] || [ ! -f "$apk" ]; then
            echo '{"ok":false,"error":"缺少有效的候选 APK 路径"}'
            exit 1
        fi
        acquire_update_lock || exit 1
        trap release_update_lock EXIT
        export SOLBRAID_HANDOFF="$LOCK_TX"
        sub_flag="--apply"
        if [ "${SOLBRAID_WATCHDOG_ENABLED:-true}" = "false" ]; then
            sub_flag="--install-direct"
        fi
        if command -v setsid >/dev/null 2>&1; then
            SOLBRAID_WATCHDOG_TIMEOUT="$TIMEOUT_SEC" setsid /system/bin/sh "$0" "$sub_flag" "$apk" </dev/null >>"$LOG_FILE" 2>&1 9<&9 &
        else
            SOLBRAID_WATCHDOG_TIMEOUT="$TIMEOUT_SEC" nohup /system/bin/sh "$0" "$sub_flag" "$apk" </dev/null >>"$LOG_FILE" 2>&1 9<&9 &
        fi
        await_worker "$!" || exit 1
        printf '{"ok":true,"spawned":true,"txId":"%s","watchdogEnabled":%s,"timeoutSec":%s,"apk":"%s","statusFile":"%s","logFile":"%s"}\n' \
            "$(json_escape "$LOCK_TX")" "$([ "$sub_flag" = "--apply" ] && echo true || echo false)" "$TIMEOUT_SEC" "$(json_escape "$apk")" "$(json_escape "$STATUS_FILE")" "$(json_escape "$LOG_FILE")"
        ;;
    --apply)
        worker_lock || exit 1
        BACKUP_APK=$(current_backup 2>/dev/null || printf '%s' "$WORK_DIR/last-known-good.apk")
        begin_transaction
        do_apply "${2:-}"
        ;;
    --install-direct)
        worker_lock || exit 1
        BACKUP_APK=$(current_backup 2>/dev/null || printf '%s' "$WORK_DIR/last-known-good.apk")
        begin_transaction
        do_install_direct "${2:-}"
        ;;
    --spawn-rollback)
        BACKUP_APK=$(current_backup 2>/dev/null || printf '%s' "$WORK_DIR/last-known-good.apk")
        if [ ! -f "$BACKUP_APK" ]; then
            echo '{"ok":false,"error":"暂无可回滚的上一稳定版本备份"}'
            exit 1
        fi
        acquire_update_lock || exit 1
        trap release_update_lock EXIT
        export SOLBRAID_HANDOFF="$LOCK_TX"
        if command -v setsid >/dev/null 2>&1; then
            setsid /system/bin/sh "$0" --rollback </dev/null >>"$LOG_FILE" 2>&1 9<&9 &
        else
            nohup /system/bin/sh "$0" --rollback </dev/null >>"$LOG_FILE" 2>&1 9<&9 &
        fi
        await_worker "$!" || exit 1
        printf '{"ok":true,"spawned":true,"rollback":true,"txId":"%s","backupApk":"%s","statusFile":"%s","logFile":"%s"}\n' \
            "$(json_escape "$LOCK_TX")" "$(json_escape "$BACKUP_APK")" "$(json_escape "$STATUS_FILE")" "$(json_escape "$LOG_FILE")"
        ;;
    --rollback)
        worker_lock || exit 1
        BACKUP_APK=$(current_backup 2>/dev/null || printf '%s' "$WORK_DIR/last-known-good.apk")
        begin_transaction
        do_rollback "用户手动触发回滚"
        ;;
    --cleanup)
        acquire_update_lock || exit 1
        trap release_update_lock EXIT
        cleanup_stale_artifacts || true
        printf '{"ok":true,"cleaned":true,"diskFreeMb":%s}\n' "$(free_disk_mb "$WORK_DIR")"
        ;;
    --status)
        st=$(read_json_file_or_empty "$STATUS_FILE")
        hb=$(read_json_file_or_empty "$HEARTBEAT_FILE")
        has_bak="false"
        bak_gen=""
        bak_ver=0
        bak_size=0
        bak_ts=0
        if [ -f "$BACKUP_APK" ] && [ ! -L "$BACKUP_APK" ]; then
            has_bak="true"
            bak_dir=$(dirname "$BACKUP_APK")
            if [ "$bak_dir" != "$WORK_DIR" ]; then
                bak_gen="${bak_dir##*/}"
                bak_ver=$(read_meta_num "$bak_dir/meta.env" BACKUP_VERSION_CODE)
                bak_size=$(read_meta_num "$bak_dir/meta.env" BACKUP_TOTAL_BYTES)
                bak_ts=$(read_meta_num "$bak_dir/meta.env" BACKUP_CREATED_TS)
            fi
            if [ "$bak_size" = "0" ]; then
                _bsz=$(stat -c %s "$BACKUP_APK" 2>/dev/null || wc -c < "$BACKUP_APK" 2>/dev/null || echo 0)
                case "$_bsz" in ''|*[!0-9]*) ;; *) bak_size="$_bsz" ;; esac
            fi
        fi
        wd_active="false"
        wd_pid=0
        wd_tx=""
        if [ -s "$LOCK_DIR/owner" ] && [ ! -L "$LOCK_DIR/owner" ]; then
            if read -r _ob _op _os _ot < "$LOCK_DIR/owner" 2>/dev/null; then
                if owner_is_live "$_ob" "$_op" "$_os" 2>/dev/null; then
                    wd_active="true"
                    case "$_op" in ''|*[!0-9]*) ;; *) wd_pid="$_op" ;; esac
                    wd_tx="$_ot"
                fi
            fi
        fi
        disk_mb=$(free_disk_mb "$WORK_DIR")
        log_tail=$(read_log_tail_escaped)
        printf '{"status":%s,"heartbeat":%s,"hasBackup":%s,"backupApk":"%s","backupGeneration":"%s","backupVersionCode":%s,"backupSizeBytes":%s,"backupCreatedTs":%s,"active":%s,"activePid":%s,"activeTxId":"%s","diskFreeMb":%s,"logFile":"%s","logTail":"%s"}\n' \
            "$st" "$hb" "$has_bak" "$(json_escape "$BACKUP_APK")" "$(json_escape "$bak_gen")" "$bak_ver" "$bak_size" "$bak_ts" \
            "$wd_active" "$wd_pid" "$(json_escape "$wd_tx")" "$disk_mb" "$(json_escape "$LOG_FILE")" "$log_tail"
        ;;
    *)
        echo "Usage: $0 [--spawn <apk> | --apply <apk> | --install-direct <apk> | --spawn-rollback | --rollback | --cleanup | --status]" >&2
        exit 1
        ;;
esac
