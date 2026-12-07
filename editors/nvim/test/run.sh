#!/usr/bin/env bash
# Runs every `*_test.lua` here in a headless Neovim, each in a fresh one with no user
# configuration, and fails if any suite does. The Neovim is $HORIZON_TEST_NVIM, which the
# devShell pins, else the `nvim` on PATH.
set -euo pipefail

nvim="${HORIZON_TEST_NVIM:-nvim}"

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
plugin="$(dirname "$here")"
status=0
for suite in "$here"/*_test.lua; do
  echo "== $(basename "$suite")"
  if ! "$nvim" --clean --headless --cmd "set runtimepath^=$plugin" -l "$suite"; then
    status=1
  fi
done
exit "$status"
