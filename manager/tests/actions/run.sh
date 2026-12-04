#!/usr/bin/env bash
set -euo pipefail
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
kotlinc "$repo/manager/app/src/main/java/org/bakasu/bakasu/data/module/actions/ActionsArchive.kt" \
  "$repo/manager/tests/actions/ActionsArchiveTest.kt" -include-runtime -d "$tmp/test.jar"
java -jar "$tmp/test.jar"
