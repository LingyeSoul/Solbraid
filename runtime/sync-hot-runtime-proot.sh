#!/system/bin/sh
# 免 Root PRoot 模式下常驻守护进程热重连时原子同步最新平台脚本。
set -eu
umask 022
base="${GALIAIS_APP_FILES:-/data/user/0/com.galiais.agent/files}"
root="$base/linux-proot"
source="$base/vm-runtime"
mkdir -p "$root/opt/galiais-codex/android" "$root/opt/galiais-codex/usr/lib/chatgpt/resources"
solbraid_bin="$root/opt/galiais-codex/usr/lib/chatgpt/resources/solbraid"
printf '%s\n' '#!/bin/sh' 'exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"' > "$solbraid_bin.next"
if [ -f "$solbraid_bin" ] && [ -x "$solbraid_bin" ] && cmp -s "$solbraid_bin.next" "$solbraid_bin" 2>/dev/null; then
    rm -f "$solbraid_bin.next"
else
    chmod 755 "$solbraid_bin.next"
    mv "$solbraid_bin.next" "$solbraid_bin"
fi
changed=0
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    dst="$root/opt/galiais-codex/android/$name"
    if [ -f "$dst" ] && cmp -s "$source/$name" "$dst" 2>/dev/null; then
        continue
    fi
    cp "$source/$name" "$dst.next"
    case "$name" in *.sh) chmod 755 "$dst.next" ;; *) chmod 644 "$dst.next" ;; esac
    mv "$dst.next" "$dst"
    changed=1
done < "$source/guest-runtime.list"
if [ "$changed" = 1 ]; then
    find "$root/opt/galiais-codex/android" ! -type l -exec chmod a+rX {} + 2>/dev/null || true
fi
