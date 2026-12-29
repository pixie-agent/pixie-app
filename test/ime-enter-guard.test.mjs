/**
 * IME 组字回车守卫（src/lib/imeEnterGuard.ts）的单测。
 *
 * 背景见该文件头注释：Gboard 中文、三星键盘等输入法的部分流程里 compositionend
 * 先于「确认回车」的 keydown 到达（isComposing 已 false、keyCode 已 13），
 * 仅靠组字中信号拦不住，需要「刚结束窗口」兜底。
 *
 * 运行：pnpm test:ime（node --test；Node 22.18+ 默认支持 TS 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";
import {
  IME_COMPOSITION_END_GRACE_MS,
  noteCompositionEnd,
  isImeEnter,
} from "../src/lib/imeEnterGuard.ts";

const G = IME_COMPOSITION_END_GRACE_MS;
// 守卫按元素隔离（WeakMap key），测试用任意对象当假元素即可。
const el = {};

test("常量：grace 窗口在 100-300ms 量级", () => {
  assert.ok(G >= 100 && G <= 300, `窗口应取 100-300ms 量级，实际 ${G}ms`);
});

test("组字进行中：isComposing=true 的回车拦截", () => {
  assert.equal(isImeEnter(el, { isComposing: true, keyCode: 13 }, 1000), true);
  // 没有任何组字痕迹也应拦（信号本身足够，与时间戳无关）。
  assert.equal(isImeEnter(null, { isComposing: true, keyCode: 13 }, 1000), true);
});

test("keyCode 229 的回车拦截（Windows/部分 WebView 的组字标记）", () => {
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 229 }, 1000), true);
  assert.equal(isImeEnter(null, { isComposing: false, keyCode: 229 }, 1000), true);
});

test("无组字痕迹：普通回车放行（非组字回车保持发送现状）", () => {
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000), false);
  assert.equal(isImeEnter(null, { isComposing: false, keyCode: 13 }, 1000), false);
});

test("compositionend 后窗口内：确认回车拦截（Gboard/三星漏网场景）", () => {
  noteCompositionEnd(el, 1000);
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000 + 1), true);
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000 + G - 1), true);
  // 窗口边界行为自证：跨过窗口即放行。
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000 + G), false);
});

test("compositionend 窗口过后：回车放行（组完字立刻想发的正常回车不被误杀）", () => {
  noteCompositionEnd(el, 1000);
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000 + G + 50), false);
  assert.equal(isImeEnter(el, { isComposing: false, keyCode: 13 }, 1000 + 10 * G), false);
});

test("状态按元素隔离：不同输入框互不影响", () => {
  const a = {};
  const b = {};
  noteCompositionEnd(a, 1000);
  assert.equal(isImeEnter(b, { isComposing: false, keyCode: 13 }, 1010), false);
  assert.equal(isImeEnter(a, { isComposing: false, keyCode: 13 }, 1010), true);
});

test("模拟 Gboard 中文完整序列：组字→compositionend→确认回车→再次回车", () => {
  const box = {};
  // t=2000 组字开始（isComposing=true），守卫只看 keydown，这里仅给事件序列。
  assert.equal(isImeEnter(box, { isComposing: true, keyCode: 229 }, 2000), true);
  // t=2050 IME 提交：compositionend 先到。
  noteCompositionEnd(box, 2050);
  // t=2058 紧随的确认回车（isComposing 已 false、keyCode 已 13）——两个老信号兜不住的漏网回车。
  assert.equal(isImeEnter(box, { isComposing: false, keyCode: 13 }, 2058), true);
  // t=2250 用户自己再按回车发送——放行。
  assert.equal(isImeEnter(box, { isComposing: false, keyCode: 13 }, 2250), false);
});

test("多次组字：新一次 compositionend 覆盖旧时间戳", () => {
  const box = {};
  noteCompositionEnd(box, 1000);
  noteCompositionEnd(box, 5000);
  assert.equal(isImeEnter(box, { isComposing: false, keyCode: 13 }, 5100), true);
  assert.equal(isImeEnter(box, { isComposing: false, keyCode: 13 }, 5160), false);
});

test("shift+回车等非提交路径不受守卫影响（调用方分支仍在守卫之外）", () => {
  // 守卫只回答「是否组字回车」，不做 shift 判断；这里验证 isComposing=true 时无论什么键码都拦。
  assert.equal(isImeEnter(el, { isComposing: true, keyCode: 0 }, 1000), true);
});
