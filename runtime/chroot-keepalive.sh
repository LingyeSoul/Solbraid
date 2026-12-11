#!/system/bin/sh
# Solbraid Root chroot 系统级保活与低耗能治理中心（兼容 Android 9-16 / Magisk / KernelSU / APatch）
# 核心能力：
# 1) cgroup v2 / v1 全控制器逃逸（移出 uid_<app>/apps/background/frozen 组，免受 Android Freezer 冻结与划卡/killUid 连坐）；
# 2) 内核 oom_score_adj 保护（守护进程 -500 / 守卫 -800，抗 lmkd 内存查杀且绝不威胁 system_server）；
# 3) 事件驱动零轮询低耗能守卫（guard.ctl FIFO 阻塞等待，空闲 0% CPU / 0 唤醒 / 0 WakeLock 进入真深睡；
#    仅在杀后台熄屏且存在活跃 Agent 轮次时按需持有 /sys/power/wake_lock，任务结束或超时立即释放）；
# 4) Android 系统策略加固（Doze 白名单、netpolicy 后台网络豁免、AppOps、Standby Active、可选 PhantomProcessKiller 豁免）；
# 5) 可选 Magisk/KernelSU/APatch /data/adb/service.d 开机静默预热脚本安装/卸载。
set -eu

PKG="com.galiais.agent"
script_dir=$(cd "$(dirname "$0")" && pwd)
local_dir="/data/local"
host_dir="$local_dir/solbraid-keepalive"
base="${SOLBRAID_APP_FILES:-$(dirname "$script_dir")}"
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
root="$base/linux"
mux_dir="$root/home/agent/.galiais/mux"
fifo_path="$mux_dir/guard.ctl"
guard_pid_file="$base/chroot-guard.pid"
guard_meta_file="$base/chroot-guard.meta"
guard_ver_file="$base/chroot-guard.ver"
guard_state_file="$base/chroot-guard.state"
guard_log_file="$base/chroot-guard.log"
guard_lifecycle_lock="$base/.chroot-guard-lifecycle.lock"
revive_stamp_file="$base/chroot-revive.stamp"
revive_fail_file="$base/chroot-revive.fail"
revive_lock_dir="$base/.chroot-revive.lock"
stop_stamp_file="$base/chroot-intentional-stop.stamp"
target_state_file="$base/runtime-target.state"
phantom_backup="$base/phantom-policy.backup"
boot_circuit_file="$base/boot-circuit.stamp"
hardening_disabled_file="$base/system-hardening.disabled"
adb_dir="/data/adb"
boot_dir="$adb_dir/service.d"
boot_script="$boot_dir/99-solbraid-chroot.sh"
modules_dir="$adb_dir/modules"
modules_update_dir="$adb_dir/modules_update"
sys_mod_dir="$modules_dir/solbraid_systemize"
sys_mod_update_dir="$modules_update_dir/solbraid_systemize"
sys_wl_mounted="/system/etc/sysconfig/solbraid-whitelist.xml"
wake_lock_file="/sys/power/wake_lock"
wake_unlock_file="/sys/power/wake_unlock"
wlock_name="solbraid_chroot_turn"

app_uid=$(stat -c %u "$base" 2>/dev/null || echo 0)
case "$app_uid" in ''|*[!0-9]*) app_uid=0 ;; esac
user_id=$((app_uid / 100000))

# 防变砖硬边界：严禁触碰任何只读系统分区或挂载 OverlayFS 模块，所有状态仅限应用沙盒目录与 /data/adb/service.d 单文件脚本
verify_zero_brick_invariants() {
    case "$base" in
        /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) return 0 ;;
        *) echo '{"ok":false,"error":"安全拦截：仅允许在应用私有目录内写入保活状态"}' >&2; exit 1 ;;
    esac
}

# 低内存安全水位保护：当整机 MemAvailable < 350MB 时自动将工作进程 OOM 保护从 -500 放宽至 -100，绝不与 system_server 争抢保命内存
resolve_safe_daemon_oom_score() {
    desired="${1:--500}"
    [ "$desired" -lt -800 ] && desired=-800
    avail_kb=0
    if [ -r /proc/meminfo ]; then
        while read -r _mk _mv _mr; do
            case "$_mk" in MemAvailable:) avail_kb="${_mv:-0}"; break ;; esac
        done < /proc/meminfo
    fi
    case "$avail_kb" in ''|*[!0-9]*) avail_kb=0 ;; esac
    if [ "$avail_kb" -gt 0 ] && [ "$avail_kb" -lt 358400 ] && [ "$desired" -lt -100 ]; then
        printf '%s' "-100"
    else
        printf '%s' "$desired"
    fi
}

json_escape() {
    printf '%s' "$1" | tr '\r\n\t' '   ' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# 检测 cgroup v2 统一层级是否接管 cpu / cpuset 控制器（避免误迁宿主进程破坏 AMS 前后台核调度）
v2_has_cpu_controllers() {
    [ -r /sys/fs/cgroup/cgroup.controllers ] || return 1
    _ctrls=$(cat /sys/fs/cgroup/cgroup.controllers 2>/dev/null || true)
    case " $_ctrls " in
        *" cpu "*|*" cpuset "*) return 0 ;;
        *) return 1 ;;
    esac
}

# 将指定 PID 迁出 Android 应用冻结组（严格低耗能分组，严禁将后台守护塞入 top-app / 超大核）：
# - profile="host"：Android UI 宿主进程仅逃逸独立 freezer/memcg，绝不劫持 AMS 在 v1/v2 下的 cpuctl/cpuset 前后台降级；
# - profile="daemon"（默认）：chroot 后台守护逃逸 freezer，并显式落入 system-background/background 能效核组（禁用超大核与 top-app 权重）。
escape_pid_cgroups() {
    target_pid="$1"
    profile="${2:-daemon}"
    [ -n "$target_pid" ] && [ -d "/proc/$target_pid" ] || return 0
    # 1. Cgroup v2：严格区分宿主与守护，防止在 cpu/cpuset 统一层上把进程误提到根组
    if [ "$profile" = "daemon" ]; then
        _v2_moved=0
        for cg in \
            /sys/fs/cgroup/system-background/cgroup.procs \
            /sys/fs/cgroup/background/cgroup.procs \
            /sys/fs/cgroup/system/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    _v2_moved=1
                    break
                fi
            fi
        done
        if [ "$_v2_moved" = 0 ] && ! v2_has_cpu_controllers && [ -w /sys/fs/cgroup/cgroup.procs ]; then
            printf '%s\n' "$target_pid" > /sys/fs/cgroup/cgroup.procs 2>/dev/null || true
        fi
    else
        # host 进程仅当 v2 不接管 cpu/cpuset（纯 freezer/uid 冻结层）时才逃逸 v2 根组
        if ! v2_has_cpu_controllers; then
            for cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
                if [ -w "$cg" ]; then
                    if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                        break
                    fi
                fi
            done
        fi
    fi
    # 2. Cgroup v1 Freezer / Memory / Blkio 逃逸（防冻结与连坐）
    for cg in \
        /dev/freezer/cgroup.procs \
        /sys/fs/cgroup/freezer/cgroup.procs \
        /dev/memcg/cgroup.procs \
        /sys/fs/cgroup/memory/cgroup.procs \
        /dev/blkio/cgroup.procs; do
        if [ -w "$cg" ]; then
            printf '%s\n' "$target_pid" > "$cg" 2>/dev/null || true
        fi
    done
    # 3. 后台守护进程显式归入低耗能能效核与标准权重组（严禁写入 /dev/cpuctl/top-app 或全核 /dev/cpuset）；
    #    Android 宿主进程交由 AMS 按前后台焦点自动在 top-app <-> background 间切换。
    if [ "$profile" = "daemon" ]; then
        for cg in /dev/cpuctl/system-background/cgroup.procs /dev/cpuctl/background/cgroup.procs /dev/cpuctl/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    break
                fi
            fi
        done
        for cg in /dev/cpuset/system-background/cgroup.procs /dev/cpuset/background/cgroup.procs /dev/cpuset/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    break
                fi
            fi
        done
    fi
}

# 将编译期重型守护进程（GradleDaemon / KotlinCompileDaemon）显式降级为普通后台，避免继承 -500 OOM 与高权重常驻耗电
demote_build_daemons() {
    if command -v ps >/dev/null 2>&1; then
        _ps_build=$(ps -A -ww -o pid,args 2>/dev/null || ps -A -w -o pid,args 2>/dev/null || ps -A -o pid,args 2>/dev/null || ps -A -o PID,ARGS 2>/dev/null || true)
        [ -n "$_ps_build" ] || return 0
        printf '%s\n' "$_ps_build" | while IFS=' ' read -r _bpid _bargs; do
            case "$_bargs" in
                *GradleDaemon*|*KotlinCompileDaemon*)
                    case "$_bpid" in ''|*[!0-9]*) continue ;; esac
                    [ "$_bpid" -gt 1 ] || continue
                    set_pid_oom "$_bpid" 0
                    for _cg in /sys/fs/cgroup/background/cgroup.procs /sys/fs/cgroup/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    for _cg in /dev/cpuctl/background/cgroup.procs /dev/cpuctl/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    for _cg in /dev/cpuset/background/cgroup.procs /dev/cpuset/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    ;;
            esac
        done
    fi
}

set_pid_oom() {
    target_pid="$1"
    score="$2"
    [ -w "/proc/$target_pid/oom_score_adj" ] || return 0
    printf '%s\n' "$score" > "/proc/$target_pid/oom_score_adj" 2>/dev/null || true
}

# 安全读取单个进程 cmdline：严禁直接将 /proc/<pid>/cmdline 重定向给 Toybox tr
#（目标进程退出时 procfs read 返回错误可触发 Android Toybox tr 100% CPU 死循环）。
# 先经 dd 单次有界读取（上限 4KiB / count=1）写入匿名管道，再由 tr 转换 NUL，单次系统调用立即结束。
read_proc_cmdline() {
    _rpc_pid="$1"
    case "$_rpc_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_rpc_pid" -gt 1 ] && [ -r "/proc/$_rpc_pid/cmdline" ] || return 1
    _rpc_cmd=""
    if command -v dd >/dev/null 2>&1; then
        _rpc_cmd=$(dd if="/proc/$_rpc_pid/cmdline" bs=4096 count=1 2>/dev/null | tr '\000' ' ' || true)
    else
        _rpc_cmd=$(head -c 4096 "/proc/$_rpc_pid/cmdline" 2>/dev/null | tr '\000' ' ' || true)
    fi
    [ -n "$_rpc_cmd" ] || return 1
    printf '%s' "$_rpc_cmd"
    return 0
}

# 安全检验指定 PID 的 environ 是否精确包含某键值对（经 dd 有界管道，绝不将 /proc/*/environ 直接喂给 tr）
proc_has_env_exact() {
    _phe_pid="$1"
    _phe_kv="$2"
    case "$_phe_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_phe_pid" -gt 1 ] && [ -r "/proc/$_phe_pid/environ" ] || return 1
    if command -v dd >/dev/null 2>&1; then
        dd if="/proc/$_phe_pid/environ" bs=65536 count=1 2>/dev/null | tr '\000' '\n' | grep -qFx "$_phe_kv"
    else
        grep -a -qF "$_phe_kv" "/proc/$_phe_pid/environ" 2>/dev/null
    fi
}

# 纯 POSIX 读取 /proc/<pid>/stat 身份四元组：state pgid sid starttime（无 heredoc / 无外部派生）
read_proc_stat_identity() {
    _psi_pid="$1"
    case "$_psi_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ -r "/proc/$_psi_pid/stat" ] || return 1
    _psi_raw=""
    IFS= read -r _psi_raw < "/proc/$_psi_pid/stat" 2>/dev/null || true
    [ -n "$_psi_raw" ] || return 1
    _psi_rest="${_psi_raw##*) }"
    set -f
    _psi_old_ifs="${IFS:- }"
    IFS=' '
    set -- $_psi_rest
    _psi_state="${1:-}"
    _psi_pgid="${3:-}"
    _psi_sid="${4:-}"
    _psi_start=""
    if [ $# -ge 20 ]; then
        shift 19
        _psi_start="${1:-}"
    fi
    IFS="$_psi_old_ifs"
    set +f
    case "$_psi_pgid" in ''|*[!0-9]*) return 1 ;; esac
    case "$_psi_sid" in ''|*[!0-9]*) return 1 ;; esac
    case "$_psi_start" in ''|*[!0-9]*) _psi_start="0" ;; esac
    printf '%s %s %s %s' "$_psi_state" "$_psi_pgid" "$_psi_sid" "$_psi_start"
    return 0
}

