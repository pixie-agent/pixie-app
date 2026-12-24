import { useState, useEffect, useCallback, useRef, lazy, Suspense, useSyncExternalStore } from "react";
import { invoke } from "@tauri-apps/api/core";
import { open } from "@tauri-apps/plugin-shell";
import { useTranslation } from "react-i18next";
import { useIsMobile } from "./hooks/useIsMobile";
import Sidebar from "./components/Sidebar";
import InputBar from "./components/InputBar";
import { useChat } from "./hooks/useChat";
import EngineBadge from "./components/EngineBadge";
import { gatewayClaiming, gatewayStatus, subscribeGateway } from "./lib/gateway";

// Lazy-load heavy panels that aren't needed on initial render or during
// workspace/conversation switches.  React renders the fallback (loading
// indicator) immediately, giving the user a responsive feel while the chunk
// loads or the component re-mounts after a workspace switch.
const ChatView = lazy(() => import("./components/ChatView"));
const Settings = lazy(() => import("./components/Settings"));
const ScheduledTasksPanel = lazy(() => import("./components/ScheduledTasksPanel"));
const FileExplorer = lazy(() => import("./components/RightPanel"));
const SearchPalette = lazy(() => import("./components/SearchPalette"));
import { useScheduledTasks } from "./hooks/useScheduledTasks";
import type {
  AgentEngineId,
  AuthState,
  EngineModelConfigs,
  KbSearchResult,
  PreviewRequest,
  PreviewTarget,
  TaskRunRecord,
  EngineStatus,
} from "./types";
import { AGENT_ENGINES } from "./types";
import { bootstrap, getConfig, getHistory, updateConfig } from "./lib/storage";

// Brand mark — same art as the app/README icon.
const iconUrl = new URL("./assets/icon.svg", import.meta.url).href;

/** Lightweight loading indicator shown while lazy-loaded panels mount. */
function LoadingPanel() {
  return (
    <div className="flex items-center justify-center flex-1 h-full">
      <div className="w-5 h-5 border-2 border-[var(--accent)] border-t-transparent rounded-full animate-spin" />
    </div>
  );
}

function SplashScreen() {
  return (
    <div className="flex flex-col items-center justify-center h-screen bg-[var(--bg-primary)]">
      <img
        src={iconUrl}
        alt="Pixie"
        className="w-16 h-16 rounded-2xl mb-6"
      />
      <div className="flex items-center gap-3">
        <h1 className="text-xl font-semibold text-[var(--text-primary)]">Pixie</h1>
        <span className="px-2 py-1 text-xs font-semibold bg-yellow-500/20 text-yellow-500 border border-yellow-500/30 rounded">
          BETA
        </span>
      </div>
      <div className="flex items-center gap-2">
        <div className="w-4 h-4 border-2 border-[var(--accent)] border-t-transparent rounded-full animate-spin" />
        <span className="text-sm text-[var(--text-secondary)]">Initializing...</span>
      </div>
    </div>
  );
}

/// Builtin engine setup information shown on the setup screen.
const ENGINE_SETUP_INFO: Record<
  AgentEngineId,
  /** `loginHint` is an i18n key, shown while the engine is not ready. */
  { loginHint: string; docs: string }
> = {
  builtin: {
    // The model key is claimed automatically; a model of the user's own is optional.
    loginHint: "setup.loginHint",
    docs: "https://docs.anthropic.com/en/api",
  },
};

