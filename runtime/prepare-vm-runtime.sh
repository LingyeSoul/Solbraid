#!/system/bin/sh
# 全离线 Root 环境极速装配脚本：直接关联内置原生二进制，零网络下载、零 apt-get。
set -eu
# Shared by Root and PRoot. The guest sees a relative link to one complete generation.
prepare_npm_payload() (
    action=$1 root=$2 archive=$3 prepared=${4:-}
    [ ! -L "$root" ]
    cd "$root"
    for part in opt galiais-codex usr lib chatgpt resources lib node_modules; do
        [ ! -L "$part" ]
        mkdir -p "$part"
        cd "$part"
    done
    {
        flock -x 9 9<&9
        if [ ! -e npm ] && [ ! -L npm ] && [ -d .npm-legacy ]; then
            mv .npm-legacy npm
        fi
        digest=$(sha256sum < "$archive")
        digest=${digest%% *}
        npm_marker() {
            manifest_digest=$(sha256sum < "$1/.npm-files.sha256") || return 1
            printf '%s %s\n' "$digest" "${manifest_digest%% *}"
        }
        if [ -f npm/.npm-payload.sha256 ] && [ -s npm/.npm-files.sha256 ] &&
            [ "$(cat npm/.npm-payload.sha256)" = "$(npm_marker npm)" ] &&
            [ -s npm/bin/npm-cli.js ] &&
            (cd npm && sha256sum -c .npm-files.sha256 >/dev/null 2>&1); then
            exit 0
        fi
        [ "$action" != --check-npm ] || exit 3

        generation=$(mktemp -d .npm-generation.XXXXXXXX)
        trap 'if [ "$(readlink npm 2>/dev/null)" != "$generation/tree" ]; then rm -rf "$generation"; fi' EXIT
        if [ -n "$prepared" ]; then
            mv "$prepared" "$generation/tree"
        else
            tar -xzf "$archive" -C "$generation"
            mv "$generation/lib/node_modules/npm" "$generation/tree"
        fi
        (
            cd "$generation/tree"
            test -s bin/npm-cli.js && test -s package.json || exit 1
            find . \( -type f -o -type l \) -exec sha256sum {} + > ../files.sha256
            test -s ../files.sha256
            mv ../files.sha256 .npm-files.sha256
            npm_marker . > .npm-payload.sha256
        )
        chmod 755 "$generation" "$generation/tree"
        ln -s "$generation/tree" "$generation/npm"

        # Migrate the legacy real directory once. Keep it recoverable through publication.
        if [ -d npm ] && [ ! -L npm ]; then mv npm .npm-legacy; fi
        if ! mv -f "$generation/npm" ./; then
            if [ ! -e npm ] && [ -d .npm-legacy ]; then mv .npm-legacy npm; fi
            exit 1
        fi
        for obsolete in .npm-generation.???????? .npm-legacy; do
            [ "$obsolete" = "$generation" ] || rm -rf "$obsolete"
        done
    } 9<.
)

case "${1:-}" in
    --prepare-npm|--check-npm) prepare_npm_payload "$@"; exit ;;
esac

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
test -f "$nlib/libbin_node.so" && test -f "$nlib/libpayload_npm.so"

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

echo "GALIAIS_PROGRESS 30 正在配置 Node.js"
resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
mkdir -p "$resources"
ln -sf /opt/galiais-native/libbin_node.so "$resources/node"
ln -sf /opt/galiais-native/libbin_rg.so "$resources/rg"
ln -sf /opt/galiais-native/libbin_antigravity.so "$resources/agy"
prepare_npm_payload --prepare-npm "$root" "$nlib/libpayload_npm.so"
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