# 判定进程是否仍处于存活运行态（排除 Z 僵尸态，且若给出预期 starttime 则防止 PID 复用误判）
is_pid_running_same_instance() {
    _ipr_pid="$1"
    _ipr_want_start="${2:-}"
    case "$_ipr_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_ipr_pid" -gt 1 ] || return 1
    _ipr_id=$(read_proc_stat_identity "$_ipr_pid" || true)
    if [ -n "$_ipr_id" ]; then
        set -f
        _ipr_old_ifs="${IFS:- }"
        IFS=' '
        set -- $_ipr_id
        _ipr_st="${1:-}"
        _ipr_start="${4:-}"
        IFS="$_ipr_old_ifs"
        set +f
        case "$_ipr_st" in Z|X|x) return 1 ;; esac
        if [ -n "$_ipr_want_start" ] && [ "$_ipr_want_start" != "0" ] && [ "$_ipr_start" != "$_ipr_want_start" ]; then
            return 1
        fi
        return 0
    fi
    # 非 Linux /proc 模拟夹具回退（仅当 /proc/<pid> 目录也不存在时借助 kill -0）
    [ ! -d "/proc/$_ipr_pid" ] && kill -0 "$_ipr_pid" 2>/dev/null
}

# 严格判定命令行是否为本脚本的 --guard-loop 实例（按独立参数词匹配，拒绝松散子串误命中）
is_guard_cmdline() {
    _igc_cmd="$1"
    [ -n "$_igc_cmd" ] || return 1
    _igc_has_script=0
    _igc_has_flag=0
    set -f
    _igc_old_ifs="${IFS:- }"
    IFS=' '
    for _igc_tok in $_igc_cmd; do
        case "$_igc_tok" in
            */chroot-keepalive.sh|chroot-keepalive.sh) _igc_has_script=1 ;;
            --guard-loop) _igc_has_flag=1 ;;
        esac
    done
    IFS="$_igc_old_ifs"
    set +f
    [ "$_igc_has_script" = 1 ] && [ "$_igc_has_flag" = 1 ]
}

# 纯 POSIX 读取纯数字 PID 文件（无外部子进程派生）
read_pid_file() {
    _rpf_path="$1"
    [ -r "$_rpf_path" ] || return 1
    _rpf_raw=""
    IFS= read -r _rpf_raw < "$_rpf_path" 2>/dev/null || true
    _rpf_raw="${_rpf_raw#"${_rpf_raw%%[! 	]*}"}"
    _rpf_raw="${_rpf_raw%%[!0-9]*}"
    case "$_rpf_raw" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_rpf_raw" -gt 1 ] || return 1
    printf '%s' "$_rpf_raw"
}

# 纯 POSIX 读取有符号整数 proc 文件（如 oom_score_adj，避免派生 cat | tr）
read_proc_int() {
    _rpi_path="$1"
    _rpi_def="${2:-0}"
    [ -r "$_rpi_path" ] || { printf '%s' "$_rpi_def"; return 0; }
    _rpi_raw=""
    IFS= read -r _rpi_raw < "$_rpi_path" 2>/dev/null || true
    case "$_rpi_raw" in
        -[0-9]*)
            _rpi_tail="${_rpi_raw#-}"
            case "$_rpi_tail" in ''|*[!0-9]*) printf '%s' "$_rpi_def" ;; *) printf '%s' "$_rpi_raw" ;; esac
            ;;
        [0-9]*)
            case "$_rpi_raw" in *[!0-9]*) printf '%s' "$_rpi_def" ;; *) printf '%s' "$_rpi_raw" ;; esac
            ;;
        *)
            printf '%s' "$_rpi_def"
            ;;
    esac
}

# 读取当前脚本自身 PGID（无 heredoc / 无外部派生），避免清理守卫时误伤当前会话进程组
read_self_pgid() {
    _sp_id=$(read_proc_stat_identity "$$" || true)
    [ -n "$_sp_id" ] || return 1
    set -f
    _sp_old_ifs="${IFS:- }"
    IFS=' '
    set -- $_sp_id
    _sp_pgid="${2:-}"
    IFS="$_sp_old_ifs"
    set +f
    case "$_sp_pgid" in ''|*[!0-9]*) return 1 ;; esac
    printf '%s' "$_sp_pgid"
}

# 原子目录锁（带所有者 PID+starttime 存活核验，绝不按固定秒数强抢活锁）
acquire_dir_lock() {
    _adl_dir="$1"
    _adl_max_ds="${2:-0}"
    _adl_self_start="0"
    _adl_sid=$(read_proc_stat_identity "$$" || true)
    if [ -n "$_adl_sid" ]; then
        set -f; _adl_oifs="${IFS:- }"; IFS=' '; set -- $_adl_sid; _adl_self_start="${4:-0}"; IFS="$_adl_oifs"; set +f
    fi
    _adl_i=0
    while true; do
        if mkdir "$_adl_dir" 2>/dev/null; then
            printf '%s %s\n' "$$" "$_adl_self_start" > "$_adl_dir/owner" 2>/dev/null || true
            return 0
        fi
        # 检查持锁者是否已死亡；仅在确认持锁者已退出（或无 owner 文件超过 3 秒）时回收陈旧锁
        _adl_stale=0
        if [ -r "$_adl_dir/owner" ]; then
            _adl_line=""
            IFS= read -r _adl_line < "$_adl_dir/owner" 2>/dev/null || true
            set -f; _adl_oifs="${IFS:- }"; IFS=' '; set -- $_adl_line; _adl_opid="${1:-}"; _adl_ost="${2:-}"; IFS="$_adl_oifs"; set +f
            if [ -n "$_adl_opid" ]; then
                if ! is_pid_running_same_instance "$_adl_opid" "$_adl_ost"; then
                    _adl_stale=1
                fi
            else
                _adl_stale=1
            fi
        else
            _adl_mt=$(stat -c %Y "$_adl_dir" 2>/dev/null || echo 0)
            _adl_now=$(date +%s 2>/dev/null || echo 0)
            if [ "$_adl_now" -gt 0 ] && [ "$_adl_mt" -gt 0 ] && [ $((_adl_now - _adl_mt)) -ge 3 ]; then
                _adl_stale=1
            fi
        fi
        if [ "$_adl_stale" = 1 ]; then
            rm -f "$_adl_dir/owner" 2>/dev/null || true
            rmdir "$_adl_dir" 2>/dev/null || true
            continue
        fi
        if [ "$_adl_i" -ge "$_adl_max_ds" ]; then
            return 1
        fi
        sleep 0.1 2>/dev/null || sleep 1
        _adl_i=$((_adl_i + 1))
    done
}

release_dir_lock() {
    _rdl_dir="$1"
    [ -d "$_rdl_dir" ] || return 0
    if [ -r "$_rdl_dir/owner" ]; then
        _rdl_line=""
        IFS= read -r _rdl_line < "$_rdl_dir/owner" 2>/dev/null || true
        set -f; _rdl_oifs="${IFS:- }"; IFS=' '; set -- $_rdl_line; _rdl_opid="${1:-}"; IFS="$_rdl_oifs"; set +f
        [ "$_rdl_opid" = "$$" ] || return 0
    fi
    rm -f "$_rdl_dir/owner" 2>/dev/null || true
    rmdir "$_rdl_dir" 2>/dev/null || true
}

# 为可能阻塞的 Android 系统服务调用（am / cmd / dumpsys）施加硬超时（TERM + 2s 后强制 KILL）；
# 若缺少 timeout 工具则明确返回 127，绝不静默退化为无界阻塞调用。
run_bounded() {
    _rb_sec="$1"
    shift
    if ! command -v timeout >/dev/null 2>&1; then
        return 127
    fi
    if timeout -k 2 "$_rb_sec" "$@"; then
        return 0
    else
        _rb_rc=$?
        # 仅在极老版本 timeout 不识别 -k 参数（通常退出 125 且无法运行 -k 1 1 true）时回退至 -s KILL
        if [ "$_rb_rc" -eq 125 ] && ! timeout -k 1 1 true >/dev/null 2>&1; then
            timeout -s KILL "$_rb_sec" "$@"
            return $?
        fi
        return "$_rb_rc"
    fi
}

is_our_runtime_pid() {
    target_pid="$1"
    case "$target_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$target_pid" -gt 1 ] || return 1
    cmd=$(read_proc_cmdline "$target_pid" || true)
    [ -n "$cmd" ] || return 1
    case "$cmd" in
        *guest-mux.mjs*|*claude-host.mjs*|*provider-gateway.mjs*|*agent-hub.mjs*|*/chatgpt/resources/node*|*/chatgpt/resources/agy*|*/chatgpt/resources/claude*|*chroot-keepalive.sh*|*libbin_claude*|*libbin_node*|*libbin_antigravity*)
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

find_android_app_pid() {
    _pids=$(pidof "$PKG" 2>/dev/null || true)
    for _p in $_pids; do
        case "$_p" in ''|*[!0-9]*) continue ;; esac
        if [ "$_p" -gt 1 ] && [ -d "/proc/$_p" ]; then
            printf '%s' "$_p"
            return 0
        fi
    done
    # 兜底使用单次 ps 快照精确匹配包名，严禁逐一遍历全机 proc cmdline 派生数百个 tr 进程
    if command -v ps >/dev/null 2>&1; then
        _ps_apps=$(ps -A -ww -o pid,args 2>/dev/null || ps -A -w -o pid,args 2>/dev/null || ps -A -o pid,args 2>/dev/null || ps -A -o PID,ARGS 2>/dev/null || true)
        if [ -n "$_ps_apps" ]; then
            _found=$(printf '%s\n' "$_ps_apps" | while IFS=' ' read -r _p _cmd; do
                case "$_p" in ''|*[!0-9]*) continue ;; esac
                [ "$_p" -gt 1 ] || continue
                _first="${_cmd%% *}"
                _rest="${_cmd#"$_first"}"
                case "$_first" in
                    "$PKG")
                        case "$_rest" in
                            *[!" "]*) continue ;;
                        esac
                        if [ -d "/proc/$_p" ]; then
                            printf '%s' "$_p"
                            break
                        fi
                        ;;
                esac
            done)
            if [ -n "$_found" ]; then
                printf '%s' "$_found"
                return 0
            fi
        fi
    fi
    return 1
}

# 无挂载系统服务级宿主提权：将 Android 宿主进程 com.galiais.agent 提升至 SYSTEM_SERVICE 级 OOM(-700) 并仅逃逸 Freezer，
# 保留 AMS 原生 cpuctl/cpuset 调度（前台自动大核、后台自动回落能效核）
harden_android_app_process() {
    apid=$(find_android_app_pid || true)
    [ -n "$apid" ] && [ -d "/proc/$apid" ] || return 0
    escape_pid_cgroups "$apid" host
    set_pid_oom "$apid" -700
}

harden_pid_and_children() {
    root_pid="$1"
    raw_score="${2:--500}"
    score=$(resolve_safe_daemon_oom_score "$raw_score")
    is_our_runtime_pid "$root_pid" || return 0
    escape_pid_cgroups "$root_pid" daemon
    set_pid_oom "$root_pid" "$score"
    # 递归加固第 1 层子进程与第 2 层孙进程（覆盖 guest-mux -> agent-hub -> agy acp 及 guest-mux -> claude-host -> claude）
    # 注意：Linux /proc/<pid>/task/<tid>/children 无末尾换行，read 遇 EOF 会返回非零但已写入变量，不能用 `|| continue` 丢弃！
    children_found=0
    level1_pids=""
    for ch_f in "/proc/$root_pid"/task/*/children; do
        [ -r "$ch_f" ] || continue
        children_found=1
        _kids=""
        IFS= read -r _kids < "$ch_f" 2>/dev/null || true
        [ -n "$_kids" ] || continue
        for cpid in $_kids; do
            if [ -n "$cpid" ] && [ "$cpid" != "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                escape_pid_cgroups "$cpid" daemon
                set_pid_oom "$cpid" "$score"
                level1_pids="$level1_pids $cpid"
            fi
        done
    done
    for l1 in $level1_pids; do
        for gch_f in "/proc/$l1"/task/*/children; do
            [ -r "$gch_f" ] || continue
            _gkids=""
            IFS= read -r _gkids < "$gch_f" 2>/dev/null || true
            [ -n "$_gkids" ] || continue
            for gpid in $_gkids; do
                if [ -n "$gpid" ] && [ "$gpid" != "$l1" ] && is_our_runtime_pid "$gpid"; then
                    escape_pid_cgroups "$gpid" daemon
                    set_pid_oom "$gpid" "$score"
                fi
            done
        done
    done
    # 多数安卓内核未开启 CONFIG_PROC_CHILDREN：用单次 ps 快照替代双重全机 /proc/*/stat Shell 遍历，降低守卫 CPU 耗电 ~95%
    if [ "$children_found" = 0 ]; then
        _ps_snapshot=""
        if command -v ps >/dev/null 2>&1; then
            _ps_snapshot=$(ps -A -o pid,ppid 2>/dev/null || ps -A -o PID,PPID 2>/dev/null || true)
        fi
        if [ -n "$_ps_snapshot" ]; then
            _nl='
'
            _old_ifs="$IFS"
            IFS="$_nl"
            for _row in $_ps_snapshot; do
                IFS="$_old_ifs"
                set -- $_row
                cpid="${1:-}"
                ppid="${2:-}"
                if [ "$ppid" = "$root_pid" ] && [ "$cpid" != "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                    escape_pid_cgroups "$cpid" daemon
                    set_pid_oom "$cpid" "$score"
                    level1_pids="$level1_pids $cpid"
                fi
                IFS="$_nl"
            done
            if [ -n "$level1_pids" ]; then
                for _row in $_ps_snapshot; do
                    IFS="$_old_ifs"
                    set -- $_row
                    gpid="${1:-}"
                    ppid="${2:-}"
                    case " $level1_pids " in
                        *" $ppid "*)
                            if [ "$gpid" != "$ppid" ] && is_our_runtime_pid "$gpid"; then
                                escape_pid_cgroups "$gpid" daemon
                                set_pid_oom "$gpid" "$score"
                            fi
                            ;;
                    esac
                    IFS="$_nl"
                done
            fi
            IFS="$_old_ifs"
        fi
    fi
}

