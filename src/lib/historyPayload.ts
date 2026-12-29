// Story S「重启后上下文续上」: assemble the conversation history the UI
// reports to the backend on send / retry / continue, from the in-memory
// message list (the same list the history.jsonl bootstrap loaded — the file
// format itself is untouched; this is a per-invoke parameter, not a persisted
// shape). The backend uses the report ONLY when its own transcript holds
// nothing (a process restart wiped the session map) and ignores it on warm
// paths, so reporting always is safe: neither side has to guess whether the
// session survived.
//
// The report mirrors what a request ever carried — text and completed tool
// steps in display order. What never reached the engine stays out: images
// (never forwarded to pixie-pi), thinking (never re-sent, B2 precedent),
// statuses and usage (UI-only). Pure failure bubbles (an assistant message
// with neither text nor completed tools) contribute nothing and are skipped.

import type { Message, ToolStep } from "../types";

/** One tool step in the backend's report shape (the same shape the B2
 *  continue's `tools` field already carries). */
export interface ReportedTool {
  id: string;
  name: string;
  /** Raw JSON arguments as received; `null` maps to `{}` on the backend. */
  input: string | null;
  /** The tool's answer text; `null` maps to an empty string. */
  result: string | null;
  is_error: boolean;
}

/** One history entry in the backend's report shape. */
export interface ReportedMessage {
  role: "user" | "assistant";
  content: string;
  /** Only assistant bubbles carry steps; user entries omit the field. */
  tools?: ReportedTool[];
}

/** Completed tool steps as the backend report expects them. Steps that were
 *  still running (or interrupted without a result) are left out — a dangling
 *  `tool_use` without its `tool_result` is a request the API rejects; whether
 *  to re-issue such a call is the model's decision on the next turn (B2 口径,
 *  与一键继续的上报同一映射，提取公用). */
export function toolsForBackend(steps: ToolStep[] | undefined): ReportedTool[] {
  return (steps ?? [])
    .filter((t) => (t.status === "done" || t.status === "error") && t.result !== undefined)
    .map((t) => ({
      id: t.id,
      name: t.name,
      input: t.rawInput ?? null,
      result: t.result ?? null,
      is_error: t.status === "error",
    }));
}

/** Whether an assistant message contributes anything a request could carry. */
function carriesContent(msg: Message): boolean {
  return Boolean(msg.content.trim()) || toolsForBackend(msg.tools).length > 0;
}

/** The history report for one conversation: the messages in display order,
 *  stripped to what the backend can map onto its transcript. Returns
 *  undefined when there is nothing usable (a fresh conversation, an empty
 *  list) — the invoke then stays exactly as it was before story S.
 *
 *  S4 空边界: a report that fails to build must never block the send — any
 *  error degrades to undefined (message only, pre-story behavior) with a log.
 */
export function buildHistoryPayload(
  messages: Message[] | undefined,
): ReportedMessage[] | undefined {
  try {
    const out: ReportedMessage[] = [];
    for (const msg of messages ?? []) {
      if (msg.role === "user") {
        // Raw content, exactly as the UI holds it — an old KB context wrapper
        // is part of what the live transcript had, so it stays.
        out.push({ role: "user", content: msg.content });
      } else if (msg.role === "assistant" && carriesContent(msg)) {
        out.push({ role: "assistant", content: msg.content, tools: toolsForBackend(msg.tools) });
      }
      // "system" entries and content-less assistant bubbles never reach the
      // transcript (the backend drops unanswered user turns the same way a
      // live session rolls a failed turn back).
    }
    return out.length > 0 ? out : undefined;
  } catch (e) {
    console.error("[history] building the history report failed; sending without it", e);
    return undefined;
  }
}
