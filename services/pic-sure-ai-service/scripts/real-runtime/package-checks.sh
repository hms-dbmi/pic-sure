#!/usr/bin/env bash
# Build a self-contained bundle of the real-runtime checks (SbxRuntimeChecks), so a host that has only a JRE 25 and Docker or Podman
# (the AIO, a RHEL box) can run them without Maven or the repository.
#
#   scripts/real-runtime/package-checks.sh
#
# Needs JDK 25 and Maven on the machine that builds it (Maven may go online; set MVN_ARGS=-o to stay offline).
# Writes target/sbx-checks/ and target/sbx-checks.tar.gz in the ai-service module. Copy the tarball to the host, unpack it, and run
# ./run-checks.sh docker|podman there.
set -Eeuo pipefail

module="$(cd "$(dirname "$0")/../.." && pwd)"
root="$(cd "$module/../.." && pwd)"
out="$module/target/sbx-checks"
reports="$module/target/surefire-reports"
probe="edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeProtocolTest"
# The checks need only these, plus the logging client below: the runner uses Jackson and SLF4J, and ScratchStorage and the gate use nothing else.
needed='/(jackson-(core|databind|annotations)|slf4j-api|logback-(classic|core))-[^/]*\.jar$'

on_error() { echo "package-checks.sh failed on line $1" >&2; }
trap 'on_error $LINENO' ERR

# Compile and run one small test, which leaves behind the exact classpath Maven used (surefire records it in its report).
# shellcheck disable=SC2086 # MVN_ARGS is meant to split
(cd "$root" && mvn ${MVN_ARGS:-} -q -pl services/pic-sure-ai-service -am test \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest=BridgeProtocolTest)

report="$reports/TEST-$probe.xml"
[[ -f "$report" ]] || { echo "No surefire report at $report." >&2; exit 1; }
classpath="$(sed -n 's/.*name="surefire.test.class.path" value="\([^"]*\)".*/\1/p' "$report" | head -n 1)"
[[ -n "$classpath" ]] || { echo "The surefire report has no test classpath." >&2; exit 1; }

rm -rf "$out"
mkdir -p "$out/lib"
cp -R "$module/target/classes" "$out/classes"
# The runner's audit events use the logging client. A reactor build puts that module's classes on the classpath, not a jar.
cp -R "$root/libs/pic-sure-logging-client/target/classes/." "$out/classes/"
cp -R "$module/target/test-classes" "$out/test-classes"
copied=0
while IFS= read -r entry; do
    if [[ "$entry" =~ $needed ]]; then
        cp "$entry" "$out/lib/"
        copied=$((copied + 1))
    fi
done < <(tr ':' '\n' <<<"$classpath")
(( copied >= 3 )) || { echo "Found only $copied of the libraries the checks need on the test classpath." >&2; exit 1; }
cp "$module/scripts/real-runtime/run-checks.sh" "$out/run-checks.sh"
chmod +x "$out/run-checks.sh"

tarball="$module/target/sbx-checks.tar.gz"
tar -C "$module/target" -czf "$tarball" sbx-checks
echo "bundle:  $out ($copied libraries)"
echo "tarball: $tarball"
echo "next:    copy it to the host, 'tar xzf sbx-checks.tar.gz', then 'sbx-checks/run-checks.sh docker' (or podman)"
