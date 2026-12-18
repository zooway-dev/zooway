#!/usr/bin/env bash
# Assign only processes started by this benchmark to a fresh cgroup. PG and the JVMs
# use disjoint physical cores. The driver and simulator have their own CPU set.
set -euo pipefail
if [[ "${1:-}" != --inside ]]; then
    [[ $(id -u) == 0 && $# -ge 2 ]] || { echo "Usage: sudo bash $0 <ordinary-user> <benchmark-options>" >&2; exit 2; }
    owner=$1
    shift
    [[ $(id -u "$owner") != 0 ]]
    exec unshare --net bash "$0" --inside "$owner" "$@"
fi
owner=$2
shift 2
ip link set lo up
sysctl -qw net.core.somaxconn=16384 net.ipv4.tcp_max_syn_backlog=16384
ulimit -Sn 131072
# The physical core budgets are exclusive. Keep this lock across setup, load and teardown.
exec 9< /sys/fs/cgroup
flock -n 9 || { echo "Another isolated capacity run is active" >&2; exit 1; }
controllers=(cpuset memory io cpu)
enabled=()
root=$(mktemp -d /sys/fs/cgroup/llmgw-sustained.XXXXXXXX)
cleanup() {
    for part in app/gateway app/protocol app/control shared/app shared/pg app pg shared driver; do
        if [[ -d "$root/$part" ]]; then rmdir "$root/$part"; fi
    done
    rmdir "$root"
    for controller in "${enabled[@]}"; do
        echo "-$controller" > /sys/fs/cgroup/cgroup.subtree_control
    done
}
trap cleanup EXIT
initial=" $(cat /sys/fs/cgroup/cgroup.subtree_control) "
for controller in "${controllers[@]}"; do
    if [[ $initial != *" $controller "* ]]; then
        echo "+$controller" > /sys/fs/cgroup/cgroup.subtree_control
        enabled+=("$controller")
    fi
done
chmod 755 "$root"
for parent in "" /app /shared; do
    printf '%s\n' '+cpuset +memory +io +cpu' > "$root$parent/cgroup.subtree_control"
    case "$parent" in
        "") children=(pg app shared driver) ;;
        /app) children=(gateway protocol control) ;;
        /shared) children=(app pg) ;;
    esac
    for child in "${children[@]}"; do
        group="$root$parent/$child"
        mkdir "$group"
        echo 0 > "$group/memory.swap.max"
        chown "$owner" "$group/cgroup.procs" "$group/cpuset.cpus" "$group/cpu.max" "$group/memory.max"
    done
done
chown "$owner" "$root/cgroup.procs"
bench=$(cd "$(dirname "$0")" && pwd)
export LLMGW_BENCH_CGROUP="$root" PYTHONDONTWRITEBYTECODE=1
(
    echo "$BASHPID" > "$root/driver/cgroup.procs"
    # runuser resets the soft limit before launching the unprivileged driver.
    exec runuser -u "$owner" -- bash -ec 'ulimit -Sn 131072; exec python3 "$@"' bash "$bench/capacity_bench.py" "$@"
)
