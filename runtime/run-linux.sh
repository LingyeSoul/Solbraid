#!/system/bin/sh
# Root 原生直跑执行器：支持默认主环境与任意多发行版 chroot，零 QEMU 开销。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
env_id="${GALIAIS_ENV_ID:-default}"
root="${GALIAIS_ENV_ROOT:-$base/linux}"
test "$(id -u)" = 0
test "$#" -gt 0
test -f "$root/.galiais-ready"
test -f "$base/native-lib.path"
IFS= read -r nlib < "$base/native-lib.path"
test -d "$nlib" && test -f "$nlib/libbin_codex.so"
test -f "$nlib/libbin_codex_code_mode_host.so"
runtime_generation="$nlib"
if test -f "$base/vm-runtime/runtime-generation"; then
    IFS= read -r runtime_hash < "$base/vm-runtime/runtime-generation" || runtime_hash=""
    if test -n "$runtime_hash"; then runtime_generation="$nlib:$runtime_hash"; fi
fi

uid=$(stat -c %u "$base")
# 允许主用户及工作资料/多用户（appId = uid % 100000 位于 10000..99999）
app_id=$((uid % 100000))
test "$app_id" -ge 10000 && test "$app_id" -lt 100000

is_mounted() {
    local sub="$1"
    if grep -qF " ${root}${sub} " /proc/mounts; then
        return 0
    fi
    case "$root" in
        /data/data/*)
            alt_root="/data/user/0/${root#/data/data/}"
            grep -qF " ${alt_root}${sub} " /proc/mounts
            return $?
            ;;
    esac
    return 1
}

bind_custom_mount() {
    local src="$1"
    local dst_rel="$2"
    local ro_flag="$3"
    local extra_opts="${4:-}"
    case "$dst_rel" in
        /*) ;;
        *) return 0 ;;
    esac
    test -e "$src" || return 0
    local dst="${root}${dst_rel}"
    if test -d "$src"; then
        mkdir -p "$dst"
    else
        mkdir -p "$(dirname "$dst")"
        test -e "$dst" || : > "$dst"
    fi
    if ! is_mounted "$dst_rel"; then
        mount -o bind "$src" "$dst" 2>/dev/null || return 0
        remount_opts="remount,bind"
        test "$ro_flag" = "ro" && remount_opts="${remount_opts},ro"
        test -n "$extra_opts" && remount_opts="${remount_opts},${extra_opts}"
        if test "$remount_opts" != "remount,bind"; then
            mount -o "$remount_opts" "$dst" 2>/dev/null || true
        fi
    fi
}

write_musl_aware_wrapper() {
    local target_path="$1"
    local native_bin="$2"
    if test -L "$target_path"; then rm -f "$target_path"; fi
    cat > "$target_path" <<EOF
#!/bin/sh
if [ ! -e /lib/ld-linux-aarch64.so.1 ] && [ ! -e /usr/lib/ld-linux-aarch64.so.1 ] && [ ! -e /lib64/ld-linux-x86-64.so.2 ] && [ ! -e /lib/ld-linux-x86-64.so.2 ] && [ -d /opt/galiais-glibc/lib ]; then
    for _ld in /opt/galiais-glibc/lib/ld-linux-*.so.*; do
        if [ -x "\$_ld" ]; then
            exec "\$_ld" --library-path "/opt/galiais-glibc/lib:/opt/galiais-install-tools/current/node-libs" "$native_bin" "\$@"
        fi
    done
fi
exec "$native_bin" "\$@"
EOF
    chmod 755 "$target_path"
}

setup_mounts() {
    run_user_dir="${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}"
    case "$run_user_dir" in
        ''|root|*/*|.*|*[!A-Za-z0-9._-]*) run_user_dir="agent" ;;
    esac
    mkdir -p "$root/proc" "$root/dev" "$root/tmp" "$root/opt/galiais-native" "$root/opt/solbraid-profiles" "$root/home/$run_user_dir/workspace" "$base/ap"
    chmod 1777 "$root/tmp"
    if ! is_mounted "/proc"; then
        if test "${GALIAIS_HIDEPID:-1}" = "0"; then
            mount -t proc -o nosuid,nodev,noexec proc "$root/proc"
        else
            mount -t proc -o nosuid,nodev,noexec,hidepid=2 proc "$root/proc" 2>/dev/null \
                || mount -t proc -o nosuid,nodev,noexec proc "$root/proc"
        fi
    fi
    if ! is_mounted "/dev"; then
        mount -t tmpfs -o mode=755,size=1m,nosuid,noexec tmpfs "$root/dev"
        for device in null:1:3 zero:1:5 random:1:8 urandom:1:9 tty:5:0; do
            name=${device%%:*}
            rest=${device#*:}
            major=${rest%:*}
            minor=${rest#*:}
            test -e "$root/dev/$name" || mknod "$root/dev/$name" c "$major" "$minor"
            chmod 666 "$root/dev/$name"
        done
        ln -sf /proc/self/fd "$root/dev/fd"
    fi
    mkdir -p "$root/dev/shm" "$root/dev/pts"
    shm_mb="${GALIAIS_SHM_MB:-${GALIAIS_SHM_SIZE_MB:-64}}"
    if ! is_mounted "/dev/shm"; then
        mount -t tmpfs -o "mode=1777,size=${shm_mb}m,nosuid,nodev,noexec" tmpfs "$root/dev/shm" 2>/dev/null || chmod 1777 "$root/dev/shm"
    fi
    if ! is_mounted "/dev/pts"; then
        mount -t devpts -o newinstance,ptmxmode=0666,mode=0620 devpts "$root/dev/pts"
    fi
    ln -sf pts/ptmx "$root/dev/ptmx"

    # 可选 /sys 与硬件设备节点透传（USB / GPU / TUN / KVM / 自定义 /dev/*）
    sys_mode="${GALIAIS_SYS_MODE:-off}"
    if test "$sys_mode" = "ro" || test "$sys_mode" = "rw"; then
        mkdir -p "$root/sys"
        if ! is_mounted "/sys"; then
            mount -t sysfs -o nosuid,nodev,noexec sysfs "$root/sys" 2>/dev/null || true
            if test "$sys_mode" = "ro"; then
                mount -o remount,ro "$root/sys" 2>/dev/null || true
            fi
        fi
    fi
    test "${GALIAIS_DEV_USB:-${GALIAIS_PASS_USB:-0}}" = "1" && bind_custom_mount "/dev/bus/usb" "/dev/bus/usb" "rw"
    if test "${GALIAIS_DEV_GPU:-${GALIAIS_PASS_GPU:-0}}" = "1"; then
        bind_custom_mount "/dev/dri" "/dev/dri" "rw"
        bind_custom_mount "/dev/kgsl-3d0" "/dev/kgsl-3d0" "rw"
    fi
    if test "${GALIAIS_DEV_TUN:-${GALIAIS_PASS_TUN:-0}}" = "1"; then
        if test -e /dev/net/tun; then bind_custom_mount "/dev/net/tun" "/dev/net/tun" "rw"
        elif test -e /dev/tun; then bind_custom_mount "/dev/tun" "/dev/net/tun" "rw"; fi
    fi
    test "${GALIAIS_DEV_KVM:-${GALIAIS_PASS_KVM:-0}}" = "1" && bind_custom_mount "/dev/kvm" "/dev/kvm" "rw"
    if test -n "${GALIAIS_CUSTOM_DEVS:-}"; then
        _old_ifs="$IFS"
        IFS=':,'
        for _dev in $GALIAIS_CUSTOM_DEVS; do
            case "$_dev" in /dev/*) bind_custom_mount "$_dev" "$_dev" "rw" ;; esac
        done
        IFS="$_old_ifs"
    fi

    # 统一托管的克隆 Agent 分身目录（Android filesDir/ap -> /opt/solbraid-profiles）
    bind_custom_mount "$base/ap" "/opt/solbraid-profiles" "rw"

    # 仅主环境挂载 OCI/RootFS 暂存交换目录（绝不包含任何已挂载子环境，保障零挂载传播风险）
    if test "$env_id" = "default"; then
        mkdir -p "$base/lx-stage"
        bind_custom_mount "$base/lx-stage" "/opt/solbraid-oci-stage" "rw"
    fi

    # Alpine / Void musl / OpenWrt 等 musl 发行版按需只读挂载独立轻量 glibc 兼容层
    if test -d "$base/lx-glibc/lib" && { test "${GALIAIS_IS_MUSL:-0}" = "1" || ls "$root/lib/ld-musl-"* >/dev/null 2>&1 || ls "$root/usr/lib/ld-musl-"* >/dev/null 2>&1; }; then
        bind_custom_mount "$base/lx-glibc" "/opt/galiais-glibc" "ro"
    fi

    # 用户自定义绑定挂载（来自 per-env mounts 文件，每行格式：hostPath|guestPath|ro或rw）
    extra_mount_opts=""
    test "${GALIAIS_MOUNT_NOEXEC:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}noexec"
    test "${GALIAIS_MOUNT_NOSUID:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}nosuid"
    test "${GALIAIS_MOUNT_NODEV:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}nodev"
    if test -n "${GALIAIS_EXTRA_MOUNTS_FILE:-}" && test -f "$GALIAIS_EXTRA_MOUNTS_FILE"; then
        while IFS='|' read -r _m_src _m_dst _m_mode || test -n "${_m_src:-}"; do
            test -n "${_m_src:-}" && test -n "${_m_dst:-}" || continue
            bind_custom_mount "$_m_src" "$_m_dst" "${_m_mode:-rw}" "$extra_mount_opts"
        done < "$GALIAIS_EXTRA_MOUNTS_FILE"
    fi

    # Codex 按 /proc/self/exe 查找同目录的 Code Mode Host，文件挂载可保留入口路径。
    resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
    codex_entry="$resources/codex"
    mkdir -p "$resources"
    if test -L "$codex_entry"; then rm -f "$codex_entry"; fi
    if ! test -e "$codex_entry"; then : > "$codex_entry"; fi
    test -f "$codex_entry"
    ln -sf /opt/galiais-native/libbin_codex_code_mode_host.so "$resources/codex-code-mode-host"

    # 非默认发行版只读挂载宿主运行脚本并生成自动适配 glibc/musl 的 node/rg/solbraid 包装入口
    if test "$env_id" != "default"; then
        bind_custom_mount "$base/vm-runtime" "/opt/galiais-codex/android" "ro"
        write_musl_aware_wrapper "$resources/node" "/opt/galiais-native/libbin_node.so"
        test -f "$nlib/libbin_rg.so" && write_musl_aware_wrapper "$resources/rg" "/opt/galiais-native/libbin_rg.so"
        cat > "$resources/solbraid" <<'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"
EOF
        chmod 755 "$resources/solbraid"
    fi

    prev_nlib=""
    if test -f "$root/opt/.galiais-nlib"; then
        IFS= read -r prev_nlib < "$root/opt/.galiais-nlib" || true
    fi
    if test "$prev_nlib" != "$nlib" || ! test "$root/opt/galiais-native/libbin_codex.so" -ef "$nlib/libbin_codex.so"; then
        if is_mounted "/opt/galiais-codex/usr/lib/chatgpt/resources/codex"; then
            umount "$codex_entry" 2>/dev/null || umount -l "$codex_entry" || true
        fi
        umount "$root/opt/galiais-native" 2>/dev/null || umount -l "$root/opt/galiais-native" 2>/dev/null || true
        mount -o bind "$nlib" "$root/opt/galiais-native"
        printf '%s\n' "$nlib" > "$root/opt/.galiais-nlib"
    fi
    if ! test "$codex_entry" -ef "$nlib/libbin_codex.so"; then
        if is_mounted "/opt/galiais-codex/usr/lib/chatgpt/resources/codex"; then
            umount "$codex_entry" 2>/dev/null || umount -l "$codex_entry" || true
        fi
        mount -o bind "$nlib/libbin_codex.so" "$codex_entry"
    fi
    if ! test "$codex_entry" -ef "$nlib/libbin_codex.so" || ! test -x "$codex_entry"; then
        echo 'Codex 启动组件加载失败' >&2
        exit 1
    fi
}

# 用原子目录锁串行化并发挂载，并具备死进程/超时锁自愈能力，消除多通道同时启动时的 mount/mknod 竞态与残留锁死锁
lock_dir="$base/.linux-mount-${env_id}.lock"
lock_acquired=0
for _try in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
    if mkdir "$lock_dir" 2>/dev/null; then
        printf '%s\n' "$$" > "$lock_dir/pid" 2>/dev/null || true
        lock_acquired=1
        break
    fi
    # 检测陈旧锁：持锁进程已退出或锁目录存在超过 30 秒则自动回收
    if test -d "$lock_dir"; then
        owner_pid=$(cat "$lock_dir/pid" 2>/dev/null || true)
        lock_mtime=$(stat -c %Y "$lock_dir" 2>/dev/null || echo 0)
        now_sec=$(date +%s 2>/dev/null || echo 0)
        stale=0
        case "$owner_pid" in
            ''|*[!0-9]*)
                if test "$now_sec" -gt 0 && test "$lock_mtime" -gt 0 && test $((now_sec - lock_mtime)) -ge 15; then stale=1; fi
                ;;
            *)
                if ! kill -0 "$owner_pid" 2>/dev/null; then stale=1; fi
                if test "$now_sec" -gt 0 && test "$lock_mtime" -gt 0 && test $((now_sec - lock_mtime)) -ge 30; then stale=1; fi
                ;;
        esac
        if test "$stale" = 1; then
            rm -f "$lock_dir/pid" 2>/dev/null || true
            rmdir "$lock_dir" 2>/dev/null || true
            continue
        fi
    fi
    sleep 0.1 2>/dev/null || sleep 1
done
if test "$lock_acquired" = 1; then
    trap 'rm -f "$lock_dir/pid" 2>/dev/null || true; rmdir "$lock_dir" 2>/dev/null || true' EXIT
    setup_mounts
    rm -f "$lock_dir/pid" 2>/dev/null || true
    rmdir "$lock_dir" 2>/dev/null || true
    trap - EXIT
else
    echo '等待 chroot 挂载锁超时，拒绝无锁挂载' >&2
    exit 1
fi

# 系统级保活加固：将本进程迁出 Android 应用 cgroup（防 Freezer 冻结与划卡/killUid 连坐）并设置内核 oom_score_adj
for _cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
    if test -w "$_cg"; then
        if printf '%s\n' "$$" > "$_cg" 2>/dev/null; then
            break
        fi
    fi
done
for _cg in \
    /dev/freezer/cgroup.procs \
    /sys/fs/cgroup/freezer/cgroup.procs \
    /dev/cpuctl/cgroup.procs \
    /dev/cpuctl/top-app/cgroup.procs \
    /dev/cpuset/cgroup.procs \
    /dev/memcg/cgroup.procs \
    /sys/fs/cgroup/memory/cgroup.procs \
    /dev/stune/cgroup.procs \
    /dev/blkio/cgroup.procs; do
    if test -w "$_cg"; then
        printf '%s\n' "$$" > "$_cg" 2>/dev/null || true
    fi
done
oom_adj="${GALIAIS_OOM_ADJ:-${GALIAIS_OOM_SCORE_ADJ:--500}}"
if test -w "/proc/$$/oom_score_adj"; then
    printf '%s\n' "$oom_adj" > "/proc/$$/oom_score_adj" 2>/dev/null || true
fi
if test -n "${GALIAIS_ULIMIT_NOFILE:-}"; then
    ulimit -n "$GALIAIS_ULIMIT_NOFILE" 2>/dev/null || true
fi
if test -n "${GALIAIS_ULIMIT_NPROC:-}"; then
    ulimit -u "$GALIAIS_ULIMIT_NPROC" 2>/dev/null || true
fi

ca_cert="${GALIAIS_CA_CERT_FILE:-/etc/ssl/certs/ca-certificates.crt}"
if ! test -f "$root$ca_cert" && test -f "$root/etc/pki/tls/certs/ca-bundle.crt"; then
    ca_cert="/etc/pki/tls/certs/ca-bundle.crt"
fi
run_user="${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}"
case "$run_user" in
    ''|*/*|.*|*[!A-Za-z0-9._-]*) run_user="agent" ;;
esac
if test "$run_user" = "root"; then
    run_home="/root"
    start_cwd="/root"
    run_path="/opt/galiais-codex/usr/lib/chatgpt/resources:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
else
    run_home="/home/$run_user"
    start_cwd="$run_home/workspace"
    run_path="/opt/galiais-codex/usr/lib/chatgpt/resources:$run_home/.local/bin:$run_home/.galiais/npm-global/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
fi
env_bin="/usr/bin/env"
if ! test -x "$root$env_bin"; then
    if test -x "$root/bin/env"; then env_bin="/bin/env"; fi
fi

set -- /bin/sh -c 'cd "$GALIAIS_START_CWD" 2>/dev/null || cd "$HOME" 2>/dev/null || cd /; exec "$@"' -- "$@"
if test -n "${GALIAIS_USER_ENV_FILE:-}" && test -f "$GALIAIS_USER_ENV_FILE"; then
    while IFS= read -r _kv || test -n "${_kv:-}"; do
        case "$_kv" in
            [A-Za-z_]*=*) set -- "$_kv" "$@" ;;
        esac
    done < "$GALIAIS_USER_ENV_FILE"
