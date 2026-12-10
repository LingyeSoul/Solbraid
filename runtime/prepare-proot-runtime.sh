#!/system/bin/sh
# 全离线免 Root (PRoot) 环境极速装配脚本：直接关联内置原生二进制，零网络下载、零 apt-get。
set -eu
umask 022
base="${GALIAIS_APP_FILES:-/data/user/0/com.galiais.agent/files}"
nlib="${GALIAIS_NATIVE_LIB:?missing GALIAIS_NATIVE_LIB}"
root="$base/linux-proot"
source="$base/vm-runtime"
. "$source/engine-versions.sh"
test -f "$root/.galiais-ready"
test -f "$nlib/libbin_codex.so" && test -f "$nlib/libbin_node.so" && test -f "$nlib/libpayload_npm.so"
test -f "$nlib/libbin_codex_code_mode_host.so"

mkdir -p "$root/home/agent/.galiais/vm" "$root/home/agent/workspace" "$root/opt/galiais-native" "$root/tmp"
chmod 1777 "$root/tmp"
printf '127.0.0.1 localhost\n::1 localhost\n' > "$root/etc/hosts"

echo "GALIAIS_PROGRESS 30 正在配置 Codex 和 Node.js"
resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
mkdir -p "$resources"
rm -f "$resources/codex" "$resources/codex-code-mode-host" 2>/dev/null || true
: > "$resources/codex"
ln -sf /opt/galiais-native/libbin_codex_code_mode_host.so "$resources/codex-code-mode-host"
ln -sf /opt/galiais-native/libbin_node.so "$resources/node"
ln -sf /opt/galiais-native/libbin_rg.so "$resources/rg"
if ! test -f "$resources/lib/node_modules/npm/bin/npm-cli.js"; then
    tar -xzf "$nlib/libpayload_npm.so" -C "$resources"
fi
printf '%s\n' '#!/bin/sh' 'exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/usr/lib/chatgpt/resources/lib/node_modules/npm/bin/npm-cli.js "$@"' > "$resources/npm"
chmod 755 "$resources/npm"
printf '%s\n' '#!/bin/sh' 'exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"' > "$resources/solbraid"
chmod 755 "$resources/solbraid"
/system/bin/sh "$source/prepare-installer-tools.sh" "$root" "$nlib" "$source"

echo "GALIAIS_PROGRESS 85 正在配置本地运行服务"
plan="$root/opt/galiais-codex/official-plan-$PLAN_VERSION"
(cd "$plan" && sha256sum -c "$source/official-plan-files.sha256" >/dev/null)
skills="$root/home/agent/.agents/skills"
mkdir -p "$skills"
if test -e "$skills/openai-plan" || test -L "$skills/openai-plan"; then
    case "$(readlink "$skills/openai-plan")" in /opt/galiais-codex/official-plan-*/skills/plan) ;; *) echo '技能目录已存在：openai-plan'; exit 1 ;; esac
fi
ln -sfn "/opt/galiais-codex/official-plan-$PLAN_VERSION/skills/plan" "$skills/openai-plan"
mkdir -p "$root/opt/galiais-codex/android"
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    cp "$source/$name" "$root/opt/galiais-codex/android/$name.next"
    case "$name" in *.sh) chmod 755 "$root/opt/galiais-codex/android/$name.next" ;; *) chmod 644 "$root/opt/galiais-codex/android/$name.next" ;; esac
    mv "$root/opt/galiais-codex/android/$name.next" "$root/opt/galiais-codex/android/$name"
done < "$source/guest-runtime.list"
# 跳过指向 /opt/galiais-native 的 PRoot 符号链接，避免 Android toybox chmod -R 跟随悬空链接报 Permission denied
find "$root/opt/galiais-codex" ! -type l -exec chmod a+rX {} + 2>/dev/null || true

printf 'native-direct-v1\n' > "$root/home/agent/.galiais/vm/.provisioned"
echo "GALIAIS_PROGRESS 100 运行环境配置完成"