harden_host_only() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    [ ! -f "$hardening_disabled_file" ] || { printf '{"ok":true,"hardened":false}\n'; return 0; }
    harden_android_app_process
    printf '{"ok":true,"hardened":true}\n'
}

harden_all_daemons() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -f "$hardening_disabled_file" 2>/dev/null || true
    harden_android_app_process
    hardened=0
    for ch in gateway codex claude agent-hub; do
        pf="$mux_dir/$ch.pid"
        [ -r "$pf" ] || continue
        pid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            harden_pid_and_children "$pid" -500
            hardened=$((hardened + 1))
        fi
    done
    # 顺带加固正在运行的 guard 自身，并确保编译守护进程（Gradle/Kotlin）不继承 -500 高权重
    if [ -r "$guard_pid_file" ]; then
        gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$gpid" ] && kill -0 "$gpid" 2>/dev/null; then
            escape_pid_cgroups "$gpid" daemon
            set_pid_oom "$gpid" -800
        fi
    fi
    demote_build_daemons
    printf '{"ok":true,"hardenedCount":%s}\n' "$hardened"
}

script_fingerprint() {
    if command -v cksum >/dev/null 2>&1; then
        cksum "$0" 2>/dev/null | cut -d' ' -f1-2 || true
    else
        wc -c < "$0" 2>/dev/null | tr -dc '0-9' || echo 0
    fi
}

has_any_live_mux_daemon() {
    for _ch in gateway codex claude agent-hub; do
        _pf="$mux_dir/$_ch.pid"
        [ -r "$_pf" ] || continue
        _p=$(cat "$_pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$_p" ] && kill -0 "$_p" 2>/dev/null && is_our_runtime_pid "$_p"; then
            return 0
        fi
    done
    return 1
}

revive_app_service_if_needed() {
    _rev_mode="${1:-immediate}"
    [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || return 0
    if [ -r "$target_state_file" ]; then
        _ts=$(tr -d '\r\n ' < "$target_state_file" 2>/dev/null || true)
        case "$_ts" in
            stopped|standby) return 0 ;;
        esac
    fi
    apid=$(find_android_app_pid || true)
    if [ -n "$apid" ] && [ -d "/proc/$apid" ]; then
        escape_pid_cgroups "$apid" host
        set_pid_oom "$apid" -700
    fi
    # 原子目录锁（带所有者存活核验，绝不按固定秒数强抢仍在执行的复活 worker）
    acquire_dir_lock "$revive_lock_dir" 0 || return 0
    now_rev=$(date +%s 2>/dev/null || echo 0)
    prev_rev=0
    if [ -r "$revive_stamp_file" ]; then
        prev_rev=$(read_proc_int "$revive_stamp_file" 0)
    fi
    fail_cnt=0
    if [ -r "$revive_fail_file" ]; then
        fail_cnt=$(read_proc_int "$revive_fail_file" 0)
    fi
    # 动态节流：
    # - lease 周期巡检且宿主已存活时节流 120s（避免每 30s 反复唤醒 system_server / VmRuntimeService）；
    # - 失败时退避 15s -> 30s -> 60s；
    # - immediate（划卡断连/新任务启动）保持 8s 快速恢复。
    _min_gap=8
    if [ "$_rev_mode" = "lease" ] && [ -n "$apid" ] && [ -d "/proc/$apid" ]; then
        _min_gap=120
    elif [ "$fail_cnt" -ge 3 ]; then
        _min_gap=60
    elif [ "$fail_cnt" -eq 2 ]; then
        _min_gap=30
    elif [ "$fail_cnt" -eq 1 ]; then
        _min_gap=15
    fi
    if [ "$now_rev" -gt 0 ] && [ "$prev_rev" -gt 0 ] && [ $((now_rev - prev_rev)) -lt "$_min_gap" ]; then
        release_dir_lock "$revive_lock_dir"
        return 0
    fi
    # 先给予 30 秒临时白名单，确保 Android 12-16 允许无前台 Activity 时静默拉起前台服务；
    # 所有系统 Binder 调用均施加硬超时（TERM + KILL 升级）。
    run_bounded 6 cmd deviceidle tempwhitelist -d 30000 -u "$user_id" "$PKG" >/dev/null 2>&1 || true
    _am_ok=0
    for _try in 1 2; do
        if run_bounded 8 am start-foreground-service --user "$user_id" \
            -f 0x00000020 \
            -n "$PKG/com.galiais.agent.VmRuntimeService" \
            -a "com.galiais.agent.START_RUNTIME" \
            --es "mode" "root" >/dev/null 2>&1; then
            _am_ok=1
            break
        fi
        [ "$_try" = 1 ] && sleep 1
    done
    printf '%s\n' "$now_rev" > "$revive_stamp_file.tmp.$$" 2>/dev/null || true
    mv -f "$revive_stamp_file.tmp.$$" "$revive_stamp_file" 2>/dev/null || true
    if [ "$_am_ok" = 1 ]; then
        rm -f "$revive_fail_file" 2>/dev/null || true
    else
        _nf=$((fail_cnt + 1))
        [ "$_nf" -gt 5 ] && _nf=5
        printf '%s\n' "$_nf" > "$revive_fail_file.tmp.$$" 2>/dev/null || true
        mv -f "$revive_fail_file.tmp.$$" "$revive_fail_file" 2>/dev/null || true
    fi
    release_dir_lock "$revive_lock_dir"
}

# 申请带内核自动超时（默认 90s，上限 120s）的内核 WakeLock：
# 使用十进制字符串拼接纳秒避免 Android mksh 32 位算术溢出（90*10^9 会溢出为负数），
# 且严禁回退为无超时裸锁名，杜绝守卫遭 SIGKILL 后永久遗留 WakeLock 耗电。
acquire_kernel_wakelock() {
    [ -w "$wake_lock_file" ] || return 1
    wl_sec="${1:-90}"
    case "$wl_sec" in ''|*[!0-9]*) wl_sec=90 ;; esac
    while true; do
        case "$wl_sec" in
            0[0-9]*) wl_sec="${wl_sec#0}" ;;
            *) break ;;
        esac
    done
    [ -n "$wl_sec" ] || wl_sec=90
    [ "$wl_sec" -lt 30 ] && wl_sec=30
    [ "$wl_sec" -gt 120 ] && wl_sec=120
    wl_ns="${wl_sec}000000000"
    printf '%s %s\n' "$wlock_name" "$wl_ns" > "$wake_lock_file" 2>/dev/null || return 1
    return 0
}

release_kernel_wakelock() {
    [ -w "$wake_unlock_file" ] || return 0
    printf '%s\n' "$wlock_name" > "$wake_unlock_file" 2>/dev/null || true
}

# 读取内核实际持锁表交叉校验（可读时返回 0=已持锁 / 1=未持锁；不可读时返回 2）
kernel_wakelock_is_held() {
    [ -r "$wake_lock_file" ] || return 2
    _kw_raw=""
    IFS= read -r _kw_raw < "$wake_lock_file" 2>/dev/null || true
    case " $_kw_raw " in
        *" $wlock_name "*) return 0 ;;
        *) return 1 ;;
    esac
}

write_guard_state() {
    wl="$1"
    active="$2"
    expires="$3"
    now=$(date +%s 2>/dev/null || echo 0)
    _st_tmp="$guard_state_file.tmp.$$"
    printf '{"pid":%s,"wakelockHeld":%s,"activeChannels":"%s","expiresAt":%s,"updatedAt":%s}\n' \
        "$$" "$wl" "$(json_escape "$active")" "$expires" "$now" > "$_st_tmp" 2>/dev/null || true
    chmod 644 "$_st_tmp" 2>/dev/null || true
    mv -f "$_st_tmp" "$guard_state_file" 2>/dev/null || true
}

write_guard_meta() {
    _gm_pid="$1"
    _gm_pgid="$2"
    _gm_sid="$3"
    _gm_start="$4"
    _gm_excl="$5"
    _gm_tok="$6"
    _gm_tmp="$guard_meta_file.tmp.$$"
    printf '%s %s %s %s %s %s\n' "$_gm_pid" "$_gm_pgid" "$_gm_sid" "$_gm_start" "$_gm_excl" "$_gm_tok" > "$_gm_tmp" 2>/dev/null || true
    chmod 644 "$_gm_tmp" 2>/dev/null || true
    mv -f "$_gm_tmp" "$guard_meta_file" 2>/dev/null || true
}

ensure_fifo() {
    mkdir -p "$mux_dir" 2>/dev/null || true
    if [ -e "$fifo_path" ] && [ ! -p "$fifo_path" ]; then
        rm -f "$fifo_path" 2>/dev/null || true
    fi
    if [ ! -p "$fifo_path" ]; then
        mkfifo "$fifo_path" 2>/dev/null || mknod "$fifo_path" p 2>/dev/null || true
    fi
    if [ -p "$fifo_path" ]; then
        if [ "$app_uid" -ge 10000 ]; then
            chown "$app_uid:$app_uid" "$fifo_path" 2>/dev/null || true
            chown "$app_uid:$app_uid" "$mux_dir" 2>/dev/null || true
        fi
        chmod 660 "$fifo_path" 2>/dev/null || true
    fi
}

is_guard_pid_alive() {
    _igp_pid="$1"
    [ -n "$_igp_pid" ] && [ "$_igp_pid" -gt 1 ] || return 1
    is_pid_running_same_instance "$_igp_pid" || return 1
    _igp_cmd=$(read_proc_cmdline "$_igp_pid" || true)
    is_guard_cmdline "$_igp_cmd"
}

guard_is_alive() {
    gpid=$(read_pid_file "$guard_pid_file" || true)
    is_guard_pid_alive "$gpid"
}

