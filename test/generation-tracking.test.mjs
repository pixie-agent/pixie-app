/**
 * 故事 A：生成期间后台保活的前端记账单测（src/lib/generationTracking.ts）。
 *
 * GenerationTracker 是前端唯一的「哪几路生成还在跑」账本：begin/finish 分别驱动
 * 原生 GenerationForegroundService 计数器的 ++/--，四条终态路径（agent-done /
 * agent-error / 手动停止 / invoke 返回）同时收口时必须只停一次。
 *
 * 运行：pnpm test:generation（node --test；Node 22.18+ 默认支持 TS 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  GenerationTracker,
  encodeNotificationPayload,
  interruptedStatusFor,
} from "../src/lib/generationTracking.ts";

/** 记录调用的假桥：start/stop 计数，可选择性抛错模拟桥故障（形状对齐 PixieGenerationBridge）。 */
function fakeBridge(opts = {}) {
  const calls = [];
  const bridge = {
    startGenerationTracking(payload) {
      if (opts.throwOnStart) throw new Error("bridge start failed");
      calls.push(`start:${payload}`);
    },
    stopGenerationTracking() {
      if (opts.throwOnStop) throw new Error("bridge stop failed");
      calls.push("stop");
    },
    requestNotificationPermission() {
      calls.push("perm");
    },
    isNotificationPermissionGranted() {
      return true;
    },
    openNotificationSettings() {
      calls.push("openNotifSettings");
    },
  };
  return { calls, bridge };
}

test("begin：第一路生成发起 startGenerationTracking，重复 begin 幂等", () => {
  const { calls, bridge } = fakeBridge();
  const t = new GenerationTracker(bridge);

  t.begin("c1", "P1");
  t.begin("c1", "P1"); // 同会话重复发起（如竞态）不重复开服务
  assert.deepEqual(calls, ["start:P1"]);
  assert.ok(t.isGenerating("c1"));
  assert.deepEqual(t.ids, ["c1"]);
});

test("多会话并发：每路各开一次，最后一路结束才 stop，中间不停", () => {
  const { calls, bridge } = fakeBridge();
  const t = new GenerationTracker(bridge);

  t.begin("c1", "P1");
  t.begin("c2", "P2");
  assert.equal(calls.length, 2);

  t.finish("c1"); // c2 还在跑：服务不停
  assert.equal(calls.includes("stop"), false);
  assert.ok(t.isGenerating("c2"));

  t.finish("c2"); // 最后一路：停
  assert.deepEqual(calls, ["start:P1", "start:P2", "stop"]);
});

test("finish：四条终态路径重复收口只停一次", () => {
  const { calls, bridge } = fakeBridge();
  const t = new GenerationTracker(bridge);
  t.begin("c1", "P1");

  t.finish("c1");
  t.finish("c1"); // agent-done 与 invoke 返回先后都到
  t.finish("c1"); // 手动停止也到了
  t.finish("c404"); // 未知会话不产生调用
  assert.deepEqual(calls, ["start:P1", "stop"]);
});

test("桥故障：begin/finish 抛错不中断记账，也不向上传播", () => {
  const t = new GenerationTracker(fakeBridge({ throwOnStart: true, throwOnStop: true }).bridge);
  t.begin("c1", "P1"); // start 抛错仍记账（保活失败不阻断生成）
  assert.ok(t.isGenerating("c1"));
  t.finish("c1"); // stop 抛错仍清账本
  assert.deepEqual(t.ids, []);
});

test("无桥（非 Android）：begin/finish 完全空操作", () => {
  const t = new GenerationTracker(null);
  t.begin("c1", "P1");
  assert.deepEqual(t.ids, []); // 无桥环境不记账也不开服务
  t.finish("c1");
  assert.deepEqual(t.ids, []);
});

test("finishAll：native 已自停的归位事件只清账本，不回发 stop", () => {
  const { calls, bridge } = fakeBridge();
  const t = new GenerationTracker(bridge);
  t.begin("c1", "P1");
  t.begin("c2", "P2");

  t.finishAll();
  assert.deepEqual(t.ids, []);
  assert.deepEqual(calls, ["start:P1", "start:P2"]);
});

test("归位后新一轮生成重新走 start（服务计数器可再次 0→1）", () => {
  const { calls, bridge } = fakeBridge();
  const t = new GenerationTracker(bridge);

  t.begin("c1", "P1");
  t.finish("c1");
  t.begin("c1", "P1");
  assert.deepEqual(calls, ["start:P1", "stop", "start:P1"]);
});

test("interruptedStatusFor：有正文 → interrupted，无正文 → error，不伪装 done", () => {
  assert.equal(interruptedStatusFor("你好，这是半截回复"), "interrupted");
  assert.equal(interruptedStatusFor("带空白 \n "), "interrupted");
  assert.equal(interruptedStatusFor(""), "error");
  assert.equal(interruptedStatusFor("   "), "error");
});

test("encodeNotificationPayload：四字段 JSON，供 Kotlin 端 optString 读取", () => {
  const raw = encodeNotificationPayload({
    channelName: "回复进行中",
    title: "Pixie 正在工作",
    text: "正在回复你的消息…",
    stopLabel: "停止",
  });
  const parsed = JSON.parse(raw);
  assert.equal(parsed.channelName, "回复进行中");
  assert.equal(parsed.title, "Pixie 正在工作");
  assert.equal(parsed.text, "正在回复你的消息…");
  assert.equal(parsed.stopLabel, "停止");
});

test("无 window 环境（node --test）：模块导入与查询函数不抛错", async () => {
  const mod = await import("../src/lib/generationTracking.ts");
  // 桥在无 window 环境为 null，权限查询返回 false
  assert.equal(mod.androidGenerationBridge(), null);
  assert.equal(mod.isNotificationPermissionGranted(), false);
  // openNotificationSettings / requestNotificationPermissionOnce 空操作不抛
  mod.openNotificationSettings();
  mod.requestNotificationPermissionOnce();
});
