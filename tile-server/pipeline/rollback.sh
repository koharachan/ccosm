#!/usr/bin/env bash
# 切换到历史快照。用法：rollback.sh china|planet [快照文件名]，不写文件名时列出所有快照。
set -euo pipefail

TARGET="${1:?usage: $0 china|planet [snapshot]}"
ROOT="${TILES_ROOT:-/srv/tiles}"
RELOAD_URL="${RELOAD_URL:-http://127.0.0.1:9090/reload}"
SNAPSHOTS="$ROOT/snapshots/$TARGET"

if [[ $# -lt 2 ]]; then
  ls -lh "$SNAPSHOTS"
  exit
fi
"${TILE_SERVER:-tile-server}" check "$SNAPSHOTS/$2"
ln --symbolic --force "$SNAPSHOTS/$2" "$ROOT/current/$TARGET.next"
mv --no-target-directory "$ROOT/current/$TARGET.next" "$ROOT/current/$TARGET.pmtiles"
curl --fail --silent --show-error --request POST "$RELOAD_URL"