run_guard_loop() {
    [ "$(id -u)" = 0 ] || exit 1
    escape_pid_cgroups "$$"
    set_pid_oom "$$" -800
    ensure_fifo
    [ -p "$fifo_path" ] || exit 1

    # 采集自身真实会话身份与实例 token（通过唯一 tmp.$$ 原子发布，避免并发启动互相踩踏）
    _self_pg="0"; _self_sid="0"; _self_start="0"; _self_excl="0"
    _self_id=$(read_proc_stat_identity "$$" || true)
    if [ -n "$_self_id" ]; then
        set -f; _oifs="${IFS:- }"; IFS=' '; set -- $_self_id
        _self_pg="${2:-0}"; _self_sid="${3:-0}"; _self_start="${4:-0}"
        IFS="$_oifs"; set +f
    fi
    if [ "$_self_pg" = "$$" ] && [ "$_self_sid" = "$$" ]; then
        _self_excl="1"
    fi
    if [ -z "${SOLBRAID_GUARD_TOKEN:-}" ]; then
        SOLBRAID_GUARD_TOKEN="sg-$(date +%s 2>/dev/null || echo 0)-$$"
        export SOLBRAID_GUARD_TOKEN
    fi
    write_guard_meta "$$" "$_self_pg" "$_self_sid" "$_self_start" "$_self_excl" "$SOLBRAID_GUARD_TOKEN"
    _pid_tmp="$guard_pid_file.tmp.$$"
    printf '%s\n' "$$" > "$_pid_tmp"
    chmod 644 "$_pid_tmp" 2>/dev/null || true
    mv -f "$_pid_tmp" "$guard_pid_file"
    _ver_tmp="$guard_ver_file.tmp.$$"
    printf '%s\n' "$(script_fingerprint)" > "$_ver_tmp" 2>/dev/null || true
    mv -f "$_ver_tmp" "$guard_ver_file" 2>/dev/null || true

    # 启动即清理可能因前任守卫被 SIGKILL 遗留的同名内核 WakeLock，确保初始状态绝对干净
    release_kernel_wakelock
    wl_held=0
    active_list=""
    expires_at=0
    revive_worker_pid=""
    write_guard_state "false" "" 0

    # 父循环级复活 worker 合并调度：同一时间最多 1 个在途复活子壳，已结束则及时 wait 回收
    spawn_revive_worker() {
        _srw_kind="${1:-lease}"
        if [ -n "$revive_worker_pid" ]; then
            if is_pid_running_same_instance "$revive_worker_pid"; then
                return 0
            fi
            wait "$revive_worker_pid" 2>/dev/null || true
            revive_worker_pid=""
        fi
        case "$_srw_kind" in
            turn)
                (
                    revive_app_service_if_needed immediate
                    sleep 0.4 2>/dev/null || sleep 1
                    [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                    has_any_live_mux_daemon || exit 0
                    revive_app_service_if_needed immediate
                ) >/dev/null 2>&1 &
                ;;
            detach)
                (
                    sleep 0.25 2>/dev/null || sleep 1
                    [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                    has_any_live_mux_daemon || exit 0
                    revive_app_service_if_needed immediate
                    sleep 0.75 2>/dev/null || sleep 1
                    [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                    has_any_live_mux_daemon || exit 0
                    revive_app_service_if_needed immediate
                ) >/dev/null 2>&1 &
                ;;
            *)
                (
                    revive_app_service_if_needed lease
                ) >/dev/null 2>&1 &
                ;;
        esac
        revive_worker_pid="$!"
    }

    cleanup_guard() {
        trap - TERM INT HUP EXIT
        # 仅在当前仍为所有权守卫时才清理共享状态与释放内核锁，绝不误删新任守卫的状态或锁
        cur=$(read_pid_file "$guard_pid_file" || true)
        if [ -z "$cur" ] || [ "$cur" = "$$" ]; then
            release_kernel_wakelock
            rm -f "$guard_state_file" "$guard_state_file.tmp.$$" "$guard_pid_file" "$guard_pid_file.tmp.$$" "$guard_ver_file.tmp.$$" "$guard_meta_file.tmp.$$" 2>/dev/null || true
        else
            rm -f "$guard_state_file.tmp.$$" "$guard_pid_file.tmp.$$" "$guard_ver_file.tmp.$$" "$guard_meta_file.tmp.$$" 2>/dev/null || true
        fi
        # 停止在途复活 worker；若自身为独占 setsid 会话组长，则 TERM -> 等待 0.5s -> 强制 KILL 残余同组子进程
        if [ -n "$revive_worker_pid" ]; then
            kill -TERM "$revive_worker_pid" 2>/dev/null || true
        fi
        if [ "$_self_excl" = "1" ]; then
            trap '' TERM
            kill -TERM -- "-$$" 2>/dev/null || kill -TERM "-$$" 2>/dev/null || true
            _cwi=0
            while [ "$_cwi" -lt 5 ]; do
                if [ -n "$revive_worker_pid" ] && is_pid_running_same_instance "$revive_worker_pid"; then
                    sleep 0.1 2>/dev/null || sleep 1
                    _cwi=$((_cwi + 1))
                else
                    break
                fi
            done
            if [ -n "$revive_worker_pid" ] && is_pid_running_same_instance "$revive_worker_pid"; then
                kill -KILL "$revive_worker_pid" 2>/dev/null || true
            fi
            # 对同组内除自身外的任何残余成员补发 SIGKILL
            if command -v ps >/dev/null 2>&1; then
                _cg_ps=$(ps -A -o pid,pgid 2>/dev/null || ps -A -o PID,PGID 2>/dev/null || true)
                if [ -n "$_cg_ps" ]; then
                    printf '%s\n' "$_cg_ps" | while IFS=' ' read -r _cp _cpg; do
                        case "$_cp" in ''|*[!0-9]*) continue ;; esac
                        [ "$_cpg" = "$$" ] && [ "$_cp" != "$$" ] && kill -KILL "$_cp" 2>/dev/null || true
                    done
                fi
            fi
        elif [ -n "$revive_worker_pid" ]; then
            sleep 0.2 2>/dev/null || true
            is_pid_running_same_instance "$revive_worker_pid" && kill -KILL "$revive_worker_pid" 2>/dev/null || true
        fi
        exit 0
    }
    trap cleanup_guard TERM INT HUP EXIT

    # 以读写模式打开 FIFO，防止无写端时 read 立即 EOF 造成空转；空闲时 100% 阻塞在内核 read() 系统调用，零 CPU 零唤醒。
    exec 3<>"$fifo_path"

    while true; do
        cmd=""
        arg1=""
        arg2=""
        if [ "$wl_held" = 1 ]; then
            # 仅在持有内核 WakeLock 时启用 30 秒安全租约检测，防止通道意外崩溃导致 WakeLock 泄漏
            if ! IFS=' ' read -t 30 -r cmd arg1 arg2 _ <&3 2>/dev/null; then
                now=$(date +%s 2>/dev/null || echo 0)
                # 校验活跃列表中的通道进程是否仍存活，过滤已退出的通道
                still_active=""
                for ch in $active_list; do
                    cpid=$(read_pid_file "$mux_dir/$ch.pid" || true)
                    if [ -n "$cpid" ] && is_pid_running_same_instance "$cpid"; then
                        still_active="$still_active $ch"
                    fi
                done
                active_list=$(printf '%s' "$still_active" | sed 's/^ *//; s/ *$//')
                if [ -z "$active_list" ] || { [ "$now" -gt 0 ] && [ "$expires_at" -gt 0 ] && [ "$now" -ge "$expires_at" ]; }; then
                    release_kernel_wakelock
                    wl_held=0
                    active_list=""
                    expires_at=0
                    write_guard_state "false" "" 0
                else
                    # 仅在活跃租约有效时续期有限内核 timeout（90s），保证任务持续但守卫崩溃后自动超时释放；
                    # 通过单在途 worker 合并异步巡检，不阻塞 FIFO 循环
                    if ! acquire_kernel_wakelock 90 >/dev/null 2>&1; then
                        wl_held=0
                    fi
                    spawn_revive_worker lease
                fi
                continue
            fi
        else
            # 空闲深睡态：无限阻塞等待事件，0 Hz 轮询，不阻止 SoC 进入深度挂起
            if ! IFS=' ' read -r cmd arg1 arg2 _ <&3 2>/dev/null; then
                sleep 1
                continue
            fi
        fi

        case "$cmd" in
            TURN_START)
                case "$arg1" in gateway|codex|claude|agent-hub) ;; *) continue ;; esac
                ttl="${arg2:-1800}"
                case "$ttl" in ''|*[!0-9]*) ttl=1800 ;; esac
                [ "$ttl" -lt 60 ] && ttl=60
                [ "$ttl" -gt 7200 ] && ttl=7200
                case " $active_list " in
                    *" $arg1 "*) ;;
                    *) active_list=$(printf '%s %s' "$active_list" "$arg1" | sed 's/^ *//; s/ *$//') ;;
                esac
                now=$(date +%s 2>/dev/null || echo 0)
                expires_at=$((now + ttl))
                if acquire_kernel_wakelock 90; then
                    wl_held=1
                fi
                # 顺带加固该通道，确保任务期间绝不落入后台限流或被冻结；若宿主刚被划卡清理则通过单在途 worker 异步补拉
                if [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ]; then
                    spawn_revive_worker turn
                    cpid=$(read_pid_file "$mux_dir/$arg1.pid" || true)
                    [ -n "$cpid" ] && harden_pid_and_children "$cpid" -500
                fi
                write_guard_state "$([ "$wl_held" = 1 ] && echo true || echo false)" "$active_list" "$expires_at"
                ;;
            CLIENT_DETACHED)
                if [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ]; then
                    spawn_revive_worker detach
                fi
                ;;
            TURN_END)
                case "$arg1" in
                    all)
                        active_list=""
                        ;;
                    gateway|codex|claude|agent-hub)
                        next_list=""
                        for ch in $active_list; do
                            [ "$ch" = "$arg1" ] || next_list="$next_list $ch"
                        done
                        active_list=$(printf '%s' "$next_list" | sed 's/^ *//; s/ *$//')
                        ;;
                    *) continue ;;
                esac
                if [ -z "$active_list" ]; then
                    release_kernel_wakelock
                    wl_held=0
                    expires_at=0
                    write_guard_state "false" "" 0
                else
                    write_guard_state "$([ "$wl_held" = 1 ] && echo true || echo false)" "$active_list" "$expires_at"
                fi
                ;;
            HARDEN)
                if [ ! -f "$hardening_disabled_file" ]; then
                    harden_android_app_process
                    if [ -n "$arg1" ]; then
                        harden_pid_and_children "$arg1" -500
                    else
                        harden_all_daemons >/dev/null 2>&1 || true
                    fi
                fi
                ;;
            STOP)
                cleanup_guard
                ;;
        esac
    done
}

stop_guard_process_only() {
    # 读取自身 PGID/SID；若无法确定自身 PGID，保守禁止任何进程组组杀，绝不冒误杀风险
    _my_pgid=""
    _my_sid=""
    _allow_group_kill=0
    _my_id=$(read_proc_stat_identity "$$" || true)
    if [ -n "$_my_id" ]; then
        set -f; _oifs="${IFS:- }"; IFS=' '; set -- $_my_id
        _my_pgid="${2:-}"; _my_sid="${3:-}"
        IFS="$_oifs"; set +f
        case "$_my_pgid" in
            ''|*[!0-9]*) _my_pgid="" ;;
            *) [ "$_my_pgid" -gt 1 ] && _allow_group_kill=1 ;;
        esac
    fi

    # 读取持久化守卫元数据（即便组长先退出形成 PPID=1 孤儿，仍可借持久化独占 PGID + SOLBRAID_GUARD_TOKEN 核验并回收）
    _meta_pid=""; _meta_pgid=""; _meta_sid=""; _meta_start=""; _meta_excl="0"; _meta_tok=""
    if [ -r "$guard_meta_file" ]; then
        _mline=""
        IFS= read -r _mline < "$guard_meta_file" 2>/dev/null || true
        set -f; _oifs="${IFS:- }"; IFS=' '; set -- $_mline
        _meta_pid="${1:-}"; _meta_pgid="${2:-}"; _meta_sid="${3:-}"; _meta_start="${4:-}"; _meta_excl="${5:-0}"; _meta_tok="${6:-}"
        IFS="$_oifs"; set +f
    fi

    _target_pids=""
    _target_entries=""
    _exclusive_pgids=""

    _record_target_pid() {
        _rtp_p="$1"
        case "$_rtp_p" in ''|*[!0-9]*) return 0 ;; esac
        [ "$_rtp_p" -gt 1 ] && [ "$_rtp_p" != "$$" ] || return 0
        case "$_target_pids" in
            *" $_rtp_p "*) return 0 ;;
        esac
        _rtp_st="0"
        _rtp_id=$(read_proc_stat_identity "$_rtp_p" || true)
        if [ -n "$_rtp_id" ]; then
            set -f; _roifs="${IFS:- }"; IFS=' '; set -- $_rtp_id; _rtp_st="${4:-0}"; IFS="$_roifs"; set +f
        fi
        _target_pids="${_target_pids:- }$_rtp_p "
        _target_entries="${_target_entries:- }$_rtp_p:$_rtp_st "
    }

    _record_exclusive_pgid() {
        _rep_pg="$1"
        [ "$_allow_group_kill" = 1 ] || return 0
        case "$_rep_pg" in ''|*[!0-9]*) return 0 ;; esac
        [ "$_rep_pg" -gt 1 ] && [ "$_rep_pg" != "$_my_pgid" ] && [ "$_rep_pg" != "$$" ] || return 0
        if [ -n "$_my_sid" ] && [ "$_rep_pg" = "$_my_sid" ]; then
            return 0
        fi
        case "$_exclusive_pgids" in
            *" $_rep_pg "*) return 0 ;;
            *) _exclusive_pgids="${_exclusive_pgids:- }$_rep_pg " ;;
        esac
    }

    # 检查 PID 文件记录的守卫实例（仅在验证其为独占 setsid 会话组长时才记录独占组）
    _rec_gpid=$(read_pid_file "$guard_pid_file" || true)
    if [ -n "$_rec_gpid" ] && [ "$_rec_gpid" != "$$" ] && is_guard_pid_alive "$_rec_gpid"; then
        _record_target_pid "$_rec_gpid"
        _gid=$(read_proc_stat_identity "$_rec_gpid" || true)
        if [ -n "$_gid" ]; then
            set -f; _oifs="${IFS:- }"; IFS=' '; set -- $_gid
            _gpg="${2:-}"; _gsid="${3:-}"
            IFS="$_oifs"; set +f
            if [ "$_gpg" = "$_rec_gpid" ] && [ "$_gsid" = "$_rec_gpid" ]; then
                _record_exclusive_pgid "$_gpg"
            fi
        fi
    fi

    # 单次宽行 ps 快照扫描全部遗留的 --guard-loop 进程、持久化独占组孤儿及其完整后代树：
    # 1) 共享组（如与 RootFsDaemon 同组，PGID != guard PID）绝不执行组杀，仅清理守卫本身及已验证后代；
    # 2) 组长先死形成的孤儿（PPID=1），通过持久化 meta 的独占 PGID + SOLBRAID_GUARD_TOKEN 核验后精准回收；
    # 3) 后代展开直至不动点（无 6 层上限截断）。
    if command -v ps >/dev/null 2>&1; then
        _ps_guard=$(ps -A -ww -o pid,ppid,pgid,args 2>/dev/null || ps -A -w -o pid,ppid,pgid,args 2>/dev/null || ps -A -o pid,ppid,pgid,args 2>/dev/null || ps -A -o PID,PPID,PGID,ARGS 2>/dev/null || true)
        if [ -n "$_ps_guard" ]; then
            _nl='
