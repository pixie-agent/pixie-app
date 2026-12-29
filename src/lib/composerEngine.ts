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
