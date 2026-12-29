/**
 * Composer chip 引擎解析、模型选择落点与空会话草稿随迁 —— E 验收的纯逻辑层钉子。
 *
 * 缺陷①:引擎挂在会话对象上,而空会话冷启(全新安装/全部会话清空)不建
 * 会话对象,`activeConversation?.engine` 为 undefined,模型 chip 整个不渲染。
 * 修复 = App.tsx 用 resolveComposerEngine 兜底默认引擎 + planModelChange
 * 给选择落点(空会话选中具体模型时按默认引擎建会话)。
 *
 * 缺陷③(#29 自带):空会话先打字再选具体模型,建会话切走后草稿按新会话
 * 键取、「new」格文字留在原地,看起来像丢了。修复 = migrateEmptySessionDraft
 * 把 "new" 格文字随迁进新会话(move 语义,迁后清 "new")。草稿结构是纯文字
 * Record<string,string>;附件是 InputBar 本地 state、不按键存,随迁路径碰不到
 * 它——用例里带附件断言钉住这一结构前提,防将来把附件改成按键存时丢在这步。
 *
 * 运行：node --test test/composer-engine.test.mjs（Node 22.18+ 类型剥离）
 */

import test from "node:test";
import assert from "node:assert/strict";

import {
  migrateEmptySessionDraft,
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

test("「new」格草稿随迁进新会话(move 语义:迁后清「new」)", () => {
  const next = migrateEmptySessionDraft(
    { new: "先打的字", convA: "别的会话草稿" },
    "conv-new",
  );
  assert.equal(next["conv-new"], "先打的字");
  assert.ok(!("new" in next), "「new」格应在迁移后被清掉");
  assert.equal(next["convA"], "别的会话草稿");
  assert.deepEqual(Object.keys(next).sort(), ["conv-new", "convA"]);
});

test("「new」格为空 → 原样返回,不造新键", () => {
  const drafts = { convA: "x" };
  assert.equal(migrateEmptySessionDraft(drafts, "conv-new"), drafts);
  assert.ok(!("conv-new" in migrateEmptySessionDraft({ convA: "x" }, "conv-new")));
});

test("建会话失败(空 id) → 原样返回,草稿不丢", () => {
  const drafts = { new: "先打的字" };
  assert.equal(migrateEmptySessionDraft(drafts, ""), drafts);
});

test("先打字再选模型:随迁只碰 drafts,附件(InputBar 本地 state)原样保留", () => {
  // 结构前提的钉子:附件不按会话键存(设计定稿),随迁路径接触不到它。
  // 若将来有人把附件改按键存并从这条路径走,这个用例的形状/断言就会断。
  const attachments = ["/tmp/a.png", "/tmp/b.pdf"];
  const userState = { drafts: { new: "问题草稿" }, attachments };
  const next = migrateEmptySessionDraft(userState.drafts, "conv-new");
  assert.equal(next["conv-new"], "问题草稿");
  assert.equal(userState.attachments, attachments, "附件引用不得被替换");
  assert.deepEqual(userState.attachments, ["/tmp/a.png", "/tmp/b.pdf"]);
  assert.ok(!("new" in next));
});

test("退回空会话:「new」格被迁移清掉(此前无任何地方清它,迁移是首个清写者)", () => {
  // 敏教练读码推断的记录:迁移前 drafts 无任何清写点(全仓仅 App.tsx 三处
  // 引用);本迁移是唯一主动清「new」的地方,退回空会话得到的是空输入框,
  // 文字已随迁进新会话,不属丢失。
  const next = migrateEmptySessionDraft({ new: "草稿" }, "conv-new");
  assert.ok(!("new" in next));
  assert.equal(next["conv-new"], "草稿");
});
