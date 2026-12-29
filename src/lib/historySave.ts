/**
 * 聊天落盘调度「尾随防抖 + 最长间隔」纯状态机（可单测，时间由调用方注入），
 * 以及发送即落盘所需的快照纯函数。故事 H 第一步，只动前端。
 *
 * 背景（QA 实测量到）：生成中杀进程，整轮丢失（含用户消息）。根因：用户消息
 * 不在发送时落盘，只靠 useChat 持久化 effect 的 2 秒尾随防抖——每次变更都会
 * 重置计时器，流式输出持续不断，防抖就永远等不到「安静 2 秒」，真正落盘只剩
 * 回合终态一种时机。两处补齐：
 *
 * 1. 发送即落盘（withSentTurn + historySnapshot）：发送路径在追加用户消息的
 *    同一时刻，直接从本地快照写一次 history（不走防抖——此刻 React 状态尚未
 *    提交，持久化 effect 只能看到旧状态）。「发送后立刻杀进程」不再丢消息。
 * 2. 防抖加最长间隔（historySaveStep）：尾随防抖照旧，但当前脏轮从第一次
 *    变更起最长 HISTORY_SAVE_MAX_WAIT_MS（3 秒）必须落一次盘——变更持续
 *    重置尾随计时也拦不住这次强制落盘。生成中的落盘节奏因此稳定在 2-4 秒。
 *
 * useChat 持有本状态机：会话树每次变更（生成中）喂 change 事件并按返回的
 * timerMs 重装尾随定时器；定时器到点喂 tick；生成结束/空闲变更喂 flush。
 * action="persist" 时由 useChat 以全部会话的扁平快照调 setHistory（storage
 * 模块再合并/串行化真正的 invoke，落盘格式由后端 serde 定义，一行未动）。
 */

import type { Conversation, Message } from "../types";

/** 尾随防抖窗口（毫秒）：生成中最后一次变更安静这么久后才落盘。原有行为。 */
export const HISTORY_SAVE_DEBOUNCE_MS = 2000;

/** 最长落盘间隔（毫秒）：当前脏轮从首次变更起最多等这么久，即使变更持续
 *  重置尾随计时也强制落一次。取验收要求的 2-4 秒档中值 3 秒。 */
export const HISTORY_SAVE_MAX_WAIT_MS = 3000;

export interface HistorySaveState {
  /** 当前脏轮的首次未落盘变更时刻；null = 已落盘（干净）。 */
  dirtySince: number | null;
}

export type HistorySaveAction = "none" | "persist";

export type HistorySaveEvent =
  | { type: "change"; at: number }
  | { type: "tick" }
  | { type: "flush" };

export function historySaveInit(): HistorySaveState {
  return { dirtySince: null };
}

export interface HistorySaveStepResult {
  action: HistorySaveAction;
  state: HistorySaveState;
  /** action="none" 时应装的尾随定时器时长；调用方装前先清掉旧定时器。 */
  timerMs: number | null;
}

export function historySaveStep(
  state: HistorySaveState,
  ev: HistorySaveEvent,
): HistorySaveStepResult {
  if (ev.type !== "change") {
    // tick：尾随定时器到点（自装定时刻起没有新变更）；flush：空闲/回合终态，
    // 立即落盘。两者都把脏轮清零，下一次脏从新起点起算。
    return { action: "persist", state: historySaveInit(), timerMs: null };
  }
  const dirtySince = state.dirtySince ?? ev.at;
  // 尾随 2 秒，但从不超过脏轮上限：min(尾随窗口, 上限-已脏时长)。已脏超限
  // （wait<=0，例如定时器被卸载清理后变更迟迟才来）就地落盘，不装定时器。
  const wait = Math.min(
    HISTORY_SAVE_DEBOUNCE_MS,
    dirtySince + HISTORY_SAVE_MAX_WAIT_MS - ev.at,
  );
  if (wait <= 0) {
    return { action: "persist", state: historySaveInit(), timerMs: null };
  }
  return { action: "none", state: { dirtySince }, timerMs: wait };
}

// ---------------------------------------------------------------------------
// 发送即落盘：快照纯函数
// ---------------------------------------------------------------------------

/** 一条 history 记录（storage.save_history 的入参形状；后端/文件格式不动）。 */
export interface HistorySnapshotEntry {
  workspaceId: string;
  conversation: Conversation;
}

/** 全部会话的扁平快照：{workspaceId, conversation}，最近更新在前。
 *  发送即落盘与持久化 effect 用同一个函数出快照，两边永不漂移。 */
export function historySnapshot(
  all: Record<string, Conversation[]>,
): HistorySnapshotEntry[] {
  const entries: HistorySnapshotEntry[] = [];
  for (const [workspaceId, convs] of Object.entries(all)) {
    for (const conversation of convs) {
      entries.push({ workspaceId, conversation });
    }
  }
  entries.sort((a, b) => b.conversation.updatedAt - a.conversation.updatedAt);
  return entries;
}

/** 发送那一刻的会话表：目标会话追加这一轮的占位（用户消息 + 空的流式回复）。
 *  newTitle 仅在会话首轮发送时给出（会话原本无标题时用它命名）。
 *  纯函数：React 状态更新与落盘快照共用，保证 UI 与磁盘一致。 */
export function withSentTurn(
  all: Record<string, Conversation[]>,
  workspaceId: string,
  conversationId: string,
  userMsg: Message,
  assistantMsg: Message,
  newTitle: string | null,
): Record<string, Conversation[]> {
  return {
    ...all,
    [workspaceId]: (all[workspaceId] ?? []).map((conv) =>
      conv.id !== conversationId
        ? conv
        : {
            ...conv,
            title: newTitle ?? conv.title,
            messages: [...conv.messages, userMsg, assistantMsg],
            updatedAt: Math.max(userMsg.timestamp, assistantMsg.timestamp),
          },
    ),
  };
}