'
            set -f
            _old_ifs="${IFS:- }"
            IFS="$_nl"
            # 第 1 遍：定位所有已验证的 --guard-loop 存活实例，以及属于已持久化独占组且携带实例 token 的孤儿进程
            for _row in $_ps_guard; do
                IFS=' '
                set -- $_row
                _p="${1:-}"
                _pp="${2:-}"
                _pg="${3:-}"
                if [ $# -ge 3 ]; then
                    shift 3
                    _args="$*"
                else
                    _args=""
                fi
                IFS="$_nl"
                case "$_p" in ''|*[!0-9]*) continue ;; esac
                [ "$_p" -gt 1 ] && [ "$_p" != "$$" ] || continue

                _is_guard=0
                if is_guard_cmdline "$_args"; then
                    _is_guard=1
                else
                    case "$_args" in
                        *com.galiais.agent/files/vm-runtime*|*chroot-keepalive*)
                            _full_cmd=$(read_proc_cmdline "$_p" || true)
                            is_guard_cmdline "$_full_cmd" && _is_guard=1
                            ;;
                    esac
                fi

                if [ "$_is_guard" = 1 ]; then
                    _record_target_pid "$_p"
                    # 仅当此守卫被证明为独占 setsid 会话组长（PGID == PID 且 SID == PID）时才允许接纳组杀；
                    # 若在测试/无 proc stat 环境下，仅当 PGID == PID 且无异源组长时才接纳。
                    _p_id=$(read_proc_stat_identity "$_p" || true)
                    if [ -n "$_p_id" ]; then
                        IFS=' '; set -- $_p_id; _p_pg="${2:-}"; _p_sid="${3:-}"; IFS="$_nl"
                        if [ "$_p_pg" = "$_p" ] && [ "$_p_sid" = "$_p" ]; then
                            _record_exclusive_pgid "$_p_pg"
                        fi
                    elif [ "$_pg" = "$_p" ]; then
                        _record_exclusive_pgid "$_pg"
                    fi
                    continue
                fi

                # 组长先死形成的孤儿回收：仅对匹配持久化独占 PGID 且 environ 持有本实例 SOLBRAID_GUARD_TOKEN 的成员生效
                if [ "$_meta_excl" = "1" ] && [ -n "$_meta_pgid" ] && [ -n "$_meta_tok" ] && [ "$_pg" = "$_meta_pgid" ]; then
                    if proc_has_env_exact "$_p" "SOLBRAID_GUARD_TOKEN=$_meta_tok"; then
                        _record_target_pid "$_p"
                        _record_exclusive_pgid "$_meta_pgid"
                    fi
                fi
            done

            # 若某个独占 PGID 组内检测到既非守卫又非其后代、且 PID == PGID 的外部组长，立即从独占组撤销（双保险防误杀）
            if [ -n "$_exclusive_pgids" ]; then
                _verified_pgids=""
                for _cand_pg in $_exclusive_pgids; do
                    _has_foreign_leader=0
                    for _row in $_ps_guard; do
                        IFS=' '; set -- $_row; _p="${1:-}"; _pg="${3:-}"; IFS="$_nl"
                        if [ "$_p" = "$_cand_pg" ] && [ "$_pg" = "$_cand_pg" ]; then
                            case "$_target_pids" in
                                *" $_p "*) ;;
                                *) _has_foreign_leader=1; break ;;
                            esac
                        fi
                    done
                    if [ "$_has_foreign_leader" = 0 ]; then
                        _verified_pgids="${_verified_pgids:- }$_cand_pg "
                    fi
                done
                _exclusive_pgids="$_verified_pgids"
            fi

            # 第 2 遍：按 PPID 链及已验证独占 PGID 迭代展开直至不动点（上限 64 轮防病态环）
            _depth=0
            while [ "$_depth" -lt 64 ] && [ -n "$_target_pids$_exclusive_pgids" ]; do
                _added=0
                for _row in $_ps_guard; do
                    IFS=' '
                    set -- $_row
                    _p="${1:-}"
                    _pp="${2:-}"
                    _pg="${3:-}"
                    IFS="$_nl"
                    case "$_p" in ''|*[!0-9]*) continue ;; esac
                    [ "$_p" -gt 1 ] && [ "$_p" != "$$" ] || continue
                    case "$_target_pids" in
                        *" $_p "*) continue ;;
                    esac
                    _match=0
                    case "$_target_pids" in
                        *" $_pp "*) _match=1 ;;
                    esac
                    if [ "$_match" = 0 ] && [ -n "$_exclusive_pgids" ]; then
                        case "$_exclusive_pgids" in
                            *" $_pg "*) _match=1 ;;
                        esac
                    fi
                    if [ "$_match" = 1 ]; then
                        _record_target_pid "$_p"
                        _added=1
                    fi
                done
                [ "$_added" = 0 ] && break
                _depth=$((_depth + 1))
            done
            IFS="$_old_ifs"
            set +f
        fi
    fi

    # 1) 先向已验证独占守卫进程组及所有目标进程发送 SIGTERM（逐 PID 二次核验 starttime 防 PID 复用）
    for _pg in $_exclusive_pgids; do
        kill -TERM -- "-$_pg" 2>/dev/null || kill -TERM "-$_pg" 2>/dev/null || true
    done
    for _ent in $_target_entries; do
        _tp="${_ent%%:*}"
        _tst="${_ent#*:}"
        if is_pid_running_same_instance "$_tp" "$_tst"; then
            kill -TERM "$_tp" 2>/dev/null || true
        fi
    done

    # 2) 最多等待 1.5 秒让守卫与子进程有序退出（排除 Z 僵尸态避免误等）
    if [ -n "$_target_entries$_exclusive_pgids" ]; then
        _wi=0
        while [ "$_wi" -lt 15 ]; do
            _still=0
            for _ent in $_target_entries; do
                _tp="${_ent%%:*}"
                _tst="${_ent#*:}"
                if is_pid_running_same_instance "$_tp" "$_tst"; then
                    _still=1
                    break
                fi
            done
            [ "$_still" = 0 ] && break
            sleep 0.1 2>/dev/null || sleep 1
            _wi=$((_wi + 1))
        done
    fi

    # 3) 对未退出的残余进程二次核验 starttime 后按独占进程组 + 单 PID 双保险 SIGKILL
    for _pg in $_exclusive_pgids; do
        kill -KILL -- "-$_pg" 2>/dev/null || kill -KILL "-$_pg" 2>/dev/null || true
    done
    for _ent in $_target_entries; do
        _tp="${_ent%%:*}"
        _tst="${_ent#*:}"
        if is_pid_running_same_instance "$_tp" "$_tst"; then
            kill -KILL "$_tp" 2>/dev/null || true
        fi
    done

    release_kernel_wakelock
    rm -f "$guard_pid_file" "$guard_meta_file" "$guard_ver_file" "$guard_state_file" "$guard_state_file.tmp" 2>/dev/null || true
    release_dir_lock "$revive_lock_dir"
}

start_power_guard() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    # 跨进程原子生命周期互斥锁，串行化并发 start/stop，彻底杜绝多 FIFO 读者竞态
    if ! acquire_dir_lock "$guard_lifecycle_lock" 50; then
        echo '{"ok":false,"error":"守卫启停正忙，请稍后重试"}' >&2
        exit 1
    fi
    rm -f "$stop_stamp_file" 2>/dev/null || true
    ensure_fifo
    want_ver=$(script_fingerprint)
    gpid=$(read_pid_file "$guard_pid_file" || true)
    if [ -n "$gpid" ] && is_guard_pid_alive "$gpid"; then
        cur_ver=""
        [ -r "$guard_ver_file" ] && cur_ver=$(cat "$guard_ver_file" 2>/dev/null | tr -d '\r\n' || true)
        if [ -n "$want_ver" ] && [ "$cur_ver" = "$want_ver" ]; then
            escape_pid_cgroups "$gpid"
            set_pid_oom "$gpid" -800
            release_dir_lock "$guard_lifecycle_lock"
            printf '{"ok":true,"alreadyRunning":true,"pid":%s}\n' "$gpid"
            return 0
        fi
    fi
    # 脚本已更新或旧守卫异常退出：先清干净旧守卫进程组及其所有遗留子进程，绝不写入用户主动停止标记
    stop_guard_process_only
    rm -f "$guard_pid_file" "$guard_meta_file" "$guard_ver_file" "$guard_state_file" 2>/dev/null || true
    _launch_tok="sg-$(date +%s 2>/dev/null || echo 0)-$$"
    if command -v setsid >/dev/null 2>&1; then
        SOLBRAID_GUARD_TOKEN="$_launch_tok" setsid /system/bin/sh "$0" --guard-loop </dev/null >/dev/null 2>>"$guard_log_file" &
    else
        SOLBRAID_GUARD_TOKEN="$_launch_tok" nohup /system/bin/sh "$0" --guard-loop </dev/null >/dev/null 2>>"$guard_log_file" &
    fi
    i=0
    while [ "$i" -lt 25 ]; do
        gpid=$(read_pid_file "$guard_pid_file" || true)
        if [ -n "$gpid" ] && is_guard_pid_alive "$gpid"; then
            release_dir_lock "$guard_lifecycle_lock"
            printf '{"ok":true,"started":true,"pid":%s}\n' "$gpid"
            return 0
        fi
        sleep 0.1 2>/dev/null || sleep 1
        i=$((i + 1))
    done
    release_dir_lock "$guard_lifecycle_lock"
    echo '{"ok":false,"error":"启动低耗能守卫超时"}' >&2
    exit 1
}

stop_power_guard() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    if ! acquire_dir_lock "$guard_lifecycle_lock" 50; then
        echo '{"ok":false,"error":"守卫启停正忙，请稍后重试"}' >&2
        exit 1
    fi
    if ! printf 'stopped\n' > "$stop_stamp_file"; then
        release_dir_lock "$guard_lifecycle_lock"
        echo '{"ok":false,"error":"写入停止标记失败"}' >&2
        exit 1
    fi
    stop_guard_process_only
    release_dir_lock "$guard_lifecycle_lock"
    printf '{"ok":true,"stopped":true}\n'
}

