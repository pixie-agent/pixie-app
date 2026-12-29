/**
 * 流式增量 → 会话状态的纯管线（自 useChat.ts 抽出，零 React/零 Tauri 依赖）。
 *
 * 抽出的动机（P0 排查 5b80aba，2026-12-28）：流式渲染与终态结算的可测性。
 * useChat 里的事件订阅、rAF 调度、React 状态壳留原处；这里只保留
 * 「一批增量/一个终态事件」打到 Record<string, Conversation[]> 上的纯变换，
 * node --test 直接喂序列即可复现 240s 长轮与停止竞态两类缺陷。
 */

import type {
  Conversation,
  Message,
  MessageUsage,
  ResponseTool,
  ResponseUsage,
  ToolStep,
} from "../types";

/** 结构化的 React.RefObject<Map> 替身，保持本模块 React-free。 */
export interface ConvIndexRef {
  current: Map<string, string> | null;
}

/** convId → workspaceId 反查索引；会话集合每次变更后整体重建。 */
export function rebuildConversationIndex(
  all: Record<string, Conversation[]>,
  index: Map<string, string>,
): void {
  index.clear();
  for (const [wsId, convs] of Object.entries(all)) {
    for (const c of convs) {
      index.set(c.id, wsId);
    }
  }
}

export function findWorkspaceForConversation(
  _all: Record<string, Conversation[]>,
  convId: string,
  indexRef: ConvIndexRef,
): string | null {
  return indexRef.current?.get(convId) ?? null;
}

export function patchConversation(
  prev: Record<string, Conversation[]>,
  convId: string,
  updater: (conv: Conversation) => Conversation,
  indexRef: ConvIndexRef,
): Record<string, Conversation[]> {
  const wsId = findWorkspaceForConversation(prev, convId, indexRef);
  if (!wsId) return prev;
  return {
    ...prev,
    [wsId]: (prev[wsId] ?? []).map((c) => (c.id === convId ? updater(c) : c)),
  };
}

/** Coalesce high-frequency stream events before touching React state. */
export interface StreamBatch {
  textParts: { content: string; eventType: string }[];
  tools: ResponseTool[];
  thinkingTokens?: number;
  thinkingText?: string;
  usage?: ResponseUsage;
}

export function emptyStreamBatch(): StreamBatch {
  return { textParts: [], tools: [] };
}

export function appendStreamingText(current: string, content: string, eventType: string): string {
  if (!content) return current;
  if (eventType === "delta" || eventType === "block_start") {
    return current + content;
  }
  if (eventType === "assistant") {
    if (!current) return content;
    if (content.startsWith(current) || content === current) return content;
    if (current.endsWith(content)) return current;
    return `${current}\n\n${content}`;
  }
  return current + content;
}

export function applyToolEvent(tools: ToolStep[], tool: ResponseTool): ToolStep[] {
  const next = [...tools];
  if (tool.kind === "start") {
    if (next.some((t) => t.id === tool.tool_use_id)) return next;
    let parsedInput: unknown;
    try {
      parsedInput = tool.input ? JSON.parse(tool.input) : undefined;
    } catch {
      parsedInput = undefined;
    }
    next.push({
      id: tool.tool_use_id,
      name: tool.name ?? "tool",
      status: "running",
      input: parsedInput,
      rawInput: tool.input,
    });
    return next;
  }

  const idx = next.findIndex((t) => t.id === tool.tool_use_id);
  const status = tool.is_error ? "error" : "done";
  if (idx >= 0) {
    next[idx] = { ...next[idx], status, result: tool.content };
  } else {
    next.push({
      id: tool.tool_use_id,
      name: tool.name ?? "tool",
      status,
      result: tool.content,
    });
  }
  return next;
}

export function applyUsage(last: Message, usageEvent: ResponseUsage): MessageUsage {
  if (usageEvent.kind === "final") {
    return {
      inputTokens: usageEvent.input_tokens,
      outputTokens: usageEvent.output_tokens,
      cacheReadTokens: usageEvent.cache_read_tokens,
      cacheCreationTokens: usageEvent.cache_creation_tokens,
      costUsd: usageEvent.cost_usd,
      durationMs: usageEvent.duration_ms,
      numTurns: usageEvent.num_turns,
      model: usageEvent.model,
      stopReason: usageEvent.stop_reason,
      live: false,
    };
  }
  const prevUsage = last.usage ?? {
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheCreationTokens: 0,
  };
  return {
    inputTokens: prevUsage.inputTokens + usageEvent.input_tokens,
    outputTokens: prevUsage.outputTokens + usageEvent.output_tokens,
    cacheReadTokens: prevUsage.cacheReadTokens + usageEvent.cache_read_tokens,
    cacheCreationTokens: prevUsage.cacheCreationTokens + usageEvent.cache_creation_tokens,
    live: true,
  };
}

/** 把一批流式增量打到目标会话最后一条 assistant 消息上。
 *  正文只在消息仍在途（status === "streaming"）时追加——终态后的批次内容
 *  会被丢弃，所以翻终态前必须先 flush（见 useChat stopGeneration）。
 *
 *  `targetMessageId`（B2 续写）：续写期间流式事件必须落到被打断的原气泡上，
 *  而不是最后一条消息——后面可能有更新的消息。找不到目标时批次被丢弃
 *  （与「终态后到达」同一处理），绝不落到错误的消息上。 */
export function applyStreamBatch(
  prev: Record<string, Conversation[]>,
  convId: string,
  batch: StreamBatch,
  indexRef: ConvIndexRef,
  targetMessageId?: string,
): Record<string, Conversation[]> {
  return patchConversation(prev, convId, (conv) => {
    const msgs = [...conv.messages];
    let idx = msgs.length - 1;
    if (targetMessageId !== undefined) {
      const found = msgs.findIndex((m) => m.id === targetMessageId);
      if (found < 0) return conv;
      idx = found;
    }
    const last = msgs[idx];
    if (!last || last.role !== "assistant") return conv;

    let updated: Message = { ...last };

    for (const { content, eventType } of batch.textParts) {
      if (updated.status === "streaming") {
        updated = {
          ...updated,
          content: appendStreamingText(updated.content, content, eventType),
        };
      }
    }

    if (batch.tools.length > 0) {
      let tools = [...(updated.tools ?? [])];
      for (const tool of batch.tools) {
        tools = applyToolEvent(tools, tool);
      }
      updated = { ...updated, tools };
    }

    if (batch.thinkingTokens !== undefined) {
      updated = { ...updated, thinkingTokens: batch.thinkingTokens };
    }

    if (batch.thinkingText) {
      const prevText = updated.thinking ?? "";
      updated = {
        ...updated,
        thinking: prevText ? `${prevText}\n\n${batch.thinkingText}` : batch.thinkingText,
      };
    }

    if (batch.usage) {
      updated = { ...updated, usage: applyUsage(updated, batch.usage) };
    }

    msgs[idx] = updated;
    return { ...conv, messages: msgs, updatedAt: Date.now() };
  }, indexRef);
}
