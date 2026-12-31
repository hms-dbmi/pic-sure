#!/usr/bin/env bash
# Re-resolve requirements.in into requirements.txt (pinned, with hashes).
# Run with the same Python minor version as the Dockerfile's base image.
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -m piptools compile --quiet --generate-hashes --allow-unsafe \
  --strip-extras --output-file requirements.txt requirements.in
