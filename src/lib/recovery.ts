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
 * copy/delete (plus B2's「继续」).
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
