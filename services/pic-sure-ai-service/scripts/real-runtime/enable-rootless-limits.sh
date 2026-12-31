#!/usr/bin/env bash
# Lets rootless Podman enforce the sandbox's CPU limit. On RHEL the user's cgroup gets only some controllers by default, and crun refuses to
# start a container with --cpus when `cpu` is missing ("controller `cpu` is not available"). This adds a systemd drop-in that delegates
# cpu, cpuset, io, memory and pids to every user session. Needs sudo; changes the host (undo: delete the drop-in and reload systemd).
#
#   enable-rootless-limits.sh            apply it, then log out and back in (or reboot) for the new session to get the controllers
#   enable-rootless-limits.sh --check    only print which controllers this user's session has
set -Eeuo pipefail
trap 'echo "enable-rootless-limits.sh failed on line $LINENO" >&2' ERR

uid="$(id -u)"
controllers="/sys/fs/cgroup/user.slice/user-$uid.slice/user@$uid.service/cgroup.controllers"
show() { echo "controllers for this session: $(cat "$controllers" 2>/dev/null || echo '(not found: is this a systemd user session?)')"; }

if [[ "${1:-}" == --check ]]; then
    show
    exit 0
fi

dropin_dir=/etc/systemd/system/user@.service.d
echo "Before:"; show
sudo mkdir -p "$dropin_dir"
printf '[Service]\nDelegate=cpu cpuset io memory pids\n' | sudo tee "$dropin_dir/delegate.conf" >/dev/null
sudo systemctl daemon-reload
echo
echo "Wrote $dropin_dir/delegate.conf. A session that is already running keeps its old controllers:"
echo "log out and back in (or reboot), then run '$0 --check': 'cpu' must be in the list."
