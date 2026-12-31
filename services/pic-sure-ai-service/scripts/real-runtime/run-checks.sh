#!/usr/bin/env bash
# Run the real-runtime checks (SbxRuntimeChecks) against Docker or Podman and print which acceptance criteria of sbx-runner each one covers.
#
#   run-checks.sh docker|podman [--image TAG_OR_ID] [--tarball FILE] [--uid N] [--log-dir DIR]
#
#   --image    the sandbox image to test (default: $SBX_IMAGE, else pic-sure-sandbox:local). Pass the pinned ID to test that exact image.
#   --tarball  `docker load` / `podman load` this sbx-image.tar first (the route onto a host with no internet).
#   --uid      the sandbox user's uid in the image (default 10001).
#   --log-dir  where the log goes (default: the current directory).
#
# Run from an unpacked bundle (see package-checks.sh), or from the repository: then it builds the bundle first and needs JDK 25 and Maven.
# Needs a JRE 25. Do not run it next to an ai-service that is creating sessions on the same runtime: the checks remove the sbx-run-* containers
# and sbx-scratch-* volumes that appear while they run. Exit code: 0 all passed, 1 a check failed or left something behind, 2 could not start.
set -Eeuo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
usage() { sed -n '2,/^set -E/p' "$0" | sed '$d; s/^# \{0,1\}//' >&2; exit 2; }
die() { echo "run-checks.sh: $*" >&2; exit 2; }

runtime="${1:-}"
[[ "$runtime" == docker || "$runtime" == podman ]] || usage
shift
image="${SBX_IMAGE:-pic-sure-sandbox:local}"
tarball=""
uid="10001"
log_dir="$PWD"
while (( $# > 0 )); do
    case "$1" in
        --image)   image="${2:?--image needs a value}"; shift 2 ;;
        --tarball) tarball="${2:?--tarball needs a value}"; shift 2 ;;
        --uid)     uid="${2:?--uid needs a value}"; shift 2 ;;
        --log-dir) log_dir="${2:?--log-dir needs a value}"; shift 2 ;;
        -h|--help) usage ;;
        *) die "unknown argument: $1" ;;
    esac
done

command -v "$runtime" >/dev/null || die "'$runtime' is not on the PATH."
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
command -v "$java_bin" >/dev/null || die "no java found (set JAVA_HOME to a JDK or JRE 25)."
# JAVA_TOOL_OPTIONS makes java print a "Picked up" line first, so find the line that carries the version.
major="$("$java_bin" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1)"
[[ "$major" =~ ^[0-9]+$ ]] && (( major >= 25 )) || die "needs Java 25 or newer, found '${major:-unknown}' ($java_bin)."

# The bundle is beside this script when unpacked; from the repository, build it.
if [[ -d "$here/lib" && -d "$here/classes" ]]; then
    bundle="$here"
else
    module="$(cd "$here/../.." && pwd)"
    [[ -x "$here/package-checks.sh" ]] || die "no bundle next to this script and no package-checks.sh to build one."
    "$here/package-checks.sh" >&2
    bundle="$module/target/sbx-checks"
fi

if [[ -n "$tarball" ]]; then
    [[ -f "$tarball" ]] || die "no such tarball: $tarball"
    echo "Loading $tarball with $runtime..."
    "$runtime" load --input "$tarball" >&2
fi
"$runtime" image inspect "$image" >/dev/null 2>&1 \
    || die "image '$image' is not loaded in $runtime. Use --tarball sbx-image.tar, or --image <tag or id>."

mkdir -p "$log_dir"
log="$log_dir/sbx-checks-$runtime-$(date +%Y%m%d-%H%M%S).log"

{
    echo "== $(date -u +%Y-%m-%dT%H:%M:%SZ) on $(hostname) =="
    echo "runtime: $("$runtime" --version 2>&1 | head -n 1)"
    if [[ "$runtime" == podman ]]; then
        "$runtime" info --format 'rootless={{.Host.Security.Rootless}} graphroot={{.Store.GraphRoot}} cgroups={{.Host.CgroupsVersion}} cgroupManager={{.Host.CgroupManager}}' 2>&1 || true
    else
        "$runtime" info --format 'rootDir={{.DockerRootDir}} cgroup={{.CgroupVersion}} security={{.SecurityOptions}}' 2>&1 || true
    fi
    echo "image:   $image ($("$runtime" image inspect --format '{{.Id}}' "$image"))"
    echo "java:    $("$java_bin" -version 2>&1 | sed -n '/version "/{p;q;}')"
    echo
} | tee "$log"

rc=0
"$java_bin" -Dsbx.runtime="$runtime" -Dsbx.image="$image" -Dsbx.uid="$uid" \
    -cp "$bundle/test-classes:$bundle/classes:$bundle/lib/*" \
    edu.harvard.hms.dbmi.avillach.ai.workbench.SbxRuntimeChecks 2>&1 | tee -a "$log" || rc="${PIPESTATUS[0]}"

cat <<'MAP' | tee -a "$log"

Which sbx-runner acceptance criteria each check bears on (tick one only when its check passed on this runtime):
  AC1  no network, nothing left when the session ends   "the sandbox as run"; "a cell end to end" (close); "a frozen bridge"; "cannot start"; "the sweep"
  AC2  runaway cell stopped, timeout, data still there  "an ignored interrupt..."
  AC3  one kernel per conversation, cap and eviction    "conversations share data not variables..."
  AC4  outcomes SUCCEEDED / ERRORED / TIMED_OUT         "a cell end to end"; "conversations..."; "an ignored interrupt..."
  AC5  a timed-out cell leaves the kernel idle          "an ignored interrupt..."
  AC6  the runner ends a stuck cell itself              "an ignored interrupt..."; "a frozen bridge..."
  AC7  resetKernel                                      "conversations share data not variables..."
  AC9  loadData, header returned                        "a cell end to end"
  AC10 patient-id column given to the gate              "a cell end to end" (the patient-level table is withheld)
  AC11 schema()                                         "a cell end to end"
  AC12 views go to the sink, result carries a reference "a cell end to end"
Not covered on a real runtime by these checks (fake tests only): AC8 idle expiry (needs a 30 minute wait), a service crash and restart
(kill -9 the ai-service, restart it, look for sbx-* leftovers), a wrong image ID, and a second loadData into a running sandbox.
MAP
echo "log: $log" >&2
exit "$rc"