apply_system_policy() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -f "$hardening_disabled_file" 2>/dev/null || true
    phantom_mode="${1:-keep}"
    doze_ok=false
    sys_wl_ok=false
    net_ok=false
    appops_ok=false
    bucket_ok=false
    phantom_action="unchanged"

    if run_bounded 6 dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1; then
        doze_ok=true
    fi
    if run_bounded 6 cmd deviceidle sys-whitelist "+$PKG" >/dev/null 2>&1 || run_bounded 6 dumpsys deviceidle sys-whitelist "+$PKG" >/dev/null 2>&1; then
        sys_wl_ok=true
    fi
    if [ "$app_uid" -ge 10000 ] && run_bounded 6 cmd netpolicy add restrict-background-whitelist "$app_uid" >/dev/null 2>&1; then
        net_ok=true
    fi
    if run_bounded 6 cmd appops set --user "$user_id" "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1; then
        appops_ok=true
    fi
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_SUSPENSION allow >/dev/null 2>&1 || true
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow >/dev/null 2>&1 || true
    run_bounded 6 cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION allow >/dev/null 2>&1 || true
    if run_bounded 6 am set-standby-bucket --user "$user_id" "$PKG" active >/dev/null 2>&1; then
        bucket_ok=true
    fi
    harden_android_app_process

    case "$phantom_mode" in
        disable)
            if [ ! -f "$phantom_backup" ]; then
                _raw_max=$(run_bounded 6 device_config get activity_manager max_phantom_processes 2>/dev/null) || {
                    echo '读取原 max_phantom_processes 失败' >&2; return 1
                }
                _raw_mon=$(run_bounded 6 settings get global settings_enable_monitor_phantom_procs 2>/dev/null) || {
                    echo '读取原 settings_enable_monitor_phantom_procs 失败' >&2; return 1
                }
                old_max=$(printf '%s' "$_raw_max" | tr -d '\r\n ')
                old_monitor=$(printf '%s' "$_raw_mon" | tr -d '\r\n ')
                case "$old_max" in ''|null) old_max=null ;; *[!0-9]*) echo "无法读取原子进程上限($old_max)" >&2; return 1 ;; esac
                case "$old_monitor" in ''|null) old_monitor=null ;; true|false|1|0) ;; *) echo "无法读取原子进程监控状态($old_monitor)" >&2; return 1 ;; esac
                (umask 077; printf '%s\n%s\n' "$old_max" "$old_monitor" > "$phantom_backup.tmp")
                mv "$phantom_backup.tmp" "$phantom_backup"
            fi
            run_bounded 6 device_config put activity_manager max_phantom_processes 2147483647 >/dev/null || {
                echo '写入 max_phantom_processes 失败' >&2; return 1
            }
            run_bounded 6 settings put global settings_enable_monitor_phantom_procs false >/dev/null || {
                echo '写入 settings_enable_monitor_phantom_procs 失败' >&2; return 1
            }
            _cur_max=$(run_bounded 6 device_config get activity_manager max_phantom_processes 2>/dev/null | tr -d '\r\n ') || _cur_max=""
            _cur_mon=$(run_bounded 6 settings get global settings_enable_monitor_phantom_procs 2>/dev/null | tr -d '\r\n ') || _cur_mon=""
            [ "$_cur_max" = "2147483647" ] && [ "$_cur_mon" = "false" ] || {
                echo "子进程策略未生效（max=$_cur_max, monitor=$_cur_mon），已保留原设置备份" >&2; return 1
            }
            phantom_action="disabled"
            ;;
        restore)
            if [ -f "$phantom_backup" ]; then
                { IFS= read -r old_max || true; IFS= read -r old_monitor || true; } < "$phantom_backup"
                old_max=$(printf '%s' "$old_max" | tr -d '\r\n ')
                old_monitor=$(printf '%s' "$old_monitor" | tr -d '\r\n ')
                case "$old_max" in ''|null) old_max=null ;; *[!0-9]*) echo '子进程策略备份无效' >&2; return 1 ;; esac
                case "$old_monitor" in ''|null) old_monitor=null ;; true|false|1|0) ;; *) echo '子进程策略备份无效' >&2; return 1 ;; esac
                _cur_max_raw=$(run_bounded 6 device_config get activity_manager max_phantom_processes 2>/dev/null) || {
                    echo '无法读取当前子进程上限' >&2; return 1
                }
                _cur_mon_raw=$(run_bounded 6 settings get global settings_enable_monitor_phantom_procs 2>/dev/null) || {
                    echo '无法读取当前子进程监控状态' >&2; return 1
                }
                current_max=$(printf '%s' "$_cur_max_raw" | tr -d '\r\n ')
                current_monitor=$(printf '%s' "$_cur_mon_raw" | tr -d '\r\n ')
                case "$current_max" in ''|null) current_max=null ;; *[!0-9]*) echo '无法读取当前子进程上限' >&2; return 1 ;; esac
                case "$current_monitor" in ''|null) current_monitor=null ;; true|false|1|0) ;; *) echo '无法读取当前子进程监控状态' >&2; return 1 ;; esac
                # 仅撤销仍等于本应用所写值的设置，保留用户或系统后续调整。
                if [ "$current_max" = 2147483647 ]; then
                    if [ "$old_max" = null ]; then
                        run_bounded 6 device_config delete activity_manager max_phantom_processes >/dev/null || { echo '恢复子进程上限失败' >&2; return 1; }
                    else
                        run_bounded 6 device_config put activity_manager max_phantom_processes "$old_max" >/dev/null || { echo '恢复子进程上限失败' >&2; return 1; }
                    fi
                fi
                if [ "$current_monitor" = false ]; then
                    if [ "$old_monitor" = null ]; then
                        run_bounded 6 settings delete global settings_enable_monitor_phantom_procs >/dev/null || { echo '恢复子进程监控失败' >&2; return 1; }
                    else
                        run_bounded 6 settings put global settings_enable_monitor_phantom_procs "$old_monitor" >/dev/null || { echo '恢复子进程监控失败' >&2; return 1; }
                    fi
                fi
                rm -f "$phantom_backup"
                phantom_action="restored"
            fi
            ;;
    esac

    printf '{"ok":true,"dozeWhitelist":%s,"sysWhitelist":%s,"netPolicyWhitelist":%s,"appOps":%s,"standbyActive":%s,"phantom":"%s"}\n' \
        "$doze_ok" "$sys_wl_ok" "$net_ok" "$appops_ok" "$bucket_ok" "$phantom_action"
}

disable_system_hardening() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    printf 'disabled\n' > "$hardening_disabled_file" 2>/dev/null || true
    cmd deviceidle sys-whitelist "-$PKG" >/dev/null 2>&1 || dumpsys deviceidle sys-whitelist "-$PKG" >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_SUSPENSION default >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS default >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION default >/dev/null 2>&1 || true
    apid=$(find_android_app_pid || true)
    [ -n "$apid" ] && set_pid_oom "$apid" 0
    reverted=0
    for ch in gateway codex claude agent-hub; do
        pf="$mux_dir/$ch.pid"
        [ -r "$pf" ] || continue
        pid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            set_pid_oom "$pid" 0
            _rev_children_found=0
            _rev_l1=""
            for ch_f in "/proc/$pid"/task/*/children; do
                [ -r "$ch_f" ] || continue
                _rev_children_found=1
                _kids=""
                IFS= read -r _kids < "$ch_f" 2>/dev/null || true
                [ -n "$_kids" ] || continue
                for cpid in $_kids; do
                    if [ -n "$cpid" ]; then
                        set_pid_oom "$cpid" 0
                        _rev_l1="$_rev_l1 $cpid"
                    fi
                    for gch_f in "/proc/$cpid"/task/*/children; do
                        [ -r "$gch_f" ] || continue
                        _gkids=""
                        IFS= read -r _gkids < "$gch_f" 2>/dev/null || true
                        [ -n "$_gkids" ] || continue
                        for gpid in $_gkids; do
                            [ -n "$gpid" ] && set_pid_oom "$gpid" 0
                        done
                    done
                done
            done
            if [ "$_rev_children_found" = 0 ] && command -v ps >/dev/null 2>&1; then
                _rev_ps=$(ps -A -o pid,ppid 2>/dev/null || ps -A -o PID,PPID 2>/dev/null || true)
                if [ -n "$_rev_ps" ]; then
                    _nl='
'
                    _old_ifs="$IFS"
                    IFS="$_nl"
                    for _row in $_rev_ps; do
                        IFS="$_old_ifs"
                        set -- $_row
                        _cpid="${1:-}"
                        _ppid="${2:-}"
                        if [ "$_ppid" = "$pid" ] && [ "$_cpid" != "$pid" ] && is_our_runtime_pid "$_cpid"; then
                            set_pid_oom "$_cpid" 0
                            _rev_l1="$_rev_l1 $_cpid"
                        fi
                        IFS="$_nl"
                    done
                    if [ -n "$_rev_l1" ]; then
                        for _row in $_rev_ps; do
                            IFS="$_old_ifs"
                            set -- $_row
                            _gpid="${1:-}"
                            _gppid="${2:-}"
                            case " $_rev_l1 " in
                                *" $_gppid "*)
                                    [ "$_gpid" != "$_gppid" ] && is_our_runtime_pid "$_gpid" && set_pid_oom "$_gpid" 0
                                    ;;
                            esac
                            IFS="$_nl"
                        done
                    fi
                    IFS="$_old_ifs"
                fi
            fi
            reverted=$((reverted + 1))
        fi
    done
    printf '{"ok":true,"systemHardeningEnabled":false,"revertedCount":%s}\n' "$reverted"
}

trusted_dir() {
    [ -d "$1" ] && [ ! -L "$1" ] || return 1
    _td_uid=$(stat -c %u "$1" 2>/dev/null) || return 1
    _td_gid=$(stat -c %g "$1" 2>/dev/null) || return 1
    _td_mode=$(stat -c %a "$1" 2>/dev/null) || return 1
    [ "$_td_uid" = 0 ] || return 1
    case "$_td_mode" in ''|*[!0-7]*|*[2367]) return 1 ;; esac
    if [ "$_td_gid" != 0 ]; then
        case "$_td_mode" in *[2367]?) return 1 ;; esac
    fi
    return 0
}

verify_host_entries() {
    trusted_dir "$local_dir" || { echo "不可信的 $local_dir 目录（$(stat -c '%u:%g:%a' "$local_dir" 2>/dev/null || echo missing)）" >&2; return 1; }
    trusted_dir "$host_dir" || { echo "不可信的 $host_dir 目录（$(stat -c '%u:%g:%a' "$host_dir" 2>/dev/null || echo missing)）" >&2; return 1; }
    if [ "$script_dir" != "$host_dir" ]; then
        echo "脚本执行目录异常（$script_dir != $host_dir）" >&2
        return 1
    fi
    for entry in "$host_dir/chroot-keepalive.sh" "$host_dir/run-linux.sh"; do
        if [ ! -f "$entry" ] || [ -L "$entry" ]; then
            echo "宿主脚本缺失或为符号链接：$entry" >&2
            return 1
        fi
        _vhe_stat=$(stat -c %u:%g:%a "$entry" 2>/dev/null || echo missing)
        case "$_vhe_stat" in
            0:0:700|0:0:0700) ;;
            *)
                echo "宿主脚本权限异常：$entry（$_vhe_stat）" >&2
                return 1
                ;;
        esac
    done
}

migrate_boot_entries() {
    _need_boot=0
    _need_mod=0
    if [ -f "$boot_script" ] && ! grep -qF -- '--verify-boot-health' "$boot_script" 2>/dev/null; then
        _need_boot=1
    fi
    for module in "$sys_mod_dir" "$sys_mod_update_dir"; do
        service="$module/service.sh"
        if [ -f "$service" ] && grep -qF '/vm-runtime/' "$service" 2>/dev/null; then
            _need_mod=1
        fi
    done
    [ "$_need_boot" = 1 ] || [ "$_need_mod" = 1 ] || return 0
    trusted_dir "$adb_dir" || { echo "不可信的 $adb_dir 目录（$(stat -c '%u:%g:%a' "$adb_dir" 2>/dev/null || echo missing)）" >&2; return 1; }
    if [ "$_need_boot" = 1 ]; then
        install_boot_script migrate >/dev/null || return 1
    fi
    for module in "$sys_mod_dir" "$sys_mod_update_dir"; do
        service="$module/service.sh"
        [ -f "$service" ] && grep -qF '/vm-runtime/' "$service" 2>/dev/null || continue
        trusted_dir "$(dirname "$module")" && trusted_dir "$module" && verify_host_entries || {
            echo "不可信的系统模块目录：$module（$(stat -c '%u:%g:%a' "$module" 2>/dev/null || echo missing)）" >&2
            return 1
        }
        tmp_service=$(mktemp "$module/.service.XXXXXXXX") || return 1
        emit_module_service > "$tmp_service" && chmod 700 "$tmp_service" && mv -f "$tmp_service" "$service" || return 1
    done
    return 0
}

emit_module_service() {
    cat <<EOF
#!/system/bin/sh
export SOLBRAID_APP_FILES="$base"
# Solbraid Systemless 模块开机初始化脚本（在确认 boot_completed=1 后执行开机策略；无法阻止当次挂载）
MODDIR="\${0%/*}"
(
    [ "\$(getprop persist.sys.safemode 2>/dev/null)" = "1" ] && exit 0
    [ "\$(getprop ro.boot.safemode 2>/dev/null)" = "1" ] && exit 0
    [ -e /cache/.disable_magisk ] && exit 0
    i=0
    boot_ok=0
    while [ "\$i" -lt 90 ]; do
        if [ "\$(getprop sys.boot_completed 2>/dev/null)" = "1" ]; then
            boot_ok=1
            break
        fi
        sleep 2
        i=\$((i + 1))
    done
    [ "\$boot_ok" = "1" ] || exit 0
    sleep 10
    if [ -f "$host_dir/chroot-keepalive.sh" ] && [ ! -f "$hardening_disabled_file" ]; then
        /system/bin/sh "$host_dir/chroot-keepalive.sh" --apply-system-policy keep >/dev/null 2>&1 || true
        /system/bin/sh "$host_dir/chroot-keepalive.sh" --harden-host >/dev/null 2>&1 || true
    fi
) >/dev/null 2>&1 &
EOF
}

