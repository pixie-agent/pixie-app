/**
 * 扫码层「页面 hidden 后延迟关闭」状态机的单测（src/lib/qrHiddenClose.ts）。
 *
 * 背景见该文件头注释：系统权限弹窗出现的一瞬也会 hidden，hidden 就立刻关层会让
 * 被拒后的「去设置」永远没机会显示；所以 hidden 只停相机，持续超过阈值才关层。
 *
 * 运行：pnpm test:qr（node --test；Node 22.18+ 默认支持 TS 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";
import { qrHiddenInit, qrHiddenStep, QR_LAYER_HIDDEN_CLOSE_MS } from "../src/lib/qrHiddenClose.ts";

const T = QR_LAYER_HIDDEN_CLOSE_MS; // 3000

test("常量：hidden 关层的阈值是 3 秒左右", () => {
  assert.ok(T >= 2000 && T <= 4000, `阈值应在 2-4 秒之间，实际 ${T}ms`);
});

test("可见时收到 visible/tick：不关层", () => {
  const s0 = qrHiddenInit();
  const v = qrHiddenStep(s0, { type: "visible", at: 100 });
  assert.equal(v.action, "none");
  assert.equal(v.state.hiddenSince, null);
  const k = qrHiddenStep(s0, { type: "tick", at: 99999 });
  assert.equal(k.action, "none");
});

test("hidden 不足阈值恢复可见：不关层（权限弹窗场景），状态复位", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 });
  assert.equal(h.state.hiddenSince, 0);
  const v = qrHiddenStep(h.state, { type: "visible", at: T - 1 });
  assert.equal(v.action, "none");
  assert.equal(v.state.hiddenSince, null);
});

test("hidden 恰好达到阈值恢复可见：关层（真的离开）", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 });
  const v = qrHiddenStep(h.state, { type: "visible", at: T });
  assert.equal(v.action, "close");
});

test("hidden 中 tick 到阈值：关层（定时器兜底）", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 });
  const k = qrHiddenStep(h.state, { type: "tick", at: T });
  assert.equal(k.action, "close");
});

test("hidden 中 tick 未到阈值：不关层", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 1000 });
  const k = qrHiddenStep(h.state, { type: "tick", at: 1000 + T - 1 });
  assert.equal(k.action, "none");
});

test("重复 hidden 事件：保持原起点，不重启计时", () => {
  const h1 = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 });
  const h2 = qrHiddenStep(h1.state, { type: "hidden", at: T - 500 });
  assert.equal(h2.action, "none");
  assert.equal(h2.state.hiddenSince, 0, "应保留第一次 hidden 的时刻");
  const k = qrHiddenStep(h2.state, { type: "tick", at: T });
  assert.equal(k.action, "close", "按第一次 hidden 起点计算，此时已达阈值");
});

test("短暂 hidden 恢复后，后续 tick 不再关层", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 });
  const v = qrHiddenStep(h.state, { type: "visible", at: 500 });
  assert.equal(v.action, "none");
  const k = qrHiddenStep(v.state, { type: "tick", at: 60000 });
  assert.equal(k.action, "none");
});

test("自定义阈值生效（参数可注入）", () => {
  const h = qrHiddenStep(qrHiddenInit(), { type: "hidden", at: 0 }, 5000);
  const v1 = qrHiddenStep(h.state, { type: "visible", at: 3000 }, 5000);
  assert.equal(v1.action, "none");
  const v2 = qrHiddenStep(h.state, { type: "visible", at: 5000 }, 5000);
  assert.equal(v2.action, "close");
});
