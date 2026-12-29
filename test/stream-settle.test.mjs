/**
 * P0 排查（5b80aba，2026-12-28）宿主复现 —— SM 指定两案：
 *
 * ① 240s+ 长轮自然完成：SSE 全程增量（≈QA mock 形态：25 字/0.4s × 240s ≈
 *    900 批 × 40 字 = 36000 字）+ 中途 ls 工具轮（S3 实录两段 POST）+ 终态带
 *    全文 → 断言流中内容持续增长、终态结算 done 且全文一字不丢。
 *
 * ② 流中停止 × 晚到带正文完成事件：手动停止先把消息乐观翻成 done（内容只有
 *    已刷新的缓冲），~10ms 后权威终态（agent-done full_text / send_message
 *    返回值）到达 → 断言「已出正文保留」：done+空 被权威全文只回填内容
 *    （方向B语义），正文非空的 done 不被冲写；interrupted 永不翻案。
 *
 * 复现的两个真实缺陷形态（修复前）：
 *  - stopGeneration 不先 flush 流式缓冲 → done 翻转后 applyStreamBatch 拒绝
 *    追加 → QA 实测「UI 只剩一个空格、磁盘 done+空正文」；
 *  - terminalEventPatchable(done)=false 拒绝晚到权威全文 → 数据丢失。
 *
 * 纯逻辑层：src/lib/streamBatch.ts（自 useChat 抽出）+
 * src/lib/generationTracking.ts（terminalContentBackfillable）。
 * React 壳（rAF 调度/监听器）不在本测试射程，由 tsc/eslint/评审覆盖。
 *
 * 运行：node --test test/stream-settle.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  applyStreamBatch,
  emptyStreamBatch,
  rebuildConversationIndex,
} from "../src/lib/streamBatch.ts";
import {
  terminalContentBackfillable,
  terminalEventPatchable,
} from "../src/lib/generationTracking.ts";

// ---- 迷你骨架：与 useChat 同构的最小状态 -------------------------------

const WS = "/ws";

function conversationWithPlaceholder() {
  const state = { [WS]: [] };
  state[WS].push({
    id: "c1",
    title: "t",
    messages: [
      { id: "u1", role: "user", content: "请写一篇关于森林生态的长文", timestamp: 1, status: "done" },
      { id: "a1", role: "assistant", content: "", timestamp: 2, status: "streaming" },
    ],
    createdAt: 0,
    updatedAt: 0,
    engine: "builtin",
  });
  return state;
}

function newIndexRef(state) {
  const index = new Map();
  rebuildConversationIndex(state, index);
  return { current: index };
}

function lastMessage(state) {
  const conv = state[WS][0];
  return conv.messages[conv.messages.length - 1];
}

function replaceLastMessage(state, patch) {
  const conv = state[WS][0];
  const msgs = [...conv.messages];
  msgs[msgs.length - 1] = { ...msgs[msgs.length - 1], ...patch };
  state[WS] = state[WS].map((c) => (c.id === conv.id ? { ...c, messages: msgs } : c));
}

/** useChat queueStreamUpdate+flush 的纯等价：把增量并入一批，整体 apply。 */
function flushDeltas(state, indexRef, parts) {
  const batch = emptyStreamBatch();
  for (const p of parts) {
    batch.textParts.push({ content: p.content, eventType: p.eventType ?? "delta" });
  }
  const next = applyStreamBatch(state, state[WS][0].id, batch, indexRef);
  // 原地更新以便继续喂流（测试骨架；useChat 里这是 setAllConversations）。
  state[WS] = next[WS];
}

/** useChat u2 agent-done / invoke 返回 结算补丁的忠实迷你版（含方向B回填）。 */
function settleAgentDone(state, indexRef, fullText) {
  const conv = state[WS][0];
  const msgs = [...conv.messages];
  const last = msgs[msgs.length - 1];
  if (last && last.role === "assistant") {
    if (terminalEventPatchable(last.status)) {
      const finalContent = fullText || last.content;
      msgs[msgs.length - 1] = { ...last, content: finalContent, status: "done", timestamp: 3 };
    } else if (
      terminalContentBackfillable(last.status, last.content) &&
      fullText.trim().length > 0
    ) {
      msgs[msgs.length - 1] = { ...last, content: fullText };
    }
  }
  const updated = { ...conv, messages: msgs, updatedAt: 4 };
  state[WS] = state[WS].map((c) => (c.id === conv.id ? updated : c));
}

