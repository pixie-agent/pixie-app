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

import type { Conversation, Message } from "../types";

/**
 * Settle one conversation's messages: assistant messages still marked
 * "streaming"/"sending" become "interrupted" when they have partial content,
 * or "error" when nothing ever arrived (existing error-block presentation).
 */
export function settleInterruptedMessages(messages: Message[]): Message[] {
  return messages.map((m) => {
    if (m.role !== "assistant" || (m.status !== "streaming" && m.status !== "sending")) {
      return m;
    }
    return { ...m, status: m.content.trim() ? "interrupted" : "error" };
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
