/**
 * B1 冷启动归位单测：验证历史加载后 mid-flight 助手消息的归位规则。
 *
 * 规则（lib/recovery.ts，2026-12-28 PO 决议 #4）：
 *  - 仍有部分正文 → status "interrupted"（保留正文，渲染中断条）；
 *  - 一字未出（空正文）→ status "error"（走现有红色错误块，不新增状态）；
 *  - 其余消息（用户消息、done/error 消息、运行中占位等）一律不动。
 *
 * 运行：npm run test（node --test；依赖 node ≥22.18 的默认 TS type-stripping
 * 直接加载 src/lib/recovery.ts）
 */

import test from "node:test";
import assert from "node:assert/strict";
import {
  settleInterruptedMessages,
  settleInterruptedConversations,
} from "../src/lib/recovery.ts";

const msg = (over) => ({
  id: "m-" + Math.random().toString(36).slice(2),
  role: "assistant",
  content: "",
  timestamp: 1_700_000_000_000,
  ...over,
});

test("带部分正文的 streaming 消息归位为 interrupted，正文原样保留", () => {
  const out = settleInterruptedMessages([
    msg({ content: "已经整理好了。第一章：……", status: "streaming" }),
  ]);
  assert.equal(out[0].status, "interrupted");
  assert.equal(out[0].content, "已经整理好了。第一章：……");
});

test("空正文的 streaming 消息归位为 error（走现有错误块，不新增状态）", () => {
  const out = settleInterruptedMessages([msg({ content: "", status: "streaming" })]);
  assert.equal(out[0].status, "error");
});

test("sending 状态与纯空白正文同样归位（sending→error）", () => {
  const out = settleInterruptedMessages([
    msg({ status: "sending" }),
    msg({ content: "   \n  ", status: "sending" }),
    msg({ content: "有字", status: "sending" }),
  ]);
  assert.equal(out[0].status, "error");
  assert.equal(out[1].status, "error");
  assert.equal(out[2].status, "interrupted");
});

test("用户消息与 done/error 消息不受影响", () => {
  const inMsgs = [
    msg({ role: "user", content: "问题", status: "done" }),
    msg({ content: "完整回答", status: "done" }),
    msg({ content: "出错了", status: "error" }),
    msg({ content: "无状态消息" }),
  ];
  const out = settleInterruptedMessages(inMsgs);
  assert.deepEqual(
    out.map((m) => m.status),
    ["done", "done", "error", undefined],
  );
});

test("工具/思考等其余字段在归位后保持不变", () => {
  const tools = [{ id: "t1", name: "write", status: "done" }];
  const out = settleInterruptedMessages([
    msg({ content: "半截", status: "streaming", tools, thinking: "想法" }),
  ]);
  assert.equal(out[0].status, "interrupted");
  assert.deepEqual(out[0].tools, tools);
  assert.equal(out[0].thinking, "想法");
});

test("settleInterruptedConversations 归位所有会话且不修改入参", () => {
  const input = {
    "/tmp/wsA": [
      {
        id: "c1",
        title: "会话一",
        messages: [
          msg({ role: "user", content: "问", status: "done" }),
          msg({ content: "半截回答", status: "streaming" }),
        ],
        createdAt: 1,
        updatedAt: 2,
        engine: "builtin",
      },
    ],
    "/tmp/wsB": [
      {
        id: "c2",
        title: "会话二",
        messages: [msg({ content: "", status: "streaming" })],
        createdAt: 1,
        updatedAt: 2,
        engine: "builtin",
      },
    ],
  };
  const snapshot = JSON.stringify(input);
  const out = settleInterruptedConversations(input);

  assert.equal(out["/tmp/wsA"][0].messages[1].status, "interrupted");
  assert.equal(out["/tmp/wsA"][0].messages[0].status, "done");
  assert.equal(out["/tmp/wsB"][0].messages[0].status, "error");
  assert.equal(JSON.stringify(input), snapshot, "入参对象不允许被改写");
});

test("运行中占位消息（process.running 文案 + streaming）按口径同样归位——它只属于历史加载路径", () => {
  // addRunningTask 在内存中新建的占位不会经过加载路径、不受影响（useChat 只在
  // 启动加载 effect 里调用归位）；本测试锁定的是：一旦这种会话被落盘并在冷启
  // 动重新载入，占位也会被归位，不会永远卡住「生成中」。
  const out = settleInterruptedMessages([
    msg({ content: "正在处理…", status: "streaming" }),
  ]);
  assert.equal(out[0].status, "interrupted");
});
