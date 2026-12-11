#!/system/bin/sh
# Root 原生直跑执行器：支持默认主环境与任意多发行版 chroot，零 QEMU 开销。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base="${SOLBRAID_APP_FILES:-$(dirname "$script_dir")}"
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
env_id="${GALIAIS_ENV_ID:-default}"
root="${GALIAIS_ENV_ROOT:-$base/linux}"
test "$(id -u)" = 0
test "$#" -gt 0
uid=$(stat -c %u "$base")
app_id=$((uid % 100000))
test "$app_id" -ge 10000 || { echo "无效的 Android 应用 UID" >&2; exit 126; }

# Load only APK-supplied code before chroot, bind-remount, and the credential transition.
ensure_trusted_perl() {
    case "$(uname -m)" in
        aarch64) abi=arm64; triplet=aarch64-linux-gnu; loader=ld-linux-aarch64.so.1 ;;
        x86_64) abi=x86_64; triplet=x86_64-linux-gnu; loader=ld-linux-x86-64.so.2 ;;
        *) echo "不支持该架构的宿主降权程序" >&2; exit 126 ;;
    esac
    apk=$(/system/bin/cmd package path com.galiais.agent | sed -n '1s/^package://p')
    test -n "$apk" && test -f "$apk" || { echo "无法定位已安装的可信 APK" >&2; exit 126; }
    payload="$(dirname "$apk")/lib/$abi/libpayload_rootfs.so"
    test -f "$payload" || { echo "安装包缺少可信宿主降权组件" >&2; exit 126; }
    cache=/data/local/solbraid-credentials
    test ! -L /data/local && test "$(stat -c %u /data/local)" = 0 || { echo "不可信的宿主缓存目录" >&2; exit 126; }
    _dl_gid=$(stat -c %g /data/local 2>/dev/null || echo 0)
    mode=$(stat -c %a /data/local)
    case "$mode" in
        ''|*[!0-7]*|*[2367]) echo "宿主缓存目录权限异常 ($mode)" >&2; exit 126 ;;
    esac
    if [ "$_dl_gid" != 0 ]; then
        case "$mode" in
            *[2367]?) echo "宿主缓存目录权限异常 ($mode)" >&2; exit 126 ;;
        esac
    fi
    if ! test -d "$cache"; then
        mkdir -m 700 "$cache" && chown 0:0 "$cache" && chmod 700 "$cache" || test -d "$cache"
    elif [ ! -L "$cache" ] && [ "$(stat -c %u "$cache" 2>/dev/null || echo 1)" = 0 ]; then
        chown 0:0 "$cache" 2>/dev/null || true
        chmod 700 "$cache" 2>/dev/null || true
    fi
    _cache_stat=$(stat -c %u:%g:%a "$cache" 2>/dev/null || echo missing)
    case "$_cache_stat" in
        0:0:700|0:0:0700) ;;
        *) echo "降权组件缓存权限异常 ($_cache_stat)" >&2; exit 126 ;;
    esac
    bundle="$cache/$(stat -c '%d-%i-%s-%Y' "$payload")"
    if ! test -f "$bundle/ready"; then
        (
            set -eu
            umask 077
            flock -x 9 9<&9
            if test -f "$bundle/ready"; then exit 0; fi
            tmp=$(mktemp -d "$cache/.install.XXXXXXXX")
            trap 'rm -rf -- "$tmp"' EXIT
            lib=./usr/lib/$triplet
            tar -xzf "$payload" -C "$tmp" ./usr/bin/perl "$lib/$loader" "$lib/libc.so.6" "$lib/libm.so.6" "$lib/libcrypt.so.1.1.0"
            stage="$tmp/bundle"
            mkdir -m 700 "$stage"
            for name in "$loader" libc.so.6 libm.so.6; do mv -f "$tmp/$lib/$name" "$stage/$name"; done
            mv -f "$tmp/$lib/libcrypt.so.1.1.0" "$stage/libcrypt.so.1"
            mv -f "$tmp/usr/bin/perl" "$stage/perl"
            touch "$stage/ready"
            rm -rf -- "$bundle"
            mv "$stage" "$bundle"
        ) 9<"$cache"
    fi
}