verify_boot_health() {
    guard_is_alive || return 1
    [ -f "$base/native-lib.path" ] && [ -f "$host_dir/run-linux.sh" ] || return 1
    # Connect to all four listening mux sockets without taking over an agent session.
    timeout -k 2 35 /system/bin/sh "$host_dir/run-linux.sh" \
        /opt/galiais-codex/usr/lib/chatgpt/resources/node -e '
        const net = require("node:net");
        const dir = process.env.GALIAIS_MUX_DIR || require("node:path").join(process.env.HOME, ".galiais/mux");
        function connect(channel) {
            return new Promise(resolve => {
                const socket = net.connect(dir + "/" + channel + ".sock");
                function finish(ok) { socket.destroy(); resolve(ok); }
                socket.once("connect", () => finish(true));
                socket.once("error", () => finish(false));
                socket.setTimeout(1000, () => finish(false));
            });
        }
        async function verify() {
            for (let i = 0; i < 20; i++) {
                const ready = await Promise.all(["gateway", "codex", "claude", "agent-hub"].map(connect));
                if (ready.every(Boolean)) return;
                await new Promise(resolve => setTimeout(resolve, 500));
            }
            process.exitCode = 1;
        }
        verify();
    ' && guard_is_alive
}

install_boot_script() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    if [ ! -d "$boot_dir" ]; then
        echo '{"ok":false,"error":"未检测到 /data/adb/service.d（仅 Magisk / KernelSU / APatch 支持开机自启脚本）"}' >&2
        exit 1
    fi
    trusted_dir "$adb_dir" && trusted_dir "$boot_dir" && verify_host_entries || {
        echo '{"ok":false,"error":"开机脚本或宿主目录权限校验失败"}' >&2
        exit 126
    }
    tmp_boot=$(mktemp "$boot_dir/.solbraid.XXXXXXXX")
    cat > "$tmp_boot" <<EOF
#!/system/bin/sh
export SOLBRAID_APP_FILES="$base"
# Solbraid Root chroot 开机低耗能预热脚本（含安全模式逃生与二次启动熔断防变砖保护）
(
    [ "\$(getprop persist.sys.safemode 2>/dev/null)" = "1" ] && exit 0
    [ "\$(getprop ro.boot.safemode 2>/dev/null)" = "1" ] && exit 0
    [ -e /cache/.disable_magisk ] && exit 0
    i=0
    while [ "\$i" -lt 90 ]; do
        [ "\$(getprop sys.boot_completed 2>/dev/null)" = "1" ] && [ -f "$root/.galiais-ready" ] && break
        sleep 2
        i=\$((i + 1))
    done
    [ -f "$root/.galiais-ready" ] || exit 0
    [ -f "$host_dir/chroot-keepalive.sh" ] || exit 0
    strikes=0
    if [ -r "$boot_circuit_file" ]; then
        strikes=\$(cat "$boot_circuit_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        case "\$strikes" in ''|*[!0-9]*) strikes=0 ;; esac
    fi
    [ "\$strikes" -ge 2 ] && exit 0
    strike_tmp=\$(mktemp "$base/.boot-strike.XXXXXXXX") || exit 1
    printf '%s\n' "\$((strikes + 1))" > "\$strike_tmp" && mv -f "\$strike_tmp" "$boot_circuit_file" || exit 1
    sleep 15
    if [ ! -f "$hardening_disabled_file" ]; then
        /system/bin/sh "$host_dir/chroot-keepalive.sh" --apply-system-policy keep >/dev/null 2>&1 || true
    fi
    /system/bin/sh "$host_dir/chroot-keepalive.sh" --start-power-guard >/dev/null 2>&1 || exit 1
    if [ -f "$base/native-lib.path" ] && [ -f "$host_dir/run-linux.sh" ]; then
        for ch in gateway codex claude agent-hub; do
            setsid /system/bin/sh "$host_dir/run-linux.sh" \
                /opt/galiais-codex/usr/lib/chatgpt/resources/node \
                /opt/galiais-codex/android/guest-mux.mjs --daemon "\$ch" </dev/null >/dev/null 2>&1 &
        done
        sleep 2
        if [ ! -f "$hardening_disabled_file" ]; then
            /system/bin/sh "$host_dir/chroot-keepalive.sh" --harden-daemons >/dev/null 2>&1 || true
        fi
    fi
    /system/bin/sh "$host_dir/chroot-keepalive.sh" --verify-boot-health || exit 1
    rm -f "$boot_circuit_file"
) >/dev/null 2>&1 &
EOF
    chmod 700 "$tmp_boot"
    mv -f "$tmp_boot" "$boot_script"
    printf '{"ok":true,"installed":true,"path":"%s"}\n' "$boot_script"
}

remove_boot_script() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    rm -f "$boot_script" "$boot_script.tmp" 2>/dev/null || true
    printf '{"ok":true,"installed":false}\n'
}

install_system_module() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    mod_mode="${1:-whitelist}"
    custom_apk="${2:-}"
    case "$mod_mode" in
        whitelist|privapp) ;;
        *) echo '{"ok":false,"error":"无效的系统化模式，仅支持 whitelist 或 privapp"}' >&2; exit 1 ;;
    esac
    if [ ! -d "$modules_dir" ]; then
        echo '{"ok":false,"error":"未检测到 /data/adb/modules（需要 Magisk / KernelSU / APatch）"}' >&2
        exit 1
    fi
    trusted_dir "$adb_dir" && trusted_dir "$modules_dir" && verify_host_entries || {
        echo '{"ok":false,"error":"模块或宿主目录权限校验失败"}' >&2
        exit 126
    }
    if [ -e "$modules_update_dir" ] || [ -L "$modules_update_dir" ]; then
        trusted_dir "$modules_update_dir" || {
            echo '{"ok":false,"error":"modules_update 目录权限校验失败"}' >&2
            exit 126
        }
    fi
    stage=$(mktemp -d "$host_dir/.module.XXXXXXXX")
    fail_stage() {
        rm -rf "$stage" 2>/dev/null || true
        printf '{"ok":false,"error":"%s"}\n' "$(json_escape "$1")" >&2
        exit 1
    }
    mkdir -p "$stage/system/etc/sysconfig" || fail_stage "无法创建系统化模块目录"

    cat > "$stage/module.prop" <<EOF || fail_stage "无法写入 module.prop"
id=solbraid_systemize
name=Solbraid System Resident
version=v1 ($mod_mode)
versionCode=1
author=Solbraid
description=Systemless sysconfig whitelist ($mod_mode) for Solbraid. Reboot required after install, update, or removal.
EOF
    printf '%s\n' "$mod_mode" > "$stage/.solbraid-mode" || fail_stage "无法写入模块模式记录"

    cat > "$stage/system/etc/sysconfig/solbraid-whitelist.xml" <<'EOF' || fail_stage "无法写入系统白名单配置"
<?xml version="1.0" encoding="utf-8"?>
<config>
    <allow-in-power-save package="com.galiais.agent" />
    <allow-in-power-save-except-idle package="com.galiais.agent" />
    <allow-in-data-usage-save package="com.galiais.agent" />
    <allow-implicit-broadcast action="com.galiais.agent.ACTION_PC_USB_ATTACHED" />
</config>
EOF

    if [ "$mod_mode" = "privapp" ]; then
        if [ -n "$custom_apk" ]; then
            [ -r "$custom_apk" ] || fail_stage "指定的 APK 文件不可读：$custom_apk"
            apk_src="$custom_apk"
        else
            apk_src=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | grep -E 'base\.apk$|\.apk$' | head -n 1 || true)
            [ -n "$apk_src" ] && [ -r "$apk_src" ] || fail_stage "无法定位当前已安装的 Solbraid APK 路径"
        fi
        abi_prop=$(getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r\n ' || true)
        case "$abi_prop" in
            arm64-v8a|aarch64*) abi_dir="arm64"; zip_abi="arm64-v8a" ;;
            armeabi-v7a|arm*) abi_dir="arm"; zip_abi="armeabi-v7a" ;;
            x86_64*) abi_dir="x86_64"; zip_abi="x86_64" ;;
            x86*) abi_dir="x86"; zip_abi="x86" ;;
            *) abi_dir="arm64"; zip_abi="arm64-v8a" ;;
        esac
        mkdir -p "$stage/system/etc/permissions" "$stage/system/priv-app/Solbraid/lib/$abi_dir" || fail_stage "无法创建 priv-app 目录"
        cat > "$stage/system/etc/permissions/privapp-permissions-solbraid.xml" <<'EOF' || fail_stage "无法写入 privapp 权限配置"
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="com.galiais.agent">
        <permission name="android.permission.WRITE_SETTINGS" />
    </privapp-permissions>
