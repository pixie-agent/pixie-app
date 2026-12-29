/**
 * 故事 S「重启后上下文续上」—— 前端历史上报组装的单测（src/lib/historyPayload.ts）。
 *
 * 覆盖：
 * 1. 传参组装：报告与界面消息一致（顺序、角色、正文原样、工具步骤过滤）。
 * 2. 过滤口径：与 B2 一键继续同形（悬空/在途步骤不上报、纯失败块不入上下文）。
 * 3. 空边界（S4）：全新会话/空列表 → undefined（invoke 保持故事 S 之前的形状）；
 *    组装抛错 → undefined + 不阻塞发送（退化为只带本条）。
 *
 * 运行：node --test test/history-payload.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  buildHistoryPayload,
  toolsForBackend,
} from "../src/lib/historyPayload.ts";

/** 一条界面消息（与 types.ts 的 Message 同形的最小字段集）。 */
function msg(id, role, content, extra = {}) {
  return { id, role, content, timestamp: 1, ...extra };
}

function step(id, status, extra = {}) {
  return { id, name: "ls", status, ...(status === "done" || status === "error" ? { result: "out" } : {}), ...extra };
}

test("报告与界面消息一致：顺序、角色、正文原样", () => {
  const report = buildHistoryPayload([
    msg("u1", "user", "第一问"),
    msg("a1", "assistant", "第一答"),
    msg("u2", "user", "第二问"),
    msg("a2", "assistant", "第二答"),
  ]);
  assert.deepEqual(report, [
    { role: "user", content: "第一问" },
    { role: "assistant", content: "第一答", tools: [] },
    { role: "user", content: "第二问" },
    { role: "assistant", content: "第二答", tools: [] },
  ]);
});

test("user 正文原样上报：旧 KB wrapper 不剥（live 转录里也是它）", () => {
  const wrapped = "<details>\n<summary>知识库</summary>\n\n上下文\n\n</details>\n问题本身";
  const report = buildHistoryPayload([msg("u1", "user", wrapped)]);
  assert.equal(report[0].content, wrapped);
});

test("工具步骤只上报已完成带结果的（done/error），在途与悬空不上报", () => {
  const report = buildHistoryPayload([
    msg("a1", "assistant", "查完再答", {
      tools: [
        step("t1", "done", { rawInput: '{"path":"a.txt"}' }),
        step("t2", "error", { rawInput: "{}", result: "boom" }),
        step("t3", "running"),
        step("t4", "interrupted"),
        step("t5", "done", { result: undefined }),
      ],
    }),
  ]);
  assert.deepEqual(report[0].tools, [
    { id: "t1", name: "ls", input: '{"path":"a.txt"}', result: "out", is_error: false },
    { id: "t2", name: "ls", input: "{}", result: "boom", is_error: true },
  ]);
});

test("rawInput 缺失时回退 null（与 B2 续写同口径，后端映射为 {}）", () => {
  const tools = toolsForBackend([step("t1", "done", { input: { path: "a.txt" } })]);
  assert.deepEqual(tools, [{ id: "t1", name: "ls", input: null, result: "out", is_error: false }]);
});

test("纯失败块（无正文无完成步骤）与 system 不入报告", () => {
  const report = buildHistoryPayload([
    msg("u1", "user", "第一问"),
    msg("a1", "assistant", "", { status: "error", failureText: "请求失败" }),
    msg("s1", "system", "内部消息"),
    msg("a2", "assistant", "后续回答", {
      tools: [step("t1", "done")],
    }),
  ]);
  assert.deepEqual(report, [
    { role: "user", content: "第一问" },
    { role: "assistant", content: "后续回答", tools: [{ id: "t1", name: "ls", input: null, result: "out", is_error: false }] },
  ]);
});

test("有完成步骤但无正文的气泡保留（工具工作是真实上下文）", () => {
  const report = buildHistoryPayload([
    msg("a1", "assistant", "", { tools: [step("t1", "done")] }),
  ]);
  assert.equal(report.length, 1);
  assert.equal(report[0].role, "assistant");
  assert.equal(report[0].tools.length, 1);
});

test("空边界：全新会话/空列表 → undefined，invoke 不带 history 字段", () => {
  assert.equal(buildHistoryPayload(undefined), undefined);
  assert.equal(buildHistoryPayload([]), undefined);
});

test("S4 退化：组装抛错不阻塞发送 → undefined + 走现状（只带本条）", () => {
  const corrupt = [
    msg("u1", "user", "第一问"),
    // 一条损坏的消息：正文 getter 抛错（文件损坏/内存态异常的代位）。
    {
      id: "a1",
      role: "assistant",
      get content() {
        throw new Error("corrupt message");
      },
      timestamp: 1,
    },
  ];
  assert.equal(buildHistoryPayload(corrupt), undefined);
});