function EngineCard({
  engineId,
  label,
  status,
  onProbe,
  onClaimKey,
}: {
  engineId: AgentEngineId;
  label: string;
  status: EngineStatus | undefined;
  onProbe: (id: AgentEngineId) => void;
  /** Claim the model gateway key now, outside the cool-down. */
  onClaimKey: () => void;
}) {
  const { t } = useTranslation();
  const isBuiltin = engineId === "builtin";
  const info = ENGINE_SETUP_INFO[engineId];
  // The builtin engine has no login of its own: its "account" is the gateway
  // key, which the app claims for this device by itself.
  const claiming = useSyncExternalStore(subscribeGateway, gatewayClaiming);
  const gateway = useSyncExternalStore(subscribeGateway, gatewayStatus, gatewayStatus);
  const installed = isBuiltin || !!status?.available;
  const authState: AuthState = status?.auth_state ?? "unknown";
  const ready = installed && authState === "ready";
  const notReady = installed && !ready;
  const probing = installed && authState === "unknown" && (!isBuiltin || !!status?.available);

  const badge = !installed
    ? {
        text: t("setup.notInstalled"),
        className: "text-[var(--text-secondary)] bg-[var(--bg-tertiary)]",
      }
    : ready
      ? { text: t("setup.ready"), className: "text-emerald-400 bg-emerald-500/10" }
      : {
          text: claiming
            ? t("setup.configuring")
            : probing
              ? t("setup.checking")
              : t("setup.notReady"),
          className: "text-amber-400 bg-amber-500/10",
        };

  return (
    <div className="border border-[var(--border-color)] rounded-xl p-4 bg-[var(--bg-primary)]">
      <div className="flex items-center justify-between mb-3">
        <div className="flex items-center gap-2 min-w-0">
          <span className="text-sm font-semibold text-[var(--text-primary)] truncate">{label}</span>
          {!isBuiltin && installed && status?.version && (
            <span className="text-[10px] text-[var(--text-secondary)] shrink-0">v{status.version}</span>
          )}
        </div>
        <span
          className={`text-xs font-medium px-2 py-0.5 rounded-full shrink-0 ${badge.className}`}
        >
          {badge.text}
        </span>
      </div>

      {/* Zero-config model: the key is being claimed for this device right now. */}
      {isBuiltin && claiming && (
        <div className="space-y-2">
          <div className="flex items-center gap-2 text-xs text-[var(--text-secondary)]">
            <div className="w-3.5 h-3.5 border-2 border-[var(--accent)] border-t-transparent rounded-full animate-spin" />
            {t("setup.claiming")}
          </div>
          <p className="text-[11px] text-[var(--text-secondary)]">{t("setup.claimingHint")}</p>
        </div>
      )}

      {isBuiltin && notReady && !probing && !claiming && (
        <div className="space-y-2">
          {gateway?.activeSource === "custom" ? (
            // The user's own model is in use but has no key: claiming one would not help.
            <p className="text-xs text-amber-400">{t("modelError.customMissingKey")}</p>
          ) : gateway?.error ? (
            <p className="text-xs text-amber-400" role="status">
              {t("setup.claimFailed", { reason: gateway.error })}
            </p>
          ) : (
            <p className="text-xs text-amber-400">{t("setup.noKey")}</p>
          )}
          <p className="text-[11px] text-[var(--text-secondary)]">{t(info.loginHint)}</p>
          <div className="flex flex-wrap gap-2">
            {gateway?.activeSource !== "custom" && (
              <button
                onClick={onClaimKey}
                className="px-3 py-1.5 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-xs font-medium transition-colors"
              >
                {gateway?.error ? t("setup.retry") : t("setup.getKey")}
              </button>
            )}
            <button
              onClick={() => onProbe(engineId)}
              className="px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] text-[var(--text-primary)] text-xs font-medium transition-colors hover:opacity-80"
            >
              {t("setup.recheck")}
            </button>
          </div>
        </div>
      )}

      {probing && (
        <div className="flex items-center gap-2 text-xs text-[var(--text-secondary)]">
          <div className="w-3.5 h-3.5 border-2 border-[var(--accent)] border-t-transparent rounded-full animate-spin" />
          {t("setup.probing")}
        </div>
      )}

      {ready && <p className="text-xs text-emerald-400">{t("setup.readyBody")}</p>}

      {installed && ready && (
        <div className="flex justify-end mt-1">
          <button
            onClick={() => onProbe(engineId)}
            className="text-xs px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] text-[var(--text-primary)] font-medium transition-colors hover:opacity-80"
          >
            {t("setup.recheck")}
          </button>
        </div>
      )}
    </div>
  );
}

function EngineSetup({
  statuses,
  onProbe,
  onClaimKey,
  onClose,
}: {
  statuses: EngineStatus[];
  onProbe: (id: AgentEngineId) => void;
  onClaimKey: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const anyReady = statuses.some((s) => s.available && s.auth_state === "ready");
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 backdrop-blur-sm p-4">
      <div className="w-full max-w-2xl max-h-[90vh] flex flex-col bg-[var(--bg-secondary)] rounded-2xl border border-[var(--border-color)] shadow-2xl">
        <div className="shrink-0 flex items-center justify-between px-5 py-4 border-b border-[var(--border-color)]">
          <div className="flex items-center gap-2">
            <img src={iconUrl} alt="Pixie" className="w-7 h-7 rounded-lg" />
            <h2 className="text-base font-semibold text-[var(--text-primary)]">{t("setup.title")}</h2>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 rounded-lg hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] transition-colors"
            aria-label={t("setup.close")}
          >
            <svg width="18" height="18" viewBox="0 0 18 18" fill="none">
              <path d="M4 4L14 14M14 4L4 14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
            </svg>
          </button>
        </div>

        <div className="flex-1 overflow-y-auto p-5 space-y-3">
          <p className="text-sm text-[var(--text-secondary)] mb-2">{t("setup.intro")}</p>
          {AGENT_ENGINES.map((e) => (
            <EngineCard
              key={e.id}
              engineId={e.id}
              label={e.label}
              status={statuses.find((s) => s.id === e.id)}
              onProbe={onProbe}
              onClaimKey={onClaimKey}
            />
          ))}
          <p className="text-[11px] text-[var(--text-secondary)] pt-1">{t("setup.probeHint")}</p>
        </div>

        <div className="shrink-0 flex items-center justify-between px-5 py-3 border-t border-[var(--border-color)]">
          <span className={`text-xs ${anyReady ? "text-emerald-400" : "text-[var(--text-secondary)]"}`}>
            {anyReady ? t("setup.engineReady") : t("setup.noneReady")}
          </span>
          <button
            onClick={onClose}
            className="px-4 py-2 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-sm font-medium transition-colors"
          >
            {t("setup.enter")}
          </button>
        </div>
      </div>
    </div>
  );
}

