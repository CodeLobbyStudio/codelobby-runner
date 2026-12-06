#!/usr/bin/env bash
set -euo pipefail

cpu=${CODELOBBY_SPEED_CPU:?Missing ranking CPU}
[[ "$cpu" =~ ^(0|[1-9][0-9]{0,3})$ ]]
root=/sys/fs/cgroup/codelobby-runner-judge0-v1
[[ "${ISOLATE_CGROUP_ROOT:-}" == "$root" ]]
sudo mkdir -p "$root"
printf '%s\n' "$cpu" | sudo tee "$root/cpuset.cpus" >/dev/null
printf '+cpuset\n' | sudo tee "$root/cgroup.subtree_control" >/dev/null
[[ $(cat "$root/cpuset.cpus.effective") == "$cpu" ]]

exec /bin/bash /usr/local/bin/start-without-env-log.sh workers
