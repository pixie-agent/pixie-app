#!/usr/bin/env bash
# 发布前的硬检查：正式 APK 的原生库必须编进生产网关地址，且全包找不到本地测试地址。
#
# 为什么：网关地址支持编译期覆盖（PIXIE_GATEWAY_PRIMARY_URL / PIXIE_GATEWAY_FALLBACK_URL，
# 见 docs/local-gateway-test-build.md）。本地测试包用它们指向连不上的死地址，避免首启
# 自动认领生产 key（每 IP 每天只有 5 把）；但正式构建流程绝不许设这两个变量——一旦设了，
# 包里就没有生产地址，用户首启领不到 key。这个检查两头把关：
#   1. 每个非 debug APK 的 lib/*/*.so 里必须能找到两个生产网关域名（证明常量没被覆盖）；
#   2. so + dex 里必须找不到本地测试死地址 127.0.0.1:9（证明没把测试地址编进正式包）。
# 局限：assets 里的前端 JS 是 brotli 压缩，grep 不到明文，所以只查 so+dex；网关认领只
# 发生在 Rust 侧（前端没有认领路径），so 覆盖即足够。
#
# 放在哪、什么时候跑：.github/workflows/android-release.yml 的「Build split APKs and
# AABs」之后、cleartext 检查旁边，上传/发布产物之前；本地出正式包后也应手动跑一次。
#
# 用法：bash scripts/check-gateway-addresses.sh
# 退出码：0 = 全部 APK 合格；1 = 缺生产地址 / 混入测试地址 / 检查环境带了
#         PIXIE_GATEWAY_* / 找不到 release APK。
set -euo pipefail

# 正式包必须包含的生产域名（src-tauri/src/pixie_gateway.rs 两个常量的默认值）。
readonly PROD_PRIMARY="gateway.1forgen.site"
readonly PROD_FALLBACK="model-gateway.needle.workers.dev"
# 本地测试包专用死地址（docs/local-gateway-test-build.md 规定的唯一合法测试地址）。
readonly TEST_MARKER="127.0.0.1:9"

# 正式构建/检查环境不许出现编译期覆盖变量；带变量跑这个检查一律失败。
# （android-release.yml 不设它们；加这一道是防止以后有人往 workflow 或包装脚本里塞。）
if [ -n "${PIXIE_GATEWAY_PRIMARY_URL:-}" ] || [ -n "${PIXIE_GATEWAY_FALLBACK_URL:-}" ]; then
  echo "FAIL: 正式包检查环境带着 PIXIE_GATEWAY_* 变量，正式构建流程禁止设置它们" >&2
  exit 1
fi

root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/src-tauri/gen/android/app/build/outputs"

found=0
status=0
while IFS= read -r apk; do
  found=1
  name="$(basename "$apk")"
  # 1) so + dex 全文不得出现测试死地址（两类条目都是明文可 grep）。
  if unzip -p "$apk" 'lib/*/*.so' 'classes*.dex' 2>/dev/null | grep -aq "$TEST_MARKER"; then
    echo "FAIL: $name 里发现本地测试地址 $TEST_MARKER —— 测试包不能当正式包发" >&2
    status=1
  fi
  # 2) 原生库必须同时含有两个生产域名；缺任何一个 = 常量被编译期覆盖了。
  for host in "$PROD_PRIMARY" "$PROD_FALLBACK"; do
    if ! unzip -p "$apk" 'lib/*/*.so' 2>/dev/null | grep -aq "$host"; then
      echo "FAIL: $name 的原生库找不到生产网关地址 $host —— PIXIE_GATEWAY_* 可能被设置了，正式包禁止" >&2
      status=1
    fi
  done
done < <(find "$out" -type f -name '*.apk' ! -name '*debug*')

if [ "$found" != "1" ]; then
  echo "FAIL: no APK found under $out" >&2
  exit 1
fi
[ "$status" = "0" ] && echo "OK: all APKs carry production gateway addresses only"
exit "$status"
