#!/usr/bin/env bash
# One command on a throwaway EC2 that has internet (the RHEL golden image, or any Linux with Docker or Podman), from a checkout of the
# branch: installs JDK 25 and Maven if they are missing, builds the sandbox image, and runs the real-runtime checks.
#
#   git clone <repo> && cd <repo> && git checkout <branch>
#   services/pic-sure-ai-service/scripts/real-runtime/bootstrap-ec2.sh [podman|docker]     (default podman)
#
# Run it as the ordinary user, not root: the point is to test rootless Podman. Only the package installs below use sudo.
# Tools go under ~/.local/sbx-tools and the log under ~/sbx-checks-logs (override with LOG_DIR); undo with
# `rm -rf ~/.local/sbx-tools ~/sbx-checks-logs` and `podman system prune -a --volumes`. Override the image platform with SBX_PLATFORM.
# SKIP_IMAGE_BUILD=1 reuses a pic-sure-sandbox:local image already in the runtime, to rerun the checks without a rebuild.
set -Eeuo pipefail
trap 'echo "bootstrap-ec2.sh failed on line $LINENO" >&2' ERR

runtime="${1:-podman}"
module="$(cd "$(dirname "$0")/../.." && pwd)"
logs="${LOG_DIR:-$HOME/sbx-checks-logs}"
tools="$HOME/.local/sbx-tools"
mvn_version="3.9.9"

[[ "$runtime" == podman || "$runtime" == docker ]] || { echo "runtime must be podman or docker" >&2; exit 2; }
[[ "$(id -u)" != 0 ]] || { echo "Run as an ordinary user, not root (the rootless setup is part of what is tested)." >&2; exit 2; }
command -v "$runtime" >/dev/null || { echo "'$runtime' is not installed." >&2; exit 2; }

case "$(uname -m)" in
    x86_64)  arch=x64;     platform=linux/amd64 ;;
    aarch64) arch=aarch64; platform=linux/arm64 ;;
    *) echo "unsupported architecture $(uname -m)" >&2; exit 2 ;;
esac
export SBX_PLATFORM="${SBX_PLATFORM:-$platform}"

# 1. Plain tools: a minimal image may lack them.
missing=()
for tool in tar gzip curl; do command -v "$tool" >/dev/null || missing+=("$tool"); done
if (( ${#missing[@]} > 0 )); then
    echo "Installing ${missing[*]} (sudo)..."
    sudo dnf install -y "${missing[@]}"
fi

# 2. JDK 25 (Temurin) and Maven, unpacked under ~/.local; nothing system-wide.
mkdir -p "$tools"
java_major() { "$1" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1; }
if [[ -x "$tools/jdk/bin/java" ]] && [[ "$(java_major "$tools/jdk/bin/java")" == 25* ]]; then
    :
else
    echo "Downloading Temurin JDK 25 ($arch)..."
    rm -rf "$tools/jdk" "$tools/jdk.tar.gz"
    curl -fsSL -o "$tools/jdk.tar.gz" "https://api.adoptium.net/v3/binary/latest/25/ga/linux/$arch/jdk/hotspot/normal/eclipse"
    mkdir "$tools/jdk"
    tar -xzf "$tools/jdk.tar.gz" -C "$tools/jdk" --strip-components=1
    rm -f "$tools/jdk.tar.gz"
fi
if [[ ! -x "$tools/maven/bin/mvn" ]]; then
    echo "Downloading Maven $mvn_version..."
    rm -rf "$tools/maven"
    mkdir "$tools/maven"
    curl -fsSL "https://archive.apache.org/dist/maven/maven-3/$mvn_version/binaries/apache-maven-$mvn_version-bin.tar.gz" \
        | tar -xz -C "$tools/maven" --strip-components=1
fi
# The golden image mounts /tmp noexec, which stops Java and Maven loading native libraries extracted there (jansi, others): give them a
# scratch directory that allows it.
scratch="$HOME/.cache/sbx-tmp"
mkdir -p "$scratch"
export TMPDIR="$scratch"
export MAVEN_OPTS="${MAVEN_OPTS:-} -Djava.io.tmpdir=$scratch -Djansi.tmpdir=$scratch -Dorg.fusesource.jansi.Ansi.disable=true"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djava.io.tmpdir=$scratch"
export JAVA_HOME="$tools/jdk"
export PATH="$JAVA_HOME/bin:$tools/maven/bin:$PATH"
echo "java: $(java -version 2>&1 | sed -n '/version "/{p;q;}')"
echo "mvn:  $(mvn -version | head -n 1)"

# 3. The sandbox image, built here (this host has internet), then the checks on the same runtime.
[[ -d "$module/sandbox-image" ]] || { echo "No sandbox-image next to $module: run this from a checkout of the branch." >&2; exit 2; }
git --no-pager -C "$module" log -1 --format='checkout: %h %s' 2>/dev/null || true
if [[ "${SKIP_IMAGE_BUILD:-}" == 1 ]] && "$runtime" image inspect pic-sure-sandbox:local >/dev/null 2>&1; then
    echo "Using the pic-sure-sandbox:local image already in $runtime (SKIP_IMAGE_BUILD=1)."
else
    echo "Building the sandbox image with $runtime (pulls the base image and Python wheels; a few minutes)..."
    (cd "$module/sandbox-image" && scripts/build-image.sh "$runtime")
fi
echo "Running the checks (the first run also compiles with Maven and downloads its dependencies)..."
exec "$module/scripts/real-runtime/run-checks.sh" "$runtime" --log-dir "$logs"
