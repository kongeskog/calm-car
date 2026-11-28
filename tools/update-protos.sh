#!/usr/bin/env bash
# Refreshes Tesla's protocol definitions in app/src/main/proto from github.com/teslamotors/vehicle-command.
# After running it: gradle testReleaseUnitTest, then read the diff for renamed or removed fields.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
git clone -q --depth 1 https://github.com/teslamotors/vehicle-command.git "$tmp/vc"
old=$(cat app/src/main/proto/UPSTREAM)
new=$(git -C "$tmp/vc" rev-parse HEAD)
rm -f app/src/main/proto/*.proto
cp "$tmp/vc"/pkg/protocol/protobuf/*.proto app/src/main/proto/
cp "$tmp/vc/LICENSE" app/src/main/proto/LICENSE
echo "$new" > app/src/main/proto/UPSTREAM
echo "Protocol definitions: $old -> $new"
