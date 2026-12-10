#!/system/bin/sh
# 全离线 Root 环境极速装配脚本：直接关联内置原生二进制，零网络下载、零 apt-get。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
root="$base/linux"
source="$base/vm-runtime"
. "$source/engine-versions.sh"
test "$(id -u)" = 0
test -f "$root/.galiais-ready"
test -f "$base/native-lib.path"
IFS= read -r nlib < "$base/native-lib.path"
test -f "$nlib/libbin_codex.so" && test -f "$nlib/libbin_node.so" && test -f "$nlib/libpayload_npm.so"
test -f "$nlib/libbin_codex_code_mode_host.so"

uid=$(stat -c %u "$base")
mkdir -p "$root/home/agent/.galiais/vm" "$root/home/agent/workspace" "$root/opt/galiais-native" "$root/tmp"
chmod 1777 "$root/tmp"
if grep -q '^agent:' "$root/etc/passwd"; then
    sed -i "s|^agent:x:[0-9]*:[0-9]*:|agent:x:$uid:$uid:|" "$root/etc/passwd"
else
    printf 'agent:x:%s:%s:Agent:/home/agent:/bin/bash\n' "$uid" "$uid" >> "$root/etc/passwd"
fi
grep -q "^appdata:x:$uid:" "$root/etc/group" || printf 'appdata:x:%s:\n' "$uid" >> "$root/etc/group"
grep -q '^inet:' "$root/etc/group" || printf 'inet:x:3003:agent\n' >> "$root/etc/group"
printf '127.0.0.1 localhost\n::1 localhost\n' > "$root/etc/hosts"

echo "GALIAIS_PROGRESS 30 正在配置 Codex 和 Node.js"
resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
mkdir -p "$resources"
ln -sf /opt/galiais-native/libbin_node.so "$resources/node"
ln -sf /opt/galiais-native/libbin_rg.so "$resources/rg"
if ! test -f "$resources/lib/node_modules/npm/bin/npm-cli.js"; then
    tar -xzf "$nlib/libpayload_npm.so" -C "$resources"
fi
cat > "$resources/npm" << 'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/usr/lib/chatgpt/resources/lib/node_modules/npm/bin/npm-cli.js "$@"
EOF
chmod 755 "$resources/npm"
cat > "$resources/solbraid" << 'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"
EOF
chmod 755 "$resources/solbraid"
/system/bin/sh "$source/prepare-installer-tools.sh" "$root" "$nlib" "$source"

echo "GALIAIS_PROGRESS 85 正在配置本地运行服务"
plan="$root/opt/galiais-codex/official-plan-$PLAN_VERSION"
if ! test -d "$plan" || ! (cd "$plan" && sha256sum -c "$source/official-plan-files.sha256" >/dev/null 2>&1); then
    mkdir -p "$plan"
    tar -xzf "$source/$PLAN_ARCHIVE" -C "$plan"
    (cd "$plan" && sha256sum -c "$source/official-plan-files.sha256" >/dev/null)
fi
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
find "$root/opt/galiais-codex" ! -type l -exec chmod a+rX {} + 2>/dev/null || true

printf 'native-direct-v1\n' > "$root/home/agent/.galiais/vm/.provisioned"
chown -R "$uid:$uid" "$root/home/agent"
echo "GALIAIS_PROGRESS 100 运行环境配置完成"
