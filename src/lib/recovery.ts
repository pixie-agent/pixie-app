// B1 cold-start recovery: settle reply messages that were still mid-flight
// when the app last died. If the process is killed while a reply streams, the
// 2s debounced history save has already written it as status "streaming" (or
// the initial "sending"); on the next cold start that status can never resume
// — nothing is generating anymore — so it must not drive the「生成中」cursor.
// Settling happens ONLY on messages read from history here. Runtime
// placeholders that legitimately use status "streaming" — the running-task
// card created by addRunningTask — are created after the load effect runs and
// are therefore never touched by this.
//
// PO 口径 (2026-12-28 决议 #4): an interrupted reply with partial content is
// status "interrupted" and shows the「已中断」strip; one with no content at
// all goes to the EXISTING "error" state (red error block) instead — no
// separate「已中断（无内容）」presentation.

import type { Conversation, Message, ToolStep } from "../types";

/**
 * Tool steps that were still "running" when the turn broke off can never
 * finish: they stay visible but frozen, with the row-end「已中断」marker and
 * no spinner (design spec §3.1, story B2). Completed steps are untouched.
 */
export function settleRunningTools(tools: ToolStep[] | undefined): ToolStep[] | undefined {
  if (!tools?.some((t) => t.status === "running")) return tools;
  return tools.map((t) => (t.status === "running" ? { ...t, status: "interrupted" } : t));
}

/**
 * Settle one conversation's messages: assistant messages still marked
 * "streaming"/"sending" become "interrupted" when they have partial content,
 * or "error" when nothing ever arrived (existing error-block presentation).
 * Their still-running tool steps are settled too.
 */
export function settleInterruptedMessages(messages: Message[]): Message[] {
  return messages.map((m) => {
    if (m.role !== "assistant" || (m.status !== "streaming" && m.status !== "sending")) {
      return m;
    }
    const tools = settleRunningTools(m.tools);
    return {
      ...m,
      status: m.content.trim() ? "interrupted" : "error",
      ...(tools !== m.tools ? { tools } : {}),
    };
  });
}

/**
 * Settle every conversation in the workspaceId → conversations map read from
 * history at startup. Returns a new map; input is not mutated.
 */
export function settleInterruptedConversations(
  conversations: Record<string, Conversation[]>,
): Record<string, Conversation[]> {
  const next: Record<string, Conversation[]> = {};
  for (const [wsId, convs] of Object.entries(conversations)) {
    next[wsId] = convs.map((c) => ({ ...c, messages: settleInterruptedMessages(c.messages) }));
  }
  return next;
}

/**
 * B3 重新回答 (design spec §2.1, PO decision e448): the degraded regenerate
 * entry hangs ONLY on the most recent failed reply — and only while it is
 * still the last message of the conversation. The action regenerates the
 * whole round (old retry semantics: everything after the original user
 * message is discarded), so an older failure with newer turns after it must
 * not offer the entry — that would delete the later conversation, the hidden
 * destruction the spec refuses to expose. Earlier failures keep only
 * copy/delete (story X likewise took「继续」off them).
 *
 * Returns the assistant message id to hang the entry on, or null when there
 * is no eligible target. The caller additionally gates on "the conversation
 * is not generating right now".
 */
export function restartTargetMessage(messages: Message[]): string | null {
  const last = messages[messages.length - 1];
  if (!last || last.role !== "assistant") return null;
  if (last.status !== "interrupted" && last.status !== "error") return null;
  return last.id;
}

/**
 * B2 一键继续 (story X, 2026-12-30 PO 裁定): the「继续」entry hangs ONLY on
 * an interrupted / failed-empty reply that is still the conversation's last
 * message, and only while the conversation is not generating. Continuing an
 * older bubble would silently cut the newer turns after it out of the
 * engine's transcript (the engine's continue seed drops everything past the
 * target turn; the UI keeps showing them), so the entry must not be offered
 * there — earlier interrupted replies keep only copy/delete. The same
 * "target must be last" shape the backend guards (run_turn_continue rejects
 * such continues outright).
 *
 * Unlike [`restartTargetMessage`] the generating gate is a parameter: all
 * three render conditions (last / nothing after it / not generating) live in
 * this one pure function, so the render decision is testable end to end.
 *
 * Returns the assistant message id to hang the entry on, or null when there
 * is no eligible target.
 */
export function continueTargetMessage(
  messages: Message[],
  isGenerating: boolean,
): string | null {
  if (isGenerating) return null;
  const last = messages[messages.length - 1];
  if (!last || last.role !== "assistant") return null;
  if (last.status !== "interrupted" && !(last.status === "error" && !last.content.trim())) {
    return null;
  }
  return last.id;
}

/**
 * Nearest user message strictly before index `from` — the original prompt of
 * the round a failed assistant reply belongs to (used by the 重新回答
 * handler; same lookup the「继续」seed build does). Null when none exists.
 */
export function nearestUserBefore(messages: Message[], from: number): Message | null {
  for (let i = from - 1; i >= 0; i--) {
    if (messages[i].role === "user") return messages[i];
  }
  return null;
}

/**
 * 过程卡头部的「处理中断了」判定（spec v1.2 §3.1）：回合没有正常收尾——
 * 仍是 interrupted，或以 error 收尾——但留有冻结的中断步骤时，头部按中断态
 * 渲染（「处理中断了 · 已完成 N 步」），与行内「已中断」标记同口径。
 * 设计师观察①（并入 B3）：此前头部只认 status=interrupted，error 收尾又
 * 留着中断步骤的回合头部还是完成态、行里却有「已中断」。续写跑完的 done
 * 气泡即使残留旧中断行，头部仍是完成态（回合已完成）。
 */
export function processHeadInterrupted(
  running: boolean,
  status: Message["status"] | undefined,
  tools: ToolStep[] | undefined,
): boolean {
  if (running) return false;
  if (status !== "interrupted" && status !== "error") return false;
  return !!tools?.some((t) => t.status === "interrupted");
}
