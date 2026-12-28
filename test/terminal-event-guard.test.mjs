/**
 * 缺陷③ 终态守卫单测（src/lib/generationTracking.ts 的 terminalEventPatchable）。
 *
 * 不变式：看门狗/预算/划掉任务归位与冷启动 settle（interruptedStatusFor 口径）
 * 写下的 interrupted（及空正文结算的 error）不允许被晚到的终态事件
 * （agent-done / agent-error / invoke 返回 / invoke 失败）改写；
 * 新 turn 的占位消息（sending/streaming）照常被自己的终态事件结算。
 *
 * 这是对 useChat.ts 五个补丁点（u2 状态、u2 KB 块、u3、invoke 返回、invoke 失败）
 * 共用守卫的逻辑等价覆盖——补丁点全部收敛到同一个纯函数。
 *
 * 运行：node --test test/terminal-event-guard.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  interruptedStatusFor,
  terminalEventPatchable,
} from "../src/lib/generationTracking.ts";

/** useChat.ts 五个补丁点形状的忠实迷你版：终态事件打到消息上时的判定。 */
function applyTerminalEvent(message, incoming) {
  if (message.role !== "assistant" || !terminalEventPatchable(message.status)) {
    return message; // 守卫：原样保留（状态与正文都不动）
  }
  return { ...message, status: incoming };
}

/** 模拟归位（native __pixieOnGenerationStopped / recovery.ts settle 的共同口径）。 */
function settleLikeNative(message) {
  return { ...message, status: interruptedStatusFor(message.content) };
}

test("形态 a：归位后流断了——interrupted 不被晚到的 error 冲成错误块", () => {
  const settled = settleLikeNative({
    id: "m1", role: "assistant", content: "第1句：…\n第2句：…", status: "streaming",
  });
  assert.equal(settled.status, "interrupted");

  const after = applyTerminalEvent(settled, "error");
  assert.equal(after.status, "interrupted");
  assert.equal(after.content, "第1句：…\n第2句：…");
});

test("形态 b：归位后 zombie turn 跑完——interrupted 不被 done 冲成完成、正文不被全文替换", () => {
  const settled = settleLikeNative({
    id: "m2", role: "assistant", content: "第1句：部分内容", status: "streaming",
  });
  assert.equal(settled.status, "interrupted");

  const after = applyTerminalEvent(settled, "done");
  assert.equal(after.status, "interrupted");
  // u2 的 content 覆盖与状态改写同守卫：正文保持归位时的部分内容
  assert.equal(after.content, "第1句：部分内容");
});

test("新 turn 不被挡：sending/streaming 占位照常被自己的终态事件结算", () => {
  const placeholder = { id: "m3", role: "assistant", content: "", status: "streaming" };
  assert.equal(terminalEventPatchable(placeholder.status), true);
  assert.equal(applyTerminalEvent(placeholder, "done").status, "done");

  const sending = { id: "m4", role: "assistant", content: "", status: "sending" };
  assert.equal(terminalEventPatchable(sending.status), true);
  assert.equal(applyTerminalEvent(sending, "error").status, "error");
});

test("空正文归位结算的 error 同样受守卫：不被晚到 done 美化成完成", () => {
  const settled = settleLikeNative({
    id: "m5", role: "assistant", content: "  \n", status: "streaming",
  });
  assert.equal(settled.status, "error");
  assert.equal(applyTerminalEvent(settled, "done").status, "error");
  assert.equal(applyTerminalEvent(settled, "error").status, "error"); // 幂等空过
});

test("终态互不覆盖：done 不被晚到 error 翻案，error 不被晚到 done 美化", () => {
  const doneMsg = { id: "m6", role: "assistant", content: "完整回答", status: "done" };
  assert.equal(applyTerminalEvent(doneMsg, "error").status, "done");

  const errMsg = { id: "m7", role: "assistant", content: "", status: "error" };
  assert.equal(applyTerminalEvent(errMsg, "done").status, "error");
});

test("无 status 的遗留消息保持旧行为：视为在途、可被终态事件结算", () => {
  const legacy = { id: "m8", role: "assistant", content: "" };
  assert.equal(terminalEventPatchable(legacy.status), true);
  assert.equal(applyTerminalEvent(legacy, "done").status, "done");
});

test("用户消息与守卫无关：无论 status 如何都不经此路径（辅助断言）", () => {
  const userMsg = { id: "m9", role: "user", content: "问", status: "streaming" };
  assert.equal(applyTerminalEvent(userMsg, "done"), userMsg); // 同一对象原样返回
});
