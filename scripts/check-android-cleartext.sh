#!/usr/bin/env bash
# 发布前的硬检查：release APK 必须允许明文流量（usesCleartextTraffic=true）。
#
# 为什么：远程办公的局域网配对地址是 http://<ip>:<端口>/pair，信令是 ws://<ip>:<端口>/signal。
# Android 7 起 usesCleartextTraffic=false 时 WebView 直接拦掉明文的 http/ws
# （ERR_CLEARTEXT_NOT_PERMITTED），页面只显示「连接已断开」，电脑那边连接入记录都没有。
# 调试包默认允许，所以只用调试包测发现不了：v0.1.1、v0.1.2 的正式包就是这样漏出去的。
#
# 用法：bash scripts/check-android-cleartext.sh
# 退出码：0 = 找到 release APK 且都允许；1 = 有 APK 不允许 / 找不到 aapt / 找不到 release APK。
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/src-tauri/gen/android/app/build/outputs"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
aapt="$(ls -d "$sdk"/build-tools/*/aapt 2>/dev/null | tail -1)"
if [ -z "$aapt" ]; then
  echo "FAIL: aapt not found under $sdk/build-tools" >&2
  exit 1
fi

found=0
status=0
while IFS= read -r apk; do
  found=1
  # 属性缺失时 grep 以 1 退出；这里要的是「空值 → 下面报 FAIL」，不能让 set -e 直接静默退出。
  value="$("$aapt" dump xmltree "$apk" AndroidManifest.xml | tr -d ' \t' \
    | grep -o 'usesCleartextTraffic(0x010104ec)=(type0x12)0x[0-9a-f]*' \
    | grep -o '0x[0-9a-f]*$' | tail -1 || true)"
  echo "$(basename "$apk"): usesCleartextTraffic=${value:-<absent>}"
  if [ "$value" != "0xffffffff" ]; then
    echo "FAIL: $apk 不允许明文流量，局域网配对地址在正式包里连不上" >&2
    status=1
  fi
done < <(find "$out" -type f -name '*.apk' ! -name '*debug*')

if [ "$found" != "1" ]; then
  echo "FAIL: no APK found under $out" >&2
  exit 1
fi
[ "$status" = "0" ] && echo "OK: all APKs allow cleartext traffic"
exit "$status"