/** useChat stopGeneration 的忠实迷你版（修复后顺序：先 flush 缓冲再翻 done）。 */
function stopGenerationMini(state, indexRef, pendingDeltas) {
  if (pendingDeltas.length > 0) {
    flushDeltas(state, indexRef, pendingDeltas.map((content) => ({ content })));
  }
  replaceLastMessage(state, { status: "done", timestamp: 3 });
}

// ---- 案①：240s+ 长轮自然完成 -------------------------------------------

test("案① 长轮自然完成：240s/36000字增量全程累积 + ls 工具轮 + 终态全文一字不丢", () => {
  const state = conversationWithPlaceholder();
  const indexRef = newIndexRef(state);

  // QA mock 形态：25 字/0.4s；240s ≈ 900 批，每批 40 字凑 36000 字总量。
  const CHUNK = "云影掠过苔藓覆盖的岩面，溪水声在林间回荡不休不散。".repeat(2).slice(0, 40); // 恰 40 字
  assert.equal(CHUNK.length, 40);
  const TICKS = 900; // ≈ 36000 字 ≈ 240s @ 25字/0.4s
  const expected = CHUNK.repeat(TICKS);

  for (let t = 0; t < TICKS; t += 1) {
    const batch = emptyStreamBatch();
    batch.textParts.push({ content: CHUNK, eventType: "delta" });
    // S3 实录：第一段 POST 后有 ls 工具调用轮，随后第二段 POST 继续正文。
    if (t === 300) {
      batch.tools.push({
        conversation_id: "c1",
        tool_use_id: "toolu_ls",
        kind: "start",
        name: "ls",
        input: "{}",
        is_error: false,
      });
    }
    if (t === 305) {
      batch.tools.push({
        conversation_id: "c1",
        tool_use_id: "toolu_ls",
        kind: "result",
        content: "a.md",
        is_error: false,
      });
    }
    const next = applyStreamBatch(state, "c1", batch, indexRef);
    state[WS] = next[WS];
    // 流中采样：增量随时可见（症状①的断言——flush 链卡死则中途为空）。
    if (t === 0 || t === 450 || t === TICKS - 1) {
      const mid = lastMessage(state);
      assert.equal(mid.status, "streaming");
      assert.equal(mid.content.length, (t + 1) * CHUNK.length, `流中 tick=${t} 已见正文`);
    }
  }
  const mid = lastMessage(state);
  assert.equal(mid.content.length, 36000);
  assert.equal(mid.tools?.[0].status, "done", "ls 工具轮落在消息上");

  // 终态：agent-done 携全文结算（u2 路径）。
  settleAgentDone(state, indexRef, expected);
  const done = lastMessage(state);
  assert.equal(done.status, "done");
  assert.equal(done.content, expected, "终态全文与流式累积一致，零丢失");
  assert.equal(done.content.length, 36000);
});

test("案① invoke 返回路径同口径：终态守卫放行在途消息，结果全文结算", () => {
  const state = conversationWithPlaceholder();
  const indexRef = newIndexRef(state);
  flushDeltas(state, indexRef, [{ content: "部分正文" }]);

  const last = lastMessage(state);
  assert.equal(terminalEventPatchable(last.status), true, "在途消息放行");
  const result = "部分正文+后续两千字";
  replaceLastMessage(state, { content: result, status: "done", timestamp: 3 });
  assert.equal(lastMessage(state).status, "done");
  assert.equal(lastMessage(state).content, result);
});

// ---- 案②：流中停止 × 晚到带正文完成 -------------------------------------

