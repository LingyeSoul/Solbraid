#!/system/bin/sh
# 非 Root PRoot 原生直跑入口：支持默认主环境与任意多发行版 PRoot，零拷贝直跑原生 CLI。
set -eu
base="${GALIAIS_APP_FILES:-/data/user/0/com.galiais.agent/files}"
cache="${GALIAIS_APP_CACHE:-/data/user/0/com.galiais.agent/cache}"
nlib="${GALIAIS_NATIVE_LIB:?missing GALIAIS_NATIVE_LIB}"
runtime_generation="$nlib"
if test -f "$base/vm-runtime/runtime-generation"; then
    IFS= read -r runtime_hash < "$base/vm-runtime/runtime-generation" || runtime_hash=""
    if test -n "$runtime_hash"; then runtime_generation="$nlib:$runtime_hash"; fi
fi
env_id="${GALIAIS_ENV_ID:-default}"
root="${GALIAIS_ENV_ROOT:-$base/linux-proot}"
mode_root=0
if test "${1:-}" = --root; then
    mode_root=1
    shift
fi
if test "${GALIAIS_PROOT_FAKE_ROOT:-0}" = "1" || test "${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-}}" = "root"; then
    mode_root=1
fi
test "$#" -gt 0
test -x "$nlib/libproot.so"
test -x "$nlib/libproot-loader.so"
test -f "$nlib/libbin_node.so"
test -f "$root/.galiais-ready"

