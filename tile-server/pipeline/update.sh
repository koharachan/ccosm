#!/usr/bin/env bash
# 更新瓦片：增量更新 OSM 数据，重新生成瓦片，检查后原子切换。
# 用法：update.sh china | planet
set -euo pipefail

TARGET="${1:?usage: $0 china|planet}"
ROOT="${TILES_ROOT:-/srv/tiles}"
BOUNDS="${CHINA_BOUNDS:-73,17,136,54}"
# 比服务端配置中的范围大一些，保证边界上的瓦片数据完整。
EXTRACT_BOUNDS="${CHINA_EXTRACT_BOUNDS:-72,16,137,55}"
PLANETILER_JAR="${PLANETILER_JAR:-$ROOT/bin/planetiler.jar}"
PLANET_URL="${PLANET_URL:-https://planet.openstreetmap.org/pbf/planet-latest.osm.pbf}"
RELOAD_URL="${RELOAD_URL:-http://127.0.0.1:9090/reload}"
TILE_SERVER="${TILE_SERVER:-tile-server}"
KEEP="${KEEP_SNAPSHOTS:-14}"
# 服务仍在运行，不要占用所有内存。
JAVA_MEMORY="${JAVA_MEMORY:-24g}"

case "$TARGET" in
  # 旺角和北京的瓦片一定存在。
  china) CHECK_TILES=(14/13387/7149 10/843/388) ;;
  planet) CHECK_TILES=(0/0/0 14/13387/7149 10/511/340) ;;
  *) echo "unknown target: $TARGET" >&2; exit 2 ;;
esac

OSM="$ROOT/osm"
SNAPSHOTS="$ROOT/snapshots/$TARGET"
mkdir -p "$OSM" "$SNAPSHOTS" "$ROOT/current" "$ROOT/tmp"

exec 9> "$ROOT/update.lock"
if ! flock --nonblock 9; then
  echo "another update is running" >&2
  exit 1
fi

if [[ ! -f "$OSM/planet.osm.pbf" ]]; then
  curl --fail --location --continue-at - --output "$OSM/planet.download" "$PLANET_URL"
  curl --fail --location "$PLANET_URL.md5" | awk '{print $1 "  '"$OSM/planet.download"'"}' | md5sum --check
  mv "$OSM/planet.download" "$OSM/planet.osm.pbf"
fi

# 返回 1 表示还有剩余变更，或者网络中断；次数有限，避免一直重试。
for _ in {1..50}; do
  status=0
  pyosmium-up-to-date --size 4096 "$OSM/planet.osm.pbf" || status=$?
  case "$status" in
    0) break ;;
    1) sleep 5 ;;
    *) echo "can't update OSM data" >&2; exit "$status" ;;
  esac
done

INPUT="$OSM/planet.osm.pbf"
PLANETILER_ARGS=()
if [[ "$TARGET" == china ]]; then
  INPUT="$OSM/china.osm.pbf"
  osmium extract --bbox "$EXTRACT_BOUNDS" --strategy smart --overwrite --output "$INPUT" "$OSM/planet.osm.pbf"
  PLANETILER_ARGS+=(--bounds="$BOUNDS")
else
  PLANETILER_ARGS+=(--bounds=planet --nodemap-type=array --storage=mmap)
fi

NAME="$(date --utc +%Y%m%d-%H%M%S).pmtiles"
OUTPUT="$ROOT/tmp/$TARGET-$NAME"
trap 'rm -f "$OUTPUT"' EXIT
# Planetiler 不支持只更新部分瓦片，所以每次都完整生成。它把其他数据下载到当前目录的 data/sources 中。
cd "$ROOT"
java -Xmx"$JAVA_MEMORY" -jar "$PLANETILER_JAR" \
  --osm-path="$INPUT" --output="$OUTPUT" --download --tmpdir="$ROOT/tmp/planetiler" \
  --languages=zh,zh-Hans,zh-Hant,en,ja,ko --building-merge-z13=false "${PLANETILER_ARGS[@]}"

"$TILE_SERVER" check "$OUTPUT" $(printf -- '--tile %s ' "${CHECK_TILES[@]}")
sync "$OUTPUT"
mv "$OUTPUT" "$SNAPSHOTS/$NAME"

PREVIOUS="$(readlink "$ROOT/current/$TARGET.pmtiles" || true)"
switch_to() {
  ln --symbolic --force "$1" "$ROOT/current/$TARGET.next"
  mv --no-target-directory "$ROOT/current/$TARGET.next" "$ROOT/current/$TARGET.pmtiles"
}
switch_to "$SNAPSHOTS/$NAME"
if ! curl --fail --silent --show-error --max-time 1800 --request POST "$RELOAD_URL"; then
  echo "the server can't use the new tiles" >&2
  if [[ -n "$PREVIOUS" ]]; then
    switch_to "$PREVIOUS"
  fi
  exit 1
fi

find "$SNAPSHOTS" -name '*.pmtiles' | sort --reverse | tail --lines "+$((KEEP + 1))" | xargs --no-run-if-empty rm --
