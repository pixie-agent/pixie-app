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

// ---- 权限请求窗口（permStart/permEnd）：请求进行中的 hidden 是系统弹窗造成的，不计时 ----

test("权限请求进行中：hidden 超过阈值也不关层（首次安装读弹窗 5 秒+）", () => {
  const p = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  assert.equal(p.action, "none");
  assert.equal(p.state.permPending, true);
  assert.equal(p.state.hiddenSince, null, "进入请求窗口时 hidden 计时应清零");
  // 弹窗顶上来（hidden），用户读了很久
  const h = qrHiddenStep(p.state, { type: "hidden", at: 100 });
  assert.equal(h.action, "none");
  assert.equal(h.state.hiddenSince, null, "请求进行中的 hidden 不计时");
  const k = qrHiddenStep(h.state, { type: "tick", at: 100 + T + 50000 });
  assert.equal(k.action, "none", "请求进行中定时器兜底也不许关层");
  const v = qrHiddenStep(k.state, { type: "visible", at: 100 + T + 50001 });
  assert.equal(v.action, "none", "visible 也不许关层，窗口还没结束");
  assert.equal(v.state.permPending, true, "窗口仍保持，等 permEnd");
});

test("权限请求结束后：再 hidden 超过阈值才关层（照旧规则）", () => {
  const p = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const e = qrHiddenStep(p.state, { type: "permEnd", at: 100 });
  assert.equal(e.action, "none");
  assert.equal(e.state.permPending, false);
  assert.equal(e.state.hiddenSince, null);
  // 请求结束后用户真的离开：hidden ≥ 阈值 → 关
  const h = qrHiddenStep(e.state, { type: "hidden", at: 1000 });
  const k = qrHiddenStep(h.state, { type: "tick", at: 1000 + T });
  assert.equal(k.action, "close");
  // 同样，恢复可见时也关
  const p2 = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const e2 = qrHiddenStep(p2.state, { type: "permEnd", at: 100 });
  const h2 = qrHiddenStep(e2.state, { type: "hidden", at: 1000 });
  const v2 = qrHiddenStep(h2.state, { type: "visible", at: 1000 + T });
  assert.equal(v2.action, "close");
});

test("权限请求失败且页面可见：不关层、窗口复位（恢复由调用方显示被拒态）", () => {
  const p = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const e = qrHiddenStep(p.state, { type: "permEnd", at: 500 });
  assert.equal(e.action, "none", "请求失败本身不关层");
  assert.equal(e.state.permPending, false);
  assert.equal(e.state.hiddenSince, null);
  // 失败后一切照旧：hidden 超阈值照常关层
  const h = qrHiddenStep(e.state, { type: "hidden", at: 600 });
  const v = qrHiddenStep(h.state, { type: "visible", at: 600 + T });
  assert.equal(v.action, "close");
});

test("弹窗里读 30 秒再拒绝：弹窗时间不计入 hidden（回归上轮报的偏差②）", () => {
  const p = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const h = qrHiddenStep(p.state, { type: "hidden", at: 100 }); // 弹窗顶上来
  const e = qrHiddenStep(h.state, { type: "permEnd", at: 30_100 }); // 用户读了 30 秒点了拒绝
  const v = qrHiddenStep(e.state, { type: "visible", at: 30_150 });
  assert.equal(v.action, "none", "弹窗停留时间不许带入关层判定，层必须留着显示去设置");
  assert.equal(v.state.hiddenSince, null);
});

test("permEnd 时仍 hidden：补发 hidden 后从那一刻重新起算（调用方契约）", () => {
  const p = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const h = qrHiddenStep(p.state, { type: "hidden", at: 100 });
  const e = qrHiddenStep(h.state, { type: "permEnd", at: 30_000 });
  assert.equal(e.state.hiddenSince, null, "permEnd 清零计时");
  const h2 = qrHiddenStep(e.state, { type: "hidden", at: 30_000 }); // 页面仍 hidden，补发
  const v1 = qrHiddenStep(h2.state, { type: "visible", at: 30_000 + T - 1 });
  assert.equal(v1.action, "none");
  const v2 = qrHiddenStep(h2.state, { type: "visible", at: 30_000 + T });
  assert.equal(v2.action, "close", "从 permEnd 那刻起算，满阈值才关");
});

test("请求窗口内 hidden/visible 来回闪：层不关、窗口不丢", () => {
  let s = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 }).state;
  for (let i = 0; i < 5; i++) {
    s = qrHiddenStep(s, { type: "hidden", at: i * 4000 }).state;
    const v = qrHiddenStep(s, { type: "visible", at: i * 4000 + 200 });
    assert.equal(v.action, "none");
    s = v.state;
  }
  assert.equal(s.permPending, true, "窗口仍在等结果");
});

test("重复 permStart 幂等；未请求时 permEnd 不动状态", () => {
  const p1 = qrHiddenStep(qrHiddenInit(), { type: "permStart", at: 0 });
  const p2 = qrHiddenStep(p1.state, { type: "permStart", at: 10 });
  assert.deepEqual(p2.state, p1.state);
  const e0 = qrHiddenStep(qrHiddenInit(), { type: "permEnd", at: 10 });
  assert.equal(e0.state.permPending, false);
  assert.equal(e0.state.hiddenSince, null);
});