run_user="${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}"
case "$run_user" in
    ''|root|*/*|.*|*[!A-Za-z0-9._-]*) run_user="agent" ;;
esac
mkdir -p "$cache/proot-tmp" "$base/ap" "$root/opt/galiais-native" "$root/opt/solbraid-profiles" "$root/home/$run_user/workspace"

resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
mkdir -p "$resources"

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

if test "$env_id" != "default"; then
    mkdir -p "$root/opt/galiais-codex/android"
    write_musl_aware_wrapper "$resources/node" "/opt/galiais-native/libbin_node.so"
    test -f "$nlib/libbin_rg.so" && write_musl_aware_wrapper "$resources/rg" "/opt/galiais-native/libbin_rg.so"
    cat > "$resources/solbraid" <<'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"
EOF
    chmod 755 "$resources/solbraid"
fi

export LD_LIBRARY_PATH="$nlib"
export PROOT_LOADER="$nlib/libproot-loader.so"
export PROOT_LOADER_32="$nlib/libproot-loader32.so"
export PROOT_TMP_DIR="$cache/proot-tmp"
export TMPDIR="$cache/proot-tmp"
if test "${GALIAIS_PROOT_NO_SECCOMP:-0}" = "1" || test "${PROOT_NO_SECCOMP:-0}" = "1" || { [ "$(getprop ro.build.version.sdk)" = 28 ] && [ "$(uname -m)" = x86_64 ]; }; then
    export PROOT_NO_SECCOMP=1
fi
ca_cert="${GALIAIS_CA_CERT_FILE:-/etc/ssl/certs/ca-certificates.crt}"
if ! test -f "$root$ca_cert" && test -f "$root/etc/pki/tls/certs/ca-bundle.crt"; then
    ca_cert="/etc/pki/tls/certs/ca-bundle.crt"
fi
env_bin="/usr/bin/env"
test -x "$root$env_bin" || env_bin="/bin/env"

if test -n "${GALIAIS_USER_ENV_FILE:-}" && test -f "$GALIAIS_USER_ENV_FILE"; then
    while IFS= read -r _kv || test -n "${_kv:-}"; do
        case "$_kv" in
            [A-Za-z_]*=*) set -- "$_kv" "$@" ;;
        esac
    done < "$GALIAIS_USER_ENV_FILE"
fi

# Bundled Node 26 links libatomic.so.1 from the installer tools payload.
if test "$mode_root" = 1; then
    set -- -w / "$env_bin" -i HOME=/root PATH=/opt/galiais-codex/usr/lib/chatgpt/resources:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 SSL_CERT_FILE="$ca_cert" LD_LIBRARY_PATH="/opt/galiais-install-tools/current/node-libs" GALIAIS_RUNTIME_MODE=proot GALIAIS_ENV_ID="$env_id" GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" GALIAIS_RUNTIME_GENERATION="$runtime_generation" HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" "$@"
    set -- -0 "$@"
else
    run_home="/home/$run_user"
    set -- -w "$run_home/workspace" "$env_bin" -i HOME="$run_home" USER="$run_user" LOGNAME="$run_user" PATH="/opt/galiais-codex/usr/lib/chatgpt/resources:$run_home/.local/bin:$run_home/.galiais/npm-global/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" LANG=C.UTF-8 SSL_CERT_FILE="$ca_cert" LD_LIBRARY_PATH="/opt/galiais-install-tools/current/node-libs" GALIAIS_RUNTIME_MODE=proot GALIAIS_ENV_ID="$env_id" GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" GALIAIS_RUNTIME_GENERATION="$runtime_generation" HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" "$@"
    set -- -i 60000:60000 "$@"
fi

# 挂载统一托管的克隆 Agent 分身目录、OCI 暂存目录、运行脚本及可选 musl glibc 兼容层与用户自定义挂载
set -- -b "$base/ap:/opt/solbraid-profiles" "$@"
if test "$env_id" = "default"; then
    mkdir -p "$base/lx-stage" "$root/opt/solbraid-oci-stage" "$root/opt/galiais-codex/vm-runtime"
    test -d "$base/proot-archives" && test ! -L "$base/proot-archives" || { echo "PRoot 离线资源目录无效" >&2; exit 1; }
    set -- -b "$base/lx-stage:/opt/solbraid-oci-stage" -b "$base/proot-archives:/opt/galiais-codex/vm-runtime" "$@"
else
    test -d "$base/proot-guest" && test ! -L "$base/proot-guest" || { echo "PRoot CLI 资源目录无效" >&2; exit 1; }
    set -- -b "$base/proot-guest:/opt/galiais-codex/android" "$@"
fi
if test -d "$base/lx-glibc/lib" && { test "${GALIAIS_IS_MUSL:-0}" = "1" || ls "$root/lib/ld-musl-"* >/dev/null 2>&1 || ls "$root/usr/lib/ld-musl-"* >/dev/null 2>&1; }; then
    mkdir -p "$root/opt/galiais-glibc"
    set -- -b "$base/lx-glibc:/opt/galiais-glibc" "$@"
fi
if test -z "${GALIAIS_EXTRA_MOUNTS_FILE:-}" && test -f "$base/lx-mounts-${env_id}.list"; then
    GALIAIS_EXTRA_MOUNTS_FILE="$base/lx-mounts-${env_id}.list"
fi
if test -n "${GALIAIS_EXTRA_MOUNTS_FILE:-}"; then
    test -f "$GALIAIS_EXTRA_MOUNTS_FILE" || exit 1
    while IFS='|' read -r _m_src _m_dst _m_mode || test -n "${_m_src:-}"; do
        test "${_m_mode:-rw}" != ro || { echo "PRoot 不支持内核级只读挂载，请切换为读写或 Root 模式" >&2; exit 1; }
        test "$_m_mode" = rw || { echo "挂载模式无效" >&2; exit 1; }
        test -n "${_m_src:-}" && test -n "${_m_dst:-}" && test -e "$_m_src" || continue
        set -- -b "${_m_src}:${_m_dst}" "$@"
    done < "$GALIAIS_EXTRA_MOUNTS_FILE"
fi
proot_kernel="${GALIAIS_PROOT_KERNEL:-${GALIAIS_PROOT_KERNEL_RELEASE:-}}"
if test -n "$proot_kernel"; then
    set -- -k "$proot_kernel" "$@"
fi
if test "${GALIAIS_PROOT_KILL_ON_EXIT:-1}" = "1"; then
    set -- --kill-on-exit "$@"
fi
if test "${GALIAIS_PROOT_LINK2SYMLINK:-1}" != "0"; then
    set -- --link2symlink "$@"
fi
set -- -r "$root" -b /dev -b /proc -b /sys -b "$nlib:/opt/galiais-native" "$@"
if [ "$(uname -m)" = x86_64 ] && { [ "${GALIAIS_HOST_PAGE_SIZE:-4096}" -gt 4096 ] || [ "$(getprop ro.build.version.sdk)" = 28 ]; }; then
    export PROOT_FORCE_FOREIGN_BINARY=1
    set -- -q "$nlib/libbin_qemu_x86_64.so" "$@"
fi
exec "$nlib/libproot.so" "$@"