</permissions>
EOF
        cp -f "$apk_src" "$stage/system/priv-app/Solbraid/Solbraid.apk" || fail_stage "复制 APK 到系统化模块失败"

        # 收集所有原生可执行组件（libproot.so / libbin_*.so 等必须保留 0755 可执行权限）
        lib_dst="$stage/system/priv-app/Solbraid/lib/$abi_dir"
        copied_libs=0
        if [ -z "$custom_apk" ]; then
            apk_dir=$(dirname "$apk_src")
            if [ -d "$apk_dir/lib/$abi_dir" ]; then
                for so_f in "$apk_dir/lib/$abi_dir/"*.so; do
                    [ -f "$so_f" ] || continue
                    cp -f "$so_f" "$lib_dst/" || fail_stage "复制原生组件失败：$(basename "$so_f")"
                    copied_libs=$((copied_libs + 1))
                done
            fi
        fi
        if [ "$copied_libs" -eq 0 ]; then
            command -v unzip >/dev/null 2>&1 || fail_stage "缺少 unzip，无法从 APK 提取 $zip_abi 原生组件"
            unzip -o -j "$apk_src" "lib/$zip_abi/*.so" -d "$lib_dst" >/dev/null 2>&1 || fail_stage "从 APK 提取 $zip_abi 原生组件失败"
            for so_f in "$lib_dst/"*.so; do
                [ -f "$so_f" ] && copied_libs=$((copied_libs + 1))
            done
        fi
        [ "$copied_libs" -gt 0 ] || fail_stage "未找到 $zip_abi 原生组件，已终止系统化模块安装"
        [ -f "$lib_dst/libproot.so" ] || fail_stage "缺少必需组件 libproot.so，已终止系统化模块安装"
    fi

    emit_module_service > "$stage/service.sh" || fail_stage "无法写入 service.sh"

    # 显式统一属主、目录 0755、普通配置/APK 0644、原生 .so 与脚本 0755、SELinux system_file 上下文
    find "$stage" -type d -exec chmod 755 {} + || fail_stage "设置模块目录权限失败"
    chmod 644 "$stage/module.prop" "$stage/.solbraid-mode" "$stage/system/etc/sysconfig/solbraid-whitelist.xml" || fail_stage "设置模块配置权限失败"
    chmod 755 "$stage/service.sh" || fail_stage "设置 service.sh 权限失败"
    if [ "$mod_mode" = "privapp" ]; then
        chmod 644 "$stage/system/etc/permissions/privapp-permissions-solbraid.xml" "$stage/system/priv-app/Solbraid/Solbraid.apk" || fail_stage "设置 priv-app 文件权限失败"
        chmod 755 "$stage/system/priv-app/Solbraid/lib/"*/*.so || fail_stage "设置原生组件可执行权限失败"
    fi
    chown -R 0:0 "$stage" || fail_stage "设置模块 root 属主失败"
    if command -v chcon >/dev/null 2>&1; then
        if ! chcon -R u:object_r:system_file:s0 "$stage/system" 2>/dev/null; then
            if [ "$(getenforce 2>/dev/null || true)" = "Enforcing" ]; then
                fail_stage "设置 SELinux system_file 上下文失败"
            fi
        fi
    fi

    # 正在挂载生效中的模块不得直接 rm -rf 替换底层文件，改用 Magisk/KernelSU/APatch 原生 modules_update 原子热更通道
    is_live_mounted=0
    if [ -f "$sys_wl_mounted" ] || [ -d "/system/priv-app/Solbraid" ]; then
        is_live_mounted=1
    fi
    if [ "$is_live_mounted" = "1" ] && [ -d "$sys_mod_dir" ]; then
        mkdir -p "$modules_update_dir" || fail_stage "无法创建 $modules_update_dir"
        rm -rf "$sys_mod_update_dir" 2>/dev/null || true
        mv "$stage" "$sys_mod_update_dir" || fail_stage "写入 $sys_mod_update_dir 失败"
        rm -f "$sys_mod_dir/remove" "$sys_mod_dir/disable" 2>/dev/null || true
        touch "$sys_mod_dir/update" 2>/dev/null || true
        printf '{"ok":true,"installed":true,"stagedUpdate":true,"mode":"%s","rebootRequired":true,"path":"%s"}\n' "$mod_mode" "$sys_mod_update_dir"
    else
        rm -rf "$sys_mod_update_dir" 2>/dev/null || true
        rm -rf "$sys_mod_dir" 2>/dev/null || true
        mv "$stage" "$sys_mod_dir" || fail_stage "写入 $sys_mod_dir 失败"
        printf '{"ok":true,"installed":true,"stagedUpdate":false,"mode":"%s","rebootRequired":true,"path":"%s"}\n' "$mod_mode" "$sys_mod_dir"
    fi
}

remove_system_module() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -rf "$sys_mod_update_dir" 2>/dev/null || true
    is_live_mounted=0
    if [ -f "$sys_wl_mounted" ] || [ -d "/system/priv-app/Solbraid" ]; then
        is_live_mounted=1
    fi
    if [ "$is_live_mounted" = "1" ]; then
        if [ -d "$sys_mod_dir" ]; then
            rm -f "$sys_mod_dir/update" 2>/dev/null || true
            touch "$sys_mod_dir/remove" || { echo '{"ok":false,"error":"写入模块卸载标记失败"}' >&2; exit 1; }
        fi
        printf '{"ok":true,"installed":false,"pendingRemove":true,"rebootRequired":true}\n'
    else
        rm -rf "$sys_mod_dir" 2>/dev/null || true
        printf '{"ok":true,"installed":false,"pendingRemove":false,"rebootRequired":false}\n'
    fi
}

read_pid_cgroup() {
    p="$1"
    [ -r "/proc/$p/cgroup" ] || { printf ''; return; }
    # 优先取 cgroup v2 (`0::/...`) 或 v1 freezer 路径，准确反映冻结逃逸状态
    v2=$(sed -n 's/^0:://p' "/proc/$p/cgroup" 2>/dev/null | head -n 1 || true)
    if [ -n "$v2" ]; then
        printf '%s' "$v2"
        return
    fi
    frz=$(sed -n 's/^[0-9]*:freezer://p' "/proc/$p/cgroup" 2>/dev/null | head -n 1 || true)
    if [ -n "$frz" ]; then
        printf '%s' "$frz"
    else
        head -n 1 "/proc/$p/cgroup" 2>/dev/null | cut -d: -f3- || true
    fi
}

is_cgroup_escaped() {
    cg="$1"
    case "$cg" in
        ""|*"/uid_"*|*"/apps"*|*"/background"*|*"/frozen"*|*"/restricted"*) return 1 ;;
        *) return 0 ;;
    esac
}

print_status() {
    guard_ok=false
    guard_pid=0
    wl_held=false
    wl_active=""
    # 单次快照核验守卫 PID，避免在存活判定与文件重读之间出现空串生成非法 JSON（"guardPid":,）
    _snap_gpid=$(read_pid_file "$guard_pid_file" || true)
    if [ -n "$_snap_gpid" ] && is_guard_pid_alive "$_snap_gpid"; then
        guard_ok=true
        guard_pid="$_snap_gpid"
        if [ -r "$guard_state_file" ]; then
            grep -q '"wakelockHeld":true' "$guard_state_file" 2>/dev/null && wl_held=true
            wl_active=$(sed -n 's/.*"activeChannels":"\([^"]*\)".*/\1/p' "$guard_state_file" 2>/dev/null | head -n 1 || true)
        fi
    fi

    wl_supported=false
    [ -w "$wake_lock_file" ] && wl_supported=true
    # 可读时交叉核验真实内核持锁表：即使守卫已死但残留了内核锁也能如实暴露 true，反之未持锁绝不虚报
    _kw_rc=2
    kernel_wakelock_is_held && _kw_rc=0 || _kw_rc=$?
    if [ "$_kw_rc" -eq 0 ]; then
        wl_held=true
    elif [ "$_kw_rc" -eq 1 ]; then
        wl_held=false
    fi

    doze_wl=false
    sys_wl=false
    _wl_dump=$(run_bounded 5 dumpsys deviceidle whitelist 2>/dev/null || true)
    if [ -n "$_wl_dump" ]; then
        if printf '%s\n' "$_wl_dump" | grep -qF ",$PKG,"; then
            doze_wl=true
        fi
        if printf '%s\n' "$_wl_dump" | grep -E "system-excidle|system," | grep -qF "$PKG"; then
            sys_wl=true
        fi
    fi
    if [ "$sys_wl" = false ]; then
        if run_bounded 5 cmd deviceidle sys-whitelist 2>/dev/null | grep -qF "$PKG"; then
            sys_wl=true
        elif run_bounded 5 cmd appops get --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS 2>/dev/null | grep -q "allow"; then
            sys_wl=true
        fi
    fi

    sys_hardening_enabled=true
    [ -f "$hardening_disabled_file" ] && sys_hardening_enabled=false

    app_pid=0
    app_oom=0
    app_hardened=false
    _apid=$(find_android_app_pid || true)
    if [ -n "$_apid" ] && [ -d "/proc/$_apid" ]; then
        app_pid="$_apid"
        app_oom=$(read_proc_int "/proc/$_apid/oom_score_adj" 0)
        if [ "$app_oom" -le -500 ] 2>/dev/null; then
            app_hardened=true
        fi
    fi

    boot_circuit_tripped=false
    if [ -r "$boot_circuit_file" ]; then
        _st=$(read_proc_int "$boot_circuit_file" 0)
        [ "$_st" -ge 2 ] && boot_circuit_tripped=true
    fi

    phantom_exempt="null"
    mon=$(run_bounded 5 settings get global settings_enable_monitor_phantom_procs 2>/dev/null | tr -d '\r\n ' || true)
    maxp=$(run_bounded 5 device_config get activity_manager max_phantom_processes 2>/dev/null | tr -d '\r\n ' || true)
    if [ "$mon" = "false" ] || [ "$maxp" = "2147483647" ]; then
        phantom_exempt="true"
    elif [ -n "$maxp" ] && [ "$maxp" != "null" ]; then
        phantom_exempt="false"
    fi

    boot_avail=false
    [ -d "$boot_dir" ] && boot_avail=true
    boot_inst=false
    [ -f "$boot_script" ] && boot_inst=true

    mod_dir_avail=false
    [ -d "$modules_dir" ] && mod_dir_avail=true
    sys_mod_inst=false
    sys_mod_pending_rm=false
    sys_mod_mode="none"
    if [ -d "$sys_mod_update_dir" ]; then
        sys_mod_inst=true
        if [ -r "$sys_mod_update_dir/.solbraid-mode" ]; then
            sys_mod_mode=$(tr -d '\r\n ' < "$sys_mod_update_dir/.solbraid-mode" 2>/dev/null || echo "whitelist")
        elif [ -f "$sys_mod_update_dir/system/priv-app/Solbraid/Solbraid.apk" ]; then
            sys_mod_mode="privapp"
        else
            sys_mod_mode="whitelist"
        fi
    elif [ -d "$sys_mod_dir" ]; then
        if [ -f "$sys_mod_dir/remove" ]; then
            sys_mod_pending_rm=true
        elif [ ! -f "$sys_mod_dir/disable" ]; then
            sys_mod_inst=true
            if [ -r "$sys_mod_dir/.solbraid-mode" ]; then
                sys_mod_mode=$(tr -d '\r\n ' < "$sys_mod_dir/.solbraid-mode" 2>/dev/null || echo "whitelist")
            elif [ -f "$sys_mod_dir/system/priv-app/Solbraid/Solbraid.apk" ]; then
                sys_mod_mode="privapp"
            else
                sys_mod_mode="whitelist"
            fi
        fi
    fi
    sys_wl_mounted_flag=false
    [ -f "$sys_wl_mounted" ] && sys_wl_mounted_flag=true

    channels_json=""
    live_count=0
    escaped_count=0
    oom_ok_count=0
    sample_cg=""

    for ch in gateway codex claude agent-hub; do
        pid=$(read_pid_file "$mux_dir/$ch.pid" || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            live_count=$((live_count + 1))
            cg=$(read_pid_cgroup "$pid")
            [ -z "$sample_cg" ] && sample_cg="$cg"
            esc=false
            if is_cgroup_escaped "$cg"; then
                esc=true
                escaped_count=$((escaped_count + 1))
            fi
            oom=$(read_proc_int "/proc/$pid/oom_score_adj" 0)
            if [ "$oom" -le -200 ] 2>/dev/null; then
                oom_ok_count=$((oom_ok_count + 1))
            fi
            rss_kb=0
            if [ -r "/proc/$pid/status" ]; then
                while read -r _sk _sv _sr; do
                    case "$_sk" in VmRSS:) rss_kb="${_sv:-0}"; break ;; esac
                done < "/proc/$pid/status" 2>/dev/null || true
            fi
            case "$rss_kb" in ''|*[!0-9]*) rss_kb=0 ;; esac
            entry=$(printf '{"name":"%s","pid":%s,"oomScoreAdj":%s,"cgroup":"%s","escaped":%s,"rssKb":%s}' \
                "$ch" "$pid" "$oom" "$(json_escape "$cg")" "$esc" "$rss_kb")
            if [ -n "$channels_json" ]; then
                channels_json="$channels_json,$entry"
            else
                channels_json="$entry"
            fi
        fi
    done

    all_escaped=false
    all_oom=false
    if [ "$live_count" -gt 0 ]; then
        [ "$escaped_count" -eq "$live_count" ] && all_escaped=true
        [ "$oom_ok_count" -eq "$live_count" ] && all_oom=true
    fi

    printf '{"ok":true,"systemHardeningEnabled":%s,"appProcessHardened":%s,"appPid":%s,"appOomScoreAdj":%s,"sysWhitelisted":%s,"zeroBrickSafe":true,"bootCircuitTripped":%s,"guardRunning":%s,"guardPid":%s,"kernelWakelockHeld":%s,"activeTurnChannels":"%s","kernelWakelockSupported":%s,"dozeWhitelisted":%s,"phantomKillerExempt":%s,"bootDirAvailable":%s,"bootScriptInstalled":%s,"modulesDirAvailable":%s,"systemModuleInstalled":%s,"systemModulePendingRemove":%s,"systemModuleMode":"%s","systemWhitelistMounted":%s,"liveCount":%s,"cgroupEscaped":%s,"sampleCgroup":"%s","oomProtected":%s,"channels":[%s]}\n' \
        "$sys_hardening_enabled" "$app_hardened" "$app_pid" "$app_oom" "$sys_wl" "$boot_circuit_tripped" \
        "$guard_ok" "$guard_pid" "$wl_held" "$(json_escape "$wl_active")" "$wl_supported" \
        "$doze_wl" "$phantom_exempt" "$boot_avail" "$boot_inst" \
        "$mod_dir_avail" "$sys_mod_inst" "$sys_mod_pending_rm" "$(json_escape "$sys_mod_mode")" "$sys_wl_mounted_flag" \
        "$live_count" "$all_escaped" "$(json_escape "$sample_cg")" "$all_oom" "$channels_json"
}

if [ "${SOLBRAID_KEEPALIVE_LIB_ONLY:-0}" != "1" ]; then
    cmd="${1:-}"
    case "$cmd" in
        --harden-host) harden_host_only ;;
        --harden-daemons) harden_all_daemons ;;
        --disable-system-hardening) disable_system_hardening ;;
        --verify-boot-health) verify_boot_health ;;
        --start-power-guard) start_power_guard ;;
        --stop-power-guard) stop_power_guard ;;
        --guard-loop) run_guard_loop ;;
        --apply-system-policy) apply_system_policy "${2:-keep}" ;;
        --migrate-boot-entries) migrate_boot_entries ;;
        --install-boot-script) install_boot_script ;;
        --remove-boot-script) remove_boot_script ;;
        --install-system-module) install_system_module "${2:-whitelist}" "${3:-}" ;;
        --remove-system-module) remove_system_module ;;
        --status) print_status ;;
        *)
            echo "Usage: $0 [--harden-host|--harden-daemons|--disable-system-hardening|--start-power-guard|--stop-power-guard|--apply-system-policy <keep|disable|restore>|--install-boot-script|--remove-boot-script|--install-system-module <whitelist|privapp>|--remove-system-module|--status]" >&2
            exit 64
            ;;
    esac
fi
