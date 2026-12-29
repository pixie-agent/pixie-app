/**
 * Composer chip 引擎解析与模型选择落点 —— E 验收缺陷①的纯逻辑层钉子。
 *
 * 缺陷①:引擎挂在会话对象上,而空会话冷启(全新安装/全部会话清空)不建
 * 会话对象,`activeConversation?.engine` 为 undefined,模型 chip 整个不渲染。
 * 修复 = App.tsx 用 resolveComposerEngine 兜底默认引擎 + planModelChange
 * 给选择落点(空会话选中具体模型时按默认引擎建会话)。
 *
 * 运行：node --test test/composer-engine.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  planModelChange,
  resolveComposerEngine,
} from "../src/lib/composerEngine.ts";

test("空会话冷启(无会话对象)时兜底默认引擎——chip 有了渲染前提", () => {
  assert.equal(resolveComposerEngine(undefined, "builtin"), "builtin");
});

test("有会话对象时用会话自己的引擎,不用默认值顶掉", () => {
  assert.equal(resolveComposerEngine("builtin", "builtin"), "builtin");
});

test("空会话选中具体模型 → 按默认引擎建会话,选择有落点", () => {
  assert.deepEqual(planModelChange(undefined, "claude-opus-4-6"), {
    kind: "createConversation",
    model: "claude-opus-4-6",
  });
});

test("空会话选「自动」(undefined) → no-op,不凭空造会话", () => {
  assert.deepEqual(planModelChange(undefined, undefined), { kind: "noop" });
});

test("空会话选空串 → 与 undefined 同样按 no-op 处理", () => {
  assert.deepEqual(planModelChange(undefined, ""), { kind: "noop" });
});

test("有会话时选具体模型 → 落到该会话的 model 覆盖", () => {
  assert.deepEqual(planModelChange("conv-1", "claude-sonnet-5-5"), {
    kind: "setConversation",
    conversationId: "conv-1",
    model: "claude-sonnet-5-5",
  });
});

test("有会话时选「自动」→ 清掉该会话的覆盖(setConversation 语义不变)", () => {
  assert.deepEqual(planModelChange("conv-1", undefined), {
    kind: "setConversation",
    conversationId: "conv-1",
    model: undefined,
  });
});
