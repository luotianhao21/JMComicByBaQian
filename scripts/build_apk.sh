#!/usr/bin/env bash
# 构建 release APK，并把产物拷到 dist/。
#
# 用法：
#   ./scripts/build_apk.sh              # 需要 keystore.properties（签名）
#   SIGN=0 ./scripts/build_apk.sh       # 不签名，产物是 app-release-unsigned.apk
#   ./scripts/build_apk.sh --clean      # 先清理再构建
#
# 环境：JDK 17+（本项目在 JDK 21 上验证）、Android SDK（compileSdk 34 / build-tools 34+）。
# 详细说明见 docs/BUILD.md。
set -euo pipefail
cd "$(dirname "$0")/.."

CLEAN=0
[[ "${1:-}" == "--clean" ]] && CLEAN=1

if [[ ! -f local.properties ]]; then
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    echo "sdk.dir=${ANDROID_HOME}" > local.properties
  elif [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
    echo "sdk.dir=${ANDROID_SDK_ROOT}" > local.properties
  else
    echo "[!] 找不到 Android SDK：请设置 ANDROID_HOME 或在项目根目录写 local.properties（sdk.dir=...）" >&2
    exit 1
  fi
fi

if [[ "${SIGN:-1}" == "0" ]]; then
  echo "[i] SIGN=0：跳过签名（产出 unsigned apk）"
fi

if [[ $CLEAN == 1 ]]; then
  ./gradlew clean --console=plain
fi

./gradlew testReleaseUnitTest --console=plain
./gradlew assembleRelease --console=plain

mkdir -p dist
VERSION=$(grep -oP 'versionName\s*=\s*"\K[^"]+' app/build.gradle.kts | head -1)
OUT=$(ls -1 app/build/outputs/apk/release/*.apk | head -1)
cp "$OUT" "dist/JMComicByBaQian-v${VERSION}.apk"
echo "[✓] 产物：dist/JMComicByBaQian-v${VERSION}.apk"
sha256sum "dist/JMComicByBaQian-v${VERSION}.apk" || true
