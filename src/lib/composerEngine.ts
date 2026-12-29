import type { AgentEngineId } from "../types";

/** What `handleModelChange` should do with a model-chip selection. */
export type ModelChangePlan =
  | { kind: "setConversation"; conversationId: string; model: string | undefined }
  | { kind: "createConversation"; model: string }
  | { kind: "noop" };

/** The engine the composer chips act on: the active conversation's own engine,
 *  falling back to the app default when no conversation object exists yet. An
 *  empty session (fresh install, or every session deleted/archived) creates no
 *  conversation object at cold start, so without the fallback the model chip
 *  would vanish from the dock entirely (E 验收缺陷①). */
export function resolveComposerEngine(
  conversationEngine: AgentEngineId | undefined,
  defaultEngine: AgentEngineId,
): AgentEngineId {
  return conversationEngine ?? defaultEngine;
}

/** Route a model-chip selection to its landing point. A live conversation
 *  carries the override itself; an empty session has no object to write to,
 *  so selecting a concrete model materializes the session (default engine +
 *  the picked model) instead of being silently dropped. Selecting "auto"
 *  (undefined) on an empty session is a no-op — nothing to remember. */
export function planModelChange(
  activeConversationId: string | undefined,
  model: string | undefined,
): ModelChangePlan {
  if (activeConversationId) {
    return { kind: "setConversation", conversationId: activeConversationId, model };
  }
  return model ? { kind: "createConversation", model } : { kind: "noop" };
}

/** Move the empty-session draft into a freshly created conversation. Typing
 *  in the empty session stores text under the `"new"` key; picking a model
 *  there materializes a conversation and switches the composer to its own
 *  draft slot — without this move the typed text would look lost (E 验收
 *  缺陷③, #29 自带). Move semantics: the text now belongs to the session,
 *  so the `"new"` slot is cleared. Drafts are text-only (`Record<string,
 *  string>`); attachments live in InputBar-local component state, are not
 *  keyed by conversation, and are never touched here — switching activeId
 *  leaves them in place, so nothing can be silently dropped at this step.
 *  Returns the same object unchanged when there is nothing to move (empty
 *  `"new"` slot, or createConversation failed and `newConversationId` is
 *  empty). */
export function migrateEmptySessionDraft(
  drafts: Record<string, string>,
  newConversationId: string,
): Record<string, string> {
  const seed = drafts["new"] ?? "";
  if (!newConversationId || !seed) return drafts;
  const next = { ...drafts, [newConversationId]: seed };
  delete next["new"];
  return next;
}