drop_and_exec() {
    ensure_trusted_perl
    exec /system/bin/env -i "$bundle/$loader" --library-path "$bundle" "$bundle/perl" -f -e '
        my ($abi, $root, $uid) = splice(@ARGV, 0, 3);
        die "invalid app uid" unless $uid =~ /^\d+$/ && $uid % 100000 >= 10000;
        $uid = int($uid);
        my ($prctl, $setgroups, $setresgid, $setresuid) =
            $abi eq "arm64" ? (167,159,149,147) : (157,116,119,117);
        syscall($prctl, 38, 1, 0, 0, 0) == 0 or die "no_new_privs: $!";
        chroot($root) && chdir("/") or die "chroot: $!";
        my $groups = pack("I2", 3003, $uid);
        syscall($setgroups, 2, $groups) == 0 or die "setgroups: $!";
        syscall($setresgid, $uid, $uid, $uid) == 0 or die "setresgid: $!";
        syscall($setresuid, $uid, $uid, $uid) == 0 or die "setresuid: $!";
        my $caps = pack("II", 0x20080522, 0);
        my $empty = pack("I6", (0) x 6);
        syscall(($abi eq "arm64" ? 91 : 126), $caps, $empty) == 0 or die "capset: $!";
        my ($gid, @groups) = split(/ /, $));
        die "credential mismatch" unless $> == $uid && $< == $uid && $gid == $uid &&
            join(",", sort {$a <=> $b} @groups) eq "3003,$uid";
        exec {$ARGV[0]} @ARGV or die "exec: $!";
    ' -- "$abi" "$root" "$uid" "$@"
}

if test "$1" = --verify-install; then
    root=$2
    case "$root" in "$base"/linux-install-*) ;; *) exit 126 ;; esac
    drop_and_exec /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/agent /bin/sh /tmp/galiais-verify.sh
fi

test -f "$root/.galiais-ready"
test -f "$base/native-lib.path"
IFS= read -r nlib < "$base/native-lib.path"
test -d "$nlib" && test -f "$nlib/libbin_node.so"
runtime_generation="$nlib"
if test -f "$base/vm-runtime/runtime-generation"; then
    IFS= read -r runtime_hash < "$base/vm-runtime/runtime-generation" || runtime_hash=""
    if test -n "$runtime_hash"; then runtime_generation="$nlib:$runtime_hash"; fi
fi

run_user="${SOLBRAID_TARGET_USER:-${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}}"
case "$run_user" in
    ''|[!a-z_]*|*[!a-z0-9_-]*) echo "非法 Linux 登录名" >&2; exit 126 ;;
esac
test "${#run_user}" -le 32 || { echo "Linux 登录名过长" >&2; exit 126; }
if test "$run_user" = root && test "${GALIAIS_ENV_UID:-0}" != 0; then
    echo "root 登录名与非零目标 UID 冲突" >&2; exit 126
fi
if test "$run_user" != root; then
    # 1000 is the historical guest default. The host kernel identity is the app UID.
    case "${GALIAIS_ENV_UID:-1000}" in
        1000|"$uid") ;;
        *) echo "普通 chroot 登录须映射到应用 UID $uid（默认配置值 1000）" >&2; exit 126 ;;
    esac
