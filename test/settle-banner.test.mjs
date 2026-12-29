/**
 * settle-banner-fix：归位来源 vs 真断流分类单测（src/lib/generationTracking.ts
 * 的 lateErrorIsSettleEcho）。
 *
 * 口径（PO R1/R3，QA run-log 5a1900f-2026-12-29 的 R6b/R6c/A-10a 三段实测）：
 * 看门狗/预算/划任务归位都会切断引擎流，后端随后必然报
 * 「stream ended before message_stop」→ 晚到 agent-error。这条错误是归位的
 * 必然回声：
 *  - 归位来源（消息已被终态收口）：不得弹「回答中途断了，请重试。」红横幅
 *    （与消息框「内容已保留，点继续接着写」语义相反，横幅重试丢已生成内容）；
 *  - 真断流来源（消息仍在途）：必须照常弹横幅，不得吞真错误。
 *
 * 判据与缺陷③终态守卫 terminalEventPatchable 同源。本文件同时锁定两者的
 * 一致性：所有显式终态（interrupted/error/done）都判回声，所有在途
 * （sending/streaming/undefined）都判真失败。
 *
 * 运行：pnpm test（node --test；窗口约束下本机未跑，PR 并 main 时跑 ci.yml
 * 前端检查或窗口过后本地 pnpm test）。
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  interruptedStatusFor,
  lateErrorIsSettleEcho,
  terminalEventPatchable,
} from "../src/lib/generationTracking.ts";

test("真断流：消息仍在途（streaming）→ 不是归位回声，弹横幅（R3）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "streaming"), false);
});

test("真断流：消息仍在途（sending）→ 不是归位回声，弹横幅（R3）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "sending"), false);
});

test("真断流：无状态遗留消息（undefined）→ 保守按真失败弹横幅（R3）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", undefined), false);
});

test("归位回声：已归位 interrupted（R6b/R6c/A-10a 形态）→ 不弹横幅（R1）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "interrupted"), true);
});

test("归位回声：归位时无正文结算成 error → 不弹横幅（R1）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "error"), true);
});

test("归位回声：手动停止乐观结算成 done → 不弹横幅（R1）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "done"), true);
});

test("异常形状：会话无消息/最后是用户消息 → 无从判回声，按真失败弹横幅（不吞错）", () => {
  assert.equal(lateErrorIsSettleEcho(undefined, undefined), false);
  assert.equal(lateErrorIsSettleEcho(undefined, "interrupted"), false);
  assert.equal(lateErrorIsSettleEcho("user", "streaming"), false);
  assert.equal(lateErrorIsSettleEcho("user", "interrupted"), false);
});

test("分类与缺陷③终态守卫同源：显式终态=不可结算=回声，在途=可结算=真失败", () => {
  const statuses = ["done", "error", "interrupted", "streaming", "sending", undefined];
  for (const status of statuses) {
    assert.equal(
      lateErrorIsSettleEcho("assistant", status),
      !terminalEventPatchable(status),
      `status=${String(status)}`,
    );
  }
});

test("归位结算口径回归：有正文 → interrupted，无正文 → error（都是显式终态=回声）", () => {
  assert.equal(interruptedStatusFor("已生成的部分内容"), "interrupted");
  assert.equal(interruptedStatusFor("   "), "error");
  assert.equal(lateErrorIsSettleEcho("assistant", interruptedStatusFor("部分内容")), true);
  assert.equal(lateErrorIsSettleEcho("assistant", interruptedStatusFor("")), true);
});

// ------------------------------------------------------------------
// B2-8 口径钉（PO 裁决）：agent-error 回声判据的「判谁」选择规则。
// 规则本体 3 行内联在 useChat.ts agent-error 监听器（hook 无法被 node --test
// 直测，import react/@tauri）；这里用判据原语把三分支的期望结果钉成可执行
// 断言，选择规则改动时以此为对照：
//   ① 有续写目标 → 按目标那条消息的状态判（在途=弹，已收口=回声不弹）；
//   ② 无续写目标 → 维持看末条（R1 原口径原样保留）；
//   ③ 横幅与 B2 气泡回填同时给、不互斥。
test("B2-8：续写较早消息（目标在途 streaming）遇真失败 → 按目标判=弹横幅；旧末条判据会误判回声吞横幅（修的动因）", () => {
  // 场景：目标气泡在中间（continueMessage findIndex 定位，前后消息不动），
  // 后面还有已收口消息（末条 done）。同一时刻两个判据的判定分歧即本次修复。
  assert.equal(lateErrorIsSettleEcho("assistant", "streaming"), false); // 修后取目标 → 弹
  assert.equal(lateErrorIsSettleEcho("assistant", "done"), true);       // 旧取末条 → 吞（错）
});

test("B2-8：续写目标已被归位收口（interrupted）再报错 → 按目标判=回声不弹", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "interrupted"), true);
});

test("B2-8：目标消息查不到（会话重载等）→ undefined 按真失败弹横幅（不吞错）", () => {
  assert.equal(lateErrorIsSettleEcho(undefined, undefined), false);
});

test("无续写目标（普通发送/重试，目标必是末条）→ 维持看末条：归位收口不弹、在途真失败弹（R1/R3 原样保留）", () => {
  assert.equal(lateErrorIsSettleEcho("assistant", "interrupted"), true);  // R6b/R6c/A-10a 不回归
  assert.equal(lateErrorIsSettleEcho("assistant", "streaming"), false);   // R3 真失败照常弹
});
