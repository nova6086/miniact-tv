#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Build the current MiniAct snapshot without changing version declarations.
set -euo pipefail
miniact_repo_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export HGTV_VERSION_NAME="${HGTV_VERSION_NAME:-2.0.4}"
export HGTV_VERSION_CODE="${HGTV_VERSION_CODE:-204}"
exec bash "$miniact_repo_dir/android/gradlew" -p "$miniact_repo_dir/android" \
  :app:assembleDebug -Pkotlin.compiler.execution.strategy=in-process --max-workers=1 "$@"
