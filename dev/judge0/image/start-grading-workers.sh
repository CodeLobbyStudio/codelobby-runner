#!/usr/bin/env bash
# Grading workers on chosen logical CPUs: one per physical core keeps neighbours from sharing a
# core, so CPU time and time-limit verdicts barely depend on how busy the engine is.
set -euo pipefail

cpus=${CODELOBBY_GRADING_CPUS:?Missing grading CPUs, e.g. 0,2,4,6,8,10}
# A comma-separated list of CPU numbers, no ranges: every worker's core is named on purpose.
[[ "$cpus" =~ ^(0|[1-9][0-9]{0,3})(,(0|[1-9][0-9]{0,3}))*$ ]]
# Judge0 reads COUNT from its configuration file, not from the environment.
count=${COUNT:-$(sed -n 's/^COUNT=\([0-9]*\)$/\1/p' /judge0.conf)}
[[ "$count" =~ ^[1-8]$ ]]
listed=$(tr ',' '\n' <<<"$cpus" | sort -un | wc -l)
# Fewer CPUs than workers would put two sandboxes on one core again.
(( listed >= count ))
root=/sys/fs/cgroup/codelobby-runner-judge0-v1
[[ "${ISOLATE_CGROUP_ROOT:-}" == "$root" ]]
sudo mkdir -p "$root"
printf '%s\n' "$cpus" | sudo tee "$root/cpuset.cpus" >/dev/null
printf '+cpuset\n' | sudo tee "$root/cgroup.subtree_control" >/dev/null
effective=$(cat "$root/cpuset.cpus.effective")
[[ -n "$effective" ]]

exec /bin/bash /usr/local/bin/start-without-env-log.sh workers
