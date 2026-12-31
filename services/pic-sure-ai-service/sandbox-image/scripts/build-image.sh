#!/usr/bin/env bash
# Build the sandbox image and save it for a host with no internet.
#   scripts/build-image.sh [docker|podman]   (default docker)
# Prints the image ID (what to pin it by) and the tarball's sha256.
set -euo pipefail
cd "$(dirname "$0")/.."
runtime="${1:-docker}"
tag="pic-sure-sandbox:local"
out="${SBX_TARBALL:-sbx-image.tar}"
# The BDC host is x86_64; an image built on an arm64 laptop would not run there.
platform="${SBX_PLATFORM:-linux/amd64}"
case "$(uname -m)" in
    x86_64|amd64)  host_platform=linux/amd64 ;;
    arm64|aarch64) host_platform=linux/arm64 ;;
    *)             host_platform="" ;;
esac
if [[ -n "$host_platform" && "$platform" != "$host_platform" ]]; then
    echo "WARNING: building for $platform on a $host_platform host. Right for the BDC tarball; for an image to run here, use" >&2
    echo "         SBX_PLATFORM=$host_platform. Emulated, the sandbox starts but its kernel fails, and the runner refuses it." >&2
fi

# sha256sum on Linux, shasum on macOS
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

build_args=(--platform "$platform" --no-cache --tag "$tag")
# With a docker-container builder, as on Jenkins, Docker leaves the image in the build cache unless told to load it. Podman always keeps it.
if [[ "$runtime" == docker ]]; then
    build_args+=(--load)
fi
"$runtime" build "${build_args[@]}" .
# Some runtimes will not overwrite an existing tarball, and loading a stale one brings the old image back.
rm -f "$out"
"$runtime" save --output "$out" "$tag"
# Docker prints the ID with a sha256: prefix and Podman without; pin by the prefixed form.
image_id="$("$runtime" image inspect --format '{{.Id}}' "$tag")"
echo "image id:       sha256:${image_id#sha256:}"
echo "tarball:        $out"
echo "tarball sha256: $(sha256 "$out")"
echo "load with:      $runtime load --input $out"
