/**
 * 定时任务 run 投影合并判定 —— 故事 T 的纯逻辑层钉子。
 *
 * 缺陷：定时任务会话的 id 就是 task run 的 id，App.tsx 投影 effect 首轮在
 * 空数组上 prime seenRunIds（refresh 异步必晚于首帧），每次启动把 task_runs
 * 里每条 run 确定性地重投影；useChat.addScheduledRun 原来无条件整体替换同
 * id 会话（恰好两条 [prompt, run.result]），用户续聊的内容每次重启被裁回
 * 两条。修复 = lib/scheduledRunMerge 的替换判定：按形状认占位卡（≤2 条、
 * assistant 停在 streaming/interrupted，不看标题——PO 裁定 2026-12-30，
 * 运行中改名场景并入），认出就升级且标题保留现有会话的，其余原样保留。
 *
 * 每条用例注释标对应验收格（T1 重启保留续聊 / T2 状态层不动 /
 * T3 活升级与新浮 / T7 运行中改名）。
 *
 * 运行：node --test test/scheduled-run-merge.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  isUntouchedRunPlaceholder,
  mergeScheduledRun,
} from "../src/lib/scheduledRunMerge.ts";

function conv(id, title, messages, updatedAt = 2000) {
  return { id, title, engine: "builtin", createdAt: 1000, updatedAt, messages };
}

test("扩展过的任务会话遇同 id run：列表深比较不变（T1/T2 不裁不重置）", () => {
  // 续聊后的真实形态：投影的 [prompt, result] 之上追加了一轮用户追问
  // （带 images 字段、content 为空——图片附件消息的落盘形态）和一条回复。
  const continued = conv("run-1", "每日简报", [
    { id: "m1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "m2", role: "assistant", content: "简报正文……", timestamp: 2000, status: "done" },
    {
      id: "m3",
      role: "user",
      content: "",
      images: ["/attachments/demo.png"],
      timestamp: 3000,
    },
    { id: "m4", role: "assistant", content: "已收到图片。", timestamp: 4000, status: "done" },
  ], 4000);
  const other = conv("other-conv", "别的会话", [], 4000);
  const list = [continued, other];
  const projected = conv("run-1", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 2000, status: "done" },
  ], 9999);

  const merged = mergeScheduledRun(list, projected);

  // 状态层真的不动：同一引用（不新建数组、不复制任何会话对象），调用方
  // 据此让 React state 原样返回、bail out，持久化 effect 也不会被触发。
  assert.strictEqual(merged.merged, false);
  assert.strictEqual(merged.list, list);
  assert.deepEqual(merged.list, list);
  assert.equal(continued.messages.length, 4);
  assert.deepEqual(continued.messages[2], {
    id: "m3",
    role: "user",
    content: "",
    images: ["/attachments/demo.png"],
    timestamp: 3000,
  });
  assert.equal(continued.updatedAt, 4000);
});

test("streaming 占位卡遇同 id run：升级成 prompt+result，assistant status 变 done（T3 活升级）", () => {
  const placeholder = conv("run-2", "每日简报", [
    { id: "m1", role: "user", content: "跑简报", timestamp: 1000, status: "done" },
    { id: "m2", role: "assistant", content: "正在运行…", timestamp: 1000, status: "streaming" },
  ]);
  const projected = conv("run-2", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 5000, status: "done" },
  ], 5000);

  const merged = mergeScheduledRun([placeholder], projected);

  assert.strictEqual(merged.merged, true);
  assert.equal(merged.list.length, 1);
  // 升级对象 = 投影消息 + 标题取现有会话（未改名时本就等于任务名）。
  assert.deepEqual(merged.list[0], projected);
  assert.equal(merged.list[0].messages[1].status, "done");
});

test("无同 id 会话：前插新会话，其它会话次序不动（T3 新浮）", () => {
  const a = conv("conv-a", "会话 A", []);
  const b = conv("conv-b", "会话 B", []);
  const projected = conv("run-3", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 5000, status: "done" },
  ], 5000);

  const merged = mergeScheduledRun([a, b], projected);

  assert.strictEqual(merged.merged, true);
  assert.deepEqual(merged.list.map((c) => c.id), ["run-3", "conv-a", "conv-b"]);
  assert.strictEqual(merged.list[1], a);
  assert.strictEqual(merged.list[2], b);
});

test("改过标题的占位卡：升级出结果且标题保留用户改的名字（T7 运行中改名）", () => {
  const renamed = conv("run-4", "我的改名", [
    { id: "m1", role: "user", content: "跑简报", timestamp: 1000, status: "done" },
    { id: "m2", role: "assistant", content: "正在运行…", timestamp: 1000, status: "streaming" },
  ]);
  const projected = conv("run-4", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 5000, status: "done" },
  ], 5000);

  // 判定只看形状，不看标题：改名不影响占位卡认定。
  assert.equal(isUntouchedRunPlaceholder(renamed), true);

  const merged = mergeScheduledRun([renamed], projected);

  assert.strictEqual(merged.merged, true);
  assert.equal(merged.list.length, 1);
  // 消息是投影的两条、assistant 变 done，标题还是用户改的那个。
  assert.deepEqual(merged.list[0].messages, projected.messages);
  assert.equal(merged.list[0].messages[1].status, "done");
  assert.equal(merged.list[0].title, "我的改名");
});

test("interrupted 占位卡遇已完成的 run 升级为 done（T1 邻格：错失完成事件场景）", () => {
  // 重启后错失完成事件的 runNow 占位卡：冷启动 settle 成 interrupted。
  const settled = conv("run-5", "每日简报", [
    { id: "m1", role: "user", content: "跑简报", timestamp: 1000, status: "done" },
    { id: "m2", role: "assistant", content: "正在运行…", timestamp: 1000, status: "interrupted" },
  ]);
  const projected = conv("run-5", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 5000, status: "done" },
  ], 5000);

  assert.equal(isUntouchedRunPlaceholder(settled), true);

  const merged = mergeScheduledRun([settled], projected);

  assert.strictEqual(merged.merged, true);
  assert.deepEqual(merged.list[0], projected);
  assert.equal(merged.list[0].messages[1].status, "done");
});

test("改过标题、停在 interrupted 的占位卡也能升级且保住改名（T7 邻格：改名×错失完成事件）", () => {
  const renamedSettled = conv("run-6", "我的改名", [
    { id: "m1", role: "user", content: "跑简报", timestamp: 1000, status: "done" },
    { id: "m2", role: "assistant", content: "正在运行…", timestamp: 1000, status: "interrupted" },
  ]);
  const projected = conv("run-6", "每日简报", [
    { id: "p1", role: "user", content: "跑简报", timestamp: 1000 },
    { id: "p2", role: "assistant", content: "简报正文……", timestamp: 5000, status: "done" },
  ], 5000);

  assert.equal(isUntouchedRunPlaceholder(renamedSettled), true);

  const merged = mergeScheduledRun([renamedSettled], projected);

  assert.strictEqual(merged.merged, true);
  assert.deepEqual(merged.list[0].messages, projected.messages);
  assert.equal(merged.list[0].messages[1].status, "done");
  assert.equal(merged.list[0].title, "我的改名");
});
