/**
 * B3 重新回答（事项 24）—— 纯逻辑层测试。
 *
 * 「重新回答」＝旧重试语义（丢弃该轮、按原始用户消息整轮重生成,无确认
 * 弹窗）,挂在消息操作行 复制 · 重新回答 · 删除 的原「重试」槽位（PO 决议 5,
 * spec §2.1）。出现范围按 PO 决议 e448 收窄:
 *  · 只挂最近一条中断/失败的回复（interrupted / error）;
 *  · 且它必须仍是会话最后一条消息——更早的失败消息后面可能已有新的对话,
 *    整轮重生成会连带删掉它们（隐形破坏）,不给入口;
 *  · 挂点上的原始提问 = 它之前最近的一条 user 消息。
 *
 * 运行：node --test test/b3-restart.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

import {
  nearestUserBefore,
  processHeadInterrupted,
  restartTargetMessage,
} from "../src/lib/recovery.ts";

const here = dirname(fileURLToPath(import.meta.url));

function msg(id, role, status, content = "正文") {
  return { id, role, content, timestamp: 1, ...(status ? { status } : {}) };
}

/** 用户提问 + 一条失败的回复（会话尾）,再可选追加更后面的消息。 */
function conv(tail) {
  return [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "interrupted", "部分回"),
    ...(tail ?? []),
  ];
}

test("interrupted 且是最后一条 → 挂点就是它", () => {
  assert.equal(restartTargetMessage(conv()), "a1");
});

test("interrupted 但无正文 → 仍是挂点（渲染为错误块的场景）", () => {
  const messages = [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "interrupted", ""),
  ];
  assert.equal(restartTargetMessage(messages), "a1");
});

test("error 状态（红色错误块场景）→ 挂点", () => {
  const messages = [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "error", ""),
  ];
  assert.equal(restartTargetMessage(messages), "a1");
});

test("失败消息后面还有新对话（更早的失败）→ 不给入口", () => {
  const messages = conv([
    msg("u2", "user", "done", "问题二"),
    msg("a2", "assistant", "done", "完整回答"),
  ]);
  // a1 是「更早的失败消息」:整轮重生成会删掉 u2/a2,入口必须消失。
  assert.equal(restartTargetMessage(messages), null);
});

test("最后一条已完成 → 无挂点", () => {
  const messages = conv([msg("a2", "assistant", "done", "完整回答")]);
  assert.equal(restartTargetMessage(messages), null);
});

test("最后一条是用户消息 → 无挂点", () => {
  assert.equal(restartTargetMessage(conv([msg("u2", "user", "done", "补充")])), null);
});

test("仍在生成中（streaming）→ 无挂点", () => {
  const messages = [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "streaming", "写到一半"),
  ];
  assert.equal(restartTargetMessage(messages), null);
});

test("空会话 → 无挂点", () => {
  assert.equal(restartTargetMessage([]), null);
});

test("挂点的原始提问 = 它之前最近的一条 user 消息", () => {
  const messages = [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "done", "答一"),
    msg("u2", "user", "done", "问题二"),
    msg("a2", "assistant", "error", ""),
  ];
  const target = restartTargetMessage(messages);
  assert.equal(target, "a2");
  const user = nearestUserBefore(messages, messages.findIndex((m) => m.id === target));
  assert.equal(user?.id, "u2");
});

test("前面没有 user 消息 → 找不到原始提问", () => {
  const messages = [msg("a1", "assistant", "error", "")];
  assert.equal(nearestUserBefore(messages, 0), null);
});

test("nearestUserBefore 跳过中间的 assistant 消息", () => {
  const messages = [
    msg("u1", "user", "done", "问题一"),
    msg("a1", "assistant", "done", "答一"),
    msg("a2", "assistant", "interrupted", "部分回"),
  ];
  assert.equal(nearestUserBefore(messages, 2)?.id, "u1");
});

test("i18n: recovery.restart 三语齐全", () => {
  const expect = { zh: "重新回答", en: "Regenerate", ja: "再生成" };
  for (const [code, val] of Object.entries(expect)) {
    const p = join(here, "..", "src", "i18n", "locales", `${code}.json`);
    const d = JSON.parse(readFileSync(p, "utf-8"));
    assert.equal(d.recovery?.restart, val, `${code}.json recovery.restart`);
  }
});

// ---------------------------------------------------------------------------
// 过程卡头部中断态判定（设计师观察①,spec v1.2 §3.1）:error 收尾但留有
// 中断步骤的回合,头部也要按「处理中断了」渲染,与行内「已中断」一致。
// ---------------------------------------------------------------------------

function toolsOf(...statuses) {
  return statuses.map((s, i) => ({ id: `t${i}`, name: "bash", status: s }));
}

test("头部:interrupted 收尾 + 中断步骤 → 中断态（B2 既有口径）", () => {
  assert.equal(processHeadInterrupted(false, "interrupted", toolsOf("done", "interrupted")), true);
});

test("头部:error 收尾 + 中断步骤 → 中断态（观察①修的口径不一致）", () => {
  assert.equal(processHeadInterrupted(false, "error", toolsOf("done", "interrupted")), true);
});

test("头部:done 收尾但残留旧中断行（续写跑完）→ 完成态", () => {
  assert.equal(processHeadInterrupted(false, "done", toolsOf("done", "interrupted")), false);
});

test("头部:还有在跑步骤 → 运行中优先", () => {
  assert.equal(processHeadInterrupted(true, "interrupted", toolsOf("running")), false);
  assert.equal(processHeadInterrupted(true, "error", toolsOf("running", "interrupted")), false);
});

test("头部:失败但没有中断步骤 → 不按中断态", () => {
  assert.equal(processHeadInterrupted(false, "error", toolsOf("done")), false);
  assert.equal(processHeadInterrupted(false, "interrupted", undefined), false);
});

test("头部:遗留消息无 status → 完成态（旧行为不变）", () => {
  assert.equal(processHeadInterrupted(false, undefined, toolsOf("interrupted")), false);
});