fi
# Bundled Node 26 links libatomic.so.1 from the installer tools payload.
set -- \
    HOME="$run_home" USER="$run_user" LOGNAME="$run_user" LANG=C.UTF-8 \
    GALIAIS_START_CWD="$start_cwd" \
    SSL_CERT_FILE="$ca_cert" \
    PATH="$run_path" \
    LD_LIBRARY_PATH="/opt/galiais-install-tools/current/node-libs" \
    GALIAIS_RUNTIME_MODE=root \
    GALIAIS_ENV_ID="$env_id" \
    GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" \
    GALIAIS_RUNTIME_GENERATION="$runtime_generation" \
    HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" \
    ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" \
    "$@"

if test "$run_user" = "root"; then
    exec chroot "$root" "$env_bin" -i "$@"
elif test -x "$root/usr/bin/setpriv"; then
    exec chroot "$root" /usr/bin/setpriv --reuid="$uid" --regid="$uid" --groups=3003,"$uid" "$env_bin" -i "$@"
elif test -x "$root/bin/setpriv"; then
    exec chroot "$root" /bin/setpriv --reuid="$uid" --regid="$uid" --groups=3003,"$uid" "$env_bin" -i "$@"
else
    # 极简发行版（如 Alpine / Void / OpenWrt）未内置 setpriv 时，避免调用 Android toybox 不支持的 chroot --userspec
    exec chroot "$root" "$env_bin" -i "$@"
fi
