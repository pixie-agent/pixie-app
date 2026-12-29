/**
 * .dockchips 不裁剪上弹层 —— E 验收缺陷②的 CSS 钉子（静态规则扫描）。
 *
 * 缺陷②:.dockchips 上的 overflow-x:auto 会把 overflow-y 也算成 auto
 * （CSS 规范:一轴非 visible,另一轴 visible 计算为 auto）,整行变成滚动
 * 容器,把从行内向上弹出的模型下拉（absolute, bottom: 100%+6px）裁掉。
 * 修复 = 该规则块不再声明任何 overflow;本测试扫描 .dockchips 规则体,
 * 钉住「任何 overflow 声明都不许回来」。
 *
 * 运行：node --test test/dockchips-css.test.mjs（Node 22.18+）
 */

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const css = readFileSync(new URL("../src/index.css", import.meta.url), "utf8");

/** 抽出某选择器规则块的声明体；无该规则时返回 null。 */
function ruleBody(source, selector) {
  const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const m = source.match(new RegExp(`^${escaped}\\s*\\{([^}]*)\\}`, "m"));
  return m?.[1] ?? null;
}

test(".dockchips 规则存在", () => {
  assert.ok(ruleBody(css, ".dockchips") !== null, "找不到 .dockchips 规则块");
});

test(".dockchips 不声明任何 overflow——上弹下拉不被双轴裁剪", () => {
  const body = ruleBody(css, ".dockchips");
  assert.ok(body !== null, "找不到 .dockchips 规则块");
  const m = body.match(/overflow(?:-x|-y)?\s*:/);
  assert.ok(
    !m,
    `.dockchips 又出现了 overflow 声明（任一轴非 visible 都会把另一轴算成 ` +
      `auto，裁掉向上弹出的模型下拉）：${m?.[0] ?? ""}`,
  );
});
