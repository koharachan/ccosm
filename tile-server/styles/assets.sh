#!/usr/bin/env bash
# 生成样式需要的字体和图标。需要 cargo、curl、unzip。
# 用法：assets.sh /srv/tiles/assets
set -euo pipefail

OUTPUT="${1:?usage: $0 <assets directory>}"
WORK="$(mktemp --directory)"
trap 'rm -rf "$WORK"' EXIT

# 文件都固定版本并检查 SHA-256。
FONT_URL=https://github.com/notofonts/noto-cjk/releases/download/Sans2.004/18_NotoSansSC.zip
FONT_SHA256=4d107c09ada479d3e48b6e78c83835773cbd9214bf6e12cdb7b60f8e068292ec
MAKI_URL=https://github.com/mapbox/maki/archive/refs/tags/v8.0.1.zip
MAKI_SHA256=17ad105a7cecd83fbba72298fded98d1aee714b0bd8178f4bc08e8e2130d9d15
SPREET_URL=https://github.com/flother/spreet/releases/download/v0.13.1/spreet-x86_64-unknown-linux-musl.tar.gz
SPREET_SHA256=0119329214870da10b256f1eae314b9346a7d0a404e3350df902d76796117e64

download() {
  curl --fail --location --silent --show-error --output "$WORK/$3" "$1"
  echo "$2  $WORK/$3" | sha256sum --check --quiet
}

if ! command -v build_pbf_glyphs > /dev/null; then
  cargo install --locked build_pbf_glyphs@1.5.1
fi

download "$FONT_URL" "$FONT_SHA256" font.zip
unzip -q "$WORK/font.zip" -d "$WORK/font"
mkdir -p "$WORK/selected" "$OUTPUT/fonts" "$OUTPUT/sprites"
find "$WORK/font" \( -name NotoSansSC-Regular.otf -o -name NotoSansSC-Bold.otf \) -exec cp {} "$WORK/selected" \;
build_pbf_glyphs "$WORK/selected" "$WORK/glyphs"
for style in Regular Bold; do
  source="$(find "$WORK/glyphs" -mindepth 1 -maxdepth 1 -type d -name "*$style")"
  rm -rf "$OUTPUT/fonts/Noto Sans SC $style"
  mv "$source" "$OUTPUT/fonts/Noto Sans SC $style"
done
find "$WORK/font" -iname 'LICENSE*' -exec cp {} "$OUTPUT/fonts/LICENSE" \;

download "$MAKI_URL" "$MAKI_SHA256" maki.zip
unzip -q "$WORK/maki.zip" -d "$WORK/maki"
download "$SPREET_URL" "$SPREET_SHA256" spreet.tar.gz
tar --extract --gzip --file "$WORK/spreet.tar.gz" --directory "$WORK"
SPREET="$(find "$WORK" -name spreet -type f)"
# SDF 图标可以在日间和夜间样式中使用不同颜色。
"$SPREET" --sdf "$WORK"/maki/*/icons "$OUTPUT/sprites/maki"
"$SPREET" --sdf --retina "$WORK"/maki/*/icons "$OUTPUT/sprites/maki@2x"

# 服务端直接发送压缩好的文件。
find "$OUTPUT/fonts" -name '*.pbf' -exec gzip --keep --force --best {} +
