/**
 * 故事 H 第一步落盘调度单测（src/lib/historySave.ts）。
 *
 * 两组：
 * 1. 发送即落占位：withSentTurn + historySnapshot —— 发送那一刻、还没有任何
 *    流事件时，快照里已经有用户消息（「发送后立刻杀进程」不再丢整轮）。
 * 2. 防抖最长间隔：historySaveStep —— 尾随防抖之上加 3 秒上限；核心用例是
 *    「变更持续重置尾随计时，仍按上限落盘」（QA 量到的生成中丢轮根因）。
 *
 * 运行：pnpm test:history（node --test；Node 22.18+ 默认支持 TS 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";
import {
  HISTORY_SAVE_DEBOUNCE_MS,
  HISTORY_SAVE_MAX_WAIT_MS,
  historySaveInit,
  historySaveStep,
  historySnapshot,
  withSentTurn,
} from "../src/lib/historySave.ts";

const WS = "/tmp/pixie-test-ws";
const WS2 = "/tmp/pixie-test-ws-2";

let seq = 0;
function mkMsg(role, content, ts, status) {
  seq += 1;
  return { id: `m${seq}`, role, content, timestamp: ts, ...(status ? { status } : {}) };
}

function mkConv(id, messages, updatedAt) {
  return {
    id,
    title: `会话${id}`,
    messages,
    createdAt: 1000,
    updatedAt,
    engine: "builtin",
  };
}

// ---------------------------------------------------------------------------
// 第 1 组：发送即落占位
// ---------------------------------------------------------------------------

test("发送占位进入快照：用户消息 + 空流式回复都已在盘上（H1 核心属性）", () => {
  const conv = mkConv(
    "c1",
    [mkMsg("user", "上一轮的问题", 1000, "done"), mkMsg("assistant", "上一轮的回答", 1010, "done")],
    1010,
  );
  const all = { [WS]: [conv] };
  const userMsg = mkMsg("user", "刚发送的问题", 2000, "done");
  const assistantMsg = mkMsg("assistant", "", 2000, "streaming");

  const next = withSentTurn(all, WS, "c1", userMsg, assistantMsg, null);
  assert.equal(next[WS][0].messages.length, 4);
  assert.equal(next[WS][0].messages[2].id, userMsg.id);
  assert.equal(next[WS][0].messages[2].content, "刚发送的问题");
  assert.equal(next[WS][0].messages[3].role, "assistant");
  assert.equal(next[WS][0].messages[3].content, "", "此刻还没有任何助手正文");
  assert.equal(next[WS][0].messages[3].status, "streaming");

  // 落盘快照（setHistory 的入参）里同样看得到用户消息。
  const snap = historySnapshot(next);
  assert.equal(snap.length, 1);
  assert.equal(snap[0].workspaceId, WS);
  assert.equal(snap[0].conversation.messages[2].content, "刚发送的问题");
});

test("首轮发送用新标题命名会话；非首轮保留原标题", () => {
  const empty = mkConv("c2", [], 500);
  const u = mkMsg("user", "第一问", 2000, "done");
  const a = mkMsg("assistant", "", 2000, "streaming");
  const r1 = withSentTurn({ [WS]: [empty] }, WS, "c2", u, a, "新的标题");
  assert.equal(r1[WS][0].title, "新的标题");
  assert.equal(r1[WS][0].messages.length, 2);

  const titled = mkConv("c3", [mkMsg("user", "旧问题", 500, "done"), mkMsg("assistant", "旧回答", 510, "done")], 510);
  const r2 = withSentTurn({ [WS]: [titled] }, WS, "c3", u, a, null);
  assert.equal(r2[WS][0].title, "会话c3", "newTitle=null 时保留原标题");
  assert.equal(r2[WS][0].messages.length, 4);
});

test("只动目标会话：其他会话/工作区原样（引用不变），目标 updatedAt=发送时刻", () => {
  const target = mkConv("c1", [], 500);
  const other = mkConv("c2", [mkMsg("user", "别动我", 500, "done")], 500);
  const otherWs = mkConv("c9", [], 500);
  const all = { [WS]: [target, other], [WS2]: [otherWs] };
  const u = mkMsg("user", "新问题", 2000, "done");
  const a = mkMsg("assistant", "", 2000, "streaming");

  const next = withSentTurn(all, WS, "c1", u, a, null);
  assert.equal(next[WS][1], other, "同工作区其他会话引用不变");
  assert.equal(next[WS2][0], otherWs, "其他工作区原样");
  assert.equal(next[WS][0].updatedAt, 2000, "updatedAt 取消息时刻");
});

test("快照排序：最近更新的会话排最前（发送中的会话在最前）", () => {
  const old1 = mkConv("c1", [], 100);
  const old2 = mkConv("c2", [], 200);
  const u = mkMsg("user", "q", 3000, "done");
  const a = mkMsg("assistant", "", 3000, "streaming");
  const snap = historySnapshot(withSentTurn({ [WS]: [old1, old2] }, WS, "c1", u, a, null));
  assert.deepEqual(
    snap.map((e) => e.conversation.id),
    ["c1", "c2"],
    "刚发送的 c1（updatedAt=3000）排最前",
  );
});

// ---------------------------------------------------------------------------
// 第 2 组：防抖最长间隔
// ---------------------------------------------------------------------------

test("常量：尾随防抖 2 秒；上限 3 秒，落在验收要求的 2-4 秒档", () => {
  assert.equal(HISTORY_SAVE_DEBOUNCE_MS, 2000);
  assert.equal(HISTORY_SAVE_MAX_WAIT_MS, 3000);
  assert.ok(HISTORY_SAVE_MAX_WAIT_MS >= 2000 && HISTORY_SAVE_MAX_WAIT_MS <= 4000);
});

test("生成中单次变更：按尾随防抖落盘（原有行为保持）", () => {
  const r = historySaveStep(historySaveInit(), { type: "change", at: 0 });
  assert.equal(r.action, "none");
  assert.equal(r.timerMs, HISTORY_SAVE_DEBOUNCE_MS);
  assert.equal(r.state.dirtySince, 0);

  // 装定的定时器到点（期间没有新变更）→ 落盘，脏轮清零。
  const tick = historySaveStep(r.state, { type: "tick" });
  assert.equal(tick.action, "persist");
  assert.equal(tick.state.dirtySince, null);
  assert.equal(tick.timerMs, null);
});

test("核心用例：变更持续重置尾随计时，仍按 3 秒上限强制落盘", () => {
  // 模拟流式输出：每 100ms 一次变更，尾随定时器每次都被清掉重装，
  // tick 永远等不到 —— 修复前这种流会一直拖到回合结束才落盘。
  let s = historySaveInit();
  const persists = [];
  let streakStart = null;
  for (let t = 0; t <= 7000; t += 100) {
    const r = historySaveStep(s, { type: "change", at: t });
    s = r.state;
    if (r.action === "persist") {
      persists.push(t);
      streakStart = null;
    } else {
      if (streakStart === null) streakStart = r.state.dirtySince;
      // 不变量：装定的定时器最迟在「脏轮起点 + 上限」到点——上限不被重置推迟。
      assert.ok(
        t + r.timerMs <= streakStart + HISTORY_SAVE_MAX_WAIT_MS,
        `t=${t} timerMs=${r.timerMs} 超出脏轮上限`,
      );
    }
  }
  // 第一脏轮 0 起算 → 3000 落盘；新脏轮 3100 起算 → 6100 落盘。
  assert.deepEqual(persists, [3000, 6100]);
  assert.ok(persists[1] - persists[0] <= 4000, "落盘节奏不超过 4 秒");
});

test("变更停止：最后一次变更 2 秒后尾随落盘（不等到上限）", () => {
  let s = historySaveInit();
  let r = historySaveStep(s, { type: "change", at: 0 });
  s = r.state;
  r = historySaveStep(s, { type: "change", at: 500 });
  assert.equal(r.action, "none");
  assert.equal(r.timerMs, HISTORY_SAVE_DEBOUNCE_MS, "尾随窗口整 2 秒");
  // 装定时刻 500 + 2000 = 2500 < 脏轮上限 3000：尾随先到，按尾随落。
  assert.ok(500 + r.timerMs <= 0 + HISTORY_SAVE_MAX_WAIT_MS);
  const tick = historySaveStep(r.state, { type: "tick" });
  assert.equal(tick.action, "persist");
});

test("落盘后新脏轮整窗重算：不继承上一轮的已脏时长", () => {
  let s = historySaveInit();
  const r1 = historySaveStep(s, { type: "change", at: 0 });
  s = r1.state;
  const done = historySaveStep(s, { type: "tick" }); // 2000 落盘
  assert.equal(done.action, "persist");
  const r2 = historySaveStep(done.state, { type: "change", at: 2100 });
  assert.equal(r2.action, "none");
  assert.equal(r2.timerMs, HISTORY_SAVE_DEBOUNCE_MS, "新脏轮拿完整 2 秒尾随");
  assert.equal(r2.state.dirtySince, 2100);
});

test("已脏超过上限的变更到达：立即落盘，不装定时器", () => {
  // 现实对应：定时器被卸载清理/未装上的窗口里，变更迟迟才进 effect。
  let s = historySaveInit();
  const r1 = historySaveStep(s, { type: "change", at: 0 });
  s = r1.state;
  const r2 = historySaveStep(s, { type: "change", at: 3500 });
  assert.equal(r2.action, "persist", "脏轮已超 3 秒上限，就地落盘");
  assert.equal(r2.timerMs, null);
  assert.equal(r2.state.dirtySince, null);
});

test("flush（空闲/回合终态）：立即落盘并清脏轮", () => {
  let s = historySaveInit();
  const r1 = historySaveStep(s, { type: "change", at: 100 });
  s = r1.state;
  const r2 = historySaveStep(s, { type: "flush" });
  assert.equal(r2.action, "persist");
  assert.equal(r2.state.dirtySince, null);
  assert.equal(r2.timerMs, null);
});
