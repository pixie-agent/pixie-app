/**
 * 扫码 UI 文案单测：验证扫码相关 i18n 键在 zh/en/ja 三语言下齐全且非空。
 * 「靠近一点」提示（remote.scanHintCloser）是扫码稳态化改动新增的键。
 *
 * 运行：npm run test:qr（node --test）
 */

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

const here = path.dirname(fileURLToPath(import.meta.url));
const locale = (lang) =>
  JSON.parse(readFileSync(path.join(here, "../src/i18n/locales", `${lang}.json`), "utf8"));

const SCAN_KEYS = [
  "scan",
  "scanTitle",
  "scanHint",
  "scanHintCloser",
  "scanStarting",
  "scanDenied",
  "scanOpenSettings",
  "scanFailed",
];

for (const lang of ["zh", "en", "ja"]) {
  test(`三语言扫码文案齐全（${lang}）`, () => {
    const remote = locale(lang).remote;
    for (const key of SCAN_KEYS) {
      assert.ok(typeof remote[key] === "string" && remote[key].length > 0, `${lang}.remote.${key} 缺失或为空`);
    }
  });
}

test("「靠近一点」提示确实做了三语言翻译（不是同一句话复制三份）", () => {
  const texts = new Set(["zh", "en", "ja"].map((lang) => locale(lang).remote.scanHintCloser));
  assert.equal(texts.size, 3);
});
