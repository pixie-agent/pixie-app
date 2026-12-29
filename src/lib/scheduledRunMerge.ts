import type { Conversation } from "../types";

/**
 * 定时任务 run 投影进会话列表的替换判定（纯逻辑层，零依赖可直测——
 * composerEngine 先例；测试基建 node --test，Node 22 类型剥离直接 import）。
 *
 * 缺陷机理（故事 T，2026-12-30）：定时任务会话的 id 就是 task run 的 id
 * （task_runs.json 可证）。App.tsx 的投影 effect 首轮 seenRunIds 在空数组上
 * prime（refresh 异步必晚于首帧），确定性地在每次启动把 task_runs 里每条
 * run 重投影；useChat.addScheduledRun 原来无条件整体替换同 id 会话——构造
 * 恰好两条 [prompt, run.result] 整个换掉，用户续聊的内容每次重启被裁回
 * 两条。修法只动替换判定（产品负责人口径，2026-12-30）：按形状认占位卡，
 * 认出就升级出正式结果且标题保留现有会话的（运行中改名不丢名——PO 裁定
 * 同日并入），其余一律原样保留。
 */

/**
 * 占位卡判定（只看形状，不看标题——PO 裁定 2026-12-30：标题由替换路径
 * 保留，不参与判定）：三条同时成立——不超过两条消息；第二条存在且 role
 * 是 assistant；其 status 停在 streaming 或 interrupted。
 *
 * 两种要能升级的来源：
 * - streaming：runNow 的活占位卡（addRunningTask 建卡即 streaming），含
 *   用户在任务运行期间给它改过名的；
 * - interrupted：重启后错失完成事件的占位卡（占位文案非空，冷启动
 *   settleInterruptedConversations 把它落成 interrupted 而非 error）。
 *
 * 其余一切（用户续聊过的——消息超过 2 条或第二条已 done/error）一律不算
 * 占位卡 → 保留原样。
 */
export function isUntouchedRunPlaceholder(conv: Conversation): boolean {
  if (conv.messages.length > 2) return false;
  const reply = conv.messages[1];
  if (!reply || reply.role !== "assistant") return false;
  if (reply.status !== "streaming" && reply.status !== "interrupted") return false;
  return true;
}

export interface ScheduledRunMergeResult {
  /** 合并后的工作区列表；「保留」时与传入 list 同一引用（状态层不动）。 */
  list: Conversation[];
  /** true = 投影写进了列表（前插或整体替换）；false = 原样保留。 */
  merged: boolean;
}

/**
 * 把一条投影出的 run 会话合并进工作区会话列表：
 * - 列表里没有同 id 会话 → 前插（run 完成新浮，照旧）；
 * - 同 id 会话是占位卡（按形状认）→ 升级：消息换成投影结果，标题保留
 *   现有会话的 title——没改过时它本来等于任务名，运行中改过名时保住用户
 *   改的名字（PO 裁定 2026-12-30），照旧 filter 加前插；
 * - 其余一切 → 原列表原样返回：不替换、不置顶、不改标题（同一引用，
 *   调用方据此让 React state 直接 bail out）。
 */
export function mergeScheduledRun(
  list: Conversation[],
  projected: Conversation,
): ScheduledRunMergeResult {
  const existing = list.find((c) => c.id === projected.id);
  if (!existing) {
    const without = list.filter((c) => c.id !== projected.id);
    return { list: [projected, ...without], merged: true };
  }
  if (!isUntouchedRunPlaceholder(existing)) {
    return { list, merged: false };
  }
  const upgraded = { ...projected, title: existing.title };
  const without = list.filter((c) => c.id !== projected.id);
  return { list: [upgraded, ...without], merged: true };
}
