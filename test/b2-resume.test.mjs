/**
 * B2 一键继续（事项 23）—— 纯逻辑层测试。
 *
 * 覆盖两条管线:
 *  ① applyStreamBatch 的定向打补丁（targetMessageId）:续写期间流式增量必须
 *     落到被打断的原气泡上——后面可能有更新的消息;找不到目标时整批丢弃,
 *     绝不落到错误的消息上;不传目标时保持旧行为（最后一条 assistant）。
 *  ② settleRunningTools / settleInterruptedMessages:回合中断后,仍在途的
 *     工具步骤冻结为「已中断」（无动画、不红）,已完成步骤原样保留——
 *     续写时它们连同结果一起入上下文,不重跑（spec §3.1）。
 *
 * 运行：node --test test/b2-resume.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  applyStreamBatch,
  emptyStreamBatch,
  rebuildConversationIndex,
} from "../src/lib/streamBatch.ts";
import {
  settleInterruptedMessages,
  settleRunningTools,
} from "../src/lib/recovery.ts";

const WS = "/ws";

/** 一个会话:用户消息 + 一条续写中的旧气泡(continueMessage 已把它翻回
 *  streaming)+ 一条更新的完成气泡。 */
function stateWithInterrupted() {
  const state = {
    [WS]: [
      {
        id: "c1",
        title: "t",
        messages: [
          { id: "u1", role: "user", content: "问题一", timestamp: 1, status: "done" },
          {
            id: "a1",
            role: "assistant",
            content: "部分回",
            timestamp: 2,
            status: "streaming",
          },
          { id: "u2", role: "user", content: "问题二", timestamp: 3, status: "done" },
          {
            id: "a2",
            role: "assistant",
            content: "完整回答",
            timestamp: 4,
            status: "done",
          },
        ],
        createdAt: 0,
        updatedAt: 0,
        engine: "builtin",
      },
    ],
  };
  return state;
}

function newIndexRef(state) {
  const index = new Map();
  rebuildConversationIndex(state, index);
  return { current: index };
}

function batchWithText(text, eventType = "delta") {
  const batch = emptyStreamBatch();
  batch.textParts.push({ content: text, eventType });
  return batch;
}

function lastMessages(next) {
  return next[WS][0].messages;
}

// ---- ① 定向打补丁 ------------------------------------------------------

test("续写增量落到目标气泡，最后一条消息不动", () => {
  const prev = stateWithInterrupted();
  const indexRef = newIndexRef(prev);

  const next = applyStreamBatch(prev, "c1", batchWithText("文接上"), indexRef, "a1");

  const msgs = lastMessages(next);
  assert.equal(msgs[1].content, "部分回文接上", "目标气泡收到增量");
  assert.equal(msgs[3].content, "完整回答", "更晚的消息不被触碰");
});

test("目标不存在时整批丢弃，不落到最后一条", () => {
  const prev = stateWithInterrupted();
  const indexRef = newIndexRef(prev);

  const next = applyStreamBatch(prev, "c1", batchWithText("迷路文本"), indexRef, "ghost-id");

  const msgs = lastMessages(next);
  assert.equal(msgs[1], prev[WS][0].messages[1], "目标消息原引用(整批丢弃)");
  assert.equal(msgs[1].content, "部分回", "迷路文本不落到目标");
  assert.equal(msgs[3].content, "完整回答", "更不能落到最后一条");
});

test("不传目标时保持旧行为（补丁落最后一条）", () => {
  const state = {
    [WS]: [
      {
        id: "c1",
        title: "t",
        messages: [
          { id: "u1", role: "user", content: "问", timestamp: 1, status: "done" },
          { id: "a1", role: "assistant", content: "", timestamp: 2, status: "streaming" },
        ],
        createdAt: 0,
        updatedAt: 0,
        engine: "builtin",
      },
    ],
  };
  const indexRef = newIndexRef(state);

  const next = applyStreamBatch(state, "c1", batchWithText("增量"), indexRef);

  assert.equal(lastMessages(next)[1].content, "增量");
});

test("目标是最后一条时与旧行为等价", () => {
  const state = {
    [WS]: [
      {
        id: "c1",
        title: "t",
        messages: [
          { id: "u1", role: "user", content: "问", timestamp: 1, status: "done" },
          { id: "a1", role: "assistant", content: "部分", timestamp: 2, status: "streaming" },
        ],
        createdAt: 0,
        updatedAt: 0,
        engine: "builtin",
      },
    ],
  };
  const indexRef = newIndexRef(state);

  const next = applyStreamBatch(state, "c1", batchWithText("接上"), indexRef, "a1");

  assert.equal(lastMessages(next)[1].content, "部分接上");
});

test("终态后的目标批次不追加正文（streaming 守卫仍然生效）", () => {
  const prev = stateWithInterrupted();
  // 目标已翻回终态（如失败结算）：晚到的批次不得再写正文。
  prev[WS][0].messages[1].status = "interrupted";
  const indexRef = newIndexRef(prev);

  const next = applyStreamBatch(prev, "c1", batchWithText("迟到"), indexRef, "a1");

  // a1 是 interrupted(终态),增量被拒——翻终态前必须先 flush。
  assert.equal(lastMessages(next)[1].content, "部分回");
});

// ---- ② 工具步骤结算 ----------------------------------------------------

function toolsRow(...statuses) {
  return statuses.map((status, i) => ({
    id: `t${i}`,
    name: "ls",
    status,
    ...(status === "done" || status === "error" ? { result: "ok" } : {}),
  }));
}

test("settleRunningTools: running→interrupted,已完成步骤原样", () => {
  const tools = toolsRow("done", "running", "error");
  const settled = settleRunningTools(tools);

  assert.deepEqual(
    settled.map((t) => t.status),
    ["done", "interrupted", "error"],
  );
  assert.equal(settled[0].result, "ok", "已完成步骤的结果保留");
  assert.equal(settled[1].result, undefined, "在途步骤本就没有结果");
});

test("settleRunningTools: 没有在途步骤时返回原引用（避免无谓重渲染）", () => {
  const tools = toolsRow("done", "error");
  assert.equal(settleRunningTools(tools), tools);
  assert.equal(settleRunningTools(undefined), undefined);
});

test("settleInterruptedMessages: 有正文→interrupted,其 tools 一并结算", () => {
  const messages = [
    {
      id: "a1",
      role: "assistant",
      content: "部分",
      status: "streaming",
      tools: toolsRow("done", "running"),
    },
    {
      id: "a2",
      role: "assistant",
      content: "",
      status: "sending",
      tools: toolsRow("running"),
    },
    { id: "u1", role: "user", content: "问", status: "streaming", tools: toolsRow("running") },
  ];

  const settled = settleInterruptedMessages(messages);
  assert.equal(settled[0].status, "interrupted", "有正文→interrupted");
  assert.deepEqual(
    settled[0].tools.map((t) => t.status),
    ["done", "interrupted"],
  );
  assert.equal(settled[1].status, "error", "无正文→error");
  assert.deepEqual(
    settled[1].tools.map((t) => t.status),
    ["interrupted"],
  );
  assert.equal(settled[2].status, "streaming", "用户消息不经此路径");
  assert.deepEqual(settled[2].tools.map((t) => t.status), ["running"], "用户消息 tools 不动");
});
