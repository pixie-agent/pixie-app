import { useState, useEffect, useCallback, useRef, useMemo, startTransition } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import type {
  Conversation,
  Message,
  EngineStatus,
  AgentEngineId,
  ResponseChunk,
  ResponseDone,
  ResponseError,
  ResponseTool,
  ResponseUsage,
  ResponseThinking,
  ResponseThinkingText,
  WorkspaceState,
  EngineModelConfigs,
  TaskRunRecord,
} from "../types";
import { AGENT_ENGINES } from "../types";
import { getConfig, getHistory, setHistory, updateConfig } from "../lib/storage";
import {
  historySaveInit,
  historySaveStep,
  historySnapshot,
  withSentTurn,
  type HistorySaveState,
} from "../lib/historySave";
import {
  ensureGatewayModel,
  fetchGatewayStatus,
  gatewayStatus,
  hasCustomModelConfig,
  listenGatewayEvents,
  subscribeGateway,
} from "../lib/gateway";
import { describeModelFailure, modelNotConfigured, type ModelFailure } from "../lib/modelErrors";
import {
  buildHistoryPayload,
  toolsForBackend,
  type ReportedMessage,
} from "../lib/historyPayload";
import {
  generationTracker,
  interruptedStatusFor,
  lateErrorIsSettleEcho,
  requestNotificationPermissionOnce,
  terminalContentBackfillable,
  terminalEventPatchable,
} from "../lib/generationTracking";
import { settleInterruptedConversations, settleRunningTools } from "../lib/recovery";
import { mergeScheduledRun } from "../lib/scheduledRunMerge";
import {
  applyStreamBatch,
  emptyStreamBatch,
  findWorkspaceForConversation,
  patchConversation,
  rebuildConversationIndex,
  type StreamBatch,
} from "../lib/streamBatch";
import i18n from "../i18n";

/** How long startup waits for the first key claim before reading the engine
 *  statuses. A quick claim is over well within this, so a fresh install lands
 *  in a ready app; a slow one finishes in the background and the status is
 *  re-read when it does (see `subscribeGateway` in `useChat`). */
const STARTUP_MODEL_WAIT_MS = 2_500;

/** At most this much between two key claims triggered by the network coming back. */
const ONLINE_RETRY_MIN_MS = 10_000;

/** B2 一键继续: one resume target per conversation — which interrupted bubble
 *  is being continued (its streamed text is the seed prefix). The ref is read
 *  by the event handlers to settle THAT message; the state mirrors it for
 *  rendering (the bubble's own「续写中」strip). */
interface ResumeTarget {
  messageId: string;
  prefix: string;
}

/** The engine statuses with the builtin engine already probed. That probe is a
 *  local check — is a model key configured? — so it costs nothing to run here,
 *  and it lets a fresh install that has just claimed its key skip the setup
 *  screen. */
async function fetchEngineStatuses(): Promise<EngineStatus[]> {
  const statuses = await invoke<EngineStatus[]>("check_engines_available");
  return Promise.all(
    statuses.map((status) =>
      status.id === "builtin" && status.available && status.auth_state !== "ready"
        ? invoke<EngineStatus>("probe_engine", { engine: status.id }).catch(() => status)
        : status,
    ),
  );
}

/** A fresh reading of the statuses, keeping what was probed before: the cheap
 *  re-check knows nothing about login state, so the earlier result is kept as
 *  long as availability is the same, and dropped when it changed. */
function mergeEngineStatuses(prev: EngineStatus[], fresh: EngineStatus[]): EngineStatus[] {
  return fresh.map((status) => {
    const old = prev.find((p) => p.id === status.id);
    if (old && old.available === status.available) {
      return { ...status, auth_state: old.auth_state, probe_error: old.probe_error };
    }
    return status;
  });
}

function basename(p: string): string {
  const norm = p.replace(/\\/g, "/");
  const parts = norm.split("/").filter(Boolean);
  return parts[parts.length - 1] ?? p;
}

function normalizeConversation(conv: Conversation): Conversation {
  return {
    ...conv,
    engine: conv.engine ?? "builtin",
  };
}

/** 故事 A：前台服务通知文案，按前端当前语言给（服务缺省时用中文兜底）。 */
function generationNotificationPayload(): string {
  return JSON.stringify({
    channelName: i18n.t("notification.channelName"),
    title: i18n.t("notification.title"),
    text: i18n.t("notification.text"),
    stopLabel: i18n.t("notification.stop"),
  });
}

export interface ConversationEntry {
  conversation: Conversation;
  workspaceId: string;
}

function generateId(): string {
  return crypto.randomUUID();
}

/**
 * Conversation ids whose current send turn has received an agent-error event.
 * A turn that fails mid-stream still resolves its send_message invoke with the
 * partial text (the backend returns Ok(Some(final_text)) for error turns), so
 * the success path must not mark the message "done" over the failure — this
 * set is the per-turn marker. Cleared when a new send starts in the
 * conversation and consumed when the turn's invoke resolves.
 */
const turnErroredConvIds = new Set<string>();

function generateTitle(content: string): string {
  // Strip KB context block if present (injected by KB toggle in InputBar).
  // The context is wrapped in <details>...</details> tags.
  const stripped = content.replace(/^<details\b[\s\S]*?<\/details>\n*/, "").trim();
  // The title is the first line, at most 20 characters.
  const firstLine = (stripped.split("\n")[0] ?? "").trim();
  if (!firstLine) return i18n.t("history.untitled");
  if (firstLine.length <= 20) return firstLine;
  return firstLine.slice(0, 20) + "…";
}

/** Build a full markdown transcript from conversation messages.
 *  Includes text, images (as Obsidian ![[embeds]]), tool calls, and thinking.
 *  Skips system/empty messages. Optionally appends the final assistant text
 *  (from agent-done) with dedup. */
function buildTranscript(messages: Message[]): string {
  const parts: string[] = [];
  for (const msg of messages) {
    if (msg.role === "system") continue;

    const heading = msg.role === "user" ? "## User" : "## Assistant";
    const subParts: string[] = [];

    // Text content.
    const text = msg.content.trim();
    if (text) subParts.push(text);

    // Images — embed as Obsidian wiki-link images.
    if (msg.images?.length) {
      const imageLines = msg.images.map((img) => {
        const filename = img.split("/").pop() ?? img;
        return `![[${filename}]]`;
      });
      subParts.push(imageLines.join("\n"));
    }

    // Tool calls.
    if (msg.tools?.length) {
      const toolLines = msg.tools.map((t) => {
        let line = `> **🔧 ${t.name}**`;
        if (t.rawInput) line += `\n> Input: \`${truncateStr(t.rawInput, 200)}\``;
        else if (t.input) line += `\n> Input: \`${truncateStr(JSON.stringify(t.input), 200)}\``;
        if (t.result) line += `\n> Result: ${truncateStr(t.result, 300)}`;
        return line;
      });
      subParts.push(toolLines.join("\n\n"));
    }

    // Thinking content.
    if (msg.thinking?.trim()) {
      subParts.push(`<details>\n<summary>Thinking</summary>\n\n${msg.thinking.trim()}\n\n</details>`);
    }

    if (subParts.length === 0) continue;
    parts.push(`${heading}\n\n${subParts.join("\n\n")}`);
  }

  return parts.join("\n\n");
}

function truncateStr(s: string, max: number): string {
  if (s.length <= max) return s;
  return s.slice(0, max) + "…";
}

// 流式管线纯逻辑（patchConversation / rebuildConversationIndex / StreamBatch /
// appendStreamingText / applyToolEvent / applyUsage / applyStreamBatch）已抽到
// src/lib/streamBatch.ts —— 零依赖可直测，P0 排查（2026-12-28）的宿主复现
// 用例依赖它。

function workspaceActivity(
  wsId: string,
  allConversations: Record<string, Conversation[]>,
  generatingIds: Set<string>,
): { latest: number; running: boolean } {
  const convs = allConversations[wsId] ?? [];
  let latest = 0;
  let running = false;
  for (const c of convs) {
    if (c.updatedAt > latest) latest = c.updatedAt;
    if (generatingIds.has(c.id)) running = true;
  }
  return { latest, running };
}

/** Most recently active first; workspaces with running agents pinned to the top. */
function sortWorkspacesByActivity(
  workspaces: WorkspaceState[],
  allConversations: Record<string, Conversation[]>,
  generatingIds: Set<string>,
): WorkspaceState[] {
  return [...workspaces].sort((a, b) => {
    const aa = workspaceActivity(a.id, allConversations, generatingIds);
    const bb = workspaceActivity(b.id, allConversations, generatingIds);
    if (aa.running !== bb.running) return aa.running ? -1 : 1;
    if (aa.latest !== bb.latest) return bb.latest - aa.latest;
    return a.name.localeCompare(b.name);
  });
}