test("案② 停止竞态（修复后）：先 flush 缓冲再翻 done，已流正文保留、权威全文不覆盖", () => {
  // stopGeneration 修复后顺序：flushStreamBatches(targetId) → 翻 done。
  const state = conversationWithPlaceholder();
  const indexRef = newIndexRef(state);

  const pending = ["流了", "一半的", "正文"]; // 仍在批缓冲里（flush 链卡死形态）
  stopGenerationMini(state, indexRef, pending);

  const afterStop = lastMessage(state);
  assert.equal(afterStop.status, "done");
  assert.equal(afterStop.content, "流了一半的正文", "停止时缓冲随 flush 落进正文，不再只剩空格");

  // ~10ms 后晚到的权威 agent-done（部分全文）：done+非空 → 不冲写。
  settleAgentDone(state, indexRef, "权威全文不许覆盖已见正文");
  const settled = lastMessage(state);
  assert.equal(settled.status, "done");
  assert.equal(settled.content, "流了一半的正文", "已见正文原样保留");
});

test("案② 停止竞态（最坏时序）：done+空 被晚到权威全文只回填内容，状态保持 done", () => {
  // 停止在任何 flush 之前翻成了 done（缓冲完全没落地）→ done+空正文；
  // 权威全文到达时按方向B只回填内容——修复前这里会永久丢数据。
  const state = conversationWithPlaceholder();
  const indexRef = newIndexRef(state);
  stopGenerationMini(state, indexRef, []);

  const afterStop = lastMessage(state);
  assert.equal(afterStop.status, "done");
  assert.equal(afterStop.content, "", "缓冲未落地，done+空");

  settleAgentDone(state, indexRef, "停止前已流出但未刷进缓冲的部分全文");
  const settled = lastMessage(state);
  assert.equal(settled.status, "done", "状态保持 done——不升级、不翻案");
  assert.equal(settled.content, "停止前已流出但未刷进缓冲的部分全文", "权威全文回填进内容");
});

test("案② 一个空格形态：done+空白内容（' '）同样允许权威回填", () => {
  // QA 实测：UI 只剩一个空格——首条 flush 落了一个空格增量，链卡死。
  const state = conversationWithPlaceholder();
  const indexRef = newIndexRef(state);
  flushDeltas(state, indexRef, [{ content: " " }]);
  replaceLastMessage(state, { status: "done", timestamp: 3 });

  settleAgentDone(state, indexRef, "真正的部分全文");
  assert.equal(lastMessage(state).status, "done");
  assert.equal(lastMessage(state).content, "真正的部分全文", "一个空格视为空，权威全文可回填");
});

test("案② 守卫不变式回归：interrupted 永不翻案、error 不被美化、空全文不造内容", () => {
  assert.equal(terminalContentBackfillable("interrupted", ""), false);
  assert.equal(terminalContentBackfillable("error", ""), false);
  assert.equal(terminalContentBackfillable("streaming", ""), false); // patchable 管辖
  assert.equal(terminalContentBackfillable(undefined, ""), false);
  assert.equal(terminalContentBackfillable("done", ""), true);
  assert.equal(terminalContentBackfillable("done", "  "), true, "纯空白视为空");
  assert.equal(terminalContentBackfillable("done", "已有正文"), false);

  // interrupted 消息被晚到 done 打到：settle 补丁运行且守卫拒绝改写（缺陷③本体）。
  const state = conversationWithPlaceholder();
  replaceLastMessage(state, { status: "interrupted", content: "已归位的正文" });
  const before = { ...lastMessage(state) };
  settleAgentDone(state, newIndexRef(state), "晚到全文");
  assert.deepEqual(lastMessage(state), before, "interrupted 不被晚到 done 改写");

  // 权威全文为空（trim 后空白）不回填：不造假内容。
  const state2 = conversationWithPlaceholder();
  replaceLastMessage(state2, { status: "done", timestamp: 3 });
  settleAgentDone(state2, newIndexRef(state2), "  ");
  const m = lastMessage(state2);
  assert.equal(m.status, "done");
  assert.equal(m.content, "", "空全文不回填，done+空保持原样");
});