fi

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
        /data/user/0/*)
            alt_root="/data/data/${root#/data/user/0/}"
            grep -qF " ${alt_root}${sub} " /proc/mounts
            return $?
            ;;
    esac
    return 1
}

mount_options() (
    # fdinfo identifies the visible mount even with stacked mounts and Android path aliases.
    exec 8<"$1" || exit 1
    id=
    while read -r field value rest; do
        if test "$field" = mnt_id:; then id=$value; break; fi
    done < /proc/self/fdinfo/8
    test -n "$id" || exit 1
    point=$(readlink -f "$1") || exit 1
    alt=$point
    case "$point" in
        /data/data/*) alt=/data/user/0/${point#/data/data/} ;;
        /data/user/0/*) alt=/data/data/${point#/data/user/0/} ;;
    esac
    while read -r mid parent dev subtree encoded flags rest; do
        test "$mid" = "$id" || continue
        mounted=$(printf '%b' "$encoded")
        if test "$mounted" = "$point" || test "$mounted" = "$alt"; then printf '%s' "$flags"; fi
        exit 0
    done < /proc/self/mountinfo
    exit 1
)

bind_custom_mount() {
    local src="$1"
    local dst_rel="$2"
    local ro_flag="$3"
    local extra_opts="${4:-}"
    case "$dst_rel" in
        /*) ;;
        *) test "$ro_flag" != ro; return ;;
    esac
    test -e "$src" || { test "$ro_flag" != ro; return; }
    local dst="${root}${dst_rel}"
    if test -d "$src"; then
        mkdir -p "$dst"
    else
        mkdir -p "$(dirname "$dst")"
        test -e "$dst" || : > "$dst"
    fi
    local created=0
    local opts
    if test "$ro_flag" = ro; then
        opts=$(mount_options "$dst") || { echo "无法读取挂载信息：$dst" >&2; exit 1; }
    elif is_mounted "$dst_rel"; then
        opts=mounted
    else
        opts=""
    fi
    if test -z "$opts"; then
        mount -o bind "$src" "$dst" || { test "$ro_flag" != ro; return; }
        created=1
    fi
    if test "$ro_flag" = ro; then
        local already_ro=0
        if test "$created" = 0 && test -z "$extra_opts" && test "$dst" -ef "$src" &&
            printf '%s' "$opts" | grep -qE '(^|,)ro(,|$)'; then
            already_ro=1
        fi
        if test "$already_ro" = 0; then
            if ! test "$dst" -ef "$src" || ! remount_bind_mount "$dst" ro "$extra_opts" ||
                ! mount_options "$dst" | grep -qE '(^|,)ro(,|$)'; then
                test "$created" = 0 || umount "$dst"
                echo "无法确认只读绑定挂载：$dst" >&2
                exit 1
            fi
        fi
    elif test -n "$extra_opts"; then
        remount_bind_mount "$dst" "" "$extra_opts"
    fi
}

remount_bind_mount() {
    local dst="$1"
    local ro_flag="$2"
    local extra_opts="${3:-}"
    local opt_str="remount"
    test "$ro_flag" = ro && opt_str="${opt_str},ro"
    opt_str="${opt_str},bind${extra_opts:+,$extra_opts}"
    if mount -o "$opt_str" "$dst" 2>/dev/null; then
        return 0
    fi
    # Android Toybox 0.8.12 mount cannot remount a bind mount read-only (attempts superblock remount -> EBUSY).
    # Invoke Linux mount(2) directly with MS_BIND|MS_REMOUNT via the APK-trusted Perl bundle while preserving VFS flags.
    test -x /system/bin/cmd && command -v ensure_trusted_perl >/dev/null 2>&1 || return 1
    local cur_opts
    cur_opts=$(mount_options "$dst" 2>/dev/null || true)
    ensure_trusted_perl
    /system/bin/env -i "$bundle/$loader" --library-path "$bundle" "$bundle/perl" -f -e '
        my ($abi, $dst, $cur, $ro, $extra) = @ARGV;
        my $sys_mount = ($abi eq "arm64") ? 40 : 165;
        my $flags = 4096 | 32;
        my %map = (
            ro => 1, nosuid => 2, nodev => 4, noexec => 8,
            sync => 16, noatime => 1024, nodiratime => 2048,
            relatime => 2097152, strictatime => 16777216,
        );
        for my $o (split(/,/, $cur)) {
            $flags |= $map{$o} if exists $map{$o} && $o ne "ro";
        }
        $flags |= 1 if $ro eq "ro";
        for my $o (split(/,/, $extra)) {
            $flags |= $map{$o} if exists $map{$o};
        }
        my $src = "";
        my $fstype = "";
        syscall($sys_mount, $src, $dst, $fstype, $flags, 0) == 0 or die "mount(remount,bind): $!";
    ' -- "$abi" "$dst" "$cur_opts" "$ro_flag" "$extra_opts"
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
    run_user_dir="$run_user"
    if test "$run_user_dir" = root; then run_user_dir=agent; fi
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

    # 仅主环境挂载 OCI/RootFS 暂存交换目录与只读宿主 vm-runtime（供离线自编译直接复用内置 .tgz 资产，零挂载传播风险）
    if test "$env_id" = "default"; then
        mkdir -p "$base/lx-stage"
        bind_custom_mount "$base/lx-stage" "/opt/solbraid-oci-stage" "rw"
        bind_custom_mount "$base/vm-runtime" "/opt/galiais-codex/vm-runtime" "ro"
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
    if test -z "${GALIAIS_EXTRA_MOUNTS_FILE:-}" && test -f "$base/lx-mounts-${env_id}.list"; then
        GALIAIS_EXTRA_MOUNTS_FILE="$base/lx-mounts-${env_id}.list"
    fi
    if test -n "${GALIAIS_EXTRA_MOUNTS_FILE:-}"; then
        test -f "$GALIAIS_EXTRA_MOUNTS_FILE" || exit 1
        while IFS='|' read -r _m_src _m_dst _m_mode || test -n "${_m_src:-}"; do
            test -n "${_m_src:-}" && test -n "${_m_dst:-}" || exit 1
            case "$_m_mode" in ro|rw) ;; *) echo "挂载模式无效" >&2; exit 1 ;; esac
            bind_custom_mount "$_m_src" "$_m_dst" "${_m_mode:-rw}" "$extra_mount_opts"
        done < "$GALIAIS_EXTRA_MOUNTS_FILE"
    fi

    resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
    mkdir -p "$resources"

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
    if test "$prev_nlib" != "$nlib" || ! test "$root/opt/galiais-native/libbin_node.so" -ef "$nlib/libbin_node.so"; then
        umount "$root/opt/galiais-native" 2>/dev/null || umount -l "$root/opt/galiais-native" 2>/dev/null || true
        mount -o bind "$nlib" "$root/opt/galiais-native"
        printf '%s\n' "$nlib" > "$root/opt/.galiais-nlib"
    fi
}

# Lock the root directory inode. Closing fd 9 releases the lock on every exit path.
(
    flock -x 9 || exit 1
    setup_mounts
) 9<"$root"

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
else
    drop_and_exec "$env_bin" -i "$@"
fi