export function useChat(engineModelConfigs: EngineModelConfigs) {
  const [workspaces, setWorkspaces] = useState<WorkspaceState[]>([]);
  const [activeWorkspaceId, setActiveWorkspaceId] = useState<string | null>(null);
  const [allConversations, setAllConversations] = useState<Record<string, Conversation[]>>({});
  const [activeId, setActiveId] = useState<string | null>(null);
  const [generatingIds, setGeneratingIds] = useState<Set<string>>(new Set());
  const [engineStatuses, setEngineStatuses] = useState<EngineStatus[] | null>(null);
  /** Engine ids that have passed a readiness probe before (persisted). Lets a
   *  returning user enter the app without re-running a billable ping on launch. */
  const [knownReadyEngines, setKnownReadyEngines] = useState<AgentEngineId[]>(() =>
    getConfig().knownReadyEngines,
  );
  const [defaultEngine, setDefaultEngine] = useState<AgentEngineId>(
    () => getConfig().defaultEngine,
  );
  /** What the error banner shows: the message, and what the user can do about
   *  it (retry the key claim, open Settings) when there is something to do. */
  const [error, setError] = useState<ModelFailure | null>(null);
  const [loaded, setLoaded] = useState(false);
  const [defaultWorkspacePath, setDefaultWorkspacePath] = useState<string>("");

  const unlistenRefs = useRef<Array<() => void>>([]);
  const activeIdRef = useRef<string | null>(activeId);
  const allConversationsRef = useRef(allConversations);
  /** 故事 A：native 事件回调（window handler）读的最新 generatingIds 快照。 */
  const generatingIdsRef = useRef<Set<string>>(generatingIds);
  /** 故事 A：通知「停止」回调里用的最新 stopGeneration（声明在后，先给空实现占位）。 */
  const stopGenerationRef = useRef<(convId?: string) => Promise<void>>(async () => {});
  /** Reverse index: conversationId → workspaceId for O(1) lookups. */
  const convIndexRef = useRef<Map<string, string>>(new Map());
  /** Number of the latest engine status reading; an older result is not applied. */
  const statusCheckSeqRef = useRef(0);
  /** Settles once the backend has the custom model config and — unless the
   *  user brings their own model — a gateway key was made sure of. */
  const modelReadyRef = useRef<Promise<void>>(Promise.resolve());
  /** When the network coming back last triggered a key claim. */
  const onlineRetryAtRef = useRef(0);
  const streamBatchesRef = useRef(new Map<string, StreamBatch>());
  const streamFlushScheduledRef = useRef(false);
  /** B2 续写目标:convId → {messageId, prefix}。ref 供事件/结算读,state 供渲染。 */
  const continueTargetsRef = useRef<Map<string, ResumeTarget>>(new Map());
  const [resumeMap, setResumeMap] = useState<Record<string, ResumeTarget>>({});
  /** 注册/注销一个续写目标(ref 与渲染 state 同步;ref 删除走这里,不散落)。 */
  const setResumeTarget = useCallback((convId: string, target: ResumeTarget | null) => {
    if (target) continueTargetsRef.current.set(convId, target);
    else continueTargetsRef.current.delete(convId);
    setResumeMap((prev) => {
      const next = { ...prev };
      if (target) next[convId] = target;
      else delete next[convId];
      return next;
    });
  }, []);
  // Timestamp of the last streamed UI flush, for rate-limiting (see below).
  const lastStreamFlushAtRef = useRef(0);
  // Cap streamed UI updates to ~20fps. Each flush rebuilds the conversation
  // tree and re-renders the sidebar/memos + reflows the growing reply; running
  // that on every animation frame (60fps) saturates the main thread once a
  // session has history, freezing the UI. Text is perfectly readable at 20fps.
  // agent-done/agent-error flushes bypass this throttle (immediate).
  const STREAM_FLUSH_MIN_MS = 50;
  // rAF 链断线兜底（P0 排查 5b80aba，2026-12-28）：tick 挂在 requestAnimationFrame
  // 上，而 rAF 回调在页面不可见的帧窗口里根本不执行（键盘收起/截屏遮挡/系统
  // 冻结 WebView 渲染进程——QA logcat 实录 17:37:50 freezing sandboxed_process）。
  // 一旦某个已调度的 tick 没跑成，streamFlushScheduledRef 永远卡在 true，此后
  // 所有增量只入队不刷新，直到某个旁路的直接 flush（agent-done/invoke 终态）
  // 才落字——正是「流中零正文、完成才见全文」的形态。定时器不依赖帧调度：
  // 页面重新可见后 250ms 内强制走一次 tick，把链重建起来。
  const STREAM_FLUSH_WATCHDOG_MS = 250;
  const streamFlushWatchdogRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  /** 落盘调度（historySave.ts 的纯状态机）：脏轮起点 + 尾随定时器句柄。 */
  const historySaveStateRef = useRef<HistorySaveState>(historySaveInit());
  const historySaveTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const flushStreamBatches = useCallback((onlyConvId?: string) => {
    const pending = streamBatchesRef.current;
    if (pending.size === 0) return;

    const toFlush = onlyConvId
      ? (() => {
          const batch = pending.get(onlyConvId);
          if (!batch) return null;
          pending.delete(onlyConvId);
          return new Map([[onlyConvId, batch] as const]);
        })()
      : (() => {
          const all = new Map(pending);
          pending.clear();
          return all;
        })();

    if (!toFlush || toFlush.size === 0) return;

    startTransition(() => {
      setAllConversations((prev) => {
        let next = prev;
        for (const [convId, batch] of toFlush) {
          // B2 续写:流式增量必须落到被打断的原气泡,不是最后一条消息。
          const target = continueTargetsRef.current.get(convId);
          next = applyStreamBatch(next, convId, batch, convIndexRef, target?.messageId);
        }
        return next;
      });
    });
  }, []);

  const scheduleStreamFlush = useCallback(() => {
    if (streamFlushScheduledRef.current) return;
    streamFlushScheduledRef.current = true;
    const tick = () => {
      if (!streamFlushScheduledRef.current) return; // watchdog 已代跑
      if (performance.now() - lastStreamFlushAtRef.current < STREAM_FLUSH_MIN_MS) {
        // Too soon since the last flush — wait one more frame to keep the
        // update rate capped, giving the main thread room to stay responsive.
        requestAnimationFrame(tick);
        return;
      }
      streamFlushScheduledRef.current = false;
      if (streamFlushWatchdogRef.current !== null) {
        clearTimeout(streamFlushWatchdogRef.current);
        streamFlushWatchdogRef.current = null;
      }
      lastStreamFlushAtRef.current = performance.now();
      flushStreamBatches();
    };
    requestAnimationFrame(tick);
    // 兜底链路：rAF 回调丢了（页面不可见/渲染进程冻结）也不至于永久卡死。
    // 定时器走的是另一条调度路径，250ms 后无论 rAF 是否恢复都能把批刷出去。
    if (streamFlushWatchdogRef.current !== null) clearTimeout(streamFlushWatchdogRef.current);
    streamFlushWatchdogRef.current = setTimeout(tick, STREAM_FLUSH_WATCHDOG_MS);
  }, [flushStreamBatches]);

  const queueStreamUpdate = useCallback(
    (convId: string, mutate: (batch: StreamBatch) => void) => {
      let batch = streamBatchesRef.current.get(convId);
      if (!batch) {
        batch = emptyStreamBatch();
        streamBatchesRef.current.set(convId, batch);
      }
      mutate(batch);
      scheduleStreamFlush();
    },
    [scheduleStreamFlush],
  );

  useEffect(() => {
    activeIdRef.current = activeId;
  }, [activeId]);

  useEffect(() => {
    generatingIdsRef.current = generatingIds;
  }, [generatingIds]);

  useEffect(() => {
    allConversationsRef.current = allConversations;
    // Rebuild the convId → wsId index whenever conversations change.
    rebuildConversationIndex(allConversations, convIndexRef.current);
  }, [allConversations]);

  const activeWorkspace = useMemo(() => {
    const fromList = workspaces.find((w) => w.id === activeWorkspaceId);
    if (fromList) return fromList;
    // Workspace was removed from list but conversations may still reference it;
    // allow continued chatting as long as the path is still valid.
    if (activeWorkspaceId) {
      const path = activeWorkspaceId;
      return { id: path, path, name: path.split("/").pop() ?? path };
    }
    return null;
  }, [workspaces, activeWorkspaceId]);

  const sortedWorkspaces = useMemo(
    () => sortWorkspacesByActivity(workspaces, allConversations, generatingIds),
    [workspaces, allConversations, generatingIds],
  );

  const unifiedConversations = useMemo(
    () => historySnapshot(allConversations),
    [allConversations],
  );

  const activeConversation = useMemo(() => {
    if (!activeId) return null;
    // Avoid reading refs during render (eslint react-hooks/refs). Scan the
    // conversations map to resolve the active conversation.
    for (const convs of Object.values(allConversations)) {
      const found = convs.find((c) => c.id === activeId);
      if (found) return found;
    }
    return null;
  }, [activeId, allConversations]);

  const isGenerating = activeId ? generatingIds.has(activeId) : false;

  /** Read the engine statuses. `initial` is the reading that ends the splash
   *  screen. Only the latest reading is applied, so a slower older one cannot
   *  overwrite a newer state; a failed re-read keeps what is shown. */
  const readEngineStatuses = useCallback(async (initial: boolean) => {
    const seq = ++statusCheckSeqRef.current;
    let fresh: EngineStatus[];
    try {
      fresh = await fetchEngineStatuses();
    } catch {
      // Nothing has been shown yet: say so rather than stay on the splash.
      if (seq === statusCheckSeqRef.current) {
        setEngineStatuses((prev) =>
          prev ?? [
            { id: "builtin", display_name: "Builtin", available: false, error: "Failed to check engines" },
          ],
        );
      }
      return;
    }
    if (seq !== statusCheckSeqRef.current) return;
    setEngineStatuses((prev) => (initial || !prev ? fresh : mergeEngineStatuses(prev, fresh)));
  }, []);

  // Sync per-engine model config to Rust backend. The backend decides where the
  // model comes from from that config, so the zero-config step follows right
  // after it: unless the user brings their own model, make sure this device
  // holds a gateway key (one that is already held is reused without any network
  // access). Its outcome is reported through `subscribeGateway` below, which is
  // what re-reads the engine statuses. With a custom model nothing is claimed,
  // so the backend's answer is read here (the AI service card and the model
  // list must show the user's model as soon as it is filled in, not at the
  // next visit to Settings) and the statuses are re-read right after.
  useEffect(() => {
    const syncs = AGENT_ENGINES.map(({ id }) => {
      const cfg = engineModelConfigs[id];
      const config: Record<string, string> = {};
      for (const [k, v] of Object.entries(cfg)) {
        if (v) config[k] = v;
      }
      return invoke("set_engine_model_config", { engine: id, config }).catch(() => {});
    });
    modelReadyRef.current = (async () => {
      await Promise.all(syncs);
      const builtin = engineModelConfigs.builtin as Record<string, string | undefined>;
      if (hasCustomModelConfig(builtin)) {
        await fetchGatewayStatus();
        await readEngineStatuses(false);
      } else {
        await ensureGatewayModel();
      }
    })();
  }, [engineModelConfigs, readEngineStatuses]);

  // Load data
  useEffect(() => {
    // Seeded from disk via the storage module (bootstrap() already resolved
    // before this hook mounted). Group history entries back into the
    // workspaceId → Conversation[] shape the rest of this effect expects.
    const cfg = getConfig();
    const conversationsFromHistory: Record<string, Conversation[]> = {};
    for (const { workspaceId, conversation } of getHistory()) {
      (conversationsFromHistory[workspaceId] ??= []).push(conversation);
    }
    const raw = {
      workspaces: cfg.workspaces,
      activeWorkspaceId: cfg.activeWorkspaceId,
      conversations: conversationsFromHistory,
    };

    let conversations: Record<string, Conversation[]> = {};
    const seen = new Set<string>();
    const workspaces: WorkspaceState[] = [];
    for (const w of raw.workspaces) {
      if (seen.has(w.path)) continue;
      seen.add(w.path);
      workspaces.push({ ...w, id: w.path });
      const byOld = raw.conversations[w.id] ?? [];
      const byPath = raw.conversations[w.path] ?? [];
      conversations[w.path] = (byPath.length >= byOld.length ? byPath : byOld).map(normalizeConversation);
    }
    // Restore orphaned conversations whose workspace was removed from the list
    // but whose data still exists in storage.
    for (const [key, convs] of Object.entries(raw.conversations)) {
      if (seen.has(key)) continue;
      const normalized = convs.map(normalizeConversation);
      if (normalized.length > 0) {
        conversations[key] = normalized;
        seen.add(key);
      }
    }

    // B1 cold-start recovery: an assistant message still marked mid-flight can
    // only be the remains of a killed process — settle it to "interrupted"
    // (partial content kept, no generation cursor). Runs only over what this
    // effect just loaded from history; runtime placeholders (the running-task
    // card from addRunningTask) are created later and are never touched.
    conversations = settleInterruptedConversations(conversations);

    // Ensure a default workspace exists so the user can always start a conversation.
    const ensureDefault = async () => {
      let configuredDefault = "";
      try {
        configuredDefault = await invoke<string>("get_default_workspace_path");
      } catch { /* ignore */ }
      setDefaultWorkspacePath(configuredDefault);

      let wsList = workspaces;
      if (wsList.length === 0 && configuredDefault) {
        wsList = [{ id: configuredDefault, path: configuredDefault, name: basename(configuredDefault) }];
        conversations[configuredDefault] = conversations[configuredDefault] ?? [];
      }
      const legacyActivePath = raw.workspaces.find((w) => w.id === raw.activeWorkspaceId)?.path;
      const activeWorkspaceId =
        legacyActivePath ??
        (raw.activeWorkspaceId && seen.has(raw.activeWorkspaceId) ? raw.activeWorkspaceId : null) ??
        wsList[0]?.id ??
        null;

      setWorkspaces(wsList);
      setActiveWorkspaceId(activeWorkspaceId);
      // Keep the convId → wsId index in sync immediately so UI elements that
      // depend on `activeConversation` (engine/model pickers) render right away.
      rebuildConversationIndex(conversations, convIndexRef.current);
      setAllConversations(conversations);

      const convs = activeWorkspaceId ? (conversations[activeWorkspaceId] ?? []) : [];
      if (convs.length > 0) {
        setActiveId(convs[0].id);
      } else {
        const flat = historySnapshot(conversations);
        if (flat.length > 0) {
          setActiveId(flat[0].conversation.id);
          setActiveWorkspaceId(flat[0].workspaceId);
        }
      }
      setLoaded(true);
    };
    ensureDefault();
  }, []);

  // Persist history to disk. Reacts only to conversation changes (not workspace
  // selection) so switching the active session never rewrites the whole file.
  // While a turn is streaming, writes are trailing-debounced (2s) but capped
  // (故事 H 第一步): every stream change restarts the trailing timer, so a busy
  // stream would otherwise never be written until the turn ends, and a process
  // killed in between would lose everything not yet on disk. historySaveStep
  // forces a write every HISTORY_SAVE_MAX_WAIT_MS no matter how many resets.
  // Idle changes persist immediately. The storage module then coalesces and
  // serializes the actual invoke.
  useEffect(() => {
    if (!loaded) return;

    const clearTimer = () => {
      if (historySaveTimerRef.current) {
        clearTimeout(historySaveTimerRef.current);
        historySaveTimerRef.current = null;
      }
    };
    const persistNow = () => setHistory(historySnapshot(allConversationsRef.current));

    if (generatingIds.size === 0) {
      // Idle (or a turn just ended): write immediately and start a fresh streak.
      clearTimer();
      historySaveStateRef.current = historySaveStep(historySaveStateRef.current, {
        type: "flush",
      }).state;
      persistNow();
      return;
    }

    // Streaming: feed the change into the scheduler and re-arm its timer. The
    // streak start (dirtySince) survives the clear/re-arm cycle, so the cap
    // counts from the first dirty change, not from the latest one.
    clearTimer();
    const step = historySaveStep(historySaveStateRef.current, { type: "change", at: Date.now() });
    historySaveStateRef.current = step.state;
    if (step.action === "persist") {
      // Dirty streak past the cap: write right now instead of postponing again.
      persistNow();
      return;
    }
    if (step.timerMs !== null) {
      historySaveTimerRef.current = setTimeout(() => {
        historySaveTimerRef.current = null;
        const tick = historySaveStep(historySaveStateRef.current, { type: "tick" });
        historySaveStateRef.current = tick.state;
        if (tick.action === "persist") persistNow();
      }, step.timerMs);
    }
    return clearTimer;
  }, [loaded, allConversations, generatingIds]);

  useEffect(() => {
    if (activeWorkspace?.path) {
      invoke("set_active_workspace", { path: activeWorkspace.path }).catch(() => {});
    }
  }, [activeWorkspace?.path]);

  // First load: read the engine statuses once a model is in place. A key claim
  // that is still running after `STARTUP_MODEL_WAIT_MS` goes on in the
  // background — the app comes up as "not ready" and flips when it finishes.
  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const wait = new Promise<void>((resolve) => {
      timer = setTimeout(resolve, STARTUP_MODEL_WAIT_MS);
    });
    void (async () => {
      await Promise.race([modelReadyRef.current, wait]);
      if (!cancelled) await readEngineStatuses(true);
    })();
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [readEngineStatuses]);

  // A key claimed, swapped or renewed anywhere — Settings, a retry, a silent
  // swap in the middle of a turn — can change whether a model is available.
  useEffect(
    () =>
      subscribeGateway(() => {
        void readEngineStatuses(false);
      }),
    [readEngineStatuses],
  );

  // First launch while offline, or the key expired while the network was down:
  // the moment the network is back, ask again (outside the cool-down).
  useEffect(() => {
    const onOnline = () => {
      const status = gatewayStatus();
      if (status && status.activeSource !== "none") return;
      const now = Date.now();
      if (now - onlineRetryAtRef.current < ONLINE_RETRY_MIN_MS) return;
      onlineRetryAtRef.current = now;
      void ensureGatewayModel({ force: true });
    };
    window.addEventListener("online", onOnline);
    return () => window.removeEventListener("online", onOnline);
  }, []);

  // Mirror session/settings state owned by this hook into config.json (merged
  // into the module singleton alongside App-owned fields, then coalesced).
  useEffect(() => {
    if (loaded) updateConfig({ workspaces });
  }, [loaded, workspaces]);

  useEffect(() => {
    if (loaded) updateConfig({ activeWorkspaceId });
  }, [loaded, activeWorkspaceId]);

  useEffect(() => {
    if (loaded) updateConfig({ defaultEngine });
  }, [loaded, defaultEngine]);

  // Listen to Tauri events — route updates by conversation_id, not active workspace.
  useEffect(() => {
    const batches = streamBatchesRef.current;
    const pendingUnlistens: Array<() => void> = [];

    async function setup() {
      const u1 = await listen<ResponseChunk>("agent-response", (event) => {
        const { conversation_id, content, event_type } = event.payload;
        queueStreamUpdate(conversation_id, (batch) => {
          batch.textParts.push({ content, eventType: event_type });
        });
      });
      pendingUnlistens.push(u1);

      const u2 = await listen<ResponseDone>("agent-done", (event) => {
        const done = event.payload;
        flushStreamBatches(done.conversation_id);

        // B2 续写:这次 done 结算的是被打断的原气泡,不是最后一条消息。
        // 内容 = 种子前缀 + 后端返回的续写文本(流式增量已先 flush 进正文,
        // 与「prefix + full_text」等价,这里按权威值整体覆写)。
        const resumeTarget = continueTargetsRef.current.get(done.conversation_id);
        if (resumeTarget) {
          setAllConversations((prev) =>
            patchConversation(prev, done.conversation_id, (conv) => {
              const msgs = [...conv.messages];
              const idx = msgs.findIndex((m) => m.id === resumeTarget.messageId);
              if (idx >= 0 && msgs[idx].role === "assistant" && terminalEventPatchable(msgs[idx].status)) {
                const continued = done.full_text
                  ? resumeTarget.prefix + done.full_text
                  : msgs[idx].content;
                msgs[idx] = {
                  ...msgs[idx],
                  content: continued,
                  status: "done",
                  timestamp: Date.now(),
                };
              }
              return { ...conv, messages: msgs, updatedAt: Date.now() };
            }, convIndexRef),
          );
          continueTargetsRef.current.delete(done.conversation_id);
          setResumeMap((prev) => {
            const next = { ...prev };
            delete next[done.conversation_id];
            return next;
          });
          setGeneratingIds((prev) => {
            const next = new Set(prev);
            next.delete(done.conversation_id);
            return next;
          });
          // 故事 A:续写也是一路生成,归还真保活(幂等)
          generationTracker.finish(done.conversation_id);
          setError(null);
          // 续写成功不写知识库:半截正文已在首轮写过一次,追加续写段没有
          // 意义(设计口径)。
          return;
        }

        setAllConversations((prev) =>
          patchConversation(prev, done.conversation_id, (conv) => {
            const msgs = [...conv.messages];
            const last = msgs[msgs.length - 1];
            // 缺陷③终态守卫：已归位（interrupted）/已定终（done/error）的消息
            // 不被晚到的 agent-done 冲写——zombie turn 正常跑完也不得把
            // 「已中断」标成完成。只在途（sending/streaming）才结算。
            if (last && last.role === "assistant") {
              if (terminalEventPatchable(last.status)) {
                // Use full_text when available; fall back to the streaming-accumulated
                // content when the backend sends an empty full_text (e.g. Android
                // where the builtin engine may not capture the transcript).
                const finalContent = done.full_text || last.content;
                msgs[msgs.length - 1] = { ...last, content: finalContent, status: "done", timestamp: Date.now() };
              } else if (
                terminalContentBackfillable(last.status, last.content) &&
                done.full_text.trim().length > 0
              ) {
                // 停止竞态兜底（方向B）：手动停止已把消息乐观翻成 done，此时
                // 流式缓冲未必刷进内容（5b80aba 实测只剩一个空格）；晚到的
                // 权威全文只回填内容，状态保持 done——不升级、不翻案。
                msgs[msgs.length - 1] = { ...last, content: done.full_text };
              }
            }
            return { ...conv, messages: msgs, updatedAt: Date.now() };
          }, convIndexRef),
        );
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(done.conversation_id);
          return next;
        });
        // 故事 A：这路生成结束，归还保活（所有终态路径幂等，见 generationTracker）
        generationTracker.finish(done.conversation_id);
        // Only clear the banner when the turn actually succeeded.
        setError(null);

        // Fire-and-forget: write conversation to Obsidian vault.
        // We must NOT read allConversationsRef.current here because React state
        // updates are asynchronous — the ref still holds the pre-patch version
        // where the assistant message content hasn't been replaced with full_text.
        // Instead, patch the messages manually with the final text.
        {
          const convId = done.conversation_id;
          const wsId = findWorkspaceForConversation(allConversationsRef.current, convId, convIndexRef);
          const conv = wsId ? allConversationsRef.current[wsId]?.find((c) => c.id === convId) : undefined;
          if (conv) {
            // 缺陷③守卫：只有该 turn 真正完成（消息仍在途被本次 done 结算）才写
            // KB；归位后晚到的 done 不把用户没见过的 zombie 全文写进笔记。
            const kbLast = conv.messages[conv.messages.length - 1];
            const kbPatchable =
              kbLast && kbLast.role === "assistant" && terminalEventPatchable(kbLast.status);
            // Patch the last assistant message with full_text before building
            // the transcript, so the KB note has the complete response.
            const patchedMsgs = [...conv.messages];
            const last = patchedMsgs[patchedMsgs.length - 1];
            if (kbPatchable && last && last.role === "assistant") {
              const finalContent = done.full_text || last.content;
              patchedMsgs[patchedMsgs.length - 1] = { ...last, content: finalContent };
            }
            if (kbPatchable) {
              const vault = getConfig().vaultPath ?? null;
              // Always invoke — backend falls back to <data_dir>/kb/ if vaultPath is null.
              const transcript = buildTranscript(patchedMsgs);
              invoke("summarize_conversation", {
                conversationId: convId,
                workspacePath: wsId ?? null,
                title: conv.title ?? null,
                vaultPath: vault,
                engine: conv.engine ?? null,
                transcript,
              }).catch((e) => console.error("[kb] invoke failed:", e));
            }
          }
        }
      });
      pendingUnlistens.push(u2);

      const u3 = await listen<ResponseError>("agent-error", (event) => {
        const err = event.payload;
        // Remember the failure for this turn: the send_message invoke still
        // resolves with the partial text below, and the success path must not
        // turn that into a "done" message (partial text shown as complete).
        turnErroredConvIds.add(err.conversation_id);
        flushStreamBatches(err.conversation_id);
        // 归位来源分类（settle-banner-fix，R1）：归位（看门狗/预算/划任务）切流
        // 后的晚到 agent-error 是归位的必然回声，不是真失败——不再弹「回答中途
        // 断了，请重试。」红横幅（QA R6b/R6c/A-10a 实测：它与消息框「内容已保留，
        // 点继续接着写」语义相反，横幅重试还会引导用户丢掉已生成内容）。判据与
        // 下面缺陷③的消息状态守卫同源：这一路生成的目标消息（无续写目标时即
        // 最后一条）已被终态收口（非在途）即为回声；在途仍是真失败，照常弹
        // 横幅（R3：不吞真错误）。
        const echoWsId = findWorkspaceForConversation(
          allConversationsRef.current, err.conversation_id, convIndexRef,
        );
        const echoConv = echoWsId
          ? allConversationsRef.current[echoWsId]?.find((c) => c.id === err.conversation_id)
          : undefined;
        // B2 续写目标先读出：回声判据按目标走（PO 口径）。
        const resumeTarget = continueTargetsRef.current.get(err.conversation_id);
        // 有续写目标（一键继续，含 B2-8 续写较早中断消息）→ 按目标那条消息的
        // 状态判：在途=真失败弹横幅，已收口=归位回声不弹；没有续写目标（普通
        // 发送/重试，目标必是最后一条）维持看末条（R1 原口径原样保留）。B2-8
        // 场景里末条早已收口，按末条判会把真失败误判成回声吞掉横幅。目标消息
        // 找不到（会话已重载等）→ undefined 按真失败弹（不吞错，与末条缺失同
        // 保守方向）。横幅与下面 B2 气泡回填同时给、不互斥（气泡分支不碰
        // setError）。
        const echoSubject = resumeTarget
          ? echoConv?.messages.find((m) => m.id === resumeTarget.messageId)
          : echoConv?.messages[echoConv.messages.length - 1];
        // Worded here rather than by the backend, so it is in the user's
        // language and says what they can do about it.
        if (!lateErrorIsSettleEcho(echoSubject?.role, echoSubject?.status)) {
          setError(describeModelFailure(err));
        }

        // B2 续写:失败落回它自己的气泡 —— 有正文保持「已中断」,没正文落
        // 错误块;失败原因一行存进 failureText,「继续」按钮原样挂回。
        if (resumeTarget) {
          setAllConversations((prev) =>
            patchConversation(prev, err.conversation_id, (conv) => {
              const msgs = [...conv.messages];
              const idx = msgs.findIndex((m) => m.id === resumeTarget.messageId);
              if (idx >= 0 && msgs[idx].role === "assistant" && terminalEventPatchable(msgs[idx].status)) {
                const tools = settleRunningTools(msgs[idx].tools);
                msgs[idx] = {
                  ...msgs[idx],
                  status: interruptedStatusFor(msgs[idx].content),
                  failureText: describeModelFailure(err).text,
                  ...(tools !== msgs[idx].tools ? { tools } : {}),
                };
              }
              return { ...conv, messages: msgs, updatedAt: Date.now() };
            }, convIndexRef),
          );
          continueTargetsRef.current.delete(err.conversation_id);
          setResumeMap((prev) => {
            const next = { ...prev };
            delete next[err.conversation_id];
            return next;
          });
          setGeneratingIds((prev) => {
            const next = new Set(prev);
            next.delete(err.conversation_id);
            return next;
          });
          generationTracker.finish(err.conversation_id);
          return;
        }

        setAllConversations((prev) =>
          patchConversation(prev, err.conversation_id, (conv) => {
            const msgs = [...conv.messages];
            const last = msgs[msgs.length - 1];
            // 缺陷③终态守卫：归位（interrupted）后的晚到 agent-error（如断流）
            // 不把「已中断+内容保留」冲成错误块；在途消息照常结算为失败。
            // B3（spec §5 第 1 行）：普通发送的失败按正文分流——有部分正文
            // 按「已中断」呈现（中断条+「继续」），没正文才落错误块；在跑的
            // 工具步骤一并冻结，失败原因写进 failureText（与 B2 续写失败路
            // 同口径）。
            if (last && last.role === "assistant" && terminalEventPatchable(last.status)) {
              const tools = settleRunningTools(last.tools);
              msgs[msgs.length - 1] = {
                ...last,
                status: interruptedStatusFor(last.content),
                failureText: describeModelFailure(err).text,
                ...(tools !== last.tools ? { tools } : {}),
              };
            }
            return { ...conv, messages: msgs };
          }, convIndexRef),
        );
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(err.conversation_id);
          return next;
        });
        // 故事 A：这路生成结束，归还保活
        generationTracker.finish(err.conversation_id);
      });
      pendingUnlistens.push(u3);

      const u4 = await listen<ResponseTool>("agent-tool", (event) => {
        const tool = event.payload;
        queueStreamUpdate(tool.conversation_id, (batch) => {
          batch.tools.push(tool);
        });
      });
      pendingUnlistens.push(u4);

      const u5 = await listen<ResponseThinking>("agent-thinking", (event) => {
        const { conversation_id, tokens } = event.payload;
        queueStreamUpdate(conversation_id, (batch) => {
          batch.thinkingTokens = tokens;
        });
      });
      pendingUnlistens.push(u5);

      const u6 = await listen<ResponseUsage>("agent-usage", (event) => {
        const u = event.payload;
        queueStreamUpdate(u.conversation_id, (batch) => {
          batch.usage = u;
        });
      });
      pendingUnlistens.push(u6);

      const u7 = await listen<ResponseThinkingText>("agent-thinking-text", (event) => {
        const { conversation_id, content } = event.payload;
        queueStreamUpdate(conversation_id, (batch) => {
          batch.thinkingText = batch.thinkingText
            ? `${batch.thinkingText}\n\n${content}`
            : content;
        });
      });
      pendingUnlistens.push(u7);

      // Key changes the backend made on its own (a silent swap during a turn).
      const u8 = await listenGatewayEvents();
      pendingUnlistens.push(u8);

      unlistenRefs.current = pendingUnlistens;
    }

    setup();
    return () => {
      // Unlisten any listeners that have already been registered (pendingUnlistens
      // accumulates them as each await resolves), plus any from a prior render cycle
      // still in unlistenRefs.current.
      const all = [...pendingUnlistens, ...unlistenRefs.current];
      for (const fn of all) fn();
      unlistenRefs.current = [];
      batches.clear();
      streamFlushScheduledRef.current = false;
      if (streamFlushWatchdogRef.current !== null) {
        clearTimeout(streamFlushWatchdogRef.current);
        streamFlushWatchdogRef.current = null;
      }
    };
  }, [queueStreamUpdate, flushStreamBatches]);

  // ---- 故事 A：native 服务 → 前端事件 ----
  //
  // __pixieOnGenerationStopped：dataSync 预算到点（API 35+ onTimeout）/ 看门狗连续后台
  // 超时 / 用户从最近任务划掉应用时，服务先发本事件再收摊。前端按决策口径归位：
  // 不伪装成 done —— 有正文 → "interrupted"（内容保留，B2 的「继续」入口挂在它上面），
  // 无正文 → "error"。文案层面不解释预算/时限等内部概念。
  // __pixieOnNotificationStop：通知上的「停止」按钮，与手动停止同口径（正常完成）。
  useEffect(() => {
    window.__pixieOnGenerationStopped = () => {
      // 先把未刷新的流式文本落进消息内容,再判定有无正文
      flushStreamBatches();
      const ids = Array.from(generatingIdsRef.current);
      if (ids.length === 0) return;
      // native 侧已无条件收摊(服务/唤醒锁/通知),前端只清账本
      generationTracker.finishAll();
      // B2:被 native 收摊的会话若正处续写,目标一并注销
      for (const id of ids) {
        if (continueTargetsRef.current.has(id)) {
          continueTargetsRef.current.delete(id);
        }
      }
      setResumeMap((prev) => {
        const next = { ...prev };
        let changed = false;
        for (const id of ids) {
          if (id in next) {
            delete next[id];
            changed = true;
          }
        }
        return changed ? next : prev;
      });
      startTransition(() => {
        setGeneratingIds(new Set());
        setAllConversations((prev) => {
          let changed = false;
          const next = { ...prev };
          for (const [wsId, list] of Object.entries(prev)) {
            let listChanged = false;
            const mapped = list.map((conv) => {
              if (!ids.includes(conv.id)) return conv;
              // B2 (v1.2 追加):不止最后一条 —— 会话里所有仍在途的消息一并
              // 归位。手动续写期间旧气泡被翻回 streaming,若此时 native 收摊
              // (预算到点/看门狗),旧气泡也必须落回「已中断」,不能永远挂
              // 在途状态。
              const msgs = [...conv.messages];
              for (let i = 0; i < msgs.length; i++) {
                const m = msgs[i];
                if (m.role !== "assistant") continue;
                if (m.status !== "streaming" && m.status !== "sending") continue;
                const tools = settleRunningTools(m.tools);
                msgs[i] = {
                  ...m,
                  status: interruptedStatusFor(m.content),
                  timestamp: Date.now(),
                  ...(tools !== m.tools ? { tools } : {}),
                };
                listChanged = true;
              }
              return listChanged ? { ...conv, messages: msgs, updatedAt: Date.now() } : conv;
            });
            if (listChanged) {
              next[wsId] = mapped;
              changed = true;
            }
          }
          return changed ? next : prev;
        });
      });
      // 落盘走既有 persist effect:generatingIds 清空后它立即持久化,不经 2s 防抖
    };

    window.__pixieOnNotificationStop = () => {
      // 与手动停止同口径：停最近发起的一路（通知展示的就是它）
      const ids = Array.from(generatingIdsRef.current);
      const target = ids[ids.length - 1];
      if (target) void stopGenerationRef.current(target);
    };

    return () => {
      delete window.__pixieOnGenerationStopped;
      delete window.__pixieOnNotificationStop;
    };
  }, [flushStreamBatches]);

  const resolveTargetWorkspace = useCallback((): string | null => {
    return activeWorkspaceId ?? sortedWorkspaces[0]?.id ?? null;
  }, [activeWorkspaceId, sortedWorkspaces]);

  const createConversation = useCallback((workspaceId?: string, engine?: AgentEngineId, model?: string) => {
    const wsId = workspaceId ?? resolveTargetWorkspace();
    if (!wsId) return "";
    const id = generateId();
    const conv: Conversation = {
      id, title: i18n.t("chat.newConversation"), messages: [],
      createdAt: Date.now(), updatedAt: Date.now(),
      engine: engine ?? defaultEngine,
      model,
    };
    // Sync index immediately so `activeConversation` resolves on the next render.
    convIndexRef.current.set(id, wsId);
    setAllConversations((prev) => ({
      ...prev,
      [wsId]: [conv, ...(prev[wsId] ?? [])],
    }));
    setActiveWorkspaceId(wsId);
    setActiveId(id);
    setError(null);
    return id;
  }, [resolveTargetWorkspace, defaultEngine]);

  const switchConversation = useCallback((id: string, workspaceId?: string) => {
    const wsId =
      workspaceId ?? findWorkspaceForConversation(allConversationsRef.current, id, convIndexRef);
    if (wsId) setActiveWorkspaceId(wsId);
    setActiveId(id);
    setError(null);
  }, []);

  const renameConversation = useCallback((id: string, newTitle: string) => {
    const wsId = findWorkspaceForConversation(allConversationsRef.current, id, convIndexRef);
    if (!wsId) return;
    setAllConversations((prev) => ({
      ...prev,
      [wsId]: (prev[wsId] ?? []).map((c) =>
        c.id === id ? { ...c, title: newTitle } : c
      ),
    }));
    // Title is persisted via the debounced history save (setHistory in the persist effect).
  }, []);

  const setConversationModel = useCallback((id: string, model: string | undefined) => {
    const wsId = findWorkspaceForConversation(allConversationsRef.current, id, convIndexRef);
    if (!wsId) return;

    // Update frontend state.
    setAllConversations((prev) => ({
      ...prev,
      [wsId]: (prev[wsId] ?? []).map((c) =>
        c.id === id ? { ...c, model } : c
      ),
    }));

    // Notify the backend so it can update the model override and kill any
    // existing persistent session (the next send_message will respawn with
    // the new model).
    const conv = allConversationsRef.current[wsId]?.find((c) => c.id === id);
    const engine = conv?.engine;
    invoke("update_conversation_model", {
      conversationId: id,
      model: model ?? null,
      engine: engine ?? null,
    }).catch((e) => {
      console.error("[setConversationModel] backend call failed:", e);
    });
  }, []);

  const deleteConversation = useCallback((id: string, workspaceId?: string) => {
    const wsId =
      workspaceId ?? findWorkspaceForConversation(allConversationsRef.current, id, convIndexRef);
    if (!wsId) return;
    convIndexRef.current.delete(id);
    setAllConversations((prev) => ({
      ...prev,
      [wsId]: (prev[wsId] ?? []).filter((c) => c.id !== id),
    }));
    // Removal is persisted via the debounced history save (setHistory in the persist effect).
    if (activeId === id) {
      setActiveId(null);
      setError(null);
    }
  }, [activeId]);

  /** Undo a delete: put the conversation back where it was. Pass
   *  `makeActive` to also select it (what the toast's Undo button does). */
  const restoreConversation = useCallback(
    (entry: ConversationEntry, makeActive = false) => {
      const { conversation, workspaceId } = entry;
      convIndexRef.current.set(conversation.id, workspaceId);
      setAllConversations((prev) => {
        const list = prev[workspaceId] ?? [];
        if (list.some((c) => c.id === conversation.id)) return prev;
        return { ...prev, [workspaceId]: [conversation, ...list] };
      });
      if (makeActive) {
        setActiveWorkspaceId(workspaceId);
        setActiveId(conversation.id);
      }
    },
    [],
  );

  /** Delete one message from a conversation (chat message long-press menu). */
  const deleteMessage = useCallback((convId: string, messageId: string) => {
    // 删的正是续写目标:注销,别让终态结算再找它。
    const target = continueTargetsRef.current.get(convId);
    if (target?.messageId === messageId) {
      setResumeTarget(convId, null);
    }
    setAllConversations((prev) =>
      patchConversation(prev, convId, (conv) => ({
        ...conv,
        messages: conv.messages.filter((m) => m.id !== messageId),
        updatedAt: Date.now(),
      }), convIndexRef),
    );
  }, [setResumeTarget]);

  /** Retry from a user message: drop that message and everything after it,
   *  then send its content again as a fresh turn. */
  const sendMessage = useCallback(
    async (
      content: string,
      convIdOverride?: string,
      images?: string[],
      historyOverride?: ReportedMessage[],
    ) => {
      if (!content.trim() && !(images && images.length > 0)) return;

      let convId = convIdOverride ?? activeId;
      let wsId = convId
        ? findWorkspaceForConversation(allConversationsRef.current, convId, convIndexRef)
        : null;

      if (!convId) {
        wsId = resolveTargetWorkspace();
        if (!wsId) return;
        convId = generateId();
        const conv: Conversation = {
          id: convId, title: generateTitle(content), messages: [],
          createdAt: Date.now(), updatedAt: Date.now(),
          engine: defaultEngine,
        };
        // Sync index immediately so `activeConversation` resolves on the next render.
        convIndexRef.current.set(convId, wsId);
        setAllConversations((prev) => ({
          ...prev,
          [wsId!]: [conv, ...(prev[wsId!] ?? [])],
        }));
        setActiveWorkspaceId(wsId);
        setActiveId(convId);
        activeIdRef.current = convId;
      }

      if (!wsId) {
        wsId = findWorkspaceForConversation(allConversationsRef.current, convId, convIndexRef);
      }
      if (!wsId) return;

      // 故事 S「重启后上下文续上」: the history report is built from the
      // snapshot BEFORE this turn's own messages are appended — the request's
      // history must end where the new question begins. `historyOverride`
      // (retry 重新回答) wins: the caller truncates the UI list and the ref
      // snapshot may still hold the round it dropped. Built ahead of any
      // state update so React effects cannot sneak the new round in.
      const historyReport =
        historyOverride ??
        buildHistoryPayload(
          allConversationsRef.current[wsId]?.find((c) => c.id === convId)?.messages,
        );

      const sendAt = Date.now();
      const userMsg: Message = {
        id: generateId(), role: "user", content,
        timestamp: sendAt, status: "done",
        images: images && images.length > 0 ? images : undefined,
      };
      const assistantMsg: Message = {
        id: generateId(), role: "assistant", content: "",
        timestamp: sendAt, status: "streaming",
      };

      // First round names the conversation (same rule as before, decided up
      // front so the immediate disk snapshot below can share it).
      const prevConv = allConversationsRef.current[wsId]?.find((c) => c.id === convId);
      const newTitle = !prevConv || prevConv.messages.length === 0 ? generateTitle(content) : null;

      setAllConversations((prev) =>
        withSentTurn(prev, wsId!, convId!, userMsg, assistantMsg, newTitle),
      );

      // 故事 H 第一步「发送即落盘」: the round placeholder (question + empty
      // streaming reply) hits disk NOW, before the reply produces anything.
      // The debounced save only sees committed React state and — while the
      // reply streams — keeps postponing its trailing timer, so without this
      // write a process killed right after sending loses the whole round,
      // question included. Written straight from a local snapshot; React state
      // has not committed yet (the storage module coalesces the invoke).
      setHistory(
        historySnapshot(
          withSentTurn(allConversationsRef.current, wsId!, convId!, userMsg, assistantMsg, newTitle),
        ),
      );

      setGeneratingIds((prev) => new Set(prev).add(convId!));
      // Fresh turn: drop any error marker left over from an earlier turn in
      // this conversation, so it cannot suppress this turn's completion.
      turnErroredConvIds.delete(convId!);
      setError(null);

      // 故事 A：生成期间后台保活 —— Android 上开启前台服务/唤醒锁跟踪；
      // 首次生成顺带请求一次通知权限（系统弹窗，被拒后不再自动弹）。
      generationTracker.begin(convId!, generationNotificationPayload());
      requestNotificationPermissionOnce();

      const currentConv = allConversationsRef.current[wsId]?.find((c) => c.id === convId);
      const engine = currentConv?.engine ?? defaultEngine;
      const convModel = currentConv?.model || undefined;

      /** A send that did not work out: the banner says why and what to do about
       *  it, and the pending reply is marked as failed. */
      const failTurn = (failure: ModelFailure) => {
        setError(failure);
        generationTracker.finish(convId!);
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(convId!);
          return next;
        });
        setAllConversations((prev) =>
          patchConversation(prev, convId!, (conv) => {
            const msgs = [...conv.messages];
            const last = msgs[msgs.length - 1];
            // 缺陷③终态守卫：归位（interrupted）后 invoke 才失败的情况不再把
            // 消息翻成错误块；在途消息（发起失败的 sending）照常结算。
            // B3（spec §5 第 1/2 行）：按正文分流——有部分正文按「已中断」
            // 呈现，没正文落错误块且块内写明具体原因（此前只上顶部横幅）；
            // 在跑的工具步骤一并冻结（与 agent-error 路同口径）。
            if (last && last.role === "assistant" && terminalEventPatchable(last.status)) {
              const tools = settleRunningTools(last.tools);
              msgs[msgs.length - 1] = {
                ...last,
                status: interruptedStatusFor(last.content),
                failureText: failure.text,
                ...(tools !== last.tools ? { tools } : {}),
              };
            }
            return { ...conv, messages: msgs };
          }, convIndexRef),
        );
      };

      // Zero-config model: the key is normally claimed at startup. This covers
      // a first launch that was offline — a failed claim is not repeated within
      // its cool-down, so it stays cheap.
      if (engine === "builtin") {
        const gateway = await ensureGatewayModel();
        if (gateway?.activeSource === "none") {
          failTurn(modelNotConfigured());
          return;
        }
      }

      // Ensure backend cwd matches the conversation's workspace before the agent runs.
      await invoke("set_active_workspace", { path: wsId }).catch(() => {});

      try {
        const result: string | null = await invoke("send_message", {
          message: content,
          conversationId: convId,
          engine,
          model: convModel,
          ...(images && images.length > 0 ? { images } : {}),
          ...(historyReport ? { history: historyReport } : {}),
        });
        // The backend now returns the full response text directly (no
        // longer fire-and-forget via tokio::spawn). Use the result to set
        // the assistant message content — this ensures Android works even
        // when the Tauri emit push channel is unavailable in dev mode.
        if (result) {
          // An agent-error during this turn already settled the message as
          // failed; the backend still resolves error turns with the partial
          // text, so don't overwrite that failure marker with "done".
          if (!turnErroredConvIds.delete(convId!)) {
            setAllConversations((prev) =>
              patchConversation(prev, convId!, (conv) => {
                const msgs = [...conv.messages];
                const last = msgs[msgs.length - 1];
                // 缺陷③终态守卫：归位（interrupted）后晚到的 invoke 返回
                // （zombie turn 正常跑完）不得把消息冲成 done——这与 agent-done
                // 路径同口径，双通道都要守。
                if (last && last.role === "assistant" && terminalEventPatchable(last.status)) {
                  // Use the direct result; fall back to streaming-accumulated
                  // content if result is empty (edge case).
                  const finalContent = result || last.content;
                  msgs[msgs.length - 1] = { ...last, content: finalContent, status: "done", timestamp: Date.now() };
                } else if (
                  last &&
                  last.role === "assistant" &&
                  terminalContentBackfillable(last.status, last.content) &&
                  result.trim().length > 0
                ) {
                  // 停止竞态兜底（方向B）：与 agent-done 同口径——手动停止翻成
                  // done 后，invoke 返回的部分全文只回填内容，状态保持 done。
                  msgs[msgs.length - 1] = { ...last, content: result };
                }
                return { ...conv, messages: msgs, updatedAt: Date.now() };
              }, convIndexRef),
            );
          }
        } else {
          turnErroredConvIds.delete(convId!);
        }
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(convId!);
          return next;
        });
        // 故事 A：turn 已返回（无论是否走 agent-done 事件），归还保活（幂等）
        generationTracker.finish(convId!);
      } catch (e) {
        turnErroredConvIds.delete(convId!);
        failTurn(describeModelFailure({ error: typeof e === "string" ? e : String(e) }));
      }
    },
    [activeId, resolveTargetWorkspace, defaultEngine],
  );

  const retryUserMessage = useCallback(
    async (convId: string, userMessageId: string) => {
      // 一会话同时只允许一路生成（与 continueMessage 同口径）：后端按会话表
      // 锁把同会话回合串行排队，生成中重试会让新回合无限期排队（前端看不
      // 见、收不了口）；入口虽在生成中隐藏，这里兜底挡住竞态窗口。
      if (generatingIdsRef.current.has(convId)) return;
      const wsId = findWorkspaceForConversation(allConversationsRef.current, convId, convIndexRef);
      const conv = wsId ? allConversationsRef.current[wsId]?.find((c) => c.id === convId) : undefined;
      if (!wsId || !conv) return;
      const idx = conv.messages.findIndex((m) => m.id === userMessageId);
      if (idx < 0 || conv.messages[idx].role !== "user") return;
      const content = conv.messages[idx].content
        // Strip the KB context wrapper so it is re-resolved fresh on resend.
        .replace(/^<details\b[\s\S]*?<\/details>\n*/, "")
        .trim();
      if (!content) return;
      const kept = conv.messages.slice(0, idx);
      // 被截断的范围覆盖续写目标(它在 user 之后):旧目标一律注销。
      if (continueTargetsRef.current.has(convId)) {
        setResumeTarget(convId, null);
      }
      setAllConversations((prev) =>
        patchConversation(prev, convId, (c) => ({
          ...c,
          messages: kept,
          updatedAt: Date.now(),
        }), convIndexRef),
      );
      // 故事 S: the history report is everything before the retried round
      // (= the UI list after truncation). Passed explicitly — the ref
      // snapshot may still hold the round being dropped.
      await sendMessage(content, convId, undefined, buildHistoryPayload(kept));
    },
    [sendMessage, setResumeTarget],
  );

  /** B2 一键继续:把「已中断」或「失败且无正文」的回复原地续写。目标气泡
   *  自己进入「续写中」,之后的流式事件与终态结算都落到它身上(见
   *  continueTargetsRef 在各路终态的定向分支),前后的其他消息一概不动。
   *  有正文的失败块不在 B2 范围(失败态统一是 B3)。 */
  const continueMessage = useCallback(
    async (convId: string, messageId: string) => {
      // 一会话同时只允许一路生成;已在续写不重复发起。
      if (generatingIdsRef.current.has(convId)) return;
      if (continueTargetsRef.current.has(convId)) return;

      const wsId = findWorkspaceForConversation(allConversationsRef.current, convId, convIndexRef);
      const conv = wsId ? allConversationsRef.current[wsId]?.find((c) => c.id === convId) : undefined;
      if (!conv) return;
      const idx = conv.messages.findIndex((m) => m.id === messageId);
      if (idx < 0) return;
      const targetMsg = conv.messages[idx];
      if (targetMsg.role !== "assistant") return;
      const continuable =
        targetMsg.status === "interrupted" ||
        (targetMsg.status === "error" && !targetMsg.content.trim());
      if (!continuable) return;

      // 续写语境的用户提问:目标之前最近的一条 user 消息(剥 KB wrapper,
      // 与重试同口径)。
      let prompt = "";
      let promptIdx = -1;
      for (let i = idx - 1; i >= 0; i--) {
        const m = conv.messages[i];
        if (m.role === "user") {
          prompt = m.content.replace(/^<details\b[\s\S]*?<\/details>\n*/, "").trim();
          promptIdx = i;
          break;
        }
      }
      if (!prompt) return;

      // 故事 S: the history report is everything before this round's question
      // — the round itself (question, partial reply, finished tool steps) is
      // reconstructed by the backend's continue seed from the fields below,
      // exactly as it would have been in a live session.
      const historyReport = buildHistoryPayload(conv.messages.slice(0, promptIdx));

      // 种子前缀 = 已流出的正文。运行任务卡的占位文案不是正文:以空串续写,
      // 模型从头回答这一问(否则占位文案会被当成已写出的回答)。
      const prefix = targetMsg.content.trim() === i18n.t("process.running") ? "" : targetMsg.content;

      // 已完成的工具步骤连同答案一起入上下文(后端不重跑也不重发请求);
      // 悬空/在途步骤不上报,是否重新发起由模型在续写时自行决定。
      // (映射与故事 S 的历史上报同形,提取公用 toolsForBackend。)
      const tools = toolsForBackend(targetMsg.tools);

      setResumeTarget(convId, { messageId, prefix });
      turnErroredConvIds.delete(convId);
      setError(null);
      setGeneratingIds((prev) => new Set(prev).add(convId));
      setAllConversations((prev) =>
        patchConversation(prev, convId, (c) => {
          const msgs = [...c.messages];
          const at = msgs.findIndex((m) => m.id === messageId);
          if (at >= 0) msgs[at] = { ...msgs[at], status: "streaming" };
          return { ...c, messages: msgs, updatedAt: Date.now() };
        }, convIndexRef),
      );
      // B4:复用故事 A 的后台保活 start/stop。通知权限首轮已请求过,这里
      // 不再触发(设计口径:续写不弹系统窗)。
      generationTracker.begin(convId, generationNotificationPayload());

      /** 续写失败:落回它自己的气泡 —— 有正文保持「已中断」,没正文落错误块。 */
      const failContinue = (failure: ModelFailure) => {
        setError(failure);
        generationTracker.finish(convId);
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(convId);
          return next;
        });
        setResumeTarget(convId, null);
        setAllConversations((prev) =>
          patchConversation(prev, convId, (c) => {
            const msgs = [...c.messages];
            const at = msgs.findIndex((m) => m.id === messageId);
            if (at >= 0 && msgs[at].role === "assistant" && terminalEventPatchable(msgs[at].status)) {
              const settled = settleRunningTools(msgs[at].tools);
              msgs[at] = {
                ...msgs[at],
                status: interruptedStatusFor(msgs[at].content),
                failureText: failure.text,
                ...(settled !== msgs[at].tools ? { tools: settled } : {}),
              };
            }
            return { ...c, messages: msgs, updatedAt: Date.now() };
          }, convIndexRef),
        );
      };

      if ((conv.engine ?? defaultEngine) === "builtin") {
        const gateway = await ensureGatewayModel();
        if (gateway?.activeSource === "none") {
          failContinue(modelNotConfigured());
          return;
        }
      }

      await invoke("set_active_workspace", { path: wsId }).catch(() => {});

      // 目标问题是会话第一条时,它前面没有可上报的历史——仍显式带上空数组:
      // 「继续」永远上报自己的视图(为空也是视图),后端据此把续写基线对齐到空,
      // 记录里残存的更早轮次不会跟着进请求(故事 X/D1 补口)。
      const historyParam = historyReport ?? (promptIdx === 0 ? [] : undefined);

      try {
        const result: string | null = await invoke("continue_message", {
          conversationId: convId,
          prompt,
          prefix,
          tools,
          ...(historyParam ? { history: historyParam } : {}),
          model: conv.model || null,
        });
        // agent-done 事件已定向结算过时(target 已注销),这里不再覆写;
        // 反之 invoke 返回是权威(Android 事件通道不可靠时的兜底)。
        if (!turnErroredConvIds.delete(convId)) {
          setResumeTarget(convId, null);
          setAllConversations((prev) =>
            patchConversation(prev, convId, (c) => {
              const msgs = [...c.messages];
              const at = msgs.findIndex((m) => m.id === messageId);
              if (at >= 0 && msgs[at].role === "assistant" && terminalEventPatchable(msgs[at].status)) {
                const continued = result ? prefix + result : msgs[at].content;
                msgs[at] = { ...msgs[at], content: continued, status: "done", timestamp: Date.now() };
              }
              return { ...c, messages: msgs, updatedAt: Date.now() };
            }, convIndexRef),
          );
        }
        setGeneratingIds((prev) => {
          const next = new Set(prev);
          next.delete(convId);
          return next;
        });
        generationTracker.finish(convId);
      } catch (e) {
        const hadAgentError = turnErroredConvIds.delete(convId);
        // agent-error 事件已把气泡落回终态并配好分类文案:这里只清账。
        if (!hadAgentError) {
          failContinue(describeModelFailure({ error: typeof e === "string" ? e : String(e) }));
        } else {
          generationTracker.finish(convId);
          setGeneratingIds((prev) => {
            const next = new Set(prev);
            next.delete(convId);
            return next;
          });
          setResumeTarget(convId, null);
        }
      }
    },
    [defaultEngine, setResumeTarget],
  );

  const stopGeneration = useCallback(async (convId?: string) => {
    const targetId = convId ?? activeId;
    if (!targetId) return;
    // 先把还没刷进消息的流式增量落进正文，再翻终态——flush 链可能因丢帧卡住
    // （P0 排查 2026-12-28），而 applyStreamBatch 只往 streaming 消息里追加，
    // 不先刷的话缓冲会在这条 done 翻转后整体丢失（5b80aba S1「一个空格」）。
    flushStreamBatches(targetId);
    // 缺陷①（B3 验收 2026-12-29 实测）：本地结算先行。停止必须是 UI 的本地
    // 逃生口——后端 ack 永不到来（IPC 往返死亡/命令挂死）时，先 await 再结算
    // 会让光标永远转下去、停止键看起来完全失灵。本地账本清完后再向后端发
    // cancel；ack 迟到或丢失不影响恢复（保活归还幂等）。
    setGeneratingIds((prev) => {
      const next = new Set(prev);
      next.delete(targetId);
      return next;
    });
    // 故事 A：手动停止 = 正常完成口径，但保活必须一并归还（服务+唤醒锁随之停止）
    generationTracker.finish(targetId);

    // B2 续写:停止结算落到被打断的原气泡上(它才是这次生成的消息)。
    const resumeTarget = continueTargetsRef.current.get(targetId);
    if (resumeTarget) {
      continueTargetsRef.current.delete(targetId);
      setResumeMap((prev) => {
        const next = { ...prev };
        delete next[targetId];
        return next;
      });
      setAllConversations((prev) =>
        patchConversation(prev, targetId, (conv) => {
          const msgs = [...conv.messages];
          const idx = msgs.findIndex((m) => m.id === resumeTarget.messageId);
          if (idx >= 0 && msgs[idx].role === "assistant" && msgs[idx].status === "streaming") {
            const tools = settleRunningTools(msgs[idx].tools);
            msgs[idx] = {
              ...msgs[idx],
              status: "done",
              timestamp: Date.now(),
              ...(tools !== msgs[idx].tools ? { tools } : {}),
            };
          }
          return { ...conv, messages: msgs, updatedAt: Date.now() };
        }, convIndexRef),
      );
    } else {
      setAllConversations((prev) =>
        patchConversation(prev, targetId, (conv) => {
          const msgs = [...conv.messages];
          const last = msgs[msgs.length - 1];
          if (last && last.role === "assistant" && last.status === "streaming") {
            msgs[msgs.length - 1] = { ...last, status: "done", timestamp: Date.now() };
          }
          return { ...conv, messages: msgs };
        }, convIndexRef),
      );
    }
    try {
      await invoke("stop_generation", { conversationId: targetId });
    } catch { /* ignore */ }
  }, [activeId, flushStreamBatches]);

  useEffect(() => {
    stopGenerationRef.current = stopGeneration;
  }, [stopGeneration]);

  const clearError = useCallback(() => { setError(null); }, []);

  const addScheduledRun = useCallback((run: TaskRunRecord) => {
    const startedMs = Date.parse(run.started_at) || Date.now();
    const finishedMs = Date.parse(run.finished_at) || startedMs;
    const conv: Conversation = {
      id: run.id,
      title: run.task_name || generateTitle(run.prompt),
      createdAt: startedMs,
      updatedAt: finishedMs,
      engine: "builtin",
      messages: [
        { id: generateId(), role: "user", content: run.prompt, timestamp: startedMs },
        {
          id: generateId(),
          role: "assistant",
          content:
            run.result ||
            (run.status === "error" ? "(task failed)" : "(no output)"),
          timestamp: finishedMs,
          status: run.status === "error" ? "error" : "done",
        },
      ],
    };
    const wsId = run.workspace;
    // 故事 T：替换判定提纯到 lib/scheduledRunMerge——同 id 会话按形状认
    // 占位卡（≤2 条、assistant 停在 streaming/interrupted，不看标题），
    // 认出就升级成投影结果且标题保留现有会话的（运行中改名不丢名，PO
    // 裁定 2026-12-30）；续聊过的一律原样保留（不替换、不置顶、不改
    // 标题）。启动重浮每次都会对每条历史 run 走到这里（投影 effect 首轮
    // 在空数组上 prime seenRunIds），保留路径是 T2 的主体。
    const snapshot = mergeScheduledRun(allConversationsRef.current[wsId] ?? [], conv);
    if (!snapshot.merged) {
      // 保留路径：一个 state 写都不发（含生成游标——此刻该会话若真有在途
      // 生成，游标属于用户的发送，不能被投影清掉）。updater 里的重算是
      // 防双读滞后的保险：ref 只会滞后成更旧的占位卡形态，偏差方向只可能
      // 是「今天也会清游标」的那边，无回归。
      return;
    }
    setAllConversations((prev) => {
      const merged = mergeScheduledRun(prev[wsId] ?? [], conv);
      if (!merged.merged) return prev;
      return { ...prev, [wsId]: merged.list };
    });
    setGeneratingIds((prev) => {
      const next = new Set(prev);
      next.delete(conv.id);
      return next;
    });
  }, []);

  const addRunningTask = useCallback(
    (opts: { id: string; taskName: string; prompt: string; workspace: string }) => {
      const now = Date.now();
      const conv: Conversation = {
        id: opts.id,
        title: opts.taskName || generateTitle(opts.prompt),
        createdAt: now,
        updatedAt: now,
        engine: "builtin",
        messages: [
          { id: generateId(), role: "user", content: opts.prompt, timestamp: now, status: "done" },
          { id: generateId(), role: "assistant", content: i18n.t("process.running"), timestamp: now, status: "streaming" },
        ],
      };
      setAllConversations((prev) => {
        const list = prev[opts.workspace] ?? [];
        const without = list.filter((c) => c.id !== conv.id);
        return { ...prev, [opts.workspace]: [conv, ...without] };
      });
      setGeneratingIds((prev) => new Set(prev).add(conv.id));
      setActiveWorkspaceId(opts.workspace);
      setActiveId(conv.id);
      setError(null);
    },
    [],
  );

  const refreshEngineStatuses = useCallback(async () => {
    try {
      const fresh = await invoke<EngineStatus[]>("check_engines_available");
      // Preserve the probed auth_state across a cheap binary re-check, so
      // clicking "Refresh" doesn't wipe the login status back to "unknown".
      // Only reset to unknown when availability actually changed.
      setEngineStatuses((prev) => (prev ? mergeEngineStatuses(prev, fresh) : fresh));
    } catch {
      setEngineStatuses(null);
    }
  }, []);

  /** The user clicked "retry" on the "no model yet" banner: claim the key now,
   *  outside the cool-down. A key that arrives clears the banner; otherwise the
   *  banner says why, with the gateway's own wording. */
  const claimGatewayKey = useCallback(async () => {
    const status = await ensureGatewayModel({ force: true });
    if (!status) return;
    setError(status.activeSource === "none" ? modelNotConfigured() : null);
  }, []);

  /** Run a readiness ping probe for one engine and merge the result into the
   *  statuses. A `ready` outcome is persisted into `knownReadyEngines` so the
   *  user skips the probe next launch; a non-ready outcome clears it. */
  const probeEngineStatus = useCallback(async (engineId: AgentEngineId) => {
    try {
      // Race the backend probe against a frontend deadline. The backend has its
      // own 60s timeout, but if the invoke is dropped (e.g. dev HMR remount)
      // the await would never resolve and the spinner would spin forever.
      const status = await Promise.race([
        invoke<EngineStatus>("probe_engine", { engine: engineId }),
        new Promise<EngineStatus>((_, reject) =>
          setTimeout(() => reject(new Error("probe deadline")), 70_000),
        ),
      ]);
      setEngineStatuses((prev) =>
        (prev ?? []).map((s) => (s.id === engineId ? status : s)),
      );
      setKnownReadyEngines((prev) => {
        const has = prev.includes(engineId);
        if (status.auth_state === "ready") {
          if (has) return prev;
          const next = [...prev, engineId];
          updateConfig({ knownReadyEngines: next });
          return next;
        }
        if (has) {
          const next = prev.filter((e) => e !== engineId);
          updateConfig({ knownReadyEngines: next });
          return next;
        }
        return prev;
      });
    } catch (e) {
      console.error("[probe_engine] failed", engineId, e);
      // Probe didn't resolve (dropped / deadline) — clear the spinner so the
      // user can retry, instead of spinning forever.
      setEngineStatuses((prev) =>
        (prev ?? []).map((s) =>
          s.id === engineId
            ? { ...s, auth_state: "no_response", probe_error: "检测未返回，请点重新检测重试" }
            : s,
        ),
      );
    }
  }, []);

  const anyEngineAvailable = (engineStatuses ?? []).some((s) => s.available);

  /** At least one engine is logged in and working (or was last session — see
   *  knownReadyEngines). The app gate uses this instead of mere availability so
   *  an installed-but-not-logged-in user is kept on the setup screen. */
  const anyEngineReady = (engineStatuses ?? []).some(
    (s) => s.available && (s.auth_state === "ready" || knownReadyEngines.includes(s.id)),
  );

  /** Engine ids that are usable right now (installed + ready). Engine/model
   *  selectors filter to this so a not-ready engine can't be picked. */
  const readyEngineIds = useMemo(
    () =>
      (engineStatuses ?? [])
        .filter((s) => s.available && (s.auth_state === "ready" || knownReadyEngines.includes(s.id)))
        .map((s) => s.id as AgentEngineId),
    [engineStatuses, knownReadyEngines],
  );

  return {
    unifiedConversations,
    activeConversation,
    activeId,
    isGenerating,
    generatingIds,
    engineStatuses,
    anyEngineAvailable,
    defaultEngine,
    setDefaultEngine,
    defaultWorkspacePath,
    workspaces: sortedWorkspaces,
    activeWorkspace,
    activeWorkspaceId,
    /** The error banner: its message and what the user can do about it. */
    error,
    /** Claims the gateway key outside the cool-down (banner / setup "retry"). */
    claimGatewayKey,
    createConversation,
    switchConversation,
    renameConversation,
    setConversationModel,
    deleteConversation,
    restoreConversation,
    deleteMessage,
    retryUserMessage,
    /** B2 一键继续:续写指定的中断/失败气泡(渲染层用它挂「继续」按钮)。 */
    continueMessage,
    /** convId → 正在续写的目标(messageId + 种子前缀),供气泡显示「续写中」。 */
    resumeMap,
    sendMessage,
    stopGeneration,
    refreshEngineStatuses,
    probeEngineStatus,
    anyEngineReady,
    readyEngineIds,
    clearError,
    addScheduledRun,
    addRunningTask,
  };
}