function AppShell() {
  const { t } = useTranslation();
  const isMobile = useIsMobile();
  // On mobile the sidebar is a full-screen overlay — start closed so the chat
  // view is visible immediately. Desktop uses an inline sidebar, start open.
  const [sidebarOpen, setSidebarOpen] = useState(!isMobile);
  const [fileExplorerOpen, setFileExplorerOpen] = useState(false);
  const [headerEditing, setHeaderEditing] = useState(false);
  const [headerEditValue, setHeaderEditValue] = useState("");
  const headerEditRef = useRef<HTMLInputElement>(null);
  // Externally-requested preview target (a path/URL clicked in a chat message).
  const [previewTarget, setPreviewTarget] = useState<PreviewTarget | null>(null);
  // Which full-page view the main column shows. The sidebar buttons switch
  // this; New Agent / selecting a conversation returns to "chat".
  const [mainView, setMainView] = useState<"chat" | "tasks" | "settings">("chat");
  const [theme, setTheme] = useState<"dark" | "light">(() => getConfig().theme);
  const [systemPrompt, setSystemPrompt] = useState(() => getConfig().systemPrompt);
  const [engineModelConfigs, setEngineModelConfigs] = useState<EngineModelConfigs>(
    () => getConfig().engineModelConfigs,
  );

  const [defaultVaultPath, setDefaultVaultPath] = useState<string | null>(null);
  const [backfillStatus, setBackfillStatus] = useState<string | null>(null);
  // Composer drafts are kept per conversation (keyed by conversation id, derived
  // below once activeId is known) so each session binds its own input and
  // switching between them never clears what you've typed.
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const composerRef = useRef<HTMLTextAreaElement>(null);
  /** Engine-setup modal visibility. Auto-opens on first launch when no engine is
   *  ready; otherwise opened manually from Settings. Does NOT auto-close when an
   *  engine becomes ready — the user closes it (so they can see the state flip). */
  const [setupOpen, setSetupOpen] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [kbEnabled, setKbEnabled] = useState(false);
  /** Has the first-launch "auto-open if nothing ready" check run yet. Tracked
   *  with state (not a ref) so it can drive a render-time setState — the React
   *  "adjust state during render" pattern — without tripping effect/ref rules. */
  const [initialChecked, setInitialChecked] = useState(false);

  const {
    unifiedConversations,
    activeConversation,
    activeId,
    isGenerating,
    generatingIds,
    engineStatuses,
    anyEngineReady,
    readyEngineIds,
    probeEngineStatus,
    defaultEngine,
    setDefaultEngine,
    defaultWorkspacePath,
    changeDefaultWorkspace,
    workspaces,
    activeWorkspace,
    activeWorkspaceId,
    workspaceFilter,
    setWorkspaceFilter,
    error,
    claimGatewayKey,
    removeWorkspace,
    createConversation,
    switchConversation,
    renameConversation,
    setConversationModel,
    deleteConversation,
    sendMessage,
    stopGeneration,
    refreshEngineStatuses,
    clearError,
    addScheduledRun,
    addRunningTask,
  } = useChat(engineModelConfigs);

  // On first launch: if no engine is ready (none installed, or none logged in),
  // pop the engine-setup modal automatically. Evaluated exactly once via the
  // React "adjust state during render" pattern — after this the modal is only
  // opened manually from Settings, and it does NOT auto-close when an engine
  // later becomes ready.
  if (!initialChecked && engineStatuses !== null) {
    setInitialChecked(true);
    if (!anyEngineReady) setSetupOpen(true);
  }

  // Probe any installed engine whose readiness is still unknown — on first load
  // and whenever the setup modal opens (so a dropped/stale probe is retried
  // instead of leaving the card stuck on "检测中"). The in-flight guard prevents
  // concurrent duplicate pings; resolved engines (auth_state != unknown) are
  // skipped, so there is no re-probe loop.
  const probingSetupRef = useRef<Set<string>>(new Set());
  useEffect(() => {
    if (!engineStatuses) return;
    for (const s of engineStatuses) {
      if (!s.available) continue;
      if ((s.auth_state ?? "unknown") !== "unknown") continue;
      if (probingSetupRef.current.has(s.id)) continue;
      probingSetupRef.current.add(s.id);
      void probeEngineStatus(s.id).finally(() => probingSetupRef.current.delete(s.id));
    }
  }, [engineStatuses, setupOpen, probeEngineStatus]);

  // Per-conversation composer draft. Keyed by the active conversation id so each
  // session keeps its own input; a workspace-level scratch key covers the brief
  // window before any conversation exists (e.g. a brand-new workspace).
  const draftKey = activeId ?? `ws:${activeWorkspaceId ?? ""}`;
  const draft = drafts[draftKey] ?? "";
  const handleDraftChange = useCallback(
    (value: string) => setDrafts((prev) => ({ ...prev, [draftKey]: value })),
    [draftKey]
  );

  const commitHeaderEdit = useCallback(() => {
    const trimmed = headerEditValue.trim();
    if (trimmed && activeConversation && trimmed !== activeConversation.title) {
      renameConversation(activeConversation.id, trimmed);
    }
    setHeaderEditing(false);
  }, [headerEditValue, activeConversation, renameConversation]);

  const {
    tasks: scheduledTasks,
    runs: taskRuns,
    create: createTask,
    update: updateTask,
    remove: deleteTask,
    toggle: toggleTask,
    runNow: runTaskNow,
  } = useScheduledTasks();

  // Surface completed scheduled runs as conversations in their workspace, so the
  // result is viewable like any chat. On first load we seed the seen-set with all
  // existing run ids so historical runs are NOT backfilled into the sidebar — only
  // runs that complete after the app started watching get injected.
  const seenRunIds = useRef<Set<string>>(new Set());
  const runsPrimed = useRef(false);
  useEffect(() => {
    if (!runsPrimed.current) {
      taskRuns.forEach((r) => seenRunIds.current.add(r.id));
      runsPrimed.current = true;
      return;
    }
    taskRuns.forEach((r: TaskRunRecord) => {
      if (!seenRunIds.current.has(r.id)) {
        seenRunIds.current.add(r.id);
        addScheduledRun(r);
      }
    });
  }, [taskRuns, addScheduledRun]);

  useEffect(() => {
    document.documentElement.setAttribute("data-theme", theme);
    updateConfig({ theme });
  }, [theme]);

  useEffect(() => {
    updateConfig({ systemPrompt });
  }, [systemPrompt]);

  useEffect(() => {
    updateConfig({ engineModelConfigs });
  }, [engineModelConfigs]);

  // Fetch the default vault path (data_dir/kb) from the backend once.
  useEffect(() => {
    invoke<string | null>("get_default_vault_path")
      .then(setDefaultVaultPath)
      .catch(() => setDefaultVaultPath(null));
  }, []);

  const handleThemeChange = useCallback((t: "dark" | "light") => setTheme(t), []);
  const handleSystemPromptChange = useCallback((prompt: string) => setSystemPrompt(prompt), []);
  const handleEngineModelConfigChange = useCallback(
    (engine: keyof EngineModelConfigs, patch: Record<string, string | undefined>) => {
      setEngineModelConfigs((prev) => ({
        ...prev,
        [engine]: { ...prev[engine], ...patch },
      }));
    },
    [],
  );

  /** The user gave up on their own model: back to the automatically claimed
   *  gateway key. Clearing the fields also has the effect re-claim a key when
   *  this device has none (see the sync step in `useChat`). */
  const handleResetCustomModel = useCallback(() => {
    setEngineModelConfigs((prev) => ({
      ...prev,
      builtin: {
        ...prev.builtin,
        ANTHROPIC_API_KEY: undefined,
        ANTHROPIC_BASE_URL: undefined,
        ANTHROPIC_MODEL: undefined,
      },
    }));
  }, []);

  const openSettings = useCallback(() => {
    setMainView("settings");
    if (isMobile) setSidebarOpen(false);
  }, [isMobile]);

  const handleModelChange = useCallback((model: string | undefined) => {
    if (activeConversation) setConversationModel(activeConversation.id, model);
  }, [activeConversation, setConversationModel]);

  const handlePickDefaultWorkspace = useCallback(async () => {
    try {
      const path = await invoke<string | null>("pick_folder");
      if (path) await changeDefaultWorkspace(path);
    } catch { /* ignore */ }
  }, [changeDefaultWorkspace]);
  const handleResetDefaultWorkspace = useCallback(() => {
    changeDefaultWorkspace(null);
  }, [changeDefaultWorkspace]);

  const handlePickVault = useCallback(async () => {
    try {
      const path = await invoke<string | null>("pick_folder");
      if (path) {
        updateConfig({ vaultPath: path });
        // Immediately initialize .obsidian/ metadata so the folder is a
        // valid Obsidian vault right away — no need to wait for the first
        // conversation or "Open in Obsidian" click.
        invoke("initialize_kb_vault", { vaultPath: path }).catch(() => {});
      }
    } catch { /* ignore */ }
  }, []);
  const handleResetVault = useCallback(() => {
    updateConfig({ vaultPath: null });
  }, []);

  const handleBackfill = useCallback(async () => {
    setBackfillStatus("Scanning…");
    try {
      const vaultPath = getConfig().vaultPath ?? null;
      const missing = await invoke<
        { conversation_id: string; workspace_id: string; title: string }[]
      >("backfill_list", { vaultPath });
      if (missing.length === 0) {
        setBackfillStatus("All conversations already in knowledge base.");
        return;
      }
      setBackfillStatus(`Found ${missing.length} conversations to backfill…`);
      const history = getHistory();
      let done = 0;
      for (const entry of missing) {
        const histEntry = history.find(
          (h) => h.conversation.id === entry.conversation_id,
        );
        if (!histEntry) continue;
        const conv = histEntry.conversation;
        // Build full conversation markdown with images, tools, thinking.
        const parts: string[] = [];
        for (const msg of conv.messages) {
          if (msg.role === "system") continue;
          const heading = msg.role === "user" ? "## User" : "## Assistant";
          const subParts: string[] = [];
          const text = msg.content.trim();
          if (text) subParts.push(text);
          if (msg.images?.length) {
            subParts.push(msg.images.map((img: string) => `![[${img.split("/").pop() ?? img}]]`).join("\n"));
          }
          if (msg.tools?.length) {
            subParts.push(msg.tools.map((t: { name: string; rawInput?: string; input?: unknown; result?: string }) => {
              let line = `> **🔧 ${t.name}**`;
              if (t.rawInput) line += `\n> Input: \`${t.rawInput.slice(0, 200)}\``;
              else if (t.input) line += `\n> Input: \`${JSON.stringify(t.input).slice(0, 200)}\``;
              if (t.result) line += `\n> Result: ${t.result.slice(0, 300)}`;
              return line;
            }).join("\n\n"));
          }
          if (msg.thinking?.trim()) {
            subParts.push(`<details>\n<summary>Thinking</summary>\n\n${msg.thinking.trim()}\n\n</details>`);
          }
          if (subParts.length === 0) continue;
          parts.push(`${heading}\n\n${subParts.join("\n\n")}`);
        }
        const transcript = parts.join("\n\n");
        if (!transcript.trim()) continue;
        try {
          await invoke("summarize_conversation", {
            conversationId: entry.conversation_id,
            workspacePath: entry.workspace_id,
            title: entry.title || null,
            vaultPath,
            engine: conv.engine ?? null,
            transcript,
            forceOverwrite: true,
          });
          done++;
          setBackfillStatus(`Backfilling… ${done}/${missing.length}`);
        } catch {
          // Skip failed entries.
        }
      }
      setBackfillStatus(`Done! ${done}/${missing.length} conversations added to knowledge base.`);
    } catch (e) {
      setBackfillStatus(`Backfill failed: ${e}`);
    }
  }, []);

  function stripHtmlTags(input: string): string {
    return input.replace(/<\/?[^>]+>/g, " ");
  }

  function sanitizeKbText(input: string, maxChars: number): string {
    let s = input ?? "";
    // Remove nested KB context blocks (e.g. when a note contains copied Pixie prompts).
    s = s.replace(/<details\b[\s\S]*?<\/details>/gi, " ");
    // Remove any remaining HTML tags so they can't break our lightweight parser.
    s = stripHtmlTags(s);
    // Drop Obsidian embed syntax (images/PDFs/etc.) which is noisy in previews.
    s = s.replace(/!\[\[[^\]]+?\]\]/g, " ");
    // Collapse whitespace so the HTML wrapper stays single-line and regex-friendly.
    s = s.replace(/\s+/g, " ").trim();
    if (s.length > maxChars) s = s.slice(0, maxChars) + " …";
    return s;
  }

  // Open a URL from a chat message in the system browser via Tauri shell plugin.
  const handleOpenPreview = useCallback((t: PreviewRequest) => {
    if (t.kind === "url") {
      void open(t.url);
      return;
    }
    const nonce = Date.now();
    setPreviewTarget({ kind: "file", path: t.path, nonce });
    setFileExplorerOpen(true);
  }, []);

  /** Format KB search results as a collapsible context block. */
  function formatKbContext(results: KbSearchResult[]): string {
    const entries = results
      .slice(0, 3)
      .map(
        (r, i) => {
          const title = sanitizeKbText(r.title ?? "Untitled", 120);
          const date = sanitizeKbText(r.created?.split("T")[0] ?? "unknown date", 40);
          const snippet = sanitizeKbText(r.snippet ?? "", 800);
          return `<div class="kb-entry"><strong>${i + 1}. ${title}</strong> (${date})<br>${snippet}</div>`;
        },
      )
      .join("\n");
    return `\
<details class="user-msg-details">
<summary>Knowledge Base Context (${results.length} notes)</summary>

${entries}

</details>
`;
  }

  // Show splash while loading
  if (engineStatuses === null) {
    return <SplashScreen />;
  }

  return (
    <div className="flex h-screen overflow-hidden bg-[var(--bg-primary)] text-[var(--text-primary)] safe-area-container">
      {setupOpen && (
        <EngineSetup
          statuses={engineStatuses}
          onProbe={probeEngineStatus}
          onClaimKey={() => void claimGatewayKey()}
          onClose={() => setSetupOpen(false)}
        />
      )}
      <Sidebar
        entries={unifiedConversations}
        workspaces={workspaces}
        defaultWorkspacePath={defaultWorkspacePath}
        workspaceFilter={workspaceFilter}
        activeId={activeId}
        generatingIds={generatingIds}
        onSelect={(id, workspaceId) => {
          setMainView("chat");
          switchConversation(id, workspaceId);
          if (isMobile) setSidebarOpen(false);
        }}
        onNew={(opts) => {
          setMainView("chat");
          createConversation(opts?.workspaceId, opts?.engine ?? defaultEngine, opts?.model);
          if (isMobile) setSidebarOpen(false);
        }}
        defaultEngine={defaultEngine}
        onDefaultEngineChange={setDefaultEngine}
        engineModelConfigs={engineModelConfigs}
        readyEngineIds={readyEngineIds}
        onDelete={deleteConversation}
        onRename={renameConversation}
        onRemoveWorkspace={removeWorkspace}
        onSetWorkspaceFilter={setWorkspaceFilter}
        onOpenSettings={openSettings}
        onOpenTasks={() => { setMainView("tasks"); if (isMobile) setSidebarOpen(false); }}
        isOpen={sidebarOpen}
        onClose={() => setSidebarOpen(false)}
      />

      <div className="flex-1 flex flex-col min-w-0">
        {mainView === "chat" && (
          <>
            {/* Header */}
            <header
              className={`relative shrink-0 flex items-center px-4 py-3 border-b border-[var(--border-color)] bg-[var(--bg-primary)]`}
            >
              <div className="flex items-center gap-3 flex-1 min-w-0">
                {!sidebarOpen && (
                  <button
                    onClick={() => {
                      setMainView("chat");
                      createConversation(undefined, defaultEngine);
                    }}
                    disabled={!activeWorkspace}
                    className="p-1.5 rounded-lg hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] disabled:opacity-30 disabled:cursor-not-allowed transition-colors"
                    title="New session (Ctrl+N)"
                  >
                    <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
                      <path d="M10 4v12M4 10h12" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
                    </svg>
                  </button>
                )}
                <button
                  onClick={() => setSidebarOpen((prev) => !prev)}
                  className="p-1.5 rounded-lg hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] transition-colors"
                  title={sidebarOpen ? "Hide sidebar" : "Show sidebar"}
                >
                  <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
                    <path d="M3 5h14M3 10h14M3 15h14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
                  </svg>
                </button>
                <div className="min-w-0 flex-1">
                  {headerEditing ? (
                    <input
                      ref={headerEditRef}
                      type="text"
                      value={headerEditValue}
                      onChange={(e) => setHeaderEditValue(e.target.value)}
                      onBlur={commitHeaderEdit}
                      onKeyDown={(e) => {
                        if (e.key === "Enter") commitHeaderEdit();
                        if (e.key === "Escape") setHeaderEditing(false);
                      }}
                      className="text-sm font-semibold text-[var(--text-primary)] bg-[var(--bg-primary)] border border-[var(--accent)] rounded px-1 py-0 outline-none w-full"
                    />
                  ) : (
                    <div className="flex items-center gap-2">
                      <h1 className="text-sm font-semibold text-[var(--text-primary)] truncate">
                        {activeConversation?.title ?? "Pixie"}
                      </h1>
                      <span className="px-1.5 py-0.5 text-[10px] font-semibold bg-yellow-500/20 text-yellow-500 border border-yellow-500/30 rounded shrink-0">
                        BETA
                      </span>
                      {activeConversation && (
                        <button
                          onClick={() => {
                            setHeaderEditValue(activeConversation.title);
                            setHeaderEditing(true);
                            setTimeout(() => headerEditRef.current?.select(), 0);
                          }}
                          className="p-0.5 rounded hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] hover:text-[var(--text-primary)] transition-colors shrink-0"
                          title="Edit title"
                        >
                          <svg width="14" height="14" viewBox="0 0 14 14" fill="none">
                            <path d="M10.5 1.5l2 2-9 9H1.5v-2l9-9zM13.5 4.5l-2-2" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round"/>
                          </svg>
                        </button>
                      )}
                    </div>
                  )}
                  {(activeWorkspace || activeConversation) && (
                    <p className="text-[10px] text-[var(--text-secondary)] truncate" title={activeWorkspace?.path ?? undefined}>
                      {activeWorkspace && defaultWorkspacePath && activeWorkspace.path !== defaultWorkspacePath && (
                        <>
                          📁 {activeWorkspace.name}
                          {activeConversation && <span className="mx-1">·</span>}
                        </>
                      )}
                      {activeConversation && (
                        <EngineBadge engine={activeConversation.engine} />
                      )}
                    </p>
                  )}
                </div>
              </div>
              <button
                onClick={() => setSearchOpen(true)}
                className="shrink-0 ml-2 p-1.5 rounded-lg text-[var(--text-secondary)] hover:bg-[var(--bg-tertiary)] transition-colors"
                title="Search knowledge base (Ctrl+K)"
              >
                <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
                  <circle cx="8.5" cy="8.5" r="5.5" stroke="currentColor" strokeWidth="1.5" />
                  <path d="M13 13L17 17" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
                </svg>
              </button>
              <button
                onClick={() => setFileExplorerOpen((prev) => !prev)}
                disabled={!activeWorkspace}
                className={`shrink-0 ml-2 p-1.5 rounded-lg bg-[var(--bg-primary)] transition-colors ${
                  fileExplorerOpen
                    ? "text-[var(--accent)] hover:bg-[var(--bg-tertiary)]"
                    : "text-[var(--text-secondary)] hover:bg-[var(--bg-tertiary)]"
                } disabled:opacity-30 disabled:cursor-not-allowed`}
                title={activeWorkspace ? "Toggle preview panel" : "Add a workspace first"}
              >
                {/* Right side-panel toggle */}
                <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
                  <rect x="3" y="4" width="14" height="12" rx="2" stroke="currentColor" strokeWidth="1.5" />
                  <line x1="13" y1="4" x2="13" y2="16" stroke="currentColor" strokeWidth="1.5" />
                </svg>
              </button>
            </header>

            {error && (
              <div
                className="shrink-0 px-4 py-2 bg-red-900/30 border-b border-red-800/50 text-red-300 text-xs flex flex-wrap items-center justify-between gap-x-4 gap-y-1"
                role="alert"
              >
                <span className="min-w-0 break-words">{error.text}</span>
                <span className="flex items-center gap-4 shrink-0">
                  {error.action === "claim-key" && (
                    <button
                      onClick={() => void claimGatewayKey()}
                      className="text-red-200 hover:text-white font-medium transition-colors"
                    >
                      {t("modelError.retry")}
                    </button>
                  )}
                  {error.action === "settings" && (
                    <button
                      onClick={openSettings}
                      className="text-red-200 hover:text-white font-medium transition-colors"
                    >
                      {t("modelError.openSettings")}
                    </button>
                  )}
                  <button onClick={clearError} className="text-red-400 hover:text-red-200 transition-colors">
                    {t("modelError.dismiss")}
                  </button>
                </span>
              </div>
            )}

            <Suspense fallback={<LoadingPanel />}>
              <ChatView conversation={activeConversation} isGenerating={isGenerating} onOpenPreview={handleOpenPreview} />
            </Suspense>

            <InputBar
              onSend={(msg, images) => {
                if (kbEnabled) {
                  void (async () => {
                    try {
                      const vaultPath = getConfig().vaultPath ?? null;
                      const results = await invoke<KbSearchResult[]>("search_kb", {
                        query: msg.trim(),
                        vaultPath,
                      });
                      if (results.length > 0) {
                        const ctx = formatKbContext(results);
                        sendMessage(`${ctx}\n${msg}`, undefined, images);
                        return;
                      }
                    } catch (e) {
                      console.error("[kb-context] search failed:", e);
                    }
                    // Fallback: send without KB context.
                    sendMessage(msg, undefined, images);
                  })();
                } else {
                  sendMessage(msg, undefined, images);
                }
              }}
              onStop={() => stopGeneration()}
              isGenerating={isGenerating}
              disabled={!activeWorkspace}
              disabledHint="Add a workspace to send"
              value={draft}
              onChange={handleDraftChange}
              textareaRef={composerRef}
              workspacePath={activeWorkspace?.path ?? null}
              engine={activeConversation?.engine}
              model={activeConversation?.model}
              onModelChange={handleModelChange}
              engineModelConfigs={engineModelConfigs}
              kbEnabled={kbEnabled}
              onToggleKb={() => setKbEnabled((v) => !v)}
            />
          </>
        )}

        {mainView === "tasks" && (
          <Suspense fallback={<LoadingPanel />}>
          <ScheduledTasksPanel
            workspaces={workspaces}
            tasks={scheduledTasks}
            runs={taskRuns}
            onCreate={createTask}
            onUpdate={updateTask}
            onDelete={deleteTask}
            onToggle={toggleTask}
            onRunNow={async (taskId) => {
              try {
                const convId = await runTaskNow(taskId);
                const task = scheduledTasks.find((t) => t.id === taskId);
                if (task && convId) {
                  addRunningTask({
                    id: convId,
                    taskName: task.name,
                    prompt: task.prompt,
                    workspace: task.workspace,
                  });
                  setMainView("chat");
                }
              } catch (e) {
                console.error("run now failed", e);
              }
            }}
            onClose={() => setMainView("chat")}
          />
          </Suspense>
        )}

        {mainView === "settings" && (
          <Suspense fallback={<LoadingPanel />}>
          <Settings
            engineStatuses={engineStatuses}
            readyEngineIds={readyEngineIds}
            onRefreshStatus={refreshEngineStatuses}
            onOpenSetup={() => setSetupOpen(true)}
            defaultEngine={defaultEngine}
            onDefaultEngineChange={setDefaultEngine}
            theme={theme}
            onThemeChange={handleThemeChange}
            onClose={() => setMainView("chat")}
            systemPrompt={systemPrompt}
            onSystemPromptChange={handleSystemPromptChange}
            engineModelConfigs={engineModelConfigs}
            onEngineModelConfigChange={handleEngineModelConfigChange}
            onResetCustomModel={handleResetCustomModel}
            defaultWorkspacePath={defaultWorkspacePath}
            onPickDefaultWorkspace={handlePickDefaultWorkspace}
            onResetDefaultWorkspace={handleResetDefaultWorkspace}
            vaultPath={getConfig().vaultPath}
            onPickVault={handlePickVault}
            onResetVault={handleResetVault}
            defaultVaultPath={defaultVaultPath}
            onBackfill={handleBackfill}
            backfillStatus={backfillStatus}
          />
          </Suspense>
        )}
      </div>

      {/* The right panel stays mounted while a workspace is active and is just
          hidden via `display` when closed, so its state survives close/reopen.
          It is NOT keyed by workspace, so its per-workspace state persists
          across workspace switches. */}
      {activeWorkspace?.path && (
        <div
          className="h-full fixed inset-0 z-40 lg:relative pt-[env(safe-area-inset-top)]"
          style={{ display: fileExplorerOpen ? "block" : "none" }}
        >
          <Suspense fallback={<LoadingPanel />}>
          <FileExplorer
            workspacePath={activeWorkspace.path}
            previewTarget={previewTarget}
            onClose={() => setFileExplorerOpen(false)}
          />
          </Suspense>
        </div>
      )}

      {/* Search palette popup — fixed overlay, doesn't shift page content */}
      <Suspense fallback={null}>
        <SearchPalette
          open={searchOpen}
          onClose={() => setSearchOpen(false)}
          onOpenPreview={(path) => handleOpenPreview({ kind: "file", path })}
        />
      </Suspense>
    </div>
  );
}

/** Outer shell: load/migrate persisted state from disk before mounting AppShell.
 *  The real tree (including useChat, which seeds React state from getConfig()/
 *  getHistory()) only mounts once bootstrap() has resolved, so those reads see
 *  populated data instead of defaults. Shows the splash while loading. */
export default function App() {
  const [ready, setReady] = useState(false);
  useEffect(() => {
    let alive = true;
    bootstrap()
      .then(() => {
        if (alive) setReady(true);
      })
      .catch((e) => {
        // Don't hang on the splash forever — proceed with defaults so the app
        // is usable even if disk I/O fails.
        console.error("[storage] bootstrap failed", e);
        if (alive) setReady(true);
      });
    return () => {
      alive = false;
    };
  }, []);
  if (!ready) return <SplashScreen />;
  return <AppShell />;
}
