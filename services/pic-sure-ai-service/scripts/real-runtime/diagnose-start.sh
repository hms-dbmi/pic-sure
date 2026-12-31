#!/usr/bin/env bash
# Finds which part of the sandbox's run spec a runtime refuses. Starts the sandbox image with exactly the flags SandboxSpec uses, then again
# with one group of flags dropped at a time, and says for each whether the bridge said "ready" and what the runtime printed on stderr.
# The service itself discards that stderr (it can hold session data); this script is only for finding out why a start fails.
#
#   diagnose-start.sh docker|podman [IMAGE]       (default image pic-sure-sandbox:local)
#
# Uses a throwaway volume (sbx-diag-<pid>) and container name, and removes both on exit.
set -Eeuo pipefail
trap 'echo "diagnose-start.sh failed on line $LINENO" >&2' ERR

runtime="${1:?Usage: $0 docker|podman [IMAGE]}"
image="${2:-pic-sure-sandbox:local}"
[[ "$runtime" == docker || "$runtime" == podman ]] || { echo "runtime must be docker or podman" >&2; exit 2; }
vol="sbx-diag-$$"
name="sbx-diag-$$"
work="$(mktemp -d)"

cleanup() {
    "$runtime" rm --force "$name" >/dev/null 2>&1 || true
    "$runtime" volume rm --force "$vol" >/dev/null 2>&1 || true
    rm -rf "$work"
}
trap cleanup EXIT

# The groups, as SandboxSpec.runArgs builds them. Keep in step with that class.
g_log=(--log-driver none)
g_ro=(--read-only)
g_cap=(--cap-drop ALL)
g_nnp=(--security-opt no-new-privileges)
g_pids=(--pids-limit 256)
g_mem=(--memory 1g --memory-swap 1g)
g_cpu=(--cpus 1.0)
g_tmp=(--tmpfs /tmp:rw,noexec,nosuid,size=64m)
g_vol=(-v "$vol:/scratch")
groups=(g_log g_ro g_cap g_nnp g_pids g_mem g_cpu g_tmp g_vol)

"$runtime" volume create "$vol" >/dev/null

try() { # try <label> <dropped group or ''>
    local label="$1" drop="$2" args=(--rm -i --name "$name" --pull never --network none) g
    for g in "${groups[@]}"; do
        [[ "$g" == "$drop" ]] && continue
        local -n ref="$g"
        args+=("${ref[@]}")
    done
    "$runtime" rm --force "$name" >/dev/null 2>&1 || true
    local rc=0
    # Keep stdin open for a few seconds, as the service does, so the bridge is not told to stop at once.
    { sleep 4; } | timeout 30 "$runtime" run "${args[@]}" "$image" >"$work/out" 2>"$work/err" || rc=$?
    local ready="no ready"
    grep -q '"ready"' "$work/out" && ready="READY"
    printf '%-26s exit %-4s %s\n' "$label" "$rc" "$ready"
    if [[ "$ready" != READY ]]; then
        sed -n '1,4p' "$work/err" | sed 's/^/      stderr: /'
        sed -n '1,2p' "$work/out" | sed 's/^/      stdout: /'
    fi
}

echo "runtime: $("$runtime" --version | head -n 1), image: $image"
try "all flags (the spec)" ""
for g in "${groups[@]}"; do
    try "without ${g#g_}" "$g"
done
echo
echo "Reading it: the spec line should say READY. If it does not, the first 'without X' line that says READY names the flag group the runtime refuses."
