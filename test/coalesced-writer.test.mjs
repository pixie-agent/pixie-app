/**
 * CoalescedWriter（缺陷①修复）—— 纯逻辑层测试。
 *
 * 缺陷①（2026-12-29 B3 验收实测）：一次永不结算的 save invoke（IPC 往返
 * 死亡/命令挂死）把 drain 循环永远停在 await 上，running 恒 true，之后
 * 所有 markDirty 被吞——整个会话落盘零次。修复：每次 save 往返限定超时，
 * 超时按失败结算，drain 继续、有脏数据就重试。
 *
 * 运行：node --test test/coalesced-writer.test.mjs
 */

import test from "node:test";
import assert from "node:assert/strict";
import { makeWriter } from "../src/lib/coalescedWriter.ts";

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

test("正常写：markDirty 后按 delay 落盘一次", async () => {
  let calls = 0;
  const mark = makeWriter(() => {
    calls += 1;
    return Promise.resolve();
  }, 5, 200);
  mark();
  await sleep(40);
  assert.equal(calls, 1);
});

test("无脏数据不落盘", async () => {
  let calls = 0;
  makeWriter(() => {
    calls += 1;
    return Promise.resolve();
  }, 5, 200);
  await sleep(40);
  assert.equal(calls, 0);
});

test("核心回归：挂死的 save 不卡死后续持久化（缺陷①场景）", async () => {
  let calls = 0;
  let hung = true;
  const mark = makeWriter(
    () => {
      calls += 1;
      // 第一次永不结算（模拟 invoke 挂死）；之后正常。
      return hung ? new Promise(() => {}) : Promise.resolve();
    },
    5,
    30, // 超时 30ms：第一笔在超时后按失败结算
  );
  mark(); // 第一笔：挂死
  await sleep(10);
  assert.equal(calls, 1, "第一笔已发起");
  await sleep(60); // 超时(30ms) + 重试延迟(5ms) + 余量
  assert.ok(calls >= 2, `超时后 drain 继续，发起新的 save（实际 ${calls} 次）`);
  hung = false;
  mark(); // 修复后：会话继续正常落盘
  await sleep(40);
  assert.ok(calls >= 3, "后续写正常完成");
});

test("挂死期间到达的脏数据被保留并在超时后一并写出", async () => {
  let calls = 0;
  let hung = true;
  const mark = makeWriter(
    () => {
      calls += 1;
      return hung ? new Promise(() => {}) : Promise.resolve();
    },
    5,
    30,
  );
  mark(); // 第一笔挂死（running=true）
  await sleep(10);
  mark(); // 挂死期间的新写：被 dirty 标记保留（if (running) 吞掉的只是重复调度）
  await sleep(60); // 超时 → drain 看到 dirty → 重试（此时 save 仍挂死）→ 再次超时 → 再重试
  assert.ok(calls >= 2, `脏数据驱动 drain 持续重试（实际 ${calls} 次）`);
  hung = false;
  mark();
  await sleep(40);
  assert.ok(calls >= 3, "重试最终成功");
});

test("写期间到达的新脏数据触发再次 drain（合并语义保持）", async () => {
  let calls = 0;
  const mark = makeWriter(
    () => {
      calls += 1;
      return sleep(20); // 第一笔在途 20ms
    },
    5,
    200,
  );
  mark();
  await sleep(8); // 第一笔在途
  mark(); // 在途期间的脏数据
  await sleep(80); // 第一笔完成 → drain 看到 dirty → 第二笔
  assert.ok(calls >= 2, `合并后再次落盘（实际 ${calls} 次）`);
});
